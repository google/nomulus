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

package google.registry.flows.session;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;
import static google.registry.model.common.FeatureFlag.FeatureStatus.ACTIVE;
import static google.registry.testing.DatabaseHelper.persistFeatureFlag;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.START_INSTANT;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.net.InetAddresses;
import com.google.common.testing.TestLogHandler;
import google.registry.flows.TlsCredentials;
import google.registry.flows.TlsCredentials.BadRegistrarCertificateException;
import google.registry.flows.TlsCredentials.BadRegistrarIpAddressException;
import google.registry.flows.TlsCredentials.MissingRegistrarCertificateException;
import google.registry.flows.TlsCredentials.RegistrarCertificateHostnameMismatchException;
import google.registry.flows.TlsCredentials.RevokedRegistrarCertificateException;
import google.registry.flows.TlsCredentials.UntrustedRegistrarCertificateException;
import google.registry.flows.certs.CertificateChecker;
import google.registry.flows.session.LoginFlow.TooManyFailedLoginsException;
import google.registry.model.registrar.Registrar;
import google.registry.testing.CertificateSamples;
import google.registry.util.CidrAddressBlock;
import google.registry.util.JdkLoggerConfig;
import google.registry.util.PasswordUtils;
import java.net.InetAddress;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link LoginFlow} when accessed via a TLS transport. */
public class LoginFlowViaTlsTest extends LoginFlowTestCase {

  private static final Instant NOW = Instant.parse("2020-11-01T00:00:00Z");
  private static final Optional<String> GOOD_CERT = Optional.of(CertificateSamples.SAMPLE_CERT3);
  private static final Optional<String> GOOD_CERT_HASH =
      Optional.of(CertificateSamples.SAMPLE_CERT3_HASH);
  private static final Optional<String> BAD_CERT_HASH =
      Optional.of(CertificateSamples.SAMPLE_CERT2_HASH);
  private static final Optional<InetAddress> GOOD_IP =
      Optional.of(InetAddresses.forString("192.168.1.1"));
  private static final Optional<InetAddress> BAD_IP =
      Optional.of(InetAddresses.forString("1.1.1.1"));
  private static final Optional<InetAddress> GOOD_IPV6 =
      Optional.of(InetAddresses.forString("2001:db8::1"));
  private static final Optional<InetAddress> BAD_IPV6 =
      Optional.of(InetAddresses.forString("2001:db8::2"));
  private final CertificateChecker certificateChecker =
      new CertificateChecker(
          ImmutableSortedMap.of(START_INSTANT, 825, Instant.parse("2020-09-01T00:00:00Z"), 398),
          30,
          15,
          2048,
          ImmutableSet.of("secp256r1", "secp384r1"),
          clock);

  private TlsCredentials tlsCredentials(Optional<String> certHash, Optional<InetAddress> ip) {
    return new TlsCredentials(
        true, certHash, false, ImmutableSet.of(), ip, certificateChecker, clock);
  }

  @Override
  protected Registrar.Builder getRegistrarBuilder() {
    return super.getRegistrarBuilder()
        .setClientCertificate(GOOD_CERT.get(), clock.now())
        .setIpAddressAllowList(ImmutableList.of(CidrAddressBlock.create(GOOD_IP.get(), 32)));
  }

  @Test
  void testSuccess_withGoodCredentials() throws Exception {
    clock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    persistResource(getRegistrarBuilder().build());
    credentials = tlsCredentials(GOOD_CERT_HASH, GOOD_IP);
    doSuccessfulTest("login_valid.xml");
  }

  @Test
  void testSuccess_withGoodCredentials_verifiesPasswordOnlyOnce() throws Exception {
    clock.setTo(NOW);
    persistResource(getRegistrarBuilder().build());
    credentials = tlsCredentials(GOOD_CERT_HASH, GOOD_IP);
    TestLogHandler logHandler = new TestLogHandler();
    JdkLoggerConfig passwordUtilsLogger = JdkLoggerConfig.getConfig(PasswordUtils.class);
    passwordUtilsLogger.addHandler(logHandler);
    try {
      doSuccessfulTest("login_valid.xml");
    } finally {
      passwordUtilsLogger.removeHandler(logHandler);
    }
    long verifyCount =
        logHandler.getStoredLogRecords().stream()
            .filter(record -> "ARGON_2_ID hash verified.".equals(record.getMessage()))
            .count();
    assertThat(verifyCount).isEqualTo(1);
  }

  @Test
  void testSuccess_withGoodCredentialsIpv6() throws Exception {
    clock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    persistResource(
        getRegistrarBuilder()
            .setIpAddressAllowList(
                ImmutableList.of(CidrAddressBlock.create("2001:db8:0:0:0:0:1:1/32")))
            .build());
    credentials = tlsCredentials(GOOD_CERT_HASH, GOOD_IPV6);
    doSuccessfulTest("login_valid.xml");
  }

  @Test
  void testSuccess_withIpv6AddressInSubnet() throws Exception {
    clock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    persistResource(
        getRegistrarBuilder()
            .setIpAddressAllowList(
                ImmutableList.of(CidrAddressBlock.create("2001:db8:0:0:0:0:1:1/32")))
            .build());
    credentials = tlsCredentials(GOOD_CERT_HASH, GOOD_IPV6);
    doSuccessfulTest("login_valid.xml");
  }

