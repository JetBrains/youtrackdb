package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionStateV2;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class WOWCacheLogicalFileStateTest {

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  @Test
  public void exclusiveCreateRaceDoesNotOpenOrShrinkTheWinningFile() throws Exception {
    var file = mock(File.class);
    var failure = new FileAlreadyExistsException("raced");
    doThrow(failure).when(file).create();
    var create = WOWCache.class.getDeclaredMethod("createFile", File.class, boolean.class);
    create.setAccessible(true);

    var thrown = assertThrows(InvocationTargetException.class,
        () -> create.invoke(null, file, true));

    assertSame(failure, thrown.getCause());
    verify(file, never()).open();
    verify(file, never()).shrink(0);
    verify(file, never()).synch();
  }

  // Growth and metadata refresh after token capture must survive completion of a shorter prefix.
  @Test
  public void completionMergesGrowthAndCurrentMetadataWithinOneLifetime() throws Exception {
    var table = new LogicalPageFileTable();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9080);
    var name = PageFileNames.layout28(identity);
    int id = identity.internalId();
    var dependency =
        new com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber(
            7, 42);
    table.register(name, id, false, 5, 0, false, dependency);
    var captured = table.live(id);
    var capturedLatch = new java.util.concurrent.CountDownLatch(1);
    var refreshed = new java.util.concurrent.CountDownLatch(1);
    var executor = Executors.newSingleThreadExecutor();
    try {
      var completion = executor.submit(() -> {
        capturedLatch.countDown();
        assertTrue(refreshed.await(10, TimeUnit.SECONDS));
        assertTrue(table.isCurrent(id, captured.extents()));
        return table.publishCompleted(id, captured.extents(), 3);
      });
      assertTrue(capturedLatch.await(10, TimeUnit.SECONDS));
      captured.extents().allocateThrough(11);
      table.register(name, id, true);
      refreshed.countDown();
      assertTrue(completion.get(10, TimeUnit.SECONDS));
      var current = table.live(id);
      assertEquals(11, current.logicalExtent());
      assertEquals(3, current.diskExtent());
      assertTrue(current.diskPresent());
      assertTrue(current.nonDurable());
      org.junit.Assert.assertSame(dependency, current.creationLsn());
      org.junit.Assert.assertSame(captured.extents(), current.extents());
      assertTrue(table.publishCompleted(id, captured.extents(), 2));
      assertEquals(3, table.live(id).diskExtent());
      table.register(name, id, false);
      assertTrue(table.live(id).diskPresent());
      assertFalse(table.live(id).nonDurable());
      org.junit.Assert.assertSame(dependency, table.live(id).creationLsn());
    } finally {
      refreshed.countDown();
      executor.shutdownNow();
    }
  }

  // Refresh attempts the same entry after publication reads it. It must either wait for the
  // atomic update or finish before a broken get-then-put publisher overwrites its metadata.
  @Test
  public void completionSerializesRefreshInsideItsReadWriteWindow() throws Exception {
    var table = new LogicalPageFileTable();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9082);
    var name = PageFileNames.layout28(identity);
    int id = identity.internalId();
    table.register(name, id, false, 5, 0, false);
    var token = table.live(id).extents();
    var startRefresh = new java.util.concurrent.CountDownLatch(1);
    var finished = new java.util.concurrent.CountDownLatch(1);
    var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    var refresher = new Thread(() -> {
      try {
        assertTrue(startRefresh.await(10, TimeUnit.SECONDS));
        token.allocateThrough(11);
        table.register(name, id, true);
      } catch (Throwable thrown) {
        failure.set(thrown);
      } finally {
        finished.countDown();
      }
    }, "logical-file-refresh");
    refresher.start();
    try {
      assertTrue(table.publishCompleted(id, token, 3, () -> {
        startRefresh.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (finished.getCount() != 0 && refresher.getState() != Thread.State.BLOCKED) {
          assertTrue("refresh must reach the update window", System.nanoTime() < deadline);
          Thread.onSpinWait();
        }
      }));
      assertTrue(finished.await(10, TimeUnit.SECONDS));
      assertNull(failure.get());
      assertEquals(11, table.live(id).logicalExtent());
      assertTrue(table.live(id).nonDurable());
      assertTrue(table.live(id).diskPresent());
      assertEquals(3, table.live(id).diskExtent());
    } finally {
      startRefresh.countDown();
      refresher.join(TimeUnit.SECONDS.toMillis(10));
      assertFalse(refresher.isAlive());
    }
  }

  // Explicit extents refresh keeps published presence and the same lifetime, even at prefix zero.
  @Test
  public void explicitRefreshCannotUndoPublishedDiskPresence() {
    var table = new LogicalPageFileTable();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9083);
    var name = PageFileNames.layout28(identity);
    int id = identity.internalId();
    table.register(name, id, false, 5, 0, false);
    var token = table.live(id).extents();
    assertTrue(table.publishCompleted(id, token, 0));
    table.register(name, id, true, 0, 0, false);
    assertTrue(table.live(id).diskPresent());
    org.junit.Assert.assertSame(token, table.live(id).extents());
  }

  // Every terminal transition invalidates queued work before its simulated creation action.
  @Test
  public void staleLifetimeCannotCreateOrPublishIntoReplacement() {
    for (int transition = 0; transition < 3; transition++) {
      var table = new LogicalPageFileTable();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9081);
      var name = PageFileNames.layout28(identity);
      int id = identity.internalId();
      table.register(name, id, false, 8, 0, false);
      var token = table.live(id).extents();
      switch (transition) {
        case 0 -> table.delete(name, id);
        case 1 -> table.forget(id);
        default -> table.clear();
      }
      assertFalse(table.isCurrent(id, token));
      assertFalse(table.publishCompleted(id, token, 8));
      table.register(name, id, true, 2, 0, false);
      var replacement = table.live(id);
      var creates = new java.util.concurrent.atomic.AtomicInteger();
      if (table.isCurrent(id, token)) {
        creates.incrementAndGet();
      }
      assertEquals(0, creates.get());
      assertFalse(table.publishCompleted(id, token, 8));
      org.junit.Assert.assertSame(replacement, table.live(id));
      assertFalse(replacement.diskPresent());
      assertEquals(0, replacement.diskExtent());
    }
  }

  // Membership updates invalidate the snapshot without rebuilding it, even over many mutations.
  @Test
  public void individualMutationsDeferInventoryCopyUntilRead() throws Exception {
    var table = spy(new LogicalPageFileTable());
    for (int component = 9100; component < 10100; component++) {
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, component);
      table.register(PageFileNames.layout28(identity), identity.internalId(), false);
      verify(table, never()).copyLiveNames();
    }
    var before = table.inventory();
    assertEquals(1000, before.size());
    for (int component = 9100; component < 10100; component++) {
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, component);
      table.forget(identity.internalId());
      verify(table, times(1)).copyLiveNames();
    }
    assertTrue(table.inventory().isEmpty());
    assertEquals(1000, before.size());
  }

  // An executor deletion can invalidate an uncached inventory after a reader copies live names.
  // The in-flight reader may return its old copy, but later readers must not reuse that copy.
  @Test
  public void deletionBetweenInventoryCopyAndPublicationCannotCacheStaleNames() {
    var table = spy(new LogicalPageFileTable());
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9060);
    var name = PageFileNames.layout28(identity);
    table.register(name, identity.internalId(), false);
    doAnswer(invocation -> {
      var copy = invocation.callRealMethod();
      table.delete(name, identity.internalId());
      return copy;
    }).doCallRealMethod().when(table).copyLiveNames();

    var inFlight = table.inventory();
    assertEquals(Map.of(name, identity.internalId()), inFlight);
    assertTrue(table.deleted(identity.internalId()));
    assertNull(table.fileId(name));
    var fresh = table.inventory();
    assertTrue(fresh.isEmpty());
    org.junit.Assert.assertSame(fresh, table.inventory());
    assertEquals(Map.of(name, identity.internalId()), inFlight);
  }

  // Lazy snapshots reflect each mutation, reuse unchanged results and preserve older snapshots.
  @Test
  public void lazyInventoryRetainsReservationsAndStableSnapshots() {
    var table = new LogicalPageFileTable();
    var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 9060);
    var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 9061);
    var firstName = PageFileNames.layout28(first);
    var secondName = PageFileNames.layout28(second);
    table.register(firstName, first.internalId(), false);
    var before = table.inventory();
    org.junit.Assert.assertSame(before, table.inventory());
    table.delete(firstName, first.internalId());
    table.reserve(secondName, second.internalId());
    assertTrue(table.inventory().isEmpty());
    table.register(secondName, second.internalId(), false);
    assertEquals(Map.of(secondName, second.internalId()), table.inventory());
    assertEquals(Integer.valueOf(second.internalId()), table.fileId(secondName));
    table.delete(secondName, second.internalId());
    assertEquals(Map.of(firstName, first.internalId()), before);
    assertEquals(java.util.Set.of(firstName, secondName), new HashSet<>(table.deletedFiles()));
    assertThrows(UnsupportedOperationException.class, () -> before.clear());
    table.clear();
    assertTrue(table.deletedFiles().isEmpty());
  }

  @Test
  public void resolverChecksCanonicalNamesAndIdsWithoutDiskAccess() {
    var table = new LogicalPageFileTable();
    for (var role : PageFileRole.values()) {
      var identity = new PageFileIdentity(role, 9000);
      var name = PageFileNames.layout28(identity);
      int id = identity.internalId();
      assertEquals(identity, LogicalPageFileTable.resolve(name, id));
      assertThrows(IllegalArgumentException.class,
          () -> LogicalPageFileTable.resolve(name, id + 1));
      assertThrows(IllegalArgumentException.class,
          () -> LogicalPageFileTable.resolve(PageFileNames.layout28DiskName(identity), id));
      assertThrows(IllegalArgumentException.class,
          () -> LogicalPageFileTable.resolve(name.replace("9000", "09000"), id));
      assertNull(table.live(name, id));
      table.reserve(name, id);
      assertTrue(table.reserved(id));
      assertNull(table.live(name, id));
      table.register(name, id, true);
      assertFalse(table.reserved(id));
      assertTrue(table.live(name, id).nonDurable());
      table.delete(name, id);
      assertNull(table.live(name, id));
      assertTrue(table.deleted(id));
      table.reserve(name, id);
      assertFalse(table.deleted(id));
      table.clear();
      assertFalse(table.reserved(id));
    }
  }

  @Test
  public void ordinaryDiskAndMemoryCommitEmptyFiles() throws Exception {
    for (var format : StorageFormat.values()) {
      assertEmptyFileCommits(DatabaseType.DISK, format);
    }
    assertEmptyFileCommits(DatabaseType.MEMORY, StorageFormat.productionDefault());
  }

  /** Map-backed reopen distinguishes a live alias, an explicit drop, and a missing backing file. */
  @Test
  public void ordinaryOpenSeparatesLiveAndNegativeMapEvidence() throws Exception {
    for (var format : StorageFormat.values()) {
      var root = folder.newFolder().toPath();
      java.nio.file.Path missingPath;
      int liveId;
      int droppedId;
      int missingId;
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
        try (
            var selection = StorageBirthTestSupport.selectBirthFormat(manager, "mapping", format)) {
          manager.create("mapping", DatabaseType.DISK, "admin", "admin", "admin");
        }
        try (var session = manager.open("mapping", "admin", "admin")) {
          var cache = (WOWCache) session.getStorage().getWriteCache();
          long live = cache.addFile("alias.pcl");
          long dropped = cache.addFile("dropped.pcl");
          long missing = cache.addFile("missing.pcl");
          liveId = cache.internalFileId(live);
          droppedId = cache.internalFileId(dropped);
          missingId = cache.internalFileId(missing);
          missingPath = cache.getRootDirectory().resolve(cache.nativeFileNameById(missing));
          cache.deleteFile(dropped);
          assertTrue(Files.exists(missingPath));
        }
      }
      Files.delete(missingPath);

      try (var manager = (YouTrackDBImpl) YourTracks.instance(root);
          var session = manager.open("mapping", "admin", "admin")) {
        var storage = session.getStorage();
        assertEquals(format, storage.getStorageFormat());
        var cache = (WOWCache) storage.getWriteCache();
        assertEquals(Integer.valueOf(liveId), cache.registeredFileId("alias.pcl"));
        assertTrue(cache.exists(cache.externalFileId(liveId)));
        assertEquals(Integer.valueOf(-droppedId), cache.registeredFileId("dropped.pcl"));
        assertEquals(Integer.valueOf(-missingId), cache.registeredFileId("missing.pcl"));
        assertFalse(cache.exists(cache.externalFileId(droppedId)));
        assertFalse(cache.exists(cache.externalFileId(missingId)));
        assertFalse(Files.exists(missingPath));
      }
    }
  }

  @Test
  public void layout29CommitPropagatesRegistryFailureButKeepsFileRegistered() throws Exception {
    assertOrdinaryRegistryFailure(StorageFormat.LAYOUT_29);
  }

  @Test
  public void layout30CommitPropagatesRegistryFailureButKeepsFileRegistered() throws Exception {
    assertOrdinaryRegistryFailure(StorageFormat.LAYOUT_30);
  }

  private void assertOrdinaryRegistryFailure(StorageFormat format) throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      try (var selection = StorageBirthTestSupport.selectBirthFormat(manager, "registry", format)) {
        manager.create("registry", DatabaseType.DISK, "admin", "admin", "admin");
      }
      try (var session = manager.open("registry", "admin", "admin")) {
        var storage = session.getStorage();
        assertEquals(format, storage.getStorageFormat());
        var cache = (WOWCache) storage.getWriteCache();
        var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9068);
        var name = format == StorageFormat.LAYOUT_30 ? PageFileNames.layout28(identity)
            : "registry-fault.pcl";
        var primary = cache.getRootDirectory().resolve("non_durable_files.cm");
        var shadow = cache.getRootDirectory().resolve("non_durable_files_shadow.cm");
        var lockField = AbstractStorage.class.getDeclaredField("stateLock");
        lockField.setAccessible(true);
        var lock = (ScalableRWLock) lockField.get(storage);

        // Run the real manager and disk-cache apply path, but keep the failed commit's in-progress
        // entry out of the live storage's checkpoint table so the disposable database can close.
        var operations = new AtomicOperationsManager(storage, new AtomicOperationsTable(100, 0));
        var bookedId = new AtomicLong();
        lock.exclusiveLock();
        try {
          // Block the primary open without modifying a registry copy or touching another file.
          Files.createDirectory(primary);
          try {
            var failure = assertThrows(IOException.class,
                () -> operations.executeInsideAtomicOperation(op -> {
                  long id = format == StorageFormat.LAYOUT_30
                      ? op.addFile(name, identity.internalId(), true, false)
                      : op.addFile(name, true);
                  bookedId.set(id);
                  var page = op.allocatePageForWrite(id, 0);
                  try {
                    new PaginatedCollectionStateV2(page).setFileSize(42);
                  } finally {
                    op.releasePageFromWrite(page);
                  }
                  assertFalse(cache.exists(name));
                }));
            assertTrue(failure.toString(), failure.getMessage().contains(primary.toString()));
            long id = bookedId.get();
            assertTrue(cache.exists(id));
            assertEquals(id, cache.fileIdByName(name));
            assertTrue(cache.isNonDurable(id));
            assertTrue(Files.size(shadow) > 0);
            // File creation preceded the registry save, but the page did not reach cache apply.
            assertEquals(0, cache.getFilledUpTo(id));
            assertEquals(0,
                Files.size(cache.getRootDirectory().resolve(cache.nativeFileNameById(id))));
          } finally {
            Files.delete(primary);
          }
        } finally {
          lock.exclusiveUnlock();
        }
      }
    }
  }

  private void assertEmptyFileCommits(DatabaseType engine, StorageFormat format) throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toString())) {
      if (engine == DatabaseType.DISK) {
        try (
            var selection = StorageBirthTestSupport.selectBirthFormat(manager, "logical", format)) {
          manager.create("logical", engine, "admin", "adminpwd", "admin");
        }
      } else {
        manager.create("logical", engine, "admin", "adminpwd", "admin");
      }
      try (var session = (DatabaseSessionEmbedded) manager.open("logical", "admin", "adminpwd")) {
        var storage = session.getStorage();
        var cache = storage.getWriteCache();
        var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9000);
        String name = format == StorageFormat.LAYOUT_30 ? PageFileNames.layout28(identity)
            : "empty.pcl";
        var lockField = AbstractStorage.class.getDeclaredField("stateLock");
        lockField.setAccessible(true);
        var lock = (ScalableRWLock) lockField.get(storage);
        long id;
        lock.exclusiveLock();
        try {
          id = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
              op -> format == StorageFormat.LAYOUT_30
                  ? op.addFile(name, identity.internalId(), false, false)
                  : op.addFile(name, false));
        } finally {
          lock.exclusiveUnlock();
        }
        assertTrue(cache.exists(name));
        assertEquals(cache.internalFileId(id), cache.internalFileId(cache.fileIdByName(name)));
        assertEquals(0, cache.getFilledUpTo(id));
        if (cache instanceof WOWCache disk) {
          assertEquals(format, storage.getStorageFormat());
          assertEquals(0, Files.size(disk.getRootDirectory().resolve(disk.nativeFileNameById(id))));
        }
        storage.synch();
      }
    }
  }
}
