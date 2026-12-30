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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static google.registry.xml.XmlTransformer.createXmlInputFactory;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.StringReader;
import java.time.Duration;
import java.util.Locale;
import java.util.MissingResourceException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.transform.stream.StreamSource;

/**
 * Thread-safe Prometheus golden-signal metrics for the integrated EPP server.
 *
 * <p>Emits {@code http_requests_total} and {@code http_request_duration_seconds} in Prometheus text
 * exposition format (version 0.0.4) so GKE Managed Service for Prometheus populates workload
 * Application Observability dashboards with per-EPP-command request rate, error rate, and latency,
 * along with {@code epp_server_business_group_queue_wait_seconds} to expose executor queue
 * saturation during bursts.
 */
@Singleton
public class EppPrometheusMetrics {

  /**
   * Standard Prometheus latency histogram buckets in seconds covering sub-10ms checks through
   * multi-second mutations.
   */
  private static final ImmutableList<Double> BUCKET_BOUNDS_SECONDS =
      ImmutableList.of(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0);

  private static final ImmutableList<String> BUCKET_LABELS =
      ImmutableList.of(
          "0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1.0", "2.5", "5.0", "10.0");

  /**
   * Histogram buckets in seconds for {@code businessGroup} queue wait time, covering sub-ms idle
   * handoffs through multi-second burst queueing.
   */
  private static final ImmutableList<Double> QUEUE_WAIT_BUCKET_BOUNDS_SECONDS =
      ImmutableList.of(0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0);

  private static final ImmutableList<String> QUEUE_WAIT_BUCKET_LABELS =
      ImmutableList.of(
          "0.001", "0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1.0", "2.5", "5.0",
          "10.0");

  private static final double NANOS_PER_SECOND = 1_000_000_000.0;

  // Valid RFC 5730 <epp><command><op> and <epp><hello/> sit at the start of the frame; capping the
  // scanned prefix bounds pre-quota CPU and memory on oversized frames.
  static final int MAX_COMMAND_SCAN_CHARS = 8192;

  // Avoid copying large info/poll responses; <result code="XXXX"> appears near the start.
  static final int MAX_RESPONSE_SCAN_BYTES = 2048;

  // Bounded allowlist of RFC 5730 commands permitted directly inside <epp><command>.
  private static final ImmutableSet<String> VALID_COMMANDS =
      ImmutableSet.of(
          "login",
          "logout",
          "check",
          "info",
          "create",
          "delete",
          "renew",
          "transfer",
          "update",
          "poll");

  private static final ImmutableSet<String> KNOWN_METHODS =
      ImmutableSet.<String>builder().addAll(VALID_COMMANDS).add("hello", "other").build();

  // Pre-initialized to 0 so GMP sets a 0 reset baseline and captures the first burst on new pods.
  private static final ImmutableList<String> PRE_INITIALIZED_CODES =
      ImmutableList.of("200", "400", "429", "500");

  private static final XMLInputFactory XML_INPUT_FACTORY = createStrictXmlInputFactory();

  // Extracts the first RFC 5730 <result code="XXXX"> attribute from an EPP response prefix.
  private static final Pattern RESULT_CODE_PATTERN =
      Pattern.compile(
          "<(?:[a-zA-Z0-9_-]+:)?result\\b[^<>]*\\bcode\\s*=\\s*[\"'](\\d{4})[\"']",
          Pattern.CASE_INSENSITIVE);

  private final ConcurrentHashMap<SeriesKey, HistogramCounters> series = new ConcurrentHashMap<>();
  private final HistogramCounters businessGroupQueueWait =
      new HistogramCounters(QUEUE_WAIT_BUCKET_BOUNDS_SECONDS);

  @Inject
  public EppPrometheusMetrics() {
    for (String method : KNOWN_METHODS) {
      for (String code : PRE_INITIALIZED_CODES) {
        series.put(new SeriesKey(method, code), new HistogramCounters(BUCKET_BOUNDS_SECONDS));
      }
    }
  }

