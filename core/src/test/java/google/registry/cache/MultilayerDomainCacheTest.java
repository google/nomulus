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

package google.registry.cache;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.END_INSTANT;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import google.registry.model.domain.Domain;
import google.registry.model.domain.GracePeriod;
import google.registry.model.domain.rgp.GracePeriodStatus;
import google.registry.model.tld.Tld;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.DatabaseHelper;
import google.registry.testing.FakeClock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Tests for {@link MultilayerDomainCache}. */
public class MultilayerDomainCacheTest {

  private static final Instant START_TIME = Instant.parse("2025-01-01T00:00:00Z");
  private static final Duration XAP_LENGTH = Duration.ofDays(10);
  private final FakeClock clock = new FakeClock(START_TIME);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  private final SimplifiedJedisClient jedisClient = mock(SimplifiedJedisClient.class);
  private final CacheMetrics cacheMetrics = mock(CacheMetrics.class);
  private MultilayerDomainCache cache;

  @BeforeEach
  void beforeEach() {
    cache = new MultilayerDomainCache(jedisClient, clock, cacheMetrics, XAP_LENGTH);
    createTld("tld");
  }

  private static SimplifiedJedisClient.JedisResource<Domain> expectedDomainResource(
      String domainName, Domain domain) {
    Instant expirationTime =
        domain.getDeletionTime().equals(END_INSTANT)
            ? END_INSTANT
            : domain.getDeletionTime().plus(XAP_LENGTH);
    return new SimplifiedJedisClient.JedisResource<>(domainName, domain, expirationTime);
  }

  @Test
  void testLoad_fromDatabase_populatesCaches() {
    Domain domain = persistActiveDomain("example.tld");
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);

