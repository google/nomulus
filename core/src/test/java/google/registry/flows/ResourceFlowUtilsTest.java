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

package google.registry.flows;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistResource;
import static org.junit.jupiter.api.Assertions.assertThrows;

import google.registry.flows.exceptions.ResourceAlreadyExistsForThisClientException;
import google.registry.flows.exceptions.ResourceCreateContentionException;
import google.registry.model.domain.Domain;
import google.registry.model.transfer.DomainTransferData;
import google.registry.model.transfer.TransferStatus;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.testing.FakeClock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link ResourceFlowUtils}. */
class ResourceFlowUtilsTest {

  private static final Instant START_TIME = Instant.parse("2025-01-15T00:00:00.000Z");
  private static final Duration XAP_LOOKBACK = Duration.ofDays(10);

  private final FakeClock clock = new FakeClock(START_TIME);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  @BeforeEach
  void beforeEach() {
    createTld("tld");
  }

  @Test
  void testVerifyResourceDoesNotExist_atExactDeletionTime_returnsDeletedResourceWithLookback()
      throws Exception {
    Domain deletedAtNow = persistDeletedDomain("exact-boundary.tld", START_TIME);

    Optional<Domain> result =
        ResourceFlowUtils.verifyResourceDoesNotExist(
            Domain.class, "exact-boundary.tld", START_TIME, XAP_LOOKBACK, "TheRegistrar");

    assertThat(result).hasValue(deletedAtNow);
  }

  @Test
  void testVerifyResourceDoesNotExist_atExactDeletionTime_returnsEmptyWithZeroLookback()
      throws Exception {
    persistDeletedDomain("exact-boundary.tld", START_TIME);

    Optional<Domain> result =
        ResourceFlowUtils.verifyResourceDoesNotExist(
            Domain.class, "exact-boundary.tld", START_TIME, Duration.ZERO, "TheRegistrar");

    assertThat(result).isEmpty();
  }

  @Test
  void testVerifyResourceDoesNotExist_atExactStartOfWindow_returnsEmpty() throws Exception {
    Instant startOfWindow = START_TIME.minus(XAP_LOOKBACK);
    persistDeletedDomain("start-of-window.tld", startOfWindow);

    Optional<Domain> result =
        ResourceFlowUtils.verifyResourceDoesNotExist(
            Domain.class, "start-of-window.tld", START_TIME, XAP_LOOKBACK, "TheRegistrar");

    assertThat(result).isEmpty();
  }

  @Test
  void testVerifyResourceDoesNotExist_oneMilliAfterStartOfWindow_returnsDeletedResource()
      throws Exception {
    Instant justInsideWindow = START_TIME.minus(XAP_LOOKBACK).plusMillis(1);
    Domain deletedInWindow = persistDeletedDomain("inside-window.tld", justInsideWindow);

    Optional<Domain> result =
        ResourceFlowUtils.verifyResourceDoesNotExist(
            Domain.class, "inside-window.tld", START_TIME, XAP_LOOKBACK, "TheRegistrar");

    assertThat(result).hasValue(deletedInWindow);
  }

  @Test
  void testVerifyResourceDoesNotExist_oneMilliBeforeDeletion_throws() {
    persistDeletedDomain("pending-delete.tld", START_TIME.plusMillis(1));

    assertThrows(
        ResourceAlreadyExistsForThisClientException.class,
        () ->
            ResourceFlowUtils.verifyResourceDoesNotExist(
                Domain.class, "pending-delete.tld", START_TIME, XAP_LOOKBACK, "TheRegistrar"));
    assertThrows(
        ResourceCreateContentionException.class,
        () ->
            ResourceFlowUtils.verifyResourceDoesNotExist(
                Domain.class, "pending-delete.tld", START_TIME, XAP_LOOKBACK, "NewRegistrar"));
  }

  @Test
  void testVerifyResourceDoesNotExist_activeDomainImplicitlyTransferredWithinLookback_usesNow() {
    // Domain still has persisted sponsor "TheRegistrar" and a PENDING transfer to "NewRegistrar"
    // that implicitly server-approved 2 days before START_TIME (within the 10-day lookback).
    // Projecting at now - 10d would misattribute sponsorship to the losing registrar.
    Instant transferApprovalTime = START_TIME.minus(Duration.ofDays(2));
    Domain activeDomain = persistActiveDomain("transferred.tld");
    persistResource(
        activeDomain
            .asBuilder()
            .setPersistedCurrentSponsorRegistrarId("TheRegistrar")
            .setTransferData(
                new DomainTransferData.Builder()
                    .setTransferStatus(TransferStatus.PENDING)
                    .setGainingRegistrarId("NewRegistrar")
                    .setLosingRegistrarId("TheRegistrar")
                    .setTransferRequestTime(transferApprovalTime.minus(Duration.ofDays(5)))
                    .setPendingTransferExpirationTime(transferApprovalTime)
                    .setTransferredRegistrationExpirationTime(START_TIME.plus(Duration.ofDays(365)))
                    .build())
            .build());

    // Current owner (gaining registrar) gets ResourceAlreadyExistsForThisClientException.
    assertThrows(
        ResourceAlreadyExistsForThisClientException.class,
        () ->
            ResourceFlowUtils.verifyResourceDoesNotExist(
                Domain.class, "transferred.tld", START_TIME, XAP_LOOKBACK, "NewRegistrar"));
    // Former owner (losing registrar) gets ResourceCreateContentionException.
    assertThrows(
        ResourceCreateContentionException.class,
        () ->
            ResourceFlowUtils.verifyResourceDoesNotExist(
                Domain.class, "transferred.tld", START_TIME, XAP_LOOKBACK, "TheRegistrar"));
  }
}
