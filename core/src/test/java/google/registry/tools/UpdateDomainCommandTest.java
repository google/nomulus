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
import static google.registry.model.domain.rgp.GracePeriodStatus.AUTO_RENEW;
import static google.registry.model.eppcommon.StatusValue.PENDING_DELETE;
import static google.registry.model.eppcommon.StatusValue.SERVER_DELETE_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_RENEW_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_TRANSFER_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.model.reporting.HistoryEntry.Type.DOMAIN_CREATE;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistActiveHost;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.testing.TestLogHandlerUtils.assertLogMessage;
import static google.registry.testing.TestLogHandlerUtils.assertNoLogMessage;
import static google.registry.util.DateTimeUtils.END_INSTANT;
import static google.registry.util.DateTimeUtils.minusDays;
import static google.registry.util.DateTimeUtils.plusDays;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.beust.jcommander.ParameterException;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import google.registry.model.billing.BillingBase.Flag;
import google.registry.model.billing.BillingBase.Reason;
import google.registry.model.billing.BillingRecurrence;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.DomainHistory;
import google.registry.model.domain.GracePeriod;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.host.Host;
import google.registry.persistence.VKey;
import google.registry.testing.DatabaseHelper;
import google.registry.util.CapturingLogHandler;
import google.registry.util.JdkLoggerConfig;
import java.time.Instant;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link UpdateDomainCommand}. */
class UpdateDomainCommandTest extends EppToolCommandTestCase<UpdateDomainCommand> {

  private final CapturingLogHandler logHandler = new CapturingLogHandler();

  private Domain domain;

  @BeforeEach
  void beforeEach() {
    command.clock = fakeClock;
    domain = persistActiveDomain("example.tld");
    JdkLoggerConfig.getConfig(UpdateDomainCommand.class).addHandler(logHandler);
  }

  @AfterEach
  void afterEach() {
    JdkLoggerConfig.getConfig(UpdateDomainCommand.class).removeHandler(logHandler);
  }

