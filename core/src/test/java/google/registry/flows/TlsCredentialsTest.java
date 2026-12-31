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

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.io.BaseEncoding.base64;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;
import static google.registry.model.common.FeatureFlag.FeatureStatus.ACTIVE;
import static google.registry.model.common.FeatureFlag.FeatureStatus.INACTIVE;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT2;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT2_HASH;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT3;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT3_HASH;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT_HASH;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistFeatureFlag;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.TestLogHandlerUtils.findFirstLogRecordWithMessagePrefix;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static google.registry.util.X509Utils.formatHostnamesHeader;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.net.InetAddresses;
import com.google.common.testing.TestLogHandler;
import google.registry.flows.TlsCredentials.BadRegistrarCertificateException;
import google.registry.flows.TlsCredentials.BadRegistrarIpAddressException;
import google.registry.flows.TlsCredentials.CertificateContainsSecurityViolationsException;
import google.registry.flows.TlsCredentials.MissingRegistrarCertificateException;
import google.registry.flows.TlsCredentials.RegistrarCertificateHostnameMismatchException;
import google.registry.flows.TlsCredentials.RegistrarCertificateNotConfiguredException;
import google.registry.flows.TlsCredentials.RevokedRegistrarCertificateException;
import google.registry.flows.TlsCredentials.UntrustedRegistrarCertificateException;
import google.registry.flows.TlsCredentials.ValidationResult;
import google.registry.flows.TransportCredentials.BadRegistrarPasswordException;
import google.registry.flows.certs.CertificateChecker;
import google.registry.model.registrar.Registrar;
import google.registry.monitoring.whitebox.EppMetric.CertificateAuthMechanism;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.request.HttpException.BadRequestException;
import google.registry.testing.FakeClock;
import google.registry.util.CidrAddressBlock;
import google.registry.util.FakeHttpServletRequest;
import google.registry.util.JdkLoggerConfig;
import google.registry.util.PasswordUtils;
import google.registry.util.PasswordUtils.HashAlgorithm;
import google.registry.util.ProxyHttpHeaders;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link TlsCredentials}. */
final class TlsCredentialsTest {

  private static final Instant NOW = Instant.parse("2020-11-01T00:00:00Z");

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().buildIntegrationTestExtension();

  private final FakeClock clock = new FakeClock(NOW);
  private final TestLogHandler logHandler = new TestLogHandler();

  private final CertificateChecker certificateChecker =
      new CertificateChecker(
          ImmutableSortedMap.of(START_INSTANT, 825, Instant.parse("2020-09-01T00:00:00Z"), 398),
          30,
          15,
          2048,
          ImmutableSet.of("secp256r1", "secp384r1"),
          clock);

  @BeforeEach
  void beforeEach() {
    JdkLoggerConfig.getConfig(TlsCredentials.class).addHandler(logHandler);
  }

  @AfterEach
  void afterEach() {
    JdkLoggerConfig.getConfig(TlsCredentials.class).removeHandler(logHandler);
  }

  private TlsCredentials createTlsCredentials(
      Optional<String> certHash, boolean chainValidated, ImmutableSet<String> certHostnames) {
    return createTlsCredentials(
        true, certHash, chainValidated, certHostnames, Optional.of("192.168.1.1"));
  }

  private TlsCredentials createTlsCredentials(
      boolean requireSslCertificates,
      Optional<String> certHash,
      boolean chainValidated,
      ImmutableSet<String> certHostnames,
      Optional<String> ipAddress) {
    return new TlsCredentials(
        requireSslCertificates,
        certHash,
        chainValidated,
        certHostnames,
        ipAddress.map(InetAddresses::forString),
        certificateChecker,
        clock);
  }

  private Registrar persistTheRegistrar(UnaryOperator<Registrar.Builder> customizer) {
    return persistResource(customizer.apply(loadRegistrar("TheRegistrar").asBuilder()).build());
  }

