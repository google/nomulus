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
import static google.registry.model.ImmutableObjectSubject.assertAboutImmutableObjects;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistActiveHost;
import static google.registry.testing.DatabaseHelper.persistActiveSubordinateHost;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.util.DateTimeUtils.END_INSTANT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import google.registry.model.EppResource;
import google.registry.model.domain.Domain;
import google.registry.model.domain.GracePeriod;
import google.registry.model.domain.rgp.GracePeriodStatus;
import google.registry.model.domain.secdns.DomainDsData;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.host.Host;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.FakeClock;
import io.github.ss_bhatt.testcontainers.valkey.ValkeyContainer;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.RedisClient;

/** Tests for {@link SimplifiedJedisClient}. */
@Testcontainers
public class SimplifiedJedisClientTest {

  @Container private static final ValkeyContainer valkey = new ValkeyContainer();

  private static final Instant START_TIME = Instant.parse("2025-01-01T00:00:00.000Z");
  private final FakeClock fakeClock = new FakeClock(START_TIME);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(fakeClock).buildIntegrationTestExtension();

  @BeforeEach
  void beforeEach() {
    createTld("tld");
  }

  @Test
  void testClient_roundTrip_domain() {
    Domain domain = persistActiveDomain("example.tld");
    SimplifiedJedisClient client = createJedisClient();
    client.set(new SimplifiedJedisClient.JedisResource<>("example.tld", domain));
    // dsData and gracePeriods get serialized as null instead of the empty set, which is fine
    assertAboutImmutableObjects()
        .that(client.get(Domain.class, "example.tld").get())
        .isEqualExceptFields(domain, "dsData", "gracePeriods", "nsHosts");
  }

  @Test
  void testClient_roundTrip_host() {
    Domain domain = persistActiveDomain("example.tld");
    Host host = persistActiveSubordinateHost("ns1.example.tld", domain);
    SimplifiedJedisClient client = createJedisClient();
    client.set(new SimplifiedJedisClient.JedisResource<>("repoId1", host));
    assertThat(client.get(Host.class, "repoId1")).hasValue(host);
  }

  @Test
  void testSet_withExpiration() throws Exception {
    SimplifiedJedisClient client = createJedisClient();
    Domain pendingDelete = persistDeletedDomain("example.tld", fakeClock.now().plusMillis(100));
    client.set(new SimplifiedJedisClient.JedisResource<>("example1.tld", pendingDelete));
    Thread.sleep(101);
    assertThat(client.get(Domain.class, "example1.tld")).isEmpty();
  }

  @Test
  void testPipeline_domain() {
    Domain domain1 = persistActiveDomain("example1.tld");
    Domain domain2 = persistActiveDomain("example2.tld");
    Domain domain3 = persistActiveDomain("example3.tld");
    SimplifiedJedisClient client = createJedisClient();

    client.setAll(
        ImmutableList.of(
            new SimplifiedJedisClient.JedisResource<>("example1.tld", domain1),
            new SimplifiedJedisClient.JedisResource<>("example2.tld", domain2),
            new SimplifiedJedisClient.JedisResource<>("example3.tld", domain3)));

    assertAboutImmutableObjects()
        .that(client.get(Domain.class, "example1.tld").get())
        .isEqualExceptFields(domain1, "dsData", "gracePeriods", "nsHosts");
    assertAboutImmutableObjects()
        .that(client.get(Domain.class, "example2.tld").get())
        .isEqualExceptFields(domain2, "dsData", "gracePeriods", "nsHosts");
    assertAboutImmutableObjects()
        .that(client.get(Domain.class, "example3.tld").get())
        .isEqualExceptFields(domain3, "dsData", "gracePeriods", "nsHosts");
  }

  @Test
  void testPipeline_host() {
    Host host1 = persistActiveHost("ns1.example.tld");
    Host host2 = persistActiveHost("ns2.example.tld");
    Host host3 = persistActiveHost("ns3.example.tld");
    SimplifiedJedisClient client = createJedisClient();

    client.setAll(
        ImmutableList.of(
            new SimplifiedJedisClient.JedisResource<>("repoId1", host1),
            new SimplifiedJedisClient.JedisResource<>("repoId2", host2),
            new SimplifiedJedisClient.JedisResource<>("repoId3", host3)));

    assertThat(client.get(Host.class, "repoId1")).hasValue(host1);
    assertThat(client.get(Host.class, "repoId2")).hasValue(host2);
    assertThat(client.get(Host.class, "repoId3")).hasValue(host3);
  }

  @Test
  void testDelete() {
    Host host1 = persistActiveHost("ns1.example.tld");
    Host host2 = persistActiveHost("ns2.example.tld");
    Host host3 = persistActiveHost("ns3.example.tld");
    SimplifiedJedisClient client = createJedisClient();

    client.setAll(
        ImmutableList.of(
            new SimplifiedJedisClient.JedisResource<>("repoId1", host1),
            new SimplifiedJedisClient.JedisResource<>("repoId2", host2),
            new SimplifiedJedisClient.JedisResource<>("repoId3", host3)));

    client.deleteAll(Host.class, ImmutableList.of("repoId1", "repoId2", "nonexistent"));
    assertThat(client.get(Host.class, "repoId1")).isEmpty();
    assertThat(client.get(Host.class, "repoId2")).isEmpty();
    assertThat(client.get(Host.class, "repoId3")).hasValue(host3);
  }

