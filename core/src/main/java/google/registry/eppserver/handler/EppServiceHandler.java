// Copyright 2026 The Nomulus Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package google.registry.eppserver.handler;

import static com.google.common.base.MoreObjects.firstNonNull;
import static google.registry.eppserver.handler.EppThrottleResponse.RATE_LIMIT_CLOSING_MESSAGE;
import static google.registry.eppserver.handler.EppThrottleResponse.RATE_LIMIT_MESSAGE;
import static google.registry.eppserver.handler.EppThrottleResponse.SESSION_LIMIT_CLOSING_MESSAGE;
import static google.registry.eppserver.handler.EppThrottleResponse.buildErrorResponse;
import static google.registry.eppserver.handler.EppThrottleResponse.extractClientTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.newServerTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.sanitizeForLog;
import static google.registry.model.eppoutput.Result.Code.COMMAND_USE_ERROR;
import static google.registry.model.eppoutput.Result.Code.SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_HOSTNAMES_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_PROMISE_KEY;
import static google.registry.util.GcpJsonFormatter.setCurrentRequest;
import static google.registry.util.GcpJsonFormatter.setCurrentTraceId;
import static google.registry.util.GcpJsonFormatter.unsetCurrentRequest;
import static google.registry.util.X509Utils.formatHostnamesHeader;
import static google.registry.util.X509Utils.getCertificateHash;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.flogger.FluentLogger;
import google.registry.config.RegistryConfig.Config;
import google.registry.eppserver.EppProtocolModule.CommandQuota;
import google.registry.eppserver.metric.FrontendMetrics;
import google.registry.eppserver.quota.EppServerQuotaManager;
import google.registry.eppserver.quota.LocalConnectionLimiter;
import google.registry.module.RegistryServlet;
import google.registry.request.RequestHandler;
import google.registry.util.FakeHttpServletRequest;
import google.registry.util.FakeHttpServletResponse;
import google.registry.util.ProxyHttpHeaders;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.cert.X509Certificate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified processor for EPP protocol traffic.
 *
 * <p>Consolidates throttling, session management, and in-process execution. Extracts registrar ID
 * (clID) directly from EPP login XML for accurate throttling.
 */
public class EppServiceHandler extends SimpleChannelInboundHandler<ByteBuf> {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  // Fast regex to extract clID from EPP login command without full XML parsing.
  private static final Pattern CLID_PATTERN =
      Pattern.compile("<clID>([^<]+)</clID>", Pattern.CASE_INSENSITIVE);

  // Gives well-behaved clients that back off (or have a small batch of in-flight frames) clear
  // session-preserving 2002 responses across a throttling window, while capping how many
  // consecutive rejected frames a no-backoff client can pipeline against Netty and Valkey before
  // paying a TCP/TLS reconnect penalty via 2502 and close.
  @VisibleForTesting static final int MAX_CONSECUTIVE_THROTTLED_COMMANDS = 20;

  public static final AttributeKey<String> CLIENT_CERTIFICATE_HASH_KEY =
      AttributeKey.valueOf("CLIENT_CERTIFICATE_HASH_KEY");

  public static final AttributeKey<String> REMOTE_ADDRESS_KEY =
      AttributeKey.valueOf("REMOTE_ADDRESS_KEY");

  private final byte[] helloBytes;
  private final FrontendMetrics metrics;
  private final LocalConnectionLimiter localConnectionLimiter;
  private final EppServerQuotaManager commandQuotaManager;
  private final Supplier<String> idTokenSupplier;
  private final String projectId;
  private final int preLoginReadTimeoutSeconds;

  private String sslClientCertificateHash;
  private boolean sslClientCertificateChainValidated;
  private Optional<String> sslClientCertificateHostnamesHeader = Optional.empty();
  private String clientAddress;
  private String registrarId; // The clID extracted from login
  private String authenticatedRegistrarId; // The verified registrar ID after successful login
  @VisibleForTesting String sessionCookie;

  private boolean ipAcquired = false;
  private boolean registrarAcquired = false;
  private boolean closing = false;
  private int consecutiveQuotaRejections = 0;
  private ScheduledFuture<?> preLoginTimeoutTask;

  @VisibleForTesting RequestHandler<?> requestHandler = RegistryServlet.component.requestHandler();

