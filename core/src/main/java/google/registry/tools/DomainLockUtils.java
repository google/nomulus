// Copyright 2019 The Nomulus Authors. All Rights Reserved.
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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static google.registry.batch.AsyncTaskEnqueuer.QUEUE_ASYNC_ACTIONS;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import google.registry.batch.CloudTasksUtils;
import google.registry.batch.RelockDomainAction;
import google.registry.config.RegistryConfig.Config;
import google.registry.model.ForeignKeyUtils;
import google.registry.model.billing.BillingBase.Reason;
import google.registry.model.billing.BillingEvent;
import google.registry.model.console.ConsolePermission;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.DomainHistory;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.registrar.Registrar;
import google.registry.model.reporting.HistoryEntry;
import google.registry.model.tld.RegistryLockDao;
import google.registry.model.tld.Tld;
import google.registry.request.Action;
import google.registry.util.StringGenerator;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import javax.annotation.Nullable;

/**
 * Utility functions for validating and applying {@link RegistryLock}s.
 *
 * <p>For both locks and unlocks, a lock must be requested via the createRegistry*Request methods
 * then verified through the verifyAndApply* methods. These methods will verify that the domain in
 * question is in a lock/unlockable state and will return the lock object.
 */
public final class DomainLockUtils {

  private static final int VERIFICATION_CODE_LENGTH = 32;

  private static final String ADMIN_UNLOCK_CODE_PREFIX = "admin_";

  // Cloud Tasks caps task schedule times at 30 days from creation; 29 days leaves headroom for
  // clock skew when enqueuing the relock task after unlock commits.
  private static final Duration MAX_RELOCK_DURATION = Duration.ofDays(29);

  private static final ImmutableSet<StatusValue> UNLOCK_DISALLOWED_SERVER_STATUSES =
      ImmutableSet.of(StatusValue.SERVER_HOLD, StatusValue.SERVER_RENEW_PROHIBITED);

  private final StringGenerator stringGenerator;
  private final String registryAdminRegistrarId;
  private final CloudTasksUtils cloudTasksUtils;

  @Inject
  public DomainLockUtils(
      @Named("base58StringGenerator") StringGenerator stringGenerator,
      @Config("registryAdminClientId") String registryAdminRegistrarId,
      CloudTasksUtils cloudTasksUtils) {
    this.stringGenerator = stringGenerator;
    this.registryAdminRegistrarId = registryAdminRegistrarId;
    this.cloudTasksUtils = cloudTasksUtils;
  }

  /**
   * Creates and persists a lock request when requested by a user.
   *
   * <p>The lock will not be applied until {@link #verifyVerificationCode} is called.
   */
  public RegistryLock saveNewRegistryLockRequest(
      String domainName, String registrarId, @Nullable String registryLockEmail, boolean isAdmin) {
    return tm().transact(
            () ->
                RegistryLockDao.save(
                    createLockBuilder(
                            domainName, Optional.empty(), registrarId, registryLockEmail, isAdmin)
                        .build()));
  }

  /**
   * Creates and persists an unlock request when requested by a user.
   *
   * <p>The unlock will not be applied until {@link #verifyVerificationCode} is called.
   */
  public RegistryLock saveNewRegistryUnlockRequest(
      String domainName, String registrarId, boolean isAdmin, Optional<Duration> relockDuration) {
    return tm().transact(
            () ->
                RegistryLockDao.save(
                    createUnlockBuilder(domainName, registrarId, isAdmin, relockDuration, true)
                        .build()));
  }

  /**
   * Verifies and applies the lock/unlock request previously requested given a verification code.
   *
   * <p>This assumes that the lock object / domain in question has a pending lock or unlock.
   */
  public RegistryLock verifyVerificationCode(String verificationCode, User user) {
    RegistryLock result =
        tm().transact(
                () -> {
                  RegistryLock lock = getByVerificationCode(verificationCode);
                  if (lock.getLockCompletionTime().isEmpty()
                      && lock.getUnlockCompletionTime().isEmpty()) {
                    return verifyAndApplyLock(lock, user);
                  } else if (lock.getUnlockRequestTime().isPresent()
                      && lock.getUnlockCompletionTime().isEmpty()) {
                    return verifyAndApplyUnlock(lock, user);
                  } else {
                    throw new IllegalArgumentException(
                        String.format(
                            "Lock/unlock with code %s is already completed", verificationCode));
                  }
                });
    if (result.getUnlockCompletionTime().isPresent()) {
      // Submit relock outside the transaction to make sure that it fully succeeded
      submitRelockIfNecessary(result);
    }
    return result;
  }

