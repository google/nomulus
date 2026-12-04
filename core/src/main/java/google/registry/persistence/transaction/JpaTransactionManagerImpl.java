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

package google.registry.persistence.transaction;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static google.registry.config.RegistryConfig.getHibernateAllowNestedTransactions;
import static google.registry.persistence.transaction.DatabaseException.throwIfSqlException;
import static google.registry.util.PreconditionsUtils.checkArgumentNotNull;
import static java.util.stream.Collectors.joining;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Sets;
import com.google.common.collect.Streams;
import com.google.common.flogger.FluentLogger;
import com.google.common.flogger.StackSize;
import google.registry.model.ImmutableObject;
import google.registry.persistence.JpaRetries;
import google.registry.persistence.PersistenceModule.TransactionIsolationLevel;
import google.registry.persistence.VKey;
import google.registry.util.Clock;
import google.registry.util.RegistryEnvironment;
import google.registry.util.Retrier;
import google.registry.util.SystemSleeper;
import jakarta.persistence.CacheRetrieveMode;
import jakarta.persistence.CacheStoreMode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.EntityTransaction;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Parameter;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.PersistenceUnitUtil;
import jakarta.persistence.Query;
import jakarta.persistence.TemporalType;
import jakarta.persistence.TypedQuery;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.Metamodel;
import java.io.Serializable;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import org.hibernate.Interceptor;
import org.hibernate.Session;
import org.hibernate.SessionBuilder;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Environment;

/** Implementation of {@link JpaTransactionManager} for JPA compatible database. */
public class JpaTransactionManagerImpl implements JpaTransactionManager {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();
  private static final Retrier retrier = new Retrier(new SystemSleeper(), 6);

  /**
   * Strict allowlist regex for property/field names in dynamic JPQL ORDER BY clauses.
   *
   * <p>JPA and database engines forbid bind parameters (e.g. ? or :param) for schema identifiers or
   * property names in ORDER BY clauses. To prevent JPQL/SQL injection when dynamically constructing
   * sort queries, every sort field MUST be validated against this pattern before concatenation.
   */
  private static final Pattern VALID_SORT_FIELD_PATTERN = Pattern.compile("^[a-zA-Z0-9_.]+$");

  private static final String NESTED_TRANSACTION_MESSAGE =
      "Nested transaction detected. Try refactoring to avoid nested transactions. If unachievable,"
          + " use reTransact() in nested transactions";
  private static final String SQL_STATEMENT_LOG_SENTINEL_FORMAT = "SQL_STATEMENT_LOG: %s";

  // EntityManagerFactory is thread safe.
  private final EntityManagerFactory emf;
  private final Clock clock;
  private final boolean readOnly;

  private static final ThreadLocal<TransactionInfo> transactionInfo =
      ThreadLocal.withInitial(TransactionInfo::new);

  public JpaTransactionManagerImpl(EntityManagerFactory emf, Clock clock, boolean readOnly) {
    this.emf = emf;
    this.clock = clock;
    this.readOnly = readOnly;
  }

  public JpaTransactionManagerImpl(EntityManagerFactory emf, Clock clock) {
    this(emf, clock, false);
  }

  @Override
  public void teardown() {
    emf.close();
  }

  @Override
  public EntityManager getStandaloneEntityManager() {
    return emf.createEntityManager();
  }

  @Override
  public Metamodel getMetaModel() {
    return this.emf.getMetamodel();
  }

  @Override
  public EntityManager getEntityManager() {
    assertInTransaction();
    return transactionInfo.get().entityManager;
  }

  @Override
  public <T> TypedQuery<T> query(String sqlString, Class<T> resultClass) {
    return new DetachingTypedQuery<>(getEntityManager().createQuery(sqlString, resultClass));
  }

  @Override
  public <T> TypedQuery<T> criteriaQuery(CriteriaQuery<T> criteriaQuery) {
    return new DetachingTypedQuery<>(getEntityManager().createQuery(criteriaQuery));
  }

  @Override
  public Query query(String sqlString) {
    return getEntityManager().createQuery(sqlString);
  }

  @Override
  public boolean inTransaction() {
    return transactionInfo.get().inTransaction;
  }

  @Override
  public long allocateId() {
    assertInTransaction();
    return transactionInfo.get().idProvider.get();
  }

  @Override
  public void assertInTransaction() {
    if (!inTransaction()) {
      throw new IllegalStateException("Not in a transaction");
    }
  }

  @Override
  public <T> T reTransact(Callable<T> work) {
    // This prevents inner transaction from retrying, thus avoiding a cascade retry effect.
    if (inTransaction()) {
      return transactNoRetry(null, work);
    }
    return retrier.callWithRetry(
        () -> transactNoRetry(null, work), JpaRetries::isFailedTxnRetriable);
  }

  @Override
  public <T> T transact(TransactionIsolationLevel isolationLevel, Callable<T> work) {
    return transact(isolationLevel, work, false);
  }

  @Override
  public <T> T transact(
      TransactionIsolationLevel isolationLevel, Callable<T> work, boolean logSqlStatements) {
    if (inTransaction()) {
      if (!getHibernateAllowNestedTransactions()) {
        throw new IllegalStateException(NESTED_TRANSACTION_MESSAGE);
      }
      if (RegistryEnvironment.get() != RegistryEnvironment.UNITTEST) {
        logger.atWarning().withStackTrace(StackSize.MEDIUM).atMostEvery(1, TimeUnit.MINUTES).log(
            NESTED_TRANSACTION_MESSAGE);
      }
      // This prevents inner transaction from retrying, thus avoiding a cascade retry effect.
      return transactNoRetry(isolationLevel, work);
    }
    return retrier.callWithRetry(
        () -> transactNoRetry(isolationLevel, work, logSqlStatements),
        JpaRetries::isFailedTxnRetriable);
  }

