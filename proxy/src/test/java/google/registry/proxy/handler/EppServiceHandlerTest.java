// Copyright 2017 The Nomulus Authors. All Rights Reserved.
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

package google.registry.proxy.handler;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.networking.handler.SslInitializerTestUtils.createSslServerInitializer;
import static google.registry.networking.handler.SslInitializerTestUtils.createTrustManager;
import static google.registry.networking.handler.SslInitializerTestUtils.getKeyPair;
import static google.registry.networking.handler.SslInitializerTestUtils.signIntermediateCa;
import static google.registry.networking.handler.SslInitializerTestUtils.signKeyPair;
import static google.registry.networking.handler.SslInitializerTestUtils.signKeyPairWithSans;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_HOSTNAMES_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_PROMISE_KEY;
import static google.registry.proxy.TestUtils.assertHttpRequestEquivalent;
import static google.registry.proxy.TestUtils.makeEppHttpResponse;
import static google.registry.proxy.handler.ProxyProtocolHandler.REMOTE_ADDRESS_KEY;
import static google.registry.util.X509Utils.MAX_HOSTNAMES_HEADER_BYTES;
import static google.registry.util.X509Utils.formatHostnamesHeader;
import static google.registry.util.X509Utils.getCertificateHash;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.io.BaseEncoding;
import google.registry.networking.handler.SslServerInitializer;
import google.registry.proxy.TestUtils;
import google.registry.proxy.handler.HttpsRelayServiceHandler.NonOkHttpResponseException;
import google.registry.proxy.metric.FrontendMetrics;
import google.registry.testing.FakeClock;
import google.registry.util.ProxyHttpHeaders;
import google.registry.util.SelfSignedCaCertificate;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.DefaultCookie;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.concurrent.Promise;
import java.io.IOException;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link EppServiceHandler}. */
class EppServiceHandlerTest {

  private static final String HELLO =
      """
      <?xml version="1.0" encoding="UTF-8" standalone="no"?>
      <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
        <hello/>
      </epp>
      """;

  private static final String RELAY_HOST = "registry.example.tld";
  private static final String RELAY_PATH = "/epp";
  private static final String CLIENT_ADDRESS = "epp.client.tld";
  private static final String PROTOCOL = "epp";
  private static final String ID_TOKEN = "fake.id.token";

  private X509Certificate clientCertificate;

  private final FrontendMetrics metrics = mock(FrontendMetrics.class);

  private final EppServiceHandler eppServiceHandler =
      new EppServiceHandler(
          RELAY_HOST, RELAY_PATH, false, () -> ID_TOKEN, HELLO.getBytes(UTF_8), metrics);

  private EmbeddedChannel channel;

  private static void setHandshakeSuccess(EmbeddedChannel channel, X509Certificate certificate) {
    @SuppressWarnings("unused")
    Promise<X509Certificate> unusedPromise =
        channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().setSuccess(certificate);
  }

  private void setHandshakeSuccess() {
    setHandshakeSuccess(channel, clientCertificate);
  }

  private static void setHandshakeFailure(EmbeddedChannel channel) {
    @SuppressWarnings("unused")
    Promise<X509Certificate> unusedPromise =
        channel
            .attr(CLIENT_CERTIFICATE_PROMISE_KEY)
            .get()
            .setFailure(new Exception("Handshake Failure"));
  }

  private void setHandshakeFailure() {
    setHandshakeFailure(channel);
  }

  private FullHttpRequest makeEppHttpRequest(String content, Cookie... cookies) throws IOException {
    return TestUtils.makeEppHttpRequest(
        content,
        RELAY_HOST,
        RELAY_PATH,
        ID_TOKEN,
        getCertificateHash(clientCertificate),
        CLIENT_ADDRESS,
        cookies);
  }

  @BeforeEach
  void beforeEach() throws Exception {
    clientCertificate = SelfSignedCaCertificate.create(new FakeClock()).cert();
    channel = setUpNewChannel(eppServiceHandler);
  }

