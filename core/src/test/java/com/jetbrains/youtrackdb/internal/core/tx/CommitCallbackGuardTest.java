package com.jetbrains.youtrackdb.internal.core.tx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionListener;
import com.jetbrains.youtrackdb.internal.core.db.record.RecordElement;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.TransactionException;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.metadata.security.PropertyAccess;
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.Test;

public class CommitCallbackGuardTest extends DbTestBase {

  private static final String REASON =
      "Cannot use the committing session from a write-commit outcome listener";

  @FunctionalInterface
  private interface Operation {
    void run() throws Throwable;
  }

  private record Probe(String name, Operation operation) {
  }

  private record RecordState(long version, Object source, Object frame, Object status, long dirty,
      Object lazyLoad) {
    static RecordState of(RecordAbstract record) {
      return new RecordState(record.getVersion(), field(RecordAbstract.class, record, "source"),
          record instanceof EntityImpl entity ? entity.getPageFrame() : null,
          field(RecordAbstract.class, record, "status"), record.getDirtyCounter(),
          record instanceof EntityImpl ? field(EntityImpl.class, record, "lazyLoad") : null);
    }

    private static Object field(Class<?> owner, RecordAbstract record, String name) {
      try {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(record);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    }
  }

  private record CallbackSnapshot(FrontendTransaction.TXSTATUS statusBefore,
      FrontendTransaction.TXSTATUS statusAfter, long dirtyBefore, long dirtyAfter,
      int nestingBefore, int nestingAfter) {
  }

  @Test
  public void successAndFailureCallbacksRejectSessionRecordAndTransactionEntries()
      throws Exception {
    var schema = session.getMetadata().getSchema().createClass("GuardProbe", 1);
    schema.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    session.begin();
    var seed = session.newInstance("GuardProbe");
    seed.setProperty("key", "seed");
    session.commit();
    var seedRid = seed.getIdentity();
    var committedBlob = new java.util.concurrent.atomic.AtomicReference<RecordBytes>();
    var afterBytes = new ArrayList<byte[]>();
    var afterCommit = new ArrayList<String>();
    session.registerListener(new SessionListener() {
      @Override
      public void onAfterTxCommit(Transaction transaction, Map<RID, RID> updatedRids) {
        afterCommit.add("after commit " + updatedRids.size());
        afterBytes.add(committedBlob.get().toStream().clone());
      }

      @Override
      public void onAfterTxRollback(Transaction transaction) {
        afterCommit.add("rollback");
      }
    });

    for (var failed : List.of(false, true)) {
      var transaction = session.begin();
      var record = session.newInstance("GuardProbe");
      record.setProperty("key", failed ? "seed" : "new");
      record.setProperty("bytes", new byte[] {17});
      var blob = (RecordBytes) session.newBlob(new byte[] {1});
      committedBlob.set(blob);
      // This record is not in the write set, so rollback cannot unload the frame fixture.
      var framed = new EntityImpl(new ChangeableRecordId(), session);
      framed.unsetDirty();
      var frame = mock(com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame.class);
      framed.fillFromPage(1, EntityImpl.RECORD_TYPE, frame, 0, 0, 32);
      var formatted = new EntityImpl(new ChangeableRecordId(), session);
      formatted.setInternalStatus(RecordElement.STATUS.LOADED);
      var allowed = new ArrayList<Throwable>();
      var later = new ArrayList<String>();
      var rejected = new ArrayList<Throwable>();
      var outcomes = new ArrayList<Exception>();
      var helperBodies = new ArrayList<String>();
      var snapshots = new ArrayList<CallbackSnapshot>();
      var changed = new ArrayList<String>();
      var probes =
          new ArrayList<>(probes(session, transaction, record, seedRid, blob, helperBodies));
      probes.add(new Probe("format loaded entity", formatted::toString));
      var settings = new TransactionMonitoringSettings();
      settings.addTransactionListener(listener(cause -> {
        outcomes.add(cause);
        allowed.add(capture(record::getIdentity));
        allowed.add(capture(record::getVersion));
        allowed.add(capture(framed::isLazyLoad));
        allowed.add(capture(() -> record.equals(blob)));
        if (!failed) {
          allowed.add(capture(
              () -> assertThat(transaction.activeTxCount()).isEqualTo(session.activeTxCount())));
        }
        var statusBefore = transaction.getStatus();
        var dirtyBefore = record.getDirtyCounter();
        var nestingBefore = transaction.txStartCounter;
        for (var probe : probes) {
          var before = RecordState.of(record);
          var blobBefore = RecordState.of(blob);
          rejected.add(capture(probe.operation()));
          if (!before.equals(RecordState.of(record)) || !blobBefore.equals(RecordState.of(blob))) {
            changed.add(probe.name());
          }
        }
        snapshots.add(new CallbackSnapshot(statusBefore, transaction.getStatus(), dirtyBefore,
            record.getDirtyCounter(), nestingBefore, transaction.txStartCounter));
      }));
      settings.addTransactionListener(listener(cause -> later.add("later")));
      transaction.setMonitoringSettings(settings);

      Throwable commitFailure = capture(session::commit);

      assertThat(rejected).hasSize(probes.size());
      for (int i = 0; i < probes.size(); i++) {
        assertReasonOnly(rejected.get(i), probes.get(i).name());
      }
      assertThat(allowed).containsOnlyNulls();
      assertThat(framed.getPageFrame()).isSameAs(frame);
      assertThat(framed.getPageContentLength()).isEqualTo(32);
      assertThat(changed).as("record state changed before rejection").isEmpty();
      assertThat(helperBodies).isEmpty();
      var expectedStatus = failed ? FrontendTransaction.TXSTATUS.ROLLED_BACK
          : FrontendTransaction.TXSTATUS.COMMITTING;
      assertThat(snapshots).hasSize(1);
      var callbackSnapshot = snapshots.getFirst();
      assertThat(callbackSnapshot.statusBefore()).isEqualTo(expectedStatus);
      assertThat(callbackSnapshot.statusAfter()).isEqualTo(expectedStatus);
      assertThat(callbackSnapshot.dirtyAfter()).isEqualTo(callbackSnapshot.dirtyBefore());
      assertThat(callbackSnapshot.nestingAfter()).isEqualTo(callbackSnapshot.nestingBefore());
      assertThat(later).containsExactly("later");
      assertThat(outcomes).hasSize(1);
      if (failed) {
        assertThat(commitFailure).isExactlyInstanceOf(RecordDuplicatedException.class);
        assertThat(outcomes.getFirst()).isSameAs(commitFailure);
        assertThat(afterCommit).containsExactly("rollback");
      } else {
        assertThat(commitFailure).isNull();
        assertThat(outcomes.getFirst()).isNull();
        assertThat(afterBytes.getFirst()).containsExactly(1);
        assertThat(afterCommit).containsExactly("after commit 2");
      }
      assertThat(session.isTxActive()).isFalse();
      assertThat(session.begin().monitoringSettings())
          .isSameAs(TransactionMonitoringSettings.EMPTY);
      session.rollback();
      assertDurableKeys(List.of("seed", "new"));
      afterCommit.clear();
    }
  }

  @Test
  public void guardedEntriesProceedNormallyWhenNoOutcomeDispatchRuns() {
    var schema = session.getMetadata().getSchema().createClass("GuardProbe", 1);
    schema.createProperty("key", PropertyType.STRING);
    session.begin();
    var seed = session.newInstance("GuardProbe");
    seed.setProperty("key", "seed");
    session.commit();
    var transaction = session.begin();
    var record = (EntityImpl) session.load(seed.getIdentity());
    var blob = (RecordBytes) session.newBlob(new byte[] {1});
    var probes = probes(session, transaction, record, seed.getIdentity(), blob,
        new ArrayList<>());
    var guardFailures = new ArrayList<Throwable>();

    for (var probe : probes) {
      if ("session close".equals(probe.name()) || "session no-tx mode".equals(probe.name())) {
        continue;
      }
      var failure = capture(probe.operation());
      if (failure instanceof IllegalStateException && REASON.equals(failure.getMessage())) {
        guardFailures.add(failure);
      }
    }

    assertThat(guardFailures).isEmpty();
  }

  @Test
  public void uncaughtGuardFailureIsContainedAndLaterListenersAndCommitStillComplete() {
    var events = new ArrayList<String>();
    var transaction = session.begin();
    var settings = new TransactionMonitoringSettings();
    settings.addTransactionListener(listener(cause -> {
      events.add("first");
      session.begin();
    }));
    settings.addTransactionListener(listener(cause -> events.add("later")));
    transaction.setMonitoringSettings(settings);
    session.newVertex("V").setProperty("guard", "committed");
    session.registerListener(new SessionListener() {
      @Override
      public void onAfterTxCommit(Transaction completed, Map<RID, RID> updatedRids) {
        events.add("after commit " + updatedRids.size());
      }

      @Override
      public void onAfterTxRollback(Transaction completed) {
        events.add("rollback");
      }
    });

    var diagnostics = new ArrayList<LogRecord>();
    withDiagnosticHandler(diagnostics, session::commit);

    assertThat(events).containsExactly("first", "later", "after commit 1");
    assertThat(diagnostics).hasSize(1);
    assertThat(diagnostics.getFirst().getMessage()).startsWith("Write-commit listener ");
    assertThat(diagnostics.getFirst().getMessage()).doesNotContain("committed", "query");
    assertThat(diagnostics.getFirst().getThrown()).isNull();
    assertThat(session.isTxActive()).isFalse();
    assertDurableVertex("committed");
  }

  @Test
  public void listenerCanWorkOnAnotherSessionAndRestoreActivation() {
    var tx = session.begin();
    session.newVertex("V");
    var results = new ArrayList<Throwable>();
    var settings = new TransactionMonitoringSettings();
    settings.addTransactionListener(listener(cause -> results.add(capture(() -> {
      try (var other = openDatabase()) {
        other.beginReadOnly();
        other.rollback();
      } finally {
        session.activateOnCurrentThread();
      }
    }))));
    tx.setMonitoringSettings(settings);
    session.commit();
    assertThat(results).hasSize(1);
    assertThat(results.getFirst()).isNull();
  }

  @Test
  public void handleRejectsUpdatedAndDeletedPersistentIdentifiers() {
    session.begin();
    var updated = session.newVertex("V").getIdentity();
    var deleted = session.newVertex("V").getIdentity();
    session.commit();
    var tx = session.begin();
    ((EntityImpl) session.load(updated)).setProperty("revision", 2);
    session.load(deleted).delete();
    var results = new ArrayList<Throwable>();
    var settings = new TransactionMonitoringSettings();
    settings.addTransactionListener(listener(cause -> {
      results.add(capture(() -> tx.exists(updated)));
      results.add(capture(() -> tx.exists(deleted)));
    }));
    tx.setMonitoringSettings(settings);
    session.commit();
    assertThat(results).hasSize(2);
    assertReasonOnly(results.get(0), "updated persistent identifier");
    assertReasonOnly(results.get(1), "deleted persistent identifier");
  }

  @Test
  public void everyTransactionHandleEntryExceptStatusRejectsInBothOutcomes() {
    var schema = session.getMetadata().getSchema().createClass("HandleProbe", 1);
    schema.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    for (var fail : List.of(false, true)) {
      var tx = session.begin();
      session.newInstance("HandleProbe").setProperty("key", "repeat");
      var unexpected = new ArrayList<String>();
      var callbacks = new ArrayList<Boolean>();
      var settings = new TransactionMonitoringSettings();
      settings.addTransactionListener(listener(cause -> {
        callbacks.add(cause != null);
        for (var method : Transaction.class.getMethods()) {
          var args = new Object[method.getParameterCount()];
          for (int i = 0; i < args.length; i++) {
            if (method.getParameterTypes()[i] == int.class) {
              args[i] = 0;
            }
          }
          var failure = capture(() -> method.invoke(tx, args));
          if (fail && method.getName().equals("activeTxCount")) {
            if (failure == null || !(failure.getCause() instanceof TransactionException)) {
              unexpected.add("inactive handle did not report an inactive transaction");
            }
          } else if (List.of("isActive", "activeTxCount").contains(method.getName())) {
            if (failure != null) {
              unexpected.add(method.toGenericString() + " rejected status");
            }
          } else if (!(failure instanceof java.lang.reflect.InvocationTargetException)
              || !(failure.getCause() instanceof IllegalStateException rejection)
              || !REASON.equals(rejection.getMessage())) {
            unexpected.add(method.toGenericString());
          }
        }
      }));
      tx.setMonitoringSettings(settings);
      var failure = capture(session::commit);
      if (fail) {
        assertThat(failure).isExactlyInstanceOf(RecordDuplicatedException.class);
      } else {
        assertThat(failure).isNull();
      }
      assertThat(callbacks).containsExactly(fail);
      assertThat(unexpected).isEmpty();
    }
  }

  @Test
  public void dirtyFillCannotRegisterWorkDuringSuccessfulDelivery() {
    session.begin();
    var seed = session.newBlob(new byte[] {7});
    session.commit();
    var rid = seed.getIdentity();
    var tx = session.begin();
    var blob = (RecordBytes) session.load(rid);
    session.newVertex("V");
    var counts = new ArrayList<Integer>();
    var versions = new ArrayList<Long>();
    var failures = new ArrayList<Throwable>();
    var settings = new TransactionMonitoringSettings();
    settings.addTransactionListener(listener(cause -> {
      failures.add(cause);
      counts.add(tx.getEntryCount());
      versions.add(tx.getMutationVersion());
      failures.add(capture(() -> blob.fill(blob.getVersion(), new byte[] {9}, true)));
      counts.add(tx.getEntryCount());
      versions.add(tx.getMutationVersion());
    }));
    tx.setMonitoringSettings(settings);
    session.commit();
    try (var other = openDatabase()) {
      var control = other.begin();
      var fresh = (RecordBytes) other.load(rid);
      assertThat(fresh.toStream()).containsExactly(7);
      // Outside delivery, dirty fill still registers the blob as an update.
      fresh.fill(fresh.getVersion(), new byte[] {9}, true);
      assertThat(control.getEntryCount()).isOne();
      other.rollback();
    } finally {
      session.activateOnCurrentThread();
    }
    assertThat(counts).containsExactly(1, 1);
    assertThat(versions).hasSize(2);
    assertThat(versions.getLast()).isEqualTo(versions.getFirst());
    assertThat(failures).hasSize(2);
    assertThat(failures.getFirst()).isNull();
    assertReasonOnly(failures.getLast(), "dirty fill");
  }

  @Test
  public void hiddenLinkReturnsNullOutsideDeliveryAndRejectsDuringBothOutcomes() {
    var db = org.mockito.Mockito.spy(session);
    var schema = db.getMetadata().getSchema().createClass("HiddenLink", 1);
    schema.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    var failures = new ArrayList<Throwable>();
    var counts = new ArrayList<Integer>();
    for (var fail : List.of(false, true)) {
      var tx = db.begin();
      var entity = db.newInstance("HiddenLink");
      entity.setProperty("key", "repeat");
      entity.propertyAccess = new PropertyAccess(Set.of("hidden"));
      org.mockito.Mockito.clearInvocations(db);
      assertThat(entity.getLink("hidden")).isNull();
      counts.add((int) org.mockito.Mockito.mockingDetails(db).getInvocations().stream()
          .filter(call -> call.getMethod().getName().equals("checkCommitOutcomeListenerAccess"))
          .count());
      var settings = new TransactionMonitoringSettings();
      settings.addTransactionListener(
          listener(cause -> failures.add(capture(() -> entity.getLink("hidden")))));
      tx.setMonitoringSettings(settings);
      var failure = capture(db::commit);
      if (fail) {
        assertThat(failure).isExactlyInstanceOf(RecordDuplicatedException.class);
      } else {
        assertThat(failure).isNull();
      }
    }
    assertThat(failures).hasSize(2);
    failures.forEach(failure -> assertReasonOnly(failure, "hidden link"));
    assertThat(counts).containsExactly(1, 1);
  }

  @Test
  public void nullInternalPropertyNameValidatesBindingOnlyWithImplicitLazyMode() {
    session.begin();
    var record = (EntityImpl) session.newVertex("V");
    session.commit();
    assertThat(record.<Object>getPropertyInternal(null, false)).isNull();
    assertThat(capture(() -> record.getPropertyInternal(null)))
        .isExactlyInstanceOf(DatabaseException.class).hasMessageContaining("not bound");
  }

  @Test
  public void completedHandleRejectsNestingCount() {
    var handle = session.begin();
    session.commit();
    assertThat(capture(handle::activeTxCount)).isExactlyInstanceOf(TransactionException.class);
  }

  @Test
  public void firstSchemaPropertyReadChecksOnceRegardlessOfHeaderLength() {
    var db = org.mockito.Mockito.spy(session);
    var reads = new int[1];
    org.mockito.Mockito.doAnswer(call -> {
      reads[0]++;
      return call.callRealMethod();
    }).when(db).checkCommitOutcomeListenerAccess();
    var counts = new ArrayList<Integer>();
    for (int size : List.of(1, 20)) {
      var name = "Header" + size;
      var schema = db.getMetadata().getSchema().createClass(name, 1);
      for (int i = 0; i < size; i++) {
        schema.createProperty("field" + i, PropertyType.INTEGER);
      }
      db.begin();
      var inserted = db.newInstance(name);
      for (int i = 0; i < size; i++) {
        inserted.setProperty("field" + i, i, PropertyType.INTEGER);
      }
      var entries = inserted.getRawEntries().stream().toList();
      var last = entries.getLast().getKey();
      // The binary writer uses the schema identifier only when the entry carries a property.
      for (var entry : entries) {
        entry.getValue().property = schema.getProperty(entry.getKey());
      }
      db.commit();
      db.beginReadOnly();
      var loaded = (EntityImpl) db.load(inserted.getIdentity());
      reads[0] = 0;
      assertThat(loaded.<Integer>getProperty(last)).isEqualTo(entries.getLast().getValue().value);
      counts.add(reads[0]);
      db.rollback();
    }
    assertThat(counts).containsExactly(1, 1);
  }

  @Test
  public void loadRefreshesStaleCachedInstanceWithOneAdmissionRead() {
    var db = org.mockito.Mockito.spy(session);
    db.begin();
    var inserted = db.newVertex("V");
    inserted.setProperty("revision", 1);
    db.commit();
    var rid = inserted.getIdentity();
    db.beginReadOnly();
    try {
      var cached = (EntityImpl) db.load(rid);
      assertThat(cached.<Integer>getProperty("revision")).isEqualTo(1);
      try (var other = openDatabase()) {
        other.begin();
        var update = (EntityImpl) other.load(rid);
        update.setProperty("revision", 2);
        other.commit();
      }
      db.activateOnCurrentThread();
      var reads = new int[1];
      org.mockito.Mockito.doAnswer(call -> {
        reads[0]++;
        return call.callRealMethod();
      }).when(db).checkCommitOutcomeListenerAccess();

      var fresh = db.computeWithFreshCommittedReads(() -> (EntityImpl) db.load(rid));
      var loadReads = reads[0];
      assertThat(fresh).isSameAs(cached);
      assertThat(fresh.<Integer>getProperty("revision")).isEqualTo(2);
      assertThat(loadReads).as("marker reads during one session load").isEqualTo(1);
    } finally {
      db.rollback();
    }
  }

  @Test
  public void admissionReadCountsForScalarAndSessionOperations() {
    var db = org.mockito.Mockito.spy(session);
    var counts = new java.util.LinkedHashMap<String, Integer>();
    var counter = new int[1];
    org.mockito.Mockito.doAnswer(call -> {
      counter[0]++;
      return call.callRealMethod();
    }).when(db).checkCommitOutcomeListenerAccess();
    db.begin();
    counts.put("begin", counter[0]);
    var entity = db.newVertex("V");
    entity.setProperty("key", 1);
    db.commit();
    db.begin();
    var rid = entity.getIdentity();
    counter[0] = 0;
    var loaded = (EntityImpl) db.load(rid);
    counts.put("load", counter[0]);
    counter[0] = 0;
    db.exists(rid);
    counts.put("exists", counter[0]);
    loaded.getProperty("key");
    counter[0] = 0;
    loaded.getProperty("key");
    counts.put("read", counter[0]);
    counter[0] = 0;
    loaded.setProperty("key", 2);
    counts.put("change", counter[0]);
    db.rollback();
    counter[0] = 0;
    try (var query = db.query("select 1")) {
      counts.put("query", counter[0]);
    }
    db.rollback();
    assertThat(counts).isEqualTo(Map.of(
        "begin", 1, "load", 1, "exists", 1, "read", 1, "change", 1, "query", 1));
  }

  private static void withDiagnosticHandler(List<LogRecord> diagnostics, Runnable body) {
    var logger = Logger.getLogger(FrontendTransactionImpl.class.getName());
    var previousLevel = logger.getLevel();
    var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        if (record.getMessage().startsWith("Write-commit listener ")) {
          diagnostics.add(record);
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    logger.setLevel(Level.ALL);
    logger.addHandler(handler);
    try {
      body.run();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }
  }

  private void assertDurableVertex(String value) {
    session.beginReadOnly();
    try (var rows = session.query("select from V where guard = ?", value)) {
      assertThat(rows.hasNext()).isTrue();
    } finally {
      session.rollback();
    }
  }

  private List<Probe> probes(DatabaseSessionEmbedded database, FrontendTransactionImpl transaction,
      EntityImpl record, RID seedRid, RecordBytes blob, List<String> helperBodies) {
    var baseRecord = mock(RecordAbstract.class,
        withSettings().useConstructor(new ChangeableRecordId(), database)
            .defaultAnswer(CALLS_REAL_METHODS));
    var context = new com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext(database);
    var plan = new com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan(context);
    return List.of(
        new Probe("initialize", () -> database.init(null, null)),
        new Probe("explicit begin", database::begin),
        new Probe("implicit read begin", database::beginReadOnly),
        new Probe("record load", () -> database.load(seedRid)),
        new Probe("record exists", () -> database.exists(seedRid)),
        new Probe("session record exists", () -> database.executeExists(seedRid)),
        new Probe("record browse", () -> database.browseClass("GuardProbe")),
        new Probe("record create", () -> database.newInstance("GuardProbe")),
        new Probe("record internal create", database::newInternalInstance),
        new Probe("record edge create", () -> database.newEdge(null, null, "E")),
        new Probe("record regular edge create", () -> database.newRegularEdge("E", null, null)),
        new Probe("record internal edge create", () -> database.newEdgeInternal("E")),
        new Probe("embedded entity create", database::newEmbeddedEntity),
        new Probe("named embedded entity create",
            () -> database.newEmbeddedEntity("GuardProbe")),
        new Probe("vertex create", () -> database.newVertex("V")),
        new Probe("record JSON create", () -> database.createOrLoadEntityFromJson(
            "{\"@class\":\"GuardProbe\",\"key\":\"json\"}")),
        new Probe("record schema browse", () -> database.browseClass(
            database.getMetadata().getSchema().getClass("GuardProbe"))),
        new Probe("record browse collection", () -> database.browseCollection("GuardProbe")),
        new Probe("schema embedded entity create", () -> database.newEmbeddedEntity(
            database.getMetadata().getSchema().getClass("GuardProbe"))),
        new Probe("record blob create", database::newBlob),
        new Probe("record blob content create", () -> database.newBlob(new byte[] {1})),
        new Probe("property read", () -> record.getProperty("key")),
        new Probe("property set", () -> record.setProperty("probe", true)),
        new Probe("property remove", () -> record.removeProperty("key")),
        new Probe("record JSON update", () -> record.updateFromJSON("{}")),
        new Probe("record JSON options update", () -> record.updateFromJSON("{}", "")),
        new Probe("record JSON reload update", () -> record.updateFromJSON("{}", true)),
        new Probe("record JSON stream update", () -> record.updateFromJSON(
            new java.io.ByteArrayInputStream(new byte[0]))),
        new Probe("record dirty counter", () -> record.setDirty(2)),
        new Probe("record content changed", () -> record.setContentChanged(false)),
        new Probe("record JSON export", record::toJSON),
        new Probe("record JSON format export", () -> record.toJSON("class")),
        new Probe("record JSON stream export",
            () -> record.toJSON("class", new java.io.ByteArrayOutputStream())),
        new Probe("record JSON output stream",
            () -> record.toJSON(new java.io.ByteArrayOutputStream())),
        new Probe("record serialization", record::toStream),
        new Probe("base record serialization", baseRecord::toStream),
        new Probe("record delete", record::delete),
        new Probe("blob input update", () -> blob.fromInputStream(new java.io.ByteArrayInputStream(
            new byte[] {2}))),
        new Probe("blob read", blob::toStream),
        new Probe("blob output", () -> blob.toOutputStream(new java.io.ByteArrayOutputStream())),
        new Probe("transaction load", () -> transaction.load(seedRid)),
        new Probe("transaction exists", () -> transaction.exists(seedRid)),
        new Probe("transaction record create", () -> transaction.newEntity("GuardProbe")),
        new Probe("transaction delete", () -> transaction.delete(record)),
        new Probe("transaction query", () -> {
          try (var rows = transaction.query("select from GuardProbe")) {
            rows.hasNext();
          }
        }),
        new Probe("transaction query with parameters", () -> {
          try (var rows = transaction.query("select from GuardProbe", Map.of())) {
            rows.hasNext();
          }
        }),
        new Probe("transaction execute", () -> {
          try (var rows = transaction.execute("select from GuardProbe")) {
            rows.hasNext();
          }
        }),
        new Probe("transaction command", () -> transaction.command("select from GuardProbe")),
        new Probe("transaction script", () -> {
          try (var rows = transaction.computeScript("sql", "select 1")) {
            rows.hasNext();
          }
        }),
        new Probe("transaction named script", () -> {
          try (var rows = transaction.computeScript("sql", "select 1", Map.of())) {
            rows.hasNext();
          }
        }),
        new Probe("transaction commit", transaction::commit),
        new Probe("transaction rollback", transaction::rollback),
        new Probe("session SQL query", () -> {
          try (var rows = database.query("select from GuardProbe")) {
            rows.hasNext();
          }
        }),
        new Probe("session execute", () -> {
          try (var rows = database.execute("select from GuardProbe")) {
            rows.hasNext();
          }
        }),
        new Probe("session named query", () -> {
          try (var rows = database.query("select from GuardProbe", Map.of())) {
            rows.hasNext();
          }
        }),
        new Probe("execution-plan query", () -> database.query(plan, Map.of())),
        new Probe("session command", () -> database.command("select from GuardProbe")),
        new Probe("session command with parameters",
            () -> database.command("select from GuardProbe", Map.of())),
        new Probe("session SQL script", () -> database.executeSQLScript("select 1")),
        new Probe("session named SQL script",
            () -> database.executeSQLScript("select 1", Map.of())),
        new Probe("session compute script", () -> {
          try (var rows = database.computeScript("sql", "select 1")) {
            rows.hasNext();
          }
        }),
        new Probe("session schema mutation", () -> database.getMetadata().getSchema()
            .createClass("CallbackSchemaProbe", 1)),
        new Probe("session no-tx mode", database::setNoTxMode),
        new Probe("bound property presence", () -> record.hasProperty("key")),
        new Probe("bound property type", () -> record.getPropertyType("key")),
        new Probe("bound map", () -> record.toMap(false)),
        new Probe("detach", record::detach),
        new Probe("on-load bytes", () -> record.getPropertyOnLoadValue("bytes")),
        new Probe("blob dirty", blob::setDirtyNoChanged),
        new Probe("lazy flag", () -> record.setLazyLoad(false)),
        new Probe("bulk update", () -> record.updateFromMap(Map.of("@rid", "#123:456"))),
        new Probe("equals identifier", () -> record.equals(seedRid)),
        new Probe("transaction local exists", () -> transaction.exists(record.getIdentity())),
        new Probe("transaction bound load", () -> transaction.loadOrNull(record)),
        new Probe("transaction collection", transaction::newEmbeddedList),
        new Probe("session transaction helper",
            () -> database.executeInTx(tx -> helperBodies.add("execute"))),
        new Probe("session compute helper", () -> database.computeInTx(tx -> {
          helperBodies.add("compute");
          return null;
        })),
        new Probe("session batch iterator helper", () -> database.executeInTxBatches(
            List.of("batch").iterator(), 1, (tx, value) -> helperBodies.add("batch iterator"))),
        new Probe("session batch default iterator helper", () -> database.executeInTxBatches(
            List.of("batch").iterator(), (tx, value) -> helperBodies.add("batch default"))),
        new Probe("session batch iterable helper", () -> database.executeInTxBatches(
            List.of("batch"), (tx, value) -> {
              helperBodies.add("batch iterable");
            })),
        new Probe("session batch stream helper", () -> database.executeInTxBatches(
            java.util.stream.Stream.of("batch"), (tx, value) -> helperBodies.add("batch stream"))),
        new Probe("session batch stream-sized helper", () -> database.executeInTxBatches(
            java.util.stream.Stream.of("batch"), 1,
            (tx, value) -> helperBodies.add("batch stream sized"))),
        new Probe("session batch internal iterator helper",
            () -> database.executeInTxBatchesInternal(
                List.of("batch").iterator(), 1,
                (tx, value) -> helperBodies.add("batch internal"))),
        new Probe("session batch internal default helper",
            () -> database.executeInTxBatchesInternal(List.of("batch").iterator(),
                (tx, value) -> helperBodies.add("batch internal default"))),
        new Probe("session batch internal stream helper",
            () -> database.executeInTxBatchesInternal(java.util.stream.Stream.of("batch"),
                (tx, value) -> helperBodies.add("batch stream internal"))),
        new Probe("session batch helper", () -> database.executeInTxBatches(
            List.of("batch"), 1, (tx, value) -> helperBodies.add("batch"))),
        new Probe("session for-each iterator consumer", () -> database.forEachInTx(
            List.of("entry").iterator(), (tx, value) -> {
              helperBodies.add("for-each consumer");
            })),
        new Probe("session for-each iterable consumer", () -> database.forEachInTx(
            List.of("entry"), (tx, value) -> {
              helperBodies.add("for-each iterable");
            })),
        new Probe("session for-each stream consumer", () -> database.forEachInTx(
            java.util.stream.Stream.of("entry"), (tx, value) -> {
              helperBodies.add("for-each stream");
            })),
        new Probe("session for-each iterable helper", () -> database.forEachInTx(
            List.of("entry"), (tx, value) -> {
              helperBodies.add("for-each iterable helper");
              return true;
            })),
        new Probe("session for-each stream helper", () -> database.forEachInTx(
            java.util.stream.Stream.of("entry"), (tx, value) -> {
              helperBodies.add("for-each stream helper");
              return true;
            })),
        new Probe("session for-each helper", () -> database.forEachInTx(
            List.of("entry").iterator(), (tx, value) -> {
              helperBodies.add("for-each");
              return true;
            })),
        new Probe("session commit", database::commit),
        new Probe("session rollback", database::rollback),
        new Probe("session close", database::close));
  }

  private static TransactionMetricsListener listener(Consumer<Exception> callback) {
    return new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        callback.accept(null);
      }

      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        callback.accept(cause);
      }
    };
  }

  private static Throwable capture(Operation operation) {
    try {
      operation.run();
      return null;
    } catch (Throwable failure) {
      return failure;
    }
  }

  private static void assertReasonOnly(Throwable failure, String operation) {
    assertThat(failure).as(operation).isExactlyInstanceOf(IllegalStateException.class);
    assertThat(failure.getMessage()).as(operation).isEqualTo(REASON);
    assertThat(failure.getCause()).as(operation).isNull();
    assertThat(failure.getSuppressed()).as(operation).isEmpty();
  }

  private void assertDurableKeys(List<String> expected) {
    session.beginReadOnly();
    try (var rows = session.query("select key from GuardProbe")) {
      assertThat(rows.stream().map(row -> (String) row.getProperty("key")))
          .containsExactlyInAnyOrderElementsOf(expected);
    } finally {
      session.rollback();
    }
  }
}
