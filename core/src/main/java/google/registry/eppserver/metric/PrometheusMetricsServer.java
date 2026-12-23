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

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.flogger.FluentLogger;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import google.registry.config.RegistryConfig.Config;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.annotation.Nullable;

/**
 * Lightweight cluster-internal HTTP server exposing {@code GET /metrics} for GKE Managed Service
 * for Prometheus scraping of the integrated EPP server.
 */
@Singleton
public class PrometheusMetricsServer {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  static final String METRICS_PATH = "/metrics";
  static final String PROMETHEUS_CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

  // Managed Service for Prometheus scrapes once per 30s; 2 daemon worker threads handle scrapes.
  // HttpServer's internal HTTP-Dispatcher thread is non-daemon and is stopped by stop(0).
  private static final int WORKER_THREADS = 2;

  private final int configuredPort;
  private final EppPrometheusMetrics metrics;

  @Nullable private HttpServer server;
  @Nullable private ExecutorService executor;

  @Inject
  public PrometheusMetricsServer(
      @Config("eppServerMetricsPort") int configuredPort, EppPrometheusMetrics metrics) {
    this.configuredPort = configuredPort;
    this.metrics = metrics;
  }

  /** Starts the internal Prometheus scrape endpoint on the configured port. */
  public synchronized void start() throws IOException {
    if (server != null) {
      return;
    }
    HttpServer httpServer = HttpServer.create(new InetSocketAddress(configuredPort), 0);
    ExecutorService workerPool = null;
    boolean started = false;
    try {
      workerPool =
          Executors.newFixedThreadPool(
              WORKER_THREADS,
              new ThreadFactoryBuilder().setNameFormat("epp-metrics-%d").setDaemon(true).build());
      httpServer.createContext(METRICS_PATH, this::handleMetrics);
      httpServer.setExecutor(workerPool);
      httpServer.start();
      started = true;
    } finally {
      if (!started) {
        try {
          httpServer.stop(0);
        } finally {
          if (workerPool != null) {
            workerPool.shutdownNow();
          }
        }
      }
    }
    this.server = httpServer;
    this.executor = workerPool;
    logger.atInfo().log(
        "Started EPP Prometheus metrics server on port %d.", httpServer.getAddress().getPort());
  }

  /** Stops the metrics HTTP server and releases its worker threads. */
  public synchronized void stop() {
    try {
      if (server != null) {
        server.stop(0);
      }
    } finally {
      server = null;
      if (executor != null) {
        executor.shutdownNow();
        executor = null;
      }
    }
  }

  /** Returns the actual bound port (useful when started with ephemeral port 0 in tests). */
  public synchronized int getPort() {
    if (server == null) {
      throw new IllegalStateException("PrometheusMetricsServer has not been started.");
    }
    return server.getAddress().getPort();
  }

  private void handleMetrics(HttpExchange exchange) throws IOException {
    try (exchange) {
      if (!METRICS_PATH.equals(exchange.getRequestURI().getPath())) {
        exchange.sendResponseHeaders(404, -1);
        return;
      }
      if (!"GET".equals(exchange.getRequestMethod())) {
        exchange.getResponseHeaders().set("Allow", "GET");
        exchange.sendResponseHeaders(405, -1);
        return;
      }
      byte[] body = metrics.renderMetrics().getBytes(UTF_8);
      exchange.getResponseHeaders().set("Content-Type", PROMETHEUS_CONTENT_TYPE);
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    }
  }
}
