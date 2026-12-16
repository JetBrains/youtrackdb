package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_ENABLED;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_EXPIRY_SECONDS;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_MAX_WEIGHT;
import static com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.DECIMAL;
import static com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.STRING;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageRecordCache.EMPTY_ENTRY_WEIGHT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Scheduler;
import com.github.benmanes.caffeine.cache.Ticker;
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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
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
    return new StorageRecordCacheEntry(version, (byte) 1, SharedRecordValues.empty(), weight);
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
    cache.updateContent(ID, 8, (byte) 2, EMPTY_ENTRY_WEIGHT);
    cache.updateVersion(ID, 8);
    var marker = cache.placeMarker(ID);
    cache.updateContent(ID, 8, (byte) 2, EMPTY_ENTRY_WEIGHT);
    assertFalse(cache.store(ID, marker, entry(5, 1)));
    marker = cache.placeMarker(ID);
    cache.updateVersion(ID, 8);
    assertFalse(cache.store(ID, marker, entry(5, 1)));
    marker = cache.placeMarker(ID);
    cache.remove(ID);
    assertFalse(cache.store(ID, marker, entry(5, 1)));
    var original = entry(10, EMPTY_ENTRY_WEIGHT + 32);
    seed(cache, original);
    cache.addSharedValue(ID, original.sharedValues(), new SharedRecordValues.Item(
        "name", "value", STRING));
    cache.updateVersion(ID, 9);
    var versionOnly = cache.lookup(ID, VISIBLE);
    assertEquals(9, versionOnly.version());
    assertEquals(original.type(), versionOnly.type());
    assertSame(original.sharedValues(), versionOnly.sharedValues());
    assertEquals(original.weight(), versionOnly.weight());
    cache.updateContent(ID, 8, (byte) 2, EMPTY_ENTRY_WEIGHT);
    var replaced = cache.lookup(ID, VISIBLE);
    assertEquals(8, replaced.version());
    assertEquals(2, replaced.type());
    assertEquals(EMPTY_ENTRY_WEIGHT, replaced.weight());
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
    var target = new StorageRecordCache(EMPTY_ENTRY_WEIGHT, Duration.ofSeconds(10), nanos::get,
        tasks::add, Scheduler.disabledScheduler());
    seed(target, entry(5, EMPTY_ENTRY_WEIGHT + 1));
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
    int budget = EMPTY_ENTRY_WEIGHT + 50;
    var target = new StorageRecordCache(budget, Duration.ofSeconds(10), nanos::get,
        tasks::add, Scheduler.disabledScheduler());
    seed(target, entry(5, EMPTY_ENTRY_WEIGHT));
    assertNotNull(target.placeMarker(new RecordId(1, 2)));
    assertEquals(2, backingMap(target).size());
    Runnable task;
    while ((task = tasks.poll()) != null) {
      task.run();
    }
    assertTrue(backingMap(target).values().stream()
        .mapToInt(StorageRecordCache.Item::weight).sum() <= budget);
  }

  @Test
  public void lookupProtectsAnEntryFromEvictionAtTheWeightLimit() throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    int weight = EMPTY_ENTRY_WEIGHT;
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
    var entry = entry(5, EMPTY_ENTRY_WEIGHT);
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
    var storingThread = new AtomicReference<Thread>();
    var writingThread = new AtomicReference<Thread>();
    var target = new StorageRecordCache(256, Duration.ofSeconds(10), () -> {
      var thread = Thread.currentThread();
      if (thread == storingThread.get()) {
        insideStore.countDown();
        await(resumeStore);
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
        assertTrue("The writer must wait for the store",
            blockedBeforeCompletion(writingThread, writer, storingThread.get()));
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
  public void twoReadersChargeBothDistinctNamesEvenWhenEachItemFitsTheAdvance() throws Exception {
    // Without the holder lock, both readers can charge from the same prior total.
    var prior = text("prior", 20);
    var first = text("same", 24);
    var second = text("other", 24);
    withContendingFills(prior, first, second, (target, held) -> {
      assertSame(first, held.get(first.name()));
      assertSame(second, held.get(second.name()));
      assertEquals(324, target.lookup(ID, VISIBLE).weight());
    });
  }

  @Test
  public void overlappingFillsOfTheSameNamePublishAndChargeOnlyTheFirstItem() throws Exception {
    // Without the holder lock, both readers can pass the duplicate check before publication.
    var first = text("large", 140);
    withContendingFills(text("prior", 64), first, text("large", 200), (target, held) -> {
      assertSame(first, held.get(first.name()));
      assertEquals(556, target.lookup(ID, VISIBLE).weight());
    });
  }

  private void withContendingFills(SharedRecordValues.Item prior, SharedRecordValues.Item first,
      SharedRecordValues.Item second, BiConsumer<StorageRecordCache, SharedRecordValues> check)
      throws Exception {
    var inside = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var firstThread = new AtomicReference<Thread>();
    var secondThread = new AtomicReference<Thread>();
    var pause = new AtomicBoolean();
    var target = new StorageRecordCache(4096, Duration.ofSeconds(10), () -> {
      if (Thread.currentThread() == firstThread.get() && pause.compareAndSet(true, false)) {
        inside.countDown();
        await(resume);
      }
      return nanos.get();
    }, Runnable::run, Scheduler.disabledScheduler());
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    var held = original.sharedValues();
    target.addSharedValue(ID, held, prior);
    try (var readers = Executors.newFixedThreadPool(2)) {
      var left = readers.submit(() -> {
        firstThread.set(Thread.currentThread());
        pause.set(true);
        target.addSharedValue(ID, held, first);
      });
      try {
        await(inside);
        var right = readers.submit(() -> {
          secondThread.set(Thread.currentThread());
          target.addSharedValue(ID, held, second);
        });
        awaitBlockedOnHolder(secondThread, right, firstThread.get(), held);
        assertNull(held.get(first.name()));
        resume.countDown();
        right.get(10, TimeUnit.SECONDS);
        left.get(10, TimeUnit.SECONDS);
      } finally {
        resume.countDown();
      }
    }
    check.accept(target, held);
  }

  private static void awaitBlockedOnHolder(AtomicReference<Thread> contender, Future<?> fill,
      Thread owner, SharedRecordValues holder) {
    var threads = ManagementFactory.getThreadMXBean();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!fill.isDone() && System.nanoTime() < deadline) {
      var thread = contender.get();
      if (thread != null && thread.getState() == Thread.State.BLOCKED) {
        var info = threads.getThreadInfo(thread.threadId());
        if (info != null && info.getLockOwnerId() == owner.threadId()
            && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(holder)) {
          return;
        }
      }
      Thread.yield();
    }
    throw new AssertionError("The second fill did not block on the first fill's holder");
  }

  @Test
  public void onlyExactSupportedDecodedTypesCanCreateItemsWithoutTouchingTheCache() {
    var reads = new AtomicLong();
    var target = new StorageRecordCache(4096, Duration.ofSeconds(10), reads::getAndIncrement,
        Runnable::run, Scheduler.disabledScheduler());
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    var held = original.sharedValues();
    var otherId = new RecordId(1, 2);
    var other = entry(6, EMPTY_ENTRY_WEIGHT);
    assertTrue(target.store(otherId, target.placeMarker(otherId), other));
    long before = reads.get();
    assertThrows(IllegalArgumentException.class, () -> target.addSharedValue(ID, held,
        new SharedRecordValues.Item("binary", new byte[4096], PropertyTypeInternal.BINARY)));
    assertThrows(IllegalArgumentException.class, () -> target.addSharedValue(ID, held,
        new SharedRecordValues.Item("date", new Date(0), PropertyTypeInternal.DATE)));
    assertThrows(IllegalArgumentException.class,
        () -> new SharedRecordValues.Item("wrongType", 1L, PropertyTypeInternal.INTEGER));
    assertThrows(IllegalArgumentException.class,
        () -> new SharedRecordValues.Item("missingType", 1, null));
    assertThrows(IllegalArgumentException.class,
        () -> new SharedRecordValues.Item("notARid", "1:2", PropertyTypeInternal.LINK));
    assertThrows(IllegalArgumentException.class, () -> new SharedRecordValues.Item(
        "temporary", new RecordId(-1, -1), PropertyTypeInternal.LINK));
    assertEquals(before, reads.get());
    assertTrue(held.isEmpty());
    assertSame(original, target.lookup(ID, VISIBLE));
    assertSame(other, target.lookup(otherId, VISIBLE));

    for (var item : List.of(
        new SharedRecordValues.Item("boolean", true, PropertyTypeInternal.BOOLEAN),
        new SharedRecordValues.Item("byte", (byte) 1, PropertyTypeInternal.BYTE),
        new SharedRecordValues.Item("short", (short) 1, PropertyTypeInternal.SHORT),
        new SharedRecordValues.Item("int", 1, PropertyTypeInternal.INTEGER),
        new SharedRecordValues.Item("long", 1L, PropertyTypeInternal.LONG),
        new SharedRecordValues.Item("float", 1f, PropertyTypeInternal.FLOAT),
        new SharedRecordValues.Item("double", 1d, PropertyTypeInternal.DOUBLE),
        new SharedRecordValues.Item("link", otherId, PropertyTypeInternal.LINK))) {
      target.addSharedValue(ID, held, item);
      assertSame(item, held.get(item.name()));
    }
  }

  @Test
  public void entryWeightCoversTheHolderChargeForEmptyAndFilledHolders() {
    var target = new StorageRecordCache(4096, Duration.ofSeconds(10), nanos::get,
        Runnable::run, Scheduler.disabledScheduler());
    var original = entry(5, 1);
    assertEquals(EMPTY_ENTRY_WEIGHT, original.weight());
    seed(target, original);
    target.updateContent(ID, 6, (byte) 2, 16);
    var replacement = target.lookup(ID, VISIBLE);
    assertEquals(EMPTY_ENTRY_WEIGHT, replacement.weight());
    target.addSharedValue(ID, replacement.sharedValues(), text("large", 140));
    var rebuilt = new StorageRecordCacheEntry(7, replacement.type(), replacement.sharedValues(), 1);
    assertEquals(386, rebuilt.weight());
    assertEquals(rebuilt.weight(), target.lookup(ID, VISIBLE).weight());
  }

  @Test
  public void nullItemHasNoTypeAndFillsWriteOnlyWhenTheyExceedTheAdvance() {
    var reads = new AtomicLong();
    var target = new StorageRecordCache(4096, Duration.ofSeconds(10), reads::getAndIncrement,
        Runnable::run, Scheduler.disabledScheduler());
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    long before = reads.get();
    var item = new SharedRecordValues.Item("nullable", null, STRING);
    target.addSharedValue(ID, original.sharedValues(), item);
    // The null item costs 48 and the string costs 80, using exactly the 128-unit advance.
    target.addSharedValue(ID, original.sharedValues(), text("small", 19));
    assertEquals(before, reads.get());
    assertSame(original, target.lookup(ID, VISIBLE));
    assertSame(item, original.sharedValues().get("nullable"));
    assertEquals("nullable", item.name());
    assertNull(item.value());
    assertNull(item.type());
    assertNull(original.sharedValues().get("missing"));

    before = reads.get();
    target.addSharedValue(ID, original.sharedValues(), text("next", 0));
    assertTrue(reads.get() > before);
    assertEquals(232, target.lookup(ID, VISIBLE).weight());
  }

  @Test
  public void weightCoversNamesStringsAndDecimalsAfterEveryAddition() throws Exception {
    var target = new StorageRecordCache(32768, Duration.ofSeconds(10), nanos::get,
        Runnable::run, Scheduler.disabledScheduler());
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    var backing = backingCache(target);
    int minimum = 64;
    for (int i = 0; i < 30; i++) {
      var item = text("text" + i + "n".repeat(i), 30 + i);
      target.addSharedValue(ID, original.sharedValues(), item);
      minimum += 32 + 2 * (item.name().length() + ((String) item.value()).length());
      assertTrue(target.lookup(ID, VISIBLE).weight() >= minimum);
      assertTrue(recordedWeight(backing) >= minimum);
      assertSame(STRING, original.sharedValues().get(item.name()).type());
      var decimal = new BigDecimal(BigInteger.ONE.shiftLeft(150 + i).negate(), 4);
      var name = "decimal" + i;
      target.addSharedValue(ID, original.sharedValues(),
          new SharedRecordValues.Item(name, decimal, DECIMAL));
      minimum += 32 + 2 * name.length() + 4 + decimal.unscaledValue().toByteArray().length;
      assertTrue(target.lookup(ID, VISIBLE).weight() >= minimum);
      assertTrue(recordedWeight(backing) >= minimum);
    }
  }

  private static <K> int recordedWeight(Cache<K, StorageRecordCache.Item> backing) {
    var key = backing.asMap().keySet().iterator().next();
    return backing.policy().eviction().orElseThrow().weightOf(key).orElseThrow();
  }

  @Test
  public void fillChargesBeforePublicationAndKeepsTheVersionInstalledDuringTheUpdate()
      throws Exception {
    var setupWeight = new AtomicLong();
    withPausedWeightUpdate(4096, target -> {
      var old = target.lookup(ID, VISIBLE);
      setupWeight.set(old.weight());
      target.updateVersion(ID, 9);
      var versioned = target.lookup(ID, VISIBLE);
      assertEquals(old.weight(), versioned.weight());
      assertSame(old.sharedValues(), versioned.sharedValues());
    }, target -> {
      var current = target.lookup(ID, VISIBLE);
      assertEquals(9, current.version());
      assertEquals(1, current.type());
      assertTrue(setupWeight.get() > EMPTY_ENTRY_WEIGHT);
      assertEquals(setupWeight.get() + 322, current.weight());
      assertNotNull(current.sharedValues().get("large"));
      target.addSharedValue(ID, current.sharedValues(), text("tail", 0));
      assertEquals(current.weight() + 40, target.lookup(ID, VISIBLE).weight());
    });
  }

  @Test
  public void chargeCoversVersionUpdateThatCrossesTheOldExpiry() throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    var beforeInstall = new CountDownLatch(1);
    var resumeWriter = new CountDownLatch(1);
    var writingThread = new AtomicReference<Thread>();
    var fillingThread = new AtomicReference<Thread>();
    var writerReads = new AtomicInteger();
    var target = new StorageRecordCache(4096, Duration.ofSeconds(10), () -> {
      long now = nanos.get();
      // The second locked sample comes after weighing and before installing the update.
      if (Thread.currentThread() == writingThread.get() && writerReads.incrementAndGet() == 2) {
        beforeInstall.countDown();
        await(resumeWriter);
      }
      return now;
    }, tasks::add, Scheduler.disabledScheduler());
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    var held = original.sharedValues();
    seed(target, original);
    drainMaintenance(tasks);
    var item = text("large", 140);

    nanos.set(Duration.ofSeconds(9).toNanos());
    try (var workers = Executors.newFixedThreadPool(2)) {
      var writer = workers.submit(() -> {
        writingThread.set(Thread.currentThread());
        target.updateVersion(ID, 9);
      });
      Future<?> fill;
      try {
        await(beforeInstall);
        nanos.set(Duration.ofSeconds(10).toNanos());
        fill = workers.submit(() -> {
          fillingThread.set(Thread.currentThread());
          target.addSharedValue(ID, held, item);
        });
        blockedBeforeCompletion(fillingThread, fill, writingThread.get());
      } finally {
        resumeWriter.countDown();
      }
      writer.get(10, TimeUnit.SECONDS);
      fill.get(10, TimeUnit.SECONDS);
    }
    drainMaintenance(tasks);
    assertSame(item, held.get(item.name()));
    var live = target.lookup(ID, VISIBLE);
    assertNotNull(live);
    assertSame(held, live.sharedValues());
    assertEquals(9, live.version());
    int minimum = 64 + 32 + 2 * (item.name().length() + ((String) item.value()).length());
    assertTrue("Entry weight " + live.weight() + " is below " + minimum, live.weight() >= minimum);
    int nodeWeight = recordedWeight(backingCache(target));
    assertTrue("Caffeine weight " + nodeWeight + " is below " + minimum, nodeWeight >= minimum);
  }

  private static boolean blockedBeforeCompletion(AtomicReference<Thread> contender,
      Future<?> task, Thread owner) {
    var threads = ManagementFactory.getThreadMXBean();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!task.isDone()) {
      assertTrue("The contender neither completed nor blocked on the owner",
          System.nanoTime() < deadline);
      var thread = contender.get();
      if (thread != null && thread.getState() == Thread.State.BLOCKED) {
        var info = threads.getThreadInfo(thread.threadId());
        if (info != null && info.getLockOwnerId() == owner.threadId()) {
          return true;
        }
      }
      Thread.yield();
    }
    return false;
  }

  @Test
  public void contentUpdateReplacesReaderStoreAcrossExpiry() throws Exception {
    assertCommitEffectAcrossExpiry(false, CommitEffect.CONTENT);
  }

  @Test
  public void versionUpdateKeepsHolderFromReaderStoreAcrossExpiry() throws Exception {
    assertCommitEffectAcrossExpiry(false, CommitEffect.VERSION);
  }

  @Test
  public void removalClearsReaderStoreAcrossExpiry() throws Exception {
    assertCommitEffectAcrossExpiry(false, CommitEffect.REMOVE);
  }

  @Test
  public void contentUpdateReplacesFillAcrossExpiry() throws Exception {
    assertCommitEffectAcrossExpiry(true, CommitEffect.CONTENT);
  }

  @Test
  public void versionUpdateKeepsHolderAndChargeFromFillAcrossExpiry() throws Exception {
    assertCommitEffectAcrossExpiry(true, CommitEffect.VERSION);
  }

  @Test
  public void removalClearsFillAcrossExpiry() throws Exception {
    assertCommitEffectAcrossExpiry(true, CommitEffect.REMOVE);
  }

  private enum CommitEffect {
    CONTENT, VERSION, REMOVE
  }

  private void assertCommitEffectAcrossExpiry(boolean fill, CommitEffect effect) throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    var beforeInstall = new CountDownLatch(1);
    var resumeReader = new CountDownLatch(1);
    var readingThread = new AtomicReference<Thread>();
    var writingThread = new AtomicReference<Thread>();
    var readerReads = new AtomicInteger();
    var target = new StorageRecordCache(4096, Duration.ofSeconds(10), () -> {
      long now = nanos.get();
      // Store uses its locked time sample to check expiry and set the new write time.
      // Reweigh checks expiry with its first sample and sets write time with its second.
      if (Thread.currentThread() == readingThread.get()
          && readerReads.incrementAndGet() == (fill ? 2 : 1)) {
        beforeInstall.countDown();
        await(resumeReader);
      }
      return now;
    }, tasks::add, Scheduler.disabledScheduler());
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    var held = original.sharedValues();
    var marker = target.placeMarker(ID);
    assertNotNull(marker);
    if (fill) {
      assertTrue(target.store(ID, marker, original));
    }
    drainMaintenance(tasks);
    var item = text("large", 140);
    boolean writerBlocked;
    nanos.set(Duration.ofSeconds(9).toNanos());
    try (var workers = Executors.newFixedThreadPool(2)) {
      var reader = workers.submit(() -> {
        readingThread.set(Thread.currentThread());
        if (fill) {
          target.addSharedValue(ID, held, item);
        } else {
          assertTrue(target.store(ID, marker, original));
        }
      });
      Future<?> writer;
      try {
        await(beforeInstall);
        nanos.set(Duration.ofSeconds(10).toNanos());
        writer = workers.submit(() -> {
          writingThread.set(Thread.currentThread());
          switch (effect) {
            case CONTENT -> target.updateContent(ID, 8, (byte) 2, EMPTY_ENTRY_WEIGHT);
            case VERSION -> target.updateVersion(ID, 9);
            case REMOVE -> target.remove(ID);
          }
        });
        writerBlocked = blockedBeforeCompletion(writingThread, writer, readingThread.get());
      } finally {
        resumeReader.countDown();
      }
      reader.get(10, TimeUnit.SECONDS);
      writer.get(10, TimeUnit.SECONDS);
    }
    drainMaintenance(tasks);
    if (fill) {
      assertSame(item, held.get(item.name()));
    }

    if (effect == CommitEffect.REMOVE) {
      assertNotNull("Removal must leave the key vacant", target.placeMarker(ID));
    } else {
      var live = target.lookup(ID, VISIBLE);
      assertNotNull("The commit must leave the updated entry live", live);
      if (effect == CommitEffect.CONTENT) {
        assertEquals("Content update must install version 8", 8, live.version());
        assertEquals(2, live.type());
        assertNotSame(held, live.sharedValues());
        assertNull(live.sharedValues().get(item.name()));
        assertEquals(EMPTY_ENTRY_WEIGHT, live.weight());
      } else {
        assertEquals("Version update must install version 9", 9, live.version());
        assertEquals(1, live.type());
        assertSame(held, live.sharedValues());
        int expectedWeight = fill ? 64 + 32 + 2 * (item.name().length() + 140)
            : EMPTY_ENTRY_WEIGHT;
        assertEquals(expectedWeight, live.weight());
      }
      assertEquals(live.weight(), recordedWeight(backingCache(target)));
    }
    assertTrue("The commit effect must wait for the reader's cache operation", writerBlocked);
  }

  @Test
  public void commitEffectsOnAbsentKeysNeverInsertAnItem() {
    cache.updateContent(ID, 8, (byte) 2, EMPTY_ENTRY_WEIGHT);
    assertVacantAndClearMarker();
    cache.updateVersion(ID, 9);
    assertVacantAndClearMarker();
    cache.remove(ID);
    assertVacantAndClearMarker();
  }

  private void assertVacantAndClearMarker() {
    var marker = cache.placeMarker(ID);
    assertNotNull("The commit effect must leave the key vacant", marker);
    cache.removeMarker(ID, marker);
  }

  @Test
  public void contentUpdateRejectsLateChargeWithoutChangingReplacementWeightOrExpiry()
      throws Exception {
    withPausedWeightUpdate(4096, target -> {
      nanos.set(Duration.ofSeconds(2).toNanos());
      target.updateContent(ID, 8, (byte) 2, EMPTY_ENTRY_WEIGHT);
      nanos.set(Duration.ofSeconds(4).toNanos());
    }, target -> {
      var current = target.lookup(ID, VISIBLE);
      assertEquals(8, current.version());
      assertEquals(2, current.type());
      assertEquals(EMPTY_ENTRY_WEIGHT, current.weight());
      assertTrue(current.sharedValues().isEmpty());
      nanos.set(Duration.ofSeconds(13).toNanos());
      assertNull(target.lookup(ID, VISIBLE));
    });
  }

  @Test
  public void firstFillInAnEmptyStaleHolderLeavesTheReplacementAndItsExpiryIntact() {
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    seed(cache, original);
    nanos.set(Duration.ofSeconds(2).toNanos());
    cache.updateContent(ID, 8, (byte) 2, EMPTY_ENTRY_WEIGHT);
    var replacement = cache.lookup(ID, VISIBLE);
    assertTrue(original.sharedValues().isEmpty());
    assertNotSame(original.sharedValues(), replacement.sharedValues());

    nanos.set(Duration.ofSeconds(4).toNanos());
    var late = text("large", 140);
    cache.addSharedValue(ID, original.sharedValues(), late);
    var current = cache.lookup(ID, VISIBLE);
    assertSame(replacement, current);
    assertSame(replacement.sharedValues(), current.sharedValues());
    assertEquals(EMPTY_ENTRY_WEIGHT, current.weight());
    assertSame(late, original.sharedValues().get(late.name()));
    nanos.set(Duration.ofSeconds(13).toNanos());
    assertNull(cache.lookup(ID, VISIBLE));
  }

  @Test
  public void pausedWeightUpdateDoesNotRestoreRemovedOrEvictedEntries() throws Exception {
    withPausedWeightUpdate(4096, target -> target.remove(ID),
        StorageRecordCacheTest::assertVacant);
    // The queued maintenance evicts the overweight seed before the weight remap runs.
    withPausedWeightUpdate(128, target -> assertNull(target.lookup(ID, VISIBLE)),
        StorageRecordCacheTest::assertVacant);
  }

  @Test
  public void overAdvanceFillDoesNotReinsertAnExpiredEntry() throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    var target = new StorageRecordCache(4096, Duration.ofSeconds(10), nanos::get,
        tasks::add, Scheduler.disabledScheduler());
    var original = entry(5, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    drainMaintenance(tasks);

    nanos.set(Duration.ofSeconds(10).toNanos());
    var item = text("large", 140);
    target.addSharedValue(ID, original.sharedValues(), item);
    assertSame(item, original.sharedValues().get(item.name()));
    assertEquals(0, backingCache(target).estimatedSize());
    assertVacant(target);
  }

  private static void assertVacant(StorageRecordCache target) {
    assertNull(target.lookup(ID, VISIBLE));
    assertNotNull(target.placeMarker(ID));
  }

  @Test
  public void pausedWeightUpdateDoesNotInsertIntoAVacantSuccessor() throws Exception {
    withPausedWeightUpdate(4096, StorageRecordCache::retire, StorageRecordCacheTest::assertVacant);
  }

  @Test
  public void pausedWeightUpdateCannotCrossRetirementOrReplaceAMarker() throws Exception {
    withPausedWeightUpdate(4096, target -> {
      target.retire();
      seed(target, entry(8, EMPTY_ENTRY_WEIGHT));
    }, target -> {
      assertEquals(8, target.lookup(ID, VISIBLE).version());
      assertEquals(EMPTY_ENTRY_WEIGHT, target.lookup(ID, VISIBLE).weight());
    });
    var marker = new AtomicReference<StorageRecordCache.Marker>();
    withPausedWeightUpdate(4096, target -> {
      target.remove(ID);
      marker.set(target.placeMarker(ID));
      assertNotNull(marker.get());
    }, target -> assertTrue(target.store(ID, marker.get(), entry(8, EMPTY_ENTRY_WEIGHT))));
  }

  private void withPausedWeightUpdate(int budget, Consumer<StorageRecordCache> interleave,
      Consumer<StorageRecordCache> check) throws Exception {
    var tasks = new ConcurrentLinkedQueue<Runnable>();
    var inside = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var pause = new AtomicBoolean();
    var target = new StorageRecordCache(budget, Duration.ofSeconds(10), nanos::get,
        tasks::add, Scheduler.disabledScheduler());
    var delegate = SharedRecordValues.empty();
    var held = mock(SharedRecordValues.class, delegatesTo(delegate));
    // Pause after generation capture but before Caffeine takes any lock.
    doAnswer(call -> {
      IntConsumer charge = call.getArgument(1);
      delegate.add(call.getArgument(0), delta -> {
        if (pause.compareAndSet(true, false)) {
          inside.countDown();
          await(resume);
        }
        charge.accept(delta);
      });
      return null;
    }).when(held).add(any(), any());
    var original = new StorageRecordCacheEntry(5, (byte) 1, held, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    target.addSharedValue(ID, original.sharedValues(), text("prior", 64));
    try (var reader = Executors.newSingleThreadExecutor()) {
      pause.set(true);
      var fill = reader.submit(() -> target.addSharedValue(ID, original.sharedValues(),
          text("large", 140)));
      try {
        await(inside);
        assertNull(original.sharedValues().get("large"));
        drainMaintenance(tasks);
        interleave.accept(target);
      } finally {
        resume.countDown();
      }
      fill.get(10, TimeUnit.SECONDS);
    }
    assertNotNull(original.sharedValues().get("large"));
    check.accept(target);
  }

  private static SharedRecordValues.Item text(String name, int length) {
    return new SharedRecordValues.Item(name, "v".repeat(length), STRING);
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
    var target = new StorageRecordCache(2 * EMPTY_ENTRY_WEIGHT, Duration.ofSeconds(10), () -> {
      if (fail.getAndSet(false)) {
        throw failure;
      }
      return 0;
    }, Runnable::run, Scheduler.disabledScheduler());
    var original = entry(4, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    var otherEntry = entry(5, EMPTY_ENTRY_WEIGHT);
    assertTrue(target.store(otherId, target.placeMarker(otherId), otherEntry));
    assertSame(original, target.lookup(ID, VISIBLE));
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
  public void failedWeightWriteDoesNotPublishAndRetiresCurrentGeneration() {
    var ticker = mock(Ticker.class);
    var target = cacheWithTicker(ticker);
    var original = entry(4, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    var otherId = new RecordId(1, 2);
    var otherEntry = entry(5, EMPTY_ENTRY_WEIGHT);
    assertTrue(target.store(otherId, target.placeMarker(otherId), otherEntry));
    assertSame(otherEntry, target.lookup(otherId, VISIBLE));
    var failure = new IllegalStateException("ticker failure");
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      when(ticker.read()).thenThrow(failure).thenReturn(0L);
      target.addSharedValue(ID, original.sharedValues(), text("large", 140));
      verify(log).error(target, "Retired storage record cache after failure", failure);
    }
    assertNull(original.sharedValues().get("large"));
    assertNull(target.lookup(ID, VISIBLE));
    assertNull(target.lookup(otherId, VISIBLE));
    var replacement = entry(6, EMPTY_ENTRY_WEIGHT);
    seed(target, replacement);
    assertSame(replacement, target.lookup(ID, VISIBLE));
  }

  @Test
  public void failedWeightWriteInDetachedGenerationLeavesSuccessorIntact() {
    var ticker = mock(Ticker.class);
    var target = cacheWithTicker(ticker);
    var original = entry(4, EMPTY_ENTRY_WEIGHT);
    var successor = entry(5, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    var failure = new IllegalStateException("ticker failure");
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      when(ticker.read()).thenAnswer(ignored -> {
        // Retire as the old generation starts the Caffeine write, then fail that write.
        target.retire();
        seed(target, successor);
        throw failure;
      }).thenReturn(0L);
      target.addSharedValue(ID, original.sharedValues(), text("large", 140));
      verify(log).error(target, "Retired storage record cache after failure", failure);
    }
    assertNull(original.sharedValues().get("large"));
    assertSame(successor, target.lookup(ID, VISIBLE));
  }

  @Test
  public void overAdvanceFillAfterDisablePublishesOnlyInHeldValues() {
    var original = entry(4, EMPTY_ENTRY_WEIGHT);
    seed(cache, original);
    cache.disableUntilOpen();
    var item = text("large", 140);
    cache.addSharedValue(ID, original.sharedValues(), item);
    assertSame(item, original.sharedValues().get(item.name()));
    assertNull(cache.lookup(ID, VISIBLE));
    assertNull(cache.placeMarker(ID));
  }

  @Test
  public void failedWeightWriteAndFailedRetirementDisableCacheWithoutPublishing() {
    var ticker = mock(Ticker.class);
    var target = cacheWithTicker(ticker);
    var original = entry(4, EMPTY_ENTRY_WEIGHT);
    seed(target, original);
    var failure = new IllegalStateException("ticker failure");
    var retirementFailure = new LinkageError("builder failure");
    var log = mock(LogManager.class);
    try (var caffeine = mockStatic(Caffeine.class); var logging = mockStatic(LogManager.class)) {
      caffeine.when(Caffeine::newBuilder).thenThrow(retirementFailure);
      logging.when(LogManager::instance).thenReturn(log);
      when(ticker.read()).thenThrow(failure).thenReturn(0L);
      target.addSharedValue(ID, original.sharedValues(), text("large", 140));
      verify(log).error(target, "Retired storage record cache after failure", failure);
      verify(log).error(target, "Retired storage record cache after failure", retirementFailure);
    }
    assertNull(original.sharedValues().get("large"));
    assertNull(target.lookup(ID, VISIBLE));
    assertNull(target.placeMarker(ID));
  }

  private static StorageRecordCache cacheWithTicker(Ticker ticker) {
    return new StorageRecordCache(4096, Duration.ofSeconds(10), ticker,
        Runnable::run, Scheduler.disabledScheduler());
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

  private static java.util.Map<?, StorageRecordCache.Item> backingMap(StorageRecordCache target)
      throws Exception {
    return backingCache(target).asMap();
  }

  @SuppressWarnings("unchecked")
  private static Cache<?, StorageRecordCache.Item> backingCache(StorageRecordCache target)
      throws Exception {
    var current = StorageRecordCache.class.getDeclaredField("current");
    current.setAccessible(true);
    var generation = ((AtomicReference<?>) current.get(target)).get();
    var backing = generation.getClass().getDeclaredField("cache");
    backing.setAccessible(true);
    return (Cache<?, StorageRecordCache.Item>) backing.get(generation);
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
