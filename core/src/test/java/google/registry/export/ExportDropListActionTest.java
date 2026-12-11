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

package google.registry.export;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_REPEATABLE_READ;
import static google.registry.persistence.transaction.TransactionManagerFactory.replicaTm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.net.MediaType;
import google.registry.model.tld.Tld;
import google.registry.model.tld.Tld.ExpiryAccessPeriodMode;
import google.registry.model.tld.Tld.TldType;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.storage.drive.DriveConnection;
import google.registry.testing.FakeClock;
import google.registry.testing.SystemPropertyExtension;
import google.registry.util.RegistryEnvironment;
import java.io.IOException;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;

/** Unit tests for {@link ExportDropListAction}. */
class ExportDropListActionTest {

  private static final Instant NOW = Instant.parse("2020-02-02T02:02:02Z");
  private static final Duration XAP_LENGTH = Duration.ofDays(10);

  private final DriveConnection driveConnection = mock(DriveConnection.class);
  private final ArgumentCaptor<byte[]> bytesExportedToDrive = ArgumentCaptor.forClass(byte[].class);
  private ExportDropListAction action;
  private final FakeClock clock = new FakeClock(NOW);

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  @RegisterExtension
  @Order(Integer.MAX_VALUE)
  final SystemPropertyExtension systemPropertyExtension = new SystemPropertyExtension();

