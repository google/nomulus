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

import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.eppcommon.StatusValue.SERVER_TRANSFER_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistNewRegistrar;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.getMostRecentRegistryLockByRepoId;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.api.client.json.webtoken.JsonWebSignature;
import com.google.api.client.json.webtoken.JsonWebSignature.Header;
import com.google.api.client.json.webtoken.JsonWebToken.Payload;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.auth.oauth2.TokenVerifier;
import com.google.auth.oauth2.TokenVerifier.VerificationException;
import com.google.common.collect.ImmutableList;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.registrar.Registrar.Type;
import google.registry.testing.CloudTasksHelper;
import google.registry.testing.DatabaseHelper;
import google.registry.testing.DeterministicStringGenerator;
import google.registry.util.GoogleCredentialsBundle;
import google.registry.util.StringGenerator.Alphabets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link LockDomainCommand}. */
class LockDomainCommandTest extends CommandTestCase<LockDomainCommand> {

  @BeforeEach
  void beforeEach() {
    persistNewRegistrar("adminreg", "Admin Registrar", Type.REAL, 693L);
    createTld("tld");
    command.registryAdminClientId = "adminreg";
    command.domainLockUtils =
        new DomainLockUtils(
            new DeterministicStringGenerator(Alphabets.BASE_58),
            "adminreg",
            new CloudTasksHelper(fakeClock).getTestCloudTasksUtils());
    command.printStream = System.out;
  }

  @Test
  void testSuccess_locksDomain() throws Exception {
    Domain domain = persistActiveDomain("example.tld");
    runCommandForced("--client=TheRegistrar", "example.tld");
    assertThat(reloadResource(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_partiallyUpdatesStatuses() throws Exception {
    Domain domain =
        persistResource(
            DatabaseHelper.newDomain("example.tld")
                .asBuilder()
                .addStatusValue(SERVER_TRANSFER_PROHIBITED)
                .build());
    runCommandForced("--client=TheRegistrar", "example.tld");
    assertThat(reloadResource(domain).getStatusValues())
        .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
  }

  @Test
  void testSuccess_manyDomains() throws Exception {
    // Create 26 domains -- one more than the number of entity groups allowed in a transaction (in
    // case that was going to be the failure point).
    List<Domain> domains = new ArrayList<>();
    for (int n = 0; n < 26; n++) {
      String domain = String.format("domain%d.tld", n);
      domains.add(persistActiveDomain(domain));
    }
    runCommandForced(
        ImmutableList.<String>builder()
            .add("--client=TheRegistrar")
            .addAll(domains.stream().map(Domain::getDomainName).collect(Collectors.toList()))
            .build());
    for (Domain domain : domains) {
      assertThat(reloadResource(domain).getStatusValues())
          .containsAtLeastElementsIn(REGISTRY_LOCK_STATUSES);
    }
  }

  @Test
  void testFailure_domainDoesntExist() throws Exception {
    runCommandForced("--client=NewRegistrar", "missing.tld");
    assertInStdout("Failed domains:\n[missing.tld (Domain doesn't exist)]");
  }

  @Test
  void testSuccess_alreadyLockedDomain_performsNoAction() throws Exception {
    Domain domain =
        persistResource(
            DatabaseHelper.newDomain("example.tld")
                .asBuilder()
                .addStatusValues(REGISTRY_LOCK_STATUSES)
                .build());
    runCommandForced("--client=NewRegistrar", "example.tld");
    assertThat(reloadResource(domain)).isEqualTo(domain);
  }

  @Test
  void testSuccess_defaultsToAdminRegistrar_ifUnspecified() throws Exception {
    Domain domain = persistActiveDomain("example.tld");
    runCommandForced("example.tld");
    assertThat(getMostRecentRegistryLockByRepoId(domain.getRepoId()).get().getRegistrarId())
        .isEqualTo("adminreg");
  }

  @Test
  void testFailure_duplicateDomainsAreSpecified() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--client=NewRegistrar", "dupe.tld", "dupe.tld"));
    assertThat(e).hasMessageThat().isEqualTo("Duplicate domain arguments found: 'dupe.tld'");
  }

  @Test
  void testSuccess_writesAdminServerStatusWithServiceAccountAndReason() throws Exception {
    Domain domain = persistActiveDomain("example.tld");
    ServiceAccountCredentials saCredentials = mock(ServiceAccountCredentials.class);
    when(saCredentials.getClientEmail()).thenReturn("lock-sa@example.iam.gserviceaccount.com");
    GoogleCredentialsBundle bundle = mock(GoogleCredentialsBundle.class);
    when(bundle.getGoogleCredentials()).thenReturn(saCredentials);
    command.credentialsBundle = () -> bundle;

    runCommandForced("--reason=Administrative lock", "example.tld");

    assertThat(getMostRecentRegistryLockByRepoId(domain.getRepoId()).get().isSuperuser()).isTrue();
    ImmutableList<DomainAdminServerStatus> adminRows =
        tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId()));
    assertThat(adminRows.stream().map(DomainAdminServerStatus::getStatus))
        .containsExactlyElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(
            adminRows.stream()
                .allMatch(
                    r ->
                        r.getAppliedBy()
                            .equals(Optional.of("lock-sa@example.iam.gserviceaccount.com"))))
        .isTrue();
    assertThat(
            adminRows.stream()
                .allMatch(r -> r.getReason().equals(Optional.of("Administrative lock"))))
        .isTrue();
  }

