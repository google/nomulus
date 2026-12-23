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

package google.registry.ui.server.console.domains;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.getHistoryEntriesOfType;
import static google.registry.testing.DatabaseHelper.getOnlyHistoryEntryOfType;
import static google.registry.testing.DatabaseHelper.loadAllOf;
import static google.registry.testing.DatabaseHelper.loadByEntity;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.loadSingleton;
import static google.registry.testing.DatabaseHelper.persistDomainWithDependentResources;
import static google.registry.testing.DatabaseHelper.persistDomainWithPendingTransfer;
import static google.registry.testing.DatabaseHelper.persistNewRegistrar;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.getRegistryLockByRevisionId;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static google.registry.util.DateTimeUtils.minusDays;
import static google.registry.util.DateTimeUtils.minusMonths;
import static google.registry.util.DateTimeUtils.plusDays;
import static google.registry.util.DateTimeUtils.plusMonths;
import static google.registry.util.DateTimeUtils.plusYears;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.gson.JsonElement;
import google.registry.flows.DaggerEppTestComponent;
import google.registry.flows.EppController;
import google.registry.flows.EppTestComponent;
import google.registry.model.console.ConsoleUpdateHistory;
import google.registry.model.console.GlobalRole;
import google.registry.model.console.RegistrarRole;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainHistory;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.eppcommon.Trid;
import google.registry.model.eppoutput.EppOutput;
import google.registry.model.eppoutput.EppResponse;
import google.registry.model.eppoutput.Result;
import google.registry.model.poll.PollMessage;
import google.registry.model.registrar.Registrar;
import google.registry.model.reporting.HistoryEntry;
import google.registry.request.auth.AuthResult;
import google.registry.testing.ConsoleApiParamsUtils;
import google.registry.testing.FakeResponse;
import google.registry.ui.server.console.ConsoleActionBaseTestCase;
import google.registry.ui.server.console.ConsoleApiParams;
import google.registry.ui.server.console.ConsoleHistoryDataAction;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests for {@link ConsoleBulkDomainAction}. */
public class ConsoleBulkDomainActionTest extends ConsoleActionBaseTestCase {

  private static final String REGISTRY_ADMIN_CLIENT_ID = "AdminRegistrar";

  private static final String EXAMPLE_SUCCESS_PAYLOAD =
      """
      {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
      """;

  private static final String SUSPENDED_POLL_MESSAGE =
      "The registry administrator has added the status(es) [serverDeleteProhibited, serverHold,"
          + " serverRenewProhibited, serverTransferProhibited, serverUpdateProhibited].";

  private static final String UNSUSPENDED_POLL_MESSAGE =
      "The registry administrator has removed the status(es) [serverDeleteProhibited, serverHold,"
          + " serverRenewProhibited, serverTransferProhibited, serverUpdateProhibited].";

  private static ImmutableSet<StatusValue> serverSuspensionStatuses =
      ImmutableSet.of(
          StatusValue.SERVER_RENEW_PROHIBITED,
          StatusValue.SERVER_TRANSFER_PROHIBITED,
          StatusValue.SERVER_UPDATE_PROHIBITED,
          StatusValue.SERVER_DELETE_PROHIBITED,
          StatusValue.SERVER_HOLD);

  private EppController eppController;
  private Domain domain;

  @BeforeEach
  void beforeEach() {
    persistNewRegistrar(
        REGISTRY_ADMIN_CLIENT_ID, "Admin Registrar", Registrar.Type.INTERNAL, 9999L);
    eppController =
        DaggerEppTestComponent.builder()
            .fakesAndMocksModule(EppTestComponent.FakesAndMocksModule.create(clock))
            .build()
            .startRequest()
            .eppController();
    domain =
        persistDomainWithDependentResources(
            "example",
            "tld",
            clock.now(),
            minusMonths(clock.now(), 1),
            plusMonths(clock.now(), 11));
  }

