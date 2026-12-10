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

package google.registry.batch;

import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static google.registry.model.common.Cursor.CursorType.REMOTE_CACHE_DOMAIN_SYNC;
import static google.registry.model.common.Cursor.CursorType.REMOTE_CACHE_HOST_SYNC;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.request.Action.Method.POST;
import static google.registry.util.DateTimeUtils.END_INSTANT;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static jakarta.servlet.http.HttpServletResponse.SC_NO_CONTENT;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.flogger.FluentLogger;
import com.google.common.net.MediaType;
import com.google.monitoring.metrics.IncrementableMetric;
import com.google.monitoring.metrics.LabelDescriptor;
import com.google.monitoring.metrics.MetricRegistryImpl;
import google.registry.cache.SimplifiedJedisClient;
import google.registry.config.RegistryConfig.Config;
import google.registry.model.EppResource;
import google.registry.model.ForeignKeyUtils;
import google.registry.model.ForeignKeyUtils.MostRecentResource;
import google.registry.model.common.Cursor;
import google.registry.model.domain.Domain;
import google.registry.model.host.Host;
import google.registry.model.tld.Tld;
import google.registry.model.tld.Tlds;
import google.registry.persistence.VKey;
import google.registry.request.Action;
import google.registry.request.Response;
import google.registry.request.auth.Auth;
import google.registry.request.lock.LockHandler;
import google.registry.util.NonFinalForTesting;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Function;

@Action(
    service = Action.Service.BACKEND,
    path = SyncRemoteCacheAction.PATH,
    method = POST,
    auth = Auth.AUTH_ADMIN)
public class SyncRemoteCacheAction implements Runnable {

  public static final String PATH = "/_dr/task/syncRemoteCache";

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  private static final String LOCK_NAME = "syncRemoteCacheAction";
  private static final int BATCH_SIZE = 10000;

  public enum SyncStatus {
    SUCCESS,
    FAILURE,
    NOT_CONFIGURED
  }

  private static final ImmutableSet<LabelDescriptor> LABEL_DESCRIPTORS =
      ImmutableSet.of(
          LabelDescriptor.create("status", "Whether SyncRemoteCacheAction succeeded or failed."));

  @NonFinalForTesting
  static final IncrementableMetric SYNC_CACHE_RUNS_METRIC =
      MetricRegistryImpl.getDefault()
          .newIncrementableMetric(
              "/batch/sync_remote_cache/runs",
              "Count of SyncRemoteCacheAction executions",
              "count",
              LABEL_DESCRIPTORS);

  private final LockHandler lockHandler;
  private final Response response;
  private final Optional<SimplifiedJedisClient> jedisClient;
  private final Duration domainExpiryAccessPeriodTotalLength;

  @Inject
  public SyncRemoteCacheAction(
      LockHandler lockHandler,
      Response response,
      Optional<SimplifiedJedisClient> jedisClient,
      @Config("domainExpiryAccessPeriodTotalLength") Duration domainExpiryAccessPeriodTotalLength) {
    this.lockHandler = lockHandler;
    this.response = response;
    this.jedisClient = jedisClient;
    this.domainExpiryAccessPeriodTotalLength = domainExpiryAccessPeriodTotalLength;
  }

  @Override
  public void run() {
    response.setContentType(MediaType.PLAIN_TEXT_UTF_8);
    if (jedisClient.isEmpty()) {
      response.setStatus(SC_NO_CONTENT);
      response.setPayload("No Jedis/Valkey configuration found");
      SYNC_CACHE_RUNS_METRIC.increment(SyncStatus.NOT_CONFIGURED.name());
      return;
    }
    Callable<Void> runner =
        () -> {
          try {
            runLocked();
            SYNC_CACHE_RUNS_METRIC.increment(SyncStatus.SUCCESS.name());
            response.setStatus(SC_OK);
          } catch (Exception e) {
            SYNC_CACHE_RUNS_METRIC.increment(SyncStatus.FAILURE.name());
            logger.atSevere().withCause(e).log("Errored out during execution.");
            response.setStatus(SC_INTERNAL_SERVER_ERROR);
            response.setPayload(String.format("Errored out with cause: %s", e));
          }
          return null;
        };

    if (!lockHandler.executeWithLocks(runner, null, Duration.ofHours(1), LOCK_NAME)) {
      SYNC_CACHE_RUNS_METRIC.increment(SyncStatus.FAILURE.name());
      // Send a 200-series status code to prevent this conflicting action from retrying.
      response.setStatus(SC_NO_CONTENT);
      response.setPayload("Could not acquire lock; already running?");
    }
  }

