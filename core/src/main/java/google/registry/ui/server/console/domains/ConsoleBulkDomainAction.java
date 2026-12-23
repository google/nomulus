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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.annotations.Expose;
import google.registry.config.RegistryConfig.Config;
import google.registry.flows.EppController;
import google.registry.flows.EppRequestSource;
import google.registry.flows.PasswordOnlyTransportCredentials;
import google.registry.flows.StatelessRequestSessionMetadata;
import google.registry.model.ForeignKeyUtils;
import google.registry.model.console.ConsoleUpdateHistory;
import google.registry.model.console.User;
import google.registry.model.domain.Domain;
import google.registry.model.eppcommon.ProtocolDefinition;
import google.registry.model.eppoutput.EppOutput;
import google.registry.model.eppoutput.Result;
import google.registry.request.Action;
import google.registry.request.OptionalJsonPayload;
import google.registry.request.Parameter;
import google.registry.request.auth.Auth;
import google.registry.ui.server.console.ConsoleApiAction;
import google.registry.ui.server.console.ConsoleApiParams;
import google.registry.ui.server.console.domains.ConsoleDomainActionType.ActionPlan;
import jakarta.inject.Inject;
import java.util.Optional;

/**
 * Console endpoint to perform the same action to a list of domains.
 *
 * <p>All requests must include the {@link ConsoleDomainActionType.BulkAction} to perform as well as
 * a {@code domainList} JSON array of domain names on which to apply the action. The remaining
 * contents of the request body depend on the type of action -- some requests may require more data
 * than others.
 */
@Action(
    service = Action.Service.CONSOLE,
    path = ConsoleBulkDomainAction.PATH,
    method = Action.Method.POST,
    auth = Auth.AUTH_PUBLIC_LOGGED_IN)
public class ConsoleBulkDomainAction extends ConsoleApiAction {

  public static final String PATH = "/console-api/bulk-domain";

  // Matches eppcom:labelType maxLength in eppcom.xsd (RFC 5730).
  private static final int MAX_DOMAIN_NAME_LENGTH = 255;

  private final EppController eppController;
  private final String registrarId;
  private final String registryAdminClientId;
  private final String bulkDomainAction;
  private final Optional<JsonElement> optionalJsonPayload;
  private final int bulkDomainActionLimit;

  @Inject
  public ConsoleBulkDomainAction(
      ConsoleApiParams consoleApiParams,
      EppController eppController,
      @Config("consoleBulkDomainActionLimit") int bulkDomainActionLimit,
      @Config("registryAdminClientId") String registryAdminClientId,
      @Parameter("registrarId") String registrarId,
      @Parameter("bulkDomainAction") String bulkDomainAction,
      @OptionalJsonPayload Optional<JsonElement> optionalJsonPayload) {
    super(consoleApiParams);
    this.eppController = eppController;
    this.registrarId = registrarId;
    this.registryAdminClientId = registryAdminClientId;
    this.bulkDomainAction = bulkDomainAction;
    this.optionalJsonPayload = optionalJsonPayload;
    this.bulkDomainActionLimit = bulkDomainActionLimit;
  }

  @Override
  protected void postHandler(User user) {
    JsonElement jsonPayload =
        optionalJsonPayload.orElseThrow(
            () -> new IllegalArgumentException("Bulk action payload must be present"));
    checkArgument(jsonPayload.isJsonObject(), "Bulk action payload must be a JSON object");
    JsonElement domainListElement = jsonPayload.getAsJsonObject().get("domainList");
    checkArgument(
        domainListElement != null && domainListElement.isJsonArray(),
        "Domain list must be an array");
    JsonArray domainListArray = domainListElement.getAsJsonArray();
    checkArgument(!domainListArray.isEmpty(), "Domain list cannot be empty");
    checkArgument(
        domainListArray.size() <= bulkDomainActionLimit,
        "Cannot process more than %s domains in a single bulk action",
        bulkDomainActionLimit);
    ImmutableSet.Builder<String> domainNamesBuilder = new ImmutableSet.Builder<>();
    for (JsonElement element : domainListArray) {
      checkArgument(
          element != null && !element.isJsonNull(), "Domain list cannot contain null entries");
      checkArgument(
          element.isJsonPrimitive() && element.getAsJsonPrimitive().isString(),
          "Domain list entries must be strings");
      String domainName = element.getAsString();
      checkArgument(
          !domainName.isBlank()
              && domainName.length() <= MAX_DOMAIN_NAME_LENGTH
              && ConsoleDomainActionType.isValidXml10String(domainName),
          "Domain names must be non-blank, valid XML 1.0 strings of at most %s characters",
          MAX_DOMAIN_NAME_LENGTH);
      domainNamesBuilder.add(domainName);
    }
    ImmutableSet<String> domainNames = domainNamesBuilder.build();
    ConsoleDomainActionType actionType =
        ConsoleDomainActionType.parseActionType(bulkDomainAction, jsonPayload);

    checkPermission(user, registrarId, actionType.getNecessaryPermission());

    ImmutableMap<String, ConsoleEppOutput> result =
        domainNames.stream().collect(toImmutableMap(d -> d, d -> executeIfOwned(d, actionType)));
    // Front end should parse situations where only some commands worked
    consoleApiParams.response().setPayload(consoleApiParams.gson().toJson(result));
    consoleApiParams.response().setStatus(SC_OK);
  }

