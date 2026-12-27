package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_ENABLED;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_EXPIRY_SECONDS;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_MAX_WEIGHT;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Scheduler;
import com.github.benmanes.caffeine.cache.Ticker;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.StorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityHelper;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import it.unimi.dsi.fastutil.HashCommon;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;

/** Storage-local cache of shared values. Callers supply immutable record IDs. */
public final class StorageRecordCache {

  static final int BASE_ENTRY_WEIGHT = 64;
  public static final int EMPTY_ENTRY_WEIGHT = BASE_ENTRY_WEIGHT + HashSharedRecordValues.ADVANCE;

  sealed interface Item permits StorageRecordCacheEntry, Marker {
    int weight();
  }

  public sealed interface LoadResult permits Hit, Marker, Miss {
  }

  public record Hit(StorageRecordCacheEntry entry) implements LoadResult {
  }

  public enum Miss implements LoadResult {
    WITHOUT_MARKER
  }

  public static final class Marker implements Item, LoadResult {
    // Keep only the generation identity, not its contents.
    private final Object epoch;

    private Marker(Object epoch) {
      this.epoch = epoch;
    }

    @Override
    public int weight() {
      return 64;
    }
  }

  private record CacheKey(int collection, long position) implements Comparable<CacheKey> {

    private CacheKey(RecordId id) {
      this(id.collectionId(), id.collectionPosition());
    }

    @Override
    public int hashCode() {
      return hashRecordId(collection, position);
    }

    @Override
    public int compareTo(CacheKey other) {
      // ConcurrentHashMap can order equal hashes in a tree bin by this concrete key type.
      var result = Integer.compare(collection, other.collection);
      return result != 0 ? result : Long.compare(position, other.position);
    }
  }

  /** Mixes the fields independently for both cached and staged record IDs. */
  public static int hashRecordId(int collection, long position) {
    return Integer.rotateLeft(HashCommon.mix(collection), 16)
        ^ Long.hashCode(HashCommon.mix(position));
  }

  private record Generation(Object epoch, Cache<CacheKey, Item> cache) {
  }

  private final AtomicReference<Generation> current = new AtomicReference<>();
  private final long maxWeight;
  private final Duration expiry;
  private final Ticker ticker;
  private final Executor executor;
  private final Scheduler scheduler;
  private volatile UnaryOperator<Cache<?, ?>> generationTestHook;

  StorageRecordCache(long maxWeight, Duration expiry, Ticker ticker, Executor executor,
      Scheduler scheduler) {
    this.maxWeight = maxWeight;
    this.expiry = expiry;
    this.ticker = ticker;
    this.executor = executor;
    this.scheduler = scheduler;
    current.set(newGeneration());
  }

  @Nullable static StorageRecordCache open(StorageConfiguration storage,
      ContextConfiguration context) {
    try {
      var enabled = option(storage, context, STORAGE_RECORD_CACHE_ENABLED);
      if (!"true".equalsIgnoreCase(enabled)) {
        if (!"false".equalsIgnoreCase(enabled)) {
          LogManager.instance().warn(storage,
              "Invalid value '%s' for %s. Storage record cache is off.",
              new Object[] {enabled, STORAGE_RECORD_CACHE_ENABLED.getKey()});
        }
        return null;
      }
      return new StorageRecordCache(
          Long.parseLong(option(storage, context, STORAGE_RECORD_CACHE_MAX_WEIGHT)),
          Duration.ofSeconds(
              Long.parseLong(option(storage, context, STORAGE_RECORD_CACHE_EXPIRY_SECONDS))),
          Ticker.systemTicker(), ForkJoinPool.commonPool(), Scheduler.systemScheduler());
    } catch (Throwable failure) {
      logFailure(storage, failure);
      return null;
    }
  }

  private static String option(StorageConfiguration storage, ContextConfiguration context,
      GlobalConfiguration key) {
    var value = storage.getProperty(key.getKey());
    return value != null ? value : context.getValueAsString(key);
  }

