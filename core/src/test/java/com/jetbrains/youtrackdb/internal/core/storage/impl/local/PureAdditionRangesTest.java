package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.util.RawPairObjectInteger;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PureAdditionRangesTest {

  private static final GlobalConfiguration OPTION =
      GlobalConfiguration.STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS;
  private static final RID VERTEX = RID.of(20, 7);

  @Rule
  public TemporaryFolder directory = new TemporaryFolder();

  @Test
  public void successPublishesBeforeUnlockAndRollbackKeepsTheEarlierRange() throws IOException {
    try (var db = openManager()) {
      var storage = create(db, "vertices", DatabaseType.MEMORY);
      var ranges = storage.getPureAdditionRanges();
      assertNotNull(ranges);
      var lock = mock(StorageComponent.class);
      when(lock.getLockName()).thenReturn("vertices");
      when(lock.isExclusiveOwner()).thenReturn(true);
      doAnswer(invocation -> {
        assertEquals(1, ranges.get(VERTEX).start());
        return null;
      }).when(lock).unlockExclusive();

      var manager = storage.getAtomicOperationsManager();
      long first = manager.calculateInsideAtomicOperation(operation -> {
        manager.acquireExclusiveLockTillOperationComplete(operation, lock);
        storage.stagePureAddition(operation, VERTEX, 1, operation.getCommitTs());
        assertNull(ranges.get(VERTEX));
        return operation.getCommitTs();
      });
      verify(lock).unlockExclusive();
      var original = ranges.get(VERTEX);
      assertEquals(new PureAdditionRanges.Range(1, first), original);

      manager.executeInsideAtomicOperation(operation -> {
        storage.stagePureAddition(operation, VERTEX, first, operation.getCommitTs());
        operation.rollbackInProgress();
      });
      assertSame(original, ranges.get(VERTEX));

      long second = add(storage, first);
      assertEquals(new PureAdditionRanges.Range(1, second), ranges.get(VERTEX));
      ranges.discardIfStale(VERTEX, second);
      assertEquals(second, ranges.get(VERTEX).end());

      var failing = spy(manager.startAtomicOperation());
      manager.startToApplyOperations(failing);
      storage.stagePureAddition(failing, VERTEX, second, failing.getCommitTs());
      doThrow(new IOException("commit fault")).when(failing).commitChanges(anyLong(), any());
      assertThrows(IOException.class, () -> manager.endAtomicOperation(failing, null));
      verify(failing).commitChanges(anyLong(), any());
      assertEquals(second, ranges.get(VERTEX).end());
    }
  }

  @Test
  public void sweepKeepsRangesForUnregisteredAndOlderSnapshotsThenDropsThem() throws IOException {
    try (var db = openManager()) {
      var storage = create(db, "retention", DatabaseType.MEMORY);
      var ranges = storage.getPureAdditionRanges();
      var sweeps = new AtomicInteger();
      storage.afterStorageSnapshotForTesting = () -> {
        try {
          add(storage, 1);
        } catch (IOException e) {
          throw new AssertionError(e);
        }
        storage.cleanupPureAdditionRanges();
        assertNotNull(ranges.get(VERTEX));
        sweeps.incrementAndGet();
      };
      storage.startStorageTx().deactivate();
      storage.resetTsMin();
      assertEquals(1, sweeps.get());

      storage.afterStorageSnapshotForTesting = () -> {
        storage.cleanupPureAdditionRanges();
        assertNull(ranges.get(VERTEX));
        sweeps.incrementAndGet();
      };
      storage.startStorageTx().deactivate();
      storage.resetTsMin();
      assertEquals(2, sweeps.get());
    }
  }

  @Test
  public void registeredReaderKeepsAnInvisibleRangeUntilItEnds() throws IOException {
    try (var db = openManager()) {
      var storage = create(db, "registered", DatabaseType.MEMORY);
      var ranges = storage.getPureAdditionRanges();
      var reader = storage.startStorageTx();
      var snapshot = reader.getAtomicOperationsSnapshot();
      reader.deactivate();
      try {
        long end = add(storage, 1);
        assertFalse(snapshot.isEntryVisible(end));
        var range = ranges.get(VERTEX);
        assertNotNull(range);
        storage.cleanupPureAdditionRanges();
        assertSame(range, ranges.get(VERTEX));
      } finally {
        storage.resetTsMin();
      }
      storage.cleanupPureAdditionRanges();
      assertNull(ranges.get(VERTEX));
    }
  }

  @Test
  public void oneSweepRemovesAnEntireEligiblePrefixLargerThan64EntriesInOneShard() {
    var ranges = new PureAdditionRanges();
    var rids = IntStream.range(0, 4096)
        .mapToObj(position -> RID.of(20, position))
        .filter(rid -> (rid.hashCode() & 15) == (VERTEX.hashCode() & 15))
        .limit(128).toList();
    assertEquals(128, rids.size());
    for (var rid : rids) {
      ranges.publish(new PureAdditionRanges.Addition(rid, 1, 10));
    }
    ranges.evictBefore(11);
    assertTrue(ranges.isEmpty());
  }

  @Test
  public void earlierPublicationWithHigherEndPinsLaterPublicationInTheSamePartition() {
    var ranges = new PureAdditionRanges();
    var other = IntStream.range(8, 4096)
        .mapToObj(position -> RID.of(20, position))
        .filter(rid -> (rid.hashCode() & 15) == (VERTEX.hashCode() & 15))
        .findFirst().orElseThrow();
    ranges.publish(new PureAdditionRanges.Addition(VERTEX, 1, 20));
    ranges.publish(new PureAdditionRanges.Addition(other, 1, 10));

    ranges.evictBefore(15);
    assertEquals(new PureAdditionRanges.Range(1, 20), ranges.get(VERTEX));
    assertEquals(new PureAdditionRanges.Range(1, 10), ranges.get(other));
    ranges.evictBefore(21);
    assertNull(ranges.get(VERTEX));
    assertNull(ranges.get(other));
  }

  @Test
  public void createAndReopenUseTheCurrentRequestOrEngineValueWithoutSavingTheOption()
      throws Exception {
    try (var db = openManager()) {
      var engine = engine(db);
      var shared = engine.getConfiguration().getConfiguration();
      var count = GlobalConfiguration.CLASS_COLLECTIONS_COUNT;
      shared.setValue(count, 3);
      for (boolean enabled : new boolean[] {true, false}) {
        shared.setValue(OPTION, !enabled);
        var name = "request" + enabled;
        db.create(name, DatabaseType.DISK, option(enabled), "testUser", "adminpwd", "admin");
        var storage = engine.getStorage(name);
        assertEquals(enabled, storage.getPureAdditionRanges() != null);
        assertFalse(storedConfigurationEntries(storage).containsKey(OPTION.getKey()));
        engine.forceDatabaseClose(name);

        try (var session = engine.openNoAuthorization(name)) {
          storage = engine.getStorage(name);
          assertEquals(!enabled, storage.getPureAdditionRanges() != null);
          var stored = storedConfigurationEntries(storage);
          assertFalse(stored.containsKey(OPTION.getKey()));
          assertEquals("3", stored.get(count.getKey()));
        }
        engine.forceDatabaseClose(name);
        try (var session = db.open(name, "testUser", "adminpwd", option(enabled))) {
          assertEquals(enabled, engine.getStorage(name).getPureAdditionRanges() != null);
        }
        assertEquals(!enabled, shared.getValueAsBoolean(OPTION));
        assertEquals(3, shared.getValueAsInteger(count));
      }
    }
  }

  @Test
  public void physicalReopenWithoutRequestOrEngineValueUsesTheCurrentGlobalValue()
      throws IOException {
    assertEquals(Boolean.TRUE, OPTION.getDefValue());
    var previousValue = OPTION.getValue();
    var previouslyChanged = OPTION.isChanged();
    try (var db = openManagerWithoutOption()) {
      var engine = engine(db);
      OPTION.setValue(false);
      db.create("fallback", DatabaseType.DISK);
      assertNull(engine.getStorage("fallback").getPureAdditionRanges());
      for (boolean enabled : new boolean[] {false, true, false, true}) {
        engine.forceDatabaseClose("fallback");
        OPTION.setValue(enabled);
        try (var session = engine.openNoAuthorization("fallback")) {
          assertEquals(enabled, engine.getStorage("fallback").getPureAdditionRanges() != null);
        }
      }
    } finally {
      if (previouslyChanged) {
        OPTION.setValue(previousValue);
      } else {
        OPTION.resetToDefault();
      }
      assertEquals(previousValue, OPTION.getValue());
      assertEquals(previouslyChanged, OPTION.isChanged());
    }
  }

  @Test
  public void oppositeRequestsStayLocalInBothOpenOrdersAndContextChangesWaitForReopen()
      throws IOException {
    try (var db = openManager()) {
      var engine = engine(db);
      for (var name : new String[] {"enabled", "disabled"}) {
        db.create(name, DatabaseType.DISK, "testUser", "adminpwd", "admin");
        engine.forceDatabaseClose(name);
      }

      var shared = engine.getConfiguration().getConfiguration();
      for (boolean enabledFirst : new boolean[] {true, false}) {
        shared.setValue(OPTION, enabledFirst);
        var first = enabledFirst ? "enabled" : "disabled";
        var second = enabledFirst ? "disabled" : "enabled";
        try (var firstSession = db.open(first, "testUser", "adminpwd", option(enabledFirst))) {
          var firstStorage = engine.getStorage(first);
          var firstRanges = firstStorage.getPureAdditionRanges();
          assertEquals(enabledFirst, firstRanges != null);
          try (var secondSession = db.open(second, "testUser", "adminpwd", option(!enabledFirst))) {
            var on = engine.getStorage("enabled");
            var off = engine.getStorage("disabled");
            assertSame(firstRanges, firstStorage.getPureAdditionRanges());
            assertNotNull(on.getPureAdditionRanges());
            assertNull(off.getPureAdditionRanges());
            assertEquals(enabledFirst, shared.getValueAsBoolean(OPTION));

            on.getContextConfiguration().setValue(OPTION, false);
            off.getContextConfiguration().setValue(OPTION, true);
            assertEquals(add(on, 1), on.getPureAdditionRanges().get(VERTEX).end());
            add(off, 1);
            assertNull(off.getPureAdditionRanges());
            assertEquals(enabledFirst, shared.getValueAsBoolean(OPTION));
          }
        }
        var oldRanges = engine.getStorage("enabled").getPureAdditionRanges();
        engine.forceDatabaseClose(first);
        engine.forceDatabaseClose(second);
        assertNull(oldRanges.get(VERTEX));
      }
    }
  }

  @Test
  public void physicalOpenIgnoresLegacyOptionInTheStoredConfiguration() throws Exception {
    try (var db = openManager()) {
      var engine = engine(db);
      var shared = engine.getConfiguration().getConfiguration();
      shared.setValue(OPTION, true);
      var storage = create(db, "legacy", DatabaseType.DISK);
      var configuration = spy((CollectionBasedStorageConfiguration) storage.configuration);
      var storeProperty = CollectionBasedStorageConfiguration.class.getDeclaredMethod(
          "storeProperty", AtomicOperation.class, String.class, byte[].class, int.class);
      storeProperty.setAccessible(true);
      var legacyKey = OPTION.getKey().getBytes(StandardCharsets.UTF_16);
      var legacyValue = "false".getBytes(StandardCharsets.UTF_16);
      var payload = ByteBuffer.allocate(14 + legacyKey.length + legacyValue.length)
          .order(ByteOrder.nativeOrder())
          .putInt(1)
          .put((byte) 1).putInt(legacyKey.length).put(legacyKey)
          .put((byte) 1).putInt(legacyValue.length).put(legacyValue).array();
      // Install a legacy property after the normal writer runs and before shutdown commits.
      doAnswer(call -> {
        call.callRealMethod();
        storeProperty.invoke(configuration, call.getArgument(0), "configuration", payload, 0);
        return null;
      }).when(configuration).close(any());
      storage.configuration = configuration;
      storage.shutdown();
      verify(configuration).close(any());

      // Open directly with the shared context, as bulk startup does.
      storage.open(shared);
      assertEquals("false", storedConfigurationEntries(storage).get(OPTION.getKey()));
      assertNotNull(storage.getPureAdditionRanges());
      assertTrue(shared.getValueAsBoolean(OPTION));

      storage.shutdown();
      storage.open(shared);
      assertFalse(storedConfigurationEntries(storage).containsKey(OPTION.getKey()));
    }
  }

  @Test
  public void inPlaceRestoreClearsThePreviousImagesRangesAndKeepsTheOpenTimeOption()
      throws IOException {
    try (var db = openManager()) {
      db.create("source", DatabaseType.DISK, option(false));
      var source = engine(db).getStorage("source");
      assertNull(source.getPureAdditionRanges());
      var target = create(db, "target", DatabaseType.DISK);
      var backup = directory.newFolder("backup").toPath();
      source.fullBackup(backup);
      var ranges = target.getPureAdditionRanges();
      add(target, 1);
      assertNotNull(ranges.get(VERTEX));
      target.getContextConfiguration().setValue(OPTION, false);
      target.restoreFromBackup(backup, null);
      assertNotNull(target.getPureAdditionRanges());
      assertNull(ranges.get(VERTEX));
      assertNull(target.getPureAdditionRanges().get(VERTEX));
    }
  }

  @Test
  public void bothOptionValuesRegisterTheOrdinaryMinimumEvenPastTheSampledTimestamp()
      throws IOException {
    try (var db = openManager()) {
      var config = engine(db).getConfiguration().getConfiguration();
      for (boolean enabled : new boolean[] {true, false}) {
        config.setValue(OPTION, enabled);
        var storage = spy(create(db, "snapshot" + enabled, DatabaseType.MEMORY));
        var op = spy(storage.getAtomicOperationsManager().startAtomicOperation());
        doReturn(new AtomicOperationsSnapshot(102, 102, new LongOpenHashSet(), 100))
            .when(op).getAtomicOperationsSnapshot();
        storage.atomicOperationsManager = mock(AtomicOperationsManager.class);
        when(storage.atomicOperationsManager.startAtomicOperation()).thenReturn(op);
        storage.startStorageTx().deactivate();
        verify(op, atLeastOnce()).getAtomicOperationsSnapshot();
        assertEquals(102, storage.tsMinThreadLocal.get().tsMin);
        storage.resetTsMin();
      }
    }
  }

  @Test
  public void evictionAndStaleDiscardKeepAReplacementPublishedAfterInspection() {
    for (boolean sweep : new boolean[] {true, false}) {
      var ranges = spy(new PureAdditionRanges());
      ranges.publish(new PureAdditionRanges.Addition(VERTEX, 1, 10));
      doAnswer(call -> {
        ranges.publish(new PureAdditionRanges.Addition(VERTEX, 10, 12));
        return call.callRealMethod();
      }).when(ranges).removeIfSame(any(), any());

      if (sweep) {
        ranges.evictBefore(11);
      } else {
        ranges.discardIfStale(VERTEX, 11);
      }
      verify(ranges).removeIfSame(any(), any());
      assertEquals(12, ranges.get(VERTEX).end());
    }
  }

  @Test
  public void staleDiscardRemovesTheInspectedRangeWhenItHasNotChanged() {
    var ranges = new PureAdditionRanges();
    ranges.publish(new PureAdditionRanges.Addition(VERTEX, 1, 10));
    ranges.discardIfStale(VERTEX, 11);
    assertNull(ranges.get(VERTEX));
  }

  @Test
  public void freshRestoreUsesTheTargetOptionAndImportsNoSourceRange() throws IOException {
    try (var db = openManager()) {
      var source = create(db, "source", DatabaseType.DISK);
      long end = add(source, 1);
      var backup = directory.newFolder("enabledBackup").toPath();
      source.fullBackup(backup);
      var engine = engine(db);
      engine.getConfiguration().getConfiguration().setValue(OPTION, false);
      db.restore("freshTarget", backup.toString());
      assertNull(engine.getStorage("freshTarget").getPureAdditionRanges());
      assertEquals(end, source.getPureAdditionRanges().get(VERTEX).end());
    }
  }

  private static Map<String, String> storedConfigurationEntries(AbstractStorage storage)
      throws Exception {
    var readProperty = CollectionBasedStorageConfiguration.class.getDeclaredMethod(
        "readProperty", String.class, AtomicOperation.class);
    readProperty.setAccessible(true);
    var bytes = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
      try {
        var property = (RawPairObjectInteger<?>) readProperty.invoke(
            storage.configuration, "configuration", op);
        return property == null ? null : (byte[]) property.first;
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    });
    if (bytes == null) {
      return Map.of();
    }

    var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
    var count = buffer.getInt();
    var entries = new HashMap<String, String>();
    for (int i = 0; i < count; i++) {
      entries.put(readStoredString(buffer), readStoredString(buffer));
    }
    assertFalse("The stored entry count must account for every byte", buffer.hasRemaining());
    return entries;
  }

  private static String readStoredString(ByteBuffer buffer) {
    if (buffer.get() == 0) {
      return null;
    }
    var bytes = new byte[buffer.getInt()];
    buffer.get(bytes);
    return new String(bytes, StandardCharsets.UTF_16);
  }

  @Test
  public void ordinaryVertexWriteLeavesTheProofUntouchedAndTheNextAdditionStartsOver()
      throws IOException {
    try (var db = openManager()) {
      var storage = create(db, "vertices", DatabaseType.MEMORY);
      try (var session = engine(db).openNoAuthorization("vertices")) {
        session.begin();
        var vertex = (VertexEntityImpl) session.newVertex();
        session.commit();
        var rid = vertex.getIdentity();
        var ranges = storage.getPureAdditionRanges();
        ranges.publish(new PureAdditionRanges.Addition(rid, vertex.getVersion() - 1,
            vertex.getVersion()));
        var original = ranges.get(rid);

        session.begin();
        var loaded = (VertexEntityImpl) session.load(rid);
        loaded.setProperty("label", "changed");
        session.commit();
        assertSame(original, ranges.get(rid));

        long version = loaded.getVersion();
        assertTrue(version > original.end());
        long end = add(storage, rid, version);
        assertEquals(new PureAdditionRanges.Range(version, end), ranges.get(rid));
      }
    }
  }

  @Test
  public void publisherFaultDropsPartialProofsAndStillRunsBothPostCommitHooks() throws Exception {
    try (var db = openManager()) {
      var storage = spy(create(db, "publishFault", DatabaseType.DISK));
      var ranges = spy(storage.getPureAdditionRanges());
      doReturn(ranges).when(storage).getPureAdditionRanges();
      var table = spy(new AtomicOperationsTable(
          Integer.MAX_VALUE, storage.getIdGen().getLastId() + 1));
      var manager = new AtomicOperationsManager(storage, table);
      var snapshot = manager.captureSnapshot();
      var op = manager.startAtomicOperation();
      assertEquals(snapshot, op.getAtomicOperationsSnapshot());
      manager.startToApplyOperations(op);
      assertThrows(NullPointerException.class, () -> op.stagePureAddition(null));
      var other = RID.of(21, 7);
      long ts = op.getCommitTs();
      storage.stagePureAddition(op, VERTEX, 1, ts);
      storage.stagePureAddition(op, other, 1, ts);
      doThrow(new IllegalStateException("publisher fault")).when(ranges)
          .publish(new PureAdditionRanges.Addition(other, 1, ts));
      op.getOrCreateIndexCountDeltas();
      op.getOrCreateHistogramDeltas();
      doNothing().when(storage).persistIndexCountDeltas(op);
      doNothing().when(storage).applyIndexCountDeltas(op);
      doNothing().when(storage).applyHistogramDeltas(op);
      manager.endAtomicOperation(op, null);
      verify(table).commitOperation(ts);
      verify(ranges).publish(new PureAdditionRanges.Addition(VERTEX, 1, ts));
      verify(ranges).publish(new PureAdditionRanges.Addition(other, 1, ts));
      assertNull(ranges.get(VERTEX));
      assertNull(ranges.get(other));
      verify(storage).applyIndexCountDeltas(op);
      verify(storage).applyHistogramDeltas(op);
    }
  }

  private YouTrackDBImpl openManager() throws IOException {
    var db = openManagerWithoutOption();
    engine(db).getConfiguration().getConfiguration().setValue(OPTION, true);
    return db;
  }

  private YouTrackDBImpl openManagerWithoutOption() throws IOException {
    var db = (YouTrackDBImpl) YourTracks.instance(directory.newFolder("databases").toPath());
    engine(db).getConfiguration().getConfiguration().setValue(
        GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL, Integer.MAX_VALUE);
    return db;
  }

  private static YouTrackDBInternalEmbedded engine(YouTrackDBImpl db) {
    return (YouTrackDBInternalEmbedded) db.internal;
  }

  private static YouTrackDBConfig option(boolean enabled) {
    return YouTrackDBConfig.builder().addGlobalConfigurationParameter(OPTION, enabled).build();
  }

  private static AbstractStorage create(YouTrackDBImpl db, String name, DatabaseType type) {
    db.create(name, type);
    return engine(db).getStorage(name);
  }

  private static long add(AbstractStorage storage, long replaced) throws IOException {
    return add(storage, VERTEX, replaced);
  }

  private static long add(AbstractStorage storage, RID rid, long replaced) throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(operation -> {
      storage.stagePureAddition(operation, rid, replaced, operation.getCommitTs());
      return operation.getCommitTs();
    });
  }
}
