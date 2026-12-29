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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.collect.ImmutableSortedSet.toImmutableSortedSet;
import static google.registry.model.eppcommon.StatusValue.PENDING_DELETE;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_RENEW_PROHIBITED;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_READ_COMMITTED;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_SERIALIZABLE;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Ordering;
import com.google.common.collect.Sets;
import com.google.common.flogger.FluentLogger;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.tld.RegistryLockDao;
import google.registry.persistence.VKey;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Two-phase command to reconcile {@link DomainAdminServerStatus} and optionally close legacy
 * superuser {@link RegistryLock} rows against current {@link Domain} server statuses.
 *
 * <p>Phase 1 scans candidate {@code repoId}s under {@code READ COMMITTED} isolation via the
 * tool-credentialed {@code tm()} so full-table scans do not contend with live {@code SERIALIZABLE}
 * traffic. Phase 2 reloads all three tables per {@code repoId} in a short {@code SERIALIZABLE}
 * {@code tm()} transaction and reconciles idempotently.
 */
@Parameters(
    separators = " =",
    commandDescription =
        "Backfill DomainAdminServerStatus from Domain server statuses and optionally close legacy"
            + " superuser RegistryLocks.")
public final class BackfillDomainAdminServerStatusCommand extends ConfirmingCommand {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  static final String BACKFILL_ACTOR = "SYSTEM";
  static final String BACKFILL_REASON = "BACKFILL";

  private static final int PREVIEW_BATCH_SIZE = 1000;

  private static final ImmutableSet<StatusValue> DISALLOWED_CUSTOMER_LOCK_STATUSES =
      ImmutableSet.of(SERVER_HOLD, SERVER_RENEW_PROHIBITED);

  private static final String CANDIDATE_DOMAINS_NATIVE_SQL =
      """
      SELECT repo_id FROM "Domain"
      WHERE deletion_time > :now
        AND statuses && ARRAY[
          'SERVER_DELETE_PROHIBITED',
          'SERVER_HOLD',
          'SERVER_RENEW_PROHIBITED',
          'SERVER_TRANSFER_PROHIBITED',
          'SERVER_UPDATE_PROHIBITED'
      ]
      """;

  @Parameter(
      names = "--dry_run",
      description = "Scan and report planned changes without modifying the database.")
  boolean dryRun;

  @Parameter(
      names = "--close_superuser_locks",
      description =
          "Close verified open superuser RegistryLock rows and delete expired unverified superuser"
              + " lock requests. Defaults to false so shadow-phase runs preserve superuser"
              + " RegistryLock rows for rollback safety and Console UI parity.")
  boolean closeSuperuserLocks = false;

  private ImmutableSortedSet<String> candidateRepoIds = ImmutableSortedSet.of();
  private ReconciliationCounters previewCounters = new ReconciliationCounters();

  sealed interface ReconciliationPlan {
    record PruneDeleted(int rowsToDelete, int suLocksToClose) implements ReconciliationPlan {}

    record SkipPendingDelete() implements ReconciliationPlan {}

    record ClearAndCloseOrphanedSuLocks(
        ImmutableSet<StatusValue> statusesToDelete, int suLocksToClose)
        implements ReconciliationPlan {}

    record PreserveCustomerLock(ImmutableSet<StatusValue> statusesToDelete, int suLocksToClose)
        implements ReconciliationPlan {}

    record UpsertAdminStatuses(
        ImmutableSet<StatusValue> statusesToUpsert,
        ImmutableSet<StatusValue> statusesToDelete,
        int suLocksToClose)
        implements ReconciliationPlan {}
  }

  private record CandidateScanResult(
      ImmutableSortedSet<String> candidateRepoIds, ReconciliationCounters previewCounters) {}

  private record ReconciliationOutcome(
      boolean modified,
      int rowsUpserted,
      int rowsDeleted,
      int suLocksClosed,
      boolean customerLockPreserved,
      boolean skippedPendingDelete,
      boolean unchanged) {}

  private static final class ReconciliationCounters {
    int domainsScanned;
    int domainsModified;
    int rowsUpserted;
    int rowsDeleted;
    int suLocksClosed;
    int customerLocksPreserved;
    int skippedPendingDelete;
    int unchanged;
    int failed;

    String formatSummary(String prefix) {
      return String.format(
          "%s: scanned=%d, modified=%d, rowsUpserted=%d, rowsDeleted=%d, suLocksClosed=%d,"
              + " customerLocksPreserved=%d, skippedPendingDelete=%d, unchanged=%d, failed=%d",
          prefix,
          domainsScanned,
          domainsModified,
          rowsUpserted,
          rowsDeleted,
          suLocksClosed,
          customerLocksPreserved,
          skippedPendingDelete,
          unchanged,
          failed);
    }
  }