  @Inject
  public EppServiceHandler(
      @Named("hello") byte[] helloBytes,
      FrontendMetrics metrics,
      LocalConnectionLimiter localConnectionLimiter,
      @CommandQuota EppServerQuotaManager commandQuotaManager,
      @Named("idToken") Supplier<String> idTokenSupplier,
      @Config("projectId") String projectId,
      @Config("eppServerPreLoginReadTimeoutSeconds") int preLoginReadTimeoutSeconds) {
    this.helloBytes = helloBytes.clone();
    this.metrics = metrics;
    this.localConnectionLimiter = localConnectionLimiter;
    this.commandQuotaManager = commandQuotaManager;
    this.idTokenSupplier = idTokenSupplier;
    this.projectId = projectId;
    this.preLoginReadTimeoutSeconds = preLoginReadTimeoutSeconds;
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    Promise<X509Certificate> certPromise = ctx.channel().attr(CLIENT_CERTIFICATE_PROMISE_KEY).get();
    if (certPromise != null) {
      certPromise.addListener(
          (Promise<X509Certificate> promise) -> {
            if (promise.isSuccess()) {
              ctx.executor().execute(() -> onSslHandshakeComplete(ctx, promise.getNow()));
            } else {
              logger.atWarning().withCause(promise.cause()).log("SSL handshake failed");
              closeConnection(ctx);
            }
          });
    }
    super.channelActive(ctx);
  }

  private void onSslHandshakeComplete(ChannelHandlerContext ctx, X509Certificate cert) {
    if (closing || !ctx.channel().isActive()) {
      return;
    }

    clientAddress = ctx.channel().attr(REMOTE_ADDRESS_KEY).get();
    if (clientAddress == null) {
      SocketAddress remoteAddress = ctx.channel().remoteAddress();
      if (remoteAddress instanceof InetSocketAddress inetSocketAddress) {
        clientAddress = inetSocketAddress.getAddress().getHostAddress();
      }
    }

    if (clientAddress == null || clientAddress.isEmpty()) {
      logger.atSevere().log("Failed to resolve client IP address, closing connection");
      closeConnection(ctx);
      return;
    }

    sslClientCertificateHash = getCertificateHash(cert);
    ctx.channel().attr(CLIENT_CERTIFICATE_HASH_KEY).set(sslClientCertificateHash);

    // 1. Connection throttling (IP only pre-login)
    if (!localConnectionLimiter.acquireIp(clientAddress)) {
      metrics.registerQuotaRejection("epp_connection_ip", clientAddress);
      // Do not emit a <response> before <greeting> (RFC 5730/5734). Omit raw client IP and
      // ctx.channel() (whose toString() embeds the remote IP and port).
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "EPP connection quota exceeded"
              + " (quota=epp_connection_ip, certHash=%s, closing=true, channelId=%s)",
          sanitizeForLog(sslClientCertificateHash), channelId(ctx));
      closeConnection(ctx);
      return;
    }
    ipAcquired = true;

    sslClientCertificateChainValidated =
        firstNonNull(ctx.channel().attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get(), false);
    sslClientCertificateHostnamesHeader =
        sslClientCertificateChainValidated
            ? formatHostnamesHeader(
                ctx.channel().attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get(),
                sslClientCertificateHash)
            : Optional.empty();

    // Schedule login timeout
    preLoginTimeoutTask =
        ctx.executor()
            .schedule(
                () -> {
                  if (!registrarAcquired && !closing) {
                    logger.atWarning().log(
                        "EPP login timeout expired for channel %s, closing connection",
                        ctx.channel());
                    metrics.registerQuotaRejection("epp_login_timeout", clientAddress);
                    closeConnection(ctx);
                  }
                },
                preLoginReadTimeoutSeconds,
                TimeUnit.SECONDS);

    metrics.registerActiveConnection("epp", sslClientCertificateHash, ctx.channel());

