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

package google.registry.eppserver.metric;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.monitoring.metrics.contrib.DistributionMetricSubject.assertThat;
import static com.google.monitoring.metrics.contrib.LongMetricSubject.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link FrontendMetrics}. */
class FrontendMetricsTest {

  private static final String PROTOCOL = "epp";
  private static final String CERT_HASH = "cert-hash-1";

  private FrontendMetrics metrics;

  @BeforeEach
  void setUp() {
    metrics = new FrontendMetrics(1.0, new Random(0));
    metrics.resetMetrics();
  }

  @AfterEach
  void tearDown() {
    metrics.resetMetrics();
  }

  @Test
  void testRegisterActiveConnection_tracksActiveAndClosedChannels() {
    EmbeddedChannel channel1 = new EmbeddedChannel(DefaultChannelId.newInstance());
    EmbeddedChannel channel2 = new EmbeddedChannel(DefaultChannelId.newInstance());
    try {
      metrics.registerActiveConnection(PROTOCOL, CERT_HASH, channel1);
      metrics.registerActiveConnection(PROTOCOL, CERT_HASH, channel2);
      assertThat(channel1.isActive()).isTrue();
      assertThat(channel2.isActive()).isTrue();
      assertThat(FrontendMetrics.activeConnectionsGauge)
          .hasValueForLabels(2, PROTOCOL, CERT_HASH)
          .and()
          .hasNoOtherValues();
      assertThat(FrontendMetrics.totalConnectionsCounter)
          .hasValueForLabels(2, PROTOCOL, CERT_HASH)
          .and()
          .hasNoOtherValues();

      @SuppressWarnings("unused")
      ChannelFuture unusedClose1 = channel1.close();
      assertThat(FrontendMetrics.activeConnectionsGauge)
          .hasValueForLabels(1, PROTOCOL, CERT_HASH)
          .and()
          .hasNoOtherValues();

      @SuppressWarnings("unused")
      ChannelFuture unusedClose2 = channel2.close();
      assertThat(FrontendMetrics.activeConnectionsGauge).hasNoOtherValues();
      assertThat(FrontendMetrics.totalConnectionsCounter)
          .hasValueForLabels(2, PROTOCOL, CERT_HASH)
          .and()
          .hasNoOtherValues();
    } finally {
      channel1.finishAndReleaseAll();
      channel2.finishAndReleaseAll();
    }
  }

  @Test
  void testRegisterActiveConnection_concurrentRegistrationsForSameLabelsRetainAllChannels()
      throws Exception {
    int threadCount = 16;
    ImmutableList<EmbeddedChannel> channels =
        IntStream.range(0, threadCount)
            .mapToObj(_ -> new EmbeddedChannel(DefaultChannelId.newInstance()))
            .collect(toImmutableList());
    CyclicBarrier barrier = new CyclicBarrier(threadCount);
    ExecutorService executor = Executors.newFixedThreadPool(threadCount);
    try {
      ImmutableList<Future<?>> futures =
          channels.stream()
              .map(
                  channel ->
                      executor.submit(
                          () -> {
                            barrier.await(5, TimeUnit.SECONDS);
                            metrics.registerActiveConnection(PROTOCOL, CERT_HASH, channel);
                            return null;
                          }))
              .collect(toImmutableList());
      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }

      assertThat(FrontendMetrics.activeConnectionsGauge)
          .hasValueForLabels(threadCount, PROTOCOL, CERT_HASH)
          .and()
          .hasNoOtherValues();
      assertThat(FrontendMetrics.totalConnectionsCounter)
          .hasValueForLabels(threadCount, PROTOCOL, CERT_HASH)
          .and()
          .hasNoOtherValues();

      for (EmbeddedChannel channel : channels) {
        @SuppressWarnings("unused")
        ChannelFuture unusedClose = channel.close();
      }
      assertThat(FrontendMetrics.activeConnectionsGauge).hasNoOtherValues();
    } finally {
      executor.shutdownNow();
      channels.forEach(EmbeddedChannel::finishAndReleaseAll);
    }
  }

  @Test
  void testRegisterQuotaRejectionAndResponseSent() {
    Random mockRandom = mock(Random.class);
    when(mockRandom.nextDouble()).thenReturn(0.1, 0.5);
    metrics = new FrontendMetrics(0.2, mockRandom);

    metrics.registerQuotaRejection("epp_connection_ip", "192.0.2.1");
    metrics.responseSent(PROTOCOL, CERT_HASH, Duration.ofMillis(12));
    metrics.responseSent(PROTOCOL, CERT_HASH, Duration.ofMillis(34));

    assertThat(FrontendMetrics.quotaRejectionsCounter)
        .hasValueForLabels(1, "epp_connection_ip", "192.0.2.1")
        .and()
        .hasNoOtherValues();
    assertThat(FrontendMetrics.latencyMs)
        .hasDataSetForLabels(ImmutableSet.of(12), PROTOCOL, CERT_HASH)
        .and()
        .hasNoOtherValues();
  }
}