  private static EmbeddedChannel setUpNewChannel(EppServiceHandler handler) {
    return new EmbeddedChannel(
        DefaultChannelId.newInstance(),
        new ChannelInitializer<EmbeddedChannel>() {
          @Override
          protected void initChannel(EmbeddedChannel ch) {
            ch.attr(REMOTE_ADDRESS_KEY).set(CLIENT_ADDRESS);
            ch.attr(CLIENT_CERTIFICATE_PROMISE_KEY).set(ch.eventLoop().newPromise());
            ch.pipeline().addLast(handler);
          }
        });
  }

  @Test
  void testSuccess_connectionMetrics_oneConnection() throws Exception {
    setHandshakeSuccess();
    String certHash = getCertificateHash(clientCertificate);
    assertThat(channel.isActive()).isTrue();
    verify(metrics).registerActiveConnection(PROTOCOL, certHash, channel);
    verifyNoMoreInteractions(metrics);
  }

  @Test
  void testSuccess_connectionMetrics_twoConnections_sameClient() throws Exception {
    setHandshakeSuccess();
    String certHash = getCertificateHash(clientCertificate);
    assertThat(channel.isActive()).isTrue();

    // Set up the second channel.
    EppServiceHandler eppServiceHandler2 =
        new EppServiceHandler(
            RELAY_HOST, RELAY_PATH, false, () -> ID_TOKEN, HELLO.getBytes(UTF_8), metrics);
    EmbeddedChannel channel2 = setUpNewChannel(eppServiceHandler2);
    setHandshakeSuccess(channel2, clientCertificate);

    assertThat(channel2.isActive()).isTrue();

    verify(metrics).registerActiveConnection(PROTOCOL, certHash, channel);
    verify(metrics).registerActiveConnection(PROTOCOL, certHash, channel2);
    verifyNoMoreInteractions(metrics);
  }

  @Test
  void testSuccess_connectionMetrics_twoConnections_differentClients() throws Exception {
    setHandshakeSuccess();
    String certHash = getCertificateHash(clientCertificate);
    assertThat(channel.isActive()).isTrue();

    // Set up the second channel.
    EppServiceHandler eppServiceHandler2 =
        new EppServiceHandler(
            RELAY_HOST, RELAY_PATH, false, () -> ID_TOKEN, HELLO.getBytes(UTF_8), metrics);
    EmbeddedChannel channel2 = setUpNewChannel(eppServiceHandler2);
    X509Certificate clientCertificate2 = SelfSignedCaCertificate.create(new FakeClock()).cert();
    setHandshakeSuccess(channel2, clientCertificate2);
    String certHash2 = getCertificateHash(clientCertificate2);

    assertThat(channel2.isActive()).isTrue();

    verify(metrics).registerActiveConnection(PROTOCOL, certHash, channel);
    verify(metrics).registerActiveConnection(PROTOCOL, certHash2, channel2);
    verifyNoMoreInteractions(metrics);
  }

