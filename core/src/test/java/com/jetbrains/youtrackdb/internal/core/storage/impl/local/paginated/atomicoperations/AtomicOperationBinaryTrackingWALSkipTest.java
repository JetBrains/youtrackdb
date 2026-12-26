package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.types.ModifiableBoolean;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileCreatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.UpdatePageRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALChanges;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.WriteableWALRecord;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Test;

/**
 * Verifies commitChanges() behavior for durable and non-durable files:
 * (a) pure non-durable operations produce no WAL records at all,
 * (b) mixed operations produce WAL records only for the durable subset,
 * (c) durable pages must have PageOperations flushed before commit
 *     (StorageException guard for missing registration),
 * (d) commitChanges flushes unflushed pending ops for standalone atomic operations.
 */
public class AtomicOperationBinaryTrackingWALSkipTest {

  private static final int STORAGE_ID = 1;
  private static final int PAGE_SIZE =
      DurablePage.MAX_PAGE_SIZE_BYTES;

  private ReadCache readCache;
  private WriteCache writeCache;
  private WriteAheadLog wal;
  private List<WriteableWALRecord> loggedRecords;
  private AtomicInteger lsnCounter;
  private AtomicLong fileIdCounter;

  @Before
  public void setUp() throws IOException {
    readCache = mock(ReadCache.class);
    writeCache = mock(WriteCache.class);
    when(writeCache.getStorageName()).thenReturn("test-storage");
    wal = mock(WriteAheadLog.class);
    loggedRecords = new ArrayList<>();
    lsnCounter = new AtomicInteger(1);
    fileIdCounter = new AtomicLong(100);

    // Capture all WAL records logged via wal.log() and set the LSN on
    // the record (as the real WriteAheadLog implementation does).
    when(wal.log(any(WriteableWALRecord.class))).thenAnswer(invocation -> {
      var record = invocation.getArgument(0, WriteableWALRecord.class);
      loggedRecords.add(record);
      var lsn = new LogSequenceNumber(0, lsnCounter.getAndIncrement());
      record.setLsn(lsn);
      return lsn;
    });

    // Capture start record
    when(wal.logAtomicOperationStartRecord(anyBoolean(), anyLong()))
        .thenAnswer(invocation -> {
          loggedRecords.add(null); // placeholder for start record
          return new LogSequenceNumber(0, lsnCounter.getAndIncrement());
        });

    when(wal.end()).thenAnswer(inv -> new LogSequenceNumber(0, lsnCounter.get()));
  }

  /**
   * Only the final durable drop logs a deletion and receives the exact unit end position.
   */
  @Test
  public void deleteDurableFileProducesWALRecordLayout31() throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    var op = createOperation();

    long existingFileId = composeFileId(10, STORAGE_ID);
    when(writeCache.isNonDurable(existingFileId)).thenReturn(false);
    when(writeCache.fileNameById(existingFileId))
        .thenReturn("durable-existing.dat");

    var reused = composeFileId(11, STORAGE_ID);
    when(writeCache.fileNameById(reused)).thenReturn("reused.dat");
    op.deleteFile(reused);
    assertThat(op.addFile("reused.dat", false)).isEqualTo(reused);
    op.deleteFile(existingFileId);
    assertThat(op.addFile("durable-existing.dat", false)).isEqualTo(existingFileId);
    op.deleteFile(existingFileId);

    var endLsn = op.commitChanges(42L, wal);