  /**
   * Creates and applies a lock in one step.
   *
   * <p>This should only be used for admin actions, e.g. Nomulus tool commands or relocks. Note: in
   * the case of relocks, isAdmin is determined by the previous lock.
   */
  public RegistryLock administrativelyApplyLock(
      String domainName, String registrarId, @Nullable String registryLockEmail, boolean isAdmin) {
    return administrativelyApplyLock(
        domainName,
        registrarId,
        registryLockEmail,
        isAdmin,
        /* actorEmail= */ null,
        /* reason= */ null);
  }

  /**
   * Creates and applies a lock in one step with optional admin actor and reason attribution.
   *
   * <p>This should only be used for admin actions, e.g. Nomulus tool commands or relocks.
   */
  public RegistryLock administrativelyApplyLock(
      String domainName,
      String registrarId,
      @Nullable String registryLockEmail,
      boolean isAdmin,
      @Nullable String actorEmail,
      @Nullable String reason) {
    return tm().transact(
            () ->
                administrativelyApplyLockInTransaction(
                    domainName,
                    Optional.empty(),
                    registrarId,
                    registryLockEmail,
                    isAdmin,
                    actorEmail,
                    reason));
  }

  /**
   * Creates and applies a lock within the caller's existing transaction, optionally asserting that
   * the loaded domain still matches {@code expectedRepoId}.
   */
  public RegistryLock administrativelyApplyLockInTransaction(
      String domainName,
      Optional<String> expectedRepoId,
      String registrarId,
      @Nullable String registryLockEmail,
      boolean isAdmin) {
    return administrativelyApplyLockInTransaction(
        domainName,
        expectedRepoId,
        registrarId,
        registryLockEmail,
        isAdmin,
        /* actorEmail= */ null,
        /* reason= */ null);
  }

  /**
   * Creates and applies a lock within the caller's existing transaction with optional admin actor
   * and reason attribution, optionally asserting that the loaded domain still matches {@code
   * expectedRepoId}.
   */
  public RegistryLock administrativelyApplyLockInTransaction(
      String domainName,
      Optional<String> expectedRepoId,
      String registrarId,
      @Nullable String registryLockEmail,
      boolean isAdmin,
      @Nullable String actorEmail,
      @Nullable String reason) {
    tm().assertInTransaction();
    Instant now = tm().getTxTime();
    RegistryLock lockToSave =
        createLockBuilder(domainName, expectedRepoId, registrarId, registryLockEmail, isAdmin)
            .setLockCompletionTime(now)
            .build();
    applyLockStatuses(lockToSave, now, isAdmin, actorEmail, reason);
    ImmutableList<RegistryLock> unrelockedPriorUnlocks =
        RegistryLockDao.getUnrelockedVerifiedUnlocksByRepoId(lockToSave.getRepoId());
    RegistryLock newLock = RegistryLockDao.save(lockToSave);
    RegistryLockDao.closeOpenLocksForRepoIdExcluding(
        newLock.getRepoId(), newLock.getRevisionId(), now, newLock);
    setAsRelock(unrelockedPriorUnlocks, newLock);
    return newLock;
  }

  /**
   * Creates and applies an unlock in one step.
   *
   * <p>This should only be used for admin actions, e.g. Nomulus tool commands.
   */
  public RegistryLock administrativelyApplyUnlock(
      String domainName, String registrarId, boolean isAdmin, Optional<Duration> relockDuration) {
    RegistryLock lock =
        tm().transact(
                () -> {
                  Instant now = tm().getTxTime();
                  RegistryLock lockToSave =
                      createUnlockBuilder(domainName, registrarId, isAdmin, relockDuration, false)
                          .setUnlockCompletionTime(now)
                          .build();
                  removeLockStatuses(
                      lockToSave,
                      registrarId,
                      isAdmin,
                      isAdmin && registryAdminRegistrarId.equals(registrarId),
                      now);
                  RegistryLock result = RegistryLockDao.save(lockToSave);
                  RegistryLockDao.closeOpenLocksForRepoId(result.getRepoId(), now);
                  return result;
                });
    // Submit relock outside the transaction to make sure that it fully succeeded
    submitRelockIfNecessary(lock);
    return lock;
  }

