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
import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;
import static google.registry.model.common.FeatureFlag.FeatureStatus.ACTIVE;
import static google.registry.model.common.FeatureFlag.FeatureStatus.INACTIVE;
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
import google.registry.flows.TransportCredentials.BadRegistrarPasswordException;
import google.registry.flows.certs.CertificateChecker;
import google.registry.model.registrar.Registrar;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.request.HttpException.BadRequestException;
import google.registry.testing.FakeClock;
import google.registry.util.CidrAddressBlock;
import google.registry.util.FakeHttpServletRequest;
import google.registry.util.JdkLoggerConfig;
import google.registry.util.ProxyHttpHeaders;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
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

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HASH))
        .thenReturn(Collections.enumeration(Arrays.asList(null, SAMPLE_CERT3_HASH)));
    assertThrows(
        BadRequestException.class,
        () -> TlsCredentials.EppTlsModule.provideClientCertificateHash(mockReq));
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

    // Null enumeration (unstubbed mock) and duplicate headers fail closed.
    HttpServletRequest mockReq = mock(HttpServletRequest.class);
    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED)).thenReturn(null);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
        .isFalse();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .thenReturn(Collections.enumeration(ImmutableList.of("true", "false")));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
        .isFalse();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .thenReturn(Collections.enumeration(ImmutableList.of("true", "true")));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
        .isFalse();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .thenReturn(Collections.enumeration(ImmutableList.of("false", "true")));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
        .isFalse();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED))
        .thenReturn(Collections.enumeration(Collections.singletonList(null)));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(mockReq))
        .isFalse();
  }

  @Test
  void testProvideClientCertificateHostnames_withFakeHttpServletRequestAndDuplicateHeaders() {
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req)).isEmpty();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, "");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req)).isEmpty();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, " , ");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req)).isEmpty();

    req.setHeader(
        ProxyHttpHeaders.CERTIFICATE_HOSTNAMES,
        " EPP1.Example.TLD , epp2.example.tld,epp1.example.tld,bad\r\n.example ");
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req)).isFalse();

    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, SAMPLE_CERT3_HASH);
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");

    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHash(req))
        .hasValue(SAMPLE_CERT3_HASH);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req)).isTrue();
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req))
        .containsExactly("epp1.example.tld", "epp2.example.tld")
        .inOrder();

    // Null/empty enumeration and duplicate headers fail closed to empty.
    HttpServletRequest mockReq = mock(HttpServletRequest.class);
    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES)).thenReturn(null);
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq)).isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
        .thenReturn(
            Collections.enumeration(
                ImmutableList.of("EPP1.Example.TLD", "epp2.example.tld, epp1.example.tld")));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq)).isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
        .thenReturn(Collections.enumeration(Arrays.asList(null, "epp.example.tld")));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq)).isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
        .thenReturn(Collections.enumeration(Arrays.asList("epp.example.tld", null)));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq)).isEmpty();

    when(mockReq.getHeaders(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES))
        .thenReturn(Collections.enumeration(Collections.singletonList(null)));
    assertThat(TlsCredentials.EppTlsModule.provideClientCertificateHostnames(mockReq)).isEmpty();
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    String headerValue =
        formatHostnamesHeader(
                ImmutableList.of("other.example", "epp.registrar.example"), SAMPLE_CERT3_HASH)
            .orElseThrow();
    FakeHttpServletRequest req = new FakeHttpServletRequest();
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HASH, SAMPLE_CERT3_HASH);
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_CHAIN_VALIDATED, "true");
    req.setHeader(ProxyHttpHeaders.CERTIFICATE_HOSTNAMES, headerValue);
    req.setHeader(ProxyHttpHeaders.IP_ADDRESS, "192.168.1.1");

    TlsCredentials tls =
        new TlsCredentials(
            true,
            TlsCredentials.EppTlsModule.provideClientCertificateHash(req),
            TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req),
            TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req),
            TlsCredentials.EppTlsModule.provideIpAddress(req),
            certificateChecker,
            clock);
    tls.validate(registrar, "password2");
    assertNoFallbackWarningLogged();
  }

  @Test
  void test_validateCertificate_failoverWithSslRequiredAndSanitizesMismatchLog() throws Exception {
    Registrar failoverOnlyRegistrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of())
                .build());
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(
                    ImmutableSet.of("epp1.registrar.example", "epp2.registrar.example"))
                .build());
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.みんな"))
                .build());
    createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("EPP.XN--Q9JYB4C"))
        .validate(idnRegistrar, "password2");
  }

  @Test
  void testHostnameAuth_succeedsWithPinnedCertWithoutFallbackWarning() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    // SAMPLE_CERT fails CertificateChecker (validity > 398 days), but hostname auth should not run
    // CertificateChecker against the stored pinned PEM or log a fallback warning.
    Registrar expiredPinnedRegistrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"))
        .validate(expiredPinnedRegistrar, "password2");
    assertNoFallbackWarningLogged();

    // Also when a valid matching pinned cert is present, hostname auth succeeds without fallback.
    logHandler.clear();
    Registrar validPinnedRegistrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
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
  void testValidate_enforcesIpCertAndPasswordOrderingForHostnameAuth() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setIpAddressAllowList(ImmutableSet.of(CidrAddressBlock.create("192.168.1.1/32")))
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT_HASH))
                .build());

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

    // Valid hostname auth still enforces registrar password and must not log cert-validation
    // success when password verification fails.
    logHandler.clear();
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

    // Cert check fails before password check on revoked, untrusted, and mismatched certificates.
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH))
                .build());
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
    TlsCredentials moduleTls =
        new TlsCredentials(
            true,
            TlsCredentials.EppTlsModule.provideClientCertificateHash(req),
            TlsCredentials.EppTlsModule.provideClientCertificateChainValidated(req),
            TlsCredentials.EppTlsModule.provideClientCertificateHostnames(req),
            TlsCredentials.EppTlsModule.provideIpAddress(req),
            certificateChecker,
            clock);
    assertThrows(
        MissingRegistrarCertificateException.class, () -> moduleTls.validateCertificate(registrar));

    // Pinned-only (hostnameAuthEnabled=false) also rejects a whitespace-only hash as missing.
    Registrar pinnedOnlyRegistrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of())
                .build());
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH))
                .build());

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

    // CR/LF in a non-canonical hash is sanitized in the warning log.
    logHandler.clear();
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

    // Malformed hash at exact 128-char cap is logged intact; 129 chars is truncated to 125 + "...".
    logHandler.clear();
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

    // Stage 2 (dual-configured, unrevoked) rejects a non-canonical hash immediately without
    // falling back to Step 3.
    Registrar dualConfigured =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .setRevokedClientCertificateHashes(ImmutableSet.of())
                .build());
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
  void testRolloutDay_flagActiveWithEmptyAllowedHostnamesUsesPinnedCertOnly() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar pinnedOnlyRegistrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of())
                .build());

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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of())
                .build());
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());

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
  void testRevokedCert_rejectedForHostnameAndPinnedAuthEvenWhenFlagInactiveOrSslNotRequired() {
    Registrar registrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH))
                .build());

    // Flag inactive + matching pinned cert -> still revoked.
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

    // Flag active + valid chain + matching hostname -> still revoked.
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    TlsCredentials hostnameTls =
        createTlsCredentials(
            Optional.of(SAMPLE_CERT3_HASH), true, ImmutableSet.of("epp.registrar.example"));
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () -> hostnameTls.validateCertificate(registrar));

    // Flag active + untrusted chain -> revocation takes precedence over untrusted chain.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
                .validateCertificate(registrar));

    // Flag active + valid chain + hostname mismatch -> revocation takes precedence over mismatch.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT3_HASH),
                    true,
                    ImmutableSet.of("other.registrar.example"))
                .validateCertificate(registrar));

    // No pinned cert and no allowed hostnames -> revocation takes precedence over both
    // RegistrarCertificateNotConfiguredException (requireSslCertificates=true) and bypass
    // (requireSslCertificates=false).
    Registrar noPinnedRegistrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of())
                .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH))
                .build());
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), false, ImmutableSet.of())
                .validateCertificate(noPinnedRegistrar));
    TlsCredentials bypassEnvTls =
        createTlsCredentials(
            false,
            Optional.of(SAMPLE_CERT3_HASH),
            false,
            ImmutableSet.of(),
            Optional.of("192.168.1.1"));
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () -> bypassEnvTls.validateCertificate(noPinnedRegistrar));
  }

  @Test
  void testRevokedCert_multiEntryListRejectsAnyEntryFailoverAndAllowsUnrevoked() throws Exception {
    Registrar registrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setFailoverClientCertificate(SAMPLE_CERT2, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .setRevokedClientCertificateHashes(
                    ImmutableSet.of(SAMPLE_CERT_HASH, SAMPLE_CERT2_HASH))
                .build());

    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    // First entry in multi-entry revoked list is rejected (must not be overwritten by later ones).
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT_HASH), true, ImmutableSet.of("epp.registrar.example"))
                .validateCertificate(registrar));

    // Last entry (also configured as failover cert) is rejected.
    assertThrows(
        RevokedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(
                    Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"))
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    TlsCredentials tls =
        createTlsCredentials(
            Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of("epp.registrar.example"));

    assertThrows(
        BadRegistrarCertificateException.class, () -> tls.validateCertificate(registrarWithPinned));

    // When flag is inactive and no pinned cert exists, configured hostnames alone do not count as
    // a configured certificate.
    Registrar registrarHostnamesOnly =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    assertThrows(
        RegistrarCertificateNotConfiguredException.class,
        () -> tls.validateCertificate(registrarHostnamesOnly));
    createTlsCredentials(
            false, Optional.empty(), false, ImmutableSet.of(), Optional.of("192.168.1.1"))
        .validateCertificate(registrarHostnamesOnly);
  }

  @Test
  void testFallbackToFingerprint_logsWarningOnUntrustedChainAndHostnameMismatch() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());

    // Untrusted chain fallback logs exact warning with hash and hostnames.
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

    // Hostname mismatch fallback logs exact warning with hash and bounded/sanitized hostnames.
    logHandler.clear();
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

    logHandler.clear();
    ImmutableSet<String> elevenWrongHostnames =
        IntStream.range(0, 11)
            .mapToObj(
                i ->
                    i == 0 ? "bad\r\nwrong0.registrar.example" : "wrong" + i + ".registrar.example")
            .collect(toImmutableSet());
    createTlsCredentials(Optional.of(SAMPLE_CERT3_HASH), true, elevenWrongHostnames)
        .validate(registrar, "password2");
    assertThat(
            logHandler.getStoredLogRecords().stream()
                .filter(record -> record.getLevel().equals(Level.WARNING))
                .count())
        .isEqualTo(1);
    LogRecord boundedWarning =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate for registrar TheRegistrar fell back to pinned");
    assertThat(boundedWarning.getLevel()).isEqualTo(Level.WARNING);
    assertThat(boundedWarning.getMessage()).contains("hash=" + SAMPLE_CERT3_HASH);
    assertThat(boundedWarning.getMessage()).contains("bad__wrong0.registrar.example");
    assertThat(boundedWarning.getMessage()).contains("... (11 total)]");
    assertNoLogContainsCrLf();
  }

  @Test
  void testFallbackToFingerprint_succeedsWithFailoverAndRespectsRequireSslCertificates()
      throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    // Primary is invalid (SAMPLE_CERT), failover is valid (SAMPLE_CERT3); presenting failover hash
    // succeeds when hostname auth fails and logs the Stage 2 fallback warning.
    Registrar registrarWithInvalidPrimaryAndValidFailover =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT, NOW)
                .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT, NOW)
                .setFailoverClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    assertThrows(
        CertificateContainsSecurityViolationsException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT_HASH), false, ImmutableSet.of())
                .validateCertificate(registrarWithInvalidPrimary));
    assertNoFallbackWarningLogged();

    logHandler.clear();
    Registrar registrarWithInvalidFailover =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setFailoverClientCertificate(SAMPLE_CERT, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    assertThrows(
        CertificateContainsSecurityViolationsException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT_HASH), false, ImmutableSet.of())
                .validateCertificate(registrarWithInvalidFailover));
    assertNoFallbackWarningLogged();
  }

  @Test
  void testHostnameAuthFailure_withPinnedCertThrowsSpecificExceptionsAndLogsDetails() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrarWithPinned =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(SAMPLE_CERT3, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());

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
                    + " certificate chain; hash=%s, hostnames=[epp.registrar.example]).",
                SAMPLE_CERT2_HASH));

    // Valid chain + 11 wrong hostnames (including CR/LF) + non-matching hash ->
    // RegistrarCertificateHostnameMismatchException with single sanitized, bounded WARNING.
    logHandler.clear();
    ImmutableSet<String> elevenWrongHostnames =
        IntStream.range(0, 11)
            .mapToObj(
                i ->
                    i == 0 ? "bad\r\nwrong0.registrar.example" : "wrong" + i + ".registrar.example")
            .collect(toImmutableSet());
    TlsCredentials mismatchTls =
        createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), true, elevenWrongHostnames);
    RegistrarCertificateHostnameMismatchException mismatchThrown =
        assertThrows(
            RegistrarCertificateHostnameMismatchException.class,
            () -> mismatchTls.validateCertificate(registrarWithPinned));
    assertThat(mismatchThrown)
        .hasMessageThat()
        .isEqualTo("Registrar certificate does not match any allowed hostname");
    assertThat(logHandler.getStoredLogRecords()).hasSize(1);
    LogRecord mismatchRecord =
        findFirstLogRecordWithMessagePrefix(
            logHandler, "Client certificate hostname authentication failed");
    assertThat(mismatchRecord.getLevel()).isEqualTo(Level.WARNING);
    assertThat(mismatchRecord.getMessage()).contains("no matching allowed hostname");
    assertThat(mismatchRecord.getMessage()).contains("bad__wrong0.registrar.example");
    assertThat(mismatchRecord.getMessage()).contains("... (11 total)]");
    assertThat(mismatchRecord.getMessage()).contains("TheRegistrar");
    assertThat(mismatchRecord.getMessage()).contains("hash=" + SAMPLE_CERT2_HASH);
    assertNoLogContainsCrLf();

    // Valid chain + wildcard SAN or trailing-dot SAN + non-matching hash -> rejected (exact match).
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
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setClientCertificate(null, NOW)
                .setFailoverClientCertificate(null, NOW)
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());

    // Untrusted chain with empty hostnames -> UntrustedRegistrarCertificateException (untrusted
    // takes precedence over mismatch).
    assertThrows(
        UntrustedRegistrarCertificateException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), false, ImmutableSet.of())
                .validateCertificate(registrarWithoutPinned));

    // Valid chain with empty hostnames -> RegistrarCertificateHostnameMismatchException.
    assertThrows(
        RegistrarCertificateHostnameMismatchException.class,
        () ->
            createTlsCredentials(Optional.of(SAMPLE_CERT2_HASH), true, ImmutableSet.of())
                .validateCertificate(registrarWithoutPinned));
  }
}
