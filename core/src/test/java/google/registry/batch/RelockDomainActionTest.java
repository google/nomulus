// Copyright 2020 The Nomulus Authors. All Rights Reserved.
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

package google.registry.batch;

import static com.google.common.collect.Sets.union;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.batch.AsyncTaskEnqueuer.QUEUE_ASYNC_ACTIONS;
import static google.registry.model.eppcommon.StatusValue.PENDING_DELETE;
import static google.registry.model.eppcommon.StatusValue.PENDING_TRANSFER;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_RENEW_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTlds;
import static google.registry.testing.DatabaseHelper.deleteTestDomain;
import static google.registry.testing.DatabaseHelper.loadByEntity;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistActiveHost;
import static google.registry.testing.DatabaseHelper.persistDomainAsDeleted;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.getMostRecentVerifiedRegistryLockByRepoId;
import static google.registry.testing.SqlHelper.getRegistryLockByRevisionId;
import static google.registry.testing.SqlHelper.getRegistryLockByVerificationCode;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static jakarta.servlet.http.HttpServletResponse.SC_NO_CONTENT;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.google.cloud.tasks.v2.HttpMethod;
import com.google.common.collect.ImmutableSet;
import google.registry.groups.GmailClient;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.host.Host;
import google.registry.model.registrar.Registrar;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.CloudTasksHelper;
import google.registry.testing.CloudTasksHelper.TaskMatcher;
import google.registry.testing.DatabaseHelper;
import google.registry.testing.DeterministicStringGenerator;
import google.registry.testing.FakeClock;
import google.registry.testing.FakeResponse;
import google.registry.tools.DomainLockUtils;
import google.registry.util.EmailMessage;
import google.registry.util.StringGenerator.Alphabets;
import jakarta.mail.internet.InternetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Unit tests for {@link RelockDomainAction}. */
@ExtendWith(MockitoExtension.class)
public class RelockDomainActionTest {

  private static final String DOMAIN_NAME = "example.tld";
  private static final String CLIENT_ID = "TheRegistrar";
  private static final String LOCK_EMAIL_ADDRESS = "Marla.Singer.RegistryLock@crr.com";

  private final FakeResponse response = new FakeResponse();
  private final FakeClock clock = new FakeClock(Instant.parse("2015-05-18T12:34:56Z"));
  private final CloudTasksHelper cloudTasksHelper = new CloudTasksHelper(clock);
  private final DomainLockUtils domainLockUtils =
      new DomainLockUtils(
          new DeterministicStringGenerator(Alphabets.BASE_58),
          "adminreg",
          cloudTasksHelper.getTestCloudTasksUtils());

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().buildIntegrationTestExtension();

  private Domain domain;
  private RegistryLock oldLock;
  @Mock private GmailClient gmailClient;
  private RelockDomainAction action;