  @BeforeEach
  void beforeEach() {
    createTld("open1");
    persistResource(
        Tld.get("open1")
            .asBuilder()
            .setInvoicingEnabled(true)
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.ENABLED))
            .build());

    createTld("open2");
    persistResource(
        Tld.get("open2")
            .asBuilder()
            .setInvoicingEnabled(true)
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.ENABLED))
            .build());

    createTld("closed");
    persistResource(
        Tld.get("closed")
            .asBuilder()
            .setInvoicingEnabled(false)
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.ENABLED))
            .build());

    createTld("testtld");
    persistResource(
        Tld.get("testtld")
            .asBuilder()
            .setTldType(TldType.TEST)
            .setInvoicingEnabled(false)
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.ENABLED))
            .build());

    action = new ExportDropListAction();
    action.clock = clock;
    action.driveConnection = driveConnection;
    action.driveFolderId = Optional.of("drop_list_folder_id");
    action.domainExpiryAccessPeriodTotalLength = XAP_LENGTH;
  }

  private static void persistDomainWithLifetime(
      String domainName, Instant creationTime, Instant deletionTime) {
    persistResource(
        newDomain(domainName)
            .asBuilder()
            .setCreationTimeForTest(creationTime)
            .setDeletionTime(deletionTime)
            .build());
  }

  private void verifyExportedToDrive(String expectedCsv) throws Exception {
    verify(driveConnection)
        .createOrUpdateFile(
            eq("domain_drop_list.csv"),
            eq(MediaType.CSV_UTF_8),
            eq("drop_list_folder_id"),
            bytesExportedToDrive.capture());
    assertThat(new String(bytesExportedToDrive.getValue(), UTF_8)).isEqualTo(expectedCsv);
    verifyNoMoreInteractions(driveConnection);
  }

  @Test
  void test_exportsDropListAcrossTlds_sortedByDomainName() throws Exception {
    // Active domain with no drop date (END_INSTANT) on open TLD -> excluded
    persistActiveDomain("active.open1");

    // Pending delete domains on open TLDs -> included
    persistDeletedDomain("zebra.open1", Instant.parse("2020-02-07T02:02:02Z"));
    persistDeletedDomain("alpha.open2", Instant.parse("2020-02-04T02:02:02Z"));

    // Pending delete domain on non-invoicing (closed) TLD with XAP enabled -> included
    persistDeletedDomain("closed.closed", Instant.parse("2020-02-05T02:02:02Z"));

    // Pending delete domain on test TLD with XAP enabled in non-PROD -> included
    persistDeletedDomain("test.testtld", Instant.parse("2020-02-06T02:02:02Z"));

    // Domain currently in XAP on open TLD -> included
    persistDeletedDomain("in-xap.open1", Instant.parse("2020-02-01T02:02:02Z"));

    // Domain deleted past the XAP window on open TLD -> excluded
    persistDeletedDomain("expired-xap.open1", Instant.parse("2020-01-22T02:02:02Z"));

    // Pending delete and recently deleted domains on open TLD with XAP disabled -> excluded
    createTld("noxap");
    persistResource(
        Tld.get("noxap")
            .asBuilder()
            .setInvoicingEnabled(true)
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.DISABLED))
            .build());
    persistDeletedDomain("noxap.noxap", Instant.parse("2020-02-05T02:02:02Z"));
    persistDeletedDomain("noxap-recent.noxap", Instant.parse("2020-02-01T02:02:02Z"));

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        alpha.open2,open2,2020-02-04T02:02:02Z
        closed.closed,closed,2020-02-05T02:02:02Z
        in-xap.open1,open1,2020-02-01T02:02:02Z
        test.testtld,testtld,2020-02-06T02:02:02Z
        zebra.open1,open1,2020-02-07T02:02:02Z
        """);
  }

  @Test
  void test_xapWindowBoundaries() throws Exception {
    // Deleted exactly at XAP window start (now - 10d) -> XAP has ended, excluded
    persistDeletedDomain("xap-ended.open1", Instant.parse("2020-01-23T02:02:02Z"));

    // Deleted 1ms after XAP window start -> still in XAP, included
    persistDeletedDomain("xap-last-ms.open1", Instant.parse("2020-01-23T02:02:02.001Z"));

    // Deleted at exact now (non-AGP) -> just entered XAP, included
    persistDeletedDomain("xap-just-started.open1", NOW);

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        xap-just-started.open1,open1,2020-02-02T02:02:02Z
        xap-last-ms.open1,open1,2020-01-23T02:02:02.001Z
        """);
  }

  @Test
  void test_excludesAddGracePeriodDeletions() throws Exception {
    // Default AGP is 5 days on open1.
    // Deleted 1 day after creation -> AGP delete, excluded
    persistDomainWithLifetime(
        "agp-within.open1",
        Instant.parse("2020-01-31T02:02:02Z"),
        Instant.parse("2020-02-01T02:02:02Z"));

    // Deleted at exact 5-day AGP boundary -> AGP delete, excluded
    persistDomainWithLifetime(
        "agp-exact.open1",
        Instant.parse("2020-01-27T02:02:02Z"),
        Instant.parse("2020-02-01T02:02:02Z"));

    // Deleted 1ms after 5-day AGP -> eligible for XAP, included
    persistDomainWithLifetime(
        "agp-after.open1",
        Instant.parse("2020-01-27T02:02:01.999Z"),
        Instant.parse("2020-02-01T02:02:02Z"));

    // TLD with custom 1-minute AGP length (matching sandbox configuration)
    createTld("shortagp");
    persistResource(
        Tld.get("shortagp")
            .asBuilder()
            .setAddGracePeriodLength(Duration.ofMinutes(1))
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.ENABLED))
            .build());
    persistDomainWithLifetime(
        "short-agp-excluded.shortagp",
        Instant.parse("2020-02-01T02:01:02Z"),
        Instant.parse("2020-02-01T02:02:02Z"));
    persistDomainWithLifetime(
        "short-agp-included.shortagp",
        Instant.parse("2020-02-01T02:01:01.999Z"),
        Instant.parse("2020-02-01T02:02:02Z"));

    // TLD with custom composite days+hours AGP length (7d 12h) to verify PostgreSQL interval math
    createTld("longagp");
    persistResource(
        Tld.get("longagp")
            .asBuilder()
            .setAddGracePeriodLength(Duration.ofDays(7).plusHours(12))
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.ENABLED))
            .build());
    // Deleted at exact 7d 12h AGP boundary -> AGP delete, excluded
    persistDomainWithLifetime(
        "long-agp-excluded.longagp",
        Instant.parse("2020-01-24T14:02:02Z"),
        Instant.parse("2020-02-01T02:02:02Z"));
    // Deleted 1ms after 7d 12h AGP -> eligible for XAP, included
    persistDomainWithLifetime(
        "long-agp-included.longagp",
        Instant.parse("2020-01-24T14:02:01.999Z"),
        Instant.parse("2020-02-01T02:02:02Z"));

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        agp-after.open1,open1,2020-02-01T02:02:02Z
        long-agp-included.longagp,longagp,2020-02-01T02:02:02Z
        short-agp-included.shortagp,shortagp,2020-02-01T02:02:02Z
        """);
  }

  @Test
  void test_repeatedAgpCreateDeleteCycling() throws Exception {
    Instant baseTime = Instant.parse("2020-01-25T00:00:00Z");

    // Earlier XAP drop followed by 20 AGP create/delete cycles -> newest AGP row supersedes drop
    persistDomainWithLifetime(
        "cycled-after-xap.open1", Instant.parse("2019-01-01T00:00:00Z"), baseTime);
    for (int i = 1; i <= 20; i++) {
      Instant cycleStart = baseTime.plus(Duration.ofHours(i));
      persistDomainWithLifetime(
          "cycled-after-xap.open1", cycleStart, cycleStart.plus(Duration.ofMinutes(1)));
    }

    // Earlier XAP drop + 20 AGP create/delete cycles + currently active at END_INSTANT -> excluded
    persistDomainWithLifetime(
        "cycled-then-active.open1", Instant.parse("2019-01-01T00:00:00Z"), baseTime);
    for (int i = 1; i <= 20; i++) {
      Instant cycleStart = baseTime.plus(Duration.ofHours(i));
      persistDomainWithLifetime(
          "cycled-then-active.open1", cycleStart, cycleStart.plus(Duration.ofMinutes(1)));
    }
    persistActiveDomain("cycled-then-active.open1", Instant.parse("2020-02-01T00:00:00Z"));

    // 20 AGP create/delete cycles with no prior XAP drop -> excluded
    for (int i = 1; i <= 20; i++) {
      Instant cycleStart = baseTime.plus(Duration.ofHours(i));
      persistDomainWithLifetime(
          "cycled-agp-only.open1", cycleStart, cycleStart.plus(Duration.ofMinutes(1)));
    }

    // 20 AGP cycles followed by a registration held past 5-day AGP and dropped into XAP -> included
    for (int i = 1; i <= 20; i++) {
      Instant cycleStart = Instant.parse("2020-01-24T00:00:00Z").plus(Duration.ofMinutes(i));
      persistDomainWithLifetime("cycled-then-xap.open1", cycleStart, cycleStart.plusSeconds(30));
    }
    persistDomainWithLifetime(
        "cycled-then-xap.open1",
        Instant.parse("2020-01-25T00:00:00Z"),
        Instant.parse("2020-01-31T00:00:00Z"));

    // 20 AGP cycles followed by a pending future deletion -> included with future deletion time
    for (int i = 1; i <= 20; i++) {
      Instant cycleStart = baseTime.plus(Duration.ofHours(i));
      persistDomainWithLifetime(
          "cycled-then-pending.open1", cycleStart, cycleStart.plus(Duration.ofMinutes(1)));
    }
    persistDomainWithLifetime(
        "cycled-then-pending.open1",
        Instant.parse("2020-01-27T00:00:00Z"),
        Instant.parse("2020-02-08T00:00:00Z"));

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        cycled-then-pending.open1,open1,2020-02-08T00:00:00Z
        cycled-then-xap.open1,open1,2020-01-31T00:00:00Z
        """);
  }

  @Test
  void test_singleXapTld() throws Exception {
    for (String disabledTld : ImmutableSet.of("open2", "closed", "testtld")) {
      persistResource(
          Tld.get(disabledTld)
              .asBuilder()
              .setExpiryAccessPeriodTransitions(
                  ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.DISABLED))
              .build());
    }
    persistDeletedDomain("only.open1", Instant.parse("2020-02-01T02:02:02Z"));
    persistDeletedDomain("disabled.open2", Instant.parse("2020-02-01T02:02:02Z"));

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        only.open1,open1,2020-02-01T02:02:02Z
        """);
  }

  @Test
  void test_queryPlanUsesDistinctOnAndActivePartialIndex() throws Exception {
    persistDeletedDomain("in-xap.open1", Instant.parse("2020-02-01T02:02:02Z"));
    persistActiveDomain("active.open1");

    // Reclaim dead tuples/index bloat and refresh planner statistics left by earlier tests in the
    // shared PostgreSQL container (which clears tables via DELETE rather than TRUNCATE), so the
    // planner evaluates this fixture cleanly instead of picking domain_domain_name_hash or a
    // non-partial index due to stale stats or leftover page bloat.
    try (Connection connection = jpa.getDatabase().createConnection("");
        Statement statement = connection.createStatement()) {
      statement.execute("VACUUM FULL ANALYZE \"Domain\"");
      statement.execute("VACUUM FULL ANALYZE \"Tld\"");
    }

    String plan =
        replicaTm()
            .transact(
                TRANSACTION_REPEATABLE_READ,
                () -> {
                  replicaTm()
                      .getEntityManager()
                      .createNativeQuery("SET LOCAL enable_seqscan = off")
                      .executeUpdate();
                  try (Stream<?> rows =
                      replicaTm()
                          .getEntityManager()
                          .createNativeQuery(
                              "EXPLAIN " + ExportDropListAction.SELECT_DROP_LIST_DOMAINS_STATEMENT)
                          .setParameter("xapTlds", ImmutableSet.of("open1", "open2"))
                          .setParameter("xapWindowStart", NOW.minus(XAP_LENGTH))
                          .getResultStream()) {
                    return rows.map(Object::toString).collect(joining("\n"));
                  }
                });

    assertThat(plan).contains("Unique");
    assertThat(plan).contains("domain_no_duplicate_active");
  }

  @Test
  void test_excludesDomainsCaughtInXap() throws Exception {
    // Dropped into XAP, then re-registered and currently active -> excluded
    persistDomainWithLifetime(
        "caught.open1",
        Instant.parse("2019-01-01T00:00:00Z"),
        Instant.parse("2020-01-30T02:02:02Z"));
    persistActiveDomain("caught.open1", Instant.parse("2020-01-31T02:02:02Z"));

    // Uncaught domain in XAP -> included
    persistDomainWithLifetime(
        "still-in-xap.open1",
        Instant.parse("2019-01-01T00:00:00Z"),
        Instant.parse("2020-01-30T02:02:02Z"));

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        still-in-xap.open1,open1,2020-01-30T02:02:02Z
        """);
  }

  @Test
  void test_excludesDomainsCaughtInXapAndDroppedInAgp() throws Exception {
    // Dropped into XAP, caught during XAP, then deleted during AGP -> excluded
    persistDomainWithLifetime(
        "caught-then-agp.open1",
        Instant.parse("2019-01-01T00:00:00Z"),
        Instant.parse("2020-01-30T02:02:02Z"));
    persistDomainWithLifetime(
        "caught-then-agp.open1",
        Instant.parse("2020-01-31T02:02:02Z"),
        Instant.parse("2020-02-01T02:02:02Z"));

    // Same-instant edge case: caught and AGP-deleted at the exact deletion time of the prior drop
    persistDomainWithLifetime(
        "same-instant-agp.open1",
        Instant.parse("2019-01-01T00:00:00Z"),
        Instant.parse("2020-01-30T02:02:02Z"));
    persistDomainWithLifetime(
        "same-instant-agp.open1",
        Instant.parse("2020-01-30T02:02:02Z"),
        Instant.parse("2020-01-30T02:02:02Z"));

    action.run();

    verifyExportedToDrive("domain_name,tld,deletion_time\n");
  }

  @Test
  void test_supersededDomain_exportsOnlyNewestEligibleDeletion() throws Exception {
    // Dropped into XAP, caught, and later scheduled for a future deletion -> only future row shown
    persistDomainWithLifetime(
        "redropping.open1",
        Instant.parse("2019-01-01T00:00:00Z"),
        Instant.parse("2020-01-24T02:02:02Z"));
    persistDomainWithLifetime(
        "redropping.open1",
        Instant.parse("2020-01-24T12:00:00Z"),
        Instant.parse("2020-03-06T12:00:00Z"));

    // Previously deleted long ago, re-registered, and now in XAP -> newest XAP row shown
    persistDomainWithLifetime(
        "reborn-in-xap.open1",
        Instant.parse("2018-01-01T00:00:00Z"),
        Instant.parse("2019-01-01T00:00:00Z"));
    persistDomainWithLifetime(
        "reborn-in-xap.open1",
        Instant.parse("2019-06-01T00:00:00Z"),
        Instant.parse("2020-01-30T02:02:02Z"));

    // Short-AGP TLD: dropped into XAP, caught, held past AGP, dropped into XAP again -> only latest
    createTld("shortagp");
    persistResource(
        Tld.get("shortagp")
            .asBuilder()
            .setAddGracePeriodLength(Duration.ofMinutes(1))
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.ENABLED))
            .build());
    persistDomainWithLifetime(
        "double-xap.shortagp",
        Instant.parse("2019-01-01T00:00:00Z"),
        Instant.parse("2020-01-30T02:02:02Z"));
    persistDomainWithLifetime(
        "double-xap.shortagp",
        Instant.parse("2020-01-31T02:00:00Z"),
        Instant.parse("2020-01-31T02:05:00Z"));

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        double-xap.shortagp,shortagp,2020-01-31T02:05:00Z
        reborn-in-xap.open1,open1,2020-01-30T02:02:02Z
        redropping.open1,open1,2020-03-06T12:00:00Z
        """);
  }

  @Test
  void test_exportsDropList_excludesTestTldsInProduction() throws Exception {
    RegistryEnvironment.PRODUCTION.setup(systemPropertyExtension);

    // Pending delete and in-XAP domains on REAL TLDs with XAP enabled -> included
    persistDeletedDomain("alpha.open2", Instant.parse("2020-02-04T02:02:02Z"));
    persistDeletedDomain("closed.closed", Instant.parse("2020-02-05T02:02:02Z"));
    persistDeletedDomain("in-xap.open1", Instant.parse("2020-02-01T02:02:02Z"));

    // Pending delete and in-XAP domains on test TLD with XAP enabled -> excluded in PROD
    persistDeletedDomain("test.testtld", Instant.parse("2020-02-06T02:02:02Z"));
    persistDeletedDomain("test-in-xap.testtld", Instant.parse("2020-02-01T02:02:02Z"));

    action.run();

    verifyExportedToDrive(
        """
        domain_name,tld,deletion_time
        alpha.open2,open2,2020-02-04T02:02:02Z
        closed.closed,closed,2020-02-05T02:02:02Z
        in-xap.open1,open1,2020-02-01T02:02:02Z
        """);
  }

  @Test
  void test_skipsDriveExport_whenDriveFolderIdIsEmpty() {
    action.driveFolderId = Optional.empty();
    action.run();
    verifyNoInteractions(driveConnection);
  }

  @Test
  void test_skipsDriveExport_whenDriveFolderIdIsEmptyString() {
    action.driveFolderId = Optional.of("");
    action.run();
    verifyNoInteractions(driveConnection);
  }

  @Test
  void test_emptyDropList_outputsHeaderOnly() throws Exception {
    persistActiveDomain("active.open1");
    action.run();
    verifyExportedToDrive("domain_name,tld,deletion_time\n");
  }

  @Test
  void test_noTldsWithXap_outputsHeaderOnly() throws Exception {
    persistResource(
        Tld.get("open1")
            .asBuilder()
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.DISABLED))
            .build());
    persistResource(
        Tld.get("open2")
            .asBuilder()
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.DISABLED))
            .build());
    persistResource(
        Tld.get("closed")
            .asBuilder()
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.DISABLED))
            .build());
    persistResource(
        Tld.get("testtld")
            .asBuilder()
            .setExpiryAccessPeriodTransitions(
                ImmutableSortedMap.of(START_INSTANT, ExpiryAccessPeriodMode.DISABLED))
            .build());

    persistDeletedDomain("zebra.open1", Instant.parse("2020-02-07T02:02:02Z"));

    action.run();
    verifyExportedToDrive("domain_name,tld,deletion_time\n");
  }

  @Test
  void test_rethrowsRuntimeException_whenDriveFails() throws Exception {
    persistDeletedDomain("alpha.open2", Instant.parse("2020-02-04T02:02:02Z"));
    when(driveConnection.createOrUpdateFile(any(), any(), any(), any()))
        .thenThrow(new IOException("Drive timeout"));

    RuntimeException thrown = assertThrows(RuntimeException.class, () -> action.run());
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo("Error exporting domain drop list to Drive folder drop_list_folder_id");
    assertThat(thrown).hasCauseThat().hasMessageThat().isEqualTo("Drive timeout");
  }
}
