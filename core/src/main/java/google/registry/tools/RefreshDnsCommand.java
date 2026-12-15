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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.collect.ImmutableSortedSet.toImmutableSortedSet;
import static com.google.common.collect.Iterables.partition;
import static google.registry.dns.DnsUtils.requestDomainDnsRefresh;
import static google.registry.dns.DnsUtils.requestHostDnsRefresh;
import static google.registry.flows.host.HostFlowUtils.validateHostName;
import static google.registry.model.domain.DomainBase.DNS_PUBLISHING_PROHIBITED_STATUSES;
import static google.registry.model.tld.Tlds.getTlds;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_REPEATABLE_READ;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.util.CollectionUtils.nullToEmpty;
import static google.registry.util.DomainNameUtils.ALLOWED_CHARS;
import static google.registry.util.DomainNameUtils.canonicalizeAndValidateHostname;
import static google.registry.util.DomainNameUtils.canonicalizeHostname;
import static google.registry.util.DomainNameUtils.getSecondLevelDomain;
import static google.registry.util.DomainNameUtils.isUnder;
import static java.util.Comparator.comparing;
import static java.util.Comparator.naturalOrder;
import static java.util.function.Function.identity;
import static java.util.function.Predicate.not;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Lists;
import com.google.common.collect.Streams;
import com.google.common.net.InternetDomainName;
import google.registry.dns.DnsUtils.TargetType;
import google.registry.flows.EppException;
import google.registry.model.ForeignKeyUtils;
import google.registry.model.common.DnsRefreshRequest;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.host.Host;
import google.registry.model.tld.Tlds;
import google.registry.util.Idn;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Command to enqueue {@link DnsRefreshRequest} rows for one or more domains and/or subordinate
 * hosts under managed TLDs.
 *
 * <p>Names are canonicalized (lowercased, converted to punycode, single trailing dot stripped),
 * deduplicated, and validated against a freshly loaded snapshot of managed TLDs, expected label
 * depth, and multi-part TLD ancestry. Non-publishing active domains (e.g., held, inactive, or
 * pending-delete) and soft-deleted names are accepted and flagged in the confirmation prompt; names
 * with no database row at all (including hosts whose superordinate domain has no row) require
 * {@code --allow_missing} so typos or unmanaged static zone records are not deleted accidentally.
 * Non-subordinate hosts (active or soft-deleted) are rejected.
 *
 * <p>Whether refreshing a deleted, absent, or unlinked host removes stale or orphaned glue depends
 * on the configured {@code DnsWriter}. Both in-repo writers delegate {@code publishHost} to the
 * superordinate domain: {@code CloudDnsWriter} only removes glue still referenced by the
 * superordinate domain's live {@code NS} RRset, and {@code DnsUpdateWriter} only deletes the host
 * when its superordinate domain is not deleted or absent (even though {@code
 * PublishDnsUpdatesAction} still records the publish as successful).
 *
 * <p>Each invocation is capped at {@value #MAX_TARGETS} total targets, {@value
 * #MAX_HOSTS_PER_DOMAIN} hosts per second-level domain, and {@value
 * #MAX_ENCODED_NAME_BYTES_PER_TLD} encoded name bytes per TLD, and enqueued in {@code
 * TRANSACTION_REPEATABLE_READ} batches of up to {@value #BATCH_SIZE}. These caps are per-invocation
 * only; operators splitting larger lists should wait for {@code readDnsRefreshRequests} to drain
 * between runs. Invocations fitting in a single batch commit atomically with no delay; additional
 * batches commit separately and are spaced one minute apart to avoid starving live EPP DNS updates.
 * TLDs with DNS publishing paused are flagged in the prompt and capped at {@value #BATCH_SIZE}
 * targets per invocation because smeared batches coalesce on unpause.
 */
@Parameters(
    separators = " =",
    commandDescription = "Enqueue DNS refresh requests for domains and/or hosts.")
final class RefreshDnsCommand extends ConfirmingCommand {

  // Matches RefreshDnsForAllDomainsAction.DEFAULT_BATCH_SIZE. Because DnsRefreshRequest uses
  // GenerationType.IDENTITY, Hibernate issues one synchronous INSERT per row, so keeping each
  // transaction at 250 rows bounds transaction duration and IN (:fks) lookup size.
  static final int BATCH_SIZE = 250;

  // Matches RefreshDnsOnHostRenameAction.DNS_REFRESH_BATCH_SIZE. Larger bulk refreshes should use
  // RefreshDnsForAllDomainsAction (/_dr/task/refreshDnsForAllDomains) instead of this CLI command.
  static final int MAX_TARGETS = 1000;

  // Matches RegistryConfig's dnsTldUpdateBatchSize (100). ReadDnsRefreshRequestsAction hashes all
  // hosts sharing a second-level domain into one lock bucket and joins them into one Cloud Tasks
  // POST body. This cap is per-invocation only; back-to-back invocations can still coalesce until
  // ReadDnsRefreshRequestsAction drains or partitions buckets.
  static final int MAX_HOSTS_PER_DOMAIN = 100;

  // Worst-case encoded separator length per target (",", percent-encoded as "%2C").
  private static final int ENCODED_SEPARATOR_BYTES = 3;

  // Per-invocation cap on total encoded target name bytes for a single TLD (250 max-length
  // 253-char names * 256 bytes = 64,000), leaving ~38 KiB of headroom below Cloud Tasks' 100 KiB
  // (102,400-byte) task limit for headers, other parameters, and concurrent EPP traffic even if
  // every batch for the TLD coalesces into one ReadDnsRefreshRequestsAction lock bucket (e.g., on
  // a paused TLD or lagging cron). Per-invocation only; does not bound back-to-back invocations.
  static final int MAX_ENCODED_NAME_BYTES_PER_TLD = 64_000;

  // Spaces multi-batch runs across separate 1-minute readDnsRefreshRequests cron ticks (~4.2 QPS,
  // below RefreshDnsForAllDomainsAction's 7 QPS default) to avoid head-of-line blocking live EPP
  // updates or coalescing multiple batches into one publish task.
  static final Duration BATCH_SMEAR_INTERVAL = Duration.ofMinutes(1);

  private static final Joiner COMMA_JOINER = Joiner.on(", ");

  private enum ResourceStatus {
    ACTIVE,
    ACTIVE_UNPUBLISHED,
    DELETED,
    ABSENT
  }

  private record RefreshTarget(
      TargetType type, String name, String tld, String secondLevelDomain) {}

  private record DomainSummary(Instant deletionTime, ImmutableSet<StatusValue> statuses) {}

  private record TargetClassification(
      ImmutableMap<String, ResourceStatus> domainStatuses,
      ImmutableMap<String, ResourceStatus> hostStatuses,
      ImmutableSortedSet<String> pausedTlds) {}

  private record TldSnapshot(
      ImmutableSet<String> tlds, ImmutableSet<InternetDomainName> multipartTlds) {

    static TldSnapshot loadFresh() {
      // Clear the static memoized cache so long-lived `nomulus shell` sessions and post-prompt
      // execute() calls see TLD additions/deletions immediately.
      Tlds.resetCache();
      ImmutableSet<String> tlds = getTlds();
      ImmutableSet<InternetDomainName> multipartTlds =
          tlds.stream()
              .filter(tld -> tld.contains("."))
              .map(InternetDomainName::from)
              .collect(toImmutableSet());
      return new TldSnapshot(tlds, multipartTlds);
    }

    InternetDomainName findTldOrThrow(InternetDomainName name) {
      InternetDomainName candidate = name;
      while (candidate.hasParent()) {
        candidate = candidate.parent();
        if (tlds.contains(candidate.toString())) {
          return candidate;
        }
      }
      throw new IllegalArgumentException("Domain name is not under a recognized TLD: " + name);
    }
  }

  @Nullable
  @Parameter(
      names = "--domains",
      description = "Comma-delimited list of fully qualified domain names to refresh.")
  private List<String> domains;

  @Nullable
  @Parameter(
      names = "--hosts",
      description =
          "Comma-delimited list of fully qualified subordinate host names to refresh. Orphaned"
              + " glue removal for deleted, absent, or unlinked hosts depends on the configured"
              + " DnsWriter (CloudDnsWriter only removes glue still in the superordinate domain's"
              + " live NS RRset; DnsUpdateWriter only deletes the host while its superordinate"
              + " domain is not deleted or absent).")
  private List<String> hosts;

  @Parameter(
      names = "--allow_missing",
      description =
          "Allow refreshing domains or hosts with no record in the database (e.g., purged names),"
              + " or hosts whose superordinate domain has no record. Soft-deleted names are allowed"
              + " without this flag. DNS writers delete all existing RRsets for absent domains.")
  private boolean allowMissing;

  private ImmutableSortedSet<RefreshTarget> domainTargets = ImmutableSortedSet.of();
  private ImmutableSortedSet<RefreshTarget> hostTargets = ImmutableSortedSet.of();
  private TargetClassification classification =
      new TargetClassification(ImmutableMap.of(), ImmutableMap.of(), ImmutableSortedSet.of());

  @Override
  protected void init() {
    ImmutableSet<String> rawDomains = trimNonEmpty(domains);
    ImmutableSet<String> rawHosts = trimNonEmpty(hosts);
    checkArgument(
        !rawDomains.isEmpty() || !rawHosts.isEmpty(),
        "Must specify at least one domain (--domains) or host (--hosts)");

    // Run TLD loading, HostFlowUtils.validateHostName (which can fall back to Tlds.findTldForName
    // via reTransact when caching is disabled or expires), and classification in one
    // REPEATABLE_READ snapshot so all checks stay consistent and never open per-host SERIALIZABLE
    // transactions.
    tm().transact(
            TRANSACTION_REPEATABLE_READ,
            () -> {
              TldSnapshot tldSnapshot = TldSnapshot.loadFresh();
              domainTargets = canonicalizeAndValidate(rawDomains, TargetType.DOMAIN, tldSnapshot);
              hostTargets = canonicalizeAndValidate(rawHosts, TargetType.HOST, tldSnapshot);
              // Enforce size caps before calling validateHostName or querying Domain/Host rows.
              verifyInvocationLimits(domainTargets, hostTargets);
              for (RefreshTarget host : hostTargets) {
                validateHostSyntax(host.name());
              }
              classification =
                  classifyAndVerifyTargets(domainTargets, hostTargets, tm().getTxTime());
              verifyPausedTldLimits(domainTargets, hostTargets, classification.pausedTlds());
            });
  }

  @Override
  protected String prompt() {
    int totalTargets = domainTargets.size() + hostTargets.size();
    StringBuilder message =
        new StringBuilder(
            String.format(
                "Enqueue DNS refresh requests for %d domain(s) and %d host(s)?",
                domainTargets.size(), hostTargets.size()));
    int numBatches = Math.ceilDiv(totalTargets, BATCH_SIZE);
    if (numBatches > 1) {
      message.append(
          String.format(
              "\nRequests will be enqueued in %d batches of up to %d, spaced %d minute(s) apart"
                  + " (each batch commits in its own transaction).",
              numBatches, BATCH_SIZE, BATCH_SMEAR_INTERVAL.toMinutes()));
    }

    ImmutableList<String> activeDomains =
        namesWithStatus(domainTargets, classification.domainStatuses(), ResourceStatus.ACTIVE);
    ImmutableList<String> unpublishedDomains =
        namesWithStatus(
            domainTargets, classification.domainStatuses(), ResourceStatus.ACTIVE_UNPUBLISHED);
    ImmutableList<String> deletedDomains =
        namesWithStatus(domainTargets, classification.domainStatuses(), ResourceStatus.DELETED);
    ImmutableList<String> absentDomains =
        namesWithStatus(domainTargets, classification.domainStatuses(), ResourceStatus.ABSENT);
    appendGroup(message, "Domains (active)", activeDomains);
    appendGroup(message, "Domains (active, non-publishing)", unpublishedDomains);
    appendGroup(message, "Domains (soft-deleted)", deletedDomains);
    appendGroup(message, "Domains (absent)", absentDomains);

    ImmutableList<String> activeHosts =
        namesWithStatus(hostTargets, classification.hostStatuses(), ResourceStatus.ACTIVE);
    ImmutableList<String> deletedHosts =
        namesWithStatus(hostTargets, classification.hostStatuses(), ResourceStatus.DELETED);
    ImmutableList<String> absentHosts =
        namesWithStatus(hostTargets, classification.hostStatuses(), ResourceStatus.ABSENT);
    appendGroup(message, "Hosts (active)", activeHosts);
    appendGroup(message, "Hosts (soft-deleted)", deletedHosts);
    appendGroup(message, "Hosts (absent)", absentHosts);

    ImmutableList<String> hostsWithUnpublishedParent =
        hostsWithParentStatus(
            hostTargets, classification.domainStatuses(), ResourceStatus.ACTIVE_UNPUBLISHED);
    ImmutableList<String> hostsWithDeletedParent =
        hostsWithParentStatus(hostTargets, classification.domainStatuses(), ResourceStatus.DELETED);
    ImmutableList<String> hostsWithAbsentParent =
        hostsWithParentStatus(hostTargets, classification.domainStatuses(), ResourceStatus.ABSENT);
    appendGroup(
        message, "Hosts with non-publishing superordinate domain", hostsWithUnpublishedParent);
    appendGroup(message, "Hosts with soft-deleted superordinate domain", hostsWithDeletedParent);
    appendGroup(message, "Hosts with absent superordinate domain", hostsWithAbsentParent);

    if (!classification.pausedTlds().isEmpty()) {
      message.append(
          String.format(
              "\nWARNING: DNS publishing is currently paused for TLD(s): %s. Queued requests will"
                  + " wait until DNS is unpaused, and smeared batches or repeated invocations will"
                  + " coalesce on unpause.",
              COMMA_JOINER.join(classification.pausedTlds())));
    }
    boolean hasNonPublishingParent =
        !hostsWithUnpublishedParent.isEmpty()
            || !hostsWithDeletedParent.isEmpty()
            || !hostsWithAbsentParent.isEmpty();
    if (!unpublishedDomains.isEmpty()
        || !deletedDomains.isEmpty()
        || !absentDomains.isEmpty()
        || hasNonPublishingParent) {
      message.append(
          "\nWARNING: Refreshing a non-publishing (held, inactive, or pending-delete),"
              + " soft-deleted, or absent domain (including the superordinate domain of a --hosts"
              + " entry) instructs DNS writers to delete all existing RRsets at that domain name"
              + " (and, in CloudDnsWriter, any in-bailiwick hosts listed in its live NS RRset; in"
              + " DnsUpdateWriter, all subordinate hosts of a non-publishing active domain).");
    }
    if (!deletedHosts.isEmpty() || !absentHosts.isEmpty() || hasNonPublishingParent) {
      message.append(
          "\nWARNING: Orphaned glue removal depends on the configured DnsWriter. CloudDnsWriter"
              + " only removes glue still referenced by the superordinate domain's live NS RRset,"
              + " and DnsUpdateWriter only deletes the host while its superordinate domain is not"
              + " deleted or absent; verify or remove any remaining orphaned glue separately.");
    }
    return message.toString();
  }

  @Override
  protected String execute() {
    ImmutableList<RefreshTarget> allTargets =
        Streams.concat(domainTargets.stream(), hostTargets.stream()).collect(toImmutableList());
    List<List<RefreshTarget>> batches = Lists.partition(allTargets, BATCH_SIZE);
    int enqueuedDomains = 0;
    int enqueuedHosts = 0;

    for (int batchIndex = 0; batchIndex < batches.size(); batchIndex++) {
      List<RefreshTarget> batch = batches.get(batchIndex);
      // Re-validate every target inside the first batch's transaction so a change made while
      // waiting at the confirmation prompt aborts before any batch commits; subsequent batches
      // re-validate their own slice against their transaction's snapshot.
      List<RefreshTarget> targetsToValidate = batchIndex == 0 ? allTargets : batch;
      Duration delay = BATCH_SMEAR_INTERVAL.multipliedBy(batchIndex);
      ImmutableList<String> batchDomains =
          batch.stream()
              .filter(target -> target.type() == TargetType.DOMAIN)
              .map(RefreshTarget::name)
              .collect(toImmutableList());
      ImmutableList<String> batchHosts =
          batch.stream()
              .filter(target -> target.type() == TargetType.HOST)
              .map(RefreshTarget::name)
              .collect(toImmutableList());
      try {
        tm().transact(
                TRANSACTION_REPEATABLE_READ,
                () -> {
                  TldSnapshot tldSnapshot = TldSnapshot.loadFresh();
                  for (RefreshTarget target : targetsToValidate) {
                    RefreshTarget revalidated =
                        validateAgainstTlds(
                            InternetDomainName.from(target.name()), target.type(), tldSnapshot);
                    checkState(
                        revalidated.tld().equals(target.tld()),
                        "Resolved TLD for %s changed from %s to %s since confirmation; aborting",
                        target.name(),
                        target.tld(),
                        revalidated.tld());
                  }
                  ImmutableList<RefreshTarget> domainsToVerify =
                      targetsToValidate.stream()
                          .filter(target -> target.type() == TargetType.DOMAIN)
                          .collect(toImmutableList());
                  ImmutableList<RefreshTarget> hostsToVerify =
                      targetsToValidate.stream()
                          .filter(target -> target.type() == TargetType.HOST)
                          .collect(toImmutableList());
                  TargetClassification current =
                      classifyAndVerifyTargets(domainsToVerify, hostsToVerify, tm().getTxTime());
                  verifyNoStatusDrift(
                      "domain", classification.domainStatuses(), current.domainStatuses());
                  verifyNoStatusDrift(
                      "host", classification.hostStatuses(), current.hostStatuses());
                  verifyNoPauseDrift(
                      tldsOf(domainsToVerify, hostsToVerify),
                      classification.pausedTlds(),
                      current.pausedTlds());
                  if (!batchDomains.isEmpty()) {
                    requestDomainDnsRefresh(batchDomains, delay);
                  }
                  if (!batchHosts.isEmpty()) {
                    requestHostDnsRefresh(batchHosts, delay);
                  }
                });
      } catch (RuntimeException e) {
        if (enqueuedDomains + enqueuedHosts > 0) {
          throw new IllegalStateException(
              String.format(
                  "Failed on batch %d/%d after enqueueing %d of %d domain(s) and %d of %d"
                      + " host(s): %s",
                  batchIndex + 1,
                  batches.size(),
                  enqueuedDomains,
                  domainTargets.size(),
                  enqueuedHosts,
                  hostTargets.size(),
                  e.getMessage()),
              e);
        }
        throw e;
      }
      enqueuedDomains += batchDomains.size();
      enqueuedHosts += batchHosts.size();
      if (batches.size() > 1) {
        printStream.printf(
            "Enqueued batch %d/%d (%d domain(s), %d host(s), delay %ds).%n",
            batchIndex + 1,
            batches.size(),
            batchDomains.size(),
            batchHosts.size(),
            delay.toSeconds());
        printStream.flush();
      }
    }
    return String.format(
        "Enqueued DNS refresh requests for %d domain(s) and %d host(s).",
        enqueuedDomains, enqueuedHosts);
  }

  private static void verifyInvocationLimits(
      ImmutableSortedSet<RefreshTarget> domainsToCheck,
      ImmutableSortedSet<RefreshTarget> hostsToCheck) {
    int totalTargets = domainsToCheck.size() + hostsToCheck.size();
    checkArgument(
        totalTargets <= MAX_TARGETS,
        "Cannot refresh more than %s total targets in one invocation (got %s); split across"
            + " invocations (waiting for readDnsRefreshRequests to drain between runs) or use"
            + " RefreshDnsForAllDomainsAction (/_dr/task/refreshDnsForAllDomains) for bulk TLD"
            + " refreshes",
        MAX_TARGETS,
        totalTargets);

    ImmutableMap<String, Long> hostCountsByDomain =
        hostsToCheck.stream()
            .collect(toImmutableMap(RefreshTarget::secondLevelDomain, target -> 1L, Long::sum));
    hostCountsByDomain.forEach(
        (sld, count) ->
            checkArgument(
                count <= MAX_HOSTS_PER_DOMAIN,
                "Cannot refresh more than %s hosts under domain %s in one invocation (got %s);"
                    + " refresh the domain with --domains, or split across invocations and wait"
                    + " for readDnsRefreshRequests to drain between runs",
                MAX_HOSTS_PER_DOMAIN,
                sld,
                count));

    ImmutableMap<String, Long> encodedBytesByTld =
        Streams.concat(domainsToCheck.stream(), hostsToCheck.stream())
            .collect(
                toImmutableMap(
                    RefreshTarget::tld,
                    target -> (long) target.name().length() + ENCODED_SEPARATOR_BYTES,
                    Long::sum));
    encodedBytesByTld.forEach(
        (tld, bytes) ->
            checkArgument(
                bytes <= MAX_ENCODED_NAME_BYTES_PER_TLD,
                "Targets for TLD %s exceed the %s-byte per-invocation encoded name limit (got %s"
                    + " bytes); split across invocations and wait for readDnsRefreshRequests to"
                    + " drain between runs so tasks stay under Cloud Tasks' size limit",
                tld,
                MAX_ENCODED_NAME_BYTES_PER_TLD,
                bytes));
  }

  private static void verifyPausedTldLimits(
      ImmutableSortedSet<RefreshTarget> domainsToCheck,
      ImmutableSortedSet<RefreshTarget> hostsToCheck,
      ImmutableSortedSet<String> pausedTlds) {
    if (pausedTlds.isEmpty()) {
      return;
    }
    ImmutableMap<String, Long> countsByTld =
        Streams.concat(domainsToCheck.stream(), hostsToCheck.stream())
            .filter(target -> pausedTlds.contains(target.tld()))
            .collect(toImmutableMap(RefreshTarget::tld, target -> 1L, Long::sum));
    countsByTld.forEach(
        (tld, count) ->
            checkArgument(
                count <= BATCH_SIZE,
                "Cannot enqueue more than %s targets for paused TLD %s in one invocation (got %s)"
                    + " because smeared batches coalesce on unpause; unpause DNS first or wait for"
                    + " readDnsRefreshRequests to drain between smaller runs",
                BATCH_SIZE,
                tld,
                count));
  }

  private static void verifyNoStatusDrift(
      String label,
      ImmutableMap<String, ResourceStatus> expected,
      ImmutableMap<String, ResourceStatus> actual) {
    actual.forEach(
        (name, currentStatus) -> {
          ResourceStatus confirmedStatus = expected.get(name);
          checkState(
              currentStatus == confirmedStatus,
              "Status of %s %s changed from %s to %s since confirmation; aborting",
              label,
              name,
              confirmedStatus,
              currentStatus);
        });
  }

  private static void verifyNoPauseDrift(
      ImmutableSortedSet<String> tlds,
      ImmutableSortedSet<String> expectedPaused,
      ImmutableSortedSet<String> actualPaused) {
    for (String tld : tlds) {
      boolean wasPaused = expectedPaused.contains(tld);
      boolean isPaused = actualPaused.contains(tld);
      checkState(
          wasPaused == isPaused,
          "DNS pause state for TLD %s changed from %s to %s since confirmation; aborting",
          tld,
          wasPaused ? "paused" : "unpaused",
          isPaused ? "paused" : "unpaused");
    }
  }

  private TargetClassification classifyAndVerifyTargets(
      Collection<RefreshTarget> domainsToCheck,
      Collection<RefreshTarget> hostsToCheck,
      Instant now) {
    tm().assertInTransaction();
    ImmutableSortedSet<String> domainNamesToLoad =
        Streams.concat(
                domainsToCheck.stream().map(RefreshTarget::name),
                hostsToCheck.stream().map(RefreshTarget::secondLevelDomain))
            .collect(toImmutableSortedSet(naturalOrder()));
    ImmutableMap<String, DomainSummary> loadedDomains = loadMostRecentDomains(domainNamesToLoad);
    ImmutableMap<String, ResourceStatus> domainStatuses =
        domainNamesToLoad.stream()
            .collect(
                toImmutableMap(
                    identity(),
                    name -> {
                      DomainSummary summary = loadedDomains.get(name);
                      return summary == null ? ResourceStatus.ABSENT : domainStatusAt(summary, now);
                    }));

    ImmutableSortedSet<String> hostNamesToLoad =
        hostsToCheck.stream()
            .map(RefreshTarget::name)
            .collect(toImmutableSortedSet(naturalOrder()));
    ImmutableMap.Builder<String, Host> loadedHostsBuilder = new ImmutableMap.Builder<>();
    for (List<String> batch : partition(hostNamesToLoad, BATCH_SIZE)) {
      loadedHostsBuilder.putAll(
          ForeignKeyUtils.loadMostRecentResourceObjects(Host.class, batch, false));
    }
    ImmutableMap<String, Host> loadedHosts = loadedHostsBuilder.build();
    ImmutableMap.Builder<String, ResourceStatus> hostStatusesBuilder = new ImmutableMap.Builder<>();
    ImmutableList.Builder<String> nonSubordinateHosts = new ImmutableList.Builder<>();
    for (String hostName : hostNamesToLoad) {
      Host host = loadedHosts.get(hostName);
      if (host == null) {
        hostStatusesBuilder.put(hostName, ResourceStatus.ABSENT);
      } else {
        // HostDeleteFlow preserves superordinateDomain on soft-delete, so a host row without one
        // (active or soft-deleted) is an external host rather than a subordinate host.
        if (!host.isSubordinate()) {
          nonSubordinateHosts.add(hostName);
        }
        hostStatusesBuilder.put(
            hostName,
            now.isBefore(host.getDeletionTime()) ? ResourceStatus.ACTIVE : ResourceStatus.DELETED);
      }
    }
    ImmutableList<String> invalidHosts = nonSubordinateHosts.build();
    checkArgument(
        invalidHosts.isEmpty(),
        "Cannot refresh DNS for non-subordinate host(s): %s",
        COMMA_JOINER.join(invalidHosts));

    ImmutableMap<String, ResourceStatus> hostStatuses = hostStatusesBuilder.build();
    if (!allowMissing) {
      ImmutableList<String> absentDomains =
          namesWithStatus(domainsToCheck, domainStatuses, ResourceStatus.ABSENT);
      ImmutableList<String> absentHosts =
          namesWithStatus(hostsToCheck, hostStatuses, ResourceStatus.ABSENT);
      ImmutableList<String> hostsWithAbsentParent =
          hostsWithParentStatus(hostsToCheck, domainStatuses, ResourceStatus.ABSENT);
      if (!absentDomains.isEmpty() || !absentHosts.isEmpty() || !hostsWithAbsentParent.isEmpty()) {
        ImmutableList.Builder<String> details = new ImmutableList.Builder<>();
        if (!absentDomains.isEmpty()) {
          details.add("domains: " + COMMA_JOINER.join(absentDomains));
        }
        if (!absentHosts.isEmpty()) {
          details.add("hosts: " + COMMA_JOINER.join(absentHosts));
        }
        if (!hostsWithAbsentParent.isEmpty()) {
          details.add(
              "hosts with absent superordinate domain: "
                  + COMMA_JOINER.join(hostsWithAbsentParent));
        }
        throw new IllegalArgumentException(
            String.format(
                "Target(s) have no record in the database (%s). Refreshing absent domains deletes"
                    + " all existing RRsets at those names; pass --allow_missing to proceed.",
                Joiner.on("; ").join(details.build())));
      }
    }
    ImmutableSortedSet<String> pausedTlds = loadPausedTlds(tldsOf(domainsToCheck, hostsToCheck));
    return new TargetClassification(domainStatuses, hostStatuses, pausedTlds);
  }

  /**
   * Loads a narrow projection of the most recent {@code Domain} row per name so we can check both
   * deletion time and DNS-publishing status without fetching {@code authInfo} or eager child
   * collections.
   */
  @SuppressWarnings("unchecked")
  private static ImmutableMap<String, DomainSummary> loadMostRecentDomains(
      ImmutableSortedSet<String> domainNames) {
    ImmutableMap.Builder<String, DomainSummary> builder = new ImmutableMap.Builder<>();
    // Iterables.partition yields zero batches for empty sets, avoiding an empty IN (:fks) clause.
    for (List<String> batch : partition(domainNames, BATCH_SIZE)) {
      tm().query(
              "SELECT domainName, deletionTime, statuses FROM Domain"
                  + " WHERE (domainName, deletionTime) IN ("
                  + "SELECT domainName, MAX(deletionTime) FROM Domain"
                  + " WHERE domainName IN (:fks) GROUP BY domainName)",
              Object[].class)
          .setParameter("fks", batch)
          .getResultStream()
          .forEach(
              row ->
                  builder.put(
                      (String) row[0],
                      new DomainSummary(
                          (Instant) row[1],
                          ImmutableSet.copyOf(nullToEmpty((Set<StatusValue>) row[2])))));
    }
    return builder.build();
  }

  /** Queries {@code dnsPaused} directly to bypass {@code Tld}'s static entity cache. */
  private static ImmutableSortedSet<String> loadPausedTlds(ImmutableSortedSet<String> tlds) {
    if (tlds.isEmpty()) {
      return ImmutableSortedSet.of();
    }
    return tm().query(
            "SELECT tldStr FROM Tld WHERE tldStr IN (:tlds) AND dnsPaused = true", String.class)
        .setParameter("tlds", tlds)
        .getResultStream()
        .collect(toImmutableSortedSet(naturalOrder()));
  }

  private static ImmutableSortedSet<String> tldsOf(
      Collection<RefreshTarget> domainsToCheck, Collection<RefreshTarget> hostsToCheck) {
    return Streams.concat(domainsToCheck.stream(), hostsToCheck.stream())
        .map(RefreshTarget::tld)
        .collect(toImmutableSortedSet(naturalOrder()));
  }

  private static ResourceStatus domainStatusAt(DomainSummary summary, Instant now) {
    if (!now.isBefore(summary.deletionTime())) {
      return ResourceStatus.DELETED;
    }
    return Collections.disjoint(summary.statuses(), DNS_PUBLISHING_PROHIBITED_STATUSES)
        ? ResourceStatus.ACTIVE
        : ResourceStatus.ACTIVE_UNPUBLISHED;
  }

  private static ImmutableList<String> namesWithStatus(
      Collection<RefreshTarget> targets,
      ImmutableMap<String, ResourceStatus> statuses,
      ResourceStatus status) {
    return targets.stream()
        .map(RefreshTarget::name)
        .filter(name -> statuses.get(name) == status)
        .collect(toImmutableList());
  }

  private static ImmutableList<String> hostsWithParentStatus(
      Collection<RefreshTarget> hosts,
      ImmutableMap<String, ResourceStatus> domainStatuses,
      ResourceStatus status) {
    return hosts.stream()
        .filter(host -> domainStatuses.get(host.secondLevelDomain()) == status)
        .map(host -> String.format("%s (%s)", host.name(), host.secondLevelDomain()))
        .collect(toImmutableList());
  }

  private static void appendGroup(
      StringBuilder message, String label, ImmutableList<String> entries) {
    if (!entries.isEmpty()) {
      message.append('\n').append(label).append(": ").append(COMMA_JOINER.join(entries));
    }
  }

  private static ImmutableSet<String> trimNonEmpty(@Nullable List<String> rawNames) {
    return nullToEmpty(rawNames).stream()
        .map(String::trim)
        .filter(not(String::isEmpty))
        .collect(toImmutableSet());
  }

  private static ImmutableSortedSet<RefreshTarget> canonicalizeAndValidate(
      ImmutableSet<String> rawNames, TargetType type, TldSnapshot tldSnapshot) {
    return rawNames.stream()
        .map(name -> canonicalizeAndValidateName(name, type, tldSnapshot))
        .collect(toImmutableSortedSet(comparing(RefreshTarget::name)));
  }

  private static RefreshTarget canonicalizeAndValidateName(
      String rawName, TargetType type, TldSnapshot tldSnapshot) {
    InternetDomainName parsed;
    if (type == TargetType.DOMAIN) {
      parsed = InternetDomainName.from(canonicalizeAndValidateHostname(rawName));
    } else {
      // HostFlowUtils allows interior underscores in host labels, unlike
      // canonicalizeAndValidateHostname, which enforces strict LDH characters for domains.
      parsed = InternetDomainName.from(canonicalizeHostname(rawName));
      checkArgument(parsed.hasParent(), "Not a valid fully qualified hostname: %s", rawName);
    }
    // DomainNameUtils.canonicalizeHostname splits on ASCII '.' before calling Idn.tldToASCII on
    // the trailing segment, which maps Unicode dot separators (U+3002, U+FF0E, U+FF61) to '.'
    // while ignoring HYPHEN_3_4. Re-check every non-final label after normalization.
    ImmutableList<String> parts = parsed.parts();
    for (int i = 0; i < parts.size() - 1; i++) {
      String label = parts.get(i);
      checkArgument(
          label.equals(Idn.toASCII(label)), "Not a valid fully qualified hostname: %s", rawName);
    }
    RefreshTarget target = validateAgainstTlds(parsed, type, tldSnapshot);
    if (type == TargetType.HOST) {
      checkArgument(
          ALLOWED_CHARS.matchesAllOf(target.secondLevelDomain()),
          "Superordinate domain %s of host %s contains invalid characters",
          target.secondLevelDomain(),
          target.name());
    }
    return target;
  }

  private static void validateHostSyntax(String canonicalHostName) {
    try {
      validateHostName(canonicalHostName);
    } catch (EppException e) {
      throw new IllegalArgumentException(
          String.format("Invalid host name %s: %s", canonicalHostName, e.getMessage()), e);
    }
  }

  private static RefreshTarget validateAgainstTlds(
      InternetDomainName parsed, TargetType type, TldSnapshot tldSnapshot) {
    String canonical = parsed.toString();
    checkArgument(
        !tldSnapshot.tlds().contains(canonical),
        "Cannot refresh DNS for a TLD itself: %s",
        canonical);
    InternetDomainName tld = tldSnapshot.findTldOrThrow(parsed);
    switch (type) {
      case DOMAIN ->
          // Guard against passing a subordinate host to --domains, which DNS writers would treat as
          // an absent domain and use to delete existing glue records at that hostname.
          checkArgument(
              parsed.parts().size() == tld.parts().size() + 1,
              "Domain name %s must be directly under TLD %s (use --hosts for subordinate hosts)",
              canonical,
              tld);
      case HOST ->
          checkArgument(
              parsed.parts().size() >= tld.parts().size() + 2,
              "Host name %s must be at least two labels under TLD %s (use --domains for domains)",
              canonical,
              tld);
    }
    String sld = getSecondLevelDomain(canonical, tld.toString());
    InternetDomainName parsedSld = InternetDomainName.from(sld);
    Optional<InternetDomainName> descendantTld =
        tldSnapshot.multipartTlds().stream()
            .filter(managedTld -> isUnder(managedTld, parsedSld))
            .findFirst();
    checkArgument(
        descendantTld.isEmpty(),
        "Cannot refresh DNS for %s because %s is an ancestor of managed TLD %s",
        canonical,
        sld,
        descendantTld.orElse(null));
    return new RefreshTarget(type, canonical, tld.toString(), sld);
  }
}
