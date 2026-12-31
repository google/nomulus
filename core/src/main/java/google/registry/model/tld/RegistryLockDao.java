// Copyright 2019 The Nomulus Authors. All Rights Reserved.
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

package google.registry.model.tld;

import static com.google.common.base.Preconditions.checkNotNull;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;

import com.google.common.collect.ImmutableList;
import google.registry.model.domain.RegistryLock;
import java.time.Instant;
import java.util.Optional;
import javax.annotation.Nullable;

/** Data access object for {@link RegistryLock}. */
public final class RegistryLockDao {

  /** Returns the {@link RegistryLock} referred to by this revision ID, or empty if none exists. */
  public static Optional<RegistryLock> getByRevisionId(long revisionId) {
    tm().assertInTransaction();
    return Optional.ofNullable(tm().getEntityManager().find(RegistryLock.class, revisionId));
  }

  /** Returns the most recent version of the {@link RegistryLock} referred to by the code. */
  public static Optional<RegistryLock> getByVerificationCode(String verificationCode) {
    tm().assertInTransaction();
    Long revisionId =
        tm().query(
                "SELECT MAX(revisionId) FROM RegistryLock WHERE verificationCode ="
                    + " :verificationCode",
                Long.class)
            .setParameter("verificationCode", verificationCode)
            .getSingleResult();
    return Optional.ofNullable(revisionId)
        .map(revision -> tm().getEntityManager().find(RegistryLock.class, revision));
  }

  /** Returns all lock objects that this registrar has created, including pending locks. */
  public static ImmutableList<RegistryLock> getLocksByRegistrarId(String registrarId) {
    tm().assertInTransaction();
    return ImmutableList.copyOf(
        tm().query(
                "SELECT lock FROM RegistryLock lock WHERE lock.registrarId = :registrarId"
                    + " AND lock.unlockCompletionTime IS NULL ORDER BY lock.domainName ASC",
                RegistryLock.class)
            .setParameter("registrarId", registrarId)
            .getResultList());
  }

  /**
   * Returns the most recent lock object for a given domain specified by repo ID.
   *
   * <p>Returns empty if this domain hasn't been locked before.
   */
  public static Optional<RegistryLock> getMostRecentByRepoId(String repoId) {
    tm().assertInTransaction();
    return tm().query(
            "SELECT lock FROM RegistryLock lock WHERE lock.repoId = :repoId"
                + " ORDER BY lock.revisionId DESC",
            RegistryLock.class)
        .setParameter("repoId", repoId)
        .setMaxResults(1)
        .getResultStream()
        .findFirst();
  }

  /**
   * Returns the most recent verified lock object for a given domain specified by repo ID.
   *
   * <p>Returns empty if no lock has ever been finalized for this domain. This is different from
   * {@link #getMostRecentByRepoId(String)} in that it only returns verified locks.
   */
  public static Optional<RegistryLock> getMostRecentVerifiedLockByRepoId(String repoId) {
    tm().assertInTransaction();
    return tm().query(
            "SELECT lock FROM RegistryLock lock WHERE lock.repoId = :repoId AND"
                + " lock.lockCompletionTime IS NOT NULL AND lock.unlockCompletionTime IS NULL"
                + " ORDER BY lock.revisionId DESC",
            RegistryLock.class)
        .setParameter("repoId", repoId)
        .setMaxResults(1)
        .getResultStream()
        .findFirst();
  }

  /**
   * Returns the most recent verified unlock for a given domain specified by repo ID.
   *
   * <p>Returns empty if no unlock has ever been finalized for this domain. This is different from
   * {@link #getMostRecentByRepoId(String)} in that it only returns verified unlocks.
   */
  public static Optional<RegistryLock> getMostRecentVerifiedUnlockByRepoId(String repoId) {
    tm().assertInTransaction();
    return tm().query(
            "SELECT lock FROM RegistryLock lock WHERE lock.repoId = :repoId AND"
                + " lock.lockCompletionTime IS NOT NULL AND lock.unlockCompletionTime IS NOT NULL"
                + " ORDER BY lock.revisionId DESC",
            RegistryLock.class)
        .setParameter("repoId", repoId)
        .setMaxResults(1)
        .getResultStream()
        .findFirst();
  }

