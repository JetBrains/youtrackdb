package com.jetbrains.youtrackdb.internal.core.storage.collection.v2;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ByteSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.ValidationException;
import com.jetbrains.youtrackdb.internal.core.storage.PhysicalPosition;
import com.jetbrains.youtrackdb.internal.core.storage.RawPageBuffer;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection.ReadHead;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailedException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailureCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailureCounters.Cause;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPage;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPositionMap;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPositionMapBucket;
import com.jetbrains.youtrackdb.internal.core.storage.collection.PaginatedCollection;
import com.jetbrains.youtrackdb.internal.core.storage.collection.PaginatedCollection.RECORD_STATUS;
import com.jetbrains.youtrackdb.internal.core.storage.collection.SnapshotKey;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.CollectionAccessProbe.PageRequest;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.CollectionBrowsePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationTestBridge;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import it.unimi.dsi.fastutil.ints.IntSets;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import org.assertj.core.api.Assertions;
import org.assertj.core.api.SoftAssertions;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * Tests for optimistic read paths in {@link PaginatedCollectionV2}. The collection tries an
 * optimistic read before falling back to the pinned path under lock. Browse reads the map
 * optimistically but uses pinned reads for record contents.
 *
 * <p>Each test gets a fresh database and collection to ensure full isolation — no state leaks
 * between tests.
 *
 * <p>The following optimistic code paths are covered:
 * <ul>
 *   <li>{@code readRecord} / {@code doReadRecordOptimistic} / {@code doReadRecordOptimisticInner}
 *   <li>{@code getPhysicalPosition}, {@code exists}
 *   <li>{@code getFirstPosition}, {@code getLastPosition}
 *   <li>{@code higherPositions}, {@code ceilingPositions}, {@code lowerPositions},
 *       {@code floorPositions}
 *   <li>{@code getRecordStatus}
 *   <li>{@code getEntries} / {@code doGetEntries}
 *   <li>{@code nextPage} / {@code doNextPage}
 * </ul>
 *
 * <p>The FreeSpaceMap and CollectionPositionMapV2 optimistic paths are exercised indirectly
 * through the PaginatedCollectionV2 read operations.
 */
@Category(SequentialTest.class)
public class PaginatedCollectionV2OptimisticReadTest {

  private YouTrackDBImpl youTrackDB;
  private AbstractStorage storage;
  private PaginatedCollectionV2 collection;
  private String buildDirectory;
  private static final String DB_NAME = "optimisticReadTest";

