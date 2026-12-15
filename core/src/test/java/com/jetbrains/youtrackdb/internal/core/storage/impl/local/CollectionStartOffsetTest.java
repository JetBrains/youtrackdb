package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.exception.ConcurrentModificationException;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.core.config.StoragePaginatedCollectionConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.CommandInterruptedException;
import com.jetbrains.youtrackdb.internal.core.exception.ConfigurationException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.ValidationException;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.storage.PhysicalPosition;
import com.jetbrains.youtrackdb.internal.core.storage.RawBuffer;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection.ATTRIBUTES;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class CollectionStartOffsetTest {

  private static final long OFFSET = 1L << 33;
  private static final String DB = "offsets";
  private static final byte[] RECORD = {1, 3, 5};
  private static final byte TYPE = 'b';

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

  @Test
  public void diskDropPersistsTheNextPositionForTheReusedSlotAcrossReopen() throws Exception {
    var root = folder.newFolder().toPath();
    AbstractStorage before;
    RecordId old;
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
      create(manager, DatabaseType.DISK);
      try (var session = open(manager)) {
        before = session.getStorage();
        int id = session.addCollection("original");
        old = createRecord(before, id);
        assertTrue(before.dropCollection(session, id));
      }
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root); var session = open(manager)) {
      var storage = session.getStorage();
      assertNotSame(before, storage);
      assertEquals(old.getCollectionPosition() + 1, global(storage));
      int id = session.addCollection("replacement");
      assertEquals(old.getCollectionId(), id);
      assertOffset(old.getCollectionPosition() + 1, collection(storage, id));
      assertEquals(new RecordId(id, old.getCollectionPosition() + 1), createRecord(storage, id));
    }
  }

  @Test
  public void memoryDropsCountTheLastDeletedEntryAndACollectionWithOnlyAReservation()
      throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        int id = session.addCollection("deleted");
        var deleted = createRecord(storage, id);
        mutate(storage, op -> storage.deleteRecordInsideAtomicOperation(op, deleted, -1));
        assertTrue(storage.dropCollection(session, id));
        int reused = session.addCollection("reserved");
        assertEquals(id, reused);
        var reserved = collection(storage, reused);
        assertOffset(deleted.getCollectionPosition() + 1, reserved);
        long reservedPosition = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
            op -> reserved.allocatePosition(TYPE, op).collectionPosition);
        assertEquals(deleted.getCollectionPosition() + 1, reservedPosition);
        assertTrue(storage.dropCollection(session, reused));
        assertEquals(reservedPosition + 1, global(storage));
        int replacement = session.addCollection("replacement");
        assertEquals(reused, replacement);
        assertOffset(reservedPosition + 1, collection(storage, replacement));
        assertEquals(new RecordId(replacement, reservedPosition + 1),
            createRecord(storage, replacement));
      }
    }
  }

  @Test
  public void emptyDropDoesNotWriteAGlobalProperty() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        int id = session.addCollection("empty");
        assertTrue(storage.dropCollection(session, id));
        assertEquals(0, global(storage));
        // A stored zero and a missing key both read as zero through the public accessor.
        var contains = CollectionBasedStorageConfiguration.class.getDeclaredMethod(
            "containsProperty", String.class, AtomicOperation.class);
        contains.setAccessible(true);
        try {
          var present = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
            try {
              return (boolean) contains.invoke(storage.configuration, "global_position_offset", op);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
          assertFalse(present);
        } finally {
          contains.setAccessible(false);
        }
      }
    }
  }

  @Test
  public void emptyDropAtThePositiveGlobalOffsetDoesNotRewriteTheProperty() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        raise(storage, OFFSET, false);
        int id = session.addCollection("empty");
        assertOffset(OFFSET, collection(storage, id));
        var before = globalPropertyRecord(storage);
        assertTrue(storage.dropCollection(session, id));
        assertEquals(OFFSET, global(storage));
        // The value alone cannot distinguish a no-op from a write of the same bytes.
        assertEquals(before.version(), globalPropertyRecord(storage).version());
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static RawBuffer globalPropertyRecord(AbstractStorage storage) throws Exception {
    var config = (CollectionBasedStorageConfiguration) storage.configuration;
    var treeField = CollectionBasedStorageConfiguration.class.getDeclaredField("btree");
    treeField.setAccessible(true);
    var tree = (BTree<String>) treeField.get(config);
    var collectionField = CollectionBasedStorageConfiguration.class.getDeclaredField("collection");
    collectionField.setAccessible(true);
    var configurationRecords = (PaginatedCollectionV2) collectionField.get(config);
    storage.stateLock.readLock().lock();
    try {
      return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
        var reference = tree.get("global_position_offset", op);
        return configurationRecords.readCurrentRecord(reference.getCollectionPosition(), op);
      });
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  @Test
  public void staleOperationsDoNotChangeRecordsInTheReusedCollection() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        int id = session.addCollection("original");
        var earlier = createRecord(storage, id);
        var stale = createRecord(storage, id);
        assertTrue(storage.dropCollection(session, id));
        assertEquals(id, createClass(session, "Replacement"));
        assertOffset(stale.getCollectionPosition() + 1, collection(storage, id));
        var first = createRecord(storage, id);
        var second = createRecord(storage, id);
        assertEquals(new RecordId(id, stale.getCollectionPosition() + 1), first);

        session.executeInTx(tx -> {
          var op = session.getActiveTransaction().getAtomicOperation();
          assertThrows(RecordNotFoundException.class, () -> storage.readRecord(stale, op));
          assertFalse(storage.recordExists(session, stale, op));
          var from = new PhysicalPosition(stale.getCollectionPosition());
          var forward = storage.higherPhysicalPositions(session, id, from, 10);
          assertEquals(2, forward.length);
          assertEquals(first.getCollectionPosition(), forward[0].collectionPosition);
          assertEquals(second.getCollectionPosition(), forward[1].collectionPosition);
          // The earlier position still needs clamping after the scan advances past it.
          var earlierFrom = new PhysicalPosition(earlier.getCollectionPosition());
          assertTrue(earlierFrom.collectionPosition + 1 < first.getCollectionPosition());
          var clamped = storage.higherPhysicalPositions(session, id, earlierFrom, 10);
          assertEquals(2, clamped.length);
          assertEquals(first.getCollectionPosition(), clamped[0].collectionPosition);
          assertEquals(second.getCollectionPosition(), clamped[1].collectionPosition);
          assertEquals(0, storage.lowerPhysicalPositions(session, id, from, 10).length);
        });
        var before = readRecord(storage, first);
        assertThrows(ConcurrentModificationException.class,
            () -> mutate(storage, op -> storage.updateRecordInsideAtomicOperation(op, stale,
                new byte[] {9}, before.version(), TYPE)));
        mutate(storage, op -> storage.deleteRecordInsideAtomicOperation(op, stale, -1));

        session.begin();
        try {
          var record = session.newEntity("Replacement");
          ((ChangeableRecordId) record.getIdentity())
              .setCollectionPosition(stale.getCollectionPosition());
          assertThrows(RecordNotFoundException.class,
              () -> storage.commitPreAllocated(session.getActiveTransaction()));
        } finally {
          session.rollback();
        }
        assertEquals(before.version(), readRecord(storage, first).version());
        assertArrayEquals(RECORD, readRecord(storage, first).buffer());
        assertArrayEquals(RECORD, readRecord(storage, second).buffer());
        assertEquals(second.getCollectionPosition() + 1,
            createRecord(storage, id).getCollectionPosition());
      }
    }
  }

  @Test
  public void schemaDropRollbackRestoresTheOriginalObjectAndOffset() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.DISK);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        raise(storage, OFFSET, false);
        int id = createClass(session, "Original");
        var original = collection(storage, id);
        assertOffset(OFFSET, original);
        var old = createRecord(storage, id);
        var observed = new AtomicLong(-1);
        storage.setCommitWindowTestHook(() -> {
          observed.set(collection(storage, id).generateCollectionConfig().getStartOffset());
          throw new CommandInterruptedException(DB, "roll back reconciled drop");
        });
        try {
          assertThrows(CommandInterruptedException.class,
              () -> replaceClasses(session, "Original"));
        } finally {
          storage.setCommitWindowTestHook(null);
        }
        assertEquals(OFFSET, global(storage));
        assertSame(original, collection(storage, id));
        assertOffset(OFFSET, original);
        assertArrayEquals(RECORD, readRecord(storage, old).buffer());
        assertEquals(OFFSET + 1, observed.get());
      }
    }
  }

  @Test
  public void schemaReplacementTakesTheMaximumOfTheTwoDropFrontiersAndTheCurrentOffset()
      throws Exception {
    assertSchemaReplacementPreservesMaximum(true);
  }

  @Test
  public void schemaReplacementRaisesAgainWhenTheHigherFrontierIsDroppedSecond()
      throws Exception {
    assertSchemaReplacementPreservesMaximum(false);
  }

  private void assertSchemaReplacementPreservesMaximum(boolean higherFirst) throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        int first = createClass(session, "First");
        int second = createClass(session, "Second");
        // Reconciliation uses this set's iteration order, not the order of dropClass calls.
        var ids = session.getSharedContext().getSchema().getRealCollectionIds().iterator();
        int firstDropped;
        do {
          firstDropped = ids.nextInt();
        } while (firstDropped != first && firstDropped != second);
        int secondDropped = firstDropped == first ? second : first;
        int higher = higherFirst ? firstDropped : secondDropped;
        createRecord(storage, first);
        createRecord(storage, second);
        createRecord(storage, higher);
        int older = session.addCollection("older");
        replaceClasses(session, "First", "Second");
        int replaced = session.getMetadata().getSchema().getClass("Replacement")
            .getCollectionIds()[0];
        assertEquals(first, replaced);
        assertEquals(2, global(storage));
        assertOffset(2, collection(storage, replaced));
        assertEquals(new RecordId(first, 2), createRecord(storage, replaced));
        assertEquals(0, collection(storage, older).generateCollectionConfig().getStartOffset());

        // Both of these collections predate the next raise and have lower frontiers.
        createClass(session, "Third");
        createClass(session, "Fourth");
        int high = session.addCollection("high");
        createRecord(storage, high);
        createRecord(storage, high);
        assertTrue(storage.dropCollection(session, high));
        session.begin();
        session.getMetadata().getSchema().dropClass("Third");
        session.getMetadata().getSchema().dropClass("Fourth");
        session.commit();
        assertEquals(4, global(storage));
        assertOffset(4, collection(storage, session.addCollection("next")));
      }
    }
  }

  @Test
  public void olderSchemaTransactionCannotLowerTheNewerCommittedOffset() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var reader = open(manager)) {
        var storage = reader.getStorage();
        raise(storage, OFFSET, false);
        int lower = createClass(reader, "LowerFrontier");
        var lowerName = collection(storage, lower).getName();
        assertEquals(lower, storage.getCollectionIdByName(lowerName));
        assertEquals(OFFSET, createRecord(storage, lower).getCollectionPosition());
        int higher = reader.addCollection("higherfrontier");
        createRecord(storage, higher);
        assertEquals(OFFSET + 1, createRecord(storage, higher).getCollectionPosition());
        assertEquals(OFFSET, global(storage));

        reader.begin();
        try (var writer = open(manager)) {
          assertTrue(writer.getStorage().dropCollection(writer, higher));
          assertEquals(OFFSET + 2, global(writer.getStorage()));
        } finally {
          reader.activateOnCurrentThread();
        }
        reader.getMetadata().getSchema().dropClass("LowerFrontier");
        reader.commit();
        assertEquals(-1, storage.getCollectionIdByName(lowerName));
        assertEquals(OFFSET + 2, global(storage));
        int next = reader.addCollection("next");
        assertOffset(OFFSET + 2, collection(storage, next));
        assertEquals(new RecordId(next, OFFSET + 2), createRecord(storage, next));
      }
    }
  }

  @Test
  public void exhaustedPositionRangeSurvivesReopenDropAndAnotherReopen() throws Exception {
    var root = folder.newFolder().toPath();
    RecordId last;
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
      create(manager, DatabaseType.DISK);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        int usable = createClass(session, "Usable");
        raise(storage, Long.MAX_VALUE - 1, false);
        int id = createClass(session, "Last");
        assertOffset(Long.MAX_VALUE - 1, collection(storage, id));
        last = new RecordId(session.computeInTx(tx -> tx.newEntity("Last").getIdentity()));
        assertEquals(new RecordId(id, Long.MAX_VALUE - 1), last);
        assertExhausted(session, "Last");
        assertEquals(new RecordId(usable, 0),
            session.computeInTx(tx -> tx.newEntity("Usable").getIdentity()));
      }
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root); var session = open(manager)) {
      var storage = session.getStorage();
      assertOffset(Long.MAX_VALUE - 1, collection(storage, last.getCollectionId()));
      session.executeInTx(tx -> tx.delete(tx.loadEntity(last)));
      session.getMetadata().getSchema().dropClass("Last");
      assertEquals(Long.MAX_VALUE, global(storage));
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root); var session = open(manager)) {
      var storage = session.getStorage();
      assertEquals(Long.MAX_VALUE, global(storage));
      int id = createClass(session, "Exhausted");
      assertEquals(last.getCollectionId(), id);
      assertOffset(Long.MAX_VALUE, collection(storage, id));
      assertExhausted(session, "Exhausted");
      session.executeInTx(tx -> tx.newEntity("Usable"));
    }
  }

  @Test
  public void dropNotifiesOnlyAfterUnregisteringTheCollection() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        var id = session.addCollection("dropped");
        createRecord(storage, id);
        var config = (CollectionBasedStorageConfiguration) storage.configuration;
        var slots = runtimeSlots(storage);
        var calls = new AtomicInteger();
        config.setConfigurationUpdateListener(update -> {
          assertNull(slots.get(id));
          assertEquals(-1, storage.getCollectionIdByName("dropped"));
          calls.incrementAndGet();
        });
        try {
          assertTrue(storage.dropCollection(session, id));
          assertEquals(1, calls.get());
          assertEquals(1, global(storage));
        } finally {
          config.setConfigurationUpdateListener(null);
        }
      }
    }
  }

  @Test
  public void failedFrontierReadLeavesTheCollectionAndOffsetUntouched() throws Exception {
    assertFailedFrontierReadLeavesCollectionIntact(
        new ConfigurationException("injected frontier read failure"));
  }

  @Test
  public void frontierReadIOExceptionLeavesTheCollectionAndOffsetUntouched() throws Exception {
    assertFailedFrontierReadLeavesCollectionIntact(
        new IOException("injected frontier I/O failure"));
  }

  private void assertFailedFrontierReadLeavesCollectionIntact(Exception failure) throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        raise(storage, OFFSET, false);
        var id = session.addCollection("kept");
        var rid = createRecord(storage, id);
        var original = collection(storage, id);
        var collectionSpy = spy(original);
        var slots = runtimeSlots(storage);
        var names = runtimeNames(storage);
        var error = storageError(storage);
        var priorError = error.get();
        doThrow(failure).when(collectionSpy).getNextPosition(any());
        slots.set(id, collectionSpy);
        names.put(original.getName(), collectionSpy);
        try {
          if (failure instanceof IOException) {
            var thrown = assertThrows(StorageException.class,
                () -> storage.dropCollection(session, id));
            assertSame(failure, unwrapStorageException(thrown));
            assertTrue(storage.isInError());
          } else {
            assertSame(failure, assertThrows(ConfigurationException.class,
                () -> storage.dropCollection(session, id)));
          }
          assertSame(collectionSpy, slots.get(id));
          assertSame(collectionSpy, names.get(original.getName()));
        } finally {
          slots.set(id, original);
          names.put(original.getName(), original);
          // Restore the write guard after the injected I/O failure.
          error.set(priorError);
        }
        assertSame(original, collection(storage, id));
        assertDropLeftCollectionIntact(session, rid, OFFSET);
      }
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void failedOffsetWriteRollsBackTheDropAndPreservesCachedConfiguration() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      create(manager, DatabaseType.MEMORY);
      try (var session = open(manager)) {
        var storage = session.getStorage();
        var id = session.addCollection("kept");
        var rid = createRecord(storage, id);
        var original = collection(storage, id);
        var config = (CollectionBasedStorageConfiguration) storage.configuration;
        var version = config.getVersion(null);
        var treeField = CollectionBasedStorageConfiguration.class.getDeclaredField("btree");
        treeField.setAccessible(true);
        var tree = (BTree<String>) treeField.get(config);
        var treeSpy = spy(tree);
        var failure = new IOException("injected offset index write failure");
        doAnswer(call -> {
          // Stage both the new record and its index entry before failing the drop.
          call.callRealMethod();
          throw failure;
        }).when(treeSpy).put(any(), eq("global_position_offset"), any());
        var error = storageError(storage);
        treeField.set(config, treeSpy);
        try {
          var thrown =
              assertThrows(StorageException.class, () -> storage.dropCollection(session, id));
          assertEquals(version, config.getVersion(null));
          assertTrue(storage.isInError());
          assertSame(failure, unwrapStorageException(thrown));
        } finally {
          treeField.set(config, tree);
          // Release the read-only state raised for the injected I/O error so a new write can
          // exercise the same eager configuration cache without reopening the storage.
          error.set(null);
        }
        assertSame(original, collection(storage, id));
        assertDropLeftCollectionIntact(session, rid, 0);
      }
    }
  }

  private static Throwable unwrapStorageException(Throwable cause) {
    while (cause instanceof StorageException) {
      cause = cause.getCause();
    }
    return cause;
  }

  @SuppressWarnings("unchecked")
  private static AtomicReference<Throwable> storageError(AbstractStorage storage)
      throws Exception {
    var field = AbstractStorage.class.getDeclaredField("error");
    field.setAccessible(true);
    return (AtomicReference<Throwable>) field.get(storage);
  }

  private static void assertDropLeftCollectionIntact(
      DatabaseSessionEmbedded session, RecordId rid, long expectedOffset) throws IOException {
    var storage = session.getStorage();
    assertEquals(expectedOffset, global(storage));
    assertEquals(rid.getCollectionId(), storage.getCollectionIdByName("kept"));
    assertArrayEquals(RECORD, readRecord(storage, rid).buffer());
    var later = collection(storage, session.addCollection("later"));
    assertEquals(expectedOffset, later.generateCollectionConfig().getStartOffset());
  }

  @SuppressWarnings("unchecked")
  private static List<StorageCollection> runtimeSlots(AbstractStorage storage) throws Exception {
    var field = AbstractStorage.class.getDeclaredField("collections");
    field.setAccessible(true);
    return (List<StorageCollection>) field.get(storage);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, StorageCollection> runtimeNames(AbstractStorage storage)
      throws Exception {
    var field = AbstractStorage.class.getDeclaredField("collectionMap");
    field.setAccessible(true);
    return (Map<String, StorageCollection>) field.get(storage);
  }

  private static void assertExhausted(DatabaseSessionEmbedded session, String className) {
    var storage = session.getStorage();
    var id = session.getMetadata().getSchema().getClass(className).getCollectionIds()[0];
    var failure = assertThrows(ValidationException.class,
        () -> session.executeInTx(tx -> tx.newEntity(className)));
    assertTrue(failure.getMessage(),
        failure.getMessage().contains(collection(storage, id).getName()));
    assertFalse(storage.isInError());
  }

  private static int createClass(DatabaseSessionEmbedded session, String name) {
    return session.getMetadata().getSchema().createClass(name, 1).getCollectionIds()[0];
  }

  private static void replaceClasses(DatabaseSessionEmbedded session, String... names) {
    session.begin();
    var schema = session.getMetadata().getSchema();
    for (var name : names) {
      schema.dropClass(name);
    }
    schema.createClass("Replacement", 1);
    session.commit();
  }

  private static RecordId createRecord(AbstractStorage storage, int id) throws IOException {
    var rid = new ChangeableRecordId(id, -1);
    mutate(storage, op -> storage.createRecordInsideAtomicOperation(op, rid, RECORD, TYPE));
    return new RecordId(rid);
  }

  private static void mutate(AbstractStorage storage, TxConsumer action) throws IOException {
    storage.stateLock.readLock().lock();
    try {
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(action);
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  private static RawBuffer readRecord(AbstractStorage storage, RecordId rid) throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
        op -> storage.readRecord(rid, op).toRawBuffer());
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
