package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations;

import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.EndAtomicOperationHookTestSupport.primeFreezer;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogNoOP;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionStateV2;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AtomicOperationIdGen;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileCreatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.MemoryWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.TestPageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.memory.DirectMemoryOnlyDiskCache;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Exercises supplied creation through real booking and manager completion, not a constant-id stub. */
public class AtomicOperationSuppliedIdTest {

  @Rule
  public TemporaryFolder diskDirectory = new TemporaryFolder();
  private AbstractStorage storage;
  private ScalableRWLock stateLock;
  private DirectMemoryOnlyDiskCache cache;
  private WriteAheadLog wal;
  private AtomicOperationsTable table;

  @Before
  public void setUp() throws ReflectiveOperationException {
    // The cache constructor is package-private. Keep this fixture in the atomic-operation package.
    var constructor = DirectMemoryOnlyDiskCache.class
        .getDeclaredConstructor(int.class, int.class, String.class);
    constructor.setAccessible(true);
    cache = spy(constructor.newInstance(4096, 1, "supplied"));
    storage = mock(AbstractStorage.class);
    wal = mock(WriteAheadLog.class);
    table = mock(AtomicOperationsTable.class);
    when(storage.getName()).thenReturn("supplied");
    when(storage.getWALInstance()).thenReturn(wal);
    // Exercise the real ownership accessor on an otherwise isolated storage fixture.
    stateLock = new ScalableRWLock();
    var field = AbstractStorage.class.getDeclaredField("stateLock");
    field.setAccessible(true);
    field.set(storage, stateLock);
    doCallRealMethod().when(storage).isStateWriteLockedByCurrentThread();
    stateLock.exclusiveLock();
  }

  @After
  public void tearDown() {
    cache.delete();
    if (stateLock != null && stateLock.isWriteLockedByCurrentThread()) {
      stateLock.exclusiveUnlock();
    }
  }

  private AtomicOperationBinaryTracking operation(ReadCache readCache, WriteCache writeCache) {
    var op = newOperation(readCache, writeCache);
    op.startToApplyOperations(42);
    return op;
  }

  @Test
  public void logicalFileReuseRejectsANoncanonicalDeletedPair() {
    var write = mock(WriteCache.class);
    when(write.usesLogicalPageFiles()).thenReturn(true);
    var name = PageFileNames.layout28(new PageFileIdentity(PageFileRole.RECORD_DATA, 9071));
    long wrongId = (1L << 32) | 7;

    // A matching locally deleted pair bypasses booking. The operation must validate it itself.
    when(write.fileNameById(wrongId)).thenReturn(name);
    when(write.registeredFileId(name)).thenReturn(null);
    var op = operation(mock(ReadCache.class), write);
    op.deleteFile(wrongId);
    assertThrows(StorageException.class, () -> op.addFile(name, wrongId, false, false));
    assertTrue(op.isRollbackInProgress());
  }

  @Test
  public void logicalFileExistsWithoutARegisteredIdEntry() {
    var write = mock(WriteCache.class);
    when(write.usesLogicalPageFiles()).thenReturn(true);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9072);
    var name = PageFileNames.layout28(identity);
    long id = (1L << 32) | identity.internalId();
    // Presence in the logical inventory does not require a legacy registry entry.
    when(write.registeredFileId(name)).thenReturn(null);
    when(write.exists(name)).thenReturn(true);

