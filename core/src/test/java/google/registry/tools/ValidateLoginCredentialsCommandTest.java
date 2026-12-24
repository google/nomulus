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

package google.registry.tools;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;
import static google.registry.model.registrar.Registrar.State.ACTIVE;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistFeatureFlag;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.EppExceptionSubject.assertAboutEppExceptions;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static google.registry.util.X509Utils.createPkixTrustManager;
import static google.registry.util.X509Utils.getCertificateHash;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.time.ZoneOffset.UTC;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.beust.jcommander.ParameterException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import google.registry.flows.EppException;
import google.registry.flows.TlsCredentials.RegistrarCertificateHostnameMismatchException;
import google.registry.flows.TlsCredentials.RevokedRegistrarCertificateException;
import google.registry.flows.TlsCredentials.UntrustedRegistrarCertificateException;
import google.registry.flows.TransportCredentials.BadRegistrarPasswordException;
import google.registry.flows.certs.CertificateChecker;
import google.registry.model.common.FeatureFlag.FeatureStatus;
import google.registry.model.registrar.Registrar;
import google.registry.model.registrar.Registrar.State;
import google.registry.testing.CertificateSamples;
import google.registry.util.CidrAddressBlock;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import javax.annotation.Nullable;
import javax.net.ssl.X509TrustManager;
import org.bouncycastle.asn1.DERGeneralizedTime;
import org.bouncycastle.asn1.DERUTCTime;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ValidateLoginCredentialsCommand}. */
class ValidateLoginCredentialsCommandTest extends CommandTestCase<ValidateLoginCredentialsCommand> {

  private static final String PASSWORD = "foo-BAR2";
  private static final String CERT_HASH = CertificateSamples.SAMPLE_CERT3_HASH;
  private static final String CLIENT_IP = "1.2.3.4";
  private static final Instant NOW = Instant.parse("2020-11-01T00:00:00Z");
  private static final Instant CERT_VALID_FROM = Instant.EPOCH;
  private static final Instant CERT_VALID_TO = Instant.parse("2100-01-01T00:00:00Z");
  private static final BouncyCastleProvider PROVIDER = new BouncyCastleProvider();

  private static X509Certificate intermediateCaCert;
  private static X509Certificate matchingLeafCert;
  private static X509Certificate mismatchedLeafCert;
  private static X509TrustManager testTrustManager;

  @BeforeAll
  static void beforeAll() throws Exception {
    KeyPair rootKeyPair = generateRsaKeyPair();
    X500Name rootName = new X500Name("CN=Test Root CA");
    X509Certificate rootCert =
        signCert(rootName, rootName, rootKeyPair.getPublic(), rootKeyPair.getPrivate(), true, null);

    KeyPair interKeyPair = generateRsaKeyPair();
    X500Name interName = new X500Name("CN=Test Intermediate CA");
    intermediateCaCert =
        signCert(
            rootName, interName, interKeyPair.getPublic(), rootKeyPair.getPrivate(), true, null);

    KeyPair leafKeyPair = generateRsaKeyPair();
    matchingLeafCert =
        signCert(
            interName,
            new X500Name("CN=epp.newregistrar.example"),
            leafKeyPair.getPublic(),
            interKeyPair.getPrivate(),
            false,
            "epp.newregistrar.example");
    mismatchedLeafCert =
        signCert(
            interName,
            new X500Name("CN=epp.other.example"),
            leafKeyPair.getPublic(),
            interKeyPair.getPrivate(),
            false,
            "epp.other.example");
    testTrustManager = createPkixTrustManager(ImmutableList.of(rootCert));
  }

