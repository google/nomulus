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

package google.registry.ui.server.console;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistNewRegistrar;
import static google.registry.testing.DatabaseHelper.persistResource;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static jakarta.servlet.http.HttpServletResponse.SC_NOT_FOUND;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.net.MediaType;
import google.registry.model.console.GlobalRole;
import google.registry.model.console.RegistrarRole;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.request.auth.AuthResult;
import google.registry.testing.ConsoleApiParamsUtils;
import google.registry.testing.FakeResponse;
import google.registry.ui.server.console.ConsoleRegistryLockStatusAction.RegistryLockStatusResponse;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ConsoleRegistryLockStatusAction}. */
class ConsoleRegistryLockStatusActionTest extends ConsoleActionBaseTestCase {

  private static final Instant APPLIED_TIME = Instant.parse("2026-01-15T12:00:00.000Z");

  private Domain domain;
  private User registrarUser;

  @BeforeEach
  void beforeEach() {
    createTld("test");
    domain = persistActiveDomain("example.test");
    registrarUser =
        persistResource(
            new User.Builder()
                .setEmailAddress("user@theregistrar.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setRegistrarRoles(
                            ImmutableMap.of("TheRegistrar", RegistrarRole.PRIMARY_CONTACT))
                        .build())
                .build());
  }

  @Test
  void testGet_returnsStatusNamesOnlyWithoutInternalMetadata() {
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableList.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_UPDATE_PROHIBITED,
                            "internal-operator@example.com",
                            APPLIED_TIME,
                            "Confidential internal policy reason"),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_HOLD,
                            "internal-operator@example.com",
                            APPLIED_TIME,
                            "Confidential hold reason"))));

    createAction(registrarUser, "TheRegistrar", "example.test").run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getContentType()).isEqualTo(MediaType.JSON_UTF_8);
    RegistryLockStatusResponse payload =
        GSON.fromJson(response.getPayload(), RegistryLockStatusResponse.class);
    assertThat(payload.domainName()).isEqualTo("example.test");
    assertThat(payload.adminServerStatuses())
        .containsExactly(SERVER_HOLD, SERVER_UPDATE_PROHIBITED)
        .inOrder();
    assertThat(response.getPayload()).doesNotContain("appliedBy");
    assertThat(response.getPayload()).doesNotContain("appliedTime");
    assertThat(response.getPayload()).doesNotContain("reason");
    assertThat(response.getPayload()).doesNotContain("internal-operator@example.com");
    assertThat(response.getPayload()).doesNotContain("Confidential");
  }

  @Test
  void testGet_noAdminStatuses_returnsEmptyList() {
    createAction(registrarUser, "TheRegistrar", "example.test").run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getContentType()).isEqualTo(MediaType.JSON_UTF_8);
    RegistryLockStatusResponse payload =
        GSON.fromJson(response.getPayload(), RegistryLockStatusResponse.class);
    assertThat(payload.domainName()).isEqualTo("example.test");
    assertThat(payload.adminServerStatuses()).isEmpty();
  }

  @Test
  void testGet_otherRegistrarDomain_returnsNotFound() {
    persistResource(
        newDomain("other.test")
            .asBuilder()
            .setPersistedCurrentSponsorRegistrarId("NewRegistrar")
            .build());

    createAction(registrarUser, "TheRegistrar", "other.test").run();
    assertThat(response.getStatus()).isEqualTo(SC_NOT_FOUND);
  }

  @Test
  void testGet_deletedDomain_returnsNotFound() {
    persistDeletedDomain("deleted.test", Instant.parse("2024-04-14T00:00:00.000Z"));
    createAction(registrarUser, "TheRegistrar", "deleted.test").run();
    assertThat(response.getStatus()).isEqualTo(SC_NOT_FOUND);
  }

  @Test
  void testGet_adminWithRegistryAdminClientId_canViewCrossRegistrarDomain() {
    persistNewRegistrar("adminreg");
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(),
                        SERVER_HOLD,
                        "internal-operator@example.com",
                        APPLIED_TIME,
                        "secret")));
    User adminUser =
        persistResource(
            new User.Builder()
                .setEmailAddress("admin@example.com")
                .setUserRoles(
                    new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(true).build())
                .build());

    createAction(adminUser, "adminreg", "example.test").run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getContentType()).isEqualTo(MediaType.JSON_UTF_8);
    RegistryLockStatusResponse payload =
        GSON.fromJson(response.getPayload(), RegistryLockStatusResponse.class);
    assertThat(payload.adminServerStatuses()).containsExactly(SERVER_HOLD);
    assertThat(response.getPayload()).doesNotContain("secret");
  }

  @Test
  void testGet_missingPermission_returnsForbidden() {
    User noLockUser =
        persistResource(
            new User.Builder()
                .setEmailAddress("acct@theregistrar.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setRegistrarRoles(
                            ImmutableMap.of("TheRegistrar", RegistrarRole.ACCOUNT_MANAGER))
                        .build())
                .build());

    createAction(noLockUser, "TheRegistrar", "example.test").run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testGet_invalidDomainName_returnsBadRequestWithoutReflectingInput() {
    createAction(registrarUser, "TheRegistrar", "-<svg onload=alert(1)>.test").run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getContentType()).isEqualTo(MediaType.PLAIN_TEXT_UTF_8);
    assertThat(response.getPayload()).isEqualTo("Invalid domain name");
  }

  private ConsoleRegistryLockStatusAction createAction(
      User user, String registrarId, String domainName) {
    consoleApiParams = ConsoleApiParamsUtils.createFake(AuthResult.createUser(user));
    when(consoleApiParams.request().getMethod()).thenReturn("GET");
    response = (FakeResponse) consoleApiParams.response();
    ConsoleRegistryLockStatusAction action =
        new ConsoleRegistryLockStatusAction(consoleApiParams, registrarId, domainName);
    action.registryAdminClientId = "adminreg";
    return action;
  }
}
