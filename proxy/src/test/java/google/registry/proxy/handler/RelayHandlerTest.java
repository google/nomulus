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

import static com.google.common.truth.Truth.assertThat;
import static google.registry.proxy.Protocol.PROTOCOL_KEY;
import static google.registry.proxy.handler.RelayHandler.RELAY_BUFFER_KEY;
import static google.registry.proxy.handler.RelayHandler.RELAY_CHANNEL_KEY;
import static google.registry.proxy.handler.RelayHandler.writeToRelayChannel;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import google.registry.proxy.Protocol;
import google.registry.proxy.Protocol.BackendProtocol;
import google.registry.proxy.Protocol.FrontendProtocol;
import google.registry.proxy.handler.RelayHandler.FullHttpRequestRelayHandler;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.Queue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link RelayHandler}. */
class RelayHandlerTest {

  private static final class ExpectedType {}

  private static final class OtherType {}

  private final RelayHandler<ExpectedType> relayHandler = new RelayHandler<>(ExpectedType.class);
  private final EmbeddedChannel inboundChannel = new EmbeddedChannel(relayHandler);
  private final EmbeddedChannel outboundChannel = new EmbeddedChannel();
  private final FrontendProtocol frontendProtocol =
      Protocol.frontendBuilder()
          .port(0)
          .name("FRONTEND")
          .handlerProviders(ImmutableList.of())
          .relayProtocol(
              Protocol.backendBuilder()
                  .host("host.invalid")
                  .port(0)
                  .name("BACKEND")
                  .handlerProviders(ImmutableList.of())
                  .build())
          .build();
  private final BackendProtocol backendProtocol = frontendProtocol.relayProtocol();

  @BeforeEach
  void beforeEach() {
    inboundChannel.attr(RELAY_CHANNEL_KEY).set(outboundChannel);
    inboundChannel.attr(RELAY_BUFFER_KEY).set(new ArrayDeque<>());
    inboundChannel.attr(PROTOCOL_KEY).set(frontendProtocol);
    outboundChannel.attr(PROTOCOL_KEY).set(backendProtocol);
  }

  @Test
  void testSuccess_relayInboundMessageOfExpectedType() {
    ExpectedType inboundMessage = new ExpectedType();
    // Relay handler intercepted the message, no further inbound message.
    assertThat(inboundChannel.writeInbound(inboundMessage)).isFalse();
    // Message wrote to outbound channel as-is.
    ExpectedType relayedMessage = outboundChannel.readOutbound();
    assertThat(relayedMessage).isEqualTo(inboundMessage);
  }

  @Test
  void testSuccess_ignoreInboundMessageOfOtherType() {
    OtherType inboundMessage = new OtherType();
    // Relay handler ignores inbound message of other types, the inbound message is passed along.
    assertThat(inboundChannel.writeInbound(inboundMessage)).isTrue();
    // Nothing is written into the outbound channel.
    ExpectedType relayedMessage = outboundChannel.readOutbound();
    assertThat(relayedMessage).isNull();
  }

  @Test
  void testSuccess_frontClosed() {
    inboundChannel.attr(RELAY_BUFFER_KEY).set(null);
    inboundChannel.attr(PROTOCOL_KEY).set(backendProtocol);
    outboundChannel.attr(PROTOCOL_KEY).set(frontendProtocol);
    ExpectedType inboundMessage = new ExpectedType();
    // Outbound channel (frontend) is closed.
    outboundChannel.finish();
    assertThat(inboundChannel.writeInbound(inboundMessage)).isFalse();
    ExpectedType relayedMessage = outboundChannel.readOutbound();
    assertThat(relayedMessage).isNull();
    // Inbound channel (backend) should stay open.
    assertThat(inboundChannel.isActive()).isTrue();
    assertThat(inboundChannel.attr(RELAY_BUFFER_KEY).get()).isNull();
  }

  @Test
  void testSuccess_backendClosed_enqueueBuffer() {
    ExpectedType inboundMessage = new ExpectedType();
    // Outbound channel (backend) is closed.
    outboundChannel.finish();
    assertThat(inboundChannel.writeInbound(inboundMessage)).isFalse();
    ExpectedType relayedMessage = outboundChannel.readOutbound();
    assertThat(relayedMessage).isNull();
    // Inbound channel (frontend) should stay open.
    assertThat(inboundChannel.isActive()).isTrue();
    assertThat(inboundChannel.attr(RELAY_BUFFER_KEY).get()).containsExactly(inboundMessage);
  }

