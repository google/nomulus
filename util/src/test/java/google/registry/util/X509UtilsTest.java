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

package google.registry.util;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.io.BaseEncoding.base64;
import static com.google.common.io.BaseEncoding.base64Url;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.util.X509Utils.MAX_CERTIFICATE_CHAIN_BYTES;
import static google.registry.util.X509Utils.MAX_CERTIFICATE_CHAIN_LENGTH;
import static google.registry.util.X509Utils.MAX_HOSTNAMES_HEADER_BYTES;
import static google.registry.util.X509Utils.createPkixTrustManager;
import static google.registry.util.X509Utils.extractHostnames;
import static google.registry.util.X509Utils.formatHostnamesForLog;
import static google.registry.util.X509Utils.formatHostnamesHeader;
import static google.registry.util.X509Utils.getCertificateHash;
import static google.registry.util.X509Utils.getDefaultTrustManager;
import static google.registry.util.X509Utils.isValidCertificateHash;
import static google.registry.util.X509Utils.loadCertificateChain;
import static google.registry.util.X509Utils.normalizeCertificateHostname;
import static google.registry.util.X509Utils.parseHostnamesHeader;
import static google.registry.util.X509Utils.sanitizeForLog;
import static google.registry.util.X509Utils.validateCertificateChain;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.time.ZoneOffset.UTC;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.TestLogHandler;
import google.registry.util.X509Utils.CertificateChainValidationResult;
import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import javax.annotation.Nullable;
import javax.net.ssl.X509TrustManager;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERGeneralizedTime;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.DERTaggedObject;
import org.bouncycastle.asn1.DERUTCTime;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CRLDistPoint;
import org.bouncycastle.asn1.x509.DistributionPoint;
import org.bouncycastle.asn1.x509.DistributionPointName;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.GeneralSubtree;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.NameConstraints;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

/** Unit tests for {@link X509Utils}. */
class X509UtilsTest {

  private static final Instant VALID_FROM = Instant.EPOCH;
  private static final Instant VALID_TO = Instant.parse("2100-01-01T00:00:00Z");
  private static final Instant EXPIRED_FROM = Instant.parse("2000-01-01T00:00:00Z");
  private static final Instant EXPIRED_TO = Instant.parse("2000-01-02T00:00:00Z");
  private static final Instant FUTURE_FROM = Instant.parse("2099-01-01T00:00:00Z");
  private static final Instant FUTURE_TO = Instant.parse("2099-01-02T00:00:00Z");

  private static final BouncyCastleProvider PROVIDER = new BouncyCastleProvider();
  private static final AtomicLong SERIAL_NUMBER = new AtomicLong(1);
  private static final DateTimeFormatter UTC_TIME_FORMATTER =
      DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(UTC);
  private static final DateTimeFormatter GENERALIZED_TIME_FORMATTER =
      DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(UTC);

  private static SelfSignedCaCertificate rootCa;
  private static SelfSignedCaCertificate untrustedCa;
  private static X509TrustManager rootTrustManager;
  private static KeyPair leafKeyPair;
  private static KeyPair intermediateKeyPair;
  private static X509Certificate intermediateCa;

  @FunctionalInterface
  private interface CertCustomizer {
    void customize(X509v3CertificateBuilder builder) throws Exception;
  }

