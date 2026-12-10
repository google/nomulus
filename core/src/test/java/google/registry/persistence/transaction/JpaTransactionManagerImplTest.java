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

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_READ_COMMITTED;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_READ_UNCOMMITTED;
import static google.registry.persistence.PersistenceModule.TransactionIsolationLevel.TRANSACTION_REPEATABLE_READ;
import static google.registry.persistence.transaction.TransactionManagerFactory.replicaTm;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.assertDetachedFromEntityManager;
import static google.registry.testing.DatabaseHelper.existsInDb;
import static google.registry.testing.DatabaseHelper.loadByKey;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.DatabaseHelper.persistResources;
import static google.registry.testing.LogsSubject.assertAboutLogs;
import static google.registry.testing.TestDataHelper.fileClassPath;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.TestLogHandler;
import google.registry.config.RegistryConfig;
import google.registry.model.ImmutableObject;
import google.registry.persistence.PersistenceModule.TransactionIsolationLevel;
import google.registry.persistence.VKey;
import google.registry.persistence.transaction.JpaTestExtensions.JpaUnitTestExtension;
import google.registry.testing.DatabaseHelper;
import google.registry.testing.FakeClock;
import google.registry.util.JdkLoggerConfig;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.RollbackException;
import java.io.Serializable;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.mockito.MockedStatic;

/**
 * Unit tests for SQL only APIs defined in {@link JpaTransactionManagerImpl}. Note that the tests
 * for common APIs in {@link TransactionManager} are added in {@link TransactionManagerTest}.
 *
 * <p>TODO(b/177587763): Remove duplicate tests that covered by TransactionManagerTest by
 * refactoring the test schema.
 */
class JpaTransactionManagerImplTest {

  private final FakeClock fakeClock = new FakeClock();
  private final TestEntity theEntity = new TestEntity("theEntity", "foo");
  private final VKey<TestEntity> theEntityKey = VKey.create(TestEntity.class, "theEntity");
  private final TestCompoundIdEntity compoundIdEntity =
      new TestCompoundIdEntity("compoundIdEntity", 10, "foo");
  private final VKey<TestCompoundIdEntity> compoundIdEntityKey =
      VKey.create(TestCompoundIdEntity.class, new CompoundId("compoundIdEntity", 10));
  private final ImmutableList<TestEntity> moreEntities =
      ImmutableList.of(
          new TestEntity("entity1", "foo"),
          new TestEntity("entity2", "bar"),
          new TestEntity("entity3", "qux"));
  private final TestLogHandler logHandler = new TestLogHandler();

  @RegisterExtension
  final JpaUnitTestExtension jpaExtension =
      new JpaTestExtensions.Builder()
          .withInitScript(fileClassPath(getClass(), "test_schema.sql"))
          .withClock(fakeClock)
          .withEntityClass(
              TestEntity.class,
              TestCompoundIdEntity.class,
              TestNamedCompoundIdEntity.class,
              TestCollectionEntity.class)
          .buildUnitTestExtension();

  @BeforeEach
  void beforeEach() {
    JdkLoggerConfig.getConfig(JpaTransactionManagerImpl.class).addHandler(logHandler);
    JdkLoggerConfig.getConfig(JpaTransactionManagerImpl.class).setLevel(Level.FINE);
  }

  @AfterEach
  void afterEach() {
    JdkLoggerConfig.getConfig(JpaTransactionManagerImpl.class).removeHandler(logHandler);
    JdkLoggerConfig.getConfig(JpaTransactionManagerImpl.class).setLevel(null);
  }

  @Test
  void transact_replica_logsAtFine() {
    replicaTm().transact(() -> {});
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(Level.FINE, "Using read-only SQL replica");
    assertAboutLogs().that(logHandler).hasNoLogsAtLevel(Level.INFO);
  }

  @Test
  void transact_overrideIsolationLevel_logsAtFine() {
    TransactionIsolationLevel defaultLevel = tm().getDefaultTransactionIsolationLevel();
    tm().transact(TRANSACTION_READ_UNCOMMITTED, () -> {});
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(
            Level.FINE,
            String.format(
                "Overriding transaction isolation level from %s to %s",
                defaultLevel, TRANSACTION_READ_UNCOMMITTED));
    assertAboutLogs().that(logHandler).hasNoLogsAtLevel(Level.INFO);
  }

  @Test
  void transact_success() {
    assertPersonEmpty();
    assertCompanyEmpty();
    tm().transact(
            () -> {
              insertPerson(10);
              insertCompany("Foo");
              insertCompany("Bar");
              assertTransactionIsolationLevel(tm().getDefaultTransactionIsolationLevel());
            });
    assertPersonCount(1);
    assertPersonExist(10);
    assertCompanyCount(2);
    assertCompanyExist("Foo");
    assertCompanyExist("Bar");
  }

  @Test
  void transact_replica_failureOnWrite() {
    assertPersonEmpty();
    assertCompanyEmpty();
    DatabaseException thrown =
        assertThrows(
            DatabaseException.class,
            () ->
                replicaTm()
                    .transact(
                        () -> {
                          insertPerson(10);
                        }));
    assertThat(thrown)
        .hasMessageThat()
        .contains("cannot execute INSERT in a read-only transaction");
  }

  @Test
  void transact_replica_successOnRead() {
    assertPersonEmpty();
    assertCompanyEmpty();
    tm().transact(
            () -> {
              insertPerson(10);
            });
    replicaTm()
        .transact(
            () -> {
              EntityManager em = replicaTm().getEntityManager();
              Integer maybeAge =
                  (Integer)
                      em.createNativeQuery("SELECT age FROM Person WHERE age = 10")
                          .getSingleResult();
              assertThat(maybeAge).isEqualTo(10);
            });
  }

