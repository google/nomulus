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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.collect.Iterables.getLast;
import static com.google.common.net.MediaType.PLAIN_TEXT_UTF_8;
import static google.registry.bsa.persistence.Queries.getActivatedBsaTlds;
import static google.registry.model.tld.label.ReservedList.loadReservedLists;
import static google.registry.persistence.transaction.TransactionManagerFactory.replicaTm;
import static google.registry.request.Action.Method.GET;
import static google.registry.request.Action.Method.POST;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.cloud.storage.BlobId;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Ordering;
import com.google.common.flogger.FluentLogger;
import com.google.common.hash.Hashing;
import com.google.common.hash.HashingOutputStream;
import com.google.common.io.ByteStreams;
import google.registry.bsa.api.BsaCredential;
import google.registry.bsa.api.BsaException;
import google.registry.config.RegistryConfig.Config;
import google.registry.gcs.GcsUtils;
import google.registry.model.tld.Tld;
import google.registry.model.tld.label.ReservedList;
import google.registry.request.Action;
import google.registry.request.auth.Auth;
import google.registry.util.Clock;
import jakarta.inject.Inject;
import jakarta.persistence.TypedQuery;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;
import javax.annotation.Nullable;
import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Daily action that uploads unavailable domain names on applicable TLDs to BSA.
 *
 * <p>The upload is a single zipped text file containing combined details for all BSA-enrolled TLDs.
 * The text is a newline-delimited list of punycoded fully qualified domain names with a trailing
 * newline at the end, and contains all domains on each TLD that are registered and/or reserved.
 *
 * <p>The file is also uploaded to GCS to preserve it as a record for ourselves.
 */
@Action(
    service = Action.Service.BACKEND,
    path = "/_dr/task/uploadBsaUnavailableNames",
    method = {GET, POST},
    auth = Auth.AUTH_ADMIN)
public class UploadBsaUnavailableDomainsAction implements Runnable {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  private static final int BATCH_SIZE = 40000;

  // 8 KiB buffer avoids GZIPOutputStream's 512-byte default when compressing large domain lists.
  @VisibleForTesting static final int GZIP_BUFFER_SIZE = 8192;

  // Cap response body reads well below Cloud Logging's 256 KiB entry limit and pod heap so a
  // misbehaving upstream or proxy cannot exhaust memory while unavailableDomains is still live.
  @VisibleForTesting static final int MAX_RESPONSE_BODY_BYTES = 16 * 1024;

  // Cap logged redirect target length so oversized Location headers cannot flood logs.
  @VisibleForTesting static final int MAX_REDIRECT_LOCATION_CHARS = 256;

  private static final String TRUNCATION_SUFFIX = "... (truncated)";

  private static final MediaType APPLICATION_JSON = MediaType.get("application/json");
  private static final MediaType APPLICATION_OCTET_STREAM =
      MediaType.get("application/octet-stream");

  // Bound outbound HTTP calls so unresponsive peers cannot pin backend worker threads
  // indefinitely. Connect/read match UrlConnectionServiceModule (write matches read); callTimeout
  // caps the full multipart upload while leaving ample headroom for large compressed payloads.
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration CALL_TIMEOUT = Duration.ofMinutes(2);

  private static final ImmutableList<ConnectionSpec> DEFAULT_CONNECTION_SPECS =
      ImmutableList.of(ConnectionSpec.MODERN_TLS);

  Clock clock;

  BsaCredential bsaCredential;

  GcsUtils gcsUtils;

  String gcsBucket;

  String apiUrl;
  Dns dns = Dns.SYSTEM;
  BsaEmailSender emailSender;

  google.registry.request.Response response;

  @Inject
  public UploadBsaUnavailableDomainsAction(
      Clock clock,
      BsaCredential bsaCredential,
      GcsUtils gcsUtils,
      BsaEmailSender emailSender,
      @Config("bsaUnavailableDomainsGcsBucket") String gcsBucket,
      @Config("bsaUploadUnavailableDomainsUrl") String apiUrl,
      google.registry.request.Response response) {
    this.clock = clock;
    this.bsaCredential = bsaCredential;
    this.gcsUtils = gcsUtils;
    this.gcsBucket = gcsBucket;
    this.apiUrl = apiUrl;
    this.emailSender = emailSender;
    this.response = response;
  }