  @BeforeAll
  static void setUpSharedFixtures() throws Exception {
    KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA", PROVIDER);
    rsaGen.initialize(2048, new SecureRandom());
    leafKeyPair = rsaGen.generateKeyPair();
    intermediateKeyPair = rsaGen.generateKeyPair();

    rootCa = SelfSignedCaCertificate.create("root-ca.tld", VALID_FROM, VALID_TO);
    untrustedCa = SelfSignedCaCertificate.create("untrusted-ca.tld", VALID_FROM, VALID_TO);
    rootTrustManager = createTrustManager(rootCa.cert());
    intermediateCa =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            intermediateKeyPair.getPublic(),
            new X500Name("CN=intermediate-ca.tld"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true)));
  }

  // Construct ASN.1 Time directly because :runPresubmits bans legacy Date in new files.
  private static Time toAsn1Time(Instant instant) {
    return instant.atOffset(UTC).getYear() >= 2050
        ? new Time(new DERGeneralizedTime(GENERALIZED_TIME_FORMATTER.format(instant)))
        : new Time(new DERUTCTime(UTC_TIME_FORMATTER.format(instant)));
  }

  private static X509TrustManager createTrustManager(X509Certificate... trustedCerts) {
    return createPkixTrustManager(Arrays.asList(trustedCerts));
  }

  private static void assertChainValid(Certificate[] certs, X509TrustManager trustManager) {
    CertificateChainValidationResult result = validateCertificateChain(certs, trustManager);
    assertThat(result.valid()).isTrue();
    assertThat(result.failureReason()).isEmpty();
  }

  private static CertificateChainValidationResult assertChainInvalid(
      @Nullable Certificate[] certs, X509TrustManager trustManager) {
    CertificateChainValidationResult result = validateCertificateChain(certs, trustManager);
    assertThat(result.valid()).isFalse();
    assertThat(result.failureReason()).isPresent();
    assertThat(result.failureReason().get()).isNotEmpty();
    return result;
  }

  private static X509Certificate signCert(
      PrivateKey issuerKey,
      X509Certificate issuerCert,
      PublicKey subjectKey,
      X500Name subjectDn,
      Instant from,
      Instant to,
      @Nullable CertCustomizer customizer)
      throws Exception {
    String sigAlg =
        "EC".equals(issuerKey.getAlgorithm()) ? "SHA256WithECDSA" : "SHA256WithRSAEncryption";
    return signCertWithAlgorithm(
        issuerKey,
        X500Name.getInstance(issuerCert.getSubjectX500Principal().getEncoded()),
        subjectKey,
        subjectDn,
        from,
        to,
        sigAlg,
        customizer);
  }

  private static X509Certificate signCertWithAlgorithm(
      PrivateKey issuerKey,
      X500Name issuerDn,
      PublicKey subjectKey,
      X500Name subjectDn,
      Instant from,
      Instant to,
      String sigAlg,
      @Nullable CertCustomizer customizer)
      throws Exception {
    ContentSigner sigGen = new JcaContentSignerBuilder(sigAlg).build(issuerKey);
    X509v3CertificateBuilder builder =
        new JcaX509v3CertificateBuilder(
            issuerDn,
            BigInteger.valueOf(SERIAL_NUMBER.incrementAndGet()),
            toAsn1Time(from),
            toAsn1Time(to),
            subjectDn,
            subjectKey);
    if (customizer != null) {
      customizer.customize(builder);
    }
    return new JcaX509CertificateConverter()
        .setProvider(PROVIDER)
        .getCertificate(builder.build(sigGen));
  }

  private static X509Certificate signLeaf(SelfSignedCaCertificate ssc, String cn, String... dnsSans)
      throws Exception {
    return signCert(
        ssc.key(),
        ssc.cert(),
        leafKeyPair.getPublic(),
        new X500Name("CN=" + cn),
        VALID_FROM,
        VALID_TO,
        dnsSans.length == 0 ? null : builder -> addDnsSans(builder, dnsSans));
  }

  private static X509Certificate signLeafWithGeneralNames(
      X500Name subjectDn, GeneralName... subjectAltNames) throws Exception {
    return signCert(
        rootCa.key(),
        rootCa.cert(),
        leafKeyPair.getPublic(),
        subjectDn,
        VALID_FROM,
        VALID_TO,
        subjectAltNames.length == 0
            ? null
            : builder ->
                builder.addExtension(
                    Extension.subjectAlternativeName, false, new GeneralNames(subjectAltNames)));
  }

  private static void addDnsSans(X509v3CertificateBuilder builder, String... dnsSans)
      throws Exception {
    GeneralName[] generalNames =
        Arrays.stream(dnsSans)
            .map(san -> new GeneralName(GeneralName.dNSName, san))
            .toArray(GeneralName[]::new);
    builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(generalNames));
  }

  private static void addEku(X509v3CertificateBuilder builder, KeyPurposeId... purposes)
      throws Exception {
    builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(purposes));
  }

  private static X509Certificate signIntermediate(
      PrivateKey issuerKey,
      X509Certificate issuerCert,
      PublicKey subjectKey,
      String cn,
      @Nullable CertCustomizer customizer)
      throws Exception {
    return signCert(
        issuerKey,
        issuerCert,
        subjectKey,
        new X500Name("CN=" + cn),
        VALID_FROM,
        VALID_TO,
        builder -> {
          builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
          if (customizer != null) {
            customizer.customize(builder);
          }
        });
  }

  private static X509Certificate toJdkCertificate(X509Certificate cert) throws Exception {
    return (X509Certificate)
        CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(cert.getEncoded()));
  }

  @Test
  void testCertificateChainValidationResult_validation() {
    assertThat(CertificateChainValidationResult.ok().valid()).isTrue();
    assertThat(CertificateChainValidationResult.ok().failureReason()).isEmpty();
    assertThrows(NullPointerException.class, () -> new CertificateChainValidationResult(null));
    assertThrows(NullPointerException.class, () -> CertificateChainValidationResult.failed(null));
    assertThrows(IllegalArgumentException.class, () -> CertificateChainValidationResult.failed(""));
    assertThrows(
        IllegalArgumentException.class, () -> CertificateChainValidationResult.failed("   "));
  }

  @Test
  void testGetDefaultTrustManager_returnsNonEmptyMemoizedInstance() throws Exception {
    X509TrustManager trustManager = getDefaultTrustManager();
    assertThat(trustManager).isNotNull();
    assertThat(trustManager.getAcceptedIssuers()).isNotEmpty();
    assertThat(getDefaultTrustManager()).isSameInstanceAs(trustManager);
    assertChainInvalid(
        new Certificate[] {signLeaf(untrustedCa, "epp.untrusted.tld")}, trustManager);
  }

  @Test
  void testCreatePkixTrustManager_revocationDisabledEvenWhenSystemPropertyEnabled()
      throws Exception {
    X509Certificate certWithUnreachableCrl =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.crl-dp.example"),
            VALID_FROM,
            VALID_TO,
            builder -> {
              GeneralNames crlUri =
                  new GeneralNames(
                      new GeneralName(
                          GeneralName.uniformResourceIdentifier,
                          "http://127.0.0.1:1/unreachable.crl"));
              CRLDistPoint crlDistPoint =
                  new CRLDistPoint(
                      new DistributionPoint[] {
                        new DistributionPoint(new DistributionPointName(crlUri), null, null)
                      });
              builder.addExtension(Extension.cRLDistributionPoints, false, crlDistPoint);
            });

    String previousCheckRevocation = System.getProperty("com.sun.net.ssl.checkRevocation");
    try {
      System.setProperty("com.sun.net.ssl.checkRevocation", "true");
      X509TrustManager trustManager = createPkixTrustManager(ImmutableList.of(rootCa.cert()));
      assertChainValid(new Certificate[] {certWithUnreachableCrl}, trustManager);
    } finally {
      if (previousCheckRevocation == null) {
        System.clearProperty("com.sun.net.ssl.checkRevocation");
      } else {
        System.setProperty("com.sun.net.ssl.checkRevocation", previousCheckRevocation);
      }
    }
  }

  @Test
  void testValidateCertificateChain_directAndMultiTierChains_succeed() throws Exception {
    X509Certificate directLeaf = signLeaf(rootCa, "epp.direct.example");
    assertChainValid(new Certificate[] {directLeaf}, rootTrustManager);
    assertChainValid(new Certificate[] {directLeaf, rootCa.cert()}, rootTrustManager);
    assertChainValid(new Certificate[] {directLeaf, null}, rootTrustManager);

    // 3-tier chain (including out-of-order and extra unrelated CA).
    X509Certificate threeTierLeaf =
        signCert(
            intermediateKeyPair.getPrivate(),
            intermediateCa,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.three-tier.example"),
            VALID_FROM,
            VALID_TO,
            null);
    assertChainValid(new Certificate[] {threeTierLeaf, intermediateCa}, rootTrustManager);
    assertChainValid(
        new Certificate[] {threeTierLeaf, rootCa.cert(), intermediateCa}, rootTrustManager);
    assertChainValid(
        new Certificate[] {threeTierLeaf, intermediateCa, untrustedCa.cert()}, rootTrustManager);

    // Explicit critical BasicConstraints(cA=false) leaf is accepted (getBasicConstraints() == -1).
    X509Certificate explicitNonCaLeaf =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.nonca.example"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(
                    Extension.basicConstraints, true, new BasicConstraints(false)));
    assertChainValid(new Certificate[] {explicitNonCaLeaf}, rootTrustManager);

    // Exact MAX_CERTIFICATE_CHAIN_LENGTH (10) succeeds.
    Certificate[] exactMaxChain = new Certificate[MAX_CERTIFICATE_CHAIN_LENGTH];
    exactMaxChain[0] = directLeaf;
    Arrays.fill(exactMaxChain, 1, MAX_CERTIFICATE_CHAIN_LENGTH, rootCa.cert());
    assertChainValid(exactMaxChain, rootTrustManager);
  }

  @Test
  void testValidateCertificateChain_ecdsaAndEd25519Chains_succeed() throws Exception {
    KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC", PROVIDER);
    ecGen.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
    SelfSignedCaCertificate ecRootCa =
        SelfSignedCaCertificate.create(
            ecGen.generateKeyPair(), "ec-root-ca.tld", VALID_FROM, VALID_TO);
    KeyPair ecInterKeyPair = ecGen.generateKeyPair();
    X509Certificate ecIntermediateCa =
        signCert(
            ecRootCa.key(),
            ecRootCa.cert(),
            ecInterKeyPair.getPublic(),
            new X500Name("CN=ec-intermediate-ca.tld"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true)));
    X509Certificate ecLeaf =
        signCert(
            ecInterKeyPair.getPrivate(),
            ecIntermediateCa,
            ecGen.generateKeyPair().getPublic(),
            new X500Name("CN=epp.ecdsa.example"),
            VALID_FROM,
            VALID_TO,
            builder -> addDnsSans(builder, "epp.ecdsa.example"));
    assertChainValid(
        new Certificate[] {ecLeaf, ecIntermediateCa}, createTrustManager(ecRootCa.cert()));

    KeyPair ed25519KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    X509Certificate ed25519Leaf =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            ed25519KeyPair.getPublic(),
            new X500Name("CN=epp.ed25519.example"),
            VALID_FROM,
            VALID_TO,
            builder -> {
              builder.addExtension(
                  Extension.extendedKeyUsage,
                  false,
                  new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
              builder.addExtension(
                  Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
            });
    assertChainValid(new Certificate[] {ed25519Leaf}, rootTrustManager);
  }

  @Test
  void testValidateCertificateChain_supportedExtendedKeyUsages_succeed() throws Exception {
    for (ExtendedKeyUsage eku :
        ImmutableList.of(
            new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth),
            new ExtendedKeyUsage(
                new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}),
            new ExtendedKeyUsage(KeyPurposeId.anyExtendedKeyUsage))) {
      X509Certificate leaf =
          signCert(
              rootCa.key(),
              rootCa.cert(),
              leafKeyPair.getPublic(),
              new X500Name("CN=epp.eku.example"),
              VALID_FROM,
              VALID_TO,
              builder -> {
                builder.addExtension(Extension.extendedKeyUsage, false, eku);
                builder.addExtension(
                    Extension.keyUsage,
                    true,
                    new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
              });
      assertChainValid(new Certificate[] {leaf}, rootTrustManager);
    }
  }

  @Test
  void testValidateCertificateChain_alwaysUsesCheckServerTrustedOnly() throws Exception {
    X509Certificate leaf = signLeaf(rootCa, "epp.example");
    X509TrustManager acceptingTm = mock(X509TrustManager.class);
    doNothing().when(acceptingTm).checkServerTrusted(any(X509Certificate[].class), eq("UNKNOWN"));
    assertChainValid(new Certificate[] {leaf}, acceptingTm);
    verify(acceptingTm).checkServerTrusted(any(X509Certificate[].class), eq("UNKNOWN"));
    verify(acceptingTm, never()).checkClientTrusted(any(X509Certificate[].class), eq("UNKNOWN"));

    X509TrustManager rejectingTm = mock(X509TrustManager.class);
    doThrow(new CertificateException("distrusted CA"))
        .when(rejectingTm)
        .checkServerTrusted(any(X509Certificate[].class), eq("UNKNOWN"));
    assertThat(assertChainInvalid(new Certificate[] {leaf}, rejectingTm).failureReason().get())
        .contains("distrusted CA");
    verify(rejectingTm).checkServerTrusted(any(X509Certificate[].class), eq("UNKNOWN"));
    verify(rejectingTm, never()).checkClientTrusted(any(X509Certificate[].class), eq("UNKNOWN"));
  }

  @Test
  void testValidateCertificateChain_missingNonX509OrOversizedChains_rejected() throws Exception {
    X509Certificate directLeaf = signLeaf(rootCa, "epp.direct.example");
    assertThat(assertChainInvalid(null, rootTrustManager).failureReason())
        .hasValue("No peer certificates presented");
    assertThat(assertChainInvalid(new Certificate[0], rootTrustManager).failureReason())
        .hasValue("No peer certificates presented");
    assertThat(assertChainInvalid(new Certificate[] {null}, rootTrustManager).failureReason())
        .hasValue("Leaf certificate is not an X509Certificate");
    assertThat(
            assertChainInvalid(new Certificate[] {mock(Certificate.class)}, rootTrustManager)
                .failureReason())
        .hasValue("Leaf certificate is not an X509Certificate");
    assertThrows(
        NullPointerException.class,
        () -> validateCertificateChain(new Certificate[] {directLeaf}, null));
    assertThrows(NullPointerException.class, () -> validateCertificateChain(null, null));

    // Chain exceeding MAX_CERTIFICATE_CHAIN_LENGTH is rejected before calling trustManager.
    Certificate[] oversizedChain = new Certificate[MAX_CERTIFICATE_CHAIN_LENGTH + 1];
    oversizedChain[0] = directLeaf;
    Arrays.fill(oversizedChain, 1, oversizedChain.length, rootCa.cert());
    X509TrustManager mockTm = mock(X509TrustManager.class);
    assertThat(assertChainInvalid(oversizedChain, mockTm).failureReason())
        .hasValue(
            String.format(
                "Certificate chain length %d exceeds maximum of %d",
                MAX_CERTIFICATE_CHAIN_LENGTH + 1, MAX_CERTIFICATE_CHAIN_LENGTH));
    verify(mockTm, never()).checkServerTrusted(any(), any());
    verify(mockTm, never()).checkClientTrusted(any(), any());
  }

  @Test
  void testValidateCertificateChain_caAsLeafAndUntrustedChains_rejected() throws Exception {
    assertThat(
            assertChainInvalid(new Certificate[] {rootCa.cert()}, rootTrustManager).failureReason())
        .hasValue("Leaf certificate must not be a CA");
    assertThat(
            assertChainInvalid(new Certificate[] {intermediateCa}, rootTrustManager)
                .failureReason())
        .hasValue("Leaf certificate must not be a CA");
    // pathLenConstraint=0 returns getBasicConstraints() == 0 (not > 0); must still be rejected.
    X509Certificate pathLen0Ca =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=pathlen0-ca.tld"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0)));
    assertThat(assertChainInvalid(new Certificate[] {pathLen0Ca}, rootTrustManager).failureReason())
        .hasValue("Leaf certificate must not be a CA");

    // Untrusted CA.
    X509Certificate untrustedLeaf = signLeaf(untrustedCa, "epp.untrusted.example");
    assertThat(
            assertChainInvalid(new Certificate[] {untrustedLeaf}, rootTrustManager)
                .failureReason()
                .get())
        .contains("PKIX path building failed");

    // Missing intermediate CA.
    X509Certificate threeTierLeaf =
        signCert(
            intermediateKeyPair.getPrivate(),
            intermediateCa,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.three-tier.example"),
            VALID_FROM,
            VALID_TO,
            null);
    assertChainInvalid(new Certificate[] {threeTierLeaf}, rootTrustManager);

    // Non-CA leaf acting as an intermediate cannot mint valid child certificates.
    X509Certificate nonCaIntermediate =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            intermediateKeyPair.getPublic(),
            new X500Name("CN=epp.compromised-leaf.example"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(
                    Extension.basicConstraints, true, new BasicConstraints(false)));
    X509Certificate childUnderNonCa =
        signCert(
            intermediateKeyPair.getPrivate(),
            nonCaIntermediate,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.forged-child.example"),
            VALID_FROM,
            VALID_TO,
            null);
    assertChainInvalid(new Certificate[] {childUnderNonCa, nonCaIntermediate}, rootTrustManager);

    // Forged signature (claims rootCa issuer DN, signed with untrustedCa's key).
    X509Certificate forgedSigLeaf =
        signCert(
            untrustedCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.forged.example"),
            VALID_FROM,
            VALID_TO,
            null);
    assertChainInvalid(new Certificate[] {forgedSigLeaf}, rootTrustManager);
  }

  @Test
  void testValidateCertificateChain_expiredAndNotYetValid_rejected() throws Exception {
    X509Certificate expiredLeaf =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.expired.example"),
            EXPIRED_FROM,
            EXPIRED_TO,
            null);
    assertThat(
            assertChainInvalid(new Certificate[] {expiredLeaf}, rootTrustManager)
                .failureReason()
                .get())
        .contains("CertificateExpiredException:");

    X509Certificate notYetValidLeaf =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.future.example"),
            FUTURE_FROM,
            FUTURE_TO,
            null);
    assertThat(
            assertChainInvalid(new Certificate[] {notYetValidLeaf}, rootTrustManager)
                .failureReason()
                .get())
        .contains("CertificateNotYetValidException:");

    // Expired/future leaf pinned directly as a trust anchor (0-length PKIX path) must still fail
    // via our explicit leafCert.checkValidity() check.
    assertThat(
            assertChainInvalid(new Certificate[] {expiredLeaf}, createTrustManager(expiredLeaf))
                .failureReason()
                .get())
        .contains("CertificateExpiredException:");
    assertThat(
            assertChainInvalid(
                    new Certificate[] {notYetValidLeaf}, createTrustManager(notYetValidLeaf))
                .failureReason()
                .get())
        .contains("CertificateNotYetValidException:");

    // Expired intermediate CA with a valid leaf.
    X509Certificate expiredIntermediate =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            intermediateKeyPair.getPublic(),
            new X500Name("CN=expired-intermediate.tld"),
            EXPIRED_FROM,
            EXPIRED_TO,
            builder ->
                builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true)));
    X509Certificate leafUnderExpiredInter =
        signCert(
            intermediateKeyPair.getPrivate(),
            expiredIntermediate,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.expired-inter.example"),
            VALID_FROM,
            VALID_TO,
            null);
    assertChainInvalid(
        new Certificate[] {leafUnderExpiredInter, expiredIntermediate}, rootTrustManager);
  }

  @Test
  void testValidateCertificateChain_disallowedEkuAndKeyUsage_rejected() throws Exception {
    for (KeyPurposeId disallowedPurpose :
        ImmutableList.of(KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_codeSigning)) {
      X509Certificate leaf =
          signCert(
              rootCa.key(),
              rootCa.cert(),
              leafKeyPair.getPublic(),
              new X500Name("CN=epp.disallowed-eku.example"),
              VALID_FROM,
              VALID_TO,
              builder ->
                  builder.addExtension(
                      Extension.extendedKeyUsage, false, new ExtendedKeyUsage(disallowedPurpose)));
      CertificateChainValidationResult result =
          assertChainInvalid(new Certificate[] {leaf}, rootTrustManager);
      assertThat(result.failureReason().get()).contains("Extended key usage");
    }

    // Malformed EKU extension fails closed.
    X509Certificate malformedEkuLeaf =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.malformed-eku.example"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(Extension.extendedKeyUsage, false, new byte[] {1, 2, 3}));
    assertChainInvalid(new Certificate[] {malformedEkuLeaf}, rootTrustManager);

    // Leaf missing digitalSignature KeyUsage (including keyEncipherment-only under "UNKNOWN") is
    // rejected.
    for (int disallowedKu : ImmutableList.of(KeyUsage.cRLSign, KeyUsage.keyEncipherment)) {
      X509Certificate badKuLeaf =
          signCert(
              rootCa.key(),
              rootCa.cert(),
              leafKeyPair.getPublic(),
              new X500Name("CN=epp.badku.example"),
              VALID_FROM,
              VALID_TO,
              builder -> {
                builder.addExtension(
                    Extension.extendedKeyUsage,
                    false,
                    new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
                builder.addExtension(Extension.keyUsage, true, new KeyUsage(disallowedKu));
              });
      assertChainInvalid(new Certificate[] {badKuLeaf}, rootTrustManager);
    }
  }

  @Test
  void testValidateCertificateChain_runtimeExceptions_failClosedWithoutThrowing() throws Exception {
    // LazyX509Certificate-style RuntimeException on leaf inspection fails closed.
    X509Certificate brokenLeaf = mock(X509Certificate.class);
    when(brokenLeaf.getBasicConstraints())
        .thenThrow(new IllegalStateException(new CertificateException("malformed DER")));
    assertThat(
            assertChainInvalid(new Certificate[] {brokenLeaf}, rootTrustManager)
                .failureReason()
                .get())
        .contains("IllegalStateException");

    // TrustManager RuntimeException, plus null/blank toString() fallback to class name.
    X509Certificate directLeaf = signLeaf(rootCa, "epp.runtime.example");
    X509TrustManager providerExceptionTm = mock(X509TrustManager.class);
    doThrow(new ProviderException("provider failure"))
        .when(providerExceptionTm)
        .checkServerTrusted(any(X509Certificate[].class), eq("UNKNOWN"));
    assertThat(
            assertChainInvalid(new Certificate[] {directLeaf}, providerExceptionTm)
                .failureReason()
                .get())
        .contains("provider failure");

    RuntimeException blankToString =
        new RuntimeException() {
          @Override
          @SuppressWarnings("OverrideThrowableToString")
          public String toString() {
            return "   ";
          }
        };
    RuntimeException nullToString =
        new RuntimeException() {
          @Override
          @SuppressWarnings({"OverrideThrowableToString", "ToStringReturnsNull"})
          public String toString() {
            return null;
          }
        };
    for (RuntimeException ex : ImmutableList.of(blankToString, nullToString)) {
      X509TrustManager tm = mock(X509TrustManager.class);
      doThrow(ex).when(tm).checkServerTrusted(any(X509Certificate[].class), eq("UNKNOWN"));
      assertThat(assertChainInvalid(new Certificate[] {directLeaf}, tm).failureReason())
          .hasValue(ex.getClass().getName());
    }
  }

  @Test
  void testExtractHostnames_dnsSansCanonicalization() throws Exception {
    // Mixed case, duplicates, punycode, rejected trailing dots, and excluded wildcards.
    X509Certificate dnsSanCert =
        signLeaf(
            rootCa,
            "Ignored.CN.Example",
            "EPP1.Example.TLD.",
            "epp.trailing-only.example.",
            "EPP1.Example.TLD",
            "epp1.example.tld",
            "XN--Q9JYB4C.Example.COM",
            "*.Example.COM",
            "*.Sub.Example.COM");
    assertThat(extractHostnames(dnsSanCert))
        .containsExactly("epp1.example.tld", "xn--q9jyb4c.example.com")
        .inOrder();
    assertThat(extractHostnames(toJdkCertificate(dnsSanCert)))
        .containsExactly("epp1.example.tld", "xn--q9jyb4c.example.com")
        .inOrder();

    // Non-DNS SAN types (IP, email, URI) are ignored while DNS SANs are kept.
    X509Certificate mixedSanTypesCert =
        signLeafWithGeneralNames(
            new X500Name("CN=ignored.cn.example"),
            new GeneralName(GeneralName.iPAddress, "192.0.2.1"),
            new GeneralName(GeneralName.rfc822Name, "ops@example.tld"),
            new GeneralName(GeneralName.uniformResourceIdentifier, "https://epp.example.tld"),
            new GeneralName(GeneralName.dNSName, "epp.mixed-types.example"));
    assertThat(extractHostnames(mixedSanTypesCert)).containsExactly("epp.mixed-types.example");
    assertThat(extractHostnames(toJdkCertificate(mixedSanTypesCert)))
        .containsExactly("epp.mixed-types.example");

    // Malformed SAN list entries (null, short list, non-String value) are skipped.
    X509Certificate certWithMalformedSanEntries = mock(X509Certificate.class);
    List<List<?>> mixedMalformedSans =
        Arrays.asList(
            null,
            ImmutableList.of(GeneralName.dNSName),
            ImmutableList.of(GeneralName.dNSName, new byte[] {1, 2, 3}),
            ImmutableList.of(GeneralName.dNSName, "valid.example.tld"));
    when(certWithMalformedSanEntries.getSubjectAlternativeNames()).thenReturn(mixedMalformedSans);
    assertThat(extractHostnames(certWithMalformedSanEntries)).containsExactly("valid.example.tld");

    // RFC 5280 section 4.1.2.6: empty Subject DN with critical SAN validates and extracts cleanly.
    X509Certificate emptySubjectCert =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name(""),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(
                    Extension.subjectAlternativeName,
                    true,
                    new GeneralNames(
                        new GeneralName(GeneralName.dNSName, "epp.empty-subject.example"))));
    assertChainValid(new Certificate[] {emptySubjectCert}, rootTrustManager);
    assertThat(extractHostnames(emptySubjectCert)).containsExactly("epp.empty-subject.example");
  }

  @Test
  void testValidateCertificateChain_nameConstraints_enforcedAndCnCannotBypass() throws Exception {
    X509Certificate constrainedIntermediate =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            intermediateKeyPair.getPublic(),
            new X500Name("CN=constrained-intermediate.tld"),
            VALID_FROM,
            VALID_TO,
            builder -> {
              builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
              builder.addExtension(
                  Extension.nameConstraints,
                  true,
                  new NameConstraints(
                      new GeneralSubtree[] {
                        new GeneralSubtree(new GeneralName(GeneralName.dNSName, ".allowed.example"))
                      },
                      null));
            });

    // Permitted DNS SAN succeeds and extracts cleanly.
    X509Certificate permittedLeaf =
        signCert(
            intermediateKeyPair.getPrivate(),
            constrainedIntermediate,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.allowed.example"),
            VALID_FROM,
            VALID_TO,
            builder -> addDnsSans(builder, "epp.allowed.example"));
    assertChainValid(new Certificate[] {permittedLeaf, constrainedIntermediate}, rootTrustManager);
    assertThat(extractHostnames(permittedLeaf)).containsExactly("epp.allowed.example");

    // Disallowed DNS SAN (including trailing-dot variant) is rejected by PKIX NameConstraints.
    for (String disallowedSan : ImmutableList.of("epp.victim.example", "epp.victim.example.")) {
      X509Certificate disallowedSanLeaf =
          signCert(
              intermediateKeyPair.getPrivate(),
              constrainedIntermediate,
              leafKeyPair.getPublic(),
              new X500Name("CN=ok.allowed.example"),
              VALID_FROM,
              VALID_TO,
              builder -> addDnsSans(builder, disallowedSan));
      assertChainInvalid(
          new Certificate[] {disallowedSanLeaf, constrainedIntermediate}, rootTrustManager);
    }

    // Without a SAN extension, CN-only bypass payloads (trailing dot, multi-CN with permitted or
    // display-string last CN, and Unicode IDN CN) never yield extracted hostnames.
    ImmutableList<X500Name> cnBypassSubjects =
        ImmutableList.of(
            new X500Name("CN=epp.victim.example."),
            new X500Name("CN=epp.victim.example,CN=ok.allowed.example"),
            new X500Name("CN=epp.victim.example,CN=Acme Corp"),
            new X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "epp.みんな").build());
    for (X500Name subject : cnBypassSubjects) {
      X509Certificate cnOnlyLeaf =
          signCert(
              intermediateKeyPair.getPrivate(),
              constrainedIntermediate,
              leafKeyPair.getPublic(),
              subject,
              VALID_FROM,
              VALID_TO,
              null);
      assertThat(extractHostnames(cnOnlyLeaf)).isEmpty();
      assertThat(extractHostnames(toJdkCertificate(cnOnlyLeaf))).isEmpty();
    }
  }

  @Test
  void testExtractHostnames_ignoresSubjectCnAndEmptyOrMalformedSans() throws Exception {
    // Per RFC 9525 section 6.2, Subject CN is never used even when no SAN extension is present.
    X509Certificate cnOnlyCert = signLeafWithGeneralNames(new X500Name("CN=EPP.Fallback.Example."));
    assertThat(extractHostnames(cnOnlyCert)).isEmpty();
    assertThat(extractHostnames(toJdkCertificate(cnOnlyCert))).isEmpty();

    // Non-DNS SANs and rejected wildcard SANs return empty without falling back to Subject CN.
    assertThat(
            extractHostnames(
                signLeafWithGeneralNames(
                    new X500Name("CN=fallback.example.tld"),
                    new GeneralName(GeneralName.iPAddress, "192.0.2.1"))))
        .isEmpty();
    assertThat(
            extractHostnames(
                signLeafWithGeneralNames(
                    new X500Name("CN=fallback.example.tld"),
                    new GeneralName(GeneralName.dNSName, "*.com"))))
        .isEmpty();

    // Degenerate empty-SEQUENCE SAN extension returns empty (both BC and JDK).
    X509Certificate emptySanSequenceCert =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=fallback.example.tld"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(Extension.subjectAlternativeName, false, new DERSequence()));
    assertThat(extractHostnames(emptySanSequenceCert)).isEmpty();
    assertThat(extractHostnames(toJdkCertificate(emptySanSequenceCert))).isEmpty();

    // Malformed SAN extension fails closed (both BC and JDK).
    X509Certificate malformedSanCert =
        signCert(
            rootCa.key(),
            rootCa.cert(),
            leafKeyPair.getPublic(),
            new X500Name("CN=fallback.example.tld"),
            VALID_FROM,
            VALID_TO,
            builder ->
                builder.addExtension(
                    Extension.subjectAlternativeName, false, new byte[] {0x01, 0x02, 0x03}));
    assertThrows(CertificateParsingException.class, malformedSanCert::getSubjectAlternativeNames);
    assertThat(extractHostnames(malformedSanCert)).isEmpty();
    assertThat(extractHostnames(toJdkCertificate(malformedSanCert))).isEmpty();
  }

  @Test
  void testExtractHostnames_rejectsWildcardsAndInvalidNames() throws Exception {
    ImmutableList<String> rejectedNames =
        ImmutableList.of(
            "",
            "   ",
            "localhost",
            "_epp.example.tld",
            "*.example.com",
            "*.sub.example.com",
            "*.com",
            "192.0.2.1",
            "a.example,b.example",
            "evil.example\r\nX-Injected: 1",
            "epp.example.tld\0.evil.com");
    for (String rejectedSan : rejectedNames) {
      X509Certificate invalidDnsSanCert =
          signLeaf(rootCa, "ignored.example", rejectedSan, "valid.example.tld");
      assertThat(extractHostnames(invalidDnsSanCert)).containsExactly("valid.example.tld");
    }
  }

  @Test
  void testExtractHostnames_handlesNullAndRuntimeExceptions() throws Exception {
    assertThrows(NullPointerException.class, () -> extractHostnames(null));
    assertThat(extractHostnames(signLeafWithGeneralNames(new X500Name("O=Example")))).isEmpty();

    X509Certificate emptySanCollectionCert = mock(X509Certificate.class);
    when(emptySanCollectionCert.getSubjectAlternativeNames()).thenReturn(ImmutableList.of());
    assertThat(extractHostnames(emptySanCollectionCert)).isEmpty();

    X509Certificate throwingSanCert = mock(X509Certificate.class);
    when(throwingSanCert.getSubjectAlternativeNames())
        .thenThrow(new IllegalStateException("malformed DER"));
    assertThat(extractHostnames(throwingSanCert)).isEmpty();
  }

  @Test
  void testValidateCertificateChain_excludedSubtrees_trailingDotAndNonAsciiRejected()
      throws Exception {
    for (String excludedSubtree : ImmutableList.of("victim.example", ".victim.example")) {
      X509Certificate excludedIntermediate =
          signIntermediate(
              rootCa.key(),
              rootCa.cert(),
              intermediateKeyPair.getPublic(),
              "excluded-intermediate.tld",
              builder ->
                  builder.addExtension(
                      Extension.nameConstraints,
                      true,
                      new NameConstraints(
                          null,
                          new GeneralSubtree[] {
                            new GeneralSubtree(
                                new GeneralName(GeneralName.dNSName, excludedSubtree))
                          })));

      String excludedHostname =
          excludedSubtree.startsWith(".") ? "epp" + excludedSubtree : excludedSubtree;
      X509Certificate plainExcludedLeaf =
          signCert(
              intermediateKeyPair.getPrivate(),
              excludedIntermediate,
              leafKeyPair.getPublic(),
              new X500Name("CN=" + excludedHostname),
              VALID_FROM,
              VALID_TO,
              builder -> addDnsSans(builder, excludedHostname));
      assertChainInvalid(
          new Certificate[] {plainExcludedLeaf, excludedIntermediate}, rootTrustManager);

      // Trailing-dot SANs may slip past OpenJDK's excludedSubtrees check, so extractHostnames()
      // must reject them on both BouncyCastle and JDK X509Certificate instances.
      X509Certificate trailingDotLeaf =
          signCert(
              intermediateKeyPair.getPrivate(),
              excludedIntermediate,
              leafKeyPair.getPublic(),
              new X500Name("CN=ignored.example"),
              VALID_FROM,
              VALID_TO,
              builder -> addDnsSans(builder, excludedHostname + "."));
      assertThat(extractHostnames(trailingDotLeaf)).isEmpty();
      assertThat(extractHostnames(toJdkCertificate(trailingDotLeaf))).isEmpty();
    }

    // Raw non-ASCII DER dNSName bytes (0xDF -> 'ß', 0xFC -> 'ü') decode differently in OpenJDK vs
    // BouncyCastle and must be rejected by extractHostnames() on both providers.
    for (byte[] rawNonAsciiDnsBytes :
        ImmutableList.of(
            "stra\u00dfe.example".getBytes(ISO_8859_1),
            "b\u00fccher.example".getBytes(ISO_8859_1))) {
      DERSequence rawSanExtension =
          new DERSequence(
              new DERTaggedObject(
                  false, GeneralName.dNSName, new DEROctetString(rawNonAsciiDnsBytes)));
      X509Certificate nonAsciiSanLeaf =
          signCert(
              rootCa.key(),
              rootCa.cert(),
              leafKeyPair.getPublic(),
              new X500Name("CN=ignored.example"),
              VALID_FROM,
              VALID_TO,
              builder ->
                  builder.addExtension(
                      Extension.subjectAlternativeName, false, rawSanExtension.getEncoded()));
      assertThat(extractHostnames(nonAsciiSanLeaf)).isEmpty();
      assertThat(extractHostnames(toJdkCertificate(nonAsciiSanLeaf))).isEmpty();
    }
  }

  @Test
  void testValidateCertificateChain_intermediateAndLeafEkuPolicy() throws Exception {
    KeyPurposeId msSgc =
        KeyPurposeId.getInstance(new ASN1ObjectIdentifier("1.3.6.1.4.1.311.10.3.3"));
    KeyPurposeId nsSgc =
        KeyPurposeId.getInstance(new ASN1ObjectIdentifier("2.16.840.1.113730.4.1"));

    // Legacy MS_SGC / NS_SGC-only leaves are rejected.
    for (KeyPurposeId legacySgc : ImmutableList.of(msSgc, nsSgc)) {
      X509Certificate legacyLeaf =
          signCert(
              rootCa.key(),
              rootCa.cert(),
              leafKeyPair.getPublic(),
              new X500Name("CN=epp.legacy-sgc.example"),
              VALID_FROM,
              VALID_TO,
              builder -> addEku(builder, legacySgc));
      assertChainInvalid(new Certificate[] {legacyLeaf}, rootTrustManager);
    }

    // Non-TLS, empty-EKU, and MS_SGC-only intermediates are rejected in both ordered and unordered
    // chains even when the leaf itself has serverAuth EKU.
    ImmutableList<CertCustomizer> disallowedInterCustomizers =
        ImmutableList.of(
            b -> addEku(b, KeyPurposeId.id_kp_emailProtection),
            b -> addEku(b, KeyPurposeId.id_kp_codeSigning),
            b -> addEku(b, KeyPurposeId.id_kp_clientAuth),
            b -> addEku(b, KeyPurposeId.id_kp_timeStamping),
            b -> addEku(b, KeyPurposeId.id_kp_OCSPSigning),
            b -> b.addExtension(Extension.extendedKeyUsage, false, new DERSequence()),
            b -> addEku(b, msSgc));

    for (CertCustomizer ekuCustomizer : disallowedInterCustomizers) {
      X509Certificate disallowedInter =
          signIntermediate(
              rootCa.key(),
              rootCa.cert(),
              intermediateKeyPair.getPublic(),
              "disallowed-eku-inter.tld",
              ekuCustomizer);
      X509Certificate leaf =
          signCert(
              intermediateKeyPair.getPrivate(),
              disallowedInter,
              leafKeyPair.getPublic(),
              new X500Name("CN=epp.victim.example"),
              VALID_FROM,
              VALID_TO,
              b -> addEku(b, KeyPurposeId.id_kp_serverAuth));
      assertChainInvalid(new Certificate[] {leaf, disallowedInter}, rootTrustManager);
      assertChainInvalid(
          new Certificate[] {leaf, rootCa.cert(), disallowedInter}, rootTrustManager);
    }

    // Allowed intermediate EKUs: serverAuth, dual-EKU, anyExtendedKeyUsage, and absent EKU.
    ImmutableList<CertCustomizer> allowedInterCustomizers =
        ImmutableList.of(
            b -> addEku(b, KeyPurposeId.id_kp_serverAuth),
            b -> addEku(b, KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth),
            b -> addEku(b, KeyPurposeId.anyExtendedKeyUsage),
            b -> {});

    for (CertCustomizer ekuCustomizer : allowedInterCustomizers) {
      X509Certificate allowedInter =
          signIntermediate(
              rootCa.key(),
              rootCa.cert(),
              intermediateKeyPair.getPublic(),
              "allowed-eku-inter.tld",
              ekuCustomizer);
      X509Certificate leaf =
          signCert(
              intermediateKeyPair.getPrivate(),
              allowedInter,
              leafKeyPair.getPublic(),
              new X500Name("CN=epp.allowed.example"),
              VALID_FROM,
              VALID_TO,
              b -> addEku(b, KeyPurposeId.id_kp_serverAuth));
      assertChainValid(new Certificate[] {leaf, allowedInter}, rootTrustManager);
    }

    // Cross-signed fallback: [leaf, emailProtectionInter, serverAuthInter] succeeds via the valid
    // serverAuth intermediate when both share the same Subject DN and key pair.
    X509Certificate emailProtectionInter =
        signIntermediate(
            rootCa.key(),
            rootCa.cert(),
            intermediateKeyPair.getPublic(),
            "cross-signed-inter.tld",
            b -> addEku(b, KeyPurposeId.id_kp_emailProtection));
    X509Certificate serverAuthInter =
        signIntermediate(
            rootCa.key(),
            rootCa.cert(),
            intermediateKeyPair.getPublic(),
            "cross-signed-inter.tld",
            b -> addEku(b, KeyPurposeId.id_kp_serverAuth));
    X509Certificate crossSignedLeaf =
        signCert(
            intermediateKeyPair.getPrivate(),
            emailProtectionInter,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.cross-signed.example"),
            VALID_FROM,
            VALID_TO,
            b -> addEku(b, KeyPurposeId.id_kp_serverAuth));
    assertChainInvalid(new Certificate[] {crossSignedLeaf, emailProtectionInter}, rootTrustManager);
    assertChainValid(
        new Certificate[] {crossSignedLeaf, emailProtectionInter, serverAuthInter},
        rootTrustManager);
  }

  @Test
  void testValidateCertificateChain_sha1LeafAndIntermediateRejectedUnderSha1Root()
      throws Exception {
    KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA", PROVIDER);
    rsaGen.initialize(2048, new SecureRandom());
    KeyPair sha1RootKeyPair = rsaGen.generateKeyPair();
    X500Name sha1RootDn = new X500Name("CN=sha1-root.tld");
    X509Certificate sha1RootCert =
        signCertWithAlgorithm(
            sha1RootKeyPair.getPrivate(),
            sha1RootDn,
            sha1RootKeyPair.getPublic(),
            sha1RootDn,
            VALID_FROM,
            VALID_TO,
            "SHA1WithRSAEncryption",
            b -> b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true)));
    X509TrustManager sha1RootTm = createTrustManager(sha1RootCert);

    // SHA-256 leaf under a self-signed SHA-1 root succeeds; SHA-1 leaf and intermediate fail.
    X509Certificate sha256Leaf =
        signCertWithAlgorithm(
            sha1RootKeyPair.getPrivate(),
            sha1RootDn,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.sha256-leaf.example"),
            VALID_FROM,
            VALID_TO,
            "SHA256WithRSAEncryption",
            null);
    assertChainValid(new Certificate[] {sha256Leaf}, sha1RootTm);

    X509Certificate sha1Leaf =
        signCertWithAlgorithm(
            sha1RootKeyPair.getPrivate(),
            sha1RootDn,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.sha1-leaf.example"),
            VALID_FROM,
            VALID_TO,
            "SHA1WithRSAEncryption",
            null);
    assertChainInvalid(new Certificate[] {sha1Leaf}, sha1RootTm);

    X509Certificate sha1Inter =
        signCertWithAlgorithm(
            sha1RootKeyPair.getPrivate(),
            sha1RootDn,
            intermediateKeyPair.getPublic(),
            new X500Name("CN=sha1-inter.tld"),
            VALID_FROM,
            VALID_TO,
            "SHA1WithRSAEncryption",
            b -> b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true)));
    X509Certificate sha256LeafUnderSha1Inter =
        signCertWithAlgorithm(
            intermediateKeyPair.getPrivate(),
            new X500Name("CN=sha1-inter.tld"),
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.sha1-inter-leaf.example"),
            VALID_FROM,
            VALID_TO,
            "SHA256WithRSAEncryption",
            null);
    assertChainInvalid(new Certificate[] {sha256LeafUnderSha1Inter, sha1Inter}, sha1RootTm);
  }

  @Test
  void testValidateCertificateChain_chainBytesCapMaterializationAndMaxPathLength()
      throws Exception {
    // Chain exceeding MAX_CERTIFICATE_CHAIN_BYTES is rejected before calling trustManager.
    X509Certificate directLeaf = signLeaf(rootCa, "epp.size-test.example");
    X509Certificate oversizedInter = mock(X509Certificate.class);
    when(oversizedInter.getEncoded()).thenReturn(new byte[MAX_CERTIFICATE_CHAIN_BYTES]);
    X509TrustManager mockTm = mock(X509TrustManager.class);
    CertificateChainValidationResult oversizedResult =
        assertChainInvalid(new Certificate[] {directLeaf, oversizedInter}, mockTm);
    assertThat(oversizedResult.failureReason().get())
        .contains(
            String.format(
                "Certificate chain size exceeds maximum of %d bytes", MAX_CERTIFICATE_CHAIN_BYTES));
    verify(mockTm, never()).checkServerTrusted(any(), any());

    // Wrapped/delegating X509Certificate (simulating Netty's LazyX509Certificate) is materialized
    // once before checkServerTrusted() and succeeds for valid DER.
    X509Certificate wrappedLeaf = mock(X509Certificate.class);
    when(wrappedLeaf.getEncoded()).thenReturn(directLeaf.getEncoded());
    assertChainValid(new Certificate[] {wrappedLeaf}, rootTrustManager);

    X509TrustManager capturingTm = mock(X509TrustManager.class);
    ArgumentCaptor<X509Certificate[]> chainCaptor =
        ArgumentCaptor.forClass(X509Certificate[].class);
    assertChainValid(new Certificate[] {wrappedLeaf}, capturingTm);
    verify(capturingTm).checkServerTrusted(chainCaptor.capture(), eq("UNKNOWN"));
    assertThat(chainCaptor.getValue()[0]).isNotSameInstanceAs(wrappedLeaf);
    assertThat(chainCaptor.getValue()[0].getEncoded()).isEqualTo(directLeaf.getEncoded());

    // Malformed DER on a wrapped cert fails closed before calling trustManager.
    X509Certificate malformedWrappedLeaf = mock(X509Certificate.class);
    when(malformedWrappedLeaf.getEncoded()).thenReturn(new byte[] {0x30, 0x01, 0x02});
    assertChainInvalid(new Certificate[] {malformedWrappedLeaf}, mockTm);
    verify(mockTm, never()).checkServerTrusted(any(), any());

    // 5-certificate chain (Root -> I1 -> I2 -> I3 -> Leaf) succeeds under maxPathLength = 3;
    // unordered 6-certificate chain (4 intermediates) enters SunCertPathBuilder and is rejected.
    KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA", PROVIDER);
    rsaGen.initialize(2048, new SecureRandom());
    KeyPair i1Key = rsaGen.generateKeyPair();
    KeyPair i2Key = rsaGen.generateKeyPair();
    KeyPair i3Key = rsaGen.generateKeyPair();
    KeyPair i4Key = rsaGen.generateKeyPair();
    X509Certificate i1 =
        signIntermediate(rootCa.key(), rootCa.cert(), i1Key.getPublic(), "inter-1.tld", null);
    X509Certificate i2 =
        signIntermediate(i1Key.getPrivate(), i1, i2Key.getPublic(), "inter-2.tld", null);
    X509Certificate i3 =
        signIntermediate(i2Key.getPrivate(), i2, i3Key.getPublic(), "inter-3.tld", null);
    X509Certificate leaf5 =
        signCert(
            i3Key.getPrivate(),
            i3,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.five-tier.example"),
            VALID_FROM,
            VALID_TO,
            null);
    assertChainValid(new Certificate[] {leaf5, i3, i2, i1}, rootTrustManager);
    assertChainValid(new Certificate[] {leaf5, i1, i3, i2}, rootTrustManager);

    X509Certificate i4 =
        signIntermediate(i3Key.getPrivate(), i3, i4Key.getPublic(), "inter-4.tld", null);
    X509Certificate leaf6 =
        signCert(
            i4Key.getPrivate(),
            i4,
            leafKeyPair.getPublic(),
            new X500Name("CN=epp.six-tier.example"),
            VALID_FROM,
            VALID_TO,
            null);
    assertChainInvalid(new Certificate[] {leaf6, i1, i4, i2, i3}, rootTrustManager);
  }

  @Test
  void testFormatHostnamesHeader_nullEmptyAndBasicFormatting() {
    assertThat(formatHostnamesHeader(null, "cert-hash")).isEmpty();
    assertThat(formatHostnamesHeader(ImmutableList.of(), "cert-hash")).isEmpty();
    assertThat(formatHostnamesHeader(ImmutableList.of(""), "cert-hash")).isEmpty();
    assertThat(
            formatHostnamesHeader(
                ImmutableList.of(
                    "bad,comma.example",
                    "bad\r\nheader.example",
                    "bad\u00e9.example",
                    "epp.example.tld"),
                "cert-hash"))
        .hasValue("epp.example.tld");
    assertThat(formatHostnamesHeader(ImmutableList.of("epp.example.tld"), "cert-hash"))
        .hasValue("epp.example.tld");
    assertThat(
            formatHostnamesHeader(
                ImmutableList.of("epp1.example.tld", "epp2.example.tld"), "cert-hash"))
        .hasValue("epp1.example.tld,epp2.example.tld");
  }

  @Test
  void testFormatHostnamesHeader_exactBoundariesAndTruncation() {
    // Exact MAX_HOSTNAMES_HEADER_BYTES (4096) fits without truncation.
    // 127 * 31 + 32 + 127 commas = 4096 bytes.
    ImmutableList<String> exactMaxHostnames =
        IntStream.range(0, 128)
            .mapToObj(
                i ->
                    i == 127
                        ? String.format("epp-host-%03d.reg-last.example.tl", i)
                        : String.format("epp-host-%03d.reg-pad.example.tl", i))
            .collect(toImmutableList());
    String exactFormatted = formatHostnamesHeader(exactMaxHostnames, "cert-hash").orElseThrow();
    assertThat(exactFormatted).hasLength(MAX_HOSTNAMES_HEADER_BYTES);

    // Comma right at index 4096 truncates cleanly to the exact 4096-byte prefix.
    ImmutableList<String> commaAtLimit =
        ImmutableList.<String>builder().addAll(exactMaxHostnames).add("x.tld").build();
    assertThat(formatHostnamesHeader(commaAtLimit, "cert-hash")).hasValue(exactFormatted);

    // Mid-hostname overflow drops the overflowing hostname and stops in prefix order.
    ImmutableList<String> prefixWithMidOverflow =
        ImmutableList.<String>builder()
            .addAll(exactMaxHostnames.subList(0, 127))
            .add("epp-host-127.reg-last.example.tld") // 33 bytes -> total 4097
            .add("a.tl")
            .build();
    assertThat(formatHostnamesHeader(prefixWithMidOverflow, "cert-hash"))
        .hasValue(String.join(",", exactMaxHostnames.subList(0, 127)));

    // Entry exceeding MAX_HOSTNAMES_HEADER_BYTES (or empty first entry before overflow) returns
    // empty rather than an empty string; empty middle entry produces no trailing comma.
    assertThat(
            formatHostnamesHeader(
                ImmutableList.of("a".repeat(MAX_HOSTNAMES_HEADER_BYTES + 1), "b.tld"), "cert-hash"))
        .isEmpty();
    assertThat(
            formatHostnamesHeader(
                ImmutableList.of("", "a".repeat(MAX_HOSTNAMES_HEADER_BYTES + 1)), "cert-hash"))
        .isEmpty();
    assertThat(
            formatHostnamesHeader(
                ImmutableList.of("a.example.tld", "", "b".repeat(MAX_HOSTNAMES_HEADER_BYTES)),
                "cert-hash"))
        .hasValue("a.example.tld");

    // Realistic oversized multi-SAN UCC cert (300 hostnames) is capped cleanly at <= 4096 bytes.
    ImmutableList<String> oversizedHostnames =
        IntStream.range(0, 300)
            .mapToObj(i -> String.format("epp-host-%03d.registrar.example.tld", i))
            .collect(toImmutableList());
    String formatted = formatHostnamesHeader(oversizedHostnames, "cert-hash").orElseThrow();
    assertThat(formatted.length()).isAtMost(MAX_HOSTNAMES_HEADER_BYTES);
    List<String> included = Splitter.on(',').splitToList(formatted);
    assertThat(included).hasSize(117);
    assertThat(included).isEqualTo(oversizedHostnames.subList(0, included.size()));
    assertThat(formatted.length() + 1 + oversizedHostnames.get(included.size()).length())
        .isGreaterThan(MAX_HOSTNAMES_HEADER_BYTES);
  }

  @Test
  void testFormatHostnamesHeader_truncationAndOmissionLogCertHash() {
    Logger logger = Logger.getLogger(X509Utils.class.getName());
    TestLogHandler logHandler = new TestLogHandler();
    logger.addHandler(logHandler);
    try {
      ImmutableList<String> oversized =
          IntStream.range(0, 150)
              .mapToObj(i -> String.format("epp-host-%03d.registrar.example.tld", i))
              .collect(toImmutableList());

      String formatted = formatHostnamesHeader(oversized, "abc123hash").orElseThrow();
      assertThat(formatHostnamesHeader(oversized, null)).hasValue(formatted);
      assertThat(
              formatHostnamesHeader(
                  ImmutableList.of("a".repeat(MAX_HOSTNAMES_HEADER_BYTES + 1)), "abc123hash"))
          .isEmpty();

      ImmutableList<LogRecord> warnings =
          logHandler.getStoredLogRecords().stream()
              .filter(record -> record.getLevel().equals(Level.WARNING))
              .collect(toImmutableList());
      assertThat(warnings).hasSize(3);
      assertThat(warnings.get(0).getMessage())
          .isEqualTo(
              String.format(
                  "Client certificate (hash=abc123hash) truncated X-SSL-Certificate-Hostnames"
                      + " header: kept 117 of 150 hostnames (%d bytes, limit 4096 bytes).",
                  formatted.length()));
      assertThat(warnings.get(1).getMessage())
          .isEqualTo(
              String.format(
                  "Client certificate (hash=unknown) truncated X-SSL-Certificate-Hostnames"
                      + " header: kept 117 of 150 hostnames (%d bytes, limit 4096 bytes).",
                  formatted.length()));
      assertThat(warnings.get(2).getMessage())
          .isEqualTo(
              "Client certificate (hash=abc123hash) omitted X-SSL-Certificate-Hostnames header: 0"
                  + " of 1 hostname(s) fit within 4096 bytes.");
    } finally {
      logger.removeHandler(logHandler);
    }
  }

  @Test
  void testIsValidCertificateHash() {
    String validHash = getCertificateHash(rootCa.cert());
    assertThat(isValidCertificateHash(validHash)).isTrue();
    // Flip a non-significant trailing bit in the last base64 character (e.g., 32 bytes = 256 bits,
    // 43 base64 chars = 258 bits -> 2 trailing bits must be zero in canonical encoding).
    byte[] zeros = new byte[32];
    String canonicalZeroHash = base64().omitPadding().encode(zeros);
    assertThat(isValidCertificateHash(canonicalZeroHash)).isTrue();
    String nonCanonicalTrailingBitHash =
        canonicalZeroHash.substring(0, canonicalZeroHash.length() - 1) + "B";
    byte[] urlSafeBytes = new byte[32];
    Arrays.fill(urlSafeBytes, (byte) 0xfb);
    String standardPlusSlashHash = base64().omitPadding().encode(urlSafeBytes);
    assertThat(isValidCertificateHash(standardPlusSlashHash)).isTrue();
    String base64UrlHash = base64Url().omitPadding().encode(urlSafeBytes);
    assertThat(base64UrlHash).contains("-");
    assertThat(base64UrlHash).contains("_");

    for (String invalid :
        Arrays.asList(
            null,
            "",
            " ",
            validHash + "=",
            validHash.substring(0, 42) + "=",
            validHash.substring(0, 42) + " ",
            validHash.substring(0, 42) + "\n",
            " " + validHash,
            validHash + " ",
            validHash + "\n",
            nonCanonicalTrailingBitHash,
            base64UrlHash,
            "A".repeat(4096),
            "0".repeat(64),
            base64().omitPadding().encode(new byte[31]),
            base64().omitPadding().encode(new byte[33]),
            "bad\r\nhash")) {
      assertThat(isValidCertificateHash(invalid)).isFalse();
    }
  }

  @Test
  void testParseHostnamesHeader_splitsTrimsLowercasesAndDeduplicates() {
    assertThat(parseHostnamesHeader(null)).isEmpty();
    assertThat(parseHostnamesHeader("")).isEmpty();
    assertThat(parseHostnamesHeader(" , , ")).isEmpty();
    assertThat(
            parseHostnamesHeader(
                " EPP1.Example.TLD ,, epp2.example.tld,epp1.example.tld, xn--q9jyb4c.example "))
        .containsExactly("epp1.example.tld", "epp2.example.tld", "xn--q9jyb4c.example")
        .inOrder();
    String maxLengthToken = "a".repeat(253);
    String oversizedToken = "b".repeat(254);
    assertThat(parseHostnamesHeader(maxLengthToken + "," + oversizedToken))
        .containsExactly(maxLengthToken);

    // Whole header at exact 2 * MAX_HOSTNAMES_HEADER_BYTES limit is accepted; 1 char over is
    // rejected as empty.
    int maxHeaderLength = MAX_HOSTNAMES_HEADER_BYTES * 2;
    String atLimit = "a.example," + " ".repeat(maxHeaderLength - "a.example,".length());
    assertThat(atLimit).hasLength(maxHeaderLength);
    assertThat(parseHostnamesHeader(atLimit)).containsExactly("a.example");
    assertThat(parseHostnamesHeader(atLimit + " ")).isEmpty();
  }

  @Test
  void testParseHostnamesHeader_preservesWildcardsAndTrailingDotsAsIs() {
    assertThat(parseHostnamesHeader("*.Example.TLD, EPP.Example.TLD., epp.example.tld"))
        .containsExactly("*.example.tld", "epp.example.tld.", "epp.example.tld")
        .inOrder();
  }

  @Test
  void testParseHostnamesHeader_rejectsControlCharsTabsUnicodeWhitespaceAndChecksAsciiBoundaries() {
    // Only ASCII spaces are trimmed; leading/trailing \r, \n, \t, and Unicode whitespace (\u3000,
    // \u2000) must reject the token rather than being silently stripped.
    assertThat(
            parseHostnamesHeader(
                "good.example,!bang.example,~tilde.example,"
                    + "\repp.example.tld\n, \repp2.example.tld ,\tepp3.example.tld,"
                    + "\u3000epp4.example.tld,\u2000epp5.example.tld,"
                    + "bad\r\n.example,bad\t.example,bad\0.example,bad\u007f.example,"
                    + "has space.example,ünicode.example,also-good.example"))
        .containsExactly("good.example", "!bang.example", "~tilde.example", "also-good.example")
        .inOrder();
  }

  @Test
  void testNormalizeCertificateHostname_enforcesStrictAsciiDnsHostnames() {
    assertThat(normalizeCertificateHostname("EPP1.Example.TLD")).hasValue("epp1.example.tld");
    assertThat(normalizeCertificateHostname("XN--Q9JYB4C.EXAMPLE")).hasValue("xn--q9jyb4c.example");
    String maxLabelHost = "a".repeat(63) + ".example";
    assertThat(normalizeCertificateHostname(maxLabelHost)).hasValue(maxLabelHost);
    String maxLengthHost =
        "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(61);
    assertThat(maxLengthHost).hasLength(253);
    assertThat(normalizeCertificateHostname(maxLengthHost)).hasValue(maxLengthHost);
    String oversizedHost = maxLengthHost + "e";
    assertThat(oversizedHost).hasLength(254);

    for (String invalid :
        Arrays.asList(
            null,
            "",
            ".",
            "*",
            "*.example.tld",
            "epp.*.example.tld",
            "epp.example.*",
            "epp.example.tld.",
            "localhost",
            "http://epp.example:443/path",
            "a..b",
            "-bad.example",
            "bad-.example",
            "ab--cd.example",
            "a".repeat(64) + ".example",
            oversizedHost,
            "_underscore.example",
            "!@#$",
            "192.0.2.1",
            "has space.example",
            "a.example,b.example",
            "bad\r\n.example",
            "bad\u007f.example",
            "epp.みんな")) {
      assertThat(normalizeCertificateHostname(invalid)).isEmpty();
    }
  }

  @Test
  void testFormatHostnamesForLog_boundsOutput() {
    assertThrows(NullPointerException.class, () -> formatHostnamesForLog(null));
    assertThat(formatHostnamesForLog(ImmutableList.of())).isEqualTo("[]");
    assertThat(formatHostnamesForLog(ImmutableSet.of("h0.example.tld")))
        .isEqualTo("[h0.example.tld]");
    assertThat(formatHostnamesForLog(ImmutableSet.of("bad\r\nhost.example")))
        .isEqualTo("[bad__host.example]");
    assertThat(formatHostnamesForLog(ImmutableSet.of("a.example, b\t\u001b.example")))
        .isEqualTo("[a.example__b__.example]");
    String maxLengthHost = "a".repeat(253);
    assertThat(formatHostnamesForLog(ImmutableSet.of(maxLengthHost)))
        .isEqualTo("[" + maxLengthHost + "]");
    String oversizedHost = "b".repeat(254);
    assertThat(formatHostnamesForLog(ImmutableSet.of(oversizedHost)))
        .isEqualTo("[" + "b".repeat(250) + "...]");

    ImmutableList<String> tenHosts =
        IntStream.range(0, 10).mapToObj(i -> "h" + i + ".example.tld").collect(toImmutableList());
    assertThat(formatHostnamesForLog(tenHosts)).isEqualTo(tenHosts.toString());

    ImmutableSet<String> elevenHosts =
        IntStream.range(0, 11)
            .mapToObj(i -> i == 0 ? "h0\r\n.example.tld" : "h" + i + ".example.tld")
            .collect(toImmutableSet());
    assertThat(formatHostnamesForLog(elevenHosts))
        .isEqualTo(
            "[h0__.example.tld, h1.example.tld, h2.example.tld, h3.example.tld, h4.example.tld,"
                + " h5.example.tld, h6.example.tld, h7.example.tld, h8.example.tld,"
                + " h9.example.tld, ... (11 total)]");
  }

  @Test
  void testSanitizeForLog_truncatesSafelyAndReplacesControlAndNonAsciiChars() {
    assertThrows(NullPointerException.class, () -> sanitizeForLog(null, 10));
    assertThrows(IllegalArgumentException.class, () -> sanitizeForLog("abc", 2));
    assertThat(sanitizeForLog("valid hash", 10)).isEqualTo("valid hash");
    assertThat(sanitizeForLog("bad\r\n\t\0\u001b\u007f\u2028\u2029é", 32))
        .isEqualTo("bad_________");
    assertThat(sanitizeForLog("abcdefghijk", 8)).isEqualTo("abcde...");
    // Surrogate pair straddling maxLength - 3 must not be split into a lone high surrogate.
    String withSurrogateAtCut = "abcd\uD83D\uDE00xyz";
    assertThat(sanitizeForLog(withSurrogateAtCut, 8)).isEqualTo("abcd...");
  }

  @Test
  void testLoadCertificateChain_singleAndMultiCertPemAndErrors(@TempDir Path tempDir)
      throws Exception {
    String leafPem = toPem(intermediateCa);
    String chainPem = leafPem + toPem(rootCa.cert());

    Path singleFile = tempDir.resolve("leaf.pem");
    Files.writeString(singleFile, leafPem, US_ASCII);
    assertThat(loadCertificateChain(singleFile)).containsExactly(intermediateCa);

    Path chainFile = tempDir.resolve("fullchain.pem");
    Files.writeString(chainFile, chainPem, US_ASCII);
    assertThat(loadCertificateChain(chainFile))
        .containsExactly(intermediateCa, rootCa.cert())
        .inOrder();

    CertificateParsingException emptyErr =
        assertThrows(
            CertificateParsingException.class,
            () -> loadCertificateChain(new ByteArrayInputStream(new byte[0])));
    assertThat(emptyErr).hasMessageThat().contains("No X509Certificate found.");

    assertThrows(
        CertificateParsingException.class,
        () ->
            loadCertificateChain(
                new ByteArrayInputStream("not a pem certificate".getBytes(US_ASCII))));
  }

  private static String toPem(X509Certificate cert) throws CertificateException {
    return "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes(US_ASCII)).encodeToString(cert.getEncoded())
        + "\n-----END CERTIFICATE-----\n";
  }
}