  /**
   * Returns all verified unlocks for the given domain repo ID that do not yet have a {@code relock}
   * recorded, ordered from newest to oldest revision.
   */
  public static ImmutableList<RegistryLock> getUnrelockedVerifiedUnlocksByRepoId(String repoId) {
    tm().assertInTransaction();
    return ImmutableList.copyOf(
        tm().query(
                "SELECT lock FROM RegistryLock lock WHERE lock.repoId = :repoId AND"
                    + " lock.lockCompletionTime IS NOT NULL AND lock.unlockCompletionTime IS NOT"
                    + " NULL AND lock.relock IS NULL ORDER BY lock.revisionId DESC",
                RegistryLock.class)
            .setParameter("repoId", repoId)
            .getResultList());
  }

  /**
   * Returns true if any verified {@link RegistryLock} exists for {@code repoId} with a revision ID
   * strictly greater than {@code revisionId}. When {@code superuserOnly} is true, only superuser
   * locks match.
   */
  public static boolean hasVerifiedLockAfterRevision(
      String repoId, long revisionId, boolean superuserOnly) {
    tm().assertInTransaction();
    String jpql =
        superuserOnly
            ? "SELECT COUNT(*) FROM RegistryLock lock WHERE lock.repoId = :repoId AND"
                + " lock.lockCompletionTime IS NOT NULL AND lock.isSuperuser = true AND"
                + " lock.revisionId > :revisionId"
            : "SELECT COUNT(*) FROM RegistryLock lock WHERE lock.repoId = :repoId AND"
                + " lock.lockCompletionTime IS NOT NULL AND lock.revisionId > :revisionId";
    return tm().query(jpql, Long.class)
            .setParameter("repoId", repoId)
            .setParameter("revisionId", revisionId)
            .getSingleResult()
        > 0;
  }

  /**
   * Returns true if any {@link RegistryLock} for {@code repoId} with a revision ID strictly greater
   * than {@code revisionId} has completed locking or is still an unexpired open lock request.
   */
  public static boolean hasSupersedingLock(String repoId, long revisionId, Instant now) {
    tm().assertInTransaction();
    return tm()
        .query(
            "SELECT lock FROM RegistryLock lock WHERE lock.repoId = :repoId"
                + " AND lock.revisionId > :revisionId",
            RegistryLock.class)
        .setParameter("repoId", repoId)
        .setParameter("revisionId", revisionId)
        .getResultList()
        .stream()
        .anyMatch(
            newerLock ->
                newerLock.getLockCompletionTime().isPresent()
                    || (newerLock.getUnlockCompletionTime().isEmpty()
                        && !newerLock.isLockRequestExpired(now)));
  }

  /**
   * Closes all open {@link RegistryLock} rows (those with a null {@code unlockCompletionTime}) for
   * the given domain repo ID. Verified locks are closed at {@code now} with any pending unlock
   * metadata cleared, and unverified pending lock requests are deleted.
   */
  public static void closeOpenLocksForRepoId(String repoId, Instant now) {
    closeOpenLocksForRepoId(repoId, Optional.empty(), now, /* relock= */ null);
  }

  /**
   * Closes all open {@link RegistryLock} rows for the given domain repo ID except the row with
   * {@code excludedRevisionId}, recording {@code relock} on closed verified locks when privilege
   * allows.
   */
  public static void closeOpenLocksForRepoIdExcluding(
      String repoId, long excludedRevisionId, Instant now, @Nullable RegistryLock relock) {
    closeOpenLocksForRepoId(repoId, Optional.of(excludedRevisionId), now, relock);
  }