  private void submitRelockIfNecessary(RegistryLock lock) {
    if (lock.getRelockDuration().isPresent()) {
      enqueueDomainRelock(lock);
    }
  }

  /**
   * Enqueues a task to asynchronously re-lock a registry-locked domain after it was unlocked.
   *
   * <p>Note: the relockDuration must be present on the lock object.
   */
  public void enqueueDomainRelock(RegistryLock lock) {
    checkArgument(
        lock.getRelockDuration().isPresent(),
        "Lock with ID %s not configured for relock",
        lock.getRevisionId());
    enqueueDomainRelock(lock.getRelockDuration().get(), lock.getRevisionId(), 0);
  }

  /** Enqueues a task to asynchronously re-lock a registry-locked domain after it was unlocked. */
  public void enqueueDomainRelock(Duration countdown, long lockRevisionId, int previousAttempts) {
    cloudTasksUtils.enqueue(
        QUEUE_ASYNC_ACTIONS,
        cloudTasksUtils.createTaskWithDelay(
            RelockDomainAction.class,
            Action.Method.POST,
            ImmutableMultimap.of(
                RelockDomainAction.OLD_UNLOCK_REVISION_ID_PARAM,
                String.valueOf(lockRevisionId),
                RelockDomainAction.PREVIOUS_ATTEMPTS_PARAM,
                String.valueOf(previousAttempts)),
            countdown));
  }

  private RegistryLock verifyAndApplyLock(RegistryLock lock, User user) {
    Instant now = tm().getTxTime();
    checkArgument(
        !lock.isLockRequestExpired(now), "The pending lock has expired; please try again");

    UserRoles userRoles = user.getUserRoles();
    boolean isAdmin = userRoles.isAdmin();
    checkArgument(
        userRoles.hasPermission(lock.getRegistrarId(), ConsolePermission.REGISTRY_LOCK),
        "User %s does not have registry lock permission on registrar %s",
        user.getEmailAddress(),
        lock.getRegistrarId());
    checkArgument(!lock.isSuperuser() || isAdmin, "Non-admin user cannot complete admin lock");
    boolean isAdminOperation = isAdmin && lock.isSuperuser();
    verifyRegistrarAllowed(lock.getRegistrarId(), isAdminOperation);

    checkArgument(
        !RegistryLockDao.hasSupersedingLock(lock.getRepoId(), lock.getRevisionId(), now),
        "The pending lock on %s has been superseded; please request a new lock",
        lock.getDomainName());

    applyLockStatuses(
        lock,
        now,
        isAdminOperation,
        isAdminOperation ? user.getEmailAddress() : null,
        isAdminOperation ? "Admin registry lock" : null);
    ImmutableList<RegistryLock> unrelockedPriorUnlocks =
        RegistryLockDao.getUnrelockedVerifiedUnlocksByRepoId(lock.getRepoId());
    RegistryLock newLock =
        RegistryLockDao.save(lock.asBuilder().setLockCompletionTime(now).build());
    RegistryLockDao.closeOpenLocksForRepoIdExcluding(
        newLock.getRepoId(), newLock.getRevisionId(), now, newLock);
    setAsRelock(unrelockedPriorUnlocks, newLock);
    return newLock;
  }

