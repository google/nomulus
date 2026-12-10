// Copyright 2022 The Nomulus Authors. All Rights Reserved.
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

package google.registry.model;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.assertDetachedFromEntityManager;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistActiveHost;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedHost;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.minusDays;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import google.registry.model.domain.Domain;
import google.registry.model.domain.GracePeriod;
import google.registry.model.domain.rgp.GracePeriodStatus;
import google.registry.model.host.Host;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.FakeClock;
import google.registry.testing.TestCacheExtension;
import java.time.Duration;
import java.time.Instant;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link ForeignKeyUtils}. */
class ForeignKeyUtilsTest {

  private static final Instant START_TIME = Instant.parse("2024-03-27T10:15:30.105Z");
  private final FakeClock fakeClock = new FakeClock(START_TIME);

  @RegisterExtension
  public final JpaIntegrationTestExtension jpaIntegrationTestExtension =
      new JpaTestExtensions.Builder().withClock(fakeClock).buildIntegrationTestExtension();

  @RegisterExtension
  public final TestCacheExtension testCacheExtension =
      new TestCacheExtension.Builder()
          .withForeignKeyRepoIdCache(Duration.ofDays(1))
          .withForeignKeyResourceCache(Duration.ofDays(1))
          .build();

  @BeforeEach
  void setUp() {
    createTld("com");
  }

  @Test
  void testSuccess_loadHostKey() {
    Host host = persistActiveHost("ns1.example.com");
    assertThat(ForeignKeyUtils.loadKey(Host.class, "ns1.example.com", fakeClock.now()))
        .hasValue(host.createVKey());
  }

  @Test
  void testSuccess_loadDomainKey() {
    Domain domain = persistActiveDomain("example.com");
    assertThat(ForeignKeyUtils.loadKey(Domain.class, "example.com", fakeClock.now()))
        .hasValue(domain.createVKey());
  }

  @Test
  void testSuccess_loadKeyMostRecentResource() {
    Host host = persistActiveHost("ns1.example.com");
    persistResource(host.asBuilder().setDeletionTime(minusDays(fakeClock.now(), 1)).build());
    fakeClock.advanceOneMilli();
    Host newHost = persistActiveHost("ns1.example.com");
    assertThat(ForeignKeyUtils.loadKey(Host.class, "ns1.example.com", fakeClock.now()))
        .hasValue(newHost.createVKey());
  }

  @Test
  void testSuccess_loadKeyNonexistentForeignKey_returnsNull() {
    assertThat(ForeignKeyUtils.loadKey(Host.class, "ns1.example.com", fakeClock.now())).isEmpty();
  }

  @Test
  void testSuccess_loadKeyDeletedForeignKey_returnsNull() {
    Host host = persistActiveHost("ns1.example.com");
    persistResource(host.asBuilder().setDeletionTime(minusDays(fakeClock.now(), 1)).build());
    assertThat(ForeignKeyUtils.loadKey(Host.class, "ns1.example.com", fakeClock.now())).isEmpty();
  }

  @Test
  void testSuccess_mostRecentKeySoftDeleted_returnsNull() {
    Host host1 = persistActiveHost("ns1.example.com");
    fakeClock.advanceOneMilli();
    persistResource(host1.asBuilder().setDeletionTime(fakeClock.now()).build());
    assertThat(ForeignKeyUtils.loadKey(Host.class, "ns1.example.com", fakeClock.now())).isEmpty();
  }

  @Test
  void testSuccess_batchLoadKeys_skipsDeletedAndNonexistent() {
    Host host1 = persistActiveHost("ns1.example.com");
    Host host2 = persistActiveHost("ns2.example.com");
    persistResource(host2.asBuilder().setDeletionTime(minusDays(fakeClock.now(), 1)).build());
    assertThat(
            ForeignKeyUtils.loadKeys(
                Host.class,
                ImmutableList.of("ns1.example.com", "ns2.example.com", "ns3.example.com"),
                fakeClock.now()))
        .containsExactlyEntriesIn(ImmutableMap.of("ns1.example.com", host1.createVKey()));
    persistResource(host1.asBuilder().setDeletionTime(fakeClock.now()).build());
    fakeClock.advanceOneMilli();
    Host newHost1 = persistActiveHost("ns1.example.com");
    assertThat(
            ForeignKeyUtils.loadKeysByCacheIfEnabled(
                Host.class,
                ImmutableList.of("ns1.example.com", "ns2.example.com", "ns3.example.com"),
                fakeClock.now()))
        .containsExactlyEntriesIn(ImmutableMap.of("ns1.example.com", newHost1.createVKey()));
  }

