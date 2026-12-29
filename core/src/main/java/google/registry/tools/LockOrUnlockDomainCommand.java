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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Strings.emptyToNull;
import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static google.registry.model.eppcommon.StatusValue.SERVER_DELETE_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_TRANSFER_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.util.CollectionUtils.findDuplicates;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.beust.jcommander.Parameter;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.FluentLogger;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dagger.Lazy;
import google.registry.config.CredentialModule.ApplicationDefaultCredential;
import google.registry.config.RegistryConfig;
import google.registry.config.RegistryConfig.Config;
import google.registry.model.eppcommon.StatusValue;
import google.registry.util.GoogleCredentialsBundle;
import google.registry.util.OidcTokenUtils;
import jakarta.inject.Inject;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import javax.annotation.Nullable;

/** Shared base class for commands to registry lock or unlock a domain via EPP. */
public abstract class LockOrUnlockDomainCommand extends ConfirmingCommand {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  public static final ImmutableSet<StatusValue> REGISTRY_LOCK_STATUSES =
      ImmutableSet.of(
          SERVER_DELETE_PROHIBITED, SERVER_TRANSFER_PROHIBITED, SERVER_UPDATE_PROHIBITED);

  private static final String REQUEST_REASON_ENV_VAR = "CLOUDSDK_CORE_REQUEST_REASON";

  @Parameter(
      names = {"-c", "--client"},
      description =
          "Client ID of the requesting registrar if applicable, otherwise the registry registrar")
  String clientId;

  @Nullable
  @Parameter(names = "--reason", description = "Reason for locking or unlocking the domain(s)")
  String reason;

  @Parameter(description = "Names of the domains", required = true)
  private List<String> mainParameters;

  @Inject
  @Config("registryAdminClientId")
  String registryAdminClientId;

  @Inject @ApplicationDefaultCredential Lazy<GoogleCredentialsBundle> credentialsBundle;

  @Inject
  @Config("oauthClientId")
  String oauthClientId;

  @Inject DomainLockUtils domainLockUtils;

  @Nullable private String cachedActorEmail;
  private boolean actorEmailResolved = false;

  protected ImmutableSet<String> getDomains() {
    return ImmutableSet.copyOf(mainParameters);
  }

  /**
   * Resolves the effective reason from {@code --reason}, {@code CLOUDSDK_CORE_REQUEST_REASON}, or
   * {@code defaultReason}.
   */
  protected String resolveReason(String defaultReason) {
    if (reason != null && !reason.isBlank()) {
      return reason.trim();
    }
    String envReason = getEnv(REQUEST_REASON_ENV_VAR);
    if (envReason != null && !envReason.isBlank()) {
      return envReason.trim();
    }
    return defaultReason;
  }

  /**
   * Resolves the operator identity from the active service account, OIDC token email claim, or
   * local {@code user.name} property.
   */
  @Nullable
  protected String resolveActorEmail() {
    if (actorEmailResolved) {
      return cachedActorEmail;
    }
    actorEmailResolved = true;
    if (credentialsBundle != null) {
      try {
        GoogleCredentialsBundle bundle = credentialsBundle.get();
        GoogleCredentials credentials = bundle.getGoogleCredentials();
        if (credentials instanceof ServiceAccountCredentials serviceAccountCredentials) {
          String clientEmail = serviceAccountCredentials.getClientEmail();
          if (!isNullOrEmpty(clientEmail)) {
            cachedActorEmail = clientEmail;
            return cachedActorEmail;
          }
        } else if (!RegistryConfig.areServersLocal() && !isNullOrEmpty(oauthClientId)) {
          Optional<String> email =
              extractEmailFromJwt(OidcTokenUtils.createOidcToken(bundle, oauthClientId));
          if (email.isPresent()) {
            cachedActorEmail = email.get();
            return cachedActorEmail;
          }
        }
      } catch (RuntimeException e) {
        logger.atWarning().withCause(e).log(
            "Unable to resolve operator email from credentials; falling back to local user.");
      }
    }
    cachedActorEmail = emptyToNull(System.getProperty("user.name"));
    return cachedActorEmail;
  }

  @VisibleForTesting
  @Nullable
  String getEnv(String name) {
    return System.getenv(name);
  }

  @VisibleForTesting
  static Optional<String> extractEmailFromJwt(@Nullable String jwt) {
    if (isNullOrEmpty(jwt)) {
      return Optional.empty();
    }
    ImmutableList<String> parts = ImmutableList.copyOf(Splitter.on('.').split(jwt));
    if (parts.size() < 2) {
      return Optional.empty();
    }
    try {
      String payloadJson = new String(Base64.getUrlDecoder().decode(parts.get(1)), UTF_8);
      JsonElement element = JsonParser.parseString(payloadJson);
      if (!element.isJsonObject()) {
        return Optional.empty();
      }
      JsonObject obj = element.getAsJsonObject();
      if (obj.has("email") && obj.get("email").isJsonPrimitive()) {
        String email = obj.get("email").getAsString();
        return email.isBlank() ? Optional.empty() : Optional.of(email.trim());
      }
    } catch (RuntimeException e) {
      logger.atWarning().withCause(e).log("Failed to parse email claim from OIDC JWT.");
    }
    return Optional.empty();
  }

  @Override
  protected void init() {
    // Default clientId to the registry registrar account if otherwise unspecified.
    if (clientId == null) {
      clientId = registryAdminClientId;
    }
    String duplicates = Joiner.on(", ").join(findDuplicates(mainParameters));
    checkArgument(duplicates.isEmpty(), "Duplicate domain arguments found: '%s'", duplicates);
    printStream.println(
        "== ENSURE THAT YOU HAVE AUTHENTICATED THE REGISTRAR BEFORE RUNNING THIS COMMAND ==");
  }

  @Override
  protected String execute() {
    ImmutableSet.Builder<String> successfulDomainsBuilder = new ImmutableSet.Builder<>();
    ImmutableMap.Builder<String, String> failedDomainsToReasons = new ImmutableMap.Builder<>();
    for (String domain : getDomains()) {
      try {
        createAndApplyRequest(domain);
      } catch (Throwable t) {
        logger.atSevere().withCause(t).log("Error when (un)locking domain %s.", domain);
        failedDomainsToReasons.put(domain, t.getMessage());
        continue;
      }
      successfulDomainsBuilder.add(domain);
    }
    ImmutableSet<String> successfulDomains = successfulDomainsBuilder.build();
    ImmutableSet<String> failedDomains =
        failedDomainsToReasons.build().entrySet().stream()
            .map(entry -> String.format("%s (%s)", entry.getKey(), entry.getValue()))
            .collect(toImmutableSet());
    return String.format(
        "Successfully locked/unlocked domains:\n%s\nFailed domains:\n%s",
        successfulDomains, failedDomains);
  }

  protected abstract void createAndApplyRequest(String domain);
}
