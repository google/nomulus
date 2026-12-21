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

import static com.google.common.truth.Truth.assertThat;
import static google.registry.flows.certs.ClientCertificateHostnameAuthUtils.findFirstMatchingHostname;
import static google.registry.flows.certs.ClientCertificateHostnameAuthUtils.isHostnameAuthEnabled;
import static google.registry.model.common.FeatureFlag.FeatureName.ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH;
import static google.registry.model.common.FeatureFlag.FeatureStatus.ACTIVE;
import static google.registry.model.common.FeatureFlag.FeatureStatus.INACTIVE;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistFeatureFlag;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import google.registry.model.registrar.Registrar;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import java.time.Instant;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link ClientCertificateHostnameAuthUtils}. */
final class ClientCertificateHostnameAuthUtilsTest {

  private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().buildIntegrationTestExtension();

  @Test
  void testIsHostnameAuthEnabled_rejectsNullArguments() {
    Registrar registrarWithoutHostnames = loadRegistrar("TheRegistrar");
    Registrar registrarWithHostnames =
        persistResource(
            registrarWithoutHostnames
                .asBuilder()
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    assertThrows(NullPointerException.class, () -> isHostnameAuthEnabled(null, NOW));
    assertThrows(
        NullPointerException.class, () -> isHostnameAuthEnabled(registrarWithoutHostnames, null));
    assertThrows(
        NullPointerException.class, () -> isHostnameAuthEnabled(registrarWithHostnames, null));
  }

  @Test
  void testIsHostnameAuthEnabled_falseWhenNoHostnamesConfigured() {
    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, ACTIVE);
    Registrar registrar = loadRegistrar("TheRegistrar");
    assertThat(isHostnameAuthEnabled(registrar, NOW)).isFalse();
  }

  @Test
  void testIsHostnameAuthEnabled_falseWhenFlagInactiveOrAbsent() {
    Registrar registrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setAllowedEppClientCertificateHostnames(ImmutableSet.of("epp.registrar.example"))
                .build());
    assertThat(isHostnameAuthEnabled(registrar, NOW)).isFalse();

    persistFeatureFlag(ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH, INACTIVE);
    assertThat(isHostnameAuthEnabled(registrar, NOW)).isFalse();
  }

  @Test
  void testIsHostnameAuthEnabled_trueWhenFlagActiveAndHostnamesConfigured() {
    persistFeatureFlag(
        ALLOW_EPP_CLIENT_CERT_HOSTNAME_AUTH,
        ImmutableSortedMap.of(
            START_INSTANT, INACTIVE, NOW, ACTIVE, NOW.plusSeconds(3600), INACTIVE));
    Registrar registrar =
        persistResource(
            loadRegistrar("TheRegistrar")
                .asBuilder()
                .setAllowedEppClientCertificateHostnames(
                    ImmutableSet.of("epp1.registrar.example", "epp2.registrar.example"))
                .build());

    assertThat(isHostnameAuthEnabled(registrar, NOW.minusMillis(1))).isFalse();
    assertThat(isHostnameAuthEnabled(registrar, NOW)).isTrue();
    assertThat(isHostnameAuthEnabled(registrar, NOW.plusSeconds(3600))).isFalse();
  }

  @Test
  void testFindFirstMatchingHostname_exactCaseInsensitiveMatch() {
    assertThat(
            findFirstMatchingHostname(
                ImmutableList.of("other.example", "EPP.Registrar.Example", "epp2.example"),
                ImmutableSet.of("epp2.example", "epp.registrar.example")))
        .hasValue("epp.registrar.example");
    assertThat(
            findFirstMatchingHostname(
                ImmutableList.of("xn--q9jyb4c.example"), ImmutableSet.of("XN--Q9JYB4C.EXAMPLE")))
        .hasValue("xn--q9jyb4c.example");
    assertThat(
            findFirstMatchingHostname(
                Arrays.asList(
                    null, "", "*.registrar.example", "epp.registrar.example.", "EPP.Example.TLD"),
                Arrays.asList(null, "epp.example.tld")))
        .hasValue("epp.example.tld");
  }

  @Test
  void testFindFirstMatchingHostname_rejectsNullEmptyWildcardsTrailingDotsSubdomainsAndNonAscii() {
    ImmutableSet<String> allowed = ImmutableSet.of("epp.registrar.example");
    assertThrows(NullPointerException.class, () -> findFirstMatchingHostname(null, allowed));
    assertThrows(
        NullPointerException.class,
        () -> findFirstMatchingHostname(ImmutableList.of("epp.registrar.example"), null));
    assertThat(findFirstMatchingHostname(ImmutableList.of("other.registrar.example"), allowed))
        .isEmpty();
    assertThat(findFirstMatchingHostname(ImmutableList.of("*.registrar.example"), allowed))
        .isEmpty();
    assertThat(findFirstMatchingHostname(ImmutableList.of("epp.registrar.example."), allowed))
        .isEmpty();
    assertThat(findFirstMatchingHostname(ImmutableList.of("sub.epp.registrar.example"), allowed))
        .isEmpty();
    assertThat(findFirstMatchingHostname(ImmutableList.of("registrar.example"), allowed)).isEmpty();
    assertThat(findFirstMatchingHostname(ImmutableList.of(), allowed)).isEmpty();
    assertThat(
            findFirstMatchingHostname(ImmutableList.of("epp.registrar.example"), ImmutableSet.of()))
        .isEmpty();
    assertThat(
            findFirstMatchingHostname(
                ImmutableList.of("epp.registrar.example"), ImmutableSet.of("*.registrar.example")))
        .isEmpty();
    assertThat(
            findFirstMatchingHostname(
                ImmutableList.of("epp.みんな"), ImmutableSet.of("epp.xn--q9jyb4c")))
        .isEmpty();
    // Kelvin sign (U+212A) must not fold to ASCII 'k'.
    assertThat(
            findFirstMatchingHostname(
                ImmutableList.of("epp.\u212Aelvin.example"), ImmutableSet.of("epp.kelvin.example")))
        .isEmpty();
  }

  @Test
  void testFindFirstMatchingHostname_rejectsInvalidOrNonDnsEntriesEvenWhenPresentOnBothSides() {
    for (String unmatchable :
        Arrays.asList(
            null,
            "",
            ".",
            "*",
            "*.registrar.example",
            "epp.*.example",
            "epp.registrar.example.",
            "localhost",
            "foo/bar",
            "http://epp.example:443/path",
            "a..b",
            "-bad.example",
            "_underscore.example",
            "!@#$",
            "192.0.2.1",
            "has space.example",
            "a.example,b.example",
            "epp.みんな")) {
      assertThat(findFirstMatchingHostname(Arrays.asList(unmatchable), Arrays.asList(unmatchable)))
          .isEmpty();
    }
  }
}
