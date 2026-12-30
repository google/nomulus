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
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.concurrent.SingleThreadEventExecutor;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
  void testBusinessGroup_recordsOffLoopQueueWaitWhenWorkerIsBusy() throws Exception {
    AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
    Ticker fakeTicker =
        new Ticker() {
          @Override
          public long read() {
            return fakeNanos.get();
          }
        };
    EventExecutorGroup group = EppServer.createBusinessGroup(1, prometheusMetrics, fakeTicker);
    try {
      EventExecutor executor = group.next();
      CountDownLatch task1Started = new CountDownLatch(1);
      CountDownLatch releaseTask1 = new CountDownLatch(1);
      CountDownLatch task2Done = new CountDownLatch(1);

      executor.execute(
          () -> {
            task1Started.countDown();
            try {
              releaseTask1.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      assertThat(task1Started.await(5, TimeUnit.SECONDS)).isTrue();

      // Enqueue task 2 while the single worker thread is occupied by task 1, then advance 75 ms.
      executor.execute(task2Done::countDown);
      fakeNanos.addAndGet(Duration.ofMillis(75).toNanos());
      releaseTask1.countDown();

      assertThat(task2Done.await(5, TimeUnit.SECONDS)).isTrue();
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
      group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
    }
  }

  @Test
  void testBusinessGroup_skipsInLoopReenqueueAndInstrumentsLazyExecute() throws Exception {
    AtomicLong fakeNanos = new AtomicLong(0L);
    Ticker fakeTicker =
        new Ticker() {
          @Override
          public long read() {
            return fakeNanos.get();
          }
        };
    EventExecutorGroup group = EppServer.createBusinessGroup(1, prometheusMetrics, fakeTicker);
    try {
      SingleThreadEventExecutor executor = (SingleThreadEventExecutor) group.next();
      CountDownLatch inLoopDone = new CountDownLatch(1);
      executor.execute(
          () -> {
            // Re-enqueue from inside the executor thread must not record a queue-wait sample.
            fakeNanos.addAndGet(Duration.ofSeconds(1).toNanos());
            executor.execute(inLoopDone::countDown);
          });
      assertThat(inLoopDone.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(prometheusMetrics.renderMetrics())
          .contains("epp_server_business_group_queue_wait_seconds_count 1\n");

      // Off-loop lazyExecute must also be instrumented.
      CountDownLatch lazyDone = new CountDownLatch(1);
      executor.lazyExecute(lazyDone::countDown);
      assertThat(lazyDone.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(prometheusMetrics.renderMetrics())
          .contains("epp_server_business_group_queue_wait_seconds_count 2\n");
    } finally {
      group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
    }
  }

  @Test
  void testBusinessGroup_metricsFailureDoesNotPreventTaskExecution() throws Exception {
    EppPrometheusMetrics failingMetrics = mock(EppPrometheusMetrics.class);
    doThrow(new RuntimeException("metrics failure"))
        .when(failingMetrics)
        .recordBusinessGroupQueueWait(any(Duration.class));
    EventExecutorGroup group =
        EppServer.createBusinessGroup(1, failingMetrics, Ticker.systemTicker());
    try {
      AtomicBoolean taskRan = new AtomicBoolean(false);
      CountDownLatch done = new CountDownLatch(1);
      group
          .next()
          .execute(
              () -> {
                taskRan.set(true);
                done.countDown();
              });
      assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(taskRan.get()).isTrue();
    } finally {
      group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
    }
  }
}
