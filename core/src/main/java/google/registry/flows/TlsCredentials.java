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

package google.registry.flows;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Strings.emptyToNull;
import static google.registry.flows.certs.ClientCertificateHostnameAuthUtils.findFirstMatchingHostname;
import static google.registry.flows.certs.ClientCertificateHostnameAuthUtils.isHostnameAuthEnabled;
import static google.registry.request.RequestParameters.extractOptionalHeader;
import static google.registry.util.X509Utils.formatHostnamesForLog;
import static google.registry.util.X509Utils.isValidCertificateHash;
import static google.registry.util.X509Utils.parseHostnamesHeader;
import static google.registry.util.X509Utils.sanitizeForLog;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.FluentLogger;
import com.google.common.net.HostAndPort;
import com.google.common.net.InetAddresses;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import dagger.Module;
import dagger.Provides;
import google.registry.config.RegistryConfig.Config;
import google.registry.flows.EppException.AuthenticationErrorException;
import google.registry.flows.certs.CertificateChecker;
import google.registry.flows.certs.CertificateChecker.InsecureCertificateException;
import google.registry.model.registrar.Registrar;
import google.registry.monitoring.whitebox.EppMetric.CertificateAuthMechanism;
import google.registry.request.Header;
import google.registry.request.HttpException.BadRequestException;
import google.registry.request.RequestScope;
import google.registry.util.CidrAddressBlock;
import google.registry.util.Clock;
import google.registry.util.PasswordUtils.HashAlgorithm;
import google.registry.util.ProxyHttpHeaders;
import google.registry.util.RegistryEnvironment;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.Optional;

/**
 * Container and validation for TLS certificate and IP-allow-listing.
 *
 * <p>Credentials are based on the following headers:
 *
 * <dl>
 *   <dt>X-SSL-Certificate
 *   <dd>This field should contain an unpadded base64-encoded SHA-256 digest of the client's TLS
 *       certificate. It is always required for certificate revocation checks as well as
 *       pinned-fingerprint authentication and fallback; duplicate headers fail closed.
 *   <dt>X-SSL-Certificate-Chain-Validated
 *   <dd>{@code "true"} if the proxy or EPP server validated the client certificate chain against
 *       publicly trusted root CAs; any other value, absence, or duplicate header is treated as
 *       {@code false}.
 *   <dt>X-SSL-Certificate-Hostnames
 *   <dd>Comma-separated DNS hostnames extracted from the client certificate's SAN {@code dNSName}
 *       entries when chain validation succeeded; absence or duplicate headers are treated as empty.
 *   <dt>X-Forwarded-For
 *   <dd>This field should contain the host and port of the connecting client. It is validated
 *       during an EPP login command against an IP allow list that is transmitted out of band.
 * </dl>
 */
public class TlsCredentials implements TransportCredentials {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  // Long enough to log a 43-char base64 or 64-char hex digest with context while bounding
  // malformed X-SSL-Certificate headers.
  private static final int MAX_LOGGED_HASH_LENGTH = 128;

  private enum HostnameFailureReason {
    UNTRUSTED_CHAIN("untrusted certificate chain"),
    HOSTNAME_MISMATCH("no matching allowed hostname");

    final String logReason;

    HostnameFailureReason(String logReason) {
      this.logReason = logReason;
    }
  }

  private final boolean requireSslCertificates;
  private final Optional<String> clientCertificateHash;
  private final boolean clientCertificateChainValidated;
  private final ImmutableSet<String> clientCertificateHostnames;
  private final Optional<InetAddress> clientInetAddr;
  private final CertificateChecker certificateChecker;
  private final Clock clock;

  @Inject
  public TlsCredentials(
      @Config("requireSslCertificates") boolean requireSslCertificates,
      @Header(ProxyHttpHeaders.CERTIFICATE_HASH) Optional<String> clientCertificateHash,
      @Header(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED) boolean clientCertificateChainValidated,
      @Header(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)
          ImmutableSet<String> clientCertificateHostnames,
      Optional<InetAddress> clientInetAddr,
      CertificateChecker certificateChecker,
      Clock clock) {
    this.requireSslCertificates = requireSslCertificates;
    this.clientCertificateHash = clientCertificateHash;
    this.clientCertificateChainValidated = clientCertificateChainValidated;
    this.clientCertificateHostnames =
        checkNotNull(clientCertificateHostnames, "clientCertificateHostnames");
    this.clientInetAddr = clientInetAddr;
    this.certificateChecker = certificateChecker;
    this.clock = checkNotNull(clock, "clock");
  }