  @Override
  public <T> T transact(Callable<T> work) {
    return transact(null, work);
  }

  @Override
  public <T> T transactNoRetry(Callable<T> work) {
    return transactNoRetry(null, work);
  }

  @Override
  public <T> T transactNoRetry(
      @Nullable TransactionIsolationLevel isolationLevel, Callable<T> work) {
    return transactNoRetry(isolationLevel, work, false);
  }

  @Override
  public <T> T transactNoRetry(
      @Nullable TransactionIsolationLevel isolationLevel,
      Callable<T> work,
      boolean logSqlStatements) {
    if (inTransaction()) {
      // This check will no longer be necessary when the transact() method always throws
      // inside a nested transaction, as the only way to pass a non-null isolation level
      // is by calling the transact() method (and its variants), which would have already
      // thrown before calling transactNoRetry() when inside a nested transaction.
      //
      // For now, we still need it, so we don't accidentally call a nested transact() with an
      // isolation level override. This buys us time to detect nested transact() calls and either
      // remove them or change the call site to reTransact().
      if (isolationLevel != null) {
        throw new IllegalStateException(
            "Transaction isolation level cannot be specified for nested transactions");
      }
      try {
        return work.call();
      } catch (Exception e) {
        throwIfSqlException(e);
        throwIfUnchecked(e);
        throw new RuntimeException(e);
      }
    }
    TransactionInfo txnInfo = transactionInfo.get();

    SessionBuilder sessionBuilder =
        emf.unwrap(SessionFactory.class).withOptions().interceptor(txnInfo);
    if (logSqlStatements) {
      sessionBuilder.statementInspector(
          (UnaryOperator<String>)
              s -> {
                logger.atInfo().log(SQL_STATEMENT_LOG_SENTINEL_FORMAT, s);
                return s;
              });
    }
    txnInfo.entityManager = sessionBuilder.openSession();
    if (readOnly) {
      // Disable Hibernate's dirty object check on flushing, it has become more aggressive in v6.
      txnInfo.entityManager.unwrap(Session.class).setDefaultReadOnly(true);
    }
    EntityTransaction txn = txnInfo.entityManager.getTransaction();
    T result;
    ImmutableList<Runnable> callbacks;
    try {
      txn.begin();
      txnInfo.start(clock, readOnly ? ReplicaDbIdService::allocateId : this::fetchIdFromSequence);
      if (readOnly) {
        getEntityManager().createNativeQuery("SET TRANSACTION READ ONLY").executeUpdate();
        logger.atFine().log("Using read-only SQL replica");
      }
      if (isolationLevel != null && isolationLevel != getDefaultTransactionIsolationLevel()) {
        getEntityManager()
            .createNativeQuery(
                String.format("SET TRANSACTION ISOLATION LEVEL %s", isolationLevel.getMode()))
            .executeUpdate();
        logger.atFine().log(
            "Overriding transaction isolation level from %s to %s",
            getDefaultTransactionIsolationLevel(), isolationLevel);
      }
      result = work.call();
      txn.commit();
      callbacks = txnInfo.afterCommitCallbacks.build();
    } catch (Throwable e) {
      // Catch a Throwable here so even Errors would lead to a rollback.
      try {
        txn.rollback();
        logger.atWarning().log("Error during transaction; transaction rolled back.");
      } catch (Exception rollbackException) {
        logger.atSevere().withCause(rollbackException).log("Rollback failed; suppressing error.");
      }
      throwIfSqlException(e);
      throwIfUnchecked(e);
      throw new RuntimeException(e);
    } finally {
      txnInfo.clear();
    }
    for (Runnable callback : callbacks) {
      try {
        callback.run();
      } catch (RuntimeException e) {
        logger.atWarning().withCause(e).log("Post-commit callback failed.");
      }
    }
    return result;
  }

  @Override
  public void transact(TransactionIsolationLevel isolationLevel, ThrowingRunnable work) {
    transact(
        isolationLevel,
        () -> {
          work.run();
          return null;
        });
  }

  @Override
  public void transact(ThrowingRunnable work) {
    transact(null, work);
  }

  @Override
  public void reTransact(ThrowingRunnable work) {
    reTransact(
        () -> {
          work.run();
          return null;
        });
  }

  @Override
  public TransactionIsolationLevel getDefaultTransactionIsolationLevel() {
    return TransactionIsolationLevel.valueOf(
        (String) emf.getProperties().get(Environment.ISOLATION));
  }

  @Override
  public TransactionIsolationLevel getCurrentTransactionIsolationLevel() {
    assertInTransaction();
    String mode =
        (String)
            getEntityManager()
                .createNativeQuery("SHOW TRANSACTION ISOLATION LEVEL")
                .getSingleResult();
    return TransactionIsolationLevel.fromMode(mode);
  }

  @Override
  public Instant getTxTime() {
    assertInTransaction();
    TransactionInfo txnInfo = transactionInfo.get();
    if (txnInfo.transactionTime == null) {
      throw new PersistenceException("In a transaction but transactionTime is null");
    }
    return txnInfo.transactionTime;
  }

  @Override
  public void afterCommit(Runnable callback) {
    checkArgumentNotNull(callback, "callback must be specified");
    assertInTransaction();
    transactionInfo.get().afterCommitCallbacks.add(callback);
  }

