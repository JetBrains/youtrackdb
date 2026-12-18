package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionListener;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeIndexEngine;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE;
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.RecordSerializerBinaryV1;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.LinkBagUpdateSerializationOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationTestBridge;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.AbsoluteChange;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer;
import com.jetbrains.youtrackdb.internal.core.tx.Transaction;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PureAdditionCommitTest {

  @Rule
  public TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl manager;
  private YouTrackDBInternalEmbedded engine;
  private DatabaseSessionEmbedded session;
  private RID from;
  private RID to;
  private RID edge;

  @Before
  public void setup() throws IOException {
    manager = (YouTrackDBImpl) YourTracks.instance(directory.newFolder().toPath());
    engine = (YouTrackDBInternalEmbedded) manager.internal;
    engine.getConfiguration().getConfiguration().setValue(
        GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL, Integer.MAX_VALUE);
    engine.getConfiguration().getConfiguration().setValue(
        GlobalConfiguration.STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS, true);
  }

  @After
  public void close() {
    if (session != null) {
      session.activateOnCurrentThread();
      session.close();
    }
    manager.close();
  }

  private void seed(int threshold, int initialEdges) {
    seed(threshold, initialEdges, "V");
  }

  private void seed(int threshold, int initialEdges, String vertexClass) {
    seed("vertices", threshold, initialEdges, vertexClass);
  }

  private void seed(String database, int threshold, int initialEdges, String vertexClass) {
    engine.getConfiguration().getConfiguration().setValue(
        GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD, threshold);
    manager.create(database, DatabaseType.MEMORY,
        new LocalUserCredential("writer", "writerpwd", PredefinedLocalRole.WRITER));
    session = engine.openNoAuthorization(database);
    if (!"V".equals(vertexClass)) {
      session.createVertexClass(vertexClass);
    }
    session.begin();
    var source = (VertexEntityImpl) session.newVertex(vertexClass);
    var target = (VertexEntityImpl) session.newVertex(vertexClass);
    source.setProperty("binary", new byte[] {1});
    for (int i = 0; i < initialEdges; i++) {
      edge = source.addEdge(target).getIdentity();
    }
    session.commit();
    from = source.getIdentity();
    to = target.getIdentity();
  }

  private VertexEntityImpl load(RID rid) {
    return (VertexEntityImpl) session.load(rid);
  }

  private PureAdditionRanges ranges() {
    return session.getStorage().getPureAdditionRanges();
  }

  @Test
  public void recordsAndExtendsBothDirectionsWhenTheSizeVarintGrows() {
    seed(-1, 63);
    session.getLocalCache().clear();
    session.begin();
    var before = storedFieldSlices();
    var source = load(from);
    assertEquals(1, ((byte[]) source.getProperty("binary"))[0]);
    var target = load(to);
    long sourceStart = source.getVersion();
    long targetStart = target.getVersion();
    source.addEdge(target);
    session.commit();
    assertEquals(new PureAdditionRanges.Range(sourceStart, source.getVersion()),
        ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(targetStart, target.getVersion()), ranges().get(to));

    session.begin();
    source = load(from);
    target = load(to);
    var after = storedFieldSlices();
    assertEquals(before.get("out_").length() + 1, after.get("out_").length());
    assertEquals(before.get("binary").offset() + 1, after.get("binary").offset());
    assertEquals(64, ((LinkBag) source.getPropertyInternal("out_")).size());
    assertEquals(64, ((LinkBag) target.getPropertyInternal("in_")).size());
    source.addEdge(target);
    session.commit();
    assertEquals(new PureAdditionRanges.Range(sourceStart, source.getVersion()),
        ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(targetStart, target.getVersion()), ranges().get(to));
  }

  @Test
  public void doesNotRecordWhenLazyLoadingReordersUnchangedFields() {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    // These names share a hash bucket, so the order of loading them can change the header order.
    source.setProperty("Aa", "first");
    source.setProperty("BB", "second");
    session.commit();
    session.getLocalCache().clear();

    session.begin();
    source = load(from);
    assertEquals(List.of("Aa", "BB"), storedCollidingFieldOrder(source));
    assertEquals("second", source.getProperty("BB"));
    var target = load(to);
    long targetStart = target.getVersion();
    source.addEdge(target);
    session.commit();

    session.begin();
    source = load(from);
    assertEquals(List.of("BB", "Aa"), storedCollidingFieldOrder(source));
    assertEquals(2, ((LinkBag) source.getPropertyInternal("out_")).size());
    session.commit();

    assertEquals(new PureAdditionRanges.Range(targetStart, target.getVersion()), ranges().get(to));
    assertNull("A changed field order must not extend the source range", ranges().get(from));
  }

  private List<String> storedCollidingFieldOrder(VertexEntityImpl source) {
    return Arrays.stream(session.getSerializer().getFieldNames(session, source, storedSource()))
        .filter(name -> name.equals("Aa") || name.equals("BB"))
        .toList();
  }

  private Map<String, RecordSerializerBinaryV1.FieldSlice> storedFieldSlices() {
    return RecordSerializerBinaryV1.readFieldSlices(
        session.getMetadata().getImmutableSchemaSnapshot(), storedSource());
  }

  private byte[] storedSource() {
    return session.getStorage().readRecord((RecordIdInternal) from,
        session.getEffectiveReadAtomicOperation()).toRawBuffer().buffer();
  }

  @Test
  public void recordsOneRangeForAChangedIncomingAndOutgoingBagWithASelfLoop() {
    seed(-1, 1);
    session.begin();
    load(from).addEdge(load(from));
    session.commit();
    assertNull("The first self-loop creates an incoming bag", ranges().get(from));

    session.begin();
    var source = load(from);
    long start = source.getVersion();
    source.addEdge(source);
    session.commit();
    assertEquals(new PureAdditionRanges.Range(start, source.getVersion()), ranges().get(from));
    assertNull(ranges().get(to));
  }

  @Test
  public void doesNotRecordMissingSmallOrConvertedBags() {
    seed(3, 0);
    for (int i = 0; i < 3; i++) {
      session.begin();
      load(from).addEdge(load(to));
      session.commit();
      assertNull(ranges().get(from));
      assertNull(ranges().get(to));
    }
  }

  @Test
  public void doesNotRecordWhenAPropertyOrUntrackedBinaryValueChanges() {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    var target = load(to);
    ((byte[]) source.getPropertyInternal("binary"))[0] = 2;
    assertFalse(source.isDirty());
    target.setProperty("name", "changed");
    source.addEdge(target);
    session.commit();
    assertNull(ranges().get(from));
    assertNull(ranges().get(to));

    session.begin();
    source = load(from);
    target = load(to);
    assertEquals(2, ((byte[]) source.getPropertyInternal("binary"))[0]);
    long sourceStart = source.getVersion();
    long targetStart = target.getVersion();
    source.addEdge(target);
    session.commit();
    assertEquals(new PureAdditionRanges.Range(sourceStart, source.getVersion()),
        ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(targetStart, target.getVersion()), ranges().get(to));
  }

  @Test
  public void doesNotRecordAnAdditionThatReusesAnExistingEdgeOrContainsARemoval() {
    seed(-1, 2);
    session.begin();
    var source = load(from);
    var target = load(to);
    ((LinkBag) source.getPropertyInternal("out_")).add(edge, to);
    ((LinkBag) target.getPropertyInternal("in_")).remove(edge);
    source.addEdge(target);
    session.commit();
    assertNull(ranges().get(from));
    assertNull(ranges().get(to));
  }

  @Test
  public void doesNotRecordWhenAnAdditionInsertsAnExistingNonEdgeKey() {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    var target = load(to);
    var bag = (LinkBag) source.getPropertyInternal("out_");
    assertFalse(bag.contains(to));
    bag.add(to, to);
    long start = target.getVersion();
    source.addEdge(target);
    session.commit();

    assertNull(ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(start, target.getVersion()), ranges().get(to));
    session.begin();
    assertTrue(((LinkBag) load(from).getPropertyInternal("out_")).contains(to));
  }

  @Test
  public void doesNotRecordTheOwnerOfAChangedBackReferenceBag() {
    seed(-1, 1);
    session.begin();
    session.newEntity().setProperty("vertex", load(from));
    session.commit();

    session.begin();
    var source = load(from);
    var hidden = EntityImpl.getOppositeLinkBagPropertyName("vertex");
    var bag = (LinkBag) source.getPropertyInternal(hidden);
    assertFalse(bag.isEmbedded());
    assertEquals(1, bag.size());
    var related = session.newEntity();
    related.setProperty("vertex", source);
    var target = load(to);
    long start = target.getVersion();
    source.addEdge(target);
    session.commit();

    assertNull(ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(start, target.getVersion()), ranges().get(to));
    session.begin();
    bag = (LinkBag) load(from).getPropertyInternal(hidden);
    assertEquals(2, bag.size());
    assertTrue(bag.contains(related.getIdentity()));
  }

  @Test
  public void recordsAgainAfterAnUnchangedPropertyGetsAStableGlobalPropertyHeader() {
    seed(-1, 1);
    session.begin();
    load(from).setProperty("label", "same value");
    session.commit();
    session.getSchema().getClass("V").createProperty("label", PropertyType.STRING);

    session.begin();
    var source = load(from);
    source.addEdge(load(to));
    session.commit();
    assertNull(ranges().get(from));

    session.begin();
    source = load(from);
    assertEquals("same value", source.getProperty("label"));
    var start = source.getVersion();
    source.addEdge(load(to));
    session.commit();
    assertEquals(new PureAdditionRanges.Range(start, source.getVersion()), ranges().get(from));
  }

  @Test
  public void noRangeStoreWhenTheOptionIsOffEvenThoughEdgesStillCommit() {
    engine.getConfiguration().getConfiguration().setValue(
        GlobalConfiguration.STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS, false);
    seed(-1, 1);
    session.begin();
    load(from).addEdge(load(to));
    session.commit();
    assertNull(ranges());
    session.begin();
    assertEquals(2, ((LinkBag) load(from).getPropertyInternal("out_")).size());
  }

  @Test
  public void doesNotRecordWhenSerializationConvertsAnUntouchedIncomingBag() {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    source.addEdge(source);
    session.commit();
    assertNull(ranges().get(from));

    // Load the bags in a fresh session so they pick up the new conversion threshold.
    session.close();
    session = engine.openNoAuthorization("vertices");
    session.getConfiguration().setValue(
        GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD, 40);
    session.getConfiguration().setValue(
        GlobalConfiguration.LINK_COLLECTION_BTREE_TO_EMBEDDED_THRESHOLD, 1);
    session.begin();
    source = load(from);
    assertFalse(((LinkBag) source.getPropertyInternal("in_")).isEmbedded());
    var target = load(to);
    long start = target.getVersion();
    source.addEdge(target);
    session.commit();
    assertNull(ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(start, target.getVersion()), ranges().get(to));
    session.begin();
    assertTrue(((LinkBag) load(from).getPropertyInternal("in_")).isEmbedded());
  }

  @Test
  public void doesNotRecordAnEmptyQueuedBagUpdate() {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    source.setDirtyNoChanged();
    session.commit();
    assertNull(ranges().get(from));
  }

  @Test
  public void doesNotRecordAReplacementOrRemovalOfAnAdjacencyBag() {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    var target = load(to);
    var replacement = new LinkBag(session);
    replacement.add(edge, to);
    source.setPropertyInternal("out_", replacement);
    target.removePropertyInternal("in_");
    source.addEdge(target);
    session.commit();
    assertNull(ranges().get(from));
    assertNull(ranges().get(to));
  }

  @Test
  public void doesNotRecordWhenAnIncomingBagDisappearsDuringAnOutgoingAddition() {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    source.addEdge(source);
    session.commit();

    session.begin();
    source = load(from);
    assertFalse(((LinkBag) source.getPropertyInternal("in_")).isEmbedded());
    source.removePropertyInternal("in_");
    source.addEdge(load(to));
    session.commit();

    assertNull(ranges().get(from));
    session.begin();
    source = load(from);
    assertNull(source.getPropertyInternal("in_"));
    assertEquals(3, ((LinkBag) source.getPropertyInternal("out_")).size());
  }

  @Test
  public void doesNotRecordAnAdditionToAnIndexedBagInAnyCompositePosition() {
    seed(-1, 1);
    var vertexClass = session.getSchema().getClass("V");
    vertexClass.createProperty("out_", PropertyType.LINKBAG);
    vertexClass.createProperty("in_", PropertyType.LINKBAG);
    vertexClass.createProperty("binary", PropertyType.BINARY);
    stabilizeBagHeaders();
    vertexClass.createIndex("incoming", INDEX_TYPE.NOTUNIQUE, "in_ by value");
    vertexClass.createIndex("outgoing", INDEX_TYPE.NOTUNIQUE, "binary", "out_");

    session.begin();
    load(from).addEdge(load(to));
    session.commit();
    assertNull(ranges().get(from));
    assertNull(ranges().get(to));
  }

  @Test
  public void doesNotRecordAnIndexedAdditionFromASnapshotPinnedBeforeAClassRename() {
    seed(-1, 1, "OriginalVertex");
    var vertexClass = session.getSchema().getClass("OriginalVertex");
    vertexClass.createProperty("out_", PropertyType.LINKBAG);
    stabilizeBagHeaders();
    vertexClass.createIndex("renamedBag", INDEX_TYPE.NOTUNIQUE, "out_ by value");

    session.begin();
    var source = load(from);
    source.addEdge(load(to));
    // Keep the ordinary metadata pin alive across the rename and the storage commit.
    var metadata = session.getMetadata();
    metadata.makeThreadLocalSchemaSnapshot();
    try {
      try (var rename = engine.openNoAuthorization("vertices")) {
        rename.begin();
        rename.getSchema().getClass("OriginalVertex").setName("RenamedVertex");
        rename.commit();
      } finally {
        session.activateOnCurrentThread();
      }
      assertTrue(session.getSharedContext().getIndexManager()
          .getClassIndexes(session, "OriginalVertex").isEmpty());
      assertFalse(session.getSharedContext().getIndexManager()
          .getClassIndexes(session, "RenamedVertex").isEmpty());
      session.commit();
    } finally {
      metadata.clearThreadLocalSchemaSnapshot();
    }

    assertNull(ranges().get(from));
    session.begin();
    source = load(from);
    assertEquals("RenamedVertex", source.getSchemaClassName());
    assertEquals(2, ((LinkBag) source.getPropertyInternal("out_")).size());
  }

  private void stabilizeBagHeaders() {
    // Rewrite records before the test so declaring a property does not mask index exclusion.
    session.begin();
    load(from).setProperty("marker", true);
    load(to).setProperty("marker", true);
    session.commit();
  }

  @Test
  public void executesAnUnrecognizedDeferredOperationWithoutRecordingAnyRange() {
    seed(-1, 1);
    var executed = new AtomicBoolean();
    session.begin();
    load(from).addEdge(load(to));
    session.getActiveTransaction().getRecordSerializationContext().push(
        (operation, storage) -> executed.set(true));
    session.commit();

    assertTrue(executed.get());
    assertNull(ranges().get(from));
    assertNull(ranges().get(to));
    session.begin();
    assertEquals(2, ((LinkBag) load(from).getPropertyInternal("out_")).size());
  }

  @Test
  public void doesNotRecordAnOutgoingAdditionWhenADeferredWriteRemovesAnIncomingKey() {
    assertDeferredIncomingRemovalPreventsRecording(false);
  }

  @Test
  public void watchesDeferredRemovalsThroughAnAliasedTreePointer() {
    assertDeferredIncomingRemovalPreventsRecording(true);
  }

  private void assertDeferredIncomingRemovalPreventsRecording(boolean alias) {
    seed(-1, 1);
    session.begin();
    var source = load(from);
    // A reverse edge creates the incoming bag without changing the source's outgoing bag.
    var incoming = load(to).addEdge(source);
    session.commit();

    session.begin();
    source = load(from);
    var bag = (LinkBag) source.getPropertyInternal("in_");
    var key = incoming.getIdentity();
    assertTrue(bag.contains(key));
    var pointer = bag.getPointer();
    if (alias) {
      pointer = new LinkBagPointer(pointer.fileId() ^ (1L << 32), pointer.linkBagId());
    }
    var target = load(to);
    long start = target.getVersion();
    source.addEdge(target);
    session.getActiveTransaction().getRecordSerializationContext().push(
        new LinkBagUpdateSerializationOperation(
            Stream.of(new RawPair<>(key, new AbsoluteChange(0, to))), pointer, 1, session));
    session.commit();

    assertNull(ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(start, target.getVersion()), ranges().get(to));
    session.begin();
    source = load(from);
    assertFalse(((LinkBag) source.getPropertyInternal("in_")).contains(key));
    assertEquals(2, ((LinkBag) source.getPropertyInternal("out_")).size());
  }

  @Test
  public void doesNotRecordWhenAnInheritedIndexUsesTheBag() {
    seed(-1, 1, "ChildVertex");
    var parent = session.getSchema().getClass("V");
    parent.createProperty("out_", PropertyType.LINKBAG);
    stabilizeBagHeaders();
    parent.createIndex("parentBag", INDEX_TYPE.NOTUNIQUE, "out_");
    session.begin();
    var target = load(to);
    long start = target.getVersion();
    load(from).addEdge(target);
    session.commit();
    assertNull(ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(start, target.getVersion()), ranges().get(to));
  }

  @Test
  public void doesNotRecordTheVertexWhoseClassWasReassignedInSession() {
    seed(-1, 1);
    session.createVertexClass("OtherVertex");
    session.begin();
    var source = load(from);
    var target = load(to);
    long start = target.getVersion();
    source.setClassNameWithoutPropertiesPostProcessing("OtherVertex");
    source.addEdge(target);
    session.commit();
    assertNull(ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(start, target.getVersion()), ranges().get(to));
  }

  @Test
  public void doesNotRecordAnEdgeWhoseStoredClassDiffersFromItsBagLabel() {
    seed(-1, 1);
    session.createEdgeClass("StoredEdge");
    session.createEdgeClass("BagEdge");
    session.begin();
    load(from).addEdge(load(to), "BagEdge");
    session.commit();

    session.begin();
    var source = load(from);
    var target = load(to);
    var created = session.newEdgeInternal("StoredEdge");
    created.setClassNameWithoutPropertiesPostProcessing("BagEdge");
    created.setPropertyInternal(EdgeEntityImpl.DIRECTION_OUT, source);
    created.setPropertyInternal(EdgeEntityImpl.DIRECTION_IN, target);
    VertexEntityImpl.createLink(session, source, created, target, "out_BagEdge");
    VertexEntityImpl.createLink(session, target, created, source, "in_BagEdge");
    session.commit();

    assertNull(ranges().get(from));
    assertNull(ranges().get(to));
    session.begin();
    var key = created.getIdentity();
    assertEquals("StoredEdge", session.load(key).asEntity().getSchemaClassName());
    assertTrue(((LinkBag) load(from).getPropertyInternal("out_BagEdge")).contains(key));
  }

  @Test
  public void indexCommitFailureLeavesBothEarlierRangesUnchanged() {
    seed(-1, 1);
    var edgeClass = session.getSchema().getClass("E");
    edgeClass.createProperty("uniqueKey", PropertyType.STRING);
    edgeClass.createIndex("edgeKey", INDEX_TYPE.UNIQUE, "uniqueKey");
    session.begin();
    var source = load(from);
    var target = load(to);
    long fromStart = source.getVersion();
    long toStart = target.getVersion();
    source.addEdge(target).setProperty("uniqueKey", "taken");
    session.commit();
    long end = source.getVersion();
    assertEquals(new PureAdditionRanges.Range(fromStart, end), ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(toStart, end), ranges().get(to));

    session.begin();
    load(from).addEdge(load(to)).setProperty("uniqueKey", "taken");
    assertThrows(RecordDuplicatedException.class, session::commit);
    assertEquals(new PureAdditionRanges.Range(fromStart, end), ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(toStart, end), ranges().get(to));
  }

  @Test
  public void matchingVersionsRecordTheSameRangesWhenAnEdgeCreatePolicyRuns() {
    var withoutCondition = addEdgeWithPolicyOn("control", "UnusedEdge");
    session.close();
    var withCondition = addEdgeWithPolicyOn("protected", "E");
    assertEquals(withoutCondition, withCondition);

    session.begin();
    load(from).addEdge(load(to)).setProperty("allowed", false);
    assertThrows(SecurityException.class, session::commit);
    assertEquals(withCondition, ranges().get(from));
    assertEquals(withCondition, ranges().get(to));
  }

  private PureAdditionRanges.Range addEdgeWithPolicyOn(String database, String policyClass) {
    seed(database, -1, 1, "V");
    session.createEdgeClass("UnusedEdge");
    // Put the condition on the new edge rather than the updated vertex due to YTDB-1837.
    var security = session.getSharedContext().getSecurity();
    session.begin();
    var policy = security.createSecurityPolicy(session, "allowEdgeCreate");
    policy.setActive(true);
    policy.setCreateRule("allowed = true");
    security.saveSecurityPolicy(session, policy);
    security.setSecurityPolicy(session, security.getRole(session, "writer"),
        "database.class." + policyClass, policy);
    session.commit();

    session.close();
    session = manager.open(database, "writer", "writerpwd");
    session.begin();
    var source = load(from);
    var target = load(to);
    long fromStart = source.getVersion();
    long toStart = target.getVersion();
    source.addEdge(target).setProperty("allowed", true);
    session.commit();
    var expected = new PureAdditionRanges.Range(fromStart, source.getVersion());
    assertEquals(expected, ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(toStart, target.getVersion()), ranges().get(to));
    return expected;
  }

  @Test
  public void updatesAVertexOfAClassWithoutEdgesWithoutRecordingARange() {
    seed(-1, 0, "Unconnected");
    session.begin();
    load(from).setProperty("label", "updated");
    session.commit();

    assertNull(ranges().get(from));
    session.begin();
    assertEquals("updated", load(from).getProperty("label"));
  }

  @Test
  public void updatesANonVertexWithoutRecordingARange() {
    seed(-1, 0);
    session.begin();
    var entity = session.newEntity();
    entity.setProperty("label", "original");
    session.commit();
    var rid = entity.getIdentity();
    session.begin();
    session.load(rid).asEntity().setProperty("label", "updated");
    session.commit();

    assertNull(ranges().get(rid));
    session.begin();
    assertEquals("updated", session.load(rid).asEntity().getProperty("label"));
  }

  @Test
  public void updatesOnlyAPropertyOnAVertexWithALargeBagWithoutRecordingARange() {
    seed(-1, 2);
    session.begin();
    var vertex = load(from);
    long replacedVersion = vertex.getVersion();
    vertex.setProperty("label", "updated");
    session.commit();

    assertTrue(vertex.getVersion() > replacedVersion);
    assertNull(ranges().get(from));
    session.begin();
    vertex = load(from);
    assertEquals("updated", vertex.getProperty("label"));
    assertEquals(2, ((LinkBag) vertex.getPropertyInternal("out_")).size());
  }

  @Test
  public void commitsTwoUpdatesToOneVertexWithNoRangeWhenOneChangesAProperty() {
    seed(-1, 1);
    session.begin();
    var vertex = load(from);
    var target = load(to);
    long targetStart = target.getVersion();
    vertex.addEdge(target);
    load(from).setProperty("label", "second update");
    session.commit();

    assertNull(ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(targetStart, target.getVersion()),
        ranges().get(to));
    session.begin();
    vertex = load(from);
    assertEquals("second update", vertex.getProperty("label"));
    assertEquals(2, ((LinkBag) vertex.getPropertyInternal("out_")).size());
  }

  @Test
  public void deletesAVertexWithALargeBagWithoutRecordingARange() {
    seed(-1, 2);
    session.begin();
    load(from).delete();
    session.commit();

    assertNull(ranges().get(from));
    assertNull(ranges().get(to));
    session.begin();
    assertThrows(RecordNotFoundException.class, () -> load(from));
    assertEquals(0, ((LinkBag) load(to).getPropertyInternal("in_")).size());
  }

  @Test
  public void staleOutgoingAdditionMergesAfterWinnerInitializesPageFreeIndex() throws Exception {
    seed(-1, 1);
    var item = session.createClass("Item");
    item.createProperty("key", PropertyType.STRING);
    item.createIndex("Item.key", INDEX_TYPE.UNIQUE, "key");
    var index = session.getSharedContext().getIndexManager().getIndex("Item.key");
    assertEquals(BTreeIndexEngine.LAZY_PAGES_VERSION, index.getVersion());
    var storage = session.getStorage();
    var indexEngine = storage.getIndexEngine(index.getIndexId());
    var treeField = indexEngine.getClass().getDeclaredField("sbTree");
    treeField.setAccessible(true);
    var tree = (BTree<?>) treeField.get(indexEngine);
    var cache = storage.getWriteCache();
    assertEquals("The winner must take the first-write callback path", 0,
        cache.getFilledUpTo(tree.getFileId()));

    session.begin();
    var stale = load(from);
    var expected = new HashSet<>(bagEntries(stale, Direction.OUT));
    var staleEdge = addEdges(session, stale, false, Direction.OUT).get(Direction.OUT);
    long winnerVersion;
    try (var other = engine.openNoAuthorization("vertices")) {
      other.begin();
      var winner = (VertexEntityImpl) other.load(from);
      var winnerEdge = addEdges(other, winner, false, Direction.OUT).get(Direction.OUT);
      other.newEntity("Item").setProperty("key", "first");
      other.commit();
      winnerVersion = winner.getVersion();
      expected.add(winnerEdge);
    }
    assertTrue("The winning commit initialized the index",
        cache.getFilledUpTo(tree.getFileId()) > 0);

    session.activateOnCurrentThread();
    session.commit();
    session.begin();
    expected.add(staleEdge);
    var stored = load(from);
    long mergeVersion = session.load(staleEdge).getVersion();
    assertTrue(mergeVersion > winnerVersion);
    assertEquals(mergeVersion, stored.getVersion());
    assertBag(stored, Direction.OUT, expected);
    session.commit();
  }

  @Test
  public void rollbackAndInDoubtWithCallbacksLeaveTheEarlierRangeUnchanged() throws IOException {
    seed(-1, 1);
    session.begin();
    load(from).addEdge(load(to));
    session.commit();
    var original = ranges().get(from);
    var storage = session.getStorage();
    var operations = storage.getAtomicOperationsManager();
    var results = new ArrayList<CommitResult>();
    operations.executeInsideAtomicOperation(op -> {
      storage.stagePureAddition(op, from, original.end(), op.getCommitTs());
      var fileId = op.addFile("rolled-back.dat", true);
      op.registerCommitResult(fileId, (id, result) -> results.add(result));
      op.rollbackInProgress();
    });
    assertEquals(List.of(CommitResult.ROLLED_BACK), results);
    assertSame(original, ranges().get(from));

    var failure = new AssertionError("in page apply");
    assertSame(failure, assertThrows(AssertionError.class,
        () -> operations.executeInsideAtomicOperation(op -> {
          storage.stagePureAddition(op, from, original.end(), op.getCommitTs());
          var fileId = op.addFile("in-doubt.dat", true);
          var page = op.allocatePageForWrite(fileId, 0);
          page.getChanges().setByteValue(null, (byte) 31, 100);
          op.releasePageFromWrite(page);
          op.registerCommitResult(fileId, (id, result) -> results.add(result));
          AtomicOperationTestBridge.installPageApplyHook(op,
              new AtomicOperationTestBridge.TestPageApplyHook() {
                @Override
                public void beforePageApply(long fileId, long pageIndex) {
                  throw failure;
                }
              });
        })));
    assertEquals(List.of(CommitResult.ROLLED_BACK, CommitResult.IN_DOUBT), results);
    assertSame(original, ranges().get(from));
  }

  @Test
  public void staleOutgoingAdditionMergesAndExtendsTheWinningRange() {
    seed(-1, 1);
    assertMerge(from, false, Direction.OUT);
  }

  @Test
  public void staleIncomingAdditionMergesAndExtendsTheWinningRange() {
    seed(-1, 1);
    assertMerge(to, false, Direction.IN);
  }

  @Test
  public void staleIncomingAndOutgoingAdditionsMergeTogether() {
    seed(-1, 1);
    session.begin();
    load(to).addEdge(load(from));
    session.commit();
    assertMerge(from, false, Direction.IN, Direction.OUT);
  }

  @Test
  public void staleSelfLoopMergesBothEntriesIntoTheSameVertex() {
    seed(-1, 1);
    session.begin();
    load(from).addEdge(load(from));
    session.commit();
    assertMerge(from, true, Direction.IN, Direction.OUT);
  }

  @Test
  public void mergedSizeVarintGrowsWithoutChangingTheLaterBinaryField() {
    seed(-1, 62);
    session.begin();
    var before = storedFieldSlices();
    assertTrue(before.get("binary").offset() > before.get("out_").offset());
    session.commit();

    assertMerge(from, false, Direction.OUT);
    session.begin();
    var after = storedFieldSlices();
    assertEquals(before.get("out_").length() + 1, after.get("out_").length());
    assertEquals(before.get("binary").offset() + 1, after.get("binary").offset());
    assertTrue(Arrays.equals(new byte[] {1}, load(from).getProperty("binary")));
    session.commit();
  }

  @Test
  public void mergedVertexKeepsItsReadVersionInListenerAndReloadsAtCommitVersion() {
    seed(-1, 1);
    session.begin();
    var held = load(from);
    long readVersion = held.getVersion();
    assertBag(held, Direction.OUT, Set.of(edge));
    var added = (EdgeEntityImpl) held.addEdge(session.newVertex());

    long winnerVersion;
    RID winningEdge;
    try (var other = engine.openNoAuthorization("vertices")) {
      other.begin();
      var winner = (VertexEntityImpl) other.load(from);
      winningEdge = winner.addEdge(other.newVertex()).getIdentity();
      other.commit();
      winnerVersion = winner.getVersion();
      assertTrue(winnerVersion > readVersion);
      assertEquals(new PureAdditionRanges.Range(readVersion, winnerVersion), ranges().get(from));
    }

    session.activateOnCurrentThread();
    commitCheckingListenerViews(held, added, readVersion, winnerVersion);
    long mergeVersion = added.getVersionNoLoad();
    assertEquals(new PureAdditionRanges.Range(readVersion, mergeVersion), ranges().get(from));
    // Close unloads the old view without stamping it with the merged record's version.
    assertTrue(held.isUnloaded());
    assertEquals(readVersion, held.getVersionNoLoad());

    session.begin();
    var reloaded = load(from);
    assertEquals(mergeVersion, reloaded.getVersion());
    assertEquals(mergeVersion, session.load(added.getIdentity()).getVersion());
    assertBag(reloaded, Direction.OUT, Set.of(edge, added.getIdentity(), winningEdge));
    session.commit();
  }

  @Test
  public void ordinaryEdgeAdditionShowsTheNewVersionInAllListenerViews() {
    seed(-1, 1);
    session.begin();
    var held = load(from);
    long readVersion = held.getVersion();
    assertBag(held, Direction.OUT, Set.of(edge));
    var added = (EdgeEntityImpl) held.addEdge(session.newVertex());

    commitCheckingListenerViews(held, added, null, readVersion);
  }

  private void commitCheckingListenerViews(VertexEntityImpl held, EdgeEntityImpl added,
      Long expectedReadVersion, long previousCommittedVersion) {
    var called = new AtomicBoolean();
    var listener = new SessionListener() {
      @Override
      public void onAfterTxCommit(Transaction tx, Map<RID, RID> mapping) {
        long commitVersion = added.getVersion();
        assertTrue("The created edge receives the commit version",
            commitVersion > previousCommittedVersion);
        long expectedVersion = expectedReadVersion == null ? commitVersion : expectedReadVersion;
        assertListenerView("held vertex", held, expectedVersion);
        assertListenerView("RID load", load(from), expectedVersion);
        try (var rows = session.query("select from " + from)) {
          var row = rows.next();
          assertArrayEquals(new byte[] {1}, row.getProperty("binary"));
          assertListenerView("query row", (VertexEntityImpl) row.asEntity(), expectedVersion);
          assertFalse(rows.hasNext());
        }
        called.set(true);
      }
    };
    session.registerListener(listener);
    try {
      session.commit();
      assertTrue("The listener checked all three views", called.get());
    } finally {
      session.unregisterListener(listener);
    }
  }

  private static void assertListenerView(String label, VertexEntityImpl vertex, long version) {
    assertEquals(label, version, vertex.getVersion());
    assertArrayEquals(label, new byte[] {1}, vertex.getProperty("binary"));
    // The bag size lives in the vertex record and does not need a tree page read.
    assertEquals(label, 2, ((LinkBag) vertex.getPropertyInternal("out_")).size());
  }

  private void assertMerge(RID hub, boolean loop, Direction... directions) {
    session.activateOnCurrentThread();
    session.begin();
    var stale = load(hub);
    long start = stale.getVersion();
    var expected = new EnumMap<Direction, Set<RID>>(Direction.class);
    for (var direction : directions) {
      expected.put(direction, new HashSet<>(bagEntries(stale, direction)));
    }
    var staleEntries = addEdges(session, stale, loop, directions);
    long winnerVersion;
    try (var other = engine.openNoAuthorization("vertices")) {
      other.begin();
      var winner = (VertexEntityImpl) other.load(hub);
      var winnerEntries = addEdges(other, winner, loop, directions);
      other.commit();
      winnerVersion = winner.getVersion();
      assertEquals(new PureAdditionRanges.Range(start, winnerVersion), ranges().get(hub));
      winnerEntries.forEach((direction, rid) -> expected.get(direction).add(rid));
    }

    session.activateOnCurrentThread();
    session.commit();
    session.begin();
    var stored = load(hub);
    long mergingTimestamp = session.load(staleEntries.get(directions[0])).getVersion();
    assertTrue(mergingTimestamp > winnerVersion);
    assertEquals(mergingTimestamp, stored.getVersion());
    assertEquals(new PureAdditionRanges.Range(start, mergingTimestamp), ranges().get(hub));
    staleEntries.forEach((direction, rid) -> expected.get(direction).add(rid));
    expected.forEach((direction, entries) -> assertBag(stored, direction, entries));
    session.commit();
  }

  private static Map<Direction, RID> addEdges(DatabaseSessionEmbedded db, VertexEntityImpl hub,
      boolean loop, Direction... directions) {
    var added = new EnumMap<Direction, RID>(Direction.class);
    if (loop) {
      var id = hub.addEdge(hub).getIdentity();
      added.put(Direction.IN, id);
      added.put(Direction.OUT, id);
    } else {
      for (var direction : directions) {
        var other = db.newVertex();
        var edge = direction == Direction.OUT ? hub.addEdge(other) : other.addEdge(hub);
        added.put(direction, edge.getIdentity());
      }
    }
    return added;
  }

  private static List<RID> bagEntries(VertexEntityImpl vertex, Direction direction) {
    var entries = new ArrayList<RID>();
    vertex.getEdges(direction).forEach(edge -> entries.add(edge.getIdentity()));
    return entries;
  }

  private static void assertBag(VertexEntityImpl vertex, Direction direction, Set<RID> expected) {
    var bagName = direction == Direction.OUT ? "out_" : "in_";
    assertEquals(expected.size(), ((LinkBag) vertex.getPropertyInternal(bagName)).size());
    var actual = bagEntries(vertex, direction);
    assertEquals(expected.size(), actual.size());
    assertEquals(expected, new HashSet<>(actual));
  }

  @Test
  public void snapshotReadersSeeFortyThenFortyOneThenFortyTwoEntriesAcrossAMerge() {
    seed(-1, 40);
    try (var before = engine.openNoAuthorization("vertices");
        var unread = engine.openNoAuthorization("vertices");
        var between = engine.openNoAuthorization("vertices");
        var winner = engine.openNoAuthorization("vertices")) {
      before.activateOnCurrentThread();
      before.begin();
      var initial = Set.copyOf(bagEntries(before.load(from), Direction.OUT));
      assertEquals(40, initial.size());
      unread.activateOnCurrentThread();
      unread.begin();

      session.activateOnCurrentThread();
      session.begin();
      var stale = addEdges(session, load(from), false, Direction.OUT).get(Direction.OUT);

      winner.activateOnCurrentThread();
      winner.begin();
      var winning = addEdges(winner, winner.load(from), false, Direction.OUT).get(Direction.OUT);
      winner.commit();

      between.activateOnCurrentThread();
      between.begin();
      var intermediate = new HashSet<>(initial);
      intermediate.add(winning);

      session.activateOnCurrentThread();
      session.commit();
      session.begin();
      var end = new HashSet<>(intermediate);
      end.add(stale);
      assertBag(load(from), Direction.OUT, end);
      session.commit();

      unread.activateOnCurrentThread();
      assertBag(unread.load(from), Direction.OUT, initial);
      unread.commit();
      between.activateOnCurrentThread();
      assertBag(between.load(from), Direction.OUT, intermediate);
      between.commit();
      before.activateOnCurrentThread();
      assertBag(before.load(from), Direction.OUT, initial);
      before.commit();
    }
  }
}
