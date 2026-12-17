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

import static com.google.common.truth.Truth.assertThat;
import static google.registry.eppserver.metric.PrometheusMetricsServer.PROMETHEUS_CONTENT_TYPE;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link PrometheusMetricsServer}. */
class PrometheusMetricsServerTest {

  private EppPrometheusMetrics metrics;
  private PrometheusMetricsServer server;
  private HttpClient httpClient;

  @BeforeEach
  void setUp() {
    metrics = new EppPrometheusMetrics();
    server = new PrometheusMetricsServer(/* configuredPort= */ 0, metrics);
    httpClient = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    server.stop();
    httpClient.close();
  }

  @Test
  void testGetMetrics_servesPrometheusExpositionFormat() throws Exception {
    metrics.recordRequest("check", "200", Duration.ofMillis(42));
    server.start();

    HttpResponse<String> response =
        httpClient.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/metrics"))
                .GET()
                .build(),
            BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Type")).hasValue(PROMETHEUS_CONTENT_TYPE);
    assertThat(response.body()).contains("http_requests_total{method=\"check\",code=\"200\"} 1\n");
    assertThat(response.body())
        .contains("http_request_duration_seconds_sum{method=\"check\",code=\"200\"} 0.042000\n");
  }

  @Test
  void testPostMetrics_returnsMethodNotAllowed() throws Exception {
    server.start();

    HttpResponse<String> response =
        httpClient.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/metrics"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(405);
    assertThat(response.headers().firstValue("Allow")).hasValue("GET");
  }

  @Test
  void testUnknownPaths_returnNotFound() throws Exception {
    server.start();

    HttpResponse<String> subpathResponse =
        httpClient.send(
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.getPort() + "/metrics/extra"))
                .GET()
                .build(),
            BodyHandlers.ofString());
    assertThat(subpathResponse.statusCode()).isEqualTo(404);

    HttpResponse<String> rootResponse =
        httpClient.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/other"))
                .GET()
                .build(),
            BodyHandlers.ofString());
    assertThat(rootResponse.statusCode()).isEqualTo(404);
  }

  @Test
  void testLifecycle_idempotentStartAndStop() throws Exception {
    assertThrows(IllegalStateException.class, server::getPort);

    server.start();
    int port = server.getPort();
    assertThat(port).isGreaterThan(0);

    // Second start is a no-op and retains the bound port.
    server.start();
    assertThat(server.getPort()).isEqualTo(port);

    server.stop();
    assertThrows(IllegalStateException.class, server::getPort);

    // Second stop is a no-op.
    server.stop();
  }
}