  @Test
  void testSuccess_sendHelloUponHandshakeSuccess() throws Exception {
    // Nothing to pass to the next handler.
    assertThat((Object) channel.readInbound()).isNull();
    setHandshakeSuccess();
    // hello bytes should be passed to the next handler.
    FullHttpRequest helloRequest = channel.readInbound();
    assertThat(helloRequest).isEqualTo(makeEppHttpRequest(HELLO));
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_disconnectUponHandshakeFailure() throws Exception {
    // Nothing to pass to the next handler.
    assertThat((Object) channel.readInbound()).isNull();
    setHandshakeFailure();
    assertThat(channel.isActive()).isFalse();
  }

  @Test
  void testSuccess_sendRequestToNextHandler() throws Exception {
    setHandshakeSuccess();
    // First inbound message is hello.
    channel.readInbound();
    String content = "<epp>stuff</epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(content.getBytes(UTF_8)));
    FullHttpRequest request = channel.readInbound();
    assertThat(request).isEqualTo(makeEppHttpRequest(content));
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_sendRequestToNextHandler_canary() throws Exception {
    EppServiceHandler eppServiceHandler2 =
        new EppServiceHandler(
            RELAY_HOST, RELAY_PATH, true, () -> ID_TOKEN, HELLO.getBytes(UTF_8), metrics);
    channel = setUpNewChannel(eppServiceHandler2);
    setHandshakeSuccess();
    // First inbound message is hello.
    channel.readInbound();
    String content = "<epp>stuff</epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(content.getBytes(UTF_8)));
    FullHttpRequest request = channel.readInbound();
    assertThat(request)
        .isEqualTo(
            TestUtils.makeEppHttpRequest(
                content,
                RELAY_HOST,
                RELAY_PATH,
                true,
                ID_TOKEN,
                getCertificateHash(clientCertificate),
                CLIENT_ADDRESS));
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_sendResponseToNextHandler() throws Exception {
    setHandshakeSuccess();
    String content = "<epp>stuff</epp>";
    channel.writeOutbound(makeEppHttpResponse(content, HttpResponseStatus.OK));
    ByteBuf response = channel.readOutbound();
    assertThat(response).isEqualTo(Unpooled.wrappedBuffer(content.getBytes(UTF_8)));
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_sendResponseToNextHandler_andDisconnect() throws Exception {
    setHandshakeSuccess();
    String content = "<epp>stuff</epp>";
    HttpResponse response = makeEppHttpResponse(content, HttpResponseStatus.OK);
    response.headers().set(ProxyHttpHeaders.EPP_SESSION, "close");
    channel.writeOutbound(response);
    ByteBuf expectedResponse = channel.readOutbound();
    assertThat(Unpooled.wrappedBuffer(content.getBytes(UTF_8))).isEqualTo(expectedResponse);
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readOutbound()).isNull();
    // Channel is disconnected.
    assertThat(channel.isActive()).isFalse();
  }

  @Test
  void sendResponseToNextHandler_unrecognizedHeader() throws Exception {
    setHandshakeSuccess();
    String content = "<epp>stuff</epp>";
    HttpResponse response = makeEppHttpResponse(content, HttpResponseStatus.OK);
    response.headers().set("unrecognized-header", "test");
    channel.writeOutbound(response);
    ByteBuf expectedResponse = channel.readOutbound();
    assertThat(Unpooled.wrappedBuffer(content.getBytes(UTF_8))).isEqualTo(expectedResponse);
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testFailure_disconnectOnNonOKResponseStatus() throws Exception {
    setHandshakeSuccess();
    String content = "<epp>stuff</epp>";
    EncoderException thrown =
        assertThrows(
            EncoderException.class,
            () ->
                channel.writeOutbound(
                    makeEppHttpResponse(content, HttpResponseStatus.BAD_REQUEST)));
    assertThat(Throwables.getRootCause(thrown)).isInstanceOf(NonOkHttpResponseException.class);
    assertThat(thrown).hasMessageThat().contains(HttpResponseStatus.BAD_REQUEST.toString());
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(channel.isActive()).isFalse();
  }

  @Test
  void testSuccess_setCookies() throws Exception {
    setHandshakeSuccess();
    // First inbound message is hello.
    channel.readInbound();
    String responseContent = "<epp>response</epp>";
    Cookie cookie1 = new DefaultCookie("name1", "value1");
    Cookie cookie2 = new DefaultCookie("name2", "value2");
    channel.writeOutbound(
        makeEppHttpResponse(responseContent, HttpResponseStatus.OK, cookie1, cookie2));
    ByteBuf response = channel.readOutbound();
    assertThat(response).isEqualTo(Unpooled.wrappedBuffer(responseContent.getBytes(UTF_8)));
    String requestContent = "<epp>request</epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(requestContent.getBytes(UTF_8)));
    FullHttpRequest request = channel.readInbound();
    assertHttpRequestEquivalent(request, makeEppHttpRequest(requestContent, cookie1, cookie2));
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readInbound()).isNull();
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_updateCookies() throws Exception {
    setHandshakeSuccess();
    // First inbound message is hello.
    channel.readInbound();
    String responseContent1 = "<epp>response1</epp>";
    Cookie cookie1 = new DefaultCookie("name1", "value1");
    Cookie cookie2 = new DefaultCookie("name2", "value2");
    // First response written.
    channel.writeOutbound(
        makeEppHttpResponse(responseContent1, HttpResponseStatus.OK, cookie1, cookie2));
    channel.readOutbound();
    String requestContent1 = "<epp>request1</epp>";
    // First request written.
    channel.writeInbound(Unpooled.wrappedBuffer(requestContent1.getBytes(UTF_8)));
    FullHttpRequest request1 = channel.readInbound();
    assertHttpRequestEquivalent(request1, makeEppHttpRequest(requestContent1, cookie1, cookie2));
    String responseContent2 = "<epp>response2</epp>";
    Cookie cookie3 = new DefaultCookie("name3", "value3");
    Cookie newCookie2 = new DefaultCookie("name2", "newValue");
    // Second response written.
    channel.writeOutbound(
        makeEppHttpResponse(responseContent2, HttpResponseStatus.OK, cookie3, newCookie2));
    channel.readOutbound();
    String requestContent2 = "<epp>request2</epp>";
    // Second request written.
    channel.writeInbound(Unpooled.wrappedBuffer(requestContent2.getBytes(UTF_8)));
    FullHttpRequest request2 = channel.readInbound();
    // Cookies in second request should be updated.
    assertHttpRequestEquivalent(
        request2, makeEppHttpRequest(requestContent2, cookie1, newCookie2, cookie3));
    // Nothing further to pass to the next handler.
    assertThat((Object) channel.readInbound()).isNull();
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_registrarIdHeader_isSetFromSessionInfoCookie() throws Exception {
    setHandshakeSuccess();
    channel.readInbound(); // Read and discard the initial hello request.

    // Simulate a server response that sets the SESSION_INFO cookie.
    String registrarId = "TheRegistrar";
    String sessionInfoValue =
        BaseEncoding.base64Url()
            .encode(("alpha,clientId=" + registrarId + ",beta").getBytes(US_ASCII));
    Cookie sessionCookie = new DefaultCookie("SESSION_INFO", sessionInfoValue);
    channel.writeOutbound(
        makeEppHttpResponse("<epp>greeting</epp>", HttpResponseStatus.OK, sessionCookie));
    channel.readOutbound(); // Read and discard the response sent to the client.

    // Simulate a subsequent client request and check for the registrar ID header.
    String clientRequestContent = "<epp>login</epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(clientRequestContent.getBytes(UTF_8)));

    FullHttpRequest relayedRequest = channel.readInbound();
    FullHttpRequest expectedRequest = makeEppHttpRequest(clientRequestContent, sessionCookie);
    expectedRequest.headers().set(ProxyHttpHeaders.REGISTRAR_ID, registrarId);

    assertHttpRequestEquivalent(relayedRequest, expectedRequest);
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_registrarIdHeader_isNotSetWhenSessionInfoCookieIsMissing() throws Exception {
    setHandshakeSuccess();
    channel.readInbound(); // Read and discard the initial hello request.

    // Simulate a server response that does NOT set the SESSION_INFO cookie.
    Cookie otherCookie = new DefaultCookie("some_other_cookie", "some_value");
    channel.writeOutbound(
        makeEppHttpResponse("<epp>greeting</epp>", HttpResponseStatus.OK, otherCookie));
    channel.readOutbound(); // Read and discard the response sent to the client.

    // Simulate a subsequent client request and verify the header is absent.
    String clientRequestContent = "<epp>login</epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(clientRequestContent.getBytes(UTF_8)));

    FullHttpRequest relayedRequest = channel.readInbound();
    FullHttpRequest expectedRequest = makeEppHttpRequest(clientRequestContent, otherCookie);

    assertHttpRequestEquivalent(relayedRequest, expectedRequest);
    assertThat(relayedRequest.headers().contains(ProxyHttpHeaders.REGISTRAR_ID)).isFalse();
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_registrarIdHeader_isNotSetWhenClientIdIsNull() throws Exception {
    setHandshakeSuccess();
    channel.readInbound(); // Read and discard the initial hello request.

    // Simulate a server response with a SESSION_INFO cookie where clientId is "null".
    String sessionInfoValue =
        BaseEncoding.base64Url().encode("alpha,clientId=null,beta".getBytes(US_ASCII));
    Cookie sessionCookie = new DefaultCookie("SESSION_INFO", sessionInfoValue);
    channel.writeOutbound(
        makeEppHttpResponse("<epp>greeting</epp>", HttpResponseStatus.OK, sessionCookie));
    channel.readOutbound(); // Read and discard the response sent to the client.

    // Simulate a subsequent client request and verify the header is absent.
    String clientRequestContent = "<epp>login</epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(clientRequestContent.getBytes(UTF_8)));

    FullHttpRequest relayedRequest = channel.readInbound();
    FullHttpRequest expectedRequest = makeEppHttpRequest(clientRequestContent, sessionCookie);

    assertHttpRequestEquivalent(relayedRequest, expectedRequest);
    assertThat(relayedRequest.headers().contains(ProxyHttpHeaders.REGISTRAR_ID)).isFalse();
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_forwardsCertificateChainValidatedAndHostnamesHeaders() throws Exception {
    channel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).set(true);
    channel
        .attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY)
        .set(ImmutableList.of("epp1.example.tld", "epp2.example.tld"));
    setHandshakeSuccess();

    FullHttpRequest helloRequest = channel.readInbound();
    FullHttpRequest expectedHelloRequest = makeEppHttpRequest(HELLO);
    expectedHelloRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    expectedHelloRequest
        .headers()
        .set(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, "epp1.example.tld,epp2.example.tld");
    assertHttpRequestEquivalent(helloRequest, expectedHelloRequest);

    String loginContent = "<epp><command><login/></command></epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(loginContent.getBytes(UTF_8)));
    FullHttpRequest loginRequest = channel.readInbound();
    FullHttpRequest expectedLoginRequest = makeEppHttpRequest(loginContent);
    expectedLoginRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    expectedLoginRequest
        .headers()
        .set(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, "epp1.example.tld,epp2.example.tld");
    assertHttpRequestEquivalent(loginRequest, expectedLoginRequest);

    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_omitsCertificateHostnamesHeaderWhenEmpty() throws Exception {
    channel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).set(true);
    channel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).set(ImmutableList.of());
    setHandshakeSuccess();

    FullHttpRequest helloRequest = channel.readInbound();
    FullHttpRequest expectedRequest = makeEppHttpRequest(HELLO);
    expectedRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");

    assertHttpRequestEquivalent(helloRequest, expectedRequest);
    assertThat(helloRequest.headers().contains(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isFalse();
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_omitsCertificateHostnamesHeaderWhenHostnamesAttrUnset() throws Exception {
    channel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).set(true);
    setHandshakeSuccess();

    FullHttpRequest helloRequest = channel.readInbound();
    FullHttpRequest expectedRequest = makeEppHttpRequest(HELLO);
    expectedRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");

    assertHttpRequestEquivalent(helloRequest, expectedRequest);
    assertThat(helloRequest.headers().contains(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isFalse();
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_forwardsChainValidatedFalseWhenChainNotValidated() throws Exception {
    channel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).set(false);
    channel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).set(ImmutableList.of("epp.untrusted.tld"));
    setHandshakeSuccess();

    FullHttpRequest helloRequest = channel.readInbound();
    FullHttpRequest expectedHelloRequest = makeEppHttpRequest(HELLO);
    assertHttpRequestEquivalent(helloRequest, expectedHelloRequest);
    assertThat(helloRequest.headers().get(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .isEqualTo("false");
    assertThat(helloRequest.headers().contains(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isFalse();

    String loginContent = "<epp><command><login/></command></epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(loginContent.getBytes(UTF_8)));
    FullHttpRequest loginRequest = channel.readInbound();
    FullHttpRequest expectedLoginRequest = makeEppHttpRequest(loginContent);
    assertHttpRequestEquivalent(loginRequest, expectedLoginRequest);
    assertThat(loginRequest.headers().get(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .isEqualTo("false");
    assertThat(loginRequest.headers().contains(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isFalse();

    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_defaultsChainValidatedToFalseWhenAttributesUnset() throws Exception {
    setHandshakeSuccess();

    FullHttpRequest helloRequest = channel.readInbound();
    assertHttpRequestEquivalent(helloRequest, makeEppHttpRequest(HELLO));
    assertThat(helloRequest.headers().get(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .isEqualTo("false");
    assertThat(helloRequest.headers().contains(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).isFalse();
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_truncatesOversizedCertificateHostnamesHeader() throws Exception {
    ImmutableList<String> oversizedHostnames =
        IntStream.range(0, 200)
            .mapToObj(i -> String.format("epp-host-%03d.registrar.example.tld", i))
            .collect(toImmutableList());
    channel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).set(true);
    channel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).set(oversizedHostnames);
    setHandshakeSuccess();

    String expectedHeader =
        formatHostnamesHeader(oversizedHostnames, getCertificateHash(clientCertificate))
            .orElseThrow();
    assertThat(expectedHeader.length()).isAtMost(MAX_HOSTNAMES_HEADER_BYTES);
    assertThat(expectedHeader.length()).isLessThan(String.join(",", oversizedHostnames).length());
    FullHttpRequest helloRequest = channel.readInbound();
    FullHttpRequest expectedHelloRequest = makeEppHttpRequest(HELLO);
    expectedHelloRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    expectedHelloRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, expectedHeader);
    assertHttpRequestEquivalent(helloRequest, expectedHelloRequest);

    String loginContent = "<epp><command><login/></command></epp>";
    channel.writeInbound(Unpooled.wrappedBuffer(loginContent.getBytes(UTF_8)));
    FullHttpRequest loginRequest = channel.readInbound();
    FullHttpRequest expectedLoginRequest = makeEppHttpRequest(loginContent);
    expectedLoginRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    expectedLoginRequest.headers().set(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, expectedHeader);
    assertHttpRequestEquivalent(loginRequest, expectedLoginRequest);
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(channel.isActive()).isTrue();
  }

  @Test
  void testSuccess_integratedPipelineWithSslServerInitializer() throws Exception {
    Instant validFrom = Instant.EPOCH;
    Instant validTo = Instant.parse("2100-01-01T00:00:00Z");
    SelfSignedCaCertificate serverSsc =
        SelfSignedCaCertificate.create("www.example.tld", validFrom, validTo);
    SelfSignedCaCertificate rootCa =
        SelfSignedCaCertificate.create("root-ca.tld", validFrom, validTo);
    SelfSignedCaCertificate untrustedCa =
        SelfSignedCaCertificate.create("untrusted-ca.tld", validFrom, validTo);
    KeyPair intermediateKeyPair = getKeyPair();
    X509Certificate intermediateCa =
        signIntermediateCa(rootCa, intermediateKeyPair, "intermediate-ca.tld", validFrom, validTo);
    KeyPair clientKeyPair = getKeyPair();
    X509Certificate trustedLeaf =
        signKeyPair(
            intermediateKeyPair.getPrivate(),
            intermediateCa,
            clientKeyPair,
            "Ignored.CN.TLD",
            validFrom,
            validTo,
            "EPP1.Example.TLD",
            "epp2.example.tld",
            "*.wild.example");
    X509Certificate untrustedLeaf =
        signKeyPairWithSans(untrustedCa, clientKeyPair, "ignored.cn.tld", "epp.untrusted.tld");

    X509TrustManager trustManager = createTrustManager(rootCa.cert());
    SslServerInitializer<LocalChannel> sslServerInitializer =
        createSslServerInitializer(
            true,
            true,
            SslProvider.JDK,
            serverSsc.key(),
            ImmutableList.of(serverSsc.cert()),
            trustManager);

    record CapturedRequest(HttpHeaders headers, String body) {}
    BlockingQueue<CapturedRequest> capturedRequests = new LinkedBlockingQueue<>();
    LocalAddress localAddress = new LocalAddress("INTEGRATED_SSL_EPP_PIPELINE");
    EventLoopGroup eventLoopGroup = new DefaultEventLoopGroup(2);
    Channel serverChannel = null;
    Channel trustedClient = null;
    Channel untrustedClient = null;
    try {
      serverChannel =
          new ServerBootstrap()
              .group(eventLoopGroup)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      ch.attr(REMOTE_ADDRESS_KEY).set(CLIENT_ADDRESS);
                      ch.pipeline()
                          .addLast(
                              sslServerInitializer,
                              new EppServiceHandler(
                                  RELAY_HOST,
                                  RELAY_PATH,
                                  false,
                                  () -> ID_TOKEN,
                                  HELLO.getBytes(UTF_8),
                                  metrics),
                              new SimpleChannelInboundHandler<FullHttpRequest>() {
                                @Override
                                protected void channelRead0(
                                    ChannelHandlerContext ctx, FullHttpRequest msg) {
                                  HttpHeaders headersCopy = new DefaultHttpHeaders();
                                  headersCopy.add(msg.headers());
                                  capturedRequests.add(
                                      new CapturedRequest(
                                          headersCopy, msg.content().toString(UTF_8)));
                                }
                              });
                    }
                  })
              .bind(localAddress)
              .syncUninterruptibly()
              .channel();

      trustedClient =
          connectMtlsClient(
              eventLoopGroup,
              localAddress,
              serverSsc.cert(),
              clientKeyPair,
              trustedLeaf,
              intermediateCa);
      CapturedRequest trustedHello = capturedRequests.poll(10, TimeUnit.SECONDS);
      assertThat(trustedHello).isNotNull();
      assertThat(trustedHello.body()).isEqualTo(HELLO);
      assertThat(trustedHello.headers().get(ProxyHttpHeaders.CERTIFICATE_HASH))
          .isEqualTo(getCertificateHash(trustedLeaf));
      assertThat(trustedHello.headers().get(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
          .isEqualTo("true");
      assertThat(trustedHello.headers().get(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
          .isEqualTo("epp1.example.tld,epp2.example.tld");

      untrustedClient =
          connectMtlsClient(
              eventLoopGroup, localAddress, serverSsc.cert(), clientKeyPair, untrustedLeaf);
      CapturedRequest untrustedHello = capturedRequests.poll(10, TimeUnit.SECONDS);
      assertThat(untrustedHello).isNotNull();
      assertThat(untrustedHello.body()).isEqualTo(HELLO);
      assertThat(untrustedHello.headers().get(ProxyHttpHeaders.CERTIFICATE_HASH))
          .isEqualTo(getCertificateHash(untrustedLeaf));
      assertThat(untrustedHello.headers().get(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
          .isEqualTo("false");
      assertThat(untrustedHello.headers().contains(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
          .isFalse();
    } finally {
      if (trustedClient != null) {
        trustedClient.close().syncUninterruptibly();
      }
      if (untrustedClient != null) {
        untrustedClient.close().syncUninterruptibly();
      }
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      eventLoopGroup.shutdownGracefully().syncUninterruptibly();
    }
  }

  private static Channel connectMtlsClient(
      EventLoopGroup eventLoopGroup,
      LocalAddress localAddress,
      X509Certificate serverCert,
      KeyPair clientKeyPair,
      X509Certificate... clientChain)
      throws Exception {
    Channel clientChannel =
        new Bootstrap()
            .group(eventLoopGroup)
            .channel(LocalChannel.class)
            .handler(
                new ChannelInitializer<LocalChannel>() {
                  @Override
                  protected void initChannel(LocalChannel ch) throws Exception {
                    SslHandler sslHandler =
                        SslContextBuilder.forClient()
                            .sslProvider(SslProvider.JDK)
                            .trustManager(serverCert)
                            .keyManager(clientKeyPair.getPrivate(), clientChain)
                            .build()
                            .newHandler(ch.alloc(), "www.example.tld", 12345);
                    ch.pipeline().addLast(sslHandler);
                  }
                })
            .connect(localAddress)
            .syncUninterruptibly()
            .channel();
    clientChannel.pipeline().get(SslHandler.class).handshakeFuture().get(10, TimeUnit.SECONDS);
    return clientChannel;
  }
}