  @Test
  void testSuccess_channelRead_relayNotSet() {
    ExpectedType inboundMessage = new ExpectedType();
    inboundChannel.attr(RELAY_CHANNEL_KEY).set(null);
    // Nothing to read.
    assertThat(inboundChannel.writeInbound(inboundMessage)).isFalse();
    // Inbound channel is closed.
    assertThat(inboundChannel.isActive()).isFalse();
  }

  private static FullHttpRequest makePostRequest(String body, String bearerToken) {
    byte[] bytes = body.getBytes(UTF_8);
    FullHttpRequest request =
        new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.POST, "/_dr/epp", Unpooled.wrappedBuffer(bytes));
    request
        .headers()
        .set(HttpHeaderNames.HOST, "localhost")
        .set(HttpHeaderNames.AUTHORIZATION, "Bearer " + bearerToken)
        .setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
    return request;
  }

  private static void drainOutboundToServer(EmbeddedChannel client, EmbeddedChannel server) {
    ByteBuf encoded;
    while ((encoded = client.readOutbound()) != null) {
      server.writeInbound(encoded);
    }
  }

  @Test
  void testSuccess_httpRequestRetry_preservesFullBodyAfterEncoderConsumesBuffer() {
    EmbeddedChannel frontend = new EmbeddedChannel(new FullHttpRequestRelayHandler());
    // Outbound sink fails after HttpClientCodec has already encoded (and consumed) the body.
    EmbeddedChannel failingBackend =
        new EmbeddedChannel(
            new ChannelOutboundHandlerAdapter() {
              @Override
              public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                ReferenceCountUtil.release(msg);
                promise.setFailure(new ClosedChannelException());
              }
            },
            new HttpClientCodec());
    frontend.attr(RELAY_CHANNEL_KEY).set(failingBackend);
    frontend.attr(RELAY_BUFFER_KEY).set(new ArrayDeque<>());
    frontend.attr(PROTOCOL_KEY).set(frontendProtocol);
    failingBackend.attr(PROTOCOL_KEY).set(backendProtocol);

    String payload1 = "x".repeat(100);
    FullHttpRequest request1 = makePostRequest(payload1, "secret-token-1");
    assertThat(frontend.writeInbound(request1)).isFalse();

    Queue<Object> relayBuffer = frontend.attr(RELAY_BUFFER_KEY).get();
    assertThat(relayBuffer).hasSize(1);

    // Reconnect to a healthy backend channel and replay buffered messages, then send a 2nd request.
    EmbeddedChannel healthyBackend = new EmbeddedChannel(new HttpClientCodec());
    healthyBackend.attr(PROTOCOL_KEY).set(backendProtocol);
    frontend.attr(RELAY_CHANNEL_KEY).set(healthyBackend);
    Object[] buffered = relayBuffer.toArray();
    relayBuffer.clear();
    for (Object msg : buffered) {
      writeToRelayChannel(frontend, healthyBackend, msg, true);
    }

    FullHttpRequest request2 = makePostRequest("<epp><hello/></epp>", "secret-token-2");
    assertThat(frontend.writeInbound(request2)).isFalse();

    EmbeddedChannel httpServer =
        new EmbeddedChannel(new HttpServerCodec(), new HttpObjectAggregator(512 * 1024));
    drainOutboundToServer(healthyBackend, httpServer);

    FullHttpRequest decoded1 = httpServer.readInbound();
    FullHttpRequest decoded2 = httpServer.readInbound();
    assertThat(decoded1).isNotNull();
    assertThat(decoded1.content().readableBytes()).isEqualTo(100);
    assertThat(decoded1.content().toString(UTF_8)).isEqualTo(payload1);
    assertThat(decoded2).isNotNull();
    assertThat(decoded2.content().toString(UTF_8)).isEqualTo("<epp><hello/></epp>");
    assertThat(decoded2.headers().get(HttpHeaderNames.AUTHORIZATION))
        .isEqualTo("Bearer secret-token-2");

    decoded1.release();
    decoded2.release();
    assertThat(request1.refCnt()).isEqualTo(0);
    assertThat(request2.refCnt()).isEqualTo(0);
  }
}
