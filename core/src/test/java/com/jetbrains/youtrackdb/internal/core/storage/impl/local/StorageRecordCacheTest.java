package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_ENABLED;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_EXPIRY_SECONDS;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_MAX_WEIGHT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Scheduler;
import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.StorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class StorageRecordCacheTest {

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  private static final RecordId ID = new RecordId(1, 1);
  private static final AtomicOperationsSnapshot VISIBLE = snapshot(100);
  private final AtomicLong nanos = new AtomicLong();
  private final StorageRecordCache cache = new StorageRecordCache(256, Duration.ofSeconds(10),
      nanos::get, Runnable::run, Scheduler.disabledScheduler());

  private static AtomicOperationsSnapshot snapshot(long timestamp, long... inProgress) {
    return new AtomicOperationsSnapshot(0, timestamp, new LongOpenHashSet(inProgress), timestamp);
  }

  private static StorageRecordCacheEntry entry(long version, int weight) {
    return new StorageRecordCacheEntry(version, (byte) 1, new ConcurrentHashMap<>(), weight);
  }

  private static void seed(StorageRecordCache target, StorageRecordCacheEntry entry) {
    var marker = target.placeMarker(ID);
    assertNotNull(marker);
    assertTrue(target.store(ID, marker, entry));
  }

  @Test
  public void lookupHidesMarkersAndVersionsNotVisibleToSnapshot() {
    var marker = cache.placeMarker(ID);
    assertNull(cache.lookup(ID, VISIBLE));
    var entry = entry(5, 0);
    assertTrue(entry.weight() > 0);
    assertTrue(marker.weight() > 0);
    assertTrue(cache.store(ID, marker, entry));
    assertSame(entry, cache.lookup(ID, VISIBLE));
    assertNull(cache.lookup(ID, snapshot(4)));
    assertNull(cache.lookup(ID, snapshot(100, 5)));
  }

  @Test
  public void onlyTheCurrentMarkerOwnerCanStoreOrRemoveAndEntriesRejectPlacement() {
    var old = cache.placeMarker(ID);
    assertNull(cache.placeMarker(ID));
    cache.removeMarker(ID, old);
    var owner = cache.placeMarker(ID);
    assertNotNull(owner);
    assertNotSame(old, owner);
    cache.removeMarker(ID, old);
    assertFalse(cache.store(ID, old, entry(7, 1)));
    assertTrue(cache.store(ID, owner, entry(5, 1)));
    assertNull(cache.placeMarker(ID));
    cache.removeMarker(ID, owner);
    assertEquals(5, cache.lookup(ID, VISIBLE).version());
  }

  @Test
  public void writersRemoveMarkersAndReplaceOnlyEntriesWithoutComparingVersions() {
    cache.updateContent(ID, 8, (byte) 2, 16);
    cache.updateVersion(ID, 8);
    var marker = cache.placeMarker(ID);
    cache.updateContent(ID, 8, (byte) 2, 16);
    assertFalse(cache.store(ID, marker, entry(5, 1)));
    marker = cache.placeMarker(ID);
    cache.updateVersion(ID, 8);
    assertFalse(cache.store(ID, marker, entry(5, 1)));
    marker = cache.placeMarker(ID);
    cache.remove(ID);
    assertFalse(cache.store(ID, marker, entry(5, 1)));
    var original = entry(10, 32);
    original.sharedValues().put("name", "value");
    seed(cache, original);
    cache.updateVersion(ID, 9);
    var versionOnly = cache.lookup(ID, VISIBLE);
    assertEquals(9, versionOnly.version());
    assertEquals(original.type(), versionOnly.type());
    assertSame(original.sharedValues(), versionOnly.sharedValues());
    assertEquals(32, versionOnly.weight());
    cache.updateContent(ID, 8, (byte) 2, 16);
    var replaced = cache.lookup(ID, VISIBLE);
    assertEquals(8, replaced.version());
    assertEquals(2, replaced.type());
    assertEquals(16, replaced.weight());
    assertTrue(replaced.sharedValues().isEmpty());
    cache.remove(ID);
    assertNull(cache.lookup(ID, VISIBLE));
  }

  @Test
  public void retirementRejectsAnOldMarkerWithoutDisturbingItsReplacement() {
    var old = cache.placeMarker(ID);
    cache.retire();
    var owner = cache.placeMarker(ID);
    cache.removeMarker(ID, old);
    assertFalse(cache.store(ID, old, entry(5, 1)));
    assertTrue(cache.store(ID, owner, entry(6, 1)));
  }

  @Test
  public void writerAlreadyInsideTheOldGenerationCannotReplaceAnEntryAfterRetirement()
      throws Exception {
    var inside = new CountDownLatch(1);
    var proceed = new CountDownLatch(1);
    var block = new AtomicBoolean();
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      if (block.compareAndSet(true, false)) {
        inside.countDown();
        try {
          assertTrue(proceed.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
      }
      return 0;
    }, Runnable::run, Scheduler.disabledScheduler());
    seed(target, entry(4, 1));
    try (var worker = Executors.newSingleThreadExecutor()) {
      block.set(true);
      var update = worker.submit(() -> target.updateVersion(ID, 5));
      try {
        assertTrue(inside.await(10, TimeUnit.SECONDS));
        target.retire();
        seed(target, entry(6, 1));
      } finally {
        proceed.countDown();
      }
      update.get(10, TimeUnit.SECONDS);
      assertEquals(6, target.lookup(ID, VISIBLE).version());
    }
  }

  @Test
  public void drainingMaintenanceEvictsAnEntryOverBudget() {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    var target = new StorageRecordCache(100, Duration.ofSeconds(10), nanos::get,
        tasks::add, Scheduler.disabledScheduler());
    seed(target, entry(5, 101));
    assertNotNull(target.lookup(ID, VISIBLE));
    Runnable task;
    while ((task = tasks.poll()) != null) {
      task.run();
    }
    assertNull(target.lookup(ID, VISIBLE));
    assertNotNull(target.placeMarker(ID));
  }

  @Test
  public void drainedWeightBudgetCountsAnIndividuallyAdmissibleMarkerAndEntry()
      throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    var target = new StorageRecordCache(100, Duration.ofSeconds(10), nanos::get,
        tasks::add, Scheduler.disabledScheduler());
    seed(target, entry(5, 50));
    assertNotNull(target.placeMarker(new RecordId(1, 2)));
    assertEquals(2, backingMap(target).size());
    Runnable task;
    while ((task = tasks.poll()) != null) {
      task.run();
    }
    assertTrue(backingMap(target).values().stream()
        .mapToInt(StorageRecordCache.Item::weight).sum() <= 100);
  }

  @Test
  public void lookupProtectsAnEntryFromEvictionAtTheWeightLimit() throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    int weight = 63;
    int budget = 4 * weight;
    var target = new StorageRecordCache(budget, Duration.ofSeconds(10), nanos::get,
        tasks::add, Scheduler.disabledScheduler());
    var hot = entry(5, weight);
    seed(target, hot);
    drainMaintenance(tasks);

    // The oldest entry reaches probation before the sketch starts counting at half the budget.
    // These keys occupy distinct sketch blocks, so the next insertion beats the uncounted oldest
    // entry if it is still on probation. Its count is below the randomized admission threshold.
    for (int position = 2; position <= 4; position++) {
      var id = new RecordId(1, position);
      assertTrue(target.store(id, target.placeMarker(id), entry(5, weight)));
      drainMaintenance(tasks);
    }
    assertEquals(4, backingMap(target).size());
    for (int i = 0; i < 3; i++) {
      assertSame(hot, target.lookup(ID, VISIBLE));
    }

    // Maintenance drains buffered reads before processing the insertion that exceeds the budget.
    var newcomer = new RecordId(1, 5);
    assertTrue(target.store(newcomer, target.placeMarker(newcomer), entry(5, weight)));
    drainMaintenance(tasks);
    assertSame("The looked-up entry should survive eviction", hot, target.lookup(ID, VISIBLE));
    assertEquals(budget, backingMap(target).values().stream()
        .mapToInt(StorageRecordCache.Item::weight).sum());
  }

  @Test
  public void lookupReturnsVisibleEntryWhileMaintenanceHoldsEvictionLock() throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    var insideMaintenance = new CountDownLatch(1);
    var resumeMaintenance = new CountDownLatch(1);
    var maintenanceThread = new AtomicReference<Thread>();
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      if (Thread.currentThread() == maintenanceThread.get()) {
        // Caffeine samples the expiration ticker while holding the eviction lock.
        insideMaintenance.countDown();
        try {
          resumeMaintenance.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
      }
      return nanos.get();
    }, tasks::add, Scheduler.disabledScheduler());
    var entry = entry(5, 63);
    seed(target, entry);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var maintenance = workers.submit(() -> {
        maintenanceThread.set(Thread.currentThread());
        drainMaintenance(tasks);
      });
      try {
        await(insideMaintenance);
        var lookup = workers.submit(() -> target.lookup(ID, VISIBLE));
        assertSame(entry, lookup.get(10, TimeUnit.SECONDS));
      } finally {
        resumeMaintenance.countDown();
      }
      maintenance.get(10, TimeUnit.SECONDS);
    }
  }

  private static void drainMaintenance(ConcurrentLinkedQueue<Runnable> tasks) {
    Runnable task;
    while ((task = tasks.poll()) != null) {
      task.run();
    }
  }

  @Test
  public void storeAlreadyInsideOldGenerationCannotPopulateTheReplacementGeneration()
      throws Exception {
    var inside = new CountDownLatch(1);
    var proceed = new CountDownLatch(1);
    var block = new AtomicBoolean();
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      if (block.compareAndSet(true, false)) {
        inside.countDown();
        await(proceed);
      }
      return 0;
    }, Runnable::run, Scheduler.disabledScheduler());
    var marker = target.placeMarker(ID);
    try (var worker = Executors.newSingleThreadExecutor()) {
      block.set(true);
      var store = worker.submit(() -> target.store(ID, marker, entry(5, 1)));
      try {
        await(inside);
        target.retire();
      } finally {
        proceed.countDown();
      }
      assertTrue(store.get(10, TimeUnit.SECONDS));
      assertNull(target.lookup(ID, VISIBLE));
      seed(target, entry(6, 1));
    }
  }

  @Test
  public void writerOverlappingStoreAppliesToTheEntryAndLookupDoesNotWait()
      throws Exception {
    var insideStore = new CountDownLatch(1);
    var resumeStore = new CountDownLatch(1);
    var insideWriter = new CountDownLatch(1);
    var storingThread = new AtomicReference<Thread>();
    var writingThread = new AtomicReference<Thread>();
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      var thread = Thread.currentThread();
      if (thread == storingThread.get()) {
        insideStore.countDown();
        await(resumeStore);
      } else if (thread == writingThread.get()) {
        insideWriter.countDown();
      }
      return 0;
    }, Runnable::run, Scheduler.disabledScheduler());
    var marker = target.placeMarker(ID);
    try (var workers = Executors.newFixedThreadPool(3)) {
      var store = workers.submit(() -> {
        storingThread.set(Thread.currentThread());
        return target.store(ID, marker, entry(5, 1));
      });
      try {
        await(insideStore);
        var writer = workers.submit(() -> {
          writingThread.set(Thread.currentThread());
          target.updateVersion(ID, 8);
        });
        await(insideWriter);
        var lookup = workers.submit(() -> target.lookup(ID, VISIBLE));
        assertNull(lookup.get(10, TimeUnit.SECONDS));
        resumeStore.countDown();
        assertTrue(store.get(10, TimeUnit.SECONDS));
        writer.get(10, TimeUnit.SECONDS);
        assertEquals(8, target.lookup(ID, VISIBLE).version());
      } finally {
        resumeStore.countDown();
      }
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  @Test
  public void expiryUsesLastStoreRatherThanLookupAndRejectsAnExpiredMarker() {
    seed(cache, entry(4, 1));
    nanos.set(Duration.ofSeconds(6).toNanos());
    cache.updateVersion(ID, 5);
    nanos.set(Duration.ofSeconds(11).toNanos());
    assertEquals(5, cache.lookup(ID, VISIBLE).version());
    nanos.set(Duration.ofSeconds(17).toNanos());
    assertNull(cache.lookup(ID, VISIBLE));
    var old = cache.placeMarker(ID);
    assertNotNull(old);
    nanos.set(Duration.ofSeconds(28).toNanos());
    assertFalse(cache.store(ID, old, entry(5, 1)));
    assertNotNull(cache.placeMarker(ID));
  }

  @Test
  public void disablingRetiresContentAndCannotBeUndoneByRetire() {
    seed(cache, entry(4, 1));
    cache.disableUntilOpen();
    cache.retire();
    assertNull(cache.lookup(ID, VISIBLE));
    assertNull(cache.placeMarker(ID));
  }

  @Test
  public void cacheFailureLogsAndRetiresAllContentWithoutFailingTheCaller() {
    var fail = new AtomicBoolean();
    var otherId = new RecordId(1, 2);
    var failure = new IllegalStateException("ticker failure");
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      if (fail.getAndSet(false)) {
        throw failure;
      }
      return 0;
    }, Runnable::run, Scheduler.disabledScheduler());
    seed(target, entry(4, 1));
    var otherEntry = entry(5, 1);
    assertTrue(target.store(otherId, target.placeMarker(otherId), otherEntry));
    assertSame(otherEntry, target.lookup(otherId, VISIBLE));
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      fail.set(true);
      target.updateVersion(ID, 5);
      verify(log).error(target, "Retired storage record cache after failure", failure);
      assertNull(target.lookup(ID, VISIBLE));
      assertNull(target.lookup(otherId, VISIBLE));
      seed(target, entry(6, 1));
    }
  }

  @Test
  public void optionsUseDefaultsThenOpenContextThenStorageAndOffSkipsConstruction() {
    var context = new ContextConfiguration();
    var storage = mock(StorageConfiguration.class);
    assertEquals(true, STORAGE_RECORD_CACHE_ENABLED.getDefValue());
    assertEquals(256L * 1024 * 1024, STORAGE_RECORD_CACHE_MAX_WEIGHT.getDefValue());
    assertEquals(600L, STORAGE_RECORD_CACHE_EXPIRY_SECONDS.getDefValue());
    assertNotNull(StorageRecordCache.open(storage, context));
    var off = mock(StorageConfiguration.class);
    context.setValue(STORAGE_RECORD_CACHE_ENABLED, false);
    context.setValue(STORAGE_RECORD_CACHE_EXPIRY_SECONDS, "not a duration");
    assertNull(StorageRecordCache.open(off, context));
    verify(off, never()).getProperty(STORAGE_RECORD_CACHE_MAX_WEIGHT.getKey());
    verify(off, never()).getProperty(STORAGE_RECORD_CACHE_EXPIRY_SECONDS.getKey());
    when(storage.getProperty(STORAGE_RECORD_CACHE_ENABLED.getKey())).thenReturn("true");
    when(storage.getProperty(STORAGE_RECORD_CACHE_EXPIRY_SECONDS.getKey())).thenReturn("0");
    var target = StorageRecordCache.open(storage, context);
    assertNotNull(target);
    target.placeMarker(ID);
    // Zero expiry allows another placement immediately, without waiting for maintenance.
    assertNotNull(target.placeMarker(ID));
    context.setValue(STORAGE_RECORD_CACHE_MAX_WEIGHT, "not a weight");
    when(storage.getProperty(STORAGE_RECORD_CACHE_MAX_WEIGHT.getKey())).thenReturn("256");
    assertNotNull(StorageRecordCache.open(storage, context));
  }

  @Test
  public void zeroNumericOptionsAllowCacheOpenButNegativeSavedOptionsLeaveItOff() {
    for (var key : new GlobalConfiguration[] {
        STORAGE_RECORD_CACHE_MAX_WEIGHT, STORAGE_RECORD_CACHE_EXPIRY_SECONDS}) {
      var context = new ContextConfiguration();
      context.setValue(STORAGE_RECORD_CACHE_ENABLED, true);
      context.setValue(key, 100L);
      var storage = mock(StorageConfiguration.class);
      when(storage.getProperty(key.getKey())).thenReturn("0");
      assertNotNull("Zero is valid for " + key.getKey(), StorageRecordCache.open(storage, context));
      when(storage.getProperty(key.getKey())).thenReturn("-1");
      assertNull("A negative saved option must not fall back to the open context",
          StorageRecordCache.open(storage, context));
    }
  }

  @Test
  public void shutdownAndDeleteDetachAndDisableTheCacheEvenForCallersHoldingIt() {
    var path = directory.getRoot().getAbsolutePath();
    var credential =
        new LocalUserCredential("admin", DbTestBase.ADMIN_PASSWORD, PredefinedLocalRole.ADMIN);
    AbstractStorage shutdown;
    StorageRecordCache shutdownCache;
    try (var db = (YouTrackDBImpl) YourTracks.instance(path)) {
      db.create("cacheShutdown", DatabaseType.DISK, credential);
      db.create("cacheDelete", DatabaseType.MEMORY, credential);
      shutdown = storage(db, "cacheShutdown");
      var deleted = storage(db, "cacheDelete");
      shutdownCache = shutdown.getRecordCache();
      var deletedCache = deleted.getRecordCache();
      assertNotSame(shutdownCache, deletedCache);
      seed(shutdownCache, entry(5, 1));
      seed(deletedCache, entry(6, 1));
      db.drop("cacheDelete");
      assertNull(deleted.getRecordCache());
      assertNull(deletedCache.lookup(ID, VISIBLE));
      assertNull(deletedCache.placeMarker(ID));
      assertEquals(5, shutdownCache.lookup(ID, VISIBLE).version());
    }
    assertNull(shutdown.getRecordCache());
    assertNull(shutdownCache.lookup(ID, VISIBLE));
    assertNull(shutdownCache.placeMarker(ID));
    try (var db = (YouTrackDBImpl) YourTracks.instance(path)) {
      var reopenedCache = storage(db, "cacheShutdown").getRecordCache();
      assertNotSame(shutdownCache, reopenedCache);
      assertNull(reopenedCache.lookup(ID, VISIBLE));
      db.drop("cacheShutdown");
    }
  }

  @Test
  public void builderLinkageErrorDisablesCacheAndLogsWithoutFailingOpen() {
    var storage = mock(StorageConfiguration.class);
    var log = mock(LogManager.class);
    var failure = new LinkageError("builder failure");
    try (var caffeine = mockStatic(Caffeine.class); var logging = mockStatic(LogManager.class)) {
      caffeine.when(Caffeine::newBuilder).thenThrow(failure);
      logging.when(LogManager::instance).thenReturn(log);
      assertNull(StorageRecordCache.open(storage, new ContextConfiguration()));
      verify(log).error(storage, "Retired storage record cache after failure", failure);
    }
  }

  @Test
  public void tickerErrorDuringUpdateRetiresTheOldEntryAndLogs() {
    var fail = new AtomicBoolean();
    var failure = new AssertionError("ticker failure");
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      if (fail.getAndSet(false)) {
        throw failure;
      }
      return 0;
    }, Runnable::run, Scheduler.disabledScheduler());
    seed(target, entry(4, 1));
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      fail.set(true);
      target.updateVersion(ID, 5);
      assertNull(target.lookup(ID, VISIBLE));
      verify(log).error(target, "Retired storage record cache after failure", failure);
    }
  }

  @Test
  public void keyConstructorErrorDuringMarkerPlacementRetiresAllContentAndLogs() {
    seed(cache, entry(4, 1));
    var failure = new LinkageError("key construction failure");
    var id = mock(RecordId.class);
    when(id.collectionId()).thenThrow(failure);
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      assertNull(cache.placeMarker(id));
      assertNull(cache.lookup(ID, VISIBLE));
      verify(log).error(cache, "Retired storage record cache after failure", failure);
    }
  }

  @Test
  public void lateDiskOpenFailureDoesNotLeaveAPublishedCache() {
    var path = directory.getRoot().getAbsolutePath();
    try (var db = (YouTrackDBImpl) YourTracks.instance(path)) {
      db.create("lateOpen", DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
    }
    try (var db = (YouTrackDBImpl) YourTracks.instance(path)) {
      var storage = diskStorage(db, "lateOpen");
      var context = new ContextConfiguration();
      context.setValue(GlobalConfiguration.STORAGE_TX_MONITOR_ENABLED, true);
      context.setValue(GlobalConfiguration.STORAGE_TX_MONITOR_INTERVAL_SECS, 0);
      assertThrows(IllegalArgumentException.class, () -> storage.open(context));
      assertNull(storage.getRecordCache());
    }
  }

  @Test
  public void lateDiskCreateFailureDoesNotLeaveAPublishedCache() {
    var path = directory.getRoot().getAbsolutePath();
    try (var db = (YouTrackDBImpl) YourTracks.instance(path)) {
      var storage = diskStorage(db, "lateCreate");
      var context = new ContextConfiguration();
      context.setValue(GlobalConfiguration.STORAGE_TX_MONITOR_ENABLED, true);
      context.setValue(GlobalConfiguration.STORAGE_TX_MONITOR_INTERVAL_SECS, 0);
      try {
        var failure = assertThrows(StorageException.class, () -> storage.create(context));
        assertTrue(failure.getCause() instanceof IllegalArgumentException);
        assertNull(storage.getRecordCache());
      } finally {
        storage.delete();
      }
    }
  }

  @Test
  public void rejectedCreateDoesNotDetachTheExistingStorageCache() {
    var path = directory.getRoot().getAbsolutePath();
    try (var db = (YouTrackDBImpl) YourTracks.instance(path)) {
      db.create("existingCache", DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
      var storage = storage(db, "existingCache");
      var existingCache = storage.getRecordCache();
      assertNotNull(existingCache);
      assertThrows(StorageException.class, () -> storage.create(new ContextConfiguration()));
      assertSame(existingCache, storage.getRecordCache());
    }
  }

  @Test
  public void cacheKeysDistinguishTheLinearRecordIdCollisionFamily() throws Exception {
    var target = new StorageRecordCache(8192, Duration.ofSeconds(10), nanos::get,
        Runnable::run, Scheduler.disabledScheduler());
    for (int collection = 1; collection <= 64; collection++) {
      var id = new RecordId(collection, 100000 - 31L * collection);
      assertEquals(100000, id.hashCode());
      assertNotNull(target.placeMarker(id));
    }
    // Inspect the actual map keys rather than timing a tree-bin lookup.
    var keys = backingMap(target).keySet();
    assertEquals(64, keys.stream().map(Object::hashCode).distinct().count());
  }

  @SuppressWarnings("unchecked")
  private static java.util.Map<?, StorageRecordCache.Item> backingMap(StorageRecordCache target)
      throws Exception {
    var current = StorageRecordCache.class.getDeclaredField("current");
    current.setAccessible(true);
    var generation = ((AtomicReference<?>) current.get(target)).get();
    var backing = generation.getClass().getDeclaredField("cache");
    backing.setAccessible(true);
    return ((Cache<?, StorageRecordCache.Item>) backing.get(generation)).asMap();
  }

  @Test
  public void replacementBuilderErrorDisablesCacheAndLogsWithoutFailingRetire() {
    seed(cache, entry(4, 1));
    var log = mock(LogManager.class);
    var failure = new LinkageError("builder failure");
    try (var caffeine = mockStatic(Caffeine.class); var logging = mockStatic(LogManager.class)) {
      caffeine.when(Caffeine::newBuilder).thenThrow(failure);
      logging.when(LogManager::instance).thenReturn(log);
      cache.retire();
      verify(log).error(cache, "Retired storage record cache after failure", failure);
    }
    assertNull(cache.lookup(ID, VISIBLE));
    assertNull(cache.placeMarker(ID));
    cache.retire();
    assertNull(cache.placeMarker(ID));
  }

  @Test
  public void loggingErrorCannotHideCacheRetirementOrReachCaller() {
    var fail = new AtomicBoolean();
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      if (fail.getAndSet(false)) {
        throw new AssertionError("ticker failure");
      }
      return 0;
    }, Runnable::run, Scheduler.disabledScheduler());
    seed(target, entry(4, 1));
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenThrow(new LinkageError("logger unavailable"));
      fail.set(true);
      assertNull(target.lookup(ID, VISIBLE));
      assertNull(target.lookup(ID, VISIBLE));
      seed(target, entry(6, 1));
    }
  }

  @Test
  public void malformedSwitchInStorageOrContextWarnsAndLeavesCacheOff() {
    var storage = mock(StorageConfiguration.class);
    var context = new ContextConfiguration();
    var key = STORAGE_RECORD_CACHE_ENABLED.getKey();
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      context.setValue(STORAGE_RECORD_CACHE_ENABLED, "treu");
      assertNull(StorageRecordCache.open(storage, context));
      verify(log).warn(storage, "Invalid value '%s' for %s. Storage record cache is off.",
          new Object[] {"treu", key});
      when(storage.getProperty(key)).thenReturn("flase");
      context.setValue(STORAGE_RECORD_CACHE_ENABLED, true);
      assertNull(StorageRecordCache.open(storage, context));
      verify(log).warn(storage, "Invalid value '%s' for %s. Storage record cache is off.",
          new Object[] {"flase", key});
    }
  }

  @Test
  public void realStorageResolvesOptionsInOrderAndOnlyOnOpen() {
    var path = directory.getRoot().getAbsolutePath();
    assertTrue(STORAGE_RECORD_CACHE_ENABLED.getValueAsBoolean());
    assertTrue(STORAGE_RECORD_CACHE_EXPIRY_SECONDS.getValueAsLong() > 0);
    var context = new BaseConfiguration();
    context.setProperty(STORAGE_RECORD_CACHE_ENABLED.getKey(), false);
    context.setProperty(STORAGE_RECORD_CACHE_EXPIRY_SECONDS.getKey(), 0);
    try (var db = (YouTrackDBImpl) YourTracks.instance(path, context)) {
      db.create("options", DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
      var storage = storage(db, "options");
      assertNull(storage.getRecordCache());
      storage.setProperty(STORAGE_RECORD_CACHE_ENABLED.getKey(), "true");
      assertNull(storage.getRecordCache());
    }
    try (var db = (YouTrackDBImpl) YourTracks.instance(path, context)) {
      var storage = storage(db, "options");
      var target = storage.getRecordCache();
      assertNotNull(target);
      // The context expiry wins over the positive global value until the next open.
      assertNotNull(target.placeMarker(ID));
      storage.setProperty(STORAGE_RECORD_CACHE_EXPIRY_SECONDS.getKey(), "600");
      assertNotNull(target.placeMarker(ID));
      assertNotNull(target.placeMarker(ID));
    }
    try (var db = (YouTrackDBImpl) YourTracks.instance(path, context)) {
      var target = storage(db, "options").getRecordCache();
      assertNotNull(target);
      var marker = target.placeMarker(ID);
      assertNotNull(marker);
      assertNull(target.placeMarker(ID));
      assertTrue(target.store(ID, marker, entry(5, 1)));
      assertNotNull(target.lookup(ID, VISIBLE));
    }
  }

  private DiskStorage diskStorage(YouTrackDBImpl db, String name) {
    return (DiskStorage) YouTrackDBEnginesManager.instance().getEngine("disk").createStorage(
        directory.getRoot().toPath().resolve(name).toString(), 64L << 20, 64L << 20,
        Integer.MAX_VALUE, (YouTrackDBInternalEmbedded) db.internal);
  }

  private static AbstractStorage storage(YouTrackDBImpl db, String name) {
    try (var session = db.open(name, "admin", DbTestBase.ADMIN_PASSWORD)) {
      return session.getStorage();
    }
  }
}