  /** Records a single processed EPP frame with its classified command, status code, and latency. */
  public void recordRequest(String method, String code, Duration duration) {
    checkNotNull(method);
    checkNotNull(code);
    checkNotNull(duration);
    double durationSeconds = toNonNegativeSeconds(duration);
    HistogramCounters counters =
        series.computeIfAbsent(
            new SeriesKey(method, code), _ -> new HistogramCounters(BUCKET_BOUNDS_SECONDS));
    counters.record(durationSeconds);
  }

  /** Records how long an inbound EPP frame waited in the {@code businessGroup} queue. */
  public void recordBusinessGroupQueueWait(Duration queueWait) {
    checkNotNull(queueWait);
    businessGroupQueueWait.record(toNonNegativeSeconds(queueWait));
  }

  private static double toNonNegativeSeconds(Duration duration) {
    return Math.max(0.0, duration.getSeconds() + duration.getNano() / NANOS_PER_SECOND);
  }

  /**
   * Extracts a bounded RFC 5730 EPP command label from a leading prefix of request XML using the
   * XXE-hardened StAX parser from {@code XmlTransformer}.
   *
   * <p>Returns one of {@code hello}, {@code login}, {@code logout}, {@code check}, {@code info},
   * {@code create}, {@code delete}, {@code renew}, {@code transfer}, {@code update}, {@code poll},
   * or {@code other}.
   */
  public static String extractCommand(@Nullable String requestXml) {
    if (requestXml == null || requestXml.isEmpty()) {
      return "other";
    }
    String prefix =
        requestXml.length() <= MAX_COMMAND_SCAN_CHARS
            ? requestXml
            : requestXml.substring(0, MAX_COMMAND_SCAN_CHARS);
    XMLStreamReader reader = null;
    try {
      // Wrap in StreamSource so JDK XMLInputFactoryImpl bypasses its fTempReader cache and does
      // not retain the previous frame prefix (such as <login> credentials) on the static factory.
      reader = XML_INPUT_FACTORY.createXMLStreamReader(new StreamSource(new StringReader(prefix)));
      int depth = 0;
      boolean inCommand = false;
      while (reader.hasNext()) {
        int event = reader.next();
        if (event == XMLStreamConstants.DTD) {
          return "other";
        }
        if (event == XMLStreamConstants.START_ELEMENT) {
          depth++;
          String localName = reader.getLocalName();
          if (depth == 1 && !"epp".equals(localName)) {
            return "other";
          } else if (depth == 2) {
            if ("hello".equals(localName)) {
              return "hello";
            }
            inCommand = "command".equals(localName);
          } else if (depth == 3 && inCommand) {
            return VALID_COMMANDS.contains(localName) ? localName : "other";
          }
        } else if (event == XMLStreamConstants.END_ELEMENT) {
          if (depth == 2 && inCommand) {
            return "other";
          }
          depth--;
        }
      }
    } catch (XMLStreamException | MissingResourceException e) {
      return "other";
    } finally {
      if (reader != null) {
        try {
          reader.close();
        } catch (XMLStreamException ignored) {
          // StringReader-backed reader holds no external resources.
        }
      }
    }
    return "other";
  }

