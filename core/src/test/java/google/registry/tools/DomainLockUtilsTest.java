// Copyright 2019 The Nomulus Authors. All Rights Reserved.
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

import static com.google.common.collect.Sets.union;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.batch.AsyncTaskEnqueuer.QUEUE_ASYNC_ACTIONS;
import static google.registry.model.eppcommon.StatusValue.PENDING_DELETE;
import static google.registry.model.eppcommon.StatusValue.PENDING_TRANSFER;
import static google.registry.model.eppcommon.StatusValue.SERVER_DELETE_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_RENEW_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.assertNoBillingEvents;
import static google.registry.testing.DatabaseHelper.createTlds;
import static google.registry.testing.DatabaseHelper.getHistoryEntriesOfType;
import static google.registry.testing.DatabaseHelper.getOnlyHistoryEntryOfType;
import static google.registry.testing.DatabaseHelper.loadByEntity;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistActiveHost;
import static google.registry.testing.DatabaseHelper.persistDomainAsDeleted;
import static google.registry.testing.DatabaseHelper.persistNewRegistrar;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.getRegistryLockByRevisionId;
import static google.registry.testing.SqlHelper.getRegistryLockByVerificationCode;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.cloud.tasks.v2.HttpMethod;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import google.registry.batch.RelockDomainAction;
import google.registry.model.billing.BillingBase;
import google.registry.model.billing.BillingBase.Reason;
import google.registry.model.billing.BillingEvent;
import google.registry.model.console.RegistrarRole;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.DomainHistory;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.host.Host;
import google.registry.model.registrar.Registrar;
import google.registry.model.reporting.HistoryEntry;
import google.registry.model.tld.Tld;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.CloudTasksHelper;
import google.registry.testing.CloudTasksHelper.TaskMatcher;
import google.registry.testing.DatabaseHelper;
import google.registry.testing.DeterministicStringGenerator;
import google.registry.testing.FakeClock;
import google.registry.testing.SqlHelper;
import google.registry.util.StringGenerator.Alphabets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** Unit tests for {@link google.registry.tools.DomainLockUtils}. */
public final class DomainLockUtilsTest {

  private static final String DOMAIN_NAME = "example.tld";
  private static final String POC_ID = "marla.singer@example.com";
  private static final Instant ADMIN_STATUS_APPLIED_TIME = Instant.parse("2015-10-15T10:00:00Z");

  private static final User NON_ADMIN_USER =
      new User.Builder()
          .setEmailAddress("user@theregistrar.com")
          .setUserRoles(
              new UserRoles.Builder()
                  .setRegistrarRoles(ImmutableMap.of("TheRegistrar", RegistrarRole.PRIMARY_CONTACT))
                  .build())
          .build();

  private static final User ADMIN_USER =
      new User.Builder()
          .setEmailAddress("admin@theregistrar.com")
          .setUserRoles(new UserRoles.Builder().setIsAdmin(true).build())
          .build();

  private final FakeClock clock = new FakeClock(Instant.now());
  private DomainLockUtils domainLockUtils;
  private CloudTasksHelper cloudTasksHelper = new CloudTasksHelper(clock);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  private Domain domain;

  @BeforeEach
  void setup() {
    createTlds("tld", "net");
    Host host = persistActiveHost("ns1.example.net");
    domain = persistResource(DatabaseHelper.newDomain(DOMAIN_NAME, host));

    domainLockUtils =
        new DomainLockUtils(
            new DeterministicStringGenerator(Alphabets.BASE_58),
            "adminreg",
            cloudTasksHelper.getTestCloudTasksUtils());
  }

