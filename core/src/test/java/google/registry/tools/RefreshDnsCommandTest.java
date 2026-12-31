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

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.testing.DatabaseHelper.assertDomainDnsRequests;
import static google.registry.testing.DatabaseHelper.assertHostDnsRequests;
import static google.registry.testing.DatabaseHelper.assertNoDnsRequests;
import static google.registry.testing.DatabaseHelper.assertNoDnsRequestsExcept;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.deleteResource;
import static google.registry.testing.DatabaseHelper.loadAllOf;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.newHost;
import static google.registry.testing.DatabaseHelper.newTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistActiveHost;
import static google.registry.testing.DatabaseHelper.persistActiveSubordinateHost;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedHost;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.tools.RefreshDnsCommand.BATCH_SIZE;
import static google.registry.tools.RefreshDnsCommand.BATCH_SMEAR_INTERVAL;
import static google.registry.tools.RefreshDnsCommand.MAX_ENCODED_NAME_BYTES_PER_TLD;
import static google.registry.tools.RefreshDnsCommand.MAX_HOSTS_PER_DOMAIN;
import static google.registry.tools.RefreshDnsCommand.MAX_TARGETS;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.beust.jcommander.JCommander;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import google.registry.config.RegistryConfig;
import google.registry.dns.DnsUtils.TargetType;
import google.registry.model.common.DnsRefreshRequest;
import google.registry.model.domain.Domain;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.host.Host;
import google.registry.model.tld.Tld;
import google.registry.model.tld.Tlds;
import google.registry.tools.params.ParameterFactory;
import java.io.PrintStream;
import java.time.Instant;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for {@link RefreshDnsCommand}. */
class RefreshDnsCommandTest extends CommandTestCase<RefreshDnsCommand> {

  private static final Instant NOW = Instant.parse("2026-01-15T12:00:00.000Z");
  private static final Instant DELETED_AT = Instant.parse("2026-01-01T00:00:00.000Z");
  private static final Instant FUTURE_DELETE_AT = Instant.parse("2026-02-01T00:00:00.000Z");

  private Host externalNameserver;

  @BeforeEach
  void beforeEach() {
    fakeClock.setTo(NOW);
    command.printStream = System.out;
    createTld("tld");
    externalNameserver = persistActiveHost("ns1.example.net");
  }

  @AfterEach
  void afterEach() {
    Tlds.resetCache();
  }

  /** Persists an active domain with a nameserver so it does not receive {@code INACTIVE}. */
  private Domain persistPublishedDomain(String domainName) {
    return persistResource(newDomain(domainName, externalNameserver));
  }

  private static Host persistDeletedSubordinateHost(
      String hostName, Domain superordinateDomain, Instant deletionTime) {
    return persistResource(
        newHost(hostName)
            .asBuilder()
            .setSuperordinateDomain(superordinateDomain.createVKey())
            .setDeletionTime(deletionTime)
            .build());
  }

  private static String maxLengthHost(int index) {
    // 63 + 1 + 63 + 1 + 63 + 1 + 57 + 1 + 3 = 253 chars, grouped at most 100 hosts per SLD.
    String host =
        String.format("h%03d", index)
            + "a".repeat(59)
            + "."
            + "b".repeat(63)
            + "."
            + "c".repeat(63)
            + "."
            + String.format("d%02d", index / MAX_HOSTS_PER_DOMAIN)
            + "e".repeat(54)
            + ".tld";
    checkState(host.length() == 253);
    return host;
  }

  /** Enables {@link Tlds} memoization for the duration of {@code body} (it is 0 in UNITTEST). */
  private static void withTldCacheEnabled(Runnable body) {
    int origSeconds = RegistryConfig.CONFIG_SETTINGS.get().caching.singletonCacheRefreshSeconds;
    checkState(origSeconds == 0, "singletonCacheRefreshSeconds expected to be 0.");
    try {
      RegistryConfig.CONFIG_SETTINGS.get().caching.singletonCacheRefreshSeconds = 600;
      Tlds.resetCache();
      body.run();
    } finally {
      RegistryConfig.CONFIG_SETTINGS.get().caching.singletonCacheRefreshSeconds = origSeconds;
      Tlds.resetCache();
    }
  }