  /** Only tests set this hook. It receives each new backing cache. */
  void setGenerationTestHook(@Nullable UnaryOperator<Cache<?, ?>> hook) {
    generationTestHook = hook;
  }

  @SuppressWarnings("unchecked")
  private Generation newGeneration() {
    var epoch = new Object();
    var cache = Caffeine.newBuilder()
        .maximumWeight(maxWeight)
        .weigher((CacheKey key, Item item) -> item.weight())
        // Caffeine can retain the prior write time, so rapid replacements can expire up to 1s early.
        .expireAfterWrite(expiry)
        .ticker(ticker)
        .executor(executor)
        .scheduler(scheduler)
        .build();
    var hook = generationTestHook;
    return new Generation(epoch, hook == null ? cache : (Cache<CacheKey, Item>) hook.apply(cache));
  }

  /** Looks up a load or reserves its vacant slot with a caller-owned marker. */
  public LoadResult lookupOrPlaceMarker(RecordId id, AtomicOperationsSnapshot snapshot) {
    try {
      var generation = current.get();
      if (generation == null) {
        return Miss.WITHOUT_MARKER;
      }
      // Caffeine reports live accesses without waiting for the node or eviction lock.
      // It decides absence and expiry atomically when installing the marker.
      var marker = new Marker(generation.epoch);
      var item = generation.cache.asMap().putIfAbsent(new CacheKey(id), marker);
      if (item == null) {
        return generation == current.get() ? marker : Miss.WITHOUT_MARKER;
      }
      if (item instanceof StorageRecordCacheEntry entry && EntityHelper.isEntity(entry.type())
          && snapshot.isEntryVisible(entry.version()) && entry.version() <= snapshot.snapshotTs()
          && generation == current.get()) {
        return new Hit(entry);
      }
    } catch (Throwable failure) {
      recover(failure);
    }
    return Miss.WITHOUT_MARKER;
  }

  @Nullable public StorageRecordCacheEntry lookup(RecordId id, AtomicOperationsSnapshot snapshot) {
    try {
      var generation = current.get();
      if (generation == null) {
        return null;
      }
      // Report access for eviction. Only try its lock to hand maintenance to the shared executor.
      var item = generation.cache.getIfPresent(new CacheKey(id));
      return item instanceof StorageRecordCacheEntry entry
          && snapshot.isEntryVisible(entry.version()) && generation == current.get() ? entry : null;
    } catch (Throwable failure) {
      recover(failure);
      return null;
    }
  }

  @Nullable public Marker placeMarker(RecordId id) {
    try {
      return modify(generation -> {
        var marker = new Marker(generation.epoch);
        return generation.cache.asMap().putIfAbsent(new CacheKey(id), marker) == null ? marker
            : null;
      });
    } catch (Throwable failure) {
      recover(failure);
      return null;
    }
  }

  public boolean store(RecordId id, Marker marker, StorageRecordCacheEntry entry) {
    try {
      // A replacement in a detached map does not install an entry in the active cache.
      return Boolean.TRUE.equals(modify(generation -> marker.epoch == generation.epoch
          && generation.cache.asMap().replace(new CacheKey(id), marker, entry)
          && generation == current.get()));
    } catch (Throwable failure) {
      recover(failure);
      return false;
    }
  }

  public void removeMarker(RecordId id, Marker marker) {
    try {
      modify(generation -> marker.epoch == generation.epoch
          && generation.cache.asMap().remove(new CacheKey(id), marker));
    } catch (Throwable failure) {
      recover(failure);
    }
  }

  public void updateContent(RecordId id, long version, byte type, int weight) {
    try {
      update(id, entry -> new StorageRecordCacheEntry(version, type, SharedRecordValues.empty(),
          weight));
    } catch (Throwable failure) {
      recover(failure);
    }
  }

  public void updateVersion(RecordId id, long version) {
    try {
      update(id, entry -> new StorageRecordCacheEntry(version, entry.type(), entry.sharedValues(),
          entry.weight()));
    } catch (Throwable failure) {
      recover(failure);
    }
  }

