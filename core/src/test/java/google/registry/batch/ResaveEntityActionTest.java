// Copyright 2018 The Nomulus Authors. All Rights Reserved.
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
import static google.registry.batch.AsyncTaskEnqueuer.PARAM_REQUESTED_TIME;
import static google.registry.batch.AsyncTaskEnqueuer.PARAM_RESOURCE_KEY;
import static google.registry.batch.AsyncTaskEnqueuer.QUEUE_ASYNC_ACTIONS;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.loadByEntity;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.persistDomainWithDependentResources;
import static google.registry.testing.DatabaseHelper.persistDomainWithPendingTransfer;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.getRegistryLockByRevisionId;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static google.registry.util.DateTimeUtils.plusDays;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.google.cloud.tasks.v2.HttpMethod;
import com.google.cloud.tasks.v2.Task;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.GracePeriod;
import google.registry.model.domain.RegistryLock;
import google.registry.model.domain.rgp.GracePeriodStatus;
import google.registry.model.eppcommon.StatusValue;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.request.HttpException.ServiceUnavailableException;
import google.registry.request.Response;
import google.registry.testing.CloudTasksHelper;
import google.registry.testing.CloudTasksHelper.TaskMatcher;
import google.registry.testing.FakeClock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** Unit tests for {@link ResaveEntityAction}. */
@ExtendWith(MockitoExtension.class)
public class ResaveEntityActionTest {

  private static final Instant DAY_0 = Instant.parse("2016-02-11T10:00:00Z");
  private static final Instant DAY_30 = plusDays(DAY_0, 30);
  private static final Instant DAY_35 = plusDays(DAY_0, 35);

  private final FakeClock clock = new FakeClock(DAY_0);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  @Mock private Response response;
  private AsyncTaskEnqueuer asyncTaskEnqueuer;
  private final CloudTasksHelper cloudTasksHelper = new CloudTasksHelper(clock);

  @BeforeEach
  void beforeEach() {
    asyncTaskEnqueuer =
        AsyncTaskEnqueuerTest.createForTesting(cloudTasksHelper.getTestCloudTasksUtils());
    createTld("tld");
  }

  private static Domain persistPendingDeleteDomain(
      String domainName, Instant redemptionEnd, Instant deletionTime) {
    Domain newDomain = newDomain(domainName);
    return persistResource(
        newDomain
            .asBuilder()
            .setDeletionTime(deletionTime)
            .setStatusValues(ImmutableSet.of(StatusValue.PENDING_DELETE))
            .setGracePeriods(
                ImmutableSet.of(
                    GracePeriod.createWithoutBillingEvent(
                        GracePeriodStatus.REDEMPTION,
                        newDomain.getRepoId(),
                        redemptionEnd,
                        "TheRegistrar")))
            .build());
  }

  private void assertResaveTaskEnqueued(Domain domain, Instant requestedAt, Instant scheduledAt) {
    cloudTasksHelper.assertTasksEnqueued(
        QUEUE_ASYNC_ACTIONS,
        new TaskMatcher()
            .path(ResaveEntityAction.PATH)
            .method(HttpMethod.POST)
            .service("backend")
            .header("content-type", "application/x-www-form-urlencoded")
            .param(PARAM_RESOURCE_KEY, domain.createVKey().stringify())
            // AsyncTaskEnqueuer formats PARAM_REQUESTED_TIME with Instant.toString().
            .param(PARAM_REQUESTED_TIME, requestedAt.toString())
            .scheduleTime(scheduledAt));
  }

  private void runAction(
      String resourceKey, Instant requestedTime, ImmutableSortedSet<Instant> resaveTimes) {
    ResaveEntityAction action =
        new ResaveEntityAction(
            resourceKey, requestedTime, resaveTimes, asyncTaskEnqueuer, response);
    action.run();
  }