  private void parseAndInit(String... args) {
    JCommander jcommander = new JCommander(command);
    jcommander.addConverterFactory(new ParameterFactory());
    jcommander.parse(args);
    command.init();
  }

  @Test
  void testSuccess_singleDomain() throws Exception {
    persistPublishedDomain("example.tld");

    runCommandForced("--domains=example.tld");

    DnsRefreshRequest request = Iterables.getOnlyElement(loadAllOf(DnsRefreshRequest.class));
    assertThat(request.getType()).isEqualTo(TargetType.DOMAIN);
    assertThat(request.getName()).isEqualTo("example.tld");
    assertThat(request.getTld()).isEqualTo("tld");
    assertThat(request.getRequestTime()).isEqualTo(NOW);
    assertThat(request.getLastProcessTime()).isEqualTo(START_INSTANT);
    assertInStdout(
        "Enqueue DNS refresh requests for 1 domain(s) and 0 host(s)?",
        "Domains (active): example.tld",
        "Enqueued DNS refresh requests for 1 domain(s) and 0 host(s).");
    assertNotInStdout("Hosts (");
    assertNotInStdout("WARNING:");
    assertNotInStdout("batches of up to");
  }

  @Test
  void testSuccess_hostsOnly_includingDeepAndUnderscoreSubordinateHost() throws Exception {
    Domain domain = persistPublishedDomain("example.tld");
    persistActiveSubordinateHost("ns1.example.tld", domain);
    persistActiveSubordinateHost("ns2.sub.example.tld", domain);
    persistActiveSubordinateHost("ns_3.example.tld", domain);

    runCommandForced("--hosts=ns2.sub.example.tld,ns_3.example.tld,ns1.example.tld");

    assertHostDnsRequests("ns1.example.tld", "ns2.sub.example.tld", "ns_3.example.tld");
    assertNoDnsRequestsExcept("ns1.example.tld", "ns2.sub.example.tld", "ns_3.example.tld");
    assertInStdout(
        "Enqueue DNS refresh requests for 0 domain(s) and 3 host(s)?",
        "Hosts (active): ns1.example.tld, ns2.sub.example.tld, ns_3.example.tld",
        "Enqueued DNS refresh requests for 0 domain(s) and 3 host(s).");
    assertNotInStdout("Domains (");
    assertNotInStdout("WARNING:");
  }