    var deletedRecords = loggedRecords.stream()
        .filter(r -> r instanceof FileDeletedWALRecord)
        .toList();
    assertThat(deletedRecords).hasSize(1);
    assertThat(((FileDeletedWALRecord) deletedRecords.get(0)).getFileId())
        .isEqualTo(existingFileId);
    assertThat(loggedRecords.getLast()).isInstanceOf(AtomicUnitEndRecord.class);
    assertThat(endLsn).isEqualTo(loggedRecords.getLast().getLsn());
    verify(readCache).deleteFile(existingFileId, writeCache, endLsn);
    verify(readCache, never()).deleteFile(existingFileId, writeCache);
    verify(readCache, never()).deleteFile(eq(reused), eq(writeCache), any());
  }

  /** Cancelling a new durable file never sends a file deletion to the read cache at commit. */
  @Test
  public void createAndCancelDurableFileDoesNotDeleteFromCacheAtCommitLayout31()
      throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    var op = createOperationWithWAL();
    long fileId = composeFileId(12, STORAGE_ID);
    when(writeCache.bookFileIdWithOwnership("cancelled.dat", null, false))
        .thenReturn(new WriteCache.FileBooking(fileId, () -> {
        }));
    assertThat(op.addFile("cancelled.dat", false)).isEqualTo(fileId);
    op.deleteFile(fileId);

    op.commitChanges(42L, wal);

    verify(readCache, never()).deleteFile(eq(fileId), any());
    verify(readCache, never()).deleteFile(eq(fileId), any(), any());
  }

  @Test
  public void repeatedCancellationKeepsLoggedEagerDeleteWithoutDispatchingHide()
      throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    var op = createOperationWithWAL();
    long fileId = composeFileId(12, STORAGE_ID);
    when(writeCache.bookFileIdWithOwnership("cancelled.dat", null, false))
        .thenReturn(new WriteCache.FileBooking(fileId, () -> {
        }));
    assertThat(op.addFile("cancelled.dat", false)).isEqualTo(fileId);
    op.deleteFile(fileId);
    op.deleteFile(fileId);

    op.commitChanges(42L, wal);

    assertThat(loggedRecords.stream().filter(FileDeletedWALRecord.class::isInstance)
        .map(FileDeletedWALRecord.class::cast).map(FileDeletedWALRecord::getFileId).toList())
        .containsExactly(fileId);
    verify(readCache).deleteFile(fileId, writeCache);
    verify(readCache, never()).deleteFile(eq(fileId), any(), any());
  }

  private AtomicOperationBinaryTracking createOperation() {
    return createOperation(null);
  }

  private AtomicOperationBinaryTracking createOperationWithWAL() {
    return createOperation(wal);
  }

  private AtomicOperationBinaryTracking createOperation(WriteAheadLog walRef) {
    var snapshot =
        new AtomicOperationsSnapshot(0, 100, new LongOpenHashSet(), 100);
    return new AtomicOperationBinaryTracking(
        readCache, writeCache, walRef, STORAGE_ID,
        snapshot,
        new ConcurrentSkipListMap<>(),
        new ConcurrentSkipListMap<>(),
        new AtomicLong(),
        new ConcurrentSkipListMap<>(),
        new ConcurrentSkipListMap<>(),
        new AtomicLong());
  }

  /**
   * A pure non-durable operation (only non-durable file creation + page changes)
   * must not produce any WAL records: no start, no FileCreatedWALRecord,
   * no UpdatePageRecord, no end. Returns null txEndLsn.
   */
  @Test
  public void pureNonDurableOperationProducesNoWALRecords()
      throws IOException {
    var op = createOperation();
    long fileId = setupNewFileWithPage(op, "nd-file.dat", true);

    var ndCacheEntry = createCacheEntryWithBuffer(fileId, 0);
    when(readCache.loadOrAddForWrite(eq(fileId), anyLong(), any(), anyBoolean(), any()))
        .thenReturn(ndCacheEntry);

    var result = op.commitChanges(42L, wal);

    // No WAL records at all — not even a start record
    assertThat(loggedRecords).isEmpty();
    assertThat(result).isNull();
    verify(wal, never()).logAtomicOperationStartRecord(anyBoolean(), anyLong());
    verify(wal, never()).log(any());

    // Cache application still happens for non-durable pages
    verify(readCache).loadOrAddForWrite(eq(fileId), anyLong(), any(), anyBoolean(), isNull());
    // endLSN must NOT be set on non-durable cache entries
    verify(ndCacheEntry, never()).setEndLSN(any());
  }

  /**
   * A durable page with WAL changes but no PageOperation registration (changeLSN
   * not set by flushPendingOperations) must cause commitChanges to throw
   * StorageException. This is the safety guard that catches missing PageOperation
   * registration for any page type.
   */
  @Test
  public void durablePageWithoutPageOpsThrowsStorageException() throws IOException {
    var op = createOperation();
    long fileId = setupNewFileWithPage(op, "durable-file.dat", false);

    assertThatThrownBy(() -> op.commitChanges(42L, wal))
        .isInstanceOf(StorageException.class)
        .hasMessageContaining("missing PageOperation registration")
        .hasMessageContaining("Durable page");
  }

  /**
   * A durable-only operation with properly flushed PageOperations must produce
   * the WAL unit: start record, PageOperation (flushed at component boundary),
   * FileCreatedWALRecord, PageAllocatedWALRecord, AtomicUnitEndRecord.
   * No UpdatePageRecord is produced.
   */
  @Test
  public void durableOperationWithFlushedPageOpsProducesCorrectWALUnit()
      throws IOException {
    var op = createOperationWithWAL();
    long fileId = setupNewDurableFileWithFlushedOps(op, "durable-file.dat");

    mockLoadOrAddForWrite(fileId, 0);

    var result = op.commitChanges(42L, wal);

    // Every dependent page retains the exact atomic-unit start, even with later WAL appends.
    verify(readCache)
        .loadOrAddForWrite(
            eq(fileId), eq(0L), eq(writeCache), anyBoolean(),
            eq(new LogSequenceNumber(0, 1)));

    // The allocation precedes the end, even though page operations were flushed earlier.
    assertThat(loggedRecords).hasSize(5);
    assertThat(loggedRecords.get(0)).isNull(); // start record placeholder
    assertThat(loggedRecords.get(1)).isInstanceOf(PageOperation.class);
    assertThat(((PageOperation) loggedRecords.get(1)).getFileId()).isEqualTo(fileId);
    assertThat(loggedRecords.get(2)).isInstanceOf(FileCreatedWALRecord.class);
    assertThat(loggedRecords.get(3)).isInstanceOf(PageAllocatedWALRecord.class);
    assertThat(((PageAllocatedWALRecord) loggedRecords.get(3)).getPageIndex()).isZero();
    assertThat(((PageAllocatedWALRecord) loggedRecords.get(3)).getFileId()).isEqualTo(fileId);
    assertThat(loggedRecords.get(4)).isInstanceOf(AtomicUnitEndRecord.class);
    assertThat(loggedRecords.stream().filter(r -> r instanceof UpdatePageRecord).count())
        .isZero();
    assertThat(result).isEqualTo(loggedRecords.get(4).getLsn());
  }

  /** Identity-aware caches omit creation records, but commit still starts and ends page WAL. */
  @Test
  public void identityAwareCreationStartsWalBeforePageZeroWithoutCreationRecord()
      throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    var op = createOperationWithWAL();
    long fileId = setupNewFileWithPage(op, "identity.dat", false);
    var pageOp = mock(PageOperation.class, CALLS_REAL_METHODS);
    when(pageOp.getFileId()).thenReturn(fileId);
    when(pageOp.getPageIndex()).thenReturn(0L);
    op.registerPageOperation(fileId, 0, pageOp);
    mockLoadOrAddForWrite(fileId, 0);

    var end = op.commitChanges(42L, wal);

    assertThat(loggedRecords).hasSize(4);
    assertThat(loggedRecords.get(0)).isNull(); // start record placeholder
    assertThat(loggedRecords.get(1)).isSameAs(pageOp);
    assertThat(loggedRecords.get(2)).isInstanceOf(PageAllocatedWALRecord.class);
    var allocation = (PageAllocatedWALRecord) loggedRecords.get(2);
    assertThat(allocation.getPageIndex()).isZero();
    assertThat(allocation.getFileId()).isEqualTo(fileId);
    assertThat(loggedRecords.get(3)).isInstanceOf(AtomicUnitEndRecord.class);
    assertThat(end).isEqualTo(loggedRecords.get(3).getLsn());
    verify(wal, never()).log(any(FileCreatedWALRecord.class));
    verify(readCache).addFile(eq("identity.dat"), eq(fileId), eq(writeCache), eq(false), eq(end));
  }

  /**
   * When PageOperations are registered but NOT flushed before commitChanges
   * (the standalone atomic operation path, e.g., histogram snapshot flush),
   * commitChanges must flush them via its internal flushPendingOperations()
   * call. The commit must succeed without StorageException.
   */
  @Test
  public void commitChangesFlushesPendingOpsWhenNotPreFlushed()
      throws IOException {
    var op = createOperationWithWAL();
    long fileId = setupNewFileWithPage(op, "standalone.dat", false);

    // Register a mock PageOperation but do NOT call flushPendingOperations —
    // simulating a standalone atomic operation outside
    // executeInsideComponentOperation boundaries.
    var mockOp = mock(PageOperation.class, CALLS_REAL_METHODS);
    when(mockOp.getFileId()).thenReturn(fileId);
    when(mockOp.getPageIndex()).thenReturn(0L);
    op.registerPageOperation(fileId, 0, mockOp);

    // Set commitTs (normally done by startToApplyOperations)
    op.startToApplyOperations(42L);

    mockLoadOrAddForWrite(fileId, 0);

    // commitChanges must succeed — the internal flushPendingOperations
    // should flush the pending op and set changeLSN
    var result = op.commitChanges(42L, wal);

    assertThat(result).isNotNull();
    // start + PageOperation (flushed by commitChanges) + FileCreated + allocation + End
    assertThat(loggedRecords).hasSize(5);
    assertThat(loggedRecords.get(1)).isInstanceOf(PageOperation.class);
    assertThat(loggedRecords.get(3)).isInstanceOf(PageAllocatedWALRecord.class);
    assertThat(loggedRecords.get(4)).isInstanceOf(AtomicUnitEndRecord.class);
    // No UpdatePageRecord
    assertThat(loggedRecords.stream().filter(r -> r instanceof UpdatePageRecord).count())
        .isZero();
  }

  /**
   * A mixed operation with both durable and non-durable files must produce
   * WAL records only for the durable file. The non-durable file's
   * FileCreatedWALRecord and page operations must be skipped.
   */
  @Test
  public void mixedOperationProducesWALRecordsOnlyForDurableFiles()
      throws IOException {
    var op = createOperationWithWAL();

    long durableFileId =
        setupNewDurableFileWithFlushedOps(op, "durable-file.dat");
    long ndFileId = setupNewFileWithPage(op, "nd-file.dat", true);

    mockLoadOrAddForWrite(durableFileId, 0);
    mockLoadOrAddForWrite(ndFileId, 0);

    var result = op.commitChanges(42L, wal);

    // start, PageOperation(durable), FileCreated(durable), allocation(durable), End
    assertThat(loggedRecords).hasSize(5);
    assertThat(loggedRecords.get(0)).isNull();
    assertThat(loggedRecords.get(1)).isInstanceOf(PageOperation.class);
    assertThat(((PageOperation) loggedRecords.get(1)).getFileId())
        .isEqualTo(durableFileId);
    assertThat(loggedRecords.get(2)).isInstanceOf(FileCreatedWALRecord.class);
    assertThat(((FileCreatedWALRecord) loggedRecords.get(2)).getFileId())
        .isEqualTo(durableFileId);
    assertThat(loggedRecords.get(3)).isInstanceOf(PageAllocatedWALRecord.class);
    assertThat(((PageAllocatedWALRecord) loggedRecords.get(3)).getFileId())
        .isEqualTo(durableFileId);
    assertThat(loggedRecords.get(4)).isInstanceOf(AtomicUnitEndRecord.class);
    // No UpdatePageRecord anywhere
    assertThat(loggedRecords.stream().filter(r -> r instanceof UpdatePageRecord).count())
        .isZero();
    // commitChanges() must return the LSN of the AtomicUnitEndRecord
    assertThat(result).isEqualTo(loggedRecords.get(4).getLsn());
  }

  /**
   * Deleting a non-durable file must not produce a FileDeletedWALRecord.
   * The deletion is still applied to the cache.
   */
  @Test
  public void deleteNonDurableFileSkipsWALRecord() throws IOException {
    var op = createOperationWithWAL();

    long existingFileId = composeFileId(10, STORAGE_ID);
    when(writeCache.isNonDurable(existingFileId)).thenReturn(true);
    when(writeCache.fileNameById(existingFileId))
        .thenReturn("nd-existing.dat");

    // Add a durable file change so the WAL unit gets started
    long durableFileId =
        setupNewDurableFileWithFlushedOps(op, "durable-file.dat");

    // Delete the non-durable file
    op.deleteFile(existingFileId);

    mockLoadOrAddForWrite(durableFileId, 0);

    var result = op.commitChanges(42L, wal);

    // No FileDeletedWALRecord for the non-durable file
    var deletedRecords = loggedRecords.stream()
        .filter(r -> r instanceof FileDeletedWALRecord)
        .toList();
    assertThat(deletedRecords).isEmpty();
    // Total: start + PageOperation(durable) + FileCreated(durable) + allocation + End
    assertThat(loggedRecords).hasSize(5);
    assertThat(result).isEqualTo(loggedRecords.get(4).getLsn());
    // Cache deletion still applied for the non-durable file
    verify(readCache).deleteFile(existingFileId, writeCache);
  }

  /**
   * Only the final durable drop logs a deletion and reaches the read cache.
   */
  @Test
  public void deleteDurableFileProducesWALRecord() throws IOException {
    var op = createOperation();

    long existingFileId = composeFileId(10, STORAGE_ID);
    when(writeCache.isNonDurable(existingFileId)).thenReturn(false);
    when(writeCache.fileNameById(existingFileId))
        .thenReturn("durable-existing.dat");

    var reused = composeFileId(11, STORAGE_ID);
    when(writeCache.fileNameById(reused)).thenReturn("reused.dat");
    op.deleteFile(reused);
    assertThat(op.addFile("reused.dat", false)).isEqualTo(reused);
    op.deleteFile(existingFileId);
    assertThat(op.addFile("durable-existing.dat", false)).isEqualTo(existingFileId);
    op.deleteFile(existingFileId);

    var endLsn = op.commitChanges(42L, wal);

    var deletedRecords = loggedRecords.stream()
        .filter(r -> r instanceof FileDeletedWALRecord)
        .toList();
    assertThat(deletedRecords).hasSize(1);
    assertThat(((FileDeletedWALRecord) deletedRecords.get(0)).getFileId())
        .isEqualTo(existingFileId);
    assertThat(loggedRecords.getLast()).isInstanceOf(AtomicUnitEndRecord.class);
    assertThat(endLsn).isEqualTo(loggedRecords.getLast().getLsn());
    verify(readCache).deleteFile(existingFileId, writeCache);
    verify(readCache, never()).deleteFile(reused, writeCache);
  }

  /** Cancelling a new durable file never sends a file deletion to the read cache at commit. */
  @Test
  public void createAndCancelDurableFileDoesNotDeleteFromCacheAtCommit() throws IOException {
    var op = createOperationWithWAL();
    long fileId = composeFileId(12, STORAGE_ID);
    when(writeCache.bookFileId("cancelled.dat")).thenReturn(fileId);
    assertThat(op.addFile("cancelled.dat", false)).isEqualTo(fileId);
    op.deleteFile(fileId);

    op.commitChanges(42L, wal);

    verify(readCache, never()).deleteFile(eq(fileId), any());
  }

  @Test
  public void repeatedCancellationKeepsLoggedEagerDelete()
      throws IOException {
    var op = createOperationWithWAL();
    long fileId = composeFileId(12, STORAGE_ID);
    when(writeCache.bookFileId("cancelled.dat")).thenReturn(fileId);
    assertThat(op.addFile("cancelled.dat", false)).isEqualTo(fileId);
    op.deleteFile(fileId);
    op.deleteFile(fileId);

    op.commitChanges(42L, wal);

    assertThat(loggedRecords.stream().filter(FileDeletedWALRecord.class::isInstance)
        .map(FileDeletedWALRecord.class::cast).map(FileDeletedWALRecord::getFileId).toList())
        .containsExactly(fileId);
    verify(readCache).deleteFile(fileId, writeCache);
  }

  /**
   * An existing non-durable file loaded via loadFile() and modified must not
   * produce any WAL records. writeCache.isNonDurable() is used
   * to detect non-durability for files not created in this operation.
   */
  @Test
  public void existingNonDurableFileLoadedViaLoadFileSkipsWAL()
      throws IOException {
    var op = createOperationWithWAL();

    long internalFileId = 20;
    long fullFileId = composeFileId(internalFileId, STORAGE_ID);
    when(writeCache.loadFile("nd-existing.dat")).thenReturn(fullFileId);
    when(writeCache.isNonDurable(fullFileId)).thenReturn(true);
    when(writeCache.getFilledUpTo(fullFileId)).thenReturn(10L);

    // Load the existing file
    op.loadFile("nd-existing.dat");

    // Load a page for write (existing file, not new)
    var mockDelegate = createCacheEntryWithBuffer(fullFileId, 0);
    when(readCache.loadForRead(fullFileId, 0, writeCache, true))
        .thenReturn(mockDelegate);

    var pageEntry = op.loadPageForWrite(fullFileId, 0, 1, true);
    assertThat(pageEntry).isNotNull();

    // Make a change so hasChanges() returns true
    pageEntry.getChanges().setByteValue(null, (byte) 1, 100);
    // Set initialLSN (normally done by DurablePage constructor)
    pageEntry.setInitialLSN(new LogSequenceNumber(-1, -1));

    // Also add a durable file so the operation isn't empty
    long durableFileId =
        setupNewDurableFileWithFlushedOps(op, "durable-file.dat");

    // Both the durable file and the existing non-durable file now route their cache
    // application through readCache.loadOrAddForWrite (the AOBT.commitChanges primitive).
    // Consolidate the per-file stubs into a single answer so the durable and non-durable
    // paths each get a real-buffer-backed CacheEntry without one stub overriding the
    // other.
    var durableCacheEntry = createCacheEntryWithBuffer(durableFileId, 0);
    var ndCacheEntry = createCacheEntryWithBuffer(fullFileId, 0);
    when(readCache.loadOrAddForWrite(
        anyLong(), anyLong(), any(), anyBoolean(), any()))
        .thenAnswer(invocation -> {
          long fId = invocation.getArgument(0);
          if (fId == fullFileId) {
            return ndCacheEntry;
          }
          if (fId == durableFileId) {
            return durableCacheEntry;
          }
          return null;
        });

    op.commitChanges(42L, wal);

    // No UpdatePageRecord for any file — durable uses PageOperation now
    var updateRecords = loggedRecords.stream()
        .filter(r -> r instanceof UpdatePageRecord)
        .toList();
    assertThat(updateRecords).isEmpty();
    // Durable file's PageOperation was already flushed before commitChanges
    var pageOps = loggedRecords.stream()
        .filter(r -> r instanceof PageOperation)
        .map(r -> (PageOperation) r)
        .toList();
    assertThat(pageOps).hasSize(1);
    assertThat(pageOps.get(0).getFileId()).isEqualTo(durableFileId);
  }

  /**
   * Multiple non-durable file creations with no durable changes produce
   * zero WAL records and return null txEndLsn.
   */
  @Test
  public void multipleNonDurableFilesProduceNoWAL() throws IOException {
    var op = createOperation();

    long fileId1 = setupNewFileWithPage(op, "nd-file1.dat", true);
    long fileId2 = setupNewFileWithPage(op, "nd-file2.dat", true);

    mockLoadOrAddForWrite(fileId1, 0);
    mockLoadOrAddForWrite(fileId2, 0);

    var result = op.commitChanges(42L, wal);

    assertThat(loggedRecords).isEmpty();
    assertThat(result).isNull();
    // Cache application still happens for both non-durable files
    verify(readCache).loadOrAddForWrite(eq(fileId1), anyLong(), any(), anyBoolean(), isNull());
    verify(readCache).loadOrAddForWrite(eq(fileId2), anyLong(), any(), anyBoolean(), isNull());
  }

  /**
   * Deleting only a non-durable file (no other changes) must produce no WAL
   * records at all: no start, no FileDeletedWALRecord, no end. The cache
   * deletion is still applied.
   */
  @Test
  public void pureNonDurableDeleteProducesNoWALRecords() throws IOException {
    var op = createOperation();

    long ndFileId = composeFileId(10, STORAGE_ID);
    when(writeCache.isNonDurable(ndFileId)).thenReturn(true);
    when(writeCache.fileNameById(ndFileId)).thenReturn("nd-file.dat");

    op.deleteFile(ndFileId);

    var result = op.commitChanges(42L, wal);

    assertThat(loggedRecords).isEmpty();
    assertThat(result).isNull();
    // Cache deletion still applied
    verify(readCache).deleteFile(ndFileId, writeCache);
  }

  /**
   * Non-durable pages must receive null startLSN in cache application and must
   * NOT have endLSN or changeLSN set. This is the defense-in-depth invariant
   * that prevents non-durable pages from entering the dirty pages table or
   * blocking WAL truncation.
   */
  @Test
  public void nonDurablePageDoesNotGetEndLSNOrChangeLSN() throws IOException {
    var op = createOperation();
    long ndFileId = setupNewFileWithPage(op, "nd-file.dat", true);

    var ndCacheEntry = createCacheEntryWithBuffer(ndFileId, 0);
    when(readCache.loadOrAddForWrite(eq(ndFileId), anyLong(), any(), anyBoolean(), any()))
        .thenReturn(ndCacheEntry);

    op.commitChanges(42L, wal);

    // loadOrAddForWrite for non-durable file must receive null startLSN
    verify(readCache).loadOrAddForWrite(eq(ndFileId), anyLong(), any(), anyBoolean(), isNull());
    // setEndLSN must NOT be called on non-durable cache entries
    verify(ndCacheEntry, never()).setEndLSN(any());
  }

  /**
   * A mixed operation must call setEndLSN(txEndLsn) on the durable cache entry
   * but NOT on the non-durable entry. DurablePage.setLsn(changeLSN) is also
   * guarded by the same condition but writes directly to a ByteBuffer, so it
   * is not verifiable via Mockito — only setEndLSN is checked here.
   */
  @Test
  public void mixedOperationSetsEndLSNOnlyOnDurableCacheEntry()
      throws IOException {
    var op = createOperationWithWAL();

    long durableFileId =
        setupNewDurableFileWithFlushedOps(op, "durable-file.dat");
    long ndFileId = setupNewFileWithPage(op, "nd-file.dat", true);

    // Durable cache entry — needs a real buffer for DurablePage.restoreChanges
    var durableCacheEntry = createCacheEntryWithBuffer(durableFileId, 0);
    when(readCache.loadOrAddForWrite(eq(durableFileId), anyLong(), any(), anyBoolean(), any()))
        .thenReturn(durableCacheEntry);

    // Non-durable cache entry — also needs a real buffer
    var ndCacheEntry = createCacheEntryWithBuffer(ndFileId, 0);
    when(readCache.loadOrAddForWrite(eq(ndFileId), anyLong(), any(), anyBoolean(), any()))
        .thenReturn(ndCacheEntry);

    var txEndLsn = op.commitChanges(42L, wal);

    // Mixed operation must return a non-null LSN (durable changes exist)
    assertThat(txEndLsn).isNotNull();
    // Durable cache entry must have setEndLSN called with the WAL end LSN
    verify(durableCacheEntry).setEndLSN(txEndLsn);
    // Non-durable cache entry must NOT have setEndLSN called
    verify(ndCacheEntry, never()).setEndLSN(any());
  }

  /**
   * WAL write-then-replay round-trip: create a mixed operation with both durable
   * and non-durable files, capture the WAL records from commitChanges(), verify
   * only durable-file records are emitted, then feed those records into
   * restoreAtomicUnit() and verify the durable file's page is restored.
   */
  @Test
  public void mixedOperationWALRecordsRoundTripThroughRestore()
      throws Exception {
    // --- Phase 1: Create mixed operation and capture WAL records ---
    var op = createOperationWithWAL();

    long durableFileId =
        setupNewDurableFileWithFlushedOps(op, "durable-file.dat");
    long ndFileId = setupNewFileWithPage(op, "nd-file.dat", true);

    mockLoadOrAddForWrite(durableFileId, 0);
    mockLoadOrAddForWrite(ndFileId, 0);

    op.commitChanges(42L, wal);

    // Verify emitted records contain only durable file data
    // start(placeholder=null), PageOperation(durable), FileCreated(durable), allocation, End
    assertThat(loggedRecords).hasSize(5);
    var pageOp = (PageOperation) loggedRecords.get(1);
    assertThat(pageOp.getFileId()).isEqualTo(durableFileId);
    var fileCreated = (FileCreatedWALRecord) loggedRecords.get(2);
    assertThat(fileCreated.getFileId()).isEqualTo(durableFileId);

    // --- Phase 2: Feed captured records into restoreAtomicUnit ---
    // Build the atomic unit from the real captured records
    var atomicUnit = new ArrayList<WALRecord>();
    atomicUnit.add(new AtomicUnitStartRecord(false, 42));
    atomicUnit.add(fileCreated);
    atomicUnit.add(pageOp);
    atomicUnit.add(loggedRecords.get(3)); // PageAllocatedWALRecord
    atomicUnit.add(loggedRecords.get(4)); // AtomicUnitEndRecord

    // Set up AbstractStorage mock for restoreAtomicUnit — only stubs
    // actually invoked during restore of durable-only WAL records
    var restoreWriteCache = mock(WriteCache.class);
    var restoreReadCache = mock(ReadCache.class);
    int internalDurableId = (int) (durableFileId & 0xFFFFFFFFL);
    when(restoreWriteCache.internalFileId(durableFileId))
        .thenReturn(internalDurableId);
    when(restoreWriteCache.exists(durableFileId)).thenReturn(true);
    // exists(fileName) returns false to trigger re-creation in FileCreatedWALRecord
    when(restoreWriteCache.exists("durable-file.dat")).thenReturn(false);
    when(restoreWriteCache.externalFileId(internalDurableId))
        .thenReturn(durableFileId);
    when(restoreWriteCache.fileNameById(durableFileId))
        .thenReturn("durable-file.dat");

    // restoreAtomicUnit calls loadOrAddForWrite for PageOperation
    var restoreCacheEntry = createCacheEntryWithBuffer(durableFileId, 0);
    when(restoreReadCache.loadOrAddForWrite(
        eq(durableFileId), eq(0L), eq(restoreWriteCache), anyBoolean(), any()))
        .thenReturn(restoreCacheEntry);

    // Create AbstractStorage with CALLS_REAL_METHODS
    var storage = mock(AbstractStorage.class, CALLS_REAL_METHODS);

    // Inject fields via reflection
    setField(storage, "writeCache", restoreWriteCache);
    setField(storage, "readCache", restoreReadCache);
    setField(storage, "name", "testStorage");
    setField(storage, "deletedNonDurableFileIds",
        new IntOpenHashSet());

    var atLeastOnePageUpdate = new ModifiableBoolean();
    // restoreAtomicUnit is protected — invoke via reflection
    var restoreMethod = AbstractStorage.class.getDeclaredMethod(
        "restoreAtomicUnit", List.class, ModifiableBoolean.class);
    restoreMethod.setAccessible(true);
    restoreMethod.invoke(storage, atomicUnit, atLeastOnePageUpdate);

    // The pre-scan materializes the page once and redo loads it a second time.
    verify(restoreReadCache, org.mockito.Mockito.times(2)).loadOrAddForWrite(
        eq(durableFileId), eq(0L), eq(restoreWriteCache), eq(true), any());
    // Declared preloads now publish even an unchanged page so the dirty entry can flush.
    verify(restoreReadCache, org.mockito.Mockito.times(2)).releaseFromWrite(
        restoreCacheEntry, restoreWriteCache, true);
    assertThat(atLeastOnePageUpdate.getValue()).isTrue();

    // Durable file was re-created (exists("durable-file.dat") returns false)
    verify(restoreReadCache).addFile(
        "durable-file.dat", durableFileId, restoreWriteCache);

    // Non-durable file must NOT have been restored (no WAL records reference it)
    verify(restoreReadCache, never()).loadOrAddForWrite(
        eq(ndFileId), anyLong(), eq(restoreWriteCache), anyBoolean(), any());
    verify(restoreReadCache, never()).addFile(
        eq("nd-file.dat"), anyLong(), any());
  }

  /**
   * SF9 — Verifies the deletedNonDurableFileIds skip path in restoreAtomicUnit():
   * when WAL records reference a non-durable file ID that was deleted during crash
   * recovery, restoreAtomicUnit() must skip those records without calling
   * readCache.addFile, readCache.deleteFile, or readCache.loadOrAddForWrite for that file.
   * This tests the last line of defense in crash recovery — even if stale WAL records
   * exist for non-durable files, they must not be replayed.
   */
  @Test
  public void restoreAtomicUnitSkipsDeletedNonDurableFileRecords()
      throws Exception {
    // Compose file IDs for a durable and a non-durable file
    long durableFileId = composeFileId(1, STORAGE_ID);
    long ndFileId = composeFileId(2, STORAGE_ID);
    int ndInternalId = (int) (ndFileId & 0xFFFFFFFFL);
    int durableInternalId = (int) (durableFileId & 0xFFFFFFFFL);

    // Build an atomic unit containing records for both files — simulates
    // stale WAL records that reference a non-durable file before it was
    // deleted during recovery
    var lsn1 = new LogSequenceNumber(0, 10);
    var lsn2 = new LogSequenceNumber(0, 20);
    var lsn3 = new LogSequenceNumber(0, 30);
    var lsn4 = new LogSequenceNumber(0, 40);
    var lsn5 = new LogSequenceNumber(0, 50);

    var startRecord = new AtomicUnitStartRecord(false, 42);
    startRecord.setLsn(lsn1);

    // FileCreatedWALRecord for non-durable file (should be skipped)
    var ndCreated = new FileCreatedWALRecord(42, "nd-file.dat", ndFileId);
    ndCreated.setLsn(lsn2);

    // FileCreatedWALRecord for durable file (should be replayed)
    var durCreated =
        new FileCreatedWALRecord(42, "durable-file.dat", durableFileId);
    durCreated.setLsn(lsn3);

    // UpdatePageRecord for non-durable file (should be skipped)
    var ndUpdate = new UpdatePageRecord(
        0, ndFileId, 42, mock(WALChanges.class),
        new LogSequenceNumber(-1, -1));
    ndUpdate.setLsn(lsn4);

    // EndRecord
    var endRecord = new AtomicUnitEndRecord(42, false, null);
    endRecord.setLsn(lsn5);

    var atomicUnit = new ArrayList<WALRecord>();
    atomicUnit.add(startRecord);
    atomicUnit.add(ndCreated);
    atomicUnit.add(durCreated);
    atomicUnit.add(ndUpdate);
    atomicUnit.add(endRecord);

    // Set up mocks for restore
    var restoreWriteCache = mock(WriteCache.class);
    var restoreReadCache = mock(ReadCache.class);

    // Map internal IDs
    when(restoreWriteCache.internalFileId(ndFileId)).thenReturn(ndInternalId);
    when(restoreWriteCache.internalFileId(durableFileId))
        .thenReturn(durableInternalId);
    when(restoreWriteCache.externalFileId(durableInternalId))
        .thenReturn(durableFileId);

    // Durable file: does not exist yet (needs creation)
    when(restoreWriteCache.exists("durable-file.dat")).thenReturn(false);
    when(restoreWriteCache.exists(durableFileId)).thenReturn(true);
    when(restoreWriteCache.fileNameById(durableFileId))
        .thenReturn("durable-file.dat");

    // Create AbstractStorage with CALLS_REAL_METHODS and inject fields
    var storage = mock(AbstractStorage.class, CALLS_REAL_METHODS);

    // deletedNonDurableFileIds contains the non-durable file's internal ID —
    // simulating that crash recovery already deleted this file
    var deletedIds = new IntOpenHashSet();
    deletedIds.add(ndInternalId);

    setField(storage, "writeCache", restoreWriteCache);
    setField(storage, "readCache", restoreReadCache);
    setField(storage, "name", "testStorage");
    setField(storage, "deletedNonDurableFileIds", deletedIds);

    var atLeastOnePageUpdate = new ModifiableBoolean();
    var restoreMethod = AbstractStorage.class.getDeclaredMethod(
        "restoreAtomicUnit", List.class, ModifiableBoolean.class);
    restoreMethod.setAccessible(true);
    restoreMethod.invoke(storage, atomicUnit, atLeastOnePageUpdate);

    // Durable file must have been re-created
    verify(restoreReadCache).addFile(
        "durable-file.dat", durableFileId, restoreWriteCache);

    // Non-durable file must have been skipped entirely — no addFile, no
    // loadOrAddForWrite, no deleteFile for the non-durable file ID
    verify(restoreReadCache, never()).addFile(
        eq("nd-file.dat"), anyLong(), any());
    verify(restoreReadCache, never()).loadOrAddForWrite(
        eq(ndFileId), anyLong(), any(), anyBoolean(), any());
    verify(restoreReadCache, never()).deleteFile(eq(ndFileId), any());

    // No page updates should have occurred (the only UpdatePageRecord
    // was for the non-durable file, which was skipped)
    assertThat(atLeastOnePageUpdate.getValue()).isFalse();
  }

  /**
   * A changed high page extends the physical file across a silent, allocated page.
   * Only pages physically present after apply receive declarations.
   */
  @Test
  public void durableGapFillDeclaresEveryPhysicalPageButNotUnusedTail() throws IOException {
    var op = createOperationWithWAL();
    var fileId = setupNewDurableFileWithFlushedOps(op, "gapped.dat");
    op.allocatePageForWrite(fileId, 1); // no changes, gap-filled by page 2
    var highPage = op.allocatePageForWrite(fileId, 2);
    highPage.getChanges().setByteValue(null, (byte) 1, 100);
    highPage.setInitialLSN(new LogSequenceNumber(-1, -1));
    var pageOp = mock(PageOperation.class, CALLS_REAL_METHODS);
    when(pageOp.getFileId()).thenReturn(fileId);
    when(pageOp.getPageIndex()).thenReturn(2L);
    op.registerPageOperation(fileId, 2, pageOp);
    op.flushPendingOperations();
    op.allocatePageForWrite(fileId, 3); // no changes, no physical page
    mockLoadOrAddForWrite(fileId, 0);

    op.commitChanges(42L, wal);

    var declared = loggedRecords.stream()
        .filter(r -> r instanceof PageAllocatedWALRecord)
        .map(r -> ((PageAllocatedWALRecord) r).getPageIndex())
        .toList();
    assertThat(declared).containsExactly(0L, 1L, 2L);
    assertThat(loggedRecords.getLast()).isInstanceOf(AtomicUnitEndRecord.class);
  }

  /** No changed page reaches apply, so an unused allocation has no physical page to declare. */
  @Test
  public void unusedAllocationDoesNotEmitRecord() throws IOException {
    var op = createOperationWithWAL();
    long fileId = composeFileId(60, STORAGE_ID);
    when(writeCache.bookFileId("unused.dat")).thenReturn(fileId);
    op.addFile("unused.dat");
    op.allocatePageForWrite(fileId, 0);

    op.commitChanges(42L, wal);

    assertThat(loggedRecords.stream().filter(r -> r instanceof PageAllocatedWALRecord))
        .isEmpty();
    assertThat(loggedRecords.getLast()).isInstanceOf(AtomicUnitEndRecord.class);
    verify(readCache, never()).loadOrAddForWrite(
        eq(fileId), anyLong(), any(), anyBoolean(), any());
  }

  /** An existing file declares only the newly extended range, not its existing pages. */
  @Test
  public void existingFileDeclaresOnlyNewPhysicalPages() throws IOException {
    var op = createOperationWithWAL();
    long fileId = composeFileId(50, STORAGE_ID);
    when(writeCache.loadFile("existing.dat")).thenReturn(fileId);
    when(writeCache.getFilledUpTo(fileId)).thenReturn(4L);
    op.loadFile("existing.dat");
    var page = op.allocatePageForWrite(fileId, 5);
    page.getChanges().setByteValue(null, (byte) 1, 100);
    page.setInitialLSN(new LogSequenceNumber(-1, -1));
    var pageOp = mock(PageOperation.class, CALLS_REAL_METHODS);
    when(pageOp.getFileId()).thenReturn(fileId);
    when(pageOp.getPageIndex()).thenReturn(5L);
    op.registerPageOperation(fileId, 5, pageOp);
    op.startToApplyOperations(42L);
    op.flushPendingOperations();
    mockLoadOrAddForWrite(fileId, 5);

    op.commitChanges(42L, wal);

    assertThat(loggedRecords.stream()
        .filter(r -> r instanceof PageAllocatedWALRecord)
        .map(r -> ((PageAllocatedWALRecord) r).getPageIndex()))
        .containsExactly(4L, 5L);
  }

  /** Flushed, pending and mixed redo all precede one WAL-only cancellation deletion. */
  @Test
  public void cancelledPageRecordsEndWithOneDeletionWithoutCacheMutation() throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    for (int mode = 0; mode < 3; mode++) {
      loggedRecords.clear();
      var op = createOperationWithWAL();
      long id = setupNewFileWithPage(op, "cancel-" + mode, false);
      op.startToApplyOperations(42L);
      registerMockPageOperation(op, id);
      if (mode != 1) {
        op.flushPendingOperations();
      }
      if (mode == 2) {
        registerMockPageOperation(op, id);
      }
      op.deleteFile(id);
      // A repeated cancellation uses the existing eager-delete path, without duplicate evidence.
      if (mode == 2) {
        op.deleteFile(id);
      }
      op.commitChanges(42L, wal);

      int pages = mode == 2 ? 2 : 1;
      assertThat(loggedRecords).hasSize(pages + 3);
      assertThat(loggedRecords.getFirst()).isNull();
      for (int index = 1; index <= pages; index++) {
        assertThat(loggedRecords.get(index)).isInstanceOf(PageOperation.class);
        assertThat(((PageOperation) loggedRecords.get(index)).getFileId()).isEqualTo(id);
      }
      assertThat(loggedRecords.get(pages + 1)).isInstanceOf(FileDeletedWALRecord.class);
      assertThat(((FileDeletedWALRecord) loggedRecords.get(pages + 1)).getFileId())
          .isEqualTo(id);
      assertThat(loggedRecords.getLast()).isInstanceOf(AtomicUnitEndRecord.class);
      if (mode != 2) {
        verify(readCache, never()).deleteFile(id, writeCache);
      } else {
        verify(readCache).deleteFile(id, writeCache);
      }
      verify(readCache, never()).deleteFile(eq(id), eq(writeCache), any());
      verify(readCache, never()).addFile(any(), eq(id), any(), anyBoolean(), any());
      verify(readCache, never()).loadOrAddForWrite(eq(id), anyLong(), any(), anyBoolean(), any());
    }
  }

  /** Page-free and non-durable cancellations need no WAL evidence in identity-aware storage. */
  @Test
  public void cancellationWithoutDurablePageRecordsProducesNoWal() throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    for (int mode = 0; mode < 3; mode++) {
      var op = createOperationWithWAL();
      long id = setupNewFileWithPage(op, "no-evidence-" + mode, mode != 0);
      if (mode != 0) {
        registerMockPageOperation(op, id);
      }
      op.startToApplyOperations(42L);
      if (mode == 2) {
        op.flushPendingOperations();
      }
      op.deleteFile(id);
      op.commitChanges(42L, wal);
      assertThat(loggedRecords).isEmpty();
    }
  }

  /** Cache non-durability at cancellation suppresses deletion even after durability returns. */
  @Test
  public void cacheNonDurabilityAtCancellationSuppressesDeletion() throws IOException {
    assertCancellationDurabilityCapture(true);
  }

  /** A later cache durability change cannot remove deletion evidence captured at cancellation. */
  @Test
  public void cacheNonDurabilityAfterCancellationPreservesDeletion() throws IOException {
    assertCancellationDurabilityCapture(false);
  }

  private void assertCancellationDurabilityCapture(boolean nonDurableAtCancellation)
      throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    var op = createOperationWithWAL();
    // The local flag stays durable. Flush while the cache is durable to retain real page evidence.
    long id = setupNewDurableFileWithFlushedOps(op, "cache-durability");
    when(writeCache.isNonDurable(id)).thenReturn(nonDurableAtCancellation);
    op.deleteFile(id);
    when(writeCache.isNonDurable(id)).thenReturn(!nonDurableAtCancellation);
    op.commitChanges(42L, wal);

    assertThat(loggedRecords).hasSize(nonDurableAtCancellation ? 3 : 4);
    assertThat(loggedRecords.getFirst()).isNull();
    assertThat(loggedRecords.get(1)).isInstanceOf(PageOperation.class);
    assertThat(((PageOperation) loggedRecords.get(1)).getFileId()).isEqualTo(id);
    if (!nonDurableAtCancellation) {
      assertThat(loggedRecords.get(2)).isInstanceOf(FileDeletedWALRecord.class);
      assertThat(((FileDeletedWALRecord) loggedRecords.get(2)).getFileId()).isEqualTo(id);
    }
    assertThat(loggedRecords.getLast()).isInstanceOf(AtomicUnitEndRecord.class);
    verify(readCache, never()).deleteFile(anyLong(), any());
    verify(readCache, never()).deleteFile(anyLong(), any(), any());
  }

  /** No deletion can overtake another cancelled file's pending page operations. */
  @Test
  public void allPendingFilesDrainBeforeAnyCancellationDeletion() throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    var op = createOperationWithWAL();
    long first = setupNewDurableFileWithFlushedOps(op, "first");
    long second = setupNewFileWithPage(op, "second", false);
    registerMockPageOperation(op, second);
    op.deleteFile(first);
    op.deleteFile(second);
    op.commitChanges(42, wal);
    assertThat(loggedRecords).hasSize(6);
    assertThat(loggedRecords.getFirst()).isNull();
    assertThat(loggedRecords.get(1)).isInstanceOf(PageOperation.class);
    assertThat(loggedRecords.get(2)).isInstanceOf(PageOperation.class);
    assertThat(((PageOperation) loggedRecords.get(1)).getFileId()).isEqualTo(first);
    assertThat(((PageOperation) loggedRecords.get(2)).getFileId()).isEqualTo(second);
    assertThat(loggedRecords.subList(3, 5)).allMatch(FileDeletedWALRecord.class::isInstance);
    assertThat(loggedRecords.subList(3, 5).stream().map(FileDeletedWALRecord.class::cast)
        .map(FileDeletedWALRecord::getFileId)).containsExactlyInAnyOrder(first, second);
    assertThat(loggedRecords.getLast()).isInstanceOf(AtomicUnitEndRecord.class);
    verify(readCache, never()).deleteFile(anyLong(), any());
    verify(readCache, never()).deleteFile(anyLong(), any(), any());
  }

  /** A name-only booking cannot alias a cancelled ID even under a different name. */
  @Test
  public void nameOnlyCreationRefusesResolvedCancelledIdAndMarksRollback() throws IOException {
    when(writeCache.usesLogicalPageFiles()).thenReturn(true);
    var op = createOperationWithWAL();
    long id = setupNewFileWithPage(op, "old-name", false);
    op.deleteFile(id);
    when(writeCache.bookFileIdWithOwnership("new-name", null, false))
        .thenReturn(new WriteCache.FileBooking(id, () -> {
        }));
    assertThatThrownBy(() -> op.addFile("new-name", false))
        .isInstanceOf(StorageException.class).hasMessageContaining("cancelled");
    assertThat(op.isRollbackInProgress()).isTrue();
    assertThat(loggedRecords).isEmpty();
  }

  private void registerMockPageOperation(AtomicOperationBinaryTracking op, long id) {
    var page = mock(PageOperation.class, CALLS_REAL_METHODS);
    when(page.getFileId()).thenReturn(id);
    when(page.getPageIndex()).thenReturn(0L);
    op.registerPageOperation(id, 0, page);
  }

  // --- Helper methods ---

  /**
   * Creates a new durable file in the operation, adds a page with a change,
   * registers a mock PageOperation, and flushes it to WAL via
   * flushPendingOperations(). This simulates the production path where
   * PageOperations are flushed at component boundaries before commitChanges.
   * The operation must be created with createOperationWithWAL().
   */
  private long setupNewDurableFileWithFlushedOps(
      AtomicOperationBinaryTracking op,
      String fileName)
      throws IOException {
    long fileId = setupNewFileWithPage(op, fileName, false);

    // Register a mock PageOperation for the page. Use CALLS_REAL_METHODS
    // so setLsn/getLsn and setOperationUnitId work correctly. Override
    // getFileId/getPageIndex to return the correct values (the no-arg
    // constructor leaves them as 0).
    var mockOp = mock(PageOperation.class, CALLS_REAL_METHODS);
    when(mockOp.getFileId()).thenReturn(fileId);
    when(mockOp.getPageIndex()).thenReturn(0L);

    op.registerPageOperation(fileId, 0, mockOp);

    // Set commitTs (required by flushPendingOperations) and flush
    op.startToApplyOperations(42L);
    op.flushPendingOperations();

    return fileId;
  }

  /**
   * Creates a new file in the operation, adds a page, makes a change,
   * and sets the initial LSN. Returns the composite file ID.
   */
  private long setupNewFileWithPage(
      AtomicOperationBinaryTracking op,
      String fileName,
      boolean nonDurable)
      throws IOException {
    long nextInternalId = fileIdCounter.getAndIncrement();
    long fullFileId = composeFileId(nextInternalId, STORAGE_ID);
    when(writeCache.bookFileId(fileName)).thenReturn(fullFileId);
    when(writeCache.bookFileIdWithOwnership(fileName, null, false))
        .thenReturn(new WriteCache.FileBooking(fullFileId, () -> {
        }));

    long fileId = op.addFile(fileName, nonDurable);

    // Add page 0 to the new file (fresh-file: allocator-only contract uses
    // allocationFloor=0).
    var page = op.allocatePageForWrite(fileId, 0);

    // Make a change so hasChanges() returns true
    page.getChanges().setByteValue(null, (byte) 1, 100);

    // Set initialLSN (normally done by DurablePage constructor;
    // for new pages with null buffer it's (-1,-1))
    page.setInitialLSN(new LogSequenceNumber(-1, -1));

    return fileId;
  }

  /**
   * Mocks {@code readCache.loadOrAddForWrite()} (the primitive AOBT.commitChanges uses to
   * apply new-page entries to the cache) to return a CacheEntry with a real direct
   * ByteBuffer at the expected page index. Uses {@code eq(fileId)} to avoid overwriting
   * stubs when called for multiple files. {@code loadOrAddForWrite} is total on both
   * engines (disk: {@code WriteCache.loadOrAdd} gap-fills; in-memory: AOBT eagerly
   * installs the page during the TX), so commitChanges expects a non-null return on every
   * call.
   */
  private void mockLoadOrAddForWrite(long fileId, int pageIndex)
      throws IOException {
    var cacheEntry = createCacheEntryWithBuffer(fileId, pageIndex);
    when(readCache.loadOrAddForWrite(eq(fileId), anyLong(), any(), anyBoolean(), any()))
        .thenReturn(cacheEntry);
  }

  /**
   * Creates a mock CacheEntry backed by a real direct ByteBuffer so that
   * DurablePage.restoreChanges() and setLsn() work correctly.
   */
  private CacheEntry createCacheEntryWithBuffer(long fileId, int pageIndex) {
    var buffer =
        ByteBuffer.allocateDirect(PAGE_SIZE).order(ByteOrder.nativeOrder());
    var cachePointer = mock(CachePointer.class);
    when(cachePointer.getBuffer()).thenReturn(buffer);

    var cacheEntry = mock(CacheEntry.class);
    when(cacheEntry.getPageIndex()).thenReturn(pageIndex);
    when(cacheEntry.getFileId()).thenReturn(fileId);
    when(cacheEntry.getCachePointer()).thenReturn(cachePointer);
    return cacheEntry;
  }

  private static long composeFileId(long fileId, int storageId) {
    return (((long) storageId) << 32) | fileId;
  }

  private static void setField(Object target, String fieldName, Object value)
      throws Exception {
    Field field = findField(target.getClass(), fieldName);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Field findField(Class<?> clazz, String fieldName) {
    NoSuchFieldException lastException = null;
    while (clazz != null) {
      try {
        return clazz.getDeclaredField(fieldName);
      } catch (NoSuchFieldException e) {
        lastException = e;
        clazz = clazz.getSuperclass();
      }
    }
    throw new RuntimeException("Field not found: " + fieldName,
        lastException);
  }
}
