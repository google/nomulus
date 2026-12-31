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
import static google.registry.eppserver.handler.EppServiceHandler.REMOTE_ADDRESS_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_HOSTNAMES_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_PROMISE_KEY;
import static google.registry.util.X509Utils.MAX_HOSTNAMES_HEADER_BYTES;
import static google.registry.util.X509Utils.formatHostnamesHeader;
import static google.registry.util.X509Utils.getCertificateHash;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.TestLogHandler;
import google.registry.eppserver.metric.EppPrometheusMetrics;
import google.registry.eppserver.metric.FrontendMetrics;
import google.registry.eppserver.quota.EppServerQuotaManager;
import google.registry.eppserver.quota.LocalConnectionLimiter;
import google.registry.request.RequestHandler;
import google.registry.testing.FakeClock;
import google.registry.util.FakeHttpServletRequest;
import google.registry.util.FakeHttpServletResponse;
import google.registry.util.JdkLoggerConfig;
import google.registry.util.ProxyHttpHeaders;
import google.registry.util.X509Utils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.ssl.NotSslRecordException;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.Attribute;
import io.netty.util.DefaultAttributeMap;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.IntStream;
import javax.annotation.Nullable;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class EppServiceHandlerTest {

  @Mock private FrontendMetrics metrics;
  @Mock private LocalConnectionLimiter localConnectionLimiter;
  @Mock private EppServerQuotaManager commandQuotaManager;
  @Mock private Supplier<String> idTokenSupplier;
  @Mock private ChannelHandlerContext ctx;
  @Mock private Channel channel;
  @Mock private EventExecutor executor;
  @Mock private ScheduledFuture<?> scheduledFuture;
  @Mock private RequestHandler<?> requestHandler;

  @Mock private Attribute<Promise<X509Certificate>> certPromiseAttr;
  @Mock private Attribute<String> remoteAddressAttr;
  @Mock private Attribute<String> certHashAttr;
  @Mock private X509Certificate certificate;

  private EppPrometheusMetrics prometheusMetrics;
  private FakeClock clock;
  private EppServiceHandler handler;
  private DefaultPromise<X509Certificate> certPromise;
  private DefaultAttributeMap attributeMap;
  private final TestLogHandler logHandler = new TestLogHandler();

  @BeforeEach
  void setUp() {
    JdkLoggerConfig.getConfig(EppServiceHandler.class).addHandler(logHandler);
    attributeMap = new DefaultAttributeMap();
    prometheusMetrics = new EppPrometheusMetrics();
    clock = new FakeClock(Instant.parse("2026-04-01T12:00:00.000Z"));
    handler =
        new EppServiceHandler(
            "<epp><hello/></epp>".getBytes(UTF_8),
            metrics,
            prometheusMetrics,
            clock,
            localConnectionLimiter,
            commandQuotaManager,
            idTokenSupplier,
            "test-project",
            10); // preLoginReadTimeoutSeconds

    handler.requestHandler = requestHandler;

    lenient().when(ctx.channel()).thenReturn(channel);
    lenient().when(ctx.executor()).thenReturn(executor);
    lenient().when(channel.isActive()).thenReturn(true);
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

    lenient().when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
  }

  @AfterEach
  void tearDown() {
    JdkLoggerConfig.getConfig(EppServiceHandler.class).removeHandler(logHandler);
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

  @Test
  void testChannelActive_success() throws Exception {
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><greeting/></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    when(idTokenSupplier.get()).thenReturn("fake_id_token");

    setUpSuccessfulHandshake();

    verify(metrics).registerActiveConnection(eq("epp"), any(String.class), eq(channel));
    // Verify the initial <greeting> frame is sent back to the client
    verify(ctx)
        .writeAndFlush(
            argThat(
                (ByteBuf buf) -> {
                  String xml = buf.toString(UTF_8);
                  return xml.equals("<epp><greeting/></epp>");
                }));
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
    verify(ctx).close();
  }

  @Test
  void testChannelRead0_registrarQuotaRejected() throws Exception {
    setUpSuccessfulHandshake();

    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);

    String eppLoginXml = "<epp><command><login><clID>RegistrarA</clID></login></command></epp>";
    ByteBuf inFrame = Unpooled.wrappedBuffer(eppLoginXml.getBytes(UTF_8));

    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "RegistrarA");
              rsp.getWriter().write("<epp><response>success</response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    when(localConnectionLimiter.acquireRegistrar("RegistrarA")).thenReturn(false);

    handler.channelRead0(ctx, inFrame);

    verify(metrics).registerQuotaRejection(eq("epp_connection_registrar"), eq("RegistrarA"));
    verify(ctx).close();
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

    // Verify command quota was requested for the cert hash pre-login
    String certHash = X509Utils.getCertificateHash(certificate);
    verify(commandQuotaManager, times(2)).acquireQuota(eq(certHash));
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

  @Test
  void testChannelRead0_commandQuotaRejected() throws Exception {
    setUpSuccessfulHandshake();

    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);

    String eppXml = "<epp><command><check></check></command></epp>";
    ByteBuf inFrame = Unpooled.wrappedBuffer(eppXml.getBytes(UTF_8));

    handler.channelRead0(ctx, inFrame);

    verify(metrics).registerQuotaRejection(eq("epp_command"), any(String.class));
    verify(ctx).close();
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
              rsp.getWriter().write("<epp><response>logout success</response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    handler.channelRead0(ctx, inFrame);

    // Verify the handler added the CLOSE listener to the flush future
    verify(mockFuture).addListener(ChannelFutureListener.CLOSE);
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

    handler.channelInactive(ctx);

    // Verify the in-memory limiter releases both IP and Registrar
    verify(localConnectionLimiter).releaseIp(eq("192.168.1.1"));
    verify(localConnectionLimiter).releaseRegistrar(eq("RegistrarA"));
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
    assertThat(requestCaptor.getAllValues()).hasSize(2);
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
    assertThat(requestCaptor.getAllValues()).hasSize(2);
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
    assertThat(requestCaptor.getAllValues()).hasSize(2);
    for (FakeHttpServletRequest capturedRequest : requestCaptor.getAllValues()) {
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH))
          .isEqualTo(expectedCertHash);
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
          .isEqualTo("true");
      assertThat(capturedRequest.getHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
          .isEqualTo(expectedHeader);
    }
  }

  @Test
  void testPrometheusMetrics_recordsHelloAndEppResultStatuses() throws Exception {
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    doAnswer(
            invocation -> {
              clock.advanceBy(Duration.ofMillis(12));
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><greeting/></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    setUpSuccessfulHandshake();

    // EPP 1000 success -> code="200"
    doAnswer(
            invocation -> {
              clock.advanceBy(Duration.ofMillis(25));
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><response><result code=\"1000\"/></response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><check/></command></epp>".getBytes(UTF_8)));

    // EPP 2303 client error -> code="400"
    doAnswer(
            invocation -> {
              clock.advanceBy(Duration.ofMillis(30));
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><response><result code=\"2303\"/></response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><info/></command></epp>".getBytes(UTF_8)));

    // EPP 2400 server error -> code="500"
    doAnswer(
            invocation -> {
              clock.advanceBy(Duration.ofMillis(40));
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><response><result code=\"2400\"/></response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><create/></command></epp>".getBytes(UTF_8)));

    // Non-200 HTTP status -> preserved directly
    doAnswer(
            invocation -> {
              clock.advanceBy(Duration.ofMillis(5));
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setStatus(400);
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><update/></command></epp>".getBytes(UTF_8)));

    String rendered = prometheusMetrics.renderMetrics();
    assertThat(rendered).contains("http_requests_total{method=\"hello\",code=\"200\"} 1\n");
    assertThat(rendered)
        .contains("http_request_duration_seconds_sum{method=\"hello\",code=\"200\"} 0.012000\n");
    assertThat(rendered).contains("http_requests_total{method=\"check\",code=\"200\"} 1\n");
    assertThat(rendered)
        .contains("http_request_duration_seconds_sum{method=\"check\",code=\"200\"} 0.025000\n");
    assertThat(rendered).contains("http_requests_total{method=\"info\",code=\"400\"} 1\n");
    assertThat(rendered)
        .contains("http_request_duration_seconds_sum{method=\"info\",code=\"400\"} 0.030000\n");
    assertThat(rendered).contains("http_requests_total{method=\"create\",code=\"500\"} 1\n");
    assertThat(rendered)
        .contains("http_request_duration_seconds_sum{method=\"create\",code=\"500\"} 0.040000\n");
    assertThat(rendered).contains("http_requests_total{method=\"update\",code=\"400\"} 1\n");
    assertThat(rendered)
        .contains("http_request_duration_seconds_sum{method=\"update\",code=\"400\"} 0.005000\n");
  }

  @Test
  void testPrometheusMetrics_recordsQuotaRejectionsAndUnhandledExceptions() throws Exception {
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    setUpSuccessfulHandshake();

    // Command quota rejection -> 429
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(false);
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><check/></command></epp>".getBytes(UTF_8)));

    // Registrar connection quota rejection -> 429 (new connection after prior close)
    when(commandQuotaManager.acquireQuota(any(String.class))).thenReturn(true);
    handler = createHandler();
    setUpSuccessfulHandshake();
    when(localConnectionLimiter.acquireRegistrar("RegistrarA")).thenReturn(false);
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, "RegistrarA");
              rsp.getWriter().write("<epp><response><result code=\"1000\"/></response></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler.channelRead0(
        ctx,
        Unpooled.wrappedBuffer(
            "<epp><command><login><clID>RegistrarA</clID></login></command></epp>"
                .getBytes(UTF_8)));

    // Unhandled exception -> 500 (new connection after prior close)
    doNothing()
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler = createHandler();
    setUpSuccessfulHandshake();
    doAnswer(
            invocation -> {
              clock.advanceBy(Duration.ofMillis(15));
              throw new RuntimeException("boom");
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><delete/></command></epp>".getBytes(UTF_8)));

    String rendered = prometheusMetrics.renderMetrics();
    assertThat(rendered).contains("http_requests_total{method=\"check\",code=\"429\"} 1\n");
    assertThat(rendered).contains("http_requests_total{method=\"login\",code=\"429\"} 1\n");
    assertThat(rendered).contains("http_requests_total{method=\"delete\",code=\"500\"} 1\n");
    assertThat(rendered)
        .contains("http_request_duration_seconds_sum{method=\"delete\",code=\"500\"} 0.015000\n");
  }

  @Test
  void testPrometheusMetrics_records500WhenIdTokenSupplierThrowsOnCommand() throws Exception {
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    setUpSuccessfulHandshake();

    when(idTokenSupplier.get()).thenThrow(new RuntimeException("OIDC token mint failure"));
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><info/></command></epp>".getBytes(UTF_8)));

    verify(ctx).close();
    assertThat(prometheusMetrics.renderMetrics())
        .contains("http_requests_total{method=\"info\",code=\"500\"} 1\n");
  }

  @Test
  void testPrometheusMetrics_records500WhenIdTokenSupplierThrowsOnGreeting() throws Exception {
    when(idTokenSupplier.get()).thenThrow(new RuntimeException("OIDC token mint failure"));

    setUpSuccessfulHandshake();

    verify(ctx).close();
    assertThat(prometheusMetrics.renderMetrics())
        .contains("http_requests_total{method=\"hello\",code=\"500\"} 1\n");
  }

  private EppServiceHandler createHandler() {
    EppServiceHandler instance =
        new EppServiceHandler(
            "<epp><hello/></epp>".getBytes(UTF_8),
            metrics,
            prometheusMetrics,
            clock,
            localConnectionLimiter,
            commandQuotaManager,
            idTokenSupplier,
            "test-project",
            10); // preLoginReadTimeoutSeconds
    instance.requestHandler = requestHandler;
    return instance;
  }

  @Test
  void testExceptionCaught_expectedClientExceptionsLogWarningAndClose() {
    SSLHandshakeException wrappedCertFailure = new SSLHandshakeException("untrusted client cert");
    wrappedCertFailure.initCause(new CertificateException("expired"));
    ImmutableList<Throwable> expectedCauses =
        ImmutableList.of(
            new TooLongFrameException("frame too long"),
            new CorruptedFrameException("negative length"),
            ReadTimeoutException.INSTANCE,
            new DecoderException(new SSLHandshakeException("bad cert")),
            new DecoderException(wrappedCertFailure),
            new IOException("Connection reset by peer"));

    for (Throwable cause : expectedCauses) {
      logHandler.clear();
      createHandler().exceptionCaught(ctx, cause);
      assertThat(logHandler.getStoredLogRecords()).hasSize(1);
      assertThat(logHandler.getStoredLogRecords().getFirst().getLevel()).isEqualTo(Level.WARNING);
      assertThat(logHandler.getStoredLogRecords().getFirst().getThrown()).isSameInstanceAs(cause);
    }

    verify(ctx, times(expectedCauses.size())).close();
  }

  @Test
  void testExceptionCaught_notSslRecordExceptionOmitsCauseToAvoidPlaintextDump() {
    String plaintextHex = "3c6c6f67696e3e7365637265743c2f6c6f67696e3e";
    DecoderException wrapped =
        new DecoderException(new NotSslRecordException("not an SSL/TLS record: " + plaintextHex));

    logHandler.clear();
    createHandler().exceptionCaught(ctx, wrapped);

    assertThat(logHandler.getStoredLogRecords()).hasSize(1);
    assertThat(logHandler.getStoredLogRecords().getFirst().getLevel()).isEqualTo(Level.WARNING);
    assertThat(logHandler.getStoredLogRecords().getFirst().getThrown()).isNull();
    assertThat(logHandler.getStoredLogRecords().getFirst().getMessage())
        .contains("NotSslRecordException");
    assertThat(logHandler.getStoredLogRecords().getFirst().getMessage())
        .doesNotContain(plaintextHex);
    verify(ctx).close();
  }

  @Test
  void testExceptionCaught_unexpectedExceptionsLogSevereAndClose() {
    ImmutableList<Throwable> unexpectedCauses =
        ImmutableList.of(
            new IllegalStateException("unexpected state"),
            new IllegalStateException(new IOException("wrapped io failure")),
            new DecoderException(new IllegalStateException("decoder bug")),
            new IOException(new OutOfMemoryError("heap exhausted")));

    for (Throwable cause : unexpectedCauses) {
      logHandler.clear();
      createHandler().exceptionCaught(ctx, cause);
      assertThat(logHandler.getStoredLogRecords()).hasSize(1);
      assertThat(logHandler.getStoredLogRecords().getFirst().getLevel()).isEqualTo(Level.SEVERE);
      assertThat(logHandler.getStoredLogRecords().getFirst().getThrown()).isSameInstanceAs(cause);
    }

    verify(ctx, times(unexpectedCauses.size())).close();
  }

  @Test
  void testClosingGuard_skipsSubsequentFramesAndExceptionsAfterExceptionCaught() throws Exception {
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    setUpSuccessfulHandshake();

    handler.exceptionCaught(ctx, new CorruptedFrameException("bad length"));
    handler.channelRead0(
        ctx, Unpooled.wrappedBuffer("<epp><command><check/></command></epp>".getBytes(UTF_8)));
    handler.exceptionCaught(ctx, new CorruptedFrameException("second exception"));

    verify(ctx, times(1)).close();
    // Only the initial <hello> greeting ran; the post-exception frame was skipped.
    verify(requestHandler, times(1))
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
  }

  @Test
  void testOversizedFrame_rejectedByDecoderClosesChannelAndReleasesIp() throws Exception {
    DefaultPromise<X509Certificate> pipelineCertPromise =
        new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    when(certificate.getEncoded()).thenReturn(new byte[] {1, 2, 3});
    when(localConnectionLimiter.acquireIp("192.168.1.1")).thenReturn(true);
    when(idTokenSupplier.get()).thenReturn("fake_id_token");
    doAnswer(
            invocation -> {
              FakeHttpServletResponse rsp = invocation.getArgument(1);
              rsp.getWriter().write("<epp><greeting/></epp>");
              return null;
            })
        .when(requestHandler)
        .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));

    EppServiceHandler pipelineHandler = createHandler();

    EmbeddedChannel embeddedChannel =
        new EmbeddedChannel(
            new ChannelInitializer<>() {
              @Override
              protected void initChannel(Channel ch) {
                ch.attr(CLIENT_CERTIFICATE_PROMISE_KEY).set(pipelineCertPromise);
                ch.attr(REMOTE_ADDRESS_KEY).set("192.168.1.1");
                ch.pipeline()
                    .addLast(new LengthFieldBasedFrameDecoder(10_485_760, 0, 4, -4, 4))
                    .addLast(pipelineHandler);
              }
            });
    try {
      pipelineCertPromise.setSuccess(certificate);
      embeddedChannel.runPendingTasks();
      assertThat(embeddedChannel.isActive()).isTrue();
      verify(localConnectionLimiter).acquireIp("192.168.1.1");

      // Send an RFC 5734 4-byte length prefix claiming 10 MiB + 1 byte.
      ByteBuf oversizedHeader = Unpooled.buffer(4).writeInt(10_485_761);
      embeddedChannel.writeInbound(oversizedHeader);
      embeddedChannel.runPendingTasks();

      assertThat(embeddedChannel.config().isAutoRead()).isFalse();
      assertThat(embeddedChannel.isOpen()).isFalse();
      verify(localConnectionLimiter).releaseIp("192.168.1.1");
      verify(requestHandler, times(1))
          .handleRequest(any(FakeHttpServletRequest.class), any(FakeHttpServletResponse.class));
      assertThat(
              logHandler.getStoredLogRecords().stream()
                  .anyMatch(
                      record ->
                          record.getLevel().equals(Level.WARNING)
                              && record.getThrown() instanceof TooLongFrameException))
          .isTrue();
    } finally {
      embeddedChannel.finishAndReleaseAll();
    }
  }
}
