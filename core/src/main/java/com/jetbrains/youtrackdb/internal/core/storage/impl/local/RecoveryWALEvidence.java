package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache.extractFileId;

import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.OperationUnitRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog.ProofStatus;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Committed file evidence from one retained WAL range, without page-file access.
 * The caller retains the WAL and replays only the returned inclusive bounds.
 */
record RecoveryWALEvidence(LogSequenceNumber start, LogSequenceNumber readableEnd,
    Set<Integer> pageZeroFiles, Map<Integer, LogSequenceNumber> deletions,
    Set<Long> partialLeadingUnits) {

  RecoveryWALEvidence {
    pageZeroFiles = Set.copyOf(pageZeroFiles);
    deletions = Map.copyOf(deletions);
    partialLeadingUnits = Set.copyOf(partialLeadingUnits);
  }

  /**
   * Reads the immutable pre-open extent from start. A non-null end limits the range inclusively.
   * A broken suffix is a normal end only after unclean shutdown and completed negative lookahead.
   * maxRecordBytes has the same encoded and expanded size contract as the WAL proof reader.
   */
  static RecoveryWALEvidence collect(WriteAheadLog wal, LogSequenceNumber start,
      LogSequenceNumber end, boolean uncleanShutdown, int maxRecordBytes) throws ReadFailure {
    var pending = new HashMap<Long, Unit>();
    var allocations = new HashSet<Integer>();
    var deletions = new HashMap<Integer, LogSequenceNumber>();
    var partial = new HashSet<Long>();
    LogSequenceNumber last = null;
    try {
      var reader = wal.openProofReader(start, maxRecordBytes);
      while (true) {
        // One record preserves the exact consumed prefix even if a decoder throws from next().
        var batch = reader.next(1);
        for (var record : batch.records()) {
          var position = record.getLsn();
          if (end != null && position.compareTo(end) > 0) {
            return new RecoveryWALEvidence(start, last, allocations, deletions, partial);
          }
          last = position;
          if (record instanceof AtomicUnitStartRecord begin) {
            var unit = new Unit();
            unit.started = true;
            pending.put(begin.getOperationUnitId(), unit);
          } else if (record instanceof AtomicUnitEndRecord finish) {
            var unit = pending.remove(finish.getOperationUnitId());
            if (unit != null) {
              if (unit.started) {
                allocations.addAll(unit.allocations);
              } else {
                partial.add(finish.getOperationUnitId());
              }
              unit.deletions.forEach((id, lsn) -> deletions.merge(id, lsn,
                  (left, right) -> left.compareTo(right) >= 0 ? left : right));
            }
          } else if (record instanceof OperationUnitRecord operation) {
            var unit =
                pending.computeIfAbsent(operation.getOperationUnitId(), ignored -> new Unit());
            if (record instanceof PageAllocatedWALRecord allocation
                && allocation.getPageIndex() == 0) {
              unit.allocations.add(extractFileId(allocation.getFileId()));
            } else if (record instanceof FileDeletedWALRecord deletion) {
              unit.deletions.put(extractFileId(deletion.getFileId()), position);
            }
          }
          if (end != null && position.compareTo(end) == 0) {
            return new RecoveryWALEvidence(start, last, allocations, deletions, partial);
          }
        }
        if (batch.status() == ProofStatus.REACHED_END
            || (batch.status() == ProofStatus.BROKEN_PAGE
                && uncleanShutdown && !batch.readablePageFollows())) {
          return new RecoveryWALEvidence(start, last, allocations, deletions, partial);
        }
        if (batch.status() != ProofStatus.MORE) {
          var cause = reader.failureCause();
          if (cause == null) {
            cause = batch.error();
          }
          if (cause == null) {
            cause = new IOException("WAL evidence stopped with " + batch.status()
                + " at " + batch.position());
          }
          throw new ReadFailure(batch.position(), last, cause);
        }
      }
    } catch (ReadFailure failure) {
      throw failure;
    } catch (RuntimeException failure) {
      throw new ReadFailure(null, last, failure);
    }
  }

  private static final class Unit {
    private boolean started;
    private final Set<Integer> allocations = new HashSet<>();
    private final Map<Integer, LogSequenceNumber> deletions = new HashMap<>();
  }

  /** No partial evidence escapes a failed scan. The original cause remains attached. */
  static final class ReadFailure extends IOException {
    private final LogSequenceNumber failedPosition;
    private final LogSequenceNumber lastReadablePosition;

    private ReadFailure(LogSequenceNumber failedPosition, LogSequenceNumber lastReadablePosition,
        Throwable cause) {
      super("Cannot read WAL evidence at " + failedPosition + ", last readable record "
          + lastReadablePosition, cause);
      this.failedPosition = failedPosition;
      this.lastReadablePosition = lastReadablePosition;
    }

    LogSequenceNumber failedPosition() {
      return failedPosition;
    }

    LogSequenceNumber lastReadablePosition() {
      return lastReadablePosition;
    }
  }
}