  private RegistryLock verifyAndApplyUnlock(RegistryLock lock, User user) {
    Instant now = tm().getTxTime();
    checkArgument(
        !lock.isUnlockRequestExpired(now), "The pending unlock has expired; please try again");

    UserRoles userRoles = user.getUserRoles();
    boolean isAdmin = userRoles.isAdmin();
    checkArgument(
        userRoles.hasPermission(lock.getRegistrarId(), ConsolePermission.REGISTRY_LOCK),
        "User %s does not have registry lock permission on registrar %s",
        user.getEmailAddress(),
        lock.getRegistrarId());
    boolean isAdminUnlockRequest = lock.getVerificationCode().startsWith(ADMIN_UNLOCK_CODE_PREFIX);
    checkArgument(
        (!lock.isSuperuser() && !isAdminUnlockRequest) || isAdmin,
        "Non-admin user cannot complete admin unlock");
    boolean isAdminOperation = isAdmin && (lock.isSuperuser() || isAdminUnlockRequest);
    verifyRegistrarAllowed(lock.getRegistrarId(), isAdminOperation);

    // The pending unlock must not be superseded by any newer verified or unexpired pending lock
    // row. Abandoned expired lock requests do not supersede an active verified lock.
    checkArgument(
        !RegistryLockDao.hasSupersedingLock(lock.getRepoId(), lock.getRevisionId(), now),
        "The pending unlock on %s has been superseded; please request a new unlock",
        lock.getDomainName());
    verifyRelockDuration(lock.getRelockDuration());
    removeLockStatuses(
        lock,
        lock.getRegistrarId(),
        isAdminOperation,
        /* allowDisallowedServerStatuses= */ false,
        now);
    RegistryLock newLock =
        RegistryLockDao.save(lock.asBuilder().setUnlockCompletionTime(now).build());
    RegistryLockDao.closeOpenLocksForRepoId(newLock.getRepoId(), now);
    return newLock;
  }

  private static void setAsRelock(
      ImmutableList<RegistryLock> unrelockedPriorUnlocks, RegistryLock newLock) {
    unrelockedPriorUnlocks.stream()
        .filter(oldLock -> newLock.isSuperuser() || !oldLock.isSuperuser())
        .forEach(oldLock -> RegistryLockDao.save(oldLock.asBuilder().setRelock(newLock).build()));
  }

  private RegistryLock.Builder createLockBuilder(
      String domainName,
      Optional<String> expectedRepoId,
      String registrarId,
      @Nullable String registryLockEmail,
      boolean isAdmin) {
    Instant now = tm().getTxTime();
    verifyRegistrarAllowed(registrarId, isAdmin);
    Domain domain = getDomain(domainName, registrarId, now, isAdmin);
    expectedRepoId.ifPresent(
        repoId ->
            checkArgument(
                domain.getRepoId().equals(repoId),
                "Domain %s has been recreated since this lock request was created",
                domainName));
    verifyDomainCanBeLocked(domain, isAdmin);

    // Multiple pending actions are not allowed for non-admins. Ignore stale non-superuser locks
    // left over from a prior sponsoring registrar after a domain transfer.
    RegistryLockDao.getMostRecentByRepoId(domain.getRepoId())
        .ifPresent(
            previousLock ->
                checkArgument(
                    previousLock.isLockRequestExpired(now)
                        || previousLock.getUnlockCompletionTime().isPresent()
                        || (!previousLock.isSuperuser()
                            && !previousLock
                                .getRegistrarId()
                                .equals(domain.getCurrentSponsorRegistrarId()))
                        || isAdmin,
                    "A pending or completed lock action already exists for %s",
                    previousLock.getDomainName()));
    return new RegistryLock.Builder()
        .setVerificationCode(generateVerificationCode(false))
        .setDomainName(domainName)
        .setRepoId(domain.getRepoId())
        .setRegistrarId(registrarId)
        .setRegistryLockEmail(registryLockEmail)
        .isSuperuser(isAdmin);
  }

