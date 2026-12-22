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

import static com.google.monitoring.metrics.contrib.LongMetricSubject.assertThat;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;
import static google.registry.model.common.FeatureFlag.FeatureStatus.ACTIVE;
import static google.registry.model.common.FeatureFlag.FeatureStatus.INACTIVE;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT2_HASH;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT3_HASH;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistFeatureFlag;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.EppMetricSubject.assertThat;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static google.registry.util.X509Utils.getCertificateHash;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.net.InetAddresses;
import google.registry.flows.certs.CertificateChecker;
import google.registry.model.registrar.Registrar.State;
import google.registry.monitoring.whitebox.EppMetric.CertificateAuthMechanism;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.CertificateSamples;
import google.registry.testing.SystemPropertyExtension;
import google.registry.util.SelfSignedCaCertificate;
import java.io.StringWriter;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.bouncycastle.openssl.jcajce.JcaMiscPEMGenerator;
import org.bouncycastle.util.io.pem.PemObjectGenerator;
import org.bouncycastle.util.io.pem.PemWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Test logging in with TLS credentials. */
class EppLoginTlsTest extends EppTestCase {

  private static final Instant NOW = Instant.parse("2020-11-01T00:00:00Z");

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().buildIntegrationTestExtension();

  @RegisterExtension
  @Order(value = Integer.MAX_VALUE)
  final SystemPropertyExtension systemPropertyExtension = new SystemPropertyExtension();

  private final CertificateChecker certificateChecker =
      new CertificateChecker(
          ImmutableSortedMap.of(START_INSTANT, 825, Instant.parse("2020-09-01T00:00:00Z"), 398),
          30,
          15,
          2048,
          ImmutableSet.of("secp256r1", "secp384r1"),
          clock);

  void setCredentials(String clientCertificateHash) {
    setCredentials(clientCertificateHash, false, ImmutableSet.of());
  }

  void setCredentials(
      String clientCertificateHash, boolean chainValidated, ImmutableSet<String> hostnames) {
    setTransportCredentials(
        new TlsCredentials(
            true,
            Optional.ofNullable(clientCertificateHash),
            chainValidated,
            hostnames,
            Optional.of(InetAddresses.forString("192.168.1.100")),
            certificateChecker,
            clock));
  }

