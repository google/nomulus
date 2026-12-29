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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.SqlHelper.getMostRecentRegistryLockByRepoId;
import static google.registry.testing.SqlHelper.getMostRecentUnlockedRegistryLockByRepoId;
import static google.registry.testing.SqlHelper.getMostRecentVerifiedRegistryLockByRepoId;
import static google.registry.testing.SqlHelper.getRegistryLockByRevisionId;
import static google.registry.testing.SqlHelper.getRegistryLockByVerificationCode;
import static google.registry.testing.SqlHelper.getRegistryLocksByRegistrarId;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static org.junit.jupiter.api.Assertions.assertThrows;

import google.registry.model.EntityTestCase;
import google.registry.model.domain.RegistryLock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link RegistryLockDao}. */
public final class RegistryLockDaoTest extends EntityTestCase {

  RegistryLockDaoTest() {
    super(JpaEntityCoverageCheck.ENABLED);
  }

  @Test
  void testSaveAndLoad_success() {
    RegistryLock lock = createLock();
    saveRegistryLock(lock);
    RegistryLock fromDatabase = getRegistryLockByVerificationCode(lock.getVerificationCode()).get();
    assertThat(fromDatabase.getDomainName()).isEqualTo(lock.getDomainName());
    assertThat(fromDatabase.getVerificationCode()).isEqualTo(lock.getVerificationCode());
    assertThat(fromDatabase.getLastUpdateTime()).isEqualTo(fakeClock.now());
  }

  @Test
  void testSaveTwiceAndLoad_returnsLatest() {
    RegistryLock lock = createLock();
    saveRegistryLock(lock);
    fakeClock.advanceOneMilli();
    tm().transact(
            () -> {
              RegistryLock updatedLock =
                  RegistryLockDao.getByVerificationCode(lock.getVerificationCode()).get();
              RegistryLockDao.save(
                  updatedLock.asBuilder().setLockCompletionTime(fakeClock.now()).build());
            });
    tm().transact(
            () -> {
              RegistryLock fromDatabase =
                  RegistryLockDao.getByVerificationCode(lock.getVerificationCode()).get();
              assertThat(fromDatabase.getLockCompletionTime()).hasValue(fakeClock.now());
              assertThat(fromDatabase.getLastUpdateTime()).isEqualTo(fakeClock.now());
            });
  }

  @Test
  void testSave_load_withUnlock() {
    RegistryLock lock =
        saveRegistryLock(
            createLock()
                .asBuilder()
                .setLockCompletionTime(fakeClock.now())
                .setUnlockRequestTime(fakeClock.now())
                .setUnlockCompletionTime(fakeClock.now())
                .setRelockDuration(Duration.ofHours(6))
                .build());
    RegistryLock fromDatabase = getRegistryLockByVerificationCode(lock.getVerificationCode()).get();
    assertThat(fromDatabase.getUnlockRequestTime()).hasValue(fakeClock.now());
    assertThat(fromDatabase.getUnlockCompletionTime()).hasValue(fakeClock.now());
    assertThat(fromDatabase.isLocked()).isFalse();
    assertThat(fromDatabase.getRelockDuration()).hasValue(Duration.ofHours(6));
  }

  @Test
  void testUpdateLock_usingSamePrimaryKey() {
    RegistryLock lock = saveRegistryLock(createLock());
    fakeClock.advanceOneMilli();
    RegistryLock updatedLock = lock.asBuilder().setLockCompletionTime(fakeClock.now()).build();
    saveRegistryLock(updatedLock);
    tm().transact(
            () -> {
              RegistryLock fromDatabase =
                  RegistryLockDao.getByVerificationCode(lock.getVerificationCode()).get();
              assertThat(fromDatabase.getLockCompletionTime()).hasValue(fakeClock.now());
            });
  }

  @Test
  void testFailure_saveNull() {
    assertThrows(NullPointerException.class, () -> saveRegistryLock(null));
  }