  private RegistryLock.Builder createUnlockBuilder(
      String domainName,
      String registrarId,
      boolean isAdmin,
      Optional<Duration> relockDuration,
      boolean isTwoStepRequest) {
    verifyRelockDuration(relockDuration);
    Instant now = tm().getTxTime();
    verifyRegistrarAllowed(registrarId, isAdmin);
    Domain domain = getDomain(domainName, registrarId, now, isAdmin);
    Optional<RegistryLock> lockOptional =
        RegistryLockDao.getMostRecentVerifiedLockByRepoId(domain.getRepoId());

    verifyDomainCanBeUnlocked(
        domain,
        isAdmin,
        !isTwoStepRequest && isAdmin && registryAdminRegistrarId.equals(registrarId),
        /* checkAdminServerStatuses= */ false);

    RegistryLock.Builder newLockBuilder;
    boolean isAdminUnlockOnCustomerLock = false;
    if (isAdmin) {
      // Admins should always be able to unlock domains in case we get in a bad state
      // TODO(b/147411297): Remove the admin checks / failsafes once we have migrated existing
      // locked domains to have lock objects
      if (lockOptional.isPresent()) {
        RegistryLock existingLock = lockOptional.get();
        if (isTwoStepRequest) {
          checkArgument(
              existingLock.getRegistrarId().equals(registrarId)
                  || (existingLock.isSuperuser()
                      && registryAdminRegistrarId.equals(existingLock.getRegistrarId())),
              "Cannot request two-step unlock for lock owned by registrar %s under registrar %s;"
                  + " use unlock_domain instead",
              existingLock.getRegistrarId(),
              registrarId);
          // Mark admin-initiated two-step unlock codes on non-superuser locks with a non-Base58
          // prefix rather than mutating isSuperuser or registrarId on the existing lock row. This
          // keeps abandoned requests from locking out the registrar and preserves non-superuser
          // relock semantics.
          isAdminUnlockOnCustomerLock = !existingLock.isSuperuser();
        }
        newLockBuilder = existingLock.asBuilder();
      } else {
        newLockBuilder =
            new RegistryLock.Builder()
                .setRepoId(domain.getRepoId())
                .setDomainName(domainName)
                .setLockCompletionTime(now)
                .setRegistrarId(registrarId)
                .isSuperuser(true);
      }
    } else {
      RegistryLock lock =
          lockOptional.orElseThrow(
              () ->
                  new IllegalArgumentException(
                      String.format("No lock object for domain %s", domainName)));
      checkArgument(
          lock.isLocked(), "Lock object for domain %s is not currently locked", domainName);
      checkArgument(
          lock.getUnlockRequestTime().isEmpty() || lock.isUnlockRequestExpired(now),
          "A pending unlock action already exists for %s",
          domainName);
      checkArgument(
          lock.getRegistrarId().equals(registrarId),
          "Lock object does not have registrar ID %s",
          registrarId);
      checkArgument(
          !lock.isSuperuser(), "Non-admin user cannot unlock admin-locked domain %s", domainName);
      checkArgument(
          !DomainAdminServerStatusDao.hasAdminServerStatuses(domain.getRepoId()),
          "Domain %s cannot be unlocked while admin server statuses are present",
          domain.getDomainName());
      newLockBuilder = lock.asBuilder();
    }
    if (isTwoStepRequest && lockOptional.isPresent()) {
      checkArgument(
          !RegistryLockDao.hasSupersedingLock(
              domain.getRepoId(), lockOptional.get().getRevisionId(), now),
          "A pending or completed lock action already exists for %s",
          domainName);
    }
    return newLockBuilder
        .setRelockDuration(relockDuration.orElse(null))
        .setVerificationCode(generateVerificationCode(isAdminUnlockOnCustomerLock))
        .setUnlockRequestTime(now);
  }

  private static void verifyRelockDuration(Optional<Duration> relockDuration) {
    relockDuration.ifPresent(
        duration -> {
          checkArgument(!duration.isNegative(), "Relock duration cannot be negative");
          checkArgument(
              duration.compareTo(MAX_RELOCK_DURATION) <= 0,
              "Relock duration cannot exceed %s days",
              MAX_RELOCK_DURATION.toDays());
        });
  }

  private String generateVerificationCode(boolean isAdminUnlockOnCustomerLock) {
    String code = stringGenerator.createString(VERIFICATION_CODE_LENGTH);
    checkState(
        !code.startsWith(ADMIN_UNLOCK_CODE_PREFIX),
        "Generated verification code must not start with reserved prefix %s",
        ADMIN_UNLOCK_CODE_PREFIX);
    return isAdminUnlockOnCustomerLock ? ADMIN_UNLOCK_CODE_PREFIX + code : code;
  }

