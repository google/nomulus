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

import static com.google.common.base.Preconditions.checkArgument;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.JsonElement;
import google.registry.model.console.ConsolePermission;
import google.registry.model.console.ConsoleUpdateHistory;
import google.registry.model.domain.Domain;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.EppXmlTransformer;
import google.registry.model.eppinput.EppInput;
import google.registry.model.eppoutput.Result;
import google.registry.model.tld.RegistryLockDao;
import google.registry.xml.ValidationMode;
import google.registry.xml.XmlException;
import java.time.Instant;
import java.util.Optional;

/**
 * A type of EPP action to perform on domain(s), run by the {@link ConsoleBulkDomainAction}.
 *
 * <p>Each {@link BulkAction} defines the class that extends that action, including the EPP XML that
 * will be run and the permission required.
 */
public abstract class ConsoleDomainActionType {

  /** Outcome of planning a bulk Console action for an existing owned {@link Domain}. */
  sealed interface ActionPlan {
    record ExecuteEpp(String xml) implements ActionPlan {}

    record Noop() implements ActionPlan {}

    record Reject(Result.Code code, String message) implements ActionPlan {}
  }

  enum BulkAction {
    DELETE(ConsoleBulkDomainDeleteActionType.class),
    SUSPEND(ConsoleBulkDomainSuspendActionType.class),
    UNSUSPEND(ConsoleBulkDomainUnsuspendActionType.class);

    private final Class<? extends ConsoleDomainActionType> actionClass;

    BulkAction(Class<? extends ConsoleDomainActionType> actionClass) {
      this.actionClass = actionClass;
    }

    public Class<? extends ConsoleDomainActionType> getActionClass() {
      return actionClass;
    }
  }

  static ConsoleDomainActionType parseActionType(String bulkDomainAction, JsonElement jsonElement) {
    BulkAction bulkAction = BulkAction.valueOf(bulkDomainAction);
    try {
      return bulkAction.getActionClass().getConstructor(JsonElement.class).newInstance(jsonElement);
    } catch (ReflectiveOperationException e) {
      if (e.getCause() instanceof IllegalArgumentException illegalArgumentException) {
        throw illegalArgumentException;
      }
      throw new RuntimeException(e); // shouldn't happen
    }
  }

  // Bounds metadata reason length to prevent XML and DomainHistory amplification on bulk batches.
  static final int MAX_REASON_LENGTH = 1024;

  private final String reason;

  public ConsoleDomainActionType(JsonElement jsonElement) {
    JsonElement reasonElement = jsonElement.getAsJsonObject().get("reason");
    checkArgument(
        reasonElement != null
            && reasonElement.isJsonPrimitive()
            && reasonElement.getAsJsonPrimitive().isString(),
        "Reason must be a string");
    String parsedReason = reasonElement.getAsString();
    checkArgument(
        parsedReason.length() <= MAX_REASON_LENGTH,
        "Reason must be at most %s characters",
        MAX_REASON_LENGTH);
    checkArgument(isValidXml10String(parsedReason), "Reason contains invalid XML characters");
    this.reason = parsedReason;
  }

  /** Returns the operator-supplied reason for this action. */
  protected String getReason() {
    return reason;
  }

  /** Plans the EPP action for the loaded {@link Domain}. */
  abstract ActionPlan planForDomain(Domain domain, String registryAdminClientId);

  /** Returns the permission necessary to successfully perform this action. */
  public abstract ConsolePermission getNecessaryPermission();

  /**
   * Returns whether the EPP command for this action runs with superuser privileges.
   *
   * <p>This is evaluated only after {@link #getNecessaryPermission()} has been verified, and it
   * applies to all users regardless of whether they are admins.
   */
  public abstract boolean runAsSuperuser();

  /** Returns the type of history / audit logging object to save. */
  public abstract ConsoleUpdateHistory.Type getConsoleUpdateHistoryType();

