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

package google.registry.util;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Throwables.throwIfInstanceOf;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.io.BaseEncoding.base64;
import static google.registry.util.DomainNameUtils.canonicalizeAndValidateHostname;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.stream.Collectors.joining;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ascii;
import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.FluentLogger;
import com.google.common.io.BaseEncoding;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CRLException;
import java.security.cert.CRLReason;
import java.security.cert.CertPathValidatorException;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.CertificateRevokedException;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathChecker;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CRL;
import java.security.cert.X509CRLEntry;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import javax.annotation.Tainted;
import javax.net.ssl.CertPathTrustManagerParameters;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.KeyPurposeId;

/** X.509 Public Key Infrastructure (PKI) helper functions. */
public final class X509Utils {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  /**
   * Maximum byte length of the {@link ProxyHttpHeaders#CERTIFICATE_HOSTNAMES} HTTP header value
   * (leaving headroom below Jetty's 8 KB request header limit for cookies, OIDC bearer tokens, and
   * other headers).
   */
  public static final int MAX_HOSTNAMES_HEADER_BYTES = 4096;

  /**
   * Maximum certificate chain length accepted for PKIX validation, matching OpenJDK's {@code
   * jdk.tls.maxCertificateChainLength} default. OpenJDK already enforces this limit during the TLS
   * handshake under {@code SslProvider.JDK}, while BoringSSL ({@code SslProvider.OPENSSL}) only
   * bounds raw byte size ({@code max_cert_list}), so this guards against unbounded PKIX CPU work on
   * untrusted chains across both providers.
   */
  public static final int MAX_CERTIFICATE_CHAIN_LENGTH = 10;

  /**
   * Maximum total DER-encoded byte size of a peer certificate chain (matching OpenJDK's 32 KB
   * {@code jdk.tls.maxHandshakeMessageSize} default) to bound unauthenticated EventLoop work.
   */
  public static final int MAX_CERTIFICATE_CHAIN_BYTES = 32 * 1024;

  // Permits up to 5-cert chains (Root -> I1 -> I2 -> I3 -> Leaf) while bounding PKIX backtracking.
  private static final int MAX_PKIX_PATH_LENGTH = 3;

  private static final ImmutableSet<String> ALLOWED_EKU_OIDS =
      ImmutableSet.of(
          KeyPurposeId.id_kp_serverAuth.getId(), KeyPurposeId.anyExtendedKeyUsage.getId());

  // SHA-1 signature OIDs: sha1WithRSAEncryption, ecdsa-with-SHA1, dsa-with-sha1, sha1WithRSA (OIW).
  private static final ImmutableSet<String> SHA1_SIGNATURE_OIDS =
      ImmutableSet.of(
          "1.2.840.113549.1.1.5", "1.2.840.10045.4.1", "1.2.840.10040.4.3", "1.3.14.3.2.29");

  private static final CharMatcher HEADER_SAFE_HOSTNAME_CHARS =
      CharMatcher.inRange('!', '~').and(CharMatcher.isNot(','));

  private static final CharMatcher LOG_SAFE_PRINTABLE_ASCII = CharMatcher.inRange(' ', '~');

  // Allow 2x MAX_HOSTNAMES_HEADER_BYTES when parsing in case an HTTP intermediary inserts spaces
  // after commas, while still bounding direct callers against oversized headers.
  private static final int MAX_PARSED_HOSTNAMES_HEADER_LENGTH = MAX_HOSTNAMES_HEADER_BYTES * 2;

  private static final Splitter HOSTNAMES_HEADER_SPLITTER =
      Splitter.on(',').trimResults(CharMatcher.is(' ')).omitEmptyStrings();

  private static final BaseEncoding BASE64_NO_PADDING = base64().omitPadding();

  // A SHA-256 digest is 32 bytes (256 bits), which encodes to exactly 43 unpadded base64 chars.
  private static final int SHA256_BYTES = 32;
  private static final int SHA256_BASE64_LENGTH = 43;

  private static final int MAX_LOGGED_HOSTNAMES = 10;

  // RFC 1035 §2.3.4 maximum length of an ASCII DNS hostname without a trailing dot.
  private static final int MAX_DNS_HOSTNAME_LENGTH = 253;

