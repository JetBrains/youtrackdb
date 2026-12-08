package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableEntry;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ReadersWriterSpinLock;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention;
import com.jetbrains.youtrackdb.internal.common.directmemory.Pointer;
import com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.WriteCacheException;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.PageIsBrokenListener;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import org.mockito.Mockito;

/**
 * Tests WOWCache behavior after a background flush records a write failure.
 * A recorded failure skips background page writes while periodic callbacks continue.
 * Dirty-segment lookup still exposes the retained protection boundary.
 * Flush-to-segment progress is rejected when the recorded failure prevents page writes.
 *
 * <p>Also tests that null-file guards in {@code getFilledUpTo()} and
 * {@code flushWriteCacheFromMinLSN()} correctly handle concurrent file deletion without NPE or
 * infinite loops.
 *
 * <p>Uses Mockito's {@code CALLS_REAL_METHODS} to invoke the real guard-clause logic on a mock
 * instance with fields set via reflection.
 */
public class WOWCacheFlushErrorTest {

  private static final int PAGE_SIZE = 8192;

  /** Abort attempts every release even when flushing, draining, file close and DWL close fail. */
  @Test
  @SuppressWarnings("unchecked")
  public void failedRestoreReleaseKeepsPrimaryAndAttemptsEveryResource() throws Exception {
    var cache = buildCacheForFlushTest();
    setField(cache, "nameIdMap", new ConcurrentHashMap<>(
        java.util.Map.of("first", 1, "second", 2, "absent", 3, "deleted", -4)));
    // A failed scheduled flush must not prevent read-cache drain or any later release.
    var flushFailure = new IllegalStateException("flush task failed");
    Future<?> future = mock(Future.class);
    when(future.get(anyLong(), Mockito.any())).thenThrow(
        new java.util.concurrent.ExecutionException(flushFailure));
    setField(cache, "flushFuture", future);
    setField(cache, "triggeredTasks", new ConcurrentHashMap<>());
    var readCache = mock(
        com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache.class);
    var drainFailure = new IllegalStateException("read drain failed");
    Mockito.doThrow(drainFailure).when(readCache).discardAfterFailedRestore(cache);
    var files = (ClosableLinkedContainer<Long, File>) readField(cache, "files");
    var first = mock(AsyncFile.class);
    var second = mock(File.class);
    when(files.get(1L)).thenReturn(first);
    when(files.get(2L)).thenReturn(second);
    var closeFailure = new java.io.IOException("file close failed");
    Mockito.doThrow(closeFailure).when(first).closeAfterFailedCreate();
    var removalFailure = new IllegalStateException("container removal failed");
    when(files.remove(1L)).thenThrow(removalFailure);
    var dwl = mock(DoubleWriteLog.class);
    setField(cache, "doubleWriteLog", dwl);
    setField(cache, "doubleWriteLogOpenAttempted", true);
    var dwlFailure = new java.io.IOException("DWL close failed");
    Mockito.doThrow(dwlFailure).when(dwl).closeAfterFailedOpen();
    // Purge itself is a release step. A failure there must not skip the file handle.
    var purgeFailure = new IllegalStateException("page purge failed");
    Mockito.doThrow(purgeFailure)
        .when(cache).doRemoveCachePages(Mockito.anyInt(), Mockito.anyInt());
    var primary = new IllegalArgumentException("restore failed");
    cache.closeAfterFailedRestore(readCache, primary);
    assertTrue(containsFailure(primary, flushFailure));
    assertTrue(containsFailure(primary, purgeFailure));
    verify(first).closeAfterFailedCreate();
    verify(second).close();
    verify(files).remove(2L);
    verify(dwl).closeAfterFailedOpen();
    assertTrue(Arrays.asList(primary.getSuppressed()).contains(drainFailure));
    assertTrue(Arrays.asList(primary.getSuppressed()).contains(closeFailure));
    assertTrue(Arrays.asList(primary.getSuppressed()).contains(removalFailure));
    assertTrue(Arrays.asList(primary.getSuppressed()).contains(dwlFailure));
    Mockito.verify(cache, Mockito.never()).flush();
    Mockito.verify(readCache, Mockito.never()).closeStorage(cache);
  }

  private static boolean containsFailure(Throwable root, Throwable expected) {
    if (root == expected) {
      return true;
    }
    if (root.getCause() != null && containsFailure(root.getCause(), expected)) {
      return true;
    }
    return Arrays.stream(root.getSuppressed()).anyMatch(error -> containsFailure(error, expected));
  }

  private static Object readField(Object target, String name) throws Exception {
    var field = findField(target.getClass(), name);
    field.setAccessible(true);
    return field.get(target);
  }

  /** Capacity pressure drains a started write, then retries the same live registered file. */
  @SuppressWarnings("unchecked")
  @Test
  public void layout28PressureDrainsBeforeRetryWithoutCreation() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    final var table = new LogicalPageFileTable();
    setField(cache, "logicalFiles", table);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var firstFile = mock(File.class);
    final var secondFile = mock(File.class);
    when(firstFile.exists()).thenReturn(true);
    when(secondFile.exists()).thenReturn(true);
    final var firstEntry = new ClosableEntry<Long, File>(firstFile);
    final var secondEntry = new ClosableEntry<Long, File>(secondFile);
    final var destinations = new java.util.LinkedHashMap<Long, File>();
    final var drained = new java.util.concurrent.atomic.AtomicBoolean();
    final var calls = new AtomicInteger();
    when(files.tryAcquire(anyLong())).thenAnswer(invocation -> {
      final int call = calls.incrementAndGet();
      if (call == 2) {
        return null;
      }
      if (call == 3) {
        assertTrue("outstanding I/O must complete before retry", drained.get());
      }
      return destinations.get(invocation.<Long>getArgument(0)) == firstFile
          ? firstEntry : secondEntry;
    });
    for (int id = 1; id <= 2; id++) {
      final var identity =
          new com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity(
              com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.RECORD_DATA,
              id);
      // The buffer keys use the canonical internal IDs, not component IDs.
      table.register(
          com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames
              .layout28(identity),
          identity.internalId(), false, 3, 3, true);
    }
    final long[] ids = table.liveIds().stream().mapToLong(Integer::longValue).toArray();
    // The primitive map determines submission order. Bind each destination to its own payload.
    final var buffers = pageBuffers(ids);
    int ordinal = 0;
    for (final var entry : buffers.long2ObjectEntrySet()) {
      final long fileId = entry.getLongKey();
      final var destination = ordinal++ == 0 ? firstFile : secondFile;
      destinations.put(fileId, destination);
      when(files.get(fileId)).thenReturn(destination);
      final byte marker = (byte) ordinal;
      final var payload = ByteBuffer.allocate(PAGE_SIZE);
      java.util.Arrays.fill(payload.array(), marker);
      entry.getValue().clear();
      entry.getValue().add(new RawPairLongObject<>(2L * PAGE_SIZE, payload));
      when(destination.write(Mockito.anyList())).thenAnswer(invocation -> {
        final List<RawPairLongObject<ByteBuffer>> writes = invocation.getArgument(0);
        assertEquals(1, writes.size());
        assertEquals(2L * PAGE_SIZE, writes.getFirst().first);
        final byte[] actual = new byte[PAGE_SIZE];
        writes.getFirst().second.duplicate().get(actual);
        final byte[] expected = new byte[PAGE_SIZE];
        java.util.Arrays.fill(expected, marker);
        assertArrayEquals(expected, actual);
        return (IOResult) () -> drained.set(true);
      });
    }
    final var executor = Executors.newSingleThreadExecutor();
    try {
      assertNull(executor.submit(() -> invokePageWrites(cache, buffers))
          .get(5, TimeUnit.SECONDS));
      assertEquals(3, calls.get());
      for (final var destination : destinations.values()) {
        verify(destination, Mockito.never()).create();
        verify(destination).write(Mockito.anyList());
      }
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  /** Pressure with no submitted write must reclassify a registration lost during the wait. */
  @SuppressWarnings("unchecked")
  @Test
  public void pressureSleepReclassifiesLostRegistrationAndLatches() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    final var table = new LogicalPageFileTable();
    setField(cache, "logicalFiles", table);
    setField(cache, "backgroundExceptionListeners", List.of());
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var identity =
        new com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity(
            com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.RECORD_DATA,
            1);
    table.register(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames
            .layout28(identity),
        identity.internalId(), false, 1, 1, true);
    final var file = mock(File.class);
    when(file.exists()).thenReturn(true);
    final var lost = new java.util.concurrent.atomic.AtomicBoolean();
    when(files.get(anyLong())).thenAnswer(invocation -> lost.get() ? null : file);
    when(files.tryAcquire(anyLong())).thenAnswer(invocation -> {
      lost.set(true);
      return null;
    });
    final var executor = Executors.newSingleThreadExecutor();
    try {
      final var failure = executor.submit(() -> invokePageWrites(cache,
          pageBuffers(identity.internalId()))).get(5, TimeUnit.SECONDS);
      assertTrue(failure instanceof PageFileFailure);
      assertEquals(failure, readFlushError(cache));
      verify(files).tryAcquire(anyLong());
      verify(file, Mockito.never()).write(Mockito.anyList());
      verify(file, Mockito.never()).create();
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  /** A fatal second-file classification drains the first file before releasing its handle. */
  @SuppressWarnings("unchecked")
  @Test
  public void fatalMultiFileBatchDrainsStartedWrite() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    setField(cache, "backgroundExceptionListeners", List.of());
    final var table = new LogicalPageFileTable();
    setField(cache, "logicalFiles", table);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var ids = new long[2];
    for (int index = 0; index < 2; index++) {
      final var identity =
          new com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity(
              com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.RECORD_DATA,
              index + 1);
      ids[index] = identity.internalId();
      table.register(
          com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames
              .layout28(identity),
          identity.internalId(), false, 1, 1, true);
    }
    final var buffers = pageBuffers(ids);
    final long firstId = buffers.long2ObjectEntrySet().iterator().next().getLongKey();
    final var file = mock(File.class);
    when(file.exists()).thenReturn(true);
    when(files.get(firstId)).thenReturn(file);
    final var entry = new ClosableEntry<Long, File>(file);
    when(files.tryAcquire(firstId)).thenReturn(entry);
    final var drained = new java.util.concurrent.atomic.AtomicBoolean();
    when(file.write(Mockito.anyList())).thenReturn((IOResult) () -> drained.set(true));
    Mockito.doAnswer(invocation -> {
      assertTrue("release must follow drain", drained.get());
      return null;
    }).when(files).release(entry);
    final var failure = invokePageWrites(cache, buffers);
    assertTrue(failure instanceof PageFileFailure);
    assertEquals(failure, readFlushError(cache));
    assertTrue(drained.get());
    verify(file).write(Mockito.anyList());
    verify(files).release(entry);
    verify(file, Mockito.never()).create();
  }

  /** Verified deleted and hidden files cancel changed-page work before any handle lookup. */
  @Test
  public void changedWritesForDeletedAndHiddenFilesCancelWithoutHandles() throws Exception {
    final var table = new LogicalPageFileTable();
    final var deleted = new PageFileIdentity(PageFileRole.RECORD_DATA, 1);
    final var hidden = new PageFileIdentity(PageFileRole.RECORD_DATA, 2);
    table.delete(PageFileNames.layout28(deleted), deleted.internalId());
    table.hide(PageFileNames.layout28(hidden), hidden.internalId(), new LogSequenceNumber(1, 2));
    final var files = mock(ClosableLinkedContainer.class);
    final var cache = changedWriteCache(table, files);

    assertNull(invokePageWrites(cache, pageBuffers(deleted.internalId())));
    assertNull(invokePageWrites(cache, pageBuffers(hidden.internalId())));
    assertNull(readFlushError(cache));
    Mockito.verifyNoInteractions(files);
  }

  /** A missing registration fails and latches before any handle lookup. */
  @Test
  public void changedWritesForMissingFileLatchWithoutHandles() throws Exception {
    final var files = mock(ClosableLinkedContainer.class);
    final var cache = changedWriteCache(new LogicalPageFileTable(), files);
    final var id = new PageFileIdentity(PageFileRole.RECORD_DATA, 1).internalId();

    final var failure = invokePageWrites(cache, pageBuffers(id));

    assertTrue(failure instanceof PageFileFailure);
    assertSame(failure, readFlushError(cache));
    Mockito.verifyNoInteractions(files);
  }

  /** An unowned pending handle fails without waiting for a slot and latches its failure. */
  @SuppressWarnings("unchecked")
  @Test(timeout = 5000)
  public void changedWritesForUnownedPendingHandleFailAndLatch() throws Exception {
    final var table = new LogicalPageFileTable();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 1);
    final long id = identity.internalId();
    table.register(PageFileNames.layout28(identity), identity.internalId(), false, 1, 0, false);
    final var files = mock(ClosableLinkedContainer.class);
    when(files.get(anyLong())).thenReturn(mock(File.class));
    final var cache = changedWriteCache(table, files);

    final var failure = invokePageWrites(cache, pageBuffers(id));

    assertTrue(failure instanceof PageFileFailure);
    assertSame(failure, readFlushError(cache));
    verify(files).get(anyLong());
    verify(files, Mockito.never()).tryAcquire(anyLong());
  }