  @Test
  void testClient_nonexistent() {
    SimplifiedJedisClient domainClient = createJedisClient();
    SimplifiedJedisClient hostClient = createJedisClient();
    assertThat(domainClient.get(Domain.class, "nonexistent.tld")).isEmpty();
    assertThat(hostClient.get(Host.class, "ns1.nonexistent.tld")).isEmpty();
  }

  @Test
  void testSet_softDeletedDomain_withExplicitExpiration_retainedInValkey() {
    RedisClient redisClient = createRedisClient();
    SimplifiedJedisClient client = new SimplifiedJedisClient(redisClient);
    // deletionTime is in the past relative to Valkey's wall clock, proving set() honors the
    // explicit expirationTime rather than falling back to deletionTime.
    Domain softDeletedDomain = persistDeletedDomain("xap-retained.tld", START_TIME);

    client.set(
        new SimplifiedJedisClient.JedisResource<>(
            "xap-retained.tld", softDeletedDomain, END_INSTANT));

    Optional<Domain> cached = client.get(Domain.class, "xap-retained.tld");
    assertThat(cached).isPresent();
    assertAboutImmutableObjects()
        .that(cached.get())
        .isEqualExceptFields(softDeletedDomain, "dsData", "gracePeriods", "nsHosts");
    assertThat(cached.get().getDeletionTime()).isEqualTo(START_TIME);
    assertThat(redisClient.pexpireTime("d_xap-retained.tld".getBytes(UTF_8)))
        .isEqualTo(END_INSTANT.toEpochMilli());
  }

  @Test
  void testSet_softDeletedDomain_withoutExplicitExpiration_evictedImmediately() {
    SimplifiedJedisClient client = createJedisClient();
    Domain softDeletedDomain = persistDeletedDomain("evicted-immediate.tld", START_TIME);

    client.set(
        new SimplifiedJedisClient.JedisResource<>("evicted-immediate.tld", softDeletedDomain));

    assertThat(client.get(Domain.class, "evicted-immediate.tld")).isEmpty();
  }

  @Test
  void testSetAll_mixedResources_pipelineSetsCorrectTtls() {
    RedisClient redisClient = createRedisClient();
    SimplifiedJedisClient client = new SimplifiedJedisClient(redisClient);

    Domain activeDomain = persistActiveDomain("active.tld");
    Domain xapDomain = persistDeletedDomain("xap.tld", START_TIME);
    Instant xapExpiration = END_INSTANT.minus(Duration.ofDays(1));
    Domain expiredDomain = persistDeletedDomain("expired.tld", START_TIME);

    client.setAll(
        ImmutableList.of(
            new SimplifiedJedisClient.JedisResource<>("active.tld", activeDomain, END_INSTANT),
            new SimplifiedJedisClient.JedisResource<>("xap.tld", xapDomain, xapExpiration),
            new SimplifiedJedisClient.JedisResource<>("expired.tld", expiredDomain)));

    Optional<Domain> cachedActive = client.get(Domain.class, "active.tld");
    assertThat(cachedActive).isPresent();
    assertThat(cachedActive.get().getDeletionTime()).isEqualTo(END_INSTANT);
    assertThat(redisClient.pexpireTime("d_active.tld".getBytes(UTF_8)))
        .isEqualTo(END_INSTANT.toEpochMilli());

    Optional<Domain> cachedXap = client.get(Domain.class, "xap.tld");
    assertThat(cachedXap).isPresent();
    assertThat(cachedXap.get().getDeletionTime()).isEqualTo(START_TIME);
    assertThat(redisClient.pexpireTime("d_xap.tld".getBytes(UTF_8)))
        .isEqualTo(xapExpiration.toEpochMilli());

    assertThat(client.get(Domain.class, "expired.tld")).isEmpty();
  }

  @Test
  void testSet_hostWithExplicitExpiration_setsCorrectTtl() {
    RedisClient redisClient = createRedisClient();
    SimplifiedJedisClient client = new SimplifiedJedisClient(redisClient);
    Host host = persistActiveHost("ns1.explicit.tld");
    Instant explicitExpiration = END_INSTANT.minus(Duration.ofDays(2));

    client.set(
        new SimplifiedJedisClient.JedisResource<>(host.getRepoId(), host, explicitExpiration));

    assertThat(client.get(Host.class, host.getRepoId())).hasValue(host);
    assertThat(redisClient.pexpireTime(("h_" + host.getRepoId()).getBytes(UTF_8)))
        .isEqualTo(explicitExpiration.toEpochMilli());
  }

