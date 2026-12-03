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

package google.registry.config;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static google.registry.util.BuildPathUtils.getProjectRoot;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.primitives.Longs;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Unit tests guarding critical Jetty HTTP connector settings. */
class JettyHttpConfigTest {

  private static final Path JETTY_HTTP_INI =
      getProjectRoot().resolve("jetty/src/main/jetty-base/start.d/http.ini");

  /**
   * Google Cloud Load Balancing enforces a fixed 600s backend keep-alive timeout. Jetty's idle
   * timeout must stay strictly above 600s so GCLB closes idle connections first instead of racing
   * with Jetty and returning HTTP 503 connection-termination errors.
   */
  private static final long GCLB_KEEPALIVE_TIMEOUT_MILLIS = 600_000L;

  @Test
  void testJettyHttpIdleTimeoutExceedsGclbKeepAliveTimeout() throws IOException {
    String content = Files.readString(JETTY_HTTP_INI, UTF_8);
    long idleTimeoutMillis = parseIdleTimeoutMillis(content);
    assertWithMessage(
            "jetty.http.idleTimeout in %s must exceed GCLB's %s ms backend keep-alive timeout",
            JETTY_HTTP_INI, GCLB_KEEPALIVE_TIMEOUT_MILLIS)
        .that(idleTimeoutMillis)
        .isGreaterThan(GCLB_KEEPALIVE_TIMEOUT_MILLIS);
  }

  @Test
  void testParseIdleTimeoutMillis_valid() throws IOException {
    assertThat(parseIdleTimeoutMillis("# comment\njetty.http.idleTimeout=620000\n"))
        .isEqualTo(620_000L);
  }

  @Test
  void testParseIdleTimeoutMillis_commentedOutThrows() {
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () -> parseIdleTimeoutMillis("# jetty.http.idleTimeout=620000\n"));
    assertThat(thrown).hasMessageThat().contains("jetty.http.idleTimeout");
  }

  @Test
  void testParseIdleTimeoutMillis_nonNumericThrows() {
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () -> parseIdleTimeoutMillis("jetty.http.idleTimeout=not-a-number\n"));
    assertThat(thrown).hasMessageThat().contains("not-a-number");
  }

  private static long parseIdleTimeoutMillis(String iniContent) throws IOException {
    Properties properties = new Properties();
    properties.load(new StringReader(iniContent));
    String rawValue = properties.getProperty("jetty.http.idleTimeout");
    if (rawValue == null) {
      throw new IllegalStateException("jetty.http.idleTimeout must be explicitly configured");
    }
    Long parsed = Longs.tryParse(rawValue.trim());
    if (parsed == null) {
      throw new IllegalStateException(
          "jetty.http.idleTimeout must be a valid integer: " + rawValue);
    }
    return parsed;
  }
}
