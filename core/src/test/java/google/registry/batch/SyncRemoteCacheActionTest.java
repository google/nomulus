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

package google.registry.batch;

import static com.google.common.truth.Truth.assertThat;
import static com.google.monitoring.metrics.contrib.LongMetricSubject.assertThat;
import static google.registry.batch.SyncRemoteCacheAction.SyncStatus.FAILURE;
import static google.registry.batch.SyncRemoteCacheAction.SyncStatus.NOT_CONFIGURED;
import static google.registry.batch.SyncRemoteCacheAction.SyncStatus.SUCCESS;
import static google.registry.model.common.Cursor.CursorType.REMOTE_CACHE_DOMAIN_SYNC;
import static google.registry.model.common.Cursor.CursorType.REMOTE_CACHE_HOST_SYNC;
import static google.registry.persistence.transaction.TransactionManagerFactory.setJpaTm;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistActiveHost;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedHost;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.END_INSTANT;
import static google.registry.util.DateTimeUtils.minusDays;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static jakarta.servlet.http.HttpServletResponse.SC_NO_CONTENT;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import google.registry.cache.SimplifiedJedisClient;
import google.registry.model.common.Cursor;
import google.registry.model.domain.Domain;
import google.registry.model.host.Host;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.persistence.transaction.JpaTransactionManager;
import google.registry.testing.DatabaseHelper;
import google.registry.testing.FakeClock;
import google.registry.testing.FakeLockHandler;
import google.registry.testing.FakeResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** Unit tests for {@link SyncRemoteCacheAction}. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SyncRemoteCacheActionTest {

  private static final Instant START_TIME = Instant.parse("2025-01-01T00:00:00Z");
  private static final Duration XAP_LENGTH = Duration.ofDays(10);
  private final FakeClock clock = new FakeClock(START_TIME);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  @Mock private SimplifiedJedisClient jedisClient;

  private final FakeResponse response = new FakeResponse();
  private FakeLockHandler lockHandler = new FakeLockHandler(true);
  private SyncRemoteCacheAction action;

  @BeforeEach
  void beforeEach() {
    createTld("tld");
    SyncRemoteCacheAction.SYNC_CACHE_RUNS_METRIC.reset();
    action = new SyncRemoteCacheAction(lockHandler, response, Optional.of(jedisClient), XAP_LENGTH);
  }

  private static void verifyMetrics(SyncRemoteCacheAction.SyncStatus status) {
    assertThat(SyncRemoteCacheAction.SYNC_CACHE_RUNS_METRIC)
        .hasValueForLabels(1, status.name())
        .and()
        .hasNoOtherValues();
  }

  private static SimplifiedJedisClient.JedisResource<Domain> expectedDomainResource(
      String domainName, Domain domain) {
    return expectedDomainResource(domainName, domain, XAP_LENGTH);
  }

  private static SimplifiedJedisClient.JedisResource<Domain> expectedDomainResource(
      String domainName, Domain domain, Duration xapLength) {
    Instant expirationTime =
        domain.getDeletionTime().equals(END_INSTANT)
            ? END_INSTANT
            : domain.getDeletionTime().plus(xapLength);
    return new SimplifiedJedisClient.JedisResource<>(domainName, domain, expirationTime);
  }

  @Test
  void test_noJedisConfig() {
    action = new SyncRemoteCacheAction(lockHandler, response, Optional.empty(), XAP_LENGTH);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload()).contains("No Jedis/Valkey configuration found");
    verifyMetrics(NOT_CONFIGURED);
  }

  @Test
  void test_lockAcquisitionFails() {
    lockHandler = new FakeLockHandler(false);
    action = new SyncRemoteCacheAction(lockHandler, response, Optional.of(jedisClient), XAP_LENGTH);
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_NO_CONTENT);
    assertThat(response.getPayload()).contains("Could not acquire lock");
    verifyMetrics(FAILURE);
  }

  @Test
  void test_exceptionThrown() {
    doThrow(new RuntimeException("Redis failed")).when(jedisClient).deleteAll(any(), any());
    persistActiveDomain("example.tld"); // So there is something to process
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_INTERNAL_SERVER_ERROR);
    assertThat(response.getPayload()).contains("Errored out with cause");
    verifyMetrics(FAILURE);
  }

  @Test
  void test_syncDomains_noDomains() {
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verifyNoInteractions(jedisClient);
    assertThat(DatabaseHelper.loadByKeyIfPresent(Cursor.createGlobalVKey(REMOTE_CACHE_DOMAIN_SYNC)))
        .isEmpty();
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_withDomains() {
    Domain domain1 = persistActiveDomain("example1.tld");
    clock.advanceOneMilli();
    Domain domain2 = persistActiveDomain("example2.tld");

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(
            ImmutableList.of(
                expectedDomainResource("example1.tld", domain1),
                expectedDomainResource("example2.tld", domain2)));

    assertThat(
            DatabaseHelper.loadByKey(Cursor.createGlobalVKey(REMOTE_CACHE_DOMAIN_SYNC))
                .getCursorTime()
                .toString())
        .isEqualTo("2025-01-01T00:00:00.001Z");
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_withDeletedDomains() {
    Domain activeDomain = persistActiveDomain("active.tld");
    Domain recentDeletedDomain =
        persistDeletedDomain("recent-deleted.tld", minusDays(START_TIME, 1));
    persistDeletedDomain("expired-deleted.tld", minusDays(START_TIME, 11));

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(
            ImmutableList.of(
                expectedDomainResource("active.tld", activeDomain),
                expectedDomainResource("recent-deleted.tld", recentDeletedDomain)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of("expired-deleted.tld"));
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_pendingDeleteDomain_expiresAfterXapWindow() {
    Instant futureDeletionTime = START_TIME.plus(Duration.ofDays(5));
    Domain pendingDeleteDomain = persistDeletedDomain("pending-delete.tld", futureDeletionTime);

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(
            ImmutableList.of(expectedDomainResource("pending-delete.tld", pendingDeleteDomain)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_withCustomXapLength_usesConfiguredDurationForRetentionAndTtl() {
    Duration customXapLength = Duration.ofDays(15);
    action =
        new SyncRemoteCacheAction(lockHandler, response, Optional.of(jedisClient), customXapLength);
    Domain withinCustomWindow = persistDeletedDomain("within-15d.tld", minusDays(START_TIME, 12));
    persistDeletedDomain("outside-15d.tld", minusDays(START_TIME, 16));

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(
            ImmutableList.of(
                expectedDomainResource("within-15d.tld", withinCustomWindow, customXapLength)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of("outside-15d.tld"));
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_atDeletionTime_keepsDomainInRemoteCache() {
    Domain xapDomain = persistDeletedDomain("xap-now.tld", START_TIME);

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of(expectedDomainResource("xap-now.tld", xapDomain)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_atExactExpiry_deletedFromRemoteCache() {
    persistDeletedDomain("exact-expiry.tld", minusDays(START_TIME, 10));

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of());
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of("exact-expiry.tld"));
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_insideExpiry_keepsDomainInRemoteCache() {
    Domain xapDomain =
        persistDeletedDomain("inside-expiry.tld", START_TIME.minus(XAP_LENGTH).plusMillis(1));

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("inside-expiry.tld", xapDomain)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_cursorAdvances_skipsUnchangedExpiredXapDomain() {
    Domain xapDomain = persistDeletedDomain("xap.tld", minusDays(START_TIME, 1));

    // Run 1: Initial synchronization at START_TIME
    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of(expectedDomainResource("xap.tld", xapDomain)));
    Cursor cursor = DatabaseHelper.loadByKey(Cursor.createGlobalVKey(REMOTE_CACHE_DOMAIN_SYNC));
    assertThat(cursor.getCursorTime()).isEqualTo(START_TIME);

    // Run 2: Advance clock past 10d XAP window
    clock.advanceBy(Duration.ofDays(12));
    clearInvocations(jedisClient);
    FakeResponse response2 = new FakeResponse();
    action =
        new SyncRemoteCacheAction(lockHandler, response2, Optional.of(jedisClient), XAP_LENGTH);

    action.run();

    assertThat(response2.getStatus()).isEqualTo(SC_OK);
    assertThat(response2.getPayload()).contains("Synced 0 domains");
    verifyNoInteractions(jedisClient);
    assertThat(
            DatabaseHelper.loadByKey(Cursor.createGlobalVKey(REMOTE_CACHE_DOMAIN_SYNC))
                .getCursorTime())
        .isEqualTo(START_TIME);

    // Run 3: Subsequent mutation at new time
    clock.advanceOneMilli();
    Domain newActive = persistActiveDomain("newactive.tld");
    FakeResponse response3 = new FakeResponse();
    action =
        new SyncRemoteCacheAction(lockHandler, response3, Optional.of(jedisClient), XAP_LENGTH);

    action.run();

    assertThat(response3.getStatus()).isEqualTo(SC_OK);
    assertThat(response3.getPayload()).contains("Synced 1 domains");
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("newactive.tld", newActive)));
    assertThat(
            DatabaseHelper.loadByKey(Cursor.createGlobalVKey(REMOTE_CACHE_DOMAIN_SYNC))
                .getCursorTime())
        .isEqualTo(START_TIME.plus(Duration.ofDays(12)).plusMillis(1));
  }

  @Test
  void testCursorTime_skipsOldChange() {
    persistActiveDomain("example1.tld");

    clock.advanceOneMilli();
    Instant cursorTime = clock.now();

    DatabaseHelper.persistResource(Cursor.createGlobal(REMOTE_CACHE_DOMAIN_SYNC, cursorTime));

    clock.advanceOneMilli();
    Domain domain2 = persistActiveDomain("example2.tld");

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of(expectedDomainResource("example2.tld", domain2)));
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncHosts_noHosts() {
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verifyNoInteractions(jedisClient);
    assertThat(DatabaseHelper.loadByKeyIfPresent(Cursor.createGlobalVKey(REMOTE_CACHE_HOST_SYNC)))
        .isEmpty();
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncHosts_withHosts() {
    Host host1 = persistActiveHost("ns1.example.tld");
    clock.advanceOneMilli();
    Host host2 = persistActiveHost("ns2.example.tld");

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(
            ImmutableList.of(
                new SimplifiedJedisClient.JedisResource<>(host1.getRepoId(), host1),
                new SimplifiedJedisClient.JedisResource<>(host2.getRepoId(), host2)));

    assertThat(
            DatabaseHelper.loadByKey(Cursor.createGlobalVKey(REMOTE_CACHE_HOST_SYNC))
                .getCursorTime()
                .toString())
        .isEqualTo("2025-01-01T00:00:00.001Z");
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncHosts_withDeletedHosts() {
    Host active = persistActiveHost("ns1.example.tld");
    Host deleted = persistDeletedHost("ns2.example.tld", minusDays(START_TIME, 1));

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(
            ImmutableList.of(
                new SimplifiedJedisClient.JedisResource<>(active.getRepoId(), active)));
    verify(jedisClient).deleteAll(Host.class, ImmutableList.of(deleted.getRepoId()));
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncHosts_atExactDeletionTime_deletedFromRemoteCache() {
    Host deletedAtNow = persistDeletedHost("ns1.exact-delete.tld", START_TIME);

    action.run();

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of());
    verify(jedisClient).deleteAll(Host.class, ImmutableList.of(deletedAtNow.getRepoId()));
    verifyMetrics(SUCCESS);
  }

  @Test
  void test_syncDomains_supersededSoftDeletedResavedInLaterBatch_writesLiveSuccessor() {
    Instant t1Del = START_TIME.minus(Duration.ofDays(4));
    Domain oldDeleted = persistDeletedDomain("reused.tld", t1Del);
    clock.advanceBy(Duration.ofDays(1));
    Domain liveSuccessor = persistActiveDomain("reused.tld");
    assertThat(liveSuccessor.getRepoId()).isNotEqualTo(oldDeleted.getRepoId());

    // Initial sync writes liveSuccessor and advances cursor past it.
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("reused.tld", liveSuccessor)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());

    // Later batch: background resave bumps updateTimestamp on the superseded soft-deleted row.
    clock.advanceBy(Duration.ofDays(2));
    clearInvocations(jedisClient);
    Domain resavedOldDeleted =
        persistResource(oldDeleted.asBuilder().setLastEppUpdateTime(t1Del).build());
    FakeResponse resp2 = new FakeResponse();
    new SyncRemoteCacheAction(lockHandler, resp2, Optional.of(jedisClient), XAP_LENGTH).run();

    assertThat(resp2.getStatus()).isEqualTo(SC_OK);
    assertThat(resp2.getPayload()).contains("Synced 1 domains");
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("reused.tld", liveSuccessor)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    assertThat(
            DatabaseHelper.loadByKey(Cursor.createGlobalVKey(REMOTE_CACHE_DOMAIN_SYNC))
                .getCursorTime())
        .isEqualTo(resavedOldDeleted.getUpdateTimestamp().getTimestamp());
  }

  @Test
  void test_syncDomains_supersededSoftDeletedAndLiveSuccessorInSameBatch_writesLiveSuccessorOnly() {
    Instant t1Del = START_TIME.minus(Duration.ofDays(2));
    Domain oldDeleted = persistDeletedDomain("same-batch.tld", t1Del);
    clock.advanceOneMilli();
    Domain liveSuccessor = persistActiveDomain("same-batch.tld");
    assertThat(liveSuccessor.getRepoId()).isNotEqualTo(oldDeleted.getRepoId());
    // Resave oldDeleted AFTER liveSuccessor so oldDeleted has the highest updateTimestamp in batch.
    clock.advanceOneMilli();
    Domain resavedOldDeleted =
        persistResource(oldDeleted.asBuilder().setLastEppUpdateTime(t1Del).build());

    JpaTransactionManager originalTm = tm();
    JpaTransactionManager spyTm = spy(originalTm);
    setJpaTm(() -> spyTm);
    try {
      action.run();
    } finally {
      setJpaTm(() -> originalTm);
    }

    assertThat(response.getStatus()).isEqualTo(SC_OK);
    assertThat(response.getPayload()).contains("Synced 2 domains");
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("same-batch.tld", liveSuccessor)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    // Both rows are already in the batch, so the winning active row is reused without reloading
    // Domain entities or calling loadByKeys.
    verify(spyTm, times(1)).query(anyString(), eq(Domain.class));
    verify(spyTm, never()).loadByKeys(any());
    assertThat(
            DatabaseHelper.loadByKey(Cursor.createGlobalVKey(REMOTE_CACHE_DOMAIN_SYNC))
                .getCursorTime())
        .isEqualTo(resavedOldDeleted.getUpdateTimestamp().getTimestamp());
  }

  @Test
  void test_syncDomains_supersededExpiredDeletedResaved_writesNewerSoftDeletedXapRow() {
    Instant expiredDel = START_TIME.minus(Duration.ofDays(20));
    Domain expiredDeleted = persistDeletedDomain("expired-to-xap.tld", expiredDel);
    clock.advanceBy(Duration.ofDays(1));
    Instant newerXapDel = START_TIME.minus(Duration.ofDays(2));
    Domain newerXap = persistDeletedDomain("expired-to-xap.tld", newerXapDel);
    assertThat(newerXap.getRepoId()).isNotEqualTo(expiredDeleted.getRepoId());

    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("expired-to-xap.tld", newerXap)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    clearInvocations(jedisClient);

    // Later batch: resaving the expired old row must write the newer XAP soft-deleted row with its
    // XAP expiration rather than deleting the domain from Valkey.
    clock.advanceBy(Duration.ofDays(1));
    persistResource(expiredDeleted.asBuilder().setLastEppUpdateTime(expiredDel).build());
    FakeResponse resp2 = new FakeResponse();
    JpaTransactionManager originalTm = tm();
    JpaTransactionManager spyTm = spy(originalTm);
    setJpaTm(() -> spyTm);
    try {
      new SyncRemoteCacheAction(lockHandler, resp2, Optional.of(jedisClient), XAP_LENGTH).run();
    } finally {
      setJpaTm(() -> originalTm);
    }

    assertThat(resp2.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("expired-to-xap.tld", newerXap)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    verify(spyTm, times(1)).query(anyString(), eq(Domain.class));
    verify(spyTm).loadByKeys(ImmutableSet.of(newerXap.createVKey()));
  }

  @Test
  void test_syncDomains_supersededDeletedNotInBatch_loadsOnlyMissingReplacementViaLoadByKeys() {
    Instant t1Del = START_TIME.minus(Duration.ofDays(4));
    Domain oldDeleted = persistDeletedDomain("missing-winner.tld", t1Del);
    clock.advanceBy(Duration.ofDays(1));
    Domain liveSuccessor = persistActiveDomain("missing-winner.tld");
    assertThat(liveSuccessor.getRepoId()).isNotEqualTo(oldDeleted.getRepoId());

    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    clearInvocations(jedisClient);

    // Later batch contains a superseded deleted row whose winner is NOT in the batch, an
    // unsuperseded deleted row already in the batch, and an active row.
    clock.advanceBy(Duration.ofDays(1));
    persistResource(oldDeleted.asBuilder().setLastEppUpdateTime(t1Del).build());
    clock.advanceOneMilli();
    Domain unsupersededDeleted = persistDeletedDomain("unsuperseded-deleted.tld", START_TIME);
    clock.advanceOneMilli();
    Domain activeDomain = persistActiveDomain("fresh-active.tld");

    FakeResponse resp2 = new FakeResponse();
    JpaTransactionManager originalTm = tm();
    JpaTransactionManager spyTm = spy(originalTm);
    setJpaTm(() -> spyTm);
    try {
      new SyncRemoteCacheAction(lockHandler, resp2, Optional.of(jedisClient), XAP_LENGTH).run();
    } finally {
      setJpaTm(() -> originalTm);
    }

    assertThat(resp2.getStatus()).isEqualTo(SC_OK);
    assertThat(resp2.getPayload()).contains("Synced 3 domains");
    verify(jedisClient)
        .setAll(
            ImmutableList.of(
                expectedDomainResource("missing-winner.tld", liveSuccessor),
                expectedDomainResource("unsuperseded-deleted.tld", unsupersededDeleted),
                expectedDomainResource("fresh-active.tld", activeDomain)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
    // Only the single missing replacement key should be loaded via loadByKeys; the unsuperseded
    // deleted row is already in the batch and must not be reloaded.
    verify(spyTm, times(1)).query(anyString(), eq(Domain.class));
    verify(spyTm).loadByKeys(ImmutableSet.of(liveSuccessor.createVKey()));
  }

  @Test
  void test_syncDomains_supersededExpiredWinnerNotInBatch_evictsWithoutLoadByKeys() {
    Instant olderExpiredDel = START_TIME.minus(Duration.ofDays(30));
    Domain olderExpired = persistDeletedDomain("both-expired.tld", olderExpiredDel);
    clock.advanceBy(Duration.ofDays(1));
    Instant newerExpiredDel = START_TIME.minus(Duration.ofDays(20));
    Domain newerExpired = persistDeletedDomain("both-expired.tld", newerExpiredDel);
    assertThat(newerExpired.getRepoId()).isNotEqualTo(olderExpired.getRepoId());

    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of("both-expired.tld"));
    verify(jedisClient).setAll(ImmutableList.of());
    clearInvocations(jedisClient);

    // Later batch: resaving olderExpired when newerExpired is also past the retention window
    // must still evict the domain without fetching newerExpired via loadByKeys.
    clock.advanceBy(Duration.ofDays(1));
    persistResource(olderExpired.asBuilder().setLastEppUpdateTime(olderExpiredDel).build());
    FakeResponse resp2 = new FakeResponse();
    JpaTransactionManager originalTm = tm();
    JpaTransactionManager spyTm = spy(originalTm);
    setJpaTm(() -> spyTm);
    try {
      new SyncRemoteCacheAction(lockHandler, resp2, Optional.of(jedisClient), XAP_LENGTH).run();
    } finally {
      setJpaTm(() -> originalTm);
    }

    assertThat(resp2.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of("both-expired.tld"));
    verify(jedisClient).setAll(ImmutableList.of());
    verify(spyTm, times(1)).query(anyString(), eq(Domain.class));
    verify(spyTm, never()).loadByKeys(any());
  }

  @Test
  void test_syncDomains_supersededExpiredDeletedResaved_doesNotDeleteLiveSuccessor() {
    Instant expiredDel = START_TIME.minus(Duration.ofDays(20));
    Domain expiredDeleted = persistDeletedDomain("expired-old.tld", expiredDel);
    clock.advanceBy(Duration.ofDays(1));
    Domain liveSuccessor = persistActiveDomain("expired-old.tld");
    assertThat(liveSuccessor.getRepoId()).isNotEqualTo(expiredDeleted.getRepoId());

    action.run();
    clearInvocations(jedisClient);

    // Resaving the expired old row must not evict liveSuccessor from Valkey.
    clock.advanceBy(Duration.ofDays(1));
    persistResource(expiredDeleted.asBuilder().setLastEppUpdateTime(expiredDel).build());
    FakeResponse resp2 = new FakeResponse();
    new SyncRemoteCacheAction(lockHandler, resp2, Optional.of(jedisClient), XAP_LENGTH).run();

    assertThat(resp2.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient)
        .setAll(ImmutableList.of(expectedDomainResource("expired-old.tld", liveSuccessor)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());
  }

  @Test
  void test_syncDomains_rapidRecreationAndDeletion_transitionsCacheState() {
    // Run 1: Deleted at START_TIME - 1d
    Instant t1Del = START_TIME.minus(Duration.ofDays(1));
    Domain v1 =
        persistResource(
            persistActiveDomain("cycle-sync.tld")
                .asBuilder()
                .setCreationTimeForTest(START_TIME.minus(Duration.ofDays(7)))
                .setDeletionTime(t1Del)
                .build());
    action.run();
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of(expectedDomainResource("cycle-sync.tld", v1)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());

    // Run 2: Re-registered at START_TIME + 2d as a new Domain row with a distinct repoId
    clock.advanceBy(Duration.ofDays(2));
    clearInvocations(jedisClient);
    Instant t2Create = START_TIME.plus(Duration.ofDays(2));
    Domain v2 = persistActiveDomain("cycle-sync.tld");
    assertThat(v2.getRepoId()).isNotEqualTo(v1.getRepoId());
    FakeResponse resp2 = new FakeResponse();
    new SyncRemoteCacheAction(lockHandler, resp2, Optional.of(jedisClient), XAP_LENGTH).run();
    assertThat(resp2.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of(expectedDomainResource("cycle-sync.tld", v2)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());

    // Run 3: Deleted again at t2Create + 6d -> new TTL
    clock.advanceBy(Duration.ofDays(6));
    clearInvocations(jedisClient);
    Instant t3Del = t2Create.plus(Duration.ofDays(6));
    Domain v3 = persistResource(v2.asBuilder().setDeletionTime(t3Del).build());
    FakeResponse resp3 = new FakeResponse();
    new SyncRemoteCacheAction(lockHandler, resp3, Optional.of(jedisClient), XAP_LENGTH).run();
    assertThat(resp3.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of(expectedDomainResource("cycle-sync.tld", v3)));
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of());

    // Run 4: Updated after XAP window has already elapsed -> purged from remote cache
    clock.advanceBy(Duration.ofDays(11));
    clearInvocations(jedisClient);
    persistResource(v3.asBuilder().setLastEppUpdateTime(t3Del).build());
    FakeResponse resp4 = new FakeResponse();
    new SyncRemoteCacheAction(lockHandler, resp4, Optional.of(jedisClient), XAP_LENGTH).run();
    assertThat(resp4.getStatus()).isEqualTo(SC_OK);
    verify(jedisClient).setAll(ImmutableList.of());
    verify(jedisClient).deleteAll(Domain.class, ImmutableList.of("cycle-sync.tld"));
  }
}
