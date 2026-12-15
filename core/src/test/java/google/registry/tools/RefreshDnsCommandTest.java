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

package google.registry.tools;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.testing.DatabaseHelper.assertDomainDnsRequests;
import static google.registry.testing.DatabaseHelper.assertHostDnsRequests;
import static google.registry.testing.DatabaseHelper.assertNoDnsRequests;
import static google.registry.testing.DatabaseHelper.assertNoDnsRequestsExcept;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.loadAllOf;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistActiveSubordinateHost;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedHost;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import google.registry.dns.DnsUtils.TargetType;
import google.registry.model.common.DnsRefreshRequest;
import google.registry.model.domain.Domain;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for {@link RefreshDnsCommand}. */
class RefreshDnsCommandTest extends CommandTestCase<RefreshDnsCommand> {

  private static final Instant NOW = Instant.parse("2026-01-15T12:00:00.000Z");
  private static final Instant DELETED_AT = Instant.parse("2026-01-01T00:00:00.000Z");

  @BeforeEach
  void beforeEach() {
    fakeClock.setTo(NOW);
    command.printStream = System.out;
    createTld("tld");
  }

  @Test
  void testSuccess_singleDomain() throws Exception {
    persistActiveDomain("example.tld");

    runCommandForced("--domains=example.tld");

    DnsRefreshRequest request = Iterables.getOnlyElement(loadAllOf(DnsRefreshRequest.class));
    assertThat(request.getType()).isEqualTo(TargetType.DOMAIN);
    assertThat(request.getName()).isEqualTo("example.tld");
    assertThat(request.getTld()).isEqualTo("tld");
    assertThat(request.getRequestTime()).isEqualTo(NOW);
    assertThat(request.getLastProcessTime()).isEqualTo(START_INSTANT);
    assertInStdout(
        "Enqueue DNS refresh requests for 1 domain(s) and 0 host(s)?",
        "Domains: example.tld",
        "Enqueued DNS refresh requests for 1 domain(s) and 0 host(s).");
    assertNotInStdout("Hosts:");
  }

  @Test
  void testSuccess_hostsOnly_includingDeepSubordinateHost() throws Exception {
    Domain domain = persistActiveDomain("example.tld");
    persistActiveSubordinateHost("ns1.example.tld", domain);
    persistActiveSubordinateHost("ns2.sub.example.tld", domain);

    runCommandForced("--hosts=ns2.sub.example.tld,ns1.example.tld");

    assertHostDnsRequests("ns1.example.tld", "ns2.sub.example.tld");
    assertNoDnsRequestsExcept("ns1.example.tld", "ns2.sub.example.tld");
    assertInStdout(
        "Enqueue DNS refresh requests for 0 domain(s) and 2 host(s)?",
        "Hosts: ns1.example.tld, ns2.sub.example.tld",
        "Enqueued DNS refresh requests for 0 domain(s) and 2 host(s).");
    assertNotInStdout("Domains:");
  }