  @BeforeEach
  void beforeEach() {
    command.clock = fakeClock;
    command.trustManagerSupplier = () -> testTrustManager;
    createTld("tld");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setPassword(PASSWORD)
            .setClientCertificate(CertificateSamples.SAMPLE_CERT3, fakeClock.now())
            .setIpAddressAllowList(ImmutableList.of(new CidrAddressBlock(CLIENT_IP)))
            .setState(ACTIVE)
            .setAllowedTlds(ImmutableSet.of("tld"))
            .build());
    fakeClock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    command.certificateChecker =
        new CertificateChecker(
            ImmutableSortedMap.of(START_INSTANT, 825, Instant.parse("2020-09-01T00:00:00Z"), 398),
            30,
            15,
            2048,
            ImmutableSet.of("secp256r1", "secp384r1"),
            fakeClock);
  }

  @Test
  void testSuccess() throws Exception {
    runCommand(
        "--client=NewRegistrar",
        "--password=" + PASSWORD,
        "--cert_file=" + getCertFilename(CertificateSamples.SAMPLE_CERT3),
        "--ip_address=" + CLIENT_IP);
  }

  @Test
  void testFailure_registrarIsDisabled() {
    persistResource(
        Registrar.loadByRegistrarId("NewRegistrar")
            .get()
            .asBuilder()
            .setState(State.DISABLED)
            .build());
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_file=" + getCertFilename(CertificateSamples.SAMPLE_CERT3),
                    "--ip_address=" + CLIENT_IP));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Registrar NewRegistrar has non-live state: DISABLED");
  }

  @Test
  void testFailure_loginWithBadPassword() throws Exception {
    EppException thrown =
        assertThrows(
            BadRegistrarPasswordException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + new StringBuilder(PASSWORD).reverse(),
                    "--cert_file=" + getCertFilename(CertificateSamples.SAMPLE_CERT3),
                    "--ip_address=" + CLIENT_IP));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  @Test
  void testFailure_loginWithBadCertificateHash() {
    EppException thrown =
        assertThrows(
            EppException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_hash=" + new StringBuilder(CERT_HASH).reverse(),
                    "--ip_address=" + CLIENT_IP));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  @Test
  void testFailure_loginWithBadIp() {
    EppException thrown =
        assertThrows(
            EppException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_hash=" + CERT_HASH,
                    "--ip_address=" + new StringBuilder(CLIENT_IP).reverse()));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  @Test
  void testFailure_missingClientId() {
    assertThrows(
        ParameterException.class,
        () ->
            runCommand(
                "--password=" + PASSWORD, "--cert_hash=" + CERT_HASH, "--ip_address=" + CLIENT_IP));
  }

  @Test
  void testFailure_missingPassword() {
    assertThrows(
        ParameterException.class,
        () ->
            runCommand(
                "--client=NewRegistrar", "--cert_hash=" + CERT_HASH, "--ip_address=" + CLIENT_IP));
  }

  @Test
  void testFailure_unknownFlag() {
    assertThrows(
        ParameterException.class,
        () ->
            runCommand(
                "--client=NewRegistrar",
                "--password=" + PASSWORD,
                "--cert_hash=" + CERT_HASH,
                "--ip_address=" + CLIENT_IP,
                "--unrecognized_flag=foo"));
  }

  @Test
  void testFailure_certHashAndCertFile() throws Exception {
    Path certFile = Files.createFile(tmpDir.resolve("temp.crt"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--client=NewRegistrar",
                "--password=" + PASSWORD,
                "--cert_hash=" + CERT_HASH,
                "--cert_file=" + certFile.toString(),
                "--ip_address=" + CLIENT_IP));
  }

  @Test
  void testSuccess_hostnameAuth_threeTierChain() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    Path chainFile = writePemChain("fullchain.pem", matchingLeafCert, intermediateCaCert);

    runCommand(
        "--client=NewRegistrar",
        "--password=" + PASSWORD,
        "--cert_file=" + chainFile,
        "--ip_address=" + CLIENT_IP);
  }

  @Test
  void testFailure_hostnameAuth_missingIntermediateInChain() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    Path leafOnlyFile = writePemChain("leaf.pem", matchingLeafCert);

    UntrustedRegistrarCertificateException thrown =
        assertThrows(
            UntrustedRegistrarCertificateException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_file=" + leafOnlyFile,
                    "--ip_address=" + CLIENT_IP));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  @Test
  void testFailure_hostnameAuth_hostnameMismatch() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    Path mismatchedChainFile =
        writePemChain("mismatched.pem", mismatchedLeafCert, intermediateCaCert);

    RegistrarCertificateHostnameMismatchException thrown =
        assertThrows(
            RegistrarCertificateHostnameMismatchException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_file=" + mismatchedChainFile,
                    "--ip_address=" + CLIENT_IP));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  @Test
  void testFailure_hostnameAuth_revokedCert() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .setRevokedClientCertificateHashes(
                ImmutableSet.of(getCertificateHash(matchingLeafCert)))
            .build());
    Path chainFile = writePemChain("revoked_chain.pem", matchingLeafCert, intermediateCaCert);

    RevokedRegistrarCertificateException thrown =
        assertThrows(
            RevokedRegistrarCertificateException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_file=" + chainFile,
                    "--ip_address=" + CLIENT_IP));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  @Test
  void testSuccess_dualConfigured_hostnameCertFile() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    Path chainFile = writePemChain("dual_hostname.pem", matchingLeafCert, intermediateCaCert);

    runCommand(
        "--client=NewRegistrar",
        "--password=" + PASSWORD,
        "--cert_file=" + chainFile,
        "--ip_address=" + CLIENT_IP);
  }

  @Test
  void testSuccess_dualConfigured_pinnedFallbackCertFile() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());

    runCommand(
        "--client=NewRegistrar",
        "--password=" + PASSWORD,
        "--cert_file=" + getCertFilename(CertificateSamples.SAMPLE_CERT3),
        "--ip_address=" + CLIENT_IP);
  }

  @Test
  void testSuccess_dualConfigured_pinnedFallbackCertHash() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());

    runCommand(
        "--client=NewRegistrar",
        "--password=" + PASSWORD,
        "--cert_hash=" + CERT_HASH,
        "--ip_address=" + CLIENT_IP);
  }

  @Test
  void testFailure_hostnameOnly_certHashOnly() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());

    UntrustedRegistrarCertificateException thrown =
        assertThrows(
            UntrustedRegistrarCertificateException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_hash=" + getCertificateHash(matchingLeafCert),
                    "--ip_address=" + CLIENT_IP));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  @Test
  void testFailure_hostnameAuth_reversedOrderCertChain() throws Exception {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, FeatureStatus.ACTIVE);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(null, NOW)
            .setFailoverClientCertificate(null, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.newregistrar.example"))
            .build());
    // Intermediate before leaf violates the leaf-first PEM chain contract and fails closed.
    Path reversedChain = writePemChain("reversed_chain.pem", intermediateCaCert, matchingLeafCert);

    UntrustedRegistrarCertificateException thrown =
        assertThrows(
            UntrustedRegistrarCertificateException.class,
            () ->
                runCommand(
                    "--client=NewRegistrar",
                    "--password=" + PASSWORD,
                    "--cert_file=" + reversedChain,
                    "--ip_address=" + CLIENT_IP));
    assertAboutEppExceptions().that(thrown).marshalsToXml();
  }

  private Path writePemChain(String filename, X509Certificate... certs)
      throws IOException, CertificateEncodingException {
    StringBuilder pem = new StringBuilder();
    Base64.Encoder encoder = Base64.getMimeEncoder(64, "\n".getBytes(US_ASCII));
    for (X509Certificate cert : certs) {
      pem.append("-----BEGIN CERTIFICATE-----\n")
          .append(encoder.encodeToString(cert.getEncoded()))
          .append("\n-----END CERTIFICATE-----\n");
    }
    Path file = tmpDir.resolve(filename);
    Files.writeString(file, pem.toString(), US_ASCII);
    return file;
  }

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  private static KeyPair generateRsaKeyPair() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048, SECURE_RANDOM);
    return generator.generateKeyPair();
  }

  private static final DateTimeFormatter UTC_TIME_FORMATTER =
      DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(UTC);
  private static final DateTimeFormatter GENERALIZED_TIME_FORMATTER =
      DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(UTC);

  private static Time toAsn1Time(Instant instant) {
    return instant.atOffset(UTC).getYear() >= 2050
        ? new Time(new DERGeneralizedTime(GENERALIZED_TIME_FORMATTER.format(instant)))
        : new Time(new DERUTCTime(UTC_TIME_FORMATTER.format(instant)));
  }

  private static X509Certificate signCert(
      X500Name issuer,
      X500Name subject,
      PublicKey publicKey,
      PrivateKey signingKey,
      boolean isCa,
      @Nullable String dnsSan)
      throws Exception {
    X509v3CertificateBuilder builder =
        new X509v3CertificateBuilder(
            issuer,
            BigInteger.valueOf((SECURE_RANDOM.nextLong() & Long.MAX_VALUE) | 1L),
            toAsn1Time(CERT_VALID_FROM),
            toAsn1Time(CERT_VALID_TO),
            subject,
            SubjectPublicKeyInfo.getInstance(publicKey.getEncoded()));
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));
    if (isCa) {
      builder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
    } else {
      builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
      builder.addExtension(
          Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
      if (dnsSan != null) {
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            new GeneralNames(new GeneralName(GeneralName.dNSName, dnsSan)));
      }
    }
    ContentSigner signer =
        new JcaContentSignerBuilder("SHA256withRSA").setProvider(PROVIDER).build(signingKey);
    return new JcaX509CertificateConverter()
        .setProvider(PROVIDER)
        .getCertificate(builder.build(signer));
  }
}