  private TlsCredentials createTlsCredentialsFromRequest(HttpServletRequest req) {
    boolean chainValidated =
        TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req);
    return new TlsCredentials(
        true,
        TlsCredentials.EppTlsModule.provideClientCertificateHash(req),
        chainValidated,
        TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req, chainValidated),
        TlsCredentials.EppTlsModule.provideIpAddress(req),
        certificateChecker,
        clock);
  }

  private static ImmutableSet<String> elevenWrongHostnames() {
    return IntStream.range(0, 11)
        .mapToObj(
            i -> i == 0 ? "bad\r\nwrong0.registrar.example" : "wrong" + i + ".registrar.example")
        .collect(toImmutableSet());
  }

  private void assertBoundedSanitizedHostnamesWarning(
      String expectedPrefix, String expectedReason, String expectedHash) {
    assertThat(
            logHandler.getStoredLogRecords().stream()
                .filter(record -> record.getLevel().equals(Level.WARNING))
                .count())
        .isEqualTo(1);
    LogRecord record = findFirstLogRecordWithMessagePrefix(logHandler, expectedPrefix);
    assertThat(record.getLevel()).isEqualTo(Level.WARNING);
    assertThat(record.getMessage()).contains(expectedReason);
    assertThat(record.getMessage()).contains("hash=" + expectedHash);
    assertThat(record.getMessage()).contains("bad__wrong0.registrar.example");
    assertThat(record.getMessage()).contains("... (11 total)]");
    assertNoLogContainsCrLf();
  }

  private void assertNoFallbackWarningLogged() {
    assertThat(
            logHandler.getStoredLogRecords().stream()
                .map(LogRecord::getMessage)
                .anyMatch(msg -> msg.contains("fell back to pinned fingerprint")))
        .isFalse();
  }

  private void assertNoLogContainsCrLf() {
    for (LogRecord record : logHandler.getStoredLogRecords()) {
      assertThat(record.getMessage()).doesNotContain("\r");
      assertThat(record.getMessage()).doesNotContain("\n");
    }
  }

  @Test
  void testConstructor_rejectsNullHostnamesAndNullClock() {
    assertThrows(
        NullPointerException.class,
        () ->
            new TlsCredentials(
                true,
                Optional.of(SAMPLE_CERT3_HASH),
                true,
                null,
                Optional.of(InetAddresses.forString("192.168.1.1")),
                certificateChecker,
                clock));
    assertThrows(
        NullPointerException.class,
        () ->
            new TlsCredentials(
                true,
                Optional.of(SAMPLE_CERT3_HASH),
                true,
                ImmutableSet.of(),
                Optional.of(InetAddresses.forString("192.168.1.1")),
                certificateChecker,
                null));
  }

  @Test
  void testProvideClientCertificateHash() {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getHeaders(ProxyHttpHeaders.CERTIFICATE_HASH))
        .thenReturn(Collections.enumeration(ImmutableList.of("data")));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(req)).hasValue("data");
  }

  @Test
  void testProvideClientCertificateHash_handlesEmptyAndRejectsDuplicates() {
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(req)).isEmpty();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, "");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(req)).isEmpty();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, SAMPLE_CERT3_HASH);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(req))
        .hasValue(SAMPLE_CERT3_HASH);

    HttpServletRequest mockReq = mock(HttpServletRequest.class);
    // Null getHeaders() fails closed even if getHeader() returns a value.
    when(mockReq.getHeader(ProxyHttpHeaders.CERTIFICATE_HASH)).thenReturn(SAMPLE_CERT3_HASH);
    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HASH)).thenReturn(null);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(mockReq)).isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HASH))
        .thenReturn(Collections.emptyEnumeration());
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(mockReq)).isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HASH))
        .thenReturn(Collections.enumeration(Collections.singletonList(null)));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(mockReq)).isEmpty();
    assertThat(logHandler.getStoredLogRecords()).isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HASH))
        .thenReturn(
            Collections.enumeration(ImmutableList.of(SAMPLE_CERT2_HASH, SAMPLE_CERT3_HASH)));
    BadRequestException duplicateThrown =
        assertThrows(
            BadRequestException.class,
            () -> TlsCredentials.EppTlsModule.provideClientCertificateHash(mockReq));
    assertThat(duplicateThrown)
        .hasMessageThat()
        .isEqualTo("Multiple X-SSL-Certificate headers present");
    assertThat(logHandler.getStoredLogRecords()).hasSize(1);
    LogRecord duplicateWarning =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Duplicate " + ProxyHttpHeaders.CERTIFICATE_HASH);
    assertThat(duplicateWarning.getLevel()).isEqualTo(Level.WARNING);
    assertThat(duplicateWarning.getMessage())
        .isEqualTo("Duplicate X-SSL-Certificate headers received; rejecting request.");

    logHandler.clear();
    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HASH))
        .thenReturn(Collections.enumeration(Arrays.asList(null, SAMPLE_CERT3_HASH)));
    assertThrows(
        BadRequestException.class,
        () -> TlsCredentials.EppTlsModule.provideClientCertificateHash(mockReq));
    assertThat(logHandler.getStoredLogRecords()).hasSize(1);
    assertThat(logHandler.getStoredLogRecords().get(0).getLevel()).isEqualTo(Level.WARNING);
  }

  @Test
  void testProvideClientCertificateChainValidated_strictTrueOnly() {
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req)).isFalse();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req)).isTrue();

    for (String nonTrue : new String[] {"false", "TRUE", "true ", " true", "true,true", "1", ""}) {
      req.setHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, nonTrue);
      assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req)).isFalse();
    }

    // Null enumeration (unstubbed mock) and single null element fail closed without warning.
    HttpServletRequest mockReq = mock(HttpServletRequest.class);
    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED)).thenReturn(null);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
        .isFalse();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .thenReturn(Collections.enumeration(Collections.singletonList(null)));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
        .isFalse();
    assertThat(logHandler.getStoredLogRecords()).isEmpty();

    // Duplicate headers fail closed and log a warning naming the header without raw values.
    for (ImmutableList<String> duplicateHeaders :
        ImmutableList.of(
            ImmutableList.of("true", "false"),
            ImmutableList.of("true", "true"),
            ImmutableList.of("false", "true"))) {
      logHandler.clear();
      when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
          .thenReturn(Collections.enumeration(duplicateHeaders));
      assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
          .isFalse();
      assertThat(logHandler.getStoredLogRecords()).hasSize(1);
      LogRecord warning =
          findFirstLogRecordWithMessagePrefix(
              logHandler, "Duplicate " + ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED);
      assertThat(warning.getLevel()).isEqualTo(Level.WARNING);
      assertThat(warning.getMessage())
          .isEqualTo(
              "Duplicate X-SSL-Certificate-Chain-Validated headers received; treating certificate"
                  + " chain as unvalidated.");
    }
  }

  @Test
  void testProvideClientCertificateHostnames_withFakeHttpServletRequestAndDuplicateHeaders() {
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req, true)).isEmpty();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, "");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req, true)).isEmpty();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, " , ");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req, true)).isEmpty();

    req.setHeader(
        ProxyHttpHeaders.CERTIFICATE_HOSTNAMES,
        " EPP1.Example.TLD , epp2.example.tld,epp1.example.tld,bad\r\n.example ");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req)).isFalse();
    // Unvalidated chain ignores X-SSL-Certificate-Hostnames at the provider boundary.
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req, false)).isEmpty();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, SAMPLE_CERT3_HASH);
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");

    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(req))
        .hasValue(SAMPLE_CERT3_HASH);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req)).isTrue();
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req, true))
        .containsExactly("epp1.example.tld", "epp2.example.tld")
        .inOrder();

    // Null/empty enumeration and single null element fail closed without warning.
    HttpServletRequest mockReq = mock(HttpServletRequest.class);
    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).thenReturn(null);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq, true))
        .isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
        .thenReturn(Collections.enumeration(Collections.singletonList(null)));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq, true))
        .isEmpty();
    assertThat(logHandler.getStoredLogRecords()).isEmpty();

    // Duplicate headers fail closed to empty and log a warning naming the header without raw
    // values.
    for (List<String> duplicateHeaders :
        ImmutableList.of(
            ImmutableList.of("EPP1.Example.TLD", "epp2.example.tld, epp1.example.tld"),
            Arrays.asList(null, "epp.example.tld"),
            Arrays.asList("epp.example.tld", null))) {
      logHandler.clear();
      when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
          .thenReturn(Collections.enumeration(duplicateHeaders));
      assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq, true))
          .isEmpty();
      assertThat(logHandler.getStoredLogRecords()).hasSize(1);
      LogRecord warning =
          findFirstLogRecordWithMessagePrefix(
              logHandler, "Duplicate " + ProxyHttpHeaders.CERTIFICATE_HOSTNAMES);
      assertThat(warning.getLevel()).isEqualTo(Level.WARNING);
      assertThat(warning.getMessage())
          .isEqualTo(
              "Duplicate X-SSL-Certificate-Hostnames headers received; ignoring certificate"
                  + " hostnames.");
    }
  }

  @Test
  void testClientCertificateAndHash_missing() {
    TlsCredentials tls = createTlsCredentials(Optional.empty(), false, ImmutableSet.of());
    persistResource(
        loadRegistrar("TheRegistrar").asBuilder().setClientCertificate(SAMPLE_CERT, NOW).build());
    assertThrows(
        MissingRegistrarCertificateException.class,
        () -> tls.validateCertificate(Registrar.loadByRegistrarId("TheRegistrar").get()));
  }

  @Test
  void test_wrongIpAddress_doesntAllowAccess() {
    TlsCredentials tls =
        createTlsCredentials(
            false, Optional.of("certHash"), false, ImmutableSet.of(), Optional.of("127.0.0.1"));
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, NOW)
            .setIpAddressAllowList(ImmutableSet.of(CidrAddressBlock.create("3.5.8.13")))
            .build());

    BadRegistrarIpAddressException thrown =
        assertThrows(
            BadRegistrarIpAddressException.class,
            () -> tls.validate(Registrar.loadByRegistrarId("TheRegistrar").get(), "password"));

    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Registrar IP address 127.0.0.1 is not in stored allow list");
  }

  @Test
  void test_missingIpAddress_doesntAllowAccess() {
    TlsCredentials tls =
        createTlsCredentials(
            false, Optional.of("certHash"), false, ImmutableSet.of(), Optional.empty());
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, NOW)
            .setIpAddressAllowList(ImmutableSet.of(CidrAddressBlock.create("3.5.8.13")))
            .build());

    BadRegistrarIpAddressException thrown =
        assertThrows(
            BadRegistrarIpAddressException.class,
            () -> tls.validate(Registrar.loadByRegistrarId("TheRegistrar").get(), "password"));

    assertThat(thrown).hasMessageThat().isEqualTo("Registrar IP address is missing");
  }

  @Test
  void testClientCertificate_notConfigured() {
    TlsCredentials tls = createTlsCredentials(Optional.of("hash"), false, ImmutableSet.of());
    persistResource(loadRegistrar("TheRegistrar").asBuilder().build());
    assertThrows(
        RegistrarCertificateNotConfiguredException.class,
        () -> tls.validateCertificate(Registrar.loadByRegistrarId("TheRegistrar").get()));
  }

  @Test
  void test_validateCertificate_canBeConfiguredToBypassCerts() throws Exception {
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .build());
    Registrar registrar = Registrar.loadByRegistrarId("TheRegistrar").get();
    // Both present and absent certificate hash bypass when SSL certs are not required and nothing
    // is configured on the registrar.
    createTlsCredentials(
            false, Optional.of("certHash"), false, ImmutableSet.of(), Optional.of("192.168.1.1"))
        .validate(registrar, "password2");
    createTlsCredentials(
            false, Optional.empty(), false, ImmutableSet.of(), Optional.of("192.168.1.1"))
        .validate(registrar, "password2");
  }

  @Test
  void testHeaderRoundTrip_formatHostnamesHeaderThroughEppTlsModuleToValidate() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    String headerValue =
        formatHostnamesHeader(
                ImmutableList.of("other.example", "epp.registrar.example"), SAMPLE_CERT3_HASH)
            .orElseThrow();
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, SAMPLE_CERT3_HASH);
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, headerValue);
    req.setHeader(ProxyHttpHeaders.IP_ADDRESS, "192.168.1.1");

    createTlsCredentialsFromRequest(req).validate(registrar, "password2");
    assertNoFallbackWarningLogged();
  }

  @Test
  void test_validateCertificate_failoverWithSslRequiredAndSanitizesMismatchLog() throws Exception {
    Registrar failoverOnlyRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of()));
    createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
        .validate(failoverOnlyRegistrar, "password2");
    assertNoFallbackWarningLogged();

    logHandler.clear();
    assertThrows(
        BadRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of("bad\r\nhash"), false, ImmutableSet.of())
                .validateCertificate(failoverOnlyRegistrar));
    LogRecord mismatchRecord =
        findFirstLogRecordWithMessagePrefix(logHandler, "Non-matching certificate hash");
    assertThat(mismatchRecord.getLevel()).isEqualTo(Level.WARNING);
    assertThat(mismatchRecord.getMessage()).contains("bad__hash");
    assertNoLogContainsCrLf();
  }

  @Test
  void test_validateCertificate_passWithFailOverCertificate() throws Exception {
    TlsCredentials tls =
        createTlsCredentials(
            false,
            Optional.of(SAMPLE_CERT_HASH),
            false,
            ImmutableSet.of(),
            Optional.of("192.168.1.1"));
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(SAMPLE_CERT, NOW)
            .build());
    tls.validateCertificate(Registrar.loadByRegistrarId("TheRegistrar").get());
  }

  @Test
  void testHostnameAuth_succeedsWithoutPinnedCert() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp1.registrar.example", "epp2.registrar.example")));
    TlsCredentials tls =
        createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH),
            true,
            ImmutableSet.of("other.example", "EPP2.Registrar.Example", "epp1.registrar.example"));

    tls.validate(registrar, "password2");
    assertNoFallbackWarningLogged();

    // Unicode hostname stored on Registrar canonicalizes to Punycode A-label and matches an
    // uppercase A-label presented in the certificate SAN.
    Registrar idnRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.みんな")));
    createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("EPP.XN--Q9JYB4C"))
        .validate(idnRegistrar, "password2");
  }

  @Test
  void testHostnameAuth_succeedsWithPinnedCertWithoutFallbackWarning() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    // SAMPLE_CERT fails CertificateChecker (validity > 398 days), but hostname auth should not run
    // CertificateChecker against the stored pinned PEM or log a fallback warning (both when
    // presenting a different cert and when presenting the pinned cert itself).
    Registrar invalidPinnedRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"))
        .validate(invalidPinnedRegistrar, "password2");
    createTlsCredentials(
            Optional.of(SAMPLE_CERT_HASH), true, ImmutableSet.of("epp.registrar.example"))
        .validate(invalidPinnedRegistrar, "password2");
    assertNoFallbackWarningLogged();

    // Also when a valid matching pinned cert is present, hostname auth succeeds without fallback.
    logHandler.clear();
    Registrar validPinnedRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"))
        .validate(validPinnedRegistrar, "password2");
    assertNoFallbackWarningLogged();
  }

  @Test
  void testHostnameAuth_usesInjectedClockForFeatureFlagTransitions() throws Exception {
    persistFeatureFlag(
        ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH,
        ImmutableSortedMap.of(
            START_INSTANT, INACTIVE, NOW, ACTIVE, NOW.plusSeconds(3600), INACTIVE));
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    TlsCredentials tls =
        createTlsCredentials(
            Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"));

    clock.setTo(NOW.minusMillis(1));
    assertThrows(BadRegistrarCertificateException.class, () -> tls.validateCertificate(registrar));

    clock.setTo(NOW);
    tls.validateCertificate(registrar);

    clock.setTo(NOW.plusSeconds(3600));
    assertThrows(BadRegistrarCertificateException.class, () -> tls.validateCertificate(registrar));
  }

  @Test
  void testValidate_hostnameAuth_checksIpBeforeCertificate() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setIpAddressAllowList(
                        ImmutableSet.of(CidrAddressBlock.create("192.168.1.1/32")))
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT_HASH)));

    // Wrong IP fails before cert check even when hostname matches or cert is revoked.
    assertThrows(
        BadRegistrarIpAddressException.class,
        () ->
            createTlsCredentials(
                    true,
                    Optional.of(SAMPLE_CERT_HASH),
                    true,
                    ImmutableSet.of("epp.registrar.example"),
                    Optional.of("10.0.0.1"))
                .validate(registrar, "password2"));
  }

  @Test
  void testValidate_hostnameAuth_enforcesPasswordAfterCertAndFallback() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setIpAddressAllowList(
                        ImmutableSet.of(CidrAddressBlock.create("192.168.1.1/32")))
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    // Valid hostname auth still enforces registrar password and must not log cert-validation
    // success when password verification fails.
    assertThrows(
        BadRegistrarPasswordException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validate(registrar, "wrong-password"));
    assertThat(logHandler.getStoredLogRecords()).isEmpty();

    // Pinned-cert fallback still enforces registrar password.
    Registrar dualRegistrar =
        persistResource(registrar.asBuilder().setClientCertificate(SAMPLE_CERT3, NOW).build());
    assertThrows(
        BadRegistrarPasswordException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
                .validate(dualRegistrar, "wrong-password"));
  }

  @Test
  void testValidate_hostnameAuth_checksCertBeforePassword() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setIpAddressAllowList(
                        ImmutableSet.of(CidrAddressBlock.create("192.168.1.1/32")))
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT_HASH)));

    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validate(registrar, "wrong-password"));
    assertThrows(
        UntrustedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of("epp.registrar.example"))
                .validate(registrar, "wrong-password"));
    assertThrows(
        RegistrarCertificateHostnameMismatchException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT3_HASH),
                    true,
                    ImmutableSet.of("other.registrar.example"))
                .validate(registrar, "wrong-password"));
  }

  @Test
  void testHostnameAuth_missingOrBlankHashHeaderBlockedToPreventRevocationBypass() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH)));
    for (Optional<String> missingOrBlankHash :
        ImmutableList.of(
            Optional.<String>empty(), Optional.of(""), Optional.of(" "), Optional.of("\t\r\n"))) {
      TlsCredentials tls =
          createTlsCredentials(missingOrBlankHash, true, ImmutableSet.of("epp.registrar.example"));
      assertThrows(
          MissingRegistrarCertificateException.class, () -> tls.validateCertificate(registrar));
    }

    // A whitespace-only X-SSL-Certificate header on HttpServletRequest must also be rejected.
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, " ");
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, "epp.registrar.example");
    req.setHeader(ProxyHttpHeaders.IP_ADDRESS, "192.168.1.1");
    TlsCredentials moduleTls = createTlsCredentialsFromRequest(req);
    assertThrows(
        MissingRegistrarCertificateException.class, () -> moduleTls.validateCertificate(registrar));

    // Pinned-only (hostnameAuthEnabled=false) also rejects a whitespace-only hash as missing.
    Registrar pinnedOnlyRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of()));
    assertThrows(
        MissingRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of(" "), false, ImmutableSet.of())
                .validateCertificate(pinnedOnlyRegistrar));
  }

  @Test
  void testHostnameAuth_rejectsNonCanonicalCertificateHashToPreventRevocationBypass() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH)));

    // Padded base64, whitespace-wrapped hash, hex SHA-256, and arbitrary strings must fail closed
    // even when chainValidated=true and hostname matches.
    for (String nonCanonicalHash :
        ImmutableList.of(
            SAMPLE_CERT3_HASH + "=",
            " " + SAMPLE_CERT3_HASH,
            SAMPLE_CERT3_HASH + " ",
            "a".repeat(64),
            "unknown")) {
      TlsCredentials tls =
          createTlsCredentials(
              Optional.of(nonCanonicalHash), true, ImmutableSet.of("epp.registrar.example"));
      assertThrows(
          BadRegistrarCertificateException.class, () -> tls.validateCertificate(registrar));
    }

    // Stage 2 (dual-configured, unrevoked) rejects a non-canonical hash immediately without
    // falling back to Step 3.
    Registrar dualConfigured =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(ImmutableSet.of()));
    assertThrows(
        BadRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT3_HASH + "="),
                    true,
                    ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(dualConfigured));
  }

  @Test
  void testHostnameAuth_nonCanonicalHashWarningSanitizesCrLf() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    TlsCredentials injectedTls =
        createTlsCredentials(
            Optional.of("bad\r\nhash"), true, ImmutableSet.of("epp.registrar.example"));
    assertThrows(
        BadRegistrarCertificateException.class, () -> injectedTls.validateCertificate(registrar));
    assertThat(logHandler.getStoredLogRecords()).hasSize(1);
    LogRecord warningRecord =
        findFirstLogRecordWithMessagePrefix(logHandler, "Invalid client certificate hash");
    assertThat(warningRecord.getLevel()).isEqualTo(Level.WARNING);
    assertThat(warningRecord.getMessage())
        .isEqualTo("Invalid client certificate hash (bad__hash) for TheRegistrar.");
    assertNoLogContainsCrLf();
  }

  @Test
  void testHostnameAuth_nonCanonicalHashWarningBoundsLength() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    // Malformed hash at exact 128-char cap is logged intact; 129 chars is truncated to 125 + "...".
    String maxLengthHash = "x".repeat(128);
    assertThrows(
        BadRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(maxLengthHash), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(registrar));
    LogRecord maxLengthRecord =
        findFirstLogRecordWithMessagePrefix(logHandler, "Invalid client certificate hash");
    assertThat(maxLengthRecord.getLevel()).isEqualTo(Level.WARNING);
    assertThat(maxLengthRecord.getMessage())
        .isEqualTo(
            String.format("Invalid client certificate hash (%s) for TheRegistrar.", maxLengthHash));

    logHandler.clear();
    String oversizedHash = "x".repeat(129);
    assertThrows(
        BadRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(oversizedHash), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(registrar));
    LogRecord truncatedRecord =
        findFirstLogRecordWithMessagePrefix(logHandler, "Invalid client certificate hash");
    assertThat(truncatedRecord.getLevel()).isEqualTo(Level.WARNING);
    assertThat(truncatedRecord.getMessage())
        .isEqualTo(
            String.format(
                "Invalid client certificate hash (%s...) for TheRegistrar.", "x".repeat(125)));
  }

  @Test
  void testRolloutDay_flagActiveWithEmptyAllowedHostnamesUsesPinnedCertOnly() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar pinnedOnlyRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of()));

    // Pinned cert succeeds even when chainValidated=false, with no fallback warning or hostname
    // validation log.
    createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
        .validate(pinnedOnlyRegistrar, "password2");
    assertNoFallbackWarningLogged();

    // Non-matching publicly trusted cert is rejected with BadRegistrarCertificateException (not
    // RegistrarCertificateHostnameMismatchException).
    assertThrows(
        BadRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(pinnedOnlyRegistrar));

    // Registrar with neither pinned certs nor allowed hostnames still enforces
    // requireSslCertificates.
    Registrar unconfiguredRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of()));
    assertThrows(
        RegistrarCertificateNotConfiguredException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(unconfiguredRegistrar));
    createTlsCredentials(
            false,
            Optional.of(SAMPLE_CERT2_HASH),
            false,
            ImmutableSet.of(),
            Optional.of("192.168.1.1"))
        .validateCertificate(unconfiguredRegistrar);
  }

  @Test
  void testHostnameAuth_notBypassedWhenRequireSslCertificatesIsFalse() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    assertThrows(
        MissingRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    false,
                    Optional.empty(),
                    true,
                    ImmutableSet.of("epp.registrar.example"),
                    Optional.of("192.168.1.1"))
                .validateCertificate(registrar));
    assertThrows(
        UntrustedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    false,
                    Optional.of(SAMPLE_CERT3_HASH),
                    false,
                    ImmutableSet.of("epp.registrar.example"),
                    Optional.of("192.168.1.1"))
                .validateCertificate(registrar));
    assertThrows(
        RegistrarCertificateHostnameMismatchException.class,
        () ->
            createTlsCredentials(
                    false,
                    Optional.of(SAMPLE_CERT3_HASH),
                    true,
                    ImmutableSet.of("other.registrar.example"),
                    Optional.of("192.168.1.1"))
                .validateCertificate(registrar));
    createTlsCredentials(
            false,
            Optional.of(SAMPLE_CERT3_HASH),
            true,
            ImmutableSet.of("epp.registrar.example"),
            Optional.of("192.168.1.1"))
        .validateCertificate(registrar);
  }

  @Test
  void testRevokedCert_rejectedWhenFlagInactiveAndLogsWarning() {
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH)));

    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, INACTIVE);
    TlsCredentials pinnedTls =
        createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"));
    RevokedRegistrarCertificateException thrownPinned =
        assertThrows(
            RevokedRegistrarCertificateException.class,
            () -> pinnedTls.validateCertificate(registrar));
    assertThat(thrownPinned).hasMessageThat().isEqualTo("Registrar certificate has been revoked");
    LogRecord revokedWarning =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Authentication error: Client certificate hash");
    assertThat(revokedWarning.getLevel()).isEqualTo(Level.WARNING);
    assertThat(revokedWarning.getMessage())
        .isEqualTo(
            String.format(
                "Authentication error: Client certificate hash (%s) is revoked for registrar"
                    + " TheRegistrar.",
                SAMPLE_CERT3_HASH));
  }

  @Test
  void testRevokedCert_takesPrecedenceOverHostnameAuthOutcomes() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH)));

    // Valid chain + matching hostname -> still revoked.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(registrar));

    // Untrusted chain -> revocation takes precedence over untrusted chain.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
                .validateCertificate(registrar));

    // Valid chain + hostname mismatch -> revocation takes precedence over mismatch.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT3_HASH),
                    true,
                    ImmutableSet.of("other.registrar.example"))
                .validateCertificate(registrar));
  }

  @Test
  void testRevokedCert_takesPrecedenceOverUnconfiguredAndBypass() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar noPinnedRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of())
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH)));

    // Revocation takes precedence over RegistrarCertificateNotConfiguredException, while missing
    // or unrevoked hashes still throw RegistrarCertificateNotConfiguredException when SSL certs
    // are required.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
                .validateCertificate(noPinnedRegistrar));
    assertThrows(
        RegistrarCertificateNotConfiguredException.class,
        () ->
            createTlsCredentials(Optional.empty(), false, ImmutableSet.of())
                .validateCertificate(noPinnedRegistrar));
    assertThrows(
        RegistrarCertificateNotConfiguredException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), false, ImmutableSet.of())
                .validateCertificate(noPinnedRegistrar));

    // When requireSslCertificates=false and revocation entries exist, revoked, missing/blank, and
    // non-canonical hashes must all fail closed rather than bypassing.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    false,
                    Optional.of(SAMPLE_CERT3_HASH),
                    false,
                    ImmutableSet.of(),
                    Optional.of("192.168.1.1"))
                .validateCertificate(noPinnedRegistrar));
    for (Optional<String> missingOrBlank :
        ImmutableList.of(Optional.<String>empty(), Optional.of(" "))) {
      assertThrows(
          MissingRegistrarCertificateException.class,
          () ->
              createTlsCredentials(
                      false, missingOrBlank, false, ImmutableSet.of(), Optional.of("192.168.1.1"))
                  .validateCertificate(noPinnedRegistrar));
    }
    for (String nonCanonical :
        ImmutableList.of(
            SAMPLE_CERT3_HASH + "=",
            " " + SAMPLE_CERT3_HASH,
            SAMPLE_CERT2_HASH + "," + SAMPLE_CERT3_HASH)) {
      assertThrows(
          BadRegistrarCertificateException.class,
          () ->
              createTlsCredentials(
                      false,
                      Optional.of(nonCanonical),
                      false,
                      ImmutableSet.of(),
                      Optional.of("192.168.1.1"))
                  .validateCertificate(noPinnedRegistrar));
    }
    // A valid canonical, non-revoked hash still bypasses when requireSslCertificates=false.
    createTlsCredentials(
            false,
            Optional.of(SAMPLE_CERT2_HASH),
            false,
            ImmutableSet.of(),
            Optional.of("192.168.1.1"))
        .validateCertificate(noPinnedRegistrar);
  }

  @Test
  void testRevokedCert_multiEntryListRejectsAnyEntryFailoverAndAllowsUnrevoked() throws Exception {
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setFailoverClientCertificate(SAMPLE_CERT2, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example"))
                    .setRevokedClientCertificateHashes(
                        ImmutableSet.of(SAMPLE_CERT_HASH, SAMPLE_CERT2_HASH)));

    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    // First entry in sorted order (SAMPLE_CERT2_HASH, also configured as failover cert) is
    // rejected (must not be overwritten by later entries).
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(registrar));

    // Last entry in sorted order (SAMPLE_CERT_HASH) is rejected.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(registrar));

    // Unrevoked cert succeeds via hostname auth when revoked list is non-empty.
    createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"))
        .validateCertificate(registrar);

    // Unrevoked pinned cert also succeeds when flag is inactive and revoked list is non-empty.
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, INACTIVE);
    createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
        .validateCertificate(registrar);
  }

  @Test
  void testFlagInactive_ignoresConfiguredHostnames() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, INACTIVE);
    Registrar registrarWithPinned =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    TlsCredentials tls =
        createTlsCredentials(
            Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"));

    assertThrows(
        BadRegistrarCertificateException.class, () -> tls.validateCertificate(registrarWithPinned));

    // When flag is inactive and no pinned cert exists, configured hostnames alone do not count as
    // a configured certificate.
    Registrar registrarHostnamesOnly =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    assertThrows(
        RegistrarCertificateNotConfiguredException.class,
        () -> tls.validateCertificate(registrarHostnamesOnly));
    createTlsCredentials(
            false, Optional.empty(), false, ImmutableSet.of(), Optional.of("192.168.1.1"))
        .validateCertificate(registrarHostnamesOnly);
  }

  @Test
  void testFallbackToFingerprint_logsWarningOnUntrustedChain() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of("epp.registrar.example"))
        .validate(registrar, "password2");
    assertThat(
            logHandler.getStoredLogRecords().stream()
                .filter(record -> record.getLevel().equals(Level.WARNING))
                .count())
        .isEqualTo(1);
    LogRecord untrustedWarning =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate for registrar TheRegistrar fell back to pinned");
    assertThat(untrustedWarning.getLevel()).isEqualTo(Level.WARNING);
    assertThat(untrustedWarning.getMessage())
        .isEqualTo(
            String.format(
                "Client certificate for registrar TheRegistrar fell back to pinned fingerprint"
                    + " (untrusted certificate chain; hash=%s,"
                    + " hostnames=[epp.registrar.example]).",
                SAMPLE_CERT3_HASH));
  }

  @Test
  void testFallbackToFingerprint_logsWarningOnHostnameMismatch() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("other.registrar.example"))
        .validate(registrar, "password2");
    assertThat(
            logHandler.getStoredLogRecords().stream()
                .filter(record -> record.getLevel().equals(Level.WARNING))
                .count())
        .isEqualTo(1);
    LogRecord mismatchWarning =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate for registrar TheRegistrar fell back to pinned");
    assertThat(mismatchWarning.getLevel()).isEqualTo(Level.WARNING);
    assertThat(mismatchWarning.getMessage())
        .isEqualTo(
            String.format(
                "Client certificate for registrar TheRegistrar fell back to pinned fingerprint"
                    + " (no matching allowed hostname; hash=%s,"
                    + " hostnames=[other.registrar.example]).",
                SAMPLE_CERT3_HASH));
  }

  @Test
  void testFallbackToFingerprint_boundsAndSanitizesHostnamesInWarning() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    ValidationResult fallbackResult =
        createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), true, elevenWrongHostnames())
            .validateWithResult(registrar, "password2");
    assertThat(fallbackResult.hashAlgorithm()).isEqualTo(HashAlgorithm.ARGON_2_ID);
    assertThat(fallbackResult.certAuthMechanism()).hasValue(CertificateAuthMechanism.FINGERPRINT);
    assertBoundedSanitizedHostnamesWarning(
        "Client certificate for registrar TheRegistrar fell back to pinned",
        "no matching allowed hostname",
        SAMPLE_CERT3_HASH);
  }

  @Test
  void testValidateWithResult_returnsHostnameAndPinnedFingerprint() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar dualRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    ValidationResult hostnameResult =
        createTlsCredentials(
                Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"))
            .validateWithResult(dualRegistrar, "password2");
    assertThat(hostnameResult.hashAlgorithm()).isEqualTo(HashAlgorithm.ARGON_2_ID);
    assertThat(hostnameResult.certAuthMechanism()).hasValue(CertificateAuthMechanism.HOSTNAME);

    Registrar pinnedOnlyRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of()));
    ValidationResult pinnedResult =
        createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
            .validateWithResult(pinnedOnlyRegistrar, "password2");
    assertThat(pinnedResult.hashAlgorithm()).isEqualTo(HashAlgorithm.ARGON_2_ID);
    assertThat(pinnedResult.certAuthMechanism()).hasValue(CertificateAuthMechanism.FINGERPRINT);
  }

  @Test
  void testValidateWithResult_bypassReturnsEmpty() throws Exception {
    Registrar unconfiguredRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of()));
    ValidationResult unconfiguredResult =
        createTlsCredentials(
                false, Optional.empty(), false, ImmutableSet.of(), Optional.of("192.168.1.1"))
            .validateWithResult(unconfiguredRegistrar, "password2");
    assertThat(unconfiguredResult.hashAlgorithm()).isEqualTo(HashAlgorithm.ARGON_2_ID);
    assertThat(unconfiguredResult.certAuthMechanism()).isEmpty();

    Registrar revokedOnlyRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(ImmutableSet.of())
                    .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT_HASH)));
    ValidationResult revokedOnlyResult =
        createTlsCredentials(
                false,
                Optional.of(SAMPLE_CERT2_HASH),
                false,
                ImmutableSet.of(),
                Optional.of("192.168.1.1"))
            .validateWithResult(revokedOnlyRegistrar, "password2");
    assertThat(revokedOnlyResult.hashAlgorithm()).isEqualTo(HashAlgorithm.ARGON_2_ID);
    assertThat(revokedOnlyResult.certAuthMechanism()).isEmpty();
  }

  @Test
  void testValidate_wrongPasswordSuppressesFallbackWarning() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar dualRegistrar =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    logHandler.clear();
    assertThrows(
        BadRegistrarPasswordException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
                .validate(dualRegistrar, "wrong-password"));
    assertNoFallbackWarningLogged();
  }

  @Test
  void testFallbackToFingerprint_succeedsWithFailoverAndRespectsRequireSslCertificates()
      throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    // Primary is invalid (SAMPLE_CERT), failover is valid (SAMPLE_CERT3); presenting failover hash
    // succeeds when hostname auth fails and logs the Stage 2 fallback warning.
    Registrar registrarWithInvalidPrimaryAndValidFailover =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT, NOW)
                    .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
        .validate(registrarWithInvalidPrimaryAndValidFailover, "password2");
    LogRecord untrustedFailoverWarning =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate for registrar TheRegistrar fell back to pinned");
    assertThat(untrustedFailoverWarning.getLevel()).isEqualTo(Level.WARNING);
    assertThat(untrustedFailoverWarning.getMessage()).contains("untrusted certificate chain");

    // Primary is null, failover is valid (SAMPLE_CERT3) -> fallback succeeds and logs warning.
    logHandler.clear();
    Registrar registrarWithFailoverOnly =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("other.registrar.example"))
        .validate(registrarWithFailoverOnly, "password2");
    LogRecord mismatchFailoverWarning =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate for registrar TheRegistrar fell back to pinned");
    assertThat(mismatchFailoverWarning.getLevel()).isEqualTo(Level.WARNING);
    assertThat(mismatchFailoverWarning.getMessage()).contains("no matching allowed hostname");

    // When requireSslCertificates=false, fallback skips CertificateChecker even on SAMPLE_CERT.
    createTlsCredentials(
            false,
            Optional.of(SAMPLE_CERT_HASH),
            false,
            ImmutableSet.of(),
            Optional.of("192.168.1.1"))
        .validateCertificate(registrarWithInvalidPrimaryAndValidFailover);
  }

  @Test
  void testFallbackToFingerprint_stillEnforcesCertificateCheckerOnPrimaryAndFailover() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrarWithInvalidPrimary =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT, NOW)
                    .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    assertThrows(
        CertificateContainsSecurityViolationsException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT_HASH), false, ImmutableSet.of())
                .validateCertificate(registrarWithInvalidPrimary));
    assertNoFallbackWarningLogged();

    logHandler.clear();
    Registrar registrarWithInvalidFailover =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setFailoverClientCertificate(SAMPLE_CERT, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));
    assertThrows(
        CertificateContainsSecurityViolationsException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT_HASH), false, ImmutableSet.of())
                .validateCertificate(registrarWithInvalidFailover));
    assertNoFallbackWarningLogged();
  }

  @Test
  void testHostnameAuthFailure_withPinnedCertUntrustedChainThrowsAndLogsSingleWarning() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrarWithPinned =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    // Untrusted chain + non-matching hash -> UntrustedRegistrarCertificateException and a single
    // WARNING log (no duplicate "Non-matching certificate hash" log).
    TlsCredentials untrustedTls =
        createTlsCredentials(
            Optional.of(SAMPLE_CERT2_HASH), false, ImmutableSet.of("epp.registrar.example"));
    UntrustedRegistrarCertificateException untrustedThrown =
        assertThrows(
            UntrustedRegistrarCertificateException.class,
            () -> untrustedTls.validateCertificate(registrarWithPinned));
    assertThat(untrustedThrown)
        .hasMessageThat()
        .isEqualTo("Registrar certificate chain is not trusted");
    assertThat(logHandler.getStoredLogRecords()).hasSize(1);
    LogRecord untrustedRecord =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate hostname authentication failed");
    assertThat(untrustedRecord.getLevel()).isEqualTo(Level.WARNING);
    assertThat(untrustedRecord.getMessage())
        .isEqualTo(
            String.format(
                "Client certificate hostname authentication failed for TheRegistrar (untrusted"
                    + " certificate chain; hash=%s, hostnames=[epp.registrar.example], wanted"
                    + " either Optional[%s] or Optional.empty).",
                SAMPLE_CERT2_HASH, SAMPLE_CERT3_HASH));
  }

  @Test
  void testHostnameAuthFailure_withPinnedCertHostnameMismatchThrowsAndLogsBoundedWarning() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrarWithPinned =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    // Valid chain + 11 wrong hostnames (including CR/LF) + non-matching hash ->
    // RegistrarCertificateHostnameMismatchException with single sanitized, bounded WARNING.
    TlsCredentials mismatchTls =
        createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), true, elevenWrongHostnames());
    RegistrarCertificateHostnameMismatchException mismatchThrown =
        assertThrows(
            RegistrarCertificateHostnameMismatchException.class,
            () -> mismatchTls.validateCertificate(registrarWithPinned));
    assertThat(mismatchThrown)
        .hasMessageThat()
        .isEqualTo("Registrar certificate does not match any allowed hostname");
    assertThat(logHandler.getStoredLogRecords()).hasSize(1);
    assertBoundedSanitizedHostnamesWarning(
        "Client certificate hostname authentication failed for TheRegistrar",
        "no matching allowed hostname",
        SAMPLE_CERT2_HASH);
  }

  @Test
  void testHostnameAuthFailure_withPinnedCertRejectsWildcardAndTrailingDotSan() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrarWithPinned =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(SAMPLE_CERT3, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    for (String invalidSan : new String[] {"*.registrar.example", "epp.registrar.example."}) {
      TlsCredentials invalidSanTls =
          createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of(invalidSan));
      assertThrows(
          RegistrarCertificateHostnameMismatchException.class,
          () -> invalidSanTls.validateCertificate(registrarWithPinned));
    }
  }

  @Test
  void testHostnameAuthFailure_withoutPinnedCertThrowsSpecificExceptions() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrarWithoutPinned =
        persistTheRegistrar(
            b ->
                b.setClientCertificate(null, NOW)
                    .setFailoverClientCertificate(null, NOW)
                    .setAllowedEppClientCertificateHostnames(
                        ImmutableSet.of("epp.registrar.example")));

    // Untrusted chain with empty hostnames -> UntrustedRegistrarCertificateException (untrusted
    // takes precedence over mismatch) and omits pinned-hash details when no pinned cert exists.
    assertThrows(
        UntrustedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), false, ImmutableSet.of())
                .validateCertificate(registrarWithoutPinned));
    LogRecord untrustedRecord =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate hostname authentication failed");
    assertThat(untrustedRecord.getLevel()).isEqualTo(Level.WARNING);
    assertThat(untrustedRecord.getMessage())
        .isEqualTo(
            String.format(
                "Client certificate hostname authentication failed for TheRegistrar (untrusted"
                    + " certificate chain; hash=%s, hostnames=[]).",
                SAMPLE_CERT2_HASH));

    // Valid chain with empty hostnames -> RegistrarCertificateHostnameMismatchException.
    assertThrows(
        RegistrarCertificateHostnameMismatchException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of())
                .validateCertificate(registrarWithoutPinned));
  }

  @Test
  void testValidate_returnsVerifiedHashAlgorithm() throws Exception {
    Registrar argonRegistrar = persistTheRegistrar(b -> b.setClientCertificate(SAMPLE_CERT3, NOW));
    TlsCredentials tls =
        createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of());
    assertThat(tls.validate(argonRegistrar, "password2")).isEqualTo(HashAlgorithm.ARGON_2_ID);

    tm().transact(
            () -> {
              String encodedSalt =
                  tm().query("SELECT salt FROM Registrar WHERE registrarId = :id", String.class)
                      .setParameter("id", "TheRegistrar")
                      .getSingleResult();
              String scryptHash =
                  PasswordUtils.hashPassword(
                      "password2", base64().decode(encodedSalt), HashAlgorithm.SCRYPT_P_1);
              tm().query("UPDATE Registrar SET passwordHash = :hash WHERE registrarId = :id")
                  .setParameter("id", "TheRegistrar")
                  .setParameter("hash", scryptHash)
                  .executeUpdate();
            });
    Registrar scryptRegistrar = loadRegistrar("TheRegistrar");
    assertThat(tls.validate(scryptRegistrar, "password2")).isEqualTo(HashAlgorithm.SCRYPT_P_1);
  }
}