  /** Adds a decoded item to the holder obtained by the reader for this record. */
  void addSharedValue(RecordId id, SharedRecordValues values, SharedRecordValues.Item item) {
    var generation = current.get();
    try {
      values.add(item, delta -> updateWeight(generation, id, values, delta));
    } catch (Throwable failure) {
      // Do not retire a successor if the failed fill was already in a detached generation.
      if (generation != null && generation == current.get()) {
        try {
          current.compareAndSet(generation, newGeneration());
        } catch (Throwable retirementFailure) {
          current.compareAndSet(generation, null);
          logFailure(this, retirementFailure);
        }
      }
      logFailure(this, failure);
    }
  }

  private static void updateWeight(@Nullable Generation generation, RecordId id,
      SharedRecordValues values, int delta) {
    if (generation == null) {
      return;
    }
    try {
      // Take the bin lock before checking expiry. A version update can be refreshing the entry.
      generation.cache.asMap().compute(new CacheKey(id), (key, item) -> {
        if (item == null) {
          return null;
        }
        if (item instanceof StorageRecordCacheEntry entry && entry.sharedValues() == values) {
          return new StorageRecordCacheEntry(entry.version(), entry.type(), values,
              Math.addExact(entry.weight(), delta));
        }
        // Returning the old value would still touch its expiry or eviction metadata.
        throw UnchangedEntry.INSTANCE;
      });
    } catch (UnchangedEntry ignored) {
      // A marker or a different holder must remain untouched.
    }
  }

  private static final class UnchangedEntry extends RuntimeException {

    private static final UnchangedEntry INSTANCE = new UnchangedEntry();

    private UnchangedEntry() {
      super(null, null, false, false);
    }
  }

  private void update(RecordId id,
      Function<StorageRecordCacheEntry, StorageRecordCacheEntry> next) {
    // Check expiry under the bin lock so an in-flight store or reweigh cannot hide the entry.
    modify(generation -> generation.cache.asMap().compute(new CacheKey(id),
        (key, item) -> item instanceof StorageRecordCacheEntry entry ? next.apply(entry) : null));
  }

  /** Removes either an entry or a marker. */
  public void remove(RecordId id) {
    try {
      modify(generation -> generation.cache.asMap().remove(new CacheKey(id)));
    } catch (Throwable failure) {
      recover(failure);
    }
  }

  private volatile Runnable retireTestHook;

  void setRetireTestHook(@Nullable Runnable hook) {
    retireTestHook = hook;
  }

  public void retire() {
    try {
      var generation = current.get();
      if (generation != null) {
        var hook = retireTestHook;
        if (hook != null) {
          hook.run();
        }
        // A concurrent retirement or disable already detached this generation if the CAS loses.
        current.compareAndSet(generation, newGeneration());
      }
    } catch (Throwable failure) {
      disableUntilOpen();
      logFailure(this, failure);
    }
  }

  public void disableUntilOpen() {
    // The recovery fallback is a single reference write with no allocation or cache call.
    current.set(null);
  }

  private <T> T modify(Function<Generation, T> operation) {
    var generation = current.get();
    // In-flight operations can reach only the generation they captured.
    return generation == null ? null : operation.apply(generation);
  }

  void recover(Throwable failure) {
    retire();
    logFailure(this, failure);
  }

  public static void reportWriteFailure(Throwable failure) {
    logFailure(StorageRecordCache.class, "Storage record cache writer failed", failure);
  }

  private static void logFailure(Object source, Throwable failure) {
    logFailure(source, "Retired storage record cache after failure", failure);
  }

  @SuppressWarnings("SystemOut") // Best-effort fallback if the log manager is unavailable.
  private static void logFailure(Object source, String message, Throwable failure) {
    try {
      LogManager.instance().error(source, message, failure);
    } catch (Throwable loggingFailure) {
      try {
        System.err.println(message);
        failure.printStackTrace(System.err);
      } catch (Throwable ignored) {
        // Diagnostic failures cannot escape the cache.
      }
    }
  }
}