  @Test
  void testSuccess_complete() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--add_nameservers=ns1.zdns.google,ns2.zdns.google",
        "--add_statuses=serverDeleteProhibited",
        "--add_ds_records=1 2 2 9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08,4"
            + " 8 2 D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
        "--remove_nameservers=ns3.zdns.google,ns4.zdns.google",
        "--remove_statuses=serverHold",
        "--remove_ds_records=7 8 2"
            + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A,6 8 4"
            + " 768412320F7B0AA5812FCE428DC4706B3CAE50E02A64CAA16A782249BFE8EFC4B7EF1CCB126255D196047DFEDF17A0A9",
        "--password=2fooBAR",
        "example.tld");
    eppVerifier.verifySent("domain_update_complete.xml");
  }

  @Test
  void testSuccess_completeWithSquareBracketsAndCanonicalization() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--add_nameservers=NS[1-2].zdns.google",
        "--add_statuses=serverDeleteProhibited",
        "--add_ds_records=1 2 2 9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08,4"
            + " 8 2 D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
        "--remove_nameservers=ns[3-4].zdns.google",
        "--remove_statuses=serverHold",
        "--remove_ds_records=7 8 2"
            + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A,6 8 4"
            + " 768412320F7B0AA5812FCE428DC4706B3CAE50E02A64CAA16A782249BFE8EFC4B7EF1CCB126255D196047DFEDF17A0A9",
        "--password=2fooBAR",
        "example.tld");
    eppVerifier.verifySent("domain_update_complete.xml");
  }

  @Test
  void testSuccess_multipleDomains() throws Exception {
    createTld("abc");
    persistActiveDomain("example.abc");
    runCommandForced(
        "--client=NewRegistrar",
        "--add_nameservers=ns1.zdns.google,ns2.zdns.google",
        "--add_statuses=serverDeleteProhibited",
        "--add_ds_records=1 2 2 9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08,4"
            + " 8 2 D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
        "--remove_nameservers=ns[3-4].zdns.google",
        "--remove_statuses=serverHold",
        "--remove_ds_records=7 8 2"
            + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A,6 8 4"
            + " 768412320F7B0AA5812FCE428DC4706B3CAE50E02A64CAA16A782249BFE8EFC4B7EF1CCB126255D196047DFEDF17A0A9",
        "--password=2fooBAR",
        "example.tld",
        "example.abc");
    eppVerifier
        .verifySent("domain_update_complete.xml")
        .verifySent("domain_update_complete_abc.xml");
  }

  @Test
  void testSuccess_multipleDomains_setNameservers() throws Exception {
    runTest_multipleDomains_setNameservers("-n ns1.foo.fake,ns2.foo.fake");
  }

  @Test
  void testSuccess_multipleDomains_setNameserversWithSquareBrackets() throws Exception {
    runTest_multipleDomains_setNameservers("-n ns[1-2].foo.fake");
  }

  private void runTest_multipleDomains_setNameservers(String nsParam) throws Exception {
    createTld("abc");
    Host host1 = persistActiveHost("foo.bar.tld");
    Host host2 = persistActiveHost("baz.bar.tld");
    persistResource(
        DatabaseHelper.newDomain("example.abc")
            .asBuilder()
            .setNameservers(ImmutableSet.of(host1.createVKey()))
            .build());
    persistResource(domain.asBuilder().setNameservers(ImmutableSet.of(host2.createVKey())).build());
    runCommandForced(
        "--client=NewRegistrar", nsParam, "example.abc", "example.tld");
    eppVerifier
        .verifySent(
            "domain_update_add_two_hosts_remove_one.xml",
            ImmutableMap.of("DOMAIN", "example.abc", "REMOVEHOST", "foo.bar.tld"))
        .verifySent(
            "domain_update_add_two_hosts_remove_one.xml",
            ImmutableMap.of("DOMAIN", "example.tld", "REMOVEHOST", "baz.bar.tld"));
  }

  @Test
  void testSuccess_add() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--add_nameservers=ns2.zdns.google,ns3.zdns.google",
        "--add_statuses=serverDeleteProhibited",
        "--add_ds_records=1 2 2 D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A,4"
            + " 8 2 D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
        "example.tld");
    eppVerifier.verifySent("domain_update_add.xml");
  }

  @Test
  void testSuccess_remove() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--remove_nameservers=ns4.zdns.google",
        "--remove_statuses=serverHold",
        "--remove_ds_records=7 8 2"
            + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A,6 8 4"
            + " 768412320F7B0AA5812FCE428DC4706B3CAE50E02A64CAA16A782249BFE8EFC4B7EF1CCB126255D196047DFEDF17A0A9",
        "example.tld");
    eppVerifier.verifySent("domain_update_remove.xml");
  }

  @Test
  void testSuccess_change() throws Exception {
    runCommandForced("--client=NewRegistrar", "--password=2fooBAR", "example.tld");
    eppVerifier.verifySent("domain_update_change.xml");
  }

  @Test
  void testSuccess_change_reasonAndRegistrarRequest() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--password=2fooBAR",
        "--reason=Testing domain update",
        "--registrar_request=false",
        "example.tld");
    eppVerifier.verifySent("domain_update_change_metadata.xml");
  }

  @Test
  void testSuccess_setNameservers() throws Exception {
    Host host1 = persistActiveHost("ns1.zdns.google");
    Host host2 = persistActiveHost("ns2.zdns.google");
    ImmutableSet<VKey<Host>> nameservers = ImmutableSet.of(host1.createVKey(), host2.createVKey());
    persistResource(domain.asBuilder().setNameservers(nameservers).build());
    runCommandForced(
        "--client=NewRegistrar", "--nameservers=ns2.zdns.google,ns3.zdns.google", "example.tld");
    eppVerifier.verifySent("domain_update_set_nameservers.xml");
  }

  @Test
  void testSuccess_setStatuses() throws Exception {
    Host host = persistActiveHost("ns1.zdns.google");
    ImmutableSet<VKey<Host>> nameservers = ImmutableSet.of(host.createVKey());
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(
                ImmutableSet.of(
                    StatusValue.CLIENT_RENEW_PROHIBITED, StatusValue.SERVER_TRANSFER_PROHIBITED))
            .setNameservers(nameservers)
            .build());

    runCommandForced(
        "--client=NewRegistrar", "--statuses=clientRenewProhibited,serverHold", "example.tld");
    eppVerifier.verifySent("domain_update_set_statuses.xml");
  }

  @Test
  void testSuccess_setDsRecords() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--ds_records=1 2 2 D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A,4 8 2"
            + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
        "example.tld");
    eppVerifier.verifySent("domain_update_set_ds_records.xml");
  }

  @Test
  void testSuccess_setDsRecords_withUnneededClear() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--ds_records=1 2 2 D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A,4 8 2"
            + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
        "--clear_ds_records",
        "example.tld");
    eppVerifier.verifySent("domain_update_set_ds_records.xml");
  }

  @Test
  void testSuccess_clearDsRecords() throws Exception {
    runCommandForced(
        "--client=NewRegistrar",
        "--clear_ds_records",
        "example.tld");
    eppVerifier.verifySent("domain_update_clear_ds_records.xml");
  }

  @Test
  void testSuccess_enableAutorenew() throws Exception {
    runCommandForced("--client=NewRegistrar", "--autorenews=true", "example.tld");
    eppVerifier.verifySent(
        "domain_update_set_autorenew.xml", ImmutableMap.of("AUTORENEWS", "true"));
  }

  @Test
  void testSuccess_disableAutorenew() throws Exception {
    runCommandForced("--client=NewRegistrar", "--autorenews=false", "example.tld");
    eppVerifier.verifySent(
        "domain_update_set_autorenew.xml", ImmutableMap.of("AUTORENEWS", "false"));
    assertNoLogMessage(logHandler, Level.WARNING, "autorenew grace period");
  }

  @Test
  void testSuccess_disableAutorenew_inAutorenewGracePeriod() throws Exception {
    DomainHistory createHistoryEntry =
        persistResource(
            new DomainHistory.Builder()
                .setModificationTime(fakeClock.now())
                .setType(DOMAIN_CREATE)
                .setDomain(domain)
                .setRegistrarId(domain.getCreationRegistrarId())
                .build());
    BillingRecurrence autorenewBillingEvent =
        persistResource(
            new BillingRecurrence.Builder()
                .setReason(Reason.RENEW)
                .setFlags(ImmutableSet.of(Flag.AUTO_RENEW))
                .setTargetId("example.tld")
                .setRegistrarId("NewRegistrar")
                .setEventTime(minusDays(fakeClock.now(), 5))
                .setRecurrenceEndTime(END_INSTANT)
                .setDomainHistory(createHistoryEntry)
                .build());
    persistResource(
        domain
            .asBuilder()
            .setRegistrationExpirationTime(plusDays(fakeClock.now(), 360))
            .setAutorenewBillingEvent(autorenewBillingEvent.createVKey())
            .setGracePeriods(
                ImmutableSet.of(
                    GracePeriod.createForRecurrence(
                        AUTO_RENEW,
                        domain.getRepoId(),
                        plusDays(fakeClock.now(), 40),
                        "NewRegistrar",
                        autorenewBillingEvent.createVKey())))
            .build());
    runCommandForced("--client=NewRegistrar", "--autorenews=false", "example.tld");
    eppVerifier.verifySent(
        "domain_update_set_autorenew.xml", ImmutableMap.of("AUTORENEWS", "false"));
    assertLogMessage(
        logHandler, Level.WARNING, "The following domains are in autorenew grace periods.");
    assertLogMessage(logHandler, Level.WARNING, "example.tld");
  }

  @Test
  void testSuccess_canUpdatePendingDeleteDomain_whenSuperuserPassesOverrideFlag() throws Exception {
    Host host1 = persistActiveHost("ns1.zdns.google");
    persistActiveHost("ns2.zdns.google");

    persistResource(
        domain
            .asBuilder()
            .setNameservers(host1.createVKey())
            .setStatusValues(ImmutableSet.of(PENDING_DELETE))
            .build());

    runCommandForced(
        "--client=NewRegistrar",
        "--add_nameservers=ns2.zdns.google",
        "--superuser",
        "--force_in_pending_delete",
        "example.tld");
    eppVerifier.expectSuperuser().verifySent("domain_update_add_nameserver.xml");
  }

  @Test
  void testSuccess_canUpdateServerUpdateProhibitedDomain_whenSuperuserPassesOverrideFlag()
      throws Exception {
    Host host1 = persistActiveHost("ns1.zdns.google");
    persistActiveHost("ns2.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(host1.createVKey())
            .setStatusValues(ImmutableSet.of(SERVER_UPDATE_PROHIBITED))
            .build());

    runCommandForced(
        "--client=NewRegistrar",
        "--add_nameservers=ns2.zdns.google",
        "--superuser",
        "--force_update_prohibited",
        "--reason=Testing domain update",
        "--registrar_request=false",
        "example.tld");
    eppVerifier
        .expectSuperuser()
        .verifySent(
            "domain_update_add_nameserver_metadata.xml",
            ImmutableMap.of("REQUESTED_BY_REGISTRAR", "false"));
    assertLogMessage(
        logHandler,
        Level.WARNING,
        "Overriding SERVER_UPDATE_PROHIBITED with --force_update_prohibited on domain(s):"
            + " example.tld");
  }

  @Test
  void testSuccess_forceUpdateProhibited_noChangesSkipsWarning() throws Exception {
    Host host1 = persistActiveHost("ns1.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(host1.createVKey())
            .setStatusValues(ImmutableSet.of(SERVER_UPDATE_PROHIBITED))
            .build());

    runCommandForced(
        "--client=NewRegistrar",
        "--nameservers=ns1.zdns.google",
        "--superuser",
        "--force_update_prohibited",
        "--reason=Testing domain update",
        "--registrar_request=false",
        "example.tld");
    assertLogMessage(
        logHandler,
        Level.INFO,
        "Skipping domain 'example.tld' because there are no changes to make.");
    assertNoLogMessage(logHandler, Level.WARNING, "Overriding SERVER_UPDATE_PROHIBITED");
  }

  @Test
  void testSuccess_forceUpdateProhibited_canRemoveNonLockServerStatus() throws Exception {
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(
                ImmutableSet.of(
                    SERVER_DELETE_PROHIBITED,
                    SERVER_HOLD,
                    SERVER_TRANSFER_PROHIBITED,
                    SERVER_UPDATE_PROHIBITED))
            .build());

    runCommandForced(
        "--client=NewRegistrar",
        "--remove_statuses=serverHold",
        "--superuser",
        "--force_update_prohibited",
        "--reason=Testing domain update",
        "--registrar_request=false",
        "example.tld");
    eppVerifier.expectSuperuser().verifySent("domain_update_remove_server_hold_metadata.xml");
  }

  @Test
  void testFailure_forceUpdateProhibited_requiresSuperuser() {
    persistResource(
        domain.asBuilder().setStatusValues(ImmutableSet.of(SERVER_UPDATE_PROHIBITED)).build());

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    runCommandForced(
                        "--client=NewRegistrar",
                        "--add_nameservers=ns2.zdns.google",
                        "--force_update_prohibited",
                        "--reason=Testing",
                        "--registrar_request=false",
                        "example.tld")))
        .hasMessageThat()
        .isEqualTo("--force_update_prohibited can only be used with --superuser (-u)");
  }

  @Test
  void testFailure_forceUpdateProhibited_requiresNonBlankReason() {
    persistResource(
        domain.asBuilder().setStatusValues(ImmutableSet.of(SERVER_UPDATE_PROHIBITED)).build());

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    runCommandForced(
                        "--client=NewRegistrar",
                        "--add_nameservers=ns2.zdns.google",
                        "--superuser",
                        "--force_update_prohibited",
                        "--reason=   ",
                        "--registrar_request=false",
                        "example.tld")))
        .hasMessageThat()
        .isEqualTo("--reason is required when --force_update_prohibited is specified");
  }

  @Test
  void testFailure_forceUpdateProhibited_requiresRegistrarRequest() {
    persistResource(
        domain.asBuilder().setStatusValues(ImmutableSet.of(SERVER_UPDATE_PROHIBITED)).build());

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    runCommandForced(
                        "--client=NewRegistrar",
                        "--add_nameservers=ns2.zdns.google",
                        "--superuser",
                        "--force_update_prohibited",
                        "--reason=Testing",
                        "example.tld")))
        .hasMessageThat()
        .isEqualTo("--registrar_request is required when --force_update_prohibited is specified");
  }

  @Test
  void testFailure_forceUpdateProhibited_cannotRemoveRegistryLockStatusesViaRemoveFlag() {
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(
                ImmutableSet.of(
                    SERVER_DELETE_PROHIBITED, SERVER_TRANSFER_PROHIBITED, SERVER_UPDATE_PROHIBITED))
            .build());

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    runCommandForced(
                        "--client=NewRegistrar",
                        "--remove_statuses=serverDeleteProhibited",
                        "--superuser",
                        "--force_update_prohibited",
                        "--reason=Testing",
                        "--registrar_request=false",
                        "example.tld")))
        .hasMessageThat()
        .isEqualTo(
            "Cannot remove registry lock statuses ([SERVER_DELETE_PROHIBITED]) with"
                + " --force_update_prohibited on domain 'example.tld'. Limit --remove_statuses to"
                + " non-lock statuses, or use unlock_domain or update_server_locks to remove"
                + " server locks.");
  }

  @Test
  void testFailure_forceUpdateProhibited_cannotRemoveRegistryLockStatusesViaStatusesFlag() {
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(
                ImmutableSet.of(
                    SERVER_DELETE_PROHIBITED, SERVER_TRANSFER_PROHIBITED, SERVER_UPDATE_PROHIBITED))
            .build());

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    runCommandForced(
                        "--client=NewRegistrar",
                        "--statuses=serverHold",
                        "--superuser",
                        "--force_update_prohibited",
                        "--reason=Testing",
                        "--registrar_request=false",
                        "example.tld")))
        .hasMessageThat()
        .isEqualTo(
            "Cannot remove registry lock statuses ([SERVER_DELETE_PROHIBITED,"
                + " SERVER_TRANSFER_PROHIBITED, SERVER_UPDATE_PROHIBITED]) with"
                + " --force_update_prohibited on domain 'example.tld'. Use"
                + " --add_statuses/--remove_statuses to preserve existing locks (or include them"
                + " in --statuses), or use unlock_domain or update_server_locks to remove server"
                + " locks.");
  }

  @Test
  void testFailure_cantUpdateRegistryLockedDomainEvenAsSuperuser() {
    Host host = persistActiveHost("ns1.zdns.google");
    ImmutableSet<VKey<Host>> nameservers = ImmutableSet.of(host.createVKey());
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(ImmutableSet.of(SERVER_UPDATE_PROHIBITED))
            .setNameservers(nameservers)
            .build());

    Exception e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--statuses=clientRenewProhibited,serverHold",
                    "--superuser",
                    "example.tld"));
    assertThat(e)
        .hasMessageThat()
        .contains("The domain 'example.tld' has status SERVER_UPDATE_PROHIBITED.");
  }

  @Test
  void testFailure_cantUpdatePendingDeleteDomainEvenAsSuperuser_withoutPassingOverrideFlag() {
    Host host = persistActiveHost("ns1.zdns.google");
    ImmutableSet<VKey<Host>> nameservers = ImmutableSet.of(host.createVKey());
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(ImmutableSet.of(PENDING_DELETE))
            .setNameservers(nameservers)
            .build());

    Exception e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--statuses=clientRenewProhibited,serverHold",
                    "--superuser",
                    "example.tld"));
    assertThat(e).hasMessageThat().contains("The domain 'example.tld' has status PENDING_DELETE.");
  }

  @Test
  void testFailure_duplicateDomains() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--password=2fooBAR",
                    "example.tld",
                    "example.tld"));
    assertThat(thrown).hasMessageThat().contains("Duplicate arguments found");
  }

  @Test
  void testFailure_missingDomain() {
    ParameterException thrown =
        assertThrows(
            ParameterException.class,
            () -> runCommandForced("--client=NewRegistrar", "--password=2fooBAR"));
    assertThat(thrown).hasMessageThat().contains("Main parameters are required");
  }

  @Test
  void testFailure_missingClientId() {
    ParameterException thrown =
        assertThrows(
            ParameterException.class, () -> runCommandForced("--password=2fooBAR", "example.tld"));
    assertThat(thrown).hasMessageThat().contains("--client");
  }

  @Test
  void testFailure_addTooManyNameServers() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_nameservers=ns1.zdns.google,ns2.zdns.google,ns3.zdns.google,ns4.zdns.google,"
                        + "ns5.zdns.google,ns6.zdns.google,ns7.zdns.google,ns8.zdns.google,"
                        + "ns9.zdns.google,ns10.zdns.google,ns11.zdns.google,ns12.zdns.google,"
                        + "ns13.zdns.google,ns14.zdns.google",
                    "--add_statuses=serverDeleteProhibited",
                    "example.tld"));
    assertThat(thrown).hasMessageThat().contains("You can add at most 13 nameservers");
  }

  @Test
  void testFailure_providedNameserversAndAddNameservers() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_nameservers=ns1.zdns.google",
                    "--nameservers=ns2.zdns.google,ns3.zdns.google",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the nameservers flag, "
                + "you cannot use the add_nameservers and remove_nameservers flags.");
  }

  @Test
  void testFailure_providedNameserversAndRemoveNameservers() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--remove_nameservers=ns1.zdns.google",
                    "--nameservers=ns2.zdns.google,ns3.zdns.google",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the nameservers flag, "
                + "you cannot use the add_nameservers and remove_nameservers flags.");
  }

  @Test
  void testFailure_providedStatusesAndAddStatuses() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_statuses=serverHold",
                    "--statuses=crr-serverHold",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the statuses flag, "
                + "you cannot use the add_statuses and remove_statuses flags.");
  }

  @Test
  void testFailure_providedStatusesAndRemoveStatuses() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--remove_statuses=serverHold",
                    "--statuses=crr-serverHold",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the statuses flag, "
                + "you cannot use the add_statuses and remove_statuses flags.");
  }

  @Test
  void testFailure_invalidDsRecordAlgorithm() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_ds_records=1 299 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "example.tld"));
    assertThat(thrown).hasMessageThat().isEqualTo("DS record uses an unrecognized algorithm: 299");
  }

  @Test
  void testFailure_invalidDsRecordDigestType() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_ds_records=1 2 3"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "example.tld"));
    assertThat(thrown).hasMessageThat().isEqualTo("DS record uses an unrecognized digest type: 3");
  }

  @Test
  void testFailure_forbiddenDsRecordAlgorithm() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_ds_records=1 1 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "example.tld"));
    assertThat(thrown).hasMessageThat().isEqualTo("DS record uses an unrecognized algorithm: 1");
  }

  @Test
  void testFailure_invalidDigestLength() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar", "--ds_records=1 2 2 abcd", "example.tld"));
    assertThat(thrown).hasMessageThat().isEqualTo("DS record has an invalid digest length: ABCD");
  }

  @Test
  void testFailure_provideDsRecordsAndAddDsRecords() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_ds_records=1 2 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "--ds_records=4 8 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the ds_records or clear_ds_records flags, "
                + "you cannot use the add_ds_records and remove_ds_records flags.");
  }

  @Test
  void testFailure_provideDsRecordsAndRemoveDsRecords() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--remove_ds_records=7 8 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "--ds_records=4 8 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the ds_records or clear_ds_records flags, "
                + "you cannot use the add_ds_records and remove_ds_records flags.");
  }

  @Test
  void testFailure_clearDsRecordsAndAddDsRecords() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--add_ds_records=1 2 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "--clear_ds_records",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the ds_records or clear_ds_records flags, "
                + "you cannot use the add_ds_records and remove_ds_records flags.");
  }

  @Test
  void testFailure_clearDsRecordsAndRemoveDsRecords() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--remove_ds_records=7 8 2"
                        + " D4B7D520E7BB5F0F67674A0CCEB1E3E0614B93C4F9E99B8383F6A1E4469DA50A",
                    "--clear_ds_records",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "If you provide the ds_records or clear_ds_records flags, "
                + "you cannot use the add_ds_records and remove_ds_records flags.");
  }

  @Test
  void testSuccess_setStatuses_preservesActiveCustomerLockWithTrackedHold() throws Exception {
    Host host = persistActiveHost("ns1.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(ImmutableSet.of(host.createVKey()))
            .setStatusValues(
                ImmutableSet.of(
                    StatusValue.CLIENT_HOLD,
                    SERVER_HOLD,
                    SERVER_DELETE_PROHIBITED,
                    SERVER_TRANSFER_PROHIBITED,
                    SERVER_UPDATE_PROHIBITED))
            .build());
    saveVerifiedLock(domain, domain.getCurrentSponsorRegistrarId(), false);
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        Instant.parse("2022-09-01T00:00:00.000Z"),
                        "hold")));

    runCommandForced(
        "--client=NewRegistrar",
        "--superuser",
        "--force_update_prohibited",
        "--reason=Clear serverHold only",
        "--registrar_request=false",
        "--statuses=clientHold",
        "example.tld");

    eppVerifier
        .expectSuperuser()
        .verifySentContents(
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
              <command>
                <update>
                  <domain:update xmlns:domain="urn:ietf:params:xml:ns:domain-1.0">
                    <domain:name>example.tld</domain:name>
                    <domain:rem>
                      <domain:status s="serverHold"/>
                    </domain:rem>
                  </domain:update>
                </update>
                <extension>
                  <metadata:metadata xmlns:metadata="urn:google:params:xml:ns:metadata-1.0">
                    <metadata:reason>Clear serverHold only</metadata:reason>
                    <metadata:requestedByRegistrar>false</metadata:requestedByRegistrar>
                  </metadata:metadata>
                </extension>
                <clTRID>RegistryTool</clTRID>
              </command>
            </epp>
            """)
        .verifyNoMoreSent();
  }

  @Test
  void testSuccess_setStatuses_partialServerDeleteProhibitedWithoutCustomerLock_isRemoved()
      throws Exception {
    Host host = persistActiveHost("ns1.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(ImmutableSet.of(host.createVKey()))
            .setStatusValues(
                ImmutableSet.of(StatusValue.CLIENT_HOLD, SERVER_HOLD, SERVER_DELETE_PROHIBITED))
            .build());
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        Instant.parse("2022-09-01T00:00:00.000Z"),
                        "hold")));

    runCommandForced(
        "--client=NewRegistrar",
        "--superuser",
        "--reason=Clear partial lock and hold",
        "--registrar_request=false",
        "--statuses=clientHold",
        "example.tld");

    eppVerifier
        .expectSuperuser()
        .verifySentContents(
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
              <command>
                <update>
                  <domain:update xmlns:domain="urn:ietf:params:xml:ns:domain-1.0">
                    <domain:name>example.tld</domain:name>
                    <domain:rem>
                      <domain:status s="serverDeleteProhibited"/>
                      <domain:status s="serverHold"/>
                    </domain:rem>
                  </domain:update>
                </update>
                <extension>
                  <metadata:metadata xmlns:metadata="urn:google:params:xml:ns:metadata-1.0">
                    <metadata:reason>Clear partial lock and hold</metadata:reason>
                    <metadata:requestedByRegistrar>false</metadata:requestedByRegistrar>
                  </metadata:metadata>
                </extension>
                <clTRID>RegistryTool</clTRID>
              </command>
            </epp>
            """)
        .verifyNoMoreSent();
  }

  @Test
  void testFailure_setStatuses_preBackfillSuperuserLockWithTrackedHold_rejectedByForce() {
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(
                ImmutableSet.of(
                    SERVER_HOLD,
                    SERVER_DELETE_PROHIBITED,
                    SERVER_TRANSFER_PROHIBITED,
                    SERVER_UPDATE_PROHIBITED))
            .build());
    saveVerifiedLock(domain, domain.getCurrentSponsorRegistrarId(), true);
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        Instant.parse("2022-09-01T00:00:00.000Z"),
                        "hold")));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--superuser",
                    "--force_update_prohibited",
                    "--reason=Attempt remove pre-backfill superuser lock",
                    "--registrar_request=false",
                    "--statuses=serverHold",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "Cannot remove registry lock statuses ([SERVER_DELETE_PROHIBITED,"
                + " SERVER_TRANSFER_PROHIBITED, SERVER_UPDATE_PROHIBITED])");
  }

  @Test
  void testFailure_setStatuses_withAdminRow_stillRejectsLockStatusRemovalUnderForce() {
    persistResource(
        domain
            .asBuilder()
            .setStatusValues(ImmutableSet.of(SERVER_HOLD, SERVER_UPDATE_PROHIBITED))
            .build());
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableSet.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_HOLD,
                            "admin@example.com",
                            Instant.parse("2022-09-01T00:00:00.000Z"),
                            "hold"),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_UPDATE_PROHIBITED,
                            "admin@example.com",
                            Instant.parse("2022-09-01T00:00:00.000Z"),
                            "lock"))));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runCommandForced(
                    "--client=NewRegistrar",
                    "--superuser",
                    "--force_update_prohibited",
                    "--reason=Attempt remove lock",
                    "--registrar_request=false",
                    "--statuses=serverHold",
                    "example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Cannot remove registry lock statuses ([SERVER_UPDATE_PROHIBITED])");
  }

  @Test
  void testSuccess_setStatuses_skipsAlreadyPresentServerStatusesNotInAdminTable() throws Exception {
    Host host = persistActiveHost("ns1.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(ImmutableSet.of(host.createVKey()))
            .setStatusValues(
                ImmutableSet.of(
                    SERVER_HOLD,
                    SERVER_DELETE_PROHIBITED,
                    SERVER_TRANSFER_PROHIBITED,
                    SERVER_UPDATE_PROHIBITED))
            .build());
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        Instant.parse("2022-09-01T00:00:00.000Z"),
                        "hold")));

    runCommandForced(
        "--client=NewRegistrar",
        "--superuser",
        "--force_update_prohibited",
        "--reason=Add renew prohibited",
        "--registrar_request=false",
        "--statuses=serverHold,serverDeleteProhibited,serverTransferProhibited,"
            + "serverUpdateProhibited,serverRenewProhibited",
        "example.tld");

    eppVerifier
        .expectSuperuser()
        .verifySentContents(
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
              <command>
                <update>
                  <domain:update xmlns:domain="urn:ietf:params:xml:ns:domain-1.0">
                    <domain:name>example.tld</domain:name>
                    <domain:add>
                      <domain:status s="serverRenewProhibited"/>
                    </domain:add>
                  </domain:update>
                </update>
                <extension>
                  <metadata:metadata xmlns:metadata="urn:google:params:xml:ns:metadata-1.0">
                    <metadata:reason>Add renew prohibited</metadata:reason>
                    <metadata:requestedByRegistrar>false</metadata:requestedByRegistrar>
                  </metadata:metadata>
                </extension>
                <clTRID>RegistryTool</clTRID>
              </command>
            </epp>
            """)
        .verifyNoMoreSent();
  }

  @Test
  void testSuccess_setStatuses_skipsStaleAdminRowAbsentFromDomain() throws Exception {
    Host host = persistActiveHost("ns1.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(ImmutableSet.of(host.createVKey()))
            .setStatusValues(ImmutableSet.of(StatusValue.CLIENT_HOLD, SERVER_HOLD))
            .build());
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableSet.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_HOLD,
                            "admin@example.com",
                            Instant.parse("2022-09-01T00:00:00.000Z"),
                            "hold"),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_RENEW_PROHIBITED,
                            "admin@example.com",
                            Instant.parse("2022-09-01T00:00:00.000Z"),
                            "stale"))));

    runCommandForced(
        "--client=NewRegistrar",
        "--superuser",
        "--reason=Clear hold only",
        "--registrar_request=false",
        "--statuses=clientHold",
        "example.tld");

    eppVerifier
        .expectSuperuser()
        .verifySentContents(
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
              <command>
                <update>
                  <domain:update xmlns:domain="urn:ietf:params:xml:ns:domain-1.0">
                    <domain:name>example.tld</domain:name>
                    <domain:rem>
                      <domain:status s="serverHold"/>
                    </domain:rem>
                  </domain:update>
                </update>
                <extension>
                  <metadata:metadata xmlns:metadata="urn:google:params:xml:ns:metadata-1.0">
                    <metadata:reason>Clear hold only</metadata:reason>
                    <metadata:requestedByRegistrar>false</metadata:requestedByRegistrar>
                  </metadata:metadata>
                </extension>
                <clTRID>RegistryTool</clTRID>
              </command>
            </epp>
            """)
        .verifyNoMoreSent();
  }

  @Test
  void testSuccess_setStatuses_addsRequestedServerStatusEvenIfStaleAdminRowExists()
      throws Exception {
    Host host = persistActiveHost("ns1.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(ImmutableSet.of(host.createVKey()))
            .setStatusValues(ImmutableSet.of(SERVER_HOLD))
            .build());
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableSet.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_HOLD,
                            "admin@example.com",
                            Instant.parse("2022-09-01T00:00:00.000Z"),
                            "hold"),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_RENEW_PROHIBITED,
                            "admin@example.com",
                            Instant.parse("2022-09-01T00:00:00.000Z"),
                            "stale"))));

    runCommandForced(
        "--client=NewRegistrar",
        "--superuser",
        "--reason=Re-enforce renew prohibited",
        "--registrar_request=false",
        "--statuses=serverHold,serverRenewProhibited",
        "example.tld");

    eppVerifier
        .expectSuperuser()
        .verifySentContents(
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
              <command>
                <update>
                  <domain:update xmlns:domain="urn:ietf:params:xml:ns:domain-1.0">
                    <domain:name>example.tld</domain:name>
                    <domain:add>
                      <domain:status s="serverRenewProhibited"/>
                    </domain:add>
                  </domain:update>
                </update>
                <extension>
                  <metadata:metadata xmlns:metadata="urn:google:params:xml:ns:metadata-1.0">
                    <metadata:reason>Re-enforce renew prohibited</metadata:reason>
                    <metadata:requestedByRegistrar>false</metadata:requestedByRegistrar>
                  </metadata:metadata>
                </extension>
                <clTRID>RegistryTool</clTRID>
              </command>
            </epp>
            """)
        .verifyNoMoreSent();
  }

  @Test
  void testSuccess_setStatuses_removesUnbackfilledNonLockServerStatusWhenAnotherAdminRowExists()
      throws Exception {
    Host host = persistActiveHost("ns1.zdns.google");
    persistResource(
        domain
            .asBuilder()
            .setNameservers(ImmutableSet.of(host.createVKey()))
            .setStatusValues(
                ImmutableSet.of(
                    StatusValue.CLIENT_HOLD,
                    SERVER_HOLD,
                    SERVER_RENEW_PROHIBITED,
                    SERVER_DELETE_PROHIBITED,
                    SERVER_TRANSFER_PROHIBITED,
                    SERVER_UPDATE_PROHIBITED))
            .build());
    // Only SERVER_HOLD is tracked in DomainAdminServerStatus; SERVER_RENEW_PROHIBITED is an
    // unbackfilled non-lock server status, while the 3 REGISTRY_LOCK_STATUSES are customer-owned.
    saveVerifiedLock(domain, domain.getCurrentSponsorRegistrarId(), false);
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        Instant.parse("2022-09-01T00:00:00.000Z"),
                        "hold")));

    runCommandForced(
        "--client=NewRegistrar",
        "--superuser",
        "--force_update_prohibited",
        "--reason=Clear non-lock holds",
        "--registrar_request=false",
        "--statuses=clientHold",
        "example.tld");

    eppVerifier
        .expectSuperuser()
        .verifySentContents(
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <epp xmlns="urn:ietf:params:xml:ns:epp-1.0">
              <command>
                <update>
                  <domain:update xmlns:domain="urn:ietf:params:xml:ns:domain-1.0">
                    <domain:name>example.tld</domain:name>
                    <domain:rem>
                      <domain:status s="serverHold"/>
                      <domain:status s="serverRenewProhibited"/>
                    </domain:rem>
                  </domain:update>
                </update>
                <extension>
                  <metadata:metadata xmlns:metadata="urn:google:params:xml:ns:metadata-1.0">
                    <metadata:reason>Clear non-lock holds</metadata:reason>
                    <metadata:requestedByRegistrar>false</metadata:requestedByRegistrar>
                  </metadata:metadata>
                </extension>
                <clTRID>RegistryTool</clTRID>
              </command>
            </epp>
            """)
        .verifyNoMoreSent();
  }

  private static void saveVerifiedLock(Domain target, String registrarId, boolean isSuperuser) {
    saveRegistryLock(
        new RegistryLock.Builder()
            .setRepoId(target.getRepoId())
            .setDomainName(target.getDomainName())
            .setRegistrarId(registrarId)
            .setRegistryLockEmail(isSuperuser ? null : "user@example.com")
            .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .isSuperuser(isSuperuser)
            .setLockCompletionTime(Instant.parse("2022-08-01T00:00:00.000Z"))
            .build());
  }
}