  @BeforeEach
  void beforeEach() {
    EppMetrics.eppLoginAuth.reset();
    clock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(CertificateSamples.SAMPLE_CERT3, clock.now())
            .build());
    // Set a cert for the second registrar, or else any cert will be allowed for login.
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setClientCertificate(CertificateSamples.SAMPLE_CERT2, clock.now())
            .build());
  }

  @AfterEach
  void afterEach() {
    EppMetrics.eppLoginAuth.reset();
  }

  @Test
  void testLoginLogout() throws Exception {
    setCredentials(SAMPLE_CERT3_HASH);
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThatLogoutSucceeds();
  }

  @Test
  void testLogin_wrongPasswordFails() throws Exception {
    setCredentials(SAMPLE_CERT3_HASH);
    // For TLS login, we also check the epp xml password.
    assertThatLogin("NewRegistrar", "incorrect")
        .atTime(clock.now())
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2200", "MSG", "Registrar password is incorrect"));
  }

  @Test
  void testMultiLogin() throws Exception {
    setCredentials(SAMPLE_CERT3_HASH);
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThatLogoutSucceeds();
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThatLogoutSucceeds();
    assertThatLogin("TheRegistrar", "password2")
        .atTime(clock.now())
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE", "2200", "MSG", "Registrar certificate does not match stored certificate"));
  }

  @Test
  void testNonAuthedLogin_fails() throws Exception {
    setCredentials(SAMPLE_CERT3_HASH);
    assertThatLogin("TheRegistrar", "password2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE", "2200", "MSG", "Registrar certificate does not match stored certificate"));
  }

  @Test
  void testBadCertificate_failsBadCertificate2200() throws Exception {
    setCredentials("laffo");
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE", "2200", "MSG", "Registrar certificate does not match stored certificate"));
  }

  @Test
  void testGfeDidntProvideClientCertificate_failsMissingCertificate2200() throws Exception {
    setCredentials(null);
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2200", "MSG", "Registrar certificate not present"));
  }

  @Test
  void testGoodPrimaryCertificate() throws Exception {
    setCredentials(SAMPLE_CERT3_HASH);
    Instant now = clock.now();
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(CertificateSamples.SAMPLE_CERT3, now)
            .setFailoverClientCertificate(CertificateSamples.SAMPLE_CERT2, now)
            .build());
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
  }

  @Test
  void testGoodFailoverCertificate() throws Exception {
    setCredentials(SAMPLE_CERT3_HASH);
    Instant now = clock.now();
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(CertificateSamples.SAMPLE_CERT, now)
            .setFailoverClientCertificate(CertificateSamples.SAMPLE_CERT3, now)
            .build());
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
  }

  @Test
  void testMissingPrimaryCertificateButHasFailover_usesFailover() throws Exception {
    setCredentials(SAMPLE_CERT3_HASH);
    Instant now = clock.now();
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, now)
            .setFailoverClientCertificate(CertificateSamples.SAMPLE_CERT3, now)
            .build());
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
  }

  @Test
  void testRegistrarHasNoCertificatesOnFile_fails() throws Exception {
    setCredentials("laffo");
    Instant now = clock.now();
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, now)
            .setFailoverClientCertificate(null, now)
            .build());
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2200", "MSG", "Registrar certificate is not configured"));
  }

  @Test
  void testCertificateDoesNotMeetRequirements_fails() throws Exception {
    // SAMPLE_CERT has a validity period that is too long
    setCredentials(CertificateSamples.SAMPLE_CERT_HASH);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(CertificateSamples.SAMPLE_CERT, clock.now())
            .setFailoverClientCertificate(CertificateSamples.SAMPLE_CERT2, clock.now())
            .build());
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE",
                "2200",
                "MSG",
                "Registrar certificate contains the following security violations:\n"
                    + "Certificate validity period is too long; it must be less than or equal to"
                    + " 398 days."));
  }

  @Test
  void testCertificateDoesNotMeetMultipleRequirements_fails() throws Exception {
    X509Certificate certificate =
        SelfSignedCaCertificate.create(
                "test",
                clock.now().minus(Duration.ofDays(5000)),
                clock.now().minus(Duration.ofDays(100)))
            .cert();

    StringWriter sw = new StringWriter();
    try (PemWriter pw = new PemWriter(sw)) {
      PemObjectGenerator generator = new JcaMiscPEMGenerator(certificate);
      pw.writeObject(generator);
    }

    // SAMPLE_CERT has a validity period that is too long
    setCredentials(getCertificateHash(certificate));
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(sw.toString(), clock.now())
            .setFailoverClientCertificate(CertificateSamples.SAMPLE_CERT2, clock.now())
            .build());
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE",
                "2200",
                "MSG",
                """
                Registrar certificate contains the following security violations:
                Certificate is expired.
                Certificate validity period is too long; it must be less than or equal to 398\
                 days.\
                """));
  }

  @Test
  void testHostnameAuth_succeedsWithoutPinnedCertificate() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThatLogoutSucceeds();
  }

  @Test
  void testHostnameAuth_revokedCertificateFails2200() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .setRevokedClientCertificateHashes(ImmutableSet.of(SAMPLE_CERT3_HASH))
            .build());
    setCredentials(SAMPLE_CERT3_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2200", "MSG", "Registrar certificate has been revoked"));
  }

  @Test
  void testHostnameAuth_untrustedChainFails2200() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    setCredentials(SAMPLE_CERT2_HASH, false, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2200", "MSG", "Registrar certificate chain is not trusted"));
  }

  @Test
  void testHostnameAuth_hostnameMismatchFails2200() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("other.newregistrar.example"));
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE",
                "2200",
                "MSG",
                "Registrar certificate does not match any allowed hostname"));
  }

  @Test
  void testHostnameAuth_fallsBackToPinnedCertificate() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    setCredentials(SAMPLE_CERT3_HASH, false, ImmutableSet.of());
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThatLogoutSucceeds();
  }

  @Test
  void testHostnameAuth_fallsBackToFailoverCertificate() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(CertificateSamples.SAMPLE_CERT3, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    setCredentials(SAMPLE_CERT3_HASH, true, ImmutableSet.of("other.newregistrar.example"));
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThatLogoutSucceeds();
  }

  @Test
  void testHostnameAuth_wrongPasswordStillFails2200() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLogin("NewRegistrar", "incorrect")
        .atTime(NOW)
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2200", "MSG", "Registrar password is incorrect"));
  }

  @Test
  void testHostnameAuth_flagAbsentIgnoresAllowedHostnames() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE", "2200", "MSG", "Registrar certificate does not match stored certificate"));
  }

  @Test
  void testHostnameAuth_sharedGatewayAllowsAuthorizedRegistrarsAndRejectsOthers() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.shared-gateway.example"))
            .build());
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.shared-gateway.example"))
            .build());

    // Two registrars sharing a gateway hostname can both log in with their own passwords.
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("epp.shared-gateway.example"));
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThatLogoutSucceeds();
    assertThatLoginSucceeds("TheRegistrar", "password2");
    assertThatLogoutSucceeds();

    // A registrar without that shared hostname is rejected on the same TLS certificate.
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.other.example"))
            .build());
    assertThatLogin("TheRegistrar", "password2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE",
                "2200",
                "MSG",
                "Registrar certificate does not match any allowed hostname"));
  }

  @Test
  void testLoginAuthMetric_recordsHostnameAndFingerprintLogins() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setClientCertificate(CertificateSamples.SAMPLE_CERT3, NOW)
            .build());

    // Hostname-authenticated login -> "hostname".
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThat(getRecordedEppMetric()).hasCertAuthMechanism(CertificateAuthMechanism.HOSTNAME);
    assertThatLogoutSucceeds();

    // Stage 2 pinned fallback login -> "fingerprint".
    setCredentials(SAMPLE_CERT3_HASH, false, ImmutableSet.of());
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThat(getRecordedEppMetric()).hasCertAuthMechanism(CertificateAuthMechanism.FINGERPRINT);
    assertThatLogoutSucceeds();

    // Stage 1 pinned-only registrar -> "fingerprint".
    setCredentials(SAMPLE_CERT3_HASH);
    assertThatLoginSucceeds("TheRegistrar", "password2");
    assertThat(getRecordedEppMetric()).hasCertAuthMechanism(CertificateAuthMechanism.FINGERPRINT);
    assertThatLogoutSucceeds();

    // Feature flag INACTIVE with allowed hostnames populated -> pinned "fingerprint".
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, INACTIVE);
    setCredentials(SAMPLE_CERT3_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThat(getRecordedEppMetric()).hasCertAuthMechanism(CertificateAuthMechanism.FINGERPRINT);
    assertThatLogoutSucceeds();

    assertThat(EppMetrics.eppLoginAuth)
        .hasValueForLabels(1, "NewRegistrar", "hostname")
        .and()
        .hasValueForLabels(2, "NewRegistrar", "fingerprint")
        .and()
        .hasValueForLabels(1, "TheRegistrar", "fingerprint")
        .and()
        .hasNoOtherValues();
  }

  @Test
  void testLoginAuthMetric_skipsNonLoginAndPasswordOnlyLogins() throws Exception {
    setTransportCredentials(new PasswordOnlyTransportCredentials());
    assertThatLoginSucceeds("NewRegistrar", "foo-BAR2");
    assertThat(getRecordedEppMetric()).hasNoCertAuthMechanism();

    assertThatLogoutSucceeds();
    assertThat(getRecordedEppMetric()).hasNoCertAuthMechanism();

    assertThat(EppMetrics.eppLoginAuth).hasNoOtherValues();
  }

  @Test
  void testLoginAuthMetric_skipsFailedLogins() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());

    // Wrong password.
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLogin("NewRegistrar", "incorrect")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2200", "MSG", "Registrar password is incorrect"));
    assertThat(getRecordedEppMetric()).hasNoCertAuthMechanism();

    // Hostname mismatch.
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("wrong.example"));
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of(
                "CODE",
                "2200",
                "MSG",
                "Registrar certificate does not match any allowed hostname"));
    assertThat(getRecordedEppMetric()).hasNoCertAuthMechanism();

    // Valid cert + password on an inactive registrar fails after credentials.validate().
    persistResource(loadRegistrar("NewRegistrar").asBuilder().setState(State.DISABLED).build());
    setCredentials(SAMPLE_CERT2_HASH, true, ImmutableSet.of("epp.newregistrar.example"));
    assertThatLogin("NewRegistrar", "foo-BAR2")
        .hasResponse(
            "response_error.xml",
            ImmutableMap.of("CODE", "2201", "MSG", "Registrar account is not active"));
    assertThat(getRecordedEppMetric()).hasNoCertAuthMechanism();

    assertThat(EppMetrics.eppLoginAuth).hasNoOtherValues();
  }
}