  private static final String UNKNOWN_AUTH_TYPE = "UNKNOWN";

  private static final Supplier<X509TrustManager> DEFAULT_TRUST_MANAGER =
      Suppliers.memoize(X509Utils::loadDefaultTrustManager);

  /** Result of validating a client TLS certificate chain against trusted root CAs. */
  public record CertificateChainValidationResult(Optional<String> failureReason) {

    private static final CertificateChainValidationResult VALID =
        new CertificateChainValidationResult(Optional.empty());

    public CertificateChainValidationResult {
      checkNotNull(failureReason, "failureReason");
      failureReason.ifPresent(
          reason -> checkArgument(!reason.isBlank(), "failureReason must not be blank"));
    }

    public boolean valid() {
      return failureReason.isEmpty();
    }

    public static CertificateChainValidationResult ok() {
      return VALID;
    }

    public static CertificateChainValidationResult failed(String failureReason) {
      return new CertificateChainValidationResult(Optional.of(failureReason));
    }
  }

  /**
   * Parse the encoded certificate and return a base64 encoded string (without padding) of the
   * SHA-256 digest of the certificate.
   *
   * <p>Note that this must match the method used by the GFE to generate the client certificate hash
   * so that the two will match when we check against the allow list.
   */
  public static String getCertificateHash(X509Certificate cert) {
    try {
      MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
      messageDigest.update(cert.getEncoded());
      return BASE64_NO_PADDING.encode(messageDigest.digest());
    } catch (CertificateException | NoSuchAlgorithmException e) {
      throw new IllegalArgumentException(e);
    }
  }

  /**
   * Returns whether {@code hash} is a canonical unpadded base64-encoded SHA-256 digest matching the
   * output format of {@link #getCertificateHash(X509Certificate)}.
   */
  public static boolean isValidCertificateHash(@Nullable String hash) {
    if (hash == null
        || hash.length() != SHA256_BASE64_LENGTH
        || !BASE64_NO_PADDING.canDecode(hash)) {
      return false;
    }
    byte[] decoded = BASE64_NO_PADDING.decode(hash);
    return decoded.length == SHA256_BYTES && BASE64_NO_PADDING.encode(decoded).equals(hash);
  }

  /**
   * Loads an ASCII-armored public X.509 certificate.
   *
   * @throws CertificateParsingException on parsing errors.
   */
  public static X509Certificate loadCertificate(InputStream input)
      throws CertificateParsingException {
    try {
      return CertificateFactory.getInstance("X.509")
          .generateCertificates(input)
          .stream()
          .filter(X509Certificate.class::isInstance)
          .map(X509Certificate.class::cast)
          .collect(onlyElement());
    } catch (CertificateException e) {  // CertificateParsingException by specification.
      throwIfInstanceOf(e, CertificateParsingException.class);
      throw new CertificateParsingException(e);
    } catch (NoSuchElementException e) {
      throw new CertificateParsingException("No X509Certificate found.");
    } catch (IllegalArgumentException e) {
      throw new CertificateParsingException("Multiple X509Certificate found.");
    }
  }

  /**
   * Loads an ASCII-armored public X.509 certificate.
   *
   * @throws CertificateParsingException on parsing errors
   */
  public static X509Certificate loadCertificate(String asciiCrt)
      throws CertificateParsingException {
    return loadCertificate(new ByteArrayInputStream(asciiCrt.getBytes(US_ASCII)));
  }

  /**
   * Loads an ASCII-armored public X.509 certificate.
   *
   * @throws CertificateParsingException on parsing errors
   * @throws IOException on file system errors
   */
  public static X509Certificate loadCertificate(Path certPath)
      throws CertificateParsingException, IOException {
    return loadCertificate(Files.newInputStream(certPath));
  }

  /**
   * Loads one or more ASCII-armored X.509 certificates (for example, a leaf certificate followed by
   * intermediate CA certificates) in file order.
   *
   * @throws CertificateParsingException if parsing fails or no X.509 certificates are found
   */
  public static ImmutableList<X509Certificate> loadCertificateChain(InputStream input)
      throws CertificateParsingException {
    try {
      ImmutableList<X509Certificate> certs =
          CertificateFactory.getInstance("X.509").generateCertificates(input).stream()
              .filter(X509Certificate.class::isInstance)
              .map(X509Certificate.class::cast)
              .collect(toImmutableList());
      if (certs.isEmpty()) {
        throw new CertificateParsingException("No X509Certificate found.");
      }
      return certs;
    } catch (CertificateException e) { // CertificateParsingException by specification.
      throwIfInstanceOf(e, CertificateParsingException.class);
      throw new CertificateParsingException(e);
    }
  }