  @MockitoSettings(strictness = Strictness.LENIENT)
  @Test
  void test_domainPendingTransfer_isResavedAndTransferCompleted() {
    Domain domain =
        persistDomainWithPendingTransfer(
            persistDomainWithDependentResources(
                "domain",
                "tld",
                Instant.parse("2016-02-06T10:00:00Z"),
                Instant.parse("2016-02-06T10:00:00Z"),
                Instant.parse("2017-01-02T10:11:00Z")),
            Instant.parse("2016-02-06T10:00:00Z"),
            Instant.parse("2016-02-11T10:00:00Z"),
            Instant.parse("2017-01-02T10:11:00Z"));
    clock.advanceOneMilli();
    assertThat(domain.getCurrentSponsorRegistrarId()).isEqualTo("TheRegistrar");
    runAction(
        domain.createVKey().stringify(),
        Instant.parse("2016-02-06T10:00:01Z"),
        ImmutableSortedSet.of());
    Domain resavedDomain = loadByEntity(domain);
    assertThat(resavedDomain.getCurrentSponsorRegistrarId()).isEqualTo("NewRegistrar");
    verify(response).setPayload("Entity re-saved.");
  }

  @Test
  void test_domainPendingDeletion_closesVerifiedLocksOnlyAtFinalPurge() {
    Domain domain =
        persistResource(
            persistPendingDeleteDomain("domain.tld", DAY_30, DAY_35)
                .asBuilder()
                .addStatusValues(REGISTRY_LOCK_STATUSES)
                .build());
    RegistryLock verifiedLock =
        saveRegistryLock(
            new RegistryLock.Builder()
                .setRepoId(domain.getRepoId())
                .setDomainName(domain.getDomainName())
                .setRegistrarId("TheRegistrar")
                .setRegistryLockEmail("user@theregistrar.com")
                .setVerificationCode("code1")
                .setLockCompletionTime(DAY_0)
                .build());
    DomainAdminServerStatus adminStatus =
        DomainAdminServerStatus.create(
            domain.getRepoId(), StatusValue.SERVER_HOLD, "admin@example.com", DAY_0, "hold");
    tm().transact(() -> DomainAdminServerStatusDao.save(adminStatus));

    clock.setTo(DAY_30);
    runAction(domain.createVKey().stringify(), DAY_0, ImmutableSortedSet.of(DAY_35));
    assertThat(
            getRegistryLockByRevisionId(verifiedLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isEmpty();
    assertThat(
            tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId())))
        .containsExactly(adminStatus);
    assertResaveTaskEnqueued(domain, DAY_30, DAY_35);

    clock.setTo(DAY_35);
    runAction(domain.createVKey().stringify(), DAY_30, ImmutableSortedSet.of());
    assertThat(
            getRegistryLockByRevisionId(verifiedLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .hasValue(DAY_35);
    assertThat(
            tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId())))
        .isEmpty();
  }

