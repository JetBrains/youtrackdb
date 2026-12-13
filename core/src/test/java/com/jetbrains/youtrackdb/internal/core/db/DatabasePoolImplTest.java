package com.jetbrains.youtrackdb.internal.core.db;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.exception.AcquireTimeoutException;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphImplAbstract;
import com.jetbrains.youtrackdb.internal.core.query.RegisteredQuery;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import com.jetbrains.youtrackdb.internal.core.tx.Transaction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;
import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;

/**
 * Tests for {@link DatabasePoolImpl} covering lifecycle, error paths,
 * and concurrent access after the synchronized-to-AtomicReference migration.
 */
public class DatabasePoolImplTest {

  private static final String PASSWORD = "adminpwd";

  @Rule
  public final TemporaryFolder diskDirectories = new TemporaryFolder();

  private YouTrackDBImpl createYouTrackDB() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);

    return (YouTrackDBImpl) YourTracks.instance(
        DbTestBase.getBaseDirectoryPathStr(getClass()), config);
  }

  private YouTrackDBImpl createYouTrackDB(BaseConfiguration config) {
    return (YouTrackDBImpl) YourTracks.instance(
        DbTestBase.getBaseDirectoryPathStr(getClass()), config);
  }

  private void createDatabase(YouTrackDBImpl youTrackDb, String dbName) {
    youTrackDb.createIfNotExists(dbName, DatabaseType.MEMORY,
        new LocalUserCredential("admin", PASSWORD, PredefinedLocalRole.ADMIN));
  }

  private DatabasePoolImpl createPool(YouTrackDBImpl youTrackDb, String dbName) {
    return new DatabasePoolImpl(
        youTrackDb.internal, dbName, "admin", PASSWORD,
        (YouTrackDBConfigImpl) YouTrackDBConfig.defaultConfig());
  }

  private DatabasePoolImpl createPool(
      YouTrackDBImpl youTrackDb, String dbName, BaseConfiguration config) {
    var poolConfig = YouTrackDBConfig.builder()
        .fromApacheConfiguration(config).build();
    return new DatabasePoolImpl(
        youTrackDb.internal, dbName, "admin", PASSWORD,
        (YouTrackDBConfigImpl) poolConfig);
  }

  @Test
  @Category(SequentialTest.class)
  public void generatedColdRootAndReadyRootInspectWithoutCreatingGraphOrDatabaseState()
      throws Exception {
    var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    String name = "resetReadiness";
    var a = diskDirectories.newFolder("manager-a").toPath();
    var b = diskDirectories.newFolder("manager-b").toPath();
    createDiskResetDatabase(b, name);
    try (var managerA = resetManager(a, null, false);
        var managerB = resetManager(b, 0, true)) {
      createDatabase(managerA, name);
      // A normal session exists in A with the same name and conflicting settings. B
      // must use its own startup history and its own configuration after a normal open.
      try (var sessionA = managerA.open(name, "admin", PASSWORD);
          var poolB = new SessionPoolImpl(managerB, name, "admin", PASSWORD)) {
        var settingsA = sessionA.getStorage().getContextConfiguration();
        assertTrue(settingsA.getValueAsBoolean(full));
        assertFalse(settingsA.getValueAsBoolean(partial));
        var graphB = poolB.asGraph();
        var manager = (YouTrackDBInternalEmbedded) managerB.internal;
        var source = graphB.traversal();
        var coldRoot = onFreshThread(() -> {
          var root = traceResetState("cold-construction", false, () -> source.V().asAdmin());
          traceResetState("cold-reset", false, () -> {
            root.reset();
            return null;
          });
          assertNull(manager.getStorage(name));

          // Same worker, source, graph and pool. A transaction really initializes
          // disk storage, acquires a pool session and allocates the thread's first scope.
          traceResetState("open-positive-control", true, () -> {
            graphB.tx().open();
            try {
              assertTrue(graphB.tx().isOpen());
            } finally {
              graphB.tx().rollback();
            }
            return null;
          });
          var settingsB = manager.getStorage(name).getContextConfiguration();
          assertTrue(settingsB.getValueAsBoolean(full));
          assertTrue(settingsB.getValueAsBoolean(partial));
          return root;
        });

        onFreshThread(() -> traceResetState("ready-refusal", false, () -> {
          assertResetRefused(coldRoot, "both translation switches");
          return null;
        }));
        manager.getStorage(name).getContextConfiguration().setValue(partial, false);
        // A fresh worker must also avoid scope creation in the ready (allowed) case.
        onFreshThread(() -> {
          var root = traceResetState("ready-construction", false, () -> source.V().asAdmin());
          traceResetState("ready-allowed-reset", false, () -> {
            root.reset();
            return null;
          });
          return null;
        });
      }
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void generatedColdRootReadsPersistedOffAfterOpeningItsOwnManager() throws Exception {
    String name = "persistedResetSettings";
    var otherPath = diskDirectories.newFolder("persisted-other").toPath();
    var diskPath = diskDirectories.newFolder("persisted-disk").toPath();
    var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    assertTrue(partial.getValueAsBoolean());
    createDiskResetDatabase(diskPath, name);
    try (var creator = resetManager(diskPath, 0, true);
        var session = creator.open(name, "admin", PASSWORD)) {
      session.getStorage().getContextConfiguration().setValue(partial, false);
    }

    try (var other = resetManager(otherPath, 0, true);
        var db = resetManager(diskPath, 0, null);
        var pool = new SessionPoolImpl(db, name, "admin", PASSWORD)) {
      createDatabase(other, name);
      try (var otherSession = other.open(name, "admin", PASSWORD);
          var query = pool.asGraph().traversal().V()) {
        var otherSettings = otherSession.getStorage().getContextConfiguration();
        assertTrue(otherSettings.getValueAsBoolean(partial));
        var manager = (YouTrackDBInternalEmbedded) db.internal;
        var root = query.asAdmin();
        root.reset();
        assertNull(manager.getStorage(name));
        try (var session = db.open(name, "admin", PASSWORD)) {
          assertSame(session.getStorage(), manager.getStorage(name));
          var settings = session.getStorage().getContextConfiguration();
          assertFalse(settings.getValueAsBoolean(partial));
          root.reset();
          assertEquals(Boolean.FALSE, settings.setValue(partial, null));
          assertResetRefused(root, "both translation switches");
          assertTrue(otherSettings.getValueAsBoolean(partial));
        }
      }
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void replacementAndEvictionCannotMakeAnOpenedDatabaseColdAgain() throws Exception {
    String name = "resetEviction";
    var directory = diskDirectories.newFolder("eviction").toPath();
    createDiskResetDatabase(directory, name);
    try (var db = resetManager(directory, 0, false);
        var oldPool = new SessionPoolImpl(db, name, "admin", PASSWORD)) {
      var root = oldPool.asGraph().traversal().V().asAdmin();
      root.reset();
      var manager = (YouTrackDBInternalEmbedded) db.internal;
      var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
      // Establish actual readiness without lending through the zero-minimum pool. This
      // leaves no borrowed resource for pool close to wait for during the sampling schedule.
      try (var session = db.open(name, "admin", PASSWORD)) {
        assertSame(session.getStorage(), manager.getStorage(name));
        session.getStorage().getContextConfiguration().setValue(partial, false);
      }
      root.reset();

      var settings = manager.getStorage(name).getContextConfiguration();
      var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
      var sampling = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      var raw = settings.setValue(full, new Object() {
        @Override
        public String toString() {
          sampling.countDown();
          try {
            assertTrue("resume flag sample", resume.await(10, TimeUnit.SECONDS));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
          }
          return "false";
        }
      });
      var reset = new FutureTask<>(() -> {
        assertResetRefused(root, "live translation settings are unavailable");
        return null;
      });
      Thread.ofPlatform().daemon().start(reset);
      try {
        assertTrue("entered live setting conversion", sampling.await(10, TimeUnit.SECONDS));
        assertResetRefused(root, "already in progress");
        oldPool.close();
      } finally {
        resume.countDown();
        try {
          reset.get(10, TimeUnit.SECONDS);
        } finally {
          settings.setValue(full, raw);
        }
      }
      assertResetRefused(root, "live translation settings are unavailable");
      try (var replacement = new SessionPoolImpl(db, name, "admin", PASSWORD)) {
        var freshRoot = replacement.asGraph().traversal().V().asAdmin();
        var start = Mockito.spy(freshRoot.getStartStep());
        freshRoot.removeStep(0);
        freshRoot.addStep(0, start);
        freshRoot.reset();
        Mockito.verify(start).reset();
        Mockito.clearInvocations(start);

        var evicted = manager.getStorage(name);
        evictDuringReset(manager, name, evicted, freshRoot);
        assertNull(manager.getStorage(name));
        assertFalse(replacement.isClosed());
        assertResetRefused(freshRoot, "live translation settings are unavailable");
        Mockito.verify(start, Mockito.never()).reset();
        try (var session = replacement.acquire()) {
          assertNotSame(evicted, session.getStorage());
          assertSame(session.getStorage(), manager.getStorage(name));
          session.getStorage().getContextConfiguration().setValue(partial, false);
        }
        freshRoot.reset();
        Mockito.verify(start).reset();
        assertResetRefused(root, "live translation settings are unavailable");
      }
    }
  }

  private static void evictDuringReset(YouTrackDBInternalEmbedded manager, String name,
      AbstractStorage storage,
      Traversal.Admin<?, ?> root) throws Exception {
    var settings = storage.getContextConfiguration();
    var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var sampling = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var remarked = new CountDownLatch(1);
    var blockingOff = new Object() {
      @Override
      public String toString() {
        sampling.countDown();
        try {
          assertTrue("shutdown remark did not release sample", resume.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
        assertEquals("sample released without the exact shutdown hook", 0, remarked.getCount());
        return "false";
      }
    };
    var oldFull = settings.setValue(full, blockingOff);
    var reset = new FutureTask<>(() -> {
      assertResetRefused(root, "live translation settings are unavailable");
      return null;
    });
    var evict = new FutureTask<>(() -> {
      manager.forceDatabaseClose(name);
      return null;
    });
    Thread.ofPlatform().daemon().start(reset);
    try {
      assertTrue("reset did not reach full conversion", sampling.await(10, TimeUnit.SECONDS));
      // Reset already holds the probe. Keep shutdown serialization from calling it too.
      assertSame(blockingOff, settings.setValue(full, false));
      storage.setAfterShutdownRemarkActionForTesting(() -> {
        assertNull(manager.getStorage(name));
        remarked.countDown();
        resume.countDown();
      });
      Thread.ofPlatform().daemon().start(evict);
      evict.get(10, TimeUnit.SECONDS);
      assertEquals("did not reach shutdown remark", 0, remarked.getCount());
      reset.get(10, TimeUnit.SECONDS);
      System.out.println("Reset eviction: sampled live storage, deregistered at shutdown remark,"
          + " then rejected the pending reset");
    } finally {
      settings.setValue(full, oldFull);
      resume.countDown();
      reset.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void storageOnlyOpenRefusesUntilSessionLoadAndDefaultPoolResetReadsReadySettings()
      throws Exception {
    String name = "resetStorageOnly";
    var directory = diskDirectories.newFolder("storage-only").toPath();
    createDiskResetDatabase(directory, name);
    try (var db = resetManager(directory, 0, true);
        var pool = new SessionPoolImpl(db, name, "admin", PASSWORD)) {
      var manager = (YouTrackDBInternalEmbedded) db.internal;
      var root = pool.asGraph().traversal().V().asAdmin();
      root.reset();
      manager.loadAllDatabases();
      var storage = manager.getStorage(name);
      assertTrue(storage.isReadyForResetSettings());
      assertResetRefused(root, "live translation settings are unavailable");
      var defaultMin = GlobalConfiguration.DB_POOL_MIN.getValueAsInteger();
      assertTrue(defaultMin > 0);
      var poolSettings = new BaseConfiguration();
      poolSettings.setProperty(GlobalConfiguration.DB_POOL_MIN.getKey(), defaultMin);
      var config = (YouTrackDBConfigImpl) YouTrackDBConfig.builder()
          .fromApacheConfiguration(poolSettings).build();
      try (var defaultPool = new SessionPoolImpl(db, name, "admin", PASSWORD, config)) {
        assertSame(storage, manager.getStorage(name));
        assertResetRefused(root, "both translation switches");
        var defaultRoot = defaultPool.asGraph().traversal().V().asAdmin();
        assertResetRefused(defaultRoot, "both translation switches");
        storage.getContextConfiguration().setValue(
            GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED, false);
        root.reset();
        defaultRoot.reset();
      }
      db.drop(name);
      assertResetRefused(root, "live translation settings are unavailable");
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void freshRestoreRequiresNormalSessionLoadBeforeSamplingSettings() throws Exception {
    String name = "resetRestored";
    var sourcePath = diskDirectories.newFolder("restore-source").toPath();
    var destination = diskDirectories.newFolder("restore-destination").toPath();
    var backup = diskDirectories.newFolder("restore-backup").toPath();
    createDiskResetDatabase(sourcePath, name);
    try (var source = resetManager(sourcePath, 0, true);
        var session = source.open(name, "admin", PASSWORD)) {
      session.createVertexClass("RestoredMarker");
      session.fullBackup(backup);
    }

    try (var db = resetManager(destination, 0, true);
        var pool = new SessionPoolImpl(db, name, "admin", PASSWORD);
        var query = pool.asGraph().traversal().V()) {
      var manager = (YouTrackDBInternalEmbedded) db.internal;
      var root = query.asAdmin();
      assertNull(manager.getStorage(name));
      assertResetRefused(root, "live translation settings are unavailable");
      manager.restore(name, backup.toString(), YouTrackDBConfig.defaultConfig());
      var restored = manager.getStorage(name);
      assertTrue("restore registered storage", restored != null);
      assertResetRefused(root, "live translation settings are unavailable");
      try (var session = db.open(name, "admin", PASSWORD)) {
        assertSame(restored, session.getStorage());
        assertTrue(session.getMetadata().getSchema().existsClass("RestoredMarker"));
        assertResetRefused(root, "both translation switches");
      }
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void customPathRegistrationRevokesStartupColdBeforeNormalSessionLoad() throws Exception {
    String name = "resetCustom";
    var defaultPath = diskDirectories.newFolder("custom-manager").toPath();
    var otherPath = diskDirectories.newFolder("custom-source").toPath();
    createDiskResetDatabase(defaultPath, name);
    createDiskResetDatabase(otherPath, name);
    try (var source = resetManager(otherPath, 0, true);
        var session = source.open(name, "admin", PASSWORD)) {
      session.createVertexClass("CustomMarker");
    }

    try (var db = resetManager(defaultPath, 0, true);
        var pool = new SessionPoolImpl(db, name, "admin", PASSWORD);
        var query = pool.asGraph().traversal().V()) {
      var manager = (YouTrackDBInternalEmbedded) db.internal;
      var root = query.asAdmin();
      root.reset();
      assertNull(manager.getStorage(name));
      var customPath = otherPath.resolve(name);
      manager.initCustomStorage(name, customPath.toString());
      var custom = (DiskStorage) manager.getStorage(name);
      assertEquals(customPath, custom.getStoragePath());
      assertFalse(custom.isReadyForResetSettings());
      assertResetRefused(root, "live translation settings are unavailable");
      try (var session = db.open(name, "admin", PASSWORD)) {
        assertSame(custom, session.getStorage());
        assertTrue(session.getMetadata().getSchema().existsClass("CustomMarker"));
        assertResetRefused(root, "both translation switches");
      }
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void failedBackendOpenConsumesColdHistoryUntilANormalOpenSucceeds() throws Exception {
    String name = "resetFailedOpen";
    var directory = diskDirectories.newFolder("failed-open").toPath();
    createDiskResetDatabase(directory, name);
    try (var db = resetManager(directory, 0, false);
        var pool = new SessionPoolImpl(db, name, "admin", PASSWORD)) {
      var root = pool.asGraph().traversal().V().asAdmin();
      root.reset();

      // Invalid per-open disk configuration fails inside real storage initialization,
      // without editing disk files, replacing storage or changing the global setting.
      var limit = GlobalConfiguration.STORAGE_DOUBLE_WRITE_LOG_SYNCHRONIZATION_LIMIT;
      var invalid = new BaseConfiguration();
      invalid.setProperty(limit.getKey(), 0);
      var badConfig = YouTrackDBConfig.builder().fromApacheConfiguration(invalid).build();
      var failure = assertThrows(DatabaseException.class,
          () -> db.open(name, "admin", PASSWORD, badConfig));
      assertTrue(failure.toString(),
          failure.getCause() instanceof IllegalArgumentException cause
              && cause.getMessage().contains(limit.getKey()));
      var manager = (YouTrackDBInternalEmbedded) db.internal;
      assertNull(manager.getStorage(name));
      assertResetRefused(root, "live translation settings are unavailable");

      try (var session = db.open(name, "admin", PASSWORD)) {
        assertSame(session.getStorage(), manager.getStorage(name));
        assertResetRefused(root, "both translation switches");
        session.getStorage().getContextConfiguration().setValue(
            GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED, false);
        root.reset();
      }
    }
  }

  private static void createDiskResetDatabase(Path directory, String name) {
    try (var db = resetManager(directory, 0, true)) {
      db.createIfNotExists(name, DatabaseType.DISK,
          new LocalUserCredential("admin", PASSWORD, PredefinedLocalRole.ADMIN));
    }
    assertTrue("expected a real disk image after closing its creator",
        DiskStorage.exists(directory.resolve(name)));
  }

  private static YouTrackDBImpl resetManager(Path directory, Integer minimum, Boolean partial) {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    if (minimum != null) {
      config.setProperty(GlobalConfiguration.DB_POOL_MIN.getKey(), minimum);
    }
    config.setProperty(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED.getKey(),
        true);
    if (partial != null) {
      config.setProperty(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED.getKey(),
          partial);
    }
    return (YouTrackDBImpl) YourTracks.instance(directory.toString(), config);
  }

  @Test
  @Category(SequentialTest.class)
  public void resetRejectsActiveAndCompletedLifecycleWorkOnAnotherDatabase() throws Exception {
    var directory = diskDirectories.newFolder("resetLifecycle").toPath();
    try (var db = resetManager(directory, 0, false)) {
      createDatabase(db, "target");
      var manager = (YouTrackDBInternalEmbedded) db.internal;
      var internal = Mockito.spy((DatabasePoolImpl) manager.openPool("target", "admin", PASSWORD));
      try (var pool = new SessionPoolImpl(db, internal)) {
        var root = pool.asGraph().traversal().V().asAdmin();
        var start = Mockito.spy(root.getStartStep());
        root.removeStep(0);
        root.addStep(0, start);
        var entering = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        manager.setBeforeDiskUsageRegistration(() -> {
          entering.countDown();
          awaitResetWitness(resume);
        });
        var create = new FutureTask<>(() -> {
          createDatabase(db, "other");
          return null;
        });
        Thread.ofPlatform().daemon().start(create);
        try {
          awaitResetWitness(entering);
          onFreshThread(() -> {
            assertResetRefused(root, "live translation settings are unavailable");
            return null;
          });
        } finally {
          resume.countDown();
          create.get(10, TimeUnit.SECONDS);
        }

        // A complete transition leaves the target identities unchanged but invalidates the sample.
        var settings = manager.getStorage("target").getContextConfiguration();
        var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
        var old = settings.setValue(full, new Object() {
          @Override
          public String toString() {
            manager.forceDatabaseClose("other");
            return "false";
          }
        });
        try {
          assertResetRefused(root, "live translation settings are unavailable");
        } finally {
          settings.setValue(full, old);
        }
        Mockito.verify(start, Mockito.never()).reset();
        Mockito.verify(internal, Mockito.never()).acquire();
        root.reset();
        Mockito.verify(start).reset();
      }
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void resetRefusesUnavailableLiveConfigurationAtCaptureAndRecheck() throws Exception {
    var directory = diskDirectories.newFolder("resetConfiguration").toPath();
    try (var db = resetManager(directory, 0, false)) {
      createDatabase(db, "target");
      var manager = (YouTrackDBInternalEmbedded) db.internal;
      var internal = Mockito.spy((DatabasePoolImpl) manager.openPool("target", "admin", PASSWORD));
      try (var pool = new SessionPoolImpl(db, internal)) {
        var root = pool.asGraph().traversal().V().asAdmin();
        var start = Mockito.spy(root.getStartStep());
        root.removeStep(0);
        root.addStep(0, start);
        var storage = manager.getStorage("target");
        var configField = AbstractStorage.class.getDeclaredField("configuration");
        configField.setAccessible(true);
        var lockField = CollectionBasedStorageConfiguration.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        var write = ((ScalableRWLock) lockField.get(configField.get(storage))).writeLock();
        var settings = storage.getContextConfiguration();
        var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
        var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
        var samples = new AtomicInteger();
        var sampling = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var oldPartial = settings.setValue(partial, new Object() {
          @Override
          public String toString() {
            throw new AssertionError("partial switch sampled without a true full switch");
          }
        });
        var old = settings.setValue(full, new Object() {
          @Override
          public String toString() {
            samples.incrementAndGet();
            sampling.countDown();
            awaitResetWitness(resume);
            return "false";
          }
        });
        try {
          assertTrue(write.tryLock());
          try {
            onFreshThread(() -> {
              assertResetRefused(root, "live translation settings are unavailable");
              return null;
            });
            assertEquals("capture must refuse without sampling", 0, samples.get());
          } finally {
            write.unlock();
          }

          var reset = new FutureTask<>(() -> {
            assertResetRefused(root, "live translation settings are unavailable");
            return null;
          });
          Thread.ofPlatform().daemon().start(reset);
          awaitResetWitness(sampling);
          assertTrue("conversion must not hold the configuration read lock", write.tryLock());
          try {
            resume.countDown();
            reset.get(10, TimeUnit.SECONDS);
          } finally {
            write.unlock();
          }
          assertEquals("recheck follows one full-switch sample", 1, samples.get());
        } finally {
          resume.countDown();
          settings.setValue(full, old);
          settings.setValue(partial, oldPartial);
        }
        Mockito.verify(start, Mockito.never()).reset();
        Mockito.verify(internal, Mockito.never()).acquire();
      }
    }
  }

  private static void awaitResetWitness(CountDownLatch latch) {
    try {
      assertTrue("reset witness did not reach the expected phase",
          latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void assertResetRefused(Traversal.Admin<?, ?> root, String message) {
    var refusal = assertThrows(IllegalStateException.class, root::reset);
    assertTrue(refusal.getMessage(), refusal.getMessage().contains(message));
  }

  private static <T> T onFreshThread(Callable<T> work) throws Exception {
    var task = new FutureTask<>(work);
    Thread.ofPlatform().daemon().start(task);
    return task.get(30, TimeUnit.SECONDS);
  }

  private record ResetEntry(String owner, String method, String descriptor) {

    private ResetEntry(Class<?> owner, String method, String descriptor) {
      this(owner.getName(), method, descriptor);
    }

    private ResetEntry(RecordedMethod method) {
      this(method.getType().getName(), method.getName(), method.getDescriptor());
    }

    private String filter() {
      return owner + "::" + method;
    }
  }

  private static final List<ResetEntry> RESET_ENTRIES = List.of(
      new ResetEntry(YTDBGraphImplAbstract.class.getName() + "$ThreadLocalState", "<init>",
          "(Lcom/jetbrains/youtrackdb/internal/core/gremlin/YTDBTransaction;)V"),
      new ResetEntry(DiskStorage.class, "initWalAndDiskCacheOnOpen",
          "(Lcom/jetbrains/youtrackdb/internal/core/config/ContextConfiguration;)V"),
      new ResetEntry(DatabasePoolImpl.class, "acquire",
          "()Lcom/jetbrains/youtrackdb/internal/core/db/DatabaseSessionEmbedded;"),
      new ResetEntry(FrontendTransactionImpl.class, "beginInternal", "()I"));

  private static <T> T traceResetState(String phase, boolean positive, Callable<T> work)
      throws Exception {
    // Keep the functional test available on JDK 21. Only the opt-in JDK 25 run
    // with positive controls supplies entry-count evidence.
    var directory = System.getProperty("youtrackdb.test.resetTraceDir");
    if (directory == null) {
      return work.call();
    }
    var thread = Thread.currentThread().threadId();
    var file = Files.createTempFile(Path.of(directory), phase + "-", ".jfr");
    T result;
    try (var recording = new Recording()) {
      recording.enable("jdk.MethodTrace").withStackTrace().withThreshold(Duration.ZERO)
          .with("filter",
              String.join(";", RESET_ENTRIES.stream().map(ResetEntry::filter).toList()));
      recording.start();
      try {
        result = work.call();
      } finally {
        recording.stop();
        recording.dump(file);
      }
    }
    var counts = new int[RESET_ENTRIES.size()];
    for (var event : RecordingFile.readAllEvents(file)) {
      if (event.getEventType().getName().equals("jdk.MethodTrace")) {
        // Other parallel tests are not the fresh worker under observation.
        if (event.getThread().getJavaThreadId() != thread) {
          continue;
        }
        var entry = new ResetEntry(event.getValue("method"));
        int index = RESET_ENTRIES.indexOf(entry);
        assertTrue(entry.toString(), index >= 0);
        counts[index]++;
      }
    }
    System.out.printf("Reset entries %s (scope, storage initialization, pool acquire, tx begin)"
        + ": %s trace=%s%n", phase, Arrays.toString(counts), file.getFileName());
    for (int index = 0; index < counts.length; index++) {
      assertTrue(phase + " " + RESET_ENTRIES.get(index) + ": " + counts[index],
          positive ? counts[index] > 0 : counts[index] == 0);
    }
    return result;
  }

  // Verifies that acquire() on a closed pool throws DatabaseException, not NPE.
  @Test
  public void acquireOnClosedPoolThrowsDatabaseException() {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testAcquireClosed");
      var pool = createPool(youTrackDb, "testAcquireClosed");
      pool.close();

      try {
        pool.acquire();
        fail("Expected DatabaseException");
      } catch (DatabaseException e) {
        assertEquals("The pool is closed", e.getMessage());
      }
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that release() on a closed pool throws DatabaseException.
  // Regression test for the bug where release() used the field `pool` instead
  // of the local snapshot `p`, which could NPE under concurrent close().
  @Test
  public void releaseOnClosedPoolThrowsDatabaseException() {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testReleaseClosed");
      var pool = createPool(youTrackDb, "testReleaseClosed");
      var session = pool.acquire();
      pool.close();

      try {
        pool.release(session);
        fail("Expected DatabaseException");
      } catch (DatabaseException e) {
        // release() uses the two-arg constructor which appends DB Name
        assertTrue("Expected 'The pool is closed' prefix, got: "
            + e.getMessage(),
            e.getMessage().startsWith("The pool is closed"));
      }
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that lastCloseTime is NOT updated when release() throws on a
  // closed pool. If lastCloseTime were updated on failed releases, eviction
  // logic would believe the pool is recently active when it is actually closed.
  @Test
  public void releaseOnClosedPoolDoesNotUpdateLastCloseTime() {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testReleaseClosedTime");
      var pool = createPool(youTrackDb, "testReleaseClosedTime");
      var session = pool.acquire();
      pool.close();

      long timeBeforeRelease = pool.getLastCloseTime();
      try {
        pool.release(session);
        fail("Expected DatabaseException");
      } catch (DatabaseException e) {
        assertTrue("Expected 'The pool is closed' prefix, got: "
            + e.getMessage(),
            e.getMessage().startsWith("The pool is closed"));
      }
      assertEquals("lastCloseTime must not update when pool is closed",
          timeBeforeRelease, pool.getLastCloseTime());
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that getAvailableResources() on a closed pool throws
  // DatabaseException instead of NPE.
  @Test
  public void getAvailableResourcesOnClosedPoolThrowsDatabaseException() {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testAvailClosed");
      var pool = createPool(youTrackDb, "testAvailClosed");
      pool.close();

      try {
        pool.getAvailableResources();
        fail("Expected DatabaseException");
      } catch (DatabaseException e) {
        assertEquals("The pool is closed", e.getMessage());
      }
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that close() is idempotent — calling it twice does not throw.
  @Test
  public void doubleCloseIsIdempotent() {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testDoubleClose");
      var pool = createPool(youTrackDb, "testDoubleClose");

      pool.close();
      assertTrue("Pool should be closed after first close", pool.isClosed());

      pool.close();
      assertTrue("Pool should remain closed after second close",
          pool.isClosed());
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies isClosed(), isUnused(), and getAvailableResources() state
  // transitions through the pool lifecycle.
  @Test
  public void poolStateTransitions() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 2);

    var youTrackDb = createYouTrackDB(config);
    try {
      createDatabase(youTrackDb, "testStateTransitions");
      var pool = createPool(youTrackDb, "testStateTransitions", config);

      assertFalse(pool.isClosed());
      assertTrue(pool.isUnused());
      int initialAvailable = pool.getAvailableResources();
      assertEquals(2, initialAvailable);

      var session = pool.acquire();
      assertFalse(pool.isUnused());
      assertEquals(initialAvailable - 1, pool.getAvailableResources());

      session.close();
      assertTrue(pool.isUnused());
      assertEquals(initialAvailable, pool.getAvailableResources());

      pool.close();
      assertTrue(pool.isClosed());
      // A closed pool reports as unused so callers checking isUnused()
      // for eviction don't need a separate isClosed() guard.
      assertTrue(pool.isUnused());
    } finally {
      youTrackDb.close();
    }
  }

  /**
   * A bulk-close RuntimeException or Error escapes only after the borrowed session is recycled.
   * A size-one pool restores exactly one permit, ignores a second close, and reuses the session.
   */
  @Test
  public void failingBulkCloseReturnsCompletedSessionToPoolExactlyOnce() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    config.setProperty(GlobalConfiguration.DB_POOL_ACQUIRE_TIMEOUT.getKey(), 500);
    try (var youTrackDb = createYouTrackDB(config)) {
      createDatabase(youTrackDb, "testFailingBulkClose");
      var pool = createPool(youTrackDb, "testFailingBulkClose", config);
      try {
        for (boolean fatal : new boolean[] {false, true}) {
          var borrowed = pool.acquire();
          var closes = new int[1];
          Throwable failure = fatal ? new AssertionError("bulk close")
              : new IllegalStateException("bulk close");
          RegisteredQuery query = new RegisteredQuery() {
            @Override
            public void close() {
              closes[0]++;
              if (failure instanceof Error error) {
                throw error;
              }
              throw (RuntimeException) failure;
            }

            @Override
            public String getDescription() {
              return "failing pooled query";
            }
          };
          borrowed.queryStarted("pool-close", query);
          assertEquals(0, pool.getAvailableResources());
          assertSame(failure, assertThrows(Throwable.class, borrowed::close));
          assertEquals(DatabaseSessionEmbedded.STATUS.CLOSED, borrowed.getStatus());
          assertTrue(pool.isUnused());
          assertEquals(1, pool.getAvailableResources());
          borrowed.close();
          assertEquals(1, pool.getAvailableResources());
          assertEquals(1, closes[0]);
          try (var reused = pool.acquire()) {
            assertSame(borrowed, reused);
            assertEquals(0, pool.getAvailableResources());
            assertFalse(pool.isUnused());
            assertTrue(reused.getActiveQueries().isEmpty());
            reused.begin();
            reused.commit();
          }
          assertEquals(1, pool.getAvailableResources());
          assertEquals(1, closes[0]);
        }
      } finally {
        pool.close();
      }
    }
  }

  /**
   * A close listener Error interrupts teardown before CLOSED. The session stays checked out until
   * the listener is removed and close retries successfully, restoring the permit exactly once.
   */
  @Test
  public void incompleteSessionTeardownKeepsPoolPermitUntilRetry() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    try (var youTrackDb = createYouTrackDB(config)) {
      createDatabase(youTrackDb, "testIncompleteTeardown");
      var pool = createPool(youTrackDb, "testIncompleteTeardown", config);
      var borrowed = pool.acquire();
      var failure = new AssertionError("session close listener");
      var listener = new SessionListener() {
        @Override
        public void onClose(DatabaseSessionEmbedded database) {
          throw failure;
        }
      };
      borrowed.registerListener(listener);
      try {
        assertSame(failure, assertThrows(AssertionError.class, borrowed::close));
        assertEquals(DatabaseSessionEmbedded.STATUS.OPEN, borrowed.getStatus());
        assertFalse(pool.isUnused());
        assertEquals(0, pool.getAvailableResources());
        borrowed.activateOnCurrentThread();
        borrowed.unregisterListener(listener);
        borrowed.close();
        assertTrue(pool.isUnused());
        assertEquals(1, pool.getAvailableResources());
        borrowed.close();
        assertEquals(1, pool.getAvailableResources());
      } finally {
        pool.close();
      }
    }
  }

  /** An early rollback Error returns a clean session that the next borrower can begin and commit. */
  @Test
  public void beforeRollbackErrorReturnsCleanSessionToSizeOnePool() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    config.setProperty(GlobalConfiguration.DB_POOL_ACQUIRE_TIMEOUT.getKey(), 500);
    try (var youTrackDb = createYouTrackDB(config)) {
      createDatabase(youTrackDb, "testEarlyRollback");
      var pool = createPool(youTrackDb, "testEarlyRollback", config);
      try {
        var borrowed = pool.acquire();
        var tx = borrowed.begin();
        var operation = tx.getAtomicOperation();
        var failure = new AssertionError("before rollback");
        var listener = new SessionListener() {
          @Override
          public void onBeforeTxRollback(Transaction transaction) {
            throw failure;
          }
        };
        borrowed.registerListener(listener);
        assertSame(failure, assertThrows(AssertionError.class, borrowed::close));
        assertFalse(operation.isActive());
        assertEquals(DatabaseSessionEmbedded.STATUS.CLOSED, borrowed.getStatus());
        assertEquals(1, pool.getAvailableResources());
        try (var reused = pool.acquire()) {
          assertSame(borrowed, reused);
          reused.unregisterListener(listener);
          reused.begin();
          reused.commit();
        }
        assertEquals(1, pool.getAvailableResources());
      } finally {
        pool.close();
      }
    }
  }

  /** Closed-pool release preserves a retained close failure, but throws when teardown succeeds. */
  @Test
  public void borrowerCloseAfterPoolShutdownRetainsOriginalFailure() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    try (var youTrackDb = createYouTrackDB(config)) {
      createDatabase(youTrackDb, "testShutdownFailure");
      for (int scenario = 0; scenario < 3; scenario++) {
        var pool = createPool(youTrackDb, "testShutdownFailure", config);
        var borrowed = pool.acquire();
        var listener = new SessionListener() {
          @Override
          public void onClose(DatabaseSessionEmbedded database) {
            // Leave this borrowed session OPEN during the one-shot pool shutdown.
            throw new AssertionError("pool teardown interrupted");
          }
        };
        borrowed.registerListener(listener);
        pool.close();
        assertTrue(pool.isClosed());
        assertEquals(DatabaseSessionEmbedded.STATUS.OPEN, borrowed.getStatus());
        borrowed.activateOnCurrentThread();
        borrowed.unregisterListener(listener);
        Throwable failure = scenario == 0 ? null : scenario == 1
            ? new IllegalStateException("borrower bulk close")
            : new AssertionError("borrower bulk close");
        RegisteredQuery query = new RegisteredQuery() {
          @Override
          public void close() {
            if (failure instanceof Error error) {
              throw error;
            }
            throw (RuntimeException) failure;
          }

          @Override
          public String getDescription() {
            return "closed-pool borrower query";
          }
        };
        if (failure != null) {
          borrowed.queryStarted("shutdown-failure", query);
        }
        var thrown = assertThrows(Throwable.class, borrowed::close);
        if (failure == null) {
          assertTrue(thrown instanceof DatabaseException);
          assertTrue(thrown.getMessage().startsWith("The pool is closed"));
          assertEquals(List.of(), List.of(thrown.getSuppressed()));
        } else {
          assertSame(failure, thrown);
          assertEquals(1, thrown.getSuppressed().length);
          var releaseFailure = thrown.getSuppressed()[0];
          assertTrue(releaseFailure instanceof DatabaseException);
          assertTrue(releaseFailure.getMessage().startsWith("The pool is closed"));
        }
        assertEquals(DatabaseSessionEmbedded.STATUS.CLOSED, borrowed.getStatus());
        borrowed.close();
      }
    }
  }

  // Verifies that the no-password constructor with a non-embedded factory
  // throws UnsupportedOperationException. The ResourcePool pre-allocates min
  // resources during construction (DB_POOL_MIN defaults to 1), so the
  // exception is thrown at construction time when createNewResource triggers
  // the session factory lambda.
  @Test
  public void noPasswordConstructorWithNonEmbeddedFactoryThrows() {
    // Mock is not an instance of YouTrackDBInternalEmbedded, triggering the
    // UnsupportedOperationException path in the session factory lambda.
    var nonEmbeddedFactory = Mockito.mock(YouTrackDBInternal.class);

    try {
      new DatabasePoolImpl(
          nonEmbeddedFactory, "testNoPassNonEmbedded", "admin",
          (YouTrackDBConfigImpl) YouTrackDBConfig.defaultConfig());
      fail("Expected UnsupportedOperationException");
    } catch (UnsupportedOperationException e) {
      assertEquals("Opening database without password is not supported",
          e.getMessage());
    }
  }

  // Verifies the no-password constructor works with an embedded factory,
  // exercising the poolOpenNoAuthenticate path. Confirms the session is
  // usable and that closing it returns the resource to the pool.
  @Test
  public void noPasswordConstructorWithEmbeddedFactory() {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testNoPassEmbedded");
      var pool = new DatabasePoolImpl(
          youTrackDb.internal, "testNoPassEmbedded", "admin",
          (YouTrackDBConfigImpl) YouTrackDBConfig.defaultConfig());

      try {
        assertFalse(pool.isClosed());
        int availableBefore = pool.getAvailableResources();

        var session = pool.acquire();
        assertFalse(session.isClosed());
        assertEquals("testNoPassEmbedded", session.getDatabaseName());
        assertEquals(availableBefore - 1, pool.getAvailableResources());

        session.close();
        assertEquals("Session close should return resource to pool",
            availableBefore, pool.getAvailableResources());
        assertTrue(pool.isUnused());
      } finally {
        pool.close();
      }
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that acquiring from an exhausted pool throws
  // AcquireTimeoutException after the configured timeout, and that the
  // timeout does not corrupt pool state.
  @Test
  public void acquireOnExhaustedPoolThrowsAcquireTimeoutException() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    // 500 ms: short enough for a fast test, long enough to avoid
    // flakiness on loaded CI agents
    config.setProperty(
        GlobalConfiguration.DB_POOL_ACQUIRE_TIMEOUT.getKey(), 500);

    var youTrackDb = createYouTrackDB(config);
    try {
      createDatabase(youTrackDb, "testExhaustedPool");
      var pool = createPool(youTrackDb, "testExhaustedPool", config);

      var session = pool.acquire();
      try {
        pool.acquire();
        fail("Expected AcquireTimeoutException");
      } catch (AcquireTimeoutException e) {
        // Timeout must not close the pool or corrupt state
        assertFalse("Pool must remain open after acquire timeout",
            pool.isClosed());
        assertEquals("All permits still held by the first session",
            0, pool.getAvailableResources());
      } finally {
        session.close();
        pool.close();
      }
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that with DB_POOL_MIN=0, no resources are pre-allocated at
  // construction time and the first acquire() lazily creates a session.
  // This exercises a different code path in ResourcePool than min>=1.
  @Test
  public void poolWithMinZeroLazilyCreatesResources() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MIN.getKey(), 0);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 2);

    var youTrackDb = createYouTrackDB(config);
    try {
      createDatabase(youTrackDb, "testMinZero");
      var pool = createPool(youTrackDb, "testMinZero", config);

      try {
        // With min=0, no resources are created upfront; all max permits
        // available
        assertEquals(2, pool.getAvailableResources());

        var session = pool.acquire();
        assertFalse(session.isClosed());
        assertEquals(1, pool.getAvailableResources());

        session.close();
        assertEquals(2, pool.getAvailableResources());
        assertTrue(pool.isUnused());
      } finally {
        pool.close();
      }
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that lastCloseTime advances after a session is released,
  // and that the volatile write is visible from a different thread.
  // lastCloseTime drives pool eviction decisions.
  @Test
  public void lastCloseTimeUpdatesAfterRelease() throws Exception {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testLastCloseTime");
      var pool = createPool(youTrackDb, "testLastCloseTime");

      // Capture a strict lower bound right before the release.
      // Acquire and release happen on a separate thread (pooled sessions
      // are thread-local, so both must happen on the same thread).
      // The CountDownLatch establishes happens-before between the
      // volatile write in release() (before countDown) and the read below.
      long beforeRelease = System.currentTimeMillis();

      var released = new CountDownLatch(1);
      var releaseThread = new Thread(() -> {
        var session = pool.acquire();
        session.close();
        released.countDown();
      });
      releaseThread.start();

      assertTrue("Release thread timed out",
          released.await(10, TimeUnit.SECONDS));
      releaseThread.join(10_000);

      long after = pool.getLastCloseTime();
      assertTrue("lastCloseTime must be >= the pre-release timestamp;"
          + " beforeRelease=" + beforeRelease + " after=" + after,
          after >= beforeRelease);

      pool.close();
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that multiple threads can concurrently acquire and release
  // sessions without corruption. Uses pool max=2 with 8 threads to force
  // heavy semaphore contention and exercise the ConcurrentLinkedQueue
  // poll loop under concurrent access.
  @Test
  public void concurrentAcquireAndRelease() throws Exception {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 2);

    var youTrackDb = createYouTrackDB(config);
    try {
      createDatabase(youTrackDb, "testConcurrentPool");
      var pool = createPool(youTrackDb, "testConcurrentPool", config);

      int poolMax = config.getInt(GlobalConfiguration.DB_POOL_MAX.getKey());
      // 8 threads vs 2 pool slots forces 6 threads to block at any time,
      // maximising semaphore contention
      int threadCount = 8;
      int iterations = 50;
      var barrier = new CyclicBarrier(threadCount);
      var done = new CountDownLatch(threadCount);
      var firstError = new AtomicReference<Throwable>();

      for (int t = 0; t < threadCount; t++) {
        new Thread(() -> {
          try {
            barrier.await(10, TimeUnit.SECONDS);
            for (int i = 0; i < iterations; i++) {
              var session = pool.acquire();
              try {
                session.getMetadata();
              } finally {
                session.close();
              }
            }
          } catch (Exception e) {
            firstError.compareAndSet(null, e);
          } finally {
            done.countDown();
          }
        }).start();
      }

      assertTrue("Timed out waiting for threads",
          done.await(60, TimeUnit.SECONDS));
      if (firstError.get() != null) {
        throw new AssertionError(
            "Worker thread failed", firstError.get());
      }

      // Verify pool state is fully consistent after concurrent workload
      assertTrue("Pool should be unused after all sessions released",
          pool.isUnused());
      assertEquals("All semaphore permits should be restored",
          poolMax, pool.getAvailableResources());

      pool.close();
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that closing a pool while threads are actively acquiring
  // sessions does not deadlock. Workers and the main thread start together
  // via a CyclicBarrier to maximize the chance of overlapping acquire()
  // and close() calls. Uses max=8 so that close()'s semaphore drain does
  // not block threads mid-acquire indefinitely.
  //
  // Expected exceptions during the race:
  //   1. DatabaseException("The pool is closed") — acquire()/release()
  //      when the pool AtomicReference is already null.
  //   2. DatabaseException("Database '...' is closed") — session operations
  //      (e.g. getMetadata()) when pool.close() has already called
  //      realClose() on the underlying session.
  //   3. AcquireTimeoutException — threads blocked on the semaphore after
  //      close() drained all permits. A short DB_POOL_ACQUIRE_TIMEOUT
  //      (5 seconds) ensures these threads unblock promptly rather than
  //      waiting the default 60 seconds, which would exceed the test
  //      timeout on slow CI runners (e.g. ARM).
  //   4. ThreadInterruptedException — surefire may interrupt threads when
  //      forkedProcessExitTimeoutInSeconds fires on overloaded runners.
  @Test
  public void closeDuringConcurrentAcquireDoesNotHang() throws Exception {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    config.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 8);
    // Keep acquire timeout short so threads blocked on the semaphore after
    // close() drains permits unblock within a few seconds. The default
    // 60 s exceeds the test's done.await() timeout on slow ARM runners.
    config.setProperty(
        GlobalConfiguration.DB_POOL_ACQUIRE_TIMEOUT.getKey(), 5_000);

    var youTrackDb = createYouTrackDB(config);
    try {
      createDatabase(youTrackDb, "testCloseDuringAcquire");
      var pool = createPool(youTrackDb, "testCloseDuringAcquire", config);

      int threadCount = 4;
      // +1 for the main thread so all start simultaneously
      var barrier = new CyclicBarrier(threadCount + 1);
      var done = new CountDownLatch(threadCount);
      var firstUnexpected = new AtomicReference<Throwable>();

      for (int t = 0; t < threadCount; t++) {
        new Thread(() -> {
          try {
            barrier.await(10, TimeUnit.SECONDS);
            // Enough iterations to likely overlap with close()
            for (int i = 0; i < 200; i++) {
              var session = pool.acquire();
              try {
                session.getMetadata();
              } finally {
                session.close();
              }
            }
          } catch (DatabaseException e) {
            // "The pool is closed" — acquire()/release() after pool nulled.
            // "Database '...' is closed" — session operations after
            // pool.close() called realClose() on the underlying session
            // (race between close() and a worker using an already-acquired
            // session).
            String msg = e.getMessage();
            if (!msg.startsWith("The pool is closed")
                && !msg.startsWith("Database '")) {
              firstUnexpected.compareAndSet(null, e);
            }
          } catch (AcquireTimeoutException e) {
            // Threads blocked on sem.tryAcquire() when close() drained
            // all permits will get this after DB_POOL_ACQUIRE_TIMEOUT.
            // This is expected and not a bug.
          } catch (ThreadInterruptedException e) {
            // Surefire may interrupt threads when
            // forkedProcessExitTimeoutInSeconds fires on slow runners.
            // This is not a pool bug.
          } catch (Exception e) {
            firstUnexpected.compareAndSet(null, e);
          } finally {
            done.countDown();
          }
        }).start();
      }

      // Main thread also waits on barrier, then immediately closes
      barrier.await(10, TimeUnit.SECONDS);
      pool.close();

      // 30 s is well above the 5 s acquire timeout × 4 threads,
      // providing ample margin for slow CI runners.
      assertTrue("Threads did not finish (possible deadlock)",
          done.await(30, TimeUnit.SECONDS));
      assertTrue("Pool must be closed after close() was called",
          pool.isClosed());
      if (firstUnexpected.get() != null) {
        throw new AssertionError(
            "Unexpected exception in worker thread",
            firstUnexpected.get());
      }
    } finally {
      youTrackDb.close();
    }
  }

  // Verifies that concurrent close() calls are safe: exactly one thread
  // performs the actual cleanup via getAndSet(null), others see null and
  // no-op.
  @Test
  public void concurrentCloseIsIdempotent() throws Exception {
    var youTrackDb = createYouTrackDB();
    try {
      createDatabase(youTrackDb, "testConcurrentClose");
      var pool = createPool(youTrackDb, "testConcurrentClose");

      int threadCount = 8;
      var barrier = new CyclicBarrier(threadCount);
      var done = new CountDownLatch(threadCount);
      var firstError = new AtomicReference<Throwable>();

      for (int t = 0; t < threadCount; t++) {
        new Thread(() -> {
          try {
            barrier.await(10, TimeUnit.SECONDS);
            pool.close();
          } catch (Exception e) {
            firstError.compareAndSet(null, e);
          } finally {
            done.countDown();
          }
        }).start();
      }

      assertTrue("Timed out waiting for threads",
          done.await(30, TimeUnit.SECONDS));
      if (firstError.get() != null) {
        throw new AssertionError(
            "Thread failed during concurrent close", firstError.get());
      }
      assertTrue(pool.isClosed());
    } finally {
      youTrackDb.close();
    }
  }
}