  /**
   * Loads one or more ASCII-armored X.509 certificates from {@code certPath} in file order.
   *
   * @throws CertificateParsingException if parsing fails or no X.509 certificates are found
   * @throws IOException on file system errors
   */
  public static ImmutableList<X509Certificate> loadCertificateChain(Path certPath)
      throws CertificateParsingException, IOException {
    try (InputStream input = Files.newInputStream(certPath)) {
      return loadCertificateChain(input);
    }
  }

  /**
   * Loads an ASCII-armored X.509 certificate revocation list (CRL).
   *
   * @throws CRLException on parsing errors.
   */
  public static X509CRL loadCrl(String asciiCrl) throws GeneralSecurityException {
    ByteArrayInputStream input = new ByteArrayInputStream(asciiCrl.getBytes(US_ASCII));
    try {
      return CertificateFactory.getInstance("X.509")
          .generateCRLs(input)
          .stream()
          .filter(X509CRL.class::isInstance)
          .map(X509CRL.class::cast)
          .collect(onlyElement());
    } catch (NoSuchElementException e) {
      throw new CRLException("No X509CRL found.");
    } catch (IllegalArgumentException e) {
      throw new CRLException("Multiple X509CRL found.");
    }
  }

  /**
   * Check that {@code cert} is signed by the {@code ca} and not revoked.
   *
   * <p>Support for certificate chains has not been implemented.
   *
   * @throws GeneralSecurityException for unsupported protocols, certs not signed by the TMCH,
   *     parsing errors, encoding errors, if the CRL is expired, or if the CRL is older than the one
   *     currently in memory.
   */
  public static void verifyCertificate(
      X509Certificate rootCert, X509CRL crl, @Tainted X509Certificate cert, Instant now)
      throws GeneralSecurityException {
    cert.checkValidity(Date.from(checkNotNull(now, "now")));
    cert.verify(rootCert.getPublicKey());
    if (crl.isRevoked(cert)) {
      X509CRLEntry entry = crl.getRevokedCertificate(cert);
      throw new CertificateRevokedException(
          checkNotNull(entry.getRevocationDate(), "revocationDate"),
          Optional.ofNullable(entry.getRevocationReason()).orElse(CRLReason.UNSPECIFIED),
          firstNonNull(entry.getCertificateIssuer(), crl.getIssuerX500Principal()),
          ImmutableMap.of());
    }
  }

  /**
   * Checks if an X.509 CRL you downloaded can safely replace your current CRL.
   *
   * <p>This routine makes sure {@code newCrl} is signed by {@code rootCert} and that its timestamps
   * are correct with respect to {@code now}.
   *
   * @throws GeneralSecurityException for unsupported protocols, certs not signed by the TMCH,
   *     incorrect keys, and for invalid, old, not-yet-valid or revoked certificates.
   */
  public static void verifyCrl(
      X509Certificate rootCert, @Nullable X509CRL oldCrl, @Tainted X509CRL newCrl, Instant now)
      throws GeneralSecurityException {
    if (oldCrl != null
        && newCrl.getThisUpdate().toInstant().isBefore(oldCrl.getThisUpdate().toInstant())) {
      throw new CRLException(
          String.format(
              "New CRL is more out of date than our current CRL. %s < %s\n%s",
              newCrl.getThisUpdate(), oldCrl.getThisUpdate(), newCrl));
    }
    if (newCrl.getNextUpdate().toInstant().isBefore(now)) {
      throw new CRLException("CRL has expired.\n" + newCrl);
    }
    newCrl.verify(rootCert.getPublicKey());
  }

  /** Constructs an X.509 certificate from a PEM string and encodes it. */
  public static String encodeX509CertificateFromPemString(String certificateString)
      throws CertificateException {
    return encodeX509Certificate(loadCertificate(certificateString));
  }

