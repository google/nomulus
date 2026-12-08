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

package google.registry.flows.certs;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;

import com.google.common.base.Ascii;
import com.google.common.collect.ImmutableSet;
import google.registry.model.common.FeatureFlag;
import google.registry.model.registrar.Registrar;
import google.registry.util.X509Utils;
import java.time.Instant;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;

/**
 * Shared helpers for EPP client certificate hostname authentication.
 *
 * <p>Centralizes the "is hostname auth active for this registrar" predicate and exact
 * case-insensitive hostname matching so EPP login ({@code TlsCredentials}), certificate-expiry
 * notifications, and other callers cannot drift apart.
 */
public final class ClientCertificateHostnameAuthUtils {

  private ClientCertificateHostnameAuthUtils() {}

  /**
   * Returns whether hostname-based EPP client certificate authentication is active for {@code
   * registrar} at {@code now}.
   *
   * <p>True iff the registrar has at least one allowed hostname configured and {@link
   * FeatureFlag.FeatureName#ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH} is active at {@code now}.
   */
  public static boolean isHostnameAuthEnabled(Registrar registrar, Instant now) {
    checkNotNull(registrar, "registrar");
    checkNotNull(now, "now");
    if (registrar.getAllowedEppClientCertificateHostnames().isEmpty()) {
      return false;
    }
    return FeatureFlag.isActiveAt(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, now);
  }

  /**
   * Returns the first normalized (lowercased) hostname from {@code certHostnames} that exactly
   * matches an entry in {@code allowedHostnames} (strict ASCII DNS hostnames, case-insensitive; no
   * wildcard expansion and no trailing-dot stripping), or empty if either collection is empty or no
   * hostname matches.
   */
  public static Optional<String> findFirstMatchingHostname(
      Collection<String> certHostnames, Collection<String> allowedHostnames) {
    checkNotNull(certHostnames, "certHostnames");
    checkNotNull(allowedHostnames, "allowedHostnames");
    if (certHostnames.isEmpty() || allowedHostnames.isEmpty()) {
      return Optional.empty();
    }
    ImmutableSet<String> normalizedAllowedHostnames = normalizeHostnames(allowedHostnames);
    if (normalizedAllowedHostnames.isEmpty()) {
      return Optional.empty();
    }
    // normalizedAllowedHostnames only contains valid lowercase ASCII LDH outputs of
    // X509Utils.normalizeCertificateHostname, so pre-filtering via Ascii.toLowerCase avoids full
    // IDNA/DNS parsing on non-matching SAN entries before password verification.
    return certHostnames.stream()
        .filter(Objects::nonNull)
        .map(Ascii::toLowerCase)
        .filter(normalizedAllowedHostnames::contains)
        .findFirst();
  }

  private static ImmutableSet<String> normalizeHostnames(Collection<String> hostnames) {
    return hostnames.stream()
        .map(X509Utils::normalizeCertificateHostname)
        .flatMap(Optional::stream)
        .collect(toImmutableSet());
  }
}