  @Override
  public void run() {
    // TODO(mcilwain): Implement a date Cursor, have the cronjob run frequently, and short-circuit
    //                 the run if the daily upload is already completed.
    Instant runTime = clock.now();
    ImmutableSortedSet<String> unavailableDomains = getUnavailableDomains(runTime);
    if (unavailableDomains.isEmpty()) {
      logger.atWarning().log("No unavailable domains found; terminating.");
      emailSender.sendNotification(
          "BSA daily upload found no domains to upload", "This is unexpected. Please investigate.");
    } else {
      boolean isGcsSuccess = uploadToGcs(unavailableDomains, runTime);
      boolean isBsaSuccess = uploadToBsa(unavailableDomains, runTime);
      if (isBsaSuccess && isGcsSuccess) {
        emailSender.sendNotification("BSA daily upload completed successfully", "");
      } else {
        emailSender.sendNotification(
            "BSA daily upload completed with errors", "Please see logs for details.");
      }
    }
  }

  /** Uploads the unavailable domains list to GCS in the unavailable domains bucket. */
  boolean uploadToGcs(ImmutableSortedSet<String> unavailableDomains, Instant runTime) {
    logger.atInfo().log("Uploading unavailable names file to GCS in bucket %s", gcsBucket);
    BlobId blobId = BlobId.of(gcsBucket, createFilename(runTime));
    // `gcsUtils.openOutputStream` returns a buffered stream
    try (OutputStream gcsOutput = gcsUtils.openOutputStream(blobId);
        Writer osWriter = new OutputStreamWriter(gcsOutput, US_ASCII)) {
      for (var domainName : unavailableDomains) {
        osWriter.write(domainName);
        osWriter.write("\n");
      }
      return true;
    } catch (Exception e) {
      logger.atSevere().withCause(e).log(
          "Error writing BSA unavailable domains to GCS; skipping to BSA upload ...");
      return false;
    }
  }

  boolean uploadToBsa(ImmutableSortedSet<String> unavailableDomains, Instant runTime) {
    OkHttpClient client = null;
    Path tempGzipFile = null;
    try {
      String authToken = bsaCredential.getAuthToken();
      tempGzipFile = createTempGzipFile();
      String sha512Hash = writeGzippedUnavailableDomains(tempGzipFile, unavailableDomains);
      String gzipFilename = String.format("%s.gz", createFilename(runTime));
      client = createHttpClient();
      Request request = buildUploadRequest(authToken, gzipFilename, sha512Hash, tempGzipFile);

      logger.atInfo().log(
          "Uploading unavailable domains list %s to %s with hash %s",
          gzipFilename, apiUrl, sha512Hash);
      try (Response uploadResponse = client.newCall(request).execute()) {
        return handleUploadResponse(uploadResponse);
      }
    } catch (IOException | BsaException e) {
      logger.atSevere().withCause(e).log("Error while attempting to upload to BSA, aborting.");
      setErrorResponse("Error while attempting to upload to BSA: " + e.getMessage());
      return false;
    } finally {
      cleanupUploadResources(tempGzipFile, client);
    }
  }

