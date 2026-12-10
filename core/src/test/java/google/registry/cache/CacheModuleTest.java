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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import google.registry.model.domain.Domain;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.FakeClock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link CacheModule}. */
class CacheModuleTest {

  private static final Instant START_TIME = Instant.parse("2025-01-01T00:00:00Z");

  private final FakeClock clock = new FakeClock(START_TIME);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  @BeforeEach
  void beforeEach() {
    createTld("tld");
  }

  @Test
  void testProvideDomainCache_withJedisClient_wiresMultilayerCacheWithConfiguredXapDuration() {
    SimplifiedJedisClient jedisClient = mock(SimplifiedJedisClient.class);
    CacheMetrics cacheMetrics = mock(CacheMetrics.class);
    Duration customXapLength = Duration.ofDays(15);

    DomainCache domainCache =
        CacheModule.provideDomainCache(
            Optional.of(jedisClient), clock, cacheMetrics, customXapLength);

    assertThat(domainCache).isInstanceOf(MultilayerDomainCache.class);
    Instant deletionTime = START_TIME.minus(Duration.ofDays(12));
    Domain deleted = persistDeletedDomain("custom-window.tld", deletionTime);
    assertThat(domainCache.loadByDomainNameIncludingDeleted("custom-window.tld")).hasValue(deleted);
    verify(jedisClient)
        .set(
            new SimplifiedJedisClient.JedisResource<>(
                "custom-window.tld", deleted, deletionTime.plus(customXapLength)));
  }

  @Test
  void testProvideDomainCache_withoutJedisClient_usesDatabaseFallback() {
    DomainCache domainCache =
        CacheModule.provideDomainCache(
            Optional.empty(), clock, mock(CacheMetrics.class), Duration.ofDays(10));

    assertThat(domainCache).isNotInstanceOf(MultilayerDomainCache.class);
    Domain active = persistActiveDomain("active-fallback.tld");
    Domain deleted =
        persistDeletedDomain("deleted-fallback.tld", START_TIME.minus(Duration.ofDays(2)));
    assertThat(domainCache.loadByDomainName("active-fallback.tld")).hasValue(active);
    assertThat(domainCache.loadByDomainName("deleted-fallback.tld")).isEmpty();
    assertThat(domainCache.loadByDomainName("nonexistent-fallback.tld")).isEmpty();
    assertThat(domainCache.loadByDomainNameIncludingDeleted("active-fallback.tld"))
        .hasValue(active);
    assertThat(domainCache.loadByDomainNameIncludingDeleted("deleted-fallback.tld"))
        .hasValue(deleted);
    assertThat(domainCache.loadByDomainNameIncludingDeleted("nonexistent-fallback.tld")).isEmpty();
  }
}
