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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static google.registry.model.domain.rgp.GracePeriodStatus.AUTO_RENEW;
import static google.registry.model.eppcommon.StatusValue.PENDING_DELETE;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.tools.LockOrUnlockDomainCommand.REGISTRY_LOCK_STATUSES;
import static google.registry.util.PreconditionsUtils.checkArgumentNotNull;
import static java.util.function.Predicate.isEqual;
import static java.util.function.Predicate.not;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Sets;
import com.google.common.flogger.FluentLogger;
import google.registry.flows.ResourceFlowUtils;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.DomainAuthInfo;
import google.registry.model.domain.DomainCommand;
import google.registry.model.domain.GracePeriodBase;
import google.registry.model.domain.secdns.SecDnsUpdateExtension;
import google.registry.model.eppcommon.AuthInfo.PasswordAuth;
import google.registry.model.eppcommon.StatusValue;
import google.registry.model.eppinput.EppExtensions;
import google.registry.model.eppinput.EppInput;
import google.registry.tools.params.NameserversParameter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;

/** A command to update a new domain via EPP. */
@Parameters(separators = " =", commandDescription = "Update a new domain via EPP.")
final class UpdateDomainCommand extends CreateOrUpdateDomainCommand {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  @Parameter(names = "--statuses", description = "Comma-separated list of statuses to set.")
  private List<String> statuses = new ArrayList<>();

  @Parameter(
      names = "--add_nameservers",
      description =
          "Comma-delimited list of nameservers to add, up to 13. "
              + "Cannot be set if --nameservers is set.",
      listConverter = NameserversParameter.class,
      validateWith = NameserversParameter.class)
  private Set<String> addNameservers = new HashSet<>();

  @Parameter(
      names = "--add_statuses",
      description = "Statuses to add. Cannot be set if --statuses is set.")
  private List<String> addStatuses = new ArrayList<>();

  @Parameter(
      names = "--add_ds_records",
      description =
          "DS records to add. Cannot be set if --ds_records or --clear_ds_records is set.",
      converter = DsRecord.Converter.class)
  private List<DsRecord> addDsRecords = new ArrayList<>();

  @Parameter(
      names = "--remove_nameservers",
      description =
          "Comma-delimited list of nameservers to remove, up to 13. "
              + "Cannot be set if --nameservers is set.",
      listConverter = NameserversParameter.class,
      validateWith = NameserversParameter.class)
  private Set<String> removeNameservers = new HashSet<>();

  @Parameter(
      names = "--remove_statuses",
      description = "Statuses to remove. Cannot be set if --statuses is set.")
  private List<String> removeStatuses = new ArrayList<>();

  @Parameter(
      names = "--remove_ds_records",
      description =
          "DS records to remove. Cannot be set if --ds_records or --clear_ds_records is set.",
      converter = DsRecord.Converter.class)
  private List<DsRecord> removeDsRecords = new ArrayList<>();

  @Parameter(
      names = "--clear_ds_records",
      description = "removes all DS records. Is implied true if --ds_records is set.")
  boolean clearDsRecords = false;

  @Nullable
  @Parameter(
      names = "--autorenews",
      arity = 1,
      description =
          "Whether the domain autorenews. If false, the domain will automatically be"
              + " deleted at the end of its current registration period.")
  Boolean autorenews;

  @Parameter(
      names = {"--force_in_pending_delete"},
      description = "Force a superuser update even on domains that are in pending delete")
  boolean forceInPendingDelete;

  @Parameter(
      names = {"--force_update_prohibited"},
      description =
          "Force a superuser update even on domains that have SERVER_UPDATE_PROHIBITED (requires"
              + " --superuser, --reason, and --registrar_request; cannot remove registry lock"
              + " statuses)")
  boolean forceUpdateProhibited;