  @Test
  void getLock_unknownCode() {
    assertThat(getRegistryLockByVerificationCode("hi").isPresent()).isFalse();
  }

  @Test
  void testByRevisionId_valid() {
    RegistryLock lock = saveRegistryLock(createLock());
    RegistryLock otherLock = getRegistryLockByRevisionId(lock.getRevisionId()).get();
    // can't do direct comparison due to update time
    assertThat(lock.getDomainName()).isEqualTo(otherLock.getDomainName());
    assertThat(lock.getVerificationCode()).isEqualTo(otherLock.getVerificationCode());
  }

  @Test
  void testByRevisionId_invalid() {
    assertThat(getRegistryLockByRevisionId(8675309L).isPresent()).isFalse();
  }

  @Test
  void testLoad_lockedDomains_byRegistrarId() {
    RegistryLock lock = createLock();
    RegistryLock secondLock =
        createLock()
            .asBuilder()
            .setDomainName("otherexample.test")
            .setLockCompletionTime(fakeClock.now())
            .build();
    RegistryLock unlockedLock =
        createLock()
            .asBuilder()
            .setDomainName("unlocked.test")
            .setLockCompletionTime(fakeClock.now())
            .setUnlockRequestTime(fakeClock.now())
            .setUnlockCompletionTime(fakeClock.now())
            .build();
    saveRegistryLock(lock);
    saveRegistryLock(secondLock);
    saveRegistryLock(unlockedLock);

    assertThat(
            getRegistryLocksByRegistrarId("TheRegistrar").stream()
                .map(RegistryLock::getDomainName)
                .collect(toImmutableSet()))
        .containsExactly("example.test", "otherexample.test");
    assertThat(getRegistryLocksByRegistrarId("nonexistent")).isEmpty();
  }

  @Test
  void testLoad_byRepoId() {
    RegistryLock completedLock =
        createLock().asBuilder().setLockCompletionTime(fakeClock.now()).build();
    saveRegistryLock(completedLock);

    fakeClock.advanceOneMilli();
    RegistryLock inProgressLock = createLock();
    saveRegistryLock(inProgressLock);

    Optional<RegistryLock> mostRecent = getMostRecentRegistryLockByRepoId("repoId");
    assertThat(mostRecent.isPresent()).isTrue();
    assertThat(mostRecent.get().isLocked()).isFalse();
  }

  @Test
  void testLoad_byRepoId_empty() {
    assertThat(getMostRecentRegistryLockByRepoId("nonexistent").isPresent()).isFalse();
  }

  @Test
  void testLoad_verified_byRepoId() {
    RegistryLock completedLock =
        createLock().asBuilder().setLockCompletionTime(fakeClock.now()).build();
    saveRegistryLock(completedLock);

    fakeClock.advanceOneMilli();
    RegistryLock inProgressLock = createLock();
    saveRegistryLock(inProgressLock);

    Optional<RegistryLock> mostRecent = getMostRecentVerifiedRegistryLockByRepoId("repoId");
    assertThat(mostRecent.isPresent()).isTrue();
    assertThat(mostRecent.get().isLocked()).isTrue();
  }

  @Test
  void testLoad_verified_byRepoId_empty() {
    saveRegistryLock(createLock());
    Optional<RegistryLock> mostRecent = getMostRecentVerifiedRegistryLockByRepoId("repoId");
    assertThat(mostRecent.isPresent()).isFalse();
  }

  @Test
  void testLoad_verifiedUnlock_byRepoId() {
    RegistryLock lock =
        saveRegistryLock(
            createLock()
                .asBuilder()
                .setLockCompletionTime(fakeClock.now())
                .setUnlockRequestTime(fakeClock.now())
                .setUnlockCompletionTime(fakeClock.now())
                .build());

    Optional<RegistryLock> mostRecent = getMostRecentUnlockedRegistryLockByRepoId(lock.getRepoId());
    assertThat(mostRecent.get().getRevisionId()).isEqualTo(lock.getRevisionId());
  }

