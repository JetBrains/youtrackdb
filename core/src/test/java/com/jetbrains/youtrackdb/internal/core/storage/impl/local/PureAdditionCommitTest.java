package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.ConcurrentModificationException;
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE;
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.RecordSerializerBinaryV1;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.LinkBagUpdateSerializationOperation;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.AbsoluteChange;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
  public void staleAdditionStillConflictsAndLeavesTheWinningRangesUnchanged() {
    seed(-1, 1);
    session.begin();
    var staleSource = load(from);
    var staleTarget = load(to);
    long fromStart = staleSource.getVersion();
    long toStart = staleTarget.getVersion();
    staleSource.addEdge(staleTarget);
    long winningVersion;
    try (var other = engine.openNoAuthorization("vertices")) {
      other.begin();
      var winner = (VertexEntityImpl) other.load(from);
      winner.addEdge((VertexEntityImpl) other.load(to));
      other.commit();
      winningVersion = winner.getVersion();
    }
    session.activateOnCurrentThread();
    assertThrows(ConcurrentModificationException.class, session::commit);
    assertEquals(new PureAdditionRanges.Range(fromStart, winningVersion), ranges().get(from));
    assertEquals(new PureAdditionRanges.Range(toStart, winningVersion), ranges().get(to));
  }
}