  @Test
  void testJedisResource_expirationResolutionAndNullValidation() {
    Domain domain = persistDeletedDomain("test.tld", START_TIME.minus(Duration.ofDays(2)));
    Instant explicitTime = START_TIME.plus(Duration.ofDays(5));

    // 2-arg constructor defaults expirationTime to value.getDeletionTime()
    SimplifiedJedisClient.JedisResource<Domain> defaultResource =
        new SimplifiedJedisClient.JedisResource<>("test.tld", domain);
    assertThat(defaultResource.expirationTime()).isEqualTo(domain.getDeletionTime());

    // 3-arg constructor with explicit Instant
    SimplifiedJedisClient.JedisResource<Domain> explicitResource =
        new SimplifiedJedisClient.JedisResource<>("test.tld", domain, explicitTime);
    assertThat(explicitResource.expirationTime()).isEqualTo(explicitTime);

    assertThat(
            assertThrows(
                NullPointerException.class,
                () -> new SimplifiedJedisClient.JedisResource<>(null, domain, explicitTime)))
        .hasMessageThat()
        .isEqualTo("Key cannot be null");
    assertThat(
            assertThrows(
                NullPointerException.class,
                () -> new SimplifiedJedisClient.JedisResource<>("test.tld", null, explicitTime)))
        .hasMessageThat()
        .isEqualTo("Value cannot be null");
    assertThat(
            assertThrows(
                NullPointerException.class,
                () -> new SimplifiedJedisClient.JedisResource<>("test.tld", domain, null)))
        .hasMessageThat()
        .isEqualTo("expirationTime cannot be null");
    assertThat(
            assertThrows(
                NullPointerException.class,
                () -> new SimplifiedJedisClient.JedisResource<>("test.tld", null)))
        .hasMessageThat()
        .isEqualTo("Value cannot be null");
  }

  @Test
  void testUnknownResourceClass_throwsIllegalArgumentException() {
    SimplifiedJedisClient client = createJedisClient();
    assertThrows(
        IllegalArgumentException.class, () -> client.get(EppResource.class, "unknown.tld"));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.deleteAll(EppResource.class, ImmutableList.of("unknown.tld")));
  }

  @Test
  void testAfterCommit_insertAllDomainWithCollections_roundTripsViaProtostuff() {
    SimplifiedJedisClient client = createJedisClient();
    Host host = persistActiveHost("ns1.example.tld");
    Domain baseDomain = newDomain("persisted-after-commit.tld");
    Domain domainWithCollections =
        baseDomain
            .asBuilder()
            .setCreationTimeForTest(null)
            .setNameservers(host.createVKey())
            .setStatusValues(ImmutableSet.of(StatusValue.CLIENT_TRANSFER_PROHIBITED))
            .setDsData(
                ImmutableSet.of(
                    DomainDsData.create(12345, 3, 1, "0123456789ABCDEF0123456789ABCDEF01234567")))
            .setGracePeriods(
                ImmutableSet.of(
                    GracePeriod.createWithoutBillingEvent(
                        GracePeriodStatus.ADD,
                        baseDomain.getRepoId(),
                        START_TIME.plus(Duration.ofDays(5)),
                        "TheRegistrar")))
            .build();
    // Adding to ImmutableSet mimics DomainCreateFlow's entitiesToInsert, caching hashCode before
    // Hibernate @RecursivePrePersist populates creationTime/updateTimestamp in place.
    ImmutableSet<Domain> inserts = ImmutableSet.of(domainWithCollections);

    tm().transact(
            () -> {
              tm().insertAll(inserts);
              tm().afterCommit(
                      () ->
                          client.set(
                              new SimplifiedJedisClient.JedisResource<>(
                                  "persisted-after-commit.tld",
                                  domainWithCollections.asBuilder().build(),
                                  END_INSTANT)));
            });

    Optional<Domain> cached = client.get(Domain.class, "persisted-after-commit.tld");
    assertThat(cached).isPresent();
    Domain fromDb = tm().transact(() -> tm().loadByKey(domainWithCollections.createVKey()));
    assertThat(cached.get().getCreationTime()).isEqualTo(START_TIME);
    assertThat(cached.get().getUpdateTimestamp().getTimestamp()).isEqualTo(START_TIME);
    assertThat(cached.get().getNameservers()).containsExactly(host.createVKey());
    assertThat(cached.get().getGracePeriods()).containsExactlyElementsIn(fromDb.getGracePeriods());
    assertThat(cached.get().getDsData()).containsExactlyElementsIn(fromDb.getDsData());
    assertThat(cached.get().getStatusValues())
        .containsExactly(StatusValue.CLIENT_TRANSFER_PROHIBITED);
    assertThat(cached.get()).isEqualTo(fromDb);
  }

  private RedisClient createRedisClient() {
    return RedisClient.builder()
        .hostAndPort(new HostAndPort(valkey.getHost(), valkey.getFirstMappedPort()))
        .build();
  }

  private SimplifiedJedisClient createJedisClient() {
    return new SimplifiedJedisClient(createRedisClient());
  }
}