  /**
   * Clears pending lock and unlock actions for the given domain repo ID when entering pending
   * delete.
   *
   * <p>Unverified pending lock requests ({@code lockCompletionTime == null}) are deleted, while
   * open verified locks remain open with any in-flight {@code unlockRequestTime} and {@code
   * relockDuration} cleared so pre-delete unlock codes cannot be redeemed during pending delete or
   * after restore.
   */
  public static void clearPendingLockActionsForRepoId(String repoId) {
    tm().assertInTransaction();
    checkNotNull(repoId, "Null repo ID");
    for (RegistryLock lock : getOpenLocksByRepoId(repoId, Optional.empty())) {
      if (lock.getLockCompletionTime().isEmpty()) {
        tm().delete(lock);
      } else if (lock.getUnlockRequestTime().isPresent() || lock.getRelockDuration().isPresent()) {
        save(lock.asBuilder().setUnlockRequestTime(null).setRelockDuration(null).build());
      }
    }
  }

  private static void closeOpenLocksForRepoId(
      String repoId,
      Optional<Long> excludedRevisionId,
      Instant now,
      @Nullable RegistryLock relock) {
    tm().assertInTransaction();
    checkNotNull(repoId, "Null repo ID");
    checkNotNull(now, "Null close time");
    for (RegistryLock lock : getOpenLocksByRepoId(repoId, excludedRevisionId)) {
      if (lock.getLockCompletionTime().isEmpty()) {
        tm().delete(lock);
      } else {
        RegistryLock.Builder builder =
            lock.asBuilder()
                .setUnlockCompletionTime(now)
                .setUnlockRequestTime(null)
                .setRelockDuration(null);
        if (relock != null && (relock.isSuperuser() || !lock.isSuperuser())) {
          builder.setRelock(relock);
        }
        save(builder.build());
      }
    }
  }

  /**
   * Returns all open {@link RegistryLock} rows (those with a null {@code unlockCompletionTime}) for
   * the given domain repo ID.
   */
  public static ImmutableList<RegistryLock> getOpenLocksByRepoId(String repoId) {
    checkNotNull(repoId, "Null repo ID");
    return getOpenLocksByRepoId(repoId, Optional.empty());
  }

  /**
   * Closes all open superuser {@link RegistryLock} rows for the given domain repo ID without
   * touching non-superuser locks or unexpired unverified lock requests. Verified superuser locks
   * are closed at {@code now} with pending unlock metadata cleared, and expired unverified
   * superuser lock requests are deleted.
   *
   * @return the number of superuser lock rows closed or deleted
   */
  public static int closeOpenSuperuserLocksForRepoId(String repoId, Instant now) {
    tm().assertInTransaction();
    checkNotNull(repoId, "Null repo ID");
    checkNotNull(now, "Null close time");
    int count = 0;
    for (RegistryLock lock : getOpenLocksByRepoId(repoId, Optional.empty())) {
      if (!lock.isSuperuser()) {
        continue;
      }
      if (lock.getLockCompletionTime().isEmpty()) {
        if (!lock.isLockRequestExpired(now)) {
          continue;
        }
        tm().delete(lock);
      } else {
        save(
            lock.asBuilder()
                .setUnlockCompletionTime(now)
                .setUnlockRequestTime(null)
                .setRelockDuration(null)
                .build());
      }
      count++;
    }
    return count;
  }

  private static ImmutableList<RegistryLock> getOpenLocksByRepoId(
      String repoId, Optional<Long> excludedRevisionId) {
    tm().assertInTransaction();
    if (excludedRevisionId.isPresent()) {
      return ImmutableList.copyOf(
          tm().query(
                  "SELECT lock FROM RegistryLock lock WHERE lock.repoId = :repoId"
                      + " AND lock.unlockCompletionTime IS NULL"
                      + " AND lock.revisionId != :excludedRevisionId",
                  RegistryLock.class)
              .setParameter("repoId", repoId)
              .setParameter("excludedRevisionId", excludedRevisionId.get())
              .getResultList());
    }
    return ImmutableList.copyOf(
        tm().query(
                "SELECT lock FROM RegistryLock lock WHERE lock.repoId = :repoId"
                    + " AND lock.unlockCompletionTime IS NULL",
                RegistryLock.class)
            .setParameter("repoId", repoId)
            .getResultList());
  }

  public static RegistryLock save(RegistryLock registryLock) {
    tm().assertInTransaction();
    checkNotNull(registryLock, "Null registry lock cannot be saved");
    return tm().getEntityManager().merge(registryLock);
  }
}
