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

import static com.google.common.truth.Truth.assertThat;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.loadByEntity;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableMap;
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
import google.registry.util.StringGenerator;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Tests for {@link ConsoleRegistryLockVerifyAction}. */
public class ConsoleRegistryLockVerifyActionTest extends ConsoleActionBaseTestCase {

  private static final String DEFAULT_CODE = "123456789ABCDEFGHJKLMNPQRSTUUUUU";
  private static final Instant DEFAULT_TIME = Instant.parse("2024-04-15T00:00:00.000Z");
  private Domain defaultDomain;
  private User user;

  private ConsoleRegistryLockVerifyAction action;

  @BeforeEach
  void beforeEach() {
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
    action = createAction(DEFAULT_CODE);
  }

  @Test
  void testSuccess_lock() {
    saveRegistryLock(createDefaultLockBuilder().build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            "{\"action\":\"locked\",\"domainName\":\"example.test\",\"registrarId\":\"TheRegistrar\"}");
    assertThat(loadByEntity(defaultDomain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_unlock() {
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    saveRegistryLock(
        createDefaultLockBuilder()
            .setLockCompletionTime(clock.now())
            .setUnlockRequestTime(clock.now())
            .build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            "{\"action\":\"unlocked\",\"domainName\":\"example.test\",\"registrarId\":\"TheRegistrar\"}");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testSuccess_admin_lock() {
    saveRegistryLock(createDefaultLockBuilder().isSuperuser(true).build());
    user =
        user.asBuilder()
            .setUserRoles(user.getUserRoles().asBuilder().setIsAdmin(true).build())
            .build();
    action = createAction(DEFAULT_CODE);
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            "{\"action\":\"locked\",\"domainName\":\"example.test\",\"registrarId\":\"TheRegistrar\"}");
    assertThat(loadByEntity(defaultDomain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_admin_unlock() {
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    saveRegistryLock(
        createDefaultLockBuilder()
            .isSuperuser(true)
            .setLockCompletionTime(clock.now())
            .setUnlockRequestTime(clock.now())
            .build());
    user =
        user.asBuilder()
            .setUserRoles(user.getUserRoles().asBuilder().setIsAdmin(true).build())
            .build();
    action = createAction(DEFAULT_CODE);
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            "{\"action\":\"unlocked\",\"domainName\":\"example.test\",\"registrarId\":\"TheRegistrar\"}");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testFailure_invalidCode() {
    saveRegistryLock(createDefaultLockBuilder().setVerificationCode("foobar").build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo("Invalid verification code \"123456789ABCDEFGHJKLMNPQRSTUUUUU\"");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testFailure_expiredLock() {
    saveRegistryLock(createDefaultLockBuilder().build());
    clock.advanceBy(Duration.ofDays(1));
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("The pending lock has expired; please try again");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testFailure_nonAdmin_lock() {
    saveRegistryLock(createDefaultLockBuilder().isSuperuser(true).build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Non-admin user cannot complete admin lock");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testFailure_nonAdmin_unlock() {
    persistResource(defaultDomain.asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    saveRegistryLock(
        createDefaultLockBuilder()
            .isSuperuser(true)
            .setLockCompletionTime(clock.now())
            .setUnlockRequestTime(clock.now())
            .build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Non-admin user cannot complete admin unlock");
    assertThat(loadByEntity(defaultDomain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_noPermission() {
    saveRegistryLock(createDefaultLockBuilder().build());
    user = user.asBuilder().setUserRoles(new UserRoles.Builder().build()).build();
    action = createAction(DEFAULT_CODE);
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo(
            "User user@theregistrar.com does not have registry lock permission on registrar"
                + " TheRegistrar");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testFailure_lock_registrarDisallowedAfterRequest() {
    saveRegistryLock(createDefaultLockBuilder().build());
    persistResource(
        loadRegistrar("TheRegistrar").asBuilder().setRegistryLockAllowed(false).build());
    assertBadRequest("Registry lock not allowed for registrar TheRegistrar");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testFailure_lock_serverHoldAddedAfterRequest() {
    saveRegistryLock(createDefaultLockBuilder().build());
    persistResource(defaultDomain.asBuilder().addStatusValue(StatusValue.SERVER_HOLD).build());
    assertBadRequest("Domain example.test cannot be locked while server statuses are present");
    assertThat(loadByEntity(defaultDomain).getStatusValues())
        .containsExactly(StatusValue.INACTIVE, StatusValue.SERVER_HOLD);
  }

  @Test
  void testFailure_unlock_serverHoldAddedAfterRequest() {
    persistResource(
        defaultDomain
            .asBuilder()
            .setStatusValues(REGISTRY_LOCK_STATUSES)
            .addStatusValue(StatusValue.SERVER_HOLD)
            .build());
    saveRegistryLock(
        createDefaultLockBuilder()
            .setLockCompletionTime(DEFAULT_TIME)
            .setUnlockRequestTime(DEFAULT_TIME)
            .build());
    assertBadRequest("Domain example.test cannot be unlocked while server statuses are present");
    assertThat(loadByEntity(defaultDomain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testFailure_lock_closedPendingLock() {
    saveRegistryLock(createDefaultLockBuilder().setUnlockCompletionTime(DEFAULT_TIME).build());
    assertBadRequest("Lock/unlock with code 123456789ABCDEFGHJKLMNPQRSTUUUUU is already completed");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  @Test
  void testFailure_lock_supersededByNewerLock() {
    saveRegistryLock(createDefaultLockBuilder().build());
    clock.advanceOneMilli();
    saveRegistryLock(
        createDefaultLockBuilder()
            .setVerificationCode("999999999ABCDEFGHJKLMNPQRSTUUUUU")
            .isSuperuser(true)
            .build());
    assertBadRequest(
        "The pending lock on example.test has been superseded; please request a new lock");
    assertThat(loadByEntity(defaultDomain).getStatusValues()).containsExactly(StatusValue.INACTIVE);
  }

  private void assertBadRequest(String expectedMessage) {
    action.run();
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo(expectedMessage);
  }

  private RegistryLock.Builder createDefaultLockBuilder() {
    return new RegistryLock.Builder()
        .setRepoId(defaultDomain.getRepoId())
        .setDomainName(defaultDomain.getDomainName())
        .setRegistrarId(defaultDomain.getCurrentSponsorRegistrarId())
        .setRegistryLockEmail("johndoe@theregistrar.com")
        .setVerificationCode(DEFAULT_CODE);
  }

  private ConsoleRegistryLockVerifyAction createAction(String verificationCode) {
    AuthResult authResult = AuthResult.createUser(user);
    ConsoleApiParams params = ConsoleApiParamsUtils.createFake(authResult);
    when(params.request().getMethod()).thenReturn("POST");
    when(params.request().getServerName()).thenReturn("registrarconsole.tld");
    DomainLockUtils domainLockUtils =
        new DomainLockUtils(
            new DeterministicStringGenerator(StringGenerator.Alphabets.BASE_58),
            "adminreg",
            new CloudTasksHelper(clock).getTestCloudTasksUtils());
    response = (FakeResponse) params.response();
    return new ConsoleRegistryLockVerifyAction(params, domainLockUtils, verificationCode);
  }
}