  /**
   * Maps an internal HTTP status and EPP XML response payload to a bounded HTTP-style status code
   * label for Prometheus golden-signal error-rate queries.
   *
   * <p>Non-200 HTTP statuses (such as 400, 429, or 500) are preserved directly. For HTTP 200
   * responses carrying an RFC 5730 {@code <result code="XXXX">} element within the leading response
   * prefix:
   *
   * <ul>
   *   <li>{@code 1000-1999} (EPP success) maps to {@code "200"}.
   *   <li>{@code 2400-2500} (EPP server/command failure) maps to {@code "500"}.
   *   <li>{@code 2000-2399} and {@code 2501-2599} (client/syntax/auth/policy/session errors) map to
   *       {@code "400"}.
   * </ul>
   *
   * <p>HTTP 200 responses without a {@code <result>} element (such as {@code <greeting>}) map to
   * {@code "200"}.
   */
  public static String classifyStatusCode(int httpStatus, @Nullable byte[] responsePayload) {
    if (httpStatus != 200) {
      return String.valueOf(httpStatus);
    }
    if (responsePayload == null || responsePayload.length == 0) {
      return "200";
    }
    int scanBytes = Math.min(responsePayload.length, MAX_RESPONSE_SCAN_BYTES);
    String xmlPrefix = new String(responsePayload, 0, scanBytes, UTF_8);
    Matcher matcher = RESULT_CODE_PATTERN.matcher(xmlPrefix);
    if (!matcher.find()) {
      return "200";
    }
    int eppCode;
    try {
      eppCode = Integer.parseInt(matcher.group(1));
    } catch (NumberFormatException e) {
      return "200";
    }
    if (eppCode >= 1000 && eppCode < 2000) {
      return "200";
    }
    if (eppCode >= 2400 && eppCode <= 2500) {
      return "500";
    }
    return "400";
  }

  /**
   * Renders all recorded metrics in Prometheus text exposition format (version 0.0.4).
   *
   * <p>Pre-initialized {@code http_requests_total} counters and the single-series {@code
   * epp_server_business_group_queue_wait_seconds} histogram are always emitted, while {@code
   * http_request_duration_seconds} series are omitted until observed.
   */
  public String renderMetrics() {
    // Snapshot each series atomically so counter totals and histogram buckets/+Inf/sum/count match.
    ImmutableList<SeriesSnapshot> snapshots =
        series.keySet().stream()
            .sorted()
            .map(
                key -> {
                  HistogramCounters counters = series.get(key);
                  return counters != null ? new SeriesSnapshot(key, counters.snapshot()) : null;
                })
            .filter(Objects::nonNull)
            .collect(toImmutableList());

    StringBuilder sb = new StringBuilder();
    sb.append("# HELP http_requests_total Total number of EPP requests processed.\n");
    sb.append("# TYPE http_requests_total counter\n");

    for (SeriesSnapshot snapshot : snapshots) {
      sb.append("http_requests_total{method=\"")
          .append(snapshot.key.method())
          .append("\",code=\"")
          .append(snapshot.key.code())
          .append("\"} ")
          .append(snapshot.histogram.totalCount)
          .append('\n');
    }

    sb.append("# HELP http_request_duration_seconds EPP request processing duration in seconds.\n");
    sb.append("# TYPE http_request_duration_seconds histogram\n");
    for (SeriesSnapshot snapshot : snapshots) {
      HistogramSnapshot histogram = snapshot.histogram;
      if (histogram.totalCount == 0) {
        continue;
      }
      String labelPrefix =
          "method=\"" + snapshot.key.method() + "\",code=\"" + snapshot.key.code() + "\"";
      for (int i = 0; i < BUCKET_LABELS.size(); i++) {
        sb.append("http_request_duration_seconds_bucket{")
            .append(labelPrefix)
            .append(",le=\"")
            .append(BUCKET_LABELS.get(i))
            .append("\"} ")
            .append(histogram.cumulativeBuckets[i])
            .append('\n');
      }
      sb.append("http_request_duration_seconds_bucket{")
          .append(labelPrefix)
          .append(",le=\"+Inf\"} ")
          .append(histogram.totalCount)
          .append('\n');
      sb.append("http_request_duration_seconds_sum{")
          .append(labelPrefix)
          .append("} ")
          .append(String.format(Locale.ROOT, "%.6f", histogram.sumSeconds))
          .append('\n');
      sb.append("http_request_duration_seconds_count{")
          .append(labelPrefix)
          .append("} ")
          .append(histogram.totalCount)
          .append('\n');
    }

    sb.append(
        "# HELP epp_server_business_group_queue_wait_seconds"
            + " EPP businessGroup queue wait in seconds.\n");
    sb.append("# TYPE epp_server_business_group_queue_wait_seconds histogram\n");
    HistogramSnapshot queueWaitSnapshot = businessGroupQueueWait.snapshot();
    for (int i = 0; i < QUEUE_WAIT_BUCKET_LABELS.size(); i++) {
      sb.append("epp_server_business_group_queue_wait_seconds_bucket{le=\"")
          .append(QUEUE_WAIT_BUCKET_LABELS.get(i))
          .append("\"} ")
          .append(queueWaitSnapshot.cumulativeBuckets[i])
          .append('\n');
    }
    sb.append("epp_server_business_group_queue_wait_seconds_bucket{le=\"+Inf\"} ")
        .append(queueWaitSnapshot.totalCount)
        .append('\n');
    sb.append("epp_server_business_group_queue_wait_seconds_sum ")
        .append(String.format(Locale.ROOT, "%.6f", queueWaitSnapshot.sumSeconds))
        .append('\n');
    sb.append("epp_server_business_group_queue_wait_seconds_count ")
        .append(queueWaitSnapshot.totalCount)
        .append('\n');
    return sb.toString();
  }