  @Test
  void testSuccess_createLock() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    assertNoDomainChanges();
    assertThat(lock.getLockCompletionTime().isPresent()).isFalse();
  }

  @Test
  void testSuccess_createUnlock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock lock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    assertThat(lock.getUnlockCompletionTime().isPresent()).isFalse();
  }

  @Test
  void testSuccess_createUnlock_adminUnlockingAdmin() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    RegistryLock lock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    assertThat(lock.getUnlockCompletionTime().isPresent()).isFalse();
  }

  @Test
  void testSuccess_createLock_previousLockExpired() {
    domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceBy(Duration.ofDays(1));
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER);
    verifyProperlyLockedDomain(false);
  }

  @Test
  void testSuccess_createUnlock_previousUnlockRequestExpired() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.saveNewRegistryUnlockRequest(
        DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    clock.advanceBy(Duration.ofDays(1));
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), NON_ADMIN_USER);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_applyLockDomain() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER);
    verifyProperlyLockedDomain(false);
  }

  @Test
  void testSuccess_applyUnlockDomain() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock unlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    domainLockUtils.verifyVerificationCode(unlock.getVerificationCode(), NON_ADMIN_USER);
    verifyProperlyUnlockedDomain(false);
  }

  @Test
  void testSuccess_applyAdminLock_onlyHistoryEntry() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), ADMIN_USER);
    verifyProperlyLockedDomain(true);
  }

  @Test
  void testSuccess_applyAdminUnlock_onlyHistoryEntry() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), ADMIN_USER);
    RegistryLock unlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    domainLockUtils.verifyVerificationCode(unlock.getVerificationCode(), ADMIN_USER);
    verifyProperlyUnlockedDomain(true);
  }

  @Test
  void testSuccess_administrativelyLock_nonAdmin() {
    domainLockUtils.administrativelyApplyLock(
        DOMAIN_NAME, "TheRegistrar", "Marla.Singer@crr.com", false);
    verifyProperlyLockedDomain(false);
  }

  @Test
  void testSuccess_administrativelyLock_admin() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    verifyProperlyLockedDomain(true);
  }

  @Test
  void testSuccess_administrativelyUnlock_nonAdmin() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER);
    domainLockUtils.administrativelyApplyUnlock(
        DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    verifyProperlyUnlockedDomain(false);
  }

  @Test
  void testSuccess_administrativelyUnlock_admin() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), ADMIN_USER);
    domainLockUtils.administrativelyApplyUnlock(
        DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    verifyProperlyUnlockedDomain(true);
  }

  @Test
  void testSuccess_regularLock_relockSet() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock oldLock =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    RegistryLock newLock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    newLock = domainLockUtils.verifyVerificationCode(newLock.getVerificationCode(), NON_ADMIN_USER);
    assertThat(
            getRegistryLockByRevisionId(oldLock.getRevisionId()).get().getRelock().getRevisionId())
        .isEqualTo(newLock.getRevisionId());
  }

  @Test
  void testSuccess_administrativelyLock_relockSet() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock oldLock =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    RegistryLock newLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    assertThat(
            getRegistryLockByRevisionId(oldLock.getRevisionId()).get().getRelock().getRevisionId())
        .isEqualTo(newLock.getRevisionId());
  }

  @Test
  void testSuccess_createUnlock_relockDuration() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock lock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.of(Duration.ofDays(1)));
    assertThat(lock.getRelockDuration()).hasValue(Duration.ofDays(1));
  }

  @Test
  void testSuccess_unlock_relockSubmitted() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock lock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.of(Duration.ofHours(6)));
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER);
    cloudTasksHelper.assertTasksEnqueued(
        QUEUE_ASYNC_ACTIONS,
        new TaskMatcher()
            .path(RelockDomainAction.PATH)
            .method(HttpMethod.POST)
            .service("backend")
            .param(
                RelockDomainAction.OLD_UNLOCK_REVISION_ID_PARAM,
                String.valueOf(lock.getRevisionId()))
            .param(RelockDomainAction.PREVIOUS_ATTEMPTS_PARAM, "0")
            .scheduleTime(clock.now().plus(lock.getRelockDuration().get())));
  }

  @Test
  void testSuccess_adminCanLockLockedDomain_withNoSavedLock() {
    // in the case of inconsistencies / errors, admins should have the ability to override
    // whatever statuses exist on the domain
    persistResource(domain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    RegistryLock resultLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, true);
    verifyProperlyLockedDomain(true);
    assertThat(resultLock.getLockCompletionTime()).hasValue(clock.now());
  }

  @Test
  void testSuccess_adminCanLockUnlockedDomain_withSavedLock() {
    // in the case of inconsistencies / errors, admins should have the ability to override
    // what the RegistryLock table says
    SqlHelper.saveRegistryLock(
        new RegistryLock.Builder()
            .setLockCompletionTime(clock.now())
            .setDomainName(DOMAIN_NAME)
            .setVerificationCode("hi")
            .setRegistrarId("TheRegistrar")
            .setRepoId(domain.getRepoId())
            .isSuperuser(false)
            .setRegistryLockEmail(POC_ID)
            .build());
    clock.advanceOneMilli();
    RegistryLock resultLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, true);
    verifyProperlyLockedDomain(true);
    assertThat(resultLock.getLockCompletionTime()).hasValue(clock.now());
  }

  @Test
  void testFailure_createUnlock_alreadyPendingUnlock() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER);
    domainLockUtils.saveNewRegistryUnlockRequest(
        DOMAIN_NAME, "TheRegistrar", false, Optional.empty());

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryUnlockRequest(
                    DOMAIN_NAME, "TheRegistrar", false, Optional.empty()));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("A pending unlock action already exists for example.tld");
  }

  @Test
  void testFailure_createUnlock_nonAdminUnlockingAdmin() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), ADMIN_USER);
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryUnlockRequest(
                    DOMAIN_NAME, "TheRegistrar", false, Optional.empty()));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Non-admin user cannot unlock admin-locked domain example.tld");
  }

  @Test
  void testFailure_createLock_unknownDomain() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryLockRequest(
                    "asdf.tld", "TheRegistrar", POC_ID, false));
    assertThat(thrown).hasMessageThat().isEqualTo("Domain doesn't exist");
  }

  @Test
  void testFailure_createLock_alreadyPendingLock() {
    domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryLockRequest(
                    DOMAIN_NAME, "TheRegistrar", POC_ID, false));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("A pending or completed lock action already exists for example.tld");
  }

  @Test
  void testFailure_createLock_alreadyLocked() {
    persistResource(domain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryLockRequest(
                    DOMAIN_NAME, "TheRegistrar", POC_ID, false));
    assertThat(thrown).hasMessageThat().isEqualTo("Domain example.tld is already locked");
  }

  @Test
  void testFailure_createUnlock_alreadyUnlocked() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryUnlockRequest(
                    DOMAIN_NAME, "TheRegistrar", false, Optional.empty()));
    assertThat(thrown).hasMessageThat().isEqualTo("Domain example.tld is already unlocked");
  }

  @Test
  void testFailure_applyLock_alreadyApplied() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER);
    domain = loadByEntity(domain);
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Lock/unlock with code 123456789ABCDEFGHJKLMNPQRSTUVWXY is already completed");
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyLock_expired() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceBy(Duration.ofDays(1));
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), ADMIN_USER));
    assertThat(thrown).hasMessageThat().isEqualTo("The pending lock has expired; please try again");
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyLock_nonAdmin_applyAdminLock() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER));
    assertThat(thrown).hasMessageThat().isEqualTo("Non-admin user cannot complete admin lock");
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyLock_noPermission() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    User userWithoutPermission =
        new User.Builder()
            .setEmailAddress("unauthorized@example.com")
            .setUserRoles(new UserRoles.Builder().build())
            .build();
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.verifyVerificationCode(
                    lock.getVerificationCode(), userWithoutPermission));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "User unauthorized@example.com does not have registry lock permission on registrar"
                + " TheRegistrar");
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyUnlock_noPermission() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock unlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    User userWithoutPermission =
        new User.Builder()
            .setEmailAddress("unauthorized@example.com")
            .setUserRoles(new UserRoles.Builder().build())
            .build();
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.verifyVerificationCode(
                    unlock.getVerificationCode(), userWithoutPermission));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "User unauthorized@example.com does not have registry lock permission on registrar"
                + " TheRegistrar");
  }

  @Test
  void testFailure_applyUnlock_alreadyUnlocked() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.verifyVerificationCode(lock.getVerificationCode(), NON_ADMIN_USER);
    RegistryLock unlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    domainLockUtils.verifyVerificationCode(unlock.getVerificationCode(), NON_ADMIN_USER);

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.verifyVerificationCode(
                    unlock.getVerificationCode(), NON_ADMIN_USER));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Lock/unlock with code Zabcdefghijkmnopqrstuvwxyz123456 is already completed");
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyUnlock_closedByNewerAdminLock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    clock.advanceOneMilli();
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);

    assertVerifyFails(
        unlockRequest.getVerificationCode(),
        NON_ADMIN_USER,
        String.format(
            "Lock/unlock with code %s is already completed", unlockRequest.getVerificationCode()));
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_applyUnlock_supersededByNewerPendingLock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    clock.advanceOneMilli();
    domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);

    assertVerifyFails(
        unlockRequest.getVerificationCode(),
        NON_ADMIN_USER,
        "The pending unlock on example.tld has been superseded; please request a new unlock");
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_applyUnlock_supersededByInterleavedUnlockAndLock() {
    // Lock the domain initially
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);

    // 1. Unlock A requested
    clock.advanceOneMilli();
    RegistryLock unlockA =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());

    // 2. Unlock B requested
    clock.advanceOneMilli();
    RegistryLock unlockB =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());

    // 3. Unlock B completed
    clock.advanceOneMilli();
    domainLockUtils.verifyVerificationCode(unlockB.getVerificationCode(), ADMIN_USER);

    // 4. Lock C requested
    clock.advanceOneMilli();
    RegistryLock lockC =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, true);

    // 5. Lock C applied
    clock.advanceOneMilli();
    domainLockUtils.verifyVerificationCode(lockC.getVerificationCode(), ADMIN_USER);

    // 6. Unlock A completion attempt should fail since it has been superseded -- the second unlock
    // request rewrote the verification code
    clock.advanceOneMilli();
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.verifyVerificationCode(unlockA.getVerificationCode(), ADMIN_USER));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            String.format("Invalid verification code \"%s\"", unlockA.getVerificationCode()));
  }

  @Test
  void testFailure_applyLock_alreadyLocked() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    String verificationCode = lock.getVerificationCode();
    // reload to pick up modification times, etc
    lock = getRegistryLockByVerificationCode(verificationCode).get();
    domain = persistResource(domain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> domainLockUtils.verifyVerificationCode(verificationCode, NON_ADMIN_USER));
    assertThat(thrown).hasMessageThat().isEqualTo("Domain example.tld is already locked");

    // Failure during the lock acquisition portion shouldn't affect the SQL object
    RegistryLock afterAction = getRegistryLockByVerificationCode(lock.getVerificationCode()).get();
    assertThat(afterAction).isEqualTo(lock);
    assertNoDomainChanges();
  }

  @Test
  void testEnqueueRelock() {
    RegistryLock lock =
        saveRegistryLock(
            new RegistryLock.Builder()
                .setLockCompletionTime(clock.now())
                .setUnlockRequestTime(clock.now())
                .setUnlockCompletionTime(clock.now())
                .isSuperuser(false)
                .setDomainName("example.tld")
                .setRepoId("repoId")
                .setRelockDuration(Duration.ofHours(6))
                .setRegistrarId("TheRegistrar")
                .setRegistryLockEmail("someone@example.com")
                .setVerificationCode("hi")
                .build());
    domainLockUtils.enqueueDomainRelock(lock.getRelockDuration().get(), lock.getRevisionId(), 0);
    cloudTasksHelper.assertTasksEnqueued(
        QUEUE_ASYNC_ACTIONS,
        new CloudTasksHelper.TaskMatcher()
            .path(RelockDomainAction.PATH)
            .method(HttpMethod.POST)
            .service("backend")
            .param(
                RelockDomainAction.OLD_UNLOCK_REVISION_ID_PARAM,
                String.valueOf(lock.getRevisionId()))
            .param(RelockDomainAction.PREVIOUS_ATTEMPTS_PARAM, "0")
            .scheduleTime(clock.now().plus(lock.getRelockDuration().get())));
  }

  @MockitoSettings(strictness = Strictness.LENIENT)
  @Test
  void testFailure_enqueueRelock_noDuration() {
    RegistryLock lockWithoutDuration =
        saveRegistryLock(
            new RegistryLock.Builder()
                .isSuperuser(false)
                .setDomainName("example.tld")
                .setRepoId("repoId")
                .setRegistrarId("TheRegistrar")
                .setRegistryLockEmail("someone@example.com")
                .setVerificationCode("hi")
                .build());
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> domainLockUtils.enqueueDomainRelock(lockWithoutDuration));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            String.format(
                "Lock with ID %s not configured for relock", lockWithoutDuration.getRevisionId()));
  }

  @ParameterizedTest
  @CsvSource({
    "DISABLED, true, Registrar TheRegistrar is not live",
    "ACTIVE, false, Registry lock not allowed for registrar TheRegistrar",
  })
  void testFailure_lock_disallowedRegistrar(
      Registrar.State state, boolean allowed, String expectedMessage) {
    RegistryLock pending =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    setRegistrarFlags(state, allowed);
    assertCreateLockFails("TheRegistrar", expectedMessage);
    assertVerifyFails(pending.getVerificationCode(), NON_ADMIN_USER, expectedMessage);
    assertNoDomainChanges();
  }

  @ParameterizedTest
  @CsvSource({
    "DISABLED, true, Registrar TheRegistrar is not live",
    "ACTIVE, false, Registry lock not allowed for registrar TheRegistrar",
  })
  void testFailure_unlock_disallowedRegistrar(
      Registrar.State state, boolean allowed, String expectedMessage) {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock unlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    setRegistrarFlags(state, allowed);
    assertCreateUnlockFails("TheRegistrar", false, expectedMessage);
    assertVerifyFails(unlock.getVerificationCode(), NON_ADMIN_USER, expectedMessage);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_adminLockAndUnlock_ignoresRegistrarLiveAndAllowedFlags() {
    setRegistrarFlags(Registrar.State.DISABLED, false);
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    verifyProperlyLockedDomain(true);
    domainLockUtils.administrativelyApplyUnlock(
        DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    verifyProperlyUnlockedDomain(true);
  }

  @Test
  void testFailure_nonAdminUsingAdminRegistrarId_rejectedForOtherRegistrarDomain() {
    persistResource(
        persistNewRegistrar("adminreg").asBuilder().setRegistryLockAllowed(true).build());
    User adminRegNonAdminUser =
        new User.Builder()
            .setEmailAddress("user@adminreg.com")
            .setUserRoles(
                new UserRoles.Builder()
                    .setRegistrarRoles(ImmutableMap.of("adminreg", RegistrarRole.PRIMARY_CONTACT))
                    .build())
            .build();
    String expected = "Domain example.tld is not owned by registrar adminreg";

    assertCreateLockFails("adminreg", expected);
    RegistryLock rawLock =
        saveRegistryLock(
            rawLockBuilder("adminreg", "111111111ABCDEFGHJKLMNPQRSTUVWXY", false).build());
    assertVerifyFails(rawLock.getVerificationCode(), adminRegNonAdminUser, expected);
    assertNoDomainChanges();

    Instant requestTime =
        getRegistryLockByRevisionId(rawLock.getRevisionId()).get().getLockRequestTime();
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    assertCreateUnlockFails("adminreg", false, expected);
    RegistryLock rawUnlock =
        saveRegistryLock(
            rawLockBuilder("adminreg", "222222222ABCDEFGHJKLMNPQRSTUVWXY", false)
                .setLockCompletionTime(requestTime)
                .setUnlockRequestTime(requestTime)
                .build());
    assertVerifyFails(rawUnlock.getVerificationCode(), adminRegNonAdminUser, expected);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @ParameterizedTest
  @MethodSource("provideDisallowedLockStatuses")
  void testFailure_lock_disallowedStatuses(
      ImmutableSet<StatusValue> statuses, String expectedMessage) {
    RegistryLock pending =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domain = persistResource(domain.asBuilder().addStatusValues(statuses).build());
    assertCreateLockFails("TheRegistrar", expectedMessage);
    assertVerifyFails(pending.getVerificationCode(), NON_ADMIN_USER, expectedMessage);
    assertNoDomainChanges();
  }

  @SuppressWarnings("unused")
  static Stream<Arguments> provideDisallowedLockStatuses() {
    String serverStatusMsg =
        "Domain example.tld cannot be locked while server statuses are present";
    return Stream.of(
        Arguments.of(
            ImmutableSet.of(PENDING_DELETE),
            "Domain example.tld cannot be locked while in pending delete"),
        Arguments.of(
            ImmutableSet.of(PENDING_TRANSFER),
            "Domain example.tld cannot be locked while in pending transfer"),
        Arguments.of(ImmutableSet.of(SERVER_UPDATE_PROHIBITED), serverStatusMsg),
        Arguments.of(ImmutableSet.of(SERVER_HOLD), serverStatusMsg),
        Arguments.of(
            union(REGISTRY_LOCK_STATUSES, ImmutableSet.of(SERVER_HOLD, SERVER_RENEW_PROHIBITED))
                .immutableCopy(),
            serverStatusMsg));
  }

  @ParameterizedTest
  @MethodSource("provideDisallowedUnlockStatuses")
  void testFailure_unlock_disallowedStatuses(
      ImmutableSet<StatusValue> domainStatuses, String expectedMessage) {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock unlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    persistResource(loadByEntity(domain).asBuilder().setStatusValues(domainStatuses).build());
    assertCreateUnlockFails("TheRegistrar", false, expectedMessage);
    assertVerifyFails(unlock.getVerificationCode(), NON_ADMIN_USER, expectedMessage);
    assertThat(loadByEntity(domain).getStatusValues()).containsAtLeastElementsIn(domainStatuses);
  }

  @SuppressWarnings("unused")
  static Stream<Arguments> provideDisallowedUnlockStatuses() {
    String serverStatusMsg =
        "Domain example.tld cannot be unlocked while server statuses are present";
    String partialLockMsg = "Domain example.tld is not fully registry-locked";
    return Stream.of(
        Arguments.of(
            union(REGISTRY_LOCK_STATUSES, ImmutableSet.of(PENDING_DELETE)).immutableCopy(),
            "Domain example.tld cannot be unlocked while in pending delete"),
        Arguments.of(
            union(REGISTRY_LOCK_STATUSES, ImmutableSet.of(PENDING_TRANSFER)).immutableCopy(),
            "Domain example.tld cannot be unlocked while in pending transfer"),
        Arguments.of(
            ImmutableSet.of(SERVER_DELETE_PROHIBITED, SERVER_UPDATE_PROHIBITED), partialLockMsg),
        Arguments.of(ImmutableSet.of(SERVER_DELETE_PROHIBITED), partialLockMsg),
        Arguments.of(
            union(REGISTRY_LOCK_STATUSES, ImmutableSet.of(SERVER_HOLD)).immutableCopy(),
            serverStatusMsg),
        Arguments.of(
            union(REGISTRY_LOCK_STATUSES, ImmutableSet.of(SERVER_RENEW_PROHIBITED)).immutableCopy(),
            serverStatusMsg));
  }

  @Test
  void testFailure_applyLock_closedPendingLock() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    saveRegistryLock(
        lock.asBuilder().setUnlockCompletionTime(Instant.parse("2024-01-01T00:00:00Z")).build());
    assertVerifyFails(
        lock.getVerificationCode(),
        NON_ADMIN_USER,
        String.format("Lock/unlock with code %s is already completed", lock.getVerificationCode()));
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyLock_supersededByNewerLock() {
    RegistryLock firstLock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);

    assertVerifyFails(
        firstLock.getVerificationCode(),
        NON_ADMIN_USER,
        "The pending lock on example.tld has been superseded; please request a new lock");
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyLock_adminVerifyingNonSuperuserLock_enforcesNonAdminGuards() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domain = persistResource(domain.asBuilder().addStatusValue(SERVER_HOLD).build());
    assertVerifyFails(
        lock.getVerificationCode(),
        ADMIN_USER,
        "Domain example.tld cannot be locked while server statuses are present");
    assertNoDomainChanges();
  }

  @Test
  void testFailure_applyUnlock_adminVerifyingNonSuperuserUnlock_enforcesNonAdminGuards() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock unlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    persistResource(loadByEntity(domain).asBuilder().addStatusValue(PENDING_DELETE).build());
    assertVerifyFails(
        unlock.getVerificationCode(),
        ADMIN_USER,
        "Domain example.tld cannot be unlocked while in pending delete");
  }

  @Test
  void testSuccess_twoStepUnlock_notBlockedByExpiredAbandonedAdminLockRequest() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    // Abandoned two-step admin lock request creates a newer unverified row that later expires.
    domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    clock.advanceBy(Duration.ofHours(2));

    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    RegistryLock unlocked =
        domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), NON_ADMIN_USER);
    assertThat(unlocked.getUnlockCompletionTime()).isPresent();
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_supersedingLock_setsRelockOnSupersededOpenVerifiedLock() {
    RegistryLock firstLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    RegistryLock supersedingLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);

    RegistryLock reloadedFirst = getRegistryLockByRevisionId(firstLock.getRevisionId()).get();
    assertThat(reloadedFirst.getUnlockCompletionTime()).isPresent();
    assertThat(reloadedFirst.getRelock().getRevisionId())
        .isEqualTo(supersedingLock.getRevisionId());
  }

  @Test
  void testSuccess_adminUnlockCustomerLock_preservesRowMetadataAndSkipsBilling() {
    RegistryLock customerLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    RegistryLock unlocked =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, "adminreg", true, Optional.empty());

    assertThat(unlocked.getRevisionId()).isEqualTo(customerLock.getRevisionId());
    assertThat(unlocked.isSuperuser()).isFalse();
    assertThat(unlocked.getRegistrarId()).isEqualTo("TheRegistrar");
    assertCustomerLockAdminUnlockHistoryAndBilling(unlocked);
  }

  @ParameterizedTest
  @EnumSource(
      value = StatusValue.class,
      names = {"SERVER_HOLD", "SERVER_RENEW_PROHIBITED"})
  void testFailure_adminUnlockWithRegistrarId_rejectsServerStatuses(StatusValue status) {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    persistResource(loadByEntity(domain).asBuilder().addStatusValue(status).build());
    String expected = "Domain example.tld cannot be unlocked while server statuses are present";
    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    domainLockUtils.administrativelyApplyUnlock(
                        DOMAIN_NAME, "TheRegistrar", true, Optional.empty())))
        .hasMessageThat()
        .isEqualTo(expected);
    assertCreateUnlockFails("TheRegistrar", true, expected);
    assertCreateUnlockFails("adminreg", true, expected);
  }

  @Test
  void testSuccess_adminUnlockWithRegistryAdminRegistrarId_allowsServerHoldAndRenewProhibited() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    persistResource(
        loadByEntity(domain)
            .asBuilder()
            .addStatusValues(ImmutableSet.of(SERVER_HOLD, SERVER_RENEW_PROHIBITED))
            .build());
    domainLockUtils.administrativelyApplyUnlock(DOMAIN_NAME, "adminreg", true, Optional.empty());
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeast(SERVER_HOLD, SERVER_RENEW_PROHIBITED);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void testSuccess_applyLock_closesPriorOpenLocks(boolean administrative) {
    RegistryLock priorVerified =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    RegistryLock priorPending =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    clock.advanceOneMilli();

    RegistryLock appliedLock;
    if (administrative) {
      appliedLock = domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "adminreg", null, true);
    } else {
      RegistryLock latestPending =
          domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
      clock.advanceOneMilli();
      appliedLock =
          domainLockUtils.verifyVerificationCode(latestPending.getVerificationCode(), ADMIN_USER);
    }

    Instant applyTime = appliedLock.getLockCompletionTime().get();
    assertThat(unlockTimeOf(priorVerified)).hasValue(applyTime);
    assertThat(getRegistryLockByRevisionId(priorVerified.getRevisionId()).get().getRelock())
        .isEqualTo(appliedLock);
    assertThat(getRegistryLockByRevisionId(priorPending.getRevisionId())).isEmpty();
    assertThat(appliedLock.getUnlockCompletionTime()).isEmpty();
  }

  @Test
  void testSuccess_regularLock_doesNotAttachAsRelockOfSuperuserUnlock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    RegistryLock superuserUnlock =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    clock.advanceOneMilli();
    RegistryLock customerLock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    domainLockUtils.verifyVerificationCode(customerLock.getVerificationCode(), NON_ADMIN_USER);

    assertThat(getRegistryLockByRevisionId(superuserUnlock.getRevisionId()).get().getRelock())
        .isNull();
  }

  @Test
  void testSuccess_superuserLock_linksPriorSuperuserUnlockAcrossInterveningCustomerUnlock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    RegistryLock adminUnlock =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    clock.advanceOneMilli();
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock customerUnlock =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    assertThat(getRegistryLockByRevisionId(adminUnlock.getRevisionId()).get().getRelock()).isNull();

    clock.advanceOneMilli();
    RegistryLock relock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    assertThat(getRegistryLockByRevisionId(adminUnlock.getRevisionId()).get().getRelock())
        .isEqualTo(relock);
    assertThat(getRegistryLockByRevisionId(customerUnlock.getRevisionId()).get().getRelock())
        .isEqualTo(relock);

    // Subsequent lock does not overwrite already-recorded relock references.
    clock.advanceOneMilli();
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);
    assertThat(
            getRegistryLockByRevisionId(adminUnlock.getRevisionId())
                .get()
                .getRelock()
                .getRevisionId())
        .isEqualTo(relock.getRevisionId());
  }

  @Test
  void testSuccess_twoStepAdminUnlockCustomerLock_requiresAdminAndSkipsBilling() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    assertThat(unlockRequest.isSuperuser()).isFalse();
    assertThat(unlockRequest.getRegistrarId()).isEqualTo("TheRegistrar");
    assertThat(unlockRequest.getVerificationCode()).startsWith("admin_");

    // Non-admin user must not be able to redeem an admin-initiated unlock request.
    assertVerifyFails(
        unlockRequest.getVerificationCode(),
        NON_ADMIN_USER,
        "Non-admin user cannot complete admin unlock");

    // Admin verification completes the unlock with superuser history, no unlock billing, and
    // preserves isSuperuser=false on the lock row.
    RegistryLock unlocked =
        domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), ADMIN_USER);
    assertThat(unlocked.isSuperuser()).isFalse();
    assertCustomerLockAdminUnlockHistoryAndBilling(unlocked);
  }

  @Test
  void testSuccess_abandonedTwoStepAdminUnlock_allowsCustomerUnlockAndClearsRelockDuration() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    RegistryLock adminRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", true, Optional.of(Duration.ofHours(6)));
    assertThat(adminRequest.isSuperuser()).isFalse();
    assertThat(adminRequest.getRelockDuration()).hasValue(Duration.ofHours(6));

    // After the admin unlock request expires without verification, the registrar can still unlock
    // normally and the abandoned relockDuration does not leak into the new request.
    clock.advanceBy(Duration.ofHours(2));
    RegistryLock customerRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    assertThat(customerRequest.getRelockDuration()).isEmpty();
    assertThat(customerRequest.getVerificationCode()).doesNotContain("admin_");

    RegistryLock unlocked =
        domainLockUtils.verifyVerificationCode(
            customerRequest.getVerificationCode(), NON_ADMIN_USER);
    assertThat(unlocked.getUnlockCompletionTime()).isPresent();
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void testFailure_twoStepAdminUnlock_mismatchedRegistrarRejected() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    assertCreateUnlockFails(
        "adminreg",
        true,
        "Cannot request two-step unlock for lock owned by registrar TheRegistrar under registrar"
            + " adminreg; use unlock_domain instead");
  }

  @Test
  void testFailure_createLock_rejectsCodeCollidingWithAdminUnlockPrefix() {
    DomainLockUtils collidingUtils =
        new DomainLockUtils(
            new DeterministicStringGenerator("admin_1234567890"),
            "adminreg",
            cloudTasksHelper.getTestCloudTasksUtils());
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                collidingUtils.saveNewRegistryLockRequest(
                    DOMAIN_NAME, "TheRegistrar", POC_ID, false));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Generated verification code must not start with reserved prefix admin_");
  }

  @Test
  void testFailure_twoStepAdminUnlockCliLockedDomain_rejectsServerHoldAddedBeforeVerify() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "adminreg", null, true);
    clock.advanceOneMilli();
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", true, Optional.empty());
    assertThat(unlockRequest.getRegistrarId()).isEqualTo("adminreg");
    assertThat(unlockRequest.getVerificationCode()).doesNotContain("admin_");
    persistResource(loadByEntity(domain).asBuilder().addStatusValue(SERVER_HOLD).build());

    assertVerifyFails(
        unlockRequest.getVerificationCode(),
        ADMIN_USER,
        "Domain example.tld cannot be unlocked while server statuses are present");
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_verifyLock_recreatedDomainRejected() {
    RegistryLock lock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    persistDomainAsDeleted(domain, Instant.parse("2020-01-01T00:00:00Z"));
    Domain recreated = persistResource(DatabaseHelper.newDomain(DOMAIN_NAME));

    assertVerifyFails(
        lock.getVerificationCode(),
        NON_ADMIN_USER,
        "Domain example.tld has been recreated since this lock request was created");
    assertThat(loadByEntity(recreated).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_verifyUnlock_recreatedDomainWithSuperuserLockRejected() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock oldUnlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    persistDomainAsDeleted(loadByEntity(domain), Instant.parse("2020-01-01T00:00:00Z"));
    Domain recreated = persistResource(DatabaseHelper.newDomain(DOMAIN_NAME));
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", null, true);

    assertVerifyFails(
        oldUnlock.getVerificationCode(),
        NON_ADMIN_USER,
        "Domain example.tld has been recreated since this lock request was created");
    assertThat(loadByEntity(recreated).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_twoStepAdminUnlockTransferredDomain_withPreservedSuperuserLock() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "adminreg", null, true);
    transferDomainToNewRegistrar();
    clock.advanceOneMilli();

    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "NewRegistrar", true, Optional.empty());
    domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), ADMIN_USER);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_createLock_ignoresStaleLosingRegistrarLockAfterTransfer() {
    RegistryLock staleLosingLock =
        saveRegistryLock(
            rawLockBuilder("TheRegistrar", "111111111ABCDEFGHJKLMNPQRSTUVWXY", false).build());
    transferDomainToNewRegistrar();
    User newRegistrarUser =
        new User.Builder()
            .setEmailAddress("user@newregistrar.com")
            .setUserRoles(
                new UserRoles.Builder()
                    .setRegistrarRoles(
                        ImmutableMap.of("NewRegistrar", RegistrarRole.PRIMARY_CONTACT))
                    .build())
            .build();
    clock.advanceOneMilli();

    RegistryLock newLock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "NewRegistrar", POC_ID, false);
    RegistryLock verified =
        domainLockUtils.verifyVerificationCode(newLock.getVerificationCode(), newRegistrarUser);

    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(getRegistryLockByRevisionId(staleLosingLock.getRevisionId())).isEmpty();
    assertThat(verified.getLockCompletionTime()).isPresent();
  }

  @Test
  void testFailure_createLock_doesNotIgnoreOpenSuperuserLockAfterTransfer() {
    saveRegistryLock(rawLockBuilder("adminreg", "111111111ABCDEFGHJKLMNPQRSTUVWXY", true).build());
    transferDomainToNewRegistrar();
    assertCreateLockFails(
        "NewRegistrar", "A pending or completed lock action already exists for example.tld");
  }

  @Test
  void testSuccess_verifyAndApplyUnlock_closesStrayOpenLocks() {
    // Simulate a pre-existing stray open row with a lower revision ID than the active lock being
    // unlocked so verifyAndApplyUnlock's most-recent check passes and closes the stray row.
    RegistryLock strayPending =
        saveRegistryLock(
            rawLockBuilder("TheRegistrar", "111111111ABCDEFGHJKLMNPQRSTUVWXY", false).build());
    persistResource(domain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    Instant requestTime =
        getRegistryLockByRevisionId(strayPending.getRevisionId()).get().getLockRequestTime();
    RegistryLock unlockRequest =
        saveRegistryLock(
            rawLockBuilder("TheRegistrar", "222222222ABCDEFGHJKLMNPQRSTUVWXY", false)
                .setLockCompletionTime(requestTime)
                .setUnlockRequestTime(requestTime)
                .build());
    clock.advanceOneMilli();

    RegistryLock unlocked =
        domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), NON_ADMIN_USER);

    assertThat(unlocked.getUnlockCompletionTime()).isPresent();
    assertThat(getRegistryLockByRevisionId(strayPending.getRevisionId())).isEmpty();
  }

  @Test
  void testSuccess_administrativelyApplyUnlock_closesStrayOpenLocks() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    RegistryLock strayPending =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);
    clock.advanceOneMilli();

    RegistryLock unlocked =
        domainLockUtils.administrativelyApplyUnlock(
            DOMAIN_NAME, "adminreg", true, Optional.empty());

    assertThat(unlocked.getUnlockCompletionTime()).isPresent();
    assertThat(getRegistryLockByRevisionId(strayPending.getRevisionId())).isEmpty();
  }

  @Test
  void testFailure_administrativelyApplyLockInTransaction_mismatchedExpectedRepoId() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                tm().transact(
                        () ->
                            domainLockUtils.administrativelyApplyLockInTransaction(
                                DOMAIN_NAME,
                                Optional.of("wrong-repo-id"),
                                "adminreg",
                                null,
                                true)));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Domain example.tld has been recreated since this lock request was created");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  @ParameterizedTest
  @MethodSource("invalidRelockDurations")
  void testFailure_unlock_invalidRelockDurationRejectedBeforeCommit(
      Duration invalidDuration, boolean testPersistedVerify, String expectedMessage) {
    RegistryLock existingLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    IllegalArgumentException requestThrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryUnlockRequest(
                    DOMAIN_NAME, "TheRegistrar", false, Optional.of(invalidDuration)));
    assertThat(requestThrown).hasMessageThat().isEqualTo(expectedMessage);
    IllegalArgumentException adminThrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.administrativelyApplyUnlock(
                    DOMAIN_NAME, "adminreg", true, Optional.of(invalidDuration)));
    assertThat(adminThrown).hasMessageThat().isEqualTo(expectedMessage);

    if (testPersistedVerify) {
      // Pre-existing pending unlock rows with invalid durations must also fail before unlocking.
      RegistryLock legacyBadUnlock =
          saveRegistryLock(
              existingLock
                  .asBuilder()
                  .setVerificationCode("999999999ABCDEFGHJKLMNPQRSTUVWXY")
                  .setUnlockRequestTime(existingLock.getLockCompletionTime().get())
                  .setRelockDuration(invalidDuration)
                  .build());
      assertVerifyFails(legacyBadUnlock.getVerificationCode(), NON_ADMIN_USER, expectedMessage);
    }
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  private static Stream<Arguments> invalidRelockDurations() {
    return Stream.of(
        Arguments.of(Duration.ofMillis(-1), true, "Relock duration cannot be negative"),
        Arguments.of(
            Duration.ofDays(29).plusMillis(1), true, "Relock duration cannot exceed 29 days"),
        Arguments.of(
            Duration.ofMillis(Long.MAX_VALUE), false, "Relock duration cannot exceed 29 days"));
  }

  @Test
  void testFailure_createUnlock_supersededByUnexpiredPendingLock_thenSucceedsAfterExpiry() {
    RegistryLock activeLock =
        domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    clock.advanceOneMilli();
    domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "TheRegistrar", null, true);

    assertCreateUnlockFails(
        "TheRegistrar", false, "A pending or completed lock action already exists for example.tld");
    assertCreateUnlockFails(
        "TheRegistrar", true, "A pending or completed lock action already exists for example.tld");
    assertThat(getRegistryLockByRevisionId(activeLock.getRevisionId()).get().getUnlockRequestTime())
        .isEmpty();

    // Once the superseding pending lock expires (>= 1h), creating and verifying an unlock succeeds.
    clock.advanceBy(Duration.ofHours(2));
    RegistryLock unlockRequest =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());
    RegistryLock unlocked =
        domainLockUtils.verifyVerificationCode(unlockRequest.getVerificationCode(), NON_ADMIN_USER);
    assertThat(unlocked.getUnlockCompletionTime()).isPresent();
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
  }

  private void setRegistrarFlags(Registrar.State state, boolean registryLockAllowed) {
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setState(state)
            .setRegistryLockAllowed(registryLockAllowed)
            .build());
  }

  private void transferDomainToNewRegistrar() {
    persistResource(loadRegistrar("NewRegistrar").asBuilder().setRegistryLockAllowed(true).build());
    persistResource(
        loadByEntity(domain)
            .asBuilder()
            .setPersistedCurrentSponsorRegistrarId("NewRegistrar")
            .build());
  }

  private void assertCreateLockFails(String registrarId, String expectedMessage) {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryLockRequest(
                    DOMAIN_NAME, registrarId, POC_ID, false));
    assertThat(thrown).hasMessageThat().isEqualTo(expectedMessage);
  }

  private void assertCreateUnlockFails(
      String registrarId, boolean isAdmin, String expectedMessage) {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.saveNewRegistryUnlockRequest(
                    DOMAIN_NAME, registrarId, isAdmin, Optional.empty()));
    assertThat(thrown).hasMessageThat().isEqualTo(expectedMessage);
  }

  private void assertVerifyFails(String verificationCode, User user, String expectedMessage) {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> domainLockUtils.verifyVerificationCode(verificationCode, user));
    assertThat(thrown).hasMessageThat().isEqualTo(expectedMessage);
  }

  private RegistryLock.Builder rawLockBuilder(
      String registrarId, String verificationCode, boolean isSuperuser) {
    RegistryLock.Builder builder =
        new RegistryLock.Builder()
            .setRepoId(domain.getRepoId())
            .setDomainName(DOMAIN_NAME)
            .setRegistrarId(registrarId)
            .setVerificationCode(verificationCode)
            .isSuperuser(isSuperuser);
    if (!isSuperuser) {
      builder.setRegistryLockEmail(POC_ID);
    }
    return builder;
  }

  private static Optional<Instant> unlockTimeOf(RegistryLock lock) {
    return getRegistryLockByRevisionId(lock.getRevisionId()).get().getUnlockCompletionTime();
  }

  private void assertCustomerLockAdminUnlockHistoryAndBilling(RegistryLock unlocked) {
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
    ImmutableList<DomainHistory> historyEntries =
        getHistoryEntriesOfType(domain, HistoryEntry.Type.DOMAIN_UPDATE, DomainHistory.class);
    assertThat(historyEntries).hasSize(2);
    DomainHistory lockHistory = historyEntries.get(0);
    DomainHistory unlockHistory = historyEntries.get(1);
    assertThat(unlocked.getUnlockCompletionTime()).hasValue(unlockHistory.getModificationTime());
    assertThat(lockHistory.getBySuperuser()).isFalse();
    assertThat(lockHistory.getRequestedByRegistrar()).isTrue();
    assertThat(unlockHistory.getBySuperuser()).isTrue();
    assertThat(unlockHistory.getRequestedByRegistrar()).isFalse();
    // Only the original non-admin lock is billed; the admin unlock is not billed.
    DatabaseHelper.assertBillingEvents(
        new BillingEvent.Builder()
            .setReason(Reason.SERVER_STATUS)
            .setTargetId(domain.getForeignKey())
            .setRegistrarId(domain.getCurrentSponsorRegistrarId())
            .setCost(Tld.get(domain.getTld()).getRegistryLockOrUnlockBillingCost())
            .setEventTime(lockHistory.getModificationTime())
            .setBillingTime(lockHistory.getModificationTime())
            .setDomainHistory(lockHistory)
            .build());
  }

  private void verifyProperlyLockedDomain(boolean isAdmin) {
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    DomainHistory historyEntry =
        getOnlyHistoryEntryOfType(domain, HistoryEntry.Type.DOMAIN_UPDATE, DomainHistory.class);
    assertThat(historyEntry.getRequestedByRegistrar()).isEqualTo(!isAdmin);
    assertThat(historyEntry.getBySuperuser()).isEqualTo(isAdmin);
    assertThat(historyEntry.getReason())
        .isEqualTo("Lock of a domain through a RegistryLock operation");
    if (isAdmin) {
      assertNoBillingEvents();
    } else {
      assertBillingEvent(historyEntry);
    }
  }

  private void verifyProperlyUnlockedDomain(boolean isAdmin) {
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
    ImmutableList<DomainHistory> historyEntries =
        getHistoryEntriesOfType(domain, HistoryEntry.Type.DOMAIN_UPDATE, DomainHistory.class);
    assertThat(historyEntries).hasSize(2);
    historyEntries.forEach(
        entry -> {
          assertThat(entry.getRequestedByRegistrar()).isEqualTo(!isAdmin);
          assertThat(entry.getBySuperuser()).isEqualTo(isAdmin);
          assertThat(entry.getReason())
              .contains("ock of a domain through a RegistryLock operation");
        });
    if (isAdmin) {
      assertNoBillingEvents();
    } else {
      assertBillingEvents(historyEntries);
    }
  }

  private void assertNoDomainChanges() {
    assertThat(loadByEntity(domain)).isEqualTo(domain);
  }

  private void assertBillingEvent(DomainHistory historyEntry) {
    assertBillingEvents(ImmutableList.of(historyEntry));
  }

  private void assertBillingEvents(ImmutableList<DomainHistory> historyEntries) {
    Set<BillingBase> expectedEvents =
        historyEntries.stream()
            .map(
                entry ->
                    new BillingEvent.Builder()
                        .setReason(Reason.SERVER_STATUS)
                        .setTargetId(domain.getForeignKey())
                        .setRegistrarId(domain.getCurrentSponsorRegistrarId())
                        .setCost(Tld.get(domain.getTld()).getRegistryLockOrUnlockBillingCost())
                        .setEventTime(clock.now())
                        .setBillingTime(clock.now())
                        .setDomainHistory(entry)
                        .build())
            .collect(Collectors.toSet());
    DatabaseHelper.assertBillingEvents(expectedEvents);
  }

  @Test
  void testSuccess_adminLockAndUnlock_shadowDualWriteAdminServerStatus() {
    domainLockUtils.administrativelyApplyLock(
        DOMAIN_NAME, "adminreg", null, true, "admin@example.com", "Policy lock");

    ImmutableList<DomainAdminServerStatus> adminRows =
        tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId()));
    assertThat(adminRows.stream().map(DomainAdminServerStatus::getStatus))
        .containsExactlyElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(
            adminRows.stream()
                .allMatch(r -> r.getAppliedBy().equals(Optional.of("admin@example.com"))))
        .isTrue();
    assertThat(adminRows.stream().allMatch(r -> r.getReason().equals(Optional.of("Policy lock"))))
        .isTrue();

    // Preserve a non-lock SERVER_HOLD row while admin unlock deletes the 3 lock rows.
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        ADMIN_STATUS_APPLIED_TIME,
                        "Hold")));
    persistResource(loadByEntity(domain).asBuilder().addStatusValue(SERVER_HOLD).build());

    domainLockUtils.administrativelyApplyUnlock(DOMAIN_NAME, "adminreg", true, Optional.empty());
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId())))
        .containsExactly(SERVER_HOLD);
  }

  @Test
  void testFailure_nonAdminLockAndUnlock_blockedDefensivelyByAdminServerStatus() {
    // Even without SERVER_* on Domain.statuses, a DomainAdminServerStatus row blocks non-admin
    // lock.
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "admin@example.com",
                        ADMIN_STATUS_APPLIED_TIME,
                        "Hold")));
    assertCreateLockFails(
        "TheRegistrar",
        "Domain example.tld cannot be locked while admin server statuses are present");

    // Non-admin unlock is also blocked when Domain has only REGISTRY_LOCK_STATUSES plus an admin
    // row.
    tm().transact(() -> DomainAdminServerStatusDao.deleteByDomainRepoId(domain.getRepoId()));
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    assertThat(
            tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId())))
        .isEmpty();
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_UPDATE_PROHIBITED,
                        "admin@example.com",
                        ADMIN_STATUS_APPLIED_TIME,
                        "Admin lock")));
    assertCreateUnlockFails(
        "TheRegistrar",
        false,
        "Domain example.tld cannot be unlocked while admin server statuses are present");
  }

  @Test
  void testSuccess_adminUnlockOfCustomerLockUnderSponsorRegistrar_deletesAdminLockRows() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_UPDATE_PROHIBITED,
                        "admin@example.com",
                        ADMIN_STATUS_APPLIED_TIME,
                        "Pre-existing admin lock row")));

    domainLockUtils.administrativelyApplyUnlock(
        DOMAIN_NAME, "TheRegistrar", true, Optional.empty());

    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(REGISTRY_LOCK_STATUSES);
    assertThat(
            tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId())))
        .isEmpty();

    // Subsequent non-admin lock succeeds cleanly once the phantom admin row is cleared.
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_adminLock_preservesPreExistingAdminServerStatusAttribution() {
    DomainAdminServerStatus existingRow =
        DomainAdminServerStatus.create(
            domain.getRepoId(),
            SERVER_UPDATE_PROHIBITED,
            "original-operator@example.com",
            ADMIN_STATUS_APPLIED_TIME,
            "Original compliance hold");
    tm().transact(() -> DomainAdminServerStatusDao.save(existingRow));
    persistResource(
        loadByEntity(domain).asBuilder().addStatusValue(SERVER_UPDATE_PROHIBITED).build());

    domainLockUtils.administrativelyApplyLock(
        DOMAIN_NAME, "adminreg", null, true, "new-admin@example.com", "Follow-up lock");

    ImmutableList<DomainAdminServerStatus> rows =
        tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId()));
    assertThat(rows.stream().map(DomainAdminServerStatus::getStatus))
        .containsExactlyElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(rows).contains(existingRow);
    assertThat(
            rows.stream()
                .filter(r -> r.getStatus() != SERVER_UPDATE_PROHIBITED)
                .allMatch(
                    r ->
                        r.getAppliedBy().equals(Optional.of("new-admin@example.com"))
                            && r.getReason().equals(Optional.of("Follow-up lock"))))
        .isTrue();
  }

  @Test
  void testSuccess_verifyAndApplyLock_adminRecordsAdminServerStatusWithUserEmail() {
    RegistryLock pendingAdminLock =
        domainLockUtils.saveNewRegistryLockRequest(DOMAIN_NAME, "adminreg", null, true);

    domainLockUtils.verifyVerificationCode(pendingAdminLock.getVerificationCode(), ADMIN_USER);

    ImmutableList<DomainAdminServerStatus> rows =
        tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId()));
    assertThat(rows.stream().map(DomainAdminServerStatus::getStatus))
        .containsExactlyElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(
            rows.stream()
                .allMatch(
                    r ->
                        r.getAppliedBy().equals(Optional.of(ADMIN_USER.getEmailAddress()))
                            && r.getReason().equals(Optional.of("Admin registry lock"))))
        .isTrue();
  }

  @Test
  void testFailure_verifyAndApplyUnlock_nonAdminBlockedIfAdminRowAddedAfterUnlockRequest() {
    domainLockUtils.administrativelyApplyLock(DOMAIN_NAME, "TheRegistrar", POC_ID, false);
    RegistryLock pendingUnlock =
        domainLockUtils.saveNewRegistryUnlockRequest(
            DOMAIN_NAME, "TheRegistrar", false, Optional.empty());

    // Admin adds a DomainAdminServerStatus row after the registrar's unlock request was created.
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_UPDATE_PROHIBITED,
                        "admin@example.com",
                        ADMIN_STATUS_APPLIED_TIME,
                        "Admin enforcement")));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                domainLockUtils.verifyVerificationCode(
                    pendingUnlock.getVerificationCode(), NON_ADMIN_USER));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Domain example.tld cannot be unlocked while admin server statuses are present");
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }
}
