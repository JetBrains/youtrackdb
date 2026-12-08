package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
