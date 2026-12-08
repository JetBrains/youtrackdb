package com.jetbrains.youtrackdb.internal.core.storage.disk;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.ignoreStubs;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.ZipOutputStream;
import org.junit.Test;
import org.mockito.Mockito;

public class BackupAllocatedBlankPageTest {

  @Test
  public void failedCopyUnlocksTheOrdinaryPageBeforeReleasingItsPin() throws Exception {
    final var storage = mock(DiskStorage.class, Mockito.CALLS_REAL_METHODS);
    final var read = mock(ReadCache.class);
    final var write = mock(WriteCache.class);
    setField(storage, "readCache", read);
    setField(storage, "writeCache", write);
    when(write.pageSize()).thenReturn(128);
    final var entry = mock(CacheEntry.class);
    final var pointer = mock(CachePointer.class);
    when(read.silentLoadForRead(1, 2, write, true)).thenReturn(entry);
    when(entry.acquireSharedLock()).thenReturn(23L);
    when(entry.getCachePointer()).thenReturn(pointer);
    when(pointer.getBuffer()).thenReturn(ByteBuffer.allocate(128).order(ByteOrder.nativeOrder()));
    final var stream = mock(ZipOutputStream.class);
    final var data = new byte[136];
    final var failure = new IOException("copy failed");
    doThrow(failure).when(stream).write(data);

    assertSame(failure, assertThrows(IOException.class, () -> storage.copyBackupPage(
        1, 2, null, stream, null, null, data, new LogSequenceNumber[1])));

    final var order = inOrder(read, entry, stream);
    order.verify(read).silentLoadForRead(1, 2, write, true);
    order.verify(entry).acquireSharedLock();
    order.verify(entry).getCachePointer();
    order.verify(stream).write(data);
    order.verify(entry).releaseSharedLock(23L);
    order.verify(read).releaseFromRead(entry);
  }

  @Test
  public void missingWrittenPagePreservesTheEofCauseWithoutAPageFallback() throws Exception {
    final var storage = mock(DiskStorage.class, Mockito.CALLS_REAL_METHODS);
    final var read = new LockFreeReadCache(mock(ByteBufferPool.class), 1024, 128, 0, 0);
    final var write = mock(WriteCache.class);
    final var stream = mock(ZipOutputStream.class);
    setField(storage, "readCache", read);
    setField(storage, "writeCache", write);
    final var failure = new EOFException("missing written page");
    // The real read cache wraps checked I/O from the non-extending probe.
    when(write.getStorageName()).thenReturn("backup");
    when(write.loadIfPresent(1, 2, true)).thenThrow(failure);

    final var reported = assertThrows(StorageException.class, () -> storage.copyBackupPage(
        1, 2, null, stream, null, null, new byte[136], new LogSequenceNumber[1]));
    assertSame(failure, reported.getCause());
    verify(write).getId();
    verify(write).loadIfPresent(1, 2, true);
    verifyNoMoreInteractions(ignoreStubs(write));
    verifyNoInteractions(stream);
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Class<?> type = DiskStorage.class;
    while (type != null) {
      try {
        final var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
        return;
      } catch (NoSuchFieldException ignored) {
        type = type.getSuperclass();
      }
    }
    throw new NoSuchFieldException(name);
  }
}
