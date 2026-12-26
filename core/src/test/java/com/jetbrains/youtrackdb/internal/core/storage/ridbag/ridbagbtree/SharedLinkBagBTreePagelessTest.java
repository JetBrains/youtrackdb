package com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree;

import static com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkCollectionsBTreeManagerSharedAllocatorTest.allocatorCounter;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationTestBridge;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkCollectionsBTreeManagerShared;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SharedLinkBagBTreePagelessTest {

  private static final String NAME = "pageless";
  private static final int SLOT = 9876;
  private static final EdgeKey KEY = new EdgeKey(7, 3, 1, 0);
  private static final LinkBagValue VALUE = new LinkBagValue(3, 0, 0, false);

  @Rule
  public TemporaryFolder directory = new TemporaryFolder();
  private YouTrackDBImpl db;
  private AbstractStorage storage;
  private long allocatorBaseline;
  private AtomicOperationsManager operations;
  private SharedLinkBagBTree tree;

  @Before
  public void setUp() throws Exception {
    db = (YouTrackDBImpl) YourTracks.instance(directory.getRoot().getPath());
    try (var ignored =
        StorageBirthTestSupport.selectBirthFormat(db, NAME, StorageFormat.LAYOUT_29)) {
      db.create(NAME, DatabaseType.DISK, "admin", "admin", "admin");
    }
    try (var session = db.open(NAME, "admin", "admin")) {
      storage = session.getStorage();
      allocatorBaseline = allocatorCounter(storage);
    }
    operations = storage.getAtomicOperationsManager();
    tree = operations.calculateInsideAtomicOperation(op -> {
      var manager = manager();
      manager.createComponent(op, SLOT);
      return manager.getComponentByCollectionId(SLOT, op);
    });
  }

  @After
  public void tearDown() {
    if (db != null) {
      db.close();
    }
  }

  @Test
  public void readsAndWritesThatStoreNothingDoNotRequestPages() throws Exception {
    assertThat(fileBytes()).isZero();
    var probe = new AccessProbe(storage, tree);
    operations.executeInsideAtomicOperation(operation -> {
      var op = probe.observe(operation);
      assertThat(tree.getRidBagIdCounter(op)).isZero();
      assertThat(tree.get(KEY, op)).isNull();
      assertThat(tree.findCurrentEntry(op, 7, 3, 1)).isNull();
      assertThat(tree.findVisibleEntry(op, 7, 3, 1)).isNull();
      assertThat(tree.firstKey(op)).isNull();
      assertThat(tree.lastKey(op)).isNull();
      assertThat(tree.remove(op, KEY)).isNull();
      tree.updateRidBagIdCounter(op, 0);
      for (var forward : new boolean[] {true, false}) {
        try (var bounded = tree.streamEntriesBetween(KEY, true, KEY, true, forward, op);
            var unbounded = tree.iterateEntriesMinor(KEY, true, forward, op)) {
          assertThat(bounded.toList()).isEmpty();
          assertThat(unbounded.toList()).isEmpty();
        }
      }
    });
    assertThat(probe.pages).isEmpty();
    assertThat(probe.extents).isPositive();
    assertThat(fileBytes()).isZero();
  }

  @Test
  public void firstPutIsVisibleToItsWriterAndToACursorCreatedBeforeInitialization()
      throws Exception {
    var probe = new AccessProbe(storage, tree);
    operations.executeInsideAtomicOperation(operation -> {
      var op = probe.observe(operation);
      try (var cursor = tree.streamEntriesBetween(KEY, true, KEY, true, true, op);
          var reverse = tree.streamEntriesBetween(KEY, true, KEY, true, false, op)) {
        assertThat(probe.extents).isZero();
        assertThat(probe.pages).isEmpty();
        assertThat(tree.put(op, KEY, VALUE)).isTrue();
        assertThat(probe.extents).isEqualTo(1);
        assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
        assertThat(tree.getRidBagIdCounter(op)).isZero();
        assertThat(cursor.toList()).hasSize(1);
        assertThat(reverse.toList()).hasSize(1);
        assertThat(probe.extents).isEqualTo(1);
      }
      assertThat(fileBytes()).isZero();
    });
    assertBothPagesOnDisk();
    operations.executeInsideAtomicOperation(op -> assertThat(tree.get(KEY, op)).isEqualTo(VALUE));
  }

  @Test
  public void rolledBackFirstCounterWriteDoesNotPublishPagesOrCounter() throws Exception {
    var expectedLinkBagId = -(allocatorBaseline + 1);
    operations.executeInsideAtomicOperation(op -> {
      tree.updateRidBagIdCounter(op, 4);
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(4);
      op.rollbackInProgress();
    });
    assertThat(fileBytes()).isZero();
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.getRidBagIdCounter(op)).isZero();
      var pointer = manager().createBTree(SLOT, op, null);
      assertThat(pointer.linkBagId()).isEqualTo(expectedLinkBagId);
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(-pointer.linkBagId());
    });
    assertBothPagesOnDisk();
  }

  @Test
  public void failureAllocatingTheRootRollsBackEvenIfTheCallerCatchesIt() throws Exception {
    operations.executeInsideAtomicOperation(operation -> {
      var delegate = delegatesTo(operation);
      var failing = mock(AtomicOperation.class, call -> {
        if (call.getMethod().getName().equals("allocatePageForWrite")
            && (long) call.getArgument(1) == 1) {
          throw new IOException("Root allocation failed");
        }
        return delegate.answer(call);
      });
      assertThat(assertThrows(RuntimeException.class, () -> tree.put(failing, KEY, VALUE)))
          .hasRootCauseMessage("Root allocation failed");
      assertThat(operation.isRollbackInProgress()).isTrue();
    });

    assertThat(fileBytes()).isZero();
    operations.executeInsideAtomicOperation(op -> assertThat(tree.get(KEY, op)).isNull());
    operations.executeInsideAtomicOperation(op -> assertThat(tree.put(op, KEY, VALUE)).isTrue());
    assertBothPagesOnDisk();
  }

  @Test
  public void caughtMetadataAllocationFailureDoesNotLetLaterReadsGrowTheFile() throws Exception {
    operations.executeInsideAtomicOperation(op -> {
      var failing = failPageRequest(op, "allocatePageForWrite", 0);
      assertThat(assertThrows(RuntimeException.class, () -> tree.put(failing, KEY, VALUE)))
          .hasRootCauseMessage("Injected page request failure");
      assertThat(op.isRollbackInProgress()).isTrue();
      assertThat(fileBytes()).isZero();

      var read = assertThrows(RuntimeException.class, () -> tree.getRidBagIdCounter(op));
      assertThat(read).hasRootCauseInstanceOf(StorageException.class);
      assertThat(read.getCause()).hasMessageContaining("must roll back");
      storage.getWriteCache().flush(tree.getFileId());
      assertThat(fileBytes()).isZero();
    });
    assertThat(fileBytes()).isZero();
    operations.executeInsideAtomicOperation(op -> assertThat(tree.put(op, KEY, VALUE)).isTrue());
    assertBothPagesOnDisk();
  }

  @Test
  public void reloadingInTheFirstWriterDoesNotPublishPagesThatRollBack() throws Exception {
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.put(op, KEY, VALUE)).isTrue();
      tree.load(op);
      assertThat(tree.getRidBagIdCounter(op)).isZero();
      op.rollbackInProgress();
    });
    assertThat(fileBytes()).isZero();

    var probe = new AccessProbe(storage, tree);
    operations.executeInsideAtomicOperation(
        op -> assertThat(tree.getRidBagIdCounter(probe.observe(op))).isZero());
    assertThat(probe.pages).isEmpty();
    assertThat(fileBytes()).isZero();
  }

  @Test
  public void caughtFailureReadingTheNewRootRollsBackInitialization() throws Exception {
    operations.executeInsideAtomicOperation(op -> {
      var failing = failPageRequest(op, "loadPageForRead", 1);
      assertThat(assertThrows(RuntimeException.class, () -> tree.put(failing, KEY, VALUE)))
          .hasRootCauseMessage("Injected page request failure");
    });
    storage.getWriteCache().flush(tree.getFileId());
    assertThat(fileBytes()).isZero();
  }

  @Test
  public void caughtFailureWritingTheFirstCounterRollsBackInitialization() throws Exception {
    operations.executeInsideAtomicOperation(op -> {
      var failing = failPageRequest(op, "loadPageForWrite", 0);
      assertThat(assertThrows(RuntimeException.class,
          () -> tree.updateRidBagIdCounter(failing, 1)))
          .hasRootCauseMessage("Injected page request failure");
    });
    storage.getWriteCache().flush(tree.getFileId());
    assertThat(fileBytes()).isZero();
  }

  @Test
  public void caughtFirstPutWalFlushFailureRollsBackInitialization() throws Exception {
    assertFirstWriteWalFlushFailureRollsBack(op -> tree.put(op, KEY, VALUE));
  }

  @Test
  public void caughtFirstCounterWalFlushFailureRollsBackInitialization() throws Exception {
    assertFirstWriteWalFlushFailureRollsBack(op -> tree.updateRidBagIdCounter(op, 1));
  }

  private void assertFirstWriteWalFlushFailureRollsBack(TxConsumer write)
      throws Exception {
    var rollbackMarked = operations.calculateInsideAtomicOperation(op -> {
      var walField = field(op.getClass(), "writeAheadLog");
      var wal = (WriteAheadLog) walField.get(op);
      var delegate = delegatesTo(wal);
      var failingWal = mock(WriteAheadLog.class, delegate);
      doAnswer(call -> {
        throw new IOException("Injected first write WAL flush failure");
      }).doAnswer(delegate).when(failingWal).log(any(RidbagEntryPointInitOp.class));
      walField.set(op, failingWal);
      try {
        assertThat(assertThrows(RuntimeException.class, () -> write.accept(op)))
            .hasRootCauseMessage("Injected first write WAL flush failure");
        return op.isRollbackInProgress();
      } finally {
        // A commit must use the same log as the atomic operation.
        walField.set(op, wal);
      }
    });
    storage.getWriteCache().flush(tree.getFileId());
    assertThat(List.of(rollbackMarked, fileBytes()))
        .as("rollback marked and physical file size after the operation ends")
        .containsExactly(true, 0L);
  }

  private static AtomicOperation failPageRequest(AtomicOperation operation, String method,
      long pageIndex) {
    var delegate = delegatesTo(operation);
    return mock(AtomicOperation.class, call -> {
      if (call.getMethod().getName().equals(method) && (long) call.getArgument(1) == pageIndex) {
        throw new IOException("Injected page request failure");
      }
      return delegate.answer(call);
    });
  }

  @Test
  public void reusingTheSlotInTheDeletionOperationInitializesBothPages() throws Exception {
    var expectedLinkBagId = -(allocatorBaseline + 1);
    operations.executeInsideAtomicOperation(op -> {
      tree.put(op, KEY, VALUE);
      var pointer = manager().createBTree(SLOT, op, null);
      assertThat(pointer.linkBagId()).isEqualTo(expectedLinkBagId);
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(-pointer.linkBagId());
    });
    assertBothPagesOnDisk();
    var oldId = tree.getFileId();
    tree = operations.calculateInsideAtomicOperation(op -> {
      var manager = manager();
      manager.deleteComponentByCollectionId(op, SLOT);
      manager.createComponent(op, SLOT);
      var replacement = manager.getComponentByCollectionId(SLOT, op);
      assertThat(replacement.getFileId()).isEqualTo(oldId);
      assertThat(op.filledUpTo(oldId)).isEqualTo(2);
      assertThat(replacement.get(KEY, op)).isNull();
      assertThat(hasPublishedPages(replacement)).isFalse();
      return replacement;
    });
    assertBothPagesOnDisk();
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.get(KEY, op)).isNull();
      assertThat(tree.getRidBagIdCounter(op)).isZero();
    });
  }

  @Test
  public void managerLoadDoesNotRequestMetadataForAPagelessTree() throws Exception {
    var op = operations.startAtomicOperation();
    try {
      operations.startToApplyOperations(op);
      var observed = mock(AtomicOperation.class, call -> {
        if (call.getMethod().getName().equals("loadPageForRead")
            && (long) call.getArgument(0) == tree.getFileId()) {
          throw new AssertionError("A pageless tree has no metadata page");
        }
        return delegatesTo(op).answer(call);
      });
      manager().load(observed);
    } finally {
      operations.endAtomicOperation(op, null);
    }
    assertThat(fileBytes()).isZero();
  }

  @Test
  public void committedSingleMetadataPageIsPresentAndSuppliesTheStoredCounter() throws Exception {
    operations.executeInsideAtomicOperation(op -> {
      operations.acquireExclusiveLockTillOperationComplete(op, tree);
      try (var entry = op.allocatePageForWrite(tree.getFileId(), 0)) {
        var metadata = new EntryPoint(entry);
        metadata.init();
        metadata.setRidBagIdCounter(4);
      }
    });
    storage.getWriteCache().flush(tree.getFileId());
    assertThat(fileBytes()).isEqualTo(storage.getWriteCache().pageSize());
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(4);
      assertThat(hasPublishedPages(tree)).isTrue();
    });
  }

  @Test
  public void coldHandleDiscoversCommittedPagesBeforeUpdatingTheCounterAndInserting()
      throws Exception {
    operations.executeInsideAtomicOperation(op -> tree.updateRidBagIdCounter(op, 1));
    operations.executeInsideAtomicOperation(op -> {
      tree.load(op);
      assertThat(hasPublishedPages(tree)).isFalse();
      tree.updateRidBagIdCounter(op, 2);
      assertThat(hasPublishedPages(tree)).isTrue();
      assertThat(tree.put(op, KEY, VALUE)).isTrue();
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(2);
    });
    assertBothPagesOnDisk();
  }

  @Test
  public void managerLoadAndCloseClearPublishedPagesOnTheDiscardedHandles() throws Exception {
    operations.executeInsideAtomicOperation(op -> tree.updateRidBagIdCounter(op, 4));
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(4);
      assertThat(hasPublishedPages(tree)).isTrue();
    });
    operations.executeInsideAtomicOperation(manager()::load);
    assertThat(hasPublishedPages(tree)).isFalse();

    var loaded = operations.calculateInsideAtomicOperation(
        op -> manager().getComponentByCollectionId(SLOT, op));
    assertThat(loaded).isNotSameAs(tree);
    assertThat(hasPublishedPages(loaded)).isTrue();
    manager().close();
    assertThat(hasPublishedPages(loaded)).isFalse();
  }

  @Test
  public void firstCounterWriteQueriesTheWriteCacheExtentFiveTimesThroughCommit()
      throws Exception {
    assertThat(fileBytes()).isZero();
    var extents = new ArrayList<Long>();
    var delegate = delegatesTo(storage.getWriteCache());
    var observed = mock(WriteCache.class, call -> {
      if (call.getMethod().getName().equals("getFilledUpTo")) {
        extents.add(call.getArgument(0));
      }
      return delegate.answer(call);
    });
    operations.executeInsideAtomicOperation(op -> {
      field(op.getClass(), "writeCache").set(op, observed);
      tree.updateRidBagIdCounter(op, 1);
    });
    var fileId = tree.getFileId();
    assertThat(extents).containsExactly(fileId, fileId, fileId, fileId, fileId);
    assertBothPagesOnDisk();
  }

  @Test(timeout = 40000)
  public void warmOptimisticLookupCompletesWhileAnotherThreadHoldsTheComponentLock()
      throws Exception {
    operations.executeInsideAtomicOperation(op -> tree.put(op, KEY, VALUE));
    operations.executeInsideAtomicOperation(op -> assertThat(tree.get(KEY, op)).isEqualTo(VALUE));
    try (var executor = Executors.newSingleThreadExecutor()) {
      tree.lockExclusive();
      try {
        var lookup = executor.submit(
            () -> operations.calculateInsideAtomicOperation(op -> tree.get(KEY, op)));
        assertThat(lookup.get(10, TimeUnit.SECONDS)).isEqualTo(VALUE);
      } finally {
        tree.unlockExclusive();
      }
    }
  }

  @Test
  public void diskIdentityCreationUsesTheRegisteredNameRatherThanTheConstructorName()
      throws Exception {
    var databaseName = "identityPageless";
    try (var ignored =
        StorageBirthTestSupport.selectBirthFormat(db, databaseName, StorageFormat.LAYOUT_30)) {
      db.create(databaseName, DatabaseType.DISK, "admin", "admin", "admin");
    }
    try (var session = db.open(databaseName, "admin", "admin")) {
      var identityStorage = session.getStorage();
      var lock = (ScalableRWLock) field(AbstractStorage.class, "stateLock").get(identityStorage);
      var identityOperations = identityStorage.getAtomicOperationsManager();
      var role = PageFileRole.LINK_BAG_TREE;
      var identity = new PageFileIdentity(role, SLOT);
      var extension = role.layout27Extension();
      var fileName = PageFileNames.layout28(identity);
      var stem = fileName.substring(0, fileName.length() - extension.length());
      var first = new SharedLinkBagBTree(identityStorage, stem, extension, identity);
      var distinct = new SharedLinkBagBTree(identityStorage, stem, extension,
          new PageFileIdentity(role, SLOT + 1));
      var replacement = new SharedLinkBagBTree(identityStorage, "different", extension, identity);
      lock.writeLock().lock();
      try {
        identityOperations.executeInsideAtomicOperation(first::create);
        assertThat(fileBytes(identityStorage, first)).isZero();
        identityOperations.executeInsideAtomicOperation(distinct::create);
        assertThat(fileBytes(identityStorage, distinct)).isZero();

        identityOperations.executeInsideAtomicOperation(op -> {
          first.delete(op);
          replacement.create(op);
          assertThat(replacement.getFileId()).isEqualTo(first.getFileId());
          assertThat(op.filledUpTo(replacement.getFileId())).isEqualTo(2);
          assertThat(replacement.getRidBagIdCounter(op)).isZero();
          assertThat(hasPublishedPages(replacement)).isFalse();
        });
      } finally {
        lock.writeLock().unlock();
      }
    }
  }

  @Test(timeout = 40000)
  public void readerWaitsForTheFirstWriteToApplyBeforeProbingExtent() throws Exception {
    var paused = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var readerStarted = new CountDownLatch(1);
    var readerThread = new AtomicReference<Thread>();
    var cache = storage.getReadCache();
    assertThat(cache.writePinBudget()).isGreaterThanOrEqualTo(2);
    var delegate = delegatesTo(cache);
    var pageSetCache = mock(ReadCache.class,
        call -> call.getMethod().getName().equals("commitPageLimit") ? 2 : delegate.answer(call));
    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> {
        operations.executeInsideAtomicOperation(op -> {
          tree.put(op, KEY, VALUE);
          field(op.getClass(), "readCache").set(op, pageSetCache);
          AtomicOperationTestBridge.installPageSetPauseHook(op, (pages, firstPublished) -> {
            if (!firstPublished) {
              paused.countDown();
              await(resume);
            }
          });
        });
        return null;
      });
      try {
        await(paused);
        var reader = executor.submit(() -> operations.calculateInsideAtomicOperation(op -> {
          readerThread.set(Thread.currentThread());
          readerStarted.countDown();
          return tree.get(KEY, op);
        }));
        await(readerStarted);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!reader.isDone() && System.nanoTime() < deadline
            && !isInsidePageDiscovery(readerThread.get())) {
          Thread.sleep(1);
        }
        assertThat(reader.isDone()).isFalse();
        assertThat(isInsidePageDiscovery(readerThread.get())).isTrue();
        resume.countDown();
        assertThat(reader.get(10, TimeUnit.SECONDS)).isEqualTo(VALUE);
        writer.get(10, TimeUnit.SECONDS);
      } finally {
        resume.countDown();
      }
    }
  }

  @Test
  public void initializedOperationsKeepTheSingleLeafAccessCounts() throws Exception {
    operations.executeInsideAtomicOperation(op -> tree.put(op, KEY, VALUE));
    operations.executeInsideAtomicOperation(op -> assertThat(tree.getRidBagIdCounter(op)).isZero());
    var expectedLinkBagId = -(allocatorBaseline + 1);
    var probe = new AccessProbe(storage, tree);
    operations.executeInsideAtomicOperation(operation -> {
      var op = probe.observe(operation);
      assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
      probe.assertPages("optimistic:1");
      assertThat(tree.findCurrentEntry(op, 7, 3, 1)).isNotNull();
      probe.assertPages("optimistic:1");
      assertThat(tree.findVisibleEntry(op, 7, 3, 1)).isNotNull();
      probe.assertPages("optimistic:1");
      assertThat(tree.firstKey(op)).isEqualTo(KEY);
      probe.assertPages("read:1", "read:1");
      assertThat(tree.lastKey(op)).isEqualTo(KEY);
      probe.assertPages("read:1", "read:1");
      try (var cursor = tree.streamEntriesBetween(KEY, true, KEY, true, true, op)) {
        assertThat(cursor.toList()).hasSize(1);
      }
      probe.assertPages("optimistic:1", "optimistic:1");
      try (var cursor = tree.streamEntriesBetween(KEY, true, KEY, true, false, op)) {
        assertThat(cursor.toList()).hasSize(1);
      }
      probe.assertPages("read:1", "read:1", "read:1", "read:1");
      assertThat(tree.put(op, KEY, VALUE)).isFalse();
      probe.assertPages("read:1", "read:1", "read:1", "write:1");
      assertThat(tree.remove(op, KEY)).isEqualTo(VALUE);
      probe.assertPages("read:1", "read:1", "read:1", "write:1", "write:0");
      var pointer = manager().createBTree(SLOT, op, null);
      assertThat(pointer.linkBagId()).isEqualTo(expectedLinkBagId);
      probe.assertPages("write:0");
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(-pointer.linkBagId());
      probe.assertPages("read:0");
    });
  }

  private static boolean isInsidePageDiscovery(Thread thread) {
    if (thread.getState() != Thread.State.WAITING
        && thread.getState() != Thread.State.BLOCKED) {
      return false;
    }
    for (var frame : thread.getStackTrace()) {
      if (frame.getClassName().equals(SharedLinkBagBTree.class.getName())
          && frame.getMethodName().equals("hasPages")) {
        return true;
      }
    }
    return false;
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private LinkCollectionsBTreeManagerShared manager() {
    return (LinkCollectionsBTreeManagerShared) storage.getLinkCollectionsBtreeCollectionManager();
  }

  private void assertBothPagesOnDisk() throws IOException {
    storage.getWriteCache().flush(tree.getFileId());
    assertThat(fileBytes()).isEqualTo(2L * storage.getWriteCache().pageSize());
  }

  private long fileBytes() throws IOException {
    return fileBytes(storage, tree);
  }

  private long fileBytes(AbstractStorage targetStorage, SharedLinkBagBTree targetTree)
      throws IOException {
    var name = targetStorage.getWriteCache().nativeFileNameById(targetTree.getFileId());
    return Files.size(directory.getRoot().toPath().resolve(targetStorage.getName()).resolve(name));
  }

  static boolean hasPublishedPages(SharedLinkBagBTree target) throws Exception {
    return field(SharedLinkBagBTree.class, "pagesInitialized").getBoolean(target);
  }

  private static java.lang.reflect.Field field(Class<?> type, String name)
      throws ReflectiveOperationException {
    var field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  static final class AccessProbe {
    private final List<String> pages = new ArrayList<>();
    private int extents;

    AccessProbe(AbstractStorage storage, SharedLinkBagBTree target) throws Exception {
      var cache = storage.getReadCache();
      var observer = mock(ReadCache.class, delegatesTo(cache));
      doAnswer(call -> {
        pages.add("optimistic:" + call.getArgument(1));
        return cache.getCacheEntryOptimistic(call.getArgument(0), call.getArgument(1));
      }).when(observer).getCacheEntryOptimistic(anyLong(), anyLong());
      field(StorageComponent.class, "readCache").set(target, observer);
    }

    AtomicOperation observe(AtomicOperation operation) {
      var delegate = delegatesTo(operation);
      return mock(AtomicOperation.class, call -> {
        switch (call.getMethod().getName()) {
          case "loadPageForRead" -> pages.add("read:" + call.getArgument(1));
          case "loadPageForWrite" -> pages.add("write:" + call.getArgument(1));
          case "allocatePageForWrite" -> pages.add("allocate:" + call.getArgument(1));
          case "filledUpTo" -> extents++;
          default -> {
          }
        }
        return delegate.answer(call);
      });
    }

    void assertPages(String... expected) {
      assertAccess(0, expected);
    }

    void assertAccess(int expectedExtents, String... expectedPages) {
      assertThat(pages).containsExactly(expectedPages);
      assertThat(extents).isEqualTo(expectedExtents);
      pages.clear();
      extents = 0;
    }
  }
}