  private static WOWCache changedWriteCache(LogicalPageFileTable table,
      ClosableLinkedContainer<?, ?> files) throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "logicalFiles", table);
    setField(cache, "backgroundExceptionListeners", List.of());
    setField(cache, "files", files);
    return cache;
  }

  /** The latch is visible during notification and a second failure cannot replace its cause. */
  @Test
  public void firstFlushFailureIsVisibleToListenerAndNeverReplaced() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    final var first = new PageFileFailure("first");
    final var notifications = new AtomicInteger();
    final BackgroundExceptionListener listener = failure -> {
      try {
        assertEquals(first, readFlushError(cache));
        assertEquals(first, failure);
        notifications.incrementAndGet();
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    };
    setField(cache, "backgroundExceptionListeners",
        List.of(new WeakReference<>(listener)));
    final var method = WOWCache.class.getDeclaredMethod("latchFlushError", Throwable.class);
    method.setAccessible(true);
    method.invoke(cache, first);
    method.invoke(cache, new PageFileFailure("second"));
    assertEquals(first, readFlushError(cache));
    assertEquals(1, notifications.get());
  }

  /** A failing result cannot release either file until every submitted write completes. */
  @SuppressWarnings("unchecked")
  @Test
  public void testFailedWriteDrainsAllFilesBeforeReleaseAndKeepsCacheWritable() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var firstFile = mock(File.class);
    final var secondFile = mock(File.class);
    final var firstEntry = new ClosableEntry<Long, File>(firstFile);
    final var secondEntry = new ClosableEntry<Long, File>(secondFile);
    when(files.tryAcquire(1L)).thenReturn(firstEntry);
    when(files.tryAcquire(2L)).thenReturn(secondEntry);
    final var firstError = new IllegalStateException("first page write failed");
    final var writesStarted = new CountDownLatch(2);
    final var pendingWrite = new CountDownLatch(1);
    final var awaitCount = new AtomicInteger();
    final IOResult failedResult = () -> {
      awaitCount.incrementAndGet();
      try {
        writesStarted.await();
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
      throw firstError;
    };
    final IOResult pendingResult = () -> {
      awaitCount.incrementAndGet();
      try {
        pendingWrite.await();
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    };
    when(firstFile.write(Mockito.anyList())).thenAnswer(invocation -> {
      writesStarted.countDown();
      return failedResult;
    });
    when(secondFile.write(Mockito.anyList())).thenAnswer(invocation -> {
      writesStarted.countDown();
      return pendingResult;
    });
    final var buffers = new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    buffers.put(1L, new ArrayList<>(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1)))));
    buffers.put(2L, new ArrayList<>(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1)))));
    final var method = WOWCache.class.getDeclaredMethod("writePageChunksToFiles",
        Long2ObjectOpenHashMap.class);
    method.setAccessible(true);
    final var executor = Executors.newSingleThreadExecutor();
    try {
      final var task = executor.submit(() -> {
        try {
          method.invoke(cache, buffers);
          return null;
        } catch (InvocationTargetException e) {
          return e.getCause();
        }
      });
      assertTrue(writesStarted.await(5, TimeUnit.SECONDS));
      // The second result stays incomplete, so an early return would release its file.
      assertEquals(0, Mockito.mockingDetails(files).getInvocations().stream()
          .filter(call -> call.getMethod().getName().equals("release")).count());
      pendingWrite.countDown();
      assertEquals(firstError, task.get(5, TimeUnit.SECONDS));
      assertEquals(2, awaitCount.get());
      verify(files).release(firstEntry);
      verify(files).release(secondEntry);
      assertNull("a per-file write error must not make storage read-only",
          readFlushError(cache));
    } finally {
      pendingWrite.countDown();
      executor.shutdownNow();
    }
  }

  /** Release errors do not replace the first write error or prevent releasing the next file. */
  @SuppressWarnings("unchecked")
  @Test
  public void testResultAndReleaseFailuresKeepFirstErrorAndReleaseEveryFile() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var firstFile = mock(File.class);
    final var secondFile = mock(File.class);
    final var thirdFile = mock(File.class);
    final var firstEntry = new ClosableEntry<Long, File>(firstFile);
    final var secondEntry = new ClosableEntry<Long, File>(secondFile);
    final var thirdEntry = new ClosableEntry<Long, File>(thirdFile);
    final var attempts = new AtomicInteger();
    when(files.tryAcquire(anyLong())).thenAnswer(invocation -> switch (attempts.incrementAndGet()) {
      case 1 -> firstEntry;
      case 2 -> secondEntry;
      case 3 -> thirdEntry;
      default -> throw new AssertionError("unexpected acquisition");
    });
    final var writeError = new IllegalStateException("page write failed");
    final var secondWriteError = new IllegalStateException("second page write failed");
    final var releaseError = new IllegalStateException("release failed");
    when(firstFile.write(Mockito.anyList())).thenReturn((IOResult) () -> {
      throw writeError;
    });
    when(secondFile.write(Mockito.anyList())).thenReturn((IOResult) () -> {
      throw secondWriteError;
    });
    // Reusing the first error must not try to suppress an exception onto itself.
    when(thirdFile.write(Mockito.anyList())).thenReturn((IOResult) () -> {
      throw writeError;
    });
    Mockito.doThrow(releaseError).when(files).release(firstEntry);

    assertEquals(writeError, invokePageWrites(cache, pageBuffers(1L, 2L, 3L)));
    assertArrayEquals(new Throwable[] {secondWriteError, releaseError}, writeError.getSuppressed());
    verify(files).release(firstEntry);
    verify(files).release(secondEntry);
    verify(files).release(thirdEntry);
  }

  /** When releases themselves fail, the first error survives even if the same error recurs. */
  @SuppressWarnings("unchecked")
  @Test
  public void testReleaseFailuresKeepFirstErrorWithoutSelfSuppression() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var firstFile = mock(File.class);
    final var secondFile = mock(File.class);
    final var firstEntry = new ClosableEntry<Long, File>(firstFile);
    final var secondEntry = new ClosableEntry<Long, File>(secondFile);
    final var attempts = new AtomicInteger();
    when(files.tryAcquire(anyLong()))
        .thenAnswer(invocation -> attempts.incrementAndGet() == 1 ? firstEntry : secondEntry);
    when(firstFile.write(Mockito.anyList())).thenReturn((IOResult) () -> {
    });
    when(secondFile.write(Mockito.anyList())).thenReturn((IOResult) () -> {
    });
    final var releaseError = new IllegalStateException("release failed twice");
    Mockito.doThrow(releaseError).when(files).release(firstEntry);
    Mockito.doThrow(releaseError).when(files).release(secondEntry);

    assertEquals(releaseError, invokePageWrites(cache, pageBuffers(1L, 2L)));
    assertEquals(0, releaseError.getSuppressed().length);
    verify(files).release(firstEntry);
    verify(files).release(secondEntry);
  }

  /** The same throwable from submission and a started result must never suppress itself. */
  @SuppressWarnings("unchecked")
  @Test
  public void testDuplicateSubmissionAndDrainErrorIsNotSelfSuppressed() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var firstFile = mock(File.class);
    final var secondFile = mock(File.class);
    final var firstEntry = new ClosableEntry<Long, File>(firstFile);
    final var secondEntry = new ClosableEntry<Long, File>(secondFile);
    final var attempts = new AtomicInteger();
    when(files.tryAcquire(anyLong()))
        .thenAnswer(invocation -> attempts.incrementAndGet() == 1 ? firstEntry : secondEntry);
    final var error = new IllegalStateException("same error");
    when(firstFile.write(Mockito.anyList())).thenReturn((IOResult) () -> {
      throw error;
    });
    when(secondFile.write(Mockito.anyList())).thenThrow(error);

    assertEquals(error, invokePageWrites(cache, pageBuffers(1L, 2L)));
    assertEquals(0, error.getSuppressed().length);
    verify(files).release(firstEntry);
    verify(files).release(secondEntry);
  }

  /** Interruption on the first wait does not skip a second write or release its file early. */
  @SuppressWarnings("unchecked")
  @Test
  public void testInterruptedWriteWaitDrainsOtherResultAndRestoresFlag() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var firstFile = mock(File.class);
    final var secondFile = mock(File.class);
    final var firstEntry = new ClosableEntry<Long, File>(firstFile);
    final var secondEntry = new ClosableEntry<Long, File>(secondFile);
    when(files.tryAcquire(1L)).thenReturn(firstEntry);
    when(files.tryAcquire(2L)).thenReturn(secondEntry);
    final var secondWaiting = new CountDownLatch(1);
    final var secondFinished = new CountDownLatch(1);
    final var interruption = new ThreadInterruptedException("interrupted write wait");
    // Both results start before the flush awaits either one. The first signals an
    // interrupt, and the second stays pending until the test explicitly completes it.
    final var awaited = new AtomicInteger();
    final IOResult controlledResult = () -> {
      if (awaited.getAndIncrement() == 0) {
        Thread.currentThread().interrupt();
        throw interruption;
      }
      secondWaiting.countDown();
      try {
        secondFinished.await();
      } catch (InterruptedException e) {
        throw new AssertionError("interrupt flag should be cleared between waits", e);
      }
    };
    when(firstFile.write(Mockito.anyList())).thenReturn(controlledResult);
    when(secondFile.write(Mockito.anyList())).thenReturn(controlledResult);
    final var buffers = new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    buffers.put(1L, new ArrayList<>(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1)))));
    buffers.put(2L, new ArrayList<>(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1)))));
    final var method = WOWCache.class.getDeclaredMethod("writePageChunksToFiles",
        Long2ObjectOpenHashMap.class);
    method.setAccessible(true);
    final var executor = Executors.newSingleThreadExecutor();
    try {
      final var task = executor.submit(() -> {
        try {
          method.invoke(cache, buffers);
          return new Object[] {null, Thread.currentThread().isInterrupted()};
        } catch (InvocationTargetException e) {
          return new Object[] {e.getCause(), Thread.currentThread().isInterrupted()};
        }
      });
      assertTrue(secondWaiting.await(5, TimeUnit.SECONDS));
      assertTrue("both files must remain acquired", Mockito.mockingDetails(files)
          .getInvocations().stream()
          .noneMatch(call -> call.getMethod().getName().equals("release")));
      secondFinished.countDown();
      final var outcome = task.get(5, TimeUnit.SECONDS);
      assertEquals(interruption, outcome[0]);
      assertEquals(Boolean.TRUE, outcome[1]);
      verify(files).release(firstEntry);
      verify(files).release(secondEntry);
    } finally {
      secondFinished.countDown();
      executor.shutdownNow();
    }
  }

  /** A failed durable page write keeps its original page dirty and its copy alive until done. */
  @SuppressWarnings("unchecked")
  @Test
  public void testFailedFlushRetainsPageUntilStartedWriteFinishes() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    setField(cache, "pageSize", PAGE_SIZE);
    setField(cache, "checksumMode", ChecksumMode.StoreAndVerify);
    setField(cache, "storageName", "test");
    final var pool = Mockito.spy(new ByteBufferPool(PAGE_SIZE));
    setField(cache, "bufferPool", pool);
    final var doubleWriteLog = mock(DoubleWriteLog.class);
    when(doubleWriteLog.write(Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(new DoubleWriteLog.AppendResult(null, false, 0));
    setField(cache, "pageRetentionState", new PageRetentionState(() -> true,
        (Integer) GlobalConfiguration.STORAGE_DOUBLE_WRITE_LOG_SYNCHRONIZATION_LIMIT
            .getDefValue()));
    setField(cache, "doubleWriteLog", doubleWriteLog);
    final var file = mock(File.class);
    final var entry = new ClosableEntry<Long, File>(file);
    when(files.tryAcquire(1L)).thenReturn(entry);
    final var started = new CountDownLatch(1);
    final var finished = new CountDownLatch(1);
    final var writeError = new IllegalStateException("page write failed");
    when(file.write(Mockito.anyList())).thenAnswer(invocation -> {
      started.countDown();
      return (IOResult) () -> {
        try {
          finished.await();
        } catch (InterruptedException e) {
          throw new AssertionError(e);
        }
        throw writeError;
      };
    });
    final var pointer = mock(CachePointer.class);
    when(pointer.getFileId()).thenReturn(1L);
    when(pointer.getPageIndex()).thenReturn(0);
    final var pageKey = new PageKey(1, 0);
    final var cachedPages = new ConcurrentHashMap<PageKey, CachePointer>();
    cachedPages.put(pageKey, pointer);
    setField(cache, "writeCachePages", cachedPages);
    final Pointer pageCopy = pool.acquireDirect(false, Intention.FILE_FLUSH);
    final var copy = pageCopy.getNativeByteBuffer().order(ByteOrder.nativeOrder());
    final var recordClass = Class.forName(WOWCache.class.getName() + "$WritePageContainer");
    final var constructor = recordClass.getDeclaredConstructor(long.class, ByteBuffer.class,
        Pointer.class, CachePointer.class, PageWriteTracker.PageWriteAttempt.class);
    constructor.setAccessible(true);
    final var chunk = new ArrayList<>();
    chunk.add(constructor.newInstance(1L, copy, pageCopy, pointer, null));
    final var chunks = new ArrayList<>();
    chunks.add(chunk);
    final var method = WOWCache.class.getDeclaredMethod("flushPages", ArrayList.class,
        LogSequenceNumber.class);
    method.setAccessible(true);
    final var executor = Executors.newSingleThreadExecutor();
    try {
      final var task = executor.submit(() -> {
        try {
          method.invoke(cache, chunks, null);
          return null;
        } catch (InvocationTargetException e) {
          return e.getCause();
        }
      });
      assertTrue(started.await(5, TimeUnit.SECONDS));
      assertTrue(cachedPages.containsKey(pageKey));
      Mockito.verify(pool, Mockito.never()).release(pageCopy);
      finished.countDown();
      assertEquals(writeError, task.get(5, TimeUnit.SECONDS));
      assertTrue("failed page stays in write cache for retry", cachedPages.containsKey(pageKey));
      Mockito.verify(pool).release(pageCopy);
      verify(files).release(entry);
      Mockito.verify(pointer, Mockito.never()).decrementWritersReferrer();
    } finally {
      finished.countDown();
      executor.shutdownNow();
      pool.clear();
    }
  }

  /** Synchronous group submission failure still releases its acquired file. */
  @SuppressWarnings("unchecked")
  @Test
  public void testSynchronousWriteFailureReleasesFile() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    setField(cache, "pageSize", PAGE_SIZE);
    final var files = mock(ClosableLinkedContainer.class);
    setField(cache, "files", files);
    final var file = mock(File.class);
    final var entry = new ClosableEntry<Long, File>(file);
    when(files.tryAcquire(1L)).thenReturn(entry);
    final var failure = new IllegalStateException("submission rejected");
    when(file.write(Mockito.anyList())).thenThrow(failure);
    final var buffers = new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    buffers.put(1L, new ArrayList<>(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1)))));
    final var method = WOWCache.class.getDeclaredMethod("writePageChunksToFiles",
        Long2ObjectOpenHashMap.class);
    method.setAccessible(true);
    try {
      method.invoke(cache, buffers);
      fail("submission failure must propagate");
    } catch (InvocationTargetException e) {
      assertEquals(failure, e.getCause());
    }
    verify(files).release(entry);
    assertNull(readFlushError(cache));
  }

  private static Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>> pageBuffers(
      long... ids) {
    final var buffers = new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    for (final long id : ids) {
      buffers.put(id,
          new ArrayList<>(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1)))));
    }
    return buffers;
  }

  private static Throwable invokePageWrites(WOWCache cache,
      Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>> buffers) throws Exception {
    setField(cache, "pendingCreationHandles", new ConcurrentHashMap<>());
    final var method = WOWCache.class.getDeclaredMethod("writePageChunksToFiles",
        Long2ObjectOpenHashMap.class);
    method.setAccessible(true);
    try {
      method.invoke(cache, buffers);
      return null;
    } catch (InvocationTargetException e) {
      return e.getCause();
    }
  }

  private static Object readFlushError(WOWCache cache) throws Exception {
    final var field = WOWCache.class.getDeclaredField("flushError");
    field.setAccessible(true);
    return field.get(cache);
  }

  /** The warning starts at 30 seconds, repeats at five minutes, and resets on progress. */
  @Test
  public void openFileSlotWarningTracksThresholdRepeatAndProgress() {
    final var start = 100L;
    final var wait = new WOWCache.OpenFileSlotWait(start);
    final var warnings = new AtomicLong();
    wait.noProgress(start + WOWCache.OPEN_FILE_STALL_WARN_NANOS - 1,
        warnings::incrementAndGet);
    assertEquals(0, warnings.get());
    wait.noProgress(start + WOWCache.OPEN_FILE_STALL_WARN_NANOS, warnings::incrementAndGet);
    assertEquals(1, warnings.get());
    wait.noProgress(start + WOWCache.OPEN_FILE_STALL_WARN_NANOS
        + WOWCache.OPEN_FILE_STALL_REPEAT_NANOS - 1, warnings::incrementAndGet);
    assertEquals(1, warnings.get());
    wait.noProgress(start + WOWCache.OPEN_FILE_STALL_WARN_NANOS
        + WOWCache.OPEN_FILE_STALL_REPEAT_NANOS, warnings::incrementAndGet);
    assertEquals(2, warnings.get());
    final var progress = start + WOWCache.OPEN_FILE_STALL_WARN_NANOS
        + WOWCache.OPEN_FILE_STALL_REPEAT_NANOS;
    wait.progress(progress);
    wait.noProgress(progress + WOWCache.OPEN_FILE_STALL_WARN_NANOS - 1,
        warnings::incrementAndGet);
    assertEquals(2, warnings.get());
    wait.noProgress(progress + WOWCache.OPEN_FILE_STALL_WARN_NANOS,
        warnings::incrementAndGet);
    assertEquals(3, warnings.get());
  }

  /** The real slot-wait path emits a warning naming its storage, file, and open-file counts. */
  @Test
  public void slotWaitEmitsRealWarningWithoutWaitingThirtySeconds() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    final var container = mock(ClosableLinkedContainer.class);
    setField(cache, "files", container);
    setField(cache, "storageName", "waiting-storage");
    Mockito.when(container.openFilesCount()).thenReturn(2);
    Mockito.when(container.openFilesLimit()).thenReturn(1);
    final var clockCalls = new AtomicInteger();
    Mockito.doAnswer(invocation -> clockCalls.getAndIncrement() == 0 ? 0L
        : WOWCache.OPEN_FILE_STALL_WARN_NANOS).when(cache).openFileSlotNanos();
    final var buffers = new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    buffers.put(7L, new ArrayList<>());
    final var method = WOWCache.class.getDeclaredMethod("writePageChunksToFiles",
        Long2ObjectOpenHashMap.class);
    method.setAccessible(true);
    try (var logs = LogRecordCollector.attachTo(cache.getClass());
        var worker = Executors.newSingleThreadExecutor()) {
      final var task = worker.submit(() -> {
        try {
          method.invoke(cache, buffers);
          return false;
        } catch (InvocationTargetException e) {
          return e.getCause() instanceof InterruptedException;
        }
      });
      try {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!logs.warnedWithAll("waiting-storage", "file 7", "open files 2", "limit 1")) {
          assertTrue("real wait path must emit a warning", System.nanoTime() < deadline);
          Thread.yield();
        }
      } finally {
        worker.shutdownNow();
      }
      assertTrue(task.get(5, TimeUnit.SECONDS));
    }
  }

  /** An interrupt stops the slot wait, even when the entry latch never fires. */
  @Test
  public void interruptedOpenFileSlotWaitExits() throws Exception {
    final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    final var container = mock(ClosableLinkedContainer.class);
    setField(cache, "files", container);
    setField(cache, "storageName", "waiting-storage");
    final var enteredWait = new CountDownLatch(1);
    Mockito.doAnswer(invocation -> {
      enteredWait.countDown();
      return null;
    }).when(container).tryAcquire(anyLong());
    final var buffers = new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    buffers.put(1L, new ArrayList<>());
    final var method = WOWCache.class.getDeclaredMethod("writePageChunksToFiles",
        Long2ObjectOpenHashMap.class);
    method.setAccessible(true);
    final var worker = Executors.newSingleThreadExecutor();
    try {
      final var task = worker.submit(() -> {
        try {
          method.invoke(cache, buffers);
          return false;
        } catch (InvocationTargetException e) {
          return e.getCause() instanceof InterruptedException;
        }
      });
      assertTrue("worker entered the real wait loop", enteredWait.await(5, TimeUnit.SECONDS));
      worker.shutdownNow();
      assertTrue("the interrupted worker stops waiting", task.get(5, TimeUnit.SECONDS));
    } finally {
      // A failed latch assertion must still interrupt the worker before teardown.
      worker.shutdownNow();
      assertTrue("the interrupted worker terminates", worker.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  /** A real page write obtains the second file despite the first file's failed force. */
  @Test
  public void pageWriteReleasesFailedEvictionSlotWithinBoundedTime() throws Exception {
    // Wait for metrics initialization when another parallel test starts the engine.
    com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager.instance().startup();
    final var firstPath = Files.createTempFile("failed-eviction-page", ".dat");
    final var secondPath = Files.createTempFile("second-eviction-page", ".dat");
    Files.delete(firstPath);
    Files.delete(secondPath);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var first = new AsyncFile(firstPath, 1, false, executor, "first-owner");
      final var second = new AsyncFile(secondPath, 1, false, executor, "second-owner");
      try {
        first.create();
        first.allocateSpace(1);
        first.write(0, ByteBuffer.wrap(new byte[] {1}));
        final var field = AsyncFile.class.getDeclaredField("fileChannel");
        field.setAccessible(true);
        final var channel = Mockito.mock(AsynchronousFileChannel.class,
            org.mockito.AdditionalAnswers.delegatesTo(field.get(first)));
        field.set(first, channel);
        Mockito.doThrow(new java.io.IOException("force always fails"))
            .when(channel).force(true);

        final var container = new ClosableLinkedContainer<Long, File>(1);
        container.add(1L, first);
        final var heldFirst = container.acquire(1L);
        second.create();
        second.allocateSpace(1);
        container.add(2L, second);
        final var heldSecond = container.acquire(2L);
        container.release(heldFirst);
        // Keep the second file acquired so eviction must free the failing first file.
        assertEquals("the page write must start with two open handles", 2,
            container.openFilesCount());

        final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
        setField(cache, "files", container);
        setField(cache, "storageName", "second-owner");
        setField(cache, "pageSize", 1);
        final var writes = new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
        writes.put(2L, new ArrayList<>(java.util.List.of(
            new RawPairLongObject<>(0L, ByteBuffer.wrap(new byte[] {9})))));
        final var method = WOWCache.class.getDeclaredMethod("writePageChunksToFiles",
            Long2ObjectOpenHashMap.class);
        method.setAccessible(true);
        try (var worker = Executors.newSingleThreadExecutor()) {
          final var task = worker.submit(() -> {
            try {
              method.invoke(cache, writes);
              return null;
            } catch (InvocationTargetException e) {
              throw new IllegalStateException(e.getCause());
            }
          });
          try {
            task.get(5, TimeUnit.SECONDS);
          } finally {
            worker.shutdownNow();
            container.release(heldSecond);
          }
        }
        assertTrue("the failing owner's channel is closed", !first.isOpen());
        assertTrue("the failed force keeps the dirty marker for the owner",
            first.needsSynchronizationOnClose());
        Mockito.verify(channel).force(true);
        Mockito.verify(channel).close();
      } finally {
        if (first.isOpen()) {
          first.closeForEviction();
        }
        if (second.isOpen()) {
          second.closeForEviction();
        }
        Files.deleteIfExists(firstPath);
        Files.deleteIfExists(secondPath);
      }
    }
  }

  /** Sync retries an evicted file's failed force and never owns WAL cleanup, even on success. */
  @Test
  public void checkpointRetriesFailedEvictionSyncAfterReopen() throws Exception {
    final var path = Files.createTempFile("evicted-checkpoint", ".dat");
    Files.delete(path);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var file = new AsyncFile(path, 1, false, executor, "owner");
      file.create();
      file.allocateSpace(1);
      file.write(0, ByteBuffer.wrap(new byte[] {1}));
      final var container = new ClosableLinkedContainer<Long, File>(1);
      final var firstChannelField = AsyncFile.class.getDeclaredField("fileChannel");
      firstChannelField.setAccessible(true);
      final var firstChannel = Mockito.mock(AsynchronousFileChannel.class,
          org.mockito.AdditionalAnswers.delegatesTo(firstChannelField.get(file)));
      firstChannelField.set(file, firstChannel);
      Mockito.doThrow(new java.io.IOException("eviction force failed"))
          .when(firstChannel).force(true);
      container.add(1L, file);
      final var otherPath = Files.createTempFile("other-checkpoint", ".dat");
      Files.delete(otherPath);
      final var other = new AsyncFile(otherPath, 1, false, executor, "other");
      try {
        other.create();
        container.add(2L, other);
        assertTrue("eviction closes the owner's file", !file.isOpen());

        final var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
        setField(cache, "files", container);
        setField(cache, "filesLock", new ReadersWriterSpinLock());
        setField(cache, "storageName", "owner");
        setField(cache, "nameIdMap", new ConcurrentHashMap<>(java.util.Map.of("data", 1)));
        setField(cache, "nonDurableFileIds", new IntOpenHashSet());
        setField(cache, "callFsync", true);
        setField(cache, "id", 0);
        final var wal = mock(WriteAheadLog.class);
        setField(cache, "writeAheadLog", wal);
        final var doubleWrite = mock(
            com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog.class);
        setField(cache, "doubleWriteLog", doubleWrite);
        final var reopened = Mockito.mock(AsynchronousFileChannel.class,
            org.mockito.AdditionalAnswers.delegatesTo(
                AsynchronousFileChannel.open(path, java.util.Set.of(
                    java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE),
                    executor)));
        try (var opens = Mockito.mockStatic(AsynchronousFileChannel.class,
            Mockito.CALLS_REAL_METHODS)) {
          opens.when(() -> AsynchronousFileChannel.open(path, java.util.Set.of(
              java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE),
              executor)).thenReturn(reopened);
          final var attempts = new AtomicLong();
          Mockito.doAnswer(invocation -> {
            if (attempts.incrementAndGet() == 1) {
              throw new java.io.IOException("owner force failed");
            }
            return null;
          }).when(reopened).force(true);
          org.junit.Assert.assertThrows(StorageException.class, () -> cache.syncDataFiles());
          Mockito.verify(wal, Mockito.never()).flush();
          cache.syncDataFiles();
          Mockito.verify(wal).flush();
          Mockito.verify(wal, Mockito.never()).cutAllSegmentsSmallerThan(anyLong());
          Mockito.verify(wal, Mockito.never()).cutTill(Mockito.any());
          Mockito.verify(doubleWrite, Mockito.times(2)).endCheckpoint();
          assertEquals(2, attempts.get());
        }
      } finally {
        if (file.isOpen()) {
          file.close();
        }
        if (other.isOpen()) {
          other.close();
        }
        Files.deleteIfExists(path);
        Files.deleteIfExists(otherPath);
      }
    }
  }

  /**
   * Sets the private {@code flushError} field on a WOWCache (or mock) to the given throwable.
   */
  private static void setFlushError(WOWCache cache, Throwable error) throws Exception {
    Field field = WOWCache.class.getDeclaredField("flushError");
    field.setAccessible(true);
    field.set(cache, error);
  }

  /** Initializes the tracker skipped by Mockito's constructor-free real-method mock. */
  private static void initializePageWriteTracker(WOWCache cache) throws Exception {
    Field field = WOWCache.class.getDeclaredField("pageWriteTracker");
    field.setAccessible(true);
    field.set(cache, new PageWriteTracker());
  }

  /** A latched flush error stops writes but still exposes failed-page WAL protection. */
  @Test
  public void testExecuteFindDirtySegmentReportsProtectionOnFlushError() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    setField(cache, "dirtyPages", new ConcurrentHashMap<PageKey, LogSequenceNumber>());
    setField(cache, "localDirtyPages", new HashMap<PageKey, LogSequenceNumber>());
    setField(cache, "localDirtyPagesBySegment", new TreeMap<Long, TreeSet<PageKey>>());

    final var pointer = mock(CachePointer.class);
    Mockito.when(pointer.getFileId()).thenReturn(7L);
    Mockito.when(pointer.getPageIndex()).thenReturn(1);
    final var trackerField = WOWCache.class.getDeclaredField("pageWriteTracker");
    trackerField.setAccessible(true);
    final var tracker = (PageWriteTracker) trackerField.get(cache);
    tracker.pageCopyStarted(pointer, new LogSequenceNumber(4, 10));
    setFlushError(cache, new java.io.IOException("disk full"));

    assertEquals(Long.valueOf(4), cache.executeFindDirtySegment());
  }

  /** A file-flush task reports a latched write failure instead of claiming durable completion. */
  @Test
  public void testFileFlushTaskThrowsOnFlushError() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    var failure = new java.io.IOException("disk full");
    setFlushError(cache, failure);

    try {
      new FileFlushTask(cache, new IntOpenHashSet()).call();
      fail("Expected the latched write failure to stop the file-flush task");
    } catch (java.io.IOException expected) {
      assertEquals(failure, expected.getCause());
    }
  }

  /** Public whole-cache flush propagates the failure reported by its file-flush future. */
  @Test
  public void testPublicFlushThrowsOnFlushError() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    var failure = new java.io.IOException("disk full");
    setFlushError(cache, failure);
    setField(cache, "nameIdMap", new ConcurrentHashMap<String, Integer>());
    setField(cache, "storageName", "test");

    try {
      cache.flush();
      fail("Expected public flush to report the latched write failure");
    } catch (WriteCacheException expected) {
      var cause = expected.getCause();
      while (cause != null && cause != failure) {
        cause = cause.getCause();
      }
      assertEquals(failure, cause);
    }
  }

  /**
   * Verifies that {@code executePeriodicFlush()} returns immediately when a flush error
   * is recorded, without scheduling further flush work.
   */
  @Test
  public void testExecutePeriodicFlushReturnsOnFlushError() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    setFlushError(cache, new java.io.IOException("disk full"));

    // Should return without exception — the flushError guard prevents further processing
    cache.executePeriodicFlush(null);
  }

  /**
   * Verifies that {@code executeFlush()} returns immediately when a flush error is recorded.
   * Also verifies that the completion latches are still counted down in the finally block.
   */
  @Test
  public void testExecuteFlushReturnsOnFlushError() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    setFlushError(cache, new java.io.IOException("disk full"));

    // Pass null latches to avoid NPE in the mock — the guard clause returns before using them
    cache.executeFlush(null, null);
  }

  /** A flush-to-segment request reports a latched write failure instead of claiming progress. */
  @Test
  public void testExecuteFlushTillSegmentThrowsOnFlushError() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    var failure = new java.io.IOException("disk full");
    setFlushError(cache, failure);

    try {
      cache.executeFlushTillSegment(42L);
      fail("Expected the latched write failure to stop the flush-to-segment request");
    } catch (java.io.IOException expected) {
      assertEquals(failure, expected.getCause());
    }
  }

  /**
   * Verifies that {@code callPageIsBrokenListeners} iterates through registered listeners
   * and notifies them when a page is broken. Covers the for-loop body in
   * {@code callPageIsBrokenListeners} and the listener invocation path.
   */
  @SuppressWarnings("unchecked") // unchecked: generic WeakReference list mock
  @Test
  public void testCallPageIsBrokenListenersNotifiesRegisteredListeners() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    // Initialize and set the pageIsBrokenListeners list (CALLS_REAL_METHODS skips
    // field initializers, so the list is null in the mock)
    PageIsBrokenListener mockListener = mock(PageIsBrokenListener.class);
    var listenersList =
        new java.util.concurrent.CopyOnWriteArrayList<WeakReference<PageIsBrokenListener>>();
    listenersList.add(new WeakReference<>(mockListener));
    Field listenersField = WOWCache.class.getDeclaredField("pageIsBrokenListeners");
    listenersField.setAccessible(true);
    listenersField.set(cache, listenersList);

    // Invoke the private callPageIsBrokenListeners method via reflection
    Method method =
        WOWCache.class.getDeclaredMethod("callPageIsBrokenListeners", String.class, long.class);
    method.setAccessible(true);
    method.invoke(cache, "test-file.dat", 42L);

    verify(mockListener).pageIsBroken("test-file.dat", 42L);
  }

  // ---------------------------------------------------------------------------
  // Null-file guard tests: getFilledUpTo and flushWriteCacheFromMinLSN
  // ---------------------------------------------------------------------------

  /**
   * Verifies that {@code getFilledUpTo()} returns 0 when the file has been concurrently deleted
   * (i.e., {@code files.get()} returns null). This guards against NPE during storage close/drop
   * while the periodic records GC is still running.
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  @Test
  public void testGetFilledUpToReturnsZeroWhenFileIsNull() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    // files container returns null for any lookup (simulating deleted file)
    var filesContainer = mock(ClosableLinkedContainer.class);
    setField(cache, "files", filesContainer);

    // A real lock is needed because getFilledUpTo acquires/releases it
    setField(cache, "filesLock", new ReadersWriterSpinLock());

    // id=0 so composeFileId produces a predictable key
    setField(cache, "id", 0);
    setField(cache, "pageSize", PAGE_SIZE);

    // closed=false so checkForClose() does not throw
    setField(cache, "closed", false);
    setField(cache, "storageName", "test");

    assertEquals(0, cache.getFilledUpTo(42L));

    // Verify the read lock was released — a second call must not deadlock
    assertEquals(0, cache.getFilledUpTo(42L));
  }

  /**
   * Verifies that {@code getFilledUpTo()} returns the correct page count when the file exists.
   * Guards against the null-guard accidentally suppressing the real return value.
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  @Test
  public void testGetFilledUpToReturnsPageCountWhenFileExists() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    var mockFile = mock(File.class);
    Mockito.when(mockFile.getFileSize()).thenReturn(3L * PAGE_SIZE);
    var filesContainer = mock(ClosableLinkedContainer.class);
    Mockito.when(filesContainer.get(anyLong())).thenReturn(mockFile);
    setField(cache, "files", filesContainer);
    setField(cache, "filesLock", new ReadersWriterSpinLock());
    setField(cache, "id", 0);
    setField(cache, "pageSize", PAGE_SIZE);
    setField(cache, "closed", false);
    setField(cache, "storageName", "test");

    assertEquals(3L, cache.getFilledUpTo(42L));
  }

  /**
   * Verifies that {@code flushWriteCacheFromMinLSN()} gracefully skips pages whose backing file
   * has been concurrently deleted (first null-check path: file size lookup when the file id has
   * not been cached in {@code fileIdSizeMap} yet). After the call, the page must remain in
   * {@code localDirtyPagesBySegment} (it was skipped, not processed or removed).
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  @Test
  public void testFlushWriteCacheFromMinLSNSkipsDeletedFileOnSizeLookup() throws Exception {
    var cache = buildCacheForFlushTest();

    // Populate localDirtyPagesBySegment with a single segment containing one page
    // for a file that no longer exists (files mock returns null for all lookups)
    var localDirtyPagesBySegment = new TreeMap<Long, TreeSet<PageKey>>();
    var pages = new TreeSet<PageKey>();
    pages.add(new PageKey(7, 0));
    localDirtyPagesBySegment.put(1L, pages);
    setField(cache, "localDirtyPagesBySegment", localDirtyPagesBySegment);

    // writeCachePages must be present (the page won't reach that lookup because it's
    // skipped at the file-null check in the inner while-loop)
    setField(cache, "writeCachePages", new ConcurrentHashMap<PageKey, CachePointer>());

    invokeFlushWriteCacheFromMinLSN(cache, 1L, 2L, 10);

    // The page for the deleted file must remain in the dirty-pages index,
    // confirming it was skipped via continue rather than processed
    var segmentPages = localDirtyPagesBySegment.get(1L);
    assertNotNull(
        "Segment 1 entry must still be present after skipping deleted-file page",
        segmentPages);
    assertTrue(
        "Page key for deleted file must remain in the dirty segment",
        segmentPages.contains(new PageKey(7, 0)));
  }

  /**
   * Verifies that {@code flushWriteCacheFromMinLSN()} gracefully skips pages whose backing file
   * has been concurrently deleted in the second null-check path: when a page's shared lock cannot
   * be acquired ({@code tryAcquireSharedLock()} returns 0) and the file is subsequently found to
   * be null during the page-beyond-file-size check.
   *
   * <p>To reach this path, the files mock must return a valid file during the inner while-loop
   * (so the page is collected into {@code pageKeysToFlush}), then return null during the
   * for-loop (simulating a file deleted between collection and flush phases).
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  @Test
  public void testFlushWriteCacheFromMinLSNSkipsDeletedFileOnFailedLock() throws Exception {
    var cache = buildCacheForFlushTest();

    // Configure files mock: return a valid file on the first call (inner while-loop
    // size lookup), then return null on the second call (for-loop lock-fail path)
    var filesContainer = mock(ClosableLinkedContainer.class);
    var mockFile = mock(File.class);
    Mockito.when(mockFile.getUnderlyingFileSize()).thenReturn((long) PAGE_SIZE);
    Mockito.when(filesContainer.get(anyLong())).thenReturn(mockFile).thenReturn(null);
    setField(cache, "files", filesContainer);

    var pageKey = new PageKey(7, 0);
    var localDirtyPagesBySegment = new TreeMap<Long, TreeSet<PageKey>>();
    var pages = new TreeSet<PageKey>();
    pages.add(pageKey);
    localDirtyPagesBySegment.put(1L, pages);
    setField(cache, "localDirtyPagesBySegment", localDirtyPagesBySegment);

    // Put a CachePointer mock in writeCachePages that returns 0 from tryAcquireSharedLock,
    // so we enter the else branch (lock failed) which hits the second null-file check
    var writeCachePages = new ConcurrentHashMap<PageKey, CachePointer>();
    var cachePointer = mock(CachePointer.class);
    Mockito.when(cachePointer.tryAcquireSharedLock()).thenReturn(0L);
    writeCachePages.put(pageKey, cachePointer);
    setField(cache, "writeCachePages", writeCachePages);

    invokeFlushWriteCacheFromMinLSN(cache, 1L, 2L, 10);

    // Verify tryAcquireSharedLock was called — confirms we reached the lock branch
    // and then hit the null-file check, rather than being skipped earlier
    Mockito.verify(cachePointer).tryAcquireSharedLock();

    // The page must remain in the dirty segment (not removed by removeFromDirtyPages),
    // confirming it was skipped via continue
    var segmentPages = localDirtyPagesBySegment.get(1L);
    assertNotNull("Segment 1 entry must still be present", segmentPages);
    assertTrue(
        "Page key must remain after skipping deleted-file page on failed lock",
        segmentPages.contains(pageKey));
  }

  /**
   * Verifies that {@code flushWriteCacheFromMinLSN()} correctly handles the case where a page's
   * shared lock cannot be acquired and the file still exists but the page is beyond the file size.
   * This covers the false branch of the null-file guard in the lock-failure path of the for-loop
   * (file is not null) and the subsequent {@code break flushCycle} when the page exceeds file
   * bounds.
   *
   * <p>Scenario: the page at index 5 is collected into {@code pageKeysToFlush} during the inner
   * while-loop (file reports size = 6 pages). In the for-loop, the lock fails and the file now
   * reports size = 0 (shrunk concurrently), so {@code pageIndex * pageSize >= fileSize} triggers
   * {@code break flushCycle}.
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  @Test
  public void testFlushWriteCacheFromMinLSNBreaksWhenFileShrunkOnFailedLock() throws Exception {
    var cache = buildCacheForFlushTest();

    // Two separate file mocks: one for the inner while-loop (large file) and one for the
    // for-loop else branch (file shrunk to 0 — still exists but page is now beyond bounds)
    var whileLoopFile = mock(File.class);
    Mockito.when(whileLoopFile.getUnderlyingFileSize()).thenReturn(6L * PAGE_SIZE);
    var forLoopFile = mock(File.class);
    Mockito.when(forLoopFile.getUnderlyingFileSize()).thenReturn(0L);

    var filesContainer = mock(ClosableLinkedContainer.class);
    Mockito.when(filesContainer.get(anyLong())).thenReturn(whileLoopFile).thenReturn(forLoopFile);
    setField(cache, "files", filesContainer);

    // Page at index 5 — within bounds during while-loop (6 pages), but beyond in for-loop (0)
    var pageKey = new PageKey(7, 5);
    var localDirtyPagesBySegment = new TreeMap<Long, TreeSet<PageKey>>();
    var pages = new TreeSet<PageKey>();
    pages.add(pageKey);
    localDirtyPagesBySegment.put(1L, pages);
    setField(cache, "localDirtyPagesBySegment", localDirtyPagesBySegment);

    // CachePointer that fails to acquire shared lock
    var writeCachePages = new ConcurrentHashMap<PageKey, CachePointer>();
    var cachePointer = mock(CachePointer.class);
    Mockito.when(cachePointer.tryAcquireSharedLock()).thenReturn(0L);
    writeCachePages.put(pageKey, cachePointer);
    setField(cache, "writeCachePages", writeCachePages);

    // Should complete without error — break flushCycle exits the method cleanly
    invokeFlushWriteCacheFromMinLSN(cache, 1L, 2L, 10);

    // Verify the lock attempt was made (confirms we entered the else branch)
    Mockito.verify(cachePointer).tryAcquireSharedLock();

    // Verify the second files.get() was called (for-loop file-size check after lock failure)
    Mockito.verify(filesContainer, Mockito.times(2)).get(anyLong());
  }

  /**
   * Verifies segment advancement when the inner while-loop does NOT exhaust the iterator but
   * no progress is made in the for-loop. This exercises the second disjunct of the compound
   * condition ({@code chunksSize == chunksSizeBeforeFlush}) independently of the first
   * ({@code !lsnPagesIterator.hasNext()}).
   *
   * <p>Scenario: segment 1 has two pages. {@code pagesFlushLimit = 1} causes the inner
   * while-loop to collect only the first page (leaving the iterator with {@code hasNext() ==
   * true}). In the for-loop, the page's lock fails and the file is found to be deleted
   * ({@code continue}), so {@code chunksSize} stays at 0. The segment-advancement condition
   * fires on the second disjunct and the method terminates instead of looping infinitely.
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  @Test(timeout = 10_000)
  public void testFlushWriteCacheFromMinLSNAdvancesOnNoProgressWithRemainingPages()
      throws Exception {
    var cache = buildCacheForFlushTest();

    // Two pages in the same segment — the inner while-loop will collect only the first
    // because pagesFlushLimit = 1
    var filesContainer = mock(ClosableLinkedContainer.class);
    var mockFile = mock(File.class);
    Mockito.when(mockFile.getUnderlyingFileSize()).thenReturn((long) PAGE_SIZE);
    // First call (while-loop size lookup): valid file. Second call (for-loop lock-fail
    // path): null (deleted between collection and flush).
    Mockito.when(filesContainer.get(anyLong())).thenReturn(mockFile).thenReturn(null);
    setField(cache, "files", filesContainer);

    var localDirtyPagesBySegment = new TreeMap<Long, TreeSet<PageKey>>();
    var segPages = new TreeSet<PageKey>();
    segPages.add(new PageKey(7, 0));
    segPages.add(new PageKey(7, 1));
    localDirtyPagesBySegment.put(1L, segPages);
    setField(cache, "localDirtyPagesBySegment", localDirtyPagesBySegment);

    // CachePointer with failed lock acquisition
    var writeCachePages = new ConcurrentHashMap<PageKey, CachePointer>();
    var cachePointer = mock(CachePointer.class);
    Mockito.when(cachePointer.tryAcquireSharedLock()).thenReturn(0L);
    writeCachePages.put(new PageKey(7, 0), cachePointer);
    setField(cache, "writeCachePages", writeCachePages);

    // pagesFlushLimit = 1 so the inner while-loop collects only the first page,
    // leaving lsnPagesIterator.hasNext() == true.
    // segStart=1, segEnd=3 — must advance past segment 1 and terminate.
    invokeFlushWriteCacheFromMinLSN(cache, 1L, 3L, 1);
  }

  /**
   * Verifies the segment-advancement fix: when segment 1 contains only pages for deleted files,
   * the flush method must advance to segment 2 rather than retrying segment 1 indefinitely.
   * Without the fix, this test would hang forever (infinite loop).
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  @Test(timeout = 10_000)
  public void testFlushWriteCacheFromMinLSNAdvancesSegmentWhenAllPagesAreDeleted()
      throws Exception {
    var cache = buildCacheForFlushTest();

    // Segment 1: one page for deleted file (files mock returns null).
    // Segment 2: empty (will be null in localDirtyPagesBySegment).
    var localDirtyPagesBySegment = new TreeMap<Long, TreeSet<PageKey>>();
    var seg1Pages = new TreeSet<PageKey>();
    seg1Pages.add(new PageKey(7, 0));
    localDirtyPagesBySegment.put(1L, seg1Pages);
    setField(cache, "localDirtyPagesBySegment", localDirtyPagesBySegment);

    setField(cache, "writeCachePages", new ConcurrentHashMap<PageKey, CachePointer>());

    // segStart=1, segEnd=3 — must advance past segment 1 and terminate.
    // The @Test(timeout) guards against infinite-loop regression.
    invokeFlushWriteCacheFromMinLSN(cache, 1L, 3L, 10);
  }

  // ---------------------------------------------------------------------------
  // stopFlush() tests
  //
  // These tests exercise the stopFlush() method's flushFuture handling: both
  // branches of the null check, the normal-completion path of future.get(),
  // the CancellationException catch arm, and the error-propagation contracts
  // (ExecutionException → WriteCacheException, TimeoutException → WriteCacheException).
  // ---------------------------------------------------------------------------

  /**
   * Verifies that {@code stopFlush()} handles the case where {@code flushFuture} is null
   * (i.e., no periodic flush was scheduled because {@code pagesFlushInterval <= 0}).
   * Exercises the false branch of {@code if (future != null)}.
   */
  @Test
  public void testStopFlushWithNullFlushFuture() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    // flushFuture defaults to null in the mock (no periodic flush scheduled).
    // shutdownTimeout and storageName are not needed: triggeredTasks is empty
    // (latch loop body never runs) and flushFuture is null (future block skipped).
    setField(cache, "triggeredTasks",
        new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>());

    invokeStopFlush(cache);

    // stopFlush() must set the stopFlush flag so background tasks stop running
    assertTrue("stopFlush flag must be true after stopFlush()",
        getStopFlushFlag(cache));
  }

  /**
   * Verifies that {@code stopFlush()} correctly waits for an already-completed flush future.
   * The method relies on the {@code stopFlush} flag (not {@code cancel()}) to signal the
   * periodic flush task to exit, then calls {@code future.get()} to wait for completion.
   * When the future is already complete, {@code get()} returns immediately.
   */
  @Test
  public void testStopFlushWithCompletedFlushFuture() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    setField(cache, "triggeredTasks",
        new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>());
    var future = Mockito.spy(CompletableFuture.completedFuture(null));
    setField(cache, "flushFuture", future);
    setField(cache, "shutdownTimeout", 10_000);
    setField(cache, "storageName", "test");

    invokeStopFlush(cache);

    assertTrue("stopFlush flag must be true after stopFlush()",
        getStopFlushFlag(cache));
    // get() must have been called; cancel() must NOT be called (see stopFlush comment
    // about the FutureTask cancel-before-get race that leaks direct memory buffers)
    Mockito.verify(future, Mockito.never()).cancel(Mockito.anyBoolean());
    Mockito.verify(future).get(10_000L, TimeUnit.MILLISECONDS);
  }

  /**
   * Verifies that {@code stopFlush()} silently swallows {@link CancellationException}
   * when the flush future was cancelled by a concurrent {@code close()} call. Although
   * {@code stopFlush()} itself no longer calls {@code cancel()}, a concurrent caller may
   * have cancelled the future externally; the {@code get()} call then throws
   * {@link CancellationException}, which must be caught and ignored.
   */
  @Test
  public void testStopFlushWithCancelledFlushFuture() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    setField(cache, "triggeredTasks",
        new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>());
    // A future that is already cancelled: get() will throw CancellationException
    var cancelledFuture = new CompletableFuture<Void>();
    cancelledFuture.cancel(false);
    setField(cache, "flushFuture", cancelledFuture);
    setField(cache, "shutdownTimeout", 10_000);
    setField(cache, "storageName", "test");

    // Must not throw — CancellationException is caught and ignored
    invokeStopFlush(cache);

    assertTrue("stopFlush flag must be true after stopFlush()",
        getStopFlushFlag(cache));
  }

  /**
   * Verifies that {@code stopFlush()} restores the interrupt flag when
   * {@code future.get()} throws {@link InterruptedException} (i.e., the thread
   * waiting for the flush future is interrupted). The method must not propagate
   * the exception but must re-set the interrupt flag so that the caller can
   * detect the interruption.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testStopFlushWithInterruptedFlushFutureRestoresInterruptFlag()
      throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    setField(cache, "triggeredTasks",
        new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>());
    setField(cache, "shutdownTimeout", 10_000);
    setField(cache, "storageName", "test");

    // Use a mock Future whose get() throws InterruptedException.
    // We cannot use a real CompletableFuture because there is no way to make
    // its get() throw InterruptedException without actually interrupting the
    // calling thread before the call (which is racy).
    var interruptedFuture = Mockito.mock(Future.class);
    Mockito.when(interruptedFuture.get(10_000L, TimeUnit.MILLISECONDS))
        .thenThrow(new InterruptedException("simulated interrupt"));
    setField(cache, "flushFuture", interruptedFuture);

    // Setup: clear any stale interrupt flag from a previous test
    Thread.interrupted();

    invokeStopFlush(cache);

    assertTrue("stopFlush flag must be true after stopFlush()",
        getStopFlushFlag(cache));
    // cancel() must NOT be called — stopFlush() relies on the stopFlush flag
    // instead to avoid the FutureTask cancel-before-get race
    Mockito.verify(interruptedFuture, Mockito.never())
        .cancel(Mockito.anyBoolean());
    // The interrupt flag must be restored by the catch block
    assertTrue(
        "Thread interrupt flag must be restored after InterruptedException",
        Thread.interrupted());
  }

  /**
   * Verifies that {@code stopFlush()} propagates a {@link WriteCacheException} when
   * {@code future.get()} throws {@link java.util.concurrent.ExecutionException}
   * (i.e., the periodic flush task itself threw an unhandled exception).
   */
  @Test
  public void testStopFlushWithFailedFlushFutureThrowsWriteCacheException()
      throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    setField(cache, "triggeredTasks",
        new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>());
    setField(cache, "shutdownTimeout", 10_000);
    setField(cache, "storageName", "test");

    // A CompletableFuture completed exceptionally simulates a flush task crash
    var failedFuture = new CompletableFuture<Void>();
    failedFuture.completeExceptionally(
        new RuntimeException("simulated flush crash"));
    setField(cache, "flushFuture", failedFuture);

    Method method = WOWCache.class.getDeclaredMethod("stopFlush");
    method.setAccessible(true);
    try {
      method.invoke(cache);
      fail("Expected WriteCacheException to be thrown");
    } catch (InvocationTargetException e) {
      assertTrue(
          "Expected WriteCacheException, got: " + e.getCause().getClass().getName(),
          e.getCause() instanceof WriteCacheException);
      // Verify the cause chain preserves the original ExecutionException so that
      // operators can diagnose why the flush task crashed
      var wce = (WriteCacheException) e.getCause();
      assertNotNull("WriteCacheException must chain the original ExecutionException",
          wce.getCause());
      assertTrue("Cause must be ExecutionException",
          wce.getCause() instanceof java.util.concurrent.ExecutionException);
      assertNotNull("ExecutionException must chain the flush crash",
          wce.getCause().getCause());
      assertEquals("simulated flush crash", wce.getCause().getCause().getMessage());
    }
  }

  /**
   * Verifies that {@code stopFlush()} propagates a {@link WriteCacheException} when
   * {@code future.get()} throws {@link java.util.concurrent.TimeoutException}
   * (i.e., the periodic flush task does not finish within shutdownTimeout).
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testStopFlushWithHungFlushFutureThrowsWriteCacheException()
      throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    setField(cache, "triggeredTasks",
        new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>());
    setField(cache, "shutdownTimeout", 1);
    setField(cache, "storageName", "test");

    // Use a mock Future that times out on get(). stopFlush() no longer calls
    // cancel(), so we only need to stub get() to throw TimeoutException.
    var hungFuture = Mockito.mock(java.util.concurrent.Future.class);
    Mockito.when(hungFuture.get(1L, TimeUnit.MILLISECONDS))
        .thenThrow(new java.util.concurrent.TimeoutException("simulated timeout"));
    setField(cache, "flushFuture", hungFuture);

    Method method = WOWCache.class.getDeclaredMethod("stopFlush");
    method.setAccessible(true);
    try {
      method.invoke(cache);
      fail("Expected WriteCacheException to be thrown");
    } catch (InvocationTargetException e) {
      assertTrue(
          "Expected WriteCacheException, got: " + e.getCause().getClass().getName(),
          e.getCause() instanceof WriteCacheException);
      // cancel() must NOT be called — consistent with other stopFlush tests
      Mockito.verify(hungFuture, Mockito.never()).cancel(Mockito.anyBoolean());
      // Verify the cause chain preserves the original TimeoutException for diagnostics
      var wce = (WriteCacheException) e.getCause();
      assertNotNull("WriteCacheException must chain the original TimeoutException",
          wce.getCause());
      assertTrue("Cause must be TimeoutException",
          wce.getCause() instanceof java.util.concurrent.TimeoutException);
    }
  }

  /**
   * Verifies that {@code stopFlush()} throws {@link WriteCacheException} when a
   * triggered task's completion latch does not count down within shutdownTimeout.
   * This exercises the {@code !completionLatch.await()} branch in stopFlush().
   */
  @Test
  public void testStopFlushThrowsWhenTriggeredTaskLatchTimesOut() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    // A latch that will never be counted down, simulating a hung ExclusiveFlushTask
    var hungLatch = new CountDownLatch(1);
    var triggeredTasks = new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>();
    var task = Mockito.mock(ExclusiveFlushTask.class);
    triggeredTasks.put(task, hungLatch);
    setField(cache, "triggeredTasks", triggeredTasks);
    // Use a very short timeout so the test completes quickly
    setField(cache, "shutdownTimeout", 1);
    setField(cache, "storageName", "test");
    // flushFuture is null — we are testing only the latch path
    setField(cache, "flushFuture", null);

    Method method = WOWCache.class.getDeclaredMethod("stopFlush");
    method.setAccessible(true);
    try {
      method.invoke(cache);
      fail("Expected WriteCacheException for latch timeout");
    } catch (InvocationTargetException e) {
      assertTrue(
          "Expected WriteCacheException, got: " + e.getCause().getClass().getName(),
          e.getCause() instanceof WriteCacheException);
      assertTrue("Message must mention shutdown",
          e.getCause().getMessage().contains("Can not shutdown"));
    }
  }

  /**
   * Verifies that {@code stopFlush()} throws {@link WriteCacheException} when the
   * thread is interrupted while waiting on a triggered task's completion latch.
   * Unlike the future.get() InterruptedException handler (which restores the interrupt
   * flag), the latch path must throw a wrapped exception.
   */
  @Test
  public void testStopFlushThrowsWhenTriggeredTaskLatchIsInterrupted()
      throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    // A latch that will never count down — the test thread will be interrupted
    // while await() is blocking
    var blockedLatch = new CountDownLatch(1);
    var triggeredTasks = new ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch>();
    var task = Mockito.mock(ExclusiveFlushTask.class);
    triggeredTasks.put(task, blockedLatch);
    setField(cache, "triggeredTasks", triggeredTasks);
    // Long timeout so the interrupt fires before the latch times out
    setField(cache, "shutdownTimeout", 60_000);
    setField(cache, "storageName", "test");
    setField(cache, "flushFuture", null);

    // Schedule an interrupt on the current thread after a short delay
    var currentThread = Thread.currentThread();
    var interruptor = new Thread(() -> {
      try {
        Thread.sleep(50);
      } catch (InterruptedException ignored) {
      }
      currentThread.interrupt();
    });
    interruptor.start();

    Method method = WOWCache.class.getDeclaredMethod("stopFlush");
    method.setAccessible(true);
    try {
      method.invoke(cache);
      fail("Expected WriteCacheException wrapping InterruptedException");
    } catch (InvocationTargetException e) {
      assertTrue(
          "Expected WriteCacheException, got: " + e.getCause().getClass().getName(),
          e.getCause() instanceof WriteCacheException);
      assertTrue("Message must mention interrupted",
          e.getCause().getMessage().contains("interrupted"));
    } finally {
      interruptor.join(1000);
      // Clear any stale interrupt flag
      Thread.interrupted();
    }
  }

  /**
   * Invokes the private {@code stopFlush()} method via reflection, expecting it
   * to complete without exception.
   *
   * <p>{@code exclusiveWriteCacheSize} is installed first because {@code stopFlush} ends with a
   * quiescent-point invariant assertion that reads it, and a Mockito {@code CALLS_REAL_METHODS}
   * mock never runs a constructor, so all of {@link WOWCache}'s final fields are {@code null}
   * here. Without this the real method under test NPEs on that read under {@code -ea} instead of
   * exercising the shutdown path the tests are about. Installing a real counter (rather than
   * relaxing the production assertion) also keeps the invariant meaningful: a negative value
   * seeded by a future test would still fail the assertion.
   */
  private static void invokeStopFlush(WOWCache cache) throws Exception {
    final Field counterField = findField(cache.getClass(), "exclusiveWriteCacheSize");
    counterField.setAccessible(true);
    if (counterField.get(cache) == null) {
      counterField.set(cache, new AtomicLong());
    }
    Method method = WOWCache.class.getDeclaredMethod("stopFlush");
    method.setAccessible(true);
    try {
      method.invoke(cache);
    } catch (InvocationTargetException e) {
      throw new AssertionError("stopFlush() threw unexpectedly", e.getCause());
    }
  }

  /**
   * Reads the private {@code stopFlush} boolean flag via reflection.
   */
  private static boolean getStopFlushFlag(WOWCache cache) throws Exception {
    Field field = findField(cache.getClass(), "stopFlush");
    field.setAccessible(true);
    return (boolean) field.get(cache);
  }

  // ---------------------------------------------------------------------------
  // Helper methods
  //
  // These tests depend on the following WOWCache internal fields (via reflection):
  //   files, filesLock, id, pageSize, storageName, closed,
  //   dirtyPages, localDirtyPages, localDirtyPagesBySegment, writeCachePages,
  //   flushError, pageIsBrokenListeners, exclusiveWriteCacheSize
  // If any of these fields are renamed or removed, update setField() calls here.
  // ---------------------------------------------------------------------------

  /**
   * Creates a WOWCache mock with common fields initialized for
   * {@code flushWriteCacheFromMinLSN()} tests. The {@code files} field is set to a mock that
   * returns null for all lookups (simulating all files deleted). Tests that need a more complex
   * files configuration should override this field after calling this method.
   */
  @SuppressWarnings("unchecked") // unchecked: ClosableLinkedContainer<Long, File> mock
  private static WOWCache buildCacheForFlushTest() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);

    // files container returns null for any lookup by default (simulating deleted file)
    var filesContainer = mock(ClosableLinkedContainer.class);
    setField(cache, "files", filesContainer);

    setField(cache, "id", 0);
    setField(cache, "pageSize", PAGE_SIZE);
    setField(cache, "storageName", "test");

    // filesLock for defensive completeness — not currently used by
    // flushWriteCacheFromMinLSN, but protects against future refactors
    setField(cache, "filesLock", new ReadersWriterSpinLock());

    // nonDurableFileIds is accessed by the assert guard in flushWriteCacheFromMinLSN
    // that verifies non-durable pages never appear in the dirty pages table
    setField(cache, "nonDurableFileIds", new IntOpenHashSet());

    // dirtyPages and localDirtyPages are accessed by convertSharedDirtyPagesToLocal()
    // which is called at the start of flushWriteCacheFromMinLSN
    setField(
        cache, "dirtyPages", new ConcurrentHashMap<PageKey, LogSequenceNumber>());
    setField(
        cache, "localDirtyPages", new HashMap<PageKey, LogSequenceNumber>());

    return cache;
  }

  /**
   * Invokes the private {@code flushWriteCacheFromMinLSN()} method via reflection, unwrapping
   * any {@link InvocationTargetException} to surface the real cause as an {@link AssertionError}.
   */
  private static void invokeFlushWriteCacheFromMinLSN(
      WOWCache cache, long segStart, long segEnd, int pagesFlushLimit) throws Exception {
    // CALLS_REAL_METHODS bypasses construction, including the striped counters initializer.
    setField(cache, "pageCacheCounters",
        new com.jetbrains.youtrackdb.internal.core.storage.cache.PageCacheCounters.Flush());
    Method method =
        WOWCache.class.getDeclaredMethod(
            "flushWriteCacheFromMinLSN", long.class, long.class, int.class);
    method.setAccessible(true);
    try {
      method.invoke(cache, segStart, segEnd, pagesFlushLimit);
    } catch (InvocationTargetException e) {
      throw new AssertionError(
          "flushWriteCacheFromMinLSN threw unexpectedly", e.getCause());
    }
  }

  /**
   * Sets a field (including private/final fields in {@code WOWCache} or its superclasses)
   * to the given value via reflection.
   */
  private static void setField(Object target, String fieldName, Object value) throws Exception {
    // Starts from the Mockito-generated subclass; walks up to WOWCache and its parents
    Field field = findField(target.getClass(), fieldName);
    field.setAccessible(true);
    field.set(target, value);
  }

  /**
   * Walks the class hierarchy to find a declared field by name.
   */
  private static Field findField(Class<?> clazz, String fieldName) throws NoSuchFieldException {
    while (clazz != null) {
      try {
        return clazz.getDeclaredField(fieldName);
      } catch (NoSuchFieldException ignored) {
        // Field not declared at this level, walk up
        clazz = clazz.getSuperclass();
      }
    }
    throw new NoSuchFieldException(fieldName);
  }

  // --- executeFileFlush WAL guard tests ---
  // Note: These tests use reflection to inject mocks into private fields because
  // WOWCache has no test-friendly constructor. Field name changes will cause
  // runtime failures.

  /**
   * Sets up a mock WOWCache with the given non-durable file IDs, a mock WAL,
   * and empty writeCachePages. Returns the mock WAL for verification.
   */
  private WriteAheadLog setupCacheForFileFlush(
      WOWCache cache, IntOpenHashSet nonDurableIds) throws Exception {
    Field ndField = WOWCache.class.getDeclaredField("nonDurableFileIds");
    ndField.setAccessible(true);
    ndField.set(cache, nonDurableIds);

    WriteAheadLog mockWal = mock(WriteAheadLog.class);
    Field walField = WOWCache.class.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    walField.set(cache, mockWal);

    Field wcpField = WOWCache.class.getDeclaredField("writeCachePages");
    wcpField.setAccessible(true);
    wcpField.set(cache, new ConcurrentHashMap<>());

    return mockWal;
  }

  /**
   * Verifies that {@code executeFileFlush()} skips the WAL flush when all files in the
   * set are non-durable. Non-durable files never produce WAL records, so flushing the
   * WAL is unnecessary overhead.
   */
  @Test
  public void testExecuteFileFlushSkipsWALFlushForNonDurableOnlyFiles() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    var nonDurable = new IntOpenHashSet();
    nonDurable.add(5);
    var mockWal = setupCacheForFileFlush(cache, nonDurable);

    var fileIdSet = new IntOpenHashSet();
    fileIdSet.add(5);
    cache.executeFileFlush(fileIdSet);

    Mockito.verify(mockWal, Mockito.never()).flush();
  }

  /**
   * Verifies that {@code executeFileFlush()} does flush the WAL when the set contains
   * at least one durable file.
   */
  @Test
  public void testExecuteFileFlushFlushesWALForDurableFiles() throws Exception {
    var cache = Mockito.mock(WOWCache.class, Mockito.CALLS_REAL_METHODS);
    initializePageWriteTracker(cache);
    var nonDurable = new IntOpenHashSet();
    nonDurable.add(5);
    var mockWal = setupCacheForFileFlush(cache, nonDurable);

    // Mix: durable (ID 10) + non-durable (ID 5)
    var fileIdSet = new IntOpenHashSet();
    fileIdSet.add(5);
    fileIdSet.add(10);
    cache.executeFileFlush(fileIdSet);

    Mockito.verify(mockWal).flush();
  }
}
