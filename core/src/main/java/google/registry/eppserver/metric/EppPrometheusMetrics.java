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
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Ascii;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Lock-free Prometheus golden-signal metrics for the integrated EPP server.
 *
 * <p>Emits {@code http_requests_total} and {@code http_request_duration_seconds} in Prometheus text
 * exposition format (version 0.0.4) so GKE Managed Service for Prometheus populates workload
 * Application Observability dashboards with per-EPP-command request rate, error rate, and latency.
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

  private static final double NANOS_PER_SECOND = 1_000_000_000.0;

  // Bounded allowlist of RFC 5730 commands permitted directly inside <command>...</command>.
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

  // Extracts the first RFC 5730 <result code="XXXX"> attribute from an EPP response.
  private static final Pattern RESULT_CODE_PATTERN =
      Pattern.compile(
          "<(?:[a-zA-Z0-9_-]+:)?result\\b[^<>]*\\bcode\\s*=\\s*[\"'](\\d{4})[\"']",
          Pattern.CASE_INSENSITIVE);

  private final ConcurrentHashMap<SeriesKey, SeriesCounters> series = new ConcurrentHashMap<>();

  @Inject
  public EppPrometheusMetrics() {}

  /** Records a single processed EPP frame with its classified command, status code, and latency. */
  public void recordRequest(String method, String code, Duration duration) {
    checkNotNull(method);
    checkNotNull(code);
    checkNotNull(duration);
    double durationSeconds =
        Math.max(0.0, duration.getSeconds() + duration.getNano() / NANOS_PER_SECOND);
    SeriesCounters counters =
        series.computeIfAbsent(new SeriesKey(method, code), _ -> new SeriesCounters());
    counters.record(durationSeconds);
  }

  /**
   * Extracts a bounded RFC 5730 EPP command label from request XML without full DOM parsing.
   *
   * <p>Uses a single-pass O(N) tag scanner (no regex backtracking) so malformed or adversarial
   * client input cannot trigger ReDoS before quota enforcement. Returns one of {@code hello},
   * {@code login}, {@code logout}, {@code check}, {@code info}, {@code create}, {@code delete},
   * {@code renew}, {@code transfer}, {@code update}, {@code poll}, or {@code other}.
   */
  public static String extractCommand(@Nullable String requestXml) {
    if (requestXml == null || requestXml.isEmpty()) {
      return "other";
    }
    int length = requestXml.length();
    boolean sawHello = false;
    int pos = 0;
    while (pos < length) {
      int open = requestXml.indexOf('<', pos);
      if (open < 0 || open + 1 >= length) {
        break;
      }
      if (requestXml.startsWith("<!--", open)) {
        int commentEnd = requestXml.indexOf("-->", open + 4);
        if (commentEnd < 0) {
          break;
        }
        pos = commentEnd + 3;
        continue;
      }
      char next = requestXml.charAt(open + 1);
      if (next == '/' || next == '?' || next == '!') {
        int close = requestXml.indexOf('>', open + 2);
        if (close < 0) {
          break;
        }
        pos = close + 1;
        continue;
      }

      int nameStart = open + 1;
      int nameEnd = scanTagNameEnd(requestXml, nameStart);
      if (nameEnd == nameStart) {
        pos = open + 1;
        continue;
      }
      if (nameEnd >= length) {
        break;
      }
      if (!isTagNameDelimiter(requestXml.charAt(nameEnd))) {
        pos = nameEnd;
        continue;
      }

      int tagClose = -1;
      int nextTag = length;
      for (int i = nameEnd; i < length; i++) {
        char c = requestXml.charAt(i);
        if (c == '>') {
          tagClose = i;
          break;
        }
        if (c == '<') {
          nextTag = i;
          break;
        }
      }
      if (tagClose < 0) {
        pos = nextTag;
        continue;
      }

      String localName = extractLocalTagName(requestXml, nameStart, nameEnd);
      if ("command".equals(localName) && requestXml.charAt(tagClose - 1) != '/') {
        return extractFirstChildCommand(requestXml, tagClose + 1);
      }
      if ("hello".equals(localName)) {
        sawHello = true;
      }
      pos = tagClose + 1;
    }
    return sawHello ? "hello" : "other";
  }

  private static String extractFirstChildCommand(String xml, int start) {
    int length = xml.length();
    int pos = start;
    while (pos < length) {
      while (pos < length && Character.isWhitespace(xml.charAt(pos))) {
        pos++;
      }
      if (pos >= length || xml.charAt(pos) != '<') {
        return "other";
      }
      if (xml.startsWith("<!--", pos)) {
        int commentEnd = xml.indexOf("-->", pos + 4);
        if (commentEnd < 0) {
          return "other";
        }
        pos = commentEnd + 3;
        continue;
      }
      int nameStart = pos + 1;
      int nameEnd = scanTagNameEnd(xml, nameStart);
      if (nameEnd == nameStart || nameEnd >= length || !isTagNameDelimiter(xml.charAt(nameEnd))) {
        return "other";
      }
      String localName = extractLocalTagName(xml, nameStart, nameEnd);
      return VALID_COMMANDS.contains(localName) ? localName : "other";
    }
    return "other";
  }

  private static int scanTagNameEnd(String xml, int start) {
    int i = start;
    while (i < xml.length()) {
      char c = xml.charAt(i);
      if ((c >= 'a' && c <= 'z')
          || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9')
          || c == '_'
          || c == '-'
          || c == ':') {
        i++;
      } else {
        break;
      }
    }
    return i;
  }

  private static boolean isTagNameDelimiter(char c) {
    return c == '>' || c == '/' || Character.isWhitespace(c);
  }

  private static String extractLocalTagName(String xml, int start, int end) {
    int colon = xml.indexOf(':', start);
    if (colon >= 0 && colon < end) {
      int secondColon = xml.indexOf(':', colon + 1);
      if (colon == start || colon == end - 1 || (secondColon >= 0 && secondColon < end)) {
        return "";
      }
      return Ascii.toLowerCase(xml.substring(colon + 1, end));
    }
    return Ascii.toLowerCase(xml.substring(start, end));
  }

  /**
   * Maps an internal HTTP status and EPP XML response payload to a bounded HTTP-style status code
   * label for Prometheus golden-signal error-rate queries.
   *
   * <p>Non-200 HTTP statuses (such as 400, 429, or 500) are preserved directly. For HTTP 200
   * responses carrying an RFC 5730 {@code <result code="XXXX">} element:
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
    String xml = new String(responsePayload, UTF_8);
    Matcher matcher = RESULT_CODE_PATTERN.matcher(xml);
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

  /** Renders all recorded metrics in Prometheus text exposition format (version 0.0.4). */
  public String renderMetrics() {
    // Snapshot each series once so counter totals and histogram +Inf/count match per scrape.
    ImmutableList<SeriesSnapshot> snapshots =
        series.keySet().stream()
            .sorted()
            .map(
                key -> {
                  SeriesCounters counters = series.get(key);
                  return counters != null ? counters.snapshot(key) : null;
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
          .append(snapshot.totalCount)
          .append('\n');
    }

    sb.append("# HELP http_request_duration_seconds EPP request processing duration in seconds.\n");
    sb.append("# TYPE http_request_duration_seconds histogram\n");
    for (SeriesSnapshot snapshot : snapshots) {
      String labelPrefix =
          "method=\"" + snapshot.key.method() + "\",code=\"" + snapshot.key.code() + "\"";
      for (int i = 0; i < BUCKET_LABELS.size(); i++) {
        sb.append("http_request_duration_seconds_bucket{")
            .append(labelPrefix)
            .append(",le=\"")
            .append(BUCKET_LABELS.get(i))
            .append("\"} ")
            .append(snapshot.cumulativeBuckets[i])
            .append('\n');
      }
      sb.append("http_request_duration_seconds_bucket{")
          .append(labelPrefix)
          .append(",le=\"+Inf\"} ")
          .append(snapshot.totalCount)
          .append('\n');
      sb.append("http_request_duration_seconds_sum{")
          .append(labelPrefix)
          .append("} ")
          .append(String.format(Locale.ROOT, "%.6f", snapshot.sumSeconds))
          .append('\n');
      sb.append("http_request_duration_seconds_count{")
          .append(labelPrefix)
          .append("} ")
          .append(snapshot.totalCount)
          .append('\n');
    }
    return sb.toString();
  }

  private record SeriesKey(String method, String code) implements Comparable<SeriesKey> {
    @Override
    public int compareTo(SeriesKey other) {
      int cmp = method.compareTo(other.method);
      return cmp != 0 ? cmp : code.compareTo(other.code);
    }
  }

  private static final class SeriesSnapshot {
    final SeriesKey key;
    final long[] cumulativeBuckets;
    final long totalCount;
    final double sumSeconds;

    SeriesSnapshot(SeriesKey key, long[] cumulativeBuckets, long totalCount, double sumSeconds) {
      this.key = key;
      this.cumulativeBuckets = cumulativeBuckets;
      this.totalCount = totalCount;
      this.sumSeconds = sumSeconds;
    }
  }

  private static final class SeriesCounters {
    // Non-cumulative per-bucket counters (+1 trailing slot for values exceeding the highest bound).
    // Computing cumulative prefix sums at scrape time guarantees monotonic buckets without locks.
    private final LongAdder[] bucketAdders;
    private final DoubleAdder sumSeconds = new DoubleAdder();

    SeriesCounters() {
      this.bucketAdders = new LongAdder[BUCKET_BOUNDS_SECONDS.size() + 1];
      for (int i = 0; i < bucketAdders.length; i++) {
        bucketAdders[i] = new LongAdder();
      }
    }

    void record(double durationSeconds) {
      int bucketIndex = BUCKET_BOUNDS_SECONDS.size();
      for (int i = 0; i < BUCKET_BOUNDS_SECONDS.size(); i++) {
        if (durationSeconds <= BUCKET_BOUNDS_SECONDS.get(i)) {
          bucketIndex = i;
          break;
        }
      }
      sumSeconds.add(durationSeconds);
      bucketAdders[bucketIndex].increment();
    }

    SeriesSnapshot snapshot(SeriesKey key) {
      long[] cumulative = new long[BUCKET_BOUNDS_SECONDS.size()];
      long runningTotal = 0;
      for (int i = 0; i < BUCKET_BOUNDS_SECONDS.size(); i++) {
        runningTotal += bucketAdders[i].sum();
        cumulative[i] = runningTotal;
      }
      long totalCount = runningTotal + bucketAdders[BUCKET_BOUNDS_SECONDS.size()].sum();
      return new SeriesSnapshot(key, cumulative, totalCount, sumSeconds.sum());
    }
  }
}
