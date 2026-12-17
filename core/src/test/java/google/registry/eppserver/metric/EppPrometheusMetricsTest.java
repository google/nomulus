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
import static google.registry.eppserver.metric.EppPrometheusMetrics.classifyStatusCode;
import static google.registry.eppserver.metric.EppPrometheusMetrics.extractCommand;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link EppPrometheusMetrics}. */
class EppPrometheusMetricsTest {

  @Test
  void testExtractCommand_allRfc5730Commands() {
    assertThat(extractCommand("<epp><command><login><clID>Reg</clID></login></command></epp>"))
        .isEqualTo("login");
    assertThat(extractCommand("<epp><command><logout/></command></epp>")).isEqualTo("logout");
    assertThat(extractCommand("<epp><command><check><domain:check/></check></command></epp>"))
        .isEqualTo("check");
    assertThat(extractCommand("<epp><command><info><domain:info/></info></command></epp>"))
        .isEqualTo("info");
    assertThat(extractCommand("<epp><command><create><domain:create/></create></command></epp>"))
        .isEqualTo("create");
    assertThat(extractCommand("<epp><command><delete><domain:delete/></delete></command></epp>"))
        .isEqualTo("delete");
    assertThat(extractCommand("<epp><command><renew><domain:renew/></renew></command></epp>"))
        .isEqualTo("renew");
    assertThat(
            extractCommand(
                "<epp><command><transfer op=\"request\">"
                    + "<domain:transfer/></transfer></command></epp>"))
        .isEqualTo("transfer");
    assertThat(extractCommand("<epp><command><update><domain:update/></update></command></epp>"))
        .isEqualTo("update");
    assertThat(extractCommand("<epp><command><poll op=\"req\"/></command></epp>"))
        .isEqualTo("poll");
    assertThat(
            extractCommand(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
                  <hello/>
                </epp>
                """))
        .isEqualTo("hello");
  }

  @Test
  void testExtractCommand_namespacesWhitespaceAndCase() {
    assertThat(
            extractCommand(
                """
                <epp:epp>
                  <epp:command attr="1">
                    <epp:Check>
                    </epp:Check>
                  </epp:command>
                </epp:epp>
                """))
        .isEqualTo("check");
    assertThat(extractCommand("<epp:epp><epp:HELLO /></epp:epp>")).isEqualTo("hello");
  }

  @Test
  void testExtractCommand_unknownOrMalformedFallsBackToOther() {
    assertThat(extractCommand(null)).isEqualTo("other");
    assertThat(extractCommand("")).isEqualTo("other");
    assertThat(extractCommand("not xml at all")).isEqualTo("other");
    assertThat(extractCommand("<epp><command><unknown/></command></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><extension><check/></extension></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><command/><check/></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><helloWorld/></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><commandFoo><check/></commandFoo></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><command><checkFoo/></command></epp>")).isEqualTo("other");
    assertThat(extractCommand("<:command><check/></:command>")).isEqualTo("other");
    assertThat(extractCommand("<a:b:command><check/></a:b:command>")).isEqualTo("other");
    assertThat(extractCommand("<command")).isEqualTo("other");
    assertThat(extractCommand("<command><")).isEqualTo("other");
    assertThat(extractCommand("<command><check")).isEqualTo("other");
    assertThat(extractCommand("<!-- unclosed comment <command><check/></command>"))
        .isEqualTo("other");
  }

  @Test
  void testExtractCommand_skipsCommentsAndUnclosedTags() {
    assertThat(
            extractCommand(
                "<epp><!-- <command><delete/></command> -->"
                    + "<command><!-- c --><create/></command></epp>"))
        .isEqualTo("create");
    assertThat(extractCommand("<command <command><check/></command>")).isEqualTo("check");
  }

  @Test
  void testExtractCommand_linearTimeOnPathologicalInput() {
    assertThat(extractCommand("<command ".repeat(10_000))).isEqualTo("other");
    assertThat(extractCommand("<-:command ".repeat(10_000))).isEqualTo("other");
    assertThat(extractCommand("<command" + " ".repeat(50_000))).isEqualTo("other");
  }

  @Test
  void testClassifyStatusCode_non200HttpPreserved() {
    byte[] successXml = "<epp><response><result code=\"1000\"/></response></epp>".getBytes(UTF_8);
    assertThat(classifyStatusCode(400, successXml)).isEqualTo("400");
    assertThat(classifyStatusCode(429, successXml)).isEqualTo("429");
    assertThat(classifyStatusCode(500, null)).isEqualTo("500");
  }

  @Test
  void testClassifyStatusCode_eppResultAwareMapping() {
    assertThat(classifyStatusCode(200, null)).isEqualTo("200");
    assertThat(classifyStatusCode(200, new byte[0])).isEqualTo("200");
    assertThat(classifyStatusCode(200, "<epp><greeting/></epp>".getBytes(UTF_8))).isEqualTo("200");

    // 1000-1999: EPP success
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"1000\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("200");
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"1500\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("200");

    // 2000-2399 and 2501-2599: client/auth/policy/session errors -> 400
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"2001\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("400");
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"2200\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("400");
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"2303\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("400");
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"2501\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("400");
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"2502\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("400");

    // 2400-2500: server/command failure -> 500
    assertThat(
            classifyStatusCode(
                200, "<epp><response><result code=\"2400\"/></response></epp>".getBytes(UTF_8)))
        .isEqualTo("500");
    assertThat(
            classifyStatusCode(
                200,
                "<epp:epp><epp:response><epp:result code='2500'/></epp:response></epp:epp>"
                    .getBytes(UTF_8)))
        .isEqualTo("500");
  }

  @Test
  void testRenderMetrics_emptyStillEmitsValidHeaders() {
    EppPrometheusMetrics metrics = new EppPrometheusMetrics();
    assertThat(metrics.renderMetrics())
        .isEqualTo(
            """
            # HELP http_requests_total Total number of EPP requests processed.
            # TYPE http_requests_total counter
            # HELP http_request_duration_seconds EPP request processing duration in seconds.
            # TYPE http_request_duration_seconds histogram
            """);
  }

  @Test
  void testRenderMetrics_cumulativeBucketsAndDeterministicOrdering() {
    EppPrometheusMetrics metrics = new EppPrometheusMetrics();
    metrics.recordRequest("info", "400", Duration.ofMillis(25));
    metrics.recordRequest("check", "200", Duration.ofMillis(5));
    metrics.recordRequest("check", "200", Duration.ofMillis(100));
    metrics.recordRequest("check", "200", Duration.ofSeconds(15));

    String rendered = metrics.renderMetrics();
    assertThat(rendered)
        .isEqualTo(
            """
            # HELP http_requests_total Total number of EPP requests processed.
            # TYPE http_requests_total counter
            http_requests_total{method="check",code="200"} 3
            http_requests_total{method="info",code="400"} 1
            # HELP http_request_duration_seconds EPP request processing duration in seconds.
            # TYPE http_request_duration_seconds histogram
            http_request_duration_seconds_bucket{method="check",code="200",le="0.005"} 1
            http_request_duration_seconds_bucket{method="check",code="200",le="0.01"} 1
            http_request_duration_seconds_bucket{method="check",code="200",le="0.025"} 1
            http_request_duration_seconds_bucket{method="check",code="200",le="0.05"} 1
            http_request_duration_seconds_bucket{method="check",code="200",le="0.1"} 2
            http_request_duration_seconds_bucket{method="check",code="200",le="0.25"} 2
            http_request_duration_seconds_bucket{method="check",code="200",le="0.5"} 2
            http_request_duration_seconds_bucket{method="check",code="200",le="1.0"} 2
            http_request_duration_seconds_bucket{method="check",code="200",le="2.5"} 2
            http_request_duration_seconds_bucket{method="check",code="200",le="5.0"} 2
            http_request_duration_seconds_bucket{method="check",code="200",le="10.0"} 2
            http_request_duration_seconds_bucket{method="check",code="200",le="+Inf"} 3
            http_request_duration_seconds_sum{method="check",code="200"} 15.105000
            http_request_duration_seconds_count{method="check",code="200"} 3
            http_request_duration_seconds_bucket{method="info",code="400",le="0.005"} 0
            http_request_duration_seconds_bucket{method="info",code="400",le="0.01"} 0
            http_request_duration_seconds_bucket{method="info",code="400",le="0.025"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="0.05"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="0.1"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="0.25"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="0.5"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="1.0"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="2.5"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="5.0"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="10.0"} 1
            http_request_duration_seconds_bucket{method="info",code="400",le="+Inf"} 1
            http_request_duration_seconds_sum{method="info",code="400"} 0.025000
            http_request_duration_seconds_count{method="info",code="400"} 1
            """);
  }

  @Test
  void testRecordRequest_negativeDurationClampedToZero() {
    EppPrometheusMetrics metrics = new EppPrometheusMetrics();
    metrics.recordRequest("hello", "200", Duration.ofMillis(-50));

    String rendered = metrics.renderMetrics();
    assertThat(rendered)
        .contains(
            "http_request_duration_seconds_bucket{method=\"hello\",code=\"200\",le=\"0.005\"} 1\n");
    assertThat(rendered)
        .contains("http_request_duration_seconds_sum{method=\"hello\",code=\"200\"} 0.000000\n");
  }
}