  @Override
  protected void init() {
    CandidateScanResult scanResult =
        tm().transact(TRANSACTION_READ_COMMITTED, this::scanCandidates);
    candidateRepoIds = scanResult.candidateRepoIds();
    previewCounters = scanResult.previewCounters();
  }

  @Override
  protected String prompt() {
    return previewCounters.formatSummary(dryRun ? "Dry-run plan" : "Planned reconciliation");
  }

  @Override
  protected boolean dontRunCommand() {
    return dryRun || candidateRepoIds.isEmpty();
  }

  @Override
  protected String execute() {
    ReconciliationCounters counters = new ReconciliationCounters();
    for (String repoId : candidateRepoIds) {
      counters.domainsScanned++;
      try {
        ReconciliationOutcome outcome =
            tm().transact(TRANSACTION_SERIALIZABLE, () -> reconcileRepoIdInTx(repoId));
        if (outcome.modified()) {
          counters.domainsModified++;
        }
        counters.rowsUpserted += outcome.rowsUpserted();
        counters.rowsDeleted += outcome.rowsDeleted();
        counters.suLocksClosed += outcome.suLocksClosed();
        if (outcome.customerLockPreserved()) {
          counters.customerLocksPreserved++;
        }
        if (outcome.skippedPendingDelete()) {
          counters.skippedPendingDelete++;
        }
        if (outcome.unchanged()) {
          counters.unchanged++;
        }
      } catch (RuntimeException e) {
        counters.failed++;
        logger.atSevere().withCause(e).log(
            "Failed to reconcile DomainAdminServerStatus for repoId %s.", repoId);
      }
    }
    return counters.formatSummary("Reconciliation complete");
  }

  @SuppressWarnings("unchecked")
  private CandidateScanResult scanCandidates() {
    Instant now = tm().getTxTime();
    List<String> domainRepoIdsWithServerStatus =
        tm().getEntityManager()
            .createNativeQuery(CANDIDATE_DOMAINS_NATIVE_SQL)
            .setParameter("now", now)
            .getResultList();
    ImmutableListMultimap<String, DomainAdminServerStatus> adminRowsByRepoId =
        Multimaps.index(
            tm().query("SELECT s FROM DomainAdminServerStatus s", DomainAdminServerStatus.class)
                .getResultList(),
            DomainAdminServerStatus::getDomainRepoId);
    ImmutableListMultimap<String, RegistryLock> openLocksByRepoId =
        Multimaps.index(
            tm().query(
                    "SELECT l FROM RegistryLock l WHERE l.unlockCompletionTime IS NULL",
                    RegistryLock.class)
                .getResultList(),
            RegistryLock::getRepoId);

    ImmutableSortedSet<String> candidates =
        ImmutableSortedSet.<String>naturalOrder()
            .addAll(domainRepoIdsWithServerStatus)
            .addAll(adminRowsByRepoId.keySet())
            .addAll(openLocksByRepoId.keySet())
            .build();

    ReconciliationCounters preview = new ReconciliationCounters();
    if (candidates.isEmpty()) {
      return new CandidateScanResult(candidates, preview);
    }

    for (List<String> batch : Iterables.partition(candidates, PREVIEW_BATCH_SIZE)) {
      ImmutableList<VKey<Domain>> domainKeys =
          batch.stream()
              .map(repoId -> VKey.create(Domain.class, repoId))
              .collect(toImmutableList());
      ImmutableMap<VKey<? extends Domain>, Domain> domainsByKey =
          tm().loadByKeysIfPresent(domainKeys);
      for (String repoId : batch) {
        preview.domainsScanned++;
        Optional<Domain> maybeDomain =
            Optional.ofNullable(domainsByKey.get(VKey.create(Domain.class, repoId)))
                .map(d -> d.cloneProjectedAtTime(now));
        ImmutableSet<StatusValue> existingAdminStatuses =
            adminRowsByRepoId.get(repoId).stream()
                .map(DomainAdminServerStatus::getStatus)
                .collect(toImmutableSet());
        ImmutableList<RegistryLock> openLocks = openLocksByRepoId.get(repoId);
        recordPlanInCounters(
            classifyPlan(maybeDomain, existingAdminStatuses, openLocks, now, closeSuperuserLocks),
            preview);
      }
      tm().getEntityManager().clear();
    }
    return new CandidateScanResult(candidates, preview);
  }