  @Override
  protected void initMutatingEppToolCommand()
      throws ResourceFlowUtils.ResourceDoesNotExistException {
    if (!nameservers.isEmpty()) {
      checkArgument(
          addNameservers.isEmpty() && removeNameservers.isEmpty(),
          "If you provide the nameservers flag, "
              + "you cannot use the add_nameservers and remove_nameservers flags.");
    } else {
      checkArgument(addNameservers.size() <= 13, "You can add at most 13 nameservers.");
    }
    if (!statuses.isEmpty()) {
      checkArgument(
          addStatuses.isEmpty() && removeStatuses.isEmpty(),
          "If you provide the statuses flag, "
              + "you cannot use the add_statuses and remove_statuses flags.");
    }

    if (!dsRecords.isEmpty() || clearDsRecords) {
      checkArgument(
          addDsRecords.isEmpty() && removeDsRecords.isEmpty(),
          "If you provide the ds_records or clear_ds_records flags, "
              + "you cannot use the add_ds_records and remove_ds_records flags.");
      addDsRecords = dsRecords;
      clearDsRecords = true;
    }

    if (forceUpdateProhibited) {
      checkArgument(superuser, "--force_update_prohibited can only be used with --superuser (-u)");
      checkArgument(
          reason != null && !reason.isBlank(),
          "--reason is required when --force_update_prohibited is specified");
      checkArgumentNotNull(
          requestedByRegistrar,
          "--registrar_request is required when --force_update_prohibited is specified");
    }

    ImmutableSet.Builder<String> autorenewGracePeriodWarningDomains = new ImmutableSet.Builder<>();
    ImmutableSet.Builder<String> forceUpdateProhibitedWarningDomains = new ImmutableSet.Builder<>();
    Instant now = clock.now();
    for (String domainName : domains) {
      Domain domain = ResourceFlowUtils.loadAndVerifyExistence(Domain.class, domainName, now);

      if (reason != null) {
        checkArgumentNotNull(
            requestedByRegistrar, "--registrar_request is required when --reason is specified");
      }

      boolean hasServerUpdateProhibited =
          domain.getStatusValues().contains(SERVER_UPDATE_PROHIBITED);
      checkArgument(
          !hasServerUpdateProhibited || forceUpdateProhibited,
          "The domain '%s' has status SERVER_UPDATE_PROHIBITED. Verify that you are allowed "
              + "to make updates, and if so, pass -u --force_update_prohibited with --reason and "
              + "--registrar_request, or use the unlock_domain command to enable updates.",
          domainName);
      checkArgument(
          !domain.getStatusValues().contains(PENDING_DELETE) || forceInPendingDelete,
          "The domain '%s' has status PENDING_DELETE. Verify that you really are intending to "
              + "update a domain in pending delete (this is uncommon), and if so, pass the "
              + "--force_in_pending_delete parameter to allow this update.",
          domainName);

      if (!nameservers.isEmpty()) {
        ImmutableSortedSet<String> existingNameservers = domain.loadNameserverHostNames();
        ImmutableSet<String> targetNameservers = ImmutableSet.copyOf(nameservers);

        int numNameservers =
            existingNameservers.size()
                + Sets.difference(targetNameservers, existingNameservers).size()
                - Sets.difference(existingNameservers, targetNameservers).size();
        checkArgument(
            numNameservers <= 13,
            "The resulting nameservers count for domain %s would be more than 13",
            domainName);
      }

      // If autorenew is being turned off and this domain is already in the autorenew grace period,
      // then we want to warn the user that they might want to delete it instead.
      if (Boolean.FALSE.equals(autorenews)) {
        if (domain.getGracePeriods().stream()
            .map(GracePeriodBase::getType)
            .anyMatch(isEqual(AUTO_RENEW))) {
          autorenewGracePeriodWarningDomains.add(domainName);
        }
      }

      DomainCommand.Update.Builder updateBuilder =
          new DomainCommand.Update.Builder().setTargetId(domainName);
      DomainCommand.Update.DomainAddRemove.Builder addBuilder =
          new DomainCommand.Update.DomainAddRemove.Builder();
      DomainCommand.Update.DomainAddRemove.Builder removeBuilder =
          new DomainCommand.Update.DomainAddRemove.Builder();

      boolean hasAdd = false;
      boolean hasRemove = false;
      boolean hasChange = false;

      if (!nameservers.isEmpty()) {
        ImmutableSortedSet<String> current = domain.loadNameserverHostNames();
        ImmutableSet<String> target = ImmutableSet.copyOf(nameservers);
        ImmutableSortedSet<String> toAdd =
            ImmutableSortedSet.copyOf(Sets.difference(target, current));
        ImmutableSortedSet<String> toRemove =
            ImmutableSortedSet.copyOf(Sets.difference(current, target));
        if (!toAdd.isEmpty()) {
          addBuilder.setNameserverHostNames(toAdd);
          hasAdd = true;
        }
        if (!toRemove.isEmpty()) {
          removeBuilder.setNameserverHostNames(toRemove);
          hasRemove = true;
        }
      } else {
        if (!addNameservers.isEmpty()) {
          addBuilder.setNameserverHostNames(ImmutableSortedSet.copyOf(addNameservers));
          hasAdd = true;
        }
        if (!removeNameservers.isEmpty()) {
          removeBuilder.setNameserverHostNames(ImmutableSortedSet.copyOf(removeNameservers));
          hasRemove = true;
        }
      }

      ImmutableSortedSet<StatusValue> statusesToRemove = ImmutableSortedSet.of();
      if (!statuses.isEmpty()) {
        ImmutableSortedSet<StatusValue> adminStatuses =
            tm().transact(
                    () ->
                        DomainAdminServerStatusDao.loadStatusesByDomainRepoId(domain.getRepoId()));
        ImmutableSet<StatusValue> current = domain.getStatusValues();
        ImmutableSet<StatusValue> target =
            statuses.stream().map(StatusValue::fromXmlName).collect(toImmutableSet());
        ImmutableSortedSet<StatusValue> toAdd;
        if (adminStatuses.isEmpty()) {
          toAdd = ImmutableSortedSet.copyOf(Sets.difference(target, current));
          statusesToRemove = ImmutableSortedSet.copyOf(Sets.difference(current, target));
        } else {
          ImmutableSet<StatusValue> currentNonServer =
              current.stream().filter(not(StatusValue::isServerSettable)).collect(toImmutableSet());
          ImmutableSet<StatusValue> targetNonServer =
              target.stream().filter(not(StatusValue::isServerSettable)).collect(toImmutableSet());
          ImmutableSet<StatusValue> targetServer =
              target.stream().filter(StatusValue::isServerSettable).collect(toImmutableSet());
          toAdd =
              ImmutableSortedSet.copyOf(
                  Sets.union(
                      Sets.difference(targetNonServer, currentNonServer),
                      Sets.difference(targetServer, Sets.union(adminStatuses, current))));
          statusesToRemove =
              ImmutableSortedSet.copyOf(
                  Sets.union(
                      Sets.difference(currentNonServer, targetNonServer),
                      Sets.intersection(Sets.difference(adminStatuses, targetServer), current)));
        }
        if (!toAdd.isEmpty()) {
          addBuilder.setStatusValues(toAdd);
          hasAdd = true;
        }
      } else {
        if (!addStatuses.isEmpty()) {
          addBuilder.setStatusValues(
              addStatuses.stream()
                  .map(StatusValue::fromXmlName)
                  .collect(ImmutableSortedSet.toImmutableSortedSet(Comparator.naturalOrder())));
          hasAdd = true;
        }
        if (!removeStatuses.isEmpty()) {
          statusesToRemove =
              removeStatuses.stream()
                  .map(StatusValue::fromXmlName)
                  .collect(ImmutableSortedSet.toImmutableSortedSet(Comparator.naturalOrder()));
        }
      }
      if (!statusesToRemove.isEmpty()) {
        if (forceUpdateProhibited) {
          ImmutableSet<StatusValue> disallowedRemovals =
              Sets.intersection(statusesToRemove, REGISTRY_LOCK_STATUSES).immutableCopy();
          checkArgument(
              disallowedRemovals.isEmpty(),
              "Cannot remove registry lock statuses (%s) with --force_update_prohibited on domain"
                  + " '%s'. %s, or use unlock_domain or update_server_locks to remove server"
                  + " locks.",
              disallowedRemovals,
              domainName,
              !statuses.isEmpty()
                  ? "Use --add_statuses/--remove_statuses to preserve existing locks (or include"
                      + " them in --statuses)"
                  : "Limit --remove_statuses to non-lock statuses");
        }
        removeBuilder.setStatusValues(statusesToRemove);
        hasRemove = true;
      }

      if (hasAdd) {
        updateBuilder.setInnerAdd(addBuilder.build());
      }
      if (hasRemove) {
        updateBuilder.setInnerRemove(removeBuilder.build());
      }

      if (password != null) {
        updateBuilder.setInnerChange(
            new DomainCommand.Update.Change.Builder()
                .setAuthInfo(DomainAuthInfo.create(PasswordAuth.create(password)))
                .build());
        hasChange = true;
      }

      SecDnsUpdateExtension secDnsUpdate = null;
      if (!addDsRecords.isEmpty()
          || !removeDsRecords.isEmpty()
          || !dsRecords.isEmpty()
          || clearDsRecords) {
        secDnsUpdate =
            EppExtensions.secDnsUpdate(
                addDsRecords.stream()
                    .map(DsRecord::toDsData)
                    .collect(ImmutableSet.toImmutableSet()),
                removeDsRecords.stream()
                    .map(DsRecord::toDsData)
                    .collect(ImmutableSet.toImmutableSet()),
                clearDsRecords);
      }

      if (hasAdd || hasRemove || hasChange || secDnsUpdate != null || autorenews != null) {
        if (forceUpdateProhibited && hasServerUpdateProhibited) {
          forceUpdateProhibitedWarningDomains.add(domainName);
        }
        addEppInput(
            clientId,
            EppInput.create(
                    EppInput.Update.create(updateBuilder.build()),
                    EppExtensions.updateSuperuser(autorenews),
                    EppExtensions.toolMetadata(reason, requestedByRegistrar),
                    secDnsUpdate)
                .withClTrid("RegistryTool"));
      } else {
        logger.atInfo().log(
            "Skipping domain '%s' because there are no changes to make.", domainName);
      }
    }

    ImmutableSet<String> forcedDomains = forceUpdateProhibitedWarningDomains.build();
    if (!forcedDomains.isEmpty()) {
      logger.atWarning().log(
          "Overriding SERVER_UPDATE_PROHIBITED with --force_update_prohibited on domain(s): %s",
          String.join(", ", forcedDomains));
    }

    ImmutableSet<String> domainsToWarn = autorenewGracePeriodWarningDomains.build();
    if (!domainsToWarn.isEmpty()) {
      logger.atWarning().log(
          "The following domains are in autorenew grace periods. Consider aborting this command"
              + " and running `nomulus delete_domain` instead to terminate autorenewal immediately"
              + " rather than in one year, if desired:\n%s",
          String.join(", ", domainsToWarn));
    }
  }
}