  @Test
  void testSuccess_multipleDomainsAndHostsAcrossTlds() throws Exception {
    createTld("example");
    Domain domain = persistActiveDomain("alpha.tld");
    persistActiveDomain("beta.example");
    persistActiveSubordinateHost("ns1.alpha.tld", domain);

    runCommandForced("--domains=beta.example,alpha.tld", "--hosts=ns2.beta.example,ns1.alpha.tld");

    assertDomainDnsRequests("alpha.tld", "beta.example");
    assertHostDnsRequests("ns1.alpha.tld", "ns2.beta.example");
    ImmutableList<DnsRefreshRequest> requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests).hasSize(4);
    assertThat(requests.stream().map(DnsRefreshRequest::getRequestTime).distinct())
        .containsExactly(NOW);
    assertInStdout(
        "Enqueue DNS refresh requests for 2 domain(s) and 2 host(s)?",
        "Domains: alpha.tld, beta.example",
        "Hosts: ns1.alpha.tld, ns2.beta.example",
        "Enqueued DNS refresh requests for 2 domain(s) and 2 host(s).");
  }

  @Test
  void testSuccess_repeatedFlags() throws Exception {
    runCommandForced(
        "--domains", "alpha.tld",
        "--domains", "beta.tld",
        "--hosts", "ns1.alpha.tld",
        "--hosts", "ns2.alpha.tld");

    assertDomainDnsRequests("alpha.tld", "beta.tld");
    assertHostDnsRequests("ns1.alpha.tld", "ns2.alpha.tld");
    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(4);
  }

  @Test
  void testSuccess_canonicalizesAndDeduplicates() throws Exception {
    createTld("xn--q9jyb4c");

    runCommandForced(
        "--domains= EXAMPLE.TLD , example.tld. , , example.tld, みんな.tld, example.みんな ",
        "--hosts=NS1.EXAMPLE.TLD.,ns1.example.tld,ns1.example.みんな");

    assertDomainDnsRequests("example.tld", "xn--q9jyb4c.tld", "example.xn--q9jyb4c");
    assertHostDnsRequests("ns1.example.tld", "ns1.example.xn--q9jyb4c");
    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(5);
    assertInStdout("Enqueued DNS refresh requests for 3 domain(s) and 2 host(s).");
  }

  @Test
  void testSuccess_deletedAndNonexistentDomainsAndHosts() throws Exception {
    persistDeletedDomain("deleted.tld", DELETED_AT);
    persistDeletedHost("ns1.deleted.tld", DELETED_AT);

    runCommandForced("--domains=deleted.tld,purged.tld", "--hosts=ns1.deleted.tld,ns1.purged.tld");

    assertDomainDnsRequests("deleted.tld", "purged.tld");
    assertHostDnsRequests("ns1.deleted.tld", "ns1.purged.tld");
    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(4);
  }

  @Test
  void testSuccess_multipartTld() throws Exception {
    createTld("co.tld");

    runCommandForced("--domains=example.co.tld", "--hosts=ns1.example.co.tld");

    ImmutableList<DnsRefreshRequest> requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests).hasSize(2);
    assertDomainDnsRequests("example.co.tld");
    assertHostDnsRequests("ns1.example.co.tld");
    assertThat(requests.stream().map(DnsRefreshRequest::getTld).distinct())
        .containsExactly("co.tld");
  }

  @Test
  void testFailure_noArguments() {
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, this::runCommandForced);
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Must specify at least one domain (--domains) or host (--hosts)");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_emptyAndBlankArguments() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> runCommandForced("--domains=", "--hosts= , "));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Must specify at least one domain (--domains) or host (--hosts)");
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "example",
        "tld",
        "bad_name.tld",
        "bad..tld",
        "-bad.tld",
        "bad-.tld",
        "ab--cd.tld",
        "https://example.tld",
        "example.tld:443"
      })
  void testFailure_invalidDomainName(String invalidName) {
    assertThrows(
        IllegalArgumentException.class, () -> runCommandForced("--domains=" + invalidName));
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @ValueSource(strings = {"ns1", "tld", "ns_1.example.tld", "ns1..example.tld", "-ns1.example.tld"})
  void testFailure_invalidHostName(String invalidName) {
    assertThrows(IllegalArgumentException.class, () -> runCommandForced("--hosts=" + invalidName));
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @CsvSource({"--domains,example.unmanaged", "--hosts,ns1.example.unmanaged"})
  void testFailure_unmanagedTld(String flag, String name) {
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> runCommandForced(flag + "=" + name));
    assertThat(thrown).hasMessageThat().contains("not under a recognized TLD: " + name);
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @ValueSource(strings = {"--domains", "--hosts"})
  void testFailure_multipartTldItself(String flag) {
    createTld("co.tld");
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> runCommandForced(flag + "=co.tld"));
    assertThat(thrown).hasMessageThat().isEqualTo("Cannot refresh DNS for a TLD itself: co.tld");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_subdomainPassedAsDomain() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> runCommandForced("--domains=ns1.example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "Domain name ns1.example.tld must be directly under TLD tld"
                + " (use --hosts for subordinate hosts)");
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @CsvSource({"example.tld,tld", "example.co.tld,co.tld"})
  void testFailure_domainPassedAsHost(String hostName, String tld) {
    createTld("co.tld");
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> runCommandForced("--hosts=" + hostName));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            String.format(
                "Host name %s must be at least two labels under TLD %s (use --domains for domains)",
                hostName, tld));
    assertNoDnsRequests();
  }

  @Test
  void testFailure_partialInvalidBatch_enqueuesNothing() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommandForced("--domains=example.tld,bad.unmanaged", "--hosts=ns1.example.tld"));
    assertNoDnsRequests();
  }

  @Test
  void testFailure_validDomainWithInvalidHost_enqueuesNothing() {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommandForced("--domains=example.tld", "--hosts=ns1.example.unmanaged"));
    assertNoDnsRequests();
  }
}