    var op = operation(mock(ReadCache.class), write);
    assertTrue(op.isFileExists(name, id));
  }

  private AtomicOperationBinaryTracking newOperation(ReadCache readCache, WriteCache writeCache) {
    return new AtomicOperationBinaryTracking(storage, readCache, writeCache, wal, 1,
        new AtomicOperationsSnapshot(0, 100, new LongOpenHashSet(), 0),
        new ConcurrentSkipListMap<>(), new ConcurrentSkipListMap<>(), new AtomicLong(),
        new ConcurrentSkipListMap<>(), new ConcurrentSkipListMap<>(), new AtomicLong());
  }

  /** Release failure wins in each phase without changing the real table or blocking freezer exit. */
  @Test
  public void componentReleaseFailureDrainsLocksAfterRollbackFailedApplyAndSuccessfulApply()
      throws Exception {
    for (var result : AtomicOperation.CommitResult.values()) {
      var currentTable = spy(new AtomicOperationsTable(100, 0));
      currentTable.startOperation(42, 7);
      assertEquals(AtomicOperationStatus.IN_PROGRESS, tableStatus(currentTable, 42));
      var manager = new AtomicOperationsManager(storage, currentTable);
      var first = mock(StorageComponent.class);
      var later = mock(StorageComponent.class);
      when(first.getLockName()).thenReturn("first");
      when(later.getLockName()).thenReturn("later");
      when(first.isExclusiveOwner()).thenReturn(true);
      when(later.isExclusiveOwner()).thenReturn(true);
      var releaseFailure = new IllegalMonitorStateException("component release failed");
      doThrow(releaseFailure).when(first).unlockExclusive();
      var op = spy(operation(cache, cache));
      manager.acquireExclusiveLockTillOperationComplete(op, first);
      manager.acquireExclusiveLockTillOperationComplete(op, later);
      var applyFailure = new IOException("apply failed");
      if (result == AtomicOperation.CommitResult.IN_DOUBT) {
        doThrow(applyFailure).when(op).commitChanges(42, wal);
      }
      var freezer = AtomicOperationsManager.class.getDeclaredField("writeOperationsFreezer");
      freezer.setAccessible(true);
      var freezerInstance = freezer.get(manager);
      var count = freezerInstance.getClass().getDeclaredField("operationsCount");
      count.setAccessible(true);
      var active = (LongAdder) count.get(freezerInstance);
      primeFreezer(manager);
      assertEquals(1, active.sum());
      Throwable inbound = result == AtomicOperation.CommitResult.ROLLED_BACK
          ? new IOException("rollback") : null;
      try {
        assertSame(releaseFailure, assertThrows(IllegalMonitorStateException.class,
            () -> manager.endAtomicOperation(op, inbound)));
        assertEquals(0, releaseFailure.getSuppressed().length);
        var expectedStatus = switch (result) {
          case ROLLED_BACK -> AtomicOperationStatus.ROLLED_BACK;
          case IN_DOUBT -> AtomicOperationStatus.IN_PROGRESS;
          case APPLIED -> AtomicOperationStatus.PERSISTED;
        };
        assertEquals(result.name(), expectedStatus, tableStatus(currentTable, 42));
        assertEquals(result == AtomicOperation.CommitResult.IN_DOUBT ? 7 : -1,
            currentTable.getSegmentEarliestNotPersistedOperation());
        var order = inOrder(op, currentTable, first, later);
        if (result == AtomicOperation.CommitResult.ROLLED_BACK) {
          verify(op, never()).commitChanges(42, wal);
          order.verify(currentTable).rollbackOperation(42);
        } else {
          order.verify(op).commitChanges(42, wal);
        }
        order.verify(op).publishCommitResult(result);
        if (result == AtomicOperation.CommitResult.APPLIED) {
          order.verify(currentTable).commitOperation(42);
          order.verify(currentTable).persistOperation(42);
        } else {
          verify(currentTable, never()).commitOperation(42);
          verify(currentTable, never()).persistOperation(42);
        }
        order.verify(first).unlockExclusive();
        order.verify(later).unlockExclusive();
        assertFalse(op.lockedComponents().iterator().hasNext());
        assertFalse(op.lockedObjects().iterator().hasNext());
        verify(op, never()).deactivate();
        assertEquals(0, active.sum());
      } finally {
        op.deactivate();
      }
    }
  }

  @Test
  public void layout31RollbackWithoutBookingsPreservesInboundFailureAndDeactivates()
      throws Exception {
    assertLayout31UnlockFailureWithoutBookings(true);
  }

  @Test
  public void layout31ApplyFailureWithoutBookingsRemainsPrimaryAndDeactivates() throws Exception {
    assertLayout31UnlockFailureWithoutBookings(false);
  }

  private void assertLayout31UnlockFailureWithoutBookings(boolean rollback) throws Exception {
    var write = mock(WriteCache.class);
    when(write.usesLogicalPageFiles()).thenReturn(true);
    var op = spy(operation(cache, write));
    var operations = new AtomicOperationsTable(100, 0);
    operations.startOperation(42, 7);
    var manager = new AtomicOperationsManager(storage, operations);
    var component = mock(StorageComponent.class);
    when(component.getLockName()).thenReturn("component");
    when(component.isExclusiveOwner()).thenReturn(true);
    var unlock = new IllegalMonitorStateException("component unlock");
    doThrow(unlock).when(component).unlockExclusive();
    manager.acquireExclusiveLockTillOperationComplete(op, component);
    var primary = new IOException(rollback ? "inbound rollback" : "apply");
    primeFreezer(manager);

    if (rollback) {
      // The caller retains the inbound failure. Ending a rollback must not throw a replacement.
      manager.endAtomicOperation(op, primary);
      verify(op).publishCommitResult(AtomicOperation.CommitResult.ROLLED_BACK);
      verify(op, never()).commitChanges(42, wal);
    } else {
      doThrow(primary).when(op).commitChanges(42, wal);
      assertSame(primary,
          assertThrows(IOException.class, () -> manager.endAtomicOperation(op, null)));
      verify(op).publishCommitResult(AtomicOperation.CommitResult.IN_DOUBT);
    }
    assertArrayEquals(new Throwable[] {unlock}, primary.getSuppressed());
    assertThrows(DatabaseException.class, op::getCommitTs);
  }

  // Query the exact entry without attempting another state transition on it.
  private static AtomicOperationStatus tableStatus(AtomicOperationsTable table, long timestamp)
      throws ReflectiveOperationException {
    var findRange = AtomicOperationsTable.class.getDeclaredMethod("findRange", long.class);
    findRange.setAccessible(true);
    var range = findRange.invoke(table, timestamp);
    var indexOf = range.getClass().getDeclaredMethod("indexOf", long.class);
    indexOf.setAccessible(true);
    var get = range.getClass().getDeclaredMethod("get", int.class);
    get.setAccessible(true);
    var information = get.invoke(range, indexOf.invoke(range, timestamp));
    var status = information.getClass().getDeclaredMethod("status");
    status.setAccessible(true);
    return (AtomicOperationStatus) status.invoke(information);
  }

  private void end(AtomicOperation op) throws IOException {
    var manager = new AtomicOperationsManager(storage, table);
    primeFreezer(manager);
    manager.endAtomicOperation(op, null);
  }

  private void assertRolledBack(AtomicOperationBinaryTracking op) throws IOException {
    assertTrue(op.isRollbackInProgress());
    end(op);
    verify(table).rollbackOperation(42);
    verify(table, never()).commitOperation(anyLong());
    verify(table, never()).persistOperation(anyLong());
    verifyNoInteractions(wal);
  }

  @Test
  public void missingLockRejectsBeforeAnyCacheInspectionAndCaughtFailureCannotCommit()
      throws IOException {
    // Even an existing conflicting file is not inspected until exclusion is established.
    cache.addFile("existing", 7);
    clearInvocations(cache);
    stateLock.exclusiveUnlock();
    var op = operation(cache, cache);
    assertThrows(StorageException.class, () -> op.addFile("existing", 8, false, false));
    verify(cache).getStorageName();
    verifyNoMoreInteractions(cache);
    assertRolledBack(op);
    assertEquals(Integer.valueOf(7), cache.registeredFileId("existing"));
  }

  @Test
  public void cacheConflictAfterEarlierCreationRollsBackWithoutCommittingEndRecord()
      throws IOException {
    // A caller catches the conflict after another file was buffered. The manager must not apply it.
    cache.addFile("existing", 7);
    var readCache = mock(ReadCache.class);
    var op = operation(readCache, cache);
    op.addFile("earlier", 8, false, false);
    assertThrows(StorageException.class, () -> op.addFile("existing", 9, false, false));
    assertRolledBack(op);
    verifyNoInteractions(readCache);
    assertEquals(Integer.valueOf(7), cache.registeredFileId("existing"));
    assertFalse(cache.exists("earlier"));
  }

  @Test
  public void duplicatePendingNameRejectsEvenWithAnotherId() throws IOException {
    var op = operation(mock(ReadCache.class), cache);
    op.addFile("one", 7, false, false);
    assertThrows(StorageException.class, () -> op.addFile("one", 8, false, false));
    assertEquals((1L << 32) | 7, op.loadFile("one", 7));
    assertThrows(StorageException.class, () -> op.loadFile("one", 8));
    assertFalse(op.isFileExists("two", 8));
    verify(cache, times(1)).bookFileId(anyString(), anyLong(), anyBoolean());
    assertNull(cache.registeredFileId("two"));
    assertRolledBack(op);
  }

  @Test
  public void duplicatePendingIdUsesInternalBitsAcrossStorageQualifications() throws IOException {
    var op = operation(mock(ReadCache.class), cache);
    op.addFile("one", 7, false, false);
    assertThrows(StorageException.class,
        () -> op.addFile("two", (2L << 32) | 7, false, false));
    assertEquals((1L << 32) | 7, op.loadFile("one", 7));
    assertFalse(op.isFileExists("two", 7));
    assertThrows(StorageException.class, () -> op.loadFile("two", 7));
    verify(cache, times(1)).bookFileId(anyString(), anyLong(), anyBoolean());
    assertNull(cache.registeredFileId("two"));
    assertRolledBack(op);
  }

  @Test
  public void invalidIdIsRollbackOnlyBeforeBooking() throws IOException {
    var op = operation(cache, cache);
    assertThrows(IllegalArgumentException.class, () -> op.addFile("bad", 0, false, false));
    verify(cache, never()).bookFileId(anyString(), anyLong(), anyBoolean());
    assertRolledBack(op);
  }

  @Test
  public void pendingCreationIsPresentAndOpensBeforePhysicalInstallation() throws IOException {
    var op = operation(mock(ReadCache.class), cache);
    long id = op.addFile("pending", 7, true, false);
    assertFalse(cache.exists("pending"));
    assertTrue(op.isFileExists("pending", (9L << 32) | 7));
    assertEquals(id, op.loadFile("pending", 7));
    assertThrows(StorageException.class, () -> op.isFileExists("pending", 8));
    assertThrows(StorageException.class, () -> op.loadFile("pending", 8));
    verify(cache, never()).loadFile(anyString());
    assertTrue(op.isFileNonDurable(id));
  }

  @Test
  public void pendingDeletionIsAbsentButWrongExpectedIdentityStillFails() throws IOException {
    long id = cache.addFile("committed", 7);
    var op = operation(cache, cache);
    op.deleteFile(id);
    assertFalse(op.isFileExists("committed", 7));
    assertThrows(StorageException.class, () -> op.loadFile("committed", 7));
    assertThrows(StorageException.class, () -> op.isFileExists("committed", 8));
    assertThrows(StorageException.class, () -> op.loadFile("committed", 8));
    verify(cache, never()).loadFile(anyString());
  }

  @Test
  public void committedDeleteAndReaddReusesMatchingIdentityWithoutBooking() throws IOException {
    long id = cache.addFile("committed", 7);
    var op = operation(cache, cache);
    op.deleteFile(id);
    assertEquals(id, op.addFile("committed", (2L << 32) | 7, false, false));
    assertTrue(op.isFileExists("committed", 7));
    assertEquals(id, op.loadFile("committed", 7));
    verify(cache, never()).bookFileId(anyString(), anyLong(), anyBoolean());
    end(op);
    assertTrue(cache.exists("committed"));
    verify(table).commitOperation(42);
    verifyNoInteractions(wal);
  }

  @Test
  public void fileLifecycleQueryTracksOnlyChangedFileIds() throws IOException {
    long replaced = cache.addFile("replaced", 7);
    long untouched = cache.addFile("untouched", 8);
    var op = operation(cache, cache);
    assertFalse(op.hasFileLifecycleChange(replaced));
    assertFalse(op.hasFileLifecycleChange(untouched));
    long added = op.addFile("added", 9, false, false);
    assertTrue(op.hasFileLifecycleChange(added));
    assertFalse(op.hasFileLifecycleChange(replaced));
    op.deleteFile(replaced);
    assertTrue(op.hasFileLifecycleChange(replaced));
    assertEquals(replaced, op.addFile("replaced", 7, false, false));
    assertTrue(op.hasFileLifecycleChange(replaced));
    assertTrue(op.hasFileLifecycleChange(added));
    assertFalse(op.hasFileLifecycleChange(untouched));
  }

  @Test
  public void legacyCommittedDeleteReaddDeleteCommitsDeletion() throws IOException {
    assertCommittedDeleteReaddDelete(false);
  }

  @Test
  public void suppliedCommittedDeleteReaddDeleteCommitsDeletion() throws IOException {
    assertCommittedDeleteReaddDelete(true);
  }

  private void assertCommittedDeleteReaddDelete(boolean supplied) throws IOException {
    // Removing a reused entry must delete the committed file, not just its local overlay.
    wal = spy(new MemoryWriteAheadLog());
    when(storage.getWALInstance()).thenReturn(wal);
    long id = cache.addFile("committed", 7);
    var op = operation(cache, cache);
    op.deleteFile(id);
    assertEquals(id, supplied
        ? op.addFile("committed", id, false, false) : op.addFile("committed", false));
    op.deleteFile(id);
    assertFalse(op.isFileExists("committed", id));
    assertEquals(-1, op.fileIdByName("committed"));
    end(op);
    assertFalse(cache.exists("committed"));
    verify(cache).deleteFile(id, cache);
    verify(cache, never()).bookFileId(anyString());
    verify(cache, never()).bookFileId(anyString(), anyLong(), anyBoolean());
    verify(wal).log(any(FileDeletedWALRecord.class));
    verify(wal, never()).log(any(FileCreatedWALRecord.class));
    verify(table).commitOperation(42);
  }

  @Test
  public void repeatedCommittedReuseKeepsIdentityAndDurabilityChecks() throws IOException {
    // A third add still reuses committed state. Failed checks must leave deletion pending.
    long id = cache.addFile("committed", 7);
    for (boolean supplied : new boolean[] {false, true}) {
      var op = operation(cache, cache);
      op.deleteFile(id);
      op.addFile("committed", false);
      op.deleteFile(id);
      if (supplied) {
        assertThrows(StorageException.class,
            () -> op.addFile("committed", 8, false, false));
        assertThrows(StorageException.class, () -> op.addFile("other", id, false, false));
        assertThrows(StorageException.class, () -> op.addFile("committed", id, true, false));
      } else {
        assertThrows(StorageException.class, () -> op.addFile("committed", true));
        assertFalse(op.isRollbackInProgress());
      }
      assertFalse(op.isFileExists("committed", id));
      assertEquals(id, supplied
          ? op.addFile("committed", (2L << 32) | 7, false, false)
          : op.addFile("committed", false));
      assertEquals(id, op.loadFile("committed", id));
      assertFalse(op.isFileNonDurable(id));
      op.deleteFile(id);
    }
    verify(cache, never()).bookFileId(anyString());
    verify(cache, never()).bookFileId(anyString(), anyLong(), anyBoolean());
  }

  @Test
  public void deletingReusedFileDiscardsPageApplyAndLogsDeletionAfterPageOperations()
      throws IOException {
    // Cover both routes and both pending and already-flushed logical page operations.
    for (boolean supplied : new boolean[] {false, true}) {
      for (boolean flushBeforeDelete : new boolean[] {false, true}) {
        wal = spy(new MemoryWriteAheadLog());
        when(storage.getWALInstance()).thenReturn(wal);
        long id = cache.addFile("changed", 7);
        var op = operation(cache, cache);
        op.deleteFile(id);
        if (supplied) {
          op.addFile("changed", id, false, false);
        } else {
          op.addFile("changed", false);
        }
        var page = op.allocatePageForWrite(id, 0);
        page.getChanges().setByteValue(page.getCachePointer().getBuffer(), (byte) 99, 100);
        op.registerPageOperation(id, 0,
            new TestPageOperation(0, id, 42, new LogSequenceNumber(0, 0), 99));
        op.releasePageFromWrite(page);
        if (flushBeforeDelete) {
          op.flushPendingOperations();
        }
        op.deleteFile(id);
        clearInvocations(cache);
        end(op);
        assertFalse(cache.exists("changed"));
        verify(cache).deleteFile(id, cache);
        verify(cache, never()).loadOrAddForWrite(anyLong(), anyLong(), any(),
            anyBoolean(), any());
        // Recovery sees the deletion after any redo records for the discarded overlay.
        var order = inOrder(wal);
        order.verify(wal).log(any(TestPageOperation.class));
        order.verify(wal).log(any(FileDeletedWALRecord.class));
        order.verify(wal).log(any(AtomicUnitEndRecord.class));
        verify(wal, never()).log(any(FileCreatedWALRecord.class));
      }
    }
  }

  @Test
  public void committedDeleteAndReaddRejectsWrongExpectedId() throws IOException {
    long id = cache.addFile("committed", 7);
    var op = operation(cache, cache);
    op.deleteFile(id);
    assertThrows(StorageException.class, () -> op.addFile("committed", 8, true, false));
    assertRolledBack(op);
    assertTrue(cache.exists("committed"));
  }

  @Test
  public void deletedIdCannotBeReusedUnderAnotherName() throws IOException {
    long id = cache.addFile("committed", 7);
    var op = operation(cache, cache);
    op.deleteFile(id);
    assertThrows(StorageException.class, () -> op.addFile("other", 7, true, false));
    assertRolledBack(op);
    assertNull(cache.registeredFileId("other"));
  }

  @Test
  public void wrongLiveOrNegativeRegistrationFailsBeforeMutatingOpen() throws IOException {
    cache.addFile("live", 7);
    cache.bookFileId("negative", 8, false);
    var op = operation(cache, cache);
    for (String name : new String[] {"live", "negative"}) {
      assertThrows(StorageException.class, () -> op.isFileExists(name, 9));
      assertThrows(StorageException.class, () -> op.loadFile(name, 9));
    }
    verify(cache, never()).loadFile(anyString());
    assertEquals(Integer.valueOf(-8), cache.registeredFileId("negative"));
    assertTrue(op.isFileExists("live", 7));
    assertEquals((1L << 32) | 7, op.loadFile("live", 7));
    assertFalse(op.isFileExists("absent", 9));
    assertThrows(StorageException.class, () -> op.loadFile("absent", 9));
    assertNull(cache.registeredFileId("absent"));
  }

  @Test
  public void nonDurableMemoryCreationInstallsEagerlyAndCommitsWithoutWal() throws IOException {
    var op = operation(cache, cache);
    long id = op.addFile("eager", 7, true, false);
    assertTrue(cache.exists("eager"));
    assertTrue(op.isFileNonDurable(id));
    end(op);
    verify(cache, times(1)).addFile("eager", id, cache, true);
    verify(table).commitOperation(42);
    verify(table).persistOperation(42);
    verifyNoInteractions(wal);
  }

  @Test
  public void releasedCreationLockFailsBeforeCommitInsertionOrWal() throws IOException {
    table = spy(new AtomicOperationsTable(100, 0));
    table.startOperation(42, 3);
    var readCache = mock(ReadCache.class);
    var op = operation(readCache, cache);
    op.addFile("deferred", 7, false, false);
    op.getOrCreateIndexCountDeltas();
    op.getOrCreateHistogramDeltas();
    stateLock.exclusiveUnlock();
    assertThrows(StorageException.class, () -> end(op));
    verifyNoInteractions(readCache, wal);
    verify(table).rollbackOperation(42);
    verify(table, never()).commitOperation(anyLong());
    assertEquals(-1, table.getSegmentEarliestOperationInProgress());
    assertFalse(table.snapshotAtomicOperationTableState(42).inProgressTxs().contains(42));
    verify(storage, never()).persistIndexCountDeltas(any());
    verify(storage, never()).applyIndexCountDeltas(any());
    verify(storage, never()).applyHistogramDeltas(any());
  }

  @Test
  public void eagerMemoryInstallRetainsAcceptedRollbackLeftover() throws IOException {
    // Rollback prevents commit but does not undo the existing eager memory-install policy.
    var op = operation(cache, cache);
    op.addFile("leftover", 7, true, false);
    assertThrows(StorageException.class, () -> op.addFile("leftover", 8, true, false));
    assertRolledBack(op);
    assertTrue(cache.exists("leftover"));
    assertEquals(Integer.valueOf(7), cache.registeredFileId("leftover"));
  }

  @Test
  public void creationLockCoversRealBookingAndDeferredCacheInsertion() throws IOException {
    // Use the real lock and real booking, and observe exclusion at both mutation boundaries.
    doAnswer(invocation -> {
      assertTrue(stateLock.isWriteLockedByCurrentThread());
      return invocation.callRealMethod();
    }).when(cache).bookFileId("deferred", 7, false);
    var readCache = mock(ReadCache.class);
    when(readCache.addFile(eq("deferred"), anyLong(), eq(cache), eq(true)))
        .thenAnswer(invocation -> {
          assertTrue(stateLock.isWriteLockedByCurrentThread());
          return invocation.getArgument(1);
        });
    var op = operation(readCache, cache);
    long id = op.addFile("deferred", 7, true, false);
    end(op);
    verify(readCache).addFile("deferred", id, cache, true);
    verify(table).commitOperation(42);
    verifyNoInteractions(wal);
  }

  @Test
  public void durableCreationKeepsFileCreatedAndCommittingEndWalRecords() throws IOException {
    // Positive control: the supplied route retains ordinary durable WAL publication.
    wal = spy(new MemoryWriteAheadLog());
    when(storage.getWALInstance()).thenReturn(wal);
    var op = operation(cache, cache);
    op.addFile("durable", 7, false, false);
    end(op);
    verify(wal).log(any(FileCreatedWALRecord.class));
    verify(wal).log(any(AtomicUnitEndRecord.class));
    verify(table).commitOperation(42);
  }

  @Test
  public void diskConflictPreservesBytesAndNegativeLookupNeverReactivates() throws Exception {
    // JUnit owns the outside-checkout temporary directory and removes it after the test.
    var path = diskDirectory.getRoot().toPath();
    var executor = Executors.newCachedThreadPool();
    var pool = new ByteBufferPool(4096);
    var disk = spy(new WOWCache(4096, false, pool, new MemoryWriteAheadLog(),
        new DoubleWriteLogNoOP(), 10, 10000, 100, path, "supplied-disk",
        new ClosableLinkedContainer<>(1024), 1,
        ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME, ChecksumMode.StoreAndVerify,
        null, null, false, executor));
    try {
      disk.loadRegisteredFiles();
      long liveId = disk.addFile("live.dat", 7);
      var backing = path.resolve(disk.nativeFileNameById(liveId));
      byte[] bytes = {1, 3, 5, 7};
      Files.write(backing, bytes);
      var op = operation(mock(ReadCache.class), disk);
      assertThrows(StorageException.class, () -> op.addFile("live.dat", 7, false, false));
      assertRolledBack(op);
      assertArrayEquals(bytes, Files.readAllBytes(backing));
      assertEquals(bytes.length, Files.size(backing));

      long deleted = disk.addFile("deleted.dat", 8);
      disk.deleteFile(deleted);
      var lookup = operation(mock(ReadCache.class), disk);
      assertThrows(StorageException.class, () -> lookup.loadFile("deleted.dat", 9));
      assertThrows(StorageException.class, () -> lookup.isFileExists("deleted.dat", 9));
      verify(disk, never()).loadFile(anyString());
      assertEquals(Integer.valueOf(-8), disk.registeredFileId("deleted.dat"));
      assertFalse(lookup.isFileExists("deleted.dat", 8));
    } finally {
      disk.delete();
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      pool.clear();
    }
  }

  @Test
  public void suppliedCommittedReuseRejectsEitherDurabilityChangeBeforeCancellingDeletion()
      throws IOException {
    // Check both directions against cache-side classification and preserve pending deletion.
    for (boolean nonDurable : new boolean[] {false, true}) {
      String name = "durability-" + nonDurable;
      long id = cache.addFile(name, nonDurable ? 8 : 7);
      doAnswer(invocation -> nonDurable).when(cache).isNonDurable(id);
      var op = operation(cache, cache);
      op.deleteFile(id);
      assertThrows(StorageException.class,
          () -> op.addFile(name, id, !nonDurable, false));
      assertFalse(op.isFileExists(name, id));
      assertTrue(op.isRollbackInProgress());
      verify(cache, never()).bookFileId(eq(name), anyLong(), anyBoolean());
    }
  }

  @Test
  public void legacyCommittedReuseRejectsNonDurableToDurableWithoutMarkingRollback()
      throws IOException {
    // Match existing legacy addFile errors: rejection does not mark rollback.
    long id = cache.addFile("non-durable", 7);
    doAnswer(invocation -> true).when(cache).isNonDurable(id);
    var op = operation(cache, cache);
    op.deleteFile(id);
    assertThrows(StorageException.class, () -> op.addFile("non-durable", false));
    assertFalse(op.isFileExists("non-durable", id));
    assertFalse(op.isRollbackInProgress());
    assertEquals(id, op.addFile("non-durable", true));
    assertTrue(op.isFileNonDurable(id));
    verify(cache, never()).bookFileId(anyString());
  }

  @Test
  public void openedIdentityMustStillMatchAfterRegistrationInspection() throws IOException {
    // Model a concurrent replacement between inspection and the mutating open.
    cache.addFile("raced", 7);
    doAnswer(invocation -> (1L << 32) | 8).when(cache).loadFile("raced");
    var op = operation(cache, cache);
    assertThrows(StorageException.class, () -> op.loadFile("raced", 7));
  }

  @Test
  public void memoryPendingRecreationReusesBookingAndDiscardsOldPages() throws IOException {
    wal = spy(new MemoryWriteAheadLog());
    when(storage.getWALInstance()).thenReturn(wal);
    var op = operation(cache, cache);
    long id = op.addFile("recreated", 7, false, false);
    op.allocatePageForWrite(id, 0);
    assertEquals(1, cache.getFilledUpTo(id));
    op.deleteFile(id);
    assertFalse(op.isFileExists("recreated", 7));
    assertFalse(cache.exists("recreated"));
    assertEquals(id, op.addFile("recreated", (2L << 32) | 7, false, false));
    assertEquals(0, cache.getFilledUpTo(id));
    end(op);
    verify(cache, times(1)).bookFileId(anyString(), anyLong(), anyBoolean());
    verify(cache, times(2)).addFile("recreated", id, cache, false);
    verify(wal).log(any(FileCreatedWALRecord.class));
    verify(wal).log(any(AtomicUnitEndRecord.class));
  }

  @Test
  public void cancelledPendingBookingRejectsDifferentNameOrId() throws IOException {
    // Ownership is for the exact pair, even while the creation is absent locally.
    for (boolean changeName : new boolean[] {false, true}) {
      String name = "cancelled-" + changeName;
      long id = changeName ? 8 : 7;
      var op = operation(cache, cache);
      long booked = op.addFile(name, id, false, false);
      op.deleteFile(booked);
      assertThrows(StorageException.class,
          () -> op.addFile(changeName ? "other" : name, changeName ? id : 9, false, false));
      assertFalse(op.isFileExists(name, id));
      assertTrue(op.isRollbackInProgress());
      verify(cache, times(1)).bookFileId(eq(name), anyLong(), anyBoolean());
    }
  }

  @Test
  public void diskPendingRecreationReusesBookingAndCreatesDurableFile() throws Exception {
    // A real disk booking remains negative until the single commit-time installation.
    var path = diskDirectory.getRoot().toPath();
    var executor = Executors.newCachedThreadPool();
    var pool = new ByteBufferPool(4096);
    wal = spy(new MemoryWriteAheadLog());
    when(storage.getWALInstance()).thenReturn(wal);
    var disk = spy(new WOWCache(4096, false, pool, wal,
        new DoubleWriteLogNoOP(), 10, 10000, 100, path, "recreated-disk",
        new ClosableLinkedContainer<>(1024), 1,
        ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME, ChecksumMode.StoreAndVerify,
        null, null, false, executor));
    try {
      disk.loadRegisteredFiles();
      var readCache = mock(ReadCache.class);
      when(readCache.addFile(anyString(), anyLong(), eq(disk), anyBoolean()))
          .thenAnswer(invocation -> disk.addFile(invocation.getArgument(0),
              invocation.getArgument(1)));
      var op = operation(readCache, disk);
      long id = op.addFile("recreated.dat", 7, false, false);
      op.deleteFile(id);
      assertFalse(op.isFileExists("recreated.dat", 7));
      assertThrows(StorageException.class, () -> op.loadFile("recreated.dat", 7));
      assertEquals(id, op.addFile("recreated.dat", (2L << 32) | 7, false, false));
      end(op);
      verify(disk, times(1)).bookFileId(anyString(), anyLong(), anyBoolean());
      verify(readCache, times(1)).addFile("recreated.dat", id, disk, false);
      assertTrue(Files.exists(path.resolve(disk.nativeFileNameById(id))));
      verify(wal).log(any(FileCreatedWALRecord.class));
      verify(wal).log(any(AtomicUnitEndRecord.class));

      // The cancelled booking also blocks either kind of conflicting pair on disk.
      for (boolean changeName : new boolean[] {false, true}) {
        String name = "cancelled-" + changeName;
        long expectedId = changeName ? 9 : 8;
        var rejected = operation(readCache, disk);
        long booked = rejected.addFile(name, expectedId, false, false);
        rejected.deleteFile(booked);
        assertThrows(StorageException.class, () -> rejected.addFile(
            changeName ? "other" : name, changeName ? expectedId : 10, false, false));
        assertFalse(rejected.isFileExists(name, expectedId));
        assertTrue(rejected.isRollbackInProgress());
        verify(disk, times(1)).bookFileId(eq(name), anyLong(), anyBoolean());
      }
    } finally {
      disk.delete();
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      pool.clear();
    }
  }

  @Test
  public void layout31FinalizationReleasesOnlyOwnedUnpublishedBookings() throws Exception {
    var path = diskDirectory.getRoot().toPath();
    var executor = Executors.newCachedThreadPool();
    var pool = new ByteBufferPool(4096);
    wal = spy(new MemoryWriteAheadLog());
    org.mockito.Mockito.doReturn(new LogSequenceNumber(0, Integer.MAX_VALUE))
        .when(wal).getFlushedLsn();
    when(storage.getWALInstance()).thenReturn(wal);
    var disk = new WOWCache(4096, false, pool, wal, new DoubleWriteLogNoOP(), 0, 10000,
        100, path, "owned", new ClosableLinkedContainer<>(1024), 1,
        ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME, ChecksumMode.StoreAndVerify,
        null, null, false, executor);
    var read = spy(new LockFreeReadCache(pool, 64L * 1024 * 1024, 4096));
    try {
      disk.setStorageFormat(StorageFormat.LAYOUT_31);
      disk.loadRegisteredFiles();
      disk.pauseBackgroundFlush();
      for (int scenario = 0; scenario < 6; scenario++) {
        var identity = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 700 + scenario);
        var name = PageFileNames.layout28(identity);
        long expected = identity.internalId();
        if (scenario == 1) {
          disk.bookFileId(name, expected, false);
        }
        var op = operation(read, disk);
        long id = op.addFile(name, expected, false, scenario == 1);
        if (scenario == 0 || scenario == 1) {
          op.rollbackInProgress();
        } else if (scenario == 2 || scenario == 3) {
          op.deleteFile(id);
          if (scenario == 3) {
            assertThrows(StorageException.class, () -> op.addFile(name, expected, false, false));
            assertTrue(op.isRollbackInProgress());
          }
        } else if (scenario == 4) {
          // Validation fails before cache application when creation exclusion is lost.
          stateLock.exclusiveUnlock();
        } else {
          var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 800);
          var secondName = PageFileNames.layout28(second);
          long secondId = op.addFile(secondName, second.internalId(), false, false);
          initStatePage(op, id);
          initStatePage(op, secondId);
          var applied = new java.util.concurrent.atomic.AtomicInteger();
          doAnswer(invocation -> {
            if (applied.incrementAndGet() == 2) {
              throw new IOException("partial apply");
            }
            return invocation.callRealMethod();
          }).when(read).addFile(anyString(), anyLong(), eq(disk), anyBoolean(), any());
          assertThrows(IOException.class, () -> end(op));
          assertEquals(2, applied.get());
          // Iteration order is not a contract. Exactly one published file survives.
          assertTrue(disk.exists(id) != disk.exists(secondId));
          assertEquals(disk.exists(secondId) ? Integer.valueOf(second.internalId()) : null,
              disk.registeredFileId(secondName));
          assertEquals(disk.exists(id) ? Integer.valueOf(identity.internalId()) : null,
              disk.registeredFileId(name));
          continue;
        }
        if (scenario == 4) {
          try {
            assertThrows(StorageException.class, () -> end(op));
          } finally {
            stateLock.exclusiveLock();
          }
        } else {
          end(op);
        }
        var pageFile = path.resolve(PageFileNames.layout28DiskName(identity));
        assertEquals(scenario == 1 ? Integer.valueOf(-identity.internalId()) : null,
            disk.registeredFileId(name));
        assertFalse(Files.exists(pageFile));
      }
    } finally {
      read.deleteStorage(disk);
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      pool.clear();
    }
  }

  /** Every creation entry point refuses a cancelled name or normalized ID and forces rollback. */
  @Test
  public void identityAwareCancellationRefusesAllCreationFormsEvenWhenCaught() throws Exception {
    for (int mode = 0; mode < 5; mode++) {
      var write = mock(WriteCache.class);
      var read = mock(ReadCache.class);
      when(write.usesLogicalPageFiles()).thenReturn(true);
      var identity = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 910);
      String name = PageFileNames.layout28(identity);
      long id = (1L << 32) | identity.internalId();
      when(write.bookFileIdWithOwnership(name, null, false))
          .thenReturn(new WriteCache.FileBooking(id, () -> {
          }));
      var op = operation(read, write);
      op.addFile(name, mode == 4);
      op.deleteFile(id);
      int form = mode;
      assertThrows(StorageException.class, () -> {
        switch (form) {
          case 0, 4 -> op.addFile(name, false);
          case 1 -> op.addFile(name, identity.internalId(), false, false);
          case 2 -> op.addFile("another-name", (9L << 32) | identity.internalId(), false, false);
          default -> op.addFile(name, identity.internalId() + 1L, false, true);
        }
      });
      assertTrue(op.isRollbackInProgress());
      end(op);
      verifyNoInteractions(read);
    }
    verifyNoInteractions(wal);
    verify(table, times(5)).rollbackOperation(42);
    verify(table, never()).commitOperation(anyLong());
  }

  @Test
  public void layout31ApplyFailureRetainsPrimaryWhenBookingReleaseFails() throws Exception {
    assertLayout31ReleaseFailure(true);
  }

  @Test
  public void layout31BookingReleaseFailureAfterApplyKeepsAppliedState() throws Exception {
    assertLayout31ReleaseFailure(false);
  }

  private void assertLayout31ReleaseFailure(boolean failApply) throws Exception {
    var executor = Executors.newCachedThreadPool();
    var pool = new ByteBufferPool(4096);
    wal = spy(new MemoryWriteAheadLog());
    doReturn(new LogSequenceNumber(0, Integer.MAX_VALUE)).when(wal).getFlushedLsn();
    // Hold back the memory WAL's inline persistence callback to observe COMMITTED distinctly.
    doNothing().when(wal).addEventAt(any(), any());
    when(storage.getWALInstance()).thenReturn(wal);
    when(storage.getIdGen()).thenReturn(new AtomicOperationIdGen());
    var operations = new AtomicOperationsTable(100, 0);
    var manager = new AtomicOperationsManager(storage, operations);
    when(storage.getAtomicOperationsManager()).thenReturn(manager);
    var component = new StorageComponent(storage, "completion", ".dat", "completion", true) {
    };
    var disk = spy(new WOWCache(4096, false, pool, wal, new DoubleWriteLogNoOP(), 0, 10000,
        100, diskDirectory.getRoot().toPath(), "completion", new ClosableLinkedContainer<>(1024), 1,
        ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME, ChecksumMode.StoreAndVerify,
        null, null, false, executor));
    var read = spy(new LockFreeReadCache(pool, 64L * 1024 * 1024, 4096));
    try {
      disk.setStorageFormat(StorageFormat.LAYOUT_31);
      disk.loadRegisteredFiles();
      disk.pauseBackgroundFlush();
      var op = spy(newOperation(read, disk));
      manager.acquireExclusiveLockTillOperationComplete(op, component);

      long segment = wal.activeSegment();
      var files = new PageFileIdentity[failApply ? 2 : 1];
      var ids = new long[files.length];
      var cleanup = new IllegalStateException("booking release");
      var releases = new AtomicInteger();
      var cancelled = new String[2];
      for (int i = 0; i < cancelled.length; i++) {
        var identity = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 900 + i);
        var name = PageFileNames.layout28(identity);
        cancelled[i] = name;
        doAnswer(invocation -> {
          WriteCache.FileBooking booking = (WriteCache.FileBooking) invocation.callRealMethod();
          return new WriteCache.FileBooking(booking.fileId(), () -> {
            assertTrue(component.isExclusiveOwner());
            booking.release().run();
            // Fault the first of these releases, whichever booking drains first.
            if (releases.incrementAndGet() == 1) {
              if (!failApply) {
                // A state check after exception delivery cannot prove this ordering.
                assertAppliedPageAndTableState(read, disk, ids[0], operations, segment);
              }
              throw cleanup;
            }
          });
        }).when(disk).bookFileIdWithOwnership(eq(name), any(), eq(false));
        op.deleteFile(op.addFile(name, identity.internalId(), false, false));
        assertEquals(Integer.valueOf(-identity.internalId()), disk.registeredFileId(name));
      }

      for (int i = 0; i < files.length; i++) {
        files[i] = new PageFileIdentity(PageFileRole.RECORD_DATA, 910 + i);
        ids[i] = op.addFile(PageFileNames.layout28(files[i]), files[i].internalId(), false, false);
        var page = op.allocatePageForWrite(ids[i], 0);
        try {
          new PaginatedCollectionStateV2(page).setFileSize(137);
        } finally {
          op.releasePageFromWrite(page);
        }
      }
      var apply = new IOException("second file installation");
      var installs = new AtomicInteger();
      if (failApply) {
        doAnswer(invocation -> {
          if (installs.incrementAndGet() == 2) {
            throw apply;
          }
          return invocation.callRealMethod();
        }).when(read).addFile(anyString(), anyLong(), eq(disk), anyBoolean(), any());
      }

      var freezer = AtomicOperationsManager.class.getDeclaredField("writeOperationsFreezer");
      freezer.setAccessible(true);
      var count = freezer.getType().getDeclaredField("operationsCount");
      count.setAccessible(true);
      var admissions = (LongAdder) count.get(freezer.get(manager));
      assertEquals(0, admissions.sum());
      manager.startToApplyOperations(op);
      assertEquals(segment, operations.getSegmentEarliestOperationInProgress());
      assertEquals(1, admissions.sum());
      assertTrue(component.isExclusiveOwner());
      var delivered = new AtomicReference<AtomicOperation.CommitResult>();
      op.registerCommitResult(ids[0], (id, result) -> delivered.set(result));

      if (failApply) {
        assertSame(apply,
            assertThrows(IOException.class, () -> manager.endAtomicOperation(op, null)));
        assertArrayEquals(new Throwable[] {cleanup}, apply.getSuppressed());
        assertEquals(2, installs.get());
        assertTrue(disk.exists(ids[0]) != disk.exists(ids[1]));
        assertEquals(segment, operations.getSegmentEarliestOperationInProgress());
      } else {
        assertSame(cleanup, assertThrows(IllegalStateException.class,
            () -> manager.endAtomicOperation(op, null)));
        assertEquals(0, cleanup.getSuppressed().length);
        assertAppliedPageAndTableState(read, disk, ids[0], operations, segment);
      }
      assertEquals(failApply ? AtomicOperation.CommitResult.IN_DOUBT
          : AtomicOperation.CommitResult.APPLIED, delivered.get());
      for (int i = 0; i < files.length; i++) {
        assertEquals(disk.exists(ids[i]) ? Integer.valueOf(files[i].internalId()) : null,
            disk.registeredFileId(PageFileNames.layout28(files[i])));
      }
      assertEquals(2, releases.get());
      for (var name : cancelled) {
        assertNull(disk.registeredFileId(name));
      }
      assertFalse(component.isExclusiveOwner());
      verify(op).deactivate();
      assertEquals(0, admissions.sum());
    } finally {
      read.deleteStorage(disk);
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      pool.clear();
    }
  }

  private static void assertAppliedPageAndTableState(ReadCache read, WriteCache disk,
      long id, AtomicOperationsTable operations, long segment) {
    try {
      var page = read.loadForRead(id, 0, disk, true);
      try {
        assertEquals(137, new PaginatedCollectionStateV2(page).getFileSize());
      } finally {
        read.releaseFromRead(page);
      }
    } catch (IOException e) {
      throw new AssertionError("Could not read the applied page", e);
    }
    assertEquals(-1, operations.getSegmentEarliestOperationInProgress());
    assertEquals(segment, operations.getSegmentEarliestNotPersistedOperation());
  }

  private static void initStatePage(AtomicOperation op, long id) throws IOException {
    final var page = op.allocatePageForWrite(id, 0);
    try {
      new PaginatedCollectionStateV2(page).setFileSize(0);
    } finally {
      op.releasePageFromWrite(page);
    }
  }

  // Cleanup failures preserve the commit failure, drain remaining releases and deactivate the op.
  @Test
  public void bookingReleaseFailureIsSuppressedAndFinalizationContinues() throws Exception {
    var read = mock(ReadCache.class);
    var write = mock(WriteCache.class);
    when(write.usesLogicalPageFiles()).thenReturn(true);
    var manager = new AtomicOperationsManager(storage, table);
    when(storage.getAtomicOperationsManager()).thenReturn(manager);
    var component = new StorageComponent(storage, "rollback", ".dat", "rollback", true) {
    };
    var first = new IllegalStateException("release one");
    var second = new AssertionError("release two");
    when(write.bookFileIdWithOwnership("one", null, false))
        .thenReturn(new WriteCache.FileBooking(7, () -> {
          assertTrue(component.isExclusiveOwner());
          throw first;
        }));
    when(write.bookFileIdWithOwnership("two", null, false))
        .thenReturn(new WriteCache.FileBooking(8, () -> {
          assertTrue(component.isExclusiveOwner());
          throw second;
        }));
    var op = operation(read, write);
    op.addFile("one", false);
    op.addFile("two", false);
    op.rollbackInProgress();
    var primary = new IOException("primary");
    manager.acquireExclusiveLockTillOperationComplete(op, component);
    var delivered = new AtomicReference<AtomicOperation.CommitResult>();
    op.registerCommitResult(7, (id, result) -> delivered.set(result));
    primeFreezer(manager);
    manager.endAtomicOperation(op, primary);
    assertEquals(AtomicOperation.CommitResult.ROLLED_BACK, delivered.get());
    assertArrayEquals(new Throwable[] {first}, primary.getSuppressed());
    assertArrayEquals(new Throwable[] {second}, first.getSuppressed());
    assertThrows(com.jetbrains.youtrackdb.internal.core.exception.DatabaseException.class,
        () -> op.addFile("inactive", false));
    op.releaseFileBookings();
  }

  @Test
  public void layout31FinalizationRethrowsFirstCleanupErrorAndSuppressesLaterFailuresInOrder()
      throws IOException {
    assertLayout31FinalizationFailureOrder(null, new AssertionError("booking release"));
  }

  @Test
  public void layout31FinalizationSkipsSelfSuppressionAndSuppressesLaterFailuresInOrder()
      throws IOException {
    var primary = new AssertionError("inbound rollback and booking release");
    assertLayout31FinalizationFailureOrder(primary, primary);
  }

  private void assertLayout31FinalizationFailureOrder(Error primary, Error booking)
      throws IOException {
    var write = mock(WriteCache.class);
    when(write.usesLogicalPageFiles()).thenReturn(true);
    var op = spy(operation(cache, write));
    op.rollbackInProgress();
    var component = mock(StorageComponent.class);
    when(component.getLockName()).thenReturn("component");
    when(component.isExclusiveOwner()).thenReturn(true);
    var unlock = new IllegalMonitorStateException("component unlock");
    var deactivate = new AssertionError("deactivate");
    doThrow(booking).when(op).releaseFileBookings();
    doThrow(unlock).when(component).unlockExclusive();
    doThrow(deactivate).when(op).deactivate();

    var manager = new AtomicOperationsManager(storage, table);
    manager.acquireExclusiveLockTillOperationComplete(op, component);
    primeFreezer(manager);

    if (primary == null) {
      assertSame(booking, assertThrows(AssertionError.class,
          () -> manager.endAtomicOperation(op, null)));
    } else {
      manager.endAtomicOperation(op, primary);
    }
    assertArrayEquals(new Throwable[] {unlock, deactivate}, booking.getSuppressed());
    var order = inOrder(op, component);
    order.verify(op).releaseFileBookings();
    order.verify(component).unlockExclusive();
    order.verify(op).deactivate();
  }

  @Test
  public void preflaggedRollbackWithNullErrorIsRecordedAsRollback() throws IOException {
    // Direct N42 regression, independent of which creation rejection set the flag.
    var op = operation(cache, cache);
    op.rollbackInProgress();
    assertRolledBack(op);
  }
}
