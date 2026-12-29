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

import static com.google.common.collect.ImmutableSortedSet.toImmutableSortedSet;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.util.PreconditionsUtils.checkArgumentNotNull;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Ordering;
import google.registry.model.eppcommon.StatusValue;
import java.util.Collection;

/** Data access object for {@link DomainAdminServerStatus}. */
public final class DomainAdminServerStatusDao {

  private DomainAdminServerStatusDao() {}

  /** Loads all {@link DomainAdminServerStatus} rows for a domain, ordered by status name. */
  public static ImmutableList<DomainAdminServerStatus> loadByDomainRepoId(String domainRepoId) {
    tm().assertInTransaction();
    checkArgumentNotNull(domainRepoId, "Domain repo ID cannot be null");
    return ImmutableList.copyOf(
        tm().query(
                "SELECT s FROM DomainAdminServerStatus s WHERE s.domainRepoId = :domainRepoId"
                    + " ORDER BY s.status ASC",
                DomainAdminServerStatus.class)
            .setParameter("domainRepoId", domainRepoId)
            .getResultList());
  }

  /** Loads the admin-applied {@link StatusValue}s for a domain, ordered naturally. */
  public static ImmutableSortedSet<StatusValue> loadStatusesByDomainRepoId(String domainRepoId) {
    return loadByDomainRepoId(domainRepoId).stream()
        .map(DomainAdminServerStatus::getStatus)
        .collect(toImmutableSortedSet(Ordering.natural()));
  }

  /** Batch-loads {@link DomainAdminServerStatus} rows grouped by domain repo ID. */
  public static ImmutableListMultimap<String, DomainAdminServerStatus> loadByDomainRepoIds(
      Collection<String> domainRepoIds) {
    tm().assertInTransaction();
    checkArgumentNotNull(domainRepoIds, "Domain repo IDs cannot be null");
    if (domainRepoIds.isEmpty()) {
      return ImmutableListMultimap.of();
    }
    ImmutableList<DomainAdminServerStatus> rows =
        ImmutableList.copyOf(
            tm().query(
                    "SELECT s FROM DomainAdminServerStatus s WHERE s.domainRepoId IN"
                        + " :domainRepoIds ORDER BY s.domainRepoId ASC, s.status ASC",
                    DomainAdminServerStatus.class)
                .setParameter("domainRepoIds", domainRepoIds)
                .getResultList());
    return Multimaps.index(rows, DomainAdminServerStatus::getDomainRepoId);
  }

  /** Batch-loads sorted admin-applied {@link StatusValue} sets keyed by domain repo ID. */
  public static ImmutableMap<String, ImmutableSortedSet<StatusValue>> loadStatusesByDomainRepoIds(
      Collection<String> domainRepoIds) {
    ImmutableListMultimap<String, DomainAdminServerStatus> rowsByRepoId =
        loadByDomainRepoIds(domainRepoIds);
    ImmutableMap.Builder<String, ImmutableSortedSet<StatusValue>> result =
        new ImmutableMap.Builder<>();
    for (String repoId : rowsByRepoId.keySet()) {
      result.put(
          repoId,
          rowsByRepoId.get(repoId).stream()
              .map(DomainAdminServerStatus::getStatus)
              .collect(toImmutableSortedSet(Ordering.natural())));
    }
    return result.build();
  }

  /** Returns true if the domain has at least one {@link DomainAdminServerStatus} row. */
  public static boolean hasAdminServerStatuses(String domainRepoId) {
    tm().assertInTransaction();
    checkArgumentNotNull(domainRepoId, "Domain repo ID cannot be null");
    return tm().query(
                "SELECT COUNT(*) FROM DomainAdminServerStatus s WHERE s.domainRepoId ="
                    + " :domainRepoId",
                Long.class)
            .setParameter("domainRepoId", domainRepoId)
            .getSingleResult()
        > 0;
  }

  /** Upserts a single {@link DomainAdminServerStatus} row. */
  public static void save(DomainAdminServerStatus status) {
    tm().assertInTransaction();
    checkArgumentNotNull(status, "Domain admin server status cannot be null");
    tm().put(status);
  }

  /** Upserts a batch of {@link DomainAdminServerStatus} rows. */
  public static void saveAll(Collection<DomainAdminServerStatus> statuses) {
    tm().assertInTransaction();
    checkArgumentNotNull(statuses, "Domain admin server statuses cannot be null");
    if (!statuses.isEmpty()) {
      tm().putAll(ImmutableList.copyOf(statuses));
    }
  }

  /** Deletes all {@link DomainAdminServerStatus} rows for a domain without reloading them. */
  public static int deleteByDomainRepoId(String domainRepoId) {
    tm().assertInTransaction();
    checkArgumentNotNull(domainRepoId, "Domain repo ID cannot be null");
    return tm().query("DELETE FROM DomainAdminServerStatus WHERE domainRepoId = :domainRepoId")
        .setParameter("domainRepoId", domainRepoId)
        .executeUpdate();
  }

  /** Deletes the specified {@link StatusValue} rows for a domain without reloading mutated rows. */
  public static int deleteByDomainRepoIdAndStatuses(
      String domainRepoId, Collection<StatusValue> statuses) {
    tm().assertInTransaction();
    checkArgumentNotNull(domainRepoId, "Domain repo ID cannot be null");
    checkArgumentNotNull(statuses, "Statuses cannot be null");
    if (statuses.isEmpty()) {
      return 0;
    }
    return tm().query(
            "DELETE FROM DomainAdminServerStatus WHERE domainRepoId = :domainRepoId AND status IN"
                + " :statuses")
        .setParameter("domainRepoId", domainRepoId)
        .setParameter("statuses", statuses)
        .executeUpdate();
  }
}