  @Test
  void testSuccess_multipleDomainsAndHostsAcrossTlds() throws Exception {
    createTld("example");
    Domain alpha = persistPublishedDomain("alpha.tld");
    Domain beta = persistPublishedDomain("beta.example");
    persistActiveSubordinateHost("ns1.alpha.tld", alpha);
    persistActiveSubordinateHost("ns2.beta.example", beta);

    runCommandForced("--domains=beta.example,alpha.tld", "--hosts=ns2.beta.example,ns1.alpha.tld");

    assertDomainDnsRequests("alpha.tld", "beta.example");
    assertHostDnsRequests("ns1.alpha.tld", "ns2.beta.example");
    ImmutableList<DnsRefreshRequest> requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests).hasSize(4);
    assertThat(requests.stream().map(DnsRefreshRequest::getRequestTime).distinct())
        .containsExactly(NOW);
    assertInStdout(
        "Enqueue DNS refresh requests for 2 domain(s) and 2 host(s)?",
        "Domains (active): alpha.tld, beta.example",
        "Hosts (active): ns1.alpha.tld, ns2.beta.example",
        "Enqueued DNS refresh requests for 2 domain(s) and 2 host(s).");
    assertNotInStdout("WARNING:");
  }

  @Test
  void testSuccess_repeatedFlags() throws Exception {
    Domain alpha = persistPublishedDomain("alpha.tld");
    persistPublishedDomain("beta.tld");
    persistActiveSubordinateHost("ns1.alpha.tld", alpha);
    persistActiveSubordinateHost("ns2.alpha.tld", alpha);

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
    Domain example = persistPublishedDomain("example.tld");
    persistPublishedDomain("xn--q9jyb4c.tld");
    Domain idnTldDomain = persistPublishedDomain("example.xn--q9jyb4c");
    persistActiveSubordinateHost("ns1.example.tld", example);
    persistActiveSubordinateHost("ns1.example.xn--q9jyb4c", idnTldDomain);

    runCommandForced(
        "--domains= EXAMPLE.TLD , example.tld. , , example.tld, みんな.tld, example.みんな ",
        "--hosts=NS1.EXAMPLE.TLD.,ns1.example.tld,ns1.example.みんな");

    assertDomainDnsRequests("example.tld", "xn--q9jyb4c.tld", "example.xn--q9jyb4c");
    assertHostDnsRequests("ns1.example.tld", "ns1.example.xn--q9jyb4c");
    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(5);
    assertInStdout("Enqueued DNS refresh requests for 3 domain(s) and 2 host(s).");
  }

  @ParameterizedTest
  @EnumSource(
      value = StatusValue.class,
      names = {"CLIENT_HOLD", "SERVER_HOLD", "PENDING_DELETE"})
  void testSuccess_nonPublishingActiveDomain_warned(StatusValue status) throws Exception {
    Domain.Builder builder =
        newDomain("held.tld", externalNameserver).asBuilder().addStatusValue(status);
    if (status == StatusValue.PENDING_DELETE) {
      builder.setDeletionTime(FUTURE_DELETE_AT);
    }
    persistResource(builder.build());

    runCommandForced("--domains=held.tld");

    assertDomainDnsRequests("held.tld");
    assertInStdout(
        "Domains (active, non-publishing): held.tld",
        "WARNING: Refreshing a non-publishing (held, inactive, or pending-delete)");
    assertNotInStdout("Domains (active):");
    assertNotInStdout("WARNING: Orphaned glue removal");
  }

  @Test
  void testSuccess_inactiveDomainAndSubordinateHost_warned() throws Exception {
    // persistActiveDomain omits nameservers, so DomainBase.Builder assigns StatusValue.INACTIVE.
    Domain inactive = persistActiveDomain("inactive.tld");
    persistActiveSubordinateHost("ns1.inactive.tld", inactive);

    runCommandForced("--hosts=ns1.inactive.tld");

    assertHostDnsRequests("ns1.inactive.tld");
    assertInStdout(
        "Hosts (active): ns1.inactive.tld",
        "Hosts with non-publishing superordinate domain: ns1.inactive.tld (inactive.tld)",
        "WARNING: Refreshing a non-publishing (held, inactive, or pending-delete)",
        "WARNING: Orphaned glue removal depends on the configured DnsWriter.");
  }

  @Test
  void testSuccess_softDeletedDomainsAndHosts_allowedWithoutFlagAndWarned() throws Exception {
    Domain deleted = persistDeletedDomain("deleted.tld", DELETED_AT);
    persistDeletedSubordinateHost("ns1.deleted.tld", deleted, DELETED_AT);

    runCommandForced("--domains=deleted.tld", "--hosts=ns1.deleted.tld");

    assertDomainDnsRequests("deleted.tld");
    assertHostDnsRequests("ns1.deleted.tld");
    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(2);
    assertInStdout(
        "Domains (soft-deleted): deleted.tld",
        "Hosts (soft-deleted): ns1.deleted.tld",
        "Hosts with soft-deleted superordinate domain: ns1.deleted.tld (deleted.tld)",
        "WARNING: Refreshing a non-publishing",
        "WARNING: Orphaned glue removal depends on the configured DnsWriter.");
  }

  @Test
  void testSuccess_softDeletedHostUnderActiveDomain_warnsOnlyAboutOrphanedGlue() throws Exception {
    Domain domain = persistPublishedDomain("example.tld");
    persistDeletedSubordinateHost("ns1.example.tld", domain, DELETED_AT);

    runCommandForced("--hosts=ns1.example.tld");

    assertHostDnsRequests("ns1.example.tld");
    assertInStdout(
        "Hosts (soft-deleted): ns1.example.tld",
        "WARNING: Orphaned glue removal depends on the configured DnsWriter.");
    assertNotInStdout("WARNING: Refreshing a non-publishing");
  }

  @Test
  void testSuccess_deletedAndAbsentDomainsAndHosts_withAllowMissing() throws Exception {
    Domain deleted = persistDeletedDomain("deleted.tld", DELETED_AT);
    persistDeletedSubordinateHost("ns1.deleted.tld", deleted, DELETED_AT);

    runCommandForced(
        "--allow_missing",
        "--domains=deleted.tld,purged.tld",
        "--hosts=ns1.deleted.tld,ns1.purged.tld");

    assertDomainDnsRequests("deleted.tld", "purged.tld");
    assertHostDnsRequests("ns1.deleted.tld", "ns1.purged.tld");
    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(4);
    assertInStdout(
        "Domains (soft-deleted): deleted.tld",
        "Domains (absent): purged.tld",
        "Hosts (soft-deleted): ns1.deleted.tld",
        "Hosts (absent): ns1.purged.tld",
        "Hosts with soft-deleted superordinate domain: ns1.deleted.tld (deleted.tld)",
        "Hosts with absent superordinate domain: ns1.purged.tld (purged.tld)",
        "WARNING: Refreshing a non-publishing",
        "WARNING: Orphaned glue removal depends on the configured DnsWriter.");
  }

  @Test
  void testFailure_absentDomain_requiresAllowMissing() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> runCommandForced("--domains=purged.tld"));
    assertThat(thrown).hasMessageThat().contains("domains: purged.tld");
    assertThat(thrown).hasMessageThat().contains("--allow_missing");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_absentHost_requiresAllowMissing() {
    persistPublishedDomain("example.tld");
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> runCommandForced("--hosts=ns1.example.tld"));
    assertThat(thrown).hasMessageThat().contains("hosts: ns1.example.tld");
    assertThat(thrown).hasMessageThat().contains("--allow_missing");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_hostWithAbsentSuperordinateDomain_requiresAllowMissing() {
    // Point superordinateDomain at an unrelated deleted Domain to satisfy
    // fk_host_superordinate_domain while leaving purged.tld absent by name.
    Domain other = persistDeletedDomain("other.tld", DELETED_AT);
    persistDeletedSubordinateHost("ns1.purged.tld", other, DELETED_AT);
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> runCommandForced("--hosts=ns1.purged.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .contains("hosts with absent superordinate domain: ns1.purged.tld (purged.tld)");
    assertThat(thrown).hasMessageThat().doesNotContain("hosts: ns1.purged.tld");
    assertThat(thrown).hasMessageThat().contains("--allow_missing");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_activeNonSubordinateHost() {
    persistPublishedDomain("example.tld");
    persistActiveHost("ns1.example.tld");
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--hosts=ns1.example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Cannot refresh DNS for non-subordinate host(s): ns1.example.tld");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_softDeletedNonSubordinateHost() {
    persistPublishedDomain("example.tld");
    persistDeletedHost("ns1.example.tld", DELETED_AT);
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--hosts=ns1.example.tld"));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Cannot refresh DNS for non-subordinate host(s): ns1.example.tld");
    assertNoDnsRequests();
  }

  @Test
  void testSuccess_multipartTld() throws Exception {
    createTld("co.tld");
    Domain domain = persistPublishedDomain("example.co.tld");
    persistActiveSubordinateHost("ns1.example.co.tld", domain);

    runCommandForced("--domains=example.co.tld", "--hosts=ns1.example.co.tld");

    ImmutableList<DnsRefreshRequest> requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests).hasSize(2);
    assertDomainDnsRequests("example.co.tld");
    assertHostDnsRequests("ns1.example.co.tld");
    assertThat(requests.stream().map(DnsRefreshRequest::getTld).distinct())
        .containsExactly("co.tld");
  }

  @Test
  void testSuccess_threeLabelTld_allowsNamesUnderDescendantTld() throws Exception {
    createTld("a.b.tld");

    runCommandForced("--allow_missing", "--domains=foo.a.b.tld", "--hosts=ns1.foo.a.b.tld");

    ImmutableList<DnsRefreshRequest> requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests).hasSize(2);
    assertThat(requests.stream().map(DnsRefreshRequest::getTld).distinct())
        .containsExactly("a.b.tld");
  }

  @ParameterizedTest
  @CsvSource({"--domains,b.tld", "--hosts,x.b.tld"})
  void testFailure_ancestorOfManagedMultipartTld(String flag, String name) {
    createTld("a.b.tld");
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", flag + "=" + name));
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            String.format(
                "Cannot refresh DNS for %s because b.tld is an ancestor of managed TLD a.b.tld",
                name));
    assertNoDnsRequests();
  }

  @Test
  void testSuccess_pausedTld_singleBatch_warns() throws Exception {
    persistResource(Tld.get("tld").asBuilder().setDnsPaused(true).build());
    persistPublishedDomain("example.tld");

    runCommandForced("--domains=example.tld");

    assertDomainDnsRequests("example.tld");
    assertInStdout("WARNING: DNS publishing is currently paused for TLD(s): tld.");
  }

  @Test
  void testFailure_pausedTld_exceedsBatchSize() {
    persistResource(Tld.get("tld").asBuilder().setDnsPaused(true).build());
    String domainArg =
        IntStream.range(0, BATCH_SIZE + 1)
            .mapToObj(i -> String.format("d%03d.tld", i))
            .collect(joining(","));

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--domains=" + domainArg));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            String.format(
                "Cannot enqueue more than %d targets for paused TLD tld in one invocation (got %d)",
                BATCH_SIZE, BATCH_SIZE + 1));
    assertNoDnsRequests();
  }

  @Test
  void testSuccess_multipleBatches_smearsRequestTimesAndReportsProgress() throws Exception {
    String domainArg =
        IntStream.range(0, BATCH_SIZE)
            .mapToObj(i -> String.format("d%03d.tld", i))
            .collect(joining(","));

    runCommandForced(
        "--allow_missing", "--domains=" + domainArg, "--hosts=ns1.d000.tld,ns2.d000.tld");

    ImmutableList<DnsRefreshRequest> requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests).hasSize(BATCH_SIZE + 2);
    ImmutableList<DnsRefreshRequest> domainRequests =
        requests.stream().filter(r -> r.getType() == TargetType.DOMAIN).collect(toImmutableList());
    ImmutableList<DnsRefreshRequest> hostRequests =
        requests.stream().filter(r -> r.getType() == TargetType.HOST).collect(toImmutableList());
    assertThat(domainRequests).hasSize(BATCH_SIZE);
    assertThat(domainRequests.stream().map(DnsRefreshRequest::getRequestTime).distinct())
        .containsExactly(NOW);
    assertThat(hostRequests).hasSize(2);
    assertThat(hostRequests.stream().map(DnsRefreshRequest::getRequestTime).distinct())
        .containsExactly(NOW.plus(BATCH_SMEAR_INTERVAL));
    assertInStdout(
        "Requests will be enqueued in 2 batches of up to 250, spaced 1 minute(s) apart",
        "Enqueued batch 1/2 (250 domain(s), 0 host(s), delay 0s).",
        "Enqueued batch 2/2 (0 domain(s), 2 host(s), delay 60s).",
        "Enqueued DNS refresh requests for 250 domain(s) and 2 host(s).");
  }

  @Test
  void testFailure_laterBatchTargetInvalidatedBetweenInitAndExecute_enqueuesNothing() {
    String domainArg =
        IntStream.range(0, BATCH_SIZE)
                .mapToObj(i -> String.format("d%03d.tld", i))
                .collect(joining(","))
            + ",zz.tld";
    withTldCacheEnabled(
        () -> {
          parseAndInit("--allow_missing", "--domains=" + domainArg);
          persistResource(newTld("zz.tld", "ZZTLD"));
          assertThat(Tlds.getTlds()).doesNotContain("zz.tld");

          IllegalArgumentException thrown =
              assertThrows(IllegalArgumentException.class, command::execute);
          assertThat(thrown)
              .hasMessageThat()
              .isEqualTo("Cannot refresh DNS for a TLD itself: zz.tld");
          assertNoDnsRequests();
        });
  }

  @Test
  void testFailure_laterBatchFails_reportsPartialCompletion() {
    String domainArg =
        IntStream.range(0, BATCH_SIZE)
                .mapToObj(i -> String.format("d%03d.tld", i))
                .collect(joining(","))
            + ",zz.tld";
    withTldCacheEnabled(
        () -> {
          parseAndInit("--allow_missing", "--domains=" + domainArg);
          // Insert zz.tld right after batch 1 commits and flushes progress so batch 2 fails
          // re-validation.
          command.printStream =
              new PrintStream(System.out, false, UTF_8) {
                private boolean inserted;

                @Override
                public void flush() {
                  super.flush();
                  if (!inserted) {
                    inserted = true;
                    persistResource(newTld("zz.tld", "ZZTLD"));
                    assertThat(Tlds.getTlds()).doesNotContain("zz.tld");
                  }
                }
              };

          IllegalStateException thrown =
              assertThrows(IllegalStateException.class, command::execute);
          assertThat(thrown)
              .hasMessageThat()
              .contains(
                  "Failed on batch 2/2 after enqueueing 250 of 251 domain(s) and 0 of 0 host(s):"
                      + " Cannot refresh DNS for a TLD itself: zz.tld");
          assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(BATCH_SIZE);
        });
  }

  @Test
  void testFailure_exceedsMaxTargets() {
    String domainArg =
        IntStream.range(0, MAX_TARGETS + 1)
            .mapToObj(i -> String.format("d%04d.tld", i))
            .collect(joining(","));
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--domains=" + domainArg));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            String.format(
                "Cannot refresh more than %d total targets in one invocation (got %d)",
                MAX_TARGETS, MAX_TARGETS + 1));
    assertThat(thrown).hasMessageThat().contains("readDnsRefreshRequests to drain");
    assertNoDnsRequests();
  }

  @Test
  void testSuccess_atMaxHostsPerDomain() throws Exception {
    String hostArg =
        IntStream.range(0, MAX_HOSTS_PER_DOMAIN)
            .mapToObj(i -> String.format("ns%03d.example.tld", i))
            .collect(joining(","));

    runCommandForced("--allow_missing", "--hosts=" + hostArg);

    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(MAX_HOSTS_PER_DOMAIN);
  }

  @Test
  void testFailure_exceedsMaxHostsPerDomain() {
    String hostArg =
        IntStream.range(0, MAX_HOSTS_PER_DOMAIN + 1)
            .mapToObj(i -> String.format("ns%03d.example.tld", i))
            .collect(joining(","));
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--hosts=" + hostArg));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            String.format(
                "Cannot refresh more than %d hosts under domain example.tld in one invocation"
                    + " (got %d)",
                MAX_HOSTS_PER_DOMAIN, MAX_HOSTS_PER_DOMAIN + 1));
    assertThat(thrown).hasMessageThat().contains("readDnsRefreshRequests to drain");
    assertNoDnsRequests();
  }

  @Test
  void testSuccess_atMaxEncodedNameBytesPerTld() throws Exception {
    // 250 * (253 + 3) = 64,000 bytes (exact limit), split across 3 SLDs (<= 100 hosts each).
    String hostArg =
        IntStream.range(0, 250)
            .mapToObj(RefreshDnsCommandTest::maxLengthHost)
            .collect(joining(","));

    runCommandForced("--allow_missing", "--hosts=" + hostArg);

    assertThat(loadAllOf(DnsRefreshRequest.class)).hasSize(250);
  }

  @Test
  void testFailure_exceedsMaxEncodedNameBytesPerTld() {
    // 251 * (253 + 3) = 64,256 bytes > 64,000, while staying under MAX_TARGETS and
    // MAX_HOSTS_PER_DOMAIN.
    String hostArg =
        IntStream.range(0, 251)
            .mapToObj(RefreshDnsCommandTest::maxLengthHost)
            .collect(joining(","));
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--hosts=" + hostArg));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            String.format(
                "Targets for TLD tld exceed the %d-byte per-invocation encoded name limit (got"
                    + " 64256 bytes)",
                MAX_ENCODED_NAME_BYTES_PER_TLD));
    assertThat(thrown).hasMessageThat().contains("readDnsRefreshRequests to drain");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_staleTldCacheRefreshedInInit() {
    withTldCacheEnabled(
        () -> {
          assertThat(Tlds.getTlds()).containsExactly("tld");
          persistResource(newTld("co.tld", "COTLD"));
          // Confirm the cache is genuinely stale before invoking the command.
          assertThat(Tlds.getTlds()).containsExactly("tld");

          IllegalArgumentException thrown =
              assertThrows(
                  IllegalArgumentException.class,
                  () -> runCommandForced("--allow_missing", "--domains=co.tld"));
          assertThat(thrown)
              .hasMessageThat()
              .isEqualTo("Cannot refresh DNS for a TLD itself: co.tld");
          assertNoDnsRequests();
        });
  }

  @Test
  void testFailure_subTldCreatedBetweenInitAndExecute_abortsDomain() {
    withTldCacheEnabled(
        () -> {
          parseAndInit("--allow_missing", "--domains=co.tld");
          persistResource(newTld("co.tld", "COTLD"));
          assertThat(Tlds.getTlds()).doesNotContain("co.tld");

          IllegalArgumentException thrown =
              assertThrows(IllegalArgumentException.class, command::execute);
          assertThat(thrown)
              .hasMessageThat()
              .isEqualTo("Cannot refresh DNS for a TLD itself: co.tld");
          assertNoDnsRequests();
        });
  }

  @Test
  void testFailure_subTldCreatedBetweenInitAndExecute_abortsHostWithChangedTld() {
    withTldCacheEnabled(
        () -> {
          parseAndInit("--allow_missing", "--hosts=ns1.sub.co.tld");
          persistResource(newTld("co.tld", "COTLD"));
          assertThat(Tlds.getTlds()).doesNotContain("co.tld");

          IllegalStateException thrown =
              assertThrows(IllegalStateException.class, command::execute);
          assertThat(thrown)
              .hasMessageThat()
              .isEqualTo(
                  "Resolved TLD for ns1.sub.co.tld changed from tld to co.tld since confirmation;"
                      + " aborting");
          assertNoDnsRequests();
        });
  }

  @Test
  void testFailure_subTldDeletedBetweenInitAndExecute_aborts() {
    createTld("co.tld");
    withTldCacheEnabled(
        () -> {
          parseAndInit("--allow_missing", "--domains=example.co.tld");
          deleteResource(Tld.get("co.tld"));
          assertThat(Tlds.getTlds()).contains("co.tld");

          IllegalArgumentException thrown =
              assertThrows(IllegalArgumentException.class, command::execute);
          assertThat(thrown)
              .hasMessageThat()
              .isEqualTo(
                  "Domain name example.co.tld must be directly under TLD tld"
                      + " (use --hosts for subordinate hosts)");
          assertNoDnsRequests();
        });
  }

  @Test
  void testFailure_tldPausedBetweenInitAndExecute_aborts() {
    persistPublishedDomain("example.tld");
    parseAndInit("--domains=example.tld");
    persistResource(Tld.get("tld").asBuilder().setDnsPaused(true).build());

    IllegalStateException thrown = assertThrows(IllegalStateException.class, command::execute);
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "DNS pause state for TLD tld changed from unpaused to paused since confirmation;"
                + " aborting");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_domainPurgedBetweenInitAndExecute_withoutAllowMissing_aborts() {
    Domain domain = persistPublishedDomain("example.tld");
    parseAndInit("--domains=example.tld");
    deleteResource(domain);

    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, command::execute);
    assertThat(thrown).hasMessageThat().contains("domains: example.tld");
    assertThat(thrown).hasMessageThat().contains("--allow_missing");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_domainPurgedBetweenInitAndExecute_withAllowMissing_aborts() {
    Domain domain = persistPublishedDomain("example.tld");
    parseAndInit("--allow_missing", "--domains=example.tld,purged.tld");
    deleteResource(domain);

    IllegalStateException thrown = assertThrows(IllegalStateException.class, command::execute);
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "Status of domain example.tld changed from ACTIVE to ABSENT since confirmation;"
                + " aborting");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_domainDeletedBetweenInitAndExecute_aborts() {
    Domain domain = persistPublishedDomain("example.tld");
    parseAndInit("--domains=example.tld");
    persistResource(domain.asBuilder().setDeletionTime(NOW).build());

    IllegalStateException thrown = assertThrows(IllegalStateException.class, command::execute);
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "Status of domain example.tld changed from ACTIVE to DELETED since confirmation;"
                + " aborting");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_domainHeldBetweenInitAndExecute_aborts() {
    Domain domain = persistPublishedDomain("example.tld");
    parseAndInit("--domains=example.tld");
    persistResource(domain.asBuilder().addStatusValue(StatusValue.SERVER_HOLD).build());

    IllegalStateException thrown = assertThrows(IllegalStateException.class, command::execute);
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "Status of domain example.tld changed from ACTIVE to ACTIVE_UNPUBLISHED since"
                + " confirmation; aborting");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_hostDeletedBetweenInitAndExecute_aborts() {
    Domain domain = persistPublishedDomain("example.tld");
    Host host = persistActiveSubordinateHost("ns1.example.tld", domain);
    parseAndInit("--hosts=ns1.example.tld");
    persistResource(host.asBuilder().setDeletionTime(NOW).build());

    IllegalStateException thrown = assertThrows(IllegalStateException.class, command::execute);
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "Status of host ns1.example.tld changed from ACTIVE to DELETED since confirmation;"
                + " aborting");
    assertNoDnsRequests();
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
        "ab--cd\u3002tld",
        "https://example.tld",
        "example.tld:443"
      })
  void testFailure_invalidDomainName(String invalidName) {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommandForced("--allow_missing", "--domains=" + invalidName));
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ns1",
        "tld",
        "_ns1.example.tld",
        "ns1_.example.tld",
        "ns1.bad_domain.tld",
        "ns1..example.tld",
        "-ns1.example.tld",
        "ns1.ab--cd.tld",
        "ns1.ab--cd\u3002tld",
        "ns1.ab--cd\uFF0Etld",
        "ns1.ab--cd\uFF61tld",
        "ns1.example.tld..",
        "ns1.example.tld\u3002."
      })
  void testFailure_invalidHostName(String invalidName) {
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommandForced("--allow_missing", "--hosts=" + invalidName));
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @CsvSource({"--domains,example.unmanaged", "--hosts,ns1.example.unmanaged"})
  void testFailure_unmanagedTld(String flag, String name) {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", flag + "=" + name));
    assertThat(thrown).hasMessageThat().contains("not under a recognized TLD: " + name);
    assertNoDnsRequests();
  }

  @ParameterizedTest
  @ValueSource(strings = {"--domains", "--hosts"})
  void testFailure_multipartTldItself(String flag) {
    createTld("co.tld");
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", flag + "=co.tld"));
    assertThat(thrown).hasMessageThat().isEqualTo("Cannot refresh DNS for a TLD itself: co.tld");
    assertNoDnsRequests();
  }

  @Test
  void testFailure_subdomainPassedAsDomain() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--domains=ns1.example.tld"));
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
        assertThrows(
            IllegalArgumentException.class,
            () -> runCommandForced("--allow_missing", "--hosts=" + hostName));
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
    Domain domain = persistPublishedDomain("example.tld");
    persistActiveSubordinateHost("ns1.example.tld", domain);
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommandForced("--domains=example.tld,bad.unmanaged", "--hosts=ns1.example.tld"));
    assertNoDnsRequests();
  }

  @Test
  void testFailure_validDomainWithInvalidHost_enqueuesNothing() {
    persistPublishedDomain("example.tld");
    assertThrows(
        IllegalArgumentException.class,
        () -> runCommandForced("--domains=example.tld", "--hosts=ns1.example.unmanaged"));
    assertNoDnsRequests();
  }
}