  @Test
  void testSuccess_loadHostKeysCached_cacheIsStale() {
    Host host1 = persistActiveHost("ns1.example.com");
    Host host2 = persistActiveHost("ns2.example.com");
    persistResource(host2.asBuilder().setDeletionTime(minusDays(fakeClock.now(), 1)).build());
    assertThat(
            ForeignKeyUtils.loadKeysByCacheIfEnabled(
                Host.class,
                ImmutableList.of("ns1.example.com", "ns2.example.com", "ns3.example.com"),
                fakeClock.now()))
        .containsExactlyEntriesIn(ImmutableMap.of("ns1.example.com", host1.createVKey()));
    persistResource(host1.asBuilder().setDeletionTime(fakeClock.now()).build());
    fakeClock.advanceOneMilli();
    persistActiveHost("ns1.example.com");
    // Even though a new host1 is now live, the cache still returns the VKey to the old one.
    assertThat(
            ForeignKeyUtils.loadKeysByCacheIfEnabled(
                Host.class,
                ImmutableList.of("ns1.example.com", "ns2.example.com", "ns3.example.com"),
                fakeClock.now()))
        .containsExactlyEntriesIn(ImmutableMap.of("ns1.example.com", host1.createVKey()));
  }

  @Test
  void testSuccess_loadResourcesByCache_skipsDeletedAndNonexistent() {
    Host host1 = persistActiveHost("ns1.example.com");
    Host host2 = persistActiveHost("ns2.example.com");
    persistResource(host2.asBuilder().setDeletionTime(minusDays(fakeClock.now(), 1)).build());
    assertThat(
            ForeignKeyUtils.loadResourcesByCache(
                Host.class,
                ImmutableList.of("ns1.example.com", "ns2.example.com", "ns3.example.com"),
                fakeClock.now()))
        .containsExactlyEntriesIn(ImmutableMap.of("ns1.example.com", host1));
  }

  @Test
  void testSuccess_loadResourceByCacheIncludingDeleted_includesDeletedDomain() {
    Domain activeDomain = persistActiveDomain("active.com");
    Domain deletedDomain =
        persistResource(
            persistActiveDomain("deleted.com")
                .asBuilder()
                .setDeletionTime(minusDays(START_TIME, 1))
                .build());
    assertThat(ForeignKeyUtils.loadResourceByCache(Domain.class, "active.com", START_TIME))
        .hasValue(activeDomain);
    assertThat(ForeignKeyUtils.loadResourceByCache(Domain.class, "deleted.com", START_TIME))
        .isEmpty();
    assertThat(
            ForeignKeyUtils.loadResourceByCacheIncludingDeleted(
                Domain.class, "active.com", START_TIME))
        .hasValue(activeDomain);
    assertThat(
            ForeignKeyUtils.loadResourceByCacheIncludingDeleted(
                Domain.class, "deleted.com", START_TIME))
        .hasValue(deletedDomain);
    assertThat(
            ForeignKeyUtils.loadResourceByCacheIncludingDeleted(
                Domain.class, "nonexistent.com", START_TIME))
        .isEmpty();
  }

  @Test
  void testSuccess_loadResourceByCacheIncludingDeleted_exactDeletionBoundaryAndProjection() {
    Domain baseDomain = persistActiveDomain("boundary.com");
    Domain domain =
        persistResource(
            baseDomain
                .asBuilder()
                .setDeletionTime(START_TIME)
                .addGracePeriod(
                    GracePeriod.createWithoutBillingEvent(
                        GracePeriodStatus.ADD,
                        baseDomain.getRepoId(),
                        START_TIME.plus(Duration.ofDays(2)),
                        "TheRegistrar"))
                .build());
    // At exact deletionTime == now: active load omits it, includeDeleted returns it with ADD grace.
    assertThat(ForeignKeyUtils.loadResourceByCache(Domain.class, "boundary.com", START_TIME))
        .isEmpty();
    Domain atDeletion =
        ForeignKeyUtils.loadResourceByCacheIncludingDeleted(
                Domain.class, "boundary.com", START_TIME)
            .orElseThrow();
    assertThat(atDeletion.getRepoId()).isEqualTo(domain.getRepoId());
    assertThat(atDeletion.getGracePeriods()).hasSize(1);

    // After grace period expires: cloneProjectedAtTime strips the expired grace period.
    Domain afterGraceExpiry =
        ForeignKeyUtils.loadResourceByCacheIncludingDeleted(
                Domain.class, "boundary.com", START_TIME.plus(Duration.ofDays(3)))
            .orElseThrow();
    assertThat(afterGraceExpiry.getGracePeriods()).isEmpty();
  }

