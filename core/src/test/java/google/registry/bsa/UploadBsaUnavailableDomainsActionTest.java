// Copyright 2024 The Nomulus Authors. All Rights Reserved.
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

package google.registry.bsa;

import static com.google.common.net.MediaType.PLAIN_TEXT_UTF_8;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.persistence.transaction.TransactionManagerFactory.replicaTm;
import static google.registry.persistence.transaction.TransactionManagerFactory.setJpaTm;
import static google.registry.persistence.transaction.TransactionManagerFactory.setReplicaJpaTm;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistReservedList;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.LogsSubject.assertAboutLogs;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static google.registry.util.DateTimeUtils.minusDays;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static jakarta.servlet.http.HttpServletResponse.SC_MOVED_TEMPORARILY;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static jakarta.servlet.http.HttpServletResponse.SC_TEMPORARY_REDIRECT;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.contrib.nio.testing.LocalStorageHelper;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.flogger.FluentLogger;
import com.google.common.hash.Hashing;
import com.google.common.io.ByteStreams;
import com.google.common.net.HostAndPort;
import com.google.common.net.InetAddresses;
import com.google.common.testing.TestLogHandler;
import com.google.gson.Gson;
import google.registry.bsa.api.BsaCredential;
import google.registry.bsa.api.BsaException;
import google.registry.bsa.persistence.BsaTld;
import google.registry.gcs.GcsUtils;
import google.registry.model.tld.Tld;
import google.registry.model.tld.Tld.TldType;
import google.registry.model.tld.label.ReservedList;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.persistence.transaction.JpaTransactionManager;
import google.registry.persistence.transaction.TransactionManager.ThrowingRunnable;
import google.registry.server.Route;
import google.registry.server.TestServer;
import google.registry.testing.FakeClock;
import google.registry.testing.FakeResponse;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;
import javax.annotation.Nullable;
import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Unit tests for {@link UploadBsaUnavailableDomainsAction}. */
@ExtendWith(MockitoExtension.class)
public class UploadBsaUnavailableDomainsActionTest {

  private static final String BUCKET = "domain-registry-bsa";

  private static final String API_URL = "https://upload.test/bsa";

  private static final Instant START_TIME = Instant.parse("2024-02-02T02:02:02Z");

  private final FakeClock clock = new FakeClock(START_TIME);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  private UploadBsaUnavailableDomainsAction action;

  @Mock BsaCredential bsaCredential;

  @Mock BsaEmailSender emailSender;

  private final GcsUtils gcsUtils = new GcsUtils(LocalStorageHelper.getOptions());

  private final FakeResponse response = new FakeResponse();

  private final TestLogHandler logHandler = new TestLogHandler();

  private static final Logger loggerToIntercept =
      Logger.getLogger(UploadBsaUnavailableDomainsAction.class.getCanonicalName());

  private final AtomicReference<Path> capturedTempFile = new AtomicReference<>();

  private final AtomicReference<OkHttpClient> capturedClient = new AtomicReference<>();

  private ImmutableList<ConnectionSpec> testConnectionSpecs;

  private Duration testCallTimeout;

  @BeforeEach
  void beforeEach() {
    resetServlets();
    logHandler.clear();
    loggerToIntercept.addHandler(logHandler);
    capturedTempFile.set(null);
    capturedClient.set(null);
    testConnectionSpecs = null;
    testCallTimeout = null;
    ReservedList reservedList =
        persistReservedList(
            "tld-reserved_list",
            "tine,FULLY_BLOCKED",
            "flagrant,NAME_COLLISION",
            "jimmy,RESERVED_FOR_SPECIFIC_USE");
    createTld("tld");
    tm().transact(() -> tm().put(new BsaTld("tld", START_TIME)));
    persistResource(
        Tld.get("tld")
            .asBuilder()
            .setReservedLists(reservedList)
            .setBsaEnrollStartTime(Optional.of(START_INSTANT))
            .setTldType(TldType.REAL)
            .build());
    action =
        new UploadBsaUnavailableDomainsAction(
            clock, bsaCredential, gcsUtils, emailSender, BUCKET, API_URL, response) {
          @Override
          Path createTempGzipFile() throws IOException {
            Path tempFile = super.createTempGzipFile();
            capturedTempFile.set(tempFile);
            return tempFile;
          }

          @Override
          OkHttpClient createHttpClient() {
            OkHttpClient client = super.createHttpClient();
            if (testConnectionSpecs != null || testCallTimeout != null) {
              OkHttpClient.Builder builder = client.newBuilder();
              if (testConnectionSpecs != null) {
                builder.connectionSpecs(testConnectionSpecs);
              }
              if (testCallTimeout != null) {
                builder.callTimeout(testCallTimeout);
              }
              client = builder.build();
            }
            capturedClient.set(client);
            return client;
          }
        };
  }

