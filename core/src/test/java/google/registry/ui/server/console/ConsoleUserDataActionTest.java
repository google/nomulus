// Copyright 2023 The Nomulus Authors. All Rights Reserved.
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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;
import static google.registry.model.common.FeatureFlag.FeatureStatus.ACTIVE;
import static google.registry.model.common.FeatureFlag.FeatureStatus.INACTIVE;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedMap;
import google.registry.model.common.FeatureFlag;
import google.registry.model.common.FeatureFlag.FeatureStatus;
import google.registry.model.console.GlobalRole;
import google.registry.model.console.RegistrarRole;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.request.auth.AuthResult;
import google.registry.testing.ConsoleApiParamsUtils;
import google.registry.testing.FakeResponse;
import google.registry.util.Clock;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Tests for {@link google.registry.ui.server.console.ConsoleUserDataAction}. */
class ConsoleUserDataActionTest extends ConsoleActionBaseTestCase {

  @Test
  void testSuccess_hasXSRFCookie() throws IOException {
    ConsoleUserDataAction action = createAction(Optional.of(consoleApiParams));
    action.run();
    List<Cookie> cookies = response.getCookies();
    assertThat(cookies.stream().map(cookie -> cookie.getName()).collect(toImmutableList()))
        .containsExactly("X-CSRF-Token");
  }

  @Test
  void testSuccess_getContactInfo() throws IOException {
    ConsoleUserDataAction action = createAction(Optional.of(consoleApiParams));
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    Map<?, ?> jsonObject = GSON.fromJson(response.getPayload(), Map.class);
    assertThat(jsonObject)
        .containsExactly(
            "userRoles",
            ImmutableMap.of(),
            "isAdmin",
            true,
            "technicalDocsUrl",
            "test",
            "globalRole",
            "FTE",
            "productName",
            "Nomulus",
            "supportPhoneNumber",
            "+1 (212) 867 5309",
            "supportEmail",
            "support@example.com",
            "allowEppClientCertHostnameAuth",
            false);
  }

  @Test
  void testSuccess_allowEppClientCertHostnameAuthTransition() throws IOException {
    Instant activationTime = Instant.parse("2024-04-16T00:00:00Z");
    Instant deactivationTime = Instant.parse("2024-04-17T00:00:00Z");
    persistResource(
        new FeatureFlag.Builder()
            .setFeatureName(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH)
            .setStatusMap(
                ImmutableSortedMap.<Instant, FeatureStatus>naturalOrder()
                    .put(START_INSTANT, INACTIVE)
                    .put(activationTime, ACTIVE)
                    .put(deactivationTime, INACTIVE)
                    .build())
            .build());

    clock.setTo(activationTime.minusSeconds(1));
    ConsoleUserDataAction actionBefore = createAction(Optional.of(consoleApiParams));
    actionBefore.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    Map<?, ?> jsonBefore = GSON.fromJson(response.getPayload(), Map.class);
    assertThat(jsonBefore).containsEntry("allowEppClientCertHostnameAuth", false);

    clock.setTo(activationTime);
    ConsoleUserDataAction actionAfter =
        createAction(Optional.of(ConsoleApiParamsUtils.createFake(AuthResult.createUser(fteUser))));
    actionAfter.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    Map<?, ?> jsonAfter = GSON.fromJson(response.getPayload(), Map.class);
    assertThat(jsonAfter).containsEntry("allowEppClientCertHostnameAuth", true);

    User registrarUser =
        new User.Builder()
            .setEmailAddress("registrar@example.tld")
            .setUserRoles(
                new UserRoles.Builder()
                    .setGlobalRole(GlobalRole.NONE)
                    .setIsAdmin(false)
                    .setRegistrarRoles(
                        ImmutableMap.of("TheRegistrar", RegistrarRole.PRIMARY_CONTACT))
                    .build())
            .build();
    ConsoleUserDataAction registrarAction =
        createAction(
            Optional.of(ConsoleApiParamsUtils.createFake(AuthResult.createUser(registrarUser))));
    registrarAction.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    Map<?, ?> registrarJson = GSON.fromJson(response.getPayload(), Map.class);
    assertThat(registrarJson).containsEntry("isAdmin", false);
    assertThat(registrarJson).containsEntry("allowEppClientCertHostnameAuth", true);

    clock.setTo(deactivationTime);
    ConsoleUserDataAction actionRolledBack =
        createAction(Optional.of(ConsoleApiParamsUtils.createFake(AuthResult.createUser(fteUser))));
    actionRolledBack.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    Map<?, ?> jsonRolledBack = GSON.fromJson(response.getPayload(), Map.class);
    assertThat(jsonRolledBack).containsEntry("allowEppClientCertHostnameAuth", false);
  }

  @Test
  void testSuccess_featureFlagLookupFailure_failsClosedToFalse() throws IOException {
    Clock failingClock = mock(Clock.class);
    when(failingClock.now()).thenThrow(new RuntimeException("Simulated DB failure"));
    ConsoleApiParams params = ConsoleApiParamsUtils.createFake(AuthResult.createUser(fteUser));
    when(params.request().getMethod()).thenReturn("GET");
    FakeResponse fakeResponse = (FakeResponse) params.response();
    ConsoleUserDataAction action =
        new ConsoleUserDataAction(
            params, failingClock, "Nomulus", "support@example.com", "+1 (212) 867 5309", "test");

    action.run();

    assertThat(fakeResponse.getStatus()).isEqualTo(SC_OK);
    assertThat(fakeResponse.getCookies().stream().map(Cookie::getName).collect(toImmutableList()))
        .containsExactly("X-CSRF-Token");
    Map<?, ?> jsonObject = GSON.fromJson(fakeResponse.getPayload(), Map.class);
    assertThat(jsonObject).containsEntry("allowEppClientCertHostnameAuth", false);
  }

  @Test
  void testFailure_notAuthenticated() throws IOException {
    ConsoleUserDataAction action = createAction(Optional.empty());
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_UNAUTHORIZED);
  }

  private ConsoleUserDataAction createAction(Optional<ConsoleApiParams> maybeConsoleApiParams)
      throws IOException {
    consoleApiParams =
        maybeConsoleApiParams.orElseGet(
            () -> ConsoleApiParamsUtils.createFake(AuthResult.NOT_AUTHENTICATED));
    when(consoleApiParams.request().getMethod()).thenReturn("GET");
    response = (FakeResponse) consoleApiParams.response();
    return new ConsoleUserDataAction(
        consoleApiParams, clock, "Nomulus", "support@example.com", "+1 (212) 867 5309", "test");
  }
}
