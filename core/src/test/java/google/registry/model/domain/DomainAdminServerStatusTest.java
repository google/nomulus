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

package google.registry.model.domain;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.eppcommon.StatusValue.CLIENT_HOLD;
import static google.registry.model.eppcommon.StatusValue.OK;
import static google.registry.model.eppcommon.StatusValue.PENDING_DELETE;
import static google.registry.model.eppcommon.StatusValue.SERVER_DELETE_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_RENEW_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_TRANSFER_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import google.registry.model.EntityTestCase;
import google.registry.model.eppcommon.StatusValue;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Unit and SQL integration tests for {@link DomainAdminServerStatus} and its DAO. */
public final class DomainAdminServerStatusTest extends EntityTestCase {

  private static final Instant APPLIED_TIME = Instant.parse("2026-01-15T12:00:00.000Z");
  private static final Instant UPDATED_TIME = Instant.parse("2026-01-16T12:00:00.000Z");

  private Domain domain;

  DomainAdminServerStatusTest() {
    super(JpaEntityCoverageCheck.ENABLED);
  }

  @BeforeEach
  void beforeEach() {
    createTld("tld");
    domain = persistActiveDomain("example.tld");
  }

  @Test
  void testSaveAndLoad_success() {
    DomainAdminServerStatus status =
        DomainAdminServerStatus.create(
            domain.getRepoId(),
            SERVER_HOLD,
            "admin@example.com",
            APPLIED_TIME,
            "Policy compliance hold");
    tm().transact(() -> DomainAdminServerStatusDao.save(status));

    ImmutableList<DomainAdminServerStatus> loaded =
        tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId()));
    assertThat(loaded).containsExactly(status);
    assertThat(loaded.getFirst().getAppliedBy()).hasValue("admin@example.com");
    assertThat(loaded.getFirst().getAppliedTime()).isEqualTo(APPLIED_TIME);
    assertThat(loaded.getFirst().getReason()).hasValue("Policy compliance hold");
    assertThat(tm().transact(() -> tm().loadByKey(status.createVKey()))).isEqualTo(status);
  }

  @Test
  void testSave_nullableFieldsAndUpsert() {
    DomainAdminServerStatus initial =
        DomainAdminServerStatus.create(
            domain.getRepoId(), SERVER_UPDATE_PROHIBITED, null, APPLIED_TIME, "   ");
    tm().transact(() -> DomainAdminServerStatusDao.save(initial));

    DomainAdminServerStatus loadedInitial =
        tm().transact(() -> tm().loadByKey(initial.createVKey()));
    assertThat(loadedInitial.getAppliedBy()).isEmpty();
    assertThat(loadedInitial.getReason()).isEmpty();

    DomainAdminServerStatus updated =
        initial
            .asBuilder()
            .setAppliedBy("ops@example.com")
            .setAppliedTime(UPDATED_TIME)
            .setReason("Updated reason")
            .build();
    tm().transact(() -> DomainAdminServerStatusDao.save(updated));

    assertThat(
            tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId())))
        .containsExactly(updated);
  }

  @Test
  void testBatchLoadAndHasStatuses() {
    Domain otherDomain = persistActiveDomain("other.tld");
    Domain thirdDomain = persistActiveDomain("third.tld");
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableList.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_UPDATE_PROHIBITED,
                            "admin@example.com",
                            APPLIED_TIME,
                            "lock"),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_HOLD,
                            "admin@example.com",
                            APPLIED_TIME,
                            "hold"),
                        DomainAdminServerStatus.create(
                            otherDomain.getRepoId(),
                            SERVER_TRANSFER_PROHIBITED,
                            "SYSTEM",
                            APPLIED_TIME,
                            null))));

    assertThat(
            tm().transact(
                    () -> DomainAdminServerStatusDao.hasAdminServerStatuses(domain.getRepoId())))
        .isTrue();
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.hasAdminServerStatuses(thirdDomain.getRepoId())))
        .isFalse();
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId())))
        .containsExactly(SERVER_HOLD, SERVER_UPDATE_PROHIBITED)
        .inOrder();

    ImmutableMap<String, ImmutableSortedSet<StatusValue>> batch =
        tm().transact(
                () ->
                    DomainAdminServerStatusDao.loadStatusesByDomainRepoIds(
                        ImmutableList.of(
                            domain.getRepoId(), otherDomain.getRepoId(), thirdDomain.getRepoId())));
    assertThat(batch)
        .containsExactly(
            domain.getRepoId(),
            ImmutableSortedSet.of(SERVER_HOLD, SERVER_UPDATE_PROHIBITED),
            otherDomain.getRepoId(),
            ImmutableSortedSet.of(SERVER_TRANSFER_PROHIBITED));
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoIds(ImmutableList.of())))
        .isEmpty();
  }

  @Test
  void testDeleteByStatusesAndByDomainRepoId_withoutReloading() {
    Domain otherDomain = persistActiveDomain("other.tld");
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableList.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_HOLD,
                            "admin@example.com",
                            APPLIED_TIME,
                            null),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_DELETE_PROHIBITED,
                            "admin@example.com",
                            APPLIED_TIME,
                            null),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_RENEW_PROHIBITED,
                            "admin@example.com",
                            APPLIED_TIME,
                            null),
                        DomainAdminServerStatus.create(
                            otherDomain.getRepoId(),
                            SERVER_HOLD,
                            "admin@example.com",
                            APPLIED_TIME,
                            null))));

    int partialDeleted =
        tm().transact(
                () ->
                    DomainAdminServerStatusDao.deleteByDomainRepoIdAndStatuses(
                        domain.getRepoId(),
                        ImmutableSet.of(SERVER_HOLD, SERVER_TRANSFER_PROHIBITED)));
    assertThat(partialDeleted).isEqualTo(1);
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId())))
        .containsExactly(SERVER_DELETE_PROHIBITED, SERVER_RENEW_PROHIBITED)
        .inOrder();

    int allDeleted =
        tm().transact(() -> DomainAdminServerStatusDao.deleteByDomainRepoId(domain.getRepoId()));
    assertThat(allDeleted).isEqualTo(2);
    assertThat(
            tm().transact(() -> DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId())))
        .isEmpty();
    // Other domain's row stays persisted (also satisfies JpaEntityCoverageExtension).
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(
                            otherDomain.getRepoId())))
        .containsExactly(SERVER_HOLD);
  }

  @Test
  void testDeleteByVKey_directInTransaction() {
    DomainAdminServerStatus row1 =
        DomainAdminServerStatus.create(
            domain.getRepoId(), SERVER_HOLD, "admin@example.com", APPLIED_TIME, null);
    DomainAdminServerStatus row2 =
        DomainAdminServerStatus.create(
            domain.getRepoId(), SERVER_UPDATE_PROHIBITED, "admin@example.com", APPLIED_TIME, null);
    tm().transact(() -> DomainAdminServerStatusDao.saveAll(ImmutableList.of(row1, row2)));

    tm().transact(() -> tm().delete(row1.createVKey()));
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId())))
        .containsExactly(SERVER_UPDATE_PROHIBITED);
  }

  @ParameterizedTest
  @EnumSource(
      value = StatusValue.class,
      names = {"CLIENT_HOLD", "OK", "PENDING_DELETE"})
  void testFailure_nonServerSettableStatusRejected(StatusValue disallowedStatus) {
    // Persist a valid row so JpaEntityCoverageExtension sees the entity covered in this test too.
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(), SERVER_HOLD, "SYSTEM", APPLIED_TIME, null)));
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                DomainAdminServerStatus.create(
                    domain.getRepoId(), disallowedStatus, "SYSTEM", APPLIED_TIME, null));
    assertThat(thrown).hasMessageThat().contains("is not a server-settable status");
  }

  @Test
  void testFailure_createVKey_rejectsNonServerStatusAndEmptyRepoId() {
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        domain.getRepoId(), SERVER_HOLD, "SYSTEM", APPLIED_TIME, null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> DomainAdminServerStatus.createVKey(domain.getRepoId(), CLIENT_HOLD));
    assertThrows(
        IllegalArgumentException.class,
        () -> DomainAdminServerStatus.createVKey(domain.getRepoId(), OK));
    assertThrows(
        IllegalArgumentException.class,
        () -> DomainAdminServerStatus.createVKey(domain.getRepoId(), PENDING_DELETE));
    assertThrows(
        IllegalArgumentException.class, () -> DomainAdminServerStatus.createVKey("", SERVER_HOLD));
  }
}