  @AfterEach
  void afterEach() throws IOException {
    loggerToIntercept.removeHandler(logHandler);
    resetServlets();
    if (capturedTempFile.get() != null) {
      Files.deleteIfExists(capturedTempFile.get());
    }
    if (capturedClient.get() != null) {
      capturedClient.get().dispatcher().executorService().shutdown();
      capturedClient.get().connectionPool().evictAll();
    }
  }

  private static void resetServlets() {
    Servlet.reset();
    StubResponseServlet.reset();
    SlowServlet.reset();
  }

  @Test
  void calculatesEntriesCorrectly() throws Exception {
    persistActiveDomain("foobar.tld");
    persistActiveDomain("ace.tld");
    persistDeletedDomain("not-blocked.tld", minusDays(START_TIME, 1));
    action.run();
    BlobId existingFile =
        BlobId.of(BUCKET, String.format("unavailable_domains_%s.txt", START_TIME));
    String blockList = new String(gcsUtils.readBytesFrom(existingFile), UTF_8);
    assertThat(blockList).isEqualTo("ace.tld\nflagrant.tld\nfoobar.tld\njimmy.tld\ntine.tld\n");
    assertThat(blockList).doesNotContain("not-blocked.tld");

    // This test currently fails in the upload-to-bsa step.
    verify(emailSender, times(1))
        .sendNotification("BSA daily upload completed with errors", "Please see logs for details.");
  }