  @Test
  void testSuccess_delete() {
    ConsoleBulkDomainAction action =
        createAction(
            "DELETE",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
"""
{"example.tld":{"message":"Command completed successfully; action pending",\
"responseCode":1001}}\
""");
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getDeletionTime()).isEqualTo(plusDays(clock.now(), 35));
    assertThat(updatedDomain.getLastEppUpdateRegistrarId()).isEqualTo("TheRegistrar");
    DomainHistory domainHistory =
        getOnlyHistoryEntryOfType(
            updatedDomain, HistoryEntry.Type.DOMAIN_DELETE, DomainHistory.class);
    assertThat(domainHistory.getRegistrarId()).isEqualTo("TheRegistrar");
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_DELETE);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
  }

  @Test
  void testSuccess_suspend() throws Exception {
    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsAtLeastElementsIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, SUSPENDED_POLL_MESSAGE);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_SUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
  }

  @Test
  void testSuccess_unsuspend() throws Exception {
    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());
    ConsoleBulkDomainAction action =
        createAction(
            "UNSUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")));
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, UNSUSPENDED_POLL_MESSAGE);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_UNSUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
  }

  @Test
  void testHalfSuccess_halfNonexistent() throws Exception {
    ConsoleBulkDomainAction action =
        createAction(
            "DELETE",
            GSON.toJsonTree(
                ImmutableMap.of(
                    "domainList",
                    ImmutableList.of("example.tld", "nonexistent.tld"),
                    "reason",
                    "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
"""
{"example.tld":{"message":"Command completed successfully; action pending","responseCode":1001},\
"nonexistent.tld":{"message":"The domain with given ID (nonexistent.tld) doesn\\u0027t exist.",\
"responseCode":2303}}\
""");
    assertThat(loadByEntity(domain).getDeletionTime()).isEqualTo(plusDays(clock.now(), 35));
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_DELETE);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
  }

  @Test
  void testFailure_badActionString() {
    ConsoleBulkDomainAction action =
        createAction(
            "bad", GSON.toJsonTree(ImmutableMap.of("domainList", ImmutableList.of("domain.tld"))));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo(
            "No enum constant"
                + " google.registry.ui.server.console.domains.ConsoleDomainActionType.BulkAction.bad");
  }

  @Test
  void testFailure_emptyBody() {
    ConsoleBulkDomainAction action = createAction("DELETE", null);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Bulk action payload must be present");
  }

  @Test
  void testFailure_listTooLarge() {
    JsonElement payload =
        GSON.toJsonTree(
            ImmutableMap.of(
                "domainList", Collections.nCopies(6, "domain.tld"), "reason", "reason"));
    ConsoleBulkDomainAction action = createAction("DELETE", payload, fteUser, 5);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo("Cannot process more than 5 domains in a single bulk action");
  }

  @Test
  void testFailure_emptyList() {
    JsonElement payload =
        GSON.toJsonTree(ImmutableMap.of("domainList", ImmutableList.of(), "reason", "reason"));
    ConsoleBulkDomainAction action = createAction("DELETE", payload);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Domain list cannot be empty");
  }

  @Test
  void testFailure_noPermission() {
    JsonElement payload =
        GSON.toJsonTree(
            ImmutableMap.of("domainList", ImmutableList.of("domain.tld"), "reason", "reason"));
    ConsoleBulkDomainAction action =
        createAction(
            "DELETE",
            payload,
            new User.Builder()
                .setEmailAddress("foobar@theregistrar.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setRegistrarRoles(
                            ImmutableMap.of("TheRegistrar", RegistrarRole.ACCOUNT_MANAGER))
                        .build())
                .build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testFailure_disabledRegistrar() {
    persistResource(
        loadRegistrar("TheRegistrar").asBuilder().setState(Registrar.State.DISABLED).build());
    JsonElement payload =
        GSON.toJsonTree(
            ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test"));
    ConsoleBulkDomainAction action = createAction("DELETE", payload);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testFailure_adminDeleteDomainOwnedByDifferentRegistrar() {
    ConsoleBulkDomainAction action =
        createAction(
            "NewRegistrar",
            "DELETE",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Domain example.tld is not owned by registrar NewRegistrar",\
            "responseCode":2201}}\
            """);
    assertThat(loadByEntity(domain).getDeletionTime()).isEqualTo(domain.getDeletionTime());
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  @Test
  void testFailure_adminSuspendDomainOwnedByDifferentRegistrar() {
    ConsoleBulkDomainAction action =
        createAction(
            "NewRegistrar",
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Domain example.tld is not owned by registrar NewRegistrar",\
            "responseCode":2201}}\
            """);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  @Test
  void testHalfSuccess_halfWrongRegistrar() {
    Domain otherDomain =
        persistResource(
            persistDomainWithDependentResources(
                    "other",
                    "tld",
                    clock.now(),
                    minusMonths(clock.now(), 1),
                    plusMonths(clock.now(), 11))
                .asBuilder()
                .setPersistedCurrentSponsorRegistrarId("NewRegistrar")
                .build());
    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of(
                    "domainList", ImmutableList.of("example.tld", "other.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000},\
            "other.tld":{"message":"Domain other.tld is not owned by registrar TheRegistrar",\
            "responseCode":2201}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsAtLeastElementsIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, SUSPENDED_POLL_MESSAGE);
    assertThat(loadByEntity(otherDomain).getStatusValues())
        .containsNoneIn(serverSuspensionStatuses);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_SUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
  }

  @Test
  void testSuccess_duplicateDomainsDeduplicated() {
    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of(
                    "domainList",
                    ImmutableList.of("example.tld", "example.tld"),
                    "reason",
                    "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsAtLeastElementsIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, SUSPENDED_POLL_MESSAGE);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_SUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
  }

  @Test
  void testFailure_nullDomainInList() {
    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of(
                    "domainList", Arrays.asList("example.tld", null), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Domain list cannot contain null entries");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  @Test
  void testFailure_suspendNonexistentDomain() {
    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of(
                    "domainList", ImmutableList.of("nonexistent.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"nonexistent.tld":{"message":\
            "The domain with given ID (nonexistent.tld) doesn\\u0027t exist.",\
            "responseCode":2303}}\
            """);
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  @Test
  void testFailure_deletedDomain() {
    persistResource(domain.asBuilder().setDeletionTime(minusDays(clock.now(), 1)).build());
    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":\
            "The domain with given ID (example.tld) doesn\\u0027t exist.",\
            "responseCode":2303}}\
            """);
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  @Test
  void testFailure_adminSuspendDomainWithExpiredPendingTransferToDifferentRegistrar() {
    persistDomainWithPendingTransfer(
        domain,
        minusDays(clock.now(), 6),
        minusDays(clock.now(), 1),
        plusYears(domain.getRegistrationExpirationTime(), 1));
    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Domain example.tld is not owned by registrar TheRegistrar",\
            "responseCode":2201}}\
            """);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  @Test
  void testFailure_nonexistentRegistrar() {
    JsonElement payload =
        GSON.toJsonTree(
            ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test"));
    ConsoleBulkDomainAction action = createAction("nonexistentRegistrar", "DELETE", payload);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testSuccess_suspend_nonAdminFte() {
    User nonAdminFte =
        persistResource(
            new User.Builder()
                .setEmailAddress("nonadmin-fte@example.com")
                .setUserRoles(
                    new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(false).build())
                .build());
    assertThat(nonAdminFte.getUserRoles().isAdmin()).isFalse();
    persistResource(
        domain.asBuilder().addStatusValue(StatusValue.CLIENT_UPDATE_PROHIBITED).build());

    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "policy")),
            nonAdminFte);
    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsAtLeastElementsIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, SUSPENDED_POLL_MESSAGE);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_SUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
    assertThat(history.getActingUser().getEmailAddress()).isEqualTo("nonadmin-fte@example.com");
  }

  @Test
  void testSuccess_unsuspend_nonAdminFte() {
    User nonAdminFte =
        persistResource(
            new User.Builder()
                .setEmailAddress("nonadmin-fte@example.com")
                .setUserRoles(
                    new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(false).build())
                .build());
    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());

    ConsoleBulkDomainAction action =
        createAction(
            "UNSUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "cured")),
            nonAdminFte);
    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, UNSUSPENDED_POLL_MESSAGE);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_UNSUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
    assertThat(history.getActingUser().getEmailAddress()).isEqualTo("nonadmin-fte@example.com");
  }

  @Test
  void testSuccess_suspend_nonAdminSupportLead() {
    User supportLead =
        persistResource(
            new User.Builder()
                .setEmailAddress("support-lead@example.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setGlobalRole(GlobalRole.SUPPORT_LEAD)
                        .setIsAdmin(false)
                        .build())
                .build());
    assertThat(supportLead.getUserRoles().isAdmin()).isFalse();

    ConsoleBulkDomainAction action =
        createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "policy")),
            supportLead);
    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsAtLeastElementsIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, SUSPENDED_POLL_MESSAGE);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_SUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
    assertThat(history.getActingUser().getEmailAddress()).isEqualTo("support-lead@example.com");
  }

  @Test
  void testSuccess_unsuspend_nonAdminSupportLead() {
    User supportLead =
        persistResource(
            new User.Builder()
                .setEmailAddress("support-lead@example.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setGlobalRole(GlobalRole.SUPPORT_LEAD)
                        .setIsAdmin(false)
                        .build())
                .build());
    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());

    ConsoleBulkDomainAction action =
        createAction(
            "UNSUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "cured")),
            supportLead);
    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Command completed successfully","responseCode":1000}}\
            """);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(updatedDomain, UNSUSPENDED_POLL_MESSAGE);
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_UNSUSPEND);
    assertThat(history.getDescription()).hasValue("TheRegistrar|example.tld");
    assertThat(history.getActingUser().getEmailAddress()).isEqualTo("support-lead@example.com");
  }

  @Test
  void testSuccess_historyQueryableByRegistrarId() {
    User supportLead =
        persistResource(
            new User.Builder()
                .setEmailAddress("support-lead@example.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setGlobalRole(GlobalRole.SUPPORT_LEAD)
                        .setIsAdmin(false)
                        .build())
                .build());
    createAction(
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "policy")),
            supportLead)
        .run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);

    ConsoleApiParams historyParams =
        ConsoleApiParamsUtils.createFake(AuthResult.createUser(supportLead));
    when(historyParams.request().getMethod()).thenReturn("GET");
    FakeResponse historyResponse = (FakeResponse) historyParams.response();
    new ConsoleHistoryDataAction(
            historyParams, "support@example.com", 500, "TheRegistrar", Optional.empty())
        .run();

    assertThat(historyResponse.getStatus()).isEqualTo(SC_OK);
    assertThat(historyResponse.getPayload()).contains("TheRegistrar|example.tld");
    assertThat(historyResponse.getPayload()).contains("DOMAIN_SUSPEND");
  }

  @Test
  void testFailure_suspend_supportAgentForbidden() {
    User supportAgent =
        persistResource(
            new User.Builder()
                .setEmailAddress("support-agent@example.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setGlobalRole(GlobalRole.SUPPORT_AGENT)
                        .setIsAdmin(false)
                        .build())
                .build());
    JsonElement payload =
        GSON.toJsonTree(
            ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "policy"));

    createAction("SUSPEND", payload, supportAgent).run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);

    createAction("UNSUSPEND", payload, supportAgent).run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testFailure_suspend_registrarTechContactForbidden() {
    User techContact =
        persistResource(
            new User.Builder()
                .setEmailAddress("tech@theregistrar.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setRegistrarRoles(
                            ImmutableMap.of("TheRegistrar", RegistrarRole.TECH_CONTACT))
                        .build())
                .build());
    JsonElement payload =
        GSON.toJsonTree(
            ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "policy"));

    createAction("SUSPEND", payload, techContact).run();
    assertThat(response.getStatus()).isEqualTo(SC_FORBIDDEN);
  }

  @Test
  void testFailure_delete_nonAdminDoesNotRunAsSuperuser() {
    User supportLead =
        persistResource(
            new User.Builder()
                .setEmailAddress("support-lead@example.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setGlobalRole(GlobalRole.SUPPORT_LEAD)
                        .setIsAdmin(false)
                        .build())
                .build());
    assertDeleteDoesNotBypassServerDeleteProhibited(supportLead);
  }

  @Test
  void testFailure_suspendDomainOwnedByDifferentRegistrar_nonAdminFte() {
    User nonAdminFte =
        persistResource(
            new User.Builder()
                .setEmailAddress("nonadmin-fte@example.com")
                .setUserRoles(
                    new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(false).build())
                .build());
    assertCrossRegistrarSuspendRejected(nonAdminFte);
  }

  @Test
  void testFailure_unsuspendDomainOwnedByDifferentRegistrar_nonAdminFte() {
    User nonAdminFte =
        persistResource(
            new User.Builder()
                .setEmailAddress("nonadmin-fte@example.com")
                .setUserRoles(
                    new UserRoles.Builder().setGlobalRole(GlobalRole.FTE).setIsAdmin(false).build())
                .build());
    assertCrossRegistrarUnsuspendRejected(nonAdminFte);
  }

  @Test
  void testFailure_suspendDomainOwnedByDifferentRegistrar_nonAdminSupportLead() {
    User supportLead =
        persistResource(
            new User.Builder()
                .setEmailAddress("support-lead@example.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setGlobalRole(GlobalRole.SUPPORT_LEAD)
                        .setIsAdmin(false)
                        .build())
                .build());
    assertCrossRegistrarSuspendRejected(supportLead);
  }

  @Test
  void testFailure_unsuspendDomainOwnedByDifferentRegistrar_nonAdminSupportLead() {
    User supportLead =
        persistResource(
            new User.Builder()
                .setEmailAddress("support-lead@example.com")
                .setUserRoles(
                    new UserRoles.Builder()
                        .setGlobalRole(GlobalRole.SUPPORT_LEAD)
                        .setIsAdmin(false)
                        .build())
                .build());
    assertCrossRegistrarUnsuspendRejected(supportLead);
  }

  @Test
  void testFailure_delete_adminDoesNotRunAsSuperuser() {
    // Superuser deletes (which bypass server statuses and can delete immediately) are only
    // available through the nomulus CLI, not through the bulk domain action, even for admins.
    assertThat(fteUser.getUserRoles().isAdmin()).isTrue();
    assertDeleteDoesNotBypassServerDeleteProhibited(fteUser);
  }

  @Test
  void testSuccess_suspend_alreadyRegistryLocked_addsOnlyMissingStatusesAndPreservesLock() {
    RegistryLock openLock = persistLockedDomain(false);
    runBulkAction("SUSPEND", "policy", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsAtLeastElementsIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(
        updatedDomain,
        "The registry administrator has added the status(es) [serverHold, serverRenewProhibited].");
    assertThat(
            getRegistryLockByRevisionId(openLock.getRevisionId()).get().getUnlockCompletionTime())
        .isEmpty();
    assertSingleConsoleHistory(
        ConsoleUpdateHistory.Type.DOMAIN_SUSPEND, "TheRegistrar|example.tld");
  }

  @Test
  void testSuccess_unsuspend_partialStatuses_removesOnlyPresentStatuses() {
    persistResource(
        domain
            .asBuilder()
            .addStatusValues(
                ImmutableSet.of(StatusValue.SERVER_HOLD, StatusValue.SERVER_RENEW_PROHIBITED))
            .build());
    runBulkAction("UNSUSPEND", "cured", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    Domain updatedDomain = loadByEntity(domain);
    assertThat(updatedDomain.getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertSuperuserUpdateRecorded(
        updatedDomain,
        "The registry administrator has removed the status(es) [serverHold,"
            + " serverRenewProhibited].");
    assertSingleConsoleHistory(
        ConsoleUpdateHistory.Type.DOMAIN_UNSUSPEND, "TheRegistrar|example.tld");
  }

  static Stream<Arguments> noopStatusCases() {
    return Stream.of(
        Arguments.of("SUSPEND", serverSuspensionStatuses),
        Arguments.of("UNSUSPEND", ImmutableSet.of()),
        Arguments.of("UNSUSPEND", ImmutableSet.of(StatusValue.SERVER_DELETE_PROHIBITED)));
  }

  @ParameterizedTest
  @MethodSource("noopStatusCases")
  void testSuccess_noopStatusDiff_skipsEppAndHistory(
      String action, ImmutableSet<StatusValue> initialStatuses) {
    if (!initialStatuses.isEmpty()) {
      persistResource(domain.asBuilder().addStatusValues(initialStatuses).build());
    }
    runBulkAction(action, "policy", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues()).containsAtLeastElementsIn(initialStatuses);
    assertNoopSideEffects();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void testSuccess_unsuspend_nonAdminSupportLead_doesNotStripActiveLock(boolean isSuperuserLock) {
    User supportLead = persistSupportLead();
    RegistryLock openLock = persistLockedDomain(isSuperuserLock);
    runBulkAction("UNSUSPEND", "cured", supportLead, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(
            getRegistryLockByRevisionId(openLock.getRevisionId()).get().getUnlockCompletionTime())
        .isEmpty();
    assertNoopSideEffects();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void testSuccess_suspendThenUnsuspend_nonAdminSupportLead_preservesActiveLock(
      boolean isSuperuserLock) {
    User supportLead = persistSupportLead();
    RegistryLock openLock = persistLockedDomain(isSuperuserLock);

    runBulkAction("SUSPEND", "policy", supportLead, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);

    runBulkAction("UNSUSPEND", "cured", supportLead, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    Domain afterUnsuspend = loadByEntity(domain);
    assertThat(afterUnsuspend.getStatusValues()).containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(afterUnsuspend.getStatusValues())
        .containsNoneOf(StatusValue.SERVER_HOLD, StatusValue.SERVER_RENEW_PROHIBITED);
    assertThat(
            getRegistryLockByRevisionId(openLock.getRevisionId()).get().getUnlockCompletionTime())
        .isEmpty();
  }

  static Stream<Arguments> unmanagedServerLockCases() {
    return Stream.of(
        Arguments.of(REGISTRY_LOCK_STATUSES, false, false),
        Arguments.of(ImmutableSet.of(StatusValue.SERVER_DELETE_PROHIBITED), false, false),
        Arguments.of(REGISTRY_LOCK_STATUSES, true, false),
        Arguments.of(
            ImmutableSet.of(StatusValue.SERVER_HOLD, StatusValue.SERVER_DELETE_PROHIBITED),
            false,
            true));
  }

  @ParameterizedTest
  @MethodSource("unmanagedServerLockCases")
  void testFailure_suspend_unmanagedServerLock_rejectedAndNotStrippedByUnsuspend(
      ImmutableSet<StatusValue> initialStatuses,
      boolean addSupersededLock,
      boolean expectUnsuspendRejected) {
    User supportLead = persistSupportLead();
    persistResource(domain.asBuilder().addStatusValues(initialStatuses).build());
    if (addSupersededLock) {
      saveSupersededLockRows(false);
    }

    runBulkAction("SUSPEND", "policy", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(domain).getStatusValues()).containsAtLeastElementsIn(initialStatuses);
    assertNoopSideEffects();

    runBulkAction("UNSUSPEND", "cured", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    if (expectUnsuspendRejected) {
      assertThat(response.getPayload()).contains("\"responseCode\":2304");
    } else {
      assertThat(response.getPayload()).isEqualTo(EXAMPLE_SUCCESS_PAYLOAD);
    }
    assertThat(loadByEntity(domain).getStatusValues()).containsAtLeastElementsIn(initialStatuses);
    assertNoopSideEffects();
  }

  static Stream<Arguments> disallowedDomainStateCases() {
    return Stream.of(
        Arguments.of(ImmutableSet.of(StatusValue.PENDING_DELETE), false),
        Arguments.of(
            ImmutableSet.<StatusValue>builder()
                .addAll(serverSuspensionStatuses)
                .add(StatusValue.PENDING_DELETE)
                .build(),
            false),
        Arguments.of(REGISTRY_LOCK_STATUSES, true),
        Arguments.of(serverSuspensionStatuses, true));
  }

  @ParameterizedTest
  @MethodSource("disallowedDomainStateCases")
  void testFailure_suspendAndUnsuspend_disallowedDomainState_rejected(
      ImmutableSet<StatusValue> initialStatuses, boolean disableAutorenew) {
    User supportLead = persistSupportLead();
    Domain.Builder domainBuilder = domain.asBuilder().addStatusValues(initialStatuses);
    if (disableAutorenew) {
      domainBuilder.setAutorenewEndTime(Optional.of(clock.now()));
    }
    persistResource(domainBuilder.build());

    for (String action : ImmutableList.of("SUSPEND", "UNSUSPEND")) {
      runBulkAction(action, "policy", supportLead, "example.tld");
      assertThat(response.getStatus()).isEqualTo(SC_OK);
      assertThat(response.getPayload()).contains("\"responseCode\":2304");
      assertThat(loadByEntity(domain).getStatusValues()).containsAtLeastElementsIn(initialStatuses);
      assertNoopSideEffects();
    }
  }

  static Stream<Arguments> applicableAutomatedRelockOwners() {
    return Stream.of(
        Arguments.of(false, "TheRegistrar"), Arguments.of(true, REGISTRY_ADMIN_CLIENT_ID));
  }

  @ParameterizedTest
  @MethodSource("applicableAutomatedRelockOwners")
  void testPendingAutomatedRelock_futureRelock_rejectsSuspendAndAllowsUnsuspend(
      boolean isSuperuserLock, String lockRegistrarId) {
    User supportLead = persistSupportLead();
    saveRegistryLock(
        newLockBuilder(isSuperuserLock, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistrarId(lockRegistrarId)
            .setLockCompletionTime(minusDays(clock.now(), 2))
            .setUnlockCompletionTime(minusDays(clock.now(), 1))
            .setRelockDuration(Duration.ofDays(2))
            .build());

    runBulkAction("SUSPEND", "policy", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();

    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());
    runBulkAction("UNSUSPEND", "cured", supportLead, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
  }

  @ParameterizedTest
  @MethodSource("applicableAutomatedRelockOwners")
  void testFailure_overdueAutomatedRelock_rejectedOnSuspendAndUnsuspend(
      boolean isSuperuserLock, String lockRegistrarId) {
    User supportLead = persistSupportLead();
    saveRegistryLock(
        newLockBuilder(isSuperuserLock, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistrarId(lockRegistrarId)
            .setLockCompletionTime(minusDays(clock.now(), 4))
            .setUnlockCompletionTime(minusDays(clock.now(), 3))
            .setRelockDuration(Duration.ofDays(2))
            .build());

    runBulkAction("SUSPEND", "policy", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();

    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());
    runBulkAction("UNSUSPEND", "cured", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);
    assertNoopSideEffects();
  }

  static Stream<ImmutableSet<StatusValue>> staleOpenRegistryLockStatusCases() {
    return Stream.of(
        ImmutableSet.of(),
        ImmutableSet.of(StatusValue.SERVER_HOLD),
        ImmutableSet.of(StatusValue.SERVER_DELETE_PROHIBITED),
        ImmutableSet.of(StatusValue.SERVER_HOLD, StatusValue.SERVER_DELETE_PROHIBITED));
  }

  @ParameterizedTest
  @MethodSource("staleOpenRegistryLockStatusCases")
  void testFailure_suspendAndUnsuspend_staleOpenRegistryLock_rejected(
      ImmutableSet<StatusValue> initialStatuses) {
    User supportLead = persistSupportLead();
    saveRegistryLock(
        newLockBuilder(false, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(clock.now())
            .build());
    if (!initialStatuses.isEmpty()) {
      persistResource(domain.asBuilder().addStatusValues(initialStatuses).build());
    }

    for (String action : ImmutableList.of("SUSPEND", "UNSUSPEND")) {
      runBulkAction(action, "policy", supportLead, "example.tld");
      assertThat(response.getStatus()).isEqualTo(SC_OK);
      assertThat(response.getPayload()).contains("\"responseCode\":2304");
      assertThat(loadByEntity(domain).getStatusValues()).containsAtLeastElementsIn(initialStatuses);
      assertNoopSideEffects();
    }
  }

  static Stream<Arguments> ignoredCrossRegistrarPendingRelockCases() {
    return Stream.of(
        Arguments.of(false, "NewRegistrar", false),
        Arguments.of(false, "NewRegistrar", true),
        Arguments.of(true, "NewRegistrar", false),
        Arguments.of(true, "NewRegistrar", true),
        Arguments.of(false, REGISTRY_ADMIN_CLIENT_ID, true));
  }

  @ParameterizedTest
  @MethodSource("ignoredCrossRegistrarPendingRelockCases")
  void testSuccess_suspendThenUnsuspend_priorRegistrarPendingRelockIgnoredAfterTransfer(
      boolean isSuperuserLock, String lockRegistrarId, boolean overdue) {
    saveRegistryLock(
        newLockBuilder(isSuperuserLock, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistrarId(lockRegistrarId)
            .setLockCompletionTime(minusDays(clock.now(), 4))
            .setUnlockCompletionTime(minusDays(clock.now(), overdue ? 3 : 1))
            .setRelockDuration(Duration.ofDays(2))
            .build());

    runBulkAction("SUSPEND", "policy", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);

    runBulkAction("UNSUSPEND", "cured", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
  }

  @ParameterizedTest
  @ValueSource(strings = {"normal", "sameTimestamp", "clockSkew"})
  void testSuccess_suspendThenUnsuspend_unlockedThenRelocked_preservesActiveLock(String scenario) {
    saveRegistryLock(
        newLockBuilder(false, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(minusDays(clock.now(), 2))
            .setUnlockCompletionTime(
                scenario.equals("normal") ? minusDays(clock.now(), 1) : clock.now())
            .build());
    RegistryLock relock =
        saveRegistryLock(
            newLockBuilder(false, "223456789ABCDEFGHJKLMNPQRSTUVWXY")
                .setLockCompletionTime(
                    scenario.equals("clockSkew") ? minusDays(clock.now(), 1) : clock.now())
                .build());
    persistResource(domain.asBuilder().addStatusValues(REGISTRY_LOCK_STATUSES).build());

    runBulkAction("SUSPEND", "policy", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);

    runBulkAction("UNSUSPEND", "cured", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    Domain afterUnsuspend = loadByEntity(domain);
    assertThat(afterUnsuspend.getStatusValues()).containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(afterUnsuspend.getStatusValues())
        .containsNoneOf(StatusValue.SERVER_HOLD, StatusValue.SERVER_RENEW_PROHIBITED);
    assertThat(getRegistryLockByRevisionId(relock.getRevisionId()).get().getUnlockCompletionTime())
        .isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void testFailure_suspendAndUnsuspend_unexpiredPendingLockRequest_rejected(
      boolean isSuperuserLock) {
    User supportLead = persistSupportLead();
    RegistryLock pendingLock =
        saveRegistryLock(
            newLockBuilder(isSuperuserLock, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
                .setRegistrarId(isSuperuserLock ? REGISTRY_ADMIN_CLIENT_ID : "TheRegistrar")
                .build());

    runBulkAction("SUSPEND", "policy", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertThat(getRegistryLockByRevisionId(pendingLock.getRevisionId())).isPresent();
    assertNoopSideEffects();

    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());
    runBulkAction("UNSUSPEND", "cured", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);
    assertThat(getRegistryLockByRevisionId(pendingLock.getRevisionId())).isPresent();
    assertNoopSideEffects();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void testPendingAutomatedRelock_superuserRelockShadowedByNewerNonSuperuserCycle_stillEnforced(
      boolean overdue) {
    User supportLead = persistSupportLead();
    saveRegistryLock(
        newLockBuilder(true, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setRegistrarId(REGISTRY_ADMIN_CLIENT_ID)
            .setLockCompletionTime(minusDays(clock.now(), 5))
            .setUnlockCompletionTime(minusDays(clock.now(), overdue ? 4 : 1))
            .setRelockDuration(Duration.ofDays(2))
            .build());
    // A newer non-superuser lock/unlock cycle does not satisfy or link a prior superuser relock.
    saveRegistryLock(
        newLockBuilder(false, "223456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(minusDays(clock.now(), 3))
            .setUnlockCompletionTime(minusDays(clock.now(), 2))
            .build());

    runBulkAction("SUSPEND", "policy", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();

    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());
    runBulkAction("UNSUSPEND", "cured", supportLead, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    if (overdue) {
      assertThat(response.getPayload()).contains("\"responseCode\":2304");
      assertThat(loadByEntity(domain).getStatusValues())
          .containsAtLeastElementsIn(serverSuspensionStatuses);
      assertNoopSideEffects();
    } else {
      assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
      assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    }
  }

  @Test
  void testFailure_failedEppOutput_rollsBackPartialTransactionWrites() {
    EppController failingController = mock(EppController.class);
    when(failingController.handleEppCommand(any(), any(), any(), anyBoolean(), anyBoolean(), any()))
        .thenAnswer(
            invocation -> {
              tm().update(domain.asBuilder().addStatusValue(StatusValue.SERVER_HOLD).build());
              return EppOutput.create(
                  new EppResponse.Builder()
                      .setResult(Result.create(Result.Code.COMMAND_FAILED))
                      .setTrid(Trid.create("RegistryConsole", "server-trid"))
                      .build());
            });
    eppController = failingController;

    runBulkAction("SUSPEND", "policy", fteUser, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2400");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "completedUnlock",
        "expiredPendingLock",
        "supersededOpenLock",
        "supersededSameTimestamp"
      })
  void testSuccess_suspendThenUnsuspend_inactiveRegistryLockRows_removesAllStatuses(
      String scenario) {
    switch (scenario) {
      case "completedUnlock" ->
          saveRegistryLock(
              newLockBuilder(false, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
                  .setLockCompletionTime(minusDays(clock.now(), 2))
                  .setUnlockCompletionTime(minusDays(clock.now(), 1))
                  .build());
      case "expiredPendingLock" -> {
        saveRegistryLock(newLockBuilder(false, "123456789ABCDEFGHJKLMNPQRSTUVWXY").build());
        clock.advanceBy(Duration.ofHours(2));
      }
      case "supersededOpenLock" -> saveSupersededLockRows(false);
      case "supersededSameTimestamp" -> saveSupersededLockRows(true);
      default -> throw new IllegalArgumentException(scenario);
    }

    runBulkAction("SUSPEND", "policy", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);

    runBulkAction("UNSUSPEND", "cured", fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertThat(loadAllOf(ConsoleUpdateHistory.class)).hasSize(2);
  }

  @Test
  void testFailure_delete_reasonPlaceholderDomainName_doesNotDeleteTargetDomain() {
    runBulkAction("DELETE", "example.tld", fteUser, "%REASON%");
    assertOkPayload(
        """
        {"%REASON%":{"message":"The domain with given ID (%REASON%) doesn\\u0027t exist.",\
        "responseCode":2303}}\
        """);
    assertThat(loadByEntity(domain).getDeletionTime()).isEqualTo(domain.getDeletionTime());
    assertThat(getHistoryEntriesOfType(domain, HistoryEntry.Type.DOMAIN_DELETE)).isEmpty();
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  @Test
  void testSuccess_delete_reasonWithPlaceholderAndXmlSpecialChars() {
    String trickyReason = "user %DOMAIN_NAME% <req> & \"quoted\"";
    runBulkAction("DELETE", trickyReason, fteUser, "example.tld");
    assertOkPayload(
        """
        {"example.tld":{"message":"Command completed successfully; action pending",\
        "responseCode":1001}}\
        """);
    DomainHistory history =
        getOnlyHistoryEntryOfType(domain, HistoryEntry.Type.DOMAIN_DELETE, DomainHistory.class);
    assertThat(history.getReason()).isEqualTo(trickyReason);
    assertThat(history.getRequestedByRegistrar()).isTrue();
  }

  @Test
  void testSuccess_suspendAndUnsuspend_reasonWithPlaceholderAndXmlSpecialChars() {
    String trickyReason = "policy %STATUSES% <tag> & \"quoted\" \uD83D\uDE00";
    runBulkAction("SUSPEND", trickyReason, fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);

    runBulkAction("UNSUSPEND", trickyReason, fteUser, "example.tld");
    assertOkPayload(EXAMPLE_SUCCESS_PAYLOAD);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);

    ImmutableList<DomainHistory> histories =
        getHistoryEntriesOfType(domain, HistoryEntry.Type.DOMAIN_UPDATE, DomainHistory.class);
    assertThat(histories).hasSize(2);
    assertThat(histories.get(0).getReason()).isEqualTo("Console suspension: " + trickyReason);
    assertThat(histories.get(1).getReason()).isEqualTo("Console unsuspension: " + trickyReason);
  }

  static Stream<String> invalidDomainNames() {
    return Stream.of("", "   ", "a".repeat(256), "bad\u0000.tld", "bad\u0007.tld");
  }

  @ParameterizedTest
  @MethodSource("invalidDomainNames")
  void testFailure_invalidDomainName_rejectedBeforeMutation(String invalidDomain) {
    runBulkAction("SUSPEND", "policy", fteUser, "example.tld", invalidDomain);
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload())
        .isEqualTo(
            "Domain names must be non-blank, valid XML 1.0 strings of at most 255 characters");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "bad\u0000reason",
        "bad\u0007reason",
        "bad\uD800reason",
        "bad\uD800",
        "\uDC00bad",
        "bad\uFFFE",
        "bad\uFFFF"
      })
  void testFailure_invalidXmlCharactersInReason_rejectedBeforeMutation(String invalidReason) {
    runBulkAction("SUSPEND", invalidReason, fteUser, "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Reason contains invalid XML characters");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();
  }

  @Test
  void testFailure_reasonTooLong_rejectedBeforeMutation() {
    runBulkAction(
        "SUSPEND",
        "a".repeat(ConsoleDomainActionType.MAX_REASON_LENGTH + 1),
        fteUser,
        "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Reason must be at most 1024 characters");
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();
  }

  static Stream<Arguments> malformedPayloads() {
    return Stream.of(
        Arguments.of("[]", "Bulk action payload must be a JSON object"),
        Arguments.of("{\"reason\":\"policy\"}", "Domain list must be an array"),
        Arguments.of(
            "{\"domainList\":\"example.tld\",\"reason\":\"policy\"}",
            "Domain list must be an array"),
        Arguments.of("{\"domainList\":{},\"reason\":\"policy\"}", "Domain list must be an array"),
        Arguments.of(
            "{\"domainList\":[123],\"reason\":\"policy\"}", "Domain list entries must be strings"),
        Arguments.of(
            "{\"domainList\":[true],\"reason\":\"policy\"}", "Domain list entries must be strings"),
        Arguments.of(
            "{\"domainList\":[{}],\"reason\":\"policy\"}", "Domain list entries must be strings"),
        Arguments.of("{\"domainList\":[\"example.tld\"]}", "Reason must be a string"),
        Arguments.of(
            "{\"domainList\":[\"example.tld\"],\"reason\":null}", "Reason must be a string"),
        Arguments.of(
            "{\"domainList\":[\"example.tld\"],\"reason\":123}", "Reason must be a string"));
  }

  @ParameterizedTest
  @MethodSource("malformedPayloads")
  void testFailure_malformedPayloadOrReason_rejectedBeforeMutation(
      String jsonPayload, String expectedError) {
    createAction("SUSPEND", GSON.fromJson(jsonPayload, JsonElement.class)).run();
    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo(expectedError);
    assertThat(loadByEntity(domain).getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertNoopSideEffects();
  }

  @Test
  void testSuccess_suspend_mixedAlreadySuspendedAndUnsuspendedDomains() {
    Domain otherDomain =
        persistDomainWithDependentResources(
            "other", "tld", clock.now(), minusMonths(clock.now(), 1), plusMonths(clock.now(), 11));
    persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());

    runBulkAction("SUSPEND", "policy", fteUser, "example.tld", "other.tld");
    assertOkPayload(
        """
        {"example.tld":{"message":"Command completed successfully","responseCode":1000},\
        "other.tld":{"message":"Command completed successfully","responseCode":1000}}\
        """);
    assertThat(loadByEntity(otherDomain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);
    assertThat(getHistoryEntriesOfType(domain, HistoryEntry.Type.DOMAIN_UPDATE)).isEmpty();
    assertSingleConsoleHistory(ConsoleUpdateHistory.Type.DOMAIN_SUSPEND, "TheRegistrar|other.tld");
  }

  @Test
  void testSuccess_suspend_mixedMutatedAndRejectedDomains_recordsAtomicHistoryForMutatedOnly() {
    Domain otherDomain =
        persistDomainWithDependentResources(
            "other", "tld", clock.now(), minusMonths(clock.now(), 1), plusMonths(clock.now(), 11));
    persistResource(
        domain.asBuilder().addStatusValue(StatusValue.SERVER_DELETE_PROHIBITED).build());

    runBulkAction("SUSPEND", "policy", fteUser, "other.tld", "example.tld");
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .contains(
            "\"other.tld\":{\"message\":\"Command completed successfully\","
                + "\"responseCode\":1000}");
    assertThat(response.getPayload()).contains("\"example.tld\":{\"message\":\"Domain example.tld");
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(otherDomain).getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);
    assertThat(getHistoryEntriesOfType(domain, HistoryEntry.Type.DOMAIN_UPDATE)).isEmpty();
    DomainHistory otherHistory =
        getOnlyHistoryEntryOfType(
            otherDomain, HistoryEntry.Type.DOMAIN_UPDATE, DomainHistory.class);
    ConsoleUpdateHistory consoleHistory = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(consoleHistory.getType()).isEqualTo(ConsoleUpdateHistory.Type.DOMAIN_SUSPEND);
    assertThat(consoleHistory.getDescription()).hasValue("TheRegistrar|other.tld");
    assertThat(consoleHistory.getModificationTime()).isEqualTo(otherHistory.getModificationTime());
  }

  private User persistSupportLead() {
    return persistResource(
        new User.Builder()
            .setEmailAddress("support-lead@example.com")
            .setUserRoles(
                new UserRoles.Builder()
                    .setGlobalRole(GlobalRole.SUPPORT_LEAD)
                    .setIsAdmin(false)
                    .build())
            .build());
  }

  private RegistryLock.Builder newLockBuilder(boolean isSuperuserLock, String verificationCode) {
    RegistryLock.Builder lockBuilder =
        new RegistryLock.Builder()
            .setRepoId(domain.getRepoId())
            .setDomainName(domain.getDomainName())
            .setRegistrarId("TheRegistrar")
            .setVerificationCode(verificationCode)
            .isSuperuser(isSuperuserLock);
    if (!isSuperuserLock) {
      lockBuilder.setRegistryLockEmail("user@theregistrar.com");
    }
    return lockBuilder;
  }

  private RegistryLock persistLockedDomain(boolean isSuperuserLock) {
    persistResource(domain.asBuilder().addStatusValues(REGISTRY_LOCK_STATUSES).build());
    return saveRegistryLock(
        newLockBuilder(isSuperuserLock, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(clock.now())
            .build());
  }

  private void saveSupersededLockRows(boolean sameTimestamp) {
    saveRegistryLock(
        newLockBuilder(false, "123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(sameTimestamp ? clock.now() : minusDays(clock.now(), 3))
            .build());
    saveRegistryLock(
        newLockBuilder(true, "223456789ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(sameTimestamp ? clock.now() : minusDays(clock.now(), 2))
            .setUnlockCompletionTime(sameTimestamp ? clock.now() : minusDays(clock.now(), 1))
            .build());
  }

  private void runBulkAction(String action, String reason, User user, String... domains) {
    createAction(
            action,
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.copyOf(domains), "reason", reason)),
            user)
        .run();
  }

  private void assertOkPayload(String expectedPayload) {
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).isEqualTo(expectedPayload);
  }

  private void assertNoopSideEffects() {
    assertThat(getHistoryEntriesOfType(domain, HistoryEntry.Type.DOMAIN_UPDATE)).isEmpty();
    assertThat(loadSingleton(PollMessage.OneTime.class)).isEmpty();
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  private void assertSingleConsoleHistory(
      ConsoleUpdateHistory.Type expectedType, String expectedDescription) {
    ConsoleUpdateHistory history = loadSingleton(ConsoleUpdateHistory.class).get();
    assertThat(history.getType()).isEqualTo(expectedType);
    assertThat(history.getDescription()).hasValue(expectedDescription);
  }

  private void assertCrossRegistrarSuspendRejected(User user) {
    assertThat(user.getUserRoles().isAdmin()).isFalse();
    createAction(
            "NewRegistrar",
            "SUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "policy")),
            user)
        .run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Domain example.tld is not owned by registrar NewRegistrar",\
            "responseCode":2201}}\
            """);
    Domain reloadedDomain = loadByEntity(domain);
    assertThat(reloadedDomain.getStatusValues()).containsNoneIn(serverSuspensionStatuses);
    assertThat(reloadedDomain).isEqualTo(domain);
    assertThat(loadSingleton(PollMessage.OneTime.class)).isEmpty();
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  private void assertCrossRegistrarUnsuspendRejected(User user) {
    assertThat(user.getUserRoles().isAdmin()).isFalse();
    Domain suspendedDomain =
        persistResource(domain.asBuilder().addStatusValues(serverSuspensionStatuses).build());
    createAction(
            "NewRegistrar",
            "UNSUSPEND",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "cured")),
            user)
        .run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload())
        .isEqualTo(
            """
            {"example.tld":{"message":"Domain example.tld is not owned by registrar NewRegistrar",\
            "responseCode":2201}}\
            """);
    Domain reloadedDomain = loadByEntity(suspendedDomain);
    assertThat(reloadedDomain.getStatusValues())
        .containsAtLeastElementsIn(serverSuspensionStatuses);
    assertThat(reloadedDomain).isEqualTo(suspendedDomain);
    assertThat(loadSingleton(PollMessage.OneTime.class)).isEmpty();
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  private void assertDeleteDoesNotBypassServerDeleteProhibited(User user) {
    Domain lockedDomain =
        persistResource(
            domain.asBuilder().addStatusValue(StatusValue.SERVER_DELETE_PROHIBITED).build());

    createAction(
            "DELETE",
            GSON.toJsonTree(
                ImmutableMap.of("domainList", ImmutableList.of("example.tld"), "reason", "test")),
            user)
        .run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("\"responseCode\":2304");
    assertThat(loadByEntity(lockedDomain)).isEqualTo(lockedDomain);
    assertThat(loadSingleton(ConsoleUpdateHistory.class)).isEmpty();
  }

  private void assertSuperuserUpdateRecorded(Domain updatedDomain, String expectedPollMessage) {
    assertThat(updatedDomain.getLastEppUpdateRegistrarId()).isEqualTo(REGISTRY_ADMIN_CLIENT_ID);
    DomainHistory domainHistory =
        getOnlyHistoryEntryOfType(
            updatedDomain, HistoryEntry.Type.DOMAIN_UPDATE, DomainHistory.class);
    assertThat(domainHistory.getRegistrarId()).isEqualTo(REGISTRY_ADMIN_CLIENT_ID);
    PollMessage.OneTime pollMessage = loadSingleton(PollMessage.OneTime.class).get();
    assertThat(pollMessage.getRegistrarId()).isEqualTo("TheRegistrar");
    assertThat(pollMessage.getMsg()).isEqualTo(expectedPollMessage);
  }

  private ConsoleBulkDomainAction createAction(String action, JsonElement payload) {
    return createAction("TheRegistrar", action, payload, fteUser, 500);
  }

  private ConsoleBulkDomainAction createAction(
      String registrarId, String action, JsonElement payload) {
    return createAction(registrarId, action, payload, fteUser, 500);
  }

  private ConsoleBulkDomainAction createAction(
      String registrarId, String action, JsonElement payload, User user) {
    return createAction(registrarId, action, payload, user, 500);
  }

  private ConsoleBulkDomainAction createAction(String action, JsonElement payload, User user) {
    return createAction("TheRegistrar", action, payload, user, 500);
  }

  private ConsoleBulkDomainAction createAction(
      String action, JsonElement payload, User user, int limit) {
    return createAction("TheRegistrar", action, payload, user, limit);
  }

  private ConsoleBulkDomainAction createAction(
      String registrarId, String action, JsonElement payload, User user, int limit) {
    AuthResult authResult = AuthResult.createUser(user);
    ConsoleApiParams params = ConsoleApiParamsUtils.createFake(authResult);
    when(params.request().getMethod()).thenReturn("POST");
    response = (FakeResponse) params.response();
    return new ConsoleBulkDomainAction(
        params,
        eppController,
        limit,
        REGISTRY_ADMIN_CLIENT_ID,
        registrarId,
        action,
        Optional.ofNullable(payload));
  }
}
