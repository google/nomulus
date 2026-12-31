// Copyright 2025 The Nomulus Authors. All Rights Reserved.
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

package google.registry.ui.server.console.domains;

import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static google.registry.ui.server.console.domains.ConsoleBulkDomainSuspendActionType.SUSPEND_STATUSES;
import static google.registry.ui.server.console.domains.ConsoleBulkDomainSuspendActionType.marshalStatusUpdateXml;
import static google.registry.ui.server.console.domains.ConsoleBulkDomainSuspendActionType.rejectDisallowedDomainState;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.gson.JsonElement;
import google.registry.model.console.ConsolePermission;
import google.registry.model.console.ConsoleUpdateHistory;
import google.registry.model.domain.Domain;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.eppoutput.Result;
import java.time.Instant;
import java.util.Collections;
import java.util.Optional;

/**
 * An action that will unsuspend the given domain, removing present suspension statuses while
 * preserving any active verified registry lock.
 */
public class ConsoleBulkDomainUnsuspendActionType extends ConsoleDomainActionType {

  private static final ImmutableSet<StatusValue> SUSPENSION_INDICATOR_STATUSES =
      Sets.difference(SUSPEND_STATUSES, REGISTRY_LOCK_STATUSES).immutableCopy();

  public ConsoleBulkDomainUnsuspendActionType(JsonElement jsonElement) {
    super(jsonElement);
  }

  @Override
  ActionPlan planForDomain(Domain domain, String registryAdminClientId) {
    Optional<ActionPlan> disallowed = rejectDisallowedDomainState(domain);
    if (disallowed.isPresent()) {
      return disallowed.get();
    }
    boolean hasActiveLock = hasActiveVerifiedRegistryLock(domain.getRepoId());
    Optional<ActionPlan> inconsistentLock = rejectInconsistentRegistryLock(domain, hasActiveLock);
    if (inconsistentLock.isPresent()) {
      return inconsistentLock.get();
    }
    ImmutableSet<StatusValue> domainStatuses = domain.getStatusValues();
    if (Collections.disjoint(domainStatuses, SUSPENSION_INDICATOR_STATUSES)) {
      return new ActionPlan.Noop();
    }
    Optional<ActionPlan> pendingLock = rejectPendingLockRequest(domain);
    if (pendingLock.isPresent()) {
      return pendingLock.get();
    }
    if (!hasActiveLock
        && !Collections.disjoint(domainStatuses, REGISTRY_LOCK_STATUSES)
        && !domainStatuses.containsAll(SUSPEND_STATUSES)) {
      return new ActionPlan.Reject(
          Result.Code.STATUS_PROHIBITS_OPERATION,
          String.format(
              "Domain %s has partial server lock statuses without an active registry lock;"
                  + " use the nomulus CLI to unsuspend it",
              domain.getDomainName()));
    }
    if (!hasActiveLock) {
      Optional<Instant> pendingRelockTime =
          getPendingAutomatedRelockTime(domain, registryAdminClientId);
      if (pendingRelockTime.isPresent() && !tm().getTxTime().isBefore(pendingRelockTime.get())) {
        return new ActionPlan.Reject(
            Result.Code.STATUS_PROHIBITS_OPERATION,
            String.format(
                "Domain %s has an overdue automated registry relock; use the nomulus CLI to"
                    + " reconcile it",
                domain.getDomainName()));
      }
    }
    ImmutableSet<StatusValue> removableStatuses =
        hasActiveLock ? SUSPENSION_INDICATOR_STATUSES : SUSPEND_STATUSES;
    ImmutableSet<StatusValue> toRemove =
        ImmutableSet.copyOf(Sets.intersection(removableStatuses, domainStatuses));
    return new ActionPlan.ExecuteEpp(
        marshalStatusUpdateXml(
            domain.getDomainName(),
            ImmutableSet.of(),
            toRemove,
            "Console unsuspension: " + getReason()));
  }

  @Override
  public ConsolePermission getNecessaryPermission() {
    return ConsolePermission.SUSPEND_DOMAIN;
  }

  @Override
  public boolean runAsSuperuser() {
    return true;
  }

  @Override
  public ConsoleUpdateHistory.Type getConsoleUpdateHistoryType() {
    return ConsoleUpdateHistory.Type.DOMAIN_UNSUSPEND;
  }
}