  /**
   * Inserts a new object into the database, throwing an exception if it already exists.
   *
   * <p>This method delegates to {@link EntityManager#persist} and therefore <b>modifies {@code
   * entity} in place</b> (e.g., assigning {@link jakarta.persistence.GeneratedValue} IDs, setting
   * auto-timestamps, and wrapping collections).
   *
   * <p>If {@code entity} has an auto-generated identity field (i.e., a field annotated with {@link
   * jakarta.persistence.GeneratedValue}), the caller must not assign a value to this field,
   * otherwise Hibernate would mistake the entity as detached and raise an error.
   *
   * <p>The practical implication of the above is that when inserting such an entity using a
   * retriable transaction, the entity should be instantiated inside the transaction body. A failed
   * attempt may still assign an ID to the entity, therefore reusing the same entity would cause
   * retries to fail; otherwise, prefer {@link #put}.
   */
  @Override
  public void insert(Object entity) {
    checkArgumentNotNull(entity, "entity must be specified");
    assertInTransaction();
    transactionInfo.get().insertObject(entity);
  }

  @Override
  public void insertAll(ImmutableCollection<?> entities) {
    checkArgumentNotNull(entities, "entities must be specified");
    assertInTransaction();
    entities.forEach(this::insert);
  }

  @Override
  public void insertAll(ImmutableObject... entities) {
    insertAll(ImmutableList.copyOf(entities));
  }

  /**
   * Persists a new object or updates an existing object in the database.
   *
   * <p>Unlike {@link #insert}, this method delegates to {@link EntityManager#merge} to make a deep
   * copy and <b>never modifies {@code entity} in place</b>.
   */
  @Override
  public void put(Object entity) {
    checkArgumentNotNull(entity, "entity must be specified");
    assertInTransaction();
    transactionInfo.get().updateObject(entity);
  }

  @Override
  public void putAll(ImmutableObject... entities) {
    checkArgumentNotNull(entities, "entities must be specified");
    putAll(ImmutableList.copyOf(entities));
  }

