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

import static com.google.common.base.Strings.emptyToNull;
import static com.google.common.base.Strings.isNullOrEmpty;
import static google.registry.util.DomainNameUtils.canonicalizeHostname;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.api.client.json.webtoken.JsonWebSignature;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.auth.oauth2.TokenVerifier;
import com.google.auth.oauth2.TokenVerifier.VerificationException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.flogger.FluentLogger;
import dagger.Lazy;
import google.registry.config.CredentialModule.ApplicationDefaultCredential;
import google.registry.config.RegistryConfig;
import google.registry.config.RegistryConfig.Config;
import google.registry.util.GoogleCredentialsBundle;
import google.registry.util.OidcTokenUtils;
import jakarta.inject.Inject;
import java.util.Optional;
import javax.annotation.Nullable;

/**
 * A command to registry lock domain names.
 *
 * <p>A registry lock consists of server-side statuses preventing deletes, updates, and transfers.
 */
@Parameters(separators = " =", commandDescription = "Registry lock a domain via EPP.")
public class LockDomainCommand extends LockOrUnlockDomainCommand {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  private static final String OIDC_ISSUER = "https://accounts.google.com";
  private static final String REQUEST_REASON_ENV_VAR = "CLOUDSDK_CORE_REQUEST_REASON";

  @Nullable
  @Parameter(names = "--reason", description = "Reason for locking the domain(s)")
  String reason;

  @Inject @ApplicationDefaultCredential Lazy<GoogleCredentialsBundle> credentialsBundle;

  @Inject
  @Config("oauthClientId")
  String oauthClientId;

  @VisibleForTesting @Nullable TokenVerifier oidcTokenVerifier;

  @Nullable private String cachedActorEmail;
  private boolean actorEmailResolved = false;

  @Override
  protected void createAndApplyRequest(String domain) {
    domainLockUtils.administrativelyApplyLock(
        canonicalizeHostname(domain),
        clientId,
        null,
        true,
        resolveActorEmail(),
        resolveReason("Locked via lock_domain CLI"));
  }

  /**
   * Resolves the effective reason from {@code --reason}, {@code CLOUDSDK_CORE_REQUEST_REASON}, or
   * {@code defaultReason}.
   */
  String resolveReason(String defaultReason) {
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
   * Resolves the operator identity from the active service account or verified OIDC ID token email
   * claim, falling back to local {@code user.name} only in local environments.
   */
  @Nullable
  String resolveActorEmail() {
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
              extractVerifiedEmailFromOidcToken(
                  OidcTokenUtils.createOidcToken(bundle, oauthClientId));
          if (email.isPresent()) {
            cachedActorEmail = email.get();
            return cachedActorEmail;
          }
        }
      } catch (RuntimeException e) {
        logger.atWarning().withCause(e).log("Unable to resolve operator email from credentials.");
      }
    }
    if (RegistryConfig.areServersLocal()) {
      cachedActorEmail = emptyToNull(System.getProperty("user.name"));
    }
    return cachedActorEmail;
  }

  @VisibleForTesting
  @Nullable
  String getEnv(String name) {
    return System.getenv(name);
  }

  @VisibleForTesting
  Optional<String> extractVerifiedEmailFromOidcToken(@Nullable String jwt) {
    if (isNullOrEmpty(jwt) || isNullOrEmpty(oauthClientId)) {
      return Optional.empty();
    }
    try {
      TokenVerifier verifier =
          oidcTokenVerifier != null
              ? oidcTokenVerifier
              : TokenVerifier.newBuilder()
                  .setAudience(oauthClientId)
                  .setIssuer(OIDC_ISSUER)
                  .build();
      JsonWebSignature verified = verifier.verify(jwt);
      if (verified == null || verified.getPayload() == null) {
        return Optional.empty();
      }
      Object emailVerified = verified.getPayload().get("email_verified");
      if (!Boolean.TRUE.equals(emailVerified)) {
        return Optional.empty();
      }
      Object emailObj = verified.getPayload().get("email");
      if (emailObj instanceof String email && !email.isBlank()) {
        return Optional.of(email.trim());
      }
    } catch (VerificationException | RuntimeException e) {
      logger.atWarning().withCause(e).log("Failed to verify OIDC JWT for operator email.");
    }
    return Optional.empty();
  }
}