  @Test
  void testSuccess_withIpv4AddressInSubnet() throws Exception {
    clock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    persistResource(
        getRegistrarBuilder()
            .setIpAddressAllowList(ImmutableList.of(CidrAddressBlock.create("192.168.1.255/24")))
            .build());
    credentials = tlsCredentials(GOOD_CERT_HASH, GOOD_IP);
    doSuccessfulTest("login_valid.xml");
  }

  @Test
  void testSuccess_withCertificateHostnameAuth() throws Exception {
    clock.setTo(NOW);
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        getRegistrarBuilder()
            .setClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
            .build());
    credentials =
        new TlsCredentials(
            true,
            BAD_CERT_HASH,
            true,
            ImmutableSet.of("epp.registrar.example"),
            GOOD_IP,
            certificateChecker,
            clock);
    doSuccessfulTest("login_valid.xml");
  }

  @Test
  void testFailure_incorrectClientCertificateHash() throws Exception {
    persistResource(getRegistrarBuilder().build());
    credentials = tlsCredentials(BAD_CERT_HASH, GOOD_IP);
    doFailingTest("login_valid.xml", BadRegistrarCertificateException.class);
  }

  @Test
  void testFailure_revokedClientCertificate_andTooManyFailedLogins() {
    clock.setTo(NOW);
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        getRegistrarBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
            .setRevokedClientCertificateHashes(ImmutableSet.of(GOOD_CERT_HASH.get()))
            .build());
    credentials =
        new TlsCredentials(
            true,
            GOOD_CERT_HASH,
            true,
            ImmutableSet.of("epp.registrar.example"),
            GOOD_IP,
            certificateChecker,
            clock);
    doFailingTest("login_valid.xml", RevokedRegistrarCertificateException.class);
    doFailingTest("login_valid.xml", RevokedRegistrarCertificateException.class);
    doFailingTest("login_valid.xml", RevokedRegistrarCertificateException.class);
    doFailingTest("login_valid.xml", TooManyFailedLoginsException.class);
  }

  @Test
  void testFailure_untrustedClientCertificateChain_andTooManyFailedLogins() {
    clock.setTo(NOW);
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        getRegistrarBuilder()
            .setClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
            .build());
    credentials =
        new TlsCredentials(
            true,
            BAD_CERT_HASH,
            false,
            ImmutableSet.of("epp.registrar.example"),
            GOOD_IP,
            certificateChecker,
            clock);
    doFailingTest("login_valid.xml", UntrustedRegistrarCertificateException.class);
    doFailingTest("login_valid.xml", UntrustedRegistrarCertificateException.class);
    doFailingTest("login_valid.xml", UntrustedRegistrarCertificateException.class);
    doFailingTest("login_valid.xml", TooManyFailedLoginsException.class);
  }

  @Test
  void testFailure_clientCertificateHostnameMismatch_andTooManyFailedLogins() {
    clock.setTo(NOW);
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    persistResource(
        getRegistrarBuilder()
            .setClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
            .build());
    credentials =
        new TlsCredentials(
            true,
            BAD_CERT_HASH,
            true,
            ImmutableSet.of("other.registrar.example"),
            GOOD_IP,
            certificateChecker,
            clock);
    doFailingTest("login_valid.xml", RegistrarCertificateHostnameMismatchException.class);
    doFailingTest("login_valid.xml", RegistrarCertificateHostnameMismatchException.class);
    doFailingTest("login_valid.xml", RegistrarCertificateHostnameMismatchException.class);
    doFailingTest("login_valid.xml", TooManyFailedLoginsException.class);
  }

  @Test
  void testFailure_missingClientCertificateAndHash() {
    persistResource(getRegistrarBuilder().build());
    credentials = tlsCredentials(Optional.empty(), GOOD_IP);
    doFailingTest("login_valid.xml", MissingRegistrarCertificateException.class);
  }

  @Test
  void testFailure_missingClientIpAddress() {
    persistResource(
        getRegistrarBuilder()
            .setIpAddressAllowList(
                ImmutableList.of(
                    CidrAddressBlock.create(InetAddresses.forString("192.168.1.1"), 32),
                    CidrAddressBlock.create(InetAddresses.forString("2001:db8::1"), 128)))
            .build());
    credentials = tlsCredentials(GOOD_CERT_HASH, Optional.empty());
    doFailingTest("login_valid.xml", BadRegistrarIpAddressException.class);
  }

  @Test
  void testFailure_incorrectClientIpv4Address() {
    persistResource(
        getRegistrarBuilder()
            .setIpAddressAllowList(
                ImmutableList.of(
                    CidrAddressBlock.create(InetAddresses.forString("192.168.1.1"), 32),
                    CidrAddressBlock.create(InetAddresses.forString("2001:db8::1"), 128)))
            .build());
    credentials = tlsCredentials(GOOD_CERT_HASH, BAD_IP);
    doFailingTest("login_valid.xml", BadRegistrarIpAddressException.class);
  }

  @Test
  void testFailure_incorrectClientIpv6Address() {
    persistResource(
        getRegistrarBuilder()
            .setIpAddressAllowList(
                ImmutableList.of(
                    CidrAddressBlock.create(InetAddresses.forString("192.168.1.1"), 32),
                    CidrAddressBlock.create(InetAddresses.forString("2001:db8::1"), 128)))
            .build());
    credentials = tlsCredentials(GOOD_CERT_HASH, BAD_IPV6);
    doFailingTest("login_valid.xml", BadRegistrarIpAddressException.class);
  }
}