  @Test
  void test_domainPendingDeletion_earlyFinalPurgeThrows503_restoredDomainPreservesLock() {
    Domain domain =
        persistResource(
            persistPendingDeleteDomain("early.tld", DAY_30, DAY_35)
                .asBuilder()
                .addStatusValues(REGISTRY_LOCK_STATUSES)
                .build());
    RegistryLock verifiedLock =
        saveRegistryLock(
            new RegistryLock.Builder()
                .setRepoId(domain.getRepoId())
                .setDomainName(domain.getDomainName())
                .setRegistrarId("TheRegistrar")
                .setRegistryLockEmail("user@theregistrar.com")
                .setVerificationCode("code1")
                .setLockCompletionTime(DAY_0)
                .build());

    // A finite deletionTime outside the 5-minute skew window succeeds without 503 or closing locks.
    clock.setTo(DAY_35.minus(Duration.ofMinutes(6)));
    runAction(domain.createVKey().stringify(), DAY_30, ImmutableSortedSet.of());
    assertThat(
            getRegistryLockByRevisionId(verifiedLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isEmpty();
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);

    // Early dispatch within skew window throws 503 so Cloud Tasks retries once now >= deletionTime.
    clock.setTo(DAY_35.minusMillis(50));
    assertThrows(
        ServiceUnavailableException.class,
        () -> runAction(domain.createVKey().stringify(), DAY_30, ImmutableSortedSet.of()));
    assertThat(
            getRegistryLockByRevisionId(verifiedLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isEmpty();
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);

    // If the domain was restored before day 35, the stale task succeeds without closing the lock.
    Domain restored =
        persistResource(
            newDomain("restored.tld").asBuilder().addStatusValues(REGISTRY_LOCK_STATUSES).build());
    RegistryLock restoredLock =
        saveRegistryLock(
            new RegistryLock.Builder()
                .setRepoId(restored.getRepoId())
                .setDomainName(restored.getDomainName())
                .setRegistrarId("TheRegistrar")
                .setRegistryLockEmail("user@theregistrar.com")
                .setVerificationCode("code2")
                .setLockCompletionTime(DAY_0)
                .build());
    clock.setTo(DAY_35);
    runAction(restored.createVKey().stringify(), DAY_30, ImmutableSortedSet.of());
    assertThat(
            getRegistryLockByRevisionId(restoredLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isEmpty();
  }

  @Test
  void test_domainPendingDeletion_isResavedAndReenqueued() {
    Domain domain = persistPendingDeleteDomain("domain.tld", DAY_30, DAY_35);
    clock.advanceBy(Duration.ofDays(30));

    assertThat(domain.getGracePeriods()).isNotEmpty();
    // Pass the original Day-0 requestedTime (as DomainDeleteFlow does); ResaveEntityAction must
    // compute the next hop relative to the current transaction time (Day 30), not Day 0, so the
    // Day-35 re-save at deletionTime (5d away, <= 30d MAX_ASYNC_ETA) is enqueued rather than
    // silently dropped.
    runAction(domain.createVKey().stringify(), DAY_0, ImmutableSortedSet.of(DAY_35));
    Domain resavedDomain = loadByEntity(domain);
    assertThat(resavedDomain.getGracePeriods()).isEmpty();
    assertResaveTaskEnqueued(resavedDomain, DAY_30, DAY_35);
  }

  @ParameterizedTest
  @ValueSource(ints = {35, 36})
  void test_domainPendingDeletion_executedAtOrPastLastResaveTime_doesNotFailOrReenqueue(
      int elapsedDays) {
    Domain domain = persistPendingDeleteDomain("late.tld", DAY_30, DAY_35);
    clock.advanceBy(Duration.ofDays(elapsedDays));

    runAction(domain.createVKey().stringify(), DAY_0, ImmutableSortedSet.of(DAY_35));
    assertThat(loadByEntity(domain).getGracePeriods()).isEmpty();
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }

  @Test
  void test_domainPendingDeletion_skipsElapsedResaveTimeAndEnqueuesFutureHop() {
    Instant day36 = plusDays(DAY_0, 36);
    Instant day40 = plusDays(DAY_0, 40);
    Domain domain = persistPendingDeleteDomain("multi-hop.tld", DAY_30, day40);
    clock.advanceBy(Duration.ofDays(36));

    runAction(domain.createVKey().stringify(), DAY_0, ImmutableSortedSet.of(DAY_35, day40));
    Domain resavedDomain = loadByEntity(domain);
    assertThat(resavedDomain.getGracePeriods()).isEmpty();
    assertResaveTaskEnqueued(resavedDomain, day36, day40);
  }

  @Test
  void test_domainPendingDeletion_enqueuesResaveOutsideTransaction() {
    Domain domain = persistPendingDeleteDomain("outside-tx.tld", DAY_30, DAY_35);
    clock.advanceBy(Duration.ofDays(30));

    AtomicBoolean enqueuedOutsideTx = new AtomicBoolean(false);
    CloudTasksUtils spiedCloudTasksUtils = spy(cloudTasksHelper.getTestCloudTasksUtils());
    doAnswer(
            invocation -> {
              assertThat(tm().inTransaction()).isFalse();
              assertThat(loadByEntity(domain).getGracePeriods()).isEmpty();
              enqueuedOutsideTx.set(true);
              return invocation.callRealMethod();
            })
        .when(spiedCloudTasksUtils)
        .enqueue(anyString(), any(Task.class));
    asyncTaskEnqueuer = AsyncTaskEnqueuerTest.createForTesting(spiedCloudTasksUtils);

    runAction(domain.createVKey().stringify(), DAY_0, ImmutableSortedSet.of(DAY_35));

    assertThat(enqueuedOutsideTx.get()).isTrue();
    assertResaveTaskEnqueued(domain, DAY_30, DAY_35);
  }

  @Test
  void test_queuedTaskForNonExistentDomain_failsPermanently() {
    Instant requestedTime = clock.now();
    // It should complete its run without throwing an exception (that would cause a retry) ...
    runAction(
        newDomain("nonexistent.tld").createVKey().stringify(),
        requestedTime,
        ImmutableSortedSet.of(plusDays(requestedTime, 5)));
    // ... and it shouldn't enqueue the subsequent re-save 5 days later.
    cloudTasksHelper.assertNoTasksEnqueued(QUEUE_ASYNC_ACTIONS);
  }
}