  @Test
  void transact_setIsolationLevel() {
    // If not specified, run at the default isolation level.
    tm().transact(
            null,
            () -> assertTransactionIsolationLevel(tm().getDefaultTransactionIsolationLevel()));
    tm().transact(
            TRANSACTION_READ_UNCOMMITTED,
            () -> assertTransactionIsolationLevel(TRANSACTION_READ_UNCOMMITTED));
    // Make sure that we can start a new transaction on the same thread at a different level.
    tm().transact(
            TRANSACTION_REPEATABLE_READ,
            () -> assertTransactionIsolationLevel(TRANSACTION_REPEATABLE_READ));
  }

  @Test
  void transact_nestedTransactions_disabled() {
    try (MockedStatic<RegistryConfig> config = mockStatic(RegistryConfig.class)) {
      config.when(RegistryConfig::getHibernateAllowNestedTransactions).thenReturn(false);
      // transact() not allowed in nested transactions.
      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () ->
                  tm().transact(
                          () -> {
                            assertTransactionIsolationLevel(
                                tm().getDefaultTransactionIsolationLevel());
                            tm().transact(() -> null);
                          }));
      assertThat(thrown).hasMessageThat().contains("Nested transaction detected");
      // reTransact() allowed in nested transactions.
      tm().transact(
              () -> {
                assertTransactionIsolationLevel(tm().getDefaultTransactionIsolationLevel());
                tm().reTransact(
                        () ->
                            assertTransactionIsolationLevel(
                                tm().getDefaultTransactionIsolationLevel()));
              });
      // reTransact() respects enclosing transaction's isolation level.
      tm().transact(
              TRANSACTION_READ_UNCOMMITTED,
              () -> {
                assertTransactionIsolationLevel(TRANSACTION_READ_UNCOMMITTED);
                tm().reTransact(
                        () -> assertTransactionIsolationLevel(TRANSACTION_READ_UNCOMMITTED));
              });
    }
  }

  @Test
  void transact_nestedTransactions_enabled() {
    try (MockedStatic<RegistryConfig> config = mockStatic(RegistryConfig.class)) {
      config.when(RegistryConfig::getHibernateAllowNestedTransactions).thenReturn(true);
      // transact() allowed in nested transactions.
      tm().transact(
              () -> {
                assertTransactionIsolationLevel(tm().getDefaultTransactionIsolationLevel());
                tm().reTransact(
                        () ->
                            assertTransactionIsolationLevel(
                                tm().getDefaultTransactionIsolationLevel()));
              });
      // transact() not allowed in nested transactions if isolation level is specified.
      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () ->
                  tm().transact(
                          () -> {
                            assertTransactionIsolationLevel(
                                tm().getDefaultTransactionIsolationLevel());
                            tm().transact(TRANSACTION_READ_COMMITTED, () -> null);
                          }));
      assertThat(thrown).hasMessageThat().contains("cannot be specified");
      // reTransact() allowed in nested transactions.
      tm().transact(
              () -> {
                assertTransactionIsolationLevel(tm().getDefaultTransactionIsolationLevel());
                tm().reTransact(
                        () ->
                            assertTransactionIsolationLevel(
                                tm().getDefaultTransactionIsolationLevel()));
              });
      // reTransact() respects enclosing transaction's isolation level.
      tm().transact(
              TRANSACTION_READ_UNCOMMITTED,
              () -> {
                assertTransactionIsolationLevel(TRANSACTION_READ_UNCOMMITTED);
                tm().reTransact(
                        () -> assertTransactionIsolationLevel(TRANSACTION_READ_UNCOMMITTED));
              });
    }
  }

  @Test
  void transact_hasNoEffectWithPartialSuccess() {
    assertPersonEmpty();
    assertCompanyEmpty();
    assertThrows(
        RuntimeException.class,
        () ->
            tm().transact(
                    () -> {
                      insertPerson(10);
                      insertCompany("Foo");
                      throw new RuntimeException();
                    }));
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(
            Level.WARNING, "Error during transaction; transaction rolled back.");
    assertPersonEmpty();
    assertCompanyEmpty();
  }

  @Test
  void transact_reusesExistingTransaction() {
    assertPersonEmpty();
    assertCompanyEmpty();
    tm().transact(
            () ->
                tm().transact(
                        () -> {
                          insertPerson(10);
                          insertCompany("Foo");
                          insertCompany("Bar");
                        }));
    assertPersonCount(1);
    assertPersonExist(10);
    assertCompanyCount(2);
    assertCompanyExist("Foo");
    assertCompanyExist("Bar");
  }

  @Test
  void insert_succeeds() {
    assertThat(existsInDb(theEntity)).isFalse();
    tm().transact(() -> tm().insert(theEntity));
    assertThat(existsInDb(theEntity)).isTrue();
    assertThat(loadByKey(theEntityKey)).isEqualTo(theEntity);
  }

  @Test
  void transact_retriesOptimisticLockExceptions() {
    JpaTransactionManager spyJpaTm = spy(tm());
    doThrow(OptimisticLockException.class).when(spyJpaTm).delete(any(VKey.class));
    spyJpaTm.transact(() -> spyJpaTm.insert(theEntity));
    assertThrows(
        OptimisticLockException.class,
        () -> spyJpaTm.transact(() -> spyJpaTm.delete(theEntityKey)));
    verify(spyJpaTm, times(6)).delete(theEntityKey);
    assertThrows(
        OptimisticLockException.class,
        () -> spyJpaTm.transact(() -> spyJpaTm.delete(theEntityKey)));
    verify(spyJpaTm, times(12)).delete(theEntityKey);
  }

  @Test
  void transactNoRetry_nested() {
    JpaTransactionManagerImpl tm = (JpaTransactionManagerImpl) tm();
    // Calling transactNoRetry() without an isolation level override inside a transaction is fine.
    tm.transact(
        () -> {
          tm.transactNoRetry(
              null,
              () -> {
                assertTransactionIsolationLevel(tm.getDefaultTransactionIsolationLevel());
                return null;
              });
        });
    // Calling transactNoRetry() with an isolation level override inside a transaction is not
    // allowed.
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () -> tm.transact(() -> tm.transactNoRetry(TRANSACTION_READ_UNCOMMITTED, () -> null)));
    assertThat(thrown).hasMessageThat().contains("cannot be specified");
  }

  @Test
  void transactNoRetry_doesNotRetryOptimisticLockException() {
    JpaTransactionManagerImpl spyJpaTm = spy((JpaTransactionManagerImpl) tm());
    doThrow(OptimisticLockException.class).when(spyJpaTm).delete(any(VKey.class));
    spyJpaTm.transactNoRetry(
        null,
        () -> {
          spyJpaTm.insert(theEntity);
          return null;
        });
    Executable transaction =
        () ->
            spyJpaTm.transactNoRetry(
                null,
                () -> {
                  spyJpaTm.delete(theEntityKey);
                  return null;
                });
    assertThrows(OptimisticLockException.class, transaction);
    verify(spyJpaTm, times(1)).delete(theEntityKey);
    assertThrows(OptimisticLockException.class, transaction);
    verify(spyJpaTm, times(2)).delete(theEntityKey);
  }

  @Test
  void transact_retriesNestedOptimisticLockExceptions() {
    JpaTransactionManager spyJpaTm = spy(tm());
    doThrow(new RuntimeException(new OptimisticLockException()))
        .when(spyJpaTm)
        .delete(any(VKey.class));
    spyJpaTm.transact(() -> spyJpaTm.insert(theEntity));
    assertThrows(
        RuntimeException.class, () -> spyJpaTm.transact(() -> spyJpaTm.delete(theEntityKey)));
    verify(spyJpaTm, times(6)).delete(theEntityKey);
    assertThrows(
        RuntimeException.class, () -> spyJpaTm.transact(() -> spyJpaTm.delete(theEntityKey)));
    verify(spyJpaTm, times(12)).delete(theEntityKey);
  }

  @Test
  void insert_throwsExceptionIfEntityExists() {
    assertThat(existsInDb(theEntity)).isFalse();
    tm().transact(() -> tm().insert(theEntity));
    assertThat(existsInDb(theEntity)).isTrue();
    assertThat(loadByKey(theEntityKey)).isEqualTo(theEntity);
    assertThat(
            assertThrows(
                    PersistenceException.class, () -> tm().transact(() -> tm().insert(theEntity)))
                .getCause())
        .isInstanceOf(RollbackException.class);
  }

  @Test
  void createCompoundIdEntity_succeeds() {
    assertThat(tm().transact(() -> tm().exists(compoundIdEntity))).isFalse();
    tm().transact(() -> tm().insert(compoundIdEntity));
    assertThat(tm().transact(() -> tm().exists(compoundIdEntity))).isTrue();
    assertThat(tm().transact(() -> tm().loadByKey(compoundIdEntityKey)))
        .isEqualTo(compoundIdEntity);
  }

  @Test
  void createNamedCompoundIdEntity_succeeds() {
    // Compound IDs should also work even if the field names don't match up exactly
    TestNamedCompoundIdEntity entity = new TestNamedCompoundIdEntity("foo", 1);
    tm().transact(() -> tm().insert(entity));
    assertThat(existsInDb(entity)).isTrue();
    assertThat(
            loadByKey(VKey.create(TestNamedCompoundIdEntity.class, new NamedCompoundId("foo", 1))))
        .isEqualTo(entity);
  }

  @Test
  void saveAllNew_succeeds() {
    moreEntities.forEach(entity -> assertThat(tm().transact(() -> tm().exists(entity))).isFalse());
    persistResources(moreEntities);
    moreEntities.forEach(entity -> assertThat(tm().transact(() -> tm().exists(entity))).isTrue());
    assertThat(tm().transact(() -> tm().loadAllOf(TestEntity.class)))
        .containsExactlyElementsIn(moreEntities);
  }

  @Test
  void loadAllOfSorted() {
    TestEntity entityB = new TestEntity("b_entity", "gamma");
    TestEntity entityC = new TestEntity("c_entity", "alpha");
    TestEntity entityA = new TestEntity("a_entity", "beta");
    persistResources(ImmutableList.of(entityB, entityC, entityA));

    assertThat(tm().transact(() -> tm().loadAllOfSorted(TestEntity.class, "name")))
        .containsExactly(entityA, entityB, entityC)
        .inOrder();

    assertThat(tm().transact(() -> tm().loadAllOfSorted(TestEntity.class, "data")))
        .containsExactly(entityC, entityA, entityB)
        .inOrder();

    assertThat(tm().transact(() -> tm().loadAllOfSorted(TestEntity.class, "data", "name")))
        .containsExactly(entityC, entityA, entityB)
        .inOrder();
  }

  @Test
  void loadAllOfSorted_invalidFieldName_throwsException() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                tm().transact(
                        () ->
                            tm().loadAllOfSorted(
                                    TestEntity.class, "name; DROP TABLE TestEntity;")));
    assertThat(thrown).hasMessageThat().contains("Invalid sort field name");
  }

  @Test
  void saveAllNew_rollsBackWhenFailure() {
    moreEntities.forEach(entity -> assertThat(tm().transact(() -> tm().exists(entity))).isFalse());
    persistResource(moreEntities.get(0));
    assertThat(
            assertThrows(
                    PersistenceException.class,
                    () -> tm().transact(() -> tm().insertAll(moreEntities)))
                .getCause())
        .isInstanceOf(RollbackException.class);
    assertThat(tm().transact(() -> tm().exists(moreEntities.get(0)))).isTrue();
    assertThat(tm().transact(() -> tm().exists(moreEntities.get(1)))).isFalse();
    assertThat(tm().transact(() -> tm().exists(moreEntities.get(2)))).isFalse();
  }

  @Test
  void put_persistsNewEntity() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    tm().transact(() -> tm().put(theEntity));
    assertThat(tm().transact(() -> tm().exists(theEntity))).isTrue();
    assertThat(tm().transact(() -> tm().loadByKey(theEntityKey))).isEqualTo(theEntity);
  }

  @Test
  void put_updatesExistingEntity() {
    persistResource(theEntity);
    TestEntity persisted = tm().transact(() -> tm().loadByKey(theEntityKey));
    assertThat(persisted.data).isEqualTo("foo");
    theEntity.data = "bar";
    tm().transact(() -> tm().put(theEntity));
    persisted = tm().transact(() -> tm().loadByKey(theEntityKey));
    assertThat(persisted.data).isEqualTo("bar");
  }

  @Test
  void putAll_succeeds() {
    moreEntities.forEach(entity -> assertThat(tm().transact(() -> tm().exists(entity))).isFalse());
    tm().transact(() -> tm().putAll(moreEntities));
    moreEntities.forEach(entity -> assertThat(tm().transact(() -> tm().exists(entity))).isTrue());
    assertThat(tm().transact(() -> tm().loadAllOf(TestEntity.class)))
        .containsExactlyElementsIn(moreEntities);
  }

  @Test
  void putAll_mixedEntityTypes_succeeds() {
    persistResource(theEntity);
    TestEntity updatedTheEntity = new TestEntity("theEntity", "foo_updated");
    TestEntity newEntity = new TestEntity("newEntity", "new_data");
    tm().transact(
            () -> tm().putAll(ImmutableList.of(updatedTheEntity, compoundIdEntity, newEntity)));
    assertThat(tm().transact(() -> tm().loadByKey(theEntityKey))).isEqualTo(updatedTheEntity);
    assertThat(tm().transact(() -> tm().loadByKey(compoundIdEntityKey)))
        .isEqualTo(compoundIdEntity);
    assertThat(tm().transact(() -> tm().loadByKey(VKey.create(TestEntity.class, "newEntity"))))
        .isEqualTo(newEntity);
  }

  @Test
  void putAll_varargs_succeeds() {
    persistResource(theEntity);
    TestEntity updatedTheEntity = new TestEntity("theEntity", "foo_updated");
    tm().transact(() -> tm().putAll(updatedTheEntity, compoundIdEntity));
    assertThat(tm().transact(() -> tm().loadByKey(theEntityKey))).isEqualTo(updatedTheEntity);
    assertThat(tm().transact(() -> tm().loadByKey(compoundIdEntityKey)))
        .isEqualTo(compoundIdEntity);
  }

  @Test
  void putAll_duplicateIds_throws() {
    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    tm().transact(
                            () ->
                                tm().putAll(
                                        new TestEntity("entity1", "foo"),
                                        new TestEntity("entity1", "bar")))))
        .hasMessageThat()
        .contains("Multiple entities of type TestEntity with the same ID");
  }

  @Test
  void putAll_deepCopiesNewEntitiesWithoutExtraSelects() {
    persistResource(theEntity);
    TestEntity updatedTheEntity = new TestEntity("theEntity", "foo_updated");
    TestEntity newEntity1 = new TestEntity("newEntity1", "data1");
    TestEntity newEntity2 = new TestEntity("newEntity2", "data2");
    tm().transact(
            () -> {
              Statistics stats =
                  tm().getEntityManager()
                      .getEntityManagerFactory()
                      .unwrap(SessionFactory.class)
                      .getStatistics();
              stats.setStatisticsEnabled(true);
              stats.clear();
              tm().putAll(updatedTheEntity, newEntity1, newEntity2);
              // Only 1 SQL statement (the single batched findMultiple SELECT) should have been
              // prepared so far; merging newEntity1 and newEntity2 must not trigger extra SELECTs.
              assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
              assertThat(tm().getEntityManager().contains(updatedTheEntity)).isFalse();
              assertThat(tm().getEntityManager().contains(newEntity1)).isFalse();
              assertThat(tm().getEntityManager().contains(newEntity2)).isFalse();
              newEntity1.data = "mutated_in_memory";
            });
    assertThat(tm().transact(() -> tm().loadByKey(theEntityKey))).isEqualTo(updatedTheEntity);
    assertThat(tm().transact(() -> tm().loadByKey(VKey.create(TestEntity.class, "newEntity1"))))
        .isEqualTo(new TestEntity("newEntity1", "data1"));
    assertThat(tm().transact(() -> tm().loadByKey(VKey.create(TestEntity.class, "newEntity2"))))
        .isEqualTo(new TestEntity("newEntity2", "data2"));
  }

  @Test
  void update_succeeds() {
    persistResource(theEntity);
    TestEntity persisted =
        tm().transact(() -> tm().loadByKey(VKey.create(TestEntity.class, "theEntity")));
    assertThat(persisted.data).isEqualTo("foo");
    theEntity.data = "bar";
    tm().transact(() -> tm().update(theEntity));
    persisted = tm().transact(() -> tm().loadByKey(theEntityKey));
    assertThat(persisted.data).isEqualTo("bar");
  }

  @Test
  void updateCompoundIdEntity_succeeds() {
    persistResource(compoundIdEntity);
    TestCompoundIdEntity persisted = tm().transact(() -> tm().loadByKey(compoundIdEntityKey));
    assertThat(persisted.data).isEqualTo("foo");
    compoundIdEntity.data = "bar";
    tm().transact(() -> tm().update(compoundIdEntity));
    persisted = tm().transact(() -> tm().loadByKey(compoundIdEntityKey));
    assertThat(persisted.data).isEqualTo("bar");
  }

  @Test
  void update_throwsExceptionWhenEntityDoesNotExist() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    assertThrows(IllegalArgumentException.class, () -> tm().transact(() -> tm().update(theEntity)));
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
  }

  @Test
  void updateAll_succeeds() {
    persistResources(moreEntities);
    ImmutableList<TestEntity> updated =
        ImmutableList.of(
            new TestEntity("entity1", "foo_updated"),
            new TestEntity("entity2", "bar_updated"),
            new TestEntity("entity3", "qux_updated"));
    tm().transact(
            () -> {
              Statistics stats =
                  tm().getEntityManager()
                      .getEntityManagerFactory()
                      .unwrap(SessionFactory.class)
                      .getStatistics();
              stats.setStatisticsEnabled(true);
              stats.clear();
              tm().updateAll(updated);
              // Only 1 SQL statement (the single batched findMultiple SELECT) should have been
              // prepared before flush; merging the entities into the pre-warmed persistence context
              // must not trigger extra per-entity SELECTs.
              assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
            });
    assertThat(tm().transact(() -> tm().loadAllOf(TestEntity.class)))
        .containsExactlyElementsIn(updated);
  }

  @Test
  void updateAll_mixedEntityTypes_succeeds() {
    persistResource(theEntity);
    persistResource(compoundIdEntity);
    TestEntity updatedTheEntity = new TestEntity("theEntity", "foo_updated");
    TestCompoundIdEntity updatedCompoundEntity =
        new TestCompoundIdEntity("compoundIdEntity", 10, "bar_updated");
    tm().transact(() -> tm().updateAll(updatedTheEntity, updatedCompoundEntity));
    assertThat(tm().transact(() -> tm().loadByKey(theEntityKey))).isEqualTo(updatedTheEntity);
    assertThat(tm().transact(() -> tm().loadByKey(compoundIdEntityKey)))
        .isEqualTo(updatedCompoundEntity);
  }

  @Test
  void updateAll_duplicateIds_throws() {
    persistResource(theEntity);
    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    tm().transact(
                            () ->
                                tm().updateAll(
                                        new TestEntity("theEntity", "foo_updated"),
                                        new TestEntity("theEntity", "bar_updated")))))
        .hasMessageThat()
        .contains("Multiple entities of type TestEntity with the same ID");
  }

  @Test
  void updateAll_rollsBackWhenFailure() {
    persistResources(moreEntities);
    ImmutableList<TestEntity> updated =
        ImmutableList.of(
            new TestEntity("entity1", "foo_updated"),
            new TestEntity("entity2", "bar_updated"),
            new TestEntity("entity3", "qux_updated"),
            theEntity);
    assertThrows(
        IllegalArgumentException.class, () -> tm().transact(() -> tm().updateAll(updated)));
    assertThat(tm().transact(() -> tm().loadAllOf(TestEntity.class)))
        .containsExactlyElementsIn(moreEntities);
  }

  @Test
  void load_succeeds() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    persistResource(theEntity);
    TestEntity persisted =
        tm().transact(() -> assertDetachedFromEntityManager(tm().loadByKey(theEntityKey)));
    assertThat(persisted.name).isEqualTo("theEntity");
    assertThat(persisted.data).isEqualTo("foo");
  }

  @Test
  void load_throwsOnMissingElement() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    assertThrows(
        NoSuchElementException.class, () -> tm().transact(() -> tm().loadByKey(theEntityKey)));
  }

  @Test
  void loadByEntity_succeeds() {
    persistResource(theEntity);
    TestEntity persisted =
        tm().transact(() -> assertDetachedFromEntityManager(tm().loadByEntity(theEntity)));
    assertThat(persisted.name).isEqualTo("theEntity");
    assertThat(persisted.data).isEqualTo("foo");
  }

  @Test
  void maybeLoad_succeeds() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    persistResource(theEntity);
    TestEntity persisted =
        tm().transact(
                () -> assertDetachedFromEntityManager(tm().loadByKeyIfPresent(theEntityKey).get()));
    assertThat(persisted.name).isEqualTo("theEntity");
    assertThat(persisted.data).isEqualTo("foo");
  }

  @Test
  void maybeLoad_nonExistentObject() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    assertThat(tm().transact(() -> tm().loadByKeyIfPresent(theEntityKey)).isPresent()).isFalse();
  }

  @Test
  void loadCompoundIdEntity_succeeds() {
    assertThat(tm().transact(() -> tm().exists(compoundIdEntity))).isFalse();
    persistResource(compoundIdEntity);
    TestCompoundIdEntity persisted =
        tm().transact(() -> assertDetachedFromEntityManager(tm().loadByKey(compoundIdEntityKey)));
    assertThat(persisted.name).isEqualTo("compoundIdEntity");
    assertThat(persisted.age).isEqualTo(10);
    assertThat(persisted.data).isEqualTo("foo");
  }

  @Test
  void loadByKeysIfPresent() {
    persistResource(theEntity);
    tm().transact(
            () -> {
              ImmutableMap<VKey<? extends TestEntity>, TestEntity> results =
                  tm().loadByKeysIfPresent(
                          ImmutableList.of(
                              theEntityKey, VKey.create(TestEntity.class, "does-not-exist")));

              assertThat(results).containsExactly(theEntityKey, theEntity);
              assertDetachedFromEntityManager(results.get(theEntityKey));
            });
  }

  @Test
  void loadByKeysIfPresent_mixedEntityTypes_succeeds() {
    persistResource(theEntity);
    persistResource(compoundIdEntity);
    tm().transact(
            () -> {
              ImmutableMap<VKey<? extends ImmutableObject>, ImmutableObject> results =
                  tm().loadByKeysIfPresent(
                          ImmutableList.of(
                              theEntityKey,
                              compoundIdEntityKey,
                              VKey.create(TestEntity.class, "does-not-exist")));

              assertThat(results)
                  .containsExactly(theEntityKey, theEntity, compoundIdEntityKey, compoundIdEntity);
              assertDetachedFromEntityManager(results.get(theEntityKey));
              assertDetachedFromEntityManager(results.get(compoundIdEntityKey));
            });
  }

  @Test
  void loadByKeys_succeeds() {
    persistResource(theEntity);
    persistResource(compoundIdEntity);
    tm().transact(
            () -> {
              ImmutableMap<VKey<? extends ImmutableObject>, ImmutableObject> results =
                  tm().loadByKeys(ImmutableList.of(theEntityKey, compoundIdEntityKey));
              assertThat(results)
                  .containsExactly(theEntityKey, theEntity, compoundIdEntityKey, compoundIdEntity);
              assertDetachedFromEntityManager(results.get(theEntityKey));
              assertDetachedFromEntityManager(results.get(compoundIdEntityKey));
            });
  }

  @Test
  void loadByKeys_missingKey_throws() {
    persistResource(theEntity);
    assertThat(
            assertThrows(
                NoSuchElementException.class,
                () ->
                    tm().transact(
                            () ->
                                tm().loadByKeys(
                                        ImmutableList.of(
                                            theEntityKey,
                                            VKey.create(TestEntity.class, "does-not-exist"))))))
        .hasMessageThat()
        .contains("does-not-exist");
  }

  @Test
  void loadByEntitiesIfPresent_succeeds() {
    persistResource(theEntity);
    persistResource(compoundIdEntity);
    tm().transact(
            () -> {
              ImmutableList<ImmutableObject> results =
                  tm().loadByEntitiesIfPresent(
                          ImmutableList.of(
                              theEntity,
                              compoundIdEntity,
                              new TestEntity("does-not-exist", "bar")));
              assertThat(results).containsExactly(theEntity, compoundIdEntity);
              results.forEach(DatabaseHelper::assertDetachedFromEntityManager);
            });
  }

  @Test
  void loadByEntities_succeeds() {
    persistResource(theEntity);
    persistResource(compoundIdEntity);
    tm().transact(
            () -> {
              ImmutableList<ImmutableObject> results =
                  tm().loadByEntities(ImmutableList.of(theEntity, compoundIdEntity));
              assertThat(results).containsExactly(theEntity, compoundIdEntity);
              results.forEach(DatabaseHelper::assertDetachedFromEntityManager);
            });
  }

  @Test
  void loadByEntities_missingEntity_throws() {
    persistResource(theEntity);
    assertThat(
            assertThrows(
                NoSuchElementException.class,
                () ->
                    tm().transact(
                            () ->
                                tm().loadByEntities(
                                        ImmutableList.of(
                                            theEntity, new TestEntity("does-not-exist", "bar"))))))
        .hasMessageThat()
        .contains("does-not-exist");
  }

  @Test
  void loadAll_succeeds() {
    persistResources(moreEntities);
    ImmutableList<TestEntity> persisted =
        tm().transact(
                () ->
                    tm().loadAllOf(TestEntity.class).stream()
                        .map(DatabaseHelper::assertDetachedFromEntityManager)
                        .collect(toImmutableList()));
    assertThat(persisted).containsExactlyElementsIn(moreEntities);
  }

  @Test
  void loadSingleton_detaches() {
    persistResource(theEntity);
    tm().transact(
            () ->
                assertThat(
                    tm().getEntityManager().contains(tm().loadSingleton(TestEntity.class).get())))
        .isFalse();
  }

  @Test
  void delete_succeeds() {
    persistResource(theEntity);
    assertThat(tm().transact(() -> tm().exists(theEntity))).isTrue();
    tm().transact(() -> tm().delete(theEntityKey));
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
  }

  @Test
  void delete_returnsZeroWhenNoEntity() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    tm().transact(() -> tm().delete(theEntityKey));
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
  }

  @Test
  void deleteCompoundIdEntity_succeeds() {
    persistResource(compoundIdEntity);
    assertThat(tm().transact(() -> tm().exists(compoundIdEntity))).isTrue();
    tm().transact(() -> tm().delete(compoundIdEntityKey));
    assertThat(tm().transact(() -> tm().exists(compoundIdEntity))).isFalse();
  }

  @Test
  void assertDelete_throwsExceptionWhenEntityNotDeleted() {
    assertThat(tm().transact(() -> tm().exists(theEntity))).isFalse();
    assertThrows(
        IllegalArgumentException.class, () -> tm().transact(() -> tm().assertDelete(theEntityKey)));
  }

  @Test
  void loadAfterInsert_fails() {
    assertThat(
            assertThrows(
                IllegalStateException.class,
                () ->
                    tm().transact(
                            () -> {
                              tm().insert(theEntity);
                              tm().loadByKey(theEntityKey);
                            })))
        .hasMessageThat()
        .contains("Inserted/updated object reloaded: ");
  }

  @Test
  void loadAfterUpdate_fails() {
    persistResource(theEntity);
    assertThat(
            assertThrows(
                IllegalStateException.class,
                () ->
                    tm().transact(
                            () -> {
                              tm().update(theEntity);
                              tm().loadByKey(theEntityKey);
                            })))
        .hasMessageThat()
        .contains("Inserted/updated object reloaded: ");
  }

  @Test
  void cqQuery_detaches() {
    persistResources(moreEntities);
    tm().transact(
            () ->
                assertThat(
                        tm().getEntityManager()
                            .contains(
                                tm().criteriaQuery(
                                        CriteriaQueryBuilder.create(TestEntity.class)
                                            .where(
                                                "name",
                                                tm().getEntityManager().getCriteriaBuilder()::equal,
                                                "entity1")
                                            .build())
                                    .getSingleResult()))
                    .isFalse());
  }

  @Test
  void loadAfterPut_fails() {
    assertThat(
            assertThrows(
                IllegalStateException.class,
                () ->
                    tm().transact(
                            () -> {
                              tm().put(theEntity);
                              tm().loadByKey(theEntityKey);
                            })))
        .hasMessageThat()
        .contains("Inserted/updated object reloaded: ");
  }

  @Test
  void query_detachesResults() {
    persistResources(moreEntities);
    tm().transact(
            () ->
                tm().query("FROM TestEntity", TestEntity.class)
                    .getResultList()
                    .forEach(e -> assertThat(tm().getEntityManager().contains(e)).isFalse()));
    tm().transact(
            () ->
                tm().query("FROM TestEntity", TestEntity.class)
                    .getResultStream()
                    .forEach(e -> assertThat(tm().getEntityManager().contains(e)).isFalse()));

    tm().transact(
            () ->
                assertThat(
                        tm().getEntityManager()
                            .contains(
                                tm().query(
                                        "FROM TestEntity WHERE name = 'entity1'", TestEntity.class)
                                    .getSingleResult()))
                    .isFalse());
    tm().transact(
            () -> {
              TestEntity result =
                  tm().query("FROM TestEntity WHERE name = 'entity1'", TestEntity.class)
                      .getSingleResultOrNull();
              assertThat(result).isEqualTo(moreEntities.get(0));
              assertThat(tm().getEntityManager().contains(result)).isFalse();
              assertThat(
                      tm().query("FROM TestEntity WHERE name = 'nonexistent'", TestEntity.class)
                          .getSingleResultOrNull())
                  .isNull();
            });
  }

  @Test
  void queryAndLoadAllOf_batchFetchEagerCollections() {
    ImmutableList<TestCollectionEntity> entities =
        ImmutableList.of(
            new TestCollectionEntity("c1", ImmutableSet.of("a", "b")),
            new TestCollectionEntity("c2", ImmutableSet.of("c")),
            new TestCollectionEntity("c3", ImmutableSet.of("d", "e")));
    persistResources(entities);

    for (Supplier<List<TestCollectionEntity>> querySupplier :
        ImmutableList.<Supplier<List<TestCollectionEntity>>>of(
            () ->
                tm().query("FROM TestCollectionEntity ORDER BY name", TestCollectionEntity.class)
                    .getResultList(),
            () -> tm().loadAllOfSorted(TestCollectionEntity.class, "name"))) {
      tm().transact(
              () -> {
                Statistics stats =
                    tm().getEntityManager()
                        .getEntityManagerFactory()
                        .unwrap(SessionFactory.class)
                        .getStatistics();
                stats.setStatisticsEnabled(true);
                stats.clear();

                List<TestCollectionEntity> loaded = querySupplier.get();
                // 1 query for TestCollectionEntity + 1 batched query for all 3 eager collections.
                assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
                loaded.forEach(DatabaseHelper::assertDetachedFromEntityManager);
                assertThat(loaded).containsExactlyElementsIn(entities).inOrder();
              });
    }
  }

  @Test
  void innerTransactions_noRetry() {
    JpaTransactionManager spyJpaTm = spy(tm());
    doThrow(OptimisticLockException.class).when(spyJpaTm).delete(any(VKey.class));
    spyJpaTm.transact(() -> spyJpaTm.insert(theEntity));

    assertThrows(
        OptimisticLockException.class,
        () ->
            spyJpaTm.transact(
                () -> {
                  spyJpaTm.exists(theEntity);
                  spyJpaTm.delete(theEntityKey);
                }));

    verify(spyJpaTm, times(6)).exists(theEntity);
    verify(spyJpaTm, times(6)).delete(theEntityKey);
  }

  @Test
  void afterCommit_runsAfterCommitAndOutsideTransaction() {
    ImmutableList.Builder<String> events = new ImmutableList.Builder<>();
    String result =
        tm().transact(
                () -> {
                  insertPerson(42);
                  tm().afterCommit(
                          () -> {
                            assertThat(tm().inTransaction()).isFalse();
                            assertPersonExist(42);
                            events.add("first");
                          });
                  tm().afterCommit(() -> events.add("second"));
                  events.add("in-tx");
                  return "committed";
                });
    assertThat(result).isEqualTo("committed");
    assertThat(events.build()).containsExactly("in-tx", "first", "second").inOrder();
  }

  @Test
  void afterCommit_outsideTransaction_throwsIllegalStateException() {
    assertThrows(IllegalStateException.class, () -> tm().afterCommit(() -> {}));
  }

  @Test
  void afterCommit_nullCallback_outsideTransaction_throwsIllegalArgumentException() {
    assertThrows(IllegalArgumentException.class, () -> tm().afterCommit(null));
  }

  @Test
  void afterCommit_nullCallback_insideTransaction_throwsIllegalArgumentException() {
    assertThrows(IllegalArgumentException.class, () -> tm().transact(() -> tm().afterCommit(null)));
  }

  @Test
  void afterCommit_notRunOnRollback() {
    AtomicBoolean ran = new AtomicBoolean(false);
    assertThrows(
        RuntimeException.class,
        () ->
            tm().transact(
                    () -> {
                      insertPerson(42);
                      tm().afterCommit(() -> ran.set(true));
                      throw new RuntimeException("abort");
                    }));
    assertThat(ran.get()).isFalse();
    assertPersonEmpty();
  }

  @Test
  void afterCommit_runsOnlyOnceForWinningRetryAttempt() {
    AtomicInteger attempts = new AtomicInteger(0);
    ImmutableList.Builder<Integer> committedAttempts = new ImmutableList.Builder<>();
    tm().transact(
            () -> {
              int attempt = attempts.incrementAndGet();
              tm().afterCommit(() -> committedAttempts.add(attempt));
              if (attempt < 3) {
                throw new OptimisticLockException("transient conflict");
              }
              insertPerson(99);
            });
    assertThat(attempts.get()).isEqualTo(3);
    assertThat(committedAttempts.build()).containsExactly(3);
    assertPersonExist(99);
  }

  @Test
  void afterCommit_callbackRuntimeException_swallowedAndOtherCallbacksRun() {
    AtomicBoolean secondRan = new AtomicBoolean(false);
    String result =
        tm().transact(
                () -> {
                  insertPerson(77);
                  tm().afterCommit(
                          () -> {
                            throw new RuntimeException("cache unavailable");
                          });
                  tm().afterCommit(() -> secondRan.set(true));
                  return "ok";
                });
    assertThat(result).isEqualTo("ok");
    assertThat(secondRan.get()).isTrue();
    assertPersonExist(77);
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(Level.WARNING, "Post-commit callback failed.");
  }

  @Test
  void afterCommit_insideNestedReTransact_runsOnlyAfterOutermostCommit() {
    ImmutableList.Builder<String> events = new ImmutableList.Builder<>();
    AtomicBoolean innerCallbackRan = new AtomicBoolean(false);
    tm().transact(
            () -> {
              insertPerson(42);
              tm().reTransact(
                      () -> {
                        tm().afterCommit(
                                () -> {
                                  assertThat(tm().inTransaction()).isFalse();
                                  assertPersonExist(42);
                                  innerCallbackRan.set(true);
                                  events.add("inner-after-commit");
                                });
                        events.add("inner-tx");
                      });
              assertThat(innerCallbackRan.get()).isFalse();
              events.add("outer-after-inner");
            });
    assertThat(innerCallbackRan.get()).isTrue();
    assertThat(events.build())
        .containsExactly("inner-tx", "outer-after-inner", "inner-after-commit")
        .inOrder();
  }

  @Test
  void afterCommit_insideNestedReTransact_notRunWhenOuterRollsBack() {
    AtomicBoolean innerCompleted = new AtomicBoolean(false);
    AtomicBoolean callbackRan = new AtomicBoolean(false);
    assertThrows(
        RuntimeException.class,
        () ->
            tm().transact(
                    () -> {
                      insertPerson(42);
                      tm().reTransact(
                              () -> {
                                tm().afterCommit(() -> callbackRan.set(true));
                                innerCompleted.set(true);
                              });
                      assertThat(callbackRan.get()).isFalse();
                      throw new RuntimeException("outer abort");
                    }));
    assertThat(innerCompleted.get()).isTrue();
    assertThat(callbackRan.get()).isFalse();
    assertPersonEmpty();
  }

  private static void insertPerson(int age) {
    tm().getEntityManager()
        .createNativeQuery(String.format("INSERT INTO Person (age) VALUES (%d)", age))
        .executeUpdate();
  }

  private static void insertCompany(String name) {
    tm().getEntityManager()
        .createNativeQuery(String.format("INSERT INTO Company (name) VALUES ('%s')", name))
        .executeUpdate();
  }

  private static void assertPersonExist(int age) {
    tm().transact(
            () -> {
              EntityManager em = tm().getEntityManager();
              Integer maybeAge =
                  (Integer)
                      em.createNativeQuery(
                              String.format("SELECT age FROM Person WHERE age = %d", age))
                          .getSingleResult();
              assertThat(maybeAge).isEqualTo(age);
            });
  }

  private static void assertCompanyExist(String name) {
    tm().transact(
            () -> {
              String maybeName =
                  (String)
                      tm().getEntityManager()
                          .createNativeQuery(
                              String.format("SELECT name FROM Company WHERE name = '%s'", name))
                          .getSingleResult();
              assertThat(maybeName).isEqualTo(name);
            });
  }

  private static void assertPersonCount(int count) {
    assertThat(countTable("Person")).isEqualTo(count);
  }

  private static void assertCompanyCount(int count) {
    assertThat(countTable("Company")).isEqualTo(count);
  }

  private static void assertPersonEmpty() {
    assertPersonCount(0);
  }

  private static void assertCompanyEmpty() {
    assertCompanyCount(0);
  }

  private static void assertTransactionIsolationLevel(TransactionIsolationLevel expectedLevel) {
    tm().assertInTransaction();
    TransactionIsolationLevel currentLevel = tm().getCurrentTransactionIsolationLevel();
    checkState(
        currentLevel == expectedLevel,
        "Current transaction isolation level (%s) is not as expected (%s)",
        currentLevel,
        expectedLevel);
  }

  private static int countTable(String tableName) {
    return tm().transact(
            () -> {
              Long colCount =
                  (Long)
                      tm().getEntityManager()
                          .createNativeQuery(String.format("SELECT COUNT(*) FROM %s", tableName))
                          .getSingleResult();
              return colCount.intValue();
            });
  }

  @Entity(name = "TestEntity")
  private static class TestEntity extends ImmutableObject {
    @Id private String name;

    private String data;

    private TestEntity() {}

    private TestEntity(String name, String data) {
      this.name = name;
      this.data = data;
    }
  }

  @Entity(name = "TestCompoundIdEntity")
  @IdClass(CompoundId.class)
  private static class TestCompoundIdEntity extends ImmutableObject {
    @Id private String name;
    @Id private int age;

    private String data;

    private TestCompoundIdEntity() {}

    private TestCompoundIdEntity(String name, int age, String data) {
      this.name = name;
      this.age = age;
      this.data = data;
    }
  }

  private static class CompoundId extends ImmutableObject implements Serializable {
    String name;
    int age;

    @SuppressWarnings("unused")
    private CompoundId() {}

    private CompoundId(String name, int age) {
      this.name = name;
      this.age = age;
    }
  }

  // An entity should still behave properly if the name fields in the ID are different
  @Entity(name = "TestNamedCompoundIdEntity")
  @IdClass(NamedCompoundId.class)
  private static class TestNamedCompoundIdEntity extends ImmutableObject {
    private String name;
    private int age;

    private TestNamedCompoundIdEntity() {}

    private TestNamedCompoundIdEntity(String name, int age) {
      this.name = name;
      this.age = age;
    }

    @Id
    String getNameField() {
      return name;
    }

    @Id
    int getAgeField() {
      return age;
    }

    @SuppressWarnings("unused")
    private void setNameField(String name) {
      this.name = name;
    }

    @SuppressWarnings("unused")
    private void setAgeField(int age) {
      this.age = age;
    }
  }

  private static class NamedCompoundId extends ImmutableObject implements Serializable {
    String nameField;
    int ageField;

    @SuppressWarnings("unused")
    private NamedCompoundId() {}

    private NamedCompoundId(String nameField, int ageField) {
      this.nameField = nameField;
      this.ageField = ageField;
    }

    @SuppressWarnings("unused")
    private String getNameField() {
      return nameField;
    }

    @SuppressWarnings("unused")
    private int getAgeField() {
      return ageField;
    }

    @SuppressWarnings("unused")
    private void setNameField(String nameField) {
      this.nameField = nameField;
    }

    @SuppressWarnings("unused")
    private void setAgeField(int ageField) {
      this.ageField = ageField;
    }
  }

  @Entity(name = "TestCollectionEntity")
  private static class TestCollectionEntity extends ImmutableObject {
    @Id private String name;

    @ElementCollection(fetch = FetchType.EAGER)
    private Set<String> items;

    private TestCollectionEntity() {}

    private TestCollectionEntity(String name, Set<String> items) {
      this.name = name;
      this.items = items;
    }
  }
}