  /**
   * Encodes an X.509 certificate in the same form that the proxy encodes a certificate before
   * passing it via an HTTP header.
   */
  public static String encodeX509Certificate(X509Certificate certificate)
      throws CertificateEncodingException {
    return Base64.getEncoder().encodeToString(certificate.getEncoded());
  }

  /**
   * Returns a PKIX {@link X509TrustManager} initialized with the JVM's default truststore (loaded
   * once and memoized).
   */
  public static X509TrustManager getDefaultTrustManager() {
    return DEFAULT_TRUST_MANAGER.get();
  }

  private static X509TrustManager loadDefaultTrustManager() {
    try {
      TrustManagerFactory defaultFactory = TrustManagerFactory.getInstance("PKIX");
      defaultFactory.init((KeyStore) null);
      X509TrustManager defaultTrustManager = findX509TrustManager(defaultFactory);
      return createPkixTrustManager(Arrays.asList(defaultTrustManager.getAcceptedIssuers()));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Failed to initialize default PKIX X509TrustManager", e);
    }
  }

  /**
   * Creates a PKIX {@link X509TrustManager} for the given trusted root certificates with online
   * revocation explicitly disabled, bounded path length, and intermediate EKU + SHA-1 enforcement.
   */
  @VisibleForTesting
  public static X509TrustManager createPkixTrustManager(Collection<X509Certificate> trustedRoots) {
    checkNotNull(trustedRoots, "trustedRoots");
    try {
      ImmutableSet<TrustAnchor> trustAnchors =
          trustedRoots.stream().map(cert -> new TrustAnchor(cert, null)).collect(toImmutableSet());
      PKIXBuilderParameters pkixParams = new PKIXBuilderParameters(trustAnchors, null);
      // Explicitly disable online CRL/OCSP revocation checks regardless of JVM-wide
      // com.sun.net.ssl.checkRevocation so we never perform blocking network I/O on the Netty
      // EventLoop thread.
      pkixParams.setRevocationEnabled(false);
      pkixParams.setMaxPathLength(MAX_PKIX_PATH_LENGTH);
      pkixParams.addCertPathChecker(new TlsChainPolicyCertPathChecker());
      TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
      factory.init(new CertPathTrustManagerParameters(pkixParams));
      return findX509TrustManager(factory);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Failed to initialize PKIX X509TrustManager", e);
    }
  }

  /**
   * Enforces TLS {@code serverAuth} EKU and rejects SHA-1 signatures on every non-anchor
   * certificate (leaf and intermediates) in a PKIX path.
   */
  private static final class TlsChainPolicyCertPathChecker extends PKIXCertPathChecker {

    @Override
    public void init(boolean forward) {}

    @Override
    public boolean isForwardCheckingSupported() {
      return true;
    }

    @Override
    @Nullable
    public Set<String> getSupportedExtensions() {
      return null;
    }

    @Override
    public void check(Certificate cert, Collection<String> unresolvedCritExts)
        throws CertPathValidatorException {
      if (!(cert instanceof X509Certificate x509Cert)) {
        throw new CertPathValidatorException("Certificate is not an X509Certificate");
      }
      if (SHA1_SIGNATURE_OIDS.contains(firstNonNull(x509Cert.getSigAlgOID(), ""))) {
        throw new CertPathValidatorException(
            "Disallowed SHA-1 signature algorithm: " + x509Cert.getSigAlgOID());
      }
      try {
        List<String> eku = x509Cert.getExtendedKeyUsage();
        if (eku != null && Collections.disjoint(eku, ALLOWED_EKU_OIDS)) {
          throw new CertPathValidatorException(
              "Extended key usage does not permit TLS server authentication: " + eku);
        }
      } catch (CertificateParsingException e) {
        throw new CertPathValidatorException("Failed to parse ExtendedKeyUsage extension", e);
      }
    }
  }

