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

package google.registry.tools;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.eppcommon.StatusValue.CLIENT_HOLD;
import static google.registry.model.eppcommon.StatusValue.PENDING_DELETE;
import static google.registry.model.eppcommon.StatusValue.SERVER_DELETE_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_RENEW_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_TRANSFER_PROHIBITED;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.getRegistryLockByRevisionId;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.RegistryLock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link BackfillDomainAdminServerStatusCommand}. */
class BackfillDomainAdminServerStatusCommandTest
    extends CommandTestCase<BackfillDomainAdminServerStatusCommand> {

  private static final Instant EARLIER = Instant.parse("2022-08-01T00:00:00.000Z");

  @BeforeEach
  void beforeEach() {
    createTld("tld");
  }

  private String runWithCapturedOutput(String... args) throws Exception {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    command = newCommandInstance();
    command.printStream = new PrintStream(output, false, UTF_8);
    runCommand(args);
    return output.toString(UTF_8);
  }

  @Test
  void testBackfill_reconcilesAllCasesAndIsIdempotent() throws Exception {
    // 1. Pure customer lock: must stay 0 admin rows and keep customer lock open.
    Domain customerLocked =
        persistResource(
            newDomain("customer-lock.tld")
                .asBuilder()
                .setStatusValues(REGISTRY_LOCK_STATUSES)
                .build());
    RegistryLock customerLock =
        saveLock(
            customerLocked,
            "TheRegistrar",
            false,
            "user@example.com",
            "111111111ABCDEFGHJKLMNPQRSTUVWXY",
            true);

    // 2. Legacy superuser lock: upsert all 3 lock statuses and close SU lock.
    Domain legacySuLocked =
        persistResource(
            newDomain("legacy-su.tld").asBuilder().setStatusValues(REGISTRY_LOCK_STATUSES).build());
    RegistryLock legacySuLock =
        saveLock(
            legacySuLocked, "TheRegistrar", true, null, "222222222ABCDEFGHJKLMNPQRSTUVWXY", true);

    // 3. Customer lock + SERVER_HOLD + SERVER_RENEW_PROHIBITED: upsert all 5 admin rows and
    // preserve customer lock.
    Domain mixedCustomerAndHold =
        persistResource(
            newDomain("mixed-hold.tld")
                .asBuilder()
                .setStatusValues(
                    ImmutableSet.of(
                        SERVER_DELETE_PROHIBITED,
                        SERVER_TRANSFER_PROHIBITED,
                        SERVER_UPDATE_PROHIBITED,
                        SERVER_HOLD,
                        SERVER_RENEW_PROHIBITED))
                .build());
    RegistryLock mixedCustomerLock =
        saveLock(
            mixedCustomerAndHold,
            "TheRegistrar",
            false,
            "user@example.com",
            "333333333ABCDEFGHJKLMNPQRSTUVWXY",
            true);

    // 4. Orphaned active superuser lock on domain with 0 server statuses: close SU lock, 0 rows.
    Domain orphanedSuDomain = persistActiveDomain("orphaned-su.tld");
    RegistryLock orphanedSuLock =
        saveLock(
            orphanedSuDomain, "TheRegistrar", true, null, "444444444ABCDEFGHJKLMNPQRSTUVWXY", true);

    // 5. Partial suspension (2 server statuses + client status): upsert only the 2 server statuses,
    // preserving an already-existing operator-attributed row.
    Domain partialSuspended =
        persistResource(
            newDomain("partial.tld")
                .asBuilder()
                .setStatusValues(
                    ImmutableSet.of(SERVER_HOLD, SERVER_UPDATE_PROHIBITED, CLIENT_HOLD))
                .build());
    DomainAdminServerStatus preExistingRow =
        DomainAdminServerStatus.create(
            partialSuspended.getRepoId(),
            SERVER_HOLD,
            "operator@example.com",
            EARLIER,
            "Existing reason");
    tm().transact(() -> DomainAdminServerStatusDao.save(preExistingRow));

    // 6. Deleted domain with stale admin status row: prune stale row.
    Domain deletedDomain = persistDeletedDomain("deleted.tld", EARLIER);
    tm().transact(
            () ->
                DomainAdminServerStatusDao.save(
                    DomainAdminServerStatus.create(
                        deletedDomain.getRepoId(), SERVER_HOLD, "SYSTEM", EARLIER, "stale")));

    // 7. Pending-delete (RGP) domain: skipped without pruning or modifying rows.
    Domain pendingDeleteDomain =
        persistResource(
            newDomain("rgp.tld")
                .asBuilder()
                .setDeletionTime(Instant.parse("2022-10-01T00:00:00.000Z"))
                .setStatusValues(ImmutableSet.of(PENDING_DELETE, SERVER_HOLD))
                .build());
    DomainAdminServerStatus rgpRow =
        DomainAdminServerStatus.create(
            pendingDeleteDomain.getRepoId(), SERVER_HOLD, "operator@example.com", EARLIER, "hold");
    tm().transact(() -> DomainAdminServerStatusDao.save(rgpRow));

    // 8. Transferred domain with stale losing-registrar non-SU lock: treated as admin statuses
    // because lock registrar != current sponsor registrar.
    Domain transferredWithStaleLock =
        persistResource(
            newDomain("transferred.tld")
                .asBuilder()
                .setPersistedCurrentSponsorRegistrarId("NewRegistrar")
                .setStatusValues(REGISTRY_LOCK_STATUSES)
                .build());
    saveLock(
        transferredWithStaleLock,
        "TheRegistrar",
        false,
        "old@example.com",
        "555555555ABCDEFGHJKLMNPQRSTUVWXY",
        true);

    // First run in dry-run mode: no mutations.
    String dryRunOutput = runWithCapturedOutput("--dry_run");
    assertThat(dryRunOutput).contains("Dry-run plan: scanned=8");
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadByDomainRepoId(legacySuLocked.getRepoId())))
        .isEmpty();
    assertThat(
            getRegistryLockByRevisionId(orphanedSuLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isEmpty();

    // Run for real.
    String firstRunOutput = runWithCapturedOutput("--force");
    assertThat(firstRunOutput).contains("Reconciliation complete: scanned=8");
    assertThat(firstRunOutput).contains("failed=0");

    // Verify Case 1: Pure customer lock untouched.
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadByDomainRepoId(customerLocked.getRepoId())))
        .isEmpty();
    assertThat(
            getRegistryLockByRevisionId(customerLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isEmpty();

    // Verify Case 2: Legacy SU lock migrated and closed.
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(
                            legacySuLocked.getRepoId())))
        .containsExactlyElementsIn(REGISTRY_LOCK_STATUSES);
    assertThat(
            getRegistryLockByRevisionId(legacySuLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isPresent();

    // Verify Case 3: Mixed customer lock + hold gets all 5 admin rows and keeps customer lock.
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(
                            mixedCustomerAndHold.getRepoId())))
        .containsExactly(
            SERVER_DELETE_PROHIBITED,
            SERVER_HOLD,
            SERVER_RENEW_PROHIBITED,
            SERVER_TRANSFER_PROHIBITED,
            SERVER_UPDATE_PROHIBITED);
    assertThat(
            getRegistryLockByRevisionId(mixedCustomerLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isEmpty();

    // Verify Case 4: Orphaned SU lock closed, 0 admin rows.
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadByDomainRepoId(
                            orphanedSuDomain.getRepoId())))
        .isEmpty();
    assertThat(
            getRegistryLockByRevisionId(orphanedSuLock.getRevisionId())
                .get()
                .getUnlockCompletionTime())
        .isPresent();

    // Verify Case 5: Pre-existing operator row preserved; missing SERVER_UPDATE_PROHIBITED added.
    ImmutableList<DomainAdminServerStatus> partialRows =
        tm().transact(
                () -> DomainAdminServerStatusDao.loadByDomainRepoId(partialSuspended.getRepoId()));
    assertThat(partialRows).hasSize(2);
    assertThat(partialRows.get(0)).isEqualTo(preExistingRow);
    assertThat(partialRows.get(1).getStatus()).isEqualTo(SERVER_UPDATE_PROHIBITED);
    assertThat(partialRows.get(1).getAppliedBy()).hasValue("SYSTEM");
    assertThat(partialRows.get(1).getReason()).hasValue("BACKFILL");

    // Verify Case 6: Stale row on deleted domain pruned.
    assertThat(
            tm().transact(
                    () -> DomainAdminServerStatusDao.loadByDomainRepoId(deletedDomain.getRepoId())))
        .isEmpty();

    // Verify Case 7: Pending-delete (RGP) domain skipped with existing row preserved.
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadByDomainRepoId(
                            pendingDeleteDomain.getRepoId())))
        .containsExactly(rgpRow);

    // Verify Case 8: Transferred domain with stale losing-registrar lock gets 3 admin rows.
    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(
                            transferredWithStaleLock.getRepoId())))
        .containsExactlyElementsIn(REGISTRY_LOCK_STATUSES);

    // Second run must be completely idempotent (0 modified).
    String secondRunOutput = runWithCapturedOutput("--force");
    assertThat(secondRunOutput)
        .contains(
            "Reconciliation complete: scanned=6, modified=0, rowsUpserted=0, rowsDeleted=0,"
                + " suLocksClosed=0, customerLocksPreserved=1, skippedPendingDelete=1, unchanged=5,"
                + " failed=0");
  }

  @Test
  void testBackfill_prunesExtraAdminRowWhenDomainHasFewerServerStatuses() throws Exception {
    Domain domain =
        persistResource(
            newDomain("stale-extra.tld")
                .asBuilder()
                .setStatusValues(ImmutableSet.of(SERVER_HOLD))
                .build());
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableList.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(), SERVER_HOLD, "admin@example.com", EARLIER, "hold"),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_UPDATE_PROHIBITED,
                            "admin@example.com",
                            EARLIER,
                            "stale"))));

    runWithCapturedOutput("--force");

    assertThat(
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId())))
        .containsExactly(SERVER_HOLD);
  }

  private RegistryLock saveLock(
      Domain domain,
      String registrarId,
      boolean isSuperuser,
      String email,
      String verificationCode,
      boolean verified) {
    RegistryLock.Builder builder =
        new RegistryLock.Builder()
            .setRepoId(domain.getRepoId())
            .setDomainName(domain.getDomainName())
            .setRegistrarId(registrarId)
            .setRegistryLockEmail(email)
            .setVerificationCode(verificationCode)
            .isSuperuser(isSuperuser);
    if (verified) {
      builder.setLockCompletionTime(EARLIER);
    }
    return saveRegistryLock(builder.build());
  }
}