  @Test
  void testLoad_verifiedUnlock_empty() {
    RegistryLock completedLock =
        createLock().asBuilder().setLockCompletionTime(fakeClock.now()).build();
    saveRegistryLock(completedLock);
    assertThat(getMostRecentUnlockedRegistryLockByRepoId(completedLock.getRepoId()).isPresent())
        .isFalse();
  }

  @Test
  void testLoad_verifiedUnlock_ignoresClosedUnverifiedLock() {
    RegistryLock verifiedUnlock =
        saveRegistryLock(
            createLock()
                .asBuilder()
                .setLockCompletionTime(fakeClock.now())
                .setUnlockRequestTime(fakeClock.now())
                .setUnlockCompletionTime(fakeClock.now())
                .build());
    fakeClock.advanceOneMilli();
    saveRegistryLock(
        createLock("987654321ABCDEFGHJKLMNPQRSTUVWXY")
            .setUnlockCompletionTime(fakeClock.now())
            .build());

    Optional<RegistryLock> mostRecent =
        getMostRecentUnlockedRegistryLockByRepoId(verifiedUnlock.getRepoId());
    assertThat(mostRecent).isPresent();
    assertThat(mostRecent.get().getRevisionId()).isEqualTo(verifiedUnlock.getRevisionId());
  }

  @Test
  void testLoad_verifiedUnlock_onlyClosedUnverifiedLock_empty() {
    saveRegistryLock(createLock().asBuilder().setUnlockCompletionTime(fakeClock.now()).build());
    assertThat(getMostRecentUnlockedRegistryLockByRepoId("repoId")).isEmpty();
  }

