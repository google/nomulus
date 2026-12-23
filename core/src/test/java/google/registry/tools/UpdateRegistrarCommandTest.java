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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT2_HASH;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT3;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT3_HASH;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT_HASH;
import static google.registry.testing.DatabaseHelper.createTlds;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.newTld;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static org.joda.money.CurrencyUnit.JPY;
import static org.joda.money.CurrencyUnit.USD;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.beust.jcommander.ParameterException;
import com.google.common.base.VerifyException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import google.registry.flows.certs.CertificateChecker;
import google.registry.flows.certs.CertificateChecker.InsecureCertificateException;
import google.registry.model.registrar.Registrar;
import google.registry.model.registrar.Registrar.State;
import google.registry.model.registrar.Registrar.Type;
import google.registry.persistence.transaction.JpaTransactionManagerExtension;
import google.registry.util.CidrAddressBlock;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.stream.IntStream;
import org.joda.money.Money;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link UpdateRegistrarCommand}. */
class UpdateRegistrarCommandTest extends CommandTestCase<UpdateRegistrarCommand> {

  private static final Instant NOW = Instant.parse("2020-11-01T00:00:00Z");

  @BeforeEach
  void beforeEach() {
    command.clock = fakeClock;
    command.certificateChecker =
        new CertificateChecker(
            ImmutableSortedMap.of(START_INSTANT, 825, Instant.parse("2020-09-01T00:00:00Z"), 398),
            30,
            15,
            2048,
            ImmutableSet.of("secp256r1", "secp384r1"),
            fakeClock);
    command.printStream = System.out;
  }

  @Test
  void testSuccess_password() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").verifyPassword("some_password")).isFalse();
    runCommand("--password=some_password", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").verifyPassword("some_password")).isTrue();
  }