  @Test
  void testExtractVerifiedEmailFromOidcToken() throws Exception {
    TokenVerifier verifier = mock(TokenVerifier.class);
    command.oauthClientId = "test-client-id";
    command.oidcTokenVerifier = verifier;

    Payload validPayload = new Payload();
    validPayload.set("email", "operator@example.com");
    validPayload.set("email_verified", true);
    when(verifier.verify("valid-jwt"))
        .thenReturn(new JsonWebSignature(new Header(), validPayload, new byte[0], new byte[0]));

    Payload unverifiedPayload = new Payload();
    unverifiedPayload.set("email", "operator@example.com");
    unverifiedPayload.set("email_verified", false);
    when(verifier.verify("unverified-jwt"))
        .thenReturn(
            new JsonWebSignature(new Header(), unverifiedPayload, new byte[0], new byte[0]));

    Payload missingEmailVerifiedPayload = new Payload();
    missingEmailVerifiedPayload.set("email", "operator@example.com");
    when(verifier.verify("missing-verified-jwt"))
        .thenReturn(
            new JsonWebSignature(
                new Header(), missingEmailVerifiedPayload, new byte[0], new byte[0]));

    Payload stringEmailVerifiedPayload = new Payload();
    stringEmailVerifiedPayload.set("email", "operator@example.com");
    stringEmailVerifiedPayload.set("email_verified", "true");
    when(verifier.verify("string-verified-jwt"))
        .thenReturn(
            new JsonWebSignature(
                new Header(), stringEmailVerifiedPayload, new byte[0], new byte[0]));

    Payload nonStringEmailPayload = new Payload();
    nonStringEmailPayload.set("email", true);
    nonStringEmailPayload.set("email_verified", true);
    when(verifier.verify("non-string-jwt"))
        .thenReturn(
            new JsonWebSignature(new Header(), nonStringEmailPayload, new byte[0], new byte[0]));

    when(verifier.verify("bad-sig-jwt")).thenThrow(new VerificationException("bad signature"));

    assertThat(command.extractVerifiedEmailFromOidcToken("valid-jwt"))
        .hasValue("operator@example.com");
    assertThat(command.extractVerifiedEmailFromOidcToken("unverified-jwt")).isEmpty();
    assertThat(command.extractVerifiedEmailFromOidcToken("missing-verified-jwt")).isEmpty();
    assertThat(command.extractVerifiedEmailFromOidcToken("string-verified-jwt")).isEmpty();
    assertThat(command.extractVerifiedEmailFromOidcToken("non-string-jwt")).isEmpty();
    assertThat(command.extractVerifiedEmailFromOidcToken("bad-sig-jwt")).isEmpty();
    assertThat(command.extractVerifiedEmailFromOidcToken(null)).isEmpty();
  }
}
