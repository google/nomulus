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

package google.registry.model.tld;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static google.registry.config.RegistryConfig.getSingletonCacheRefreshDuration;
import static google.registry.model.EntityYamlUtils.createObjectMapper;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.util.CollectionUtils.nullToEmptyImmutableCopy;
import static google.registry.util.DateTimeUtils.END_INSTANT;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static google.registry.util.DateTimeUtils.formatInstant;
import static google.registry.util.PreconditionsUtils.checkArgumentNotNull;
import static org.joda.money.CurrencyUnit.USD;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.github.benmanes.caffeine.cache.CacheLoader;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.collect.Maps;
import com.google.common.collect.Range;
import com.google.common.net.InternetDomainName;
import google.registry.model.Buildable;
import google.registry.model.CacheUtils;
import google.registry.model.CreateAutoTimestamp;
import google.registry.model.EntityYamlUtils.CreateAutoTimestampDeserializer;
import google.registry.model.EntityYamlUtils.CurrencyDeserializer;
import google.registry.model.EntityYamlUtils.CurrencySerializer;
import google.registry.model.EntityYamlUtils.OptionalDurationSerializer;
import google.registry.model.EntityYamlUtils.OptionalStringSerializer;
import google.registry.model.EntityYamlUtils.SortedEnumSetSerializer;
import google.registry.model.EntityYamlUtils.SortedSetSerializer;
import google.registry.model.EntityYamlUtils.TimedTransitionPropertyExpiryAccessPeriodModeDeserializer;
import google.registry.model.EntityYamlUtils.TimedTransitionPropertyMoneyDeserializer;
import google.registry.model.EntityYamlUtils.TimedTransitionPropertyTldStateDeserializer;
import google.registry.model.EntityYamlUtils.TokenVKeyListDeserializer;
import google.registry.model.EntityYamlUtils.TokenVKeyListSerializer;
import google.registry.model.ImmutableObject;
import google.registry.model.UnsafeSerializable;
import google.registry.model.common.TimedTransitionProperty;
import google.registry.model.domain.fee.BaseFee.FeeType;
import google.registry.model.domain.fee.Fee;
import google.registry.model.domain.token.AllocationToken;
import google.registry.model.domain.token.AllocationToken.TokenType;
import google.registry.model.domain.token.VKeyConverter_AllocationToken;
import google.registry.model.tld.label.PremiumList;
import google.registry.model.tld.label.ReservedList;
import google.registry.persistence.EntityCallbacksListener.RecursivePostPersist;
import google.registry.persistence.EntityCallbacksListener.RecursivePostRemove;
import google.registry.persistence.EntityCallbacksListener.RecursivePostUpdate;
import google.registry.persistence.VKey;
import google.registry.persistence.converter.AllocationTokenVkeyListUserType;
import google.registry.persistence.converter.BillingCostTransitionUserType;
import google.registry.persistence.converter.ExpiryAccessPeriodModeTransitionUserType;
import google.registry.persistence.converter.TldStateTransitionUserType;
import google.registry.tldconfig.idn.IdnTableEnum;
import google.registry.util.Idn;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.hibernate.annotations.Type;
import org.joda.money.CurrencyUnit;
import org.joda.money.Money;

/** Persisted per-TLD configuration data. */
@Entity
public class Tld extends ImmutableObject implements Buildable, UnsafeSerializable {

  /**
   * The canonical string representation of the TLD associated with this {@link Tld}, which is the
   * standard ASCII for regular TLDs and punycoded ASCII for IDN TLDs.
   */
  @Id
  @Column(name = "tld_name", nullable = false)
  String tldStr;

  /** The suffix that identifies roids as belonging to this specific tld, e.g., -HOW for .how. */
  String roidSuffix;

  /** Default values for all the relevant TLD parameters. */
  public static final TldState DEFAULT_TLD_STATE = TldState.PREDELEGATION;

  public static final boolean DEFAULT_ESCROW_ENABLED = false;
  public static final boolean DEFAULT_DNS_PAUSED = false;
  public static final ExpiryAccessPeriodMode DEFAULT_EXPIRY_ACCESS_PERIOD_MODE =
      ExpiryAccessPeriodMode.DISABLED;
  public static final Duration DEFAULT_ADD_GRACE_PERIOD = Duration.ofDays(5);
  public static final Duration DEFAULT_AUTO_RENEW_GRACE_PERIOD = Duration.ofDays(45);
  public static final Duration DEFAULT_REDEMPTION_GRACE_PERIOD = Duration.ofDays(30);
  public static final Duration DEFAULT_RENEW_GRACE_PERIOD = Duration.ofDays(5);
  public static final Duration DEFAULT_TRANSFER_GRACE_PERIOD = Duration.ofDays(5);
  public static final Duration DEFAULT_AUTOMATIC_TRANSFER_LENGTH = Duration.ofDays(5);
  public static final Duration DEFAULT_PENDING_DELETE_LENGTH = Duration.ofDays(5);
  public static final Duration DEFAULT_ANCHOR_TENANT_ADD_GRACE_PERIOD = Duration.ofDays(30);
  public static final CurrencyUnit DEFAULT_CURRENCY = USD;
  public static final Money DEFAULT_CREATE_BILLING_COST = Money.of(USD, 8);
  public static final Money DEFAULT_EAP_BILLING_COST = Money.of(USD, 0);
  public static final Money DEFAULT_RENEW_BILLING_COST = Money.of(USD, 8);
  public static final Money DEFAULT_RESTORE_BILLING_COST = Money.of(USD, 100);
  public static final Money DEFAULT_SERVER_STATUS_CHANGE_BILLING_COST = Money.of(USD, 20);
  public static final Money DEFAULT_REGISTRY_LOCK_OR_UNLOCK_BILLING_COST = Money.of(USD, 0);