  @Test
  void testSuccess_registrarType() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setType(Registrar.Type.OTE)
            .setIanaIdentifier(null)
            .build());
    assertThat(loadRegistrar("NewRegistrar").getType()).isEqualTo(Type.OTE);
    runCommand("--registrar_type=TEST", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getType()).isEqualTo(Type.TEST);
  }

  @Test
  void testFailure_noPasscodeOnChangeToReal() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setType(Registrar.Type.OTE)
            .setIanaIdentifier(null)
            .setPhonePasscode(null)
            .build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommand("--registrar_type=REAL", "--iana_id=1000", "--force", "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("--passcode is required for REAL registrars.");
  }

  @Test
  void testSuccess_registrarState() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getState()).isEqualTo(State.ACTIVE);
    runCommand("--registrar_state=SUSPENDED", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getState()).isEqualTo(State.SUSPENDED);
  }

  @Test
  void testSuccess_allowedTlds() throws Exception {
    persistRdapAbuseContact();
    createTlds("xn--q9jyb4c", "foobar");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of("xn--q9jyb4c"))
            .build());
    runCommandInEnvironment(
        RegistryToolEnvironment.PRODUCTION,
        "--allowed_tlds=xn--q9jyb4c,foobar",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedTlds())
        .containsExactly("xn--q9jyb4c", "foobar");
  }

  @Test
  void testSuccess_allowedTlds_tldNameWithHyphens() throws Exception {
    persistRdapAbuseContact();
    createTlds("zz--main-1611", "foobar");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of("foobar"))
            .build());
    runCommandInEnvironment(
        RegistryToolEnvironment.PRODUCTION,
        "--allowed_tlds=zz--main-1611,foobar",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedTlds())
        .containsExactly("zz--main-1611", "foobar");
  }

  @Test
  void testSuccess_addAllowedTlds() throws Exception {
    persistRdapAbuseContact();
    createTlds("xn--q9jyb4c", "foo", "bar");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of("xn--q9jyb4c"))
            .build());
    runCommandInEnvironment(
        RegistryToolEnvironment.PRODUCTION,
        "--add_allowed_tlds=foo,bar",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedTlds())
        .containsExactly("xn--q9jyb4c", "foo", "bar");
  }

  @Test
  void testSuccess_addAllowedTlds_tldNameWithHyphens() throws Exception {
    persistRdapAbuseContact();
    createTlds("foo", "bar", "zz--main-1611");
    runCommandInEnvironment(
        RegistryToolEnvironment.PRODUCTION,
        "--add_allowed_tlds=foo,bar",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedTlds())
        .containsExactly("foo", "bar", "zz--main-1611");
  }

  @Test
  void testSuccess_addAllowedTldsWithDupes() throws Exception {
    persistRdapAbuseContact();
    createTlds("xn--q9jyb4c", "foo", "bar");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of("xn--q9jyb4c"))
            .build());
    runCommandInEnvironment(
        RegistryToolEnvironment.PRODUCTION,
        "--add_allowed_tlds=xn--q9jyb4c,foo,bar",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedTlds())
        .isEqualTo(ImmutableSet.of("xn--q9jyb4c", "foo", "bar"));
  }

  @Test
  void testSuccess_allowedTldsInNonProductionEnvironment() throws Exception {
    createTlds("xn--q9jyb4c", "foobar");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of("xn--q9jyb4c"))
            .build());
    runCommandInEnvironment(
        RegistryToolEnvironment.SANDBOX,
        "--allowed_tlds=xn--q9jyb4c,foobar",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedTlds())
        .containsExactly("xn--q9jyb4c", "foobar");
  }

  @Test
  void testSuccess_allowedTldsInPdtRegistrar() throws Exception {
    createTlds("xn--q9jyb4c", "foobar");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setType(Type.PDT)
            .setIanaIdentifier(9995L)
            .setAllowedTlds(ImmutableSet.of("xn--q9jyb4c"))
            .build());
    runCommandInEnvironment(
        RegistryToolEnvironment.PRODUCTION,
        "--allowed_tlds=xn--q9jyb4c,foobar",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedTlds())
        .containsExactly("xn--q9jyb4c", "foobar");
  }

  @Test
  void testSuccess_ipAllowList() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getIpAddressAllowList()).isEmpty();
    runCommand("--ip_allow_list=192.168.1.1,192.168.0.2/16", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getIpAddressAllowList())
        .containsExactly(
            CidrAddressBlock.create("192.168.1.1"), CidrAddressBlock.create("192.168.0.2/16"))
        .inOrder();
  }

  @Test
  void testSuccess_clearIpAllowList_useEmpty() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setIpAddressAllowList(
                ImmutableList.of(
                    CidrAddressBlock.create("192.168.1.1"),
                    CidrAddressBlock.create("192.168.0.2/16")))
            .build());
    assertThat(loadRegistrar("NewRegistrar").getIpAddressAllowList()).isNotEmpty();
    runCommand("--ip_allow_list=", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getIpAddressAllowList()).isEmpty();
  }

  @Test
  void testSuccess_certFile() throws Exception {
    fakeClock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getClientCertificate()).isEmpty();
    assertThat(registrar.getClientCertificateHash()).isEmpty();
    runCommand("--cert_file=" + getCertFilename(SAMPLE_CERT3), "--force", "NewRegistrar");
    registrar = loadRegistrar("NewRegistrar");
    // NB: Hash was computed manually using 'openssl x509 -fingerprint -sha256 -in ...' and then
    // converting the result from a hex string to non-padded base64 encoded string.
    assertThat(registrar.getClientCertificate()).hasValue(SAMPLE_CERT3);
    assertThat(registrar.getClientCertificateHash()).hasValue(SAMPLE_CERT3_HASH);
    assertThat(registrar.getFailoverClientCertificate()).isEmpty();
    assertThat(registrar.getFailoverClientCertificateHash()).isEmpty();
  }

  @Test
  void testSuccess_rotatePrimaryCert() throws Exception {
    fakeClock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT3, fakeClock.now())
            .setFailoverClientCertificate(null, fakeClock.now())
            .build());

    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getFailoverClientCertificate()).isEmpty();
    assertThat(registrar.getFailoverClientCertificateHash()).isEmpty();
    runCommand(
        "--cert_file=" + getCertFilename(SAMPLE_CERT3),
        "--rotate_primary_cert",
        "--force",
        "NewRegistrar");

    registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getFailoverClientCertificate()).hasValue(SAMPLE_CERT3);
    assertThat(registrar.getFailoverClientCertificateHash()).hasValue(SAMPLE_CERT3_HASH);
  }

  @Test
  void test_rotatePrimaryCert_noPrimaryCert() throws Exception {
    fakeClock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getClientCertificate()).isEmpty();
    assertThat(registrar.getClientCertificateHash()).isEmpty();
    VerifyException thrown =
        assertThrows(
            VerifyException.class,
            () ->
                runCommand(
                    "--cert_file=" + getCertFilename(SAMPLE_CERT3),
                    "--rotate_primary_cert",
                    "--force",
                    "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "Primary cert is absent. Rotation may remove a failover certificate still in use.");
  }

  @Test
  public void test_rotatePrimaryCert_withoutNewCertFile_throws() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommand("--rotate_primary_cert", "--force", "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("--rotate_primary_cert must be used with --cert_file.");
  }

  @Test
  void testFail_certFileWithViolation() throws Exception {
    fakeClock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getClientCertificate()).isEmpty();
    assertThat(registrar.getClientCertificateHash()).isEmpty();
    InsecureCertificateException thrown =
        assertThrows(
            InsecureCertificateException.class,
            () -> runCommand("--cert_file=" + getCertFilename(), "--force", "NewRegistrar"));
    assertThat(thrown.getMessage())
        .isEqualTo(
            "Certificate validity period is too long; it must be less than or equal to 398"
                + " days.");
    assertThat(registrar.getClientCertificate()).isEmpty();
  }

  @Test
  void testFail_certFileWithMultipleViolations() throws Exception {
    fakeClock.setTo(Instant.parse("2055-10-01T00:00:00Z"));
    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getClientCertificate()).isEmpty();
    assertThat(registrar.getClientCertificateHash()).isEmpty();
    InsecureCertificateException thrown =
        assertThrows(
            InsecureCertificateException.class,
            () -> runCommand("--cert_file=" + getCertFilename(), "--force", "NewRegistrar"));
    assertThat(thrown.getMessage())
        .isEqualTo(
            "Certificate is expired.\nCertificate validity period is too long; it must be less"
                + " than or equal to 398 days.");
    assertThat(registrar.getClientCertificate()).isEmpty();
  }

  @Test
  void testFail_failoverCertFileWithViolation() throws Exception {
    fakeClock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getFailoverClientCertificate()).isEmpty();
    InsecureCertificateException thrown =
        assertThrows(
            InsecureCertificateException.class,
            () ->
                runCommand("--failover_cert_file=" + getCertFilename(), "--force", "NewRegistrar"));
    assertThat(thrown.getMessage())
        .isEqualTo(
            "Certificate validity period is too long; it must be less than or equal to 398"
                + " days.");
    assertThat(registrar.getFailoverClientCertificate()).isEmpty();
  }

  @Test
  void testFail_failoverCertFileWithMultipleViolations() throws Exception {
    fakeClock.setTo(Instant.parse("2055-10-01T00:00:00Z"));
    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getFailoverClientCertificate()).isEmpty();
    InsecureCertificateException thrown =
        assertThrows(
            InsecureCertificateException.class,
            () ->
                runCommand("--failover_cert_file=" + getCertFilename(), "--force", "NewRegistrar"));
    assertThat(thrown.getMessage())
        .isEqualTo(
            "Certificate is expired.\nCertificate validity period is too long; it must be less"
                + " than or equal to 398 days.");
    assertThat(registrar.getFailoverClientCertificate()).isEmpty();
  }

  @Test
  void testSuccess_failoverCertFile() throws Exception {
    fakeClock.setTo(Instant.parse("2020-11-01T00:00:00Z"));
    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getFailoverClientCertificate()).isEmpty();
    runCommand("--failover_cert_file=" + getCertFilename(SAMPLE_CERT3), "--force", "NewRegistrar");
    registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getFailoverClientCertificate()).hasValue(SAMPLE_CERT3);
  }

  @Test
  void testSuccess_clearCert() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, fakeClock.now())
            .build());
    assertThat(loadRegistrar("NewRegistrar").getClientCertificate()).isPresent();
    runCommand("--cert_file=/dev/null", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getClientCertificate()).isEmpty();
  }

  @Test
  void testSuccess_ianaId() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getIanaIdentifier()).isEqualTo(8);
    runCommand("--iana_id=12345", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getIanaIdentifier()).isEqualTo(12345);
  }

  @Test
  void testSuccess_poNumber() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getPoNumber()).isEmpty();
    runCommand("--po_number=52345", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getPoNumber()).hasValue("52345");
  }

  @Test
  void testSuccess_billingAccountMap() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setBillingAccountMap(ImmutableMap.of()).build());
    assertThat(loadRegistrar("NewRegistrar").getBillingAccountMap()).isEmpty();
    runCommand("--billing_account_map=USD=abc123,JPY=789xyz", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getBillingAccountMap())
        .containsExactly(USD, "abc123", JPY, "789xyz");
  }

  @Test
  void testSuccess_billingAccountMap_nullify() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setBillingAccountMap(ImmutableMap.of(USD, "abc123", JPY, "789xyz"))
            .build());
    runCommand("--billing_account_map=", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getBillingAccountMap()).isEmpty();
  }

  @Test
  void testFailure_billingAccountMap_doesNotContainEntryForAllowedTld() {
    createTlds("foo");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of())
            .setBillingAccountMap(ImmutableMap.of())
            .build());
    assertThat(loadRegistrar("NewRegistrar").getBillingAccountMap()).isEmpty();
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommand(
                    "--billing_account_map=JPY=789xyz",
                    "--allowed_tlds=foo",
                    "--force",
                    "--registrar_type=REAL",
                    "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .contains("their currency is missing from the billing account map: [foo]");
  }

  @Test
  void testSuccess_billingAccountMap_onlyAppliesToRealRegistrar() throws Exception {
    persistResource(
        newTld("foo", "FOO")
            .asBuilder()
            .setCurrency(JPY)
            .setCreateBillingCostTransitions(
                ImmutableSortedMap.of(START_INSTANT, Money.of(JPY, new BigDecimal(1300))))
            .setRestoreBillingCost(Money.of(JPY, new BigDecimal(1700)))
            .setServerStatusChangeBillingCost(Money.of(JPY, new BigDecimal(1900)))
            .setRegistryLockOrUnlockBillingCost(Money.of(JPY, new BigDecimal(2700)))
            .setRenewBillingCostTransitions(
                ImmutableSortedMap.of(START_INSTANT, Money.of(JPY, new BigDecimal(1100))))
            .setEapFeeSchedule(ImmutableSortedMap.of(START_INSTANT, Money.zero(JPY)))
            .setPremiumList(null)
            .build());
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setBillingAccountMap(ImmutableMap.of()).build());
    assertThat(loadRegistrar("NewRegistrar").getBillingAccountMap()).isEmpty();
    runCommand("--billing_account_map=JPY=789xyz", "--allowed_tlds=foo", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getBillingAccountMap()).containsExactly(JPY, "789xyz");
  }

  @Test
  void testSuccess_billingAccountMap_partialUpdate() throws Exception {
    createTlds("foo");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setBillingAccountMap(ImmutableMap.of(USD, "abc123", JPY, "789xyz"))
            .build());
    runCommand("--billing_account_map=JPY=123xyz", "--allowed_tlds=foo", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getBillingAccountMap())
        .containsExactly(JPY, "123xyz", USD, "abc123");
  }

  @Test
  void testSuccess_streetAddress() throws Exception {
    runCommand(
        "--street=1234 Main St",
        "--street 4th Floor",
        "--street Suite 1",
        "--city Brooklyn",
        "--state NY",
        "--zip 11223",
        "--cc US",
        "--force",
        "NewRegistrar");

    Registrar registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getLocalizedAddress() != null).isTrue();
    assertThat(registrar.getLocalizedAddress().getStreet()).hasSize(3);
    assertThat(registrar.getLocalizedAddress().getStreet().get(0)).isEqualTo("1234 Main St");
    assertThat(registrar.getLocalizedAddress().getStreet().get(1)).isEqualTo("4th Floor");
    assertThat(registrar.getLocalizedAddress().getStreet().get(2)).isEqualTo("Suite 1");
    assertThat(registrar.getLocalizedAddress().getCity()).isEqualTo("Brooklyn");
    assertThat(registrar.getLocalizedAddress().getState()).isEqualTo("NY");
    assertThat(registrar.getLocalizedAddress().getZip()).isEqualTo("11223");
    assertThat(registrar.getLocalizedAddress().getCountryCode()).isEqualTo("US");
  }

  @Test
  void testSuccess_blockPremiumNames() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getBlockPremiumNames()).isFalse();
    runCommandForced("--block_premium=true", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getBlockPremiumNames()).isTrue();
  }

  @Test
  void testSuccess_resetBlockPremiumNames() throws Exception {
    persistResource(loadRegistrar("NewRegistrar").asBuilder().setBlockPremiumNames(true).build());
    runCommandForced("--block_premium=false", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getBlockPremiumNames()).isFalse();
  }

  @Test
  void testSuccess_allowRegistryLock() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").isRegistryLockAllowed()).isFalse();
    runCommandForced("--registry_lock_allowed=true", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").isRegistryLockAllowed()).isTrue();
  }

  @Test
  void testSuccess_disallowRegistryLock() throws Exception {
    persistResource(loadRegistrar("NewRegistrar").asBuilder().setRegistryLockAllowed(true).build());
    runCommandForced("--registry_lock_allowed=false", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").isRegistryLockAllowed()).isFalse();
  }

  @Test
  void testSuccess_expiryAccessPeriodEnabled() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getExpiryAccessPeriodEnabled()).isFalse();
    runCommandForced("--expiry_access_period_enabled=true", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getExpiryAccessPeriodEnabled()).isTrue();
  }

  @Test
  void testSuccess_resetExpiryAccessPeriodEnabled() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setExpiryAccessPeriodEnabled(true).build());
    runCommandForced("--expiry_access_period_enabled=false", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getExpiryAccessPeriodEnabled()).isFalse();
  }

  @Test
  void testSuccess_unspecifiedBooleansArentChanged() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setBlockPremiumNames(true)
            .setContactsRequireSyncing(true)
            .setExpiryAccessPeriodEnabled(true)
            .build());
    // Make some unrelated change where we don't specify the flags for the booleans.
    runCommandForced("NewRegistrar");
    // Make sure that the boolean fields didn't get reset back to false.
    Registrar reloadedRegistrar = loadRegistrar("NewRegistrar");
    assertThat(reloadedRegistrar.getBlockPremiumNames()).isTrue();
    assertThat(reloadedRegistrar.getContactsRequireSyncing()).isTrue();
    assertThat(reloadedRegistrar.getExpiryAccessPeriodEnabled()).isTrue();
  }

  @Test
  void testSuccess_updateMultiple() throws Exception {
    assertThat(loadRegistrar("TheRegistrar").getState()).isEqualTo(State.ACTIVE);
    assertThat(loadRegistrar("NewRegistrar").getState()).isEqualTo(State.ACTIVE);
    runCommandForced("--registrar_state=SUSPENDED", "TheRegistrar", "NewRegistrar");
    assertThat(loadRegistrar("TheRegistrar").getState()).isEqualTo(State.SUSPENDED);
    assertThat(loadRegistrar("NewRegistrar").getState()).isEqualTo(State.SUSPENDED);
  }

  @Test
  void testSuccess_resetOptionalParamsNullString() throws Exception {
    Registrar registrar = loadRegistrar("NewRegistrar");
    registrar =
        persistResource(
            registrar
                .asBuilder()
                .setType(Type.PDT) // for non-null IANA ID
                .setIanaIdentifier(9995L)
                .setPhoneNumber("+1.2125555555")
                .setFaxNumber("+1.2125555556")
                .setUrl("http://www.example.tld")
                .setDriveFolderId("id")
                .build());

    assertThat(registrar.getIanaIdentifier()).isNotNull();
    assertThat(registrar.getPhoneNumber()).isNotNull();
    assertThat(registrar.getFaxNumber()).isNotNull();
    assertThat(registrar.getUrl()).isNotNull();
    assertThat(registrar.getDriveFolderId()).isNotNull();

    runCommand(
        "--registrar_type=TEST", // necessary for null IANA ID
        "--iana_id=null",
        "--phone=null",
        "--fax=null",
        "--url=null",
        "--drive_folder_id=null",
        "--force",
        "NewRegistrar");

    registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getIanaIdentifier()).isNull();
    assertThat(registrar.getPhoneNumber()).isNull();
    assertThat(registrar.getFaxNumber()).isNull();
    assertThat(registrar.getUrl()).isNull();
    assertThat(registrar.getDriveFolderId()).isNull();
  }

  @Test
  void testSuccess_resetOptionalParamsEmptyString() throws Exception {
    Registrar registrar = loadRegistrar("NewRegistrar");
    registrar =
        persistResource(
            registrar
                .asBuilder()
                .setType(Type.PDT) // for non-null IANA ID
                .setIanaIdentifier(9995L)
                .setPhoneNumber("+1.2125555555")
                .setFaxNumber("+1.2125555556")
                .setUrl("http://www.example.tld")
                .setDriveFolderId("id")
                .build());

    assertThat(registrar.getIanaIdentifier()).isNotNull();
    assertThat(registrar.getPhoneNumber()).isNotNull();
    assertThat(registrar.getFaxNumber()).isNotNull();
    assertThat(registrar.getUrl()).isNotNull();
    assertThat(registrar.getDriveFolderId()).isNotNull();

    runCommand(
        "--registrar_type=TEST", // necessary for null IANA ID
        "--iana_id=",
        "--phone=",
        "--fax=",
        "--url=",
        "--drive_folder_id=",
        "--force",
        "NewRegistrar");

    registrar = loadRegistrar("NewRegistrar");
    assertThat(registrar.getIanaIdentifier()).isNull();
    assertThat(registrar.getPhoneNumber()).isNull();
    assertThat(registrar.getFaxNumber()).isNull();
    assertThat(registrar.getUrl()).isNull();
    assertThat(registrar.getDriveFolderId()).isNull();
  }

  @Test
  void testSuccess_setIcannEmail() throws Exception {
    Registrar registrar = loadRegistrar("TheRegistrar");
    assertThat(registrar.getEmailAddress()).isEqualTo("the.registrar@example.com");
    runCommand("--icann_referral_email=foo@bar.test", "--force", "TheRegistrar");
    Registrar updatedRegistrar = loadRegistrar("TheRegistrar");
    assertThat(updatedRegistrar.getIcannReferralEmail()).isEqualTo("foo@bar.test");
    assertThat(updatedRegistrar.getEmailAddress()).isEqualTo("the.registrar@example.com");
  }

  @Test
  void testSuccess_setEmail() throws Exception {
    runCommand("--email=foo@bar.baz", "--force", "TheRegistrar");
    Registrar registrar = loadRegistrar("TheRegistrar");
    assertThat(registrar.getEmailAddress()).isEqualTo("foo@bar.baz");
  }

  @Test
  void testSuccess_setWhoisServer_works() throws Exception {
    runCommand("--whois=whois.goth.black", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getWhoisServer()).isEqualTo("whois.goth.black");
  }

  @Test
  void testSuccess_triggerGroupSyncing_works() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setContactsRequireSyncing(false).build());
    assertThat(loadRegistrar("NewRegistrar").getContactsRequireSyncing()).isFalse();
    runCommand("--sync_groups=true", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getContactsRequireSyncing()).isTrue();
  }

  @Test
  void testFailure_invalidRegistrarType() {
    assertThrows(
        ParameterException.class,
        () -> runCommand("--registrar_type=INVALID_TYPE", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_invalidRegistrarState() {
    assertThrows(
        ParameterException.class,
        () -> runCommand("--registrar_state=INVALID_STATE", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_negativeIanaId() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--iana_id=-1", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_nonIntegerIanaId() {
    assertThrows(
        ParameterException.class, () -> runCommand("--iana_id=ABC123", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_passcodeTooShort() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--passcode=0123", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_passcodeTooLong() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--passcode=012345", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_invalidPasscode() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--passcode=code1", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_allowedTldDoesNotExist() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--allowed_tlds=foobar", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_addAllowedTldDoesNotExist() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--add_allowed_tlds=foobar", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_allowedTldsAndAddAllowedTlds() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand("--allowed_tlds=bar", "--add_allowed_tlds=foo", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_setAllowedTldsWithoutAbuseContact() {
    createTlds("bar");
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandInEnvironment(
                    RegistryToolEnvironment.PRODUCTION,
                    "--allowed_tlds=bar",
                    "--force",
                    "TheRegistrar"));
    assertThat(thrown).hasMessageThat().startsWith("Cannot modify allowed TLDs");
  }

  @Test
  void testFailure_addAllowedTldsWithoutAbuseContact() {
    createTlds("bar");
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandInEnvironment(
                    RegistryToolEnvironment.PRODUCTION,
                    "--add_allowed_tlds=bar",
                    "--force",
                    "TheRegistrar"));
    assertThat(thrown).hasMessageThat().startsWith("Cannot modify allowed TLDs");
  }

  @Test
  void testFailure_invalidIpAllowList() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--ip_allow_list=foobarbaz", "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_invalidCertFileContents() {
    assertThrows(
        Exception.class,
        () -> runCommand("--cert_file=" + writeToTmpFile("ABCDEF"), "--force", "NewRegistrar"));
  }

  @Test
  void testFailure_missingClientId() {
    assertThrows(ParameterException.class, () -> runCommand("--force"));
  }

  @Test
  void testFailure_missingStreetLines() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--city Brooklyn",
                "--state NY",
                "--zip 11223",
                "--cc US",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_missingCity() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--street=\"1234 Main St\"",
                "--street \"4th Floor\"",
                "--street \"Suite 1\"",
                "--state NY",
                "--zip 11223",
                "--cc US",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_missingState() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--street=\"1234 Main St\"",
                "--street \"4th Floor\"",
                "--street \"Suite 1\"",
                "--city Brooklyn",
                "--zip 11223",
                "--cc US",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_missingZip() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--street=\"1234 Main St\"",
                "--street \"4th Floor\"",
                "--street \"Suite 1\"",
                "--city Brooklyn",
                "--state NY",
                "--cc US",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_missingCc() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--street=\"1234 Main St\"",
                "--street \"4th Floor\"",
                "--street \"Suite 1\"",
                "--city Brooklyn",
                "--state NY",
                "--zip 11223",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_missingInvalidCc() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--street=\"1234 Main St\"",
                "--street \"4th Floor\"",
                "--street \"Suite 1\"",
                "--city Brooklyn",
                "--state NY",
                "--zip 11223",
                "--cc USA",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_tooManyStreetLines() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runCommand(
                "--street \"Attn:Hey You Guys\"",
                "--street \"1234 Main St\"",
                "--street \"4th Floor\"",
                "--street \"Suite 1\"",
                "--city Brooklyn",
                "--state NY",
                "--zip 11223",
                "--cc USA",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_tooFewStreetLines() {
    assertThrows(
        ParameterException.class,
        () ->
            runCommand(
                "--street",
                "--city Brooklyn",
                "--state NY",
                "--zip 11223",
                "--cc USA",
                "--force",
                "NewRegistrar"));
  }

  @Test
  void testFailure_unknownFlag() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--force", "--unrecognized_flag=foo", "NewRegistrar"));
  }

  @Test
  void testFailure_doesNotExist() {
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> runCommand("--force", "ClientZ"));
    assertThat(thrown).hasMessageThat().contains("Registrar ClientZ not found");
  }

  @Test
  void testFailure_registrarNameSimilarToExisting() {
    // Note that "tHeRe GiStRaR" normalizes identically to "The Registrar", which is created by
    // JpaTransactionManagerExtension.
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommand("--name tHeRe GiStRaR", "--force", "NewRegistrar"));
  }

  @Test
  void testSuccess_updateSameRegistrar_registrarNameSimilarToExisting() throws Exception {
    // Note that "The -- registrar" normalizes identically to "The Registrar", which is created by
    // JpaTransactionManagerExtension.
    runCommand("--name The -- registrar", "--force", "TheRegistrar");
    assertThat(loadRegistrar("TheRegistrar").getRegistrarName()).isEqualTo("The -- registrar");
  }

  @Test
  void testSuccess_poNumberNotSpecified_doesntWipeOutExisting() throws Exception {
    Registrar registrar =
        persistResource(
            loadRegistrar("NewRegistrar").asBuilder().setPoNumber(Optional.of("1664")).build());
    assertThat(registrar.verifyPassword("some_password")).isFalse();
    runCommand("--password=some_password", "--force", "NewRegistrar");
    Registrar reloadedRegistrar = loadRegistrar("NewRegistrar");
    assertThat(reloadedRegistrar.verifyPassword("some_password")).isTrue();
    assertThat(reloadedRegistrar.getPoNumber()).hasValue("1664");
  }

  @Test
  void testSuccess_poNumber_canBeBlanked() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setPoNumber(Optional.of("1664")).build());
    runCommand("--po_number=null", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getPoNumber()).isEmpty();
  }

  @Test
  void testFailure_badEmail() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommand("--email=lolcat", "--force", "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Provided email lolcat is not a valid email address");
  }

  @Test
  void testSuccess_allowedEppClientCertHostnames() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames()).isEmpty();
    runCommand(
        "--allowed_epp_client_cert_hostnames=EPP.Example.TLD., epp.みんな, epp.example.tld",
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames())
        .containsExactly("epp.example.tld", "epp.xn--q9jyb4c")
        .inOrder();
  }

  @Test
  void testSuccess_allowedEppClientCertHostnames_replacesWholeList() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(
                ImmutableList.of("old1.example.tld", "old2.example.tld"))
            .build());
    runCommand("--allowed_epp_client_cert_hostnames=new.example.tld", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames())
        .containsExactly("new.example.tld");
  }

  @Test
  void testSuccess_clearAllowedEppClientCertHostnames_useEmpty() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .build());
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames())
        .isNotEmpty();
    runCommand("--allowed_epp_client_cert_hostnames=", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames()).isEmpty();
    assertInStdout(
        """
        allowedEppClientCertificateHostnames:
            REMOVED: [epp.example.tld]
            FINAL CONTENTS: []
        """);
  }

  @Test
  void testSuccess_clearAllowedEppClientCertHostnames_spaceSeparatedEmpty() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .build());
    runCommand("--allowed_epp_client_cert_hostnames", "", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames()).isEmpty();
    assertInStdout(
        """
        allowedEppClientCertificateHostnames:
            REMOVED: [epp.example.tld]
            FINAL CONTENTS: []
        """);
  }

  @Test
  void testFailure_allowedEppClientCertHostnames_whitespaceCommaOnlyDoesNotClearList() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .build());
    ParameterException thrown =
        assertThrows(
            ParameterException.class,
            () -> runCommand("--allowed_epp_client_cert_hostnames= , ", "--force", "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("--allowed_epp_client_cert_hostnames");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames())
        .containsExactly("epp.example.tld");
  }

  @Test
  void testFailure_allowedEppClientCertHostnames_trailingCommaRejected() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .build());
    ParameterException thrown =
        assertThrows(
            ParameterException.class,
            () ->
                runCommand(
                    "--allowed_epp_client_cert_hostnames=epp2.example.tld,",
                    "--force",
                    "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("--allowed_epp_client_cert_hostnames");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames())
        .containsExactly("epp.example.tld");
  }

  @Test
  void testSuccess_revokedCertHashes() throws Exception {
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes()).isEmpty();
    runCommand(
        "--revoked_cert_hashes="
            + SAMPLE_CERT_HASH
            + ", "
            + SAMPLE_CERT2_HASH
            + ","
            + SAMPLE_CERT_HASH,
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT2_HASH, SAMPLE_CERT_HASH)
        .inOrder();
  }

  @Test
  void testSuccess_revokedCertHashes_replacesWholeList() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    runCommand("--revoked_cert_hashes=" + SAMPLE_CERT3_HASH, "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT3_HASH);
    assertInStdout(
        String.format(
            """
            revokedClientCertificateHashes:
                ADDED: [%s]
                REMOVED: [%s]
                FINAL CONTENTS: [%s]
            """,
            SAMPLE_CERT3_HASH, SAMPLE_CERT_HASH, SAMPLE_CERT3_HASH));
  }

  @Test
  void testSuccess_clearRevokedCertHashes_useEmpty() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes()).isNotEmpty();
    runCommand("--revoked_cert_hashes=", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes()).isEmpty();
    assertInStdout(
        String.format(
            """
            revokedClientCertificateHashes:
                REMOVED: [%s]
                FINAL CONTENTS: []
            """,
            SAMPLE_CERT_HASH));
  }

  @Test
  void testSuccess_clearRevokedCertHashes_spaceSeparatedEmpty() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    runCommand("--revoked_cert_hashes", "", "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes()).isEmpty();
    assertInStdout(
        String.format(
            """
            revokedClientCertificateHashes:
                REMOVED: [%s]
                FINAL CONTENTS: []
            """,
            SAMPLE_CERT_HASH));
  }

  @Test
  void testFailure_revokedCertHashes_whitespaceCommaOnlyDoesNotClearList() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    ParameterException thrown =
        assertThrows(
            ParameterException.class,
            () -> runCommand("--revoked_cert_hashes= , ", "--force", "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("--revoked_cert_hashes");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testFailure_revokedCertHashes_trailingCommaRejected() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    ParameterException thrown =
        assertThrows(
            ParameterException.class,
            () ->
                runCommand(
                    "--revoked_cert_hashes=" + SAMPLE_CERT2_HASH + ",", "--force", "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("--revoked_cert_hashes");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testSuccess_addRevokedCertHashes_appendsToExistingAndPrintsDiff() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    runCommand(
        "--add_revoked_cert_hashes=" + SAMPLE_CERT2_HASH + ", " + SAMPLE_CERT3_HASH,
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT3_HASH, SAMPLE_CERT2_HASH, SAMPLE_CERT_HASH);
    assertInStdout("revokedClientCertificateHashes:", "ADDED:");
    assertNotInStdout("REMOVED:");
  }

  @Test
  void testSuccess_addRevokedCertHashes_withDuplicatesIsIdempotent() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    runCommand(
        "--add_revoked_cert_hashes=" + SAMPLE_CERT_HASH + "," + SAMPLE_CERT2_HASH,
        "--force",
        "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT2_HASH, SAMPLE_CERT_HASH)
        .inOrder();
    assertInStdout(
        String.format(
            """
            revokedClientCertificateHashes:
                ADDED: [%s]
                FINAL CONTENTS: [%s, %s]
            """,
            SAMPLE_CERT2_HASH, SAMPLE_CERT2_HASH, SAMPLE_CERT_HASH));
  }

  @Test
  void testSuccess_addRevokedCertHashes_multipleRegistrarsPreservesDistinctExistingHashes()
      throws Exception {
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT2_HASH))
            .build());

    runCommand(
        "--add_revoked_cert_hashes=" + SAMPLE_CERT3_HASH,
        "--force",
        "TheRegistrar",
        "NewRegistrar");
    assertThat(loadRegistrar("TheRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH, SAMPLE_CERT3_HASH);
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT2_HASH, SAMPLE_CERT3_HASH);
  }

  @Test
  void testSuccess_addRevokedCertHashes_dedupesAgainstExistingAtMaxLimit() throws Exception {
    int max = Registrar.MAX_REVOKED_CLIENT_CERTIFICATE_HASHES;
    ImmutableList<String> existing = generateHashes(0, max - 1);
    ImmutableList<String> added =
        ImmutableList.of(existing.get(0), generateHashes(max - 1, 1).get(0));
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(existing)
            .build());
    runCommand("--add_revoked_cert_hashes=" + String.join(",", added), "--force", "NewRegistrar");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactlyElementsIn(generateHashes(0, max));
  }

  @Test
  void testSuccess_unspecifiedCertHostnamesAndRevokedHashes_notChanged() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    runCommand("--password=new_password", "--force", "NewRegistrar");
    Registrar reloaded = loadRegistrar("NewRegistrar");
    assertThat(reloaded.getAllowedEppClientCertificateHostnames())
        .containsExactly("epp.example.tld");
    assertThat(reloaded.getRevokedClientCertificateHashes()).containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testSuccess_updateHostnamesPreservesPinnedCertAndRevokedHashes() throws Exception {
    persistNewRegistrarWithAllCertFields();
    runCommand("--allowed_epp_client_cert_hostnames=new.example.tld", "--force", "NewRegistrar");
    Registrar reloaded = loadRegistrar("NewRegistrar");
    assertThat(reloaded.getClientCertificateHash()).hasValue(SAMPLE_CERT3_HASH);
    assertThat(reloaded.getAllowedEppClientCertificateHostnames())
        .containsExactly("new.example.tld");
    assertThat(reloaded.getRevokedClientCertificateHashes()).containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testSuccess_updateRevokedHashesPreservesPinnedCertAndHostnames() throws Exception {
    persistNewRegistrarWithAllCertFields();
    runCommand("--revoked_cert_hashes=" + SAMPLE_CERT2_HASH, "--force", "NewRegistrar");
    Registrar reloaded = loadRegistrar("NewRegistrar");
    assertThat(reloaded.getClientCertificateHash()).hasValue(SAMPLE_CERT3_HASH);
    assertThat(reloaded.getAllowedEppClientCertificateHostnames())
        .containsExactly("old.example.tld");
    assertThat(reloaded.getRevokedClientCertificateHashes()).containsExactly(SAMPLE_CERT2_HASH);
  }

  @Test
  void testSuccess_addRevokedHashesPreservesPinnedCertAndHostnames() throws Exception {
    persistNewRegistrarWithAllCertFields();
    runCommand("--add_revoked_cert_hashes=" + SAMPLE_CERT2_HASH, "--force", "NewRegistrar");
    Registrar reloaded = loadRegistrar("NewRegistrar");
    assertThat(reloaded.getClientCertificateHash()).hasValue(SAMPLE_CERT3_HASH);
    assertThat(reloaded.getAllowedEppClientCertificateHostnames())
        .containsExactly("old.example.tld");
    assertThat(reloaded.getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT2_HASH, SAMPLE_CERT_HASH)
        .inOrder();
  }

  @Test
  void testSuccess_updateFailoverCertPreservesHostnamesAndRevokedHashes() throws Exception {
    fakeClock.setTo(NOW);
    persistNewRegistrarWithAllCertFields();
    runCommand("--failover_cert_file=" + getCertFilename(SAMPLE_CERT3), "--force", "NewRegistrar");
    Registrar reloaded = loadRegistrar("NewRegistrar");
    assertThat(reloaded.getFailoverClientCertificateHash()).hasValue(SAMPLE_CERT3_HASH);
    assertThat(reloaded.getAllowedEppClientCertificateHostnames())
        .containsExactly("old.example.tld");
    assertThat(reloaded.getRevokedClientCertificateHashes()).containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testSuccess_clearPinnedCertWhileSettingHostnamesAndPrintsDiff() throws Exception {
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setClientCertificate(SAMPLE_CERT, NOW).build());
    runCommand(
        "--cert_file=/dev/null",
        "--allowed_epp_client_cert_hostnames=epp.example.tld",
        "--revoked_cert_hashes=" + SAMPLE_CERT_HASH,
        "--force",
        "NewRegistrar");
    Registrar reloaded = loadRegistrar("NewRegistrar");
    assertThat(reloaded.getClientCertificate()).isEmpty();
    assertThat(reloaded.getClientCertificateHash()).isEmpty();
    assertThat(reloaded.getAllowedEppClientCertificateHostnames())
        .containsExactly("epp.example.tld");
    assertThat(reloaded.getRevokedClientCertificateHashes()).containsExactly(SAMPLE_CERT_HASH);
    assertInStdout(
        "clientCertificateHash: " + SAMPLE_CERT_HASH + " -> null",
        """
        allowedEppClientCertificateHostnames:
            ADDED: [epp.example.tld]
            FINAL CONTENTS: [epp.example.tld]
        """,
        String.format(
            """
            revokedClientCertificateHashes:
                ADDED: [%s]
                FINAL CONTENTS: [%s]
            """,
            SAMPLE_CERT_HASH, SAMPLE_CERT_HASH));
  }

  @Test
  void testSuccess_updateMultipleRegistrars_sharedHostnameAndRevokedHash() throws Exception {
    runCommand(
        "--allowed_epp_client_cert_hostnames=shared.gateway.example",
        "--revoked_cert_hashes=" + SAMPLE_CERT_HASH,
        "--force",
        "TheRegistrar",
        "NewRegistrar");
    assertThat(loadRegistrar("TheRegistrar").getAllowedEppClientCertificateHostnames())
        .containsExactly("shared.gateway.example");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames())
        .containsExactly("shared.gateway.example");
    assertThat(loadRegistrar("TheRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testFailure_invalidAllowedEppClientCertHostname() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommand(
                    "--allowed_epp_client_cert_hostnames=*.example.tld",
                    "--force",
                    "NewRegistrar",
                    "TheRegistrar"));
    assertThat(thrown).hasMessageThat().contains("*.example.tld");
    assertThat(loadRegistrar("NewRegistrar").getAllowedEppClientCertificateHostnames())
        .containsExactly("epp.example.tld");
    assertThat(loadRegistrar("TheRegistrar").getAllowedEppClientCertificateHostnames()).isEmpty();
  }

  @Test
  void testFailure_invalidRevokedCertHash() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommand(
                    "--revoked_cert_hashes=" + SAMPLE_CERT3_HASH + "=", "--force", "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("Invalid base64 SHA-256 certificate hash");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testFailure_revokedCertHashesAndAddRevokedCertHashes() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommand(
                    "--revoked_cert_hashes=" + SAMPLE_CERT2_HASH,
                    "--add_revoked_cert_hashes=" + SAMPLE_CERT3_HASH,
                    "--force",
                    "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Can't specify both --revoked_cert_hashes and --add_revoked_cert_hashes");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testFailure_emptyRevokedCertHashesAndAddRevokedCertHashes() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommand(
                    "--revoked_cert_hashes=",
                    "--add_revoked_cert_hashes=" + SAMPLE_CERT3_HASH,
                    "--force",
                    "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Can't specify both --revoked_cert_hashes and --add_revoked_cert_hashes");
  }

  @Test
  void testFailure_addRevokedCertHashes_empty() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommand("--add_revoked_cert_hashes=", "--force", "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("--add_revoked_cert_hashes must specify at least one certificate hash");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
  }

  @Test
  void testFailure_addRevokedCertHashes_whitespaceAndCommas() {
    ParameterException thrown =
        assertThrows(
            ParameterException.class,
            () -> runCommand("--add_revoked_cert_hashes= , ", "--force", "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("--add_revoked_cert_hashes");
  }

  @Test
  void testFailure_addRevokedCertHashes_trailingCommaRejected() {
    ParameterException thrown =
        assertThrows(
            ParameterException.class,
            () ->
                runCommand(
                    "--add_revoked_cert_hashes=" + SAMPLE_CERT2_HASH + ",",
                    "--force",
                    "NewRegistrar"));
    assertThat(thrown).hasMessageThat().contains("--add_revoked_cert_hashes");
  }

  @Test
  void testFailure_addRevokedCertHashes_invalidHashAbortsAllRegistrars() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommand(
                    "--add_revoked_cert_hashes=not-a-valid-hash",
                    "--force",
                    "NewRegistrar",
                    "TheRegistrar"));
    assertThat(thrown).hasMessageThat().contains("Invalid base64 SHA-256 certificate hash");
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactly(SAMPLE_CERT_HASH);
    assertThat(loadRegistrar("TheRegistrar").getRevokedClientCertificateHashes()).isEmpty();
  }

  @Test
  void testFailure_addRevokedCertHashes_exceedsMaxCombinedLimit() {
    int max = Registrar.MAX_REVOKED_CLIENT_CERTIFICATE_HASHES;
    ImmutableList<String> existing = generateHashes(0, max - 1);
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setRevokedClientCertificateHashes(existing)
            .build());
    // Pass TheRegistrar first so its change is staged before NewRegistrar fails the max limit,
    // verifying the entire multi-registrar update aborts without persisting earlier registrars.
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommand(
                    "--add_revoked_cert_hashes=" + String.join(",", generateHashes(max - 1, 2)),
                    "--force",
                    "TheRegistrar",
                    "NewRegistrar"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(String.format("At most %d revoked client certificates may be configured", max));
    assertThat(loadRegistrar("TheRegistrar").getRevokedClientCertificateHashes()).isEmpty();
    assertThat(loadRegistrar("NewRegistrar").getRevokedClientCertificateHashes())
        .containsExactlyElementsIn(existing);
  }

  private void persistNewRegistrarWithAllCertFields() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT3, NOW)
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("old.example.tld"))
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
  }

  private static ImmutableList<String> generateHashes(int startIndex, int count) {
    checkArgument(
        startIndex >= 0 && startIndex + count <= 26,
        "generateHashes supports at most 26 distinct uppercase base64 prefixes");
    return IntStream.range(startIndex, startIndex + count)
        .mapToObj(i -> (char) ('A' + i) + SAMPLE_CERT_HASH.substring(1))
        .collect(toImmutableList());
  }

  private void persistRdapAbuseContact() {
    persistResource(
        JpaTransactionManagerExtension.makeRegistrarContact1()
            .asBuilder()
            .setVisibleInDomainRdapAsAbuse(true)
            .build());
  }
}
