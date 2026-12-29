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

import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.request.Action.Method.GET;
import static google.registry.util.DomainNameUtils.canonicalizeHostname;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_NOT_FOUND;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;

import com.google.common.collect.ImmutableList;
import com.google.common.net.MediaType;
import com.google.gson.annotations.Expose;
import google.registry.flows.EppException;
import google.registry.flows.domain.DomainFlowUtils;
import google.registry.model.ForeignKeyUtils;
import google.registry.model.console.ConsolePermission;
import google.registry.model.console.User;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.eppcommon.StatusValue;
import google.registry.request.Action;
import google.registry.request.Action.Service;
import google.registry.request.Parameter;
import google.registry.request.auth.Auth;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Optional;

/**
 * Console endpoint returning status-name-only administrator-applied server statuses for a domain.
 *
 * <p>Intentionally excludes internal attribution metadata ({@code appliedBy}, {@code appliedTime},
 * and {@code reason}) from the serialized response.
 */
@Action(
    service = Service.CONSOLE,
    path = ConsoleRegistryLockStatusAction.PATH,
    method = GET,
    auth = Auth.AUTH_PUBLIC_LOGGED_IN)
public class ConsoleRegistryLockStatusAction extends ConsoleApiAction {

  public static final String PATH = "/console-api/registry-lock-status";

  private final String registrarId;
  private final String domainName;

  @Inject
  public ConsoleRegistryLockStatusAction(
      ConsoleApiParams consoleApiParams,
      @Parameter("registrarId") String registrarId,
      @Parameter("consoleDomain") String domainName) {
    super(consoleApiParams);
    this.registrarId = registrarId;
    this.domainName = domainName;
  }

  @Override
  protected void getHandler(User user) {
    checkPermission(user, registrarId, ConsolePermission.REGISTRY_LOCK);
    String canonicalDomain;
    try {
      canonicalDomain = canonicalizeHostname(domainName);
      DomainFlowUtils.validateDomainName(canonicalDomain);
    } catch (IllegalArgumentException | EppException e) {
      consoleApiParams.response().setContentType(MediaType.PLAIN_TEXT_UTF_8);
      setFailedResponse("Invalid domain name", SC_BAD_REQUEST);
      return;
    }

    boolean canViewCrossRegistrar =
        user.getUserRoles().isAdmin() && registrarId.equals(registryAdminClientId);
    Optional<RegistryLockStatusResponse> statusResponse =
        tm().transact(
                () -> {
                  Optional<Domain> maybeDomain =
                      ForeignKeyUtils.loadResource(Domain.class, canonicalDomain, tm().getTxTime());
                  if (maybeDomain.isEmpty()) {
                    return Optional.empty();
                  }
                  Domain domain = maybeDomain.get();
                  if (!canViewCrossRegistrar
                      && !domain.getCurrentSponsorRegistrarId().equals(registrarId)) {
                    return Optional.empty();
                  }
                  ImmutableList<StatusValue> adminServerStatuses =
                      DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId())
                          .asList();
                  return Optional.of(
                      new RegistryLockStatusResponse(domain.getDomainName(), adminServerStatuses));
                });

    if (statusResponse.isEmpty()) {
      consoleApiParams.response().setStatus(SC_NOT_FOUND);
      return;
    }
    consoleApiParams.response().setContentType(MediaType.JSON_UTF_8);
    consoleApiParams.response().setPayload(consoleApiParams.gson().toJson(statusResponse.get()));
    consoleApiParams.response().setStatus(SC_OK);
  }

  /** Status-name-only DTO exposing admin-applied EPP statuses for a domain. */
  public record RegistryLockStatusResponse(
      @Expose String domainName, @Expose List<StatusValue> adminServerStatuses) {}
}