  private ReconciliationOutcome reconcileRepoIdInTx(String repoId) {
    Instant now = tm().getTxTime();
    Optional<Domain> maybeDomain =
        tm().loadByKeyIfPresent(VKey.create(Domain.class, repoId))
            .map(d -> d.cloneProjectedAtTime(now));
    ImmutableSet<StatusValue> existingAdminStatuses =
        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(repoId);
    ImmutableList<RegistryLock> openLocks = RegistryLockDao.getOpenLocksByRepoId(repoId);

    ReconciliationPlan plan =
        classifyPlan(maybeDomain, existingAdminStatuses, openLocks, now, closeSuperuserLocks);
    return switch (plan) {
      case ReconciliationPlan.PruneDeleted(int rowsToDelete, int suLocksToClose) -> {
        int deleted =
            rowsToDelete > 0 ? DomainAdminServerStatusDao.deleteByDomainRepoId(repoId) : 0;
        int closed =
            suLocksToClose > 0 ? RegistryLockDao.closeOpenSuperuserLocksForRepoId(repoId, now) : 0;
        boolean modified = deleted > 0 || closed > 0;
        yield new ReconciliationOutcome(modified, 0, deleted, closed, false, false, !modified);
      }
      case ReconciliationPlan.SkipPendingDelete() ->
          new ReconciliationOutcome(false, 0, 0, 0, false, true, false);
      case ReconciliationPlan.ClearAndCloseOrphanedSuLocks(
              ImmutableSet<StatusValue> statusesToDelete,
              int suLocksToClose) -> {
        int deleted =
            statusesToDelete.isEmpty()
                ? 0
                : DomainAdminServerStatusDao.deleteByDomainRepoIdAndStatuses(
                    repoId, statusesToDelete);
        int closed =
            suLocksToClose > 0 ? RegistryLockDao.closeOpenSuperuserLocksForRepoId(repoId, now) : 0;
        boolean modified = deleted > 0 || closed > 0;
        yield new ReconciliationOutcome(modified, 0, deleted, closed, false, false, !modified);
      }
      case ReconciliationPlan.PreserveCustomerLock(
              ImmutableSet<StatusValue> statusesToDelete,
              int suLocksToClose) -> {
        int deleted =
            statusesToDelete.isEmpty()
                ? 0
                : DomainAdminServerStatusDao.deleteByDomainRepoIdAndStatuses(
                    repoId, statusesToDelete);
        int closed =
            suLocksToClose > 0 ? RegistryLockDao.closeOpenSuperuserLocksForRepoId(repoId, now) : 0;
        boolean modified = deleted > 0 || closed > 0;
        yield new ReconciliationOutcome(modified, 0, deleted, closed, true, false, !modified);
      }
      case ReconciliationPlan.UpsertAdminStatuses(
              ImmutableSet<StatusValue> statusesToUpsert,
              ImmutableSet<StatusValue> statusesToDelete,
              int suLocksToClose) -> {
        if (!statusesToUpsert.isEmpty()) {
          DomainAdminServerStatusDao.saveAll(
              statusesToUpsert.stream()
                  .map(
                      status ->
                          DomainAdminServerStatus.create(
                              repoId, status, BACKFILL_ACTOR, now, BACKFILL_REASON))
                  .collect(toImmutableList()));
        }
        int deleted =
            statusesToDelete.isEmpty()
                ? 0
                : DomainAdminServerStatusDao.deleteByDomainRepoIdAndStatuses(
                    repoId, statusesToDelete);
        int closed =
            suLocksToClose > 0 ? RegistryLockDao.closeOpenSuperuserLocksForRepoId(repoId, now) : 0;
        boolean modified = !statusesToUpsert.isEmpty() || deleted > 0 || closed > 0;
        yield new ReconciliationOutcome(
            modified, statusesToUpsert.size(), deleted, closed, false, false, !modified);
      }
    };
  }

  private static void recordPlanInCounters(
      ReconciliationPlan plan, ReconciliationCounters counters) {
    switch (plan) {
      case ReconciliationPlan.PruneDeleted(int rowsToDelete, int suLocksToClose) -> {
        if (rowsToDelete > 0 || suLocksToClose > 0) {
          counters.domainsModified++;
          counters.rowsDeleted += rowsToDelete;
          counters.suLocksClosed += suLocksToClose;
        } else {
          counters.unchanged++;
        }
      }
      case ReconciliationPlan.SkipPendingDelete() -> counters.skippedPendingDelete++;
      case ReconciliationPlan.ClearAndCloseOrphanedSuLocks(
              ImmutableSet<StatusValue> statusesToDelete,
              int suLocksToClose) -> {
        if (!statusesToDelete.isEmpty() || suLocksToClose > 0) {
          counters.domainsModified++;
          counters.rowsDeleted += statusesToDelete.size();
          counters.suLocksClosed += suLocksToClose;
        } else {
          counters.unchanged++;
        }
      }
      case ReconciliationPlan.PreserveCustomerLock(
              ImmutableSet<StatusValue> statusesToDelete,
              int suLocksToClose) -> {
        counters.customerLocksPreserved++;
        if (!statusesToDelete.isEmpty() || suLocksToClose > 0) {
          counters.domainsModified++;
          counters.rowsDeleted += statusesToDelete.size();
          counters.suLocksClosed += suLocksToClose;
        } else {
          counters.unchanged++;
        }
      }
      case ReconciliationPlan.UpsertAdminStatuses(
              ImmutableSet<StatusValue> statusesToUpsert,
              ImmutableSet<StatusValue> statusesToDelete,
              int suLocksToClose) -> {
        if (!statusesToUpsert.isEmpty() || !statusesToDelete.isEmpty() || suLocksToClose > 0) {
          counters.domainsModified++;
          counters.rowsUpserted += statusesToUpsert.size();
          counters.rowsDeleted += statusesToDelete.size();
          counters.suLocksClosed += suLocksToClose;
        } else {
          counters.unchanged++;
        }
      }
    }
  }