  static InetAddress parseInetAddress(String asciiAddr) {
    try {
      return InetAddresses.forString(HostAndPort.fromString(asciiAddr).getHost());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private record FallbackInfo(HostnameFailureReason reason, String presentedHash) {}

  record CertificateValidationResult(
      Optional<CertificateAuthMechanism> authMechanism, Optional<FallbackInfo> fallbackInfo) {}

  /**
   * Result of validating TLS credentials, including the matched password hash algorithm and the
   * client certificate authentication mechanism (empty if certificate checks were bypassed).
   */
  public record ValidationResult(
      HashAlgorithm hashAlgorithm, Optional<CertificateAuthMechanism> certAuthMechanism) {}

  @Override
  @CanIgnoreReturnValue
  public final HashAlgorithm validate(Registrar registrar, String password)
      throws AuthenticationErrorException {
    return validateWithResult(registrar, password).hashAlgorithm();
  }

  /**
   * Validates the registrar's IP, client certificate, and password, returning both the matched
   * password {@link HashAlgorithm} and the certificate authentication mechanism used (or empty if
   * certificate checks were bypassed).
   */
  public ValidationResult validateWithResult(Registrar registrar, String password)
      throws AuthenticationErrorException {
    validateIp(registrar);
    CertificateValidationResult certResult = validateCertificate(registrar);
    HashAlgorithm hashAlgorithm = validatePassword(registrar, password);
    // Log Stage 2 fallback only after password verification succeeds so wrong-password attempts
    // with a valid pinned certificate cannot spam migration fallback warnings.
    certResult
        .fallbackInfo()
        .ifPresent(
            fallback ->
                logger.atWarning().log(
                    "Client certificate for registrar %s fell back to pinned fingerprint (%s;"
                        + " hash=%s, hostnames=%s).",
                    registrar.getRegistrarId(),
                    fallback.reason().logReason,
                    fallback.presentedHash(),
                    formatHostnamesForLog(clientCertificateHostnames)));
    return new ValidationResult(hashAlgorithm, certResult.authMechanism());
  }

  /**
   * Verifies {@link #clientInetAddr} is in CIDR allow list associated with {@code registrar}.
   *
   * @throws BadRegistrarIpAddressException If IP address is not in the allow list provided
   */
  private void validateIp(Registrar registrar) throws AuthenticationErrorException {
    ImmutableList<CidrAddressBlock> ipAddressAllowList = registrar.getIpAddressAllowList();
    if (ipAddressAllowList.isEmpty()) {
      logger.atInfo().log(
          "Skipping IP allow list check because %s doesn't have an IP allow list.",
          registrar.getRegistrarId());
      return;
    }
    // In the rare unexpected case that the client inet address wasn't passed along at all, then
    // by default deny access.
    if (clientInetAddr.isEmpty()) {
      logger.atWarning().log(
          "Authentication error: Missing IP address for registrar %s.", registrar.getRegistrarId());
      throw new BadRegistrarIpAddressException(clientInetAddr);
    }
    for (CidrAddressBlock cidrAddressBlock : ipAddressAllowList) {
      if (cidrAddressBlock.contains(clientInetAddr.get())) {
        // IP address is in allow list; return early.
        return;
      }
    }
    logger.atWarning().log(
        "Authentication error: IP address %s is not allow-listed for registrar %s; allow list is:"
            + " %s",
        clientInetAddr,
        registrar.getRegistrarId(),
        RegistryEnvironment.get() == RegistryEnvironment.PRODUCTION
            ? "redacted in production"
            : ipAddressAllowList);
    throw new BadRegistrarIpAddressException(clientInetAddr);
  }

  @VisibleForTesting
  CertificateValidationResult validateCertificate(Registrar registrar)
      throws AuthenticationErrorException {
    // 1. Always reject revoked client certificates regardless of auth mechanism or config.
    validatePresentedCertificateNotRevoked(registrar);

    boolean hostnameAuthEnabled = isHostnameAuthEnabled(registrar, clock.now());
    boolean hasPinnedCert = hasPinnedCertificate(registrar);
    boolean hasRevokedCerts = !registrar.getRevokedClientCertificateHashes().isEmpty();
    if (!hostnameAuthEnabled && !hasPinnedCert) {
      if (requireSslCertificates) {
        throw new RegistrarCertificateNotConfiguredException();
      }
      if (!hasRevokedCerts) {
        // If the environment is configured to allow missing SSL certificates and none is
        // configured, then bypass the certificate checks.
        return new CertificateValidationResult(Optional.empty(), Optional.empty());
      }
      // Revocation entries exist, so require a canonical certificate hash before bypassing to
      // ensure an omitted, blank, or non-canonical header cannot slip past the revocation check.
      String presentedHash = requirePresentCertificateHash(registrar);
      requireCanonicalCertificateHash(registrar, presentedHash);
      return new CertificateValidationResult(Optional.empty(), Optional.empty());
    }

    // Check that the request included a non-blank certificate hash before attempting either
    // mechanism so an omitted or blank hash header can never bypass the revocation check above.
    String presentedHash = requirePresentCertificateHash(registrar);

    // 2. Try hostname-based certificate authentication when enabled for this registrar.
    Optional<HostnameFailureReason> hostnameFailure = Optional.empty();
    if (hostnameAuthEnabled) {
      requireCanonicalCertificateHash(registrar, presentedHash);
      if (!clientCertificateChainValidated) {
        hostnameFailure = Optional.of(HostnameFailureReason.UNTRUSTED_CHAIN);
      } else if (findFirstMatchingHostname(
              clientCertificateHostnames, registrar.getAllowedEppClientCertificateHostnames())
          .isEmpty()) {
        hostnameFailure = Optional.of(HostnameFailureReason.HOSTNAME_MISMATCH);
      } else {
        return new CertificateValidationResult(
            Optional.of(CertificateAuthMechanism.HOSTNAME), Optional.empty());
      }
    }

    // 3. Try pinned certificate fingerprint authentication (primary when hostname auth is disabled,
    // or Stage 1/2 fallback when hostname auth failed).
    if (hasPinnedCert && matchesPinnedCertificateHash(registrar, presentedHash)) {
      validateMatchedPinnedCertificate(registrar);
      return new CertificateValidationResult(
          Optional.of(CertificateAuthMechanism.FINGERPRINT),
          hostnameFailure.map(reason -> new FallbackInfo(reason, presentedHash)));
    }

    // 4. Both applicable checks failed; log once and throw the most specific error.
    if (hostnameFailure.isPresent()) {
      HostnameFailureReason reason = hostnameFailure.get();
      if (hasPinnedCert) {
        logger.atWarning().log(
            "Client certificate hostname authentication failed for %s (%s; hash=%s, hostnames=%s,"
                + " wanted either %s or %s).",
            registrar.getRegistrarId(),
            reason.logReason,
            presentedHash,
            formatHostnamesForLog(clientCertificateHostnames),
            registrar.getClientCertificateHash(),
            registrar.getFailoverClientCertificateHash());
      } else {
        logger.atWarning().log(
            "Client certificate hostname authentication failed for %s (%s; hash=%s, hostnames=%s).",
            registrar.getRegistrarId(),
            reason.logReason,
            presentedHash,
            formatHostnamesForLog(clientCertificateHostnames));
      }
      throw switch (reason) {
        case UNTRUSTED_CHAIN -> new UntrustedRegistrarCertificateException();
        case HOSTNAME_MISMATCH -> new RegistrarCertificateHostnameMismatchException();
      };
    }

    logger.atWarning().log(
        "Non-matching certificate hash (%s) for %s, wanted either %s or %s.",
        sanitizeForLog(presentedHash, MAX_LOGGED_HASH_LENGTH),
        registrar.getRegistrarId(),
        registrar.getClientCertificateHash(),
        registrar.getFailoverClientCertificateHash());
    throw new BadRegistrarCertificateException();
  }

  private String requirePresentCertificateHash(Registrar registrar)
      throws MissingRegistrarCertificateException {
    if (clientCertificateHash.isEmpty() || clientCertificateHash.get().isBlank()) {
      logger.atInfo().log(
          "Request from registrar %s did not include %s.",
          registrar.getRegistrarId(), ProxyHttpHeaders.CERTIFICATE_HASH);
      throw new MissingRegistrarCertificateException();
    }
    return clientCertificateHash.get();
  }

  private static void requireCanonicalCertificateHash(Registrar registrar, String presentedHash)
      throws BadRegistrarCertificateException {
    if (!isValidCertificateHash(presentedHash)) {
      logger.atWarning().log(
          "Invalid client certificate hash (%s) for %s.",
          sanitizeForLog(presentedHash, MAX_LOGGED_HASH_LENGTH), registrar.getRegistrarId());
      throw new BadRegistrarCertificateException();
    }
  }

  private void validatePresentedCertificateNotRevoked(Registrar registrar)
      throws RevokedRegistrarCertificateException {
    if (clientCertificateHash.isPresent()
        && isCertificateRevoked(
            clientCertificateHash.get(), registrar.getRevokedClientCertificateHashes())) {
      logger.atWarning().log(
          "Authentication error: Client certificate hash (%s) is revoked for registrar %s.",
          sanitizeForLog(clientCertificateHash.get(), MAX_LOGGED_HASH_LENGTH),
          registrar.getRegistrarId());
      throw new RevokedRegistrarCertificateException();
    }
  }

  private static boolean hasPinnedCertificate(Registrar registrar) {
    return registrar.getClientCertificateHash().isPresent()
        || registrar.getFailoverClientCertificateHash().isPresent();
  }

  private static boolean matchesPinnedCertificateHash(Registrar registrar, String presentedHash) {
    byte[] certBytes = presentedHash.getBytes(UTF_8);
    return MessageDigest.isEqual(
            certBytes,
            registrar.getClientCertificateHash().map(x -> x.getBytes(UTF_8)).orElse(null))
        || MessageDigest.isEqual(
            certBytes,
            registrar.getFailoverClientCertificateHash().map(x -> x.getBytes(UTF_8)).orElse(null));
  }

  private void validateMatchedPinnedCertificate(Registrar registrar)
      throws CertificateContainsSecurityViolationsException {
    if (requireSslCertificates) {
      String passedCert =
          clientCertificateHash.equals(registrar.getClientCertificateHash())
              ? registrar.getClientCertificate().get()
              : registrar.getFailoverClientCertificate().get();
      try {
        certificateChecker.validateCertificate(passedCert);
      } catch (InsecureCertificateException e) {
        logger.atWarning().log(
            "Registrar certificate used for %s does not meet certificate requirements: %s",
            registrar.getRegistrarId(), e.getMessage());
        throw new CertificateContainsSecurityViolationsException(e);
      }
    }
  }

  private static boolean isCertificateRevoked(
      String presentedHash, ImmutableSet<String> revokedHashes) {
    if (revokedHashes.isEmpty()) {
      return false;
    }
    byte[] presentedBytes = presentedHash.getBytes(UTF_8);
    boolean revoked = false;
    for (String revokedHash : revokedHashes) {
      revoked |= MessageDigest.isEqual(presentedBytes, revokedHash.getBytes(UTF_8));
    }
    return revoked;
  }

  private HashAlgorithm validatePassword(Registrar registrar, String password)
      throws BadRegistrarPasswordException {
    return registrar
        .getCurrentHashAlgorithm(password)
        .orElseThrow(BadRegistrarPasswordException::new);
  }

  @Override
  public String toString() {
    return toStringHelper(getClass())
        .add("clientCertificateHash", clientCertificateHash.orElse(null))
        .add("clientAddress", clientInetAddr.orElse(null))
        .toString();
  }

  /** Registrar certificate does not match stored certificate. */
  public static class BadRegistrarCertificateException extends AuthenticationErrorException {
    BadRegistrarCertificateException() {
      super("Registrar certificate does not match stored certificate");
    }
  }

  /** Registrar certificate has been revoked. */
  public static class RevokedRegistrarCertificateException extends AuthenticationErrorException {
    RevokedRegistrarCertificateException() {
      super("Registrar certificate has been revoked");
    }
  }

  /** Registrar certificate chain could not be validated against trusted root CAs. */
  public static class UntrustedRegistrarCertificateException extends AuthenticationErrorException {
    UntrustedRegistrarCertificateException() {
      super("Registrar certificate chain is not trusted");
    }
  }

  /** Registrar certificate does not match any allowed hostname. */
  public static class RegistrarCertificateHostnameMismatchException
      extends AuthenticationErrorException {
    RegistrarCertificateHostnameMismatchException() {
      super("Registrar certificate does not match any allowed hostname");
    }
  }

  /** Registrar certificate contains the following security violations: ... */
  public static class CertificateContainsSecurityViolationsException
      extends AuthenticationErrorException {
    InsecureCertificateException exception;

    CertificateContainsSecurityViolationsException(InsecureCertificateException exception) {
      super(
          String.format(
              "Registrar certificate contains the following security violations:\n%s",
              exception.getMessage()));
      this.exception = exception;
    }
  }

  /** Registrar certificate not present. */
  public static class MissingRegistrarCertificateException extends AuthenticationErrorException {
    MissingRegistrarCertificateException() {
      super("Registrar certificate not present");
    }
  }

  /** Registrar certificate is not configured. */
  public static class RegistrarCertificateNotConfiguredException
      extends AuthenticationErrorException {
    RegistrarCertificateNotConfiguredException() {
      super("Registrar certificate is not configured");
    }
  }

  /** Registrar IP address is not in stored allow list. */
  public static class BadRegistrarIpAddressException extends AuthenticationErrorException {
    BadRegistrarIpAddressException(Optional<InetAddress> clientInetAddr) {
      super(
          clientInetAddr.isPresent()
              ? String.format(
                  "Registrar IP address %s is not in stored allow list",
                  clientInetAddr.get().getHostAddress())
              : "Registrar IP address is missing");
    }
  }

  /** Dagger module for the EPP TLS endpoint. */
  @Module
  public static final class EppTlsModule {

    @Provides
    @Header(ProxyHttpHeaders.CERTIFICATE_HASH)
    static Optional<String> provideClientCertificateHash(HttpServletRequest req) {
      // Note: This header is actually required, we just want to handle its absence explicitly
      // by throwing an EPP exception rather than a generic Bad Request exception. Duplicate
      // headers fail closed so an intermediary cannot smuggle a second (potentially revoked) hash.
      return extractSingleHeader(
              req,
              ProxyHttpHeaders.CERTIFICATE_HASH,
              () -> {
                logger.atWarning().log(
                    "Duplicate %s headers received; rejecting request.",
                    ProxyHttpHeaders.CERTIFICATE_HASH);
                throw new BadRequestException(
                    String.format(
                        "Multiple %s headers present", ProxyHttpHeaders.CERTIFICATE_HASH));
              })
          .map(value -> emptyToNull(value));
    }

    @Provides
    @RequestScope
    @Header(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED)
    static boolean provideClientCertificateChainValidated(HttpServletRequest req) {
      return extractSingleHeaderOrWarn(
              req,
              ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED,
              "treating certificate chain as unvalidated")
          .map("true"::equals)
          .orElse(false);
    }

    @Provides
    @Header(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)
    static ImmutableSet<String> provideClientCertificateHostnames(
        HttpServletRequest req,
        @Header(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED) boolean chainValidated) {
      if (!chainValidated) {
        return ImmutableSet.of();
      }
      return extractSingleHeaderOrWarn(
              req, ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, "ignoring certificate hostnames")
          .map(value -> parseHostnamesHeader(value))
          .orElse(ImmutableSet.of());
    }

    private static Optional<String> extractSingleHeaderOrWarn(
        HttpServletRequest req, String headerName, String fallbackAction) {
      return extractSingleHeader(
          req,
          headerName,
          () ->
              logger.atWarning().log(
                  "Duplicate %s headers received; %s.", headerName, fallbackAction));
    }

    private static Optional<String> extractSingleHeader(
        HttpServletRequest req, String headerName, Runnable onDuplicate) {
      Enumeration<String> headers = req.getHeaders(headerName);
      if (headers == null || !headers.hasMoreElements()) {
        return Optional.empty();
      }
      String first = headers.nextElement();
      if (headers.hasMoreElements()) {
        onDuplicate.run();
        return Optional.empty();
      }
      return Optional.ofNullable(first);
    }

    @Provides
    static Optional<InetAddress> provideIpAddress(HttpServletRequest req) {
      Optional<String> clientAddress = extractOptionalHeader(req, ProxyHttpHeaders.IP_ADDRESS);
      Optional<String> fallbackClientAddress =
          extractOptionalHeader(req, ProxyHttpHeaders.FALLBACK_IP_ADDRESS);
      Optional<InetAddress> clientInetAddr = clientAddress.map(TlsCredentials::parseInetAddress);
      return clientInetAddr.isPresent()
          ? clientInetAddr
          : fallbackClientAddress.map(TlsCredentials::parseInetAddress);
    }
  }
}