  @Test
  void uploadToBsaTest() throws Exception {
    persistActiveDomain("foobar.tld");
    persistActiveDomain("ace.tld");
    persistDeletedDomain("not-blocked.tld", minusDays(START_TIME, 1));
    when(bsaCredential.getAuthToken()).thenReturn("test-auth-token");

    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);

    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = testServer.getUrl("/upload").toURI().toString();
      action.run();
    }

    String expectedData = "ace.tld\nflagrant.tld\nfoobar.tld\njimmy.tld\ntine.tld\n";
    byte[] rawGzipBytes = Servlet.lastRawGzipBytes.get();
    assertThat(rawGzipBytes).isNotNull();
    String compressedSha512 = Hashing.sha512().hashBytes(rawGzipBytes).toString();
    String uncompressedSha512 = Hashing.sha512().hashString(expectedData, US_ASCII).toString();
    assertThat(Servlet.lastZoneChecksum.get()).isEqualTo(compressedSha512);
    assertThat(compressedSha512).isNotEqualTo(uncompressedSha512);
    assertThat(Servlet.lastAuthHeader.get()).isEqualTo("Bearer test-auth-token");
    String expectedGzipFilename = String.format("unavailable_domains_%s.txt.gz", START_TIME);
    assertThat(Servlet.lastSubmittedFileName.get()).isEqualTo(expectedGzipFilename);
    assertThat(Servlet.lastGunzippedContent.get()).isEqualTo(expectedData);
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(
            Level.INFO,
            String.format(
                "Uploading unavailable domains list %s to %s with hash %s",
                expectedGzipFilename, action.apiUrl, compressedSha512));
    String expectedResponse =
        "Received response with code 200 from server: "
            + String.format("Checksum: [%s]\n%s\n", compressedSha512, expectedData)
                .replace('\n', '_');
    assertAboutLogs().that(logHandler).hasLogAtLevelWithMessage(Level.INFO, expectedResponse);
    verify(emailSender, times(1)).sendNotification("BSA daily upload completed successfully", "");
    assertTempFileDeleted();
    assertClientShutDown();
  }

  @Test
  void uploadToBsa_largeDomainListExceedingBuffer_matchesGzipChecksum() throws Exception {
    ImmutableSortedSet.Builder<String> domainsBuilder = ImmutableSortedSet.naturalOrder();
    StringBuilder expectedContent = new StringBuilder();
    for (int i = 0; i < 1000; i++) {
      String domain =
          String.format("%04d-%s.tld", i, Hashing.sha256().hashInt(i).toString().substring(0, 27));
      domainsBuilder.add(domain);
      expectedContent.append(domain).append('\n');
    }
    ImmutableSortedSet<String> domains = domainsBuilder.build();
    when(bsaCredential.getAuthToken()).thenReturn("test-auth-token");
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);

    boolean success;
    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = testServer.getUrl("/upload").toURI().toString();
      success = action.uploadToBsa(domains, START_TIME);
    }

    assertThat(success).isTrue();
    byte[] rawGzipBytes = Servlet.lastRawGzipBytes.get();
    assertThat(rawGzipBytes).isNotNull();
    assertThat(rawGzipBytes.length)
        .isGreaterThan(UploadBsaUnavailableDomainsAction.GZIP_BUFFER_SIZE);
    assertThat(Servlet.lastZoneChecksum.get())
        .isEqualTo(Hashing.sha512().hashBytes(rawGzipBytes).toString());
    assertThat(Servlet.lastGunzippedContent.get()).isEqualTo(expectedContent.toString());
    assertTempFileDeleted();
    assertClientShutDown();
  }

  @Test
  void uploadToBsa_non2xxResponse_failsNotifiesErrorsAndDeletesTempFile() throws Exception {
    persistActiveDomain("foobar.tld");
    StubResponseServlet.nextResponse.set(
        new StubResponse(SC_INTERNAL_SERVER_ERROR, null, "upstream failure"));
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);

    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = testServer.getUrl("/upload-stub").toURI().toString();
      action.run();
    }

    assertUploadFailedAndCleanedUp("500");
    assertThat(response.getPayload()).contains("upstream failure");
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(
            Level.SEVERE,
            "Failed to upload unavailable domains to BSA: status code 500 from server: upstream"
                + " failure");
  }

  @Test
  void uploadToBsa_non2xxResponseWithLineBreaks_sanitizesLog() throws Exception {
    persistActiveDomain("foobar.tld");
    StubResponseServlet.nextResponse.set(
        new StubResponse(SC_INTERNAL_SERVER_ERROR, null, "upstream failure\r\nforged log line"));
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);

    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = testServer.getUrl("/upload-stub").toURI().toString();
      action.run();
    }

    assertThat(response.getStatus()).isEqualTo(SC_INTERNAL_SERVER_ERROR);
    assertThat(response.getContentType()).isEqualTo(PLAIN_TEXT_UTF_8);
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(
            Level.SEVERE,
            "Failed to upload unavailable domains to BSA: status code 500 from server: upstream"
                + " failure__forged log line");
  }

  @Test
  void uploadToBsa_exactMaxErrorResponseBody_notTruncated() throws Exception {
    persistActiveDomain("foobar.tld");
    String exactMaxBody = "a".repeat(UploadBsaUnavailableDomainsAction.MAX_RESPONSE_BODY_BYTES);
    StubResponseServlet.nextResponse.set(
        new StubResponse(SC_INTERNAL_SERVER_ERROR, null, exactMaxBody));
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);

    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = testServer.getUrl("/upload-stub").toURI().toString();
      action.run();
    }

    assertUploadFailedAndCleanedUp(exactMaxBody);
    assertThat(response.getPayload()).doesNotContain("... (truncated)");
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(
            Level.SEVERE,
            "Failed to upload unavailable domains to BSA: status code 500 from server: "
                + exactMaxBody);
  }

  @Test
  void uploadToBsa_largeErrorResponseBody_truncatesLogAndPayload() throws Exception {
    persistActiveDomain("foobar.tld");
    String oversizedBody =
        "a".repeat(UploadBsaUnavailableDomainsAction.MAX_RESPONSE_BODY_BYTES + 1024)
            + "TRAILING_SENTINEL";
    StubResponseServlet.nextResponse.set(
        new StubResponse(SC_INTERNAL_SERVER_ERROR, null, oversizedBody));
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);

    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = testServer.getUrl("/upload-stub").toURI().toString();
      action.run();
    }

    assertUploadFailedAndCleanedUp("... (truncated)");
    assertThat(response.getPayload()).doesNotContain("TRAILING_SENTINEL");
    assertThat(response.getPayload().length())
        .isLessThan(UploadBsaUnavailableDomainsAction.MAX_RESPONSE_BODY_BYTES + 100);
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(
            Level.SEVERE,
            "Failed to upload unavailable domains to BSA: status code 500 from server: "
                + "a".repeat(UploadBsaUnavailableDomainsAction.MAX_RESPONSE_BODY_BYTES)
                + "... (truncated)");
  }

  @Test
  void reservedListLoad_doesNotNestInsideReplicaTransaction() throws Exception {
    ReservedList uncachedReservedList =
        persistReservedList("tld-uncached-reserved-list", "freshlabel,FULLY_BLOCKED");
    persistResource(Tld.get("tld").asBuilder().setReservedLists(uncachedReservedList).build());

    JpaTransactionManager originalPrimary = tm();
    JpaTransactionManager originalReplica = replicaTm();
    JpaTransactionManager spiedPrimary =
        mock(JpaTransactionManager.class, delegatesTo(originalPrimary));
    JpaTransactionManager spiedReplica =
        mock(JpaTransactionManager.class, delegatesTo(originalReplica));
    AtomicBoolean nestedInReplica = new AtomicBoolean(false);
    AtomicBoolean primaryReTransactCalled = new AtomicBoolean(false);
    doAnswer(
            invocation -> {
              primaryReTransactCalled.set(true);
              if (originalReplica.inTransaction()) {
                nestedInReplica.set(true);
              }
              return originalPrimary.reTransact(invocation.<Callable<?>>getArgument(0));
            })
        .when(spiedPrimary)
        .reTransact(any(Callable.class));

    setJpaTm(() -> spiedPrimary);
    setReplicaJpaTm(() -> spiedReplica);
    try {
      action.run();
    } finally {
      setJpaTm(() -> originalPrimary);
      setReplicaJpaTm(() -> originalReplica);
    }

    assertThat(primaryReTransactCalled.get()).isTrue();
    assertThat(nestedInReplica.get()).isFalse();
    verify(spiedReplica, never()).transact(any(ThrowingRunnable.class));
    BlobId existingFile = BlobId.of(BUCKET, "unavailable_domains_2024-02-02T02:02:02Z.txt");
    String blockList = new String(gcsUtils.readBytesFrom(existingFile), UTF_8);
    assertThat(blockList).isEqualTo("freshlabel.tld\n");
  }

  @Test
  void noActivatedBsaTlds_sendsNoDomainsNotification() {
    tm().transact(() -> tm().delete(BsaTld.createVkey("tld")));
    action.run();
    verify(emailSender, times(1))
        .sendNotification(
            "BSA daily upload found no domains to upload",
            "This is unexpected. Please investigate.");
  }

  @Test
  void ipv4OnlyDns_filtersOutIpv6Addresses() throws Exception {
    InetAddress ipv6First = InetAddress.getByName("2001:db8::1");
    InetAddress ipv4First = InetAddress.getByName("192.0.2.1");
    InetAddress ipv6Second = InetAddress.getByName("2001:db8::2");
    InetAddress ipv4Second = InetAddress.getByName("198.51.100.2");
    Dns delegate = hostname -> ImmutableList.of(ipv6First, ipv4First, ipv6Second, ipv4Second);

    assertThat(UploadBsaUnavailableDomainsAction.ipv4OnlyDns(delegate).lookup("example.com"))
        .containsExactly(ipv4First, ipv4Second)
        .inOrder();
  }

  @Test
  void ipv4OnlyDns_ipv6OnlyHost_throwsUnknownHostException() throws Exception {
    Dns delegate = hostname -> ImmutableList.of(InetAddress.getByName("2001:db8::1"));

    UnknownHostException thrown =
        assertThrows(
            UnknownHostException.class,
            () -> UploadBsaUnavailableDomainsAction.ipv4OnlyDns(delegate).lookup("example.com"));
    assertThat(thrown).hasMessageThat().contains("example.com");
  }

  @Test
  void createHttpClient_configuresHardenedDefaults() throws Exception {
    InetAddress ipv6 = InetAddress.getByName("2001:db8::1");
    InetAddress ipv4 = InetAddress.getByName("192.0.2.1");
    action.dns = hostname -> ImmutableList.of(ipv6, ipv4);
    OkHttpClient client = action.createHttpClient();
    try {
      assertThat(client.dns().lookup("example.com")).containsExactly(ipv4);
      assertThat(client.connectionSpecs()).containsExactly(ConnectionSpec.MODERN_TLS);
      assertThat(client.followRedirects()).isFalse();
      assertThat(client.followSslRedirects()).isFalse();
      assertThat(client.retryOnConnectionFailure()).isTrue();
      assertThat(client.connectTimeoutMillis()).isEqualTo(Duration.ofSeconds(15).toMillis());
      assertThat(client.readTimeoutMillis()).isEqualTo(Duration.ofSeconds(60).toMillis());
      assertThat(client.writeTimeoutMillis()).isEqualTo(Duration.ofSeconds(60).toMillis());
      assertThat(client.callTimeoutMillis()).isEqualTo(Duration.ofMinutes(2).toMillis());
    } finally {
      client.dispatcher().executorService().shutdown();
      client.connectionPool().evictAll();
    }
  }

  @Test
  void uploadToBsa_ipv6OnlyDns_failsNotifiesErrorsAndDeletesTempFile() {
    persistActiveDomain("foobar.tld");
    action.dns = hostname -> ImmutableList.of(InetAddresses.forString("2001:db8::1"));

    action.run();

    assertUploadFailedAndCleanedUp("No IPv4 addresses found for upload.test");
  }

  @Test
  void uploadToBsa_cleartextUrlRejectedByDefault_failsAndDeletesTempFile() throws Exception {
    persistActiveDomain("foobar.tld");

    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = testServer.getUrl("/upload").toURI().toString();
      action.run();
    }

    assertThat(Servlet.requestCount.get()).isEqualTo(0);
    assertUploadFailedAndCleanedUp("CLEARTEXT");
  }

  @ParameterizedTest
  @ValueSource(ints = {SC_MOVED_TEMPORARILY, SC_TEMPORARY_REDIRECT})
  void uploadToBsa_redirectNotFollowed_failsAndDeletesTempFile(int redirectStatus)
      throws Exception {
    persistActiveDomain("foobar.tld");
    StubResponseServlet.nextResponse.set(
        new StubResponse(redirectStatus, "/upload?token=secret-token#frag", "redirecting"));
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);

    int port;
    try (RunningTestServer testServer = startTestServer()) {
      port = testServer.getPort();
      action.apiUrl = testServer.getUrl("/upload-stub").toURI().toString();
      action.run();
    }

    assertThat(Servlet.requestCount.get()).isEqualTo(0);
    assertUploadFailedAndCleanedUp(
        String.format("BSA upload failed with status code %d", redirectStatus));
    String expectedLog =
        String.format(
            "Failed to upload unavailable domains to BSA: status code %d"
                + " (redirect to http://127.0.0.1:%d/upload) from server: redirecting",
            redirectStatus, port);
    assertAboutLogs().that(logHandler).hasLogAtLevelWithMessage(Level.SEVERE, expectedLog);
  }

  @Test
  void sanitizeRedirectLocation_handlesMissingUnparseableCredentialsAndLongPaths() {
    assertThat(
            UploadBsaUnavailableDomainsAction.sanitizeRedirectLocation(
                fakeRedirectResponse(/* location= */ null)))
        .isEqualTo("(none)");
    assertThat(UploadBsaUnavailableDomainsAction.sanitizeRedirectLocation(fakeRedirectResponse("")))
        .isEqualTo("(none)");
    assertThat(
            UploadBsaUnavailableDomainsAction.sanitizeRedirectLocation(
                fakeRedirectResponse("ftp://other.example/file")))
        .isEqualTo("(unparseable)");
    assertThat(
            UploadBsaUnavailableDomainsAction.sanitizeRedirectLocation(
                fakeRedirectResponse("http://[invalid")))
        .isEqualTo("(unparseable)");

    String longPath = "/" + "p".repeat(300);
    String expectedTruncated =
        ("https://other.example" + longPath)
                .substring(0, UploadBsaUnavailableDomainsAction.MAX_REDIRECT_LOCATION_CHARS)
            + "... (truncated)";
    assertThat(
            UploadBsaUnavailableDomainsAction.sanitizeRedirectLocation(
                fakeRedirectResponse(
                    "https://user:secretpass@other.example" + longPath + "?sig=secret#frag")))
        .isEqualTo(expectedTruncated);
  }

  private static Response fakeRedirectResponse(@Nullable String location) {
    Response.Builder builder =
        new Response.Builder()
            .request(new Request.Builder().url(API_URL).build())
            .protocol(Protocol.HTTP_1_1)
            .code(SC_TEMPORARY_REDIRECT)
            .message("Temporary Redirect");
    if (location != null) {
      builder.header("Location", location);
    }
    return builder.build();
  }

  @Test
  void uploadToBsa_callTimeout_failsAndDeletesTempFile() throws Exception {
    persistActiveDomain("foobar.tld");
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);
    testCallTimeout = Duration.ofSeconds(2);

    try (RunningTestServer testServer = startTestServer()) {
      try {
        action.apiUrl = testServer.getUrl("/upload-slow").toURI().toString();
        action.run();
      } finally {
        SlowServlet.releaseRequest.countDown();
      }
    }

    assertThat(SlowServlet.requestStarted.getCount()).isEqualTo(0);
    assertUploadFailedAndCleanedUp("timeout");
  }

  @Test
  void uploadToBsa_authTokenThrows_failsNotifiesErrorsWithoutCreatingTempFile() {
    persistActiveDomain("foobar.tld");
    when(bsaCredential.getAuthToken()).thenThrow(new BsaException("auth failure", false));

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_INTERNAL_SERVER_ERROR);
    assertThat(response.getContentType()).isEqualTo(PLAIN_TEXT_UTF_8);
    assertThat(response.getPayload())
        .contains("Error while attempting to upload to BSA: auth failure");
    verify(emailSender, times(1))
        .sendNotification("BSA daily upload completed with errors", "Please see logs for details.");
    verify(emailSender, never()).sendNotification("BSA daily upload completed successfully", "");
    assertThat(capturedTempFile.get()).isNull();
    assertThat(capturedClient.get()).isNull();
  }

  @Test
  void uploadToBsa_tempFileWriteFailure_failsAndDeletesTempPath() {
    persistActiveDomain("foobar.tld");
    action =
        new UploadBsaUnavailableDomainsAction(
            clock, bsaCredential, gcsUtils, emailSender, BUCKET, API_URL, response) {
          @Override
          Path createTempGzipFile() throws IOException {
            // Returning a directory causes Files.newOutputStream(...) to fail with IOException
            // deterministically regardless of OS user privileges, while still exercising finally
            // deletion when client has not yet been initialized.
            Path dir = Files.createTempDirectory("bsa-write-failure-test-");
            capturedTempFile.set(dir);
            return dir;
          }

          @Override
          OkHttpClient createHttpClient() {
            OkHttpClient client = super.createHttpClient();
            capturedClient.set(client);
            return client;
          }
        };

    action.run();

    assertUploadFailedAndDeletedTempFile("Error while attempting to upload to BSA:");
    assertThat(capturedClient.get()).isNull();
  }

  @Test
  void uploadToBsa_dualStackHostname_usesIpv4Address() throws Exception {
    persistActiveDomain("foobar.tld");
    AtomicReference<String> lookedUpHost = new AtomicReference<>();
    testConnectionSpecs = ImmutableList.of(ConnectionSpec.CLEARTEXT);
    try (RunningTestServer testServer = startTestServer()) {
      action.apiUrl = String.format("http://bsa.test:%d/upload", testServer.getPort());
      action.dns =
          hostname -> {
            lookedUpHost.set(hostname);
            return ImmutableList.of(
                InetAddresses.forString("2001:db8::1"), InetAddresses.forString("127.0.0.1"));
          };
      action.run();
    }

    assertThat(lookedUpHost.get()).isEqualTo("bsa.test");
    verify(emailSender, times(1)).sendNotification("BSA daily upload completed successfully", "");
    verify(emailSender, never())
        .sendNotification("BSA daily upload completed with errors", "Please see logs for details.");
    assertTempFileDeleted();
    assertClientShutDown();
  }

  private void assertUploadFailedAndCleanedUp(String expectedPayload) {
    assertUploadFailedAndDeletedTempFile(expectedPayload);
    assertClientShutDown();
  }

  private void assertUploadFailedAndDeletedTempFile(String expectedPayload) {
    assertThat(response.getStatus()).isEqualTo(SC_INTERNAL_SERVER_ERROR);
    assertThat(response.getContentType()).isEqualTo(PLAIN_TEXT_UTF_8);
    assertThat(response.getPayload()).contains(expectedPayload);
    verify(emailSender, times(1))
        .sendNotification("BSA daily upload completed with errors", "Please see logs for details.");
    verify(emailSender, never()).sendNotification("BSA daily upload completed successfully", "");
    assertTempFileDeleted();
  }

  private void assertTempFileDeleted() {
    assertThat(capturedTempFile.get()).isNotNull();
    assertThat(Files.exists(capturedTempFile.get())).isFalse();
  }

  private void assertClientShutDown() {
    assertThat(capturedClient.get()).isNotNull();
    assertThat(capturedClient.get().dispatcher().executorService().isShutdown()).isTrue();
    assertThat(capturedClient.get().connectionPool().connectionCount()).isEqualTo(0);
  }

  private RunningTestServer startTestServer() {
    TestServer testServer =
        new TestServer(
            HostAndPort.fromParts("127.0.0.1", 0),
            ImmutableMap.of(),
            ImmutableList.of(
                Route.route("/upload", Servlet.class),
                Route.route("/upload-stub", StubResponseServlet.class),
                Route.route("/upload-slow", SlowServlet.class)));
    testServer.start();
    try {
      ExecutorService executor = newSingleThreadExecutor();
      executor.execute(
          () -> {
            try {
              while (!Thread.currentThread().isInterrupted()) {
                testServer.process();
              }
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      return new RunningTestServer(testServer, executor);
    } catch (RuntimeException e) {
      testServer.stop();
      throw e;
    }
  }

  private static final class RunningTestServer implements AutoCloseable {
    private final TestServer server;
    private final ExecutorService executor;

    RunningTestServer(TestServer server, ExecutorService executor) {
      this.server = server;
      this.executor = executor;
    }

    URL getUrl(String path) {
      return server.getUrl(path);
    }

    int getPort() {
      return server.getPort();
    }

    @Override
    public void close() {
      boolean terminated = false;
      try {
        executor.shutdownNow();
        terminated = executor.awaitTermination(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        server.stop();
      }
      assertThat(terminated).isTrue();
    }
  }

  @MultipartConfig(
      location = "", // Directory for storing uploaded files. Use default when blank
      maxFileSize = 10485760L, // 10MB
      maxRequestSize = 20971520L, // 20MB
      fileSizeThreshold = 1048576 // Save in memory if file size < 1MB
      )
  public static class Servlet extends HttpServlet {
    private static final FluentLogger logger = FluentLogger.forEnclosingClass();
    static final AtomicInteger requestCount = new AtomicInteger();
    static final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    static final AtomicReference<String> lastSubmittedFileName = new AtomicReference<>();
    static final AtomicReference<String> lastZoneChecksum = new AtomicReference<>();
    static final AtomicReference<byte[]> lastRawGzipBytes = new AtomicReference<>();
    static final AtomicReference<String> lastGunzippedContent = new AtomicReference<>();

    static void reset() {
      requestCount.set(0);
      lastAuthHeader.set(null);
      lastSubmittedFileName.set(null);
      lastZoneChecksum.set(null);
      lastRawGzipBytes.set(null);
      lastGunzippedContent.set(null);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp)
        throws ServletException, IOException {
      requestCount.incrementAndGet();
      lastAuthHeader.set(req.getHeader("Authorization"));
      String checkSum = null;
      byte[] rawGzipBytes = null;
      try {
        for (Part part : req.getParts()) {
          switch (part.getName()) {
            case "zone" -> checkSum = readChecksum(part);
            case "file" -> {
              lastSubmittedFileName.set(part.getSubmittedFileName());
              rawGzipBytes = readRawBytes(part);
            }
          }
        }
      } catch (IOException | ServletException e) {
        logger.atInfo().withCause(e).log("Failed to parse multipart upload.");
      }
      lastZoneChecksum.set(checkSum);
      lastRawGzipBytes.set(rawGzipBytes);
      resp.setContentType("text/plain");
      if (checkSum == null || rawGzipBytes == null) {
        resp.setStatus(SC_BAD_REQUEST);
        try (PrintWriter writer = resp.getWriter()) {
          writer.print("Missing zone or file part");
        }
        return;
      }
      String actualCheckSum = Hashing.sha512().hashBytes(rawGzipBytes).toString();
      if (!actualCheckSum.equals(checkSum)) {
        resp.setStatus(SC_BAD_REQUEST);
        try (PrintWriter writer = resp.getWriter()) {
          writer.printf("Checksum mismatch: expected [%s], actual [%s]", checkSum, actualCheckSum);
        }
        return;
      }
      String content = gunzip(rawGzipBytes);
      lastGunzippedContent.set(content);
      resp.setStatus(SC_OK);
      try (PrintWriter writer = resp.getWriter()) {
        writer.printf("Checksum: [%s]\n%s\n", checkSum, content);
      }
    }

    private String readChecksum(Part part) throws IOException {
      try (InputStream is = part.getInputStream()) {
        return new Gson()
            .fromJson(new String(ByteStreams.toByteArray(is), UTF_8), Map.class)
            .getOrDefault("checkSum", "Not found")
            .toString();
      }
    }

    private byte[] readRawBytes(Part part) throws IOException {
      try (InputStream is = part.getInputStream()) {
        return ByteStreams.toByteArray(is);
      }
    }

    private String gunzip(byte[] compressedBytes) throws IOException {
      try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressedBytes))) {
        return new String(ByteStreams.toByteArray(gis), UTF_8);
      }
    }
  }

  record StubResponse(int status, @Nullable String location, String body) {}

  public static class StubResponseServlet extends HttpServlet {
    static final AtomicReference<StubResponse> nextResponse = new AtomicReference<>();

    static void reset() {
      nextResponse.set(null);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      StubResponse spec = nextResponse.get();
      resp.setStatus(spec.status());
      if (spec.location() != null) {
        resp.setHeader("Location", spec.location());
      }
      resp.setContentType("text/plain");
      try (PrintWriter writer = resp.getWriter()) {
        writer.print(spec.body());
      }
    }
  }

  public static class SlowServlet extends HttpServlet {
    static volatile CountDownLatch requestStarted = new CountDownLatch(1);
    static volatile CountDownLatch releaseRequest = new CountDownLatch(1);

    static void reset() {
      requestStarted = new CountDownLatch(1);
      releaseRequest = new CountDownLatch(1);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
      requestStarted.countDown();
      try {
        releaseRequest.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      resp.setStatus(SC_OK);
    }
  }
}
