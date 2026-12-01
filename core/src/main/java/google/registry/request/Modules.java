// Copyright 2017 The Nomulus Authors. All Rights Reserved.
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

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.JsonFactory;
import com.google.api.client.json.gson.GsonFactory;
import com.google.gson.Gson;
import dagger.Module;
import dagger.Provides;
import google.registry.tools.GsonUtils;
import jakarta.inject.Singleton;
import java.net.HttpURLConnection;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;

/** Dagger modules for services and other vendor classes. */
public final class Modules {

  /** Dagger module for {@link UrlConnectionService}. */
  @Module
  public static final class UrlConnectionServiceModule {
    // Default HTTP timeouts to prevent unresponsive peers from hanging worker threads indefinitely
    // (SO_TIMEOUT applies per socket read, so large streaming downloads continue as data arrives).
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 15_000;
    static final int DEFAULT_READ_TIMEOUT_MS = 60_000;

    @Provides
    static UrlConnectionService provideUrlConnectionService() {
      return url -> {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(DEFAULT_READ_TIMEOUT_MS);
        if (connection instanceof HttpsURLConnection httpsConnection) {
          SSLContext tls13Context = SSLContext.getInstance("TLSv1.3");
          tls13Context.init(null, null, null);
          httpsConnection.setSSLSocketFactory(tls13Context.getSocketFactory());
        }
        return connection;
      };
    }
  }

  /** Dagger module that causes the Google GSON parser to be used for Google APIs requests. */
  @Module
  public static final class GsonModule {
    @Provides
    @Singleton
    static JsonFactory provideJsonFactory() {
      return GsonFactory.getDefaultInstance();
    }

    @Provides
    @Singleton
    public static Gson provideGson() {
      return GsonUtils.provideGson();
    }
  }

  /** Dagger module that provides standard {@link NetHttpTransport}. */
  @Module
  public static final class NetHttpTransportModule {

    @Provides
    @Singleton
    static NetHttpTransport provideNetHttpTransport() {
      try {
        return GoogleNetHttpTransport.newTrustedTransport();
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }
  }
}
