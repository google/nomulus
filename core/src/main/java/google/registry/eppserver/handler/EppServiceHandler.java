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
import static google.registry.eppserver.handler.EppThrottleResponse.MAX_CLTRID_SCAN_CHARS;
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.RATE_LIMIT;
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.RATE_LIMIT_CLOSING;
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.SESSION_LIMIT_CLOSING;
import static google.registry.eppserver.handler.EppThrottleResponse.buildErrorResponse;
import static google.registry.eppserver.handler.EppThrottleResponse.extractClientTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.extractResponseTrids;
import static google.registry.eppserver.handler.EppThrottleResponse.newServerTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.sanitizeForLog;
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
import google.registry.eppserver.handler.EppThrottleResponse.ResponseTrids;
import google.registry.eppserver.metric.FrontendMetrics;
import google.registry.eppserver.quota.EppServerQuotaManager;
import google.registry.eppserver.quota.LocalConnectionLimiter;
import google.registry.model.eppcommon.EppXmlTransformer;
import google.registry.model.eppoutput.EppOutput;
import google.registry.model.eppoutput.Greeting;
import google.registry.module.RegistryServlet;
import google.registry.request.RequestHandler;
import google.registry.util.Clock;
import google.registry.util.FakeHttpServletRequest;
import google.registry.util.FakeHttpServletResponse;
import google.registry.util.ProxyHttpHeaders;
import google.registry.xml.ValidationMode;
import google.registry.xml.XmlException;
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
import jakarta.servlet.http.HttpServletResponse;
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

  // Bounds how long a closing connection waits for a stalled peer (e.g. zero TCP receive window) to
  // drain the final EPP frame before forcing the socket closed and releasing connection-quota
  // slots.
  @VisibleForTesting static final int CLOSE_FLUSH_TIMEOUT_SECONDS = 5;

  // Bounded Flogger per-key buckets so unauthenticated floods cannot suppress authenticated
  // registrar throttling warnings (Flogger 0.7.4 lacks LogPerBucketingStrategy).
  private enum AuthLogBucket {
    AUTHENTICATED,
    UNAUTHENTICATED
  }

  public static final AttributeKey<String> CLIENT_CERTIFICATE_HASH_KEY =
      AttributeKey.valueOf("CLIENT_CERTIFICATE_HASH_KEY");

  public static final AttributeKey<String> REMOTE_ADDRESS_KEY =
      AttributeKey.valueOf("REMOTE_ADDRESS_KEY");

  private final Clock clock;
  private final String greetingServerId;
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

  @VisibleForTesting boolean handshakeCompleted = false;
  private boolean ipAcquired = false;
  private boolean registrarAcquired = false;
  private boolean closing = false;
  private int consecutiveQuotaRejections = 0;
  private ScheduledFuture<?> preLoginTimeoutTask;

  @VisibleForTesting RequestHandler<?> requestHandler = RegistryServlet.component.requestHandler();

  @Inject
  public EppServiceHandler(
      Clock clock,
      @Config("greetingServerId") String greetingServerId,
      FrontendMetrics metrics,
      LocalConnectionLimiter localConnectionLimiter,
      @CommandQuota EppServerQuotaManager commandQuotaManager,
      @Named("idToken") Supplier<String> idTokenSupplier,
      @Config("projectId") String projectId,
      @Config("eppServerPreLoginReadTimeoutSeconds") int preLoginReadTimeoutSeconds) {
    this.clock = clock;
    this.greetingServerId = greetingServerId;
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
    if (certPromise == null) {
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "Missing client certificate promise; closing connection (channelId=%s)", channelId(ctx));
      closeConnection(ctx);
      super.channelActive(ctx);
      return;
    }
    certPromise.addListener(
        (Promise<X509Certificate> promise) -> {
          if (promise.isSuccess()) {
            ctx.executor().execute(() -> onSslHandshakeComplete(ctx, promise.getNow()));
          } else {
            logger.atWarning().withCause(promise.cause()).log("SSL handshake failed");
            ctx.executor().execute(() -> closeConnection(ctx));
          }
        });
    super.channelActive(ctx);
  }

  @SuppressWarnings("FutureReturnValueIgnored")
  private void onSslHandshakeComplete(ChannelHandlerContext ctx, X509Certificate cert) {
    if (handshakeCompleted || closing || !ctx.channel().isActive()) {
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

    if (cert == null) {
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "Missing client certificate after TLS handshake; closing connection (channelId=%s)",
          channelId(ctx));
      closeConnection(ctx);
      return;
    }
    try {
      sslClientCertificateHash = getCertificateHash(cert);
    } catch (IllegalArgumentException e) {
      logger.atWarning().withCause(e).atMostEvery(10, TimeUnit.SECONDS).log(
          "Failed to hash client certificate; closing connection (channelId=%s)", channelId(ctx));
      closeConnection(ctx);
      return;
    }
    ctx.channel().attr(CLIENT_CERTIFICATE_HASH_KEY).set(sslClientCertificateHash);

    // Reject explicitly blocked (tokenAmount == 0) certificates before acquiring an IP slot,
    // registering an active connection, or sending <greeting>.
    if (commandQuotaManager.isBlocked(sslClientCertificateHash)) {
      metrics.registerQuotaRejection(
          "epp_command", unauthenticatedQuotaMetricLabel(sslClientCertificateHash));
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "EPP client certificate blocked by quota; closing connection"
              + " (quota=epp_command, certHash=%s, closing=true, channelId=%s)",
          sanitizeForLog(sslClientCertificateHash), channelId(ctx));
      closeConnection(ctx);
      return;
    }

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

    // 2. Build and send the initial EPP <greeting> locally, bypassing RequestHandler, FlowRunner,
    // OIDC, and command quota so an exhausted pre-login bucket cannot drop or preempt <greeting>
    // (RFC 5730 section 2.4) and unauthenticated handshakes do not run backend flows. Note that in
    // PRODUCTION, ProtocolDefinition's static initializer performs a one-time FeatureFlag DB read
    // until removed in b/590542463.
    byte[] greetingBytes;
    try {
      greetingBytes =
          EppXmlTransformer.marshal(
              EppOutput.create(Greeting.create(clock.now(), greetingServerId)),
              ValidationMode.LENIENT);
    } catch (XmlException | RuntimeException | LinkageError e) {
      // Catch RuntimeException and LinkageError as well so a failure closes the socket (releasing
      // ipAcquired) instead of killing the DefaultEventExecutor worker thread, which runs tasks
      // without a try/catch.
      logger.atSevere().withCause(e).log(
          "Failed to marshal initial EPP greeting; closing connection (channelId=%s)",
          channelId(ctx));
      closeConnection(ctx);
      return;
    }
    handshakeCompleted = true;
    ctx.writeAndFlush(Unpooled.wrappedBuffer(greetingBytes));
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, ByteBuf frame) {
    // Drop pipelined frames already queued on the handler executor after closing begins, without
    // calling the quota manager, dispatching to the servlet, or writing additional responses.
    if (closing) {
      return;
    }
    if (!handshakeCompleted) {
      // If TLS completed on the event loop and a frame was queued onto the handler executor ahead
      // of the listener's onSslHandshakeComplete task, complete initialization inline so the
      // <greeting> precedes the frame's response; the late queued task becomes a no-op.
      Promise<X509Certificate> certPromise =
          ctx.channel().attr(CLIENT_CERTIFICATE_PROMISE_KEY).get();
      if (certPromise != null && certPromise.isSuccess()) {
        onSslHandshakeComplete(ctx, certPromise.getNow());
        if (closing) {
          return;
        }
      }
    }
    if (!handshakeCompleted || sslClientCertificateHash == null) {
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "Received EPP frame before TLS handshake completed; closing connection (channelId=%s)",
          channelId(ctx));
      closeConnection(ctx);
      return;
    }
    // Check quota before decoding the full frame or latching an unauthenticated <clID>.
    if (!acquireCommandQuota(ctx, frame)) {
      return;
    }
    String xml = frame.toString(UTF_8);
    extractRegistrarId(xml);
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
      processServletResponse(ctx, rsp);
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

  @VisibleForTesting
  @SuppressWarnings("FutureReturnValueIgnored")
  boolean acquireCommandQuota(ChannelHandlerContext ctx, ByteBuf frame) {
    String throttleId =
        (authenticatedRegistrarId != null) ? authenticatedRegistrarId : sslClientCertificateHash;
    if (throttleId == null) {
      logger.atWarning().atMostEvery(10, TimeUnit.SECONDS).log(
          "Missing EPP throttle identity; closing connection (channelId=%s)", channelId(ctx));
      closeConnection(ctx);
      return false;
    }
    boolean blocked = commandQuotaManager.isBlocked(throttleId);
    if (!blocked && commandQuotaManager.acquireQuota(throttleId)) {
      consecutiveQuotaRejections = 0;
      return true;
    }
    consecutiveQuotaRejections++;
    boolean shouldClose =
        blocked || consecutiveQuotaRejections >= MAX_CONSECUTIVE_THROTTLED_COMMANDS;
    String metricLabel =
        (authenticatedRegistrarId != null)
            ? authenticatedRegistrarId
            : unauthenticatedQuotaMetricLabel(throttleId);
    metrics.registerQuotaRejection("epp_command", metricLabel);
    // Decode only the trailing UTF-8 bytes (up to 4 bytes per char) without advancing readerIndex.
    int tailBytes = Math.min(frame.readableBytes(), MAX_CLTRID_SCAN_CHARS * 4);
    Optional<String> clTrid =
        extractClientTrid(frame.toString(frame.writerIndex() - tailBytes, tailBytes, UTF_8));
    String svTrid = newServerTrid();
    AuthLogBucket authBucket =
        (authenticatedRegistrarId != null)
            ? AuthLogBucket.AUTHENTICATED
            : AuthLogBucket.UNAUTHENTICATED;
    String safeRegistrar =
        sanitizeForLog(firstNonNull(authenticatedRegistrarId, "unauthenticated"));
    String safeCertHash = sanitizeForLog(firstNonNull(sslClientCertificateHash, "unknown"));
    String safeClTrid = clTrid.map(EppThrottleResponse::encodeForLog).orElse("none");
    // Keep separate log sites (each bucketed by AuthLogBucket) so 2002 floods cannot suppress 2502
    // close warnings and unauthenticated floods cannot suppress authenticated warnings. Omit raw
    // XML, raw client IP, and ctx.channel() (whose toString() embeds remote IP/port).
    if (shouldClose) {
      logger
          .atWarning()
          .atMostEvery(10, TimeUnit.SECONDS)
          .per(authBucket)
          .log(
              "EPP command quota exceeded; closing connection"
                  + " (quota=epp_command, blocked=%s, registrar=%s, certHash=%s, code=%d,"
                  + " clTRID=%s, svTRID=%s, consecutive=%d, closing=true, channelId=%s)",
              blocked,
              safeRegistrar,
              safeCertHash,
              RATE_LIMIT_CLOSING.code.code,
              safeClTrid,
              svTrid,
              consecutiveQuotaRejections,
              channelId(ctx));
      ByteBuf out = Unpooled.wrappedBuffer(buildErrorResponse(RATE_LIMIT_CLOSING, clTrid, svTrid));
      writeAndClose(ctx, out);
    } else {
      logger
          .atWarning()
          .atMostEvery(10, TimeUnit.SECONDS)
          .per(authBucket)
          .log(
              "EPP command quota exceeded"
                  + " (quota=epp_command, registrar=%s, certHash=%s, code=%d, clTRID=%s, svTRID=%s,"
                  + " consecutive=%d, closing=false, channelId=%s)",
              safeRegistrar,
              safeCertHash,
              RATE_LIMIT.code.code,
              safeClTrid,
              svTrid,
              consecutiveQuotaRejections,
              channelId(ctx));
      ByteBuf out = Unpooled.wrappedBuffer(buildErrorResponse(RATE_LIMIT, clTrid, svTrid));
      ctx.writeAndFlush(out);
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

  private void processServletResponse(ChannelHandlerContext ctx, FakeHttpServletResponse rsp) {
    if (rsp.getStatus() != HttpServletResponse.SC_OK) {
      logger.atWarning().log(
          "Unexpected non-OK EPP servlet status; closing connection (status=%d, channelId=%s)",
          rsp.getStatus(), channelId(ctx));
      closeConnection(ctx);
      return;
    }
    boolean shouldClose = "close".equals(rsp.getHeader(ProxyHttpHeaders.EPP_SESSION));
    String authRegistrarId = rsp.getHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR);
    if (!shouldClose && authRegistrarId != null && !registrarAcquired) {
      logger.atInfo().log("Registrar %s successfully authenticated", authRegistrarId);
      if (commandQuotaManager.isBlocked(authRegistrarId)) {
        metrics.registerQuotaRejection("epp_command", authRegistrarId);
        ResponseTrids trids = extractResponseTrids(rsp.getPayload());
        String svTrid = newServerTrid();
        // Log unconditionally so every 1000 -> 2502 login override and both transaction IDs are
        // retained for auditing and troubleshooting.
        logger.atWarning().log(
            "EPP registrar blocked by quota; closing connection"
                + " (quota=epp_command, blocked=true, registrar=%s, certHash=%s, code=%d,"
                + " clTRID=%s, svTRID=%s, overriddenSvTRID=%s, closing=true, channelId=%s)",
            sanitizeForLog(authRegistrarId),
            sanitizeForLog(firstNonNull(sslClientCertificateHash, "unknown")),
            RATE_LIMIT_CLOSING.code.code,
            trids.clientTrid().map(EppThrottleResponse::encodeForLog).orElse("none"),
            svTrid,
            trids.serverTrid().map(EppThrottleResponse::encodeForLog).orElse("none"),
            channelId(ctx));
        ByteBuf out =
            Unpooled.wrappedBuffer(
                buildErrorResponse(RATE_LIMIT_CLOSING, trids.clientTrid(), svTrid));
        writeAndClose(ctx, out);
        return;
      }
      if (!localConnectionLimiter.acquireRegistrar(authRegistrarId)) {
        metrics.registerQuotaRejection("epp_connection_registrar", authRegistrarId);
        ResponseTrids trids = extractResponseTrids(rsp.getPayload());
        String svTrid = newServerTrid();
        // Log unconditionally so every 1000 -> 2502 login override and both transaction IDs are
        // retained for auditing and troubleshooting.
        logger.atWarning().log(
            "EPP connection quota exceeded"
                + " (quota=epp_connection_registrar, registrar=%s, certHash=%s, code=%d,"
                + " clTRID=%s, svTRID=%s, overriddenSvTRID=%s, closing=true, channelId=%s)",
            sanitizeForLog(authRegistrarId),
            sanitizeForLog(firstNonNull(sslClientCertificateHash, "unknown")),
            SESSION_LIMIT_CLOSING.code.code,
            trids.clientTrid().map(EppThrottleResponse::encodeForLog).orElse("none"),
            svTrid,
            trids.serverTrid().map(EppThrottleResponse::encodeForLog).orElse("none"),
            channelId(ctx));
        ByteBuf out =
            Unpooled.wrappedBuffer(
                buildErrorResponse(SESSION_LIMIT_CLOSING, trids.clientTrid(), svTrid));
        writeAndClose(ctx, out);
        return;
      }
      registrarAcquired = true;
      authenticatedRegistrarId = authRegistrarId;
      registrarId = authRegistrarId;
      cancelPreLoginTimeout();
    }

    // Store the session cookie only on non-closing responses after quota and acquireRegistrar
    // checks succeed so a rejected or closing session never retains a cookie.
    String setCookie = rsp.getHeader("Set-Cookie");
    if (!shouldClose && setCookie != null) {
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

  @SuppressWarnings("FutureReturnValueIgnored")
  private void writeAndClose(ChannelHandlerContext ctx, ByteBuf out) {
    closing = true;
    cancelPreLoginTimeout();
    ctx.channel().config().setAutoRead(false);
    int timeoutSeconds =
        preLoginReadTimeoutSeconds > 0
            ? Math.min(CLOSE_FLUSH_TIMEOUT_SECONDS, preLoginReadTimeoutSeconds)
            : CLOSE_FLUSH_TIMEOUT_SECONDS;
    ScheduledFuture<?> closeDeadline =
        ctx.channel()
            .eventLoop()
            .schedule(
                () -> {
                  ctx.close();
                },
                timeoutSeconds,
                TimeUnit.SECONDS);
    ctx.writeAndFlush(out)
        .addListener(
            (ChannelFutureListener)
                future -> {
                  closeDeadline.cancel(false);
                  future.channel().close();
                });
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

  private String unauthenticatedQuotaMetricLabel(String certHash) {
    // Bound metric cardinality by collapsing unconfigured client certificates into "default".
    return commandQuotaManager.hasCustomQuota(certHash) ? certHash : "default";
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
