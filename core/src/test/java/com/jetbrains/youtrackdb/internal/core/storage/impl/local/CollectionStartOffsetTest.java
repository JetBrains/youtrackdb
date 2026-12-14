package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.config.StoragePaginatedCollectionConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection.ATTRIBUTES;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import java.io.IOException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class CollectionStartOffsetTest {

  private static final long OFFSET = 1L << 33;
  private static final String DB = "offsets";
  private static final byte[] RECORD = {1, 3, 5};

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  @Test
  public void diskReopenRebuildsBothEntryShapesAndPreservesRenamedRecords() throws Exception {
    for (var format : new StorageFormat[] {StorageFormat.LAYOUT_29, StorageFormat.LAYOUT_31}) {
      var root = folder.newFolder().toPath();
      PaginatedCollectionV2 before;
      int untouchedId;
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
        try (var ignored = StorageBirthTestSupport.selectBirthFormat(manager, DB, format)) {
          create(manager, DatabaseType.DISK);
        }
        try (var session = open(manager)) {
          var storage = session.getStorage();
          untouchedId = session.addCollection("zerobase");
          raise(storage, OFFSET, false);
          var id = session.addCollection("original");
          before = collection(storage, id);
          assertOffset(OFFSET, before);
          assertEquals(OFFSET, insert(storage, before));
          storage.setCollectionAttribute(id, ATTRIBUTES.NAME, "renamed");
          // Keep the stored collection offset distinct from the global value on reopen.
          raise(storage, OFFSET + 1, false);
        }
      }

      PaginatedCollectionV2 afterRename;
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root); var session = open(manager)) {
        var storage = session.getStorage();
        afterRename = assertReopenedCollection(storage, before, untouchedId);
        assertNull(afterRename.generateCollectionConfig().conflictStrategy);
        storage.setCollectionAttribute(afterRename.getId(), ATTRIBUTES.CONFLICTSTRATEGY, "version");
      }

      try (var manager = (YouTrackDBImpl) YourTracks.instance(root); var session = open(manager)) {
        var reopened = assertReopenedCollection(session.getStorage(), afterRename, untouchedId);
        assertEquals("version", reopened.generateCollectionConfig().conflictStrategy);
      }
    }
  }

  private static PaginatedCollectionV2 assertReopenedCollection(
      AbstractStorage storage, PaginatedCollectionV2 before, int untouchedId) throws IOException {
    assertEquals(OFFSET + 1, global(storage));
    assertEquals(0, collection(storage, untouchedId).generateCollectionConfig().getStartOffset());
    assertEquals(before.getId(), storage.getCollectionIdByName("renamed"));
    var reopened = collection(storage, before.getId());
    assertNotSame(before, reopened);
    assertEquals("renamed", reopened.getName());
    assertOffset(OFFSET, reopened);
    storage.getAtomicOperationsManager()
        .executeInsideAtomicOperation(op -> assertArrayEquals(RECORD,
            reopened.readRecord(OFFSET, op).toRawBuffer().buffer()));
    return reopened;
  }

  @Test
  public void memoryCollectionsShareOneRaiseAndKeepTheirBaseAcrossLaterRaises() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        raise(storage, OFFSET, false);
        var first = collection(storage, session.addCollection("first"));
        var second = collection(storage, session.addCollection("second"));
        assertOffset(OFFSET, first);
        assertOffset(OFFSET, second);
        raise(storage, OFFSET + 1, false);
        assertEquals(OFFSET + 1, global(storage));
        assertOffset(OFFSET, first);
        assertOffset(OFFSET, second);
        assertEquals(OFFSET, insert(storage, first));
        assertEquals(OFFSET, insert(storage, second));
        var entry = first.generateCollectionConfig();
        var replacement = new StoragePaginatedCollectionConfiguration(entry.id(), entry.name(),
            null, true, 0, 0, null, null, null, null, entry.getBinaryVersion(),
            entry.getComponentId(), OFFSET + 1);
        assertThrows(StorageException.class, () -> first.configure(storage, replacement));
        assertOffset(OFFSET, first);
      }
    }
  }

  @Test
  public void rolledBackAndLowerRaisesDoNotChangeTheNextCollectionBase() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        raise(storage, OFFSET, false);
        raise(storage, OFFSET + 1, true);
        assertEquals(OFFSET, global(storage));
        var afterRollback = collection(storage, session.addCollection("afterrollback"));
        assertOffset(OFFSET, afterRollback);
        raise(storage, OFFSET - 1, false);
        assertEquals(OFFSET, global(storage));
        assertOffset(OFFSET, collection(storage, session.addCollection("afterlowerraise")));
      }
    }
  }

  @Test
  public void olderSchemaTransactionCreatesAtTheNewerCommittedOffset() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var reader = open(manager)) {
        var storage = reader.getStorage();
        raise(storage, OFFSET - 1, false);
        reader.begin();
        try (var writer = open(manager)) {
          raise(writer.getStorage(), OFFSET, false);
        } finally {
          reader.activateOnCurrentThread();
        }
        reader.getMetadata().getSchema().createClass("NewerOffset");
        reader.commit();
        var id = reader.getMetadata().getSchema().getClass("NewerOffset").getCollectionIds()[0];
        var created = collection(storage, id);
        assertOffset(OFFSET, created);
        assertEquals(OFFSET, insert(storage, created));
      }
    }
  }

  private static void create(YouTrackDBImpl manager, DatabaseType type) {
    manager.create(DB, type, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
  }

  private static DatabaseSessionEmbedded open(YouTrackDBImpl manager) {
    return (DatabaseSessionEmbedded) manager.open(DB, "admin", DbTestBase.ADMIN_PASSWORD);
  }

  private static PaginatedCollectionV2 collection(AbstractStorage storage, int id) {
    return (PaginatedCollectionV2) storage.getCollectionInstances().stream()
        .filter(collection -> collection.getId() == id).findFirst().orElseThrow();
  }

  private static void assertOffset(long expected, PaginatedCollectionV2 collection) {
    var offset = collection.generateCollectionConfig().getStartOffset();
    assertTrue(offset > 0);
    assertEquals(expected, offset);
  }

  private static long insert(AbstractStorage storage, PaginatedCollectionV2 collection)
      throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
        op -> collection.createRecord(RECORD, (byte) 'b', null, op).collectionPosition);
  }

  private static long global(AbstractStorage storage) throws IOException {
    storage.stateLock.readLock().lock();
    try {
      return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
          op -> ((CollectionBasedStorageConfiguration) storage.configuration)
              .getGlobalPositionOffset(op));
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  private static void raise(AbstractStorage storage, long candidate, boolean rollback)
      throws IOException {
    storage.stateLock.writeLock().lock();
    try {
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        var config = (CollectionBasedStorageConfiguration) storage.configuration;
        config.raiseGlobalPositionOffset(op, candidate);
        if (rollback) {
          assertEquals(candidate, config.getGlobalPositionOffset(op));
          op.rollbackInProgress();
        }
      });
    } finally {
      storage.stateLock.writeLock().unlock();
    }
  }
}
