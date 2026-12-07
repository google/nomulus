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

import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static google.registry.flows.domain.DomainFlowUtils.wasDeletedDuringAddGracePeriod;
import static google.registry.model.tld.Tlds.getTldEntities;
import static google.registry.model.tld.Tlds.getTldEntitiesOfType;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_REPEATABLE_READ;
import static google.registry.persistence.transaction.JpaTransactionManager.setQueryFetchSize;
import static google.registry.persistence.transaction.TransactionManagerFactory.replicaTm;
import static google.registry.request.Action.Method.POST;
import static google.registry.util.DateTimeUtils.END_INSTANT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.function.Function.identity;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.flogger.FluentLogger;
import com.google.common.net.MediaType;
import google.registry.config.RegistryConfig.Config;
import google.registry.model.tld.Tld;
import google.registry.model.tld.Tld.ExpiryAccessPeriodMode;
import google.registry.model.tld.Tld.TldType;
import google.registry.request.Action;
import google.registry.request.auth.Auth;
import google.registry.storage.drive.DriveConnection;
import google.registry.util.Clock;
import google.registry.util.RegistryEnvironment;
import jakarta.inject.Inject;
import jakarta.persistence.Tuple;
import jakarta.persistence.TypedQuery;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;

/**
 * An action that exports domains that are currently in or approaching the Expiry Access Period
 * (XAP) across TLDs with XAP enabled to Google Drive.
 */
@Action(
    service = Action.Service.BACKEND,
    path = "/_dr/task/exportDropList",
    method = POST,
    auth = Auth.AUTH_ADMIN)
public class ExportDropListAction implements Runnable {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  static final String DROPLIST_FILENAME = "domain_drop_list.csv";
  static final ImmutableList<String> CSV_HEADER =
      ImmutableList.of("domain_name", "tld", "deletion_time");
  private static final CSVFormat CSV_FORMAT =
      CSVFormat.DEFAULT.builder().setRecordSeparator('\n').get();

  // Override the global Hibernate JDBC fetch size (default 40) because the drop list regularly
  // spans tens of thousands of rows; fetching 1,000 rows per batch cuts JDBC round trips and
  // shortens the REPEATABLE READ snapshot hold time on the read replica.
  private static final int QUERY_FETCH_SIZE = 1000;

  private static final String SELECT_DROP_LIST_DOMAINS_STATEMENT =
      """
      SELECT d.domainName AS domainName,
             d.tld AS tld,
             d.creationTime.creationTime AS creationTime,
             d.deletionTime AS deletionTime
      FROM Domain d
      WHERE d.tld IN :xapTlds
      AND d.deletionTime > :xapWindowStart
      AND d.deletionTime < :endOfTime
      AND NOT EXISTS (
        SELECT 1 FROM Domain d2
        WHERE d2.domainName = d.domainName
        AND (d2.deletionTime > d.deletionTime
          OR (d2.deletionTime = d.deletionTime
            AND d2.creationTime.creationTime > d.creationTime.creationTime))
      )
      ORDER BY d.domainName
      """;

  private record DropListEntry(String domainName, String tld, Instant deletionTime) {}

  @Inject Clock clock;
  @Inject DriveConnection driveConnection;

  @Inject
  @Config("domainDropListDriveFolderId")
  Optional<String> driveFolderId;

  @Inject
  @Config("domainExpiryAccessPeriodTotalLength")
  Duration domainExpiryAccessPeriodTotalLength;

  @Inject
  ExportDropListAction() {}

  @Override
  public void run() {
    if (driveFolderId.isEmpty() || driveFolderId.get().isEmpty()) {
      logger.atInfo().log("Skipping domain drop list export because Drive folder isn't specified.");
      return;
    }

    Instant now = clock.now();
    ImmutableMap<String, Tld> xapTlds =
        (RegistryEnvironment.get() == RegistryEnvironment.PRODUCTION
                ? getTldEntitiesOfType(TldType.REAL)
                : getTldEntities())
            .stream()
                .filter(
                    tld -> tld.getExpiryAccessPeriodModeAt(now) == ExpiryAccessPeriodMode.ENABLED)
                .collect(toImmutableMap(Tld::getTldStr, identity()));
    logger.atInfo().log(
        "Exporting domain drop list for TLDs with XAP enabled: %s", xapTlds.keySet());

    if (xapTlds.isEmpty()) {
      logger.atInfo().log("No TLDs found with XAP enabled.");
      exportToDrive(createCsv(ImmutableList.of()));
      return;
    }

    Instant xapWindowStart = now.minus(domainExpiryAccessPeriodTotalLength);
    // Any database transaction failures will throw an unchecked PersistenceException, causing
    // RequestHandler to set HTTP 500 so Cloud Tasks can retry the task on retryable-cron-tasks.
    List<Tuple> queryResults =
        replicaTm()
            .transact(
                TRANSACTION_REPEATABLE_READ,
                () -> {
                  TypedQuery<Tuple> query =
                      replicaTm()
                          .query(SELECT_DROP_LIST_DOMAINS_STATEMENT, Tuple.class)
                          .setParameter("xapTlds", xapTlds.keySet())
                          .setParameter("xapWindowStart", xapWindowStart)
                          .setParameter("endOfTime", END_INSTANT);
                  setQueryFetchSize(query, QUERY_FETCH_SIZE);
                  return query.getResultList();
                });

    ImmutableList<DropListEntry> dropListEntries =
        queryResults.stream()
            .filter(
                row ->
                    !wasDeletedDuringAddGracePeriod(
                        row.get("creationTime", Instant.class),
                        row.get("deletionTime", Instant.class),
                        xapTlds.get(row.get("tld", String.class))))
            .map(
                row ->
                    new DropListEntry(
                        row.get("domainName", String.class),
                        row.get("tld", String.class),
                        row.get("deletionTime", Instant.class)))
            .collect(toImmutableList());

    exportToDrive(createCsv(dropListEntries));
  }

  private static String createCsv(ImmutableList<DropListEntry> entries) {
    StringWriter stringWriter = new StringWriter();
    try (CSVPrinter printer = new CSVPrinter(stringWriter, CSV_FORMAT)) {
      printer.printRecord(CSV_HEADER);
      for (DropListEntry entry : entries) {
        printer.printRecord(entry.domainName(), entry.tld(), entry.deletionTime());
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to create drop list CSV", e);
    }
    return stringWriter.toString();
  }

  private void exportToDrive(String csvContent) {
    verifyNotNull(driveConnection, "Expecting non-null driveConnection");
    try {
      String resultMsg =
          driveConnection.createOrUpdateFile(
              DROPLIST_FILENAME,
              MediaType.CSV_UTF_8,
              driveFolderId.get(),
              csvContent.getBytes(UTF_8));
      logger.atInfo().log("Exporting domain drop list succeeded, response was: %s", resultMsg);
    } catch (IOException e) {
      // Rethrow as an unchecked exception so RequestHandler sets HTTP 500, causing Cloud Tasks to
      // retry this action on the retryable-cron-tasks queue upon transient Drive failures.
      throw new RuntimeException(
          String.format("Error exporting domain drop list to Drive folder %s", driveFolderId.get()),
          e);
    }
  }
}
