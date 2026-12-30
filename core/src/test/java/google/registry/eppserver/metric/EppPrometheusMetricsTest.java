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
import static google.registry.eppserver.metric.EppPrometheusMetrics.MAX_COMMAND_SCAN_CHARS;
import static google.registry.eppserver.metric.EppPrometheusMetrics.MAX_RESPONSE_SCAN_BYTES;
import static google.registry.eppserver.metric.EppPrometheusMetrics.classifyStatusCode;
import static google.registry.eppserver.metric.EppPrometheusMetrics.extractCommand;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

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
  void testExtractCommand_namespacesIncludingDotsAndCaseSensitivity() {
    assertThat(
            extractCommand(
                """
                <my.epp:epp xmlns:my.epp="urn:ietf:params:xml:ns:epp-1.0">
                  <my.epp:command attr="1">
                    <my.epp:check>
                    </my.epp:check>
                  </my.epp:command>
                </my.epp:epp>
                """))
        .isEqualTo("check");
    assertThat(
            extractCommand(
                "<epp:epp xmlns:epp=\"urn:ietf:params:xml:ns:epp-1.0\"><epp:hello /></epp:epp>"))
        .isEqualTo("hello");
    // XML element names are case-sensitive in RFC 5730 and XmlTransformer.
    assertThat(extractCommand("<epp><command><Check/></command></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><Command><check/></Command></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><HELLO/></epp>")).isEqualTo("other");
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
  void testExtractCommand_preventsPiQuotedAndNestedSpoofing() {
    assertThat(
            extractCommand(
                "<?x ><command><delete/></command>?>"
                    + "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><hello/></epp>"))
        .isEqualTo("hello");
    assertThat(extractCommand("<epp><command><?pi ><delete/>?><check/></command></epp>"))
        .isEqualTo("check");
    assertThat(extractCommand("<epp attr=\"a>b\"><hello/></epp>")).isEqualTo("hello");
    assertThat(extractCommand("<epp attr=\"a><command><delete/></command>\"><hello/></epp>"))
        .isEqualTo("other");
    assertThat(
            extractCommand(
                "<epp><!-- <command><delete/></command> -->"
                    + "<command><!-- c --><create/></command></epp>"))
        .isEqualTo("create");
    assertThat(extractCommand("<epp><extension><hello/></extension></epp>")).isEqualTo("other");
    assertThat(extractCommand("<epp><extension><command><delete/></command></extension></epp>"))
        .isEqualTo("other");
    assertThat(
            extractCommand(
                "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                    + "<epp><hello/></epp>"))
        .isEqualTo("other");
  }

  @Test
  void testExtractCommand_rejectsDtdInternalSubsetsSafely() {
    // Control characters (closed, unclosed, and NUL) inside a DTD internal subset.
    assertThat(extractCommand("<!DOCTYPE a [\u0001]>")).isEqualTo("other");
    assertThat(extractCommand("<!DOCTYPE a [\u0001")).isEqualTo("other");
    assertThat(extractCommand("<!DOCTYPE a [\u0000]>")).isEqualTo("other");
    // Valid supplementary-plane character inside a DTD internal subset comment.
    assertThat(extractCommand("<!DOCTYPE a [<!-- \uD83D\uDE00 -->]><epp><hello/></epp>"))
        .isEqualTo("other");
    // XML 1.1 variants with control and supplementary-plane characters in DTD internal subsets.
    assertThat(extractCommand("<?xml version=\"1.1\"?><!DOCTYPE a [\u0001]><epp><hello/></epp>"))
        .isEqualTo("other");
    assertThat(
            extractCommand(
                "<?xml version=\"1.1\"?><!DOCTYPE a [<!-- \uD83D\uDE00 -->]><epp><hello/></epp>"))
        .isEqualTo("other");
  }

  @Test
  void testExtractCommand_capsScanningToLeadingPrefix() {
    String largeCreate =
        "<epp><command><create>"
            + "x".repeat(MAX_COMMAND_SCAN_CHARS * 4)
            + "</create></command></epp>";
    assertThat(extractCommand(largeCreate)).isEqualTo("create");

    String pushedPastCap =
        "<epp><!-- " + "a".repeat(MAX_COMMAND_SCAN_CHARS) + " --><command><check/></command></epp>";
    assertThat(extractCommand(pushedPastCap)).isEqualTo("other");
  }

  @Test
  void testExtractCommand_linearTimeOnPathologicalInput() {
    String repeatedOpen = "<a>".repeat(350_000);
    String repeatedChildren = "<epp>" + "<a></a>".repeat(200_000);
    String prefixedThenColonFree =
        "<epp xmlns:a=\"urn:x\"><a:x/>" + "<a></a>".repeat(200_000) + "</epp>";
    String repeatedCommandOpen = "<command ".repeat(10_000);
    String repeatedPrefixedCommandOpen = "<-:command ".repeat(10_000);
    String oversizedTag = "<epp><" + "A".repeat(100_000) + "/></epp>";
    // Warm up XmlTransformer and StAX static initialization outside the timed assertion.
    assertThat(extractCommand("<epp/>")).isEqualTo("other");

    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () -> {
          assertThat(extractCommand(repeatedOpen)).isEqualTo("other");
          assertThat(extractCommand(repeatedChildren)).isEqualTo("other");
          assertThat(extractCommand(prefixedThenColonFree)).isEqualTo("other");
          assertThat(extractCommand(repeatedCommandOpen)).isEqualTo("other");
          assertThat(extractCommand(repeatedPrefixedCommandOpen)).isEqualTo("other");
          assertThat(extractCommand(oversizedTag)).isEqualTo("other");
        });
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

    // Large response with result near the start still classifies from the bounded prefix.
    byte[] largeResponse =
        ("<epp><response><result code=\"2303\"/><resData>"
                + "x".repeat(MAX_RESPONSE_SCAN_BYTES * 4)
                + "</resData></response></epp>")
            .getBytes(UTF_8);
    assertThat(classifyStatusCode(200, largeResponse)).isEqualTo("400");

    // Result pushed beyond MAX_RESPONSE_SCAN_BYTES is ignored.
    byte[] beyondCap =
        ("<epp><!-- " + "a".repeat(MAX_RESPONSE_SCAN_BYTES) + " --><result code=\"2400\"/></epp>")
            .getBytes(UTF_8);
    assertThat(classifyStatusCode(200, beyondCap)).isEqualTo("200");
  }

  @Test
  void testRenderMetrics_preInitializesCountersAndOmitsEmptyHistograms() {
    EppPrometheusMetrics metrics = new EppPrometheusMetrics();
    String rendered = metrics.renderMetrics();
    assertThat(rendered)
        .startsWith(
            """
            # HELP http_requests_total Total number of EPP requests processed.
            # TYPE http_requests_total counter
            """);
    // 12 known methods x 4 pre-initialized status codes = 48 zero counters.
    long counterLines =
        rendered.lines().filter(line -> line.startsWith("http_requests_total{")).count();
    assertThat(counterLines).isEqualTo(48);
    assertThat(rendered).contains("http_requests_total{method=\"check\",code=\"200\"} 0\n");
    assertThat(rendered).contains("http_requests_total{method=\"create\",code=\"500\"} 0\n");
    assertThat(rendered).contains("http_requests_total{method=\"other\",code=\"429\"} 0\n");
    assertThat(rendered).doesNotContain("http_request_duration_seconds_bucket{");
    assertThat(rendered).doesNotContain("http_request_duration_seconds_sum{");
    assertThat(rendered).doesNotContain("http_request_duration_seconds_count{");
    assertThat(rendered)
        .contains("# TYPE epp_server_business_group_queue_wait_seconds histogram\n");
    assertThat(rendered)
        .contains("epp_server_business_group_queue_wait_seconds_bucket{le=\"0.001\"} 0\n");
    assertThat(rendered)
        .contains("epp_server_business_group_queue_wait_seconds_bucket{le=\"+Inf\"} 0\n");
    assertThat(rendered).contains("epp_server_business_group_queue_wait_seconds_sum 0.000000\n");
    assertThat(rendered).contains("epp_server_business_group_queue_wait_seconds_count 0\n");
  }

  @Test
  void testRenderMetrics_cumulativeBucketsAndDeterministicOrdering() {
    EppPrometheusMetrics metrics = new EppPrometheusMetrics();
    metrics.recordRequest("info", "400", Duration.ofMillis(25));
    metrics.recordRequest("check", "200", Duration.ofMillis(5));
    metrics.recordRequest("check", "200", Duration.ofMillis(100));
    metrics.recordRequest("check", "200", Duration.ofSeconds(15));

    String rendered = metrics.renderMetrics();
    assertThat(rendered).contains("http_requests_total{method=\"check\",code=\"200\"} 3\n");
    assertThat(rendered).contains("http_requests_total{method=\"info\",code=\"400\"} 1\n");
    assertThat(rendered).contains("http_requests_total{method=\"check\",code=\"500\"} 0\n");
    String histogramSection =
        rendered.substring(
            rendered.indexOf("# HELP http_request_duration_seconds"),
            rendered.indexOf("# HELP epp_server_business_group_queue_wait_seconds"));
    assertThat(histogramSection)
        .isEqualTo(
            """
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

  @Test
  void testRecordBusinessGroupQueueWait_rendersCumulativeBucketsAndClampsNegative() {
    EppPrometheusMetrics metrics = new EppPrometheusMetrics();
    metrics.recordBusinessGroupQueueWait(Duration.ofNanos(500_000));
    metrics.recordBusinessGroupQueueWait(Duration.ofMillis(5));
    metrics.recordBusinessGroupQueueWait(Duration.ofMillis(100));
    metrics.recordBusinessGroupQueueWait(Duration.ofSeconds(15));
    metrics.recordBusinessGroupQueueWait(Duration.ofMillis(-20));

    String rendered = metrics.renderMetrics();
    String queueWaitSection =
        rendered.substring(rendered.indexOf("# HELP epp_server_business_group_queue_wait_seconds"));
    assertThat(queueWaitSection)
        .isEqualTo(
            "# HELP epp_server_business_group_queue_wait_seconds"
                + " EPP businessGroup queue wait in seconds.\n"
                + """
                # TYPE epp_server_business_group_queue_wait_seconds histogram
                epp_server_business_group_queue_wait_seconds_bucket{le="0.001"} 2
                epp_server_business_group_queue_wait_seconds_bucket{le="0.005"} 3
                epp_server_business_group_queue_wait_seconds_bucket{le="0.01"} 3
                epp_server_business_group_queue_wait_seconds_bucket{le="0.025"} 3
                epp_server_business_group_queue_wait_seconds_bucket{le="0.05"} 3
                epp_server_business_group_queue_wait_seconds_bucket{le="0.1"} 4
                epp_server_business_group_queue_wait_seconds_bucket{le="0.25"} 4
                epp_server_business_group_queue_wait_seconds_bucket{le="0.5"} 4
                epp_server_business_group_queue_wait_seconds_bucket{le="1.0"} 4
                epp_server_business_group_queue_wait_seconds_bucket{le="2.5"} 4
                epp_server_business_group_queue_wait_seconds_bucket{le="5.0"} 4
                epp_server_business_group_queue_wait_seconds_bucket{le="10.0"} 4
                epp_server_business_group_queue_wait_seconds_bucket{le="+Inf"} 5
                epp_server_business_group_queue_wait_seconds_sum 15.105500
                epp_server_business_group_queue_wait_seconds_count 5
                """);
  }
}