  public boolean equalYaml(Tld tldToCompare) {
    if (this.equals(tldToCompare)) {
      return true;
    }
    ObjectMapper mapper = createObjectMapper();
    try {
      String thisYaml = mapper.writeValueAsString(this);
      String otherYaml = mapper.writeValueAsString(tldToCompare);
      return thisYaml.equals(otherYaml);
    } catch (JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }

  /** The type of TLD, which determines things like backups and escrow policy. */
  public enum TldType {
    /**
     * A real, official TLD (but not necessarily only on production).
     *
     * <p>Note that, to avoid unnecessary costly DB writes, {@link
     * google.registry.model.reporting.DomainTransactionRecord}s are only written out for REAL TLDs
     * (these transaction records are only used for ICANN reporting purposes).
     */
    REAL,

    /** A test TLD, for the prober, OT&amp;E, and other testing purposes. */
    TEST
  }

  /**
   * The states a TLD can be in at any given point in time. Valid state transitions are enforced by
   * {@link #VALID_TLD_STATE_TRANSITIONS}.
   */
  public enum TldState {

    /** The state of not yet being delegated to this TLD in the root zone by IANA. */
    PREDELEGATION,

    /**
     * The state in which only trademark holders can submit a "create" request. It is identical to
     * {@link #GENERAL_AVAILABILITY} in all other respects.
     */
    START_DATE_SUNRISE,

    /**
     * A state in which general domain registrations are not permitted (special-case creates such as
     * anchor tenants, reserved domains with tokens, or {@code BYPASS_TLD_STATE} tokens may still be
     * allowed). Generally used between sunrise and general availability, or to temporarily pause
     * general availability. This state may be entered from any phase and exit into
     * non-predelegation phases, and may be used to pause and resume {@link #GENERAL_AVAILABILITY},
     * but cannot repeat consecutively or be used to transition backward across phases.
     */
    QUIET_PERIOD,

    /**
     * The steady state of a TLD in which all domain names are available via first-come,
     * first-serve.
     */
    GENERAL_AVAILABILITY,

    /** A "fake" state for use in predelegation testing. Acts like {@link #GENERAL_AVAILABILITY}. */
    PDT
  }

  /**
   * Valid direct transitions between {@link TldState} values.
   *
   * <p>Before launch, a TLD may transition between {@link TldState#PREDELEGATION} and {@link
   * TldState#PDT} (including returning to {@link TldState#PREDELEGATION} after PDT cleanup), and
   * may skip optional phases such as {@link TldState#PDT} or {@link TldState#START_DATE_SUNRISE}.
   * Once launched, phases progress strictly forward ({@code START_DATE_SUNRISE ->
   * GENERAL_AVAILABILITY}). {@link TldState#QUIET_PERIOD} may be entered from any phase and exit
   * into non-predelegation phases, and may be used to pause and resume {@link
   * TldState#GENERAL_AVAILABILITY} across one or more quiet periods, but cannot repeat
   * consecutively or be used to transition backward across phases (or pause and resume {@link
   * TldState#START_DATE_SUNRISE}).
   */
  public static final ImmutableMultimap<TldState, TldState> VALID_TLD_STATE_TRANSITIONS =
      ImmutableMultimap.<TldState, TldState>builder()
          .putAll(
              TldState.PREDELEGATION,
              TldState.PDT,
              TldState.QUIET_PERIOD,
              TldState.START_DATE_SUNRISE,
              TldState.GENERAL_AVAILABILITY)
          .putAll(
              TldState.PDT,
              TldState.PREDELEGATION,
              TldState.QUIET_PERIOD,
              TldState.START_DATE_SUNRISE,
              TldState.GENERAL_AVAILABILITY)
          .putAll(TldState.START_DATE_SUNRISE, TldState.QUIET_PERIOD, TldState.GENERAL_AVAILABILITY)
          .putAll(
              TldState.QUIET_PERIOD,
              TldState.PDT,
              TldState.START_DATE_SUNRISE,
              TldState.GENERAL_AVAILABILITY)
          .putAll(TldState.GENERAL_AVAILABILITY, TldState.QUIET_PERIOD)
          .build();

  /**
   * Creates a validated {@link TimedTransitionProperty} for {@link TldState} transitions, enforcing
   * {@link #VALID_TLD_STATE_TRANSITIONS} on both adjacent transitions and phase progression across
   * intervening {@link TldState#QUIET_PERIOD} entries.
   */
  public static TimedTransitionProperty<TldState> createTldStateTransitions(
      ImmutableSortedMap<Instant, TldState> tldStatesMap) {
    checkNotNull(tldStatesMap, "TLD states map cannot be null");
    TimedTransitionProperty<TldState> transitions =
        TimedTransitionProperty.make(
            tldStatesMap, VALID_TLD_STATE_TRANSITIONS, "tldStateTransitions");
    validateNonQuietPeriodProgression(tldStatesMap);
    return transitions;
  }

  private static void validateTldStateTransitions(
      ImmutableSortedMap<Instant, TldState> tldStatesMap) {
    TimedTransitionProperty.validateTimedTransitionMap(
        tldStatesMap, VALID_TLD_STATE_TRANSITIONS, "tldStateTransitions");
    validateNonQuietPeriodProgression(tldStatesMap);
  }

  private static void validateNonQuietPeriodProgression(
      ImmutableSortedMap<Instant, TldState> tldStatesMap) {
    TldState previousPhase = null;
    for (TldState state : tldStatesMap.values()) {
      if (TldState.QUIET_PERIOD.equals(state)) {
        continue;
      }
      // Permit resuming GENERAL_AVAILABILITY across an intervening QUIET_PERIOD (e.g., emergency
      // freeze or maintenance pause); direct GA -> GA remains forbidden by
      // VALID_TLD_STATE_TRANSITIONS. Resuming START_DATE_SUNRISE via QUIET_PERIOD remains
      // forbidden because DomainCreateFlow assumes any prior START_DATE_SUNRISE means sunrise has
      // permanently ended.
      if (previousPhase != null
          && !(previousPhase == TldState.GENERAL_AVAILABILITY
              && state == TldState.GENERAL_AVAILABILITY)
          && !VALID_TLD_STATE_TRANSITIONS.containsEntry(previousPhase, state)) {
        throw new IllegalArgumentException(
            String.format(
                "tldStateTransitions map cannot transition from %s to %s (even via QUIET_PERIOD).",
                previousPhase, state));
      }
      previousPhase = state;
    }
  }

  /**
   * Validates that every token in {@code promoTokens} exists in the database, has type {@link
   * TokenType#DEFAULT_PROMO}, and is allowed on {@code tldStr}.
   */
  public static void validateDefaultPromoTokens(
      String tldStr, @Nullable List<VKey<AllocationToken>> promoTokens) {
    if (promoTokens == null || promoTokens.isEmpty()) {
      return;
    }
    tm().reTransact(
            () -> {
              Map<VKey<? extends AllocationToken>, AllocationToken> tokensByKey =
                  tm().loadByKeysIfPresent(promoTokens);
              for (VKey<AllocationToken> tokenKey : promoTokens) {
                AllocationToken token = tokensByKey.get(tokenKey);
                checkArgument(
                    token != null, "Default promo token %s does not exist", tokenKey.getKey());
                checkArgument(
                    token.getTokenType().equals(TokenType.DEFAULT_PROMO),
                    "Token %s has an invalid token type of %s. DefaultPromoTokens must be of"
                        + " the type DEFAULT_PROMO",
                    token.getToken(),
                    token.getTokenType());
                checkArgument(
                    token.getAllowedTlds().isEmpty() || token.getAllowedTlds().contains(tldStr),
                    "The token %s is not valid for this TLD. The valid TLDs for it are %s",
                    token.getToken(),
                    token.getAllowedTlds());
              }
            });
  }

  /** The modes an Expiry Access Period (XAP) can be in at any given point in time. */
  public enum ExpiryAccessPeriodMode {
    DISABLED,
    ENABLED
  }

  /** Returns the TLD for a given TLD, throwing if none exists. */
  public static Tld get(String tld) {
    return CACHE.get(tld).orElseThrow(() -> new TldNotFoundException(tld));
  }

  /** Returns the TLD entities for the given TLD strings, throwing if any don't exist. */
  public static ImmutableSet<Tld> get(Set<String> tlds) {
    Map<String, Optional<Tld>> tldObjects = CACHE.getAll(tlds);
    ImmutableSet<String> missingTlds =
        tldObjects.entrySet().stream()
            .filter(e -> e.getValue().isEmpty())
            .map(Map.Entry::getKey)
            .collect(toImmutableSet());
    if (missingTlds.isEmpty()) {
      return tldObjects.values().stream().map(Optional::get).collect(toImmutableSet());
    } else {
      throw new TldNotFoundException(missingTlds);
    }
  }

  /**
   * Invalidates the cache entry.
   *
   * <p>This is called automatically when the tld is saved. One should also call it when a tld is
   * deleted. This only affects the pod-local cache so most pods won't catch it, but it's still the
   * right thing to do.
   */
  @RecursivePostPersist
  @RecursivePostRemove
  @RecursivePostUpdate
  public void invalidateInCache() {
    CACHE.invalidate(tldStr);
  }

  /** A cache that loads the {@link Tld} for a given tld. */
  private static final LoadingCache<String, Optional<Tld>> CACHE =
      CacheUtils.newCacheBuilder(getSingletonCacheRefreshDuration())
          .build(
              new CacheLoader<>() {
                @Override
                public Optional<Tld> load(final String tld) {
                  return tm().reTransact(() -> tm().loadByKeyIfPresent(createVKey(tld)));
                }

                @Override
                public Map<? extends String, ? extends Optional<Tld>> loadAll(
                    Set<? extends String> tlds) {
                  ImmutableMap<String, VKey<Tld>> keysMap =
                      tlds.stream().collect(toImmutableMap(tld -> tld, Tld::createVKey));
                  Map<VKey<? extends Tld>, Tld> entities =
                      tm().reTransact(() -> tm().loadByKeysIfPresent(keysMap.values()));
                  return Maps.toMap(
                      tlds, tld -> Optional.ofNullable(entities.get(createVKey(tld))));
                }
              });

  public static VKey<Tld> createVKey(String tld) {
    return VKey.create(Tld.class, tld);
  }

  @Override
  public VKey<Tld> createVKey() {
    return VKey.create(Tld.class, tldStr);
  }

  /** Checks if {@code tld} is enrolled with BSA. */
  public static boolean isEnrolledWithBsa(Tld tld, Instant now) {
    return tld.getBsaEnrollStartTime().orElse(END_INSTANT).isBefore(now);
  }

  /**
   * The name of the pricing engine that this TLD uses.
   *
   * <p>This must be a valid key for the map of pricing engines injected by {@code @Inject
   * Map<String, PricingEngine>}.
   *
   * <p>Note that it used to be the canonical class name, hence the name of this field, but this
   * restriction has since been relaxed, and it may now be any unique string.
   */
  String pricingEngineClassName;

  /**
   * The set of name(s) of the {@code DnsWriter} implementations that this TLD uses.
   *
   * <p>There must be at least one entry in this set.
   *
   * <p>All entries of this list must be valid keys for the map of {@code DnsWriter}s injected by
   * {@code @Inject Map<String, DnsWriter>}
   */
  @JsonSerialize(using = SortedSetSerializer.class)
  @Column(nullable = false)
  Set<String> dnsWriters;

  /**
   * The number of locks we allow at once for {@link google.registry.dns.PublishDnsUpdatesAction}.
   *
   * <p>This should always be a positive integer -- use 1 for TLD-wide locks. All {@link Tld}
   * objects have this value default to 1.
   *
   * <p>WARNING: changing this parameter changes the lock name for subsequent DNS updates, and thus
   * invalidates the locking scheme for enqueued DNS publish updates. If the {@link
   * google.registry.dns.writer.DnsWriter} you use is not parallel-write tolerant, you must follow
   * this procedure to change this value:
   *
   * <ol>
   *   <li>Pause the DNS queue via {@link google.registry.tools.ConfigureTldCommand}
   *   <li>Change this number
   *   <li>Let the Tld caches expire (currently 5 minutes) and drain the DNS publish queue
   *   <li>Unpause the DNS queue
   * </ol>
   *
   * <p>Failure to do so can result in parallel writes to the {@link
   * google.registry.dns.writer.DnsWriter}, which may be dangerous depending on your implementation.
   */
  @Column(nullable = false)
  int numDnsPublishLocks;

  /** Updates an unset numDnsPublishLocks (0) to the standard default of 1. */
  void setDefaultNumDnsPublishLocks() {
    if (numDnsPublishLocks == 0) {
      numDnsPublishLocks = 1;
    }
  }

  /**
   * The time to live for DNS A and AAAA records.
   *
   * <p>When this field is null, the "dnsDefaultATtl" value from the config file will be used.
   */
  @Column(columnDefinition = "interval")
  @JsonSerialize(using = OptionalDurationSerializer.class)
  Duration dnsAPlusAaaaTtl;

  /**
   * The time to live for DNS NS records.
   *
   * <p>When this field is null, the "dnsDefaultNsTtl" value from the config file will be used.
   */
  @Column(columnDefinition = "interval")
  @JsonSerialize(using = OptionalDurationSerializer.class)
  Duration dnsNsTtl;

  /**
   * The time to live for DNS DS records.
   *
   * <p>When this field is null, the "dnsDefaultDsTtl" value from the config file will be used.
   */
  @Column(columnDefinition = "interval")
  @JsonSerialize(using = OptionalDurationSerializer.class)
  Duration dnsDsTtl;

  /**
   * The unicode-aware representation of the TLD associated with this {@link Tld}.
   *
   * <p>This will be equal to {@link #tldStr} for ASCII TLDs, but will be non-ASCII for IDN TLDs. We
   * store this in a field so that it will be retained upon import into BigQuery.
   */
  @Column(nullable = false)
  String tldUnicode;

  /**
   * ID of the folder in drive used to public (export) information for this TLD.
   *
   * <p>This is optional; if not configured, then information won't be exported for this TLD.
   */
  @Nullable String driveFolderId;

  /** The type of the TLD, whether it's real or for testing. */
  @Column(nullable = false)
  @Enumerated(EnumType.STRING)
  TldType tldType = TldType.REAL;

  /**
   * Whether to enable invoicing for this TLD.
   *
   * <p>Note that this boolean is the sole determiner on whether invoices should be generated for a
   * TLD. This applies to {@link TldType#TEST} TLDs as well.
   */
  @Column(nullable = false)
  boolean invoicingEnabled;

  /** A property that transitions to different {@link TldState}s at different times. */
  @Column(nullable = false, columnDefinition = "hstore")
  @Type(TldStateTransitionUserType.class)
  @JsonDeserialize(using = TimedTransitionPropertyTldStateDeserializer.class)
  TimedTransitionProperty<TldState> tldStateTransitions =
      TimedTransitionProperty.withInitialValue(DEFAULT_TLD_STATE);

  /** An automatically managed creation timestamp. */
  @Column(nullable = false)
  @JsonDeserialize(using = CreateAutoTimestampDeserializer.class)
  CreateAutoTimestamp creationTime = CreateAutoTimestamp.create((Instant) null);

  /** The set of reserved list names that are applicable to this tld. */
  @JsonSerialize(using = SortedSetSerializer.class)
  @Column(name = "reserved_list_names")
  Set<String> reservedListNames;

  /**
   * Retrieves an ImmutableSet of all ReservedLists associated with this TLD.
   *
   * <p>This set contains only the names of the list and not a reference to the lists. Updates to a
   * reserved list in Cloud SQL are saved as a new ReservedList entity. When using the ReservedList
   * for a tld, the database should be queried for the entity with this name that has the largest
   * revision ID.
   */
  public ImmutableSet<String> getReservedListNames() {
    return nullToEmptyImmutableCopy(reservedListNames);
  }

  /**
   * The name of the {@link PremiumList} for this TLD, if there is one.
   *
   * <p>This is only the name of the list and not a reference to the list. Updates to the premium
   * list in Cloud SQL are saved as a new PremiumList entity. When using the PremiumList for a tld,
   * the database should be queried for the entity with this name that has the largest revision ID.
   */
  @Column(name = "premium_list_name")
  @JsonSerialize(using = OptionalStringSerializer.class)
  String premiumListName;

  /** Should RDE upload a nightly escrow deposit for this TLD? */
  @Column(nullable = false)
  boolean escrowEnabled = DEFAULT_ESCROW_ENABLED;

  /** Whether the pull queue that writes to authoritative DNS is paused for this TLD. */
  @Column(nullable = false)
  boolean dnsPaused = DEFAULT_DNS_PAUSED;

  /**
   * Whether the Expiry Access Period following domain deletes is enabled for this TLD.
   *
   * <p>TODO(mcilwain): Once this Java code has been fully deployed to production, drop the
   * temporary database-level DEFAULT constraint on the "expiry_access_period_transitions" column in
   * the "Tld" table in a subsequent schema release.
   */
  @Column(nullable = false, columnDefinition = "hstore")
  @Type(ExpiryAccessPeriodModeTransitionUserType.class)
  @JsonDeserialize(using = TimedTransitionPropertyExpiryAccessPeriodModeDeserializer.class)
  TimedTransitionProperty<ExpiryAccessPeriodMode> expiryAccessPeriodTransitions =
      TimedTransitionProperty.withInitialValue(DEFAULT_EXPIRY_ACCESS_PERIOD_MODE);

  /**
   * The length of the add grace period for this TLD.
   *
   * <p>Domain deletes are free and effective immediately so long as they take place within this
   * amount of time following creation.
   */
  @Column(nullable = false, columnDefinition = "interval")
  Duration addGracePeriodLength = DEFAULT_ADD_GRACE_PERIOD;

  /** The length of the anchor tenant add grace period for this TLD. */
  @Column(nullable = false, columnDefinition = "interval")
  Duration anchorTenantAddGracePeriodLength = DEFAULT_ANCHOR_TENANT_ADD_GRACE_PERIOD;

  /** The length of the autorenew grace period for this TLD. */
  @Column(nullable = false, columnDefinition = "interval")
  Duration autoRenewGracePeriodLength = DEFAULT_AUTO_RENEW_GRACE_PERIOD;

  /** The length of the redemption grace period for this TLD. */
  @Column(nullable = false, columnDefinition = "interval")
  Duration redemptionGracePeriodLength = DEFAULT_REDEMPTION_GRACE_PERIOD;

  /** The length of the renew grace period for this TLD. */
  @Column(nullable = false, columnDefinition = "interval")
  Duration renewGracePeriodLength = DEFAULT_RENEW_GRACE_PERIOD;

  /** The length of the transfer grace period for this TLD. */
  @Column(nullable = false, columnDefinition = "interval")
  Duration transferGracePeriodLength = DEFAULT_TRANSFER_GRACE_PERIOD;

  /** The length of time before a transfer is automatically approved for this TLD. */
  @Column(nullable = false, columnDefinition = "interval")
  Duration automaticTransferLength = DEFAULT_AUTOMATIC_TRANSFER_LENGTH;

  /** The length of time a domain spends in the non-redeemable pending delete phase for this TLD. */
  @Column(nullable = false, columnDefinition = "interval")
  Duration pendingDeleteLength = DEFAULT_PENDING_DELETE_LENGTH;

  /** The currency unit for all costs associated with this TLD. */
  @Column(nullable = false)
  @JsonSerialize(using = CurrencySerializer.class)
  @JsonDeserialize(using = CurrencyDeserializer.class)
  CurrencyUnit currency = DEFAULT_CURRENCY;

  /** A property that transitions to different create billing costs at different times. */
  @Column(nullable = false, columnDefinition = "hstore")
  @Type(BillingCostTransitionUserType.class)
  @JsonDeserialize(using = TimedTransitionPropertyMoneyDeserializer.class)
  TimedTransitionProperty<Money> createBillingCostTransitions =
      TimedTransitionProperty.withInitialValue(DEFAULT_CREATE_BILLING_COST);

  /** The one-time billing cost for restoring a domain name from the redemption grace period. */
  @AttributeOverride(
      name = "amount",
      // Override Hibernate default (numeric(38,2)) to match real schema definition (numeric(19,2)).
      column = @Column(name = "restore_billing_cost_amount", precision = 19, scale = 2))
  @AttributeOverride(name = "currency", column = @Column(name = "restore_billing_cost_currency"))
  Money restoreBillingCost = DEFAULT_RESTORE_BILLING_COST;

  /** The one-time billing cost for changing the server status (i.e. lock). */
  @AttributeOverride(
      name = "amount",
      // Override Hibernate default (numeric(38,2)) to match real schema definition (numeric(19,2)).
      column =
          @Column(name = "server_status_change_billing_cost_amount", precision = 19, scale = 2))
  @AttributeOverride(
      name = "currency",
      column = @Column(name = "server_status_change_billing_cost_currency"))
  Money serverStatusChangeBillingCost = DEFAULT_SERVER_STATUS_CHANGE_BILLING_COST;

  /** The one-time billing cost for a registry lock/unlock action initiated by a registrar. */
  @AttributeOverride(
      name = "amount",
      // Override Hibernate default (numeric(38,2)) to match real schema definition (numeric(19,2)).
      column = @Column(name = "registry_lock_or_unlock_cost_amount", precision = 19, scale = 2))
  @AttributeOverride(
      name = "currency",
      column = @Column(name = "registry_lock_or_unlock_cost_currency"))
  Money registryLockOrUnlockBillingCost = DEFAULT_REGISTRY_LOCK_OR_UNLOCK_BILLING_COST;

  /**
   * A property that transitions to different renew billing costs at different times.
   *
   * <p>A given value of this property represents the per-year billing cost for renewing a domain
   * name. This cost is also used to compute costs for transfers, since each transfer includes a
   * renewal to ensure transfers have a cost.
   */
  @Column(nullable = false, columnDefinition = "hstore")
  @Type(BillingCostTransitionUserType.class)
  @JsonDeserialize(using = TimedTransitionPropertyMoneyDeserializer.class)
  TimedTransitionProperty<Money> renewBillingCostTransitions =
      TimedTransitionProperty.withInitialValue(DEFAULT_RENEW_BILLING_COST);

  /** A property that tracks the EAP fee schedule (if any) for the TLD. */
  @Column(nullable = false, columnDefinition = "hstore")
  @Type(BillingCostTransitionUserType.class)
  @JsonDeserialize(using = TimedTransitionPropertyMoneyDeserializer.class)
  TimedTransitionProperty<Money> eapFeeSchedule =
      TimedTransitionProperty.withInitialValue(DEFAULT_EAP_BILLING_COST);

  /** Marksdb LORDN service username (password is stored in Keyring) */
  String lordnUsername;

  /** The end of the claims period (at or after this time, claims no longer applies). */
  @Column(nullable = false)
  Instant claimsPeriodEnd = END_INSTANT;

  /** An allowlist of hosts allowed to be used on domains on this TLD (ignored if empty). */
  @Nullable
  @JsonSerialize(using = SortedSetSerializer.class)
  Set<String> allowedFullyQualifiedHostNames;

  /**
   * Indicates when the TLD is being modified using locally modified files to override the source
   * control procedures. This field is ignored in Tld YAML files.
   */
  @JsonIgnore
  @Column(nullable = false)
  boolean breakglassMode = false;

  /**
   * References to allocation tokens that can be used on the TLD if no other token is passed in on a
   * domain create.
   *
   * <p>Ordering is important for this field as it will determine which token is used if multiple
   * tokens in the list are valid for a specific registration. It is crucial that modifications to
   * this field only modify the entire list contents. Modifications to a single token in the list
   * (ex: add a token to the list or remove a token from the list) should not be allowed without
   * resetting the entire list contents.
   */
  @Type(AllocationTokenVkeyListUserType.class)
  @JsonSerialize(using = TokenVKeyListSerializer.class)
  @JsonDeserialize(using = TokenVKeyListDeserializer.class)
  @Convert(converter = VKeyConverter_AllocationToken.class)
  List<VKey<AllocationToken>> defaultPromoTokens;

  /** A set of allowed {@link IdnTableEnum}s for this TLD, or empty if we should use the default. */
  // @Type(IdnTableEnumSetUserType.class)
  @Enumerated(EnumType.STRING)
  @JsonSerialize(using = SortedEnumSetSerializer.class)
  Set<IdnTableEnum> idnTables;

  /**
   * The start time of this TLD's enrollment in the BSA program, if applicable.
   *
   * <p>This property is excluded from source-based configuration and is managed directly in the
   * database.
   */
  // TODO(b/309175410): implement setup and cleanup procedure for joining or leaving BSA, and see
  // if it can be integrated with the ConfigTldCommand.
  @JsonIgnore @Nullable Instant bsaEnrollStartTime;

  public String getTldStr() {
    return tldStr;
  }

  public String getRoidSuffix() {
    return roidSuffix;
  }

  /** Retrieve the actual domain name representing the TLD for which this registry operates. */
  @JsonIgnore
  public InternetDomainName getTld() {
    return InternetDomainName.from(tldStr);
  }

  /** Retrieve the TLD type (real or test). */
  public TldType getTldType() {
    return tldType;
  }

  /** Returns the time when this TLD was enrolled in the Brand Safety Alliance (BSA) program. */
  @JsonIgnore
  public Optional<Instant> getBsaEnrollStartTime() {
    return Optional.ofNullable(this.bsaEnrollStartTime);
  }

  /** Retrieve whether invoicing is enabled. */
  public boolean isInvoicingEnabled() {
    return invoicingEnabled;
  }

  /**
   * Retrieve the TLD state at the given time. Defaults to {@link TldState#PREDELEGATION}.
   *
   * <p>Note that {@link TldState#PDT} TLDs pretend to be in {@link TldState#GENERAL_AVAILABILITY}.
   */
  public TldState getTldState(Instant now) {
    TldState state = tldStateTransitions.getValueAtTime(now);
    return TldState.PDT.equals(state) ? TldState.GENERAL_AVAILABILITY : state;
  }

  /** Retrieve whether this TLD is in predelegation testing. */
  public boolean isPdt(Instant now) {
    return TldState.PDT.equals(tldStateTransitions.getValueAtTime(now));
  }

  public Instant getCreationTime() {
    return creationTime.getTimestamp();
  }

  public boolean getEscrowEnabled() {
    return escrowEnabled;
  }

  public boolean getDnsPaused() {
    return dnsPaused;
  }

  public ExpiryAccessPeriodMode getExpiryAccessPeriodModeAt(Instant now) {
    return expiryAccessPeriodTransitions.getValueAtTime(now);
  }

  public ImmutableSortedMap<Instant, ExpiryAccessPeriodMode> getExpiryAccessPeriodTransitions() {
    return expiryAccessPeriodTransitions.toValueMap();
  }

  @Nullable
  public String getDriveFolderId() {
    return driveFolderId;
  }

  public Duration getAddGracePeriodLength() {
    return addGracePeriodLength;
  }

  public Duration getAutoRenewGracePeriodLength() {
    return autoRenewGracePeriodLength;
  }

  public Duration getRedemptionGracePeriodLength() {
    return redemptionGracePeriodLength;
  }

  public Duration getRenewGracePeriodLength() {
    return renewGracePeriodLength;
  }

  public Duration getTransferGracePeriodLength() {
    return transferGracePeriodLength;
  }

  public Duration getAutomaticTransferLength() {
    return automaticTransferLength;
  }

  public Duration getPendingDeleteLength() {
    return pendingDeleteLength;
  }

  public Duration getAnchorTenantAddGracePeriodLength() {
    return anchorTenantAddGracePeriodLength;
  }

  public Optional<String> getPremiumListName() {
    return Optional.ofNullable(premiumListName);
  }

  public CurrencyUnit getCurrency() {
    return currency;
  }

  /**
   * Use {@code PricingEngineProxy.getDomainCreateCost} instead of this to find the cost for a
   * domain create.
   */
  public Money getCreateBillingCost(Instant now) {
    return createBillingCostTransitions.getValueAtTime(now);
  }

  public ImmutableSortedMap<Instant, Money> getCreateBillingCostTransitions() {
    return createBillingCostTransitions.toValueMap();
  }

  /**
   * Returns the add-on cost of a domain restore (the flat tld-wide fee charged in addition to one
   * year of renewal for that name).
   */
  public Money getRestoreBillingCost() {
    return restoreBillingCost;
  }

  /**
   * Use {@code PricingEngineProxy.getDomainRenewCost} instead of this to find the cost for a domain
   * renewal, and all derived costs (i.e. autorenews, transfers, and the per-domain part of a
   * restore cost).
   */
  public Money getStandardRenewCost(Instant now) {
    return renewBillingCostTransitions.getValueAtTime(now);
  }

  /** Returns the cost of a server status change (i.e. lock). */
  public Money getServerStatusChangeBillingCost() {
    return serverStatusChangeBillingCost;
  }

  /** Returns the cost of a registry lock/unlock. */
  public Money getRegistryLockOrUnlockBillingCost() {
    return registryLockOrUnlockBillingCost;
  }

  public ImmutableSortedMap<Instant, TldState> getTldStateTransitions() {
    return tldStateTransitions.toValueMap();
  }

  public ImmutableSortedMap<Instant, Money> getRenewBillingCostTransitions() {
    return renewBillingCostTransitions.toValueMap();
  }

  /** Returns the EAP fee for the tld at the given time. */
  public Fee getEapFeeFor(Instant now) {
    ImmutableSortedMap<Instant, Money> valueMap = getEapFeeScheduleAsMap();
    Instant periodStart = valueMap.floorKey(now);
    Instant periodEnd = valueMap.ceilingKey(now);
    // NOTE: assuming END_INSTANT would never be reached...
    Range<Instant> validPeriod =
        Range.closedOpen(
            periodStart != null ? periodStart : START_INSTANT,
            periodEnd != null ? periodEnd : END_INSTANT);
    return Fee.create(
        eapFeeSchedule.getValueAtTime(now).getAmount(),
        FeeType.EAP,
        // An EAP fee does not count as premium -- it's a separate one-time fee, independent of
        // which the domain is separately considered standard vs premium depending on renewal price.
        false,
        validPeriod,
        formatInstant(validPeriod.upperEndpoint()));
  }

  @VisibleForTesting
  @JsonProperty("eapFeeSchedule")
  public ImmutableSortedMap<Instant, Money> getEapFeeScheduleAsMap() {
    return eapFeeSchedule.toValueMap();
  }

  public String getLordnUsername() {
    return lordnUsername;
  }

  public Instant getClaimsPeriodEnd() {
    return claimsPeriodEnd;
  }

  public String getPricingEngineClassName() {
    return pricingEngineClassName;
  }

  public ImmutableSet<String> getDnsWriters() {
    return ImmutableSet.copyOf(dnsWriters);
  }

  /** Returns the number of simultaneous DNS publish operations we allow at once. */
  public int getNumDnsPublishLocks() {
    return numDnsPublishLocks;
  }

  /** Returns the time to live for A and AAAA records. */
  public Optional<Duration> getDnsAPlusAaaaTtl() {
    return Optional.ofNullable(dnsAPlusAaaaTtl);
  }

  /** Returns the time to live for NS records. */
  public Optional<Duration> getDnsNsTtl() {
    return Optional.ofNullable(dnsNsTtl);
  }

  /** Returns the time to live for DS records. */
  public Optional<Duration> getDnsDsTtl() {
    return Optional.ofNullable(dnsDsTtl);
  }

  /** Retrieve the TLD unicode representation. */
  public String getTldUnicode() {
    return tldUnicode;
  }

  public ImmutableSet<String> getAllowedFullyQualifiedHostNames() {
    return nullToEmptyImmutableCopy(allowedFullyQualifiedHostNames);
  }

  public ImmutableList<VKey<AllocationToken>> getDefaultPromoTokens() {
    return nullToEmptyImmutableCopy(defaultPromoTokens);
  }

  public ImmutableSet<IdnTableEnum> getIdnTables() {
    return nullToEmptyImmutableCopy(idnTables);
  }

  public boolean getBreakglassMode() {
    return breakglassMode;
  }

  @Override
  public Builder asBuilder() {
    return new Builder(clone(this));
  }

  /** Checks the validity of the TLD object, for use during building or deserializing. */
  public void validateState() {
    checkArgument(tldStr != null, "No registry TLD specified");
    // Check for canonical form by converting to an InternetDomainName and then back.
    checkArgument(
        InternetDomainName.isValid(tldStr)
            && tldStr.equals(InternetDomainName.from(tldStr).toString()),
        "Cannot create registry for TLD that is not a valid, canonical domain name");
    // Check the validity of all TimedTransitionProperties to ensure that they have values for
    // START_INSTANT.  The setters above have already checked this for new values, but also check
    // here to catch cases where we loaded an invalid TimedTransitionProperty from the database
    // and cloned it into a new builder, to block re-building a Tld in an invalid state.
    tldStateTransitions.checkValidity();
    validateTldStateTransitions(tldStateTransitions.toValueMap());
    createBillingCostTransitions.checkValidity();
    renewBillingCostTransitions.checkValidity();
    eapFeeSchedule.checkValidity();
    expiryAccessPeriodTransitions.checkValidity();
    // All costs must be in the expected currency.
    checkArgumentNotNull(getCurrency(), "Currency must be set");
    Predicate<Money> currencyCheck =
        (Money money) -> money.getCurrencyUnit().equals(currency) && money.isPositiveOrZero();
    checkArgument(
        currencyCheck.test(getRestoreBillingCost()),
        "Restore cost is negative or in the wrong currency");
    checkArgument(
        currencyCheck.test(getServerStatusChangeBillingCost()),
        "Server status change cost is negative or in the wrong currency");
    checkArgument(
        currencyCheck.test(getRegistryLockOrUnlockBillingCost()),
        "Registry lock/unlock cost is negative or in the wrong currency");
    checkArgument(
        getRenewBillingCostTransitions().values().stream().allMatch(currencyCheck),
        "Some renew cost(s) are negative or in the wrong currency");
    checkArgument(
        getCreateBillingCostTransitions().values().stream().allMatch(currencyCheck),
        "Some create cost(s) are negative or in the wrong currency");
    checkArgument(
        eapFeeSchedule.toValueMap().values().stream().allMatch(currencyCheck),
        "Some EAP fee cost(s) are negative or in the wrong currency'");
    checkArgumentNotNull(
        pricingEngineClassName, "All registries must have a configured pricing engine");
    checkArgument(
        dnsWriters != null && !dnsWriters.isEmpty(),
        "At least one DNS writer must be specified."
            + " VoidDnsWriter can be used if DNS writing isn't desired");
    checkArgument(
        numDnsPublishLocks > 0,
        "Number of DNS publish locks must be positive. Use 1 for TLD-wide locks.");
  }

  /** A builder for constructing {@link Tld} objects, since they are immutable. */
  public static class Builder extends Buildable.Builder<Tld> {
    public Builder() {}

    private Builder(Tld instance) {
      super(instance);
    }

    public Builder setTldType(TldType tldType) {
      getInstance().tldType = tldType;
      return this;
    }

    public Builder setInvoicingEnabled(boolean invoicingEnabled) {
      getInstance().invoicingEnabled = invoicingEnabled;
      return this;
    }

    /** Sets the TLD state to transition to the specified states at the specified times. */
    public Builder setTldStateTransitions(ImmutableSortedMap<Instant, TldState> tldStatesMap) {
      getInstance().tldStateTransitions = createTldStateTransitions(tldStatesMap);
      return this;
    }

    public Builder setTldStr(String tldStr) {
      checkArgument(tldStr != null, "TLD must not be null");
      getInstance().tldStr = tldStr;
      return this;
    }

    public Builder setEscrowEnabled(boolean enabled) {
      getInstance().escrowEnabled = enabled;
      return this;
    }

    public Builder setDnsPaused(boolean paused) {
      getInstance().dnsPaused = paused;
      return this;
    }

    public Builder setExpiryAccessPeriodTransitions(
        ImmutableSortedMap<Instant, ExpiryAccessPeriodMode> transitionsMap) {
      getInstance().expiryAccessPeriodTransitions =
          TimedTransitionProperty.fromValueMap(transitionsMap);
      return this;
    }

    public Builder setDriveFolderId(String driveFolderId) {
      getInstance().driveFolderId = driveFolderId;
      return this;
    }

    public Builder setPremiumPricingEngine(String pricingEngineClass) {
      getInstance().pricingEngineClassName = checkArgumentNotNull(pricingEngineClass);
      return this;
    }

    public Builder setDnsWriters(ImmutableSet<String> dnsWriters) {
      getInstance().dnsWriters = dnsWriters;
      return this;
    }

    public Builder setNumDnsPublishLocks(int numDnsPublishLocks) {
      checkArgument(
          numDnsPublishLocks > 0,
          "numDnsPublishLocks must be positive when set explicitly (use 1 for TLD-wide locks)");
      getInstance().numDnsPublishLocks = numDnsPublishLocks;
      return this;
    }

    public Builder setDnsAPlusAaaaTtl(Duration dnsAPlusAaaaTtl) {
      getInstance().dnsAPlusAaaaTtl = dnsAPlusAaaaTtl;
      return this;
    }

    public Builder setDnsNsTtl(Duration dnsNsTtl) {
      getInstance().dnsNsTtl = dnsNsTtl;
      return this;
    }

    public Builder setDnsDsTtl(Duration dnsDsTtl) {
      getInstance().dnsDsTtl = dnsDsTtl;
      return this;
    }

    public Builder setAddGracePeriodLength(Duration addGracePeriodLength) {
      checkArgument(
          addGracePeriodLength.compareTo(Duration.ZERO) > 0,
          "addGracePeriodLength must be non-zero");
      getInstance().addGracePeriodLength = addGracePeriodLength;
      return this;
    }

    /** Warning! Changing this will affect the billing time of autorenew events in the past. */
    public Builder setAutoRenewGracePeriodLength(Duration autoRenewGracePeriodLength) {
      checkArgument(
          autoRenewGracePeriodLength.compareTo(Duration.ZERO) > 0,
          "autoRenewGracePeriodLength must be non-zero");
      getInstance().autoRenewGracePeriodLength = autoRenewGracePeriodLength;
      return this;
    }

    public Builder setRedemptionGracePeriodLength(Duration redemptionGracePeriodLength) {
      checkArgument(
          redemptionGracePeriodLength.compareTo(Duration.ZERO) > 0,
          "redemptionGracePeriodLength must be non-zero");
      getInstance().redemptionGracePeriodLength = redemptionGracePeriodLength;
      return this;
    }

    public Builder setRenewGracePeriodLength(Duration renewGracePeriodLength) {
      checkArgument(
          renewGracePeriodLength.compareTo(Duration.ZERO) > 0,
          "renewGracePeriodLength must be non-zero");
      getInstance().renewGracePeriodLength = renewGracePeriodLength;
      return this;
    }

    public Builder setTransferGracePeriodLength(Duration transferGracePeriodLength) {
      checkArgument(
          transferGracePeriodLength.compareTo(Duration.ZERO) > 0,
          "transferGracePeriodLength must be non-zero");
      getInstance().transferGracePeriodLength = transferGracePeriodLength;
      return this;
    }

    public Builder setAutomaticTransferLength(Duration automaticTransferLength) {
      checkArgument(
          automaticTransferLength.compareTo(Duration.ZERO) > 0,
          "automaticTransferLength must be non-zero");
      getInstance().automaticTransferLength = automaticTransferLength;
      return this;
    }

    public Builder setPendingDeleteLength(Duration pendingDeleteLength) {
      checkArgument(
          pendingDeleteLength.compareTo(Duration.ZERO) > 0, "pendingDeleteLength must be non-zero");
      getInstance().pendingDeleteLength = pendingDeleteLength;
      return this;
    }

    public Builder setCurrency(CurrencyUnit currency) {
      checkArgument(currency != null, "currency must be non-null");
      getInstance().currency = currency;
      return this;
    }

    public Builder setCreateBillingCostTransitions(
        ImmutableSortedMap<Instant, Money> createCostsMap) {
      getInstance().createBillingCostTransitions =
          TimedTransitionProperty.fromValueMap(createCostsMap);
      return this;
    }

    public Builder setReservedListsByName(Set<String> reservedListNames) {
      // TODO(b/309175133): forbid if enrolled with BSA
      checkArgument(reservedListNames != null, "reservedListNames must not be null");
      ImmutableSet.Builder<ReservedList> builder = new ImmutableSet.Builder<>();
      for (String reservedListName : reservedListNames) {
        // Check for existence of the reserved list and throw an exception if it doesn't exist.
        Optional<ReservedList> reservedList = ReservedList.get(reservedListName);
        checkArgument(
            reservedList.isPresent(),
            "Could not find reserved list %s to add to the tld",
            reservedListName);
        builder.add(reservedList.get());
      }
      return setReservedLists(builder.build());
    }

    public Builder setReservedLists(ReservedList... reservedLists) {
      return setReservedLists(ImmutableSet.copyOf(reservedLists));
    }

    public Builder setReservedLists(Set<ReservedList> reservedLists) {
      // TODO(b/309175133): forbid if enrolled with BSA
      checkArgumentNotNull(reservedLists, "reservedLists must not be null");
      ImmutableSet.Builder<String> nameBuilder = new ImmutableSet.Builder<>();
      for (ReservedList reservedList : reservedLists) {
        nameBuilder.add(reservedList.getName());
      }
      getInstance().reservedListNames = nameBuilder.build();
      return this;
    }

    public Builder setPremiumList(@Nullable PremiumList premiumList) {
      getInstance().premiumListName = premiumList == null ? null : premiumList.getName();
      return this;
    }

    public Builder setRestoreBillingCost(Money amount) {
      getInstance().restoreBillingCost = amount;
      return this;
    }

    public Builder setRenewBillingCostTransitions(
        ImmutableSortedMap<Instant, Money> renewCostsMap) {
      getInstance().renewBillingCostTransitions =
          TimedTransitionProperty.fromValueMap(renewCostsMap);
      return this;
    }

    /** Sets the EAP fee schedule for the TLD. */
    public Builder setEapFeeSchedule(ImmutableSortedMap<Instant, Money> eapFeeSchedule) {
      getInstance().eapFeeSchedule = TimedTransitionProperty.fromValueMap(eapFeeSchedule);
      return this;
    }

    public static final Pattern ROID_SUFFIX_PATTERN = Pattern.compile("^[A-Z\\d]{1,8}$");

    public Builder setRoidSuffix(String roidSuffix) {
      checkArgument(
          ROID_SUFFIX_PATTERN.matcher(roidSuffix).matches(),
          "ROID suffix %s must be in format %s",
          roidSuffix,
          ROID_SUFFIX_PATTERN.pattern());
      getInstance().roidSuffix = roidSuffix;
      return this;
    }

    public Builder setServerStatusChangeBillingCost(Money amount) {
      getInstance().serverStatusChangeBillingCost = amount;
      return this;
    }

    public Builder setRegistryLockOrUnlockBillingCost(Money amount) {
      getInstance().registryLockOrUnlockBillingCost = amount;
      return this;
    }

    public Builder setLordnUsername(String username) {
      getInstance().lordnUsername = username;
      return this;
    }

    public Builder setClaimsPeriodEnd(Instant claimsPeriodEnd) {
      getInstance().claimsPeriodEnd = checkArgumentNotNull(claimsPeriodEnd);
      return this;
    }

    public Builder setAllowedFullyQualifiedHostNames(
        ImmutableSet<String> allowedFullyQualifiedHostNames) {
      getInstance().allowedFullyQualifiedHostNames = allowedFullyQualifiedHostNames;
      return this;
    }

    public Builder setDefaultPromoTokens(ImmutableList<VKey<AllocationToken>> promoTokens) {
      validateDefaultPromoTokens(getInstance().tldStr, promoTokens);
      getInstance().defaultPromoTokens = promoTokens;
      return this;
    }

    public Builder setIdnTables(ImmutableSet<IdnTableEnum> idnTables) {
      // TODO(b/309175133): forbid if enrolled with BSA.
      getInstance().idnTables = idnTables;
      return this;
    }

    public Builder setBreakglassMode(boolean breakglassMode) {
      getInstance().breakglassMode = breakglassMode;
      return this;
    }

    public Builder setBsaEnrollStartTime(Optional<Instant> enrollTime) {
      // TODO(b/309175133): forbid if enrolled with BSA
      getInstance().bsaEnrollStartTime = enrollTime.orElse(null);
      return this;
    }

    @Override
    public Tld build() {
      // If not set explicitly, numDnsPublishLocks defaults to 1.
      getInstance().setDefaultNumDnsPublishLocks();
      getInstance().validateState();
      getInstance().tldUnicode = Idn.toUnicode(getInstance().tldStr);
      return super.build();
    }
  }

  /** Exception to throw when no Tld entity is found for given TLD string(s). */
  public static class TldNotFoundException extends RuntimeException {

    TldNotFoundException(ImmutableSet<String> tlds) {
      super("No TLD object(s) found for " + Joiner.on(", ").join(tlds));
    }

    TldNotFoundException(String tld) {
      this(ImmutableSet.of(tld));
    }
  }
}