  static ReconciliationPlan classifyPlan(
      Optional<Domain> maybeDomain,
      ImmutableSet<StatusValue> existingAdminStatuses,
      ImmutableList<RegistryLock> openLocks,
      Instant now,
      boolean closeSuperuserLocks) {
    int closableSuLockCount =
        closeSuperuserLocks
            ? (int)
                openLocks.stream()
                    .filter(
                        lock ->
                            lock.isSuperuser()
                                && (lock.getLockCompletionTime().isPresent()
                                    || lock.isLockRequestExpired(now)))
                    .count()
            : 0;
    if (maybeDomain.isEmpty() || !maybeDomain.get().getDeletionTime().isAfter(now)) {
      return new ReconciliationPlan.PruneDeleted(existingAdminStatuses.size(), closableSuLockCount);
    }

    Domain domain = maybeDomain.get();
    ImmutableSet<StatusValue> statuses = domain.getStatusValues();
    if (statuses.contains(PENDING_DELETE)) {
      return new ReconciliationPlan.SkipPendingDelete();
    }

    ImmutableSet<StatusValue> serverStatuses =
        statuses.stream().filter(StatusValue::isServerSettable).collect(toImmutableSet());
    if (serverStatuses.isEmpty()) {
      return new ReconciliationPlan.ClearAndCloseOrphanedSuLocks(
          existingAdminStatuses, closableSuLockCount);
    }

    boolean hasActiveSuLock =
        openLocks.stream().anyMatch(lock -> lock.isSuperuser() && lock.isLocked());
    boolean hasActiveNonSuLock =
        openLocks.stream()
            .anyMatch(
                lock ->
                    !lock.isSuperuser()
                        && lock.isLocked()
                        && lock.getRegistrarId().equals(domain.getCurrentSponsorRegistrarId()));
    boolean hasDisallowedCustomerLockStatuses =
        !Sets.intersection(serverStatuses, DISALLOWED_CUSTOMER_LOCK_STATUSES).isEmpty();
    boolean isCustomerOwnedLockLayer =
        hasActiveNonSuLock
            && !hasActiveSuLock
            && serverStatuses.containsAll(REGISTRY_LOCK_STATUSES)
            && Sets.intersection(existingAdminStatuses, REGISTRY_LOCK_STATUSES).isEmpty()
            && (hasDisallowedCustomerLockStatuses || domain.getAutorenewEndTime().isEmpty());
    if (isCustomerOwnedLockLayer
        && !hasDisallowedCustomerLockStatuses
        && serverStatuses.equals(REGISTRY_LOCK_STATUSES)) {
      ImmutableSortedSet<StatusValue> staleStatusesToDelete =
          Sets.difference(existingAdminStatuses, serverStatuses).stream()
              .collect(toImmutableSortedSet(Ordering.natural()));
      return new ReconciliationPlan.PreserveCustomerLock(
          staleStatusesToDelete, closableSuLockCount);
    }

    ImmutableSet<StatusValue> expectedAdminStatuses =
        isCustomerOwnedLockLayer
            ? Sets.difference(serverStatuses, REGISTRY_LOCK_STATUSES).immutableCopy()
            : serverStatuses;
    ImmutableSortedSet<StatusValue> statusesToUpsert =
        Sets.difference(expectedAdminStatuses, existingAdminStatuses).stream()
            .collect(toImmutableSortedSet(Ordering.natural()));
    ImmutableSortedSet<StatusValue> statusesToDelete =
        Sets.difference(existingAdminStatuses, expectedAdminStatuses).stream()
            .collect(toImmutableSortedSet(Ordering.natural()));
    return new ReconciliationPlan.UpsertAdminStatuses(
        statusesToUpsert, statusesToDelete, closableSuLockCount);
  }
}