  /**
   * Marshals {@code eppInput} leniently so {@code EppController} remains the single strict XSD
   * validation boundary.
   */
  protected static String marshalEppInput(EppInput eppInput) {
    try {
      return new String(EppXmlTransformer.marshalInput(eppInput, ValidationMode.LENIENT), UTF_8);
    } catch (XmlException e) {
      throw new RuntimeException("Failed to marshal EPP command", e);
    }
  }

  /**
   * Returns whether the domain has an active verified {@link RegistryLock} not superseded by a
   * newer verified unlock, ordered by authoritative database revision ID.
   */
  static boolean hasActiveVerifiedRegistryLock(String repoId) {
    Optional<RegistryLock> latestLock = RegistryLockDao.getMostRecentVerifiedLockByRepoId(repoId);
    if (latestLock.isEmpty()) {
      return false;
    }
    Optional<RegistryLock> latestUnlock =
        RegistryLockDao.getMostRecentVerifiedUnlockByRepoId(repoId);
    if (latestUnlock.isEmpty()) {
      return true;
    }
    return latestLock.get().getRevisionId() > latestUnlock.get().getRevisionId();
  }

  /**
   * Returns a rejection plan if {@code domain} has an active verified {@link RegistryLock} row
   * without all three {@code REGISTRY_LOCK_STATUSES} present in EPP.
   */
  static Optional<ActionPlan> rejectInconsistentRegistryLock(Domain domain, boolean hasActiveLock) {
    if (hasActiveLock && !domain.getStatusValues().containsAll(REGISTRY_LOCK_STATUSES)) {
      return Optional.of(
          new ActionPlan.Reject(
              Result.Code.STATUS_PROHIBITS_OPERATION,
              String.format(
                  "Domain %s has an active registry lock record inconsistent with its EPP"
                      + " statuses; use the nomulus CLI to reconcile it",
                  domain.getDomainName())));
    }
    return Optional.empty();
  }

  /**
   * Returns a rejection plan if {@code domain} has an unexpired unverified {@link RegistryLock}
   * request that bulk status changes could race with or delete.
   */
  static Optional<ActionPlan> rejectPendingLockRequest(Domain domain) {
    if (RegistryLockDao.hasUnexpiredPendingLockRequest(domain.getRepoId(), tm().getTxTime())) {
      return Optional.of(
          new ActionPlan.Reject(
              Result.Code.STATUS_PROHIBITS_OPERATION,
              String.format(
                  "Domain %s has a pending registry lock request; use the nomulus CLI to update it",
                  domain.getDomainName())));
    }
    return Optional.empty();
  }

  /**
   * Returns the earliest scheduled relock time among the domain's unfulfilled automated relocks
   * that apply to the domain's current sponsoring registrar or are superuser unlocks under {@code
   * registryAdminClientId} and have not been superseded by a newer verified lock.
   */
  static Optional<Instant> getPendingAutomatedRelockTime(
      Domain domain, String registryAdminClientId) {
    return RegistryLockDao.getUnrelockedVerifiedUnlocksByRepoId(domain.getRepoId()).stream()
        .filter(
            unlock ->
                unlock.getRelockDuration().isPresent()
                    && (unlock.getRegistrarId().equals(domain.getCurrentSponsorRegistrarId())
                        || (unlock.isSuperuser()
                            && registryAdminClientId.equals(unlock.getRegistrarId())))
                    && !RegistryLockDao.hasVerifiedLockAfterRevision(
                        domain.getRepoId(), unlock.getRevisionId(), unlock.isSuperuser()))
        .map(
            unlock -> unlock.getUnlockCompletionTime().get().plus(unlock.getRelockDuration().get()))
        .min(Instant::compareTo);
  }

  static boolean isValidXml10String(String value) {
    for (int i = 0; i < value.length(); ) {
      char c = value.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
          return false;
        }
        i += 2;
      } else if (Character.isLowSurrogate(c)) {
        return false;
      } else {
        boolean validBmp =
            c == 0x9
                || c == 0xA
                || c == 0xD
                || (c >= 0x20 && c <= 0xD7FF)
                || (c >= 0xE000 && c <= 0xFFFD);
        if (!validBmp) {
          return false;
        }
        i++;
      }
    }
    return true;
  }
}
