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

import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Sets;
import com.google.gson.JsonElement;
import google.registry.model.console.ConsolePermission;
import google.registry.model.console.ConsoleUpdateHistory;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainCommand;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.eppinput.EppExtensions;
import google.registry.model.eppinput.EppInput;
import google.registry.model.eppoutput.Result;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;

/** An action that will suspend the given domain, assigning any missing server statuses. */
public class ConsoleBulkDomainSuspendActionType extends ConsoleDomainActionType {

  static final ImmutableSet<StatusValue> SUSPEND_STATUSES =
      ImmutableSet.of(
          StatusValue.SERVER_DELETE_PROHIBITED,
          StatusValue.SERVER_HOLD,
          StatusValue.SERVER_RENEW_PROHIBITED,
          StatusValue.SERVER_TRANSFER_PROHIBITED,
          StatusValue.SERVER_UPDATE_PROHIBITED);

  public ConsoleBulkDomainSuspendActionType(JsonElement jsonElement) {
    super(jsonElement);
  }

  @Override
  ActionPlan planForDomain(Domain domain, String registryAdminClientId) {
    Optional<ActionPlan> disallowed = rejectDisallowedDomainState(domain);
    if (disallowed.isPresent()) {
      return disallowed.get();
    }
    ImmutableSet<StatusValue> domainStatuses = domain.getStatusValues();
    ImmutableSet<StatusValue> toAdd =
        ImmutableSet.copyOf(Sets.difference(SUSPEND_STATUSES, domainStatuses));
    if (toAdd.isEmpty()) {
      return new ActionPlan.Noop();
    }
    boolean hasActiveLock = hasActiveVerifiedRegistryLock(domain.getRepoId());
    Optional<ActionPlan> inconsistentLock = rejectInconsistentRegistryLock(domain, hasActiveLock);
    if (inconsistentLock.isPresent()) {
      return inconsistentLock.get();
    }
    Optional<ActionPlan> pendingLock = rejectPendingLockRequest(domain);
    if (pendingLock.isPresent()) {
      return pendingLock.get();
    }
    if (!Collections.disjoint(domainStatuses, REGISTRY_LOCK_STATUSES) && !hasActiveLock) {
      return new ActionPlan.Reject(
          Result.Code.STATUS_PROHIBITS_OPERATION,
          String.format(
              "Domain %s has pre-existing server lock statuses without an active registry lock;"
                  + " use the nomulus CLI to suspend it",
              domain.getDomainName()));
    }
    if (!hasActiveLock
        && getPendingAutomatedRelockTime(domain, registryAdminClientId).isPresent()) {
      return new ActionPlan.Reject(
          Result.Code.STATUS_PROHIBITS_OPERATION,
          String.format(
              "Domain %s has an unfulfilled automated registry relock; use the nomulus CLI to"
                  + " suspend it",
              domain.getDomainName()));
    }
    return new ActionPlan.ExecuteEpp(
        marshalStatusUpdateXml(
            domain.getDomainName(),
            toAdd,
            ImmutableSet.of(),
            "Console suspension: " + getReason()));
  }

  static Optional<ActionPlan> rejectDisallowedDomainState(Domain domain) {
    if (domain.getStatusValues().contains(StatusValue.PENDING_DELETE)) {
      return Optional.of(
          new ActionPlan.Reject(
              Result.Code.STATUS_PROHIBITS_OPERATION,
              String.format(
                  "Domain %s is in pending delete; use the nomulus CLI to update it",
                  domain.getDomainName())));
    }
    if (domain.getAutorenewEndTime().isPresent()) {
      return Optional.of(
          new ActionPlan.Reject(
              Result.Code.STATUS_PROHIBITS_OPERATION,
              String.format(
                  "Domain %s has autorenew disabled; use the nomulus CLI to update it",
                  domain.getDomainName())));
    }
    return Optional.empty();
  }

  static String marshalStatusUpdateXml(
      String domainName,
      Set<StatusValue> addStatuses,
      Set<StatusValue> removeStatuses,
      String metadataReason) {
    DomainCommand.Update.Builder updateBuilder =
        new DomainCommand.Update.Builder().setTargetId(domainName);
    if (!addStatuses.isEmpty()) {
      updateBuilder.setInnerAdd(
          new DomainCommand.Update.DomainAddRemove.Builder()
              .setStatusValues(ImmutableSortedSet.copyOf(addStatuses))
              .build());
    }
    if (!removeStatuses.isEmpty()) {
      updateBuilder.setInnerRemove(
          new DomainCommand.Update.DomainAddRemove.Builder()
              .setStatusValues(ImmutableSortedSet.copyOf(removeStatuses))
              .build());
    }
    EppInput eppInput =
        EppInput.create(
                EppInput.Update.create(updateBuilder.build()),
                EppExtensions.toolMetadata(metadataReason, false))
            .withClTrid("RegistryConsole");
    return marshalEppInput(eppInput);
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
    return ConsoleUpdateHistory.Type.DOMAIN_SUSPEND;
  }
}