  private Request buildUploadRequest(
      String authToken, String gzipFilename, String sha512Hash, Path tempGzipFile) {
    RequestBody body =
        new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "zone",
                null,
                RequestBody.create(
                    String.format("{\"checkSum\": \"%s\"}", sha512Hash).getBytes(US_ASCII),
                    APPLICATION_JSON))
            .addFormDataPart(
                "file",
                gzipFilename,
                RequestBody.create(tempGzipFile.toFile(), APPLICATION_OCTET_STREAM))
            .build();
    return new Request.Builder()
        .url(apiUrl)
        .method("POST", body)
        .addHeader("Authorization", "Bearer " + authToken)
        .build();
  }

  private boolean handleUploadResponse(Response uploadResponse) throws IOException {
    String responseBody = readBoundedResponseBody(uploadResponse);
    String sanitizedResponseBody = sanitizeForLog(responseBody);
    if (!uploadResponse.isSuccessful()) {
      if (uploadResponse.isRedirect()) {
        logger.atSevere().log(
            "Failed to upload unavailable domains to BSA: status code %d (redirect to %s)"
                + " from server: %s",
            uploadResponse.code(), sanitizeRedirectLocation(uploadResponse), sanitizedResponseBody);
      } else {
        logger.atSevere().log(
            "Failed to upload unavailable domains to BSA: status code %d from server: %s",
            uploadResponse.code(), sanitizedResponseBody);
      }
      setErrorResponse(
          String.format(
              "BSA upload failed with status code %d: %s", uploadResponse.code(), responseBody));
      return false;
    }
    logger.atInfo().log(
        "Received response with code %d from server: %s",
        uploadResponse.code(), sanitizedResponseBody);
    return true;
  }

  private void setErrorResponse(String payload) {
    response.setStatus(SC_INTERNAL_SERVER_ERROR);
    response.setContentType(PLAIN_TEXT_UTF_8);
    response.setPayload(payload);
  }

  private static void cleanupUploadResources(
      @Nullable Path tempGzipFile, @Nullable OkHttpClient client) {
    if (tempGzipFile != null) {
      try {
        Files.deleteIfExists(tempGzipFile);
      } catch (IOException e) {
        logger.atWarning().withCause(e).log(
            "Failed to delete temporary BSA upload file %s", tempGzipFile);
      }
    }
    if (client != null) {
      client.dispatcher().executorService().shutdown();
      client.connectionPool().evictAll();
    }
  }

  /**
   * Creates a hardened {@link OkHttpClient}: IPv4-only DNS ensures egress via the allowlisted
   * static IPv4 NAT gateway rather than dual-stack IPv6; {@link ConnectionSpec#MODERN_TLS} blocks
   * cleartext HTTP; disabling redirects prevents forwarding Bearer credentials or downgrading
   * uploads; explicit timeouts bound unresponsive peers (b/597378630, b/598216700). OkHttp's
   * default {@code retryOnConnectionFailure(true)} is intentionally kept because full-snapshot file
   * uploads are idempotent, so retrying transient connection failures or 408 responses within
   * {@link #CALL_TIMEOUT} is safe.
   */
  @VisibleForTesting
  OkHttpClient createHttpClient() {
    return new OkHttpClient.Builder()
        .dns(ipv4OnlyDns(dns))
        .connectionSpecs(DEFAULT_CONNECTION_SPECS)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(CONNECT_TIMEOUT)
        .readTimeout(READ_TIMEOUT)
        .writeTimeout(WRITE_TIMEOUT)
        .callTimeout(CALL_TIMEOUT)
        .build();
  }

  private static String readBoundedResponseBody(Response uploadResponse) throws IOException {
    ResponseBody responseBody = uploadResponse.body();
    if (responseBody == null) {
      return "";
    }
    byte[] bytes =
        ByteStreams.toByteArray(
            ByteStreams.limit(responseBody.byteStream(), MAX_RESPONSE_BODY_BYTES + 1));
    Charset charset =
        Optional.ofNullable(responseBody.contentType())
            .map(mediaType -> mediaType.charset(UTF_8))
            .orElse(UTF_8);
    if (bytes.length > MAX_RESPONSE_BODY_BYTES) {
      return new String(bytes, 0, MAX_RESPONSE_BODY_BYTES, charset) + TRUNCATION_SUFFIX;
    }
    return new String(bytes, charset);
  }

  @VisibleForTesting
  static String sanitizeRedirectLocation(Response uploadResponse) {
    String location = uploadResponse.header("Location");
    if (location == null || location.isEmpty()) {
      return "(none)";
    }
    HttpUrl resolved = uploadResponse.request().url().resolve(location);
    if (resolved == null) {
      return "(unparseable)";
    }
    String sanitized =
        sanitizeForLog(
            resolved
                .newBuilder()
                .username("")
                .password("")
                .query(null)
                .fragment(null)
                .build()
                .toString());
    if (sanitized.length() > MAX_REDIRECT_LOCATION_CHARS) {
      return sanitized.substring(0, MAX_REDIRECT_LOCATION_CHARS) + TRUNCATION_SUFFIX;
    }
    return sanitized;
  }

  private static String sanitizeForLog(String value) {
    return value.replace('\r', '_').replace('\n', '_');
  }

  @VisibleForTesting
  static Dns ipv4OnlyDns(Dns delegate) {
    return hostname -> {
      ImmutableList<InetAddress> ipv4Addresses =
          delegate.lookup(hostname).stream()
              .filter(Inet4Address.class::isInstance)
              .collect(toImmutableList());
      if (ipv4Addresses.isEmpty()) {
        throw new UnknownHostException("No IPv4 addresses found for " + hostname);
      }
      return ipv4Addresses;
    };
  }

  private static String createFilename(Instant runTime) {
    return String.format("unavailable_domains_%s.txt", runTime.toString());
  }

  private ImmutableSortedSet<String> getUnavailableDomains(Instant runTime) {
    // Get list of TLDs to process.
    ImmutableSet<Tld> bsaEnabledTlds = getActivatedBsaTlds();
    if (bsaEnabledTlds.isEmpty()) {
      logger.atInfo().log("No activated BSA TLDs found.");
      return ImmutableSortedSet.of();
    }

    logger.atInfo().log(
        "Getting unavailable domains in TLDs: %s ...",
        bsaEnabledTlds.stream().map(Tld::getTldStr).collect(toImmutableSet()));

    ImmutableSortedSet.Builder<String> unavailableDomains =
        new ImmutableSortedSet.Builder<>(Ordering.natural());

    // Add domains on reserved lists to unavailable names list.
    // Loaded outside replicaTm() because ReservedList.loadReservedLists() falls back to tm() on
    // cache misses, which must not nest inside a replicaTm() transaction.
    for (Tld tld : bsaEnabledTlds) {
      for (ReservedList reservedList : loadReservedLists(tld.getReservedListNames())) {
        unavailableDomains.addAll(
            reservedList.getReservedListEntries().keySet().stream()
                .map(label -> toDomain(label, tld))
                .collect(toImmutableSet()));
      }
    }

    // Add existing domains to unavailable names list, in batches so as to not time out on replica.
    ImmutableSet<String> tldNames =
        bsaEnabledTlds.stream().map(Tld::getTldStr).collect(toImmutableSet());
    ImmutableList<String> domainsBatch;
    Optional<String> lastDomain = Optional.empty();
    do {
      final Optional<String> lastDomainCopy = lastDomain;
      domainsBatch =
          replicaTm()
              .transact(
                  () -> {
                    String sql =
                        String.format(
                            "SELECT domainName FROM Domain "
                                + "WHERE tld IN :tlds "
                                + "AND deletionTime > :now "
                                + "%s ORDER BY domainName ASC",
                            lastDomainCopy.isPresent()
                                ? "AND domainName > :lastInPreviousBatch"
                                : "");
                    TypedQuery<String> query =
                        replicaTm()
                            .query(sql, String.class)
                            .setParameter("tlds", tldNames)
                            .setParameter("now", runTime);
                    lastDomainCopy.ifPresent(l -> query.setParameter("lastInPreviousBatch", l));
                    return query
                        .setMaxResults(BATCH_SIZE)
                        .getResultStream()
                        .collect(toImmutableList());
                  });
      unavailableDomains.addAll(domainsBatch);
      lastDomain = Optional.ofNullable(domainsBatch.isEmpty() ? null : getLast(domainsBatch));
    } while (domainsBatch.size() == BATCH_SIZE);

    ImmutableSortedSet<String> result = unavailableDomains.build();
    logger.atInfo().log("Found %d total unavailable domains.", result.size());
    return result;
  }

  private static String toDomain(String domainLabel, Tld tld) {
    return String.format("%s.%s", domainLabel, tld.getTldStr());
  }

  @VisibleForTesting
  Path createTempGzipFile() throws IOException {
    return Files.createTempFile("bsa-unavailable-domains-", ".txt.gz");
  }

  /**
   * Writes the gzipped unavailable domains list to {@code targetFile} while computing the SHA-512
   * digest over the exact compressed bytes written.
   */
  private static String writeGzippedUnavailableDomains(
      Path targetFile, ImmutableSortedSet<String> unavailableDomains) throws IOException {
    try (OutputStream fileOut = new BufferedOutputStream(Files.newOutputStream(targetFile));
        HashingOutputStream hashingOut = new HashingOutputStream(Hashing.sha512(), fileOut);
        GZIPOutputStream gzipOut = new GZIPOutputStream(hashingOut, GZIP_BUFFER_SIZE);
        Writer writer = new OutputStreamWriter(gzipOut, US_ASCII)) {
      for (String name : unavailableDomains) {
        writer.write(name);
        writer.write('\n');
      }
      // Flush buffered characters into gzipOut, then finish the final deflate block and 8-byte
      // GZIP trailer into hashingOut before computing the digest (try-with-resources closes the
      // streams only after this block exits).
      writer.flush();
      gzipOut.finish();
      return hashingOut.hash().toString();
    }
  }
}