  @BeforeEach
  void beforeEach() throws Exception {
    createTlds("tld", "net");
    Host host = persistActiveHost("ns1.example.net");
    domain = persistResource(DatabaseHelper.newDomain(DOMAIN_NAME, host));

    oldLock =
        domainLockUtils.administrativelyApplyLock(
            DOMAIN_NAME, CLIENT_ID, LOCK_EMAIL_ADDRESS, false);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    oldLock =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, CLIENT_ID, false, Optional.empty());
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);

    action = createAction(oldLock.getRevisionId());
  }

  @AfterEach
  void afterEach() {
    verifyNoMoreInteractions(gmailClient);
  }

  @Test
  void testLock() {
    action.run();
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);

    // the old lock should have a reference to the relock
    RegistryLock newLock = getMostRecentVerifiedRegistryLockByRepoId(domain.getRepoId()).get();
    assertThat(getRegistryLockByVerificationCode(oldLock.getVerificationCode()).get().getRelock())
        .isEqualTo(newLock);
  }

  @Test
  void testFailure_unknownCode() throws Exception {
    action = createAction(12128675309L);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload()).isEqualTo("Re-lock failed: Unknown revision ID 12128675309");
    assertTaskEnqueued(1, 12128675309L, Duration.ofMinutes(10)); // should retry, transient
  }

  @Test
  void testFailure_pendingDelete() throws Exception {
    persistResource(domain.asBuilder().setStatusValues(ImmutableSet.of(PENDING_DELETE)).build());
    action.run();
    String expectedFailureMessage = "Domain example.tld has a pending delete.";
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo(String.format("Re-lock failed: %s", expectedFailureMessage));
    assertNonTransientFailureEmail(expectedFailureMessage);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_pendingTransfer() throws Exception {
    persistResource(domain.asBuilder().setStatusValues(ImmutableSet.of(PENDING_TRANSFER)).build());
    action.run();
    String expectedFailureMessage = "Domain example.tld has a pending transfer.";
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo(String.format("Re-lock failed: %s", expectedFailureMessage));
    assertNonTransientFailureEmail(expectedFailureMessage);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_domainAlreadyLocked() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, CLIENT_ID, null, true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo("Domain example.tld is already manually re-locked, skipping automated re-lock.");
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_domainDeleted() throws Exception {
    persistDomainAsDeleted(domain, clock.now());
    action.run();
    String expectedFailureMessage = "Domain example.tld has been deleted.";
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo(String.format("Re-lock failed: %s", expectedFailureMessage));
    assertNonTransientFailureEmail(expectedFailureMessage);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_domainTransferred() throws Exception {
    persistResource(
        domain.asBuilder().setPersistedCurrentSponsorRegistrarId("NewRegistrar").build());
    action.run();
    String expectedFailureMessage =
        "Domain example.tld has been transferred from registrar TheRegistrar to registrar "
            + "NewRegistrar since the unlock.";
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo(String.format("Re-lock failed: %s", expectedFailureMessage));
    assertNonTransientFailureEmail(expectedFailureMessage);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  public void testFailure_transientFailure_enqueuesTask() {
    // Hard-delete the domain to simulate a DB failure
    deleteTestDomain(domain, clock.now());
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    // Cannot assert the entire payload status since the Java object ID will vary
    assertThat(response.getPayload()).startsWith("Re-lock failed: VKey");
    assertTaskEnqueued(1);
  }

  @Test
  void testFailure_sufficientTransientFailures_sendsEmail() throws Exception {
    // Hard-delete the domain to simulate a DB failure
    deleteTestDomain(domain, clock.now());
    action = createAction(oldLock.getRevisionId(), RelockDomainAction.FAILURES_BEFORE_EMAIL);
    action.run();
    assertTaskEnqueued(RelockDomainAction.FAILURES_BEFORE_EMAIL + 1);
    assertTransientFailureEmail();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    // Cannot assert the entire payload status since the Java object ID will vary
    assertThat(response.getPayload()).startsWith("Re-lock failed: VKey");
  }

  @Test
  void testSuccess_afterSufficientFailures_sendsEmail() throws Exception {
    action = createAction(oldLock.getRevisionId(), RelockDomainAction.FAILURES_BEFORE_EMAIL + 1);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertSuccessEmailSent();
  }

  @Test
  void testFailure_relockAlreadySet() {
    RegistryLock newLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, CLIENT_ID, null, true);
    saveRegistryLock(oldLock.asBuilder().setRelock(newLock).build());
    // Save the domain without the lock statuses so that we pass that check in the action
    persistResource(domain.asBuilder().setStatusValues(ImmutableSet.of()).build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo("Domain example.tld is already manually re-locked, skipping automated re-lock.");
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_slowsDown() throws Exception {
    deleteTestDomain(domain, clock.now());
    action = createAction(oldLock.getRevisionId(), RelockDomainAction.ATTEMPTS_BEFORE_SLOWDOWN);
    action.run();
    assertTaskEnqueued(
        RelockDomainAction.ATTEMPTS_BEFORE_SLOWDOWN + 1,
        oldLock.getRevisionId(),
        Duration.ofHours(1));
  }

  @ParameterizedTest
  @MethodSource("provideDisallowedRelockStatuses")
  void testFailure_serverStatus_nonRetryable(ImmutableSet<StatusValue> statuses) throws Exception {
    persistResource(loadByEntity(domain).asBuilder().addStatusValues(statuses).build());
    assertNonRetryableFailure(
        "Domain example.tld cannot be re-locked while server statuses are present.");
  }

  @SuppressWarnings("unused")
  static Stream<ImmutableSet<StatusValue>> provideDisallowedRelockStatuses() {
    return Stream.of(
        ImmutableSet.of(SERVER_HOLD),
        ImmutableSet.of(SERVER_UPDATE_PROHIBITED),
        REGISTRY_LOCK_STATUSES,
        union(REGISTRY_LOCK_STATUSES, ImmutableSet.of(SERVER_HOLD, SERVER_RENEW_PROHIBITED))
            .immutableCopy());
  }

  @ParameterizedTest
  @CsvSource({
    "DISABLED, true, Registrar TheRegistrar is not live.",
    "ACTIVE, false, Registry lock not allowed for registrar TheRegistrar.",
  })
  void testFailure_disallowedRegistrar_nonRetryable(
      Registrar.State state, boolean allowed, String expectedFailureMessage) throws Exception {
    persistResource(
        loadRegistrar(CLIENT_ID)
            .asBuilder()
            .setState(state)
            .setRegistryLockAllowed(allowed)
            .build());
    assertNonRetryableFailure(expectedFailureMessage);
  }

  @Test
  void testSuccess_superuserRelock_allowsServerHoldAndDisallowedRegistrar() throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    persistResource(loadByEntity(domain).asBuilder().addStatusValue(SERVER_HOLD).build());
    persistResource(
        loadRegistrar(CLIENT_ID)
            .asBuilder()
            .setState(Registrar.State.DISABLED)
            .setRegistryLockAllowed(false)
            .build());

    runRelock(adminUnlock);
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_superuserRelock_overridesInterveningCustomerLock() throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    RegistryLock customerLock =
        domainLockUtils.administrativelyApplyLock(
            DOMAIN_NAME, CLIENT_ID, LOCK_EMAIL_ADDRESS, false);

    runRelock(adminUnlock);

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    RegistryLock activeLock = getMostRecentVerifiedRegistryLockByRepoId(domain.getRepoId()).get();
    assertThat(activeLock.isSuperuser()).isTrue();
    assertThat(
            getRegistryLockByRevisionId(customerLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isPresent();
    assertThat(getRegistryLockByRevisionId(adminUnlock.getRevisionId()).get().getRelock())
        .isEqualTo(activeLock);
  }

  @Test
  void testSuccess_superuserRelock_appliesOverSuspensionStatuses() throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    persistResource(
        loadByEntity(domain)
            .asBuilder()
            .addStatusValues(REGISTRY_LOCK_STATUSES)
            .addStatusValue(SERVER_HOLD)
            .addStatusValue(SERVER_RENEW_PROHIBITED)
            .build());

    runRelock(adminUnlock);

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(getMostRecentVerifiedRegistryLockByRepoId(domain.getRepoId()).get().isSuperuser())
        .isTrue();
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeast(SERVER_HOLD, SERVER_RENEW_PROHIBITED);
  }

  @Test
  void testSuccess_superuserRelock_skipsWhenAnotherSuperuserLockIsActive() throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    saveRegistryLock(
        new RegistryLock.Builder()
            .setRepoId(domain.getRepoId())
            .setDomainName(DOMAIN_NAME)
            .setRegistrarId(CLIENT_ID)
            .setVerificationCode("999999999ABCDEFGHJKLMNPQRSTUVWXY")
            .isSuperuser(true)
            .setLockCompletionTime(Instant.parse("2015-05-18T12:34:56Z"))
            .build());
    persistResource(
        loadByEntity(domain).asBuilder().addStatusValues(REGISTRY_LOCK_STATUSES).build());

    runRelock(adminUnlock);

    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo("Domain example.tld is already manually re-locked, skipping automated re-lock.");
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_relockAfterTwoStepAdminUnlockOfCustomerLock_enforcesNonSuperuserGuards()
      throws Exception {
    RegistryLock unlocked = createAdminTwoStepUnlockOfCustomerLock();
    persistResource(loadByEntity(domain).asBuilder().addStatusValue(SERVER_HOLD).build());

    action = createAction(unlocked.getRevisionId());
    assertNonRetryableFailure(
        "Domain example.tld cannot be re-locked while server statuses are present.");
  }

  @Test
  void testSuccess_relockAfterTwoStepAdminUnlockOfCustomerLock_relocksAsNonSuperuser()
      throws Exception {
    RegistryLock unlocked = createAdminTwoStepUnlockOfCustomerLock();

    runRelock(unlocked);

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    RegistryLock activeLock = getMostRecentVerifiedRegistryLockByRepoId(domain.getRepoId()).get();
    assertThat(activeLock.isSuperuser()).isFalse();
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_superuserRelock_cliAdminRegLockWithNullEmail() throws Exception {
    RegistryLock unlocked = createCliAdminUnlockWithNullEmail();

    runRelock(unlocked);

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    RegistryLock activeLock = getMostRecentVerifiedRegistryLockByRepoId(domain.getRepoId()).get();
    assertThat(activeLock.isSuperuser()).isTrue();
    assertThat(activeLock.getRegistrarId()).isEqualTo("adminreg");
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_superuserRelock_cliAdminRegLockWithNullEmail_alertsAlertAddress()
      throws Exception {
    RegistryLock unlocked = createCliAdminUnlockWithNullEmail();
    persistResource(loadByEntity(domain).asBuilder().addStatusValue(PENDING_DELETE).build());

    runRelock(unlocked);

    String expectedFailureMessage = "Domain example.tld has a pending delete.";
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo(String.format("Re-lock failed: %s", expectedFailureMessage));
    assertFailureEmailWithBody(
        String.format(
            """
            There was an error when automatically re-locking example.tld. Error message: %s

            Please contact support at support@example.com if you have any questions.\
            """,
            expectedFailureMessage),
        ImmutableSet.of(new InternetAddress("alerts@example.com")));
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testSuccess_superuserRelock_ignoresStaleOlderUnclosedSuperuserLock() throws Exception {
    Instant lockTime = Instant.parse("2015-05-18T12:34:56Z");
    RegistryLock staleOldLock =
        saveRegistryLock(
            new RegistryLock.Builder()
                .setRepoId(domain.getRepoId())
                .setDomainName(DOMAIN_NAME)
                .setRegistrarId(CLIENT_ID)
                .setVerificationCode("888888888ABCDEFGHJKLMNPQRSTUVWXY")
                .isSuperuser(true)
                .setLockCompletionTime(lockTime)
                .build());
    RegistryLock newerAdminUnlock =
        saveRegistryLock(
            new RegistryLock.Builder()
                .setRepoId(domain.getRepoId())
                .setDomainName(DOMAIN_NAME)
                .setRegistrarId(CLIENT_ID)
                .setVerificationCode("999999999ABCDEFGHJKLMNPQRSTUVWXY")
                .isSuperuser(true)
                .setLockCompletionTime(lockTime)
                .setUnlockRequestTime(lockTime)
                .setUnlockCompletionTime(lockTime)
                .build());
    persistResource(
        loadByEntity(domain).asBuilder().addStatusValues(REGISTRY_LOCK_STATUSES).build());

    runRelock(newerAdminUnlock);

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    RegistryLock activeLock = getMostRecentVerifiedRegistryLockByRepoId(domain.getRepoId()).get();
    assertThat(activeLock.getRevisionId()).isGreaterThan(newerAdminUnlock.getRevisionId());
    assertThat(
            getRegistryLockByRevisionId(staleOldLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isPresent();
    assertThat(getRegistryLockByRevisionId(newerAdminUnlock.getRevisionId()).get().getRelock())
        .isEqualTo(activeLock);
  }

  @Test
  void testSuccess_superuserRelock_afterInterveningCustomerLockUnlock_linksAdminUnlock()
      throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, CLIENT_ID, LOCK_EMAIL_ADDRESS, false);
    domainLockUtils.administrativelyApplyUnlock(DOMAIN_NAME, CLIENT_ID, false, Optional.empty());

    runRelock(adminUnlock);

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    RegistryLock activeLock = getMostRecentVerifiedRegistryLockByRepoId(domain.getRepoId()).get();
    assertThat(activeLock.isSuperuser()).isTrue();
    assertThat(getRegistryLockByRevisionId(adminUnlock.getRevisionId()).get().getRelock())
        .isEqualTo(activeLock);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void testSuccess_relock_skipsWhenUnlinkedNewerUnlockedSuperuserLockExists(boolean isSuperuser)
      throws Exception {
    RegistryLock unlockToRelock = isSuperuser ? createAdminUnlock() : oldLock;
    Instant lockTime = Instant.parse("2015-05-18T12:34:56Z");
    // Persist a newer verified+unlocked superuser lock directly without linking relock so
    // hasVerifiedLockAfterRevision is exercised independently of oldLock.getRelock().
    saveRegistryLock(
        new RegistryLock.Builder()
            .setRepoId(domain.getRepoId())
            .setDomainName(DOMAIN_NAME)
            .setRegistrarId(CLIENT_ID)
            .setVerificationCode("777777777ABCDEFGHJKLMNPQRSTUVWXY")
            .isSuperuser(true)
            .setLockCompletionTime(lockTime)
            .setUnlockRequestTime(lockTime)
            .setUnlockCompletionTime(lockTime)
            .build());

    runRelock(unlockToRelock);

    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo("Domain example.tld is already manually re-locked, skipping automated re-lock.");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_superuserRelock_deletedAndRecreatedDomainSameName_nonRetryable()
      throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    persistDomainAsDeleted(domain, Instant.parse("2015-05-18T12:34:56Z"));
    Host host = persistActiveHost("ns2.example.net");
    Domain recreated = persistResource(DatabaseHelper.newDomain(DOMAIN_NAME, host));

    action = createAction(adminUnlock.getRevisionId());
    assertNonRetryableFailure("Domain example.tld has been deleted.");
    assertThat(loadByEntity(recreated).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_pendingLockRequest_retriesAsTransientFailure() {
    domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, CLIENT_ID, LOCK_EMAIL_ADDRESS, false);

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo(
            "Re-lock failed: A pending or completed lock action already exists for example.tld");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
    assertTaskEnqueued(1);
  }

  @Test
  void testFailure_superuserRelock_nonAdminRegTransferredDomain_nonRetryable() throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    persistResource(
        loadByEntity(domain)
            .asBuilder()
            .setPersistedCurrentSponsorRegistrarId("NewRegistrar")
            .build());

    action = createAction(adminUnlock.getRevisionId());
    assertNonRetryableFailure(
        "Domain example.tld has been transferred from registrar TheRegistrar to registrar"
            + " NewRegistrar since the unlock.");
  }

  @Test
  void testFailure_nonSuperuserRelock_blockedDefensivelyByAdminServerStatus() throws Exception {
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        Instant.parse("2015-05-18T12:34:56Z"),
                        "Hold")));
    assertNonRetryableFailure(
        "Domain example.tld cannot be re-locked while admin server statuses are present.");
  }

  @Test
  void testSuccess_superuserRelock_shadowWritesAdminServerStatusAsSystem() throws Exception {
    RegistryLock adminUnlock = createAdminUnlock();
    runRelock(adminUnlock);
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId())))
        .containsExactlyElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(
            tm()
                .transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId()))
                .stream()
                .allMatch(row -> row.getAppliedBy().equals(Optional.of("SYSTEM"))))
        .isTrue();
  }

  private RegistryLock createCliAdminUnlockWithNullEmail() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "adminreg", null, true);
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, CLIENT_ID, true, Optional.empty());
    User adminUser =
        new User.Builder()
            .setEmailAddress("admin@example.com")
            .setUserRoles(new UserRoles.Builder().setIsAdmin(true).build())
            .build();
    return domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), adminUser);
  }

  private RegistryLock createAdminTwoStepUnlockOfCustomerLock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, CLIENT_ID, LOCK_EMAIL_ADDRESS, false);
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, CLIENT_ID, true, Optional.empty());
    User adminUser =
        new User.Builder()
            .setEmailAddress("admin@example.com")
            .setUserRoles(new UserRoles.Builder().setIsAdmin(true).build())
            .build();
    return domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), adminUser);
  }

  private void runRelock(RegistryLock unlock) throws Exception {
    action = createAction(unlock.getRevisionId());
    action.run();
  }

  private RegistryLock createAdminUnlock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, CLIENT_ID, LOCK_EMAIL_ADDRESS, true);
    return domainLockUtils.administrativelyApplyUnlock(
        DOMAIN_NAME, CLIENT_ID, true, Optional.empty());
  }

  private void assertNonRetryableFailure(String expectedFailureMessage) throws Exception {
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload())
        .isEqualTo(String.format("Re-lock failed: %s", expectedFailureMessage));
    assertNonTransientFailureEmail(expectedFailureMessage);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  private void assertSuccessEmailSent() throws Exception {
    EmailMessage expectedEmail =
        EmailMessage.newBuilder()
            .setSubject("Successful re-lock of domain example.tld")
            .setBody(
                """
                The domain example.tld was successfully re-locked.

                Please contact support at support@example.com if you have any questions.\
                """)
            .setRecipients(
                ImmutableSet.of(new InternetAddress("Marla.Singer.RegistryLock@crr.com")))
            .build();
    verify(gmailClient).sendEmail(expectedEmail);
  }

  private void assertNonTransientFailureEmail(String exceptionMessage) throws Exception {
    String expectedBody =
        String.format(
            """
            There was an error when automatically re-locking example.tld. Error message: %s

            Please contact support at support@example.com if you have any questions.\
            """,
            exceptionMessage);
    assertFailureEmailWithBody(
        expectedBody, ImmutableSet.of(new InternetAddress("Marla.Singer.RegistryLock@crr.com")));
  }

  private void assertTransientFailureEmail() throws Exception {
    String expectedBody =
        "There was an unexpected error when automatically re-locking example.tld. We will continue "
            + "retrying the lock for five hours. Please contact support at support@example.com if "
            + "you have any questions";
    assertFailureEmailWithBody(
        expectedBody,
        ImmutableSet.of(
            new InternetAddress("Marla.Singer.RegistryLock@crr.com"),
            new InternetAddress("alerts@example.com")));
  }

  private void assertFailureEmailWithBody(String body, ImmutableSet<InternetAddress> recipients)
      throws Exception {
    EmailMessage expectedEmail =
        EmailMessage.newBuilder()
            .setSubject("Error re-locking domain example.tld")
            .setBody(body)
            .setRecipients(recipients)
            .build();
    verify(gmailClient).sendEmail(expectedEmail);
  }

  private void assertTaskEnqueued(int numAttempts) {
    assertTaskEnqueued(numAttempts, oldLock.getRevisionId(), Duration.ofMinutes(10));
  }

  private void assertTaskEnqueued(int numAttempts, long oldUnlockRevisionId, Duration duration) {
    cloudTasksHelper.assertTasksEnqueued(
        QUEUE_ASYNC_ACTIONS,
        new TaskMatcher()
            .path(RelockDomainAction.PATH)
            .method(HttpMethod.POST)
            .param(
                RelockDomainAction.OLD_UNLOCK_REVISION_ID_PARAM,
                String.valueOf(oldUnlockRevisionId))
            .param(RelockDomainAction.PREVIOUS_ATTEMPTS_PARAM, String.valueOf(numAttempts))
            .scheduleTime(clock.now().plus(duration)));
  }

  private RelockDomainAction createAction(Long oldUnlockRevisionId) throws Exception {
    return createAction(oldUnlockRevisionId, 0);
  }

  private RelockDomainAction createAction(Long oldUnlockRevisionId, int previousAttempts)
      throws Exception {
    InternetAddress alertRecipientAddress = new InternetAddress("alerts@example.com");
    return new RelockDomainAction(
        oldUnlockRevisionId,
        previousAttempts,
        alertRecipientAddress,
        "support@example.com",
        "adminreg",
        gmailClient,
        domainLockUtils,
        response);
  }
}
