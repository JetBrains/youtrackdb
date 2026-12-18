package com.jetbrains.youtrackdb.internal.core.index.engine.v1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.id.TombstoneRID;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.index.engine.EquiDepthHistogram;
import com.jetbrains.youtrackdb.internal.core.index.engine.HistogramDeltaHolder;
import com.jetbrains.youtrackdb.internal.core.index.engine.HistogramSnapshot;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexHistogramManager;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexStatistics;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.CellBTreeSingleValue;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Tests for histogram manager wiring in B-tree index engines (Step 5).
 *
 * <p>Verifies that put/remove/delete/close/clear operations correctly
 * delegate to the histogram manager when one is set, and that operations
 * work normally when no manager is set.
 *
 * <p>After snapshot isolation, single-value engines wrap every user key
 * into a {@link CompositeKey} with an appended version timestamp before
 * storing it in the B-tree. The version comes from
 * {@link AtomicOperation#getCommitTs()} (mocked to return {@code 1L} in
 * the fixture). For example, user key {@code "key1"} becomes
 * {@code CompositeKey("key1", 1L)}.
 */
public class BTreeEngineHistogramWiringTest {

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value engine: put() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_put_insert_callsOnPutWithWasInsertTrue() throws IOException {
    // Given a single-value engine with a histogram manager and a B-tree
    // that returns true (key was newly inserted)
    var fixture = new SingleValueFixture();
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(true);

    // When put is called
    boolean result = fixture.engine.put(fixture.op, "key1", new RecordId(1, 1));

    // Then it returns true and calls onPut with wasInsert=true
    assertTrue(result);
    verify(fixture.manager).onPut(fixture.op, "key1", true, true, new CompositeKey("key1", 1L),
        fixture.sbTree);
  }