    // We should have filled the caches after one attempt to load from Valkey
    verify(jedisClient).get(Domain.class, "example.tld");
    verify(jedisClient).set(expectedDomainResource("example.tld", domain));
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);

    // Further loads hit the local cache
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.LOCAL);
    verifyNoMoreInteractions(jedisClient);
    verifyNoMoreInteractions(cacheMetrics);
  }

  @Test
  void testLoad_fromValkey() {
    // Note: we don't save the domain to SQL
    Domain domain = DatabaseHelper.newDomain("example.tld");
    // We hit the Valkey cache first
    when(jedisClient.get(Domain.class, "example.tld")).thenReturn(Optional.of(domain));
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.REMOTE);
    verifyNoMoreInteractions(cacheMetrics);
  }

  @Test
  void testSkipsTestTld() {
    persistResource(Tld.get("tld").asBuilder().setTldType(Tld.TldType.TEST).build());

    Domain domain = persistActiveDomain("example.tld");
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);

    // We don't populate either the remote or local cache because it's prober data.
    verify(jedisClient).get(Domain.class, "example.tld");
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);
    verifyNoMoreInteractions(jedisClient, cacheMetrics);

    // A second lookup must not hit localCache (still MISS to DB).
    clearInvocations(jedisClient, cacheMetrics);
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);
    verify(jedisClient).get(Domain.class, "example.tld");
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);
    verifyNoMoreInteractions(jedisClient, cacheMetrics);

    // Even if a TEST-TLD domain is returned from Valkey, it must not be promoted into localCache.
    clearInvocations(jedisClient, cacheMetrics);
    when(jedisClient.get(Domain.class, "example.tld")).thenReturn(Optional.of(domain));
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);
    verify(jedisClient, times(2)).get(Domain.class, "example.tld");
    verify(cacheMetrics, times(2)).recordLookup("Domain", CacheMetrics.CacheHitType.REMOTE);
    verifyNoMoreInteractions(jedisClient, cacheMetrics);
  }

  @Test
  void testLoad_missing() {
    assertThat(cache.loadByDomainName("nonexistent.tld")).isEmpty();
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS_NONEXISTENT);
    verifyNoMoreInteractions(cacheMetrics);
  }

  @Test
  void testLoad_filtersOutDeletedDomain() {
    Domain domain =
        persistActiveDomain("example.tld")
            .asBuilder()
            .setDeletionTime(clock.now().plus(Duration.ofDays(1)))
            .build();
    when(jedisClient.get(Domain.class, "example.tld")).thenReturn(Optional.of(domain));
    assertThat(cache.loadByDomainName("example.tld")).hasValue(domain);

    clock.advanceBy(Duration.ofDays(2));
    assertThat(cache.loadByDomainName("example.tld")).isEmpty();
  }

  @Test
  void testLoad_projectsToCurrentTime() {
    Domain domain =
        persistActiveDomain("example.tld")
            .asBuilder()
            .addGracePeriod(
                GracePeriod.create(
                    GracePeriodStatus.ADD,
                    "example.tld",
                    clock.now().plus(Duration.ofDays(5)),
                    "TheRegistrar",
                    null))
            .build();
    when(jedisClient.get(Domain.class, "example.tld")).thenReturn(Optional.of(domain));
    assertThat(cache.loadByDomainName("example.tld").get().getGracePeriods())
        .containsExactlyElementsIn(domain.getGracePeriods());

    clock.advanceBy(Duration.ofDays(10));
    assertThat(cache.loadByDomainName("example.tld").get().getGracePeriods()).isEmpty();
  }

  @Test
  void testLoadIncludingDeleted_includesDeletedDomain() {
    Domain domain =
        persistActiveDomain("example.tld")
            .asBuilder()
            .setDeletionTime(START_TIME.minus(Duration.ofDays(1)))
            .build();
    when(jedisClient.get(Domain.class, "example.tld")).thenReturn(Optional.of(domain));
    assertThat(cache.loadByDomainName("example.tld")).isEmpty();
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.REMOTE);

    // Soft-deleted domains are NOT placed in localCache, so the next lookup hits Valkey REMOTE.
    assertThat(cache.loadByDomainNameIncludingDeleted("example.tld")).hasValue(domain);
    verify(jedisClient, times(2)).get(Domain.class, "example.tld");
    verify(cacheMetrics, times(2)).recordLookup("Domain", CacheMetrics.CacheHitType.REMOTE);
    verifyNoMoreInteractions(jedisClient, cacheMetrics);
  }

  @Test
  void testLoadIncludingDeleted_remoteHit_missing_projection_andExactBoundary() {
    // 1. MISS_NONEXISTENT
    assertThat(cache.loadByDomainNameIncludingDeleted("nonexistent.tld")).isEmpty();
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS_NONEXISTENT);

    // 2. Direct REMOTE hit with cloneProjectedAtTime(now) stripping expired grace period
    Instant graceExpiry = START_TIME.plus(Duration.ofDays(5));
    Domain deletedWithGrace =
        persistActiveDomain("grace-deleted.tld")
            .asBuilder()
            .setDeletionTime(START_TIME)
            .addGracePeriod(
                GracePeriod.create(
                    GracePeriodStatus.ADD, "grace-deleted.tld", graceExpiry, "TheRegistrar", null))
            .build();
    when(jedisClient.get(Domain.class, "grace-deleted.tld"))
        .thenReturn(Optional.of(deletedWithGrace));

    // Exact boundary: now == deletionTime -> loadByDomainName is empty, includeDeleted returns it.
    assertThat(cache.loadByDomainName("grace-deleted.tld")).isEmpty();
    Domain atDeletion = cache.loadByDomainNameIncludingDeleted("grace-deleted.tld").orElseThrow();
    assertThat(atDeletion.getGracePeriods()).hasSize(1);

    // Advance past grace expiry: cloneProjectedAtTime strips expired grace period.
    clock.advanceBy(Duration.ofDays(6));
    Domain afterGrace = cache.loadByDomainNameIncludingDeleted("grace-deleted.tld").orElseThrow();
    assertThat(afterGrace.getGracePeriods()).isEmpty();
  }

  @Test
  void testLoad_pendingDeleteDomain_localCacheExpiresAtDeletionTime() {
    Instant deletionTime = START_TIME.plus(Duration.ofMinutes(10));
    Domain pendingDelete = persistDeletedDomain("pending-local.tld", deletionTime);
    assertThat(cache.loadByDomainName("pending-local.tld")).hasValue(pendingDelete);
    verify(jedisClient).set(expectedDomainResource("pending-local.tld", pendingDelete));
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);

    // Before deletionTime (5m < 10m): hits localCache.
    clearInvocations(jedisClient, cacheMetrics);
    clock.advanceBy(Duration.ofMinutes(5));
    assertThat(cache.loadByDomainName("pending-local.tld")).hasValue(pendingDelete);
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.LOCAL);
    verifyNoMoreInteractions(jedisClient);

    // At exact deletionTime (10m): localCache entry expires and reads Valkey/DB.
    clearInvocations(jedisClient, cacheMetrics);
    clock.advanceBy(Duration.ofMinutes(5));
    when(jedisClient.get(Domain.class, "pending-local.tld")).thenReturn(Optional.of(pendingDelete));
    assertThat(cache.loadByDomainName("pending-local.tld")).isEmpty();
    verify(jedisClient).get(Domain.class, "pending-local.tld");
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.REMOTE);
  }

  @Test
  void testLoadIncludingDeleted_expiredDeletedDomain_notCachedLocallyOrInValkey() {
    Domain expired =
        persistDeletedDomain("expired-local.tld", START_TIME.minus(Duration.ofDays(11)));
    assertThat(cache.loadByDomainNameIncludingDeleted("expired-local.tld")).hasValue(expired);
    verify(jedisClient).get(Domain.class, "expired-local.tld");
    verify(jedisClient, never()).set(any());
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);

    // Second lookup must NOT hit localCache (still misses to DB).
    clearInvocations(jedisClient, cacheMetrics);
    assertThat(cache.loadByDomainNameIncludingDeleted("expired-local.tld")).hasValue(expired);
    verify(jedisClient).get(Domain.class, "expired-local.tld");
    verify(jedisClient, never()).set(any());
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);

    // If re-registered later, the same warm cache immediately sees the new live domain.
    clearInvocations(jedisClient, cacheMetrics);
    clock.advanceOneMilli();
    Domain live = persistActiveDomain("expired-local.tld");
    assertThat(cache.loadByDomainName("expired-local.tld")).hasValue(live);
    verify(jedisClient).set(expectedDomainResource("expired-local.tld", live));
  }

  @Test
  void testLoad_deletionTimeBeyondOneHour_localCacheCappedAtOneHour() {
    Domain domain = persistDeletedDomain("capped-local.tld", START_TIME.plus(Duration.ofHours(2)));
    assertThat(cache.loadByDomainName("capped-local.tld")).hasValue(domain);
    verify(jedisClient).get(Domain.class, "capped-local.tld");
    verify(jedisClient).set(expectedDomainResource("capped-local.tld", domain));
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);

    // Before 1h cap (+59m < 1h, while deletionTime is still 61m away): hits localCache.
    clearInvocations(jedisClient, cacheMetrics);
    clock.advanceBy(Duration.ofMinutes(59));
    assertThat(cache.loadByDomainName("capped-local.tld")).hasValue(domain);
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.LOCAL);
    verifyNoMoreInteractions(jedisClient, cacheMetrics);

    // At 1h cap (+60m, while deletionTime is still 1h away): expires from localCache and hits
    // Valkey REMOTE.
    clearInvocations(jedisClient, cacheMetrics);
    clock.advanceBy(Duration.ofMinutes(1));
    when(jedisClient.get(Domain.class, "capped-local.tld")).thenReturn(Optional.of(domain));
    assertThat(cache.loadByDomainName("capped-local.tld")).hasValue(domain);
    verify(jedisClient).get(Domain.class, "capped-local.tld");
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.REMOTE);
    verifyNoMoreInteractions(jedisClient, cacheMetrics);
  }

  @Test
  void testLoadIncludingDeleted_recentlyDeletedDomain_populatesValkeyWithCalculatedTtl() {
    Instant deletionTime = START_TIME.minus(Duration.ofDays(2));
    Domain domain = persistDeletedDomain("xap.tld", deletionTime);

    assertThat(cache.loadByDomainNameIncludingDeleted("xap.tld")).hasValue(domain);

    verify(jedisClient).get(Domain.class, "xap.tld");
    verify(jedisClient).set(expectedDomainResource("xap.tld", domain));
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);
  }

  @Test
  void testLoad_pendingDeleteDomain_populatesValkeyThroughEndOfXap() {
    Instant futureDeletionTime = START_TIME.plus(Duration.ofDays(5));
    Domain pendingDeleteDomain = persistDeletedDomain("pending-del.tld", futureDeletionTime);

    assertThat(cache.loadByDomainName("pending-del.tld")).hasValue(pendingDeleteDomain);

    verify(jedisClient).get(Domain.class, "pending-del.tld");
    verify(jedisClient)
        .set(
            new SimplifiedJedisClient.JedisResource<>(
                "pending-del.tld", pendingDeleteDomain, futureDeletionTime.plus(XAP_LENGTH)));
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);
  }

  @Test
  void testLoadIncludingDeleted_softDeleted_pastXapWindow_doesNotPersistToValkey() {
    Domain domain = persistDeletedDomain("past-xap.tld", START_TIME.minus(Duration.ofDays(11)));

    assertThat(cache.loadByDomainNameIncludingDeleted("past-xap.tld")).hasValue(domain);

    verify(jedisClient).get(Domain.class, "past-xap.tld");
    verify(jedisClient, never()).set(any());
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);
  }

  @Test
  void testLoadIncludingDeleted_softDeleted_testTld_doesNotPersistToValkey() {
    persistResource(Tld.get("tld").asBuilder().setTldType(Tld.TldType.TEST).build());

    Domain domain = persistDeletedDomain("test-tld.tld", START_TIME.minus(Duration.ofDays(2)));

    assertThat(cache.loadByDomainNameIncludingDeleted("test-tld.tld")).hasValue(domain);

    verify(jedisClient).get(Domain.class, "test-tld.tld");
    verify(jedisClient, never()).set(any());
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);
  }

  @Test
  void testShouldPersistToRemoteCache_and_getExpirationTime_boundaries() {
    // 1. Active domain (END_INSTANT clamped) and future pending-delete
    Domain activeDomain = persistActiveDomain("active.tld");
    assertThat(cache.shouldPersistToRemoteCache(activeDomain, START_TIME)).isTrue();
    assertThat(cache.getExpirationTime(activeDomain)).isEqualTo(END_INSTANT);
    Instant futureDeletion = START_TIME.plus(Duration.ofDays(3));
    Domain pendingDeleteDomain = persistDeletedDomain("pending-del.tld", futureDeletion);
    assertThat(cache.shouldPersistToRemoteCache(pendingDeleteDomain, START_TIME)).isTrue();
    assertThat(cache.getExpirationTime(pendingDeleteDomain))
        .isEqualTo(futureDeletion.plus(XAP_LENGTH));

    // 2. Boundary: deletionTime == START_TIME
    Domain deletedAtNow = persistDeletedDomain("del-now.tld", START_TIME);
    assertThat(cache.shouldPersistToRemoteCache(deletedAtNow, START_TIME)).isTrue();
    assertThat(cache.getExpirationTime(deletedAtNow)).isEqualTo(START_TIME.plus(XAP_LENGTH));

    // 3. Boundary: deletionTime == START_TIME - 10d + 1ms (strictly inside 10d window)
    Instant insideWindow = START_TIME.minus(XAP_LENGTH).plusMillis(1);
    Domain deletedInsideWindow = persistDeletedDomain("inside.tld", insideWindow);
    assertThat(cache.shouldPersistToRemoteCache(deletedInsideWindow, START_TIME)).isTrue();
    assertThat(cache.getExpirationTime(deletedInsideWindow))
        .isEqualTo(insideWindow.plus(XAP_LENGTH));

    // 4. Boundary: deletionTime == START_TIME - 10d (exact edge of 10d window)
    Instant exactEdge = START_TIME.minus(XAP_LENGTH);
    Domain deletedExactEdge = persistDeletedDomain("exact-edge.tld", exactEdge);
    assertThat(cache.shouldPersistToRemoteCache(deletedExactEdge, START_TIME)).isFalse();
    assertThat(cache.getExpirationTime(deletedExactEdge)).isEqualTo(exactEdge.plus(XAP_LENGTH));

    // 5. Boundary: deletionTime == START_TIME - 10d - 1ms (strictly outside window)
    Instant outsideWindow = START_TIME.minus(XAP_LENGTH).minusMillis(1);
    Domain deletedOutsideWindow = persistDeletedDomain("outside.tld", outsideWindow);
    assertThat(cache.shouldPersistToRemoteCache(deletedOutsideWindow, START_TIME)).isFalse();
    assertThat(cache.getExpirationTime(deletedOutsideWindow))
        .isEqualTo(outsideWindow.plus(XAP_LENGTH));

    // 6. Custom length constructor (15 days)
    MultilayerDomainCache customCache =
        new MultilayerDomainCache(jedisClient, clock, cacheMetrics, Duration.ofDays(15));
    Instant twelveDaysAgo = START_TIME.minus(Duration.ofDays(12));
    Domain deletedTwelveDaysAgo = persistDeletedDomain("twelve-days.tld", twelveDaysAgo);
    // In default 10-day cache: expired
    assertThat(cache.shouldPersistToRemoteCache(deletedTwelveDaysAgo, START_TIME)).isFalse();
    assertThat(cache.getExpirationTime(deletedTwelveDaysAgo))
        .isEqualTo(twelveDaysAgo.plus(XAP_LENGTH));
    // In custom 15-day cache: still within window
    assertThat(customCache.shouldPersistToRemoteCache(deletedTwelveDaysAgo, START_TIME)).isTrue();
    assertThat(customCache.getExpirationTime(deletedTwelveDaysAgo))
        .isEqualTo(twelveDaysAgo.plus(Duration.ofDays(15)));
  }

  @Test
  void testRapidRecreationAndDeletionCycle_singleWarmCacheImmediatelyReflectsReRegistration() {
    // 1. Initial soft deletion within retention window on a single warm cache instance
    Instant t1Del = START_TIME.minus(Duration.ofDays(2));
    Domain domainV1 =
        persistResource(
            persistDeletedDomain("cycle.tld", t1Del)
                .asBuilder()
                .setCreationTimeForTest(START_TIME.minus(Duration.ofDays(8)))
                .build());

    assertThat(cache.loadByDomainNameIncludingDeleted("cycle.tld")).hasValue(domainV1);
    verify(jedisClient).set(expectedDomainResource("cycle.tld", domainV1));
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);

    // 2. Domain re-registered as a distinct active Domain row and updated in Valkey
    clearInvocations(jedisClient, cacheMetrics);
    clock.advanceBy(Duration.ofMinutes(1));
    Domain domainV2 = persistActiveDomain("cycle.tld");
    assertThat(domainV2.getRepoId()).isNotEqualTo(domainV1.getRepoId());
    when(jedisClient.get(Domain.class, "cycle.tld")).thenReturn(Optional.of(domainV2));

    // Same warm cache instance must NOT serve stale soft-deleted domainV1 from localCache;
    // it hits Valkey REMOTE and immediately observes active domainV2.
    assertThat(cache.loadByDomainNameIncludingDeleted("cycle.tld")).hasValue(domainV2);
    assertThat(cache.loadByDomainName("cycle.tld")).hasValue(domainV2);
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.REMOTE);
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.LOCAL);

    // 3. Domain deleted again -> after localCache expires (> 1h), loads new deletionTime & TTL
    clearInvocations(jedisClient, cacheMetrics);
    Instant t3Del = START_TIME.plus(Duration.ofDays(6));
    clock.setTo(t3Del.plus(Duration.ofDays(1)));
    Domain domainV3 = persistResource(domainV2.asBuilder().setDeletionTime(t3Del).build());
    when(jedisClient.get(Domain.class, "cycle.tld")).thenReturn(Optional.empty());

    assertThat(cache.loadByDomainNameIncludingDeleted("cycle.tld")).hasValue(domainV3);
    verify(jedisClient).set(expectedDomainResource("cycle.tld", domainV3));
    verify(cacheMetrics).recordLookup("Domain", CacheMetrics.CacheHitType.MISS);
  }
}