  private static void verifyRegistrarAllowed(String registrarId, boolean isAdmin) {
    if (isAdmin) {
      return;
    }
    Registrar registrar =
        Registrar.loadByRegistrarId(registrarId)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        String.format("Registrar %s does not exist", registrarId)));
    checkArgument(registrar.isLive(), "Registrar %s is not live", registrarId);
    checkArgument(
        registrar.isRegistryLockAllowed(),
        "Registry lock not allowed for registrar %s",
        registrarId);
  }

  private static void verifyDomainCanBeLocked(Domain domain, boolean isAdmin) {
    if (isAdmin) {
      return;
    }
    ImmutableSet<StatusValue> statuses = domain.getStatusValues();
    checkArgument(
        !statuses.contains(StatusValue.PENDING_DELETE),
        "Domain %s cannot be locked while in pending delete",
        domain.getDomainName());
    checkArgument(
        !statuses.contains(StatusValue.PENDING_TRANSFER),
        "Domain %s cannot be locked while in pending transfer",
        domain.getDomainName());
    if (statuses.containsAll(REGISTRY_LOCK_STATUSES)
        && Sets.intersection(statuses, UNLOCK_DISALLOWED_SERVER_STATUSES).isEmpty()) {
      throw new IllegalArgumentException(
          String.format("Domain %s is already locked", domain.getDomainName()));
    }
    checkArgument(
        statuses.stream().noneMatch(StatusValue::isServerSettable),
        "Domain %s cannot be locked while server statuses are present",
        domain.getDomainName());
    checkArgument(
        !DomainAdminServerStatusDao.hasAdminServerStatuses(domain.getRepoId()),
        "Domain %s cannot be locked while admin server statuses are present",
        domain.getDomainName());
  }

  private static void verifyDomainCanBeUnlocked(
      Domain domain,
      boolean isAdmin,
      boolean allowDisallowedServerStatuses,
      boolean checkAdminServerStatuses) {
    ImmutableSet<StatusValue> statuses = domain.getStatusValues();
    if (!isAdmin) {
      checkArgument(
          !statuses.contains(StatusValue.PENDING_DELETE),
          "Domain %s cannot be unlocked while in pending delete",
          domain.getDomainName());
      checkArgument(
          !statuses.contains(StatusValue.PENDING_TRANSFER),
          "Domain %s cannot be unlocked while in pending transfer",
          domain.getDomainName());
      checkArgument(
          !Sets.intersection(statuses, REGISTRY_LOCK_STATUSES).isEmpty(),
          "Domain %s is already unlocked",
          domain.getDomainName());
      checkArgument(
          statuses.containsAll(REGISTRY_LOCK_STATUSES),
          "Domain %s is not fully registry-locked",
          domain.getDomainName());
      checkArgument(
          Sets.intersection(statuses, UNLOCK_DISALLOWED_SERVER_STATUSES).isEmpty(),
          "Domain %s cannot be unlocked while server statuses are present",
          domain.getDomainName());
      if (checkAdminServerStatuses) {
        checkArgument(
            !DomainAdminServerStatusDao.hasAdminServerStatuses(domain.getRepoId()),
            "Domain %s cannot be unlocked while admin server statuses are present",
            domain.getDomainName());
      }
    } else if (!allowDisallowedServerStatuses) {
      checkArgument(
          Sets.intersection(statuses, UNLOCK_DISALLOWED_SERVER_STATUSES).isEmpty(),
          "Domain %s cannot be unlocked while server statuses are present",
          domain.getDomainName());
    }
  }

  private Domain getDomainForLock(
      RegistryLock lock, String registrarId, Instant now, boolean isAdmin) {
    Domain domain = getDomain(lock.getDomainName(), registrarId, now, isAdmin);
    checkArgument(
        domain.getRepoId().equals(lock.getRepoId()),
        "Domain %s has been recreated since this lock request was created",
        lock.getDomainName());
    return domain;
  }

  private Domain getDomain(String domainName, String registrarId, Instant now, boolean isAdmin) {
    Domain domain =
        ForeignKeyUtils.loadResource(Domain.class, domainName, now)
            .orElseThrow(() -> new IllegalArgumentException("Domain doesn't exist"));
    // Only admin operations may bypass sponsoring-registrar ownership via registryAdminRegistrarId
    checkArgument(
        (isAdmin && registryAdminRegistrarId.equals(registrarId))
            || domain.getCurrentSponsorRegistrarId().equals(registrarId),
        "Domain %s is not owned by registrar %s",
        domainName,
        registrarId);
    return domain;
  }

  private static RegistryLock getByVerificationCode(String verificationCode) {
    return RegistryLockDao.getByVerificationCode(verificationCode)
        .orElseThrow(
            () ->
                new IllegalArgumentException(
                    String.format("Invalid verification code \"%s\"", verificationCode)));
  }

  private void applyLockStatuses(
      RegistryLock lock,
      Instant lockTime,
      boolean isAdmin,
      @Nullable String actorEmail,
      @Nullable String reason) {
    Domain domain = getDomainForLock(lock, lock.getRegistrarId(), lockTime, isAdmin);
    verifyDomainCanBeLocked(domain, isAdmin);

    Domain newDomain =
        domain
            .asBuilder()
            .setStatusValues(
                ImmutableSet.copyOf(Sets.union(domain.getStatusValues(), REGISTRY_LOCK_STATUSES)))
            .build();
    saveEntities(newDomain, lock, lockTime, true, isAdmin);
    if (isAdmin) {
      ImmutableSet<StatusValue> existingAdminStatuses =
          DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId());
      ImmutableSet<StatusValue> statusesToInsert =
          Sets.difference(REGISTRY_LOCK_STATUSES, existingAdminStatuses).immutableCopy();
      if (!statusesToInsert.isEmpty()) {
        DomainAdminServerStatusDao.saveAll(
            statusesToInsert.stream()
                .map(
                    status ->
                        DomainAdminServerStatus.create(
                            domain.getRepoId(), status, actorEmail, lockTime, reason))
                .collect(toImmutableList()));
      }
    }
  }

  private void removeLockStatuses(
      RegistryLock lock,
      String registrarId,
      boolean isAdmin,
      boolean allowDisallowedServerStatuses,
      Instant unlockTime) {
    Domain domain = getDomainForLock(lock, registrarId, unlockTime, isAdmin);
    verifyDomainCanBeUnlocked(
        domain, isAdmin, allowDisallowedServerStatuses, /* checkAdminServerStatuses= */ true);

    Domain newDomain =
        domain
            .asBuilder()
            .setStatusValues(
                ImmutableSet.copyOf(
                    Sets.difference(domain.getStatusValues(), REGISTRY_LOCK_STATUSES)))
            .build();
    saveEntities(newDomain, lock, unlockTime, false, isAdmin);
    if (isAdmin) {
      DomainAdminServerStatusDao.deleteByDomainRepoIdAndStatuses(
          domain.getRepoId(), REGISTRY_LOCK_STATUSES);
    }
  }

  private static void saveEntities(
      Domain domain, RegistryLock lock, Instant now, boolean isLock, boolean isAdmin) {
    boolean bySuperuser = isAdmin || lock.isSuperuser();
    String reason =
        String.format(
            "%s of a domain through a RegistryLock operation", isLock ? "Lock" : "Unlock");
    DomainHistory domainHistory =
        new DomainHistory.Builder()
            .setRegistrarId(domain.getCurrentSponsorRegistrarId())
            .setBySuperuser(bySuperuser)
            .setRequestedByRegistrar(!bySuperuser)
            .setType(HistoryEntry.Type.DOMAIN_UPDATE)
            .setModificationTime(now)
            .setDomain(domain)
            .setReason(reason)
            .build();
    tm().update(domain);
    tm().insert(domainHistory);
    if (!bySuperuser) { // admin actions shouldn't affect billing
      BillingEvent billingEvent =
          new BillingEvent.Builder()
              .setReason(Reason.SERVER_STATUS)
              .setTargetId(domain.getForeignKey())
              .setRegistrarId(domain.getCurrentSponsorRegistrarId())
              .setCost(Tld.get(domain.getTld()).getRegistryLockOrUnlockBillingCost())
              .setEventTime(now)
              .setBillingTime(now)
              .setDomainHistory(domainHistory)
              .build();
      tm().insert(billingEvent);
    }
  }
}