    // 2. Trigger initial EPP <greeting>, bypassing command quota and clID extraction for this
    // server-generated <hello> so an exhausted pre-login cert-hash bucket cannot drop the
    // connection before <greeting> or emit a <response> instead of <greeting> (RFC 5730 section
    // 2.4). Connection-level IP limits and the TLS handshake still gate new connections.
    dispatchEppFrame(ctx, new String(helloBytes, UTF_8));
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, ByteBuf frame) {
    // Drop pipelined frames already queued on the handler executor after closing begins, without
    // calling the quota manager, dispatching to the servlet, or writing additional responses.
    if (closing) {
      return;
    }
    String xml = frame.toString(UTF_8);
    extractRegistrarId(xml);
    if (!acquireCommandQuota(ctx, xml)) {
      return;
    }
    dispatchEppFrame(ctx, xml);
  }

  private void dispatchEppFrame(ChannelHandlerContext ctx, String xml) {
    FakeHttpServletRequest req = buildServletRequest(xml);
    FakeHttpServletResponse rsp = new FakeHttpServletResponse();
    String traceId =
        String.format(
            "projects/%s/traces/%s", projectId, UUID.randomUUID().toString().replace("-", ""));
    setCurrentTraceId(traceId);
    setCurrentRequest("POST", "/_dr/epp", "Netty-EPP", "EPP/1.0");
    try {
      requestHandler.handleRequest(req, rsp);
      processServletResponse(ctx, xml, rsp);
    } catch (Exception e) {
      logger.atSevere().withCause(e).log("Internal EPP processing error");
      closeConnection(ctx);
    } finally {
      setCurrentTraceId(null);
      unsetCurrentRequest();
    }
  }

  private void extractRegistrarId(String xml) {
    if (registrarId == null) {
      Matcher matcher = CLID_PATTERN.matcher(xml);
      if (matcher.find()) {
        registrarId = matcher.group(1).trim();
        logger.atInfo().log("Identified registrar: %s", registrarId);
      }
    }
  }

  private boolean acquireCommandQuota(ChannelHandlerContext ctx, String xml) {
    String throttleId =
        (authenticatedRegistrarId != null) ? authenticatedRegistrarId : sslClientCertificateHash;
    if (throttleId == null) {
      return true;
    }
    if (commandQuotaManager.acquireQuota(throttleId)) {
      consecutiveQuotaRejections = 0;
      return true;
    }
    consecutiveQuotaRejections++;
    boolean shouldClose = consecutiveQuotaRejections >= MAX_CONSECUTIVE_THROTTLED_COMMANDS;
    metrics.registerQuotaRejection("epp_command", throttleId);
    Optional<String> clTrid = extractClientTrid(xml);
    String svTrid = newServerTrid();
    String safeRegistrar =
        sanitizeForLog(firstNonNull(authenticatedRegistrarId, "unauthenticated"));
    String safeCertHash = sanitizeForLog(firstNonNull(sslClientCertificateHash, "unknown"));
    String safeClTrid = sanitizeForLog(clTrid.orElse("none"));
    // Keep separate log sites so a flood of 2002 warnings cannot suppress 2502 close warnings
    // while keeping rate-limit cardinality bounded (Flogger 0.7.4 lacks LogPerBucketingStrategy).
    // Omit raw XML, raw client IP, and ctx.channel() (whose toString() embeds remote IP/port).
    if (shouldClose) {
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "EPP command quota exceeded; closing connection"
              + " (quota=epp_command, registrar=%s, certHash=%s, code=%d, clTRID=%s, svTRID=%s,"
              + " consecutive=%d, closing=true, channelId=%s)",
          safeRegistrar,
          safeCertHash,
          SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION.code,
          safeClTrid,
          svTrid,
          consecutiveQuotaRejections,
          channelId(ctx));
      ByteBuf out =
          Unpooled.wrappedBuffer(
              buildErrorResponse(
                  SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
                  RATE_LIMIT_CLOSING_MESSAGE,
                  clTrid,
                  svTrid));
      writeAndClose(ctx, out);
    } else {
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "EPP command quota exceeded"
              + " (quota=epp_command, registrar=%s, certHash=%s, code=%d, clTRID=%s, svTRID=%s,"
              + " consecutive=%d, closing=false, channelId=%s)",
          safeRegistrar,
          safeCertHash,
          COMMAND_USE_ERROR.code,
          safeClTrid,
          svTrid,
          consecutiveQuotaRejections,
          channelId(ctx));
      ByteBuf out =
          Unpooled.wrappedBuffer(
              buildErrorResponse(COMMAND_USE_ERROR, RATE_LIMIT_MESSAGE, clTrid, svTrid));
      @SuppressWarnings("unused")
      Future<?> unusedFuture = ctx.writeAndFlush(out);
    }
    return false;
  }

  private FakeHttpServletRequest buildServletRequest(String xml) {
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    req.setRequestUri("/_dr/epp");
    req.setBody(xml.getBytes(UTF_8));
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, sslClientCertificateHash);
    req.setHeader(
        ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED,
        Boolean.toString(sslClientCertificateChainValidated));
    sslClientCertificateHostnamesHeader.ifPresent(
        header -> req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, header));
    req.setHeader(ProxyHttpHeaders.IP_ADDRESS, clientAddress);
    if (registrarId != null) {
      req.setHeader(ProxyHttpHeaders.REGISTRAR_ID, registrarId);
    }
    if (sessionCookie != null) {
      req.setHeader("Cookie", sessionCookie);
    }
    req.setHeader("Authorization", "Bearer " + idTokenSupplier.get());
    return req;
  }

  private void processServletResponse(
      ChannelHandlerContext ctx, String xml, FakeHttpServletResponse rsp) {
    boolean shouldClose = "close".equals(rsp.getHeader(ProxyHttpHeaders.EPP_SESSION));
    String authRegistrarId = rsp.getHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR);
    if (!shouldClose && authRegistrarId != null && !registrarAcquired) {
      logger.atInfo().log("Registrar %s successfully authenticated", authRegistrarId);
      if (!localConnectionLimiter.acquireRegistrar(authRegistrarId)) {
        metrics.registerQuotaRejection("epp_connection_registrar", authRegistrarId);
        Optional<String> clTrid = extractClientTrid(xml);
        String svTrid = newServerTrid();
        logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
            "EPP connection quota exceeded"
                + " (quota=epp_connection_registrar, registrar=%s, certHash=%s, code=%d,"
                + " clTRID=%s, svTRID=%s, closing=true, channelId=%s)",
            sanitizeForLog(authRegistrarId),
            sanitizeForLog(firstNonNull(sslClientCertificateHash, "unknown")),
            SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION.code,
            sanitizeForLog(clTrid.orElse("none")),
            svTrid,
            channelId(ctx));
        ByteBuf out =
            Unpooled.wrappedBuffer(
                buildErrorResponse(
                    SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
                    SESSION_LIMIT_CLOSING_MESSAGE,
                    clTrid,
                    svTrid));
        writeAndClose(ctx, out);
        return;
      }
      registrarAcquired = true;
      authenticatedRegistrarId = authRegistrarId;
      registrarId = authRegistrarId;
      // Release the pre-login IP slot immediately so maxConnectionsPerIp strictly bounds
      // unauthenticated connections. Keep clientAddress populated for Nomulus-Client-Address.
      if (ipAcquired) {
        localConnectionLimiter.releaseIp(clientAddress);
        ipAcquired = false;
      }
      cancelPreLoginTimeout();
    }

    // Store the session cookie only after acquireRegistrar succeeds so a rejected login never
    // retains an authenticated session.
    String setCookie = rsp.getHeader("Set-Cookie");
    if (setCookie != null) {
      sessionCookie = setCookie;
    }

    ByteBuf out = Unpooled.wrappedBuffer(rsp.getPayload());
    if (shouldClose) {
      writeAndClose(ctx, out);
    } else {
      @SuppressWarnings("unused")
      Future<?> unusedFuture = ctx.writeAndFlush(out);
    }
  }

  private void writeAndClose(ChannelHandlerContext ctx, ByteBuf out) {
    closing = true;
    cancelPreLoginTimeout();
    ctx.channel().config().setAutoRead(false);
    @SuppressWarnings("unused")
    Future<?> unusedFuture = ctx.writeAndFlush(out).addListener(ChannelFutureListener.CLOSE);
  }

  private void closeConnection(ChannelHandlerContext ctx) {
    closing = true;
    cancelPreLoginTimeout();
    @SuppressWarnings("unused")
    Future<?> unusedFuture = ctx.close();
  }

  private void cancelPreLoginTimeout() {
    if (preLoginTimeoutTask != null) {
      preLoginTimeoutTask.cancel(false);
      preLoginTimeoutTask = null;
    }
  }

  private static String channelId(ChannelHandlerContext ctx) {
    return ctx.channel().id().asShortText();
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    closing = true;
    cancelPreLoginTimeout();
    if (registrarAcquired) {
      registrarAcquired = false;
      localConnectionLimiter.releaseRegistrar(authenticatedRegistrarId);
    }
    if (ipAcquired) {
      ipAcquired = false;
      localConnectionLimiter.releaseIp(clientAddress);
    }
    super.channelInactive(ctx);
  }
}