  @Test
  void testGetUnrelockedVerifiedUnlocksByRepoId_filtersAndOrdersCorrectly() {
    Instant earlier = fakeClock.now();
    RegistryLock olderUnrelocked =
        saveRegistryLock(
            createLock()
                .asBuilder()
                .setLockCompletionTime(earlier)
                .setUnlockRequestTime(earlier)
                .setUnlockCompletionTime(earlier)
                .build());
    RegistryLock relockTarget =
        saveRegistryLock(
            createLock("222222222ABCDEFGHJKLMNPQRSTUVWXY").setLockCompletionTime(earlier).build());
    saveRegistryLock(
        createLock("333333333ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(earlier)
            .setUnlockCompletionTime(earlier)
            .setRelock(relockTarget)
            .build());
    saveRegistryLock(
        createLock("444444444ABCDEFGHJKLMNPQRSTUVWXY").setUnlockCompletionTime(earlier).build());
    RegistryLock newerUnrelocked =
        saveRegistryLock(
            createLock("555555555ABCDEFGHJKLMNPQRSTUVWXY")
                .setLockCompletionTime(earlier)
                .setUnlockCompletionTime(earlier)
                .build());
    saveRegistryLock(
        createLock("666666666ABCDEFGHJKLMNPQRSTUVWXY")
            .setRepoId("otherRepoId")
            .setDomainName("other.test")
            .setLockCompletionTime(earlier)
            .setUnlockCompletionTime(earlier)
            .build());

    assertThat(
            tm()
                .transact(() -> RegistryLockDao.getUnrelockedVerifiedUnlocksByRepoId("repoId"))
                .stream()
                .map(RegistryLock::getRevisionId)
                .collect(toImmutableList()))
        .containsExactly(newerUnrelocked.getRevisionId(), olderUnrelocked.getRevisionId())
        .inOrder();
  }

  @Test
  void testHasVerifiedLockAfterRevision() {
    Instant earlier = fakeClock.now();
    RegistryLock baseLock =
        saveRegistryLock(
            createLock()
                .asBuilder()
                .setLockCompletionTime(earlier)
                .setUnlockCompletionTime(earlier)
                .build());
    saveRegistryLock(
        createLock("222222222ABCDEFGHJKLMNPQRSTUVWXY")
            .isSuperuser(false)
            .setRegistryLockEmail("user@example.com")
            .setLockCompletionTime(earlier)
            .build());
    saveRegistryLock(createLock("333333333ABCDEFGHJKLMNPQRSTUVWXY").isSuperuser(true).build());
    assertThat(
            tm().transact(
                    () ->
                        RegistryLockDao.hasVerifiedLockAfterRevision(
                            "repoId", baseLock.getRevisionId(), /* superuserOnly= */ true)))
        .isFalse();
    assertThat(
            tm().transact(
                    () ->
                        RegistryLockDao.hasVerifiedLockAfterRevision(
                            "repoId", baseLock.getRevisionId(), /* superuserOnly= */ false)))
        .isTrue();

    RegistryLock newerUnlockedSuperuser =
        saveRegistryLock(
            createLock("444444444ABCDEFGHJKLMNPQRSTUVWXY")
                .isSuperuser(true)
                .setLockCompletionTime(earlier)
                .setUnlockCompletionTime(earlier)
                .build());
    assertThat(
            tm().transact(
                    () ->
                        RegistryLockDao.hasVerifiedLockAfterRevision(
                            "repoId", baseLock.getRevisionId(), /* superuserOnly= */ true)))
        .isTrue();
    assertThat(
            tm().transact(
                    () ->
                        RegistryLockDao.hasVerifiedLockAfterRevision(
                            "repoId",
                            newerUnlockedSuperuser.getRevisionId(),
                            /* superuserOnly= */ false)))
        .isFalse();
  }

  @Test
  void testHasSupersedingLock_ignoresExpiredRequests() {
    Instant start = fakeClock.now();
    RegistryLock baseLock =
        saveRegistryLock(createLock().asBuilder().setLockCompletionTime(start).build());
    saveRegistryLock(createLock("222222222ABCDEFGHJKLMNPQRSTUVWXY").isSuperuser(true).build());
    assertThat(
            tm().transact(
                    () ->
                        RegistryLockDao.hasSupersedingLock(
                            "repoId", baseLock.getRevisionId(), fakeClock.now())))
        .isTrue();

    // Once the newer pending lock expires (>= 1h), it no longer supersedes baseLock.
    fakeClock.advanceBy(Duration.ofHours(2));
    assertThat(
            tm().transact(
                    () ->
                        RegistryLockDao.hasSupersedingLock(
                            "repoId", baseLock.getRevisionId(), fakeClock.now())))
        .isFalse();

    // A newer verified lock (even after unlock) permanently supersedes baseLock.
    saveRegistryLock(
        createLock("333333333ABCDEFGHJKLMNPQRSTUVWXY")
            .setLockCompletionTime(fakeClock.now())
            .setUnlockCompletionTime(fakeClock.now())
            .build());
    assertThat(
            tm().transact(
                    () ->
                        RegistryLockDao.hasSupersedingLock(
                            "repoId", baseLock.getRevisionId(), fakeClock.now())))
        .isTrue();
  }

  @Test
  void testCloseOpenLocksForRepoId_closesVerifiedAndDeletesUnverifiedForRepoOnly() {
    Instant earlier = fakeClock.now();
    RegistryLock openVerified =
        saveRegistryLock(
            createLock()
                .asBuilder()
                .setLockCompletionTime(earlier)
                .setUnlockRequestTime(earlier)
                .setRelockDuration(Duration.ofHours(6))
                .build());
    RegistryLock openUnverified =
        saveRegistryLock(
            createLock("222222222ABCDEFGHJKLMNPQRSTUVWXY")
                .isSuperuser(false)
                .setRegistryLockEmail("user@example.com")
                .build());
    RegistryLock alreadyClosed =
        saveRegistryLock(
            createLock("333333333ABCDEFGHJKLMNPQRSTUVWXY")
                .setLockCompletionTime(earlier)
                .setUnlockCompletionTime(earlier)
                .build());
    RegistryLock otherRepoLock =
        saveRegistryLock(
            createLock("444444444ABCDEFGHJKLMNPQRSTUVWXY")
                .setRepoId("otherRepoId")
                .setDomainName("other.test")
                .setLockCompletionTime(earlier)
                .build());

    fakeClock.advanceOneMilli();
    Instant closeTime = fakeClock.now();
    tm().transact(() -> RegistryLockDao.closeOpenLocksForRepoId("repoId", closeTime));

    RegistryLock closedVerified = getRegistryLockByRevisionId(openVerified.getRevisionId()).get();
    assertThat(closedVerified.getUnlockCompletionTime()).hasValue(closeTime);
    assertThat(closedVerified.getUnlockRequestTime()).isEmpty();
    assertThat(closedVerified.getRelockDuration()).isEmpty();
    assertThat(getRegistryLockByRevisionId(openUnverified.getRevisionId())).isEmpty();
    assertThat(unlockTimeOf(alreadyClosed)).hasValue(earlier);
    assertThat(unlockTimeOf(otherRepoLock)).isEmpty();
  }

  @Test
  void testCloseOpenLocksForRepoIdExcluding_closesAndLinksRelockExceptExcluded() {
    RegistryLock olderLock =
        saveRegistryLock(createLock().asBuilder().setLockCompletionTime(fakeClock.now()).build());
    RegistryLock excludedLock =
        saveRegistryLock(
            createLock("222222222ABCDEFGHJKLMNPQRSTUVWXY")
                .setLockCompletionTime(fakeClock.now())
                .build());

    fakeClock.advanceOneMilli();
    Instant closeTime = fakeClock.now();
    tm().transact(
            () ->
                RegistryLockDao.closeOpenLocksForRepoIdExcluding(
                    "repoId", excludedLock.getRevisionId(), closeTime, excludedLock));

    RegistryLock reloadedOlder = getRegistryLockByRevisionId(olderLock.getRevisionId()).get();
    assertThat(reloadedOlder.getUnlockCompletionTime()).hasValue(closeTime);
    assertThat(reloadedOlder.getRelock().getRevisionId()).isEqualTo(excludedLock.getRevisionId());
    assertThat(unlockTimeOf(excludedLock)).isEmpty();
  }

  @Test
  void testClearPendingLockActionsForRepoId_deletesUnverifiedAndClearsPendingUnlocks() {
    Instant earlier = fakeClock.now();
    RegistryLock openVerifiedWithPendingUnlock =
        saveRegistryLock(
            createLock()
                .asBuilder()
                .isSuperuser(false)
                .setRegistryLockEmail("user@example.com")
                .setLockCompletionTime(earlier)
                .setUnlockRequestTime(earlier)
                .setRelockDuration(Duration.ofHours(6))
                .build());
    RegistryLock openVerifiedWithoutPendingUnlock =
        saveRegistryLock(
            createLock("222222222ABCDEFGHJKLMNPQRSTUVWXY").setLockCompletionTime(earlier).build());
    RegistryLock openUnverified =
        saveRegistryLock(
            createLock("333333333ABCDEFGHJKLMNPQRSTUVWXY")
                .isSuperuser(false)
                .setRegistryLockEmail("user@example.com")
                .build());
    RegistryLock otherRepoUnverified =
        saveRegistryLock(
            createLock("444444444ABCDEFGHJKLMNPQRSTUVWXY")
                .setRepoId("otherRepoId")
                .setDomainName("other.test")
                .isSuperuser(false)
                .setRegistryLockEmail("user@example.com")
                .build());

    fakeClock.advanceOneMilli();
    tm().transact(() -> RegistryLockDao.clearPendingLockActionsForRepoId("repoId"));

    RegistryLock reloadedVerified =
        getRegistryLockByRevisionId(openVerifiedWithPendingUnlock.getRevisionId()).get();
    assertThat(reloadedVerified.getUnlockCompletionTime()).isEmpty();
    assertThat(reloadedVerified.getUnlockRequestTime()).isEmpty();
    assertThat(reloadedVerified.getRelockDuration()).isEmpty();
    RegistryLock reloadedUntouched =
        getRegistryLockByRevisionId(openVerifiedWithoutPendingUnlock.getRevisionId()).get();
    assertThat(reloadedUntouched.getLockCompletionTime()).hasValue(earlier);
    assertThat(reloadedUntouched.getLastUpdateTime()).isEqualTo(earlier);
    assertThat(reloadedUntouched.getUnlockCompletionTime()).isEmpty();
    assertThat(getRegistryLockByRevisionId(openUnverified.getRevisionId())).isEmpty();
    assertThat(getRegistryLockByRevisionId(otherRepoUnverified.getRevisionId())).isPresent();
  }

  @Test
  void testGetOpenLocksAndCloseOpenSuperuserLocksForRepoId_preservesCustomerAndUnexpiredLocks() {
    Instant earlier = fakeClock.now();
    RegistryLock openCustomerLock =
        saveRegistryLock(
            createLock("111111111ABCDEFGHJKLMNPQRSTUVWXY")
                .isSuperuser(false)
                .setRegistryLockEmail("user@example.com")
                .setLockCompletionTime(earlier)
                .build());
    RegistryLock openSuperuserVerified =
        saveRegistryLock(
            createLock("222222222ABCDEFGHJKLMNPQRSTUVWXY")
                .isSuperuser(true)
                .setLockCompletionTime(earlier)
                .setUnlockRequestTime(earlier)
                .setRelockDuration(Duration.ofHours(6))
                .build());
    RegistryLock expiredSuperuserUnverified =
        saveRegistryLock(createLock("333333333ABCDEFGHJKLMNPQRSTUVWXY").isSuperuser(true).build());

    // Advance past the 1-hour lock request expiry, then create a fresh unexpired SU lock request.
    fakeClock.advanceBy(Duration.ofHours(2));
    RegistryLock unexpiredSuperuserUnverified =
        saveRegistryLock(createLock("444444444ABCDEFGHJKLMNPQRSTUVWXY").isSuperuser(true).build());

    assertThat(tm().transact(() -> RegistryLockDao.getOpenLocksByRepoId("repoId"))).hasSize(4);

    fakeClock.advanceOneMilli();
    Instant closeTime = fakeClock.now();
    int closed =
        tm().transact(() -> RegistryLockDao.closeOpenSuperuserLocksForRepoId("repoId", closeTime));
    assertThat(closed).isEqualTo(2);
    assertThat(unlockTimeOf(openCustomerLock)).isEmpty();
    RegistryLock reloadedSu =
        getRegistryLockByRevisionId(openSuperuserVerified.getRevisionId()).get();
    assertThat(reloadedSu.getUnlockCompletionTime()).hasValue(closeTime);
    assertThat(reloadedSu.getUnlockRequestTime()).isEmpty();
    assertThat(reloadedSu.getRelockDuration()).isEmpty();
    assertThat(getRegistryLockByRevisionId(expiredSuperuserUnverified.getRevisionId())).isEmpty();
    assertThat(getRegistryLockByRevisionId(unexpiredSuperuserUnverified.getRevisionId()))
        .isPresent();
  }

  private static Optional<Instant> unlockTimeOf(RegistryLock lock) {
    return getRegistryLockByRevisionId(lock.getRevisionId()).get().getUnlockCompletionTime();
  }

  private RegistryLock createLock() {
    return createLock("123456789ABCDEFGHJKLMNPQRSTUVWXY").build();
  }

  private RegistryLock.Builder createLock(String verificationCode) {
    return new RegistryLock.Builder()
        .setRepoId("repoId")
        .setDomainName("example.test")
        .setRegistrarId("TheRegistrar")
        .setVerificationCode(verificationCode)
        .isSuperuser(true);
  }
}
