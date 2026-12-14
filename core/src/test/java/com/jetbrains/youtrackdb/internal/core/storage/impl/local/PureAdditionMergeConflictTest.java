package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.ConcurrentModificationException;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.TimeRate;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.exception.ValidationException;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.RecordSerializerBinaryV1;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.LinkBagUpdateSerializationOperation;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.AbsoluteChange;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PureAdditionMergeConflictTest {

  private static final String DATABASE = "vertices";
  private static final String SMALL_EDGE = "SmallEdge";
  private static final String MAIN_BAG = "out_";
  private static final String SMALL_BAG = "out_SmallEdge";

  @Rule
  public TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl manager;
  private YouTrackDBInternalEmbedded engine;
  private DatabaseSessionEmbedded session;
  private RID hub;
  private RID target;
  private RID removedEdge;
  private State expected;
  private Set<RID> seedEdges;
  private final Set<RID> incoming = new HashSet<>();

  private record State(Set<RID> large, Set<RID> small, String label, boolean smallEmbedded) {

    State withEdge(RID edge, boolean smallBag) {
      var entries = new HashSet<>(smallBag ? small : large);
      entries.add(edge);
      return smallBag ? new State(large, entries, label, entries.size() < 3)
          : new State(entries, small, label, smallEmbedded);
    }
  }

  private enum OtherWrite {
    DELETE, PROPERTY, REMOVE_EDGE, SMALL_ADDITION, CONVERT_BAG
  }

  @Before
  public void setup() throws IOException {
    manager = (YouTrackDBImpl) YourTracks.instance(directory.newFolder().toPath());
    engine = (YouTrackDBInternalEmbedded) manager.internal;
    var config = engine.getConfiguration().getConfiguration();
    config.setValue(GlobalConfiguration.STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS, true);
    config.setValue(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL, Integer.MAX_VALUE);
    config.setValue(GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD, 3);
    config.setValue(GlobalConfiguration.LINK_COLLECTION_BTREE_TO_EMBEDDED_THRESHOLD, -1);
    manager.create(DATABASE, DatabaseType.MEMORY);
    session = open();
  }

  @After
  public void close() {
    if (session != null) {
      session.activateOnCurrentThread();
      session.close();
    }
    manager.close();
  }

  private DatabaseSessionEmbedded open() {
    return engine.openNoAuthorization(DATABASE);
  }

  private void seed(int smallEdges, Integer maximum) {
    seedWithMaximum(smallEdges, maximum == null ? null : maximum.toString());
  }

  private void seedWithMaximum(int smallEdges, String maximum) {
    session.createEdgeClass(SMALL_EDGE);
    if (maximum != null) {
      session.getSchema().getClass("V").createProperty(MAIN_BAG, PropertyType.LINKBAG)
          .setMax(maximum);
    }
    session.begin();
    var source = (VertexEntityImpl) session.newVertex();
    var destination = session.newVertex();
    source.setProperty("binary", new byte[] {1});
    source.setProperty("label", "initial");
    var large = new ArrayList<RID>();
    var small = new ArrayList<RID>();
    for (int i = 0; i < 3; i++) {
      removedEdge = source.addEdge(destination).getIdentity();
      large.add(removedEdge);
    }
    for (int i = 0; i < smallEdges; i++) {
      small.add(source.addEdge(destination, SMALL_EDGE).getIdentity());
    }
    session.commit();
    hub = source.getIdentity();
    target = destination.getIdentity();
    expected = new State(Set.copyOf(large), Set.copyOf(small), "initial", true);
    var initialEdges = new HashSet<>(large);
    initialEdges.addAll(small);
    seedEdges = Set.copyOf(initialEdges);
    assertStored(source.getVersionNoLoad(), expected);
  }

  private VertexEntityImpl vertex(DatabaseSessionEmbedded db) {
    return db.load(hub);
  }

  private PureAdditionRanges ranges() {
    return session.getStorage().getPureAdditionRanges();
  }

  private static RID add(DatabaseSessionEmbedded db, VertexEntityImpl vertex, boolean small) {
    var to = db.newVertex();
    return (small ? vertex.addEdge(to, SMALL_EDGE) : vertex.addEdge(to)).getIdentity();
  }

  private RID apply(DatabaseSessionEmbedded db, VertexEntityImpl vertex, OtherWrite write) {
    return switch (write) {
      case DELETE -> {
        vertex.delete();
        yield null;
      }
      case PROPERTY -> {
        vertex.setProperty("label", "updated");
        yield null;
      }
      case REMOVE_EDGE -> {
        db.load(removedEdge).delete();
        yield null;
      }
      case SMALL_ADDITION, CONVERT_BAG -> add(db, vertex, true);
    };
  }

  private State after(OtherWrite write, RID created) {
    return switch (write) {
      case DELETE -> null;
      case PROPERTY -> new State(expected.large(), expected.small(), "updated", true);
      case REMOVE_EDGE -> {
        var entries = new HashSet<>(expected.large());
        assertTrue(entries.remove(removedEdge));
        yield new State(entries, expected.small(), expected.label(), true);
      }
      case SMALL_ADDITION, CONVERT_BAG -> expected.withEdge(created, true);
    };
  }

  private long addWinningEdge() {
    try (var winner = open()) {
      winner.begin();
      var vertex = vertex(winner);
      var id = add(winner, vertex, false);
      winner.commit();
      expected = expected.withEdge(id, false);
      return vertex.getVersionNoLoad();
    }
  }

  private long commitOther(OtherWrite write) {
    try (var winner = open()) {
      winner.begin();
      var vertex = vertex(winner);
      var created = apply(winner, vertex, write);
      winner.commit();
      expected = after(write, created);
      return write == OtherWrite.DELETE ? -1 : vertex.getVersionNoLoad();
    }
  }

  private void assertConflict(DatabaseSessionEmbedded db, long read, long current) {
    db.activateOnCurrentThread();
    var conflict = assertThrows(ConcurrentModificationException.class, db::commit);
    assertEquals(hub, conflict.getRid());
    assertEquals(read, conflict.getEnhancedRecordVersion());
    assertEquals(current, conflict.getEnhancedDatabaseVersion());
  }

  private void assertStored(long version, State state) {
    assertStored(version, state, state.large().size());
  }

  private void assertStored(long version, State state, int largeSize) {
    try (var reader = open()) {
      reader.begin();
      var stored = vertex(reader);
      assertEquals(version, stored.getVersion());
      assertEquals(state.label(), stored.<String>getProperty("label"));
      assertArrayEquals(new byte[] {1}, stored.getProperty("binary"));
      assertBag(stored, MAIN_BAG, state.large(), false, largeSize);
      assertBag(stored, SMALL_BAG, state.small(), state.smallEmbedded(), state.small().size());
      var edges = new HashSet<>(state.large());
      edges.addAll(state.small());
      edges.addAll(incoming);
      assertBag(stored, "in_", incoming, false, incoming.size());
      assertEquals(edges, queryRids(reader, "select from E"));
      // The fixture uses two vertices. Every edge added after seeding uses a new target.
      long extraTargets = edges.stream().filter(edge -> !seedEdges.contains(edge)).count();
      var vertices = queryRids(reader, "select from V");
      assertTrue(vertices.containsAll(Set.of(hub, target)));
      assertEquals(2 + extraTargets, vertices.size());
      reader.commit();
    } finally {
      session.activateOnCurrentThread();
    }
  }

  private static void assertBag(VertexEntityImpl vertex, String field, Set<RID> expected,
      boolean embedded, int storedSize) {
    var bag = (LinkBag) vertex.getPropertyInternal(field);
    if (bag == null && expected.isEmpty()) {
      return;
    }
    assertEquals(field, storedSize, bag.size());
    assertEquals(field, embedded, bag.isEmbedded());
    var actual = new ArrayList<RID>();
    for (var rid : bag) {
      actual.add(rid.primaryRid());
    }
    assertEquals(field, expected.size(), actual.size());
    assertEquals(field, expected, new HashSet<>(actual));
  }

  private static Set<RID> queryRids(DatabaseSessionEmbedded reader, String query) {
    try (var rows = reader.query(query)) {
      var actual = new HashSet<RID>();
      while (rows.hasNext()) {
        assertTrue(actual.add(rows.next().asEntity().getIdentity()));
      }
      return actual;
    }
  }

  private void otherWins(OtherWrite write, boolean priorRange, int smallEdges) {
    seed(smallEdges, null);
    // The read transaction in each history stays open across the winning commits.
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    add(session, stale, false);
    PureAdditionRanges.Range oldRange = null;
    if (priorRange) {
      oldRange = new PureAdditionRanges.Range(read, addWinningEdge());
      assertEquals(oldRange, ranges().get(hub));
    }
    long current = commitOther(write);
    assertEquals(oldRange, ranges().get(hub));
    assertConflict(session, read, current);
    assertNull(ranges().get(hub));
    assertStored(current, expected);
  }

  @Test
  public void staleAdditionCannotRecreateADeletedVertex() {
    seed(1, null);
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    add(session, stale, false);
    assertEquals(-1, commitOther(OtherWrite.DELETE));
    assertNull(ranges().get(hub));

    assertConflict(session, read, -1);
    assertNull(ranges().get(hub));
    try (var reader = open()) {
      reader.begin();
      assertThrows(RecordNotFoundException.class, () -> vertex(reader));
      assertEquals(Set.of(target), queryRids(reader, "select from V"));
      // Check for newly persisted edges without requiring a particular deletion of seed edges.
      assertTrue(seedEdges.containsAll(queryRids(reader, "select from E")));
      reader.commit();
    }
  }

  @Test
  public void staleAdditionCannotMergeWithoutARange() {
    otherWins(OtherWrite.PROPERTY, false, 1);
  }

  @Test
  public void staleAdditionRejectsTheOldRangeAfterAPropertyUpdate() {
    otherWins(OtherWrite.PROPERTY, true, 1);
  }

  @Test
  public void staleAdditionRejectsTheOldRangeAfterAnEdgeRemoval() {
    otherWins(OtherWrite.REMOVE_EDGE, true, 1);
  }

  @Test
  public void staleAdditionRejectsTheOldRangeAfterASmallBagAddition() {
    otherWins(OtherWrite.SMALL_ADDITION, true, 1);
  }

  @Test
  public void staleAdditionRejectsTheOldRangeAfterAnotherBagConverts() {
    otherWins(OtherWrite.CONVERT_BAG, true, 2);
  }

  private void additionWins(OtherWrite write) {
    seed(1, null);
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    apply(session, stale, write);
    long current = addWinningEdge();
    var range = new PureAdditionRanges.Range(read, current);
    assertEquals(range, ranges().get(hub));
    assertConflict(session, read, current);
    assertEquals(range, ranges().get(hub));
    assertStored(current, expected);
  }

  @Test
  public void staleDeletionCannotDeleteAVertexWithANewEdge() {
    additionWins(OtherWrite.DELETE);
  }

  @Test
  public void stalePropertyUpdateCannotOverwriteAVertexWithANewEdge() {
    additionWins(OtherWrite.PROPERTY);
  }

  @Test
  public void staleRemovalCannotChangeAVertexWithANewEdge() {
    additionWins(OtherWrite.REMOVE_EDGE);
  }

  @Test
  public void staleSmallBagAdditionCannotChangeAVertexWithANewEdge() {
    additionWins(OtherWrite.SMALL_ADDITION);
  }

  @Test
  public void staleAdditionCannotMergeAcrossAChangeBeforeTheRangeStart() {
    seed(1, null);
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    add(session, stale, false);
    long start = commitOther(OtherWrite.PROPERTY);
    long current = addWinningEdge();
    assertTrue(start > read);
    var range = new PureAdditionRanges.Range(start, current);
    assertEquals(range, ranges().get(hub));
    assertConflict(session, read, current);
    assertEquals(range, ranges().get(hub));
    assertStored(current, expected);
  }

  @Test
  public void staleAdditionWithAnUntrackedBinaryEditCannotMerge() {
    seed(1, null);
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    ((byte[]) stale.getPropertyInternal("binary"))[0] = 2;
    assertFalse(stale.isDirty());
    add(session, stale, false);
    long current = addWinningEdge();
    var range = new PureAdditionRanges.Range(read, current);
    assertEquals(range, ranges().get(hub));
    assertConflict(session, read, current);
    assertEquals(range, ranges().get(hub));
    assertStored(current, expected);
  }

  @Test
  public void staleAdditionWithDeferredIncomingRemovalConflictsAndCountsOnce() throws Exception {
    seed(1, null);
    session.begin();
    var source = session.<VertexEntityImpl>load(target);
    var created = new ArrayList<RID>();
    for (int i = 0; i < 3; i++) {
      created.add(source.addEdge(vertex(session)).getIdentity());
    }
    session.commit();
    incoming.addAll(created);
    var seeds = new HashSet<>(seedEdges);
    seeds.addAll(incoming);
    seedEdges = Set.copyOf(seeds);
    var meter = countConflicts();
    assertDeferredOperationConflicts(true);
    verify(meter, times(1)).record();
  }

  @Test
  public void staleAdditionWithUnknownDeferredOperationConflicts() {
    seed(1, null);
    assertDeferredOperationConflicts(false);
  }

  private void assertDeferredOperationConflicts(boolean remove) {
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    var failedEdge = add(session, stale, false);
    long current = addWinningEdge();
    var range = new PureAdditionRanges.Range(read, current);
    assertEquals(range, ranges().get(hub));
    session.activateOnCurrentThread();
    var queue = session.getActiveTransaction().getRecordSerializationContext();
    if (remove) {
      var pointer = ((LinkBag) stale.getPropertyInternal("in_")).getPointer();
      var alias = new LinkBagPointer(pointer.fileId() ^ (1L << 32), pointer.linkBagId());
      var key = incoming.iterator().next();
      queue.push(new LinkBagUpdateSerializationOperation(
          Stream.of(new RawPair<>(key, new AbsoluteChange(0, target))), alias, 1, session));
    } else {
      queue.push((operation, storage) -> {
      });
    }
    assertConflict(session, read, current);
    assertEquals(range, ranges().get(hub));
    assertStored(current, expected);
    try (var reader = open()) {
      reader.begin();
      assertThrows(RecordNotFoundException.class, () -> reader.load(failedEdge));
      reader.commit();
    }
  }

  private TimeRate countConflicts() throws ReflectiveOperationException {
    var collection = session.getStorage().getCollectionInstances().stream()
        .filter(item -> item.getId() == hub.getCollectionId()).findFirst().orElseThrow();
    var meters = collection.meters();
    var counter = mock(TimeRate.class);
    var field = PaginatedCollectionV2.class.getDeclaredField("meters");
    field.setAccessible(true);
    field.set(collection, new StorageCollection.Meters(
        meters.create(), meters.read(), meters.update(), meters.delete(), counter));
    return counter;
  }

  @Test
  public void successfulMergeDoesNotCountAsAConflictAndOrdinaryConflictCountsOnce()
      throws Exception {
    seed(1, null);
    var meter = countConflicts();
    var version = assertStaleAdditionMergesAfter(1);
    verify(meter, times(0)).record();
    session.begin();
    var stale = vertex(session);
    stale.setProperty("label", "stale");
    var current = addWinningEdge();
    assertConflict(session, version, current);
    verify(meter, times(1)).record();
  }

  @Test
  public void staleAdditionWithEmptySchemaMaximumMerges() {
    seedWithMaximum(1, "");
    assertStaleAdditionMergesAfter(1);
  }

  @Test
  public void staleAdditionMergesAfterSixteenInterveningAdditions() {
    seed(1, null);
    assertStaleAdditionMergesAfter(16);
  }

  private long assertStaleAdditionMergesAfter(int additions) {
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    var merged = add(session, stale, false);
    long current = read;
    for (int i = 0; i < additions; i++) {
      current = addWinningEdge();
    }
    assertEquals(new PureAdditionRanges.Range(read, current), ranges().get(hub));
    session.activateOnCurrentThread();
    session.commit();
    long version = storedVersion(merged);
    assertTrue(version > current);
    assertEquals(new PureAdditionRanges.Range(read, version), ranges().get(hub));
    expected = expected.withEdge(merged, false);
    assertStored(version, expected);
    return version;
  }

  @Test
  public void staleAdditionReachingTheSchemaMaximumMerges() {
    seed(1, 5);
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    var merged = add(session, stale, false);
    long current = addWinningEdge();
    assertEquals(new PureAdditionRanges.Range(read, current), ranges().get(hub));
    session.activateOnCurrentThread();
    session.commit();
    long version = storedVersion(merged);
    assertTrue(version > current);
    assertEquals(new PureAdditionRanges.Range(read, version), ranges().get(hub));
    assertStored(version, expected.withEdge(merged, false));
  }

  @Test
  public void staleAdditionExceedingTheSchemaMaximumConflictsAndRetryFailsValidation() {
    seed(1, 4);
    session.begin();
    var stale = vertex(session);
    long read = stale.getVersion();
    add(session, stale, false);
    long current = addWinningEdge();
    var range = new PureAdditionRanges.Range(read, current);
    assertEquals(range, ranges().get(hub));
    assertConflict(session, read, current);
    assertEquals(range, ranges().get(hub));
    assertStored(current, expected);

    session.begin();
    add(session, vertex(session), false);
    var invalid = assertThrows(ValidationException.class, session::commit);
    assertTrue(invalid.getMessage(), invalid.getMessage().contains(MAIN_BAG));
    assertEquals(range, ranges().get(hub));
    assertStored(current, expected);
  }

  private long storedVersion(RID rid) {
    try (var reader = open()) {
      reader.begin();
      long version = reader.load(rid).getVersion();
      reader.commit();
      return version;
    } finally {
      session.activateOnCurrentThread();
    }
  }

  private long seedNearBagCapacity() throws IOException {
    seed(1, null);
    var storage = session.getStorage();
    var rid = (RecordIdInternal) hub;
    session.begin();
    var raw = storage.readRecord(rid, session.getEffectiveReadAtomicOperation()).toRawBuffer();
    var fields = RecordSerializerBinaryV1.readFieldSlices(
        session.getMetadata().getImmutableSchemaSnapshot(), raw.buffer());
    // Only the encoded size is artificial. The pointer, tree and both transactions are real.
    var bytes = RecordSerializerBinaryV1.rewriteBagSizes(raw.buffer(), fields,
        Map.of(MAIN_BAG, Integer.MAX_VALUE - 2));
    session.commit();
    storage.stateLock.readLock().lock();
    try {
      return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
          op -> storage.updateRecordInsideAtomicOperation(
              op, rid, bytes, raw.version(), raw.recordType()));
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  private void assertCapacity(boolean overLimit) throws IOException {
    long read = seedNearBagCapacity();
    session.begin();
    var stale = vertex(session);
    assertEquals(read, stale.getVersion());
    var merged = add(session, stale, false);
    if (overLimit) {
      // Keep the prepared transaction at a valid size. Its combined size is one too large.
      add(session, stale, false);
    }
    long current = addWinningEdge();
    var range = new PureAdditionRanges.Range(read, current);
    assertEquals(range, ranges().get(hub));
    assertStored(current, expected, Integer.MAX_VALUE - 1);

    if (overLimit) {
      assertConflict(session, read, current);
      assertEquals(range, ranges().get(hub));
      assertStored(current, expected, Integer.MAX_VALUE - 1);
    } else {
      session.commit();
      long version = storedVersion(merged);
      assertTrue(version > current);
      assertEquals(new PureAdditionRanges.Range(read, version), ranges().get(hub));
      assertStored(version, expected.withEdge(merged, false), Integer.MAX_VALUE);
    }
  }

  @Test
  public void staleAdditionReachingTheLargestEncodedBagSizeMerges() throws IOException {
    assertCapacity(false);
  }

  @Test
  public void staleAdditionExceedingTheLargestEncodedBagSizeConflicts() throws IOException {
    assertCapacity(true);
  }

  @Test
  public void lowerCommitTimestampCannotMergeAfterAHigherTimestampWins() throws Exception {
    seed(1, null);
    var storage = session.getStorage();
    var timestampTaken = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pausedTimestamp = new AtomicLong(-1);
    var readVersion = new AtomicLong(-1);
    var executor = Executors.newSingleThreadExecutor();
    try {
      var losingCommit = executor.submit(() -> {
        try (var loser = open()) {
          loser.begin();
          var stale = vertex(loser);
          readVersion.set(stale.getVersion());
          add(loser, stale, false);
          var worker = Thread.currentThread();
          storage.setAfterCommitTimestampTestHook(timestamp -> {
            if (Thread.currentThread() == worker) {
              pausedTimestamp.set(timestamp);
              timestampTaken.countDown();
              await(release);
            }
          });
          return assertThrows(ConcurrentModificationException.class, loser::commit);
        }
      });

      await(timestampTaken);
      long current = addWinningEdge();
      assertTrue(current > pausedTimestamp.get());
      var range = new PureAdditionRanges.Range(readVersion.get(), current);
      assertEquals(range, ranges().get(hub));
      assertStored(current, expected);
      release.countDown();
      var conflict = losingCommit.get(20, TimeUnit.SECONDS);
      assertEquals(hub, conflict.getRid());
      assertEquals(readVersion.get(), conflict.getEnhancedRecordVersion());
      assertEquals(current, conflict.getEnhancedDatabaseVersion());
      assertEquals(range, ranges().get(hub));
      assertStored(current, expected);
    } finally {
      release.countDown();
      executor.shutdownNow();
      try {
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS));
      } finally {
        storage.setAfterCommitTimestampTestHook(null);
      }
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue("Commit interleaving timed out", latch.await(20, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
