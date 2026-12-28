// Copyright 2024 The Nomulus Authors. All Rights Reserved.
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

package google.registry.ui.server.console;

import static com.google.common.collect.Sets.union;
import static com.google.common.io.BaseEncoding.base64;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.eppcommon.StatusValue.SERVER_DELETE_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.loadByEntity;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistDomainWithDependentResources;
import static google.registry.testing.DatabaseHelper.persistDomainWithPendingTransfer;
import static google.registry.testing.DatabaseHelper.persistNewRegistrar;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.getMostRecentRegistryLockByRepoId;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static google.registry.ui.server.console.ConsoleRegistryLockAction.ConsoleRegistryLockPostInput;
import static google.registry.util.DateTimeUtils.minusDays;
import static google.registry.util.DateTimeUtils.minusMonths;
import static google.registry.util.DateTimeUtils.plusMonths;
import static google.registry.util.DateTimeUtils.plusYears;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import google.registry.groups.GmailClient;
import google.registry.model.console.GlobalRole;
import google.registry.model.console.RegistrarRole;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.model.domain.Domain;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.StatusValue;
import google.registry.request.auth.AuthResult;
import google.registry.testing.CloudTasksHelper;
import google.registry.testing.ConsoleApiParamsUtils;
import google.registry.testing.DeterministicStringGenerator;
import google.registry.testing.FakeResponse;
import google.registry.tools.DomainLockUtils;
import google.registry.util.EmailMessage;
import google.registry.util.PasswordUtils;
import google.registry.util.PasswordUtils.HashAlgorithm;
import google.registry.util.StringGenerator;
import jakarta.mail.internet.InternetAddress;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** Tests for {@link ConsoleRegistryLockAction}. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class ConsoleRegistryLockActionTest extends ConsoleActionBaseTestCase {

  private static final Instant DEFAULT_TIME = Instant.parse("2024-04-15T00:00:00.000Z");

  private static final String EXPECTED_EMAIL_MESSAGE =
      """
      Please click the link below to perform the lock / unlock action on domain example.test. \
      Note: this code will expire in one hour.

      https://registrarconsole.tld/console/#/registry-lock-verify?lockVerificationCode=\
      123456789ABCDEFGHJKLMNPQRSTUVWXY\
      """;

  @Mock GmailClient gmailClient;
  private ConsoleRegistryLockAction action;
  private Domain defaultDomain;
  private User user;

  @BeforeEach
  void beforeEach() throws Exception {
    createTld("test");
    defaultDomain = persistActiveDomain("example.test");
    user =
        persistResource(
            new User.Builder()
                .setEmailAddress("user@theregistrar.com")
                .setRegistryLockEmailAddress("registrylock@theregistrar.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setRegistrarRoles(
                            ImmutableMap.of("TheRegistrar", RegistrarRole.PRIMARY_CONTACT))
                        .build())
                .setRegistryLockPassword("registryLockPassword")
                .build());
    action = createGetAction();
  }

  @AfterEach
  void afterEach() {
    verifyNoMoreInteractions(gmailClient);
  }

  @Test
  void testGet_simpleLock() {
    saveRegistryLock(createDefaultLockBuilder().setLockCompletionTime(clock.now()).build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
"""
[{"domainName":"example.test","registryLockEmail":"johndoe@theregistrar.com","lockRequestTime":\
{"creationTime":"2024-04-15T00:00:00.000Z"},"lockCompletionTime":\
"2024-04-15T00:00:00.000Z","isSuperuser":false}]\
""");
  }

  @Test
  void testGet_allCurrentlyValidLocks() {
    Domain expiredDomain = persistActiveDomain("expired.test");
    Domain expiredUnlockDomain = persistActiveDomain("expiredunlock.test");
    Domain adminDomain = persistActiveDomain("adminexample.test");
    Domain pendingDomain = persistActiveDomain("pending.test");
    Domain incompleteUnlockDomain = persistActiveDomain("incompleteunlock.test");
    Domain unlockedDomain = persistActiveDomain("unlocked.test");

    RegistryLock expiredLock =
        new RegistryLock.Builder()
            .setRepoId(expiredDomain.getRepoId())
            .setDomainName("expired.test")
            .setRegistrarId("TheRegistrar")
            .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistryLockEmail("johndoe@theregistrar.com")
            .build();
    saveRegistryLock(expiredLock);
    RegistryLock expiredUnlock =
        new RegistryLock.Builder()
            .setRepoId(expiredUnlockDomain.getRepoId())
            .setDomainName("expiredunlock.test")
            .setRegistrarId("TheRegistrar")
            .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistryLockEmail("johndoe@theregistrar.com")
            .setLockCompletionTime(clock.now())
            .setUnlockRequestTime(clock.now())
            .build();
    saveRegistryLock(expiredUnlock);
    clock.advanceBy(Duration.ofDays(1));

    RegistryLock regularLock =
        new RegistryLock.Builder()
            .setRepoId(defaultDomain.getRepoId())
            .setDomainName("example.test")
            .setRegistrarId("TheRegistrar")
            .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistryLockEmail("johndoe@theregistrar.com")
            .setLockCompletionTime(clock.now())
            .build();
    clock.advanceOneMilli();
    RegistryLock adminLock =
        new RegistryLock.Builder()
            .setRepoId(adminDomain.getRepoId())
            .setDomainName("adminexample.test")
            .setRegistrarId("TheRegistrar")
            .setVerificationCode("122222222ABCDEFGHJKLMNPQRSTUVWXY")
            .isSuperuser(true)
            .setLockCompletionTime(clock.now())
            .build();
    RegistryLock incompleteLock =
        new RegistryLock.Builder()
            .setRepoId(pendingDomain.getRepoId())
            .setDomainName("pending.test")
            .setRegistrarId("TheRegistrar")
            .setVerificationCode("111111111ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistryLockEmail("johndoe@theregistrar.com")
            .build();

    RegistryLock incompleteUnlock =
        new RegistryLock.Builder()
            .setRepoId(incompleteUnlockDomain.getRepoId())
            .setDomainName("incompleteunlock.test")
            .setRegistrarId("TheRegistrar")
            .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistryLockEmail("johndoe@theregistrar.com")
            .setLockCompletionTime(clock.now())
            .setUnlockRequestTime(clock.now())
            .build();

    RegistryLock unlockedLock =
        new RegistryLock.Builder()
            .setRepoId(unlockedDomain.getRepoId())
            .setDomainName("unlocked.test")
            .setRegistrarId("TheRegistrar")
            .setRegistryLockEmail("johndoe@theregistrar.com")
            .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUUUUU")
            .setLockCompletionTime(clock.now())
            .setUnlockRequestTime(clock.now())
            .setUnlockCompletionTime(clock.now())
            .build();

    saveRegistryLock(regularLock);
    saveRegistryLock(adminLock);
    saveRegistryLock(incompleteLock);
    saveRegistryLock(incompleteUnlock);
    saveRegistryLock(unlockedLock);

    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    // We should include all the locks that are currently locked, which does not include pending
    // locks or completed unlocks
    assertThat(response.getPayload())
        .isEqualTo(
"""
[{"domainName":"adminexample.test","lockRequestTime":{"creationTime":"2024-04-16T00:00:00.001Z"},\
"lockCompletionTime":"2024-04-16T00:00:00.001Z","isSuperuser":true},\
\
{"domainName":"example.test","registryLockEmail":"johndoe@theregistrar.com","lockRequestTime":\
{"creationTime":"2024-04-16T00:00:00.001Z"},"lockCompletionTime":\
"2024-04-16T00:00:00.000Z","isSuperuser":false},\
\
{"domainName":"expiredunlock.test","registryLockEmail":"johndoe@theregistrar.com","lockRequestTime":\
{"creationTime":"2024-04-15T00:00:00.000Z"},"unlockRequestTime":"2024-04-15T00:00:00.000Z",\
"lockCompletionTime":"2024-04-15T00:00:00.000Z","isSuperuser":false},\
\
{"domainName":"incompleteunlock.test","registryLockEmail":"johndoe@theregistrar.com","lockRequestTime":\
{"creationTime":"2024-04-16T00:00:00.001Z"},"unlockRequestTime":"2024-04-16T00:00:00.001Z",\
"lockCompletionTime":"2024-04-16T00:00:00.001Z","isSuperuser":false},\
\
{"domainName":"pending.test","registryLockEmail":"johndoe@theregistrar.com","lockRequestTime":\
{"creationTime":"2024-04-16T00:00:00.001Z"},"isSuperuser":false}]\
""");
  }

  @Test
  void testGet_noLocks() {
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).isEqualTo("[]");
  }

  @Test
  void testGet_filtersOutDeletedAndTransferredDomains() {
    saveCompletedLock(defaultDomain, "123456789ABCDEFGHJKLMNPQRSTUUUUU");
    saveCompletedLock(
        persistDeletedDomain("deleted.test", minusDays(DEFAULT_TIME, 1)),
        "222222222ABCDEFGHJKLMNPQRSTUUUUU");
    saveCompletedLock(
        persistResource(
            newDomain("transferred.test")
                .asBuilder()
                .setPersistedCurrentSponsorRegistrarId("NewRegistrar")
                .build()),
        "333333333ABCDEFGHJKLMNPQRSTUUUUU");
    saveCompletedLock(
        persistDomainWithPendingTransfer(
            persistDomainWithDependentResources(
                "lazytransfer",
                "test",
                DEFAULT_TIME,
                minusMonths(DEFAULT_TIME, 1),
                plusMonths(DEFAULT_TIME, 11)),
            minusDays(DEFAULT_TIME, 6),
            minusDays(DEFAULT_TIME, 1),
            plusYears(DEFAULT_TIME, 1)),
        "444444444ABCDEFGHJKLMNPQRSTUUUUU");

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"domainName\":\"example.test\"");
    assertThat(response.getPayload()).doesNotContain("deleted.test");
    assertThat(response.getPayload()).doesNotContain("transferred.test");
    assertThat(response.getPayload()).doesNotContain("lazytransfer.test");
  }

  @Test
  void testGet_registryAdminClientId_seesCrossRegistrarSuperuserLocksOnly() throws Exception {
    persistNewRegistrar("adminreg");
    saveRegistryLock(
        createDefaultLockBuilder()
            .setRegistrarId("adminreg")
            .isSuperuser(true)
            .setLockCompletionTime(DEFAULT_TIME)
            .build());
    Domain nonSuperuserDomain = persistActiveDomain("nonsuperuser.test");
    saveRegistryLock(
        createDefaultLockBuilder()
            .setRepoId(nonSuperuserDomain.getRepoId())
            .setDomainName("nonsuperuser.test")
            .setRegistrarId("adminreg")
            .setVerificationCode("222222222ABCDEFGHJKLMNPQRSTUUUUU")
            .isSuperuser(false)
            .setLockCompletionTime(DEFAULT_TIME)
            .build());
    Domain deletedDomain = persistDeletedDomain("deleted.test", minusDays(DEFAULT_TIME, 1));
    saveRegistryLock(
        createDefaultLockBuilder()
            .setRepoId(deletedDomain.getRepoId())
            .setDomainName("deleted.test")
            .setRegistrarId("adminreg")
            .setVerificationCode("333333333ABCDEFGHJKLMNPQRSTUUUUU")
            .isSuperuser(true)
            .setLockCompletionTime(DEFAULT_TIME)
            .build());
    user =
        user.asBuilder()
            .setUserRoles(
                new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(true).build())
            .build();
    action = createGetAction("adminreg");

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"domainName\":\"example.test\"");
    assertThat(response.getPayload()).doesNotContain("nonsuperuser.test");
    assertThat(response.getPayload()).doesNotContain("deleted.test");
  }

  @ParameterizedTest
  @MethodSource("provideNonAdminRolesForAdminRegistrar")
  void testGet_registryAdminClientId_nonAdminUserDoesNotSeeCrossRegistrarLocks(UserRoles roles)
      throws Exception {
    persistNewRegistrar("adminreg");
    saveRegistryLock(
        createDefaultLockBuilder()
            .setRegistrarId("adminreg")
            .isSuperuser(true)
            .setLockCompletionTime(DEFAULT_TIME)
            .build());
    user = user.asBuilder().setUserRoles(roles).build();
    action = createGetAction("adminreg");

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).isEqualTo("[]");
  }

  @SuppressWarnings("unused")
  static Stream<UserRoles> provideNonAdminRolesForAdminRegistrar() {
    return Stream.of(
        new UserRoles.Builder()
            .setRegistrarRoles(ImmutableMap.of("adminreg", RegistrarRole.PRIMARY_CONTACT))
            .build(),
        new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(false).build());
  }

  @Test
  void testGet_failure_noRegistrarAccess() throws Exception {
    user =
        user.asBuilder()
            .setUserRoles(
                user.getUserRoles().asBuilder().setRegistrarRoles(ImmutableMap.of()).build())
            .build();
    action = createGetAction();
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testGet_failure_noRegistryLockAccess() throws Exception {
    // User has access to the registrar, but not to do locks
    user =
        user.asBuilder()
            .setUserRoles(
                user.getUserRoles()
                    .asBuilder()
                    .setRegistrarRoles(
                        ImmutableMap.of("TheRegistrar", RegistrarRole.ACCOUNT_MANAGER))
                    .build())
            .build();
    action = createGetAction();
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testPost_lock() throws Exception {
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(getMostRecentRegistryLockByRepoId(defaultDomain.getRepoId())).isPresent();
    verifyEmail();
    // Doesn't actually change the status values (hasn't been verified)
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testPost_lock_scryptPasswordToArgon2() throws Exception {
    tm().transact(
            () -> {
              // The salt is not exposed by User (nor should it be), so we query it directly.
              String encodedSalt =
                  tm().query(
                          "SELECT registryLockPasswordSalt FROM User WHERE emailAddress ="
                              + " :emailAddress",
                          String.class)
                      .setParameter("emailAddress", user.getEmailAddress())
                      .getSingleResult();
              byte[] salt = base64().decode(encodedSalt);
              String newHash =
                  PasswordUtils.hashPassword(
                      "registryLockPassword", salt, HashAlgorithm.SCRYPT_P_1);
              // Set password directly, as the Java method would have used Argon2.
              tm().query("UPDATE User SET registryLockPasswordHash = :hash")
                  .setParameter("hash", newHash)
                  .executeUpdate();
            });
    user = loadByEntity(user);
    assertThat(user.getCurrentHashAlgorithm("registryLockPassword").get())
        .isEqualTo(HashAlgorithm.SCRYPT_P_1);
    action = createDefaultPostAction(true);
    action.run();
    verifyEmail();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(getMostRecentRegistryLockByRepoId(defaultDomain.getRepoId())).isPresent();
    user = loadByEntity(user);
    assertThat(user.getCurrentHashAlgorithm("registryLockPassword").get())
        .isEqualTo(HashAlgorithm.ARGON_2_ID);
  }

  @Test
  void testPost_unlock() throws Exception {
    saveRegistryLock(createDefaultLockBuilder().setLockCompletionTime(clock.now()).build());
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    action = createDefaultPostAction(false);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verifyEmail();
    // Doesn't actually change the status values (hasn't been verified)
    assertThat(loadByEntity(defaultDomain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testPost_unlock_relockDuration() throws Exception {
    saveRegistryLock(createDefaultLockBuilder().setLockCompletionTime(clock.now()).build());
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    action =
        createPostAction(
            "example.test", false, "registryLockPassword", Duration.ofDays(1).toMillis());
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verifyEmail();
    RegistryLock savedUnlockRequest =
        getMostRecentRegistryLockByRepoId(defaultDomain.getRepoId()).get();
    assertThat(savedUnlockRequest.getRelockDuration()).hasValue(Duration.ofDays(1));
  }

  @Test
  void testPost_adminUnlockingAdmin() throws Exception {
    saveRegistryLock(
        createDefaultLockBuilder().setLockCompletionTime(clock.now()).isSuperuser(true).build());
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    user =
        user.asBuilder()
            .setUserRoles(
                new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(true).build())
            .build();
    action = createDefaultPostAction(false);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verifyEmail();
  }

  @Test
  void testPost_success_noPasswordForAdmin() throws Exception {
    user =
        user.asBuilder()
            .setUserRoles(
                new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(true).build())
            .build();
    action = createPostAction("example.test", true, "", null);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verifyEmail();
  }

  @Test
  void testPost_failure_noRegistrarAccess() throws Exception {
    user =
        user.asBuilder()
            .setUserRoles(
                user.getUserRoles().asBuilder().setRegistrarRoles(ImmutableMap.of()).build())
            .build();
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testPost_failure_noRegistryLockAccess() throws Exception {
    // User has access to the registrar, but not to do locks
    user =
        user.asBuilder()
            .setUserRoles(
                user.getUserRoles()
                    .asBuilder()
                    .setRegistrarRoles(
                        ImmutableMap.of("TheRegistrar", RegistrarRole.ACCOUNT_MANAGER))
                    .build())
            .build();
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testPost_failure_unlock_noLock() throws Exception {
    action = createDefaultPostAction(false);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Domain example.test is already unlocked");
  }

  @Test
  void testPost_failure_nonAdminUnlockingAdmin() throws Exception {
    saveRegistryLock(
        createDefaultLockBuilder().setLockCompletionTime(clock.now()).isSuperuser(true).build());
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    action = createDefaultPostAction(false);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo("Non-admin user cannot unlock admin-locked domain example.test");
  }

  @Test
  void testPost_failure_wrongRegistrarForDomain() throws Exception {
    persistResource(
        newDomain("otherregistrar.test")
            .asBuilder()
            .setCreationRegistrarId("NewRegistrar")
            .setPersistedCurrentSponsorRegistrarId("NewRegistrar")
            .build());
    action = createPostAction("otherregistrar.test", true, "registryLockPassword", null);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo("Domain otherregistrar.test is not owned by registrar TheRegistrar");
  }

  @Test
  void testPost_failure_notAllowedForRegistrar() throws Exception {
    persistResource(
        loadRegistrar("TheRegistrar").asBuilder().setRegistryLockAllowed(false).build());
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo("Registry lock not allowed for registrar TheRegistrar");
  }

  @Test
  void testPost_failure_noRegistryLockEmail() {
    user = user.asBuilder().setRegistryLockEmailAddress(null).build();
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("User has no registry lock email address");
  }

  @Test
  void testPost_failure_badPassword() throws Exception {
    action = createPostAction("example.test", true, "badPassword", null);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_UNAUTHORIZED);
  }

  @Test
  void testPost_failure_lock_alreadyPendingLock() throws Exception {
    saveRegistryLock(createDefaultLockBuilder().build());
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo("A pending or completed lock action already exists for example.test");
  }

  @Test
  void testPost_failure_alreadyLocked() throws Exception {
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Domain example.test is already locked");
  }

  @Test
  void testPost_failure_alreadyUnlocked() throws Exception {
    saveRegistryLock(
        createDefaultLockBuilder()
            .setLockCompletionTime(clock.now())
            .setUnlockRequestTime(clock.now())
            .setUnlockCompletionTime(clock.now())
            .build());
    action = createDefaultPostAction(false);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Domain example.test is already unlocked");
  }

  @ParameterizedTest
  @CsvSource({
    "SERVER_HOLD, Domain example.test cannot be locked while server statuses are present",
    "PENDING_DELETE, Domain example.test cannot be locked while in pending delete",
  })
  void testPost_failure_lock_disallowedStatus(StatusValue status, String expectedMessage) {
    persistResource(defaultDomain.asBuilder().addStatusValue(status).build());
    action = createDefaultPostAction(true);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo(expectedMessage);
    assertThat(getMostRecentRegistryLockByRepoId(defaultDomain.getRepoId())).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("provideDisallowedUnlockPostCases")
  void testPost_failure_unlock_disallowedState(
      ImmutableSet<StatusValue> statuses, boolean isAdmin, String expectedMessage) {
    saveRegistryLock(
        createDefaultLockBuilder()
            .setLockCompletionTime(DEFAULT_TIME)
            .isSuperuser(isAdmin)
            .build());
    persistResource(defaultDomain.asBuilder().setStatusValues(statuses).build());
    if (isAdmin) {
      user =
          user.asBuilder()
              .setUserRoles(
                  new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(true).build())
              .build();
    }
    action = createDefaultPostAction(false);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo(expectedMessage);
  }

  @SuppressWarnings("unused")
  static Stream<Arguments> provideDisallowedUnlockPostCases() {
    ImmutableSet<StatusValue> lockedWithHold =
        union(REGISTRY_LOCK_STATUSES, ImmutableSet.of(SERVER_HOLD)).immutableCopy();
    String serverStatusMsg =
        "Domain example.test cannot be unlocked while server statuses are present";
    return Stream.of(
        Arguments.of(lockedWithHold, false, serverStatusMsg),
        Arguments.of(lockedWithHold, true, serverStatusMsg),
        Arguments.of(
            ImmutableSet.of(SERVER_DELETE_PROHIBITED, SERVER_UPDATE_PROHIBITED),
            false,
            "Domain example.test is not fully registry-locked"));
  }

  private void saveCompletedLock(Domain domain, String verificationCode) {
    saveRegistryLock(
        createDefaultLockBuilder()
            .setRepoId(domain.getRepoId())
            .setDomainName(domain.getDomainName())
            .setVerificationCode(verificationCode)
            .setLockCompletionTime(DEFAULT_TIME)
            .build());
  }

  private ConsoleRegistryLockAction createDefaultPostAction(boolean isLock) {
    return createPostAction("example.test", isLock, "registryLockPassword", null);
  }

  private ConsoleRegistryLockAction createPostAction(
      String domainName, boolean isLock, String password, Long relockDurationMillis) {
    ConsoleApiParams params = createParams();
    ConsoleRegistryLockPostInput postInput =
        new ConsoleRegistryLockPostInput(domainName, isLock, password, relockDurationMillis);
    return createGenericAction(params, "POST", Optional.of(postInput));
  }

  private ConsoleRegistryLockAction createGetAction() throws IOException {
    return createGetAction("TheRegistrar");
  }

  private ConsoleRegistryLockAction createGetAction(String registrarId) throws IOException {
    return createGenericAction(createParams(), "GET", Optional.empty(), registrarId);
  }

  private ConsoleRegistryLockAction createGenericAction(
      ConsoleApiParams params,
      String method,
      Optional<ConsoleRegistryLockPostInput> optionalPostInput) {
    return createGenericAction(params, method, optionalPostInput, "TheRegistrar");
  }

  private ConsoleRegistryLockAction createGenericAction(
      ConsoleApiParams params,
      String method,
      Optional<ConsoleRegistryLockPostInput> optionalPostInput,
      String registrarId) {
    when(params.request().getMethod()).thenReturn(method);
    when(params.request().getServerName()).thenReturn("registrarconsole.tld");
    when(params.request().getParameter("registrarId")).thenReturn(registrarId);
    DomainLockUtils domainLockUtils =
        new DomainLockUtils(
            new DeterministicStringGenerator(StringGenerator.Alphabets.BASE_58),
            "adminreg",
            new CloudTasksHelper(clock).getTestCloudTasksUtils());
    response = (FakeResponse) params.response();
    ConsoleRegistryLockAction result =
        new ConsoleRegistryLockAction(
            params, domainLockUtils, gmailClient, optionalPostInput, registrarId);
    result.registryAdminClientId = "adminreg";
    return result;
  }

  private ConsoleApiParams createParams() {
    AuthResult authResult = AuthResult.createUser(user);
    return ConsoleApiParamsUtils.createFake(authResult);
  }

  private RegistryLock.Builder createDefaultLockBuilder() {
    return new RegistryLock.Builder()
        .setRepoId(defaultDomain.getRepoId())
        .setDomainName(defaultDomain.getDomainName())
        .setRegistrarId(defaultDomain.getCurrentSponsorRegistrarId())
        .setRegistryLockEmail("johndoe@theregistrar.com")
        .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUUUUU");
  }

  private void verifyEmail() throws Exception {
    ArgumentCaptor<EmailMessage> emailCaptor = ArgumentCaptor.forClass(EmailMessage.class);
    verify(gmailClient).sendEmail(emailCaptor.capture());
    EmailMessage sentMessage = emailCaptor.getValue();
    assertThat(sentMessage.subject()).matches("Registry (un)?lock verification");
    assertThat(sentMessage.body()).isEqualTo(EXPECTED_EMAIL_MESSAGE);
    assertThat(sentMessage.recipients())
        .containsExactly(new InternetAddress("registrylock@theregistrar.com"));
  }
}