  @Test
  public void changedEntriesPassThePhysicalKeyToHistogramClassification() throws IOException {
    var single = new SingleValueFixture();
    var multi = new MultiValueFixture();
    var rid = new RecordId(1, 2);
    var singleKey = new CompositeKey("key1", 1L);
    var multiKey = new CompositeKey("key1", rid, 1L);
    when(single.sbTree.put(any(), any(), any())).thenReturn(true);
    when(multi.svTree.put(any(), any(), any())).thenReturn(true);
    when(single.sbTree.iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any()))
        .thenAnswer(inv -> Stream.empty())
        .thenAnswer(inv -> Stream.of(new RawPair<>(singleKey, rid)));
    when(multi.svTree.iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any()))
        .thenAnswer(inv -> Stream.empty())
        .thenAnswer(inv -> Stream.of(new RawPair<>(multiKey, rid)));

    assertTrue(single.engine.put(single.op, "key1", rid));
    assertTrue(single.engine.remove(single.op, "key1"));
    assertTrue(multi.engine.put(multi.op, "key1", rid));
    assertTrue(multi.engine.remove(multi.op, "key1", rid));

    verify(single.manager).onPut(single.op, "key1", true, true, singleKey, single.sbTree);
    verify(single.manager).onRemove(single.op, "key1", true, new CompositeKey("key1"),
        single.sbTree);
    verify(multi.manager).onPut(multi.op, "key1", false, true, multiKey, multi.svTree);
    verify(multi.manager).onRemove(multi.op, "key1", false, new CompositeKey("key1", rid),
        multi.svTree);
  }

  @Test
  public void singleValue_put_update_callsOnPutWithWasInsertFalse() throws IOException {
    // Given a B-tree that returns false (key existed, value updated)
    var fixture = new SingleValueFixture();
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(false);

    // When put is called
    boolean result = fixture.engine.put(fixture.op, "key1", new RecordId(1, 1));

    // Then it returns false and calls onPut with wasInsert=false
    assertFalse(result);
    verify(fixture.manager).onPut(fixture.op, "key1", true, false, new CompositeKey("key1", 1L),
        fixture.sbTree);
  }

  @Test
  public void singleValue_put_replacesLiveEntryWithoutChangingStatistics() {
    var fixture = new SingleValueFixture();
    var oldRid = new RecordId(1, 1);
    when(fixture.sbTree.iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any()))
        .thenAnswer(inv -> Stream.of(new RawPair<>(new CompositeKey(42, 0L), oldRid)));
    var holder = new HistogramDeltaHolder();
    when(fixture.op.getOrCreateHistogramDeltas()).thenReturn(holder);
    var manager = spy(statisticsManager(fixture.storage, fixture.engine.getId(), true));
    fixture.engine.setHistogramManager(manager);

    assertTrue(fixture.engine.put(fixture.op, 42, new RecordId(1, 2)));
    verify(fixture.sbTree).iterateEntriesBetween(any(), eq(true), any(), eq(true),
        eq(true), eq(fixture.op));
    holder.getDeltas().values().forEach(manager::applyDelta);
    assertUnchangedStatistics(manager);
    verify(manager, never()).classifyChange(any(), any(), any());
  }

  @Test
  public void singleValue_put_nullKey_callsOnPutWithNullKey() throws IOException {
    // Given a B-tree that accepts a null key insert.
    // convertToCompositeKey(null) produces CompositeKey(null), then
    // addKey(1L) yields CompositeKey(null, 1L).
    var fixture = new SingleValueFixture();
    when(fixture.sbTree.put(
        any(), eq(new CompositeKey((Object) null, 1L)), any(RID.class)))
        .thenReturn(true);

    // When put is called with a null key
    fixture.engine.put(fixture.op, null, new RecordId(1, 1));

    // Then onPut is called with the null key
    verify(fixture.manager).onPut(fixture.op, null, true, true, new CompositeKey((Object) null, 1L),
        fixture.sbTree);
  }

  @Test
  public void singleValue_put_noManager_worksNormally() throws IOException {
    // Given a single-value engine without a histogram manager
    var fixture = new SingleValueFixture();
    fixture.engine.setHistogramManager(null);
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(true);

    // When put is called
    boolean result = fixture.engine.put(fixture.op, "key1", new RecordId(1, 1));

    // Then it still returns the correct value from the B-tree
    assertTrue(result);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value engine: validatedPut() wiring
  //
  // After snapshot isolation, validatedPut() no longer delegates to
  // sbTree.validatedPut(). Instead it runs the full
  // iterateEntriesBetween → remove → validate → put flow inline.
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_validatedPut_insert_callsOnPutWithWasInsertTrue()
      throws IOException {
    // Given no existing entry (iterateEntriesBetween returns empty stream
    // by default) and sbTree.put returns true
    var fixture = new SingleValueFixture();
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(true);

    // When validatedPut is called
    var validator = mock(
        com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.class);
    boolean result =
        fixture.engine.validatedPut(fixture.op, "key1", new RecordId(1, 1), validator);

    // Then onPut is called with wasInsert=true
    assertTrue(result);
    verify(fixture.manager).onPut(fixture.op, "key1", true, true, new CompositeKey("key1", 1L),
        fixture.sbTree);
  }

  @Test
  public void singleValue_validatedPut_existingEntry_reportsNoLiveCountChange()
      throws IOException {
    // Given an existing entry in the B-tree (simulates update scenario).
    // With SI, the old versioned entry is removed and a new one is inserted.
    var fixture = new SingleValueFixture();
    var existingKey = new CompositeKey("key1", 0L);
    var existingRid = new RecordId(2, 2);
    when(fixture.sbTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenAnswer(
            inv -> Stream.of(new RawPair<>(existingKey, existingRid)));
    when(fixture.sbTree.remove(any(), eq(existingKey))).thenReturn(existingRid);
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(true);

    // When validatedPut is called with a validator that accepts the change
    var validator = mock(
        com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.class);
    boolean result =
        fixture.engine.validatedPut(fixture.op, "key1", new RecordId(1, 1), validator);

    // Replacing the stored version does not add a live entry.
    assertTrue(result);
    var order = inOrder(fixture.sbTree, validator);
    order.verify(fixture.sbTree).iterateEntriesBetween(any(), eq(true), any(), eq(true),
        eq(true), eq(fixture.op));
    order.verify(validator).validate("key1", existingRid, new RecordId(1, 1));
    verify(fixture.manager).onPut(fixture.op, "key1", true, false, new CompositeKey("key1", 1L),
        fixture.sbTree);
  }

  @Test
  public void singleValue_validatedPut_ignored_doesNotCallOnPut()
      throws IOException {
    // Given an existing entry in the B-tree and a validator that returns
    // IGNORE. The engine calls the validator at the engine level (not
    // delegated to sbTree.validatedPut) with the captured removedRID.
    var fixture = new SingleValueFixture();
    var existingKey = new CompositeKey("key1", 0L);
    var existingRid = new RecordId(2, 2);
    when(fixture.sbTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(existingKey, existingRid)));

    var validator = mock(
        com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.class);
    when(validator.validate(any(), any(), any()))
        .thenReturn(
            com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.IGNORE);

    // When validatedPut is called
    boolean result =
        fixture.engine.validatedPut(fixture.op, "key1", new RecordId(1, 1), validator);

    // Then onPut is NOT called — validator returned IGNORE, no B-tree modification
    assertFalse(result);
    verify(fixture.manager, never()).onPut(any(), any(), anyBoolean(), anyBoolean(), any(), any());
    verify(fixture.manager, never()).classifyChange(any(), any(), any());
  }

  @Test
  public void singleValue_validatedPut_noManager_worksNormally() throws IOException {
    // Given no histogram manager
    var fixture = new SingleValueFixture();
    fixture.engine.setHistogramManager(null);
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(true);

    var validator = mock(
        com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.class);
    boolean result =
        fixture.engine.validatedPut(fixture.op, "key1", new RecordId(1, 1), validator);

    assertTrue(result);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value engine: remove() wiring
  //
  // After snapshot isolation, remove() uses iterateEntriesBetween to find
  // the existing entry, removes it, and inserts a TombstoneRID marker
  // with a new version key.
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_remove_success_callsOnRemove() throws IOException {
    // Given a B-tree with an existing entry that can be found and removed
    var fixture = new SingleValueFixture();
    var existingKey = new CompositeKey("key1", 0L);
    var existingRid = new RecordId(1, 1);
    when(fixture.sbTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(existingKey, existingRid)));
    when(fixture.sbTree.remove(any(), eq(existingKey))).thenReturn(existingRid);
    // Tombstone insertion
    when(fixture.sbTree.put(any(), any(CompositeKey.class), any(RID.class)))
        .thenReturn(true);

    // When remove is called
    boolean result = fixture.engine.remove(fixture.op, "key1");

    // Then onRemove is called with isSingleValue=true
    assertTrue(result);
    var order = inOrder(fixture.sbTree, fixture.manager);
    order.verify(fixture.sbTree).iterateEntriesBetween(any(), eq(true), any(), eq(true),
        eq(true), eq(fixture.op));
    order.verify(fixture.sbTree).remove(fixture.op, existingKey);
    order.verify(fixture.manager).onRemove(fixture.op, "key1", true, new CompositeKey("key1"),
        fixture.sbTree);
  }

  @Test
  public void singleValue_remove_notFound_doesNotCallOnRemove() throws IOException {
    // Given an empty B-tree where iterateEntriesBetween returns no entries
    var fixture = new SingleValueFixture();
    when(fixture.sbTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.empty());

    // When remove is called
    boolean result = fixture.engine.remove(fixture.op, "key1");

    // The direct miss neither notifies the manager nor requests a tree lock.
    assertFalse(result);
    verify(fixture.manager, never()).onRemove(any(), any(), anyBoolean(), any(), any());
    verify(fixture.manager, never()).classifyChange(any(), any(), any());
    verify(fixture.sbTree, never()).acquireAtomicExclusiveLock(fixture.op);
  }

  @Test
  public void singleValue_remove_nullKey_callsOnRemoveWithNull() throws IOException {
    // Given an existing null-keyed entry. With SI, null keys use the same
    // path as non-null: iterateEntriesBetween → remove → tombstone.
    var fixture = new SingleValueFixture();
    var existingKey = new CompositeKey((Object) null, 0L);
    var existingRid = new RecordId(1, 1);
    when(fixture.sbTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(existingKey, existingRid)));
    when(fixture.sbTree.remove(any(), eq(existingKey))).thenReturn(existingRid);
    when(fixture.sbTree.put(any(), any(CompositeKey.class), any(RID.class)))
        .thenReturn(true);

    // When remove is called with null key
    boolean result = fixture.engine.remove(fixture.op, null);

    // Then onRemove is called with null key
    assertTrue(result);
    verify(fixture.manager).onRemove(fixture.op, null, true, new CompositeKey((Object) null),
        fixture.sbTree);
  }

  @Test
  public void singleValue_remove_noManager_worksNormally() throws IOException {
    // Given no histogram manager, with an existing entry
    var fixture = new SingleValueFixture();
    fixture.engine.setHistogramManager(null);
    var existingKey = new CompositeKey("key1", 0L);
    var existingRid = new RecordId(1, 1);
    when(fixture.sbTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(existingKey, existingRid)));
    when(fixture.sbTree.remove(any(), eq(existingKey))).thenReturn(existingRid);
    when(fixture.sbTree.put(any(), any(CompositeKey.class), any(RID.class)))
        .thenReturn(true);

    // When remove is called
    boolean result = fixture.engine.remove(fixture.op, "key1");

    // Then it still returns the correct result
    assertTrue(result);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value engine: delete() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_delete_callsDeleteStatsFile() throws IOException {
    // Given a single-value engine with a histogram manager
    var fixture = new SingleValueFixture();

    // When delete is called
    fixture.engine.delete(fixture.op);

    var order = inOrder(fixture.manager, fixture.sbTree);
    order.verify(fixture.manager).announceIndexDelete();
    order.verify(fixture.sbTree).acquireAtomicExclusiveLock(fixture.op);
    order.verify(fixture.sbTree).delete(fixture.op);
    order.verify(fixture.manager).deleteStatsFile(fixture.op);
  }

  @Test
  public void singleValue_delete_treeFailureWithdrawsNoticeAndSkipsStatsDeletion()
      throws IOException {
    var fixture = new SingleValueFixture();
    var withdraw = mock(Runnable.class);
    var failure = new IllegalStateException("test tree delete failure");
    when(fixture.manager.announceIndexDelete()).thenReturn(withdraw);
    doThrow(failure).when(fixture.sbTree).delete(fixture.op);

    assertSame(failure,
        assertThrows(IllegalStateException.class, () -> fixture.engine.delete(fixture.op)));

    var order = inOrder(fixture.manager, fixture.sbTree, withdraw);
    order.verify(fixture.manager).announceIndexDelete();
    order.verify(fixture.sbTree).delete(fixture.op);
    order.verify(withdraw).run();
    verify(fixture.manager, never()).deleteStatsFile(fixture.op);
  }

  @Test
  public void singleValue_delete_noManager_worksNormally() {
    // Given no histogram manager
    var fixture = new SingleValueFixture();
    fixture.engine.setHistogramManager(null);

    // When delete is called — no exception
    fixture.engine.delete(fixture.op);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value engine: close() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_close_callsCloseStatsFile() {
    // Given a single-value engine with a histogram manager
    var fixture = new SingleValueFixture();

    // When close is called
    fixture.engine.close();

    var order = inOrder(fixture.manager, fixture.sbTree);
    order.verify(fixture.manager).announceIndexClose();
    order.verify(fixture.sbTree).close();
    order.verify(fixture.manager).closeStatsFile();
  }

  @Test
  public void singleValue_close_treeFailureWithdrawsNoticeAndSkipsStatsClose() {
    var fixture = new SingleValueFixture();
    var withdraw = mock(Runnable.class);
    var failure = new IllegalStateException("test tree close failure");
    when(fixture.manager.announceIndexClose()).thenReturn(withdraw);
    doThrow(failure).when(fixture.sbTree).close();

    assertSame(failure, assertThrows(IllegalStateException.class, fixture.engine::close));

    var order = inOrder(fixture.manager, fixture.sbTree, withdraw);
    order.verify(fixture.manager).announceIndexClose();
    order.verify(fixture.sbTree).close();
    order.verify(withdraw).run();
    verify(fixture.manager, never()).closeStatsFile();
  }

  @Test
  public void singleValue_close_noManager_worksNormally() {
    // Given no histogram manager
    var fixture = new SingleValueFixture();
    fixture.engine.setHistogramManager(null);

    // When close is called — no exception
    fixture.engine.close();
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value engine: clear() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_clear_callsResetOnClear() throws IOException {
    // Given a single-value engine with a histogram manager
    var fixture = new SingleValueFixture();

    // When clear is called
    fixture.engine.clear(fixture.storage, fixture.op);

    // Then resetOnClear is called
    verify(fixture.manager).resetOnClear(fixture.op);
  }

  @Test
  public void singleValue_clear_noManager_worksNormally() {
    // Given no histogram manager
    var fixture = new SingleValueFixture();
    fixture.engine.setHistogramManager(null);

    // When clear is called — no exception
    fixture.engine.clear(fixture.storage, fixture.op);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value engine: put() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void multiValue_put_nonNullKey_callsOnPutWithWasInsertTrue() throws IOException {
    // Given a multi-value engine with a histogram manager where B-tree reports insert
    var fixture = new MultiValueFixture();
    when(fixture.svTree.put(any(), any(CompositeKey.class), any(RID.class)))
        .thenReturn(true);

    // When put is called with a non-null key
    boolean result = fixture.engine.put(fixture.op, "key1", new RecordId(1, 1));

    // Then wasInsert propagates from B-tree and isSingleValue=false
    assertTrue(result);
    verify(fixture.manager).onPut(fixture.op, "key1", false, true,
        new CompositeKey("key1", new RecordId(1, 1), 1L), fixture.svTree);
  }

  @Test
  public void multiValue_put_replacesLiveEntryWithoutChangingStatistics() {
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    when(fixture.svTree.iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any()))
        .thenAnswer(inv -> Stream.of(new RawPair<>(new CompositeKey(42, rid, 0L), rid)));
    var holder = new HistogramDeltaHolder();
    when(fixture.op.getOrCreateHistogramDeltas()).thenReturn(holder);
    var manager = spy(statisticsManager(fixture.storage, fixture.engine.getId(), false));
    fixture.engine.setHistogramManager(manager);

    assertTrue(fixture.engine.put(fixture.op, 42, rid));
    verify(fixture.svTree).iterateEntriesBetween(any(), eq(true), any(), eq(true),
        eq(true), eq(fixture.op));
    holder.getDeltas().values().forEach(manager::applyDelta);
    assertUnchangedStatistics(manager);
    verify(manager, never()).classifyChange(any(), any(), any());
  }

  @Test
  public void multiValue_put_nullKey_callsOnPutWithNullKey() throws IOException {
    // Given a multi-value engine with a histogram manager where null-tree reports insert
    var fixture = new MultiValueFixture();
    when(fixture.nullTree.put(any(), any(), any(RID.class)))
        .thenReturn(true);

    // When put is called with a null key
    boolean result = fixture.engine.put(fixture.op, null, new RecordId(1, 1));

    // Then onPut is called with null key, isSingleValue=false, wasInsert=true
    assertTrue(result);
    verify(fixture.manager).onPut(fixture.op, null, false, true,
        new CompositeKey(new RecordId(1, 1), 1L), fixture.nullTree);
  }

  @Test
  public void multiValue_put_noManager_worksNormally() throws IOException {
    // Given no histogram manager, B-tree reports insert
    var fixture = new MultiValueFixture();
    fixture.engine.setHistogramManager(null);
    when(fixture.svTree.put(any(), any(CompositeKey.class), any(RID.class)))
        .thenReturn(true);

    // When put is called
    boolean result = fixture.engine.put(fixture.op, "key1", new RecordId(1, 1));

    // Then it still succeeds
    assertTrue(result);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value engine: remove() wiring
  //
  // After snapshot isolation, multi-value remove for null keys uses
  // iterateEntriesBetween → remove → put(tombstone) flow, similar to
  // single-value. The key is CompositeKey(NULL_KEY_SENTINEL, rid).
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void multiValue_remove_nullKey_success_callsOnRemove() throws IOException {
    // Given a multi-value engine where the null-tree has an existing entry
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    var existingKey = new CompositeKey(Long.MIN_VALUE, rid, 0L);
    when(fixture.nullTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(existingKey, rid)));
    when(fixture.nullTree.remove(any(), eq(existingKey))).thenReturn(rid);
    when(fixture.nullTree.put(any(), any(CompositeKey.class), any(RID.class)))
        .thenReturn(true);

    // When remove is called with a null key
    boolean result = fixture.engine.remove(fixture.op, null, rid);

    // Then onRemove is called with null key
    assertTrue(result);
    verify(fixture.manager).onRemove(fixture.op, null, false, new CompositeKey(rid),
        fixture.nullTree);
  }

  @Test
  public void multiValue_remove_nullKey_notFound_doesNotCallOnRemove()
      throws IOException {
    // Given a null-tree where no matching entry is found
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    when(fixture.nullTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.empty());

    // When remove is called
    boolean result = fixture.engine.remove(fixture.op, null, rid);

    // Then onRemove is NOT called
    assertFalse(result);
    verify(fixture.manager, never()).onRemove(any(), any(), anyBoolean(), any(), any());
    verify(fixture.manager, never()).classifyChange(any(), any(), any());
  }

  @Test
  public void multiValue_remove_noManager_worksNormally() throws IOException {
    // Given no histogram manager, null-tree has an existing entry
    var fixture = new MultiValueFixture();
    fixture.engine.setHistogramManager(null);
    var rid = new RecordId(1, 1);
    var existingKey = new CompositeKey(Long.MIN_VALUE, rid, 0L);
    when(fixture.nullTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(existingKey, rid)));
    when(fixture.nullTree.remove(any(), eq(existingKey))).thenReturn(rid);
    when(fixture.nullTree.put(any(), any(CompositeKey.class), any(RID.class)))
        .thenReturn(true);

    // When remove is called
    boolean result = fixture.engine.remove(fixture.op, null, rid);

    // Then it still succeeds
    assertTrue(result);
  }

  @Test
  public void multiValue_remove_nonNullKey_success_callsOnRemove() throws IOException {
    // Given a multi-value engine with a svTree that returns entries
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    var compositeKey = new CompositeKey("key1", rid, 0L);
    // Mock the iterateEntriesBetween to return one entry matching the composite
    when(fixture.svTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(compositeKey, rid)));
    // Mock successful removal and tombstone insertion
    when(fixture.svTree.remove(any(), any())).thenReturn(rid);
    when(fixture.svTree.put(any(), any(CompositeKey.class), any(RID.class))).thenReturn(true);

    // When remove is called with a non-null key
    boolean result = fixture.engine.remove(fixture.op, "key1", rid);

    // Then onRemove is called with the original key (not composite)
    assertTrue(result);
    var order = inOrder(fixture.svTree, fixture.manager);
    order.verify(fixture.svTree).iterateEntriesBetween(any(), eq(true), any(), eq(true),
        eq(true), eq(fixture.op));
    order.verify(fixture.svTree).remove(fixture.op, compositeKey);
    order.verify(fixture.manager).onRemove(fixture.op, "key1", false, new CompositeKey("key1", rid),
        fixture.svTree);
  }

  @Test
  public void multiValue_remove_nonNullKey_notFound_doesNotCallOnRemove() {
    // Given an svTree that returns an empty stream (no matching entries)
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    when(fixture.svTree.iterateEntriesBetween(
        any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.empty());

    // When remove is called
    boolean result = fixture.engine.remove(fixture.op, "key1", rid);

    // The direct miss neither notifies the manager nor requests a tree lock.
    assertFalse(result);
    verify(fixture.manager, never()).onRemove(any(), any(), anyBoolean(), any(), any());
    verify(fixture.manager, never()).classifyChange(any(), any(), any());
    verify(fixture.svTree, never()).acquireAtomicExclusiveLock(fixture.op);
    verify(fixture.nullTree, never()).acquireAtomicExclusiveLock(fixture.op);
  }

  @Test
  public void multiValue_remove_absentNullEntryDoesNotRequestATreeLock() {
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    var prefix = new CompositeKey(rid);
    when(fixture.nullTree.iterateEntriesBetween(prefix, true, prefix, true, true, fixture.op))
        .thenReturn(Stream.empty());

    assertFalse(fixture.engine.remove(fixture.op, null, rid));

    verify(fixture.nullTree).iterateEntriesBetween(prefix, true, prefix, true, true, fixture.op);
    verifyNoMoreInteractions(fixture.nullTree, fixture.svTree);
    verify(fixture.manager, never()).onRemove(any(), any(), anyBoolean(), any(), any());
    verify(fixture.manager, never()).classifyChange(any(), any(), any());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value engine: delete() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void multiValue_delete_callsDeleteStatsFile() throws IOException {
    // Given a multi-value engine with a histogram manager
    var fixture = new MultiValueFixture();

    // When delete is called
    fixture.engine.delete(fixture.op);

    var order = inOrder(fixture.manager, fixture.svTree);
    order.verify(fixture.manager).announceIndexDelete();
    order.verify(fixture.svTree).acquireAtomicExclusiveLock(fixture.op);
    order.verify(fixture.svTree).delete(fixture.op);
    order.verify(fixture.manager).deleteStatsFile(fixture.op);
  }

  @Test
  public void multiValue_delete_treeFailureWithdrawsNoticeAndSkipsStatsDeletion()
      throws IOException {
    var fixture = new MultiValueFixture();
    var withdraw = mock(Runnable.class);
    var failure = new IllegalStateException("test tree delete failure");
    when(fixture.manager.announceIndexDelete()).thenReturn(withdraw);
    doThrow(failure).when(fixture.svTree).delete(fixture.op);

    assertSame(failure,
        assertThrows(IllegalStateException.class, () -> fixture.engine.delete(fixture.op)));

    var order = inOrder(fixture.manager, fixture.svTree, withdraw);
    order.verify(fixture.manager).announceIndexDelete();
    order.verify(fixture.svTree).delete(fixture.op);
    order.verify(withdraw).run();
    verify(fixture.manager, never()).deleteStatsFile(fixture.op);
  }

  @Test
  public void multiValue_delete_locksEmptyMainBeforePopulatedNullTree() throws IOException {
    var f = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    var key = new CompositeKey(rid, 0L);
    when(f.nullTree.size(f.op)).thenReturn(1L, 0L);
    when(f.nullTree.firstKey(f.op)).thenReturn(key);
    when(f.nullTree.lastKey(f.op)).thenReturn(key);
    when(f.nullTree.iterateEntriesBetween(key, true, key, true, true, f.op))
        .thenReturn(Stream.of(new RawPair<>(key, rid)));
    when(f.nullTree.remove(f.op, key)).thenReturn(rid);

    f.engine.delete(f.op);

    var order = inOrder(f.svTree, f.nullTree, f.manager);
    order.verify(f.manager).announceIndexDelete();
    order.verify(f.svTree).acquireAtomicExclusiveLock(f.op);
    order.verify(f.nullTree).acquireAtomicExclusiveLock(f.op);
    order.verify(f.svTree).size(f.op);
    order.verify(f.nullTree).size(f.op);
    order.verify(f.nullTree).firstKey(f.op);
    order.verify(f.nullTree).lastKey(f.op);
    order.verify(f.nullTree).iterateEntriesBetween(key, true, key, true, true, f.op);
    order.verify(f.nullTree).remove(f.op, key);
    // Check the size after removal and again at the next loop condition.
    order.verify(f.nullTree, times(2)).size(f.op);
    order.verify(f.svTree).delete(f.op);
    order.verify(f.nullTree).delete(f.op);
    order.verify(f.manager).deleteStatsFile(f.op);
    verifyNoMoreInteractions(f.svTree, f.nullTree, f.manager);
  }

  @Test
  public void multiValue_delete_noManager_worksNormally() {
    // Given no histogram manager
    var fixture = new MultiValueFixture();
    fixture.engine.setHistogramManager(null);

    // When delete is called — no exception
    fixture.engine.delete(fixture.op);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value engine: close() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void multiValue_close_callsCloseStatsFile() {
    // Given a multi-value engine with a histogram manager
    var fixture = new MultiValueFixture();

    // When close is called
    fixture.engine.close();

    var order = inOrder(fixture.manager, fixture.svTree, fixture.nullTree);
    order.verify(fixture.manager).announceIndexClose();
    order.verify(fixture.svTree).close();
    order.verify(fixture.nullTree).close();
    order.verify(fixture.manager).closeStatsFile();
  }

  @Test
  public void multiValue_close_treeFailureWithdrawsNoticeAndSkipsStatsClose() {
    var fixture = new MultiValueFixture();
    var withdraw = mock(Runnable.class);
    var failure = new IllegalStateException("test tree close failure");
    when(fixture.manager.announceIndexClose()).thenReturn(withdraw);
    doThrow(failure).when(fixture.nullTree).close();

    assertSame(failure, assertThrows(IllegalStateException.class, fixture.engine::close));

    var order = inOrder(fixture.manager, fixture.svTree, fixture.nullTree, withdraw);
    order.verify(fixture.manager).announceIndexClose();
    order.verify(fixture.svTree).close();
    order.verify(fixture.nullTree).close();
    order.verify(withdraw).run();
    verify(fixture.manager, never()).closeStatsFile();
  }

  @Test
  public void multiValue_close_noManager_worksNormally() {
    // Given no histogram manager
    var fixture = new MultiValueFixture();
    fixture.engine.setHistogramManager(null);

    // When close is called — no exception
    fixture.engine.close();
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value engine: clear() wiring
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void multiValue_clear_callsResetOnClear() throws IOException {
    // Given a multi-value engine with a histogram manager
    var fixture = new MultiValueFixture();

    // When clear is called
    fixture.engine.clear(fixture.storage, fixture.op);

    // Then resetOnClear is called
    verify(fixture.manager).resetOnClear(fixture.op);
  }

  @Test
  public void multiValue_clear_noManager_worksNormally() {
    // Given no histogram manager
    var fixture = new MultiValueFixture();
    fixture.engine.setHistogramManager(null);

    // When clear is called — no exception
    fixture.engine.clear(fixture.storage, fixture.op);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Histogram manager error propagation
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_put_histogramFailure_propagatesException()
      throws IOException {
    // Given a histogram manager that throws on onPut
    var fixture = new SingleValueFixture();
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(true);
    doThrow(new RuntimeException("histogram error"))
        .when(fixture.manager).onPut(any(), any(), anyBoolean(), anyBoolean(), any(), any());

    // When put is called, the exception propagates (histogram failure is
    // not silently swallowed — it should be visible to the caller)
    var ex = assertThrows(RuntimeException.class,
        () -> fixture.engine.put(fixture.op, "key1", new RecordId(1, 1)));
    assertEquals("histogram error", ex.getMessage());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // BTreeIndexEngine.getHistogramManager() interface compliance
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void bTreeIndexEngine_getHistogramManager_isSatisfiedBySingleValue() {
    // The BTreeIndexEngine interface declares getHistogramManager()
    var fixture = new SingleValueFixture();
    BTreeIndexEngine iface = fixture.engine;
    // Must compile and work via the interface
    var mgr = iface.getHistogramManager();
    assertTrue(mgr instanceof IndexHistogramManager);
  }

  @Test
  public void bTreeIndexEngine_getHistogramManager_isSatisfiedByMultiValue() {
    var fixture = new MultiValueFixture();
    BTreeIndexEngine iface = fixture.engine;
    var mgr = iface.getHistogramManager();
    assertTrue(mgr instanceof IndexHistogramManager);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // V1IndexEngine.put() return type change
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void v1IndexEngine_put_returnsBoolean() throws IOException {
    // Verify the interface contract: V1IndexEngine.put() returns boolean
    var fixture = new SingleValueFixture();
    when(fixture.sbTree.put(any(), eq(new CompositeKey("key1", 1L)), any(RID.class)))
        .thenReturn(true);

    // Call via the V1IndexEngine interface
    boolean result =
        ((com.jetbrains.youtrackdb.internal.core.index.engine.V1IndexEngine) fixture.engine)
            .put(fixture.op, "key1", new RecordId(1, 1));
    assertTrue(result);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Fixtures — delegated to BTreeEngineTestFixtures
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void singleValue_put_restoredEntryCountsAsAddition() {
    var fixture = new SingleValueFixture();
    var rid = new RecordId(1, 1);
    when(fixture.sbTree.iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(new CompositeKey(42, 0L), new TombstoneRID(rid))));
    observeStatistics(fixture.storage, fixture.engine, fixture.op, true);
    var manager = fixture.engine.getHistogramManager();
    var writeKey = new CompositeKey(42, 1L);

    assertTrue(fixture.engine.put(fixture.op, 42, rid));

    verify(manager).onPut(fixture.op, 42, true, true, writeKey, fixture.sbTree);
    verify(manager).classifyChange(42, writeKey, fixture.sbTree);
  }

  @Test
  public void multiValue_put_restoredEntryCountsAsAddition() {
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    when(fixture.svTree.iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any()))
        .thenReturn(Stream.of(new RawPair<>(new CompositeKey(42, rid, 0L),
            new TombstoneRID(rid))));
    observeStatistics(fixture.storage, fixture.engine, fixture.op, false);
    var manager = fixture.engine.getHistogramManager();
    var writeKey = new CompositeKey(42, rid, 1L);

    assertTrue(fixture.engine.put(fixture.op, 42, rid));

    verify(manager).onPut(fixture.op, 42, false, true, writeKey, fixture.svTree);
    verify(manager).classifyChange(42, writeKey, fixture.svTree);
  }

  @Test
  public void singleValue_put_identicalSameTransactionEntryDoesNotWriteOrChangeStatistics() {
    var fixture = new SingleValueFixture();
    var rid = new RecordId(1, 1);
    var prefix = CompositeKey.asCompositeKey(42);
    var holder = observeStatistics(fixture.storage, fixture.engine, fixture.op, true);
    stubExistingEntry(fixture.sbTree, fixture.op, prefix, 1L, rid);

    assertFalse(fixture.engine.put(fixture.op, 42, rid));

    assertNoWriteOrStatisticsChange(fixture.sbTree, fixture.op, prefix,
        fixture.engine.getHistogramManager(), holder);
  }

  @Test
  public void singleValue_remove_liveEntryClassifiesItsPhysicalKeyAndTree() {
    var fixture = new SingleValueFixture();
    var rid = new RecordId(1, 1);
    var prefix = CompositeKey.asCompositeKey(42);
    observeStatistics(fixture.storage, fixture.engine, fixture.op, true);
    stubExistingEntry(fixture.sbTree, fixture.op, prefix, 0L, rid);

    assertTrue(fixture.engine.remove(fixture.op, 42));

    verify(fixture.engine.getHistogramManager()).classifyChange(42, prefix, fixture.sbTree);
  }

  @Test
  public void singleValue_remove_tombstoneDoesNotWriteOrChangeStatistics() {
    var fixture = new SingleValueFixture();
    var rid = new RecordId(1, 1);
    var prefix = CompositeKey.asCompositeKey(42);
    var holder = observeStatistics(fixture.storage, fixture.engine, fixture.op, true);
    stubExistingEntry(fixture.sbTree, fixture.op, prefix, 0L, new TombstoneRID(rid));

    assertFalse(fixture.engine.remove(fixture.op, 42));

    assertNoWriteOrStatisticsChange(fixture.sbTree, fixture.op, prefix,
        fixture.engine.getHistogramManager(), holder);
  }

  @Test
  public void multiValue_put_identicalSameTransactionEntryDoesNotWriteOrChangeStatistics() {
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    var prefix = new CompositeKey(42, rid);
    var holder = observeStatistics(fixture.storage, fixture.engine, fixture.op, false);
    stubExistingEntry(fixture.svTree, fixture.op, prefix, 1L, rid);

    assertFalse(fixture.engine.put(fixture.op, 42, rid));

    assertNoWriteOrStatisticsChange(fixture.svTree, fixture.op, prefix,
        fixture.engine.getHistogramManager(), holder);
  }

  @Test
  public void multiValue_remove_liveEntryClassifiesItsPhysicalKeyAndTree() {
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    var prefix = new CompositeKey(42, rid);
    observeStatistics(fixture.storage, fixture.engine, fixture.op, false);
    stubExistingEntry(fixture.svTree, fixture.op, prefix, 0L, rid);

    assertTrue(fixture.engine.remove(fixture.op, 42, rid));

    verify(fixture.engine.getHistogramManager()).classifyChange(42, prefix, fixture.svTree);
  }

  @Test
  public void multiValue_remove_tombstoneDoesNotWriteOrChangeStatistics() {
    var fixture = new MultiValueFixture();
    var rid = new RecordId(1, 1);
    var prefix = new CompositeKey(42, rid);
    var holder = observeStatistics(fixture.storage, fixture.engine, fixture.op, false);
    stubExistingEntry(fixture.svTree, fixture.op, prefix, 0L, new TombstoneRID(rid));

    assertFalse(fixture.engine.remove(fixture.op, 42, rid));

    assertNoWriteOrStatisticsChange(fixture.svTree, fixture.op, prefix,
        fixture.engine.getHistogramManager(), holder);
  }

  private static HistogramDeltaHolder observeStatistics(
      AbstractStorage storage, BTreeIndexEngine engine, AtomicOperation op, boolean singleValue) {
    var holder = new HistogramDeltaHolder();
    when(op.getOrCreateHistogramDeltas()).thenReturn(holder);
    engine.setHistogramManager(spy(statisticsManager(storage, engine.getId(), singleValue)));
    return holder;
  }

  private static void stubExistingEntry(CellBTreeSingleValue<CompositeKey> tree,
      AtomicOperation op, CompositeKey prefix, long version, RID value) {
    var storedKey = new CompositeKey(prefix, version);
    when(tree.iterateEntriesBetween(prefix, true, prefix, true, true, op))
        .thenReturn(Stream.of(new RawPair<>(storedKey, value)));
  }

  private static void assertNoWriteOrStatisticsChange(CellBTreeSingleValue<CompositeKey> tree,
      AtomicOperation op, CompositeKey prefix, IndexHistogramManager manager,
      HistogramDeltaHolder holder) {
    verify(tree).iterateEntriesBetween(prefix, true, prefix, true, true, op);
    verifyNoMoreInteractions(tree);
    holder.getDeltas().values().forEach(manager::applyDelta);
    assertUnchangedStatistics(manager);
    verify(manager, never()).classifyChange(any(), any(), any());
    verify(manager, never()).onPut(any(), any(), anyBoolean(), eq(true), any(), any());
    verify(manager, never()).onRemove(any(), any(), anyBoolean(), any(), any());
  }

  private static IndexHistogramManager statisticsManager(
      AbstractStorage storage, int engineId, boolean singleValue) {
    var cache = new ConcurrentHashMap<Integer, HistogramSnapshot>();
    var histogram = new EquiDepthHistogram(1, new Comparable<?>[] {0, 100}, new long[] {10},
        new long[] {10}, 10, null, 0);
    cache.put(engineId, new HistogramSnapshot(new IndexStatistics(10, 10, 0), histogram,
        0, 10, 0, false, null, false));
    var factory = storage.getComponentsFactory().binarySerializerFactory;
    return new IndexHistogramManager(storage, "stats", engineId, singleValue, cache,
        IntegerSerializer.INSTANCE, factory, IntegerSerializer.ID);
  }

  private static void assertUnchangedStatistics(IndexHistogramManager manager) {
    assertEquals(10, manager.getStatistics().totalCount());
    assertEquals(0, manager.getStatistics().nullCount());
    assertEquals(10, manager.getHistogram().frequencies()[0]);
    assertEquals(0, manager.getSnapshot().mutationsSinceRebalance());
  }

  private static class SingleValueFixture
      extends BTreeEngineTestFixtures.SingleValueFixture {
  }

  private static class MultiValueFixture
      extends BTreeEngineTestFixtures.MultiValueFixture {
  }
}