  private static X509TrustManager findX509TrustManager(TrustManagerFactory trustManagerFactory) {
    return Arrays.stream(trustManagerFactory.getTrustManagers())
        .filter(X509TrustManager.class::isInstance)
        .map(X509TrustManager.class::cast)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("No X509TrustManager found"));
  }

  /**
   * Validates the client TLS certificate chain against the given {@link X509TrustManager}.
   *
   * <p>Validates all chains via {@link X509TrustManager#checkServerTrusted} (with authType {@code
   * "UNKNOWN"}) so publicly trusted TLS certificates (including {@code serverAuth}-only leaves such
   * as Let's Encrypt post-2026-07-08, dual-EKU, {@code anyExtendedKeyUsage}, and no-EKU leaves) are
   * accepted under CA/B Forum TLS Baseline Requirements while enforcing OpenJDK's {@code TLSServer}
   * CA-distrust policies, intermediate/leaf EKU and SHA-1 policies, chain length and byte limits,
   * and rejecting {@code clientAuth}-only and non-TLS EKUs. Validation and parsing errors from peer
   * certificates are returned as failed results rather than thrown.
   */
  public static CertificateChainValidationResult validateCertificateChain(
      @Nullable Certificate[] peerCertificates, X509TrustManager trustManager) {
    checkNotNull(trustManager, "trustManager");
    if (peerCertificates == null || peerCertificates.length == 0) {
      return CertificateChainValidationResult.failed("No peer certificates presented");
    }
    if (peerCertificates.length > MAX_CERTIFICATE_CHAIN_LENGTH) {
      return CertificateChainValidationResult.failed(
          String.format(
              "Certificate chain length %d exceeds maximum of %d",
              peerCertificates.length, MAX_CERTIFICATE_CHAIN_LENGTH));
    }
    if (!(peerCertificates[0] instanceof X509Certificate)) {
      return CertificateChainValidationResult.failed("Leaf certificate is not an X509Certificate");
    }
    try {
      X509Certificate[] x509Chain = materializeChain(peerCertificates);
      X509Certificate leafCert = x509Chain[0];
      if (leafCert.getBasicConstraints() != -1) {
        return CertificateChainValidationResult.failed("Leaf certificate must not be a CA");
      }
      // Explicitly check leaf dates (PKIX builds a 0-length path if the leaf is a trust anchor).
      leafCert.checkValidity();
      trustManager.checkServerTrusted(x509Chain, UNKNOWN_AUTH_TYPE);
      return CertificateChainValidationResult.ok();
    } catch (CertificateException | RuntimeException e) {
      logger.atFine().withCause(e).log("Certificate chain validation did not succeed.");
      String reason = e.toString();
      return CertificateChainValidationResult.failed(
          reason != null && !reason.isBlank() ? reason : e.getClass().getName());
    }
  }

  // Enforces MAX_CERTIFICATE_CHAIN_BYTES and parses each DER certificate once via JDK's
  // CertificateFactory so Netty's LazyX509Certificate isn't re-parsed during PKIX backtracking.
  private static X509Certificate[] materializeChain(Certificate[] peerCertificates)
      throws CertificateException {
    CertificateFactory certFactory = CertificateFactory.getInstance("X.509");
    ImmutableList.Builder<X509Certificate> chain =
        ImmutableList.builderWithExpectedSize(peerCertificates.length);
    long totalBytes = 0;
    for (Certificate cert : peerCertificates) {
      if (!(cert instanceof X509Certificate x509Cert)) {
        continue;
      }
      byte[] encoded = x509Cert.getEncoded();
      if (encoded == null) {
        chain.add(x509Cert);
        continue;
      }
      totalBytes += encoded.length;
      if (totalBytes > MAX_CERTIFICATE_CHAIN_BYTES) {
        throw new CertificateException(
            String.format(
                "Certificate chain size exceeds maximum of %d bytes", MAX_CERTIFICATE_CHAIN_BYTES));
      }
      chain.add(
          (X509Certificate) certFactory.generateCertificate(new ByteArrayInputStream(encoded)));
    }
    return chain.build().toArray(new X509Certificate[0]);
  }

  /**
   * Extracts canonicalized, deduplicated DNS hostnames (excluding wildcard names) from the
   * certificate's Subject Alternative Name {@code dNSName} entries.
   *
   * <p>Per RFC 9525 section 6.2 and CA/Browser Forum TLS Baseline Requirements, Subject Common Name
   * (CN) fallback is not supported (CN fallback also bypasses OpenJDK PKIX {@code NameConstraints}
   * checks on multi-CN, trailing-dot, and Unicode CN values).
   */
  public static ImmutableList<String> extractHostnames(X509Certificate certificate) {
    checkNotNull(certificate, "certificate");
    Collection<List<?>> sanEntries;
    try {
      sanEntries = certificate.getSubjectAlternativeNames();
    } catch (CertificateParsingException | RuntimeException e) {
      logger.atWarning().withCause(e).log(
          "Failed to parse Subject Alternative Names from certificate.");
      return ImmutableList.of();
    }
    if (sanEntries == null) {
      return ImmutableList.of();
    }
    return sanEntries.stream()
        .filter(
            entry ->
                entry != null
                    && entry.size() >= 2
                    && Integer.valueOf(GeneralName.dNSName).equals(entry.get(0))
                    && entry.get(1) instanceof String)
        .map(entry -> (String) entry.get(1))
        .map(X509Utils::normalizeCertificateHostname)
        .flatMap(Optional::stream)
        .distinct()
        .collect(toImmutableList());
  }

  /**
   * Formats extracted hostnames as a comma-separated HTTP header value bounded to {@link
   * #MAX_HOSTNAMES_HEADER_BYTES} bytes, truncating only on whole-hostname boundaries. Callers must
   * pass pre-validated, canonicalized (ASCII) hostnames from {@link
   * #extractHostnames(X509Certificate)}. Returns {@link Optional#empty()} if {@code hostnames} is
   * null, empty, or no hostname fits within the limit.
   */
  public static Optional<String> formatHostnamesHeader(
      @Nullable ImmutableList<String> hostnames, @Nullable String certificateHash) {
    if (hostnames == null || hostnames.isEmpty()) {
      return Optional.empty();
    }
    StringBuilder header = new StringBuilder();
    int includedCount = 0;
    boolean truncated = false;
    for (String hostname : hostnames) {
      if (hostname.isEmpty() || !HEADER_SAFE_HOSTNAME_CHARS.matchesAllOf(hostname)) {
        continue;
      }
      int separatorLength = header.isEmpty() ? 0 : 1;
      if (header.length() + separatorLength + hostname.length() > MAX_HOSTNAMES_HEADER_BYTES) {
        truncated = true;
        break;
      }
      if (separatorLength > 0) {
        header.append(',');
      }
      header.append(hostname);
      includedCount++;
    }
    if (truncated) {
      String hash = firstNonNull(certificateHash, "unknown");
      if (header.isEmpty()) {
        logger.atWarning().log(
            "Client certificate (hash=%s) omitted %s header: 0 of %d hostname(s) fit within %d"
                + " bytes.",
            hash,
            ProxyHttpHeaders.CERTIFICATE_HOSTNAMES,
            hostnames.size(),
            MAX_HOSTNAMES_HEADER_BYTES);
        return Optional.empty();
      }
      logger.atWarning().log(
          "Client certificate (hash=%s) truncated %s header: kept %d of %d hostnames (%d bytes,"
              + " limit %d bytes).",
          hash,
          ProxyHttpHeaders.CERTIFICATE_HOSTNAMES,
          includedCount,
          hostnames.size(),
          header.length(),
          MAX_HOSTNAMES_HEADER_BYTES);
    }
    return header.isEmpty() ? Optional.empty() : Optional.of(header.toString());
  }

  /**
   * Parses the comma-separated {@link ProxyHttpHeaders#CERTIFICATE_HOSTNAMES} header value into a
   * deduplicated set of lowercased ASCII entries (preserving header order).
   *
   * <p>Leading and trailing ASCII spaces around each comma-separated token are trimmed. Headers
   * exceeding {@code 2 * MAX_HOSTNAMES_HEADER_BYTES} characters are rejected as empty. Entries that
   * are empty, exceed 253 characters (RFC 1035 DNS maximum), or contain control characters, tabs,
   * spaces, or non-ASCII characters (including non-ASCII whitespace) are ignored. Trailing dots and
   * wildcards are preserved as-is so downstream exact matching never silently strips or expands
   * them.
   *
   * <p>Returned tokens are only header-safe printable ASCII rather than DNS-validated hostnames;
   * authorization callers should still match via {@link #normalizeCertificateHostname(String)}.
   */
  public static ImmutableSet<String> parseHostnamesHeader(@Nullable String headerValue) {
    if (headerValue == null) {
      return ImmutableSet.of();
    }
    if (headerValue.length() > MAX_PARSED_HOSTNAMES_HEADER_LENGTH) {
      logger.atWarning().log(
          "Ignoring oversized %s header (%d chars, limit %d).",
          ProxyHttpHeaders.CERTIFICATE_HOSTNAMES,
          headerValue.length(),
          MAX_PARSED_HOSTNAMES_HEADER_LENGTH);
      return ImmutableSet.of();
    }
    ImmutableSet.Builder<String> hostnames = new ImmutableSet.Builder<>();
    for (String entry : HOSTNAMES_HEADER_SPLITTER.split(headerValue)) {
      if (entry.length() <= MAX_DNS_HOSTNAME_LENGTH
          && HEADER_SAFE_HOSTNAME_CHARS.matchesAllOf(entry)) {
        hostnames.add(Ascii.toLowerCase(entry));
      }
    }
    return hostnames.build();
  }

  /** Formats a bounded, log-safe preview of certificate hostnames for log messages. */
  public static String formatHostnamesForLog(ImmutableCollection<String> hostnames) {
    checkNotNull(hostnames, "hostnames");
    String preview =
        hostnames.stream()
            .limit(MAX_LOGGED_HOSTNAMES)
            .map(
                hostname ->
                    sanitizeForLog(hostname, MAX_DNS_HOSTNAME_LENGTH, HEADER_SAFE_HOSTNAME_CHARS))
            .collect(joining(", "));
    return hostnames.size() <= MAX_LOGGED_HOSTNAMES
        ? "[" + preview + "]"
        : String.format("[%s, ... (%d total)]", preview, hostnames.size());
  }

  /**
   * Truncates {@code value} to at most {@code maxLength} characters (appending {@code "..."} when
   * truncated) and replaces control or non-printable-ASCII characters with {@code '_'} for safe
   * logging.
   *
   * @throws IllegalArgumentException if {@code maxLength} is less than 3 (even when {@code value}
   *     is shorter than {@code maxLength})
   */
  public static String sanitizeForLog(String value, int maxLength) {
    return sanitizeForLog(value, maxLength, LOG_SAFE_PRINTABLE_ASCII);
  }

  private static String sanitizeForLog(String value, int maxLength, CharMatcher allowedChars) {
    checkNotNull(value, "value");
    checkArgument(maxLength >= 3, "maxLength must be at least 3");
    boolean truncated = value.length() > maxLength;
    String prefix;
    if (truncated) {
      int cut = maxLength - 3;
      // Avoid splitting a UTF-16 surrogate pair at the truncation boundary.
      if (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) {
        cut--;
      }
      prefix = value.substring(0, cut);
    } else {
      prefix = value;
    }
    // Keep explicit CR/LF replacement alongside CharMatcher for static log-injection analyzers.
    String sanitized =
        allowedChars.negate().replaceFrom(prefix.replace('\r', '_').replace('\n', '_'), '_');
    return truncated ? sanitized + "..." : sanitized;
  }

  /**
   * Normalizes and validates a DNS hostname for certificate matching (strict ASCII LDH, at least
   * two labels, no wildcards, no trailing dot).
   *
   * <p>Enforces ASCII-only, no trailing dot, and exact post-canonicalization parity with OpenJDK's
   * case-insensitive ASCII {@code NameConstraints} matching (OpenJDK's {@code DNSName} preserves
   * trailing dots and decodes raw non-ASCII {@code IA5String} bytes >= 0x80 as U+FFFD, so stripping
   * trailing dots or UTS46-rewriting non-ASCII values would bypass {@code excludedSubtrees}).
   */
  public static Optional<String> normalizeCertificateHostname(@Nullable String raw) {
    if (raw == null
        || raw.isEmpty()
        || raw.length() > MAX_DNS_HOSTNAME_LENGTH
        || raw.endsWith(".")
        || !CharMatcher.ascii().matchesAllOf(raw)) {
      return Optional.empty();
    }
    try {
      String canonical = canonicalizeAndValidateHostname(raw);
      return canonical.equals(Ascii.toLowerCase(raw)) ? Optional.of(canonical) : Optional.empty();
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  private X509Utils() {}
}