  private static XMLInputFactory createStrictXmlInputFactory() {
    XMLInputFactory factory = createXmlInputFactory();
    // Reject <!DOCTYPE immediately before JDK StAX's skipDTD scans internal subsets (which can
    // throw an uncaught MissingResourceException on invalid or supplementary-plane characters).
    factory.setProperty("jdk.xml.dtd.support", "deny");
    return factory;
  }

  private record SeriesKey(String method, String code) implements Comparable<SeriesKey> {
    @Override
    public int compareTo(SeriesKey other) {
      int cmp = method.compareTo(other.method);
      return cmp != 0 ? cmp : code.compareTo(other.code);
    }
  }

  private record SeriesSnapshot(SeriesKey key, HistogramSnapshot histogram) {}

  private static final class HistogramSnapshot {
    final long[] cumulativeBuckets;
    final long totalCount;
    final double sumSeconds;

    HistogramSnapshot(long[] cumulativeBuckets, long totalCount, double sumSeconds) {
      this.cumulativeBuckets = cumulativeBuckets;
      this.totalCount = totalCount;
      this.sumSeconds = sumSeconds;
    }
  }

  private static final class HistogramCounters {
    private final ImmutableList<Double> bucketBounds;
    // Non-cumulative per-bucket counts (+1 trailing slot for values above the highest bound).
    // Synchronizing per histogram keeps (buckets, count, sum) consistent across concurrent scrapes.
    private final long[] bucketCounts;
    private double sumSeconds = 0.0;

    HistogramCounters(ImmutableList<Double> bucketBounds) {
      this.bucketBounds = bucketBounds;
      this.bucketCounts = new long[bucketBounds.size() + 1];
    }

    synchronized void record(double durationSeconds) {
      int bucketIndex = bucketBounds.size();
      for (int i = 0; i < bucketBounds.size(); i++) {
        if (durationSeconds <= bucketBounds.get(i)) {
          bucketIndex = i;
          break;
        }
      }
      bucketCounts[bucketIndex]++;
      sumSeconds += durationSeconds;
    }

    synchronized HistogramSnapshot snapshot() {
      long[] cumulative = new long[bucketBounds.size()];
      long runningTotal = 0;
      for (int i = 0; i < bucketBounds.size(); i++) {
        runningTotal += bucketCounts[i];
        cumulative[i] = runningTotal;
      }
      long totalCount = runningTotal + bucketCounts[bucketBounds.size()];
      return new HistogramSnapshot(cumulative, totalCount, sumSeconds);
    }
  }
}