  @Override
  public void putAll(ImmutableCollection<?> entities) {
    checkArgumentNotNull(entities, "entities must be specified");
    assertInTransaction();
    // Group entities by class so we can batch-load existing entities per concrete type via
    // Session::findMultiple.
    ImmutableListMultimap<Class<?>, ?> entitiesByClass =
        Multimaps.index(entities, Object::getClass);
    // Pre-warm the Hibernate first-level cache (persistence context) in one batched SELECT per
    // entity class and record which entities already exist in the database. Without this, calling
    // EntityManager::merge on detached entities would execute an individual SELECT per entity.
    Set<Object> existingEntities = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Class<?> clazz : entitiesByClass.keySet()) {
      existingEntities.addAll(
          findExistingEntitiesAndLoadContext(clazz, entitiesByClass.get(clazz)));
    }
    for (Object entity : entities) {
      if (existingEntities.contains(entity)) {
        // The entity already exists in the persistence context (loaded from the DB above);
        // updateObject merges into the pre-warmed persistence context without issuing a SELECT.
        transactionInfo.get().updateObject(entity);
      } else {
        // The entity does not exist in the DB yet (either id == null or findMultiple returned
        // null). By calling "merge" while explicitly telling Hibernate that the object is
        // transient, we get a deep copy (so, not modifying the immutable original) while still
        // avoiding issuing an additional SELECT.
        transactionInfo.get().mergeTransientObject(entity);
      }
    }
  }

  @Override
  public void update(Object entity) {
    checkArgumentNotNull(entity, "entity must be specified");
    updateAll(ImmutableList.of(entity));
  }

  @Override
  public void updateAll(ImmutableCollection<?> entities) {
    checkArgumentNotNull(entities, "entities must be specified");
    assertInTransaction();
    ImmutableListMultimap<Class<?>, ?> entitiesByClass =
        Multimaps.index(entities, Object::getClass);
    // Instead of merging the entities one by one, we load the entities in one go then merge them.
    // If we go one-by-one, we execute one or two SELECT statements per entity (one to check
    // existence, one to load into the persistence context). Instead, we run one large SELECT
    // statement to check all the entities' existences. This has the extra benefit of loading all
    // the entities into the persistence context (cache) at once instead of having to load the
    // entities into the cache one by one.
    for (Class<?> clazz : entitiesByClass.keySet()) {
      ImmutableList<?> entitiesForThisClass = entitiesByClass.get(clazz);
      ImmutableList<Object> existingEntities =
          findExistingEntitiesAndLoadContext(clazz, entitiesForThisClass);
      // All entities should be present and accounted for after loading the persistence context
      if (existingEntities.size() != entitiesForThisClass.size()) {
        throw new IllegalArgumentException(
            String.format(
                "Entity/entities passed to updateAll do not already exist: %s",
                Sets.difference(
                    ImmutableSet.copyOf(entitiesForThisClass),
                    ImmutableSet.copyOf(existingEntities))));
      }
    }
    entities.forEach(transactionInfo.get()::updateObject);
  }

  @Override
  public void updateAll(ImmutableObject... entities) {
    updateAll(ImmutableList.copyOf(entities));
  }

  @Override
  public <T> boolean exists(VKey<T> key) {
    checkArgumentNotNull(key, "key must be specified");
    EntityType<?> entityType = getEntityType(key.getKind());
    ImmutableSet<EntityId> entityIds = getEntityIdsFromSqlKey(entityType, key.getKey());
    return exists(entityType.getName(), entityIds);
  }

  @Override
  public boolean exists(Object entity) {
    checkArgumentNotNull(entity, "entity must be specified");
    EntityType<?> entityType = getEntityType(entity.getClass());
    ImmutableSet<EntityId> entityIds = getEntityIdsFromEntity(entityType, entity);
    return exists(entityType.getName(), entityIds);
  }

  private boolean exists(String entityName, ImmutableSet<EntityId> entityIds) {
    assertInTransaction();
    TypedQuery<Integer> query =
        query(
                String.format("SELECT 1 FROM %s WHERE %s", entityName, getAndClause(entityIds)),
                Integer.class)
            .setMaxResults(1);
    entityIds.forEach(entityId -> query.setParameter(entityId.name, entityId.value));
    return !query.getResultList().isEmpty();
  }

  @Override
  public <T> Optional<T> loadByKeyIfPresent(VKey<T> key) {
    checkArgumentNotNull(key, "key must be specified");
    assertInTransaction();
    return Optional.ofNullable(getEntityManager().find(key.getKind(), key.getKey()))
        .map(this::detach);
  }

  @Override
  public <T> ImmutableMap<VKey<? extends T>, T> loadByKeysIfPresent(
      Iterable<? extends VKey<? extends T>> keys) {
    checkArgumentNotNull(keys, "keys must be specified");
    assertInTransaction();
    // Group keys by entity type; T may be a common superclass with keys pointing to different
    // concrete entity tables (e.g. EppResource, Domain, and Host). Session::findMultiple requires a
    // single concrete entity class per call.
    ImmutableListMultimap<Class<? extends T>, VKey<? extends T>> keysByObjectType =
        Multimaps.index(Streams.stream(keys).distinct().collect(toImmutableList()), VKey::getKind);
    ImmutableMap.Builder<VKey<? extends T>, T> builder = new ImmutableMap.Builder<>();
    for (Class<? extends T> objectClass : keysByObjectType.keySet()) {
      ImmutableList<VKey<? extends T>> singleObjectTypeKeys = keysByObjectType.get(objectClass);
      ImmutableList<Serializable> ids =
          singleObjectTypeKeys.stream().map(VKey::getKey).collect(toImmutableList());
      // Note: Hibernate batches SQL queries for us if necessary under the hood
      List<? extends T> entities =
          getEntityManager().unwrap(Session.class).findMultiple(objectClass, ids);
      // Session::findMultiple keeps the entities in the same order with null values for missing
      // keys. As a result, we can zip the keys+values as a map, ignoring null values.
      for (int i = 0; i < ids.size(); i++) {
        T entity = entities.get(i);
        if (entity != null) {
          builder.put(singleObjectTypeKeys.get(i), detach(entity));
        }
      }
    }
    return builder.build();
  }

  @Override
  public <T> ImmutableList<T> loadByEntitiesIfPresent(Iterable<T> entities) {
    checkArgumentNotNull(entities, "entities must be specified");
    assertInTransaction();
    ImmutableList<VKey<T>> keys =
        Streams.stream(entities)
            .map(this::getKeyFromEntity)
            .flatMap(Optional::stream)
            .collect(toImmutableList());
    return loadByKeysIfPresent(keys).values().asList();
  }

  @Override
  public <T> T loadByKey(VKey<T> key) {
    checkArgumentNotNull(key, "key must be specified");
    assertInTransaction();
    T result = getEntityManager().find(key.getKind(), key.getKey());
    if (result == null) {
      throw new NoSuchElementException(key.toString());
    }
    return detach(result);
  }

  @Override
  public <T> ImmutableMap<VKey<? extends T>, T> loadByKeys(
      Iterable<? extends VKey<? extends T>> keys) {
    ImmutableMap<VKey<? extends T>, T> existing = loadByKeysIfPresent(keys);
    ImmutableSet<? extends VKey<? extends T>> missingKeys =
        Streams.stream(keys).filter(k -> !existing.containsKey(k)).collect(toImmutableSet());
    if (!missingKeys.isEmpty()) {
      throw new NoSuchElementException(
          String.format(
              "Expected to find the following VKeys but they were missing: %s.", missingKeys));
    }
    return existing;
  }

  @Override
  public <T> T loadByEntity(T entity) {
    checkArgumentNotNull(entity, "entity must be specified");
    assertInTransaction();
    Optional<VKey<T>> optionalKey = getKeyFromEntity(entity);
    return loadByKey(
        optionalKey.orElseThrow(
            () -> new NoSuchElementException(String.format("No entity found %s", entity))));
  }

  @Override
  public <T> ImmutableList<T> loadByEntities(Iterable<T> entities) {
    checkArgumentNotNull(entities, "entities must be specified");
    assertInTransaction();
    ImmutableList.Builder<VKey<T>> keyBuilder = new ImmutableList.Builder<>();
    for (T entity : entities) {
      keyBuilder.add(
          getKeyFromEntity(entity)
              .orElseThrow(
                  () -> new NoSuchElementException(String.format("No entity found %s", entity))));
    }
    return loadByKeys(keyBuilder.build()).values().asList();
  }

  @Override
  public <T> ImmutableList<T> loadAllOf(Class<T> clazz) {
    return loadAllOfSorted(clazz);
  }

  @Override
  public <T> Stream<T> loadAllOfStream(Class<T> clazz) {
    return loadAllOfSortedStream(clazz);
  }

  @Override
  public <T> ImmutableList<T> loadAllOfSorted(Class<T> clazz, String... sortFields) {
    // Use getResultList() instead of getResultStream() so Hibernate hydrates all entities into
    // the PersistenceContext and BatchFetchQueue before initializing collections and detaching.
    return createLoadAllQuery(clazz, sortFields).getResultList().stream()
        .map(this::detach)
        .collect(toImmutableList());
  }

  @Override
  public <T> Stream<T> loadAllOfSortedStream(Class<T> clazz, String... sortFields) {
    return createLoadAllQuery(clazz, sortFields).getResultStream().map(this::detach);
  }

  private <T> TypedQuery<T> createLoadAllQuery(Class<T> clazz, String... sortFields) {
    checkArgumentNotNull(clazz, "clazz must be specified");
    checkArgumentNotNull(sortFields, "sortFields must not be null");
    assertInTransaction();
    StringBuilder queryString =
        new StringBuilder(String.format("FROM %s", getEntityType(clazz).getName()));
    if (sortFields.length > 0) {
      for (String field : sortFields) {
        checkArgument(
            VALID_SORT_FIELD_PATTERN.matcher(field).matches(),
            "Invalid sort field name: %s",
            field);
      }
      queryString.append(" ORDER BY ");
      queryString.append(String.join(", ", sortFields));
    }
    return getEntityManager().createQuery(queryString.toString(), clazz);
  }

  @Override
  public <T> Optional<T> loadSingleton(Class<T> clazz) {
    assertInTransaction();
    List<T> elements =
        getEntityManager()
            .createQuery(String.format("FROM %s", getEntityType(clazz).getName()), clazz)
            .setMaxResults(2)
            .getResultList();
    checkArgument(
        elements.size() <= 1,
        "Expected at most one entity of type %s, found at least two",
        clazz.getSimpleName());
    return elements.stream().findFirst().map(this::detach);
  }

  private int internalDelete(VKey<?> key) {
    checkArgumentNotNull(key, "key must be specified");
    assertInTransaction();
    EntityType<?> entityType = getEntityType(key.getKind());
    ImmutableSet<EntityId> entityIds = getEntityIdsFromSqlKey(entityType, key.getKey());
    String sql =
        String.format("DELETE FROM %s WHERE %s", entityType.getName(), getAndClause(entityIds));
    Query query = query(sql);
    entityIds.forEach(entityId -> query.setParameter(entityId.name, entityId.value));
    return query.executeUpdate();
  }

  @Override
  public void delete(VKey<?> key) {
    internalDelete(key);
  }

  @Override
  public void delete(Iterable<? extends VKey<?>> vKeys) {
    checkArgumentNotNull(vKeys, "vKeys must be specified");
    vKeys.forEach(this::internalDelete);
  }

  @Override
  public <T> T delete(T entity) {
    checkArgumentNotNull(entity, "entity must be specified");
    assertInTransaction();
    T managedEntity = entity;
    if (!getEntityManager().contains(entity)) {
      // We don't add the entity to "objectsToSave": once deleted, the object should never be
      // returned as a result of the query or lookup.
      managedEntity = getEntityManager().merge(entity);
    }
    getEntityManager().remove(managedEntity);
    return managedEntity;
  }

  @Override
  public <T> QueryComposer<T> createQueryComposer(Class<T> entity) {
    return new JpaQueryComposerImpl<>(entity);
  }

  @Override
  public <T> void assertDelete(VKey<T> key) {
    if (internalDelete(key) != 1) {
      throw new IllegalArgumentException(
          String.format("Error deleting the entity of the key: %s", key.getKey()));
    }
  }

  private <T> EntityType<T> getEntityType(Class<T> clazz) {
    return emf.getMetamodel().entity(clazz);
  }

  @SuppressWarnings("unchecked")
  private <T> Optional<VKey<T>> getKeyFromEntity(T entity) {
    checkArgumentNotNull(entity, "entity must be specified");
    // Casting to Serializable is safe according to JPA (JSR 338 sec. 2.4).
    Serializable key = (Serializable) emf.getPersistenceUnitUtil().getIdentifier(entity);
    return Optional.ofNullable(key).map(s -> (VKey<T>) VKey.create(entity.getClass(), s));
  }

  /**
   * A SQL Sequence based ID allocator that generates an ID from a monotonically increasing {@link
   * AtomicLong}
   *
   * <p>The generated IDs are project-wide unique.
   */
  private long fetchIdFromSequence() {
    return (Long)
        getEntityManager()
            .createNativeQuery("SELECT nextval('project_wide_unique_id_seq')")
            .getSingleResult();
  }

  private record EntityId(String name, Object value) {}

  private static ImmutableSet<EntityId> getEntityIdsFromEntity(
      EntityType<?> entityType, Object entity) {
    if (entityType.hasSingleIdAttribute()) {
      String idName = entityType.getId(entityType.getIdType().getJavaType()).getName();
      Object idValue = getFieldValue(entity, idName);
      return ImmutableSet.of(new EntityId(idName, idValue));
    } else {
      return getEntityIdsFromIdContainer(entityType, entity);
    }
  }

  private static ImmutableSet<EntityId> getEntityIdsFromSqlKey(
      EntityType<?> entityType, Object sqlKey) {
    if (entityType.hasSingleIdAttribute()) {
      String idName = entityType.getId(entityType.getIdType().getJavaType()).getName();
      return ImmutableSet.of(new EntityId(idName, sqlKey));
    } else {
      return getEntityIdsFromIdContainer(entityType, sqlKey);
    }
  }

  private static ImmutableSet<EntityId> getEntityIdsFromIdContainer(
      EntityType<?> entityType, Object idContainer) {
    return entityType.getIdClassAttributes().stream()
        .map(
            attribute -> {
              String idName = attribute.getName();
              // The object may use either Java getters or field names to represent the ID object.
              // Attempt the Java getter, then fall back to the field name if that fails.
              String methodName = attribute.getJavaMember().getName();
              Object idValue;
              try {
                Method method = idContainer.getClass().getDeclaredMethod(methodName);
                method.setAccessible(true);
                idValue = method.invoke(idContainer);
              } catch (NoSuchMethodException
                  | IllegalAccessException
                  | InvocationTargetException e) {
                idValue = getFieldValue(idContainer, idName);
              }
              return new EntityId(idName, idValue);
            })
        .collect(toImmutableSet());
  }

  private static String getAndClause(ImmutableSet<EntityId> entityIds) {
    return entityIds.stream()
        .map(entityId -> String.format("%s = :%s", entityId.name, entityId.name))
        .collect(joining(" AND "));
  }

  private static Object getFieldValue(Object object, String fieldName) {
    try {
      Field field = getField(object.getClass(), fieldName);
      field.setAccessible(true);
      return field.get(object);
    } catch (NoSuchFieldException | IllegalAccessException e) {
      throw new IllegalArgumentException(e);
    }
  }

  /** Gets the field definition from clazz or any superclass. */
  private static Field getField(Class<?> clazz, String fieldName) throws NoSuchFieldException {
    try {
      // Note that we have to use getDeclaredField() for this, getField() just finds public fields.
      return clazz.getDeclaredField(fieldName);
    } catch (NoSuchFieldException e) {
      Class<?> base = clazz.getSuperclass();
      if (base != null) {
        return getField(base, fieldName);
      } else {
        throw e;
      }
    }
  }

  @Nullable
  private <T> T detachIfEntity(@Nullable T object) {
    if (object == null) {
      return null;
    }

    // Check if the object is an array, if so we'll want to recurse through the elements.
    if (object.getClass().isArray()) {
      for (int i = 0; i < Array.getLength(object); ++i) {
        detachIfEntity(Array.get(object, i));
      }
      return object;
    }

    // Check to see if it is an entity (queries can return raw column values or counts, so this
    // could be String, Long, ...).
    try {
      getEntityManager().getMetamodel().entity(object.getClass());
    } catch (IllegalArgumentException e) {
      // The object is not an entity. Return without detaching.
      return object;
    }

    // At this point, object must be an entity.
    return detach(object);
  }

  /** Detach the entity, suitable for use in Optional.map(). */
  @Nullable
  private <T> T detach(@Nullable T entity) {
    if (entity != null) {

      // If the entity was previously persisted or merged, we have to throw an exception.
      if (transactionInfo.get().willSave(entity)) {
        throw new IllegalStateException("Inserted/updated object reloaded: " + entity);
      }

      getEntityManager().detach(entity);
    }
    return entity;
  }

  /**
   * Finds existing entities and pre-warms the persistence context (cache).
   *
   * <p>This first filters out entities that don't have IDs (i.e. new objects with generated IDs).
   * Then we call Session::findMultiple to find existing entities while also populating the
   * persistence context (cache). This means that later calls to merge() won't need to SELECT, as
   * the object is already loaded.
   */
  private ImmutableList<Object> findExistingEntitiesAndLoadContext(
      Class<?> clazz, ImmutableList<?> entitiesWithThisClass) {
    Session session = getEntityManager().unwrap(Session.class);
    PersistenceUnitUtil persistenceUnitUtil = emf.getPersistenceUnitUtil();
    ImmutableList.Builder<Object> entitiesWithIdsBuilder = new ImmutableList.Builder<>();
    ImmutableList.Builder<Object> idsBuilder = new ImmutableList.Builder<>();
    for (Object entity : entitiesWithThisClass) {
      Object id = persistenceUnitUtil.getIdentifier(entity);
      // Skip entities with null IDs (e.g., unpersisted @GeneratedValue entities) since they
      // cannot exist in the database yet.
      if (id != null) {
        entitiesWithIdsBuilder.add(entity);
        idsBuilder.add(id);
      }
    }
    ImmutableList<Object> entitiesWithIds = entitiesWithIdsBuilder.build();
    ImmutableList<Object> ids = idsBuilder.build();
    checkArgument(
        ids.size() == ImmutableSet.copyOf(ids).size(),
        "Multiple entities of type %s with the same ID",
        clazz.getSimpleName());
    ImmutableList.Builder<Object> existingEntitiesBuilder = new ImmutableList.Builder<>();
    if (!ids.isEmpty()) {
      // Session::findMultiple's return value includes nulls for missing entities
      List<?> loaded = session.findMultiple(clazz, ids);
      for (int i = 0; i < ids.size(); i++) {
        if (loaded.get(i) != null) {
          existingEntitiesBuilder.add(entitiesWithIds.get(i));
        }
      }
    }
    return existingEntitiesBuilder.build();
  }

  private static class TransactionInfo implements Interceptor {
    EntityManager entityManager;
    boolean inTransaction = false;
    Instant transactionTime;
    Supplier<Long> idProvider;
    @Nullable Object transientEntityToMerge;

    // The set of entity objects that have been either persisted (via insert()) or merged (via
    // put()/update()). If the entity manager returns these as a result of a find() or query
    // operation, we can not detach them -- detaching removes them from the transaction and causes
    // them to not be saved to the database -- so we throw an exception instead.
    Set<Object> objectsToSave = Collections.newSetFromMap(new IdentityHashMap<>());

    // Callbacks registered for the current transaction attempt, executed only after commit.
    ImmutableList.Builder<Runnable> afterCommitCallbacks = new ImmutableList.Builder<>();

    @Override
    public Boolean isTransient(Object entity) {
      // "null" indicates "we don't know if this is transient"
      return (entity != null && entity == transientEntityToMerge) ? Boolean.TRUE : null;
    }

    /** Start a new transaction. */
    private void start(Clock clock, Supplier<Long> idProvider) {
      checkArgumentNotNull(clock);
      inTransaction = true;
      transactionTime = clock.now();
      this.idProvider = idProvider;
    }

    private void clear() {
      idProvider = null;
      inTransaction = false;
      transactionTime = null;
      transientEntityToMerge = null;
      objectsToSave = Collections.newSetFromMap(new IdentityHashMap<>());
      afterCommitCallbacks = new ImmutableList.Builder<>();
      if (entityManager != null) {
        // Close this EntityManager just let the connection pool be able to reuse it, it doesn't
        // close the underlying database connection.
        entityManager.close();
        entityManager = null;
      }
    }

    /**
     * Merges {@code object} into the session (making a deep copy without modifying {@code object}
     * in place) and records the managed copy for internal housekeeping.
     */
    private void updateObject(Object object) {
      Object merged = entityManager.merge(object);
      objectsToSave.add(merged);
    }

    /**
     * Merges a known-transient (new) object into the session without firing a database SELECT.
     *
     * <p>Hibernate performs deep copies on objects when calling "merge" which we want in order to
     * avoid modifying the original object. However, "merge" issues an additional SELECT statement
     * unless we explicitly tell Hibernate the object is transient. By setting {@link
     * #transientEntityToMerge}, {@link #isTransient(Object)} returns {@code Boolean.TRUE} when
     * Hibernate's {@code DefaultMergeEventListener} inspects the entity, causing Hibernate to take
     * the {@code entityIsTransient} path (deep-copying the entity and scheduling an INSERT) without
     * executing a {@code SELECT} query even when the entity has a pre-assigned non-null ID.
     */
    private void mergeTransientObject(Object object) {
      transientEntityToMerge = object;
      try {
        updateObject(object);
      } finally {
        transientEntityToMerge = null;
      }
    }

    /**
     * Persists a new {@code object} directly in the session (modifying {@code object} in place) and
     * records it for internal housekeeping.
     */
    private void insertObject(Object object) {
      entityManager.persist(object);
      objectsToSave.add(object);
    }

    /** Returns true if the object has been persisted/merged and will be saved on commit. */
    private boolean willSave(Object object) {
      return objectsToSave.contains(object);
    }
  }

  /**
   * Typed query wrapper that applies a transform to all result objects.
   *
   * <p>This is used to detach objects upon load.
   */
  @VisibleForTesting
  class DetachingTypedQuery<T> implements TypedQuery<T> {

    TypedQuery<T> delegate;

    DetachingTypedQuery(TypedQuery<T> delegate) {
      this.delegate = delegate;
    }

    @Override
    public Integer getTimeout() {
      return delegate.getTimeout();
    }

    @Override
    public CacheRetrieveMode getCacheRetrieveMode() {
      return delegate.getCacheRetrieveMode();
    }

    @Override
    public CacheStoreMode getCacheStoreMode() {
      return delegate.getCacheStoreMode();
    }

    @Override
    public TypedQuery<T> setTimeout(Integer timeout) {
      delegate.setTimeout(timeout);
      return this;
    }

    @Override
    public TypedQuery<T> setCacheStoreMode(CacheStoreMode mode) {
      delegate.setCacheStoreMode(mode);
      return this;
    }

    @Override
    public TypedQuery<T> setCacheRetrieveMode(CacheRetrieveMode mode) {
      delegate.setCacheRetrieveMode(mode);
      return this;
    }

    @Override
    public T getSingleResultOrNull() {
      return detachIfEntity(delegate.getSingleResultOrNull());
    }

    @Override
    public List<T> getResultList() {
      // Delegate to getResultList() rather than getResultStream() so Hibernate can batch-fetch
      // child collections across all loaded entities before each entity is detached.
      return delegate.getResultList().stream()
          .map(JpaTransactionManagerImpl.this::detachIfEntity)
          .collect(toImmutableList());
    }

    @Override
    public Stream<T> getResultStream() {
      return delegate.getResultStream().map(JpaTransactionManagerImpl.this::detachIfEntity);
    }

    @Override
    public T getSingleResult() {
      return detachIfEntity(delegate.getSingleResult());
    }

    @Override
    public TypedQuery<T> setMaxResults(int maxResults) {
      delegate.setMaxResults(maxResults);
      return this;
    }

    @Override
    public TypedQuery<T> setFirstResult(int startPosition) {
      delegate.setFirstResult(startPosition);
      return this;
    }

    @Override
    public TypedQuery<T> setHint(String hintName, Object value) {
      delegate.setHint(hintName, value);
      return this;
    }

    @Override
    public <U> TypedQuery<T> setParameter(Parameter<U> param, U value) {
      delegate.setParameter(param, value);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(
        Parameter<Calendar> param, Calendar value, TemporalType temporalType) {
      delegate.setParameter(param, value, temporalType);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(
        Parameter<Date> param, Date value, TemporalType temporalType) {
      delegate.setParameter(param, value, temporalType);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(String name, Object value) {
      delegate.setParameter(name, value);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(String name, Calendar value, TemporalType temporalType) {
      delegate.setParameter(name, value, temporalType);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(String name, Date value, TemporalType temporalType) {
      delegate.setParameter(name, value, temporalType);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(int position, Object value) {
      delegate.setParameter(position, value);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(int position, Calendar value, TemporalType temporalType) {
      delegate.setParameter(position, value, temporalType);
      return this;
    }

    @Override
    public TypedQuery<T> setParameter(int position, Date value, TemporalType temporalType) {
      delegate.setParameter(position, value, temporalType);
      return this;
    }

    @Override
    public TypedQuery<T> setFlushMode(FlushModeType flushMode) {
      delegate.setFlushMode(flushMode);
      return this;
    }

    @Override
    public TypedQuery<T> setLockMode(LockModeType lockMode) {
      delegate.setLockMode(lockMode);
      return this;
    }

    // Query interface

    @Override
    public int executeUpdate() {
      return delegate.executeUpdate();
    }

    @Override
    public int getMaxResults() {
      return delegate.getMaxResults();
    }

    @Override
    public int getFirstResult() {
      return delegate.getFirstResult();
    }

    @Override
    public Map<String, Object> getHints() {
      return delegate.getHints();
    }

    @Override
    public Set<Parameter<?>> getParameters() {
      return delegate.getParameters();
    }

    @Override
    public Parameter<?> getParameter(String name) {
      return delegate.getParameter(name);
    }

    @Override
    public <U> Parameter<U> getParameter(String name, Class<U> type) {
      return delegate.getParameter(name, type);
    }

    @Override
    public Parameter<?> getParameter(int position) {
      return delegate.getParameter(position);
    }

    @Override
    public <U> Parameter<U> getParameter(int position, Class<U> type) {
      return delegate.getParameter(position, type);
    }

    @Override
    public boolean isBound(Parameter<?> param) {
      return delegate.isBound(param);
    }

    @Override
    public <U> U getParameterValue(Parameter<U> param) {
      return delegate.getParameterValue(param);
    }

    @Override
    public Object getParameterValue(String name) {
      return delegate.getParameterValue(name);
    }

    @Override
    public Object getParameterValue(int position) {
      return delegate.getParameterValue(position);
    }

    @Override
    public FlushModeType getFlushMode() {
      return delegate.getFlushMode();
    }

    @Override
    public LockModeType getLockMode() {
      return delegate.getLockMode();
    }

    @Override
    public <U> U unwrap(Class<U> cls) {
      return delegate.unwrap(cls);
    }
  }

  private class JpaQueryComposerImpl<T> extends QueryComposer<T> {

    private static final int DEFAULT_FETCH_SIZE = 1000;

    private int fetchSize = DEFAULT_FETCH_SIZE;

    JpaQueryComposerImpl(Class<T> entityClass) {
      super(entityClass);
    }

    private TypedQuery<T> buildQuery() {
      CriteriaQueryBuilder<T> queryBuilder =
          CriteriaQueryBuilder.create(JpaTransactionManagerImpl.this, entityClass);
      return addCriteria(queryBuilder);
    }

    private <U> TypedQuery<U> addCriteria(CriteriaQueryBuilder<U> queryBuilder) {
      for (WhereClause<?> pred : predicates) {
        pred.addToCriteriaQueryBuilder(queryBuilder);
      }

      if (orderBy != null) {
        queryBuilder.orderByAsc(orderBy);
      }

      return getEntityManager().createQuery(queryBuilder.build());
    }

    @Override
    public QueryComposer<T> withFetchSize(int fetchSize) {
      checkArgument(fetchSize >= 0, "FetchSize must not be negative");
      this.fetchSize = fetchSize;
      return this;
    }

    @Override
    public Optional<T> first() {
      List<T> results = buildQuery().setMaxResults(1).getResultList();
      return !results.isEmpty() ? Optional.of(detach(results.get(0))) : Optional.empty();
    }

    @Override
    public T getSingleResult() {
      return detach(buildQuery().getSingleResult());
    }

    @Override
    public Stream<T> stream() {
      if (fetchSize == 0) {
        logger.atWarning().log("Query result streaming is not enabled.");
      }
      TypedQuery<T> query = buildQuery();
      JpaTransactionManager.setQueryFetchSize(query, fetchSize);
      return query.getResultStream().map(JpaTransactionManagerImpl.this::detach);
    }

    @Override
    public long count() {
      CriteriaQueryBuilder<Long> queryBuilder =
          CriteriaQueryBuilder.createCount(JpaTransactionManagerImpl.this, entityClass);
      return addCriteria(queryBuilder).getSingleResult();
    }

    @Override
    public ImmutableList<T> list() {
      return buildQuery().getResultList().stream()
          .map(JpaTransactionManagerImpl.this::detach)
          .collect(toImmutableList());
    }
  }

  /**
   * Provides {@code long} values for use as {@code id} by JPA model entities in (read-only)
   * transactions in the replica database. Each id is only unique in the JVM instance.
   *
   * <p>The {@link #fetchIdFromSequence database sequence-based id allocator} cannot be used with
   * the replica because id generation is a write operation.
   */
  private static final class ReplicaDbIdService {

    private static final AtomicLong nextId = new AtomicLong(1);

    /**
     * Returns the next long value from a {@link AtomicLong}. Each id is unique in the JVM instance.
     */
    static long allocateId() {
      return nextId.getAndIncrement();
    }
  }
}
