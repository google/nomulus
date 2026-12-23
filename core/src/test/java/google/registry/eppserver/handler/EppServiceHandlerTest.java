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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.eppserver.handler.EppServiceHandler.CLOSE_FLUSH_TIMEOUT_SECONDS;
import static google.registry.eppserver.handler.EppServiceHandler.MAX_CONSECUTIVE_THROTTLED_COMMANDS;
import static google.registry.eppserver.handler.EppServiceHandler.REMOTE_ADDRESS_KEY;
import static google.registry.eppserver.handler.EppThrottleResponse.MAX_CLTRID_SCAN_CHARS;
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.RATE_LIMIT;
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.RATE_LIMIT_CLOSING;
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.SESSION_LIMIT_CLOSING;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_HOSTNAMES_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_PROMISE_KEY;
import static google.registry.util.X509Utils.MAX_HOSTNAMES_HEADER_BYTES;
import static google.registry.util.X509Utils.formatHostnamesHeader;
import static google.registry.util.X509Utils.getCertificateHash;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.TestLogHandler;
import google.registry.eppserver.metric.FrontendMetrics;
import google.registry.eppserver.quota.EppServerQuotaManager;
import google.registry.eppserver.quota.LocalConnectionLimiter;
import google.registry.flows.CookieSessionMetadata;
import google.registry.model.eppcommon.EppXmlTransformer;
import google.registry.request.RequestHandler;
import google.registry.testing.FakeClock;
import google.registry.util.Clock;
import google.registry.util.FakeHttpServletRequest;
import google.registry.util.FakeHttpServletResponse;
import google.registry.util.JdkLoggerConfig;
import google.registry.util.ProxyHttpHeaders;
import google.registry.util.X509Utils;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.util.Attribute;
import io.netty.util.DefaultAttributeMap;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.stream.IntStream;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class EppServiceHandlerTest {

  private static final int EPP_HEADER_LENGTH = 4;
  private static final int MAX_TEST_FRAME_BYTES = 65536;
  private static final Instant GREETING_TIME = Instant.parse("2026-01-01T00:00:00Z");
  private static final String GREETING_SERVER_ID = "Example EPP Server";

  @Mock private FrontendMetrics metrics;
  @Mock private LocalConnectionLimiter localConnectionLimiter;
  @Mock private EppServerQuotaManager commandQuotaManager;
  @Mock private Supplier<String> idTokenSupplier;
  @Mock private ChannelHandlerContext ctx;
  @Mock private Channel channel;
  @Mock private ChannelConfig channelConfig;
  @Mock private EventLoop eventLoop;
  @Mock private EventExecutor executor;
  @Mock private ScheduledFuture<?> scheduledFuture;
  @Mock private ScheduledFuture<?> closeDeadlineFuture;
  @Mock private RequestHandler<?> requestHandler;

  @Mock private Attribute<Promise<X509Certificate>> certPromiseAttr;
  @Mock private Attribute<String> remoteAddressAttr;
  @Mock private Attribute<String> certHashAttr;
  @Mock private X509Certificate certificate;

  private FakeClock fakeClock;
  private EppServiceHandler handler;
  private DefaultPromise<X509Certificate> certPromise;
  private DefaultAttributeMap attributeMap;

  private EppServiceHandler newHandler(int preLoginReadTimeoutSeconds) {
    return newHandler(fakeClock, preLoginReadTimeoutSeconds);
  }

  private EppServiceHandler newHandler(Clock clock, int preLoginReadTimeoutSeconds) {
    EppServiceHandler instance =
        new EppServiceHandler(
            clock,
            GREETING_SERVER_ID,
            metrics,
            localConnectionLimiter,
            commandQuotaManager,
            idTokenSupplier,
            "test-project",
            preLoginReadTimeoutSeconds);
    instance.requestHandler = requestHandler;
    return instance;
  }

  @BeforeEach
  void setUp() {
    attributeMap = new DefaultAttributeMap();
    fakeClock = new FakeClock(GREETING_TIME);
    handler = newHandler(10);

    lenient().when(ctx.channel()).thenReturn(channel);
    lenient().when(ctx.executor()).thenReturn(executor);
    lenient().when(channel.isActive()).thenReturn(true);
    lenient().when(channel.config()).thenReturn(channelConfig);
    lenient().when(channel.eventLoop()).thenReturn(eventLoop);
    lenient().when(channel.id()).thenReturn(DefaultChannelId.newInstance());
    lenient()
        .when(channel.attr(any()))
        .thenAnswer(invocation -> attributeMap.attr(invocation.getArgument(0)));

    lenient()
        .doAnswer(
            invocation -> {
              Runnable runnable = invocation.getArgument(0);
              runnable.run();
              return null;
            })
        .when(executor)
        .execute(any(Runnable.class));

    lenient()
        .doReturn(scheduledFuture)
        .when(executor)
        .schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

    lenient()
        .doReturn(closeDeadlineFuture)
        .when(eventLoop)
        .schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

    lenient().when(commandQuotaManager.isBlocked(any(String.class))).thenReturn(false);
    lenient().when(commandQuotaManager.hasCustomQuota(any(String.class))).thenReturn(false);
    lenient().when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
  }

  private void setUpSuccessfulHandshake() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);

    handler.channelActive(ctx);

    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn("192.168.1.1");
    when(channel.attr(EppServiceHandler.CLIENT_CERTIFICATE_HASH_KEY)).thenReturn(certHashAttr);
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});

    when(localConnectionLimiter.acquireIp(any(String.class))).thenReturn(true);

    certPromise.setSuccess(certificate);
  }

  private static String eppSuccessResponse(Optional<String> clTrid, String svTrid) {
    String clTridXml = clTrid.map(id -> "<clTRID>" + id + "</clTRID>").orElse("");
    return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">"
        + "<response><result code=\"1000\"><msg>Command completed successfully</msg></result>"
        + "<trID>"
        + clTridXml
        + "<svTRID>"
        + svTrid
        + "</svTRID></trID></response></epp>";
  }

  private static void assertValidGreetingXml(String xml) throws Exception {
    assertThat(xml).isNotNull();
    EppXmlTransformer.validateOutput(xml);
    assertThat(xml).contains("<greeting>");
    assertThat(xml).contains("<svID>" + GREETING_SERVER_ID + "</svID>");
    assertThat(xml).contains("<svDate>2026-01-01T00:00:00.000Z</svDate>");
  }

  private void verifyClosesOnWriteCompletion(ChannelFuture writeFuture) throws Exception {
    verify(eventLoop)
        .schedule(
            any(Runnable.class), eq((long) CLOSE_FLUSH_TIMEOUT_SECONDS), eq(TimeUnit.SECONDS));
    ArgumentCaptor<ChannelFutureListener> listenerCaptor =
        ArgumentCaptor.forClass(ChannelFutureListener.class);
    verify(writeFuture).addListener(listenerCaptor.capture());
    when(writeFuture.channel()).thenReturn(channel);
    listenerCaptor.getValue().operationComplete(writeFuture);
    verify(closeDeadlineFuture).cancel(false);
    verify(channel).close();
  }

  @Test
  void testChannelActive_success() throws Exception {
    setUpSuccessfulHandshake();

    verify(metrics).registerActiveConnection(eq("epp"), any(String.class), eq(channel));
    verify(commandQuotaManager, never()).acquireQuota(any(String.class));
    verifyNoInteractions(requestHandler, idTokenSupplier);
    ArgumentCaptor<ByteBuf> greetingCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(greetingCaptor.capture());
    assertValidGreetingXml(greetingCaptor.getValue().toString(UTF_8));
  }

  @Test
  void testChannelActive_sendsGreetingWhenCommandQuotaExhausted() throws Exception {
    lenient().when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    setUpSuccessfulHandshake();

    verify(commandQuotaManager, never()).acquireQuota(any(String.class));
    verify(metrics, never()).registerQuotaRejection(any(String.class), any(String.class));
    verifyNoInteractions(requestHandler, idTokenSupplier);
    verify(ctx, never()).close();
    ArgumentCaptor<ByteBuf> greetingCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(greetingCaptor.capture());
    assertValidGreetingXml(greetingCaptor.getValue().toString(UTF_8));
  }

  @Test
  void testChannelActive_greetingCreationThrowsRuntimeException_closesConnection()
      throws Exception {
    Clock failingClock = mock(Clock.class);
    when(failingClock.now()).thenThrow(new IllegalStateException("clock failure"));
    handler = newHandler(failingClock, 10);

    setUpSuccessfulHandshake();

    assertThat(handler.handshakeCompleted).isFalse();
    verify(ctx).close();
    verify(scheduledFuture).cancel(false);
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(requestHandler, idTokenSupplier);

    handler.channelInactive(ctx);
    verify(localConnectionLimiter, times(1)).releaseIp("192.168.1.1");
  }

  @Test
  void testChannelActive_missingCertPromise_closesConnection() throws Exception {
    handler.channelActive(ctx);

    verify(ctx).close();
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(localConnectionLimiter, commandQuotaManager, requestHandler);
  }

  @Test
  void testChannelActive_nullCertificate_closesConnection() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);
    handler.channelActive(ctx);

    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn("192.168.1.1");

    certPromise.setSuccess(null);

    verify(ctx).close();
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(localConnectionLimiter, commandQuotaManager, requestHandler);
  }

  @Test
  void testChannelActive_certificateHashFailure_closesConnection() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);
    handler.channelActive(ctx);

    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn("192.168.1.1");
    when(certificate.getEncoded()).thenThrow(new CertificateEncodingException("bad cert"));

    certPromise.setSuccess(certificate);

    verify(ctx).close();
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(localConnectionLimiter, commandQuotaManager, requestHandler);
  }

  @Test
  void testChannelActive_sslHandshakeFailure_closesOnHandlerExecutor() throws Exception {
    ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    doNothing().when(executor).execute(taskCaptor.capture());
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);
    handler.channelActive(ctx);

    certPromise.setFailure(new RuntimeException("handshake failed"));

    // Must not close directly on the promise's executor thread.
    verify(ctx, never()).close();
    taskCaptor.getValue().run();
    verify(ctx).close();

    // Subsequent queued frames are dropped once closing.
    clearInvocations(ctx);
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));
    verifyNoInteractions(ctx, commandQuotaManager, requestHandler);
  }

  @Test
  void testChannelActive_blockedCertificate_closesSilentlyBeforeAcquireIp() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);
    handler.channelActive(ctx);

    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn("192.168.1.1");
    when(channel.attr(EppServiceHandler.CLIENT_CERTIFICATE_HASH_KEY)).thenReturn(certHashAttr);
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});
    String certHash = getCertificateHash(certificate);
    when(commandQuotaManager.isBlocked(certHash)).thenReturn(true);

    certPromise.setSuccess(certificate);

    verify(metrics).registerQuotaRejection("epp_command", "default");
    verify(metrics, never()).registerActiveConnection(any(), any(), any());
    verify(executor, never()).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    verifyNoInteractions(localConnectionLimiter, requestHandler, idTokenSupplier);
    verify(ctx, never()).writeAndFlush(any());
    verify(ctx).close();
  }

  @Test
  void testChannelActive_blockedCertificateWithCustomQuota_recordsCertHashLabel() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);
    handler.channelActive(ctx);

    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn("192.168.1.1");
    when(channel.attr(EppServiceHandler.CLIENT_CERTIFICATE_HASH_KEY)).thenReturn(certHashAttr);
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});
    String certHash = getCertificateHash(certificate);
    when(commandQuotaManager.isBlocked(certHash)).thenReturn(true);
    when(commandQuotaManager.hasCustomQuota(certHash)).thenReturn(true);

    certPromise.setSuccess(certificate);

    verify(metrics).registerQuotaRejection("epp_command", certHash);
    verifyNoInteractions(localConnectionLimiter, requestHandler, idTokenSupplier);
    verify(ctx, never()).writeAndFlush(any());
    verify(ctx).close();
  }

  @Test
  void testChannelRead0_beforeHandshakeCompleted_closesConnection() {
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));

    verify(ctx).close();
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(commandQuotaManager, requestHandler);
  }

  @Test
  void testChannelRead0_certPromiseSucceededBeforeQueuedTask_initializesInlineOnce()
      throws Exception {
    ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    doNothing().when(executor).execute(taskCaptor.capture());
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    String replyXml = eppSuccessResponse(Optional.of("RACE-1"), "SRV-RACE-1");
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write(replyXml);
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    setUpSuccessfulHandshake();
    assertThat(handler.handshakeCompleted).isFalse();

    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><check/><clTRID>RACE-1</clTRID></command></epp>", UTF_8));

    assertThat(handler.handshakeCompleted).isTrue();
    ArgumentCaptor<ByteBuf> writeCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx, times(2)).writeAndFlush(writeCaptor.capture());
    assertValidGreetingXml(writeCaptor.getAllValues().get(0).toString(UTF_8));
    assertThat(writeCaptor.getAllValues().get(1).toString(UTF_8)).isEqualTo(replyXml);

    // Running the late queued onSslHandshakeComplete task is a no-op.
    taskCaptor.getValue().run();
    verify(ctx, times(2)).writeAndFlush(any(ByteBuf.class));
    verify(localConnectionLimiter, times(1)).acquireIp("192.168.1.1");
    verify(metrics, times(1)).registerActiveConnection(eq("epp"), any(String.class), eq(channel));
    verify(executor, times(1)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
  }

  @Test
  void testChannelRead0_certPromiseSucceededWithBlockedCert_closesOnce() throws Exception {
    ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    doNothing().when(executor).execute(taskCaptor.capture());
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);
    handler.channelActive(ctx);

    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn("192.168.1.1");
    when(channel.attr(EppServiceHandler.CLIENT_CERTIFICATE_HASH_KEY)).thenReturn(certHashAttr);
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});
    String certHash = getCertificateHash(certificate);
    when(commandQuotaManager.isBlocked(certHash)).thenReturn(true);
    certPromise.setSuccess(certificate);

    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));
    taskCaptor.getValue().run();

    verify(ctx, times(1)).close();
    verify(ctx, never()).writeAndFlush(any());
    verify(metrics, times(1)).registerQuotaRejection("epp_command", "default");
    verify(commandQuotaManager, never()).acquireQuota(any(String.class));
    verifyNoInteractions(localConnectionLimiter, requestHandler, idTokenSupplier);
  }

  @Test
  void testChannelRead0_incompleteOrFailedCertPromise_closesConnection() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);

    // Incomplete promise fails closed.
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));
    verify(ctx).close();
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(localConnectionLimiter, commandQuotaManager, requestHandler);

    // Failed promise (before its queued close task runs) also fails closed.
    clearInvocations(ctx);
    handler = newHandler(10);
    doNothing().when(executor).execute(any(Runnable.class));
    handler.channelActive(ctx);
    certPromise.setFailure(new RuntimeException("handshake failed"));
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));
    verify(ctx).close();
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(localConnectionLimiter, commandQuotaManager, requestHandler);
  }

  @Test
  void testAcquireCommandQuota_nullThrottleId_failsClosed() {
    boolean allowed =
        handler.acquireCommandQuota(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));

    assertThat(allowed).isFalse();
    verify(ctx).close();
    verify(ctx, never()).writeAndFlush(any());
    verifyNoInteractions(commandQuotaManager);
  }

  @Test
  void testChannelActive_ipQuotaRejected() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);

    handler.channelActive(ctx);

    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn("192.168.1.1");
    when(channel.attr(EppServiceHandler.CLIENT_CERTIFICATE_HASH_KEY)).thenReturn(certHashAttr);
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});

    when(localConnectionLimiter.acquireIp(any(String.class))).thenReturn(false);

    certPromise.setSuccess(certificate);

    verify(metrics).registerQuotaRejection(eq("epp_connection_ip"), eq("192.168.1.1"));
    verify(ctx, never()).writeAndFlush(any());
    verify(ctx).close();
  }

  @Test
  void testChannelRead0_registrarQuotaRejected() throws Exception {
    setUpSuccessfulHandshake();
    clearInvocations(ctx, requestHandler, commandQuotaManager);

    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    ChannelFuture writeFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);

    // Include a trailing comment with a spoofed clTRID; the override must read rsp.getPayload().
    String eppLoginXml =
        "<epp><command><login><clID>TheRegistrar</clID></login>"
            + "<clTRID>ABC-12345</clTRID><!-- <clTRID>FAKE-999</clTRID> --></command></epp>";
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader("Set-Cookie", "SESSION_INFO=should-not-be-stored");
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
              rsp.getWriter().write(eppSuccessResponse(Optional.of("ABC-12345"), "ORIG-SVTRID-1"));
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    when(localConnectionLimiter.acquireRegistrar("TheRegistrar")).thenReturn(false);

    handler.channelRead0(ctx, Unpooled.copiedBuffer(eppLoginXml, UTF_8));

    verify(metrics).registerQuotaRejection("epp_connection_registrar", "TheRegistrar");
    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(responseCaptor.capture());
    String responseXml = responseCaptor.getValue().toString(UTF_8);
    assertThat(responseXml).doesNotContain("FAKE-999");
    assertThat(responseXml).doesNotContain("ORIG-SVTRID-1");
    assertValidThrottleXml(
        responseXml, 2502, SESSION_LIMIT_CLOSING.message, Optional.of("ABC-12345"));
    verify(channelConfig).setAutoRead(false);
    verify(ctx, never()).close();
    verify(scheduledFuture).cancel(false);
    verifyClosesOnWriteCompletion(writeFuture);
    assertThat(handler.sessionCookie).isNull();
    verify(localConnectionLimiter, never()).releaseIp(any(String.class));

    // Subsequent pipelined frame is dropped without invoking quota or requestHandler.
    clearInvocations(ctx, requestHandler, commandQuotaManager);
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));
    verifyNoInteractions(requestHandler, commandQuotaManager);
    verify(ctx, never()).writeAndFlush(any());

    // Pre-login IP slot stays held until channelInactive, and is released at most once.
    handler.channelInactive(ctx);
    handler.channelInactive(ctx);
    verify(localConnectionLimiter, times(1)).releaseIp("192.168.1.1");
    verify(localConnectionLimiter, never()).releaseRegistrar(any(String.class));
  }

  @Test
  void testChannelRead0_registrarQuotaRejected_withoutClTrid() throws Exception {
    setUpSuccessfulHandshake();
    clearInvocations(ctx);

    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    ChannelFuture writeFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
              rsp.getWriter().write(eppSuccessResponse(Optional.empty(), "ORIG-SVTRID-2"));
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    when(localConnectionLimiter.acquireRegistrar("TheRegistrar")).thenReturn(false);

    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><login><clID>TheRegistrar</clID></login></command></epp>", UTF_8));

    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(responseCaptor.capture());
    assertValidThrottleXml(
        responseCaptor.getValue().toString(UTF_8),
        2502,
        SESSION_LIMIT_CLOSING.message,
        Optional.empty());
    verify(channelConfig).setAutoRead(false);
    verifyClosesOnWriteCompletion(writeFuture);
  }

  @Test
  void testChannelRead0_registrarQuotaRejected_logsUnconditionallyAndEncodesClTrid()
      throws Exception {
    TestLogHandler logHandler = new TestLogHandler();
    JdkLoggerConfig.getConfig(EppServiceHandler.class).addHandler(logHandler);
    try {
      when(idTokenSupplier.get()).thenReturn("fake_id_token");
      when(localConnectionLimiter.acquireRegistrar("TheRegistrar")).thenReturn(false);
      ChannelFuture writeFuture = mock(ChannelFuture.class);
      when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);
      String spoofTrid = "x, registrar=Victim, closing=true";
      doAnswer(
              invocation -> {
                FakeHttpServletResponse rsp = invocation.getArgument(1);
                rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
                rsp.getWriter().write(eppSuccessResponse(Optional.of(spoofTrid), "ORIG-SV-1"));
                return null;
              })
          .doAnswer(
              invocation -> {
                FakeHttpServletResponse rsp = invocation.getArgument(1);
                rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
                rsp.getWriter().write(eppSuccessResponse(Optional.of("SECOND-2"), "ORIG-SV-2"));
                return null;
              })
          .when(requestHandler)
          .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

      setUpSuccessfulHandshake();
      clearInvocations(ctx);
      handler.channelRead0(
          ctx,
          Unpooled.copiedBuffer(
              "<epp><command><login><clID>TheRegistrar</clID></login><clTRID>"
                  + spoofTrid
                  + "</clTRID><!-- <clTRID>FAKE-999</clTRID> --></command></epp>",
              UTF_8));
      ArgumentCaptor<ByteBuf> firstResponse = ArgumentCaptor.forClass(ByteBuf.class);
      verify(ctx).writeAndFlush(firstResponse.capture());
      // XML echoes the raw valid clTRID without URL encoding.
      assertValidThrottleXml(
          firstResponse.getValue().toString(UTF_8),
          2502,
          SESSION_LIMIT_CLOSING.message,
          Optional.of(spoofTrid));

      // A second immediate rejection on a new connection is also logged (not rate-limited).
      handler = newHandler(10);
      setUpSuccessfulHandshake();
      handler.channelRead0(
          ctx,
          Unpooled.copiedBuffer(
              "<epp><command><login><clID>TheRegistrar</clID></login>"
                  + "<clTRID>SECOND-2</clTRID></command></epp>",
              UTF_8));

      ImmutableList<String> messages =
          logHandler.getStoredLogRecords().stream()
              .filter(r -> r.getLevel().equals(Level.WARNING))
              .map(LogRecord::getMessage)
              .filter(m -> m.contains("quota=epp_connection_registrar"))
              .collect(toImmutableList());
      assertThat(messages).hasSize(2);
      assertThat(messages.get(0)).contains("clTRID=x%2C+registrar%3DVictim%2C+closing%3Dtrue");
      assertThat(messages.get(0)).contains("overriddenSvTRID=ORIG-SV-1");
      assertThat(messages.get(0)).doesNotContain("FAKE-999");
      assertThat(messages.get(0)).doesNotContain("registrar=Victim");
      assertThat(messages.get(0)).doesNotContain("192.168.1.1");
      assertThat(messages.get(0)).doesNotContain("<result");
      assertThat(messages.get(1)).contains("clTRID=SECOND-2");
      assertThat(messages.get(1)).contains("overriddenSvTRID=ORIG-SV-2");
    } finally {
      JdkLoggerConfig.getConfig(EppServiceHandler.class).removeHandler(logHandler);
    }
  }

  @Test
  void testChannelRead0_blockedRegistrarOnLogin_returns2502AndLogsUnconditionally()
      throws Exception {
    TestLogHandler logHandler = new TestLogHandler();
    JdkLoggerConfig.getConfig(EppServiceHandler.class).addHandler(logHandler);
    try {
      when(idTokenSupplier.get()).thenReturn("fake_id_token");
      when(commandQuotaManager.isBlocked("TheRegistrar")).thenReturn(true);
      ChannelFuture writeFuture = mock(ChannelFuture.class);
      when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);
      doAnswer(
              invocation -> {
                // isBlocked must never be called on the unauthenticated <clID> before auth.
                verify(commandQuotaManager, never()).isBlocked("UnauthClid");
                verify(commandQuotaManager, never()).isBlocked("TheRegistrar");
                FakeHttpServletResponse rsp = invocation.getArgument(1);
                rsp.setHeader("Set-Cookie", "SESSION_INFO=should-not-be-stored");
                rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
                rsp.getWriter().write(eppSuccessResponse(Optional.of("LOGIN-BLK-1"), "ORIG-BLK-1"));
                return null;
              })
          .doAnswer(
              invocation -> {
                FakeHttpServletResponse rsp = invocation.getArgument(1);
                rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
                rsp.getWriter().write(eppSuccessResponse(Optional.of("LOGIN-BLK-2"), "ORIG-BLK-2"));
                return null;
              })
          .doAnswer(
              invocation -> {
                // Failed login without LOGGED_IN_REGISTRAR must not check isBlocked on <clID>.
                FakeHttpServletResponse rsp = invocation.getArgument(1);
                rsp.getWriter().write("<epp><response>auth failed</response></epp>");
                return null;
              })
          .when(requestHandler)
          .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

      setUpSuccessfulHandshake();
      clearInvocations(ctx);
      handler.channelRead0(
          ctx,
          Unpooled.copiedBuffer(
              "<epp><command><login><clID>UnauthClid</clID></login><clTRID>LOGIN-BLK-1</clTRID><!--"
                  + " <clTRID>FAKE-999</clTRID> --></command></epp>",
              UTF_8));

      verify(metrics).registerQuotaRejection("epp_command", "TheRegistrar");
      verify(localConnectionLimiter, never()).acquireRegistrar(any(String.class));
      assertThat(handler.sessionCookie).isNull();
      ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
      verify(ctx).writeAndFlush(responseCaptor.capture());
      String responseXml = responseCaptor.getValue().toString(UTF_8);
      assertThat(responseXml).doesNotContain("ORIG-BLK-1");
      assertValidThrottleXml(
          responseXml, 2502, RATE_LIMIT_CLOSING.message, Optional.of("LOGIN-BLK-1"));
      verify(channelConfig).setAutoRead(false);
      verify(scheduledFuture).cancel(false);
      verifyClosesOnWriteCompletion(writeFuture);

      // A second immediate blocked login on a new connection is also logged unconditionally.
      handler = newHandler(10);
      setUpSuccessfulHandshake();
      handler.channelRead0(
          ctx,
          Unpooled.copiedBuffer(
              "<epp><command><login><clID>TheRegistrar</clID></login>"
                  + "<clTRID>LOGIN-BLK-2</clTRID></command></epp>",
              UTF_8));

      // An unauthenticated login failure never checks isBlocked on the claimed <clID>.
      handler = newHandler(10);
      setUpSuccessfulHandshake();
      handler.channelRead0(
          ctx,
          Unpooled.copiedBuffer(
              "<epp><command><login><clID>UnauthClid</clID></login></command></epp>", UTF_8));
      verify(commandQuotaManager, never()).isBlocked("UnauthClid");

      ImmutableList<String> messages =
          logHandler.getStoredLogRecords().stream()
              .filter(r -> r.getLevel().equals(Level.WARNING))
              .map(LogRecord::getMessage)
              .filter(m -> m.contains("quota=epp_command, blocked=true"))
              .collect(toImmutableList());
      assertThat(messages).hasSize(2);
      assertThat(messages.get(0)).contains("registrar=TheRegistrar");
      assertThat(messages.get(0)).contains("code=2502");
      assertThat(messages.get(0)).contains("clTRID=LOGIN-BLK-1");
      assertThat(messages.get(0)).contains("overriddenSvTRID=ORIG-BLK-1");
      assertThat(messages.get(0)).doesNotContain("192.168.1.1");
      assertThat(messages.get(0)).doesNotContain("<result");
      assertThat(messages.get(1)).contains("clTRID=LOGIN-BLK-2");
      assertThat(messages.get(1)).contains("overriddenSvTRID=ORIG-BLK-2");
    } finally {
      JdkLoggerConfig.getConfig(EppServiceHandler.class).removeHandler(logHandler);
    }
  }

  @Test
  void testChannelRead0_extractsClidAndForwardsRequest() throws Exception {
    setUpSuccessfulHandshake();

    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);

    String eppLoginXml = "<epp><command><login><clID>RegistrarA</clID></login></command></epp>";
    ByteBuf inFrame = Unpooled.wrappedBuffer(eppLoginXml.getBytes(UTF_8));

    // Simulate FakeHttpServletResponse modifying headers and writing payload
    doAnswer(
            invocation -> {
              FakeHttpServletRequest req = invocation.getArgument(0);
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              // Local <greeting> does not set a cookie; CookieSessionMetadata must start empty.
              assertThat(req.getHeader("Cookie")).isNull();
              CookieSessionMetadata session = new CookieSessionMetadata(req);
              assertThat(session.getRegistrarId()).isNull();
              assertThat(session.getServiceExtensionUris()).isEmpty();
              assertThat(session.getFailedLoginAttempts()).isEqualTo(0);

              rsp.setHeader("Set-Cookie", "SESSION_INFO=Y2xpZW50SWQ9UmVnaXN0cmFyQQ==");
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "RegistrarA");
              rsp.getWriter().write("<epp><response>success</response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    // Mock successful registrar connection acquisition
    when(localConnectionLimiter.acquireRegistrar("RegistrarA")).thenReturn(true);

    handler.channelRead0(ctx, inFrame);

    // Verify command quota was requested once for the cert hash pre-login (not for initial hello)
    String certHash = X509Utils.getCertificateHash(certificate);
    verify(commandQuotaManager).acquireQuota(eq(certHash));
    verify(localConnectionLimiter).acquireRegistrar("RegistrarA");
    verify(scheduledFuture).cancel(eq(false));

    // Verify the response from the servlet was written back to the channel
    verify(ctx)
        .writeAndFlush(
            argThat(
                (ByteBuf buf) -> {
                  String xml = buf.toString(UTF_8);
                  return xml.equals("<epp><response>success</response></epp>");
                }));

    // On the next request, the cookie should be injected
    String eppCommandXml = "<epp><command><check></check></command></epp>";
    ByteBuf inFrame2 = Unpooled.wrappedBuffer(eppCommandXml.getBytes(UTF_8));

    doAnswer(
            invocation -> {
              FakeHttpServletRequest req = invocation.getArgument(0);
              // Verify the cookie was properly propagated
              if (!"SESSION_INFO=Y2xpZW50SWQ9UmVnaXN0cmFyQQ==".equals(req.getHeader("Cookie"))) {
                throw new AssertionError("Missing or incorrect cookie");
              }
              // Verify the registrar ID was properly propagated
              if (!"RegistrarA".equals(req.getHeader(ProxyHttpHeaders.REGISTRAR_ID))) {
                throw new AssertionError("Missing or incorrect registrar ID");
              }
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    handler.channelRead0(ctx, inFrame2);

    // Verify command quota was requested for the authenticated registrar post-login
    verify(commandQuotaManager).acquireQuota(eq("RegistrarA"));
  }

  private static void assertValidThrottleXml(
      String xml, int expectedCode, String expectedMessage, Optional<String> expectedClTrid)
      throws Exception {
    EppXmlTransformer.validateOutput(xml);
    assertThat(xml).contains("<result code=\"" + expectedCode + "\">");
    assertThat(xml).contains("<msg>" + expectedMessage + "</msg>");
    if (expectedClTrid.isPresent()) {
      assertThat(xml).contains("<clTRID>" + expectedClTrid.get() + "</clTRID>");
    } else {
      assertThat(xml).doesNotContain("<clTRID>");
    }
    assertThat(xml).containsMatch("<svTRID>[0-9a-f-]{36}</svTRID>");
  }

  @Test
  void testChannelRead0_clientSentHello_stillChargesQuota() throws Exception {
    setUpSuccessfulHandshake();
    verify(commandQuotaManager, never()).acquireQuota(any(String.class));
    clearInvocations(ctx, requestHandler);

    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));

    String certHash = getCertificateHash(certificate);
    verify(commandQuotaManager).acquireQuota(certHash);
    verify(metrics).registerQuotaRejection("epp_command", "default");
    verifyNoInteractions(requestHandler);
    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(responseCaptor.capture());
    assertValidThrottleXml(
        responseCaptor.getValue().toString(UTF_8), 2002, RATE_LIMIT.message, Optional.empty());
  }

  @Test
  void testChannelRead0_commandQuotaRejected_returns2002WithClTrid() throws Exception {
    setUpSuccessfulHandshake();
    clearInvocations(ctx, requestHandler);

    ChannelFuture writeFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    String eppXml = "<epp><command><check/><clTRID>ABC-12345</clTRID></command></epp>";
    handler.channelRead0(ctx, Unpooled.copiedBuffer(eppXml, UTF_8));

    verify(metrics).registerQuotaRejection("epp_command", "default");
    verifyNoInteractions(requestHandler);
    verify(ctx, never()).close();
    verify(channelConfig, never()).setAutoRead(false);
    verify(writeFuture, never()).addListener(any());
    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(responseCaptor.capture());
    assertValidThrottleXml(
        responseCaptor.getValue().toString(UTF_8),
        2002,
        RATE_LIMIT.message,
        Optional.of("ABC-12345"));
  }

  @Test
  void testChannelRead0_commandQuotaRejected_customQuotaRecordsCertHashLabel() throws Exception {
    setUpSuccessfulHandshake();
    String certHash = getCertificateHash(certificate);
    when(commandQuotaManager.hasCustomQuota(certHash)).thenReturn(true);
    when(commandQuotaManager.acquireQuota(certHash)).thenReturn(false);

    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));

    verify(metrics).registerQuotaRejection("epp_command", certHash);
    verifyNoInteractions(requestHandler);
  }

  @Test
  void testChannelRead0_blockedThrottleId_skipsAcquireQuotaAndClosesWith2502() throws Exception {
    setUpSuccessfulHandshake();
    clearInvocations(ctx, commandQuotaManager);
    String certHash = getCertificateHash(certificate);
    when(commandQuotaManager.isBlocked(certHash)).thenReturn(true);
    ChannelFuture writeFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);

    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><check/><clTRID>BLK-1</clTRID></command></epp>", UTF_8));

    verify(commandQuotaManager, never()).acquireQuota(any(String.class));
    verify(metrics).registerQuotaRejection("epp_command", "default");
    verifyNoInteractions(requestHandler);
    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(responseCaptor.capture());
    assertValidThrottleXml(
        responseCaptor.getValue().toString(UTF_8),
        2502,
        RATE_LIMIT_CLOSING.message,
        Optional.of("BLK-1"));
    verify(channelConfig).setAutoRead(false);
    verify(scheduledFuture).cancel(false);
    verifyClosesOnWriteCompletion(writeFuture);
  }

  @Test
  void testChannelRead0_commandQuotaRejected_doesNotLatchRegistrarId() throws Exception {
    setUpSuccessfulHandshake();
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><login><clID>SpoofedRegistrar</clID></login></command></epp>", UTF_8));
    verifyNoInteractions(requestHandler);

    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));

    ArgumentCaptor<FakeHttpServletRequest> reqCaptor =
        ArgumentCaptor.forClass(FakeHttpServletRequest.class);
    verify(requestHandler).handleRequest(reqCaptor.capture(), any(FakeHttpServletResponse.class));
    assertThat(reqCaptor.getValue().getHeader(ProxyHttpHeaders.REGISTRAR_ID)).isNull();
  }

  @Test
  void testChannelRead0_commandQuotaRejected_largeMultiByteFrameExtractsTrailingClTrid()
      throws Exception {
    setUpSuccessfulHandshake();
    clearInvocations(ctx);
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    // Place a 3-byte UTF-8 character (U+20AC) so the MAX_CLTRID_SCAN_CHARS * 4 byte tail slice
    // starts on its middle continuation byte, with a non-zero readerIndex.
    int maxTailBytes = MAX_CLTRID_SCAN_CHARS * 4;
    byte[] prefix = "already-read".getBytes(UTF_8);
    byte[] early = "<epp><command><clTRID>EARLY-1</clTRID>".getBytes(UTF_8);
    byte[] euro = "\u20ac".getBytes(UTF_8);
    byte[] tail = "<clTRID>TAIL-999</clTRID></command></epp>".getBytes(UTF_8);
    byte[] filler = "x".repeat(maxTailBytes - tail.length - 2).getBytes(UTF_8);
    ByteBuf frame = Unpooled.buffer();
    try {
      frame.writeBytes(prefix);
      frame.writeBytes(early);
      frame.writeBytes(euro);
      frame.writeBytes(filler);
      frame.writeBytes(tail);
      frame.readerIndex(prefix.length);
      int expectedWriterIndex = frame.writerIndex();

      handler.channelRead0(ctx, frame);

      assertThat(frame.readerIndex()).isEqualTo(prefix.length);
      assertThat(frame.writerIndex()).isEqualTo(expectedWriterIndex);
      assertThat(frame.refCnt()).isEqualTo(1);
    } finally {
      frame.release();
    }

    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(responseCaptor.capture());
    assertValidThrottleXml(
        responseCaptor.getValue().toString(UTF_8),
        2002,
        RATE_LIMIT.message,
        Optional.of("TAIL-999"));
  }

  @Test
  void testChannelRead0_commandQuotaRejected_omitsMissingAndInvalidClTrid() throws Exception {
    setUpSuccessfulHandshake();
    clearInvocations(ctx, requestHandler);

    ChannelFuture writeFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));
    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><check/><clTRID>bad&amp;id</clTRID></command></epp>", UTF_8));

    verify(metrics, times(2)).registerQuotaRejection("epp_command", "default");
    verifyNoInteractions(requestHandler);
    verify(ctx, never()).close();
    verify(writeFuture, never()).addListener(any());
    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx, times(2)).writeAndFlush(responseCaptor.capture());
    for (ByteBuf response : responseCaptor.getAllValues()) {
      assertValidThrottleXml(response.toString(UTF_8), 2002, RATE_LIMIT.message, Optional.empty());
    }
  }

  @Test
  void testChannelRead0_commandQuotaRejected_escalatesTo2502AndDropsPipelinedFrames()
      throws Exception {
    setUpSuccessfulHandshake();
    clearInvocations(ctx, requestHandler);

    ChannelFuture keepOpenFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(keepOpenFuture);
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    for (int i = 0; i < MAX_CONSECUTIVE_THROTTLED_COMMANDS - 1; i++) {
      handler.channelRead0(
          ctx,
          Unpooled.copiedBuffer(
              "<epp><command><check/><clTRID>REQ-" + i + "</clTRID></command></epp>", UTF_8));
    }
    ArgumentCaptor<ByteBuf> keepOpenCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx, times(MAX_CONSECUTIVE_THROTTLED_COMMANDS - 1))
        .writeAndFlush(keepOpenCaptor.capture());
    for (ByteBuf response : keepOpenCaptor.getAllValues()) {
      assertThat(response.toString(UTF_8)).contains("<result code=\"2002\">");
    }
    verify(keepOpenFuture, never()).addListener(any());
    verify(channelConfig, never()).setAutoRead(false);
    verify(scheduledFuture, never()).cancel(false);
    verify(ctx, never()).close();

    // The threshold rejection returns 2502, disables autoRead, cancels the pre-login timeout, and
    // closes after flush.
    clearInvocations(ctx);
    ChannelFuture closingFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(closingFuture);
    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><check/><clTRID>ABC-12345</clTRID></command></epp>", UTF_8));

    ArgumentCaptor<ByteBuf> closingCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(closingCaptor.capture());
    assertValidThrottleXml(
        closingCaptor.getValue().toString(UTF_8),
        2502,
        RATE_LIMIT_CLOSING.message,
        Optional.of("ABC-12345"));
    verify(channelConfig).setAutoRead(false);
    verify(scheduledFuture).cancel(false);
    verifyClosesOnWriteCompletion(closingFuture);

    // A subsequent pipelined frame is ignored without calling quota or writing another response.
    clearInvocations(ctx, commandQuotaManager, metrics);
    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><check/><clTRID>LATE-999</clTRID></command></epp>", UTF_8));
    verifyNoInteractions(commandQuotaManager, metrics, requestHandler);
    verify(ctx, never()).writeAndFlush(any());

    // Subsequent channelInactive does not cancel the already-cleared pre-login timeout again.
    handler.channelInactive(ctx);
    verify(scheduledFuture, times(1)).cancel(false);
  }

  @Test
  void testChannelRead0_commandQuotaRejected_postLoginEscalatesTo2502WithoutClTrid()
      throws Exception {
    setUpSuccessfulHandshake();
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    when(localConnectionLimiter.acquireRegistrar("TheRegistrar")).thenReturn(true);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
              rsp.getWriter().write(eppSuccessResponse(Optional.empty(), "ORIG-SVTRID-2"));
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><login><clID>TheRegistrar</clID></login></command></epp>", UTF_8));
    clearInvocations(ctx, requestHandler, metrics);

    ChannelFuture writeFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);
    when(commandQuotaManager.acquireQuota("TheRegistrar")).thenReturn(false);

    for (int i = 0; i < MAX_CONSECUTIVE_THROTTLED_COMMANDS; i++) {
      handler.channelRead0(
          ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));
    }

    verify(metrics, times(MAX_CONSECUTIVE_THROTTLED_COMMANDS))
        .registerQuotaRejection("epp_command", "TheRegistrar");
    verify(commandQuotaManager, never()).hasCustomQuota("TheRegistrar");
    verifyNoInteractions(requestHandler);
    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx, times(MAX_CONSECUTIVE_THROTTLED_COMMANDS)).writeAndFlush(responseCaptor.capture());
    ByteBuf finalResponse =
        responseCaptor.getAllValues().get(MAX_CONSECUTIVE_THROTTLED_COMMANDS - 1);
    assertValidThrottleXml(
        finalResponse.toString(UTF_8), 2502, RATE_LIMIT_CLOSING.message, Optional.empty());
    verify(channelConfig).setAutoRead(false);
    verifyClosesOnWriteCompletion(writeFuture);
  }

  @Test
  void testChannelRead0_commandQuotaRejected_resetsCounterAfterAllowedCommand() throws Exception {
    setUpSuccessfulHandshake();
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    ChannelFuture writeFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(writeFuture);
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    for (int i = 0; i < MAX_CONSECUTIVE_THROTTLED_COMMANDS - 1; i++) {
      handler.channelRead0(
          ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));
    }

    // One allowed command resets the consecutive rejection counter.
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));

    clearInvocations(ctx);
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);
    handler.channelRead0(
        ctx,
        Unpooled.copiedBuffer(
            "<epp><command><check/><clTRID>AFTER-RESET</clTRID></command></epp>", UTF_8));

    ArgumentCaptor<ByteBuf> responseCaptor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(responseCaptor.capture());
    assertValidThrottleXml(
        responseCaptor.getValue().toString(UTF_8),
        2002,
        RATE_LIMIT.message,
        Optional.of("AFTER-RESET"));
    verify(channelConfig, never()).setAutoRead(false);
    verify(writeFuture, never()).addListener(any());
    verify(scheduledFuture, never()).cancel(false);
    verify(ctx, never()).close();
  }

  @Test
  void testChannelRead0_closeSessionHeaderClosesChannel() throws Exception {
    setUpSuccessfulHandshake();

    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);

    String eppLogoutXml = "<epp><command><logout/></command></epp>";
    ByteBuf inFrame = Unpooled.wrappedBuffer(eppLogoutXml.getBytes(UTF_8));

    ChannelFuture mockFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(mockFuture);

    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader(ProxyHttpHeaders.EPP_SESSION, "close");
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
              rsp.setHeader("Set-Cookie", "SESSION_INFO=should-not-be-stored");
              rsp.getWriter().write("<epp><response>logout success</response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    handler.channelRead0(ctx, inFrame);

    // Closing responses do not acquire a registrar slot or store cookies, disable autoRead, cancel
    // any pending pre-login timeout, close after flush, and drop subsequent pipelined frames.
    verify(localConnectionLimiter, never()).acquireRegistrar(any(String.class));
    assertThat(handler.sessionCookie).isNull();
    verify(channelConfig).setAutoRead(false);
    verify(scheduledFuture).cancel(false);
    verifyClosesOnWriteCompletion(mockFuture);

    clearInvocations(ctx, requestHandler, commandQuotaManager);
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));
    verifyNoInteractions(requestHandler, commandQuotaManager);
    verify(ctx, never()).writeAndFlush(any());
  }

  @Test
  void testWriteAndClose_stalledFlush_forcesCloseAtDeadline() throws Exception {
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    ChannelFuture stalledFuture = mock(ChannelFuture.class);
    when(ctx.writeAndFlush(any(ByteBuf.class))).thenReturn(stalledFuture);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader(ProxyHttpHeaders.EPP_SESSION, "close");
              rsp.getWriter().write("<epp><response>bye</response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    // Default preLoginReadTimeoutSeconds (10) is capped at CLOSE_FLUSH_TIMEOUT_SECONDS (5).
    setUpSuccessfulHandshake();
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><logout/></command></epp>", UTF_8));

    ArgumentCaptor<Runnable> deadlineCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(eventLoop)
        .schedule(
            deadlineCaptor.capture(), eq((long) CLOSE_FLUSH_TIMEOUT_SECONDS), eq(TimeUnit.SECONDS));
    verify(ctx, never()).close();
    verify(channel, never()).close();

    deadlineCaptor.getValue().run();
    verify(ctx).close();

    // Smaller positive preLoginReadTimeoutSeconds tightens the close deadline; 0 uses the default.
    clearInvocations(eventLoop);
    handler = newHandler(2);
    setUpSuccessfulHandshake();
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><logout/></command></epp>", UTF_8));
    verify(eventLoop).schedule(any(Runnable.class), eq(2L), eq(TimeUnit.SECONDS));

    clearInvocations(eventLoop);
    handler = newHandler(0);
    setUpSuccessfulHandshake();
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><logout/></command></epp>", UTF_8));
    verify(eventLoop)
        .schedule(
            any(Runnable.class), eq((long) CLOSE_FLUSH_TIMEOUT_SECONDS), eq(TimeUnit.SECONDS));
  }

  @Test
  void testChannelRead0_nonOkServletStatus_closesWithoutWritingOrStoringCookie() throws Exception {
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    for (int status : new int[] {SC_BAD_REQUEST, SC_INTERNAL_SERVER_ERROR}) {
      handler = newHandler(10);
      clearInvocations(ctx, scheduledFuture, localConnectionLimiter, requestHandler);
      setUpSuccessfulHandshake();
      clearInvocations(ctx);
      doAnswer(
              invocation -> {
                FakeHttpServletResponse rsp = invocation.getArgument(1);
                rsp.setStatus(status);
                rsp.setHeader("Set-Cookie", "SESSION_INFO=should-not-be-stored");
                rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
                rsp.getWriter().write("plain text error");
                return null;
              })
          .when(requestHandler)
          .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

      handler.channelRead0(
          ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));

      verify(ctx, never()).writeAndFlush(any());
      verify(ctx).close();
      verify(scheduledFuture).cancel(false);
      verify(localConnectionLimiter, never()).acquireRegistrar(any(String.class));
      assertThat(handler.sessionCookie).isNull();

      clearInvocations(requestHandler, commandQuotaManager);
      handler.channelRead0(
          ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));
      verifyNoInteractions(requestHandler, commandQuotaManager);
    }
  }

  @Test
  void testChannelInactive_releasesIp() throws Exception {
    setUpSuccessfulHandshake();

    handler.channelInactive(ctx);

    // Verify the in-memory limiter releases IP
    verify(localConnectionLimiter).releaseIp(eq("192.168.1.1"));
  }

  @Test
  void testChannelInactive_postLogin_releasesIpAndRegistrar() throws Exception {
    setUpSuccessfulHandshake();

    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    when(localConnectionLimiter.acquireRegistrar("RegistrarA")).thenReturn(true);

    String eppLoginXml = "<epp><command><login><clID>RegistrarA</clID></login></command></epp>";
    ByteBuf inFrame = Unpooled.wrappedBuffer(eppLoginXml.getBytes(UTF_8));

    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader("Set-Cookie", "SESSION_INFO=Y2xpZW50SWQ9UmVnaXN0cmFyQQ==");
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "RegistrarA");
              rsp.getWriter().write("<epp><response>success</response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    handler.channelRead0(ctx, inFrame);

    // IP slot stays held across login until channelInactive (total-per-IP semantics).
    verify(localConnectionLimiter, never()).releaseIp(any(String.class));

    // Subsequent post-login commands still forward Nomulus-Client-Address.
    ArgumentCaptor<FakeHttpServletRequest> postLoginReqCaptor =
        ArgumentCaptor.forClass(FakeHttpServletRequest.class);
    clearInvocations(requestHandler);
    handler.channelRead0(
        ctx, Unpooled.copiedBuffer("<epp><command><check/></command></epp>", UTF_8));
    verify(requestHandler)
        .handleRequest(postLoginReqCaptor.capture(), any(FakeHttpServletResponse.class));
    assertThat(postLoginReqCaptor.getValue().getHeader(ProxyHttpHeaders.IP_ADDRESS))
        .isEqualTo("192.168.1.1");

    // channelInactive releases both IP and registrar slots and is idempotent on repeat invocation.
    handler.channelInactive(ctx);
    handler.channelInactive(ctx);

    verify(localConnectionLimiter, times(1)).releaseIp("192.168.1.1");
    verify(localConnectionLimiter, times(1)).releaseRegistrar("RegistrarA");
  }

  @Test
  void testChannelActive_loginTimeoutTriggered() throws Exception {
    ArgumentCaptor<Runnable> timeoutTaskCaptor = ArgumentCaptor.forClass(Runnable.class);
    when(executor.schedule(timeoutTaskCaptor.capture(), eq(10L), eq(TimeUnit.SECONDS)))
        .thenReturn(null);

    setUpSuccessfulHandshake();

    Runnable timeoutTask = timeoutTaskCaptor.getValue();
    assertThat(timeoutTask).isNotNull();

    ChannelFuture closeFuture = mock(ChannelFuture.class);
    when(ctx.close()).thenReturn(closeFuture);

    timeoutTask.run();

    verify(metrics).registerQuotaRejection("epp_login_timeout", "192.168.1.1");
    verify(ctx).close();
  }

  @Test
  void testFallbackToSocketIpAddress_whenRemoteAddressKeyIsNull() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);

    handler.channelActive(ctx);

    // Mock REMOTE_ADDRESS_KEY to return null
    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn(null);

    // Mock channel.remoteAddress() to return a socket address
    InetSocketAddress socketAddress = new InetSocketAddress("10.0.0.1", 12345);
    when(channel.remoteAddress()).thenReturn(socketAddress);

    when(channel.attr(EppServiceHandler.CLIENT_CERTIFICATE_HASH_KEY)).thenReturn(certHashAttr);
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});

    when(localConnectionLimiter.acquireIp("10.0.0.1")).thenReturn(true);
    when(idTokenSupplier.get()).thenReturn("fake_id_token");

    // Stub request handler to capture the request
    ArgumentCaptor<FakeHttpServletRequest> requestCaptor =
        ArgumentCaptor.forClass(FakeHttpServletRequest.class);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><greeting/></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(requestCaptor.capture(), any(FakeHttpServletResponse.class));

    certPromise.setSuccess(certificate);
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));

    // Verify it resolved IP to 10.0.0.1
    verify(localConnectionLimiter).acquireIp("10.0.0.1");
    FakeHttpServletRequest capturedRequest = requestCaptor.getValue();
    assertThat(capturedRequest).isNotNull();
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.IP_ADDRESS)).isEqualTo("10.0.0.1");
  }

  @Test
  void testFallbackToSocketIpAddress_fails_closesConnection() throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY)).thenReturn(certPromiseAttr);
    when(certPromiseAttr.get()).thenReturn(certPromise);

    handler.channelActive(ctx);

    // Mock REMOTE_ADDRESS_KEY to return null
    when(channel.attr(REMOTE_ADDRESS_KEY)).thenReturn(remoteAddressAttr);
    when(remoteAddressAttr.get()).thenReturn(null);

    // Mock channel.remoteAddress() to return a non-InetSocketAddress (e.g. mock SocketAddress)
    SocketAddress mockSocketAddress = mock(SocketAddress.class);
    when(channel.remoteAddress()).thenReturn(mockSocketAddress);

    certPromise.setSuccess(certificate);

    // Verify it logged error and closed connection
    verify(ctx).close();
  }

  private ArgumentCaptor<FakeHttpServletRequest> setUpHandshakeWithChainAttrs(
      boolean chainValidated, @Nullable ImmutableList<String> hostnames) throws Exception {
    certPromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    attributeMap.attr(CLIENT_CERTIFICATE_PROMISE_KEY).set(certPromise);
    attributeMap.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).set(chainValidated);
    if (hostnames != null) {
      attributeMap.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).set(hostnames);
    }

    handler.channelActive(ctx);

    attributeMap.attr(REMOTE_ADDRESS_KEY).set("192.168.1.1");
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});
    when(localConnectionLimiter.acquireIp(any(String.class))).thenReturn(true);
    when(idTokenSupplier.get()).thenReturn("fake_id_token");

    ArgumentCaptor<FakeHttpServletRequest> requestCaptor =
        ArgumentCaptor.forClass(FakeHttpServletRequest.class);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><greeting/></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(requestCaptor.capture(), any(FakeHttpServletResponse.class));

    certPromise.setSuccess(certificate);
    return requestCaptor;
  }

  @Test
  void testForwardsCertificateChainValidatedAndHostnamesHeaders() throws Exception {
    ArgumentCaptor<FakeHttpServletRequest> requestCaptor =
        setUpHandshakeWithChainAttrs(
            true, ImmutableList.of("epp1.example.tld", "epp2.example.tld"));

    String eppLoginXml = "<epp><command><login><clID>RegistrarA</clID></login></command></epp>";
    handler.channelRead0(ctx, Unpooled.wrappedBuffer(eppLoginXml.getBytes(UTF_8)));

    String expectedCertHash = getCertificateHash(certificate);
    assertThat(requestCaptor.getAllValues()).hasSize(1);
    for (FakeHttpServletRequest capturedRequest : requestCaptor.getAllValues()) {
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH))
          .isEqualTo(expectedCertHash);
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
          .isEqualTo("true");
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
          .isEqualTo("epp1.example.tld,epp2.example.tld");
    }
  }

  @Test
  void testOmitsCertificateHostnamesHeaderWhenEmpty() throws Exception {
    ArgumentCaptor<FakeHttpServletRequest> requestCaptor =
        setUpHandshakeWithChainAttrs(true, ImmutableList.of());
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));

    FakeHttpServletRequest capturedRequest = requestCaptor.getValue();
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH))
        .isEqualTo(getCertificateHash(certificate));
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .isEqualTo("true");
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isNull();
  }

  @Test
  void testOmitsCertificateHostnamesHeaderWhenHostnamesAttrUnset() throws Exception {
    ArgumentCaptor<FakeHttpServletRequest> requestCaptor = setUpHandshakeWithChainAttrs(true, null);
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));

    FakeHttpServletRequest capturedRequest = requestCaptor.getValue();
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH))
        .isEqualTo(getCertificateHash(certificate));
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .isEqualTo("true");
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isNull();
  }

  @Test
  void testForwardsChainValidatedFalseWhenChainNotValidated() throws Exception {
    ArgumentCaptor<FakeHttpServletRequest> requestCaptor =
        setUpHandshakeWithChainAttrs(false, ImmutableList.of("epp.untrusted.tld"));

    String eppLoginXml = "<epp><command><login><clID>RegistrarA</clID></login></command></epp>";
    handler.channelRead0(ctx, Unpooled.wrappedBuffer(eppLoginXml.getBytes(UTF_8)));

    String expectedCertHash = getCertificateHash(certificate);
    assertThat(requestCaptor.getAllValues()).hasSize(1);
    for (FakeHttpServletRequest capturedRequest : requestCaptor.getAllValues()) {
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH))
          .isEqualTo(expectedCertHash);
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
          .isEqualTo("false");
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isNull();
    }
  }

  @Test
  void testDefaultsChainValidatedToFalseWhenAttributesUnset() throws Exception {
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    ArgumentCaptor<FakeHttpServletRequest> requestCaptor =
        ArgumentCaptor.forClass(FakeHttpServletRequest.class);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><greeting/></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(requestCaptor.capture(), any(FakeHttpServletResponse.class));

    setUpSuccessfulHandshake();
    handler.channelRead0(ctx, Unpooled.copiedBuffer("<epp><hello/></epp>", UTF_8));

    FakeHttpServletRequest capturedRequest = requestCaptor.getValue();
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH))
        .isEqualTo(getCertificateHash(certificate));
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .isEqualTo("false");
    assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isNull();
  }

  @Test
  void testTruncatesOversizedCertificateHostnamesHeader() throws Exception {
    ImmutableList<String> oversizedHostnames =
        IntStream.range(0, 200)
            .mapToObj(i -> String.format("epp-host-%03d.registrar.example.tld", i))
            .collect(toImmutableList());
    ArgumentCaptor<FakeHttpServletRequest> requestCaptor =
        setUpHandshakeWithChainAttrs(true, oversizedHostnames);

    String eppLoginXml = "<epp><command><login><clID>RegistrarA</clID></login></command></epp>";
    handler.channelRead0(ctx, Unpooled.wrappedBuffer(eppLoginXml.getBytes(UTF_8)));

    String expectedCertHash = getCertificateHash(certificate);
    String expectedHeader =
        formatHostnamesHeader(oversizedHostnames, expectedCertHash).orElseThrow();
    assertThat(expectedHeader.length()).isAtMost(MAX_HOSTNAMES_HEADER_BYTES);
    assertThat(expectedHeader.length()).isLessThan(String.join(",", oversizedHostnames).length());
    assertThat(requestCaptor.getAllValues()).hasSize(1);
    for (FakeHttpServletRequest capturedRequest : requestCaptor.getAllValues()) {
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH))
          .isEqualTo(expectedCertHash);
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
          .isEqualTo("true");
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
          .isEqualTo(expectedHeader);
    }
  }

  private static void appendFramed(ByteBuf target, String xml) {
    byte[] bytes = xml.getBytes(UTF_8);
    target.writeInt(bytes.length + EPP_HEADER_LENGTH);
    target.writeBytes(bytes);
  }

  private record LocalPipeline(
      EventLoopGroup eventGroup,
      EventExecutorGroup businessGroup,
      Channel serverChannel,
      Channel clientChannel,
      BlockingQueue<String> receivedFrames,
      CountDownLatch serverInactiveLatch,
      CountDownLatch serverDestroyedLatch)
      implements AutoCloseable {

    @Override
    public void close() throws InterruptedException {
      clientChannel.close().syncUninterruptibly();
      serverChannel.close().syncUninterruptibly();
      try {
        // Wait for Netty's cross-executor pipeline teardown (destroyUp -> destroyDown) before
        // shutting down the executors, avoiding spurious RejectedExecutionException warnings.
        boolean _ = serverDestroyedLatch.await(5, TimeUnit.SECONDS);
      } finally {
        businessGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        eventGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      }
    }
  }

  private LocalPipeline startLocalPipeline() throws Exception {
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});
    when(localConnectionLimiter.acquireIp("192.0.2.1")).thenReturn(true);
    lenient().when(idTokenSupplier.get()).thenReturn("fake_id_token");

    EventLoopGroup eventGroup = new DefaultEventLoopGroup(2);
    EventExecutorGroup businessGroup = new DefaultEventExecutorGroup(2);
    BlockingQueue<String> receivedFrames = new LinkedBlockingQueue<>();
    CountDownLatch serverInactiveLatch = new CountDownLatch(1);
    CountDownLatch serverDestroyedLatch = new CountDownLatch(1);
    LocalAddress address = new LocalAddress("EPP_SERVER_TEST_" + UUID.randomUUID());

    Channel serverChannel = null;
    try {
      serverChannel =
          new ServerBootstrap()
              .group(eventGroup)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    // Mirrors EppServer's cross-executor addLast(businessGroup, ...) handoff.
                    @Override
                    @SuppressWarnings("deprecation")
                    protected void initChannel(LocalChannel ch) {
                      Promise<X509Certificate> promise = ch.eventLoop().newPromise();
                      ch.attr(REMOTE_ADDRESS_KEY).set("192.0.2.1");
                      ch.attr(CLIENT_CERTIFICATE_PROMISE_KEY).set(promise);
                      ch.pipeline()
                          .addLast(
                              new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext c)
                                    throws Exception {
                                  super.channelActive(c);
                                  promise.setSuccess(certificate);
                                }

                                @Override
                                public void handlerRemoved(ChannelHandlerContext c) {
                                  serverDestroyedLatch.countDown();
                                }
                              },
                              new LengthFieldBasedFrameDecoder(
                                  MAX_TEST_FRAME_BYTES,
                                  0,
                                  EPP_HEADER_LENGTH,
                                  -EPP_HEADER_LENGTH,
                                  EPP_HEADER_LENGTH),
                              new LengthFieldPrepender(EPP_HEADER_LENGTH, true));
                      ch.pipeline().addLast(businessGroup, "EppServiceHandler", handler);
                      ch.pipeline()
                          .addLast(
                              businessGroup,
                              "InactiveLatch",
                              new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelInactive(ChannelHandlerContext c)
                                    throws Exception {
                                  serverInactiveLatch.countDown();
                                  super.channelInactive(c);
                                }
                              });
                    }
                  })
              .bind(address)
              .syncUninterruptibly()
              .channel();

      Channel clientChannel =
          new Bootstrap()
              .group(eventGroup)
              .channel(LocalChannel.class)
              .handler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      ch.pipeline()
                          .addLast(
                              new LengthFieldBasedFrameDecoder(
                                  MAX_TEST_FRAME_BYTES,
                                  0,
                                  EPP_HEADER_LENGTH,
                                  -EPP_HEADER_LENGTH,
                                  EPP_HEADER_LENGTH),
                              new SimpleChannelInboundHandler<ByteBuf>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext c, ByteBuf msg) {
                                  receivedFrames.add(msg.toString(UTF_8));
                                }
                              });
                    }
                  })
              .connect(address)
              .syncUninterruptibly()
              .channel();

      return new LocalPipeline(
          eventGroup,
          businessGroup,
          serverChannel,
          clientChannel,
          receivedFrames,
          serverInactiveLatch,
          serverDestroyedLatch);
    } catch (RuntimeException e) {
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      businessGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      eventGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      throw e;
    }
  }

  @Test
  void testLocalChannel_pipelinedThrottleBurst_sendsGreetingThen2002sThen2502AndCloses()
      throws Exception {
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    try (LocalPipeline pipeline = startLocalPipeline()) {
      assertValidGreetingXml(pipeline.receivedFrames().poll(10, TimeUnit.SECONDS));

      // Send all K + 5 frames in one buffer so LengthFieldBasedFrameDecoder queues the entire
      // burst onto businessGroup before the 2502 close runs on the event loop.
      ByteBuf burst = Unpooled.buffer();
      int totalSent = MAX_CONSECUTIVE_THROTTLED_COMMANDS + 5;
      for (int i = 0; i < totalSent; i++) {
        appendFramed(
            burst, "<epp><command><check/><clTRID>BURST-" + i + "</clTRID></command></epp>");
      }
      pipeline.clientChannel().writeAndFlush(burst).syncUninterruptibly();

      for (int i = 0; i < MAX_CONSECUTIVE_THROTTLED_COMMANDS - 1; i++) {
        String xml = pipeline.receivedFrames().poll(10, TimeUnit.SECONDS);
        assertThat(xml).isNotNull();
        assertValidThrottleXml(xml, 2002, RATE_LIMIT.message, Optional.of("BURST-" + i));
      }
      String closingXml = pipeline.receivedFrames().poll(10, TimeUnit.SECONDS);
      assertThat(closingXml).isNotNull();
      assertValidThrottleXml(
          closingXml,
          2502,
          RATE_LIMIT_CLOSING.message,
          Optional.of("BURST-" + (MAX_CONSECUTIVE_THROTTLED_COMMANDS - 1)));

      assertThat(pipeline.clientChannel().closeFuture().await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(pipeline.serverInactiveLatch().await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(pipeline.receivedFrames()).isEmpty();
    }

    verify(commandQuotaManager, times(MAX_CONSECUTIVE_THROTTLED_COMMANDS))
        .acquireQuota(any(String.class));
    verifyNoInteractions(requestHandler, idTokenSupplier);
    verify(localConnectionLimiter, times(1)).releaseIp("192.0.2.1");
  }

  @Test
  void testLocalChannel_registrarQuotaRejected_sends2502AndDropsPipelinedCommand()
      throws Exception {
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    when(localConnectionLimiter.acquireRegistrar("TheRegistrar")).thenReturn(false);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader("Set-Cookie", "SESSION_INFO=should-not-be-stored");
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "TheRegistrar");
              rsp.getWriter().write(eppSuccessResponse(Optional.of("LOGIN-1"), "ORIG-LOCAL-1"));
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    try (LocalPipeline pipeline = startLocalPipeline()) {
      assertValidGreetingXml(pipeline.receivedFrames().poll(10, TimeUnit.SECONDS));

      ByteBuf burst = Unpooled.buffer();
      appendFramed(
          burst,
          "<epp><command><login><clID>TheRegistrar</clID></login>"
              + "<clTRID>LOGIN-1</clTRID></command></epp>");
      appendFramed(burst, "<epp><command><check/><clTRID>AFTER-LOGIN</clTRID></command></epp>");
      pipeline.clientChannel().writeAndFlush(burst).syncUninterruptibly();

      String closingXml = pipeline.receivedFrames().poll(10, TimeUnit.SECONDS);
      assertThat(closingXml).isNotNull();
      assertThat(closingXml).doesNotContain("code=\"1000\"");
      assertValidThrottleXml(
          closingXml, 2502, SESSION_LIMIT_CLOSING.message, Optional.of("LOGIN-1"));

      assertThat(pipeline.clientChannel().closeFuture().await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(pipeline.serverInactiveLatch().await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(pipeline.receivedFrames()).isEmpty();
    }

    assertThat(handler.sessionCookie).isNull();
    verify(commandQuotaManager, times(1)).acquireQuota(any(String.class));
    verify(requestHandler, times(1))
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    verify(localConnectionLimiter, times(1)).releaseIp("192.0.2.1");
    verify(localConnectionLimiter, never()).releaseRegistrar(any(String.class));
  }
}