  private void runLocked() {
    // Note: the transaction ordering means that cursors in our database are updated only if all the
    // operations for the entity type succeeded. There is no downside to processing the same objects
    // multiple times if, for some reason, saving the cursor to the DB fails.
    int syncedDomains = tm().transact(this::syncDomains);
    int syncedHosts = tm().transact(this::syncHosts);
    String message = String.format("Synced %d domains and %d hosts.", syncedDomains, syncedHosts);
    logger.atInfo().log(message);
    response.setPayload(message);
  }

  private int syncDomains() {
    Instant domainCursorTime = getPreviousCursorTime(REMOTE_CACHE_DOMAIN_SYNC);
    ImmutableSet<String> realTlds = Tlds.getTldsOfType(Tld.TldType.REAL);
    List<Domain> domains =
        tm().query(
                "FROM Domain WHERE updateTimestamp.lastUpdateTime > :cursorTime AND tld IN"
                    + " :realTlds ORDER BY updateTimestamp ASC",
                Domain.class)
            .setParameter("cursorTime", domainCursorTime)
            .setParameter("realTlds", realTlds)
            .setMaxResults(BATCH_SIZE)
            .getResultList();
    if (domains.isEmpty()) {
      logger.atInfo().log("No domains to process");
      return 0;
    }
    logger.atInfo().log("Processing %d domains", domains.size());
    ImmutableList<Domain> authoritativeDomains =
        resolveAuthoritativeDomains(domains, tm().getTxTime());
    processResources(Domain.class, authoritativeDomains, Domain::getDomainName);
    setNewCursorTime(domains, REMOTE_CACHE_DOMAIN_SYNC);
    return domains.size();
  }

  private ImmutableList<Domain> resolveAuthoritativeDomains(List<Domain> domains, Instant now) {
    ImmutableSet<String> nonActiveDomainNames =
        domains.stream()
            .filter(domain -> !domain.getDeletionTime().equals(END_INSTANT))
            .map(Domain::getDomainName)
            .collect(toImmutableSet());
    if (nonActiveDomainNames.isEmpty()) {
      return ImmutableList.copyOf(domains);
    }
    ImmutableMap<String, MostRecentResource> mostRecentByDomainName =
        ForeignKeyUtils.loadMostRecentResources(Domain.class, nonActiveDomainNames, false);
    ImmutableMap<String, Domain> domainsByRepoId =
        domains.stream().collect(toImmutableMap(Domain::getRepoId, Function.identity()));
    // Only fetch missing winning domains that will actually be saved to Valkey. If even the most
    // recent row for a domain is past the Valkey retention window, every row for that domain in
    // the batch has deletionTime <= mostRecent.deletionTime() and is also past retention, so
    // falling back to the already-loaded batch row still evicts the domain from Valkey without
    // an extra DB read.
    ImmutableSet<VKey<Domain>> missingWinningKeys =
        mostRecentByDomainName.values().stream()
            .filter(mostRecent -> shouldSaveDomain(mostRecent.deletionTime(), now))
            .map(MostRecentResource::repoId)
            .filter(repoId -> !domainsByRepoId.containsKey(repoId))
            .map(repoId -> VKey.create(Domain.class, repoId))
            .collect(toImmutableSet());
    ImmutableMap<VKey<? extends Domain>, Domain> loadedMissingDomains =
        missingWinningKeys.isEmpty() ? ImmutableMap.of() : tm().loadByKeys(missingWinningKeys);
    return domains.stream()
        .collect(
            toImmutableMap(
                Domain::getDomainName,
                domain ->
                    resolveAuthoritativeDomain(
                        domain, mostRecentByDomainName, domainsByRepoId, loadedMissingDomains),
                (first, second) -> first))
        .values()
        .asList();
  }

