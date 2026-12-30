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

package google.registry.eppserver;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.base.Ticker;
import com.google.common.collect.ImmutableSet;
import google.registry.eppserver.EppServerModule.EppServerComponent;
import google.registry.eppserver.metric.EppPrometheusMetrics;
import google.registry.eppserver.metric.PrometheusMetricsServer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import java.io.IOException;
import java.time.Duration;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Unit tests for {@link EppServer}. */
@ExtendWith(MockitoExtension.class)
class EppServerTest {

  @Mock private EppServerComponent component;
  @Mock private PrometheusMetricsServer prometheusMetricsServer;

  private EppPrometheusMetrics prometheusMetrics;
  private EppServer eppServer;

  @BeforeEach
  void setUp() {
    prometheusMetrics = new EppPrometheusMetrics();
    when(component.protocols()).thenReturn(ImmutableSet.of());
    when(component.prometheusMetricsServer()).thenReturn(prometheusMetricsServer);
    when(component.eppPrometheusMetrics()).thenReturn(prometheusMetrics);
    eppServer = new EppServer(component);
  }

  @AfterEach
  void tearDown() {
    eppServer.stop();
  }

  @Test
  void testStartAndStop_managesPrometheusMetricsServerLifecycle() throws Exception {
    eppServer.start();
    verify(prometheusMetricsServer).start();

    eppServer.stop();
    verify(prometheusMetricsServer).stop();
  }

  @Test
  void testStart_metricsServerBindFailureDoesNotAbortStartup() throws Exception {
    doThrow(new IOException("Address already in use")).when(prometheusMetricsServer).start();

    eppServer.start();
    verify(prometheusMetricsServer).start();
  }

  @Test
  void testStart_metricsServerInvalidPortDoesNotAbortStartup() throws Exception {
    doThrow(new IllegalArgumentException("port out of range: -1"))
        .when(prometheusMetricsServer)
        .start();

    eppServer.start();
    verify(prometheusMetricsServer).start();
  }

  @Test
  void testQueueWaitHandlers_recordsWaitTimeWhenBusinessThreadIsBusy() throws Exception {
    AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
    Ticker fakeTicker =
        new Ticker() {
          @Override
          public long read() {
            return fakeNanos.get();
          }
        };
    EventExecutorGroup group = new DefaultEventExecutorGroup(1);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      CountDownLatch frame1Started = new CountDownLatch(1);
      CountDownLatch releaseFrame1 = new CountDownLatch(1);
      CountDownLatch frame2Done = new CountDownLatch(1);
      Queue<Object> received = new ConcurrentLinkedQueue<>();
      AtomicReference<Thread> frame1Thread = new AtomicReference<>();
      AtomicReference<Thread> frame2Thread = new AtomicReference<>();

      EppServer.addQueueWaitHandlers(channel.pipeline(), group, prometheusMetrics, fakeTicker);
      channel
          .pipeline()
          .addLast(
              group,
              "Downstream",
              new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                  received.add(msg);
                  if ("frame1".equals(msg)) {
                    frame1Thread.set(Thread.currentThread());
                    frame1Started.countDown();
                    try {
                      releaseFrame1.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                  } else {
                    frame2Thread.set(Thread.currentThread());
                    frame2Done.countDown();
                  }
                }
              });

      channel.writeInbound("frame1");
      assertThat(frame1Started.await(5, TimeUnit.SECONDS)).isTrue();

      // Enqueue frame 2 while the single business worker is occupied by frame 1, then advance 75ms.
      channel.writeInbound("frame2");
      fakeNanos.addAndGet(Duration.ofMillis(75).toNanos());
      releaseFrame1.countDown();

      assertThat(frame2Done.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(received).containsExactly("frame1", "frame2").inOrder();
      assertThat(frame2Thread.get()).isSameInstanceAs(frame1Thread.get());
      String rendered = prometheusMetrics.renderMetrics();
      assertThat(rendered)
          .contains("epp_server_business_group_queue_wait_seconds_bucket{le=\"0.001\"} 1\n");
      assertThat(rendered)
          .contains("epp_server_business_group_queue_wait_seconds_bucket{le=\"0.05\"} 1\n");
      assertThat(rendered)
          .contains("epp_server_business_group_queue_wait_seconds_bucket{le=\"0.1\"} 2\n");
      assertThat(rendered).contains("epp_server_business_group_queue_wait_seconds_sum 0.075000\n");
      assertThat(rendered).contains("epp_server_business_group_queue_wait_seconds_count 2\n");
    } finally {
      channel.finishAndReleaseAll();
      group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
    }
  }

  @Test
  void testQueueWaitHandlers_metricsFailureStillForwardsMessage() throws Exception {
    EppPrometheusMetrics failingMetrics = mock(EppPrometheusMetrics.class);
    doThrow(new RuntimeException("metrics failure"))
        .when(failingMetrics)
        .recordBusinessGroupQueueWait(any(Duration.class));
    EventExecutorGroup group = new DefaultEventExecutorGroup(1);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      AtomicReference<Object> received = new AtomicReference<>();
      CountDownLatch done = new CountDownLatch(1);
      EppServer.addQueueWaitHandlers(
          channel.pipeline(), group, failingMetrics, Ticker.systemTicker());
      channel
          .pipeline()
          .addLast(
              group,
              "Downstream",
              new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                  received.set(msg);
                  done.countDown();
                }
              });

      channel.writeInbound("hello-frame");
      assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(received.get()).isEqualTo("hello-frame");
    } finally {
      channel.finishAndReleaseAll();
      group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
    }
  }
}
