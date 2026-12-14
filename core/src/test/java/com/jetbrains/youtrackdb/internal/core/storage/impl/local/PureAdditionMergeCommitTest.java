package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.ConcurrentModificationException;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseTask;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.exception.CommandInterruptedException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Role;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Rule.ResourceGeneric;
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.LinkBagUpdateSerializationOperation;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.AbsoluteChange;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PureAdditionMergeCommitTest {

  private static final GlobalConfiguration OPTION =
      GlobalConfiguration.STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS;
  private static final String USER = "graphWriter";
  private static final String PASSWORD = "testPassword";
  private static final String NAME_IS_VISIBLE = "name = 'visible'";

  @Rule
  public TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl manager;
  private YouTrackDBInternalEmbedded engine;
  private DatabaseSessionEmbedded commitWindowEvaluator;

  private enum Condition {
    EARLY_READ, STORAGE_VALIDATION, WINNER_READ
  }

  private record Graph(String database, RID source, RID target, RID seed, long version) {

    EdgeEntityImpl add(DatabaseSessionEmbedded db) {
      VertexEntityImpl from = db.load(source);
      return (EdgeEntityImpl) from.addEdge(db.<VertexEntityImpl>load(target));
    }

    Set<RID> vertices() {
      return Set.of(source, target);
    }
  }

  @Before
  public void openManager() throws IOException {
    engine = new YouTrackDBInternalEmbedded(directory.newFolder().getPath(), null,
        YouTrackDBEnginesManager.instance(), false) {
      @Override
      public <X> X executeNoAuthorizationSync(DatabaseSessionEmbedded requester,
          DatabaseTask<X> task) {
        if (commitWindowEvaluator == null) {
          return super.executeNoAuthorizationSync(requester, task);
        }
        // Reuse an open evaluator because the schema commit holds the storage write lock.
        commitWindowEvaluator.activateOnCurrentThread();
        try {
          return task.call(commitWindowEvaluator);
        } finally {
          requester.activateOnCurrentThread();
        }
      }
    };
    manager = new YouTrackDBImpl(engine);
    var config = engine.getConfiguration().getConfiguration();
    config.setValue(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL, Integer.MAX_VALUE);
    config.setValue(GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD, -1);
    config.setValue(GlobalConfiguration.LINK_COLLECTION_BTREE_TO_EMBEDDED_THRESHOLD, -1);
  }

  @After
  public void closeManager() {
    engine.close();
  }

  private Graph seed(String database, boolean enabled) {
    engine.getConfiguration().getConfiguration().setValue(OPTION, enabled);
    manager.create(database, DatabaseType.MEMORY);
    try (var db = engine.openNoAuthorization(database)) {
      db.begin();
      var from = (VertexEntityImpl) db.newVertex();
      var to = db.newVertex();
      // Use a field whose header order is stable alongside both adjacency fields.
      from.setProperty("endpoint", "source");
      to.setProperty("endpoint", "target");
      var edge = (EdgeEntityImpl) from.addEdge(to);
      db.commit();
      return new Graph(database, from.getIdentity(), to.getIdentity(), edge.getIdentity(),
          edge.getVersionNoLoad());
    }
  }

  @Test
  public void staleAdditionConflictsAfterItsReadConditionButMergesWithoutIt() {
    securityHistory("earlyControl", Condition.EARLY_READ, false);
    securityHistory("earlyProtected", Condition.EARLY_READ, true);
  }

  @Test
  public void staleAdditionConflictsWhenOnlyStorageValidationRunsItsCondition() {
    securityHistory("lateControl", Condition.STORAGE_VALIDATION, false);
    securityHistory("lateProtected", Condition.STORAGE_VALIDATION, true);
  }

  @Test
  public void staleAdditionMergesWhetherOrNotTheWinnerEvaluatedAReadCondition() {
    securityHistory("winnerControl", Condition.WINNER_READ, false);
    securityHistory("winnerProtected", Condition.WINNER_READ, true);
  }

  private void securityHistory(String database, Condition condition, boolean boundToSubject) {
    var graph = seed(database, true);
    configureSecurity(database, condition, boundToSubject);
    var ranges = engine.getStorage(database).getPureAdditionRanges();
    boolean validation = condition == Condition.STORAGE_VALIDATION;
    boolean reject = boundToSubject && condition != Condition.WINNER_READ;

    try (var stale = manager.open(database, USER, PASSWORD)) {
      var tx = stale.begin();
      var staleEdge = graph.add(stale);
      if (condition == Condition.EARLY_READ) {
        readOrUpdateSubject(stale, false);
      } else if (validation) {
        readOrUpdateSubject(stale, true);
      }
      assertEquals(boundToSubject && condition == Condition.EARLY_READ,
          tx.hasRunRecordLevelSecurityCondition());

      EdgeEntityImpl winningEdge;
      try (var winner = manager.open(database, USER, PASSWORD)) {
        var winningTx = winner.begin();
        winningEdge = graph.add(winner);
        if (condition == Condition.WINNER_READ) {
          readOrUpdateSubject(winner, false);
        }
        assertEquals(boundToSubject && condition == Condition.WINNER_READ,
            winningTx.hasRunRecordLevelSecurityCondition());
        winner.commit();
        assertEquals(boundToSubject && condition == Condition.WINNER_READ,
            winningTx.hasRunRecordLevelSecurityCondition());
      }
      long winningVersion = winningEdge.getVersionNoLoad();
      var winningRange = new PureAdditionRanges.Range(graph.version(), winningVersion);
      assertRanges(graph, winningRange);
      stale.activateOnCurrentThread();
      var enteredStorage = new AtomicBoolean();
      if (validation) {
        stale.getStorage().setAfterCommitTimestampTestHook(timestamp -> {
          assertFalse("Condition has not run at entry to storage validation",
              tx.hasRunRecordLevelSecurityCondition());
          enteredStorage.set(true);
        });
      }
      try {
        if (reject) {
          assertConflict(graph, stale, winningVersion);
        } else {
          stale.commit();
        }
      } finally {
        if (validation) {
          stale.getStorage().setAfterCommitTimestampTestHook(null);
        }
      }
      assertEquals(validation, enteredStorage.get());
      assertEquals(reject, tx.hasRunRecordLevelSecurityCondition());

      var edges = new HashSet<>(Set.of(graph.seed(), winningEdge.getIdentity()));
      long storedVersion = winningVersion;
      if (!reject) {
        storedVersion = staleEdge.getVersionNoLoad();
        assertTrue(storedVersion > winningVersion);
        assertTrue(edges.add(staleEdge.getIdentity()));
      }
      assertRanges(graph, new PureAdditionRanges.Range(winningRange.start(), storedVersion));
      assertSame(ranges, stale.getStorage().getPureAdditionRanges());
      assertStored(graph, storedVersion, edges, graph.vertices());
      try (var reader = engine.openNoAuthorization(database)) {
        reader.begin();
        try (var rows = reader.query("select name from Subject")) {
          assertEquals(validation && !reject ? "renamed" : "visible",
              rows.next().<String>getProperty("name"));
          assertFalse(rows.hasNext());
        }
        reader.commit();
      }
    }
  }

  @Test
  public void staleAdditionConflictsWhenADeferredBagStreamReadsUnderACondition() {
    lateSecurityHistory("streamControl", false, false);
    lateSecurityHistory("streamProtected", false, true);
  }

  @Test
  public void staleAdditionConflictsWhenIndexPopulationReadsUnderACondition() {
    lateSecurityHistory("indexControl", true, false);
    lateSecurityHistory("indexProtected", true, true);
  }

  private void lateSecurityHistory(String database, boolean index, boolean protectedSubject) {
    var graph = seed(database, true);
    var subject = configureSecurity(database, Condition.EARLY_READ, protectedSubject);
    try (var setup = engine.openNoAuthorization(database)) {
      setup.createClass("Indexed").createProperty("name", PropertyType.STRING);
    }
    try (var stale = manager.open(database, USER, PASSWORD)) {
      var tx = stale.begin();
      var staleEdge = graph.add(stale);
      var evaluated = new AtomicBoolean();
      Runnable read = () -> {
        assertFalse(tx.hasRunRecordLevelSecurityCondition());
        assertEquals("visible", stale.<EntityImpl>load(subject).<String>getProperty("name"));
        assertEquals(protectedSubject, tx.hasRunRecordLevelSecurityCondition());
        evaluated.set(true);
      };
      if (!index) {
        VertexEntityImpl from = stale.load(graph.source());
        var bag = (LinkBag) from.getPropertyInternal("out_");
        // Evaluating the stream reads a record but emits no tree writes.
        var changes = Stream.of(new RawPair<>(graph.seed(), new AbsoluteChange(0, graph.target())))
            .filter(entry -> {
              read.run();
              return false;
            });
        tx.getRecordSerializationContext().push(
            new LinkBagUpdateSerializationOperation(changes, bag.getPointer(), 1, stale));
      }

      EdgeEntityImpl winningEdge;
      try (var winner = manager.open(database, USER, PASSWORD)) {
        winner.begin();
        winningEdge = graph.add(winner);
        winner.commit();
      }
      long version = winningEdge.getVersionNoLoad();
      var winningRange = new PureAdditionRanges.Range(graph.version(), version);
      assertRanges(graph, winningRange);

      stale.activateOnCurrentThread();
      if (index) {
        stale.command("create index Indexed.name on Indexed (name) notunique");
        stale.newEntity("Indexed").setProperty("name", "indexed");
        var definition = stale.getSharedContext().getIndexManager()
            .getIndex(stale, "Indexed.name").getDefinition();
        var collate = spy(new DefaultCollate());
        doAnswer(call -> {
          if (!evaluated.get() && StackWalker.getInstance().walk(frames -> frames.anyMatch(
              frame -> frame.getMethodName().equals("populateTxCreatedIndex")))) {
            read.run();
          }
          return call.callRealMethod();
        }).when(collate).transform("indexed");
        definition.setCollate(collate);
      }
      assertFalse(tx.hasRunRecordLevelSecurityCondition());
      var edges = new HashSet<>(Set.of(graph.seed(), winningEdge.getIdentity()));
      try (var evaluator = index ? engine.openNoAuthorization(database) : null) {
        if (evaluator != null) {
          evaluator.begin();
        }
        commitWindowEvaluator = evaluator;
        stale.activateOnCurrentThread();
        try {
          if (protectedSubject) {
            assertConflict(graph, stale, version);
          } else {
            stale.commit();
            edges.add(staleEdge.getIdentity());
            version = staleEdge.getVersionNoLoad();
          }
        } finally {
          if (evaluator != null) {
            evaluator.activateOnCurrentThread();
          }
        }
      } finally {
        commitWindowEvaluator = null;
        stale.activateOnCurrentThread();
      }
      assertTrue(evaluated.get());
      assertEquals(protectedSubject, tx.hasRunRecordLevelSecurityCondition());
      assertRanges(graph, new PureAdditionRanges.Range(winningRange.start(), version));
      assertStored(graph, version, edges, graph.vertices());
      try (var reader = engine.openNoAuthorization(database)) {
        reader.begin();
        assertEquals(index && !protectedSubject ? 1 : 0,
            queryRids(reader, "select from Indexed").size());
        reader.commit();
      }
    }
  }

  private RID configureSecurity(String database, Condition condition, boolean boundToSubject) {
    try (var db = engine.openNoAuthorization(database)) {
      db.createClass("Subject");
      db.createClass("UnusedSubject");
      var security = db.getSharedContext().getSecurity();
      return db.computeInTx(tx -> {
        var subject = db.newEntity("Subject");
        subject.setProperty("name", "visible");
        var role = security.createRole(db, USER);
        for (var resource : new ResourceGeneric[] {ResourceGeneric.DATABASE, ResourceGeneric.SCHEMA,
            ResourceGeneric.CLASS, ResourceGeneric.COLLECTION, ResourceGeneric.COMMAND}) {
          role.addRule(db, resource, null, Role.PERMISSION_ALL);
        }
        role.save(db);
        security.createUser(db, USER, PASSWORD, new Role[] {role});
        var policy = security.createSecurityPolicy(db, "subjectPolicy");
        policy.setActive(true);
        var resource = boundToSubject ? "database.class.Subject" : "database.class.UnusedSubject";
        if (condition == Condition.STORAGE_VALIDATION) {
          // Class permissions are explicit. Only the property update can mark the transaction.
          var access = security.createSecurityPolicy(db, "subjectAccess");
          access.setActive(true);
          access.setReadRule("true");
          access.setBeforeUpdateRule("true");
          access.setAfterUpdateRule("true");
          security.saveSecurityPolicy(db, access);
          security.setSecurityPolicy(db, role, "database.class.Subject", access);
          policy.setReadRule("true");
          policy.setBeforeUpdateRule(NAME_IS_VISIBLE);
          policy.setAfterUpdateRule("true");
          resource += ".name";
        } else {
          policy.setReadRule(NAME_IS_VISIBLE);
        }
        security.saveSecurityPolicy(db, policy);
        security.setSecurityPolicy(db, role, resource, policy);
        return subject.getIdentity();
      });
    }
  }

  private static void readOrUpdateSubject(DatabaseSessionEmbedded db, boolean update) {
    try (var result = db.query("select from Subject")) {
      var subject = result.next().asEntity();
      assertEquals("visible", subject.<String>getProperty("name"));
      if (update) {
        subject.setProperty("name", "renamed");
      }
      assertFalse(result.hasNext());
    }
  }

  @Test
  public void oppositeOptionsInOneEngineKeepConflictsLocalAndSkipCandidateWorkWhenOff() {
    var on = seed("enabled", true);
    var off = seed("disabled", false);
    optionHistory(on, true);
    optionHistory(off, false);
  }

  private void optionHistory(Graph graph, boolean enabled) {
    try (var stale = engine.openNoAuthorization(graph.database())) {
      stale.begin();
      var staleEdge = graph.add(stale);
      // Observe only the eligibility check. Keep the real bag delegate and its queued tree writes.
      var timeline = observeOutgoingBag(stale, graph);
      EdgeEntityImpl winningEdge;
      try (var winner = engine.openNoAuthorization(graph.database())) {
        winner.begin();
        winningEdge = graph.add(winner);
        var winningTimeline = observeOutgoingBag(winner, graph);
        winner.commit();
        verify(winningTimeline, enabled ? atLeastOnce() : never()).getTransactionTimeLine();
      }
      long winningVersion = winningEdge.getVersionNoLoad();
      stale.activateOnCurrentThread();
      var entries = new HashSet<>(Set.of(graph.seed(), winningEdge.getIdentity()));
      long storedVersion = winningVersion;
      if (enabled) {
        stale.commit();
        entries.add(staleEdge.getIdentity());
        storedVersion = staleEdge.getVersionNoLoad();
        assertTrue(storedVersion > winningVersion);
        assertRanges(graph, new PureAdditionRanges.Range(graph.version(), storedVersion));
      } else {
        assertConflict(graph, stale, winningVersion);
        assertNull(stale.getStorage().getPureAdditionRanges());
      }
      verify(timeline, enabled ? atLeastOnce() : never()).getTransactionTimeLine();
      assertStored(graph, storedVersion, entries, graph.vertices());
    }
  }

  private static LinkBag observeOutgoingBag(DatabaseSessionEmbedded db, Graph graph) {
    VertexEntityImpl from = db.load(graph.source());
    for (var property : from.getRawEntries()) {
      if ("out_".equals(property.getKey())) {
        var bag = spy((LinkBag) property.getValue().value);
        property.getValue().value = bag;
        return bag;
      }
    }
    throw new AssertionError("Missing outgoing bag");
  }

  @Test
  public void alterDatabaseCannotEnableMergingOnAnOpenStorage() {
    var graph = seed("alterOption", false);
    try (var db = engine.openNoAuthorization(graph.database())) {
      assertNull(db.getStorage().getPureAdditionRanges());
      assertThrows(IllegalArgumentException.class, () -> {
        try (var ignored = db.execute("ALTER DATABASE " + OPTION.name() + " true")) {
          // An open-time storage option is not a SQL database attribute.
        }
      });
      assertNull(db.getStorage().getPureAdditionRanges());
    }
  }

  @Test
  public void failureAfterMergeWritesRollsBackRecordsBagsAndRangesAndAllowsLaterCommits() {
    var graph = seed("rollbackMerge", true);
    try (var stale = engine.openNoAuthorization(graph.database())) {
      stale.begin();
      var rejectedEdge = graph.add(stale);
      var rejectedVertex = stale.newVertex();
      EdgeEntityImpl winningEdge;
      try (var winner = engine.openNoAuthorization(graph.database())) {
        winner.begin();
        winningEdge = graph.add(winner);
        winner.commit();
      }
      long winningVersion = winningEdge.getVersionNoLoad();
      var before = new PureAdditionRanges.Range(graph.version(), winningVersion);
      assertRanges(graph, before);

      stale.activateOnCurrentThread();
      var failure = new CommandInterruptedException(graph.database(),
          "Injected pre-durability failure");
      var storage = stale.getStorage();
      var rejected = new RID[2];
      storage.setEndTxCommitFailureTestHook(() -> {
        rejected[0] = new RecordId(rejectedEdge.getIdentity());
        rejected[1] = new RecordId(rejectedVertex.getIdentity());
        throw failure;
      });
      try {
        assertSame(failure, assertThrows(CommandInterruptedException.class, stale::commit));
      } finally {
        storage.setEndTxCommitFailureTestHook(null);
      }
      assertRanges(graph, before);
      var edges = new HashSet<>(Set.of(graph.seed(), winningEdge.getIdentity()));
      assertStored(graph, winningVersion, edges, graph.vertices());
      try (var reader = engine.openNoAuthorization(graph.database())) {
        reader.begin();
        for (var id : rejected) {
          assertTrue(id.isPersistent());
          assertThrows(RecordNotFoundException.class, () -> reader.load(id));
        }
        reader.commit();
      }

      stale.activateOnCurrentThread();
      stale.begin();
      var ordinary = graph.add(stale);
      stale.commit();
      edges.add(ordinary.getIdentity());
      long ordinaryVersion = ordinary.getVersionNoLoad();
      assertTrue(ordinaryVersion > winningVersion);
      assertStored(graph, ordinaryVersion, edges, graph.vertices());

      stale.activateOnCurrentThread();
      stale.begin();
      var merged = graph.add(stale);
      try (var winner = engine.openNoAuthorization(graph.database())) {
        winner.begin();
        var next = graph.add(winner);
        winner.commit();
        edges.add(next.getIdentity());
        assertRanges(graph, new PureAdditionRanges.Range(before.start(), next.getVersionNoLoad()));
      }
      stale.activateOnCurrentThread();
      stale.commit();
      edges.add(merged.getIdentity());
      long mergedVersion = merged.getVersionNoLoad();
      assertRanges(graph, new PureAdditionRanges.Range(before.start(), mergedVersion));
      assertStored(graph, mergedVersion, edges, graph.vertices());
    }
  }

  private void assertRanges(Graph graph, PureAdditionRanges.Range expected) {
    var ranges = engine.getStorage(graph.database()).getPureAdditionRanges();
    assertNotNull(ranges);
    assertEquals(expected, ranges.get(graph.source()));
    assertEquals(expected, ranges.get(graph.target()));
  }

  private static void assertConflict(Graph graph, DatabaseSessionEmbedded stale, long version) {
    var conflict = assertThrows(ConcurrentModificationException.class, stale::commit);
    assertTrue(graph.vertices().contains(conflict.getRid()));
    assertEquals(graph.version(), conflict.getEnhancedRecordVersion());
    assertEquals(version, conflict.getEnhancedDatabaseVersion());
  }

  private void assertStored(Graph graph, long version, Set<RID> edges, Set<RID> vertices) {
    try (var db = engine.openNoAuthorization(graph.database())) {
      db.begin();
      assertEndpoint(db.load(graph.source()), "source", "out_", version, graph.target(), edges);
      assertEndpoint(db.load(graph.target()), "target", "in_", version, graph.source(), edges);
      assertEquals(edges, queryRids(db, "select from E"));
      assertEquals(vertices, queryRids(db, "select from V"));
      db.commit();
    }
  }

  private static void assertEndpoint(VertexEntityImpl vertex, String label, String field,
      long version, RID opposite, Set<RID> edges) {
    assertEquals(version, vertex.getVersion());
    assertEquals(label, vertex.<String>getProperty("endpoint"));
    var bag = (LinkBag) vertex.getPropertyInternal(field);
    assertFalse(bag.isEmbedded());
    assertEquals(edges.size(), bag.size());
    var ids = new HashSet<RID>();
    for (var entry : bag) {
      assertTrue(ids.add(entry.primaryRid()));
      assertEquals(opposite, entry.secondaryRid());
    }
    assertEquals(edges, ids);
  }

  private static Set<RID> queryRids(DatabaseSessionEmbedded db, String query) {
    try (var rows = db.query(query)) {
      var ids = new HashSet<RID>();
      while (rows.hasNext()) {
        assertTrue(ids.add(rows.next().asEntity().getIdentity()));
      }
      return ids;
    }
  }
}
