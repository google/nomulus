// Copyright 2017 The Nomulus Authors. All Rights Reserved.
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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.util.DateTimeUtils.formatInstant;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import google.registry.model.ForeignKeyUtils;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.DomainAuthInfo;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.AuthInfo.PasswordAuth;
import google.registry.model.tld.RegistryLockDao;
import google.registry.persistence.transaction.QueryComposer.Comparator;
import google.registry.util.DomainNameUtils;
import java.io.PrintStream;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Command to show a domain resource. */
@Parameters(separators = " =", commandDescription = "Show domain resource(s)")
final class GetDomainCommand extends GetEppResourceCommand {

  @Parameter(names = "--show_deleted", description = "Include deleted domains in the print out")
  private boolean showDeleted = false;

  @Parameter(
      names = "--show_authcode",
      description = "Include domain authentication code in output",
      arity = 1)
  private boolean showAuthcode = false;

  @Parameter(
      description = "Fully qualified domain name(s)",
      required = true)
  private List<String> mainParameters;

  private record DomainDisplayData(
      Domain domain,
      ImmutableList<DomainAdminServerStatus> adminStatuses,
      Optional<RegistryLock> activeLock) {}

  @Override
  public void runAndPrint() {
    PrintStream out = System.out;
    for (String domainName : mainParameters) {
      String canonicalDomain = DomainNameUtils.canonicalizeHostname(domainName);
      if (showDeleted) {
        ImmutableList<DomainDisplayData> entries =
            tm().transact(() -> loadAllDomainsWithMetadata(canonicalDomain));
        for (DomainDisplayData entry : entries) {
          printDomainWithMetadata(canonicalDomain, entry, out);
        }
      } else {
        Optional<DomainDisplayData> entry =
            tm().transact(() -> loadActiveDomainWithMetadata(canonicalDomain));
        if (entry.isPresent()) {
          printDomainWithMetadata(canonicalDomain, entry.get(), out);
        } else {
          printResource("Domain", canonicalDomain, Optional.empty());
        }
      }
    }
  }

  private Optional<DomainDisplayData> loadActiveDomainWithMetadata(String canonicalDomain) {
    Optional<Domain> maybeDomain =
        ForeignKeyUtils.loadResource(Domain.class, canonicalDomain, readTimestamp);
    if (maybeDomain.isEmpty()) {
      return Optional.empty();
    }
    Domain domain = maybeDomain.get();
    ImmutableList<DomainAdminServerStatus> adminStatuses =
        DomainAdminServerStatusDao.loadByDomainRepoId(domain.getRepoId());
    Optional<RegistryLock> activeLock =
        RegistryLockDao.getMostRecentVerifiedLockByRepoId(domain.getRepoId());
    return Optional.of(new DomainDisplayData(domain, adminStatuses, activeLock));
  }

  private ImmutableList<DomainDisplayData> loadAllDomainsWithMetadata(String canonicalDomain) {
    ImmutableList<Domain> domains =
        ImmutableList.copyOf(
            tm().createQueryComposer(Domain.class)
                .where("domainName", Comparator.EQ, canonicalDomain)
                .orderBy("creationTime")
                .list());
    if (domains.isEmpty()) {
      return ImmutableList.of();
    }
    ImmutableList<String> repoIds =
        domains.stream().map(Domain::getRepoId).collect(toImmutableList());
    ImmutableListMultimap<String, DomainAdminServerStatus> adminStatusesByRepoId =
        DomainAdminServerStatusDao.loadByDomainRepoIds(repoIds);
    ImmutableMap<String, RegistryLock> activeLocksByRepoId = loadActiveLocksByRepoIds(repoIds);
    return domains.stream()
        .map(
            domain ->
                new DomainDisplayData(
                    domain,
                    adminStatusesByRepoId.get(domain.getRepoId()),
                    Optional.ofNullable(activeLocksByRepoId.get(domain.getRepoId()))))
        .collect(toImmutableList());
  }

  private static ImmutableMap<String, RegistryLock> loadActiveLocksByRepoIds(
      ImmutableList<String> repoIds) {
    List<RegistryLock> locks =
        tm().query(
                "SELECT lock FROM RegistryLock lock WHERE lock.repoId IN :repoIds AND"
                    + " lock.lockCompletionTime IS NOT NULL AND lock.unlockCompletionTime IS NULL"
                    + " ORDER BY lock.revisionId DESC",
                RegistryLock.class)
            .setParameter("repoIds", repoIds)
            .getResultList();
    return locks.stream()
        .collect(
            ImmutableMap.toImmutableMap(
                RegistryLock::getRepoId, Function.identity(), (first, second) -> first));
  }

  private void printDomainWithMetadata(
      String canonicalDomain, DomainDisplayData entry, PrintStream out) {
    printResource("Domain", canonicalDomain, Optional.of(censorAuthcode(entry.domain())));
    if (!entry.adminStatuses().isEmpty()) {
      ImmutableList<String> statusNames =
          entry.adminStatuses().stream().map(s -> s.getStatus().name()).collect(toImmutableList());
      out.println(String.format("Admin server statuses: [%s]", Joiner.on(", ").join(statusNames)));
      for (DomainAdminServerStatus status : entry.adminStatuses()) {
        out.println(formatAdminServerStatusDetail(status));
      }
    }
    if (entry.activeLock().isPresent()) {
      out.println(formatActiveRegistryLock(entry.activeLock().get()));
    }
  }

  private static String formatAdminServerStatusDetail(DomainAdminServerStatus status) {
    ImmutableList.Builder<String> fields = new ImmutableList.Builder<>();
    status.getAppliedBy().ifPresent(actor -> fields.add("appliedBy=" + sanitizeSingleLine(actor)));
    fields.add("appliedTime=" + formatInstant(status.getAppliedTime()));
    status.getReason().ifPresent(reason -> fields.add("reason=" + sanitizeSingleLine(reason)));
    return String.format(
        "  %s: %s", status.getStatus().name(), Joiner.on(", ").join(fields.build()));
  }

  private static String formatActiveRegistryLock(RegistryLock lock) {
    ImmutableList.Builder<String> fields = new ImmutableList.Builder<>();
    fields.add("registrarId=" + sanitizeSingleLine(lock.getRegistrarId()));
    fields.add("superuser=" + lock.isSuperuser());
    lock.getLockCompletionTime().ifPresent(time -> fields.add("lockedAt=" + formatInstant(time)));
    if (lock.getRegistryLockEmail() != null) {
      fields.add("email=" + sanitizeSingleLine(lock.getRegistryLockEmail()));
    }
    lock.getUnlockRequestTime()
        .ifPresent(time -> fields.add("unlockRequestedAt=" + formatInstant(time)));
    return "Active registry lock: " + Joiner.on(", ").join(fields.build());
  }

  private static String sanitizeSingleLine(String value) {
    StringBuilder sanitized = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isISOControl(c)
          || Character.getType(c) == Character.LINE_SEPARATOR
          || Character.getType(c) == Character.PARAGRAPH_SEPARATOR) {
        sanitized.append(' ');
      } else {
        sanitized.append(c);
      }
    }
    return sanitized.toString();
  }

  private Domain censorAuthcode(Domain domain) {
    if (showAuthcode || domain.getAuthInfo() == null) {
      return domain;
    }
    return domain
        .asBuilder()
        .setAuthInfo(DomainAuthInfo.create(PasswordAuth.create("[REDACTED]")))
        .build();
  }
}