  private static Domain resolveAuthoritativeDomain(
      Domain domain,
      ImmutableMap<String, MostRecentResource> mostRecentByDomainName,
      ImmutableMap<String, Domain> domainsByRepoId,
      ImmutableMap<VKey<? extends Domain>, Domain> loadedMissingDomains) {
    MostRecentResource mostRecent = mostRecentByDomainName.get(domain.getDomainName());
    if (mostRecent == null) {
      return domain;
    }
    Domain inBatch = domainsByRepoId.get(mostRecent.repoId());
    if (inBatch != null) {
      return inBatch;
    }
    return loadedMissingDomains.getOrDefault(
        VKey.create(Domain.class, mostRecent.repoId()), domain);
  }

  private int syncHosts() {
    Instant hostCursorTime = getPreviousCursorTime(REMOTE_CACHE_HOST_SYNC);
    List<Host> hosts =
        tm().query(
                "FROM Host WHERE updateTimestamp.lastUpdateTime > :cursorTime ORDER BY"
                    + " updateTimestamp ASC",
                Host.class)
            .setParameter("cursorTime", hostCursorTime)
            .setMaxResults(BATCH_SIZE)
            .getResultList();
    if (hosts.isEmpty()) {
      logger.atInfo().log("No hosts to process");
      return 0;
    }
    logger.atInfo().log("Processing %d hosts", hosts.size());
    processResources(Host.class, hosts, Host::getRepoId);
    setNewCursorTime(hosts, REMOTE_CACHE_HOST_SYNC);
    return hosts.size();
  }

  private <T extends EppResource> void processResources(
      Class<T> clazz, List<T> resources, Function<T, String> getKeyFunction) {
    ImmutableList.Builder<String> toDeleteBuilder = new ImmutableList.Builder<>();
    ImmutableList.Builder<SimplifiedJedisClient.JedisResource<T>> toSaveBuilder =
        new ImmutableList.Builder<>();

    Instant now = tm().getTxTime();
    for (T resource : resources) {
      String key = getKeyFunction.apply(resource);
      if (shouldSaveResourceInRemoteCache(resource, now)) {
        toSaveBuilder.add(
            new SimplifiedJedisClient.JedisResource<>(key, resource, getExpirationTime(resource)));
      } else {
        toDeleteBuilder.add(key);
      }
    }
    ImmutableList<String> toDelete = toDeleteBuilder.build();
    ImmutableList<SimplifiedJedisClient.JedisResource<T>> toSave = toSaveBuilder.build();

    jedisClient.get().deleteAll(clazz, toDelete);
    logger.atInfo().log("Invalidated %d from the remote cache", toDelete.size());
    jedisClient.get().setAll(toSave);
    logger.atInfo().log("Set %d in the remote cache", toSave.size());
  }

  private Instant getDomainExpirationTime(Instant deletionTime) {
    return deletionTime.equals(END_INSTANT)
        ? END_INSTANT
        : deletionTime.plus(domainExpiryAccessPeriodTotalLength);
  }

  private boolean shouldSaveDomain(Instant deletionTime, Instant now) {
    return getDomainExpirationTime(deletionTime).isAfter(now);
  }

  private Instant getExpirationTime(EppResource resource) {
    if (resource instanceof Domain domain) {
      return getDomainExpirationTime(domain.getDeletionTime());
    }
    return resource.getDeletionTime();
  }

  private boolean shouldSaveResourceInRemoteCache(EppResource resource, Instant now) {
    return getExpirationTime(resource).isAfter(now);
  }

  private Instant getPreviousCursorTime(Cursor.CursorType cursorType) {
    return tm().loadByKeyIfPresent(Cursor.createGlobalVKey(cursorType))
        .map(Cursor::getCursorTime)
        .orElse(START_INSTANT);
  }

  private void setNewCursorTime(
      List<? extends EppResource> resources, Cursor.CursorType cursorType) {
    Instant lastUpdateTime = Iterables.getLast(resources).getUpdateTimestamp().getTimestamp();
    tm().put(Cursor.createGlobal(cursorType, lastUpdateTime));
    logger.atInfo().log("Set new %s cursor time to %s", cursorType, lastUpdateTime);
  }
}
