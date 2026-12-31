// Copyright 2023 The Nomulus Authors. All Rights Reserved.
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

package google.registry.dns;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.dns.DnsUtils.deleteRequests;
import static google.registry.dns.DnsUtils.readAndUpdateRequestsWithLatestProcessTime;
import static google.registry.dns.DnsUtils.requestDomainDnsRefresh;
import static google.registry.dns.DnsUtils.requestHostDnsRefresh;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.loadAllOf;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static google.registry.util.DateTimeUtils.minusMinutes;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import google.registry.dns.DnsUtils.TargetType;
import google.registry.model.common.DnsRefreshRequest;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.FakeClock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link DnsUtils}. */
public class DnsUtilsTest {

  private static final String tld = "tld";
  private static final String domainName = "test.tld";
  private static final String hostName = "ns1.test.tld";

  private final FakeClock clock = new FakeClock(Instant.parse("2020-02-02T01:23:45Z"));

  @RegisterExtension
  JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  @BeforeEach
  void beforeEach() {
    createTld(tld);
  }

  @Test
  void testFailure_hostRefresh_unmanagedHost() {
    String unmanagedHostName = "ns1.another.example";
    Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> tm().transact(() -> requestHostDnsRefresh(unmanagedHostName)));
    assertThat(loadAllOf(DnsRefreshRequest.class)).isEmpty();
  }

  @Test
  void testFailure_domainRefresh_unmanagedDomain() {
    String unmanagedDomainName = "another.example";
    Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> tm().transact(() -> requestDomainDnsRefresh(unmanagedDomainName)));
    assertThat(loadAllOf(DnsRefreshRequest.class)).isEmpty();
  }

  @Test
  void testSuccess_hostRefresh() {
    tm().transact(() -> requestHostDnsRefresh(hostName));
    DnsRefreshRequest request = Iterables.getOnlyElement(loadAllOf(DnsRefreshRequest.class));
    assertRequest(request, TargetType.HOST, hostName, tld, clock.now());
  }

  @Test
  void testSuccess_hostRefreshWithDelay() {
    tm().transact(
            () ->
                requestHostDnsRefresh(
                    ImmutableList.of(hostName, "ns2.test.tld"), Duration.ofMinutes(2)));
    ImmutableList<DnsRefreshRequest> requests =
        loadAllOf(DnsRefreshRequest.class).stream()
            .sorted(Comparator.comparing(DnsRefreshRequest::getName))
            .collect(toImmutableList());
    assertThat(requests).hasSize(2);
    Instant expectedTime = Instant.parse("2020-02-02T01:25:45Z");
    assertRequest(requests.get(0), TargetType.HOST, hostName, tld, expectedTime);
    assertRequest(requests.get(1), TargetType.HOST, "ns2.test.tld", tld, expectedTime);
  }

  @Test
  void testFailure_negativeDelay() {
    Duration negativeDelay = Duration.ofSeconds(-1);
    IllegalArgumentException hostThrown =
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () ->
                tm().transact(
                        () -> requestHostDnsRefresh(ImmutableList.of(hostName), negativeDelay)));
    assertThat(hostThrown).hasMessageThat().contains("Negative delay is not supported");
    IllegalArgumentException domainThrown =
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> tm().transact(() -> requestDomainDnsRefresh(domainName, negativeDelay)));
    assertThat(domainThrown).hasMessageThat().contains("Negative delay is not supported");
    IllegalArgumentException domainBatchThrown =
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () ->
                tm().transact(
                        () ->
                            requestDomainDnsRefresh(ImmutableList.of(domainName), negativeDelay)));
    assertThat(domainBatchThrown).hasMessageThat().contains("Negative delay is not supported");
    assertThat(loadAllOf(DnsRefreshRequest.class)).isEmpty();
  }

  @Test
  void testSuccess_domainRefresh() {
    tm().transact(
            () -> requestDomainDnsRefresh(ImmutableList.of(domainName, "test2.tld", "test3.tld")));
    ImmutableList<DnsRefreshRequest> requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests.size()).isEqualTo(3);
    assertRequest(requests.get(0), TargetType.DOMAIN, domainName, tld, clock.now());
    assertRequest(requests.get(1), TargetType.DOMAIN, "test2.tld", tld, clock.now());
    assertRequest(requests.get(2), TargetType.DOMAIN, "test3.tld", tld, clock.now());
  }

  @Test
  void testSuccess_domainRefreshMultipleDomains() {
    tm().transact(() -> requestDomainDnsRefresh(domainName));
    DnsRefreshRequest request = Iterables.getOnlyElement(loadAllOf(DnsRefreshRequest.class));
    assertRequest(request, TargetType.DOMAIN, domainName, tld, clock.now());
  }

  @Test
  void testSuccess_domainRefreshWithDelay() {
    tm().transact(() -> requestDomainDnsRefresh(domainName, Duration.ofMinutes(3)));
    DnsRefreshRequest request = Iterables.getOnlyElement(loadAllOf(DnsRefreshRequest.class));
    assertRequest(
        request, TargetType.DOMAIN, domainName, tld, clock.now().plus(Duration.ofMinutes(3)));
  }

  @Test
  void testSuccess_ProcessRequests() {
    ImmutableList<DnsRefreshRequest> requests = processRequests();
    Instant processtime = clock.now();
    assertThat(requests.size()).isEqualTo(4);
    assertRequest(
        requests.get(0),
        TargetType.DOMAIN,
        "test2.tld",
        "tld",
        minusMinutes(clock.now(), 4),
        processtime);
    assertRequest(
        requests.get(1),
        TargetType.DOMAIN,
        "test1.tld",
        "tld",
        minusMinutes(clock.now(), 3),
        processtime);
    assertRequest(
        requests.get(2),
        TargetType.HOST,
        "ns1.test2.tld",
        "tld",
        minusMinutes(clock.now(), 1),
        processtime);
    assertRequest(
        requests.get(3),
        TargetType.DOMAIN,
        "test5.tld",
        "tld",
        minusMinutes(clock.now(), 1),
        processtime);
    requests = loadAllOf(DnsRefreshRequest.class);
    assertThat(requests.size()).isEqualTo(7);
    // The four processed records should have updated process time in SQL as well.
    assertThat(requests.stream().filter(e -> e.getLastProcessTime().equals(processtime)).count())
        .isEqualTo(4);
    clock.advanceOneMilli();

    // Requests within cooldown period not included.
    requests = readAndUpdateRequestsWithLatestProcessTime("tld", Duration.ofMinutes(1), 4);
    assertThat(requests.size()).isEqualTo(1);
    assertRequest(
        requests.get(0),
        TargetType.DOMAIN,
        "test6.tld",
        "tld",
        minusMinutes(clock.now(), 1).minusMillis(1),
        clock.now());
  }

  @Test
  void testSuccess_deleteRequests() {
    deleteRequests(processRequests());
    ImmutableList<DnsRefreshRequest> remainingRequests =
        loadAllOf(DnsRefreshRequest.class).stream()
            .sorted(Comparator.comparing(DnsRefreshRequest::getRequestTime))
            .collect(toImmutableList());
    assertThat(remainingRequests.size()).isEqualTo(3);
    assertRequest(
        remainingRequests.get(0),
        TargetType.DOMAIN,
        "something.example",
        "example",
        minusMinutes(clock.now(), 2));
    assertRequest(
        remainingRequests.get(1),
        TargetType.DOMAIN,
        "test6.tld",
        "tld",
        minusMinutes(clock.now(), 1));
    assertRequest(
        remainingRequests.get(2),
        TargetType.DOMAIN,
        "test4.tld",
        "tld",
        clock.now().plus(Duration.ofMinutes(1)));
    tm().transact(() -> tm().delete(remainingRequests.get(2)));
    assertThat(loadAllOf(DnsRefreshRequest.class).size()).isEqualTo(2);
    // Should not throw even though one of the request is already deleted.
    deleteRequests(remainingRequests);
    assertThat(loadAllOf(DnsRefreshRequest.class).size()).isEqualTo(0);
  }

  private ImmutableList<DnsRefreshRequest> processRequests() {
    createTld("example");
    // Domain Included.
    tm().transact(() -> requestDomainDnsRefresh("test1.tld", Duration.ofMinutes(1)));
    // This one should be returned before test1.tld, even though it's added later, because of
    // the delay specified in test1.tld.
    tm().transact(() -> requestDomainDnsRefresh("test2.tld"));
    // Not included because the TLD is not under management.
    tm().transact(() -> requestDomainDnsRefresh("something.example", Duration.ofMinutes(2)));
    clock.advanceBy(Duration.ofMinutes(3));
    // Host included.
    tm().transact(() -> requestHostDnsRefresh("ns1.test2.tld"));
    // Not included because the request time is in the future
    tm().transact(() -> requestDomainDnsRefresh("test4.tld", Duration.ofMinutes(2)));
    // Included after the previous one. Same request time, order by insertion order (i.e. ID);
    tm().transact(() -> requestDomainDnsRefresh("test5.tld"));
    // Not included because batch size is exceeded;
    tm().transact(() -> requestDomainDnsRefresh("test6.tld"));
    clock.advanceBy(Duration.ofMinutes(1));
    return readAndUpdateRequestsWithLatestProcessTime("tld", Duration.ofMinutes(1), 4);
  }

  private static void assertRequest(
      DnsRefreshRequest request, TargetType type, String name, String tld, Instant requestTime) {
    assertRequest(request, type, name, tld, requestTime, START_INSTANT);
  }

  private static void assertRequest(
      DnsRefreshRequest request,
      TargetType type,
      String name,
      String tld,
      Instant requestTime,
      Instant processTime) {
    assertThat(request.getType()).isEqualTo(type);
    assertThat(request.getName()).isEqualTo(name);
    assertThat(request.getTld()).isEqualTo(tld);
    assertThat(request.getRequestTime()).isEqualTo(requestTime);
    assertThat(request.getLastProcessTime()).isEqualTo(processTime);
  }
}
