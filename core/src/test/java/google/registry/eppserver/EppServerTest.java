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

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableSet;
import google.registry.eppserver.EppServerModule.EppServerComponent;
import google.registry.eppserver.metric.PrometheusMetricsServer;
import java.io.IOException;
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

  private EppServer eppServer;

  @BeforeEach
  void setUp() {
    when(component.protocols()).thenReturn(ImmutableSet.of());
    when(component.prometheusMetricsServer()).thenReturn(prometheusMetricsServer);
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
}
