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

package google.registry.request;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.request.Modules.UrlConnectionServiceModule.DEFAULT_CONNECT_TIMEOUT_MS;
import static google.registry.request.Modules.UrlConnectionServiceModule.DEFAULT_READ_TIMEOUT_MS;
import static google.registry.request.Modules.UrlConnectionServiceModule.provideUrlConnectionService;

import java.net.HttpURLConnection;
import java.net.URI;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link Modules}. */
final class ModulesTest {

  @Test
  void testUrlConnectionService_httpsSetsTimeoutsAndTlsSocketFactory() throws Exception {
    UrlConnectionService service = provideUrlConnectionService();
    HttpURLConnection connection =
        service.createConnection(URI.create("https://example.com").toURL());
    assertThat(connection).isInstanceOf(HttpsURLConnection.class);
    assertThat(connection.getConnectTimeout()).isEqualTo(DEFAULT_CONNECT_TIMEOUT_MS);
    assertThat(connection.getReadTimeout()).isEqualTo(DEFAULT_READ_TIMEOUT_MS);
    SSLSocketFactory socketFactory = ((HttpsURLConnection) connection).getSSLSocketFactory();
    assertThat(socketFactory).isNotNull();
    assertThat(socketFactory).isNotSameInstanceAs(HttpsURLConnection.getDefaultSSLSocketFactory());
  }

  @Test
  void testUrlConnectionService_httpSetsTimeouts() throws Exception {
    UrlConnectionService service = provideUrlConnectionService();
    HttpURLConnection connection =
        service.createConnection(URI.create("http://example.com").toURL());
    assertThat(connection.getConnectTimeout()).isEqualTo(DEFAULT_CONNECT_TIMEOUT_MS);
    assertThat(connection.getReadTimeout()).isEqualTo(DEFAULT_READ_TIMEOUT_MS);
  }
}