  @Test
  void testSuccess_loadMostRecentResourceObjects_multiKeyDomains() {
    Domain active = persistActiveDomain("active.com");
    Domain deleted = persistDeletedDomain("deleted.com", minusDays(START_TIME, 1));

    persistDeletedDomain("recreated.com", minusDays(START_TIME, 5));
    fakeClock.advanceOneMilli();
    Domain recreatedActive = persistActiveDomain("recreated.com");

    persistDeletedDomain("redeleted.com", minusDays(START_TIME, 20));
    fakeClock.advanceOneMilli();
    Domain newerDeleted = persistDeletedDomain("redeleted.com", minusDays(START_TIME, 2));

    ImmutableList<String> keys =
        ImmutableList.of(
            "active.com", "deleted.com", "recreated.com", "redeleted.com", "nonexistent.com");
    ImmutableMap<String, Domain> expected =
        ImmutableMap.of(
            "active.com", active,
            "deleted.com", deleted,
            "recreated.com", recreatedActive,
            "redeleted.com", newerDeleted);

    assertThat(ForeignKeyUtils.loadMostRecentResourceObjects(Domain.class, keys, false))
        .containsExactlyEntriesIn(expected);
    assertThat(ForeignKeyUtils.loadMostRecentResourceObjects(Domain.class, keys, true))
        .containsExactlyEntriesIn(expected);
  }

  @Test
  void testSuccess_loadMostRecentResourceObjects_multiKeyHosts() {
    Host active = persistActiveHost("ns1.example.com");
    Host deleted = persistDeletedHost("ns2.example.com", minusDays(START_TIME, 1));
    persistDeletedHost("ns3.example.com", minusDays(START_TIME, 5));
    fakeClock.advanceOneMilli();
    Host recreated = persistActiveHost("ns3.example.com");

    assertThat(
            ForeignKeyUtils.loadMostRecentResourceObjects(
                Host.class,
                ImmutableList.of(
                    "ns1.example.com", "ns2.example.com", "ns3.example.com", "ns4.example.com"),
                false))
        .containsExactlyEntriesIn(
            ImmutableMap.of(
                "ns1.example.com", active,
                "ns2.example.com", deleted,
                "ns3.example.com", recreated));
  }

  @Test
  void testSuccess_loadMostRecentResourceObjects_emptyKeys_returnsEmptyMap() {
    assertThat(
            ForeignKeyUtils.loadMostRecentResourceObjects(Domain.class, ImmutableList.of(), false))
        .isEmpty();
  }

  @Test
  void testSuccess_loadMostRecentResourceObjects_batchesChildCollectionFetches() {
    ImmutableList<String> domainNames =
        ImmutableList.of("batch1.com", "batch2.com", "batch3.com", "batch4.com");
    ImmutableMap.Builder<String, Domain> expectedBuilder = new ImmutableMap.Builder<>();
    for (String domainName : domainNames) {
      Domain base = persistActiveDomain(domainName);
      Domain withGracePeriod =
          persistResource(
              base.asBuilder()
                  .addGracePeriod(
                      GracePeriod.createWithoutBillingEvent(
                          GracePeriodStatus.ADD,
                          base.getRepoId(),
                          START_TIME.plus(Duration.ofDays(5)),
                          "TheRegistrar"))
                  .build());
      expectedBuilder.put(domainName, withGracePeriod);
    }
    ImmutableMap<String, Domain> expected = expectedBuilder.buildOrThrow();

    tm().transact(
            () -> {
              Statistics stats =
                  tm().getEntityManager()
                      .getEntityManagerFactory()
                      .unwrap(SessionFactory.class)
                      .getStatistics();
              boolean wasEnabled = stats.isStatisticsEnabled();
              stats.setStatisticsEnabled(true);
              stats.clear();
              try {
                ImmutableMap<String, Domain> loaded =
                    ForeignKeyUtils.loadMostRecentResourceObjects(Domain.class, domainNames, false);
                // 1 query for Domain + 3 batched queries for its eager child collections
                // (DomainHost, GracePeriod, DelegationSignerData), rather than 1 + 3 * N.
                assertThat(stats.getPrepareStatementCount()).isEqualTo(4);
                loaded.values().forEach(domain -> assertDetachedFromEntityManager(domain));
                assertThat(loaded).containsExactlyEntriesIn(expected);
              } finally {
                stats.setStatisticsEnabled(wasEnabled);
              }
            });
  }
}
