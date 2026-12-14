package com.jetbrains.youtrackdb.internal.core.index.engine.v1;

import com.jetbrains.youtrackdb.internal.core.config.IndexEngineData;
import com.jetbrains.youtrackdb.internal.core.index.engine.EquiDepthHistogram;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexHistogramManager;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexStatistics;
import com.jetbrains.youtrackdb.internal.core.index.engine.V1IndexEngine;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import java.io.IOException;
import javax.annotation.Nullable;

public interface BTreeIndexEngine extends V1IndexEngine {

  // Negative versions in persisted definitions refer to this format, not the latest format.
  int IMPLICIT_VERSION = 4;
  int LAZY_PAGES_VERSION = 5;

  /**
   * The engine's stable, never-reused file base id: every storage-component name of the engine's
   * file family derives from it ({@code ie_<fileBaseId>}), so the logical index name keys no
   * file. Used by the storage's failed-commit cleanup arms to locate surviving engine files
   * without parsing names. Also owns the in-memory snapshot-history namespace and the
   * B-tree GC history identity. Counts and histograms use the separate registry slot.
   */
  int getFileBaseId();

  /** Checks data files before reading counts during disk open or restore. */
  void loadForDiskOpen(IndexEngineData data, AtomicOperation atomicOperation);

  /** Returns the histogram manager, or null if not yet initialized. */
  @Nullable IndexHistogramManager getHistogramManager();

  /** Sets (or clears) the histogram manager for this engine. */
  void setHistogramManager(@Nullable IndexHistogramManager histogramManager);

  @Nullable @Override
  default IndexStatistics getStatistics() {
    var mgr = getHistogramManager();
    return mgr != null ? mgr.getStatistics() : null;
  }

  @Nullable @Override
  default EquiDepthHistogram getHistogram() {
    var mgr = getHistogramManager();
    return mgr != null ? mgr.getHistogram() : null;
  }

  /**
   * Builds the initial histogram from the current B-tree contents.
   * Called after index creation + population (rebuild), or during migration.
   *
   * <p>Each engine implementation knows how to obtain the sorted key stream,
   * total count, and null count from its internal B-tree structures.
   *
   * @param atomicOperation current atomic operation for page I/O
   */
  void buildInitialHistogram(AtomicOperation atomicOperation) throws IOException;

  /**
   * Returns the approximate number of null entries in the index. O(1) read
   * from a maintained counter, recalibrated by {@link #buildInitialHistogram}
   * and {@code load()}.
   *
   * @param atomicOperation current atomic operation (unused, kept for API
   *     compatibility)
   */
  long getNullCount(AtomicOperation atomicOperation);

  /**
   * Returns the approximate total number of entries (including nulls). O(1)
   * read from a maintained counter, recalibrated by
   * {@link #buildInitialHistogram} and {@code load()}.
   *
   * @param atomicOperation current atomic operation (unused, kept for API
   *     compatibility)
   */
  long getTotalCount(AtomicOperation atomicOperation);

  /**
   * Adjusts the approximate total entry count by the given delta. Called by
   * {@code AbstractStorage.applyIndexCountDeltas()} after a successful commit.
   */
  void addToApproximateEntriesCount(long delta);

  /**
   * Adjusts the approximate null entry count by the given delta. Called by
   * {@code AbstractStorage.applyIndexCountDeltas()} after a successful commit.
   */
  void addToApproximateNullCount(long delta);

  /**
   * Persists the accumulated count deltas to the BTree entry point page(s)
   * within the given atomic operation. Called by
   * {@code AbstractStorage.persistIndexCountDeltas()} inside the commit's WAL
   * atomic operation, between {@code commitIndexes()} and
   * {@code endTxCommit()}.
   *
   * <p>Each engine implementation maps the total/null deltas to its underlying
   * tree(s). Single-value applies {@code totalDelta} to its single tree.
   * Multi-value splits: {@code totalDelta - nullDelta} to svTree,
   * {@code nullDelta} to nullTree.
   *
   * @param atomicOperation current atomic operation for WAL-protected page I/O
   * @param totalDelta net change to total visible entry count
   * @param nullDelta net change to null-key visible entry count
   */
  void persistCountDelta(AtomicOperation atomicOperation, long totalDelta, long nullDelta);
}