  private ConsoleEppOutput executeIfOwned(String domainName, ConsoleDomainActionType actionType) {
    // Actions with runAsSuperuser() == true (SUSPEND and UNSUSPEND) execute EPP with
    // isSuperuser=true, which bypasses EPP's own verifyResourceOwnership check. Load the domain
    // inside the same transaction that the EPP flow enlists in so ownership is verified atomically
    // at the flow's transaction timestamp, and abort the transaction if the EPP flow returns a
    // failure response so any partial writes are rolled back.
    try {
      return tm().transact(
              () -> {
                Optional<Domain> domain =
                    ForeignKeyUtils.loadResource(Domain.class, domainName, tm().getTxTime());
                if (domain.isEmpty()) {
                  return new ConsoleEppOutput(
                      String.format("The domain with given ID (%s) doesn't exist.", domainName),
                      Result.Code.OBJECT_DOES_NOT_EXIST.code);
                }
                if (!domain.get().getCurrentSponsorRegistrarId().equals(registrarId)) {
                  return new ConsoleEppOutput(
                      String.format(
                          "Domain %s is not owned by registrar %s", domainName, registrarId),
                      Result.Code.AUTHORIZATION_ERROR.code);
                }
                return switch (actionType.planForDomain(domain.get(), registryAdminClientId)) {
                  case ActionPlan.Noop() ->
                      new ConsoleEppOutput(Result.Code.SUCCESS.msg, Result.Code.SUCCESS.code);
                  case ActionPlan.Reject(Result.Code code, String message) ->
                      new ConsoleEppOutput(message, code.code);
                  case ActionPlan.ExecuteEpp(String xml) -> {
                    ConsoleEppOutput output = executeEpp(xml, actionType.runAsSuperuser());
                    if (!output.isSuccess()) {
                      throw new FailedEppOutputException(output);
                    }
                    finishAndPersistConsoleUpdateHistory(
                        new ConsoleUpdateHistory.Builder()
                            .setDescription(
                                String.format(
                                    "%s%s%s",
                                    registrarId,
                                    ConsoleUpdateHistory.DESCRIPTION_SEPARATOR,
                                    domainName))
                            .setType(actionType.getConsoleUpdateHistoryType()));
                    yield output;
                  }
                };
              });
    } catch (FailedEppOutputException e) {
      return e.output;
    }
  }

  private ConsoleEppOutput executeEpp(String xml, boolean isSuperuser) {
    return ConsoleEppOutput.fromEppOutput(
        eppController.handleEppCommand(
            new StatelessRequestSessionMetadata(
                isSuperuser ? registryAdminClientId : registrarId,
                ProtocolDefinition.getVisibleServiceExtensionUris()),
            new PasswordOnlyTransportCredentials(),
            EppRequestSource.CONSOLE,
            false,
            isSuperuser,
            xml.getBytes(UTF_8)));
  }

  public record ConsoleEppOutput(@Expose String message, @Expose int responseCode) {
    static ConsoleEppOutput fromEppOutput(EppOutput eppOutput) {
      Result result = eppOutput.getResponse().getResult();
      return new ConsoleEppOutput(result.getMsg(), result.getCode().code);
    }

    boolean isSuccess() {
      return responseCode < 2000;
    }
  }

  /**
   * Unchecked exception used to roll back the outer transaction while returning a failed {@link
   * ConsoleEppOutput} to the caller.
   */
  private static final class FailedEppOutputException extends RuntimeException {
    private final ConsoleEppOutput output;

    private FailedEppOutputException(ConsoleEppOutput output) {
      this.output = output;
    }
  }
}