  @Before
  public void setUp() throws IOException {
    buildDirectory = System.getProperty("buildDirectory");
    if (buildDirectory == null || buildDirectory.isEmpty()) {
      buildDirectory = ".";
    }
    buildDirectory += File.separator
        + PaginatedCollectionV2OptimisticReadTest.class.getSimpleName();
    FileUtils.deleteRecursively(new File(buildDirectory));

    youTrackDB = (YouTrackDBImpl) YourTracks.instance(buildDirectory);
    youTrackDB.create(DB_NAME, DatabaseType.DISK,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    var session = youTrackDB.open(DB_NAME, "admin", "admin");
    storage = (AbstractStorage) session.getStorage();

    collection = new PaginatedCollectionV2("optReadCollection", storage);
    collection.configure(55, "optReadCollection");
    atomicOps().executeInsideAtomicOperation(
        op -> collection.create(op));
  }

  @After
  public void tearDown() {
    youTrackDB.drop(DB_NAME);
    youTrackDB.close();
  }

  private AtomicOperationsManager atomicOps() {
    return storage.getAtomicOperationsManager();
  }

  /**
   * Closes and reopens the database so all pages are evicted from the write
   * cache. After reopening, any page load goes through the read cache,
   * enabling the optimistic read path.
   */
  private void flushToReadCache() {
    youTrackDB.close();
    youTrackDB = (YouTrackDBImpl) YourTracks.instance(buildDirectory);
    var session = youTrackDB.open(DB_NAME, "admin", "admin");
    storage = (AbstractStorage) session.getStorage();

    // Reopen the collection with the new storage reference.
    collection = new PaginatedCollectionV2("optReadCollection", storage);
    try {
      collection.configure(55, "optReadCollection");
      atomicOps().executeInsideAtomicOperation(
          op -> collection.open(op));

      // Warm-up: read all existing records to populate the read cache
      // with all collection pages.
      // Warm the collection pages so these tests exercise cache hits.
      atomicOps().executeInsideAtomicOperation(op -> {
        var first = collection.getFirstPosition(op);
        var last = collection.getLastPosition(op);
        collection.getEntries(op);
        var positions = collection.ceilingPositions(
            new PhysicalPosition(first), Integer.MAX_VALUE, op);
        for (var pos : positions) {
          collection.readRecord(pos.collectionPosition, op).toRawBuffer();
        }
      });
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  public void emptyReadsAndMissingRecordWritesNeverCreatePagesEvenAfterReopen()
      throws IOException {
    assertRootExtents(0, 0, 0, 0);
    assertEmptyReads();
    atomicOps().executeInsideAtomicOperation(op -> {
      Assert.assertFalse(collection.deleteRecord(op, 0));
      Assert.assertThrows(RecordNotFoundException.class,
          () -> collection.updateRecord(0, new byte[] {1}, (byte) 2, op));
      Assert.assertThrows(RecordNotFoundException.class,
          () -> collection.updateRecordVersion(0, op));
    });
    assertRootExtents(0, 0, 0, 0);
    flushToReadCache();
    assertEmptyReads();
    assertRootExtents(0, 0, 0, 0);
  }

  @Test
  public void pagelessPointReadDoesNotRequestRootEvenOnPinnedFallback() throws IOException {
    var probe = new CollectionAccessProbe(storage, collection);
    var epoch = AtomicOperationTestBridge.applyPhaseEpoch(atomicOps(), collection.getLockName());
    var map = fileId(".cpm");
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      Assert.assertThrows(RecordNotFoundException.class, () -> collection.readRecord(0, observed));
      Assertions.assertThat(probe.extents).containsExactly(map);
      Assertions.assertThat(probe.pages).isEmpty();

      probe.clear();
      epoch.enterApplyPhase();
      try {
        Assert.assertThrows(RecordNotFoundException.class,
            () -> collection.readRecord(0, observed));
        // One extent check in each attempt proves that pinned fallback was reached.
        Assertions.assertThat(probe.extents).containsExactly(map, map);
        Assertions.assertThat(probe.pages).isEmpty();
      } finally {
        epoch.exitApplyPhase();
      }
    });
    assertRootExtents(0, 0, 0, 0);
  }

  @Test
  public void completeCollectionWithExistingTailOverlayDiscoversRootsOnlyOnce() throws IOException {
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    var data = collection.getFileId();
    var map = fileId(".cpm");
    var fsm = fileId(".fsm");
    var dirty = fileId(".dpb");
    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      // Reclamation can acquire a tail write overlay before its first map lookup.
      try (var ignored = op.loadPageForWrite(data, 1, 1, true)) {
        var observed = probe.observe(op);
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT,
            collection.getRecordStatus(0, observed));
        Assertions.assertThat(probe.extents).containsExactly(map, map, data, fsm, dirty);
        probe.clear();
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT,
            collection.getRecordStatus(0, observed));
        Assertions.assertThat(probe.extents).isEmpty();
      }
    });
  }

  @Test
  public void repeatedReservationsReuseLocalBootstrapBesideThreeCommittedRoots()
      throws IOException {
    var data = collection.getFileId();
    var map = fileId(".cpm");
    var fsm = fileId(".fsm");
    var dirty = fileId(".dpb");
    atomicOps().executeInsideAtomicOperation(op -> {
      try (var entry = op.allocatePageForWrite(data, 0)) {
        new PaginatedCollectionStateV2(entry).setFileSize(0);
      }
      try (var entry = op.allocatePageForWrite(fsm, 0)) {
        new FreeSpaceMapPage(entry).init();
      }
      try (var entry = op.allocatePageForWrite(dirty, 0)) {
        new DirtyPageBitSetPage(entry).init();
      }
    });

    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      Assert.assertEquals(0, collection.allocatePosition((byte) 2, observed).collectionPosition);
      Assertions.assertThat(probe.extents).contains(data, fsm, dirty, map);
      probe.clear();

      Assert.assertEquals(1, collection.allocatePosition((byte) 2, observed).collectionPosition);
      Assertions.assertThat(probe.extents).isEmpty();
      assertRequests(probe, new PageRequest("write", map, 0), new PageRequest("write", map, 1));
      Assert.assertFalse(rootsPresent());
    });
    assertRootExtents(1, 2, 1, 1);
  }

  @Test
  public void warmReadsAndWritesMatchBasePageRequestsAndExtentQueries() throws IOException {
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    var data = collection.getFileId();
    var map = fileId(".cpm");
    var fsm = fileId(".fsm");
    var dirty = fileId(".dpb");
    var probe = new CollectionAccessProbe(storage, collection);

    // A read-only operation discovers complete roots under lock after the optimistic map probe.
    atomicOps().executeInsideAtomicOperation(op -> {
      Assert.assertTrue(collection.exists(0, probe.observe(op)));
      Assertions.assertThat(probe.extents).containsExactly(map, map, data, fsm, dirty);
    });

    // Both reads request the map root, map bucket and data page optimistically.
    // Neither read queries file extents.
    probe.clear();
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      var result = collection.readRecord(0, observed);
      Assert.assertTrue(result instanceof RawPageBuffer);
      Assert.assertArrayEquals(new byte[] {9}, result.toRawBuffer().buffer());
      assertRequests(probe, new PageRequest("optimistic", map, 0),
          new PageRequest("optimistic", map, 1), new PageRequest("optimistic", data, 1));
      Assertions.assertThat(probe.extents).isEmpty();

      probe.clear();
      Assert.assertTrue(collection.exists(0, observed));
      assertRequests(probe, new PageRequest("optimistic", map, 0),
          new PageRequest("optimistic", map, 1), new PageRequest("optimistic", data, 1));
      Assertions.assertThat(probe.extents).isEmpty();
    });

    // Map allocate writes the root and non-full bucket. Reserved create skips allocate.
    probe.clear();
    var reserved = atomicOps().calculateInsideAtomicOperation(op -> {
      var position = collection.allocatePosition((byte) 2, probe.observe(op));
      assertRequests(probe, new PageRequest("write", map, 0), new PageRequest("write", map, 1));
      Assertions.assertThat(probe.extents).isEmpty();
      return position;
    });
    assertWarmCreateRequests(probe, data, map, fsm, reserved, 1);
    assertWarmCreateRequests(probe, data, map, fsm, null, 2);
  }

  @Test
  public void testSingleRecordLookupsOptimisticAndPinnedForAllMapStates() throws IOException {
    var empty = new CollectionAccessProbe(storage, collection);
    assertLookupPaths(empty, 0, null, false, RECORD_STATUS.NOT_EXISTENT, 0, false);

    createPointLookupRecord();
    var present = createPointLookupRecord();
    Assertions.assertThat(present.collectionPosition).isPositive();
    var allocated = atomicOps().calculateInsideAtomicOperation(
        op -> collection.allocatePosition((byte) 2, op));
    var removed = createPointLookupRecord();
    atomicOps().executeInsideAtomicOperation(
        op -> Assert.assertTrue(collection.deleteRecord(op, removed.collectionPosition)));

    flushToReadCache();
    var probe = new CollectionAccessProbe(storage, collection);
    assertLookupPaths(probe, present.collectionPosition, present, true, RECORD_STATUS.PRESENT, 2,
        true);
    assertLookupPaths(probe, allocated.collectionPosition, null, false, RECORD_STATUS.ALLOCATED, 2,
        false);
    assertLookupPaths(probe, removed.collectionPosition, null, false, RECORD_STATUS.REMOVED, 2,
        false);
    assertLookupPaths(probe, removed.collectionPosition + 1, null, false,
        RECORD_STATUS.NOT_EXISTENT,
        2, false);
    assertLookupPaths(probe, CollectionPositionMapBucket.MAX_ENTRIES, null, false,
        RECORD_STATUS.NOT_EXISTENT, 1, false);
    assertLookupPaths(probe, -1, null, false, RECORD_STATUS.NOT_EXISTENT, 0, false);
  }

  @Test
  public void testWarmSingleRecordLookupsPreservePinnedBehaviorAfterOperationEnds()
      throws IOException {
    var record = createPointLookupRecord();
    flushToReadCache();
    var probe = new CollectionAccessProbe(storage, collection);
    var position = record.collectionPosition;
    assertLookupPaths(probe, position, record, true, RECORD_STATUS.PRESENT, 2, true);
    Assert.assertTrue(rootsPresent());

    var operation = startOperation();
    var observed = probe.observe(operation);
    endOperation(operation, true);
    Assert.assertFalse(operation.isActive());

    var pinnedRoot = new PageRequest("pinned", fileId(".cpm"), 0);
    var inactiveMessage = "Atomic operation is not active and can not be used";
    var errors = new SoftAssertions();
    probe.clear();
    errors.assertThat(Assertions.catchThrowable(
        () -> collection.getPhysicalPosition(record, observed))).as("getPhysicalPosition")
        .isInstanceOf(DatabaseException.class).hasMessageContaining(inactiveMessage);
    errors.assertThat(probe.pages).as("getPhysicalPosition requests").containsExactly(pinnedRoot);

    probe.clear();
    errors.assertThat(Assertions.catchThrowable(() -> collection.exists(position, observed)))
        .as("exists").isInstanceOf(DatabaseException.class).hasMessageContaining(inactiveMessage);
    errors.assertThat(probe.pages).as("exists requests").containsExactly(pinnedRoot);

    probe.clear();
    errors.assertThat(Assertions.catchThrowable(
        () -> collection.getRecordStatus(position, observed))).as("getRecordStatus")
        .isInstanceOf(DatabaseException.class).hasMessageContaining(inactiveMessage);
    errors.assertThat(probe.pages).as("getRecordStatus requests").containsExactly(pinnedRoot);

    probe.clear();
    errors.assertThat(collection.getRecordStatus(-1, observed))
        .isEqualTo(RECORD_STATUS.NOT_EXISTENT);
    errors.assertThat(probe.pages).as("negative status requests").isEmpty();
    errors.assertAll();
  }

  @Test
  public void testSingleRecordLookupsOptimisticAndPinnedForFilledEntriesWithUnusualDataSlots()
      throws IOException {
    var record = createPointLookupRecord();
    flushToReadCache();
    var data = collection.getFileId();
    var probe = new CollectionAccessProbe(storage, collection);

    // The only record occupies slot 0 on the first data page.
    for (byte flag : new byte[] {0, 2}) {
      atomicOps().executeInsideAtomicOperation(op -> {
        try (var entry = op.loadPageForWrite(data, 1, 1, true)) {
          var page = new CollectionPage(entry);
          var bytes = page.deleteRecord(0, true);
          Assert.assertNotNull(bytes);
          bytes[bytes.length - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE] = flag;
          Assert.assertEquals(0, page.appendRecord(record.recordVersion, bytes, 0,
              IntSets.emptySet()));
        }
      });
      assertLookupPaths(probe, record.collectionPosition, flag == 0 ? null : record, true,
          RECORD_STATUS.PRESENT, 2, true);
    }

    atomicOps().executeInsideAtomicOperation(op -> {
      try (var entry = op.loadPageForWrite(data, 1, 1, true)) {
        Assert.assertNotNull(new CollectionPage(entry).deleteRecord(0, true));
      }
    });
    assertLookupPaths(probe, record.collectionPosition, null, false, RECORD_STATUS.PRESENT, 2,
        true);
  }

  @Test
  public void testSingleRecordLookupsOptimisticThenPinnedWhenARequiredPageHasOwnChanges()
      throws IOException {
    var record = createPointLookupRecord();
    flushToReadCache();
    var map = fileId(".cpm");
    var data = collection.getFileId();
    var probe = new CollectionAccessProbe(storage, collection);
    assertLookupPaths(probe, record.collectionPosition, record, true, RECORD_STATUS.PRESENT, 2,
        true);

    var operation = startOperation();
    try {
      var observed = probe.observe(operation);
      try (var entry = operation.loadPageForWrite(data, 1, 1, true)) {
        Assert.assertNotNull(new CollectionPage(entry).deleteRecord(0, true));
      }
      var dataRetry = List.of(new PageRequest("optimistic", map, 0),
          new PageRequest("optimistic", map, 1), new PageRequest("pinned", map, 0),
          new PageRequest("pinned", map, 1), new PageRequest("pinned", data, 1));
      probe.clear();
      Assert.assertNull(collection.getPhysicalPosition(record, observed));
      Assertions.assertThat(probe.pages).containsExactlyElementsOf(dataRetry);
      probe.clear();
      Assert.assertFalse(collection.exists(record.collectionPosition, observed));
      Assertions.assertThat(probe.pages).containsExactlyElementsOf(dataRetry);

      try (var entry = operation.loadPageForWrite(map, 1, 1, true)) {
        new CollectionPositionMapBucket(entry).remove(0, operation.getCommitTs());
      }
      probe.clear();
      Assert.assertEquals(RECORD_STATUS.REMOVED,
          collection.getRecordStatus(record.collectionPosition, observed));
      Assertions.assertThat(probe.pages).containsExactly(new PageRequest("optimistic", map, 0),
          new PageRequest("pinned", map, 0), new PageRequest("pinned", map, 1));
    } finally {
      endOperation(operation, false);
    }
  }

  @Test
  public void testInvalidBucketForcesPinnedRetryBeforeOptimisticDataRequest() throws IOException {
    var record = createPointLookupRecord();
    flushToReadCache();
    var map = fileId(".cpm");
    var data = collection.getFileId();
    var probe = new CollectionAccessProbe(storage, collection);
    var retry = List.of(new PageRequest("optimistic", map, 0),
        new PageRequest("optimistic", map, 1), new PageRequest("pinned", map, 0),
        new PageRequest("pinned", map, 1), new PageRequest("pinned", data, 1));

    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      var expectedPhysical = collection.getPhysicalPosition(record, observed);
      Assert.assertNotNull(expectedPhysical);
      var expectedExists = collection.exists(record.collectionPosition, observed);
      Assert.assertTrue(expectedExists);
      var expectedRecord = collection.readRecord(record.collectionPosition, observed).toRawBuffer();

      afterBucketRead("getEntryWithStatus", probe::finishOptimisticBucketRead, () -> {
        probe.invalidateOptimisticPageOnValidation(map, 1);
        var traces = new SoftAssertions();
        probe.clear();
        assertPhysicalResult(expectedPhysical, collection.getPhysicalPosition(record, observed));
        assertInvalidBucketRetry(traces, probe, "getPhysicalPosition", retry);

        probe.clear();
        Assert.assertEquals(expectedExists, collection.exists(record.collectionPosition, observed));
        assertInvalidBucketRetry(traces, probe, "exists", retry);

        probe.clear();
        Assert.assertEquals(expectedRecord,
            collection.readRecord(record.collectionPosition, observed).toRawBuffer());
        assertInvalidBucketRetry(traces, probe, "readRecord", retry);
        traces.assertAll();
      });
    });
  }

  private static void assertInvalidBucketRetry(SoftAssertions traces, CollectionAccessProbe probe,
      String lookup, List<PageRequest> retry) {
    traces.assertThat(probe.injectedEntries).as("%s injected bucket entries", lookup).isOne();
    traces.assertThat(probe.injectedValidationChecks).as("%s injected bucket validations", lookup)
        .isOne();
    traces.assertThat(probe.pages).as("%s requests", lookup).containsExactlyElementsOf(retry);
  }

  private static final ThreadLocal<Runnable> bucketReadAction = new ThreadLocal<>();

  @FunctionalInterface
  private interface BucketReadCheck {

    void run() throws IOException;
  }

  private static void afterBucketRead(String method, Runnable action, BucketReadCheck check)
      throws IOException {
    var instrumentation = ByteBuddyAgent.install();
    var strategy = AgentBuilder.RedefinitionStrategy.RETRANSFORMATION;
    var transformer = new AgentBuilder.Default().disableClassFormatChanges()
        .with(strategy)
        .type(named(CollectionPositionMapBucket.class.getName()))
        .transform((builder, type, loader, module, domain) -> builder.visit(
            Advice.to(BucketReadAdvice.class).on(named(method).and(takesArguments(int.class)))))
        .installOn(instrumentation);

    bucketReadAction.set(action);
    try {
      check.run();
    } finally {
      bucketReadAction.remove();
      Assert.assertTrue(transformer.reset(instrumentation, strategy));
    }
  }

  public static class BucketReadAdvice {

    @Advice.OnMethodExit(inline = false)
    public static void afterBucketRead() {
      var action = bucketReadAction.get();
      if (action != null) {
        action.run();
      }
    }
  }

  @Test
  public void testSingleRecordLookupsPinBeforeRootPublicationThenReadOptimistically()
      throws IOException {
    var record = createPointLookupRecord();
    flushToReadCache();
    var map = fileId(".cpm");
    var data = collection.getFileId();
    var probe = new CollectionAccessProbe(storage, collection);
    assertLookupAfterOpen(probe,
        op -> assertPhysicalResult(record, collection.getPhysicalPosition(record, op)),
        map, map, data);
    assertLookupAfterOpen(probe, op -> Assert.assertTrue(
        collection.exists(record.collectionPosition, op)), map, map, data);
    assertLookupAfterOpen(probe, op -> Assert.assertEquals(RECORD_STATUS.PRESENT,
        collection.getRecordStatus(record.collectionPosition, op)), map, map);
  }

  private PhysicalPosition createPointLookupRecord() throws IOException {
    return atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 7, null, op));
  }

  private void assertLookupPaths(CollectionAccessProbe probe, long position,
      PhysicalPosition physical, boolean exists, RECORD_STATUS status, int mapPages,
      boolean readDataPage) throws IOException {
    var map = fileId(".cpm");
    var mapRequests = new ArrayList<PageRequest>();
    for (int page = 0; page < mapPages; page++) {
      mapRequests.add(new PageRequest("optimistic", map, page));
    }
    var dataRequests = new ArrayList<>(mapRequests);
    if (readDataPage) {
      dataRequests.add(new PageRequest("optimistic", collection.getFileId(), 1));
    }
    var alwaysPinned = position < 0 ? List.of(new PageRequest("pinned", map, 0))
        : List.<PageRequest>of();
    var extents = position >= 0 && mapPages == 0 ? List.of(map) : List.<Long>of();

    assertWithAndWithoutEpoch(probe, dataRequests, alwaysPinned, extents,
        op -> assertPhysicalResult(physical,
            collection.getPhysicalPosition(new PhysicalPosition(position), op)));
    assertWithAndWithoutEpoch(probe, dataRequests, alwaysPinned, extents,
        op -> Assert.assertEquals(exists, collection.exists(position, op)));
    assertWithAndWithoutEpoch(probe, mapRequests, List.of(), extents,
        op -> Assert.assertEquals(status, collection.getRecordStatus(position, op)));
  }

  private void assertWithAndWithoutEpoch(CollectionAccessProbe probe, List<PageRequest> optimistic,
      List<PageRequest> alwaysPinned, List<Long> extents, PointLookupCheck check)
      throws IOException {
    var epoch = AtomicOperationTestBridge.applyPhaseEpoch(atomicOps(), collection.getLockName());
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      probe.clear();
      check.read(observed);
      var first = new ArrayList<>(optimistic);
      first.addAll(alwaysPinned);
      Assertions.assertThat(probe.pages).containsExactlyElementsOf(first);
      Assertions.assertThat(probe.extents).containsExactlyElementsOf(extents);

      probe.clear();
      epoch.enterApplyPhase();
      try {
        check.read(observed);
        var retry = new ArrayList<>(first);
        retry.addAll(pinnedRequests(optimistic));
        Assertions.assertThat(probe.pages).containsExactlyElementsOf(retry);
        var retryExtents = new ArrayList<>(extents);
        retryExtents.addAll(extents);
        Assertions.assertThat(probe.extents).containsExactlyElementsOf(retryExtents);
      } finally {
        epoch.exitApplyPhase();
      }
    });
  }

  private void assertLookupAfterOpen(CollectionAccessProbe probe, PointLookupCheck check,
      long... requestFiles) throws IOException {
    var optimistic = new ArrayList<PageRequest>();
    for (int i = 0; i < requestFiles.length; i++) {
      optimistic.add(new PageRequest("optimistic", requestFiles[i], i == 0 ? 0 : 1));
    }
    assertReadAfterOpen(probe, check, optimistic);
  }

  private void assertReadAfterOpen(CollectionAccessProbe probe, PointLookupCheck check,
      List<PageRequest> publishedRequests) throws IOException {
    collection.close();
    atomicOps().executeInsideAtomicOperation(collection::open);
    Assert.assertFalse(rootsPresent());

    var map = publishedRequests.getFirst().file();
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      probe.clear();
      check.read(observed);
      Assertions.assertThat(probe.pages)
          .containsExactlyElementsOf(pinnedRequests(publishedRequests));
      Assertions.assertThat(probe.extents).startsWith(map, map);
      Assert.assertTrue(rootsPresent());

      probe.clear();
      check.read(observed);
      Assertions.assertThat(probe.pages).containsExactlyElementsOf(publishedRequests);
      Assertions.assertThat(probe.extents).isEmpty();
    });
  }

  private static List<PageRequest> pinnedRequests(List<PageRequest> requests) {
    return requests.stream()
        .map(r -> new PageRequest("pinned", r.file(), r.page()))
        .toList();
  }

  private static void assertPhysicalResult(PhysicalPosition expected, PhysicalPosition actual) {
    if (expected == null) {
      Assert.assertNull(actual);
    } else {
      Assert.assertNotNull(actual);
      Assert.assertEquals(expected.collectionPosition, actual.collectionPosition);
      Assert.assertEquals(expected.recordType, actual.recordType);
      Assert.assertEquals(expected.recordVersion, actual.recordVersion);
      Assert.assertEquals(-1, actual.recordSize);
    }
  }

  @FunctionalInterface
  private interface PointLookupCheck {
    void read(AtomicOperation operation) throws IOException;
  }

  private void assertWarmCreateRequests(CollectionAccessProbe probe, long data, long map, long fsm,
      PhysicalPosition reserved, long expectedPosition) throws IOException {
    probe.clear();
    atomicOps().executeInsideAtomicOperation(op -> {
      var created = collection.createRecord(new byte[700], (byte) 2, reserved, probe.observe(op));
      Assert.assertEquals(expectedPosition, created.collectionPosition);

      // Base findFreePage probes three FSM levels. Inserting into the existing data page
      // changes the only leaf maximum and both parent maxima. The FSM growth pre-read is
      // also in the base, even when no growth is needed. There are no root discovery queries.
      var expected = new ArrayList<>(java.util.List.of(
          new PageRequest("optimistic", fsm, 0), new PageRequest("optimistic", fsm, 1),
          new PageRequest("optimistic", fsm, 2), new PageRequest("write", data, 1),
          new PageRequest("write", fsm, 2), new PageRequest("write", fsm, 1),
          new PageRequest("write", fsm, 0), new PageRequest("pinned", map, 0),
          new PageRequest("write", map, 1), new PageRequest("write", data, 0)));
      if (reserved == null) {
        expected.add(new PageRequest("write", map, 0));
        expected.add(new PageRequest("write", map, 1));
      }
      Assertions.assertThat(probe.pages).containsExactlyInAnyOrderElementsOf(expected);
      Assertions.assertThat(probe.extents).containsExactly(fsm);
    });
  }

  private long fileId(String extension) throws IOException {
    return atomicOps().calculateInsideAtomicOperation(
        op -> op.fileIdByName(collection.getName() + extension));
  }

  private static void assertRequests(CollectionAccessProbe probe, PageRequest... expected) {
    Assertions.assertThat(probe.pages).containsExactlyInAnyOrder(expected);
  }

  @Test
  public void reservationAlonePersistsAllRootsBeforeAReservedInsert() throws IOException {
    var reserved = atomicOps().calculateInsideAtomicOperation(
        op -> collection.allocatePosition((byte) 2, op));
    assertRootExtents(1, 2, 1, 1);
    Assert.assertEquals(0L,
        (long) atomicOps().calculateInsideAtomicOperation(collection::getEntries));
    flushToReadCache();
    assertRootExtents(1, 2, 1, 1);
    var payload = new byte[] {9};
    var created = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(payload, (byte) 2, reserved, op));
    Assert.assertEquals(reserved.collectionPosition, created.collectionPosition);
    assertRootExtents(2, 2, 3, 1);
    flushToReadCache();
    assertRootExtents(2, 2, 3, 1);
    assertRecord(created, payload);
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {8}, (byte) 2, null, op));
    assertRecord(created, payload);
  }

  @Test
  public void unreservedFirstRecordPersistsAllRootsAcrossReopen() throws IOException {
    var payload = new byte[] {7};
    var record = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(payload, (byte) 2, null, op));
    assertRootExtents(2, 2, 3, 1);
    flushToReadCache();
    assertRootExtents(2, 2, 3, 1);
    assertRecord(record, payload);
  }

  @Test
  public void legacyEmptyRootsReopenAndAcceptAFirstRecord() throws IOException {
    atomicOps().executeInsideAtomicOperation(op -> {
      try (var entry = op.allocatePageForWrite(collection.getFileId(), 0)) {
        new PaginatedCollectionStateV2(entry).setFileSize(0);
      }
      try (var entry = op.allocatePageForWrite(op.fileIdByName("optReadCollection.cpm"), 0)) {
        new MapEntryPoint(entry).setFileSize(0);
      }
      try (var entry = op.allocatePageForWrite(op.fileIdByName("optReadCollection.fsm"), 0)) {
        new FreeSpaceMapPage(entry).init();
      }
      try (var entry = op.allocatePageForWrite(op.fileIdByName("optReadCollection.dpb"), 0)) {
        new DirtyPageBitSetPage(entry).init();
      }
    });
    flushToReadCache();
    assertRootExtents(1, 1, 1, 1);
    assertEmptyReads();
    var record = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {7}, (byte) 2, null, op));
    assertRecord(record, new byte[] {7});
  }

  @Test
  public void pointReadAndReverseBrowseOverlapTheFirstDiskEpochApply() throws Exception {
    assertReadDuringFirstDiskApply(false, false);
    assertReadDuringFirstDiskApply(false, true);
  }

  @Test
  public void pointReadAndReverseBrowseOverlapTheFirstDiskPageSetApply() throws Exception {
    assertReadDuringFirstDiskApply(true, false);
    assertReadDuringFirstDiskApply(true, true);
  }

  private void assertReadDuringFirstDiskApply(boolean pageSet, boolean browse) throws Exception {
    createStandaloneCollection("overlap" + pageSet + browse);
    var paused = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var atMapProbe = new CountDownLatch(1);
    var mapId = atomicOps().calculateInsideAtomicOperation(
        op -> op.fileIdByName(collection.getName() + ".cpm"));
    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> {
        atomicOps().executeInsideAtomicOperation(op -> {
          collection.createRecord(new byte[] {9}, (byte) 2, null, op);
          if (pageSet) {
            AtomicOperationTestBridge.installPageSetPauseHook(op, (pages, firstPublished) -> {
              if (!firstPublished) {
                pauseApply(paused, resume);
              }
            });
          } else {
            AtomicOperationTestBridge.installPageApplyHook(op,
                new AtomicOperationTestBridge.TestPageApplyHook() {
                  @Override
                  public void beforePageApply(long fileId, long pageIndex) {
                    pauseApply(paused, resume);
                  }
                });
          }
        });
        return null;
      });
      try {
        Assert.assertTrue("Writer reached the selected apply protocol",
            paused.await(30, TimeUnit.SECONDS));
        var reader = executor.submit(() -> {
          atomicOps().executeInsideAtomicOperation(op -> {
            var observed = mock(AtomicOperation.class, delegatesTo(op));
            doAnswer(call -> {
              long id = call.getArgument(0);
              long extent = op.filledUpTo(id);
              if (id == mapId && op.getOptimisticReadScope().isAttemptActive()) {
                atMapProbe.countDown();
              }
              return extent;
            }).when(observed).filledUpTo(anyLong());
            if (browse) {
              Assert.assertNull(collection.nextPage(Long.MAX_VALUE, false, observed));
            } else {
              Assert.assertThrows(RecordNotFoundException.class,
                  () -> collection.readRecord(0, observed));
            }
          });
          return null;
        });
        Assert.assertTrue("Reader reached the map probe while apply was paused",
            atMapProbe.await(30, TimeUnit.SECONDS));
        resume.countDown();
        writer.get(30, TimeUnit.SECONDS);
        reader.get(30, TimeUnit.SECONDS);
        assertRootExtents(2, 2, 3, 1);
        assertRecord(new PhysicalPosition(0L), new byte[] {9});
      } finally {
        resume.countDown();
      }
    }
  }

  private static void pauseApply(CountDownLatch paused, CountDownLatch resume) {
    paused.countDown();
    try {
      Assert.assertTrue(resume.await(30, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  @Test
  public void optimisticMemoryReaderCannotPublishAnotherOperationsRoots() throws Exception {
    var memory = DB_NAME + "_overlap";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin");
        var executor = Executors.newSingleThreadExecutor()) {
      storage = session.getStorage();
      createStandaloneCollection("memoryOverlap");
      var writer = atomicOps().startAtomicOperation();
      atomicOps().startToApplyOperations(writer);
      try {
        collection.allocatePosition((byte) 2, writer);
        Assert.assertFalse(rootsPresent());
        executor.submit(() -> {
          atomicOps().executeInsideAtomicOperation(op -> {
            // An enclosing attempt tests the optimistic phase without letting it
            // enter the locked fallback while this thread's writer is still active.
            var scope = op.getOptimisticReadScope();
            scope.beginAttempt(AtomicOperationTestBridge.applyPhaseEpoch(
                atomicOps(), collection.getLockName()));
            try {
              collection.getRecordStatus(0, op);
            } catch (OptimisticReadFailedException expected) {
              // A positive extent requires retrying with the lock.
            } finally {
              scope.endAttempt();
            }
          });
          return null;
        }).get(30, TimeUnit.SECONDS);
        Assert.assertFalse("The writer is still active", rootsPresent());
      } finally {
        writer.rollbackInProgress();
        atomicOps().endAtomicOperation(writer, null);
      }
      assertEmptyReads();
    }
  }

  @Test
  public void diskFirstWriteRollbackLeavesNoPagesForEitherWriteBoundary() throws IOException {
    firstWriteRollbackAndRetry(false);
  }

  @Test
  public void memoryFirstWriteRollbackToleratesBlankRootsForEitherWriteBoundary()
      throws IOException {
    var memory = DB_NAME + "_memory";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin")) {
      storage = session.getStorage();
      firstWriteRollbackAndRetry(true);
    }
  }

  private void firstWriteRollbackAndRetry(boolean memory) throws IOException {
    for (var reserve : new boolean[] {true, false}) {
      createStandaloneCollection(reserve ? "reserveRollback" : "insertRollback");
      var op = atomicOps().startAtomicOperation();
      atomicOps().startToApplyOperations(op);
      try {
        if (reserve) {
          Assert.assertEquals(0, collection.allocatePosition((byte) 2, op).collectionPosition);
          Assert.assertEquals(1, collection.allocatePosition((byte) 2, op).collectionPosition);
        } else {
          collection.createRecord(new byte[] {4}, (byte) 2, null, op);
        }
      } finally {
        op.rollbackInProgress();
        atomicOps().endAtomicOperation(op, null);
      }
      Assert.assertFalse(rootsPresent());
      if (!memory) {
        assertRootExtents(0, 0, 0, 0);
      }
      assertEmptyReads();
      var first = atomicOps().calculateInsideAtomicOperation(tx -> {
        var position = reserve ? collection.allocatePosition((byte) 2, tx) : null;
        return collection.createRecord(new byte[] {5}, (byte) 2, position, tx);
      });
      assertRootExtents(2, 2, 3, 1);
      var second = atomicOps().calculateInsideAtomicOperation(
          tx -> collection.createRecord(new byte[] {6}, (byte) 2, null, tx));
      Assert.assertEquals(0, first.collectionPosition);
      Assert.assertEquals(1, second.collectionPosition);
      assertRecord(first, new byte[] {5});
      assertRecord(second, new byte[] {6});
    }
  }

  @Test
  public void diskUpdateRollbackDoesNotPublishNewFreeSpaceRoot() throws IOException {
    mixedRootUpdateRollbackAndRetry(false);
  }

  @Test
  public void diskVersionUpdateRollbackDoesNotPublishNewDirtyBitsRoot() throws IOException {
    mixedRootUpdateRollbackAndRetry(true);
  }

  private void mixedRootUpdateRollbackAndRetry(boolean versionOnly) throws IOException {
    var original = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    var missingId = fileId(versionOnly ? ".dpb" : ".fsm");
    storage.getReadCache().shrinkFile(missingId, 0, storage.getWriteCache());
    var mixedExtents = new long[] {2, 2, versionOnly ? 3 : 0, versionOnly ? 0 : 1};
    assertRootExtents(mixedExtents);
    Assert.assertFalse(rootsPresent());

    var writer = atomicOps().startAtomicOperation();
    atomicOps().startToApplyOperations(writer);
    try {
      if (versionOnly) {
        collection.updateRecordVersion(original.collectionPosition, writer);
      } else {
        collection.updateRecord(original.collectionPosition, new byte[] {8}, (byte) 2, writer);
        Assert.assertTrue("Update must allocate a new data page",
            writer.filledUpTo(collection.getFileId()) > mixedExtents[0]);
      }
      Assert.assertTrue("Update must allocate the missing root", writer.filledUpTo(missingId) > 0);
    } finally {
      writer.rollbackInProgress();
      atomicOps().endAtomicOperation(writer, null);
    }
    assertRootExtents(mixedExtents);
    var published = rootsPresent();

    var probe = new CollectionAccessProbe(storage, collection);
    var inserted = atomicOps().calculateInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      var reserved = collection.allocatePosition((byte) 2, observed);
      return collection.createRecord(new byte[] {5}, (byte) 2, reserved, observed);
    });
    Assert.assertFalse("Rolled-back update published uncommitted root presence", published);
    // Check the allocation order against the mixed fixture's committed extents.
    var files = new long[] {collection.getFileId(), fileId(".cpm"), fileId(".fsm"), fileId(".dpb")};
    for (var request : probe.pages) {
      for (int i = 0; i < files.length; i++) {
        if (request.file() == files[i]) {
          if (request.kind().equals("allocate")) {
            Assert.assertEquals(mixedExtents[i]++, request.page());
          } else {
            Assert.assertTrue("Requested an unallocated page: " + request,
                request.page() < mixedExtents[i]);
          }
        }
      }
    }
    Assert.assertTrue("Retry must explicitly allocate the missing root",
        probe.pages.contains(new PageRequest("allocate", missingId, 0)));
    assertRootExtents(mixedExtents);
    for (var extent : mixedExtents) {
      Assert.assertTrue(extent > 0);
    }
    assertRecord(original, new byte[] {9});
    assertRecord(inserted, new byte[] {5});
    Assert.assertTrue("A later operation must discover the committed roots", rootsPresent());
  }

  @Test
  public void memoryVersionUpdatePublishesDirtyBitsRootOnlyAfterRollbackReleasesIt()
      throws IOException {
    var memory = DB_NAME + "_dirtyBitsRollback";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin")) {
      storage = session.getStorage();
      createStandaloneCollection("memoryDirtyBitsRollback");
      var original = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
      var dirty = fileId(".dpb");
      var writes = storage.getWriteCache();
      var reads = storage.getReadCache();
      // Memory does not support shrinking. Replace this fixture's file with an empty one.
      var dirtyName = writes.fileNameById(dirty);
      reads.deleteFile(dirty, writes);
      reads.addFile(dirtyName, dirty, writes);
      assertRootExtents(2, 2, 3, 0);
      Assert.assertFalse(rootsPresent());

      var writer = atomicOps().startAtomicOperation();
      atomicOps().startToApplyOperations(writer);
      try {
        collection.updateRecordVersion(original.collectionPosition, writer);
        Assert.assertTrue("The new page is already in the memory cache",
            writes.physicalSizeForBackupSnapshot(dirty) > 0);
        Assert.assertFalse("Active update published uncommitted root presence", rootsPresent());
      } finally {
        writer.rollbackInProgress();
        atomicOps().endAtomicOperation(writer, null);
      }
      Assert.assertFalse(rootsPresent());
      assertRootExtents(2, 2, 3, 1);

      var inserted = atomicOps().calculateInsideAtomicOperation(op -> {
        var reserved = collection.allocatePosition((byte) 2, op);
        Assert.assertTrue("The retained blank page is safe to discover", rootsPresent());
        return collection.createRecord(new byte[] {5}, (byte) 2, reserved, op);
      });
      assertRootExtents(2, 2, 3, 1);
      assertRecord(original, new byte[] {9});
      assertRecord(inserted, new byte[] {5});
    }
  }

  private boolean rootsPresent() {
    try {
      var field = PaginatedCollectionV2.class.getDeclaredField("rootsPresent");
      field.setAccessible(true);
      return field.getBoolean(collection);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private void createStandaloneCollection(String name) throws IOException {
    collection = new PaginatedCollectionV2(name, storage);
    collection.configure(55, name);
    atomicOps().executeInsideAtomicOperation(collection::create);
  }

  private void assertRootExtents(long... expected) throws IOException {
    atomicOps().executeInsideAtomicOperation(op -> {
      var extents = new long[4];
      var extensions = new String[] {".pcl", ".cpm", ".fsm", ".dpb"};
      for (int i = 0; i < extensions.length; i++) {
        extents[i] = op.filledUpTo(op.fileIdByName(collection.getName() + extensions[i]));
      }
      Assert.assertArrayEquals(expected, extents);
    });
  }

  private void assertEmptyReads() throws IOException {
    atomicOps().executeInsideAtomicOperation(op -> {
      var zero = new PhysicalPosition(0L);
      Assert.assertThrows(RecordNotFoundException.class, () -> collection.readRecord(0, op));
      Assert.assertFalse(collection.exists(0, op));
      Assert.assertNull(collection.getPhysicalPosition(zero, op));
      for (long position : new long[] {-1, 0, Long.MAX_VALUE}) {
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.NOT_EXISTENT,
            collection.getRecordStatus(position, op));
      }
      Assert.assertEquals(0, collection.getEntries(op));
      Assert.assertEquals(-1, collection.getFirstPosition(op));
      Assert.assertEquals(-1, collection.getLastPosition(op));
      Assert.assertEquals(0, collection.higherPositions(zero, 1, op).length);
      Assert.assertEquals(0, collection.ceilingPositions(zero, 1, op).length);
      Assert.assertEquals(0, collection.lowerPositions(new PhysicalPosition(1L), 1, op).length);
      Assert.assertEquals(0, collection.floorPositions(zero, 1, op).length);
      Assert.assertNull(collection.nextPage(-1, true, op));
      Assert.assertNull(collection.nextPage(Long.MAX_VALUE, false, op));
    });
  }

  private void assertRecord(PhysicalPosition position, byte[] bytes) throws IOException {
    atomicOps().executeInsideAtomicOperation(op -> Assert.assertArrayEquals(bytes,
        collection.readRecord(position.collectionPosition, op).toRawBuffer().buffer()));
  }

  /** A validated zero-copy result must reject a removed page even with a valid old stamp. */
  @Test
  public void testZeroCopyResultRejectsRemovedRetainedPage() throws IOException {
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {1, 2, 3}, (byte) 'd', null, op));
    flushToReadCache();
    var result = atomicOps().calculateInsideAtomicOperation(
        op -> collection.readRecord(pos.collectionPosition, op));
    Assert.assertTrue(result instanceof RawPageBuffer);
    var raw = (RawPageBuffer) result;
    var pointer = raw.cacheEntry().getCachePointer();
    pointer.incrementReadersReferrer();
    try {
      // The optimistic read has ended, so the file lifecycle precondition holds.
      storage.getReadCache().closeFile(collection.getFileId(), false, storage.getWriteCache());
      Assert.assertTrue(raw.pageFrame().validate(raw.stamp()));
      long before = OptimisticReadFailureCounters.count(Cause.FRAME_IDENTITY);
      Assert.assertThrows(OptimisticReadFailedException.class, raw::toRawBuffer);
      Assert.assertEquals(before + 1, OptimisticReadFailureCounters.count(Cause.FRAME_IDENTITY));
    } finally {
      pointer.decrementReadersReferrer();
    }
  }

  // --- readRecord optimistic path ---

  // Verifies that reading a small (single-page) record in a separate read-only atomic operation
  // exercises the optimistic read path in doReadRecordOptimistic and returns the correct data.
  @Test
  public void testReadRecordOptimisticSmallRecord() throws IOException {
    var data = new byte[] {10, 20, 30, 40, 50};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 2, null, op));

    flushToReadCache();

    // Read in a separate atomic operation (no pending changes) to hit the optimistic path
    var rawResult = atomicOps().calculateInsideAtomicOperation(
        op -> collection.readRecord(pos.collectionPosition, op));
    Assert.assertTrue("Optimistic path should return RawPageBuffer for single-page record",
        rawResult instanceof RawPageBuffer);
    var buffer = rawResult.toRawBuffer();

    Assert.assertNotNull("Optimistic read should return a non-null buffer", buffer);
    Assertions.assertThat(buffer.buffer()).isEqualTo(data);
    Assert.assertEquals(2, buffer.recordType());
    // The record version encodes the commit timestamp from the atomic operation.
    // It must be positive and non-zero for any committed record.
    Assert.assertTrue("Version should be positive for a committed record, got: "
        + buffer.version(), buffer.version() > 0);
  }

  // Verifies that reading multiple small records in the same read-only atomic operation
  // exercises the optimistic path repeatedly and returns correct data for each.
  @Test
  public void testReadRecordOptimisticMultipleRecords() throws IOException {
    var records = new ArrayList<byte[]>();
    var positions = new ArrayList<Long>();
    for (var i = 0; i < 10; i++) {
      var data = new byte[] {(byte) (i * 10), (byte) (i * 10 + 1)};
      records.add(data);
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    flushToReadCache();

    // Read all records in a single read-only atomic operation
    atomicOps().executeInsideAtomicOperation(op -> {
      for (var i = 0; i < positions.size(); i++) {
        var buffer = collection.readRecord(positions.get(i), op).toRawBuffer();
        Assertions.assertThat(buffer.buffer())
            .as("Record %d should match inserted data", i)
            .isEqualTo(records.get(i));
      }
    });
  }

  // Verifies that reading a large (multi-page) record falls back from the optimistic path
  // to the pinned path and still returns the correct data.
  @Test
  public void testReadRecordOptimisticFallbackForMultiPageRecord() throws IOException {
    // 131172 bytes = (2 << 16) + 100 = 128 KB + 100 bytes. This is much larger than
    // the process page sizes of 4 KB and 8 KB, so the record spans multiple pages. The +100
    // avoids landing exactly on a page boundary, exercising partial-page handling.
    var bigData = new byte[(2 << 16) + 100];
    new Random(42).nextBytes(bigData);

    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(bigData, (byte) 3, null, op));

    flushToReadCache();

    // The optimistic path detects the multi-page pointer and falls back to the pinned path
    var buffer = atomicOps().calculateInsideAtomicOperation(
        op -> collection.readRecord(pos.collectionPosition, op).toRawBuffer());

    Assert.assertNotNull(buffer);
    Assertions.assertThat(buffer.buffer()).isEqualTo(bigData);
    Assert.assertEquals(3, buffer.recordType());
  }

  // Verifies that reading a non-existent position throws RecordNotFoundException even
  // through the optimistic path (the RuntimeException catch in doReadRecordOptimistic
  // converts RecordNotFoundException to OptimisticReadFailedException, so the pinned
  // path produces the authoritative answer). The exception must reference the requested
  // position so the caller can diagnose which record was missing.
  @Test
  public void testReadRecordOptimisticNonExistentThrows() throws IOException {
    // Insert at least one record so the collection is not empty (getLastPosition needs it)
    var data = new byte[] {1};
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    var lastPos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getLastPosition(op));
    var nonExistent = lastPos + 5000;

    flushToReadCache();

    try {
      atomicOps().calculateInsideAtomicOperation(
          op -> collection.readRecord(nonExistent, op).toRawBuffer());
      Assert.fail("Should throw RecordNotFoundException for non-existent position");
    } catch (RecordNotFoundException e) {
      // The exception should reference the non-existent position.
      Assertions.assertThat(e.getMessage())
          .as("Exception message should contain the requested position")
          .contains(String.valueOf(nonExistent));
    }
  }

  // --- getPhysicalPosition optimistic path ---

  // Verifies that getPhysicalPosition in a read-only atomic operation exercises the optimistic
  // path and returns correct metadata (type, version, position).
  @Test
  public void testGetPhysicalPositionOptimistic() throws IOException {
    var data = new byte[] {1, 2, 3, 4, 5};
    var created = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 7, null, op));

    flushToReadCache();

    var query = new PhysicalPosition();
    query.collectionPosition = created.collectionPosition;

    var result = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getPhysicalPosition(query, op));

    Assert.assertNotNull("Physical position should be non-null for existing record",
        result);
    Assert.assertEquals(created.collectionPosition, result.collectionPosition);
    Assert.assertEquals(7, result.recordType);
    // The record version encodes the commit timestamp from the atomic operation.
    // It must be positive and non-zero for any committed record.
    Assert.assertTrue("Record version should be positive for a committed record, got: "
        + result.recordVersion, result.recordVersion > 0);
    // PaginatedCollectionV2.getPhysicalPosition() does not compute record size — it sets
    // recordSize = -1 as a sentinel meaning "size not available" (see doGetPhysicalPosition).
    Assert.assertEquals("recordSize should be -1 (not computed by getPhysicalPosition)",
        -1, result.recordSize);
  }

  // Verifies that getPhysicalPosition returns null for a non-existent position through the
  // optimistic path.
  @Test
  public void testGetPhysicalPositionOptimisticNonExistent() throws IOException {
    // Insert at least one record so the collection is not empty
    var data = new byte[] {1};
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    var lastPos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getLastPosition(op));

    flushToReadCache();

    var query = new PhysicalPosition();
    query.collectionPosition = lastPos + 5000;

    var result = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getPhysicalPosition(query, op));
    Assert.assertNull("Should return null for non-existent position", result);
  }

  // Verifies that getPhysicalPosition returns null for a deleted record through the
  // optimistic path.
  @Test
  public void testGetPhysicalPositionOptimisticDeletedRecord() throws IOException {
    var data = new byte[] {1, 2, 3};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    atomicOps().executeInsideAtomicOperation(
        op -> collection.deleteRecord(op, pos.collectionPosition));

    flushToReadCache();

    var query = new PhysicalPosition();
    query.collectionPosition = pos.collectionPosition;

    var result = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getPhysicalPosition(query, op));
    Assert.assertNull("Should return null for deleted record", result);
  }

  // --- exists optimistic path ---

  // Verifies that exists() in a read-only atomic operation exercises the optimistic path
  // and returns true for an existing record.
  @Test
  public void testExistsOptimisticTrue() throws IOException {
    var data = new byte[] {5, 6, 7};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    flushToReadCache();

    var exists = atomicOps().calculateInsideAtomicOperation(
        op -> collection.exists(pos.collectionPosition, op));
    Assert.assertTrue("Record should exist", exists);
  }

  // Verifies that exists() returns false for a non-existent position through the optimistic
  // path.
  @Test
  public void testExistsOptimisticFalseNonExistent() throws IOException {
    // Insert at least one record so the collection is not empty
    var data = new byte[] {1};
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    var lastPos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getLastPosition(op));

    flushToReadCache();

    var exists = atomicOps().calculateInsideAtomicOperation(
        op -> collection.exists(lastPos + 5000, op));
    Assert.assertFalse("Non-existent position should not exist", exists);
  }

  // Verifies that exists() returns false after a record is deleted, exercising the optimistic
  // path for the deleted-record case.
  @Test
  public void testExistsOptimisticFalseAfterDelete() throws IOException {
    var data = new byte[] {8, 9, 10};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    atomicOps().executeInsideAtomicOperation(
        op -> collection.deleteRecord(op, pos.collectionPosition));

    flushToReadCache();

    var exists = atomicOps().calculateInsideAtomicOperation(
        op -> collection.exists(pos.collectionPosition, op));
    Assert.assertFalse("Deleted record should not exist", exists);
  }

  @Test
  public void largeStartOffsetScansReturnFullPositionsOnOptimisticAndPinnedPaths()
      throws IOException {
    long start = 5_000_000_000L;
    collection = createOffsetCollection("offsetScan", start);
    var first = createPointLookupRecord();
    var second = createPointLookupRecord();
    Assert.assertTrue(first.collectionPosition > Integer.MAX_VALUE);
    Assert.assertEquals(start, first.collectionPosition);
    Assert.assertEquals(start + 1, second.collectionPosition);
    // Read the first record to warm the map without switching collection instances.
    assertRecord(first, new byte[] {9});
    var probe = new CollectionAccessProbe(storage, collection);
    var map = fileId(".cpm");
    var requests = List.of(new PageRequest("optimistic", map, 0),
        new PageRequest("optimistic", map, 1));

    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> Assert.assertEquals(start, collection.getFirstPosition(op)));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> Assert.assertEquals(start + 1, collection.getLastPosition(op)));
    var below = new PhysicalPosition(start - 1);
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.higherPositions(below, 2, op), start, start + 1));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.ceilingPositions(below, 2, op), start, start + 1));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.higherPositions(first, 2, op), start + 1));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.ceilingPositions(first, 2, op), start, start + 1));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.floorPositions(first, 2, op), start));
    assertWithAndWithoutEpoch(probe, List.of(), List.of(), List.of(), op -> {
      assertScanPositions(collection.lowerPositions(first, 2, op));
      assertScanPositions(collection.lowerPositions(below, 2, op));
      assertScanPositions(collection.floorPositions(below, 2, op));
      Assert.assertNull(collection.nextPage(start, false, op));
      Assert.assertNull(collection.nextPage(start - 1, false, op));
    });

    atomicOps().executeInsideAtomicOperation(op -> {
      assertBrowsePositions(collection.nextPage(start - 1, true, op), start, start + 1);
      assertBrowsePositions(collection.nextPage(start, true, op), start + 1);
      assertBrowsePositions(collection.nextPage(Long.MAX_VALUE, false, op), start + 1, start);
    });
  }

  @Test
  public void staleSuppliedPositionFailsBeforeCreatingCollectionRoots() throws IOException {
    long start = 5_000_000_000L;
    collection = createOffsetCollection("offsetUninitialized", start);
    var probe = new CollectionAccessProbe(storage, collection);

    Assert.assertThrows(RecordNotFoundException.class,
        () -> atomicOps().executeInsideAtomicOperation(
            op -> collection.createRecord(new byte[] {9}, (byte) 7, new PhysicalPosition(0L),
                probe.observe(op))));
    Assertions.assertThat(probe.pages).isEmpty();

    var reserved = atomicOps().calculateInsideAtomicOperation(
        op -> collection.allocatePosition((byte) 7, op));
    Assert.assertTrue(reserved.collectionPosition > 0);
    Assert.assertEquals(start, reserved.collectionPosition);
  }

  @Test
  public void staleReservationCannotFillReusedSlotOrAccessReplacementRecord() throws IOException {
    var old = atomicOps().calculateInsideAtomicOperation(
        op -> collection.allocatePosition((byte) 2, op));
    Assert.assertEquals(0L, old.collectionPosition);
    atomicOps().executeInsideAtomicOperation(op -> collection.delete(op));
    long start = 5_000_000_000L;
    collection = createOffsetCollection("optReadCollection", start);
    var reserved = atomicOps().calculateInsideAtomicOperation(
        op -> collection.allocatePosition((byte) 2, op));
    Assert.assertTrue(reserved.collectionPosition > 0);
    Assert.assertEquals(start, reserved.collectionPosition);

    var probe = new CollectionAccessProbe(storage, collection);
    var content = new byte[] {9};
    Assert.assertThrows(RecordNotFoundException.class,
        () -> atomicOps().executeInsideAtomicOperation(
            op -> collection.createRecord(content, (byte) 2, old, probe.observe(op))));
    Assertions.assertThat(probe.pages).isEmpty();

    var live = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(content, (byte) 2, reserved, op));
    atomicOps().executeInsideAtomicOperation(op -> {
      long stale = old.collectionPosition;
      Assert.assertThrows(RecordNotFoundException.class, () -> collection.readRecord(stale, op));
      Assert.assertThrows(RecordNotFoundException.class,
          () -> collection.readCurrentRecord(stale, op));
      Assert.assertThrows(RecordNotFoundException.class,
          () -> collection.readRecordForCache(stale, op, new ReadHead()));
      Assert.assertFalse(collection.exists(stale, op));
      Assert.assertNull(collection.getPhysicalPosition(old, op));
      Assert.assertEquals(RECORD_STATUS.NOT_EXISTENT, collection.getRecordStatus(stale, op));
      Assert.assertThrows(RecordNotFoundException.class,
          () -> collection.updateRecord(stale, new byte[] {8}, (byte) 2, op));
      Assert.assertThrows(RecordNotFoundException.class,
          () -> collection.updateRecordVersion(stale, op));
      Assert.assertFalse(collection.deleteRecord(op, stale));
    });
    assertRecord(live, content);
  }

  @Test
  public void staleHistoryKeyDoesNotFollowPointerIntoReplacementCollection() throws IOException {
    long start = 5_000_000_000L;
    collection = createOffsetCollection("offsetHistory", start);
    var live = createPointLookupRecord();
    Assert.assertTrue(live.collectionPosition > 0);
    Assert.assertEquals(start, live.collectionPosition);
    var probe = new CollectionAccessProbe(storage, collection);
    var op = startOperation();
    try {
      var observed = probe.observe(op);
      var version = live.recordVersion;
      Assert.assertTrue(op.getAtomicOperationsSnapshot().isEntryVisible(version));
      var map = fileId(".cpm");
      try (var page = op.loadPageForRead(map, 1)) {
        var pointer = new CollectionPositionMapBucket(page).get(0);
        op.putSnapshotEntry(new SnapshotKey(collection.getId(), start, version), pointer);
        op.putSnapshotEntry(new SnapshotKey(collection.getId(), 0, version), pointer);
      }
      Assert.assertNotNull(collection.readHistoricalRecordVersion(start, version, observed));
      probe.clear();
      Assert.assertNull(collection.readHistoricalRecordVersion(0, version, observed));
      Assertions.assertThat(probe.pages).isEmpty();
    } finally {
      endOperation(op, false);
    }
  }

  @Test
  public void updatePreservesPreviousPayloadForDirectHistoryReadAtFullPosition()
      throws IOException {
    long start = 5_000_000_000L;
    collection = createOffsetCollection("offsetUpdateHistory", start);
    var original = createPointLookupRecord();
    Assert.assertTrue(original.collectionPosition > 0);
    Assert.assertEquals(start, original.collectionPosition);

    var reader = startOperation();
    try {
      atomicOps().executeInsideAtomicOperation(
          op -> collection.updateRecord(start, new byte[] {8}, (byte) 7, op));
      var previous = collection.readHistoricalRecordVersion(start, original.recordVersion, reader);
      Assert.assertNotNull(previous);
      Assert.assertArrayEquals(new byte[] {9}, previous.buffer());
    } finally {
      endOperation(reader, false);
    }
    assertRecord(original, new byte[] {8});
  }

  @Test
  public void cleanupReclaimsOnlyDeadVersionOnPageWithLiveFullPosition() throws IOException {
    // Memory storage does not schedule records GC, so eviction and reclamation run on demand.
    var databaseName = "offsetReclaimDb";
    youTrackDB.create(databaseName, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(databaseName, "admin", "admin")) {
      storage = (AbstractStorage) session.getStorage();
      long start = 5_000_000_000L;
      collection = createOffsetCollection("offsetReclaim", start);
      var original = createPointLookupRecord();
      Assert.assertTrue(original.collectionPosition > Integer.MAX_VALUE);
      Assert.assertEquals(start, original.collectionPosition);
      var replacement = new byte[] {8};
      var config = storage.getContextConfiguration();
      config.setValue(GlobalConfiguration.STORAGE_SNAPSHOT_INDEX_CLEANUP_THRESHOLD,
          Integer.MAX_VALUE);
      atomicOps().executeInsideAtomicOperation(
          op -> collection.updateRecord(start, replacement, (byte) 7, op));

      var snapshotIndex = storage.getSharedSnapshotIndex();
      var oldKey = new SnapshotKey(collection.getId(), start, original.recordVersion);
      var dead = snapshotIndex.get(oldKey);
      Assert.assertNotNull(dead);
      var map = fileId(".cpm");
      // Both versions must share the dirty page so cleanup examines the live slot.
      atomicOps().executeInsideAtomicOperation(op -> {
        try (var page = op.loadPageForRead(map, 1)) {
          var live = new CollectionPositionMapBucket(page).get(0);
          Assert.assertEquals(dead.getPageIndex(), live.getPageIndex());
          Assert.assertNotEquals(dead.getRecordPosition(), live.getRecordPosition());
        }
      });

      // The storage GC pass evicts history but does not visit this unregistered collection.
      config.setValue(GlobalConfiguration.STORAGE_SNAPSHOT_INDEX_CLEANUP_THRESHOLD, 0);
      storage.periodicRecordsGc();
      Assert.assertFalse(snapshotIndex.containsKey(oldKey));
      Assert.assertEquals(1L, collection.collectDeadRecords(snapshotIndex));
      assertRecord(original, replacement);
      Assert.assertEquals(0L, collection.collectDeadRecords(snapshotIndex));
    } finally {
      youTrackDB.drop(databaseName);
    }
  }

  @Test
  public void allocationAfterLastPositionFailsWithoutPoisoningStorage() throws IOException {
    var otherCollection = collection;
    long start = Long.MAX_VALUE - 1;
    collection = createOffsetCollection("offsetExhausted", start);
    var last = createPointLookupRecord();
    Assert.assertTrue(last.collectionPosition > 0);
    Assert.assertEquals(start, last.collectionPosition);
    var failure = Assert.assertThrows(ValidationException.class,
        () -> atomicOps().executeInsideAtomicOperation(op -> collection.allocatePosition((byte) 2,
            op)));
    Assertions.assertThat(failure).hasMessageContaining(collection.getName());
    atomicOps().executeInsideAtomicOperation(op -> {
      Assert.assertEquals(Long.MAX_VALUE, collection.getNextPosition(op));
      Assert.assertEquals(start, collection.getLastPosition(op));
      assertBrowsePositions(collection.nextPage(Long.MAX_VALUE, false, op), start);
      Assert.assertNull(collection.nextPage(Long.MAX_VALUE, true, op));
      assertScanPositions(collection.higherPositions(new PhysicalPosition(Long.MAX_VALUE), 1, op));
    });
    assertRecord(last, new byte[] {9});
    atomicOps().executeInsideAtomicOperation(op -> {
      Assert.assertTrue(collection.deleteRecord(op, start));
      Assert.assertEquals(Long.MAX_VALUE, collection.getNextPosition(op));
      otherCollection.createRecord(new byte[] {3}, (byte) 2, null, op);
    });
  }

  private PaginatedCollectionV2 createOffsetCollection(String name, long startOffset)
      throws IOException {
    var result = new PaginatedCollectionV2(name, PaginatedCollection.DEF_EXTENSION,
        CollectionPositionMap.DEF_EXTENSION, FreeSpaceMap.DEF_EXTENSION,
        CollectionDirtyPageBitSet.DEF_EXTENSION, storage, null, startOffset);
    result.configure(collection.getId(), name);
    atomicOps().executeInsideAtomicOperation(result::create);
    return result;
  }

  @Test
  public void scansAndBrowseReadOptimisticMapPagesThenRetryPinnedOnEpochOverlap()
      throws IOException {
    var first = createPointLookupRecord();
    var last = createPointLookupRecord();
    flushToReadCache();
    var probe = new CollectionAccessProbe(storage, collection);
    var map = fileId(".cpm");
    var requests = List.of(new PageRequest("optimistic", map, 0),
        new PageRequest("optimistic", map, 1));

    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.higherPositions(first, 1, op),
            last.collectionPosition));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.ceilingPositions(new PhysicalPosition(-5), 0, op),
            first.collectionPosition, last.collectionPosition));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.lowerPositions(new PhysicalPosition(Long.MAX_VALUE),
            -2, op), first.collectionPosition, last.collectionPosition));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.floorPositions(last, 0, op),
            first.collectionPosition, last.collectionPosition));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> Assert.assertEquals(first.collectionPosition, collection.getFirstPosition(op)));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> Assert.assertEquals(last.collectionPosition, collection.getLastPosition(op)));

    var dataPage = new PageRequest("pinned", collection.getFileId(), 1);
    var epoch = AtomicOperationTestBridge.applyPhaseEpoch(atomicOps(), collection.getLockName());
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      for (boolean forwards : new boolean[] {true, false}) {
        var cursor = forwards ? -9L : Long.MAX_VALUE;
        var expected = forwards ? new long[] {first.collectionPosition, last.collectionPosition}
            : new long[] {last.collectionPosition, first.collectionPosition};
        probe.clear();
        assertBrowsePositions(collection.nextPage(cursor, forwards, observed), expected);
        Assertions.assertThat(probe.pages).containsExactly(
            requests.get(0), requests.get(1), dataPage, dataPage);

        probe.clear();
        epoch.enterApplyPhase();
        try {
          assertBrowsePositions(collection.nextPage(cursor, forwards, observed), expected);
          Assertions.assertThat(probe.pages).containsExactly(
              requests.get(0), requests.get(1), dataPage, dataPage,
              new PageRequest("pinned", map, 0), new PageRequest("pinned", map, 1),
              dataPage, dataPage);
        } finally {
          epoch.exitApplyPhase();
        }
      }
    });

    assertWithAndWithoutEpoch(probe, List.of(requests.getFirst()), List.of(), List.of(), op -> {
      assertScanPositions(collection.ceilingPositions(new PhysicalPosition(Long.MAX_VALUE), 1, op));
    });
    assertWithAndWithoutEpoch(probe, List.of(), List.of(), List.of(), op -> {
      assertScanPositions(collection.higherPositions(new PhysicalPosition(Long.MAX_VALUE), 1, op));
      assertScanPositions(collection.floorPositions(new PhysicalPosition(-2), 1, op));
    });
  }

  @Test
  public void populatedMemoryScansAndBrowseUseOnePinnedTraversal() throws IOException {
    var memory = DB_NAME + "_positionScans";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin")) {
      storage = (AbstractStorage) session.getStorage();
      createStandaloneCollection("memoryPositionScans");
      var record = createPointLookupRecord();
      assertRecord(record, new byte[] {9});
      // Publish the roots first so an unsupported cache lookup cannot be masked by discovery.
      Assert.assertTrue(rootsPresent());

      // The memory cache's fileIdByName returns an internal ID, not the ID used in page loads.
      var map = storage.getWriteCache().loadFile(collection.getName() + ".cpm");
      var root = new PageRequest("pinned", map, 0);
      var bucket = new PageRequest("pinned", map, 1);
      var data = new PageRequest("pinned", collection.getFileId(), 1);
      var probe = new CollectionAccessProbe(storage, collection);
      atomicOps().executeInsideAtomicOperation(op -> {
        var observed = probe.observe(op);
        assertScanPositions(collection.ceilingPositions(record, 1, observed),
            record.collectionPosition);
        Assertions.assertThat(probe.pages).containsExactly(root, bucket);

        probe.clear();
        Assert.assertEquals(record.collectionPosition, collection.getLastPosition(observed));
        Assertions.assertThat(probe.pages).containsExactly(root, bucket);

        probe.clear();
        assertBrowsePositions(collection.nextPage(-1, true, observed), record.collectionPosition);
        Assertions.assertThat(probe.pages).containsExactly(root, bucket, data);
      });
    }
  }

  @Test
  public void scanAndBrowsePinMapBeforePublishingReopenedRoots() throws IOException {
    var record = createPointLookupRecord();
    flushToReadCache();
    var map = fileId(".cpm");
    var root = new PageRequest("optimistic", map, 0);
    var bucket = new PageRequest("optimistic", map, 1);
    var data = new PageRequest("pinned", collection.getFileId(), 1);
    var probe = new CollectionAccessProbe(storage, collection);
    assertReadAfterOpen(probe,
        op -> assertScanPositions(collection.ceilingPositions(record, 1, op),
            record.collectionPosition),
        List.of(root, bucket));
    assertReadAfterOpen(probe,
        op -> assertBrowsePositions(collection.nextPage(-1, true, op), record.collectionPosition),
        List.of(root, bucket, data));
  }

  @Test
  public void warmScanAndBrowseRejectEndedOperationThroughPinnedMapRead() throws IOException {
    createPointLookupRecord();
    flushToReadCache();
    var map = fileId(".cpm");
    Assert.assertTrue(rootsPresent());
    Assert.assertNotNull(storage.getReadCache().getCacheEntryOptimistic(map, 0));
    Assert.assertNotNull(storage.getReadCache().getCacheEntryOptimistic(map, 1));
    var probe = new CollectionAccessProbe(storage, collection);
    var operation = startOperation();
    var observed = probe.observe(operation);
    endOperation(operation, true);
    Assert.assertFalse(operation.isActive());

    var pinnedRoot = new PageRequest("pinned", map, 0);
    var inactiveMessage = "Atomic operation is not active and can not be used";
    var errors = new SoftAssertions();
    errors.assertThat(Assertions.catchThrowable(() -> collection.getFirstPosition(observed)))
        .as("getFirstPosition").isInstanceOf(DatabaseException.class)
        .hasMessageContaining(inactiveMessage);
    errors.assertThat(probe.pages).as("getFirstPosition requests").containsExactly(pinnedRoot);

    probe.clear();
    errors.assertThat(Assertions.catchThrowable(() -> collection.nextPage(-1, true, observed)))
        .as("nextPage").isInstanceOf(DatabaseException.class).hasMessageContaining(inactiveMessage);
    errors.assertThat(probe.pages).as("nextPage requests").containsExactly(pinnedRoot);
    errors.assertAll();
  }

  @Test
  public void forwardBrowseRetriesInvalidBucketBeforeRequestingData() throws IOException {
    assertBrowseRetriesInvalidBucketBeforeRequestingData(true);
  }

  @Test
  public void backwardBrowseRetriesInvalidBucketBeforeRequestingData() throws IOException {
    assertBrowseRetriesInvalidBucketBeforeRequestingData(false);
  }

  private void assertBrowseRetriesInvalidBucketBeforeRequestingData(boolean forwards)
      throws IOException {
    var record = createPointLookupRecord();
    atomicOps().executeInsideAtomicOperation(op -> collection.allocatePosition((byte) 7, op));
    flushToReadCache();
    var map = fileId(".cpm");
    var reads = storage.getReadCache();
    var bucket = reads.loadForRead(map, 1, storage.getWriteCache(), true);
    Assert.assertNotNull(bucket);
    try {
      var probe = new CollectionAccessProbe(storage, collection);
      atomicOps().executeInsideAtomicOperation(op -> {
        var observed = probe.observe(op);
        afterBucketRead("get", () -> {
          // The pointer has been copied. Change an unused slot to invalidate the real stamp
          // without disturbing the record that the pinned retry must return.
          bucketReadAction.remove();
          setBucketSlotStatus(bucket, CollectionPositionMapBucket.REMOVED);
        }, () -> {
          var cursor = forwards ? -1L : Long.MAX_VALUE;
          var page = collection.nextPage(cursor, forwards, observed);
          Assert.assertNull("The bucket read must trigger the injection", bucketReadAction.get());
          Assertions.assertThat(probe.pages).containsExactly(
              new PageRequest("optimistic", map, 0), new PageRequest("optimistic", map, 1),
              new PageRequest("pinned", map, 0), new PageRequest("pinned", map, 1),
              new PageRequest("pinned", collection.getFileId(), 1));
          assertBrowsePositions(page, record.collectionPosition);
        });
      });
    } finally {
      try {
        setBucketSlotStatus(bucket, CollectionPositionMapBucket.ALLOCATED);
      } finally {
        reads.releaseFromRead(bucket);
      }
    }
  }

  @Test
  public void backwardScanAndLastPositionSkipAllocatedOnlyTailBucket() throws IOException {
    var first = createPointLookupRecord();
    var last = createPointLookupRecord();
    atomicOps().executeInsideAtomicOperation(op -> {
      // Fill the rest of bucket 1 with allocations, then put one allocation in bucket 2.
      for (int i = 2; i <= CollectionPositionMapBucket.MAX_ENTRIES; i++) {
        Assert.assertEquals(i, collection.allocatePosition((byte) 7, op).collectionPosition);
      }
    });
    flushToReadCache();
    var map = fileId(".cpm");
    var probe = new CollectionAccessProbe(storage, collection);
    var requests = List.of(new PageRequest("optimistic", map, 0),
        new PageRequest("optimistic", map, 2), new PageRequest("optimistic", map, 1));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> assertScanPositions(collection.floorPositions(new PhysicalPosition(Long.MAX_VALUE),
            -1, op), first.collectionPosition, last.collectionPosition));
    assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
        op -> Assert.assertEquals(last.collectionPosition, collection.getLastPosition(op)));
  }

  @Test
  public void scanAndBrowseRetryWhenTheFirstBucketContainsOwnWrites() throws IOException {
    createPointLookupRecord();
    var reserved = atomicOps().calculateInsideAtomicOperation(
        op -> collection.allocatePosition((byte) 7, op));
    flushToReadCache();
    var probe = new CollectionAccessProbe(storage, collection);
    var map = fileId(".cpm");
    var retry = List.of(new PageRequest("optimistic", map, 0),
        new PageRequest("pinned", map, 0), new PageRequest("pinned", map, 1));
    atomicOps().executeInsideAtomicOperation(op -> {
      collection.createRecord(new byte[] {9}, (byte) 7, reserved, op);
      var observed = probe.observe(op);
      probe.clear();
      assertScanPositions(collection.ceilingPositions(reserved, 1, observed),
          reserved.collectionPosition);
      Assertions.assertThat(probe.pages).containsExactlyElementsOf(retry);

      probe.clear();
      assertBrowsePositions(collection.nextPage(reserved.collectionPosition - 1, true, observed),
          reserved.collectionPosition);
      var browseRetry = new ArrayList<>(retry);
      browseRetry.add(new PageRequest("pinned", collection.getFileId(), 1));
      Assertions.assertThat(probe.pages).containsExactlyElementsOf(browseRetry);
    });
  }

  @Test
  public void scanRetriesWhenAnEarlierBucketChangesAfterItWasRead() throws IOException {
    var last = atomicOps().calculateInsideAtomicOperation(op -> {
      var removed = collection.createRecord(new byte[] {9}, (byte) 7, null, op);
      Assert.assertTrue(collection.deleteRecord(op, removed.collectionPosition));
      for (int i = 1; i < CollectionPositionMapBucket.MAX_ENTRIES; i++) {
        collection.allocatePosition((byte) 7, op);
      }
      return collection.createRecord(new byte[] {9}, (byte) 7, null, op);
    });
    flushToReadCache();
    var probe = new CollectionAccessProbe(storage, collection);
    var map = fileId(".cpm");
    var reads = storage.getReadCache();
    // Keep the fixture pinned outside the probe until restoration completes.
    var earlier = reads.loadForRead(map, 1, storage.getWriteCache(), true);
    Assert.assertNotNull(earlier);
    try {
      var requests = List.of(new PageRequest("optimistic", map, 0),
          new PageRequest("optimistic", map, 1), new PageRequest("optimistic", map, 2));
      assertWithAndWithoutEpoch(probe, requests, List.of(), List.of(),
          op -> assertScanPositions(collection.ceilingPositions(new PhysicalPosition(0), -1, op),
              last.collectionPosition));

      // The later lookup leaves that page and the apply epoch intact. Change the earlier
      // bucket under its frame lock after the scan has passed it.
      probe.beforeOptimisticLookup = request -> {
        if (request.equals(requests.getLast())) {
          setBucketSlotStatus(earlier, CollectionPositionMapBucket.FILLED);
        }
      };
      atomicOps().executeInsideAtomicOperation(op -> {
        probe.clear();
        var result = collection.ceilingPositions(new PhysicalPosition(0), -1, probe.observe(op));
        assertScanPositions(result, 1);
        Assertions.assertThat(probe.pages).containsExactly(
            requests.get(0), requests.get(1), requests.get(2),
            new PageRequest("pinned", map, 0), new PageRequest("pinned", map, 1));
      });
    } finally {
      try {
        setBucketSlotStatus(earlier, CollectionPositionMapBucket.ALLOCATED);
      } finally {
        reads.releaseFromRead(earlier);
      }
    }
  }

  private static void setBucketSlotStatus(CacheEntry entry, byte status) {
    entry.acquireExclusiveLock();
    try {
      new CollectionPositionMapBucket(entry).updateStatus(1, status);
    } finally {
      entry.releaseExclusiveLock();
    }
  }

  @Test
  public void coldPositionScanLoadsMissingMapPagesWithoutLockedRetry() throws IOException {
    var record = createPointLookupRecord();
    flushToReadCache();
    var map = fileId(".cpm");
    storage.getReadCache().clear();
    Assert.assertNull(storage.getReadCache().getCacheEntryOptimistic(map, 0));
    Assert.assertNull(storage.getReadCache().getCacheEntryOptimistic(map, 1));
    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      assertScanPositions(collection.ceilingPositions(record, 1, probe.observe(op)),
          record.collectionPosition);
      Assertions.assertThat(probe.pages).containsExactly(
          new PageRequest("optimistic", map, 0), new PageRequest("pinned", map, 0),
          new PageRequest("optimistic", map, 1), new PageRequest("pinned", map, 1));
      Assert.assertEquals(0,
          storage.getReadCache().getCacheEntryOptimistic(map, 1).getUsagesCount());
    });
  }

  @Test
  public void browseOfInvisibleEntriesUsesOnlyMapPagesAndReturnsNull() throws IOException {
    var reserved = atomicOps().calculateInsideAtomicOperation(
        op -> collection.allocatePosition((byte) 7, op));
    flushToReadCache();
    var map = fileId(".cpm");
    var reader = startOperation();
    try {
      atomicOps().executeInsideAtomicOperation(
          op -> collection.createRecord(new byte[] {9}, (byte) 7, reserved, op));
      var probe = new CollectionAccessProbe(storage, collection);
      Assert.assertNull(collection.nextPage(-1, true, probe.observe(reader)));
      Assertions.assertThat(probe.pages).containsExactly(
          new PageRequest("optimistic", map, 0), new PageRequest("optimistic", map, 1));
    } finally {
      endOperation(reader, false);
    }
  }

  @Test
  public void truncatedMapReadsOnlyTheEntryPointAndReturnsEmpty() throws IOException {
    createPointLookupRecord();
    flushToReadCache();
    var map = fileId(".cpm");
    atomicOps().executeInsideAtomicOperation(op -> {
      try (var entry = op.loadPageForWrite(map, 0, 1, true)) {
        new MapEntryPoint(entry).setFileSize(0);
      }
    });
    var probe = new CollectionAccessProbe(storage, collection);
    assertWithAndWithoutEpoch(probe, List.of(new PageRequest("optimistic", map, 0)),
        List.of(), List.of(), op -> assertScanPositions(
            collection.floorPositions(new PhysicalPosition(0), -1, op)));
  }

  private static void assertScanPositions(PhysicalPosition[] positions, long... expected) {
    Assert.assertArrayEquals(expected,
        Arrays.stream(positions).mapToLong(p -> p.collectionPosition).toArray());
  }

  private static void assertBrowsePositions(CollectionBrowsePage page, long... expected) {
    Assert.assertNotNull(page);
    List<Long> positions = new ArrayList<>();
    for (var entry : page) {
      positions.add(entry.collectionPosition());
      Assert.assertArrayEquals(new byte[] {9}, entry.buffer().buffer());
    }
    Assert.assertArrayEquals(expected, positions.stream().mapToLong(Long::longValue).toArray());
  }

  // --- getFirstPosition / getLastPosition optimistic paths ---

  // Verifies that getFirstPosition and getLastPosition return correct bounds after inserting
  // multiple records, exercising the optimistic path for position map boundary queries.
  @Test
  public void testGetFirstAndLastPositionOptimistic() throws IOException {
    var positions = new ArrayList<Long>();
    for (var i = 0; i < 5; i++) {
      var data = new byte[] {(byte) i};
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    flushToReadCache();

    var first = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getFirstPosition(op));
    var last = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getLastPosition(op));

    Assert.assertEquals("First position should equal smallest created position",
        positions.get(0).longValue(), (long) first);
    Assert.assertEquals("Last position should equal largest created position",
        positions.get(positions.size() - 1).longValue(), (long) last);
  }

  // --- higherPositions / ceilingPositions / lowerPositions / floorPositions ---

  // Verifies that higherPositions returns positions strictly greater than the given position,
  // exercising the optimistic path in the position map.
  @Test
  public void testHigherPositionsOptimistic() throws IOException {
    var positions = new ArrayList<Long>();
    for (var i = 0; i < 5; i++) {
      var data = new byte[] {(byte) i};
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    flushToReadCache();

    var query = new PhysicalPosition(positions.get(0));
    var higher = atomicOps().calculateInsideAtomicOperation(
        op -> collection.higherPositions(query, Integer.MAX_VALUE, op));

    Assert.assertEquals("Should have exactly 4 higher positions",
        4, higher.length);
    for (var pp : higher) {
      Assert.assertTrue("All positions should be strictly higher than the query",
          pp.collectionPosition > positions.get(0));
    }
  }

  // Verifies that ceilingPositions returns positions >= the given position, exercising the
  // optimistic path.
  @Test
  public void testCeilingPositionsOptimistic() throws IOException {
    var positions = new ArrayList<Long>();
    for (var i = 0; i < 5; i++) {
      var data = new byte[] {(byte) i};
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    flushToReadCache();

    var query = new PhysicalPosition(positions.get(0));
    var ceiling = atomicOps().calculateInsideAtomicOperation(
        op -> collection.ceilingPositions(query, Integer.MAX_VALUE, op));

    Assert.assertEquals("Should have exactly 5 ceiling positions",
        5, ceiling.length);
    Assert.assertEquals("First ceiling position should equal the query position",
        positions.get(0).longValue(), ceiling[0].collectionPosition);
  }

  // Verifies that lowerPositions returns positions strictly less than the given position,
  // exercising the optimistic path.
  @Test
  public void testLowerPositionsOptimistic() throws IOException {
    var positions = new ArrayList<Long>();
    for (var i = 0; i < 5; i++) {
      var data = new byte[] {(byte) i};
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    flushToReadCache();

    var lastPos = positions.get(positions.size() - 1);
    var query = new PhysicalPosition(lastPos);
    var lower = atomicOps().calculateInsideAtomicOperation(
        op -> collection.lowerPositions(query, Integer.MAX_VALUE, op));

    Assert.assertEquals("Should have exactly 4 lower positions",
        4, lower.length);
    for (var pp : lower) {
      Assert.assertTrue("All positions should be strictly lower than the query",
          pp.collectionPosition < lastPos);
    }
  }

  // Verifies that floorPositions returns positions <= the given position, exercising the
  // optimistic path.
  @Test
  public void testFloorPositionsOptimistic() throws IOException {
    var positions = new ArrayList<Long>();
    for (var i = 0; i < 5; i++) {
      var data = new byte[] {(byte) i};
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    flushToReadCache();

    var lastPos = positions.get(positions.size() - 1);
    var query = new PhysicalPosition(lastPos);
    var floor = atomicOps().calculateInsideAtomicOperation(
        op -> collection.floorPositions(query, Integer.MAX_VALUE, op));

    Assert.assertEquals("Should have exactly 5 floor positions",
        5, floor.length);
    var lastFloor = floor[floor.length - 1];
    Assert.assertEquals("Last floor position should equal the query position",
        lastPos.longValue(), (long) lastFloor.collectionPosition);
  }

  // --- getRecordStatus optimistic path ---

  // Verifies that getRecordStatus returns PRESENT for a filled record through the optimistic
  // path.
  @Test
  public void testGetRecordStatusOptimisticPresent() throws IOException {
    var data = new byte[] {1, 2, 3};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    flushToReadCache();

    var status = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getRecordStatus(pos.collectionPosition, op));
    Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT, status);
  }

  // Verifies that getRecordStatus returns NOT_EXISTENT for a non-existent position through
  // the optimistic path.
  @Test
  public void testGetRecordStatusOptimisticNotExistent() throws IOException {
    // Insert at least one record so the collection is not empty
    var data = new byte[] {1};
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    var lastPos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getLastPosition(op));

    flushToReadCache();

    var status = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getRecordStatus(lastPos + 5000, op));
    Assert.assertEquals(PaginatedCollection.RECORD_STATUS.NOT_EXISTENT, status);
  }

  // Verifies that getRecordStatus returns REMOVED for a deleted record through the optimistic
  // path.
  @Test
  public void testGetRecordStatusOptimisticRemoved() throws IOException {
    var data = new byte[] {4, 5, 6};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    atomicOps().executeInsideAtomicOperation(
        op -> collection.deleteRecord(op, pos.collectionPosition));

    flushToReadCache();

    var status = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getRecordStatus(pos.collectionPosition, op));
    Assert.assertEquals(PaginatedCollection.RECORD_STATUS.REMOVED, status);
  }

  // --- getEntries optimistic path ---

  // Verifies that getEntries in a read-only atomic operation exercises the optimistic path
  // and returns the correct count of records.
  @Test
  public void testGetEntriesOptimistic() throws IOException {
    var count = 7;
    for (var i = 0; i < count; i++) {
      var data = new byte[] {(byte) i, (byte) (i + 1)};
      atomicOps().executeInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
    }

    flushToReadCache();

    var entries = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getEntries(op));
    Assert.assertEquals("Should have exactly the inserted records",
        count, entries.longValue());
  }

  // Verifies that getEntries correctly reflects the count after deletions, exercising the
  // REMOVED-entry logic in doGetEntries through the optimistic path.
  @Test
  public void testGetEntriesOptimisticAfterDeletions() throws IOException {
    var positions = new ArrayList<Long>();
    for (var i = 0; i < 5; i++) {
      var data = new byte[] {(byte) i};
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    // Delete 2 records
    atomicOps().executeInsideAtomicOperation(
        op -> collection.deleteRecord(op, positions.get(0)));
    atomicOps().executeInsideAtomicOperation(
        op -> collection.deleteRecord(op, positions.get(1)));

    flushToReadCache();

    var entriesAfter = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getEntries(op));
    Assert.assertEquals("Entry count should be 3 after inserting 5 and deleting 2",
        3L, entriesAfter.longValue());
  }

  // --- nextPage optimistic path ---

  // Verifies that forward page browsing via nextPage exercises the optimistic path in
  // doNextPage and visits all inserted records.
  @Test
  public void testNextPageOptimisticForward() throws IOException {
    var createdPositions = new ArrayList<Long>();
    for (var i = 0; i < 20; i++) {
      var data = new byte[] {(byte) i, (byte) (i + 1), (byte) (i + 2)};
      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      createdPositions.add(pos.collectionPosition);
    }

    flushToReadCache();

    var visitedPositions = new ArrayList<Long>();
    var page = atomicOps().calculateInsideAtomicOperation(
        op -> collection.nextPage(-1, true, op));

    while (page != null) {
      for (var entry : page) {
        visitedPositions.add(entry.collectionPosition());
      }
      var nextStart = page.getLastPosition();
      page = atomicOps().calculateInsideAtomicOperation(
          op -> collection.nextPage(nextStart, true, op));
    }

    Assert.assertTrue("Should visit all created records",
        visitedPositions.containsAll(createdPositions));
    Assert.assertEquals("Should visit exactly the created records",
        createdPositions.size(), visitedPositions.size());

    // Verify ascending order of visited positions.
    for (var i = 1; i < visitedPositions.size(); i++) {
      Assert.assertTrue(
          "Positions should be in ascending order, but position at index " + (i - 1)
              + " (" + visitedPositions.get(i - 1) + ") >= position at index " + i
              + " (" + visitedPositions.get(i) + ")",
          visitedPositions.get(i - 1) < visitedPositions.get(i));
    }
  }

  // Verifies that backward page browsing via nextPage exercises the optimistic path in
  // doNextPage and returns entries in descending order.
  @Test
  public void testNextPageOptimisticBackward() throws IOException {
    for (var i = 0; i < 10; i++) {
      var data = new byte[] {(byte) i};
      atomicOps().executeInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
    }

    flushToReadCache();

    var page = atomicOps().calculateInsideAtomicOperation(
        op -> collection.nextPage(Long.MAX_VALUE, false, op));
    Assert.assertNotNull("Should get a page when browsing backward", page);

    var prevPos = Long.MAX_VALUE;
    var hasEntries = false;
    for (var entry : page) {
      hasEntries = true;
      Assert.assertTrue("Positions should be descending",
          entry.collectionPosition() < prevPos);
      prevPos = entry.collectionPosition();
    }
    Assert.assertTrue("Page should have entries", hasEntries);
  }

  // --- Zero-length record edge case ---

  // Verifies that a zero-length (empty byte[0]) record can be created, flushed, and read
  // back through the optimistic path. Empty records could trigger edge cases in size
  // calculations or optimistic read buffer allocation.
  @Test
  public void testReadRecordOptimisticZeroLengthRecord() throws IOException {
    var emptyData = new byte[0];
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(emptyData, (byte) 4, null, op));

    flushToReadCache();

    var buffer = atomicOps().calculateInsideAtomicOperation(
        op -> collection.readRecord(pos.collectionPosition, op).toRawBuffer());

    Assert.assertNotNull("Optimistic read should return a non-null buffer for empty record",
        buffer);
    Assertions.assertThat(buffer.buffer())
        .as("Empty record should return a zero-length byte array")
        .isEqualTo(emptyData);
    Assert.assertEquals(4, buffer.recordType());
    Assert.assertTrue("Version should be positive for a committed record, got: "
        + buffer.version(), buffer.version() > 0);
  }

  // --- Combined read scenario ---

  // Verifies that all optimistic read paths work correctly within a single read-only
  // atomic operation, exercising the optimistic read scope reuse across multiple calls.
  @Test
  public void testCombinedOptimisticReadsInSingleAtomicOperation() throws IOException {
    var data = new byte[] {100, (byte) 200, 42, 7};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 5, null, op));

    flushToReadCache();

    atomicOps().executeInsideAtomicOperation(op -> {
      // readRecord
      var buffer = collection.readRecord(pos.collectionPosition, op).toRawBuffer();
      Assertions.assertThat(buffer.buffer()).isEqualTo(data);
      Assert.assertEquals(5, buffer.recordType());

      // exists
      Assert.assertTrue(collection.exists(pos.collectionPosition, op));

      // getPhysicalPosition
      var query = new PhysicalPosition();
      query.collectionPosition = pos.collectionPosition;
      var physPos = collection.getPhysicalPosition(query, op);
      Assert.assertNotNull(physPos);
      Assert.assertEquals(5, physPos.recordType);

      // getRecordStatus
      var status = collection.getRecordStatus(pos.collectionPosition, op);
      Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT, status);

      // getFirstPosition / getLastPosition
      var first = collection.getFirstPosition(op);
      var last = collection.getLastPosition(op);
      Assert.assertEquals(pos.collectionPosition, first);
      Assert.assertEquals(pos.collectionPosition, last);

      // getEntries
      var entries = collection.getEntries(op);
      Assert.assertEquals("Should have exactly 1 entry", 1L, entries);

      // higherPositions from (first - 1) should include our record
      var higher = collection.higherPositions(
          new PhysicalPosition(first - 1), 10, op);
      Assert.assertEquals("Should have 1 position above (first - 1)", 1, higher.length);

      // ceilingPositions from our position (should include our record)
      var ceiling = collection.ceilingPositions(
          new PhysicalPosition(pos.collectionPosition), 10, op);
      Assert.assertEquals("Should have 1 ceiling position", 1, ceiling.length);
      Assert.assertEquals(pos.collectionPosition, ceiling[0].collectionPosition);

      // lowerPositions from Long.MAX_VALUE (should include our record)
      var lower = collection.lowerPositions(
          new PhysicalPosition(Long.MAX_VALUE), 10, op);
      Assert.assertEquals("Should have 1 lower position", 1, lower.length);

      // floorPositions from our position (should include our record)
      var floor = collection.floorPositions(
          new PhysicalPosition(pos.collectionPosition), 10, op);
      Assert.assertEquals("Should have 1 floor position", 1, floor.length);
    });
  }

  // --- Delete scenario: verify status transitions through optimistic paths ---

  // Verifies the full lifecycle of a record — create, verify present, delete, verify removed
  // and non-existent — all through optimistic read paths in separate atomic operations.
  @Test
  public void testDeleteLifecycleThroughOptimisticPaths() throws IOException {
    var data = new byte[] {11, 22, 33, 44};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    flushToReadCache();

    // Verify PRESENT status and existence through optimistic path
    atomicOps().executeInsideAtomicOperation(op -> {
      var status = collection.getRecordStatus(pos.collectionPosition, op);
      Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT, status);
      Assert.assertTrue(collection.exists(pos.collectionPosition, op));

      var buffer = collection.readRecord(pos.collectionPosition, op).toRawBuffer();
      Assertions.assertThat(buffer.buffer()).isEqualTo(data);
    });

    // Delete the record
    atomicOps().executeInsideAtomicOperation(
        op -> collection.deleteRecord(op, pos.collectionPosition));

    flushToReadCache();

    // Verify REMOVED status and non-existence through optimistic path
    atomicOps().executeInsideAtomicOperation(op -> {
      var status = collection.getRecordStatus(pos.collectionPosition, op);
      Assert.assertEquals(PaginatedCollection.RECORD_STATUS.REMOVED, status);
      Assert.assertFalse(collection.exists(pos.collectionPosition, op));
    });

    // Verify readRecord throws RecordNotFoundException for deleted record
    try {
      atomicOps().calculateInsideAtomicOperation(
          op -> collection.readRecord(pos.collectionPosition, op).toRawBuffer());
      Assert.fail("Should throw RecordNotFoundException for deleted record");
    } catch (RecordNotFoundException e) {
      // expected
    }

    // Verify getPhysicalPosition returns null for deleted record
    var query = new PhysicalPosition();
    query.collectionPosition = pos.collectionPosition;
    var physPos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getPhysicalPosition(query, op));
    Assert.assertNull("Physical position should be null for deleted record", physPos);
  }

  // --- Bulk insert then bulk read: exercises optimistic paths with many entries ---

  // Verifies that inserting many records and then reading them all in separate read-only
  // atomic operations exercises the optimistic paths across multiple position map buckets
  // and data pages, indirectly covering FreeSpaceMap and CollectionPositionMapV2 optimistic
  // paths.
  @Test
  public void testBulkInsertThenBulkOptimisticRead() throws IOException {
    var random = new Random(99);
    var positions = new ArrayList<Long>();
    var dataList = new ArrayList<byte[]>();

    // Insert 50 records of varying sizes
    for (var i = 0; i < 50; i++) {
      var size = 10 + random.nextInt(200);
      var data = new byte[size];
      random.nextBytes(data);
      dataList.add(data);

      var pos = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(data, (byte) 1, null, op));
      positions.add(pos.collectionPosition);
    }

    flushToReadCache();

    // Read all records in a single read-only atomic operation
    atomicOps().executeInsideAtomicOperation(op -> {
      for (var i = 0; i < positions.size(); i++) {
        var buffer = collection.readRecord(positions.get(i), op).toRawBuffer();
        Assert.assertNotNull("Record " + i + " should be readable", buffer);
        Assertions.assertThat(buffer.buffer())
            .as("Record %d data should match", i)
            .isEqualTo(dataList.get(i));
      }
    });

    // Verify entry count through optimistic path
    var entries = atomicOps().calculateInsideAtomicOperation(
        op -> collection.getEntries(op));
    Assert.assertEquals("Should have exactly 50 entries", 50L, entries.longValue());

    // Navigate positions with ceiling/higher/lower/floor in a read-only op
    atomicOps().executeInsideAtomicOperation(op -> {
      var first = collection.getFirstPosition(op);
      var last = collection.getLastPosition(op);

      var ceiling = collection.ceilingPositions(
          new PhysicalPosition(first), Integer.MAX_VALUE, op);
      Assert.assertEquals("Ceiling from first should cover all records",
          50, ceiling.length);

      var floor = collection.floorPositions(
          new PhysicalPosition(last), Integer.MAX_VALUE, op);
      Assert.assertEquals("Floor from last should cover all records",
          50, floor.length);
    });
  }

  // --- Integration tests for CollectionPage offset methods and RawPageBuffer ---

  // Verifies that CollectionPage.getRecordContentOffset and getRecordContentLength
  // return values consistent with the bytes returned by readRecord. Creates a record
  // via PaginatedCollectionV2, loads the page directly, and compares the content
  // bytes at the computed offset with the readRecord result.
  @Test
  public void testCollectionPageContentOffsetMatchesReadRecord() throws IOException {
    var data = new byte[] {10, 20, 30, 40, 50, 60, 70, 80, 90};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 'd', null, op));

    flushToReadCache();

    atomicOps().executeInsideAtomicOperation(op -> {
      // Read via normal path to get expected content
      var rawBuffer = collection.readRecord(pos.collectionPosition, op).toRawBuffer();
      byte[] expected = rawBuffer.buffer();

      // Load the page directly and check offset/length
      long fileId = collection.getFileId();
      // Page 1 is the first data page (page 0 is the state page)
      try (CacheEntry entry = storage.getReadCache().loadForRead(
          fileId, 1, storage.getWriteCache(), false)) {
        var page = new CollectionPage(entry);

        // The first record is at position 0 on the page
        int contentOffset = page.getRecordContentOffset(0);
        int contentLength = page.getRecordContentLength(0);

        Assert.assertEquals("Content length should match record data length",
            expected.length, contentLength);
        // Content offset must be at least past the entry header (3 ints)
        // and metadata header within the page.
        int minContentOffset =
            3 * IntegerSerializer.INT_SIZE + CollectionPage.RECORD_METADATA_HEADER_SIZE;
        Assert.assertTrue("Content offset " + contentOffset + " should be >= "
            + minContentOffset, contentOffset >= minContentOffset);
        Assert.assertTrue("Content must fit within page",
            contentOffset + contentLength <= CollectionPage.PAGE_SIZE);

        // Read bytes directly from the page buffer at the content offset
        ByteBuffer pageBuffer = entry.getCachePointer().getPageFrame().getBuffer();
        byte[] actual = new byte[contentLength];
        for (int i = 0; i < contentLength; i++) {
          actual[i] = pageBuffer.get(contentOffset + i);
        }
        Assert.assertArrayEquals("Bytes at content offset must match readRecord result",
            expected, actual);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    });
  }

  // Verifies the end-to-end zero-copy path: constructs a RawPageBuffer from a real
  // PageFrame obtained via the read cache, calls sliceContent(), wraps in
  // ReadBytesContainer, and verifies the bytes match the expected record content.
  @Test
  public void testRawPageBufferSliceContentIntegration() throws IOException {
    var data = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 'd', null, op));

    flushToReadCache();

    atomicOps().executeInsideAtomicOperation(op -> {
      // Read via normal path to get expected content
      var rawBuffer = collection.readRecord(pos.collectionPosition, op).toRawBuffer();
      byte[] expected = rawBuffer.buffer();

      // Load the page and construct a RawPageBuffer
      long fileId = collection.getFileId();
      try (CacheEntry entry = storage.getReadCache().loadForRead(
          fileId, 1, storage.getWriteCache(), false)) {
        var page = new CollectionPage(entry);
        int contentOffset = page.getRecordContentOffset(0);
        int contentLength = page.getRecordContentLength(0);

        // Construct RawPageBuffer from the real PageFrame
        var pageFrame = entry.getCachePointer().getPageFrame();
        long stamp = pageFrame.tryOptimisticRead();
        var rawPageBuffer = new RawPageBuffer(
            pageFrame, stamp, contentOffset, contentLength,
            rawBuffer.version(), rawBuffer.recordType(), entry);

        // sliceContent should return a ByteBuffer with matching content
        ByteBuffer slice = rawPageBuffer.sliceContent();
        Assert.assertEquals(contentLength, slice.capacity());

        // Read bytes from the slice
        byte[] actual = new byte[contentLength];
        slice.get(actual);
        Assert.assertArrayEquals("sliceContent bytes must match readRecord result",
            expected, actual);

        // Stamp should still be valid (no writes happened)
        Assert.assertTrue("Stamp should still be valid after reading",
            pageFrame.validate(stamp));
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    });
  }

  // Verifies that CollectionPage content offset/length work for zero-length record content.
  // This exercises the contentLength == 0 boundary (recordSize == metadata + tail exactly).
  @Test
  public void testCollectionPageContentOffsetEmptyRecord() throws IOException {
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(new byte[0], (byte) 'd', null, op));

    flushToReadCache();

    atomicOps().executeInsideAtomicOperation(op -> {
      var rawBuffer = collection.readRecord(pos.collectionPosition, op).toRawBuffer();
      Assert.assertEquals(0, rawBuffer.buffer().length);

      long fileId = collection.getFileId();
      try (CacheEntry entry = storage.getReadCache().loadForRead(
          fileId, 1, storage.getWriteCache(), false)) {
        var page = new CollectionPage(entry);
        Assert.assertEquals(0, page.getRecordContentLength(0));

        var pageFrame = entry.getCachePointer().getPageFrame();
        long stamp = pageFrame.tryOptimisticRead();
        var rpb = new RawPageBuffer(pageFrame, stamp,
            page.getRecordContentOffset(0), 0,
            rawBuffer.version(), rawBuffer.recordType(), entry);
        ByteBuffer slice = rpb.sliceContent();
        Assert.assertEquals(0, slice.capacity());
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    });
  }

  // Verifies that CollectionPage content offset/length work for a non-first record
  // (position > 0) on the same page, catching pointer-array indexing bugs.
  @Test
  public void testCollectionPageContentOffsetSecondRecord() throws IOException {
    var data1 = new byte[] {10, 20, 30};
    var data2 = new byte[] {40, 50, 60, 70, 80};
    atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data1, (byte) 'd', null, op));
    var pos2 = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data2, (byte) 'd', null, op));

    flushToReadCache();

    atomicOps().executeInsideAtomicOperation(op -> {
      var rawBuffer = collection.readRecord(pos2.collectionPosition, op).toRawBuffer();
      byte[] expected = rawBuffer.buffer();

      long fileId = collection.getFileId();
      try (CacheEntry entry = storage.getReadCache().loadForRead(
          fileId, 1, storage.getWriteCache(), false)) {
        var page = new CollectionPage(entry);
        int offset = page.getRecordContentOffset(1);
        int length = page.getRecordContentLength(1);
        Assert.assertEquals(expected.length, length);

        ByteBuffer buf = entry.getCachePointer().getPageFrame().getBuffer();
        byte[] actual = new byte[length];
        for (int i = 0; i < length; i++) {
          actual[i] = buf.get(offset + i);
        }
        Assert.assertArrayEquals(expected, actual);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    });
  }

  // --- PaginatedCollectionV2 metadata methods ---

  /**
   * toString() must return a non-null, non-empty string that includes the collection name
   * so it is identifiable in logs.
   */
  @Test
  public void testToString() {
    var s = collection.toString();
    Assert.assertNotNull(s);
    Assert.assertFalse(s.isEmpty());
    Assert.assertTrue("toString must include the collection name",
        s.contains("optReadCollection"));
  }

  /**
   * encryption() must return null for a non-encrypted collection.
   */
  @Test
  public void testEncryptionReturnsNull() {
    Assert.assertNull("non-encrypted collection must return null encryption",
        collection.encryption());
  }

  /**
   * Pins the close() contract: close() must flush in-memory state to disk and release the
   * collection's file handles cleanly.
   *
   * <p>The original version of this test only asserted "close() does not throw" — that
   * assertion was satisfied by an empty close() body, leaving the actual flush-and-close
   * contract unverified. This test now reads the inserted record back AFTER close() and a
   * fresh open() and asserts the bytes match what was written: this fails if close() left
   * state un-flushed (the new collection instance would not see the record) or if close()
   * left file handles in a state that reopen() rejects.
   *
   * <p>The companion test {@code testOpenReloadsStateFromDisk} covers the related but
   * distinct scenario where the entire DB is closed and reopened (full read-cache
   * eviction). This test covers the narrower scope: close()-only on the collection,
   * with the underlying database still open, exercising the flush-and-close path
   * without involving DB-level eviction.
   */
  @Test
  public void testCloseAndReopen() throws IOException {
    // Insert a record so there is something to flush.
    final byte[] data = {1, 2, 3};
    final var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    // close() must not throw.
    collection.close();

    // Re-open. If close() did not flush the record's storage state to the underlying
    // pages (or if it left file handles in a bad state), the open() call below will
    // either throw or the readRecord() that follows will return stale/null data.
    collection = new PaginatedCollectionV2("optReadCollection", storage);
    collection.configure(55, "optReadCollection");
    atomicOps().executeInsideAtomicOperation(op -> collection.open(op));

    // Read back the previously-inserted record to verify close() did persist the state.
    // A close() that didn't actually do anything (empty body) would leave the new
    // collection instance unaware of the pre-close insert; readRecord would either
    // return null or throw, and this assertion would fail.
    final var buf = atomicOps().calculateInsideAtomicOperation(
        op -> collection.readRecord(pos.collectionPosition, op)).toRawBuffer();
    Assert.assertNotNull("Record must be readable after close+reopen", buf);
    Assert.assertArrayEquals(
        "Record bytes after close+reopen must match what was inserted before close",
        data, buf.buffer());
  }

  /**
   * setRecordConflictStrategy() must install the named strategy so a subsequent
   * getRecordConflictStrategy() returns a strategy whose name matches what was set.
   *
   * <p>The previous version of this test only asserted that toString() did not throw
   * after the call — that pin was satisfied even by an empty setRecordConflictStrategy
   * body (and even by Object.toString()). The current shape pins the round-trip
   * (set → get) so a regression that drops the assignment is detectable.
   */
  @Test
  public void testSetRecordConflictStrategy() {
    // "version" is a valid built-in conflict strategy in YouTrackDB.
    collection.setRecordConflictStrategy("version");

    // The collection must now report "version" as its active strategy.
    var strategy = collection.getRecordConflictStrategy();
    Assert.assertNotNull("getRecordConflictStrategy must return a non-null strategy after set",
        strategy);
    Assert.assertEquals("strategy name must round-trip set -> get",
        "version", strategy.getName());
  }

  /**
   * setCollectionName() must rename the backing files AND keep the collection usable
   * for subsequent reads. The previous version of this test only asserted that
   * toString() contained the new name — a no-op rename that updated the in-memory
   * label but skipped writeCache.renameFile / collectionPositionMap.rename /
   * freeSpaceMap.rename / dirtyPageBitSet.rename would still pass that pin.
   *
   * <p>The current shape exercises the full rename path by reading back a record
   * inserted before the rename: if any of the file-system rename operations is
   * dropped or mis-routed, readRecord either returns null/zero bytes (because the
   * collection looks for files under the new name that were never moved) or throws.
   */
  @Test
  public void testSetCollectionName() throws IOException {
    // Insert a record so the collection has files to rename and a payload to read back.
    final byte[] data = {7, 8, 9, 10, 11};
    final var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    // Rename the collection — this must update writeCache, collectionPositionMap,
    // freeSpaceMap, and dirtyPageBitSet.
    collection.setCollectionName("renamedOptReadCollection");

    // The collection's reported name must be updated.
    Assert.assertEquals("getName must reflect the new collection name",
        "renamedOptReadCollection", collection.getName());

    // Reading back the record after rename exercises the full file-system rename:
    // the read path resolves files via the new name; if any rename was dropped,
    // the read either fails or returns wrong bytes.
    final var buf = atomicOps().calculateInsideAtomicOperation(
        op -> collection.readRecord(pos.collectionPosition, op)).toRawBuffer();
    Assert.assertNotNull("Record must be readable after rename", buf);
    Assert.assertArrayEquals(
        "Record bytes after rename must match what was inserted before rename",
        data, buf.buffer());

    // Rename back so @After tearDown can clean up normally.
    collection.setCollectionName("optReadCollection");
    Assert.assertEquals("getName must reflect the restored collection name",
        "optReadCollection", collection.getName());
  }

  /**
   * open() via flushToReadCache() exercises the open() lambda (the 23 uncovered lines in
   * lambda$open$1) by closing and reopening the database, then calling collection.open().
   * This test verifies that open() correctly reloads the collection state from disk and
   * that subsequently inserted records are readable.
   */
  @Test
  public void testOpenReloadsStateFromDisk() throws IOException {
    // Insert a record before the close/reopen cycle.
    byte[] data = {42, 43, 44};
    var pos = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(data, (byte) 1, null, op));

    // Close and reopen the DB (exercises open() lambda).
    flushToReadCache();

    // The record inserted before reopen must still be readable.
    var buf = atomicOps().calculateInsideAtomicOperation(
        op -> collection.readRecord(pos.collectionPosition, op)).toRawBuffer();
    Assert.assertNotNull(buf);
    Assertions.assertThat(buf.buffer()).isEqualTo(data);
  }

  // --- Root knowledge of nested operations and of file lifecycle changes ---

  private AtomicOperation startOperation() throws IOException {
    var operation = atomicOps().startAtomicOperation();
    atomicOps().startToApplyOperations(operation);
    return operation;
  }

  private void endOperation(AtomicOperation operation, boolean commit) throws IOException {
    if (!commit) {
      operation.rollbackInProgress();
    }
    atomicOps().endAtomicOperation(operation, null);
  }

  private Object rootViews() {
    try {
      var field = PaginatedCollectionV2.class.getDeclaredField("rootViews");
      field.setAccessible(true);
      return field.get(collection);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * Two distinct operations on one thread reserve position 0 in the pageless collection.
   * The inner operation ends first. A lookup in the outer operation then sees four local
   * roots. Neither operation may publish root presence.
   */
  private void reserveInNestedOperations(boolean commitInner, boolean commitOuter)
      throws IOException {
    var outer = startOperation();
    try {
      Assert.assertEquals(0, collection.allocatePosition((byte) 2, outer).collectionPosition);
      var inner = startOperation();
      try {
        Assert.assertEquals(0, collection.allocatePosition((byte) 2, inner).collectionPosition);
      } finally {
        endOperation(inner, commitInner);
      }
      Assert.assertFalse("Inner operation published root presence", rootsPresent());
      Assert.assertEquals(PaginatedCollection.RECORD_STATUS.ALLOCATED,
          collection.getRecordStatus(0, outer));
      Assert.assertFalse("Outer lookup published uncommitted root presence", rootsPresent());
    } finally {
      endOperation(outer, commitOuter);
    }
    Assert.assertFalse(rootsPresent());
  }

  /**
   * Nested writers on one thread never publish root presence, for every commit and rollback
   * combination. After both operations end, a fresh operation creates every missing root
   * and a later reader discovers the committed roots.
   */
  @Test
  public void nestedDiskWritersNeverPublishUncommittedRoots() throws IOException {
    for (var commitInner : new boolean[] {false, true}) {
      for (var commitOuter : new boolean[] {false, true}) {
        createStandaloneCollection("nested" + commitInner + commitOuter);
        reserveInNestedOperations(commitInner, commitOuter);
        var committed = commitInner || commitOuter;
        if (committed) {
          assertRootExtents(1, 2, 1, 1);
        } else {
          assertRootExtents(0, 0, 0, 0);
        }
        var created = atomicOps().calculateInsideAtomicOperation(op -> {
          var reserved = collection.allocatePosition((byte) 2, op);
          return collection.createRecord(new byte[] {5}, (byte) 2, reserved, op);
        });
        Assert.assertEquals(committed ? 1 : 0, created.collectionPosition);
        assertRootExtents(2, 2, 3, 1);
        assertRecord(created, new byte[] {5});
        Assert.assertTrue("A later reader must discover the committed roots", rootsPresent());
      }
    }
  }

  /**
   * Both nested writers roll back on disk. The files stay pageless. The retry writes all
   * four roots and the record survives a reopen.
   */
  @Test
  public void nestedDiskRollbacksLeaveNoPagesAndTheRetrySurvivesReopen() throws IOException {
    reserveInNestedOperations(false, false);
    assertRootExtents(0, 0, 0, 0);
    var created = atomicOps().calculateInsideAtomicOperation(op -> {
      var reserved = collection.allocatePosition((byte) 2, op);
      return collection.createRecord(new byte[] {5}, (byte) 2, reserved, op);
    });
    Assert.assertEquals(0, created.collectionPosition);
    assertRootExtents(2, 2, 3, 1);
    flushToReadCache();
    assertRootExtents(2, 2, 3, 1);
    assertRecord(created, new byte[] {5});
  }

  /**
   * Memory installs new pages before commit. A distinct reader on the writer thread sees
   * them but must not publish root presence. After the rollback a later operation may
   * discover the retained blank roots and the next insert must not reset them.
   */
  @Test
  public void nestedMemoryReaderCannotPublishActiveWritersRoots() throws IOException {
    var memory = DB_NAME + "_nestedReader";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin")) {
      storage = session.getStorage();
      createStandaloneCollection("memoryNestedReader");
      var writer = startOperation();
      try {
        collection.allocatePosition((byte) 2, writer);
        atomicOps().executeInsideAtomicOperation(reader -> {
          Assert.assertEquals(PaginatedCollection.RECORD_STATUS.NOT_EXISTENT,
              collection.getRecordStatus(0, reader));
          Assert.assertFalse(collection.exists(0, reader));
        });
        Assert.assertFalse("Nested reader published an active writer's roots", rootsPresent());
      } finally {
        endOperation(writer, false);
      }
      Assert.assertFalse(rootsPresent());
      assertRootExtents(1, 2, 1, 1);
      assertEmptyReads();
      Assert.assertTrue("A later operation may discover the retained blank roots",
          rootsPresent());
      var created = atomicOps().calculateInsideAtomicOperation(op -> {
        var reserved = collection.allocatePosition((byte) 2, op);
        return collection.createRecord(new byte[] {5}, (byte) 2, reserved, op);
      });
      Assert.assertEquals(0, created.collectionPosition);
      assertRootExtents(2, 2, 3, 1);
      assertRecord(created, new byte[] {5});
    }
  }

  @Test
  public void memoryFreeSpaceMapReconstructionBlocksPublicationUntilCommit() throws IOException {
    assertMemoryReconstructionBlocksPublication(".fsm", true);
  }

  @Test
  public void memoryDirtyBitSetReconstructionBlocksPublicationUntilRollback() throws IOException {
    assertMemoryReconstructionBlocksPublication(".dpb", false);
  }

  @Test
  public void diskReadsStayPagelessDuringFreeSpaceMapReconstructionAndInsertSucceedsAfterCommit()
      throws IOException {
    assertDiskReconstructionAllowsPagelessReadsAndLaterInsert(".fsm");
  }

  @Test
  public void diskReadsStayPagelessDuringDirtyBitSetReconstructionAndInsertSucceedsAfterCommit()
      throws IOException {
    assertDiskReconstructionAllowsPagelessReadsAndLaterInsert(".dpb");
  }

  private void assertDiskReconstructionAllowsPagelessReadsAndLaterInsert(String extension)
      throws IOException {
    var helperName = removePagelessHelper(extension);
    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(opener -> {
      Assert.assertFalse(opener.isFileExists(helperName));
      collection.open(opener);
      Assert.assertEquals(0, opener.filledUpTo(opener.fileIdByName(helperName)));

      // Disk installs the reconstructed file at commit. The nested reader sees no roots.
      atomicOps().executeInsideAtomicOperation(reader -> {
        Assert.assertFalse(reader.isFileExists(helperName));
        var observed = probe.observe(reader);
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.NOT_EXISTENT,
            collection.getRecordStatus(0, observed));
        Assert.assertFalse(collection.exists(0, observed));
        Assertions.assertThat(probe.pages).isEmpty();
        Assert.assertFalse(rootsPresent());
      });
    });

    assertRootExtents(0, 0, 0, 0);
    var payload = new byte[] {9};
    var created = atomicOps().calculateInsideAtomicOperation(writer -> {
      var reserved = collection.allocatePosition((byte) 2, writer);
      Assert.assertEquals(0, reserved.collectionPosition);
      return collection.createRecord(payload, (byte) 2, reserved, writer);
    });
    assertRootExtents(2, 2, 3, 1);
    assertRecord(created, payload);
  }

  private String removePagelessHelper(String extension) throws IOException {
    assertRootExtents(0, 0, 0, 0);
    var helperId = fileId(extension);
    var helperName = collection.getName() + extension;
    collection.close();
    storage.getReadCache().deleteFile(helperId, storage.getWriteCache());
    return helperName;
  }

  private void assertMemoryReconstructionBlocksPublication(String extension, boolean commit)
      throws IOException {
    var memory = DB_NAME + "_nestedReconstruction";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin")) {
      storage = session.getStorage();
      createStandaloneCollection("memoryNestedReconstruction");
      assertReconstructionBlocksPublication(extension, commit);
    }
  }

  /**
   * Open reconstructs a missing helper without adding pages. A distinct writer commits a
   * reservation, but a third operation must not publish the roots until open ends.
   */
  private void assertReconstructionBlocksPublication(String extension, boolean commit)
      throws IOException {
    var helperName = removePagelessHelper(extension);
    var opener = startOperation();
    long rebuiltId;
    try {
      Assert.assertFalse(opener.isFileExists(helperName));
      collection.open(opener);
      rebuiltId = opener.fileIdByName(helperName);
      Assert.assertEquals(0, opener.filledUpTo(rebuiltId));
      Assert.assertEquals(AtomicOperation.ComponentLockMode.EXCLUSIVE,
          opener.lockedObjectMode(collection.getLockName()));
      atomicOps().executeInsideAtomicOperation(writer -> Assert.assertEquals(0,
          collection.allocatePosition((byte) 2, writer).collectionPosition));
      Assert.assertEquals(0, opener.filledUpTo(rebuiltId));
      Assert.assertFalse("Reservation published while reconstruction was active", rootsPresent());
      atomicOps().executeInsideAtomicOperation(reader -> {
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.ALLOCATED,
            collection.getRecordStatus(0, reader));
        Assert.assertFalse("Reader published while reconstruction was active", rootsPresent());
      });
    } finally {
      endOperation(opener, commit);
    }

    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(reader -> {
      var data = collection.getFileId();
      var map = reader.fileIdByName(collection.getName() + ".cpm");
      var otherHelper = reader.fileIdByName(collection.getName()
          + (extension.equals(".fsm") ? ".dpb" : ".fsm"));
      var emptyFiles = new ArrayList<Long>();
      for (var id : new long[] {data, map, otherHelper, rebuiltId}) {
        if ((id == rebuiltId && !reader.isFileExists(helperName)) || reader.filledUpTo(id) == 0) {
          emptyFiles.add(id);
        }
      }
      Assert.assertEquals(PaginatedCollection.RECORD_STATUS.ALLOCATED,
          collection.getRecordStatus(0, probe.observe(reader)));
      Assertions.assertThat(probe.pages).noneMatch(page -> emptyFiles.contains(page.file()));
      Assert.assertEquals("Only four positive committed extents allow publication",
          emptyFiles.isEmpty(), rootsPresent());
    });
  }

  /**
   * Operation A creates the roots on disk and stays active. Nested operation B creates
   * them again and commits. Each distinct reader on the thread of A then pays exactly one
   * position map extent query, at the cache level and at the operation level. A distinct
   * writer pays one four-file pass and nothing for a repeated reservation. A pays nothing.
   * Nobody publishes before A ends. The first reader after A pays one ordinary discovery.
   */
  @Test
  public void nestedCommittedBootstrapKeepsExtentQueriesBounded() throws IOException {
    for (var commitOuter : new boolean[] {false, true}) {
      createStandaloneCollection("nestedBootstrapCost" + commitOuter);
      var data = collection.getFileId();
      var map = fileId(".cpm");
      var fsm = fileId(".fsm");
      var dirty = fileId(".dpb");
      var probe = new CollectionAccessProbe(storage, collection);
      var outer = startOperation();
      try {
        var observedOuter = probe.observe(outer);
        collection.allocatePosition((byte) 2, observedOuter);
        atomicOps().executeInsideAtomicOperation(
            inner -> collection.allocatePosition((byte) 2, probe.observe(inner)));
        Assert.assertFalse(rootsPresent());

        for (int i = 0; i < 3; i++) {
          probe.clear();
          atomicOps().executeInsideAtomicOperation(reader -> {
            var observed = probe.observe(reader);
            Assert.assertEquals(PaginatedCollection.RECORD_STATUS.ALLOCATED,
                collection.getRecordStatus(0, observed));
            Assert.assertFalse(collection.exists(0, observed));
            Assert.assertThrows(RecordNotFoundException.class,
                () -> collection.readRecord(0, observed));
            Assert.assertEquals(0, collection.getEntries(observed));
            Assertions.assertThat(probe.extents).containsExactly(map);
            Assertions.assertThat(probe.operationExtents).containsExactly(map);
          });
          Assert.assertFalse("Reader published while the first writer is active",
              rootsPresent());
        }

        probe.clear();
        atomicOps().executeInsideAtomicOperation(writer -> {
          var observed = probe.observe(writer);
          collection.allocatePosition((byte) 2, observed);
          Assertions.assertThat(probe.extents).containsExactly(map, data, fsm, dirty);
          Assertions.assertThat(probe.operationExtents).containsExactly(map, data, fsm, dirty);
          probe.clear();
          collection.allocatePosition((byte) 2, observed);
          collection.getRecordStatus(0, observed);
          Assertions.assertThat(probe.operationExtents).isEmpty();
        });
        Assert.assertFalse(rootsPresent());

        probe.clear();
        collection.getRecordStatus(0, observedOuter);
        collection.allocatePosition((byte) 2, observedOuter);
        Assertions.assertThat(probe.operationExtents).isEmpty();
        Assert.assertFalse(rootsPresent());
      } finally {
        endOperation(outer, commitOuter);
      }
      Assert.assertFalse(rootsPresent());

      probe.clear();
      atomicOps().executeInsideAtomicOperation(op -> {
        var observed = probe.observe(op);
        collection.getRecordStatus(0, observed);
        Assertions.assertThat(probe.extents).containsExactly(map, map, data, fsm, dirty);
        probe.clear();
        collection.getRecordStatus(0, observed);
        Assertions.assertThat(probe.operationExtents).isEmpty();
      });
      Assert.assertTrue(rootsPresent());
    }
  }

  /**
   * One operation deletes the collection files and creates them again on the same
   * instance. The private root knowledge of that operation describes the old files and must
   * expire. A distinct reader on the same thread still sees the old committed files and
   * must not publish. The next reservation creates all four roots of the new files.
   */
  @Test
  public void sameInstanceDeleteThenCreateStartsFromPagelessFilesOnDisk() throws IOException {
    deleteThenCreateOnTheSameInstance("diskRecreate");
  }

  /** The memory variant of the delete then create scenario above. */
  @Test
  public void sameInstanceDeleteThenCreateStartsFromPagelessFilesInMemory() throws IOException {
    var memory = DB_NAME + "_recreate";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin")) {
      storage = session.getStorage();
      deleteThenCreateOnTheSameInstance("memoryRecreate");
    }
  }

  private void deleteThenCreateOnTheSameInstance(String name) throws IOException {
    for (var rooted : new boolean[] {false, true}) {
      createStandaloneCollection(name + rooted);
      if (rooted) {
        var old = atomicOps().calculateInsideAtomicOperation(
            op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
        assertRecord(old, new byte[] {9});
        Assert.assertTrue(rootsPresent());
      }
      var created = atomicOps().calculateInsideAtomicOperation(op -> {
        if (!rooted) {
          Assert.assertEquals(0, collection.allocatePosition((byte) 2, op).collectionPosition);
        }
        collection.delete(op);
        Assert.assertFalse("Delete must clear root presence", rootsPresent());
        collection.create(op);
        Assert.assertFalse(rootsPresent());
        atomicOps().executeInsideAtomicOperation(
            reader -> collection.getRecordStatus(0, reader));
        Assert.assertFalse("Nested reader published roots of the replaced files",
            rootsPresent());
        var reserved = collection.allocatePosition((byte) 2, op);
        Assert.assertEquals(0, reserved.collectionPosition);
        return collection.createRecord(new byte[] {5}, (byte) 2, reserved, op);
      });
      assertRootExtents(2, 2, 3, 1);
      assertRecord(created, new byte[] {5});
      Assert.assertTrue(rootsPresent());
    }
  }

  /**
   * An update grows a pageless free space map or dirty page bit set on disk. A nested
   * reader and a nested writer that rolls back run before the update ends. A later lookup
   * in the update sees four roots, one of them uncommitted, and must not publish. The
   * lookups after the nested writer make no extent query.
   */
  @Test
  public void mixedRootUpdateNeverPublishesAroundNestedOperations() throws IOException {
    for (var versionOnly : new boolean[] {false, true}) {
      createStandaloneCollection("mixedNested" + versionOnly);
      var original = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
      var missingId = fileId(versionOnly ? ".dpb" : ".fsm");
      storage.getReadCache().shrinkFile(missingId, 0, storage.getWriteCache());
      var mixedExtents = new long[] {2, 2, versionOnly ? 3 : 0, versionOnly ? 0 : 1};
      assertRootExtents(mixedExtents);
      var probe = new CollectionAccessProbe(storage, collection);
      var writer = startOperation();
      try {
        var observedWriter = probe.observe(writer);
        if (versionOnly) {
          collection.updateRecordVersion(original.collectionPosition, observedWriter);
        } else {
          collection.updateRecord(original.collectionPosition, new byte[] {8}, (byte) 2,
              observedWriter);
        }
        Assert.assertTrue("Update must allocate the missing root",
            writer.filledUpTo(missingId) > 0);
        atomicOps().executeInsideAtomicOperation(reader -> Assert.assertEquals(
            PaginatedCollection.RECORD_STATUS.PRESENT,
            collection.getRecordStatus(original.collectionPosition, reader)));
        Assert.assertFalse("Nested reader published", rootsPresent());
        var inner = startOperation();
        try {
          collection.allocatePosition((byte) 2, inner);
        } finally {
          endOperation(inner, false);
        }
        probe.clear();
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT,
            collection.getRecordStatus(original.collectionPosition, observedWriter));
        Assertions.assertThat(probe.operationExtents).isEmpty();
        Assert.assertFalse("Update published its own uncommitted root", rootsPresent());
      } finally {
        endOperation(writer, false);
      }
      Assert.assertFalse(rootsPresent());
      assertRootExtents(mixedExtents);
      var inserted = atomicOps().calculateInsideAtomicOperation(op -> {
        var reserved = collection.allocatePosition((byte) 2, op);
        return collection.createRecord(new byte[] {5}, (byte) 2, reserved, op);
      });
      assertRecord(original, new byte[] {9});
      assertRecord(inserted, new byte[] {5});
      Assert.assertTrue(rootsPresent());
    }
  }

  /**
   * A version update grows the pageless dirty page bit set in memory. The new page is
   * visible to every operation at once. A distinct reader on the writer thread must not
   * publish root presence while the update is active.
   */
  @Test
  public void nestedMemoryReaderCannotPublishActiveHelperRoot() throws IOException {
    var memory = DB_NAME + "_mixedNestedReader";
    youTrackDB.create(memory, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = youTrackDB.open(memory, "admin", "admin")) {
      storage = session.getStorage();
      createStandaloneCollection("memoryMixedNested");
      var original = atomicOps().calculateInsideAtomicOperation(
          op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
      var dirty = fileId(".dpb");
      var writes = storage.getWriteCache();
      var reads = storage.getReadCache();
      // Memory does not support shrinking. Replace this fixture's file with an empty one.
      var dirtyName = writes.fileNameById(dirty);
      reads.deleteFile(dirty, writes);
      reads.addFile(dirtyName, dirty, writes);
      assertRootExtents(2, 2, 3, 0);
      Assert.assertFalse(rootsPresent());
      var writer = startOperation();
      try {
        collection.updateRecordVersion(original.collectionPosition, writer);
        atomicOps().executeInsideAtomicOperation(reader -> Assert.assertEquals(
            PaginatedCollection.RECORD_STATUS.PRESENT,
            collection.getRecordStatus(original.collectionPosition, reader)));
        Assert.assertFalse("Nested reader published an active helper root", rootsPresent());
      } finally {
        endOperation(writer, false);
      }
      Assert.assertFalse(rootsPresent());
      assertRecord(original, new byte[] {9});
      Assert.assertTrue("A later reader may discover the retained blank root", rootsPresent());
    }
  }

  /**
   * Four cold readers start before the fact is stored. The test holds the discovery monitor
   * until each reader has made its optimistic position map query. The readers then share
   * one locked pass over the four files.
   */
  @Test
  public void racingColdReadersShareOneLockedDiscovery() throws Exception {
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    Assert.assertFalse(rootsPresent());
    var data = collection.getFileId();
    var map = fileId(".cpm");
    var fsm = fileId(".fsm");
    var dirty = fileId(".dpb");
    var probe = new CollectionAccessProbe(storage, collection);
    final int readers = 4;
    try (var executor = Executors.newFixedThreadPool(readers)) {
      var futures = new ArrayList<java.util.concurrent.Future<?>>();
      synchronized (collection) {
        for (int i = 0; i < readers; i++) {
          futures.add(executor.submit(() -> {
            atomicOps().executeInsideAtomicOperation(
                op -> Assert.assertTrue(collection.exists(0, probe.observe(op))));
            return null;
          }));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (probe.extents.size() < readers && System.nanoTime() < deadline) {
          Thread.sleep(5);
        }
        Assertions.assertThat(probe.extents).hasSize(readers).containsOnly(map);
        Assert.assertFalse(rootsPresent());
      }
      for (var future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    }
    Assertions.assertThat(probe.extents).hasSize(readers + 4);
    Assertions.assertThat(probe.extents.subList(readers, readers + 4))
        .containsExactly(map, data, fsm, dirty);
    Assert.assertTrue(rootsPresent());
  }

  /**
   * Garbage collection holds the collection writer lock and a write overlay on an existing
   * tail page before its first map lookup. The lookup discovers the committed roots with
   * one pass over the four files. The next lookup makes no extent query.
   */
  @Test
  public void lockOwnerWithExistingTailOverlayDiscoversRootsWithOnePass() throws IOException {
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    var data = collection.getFileId();
    var map = fileId(".cpm");
    var fsm = fileId(".fsm");
    var dirty = fileId(".dpb");
    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      collection.acquireAtomicExclusiveLock(observed);
      try (var ignored = op.loadPageForWrite(data, 1, 1, true)) {
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT,
            collection.getRecordStatus(0, observed));
        Assertions.assertThat(probe.extents).containsExactly(map, data, fsm, dirty);
        Assert.assertTrue(rootsPresent());
        probe.clear();
        Assert.assertEquals(PaginatedCollection.RECORD_STATUS.PRESENT,
            collection.getRecordStatus(0, observed));
        Assertions.assertThat(probe.operationExtents).isEmpty();
      }
    });
  }

  /**
   * A repeated reservation in the first-write operation makes no extent query at the
   * operation level. The first case creates all four roots. The second case creates only
   * the position map root beside three committed roots.
   */
  @Test
  public void repeatedReservationsMakeNoOperationLevelExtentQuery() throws IOException {
    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      Assert.assertEquals(0, collection.allocatePosition((byte) 2, observed).collectionPosition);
      probe.clear();
      Assert.assertEquals(1, collection.allocatePosition((byte) 2, observed).collectionPosition);
      Assertions.assertThat(probe.operationExtents).isEmpty();
      Assert.assertFalse(rootsPresent());
    });

    createStandaloneCollection("mixedRepeat");
    var data = collection.getFileId();
    var fsm = fileId(".fsm");
    var dirty = fileId(".dpb");
    atomicOps().executeInsideAtomicOperation(op -> {
      try (var entry = op.allocatePageForWrite(data, 0)) {
        new PaginatedCollectionStateV2(entry).setFileSize(0);
      }
      try (var entry = op.allocatePageForWrite(fsm, 0)) {
        new FreeSpaceMapPage(entry).init();
      }
      try (var entry = op.allocatePageForWrite(dirty, 0)) {
        new DirtyPageBitSetPage(entry).init();
      }
    });
    var mixedProbe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = mixedProbe.observe(op);
      Assert.assertEquals(0, collection.allocatePosition((byte) 2, observed).collectionPosition);
      mixedProbe.clear();
      Assert.assertEquals(1, collection.allocatePosition((byte) 2, observed).collectionPosition);
      Assertions.assertThat(mixedProbe.operationExtents).isEmpty();
      Assert.assertFalse(rootsPresent());
    });
  }

  /** Close and open clear root presence. The next reader discovers the roots again. */
  @Test
  public void closeAndOpenClearRootPresence() throws IOException {
    var created = atomicOps().calculateInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    assertRecord(created, new byte[] {9});
    Assert.assertTrue(rootsPresent());
    collection.close();
    Assert.assertFalse("Close must clear root presence", rootsPresent());
    atomicOps().executeInsideAtomicOperation(collection::open);
    Assert.assertFalse(rootsPresent());
    assertRecord(created, new byte[] {9});
    Assert.assertTrue(rootsPresent());
  }

  @Test
  public void createAfterCommittedDeleteResetsApproximateRecordCount() throws IOException {
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    Assert.assertEquals(1, collection.getApproximateRecordsCount());
    atomicOps().executeInsideAtomicOperation(collection::delete);
    atomicOps().executeInsideAtomicOperation(collection::create);
    atomicOps()
        .executeInsideAtomicOperation(op -> Assert.assertEquals(0, collection.getEntries(op)));
    Assert.assertEquals(0, collection.getApproximateRecordsCount());
  }

  /**
   * A writer on another thread created the roots and ended. The next writer owns the lock
   * on a different thread. It must treat the first writer as ended, discover the committed
   * roots with one pass, publish them and drop the private knowledge.
   */
  @Test
  public void endedWriterOnAnotherThreadDoesNotBlockDiscovery() throws Exception {
    var data = collection.getFileId();
    var map = fileId(".cpm");
    var fsm = fileId(".fsm");
    var dirty = fileId(".dpb");
    try (var executor = Executors.newSingleThreadExecutor()) {
      executor.submit(() -> {
        atomicOps().executeInsideAtomicOperation(
            op -> collection.allocatePosition((byte) 2, op));
        return null;
      }).get(30, TimeUnit.SECONDS);
    }
    Assert.assertFalse(rootsPresent());
    Assert.assertNotNull(rootViews());
    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      Assert.assertEquals(1, collection.allocatePosition((byte) 2, observed).collectionPosition);
      Assert.assertTrue(rootsPresent());
      Assertions.assertThat(probe.extents).containsExactly(map, data, fsm, dirty);
      Assert.assertNull(rootViews());
    });
  }

  /**
   * The collection keeps no private root knowledge after the fact is stored. A reader
   * publication drops the entry of the ended first writer. A reopened complete collection
   * and its warm writes never allocate the list.
   */
  @Test
  public void publicationDropsPrivateRootKnowledge() throws IOException {
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {9}, (byte) 2, null, op));
    Assert.assertNotNull(rootViews());
    atomicOps().executeInsideAtomicOperation(op -> Assert.assertTrue(collection.exists(0, op)));
    Assert.assertTrue(rootsPresent());
    Assert.assertNull(rootViews());
    flushToReadCache();
    Assert.assertTrue(rootsPresent());
    Assert.assertNull(rootViews());
    atomicOps().executeInsideAtomicOperation(
        op -> collection.createRecord(new byte[] {8}, (byte) 2, null, op));
    Assert.assertNull(rootViews());
  }

  /**
   * The first reservation fails after it created the data and position map roots. The
   * operation must not remember a complete root set. A second reservation in the same
   * operation creates the two missing roots and the insert succeeds.
   */
  @Test
  public void failedBootstrapRecordsNoPrivateCompletion() throws IOException {
    var fsm = fileId(".fsm");
    var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
    var operation = startOperation();
    PhysicalPosition created;
    try {
      var delegate = delegatesTo(operation);
      var observed = mock(AtomicOperation.class, call -> {
        if (fail.get() && call.getMethod().getName().equals("allocatePageForWrite")
            && (long) call.getArgument(0) == fsm) {
          throw new IOException("injected");
        }
        return delegate.answer(call);
      });
      Assert.assertThrows(RuntimeException.class,
          () -> collection.allocatePosition((byte) 2, observed));
      Assert.assertFalse(rootsPresent());
      Assert.assertEquals(0, operation.filledUpTo(fsm));
      fail.set(false);
      var reserved = collection.allocatePosition((byte) 2, observed);
      created = collection.createRecord(new byte[] {5}, (byte) 2, reserved, observed);
      Assert.assertFalse(rootsPresent());
    } finally {
      endOperation(operation, true);
    }
    assertRootExtents(2, 2, 3, 1);
    assertRecord(created, new byte[] {5});
  }

  /**
   * A read in a pageless collection costs one position map extent query and no page
   * request, also for an operation that owns the collection writer lock.
   */
  @Test
  public void pagelessReadsByTheLockOwnerCostOneMapExtentQuery() throws IOException {
    var map = fileId(".cpm");
    var probe = new CollectionAccessProbe(storage, collection);
    atomicOps().executeInsideAtomicOperation(op -> {
      var observed = probe.observe(op);
      collection.acquireAtomicExclusiveLock(observed);
      Assert.assertFalse(collection.exists(0, observed));
      Assertions.assertThat(probe.extents).containsExactly(map);
      probe.clear();
      Assert.assertThrows(RecordNotFoundException.class,
          () -> collection.readRecord(0, observed));
      Assertions.assertThat(probe.extents).containsExactly(map);
      Assertions.assertThat(probe.pages).isEmpty();
    });
    assertRootExtents(0, 0, 0, 0);
  }
}
