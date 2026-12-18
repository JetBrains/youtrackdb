package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.HighLevelException;
import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.concur.lock.PartitionedLockManager;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ReadersWriterSpinLock;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFramePool;
import com.jetbrains.youtrackdb.internal.common.directmemory.Pointer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.types.ModifiableBoolean;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.WriteCacheException;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RecoveryPageContext;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.RecoveryFilePermission;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogNoOP;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AtomicOperationIdGen;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.TestPageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.UpdatePageRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALChanges;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.WriteableWALRecord;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.function.ThrowingRunnable;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.RunWith;
import org.junit.runner.notification.Failure;
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.model.FrameworkMethod;
import org.junit.runners.model.InitializationError;
import org.junit.runners.model.Statement;
import org.junit.runners.model.TestTimedOutException;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

/**
 * Disk-backed controls for ordinary WOWCache page loading, file lifecycle, and flush behavior.
 * Fixtures that simulate pending I/O do not submit real I/O against the observed buffers.
 */
// The fixture changes process-global file access flags.
@Category(SequentialTest.class)
@RunWith(WOWCacheLoadOrAddTest.FixtureRunner.class)
public class WOWCacheLoadOrAddTest {

  private static final LogSequenceNumber DROP_END = new LogSequenceNumber(9, 10);

  @Test
  public void configuredEmptyAdmissionPublishesZeroExtentAndFlushesFirstPage() throws Exception {
    openLayout31Cache();
    assertTrue(wowCache.usesLogicalPageFiles());
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9511);
    var id = assertConfiguredEmpty(identity);
    var row = wowCache.logicalFiles().live(identity.internalId());

    assertTrue(wowCache.admitExpectedFileOrRegisterEmpty(identity));
    assertSame(row, wowCache.logicalFiles().live(identity.internalId()));
    cacheUnwrittenImage(id, 0, 723);
    wowCache.flush(id);
    assertMaterializedContents(id, 1, 0, 723);
    assertEquals(PAGE_SIZE, Files.size(standaloneIdentityPath(identity)));
  }

  @Test
  public void configuredEmptyAdmissionDropsWithoutMaterializing()
      throws Exception {
    openLayout31Cache();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9512);
    var path = standaloneIdentityPath(identity);
    var id = assertConfiguredEmpty(identity);

    reclaim(wowCache).deleteFile(id, DROP_END);
    assertTrue(wowCache.logicalFiles().deleted(identity.internalId()));
    assertTrue(Files.notExists(path));
    deferredDeleteWal(DROP_END);
    wowCache.prepareForInPlaceRestore();
    assertNull(wowCache.logicalFiles().hidden(identity.internalId()));
    assertNull(wowCache.logicalFiles().live(identity.internalId()));
    assertNull(files.get(id));
    assertTrue(Files.notExists(path));
  }

  @Test
  public void configuredEmptyAdmissionKeepsPresentFilesAndTheirLifetime() throws Exception {
    openLayout31Cache();
    for (int pages = 0; pages <= 1; pages++) {
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9513 + pages);
      var path = standaloneIdentityPath(identity);
      byte[] bytes = new byte[pages * PAGE_SIZE];
      if (pages != 0) {
        bytes[PAGE_SIZE - 1] = 73;
      }
      Files.write(path, bytes);

      assertTrue(wowCache.admitExpectedFileOrRegisterEmpty(identity));
      assertArrayEquals(bytes, Files.readAllBytes(path));
      var row = wowCache.logicalFiles().live(identity.internalId());
      var id = wowCache.loadFile(PageFileNames.layout28(identity));
      var handle = files.get(id);
      assertNotNull(handle);
      assertTrue(row.diskPresent());
      assertEquals(pages, row.logicalExtent());
      assertEquals(pages, row.diskExtent());
      assertTrue(wowCache.admitExpectedFileOrRegisterEmpty(identity));
      assertSame(row, wowCache.logicalFiles().live(identity.internalId()));
      assertSame(handle, files.get(id));
      assertEquals(pages * PAGE_SIZE, Files.size(path));
      assertArrayEquals(bytes, Files.readAllBytes(path));
    }
    assertEquals(2, wowCache.files().size());
  }

  @Test
  public void configuredEmptyAdmissionRefusesDanglingLinksAndPropagatesProbeErrors()
      throws Exception {
    openLayout31Cache();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9515);
    var path = standaloneIdentityPath(identity);
    try {
      Files.createSymbolicLink(path, Path.of("absent-target"));
      assertThrows(java.nio.file.FileAlreadyExistsException.class,
          () -> wowCache.admitExpectedFileOrRegisterEmpty(identity));
      assertNull(wowCache.logicalFiles().live(identity.internalId()));
      Files.delete(path);

      Files.createSymbolicLink(path, path.getFileName());
      var expected = assertThrows(IOException.class,
          () -> Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class));
      var failure = assertThrows(IOException.class,
          () -> wowCache.admitExpectedFileOrRegisterEmpty(identity));
      assertEquals(expected.getClass(), failure.getClass());
      assertEquals(expected.getMessage(), failure.getMessage());
      assertNull(wowCache.logicalFiles().live(identity.internalId()));
      assertNull(files.get(wowCache.externalFileId(identity.internalId())));
    } finally {
      Files.deleteIfExists(path);
    }
  }

  @Test
  public void configuredEmptyAdmissionPropagatesFirstProbeAccessDenied() throws Exception {
    openLayout31Cache();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9516);
    var path = standaloneIdentityPath(identity);
    var directory = path.getParent();
    org.junit.Assume.assumeNotNull(Files.getFileAttributeView(directory,
        java.nio.file.attribute.PosixFileAttributeView.class));
    var permissions = Files.getPosixFilePermissions(directory);
    Files.setPosixFilePermissions(directory, Set.of());
    try {
      try {
        Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class,
            java.nio.file.LinkOption.NOFOLLOW_LINKS);
        org.junit.Assume.assumeTrue("The test needs a denied no-follow lookup", false);
      } catch (java.nio.file.NoSuchFileException privileged) {
        org.junit.Assume.assumeNoException("The test needs a denied no-follow lookup", privileged);
      } catch (java.nio.file.AccessDeniedException denied) {
        var failure = assertThrows(java.nio.file.AccessDeniedException.class,
            () -> wowCache.admitExpectedFileOrRegisterEmpty(identity));
        assertEquals(denied.getFile(), failure.getFile());
      }
    } finally {
      Files.setPosixFilePermissions(directory, permissions);
    }
    assertNull(wowCache.logicalFiles().live(identity.internalId()));
    assertNull(files.get(wowCache.externalFileId(identity.internalId())));
  }

  @Test
  public void configuredEmptyAdmissionRefusesHiddenId() throws Exception {
    openLayout31Cache();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9517);
    var id = createEmptyPageFile(identity);
    reclaim(wowCache).deleteFile(id, DROP_END);
    assertNotNull(wowCache.logicalFiles().hidden(identity.internalId()));
    assertThrows(StorageException.class, () -> wowCache.admitExpectedFileOrRegisterEmpty(identity));
    assertNull(wowCache.logicalFiles().live(identity.internalId()));
    deferredDeleteWal(DROP_END);
    wowCache.prepareForInPlaceRestore();
  }

  @Test
  public void configuredEmptyAdmissionKeepsOwnedPendingHandleAndExtent() throws Exception {
    var id = prepareUnpublishedHandleWithRetainedTail();
    var internal = wowCache.internalFileId(id);
    var row = wowCache.logicalFiles().live(internal);
    var handle = files.get(id);
    assertNotNull(handle);
    assertTrue(wowCache.admitExpectedFileOrRegisterEmpty(row.identity()));
    assertSame(row, wowCache.logicalFiles().live(internal));
    assertSame(handle, files.get(id));
    assertSame(row.extents(), pendingOwners().get(internal));
    assertFalse(row.diskPresent());
  }

  @Test
  public void configuredEmptyAdmissionCannotReplaceAnUnpublishedHandle() throws Exception {
    openLayout31Cache();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9518);
    var id = wowCache.externalFileId(identity.internalId());
    var handle = mock(File.class);
    when(handle.isOpen()).thenReturn(true);
    files.add(id, handle);
    try {
      assertThrows(IOException.class,
          () -> wowCache.admitExpectedFileOrRegisterEmpty(identity));
      ((IntOpenHashSet) cacheField("unpublishedFileIds")).add(identity.internalId());
      assertThrows(IOException.class,
          () -> wowCache.admitExpectedFileOrRegisterEmpty(identity));
      assertSame(handle, files.get(id));
      assertNull(wowCache.logicalFiles().live(identity.internalId()));
      assertTrue(Files.notExists(standaloneIdentityPath(identity)));
    } finally {
      files.remove(id);
    }
  }

  @Test
  public void configuredEmptyAdmissionRefusesClosedCache() throws Exception {
    openLayout31Cache();
    var cache = wowCache;
    cache.close();
    wowCache = null;
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9516);
    assertThrows(StorageException.class, () -> cache.admitExpectedFileOrRegisterEmpty(identity));
    assertNull(cache.logicalFiles().live(identity.internalId()));
  }

  private long assertConfiguredEmpty(PageFileIdentity identity) throws IOException {
    assertTrue(wowCache.admitExpectedFileOrRegisterEmpty(identity));
    var name = PageFileNames.layout28(identity);
    var id = wowCache.externalFileId(identity.internalId());
    var row = wowCache.logicalFiles().live(identity.internalId());
    assertFalse(row.diskPresent());
    assertFalse(row.nonDurable());
    assertNull(row.creationLsn());
    assertEquals(id, wowCache.loadFile(name));
    assertEquals(0, wowCache.getFilledUpTo(id));
    assertEquals(0, row.diskExtent());
    assertNull(files.get(id));
    assertTrue(Files.notExists(standaloneIdentityPath(identity)));
    assertTrue(wowCache.registrationEvidence().positiveNames().contains(name));
    assertFalse(wowCache.physicalFileExists(id));
    return id;
  }

  // A failed first write can leave physical bytes without publishing a logical disk extent.
  // Shrink must keep the DWL copy on a failed truncate and discard it only after success.
  @Test
  public void shrinkOfUnpublishedHandleProtectsDwlUntilPhysicalTruncation() throws Exception {
    final long id = prepareUnpublishedHandleWithRetainedTail();
    final var file = files.get(id);
    final var retention = pageRetentionState();
    Mockito.doThrow(new IOException("Truncate failed")).doCallRealMethod()
        .when(file).shrink(PAGE_SIZE);
    assertThrows(IOException.class, () -> wowCache.shrinkFile(id, PAGE_SIZE));
    assertTrue(retention.hasRetainedContents(id));
    assertTrue(wowCache.shrinkFile(id, PAGE_SIZE));
    assertEquals(PAGE_SIZE, file.getUnderlyingFileSize());
    assertFalse(retention.hasRetainedContents(id));
  }

  @Test
  public void shrinkRetryRejectsUnchangedPhysicalLengthAfterSizeCounterDrops() throws Exception {
    final long id = prepareUnpublishedHandleWithRetainedTail();
    final var file = files.get(id);
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));
    final var retention = pageRetentionState();
    final var clearTail = mock(Runnable.class);
    final var writeCache = observeShrinkCleanup(clearTail);
    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    final var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    final var realChannel = (AsynchronousFileChannel) channelField.get(file);
    final var channel = mock(AsynchronousFileChannel.class,
        org.mockito.AdditionalAnswers.delegatesTo(realChannel));
    final var truncateFailure = new IOException("Channel truncate failed");
    // Fail at the channel boundary so the real shrink lowers the size counter first.
    Mockito.doThrow(truncateFailure).when(channel).truncate(Mockito.anyLong());

    try {
      Mockito.verifyNoInteractions(clearTail);
      final var tail = readCache.loadForRead(id, 2, wowCache, false);
      assertNotNull(tail);
      readCache.releaseFromRead(tail);
      assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));
      channelField.set(file, channel);

      assertSame(truncateFailure,
          assertThrows(IOException.class, () -> readCache.shrinkFile(id, PAGE_SIZE, writeCache)));
      assertEquals(PAGE_SIZE, file.getFileSize());
      assertEquals(3L * PAGE_SIZE, file.getUnderlyingFileSize());
      assertEquals(3, state.logicalExtent());
      assertTrue(retention.hasRetainedContents(id));

      assertThrows("Retry must reject the physical tail", IOException.class,
          () -> readCache.shrinkFile(id, PAGE_SIZE, writeCache));
      Mockito.verify(channel).truncate(Mockito.anyLong());
      assertEquals(3L * PAGE_SIZE, file.getUnderlyingFileSize());
      assertEquals(3, state.logicalExtent());
      assertTrue(retention.hasRetainedContents(id));
      assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));
      Mockito.verifyNoInteractions(clearTail);
    } finally {
      channelField.set(file, realChannel);
      readCache.clear();
    }
  }

  @Rule
  public final TestRule orderedShrinkTimeout =
      (base, description) -> description.getMethodName().startsWith("orderedShrink")
          ? sharedFixture.deadline(base, 90, TimeUnit.SECONDS) : base;

  @Test
  public void orderedShrinkWaitsForHandleOwnershipAndFirstPublication() throws Exception {
    final long id = preparePendingPage(9344, null);
    cacheUnwrittenImage(id, 1, 119);
    final var marks = new TrackerMarks(id, List.of(1L, 2L, 7L));
    files = Mockito.spy(files);
    setCacheField("files", files);
    final var gate = new ShrinkGate();
    Mockito.doAnswer(call -> {
      call.callRealMethod();
      gate.block();
      return null;
    }).when(files).add(eq(id), any());
    assertShrinkAfterWrite(id, 119, gate);
    marks.assertRetained(true);
  }

  @Test
  public void orderedShrinkClampsExtentAfterSurvivingPageCompletion() throws Exception {
    final long id = preparePendingPage(9345, null);
    cacheUnwrittenImage(id, 1, 119);
    wowCache = Mockito.spy(wowCache);
    final var gate = new ShrinkGate();
    Mockito.doAnswer(call -> {
      final File original = (File) call.callRealMethod();
      final var file = mock(File.class, org.mockito.AdditionalAnswers.delegatesTo(original));
      Mockito.doAnswer(write -> {
        final var result = original.write(write.getArgument(0));
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          result.await();
          gate.block();
        };
      }).when(file).write(Mockito.anyList());
      return file;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    gate.release.countDown();
    wowCache.flush(id);
    gate.reset();
    cacheUnwrittenImage(id, 1, 219);
    assertShrinkAfterWrite(id, 219, gate);
    cacheUnwrittenImage(id, 1, 319);
    flushWithSelector(id, 1);
    assertShrunkPrefix(id, 319);

    // Regrow with a reader-owned page at the old boundary. Only page 3 is exclusive.
    cacheUnwrittenImage(id, 2, 421);
    cacheUnwrittenImage(id, 3, 528);
    final var barrier = wowCache.loadIfPresent(id, 2, false);
    assertNotNull(barrier);
    try {
      flushWithSelector(id, 1);
      assertEquals(4L * PAGE_SIZE, Files.size(pendingPath(id)));
      assertMaterializedContents(id, 4, Map.of(1, 319, 2, 421, 3, 528));
    } finally {
      barrier.decrementReadersReferrer();
    }
  }

  private void assertShrinkAfterWrite(long id, int value, ShrinkGate gate) throws Exception {
    final var submitted = witnessShrinkSubmission();
    final var flush = flushExecutor().submit(new FileFlushTask(wowCache,
        Set.of(wowCache.internalFileId(id))));
    try {
      awaitShrinkGate(gate.entered);
      final var shrink = asyncFileExecutor.submit(() -> wowCache.shrinkFile(id, 2L * PAGE_SIZE));
      awaitShrinkGate(submitted);
      gate.release.countDown();
      flush.get(10, TimeUnit.SECONDS);
      assertTrue(shrink.get(10, TimeUnit.SECONDS));
      assertShrunkPrefix(id, value);
    } finally {
      gate.release.countDown();
    }
  }

  @Test
  public void orderedShrinkPrecedesQueuedCreationOnAbsentAndPresentFiles() throws Exception {
    final long id = preparePendingPage(9346, null);
    cacheUnwrittenImage(id, 1, 119);
    final var path = pendingPath(id);
    assertShrinkBeforeCreation(id, id, () -> {
      assertFalse(Files.exists(path));
      final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));
      assertEquals(2, state.logicalExtent());
      assertEquals(0, state.diskExtent());
    });
    assertShrunkPrefix(id, 119);

    cacheUnwrittenImage(id, 2, 728);
    wowCache.flush(id);
    assertEquals(3L * PAGE_SIZE, Files.size(path));
    final long next = preparePendingPage(9347, null);
    assertShrinkBeforeCreation(id, next,
        () -> assertEquals(2L * PAGE_SIZE, Files.size(path)));
    assertShrunkPrefix(id, 119);
    assertMaterializedContents(next, 3, 2, 728);
  }

  private void assertShrinkBeforeCreation(long shrinkId, long createId, FlushAction beforeCreation)
      throws Exception {
    final var submitted = witnessShrinkSubmission();
    final var gate = new ShrinkGate();
    final var blocker = flushExecutor().submit(gate::block);
    try {
      awaitShrinkGate(gate.entered);
      final var shrink = asyncFileExecutor.submit(
          () -> wowCache.shrinkFile(shrinkId, 2L * PAGE_SIZE));
      awaitShrinkGate(submitted);
      final var creation = flushExecutor().submit(() -> {
        beforeCreation.run();
        return new FileFlushTask(wowCache, Set.of(wowCache.internalFileId(createId))).call();
      });
      gate.release.countDown();
      blocker.get(10, TimeUnit.SECONDS);
      assertTrue(shrink.get(10, TimeUnit.SECONDS));
      creation.get(10, TimeUnit.SECONDS);
    } finally {
      gate.release.countDown();
    }
  }

  @Test
  public void orderedShrinkRejectsUnownedHandleAndCallsFromCommitExecutorThread()
      throws Exception {
    final long id = preparePendingPage(9348, null);
    final var lockField = WOWCache.class.getDeclaredField("filesLock");
    lockField.setAccessible(true);
    final var filesLock = (ReadersWriterSpinLock) lockField.get(wowCache);
    filesLock.acquireWriteLock();
    try {
      onFlushExecutor(() -> assertThrows(IllegalStateException.class,
          () -> wowCache.shrinkFile(id, PAGE_SIZE)));
    } finally {
      filesLock.releaseWriteLock();
    }
    final var unowned = mock(File.class);
    when(unowned.isOpen()).thenReturn(true);
    files.add(id, unowned);
    try {
      final var error = assertThrows(IOException.class, () -> wowCache.shrinkFile(id, PAGE_SIZE));
      assertTrue(error.getMessage().contains("unowned pending page file"));
      Mockito.verify(unowned, Mockito.never()).shrink(Mockito.anyLong());
      assertEquals(3, wowCache.getFilledUpTo(id));
    } finally {
      files.remove(id);
    }
  }

  @Test
  public void orderedShrinkInterruptedWaiterStillClearsReadCacheTail() throws Exception {
    assertInterruptedShrink(false);
  }

  @Test
  public void orderedShrinkInterruptedWaiterStillReceivesTruncateFailure() throws Exception {
    assertInterruptedShrink(true);
  }

  @Test
  public void orderedShrinkPreservesUncheckedStepFailuresAndWrapsCheckedFailure() throws Exception {
    final long id = preparePendingPage(9349, null);
    wowCache.flush(id);
    final var path = pendingPath(id);
    files = Mockito.spy(files);
    setCacheField("files", files);
    final var runtime = new IllegalStateException("Cannot acquire file");
    final var error = new AssertionError("File container invariant failed");
    final var interrupted = new InterruptedException("File slot wait was interrupted");
    Mockito.doThrow(runtime).doThrow(error).doThrow(interrupted).doCallRealMethod()
        .when(files).acquire(id);
    final var clearTail = mock(Runnable.class);

    assertSame(runtime, assertThrows(IllegalStateException.class,
        () -> wowCache.shrinkFile(id, PAGE_SIZE, clearTail)));
    assertSame(error, assertThrows(AssertionError.class,
        () -> wowCache.shrinkFile(id, PAGE_SIZE, clearTail)));
    final var wrapped = assertThrows(WriteCacheException.class,
        () -> wowCache.shrinkFile(id, PAGE_SIZE, clearTail));
    assertSame(interrupted, wrapped.getCause());
    assertTrue(wrapped.getMessage().contains("File shrink failed"));
    assertFalse(Thread.currentThread().isInterrupted());
    assertEquals(3, wowCache.getFilledUpTo(id));
    assertEquals(3L * PAGE_SIZE, Files.size(path));
    Mockito.verifyNoInteractions(clearTail);
  }

  @Test
  public void orderedShrinkReportsInterruptDuringCallerCleanupAfterPhysicalTruncate()
      throws Exception {
    final long id = preparePendingPage(9349, null);
    cacheUnwrittenImage(id, 1, 119);
    wowCache.flush(id);
    final var caller = Thread.currentThread();
    final var cleanup = new AtomicReference<Thread>();
    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    final var cache = wowCache;
    wowCache = Mockito.spy(cache);
    Mockito.doAnswer(call -> {
      final Runnable clearTail = call.getArgument(2);
      return cache.shrinkFile(id, 2L * PAGE_SIZE, () -> {
        assertSame(caller, Thread.currentThread());
        assertEquals(2, cache.getFilledUpTo(id));
        caller.interrupt();
        clearTail.run();
        cleanup.set(Thread.currentThread());
      });
    }).when(wowCache).shrinkFile(eq(id), eq(2L * PAGE_SIZE), any(Runnable.class));
    try {
      final var tail = readCache.loadForRead(id, 2, wowCache, false);
      assertNotNull(tail);
      readCache.releaseFromRead(tail);
      assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));
      assertThrows(ThreadInterruptedException.class,
          () -> readCache.shrinkFile(id, 2L * PAGE_SIZE, wowCache));
      assertTrue(Thread.interrupted());
      assertSame(caller, cleanup.get());
      assertNull(readCache.getCacheEntryOptimistic(id, 2));
      assertShrunkPrefix(id, 119);
    } finally {
      Thread.interrupted();
      readCache.clear();
    }
  }

  @Test
  public void orderedShrinkRestoresInterruptConsumedByOverflowWait() throws Exception {
    final long id = preparePendingPage(9349, null);
    cacheUnwrittenImage(id, 1, 119);
    wowCache.flush(id);
    cacheUnwrittenImage(id, 0, 0);
    wowCache = Mockito.spy(wowCache);
    final var overflow = new ShrinkGate();
    Mockito.doAnswer(call -> {
      overflow.block();
      return call.callRealMethod();
    }).when(wowCache).executeFlush(any(), any());

    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    final var caller = new AtomicReference<Thread>();
    try {
      final var tail = readCache.loadForRead(id, 2, wowCache, false);
      assertNotNull(tail);
      readCache.releaseFromRead(tail);
      assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));

      setCacheField("exclusiveWriteCacheMaxSize", 0);
      final var shrink = asyncFileExecutor.submit(() -> {
        caller.set(Thread.currentThread());
        try {
          final var failure = assertThrows(ThreadInterruptedException.class,
              () -> readCache.shrinkFile(id, 2L * PAGE_SIZE, wowCache));
          assertTrue(
              failure.getMessage().contains("Check of write cache overflow was interrupted"));
          assertTrue(failure.getCause() instanceof InterruptedException);
          assertTrue("Overflow wait interrupt must be restored",
              Thread.currentThread().isInterrupted());
        } finally {
          Thread.interrupted();
        }
      });
      try {
        // The flush task witnesses submission from cleanup. Hold it so the latch cannot open.
        awaitShrinkGate(overflow.entered);
        assertEquals(2L * PAGE_SIZE, Files.size(pendingPath(id)));
        final var waitingCaller = caller.get();
        awaitOverflowWait(waitingCaller);
        waitingCaller.interrupt();
        shrink.get(10, TimeUnit.SECONDS);
        assertNull(readCache.getCacheEntryOptimistic(id, 2));
      } finally {
        overflow.release.countDown();
        // Drain the released flush even if an assertion fails before fixture teardown.
        onFlushExecutor(() -> {
        });
      }
      assertShrunkPrefix(id, 119);
    } finally {
      overflow.release.countDown();
      readCache.clear();
    }
  }

  private static void awaitOverflowWait(Thread caller) {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      if (caller.getState() == Thread.State.WAITING
          && java.util.Arrays.stream(caller.getStackTrace())
              .anyMatch(frame -> frame.getClassName().equals(WOWCache.class.getName())
                  && frame.getMethodName().equals("checkCacheOverflow"))) {
        return;
      }
      Thread.yield();
    }
    throw new AssertionError("Caller did not enter the overflow latch wait");
  }

  @Test
  public void orderedShrinkRetainsPendingTailUntilPathIsConfirmedAbsent() throws Exception {
    final long id = preparePendingPage(9349, null);
    final var path = pendingPath(id);
    final byte[] foreign = {1, 4, 9, 16};
    Files.write(path, foreign);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(1L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    assertThrows(InvocationTargetException.class, () -> flushWithSelector(id, 1));
    final var retention = pageRetentionState();
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));
    final var clearTail = mock(Runnable.class);
    final var writeCache = observeShrinkCleanup(clearTail);
    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    try {
      assertNull(files.get(id));
      assertFalse(state.diskPresent());
      assertTrue(retention.hasRetainedContents(id));
      Mockito.verifyNoInteractions(clearTail);
      final var tail = readCache.loadForRead(id, 2, wowCache, false);
      assertNotNull(tail);
      readCache.releaseFromRead(tail);
      assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));

      final var failure = assertThrows(IOException.class,
          () -> readCache.shrinkFile(id, PAGE_SIZE, writeCache));
      assertTrue(failure.getMessage().contains("Cannot confirm absence of pending page file"));
      assertArrayEquals(foreign, Files.readAllBytes(path));
      assertEquals(3, state.logicalExtent());
      assertEquals(0, state.diskExtent());
      assertTrue(retention.hasRetainedContents(id));
      assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));
      Mockito.verifyNoInteractions(clearTail);

      Files.delete(reclaim(path));
      readCache.shrinkFile(id, PAGE_SIZE, writeCache);
      assertTrue(Files.notExists(path));
      assertNull(files.get(id));
      assertEquals(1, state.logicalExtent());
      assertEquals(0, state.diskExtent());
      assertFalse(retention.hasRetainedContents(id));
      assertNull(readCache.getCacheEntryOptimistic(id, 2));
      Mockito.verify(clearTail).run();
    } finally {
      readCache.clear();
    }
  }

  @Test
  public void orderedShrinkAtLogicalExtentDoesNotSubmitOrClearTail() throws Exception {
    final long id = preparePendingPage(9349, null);
    wowCache = Mockito.spy(wowCache);
    final var clearTail = mock(Runnable.class);

    assertFalse(wowCache.shrinkFile(id, 3L * PAGE_SIZE, clearTail));
    Mockito.verify(wowCache, Mockito.never())
        .submitShrinkStep(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyInt());
    Mockito.verifyNoInteractions(clearTail);
    assertEquals(3, wowCache.getFilledUpTo(id));
    assertTrue(Files.notExists(pendingPath(id)));
  }

  @Test
  public void orderedShrinkRejectsClosedCacheBeforeSubmitting() throws Exception {
    final long id = preparePendingPage(9349, null);
    reclaim(wowCache).close();
    try {
      wowCache = Mockito.spy(wowCache);
      final var clearTail = mock(Runnable.class);

      final var failure = assertThrows(StorageException.class,
          () -> wowCache.shrinkFile(id, PAGE_SIZE, clearTail));
      assertTrue(failure.getMessage().contains("Write cache is closed"));
      Mockito.verify(wowCache, Mockito.never())
          .submitShrinkStep(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyInt());
      Mockito.verifyNoInteractions(clearTail);
    } finally {
      // The fixture must not call delete() on the already closed cache.
      wowCache = null;
    }
  }

  @Test
  public void orderedShrinkRejectsMissingLogicalFileAndHandle() throws Exception {
    preparePendingPage(9349, null);
    final long id = wowCache.externalFileId(
        new PageFileIdentity(PageFileRole.RECORD_DATA, 9350).internalId());
    final var clearTail = mock(Runnable.class);

    final var failure = assertThrows(StorageException.class,
        () -> wowCache.shrinkFile(id, PAGE_SIZE, clearTail));
    assertTrue(failure.getMessage().contains("no file entry is open"));
    Mockito.verifyNoInteractions(clearTail);
  }

  @Test
  public void orderedShrinkRejectsOpenHandleWithoutLiveEntryEvenOnRetry() throws Exception {
    final long id = preparePublishedFileWithRetainedPrefixAndTail();
    final int internalId = wowCache.internalFileId(id);
    final var table = wowCache.logicalFiles();
    final var name = PageFileNames.layout28(table.live(internalId).identity());
    final var path = pendingPath(id);
    final var bytes = Files.readAllBytes(path);
    final var clearTail = mock(Runnable.class);
    final var writeCache = observeShrinkCleanup(clearTail);
    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    try {
      final var tail = readCache.loadForRead(id, 2, wowCache, false);
      assertNotNull(tail);
      readCache.releaseFromRead(tail);
      table.forget(internalId);
      assertNotNull(files.get(id));

      for (int attempt = 0; attempt < 2; attempt++) {
        final var failure = assertThrows(IOException.class,
            () -> readCache.shrinkFile(id, PAGE_SIZE, writeCache));
        assertTrue(failure.getMessage().contains("without a live logical entry"));
        assertEquals(3L * PAGE_SIZE, Files.size(path));
        assertArrayEquals(bytes, Files.readAllBytes(path));
        assertRetainedSegments(Set.of(41L, 42L));
        assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));
        Mockito.verifyNoInteractions(clearTail);
      }
    } finally {
      table.register(name, internalId, false, 3, 3, true);
      readCache.clear();
    }
  }

  @Test
  public void orderedShrinkDiscardsPublishedTailRetentionOnlyAfterConfirmedTruncate()
      throws Exception {
    final long id = preparePublishedFileWithRetainedPrefixAndTail();
    final var path = pendingPath(id);
    final var bytes = Files.readAllBytes(path);
    final var original = files.remove(id);
    final var file = mock(File.class, org.mockito.AdditionalAnswers.delegatesTo(original));
    // The first truncate returns without changing physical length.
    Mockito.doNothing().doAnswer(call -> {
      original.shrink(call.getArgument(0));
      return null;
    }).when(file).shrink(2L * PAGE_SIZE);
    files.add(id, file);
    try {
      final var failure = assertThrows(IOException.class,
          () -> wowCache.shrinkFile(id, 2L * PAGE_SIZE));
      assertTrue(failure.getMessage().contains("still exceeds"));
      assertEquals(3L * PAGE_SIZE, Files.size(path));
      assertArrayEquals(bytes, Files.readAllBytes(path));
      assertRetainedSegments(Set.of(41L, 42L));

      assertTrue(wowCache.shrinkFile(id, 2L * PAGE_SIZE));
      assertShrunkPrefix(id, 119);
      assertRetainedSegments(Set.of(41L));
    } finally {
      files.remove(id);
      files.add(id, original);
    }
  }

  @Test
  public void orderedShrinkWrapsPublishedDiscardErrorWithoutChangingFileOrExtents()
      throws Exception {
    assertPublishedShrinkWrapsDiscardFailure(new LinkageError("Discard body failed"));
  }

  @Test
  public void orderedShrinkWrapsHighLevelDiscardErrorWithoutChangingFileOrExtents()
      throws Exception {
    assertPublishedShrinkWrapsDiscardFailure(new HighLevelDiscardError());
  }

  @Test
  public void orderedShrinkReportsPublishedDiscardErrorBeforeFormatting() throws Exception {
    final long id = preparePublishedFileWithRetainedPrefixAndTail();
    final var path = pendingPath(id);
    final int internalId = wowCache.internalFileId(id);
    final var state = wowCache.logicalFiles().live(internalId);
    wowCache = Mockito.spy(wowCache);
    final var error = new BlockingFormattingError(commitExecutorThread());
    Mockito.doThrow(error).doCallRealMethod().when(wowCache).doRemoveCachePages(internalId, 2);

    assertFailureCompletesBeforeFormatting(error, () -> wowCache.shrinkFile(id, 2L * PAGE_SIZE));

    assertEquals(3L * PAGE_SIZE, Files.size(path));
    assertEquals(3, state.logicalExtent());
    assertEquals(3, state.diskExtent());
  }

  private Thread commitExecutorThread() throws Exception {
    return flushExecutor().submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
  }

  private void assertFailureCompletesBeforeFormatting(BlockingFormattingError error,
      ThrowingRunnable operation) throws Exception {
    final var result =
        new FutureTask<>(() -> assertThrows(WriteCacheException.class, operation));
    final var caller = Thread.ofPlatform().daemon().start(result);
    try {
      // The caller must receive the failure while formatting is still blocked.
      assertCause(result.get(10, TimeUnit.SECONDS), error);
    } catch (TimeoutException timeout) {
      throw new AssertionError(
          "Caller must receive WriteCacheException before the formatting latch opens", timeout);
    } finally {
      error.allowFormatting.countDown();
      // Drain any failure logging that runs on the commitExecutor() thread after completion.
      sharedFixture.exited(caller, 10_000);
      flushExecutor().submit(() -> {
      }).get(10, TimeUnit.SECONDS);
      assertFalse("Caller must stop after the formatting latch opens", caller.isAlive());
    }
  }

  private static final class BlockingFormattingError extends Error {

    private final Thread commitThread;
    private final CountDownLatch allowFormatting = new CountDownLatch(1);

    private BlockingFormattingError(Thread commitThread) {
      super("Discard body failed");
      this.commitThread = commitThread;
    }

    @Override
    public String toString() {
      awaitFormattingPermission();
      return super.toString();
    }

    @Override
    public String getLocalizedMessage() {
      awaitFormattingPermission();
      return super.getLocalizedMessage();
    }

    private void awaitFormattingPermission() {
      if (Thread.currentThread() == commitThread) {
        try {
          // Keep a failed regression bounded even if the caller cannot release the latch.
          allowFormatting.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  private static final class HighLevelDiscardError extends Error implements HighLevelException {

    private HighLevelDiscardError() {
      super("Discard body failed");
    }
  }

  @Test
  public void orderedShrinkWrapsPublishedDiscardIOExceptionWithoutChangingFileExtentsOrRetention()
      throws Exception {
    assertPublishedShrinkWrapsDiscardFailure(new IOException("Discard body failed"));
  }

  @Test
  public void
      orderedShrinkWrapsPublishedDiscardRuntimeExceptionWithoutChangingFileExtentsOrRetention()
          throws Exception {
    assertPublishedShrinkWrapsDiscardFailure(new IllegalStateException("Discard body failed"));
  }

  private void assertPublishedShrinkWrapsDiscardFailure(Throwable failure) throws Exception {
    final long id = preparePublishedFileWithRetainedPrefixAndTail();
    final var path = pendingPath(id);
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));

    assertDiscardFailureIsWrapped(id, failure);

    assertEquals(3L * PAGE_SIZE, Files.size(path));
    assertEquals(3, state.logicalExtent());
    assertEquals(3, state.diskExtent());
    assertRetainedSegments(Set.of(41L, 42L));
  }

  @Test
  public void orderedShrinkWrapsDiscardErrorWithoutChangingExtentsInPendingFixture()
      throws Exception {
    final long id = preparePendingPage(9351, null);
    final var path = pendingPath(id);
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));
    // Retain the tail through an attempted first write that cannot create its file.
    Files.write(path, new byte[] {1});
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(42L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    assertThrows(InvocationTargetException.class, () -> flushWithSelector(id, 1));
    Files.delete(reclaim(path));
    assertNull(files.get(id));
    assertRetainedSegments(Set.of(42L));

    assertDiscardFailureIsWrapped(id, new LinkageError("Discard body failed"));

    assertTrue(Files.notExists(path));
    assertNull(files.get(id));
    assertEquals(3, state.logicalExtent());
    assertEquals(0, state.diskExtent());
    assertRetainedSegments(Set.of(42L));
  }

  private void assertDiscardFailureIsWrapped(long id, Throwable failure) throws Exception {
    wowCache = Mockito.spy(wowCache);
    final var commitThread = commitExecutorThread();
    final int internalId = wowCache.internalFileId(id);
    Mockito.doAnswer(call -> {
      assertSame("Discard must run on the commitExecutor() thread",
          commitThread, Thread.currentThread());
      throw failure;
    }).doCallRealMethod().when(wowCache).doRemoveCachePages(internalId, 2);

    final var wrapped = assertThrows(WriteCacheException.class,
        () -> wowCache.shrinkFile(id, 2L * PAGE_SIZE));
    assertCause(wrapped, failure);
    assertTrue(wrapped.getMessage().contains("File data removal was abnormally terminated"));
    assertTrue(wrapped.getMessage().contains(storageName));
  }

  @Test
  public void orderedShrinkPropagatesSameErrorFromPhysicalTruncate() throws Exception {
    assertOrderedShrinkPropagatesTruncateFailure(LinkageError.class,
        new LinkageError("Channel truncate failed"));
  }

  @Test
  public void orderedShrinkPropagatesSameIOExceptionFromPhysicalTruncate() throws Exception {
    assertOrderedShrinkPropagatesTruncateFailure(IOException.class,
        new IOException("Channel truncate failed"));
  }

  private <T extends Throwable> void assertOrderedShrinkPropagatesTruncateFailure(
      Class<T> type, T failure) throws Exception {
    final long id = preparePendingPage(9351, null);
    wowCache.flush(id);
    final var file = files.get(id);
    final var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    final var realChannel = (AsynchronousFileChannel) channelField.get(file);
    final var channel = mock(AsynchronousFileChannel.class,
        org.mockito.AdditionalAnswers.delegatesTo(realChannel));
    Mockito.doThrow(failure).when(channel).truncate(Mockito.anyLong());

    try {
      channelField.set(file, channel);
      assertSame(failure, assertThrows(type, () -> wowCache.shrinkFile(id, 2L * PAGE_SIZE)));
    } finally {
      channelField.set(file, realChannel);
    }
  }

  // Removing the only higher image must not leave permission for an uncovered pending blank.
  @Test
  public void pendingBlankRejectsCoveragePurgedByShrink() throws Exception {
    final long id = preparePendingPage(9263, null);
    wowCache.close(id, false);
    cacheUnwrittenImage(id, 3, 333);
    wowCache.shrinkFile(id, 3L * PAGE_SIZE);
    final var blank = WOWCache.class.getDeclaredMethod("writeMaterializedBlank",
        int.class, int.class, LogicalPageFileTable.Extents.class);
    blank.setAccessible(true);
    assertThrows(InvocationTargetException.class, () -> blank.invoke(wowCache,
        wowCache.internalFileId(id), 2, wowCache.lifetimeToken(wowCache.internalFileId(id))));
    assertFalse(Files.exists(pendingPath(id)));
  }

  private void assertInterruptedShrink(boolean fail) throws Exception {
    final long id = preparePendingPage(9349, null);
    cacheUnwrittenImage(id, 1, 119);
    wowCache.flush(id);
    final var file = files.get(id);
    final var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    final var realChannel = (AsynchronousFileChannel) channelField.get(file);
    final var gate = new ShrinkGate();
    final var cause = new IOException("Cannot truncate channel");
    final var channel = mock(AsynchronousFileChannel.class,
        org.mockito.AdditionalAnswers.delegatesTo(realChannel));
    Mockito.doAnswer(call -> {
      gate.block();
      if (fail) {
        throw cause;
      }
      return realChannel.truncate(call.getArgument(0));
    }).when(channel).truncate(Mockito.anyLong());
    final var clearTail = mock(Runnable.class);
    final var writeCache = observeShrinkCleanup(clearTail);
    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    final var caller = new AtomicReference<Thread>();
    final var tail = readCache.loadForRead(id, 2, wowCache, false);
    assertNotNull(tail);
    readCache.releaseFromRead(tail);
    channelField.set(file, channel);
    try {
      final var shrink = asyncFileExecutor.submit(() -> {
        caller.set(Thread.currentThread());
        try {
          if (fail) {
            final var failure = assertThrows(IOException.class,
                () -> readCache.shrinkFile(id, 2L * PAGE_SIZE, writeCache));
            assertSame(cause, failure);
            assertEquals(1, failure.getSuppressed().length);
            assertTrue(failure.getSuppressed()[0] instanceof ThreadInterruptedException);
          } else {
            assertThrows(ThreadInterruptedException.class,
                () -> readCache.shrinkFile(id, 2L * PAGE_SIZE, writeCache));
          }
          assertTrue(Thread.currentThread().isInterrupted());
          if (!fail) {
            assertNull(readCache.getCacheEntryOptimistic(id, 2));
            Mockito.verify(clearTail).run();
          }
        } finally {
          Thread.interrupted();
        }
      });
      try {
        awaitShrinkGate(gate.entered);
        caller.get().interrupt();
      } finally {
        gate.release.countDown();
        shrink.get(10, TimeUnit.SECONDS);
      }
      onFlushExecutor(() -> {
      });
      if (fail) {
        assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));
        Mockito.verifyNoInteractions(clearTail);
        assertThrows(IOException.class, () -> readCache.shrinkFile(id, 2L * PAGE_SIZE, writeCache));
        assertSame(tail, readCache.getCacheEntryOptimistic(id, 2));
        Mockito.verifyNoInteractions(clearTail);
        assertEquals(3, wowCache.getFilledUpTo(id));
        assertEquals(3L * PAGE_SIZE, Files.size(pendingPath(id)));
      } else {
        assertNull(readCache.getCacheEntryOptimistic(id, 2));
        assertShrunkPrefix(id, 119);
      }
    } finally {
      channelField.set(file, realChannel);
      readCache.clear();
    }
  }

  // Observe the actual callback invocation without replacing the read-cache cleanup.
  private WOWCache observeShrinkCleanup(Runnable observer) throws IOException {
    final var cache = wowCache;
    final var observed = mock(WOWCache.class, org.mockito.AdditionalAnswers.delegatesTo(cache));
    Mockito.doAnswer(call -> {
      final Runnable clearTail = call.getArgument(2);
      return cache.shrinkFile(call.getArgument(0), call.getArgument(1), () -> {
        observer.run();
        clearTail.run();
      });
    }).when(observed).shrinkFile(Mockito.anyLong(), Mockito.anyLong(), any(Runnable.class));
    return observed;
  }

  private CountDownLatch witnessShrinkSubmission() {
    if (!Mockito.mockingDetails(wowCache).isSpy()) {
      wowCache = Mockito.spy(wowCache);
    }
    final var submitted = new CountDownLatch(1);
    Mockito.doAnswer(call -> {
      final var result = call.callRealMethod();
      submitted.countDown();
      return result;
    }).when(wowCache).submitShrinkStep(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyInt());
    return submitted;
  }

  private void assertShrunkPrefix(long id, int value) throws Exception {
    assertEquals(2L * PAGE_SIZE, Files.size(pendingPath(id)));
    assertEquals(2, wowCache.getFilledUpTo(id));
    assertMaterializedContents(id, 2, 1, value);
    assertNull(wowCache.loadIfPresent(id, 2, false));
  }

  @Test
  public void hideBeforeQueuedWritesFinalizesAnAbsentFileWithoutForcingWal() throws Exception {
    final long id = preparePendingPage(9450, null);
    final var marks = new TrackerMarks(id, List.of(2L, 7L));
    marks.assertRetained(true);
    final int internal = wowCache.internalFileId(id);
    final var identity = PageFileIdentity.decode(internal);
    final var path = pendingPath(id);
    final var wal = Mockito.spy(writeAheadLog);
    setCacheField("writeAheadLog", wal);
    final int openBefore = files.openFilesCount();
    final var blank = new EnsurePageIsValidInFileTask(internal, 2, wowCache);
    final var flush = new FileFlushTask(wowCache, Set.of(internal));

    reclaim(wowCache).deleteFile(id, DROP_END);
    marks.assertRetained(false);
    onFlushExecutor(blank::run);
    onFlushExecutor(() -> flush.call());

    assertTrue(wowCache.logicalFiles().deleted(internal));
    assertNull(wowCache.logicalFiles().hidden(internal));
    assertFalse(Files.exists(path));
    assertNull(files.get(id));
    assertEquals(openBefore, files.openFilesCount());
    assertFalse(wowCache.exists(PageFileNames.layout28(identity)));
    assertEquals(0, wowCache.getExclusiveWriteCachePagesSize());
    Mockito.verify(wal, Mockito.never()).flush();
    wowCache.flush();
    Mockito.verify(wal).flush();
  }

  @Test
  public void redundantDeletesPreserveFinalizedDropAndRejectStalePage() throws Exception {
    final long id = preparePendingPage(9464, null);
    final var path = pendingPath(id);
    final int internal = wowCache.internalFileId(id);
    final var page = wowCache.load(id, 2, new ModifiableBoolean(), false);
    try {
      reclaim(wowCache).deleteFile(id, DROP_END);
      reclaim(wowCache).deleteFile(id);
      assertThrows(StorageException.class, () -> wowCache.store(id, 2, page));
      assertNull(wowCache.loadIfPresent(id, 2, false));
      assertNull(wowCache.load(id, 2, new ModifiableBoolean(), false));
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(id, 2, false));

      // Neither overload replaces the original drop position.
      assertEquals(DROP_END, wowCache.logicalFiles().state(internal).dropEndLsn());
      reclaim(wowCache).deleteFile(id, new LogSequenceNumber(10, 1));
      assertEquals(DROP_END, wowCache.logicalFiles().state(internal).dropEndLsn());
      assertNull(files.get(id));
      assertFalse(Files.exists(path));
    } finally {
      page.decrementReadersReferrer();
    }
  }

  @Test
  public void redundantDeletesPreserveHiddenHandleAndRejectStalePage() throws Exception {
    final long id = preparePendingPage(9465, null);
    final var path = pendingPath(id);
    final int internal = wowCache.internalFileId(id);
    flushWithSelector(id, 1);
    final var handle = spyAsyncHandle(id);
    final var page = wowCache.load(id, 2, new ModifiableBoolean(), false);
    try {
      reclaim(wowCache).deleteFile(id, DROP_END);
      Mockito.clearInvocations(handle);
      reclaim(wowCache).deleteFile(id);
      reclaim(wowCache).deleteFile(id, new LogSequenceNumber(10, 1));

      assertEquals(DROP_END, wowCache.logicalFiles().hidden(internal).dropEndLsn());
      assertSame(handle, files.get(id));
      assertTrue(Files.exists(path));
      assertThrows(StorageException.class, () -> wowCache.store(id, 2, page));
      assertNull(wowCache.loadIfPresent(id, 2, false));
      assertNull(wowCache.load(id, 2, new ModifiableBoolean(), false));
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(id, 2, false));
      assertThrows(StorageException.class, () -> wowCache.updateDirtyPagesTable(page, DROP_END));
      Mockito.verifyNoInteractions(handle);
      assertTrue(handle.isOpen());
    } finally {
      page.decrementReadersReferrer();
    }
  }

  @Test(timeout = 30_000)
  public void finalizedDropRejectsDirtyMarksAndDoesNotBlockSegmentFlush() throws Exception {
    final long id = preparePendingPage(9466, null);
    final int internal = wowCache.internalFileId(id);
    final var page = wowCache.load(id, 2, new ModifiableBoolean(), false);
    try {
      reclaim(wowCache).deleteFile(id, DROP_END);
      assertThrows(StorageException.class, () -> wowCache.updateDirtyPagesTable(page, DROP_END));

      final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
      assertTrue(changedCandidates(tracker, internal).isEmpty());
      assertTrue(((Map<?, ?>) cacheField("dirtyPages")).isEmpty());
      wowCache.flushTillSegment(DROP_END.getSegment() + 1);
      assertNull(earliestRetainedSegment());
    } finally {
      page.decrementReadersReferrer();
    }
  }

  @Test(timeout = 30_000)
  public void durableReadCacheDropDoesNotSubmitExclusiveFlushAtLimit() throws Exception {
    assertDeadlines(null, deadlineWorker(30_000, TimeUnit.MILLISECONDS));
    final long id = preparePendingPage(9455, null);
    flushWithSelector(id, 1);
    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    final var wal = Mockito.spy(writeAheadLog);
    setCacheField("writeAheadLog", wal);
    // Releasing one dirty reader crosses this limit.
    setCacheField("exclusiveWriteCacheMaxSize", 0);
    wowCache = Mockito.spy(wowCache);
    final var identity = PageFileIdentity.decode(wowCache.internalFileId(id));
    Mockito.doAnswer(call -> {
      assertEquals(1, wowCache.getExclusiveWriteCachePagesSize());
      return call.callRealMethod();
    }).when(wowCache).submitHideStep(identity, DROP_END);
    try {
      final var page = readCache.loadOrAddForWrite(id, 2, wowCache, false, DROP_END);
      page.setEndLSN(DROP_END);
      readCache.releaseFromWrite(page, wowCache, true);
      assertEquals(0, wowCache.getExclusiveWriteCachePagesSize());

      readCache.deleteFile(id, reclaim(wowCache), DROP_END);

      Mockito.verify(wowCache, Mockito.never()).executeFlush(any(), any());
      Mockito.verify(wal, Mockito.never()).flush();
      assertEquals(0, wowCache.getExclusiveWriteCachePagesSize());
    } finally {
      readCache.closeStorage(reclaim(wowCache));
      wowCache = null;
    }
  }

  @Test
  public void hidePurgesNewDirtyImageButKeepsMarksAndMaterializedBytes() throws Exception {
    final long id = preparePendingPage(9456, null);
    final int internal = wowCache.internalFileId(id);
    flushWithSelector(id, 1);
    final var path = pendingPath(id);
    final byte[] before = Files.readAllBytes(path);
    cacheUnwrittenImage(id, 2, 999);
    final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
    tracker.mark(internal, 2);
    assertEquals(List.of(2L), changedCandidates(tracker, internal));
    assertEquals(1, wowCache.getExclusiveWriteCachePagesSize());

    reclaim(wowCache).deleteFile(id, DROP_END);

    assertTrue(((Map<?, ?>) cacheField("writeCachePages")).isEmpty());
    assertTrue(((Map<?, ?>) cacheField("dirtyPages")).isEmpty());
    assertEquals(List.of(2L), changedCandidates(tracker, internal));
    assertEquals(0, wowCache.getExclusiveWriteCachePagesSize());
    assertEquals(0, wowCache.getExclusiveWritePagesCountForTest());
    assertArrayEquals(before, Files.readAllBytes(path));
  }

  private static List<Long> changedCandidates(ChangedPageTracker tracker, int internal) {
    final var pages = new java.util.ArrayList<Long>();
    final var snapshot = tracker.beginBackup();
    try {
      snapshot.pages().forEachCandidate(internal, pages::add);
      return pages;
    } finally {
      tracker.mergeBack(snapshot);
    }
  }

  @Test
  public void closeHiddenFileWithOrWithoutFlushLeavesHandleUntouched() throws Exception {
    final long id = preparePendingPage(9463, null);
    flushWithSelector(id, 1);
    final var handle = spyAsyncHandle(id);
    wowCache.deleteFile(id, DROP_END);
    deferredDeleteWal(DROP_END);
    Mockito.clearInvocations(handle);

    wowCache.close(id, false);
    wowCache.close(id, true);

    Mockito.verifyNoInteractions(handle);
    assertSame(handle, files.get(id));
    assertTrue(Files.exists(deferredDropPath(id)));
  }

  @Test
  public void storedPageVerificationReadsLiveFileWithoutReadingHiddenHandle() throws Exception {
    final long dropped = preparePendingPage(9457, null);
    flushWithSelector(dropped, 1);
    final var hiddenHandle = spyAsyncHandle(dropped);
    reclaim(wowCache).deleteFile(dropped, DROP_END);
    final long live = preparePendingPage(9458, null);
    flushWithSelector(live, 1);
    final var liveHandle = spyAsyncHandle(live);
    Mockito.clearInvocations(hiddenHandle, liveHandle);

    assertEquals(0, wowCache.checkStoredPages(null).length);

    Mockito.verify(liveHandle, Mockito.atLeastOnce())
        .read(Mockito.anyLong(), any(ByteBuffer.class), eq(true));
    Mockito.verify(hiddenHandle, Mockito.never())
        .read(Mockito.anyLong(), any(ByteBuffer.class), eq(true));
    assertSame(hiddenHandle, files.get(dropped));
  }

  @Test
  public void hideWaitsForFirstWriteAndAnUnrelatedWriteForcesHiddenContentsBeforeDwlTruncation()
      throws Exception {
    final long id = preparePendingPage(9451, null);
    final int internal = wowCache.internalFileId(id);
    final var identity = PageFileIdentity.decode(internal);
    final var path = pendingPath(id);
    final var gate = new ShrinkGate();
    final var submitted = new CountDownLatch(1);
    final var wal = Mockito.spy(writeAheadLog);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(
        new DoubleWriteLog.AppendResult(41L, false, 0),
        new DoubleWriteLog.AppendResult(42L, true, 7));
    setCacheField("writeAheadLog", wal);
    setCacheField("doubleWriteLog", dwl);
    setCacheField("callFsync", true);
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(call -> {
      final var handle = Mockito.spy((File) call.callRealMethod());
      Mockito.doAnswer(write -> {
        final var io =
            (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) write.callRealMethod();
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          gate.block();
          io.await();
        };
      }).when(handle).write(Mockito.anyList());
      return handle;
    }).when(wowCache).createFileHandle(any(), eq(internal));
    Mockito.doAnswer(call -> {
      final var future = call.callRealMethod();
      submitted.countDown();
      return future;
    }).when(wowCache).submitHideStep(identity, DROP_END);

    final var write = asyncFileExecutor.submit(() -> {
      flushWithSelector(id, 1);
      return null;
    });
    try {
      awaitShrinkGate(gate.entered);
      final var handle = files.get(id);
      assertNotNull(handle);
      final int openBefore = files.openFilesCount();
      Mockito.clearInvocations(handle);
      final var drop = asyncFileExecutor.submit(() -> {
        reclaim(wowCache).deleteFile(id, DROP_END);
        return null;
      });
      awaitShrinkGate(submitted);
      assertFalse(drop.isDone());
      assertNull(wowCache.logicalFiles().hidden(internal));
      gate.release.countDown();
      write.get(10, TimeUnit.SECONDS);
      drop.get(10, TimeUnit.SECONDS);

      assertTrue(Files.exists(path));
      assertEquals(DROP_END, wowCache.logicalFiles().hidden(internal).dropEndLsn());
      assertSame(handle, files.get(id));
      assertTrue(handle.isOpen());
      assertEquals(openBefore, files.openFilesCount());
      assertRetainedSegments(Set.of(41L));
      assertHiddenFileLookupAndAdmission(id, identity);
      reclaim(wowCache).deleteFile(id);
      wowCache.flush(id);
      Mockito.verify(wal, Mockito.never()).flush();
      Mockito.verify(handle, Mockito.never()).delete();
      Mockito.verify(handle, Mockito.never()).synch();

      wowCache.syncDataFiles();
      Mockito.verify(handle, Mockito.never()).synch();
      final long unrelated = preparePendingPage(9452, null);
      flushWithSelector(unrelated, 1);
      final var order = Mockito.inOrder(handle, dwl);
      order.verify(handle).synch();
      order.verify(dwl).acknowledgeSync(7);
      order.verify(dwl).truncate(Set.of());
      assertRetainedSegments(Set.of());
      assertTrue(Files.exists(path));
    } finally {
      gate.release.countDown();
    }
  }

  private void assertHiddenFileLookupAndAdmission(long id, PageFileIdentity identity)
      throws Exception {
    final var name = PageFileNames.layout28(identity);
    assertFalse(wowCache.exists(id));
    assertFalse(wowCache.exists(name));
    assertEquals(-1L, wowCache.fileIdByName(name));
    assertNull(wowCache.fileNameById(id));
    assertNull(wowCache.nativeFileNameById(id));
    assertFalse(wowCache.files().containsKey(name));
    assertEquals(Integer.valueOf(-identity.internalId()), wowCache.registeredFileId(name));
    assertTrue(wowCache.deletedFiles().contains(name));
    assertEquals(0, wowCache.physicalSizeForBackupSnapshot(id));
    assertNull(wowCache.load(id, 2, new ModifiableBoolean(), false));
    assertNull(wowCache.loadIfPresent(id, 2, false));
    assertThrows(StorageException.class, () -> wowCache.loadOrAdd(id, 2, false));
    assertThrows(StorageException.class, () -> wowCache.store(id, 2, null));
    assertThrows(StorageException.class, () -> wowCache.shrinkFile(id, 0));
    assertThrows(StorageException.class, () -> wowCache.bookFileId(name));
    assertThrows(StorageException.class, () -> wowCache.bookFileId(name, id, false));
    assertThrows(StorageException.class, () -> wowCache.addFile(name, id));
    assertThrows(StorageException.class, () -> wowCache.admitExpectedFile(identity));
    for (final var permission : RecoveryFilePermission.values()) {
      assertThrows(StorageException.class, () -> registerRecoveryMode(id, permission));
    }
    final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
    assertEquals(List.of(2L), changedCandidates(tracker, identity.internalId()));
  }

  @Test
  public void writerHideFailureReachesTheCallerWithoutChangingMembership() throws Exception {
    final long id = preparePendingPage(9453, null);
    final var identity = PageFileIdentity.decode(wowCache.internalFileId(id));
    final var failure = new IOException("Cannot hide file");
    wowCache = Mockito.spy(wowCache);
    Mockito.doReturn(java.util.concurrent.CompletableFuture.failedFuture(failure))
        .when(wowCache).submitHideStep(identity, DROP_END);
    assertSame(failure,
        assertThrows(IOException.class, () -> reclaim(wowCache).deleteFile(id, DROP_END)));
    assertTrue(wowCache.exists(id));
    assertEquals(1, wowCache.getExclusiveWriteCachePagesSize());
  }

  @Test
  public void emptyPeriodicCycleUnlinksOnlyAfterForcedWalCoversDrop() throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = files.get(id);
    final int openBefore = files.openFilesCount();
    final var wal = deferredDeleteWal(null);
    // Leave the original cache paused so only manual cycles run on the spy.
    wowCache = Mockito.spy(wowCache);
    flushWithSelector(id, 3);
    assertTrue(Files.exists(path));
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    assertHiddenDrop(id);
    Mockito.doReturn(new LogSequenceNumber(9, 9)).when(wal).getFlushedLsn();
    flushWithSelector(id, 3);
    assertTrue(Files.exists(path));
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    assertEquals(openBefore, files.openFilesCount());
    assertHiddenDrop(id);
    Mockito.doReturn(DROP_END).when(wal).getFlushedLsn();
    flushWithSelector(id, 3);
    assertUnlinkedDrop(id, path, handle, openBefore);
    Mockito.verify(wal, Mockito.never()).flush();
  }

  @Test
  public void replayUnlinkRefusalRetainsDwlProtectionAndFinishesRegistryRemoval() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9480);
    final long id = wowCache.addFile(PageFileNames.layout28(identity),
        wowCache.externalFileId(identity.internalId()), true);
    final var page = wowCache.loadOrAdd(id, 0, false);
    try {
      wowCache.store(id, 0, page);
    } finally {
      page.decrementReadersReferrer();
    }
    flushWithSelector(id, 1);
    final var path = pendingPath(id);
    final var retained = Files.readAllBytes(path);
    // Simulate an unresolved retained image for a later page of this file.
    final var pointer = mock(CachePointer.class);
    when(pointer.getFileId()).thenReturn(id);
    when(pointer.getPageIndex()).thenReturn(1);
    final var retention = pageRetentionState();
    onFlushExecutor(() -> {
      final var attempt = retention.appendSucceeded(pointer, 41L, true);
      retention.writesFailed(List.of(attempt));
    });
    assertRetainedSegments(Set.of(41L));
    assertTrue(savedRegistry().contains(identity.internalId()));
    // Close the channel before moving the file, but keep the cache's handle and DWL state.
    ((AsyncFile) files.get(id)).closeAfterFailedCreate();
    // Turn the backing path into a deterministic unlink refusal.
    final var heldBytes = Files.move(path, path.resolveSibling("retained-bytes"));
    Files.createDirectory(path);
    Files.move(heldBytes, path.resolve("retained-bytes"));

    reclaim(wowCache).deleteFileForReplay(id);

    assertTrue(wowCache.logicalFiles().deleted(identity.internalId()));
    assertNull(files.get(id));
    assertArrayEquals(retained, Files.readAllBytes(path.resolve("retained-bytes")));
    assertRetainedSegments(Set.of(41L));
    assertFalse(savedRegistry().contains(identity.internalId()));
  }

  @Test
  public void replayRefusalRemovesPendingOwnerButKeepsDurableRetentionUntilUnlink()
      throws Exception {
    final long id = prepareUnpublishedHandleWithRetainedTail();
    final int internal = wowCache.internalFileId(id);
    final var path = pendingPath(id);
    final var handle = (AsyncFile) files.get(id);
    assertFalse(wowCache.isNonDurable(id));
    assertSame(wowCache.logicalFiles().live(internal).extents(), pendingOwners().get(internal));
    assertRetainedSegments(Set.of(1L));
    final var before = Files.readAllBytes(path);
    // Keep the registered handle and its unpublished owner while making unlink fail.
    handle.closeAfterFailedCreate();
    final var moved = Files.move(path, path.resolveSibling("retained-pending-bytes"));
    Files.createDirectory(path);
    final var retained = Files.move(moved, path.resolve("retained-pending-bytes"));

    reclaim(wowCache).deleteFileForReplay(id);

    assertTrue(wowCache.logicalFiles().deleted(internal));
    assertNull(files.get(id));
    assertNull(pendingOwners().get(internal));
    assertArrayEquals(before, Files.readAllBytes(retained));
    assertRetainedSegments(Set.of(1L));

    // A later redo can unlink the now-empty path and release the unresolved image.
    Files.delete(reclaim(retained));
    reclaim(wowCache).deleteFileForReplay(id);

    assertFalse(Files.exists(path));
    assertRetainedSegments(Set.of());
  }

  @Test
  public void coveredPathlessHiddenDropFinalizesAtOriginalEndLsn() throws Exception {
    final long id = registerPendingFixture(9480, null);
    final var marks = new TrackerMarks(id, List.of(7L));
    final var path = deferredDropPath(id);
    // A path without a handle routes the drop through HIDDEN rather than immediate finalization.
    Files.createFile(path);
    reclaim(wowCache).deleteFile(id, DROP_END);
    assertHiddenDrop(id);
    marks.assertRetained(true);
    assertNull(files.get(id));
    Files.delete(reclaim(path));
    deferredDeleteWal(DROP_END);

    wowCache.flush(id);

    marks.assertRetained(false);
    final var state = wowCache.logicalFiles().state(wowCache.internalFileId(id));
    assertEquals(LogicalPageFileTable.Kind.DELETED, state.kind());
    assertEquals(DROP_END, state.dropEndLsn());
    assertNull(files.get(id));
    assertFalse(Files.exists(path));
  }

  @Test
  public void cacheWideFlushUnlinksWithNoLiveFilesOrDirtyPages() throws Exception {
    assertEmptyExplicitFlushUnlinks(true);
  }

  @Test
  public void selectedFlushUnlinksWithNoLiveFilesOrDirtyPages() throws Exception {
    assertEmptyExplicitFlushUnlinks(false);
  }

  private void assertEmptyExplicitFlushUnlinks(boolean all) throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = files.get(id);
    final int openBefore = files.openFilesCount();
    final var wal = all ? walThatCoversDropOnForce(path) : deferredDeleteWal(DROP_END);
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(call -> {
      assertTrue(Files.exists(path));
      assertFalse(handle.isOpen());
      assertNull(files.get(id));
      assertHiddenDrop(id);
      return call.callRealMethod();
    }).when(wowCache).deleteHiddenPath(path);
    try {
      if (all) {
        wowCache.flush();
        Mockito.verify(wal).flush();
      } else {
        wowCache.flush(id);
        Mockito.verify(wal, Mockito.never()).flush();
      }
      assertUnlinkedDrop(id, path, handle, openBefore);
    } finally {
      setCacheField("writeAheadLog", writeAheadLog);
    }
  }

  @Test(timeout = 90_000)
  public void materializedDropKeepsBothGenerationsUntilWalCoversUnlink() throws Exception {
    final long id = preparePendingPage(9480, null);
    flushWithSelector(id, 1);
    final var marks = new TrackerMarks(id, List.of(2L, 7L));
    final var path = deferredDropPath(id);
    final var wal = deferredDeleteWal(new LogSequenceNumber(9, 9));
    marks.assertRetained(true);

    reclaim(wowCache).deleteFile(id, DROP_END);
    marks.assertRetained(true);
    // Run an empty periodic cycle. An explicit cache-wide flush could force the WAL.
    wowCache = Mockito.spy(wowCache);
    flushWithSelector(id, 3);
    Mockito.verify(wal, Mockito.never()).flush();
    assertHiddenDrop(id);
    assertTrue(Files.exists(path));
    marks.assertRetained(true);

    final int internal = wowCache.internalFileId(id);
    final var table = Mockito.spy(wowCache.logicalFiles());
    final var hidden = table.hidden(internal);
    Mockito.doAnswer(call -> {
      // The file and its marks must be gone before another lifetime of this ID is allowed.
      assertFalse(Files.exists(path));
      marks.assertRetained(false);
      return call.callRealMethod();
    }).when(table).finalizeHiddenDrop(internal, hidden);
    setCacheField("logicalFiles", table);
    Mockito.doReturn(DROP_END).when(wal).getFlushedLsn();
    flushWithSelector(id, 3);
    Mockito.verify(table).finalizeHiddenDrop(internal, hidden);
    assertTrue(table.deleted(internal));
    assertFalse(Files.exists(path));
    marks.assertRetained(false);
  }

  private final class TrackerMarks {

    private final int target;
    private final int control;
    private final ChangedPageTracker tracker;
    private final ChangedPageTracker.SealedGeneration seal;
    private final List<Long> sealedTargetPages;

    private TrackerMarks(long id, List<Long> sealedTargetPages) throws Exception {
      target = wowCache.internalFileId(id);
      control = wowCache.internalFileId(registerPendingFixture(9499, null));
      this.sealedTargetPages = sealedTargetPages;
      tracker = (ChangedPageTracker) cacheField("changedPageTracker");
      tracker.mark(target, 7);
      tracker.mark(control, 9);
      seal = tracker.beginBackup();
      assertNotNull(seal);
      tracker.mark(target, 8);
      tracker.mark(control, 10);
    }

    private void assertRetained(boolean retained) {
      final var lock = tracker.saveOrderLock();
      lock.lock();
      try {
        final var snapshot = tracker.capture();
        assertSame(seal, snapshot.sealed());
        assertEquals("Sealed target marks", retained ? sealedTargetPages : List.of(),
            generationPages(seal.pages(), target));
        assertEquals("Active target marks", retained ? List.of(8L) : List.of(),
            generationPages(snapshot.active(), target));
        assertEquals(List.of(9L), generationPages(seal.pages(), control));
        assertEquals(List.of(10L), generationPages(snapshot.active(), control));
      } finally {
        lock.unlock();
      }
    }
  }

  private static List<Long> generationPages(ChangedPageTracker.Generation generation, int id) {
    final var pages = new java.util.ArrayList<Long>();
    generation.forEachCandidate(id, pages::add);
    return pages;
  }

  @Test
  public void missingPathCompletesTheDropAndDiscardsRetainedWrites() throws Exception {
    openLayout31Cache();
    setCacheField("callFsync", true);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any()))
        .thenReturn(new DoubleWriteLog.AppendResult(41L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    final long id = preparePendingPage(9480, null);
    flushWithSelector(id, 1);
    final var marks = new TrackerMarks(id, List.of(2L, 7L));
    reclaim(wowCache).deleteFile(id, DROP_END);
    assertHiddenDrop(id);
    marks.assertRetained(true);
    final var path = deferredDropPath(id);
    final var handle = files.get(id);
    final int openBefore = files.openFilesCount();
    assertRetainedSegments(Set.of(41L));
    assertTrue(files.close(id));
    Files.delete(reclaim(path));
    deferredDeleteWal(DROP_END);
    wowCache.flush();
    assertUnlinkedDrop(id, path, handle, openBefore);
    marks.assertRetained(false);
    assertRetainedSegments(Set.of());
  }

  @Test
  public void failedExplicitPassLatchesCloseFailureAndRetainsPathAndHandle() throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = spyAsyncHandle(id);
    final var failure = new IllegalStateException("hidden handle close failed");
    Mockito.doThrow(failure).when(handle).close();
    deferredDeleteWal(DROP_END);
    try {
      assertCause(assertThrows(WriteCacheException.class, () -> wowCache.flush(id)), failure);
      assertSame(failure, cacheField("flushError"));
      assertHiddenDrop(id);
      assertSame(handle, files.get(id));
      assertTrue(handle.isOpen());
      assertTrue(Files.exists(path));
    } finally {
      Mockito.doCallRealMethod().when(handle).close();
      setCacheField("flushError", null);
    }
  }

  @Test(timeout = 90_000)
  public void realUnlinkRefusalFinalizesOnceAndKeepsBothGenerations() throws Exception {
    final long id = registerPendingFixture(9480, null);
    final int internal = wowCache.internalFileId(id);
    final var marks = new TrackerMarks(id, List.of(7L));
    final var path = hideFileWithNonEmptyBackingDirectory(id);
    final var table = Mockito.spy(wowCache.logicalFiles());
    final var hidden = table.hidden(internal);
    setCacheField("logicalFiles", table);
    deferredDeleteWal(DROP_END);

    try (var logs = LogRecordCollector.attachTo(WOWCache.class)) {
      wowCache.flush(id);
      flushWithSelector(id, 3);

      Mockito.verify(table).finalizeHiddenDrop(internal, hidden);
      assertTrue(table.deleted(internal));
      assertEquals(DROP_END, table.state(internal).dropEndLsn());
      assertTrue(Files.isDirectory(path));
      assertTrue(Files.isRegularFile(path.resolve("retained")));
      final var refusals = logs.records().stream()
          .filter(record -> record.getThrown() instanceof DirectoryNotEmptyException)
          .toList();
      assertEquals(1, refusals.size());
      assertEquals(path.toString(),
          ((DirectoryNotEmptyException) refusals.getFirst().getThrown()).getFile());
      marks.assertRetained(true);
    }
  }

  @Test(timeout = 90_000)
  public void reusingIdAfterFinalizedUnlinkRefusalClearsBothGenerations() throws Exception {
    final long id = registerPendingFixture(9480, null);
    final int internal = wowCache.internalFileId(id);
    final var marks = new TrackerMarks(id, List.of(7L));
    final var path = hideFileWithNonEmptyBackingDirectory(id);
    deferredDeleteWal(DROP_END);

    wowCache.flush(id);
    assertTrue(wowCache.logicalFiles().deleted(internal));
    Files.delete(reclaim(path.resolve("retained")));
    Files.delete(reclaim(path));
    marks.assertRetained(true);

    final var name = PageFileNames.layout28(PageFileIdentity.decode(internal));
    assertEquals(id, wowCache.addFile(name, id));
    assertNotNull(wowCache.logicalFiles().live(internal));
    marks.assertRetained(false);
  }

  private Path hideFileWithNonEmptyBackingDirectory(long id) throws Exception {
    final var path = deferredDropPath(id);
    // A non-empty directory makes the real unlink fail without any file-handle or permission setup.
    Files.createDirectory(path);
    Files.createFile(path.resolve("retained"));
    reclaim(wowCache).deleteFile(id, DROP_END);
    assertHiddenDrop(id);
    assertNull(files.get(id));
    return path;
  }

  @Test
  public void unlinkRefusalFinalizesOnceAndLeavesUnrelatedWritesUsable() throws Exception {
    assertUnlinkRefusal(false);
  }

  @Test
  public void uncheckedUnlinkRefusalFinalizesOnceWithoutDiscardingUnresolvedWrites()
      throws Exception {
    assertUnlinkRefusal(true);
  }

  private void assertUnlinkRefusal(boolean unchecked) throws Exception {
    openLayout31Cache();
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any()))
        .thenReturn(new DoubleWriteLog.AppendResult(41L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    setCacheField("callFsync", true);
    final long id = preparePendingPage(9480, null);
    flushWithSelector(id, 1);
    final var marks = new TrackerMarks(id, List.of(2L, 7L));
    reclaim(wowCache).deleteFile(id, DROP_END);
    assertHiddenDrop(id);
    final var path = deferredDropPath(id);
    final var original = Files.readAllBytes(path);
    final var handle = spyAsyncHandle(id);
    final var retention = pageRetentionState();
    if (unchecked) {
      // Closing and forcing the handle cannot acknowledge an unresolved write.
      final var pointer = mock(CachePointer.class);
      when(pointer.getFileId()).thenReturn(id);
      when(pointer.getPageIndex()).thenReturn(2);
      onFlushExecutor(() -> {
        final var attempt = retention.appendSucceeded(pointer, 41L, true);
        retention.writesFailed(List.of(attempt));
      });
    }
    assertRetainedSegments(Set.of(41L));
    deferredDeleteWal(DROP_END);
    wowCache = Mockito.spy(wowCache);
    final var refusal = unchecked ? new IllegalStateException("unlink refused")
        : new java.nio.file.AccessDeniedException(path.toString());
    Mockito.doThrow(refusal).doCallRealMethod().when(wowCache).deleteHiddenPath(path);
    try (var logs = LogRecordCollector.attachTo(WOWCache.class)) {
      wowCache.flush(id);
      final var state = wowCache.logicalFiles().state(wowCache.internalFileId(id));
      assertEquals(LogicalPageFileTable.Kind.DELETED, state.kind());
      assertEquals(DROP_END, state.dropEndLsn());
      assertNull(wowCache.logicalFiles().hidden(wowCache.internalFileId(id)));
      assertNull(files.get(id));
      assertFalse(handle.isOpen());
      assertArrayEquals(original, Files.readAllBytes(path));
      marks.assertRetained(true);
      assertRetainedSegments(unchecked ? Set.of(41L) : Set.of());
      assertEquals(unchecked, retention.hasRetainedContents(id));
      assertNull(cacheField("flushError"));

      flushWithSelector(id, 3);
      final long unrelated = preparePendingPage(9481, null);
      wowCache.flush(unrelated);
      assertTrue(Files.size(pendingPath(unrelated)) > 0);
      assertArrayEquals(original, Files.readAllBytes(path));
      assertEquals(unchecked, retention.hasRetainedContents(id));
      assertNull(cacheField("flushError"));
      Mockito.verify(wowCache).deleteHiddenPath(path);
      Mockito.verify(handle, Mockito.never()).delete();
      final var warnings = logs.records().stream()
          .filter(record -> record.getLevel() == java.util.logging.Level.WARNING
              && record.getMessage().contains("cannot unlink dropped page file"))
          .toList();
      assertEquals(1, warnings.size());
      assertEquals("%s: cannot unlink dropped page file %s (file id %d)"
          .formatted(storageName, path, id), warnings.getFirst().getMessage());
      assertSame(refusal, warnings.getFirst().getThrown());
    } finally {
      if (unchecked) {
        // Fixture cleanup removes the path before releasing the injected unresolved write.
        Files.deleteIfExists(path);
        onFlushExecutor(() -> retention.discardAfterRemoval(id, 0));
      }
    }
  }

  @Test
  public void interruptedPeriodicCloseStillLatchesIndependentHandleCloseFailure() throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = spyAsyncHandle(id);
    final var failure = new IllegalStateException("force failed", new IOException("failed force"));
    deferredDeleteWal(DROP_END);
    Mockito.doAnswer(call -> {
      Thread.currentThread().interrupt();
      throw failure;
    }).when(handle).close();
    wowCache = Mockito.spy(wowCache);
    setCacheField("backgroundFlushPaused", false);
    try {
      onFlushExecutor(() -> {
        try {
          wowCache.executePeriodicFlush(mock(PeriodicFlushTask.class));
          assertTrue(Thread.currentThread().isInterrupted());
        } finally {
          Thread.interrupted();
        }
      });
      assertSame(failure, cacheField("flushError"));
      assertHiddenDrop(id);
      assertSame(handle, files.get(id));
      assertTrue(handle.isOpen());
      assertTrue(Files.exists(path));
    } finally {
      wowCache.pauseBackgroundFlush();
      Mockito.doCallRealMethod().when(handle).close();
      setCacheField("flushError", null);
    }
  }

  @Test
  public void recordedFailurePreservesCoveredDropAndReportsExplicitInterruption() throws Exception {
    assertRetainedDropPass(DeleteCaller.EXPLICIT, true, true);
  }

  @Test
  public void recordedFailurePreservesCoveredDropAndStopsInterruptedPeriodicPass()
      throws Exception {
    assertRetainedDropPass(DeleteCaller.PERIODIC, true, true);
  }

  @Test
  public void firstExplicitPassReleasesCoveredDropWithoutRecord() throws Exception {
    assertRetainedDropPass(DeleteCaller.EXPLICIT, false, false);
  }

  @Test
  public void firstExplicitPassRetainsCoveredDropWithRecord() throws Exception {
    assertRetainedDropPass(DeleteCaller.EXPLICIT, true, false);
  }

  @Test
  public void firstPeriodicPassReleasesCoveredDropWithoutRecord() throws Exception {
    assertRetainedDropPass(DeleteCaller.PERIODIC, false, false);
  }

  @Test
  public void firstPeriodicPassRetainsCoveredDropWithRecord() throws Exception {
    assertRetainedDropPass(DeleteCaller.PERIODIC, true, false);
  }

  @Test
  public void firstClosePassReleasesCoveredDropWithoutRecord() throws Exception {
    assertRetainedDropPass(DeleteCaller.CLOSE, false, false);
  }

  @Test
  public void firstClosePassRetainsCoveredDropWithRecord() throws Exception {
    assertRetainedDropPass(DeleteCaller.CLOSE, true, false);
  }

  @Test
  public void legacyCacheNeverSamplesRequiredForceSupplierDuringRotationDeletionOrClose()
      throws Exception {
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache();
    wowCache.setStorageFormat(StorageFormat.LAYOUT_29, () -> {
      throw new AssertionError("Layout 29 must not sample the force supplier");
    });
    wowCache.loadRegisteredFiles();
    wowCache.pauseBackgroundFlush();
    var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(null, true, 7));
    setCacheField("doubleWriteLog", dwl);
    var fileId = wowCache.addFile(AUX, 123456);
    var page = wowCache.loadOrAdd(fileId, 0, false);
    try {
      wowCache.store(fileId, 0, page);
    } finally {
      page.decrementReadersReferrer();
    }
    wowCache.flush(fileId);
    Mockito.verify(dwl).acknowledgeSync(7);
    reclaim(wowCache).deleteFile(fileId, DROP_END);
    assertNull(files.get(fileId));
    wowCache.close();
    Mockito.verify(dwl).close();
    wowCache = null;
  }

  private enum DeleteCaller {
    EXPLICIT, PERIODIC, CLOSE
  }

  private void assertRetainedDropPass(DeleteCaller caller, boolean recorded, boolean interrupt)
      throws Exception {
    wowCache.close();
    final var checks = new java.util.concurrent.atomic.AtomicInteger();
    startLayout31Cache(() -> {
      checks.incrementAndGet();
      return recorded;
    });
    final var id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = files.get(id);
    final var live = interrupt && caller == DeleteCaller.PERIODIC ? preparePendingPage(9481, null)
        : caller == DeleteCaller.EXPLICIT ? registerPendingFixture(9481, null) : -1;
    checks.set(0);
    final var wal = deferredDeleteWal(DROP_END);
    if (interrupt) {
      Mockito.doAnswer(call -> {
        Thread.currentThread().interrupt();
        return DROP_END;
      }).when(wal).getFlushedLsn();
    }

    assertTrue(Files.exists(path));
    assertEquals(DROP_END,
        wowCache.logicalFiles().hidden(wowCache.internalFileId(id)).dropEndLsn());
    if (caller == DeleteCaller.EXPLICIT) {
      if (interrupt) {
        var failure = assertThrows(WriteCacheException.class, () -> wowCache.flush(live));
        assertTrue(failure.getCause() instanceof ExecutionException);
        assertTrue(failure.getCause().getCause() instanceof InterruptedException);
      } else {
        wowCache.flush(live);
      }
    } else if (caller == DeleteCaller.PERIODIC) {
      wowCache = Mockito.spy(wowCache);
      Mockito.doReturn(java.util.concurrent.CompletableFuture.completedFuture(null))
          .when(wowCache).schedulePeriodicFlush(any(), Mockito.anyLong());
      setCacheField("backgroundFlushPaused", false);
      try {
        onFlushExecutor(() -> {
          try {
            wowCache.executePeriodicFlush(mock(PeriodicFlushTask.class));
            assertEquals(interrupt, Thread.currentThread().isInterrupted());
          } finally {
            Thread.interrupted();
          }
        });
      } finally {
        wowCache.pauseBackgroundFlush();
      }
      if (interrupt) {
        assertNull("The interrupted pass must not materialize its pending page", files.get(live));
      }
    } else {
      wowCache.close();
      wowCache = null;
    }

    assertEquals(recorded, Files.exists(path));
    assertTrue("The eligible release must check the record", checks.get() > 0);
    if (caller != DeleteCaller.CLOSE) {
      assertNull(cacheField("flushError"));
      if (recorded) {
        assertSame(handle, files.get(id));
        assertTrue(handle.isOpen());
      }
      setCacheField("writeAheadLog", writeAheadLog);
    }
  }

  @Test
  public void closeReportsWriterInterruptionWhileReadingUncoveredWalPosition() throws Exception {
    assertCloseInterruptedDuringWalSample(new LogSequenceNumber(9, 9));
  }

  @Test
  public void closeReportsWriterInterruptionWhileReadingUnknownWalPosition() throws Exception {
    assertCloseInterruptedDuringWalSample(null);
  }

  private void assertCloseInterruptedDuringWalSample(LogSequenceNumber position) throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = files.get(id);
    final var wal = deferredDeleteWal(position);
    Mockito.doAnswer(call -> {
      Thread.currentThread().interrupt();
      return position;
    }).when(wal).getFlushedLsn();

    try {
      final var failure = assertThrows(WriteCacheException.class, () -> {
        reclaim(wowCache).close();
        wowCache = null;
      });
      assertTrue(failure.getCause() instanceof InterruptedException);
      assertHiddenDrop(id);
      assertSame(handle, files.get(id));
      assertTrue(handle.isOpen());
      assertTrue(Files.exists(path));
    } finally {
      if (wowCache != null) {
        Mockito.doReturn(position).when(wal).getFlushedLsn();
      }
    }
  }

  @Test
  public void interruptedPeriodicPassRetainsClosedHandleUntilNextCycle() throws Exception {
    assertInterruptedDeferredDelete(false);
  }

  @Test
  public void interruptedClosePassReportsFailureWithoutClearingOwnership() throws Exception {
    assertInterruptedDeferredDelete(true);
  }

  private void assertInterruptedDeferredDelete(boolean close) throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = spyAsyncHandle(id);
    final int openBefore = files.openFilesCount();
    deferredDeleteWal(DROP_END);
    Mockito.doAnswer(call -> {
      call.callRealMethod();
      Thread.currentThread().interrupt();
      return null;
    }).when(handle).close();
    if (close) {
      final var failure = assertThrows(WriteCacheException.class, () -> reclaim(wowCache).close());
      assertTrue(failure.getCause() instanceof InterruptedException);
    } else {
      wowCache = Mockito.spy(wowCache);
      setCacheField("backgroundFlushPaused", false);
      try {
        onFlushExecutor(() -> {
          try {
            wowCache.executePeriodicFlush(mock(PeriodicFlushTask.class));
            assertTrue(Thread.currentThread().isInterrupted());
          } finally {
            Thread.interrupted();
          }
        });
      } finally {
        wowCache.pauseBackgroundFlush();
      }
    }
    assertHiddenDrop(id);
    assertNull(cacheField("flushError"));
    assertSame(handle, files.get(id));
    assertFalse(handle.isOpen());
    assertTrue(Files.exists(path));
    assertEquals(openBefore - 1, files.openFilesCount());

    Mockito.doCallRealMethod().when(handle).close();
    if (close) {
      reclaim(wowCache).close();
      wowCache = null;
      assertFalse(Files.exists(path));
      assertNull(files.get(id));
    } else {
      flushWithSelector(id, 3);
      assertUnlinkedDrop(id, path, handle, openBefore);
    }
  }

  @Test
  public void deletionWaitsForRunningPassEvenWhenItsBarrierWaitIsInterrupted() throws Exception {
    assertInterruptedDeletionBarrier(true);
  }

  @Test
  public void interruptedDeletionBarrierUnregistersUncoveredHandleWithoutUnlinking()
      throws Exception {
    assertInterruptedDeletionBarrier(false);
  }

  private void assertInterruptedDeletionBarrier(boolean covered) throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var handle = spyAsyncHandle(id);
    final var wal = deferredDeleteWal(covered ? DROP_END : new LogSequenceNumber(9, 9));
    wowCache = Mockito.spy(wowCache);
    final var gate = new ShrinkGate();
    Mockito.doAnswer(call -> {
      gate.block();
      return covered ? DROP_END : new LogSequenceNumber(9, 9);
    }).when(wal).getFlushedLsn();
    final var waiting = new CountDownLatch(1);
    final var finishedOrRetrying = new CountDownLatch(1);
    final var interruption = new AtomicReference<InterruptedException>();
    final var retried = new java.util.concurrent.atomic.AtomicBoolean();
    final var waiter = new AtomicReference<Thread>();
    Mockito.doAnswer(call -> {
      final var real = (Future<?>) call.callRealMethod();
      final var observed = mock(Future.class, AdditionalAnswers.delegatesTo(real));
      Mockito.doAnswer(get -> {
        if (interruption.get() == null) {
          waiting.countDown();
        } else {
          retried.set(true);
          finishedOrRetrying.countDown();
        }
        try {
          return real.get();
        } catch (InterruptedException failure) {
          interruption.set(failure);
          throw failure;
        }
      }).when(observed).get();
      return observed;
    }).when(wowCache).submitDeletionBarrier();

    setCacheField("backgroundFlushPaused", false);
    final var pass = flushExecutor().submit(
        () -> wowCache.executePeriodicFlush(mock(PeriodicFlushTask.class)));
    try {
      awaitShrinkGate(gate.entered);
      final var deletion = asyncFileExecutor.submit(() -> {
        waiter.set(Thread.currentThread());
        try {
          assertThrows(ThreadInterruptedException.class, () -> reclaim(wowCache).delete());
          assertTrue(Thread.currentThread().isInterrupted());
        } finally {
          Thread.interrupted();
          finishedOrRetrying.countDown();
        }
      });
      awaitShrinkGate(waiting);
      waiter.get().interrupt();
      awaitShrinkGate(finishedOrRetrying);
      assertTrue("Deletion must resume waiting on the accepted barrier", retried.get());
      assertFalse(deletion.isDone());
      assertTrue(Files.exists(path));
      assertSame(handle, files.get(id));
      gate.release.countDown();
      deletion.get(10, TimeUnit.SECONDS);
      assertEquals(!covered, Files.exists(path));
      assertFalse(handle.isOpen());
      assertNull(files.get(id));
    } finally {
      gate.release.countDown();
      pass.get(10, TimeUnit.SECONDS);
      Mockito.doCallRealMethod().when(wowCache).submitDeletionBarrier();
    }
  }

  @Test
  public void hiddenCloseFailureDoesNotSkipLiveFileDeletion() throws Exception {
    final long hiddenId = hideMaterializedFile();
    final var hiddenPath = deferredDropPath(hiddenId);
    final var hiddenHandle = spyAsyncHandle(hiddenId);
    final long liveId = preparePendingPage(9481, null);
    flushWithSelector(liveId, 1);
    final var liveHandle = files.get(liveId);
    final var livePath = pendingPath(liveId);
    assertTrue(liveHandle.isOpen());
    assertTrue(Files.exists(livePath));

    final var failure = failStorageDeleteClose(hiddenHandle);
    try {
      assertSame(failure, assertThrows(StorageException.class, () -> reclaim(wowCache).delete()));
      assertFalse("The live handle must close even when hidden close fails", liveHandle.isOpen());
      assertNull(files.get(liveId));
      assertFalse(Files.exists(livePath));
      assertHiddenDrop(hiddenId);
      assertSame(hiddenHandle, files.get(hiddenId));
      assertTrue(hiddenHandle.isOpen());
      assertTrue(Files.exists(hiddenPath));
    } finally {
      Mockito.doCallRealMethod().when(hiddenHandle).close();
    }
  }

  @Test
  public void firstHiddenCloseFailureDoesNotSkipTheNextHiddenHandle() throws Exception {
    hideMaterializedFile();
    final long otherId = preparePendingPage(9481, null);
    flushWithSelector(otherId, 1);
    reclaim(wowCache).deleteFile(otherId, DROP_END);

    // The hidden ids are not ordered by file number. Fail the first one the cleanup will visit.
    final var ids = wowCache.logicalFiles().hiddenIds().iterator();
    final long firstId = wowCache.externalFileId(ids.next());
    final long secondId = wowCache.externalFileId(ids.next());
    final var firstHandle = spyAsyncHandle(firstId);
    final var secondHandle = files.get(secondId);
    assertTrue(secondHandle.isOpen());

    final var failure = failStorageDeleteClose(firstHandle);
    final var logFailure = new IOException("Double-write log close failed");
    final var dwl = mock(DoubleWriteLog.class);
    Mockito.doThrow(logFailure).doNothing().when(dwl).close();
    setCacheField("doubleWriteLog", dwl);
    try {
      assertSame(failure, assertThrows(StorageException.class, () -> reclaim(wowCache).delete()));
      assertArrayEquals(new Throwable[] {logFailure}, failure.getSuppressed());
      assertFalse(secondHandle.isOpen());
      assertNull(files.get(secondId));
      assertTrue(Files.exists(deferredDropPath(secondId)));
      assertHiddenDrop(secondId);
      assertSame(firstHandle, files.get(firstId));
      assertTrue(firstHandle.isOpen());
    } finally {
      Mockito.doCallRealMethod().when(firstHandle).close();
    }
  }

  @Test
  public void storageDeleteReturnsReleasedHiddenIdsBeforeDeletedLiveIds() throws Exception {
    final long hiddenId = hideMaterializedFile();
    final long liveId = preparePendingPage(9481, null);
    flushWithSelector(liveId, 1);

    assertArrayEquals(new long[] {hiddenId, liveId}, reclaim(wowCache).delete());
    wowCache = null;
  }

  private StorageException failStorageDeleteClose(AsyncFile handle) {
    final var failure = new StorageException(storageName, "Hidden close failed");
    failure.initCause(new IOException("File force failed"));
    Mockito.doThrow(failure).when(handle).close();
    return failure;
  }

  @Test
  public void closeUnlinksCoveredFileWithoutChangingAnotherStoragesHandleOrBytes()
      throws Exception {
    assertHiddenHandleCleanup(false, true);
  }

  @Test
  public void closeSynchronizesAndUnregistersUncoveredHiddenHandleWithoutUnlinking()
      throws Exception {
    assertHiddenHandleCleanup(false, false);
  }

  @Test
  public void storageDeleteUnregistersOnlyItsHiddenHandleBeforePathSweep() throws Exception {
    assertHiddenHandleCleanup(true, false);
  }

  private void assertHiddenHandleCleanup(boolean delete, boolean covered) throws Exception {
    final long id = preparePendingPage(9454, null);
    final var path = pendingPath(id);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(41L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    setCacheField("callFsync", true);
    flushWithSelector(id, 1);
    final var handle = spyAsyncHandle(id);
    reclaim(wowCache).deleteFile(id, DROP_END);

    if (covered) {
      walThatCoversDropOnForce(path);
    } else {
      deferredDeleteWal(null);
    }
    final var otherPathRoot = Files.createDirectory(storagePath.resolve("other"));
    final var other = newCache(otherPathRoot, 2);
    other.setStorageFormat(StorageFormat.LAYOUT_31);
    other.loadRegisteredFiles();
    other.pauseBackgroundFlush();
    try {
      final long otherId = other.addFile(PageFileNames.layout28(
          PageFileIdentity.decode(wowCache.internalFileId(id))),
          other.externalFileId(
              wowCache.internalFileId(id)));
      final var otherPage = other.loadOrAdd(otherId, 0, false);
      try {
        other.store(otherId, 0, otherPage);
      } finally {
        otherPage.decrementReadersReferrer();
      }
      other.flush(otherId);
      final var otherPath = other.getRootDirectory().resolve(other.nativeFileNameById(otherId));
      final var otherHandle = files.get(otherId);
      final var otherBytes = Files.readAllBytes(otherPath);
      final int openBefore = files.openFilesCount();
      assertTrue(handle.isOpen());
      if (delete) {
        assertArrayEquals(new long[] {id}, reclaim(wowCache).delete());
      } else {
        assertRetainedSegments(Set.of(41L));
        assertArrayEquals(covered ? new long[0] : new long[] {id}, reclaim(wowCache).close());
        if (!covered) {
          Mockito.verify(handle).synch();
        }
        assertRetainedSegments(Set.of());
      }
      wowCache = null;
      assertFalse(handle.isOpen());
      assertNull(files.get(id));
      assertEquals(!covered, Files.exists(path));
      Mockito.verify(handle, Mockito.never()).delete();
      assertSame(otherHandle, files.get(otherId));
      assertTrue(otherHandle.isOpen());
      assertArrayEquals(otherBytes, Files.readAllBytes(otherPath));
      assertEquals(openBefore - 1, files.openFilesCount());
      other.flush(otherId);
    } finally {
      reclaim(other).delete();
    }
  }

  @Test
  public void stoppedCloseIgnoresLatePeriodicTaskWhileOtherStorageUnlinks() throws Exception {
    assertLateFlushAfterStop(false, false);
  }

  @Test
  public void stoppedDeleteIgnoresLatePeriodicTaskWhileOtherStorageUnlinks() throws Exception {
    assertLateFlushAfterStop(true, false);
  }

  @Test
  public void stoppedCloseIgnoresLateSelectedFlushWhileOtherStorageUnlinks() throws Exception {
    assertLateFlushAfterStop(false, true);
  }

  @Test
  public void stoppedDeleteIgnoresLateSelectedFlushWhileOtherStorageUnlinks() throws Exception {
    assertLateFlushAfterStop(true, true);
  }

  private void assertLateFlushAfterStop(boolean delete, boolean explicit) throws Exception {
    final long id = hideMaterializedFile();
    final var path = deferredDropPath(id);
    final var before = Files.readAllBytes(path);
    final var table = Mockito.spy(wowCache.logicalFiles());
    setCacheField("logicalFiles", table);
    final var wal = deferredDeleteWal(null);
    final var stopped = wowCache;
    final var lateCycle = new PeriodicFlushTask(stopped);
    final var otherPathRoot = Files.createDirectory(storagePath.resolve("active"));
    final var active = newCache(otherPathRoot, 2);
    active.setStorageFormat(StorageFormat.LAYOUT_31);
    active.loadRegisteredFiles();
    active.pauseBackgroundFlush();
    final var other = Mockito.spy(active);
    try {
      final var identity = PageFileIdentity.decode(stopped.internalFileId(id));
      final long otherId = other.addFile(PageFileNames.layout28(identity),
          other.externalFileId(identity.internalId()));
      final var page = other.loadOrAdd(otherId, 0, false);
      try {
        other.store(otherId, 0, page);
      } finally {
        page.decrementReadersReferrer();
      }
      other.flush(otherId);
      final var otherPath = otherPathRoot.resolve(PageFileNames.layout28DiskName(identity));
      assertTrue(Files.size(otherPath) > 0);
      reclaim(other).deleteFile(otherId, DROP_END);

      if (explicit && !delete) {
        // Close clears the selected row before returning. Submit while it still exists,
        // after the writer barrier and just before the caller clears the table.
        Mockito.doAnswer(call -> {
          Mockito.clearInvocations(table);
          Mockito.doReturn(DROP_END).when(wal).getFlushedLsn();
          stopped.flush(id);
          Mockito.verify(table, Mockito.never()).hiddenIds();
          return call.callRealMethod();
        }).when(table).clear();
      }
      assertArrayEquals(new long[] {id},
          delete ? reclaim(stopped).delete() : reclaim(stopped).close());
      wowCache = null;
      assertNull(files.get(id));
      assertArrayEquals(before, Files.readAllBytes(path));
      Mockito.clearInvocations(table);
      Mockito.doReturn(DROP_END).when(wal).getFlushedLsn();
      // Clear the pause flag so only the terminal stop can suppress the late task.
      stopped.resumeBackgroundFlush();

      final var otherWalField = WOWCache.class.getDeclaredField("writeAheadLog");
      otherWalField.setAccessible(true);
      otherWalField.set(other, wal);
      if (explicit) {
        if (delete) {
          stopped.flush(id);
        } else {
          assertNull(table.state(stopped.internalFileId(id)));
          final var rejection = assertThrows(WriteCacheException.class, () -> stopped.flush(id));
          assertTrue(rejection.getCause().getCause() instanceof PageFileFailure);
        }
        other.flush(otherId);
      } else {
        Mockito.doReturn(java.util.concurrent.CompletableFuture.completedFuture(null))
            .when(other).schedulePeriodicFlush(any(), Mockito.anyLong());
        Mockito.doReturn(java.util.concurrent.CompletableFuture.completedFuture(null))
            .when(other).scheduleResumeFlush();
        other.resumeBackgroundFlush();
        onFlushExecutor(() -> {
          lateCycle.run();
          new PeriodicFlushTask(other).run();
        });
      }

      Mockito.verify(table, Mockito.never()).hiddenIds();
      assertArrayEquals(before, Files.readAllBytes(path));
      assertFalse(Files.exists(otherPath));
      assertNull(files.get(otherId));
      assertTrue(other.logicalFiles().deleted(other.internalFileId(otherId)));
    } finally {
      // The spy owns the active operations. The original instance remains paused.
      other.pauseBackgroundFlush();
      reclaim(other).delete();
    }
  }

  @Test
  public void identityRestoreArchiveValidatesNameAndExpectedId() throws Exception {
    openLayout31Cache();
    wowCache.pauseBackgroundFlush();
    var retained = new PageFileIdentity(PageFileRole.RECORD_DATA, 12008);
    wowCache.resolveRecoveryFile(PageFileNames.layout28(retained),
        wowCache.externalFileId(retained.internalId()), RecoveryFilePermission.RESTORE);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12009);
    var name = PageFileNames.layout28(identity);
    long id = wowCache.addFile(name, wowCache.externalFileId(identity.internalId()));
    var inventory = wowCache.files();
    assertEquals(Long.valueOf(id), inventory.get(name));
    var entries = new java.util.LinkedHashMap<String, Long>();
    entries.put(name, id);
    entries.putAll(inventory);
    var path = pendingPath(id);
    wowCache.logicalFiles().forget(identity.internalId());
    assertTrue(Files.notExists(path));

    var walDirectory = Files.createDirectory(storagePath.resolve("restore-wal"));
    var restoreReachedWal = new AtomicBoolean();
    var storage = mock(DiskStorage.class, call -> {
      switch (call.getMethod().getName()) {
        case "createWalTempDirectory" :
          return walDirectory.toFile();
        case "createWalFromIBUFiles" :
          assertTrue(Files.isRegularFile(path));
          assertEquals(0, Files.size(path));
          restoreReachedWal.set(true);
          return null;
        default :
          return Mockito.RETURNS_DEFAULTS.answer(call);
      }
    });
    setRestoreReaderField(storage, DiskStorage.class, "storagePath",
        storagePath.toAbsolutePath().normalize());
    setRestoreReaderField(storage, AbstractStorage.class, "writeCache", wowCache);
    setRestoreReaderField(storage, AbstractStorage.class, "readCache", mock(ReadCache.class));
    var restore = DiskStorage.class.getDeclaredMethod("restoreFromIncrementalBackup",
        String.class, Locale.class, ContextConfiguration.class, byte[].class, InputStream.class,
        boolean.class);
    restore.setAccessible(true);
    for (int variant = 0; variant < 3; variant++) {
      var bytes = new ByteArrayOutputStream();
      try (var zip = new ZipOutputStream(bytes)) {
        for (var entry : entries.entrySet()) {
          boolean corrupt = entry.getKey().equals(name);
          zip.putNextEntry(new ZipEntry(corrupt && variant == 0 ? "wrong.pcl" : entry.getKey()));
          var idBytes = new byte[Long.BYTES];
          LongSerializer.serializeLiteral(
              entry.getValue() + (corrupt && variant == 1 ? 1 : 0), idBytes, 0);
          zip.write(idBytes);
          zip.closeEntry();
        }
      }
      var input = new ByteArrayInputStream(bytes.toByteArray());
      if (variant < 2) {
        var failure = assertThrows(InvocationTargetException.class,
            () -> restore.invoke(storage, "UTF-8", Locale.US,
                new ContextConfiguration(), null, input, false));
        assertTrue(failure.getCause().toString(),
            failure.getCause() instanceof IllegalArgumentException);
        assertTrue(Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertNull(wowCache.registeredFileId(name));
      } else {
        restore.invoke(storage, "UTF-8", Locale.US, new ContextConfiguration(), null, input, false);
      }
    }
    // An ID-only entry must leave a physical target for page redo, not just a registration.
    assertTrue(restoreReachedWal.get());
    assertTrue(Files.isRegularFile(path));
    assertEquals(0, Files.size(path));
    assertEquals(0, wowCache.getFilledUpTo(id));
  }

  private static void setRestoreReaderField(DiskStorage storage, Class<?> owner, String name,
      Object value) throws Exception {
    var field = owner.getDeclaredField(name);
    field.setAccessible(true);
    field.set(storage, value);
  }

  @Test
  public void inPlaceRestorePreflightForcesWalAndUnlinksOnlyCoveredDrops() throws Exception {
    var id = hideMaterializedFile();
    var path = deferredDropPath(id);
    var bytes = Files.readAllBytes(path);
    var wal = deferredDeleteWal(null);
    try {
      var failure = assertThrows(IOException.class, wowCache::prepareForInPlaceRestore);
      assertTrue(failure.getMessage().contains("drop is still hidden"));
      assertHiddenDrop(id);
      assertArrayEquals(bytes, Files.readAllBytes(path));

      Mockito.doAnswer(call -> {
        assertTrue(Files.exists(path));
        Mockito.doReturn(DROP_END).when(wal).getFlushedLsn();
        return null;
      }).when(wal).flush();
      wowCache.prepareForInPlaceRestore();
      verify(wal, times(2)).flush();
      assertFalse(Files.exists(path));
      assertNull(files.get(id));
      assertNull(wowCache.logicalFiles().hidden(wowCache.internalFileId(id)));
    } finally {
      setCacheField("writeAheadLog", writeAheadLog);
    }
  }

  private long hideMaterializedFile() throws Exception {
    final long id = preparePendingPage(9480, null);
    flushWithSelector(id, 1);
    reclaim(wowCache).deleteFile(id, DROP_END);
    assertHiddenDrop(id);
    return id;
  }

  private Path deferredDropPath(long id) {
    return storagePath.resolve(
        PageFileNames.layout28DiskName(PageFileIdentity.decode(wowCache.internalFileId(id))));
  }

  private CASDiskWriteAheadLog deferredDeleteWal(LogSequenceNumber flushed) throws Exception {
    final var wal = Mockito.spy(writeAheadLog);
    Mockito.doReturn(flushed).when(wal).getFlushedLsn();
    setCacheField("writeAheadLog", wal);
    return wal;
  }

  private CASDiskWriteAheadLog walThatCoversDropOnForce(Path path) throws Exception {
    final var position = new AtomicReference<>(new LogSequenceNumber(9, 9));
    final var wal = deferredDeleteWal(position.get());
    Mockito.doAnswer(call -> position.get()).when(wal).getFlushedLsn();
    Mockito.doAnswer(call -> {
      assertTrue(Files.exists(path));
      call.callRealMethod();
      position.set(DROP_END);
      return null;
    }).when(wal).flush();
    return wal;
  }

  private void assertHiddenDrop(long id) {
    assertEquals(DROP_END,
        wowCache.logicalFiles().hidden(wowCache.internalFileId(id)).dropEndLsn());
    assertEquals(0, wowCache.getExclusiveWriteCachePagesSize());
  }

  private void assertUnlinkedDrop(long id, Path path, File handle, int openBefore) {
    final var state = wowCache.logicalFiles().state(wowCache.internalFileId(id));
    assertEquals(LogicalPageFileTable.Kind.DELETED, state.kind());
    assertEquals(DROP_END, state.dropEndLsn());
    assertNull(files.get(id));
    assertFalse(handle.isOpen());
    assertEquals(openBefore - 1, files.openFilesCount());
    assertFalse(Files.exists(path));
  }

  // A known state with no matching live lifetime cancels blank work without a failure.
  @Test
  public void obsoleteBlankLifetimesDoNotWrite() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9191);
    final var name = PageFileNames.layout28(identity);
    for (int kind = 0; kind < 4; kind++) {
      wowCache.logicalFiles().register(name, identity.internalId(), false, 4, 0, false);
      final var token = wowCache.lifetimeToken(identity.internalId());
      wowCache.logicalFiles().forget(identity.internalId());
      if (kind == 1) {
        wowCache.logicalFiles().delete(name, identity.internalId());
      } else if (kind == 2) {
        wowCache.logicalFiles().register(name, identity.internalId(), false, 4, 0, false);
      } else if (kind == 3) {
        wowCache.logicalFiles().reserve(name, identity.internalId());
        assertTrue(wowCache.logicalFiles().reserved(identity.internalId()));
      }
      if (kind == 0) {
        onFlushExecutor(() -> {
          final var failure = assertThrows(StorageException.class,
              () -> wowCache.writeValidPageInFile(identity.internalId(), 2, token));
          final var latched = (PageFileFailure) cacheField("flushError");
          assertNotNull(latched);
          assertCause(failure, latched);
        });
        assertCause(assertThrows(WriteCacheException.class, () -> wowCache.flush()),
            (PageFileFailure) cacheField("flushError"));
        setCacheField("flushError", null);
      } else {
        onFlushExecutor(() -> wowCache.writeValidPageInFile(identity.internalId(), 2, token));
        assertNull(cacheField("flushError"));
      }
      final long id = wowCache.externalFileId(identity.internalId());
      assertNull(files.get(id));
      assertFalse(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity))));
    }
    wowCache.logicalFiles().forget(identity.internalId());
    wowCache.flush();
  }

  @Test
  public void obsoleteBlankTaskDoesNotTouchHiddenHandle() throws Exception {
    final long id = preparePendingPage(9469, null);
    final int internal = wowCache.internalFileId(id);
    flushWithSelector(id, 1);
    final var handle = spyAsyncHandle(id);
    final var blank = new EnsurePageIsValidInFileTask(internal, 3, wowCache);
    final var path = pendingPath(id);
    final byte[] before = Files.readAllBytes(path);
    reclaim(wowCache).deleteFile(id, DROP_END);
    Mockito.clearInvocations(handle);

    onFlushExecutor(blank::run);

    assertNull(cacheField("flushError"));
    Mockito.verifyNoInteractions(handle);
    assertArrayEquals(before, Files.readAllBytes(path));
    assertSame(handle, files.get(id));
  }

  @Test
  public void finalizedAbsentDropRejectsPageAdmissionAndReads() throws Exception {
    final long id = preparePendingPage(9454, null);
    final var path = pendingPath(id);
    final int internal = wowCache.internalFileId(id);
    final var page = wowCache.load(id, 2, new ModifiableBoolean(), false);
    try {
      wowCache.deleteFile(id, DROP_END);
      assertTrue(wowCache.logicalFiles().deleted(internal));
      assertNull(wowCache.logicalFiles().hidden(internal));
      assertThrows(StorageException.class, () -> wowCache.store(id, 2, page));
      assertNull(wowCache.load(id, 2, new ModifiableBoolean(), false));
      assertNull(wowCache.loadIfPresent(id, 2, false));
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(id, 2, false));
      assertFalse(Files.exists(path));
    } finally {
      page.decrementReadersReferrer();
    }
  }

  /** Applies each annotated body deadline where JUnit applies it, inside setup and teardown. */
  public static final class FixtureRunner extends BlockJUnit4ClassRunner {

    private final SharedFixtureGuard guard;

    public FixtureRunner(Class<?> type) throws InitializationError {
      this(type, sharedFixture);
    }

    private FixtureRunner(Class<?> type, SharedFixtureGuard guard) throws InitializationError {
      super(type);
      this.guard = guard;
    }

    @Override
    @SuppressWarnings("deprecation")
    protected Statement withPotentialTimeout(FrameworkMethod method, Object test, Statement body) {
      final long millis = method.getAnnotation(Test.class).timeout();
      return millis <= 0 ? body : guard.deadline(body, millis, TimeUnit.MILLISECONDS);
    }
  }

  /**
   * Same-JVM ownership of the shared path and buffer pool. A reported deadline, a user whose
   * exit is not confirmed, or an unverified teardown abandons the fixture until the JVM exits.
   */
  private static final class SharedFixtureGuard {

    private enum Use {
      IDLE, OWNED, ABANDONED
    }

    // One atomic value orders a reported deadline against the start of every reclamation.
    private final AtomicReference<Use> use = new AtomicReference<>(Use.IDLE);
    // One flag per submitted task that is still inside its work. A waiter that gives up sets it.
    private final Set<AtomicBoolean> delegates = ConcurrentHashMap.newKeySet();

    Statement classScope(Statement base) {
      return statement(() -> {
        assertSame("Previous test still owns the shared cache fixture", Use.IDLE, use.get());
        base.evaluate();
      });
    }

    Statement lifecycle(Statement base, BooleanSupplier reclaimed) {
      return statement(() -> {
        // Reserve on the runner thread, before any worker starts.
        assertTrue("Previous test still owns the shared cache fixture",
            use.compareAndSet(Use.IDLE, Use.OWNED));
        try {
          base.evaluate();
        } finally {
          // Only a verified teardown returns the fixture. Any other exit keeps it for good.
          if (!reclaimed.getAsBoolean() || !use.compareAndSet(Use.OWNED, Use.IDLE)) {
            abandon();
          }
        }
      });
    }

    /**
     * Reports a timeout at the boundary and deadline of JUnit's {@code FailOnTimeout}, but never
     * interrupts the worker. The fixture is abandoned before the failure unwinds, so a teardown
     * that follows on the reporting thread does not start.
     */
    Statement deadline(Statement base, long timeout, TimeUnit unit) {
      return statement(() -> {
        final var started = new CountDownLatch(1);
        final var task = new FutureTask<Throwable>(() -> {
          started.countDown();
          try {
            base.evaluate();
            return null;
          } catch (Throwable failure) {
            return failure;
          }
        });
        final var worker = new Thread(task, deadlineWorker(timeout, unit));
        worker.setDaemon(true);
        worker.start();
        final Throwable failure;
        try {
          started.await();
          failure = task.get(timeout, unit);
        } catch (InterruptedException interrupted) {
          // The worker can be anywhere in the fixture.
          abandon();
          throw interrupted;
        } catch (TimeoutException expired) {
          abandon();
          final var timedOut = new TestTimedOutException(timeout, unit);
          timedOut.setStackTrace(worker.getStackTrace());
          throw timedOut;
        }
        if (failure != null) {
          throw failure;
        }
      });
    }

    /** Starts a reclamation of a fixture resource. A reclamation that started may finish. */
    <T> T reclaim(T resource) {
      assertTrue("Unsettled test work may still use the shared cache fixture",
          delegates.stream().noneMatch(AtomicBoolean::get));
      assertSame("Shared cache fixture ownership is not confirmed", Use.OWNED, use.get());
      return resource;
    }

    /** Tells teardown whether it may start. An abandoned fixture keeps every resource. */
    boolean mayTearDown() {
      if (use.get() == Use.OWNED && !delegates.isEmpty()) {
        abandon();
        throw new AssertionError("Delegated test work still owns the shared cache fixture");
      }
      // The deadline or the failed join already reported an abandoned fixture.
      return use.get() == Use.OWNED;
    }

    /** Joins a fixture user. Without a confirmed exit nothing it may use is reclaimed. */
    boolean exited(Thread user, long millis) {
      try {
        user.join(millis);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      final boolean exited = !user.isAlive();
      if (!exited) {
        abandon();
      }
      return exited;
    }

    void abandon() {
      use.set(Use.ABANDONED);
    }

    boolean isAbandoned() {
      return use.get() == Use.ABANDONED;
    }

    /** A cached pool that tracks each submitted task until its work exits. */
    ExecutorService executor() {
      return new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
          new SynchronousQueue<>()) {
        @Override
        protected <T> RunnableFuture<T> newTaskFor(Runnable task, T value) {
          return newTaskFor(Executors.callable(task, value));
        }

        @Override
        protected <T> RunnableFuture<T> newTaskFor(Callable<T> work) {
          final var unsettled = new AtomicBoolean();
          delegates.add(unsettled);
          return new FutureTask<>(() -> {
            try {
              return work.call();
            } finally {
              delegates.remove(unsettled);
            }
          }) {
            @Override
            public T get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
              try {
                return super.get(timeout, unit);
              } catch (InterruptedException | TimeoutException gaveUp) {
                // The waiter stopped waiting without proof that the work stopped.
                unsettled.set(true);
                throw gaveUp;
              }
            }
          };
        }
      };
    }

    /** Clearing the pool frees every frame, so it needs the idle fixture for itself. */
    void clearIfIdle(Runnable clear) {
      if (use.compareAndSet(Use.IDLE, Use.OWNED)) {
        clear.run();
        use.compareAndSet(Use.OWNED, Use.IDLE);
      }
    }
  }

  private static String deadlineWorker(long timeout, TimeUnit unit) {
    return "Time-limited test, reported after " + timeout + " " + unit;
  }

  // Every test-initiated reclamation of a fixture resource in this class starts here.
  private static <T> T reclaim(T resource) {
    return sharedFixture.reclaim(resource);
  }

  private static Statement statement(ThrowingRunnable action) {
    return new Statement() {
      @Override
      public void evaluate() throws Throwable {
        action.run();
      }
    };
  }

  // The marker body budget in milliseconds. The marker lifecycle budget is three times as long.
  private static final long MARKER_DEADLINE = 300;

  /** Latches and markers for one run of {@link MarkerFixture}. No path, cache or native memory. */
  private static final class Markers {

    private final SharedFixtureGuard guard;
    private final String hold;
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final List<String> steps = new CopyOnWriteArrayList<>();
    private final Map<String, Thread> threads = new ConcurrentHashMap<>();
    private AssertionError bodyFailure;
    private IOException cleanupFailure;
    private Thread helper;

    private Markers(SharedFixtureGuard guard, String hold) {
      this.guard = guard;
      this.hold = hold;
    }

    // Records a step and its thread. The held step waits here. An interrupt would end the wait
    // without the finished marker.
    private void step(String name) throws InterruptedException {
      threads.put(name, Thread.currentThread());
      steps.add(name);
      if (name.equals(hold)) {
        held.countDown();
        resume.await();
        steps.add(name + " finished");
      }
    }

    private void body() throws Exception {
      try {
        step("body");
        if (bodyFailure != null) {
          throw bodyFailure;
        }
      } finally {
        // Body-local cleanup, as in the cache tests. It follows the helper join.
        if (helper == null || guard.exited(helper, 1)) {
          guard.reclaim(this).step("bodyCleanup");
        }
      }
    }
  }

  /** A marker-only test class. The real runner and guard give it the real lifecycle phases. */
  public static final class MarkerFixture {

    private static volatile Markers run;
    private volatile boolean reclaimed;

    @Rule(order = Integer.MIN_VALUE)
    public final TestRule lifecycle = (base, description) -> run.guard.lifecycle(
        description.getMethodName().startsWith("lifecycle")
            ? run.guard.deadline(base, 3 * MARKER_DEADLINE, TimeUnit.MILLISECONDS) : base,
        () -> this.reclaimed);

    @Before
    public void setUp() throws Exception {
      run.step("setUp");
      run.guard.reclaim(run).step("setUpCleanup");
    }

    @After
    public void tearDown() throws Exception {
      if (run.guard.mayTearDown()) {
        run.step("tearDown");
        if (run.cleanupFailure != null) {
          throw run.cleanupFailure;
        }
        reclaimed = true;
      }
    }

    @Test
    public void untimed() throws Exception {
      run.body();
    }

    @Test(timeout = MARKER_DEADLINE)
    public void body() throws Exception {
      run.body();
    }

    @Test
    public void lifecycle() throws Exception {
      run.body();
    }

    @Test(timeout = MARKER_DEADLINE)
    public void lifecycleAndBody() throws Exception {
      run.body();
    }
  }

  // Runs one marker method through the real runner and returns what JUnit reported for it.
  private static List<Throwable> runMarker(String method, Markers markers) throws Exception {
    MarkerFixture.run = markers;
    final var result = new JUnitCore().run(
        Request.runner(new FixtureRunner(MarkerFixture.class, markers.guard))
            .filterWith(Description.createTestDescription(MarkerFixture.class, method)));
    assertEquals(1, result.getRunCount());
    return result.getFailures().stream().map(Failure::getException).toList();
  }

  // Holds one step of a marker method and checks what JUnit reports while the worker is still
  // alive. Then lets the worker finish and checks that its exit reopened nothing.
  private static Markers assertReportedDeadline(String method, String hold, long millis,
      List<String> stepsAtReport) throws Exception {
    final var markers = new Markers(new SharedFixtureGuard(), hold);
    try {
      final var failures = runMarker(method, markers);
      assertEquals(1, failures.size());
      final var timeout = (TestTimedOutException) failures.get(0);
      assertEquals(millis, timeout.getTimeout());
      assertEquals(TimeUnit.MILLISECONDS, timeout.getTimeUnit());
      final var worker = markers.threads.get(hold);
      assertTrue("The reported deadline must leave the worker running", worker.isAlive());
      assertFalse("The reported deadline must not interrupt the worker", worker.isInterrupted());
      assertEquals(stepsAtReport, markers.steps);
      assertAbandoned(markers.guard);
    } finally {
      markers.resume.countDown();
    }
    joinReader(markers.threads.get(hold), 5_000);
    // The held step finished without an interrupt, and the late worker started nothing new.
    final var stepsAfterExit = new ArrayList<>(stepsAtReport);
    stepsAfterExit.add(hold + " finished");
    assertEquals(stepsAfterExit, markers.steps);
    assertAbandoned(markers.guard);
    return markers;
  }

  // Later methods, a later class run, new reclamation and the pool clear must all be refused.
  private static void assertAbandoned(SharedFixtureGuard guard) {
    final var touched = new AtomicBoolean();
    final var next = statement(() -> touched.set(true));
    assertEquals("Previous test still owns the shared cache fixture",
        assertThrows(AssertionError.class, guard.lifecycle(next, () -> true)::evaluate)
            .getMessage());
    assertThrows(AssertionError.class, guard.classScope(next)::evaluate);
    assertThrows(AssertionError.class, () -> guard.reclaim(touched));
    assertFalse(guard.mayTearDown());
    guard.clearIfIdle(() -> touched.set(true));
    assertFalse("An abandoned fixture must stay untouched", touched.get());
  }

  // The deadline wins. JUnit reports each budget at its own phase while the uninterrupted worker
  // is still held. The late worker then starts no cleanup, and its exit reopens nothing.
  @Test
  public void reportedDeadlineBarsReclamationAndReuseEvenAfterLateExit() throws Exception {
    final var runner = Thread.currentThread();
    final var started = List.of("setUp", "setUpCleanup", "body");
    // Annotation only: setup stays on the runner and teardown is refused there.
    var run = assertReportedDeadline("body", "body", MARKER_DEADLINE, started);
    assertSame(runner, run.threads.get("setUp"));
    assertNotSame(runner, run.threads.get("body"));
    // Lifecycle only: one worker runs setup and the body. Its own teardown is refused later.
    run = assertReportedDeadline("lifecycle", "body", 3 * MARKER_DEADLINE, started);
    assertNotSame(runner, run.threads.get("setUp"));
    assertSame(run.threads.get("setUp"), run.threads.get("body"));
    // Both: the body budget expires first, inside the lifecycle worker.
    run = assertReportedDeadline("lifecycleAndBody", "body", MARKER_DEADLINE, started);
    assertNotSame(runner, run.threads.get("setUp"));
    assertNotSame(run.threads.get("setUp"), run.threads.get("body"));
    // Both: a stall outside the body gets the lifecycle budget. Setup cleanup is refused later.
    assertReportedDeadline("lifecycleAndBody", "setUp", 3 * MARKER_DEADLINE, List.of("setUp"));
  }

  // Cleanup wins. A reclamation that started before the deadline finishes without an interrupt,
  // in the body and in teardown. Its completion does not return the fixture.
  @Test
  public void reportedDeadlineLetsStartedCleanupFinishWithoutReopeningTheFixture()
      throws Exception {
    assertReportedDeadline("body", "bodyCleanup", MARKER_DEADLINE,
        List.of("setUp", "setUpCleanup", "body", "bodyCleanup"));
    assertReportedDeadline("lifecycle", "tearDown", 3 * MARKER_DEADLINE,
        List.of("setUp", "setUpCleanup", "body", "bodyCleanup", "tearDown"));
  }

  // Without an expired deadline or an unconfirmed user, every method form runs all phases and a
  // verified teardown returns the fixture, also after an ordinary assertion failure.
  @Test
  public void verifiedTeardownReturnsTheFixtureAfterSuccessOrOrdinaryFailure() throws Exception {
    final var guard = new SharedFixtureGuard();
    final var all = List.of("setUp", "setUpCleanup", "body", "bodyCleanup", "tearDown");
    for (final var method : List.of("untimed", "body", "lifecycle", "lifecycleAndBody")) {
      final var failing = new Markers(guard, null);
      failing.bodyFailure = new AssertionError("body failed");
      assertEquals(List.of(failing.bodyFailure), runMarker(method, failing));
      assertEquals(all, failing.steps);
      final var passing = new Markers(guard, null);
      assertEquals(List.of(), runMarker(method, passing));
      assertEquals(all, passing.steps);
      if (method.equals("untimed")) {
        assertEquals(Set.of(Thread.currentThread()), Set.copyOf(passing.threads.values()));
      }
    }
    final var cleared = new AtomicBoolean();
    guard.clearIfIdle(() -> cleared.set(true));
    assertTrue("An idle fixture must allow the pool clear", cleared.get());
  }

  // An ordinary failing method whose helper outlives its join reclaims nothing, in its body or
  // in teardown, and keeps its own failure. The helper's later exit does not reopen the fixture.
  @Test
  public void failedOrInterruptedReaderJoinBlocksFixtureReuseAndClearing() throws Throwable {
    final var allowExit = new CompletableFuture<Void>();
    final var reader = Thread.ofPlatform().daemon().start(allowExit::join);
    final var markers = new Markers(new SharedFixtureGuard(), null);
    final var interrupted = new SharedFixtureGuard();
    try {
      markers.helper = reader;
      markers.bodyFailure = new AssertionError("body failed");
      assertEquals(List.of(markers.bodyFailure), runMarker("untimed", markers));
      assertEquals(List.of("setUp", "setUpCleanup", "body"), markers.steps);
      assertAbandoned(markers.guard);
      // An interrupted join proves no more than an expired one.
      Thread.currentThread().interrupt();
      assertFalse(interrupted.exited(reader, 5_000));
      assertTrue("The join must keep the interrupt", Thread.interrupted());
      assertAbandoned(interrupted);
    } finally {
      Thread.interrupted();
      allowExit.complete(null);
      joinReader(reader, 5_000);
    }
    assertAbandoned(markers.guard);
    assertAbandoned(interrupted);
    // A confirmed exit keeps the fixture usable.
    final var confirmed = new SharedFixtureGuard();
    assertTrue(confirmed.exited(reader, 1));
    confirmed.lifecycle(statement(() -> assertSame(reader, confirmed.reclaim(reader))),
        () -> true).evaluate();
  }

  // A teardown that fails is not a verified cleanup. JUnit keeps the body failure first, and
  // the fixture is not returned. The same holds for a fixture executor that does not stop.
  @Test
  public void unverifiedTeardownKeepsTheBodyFailureFirstAndBarsReuse() throws Exception {
    final var markers = new Markers(new SharedFixtureGuard(), null);
    markers.bodyFailure = new AssertionError("body failed");
    markers.cleanupFailure = new IOException("unlink failed");
    assertEquals(List.of(markers.bodyFailure, markers.cleanupFailure),
        runMarker("untimed", markers));
    assertEquals(List.of("setUp", "setUpCleanup", "body", "bodyCleanup", "tearDown"),
        markers.steps);
    assertAbandoned(markers.guard);

    final var executor = mock(ExecutorService.class);
    when(executor.awaitTermination(SHUTDOWN_TIMEOUT, TimeUnit.MILLISECONDS))
        .thenReturn(false).thenThrow(new InterruptedException("wait interrupted"));
    try {
      for (final boolean interruptedWait : new boolean[] {false, true}) {
        assertEquals("Fixture executor did not terminate",
            assertThrows(AssertionError.class, () -> stop(executor)).getMessage());
        assertEquals(interruptedWait, Thread.interrupted());
      }
    } finally {
      Thread.interrupted();
    }
  }

  // An interrupted controller cannot tell where its worker is. The worker that continues setup
  // later finds the fixture abandoned and reclaims nothing.
  @Test
  public void interruptedControllerAbandonsTheFixtureBeforeTheLateWorkerReclaims()
      throws Exception {
    final var markers = new Markers(new SharedFixtureGuard(), "setUp");
    final var runner = Thread.currentThread();
    final var interrupter = Thread.ofPlatform().daemon().start(new FutureTask<Void>(() -> {
      markers.held.await();
      runner.interrupt();
      return null;
    }));
    try {
      final var failures = runMarker("lifecycle", markers);
      assertEquals(1, failures.size());
      assertTrue(failures.get(0) instanceof InterruptedException);
      assertTrue(markers.threads.get("setUp").isAlive());
      assertEquals(List.of("setUp"), markers.steps);
      assertAbandoned(markers.guard);
    } finally {
      Thread.interrupted();
      markers.resume.countDown();
      joinReader(interrupter, 5_000);
    }
    joinReader(markers.threads.get("setUp"), 5_000);
    assertEquals(List.of("setUp", "setUp finished"), markers.steps);
    assertAbandoned(markers.guard);
  }

  // Submitted work that a waiter gave up on blocks body cleanup until that work exits. Work
  // that still runs at teardown abandons the fixture, and its later exit does not reopen it.
  @Test
  public void unsettledOrRunningDelegateBlocksReclamationAndTeardown() throws Throwable {
    final var guard = new SharedFixtureGuard();
    final var executor = guard.executor();
    final var allowFirst = new CountDownLatch(1);
    final var allowSecond = new CountDownLatch(1);
    try {
      guard.lifecycle(statement(() -> {
        final var first = executor.submit(() -> allowFirst.await(1, TimeUnit.MINUTES));
        // Running work alone does not block a reclamation. Tests reclaim beside held callers.
        assertSame(guard, guard.reclaim(guard));
        assertThrows(TimeoutException.class, () -> first.get(1, TimeUnit.MILLISECONDS));
        assertEquals("Unsettled test work may still use the shared cache fixture",
            assertThrows(AssertionError.class, () -> guard.reclaim(guard)).getMessage());
        allowFirst.countDown();
        assertTrue(first.get(5, TimeUnit.SECONDS));
        assertSame(guard, guard.reclaim(guard));
        assertTrue(guard.mayTearDown());

        executor.submit(() -> allowSecond.await(1, TimeUnit.MINUTES));
        assertEquals("Delegated test work still owns the shared cache fixture",
            assertThrows(AssertionError.class, guard::mayTearDown).getMessage());
      }), () -> true).evaluate();
    } finally {
      allowFirst.countDown();
      allowSecond.countDown();
      stop(executor);
    }
    assertAbandoned(guard);
  }

  private static void joinReader(Thread reader, long timeoutMillis) throws InterruptedException {
    reader.join(timeoutMillis);
    assertFalse("Reader did not terminate", reader.isAlive());
  }

  @Test
  public void ordinaryCloseReportsTheSameErrorAndKeepsTheOpenHandle() throws Exception {
    var path = prepareOrdinaryFileForAdoption();
    var before = Files.readAllBytes(path);
    var channel = ordinaryAdoptionChannel(path);
    var failure = new LinkageError("injected channel close failure");
    var caller = Thread.currentThread();
    doAnswer(call -> {
      assertSame(caller, Thread.currentThread());
      throw failure;
    }).when(channel).close();
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(path,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);
      long fileId = wowCache.loadFile(AUX);
      var handle = files.get(fileId);
      var openCount = files.openFilesCount();
      try {
        assertSame(failure, assertThrows(LinkageError.class, () -> wowCache.close(fileId, true)));
        assertSame(handle, files.get(fileId));
        assertTrue(handle.isOpen());
        assertEquals(openCount, files.openFilesCount());
        assertArrayEquals(before, Files.readAllBytes(path));
      } finally {
        Mockito.doNothing().when(channel).close();
      }
    }
  }

  @Test
  public void ordinaryNamedAdoptionLeavesTheHandleOpenAndUnownedOnFailureBeforeInsertion()
      throws Exception {
    verifyOrdinaryNamedAdoptionFailure(false);
  }

  @Test
  public void ordinaryNamedAdoptionLeavesTheHandleOpenAndOwnedOnFailureAfterInsertion()
      throws Exception {
    verifyOrdinaryNamedAdoptionFailure(true);
  }

  private void verifyOrdinaryNamedAdoptionFailure(boolean afterInsertion) throws Exception {
    wowCache.close();
    files = Mockito.spy(new ClosableLinkedContainer<Long, File>(1024));
    wowCache = newCache();
    wowCache.loadRegisteredFiles();
    var path = prepareOrdinaryFileForAdoption();
    var before = Files.readAllBytes(path);
    var channel = ordinaryAdoptionChannel(path);
    int internalId = -wowCache.registeredFileId(AUX);
    long fileId = wowCache.externalFileId(internalId);
    int openCount = files.openFilesCount();
    var failure = new IllegalStateException("injected container insertion failure");
    var opened = new AtomicReference<File>();
    doAnswer(call -> {
      opened.set(call.getArgument(1));
      if (afterInsertion) {
        call.callRealMethod();
      }
      throw failure;
    }).when(files).add(eq(fileId), any(File.class));
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(path,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);
      assertSame(failure, assertThrows(IllegalStateException.class, () -> wowCache.loadFile(AUX)));
      var handle = opened.get();
      assertNotNull(handle);
      assertTrue(handle.isOpen());
      if (afterInsertion) {
        assertSame(handle, files.get(fileId));
      } else {
        assertNull(files.get(fileId));
      }
      assertEquals(openCount + (afterInsertion ? 1 : 0), files.openFilesCount());
      assertEquals(Integer.valueOf(-internalId), wowCache.registeredFileId(AUX));
      assertArrayEquals(before, Files.readAllBytes(path));
      verify(channel, times(0)).close();
    } finally {
      // The map does not own either failed registration. Reclaim both handles explicitly.
      files.remove(fileId);
      if (opened.get() != null) {
        opened.get().close();
      }
      Files.deleteIfExists(path);
    }
  }

  @Test
  public void ordinaryShrinkPropagatesTheSameErrorFromPhysicalTruncate() throws Exception {
    verifyOrdinaryTruncateFailure(new LinkageError("injected channel truncate error"));
  }

  @Test
  public void ordinaryShrinkPropagatesTheSameIOExceptionFromPhysicalTruncate() throws Exception {
    verifyOrdinaryTruncateFailure(new IOException("injected channel truncate failure"));
  }

  private void verifyOrdinaryTruncateFailure(Throwable failure) throws Exception {
    var path = prepareOrdinaryFileForAdoption();
    var before = Files.readAllBytes(path);
    wowCache.pauseBackgroundFlush();
    long fileId = wowCache.loadFile(AUX);
    var handle = files.get(fileId);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    var originalChannel = channelField.get(handle);
    var channel = ordinaryAdoptionChannel(path);
    var caller = Thread.currentThread();
    var target = 2L * PAGE_SIZE;
    when(channel.truncate(target)).thenAnswer(call -> {
      assertSame(caller, Thread.currentThread());
      throw failure;
    });
    try {
      storeOrdinaryImage(fileId, 2, 42);
      var tail = readCache.loadForRead(fileId, 2, wowCache, false);
      readCache.releaseFromRead(tail);

      // Model a retained DWL append with a failed data write and no outstanding I/O.
      installOrdinaryRetentionProbe();
      var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(handle));
      Mockito.doThrow(new IOException("injected write failure")).when(wrapper)
          .write(Mockito.anyList());
      files.remove(fileId);
      try {
        files.add(fileId, wrapper);
        assertThrows(WriteCacheException.class, () -> wowCache.flush(fileId));
      } finally {
        files.remove(fileId);
        files.add(fileId, handle);
      }
      var retained = (PageRetentionState) cacheField("pageRetentionState");
      assertTrue(retained.hasRetainedContents(fileId));

      channelField.set(handle, channel);
      assertEquals(3L * PAGE_SIZE, handle.getFileSize());
      assertSame(failure, assertThrows(failure.getClass(),
          () -> readCache.shrinkFile(fileId, target, wowCache)));
      assertEquals(target, handle.getFileSize());
      assertArrayEquals(before, Files.readAllBytes(path));
      verify(channel).truncate(target);
      assertTrue(ordinaryCachedPages().isEmpty());
      assertTrue(retained.hasRetainedContents(fileId));
      assertSame(tail, readCache.getCacheEntryOptimistic(fileId, 2));
    } finally {
      channelField.set(handle, originalChannel);
      readCache.clear();
    }
  }

  private Path prepareOrdinaryFileForAdoption() throws IOException {
    var internalId = 123456;
    wowCache.bookFileId(AUX, internalId, false);
    var path = storagePath.resolve("ytdb-p28-collection-42-free-space-map_123456.fsm");
    return Files.write(path, new byte[3 * PAGE_SIZE]);
  }

  private static AsynchronousFileChannel ordinaryAdoptionChannel(Path path) throws IOException {
    var channel = mock(AsynchronousFileChannel.class);
    when(channel.size()).thenReturn(Files.size(path));
    return channel;
  }

  @Test
  public void interruptedOrdinaryPageLoadReturnsBeforeCompletionWithoutReturningFrame()
      throws Exception {
    assertOrdinaryInterruptedRead(false);
  }

  @Test
  public void interruptedOrdinaryVerificationReturnsItsBufferBeforeCompletionOnReopenedFile()
      throws Exception {
    assertOrdinaryInterruptedRead(true);
  }

  private void assertOrdinaryInterruptedRead(boolean verifyStorage) throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.pauseBackgroundFlush();
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    if (verifyStorage) {
      var fresh = files.get(fileId);
      wowCache.close();
      files = new ClosableLinkedContainer<>(1024);
      wowCache = newCache();
      wowCache.loadRegisteredFiles();
      wowCache.pauseBackgroundFlush();
      assertEquals(fileId, wowCache.fileIdByName(FILE_NAME));
      assertNotSame(fresh, files.get(fileId));
    }
    var handle = files.get(fileId);
    assertEquals(PAGE_SIZE, handle.getUnderlyingFileSize());
    var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    var originalChannel = channelField.get(handle);
    var poolField = WOWCache.class.getDeclaredField("pageFramePool");
    poolField.setAccessible(true);
    var originalPool = poolField.get(wowCache);
    var allocator = new DirectMemoryAllocator();
    var frames = Mockito.spy(new PageFramePool(PAGE_SIZE, allocator, 1));
    var buffers = mock(ByteBufferPool.class, AdditionalAnswers.delegatesTo(bufferPool));
    var channel = mock(AsynchronousFileChannel.class);
    var interruption = new InterruptedException("injected read wait interruption");
    var lateFailure = new IOException("simulated late completion failure");
    // The pending future models completion without submitting any I/O on the native buffer.
    var read = Mockito.spy(new FutureTask<Integer>(() -> {
      throw lateFailure;
    }));
    Mockito.doAnswer(call -> {
      Thread.currentThread().interrupt();
      assertTrue(Thread.interrupted());
      throw interruption;
    }).when(read).get();
    when(channel.read(any(ByteBuffer.class), eq(0L))).thenReturn(read);

    try {
      channelField.set(handle, channel);
      poolField.set(wowCache, frames);
      setCacheField("bufferPool", buffers);
      assertFalse(Thread.currentThread().isInterrupted());
      var failure = assertThrows(ThreadInterruptedException.class, () -> {
        if (verifyStorage) {
          wowCache.checkStoredPages(null);
        } else {
          var loaded = wowCache.loadIfPresent(fileId, 0, false);
          if (loaded != null) {
            loaded.decrementReadersReferrer();
          }
        }
      });
      assertSame(interruption, failure.getCause());
      assertFalse(Thread.currentThread().isInterrupted());
      assertEquals(0, failure.getSuppressed().length);
      assertFalse("The read should still be pending after the caller returns", read.isDone());
      verify(read).get();
      verify(channel).read(any(ByteBuffer.class), eq(0L));
      verify(frames, times(verifyStorage ? 0 : 1))
          .acquire(true, Intention.LOAD_PAGE_FROM_DISK);
      verify(frames, times(0)).release(any(PageFrame.class));
      verify(buffers, times(verifyStorage ? 1 : 0)).release(any());

      read.run();
      assertTrue(read.isDone());
      var completion = assertThrows(ExecutionException.class, () -> read.get(0, TimeUnit.SECONDS));
      assertSame(lateFailure, completion.getCause());
    } finally {
      Thread.interrupted();
      read.run();
      channelField.set(reclaim(handle), originalChannel);
      poolField.set(wowCache, originalPool);
      setCacheField("bufferPool", bufferPool);
      // This fixture owns the acquired frame on the failed fresh load.
      reclaim(frames).clear();
      allocator.checkMemoryLeaks();
    }
  }

  @Test
  public void ordinaryCommitDropStillUnlinksImmediately() throws Exception {
    wowCache.pauseBackgroundFlush();
    final long id = wowCache.addFile(AUX, 123456);
    final var path = storagePath.resolve(wowCache.nativeFileNameById(id));
    final var handle = files.get(id);
    assertTrue(Files.exists(path));
    reclaim(wowCache).deleteFile(id, DROP_END);
    assertFalse(Files.exists(path));
    assertFalse(handle.isOpen());
    assertNull(files.get(id));
  }

  @Test
  public void ordinaryDropUnlinksImmediatelyAndPublishesNegativeRegistration() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(AUX, 123456);
    var path = storagePath.resolve(wowCache.nativeFileNameById(id));
    var handle = files.get(id);
    assertTrue(Files.exists(path));

    wowCache.deleteFile(id);

    assertFalse(Files.exists(path));
    assertFalse(handle.isOpen());
    assertNull(files.get(id));
    assertEquals(Integer.valueOf(-wowCache.internalFileId(id)), wowCache.registeredFileId(AUX));
  }

  @Test
  public void ordinaryDeleteReturnsOnInterruptionBeforeTheQueuedUnlinkFinishes() throws Exception {
    wowCache.pauseBackgroundFlush();
    var commitThread = commitExecutorThread();
    var id = wowCache.addFile(AUX, 123456);
    var path = storagePath.resolve(wowCache.nativeFileNameById(id));
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var caller = new AtomicReference<Thread>();
    var cache = Mockito.spy(wowCache);
    doAnswer(call -> {
      assertNotSame(caller.get(), Thread.currentThread());
      assertSame(commitThread, Thread.currentThread());
      entered.countDown();
      assertTrue(resume.await(10, TimeUnit.SECONDS));
      return call.callRealMethod();
    }).when(cache).executeDeleteFile(id);
    // Keep the spy as the fixture owner since Mockito copies mutable cache fields.
    wowCache = cache;
    var deletion = asyncFileExecutor.submit(() -> {
      caller.set(Thread.currentThread());
      var error = assertThrows(ThreadInterruptedException.class, () -> cache.deleteFile(id));
      assertEquals("File data removal was interrupted", error.getMessage());
      assertTrue(error.getCause() instanceof InterruptedException);
      assertNull(error.getCause().getCause());
      assertFalse(Thread.currentThread().isInterrupted());
    });
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      caller.get().interrupt();
      deletion.get(10, TimeUnit.SECONDS);
      assertTrue(Files.exists(path));
      assertTrue(cache.exists(id));
    } finally {
      resume.countDown();
      try {
        deletion.get(10, TimeUnit.SECONDS);
      } finally {
        try {
          awaitOrdinaryFlushExecutor();
        } catch (InterruptedException | ExecutionException | TimeoutException failure) {
          sharedFixture.abandon();
          throw failure;
        }
      }
    }
    assertFalse(Files.exists(path));
    assertFalse(cache.exists(id));
  }

  @Test
  public void ordinaryCloseRunsOnCallerAndKeepsTheClosedRegistration() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    var original = files.remove(id);
    var handle = Mockito.spy(original);
    files.add(id, handle);
    var caller = Thread.currentThread();
    doAnswer(call -> {
      assertSame(caller, Thread.currentThread());
      return call.callRealMethod();
    }).when(handle).close();

    wowCache.close(id, false);

    verify(handle).close();
    assertSame(handle, files.get(id));
    assertFalse(handle.isOpen());
    assertEquals(0, files.openFilesCount());
    assertEquals(id, wowCache.fileIdByName(FILE_NAME));
  }

  @Test
  public void ordinaryDirectRegistrationReusesTheHandleAndHonorsMapDeletion() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(AUX, 123456);
    var path = storagePath.resolve(wowCache.nativeFileNameById(id));
    var handle = files.get(id);
    assertEquals(0L, Files.size(path));
    assertEquals(id, wowCache.loadFile(AUX));
    assertSame(handle, files.get(id));
    assertEquals(1, files.openFilesCount());

    wowCache.deleteFile(id);
    assertThrows(StorageException.class, () -> wowCache.loadFile(AUX));
    assertEquals(AUX, wowCache.restoreFileById(id));
    assertEquals(id, wowCache.loadFile(AUX));
    assertNotSame(handle, files.get(id));
    assertEquals(1, files.openFilesCount());
    assertEquals(0L, Files.size(path));
  }

  @Test
  public void failedOrdinaryOpenSizeCheckClosesTheChannelAndAllowsNamedRetry() throws Exception {
    var path = prepareOrdinaryFileForAdoption();
    var expected = new byte[PAGE_SIZE];
    expected[0] = 42;
    Files.write(path, expected);
    var failure = new IOException("injected channel size failure");
    var channel = mock(AsynchronousFileChannel.class);
    when(channel.size()).thenThrow(failure);
    int internal = -wowCache.registeredFileId(AUX);
    long id = wowCache.externalFileId(internal);
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(path,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);
      assertSame(failure, assertThrows(StorageException.class, () -> wowCache.loadFile(AUX))
          .getCause());
      verify(channel).close();
    }
    assertNull(files.get(id));
    assertEquals(0, files.openFilesCount());
    assertEquals(Integer.valueOf(-internal), wowCache.registeredFileId(AUX));
    assertArrayEquals(expected, Files.readAllBytes(path));

    assertEquals(id, wowCache.loadFile(AUX));
    assertEquals(1, wowCache.getFilledUpTo(id));
    var loaded = wowCache.loadOrAdd(id, 0, false);
    try {
      assertEquals(42, loaded.getBuffer().get(0));
    } finally {
      loaded.decrementReadersReferrer();
    }
  }

  @Test
  public void ordinaryRegisteredLookupDoesNotRemeasureTheOwnedHandle() throws Exception {
    var id = wowCache.addFile(FILE_NAME);
    var handle = Mockito.spy(files.remove(id));
    files.add(id, handle);
    Mockito.doThrow(new IOException("unexpected size measurement")).when(handle)
        .getUnderlyingFileSize();

    assertEquals(id, wowCache.loadFile(FILE_NAME));
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    assertEquals(1, files.openFilesCount());
    verify(handle, times(0)).getUnderlyingFileSize();
  }

  @Test
  public void selectedFlushForcesLiveMaterializedFileWithNoCachedPages() throws Exception {
    openLayout31Cache();
    final long id = prepareAdmittedPage(9459);
    flushWithSelector(id, 1);
    final var handle = spyAsyncHandle(id);
    setCacheField("callFsync", true);
    assertTrue(((Map<?, ?>) cacheField("writeCachePages")).isEmpty());

    wowCache.flush(id);

    Mockito.verify(handle).synch();
  }

  @Test
  public void selectedFlushOfMaterializedFileWithoutPagesFailsWhenHandleIsMissing()
      throws Exception {
    openLayout31Cache();
    final long id = prepareAdmittedPage(9467);
    flushWithSelector(id, 1);
    assertTrue(((Map<?, ?>) cacheField("writeCachePages")).isEmpty());
    assertTrue(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
    final var handle = files.remove(id);
    assertNotNull(handle);
    try {
      for (boolean fsync : new boolean[] {true, false}) {
        setCacheField("callFsync", fsync);
        final var failure = assertThrows(WriteCacheException.class, () -> wowCache.flush(id));
        assertMissingMaterializedHandleFailure(id, failure);
        setCacheField("flushError", null);

        assertMissingMaterializedHandleFailure(id,
            assertThrows(WriteCacheException.class, () -> wowCache.flush()));
        setCacheField("flushError", null);
      }
    } finally {
      files.add(id, handle);
      setCacheField("flushError", null);
    }
  }

  @Test
  public void selectedFlushOfUnknownFileWithNoPagesFailsWithoutLatching() throws Exception {
    openLayout31Cache();
    final long id = prepareAdmittedPage(9461);
    flushWithSelector(id, 1);
    final var handle = spyAsyncHandle(id);
    final int internal = wowCache.internalFileId(id);
    final var identity = PageFileIdentity.decode(internal);
    setCacheField("callFsync", true);
    wowCache.logicalFiles().forget(internal);
    try {
      final var failure = assertThrows(WriteCacheException.class, () -> wowCache.flush(id));
      assertTrue(failure.getCause().getCause() instanceof PageFileFailure);
      assertNull(cacheField("flushError"));
      Mockito.verify(handle, Mockito.never()).synch();
    } finally {
      wowCache.logicalFiles().register(PageFileNames.layout28(identity), internal, false,
          3, 3, true);
    }
  }

  @Test
  public void selectedAndFullOrdinaryFlushForceAnOpenHandleEvenWithoutCachedPages()
      throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    var handle = Mockito.spy(files.remove(id));
    files.add(id, handle);
    setCacheField("callFsync", true);
    assertTrue(ordinaryCachedPages().isEmpty());

    wowCache.flush(id);
    verify(handle).synch();
    wowCache.flush();
    verify(handle, times(2)).synch();
  }

  @Test
  public void emptyOrdinaryFlushSkipsMissingContainerHandleWithoutLatching() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    var handle = files.remove(id);
    try {
      assertNotNull(handle);
      assertTrue(ordinaryCachedPages().isEmpty());
      assertEquals(id, wowCache.fileIdByName(FILE_NAME));
      for (boolean fsync : new boolean[] {true, false}) {
        setCacheField("callFsync", fsync);
        wowCache.flush(id);
        wowCache.flush();
        assertNull(cacheField("flushError"));
      }
    } finally {
      files.add(id, handle);
    }
  }

  @Test
  public void ordinaryShrinkDropsOnlyWriteCacheTailAndFlushWritesThePrefix() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    storeOrdinaryImage(id, 0, 31);
    storeOrdinaryImage(id, 1, 32);
    awaitOrdinaryFlushExecutor();
    assertEquals(2, ordinaryCachedPages().size());

    assertTrue(wowCache.shrinkFile(id, PAGE_SIZE));
    assertEquals(Set.of(new PageKey(wowCache.internalFileId(id), 0)),
        ordinaryCachedPages().keySet());
    assertEquals(PAGE_SIZE, files.get(id).getUnderlyingFileSize());

    wowCache.flush(id);
    assertTrue(ordinaryCachedPages().isEmpty());
    assertOrdinaryImage(id, 0, 31);
  }

  @Test
  public void ordinaryMultiFileFlushDrainsStartedCompletionsAndCanRetry() throws Exception {
    wowCache.pauseBackgroundFlush();
    var first = wowCache.addFile(FILE_NAME);
    var second = wowCache.addFile("other.tst");
    storeOrdinaryImage(first, 0, 101);
    storeOrdinaryImage(second, 0, 202);
    awaitOrdinaryFlushExecutor();
    installOrdinaryRetentionProbe();
    var failure = new IllegalStateException("injected completion failure");
    var started = new AtomicInteger();
    var drained = new AtomicInteger();
    var originals = new TreeMap<Long, File>();
    try {
      for (long id : new long[] {first, second}) {
        var original = files.remove(id);
        originals.put(id, original);
        var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(original));
        doAnswer(call -> {
          // There is no OS I/O in this arm. D must still await both submitted results.
          started.incrementAndGet();
          return (IOResult) () -> {
            assertEquals(2, started.get());
            if (drained.incrementAndGet() == 1) {
              throw failure;
            }
          };
        }).when(wrapper).write(Mockito.anyList());
        files.add(id, wrapper);
      }

      var reported = assertThrows(WriteCacheException.class, () -> wowCache.flush());
      assertSame(failure, reported.getCause().getCause());
      assertEquals(2, drained.get());
      var retained = (PageRetentionState) cacheField("pageRetentionState");
      assertTrue(retained.hasRetainedContents(first));
      assertTrue(retained.hasRetainedContents(second));
      assertOrdinaryImage(first, 0, 101);
      assertOrdinaryImage(second, 0, 202);
      assertNull(cacheField("flushError"));
    } finally {
      for (var entry : originals.entrySet()) {
        files.remove(entry.getKey());
        files.add(entry.getKey(), entry.getValue());
      }
    }
    wowCache.flush();
    assertTrue(ordinaryCachedPages().isEmpty());
    var retained = (PageRetentionState) cacheField("pageRetentionState");
    assertFalse(retained.hasRetainedContents(first));
    assertFalse(retained.hasRetainedContents(second));
    assertOrdinaryImage(first, 0, 101);
    assertOrdinaryImage(second, 0, 202);
  }

  @Test
  public void ordinaryNonDurableWriteFailureKeepsTheImageForRetryWithoutNotifyingListeners()
      throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME, wowCache.bookFileId(FILE_NAME), true);
    storeOrdinaryImage(id, 0, 728);
    awaitOrdinaryFlushExecutor();
    var original = files.remove(id);
    var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(original));
    var observed = new ArrayList<Throwable>();
    BackgroundExceptionListener throwing = error -> {
      throw new IllegalStateException("injected listener failure");
    };
    BackgroundExceptionListener observer = observed::add;
    wowCache.addBackgroundExceptionListener(throwing);
    wowCache.addBackgroundExceptionListener(observer);
    try {
      Mockito.doThrow(new IOException("ordinary write failure")).when(wrapper)
          .write(Mockito.anyList());
      files.add(id, wrapper);

      wowCache.flush(id);
      verify(wrapper).write(Mockito.anyList());
      verify(wrapper, times(0)).create();
      assertTrue(observed.isEmpty());
      assertNull(cacheField("flushError"));
      assertOrdinaryImage(id, 0, 728);
    } finally {
      files.remove(id);
      files.add(id, original);
      wowCache.removeBackgroundExceptionListener(throwing);
      wowCache.removeBackgroundExceptionListener(observer);
    }
    wowCache.flush(id);
    assertNull(cacheField("flushError"));
    assertTrue(ordinaryCachedPages().isEmpty());
    assertOrdinaryImage(id, 0, 728);
  }

  private void installOrdinaryRetentionProbe() throws ReflectiveOperationException, IOException {
    var dwl = Mockito.spy(new DoubleWriteLogNoOP());
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(3L, false, 0));
    setCacheField("doubleWriteLog", dwl);
  }

  private void storeOrdinaryImage(long id, int pageIndex, int value) throws IOException {
    var pointer = wowCache.loadOrAdd(id, pageIndex, false);
    try {
      pointer.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, value);
      wowCache.store(id, pageIndex, pointer);
    } finally {
      pointer.decrementReadersReferrer();
    }
  }

  private void assertOrdinaryImage(long id, int pageIndex, int value) throws IOException {
    var pointer = wowCache.loadIfPresent(id, pageIndex, false);
    assertNotNull(pointer);
    try {
      assertEquals(value, pointer.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
    } finally {
      pointer.decrementReadersReferrer();
    }
  }

  private Map<?, ?> ordinaryCachedPages() throws ReflectiveOperationException {
    return (Map<?, ?>) cacheField("writeCachePages");
  }

  private Object cacheField(String name) throws ReflectiveOperationException {
    var field = WOWCache.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(wowCache);
  }

  private void awaitOrdinaryFlushExecutor()
      throws InterruptedException, ExecutionException, TimeoutException {
    wowCache.submitPauseBarrier().get(10, TimeUnit.SECONDS);
  }

  private enum EmptyFileOrigin {
    NEW, LEFTOVER_WITH_SUPPLIED_ID, LEFTOVER_WITH_BOOKED_ID
  }

  @Test
  public void emptyFileIsForcedOnceBeforeRegistrationAndNotOnCleanReopen() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.NEW, null);
  }

  @Test
  public void failedEmptyFileForcePropagatesWithoutRegisteringFile() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.NEW,
        new IOException("injected data file force failure"));
  }

  @Test
  public void leftoverEmptyFileIsForcedOnceBeforeRegistrationWithSuppliedId() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_SUPPLIED_ID, null);
  }

  @Test
  public void failedLeftoverEmptyFileForceLeavesRegistryUnchangedWithSuppliedId() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_SUPPLIED_ID,
        new IOException("injected data file force failure"));
  }

  @Test
  public void leftoverEmptyFileIsForcedOnceBeforeRegistrationByName() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_BOOKED_ID, null);
  }

  @Test
  public void failedLeftoverEmptyFileForceLeavesRegistryUnchangedWhenAddingByName()
      throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_BOOKED_ID,
        new IOException("injected data file force failure"));
  }

  @Test
  public void leftoverEmptyFileRegistersWithoutForceWhenFsyncIsDisabled() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_SUPPLIED_ID, null, false);
  }

  @Test
  public void adoptedEmptyFileIsForcedOnceAtNextDataFileSyncNotDuringAdoption() throws Exception {
    assertEmptyFileAdoptionForce(true);
  }

  @Test
  public void adoptedEmptyFileIsNotForcedWhenFsyncIsDisabled() throws Exception {
    assertEmptyFileAdoptionForce(false);
  }

  private void assertEmptyFileAdoptionForce(boolean callFsync) throws Exception {
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache(callFsync);
    wowCache.loadRegisteredFiles();

    int internalId = 123456;
    wowCache.bookFileId(AUX, internalId, false);
    var expectedPath = storagePath.resolve("ytdb-p28-collection-42-free-space-map_123456.fsm");
    Files.createFile(expectedPath);
    assertEquals(Integer.valueOf(-internalId), wowCache.registeredFileId(AUX));

    var channel = mock(AsynchronousFileChannel.class);
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(expectedPath,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);

      wowCache.loadFile(AUX);
      assertEquals(Integer.valueOf(internalId), wowCache.registeredFileId(AUX));
      verify(channel, times(0)).force(true);

      wowCache.syncDataFiles();
      verify(channel, times(callFsync ? 1 : 0)).force(true);

      wowCache.close();
      wowCache = null;
    }
    verify(channel, times(callFsync ? 1 : 0)).force(true);
  }

  private void assertEmptyFileCreationForce(EmptyFileOrigin origin, IOException forceFailure)
      throws Exception {
    assertEmptyFileCreationForce(origin, forceFailure, true);
  }

  private void assertEmptyFileCreationForce(
      EmptyFileOrigin origin, IOException forceFailure, boolean callFsync) throws Exception {
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache(callFsync);
    wowCache.loadRegisteredFiles();

    int internalId = 123456;
    boolean addByName = origin == EmptyFileOrigin.LEFTOVER_WITH_BOOKED_ID;
    if (addByName) {
      // Booking lets the name-only add select a known path without publishing a positive entry.
      wowCache.bookFileId(AUX, internalId, false);
    }

    var expectedPath = storagePath.resolve("ytdb-p28-collection-42-free-space-map_123456.fsm");
    if (origin != EmptyFileOrigin.NEW) {
      Files.createFile(expectedPath);
    }

    Integer previousId = addByName ? -internalId : null;
    assertEquals(previousId, wowCache.registeredFileId(AUX));
    var registry = storagePath.resolve("name_id_map_v3.cm");
    var before = Files.readAllBytes(registry);
    var channel = mock(AsynchronousFileChannel.class);
    var dataPath = new AtomicReference<Path>();
    doAnswer(invocation -> {
      assertEquals(0L, Files.size(dataPath.get()));
      assertArrayEquals(before, Files.readAllBytes(registry));
      if (forceFailure != null) {
        throw forceFailure;
      }
      return null;
    }).when(channel).force(true);

    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(any(Path.class),
          eq(Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE)), eq(asyncFileExecutor)))
          .thenAnswer(invocation -> {
            dataPath.set(invocation.getArgument(0));
            return channel;
          });

      if (forceFailure != null) {
        var error = assertThrows(StorageException.class,
            () -> addEmptyFile(addByName, internalId));
        assertSame(forceFailure, error.getCause());
        assertEquals(previousId, wowCache.registeredFileId(AUX));
        assertArrayEquals(before, Files.readAllBytes(registry));
        verify(channel).close();
      } else {
        addEmptyFile(addByName, internalId);
        assertTrue(Files.size(registry) > before.length);
        wowCache.close();
        files = new ClosableLinkedContainer<>(1024);
        wowCache = newCache(callFsync);
        wowCache.loadRegisteredFiles();
        assertEquals(Integer.valueOf(internalId), wowCache.registeredFileId(AUX));
        wowCache.close();
        wowCache = null;
      }
    }
    assertEquals(expectedPath, dataPath.get());
    verify(channel, times(callFsync ? 1 : 0)).force(true);
  }

  private void addEmptyFile(boolean addByName, int internalId) throws IOException {
    if (addByName) {
      wowCache.addFile(AUX);
    } else {
      wowCache.addFile(AUX, internalId);
    }
  }

  /** Negative inventory is a detached snapshot, includes bookings, and never changes live files. */
  @Test
  public void deletionInventorySeparatesLiveFilesAndSurvivesReopen() throws Exception {
    final long deleted = wowCache.addFile(AUX, 123456);
    wowCache.deleteFile(deleted);
    wowCache.bookFileId(OTHER, 123457, false);
    final long live = wowCache.addFile("live.dat", 123458);
    final var snapshot = wowCache.deletedFiles();
    assertEquals(java.util.Set.of(AUX, OTHER), new java.util.HashSet<>(snapshot));
    assertEquals(Map.of("live.dat", live), wowCache.files());
    snapshot.clear();
    assertEquals(2, wowCache.deletedFiles().size());
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache();
    wowCache.loadRegisteredFiles();
    assertEquals(java.util.Set.of(AUX, OTHER),
        new java.util.HashSet<>(wowCache.deletedFiles()));
    assertEquals(Map.of("live.dat", live), wowCache.files());
    assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, deleted, false));
  }

  /** All normal conflicts, including identical live and negative pairs, reject without mutation. */
  @Test
  public void suppliedBookingRejectsLiveAndNegativeConflicts() throws Exception {
    final int supplied = 123456;
    final String name = AUX;
    assertNull(wowCache.registeredFileId(name));
    final long booked = wowCache.bookFileId(name, supplied, false);
    assertEquals(supplied, wowCache.internalFileId(booked));
    assertEquals(Integer.valueOf(-supplied), wowCache.registeredFileId(name));
    assertEquals(-1L, wowCache.fileIdByName(name));
    assertThrows(StorageException.class, () -> wowCache.bookFileId(name, supplied, false));
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(name, supplied + 1, auxiliary));
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(OTHER, booked, auxiliary));
    }
    assertNull(wowCache.registeredFileId(OTHER));
    assertEquals(Integer.valueOf(-supplied), wowCache.registeredFileId(name));
    // Only the explicit live-owner auxiliary permission may reuse this matching negative pair.
    assertEquals(booked, wowCache.bookFileId(name, booked, true));
    wowCache.addFile(name, booked);
    assertEquals(Integer.valueOf(supplied), wowCache.registeredFileId(name));
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class, () -> wowCache.bookFileId(name, booked, auxiliary));
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(name, supplied + 1, auxiliary));
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(OTHER, booked, auxiliary));
    }
    assertThrows(IllegalArgumentException.class, () -> wowCache.bookFileId("invalid", 0, false));
    assertThrows(IllegalArgumentException.class, () -> wowCache.bookFileId("invalid", -1, false));
    assertNull(wowCache.registeredFileId("invalid"));
  }

  /** A legacy NUL-name booking must report its conflict before any disk path is built. */
  @Test
  public void suppliedBookingRejectsLegacyNulNameBeforeProbingDisk() {
    final String name = "bad" + (char) 0 + ".dat";
    final long booked = wowCache.bookFileId(name);
    final int internalId = wowCache.internalFileId(booked);
    final var failure = assertThrows(StorageException.class,
        () -> wowCache.bookFileId(name, booked, false));
    assertEquals(new StorageException(storageName,
        "Conflicting registration or backing file for " + name + " and id " + internalId)
        .getMessage(), failure.getMessage());
    assertEquals(Integer.valueOf(-internalId), wowCache.registeredFileId(name));
  }

  /** Wrong deletion entries stay visible and reject. Only a matching auxiliary may rebuild. */
  @Test
  public void suppliedBookingChecksDeletionEntriesWithoutReactivatingThem() throws Exception {
    final long deleted = wowCache.addFile(AUX, 123456);
    wowCache.deleteFile(deleted);
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(AUX));
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, 123457, auxiliary));
      assertThrows(StorageException.class, () -> wowCache.bookFileId(OTHER, deleted, auxiliary));
    }
    // Strict creation rejects even a matching deletion entry.
    assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, deleted, false));
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(AUX));
    assertEquals(deleted, wowCache.bookFileId(AUX, deleted, true));
    wowCache.addFile(AUX, deleted);
    assertEquals(Integer.valueOf(123456), wowCache.registeredFileId(AUX));
  }

  /** A test double cannot silently replace a supplied id with random name-based allocation. */
  @Test
  public void unsupportedCacheBookingFailsExplicitly() {
    final var cache = mock(com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.class,
        Mockito.CALLS_REAL_METHODS);
    assertThrows(UnsupportedOperationException.class, () -> cache.bookFileId("a", 1, false));
    assertThrows(UnsupportedOperationException.class, () -> cache.registeredFileId("a"));
    assertTrue(cache.deletedFiles().isEmpty());
  }

  /** Rejected booking never truncates an existing file or adopts an unregistered leftover. */
  @Test
  public void suppliedBookingPreservesBackingBytesAndRejectsLeftovers() throws Exception {
    final int supplied = 123456;
    final long live = wowCache.addFile(AUX, supplied);
    final Path backing = storagePath.resolve(wowCache.nativeFileNameById(live));
    final byte[] bytes = {1, 3, 5, 7};
    Files.write(backing, bytes);
    assertThrows(StorageException.class,
        () -> wowCache.bookFileId(AUX, live, true));
    assertArrayEquals(bytes, Files.readAllBytes(backing));
    assertEquals(bytes.length, Files.size(backing));
    final Path orphan = storagePath.resolve("ytdb-p28-collection-43-free-space-map_123457.fsm");
    Files.write(orphan, bytes);
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(OTHER, 123457, auxiliary));
      assertArrayEquals(bytes, Files.readAllBytes(orphan));
      assertEquals(bytes.length, Files.size(orphan));
      assertNull(wowCache.registeredFileId(OTHER));
    }
  }

  /** Reopen the appended registry without close, then rebuild the auxiliary, not a disk alias. */
  @Test
  public void deletionRecordSurvivesRegistryReopenWithoutCleanClose() throws Exception {
    final String logical = AUX;
    final long fileId = wowCache.addFile(logical, 123456);
    final String physical = wowCache.nativeFileNameById(fileId);
    wowCache.deleteFile(fileId);
    final var reader = WOWCache.class.getDeclaredMethod("readNextNameIdEntryV3", FileChannel.class);
    reader.setAccessible(true);
    try (var channel = FileChannel.open(storagePath.resolve("name_id_map_v3.cm"))) {
      NameFileIdEntry last = null;
      NameFileIdEntry entry;
      while ((entry = (NameFileIdEntry) reader.invoke(wowCache, channel)) != null) {
        last = entry;
      }
      assertNotNull(last);
      assertEquals(logical, last.getName());
      assertEquals(physical, last.getFileSystemName());
      assertEquals(-123456, last.getFileId());
    }
    // Use empty maps in a fresh cache. No close or registry compaction occurs first.
    final WOWCache abandoned = wowCache;
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache();
    try {
      wowCache.loadRegisteredFiles();
    } finally {
      // Release the old cache only after the crash-style registry replay.
      abandoned.close();
    }
    assertNull(wowCache.fileNameById(fileId));
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(logical));
    assertNull(wowCache.registeredFileId(physical));
    assertEquals(fileId, wowCache.bookFileId(logical, fileId, true));
    wowCache.addFile(logical, fileId);
    assertEquals(Integer.valueOf(123456), wowCache.registeredFileId(logical));
    assertTrue(Files.exists(storagePath.resolve(physical)));
  }

  /** A matching tombstone cannot authorize reconstruction over leftover backing bytes. */
  @Test
  public void reconstructionRejectsMatchingDeletionWithLeftover() throws Exception {
    final long deleted = wowCache.addFile(AUX, 123456);
    final Path backing = storagePath.resolve(wowCache.nativeFileNameById(deleted));
    wowCache.deleteFile(deleted);
    final byte[] bytes = {9, 8, 7};
    Files.write(backing, bytes);
    assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, deleted, true));
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(AUX));
    assertArrayEquals(bytes, Files.readAllBytes(backing));
    assertEquals(bytes.length, Files.size(backing));
  }

  /** Only strict layout 30 rebuildable roles authorize reconstruction, never primary data. */
  @Test
  public void reconstructionPermissionRequiresRebuildableLogicalRole() {
    for (var role : PageFileRole.values()) {
      final var identity = new PageFileIdentity(role, 99);
      final String logical = PageFileNames.layout28(identity);
      final boolean rebuildable = switch (role) {
        case FREE_SPACE_MAP, DIRTY_PAGE_BIT_SET, CONFIG_FREE_SPACE_MAP,
            CONFIG_DIRTY_PAGE_BIT_SET, HISTOGRAM -> true;
        default -> false;
      };
      if (rebuildable) {
        final long booked = wowCache.bookFileId(logical, identity.internalId(), true);
        assertEquals(identity.internalId(), wowCache.internalFileId(booked));
        assertEquals(booked, wowCache.bookFileId(logical, booked, true));
      } else {
        final var failure = assertThrows(StorageException.class,
            () -> wowCache.bookFileId(logical, identity.internalId(), true));
        assertTrue(failure.getMessage().contains("rebuildable role"));
        assertNull(wowCache.registeredFileId(logical));
      }
    }
    for (String invalid : new String[] {"legacy.fsm",
        "ytdb-p28-collection-099-free-space-map.fsm",
        "ytdb-p28-collection-99-free-space-map_1830586723.fsm"}) {
      assertThrows(StorageException.class, () -> wowCache.bookFileId(invalid, 123456, true));
      assertNull(wowCache.registeredFileId(invalid));
    }
  }

  private static final String AUX = "ytdb-p28-collection-42-free-space-map.fsm";
  private static final String OTHER = "ytdb-p28-collection-43-free-space-map.fsm";

  private static final int PAGE_SIZE = DurablePage.NEXT_FREE_POSITION + 8;
  private static final long PAGES_FLUSH_INTERVAL = 10L;
  private static final int SHUTDOWN_TIMEOUT = 10_000;
  private static final long EXCLUSIVE_WRITE_CACHE_MAX_SIZE = 100L;
  private static final String FILE_NAME = "wowCacheLoadOrAdd.tst";

  private static boolean previousExclusiveFileAccess;
  private static boolean previousFileLock;
  private static Path storagePath;
  private static String storageName;
  private static final ByteBufferPool bufferPool = new ByteBufferPool(PAGE_SIZE);
  private static final SharedFixtureGuard sharedFixture = new SharedFixtureGuard();

  @ClassRule
  public static final TestRule sharedFixtureClass =
      (base, description) -> sharedFixture.classScope(base);

  @Rule(order = Integer.MIN_VALUE)
  public final TestRule sharedFixtureLifecycle = (base, description) -> {
    runnerThread = Thread.currentThread();
    // These deadlines cover setup and teardown as well as the test body.
    var bounded = switch (description.getMethodName()) {
      case "interruptedOrdinaryPageLoadReturnsBeforeCompletionWithoutReturningFrame",
          "interruptedOrdinaryVerificationReturnsItsBufferBeforeCompletionOnReopenedFile",
          "ordinaryDeleteReturnsOnInterruptionBeforeTheQueuedUnlinkFinishes",
          "interruptedPageLoadDrainsReadBeforeReturningTheFrame",
          "interruptedStoredPageCheckDrainsReadBeforeReturningTheBuffer",
          "interruptAtPartialReadCompletionDoesNotSubmitAnotherRead",
          "interruptedStrictPageLoadReportsEndOfFileAsSuppressed",
          "interruptedBlankRetainsNativeBufferUntilCompletion",
          "missingMaterializedRegistrationLatchesAcrossEntryPaths",
          "selectionFailureReleasesCopiesAndRestoresDirtyProtection",
          "selectionFailureForMissingPathReleasesCopiesAndRestoresDirtyProtection",
          "laterExclusiveFailureRetainsTrackerOnlyImageUntilExplicitRetry",
          "ordinaryNonDurableWriteFailureRetriesExpectedBytes",
          "failedBatchWriteKeepsExtentAndChangedImage",
          "batchCompletionPreservesGrowthAndNewerCachedImage",
          "logicalFileFlushRetainsPageBehindCachedBarrier",
          "pendingFixtureShutdownWholeCloseWritesAllPagesBeforeLaterFlush",
          "pendingFixtureShutdownWholeCloseWaitsForPriorPhysicalCreation",
          "pendingFixtureShutdownWholeDeletePrecedesQueuedCreation",
          "pendingFixtureShutdownWholeDeleteRemovesPublishedCreation",
          "pendingFixtureShutdownWholeDeleteRemovesUnpublishedCreation",
          "logicalGrowthRejectsStaleExternalIdWithoutMutatingTheAdmittedFile",
          "hideBeforeQueuedWritesFinalizesAnAbsentFileWithoutForcingWal",
          "redundantDeletesPreserveFinalizedDropAndRejectStalePage",
          "ordinaryCommitDropStillUnlinksImmediately",
          "eagerDeleteOfUnpublishedHandleLetsCloseReportTheReplacement",
          "doubleWriteLogCloseFailureKeepsReplacementRegisteredForRetry",
          "terminalCloseAfterDetachmentFailureReportsReplacement",
          "terminalCloseBeforeDetachmentFailureReclaimsOriginalOnRetry",
          "orderedRegistrationReusesBackgroundPublishedFileFromPendingFixture",
          "orderedRegistrationLeavesAbsentPendingFixtureForLaterBackgroundCreation",
          "orderedRegistrationRefusesForeignPathInPendingFixture",
          "orderedRegistrationRefusesRegisteredHandleWithoutOwnerInPendingFixture",
          "orderedRegistrationPreservesRetainedTailAndCachedPageInOwnedPendingFixture" ->
          sharedFixture.deadline(base, 90, TimeUnit.SECONDS);
      default -> description.getMethodName().startsWith("orderedDelete")
          ? sharedFixture.deadline(base, 90, TimeUnit.SECONDS)
          : base;
    };
    return sharedFixture.lifecycle(bounded, () -> this.fixtureReclaimed);
  };

  private Thread runnerThread;
  private Thread setupThread;
  private volatile boolean fixtureReclaimed;
  private CASDiskWriteAheadLog writeAheadLog;
  private WOWCache wowCache;
  private ClosableLinkedContainer<Long, File> files;
  // The cached-thread-pool the WOWCache uses internally for AsyncFile I/O. Held so the
  // executor can be shut down in tearDown; without an explicit shutdown it would leak
  // non-daemon threads across test methods.
  private ExecutorService asyncFileExecutor;

  @BeforeClass
  public static void beforeClass() {
    previousExclusiveFileAccess =
        GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.getValueAsBoolean();
    previousFileLock = GlobalConfiguration.FILE_LOCK.getValueAsBoolean();
    GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.setValue(false);
    GlobalConfiguration.FILE_LOCK.setValue(false);
    var buildDirectory = System.getProperty("buildDirectory", ".");
    storageName = "WOWCacheLoadOrAddTest";
    storagePath = Paths.get(buildDirectory).resolve(storageName);
  }

  @AfterClass
  public static void afterClass() {
    try {
      sharedFixture.clearIfIdle(bufferPool::clear);
    } finally {
      GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.setValue(previousExclusiveFileAccess);
      GlobalConfiguration.FILE_LOCK.setValue(previousFileLock);
    }
  }

  @Before
  public void setUp() throws Exception {
    reclaim(this).cleanUp();
    setupThread = Thread.currentThread();

    Files.createDirectories(storagePath);
    files = new ClosableLinkedContainer<>(1024);

    writeAheadLog =
        new CASDiskWriteAheadLog(
            storageName,
            storagePath,
            storagePath,
            ContextConfiguration.WAL_DEFAULT_NAME,
            12_000,
            128,
            null,
            null,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            25,
            true,
            Locale.US,
            -1,
            1000,
            false,
            false,
            true,
            10);
    asyncFileExecutor = sharedFixture.executor();
    wowCache = newCache();
    wowCache.loadRegisteredFiles();
  }

  private void openLayout31Cache() throws Exception {
    wowCache.close();
    startLayout31Cache();
  }

  private void startLayout31Cache() throws Exception {
    startLayout31Cache(null);
  }

  private void startLayout31Cache(
      @javax.annotation.Nullable java.util.function.BooleanSupplier requiredForceFailed)
      throws Exception {
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache();
    wowCache.setStorageFormat(StorageFormat.LAYOUT_31, requiredForceFailed);
    wowCache.loadRegisteredFiles();
    wowCache.pauseBackgroundFlush();
  }

  private ScheduledExecutorService flushExecutor() {
    return YouTrackDBEnginesManager.instance().getWowCacheFlushExecutor();
  }

  private Path standaloneIdentityPath(PageFileIdentity identity) {
    return storagePath.resolve(PageFileNames.layout28DiskName(identity));
  }

  @Test
  public void interruptedPageLoadDrainsReadBeforeReturningTheFrame() throws Exception {
    openLayout31Cache();
    assertInterruptedDiskRead(9433, false, true, false, 1);
    assertInterruptedDiskRead(9434, false, false, false, 1);
  }

  @Test
  public void interruptedStoredPageCheckDrainsReadBeforeReturningTheBuffer() throws Exception {
    openLayout31Cache();
    assertInterruptedDiskRead(9435, true, true, false, 1);
    assertInterruptedDiskRead(9436, true, false, false, 1);
  }

  @Test
  public void interruptAtPartialReadCompletionDoesNotSubmitAnotherRead() throws Exception {
    openLayout31Cache();
    assertInterruptedDiskRead(9447, false, false, true, 1);
  }

  @Test
  public void interruptedStrictPageLoadReportsEndOfFileAsSuppressed() throws Exception {
    openLayout31Cache();
    assertInterruptedDiskRead(9448, false, false, false, -1);
  }

  private void assertInterruptedDiskRead(int componentId, boolean verify, boolean readFails,
      boolean interruptAtCompletion, int result) throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, componentId);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.write(standaloneIdentityPath(identity), new byte[PAGE_SIZE]);
    assertTrue(wowCache.admitExpectedFile(identity));
    assertInterruptedRead(id, verify, readFails, interruptAtCompletion, result);
  }

  // Worker names carry the budgets that the runner selected for the current method.
  private void assertDeadlines(String lifecycle, String body) {
    assertEquals(lifecycle, runnerThread == setupThread ? null : setupThread.getName());
    assertEquals(body,
        setupThread == Thread.currentThread() ? null : Thread.currentThread().getName());
  }

  private void assertInterruptedRead(long id, boolean verify, boolean readFails,
      boolean interruptAtCompletion, int result) throws Exception {
    assertDeadlines(deadlineWorker(90, TimeUnit.SECONDS), null);
    final var file = files.get(id);
    assertNotNull(file);
    assertTrue(file.isOpen());
    final var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    final var originalChannel = channelField.get(file);
    final var channel = mock(AsynchronousFileChannel.class);
    final var originalPool = (PageFramePool) cacheField("pageFramePool");
    final var frames = mock(PageFramePool.class, AdditionalAnswers.delegatesTo(originalPool));
    final var buffers = mock(ByteBufferPool.class, AdditionalAnswers.delegatesTo(bufferPool));
    final var readError = new IOException("Disk read failed");
    final var read = Mockito.spy(new FutureTask<>(() -> {
      if (readFails) {
        throw readError;
      }
      // Only model the completion, without touching a buffer that might be released too early.
      return result;
    }));
    final var firstWait = new CountDownLatch(1);
    final var retryWait = new CountDownLatch(1);
    final int expectedWaits = interruptAtCompletion ? 1 : 3;
    final int[] waits = {0};
    final var firstInterruption = new AtomicReference<InterruptedException>();
    Mockito.doAnswer(call -> {
      final int wait = ++waits[0];
      if (wait > expectedWaits) {
        throw new AssertionError("Unexpected wait " + wait + " on the accepted read");
      }
      if (interruptAtCompletion) {
        read.run();
        Thread.currentThread().interrupt();
      } else if (wait == 1) {
        firstWait.countDown();
      } else if (wait == 2) {
        // A second interruption must not make the caller give up on the accepted read.
        Thread.currentThread().interrupt();
      } else {
        retryWait.countDown();
      }
      try {
        return read.get(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        if (wait == 1) {
          firstInterruption.set(e);
        }
        throw e;
      } catch (TimeoutException e) {
        throw new AssertionError("The test did not settle the pending read", e);
      }
    }).when(read).get();
    when(channel.read(any(ByteBuffer.class), eq(0L))).thenReturn(read);
    final var earlyRelease = new AtomicBoolean();
    Mockito.doAnswer(call -> {
      if (!read.isDone()) {
        earlyRelease.set(true);
      }
      originalPool.release(call.getArgument(0));
      return null;
    }).when(frames).release(any());
    Mockito.doAnswer(call -> {
      if (!read.isDone()) {
        earlyRelease.set(true);
      }
      bufferPool.release(call.getArgument(0));
      return null;
    }).when(buffers).release(any());

    final var exited = new CountDownLatch(1);
    final var earlyExit = new AtomicBoolean();
    final var caller = new FutureTask<Void>(() -> {
      final ThreadInterruptedException failure;
      try {
        failure = assertThrows(ThreadInterruptedException.class, () -> {
          if (verify) {
            wowCache.checkStoredPages(null);
          } else {
            releaseIfLoaded(wowCache.loadIfPresent(id, 0, false));
          }
        });
      } finally {
        earlyExit.set(!read.isDone());
        exited.countDown();
      }
      assertTrue("Reader lost its interrupt status", Thread.currentThread().isInterrupted());
      if (interruptAtCompletion) {
        assertNull("The completed wait must not throw", firstInterruption.get());
        assertTrue(failure.getCause() instanceof InterruptedException);
      } else {
        final var first = firstInterruption.get();
        assertNotNull("The first pending wait must throw", first);
        assertSame("The first interruption must remain the cause", first, failure.getCause());
      }
      if (result == -1) {
        assertEquals(1, failure.getSuppressed().length);
        final var eof = failure.getSuppressed()[0];
        assertTrue(eof instanceof EOFException);
        assertEquals(
            "End of file "
                + standaloneIdentityPath(PageFileIdentity.decode(wowCache.internalFileId(id)))
                + " is reached.",
            eof.getMessage());
      } else {
        assertEquals(readFails ? List.of(readError) : List.of(),
            List.of(failure.getSuppressed()));
      }
      return null;
    });

    final var reader = Thread.ofPlatform().daemon().unstarted(caller);
    try {
      channelField.set(file, channel);
      setCacheField("pageFramePool", frames);
      setCacheField("bufferPool", buffers);
      reader.start();
      if (!interruptAtCompletion) {
        awaitReadWait(firstWait, caller);
        reader.interrupt();
        awaitReadWait(retryWait, caller);
        assertFalse("Retry must be on the same pending read", read.isDone());
        assertEquals("Caller already exited", 1L, exited.getCount());
        Mockito.verify(frames, Mockito.never()).release(any());
        Mockito.verify(buffers, Mockito.never()).release(any());
        read.run();
      }
      caller.get(10, TimeUnit.SECONDS);
      assertEquals(0L, exited.getCount());
      assertFalse("Caller exited before settlement", earlyExit.get());
      assertFalse("Buffer was returned before settlement", earlyRelease.get());
      assertEquals(expectedWaits, waits[0]);
      Mockito.verify(channel).read(any(ByteBuffer.class), eq(0L));
      Mockito.verifyNoMoreInteractions(channel);
      Mockito.verify(frames, Mockito.times(verify ? 0 : 1)).release(any());
      Mockito.verify(buffers, Mockito.times(verify ? 1 : 0)).release(any());
    } finally {
      // Unblock and join before restoring hooks or returning a fixture-owned frame.
      read.run();
      assertTrue("Reader did not terminate", sharedFixture.exited(reader, 15_000));
      channelField.set(file, originalChannel);
      setCacheField("pageFramePool", originalPool);
      setCacheField("bufferPool", bufferPool);
    }
  }

  private static void awaitReadWait(CountDownLatch wait, FutureTask<Void> caller)
      throws Exception {
    if (!wait.await(5, TimeUnit.SECONDS)) {
      if (caller.isDone()) {
        caller.get(1, TimeUnit.SECONDS); // Surface an unexpected caller failure.
      }
      throw new AssertionError("Reader did not enter the expected wait on the accepted future");
    }
  }

  @Test
  public void logicalAdmissionPreservesPersistedNonDurableClassificationAndSkipsDirtyMark()
      throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9434);
    final var id = wowCache.externalFileId(identity.internalId());
    wowCache.addFile(PageFileNames.layout28(identity), id, true);
    wowCache.close();
    final var registry = storagePath.resolve("non_durable_files.cm");
    Files.write(registry, new byte[0]);
    startLayout31Cache();
    assertTrue(wowCache.admitExpectedFile(identity));
    assertTrue("Admission dropped the persisted non-durable ID", wowCache.isNonDurable(id));
    final var page = wowCache.loadOrAdd(id, 0, false);
    try {
      wowCache.updateDirtyPagesTable(page, new LogSequenceNumber(7, 19));
      assertNull(wowCache.getMinimalNotFlushedSegment());
    } finally {
      page.decrementReadersReferrer();
    }
    wowCache.close();
    wowCache = null;
    assertTrue(Files.size(registry) > 0);
  }

  @Test
  public void logicalDeleteTaskRemovesBytesAndLiveRow() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9435);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    final var bytes = new byte[PAGE_SIZE];
    bytes[bytes.length - 1] = 42;
    Files.write(path, bytes);
    assertTrue(wowCache.admitExpectedFile(identity));
    assertNotNull(wowCache.logicalFiles().live(identity.internalId()));
    assertArrayEquals(bytes, Files.readAllBytes(path));
    final var removed = flushExecutor().submit(() -> wowCache.executeDeleteFile(id))
        .get(10, TimeUnit.SECONDS);
    assertNotNull(removed);
    assertEquals(path.getFileName().toString(), removed.first());
    assertEquals(PageFileNames.layout28(identity), removed.second());
    assertFalse(Files.exists(path));
    assertNull(files.get(id));
    assertNull(wowCache.logicalFiles().live(identity.internalId()));
    assertTrue(wowCache.logicalFiles().deleted(identity.internalId()));
  }

  // Later batch submission observes only the earlier batch's protection released.
  @Test
  public void successfulExclusiveBatchesReleaseOnlyPublishedRequirements() throws Exception {
    assertExclusiveBatchOutcome(false, false);
  }

  // A direct failure leaves tracker-only work for explicit retry, not oldest-LSN selection.
  @Test
  public void laterExclusiveFailureRetainsTrackerOnlyImageUntilExplicitRetry() throws Exception {
    assertExclusiveBatchOutcome(true, false);
  }

  // Periodic dispatch latches the later failure and preserves the earlier published prefix.
  @Test
  public void periodicLaterExclusiveFailureRetainsImagesAndKnownUnownedCopy() throws Exception {
    assertExclusiveBatchOutcome(true, true);
  }

  private void assertExclusiveBatchOutcome(boolean fail, boolean periodic) throws Exception {
    openLayout31Cache();
    final long id = prepareAdmittedPage(9402);
    cacheUnwrittenImage(id, 3, 303);
    cacheUnwrittenImage(id, 4, 404);
    final var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
    dirtyField.setAccessible(true);
    @SuppressWarnings("unchecked")
    final var dirty = (ConcurrentHashMap<PageKey, LogSequenceNumber>) dirtyField.get(wowCache);
    for (int page = 2; page <= 4; page++) {
      dirty.put(new PageKey(wowCache.internalFileId(id), page),
          new LogSequenceNumber(page, 10));
    }
    final var chunkField = WOWCache.class.getDeclaredField("chunkSize");
    chunkField.setAccessible(true);
    final int originalChunk = chunkField.getInt(wowCache);
    chunkField.set(wowCache, 1);
    final var poolField = WOWCache.class.getDeclaredField("bufferPool");
    poolField.setAccessible(true);
    final var pool = Mockito.spy(bufferPool);
    final var copies = java.util.Collections.newSetFromMap(
        new java.util.IdentityHashMap<
            com.jetbrains.youtrackdb.internal.common.directmemory.Pointer, Boolean>());
    Mockito.doAnswer(inv -> {
      final var copy = bufferPool.acquireDirect(false,
          Intention.COPY_PAGE_DURING_EXCLUSIVE_PAGE_FLUSH);
      assertTrue(copies.add(copy));
      return copy;
    }).when(pool).acquireDirect(false, Intention.COPY_PAGE_DURING_EXCLUSIVE_PAGE_FLUSH);
    Mockito.doAnswer(inv -> {
      final com.jetbrains.youtrackdb.internal.common.directmemory.Pointer copy = inv.getArgument(0);
      copies.remove(copy);
      bufferPool.release(copy);
      return null;
    }).when(pool).release(any());
    poolField.set(wowCache, pool);
    final var injected = new IllegalStateException("later exclusive batch failed");
    final var observed = new java.util.concurrent.atomic.AtomicBoolean();
    final var original = files.remove(id);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    Mockito.doAnswer(write -> {
      final List<
          com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
              write.getArgument(0);
      if (buffers.getFirst().first == 4L * PAGE_SIZE) {
        assertEquals(Long.valueOf(4), earliestRetainedSegment());
        assertEquals(4, wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskExtent());
      }
      if (buffers.getFirst().first == 3L * PAGE_SIZE && !observed.getAndSet(true)) {
        assertEquals(3, wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskExtent());
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
        assertEquals("Current batch and next copied page are still owned", 2, copies.size());
        Mockito.verify(pool, Mockito.times(3))
            .acquireDirect(false, Intention.COPY_PAGE_DURING_EXCLUSIVE_PAGE_FLUSH);
        if (fail) {
          return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
            throw injected;
          };
        }
      }
      return original.write(buffers);
    }).when(wrapper).write(Mockito.anyList());
    files.add(id, wrapper);
    final var error = WOWCache.class.getDeclaredField("flushError");
    error.setAccessible(true);
    try {
      if (periodic) {
        flushWithSelector(id, 3);
        assertCause((Throwable) error.get(wowCache), injected);
      } else if (fail) {
        assertCause(assertThrows(InvocationTargetException.class,
            () -> flushWithSelector(id, 1)), injected);
        assertNull(error.get(wowCache));
      } else {
        flushWithSelector(id, 1);
        assertMaterializedContents(id, 5, Map.of(2, 728, 3, 303, 4, 404));
        assertNull(earliestRetainedSegment());
        assertTrue(copies.isEmpty());
        assertTrue(observed.get());
        return;
      }
      assertTrue(observed.get());
      assertEquals(3, wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskExtent());
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
      for (int page = 3; page <= 4; page++) {
        final var retained = wowCache.loadIfPresent(id, page, false);
        assertNotNull(retained);
        try {
          assertEquals(page == 3 ? 303 : 404,
              retained.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
        } finally {
          retained.decrementReadersReferrer();
        }
      }
      assertMaterializedContents(id, 3, 2, 728);
      // YTDB-1702: the next copied page has not joined a batch when the preceding write fails.
      assertEquals("One unowned copy remains outside sink cleanup", 1, copies.size());
      if (!periodic) {
        assertTrue(dirty.isEmpty());
        final var oldest = WOWCache.class.getDeclaredMethod(
            "flushWriteCacheFromMinLSN", long.class, long.class, int.class);
        oldest.setAccessible(true);
        onFlushExecutor(() -> oldest.invoke(wowCache, 3L, 5L, 100));
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
        assertEquals(3, wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskExtent());
        wowCache.flush(id);
        assertMaterializedContents(id, 5, Map.of(2, 728, 3, 303, 4, 404));
        assertNull(earliestRetainedSegment());
        assertEquals(1, copies.size());
      }
    } finally {
      error.set(reclaim(wowCache), null);
      files.remove(id);
      files.add(id, original);
      // The fixture owns cleanup of the known unowned copy.
      for (final var copy : copies) {
        bufferPool.release(copy);
      }
      copies.clear();
      poolField.set(wowCache, bufferPool);
      chunkField.set(wowCache, originalChunk);
    }
  }

  // No blank-stamp tasks run here. Only batch completion can publish the changed page's extent.
  @Test
  public void batchWritePublishesExtentBeforeEvictionAndReload() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final int internalId = wowCache.internalFileId(fileId);
    final var changed = wowCache.loadIfPresent(fileId, 2, false);
    changed.decrementReadersReferrer();
    assertThrows(NullPointerException.class,
        () -> releaseIfLoaded(wowCache.load(fileId, 2, null, false)));
    wowCache.flush(fileId);
    assertEquals(3, wowCache.logicalFiles().live(internalId).diskExtent());
    final var loaded = wowCache.loadIfPresent(fileId, 2, true);
    assertNotNull(loaded);
    try {
      assertNotSame(changed, loaded);
      assertEquals(728, loaded.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
    } finally {
      loaded.decrementReadersReferrer();
    }
  }

  // Each selector must initialize every uncached gap on both the first and later high write.
  @Test
  public void materializedGapsAreInitializedByEveryFlushEntryPoint() throws Exception {
    openLayout31Cache();
    final var walSpy = Mockito.spy(writeAheadLog);
    final var walField = WOWCache.class.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    walField.set(wowCache, walSpy);
    for (int selector = 0; selector < 3; selector++) {
      final long fileId = prepareUnwrittenMaterializedPage(9122 + selector);
      Mockito.clearInvocations(walSpy);
      flushWithSelector(fileId, selector);
      // Explicit flush has one existing force. Gap initialization adds none on any path.
      Mockito.verify(walSpy, Mockito.times(selector == 0 ? 1 : 0)).flush();
      assertMaterializedContents(fileId, 3, 2, 728);
      cacheUnwrittenImage(fileId, 0, 0);
      cacheUnwrittenImage(fileId, 6, 901);
      Mockito.clearInvocations(walSpy);
      flushWithSelector(fileId, selector);
      Mockito.verify(walSpy, Mockito.times(selector == 0 ? 1 : 0)).flush();
      assertMaterializedContents(fileId, 7, Map.of(2, 728, 6, 901));
      final var page = wowCache.loadIfPresent(fileId, 6, true);
      try {
        assertEquals(901, page.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        page.decrementReadersReferrer();
      }
      wowCache.deleteFile(fileId);
    }
  }

  @FunctionalInterface
  private interface FlushAction {
    void run() throws Exception;
  }

  // Invoke private selectors on the owner thread and preserve the exception seen by the caller.
  private void onFlushExecutor(FlushAction action) throws Exception {
    try {
      awaitLogicalTaskExit(flushExecutor().submit(() -> {
        action.run();
        return null;
      }), "flush selector");
    } catch (java.util.concurrent.ExecutionException failure) {
      if (failure.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw (Error) failure.getCause();
    }
  }

  private void flushWithSelector(long fileId, int selector) throws Exception {
    if (selector == 0) {
      wowCache.flush(fileId);
    } else if (selector == 3) {
      final var paused = WOWCache.class.getDeclaredField("backgroundFlushPaused");
      paused.setAccessible(true);
      paused.set(wowCache, false);
      try {
        // Re-armed tasks are no-ops so only this controlled cycle accesses the fixture.
        onFlushExecutor(() -> wowCache.executePeriodicFlush(mock(PeriodicFlushTask.class)));
      } finally {
        wowCache.pauseBackgroundFlush();
      }
    } else if (selector == 1) {
      final var method = WOWCache.class.getDeclaredMethod(
          "flushExclusiveWriteCache", CountDownLatch.class, long.class);
      method.setAccessible(true);
      onFlushExecutor(() -> method.invoke(wowCache, null, 100L));
    } else {
      final var method = WOWCache.class.getDeclaredMethod(
          "flushWriteCacheFromMinLSN", long.class, long.class, int.class);
      method.setAccessible(true);
      onFlushExecutor(() -> method.invoke(wowCache, 3L, 4L, 100));
    }
  }

  @Test
  public void oneCopyBudgetSeeksPastSparseGapsAndBoundsDenseSelection() throws Exception {
    openLayout31Cache();
    final var counts = new SelectionCounts();
    for (int seed : new int[] {9, 64}) {
      for (int population : new int[] {0, 4}) {
        final long id = registerAdmittedFixture(9500 + seed + population);
        final var values = new TreeMap<Integer, Integer>();
        values.put(seed, 728);
        cacheUnwrittenImage(id, seed, 728);
        for (int page = 1; page <= population; page++) {
          cacheUnwrittenImage(id, page, 100 + page);
          setFixtureSegment(id, page, 4);
          values.put(page, 100 + page);
        }
        counts.watch(id);
        counts.take();
        flushOldestRounds(4, 1);
        assertEquals("distance=" + seed + ", population=" + population,
            List.of(1, 1, 1), counts.take());
        if (population != 0) {
          assertMaterializedContents(id, 2, 1, 101);
          for (int page = 0; page < population; page++) {
            flushOldestRounds(4, 1);
          }
        }
        assertMaterializedContents(id, seed + 1, values);
        wowCache.deleteFile(id);
      }
    }
  }

  @Test
  public void oldestSegmentPlansShareCoverageVisitsAcrossSegmentsAndFiles() throws Exception {
    openLayout31Cache();
    final long first = prepareAdmittedPage(9570);
    final long second = prepareAdmittedPage(9571);
    cacheUnwrittenImage(first, 0, 100);
    cacheUnwrittenImage(first, 3, 103);
    for (long id : new long[] {first, second}) {
      cacheUnwrittenImage(id, 4, 104);
      setFixtureSegment(id, 4, 4);
    }
    setFixtureSegment(first, 0, 5);
    setFixtureSegment(first, 3, 5);

    final var counts = new SelectionCounts();
    counts.watch(first);
    counts.watch(second);
    flushOldestRounds(6, 6);
    // Plan 1 reads [0,2] and [2]. Plan 2 uses its last three visits on [0,2,3]
    // in the first file, including both already-copied pages. No seed crosses the cut.
    assertEquals(List.of(3, 6, 4), counts.take());
    assertMaterializedContents(first, 4, Map.of(0, 100, 2, 728, 3, 103));
    assertMaterializedContents(second, 3, 2, 728);

    flushOldestRounds(6, 6);
    assertMaterializedContents(first, 5, Map.of(0, 100, 2, 728, 3, 103, 4, 104));
    assertMaterializedContents(second, 5, Map.of(2, 728, 4, 104));
    assertNull(earliestRetainedSegment());
  }

  @Test
  public void oneExclusiveSeedBoundsSelectionOfReaderOwnedPredecessors() throws Exception {
    openLayout31Cache();
    final int seed = 64;
    final long id = registerAdmittedFixture(9572);
    final var values = new TreeMap<Integer, Integer>();
    final var held = new ArrayList<CachePointer>();
    try {
      for (int page = 1; page <= seed; page++) {
        cacheUnwrittenImage(id, page, 100 + page);
        values.put(page, 100 + page);
        if (page < seed) {
          held.add(wowCache.loadIfPresent(id, page, false));
        }
      }
      assertEquals(1, wowCache.getExclusiveWriteCachePagesSize());
      final var counts = new SelectionCounts();
      counts.watch(id);
      final var flush = WOWCache.class.getDeclaredMethod(
          "flushExclusiveWriteCache", CountDownLatch.class, long.class);
      flush.setAccessible(true);
      onFlushExecutor(() -> flush.invoke(wowCache, null, 1L));
      // The one exclusive seed grants two visits. Both go to lower reader-owned pages.
      assertEquals("seeks, entries, lookups", List.of(1, 2, 2), counts.take());
      assertMaterializedContents(id, 3, Map.of(1, 101, 2, 102));
      for (int page = 3; page <= seed; page += 2) {
        onFlushExecutor(() -> flush.invoke(wowCache, null, 1L));
      }
      assertMaterializedContents(id, seed + 1, values);
    } finally {
      for (final var pointer : held) {
        pointer.decrementReadersReferrer();
      }
    }
  }

  @Test
  public void oldestRoundAcquiresSharedCoverageBeforeFlushCompletion() throws Exception {
    openLayout31Cache();
    final long id = prepareAdmittedPage(9573);
    final int internal = wowCache.internalFileId(id);
    final var field = CachedPageCoverage.class.getDeclaredField("locks");
    field.setAccessible(true);
    final var locks = Mockito.spy(new PartitionedLockManager<Integer>());
    field.set(cachedCoverage(), locks);

    flushOldestRounds(4, 1);

    // The scan acquires the first coverage lock. The later sink may take exclusive locks.
    final var first = List.copyOf(Mockito.mockingDetails(locks).getInvocations()).getFirst();
    assertEquals("first coverage acquisition", "acquireSharedLock", first.getMethod().getName());
    assertEquals(internal, first.getArgument(0, Integer.class).intValue());
    assertMaterializedContents(id, 3, 2, 728);
  }

  @Test
  public void publicSegmentFlushSelectionWorkGrowsWithCopiedImagesAcrossRounds() throws Exception {
    openLayout31Cache();
    final int budget = 4;
    final int predecessorCount = 20;
    final int seed = 64;
    final int expectedRounds = predecessorCount / budget + 1;
    final long id = registerAdmittedFixture(9574);
    final var values = new TreeMap<Integer, Integer>();
    final var held = new ArrayList<CachePointer>();
    setCacheField("chunkSize", budget);
    final var wal = Mockito.spy(writeAheadLog);
    when(wal.begin()).thenReturn(new LogSequenceNumber(3, 0));
    setCacheField("writeAheadLog", wal);
    final var pool = Mockito.spy(bufferPool);
    setCacheField("bufferPool", pool);
    try {
      // Keep every image reader-owned so only the oldest-LSN rounds do selection work.
      // The old seed stays dirty as each round publishes a batch from the newer segment.
      cacheUnwrittenImage(id, seed, 700);
      values.put(seed, 700);
      held.add(wowCache.loadIfPresent(id, seed, false));
      for (int page = 1; page <= predecessorCount; page++) {
        cacheUnwrittenImage(id, page, 100 + page);
        setFixtureSegment(id, page, 4);
        values.put(page, 100 + page);
        held.add(wowCache.loadIfPresent(id, page, false));
      }
      assertEquals(0, wowCache.getExclusiveWriteCachePagesSize());
      final var counts = new SelectionCounts();
      counts.watch(id);
      Mockito.clearInvocations(wal);

      final var caller = new FutureTask<Void>(() -> {
        wowCache.flushTillSegment(4);
        return null;
      });
      Thread.ofPlatform().daemon().start(caller);
      awaitLogicalTaskExit(caller, "public segment flush");

      final var work = counts.take();
      Mockito.verify(wal, Mockito.times(expectedRounds)).begin();
      Mockito.verify(pool, Mockito.times(values.size()))
          .acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
      // The copied prefix advances every round. No scanned image needs another visit or lookup.
      // The one old seed per round is also a bound on the extra lookups selection may need.
      assertTrue("lookups for " + values.size() + " copies and " + expectedRounds
          + " seed examinations: " + work.get(2), work.get(2) <= values.size() + expectedRounds);
      assertEquals("seeks, entries, lookups", List.of(expectedRounds, values.size(), values.size()),
          work);
      assertNull(earliestRetainedSegment());
      assertMaterializedContents(id, seed + 1, values);
    } finally {
      for (final var pointer : held) {
        reclaim(pointer).decrementReadersReferrer();
      }
    }
  }

  @SuppressWarnings("unchecked")
  private void setFixtureSegment(long id, int page, long segment) throws Exception {
    final var dirty = (Map<PageKey, LogSequenceNumber>) cacheField("dirtyPages");
    dirty.put(new PageKey(wowCache.internalFileId(id), page), new LogSequenceNumber(segment, 10));
  }

  private void flushOldestRounds(long end, int limit) throws Exception {
    final var method = WOWCache.class.getDeclaredMethod(
        "flushWriteCacheFromMinLSN", long.class, long.class, int.class);
    method.setAccessible(true);
    onFlushExecutor(() -> method.invoke(wowCache, 3L, end, limit));
  }

  private final class SelectionCounts {
    private int seeks;
    private int visits;
    private int lookups;

    @SuppressWarnings("unchecked")
    SelectionCounts() throws Exception {
      final var original = (Map<PageKey, CachePointer>) cacheField("writeCachePages");
      final var pages = new ConcurrentHashMap<PageKey, CachePointer>(original) {
        @Override
        public CachePointer get(Object key) {
          // Ignore the separate sink, store and completion checks.
          if (StackWalker.getInstance().walk(frames -> frames
              .filter(frame -> frame.getClassName().equals(WOWCache.class.getName()))
              .findFirst().map(frame -> switch (frame.getMethodName()) {
                case "precedingCachedPages", "flushWriteCacheFromMinLSN",
                    "flushExclusiveWriteCache" -> true;
                default -> false;
              }).orElse(false))) {
            lookups++;
          }
          return super.get(key);
        }
      };
      setCacheField("writeCachePages", pages);
    }

    @SuppressWarnings("unchecked")
    void watch(long id) throws Exception {
      final var coverage = cachedCoverage();
      final var field = CachedPageCoverage.class.getDeclaredField("files");
      field.setAccessible(true);
      final var records = (Map<Integer, Record>) field.get(coverage);
      final int internal = wowCache.internalFileId(id);
      final var type = records.get(internal).getClass();
      final var pagesAccessor = type.getDeclaredMethod("pages");
      pagesAccessor.setAccessible(true);
      final var observed = new TreeSet<Long>() {
        @Override
        public NavigableSet<Long> tailSet(Long from, boolean inclusive) {
          final var real = super.tailSet(from, inclusive);
          final var view = mock(NavigableSet.class);
          when(view.iterator()).thenAnswer(call -> {
            // Creating the range view is cheap. The iterator seeks to its first entry.
            seeks++;
            final var iterator = real.iterator();
            return new Iterator<Long>() {
              @Override
              public boolean hasNext() {
                return iterator.hasNext();
              }

              @Override
              public Long next() {
                visits++;
                return iterator.next();
              }
            };
          });
          return view;
        }
      };
      observed.addAll((TreeSet<Long>) pagesAccessor.invoke(records.get(internal)));
      final var constructor = type.getDeclaredConstructor(
          LogicalPageFileTable.Extents.class, TreeSet.class);
      constructor.setAccessible(true);
      records.put(internal, constructor.newInstance(wowCache.lifetimeToken(internal), observed));
    }

    List<Integer> take() {
      final var result = List.of(seeks, visits, lookups);
      seeks = visits = lookups = 0;
      return result;
    }
  }

  // Holding the intervening changed page prevents its copy, not the upper write.
  // Neither the upper image nor WAL protection may be removed across that barrier.
  @Test
  public void cachedGapBlocksPublicationAndBlankTaskUntilProtectedWrite() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var blank = new EnsurePageIsValidInFileTask(wowCache.internalFileId(fileId), 2,
        wowCache);
    cacheUnwrittenImage(fileId, 1, 119);
    final var lower = wowCache.loadIfPresent(fileId, 1, false);
    final var stamp = lower.acquireExclusiveLock();
    try {
      blank.run();
      assertEquals(1, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      wowCache.flush(fileId);
      assertEquals(1, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      assertEquals(119, lower.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      flushWithSelector(fileId, 1);
      flushWithSelector(fileId, 2);
      flushWithSelector(fileId, 3);
      assertEquals(1, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      final var upper = wowCache.loadIfPresent(fileId, 2, false);
      try {
        assertEquals(728, upper.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        upper.decrementReadersReferrer();
      }
    } finally {
      lower.releaseExclusiveLock(stamp);
      lower.decrementReadersReferrer();
    }
    flushWithSelector(fileId, 2);
    assertMaterializedContents(fileId, 3, Map.of(1, 119, 2, 728));
  }

  // A locked unpublished barrier must stop both selectors before an upper image reaches the
  // DWL, even if the physical file already spans that image. Publication alone cannot prove this.
  @Test
  public void lockedBarrierPreventsUpperProtectedWrite() throws Exception {
    openLayout31Cache();
    for (int selector = 1; selector <= 2; selector++) {
      final long fileId = prepareUnwrittenMaterializedPage(9122 + selector);
      cacheUnwrittenImage(fileId, 1, 119);
      final var lower = wowCache.loadIfPresent(fileId, 1, false);
      final var stamp = lower.acquireExclusiveLock();
      final var original = files.remove(fileId);
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      when(wrapper.getUnderlyingFileSize()).thenReturn(3L * PAGE_SIZE);
      files.add(fileId, wrapper);
      final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
      dwlField.setAccessible(true);
      final var originalDwl = dwlField.get(wowCache);
      final var dwl = mock(DoubleWriteLog.class);
      dwlField.set(wowCache, dwl);
      try {
        flushWithSelector(fileId, selector);
        Mockito.verify(dwl, Mockito.never()).write(any(), any(), any());
        Mockito.verify(wrapper, Mockito.never()).write(Mockito.anyList());
        assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      } finally {
        dwlField.set(wowCache, originalDwl);
        reclaim(files).remove(fileId);
        files.add(fileId, original);
        lower.releaseExclusiveLock(stamp);
        lower.decrementReadersReferrer();
      }
      flushWithSelector(fileId, selector);
      assertMaterializedContents(fileId, 3, Map.of(1, 119, 2, 728));
      wowCache.deleteFile(fileId);
    }
  }

  // A blank initialization failure must remain observable even when its task has no waiter.
  @Test
  public void failedBlankKeepsChangedImageAndLatchesFlushError() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    Mockito.doThrow(new IOException("injected blank failure"))
        .when(wrapper).write(Mockito.anyList());
    files.add(fileId, wrapper);
    try {
      assertThrows(StorageException.class,
          () -> new EnsurePageIsValidInFileTask(wowCache.internalFileId(fileId), 1, wowCache)
              .run());
      assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      assertThrows(Exception.class, () -> wowCache.flush(fileId));
      final var cached = wowCache.loadIfPresent(fileId, 2, false);
      try {
        assertEquals(728, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        cached.decrementReadersReferrer();
      }
    } finally {
      files.remove(fileId);
      files.add(fileId, original);
      setCacheField("flushError", null);
    }
  }

  // A segment flush must include a newer-segment barrier below an older upper page.
  @Test
  public void segmentFlushIncludesNewerBarrierAndTerminates() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    cacheUnwrittenImage(fileId, 1, 119);
    final var held = wowCache.loadIfPresent(fileId, 1, false);
    final var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
    dirtyField.setAccessible(true);
    @SuppressWarnings("unchecked")
    final var dirty = (ConcurrentHashMap<PageKey, LogSequenceNumber>) dirtyField.get(wowCache);
    dirty.put(new PageKey(wowCache.internalFileId(fileId), 2), new LogSequenceNumber(2, 10));
    try {
      awaitLogicalTaskExit(flushExecutor().submit(() -> wowCache.executeFlushTillSegment(3)),
          "segment flush with newer predecessor");
      assertMaterializedContents(fileId, 3, Map.of(1, 119, 2, 728));
    } finally {
      reclaim(held).decrementReadersReferrer();
    }
  }

  // Every submitted file result must drain even when another file fails. Successful files may
  // publish, but the failed file retains its image and cannot publish across the failed range.
  @Test
  public void mixedFileFailureDrainsAllStartedWrites() throws Exception {
    openLayout31Cache();
    final long first = prepareUnwrittenMaterializedPage();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9133);
    final long second = createEmptyPageFile(identity);
    cacheUnwrittenImage(second, 2, 337);
    final var firstOriginal = files.remove(first);
    final var secondOriginal = files.remove(second);
    final var drained = new java.util.concurrent.atomic.AtomicInteger();
    for (long id : new long[] {first, second}) {
      final var original = id == first ? firstOriginal : secondOriginal;
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(invocation -> {
        final List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> batch =
                invocation.getArgument(0);
        final var result = original.write(batch);
        if (batch.getFirst().first < 2L * PAGE_SIZE) {
          return result;
        }
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          result.await();
          drained.incrementAndGet();
          if (id == second) {
            throw new IllegalStateException("second file failed");
          }
        };
      }).when(wrapper).write(Mockito.anyList());
      files.add(id, wrapper);
    }
    try {
      assertThrows(Exception.class, () -> wowCache.flush());
      assertEquals(2, drained.get());
      assertEquals(3, wowCache.logicalFiles().live(wowCache.internalFileId(first)).diskExtent());
      assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(second)).diskExtent());
      final var cached = wowCache.loadIfPresent(second, 2, false);
      try {
        assertEquals(337, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        cached.decrementReadersReferrer();
      }
    } finally {
      files.remove(first);
      files.remove(second);
      files.add(first, firstOriginal);
      files.add(second, secondOriginal);
    }
  }

  // Interrupted blank I/O must retain its native buffer and lock until the started write
  // completes. The drain restores the interrupt status before reporting the failure.
  @Test
  public void interruptedBlankRetainsNativeBufferUntilCompletion() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    final var waiting = new CountDownLatch(1);
    final var interrupted = new CountDownLatch(1);
    final var complete = new CountDownLatch(1);
    final var exited = new CountDownLatch(1);
    final var interruptRestored = new java.util.concurrent.atomic.AtomicBoolean();
    final var retained = new java.util.concurrent.atomic.AtomicLong();
    Mockito
        .doAnswer(invocation -> (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          retained.set(com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator
              .instance().getMemoryConsumption());
          waiting.countDown();
          boolean wasInterrupted = false;
          while (true) {
            try {
              complete.await();
              break;
            } catch (InterruptedException e) {
              wasInterrupted = true;
              interrupted.countDown();
            }
          }
          if (wasInterrupted) {
            Thread.currentThread().interrupt();
          }
        }).when(wrapper).write(Mockito.anyList());
    files.add(fileId, wrapper);
    final var thread = Thread.ofPlatform().daemon().unstarted(() -> {
      try {
        new EnsurePageIsValidInFileTask(wowCache.internalFileId(fileId), 0, wowCache).run();
        interruptRestored.set(Thread.currentThread().isInterrupted());
      } finally {
        exited.countDown();
      }
    });
    try {
      thread.start();
      assertTrue(waiting.await(10, TimeUnit.SECONDS));
      thread.interrupt();
      assertTrue(interrupted.await(10, TimeUnit.SECONDS));
      assertEquals(1, exited.getCount());
      assertEquals(retained.get(),
          com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.instance()
              .getMemoryConsumption());
    } finally {
      complete.countDown();
      // A writer that outlives the join keeps its wrapper. Nothing it may use is reclaimed.
      if (sharedFixture.exited(thread, 10_000)) {
        files.remove(fileId);
        files.add(fileId, original);
      }
    }
    assertFalse(thread.isAlive());
    assertTrue(interruptRestored.get());
    assertEquals(retained.get() - PAGE_SIZE,
        com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.instance()
            .getMemoryConsumption());
    // The test double completed without writing bytes, so reset its synthetic publication.
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(fileId));
    wowCache.logicalFiles().forget(wowCache.internalFileId(fileId));
    wowCache.logicalFiles().register(PageFileNames.layout28(state.identity()),
        wowCache.internalFileId(fileId), false, 3, 0, true);
  }

  // A gap write failure inside the changed-page sink must preserve the only changed image.
  @Test
  public void failedGapInsideChangedWriteKeepsExtentAndImage() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    Mockito.doThrow(new IOException("gap failure")).when(wrapper).write(Mockito.anyList());
    files.add(fileId, wrapper);
    try {
      assertThrows(Exception.class, () -> wowCache.flush(fileId));
      assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      final var cached = wowCache.loadIfPresent(fileId, 2, false);
      assertNotNull(cached);
      try {
        assertEquals(728, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        cached.decrementReadersReferrer();
      }
    } finally {
      files.remove(fileId);
      files.add(fileId, original);
    }
  }

  // Missing backing data is fatal even if a materialized handle is still registered.
  @Test
  public void missingBackingFileBlankFailsWithoutReplacement() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    when(wrapper.exists()).thenReturn(false);
    files.add(fileId, wrapper);
    try {
      assertThrows(StorageException.class,
          () -> wowCache.writeValidPageInFile(wowCache.internalFileId(fileId), 0));
      Mockito.verify(wrapper, Mockito.never()).create();
      Mockito.verify(wrapper, Mockito.never()).write(Mockito.anyList());
      assertThrows(Exception.class, () -> wowCache.flush(fileId));
    } finally {
      setCacheField("flushError", null);
      files.remove(fileId);
      files.add(fileId, original);
    }
  }

  // Fatal identity errors bypass non-durable retry and retain the original cached image.
  @Test
  public void nonDurableMissingBackingFileIsFatal() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var nonDurable = WOWCache.class.getDeclaredField("nonDurableFileIds");
    nonDurable.setAccessible(true);
    nonDurable.set(wowCache, new IntOpenHashSet(new int[] {wowCache.internalFileId(fileId)}));
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    when(wrapper.exists()).thenReturn(false);
    files.add(fileId, wrapper);
    try {
      assertThrows(Exception.class, () -> wowCache.flush(fileId));
      assertThrows(Exception.class, () -> wowCache.flush());
      final var cached = wowCache.loadIfPresent(fileId, 2, false);
      assertNotNull(cached);
      cached.decrementReadersReferrer();
      Mockito.verify(wrapper, Mockito.never()).create();
      Mockito.verify(wrapper, Mockito.never()).write(Mockito.anyList());
    } finally {
      setCacheField("flushError", null);
      files.remove(fileId);
      files.add(fileId, original);
    }
  }

  // Completion merges concurrent logical growth and happens before cache-image removal.
  @Test
  public void batchCompletionPreservesGrowthAndNewerCachedImage() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    Mockito.doAnswer(invocation -> {
      final var result = original.write(invocation.getArgument(0));
      assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      awaitLogicalTaskExit(asyncFileExecutor.submit(() -> {
        wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).extents().allocateThrough(9);
        final var cached = wowCache.loadIfPresent(fileId, 2, false);
        final var stamp = cached.acquireExclusiveLock();
        try {
          cached.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, 812);
        } finally {
          cached.releaseExclusiveLock(stamp);
          cached.decrementReadersReferrer();
        }
        return null;
      }), "logical growth during write");
      return result;
    }).when(wrapper).write(Mockito.anyList());
    files.add(fileId, wrapper);
    try {
      wowCache.flush(fileId);
      assertEquals(9, wowCache.getFilledUpTo(fileId));
      assertEquals(3, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      final var cached = wowCache.loadIfPresent(fileId, 2, false);
      try {
        assertEquals(812, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        cached.decrementReadersReferrer();
      }
    } finally {
      reclaim(files).remove(fileId);
      files.add(fileId, original);
    }
    wowCache.flush(fileId);
    assertMaterializedContents(fileId, 3, 2, 812);
  }

  // A queued task cannot act on a replacement lifetime, and repeated blanks preserve data.
  @Test
  public void queuedBlankRejectsStaleLifetimeAndPreservesCompletedPages() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final int internalId = wowCache.internalFileId(fileId);
    final var blank = new EnsurePageIsValidInFileTask(internalId, 2, wowCache);
    final var state = wowCache.logicalFiles().live(internalId);
    wowCache.logicalFiles().forget(internalId);
    wowCache.logicalFiles().register(PageFileNames.layout28(state.identity()), internalId,
        false, 3, 0, true);
    blank.run();
    assertEquals(0, wowCache.logicalFiles().live(internalId).diskExtent());
    wowCache.flush(fileId);
    new EnsurePageIsValidInFileTask(internalId, 2, wowCache).run();
    assertMaterializedContents(fileId, 3, 2, 728);
  }

  // Every changed-page entry path reports lost registration and retains its only changed image.
  @Test
  public void missingMaterializedRegistrationLatchesAcrossEntryPaths() throws Exception {
    openLayout31Cache();
    for (int mode = 0; mode < 7; mode++) {
      final long fileId = prepareUnwrittenMaterializedPage(9122 + 2 * mode);
      final var original = files.remove(fileId);
      final var errorField = WOWCache.class.getDeclaredField("flushError");
      errorField.setAccessible(true);
      final var notifications = new java.util.ArrayList<Throwable>();
      final BackgroundExceptionListener listener = failure -> {
        try {
          assertSame(failure, errorField.get(wowCache));
          notifications.add(failure);
        } catch (IllegalAccessException e) {
          throw new AssertionError(e);
        }
      };
      wowCache.addBackgroundExceptionListener(listener);
      final var healthy = new PageFileIdentity(PageFileRole.RECORD_DATA, 9123 + 2 * mode);
      final long healthyId = createEmptyPageFile(healthy);
      Exception reported = null;
      try {
        if (mode == 0) {
          reported = assertThrows(Exception.class, () -> wowCache.flush(fileId));
        } else if (mode == 1) {
          reported = assertThrows(Exception.class, () -> wowCache.flush());
        } else if (mode == 4) {
          setCacheField("writeAheadLog", walBeginningInSegment(3));
          reported = assertThrows(Exception.class, () -> flushTillSegmentAndAwait(4));
        } else if (mode == 5) {
          final var nonDurable = WOWCache.class.getDeclaredField("nonDurableFileIds");
          nonDurable.setAccessible(true);
          nonDurable.set(wowCache, new IntOpenHashSet(new int[] {wowCache.internalFileId(fileId)}));
          reported = assertThrows(Exception.class, () -> wowCache.flush(fileId));
        } else if (mode == 6) {
          reported = assertThrows(Exception.class,
              () -> new EnsurePageIsValidInFileTask(wowCache.internalFileId(fileId), 0, wowCache)
                  .run());
        } else {
          final var paused = WOWCache.class.getDeclaredField("backgroundFlushPaused");
          paused.setAccessible(true);
          paused.set(wowCache, false);
          try {
            if (mode == 2) {
              onFlushExecutor(() -> wowCache.executePeriodicFlush(mock(PeriodicFlushTask.class)));
            } else {
              final var limit = WOWCache.class.getDeclaredField("exclusiveWriteCacheMaxSize");
              limit.setAccessible(true);
              limit.set(wowCache, 0);
              onFlushExecutor(() -> wowCache.executeFlush(null, null));
            }
          } finally {
            wowCache.pauseBackgroundFlush();
          }
        }
        assertNotNull(errorField.get(wowCache));
        final var first = (Throwable) errorField.get(wowCache);
        assertTrue(first instanceof PageFileFailure);
        assertTrue(first.getMessage(), first.getMessage().contains(
            Integer.toString(wowCache.internalFileId(fileId))));
        assertEquals(List.of(first), notifications);
        if (reported != null) {
          assertCause(reported, first);
        }
        assertCause(assertThrows(Exception.class, () -> wowCache.flush(healthyId)), first);
        final var latch =
            WOWCache.class.getDeclaredMethod("latchLogicalFlushError", Throwable.class);
        latch.setAccessible(true);
        latch.invoke(wowCache, new PageFileFailure("distinct later failure"));
        assertEquals(List.of(first), notifications);
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
        assertThrows(Exception.class, () -> wowCache.flush());
        assertSame(first, errorField.get(wowCache));
        assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
        final var retained = wowCache.loadIfPresent(fileId, 2, false);
        assertNotNull(retained);
        retained.decrementReadersReferrer();
      } finally {
        reclaim(wowCache).removeBackgroundExceptionListener(listener);
        errorField.set(wowCache, null);
        final var nonDurable = WOWCache.class.getDeclaredField("nonDurableFileIds");
        nonDurable.setAccessible(true);
        nonDurable.set(wowCache, new IntOpenHashSet());
        files.add(fileId, original);
        setCacheField("writeAheadLog", writeAheadLog);
        reclaim(wowCache).deleteFile(healthyId);
        wowCache.shrinkFile(fileId, 0);
        reclaim(wowCache).deleteFile(fileId);
      }
    }
  }

  // An out-of-EOF orphan ends layout 31 selection after a nonempty batch. The epilogue must
  // not write that batch or release its copy again, and the orphan must remain for later cleanup.
  @Test
  public void exclusiveFlushReleasesBatchOnceBeforeStoppingAtOrphan() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    wowCache.flush(fileId);
    cacheUnwrittenImage(fileId, 2, 901);
    wowCache.addOnlyWriters(fileId, 7);
    assertEquals(2, wowCache.getExclusiveWriteCachePagesSize());
    assertNull(wowCache.loadIfPresent(fileId, 7, false));

    final var original = files.remove(fileId);
    final var file = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    files.add(fileId, file);
    final var poolField = WOWCache.class.getDeclaredField("bufferPool");
    poolField.setAccessible(true);
    final var pool = mock(ByteBufferPool.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(bufferPool)));
    final var copies =
        new java.util.ArrayList<com.jetbrains.youtrackdb.internal.common.directmemory.Pointer>();
    final var released = java.util.Collections.newSetFromMap(
        new java.util.IdentityHashMap<
            com.jetbrains.youtrackdb.internal.common.directmemory.Pointer, Boolean>());
    Mockito.doAnswer(invocation -> {
      final var copy = bufferPool.acquireDirect(false,
          Intention.COPY_PAGE_DURING_EXCLUSIVE_PAGE_FLUSH);
      copies.add(copy);
      return copy;
    }).when(pool).acquireDirect(false, Intention.COPY_PAGE_DURING_EXCLUSIVE_PAGE_FLUSH);
    Mockito.doAnswer(invocation -> {
      final com.jetbrains.youtrackdb.internal.common.directmemory.Pointer copy =
          invocation.getArgument(0);
      // Reject a duplicate before returning it to the real pool, even in a failing regression.
      assertTrue("Copy released twice", released.add(copy));
      bufferPool.release(copy);
      return null;
    }).when(pool).release(any());
    poolField.set(wowCache, pool);
    try {
      flushWithSelector(fileId, 1);
      assertEquals(1, copies.size());
      assertEquals(1, released.size());
      assertTrue(released.contains(copies.getFirst()));
      Mockito.verify(pool).release(copies.getFirst());
      Mockito.verify(file).write(Mockito.anyList());
      assertNull(earliestRetainedSegment());
      assertEquals(1, wowCache.getExclusiveWriteCachePagesSize());
      assertEquals(1, wowCache.getExclusiveWritePagesCountForTest());
      assertMaterializedContents(fileId, 3, 2, 901);
      // A later cycle still leaves the orphan unmaterialized and submits no second write.
      flushWithSelector(fileId, 1);
      Mockito.verify(file).write(Mockito.anyList());
      assertEquals(1, copies.size());
      assertEquals(3L * PAGE_SIZE, original.getUnderlyingFileSize());
      assertEquals(1, wowCache.getExclusiveWriteCachePagesSize());
    } finally {
      poolField.set(wowCache, bufferPool);
      reclaim(files).remove(fileId);
      files.add(fileId, original);
      wowCache.removeOnlyWriters(fileId, 7);
    }
  }

  private CASDiskWriteAheadLog walBeginningInSegment(long segment) {
    final var wal = Mockito.spy(writeAheadLog);
    when(wal.begin()).thenReturn(new LogSequenceNumber(segment, 0));
    return wal;
  }

  private void flushTillSegmentAndAwait(long segment) throws Exception {
    final var caller = new FutureTask<Void>(() -> {
      wowCache.flushTillSegment(segment);
      return null;
    });
    Thread.ofPlatform().daemon().start(caller);
    try {
      awaitLogicalTaskExit(caller, "public segment flush");
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw (Error) failure.getCause();
    }
  }

  // A failed selection restores copied pages and dirty requirements without retaining copy memory.
  @Test
  public void selectionFailureReleasesCopiesAndRestoresDirtyProtection() throws Exception {
    openLayout31Cache();
    for (int selector = 1; selector <= 2; selector++) {
      final var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 9441 + 2 * selector);
      final var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 9442 + 2 * selector);
      // The exclusive selector visits encoded file IDs in ascending order.
      final var healthy = first.internalId() < second.internalId() ? first : second;
      final var missing = healthy == first ? second : first;
      final var dirtyLsn = new LogSequenceNumber(3, 10);
      final var healthyId = cacheUnwrittenLogicalImage(healthy, dirtyLsn);
      // Separate segments make the oldest-LSN selector copy the healthy page first.
      final var missingId = cacheUnwrittenLogicalImage(missing, new LogSequenceNumber(4, 10));
      final var outstanding = new java.util.HashSet<Pointer>();
      final var pool = mock(ByteBufferPool.class, AdditionalAnswers.delegatesTo(bufferPool));
      Mockito.doAnswer(call -> {
        final var copy = bufferPool.acquireDirect(call.getArgument(0), call.getArgument(1));
        outstanding.add(copy);
        return copy;
      }).when(pool).acquireDirect(eq(false), any());
      Mockito.doAnswer(call -> {
        outstanding.remove(call.getArgument(0));
        bufferPool.release(call.getArgument(0));
        return null;
      }).when(pool).release(any());
      final var original = files.remove(missingId);
      setCacheField("bufferPool", pool);
      try {
        final var selected = selector;
        final var task = flushExecutor().submit(() -> {
          if (selected == 1) {
            final var flush = WOWCache.class.getDeclaredMethod("flushExclusiveWriteCache",
                CountDownLatch.class, long.class);
            flush.setAccessible(true);
            flush.invoke(wowCache, null, 100L);
          } else {
            final var method = WOWCache.class.getDeclaredMethod(
                "flushWriteCacheFromMinLSN", long.class, long.class, int.class);
            method.setAccessible(true);
            method.invoke(wowCache, 3L, 5L, 100);
          }
          return null;
        });
        final var failure = assertThrows(ExecutionException.class,
            () -> awaitLogicalTaskExit(task, "selection failure " + selected));
        assertTrue(failure.getCause() instanceof InvocationTargetException);
        assertTrue("selector " + selector + ": " + failure.getCause().getCause(),
            failure.getCause().getCause() instanceof PageFileFailure);
        final var acquired = org.mockito.ArgumentCaptor.forClass(Intention.class);
        verify(pool, Mockito.atLeastOnce()).acquireDirect(eq(false), acquired.capture());
        final var copies = org.mockito.ArgumentCaptor.forClass(Pointer.class);
        verify(pool, Mockito.atLeastOnce()).release(copies.capture());
        assertEquals(acquired.getAllValues().size(), copies.getAllValues().size());
        assertTrue("Selection leaked a copy before submission", outstanding.isEmpty());
        final var dirty = (Map<?, ?>) cacheField("dirtyPages");
        assertEquals(dirtyLsn, dirty.get(new PageKey(healthy.internalId(), 0)));
        assertNull(((PageWriteTracker) cacheField("pageWriteTracker")).earliestNotWrittenLsn());
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
        final var retained = wowCache.loadIfPresent(healthyId, 0, false);
        assertNotNull(retained);
        retained.decrementReadersReferrer();
      } finally {
        if (!sharedFixture.isAbandoned()) {
          outstanding.forEach(bufferPool::release);
          setCacheField("bufferPool", bufferPool);
          files.add(missingId, original);
          setCacheField("flushError", null);
          wowCache.deleteFile(healthyId);
          wowCache.deleteFile(missingId);
        }
      }
    }
  }

  // A vanished pathname is a selection failure even when the registered handle is still open.
  @Test
  public void selectionFailureForMissingPathReleasesCopiesAndRestoresDirtyProtection()
      throws Exception {
    openLayout31Cache();
    final var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 9441);
    final var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 9442);
    final var healthy = first.internalId() < second.internalId() ? first : second;
    final var missing = healthy == first ? second : first;
    final var missingPath = standaloneIdentityPath(missing);
    final var hiddenPath = missingPath.resolveSibling("temporarily-missing-page-file");
    final var dirtyLsn = new LogSequenceNumber(3, 10);
    final var healthyId = cacheUnwrittenLogicalImage(healthy, dirtyLsn);
    final var missingId = cacheUnwrittenLogicalImage(missing, new LogSequenceNumber(4, 10));
    final var outstanding = new java.util.HashSet<Pointer>();
    final var pool = mock(ByteBufferPool.class, AdditionalAnswers.delegatesTo(bufferPool));
    Mockito.doAnswer(call -> {
      final var copy = bufferPool.acquireDirect(call.getArgument(0), call.getArgument(1));
      outstanding.add(copy);
      return copy;
    }).when(pool).acquireDirect(eq(false), any());
    Mockito.doAnswer(call -> {
      outstanding.remove(call.getArgument(0));
      bufferPool.release(call.getArgument(0));
      return null;
    }).when(pool).release(any());
    final var flush = WOWCache.class.getDeclaredMethod("flushExclusiveWriteCache",
        CountDownLatch.class, long.class);
    flush.setAccessible(true);
    Files.move(missingPath, hiddenPath);
    try {
      assertTrue(files.get(missingId).isOpen());
      setCacheField("bufferPool", pool);
      final var task = flushExecutor().submit(() -> flush.invoke(wowCache, null, 100L));
      final var failure = assertThrows(ExecutionException.class,
          () -> awaitLogicalTaskExit(task, "exclusive selection with missing path"));
      assertTrue(failure.getCause().getCause() instanceof PageFileFailure);
      verify(pool, Mockito.atLeastOnce()).acquireDirect(eq(false), any());
      assertTrue("Selection leaked a copy before submission", outstanding.isEmpty());
      final var dirty = (Map<?, ?>) cacheField("dirtyPages");
      assertEquals(dirtyLsn, dirty.get(new PageKey(healthy.internalId(), 0)));
      final var pointer = wowCache.loadIfPresent(healthyId, 0, false);
      assertNotNull(pointer);
      pointer.decrementReadersReferrer();
    } finally {
      if (!sharedFixture.isAbandoned()) {
        outstanding.forEach(bufferPool::release);
        setCacheField("bufferPool", bufferPool);
        setCacheField("flushError", null);
        Files.move(hiddenPath, missingPath);
        wowCache.flush();
      }
    }
  }

  private Long earliestRetainedSegment() throws Exception {
    final var method = WOWCache.class.getDeclaredMethod("earliestNotWrittenSegment");
    method.setAccessible(true);
    return (Long) method.invoke(wowCache);
  }

  // Materialized files also have cached barriers above their published extent.
  @Test
  public void materializedMultiSegmentSelectionCopiesEachPageOnce() throws Exception {
    assertMultiSegmentSelectionCopiesEachPageOnce();
  }

  // A locked page with a completed disk copy stays cached but does not stop a higher write.
  @Test
  public void lockedBelowPublishedExtentAllowsBothSelectorsToProgress() throws Exception {
    openLayout31Cache();
    for (int selector = 1; selector <= 2; selector++) {
      final long id = prepareAdmittedPage(9320 + selector);
      flushWithSelector(id, selector);
      cacheUnwrittenImage(id, 1, 119);
      cacheUnwrittenImage(id, 4, 901);
      final var lower = wowCache.loadIfPresent(id, 1, false);
      final long stamp = lower.acquireExclusiveLock();
      try {
        flushWithSelector(id, selector);
        assertEquals(5, wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskExtent());
        final var retained = wowCache.loadIfPresent(id, 1, false);
        assertNotNull(retained);
        retained.decrementReadersReferrer();
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
      } finally {
        lower.releaseExclusiveLock(stamp);
        lower.decrementReadersReferrer();
      }
      flushWithSelector(id, selector);
      assertMaterializedContents(id, 5, Map.of(1, 119, 2, 728, 4, 901));
      wowCache.deleteFile(id);
    }
  }

  // A real page end LSN must be forced before DWL protection, gap/data writes and file force.
  @Test
  public void gapPathPreservesWalDwlDataForceOrder() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var syncField = WOWCache.class.getDeclaredField("callFsync");
    syncField.setAccessible(true);
    syncField.set(wowCache, true);
    final var events = new java.util.ArrayList<String>();
    final var end = new LogSequenceNumber(8, 20);
    final var cached = wowCache.loadIfPresent(fileId, 2, false);
    final var setEnd = CachePointer.class.getDeclaredMethod("setEndLSN", LogSequenceNumber.class);
    setEnd.setAccessible(true);
    setEnd.invoke(cached, end);
    cached.decrementReadersReferrer();
    final var wal = Mockito.spy(writeAheadLog);
    final var forced = new java.util.concurrent.atomic.AtomicBoolean();
    Mockito.doAnswer(invocation -> forced.get() ? end : null).when(wal).getFlushedLsn();
    Mockito.doAnswer(invocation -> {
      events.add("wal");
      forced.set(true);
      return null;
    }).when(wal).flush();
    final var walField = WOWCache.class.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    walField.set(wowCache, wal);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenAnswer(invocation -> {
      assertTrue(events.toString(), forced.get());
      events.add("dwl");
      return new DoubleWriteLog.AppendResult(1L, true, 1L);
    });
    final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
    dwlField.setAccessible(true);
    final var originalDwl = dwlField.get(wowCache);
    dwlField.set(wowCache, dwl);
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    Mockito.doAnswer(invocation -> {
      assertTrue(events.toString(), events.contains("dwl"));
      events.add("data");
      return original.write(invocation.getArgument(0));
    }).when(wrapper).write(Mockito.anyList());
    Mockito.doAnswer(invocation -> {
      assertTrue(events.toString(), events.contains("data"));
      events.add("force");
      original.synch();
      return null;
    }).when(wrapper).synch();
    files.add(fileId, wrapper);
    try {
      flushWithSelector(fileId, 1);
      assertEquals(List.of("wal", "dwl", "data", "data", "data", "force"), events);
    } finally {
      reclaim(files).remove(fileId);
      files.add(fileId, original);
      dwlField.set(wowCache, originalDwl);
    }
  }

  // A store cannot publish its cache entry while a coverage lookup holds the shared file lock.
  @Test
  public void storeWaitsForSharedCoverageLockBeforeCacheInsertion() throws Exception {
    openLayout31Cache();
    final long id = preparePendingPage(92991, null);
    wowCache.close(id, false);
    final int internal = wowCache.internalFileId(id);
    final var pointer = wowCache.loadOrAdd(id, 2, false);
    final var coverage = cachedCoverage();
    final var locksField = CachedPageCoverage.class.getDeclaredField("locks");
    locksField.setAccessible(true);
    @SuppressWarnings("unchecked")
    final var locks = (PartitionedLockManager<Integer>) locksField.get(coverage);
    final var pagesField = WOWCache.class.getDeclaredField("writeCachePages");
    pagesField.setAccessible(true);
    final var pages = (Map<?, ?>) pagesField.get(wowCache);
    final var shared = locks.acquireSharedLock(internal);
    final var started = new CountDownLatch(1);
    final var store = asyncFileExecutor.submit(() -> {
      final long stamp = pointer.acquireExclusiveLock();
      try {
        started.countDown();
        wowCache.store(id, 2, pointer);
      } finally {
        pointer.releaseExclusiveLock(stamp);
      }
    });
    try {
      assertTrue(started.await(10, TimeUnit.SECONDS));
      assertThrows(java.util.concurrent.TimeoutException.class,
          () -> store.get(100, TimeUnit.MILLISECONDS));
      assertFalse(pages.containsKey(new PageKey(internal, 2)));
      assertFalse(coverage.covers(internal, 2, wowCache.lifetimeToken(internal)));
    } finally {
      shared.unlock();
      try {
        awaitLogicalTaskExit(store, "coverage store");
      } finally {
        reclaim(pointer).decrementReadersReferrer();
      }
    }
    assertTrue(pages.containsKey(new PageKey(internal, 2)));
    assertTrue(coverage.covers(internal, 2, wowCache.lifetimeToken(internal)));
  }

  // A lookup waits until the store publishes both the cached image and its coverage.
  @Test
  public void coverageLookupAndStoreShareFilePartition() throws Exception {
    openLayout31Cache();
    final long id = preparePendingPage(9264, null);
    wowCache.close(id, false);
    final int internal = wowCache.internalFileId(id);
    final var pointer = wowCache.loadOrAdd(id, 2, false);
    final var coverage = Mockito.spy(cachedCoverage());
    final var field = WOWCache.class.getDeclaredField("cachedPageCoverage");
    field.setAccessible(true);
    field.set(wowCache, coverage);
    final var entered = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    Mockito.doAnswer(inv -> {
      entered.countDown();
      assertTrue(release.await(10, TimeUnit.SECONDS));
      return inv.callRealMethod();
    }).when(coverage).add(eq(internal), eq(2L), any());
    final var store = asyncFileExecutor.submit(() -> {
      final long stamp = pointer.acquireExclusiveLock();
      try {
        wowCache.store(id, 2, pointer);
      } finally {
        pointer.releaseExclusiveLock(stamp);
      }
    });
    Future<Boolean> lookup = null;
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      final var started = new CountDownLatch(1);
      final var pendingLookup = asyncFileExecutor.submit(() -> {
        started.countDown();
        return coverage.covers(internal, 2, wowCache.lifetimeToken(internal));
      });
      lookup = pendingLookup;
      assertTrue(started.await(10, TimeUnit.SECONDS));
      assertThrows(java.util.concurrent.TimeoutException.class,
          () -> pendingLookup.get(100, TimeUnit.MILLISECONDS));
      release.countDown();
      awaitLogicalTaskExit(store, "coverage store");
      assertTrue(awaitLogicalTaskExit(lookup, "coverage lookup"));
    } finally {
      release.countDown();
      awaitLogicalTaskExit(store, "coverage store");
      if (lookup != null) {
        awaitLogicalTaskExit(lookup, "coverage lookup");
      }
      reclaim(pointer).decrementReadersReferrer();
    }
  }

  private void assertMultiSegmentSelectionCopiesEachPageOnce() throws Exception {
    assertMultiSegmentSelectionCopiesEachPageOnce(false);
  }

  private void assertMultiSegmentSelectionCopiesEachPageOnce(boolean pending) throws Exception {
    openLayout31Cache();
    final long id = pending ? preparePendingPage(9380, null)
        : prepareUnwrittenMaterializedPage(9381);
    cacheUnwrittenImage(id, 0, 100);
    cacheUnwrittenImage(id, 1, 101);
    final var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
    dirtyField.setAccessible(true);
    @SuppressWarnings("unchecked")
    final var dirty = (ConcurrentHashMap<PageKey, LogSequenceNumber>) dirtyField.get(wowCache);
    // Segment 3 selects page 1 and pulls page 0 from newer segment 4 as a barrier.
    dirty.put(new PageKey(wowCache.internalFileId(id), 0), new LogSequenceNumber(4, 10));
    dirty.put(new PageKey(wowCache.internalFileId(id), 2), new LogSequenceNumber(4, 20));
    final var counts = new java.util.HashMap<Long, Integer>();
    final var poolField = WOWCache.class.getDeclaredField("bufferPool");
    poolField.setAccessible(true);
    final var pool = mock(ByteBufferPool.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(bufferPool)));
    poolField.set(wowCache, pool);
    final java.util.function.Function<File, File> counting = original -> {
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      try {
        Mockito.doAnswer(inv -> {
          final List<
              com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                  inv.getArgument(0);
          for (final var buffer : buffers) {
            for (long offset = buffer.first;
                offset < buffer.first + buffer.second.limit(); offset += PAGE_SIZE) {
              counts.merge(offset / PAGE_SIZE, 1, Integer::sum);
            }
          }
          return original.write(buffers);
        }).when(wrapper).write(Mockito.anyList());
      } catch (IOException failure) {
        throw new AssertionError(failure);
      }
      return wrapper;
    };
    final File original = pending ? null : files.remove(id);
    if (pending) {
      wowCache = Mockito.spy(wowCache);
      Mockito.doAnswer(inv -> counting.apply((File) inv.callRealMethod()))
          .when(wowCache).createFileHandle(any(), Mockito.anyInt());
    } else {
      files.add(id, counting.apply(original));
    }
    try {
      final var method = WOWCache.class.getDeclaredMethod(
          "flushWriteCacheFromMinLSN", long.class, long.class, int.class);
      method.setAccessible(true);
      onFlushExecutor(() -> method.invoke(wowCache, 3L, 5L, 100));
      assertEquals(Map.of(0L, 1, 1L, 1, 2L, 1), counts);
      Mockito.verify(pool, Mockito.times(3))
          .acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
      assertNull(earliestRetainedSegment());
      assertTrue(dirty.isEmpty());
      assertMaterializedContents(id, 3, Map.of(0, 100, 1, 101, 2, 728));
    } finally {
      poolField.set(wowCache, bufferPool);
      if (!pending) {
        reclaim(files).remove(id);
        files.add(id, original);
      }
    }
  }

  // A fatal second-file classification drains started data I/O without confirming either image.
  @Test
  public void fatalMultiFileFlushRetainsBothImagesAndRecoveryProtection() throws Exception {
    openLayout31Cache();
    final long firstId = prepareUnwrittenMaterializedPage(9121);
    final long secondId = prepareUnwrittenMaterializedPage();
    wowCache.flush();
    cacheUnwrittenImage(firstId, 2, 101);
    cacheUnwrittenImage(secondId, 2, 202);
    final var chosen = new java.util.concurrent.atomic.AtomicReference<File>();
    final var drained = new java.util.concurrent.atomic.AtomicBoolean();
    final var originals = new java.util.HashMap<Long, File>();
    for (final long fileId : new long[] {firstId, secondId}) {
      final var original = files.remove(fileId);
      originals.put(fileId, original);
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(invocation -> chosen.get() == null || chosen.get() == wrapper)
          .when(wrapper).exists();
      Mockito.doAnswer(invocation -> {
        assertTrue(chosen.compareAndSet(null, wrapper));
        final var result = original.write(invocation.getArgument(0));
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          result.await();
          drained.set(true);
        };
      }).when(wrapper).write(Mockito.anyList());
      files.add(fileId, wrapper);
    }
    try {
      assertThrows(Exception.class, () -> wowCache.flush());
      assertNotNull(chosen.get());
      assertTrue("Started I/O must drain before the fatal future completes", drained.get());
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
      for (final long fileId : new long[] {firstId, secondId}) {
        final var retained = wowCache.loadIfPresent(fileId, 2, false);
        assertNotNull(retained);
        assertEquals(fileId == firstId ? 101 : 202,
            retained.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
        retained.decrementReadersReferrer();
      }
    } finally {
      setCacheField("flushError", null);
      for (final var entry : originals.entrySet()) {
        files.remove(entry.getKey());
        files.add(entry.getKey(), entry.getValue());
      }
    }
  }

  // A listener failure cannot hide fatal non-durable I/O or prevent later listener delivery.
  @Test
  public void throwingListenerCannotTurnFatalNonDurableFlushIntoSuccess() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    for (int page = 3; page < 8; page++) {
      cacheUnwrittenImage(fileId, page, page);
    }
    final var chunkLimit = WOWCache.class.getDeclaredField("chunkSize");
    chunkLimit.setAccessible(true);
    chunkLimit.set(wowCache, 1);
    final var nonDurable = WOWCache.class.getDeclaredField("nonDurableFileIds");
    nonDurable.setAccessible(true);
    nonDurable.set(wowCache, new IntOpenHashSet(new int[] {wowCache.internalFileId(fileId)}));
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    when(wrapper.exists()).thenReturn(false);
    files.add(fileId, wrapper);
    final var reported = new java.util.ArrayList<Throwable>();
    final BackgroundExceptionListener throwing = failure -> {
      throw new IllegalStateException("listener fault");
    };
    final BackgroundExceptionListener observer = reported::add;
    wowCache.addBackgroundExceptionListener(throwing);
    wowCache.addBackgroundExceptionListener(observer);
    try {
      final var failure = assertThrows(Exception.class, () -> wowCache.flush(fileId));
      assertEquals(1, reported.size());
      assertTrue(reported.getFirst() instanceof PageFileFailure);
      assertCause(failure, reported.getFirst());
      assertCause(assertThrows(Exception.class, () -> wowCache.flush(fileId)), reported.getFirst());
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
      Mockito.verify(wrapper).exists();
      Mockito.verify(wrapper, Mockito.never()).write(Mockito.anyList());
      Mockito.verify(wrapper, Mockito.never()).create();
    } finally {
      setCacheField("flushError", null);
      files.remove(fileId);
      wowCache.removeBackgroundExceptionListener(throwing);
      wowCache.removeBackgroundExceptionListener(observer);
      files.add(fileId, original);
    }
  }

  // An ordinary non-durable data error retains the image without latching and permits retry.
  @Test
  public void ordinaryNonDurableWriteFailureRetriesExpectedBytes() throws Exception {
    openLayout31Cache();
    final long fileId = prepareUnwrittenMaterializedPage();
    final var nonDurable = WOWCache.class.getDeclaredField("nonDurableFileIds");
    nonDurable.setAccessible(true);
    nonDurable.set(wowCache, new IntOpenHashSet(new int[] {wowCache.internalFileId(fileId)}));
    final var original = files.remove(fileId);
    final var wrapper = mock(File.class, Mockito.withSettings()
        .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
    Mockito.doThrow(new IOException("ordinary write fault")).when(wrapper).write(Mockito.anyList());
    files.add(fileId, wrapper);
    try {
      wowCache.flush(fileId);
      final var error = WOWCache.class.getDeclaredField("flushError");
      error.setAccessible(true);
      assertNull(error.get(wowCache));
      final var retained = wowCache.loadIfPresent(fileId, 2, false);
      assertNotNull(retained);
      assertEquals(728, retained.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      retained.decrementReadersReferrer();
      Mockito.doAnswer(invocation -> original.write(invocation.getArgument(0)))
          .when(wrapper).write(Mockito.anyList());
      wowCache.flush(fileId);
      assertMaterializedContents(fileId, 3, 2, 728);
      assertNull(error.get(wowCache));
    } finally {
      files.remove(fileId);
      files.add(fileId, original);
    }
  }

  @Test
  public void walSegmentFlushFailsWhenAdmittedFileLosesItsHandle() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9454);
    final var segment = writeAheadLog.begin().getSegment();
    final var id = cacheUnwrittenLogicalImage(identity, new LogSequenceNumber(segment, 10));
    final var handle = files.remove(id);
    final var task = flushExecutor().submit(() -> wowCache.executeFlushTillSegment(segment + 1));
    try {
      final var failure = assertThrows(ExecutionException.class,
          () -> task.get(2, TimeUnit.SECONDS));
      assertTrue(failure.getCause() instanceof PageFileFailure);
      assertSame(failure.getCause(), cacheField("flushError"));
      assertEquals(Long.valueOf(segment), wowCache.getMinimalNotFlushedSegment());
    } finally {
      // Restoring the handle also lets a selector that silently skipped it finish the retry.
      files.add(id, handle);
      try {
        task.get(10, TimeUnit.SECONDS);
      } catch (ExecutionException expected) {
        setCacheField("flushError", null);
      } catch (TimeoutException | InterruptedException unsettled) {
        sharedFixture.abandon();
        throw unsettled;
      }
    }
  }

  private long cacheUnwrittenLogicalImage(PageFileIdentity identity, LogSequenceNumber dirtyLsn)
      throws Exception {
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    files.get(id).reserveSpaceThrough(PAGE_SIZE);
    wowCache.logicalFiles().live(identity.internalId()).extents().allocateThrough(1);
    final var page = wowCache.loadOrAdd(id, 0, false);
    try {
      wowCache.store(id, 0, page);
      wowCache.updateDirtyPagesTable(page, dirtyLsn);
    } finally {
      page.decrementReadersReferrer();
    }
    return id;
  }

  @Test
  public void logicalBlankTaskRethrowsLatchedMissingFileFailure() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9437);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    Files.createFile(path);
    assertTrue(wowCache.admitExpectedFile(identity));
    Files.delete(path);
    try {
      final var task = flushExecutor().submit(new EnsurePageIsValidInFileTask(
          identity.internalId(), 0, wowCache));
      final var failure = assertThrows(ExecutionException.class,
          () -> task.get(10, TimeUnit.SECONDS));
      final var wrapper = failure.getCause();
      assertEquals(StorageException.class, wrapper.getClass());
      assertEquals(PageFileFailure.class, wrapper.getCause().getClass());
      assertSame(cacheField("flushError"), wrapper.getCause());
    } finally {
      Files.createFile(path);
      setCacheField("flushError", null);
    }
  }

  @Test
  public void periodicFastRearmRequiresExclusiveCacheShrink() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9438);
    final var id = prepareUnwrittenLogicalPage(identity);
    storeLogicalImage(id, 1, 119);
    final var lower = wowCache.loadIfPresent(id, 1, false);
    final var stamp = lower.acquireExclusiveLock();
    final var task = mock(PeriodicFlushTask.class);
    final var scheduler = mock(
        com.jetbrains.youtrackdb.internal.common.thread.ScheduledThreadPoolExecutorWithLogging.class);
    when(scheduler.isExecutingOnCurrentThread()).thenReturn(true);
    final var manager = mock(YouTrackDBEnginesManager.class);
    when(manager.getWowCacheFlushExecutor()).thenReturn(scheduler);
    try {
      final var flush = flushExecutor().submit(() -> {
        try (var managers = mockStatic(YouTrackDBEnginesManager.class)) {
          managers.when(YouTrackDBEnginesManager::instance).thenReturn(manager);
          setCacheField("backgroundFlushPaused", false);
          try {
            final long before = wowCache.getExclusiveWriteCachePagesSize();
            assertTrue(before > 0);
            wowCache.executePeriodicFlush(task);
            assertEquals(before, wowCache.getExclusiveWriteCachePagesSize());
            verify(scheduler).schedule(task, PAGES_FLUSH_INTERVAL, TimeUnit.MILLISECONDS);
            verify(scheduler, Mockito.never()).schedule(task, 1, TimeUnit.MILLISECONDS);
          } finally {
            setCacheField("backgroundFlushPaused", true);
          }
        }
        return null;
      });
      awaitLogicalTaskExit(flush, "periodic flush behind locked predecessor");
    } finally {
      // Releasing the lock lets a blocked worker exit. Only recycle the reader if it has exited.
      lower.releaseExclusiveLock(stamp);
      if (!sharedFixture.isAbandoned()) {
        lower.decrementReadersReferrer();
      }
    }

    files.get(id).reserveSpaceThrough(8L * PAGE_SIZE);
    wowCache.logicalFiles().live(identity.internalId()).extents().allocateThrough(8);
    for (int page = 3; page < 8; page++) {
      storeLogicalImage(id, page, page);
    }
    final var originalChunkSize = cacheField("chunkSize");
    try {
      setCacheField("chunkSize", 1);
      Mockito.clearInvocations(scheduler);
      final var flush = flushExecutor().submit(() -> {
        try (var managers = mockStatic(YouTrackDBEnginesManager.class)) {
          managers.when(YouTrackDBEnginesManager::instance).thenReturn(manager);
          setCacheField("backgroundFlushPaused", false);
          try {
            final long before = wowCache.getExclusiveWriteCachePagesSize();
            wowCache.executePeriodicFlush(task);
            final long after = wowCache.getExclusiveWriteCachePagesSize();
            assertTrue(after > 0);
            assertTrue(after < before);
            verify(scheduler).schedule(task, 1, TimeUnit.MILLISECONDS);
          } finally {
            setCacheField("backgroundFlushPaused", true);
          }
        }
        return null;
      });
      awaitLogicalTaskExit(flush, "periodic flush with partial progress");
    } finally {
      if (!sharedFixture.isAbandoned()) {
        setCacheField("chunkSize", originalChunkSize);
      }
    }
  }

  @Test
  public void logicalInventorySnapshotDoesNotExposeAnUnpublishedNativeName() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9439);
    final var id = wowCache.externalFileId(identity.internalId());
    final var name = PageFileNames.layout28(identity);
    Files.createFile(standaloneIdentityPath(identity));
    final var handle = wowCache.createFileHandle(name, identity.internalId());
    handle.open();
    files.add(id, handle);
    try {
      assertNull(wowCache.fileNameById(id));
      assertNull(wowCache.nativeFileNameById(id));
    } finally {
      final var removed = files.remove(id);
      if (removed.isOpen()) {
        removed.close();
      }
    }
    assertTrue(wowCache.admitExpectedFile(identity));
    assertEquals(PageFileNames.layout28DiskName(identity), wowCache.nativeFileNameById(id));
  }

  @Test
  public void logicalLookupRequiresBackingFileAndReturnsImmutableInventory() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9440);
    final var name = PageFileNames.layout28(identity);
    final var path = standaloneIdentityPath(identity);
    Files.createFile(path);
    assertTrue(wowCache.admitExpectedFile(identity));
    final var inventory = wowCache.files();
    Files.delete(path);
    try {
      assertThrows(StorageException.class, () -> wowCache.loadFile(name));
    } finally {
      Files.createFile(path);
    }
    assertThrows(UnsupportedOperationException.class, inventory::clear);
  }

  @Test
  public void logicalFlushLatchesMissingHandleButTerminalCloseToleratesCleanRow()
      throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9454);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    Files.createFile(path);
    assertTrue(wowCache.admitExpectedFile(identity));
    assertTrue(files.close(id));
    files.remove(id);

    try {
      final var failure = assertThrows(WriteCacheException.class, () -> wowCache.flush(id));
      final var reported = failure.getCause().getCause();
      assertEquals(PageFileFailure.class, reported.getClass());
      assertSame(reported, cacheField("flushError"));
    } finally {
      setCacheField("flushError", null);
    }
    assertEquals(0, wowCache.close().length);
    wowCache = null;
    assertTrue(Files.exists(path));
  }

  @Test
  public void layout31StartsAdmitsAndClosesWithoutNameIdMap() throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9443);
    final var path = standaloneIdentityPath(identity);
    final var map = storagePath.resolve("name_id_map_v3.cm");
    wowCache.close();
    Files.delete(map);
    Files.write(path, new byte[PAGE_SIZE]);
    assertFalse(Files.exists(map));
    startLayout31Cache();
    assertFalse(Files.exists(map));
    assertTrue(wowCache.admitExpectedFile(identity));
    assertEquals(1, wowCache.getFilledUpTo(wowCache.externalFileId(identity.internalId())));
    assertFalse(Files.exists(map));
    wowCache.close();
    wowCache = null;
    assertFalse(Files.exists(map));
  }

  @Test
  public void canonicalReregistrationAndColdOpenUseCurrentWrittenExtent() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9444);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    wowCache.loadOrAdd(id, 1, false).decrementReadersReferrer();
    wowCache.flush(id);
    wowCache.loadOrAdd(id, 4, false).decrementReadersReferrer();
    wowCache.flush(id);
    assertEquals(5, wowCache.getFilledUpTo(id));
    assertEquals(5, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    openLayout31Cache();
    assertFalse(wowCache.exists(id));
    assertTrue(wowCache.admitExpectedFile(identity));
    assertEquals(5, wowCache.getFilledUpTo(id));
    assertEquals(5, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    final var last = wowCache.loadOrAdd(id, 4, true);
    assertNotNull(last);
    last.decrementReadersReferrer();
  }

  @Test
  public void orderedRegistrationExpectedFreshOpenFailureStaysUnchecked() throws Exception {
    assertFreshOpenFailure(true);
  }

  @Test
  public void orderedRegistrationRecoveryFreshOpenFailureStaysUnchecked() throws Exception {
    assertFreshOpenFailure(false);
  }

  private void assertFreshOpenFailure(boolean expected) throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9445);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    Files.createDirectory(path);
    try {
      if (expected) {
        assertThrows(StorageException.class, () -> wowCache.admitExpectedFile(identity));
      } else {
        assertThrows(StorageException.class,
            () -> registerRecoveryMode(id, RecoveryFilePermission.OPEN_ONLY));
      }
      assertTrue(Files.isDirectory(path));
      assertNull(files.get(id));
      assertEquals(0, files.openFilesCount());
      assertNull(wowCache.logicalFiles().live(identity.internalId()));
    } finally {
      Files.delete(reclaim(path));
    }
  }

  @Test
  public void logicalGrowthRejectsStaleExternalIdWithoutMutatingTheAdmittedFile()
      throws Exception {
    assertDeadlines(deadlineWorker(90, TimeUnit.SECONDS), null);
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9456);
    final long id = createEmptyPageFile(identity);
    final long staleId = id ^ (1L << Integer.SIZE);
    assertNull(files.get(staleId));
    final var scheduler = mock(
        com.jetbrains.youtrackdb.internal.common.thread.ScheduledThreadPoolExecutorWithLogging.class);
    final var manager = mock(YouTrackDBEnginesManager.class);
    when(manager.getWowCacheFlushExecutor()).thenReturn(scheduler);
    try (var managers = mockStatic(YouTrackDBEnginesManager.class)) {
      managers.when(YouTrackDBEnginesManager::instance).thenReturn(manager);
      final var failure = assertThrows(StorageException.class,
          () -> wowCache.loadOrAdd(staleId, 0, false).decrementReadersReferrer());
      assertTrue(failure.getMessage(),
          failure.getMessage().contains("Missing materialized file " + identity.internalId()));
    }
    verify(scheduler, Mockito.never()).submit(any(EnsurePageIsValidInFileTask.class));
    assertEquals(0, files.get(id).getFileSize());
    assertEquals(0, Files.size(standaloneIdentityPath(identity)));
    assertEquals(0, wowCache.getFilledUpTo(id));
  }

  @Test
  public void logicalGrowthSubmitsBlankTasksBeforePublishingAllocation() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9455);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    final var executor = flushExecutor();
    final var scheduler = mock(
        com.jetbrains.youtrackdb.internal.common.thread.ScheduledThreadPoolExecutorWithLogging.class);
    final var manager = mock(YouTrackDBEnginesManager.class);
    when(manager.getWowCacheFlushExecutor()).thenReturn(scheduler);
    final var submitted = new AtomicInteger();
    when(scheduler.submit(Mockito.any(EnsurePageIsValidInFileTask.class))).thenAnswer(call -> {
      assertEquals(0, wowCache.getFilledUpTo(id));
      submitted.incrementAndGet();
      return executor.submit(call.<Runnable>getArgument(0));
    });
    try (var managers = mockStatic(YouTrackDBEnginesManager.class)) {
      managers.when(YouTrackDBEnginesManager::instance).thenReturn(manager);
      wowCache.loadOrAdd(id, 2, false).decrementReadersReferrer();
    }
    assertEquals(3, submitted.get());
    assertEquals(3, wowCache.getFilledUpTo(id));
    wowCache.flush(id);
    assertEquals(3, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
  }

  @Test
  public void logicalGrowerDoesNotBlockAnotherGrower() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9446);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    final var original = files.remove(id);
    final var entered = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(original));
    Mockito.doAnswer(call -> {
      entered.countDown();
      assertTrue(release.await(10, TimeUnit.SECONDS));
      original.reserveSpaceThrough(call.getArgument(0));
      return null;
    }).when(wrapper).reserveSpaceThrough(4L * PAGE_SIZE);
    files.add(id, wrapper);
    final var first = asyncFileExecutor.submit(() -> {
      wowCache.loadOrAdd(id, 3, false).decrementReadersReferrer();
      return null;
    });
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      final var second = asyncFileExecutor.submit(() -> {
        wowCache.loadOrAdd(id, 6, false).decrementReadersReferrer();
        return null;
      });
      try {
        second.get(10, TimeUnit.SECONDS);
        assertEquals(7, wowCache.getFilledUpTo(id));
      } finally {
        release.countDown();
        second.get(10, TimeUnit.SECONDS);
      }
    } finally {
      release.countDown();
      first.get(10, TimeUnit.SECONDS);
    }
    assertEquals(7L * PAGE_SIZE, original.getFileSize());
    wowCache.flush(id);
  }

  @Test
  public void orderedRegistrationInterruptedWaiterKeepsRealStepAndPublishedHandle()
      throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9447);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    final var bytes = new byte[PAGE_SIZE];
    bytes[bytes.length - 1] = 42;
    Files.write(path, bytes);
    assertInterruptedRegistration(identity, false, null);
    assertInterruptedRegistrationPublished(identity, id, path, bytes);

    reclaim(wowCache).deleteFile(id);
    int component = 9426;
    for (final var permission : RecoveryFilePermission.values()) {
      final var recovered = new PageFileIdentity(PageFileRole.RECORD_DATA, component++);
      final var recoveredId = wowCache.externalFileId(recovered.internalId());
      final var recoveredPath = standaloneIdentityPath(recovered);
      Files.write(recoveredPath, bytes);
      assertInterruptedRegistration(recovered, false, permission);
      assertInterruptedRegistrationPublished(recovered, recoveredId, recoveredPath, bytes);
      reclaim(wowCache).deleteFile(recoveredId);
    }
  }

  private void assertInterruptedRegistrationPublished(PageFileIdentity identity, long id, Path path,
      byte[] bytes) throws IOException {
    assertEquals(1, files.openFilesCount());
    assertRegistrationPathCount(1);
    assertNotNull(files.get(id));
    assertTrue(files.get(id).isOpen());
    assertNotNull(wowCache.logicalFiles().live(identity.internalId()));
    assertEquals(1, wowCache.getFilledUpTo(id));
    assertArrayEquals(bytes, Files.readAllBytes(path));
  }

  @Test
  public void orderedRegistrationInterruptedRecoveryReportsCheckedFailureAfterRealOpenFails()
      throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9427);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    Files.createDirectory(path);
    try {
      assertInterruptedRegistration(identity, true, RecoveryFilePermission.OPEN_ONLY);
      assertTrue(Files.isDirectory(path));
      assertRegistrationPathCount(1);
      assertNull(files.get(id));
      assertEquals(0, files.openFilesCount());
      assertNull(wowCache.logicalFiles().live(identity.internalId()));
    } finally {
      Files.delete(reclaim(path));
    }
  }

  @Test(timeout = 60_000)
  public void orderedDirectCreationInterruptedWaiterKeepsNewFileOrReportsOpenFailure()
      throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9442);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    for (final var permission : creatingPermissions()) {
      assertInterruptedRegistration(identity, false, permission);
      assertEquals(1, files.openFilesCount());
      assertRegistrationPathCount(1);
      assertTrue(files.get(id).isOpen());
      assertArrayEquals(new byte[0], Files.readAllBytes(path));
      reclaim(wowCache).deleteFile(id);
      Files.createDirectory(path);
      try {
        assertInterruptedRegistration(identity, true, permission);
        assertTrue(Files.isDirectory(path));
        assertNull(files.get(id));
        assertEquals(0, files.openFilesCount());
      } finally {
        Files.delete(reclaim(path));
      }
    }
  }

  private void assertInterruptedRegistration(PageFileIdentity identity, boolean failedOpen,
      RecoveryFilePermission permission) throws Exception {
    if (!Mockito.mockingDetails(wowCache).isSpy()) {
      wowCache = Mockito.spy(wowCache);
    }
    final var id = wowCache.externalFileId(identity.internalId());
    final var permitAdmission = new CountDownLatch(1);
    final var predecessorEntered = new CountDownLatch(1);
    final var enteredWait = new CountDownLatch(1);
    final var enteredRetry = new CountDownLatch(1);
    final var caller = new AtomicReference<Thread>();
    final var observedInterrupt = new AtomicReference<InterruptedException>();
    final var realStep = new AtomicReference<java.util.concurrent.Future<?>>();
    final Answer<Future<?>> observeStep = call -> {
      final var real = (java.util.concurrent.Future<?>) call.callRealMethod();
      realStep.set(real);
      final var observed = mock(java.util.concurrent.Future.class,
          AdditionalAnswers.delegatesTo(real));
      Mockito.doAnswer(get -> {
        if (observedInterrupt.get() == null) {
          enteredWait.countDown();
        } else {
          enteredRetry.countDown();
        }
        try {
          return real.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interruption) {
          observedInterrupt.set(interruption);
          throw interruption;
        }
      }).when(observed).get();
      return observed;
    };
    if (permission == null) {
      Mockito.doAnswer(observeStep).when(wowCache).submitRegistrationStep(identity);
    } else {
      Mockito.doAnswer(observeStep).when(wowCache).submitRegistrationStep(identity, permission);
    }
    final var predecessor = flushExecutor().submit(() -> {
      predecessorEntered.countDown();
      assertTrue(permitAdmission.await(10, TimeUnit.SECONDS));
      return null;
    });
    Future<IOException> admission = null;
    final IOException report;
    try {
      assertTrue(predecessorEntered.await(10, TimeUnit.SECONDS));
      admission = asyncFileExecutor.submit(() -> {
        caller.set(Thread.currentThread());
        try {
          final var failure = assertThrows(IOException.class,
              () -> registerForAdmission(id, permission));
          assertTrue(Thread.currentThread().isInterrupted());
          return failure;
        } finally {
          Thread.interrupted();
        }
      });
      assertTrue(enteredWait.await(10, TimeUnit.SECONDS));
      caller.get().interrupt();
      assertTrue(enteredRetry.await(10, TimeUnit.SECONDS));
      assertFalse(realStep.get().isDone());
      final var lock = (ReadersWriterSpinLock) cacheField("filesLock");
      if (lock.tryAcquireReadLock(TimeUnit.MILLISECONDS.toNanos(100))) {
        lock.releaseReadLock();
        throw new AssertionError("Interrupted admission released filesLock before completion");
      }
      assertFalse(admission.isDone());
    } finally {
      permitAdmission.countDown();
      try {
        awaitLogicalTaskExit(predecessor, "registration predecessor");
      } finally {
        report = admission == null ? null : awaitLogicalTaskExit(admission, "admission caller");
      }
    }
    assertNotNull(report);
    assertSame(observedInterrupt.get(), report.getCause());
    final var real = realStep.get();
    assertFalse(real.isCancelled());
    if (failedOpen) {
      final var cause = assertThrows(ExecutionException.class,
          () -> awaitLogicalTaskExit(real, "registration step")).getCause();
      assertTrue(cause instanceof StorageException);
      assertEquals(1, report.getSuppressed().length);
      assertSame(cause, report.getSuppressed()[0]);
    } else {
      assertEquals(Boolean.TRUE, awaitLogicalTaskExit(real, "registration step"));
    }
  }

  @Test(timeout = 60_000)
  public void orderedCreatingFormsPreserveFreshCreateAndOpenFailureTypes() throws Exception {
    openLayout31Cache();
    final long id = wowCache.externalFileId(
        new PageFileIdentity(PageFileRole.RECORD_DATA, 9443).internalId());
    final int internal = wowCache.internalFileId(id);
    final var path = standaloneIdentityPath(id);
    // An absent target below a regular file fails at the real create operation.
    final var parent = Files.createTempFile(storagePath, "blocked-parent", ".tmp");
    final var absent = parent.resolve(path.getFileName());
    final var originalRoot = storagePath;
    try {
      for (final var permission : creatingPermissions()) {
        setCacheField("storagePath", parent);
        assertFalse(Files.exists(absent));
        assertThrows(IOException.class, () -> registerRecoveryMode(id, permission));
        assertFalse(Files.exists(absent));
        setCacheField("storagePath", originalRoot);
        Files.createDirectory(path);
        try {
          assertThrows(StorageException.class, () -> registerRecoveryMode(id, permission));
          assertTrue(Files.isDirectory(path));
          assertNull(files.get(id));
          assertEquals(0, files.openFilesCount());
          assertNull(wowCache.logicalFiles().live(internal));
        } finally {
          Files.delete(reclaim(path));
        }
      }
    } finally {
      setCacheField("storagePath", originalRoot);
      Files.delete(reclaim(parent));
    }
  }

  @Test(timeout = 60_000)
  public void orderedCreatingFormsKeepFreshTrackerResetAndStartupPreservation() throws Exception {
    openLayout31Cache();
    int component = 9444;
    final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
    for (final var permission : creatingPermissions()) {
      for (final boolean preserving : List.of(false, true)) {
        final long id = wowCache.externalFileId(
            new PageFileIdentity(PageFileRole.RECORD_DATA, component++).internalId());
        final int internal = wowCache.internalFileId(id);
        tracker.mark(internal, 7);
        if (preserving) {
          wowCache.beginStartupReplayPreservation();
        }
        try {
          assertTrue(registerRecoveryMode(id, permission));
          final var handle = files.get(id);
          assertNotNull(handle);
          assertTrue(registerRecoveryMode(id, permission));
          assertSame(handle, files.get(id));
          assertEquals(1, files.openFilesCount());
          assertRegistrationPathCount(1);
          assertArrayEquals(new byte[0],
              Files.readAllBytes(standaloneIdentityPath(id)));
          assertEquals(permission == RecoveryFilePermission.RESTORE && !preserving
              ? List.of() : List.of(7L), changedPages(tracker, internal));
        } finally {
          if (preserving) {
            wowCache.endStartupReplayPreservation();
          }
          reclaim(wowCache).deleteFile(id);
        }
      }
    }
  }

  @Test
  public void orderedCreatingFormsRefuseTransientMissOfPublishedHandle() throws Exception {
    openLayout31Cache();
    assertCreatingFormsRefusePublishedMiss(false);
  }

  @Test
  public void orderedCreatingFormsRefuseMissingPathWithoutClosingPublishedHandle()
      throws Exception {
    openLayout31Cache();
    assertCreatingFormsRefusePublishedMiss(true);
  }

  private void assertCreatingFormsRefusePublishedMiss(boolean movePath) throws Exception {
    wowCache = Mockito.spy(wowCache);
    int component = 9460;
    for (final var permission : creatingPermissions()) {
      final long id = preparePendingPage(component++, null);
      final int internal = wowCache.internalFileId(id);
      Mockito.doAnswer(call -> Mockito.spy((AsyncFile) call.callRealMethod()))
          .when(wowCache).createFileHandle(any(), eq(internal));
      flushWithSelector(id, 1);
      assertPendingFileWritten(id, 1);
      final var handle = (AsyncFile) files.get(id);
      final var path = pendingPath(id);
      final var bytes = Files.readAllBytes(path);
      final var state = wowCache.logicalFiles().live(internal);
      assertTrue(state.diskPresent());
      assertEquals(3, state.diskExtent());

      // Keep a newer cached image and retained content without changing the written extent.
      cacheUnwrittenImage(id, 2, 729);
      final var cached = wowCache.loadIfPresent(id, 2, false);
      assertNotNull(cached);
      try {
        final var retention = pageRetentionState();
        onFlushExecutor(() -> retention.appendSucceeded(cached, 1L, true));
        assertRetainedSegments(Set.of(1L));
        assertTrue(retention.hasRetainedContents(id));
        final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
        tracker.mark(internal, 19);
        assertEquals(List.of(2L, 19L), changedPages(tracker, internal));

        Mockito.clearInvocations(wowCache, handle);
        if (movePath) {
          final var aside = path.resolveSibling(path.getFileName() + ".aside");
          Files.move(path, aside);
          try {
            assertFalse(Files.exists(path));
            assertPublishedMissRefused(id, permission);
            assertFalse(Files.exists(path));
            assertTrue(handle.isOpen());
          } finally {
            Files.move(aside, path);
          }
        } else {
          // Only the first probe misses. A second probe would see the real file.
          Mockito.doReturn(false).doCallRealMethod().when(handle).exists();
          assertPublishedMissRefused(id, permission);
        }
        Mockito.verify(handle).exists();
        assertSame(handle, files.get(id));
        assertTrue(handle.isOpen());
        assertSame(state, wowCache.logicalFiles().live(internal));
        assertEquals(3, state.diskExtent());
        assertEquals(3, state.logicalExtent());
        assertArrayEquals(bytes, Files.readAllBytes(path));
        assertEquals(List.of(2L, 19L), changedPages(tracker, internal));
        assertRetainedSegments(Set.of(1L));
        assertTrue(retention.hasRetainedContents(id));
        final var after = wowCache.loadIfPresent(id, 2, false);
        assertNotNull(after);
        try {
          assertSame(cached, after);
          assertEquals(729, after.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
        } finally {
          after.decrementReadersReferrer();
        }
        assertNull(cacheField("flushError"));

        for (final boolean expected : List.of(false, true)) {
          Mockito.doReturn(false).doCallRealMethod().when(handle).exists();
          assertFalse(expected ? registerOpenOnly(id)
              : wowCache.resolveRecoveryFile(null, id, RecoveryFilePermission.OPEN_ONLY));
        }
        assertTrue(registerRecoveryMode(id, permission));
        assertSame(handle, files.get(id));
        assertTrue(handle.isOpen());
        assertSame(state.extents(), wowCache.logicalFiles().live(internal).extents());
        assertEquals(1, files.openFilesCount());
        assertArrayEquals(bytes, Files.readAllBytes(path));
        Mockito.verify(wowCache, Mockito.never()).createFileHandle(any(), eq(internal));
        Mockito.verify(handle, Mockito.never()).create();
        Mockito.verify(handle, Mockito.never()).open();
        Mockito.verify(handle, Mockito.never()).shrink(Mockito.anyLong());
        Mockito.verify(handle, Mockito.never()).close();
        Mockito.verify(handle, Mockito.never()).closeAfterFailedCreate();
      } finally {
        cached.decrementReadersReferrer();
        reclaim(wowCache).deleteFile(id);
      }
    }
  }

  private void assertPublishedMissRefused(long id, RecoveryFilePermission permission) {
    final var refusal = assertThrows("A missed probe must not authorize creation on a live handle",
        IOException.class, () -> registerRecoveryMode(id, permission));
    assertTrue(refusal.getMessage().contains("Registered page file is not visible"));
  }

  @Test
  public void orderedDeletePreservesReplayMarksAndBatchesRegistryWrite() throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9417);
    final int internal = wowCache.internalFileId(id);
    wowCache.beginStartupReplayPreservation();
    final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
    tracker.mark(internal, 1);
    final var marks = tracker.beginBackup();
    final var readCache =
        mock(com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache.class);
    Mockito.doAnswer(call -> {
      wowCache.deleteFile(id);
      assertFalse(wowCache.isNonDurable(id));
      assertEquals(new IntOpenHashSet(new int[] {internal}), savedRegistry());
      return null;
    }).when(readCache).deleteFile(id, wowCache);
    try {
      assertEquals(new IntOpenHashSet(new int[] {internal}),
          reclaim(wowCache).deleteNonDurableFilesOnRecovery(readCache));
    } finally {
      wowCache.endStartupReplayPreservation();
    }
    assertTrue(savedRegistry().isEmpty());
    final var pages = new java.util.ArrayList<Long>();
    marks.pages().forEachCandidate(internal, pages::add);
    assertEquals(List.of(1L), pages);
  }

  @Test
  public void concurrentStoreWinsBeforeBlankAbsenceCheck() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9448);
    final var id = prepareUnwrittenLogicalPage(identity);
    wowCache = Mockito.spy(wowCache);
    final var beforeLock = new CountDownLatch(1);
    final var proceed = new CountDownLatch(1);
    Mockito.doAnswer(call -> {
      beforeLock.countDown();
      assertTrue(proceed.await(10, TimeUnit.SECONDS));
      return null;
    }).when(wowCache).beforeBlankPageLock();
    final var future = flushExecutor().submit(
        new EnsurePageIsValidInFileTask(identity.internalId(), 0, wowCache));
    try {
      assertTrue(beforeLock.await(10, TimeUnit.SECONDS));
      storeLogicalImage(id, 0, 153);
    } finally {
      proceed.countDown();
      awaitLogicalTaskExit(future, "blank-page absence check");
    }
    assertEquals(0, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    wowCache.flush(id);
    assertMaterializedLogicalContents(identity, 3, Map.of(0, 153, 2, 728));
  }

  @Test
  public void failedBatchWriteKeepsExtentAndChangedImage() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9449);
    final var id = prepareUnwrittenLogicalPage(identity);
    final var original = files.remove(id);
    final var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(original));
    Mockito.doAnswer(call -> {
      final List<
          com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> batch =
              call.getArgument(0);
      if (batch.getFirst().first < 2L * PAGE_SIZE) {
        return original.write(batch);
      }
      return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
        throw new IllegalStateException("injected batch failure");
      };
    }).when(wrapper).write(Mockito.anyList());
    files.add(id, wrapper);
    try {
      assertThrows(WriteCacheException.class, () -> wowCache.flush(id));
      assertEquals(0, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
      assertLogicalImage(id, 2, 728);
    } finally {
      files.remove(id);
      files.add(id, original);
      wowCache.flush(id);
    }
  }

  /** Every background selector persists a read-owned barrier without rewriting pages. */
  @Test
  public void backgroundSelectorsFlushReadCachedBarrierWithoutRewritingUpperPage()
      throws Exception {
    openLayout31Cache();
    for (int selector = 1; selector <= 3; selector++) {
      final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9450 + selector);
      final var id = prepareUnwrittenLogicalPage(identity);
      storeLogicalImage(id, 1, 119);
      final var lower = wowCache.loadIfPresent(id, 1, false);
      final var original = files.remove(id);
      final var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(original));
      files.add(id, wrapper);
      try {
        flushLogicalSelector(selector);
        assertMaterializedLogicalContents(identity, 3, Map.of(1, 119, 2, 728));
        Mockito.clearInvocations(wrapper);
        flushLogicalSelector(selector);
        verify(wrapper, Mockito.never()).write(Mockito.anyList());

        final var segment = writeAheadLog.begin().getSegment();
        final var segmentFlush =
            flushExecutor().submit(() -> wowCache.executeFlushTillSegment(segment + 1));
        awaitLogicalTaskExit(segmentFlush, "segment flush after background selector " + selector);
        verify(wrapper, Mockito.never()).write(Mockito.anyList());
      } finally {
        if (!sharedFixture.isAbandoned()) {
          lower.decrementReadersReferrer();
          files.remove(id);
          files.add(id, original);
          wowCache.deleteFile(id);
        }
      }
    }
  }

  private void flushLogicalSelector(int selector) throws Exception {
    final var segment = writeAheadLog.begin().getSegment();
    final var future = flushExecutor().submit(() -> {
      if (selector == 1) {
        final var flush = WOWCache.class.getDeclaredMethod("flushExclusiveWriteCache",
            CountDownLatch.class, long.class);
        flush.setAccessible(true);
        flush.invoke(wowCache, null, 100L);
      } else if (selector == 2) {
        final var flush = WOWCache.class.getDeclaredMethod("flushWriteCacheFromMinLSN",
            long.class, long.class, int.class);
        flush.setAccessible(true);
        wowCache.executeFindDirtySegment();
        flush.invoke(wowCache, segment, segment + 1, 100);
      } else {
        setCacheField("backgroundFlushPaused", false);
        try {
          // Re-armed tasks are no-ops so only this cycle accesses the fixture.
          wowCache.executePeriodicFlush(mock(PeriodicFlushTask.class));
        } finally {
          setCacheField("backgroundFlushPaused", true);
        }
      }
      return null;
    });
    awaitLogicalTaskExit(future, "background selector " + selector);
  }

  private <T> T awaitLogicalTaskExit(Future<T> task, String step) throws ExecutionException {
    try {
      return task.get(10, TimeUnit.SECONDS);
    } catch (TimeoutException | InterruptedException | CancellationException unsettled) {
      // ExecutionException confirms exit. A failed wait or cancellation does not.
      sharedFixture.abandon();
      if (unsettled instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new AssertionError("Cannot confirm exit of " + step + ". Cache fixture abandoned.",
          unsettled);
    }
  }

  private void assertMaterializedLogicalContents(PageFileIdentity identity, int pages,
      Map<Integer, Integer> values) throws IOException {
    assertEquals(pages, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    final var bytes = Files.readAllBytes(standaloneIdentityPath(identity));
    assertEquals(pages * PAGE_SIZE, bytes.length);
    final var id = wowCache.externalFileId(identity.internalId());
    for (int index = 0; index < pages; index++) {
      final var raw = ByteBuffer.wrap(bytes, index * PAGE_SIZE, PAGE_SIZE)
          .slice().order(ByteOrder.nativeOrder());
      assertEquals("magic page " + index, WOWCache.MAGIC_NUMBER_WITH_CHECKSUM, raw.getLong(0));
      final var crc = new CRC32();
      crc.update(raw.duplicate().position(WOWCache.CHECKSUM_OFFSET + Integer.BYTES));
      assertEquals("checksum page " + index, (int) crc.getValue(),
          raw.getInt(WOWCache.CHECKSUM_OFFSET));
      if (!values.containsKey(index)) {
        assertEquals("blank LSN page " + index, new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(raw));
      }
      final int expected = values.getOrDefault(index, 0);
      assertEquals("raw payload page " + index, expected,
          raw.getInt(DurablePage.NEXT_FREE_POSITION));
      assertLogicalImage(id, index, expected);
    }
  }

  private long prepareUnwrittenLogicalPage(PageFileIdentity identity) throws Exception {
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    files.get(id).reserveSpaceThrough(3L * PAGE_SIZE);
    wowCache.logicalFiles().live(identity.internalId()).extents().allocateThrough(3);
    storeLogicalImage(id, 2, 728);
    return id;
  }

  private void storeLogicalImage(long id, int pageIndex, int value) throws Exception {
    final var pointer = wowCache.loadOrAdd(id, pageIndex, false);
    final var stamp = pointer.acquireExclusiveLock();
    try {
      pointer.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, value);
      wowCache.updateDirtyPagesTable(pointer,
          new LogSequenceNumber(writeAheadLog.begin().getSegment(), 10));
      wowCache.store(id, pageIndex, pointer);
    } finally {
      pointer.releaseExclusiveLock(stamp);
      pointer.decrementReadersReferrer();
    }
  }

  private void assertLogicalImage(long id, int pageIndex, int value) throws IOException {
    final var pointer = wowCache.loadIfPresent(id, pageIndex, true);
    assertNotNull(pointer);
    try {
      assertEquals(value, pointer.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
    } finally {
      pointer.decrementReadersReferrer();
    }
  }

  /** Existing bytes are admitted on the flush executor without creating or truncating a file. */
  @Test
  public void orderedRegistrationOpensFreshExistingFilesOnCommitExecutorThread() throws Exception {
    openLayout31Cache();
    final var commitThread = flushExecutor().submit(Thread::currentThread)
        .get(10, TimeUnit.SECONDS);
    final var openThread = new AtomicReference<Thread>();
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(call -> {
      final var handle = Mockito.spy((File) call.callRealMethod());
      Mockito.doAnswer(open -> {
        openThread.set(Thread.currentThread());
        return open.callRealMethod();
      }).when(handle).open();
      return handle;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());

    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9432);
    final var id = wowCache.externalFileId(identity.internalId());
    final var bytes = new byte[PAGE_SIZE];
    bytes[bytes.length - 1] = 42;
    final var path = standaloneIdentityPath(identity);
    Files.write(path, bytes);
    assertTrue(wowCache.admitExpectedFile(identity));
    assertSame("Fresh file must open on the commitExecutor() thread", commitThread,
        openThread.get());
    assertTrue(files.get(id).isOpen());
    assertEquals(1, wowCache.getFilledUpTo(id));
    assertEquals(1, files.openFilesCount());
    assertRegistrationPathCount(1);
    assertArrayEquals(bytes, Files.readAllBytes(path));
    assertTrue(wowCache.admitExpectedFile(identity));
    assertEquals(1, files.openFilesCount());

    int component = 9433;
    for (final var permission : RecoveryFilePermission.values()) {
      final var recoveryIdentity = new PageFileIdentity(PageFileRole.RECORD_DATA, component++);
      final var recoveryId = wowCache.externalFileId(recoveryIdentity.internalId());
      final var recoveryPath = standaloneIdentityPath(recoveryIdentity);
      final int count = files.openFilesCount() + 1;
      Files.write(recoveryPath, bytes);
      final var marks = permission == RecoveryFilePermission.OPEN_ONLY
          ? new TrackerMarks(recoveryId, List.of(7L)) : null;
      openThread.set(null);
      assertTrue(registerRecoveryMode(recoveryId, permission));
      if (marks != null) {
        marks.assertRetained(true);
      }
      assertSame("Fresh file must open on the commitExecutor() thread", commitThread,
          openThread.get());
      assertTrue(files.get(recoveryId).isOpen());
      assertEquals(1, wowCache.getFilledUpTo(recoveryId));
      assertEquals(count, files.openFilesCount());
      assertRegistrationPathCount(count);
      assertArrayEquals(bytes, Files.readAllBytes(recoveryPath));
    }
  }

  private void assertRegistrationPathCount(int count) throws IOException {
    try (var paths = Files.list(storagePath)) {
      assertEquals(count, paths.map(candidate -> candidate.getFileName().toString())
          .filter(name -> name.startsWith("ytdb-p28-") && name.endsWith(".pcl")).count());
    }
  }

  /** The executor must refuse recursive admission before it acquires the cache lock. */
  @Test
  public void orderedRegistrationRejectsCommitExecutorThreadBeforeLockAndSubmission()
      throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9425);
    wowCache = Mockito.spy(wowCache);
    // A missing recursive-call guard must not enqueue work on the executor waiting for it.
    Mockito.doThrow(new AssertionError("Recursive admission attempted submission"))
        .when(wowCache).submitRegistrationStep(any());
    Mockito.doThrow(new AssertionError("Recursive recovery attempted submission"))
        .when(wowCache).submitRegistrationStep(any(), any());
    final var id = wowCache.externalFileId(identity.internalId());
    final var lock = (ReadersWriterSpinLock) cacheField("filesLock");
    lock.acquireWriteLock();
    try {
      final var task = flushExecutor().submit(() -> {
        assertTrue(assertThrows(IOException.class, () -> wowCache.admitExpectedFile(identity))
            .getMessage().contains("commitExecutor() thread"));
        for (final var permission : RecoveryFilePermission.values()) {
          assertTrue(assertThrows(IOException.class, () -> registerRecoveryMode(id, permission))
              .getMessage().contains("commitExecutor() thread"));
        }
        return null;
      });
      awaitLogicalTaskExit(task, "admission rejection before taking filesLock");
    } finally {
      lock.releaseWriteLock();
    }
    Mockito.verify(wowCache, Mockito.never()).submitRegistrationStep(any());
    Mockito.verify(wowCache, Mockito.never()).submitRegistrationStep(any(), any());
    assertNull(files.get(id));
  }

  // Written extent gates reads without size queries. A failed read within that extent is an error.
  @Test
  public void logicalReadUsesWrittenExtentWithoutSizeQueriesAndPreservesReadErrors()
      throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9101);
    final var fileId = wowCache.externalFileId(identity.internalId());
    final var file = mock(File.class);
    when(file.isOpen()).thenReturn(true);
    when(file.exists()).thenReturn(true);
    when(file.getName()).thenReturn(PageFileNames.layout28DiskName(identity));
    files.add(fileId, file);
    wowCache.logicalFiles().register(PageFileNames.layout28(identity), identity.internalId(),
        false, 3, 1, true);
    assertEquals(3, wowCache.getFilledUpTo(fileId));
    final var page = wowCache.load(fileId, 0, new ModifiableBoolean(), false);
    assertNotNull(page);
    page.decrementReadersReferrer();
    assertNull(wowCache.loadIfPresent(fileId, 1, false));
    wowCache.loadOrAdd(fileId, 2, false).decrementReadersReferrer();
    Mockito.doThrow(new IOException("lost materialized page"))
        .when(file).read(eq(0L), any(ByteBuffer.class), eq(true));
    assertThrows(IOException.class, () -> wowCache.loadOrAdd(fileId, 0, false));
    Mockito.verify(file, Mockito.never()).getFileSize();
    Mockito.verify(file, Mockito.never()).getUnderlyingFileSize();
  }

  /** Layout 31 ignores legacy live and negative map records until explicit admission. */
  @Test
  public void layout31ColdOpenDoesNotHydrateMapInventory() throws Exception {
    openLayout31Cache();
    final var live = new PageFileIdentity(PageFileRole.RECORD_DATA, 44);
    final var deleted = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 42);
    final var booked = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 43);
    final var deletedName = PageFileNames.layout28(deleted);
    final var bookedName = PageFileNames.layout28(booked);
    final var liveName = PageFileNames.layout28(live);
    final long deletedId = wowCache.addFile(deletedName, deleted.internalId());
    reclaim(wowCache).deleteFile(deletedId);
    wowCache.bookFileId(bookedName, booked.internalId(), false);
    final long liveId = createEmptyPageFile(live);
    // Seed independent stale live evidence so cold open must not install its handle.
    StorageBirthTestSupport.seedNameIdMap(wowCache, liveName, live.internalId(),
        PageFileNames.layout28DiskName(live));
    StorageBirthTestSupport.seedNameIdMap(wowCache, deletedName, -deleted.internalId(), "");
    assertEquals(Set.of(deletedName, bookedName), new HashSet<>(wowCache.deletedFiles()));
    // Booking is session-only. Seed the negative record that an ordinary close would persist.
    final var bookedRecord = new NameFileIdEntry(bookedName, -booked.internalId(), bookedName);
    StorageBirthTestSupport.seedNameIdMap(wowCache, bookedName, -booked.internalId(), bookedName);
    final var map = storagePath.resolve("name_id_map_v3.cm");
    final var reader = WOWCache.class.getDeclaredMethod("readNextNameIdEntryV3", FileChannel.class);
    reader.setAccessible(true);
    try (var channel = FileChannel.open(map)) {
      NameFileIdEntry last = null;
      NameFileIdEntry entry;
      while ((entry = (NameFileIdEntry) reader.invoke(wowCache, channel)) != null) {
        last = entry;
      }
      assertEquals(bookedRecord, last);
    }

    final var bytes = Files.readAllBytes(map);
    assertTrue(bytes.length > 0);
    reclaim(wowCache).close();
    assertArrayEquals(bytes, Files.readAllBytes(map));
    startLayout31Cache();
    assertTrue(wowCache.admitExpectedFile(live));
    assertArrayEquals(bytes, Files.readAllBytes(map));
    wowCache.close();
    assertArrayEquals(bytes, Files.readAllBytes(map));
    startLayout31Cache();
    assertTrue(wowCache.files().isEmpty());
    assertTrue(wowCache.deletedFiles().isEmpty());
    assertNull(wowCache.registeredFileId(PageFileNames.layout28(deleted)));
    assertNull(wowCache.registeredFileId(bookedName));
    assertNull(wowCache.registeredFileId(PageFileNames.layout28(live)));
    assertFalse(wowCache.exists(liveId));
    // Inventory alone cannot show whether legacy replay opened the persisted live file.
    assertEquals(0, files.openFilesCount());
    assertNull(files.get(liveId));
    assertThrows(StorageException.class, () -> wowCache.loadFile(PageFileNames.layout28(live)));
    assertFalse(wowCache.admitExpectedFile(deleted));
    assertTrue(wowCache.admitExpectedFile(live));
    assertEquals(Map.of(PageFileNames.layout28(live), liveId), wowCache.files());
    assertTrue(wowCache.exists(liveId));
    assertTrue(wowCache.exists(PageFileNames.layout28(live)));
    assertEquals(liveId, wowCache.loadFile(PageFileNames.layout28(live)));
    assertEquals(liveId, wowCache.fileIdByName(PageFileNames.layout28(live)));
    assertEquals(PageFileNames.layout28(live), wowCache.fileNameById(liveId));
    assertArrayEquals(bytes, Files.readAllBytes(map));
  }

  /** Crash-style layout 31 reopen ignores an appended tombstone and permits explicit booking. */
  @Test
  public void layout31CrashReopenDoesNotReplayMapDeletion() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 42);
    final var name = PageFileNames.layout28(identity);
    final var fileId = wowCache.addFile(name, identity.internalId());
    reclaim(wowCache).deleteFile(fileId);
    StorageBirthTestSupport.seedNameIdMap(wowCache, name, -identity.internalId(), "");
    final var map = storagePath.resolve("name_id_map_v3.cm");
    final var bytes = Files.readAllBytes(map);
    assertTrue(bytes.length > 0);
    final var abandoned = wowCache;
    try {
      startLayout31Cache();
      assertNull(wowCache.registeredFileId(name));
      assertTrue(wowCache.deletedFiles().isEmpty());
      assertFalse(wowCache.exists(fileId));
      assertArrayEquals(bytes, Files.readAllBytes(map));
    } finally {
      reclaim(abandoned).close();
    }
    assertEquals(fileId, wowCache.bookFileId(name, fileId, false));
    wowCache.addFile(name, fileId);
    assertTrue(wowCache.exists(fileId));
  }

  /** Admission failures close a temporary handle or leave its container owner able to retry. */
  @Test
  public void orderedRegistrationClosesChannelOnlyBeforeContainerOwnership() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9431);
    final var id = wowCache.externalFileId(identity.internalId());
    final var path = standaloneIdentityPath(identity);
    Files.createFile(path);
    files = Mockito.spy(files);
    setCacheField("files", files);
    wowCache = Mockito.spy(wowCache);
    final var opened = new AtomicReference<File>();
    Mockito.doAnswer(call -> {
      final var handle = (File) call.callRealMethod();
      opened.set(handle);
      return handle;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    final var rejection = new IllegalStateException("container add failed");
    Mockito.doThrow(rejection).when(files).add(eq(id), any());

    assertSame(rejection,
        assertThrows(IllegalStateException.class, () -> wowCache.admitExpectedFile(identity)));
    assertFalse(opened.get().isOpen());
    assertNull(files.get(id));
    assertEquals(0, files.openFilesCount());
    assertNull(wowCache.logicalFiles().live(identity.internalId()));
    assertEquals(0, Files.size(path));

    Mockito.doAnswer(call -> {
      call.callRealMethod();
      throw rejection;
    }).when(files).add(eq(id), any());
    assertSame(rejection,
        assertThrows(IllegalStateException.class, () -> wowCache.admitExpectedFile(identity)));
    assertTrue(opened.get().isOpen());
    assertSame(opened.get(), files.get(id));
    assertEquals(1, files.openFilesCount());
    assertNull(wowCache.logicalFiles().live(identity.internalId()));
    assertEquals(0, Files.size(path));
    assertTrue(files.close(id));
    assertTrue(wowCache.admitExpectedFile(identity));
    // Do not let a double-open failure leave the later fixture cleanup with a corrupt entry.
    try {
      final var entry = files.acquire(id);
      try {
        assertSame(opened.get(), entry.get());
      } finally {
        files.release(entry);
      }
    } catch (StorageException failure) {
      opened.get().close();
      throw failure;
    }

    final var another = new PageFileIdentity(PageFileRole.RECORD_DATA, 9430);
    final var anotherId = wowCache.externalFileId(another.internalId());
    Files.createFile(standaloneIdentityPath(another));
    Mockito.doAnswer(call -> {
      call.callRealMethod();
      throw rejection;
    }).when(files).add(eq(anotherId), any());
    assertSame(rejection,
        assertThrows(IllegalStateException.class, () -> wowCache.admitExpectedFile(another)));
    final var abandoned = opened.get();
    wowCache.close();
    assertFalse(abandoned.isOpen());
    assertNull(files.get(anotherId));
    wowCache = null;
  }

  /** Open-only admission reports a rejected executor submission without creating any state. */
  @Test
  public void orderedRegistrationReportsSubmissionRejectionAsChecked() throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9461);
    assertThrows(UnsupportedOperationException.class, () -> wowCache.admitExpectedFile(identity));
    openLayout31Cache();
    wowCache = Mockito.spy(wowCache);
    final var rejection = new java.util.concurrent.RejectedExecutionException("not accepted");
    Mockito.doThrow(rejection).when(wowCache).submitRegistrationStep(identity);
    assertSame(rejection,
        assertThrows(IOException.class, () -> wowCache.admitExpectedFile(identity)).getCause());
    final var id = wowCache.externalFileId(identity.internalId());
    Mockito.doThrow(rejection).when(wowCache).submitRegistrationStep(any(), any());
    for (final var permission : RecoveryFilePermission.values()) {
      assertSame(rejection,
          assertThrows(IOException.class, () -> registerRecoveryMode(id, permission)).getCause());
    }
    assertNull(files.get(id));
    assertEquals(Map.of(), wowCache.files());
    assertFalse(Files.exists(standaloneIdentityPath(identity)));
  }

  @Test
  public void orderedRegistrationRefusesRecoveryWithoutMutationOnLayouts29And30() throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9428);
    final var name = PageFileNames.layout28(identity);
    for (final var format : List.of(StorageFormat.LAYOUT_29, StorageFormat.LAYOUT_30)) {
      wowCache.close();
      files = new ClosableLinkedContainer<>(1024);
      wowCache = newCache();
      wowCache.setStorageFormat(format);
      wowCache.loadRegisteredFiles();
      wowCache.pauseBackgroundFlush();
      assertFalse(wowCache.usesLogicalPageFiles());
      final var id = wowCache.addFile(name, wowCache.externalFileId(identity.internalId()), true);
      final var handle = files.get(id);
      final var path = storagePath.resolve(wowCache.nativeFileNameById(id));
      final var bytes = Files.readAllBytes(path);
      final var registry = storagePath.resolve("non_durable_files.cm");
      final var shadow = storagePath.resolve("non_durable_files_shadow.cm");
      final var primaryBytes = Files.readAllBytes(registry);
      final var shadowBytes = Files.readAllBytes(shadow);
      final List<Path> entries;
      try (var paths = Files.list(storagePath)) {
        entries = paths.sorted().toList();
      }
      wowCache = Mockito.spy(wowCache);
      onFlushExecutor(() -> {
        assertThrows(UnsupportedOperationException.class,
            () -> wowCache.admitExpectedFile(identity));
        for (final var permission : RecoveryFilePermission.values()) {
          assertThrows(UnsupportedOperationException.class,
              () -> registerRecoveryMode(id, permission));
          assertSame(handle, files.get(id));
          assertTrue(handle.isOpen());
          assertEquals(1, files.openFilesCount());
          assertArrayEquals(bytes, Files.readAllBytes(path));
          assertArrayEquals(primaryBytes, Files.readAllBytes(registry));
          assertArrayEquals(shadowBytes, Files.readAllBytes(shadow));
          assertTrue(wowCache.isNonDurable(id));
          try (var paths = Files.list(storagePath)) {
            assertEquals(entries, paths.sorted().toList());
          }
        }
      });
      Mockito.verify(wowCache, Mockito.never()).submitRegistrationStep(any());
      Mockito.verify(wowCache, Mockito.never()).submitRegistrationStep(any(), any());
      reclaim(wowCache).deleteFile(id);
    }
  }

  @Test
  public void layout29FirstStoreShrinkPurgeAndFlushCompletionBypassCoverage() throws Exception {
    assertOrdinaryFirstStoreShrinkPurgeAndFlushCompletionBypassCoverage(StorageFormat.LAYOUT_29);
  }

  @Test
  public void layout30FirstStoreShrinkPurgeAndFlushCompletionBypassCoverage() throws Exception {
    assertOrdinaryFirstStoreShrinkPurgeAndFlushCompletionBypassCoverage(StorageFormat.LAYOUT_30);
  }

  private void assertOrdinaryFirstStoreShrinkPurgeAndFlushCompletionBypassCoverage(
      StorageFormat format) throws Exception {
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache();
    wowCache.setStorageFormat(format);
    wowCache.loadRegisteredFiles();
    wowCache.pauseBackgroundFlush();
    assertFalse(wowCache.usesLogicalPageFiles());
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9428);
    final long id = format == StorageFormat.LAYOUT_29 ? wowCache.addFile(FILE_NAME)
        : wowCache.addFile(PageFileNames.layout28(identity),
            wowCache.externalFileId(identity.internalId()));
    final var coverage = Mockito.spy(cachedCoverage());
    setCacheField("cachedPageCoverage", coverage);
    final var pages = (Map<?, ?>) cacheField("writeCachePages");
    for (int page = 0; page <= 1; page++) {
      final var pointer = wowCache.loadOrAdd(id, page, false);
      try {
        wowCache.store(id, page, pointer);
      } finally {
        pointer.decrementReadersReferrer();
      }
    }
    assertEquals(2, pages.size());
    final int store = Mockito.mockingDetails(coverage).getInvocations().size();
    Mockito.clearInvocations(coverage);
    assertTrue(wowCache.shrinkFile(id, PAGE_SIZE));
    assertEquals(Set.of(new PageKey(wowCache.internalFileId(id), 0)), pages.keySet());
    final int purge = Mockito.mockingDetails(coverage).getInvocations().size();
    Mockito.clearInvocations(coverage);
    wowCache.flush(id);
    assertTrue(pages.isEmpty());
    final int completion = Mockito.mockingDetails(coverage).getInvocations().size();
    assertEquals("store, shrink purge, flush completion", List.of(0, 0, 0),
        List.of(store, purge, completion));
  }

  private void assertMissingMaterializedHandleFailure(long id, WriteCacheException failure)
      throws Exception {
    final var latched = (PageFileFailure) cacheField("flushError");
    assertNotNull(latched);
    assertCause(failure, latched);
    assertEquals("Missing materialized page file " + wowCache.internalFileId(id),
        latched.getMessage());
  }

  private AsyncFile spyAsyncHandle(long id) throws Exception {
    final var original = (AsyncFile) files.remove(id);
    final var handle = Mockito.mockingDetails(original).isSpy() ? original : Mockito.spy(original);
    files.add(id, handle);
    return handle;
  }

  private CachedPageCoverage cachedCoverage() throws Exception {
    final var field = WOWCache.class.getDeclaredField("cachedPageCoverage");
    field.setAccessible(true);
    return (CachedPageCoverage) field.get(wowCache);
  }

  private long prepareAdmittedPage(int component) throws Exception {
    final long fileId = registerAdmittedFixture(component);
    cacheUnwrittenImage(fileId, 2, 728);
    return fileId;
  }

  private long registerAdmittedFixture(int component) throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, component);
    final long fileId = createEmptyPageFile(identity);
    files.get(fileId).reserveSpaceThrough(3L * PAGE_SIZE);
    wowCache.logicalFiles().live(identity.internalId()).extents().allocateThrough(3);
    return fileId;
  }

  private void cacheUnwrittenImage(long fileId, int pageIndex, int value) throws Exception {
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(fileId));
    if (state.diskPresent()) {
      files.get(fileId).reserveSpaceThrough((pageIndex + 1L) * PAGE_SIZE);
    }
    wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).extents()
        .allocateThrough(pageIndex + 1L);
    final var pointer = wowCache.loadOrAdd(fileId, pageIndex, false);
    final var stamp = pointer.acquireExclusiveLock();
    try {
      pointer.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, value);
      wowCache.updateDirtyPagesTable(pointer, new LogSequenceNumber(3, 10));
      wowCache.store(fileId, pageIndex, pointer);
    } finally {
      pointer.releaseExclusiveLock(stamp);
      pointer.decrementReadersReferrer();
    }
  }

  private void assertMaterializedContents(long fileId, int pages, int changed, int value)
      throws Exception {
    assertMaterializedContents(fileId, pages, Map.of(changed, value));
  }

  private void assertMaterializedContents(long fileId, int pages, Map<Integer, Integer> values)
      throws Exception {
    assertEquals(pages, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
    final var bytes = Files.readAllBytes(storagePath.resolve(wowCache.nativeFileNameById(fileId)));
    for (int index = 0; index < pages; index++) {
      final var raw = ByteBuffer.wrap(bytes, index * PAGE_SIZE, PAGE_SIZE)
          .slice().order(ByteOrder.nativeOrder());
      assertEquals("magic page " + index, WOWCache.MAGIC_NUMBER_WITH_CHECKSUM, raw.getLong(0));
      final var crc = new java.util.zip.CRC32();
      crc.update(raw.duplicate().position(WOWCache.CHECKSUM_OFFSET + Integer.BYTES));
      assertEquals("checksum page " + index, (int) crc.getValue(),
          raw.getInt(WOWCache.CHECKSUM_OFFSET));
      if (!values.containsKey(index)) {
        assertEquals("blank LSN page " + index, new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(raw));
      }
      assertEquals("raw payload page " + index, (int) values.getOrDefault(index, 0),
          raw.getInt(DurablePage.NEXT_FREE_POSITION));
      final var page = wowCache.loadIfPresent(fileId, index, true);
      assertNotNull(page);
      try {
        assertEquals((int) values.getOrDefault(index, 0),
            page.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        page.decrementReadersReferrer();
      }
    }
  }

  private static void assertCause(Throwable failure, Throwable expected) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause == expected) {
        return;
      }
    }
    throw new AssertionError("Original failure is missing", failure);
  }

  // Admit an existing headerless page file with no written pages.
  private long createEmptyPageFile(PageFileIdentity identity) throws IOException {
    final long id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    return id;
  }

  private long prepareUnwrittenMaterializedPage() throws Exception {
    return prepareUnwrittenMaterializedPage(9122);
  }

  private long prepareUnwrittenMaterializedPage(int componentId) throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, componentId);
    final var fileId = createEmptyPageFile(identity);
    files.get(fileId).reserveSpaceThrough(3L * PAGE_SIZE);
    wowCache.logicalFiles().live(identity.internalId()).extents().allocateThrough(3);
    final var pointer = wowCache.loadOrAdd(fileId, 2, false);
    try {
      pointer.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, 728);
      wowCache.updateDirtyPagesTable(pointer, new LogSequenceNumber(3, 10));
      wowCache.store(fileId, 2, pointer);
    } finally {
      pointer.decrementReadersReferrer();
    }
    return fileId;
  }

  private static void releaseIfLoaded(CachePointer pointer) {
    if (pointer != null) {
      pointer.decrementReadersReferrer();
    }
  }

  @Test
  public void failedSizeCheckClosesNewHandleAndRetryReadsOriginalPage() throws Exception {
    openLayout31Cache();
    wowCache = Mockito.spy(wowCache);
    final var failedHandle = new AtomicReference<AsyncFile>();
    final var sizeFailure = new IOException("Size check failed");
    Mockito.doAnswer(call -> {
      final var file = Mockito.spy((AsyncFile) call.callRealMethod());
      if (failedHandle.compareAndSet(null, file)) {
        final int internal = call.getArgument(1);
        Mockito.doAnswer(size -> {
          assertNull("File must not be live during measurement",
              wowCache.logicalFiles().live(internal));
          assertEquals(PAGE_SIZE,
              Files.size(standaloneIdentityPath(wowCache.externalFileId(internal))));
          throw sizeFailure;
        }).when(file).getUnderlyingFileSize();
      }
      return file;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());

    int component = 9470;
    for (final var permission : expectedAndRecoveryPermissions()) {
      assertFailedSizeCheckAndRetry(component++, permission, failedHandle, sizeFailure);
    }
  }

  private void assertFailedSizeCheckAndRetry(int component, RecoveryFilePermission permission,
      AtomicReference<AsyncFile> failedHandle, IOException sizeFailure) throws Exception {
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, component);
    final int internal = identity.internalId();
    final long id = wowCache.externalFileId(internal);
    final var name = PageFileNames.layout28(identity);
    final var table = wowCache.logicalFiles();
    if (permission == null) {
      table.reserve(name, internal);
    } else if (permission == RecoveryFilePermission.RESTORE) {
      table.delete(name, internal);
    }
    final var bytes = new byte[PAGE_SIZE + 1];
    bytes[0] = 42;
    Files.write(standaloneIdentityPath(id), bytes);
    failedHandle.set(null);

    assertSame(sizeFailure,
        assertThrows(IOException.class, () -> registerForAdmission(id, permission)));
    assertNull("A failed size check must not publish a live record", table.live(internal));
    assertNull("A failed size check must not install a handle", files.get(id));
    assertFalse(failedHandle.get().isOpen());
    assertEquals(permission == null, table.reserved(internal));
    assertEquals(permission == RecoveryFilePermission.RESTORE, table.deleted(internal));
    final var failures = unadmittedPageAccessFailures(id);
    if (!failures.isEmpty()) {
      wowCache.close(id, false);
    }
    assertEquals(List.of(), failures);

    assertTrue(registerForAdmission(id, permission));
    assertNotSame(failedHandle.get(), files.get(id));
    assertEquals(1, table.live(internal).logicalExtent());
    assertEquals(1, table.live(internal).diskExtent());
    final var page = wowCache.loadOrAdd(id, 0, false);
    try {
      assertEquals(42, page.getBuffer().get(0));
    } finally {
      page.decrementReadersReferrer();
    }
  }

  @Test
  public void failedSizeCheckLeavesContainerOwnedHandleAndRetryMeasuresIt() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final int internal = identity.internalId();
    final long id = wowCache.externalFileId(internal);
    final var path = standaloneIdentityPath(identity);
    final var bytes = new byte[PAGE_SIZE];
    bytes[0] = 42;
    Files.write(path, bytes);
    final var handle = Mockito.spy((AsyncFile) wowCache.createFileHandle(
        PageFileNames.layout28(identity), internal));
    wowCache = Mockito.spy(wowCache);
    Mockito.doReturn(handle).when(wowCache).createFileHandle(PageFileNames.layout28(identity),
        internal);
    files = Mockito.spy(files);
    setCacheField("files", files);
    final var insertionFailure = new IllegalStateException("after container insertion");
    Mockito.doAnswer(call -> {
      call.callRealMethod();
      throw insertionFailure;
    }).when(files).add(eq(id), eq(handle));
    assertSame(insertionFailure,
        assertThrows(IllegalStateException.class, () -> wowCache.admitExpectedFile(identity)));
    Mockito.clearInvocations(handle);
    final var failure = new IOException("Size check failed on owned handle");
    Mockito.doAnswer(size -> {
      assertNull("File must not be live during measurement",
          wowCache.logicalFiles().live(internal));
      throw failure;
    }).doAnswer(size -> {
      assertNull("File must not be live during retry measurement",
          wowCache.logicalFiles().live(internal));
      return size.callRealMethod();
    }).when(handle).getUnderlyingFileSize();

    assertSame(failure,
        assertThrows(IOException.class, () -> wowCache.admitExpectedFile(identity)));
    assertNull(wowCache.logicalFiles().live(internal));
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    final var failures = unadmittedPageAccessFailures(id);
    assertTrue(wowCache.admitExpectedFile(identity));
    final var state = wowCache.logicalFiles().live(internal);
    assertEquals(1, state.diskExtent());
    if (state.logicalExtent() != 1) {
      failures.add("Retry published allocated extent " + state.logicalExtent());
    }
    assertEquals(List.of(), failures);
    final var page = wowCache.loadOrAdd(id, 0, false);
    try {
      assertEquals(42, page.getBuffer().get(0));
    } finally {
      page.decrementReadersReferrer();
    }
    assertTrue(wowCache.admitExpectedFile(identity));
    Mockito.verify(handle, Mockito.times(2)).getUnderlyingFileSize();
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
  }

  @Test
  public void eagerDeleteOfUnpublishedHandleLetsCloseReportTheReplacement() throws Exception {
    final long id = materializeReplacementAfterDeletingUnpublishedHandle();

    assertArrayEquals(new long[] {id}, closeReplacementFixture());
  }

  @Test
  public void doubleWriteLogCloseFailureKeepsReplacementRegisteredForRetry() throws Exception {
    final long id = materializeReplacementAfterDeletingUnpublishedHandle();
    final var replacement = files.get(id);
    final var log = Mockito.spy(new DoubleWriteLogNoOP());
    final var failure = new IOException("Double-write log close failed");
    Mockito.doThrow(failure).doCallRealMethod().when(log).close();
    setCacheField("doubleWriteLog", log);

    final long[] closedIds;
    try {
      assertSame(failure, assertThrows(IOException.class, () -> reclaim(wowCache).close()));
      assertSame("Failed close must keep the replacement registered", replacement, files.get(id));
    } finally {
      closedIds = closeReplacementFixture();
    }
    assertArrayEquals(new long[] {id}, closedIds);
  }

  @Test
  public void orderedDeleteWithFailedUnpublishedReopenLetsCloseReportReplacement()
      throws Exception {
    reclaim(this).openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final var path = standaloneIdentityPath(identity);
    final var handle = admitUnpublishedHandleWithUnlinkProbe(identity);
    final long id = wowCache.externalFileId(identity.internalId());
    final var unlink = failNextUnlink(handle, path, () -> Files.delete(path));

    assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
        unlink);
    assertEquals(1, unlink.getSuppressed().length);
    assertTrue(unlink.getSuppressed()[0].getCause() instanceof java.nio.file.NoSuchFileException);
    assertFalse(handle.isOpen());
    assertNull(files.get(id));
    assertFalse(Files.exists(path));
    assertNull(wowCache.logicalFiles().live(identity.internalId()));

    materializeReplacement(identity, id, handle);
    assertArrayEquals(new long[] {id}, closeReplacementFixture());
  }

  @Test
  public void orderedDeleteWithSuccessfulUnpublishedRepairLetsCloseReclaimOriginal()
      throws Exception {
    reclaim(this).openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final var path = standaloneIdentityPath(identity);
    final var handle = admitUnpublishedHandleWithUnlinkProbe(identity);
    final long id = wowCache.externalFileId(identity.internalId());
    final var unlink = failNextUnlink(handle, path, () -> {
    });

    assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
        unlink);
    assertEquals(0, unlink.getSuppressed().length);
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    assertNull(wowCache.logicalFiles().live(identity.internalId()));

    assertArrayEquals(new long[0], closeReplacementFixture());
    assertNull(files.get(id));
    assertFalse(handle.isOpen());
    assertTrue(Files.exists(path));
  }

  @Test
  public void orderedDeleteAfterDetachmentFailureLetsCloseReportReplacement() throws Exception {
    reclaim(this).openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final var original = admitUnpublishedHandle(identity);
    final long id = wowCache.externalFileId(identity.internalId());
    final var failure = failRemovalAfterDetachment(id, original);

    try {
      assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
          failure);
      assertNull(files.get(id));
    } finally {
      if (files.get(id) == null) {
        // The fault stops eager delete before it can close the detached wrapper.
        reclaim(original).close();
      }
    }
    Files.delete(reclaim(standaloneIdentityPath(identity)));
    materializeReplacement(identity, id, original);
    assertArrayEquals(new long[] {id}, closeReplacementFixture());
  }

  @Test
  public void terminalCloseAfterDetachmentFailureReportsReplacement() throws Exception {
    reclaim(this).openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final var original = admitUnpublishedHandle(identity);
    final long id = wowCache.externalFileId(identity.internalId());
    final var failure = failRemovalAfterDetachment(id, original);

    assertSame(failure, assertThrows(AssertionError.class, () -> reclaim(wowCache).close()));
    assertNull(files.get(id));
    assertFalse(original.isOpen());
    Files.delete(reclaim(standaloneIdentityPath(identity)));
    materializeReplacement(identity, id, original);
    assertArrayEquals(new long[] {id}, closeReplacementFixture());
  }

  @Test
  public void orderedDeleteBeforeDetachmentFailureLetsCloseReclaimOriginal() throws Exception {
    reclaim(this).openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final var original = admitUnpublishedHandle(identity);
    final long id = wowCache.externalFileId(identity.internalId());
    final var failure = new AssertionError("before container detachment");
    Mockito.doThrow(failure).doCallRealMethod().when(files).remove(id);

    assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
        failure);
    assertSame(original, files.get(id));
    assertArrayEquals(new long[0], closeReplacementFixture());
    assertNull(files.get(id));
    assertFalse(original.isOpen());
  }

  @Test
  public void terminalCloseBeforeDetachmentFailureReclaimsOriginalOnRetry() throws Exception {
    reclaim(this).openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final var original = admitUnpublishedHandle(identity);
    final long id = wowCache.externalFileId(identity.internalId());
    final var failure = new AssertionError("before container detachment");
    Mockito.doThrow(failure).doCallRealMethod().when(files).remove(id);

    assertSame(failure, assertThrows(AssertionError.class, () -> reclaim(wowCache).close()));
    assertSame(original, files.get(id));
    assertFalse(original.isOpen());
    assertArrayEquals(new long[0], closeReplacementFixture());
    assertNull(files.get(id));
  }

  private AssertionError failRemovalAfterDetachment(long id, File original) {
    final var failure = new AssertionError("after container detachment");
    Mockito.doAnswer(call -> {
      assertSame(original, call.callRealMethod());
      assertNull(files.get(id));
      throw failure;
    }).doCallRealMethod().when(files).remove(id);
    return failure;
  }

  private long[] closeReplacementFixture() throws IOException {
    final var closedIds = reclaim(wowCache).close();
    wowCache = null;
    return closedIds;
  }

  private long materializeReplacementAfterDeletingUnpublishedHandle() throws Exception {
    reclaim(this).openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9474);
    final var original = admitUnpublishedHandle(identity);
    final long id = wowCache.externalFileId(identity.internalId());

    reclaim(wowCache).deleteFile(id);
    assertFalse(Files.exists(standaloneIdentityPath(identity)));
    assertNull(files.get(id));
    materializeReplacement(identity, id, original);
    return id;
  }

  private AsyncFile admitUnpublishedHandleWithUnlinkProbe(PageFileIdentity identity)
      throws Exception {
    final var name = PageFileNames.layout28(identity);
    final int internal = identity.internalId();
    final var handle = Mockito.spy((AsyncFile) wowCache.createFileHandle(name, internal));
    wowCache = Mockito.spy(wowCache);
    Mockito.doReturn(handle).doCallRealMethod().when(wowCache).createFileHandle(name, internal);
    assertSame(handle, admitUnpublishedHandle(identity));
    return handle;
  }

  private File admitUnpublishedHandle(PageFileIdentity identity) throws Exception {
    final int internal = identity.internalId();
    final long id = wowCache.externalFileId(internal);
    Files.write(standaloneIdentityPath(identity), new byte[PAGE_SIZE]);
    files = Mockito.spy(files);
    setCacheField("files", files);
    final var insertionFailure = new IllegalStateException("after container insertion");
    Mockito.doAnswer(call -> {
      call.callRealMethod();
      throw insertionFailure;
    }).doCallRealMethod().when(files).add(eq(id), any());
    assertSame(insertionFailure,
        assertThrows(IllegalStateException.class, () -> wowCache.admitExpectedFile(identity)));
    final var original = files.get(id);
    assertNotNull(original);
    assertNull(wowCache.logicalFiles().live(internal));
    return original;
  }

  private void materializeReplacement(PageFileIdentity identity, long id, File original)
      throws Exception {
    assertEquals(id, wowCache.addFile(PageFileNames.layout28(identity), id));
    assertFalse(wowCache.logicalFiles().live(identity.internalId()).diskPresent());
    cacheUnwrittenImage(id, 0, 876);
    wowCache.flush(id);
    assertMaterializedContents(id, 1, Map.of(0, 876));
    assertNotSame(original, files.get(id));
  }

  private List<String> unadmittedPageAccessFailures(long id) throws Exception {
    final var failures = new ArrayList<String>();
    final var message = "File with id " + wowCache.internalFileId(id) + " not found in WOW Cache";
    expectMissingFile(failures, message, "loadOrAdd existing",
        () -> releaseIfLoaded(wowCache.loadOrAdd(id, 0, false)));
    expectMissingFile(failures, message, "loadOrAdd next",
        () -> releaseIfLoaded(wowCache.loadOrAdd(id, 1, false)));
    expectMissingFile(failures, message, "load",
        () -> releaseIfLoaded(wowCache.load(id, 0, new ModifiableBoolean(), false)));
    expectMissingFile(failures, message, "loadIfPresent",
        () -> releaseIfLoaded(wowCache.loadIfPresent(id, 0, false)));
    final var pool = (PageFramePool) cacheField("pageFramePool");
    final var frame = pool.acquire(true, Intention.ADD_NEW_PAGE_IN_DISK_CACHE);
    final var pointer = new CachePointer(frame, pool, id, 1);
    pointer.incrementReadersReferrer();
    try {
      expectMissingFile(failures, message, "store", () -> wowCache.store(id, 1, pointer));
    } finally {
      pointer.decrementReadersReferrer();
    }
    final var extent = wowCache.getFilledUpTo(id);
    if (extent != 0) {
      failures.add("getFilledUpTo returned " + extent);
    }
    return failures;
  }

  private static void expectMissingFile(List<String> failures, String message, String method,
      ThrowingRunnable call) {
    try {
      call.run();
      failures.add(method + " accepted the unadmitted file");
    } catch (Throwable failure) {
      if (!(failure instanceof IllegalArgumentException) || !message.equals(failure.getMessage())) {
        failures.add(method + " threw " + failure);
      }
    }
  }

  // Missing bytes within the written range and a deleted materialized file remain real errors.
  @Test
  public void lostMaterializedFileAndMissingWrittenPageAreNotBlankAllocations() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9112);
    final var fileId = createEmptyPageFile(identity);
    wowCache.loadOrAdd(fileId, 2, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    final var path = storagePath.resolve(wowCache.nativeFileNameById(fileId));
    try (var channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
      channel.truncate(PAGE_SIZE);
    }
    assertThrows(java.io.EOFException.class, () -> wowCache.loadOrAdd(fileId, 2, false));
    assertThrows(java.io.EOFException.class, () -> wowCache.loadIfPresent(fileId, 2, false));
    assertTrue(files.close(fileId));
    Files.delete(reclaim(path));
    assertFalse(Files.exists(path));
    assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 0, false));
    files.remove(fileId);
    assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 0, false));
    wowCache.logicalFiles().forget(identity.internalId());
  }

  // Unwritten images consult DWL on a cache miss, including silent backup-style loads.
  // A changed cache image wins over DWL.
  @Test
  public void unwrittenLogicalPagesRecoverFromDwlAndPreferChangedCache() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9113);
    final var fileId = wowCache.externalFileId(identity.internalId());
    wowCache.logicalFiles().register(PageFileNames.layout28(identity), identity.internalId(),
        false, 3, 0, false);
    final var dwl = mock(DoubleWriteLog.class);
    final var field = WOWCache.class.getDeclaredField("doubleWriteLog");
    field.setAccessible(true);
    final var originalDwl = field.get(wowCache);
    field.set(wowCache, dwl);
    when(dwl.loadPage(eq(identity.internalId()), eq(1), any())).thenAnswer(inv -> {
      final var pointer = bufferPool.acquireDirect(true, Intention.LOAD_PAGE_FROM_DISK);
      pointer.getNativeByteBuffer().putInt(DurablePage.NEXT_FREE_POSITION, 912);
      return pointer;
    });
    try {
      final var recovered = wowCache.loadIfPresent(fileId, 1, false);
      assertNotNull(recovered);
      assertEquals(912, recovered.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      recovered.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, 913);
      wowCache.store(fileId, 1, recovered);
      recovered.decrementReadersReferrer();
      final var cached = wowCache.loadIfPresent(fileId, 1, false);
      assertEquals(913, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      cached.decrementReadersReferrer();
      Mockito.verify(dwl, Mockito.times(1)).loadPage(eq(identity.internalId()), eq(1), any());
      wowCache.shrinkFile(fileId, 0);
      wowCache.logicalFiles().live(identity.internalId()).extents().allocateThrough(3);
      wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 1, true));
      assertNull(wowCache.loadIfPresent(fileId, 2, true));
    } finally {
      wowCache.shrinkFile(fileId, 0);
      wowCache.logicalFiles().forget(identity.internalId());
      field.set(wowCache, originalDwl);
    }
  }

  @Test
  public void logicalUnwrittenReadUsesDoubleWriteImage() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9462);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    final var doubleWriteLog = mock(DoubleWriteLog.class);
    setCacheField("doubleWriteLog", doubleWriteLog);
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    when(doubleWriteLog.loadPage(eq(identity.internalId()), eq(0), any())).thenAnswer(call -> {
      final var pointer = bufferPool.acquireDirect(true, Intention.LOAD_PAGE_FROM_DISK);
      pointer.getNativeByteBuffer().put(PAGE_SIZE - 1, (byte) 9);
      return pointer;
    });
    final var page = wowCache.loadIfPresent(id, 0, false);
    try {
      assertEquals(9, page.getBuffer().get(PAGE_SIZE - 1));
    } finally {
      page.decrementReadersReferrer();
    }
    assertThrows(StorageException.class, () -> wowCache.loadIfPresent(id, 0, true));
  }

  /** An oldest-segment flush copies cached predecessors even when their WAL segment is newer. */
  @Test
  public void logicalWalFlushIncludesCachedPredecessors() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9117);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    final var state = wowCache.logicalFiles().live(identity.internalId());
    files.get(id).reserveSpaceThrough(3L * PAGE_SIZE);
    state.extents().allocateThrough(3);
    assertThrows(StorageException.class, () -> wowCache.loadOrAdd(id, Long.MAX_VALUE, false));
    assertThrows(IllegalArgumentException.class, () -> wowCache.store(id, 3, null));

    final var lower = wowCache.loadOrAdd(id, 0, false);
    final var upper = wowCache.loadOrAdd(id, 2, false);
    final var segment = writeAheadLog.begin().getSegment();
    try {
      lower.getBuffer().put(PAGE_SIZE - 1, (byte) 21);
      upper.getBuffer().put(PAGE_SIZE - 1, (byte) 42);
      wowCache.store(id, 0, lower);
      wowCache.store(id, 2, upper);
      wowCache.updateDirtyPagesTable(lower, new LogSequenceNumber(segment + 1, 10));
      wowCache.updateDirtyPagesTable(upper, new LogSequenceNumber(segment, 10));

      flushExecutor().submit(() -> wowCache.executeFlushTillSegment(segment + 1))
          .get(10, TimeUnit.SECONDS);
      assertEquals(3, state.diskExtent());
      assertEquals(3L * PAGE_SIZE, Files.size(standaloneIdentityPath(identity)));
      assertEquals(21, Files.readAllBytes(standaloneIdentityPath(identity))[PAGE_SIZE - 1]);
      assertEquals(42, Files.readAllBytes(standaloneIdentityPath(identity))[3 * PAGE_SIZE - 1]);
    } finally {
      lower.decrementReadersReferrer();
      upper.decrementReadersReferrer();
    }
  }

  /** A locked predecessor keeps a completed higher write cached until its prefix is published. */
  @Test
  public void logicalFileFlushRetainsPageBehindCachedBarrier() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9118);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(standaloneIdentityPath(identity));
    assertTrue(wowCache.admitExpectedFile(identity));
    final var state = wowCache.logicalFiles().live(identity.internalId());
    files.get(id).reserveSpaceThrough(2L * PAGE_SIZE);
    state.extents().allocateThrough(2);
    final var lower = wowCache.loadOrAdd(id, 0, false);
    final var upper = wowCache.loadOrAdd(id, 1, false);
    try {
      wowCache.store(id, 0, lower);
      wowCache.store(id, 1, upper);
      wowCache.updateDirtyPagesTable(upper, new LogSequenceNumber(7, 19));

      final long lock = lower.acquireExclusiveLock();
      try {
        wowCache.flush(id);
        assertEquals(0, state.diskExtent());
        final var present = wowCache.loadIfPresent(id, 1, false);
        assertSame(upper, present);
        present.decrementReadersReferrer();
        assertNotNull(wowCache.getMinimalNotFlushedSegment());
      } finally {
        lower.releaseExclusiveLock(lock);
      }

      wowCache.flush(id);
      assertEquals(2, state.diskExtent());
      assertNull(wowCache.getMinimalNotFlushedSegment());
    } finally {
      lower.decrementReadersReferrer();
      upper.decrementReadersReferrer();
    }
  }

  // Canonical allocation follows logical state even when the file wrapper reserves farther ahead.
  // Concurrent shared-lock growers retain the maximum.
  @Test
  public void logicalGrowthIgnoresReservationsAndShrinkOrdersQueuedWrites() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9110);
    final long fileId = wowCache.externalFileId(identity.internalId());
    assertTrue(wowCache.resolveRecoveryFile(
        PageFileNames.layout28(identity), fileId, RecoveryFilePermission.RESTORE));
    final var file = files.get(fileId);
    file.allocateSpace(12 * PAGE_SIZE);
    assertEquals(0, wowCache.getFilledUpTo(fileId));
    final var start = new CountDownLatch(1);
    final var first = asyncFileExecutor.submit(() -> {
      assertTrue(start.await(10, TimeUnit.SECONDS));
      wowCache.loadOrAdd(fileId, 3, false).decrementReadersReferrer();
      return null;
    });
    final var second = asyncFileExecutor.submit(() -> {
      assertTrue(start.await(10, TimeUnit.SECONDS));
      wowCache.loadOrAdd(fileId, 6, false).decrementReadersReferrer();
      return null;
    });
    start.countDown();
    first.get(10, TimeUnit.SECONDS);
    second.get(10, TimeUnit.SECONDS);
    assertEquals(7, wowCache.getFilledUpTo(fileId));
    assertEquals(12L * PAGE_SIZE, file.getFileSize());
    wowCache.flush(fileId);
    assertEquals(7, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    final var dirty = wowCache.loadOrAdd(fileId, 6, false);
    wowCache.store(fileId, 6, dirty);
    dirty.decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 8, false).decrementReadersReferrer();
    assertTrue(wowCache.shrinkFile(fileId, 2L * PAGE_SIZE));
    wowCache.flush(fileId);
    assertEquals(2, wowCache.getFilledUpTo(fileId));
    assertEquals(2, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    assertEquals(2L * PAGE_SIZE, file.getUnderlyingFileSize());
    assertNull(wowCache.loadIfPresent(fileId, 6, false));
    assertTrue(wowCache.shrinkFile(fileId, 0));
    assertEquals(0, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    assertEquals(1, wowCache.getFilledUpTo(fileId));
    assertEquals(1, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
  }

  /** Existing-file growth publishes blank and changed pages without a file header. */
  @Test
  public void logicalGrowthPublishesHeaderlessExtent() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9110);
    final var path = standaloneIdentityPath(identity);
    final var id = wowCache.externalFileId(identity.internalId());
    Files.createFile(path);
    assertTrue(wowCache.admitExpectedFile(identity));
    final var file = files.get(id);
    file.allocateSpace(12 * PAGE_SIZE);
    assertEquals(0, wowCache.getFilledUpTo(id));
    final var allowWrites = new CountDownLatch(1);
    flushExecutor().submit(() -> {
      allowWrites.await();
      return null;
    });
    try {
      final var page = wowCache.loadOrAdd(id, 3, false);
      try {
        page.getBuffer().put(PAGE_SIZE - 1, (byte) 42);
        wowCache.store(id, 3, page);
        final var cached = wowCache.loadIfPresent(id, 3, false);
        assertSame(page, cached);
        cached.decrementReadersReferrer();
      } finally {
        page.decrementReadersReferrer();
      }
      assertEquals(0, Files.size(path));
      assertEquals(4, wowCache.physicalSizeForBackupSnapshot(id));
      assertEquals(12L * PAGE_SIZE, file.getFileSize());
    } finally {
      allowWrites.countDown();
    }
    wowCache.flush(id);
    assertEquals(4, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
    assertEquals(4L * PAGE_SIZE, Files.size(path));
    final var changed = wowCache.load(id, 3, new ModifiableBoolean(), true);
    assertEquals(42, changed.getBuffer().get(PAGE_SIZE - 1));
    changed.decrementReadersReferrer();
    final var messages = new ArrayList<String>();
    assertEquals(0, wowCache.checkStoredPages(messages::add).length);
    assertTrue(messages.toString(), messages.stream().anyMatch(
        message -> message.contains("is successfully finished")));
  }

  // Pending blank work is covered only by a retained image at or above the requested page.
  @Test
  public void pendingBlanksRequireCoveringImageAndNeverTouchFiles() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9190);
    final var name = PageFileNames.layout28(identity);
    final var fileId = wowCache.externalFileId(identity.internalId());
    wowCache.logicalFiles().register(name, identity.internalId(), false, 5, 0, false);
    final var stale = wowCache.lifetimeToken(identity.internalId());
    wowCache.logicalFiles().forget(identity.internalId());
    wowCache.logicalFiles().register(name, identity.internalId(), false, 5, 0, false);
    final var token = wowCache.lifetimeToken(identity.internalId());
    assertNotSame(stale, token);
    final var file = mock(File.class);
    when(file.isOpen()).thenReturn(true);
    files.add(fileId, file);
    try {
      final var page = wowCache.loadOrAdd(fileId, 3, false);
      wowCache.store(fileId, 3, page);
      page.decrementReadersReferrer();
      // Only the current lifetime needs coverage, even when both blanks use the same ID.
      wowCache.writeValidPageInFile(identity.internalId(), 4, stale);
      assertNull(cacheField("flushError"));
      wowCache.writeValidPageInFile(identity.internalId(), 2, token);
      wowCache.writeValidPageInFile(identity.internalId(), 3, token);
      Mockito.verify(file, Mockito.never()).write(Mockito.anyList());
      assertThrows(StorageException.class,
          () -> wowCache.writeValidPageInFile(identity.internalId(), 4, token));
      final var errorField = WOWCache.class.getDeclaredField("flushError");
      errorField.setAccessible(true);
      final var first = errorField.get(wowCache);
      assertNotNull("blank task has no waiter, so it must latch its failure", first);
      final var later = assertThrows(IOException.class,
          () -> wowCache.executeFileFlush(new IntOpenHashSet()));
      assertSame(first, later.getCause());
      Mockito.verify(file, Mockito.never()).create();
      Mockito.verify(file, Mockito.never()).write(Mockito.anyList());
      assertThrows(Exception.class, () -> wowCache.flush(fileId));
      assertThrows(Exception.class, () -> wowCache.flush());
    } finally {
      reclaim(files).remove(fileId);
      wowCache.shrinkFile(fileId, 0);
      wowCache.logicalFiles().forget(identity.internalId());
      setCacheField("flushError", null);
    }
  }

  // Multiple segment passes must submit each pending image once and release all protection.
  @Test
  public void pendingMultiSegmentSelectionCopiesEachPageOnce() throws Exception {
    assertMultiSegmentSelectionCopiesEachPageOnce(true);
  }

  // A read-cache-owned lower page in a newer dirty segment must stop an older upper page.
  // With no handle, the failed-lock branch must still honor the published extent of zero.
  @Test(timeout = 30_000)
  public void pendingLockedNewerBarrierStopsBothSelectors() throws Exception {
    for (int selector = 1; selector <= 2; selector++) {
      final long id = preparePendingPage(9310 + selector, null);
      cacheUnwrittenImage(id, 1, 119);
      final var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
      dirtyField.setAccessible(true);
      @SuppressWarnings("unchecked")
      final var dirty = (ConcurrentHashMap<PageKey, LogSequenceNumber>) dirtyField.get(wowCache);
      dirty.put(new PageKey(wowCache.internalFileId(id), 1), new LogSequenceNumber(4, 10));
      final var lower = wowCache.loadIfPresent(id, 1, false);
      final long stamp = lower.acquireExclusiveLock();
      final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
      dwlField.setAccessible(true);
      final var original = dwlField.get(wowCache);
      final var dwl = mock(DoubleWriteLog.class);
      dwlField.set(wowCache, dwl);
      try {
        flushWithSelector(id, selector);
        Mockito.verify(dwl, Mockito.never()).write(any(), any(), any());
        assertNull(files.get(id));
        assertFalse(Files.exists(pendingPath(id)));
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
      } finally {
        dwlField.set(wowCache, original);
        lower.releaseExclusiveLock(stamp);
        lower.decrementReadersReferrer();
      }
      flushWithSelector(id, selector);
      assertMaterializedContents(id, 3, Map.of(1, 119, 2, 728));
      assertNull(earliestRetainedSegment());
      reclaim(wowCache).deleteFile(id);
    }
  }

  // An orphan between pending images stops one exclusive cycle without skipping the
  // null-handle barrier, resubmitting released copies, or spinning inside the selector.
  @Test(timeout = 10_000)
  public void pendingOrphanStopsExclusiveSelectionAfterOnePrefixWrite() throws Exception {
    assertDeadlines(null, deadlineWorker(10_000, TimeUnit.MILLISECONDS));
    final long id = preparePendingPage(9330, null);
    wowCache.addOnlyWriters(id, 3);
    cacheUnwrittenImage(id, 4, 901);
    wowCache = Mockito.spy(wowCache);
    final var handle = new java.util.concurrent.atomic.AtomicReference<File>();
    Mockito.doAnswer(inv -> {
      final var file = Mockito.spy((File) inv.callRealMethod());
      handle.set(file);
      return file;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    try {
      flushWithSelector(id, 1);
      assertMaterializedContents(id, 3, 2, 728);
      Mockito.verify(handle.get(), Mockito.times(3)).write(Mockito.anyList());
      final var upper = wowCache.loadIfPresent(id, 4, false);
      assertNotNull(upper);
      upper.decrementReadersReferrer();
      flushWithSelector(id, 1);
      Mockito.verify(handle.get(), Mockito.times(3)).write(Mockito.anyList());
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
    } finally {
      reclaim(wowCache).removeOnlyWriters(id, 3);
    }
  }

  @Test
  public void pendingFixtureShutdownWholeCloseWritesAllPagesBeforeLaterFlush() throws Exception {
    assertWholeCloseOrder(true);
  }

  @Test
  public void pendingFixtureShutdownWholeCloseWaitsForPriorPhysicalCreation() throws Exception {
    assertWholeCloseOrder(false);
  }

  private void assertWholeCloseOrder(boolean closeFirst) throws Exception {
    setCacheField("callFsync", true);
    final long first = preparePendingPage(9490, null);
    final long second = preparePendingPage(9491, null);
    cacheUnwrittenImage(second, 2, 719);
    final var firstProbe = new CloseProbe(first);
    final var secondProbe = new CloseProbe(second);
    final int firstInternal = wowCache.internalFileId(first);
    final var gate = new ShrinkGate();
    final var caller = new AtomicReference<Thread>();
    final var tasks = new RegistrationTasks<long[]>(gate);
    final var cache = wowCache;
    try (var observation = cache.observePhysicalCreation(internal -> {
      if (internal == firstInternal) {
        firstProbe.created(internal);
        gate.block();
      } else {
        secondProbe.created(internal);
      }
    })) {
      try (tasks) {
        if (!closeFirst) {
          tasks.predecessor = submitTestFileFlush(first);
          awaitShrinkGate(gate.entered);
        }
        tasks.caller = asyncFileExecutor.submit(() -> {
          caller.set(Thread.currentThread());
          return reclaim(cache).close();
        });
        if (closeFirst) {
          awaitShrinkGate(gate.entered);
          tasks.predecessor = flushExecutor().submit(() -> {
            final var state = cache.logicalFiles().live(firstInternal);
            assertTrue("Whole-cache close must publish before the queued flush",
                state.diskPresent());
            assertEquals(3, state.diskExtent());
            assertRawClosePages(first, 728);
            return new FileFlushTask(cache, Set.of(firstInternal)).call();
          });
        } else {
          awaitShutdownWait(caller, "close");
        }
        assertFalse("Whole-cache close must wait for physical creation", tasks.caller.isDone());
      }
      assertEquals(Set.of(first, second),
          java.util.Arrays.stream(tasks.result).boxed()
              .collect(java.util.stream.Collectors.toSet()));
      assertEquals(0, files.openFilesCount());
      assertEquals(2, tasks.result.length);
      assertRegistrationPathCount(2);
      for (final var probe : List.of(firstProbe, secondProbe)) {
        assertEquals(1, probe.creations);
        assertNull(files.get(probe.id));
        assertFalse(probe.handle.isOpen());
        assertSame(caller.get(), probe.closeThread);
        assertNull(cache.fileNameById(probe.id));
      }
      assertEquals(true, cacheField("closed"));
      assertRawClosePages(first, 728);
      assertRawClosePages(second, 719);
    } finally {
      // The fixture must not call delete on a cache that completed close.
      if (Boolean.TRUE.equals(cacheField("closed"))) {
        wowCache = null;
        for (final var probe : List.of(firstProbe, secondProbe)) {
          if (probe.handle != null && probe.handle.isOpen()) {
            probe.handle.close();
          }
        }
      }
    }
  }

  @Test
  public void pendingFixtureShutdownWholeDeletePrecedesQueuedCreation() throws Exception {
    assertWholeDeleteOrder(true, false);
  }

  @Test
  public void pendingFixtureShutdownWholeDeleteRemovesPublishedCreation() throws Exception {
    assertWholeDeleteOrder(false, false);
  }

  @Test
  public void pendingFixtureShutdownWholeDeleteRemovesUnpublishedCreation() throws Exception {
    assertWholeDeleteOrder(false, true);
  }

  private void assertWholeDeleteOrder(boolean deleteFirst, boolean unpublished) throws Exception {
    final long id = unpublished ? prepareSavedNonDurablePendingPage(9493)
        : preparePendingPage(9492, null);
    final int internal = wowCache.internalFileId(id);
    final var probe = new CloseProbe(id);
    final var deleteThread = new AtomicReference<Thread>();
    probe.onHandle = file -> {
      if (unpublished) {
        Mockito.doAnswer(write -> {
          final List<
              com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                  write.getArgument(0);
          if (buffers.getFirst().first == 2L * PAGE_SIZE) {
            throw new IOException("Retryable first write failure");
          }
          return write.callRealMethod();
        }).when(file).write(Mockito.anyList());
      }
      Mockito.doAnswer(call -> {
        if (probe.handle == file) {
          assertTrue("Delete must close the admitted channel", file.isOpen());
        } else {
          // Delete can construct an unopened channel wrapper for an absent canonical path.
          assertTrue(deleteFirst);
          assertFalse(file.isOpen());
        }
        final var result = call.callRealMethod();
        assertFalse(file.isOpen());
        deleteThread.set(Thread.currentThread());
        return result;
      }).when(file).delete();
    };
    final var gate = new ShrinkGate();
    Mockito.doAnswer(call -> {
      if (deleteFirst) {
        gate.block();
      } else if (unpublished) {
        final var state = wowCache.logicalFiles().live(internal);
        assertFalse(state.diskPresent());
        assertSame(state.extents(), pendingOwners().get(internal));
        assertSame(probe.handle, files.get(id));
        assertTrue(Files.exists(standaloneIdentityPath(id)));
      } else {
        assertClosedPageBytes(id, 728);
      }
      return call.callRealMethod();
    }).when(wowCache).executeDeleteFile(id);
    final var caller = new AtomicReference<Thread>();
    final var tasks = new RegistrationTasks<long[]>(gate);
    try (var observation = wowCache.observePhysicalCreation(created -> {
      probe.created(created);
      if (!deleteFirst) {
        gate.block();
      }
    })) {
      try (tasks) {
        if (!deleteFirst) {
          tasks.predecessor = submitTestFileFlush(id);
          awaitShrinkGate(gate.entered);
        }
        tasks.caller = asyncFileExecutor.submit(() -> {
          caller.set(Thread.currentThread());
          return reclaim(wowCache).delete();
        });
        if (deleteFirst) {
          awaitShrinkGate(gate.entered);
          assertFalse(Files.exists(standaloneIdentityPath(id)));
          tasks.predecessor = submitTestFileFlush(id);
        } else {
          awaitShutdownWait(caller, "delete");
        }
        assertFalse("Whole-cache delete must wait for its ordered work", tasks.caller.isDone());
      }
      assertFalse("Whole-cache delete must remove the canonical path",
          Files.exists(standaloneIdentityPath(id)));
      assertRegistrationPathCount(0);
      assertNull(files.get(id));
      assertEquals(0, files.openFilesCount());
      assertNull(wowCache.logicalFiles().live(internal));
      assertNull(pendingOwners().get(internal));
      assertEquals(deleteFirst ? 0 : 1, probe.creations);
      if (deleteFirst) {
        assertNull(probe.handle);
        assertArrayEquals(new long[0], tasks.result);
      } else {
        assertFalse(probe.handle.isOpen());
        assertSame("Unlink must run on the commitExecutor() thread",
            probe.commitThread, deleteThread.get());
        assertArrayEquals(new long[] {id}, tasks.result);
      }
    }
  }

  private static void awaitShutdownWait(AtomicReference<Thread> caller, String method) {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      final var thread = caller.get();
      if (thread != null && thread.getState() == Thread.State.WAITING
          && java.util.Arrays.stream(thread.getStackTrace())
              .anyMatch(frame -> frame.getClassName().equals(WOWCache.class.getName())
                  && frame.getMethodName().equals(method))) {
        return;
      }
      Thread.yield();
    }
    throw new AssertionError("Caller did not wait in whole-cache " + method);
  }

  private Future<Void> submitTestFileFlush(long id) {
    return flushExecutor().submit(new FileFlushTask(wowCache, Set.of(wowCache.internalFileId(id))));
  }

  private void assertClosedPageBytes(long id, int value) throws Exception {
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));
    assertTrue(state.diskPresent());
    assertEquals(3, state.diskExtent());
    assertEquals(3, state.logicalExtent());
    assertRegistrationPathCount(1);
    assertRawClosePages(id, value);
  }

  private void assertRawClosePages(long id, int value) throws IOException {
    assertRawClosePages(Files.readAllBytes(standaloneIdentityPath(id)), 3, value);
  }

  private static void assertRawClosePages(byte[] bytes, int pageCount, int value) {
    assertEquals(pageCount * PAGE_SIZE, bytes.length);
    for (int page = 0; page < pageCount; page++) {
      final var raw = ByteBuffer.wrap(bytes, page * PAGE_SIZE, PAGE_SIZE)
          .slice().order(ByteOrder.nativeOrder());
      assertEquals(WOWCache.MAGIC_NUMBER_WITH_CHECKSUM, raw.getLong(0));
      final var crc = new java.util.zip.CRC32();
      crc.update(raw.duplicate().position(WOWCache.CHECKSUM_OFFSET + Integer.BYTES));
      assertEquals((int) crc.getValue(), raw.getInt(WOWCache.CHECKSUM_OFFSET));
      if (page < 2) {
        assertEquals("blank LSN page " + page, new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(raw));
      }
      assertEquals("raw payload page " + page, page == 2 ? value : 0,
          raw.getInt(DurablePage.NEXT_FREE_POSITION));
    }
  }

  @FunctionalInterface
  private interface CloseHandleSetup {

    void configure(File handle) throws IOException, InterruptedException;
  }

  private final class CloseProbe {

    private final long id;
    private final Thread commitThread;
    private File candidate;
    private File handle;
    private Thread closeThread;
    private int creations;
    private CloseHandleSetup onHandle = file -> {
    };

    private CloseProbe(long id) throws Exception {
      this.id = id;
      commitThread = flushExecutor().submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
      if (!Mockito.mockingDetails(wowCache).isSpy()) {
        wowCache = Mockito.spy(wowCache);
      }
      Mockito.doAnswer(call -> {
        final var file = Mockito.spy((File) call.callRealMethod());
        candidate = file;
        Mockito.doAnswer(close -> {
          closeThread = Thread.currentThread();
          return close.callRealMethod();
        }).when(file).close();
        onHandle.configure(file);
        return file;
      }).when(wowCache).createFileHandle(any(), eq((int) id));
    }

    private void created(int internal) {
      assertEquals(wowCache.internalFileId(id), internal);
      assertSame("Creation must run on the commitExecutor() thread",
          commitThread, Thread.currentThread());
      handle = candidate;
      creations++;
    }

    private void assertClosed() {
      assertEquals(1, creations);
      assertNotNull(handle);
      assertSame(handle, files.get(id));
      assertFalse(handle.isOpen());
      assertEquals(0, files.openFilesCount());
      assertSame("Close must run on the commitExecutor() thread", commitThread, closeThread);
    }
  }

  @Test
  public void orderedFlushingCloseLeavesCoveredHiddenFileForNextPeriodicCycle() throws Exception {
    final long hidden = hideMaterializedFile();
    final var hiddenPath = deferredDropPath(hidden);
    final var hiddenHandle = files.get(hidden);
    final long live = preparePendingPage(9481, null);
    flushWithSelector(live, 1);
    final var liveHandle = files.get(live);
    deferredDeleteWal(DROP_END);
    assertTrue(Files.exists(hiddenPath));

    wowCache.close(live, true);

    assertFalse(liveHandle.isOpen());
    assertSame(hiddenHandle, files.get(hidden));
    assertTrue(hiddenHandle.isOpen());
    assertTrue(Files.exists(hiddenPath));
    final int openBefore = files.openFilesCount();
    flushWithSelector(hidden, 3);
    assertUnlinkedDrop(hidden, hiddenPath, hiddenHandle, openBefore);
  }

  @Rule
  public final TestRule orderedRegistrationTimeout = (base, description) -> {
    final var name = description.getMethodName();
    return name.startsWith("orderedRegistration")
        || name.startsWith("orderedDirectCreation")
        || name.startsWith("orderedCreatingForms")
        || name.startsWith("orderedClose")
        || name.startsWith("pendingFixtureShutdown")
        || name.startsWith("pendingFixtureBackgroundAdmission")
        || name.equals("pendingReservationFailureIsFatalAfterAdmission")
        || name.equals("pendingBlankInitializationFailureIsFatalAfterAdmission")
        || name.equals("pendingNonDurableBackgroundFailureRetriesOwnedHandle")
            ? sharedFixture.deadline(base, 90, TimeUnit.SECONDS) : base;
  };

  @Test
  public void orderedCloseAfterCreationClosesHandleAndPreservesPagesInPendingFixture()
      throws Exception {
    int component = 9460;
    for (boolean flush : List.of(false, true)) {
      for (boolean sync : List.of(false, true)) {
        final long id = preparePendingPage(component++, null);
        setCacheField("callFsync", sync);
        final var probe = new CloseProbe(id);
        final var gate = new ShrinkGate();
        final var submitted = witnessCloseSubmission();
        try (var observation = wowCache.observePhysicalCreation(created -> {
          probe.created(created);
          gate.block();
        })) {
          final var tasks = new RegistrationTasks<Void>(gate);
          try (tasks) {
            tasks.predecessor = submitTestFileFlush(id);
            awaitShrinkGate(gate.entered);
            tasks.caller = asyncFileExecutor.submit(() -> {
              wowCache.close(id, flush);
              return null;
            });
            awaitShrinkGate(submitted);
            assertFalse("Close must wait for first creation", tasks.caller.isDone());
            assertNull(files.get(id));
          }
          probe.assertClosed();
          assertClosedPageBytes(id, 728);
          cacheUnwrittenImage(id, 2, 719);
          wowCache.flush(id);
          assertSame(probe.handle, files.get(id));
          assertTrue(probe.handle.isOpen());
          assertClosedPageBytes(id, 719);
          assertEquals(1, probe.creations);
        } finally {
          wowCache.deleteFile(id);
        }
      }
    }
  }

  @Test
  public void orderedCloseBeforeQueuedFlushWritesOrDiscardsPagesInPendingFixture()
      throws Exception {
    int component = 9470;
    for (boolean flush : List.of(false, true)) {
      for (boolean sync : List.of(false, true)) {
        final long id = preparePendingPage(component++, null);
        setCacheField("callFsync", sync);
        final var probe = new CloseProbe(id);
        final var gate = new ShrinkGate();
        final var submitted = witnessCloseSubmission();
        try (var observation = wowCache.observePhysicalCreation(probe::created)) {
          final var tasks = new RegistrationTasks<Void>(gate);
          try (tasks) {
            tasks.predecessor = flushExecutor().submit(gate::block);
            awaitShrinkGate(gate.entered);
            tasks.caller = asyncFileExecutor.submit(() -> {
              wowCache.close(id, flush);
              return null;
            });
            awaitShrinkGate(submitted);
            final var later = flushExecutor().submit(() -> {
              if (flush) {
                probe.assertClosed();
                assertClosedPageBytes(id, 728);
              } else {
                assertAbsentPendingClose(id, probe);
              }
              return new FileFlushTask(wowCache, Set.of(wowCache.internalFileId(id))).call();
            });
            gate.release.countDown();
            later.get(10, TimeUnit.SECONDS);
          }
          wowCache.flush(id);
          wowCache.flush();
          if (flush) {
            assertEquals(1, probe.creations);
            assertSame(probe.handle, files.get(id));
            // Explicit flush may reopen an existing handle for fsync.
            assertEquals(sync, probe.handle.isOpen());
            assertEquals(sync ? 1 : 0, files.openFilesCount());
            assertClosedPageBytes(id, 728);
          } else {
            assertAbsentPendingClose(id, probe);
            cacheUnwrittenImage(id, 2, 719);
            wowCache.flush(id);
            assertEquals(1, probe.creations);
            assertSame(probe.handle, files.get(id));
            assertTrue(probe.handle.isOpen());
            assertClosedPageBytes(id, 719);
          }
          assertNull(cacheField("flushError"));
        } finally {
          wowCache.deleteFile(id);
        }
      }
    }
  }

  @Test
  public void orderedCloseWithNoPagesOrWithWriterHeldPageLeavesPendingFixture()
      throws Exception {
    for (boolean held : List.of(false, true)) {
      final long id = held ? preparePendingPage(9481, null) : registerPendingFixture(9480, null);
      final var probe = new CloseProbe(id);
      final var pointer = held ? wowCache.loadIfPresent(id, 2, false) : null;
      try (var observation = wowCache.observePhysicalCreation(probe::created)) {
        final long writeStamp = held ? pointer.acquireExclusiveLock() : 0;
        try {
          wowCache.close(id, true);
          assertAbsentPendingClose(id, probe);
        } finally {
          if (held) {
            pointer.releaseExclusiveLock(writeStamp);
            pointer.decrementReadersReferrer();
          }
        }
        if (held) {
          wowCache.flush(id);
          assertEquals(1, probe.creations);
          assertTrue(probe.handle.isOpen());
          assertClosedPageBytes(id, 728);
        }
      } finally {
        wowCache.deleteFile(id);
      }
    }
  }

  @Test
  public void orderedCloseRetryableWriteLeavesPageForLaterFlushInPendingFixture() throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9496);
    final var probe = new CloseProbe(id);
    failFirstChangedPageWrite(probe);
    try (var observation = wowCache.observePhysicalCreation(probe::created)) {
      wowCache.close(id, true);
      probe.assertClosed();
      assertPendingExtents(id);
      assertNull(cacheField("flushError"));

      wowCache.flush(id);
      assertClosedPageBytes(id, 728);
      assertSame(probe.handle, files.get(id));
      assertTrue(probe.handle.isOpen());
      assertEquals(1, files.openFilesCount());
      assertEquals(1, probe.creations);
      assertNull(cacheField("flushError"));
    }
  }

  @Test
  public void orderedCloseKeepsUnpublishedHandleForAllRecoveryFormsAndFlushInPendingFixture()
      throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9482);
    final var probe = new CloseProbe(id);
    failFirstChangedPageWrite(probe);
    try (var observation = wowCache.observePhysicalCreation(probe::created)) {
      // The first close attempts the write, and the retryable failure leaves work for later.
      wowCache.close(id, true);
      probe.assertClosed();
      assertPendingExtents(id);
      assertNull(cacheField("flushError"));
      final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));
      final var original = probe.handle;

      // Close without a flush must close the real channel and leave the unpublished owner.
      final var acquired = files.acquire(id);
      assertSame(original, acquired.get());
      files.release(acquired);
      probe.closeThread = null;
      final var bytes = Files.readAllBytes(pendingPath(id));
      wowCache.close(id, false);
      probe.assertClosed();
      assertPendingExtents(id);
      assertNull(wowCache.loadIfPresent(id, 2, false));
      assertSame(state.extents(), pendingOwners().get(wowCache.internalFileId(id)));
      assertArrayEquals(bytes, Files.readAllBytes(pendingPath(id)));
      // The failed page 2 write leaves only the two initialized gap pages.
      assertRawClosePages(bytes, 2, 0);
      for (final var permission : expectedAndRecoveryPermissions()) {
        assertTrue(registerForAdmission(id, permission));
        assertSame(original, files.get(id));
        assertFalse(original.isOpen());
        assertArrayEquals(bytes, Files.readAllBytes(pendingPath(id)));
        assertPendingExtents(id);
      }
      cacheUnwrittenImage(id, 2, 719);
      wowCache.flush(id);
      assertSame(original, files.get(id));
      assertTrue(original.isOpen());
      assertEquals(1, probe.creations);
      assertClosedPageBytes(id, 719);
    }
  }

  private static void failFirstChangedPageWrite(CloseProbe probe) {
    final var retry = new AtomicBoolean(true);
    probe.onHandle = handle -> Mockito.doAnswer(call -> {
      final List<
          com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
              call.getArgument(0);
      if (buffers.getFirst().first == 2L * PAGE_SIZE && retry.getAndSet(false)) {
        throw new IOException("Retryable non-durable write failure");
      }
      return call.callRealMethod();
    }).when(handle).write(Mockito.anyList());
  }

  @Test
  public void orderedCloseRunsBodyAndHandleCloseInOneTask() throws Exception {
    final var taskGaps = new ArrayList<Long>();
    final var executor = (ScheduledThreadPoolExecutor) flushExecutor();
    for (boolean flush : List.of(false, true)) {
      // Materialize the pending fixture so both close modes reach a real channel.
      final long id = preparePendingPage(flush ? 9498 : 9497, null);
      final var probe = new CloseProbe(id);
      try (var observation = wowCache.observePhysicalCreation(probe::created)) {
        wowCache.flush(id);
        cacheUnwrittenImage(id, 2, 719);
        final var bodyTask = new AtomicLong(-1);
        final Answer<Object> recordBody = call -> {
          assertSame("Close work must run on the commitExecutor() thread",
              probe.commitThread, Thread.currentThread());
          bodyTask.set(executor.getCompletedTaskCount());
          return call.callRealMethod();
        };
        final int internal = wowCache.internalFileId(id);
        if (flush) {
          final var ids = new IntOpenHashSet(new int[] {internal});
          Mockito.doAnswer(recordBody).when(wowCache).executeFileFlush(eq(ids));
        } else {
          Mockito.doAnswer(recordBody).when(wowCache).doRemoveCachePages(internal, 0);
        }
        Mockito.doAnswer(call -> {
          probe.closeThread = Thread.currentThread();
          // On this single worker the count advances only between tasks.
          taskGaps.add(executor.getCompletedTaskCount() - bodyTask.get());
          return call.callRealMethod();
        }).when(probe.handle).close();
        wowCache.close(id, flush);
        probe.assertClosed();
        assertClosedPageBytes(id, flush ? 719 : 728);
        wowCache.deleteFile(id);
      }
    }
    assertEquals("Discard and flush must each close the handle in the same task",
        List.of(0L, 0L), taskGaps);
  }

  @Test
  public void orderedCloseRejectsCommitExecutorThreadBeforeTakingFilesLock() throws Exception {
    // The pending fixture supplies a live file without opening a channel.
    final long id = preparePendingPage(9483, null);
    final var lock = (ReadersWriterSpinLock) cacheField("filesLock");
    lock.acquireWriteLock();
    try {
      onFlushExecutor(() -> assertThrows(IllegalStateException.class,
          () -> wowCache.close(id, true)));
    } finally {
      lock.releaseWriteLock();
    }
    assertNull(files.get(id));
    assertFalse(Files.exists(pendingPath(id)));
    assertPendingExtents(id);
  }

  @Test
  public void orderedCloseKeepsLockAcrossInterruptAndReportsStepFailureFirstInPendingFixture()
      throws Exception {
    int component = 9484;
    for (var result : List.of(ThreadInterruptedException.class, StorageException.class,
        WriteCacheException.class, AssertionError.class)) {
      final long id = preparePendingPage(component++, null);
      final var probe = new CloseProbe(id);
      final var flushFailure = new IOException("File flush failed");
      final var error = new AssertionError("File flush invariant");
      try (var observation = wowCache.observePhysicalCreation(probe::created)) {
        wowCache.flush(id);
        final boolean refuse = result == StorageException.class;
        final var entry = refuse ? files.acquire(id) : null;
        final var gate = new ShrinkGate();
        final var retrying = new CountDownLatch(1);
        final var submitted = witnessCloseSubmission(retrying);
        final var callerThread = new AtomicReference<Thread>();
        final var tasks = new RegistrationTasks<Throwable>(gate);
        try {
          if (result == WriteCacheException.class || result == AssertionError.class) {
            final var ids = new IntOpenHashSet(new int[] {wowCache.internalFileId(id)});
            Mockito.doThrow(result == AssertionError.class ? error : flushFailure)
                .when(wowCache).executeFileFlush(eq(ids));
          }
          try (tasks) {
            tasks.predecessor = flushExecutor().submit(gate::block);
            awaitShrinkGate(gate.entered);
            tasks.caller = asyncFileExecutor.submit(() -> {
              callerThread.set(Thread.currentThread());
              try {
                final var type = result == AssertionError.class ? WriteCacheException.class
                    : result;
                final var failure = assertThrows(type, () -> wowCache.close(id, !refuse));
                assertTrue("Close must restore interruption",
                    Thread.currentThread().isInterrupted());
                return failure;
              } finally {
                Thread.interrupted();
              }
            });
            awaitShrinkGate(submitted);
            callerThread.get().interrupt();
            assertTrue("Close must retry the wait after consuming the interrupt",
                retrying.await(5, TimeUnit.SECONDS));
            final var lock = (ReadersWriterSpinLock) cacheField("filesLock");
            final boolean acquired = lock.tryAcquireReadLock(TimeUnit.MILLISECONDS.toNanos(100));
            if (acquired) {
              lock.releaseReadLock();
            }
            assertFalse("An accepted close must retain the write lock", acquired);
            assertFalse(tasks.caller.isDone());
          }
          if (result == ThreadInterruptedException.class) {
            probe.assertClosed();
            assertTrue(tasks.result.getCause() instanceof InterruptedException);
          } else {
            assertTrue(probe.handle.isOpen());
            assertEquals(1, tasks.result.getSuppressed().length);
            assertTrue(tasks.result.getSuppressed()[0] instanceof ThreadInterruptedException);
            if (result == WriteCacheException.class) {
              assertCause(tasks.result, flushFailure);
            } else if (result == AssertionError.class) {
              assertCause(tasks.result, error);
            } else {
              assertTrue(tasks.result.getMessage().contains("because it is still in use"));
            }
          }
          assertClosedPageBytes(id, 728);
        } finally {
          if (entry != null) {
            files.release(entry);
          }
          wowCache.deleteFile(id);
        }
      }
    }
  }

  @Test
  public void orderedCloseReportsExistingFileRefusalAndFlushFailureWithoutClosingHandle()
      throws Exception {
    // The pending fixture file becomes an existing file before either close attempt.
    final long id = preparePendingPage(9488, null);
    final var probe = new CloseProbe(id);
    try (var observation = wowCache.observePhysicalCreation(probe::created)) {
      wowCache.flush(id);
      cacheUnwrittenImage(id, 2, 719);
      final var entry = files.acquire(id);
      try {
        final var refused = assertThrows(StorageException.class, () -> wowCache.close(id, true));
        assertTrue(refused.getMessage().contains("because it is still in use"));
        assertTrue(probe.handle.isOpen());
        assertClosedPageBytes(id, 719);
      } finally {
        files.release(entry);
      }
      final var ids = new IntOpenHashSet(new int[] {wowCache.internalFileId(id)});
      final var io = new IOException("File flush failed");
      Mockito.doThrow(io).doCallRealMethod().when(wowCache).executeFileFlush(eq(ids));
      final var failed = assertThrows(WriteCacheException.class, () -> wowCache.close(id, true));
      assertCause(failed, io);
      assertTrue(probe.handle.isOpen());
      assertEquals(1, files.openFilesCount());
      wowCache.close(id, true);
      probe.assertClosed();
      assertClosedPageBytes(id, 719);
    }
  }

  @Test
  public void orderedCloseWrapsFlushBodyErrorWithoutClosingHandle() throws Exception {
    assertOrderedCloseWrapsBodyError(true);
  }

  @Test
  public void orderedCloseWrapsDiscardBodyErrorWithoutClosingHandle() throws Exception {
    assertOrderedCloseWrapsBodyError(false);
  }

  private void assertOrderedCloseWrapsBodyError(boolean flush) throws Exception {
    // Materialize the pending fixture file before injecting a failure in the close step.
    final long id = preparePendingPage(9494, null);
    final var probe = new CloseProbe(id);
    final var error = new LinkageError("Close body failed");
    try (var observation = wowCache.observePhysicalCreation(probe::created)) {
      wowCache.flush(id);
      final int internal = wowCache.internalFileId(id);
      if (flush) {
        final var ids = new IntOpenHashSet(new int[] {internal});
        Mockito.doThrow(error).when(wowCache).executeFileFlush(eq(ids));
      } else {
        Mockito.doThrow(error).doCallRealMethod().when(wowCache).doRemoveCachePages(internal, 0);
      }
      assertCause(assertThrows(WriteCacheException.class, () -> wowCache.close(id, flush)), error);
      assertSame(probe.handle, files.get(id));
      assertTrue(probe.handle.isOpen());
      assertNull(probe.closeThread);
      assertEquals(1, files.openFilesCount());
      assertClosedPageBytes(id, 728);
    }
  }

  @Test
  public void orderedCloseReportsDiscardErrorBeforeFormattingInPendingFixture() throws Exception {
    // Materialize the pending fixture file so a successful close would close its channel.
    final long id = preparePendingPage(9494, null);
    final var probe = new CloseProbe(id);
    try (var observation = wowCache.observePhysicalCreation(probe::created)) {
      wowCache.flush(id);
      final var error = new BlockingFormattingError(probe.commitThread);
      final int internalId = wowCache.internalFileId(id);
      Mockito.doThrow(error).doCallRealMethod().when(wowCache).doRemoveCachePages(internalId, 0);

      assertFailureCompletesBeforeFormatting(error, () -> wowCache.close(id, false));

      assertSame(probe.handle, files.get(id));
      assertTrue(probe.handle.isOpen());
      assertNull(probe.closeThread);
    }
  }

  @Test
  public void orderedClosePropagatesSameErrorFromHandleClose() throws Exception {
    // Materialize the pending fixture file so the close reaches an open channel.
    final long id = preparePendingPage(9495, null);
    final var probe = new CloseProbe(id);
    final var error = new LinkageError("Channel close failed");
    try (var observation = wowCache.observePhysicalCreation(probe::created)) {
      wowCache.flush(id);
      Mockito.doThrow(error).doCallRealMethod().when(probe.handle).close();
      assertSame(error, assertThrows(LinkageError.class, () -> wowCache.close(id, true)));
      assertTrue(probe.handle.isOpen());
      assertClosedPageBytes(id, 728);
    }
  }

  private CountDownLatch witnessCloseSubmission() {
    return witnessCloseSubmission(null);
  }

  private CountDownLatch witnessCloseSubmission(CountDownLatch retrying) {
    final var submitted = new CountDownLatch(1);
    Mockito.doAnswer(call -> {
      final var future = (Future<?>) call.callRealMethod();
      if (retrying != null) {
        // Observe only the untimed wait. Other calls go to the real future.
        final var observed = mock(Future.class, AdditionalAnswers.delegatesTo(future));
        final var interrupted = new AtomicBoolean();
        Mockito.doAnswer(wait -> {
          if (interrupted.get()) {
            retrying.countDown();
          }
          try {
            return future.get(20, TimeUnit.SECONDS);
          } catch (InterruptedException failure) {
            interrupted.set(true);
            throw failure;
          }
        }).when(observed).get();
        submitted.countDown();
        return observed;
      }
      submitted.countDown();
      return future;
    }).when(wowCache).submitCloseStep(Mockito.anyLong(), Mockito.anyInt(), Mockito.anyBoolean(),
        any());
    return submitted;
  }

  private void assertAbsentPendingClose(long id, CloseProbe probe) throws Exception {
    assertPendingExtents(id);
    assertEquals(0, probe.creations);
    assertEquals(0, files.openFilesCount());
    assertNull(probe.handle);
    assertNull(files.get(id));
    assertFalse(Files.exists(pendingPath(id)));
    assertRegistrationPathCount(0);
    assertNull(cacheField("flushError"));
  }

  // Ordinary data-write failure does not invalidate ownership when close purges all images.
  @Test
  public void pendingHandleOwnershipSurvivesCloseWithoutFlush() throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9267);
    wowCache = Mockito.spy(wowCache);
    final var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
    Mockito.doAnswer(inv -> {
      final File original = (File) inv.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(write -> {
        final java.util.List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                write.getArgument(0);
        if (buffers.getFirst().first == 2L * PAGE_SIZE && fail.getAndSet(false)) {
          throw new IOException("retryable data failure");
        }
        return original.write(buffers);
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    wowCache.flush(id);
    assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
    wowCache.close(id, false);
    cacheUnwrittenImage(id, 2, 728);
    wowCache.flush(id);
    assertMaterializedContents(id, 3, 2, 728);
  }

  private static final class RegistrationTasks<T> implements AutoCloseable {

    private final ShrinkGate gate;
    private Future<?> predecessor;
    private Future<T> caller;
    private T result;

    private RegistrationTasks(ShrinkGate gate) {
      this.gate = gate;
    }

    @Override
    public void close() throws Exception {
      gate.release.countDown();
      // Join every submitted caller even if the witness or the predecessor fails.
      try (AutoCloseable joinCaller = () -> {
        if (caller != null) {
          result = caller.get(10, TimeUnit.SECONDS);
        }
      }) {
        if (predecessor != null) {
          predecessor.get(10, TimeUnit.SECONDS);
        }
      }
    }
  }

  private Path standaloneIdentityPath(long id) {
    return storagePath.resolve(
        PageFileNames.layout28DiskName(PageFileIdentity.decode(wowCache.internalFileId(id))));
  }

  private static void awaitShrinkGate(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      throw new AssertionError(interrupted);
    }
  }

  private static final class ShrinkGate {
    private CountDownLatch entered = new CountDownLatch(1);
    private CountDownLatch release = new CountDownLatch(1);

    void reset() {
      entered = new CountDownLatch(1);
      release = new CountDownLatch(1);
    }

    void block() {
      entered.countDown();
      awaitShrinkGate(release);
    }
  }

  // Ordinary first-data failure leaves a sink-owned handle unpublished. Selection must use
  // extent zero, retain a locked lower barrier, then retry without a second creation attempt.
  @Test
  public void backgroundSelectorsRetryOwnedUnpublishedHandle() throws Exception {
    for (int selector = 1; selector <= 2; selector++) {
      final long id = preparePendingPage(9340 + selector, null);
      if (!Mockito.mockingDetails(wowCache).isSpy()) {
        wowCache = Mockito.spy(wowCache);
      }
      final var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
      final var creates = new java.util.concurrent.atomic.AtomicInteger();
      Mockito.doAnswer(inv -> {
        creates.incrementAndGet();
        final File original = (File) inv.callRealMethod();
        final var wrapper = mock(File.class, Mockito.withSettings()
            .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
        Mockito.doAnswer(write -> {
          final List<
              com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                  write.getArgument(0);
          if (buffers.getFirst().first == 2L * PAGE_SIZE && fail.getAndSet(false)) {
            throw new IOException("retryable first data failure");
          }
          return original.write(buffers);
        }).when(wrapper).write(Mockito.anyList());
        return wrapper;
      }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
      assertThrows(InvocationTargetException.class, () -> flushWithSelector(id, 1));
      assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
      assertNotNull(files.get(id));
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
      // A new commit makes this image dirty again while its first-write handle is unpublished.
      // The segment selector selects dirty entries, not the failed-attempt tracker by itself.
      cacheUnwrittenImage(id, 2, 728);
      cacheUnwrittenImage(id, 1, 119);
      final var lower = wowCache.loadIfPresent(id, 1, false);
      final long stamp = lower.acquireExclusiveLock();
      try {
        flushWithSelector(id, selector);
        assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskExtent());
      } finally {
        lower.releaseExclusiveLock(stamp);
        lower.decrementReadersReferrer();
      }
      flushWithSelector(id, selector);
      assertEquals(1, creates.get());
      assertMaterializedContents(id, 3, Map.of(1, 119, 2, 728));
      reclaim(wowCache).deleteFile(id);
    }
  }

  @Test(timeout = 60_000)
  public void orderedRegistrationReusesBackgroundPublishedFileFromPendingFixture()
      throws Exception {
    assertDeadlines(deadlineWorker(90, TimeUnit.SECONDS),
        deadlineWorker(60_000, TimeUnit.MILLISECONDS));
    final var commitThread = flushExecutor().submit(Thread::currentThread)
        .get(10, TimeUnit.SECONDS);
    int component = 9420;
    for (final var permission : expectedAndRecoveryPermissions()) {
      assertRegistrationReusesBackgroundPublishedFile(component++, commitThread, permission);
    }
  }

  private void assertRegistrationReusesBackgroundPublishedFile(int component, Thread commitThread,
      RecoveryFilePermission permission) throws Exception {
    final long id = preparePendingPage(component, null);
    final int internalId = wowCache.internalFileId(id);
    final var gate = new ShrinkGate();
    final var registrationStep = new AtomicReference<Future<?>>();
    final var submitted = witnessRegistrationSubmission(registrationStep, permission);
    final var backgroundHandle = new AtomicReference<File>();
    Mockito.doAnswer(call -> {
      final var created = (File) call.callRealMethod();
      backgroundHandle.set(created);
      return created;
    }).when(wowCache).createFileHandle(any(), eq(internalId));
    final int openBefore = files.openFilesCount();
    try (var observation = wowCache.observePhysicalCreation(created -> {
      assertSame(commitThread, Thread.currentThread());
      gate.block();
    })) {
      final var tasks = new RegistrationTasks<Boolean>(gate);
      try (tasks) {
        tasks.predecessor = asyncFileExecutor.submit(() -> {
          flushWithSelector(id, 1);
          return null;
        });
        awaitShrinkGate(gate.entered);
        tasks.caller = asyncFileExecutor.submit(() -> {
          final var admitted = registerForAdmission(id, permission);
          assertEquals(3, wowCache.logicalFiles().live(internalId).diskExtent());
          return admitted;
        });
        assertTrue("Registration must submit behind background creation",
            submitted.await(5, TimeUnit.SECONDS));
        assertFalse("Registration step must wait for background completion",
            registrationStep.get().isDone());
        assertFalse(tasks.caller.isDone());
        assertNull(files.get(id));
      }
      assertTrue(tasks.result);
    }
    assertPendingFileWritten(id, openBefore + 1);
    assertSame(backgroundHandle.get(), files.get(id));
    Mockito.verify(wowCache).createFileHandle(any(), eq(internalId));
  }

  @Test
  public void orderedRegistrationLeavesAbsentPendingFixtureForLaterBackgroundCreation()
      throws Exception {
    assertRegistrationLeavesPendingFileAbsent(9422, null);
    assertRegistrationLeavesPendingFileAbsent(9423, RecoveryFilePermission.OPEN_ONLY);
  }

  private void assertRegistrationLeavesPendingFileAbsent(int component,
      RecoveryFilePermission permission) throws Exception {
    final long id = preparePendingPage(component, null);
    final var gate = new ShrinkGate();
    final int openBefore = files.openFilesCount();
    final var tasks = new RegistrationTasks<Boolean>(gate);
    try (tasks) {
      tasks.predecessor = flushExecutor().submit(gate::block);
      awaitShrinkGate(gate.entered);
      final var submitted = witnessRegistrationSubmission(new AtomicReference<>(), permission);
      tasks.caller = asyncFileExecutor.submit(() -> registerForAdmission(id, permission));
      awaitShrinkGate(submitted);
      assertFalse(tasks.caller.isDone());
    }
    assertFalse(tasks.result);
    assertNull(files.get(id));
    assertFalse(Files.exists(pendingPath(id)));
    assertEquals(openBefore, files.openFilesCount());
    assertPendingExtents(id);
    flushWithSelector(id, 1);
    assertPendingFileWritten(id, openBefore + 1);
  }

  @Test
  public void orderedRegistrationRefusesForeignPathInPendingFixture() throws Exception {
    final long id = preparePendingPage(9424, null);
    final var path = pendingPath(id);
    final byte[] sentinel = {4, 7, 8};
    Files.write(path, sentinel);
    wowCache = Mockito.spy(wowCache);
    try {
      for (final var permission : expectedAndRecoveryPermissions()) {
        assertThrows(IOException.class, () -> registerForAdmission(id, permission));
        assertPendingExtents(id);
        assertEquals(0, files.openFilesCount());
        assertNull(files.get(id));
        assertArrayEquals(sentinel, Files.readAllBytes(path));
        assertNull(cacheField("flushError"));
        Mockito.verify(wowCache, Mockito.never()).createFileHandle(any(), Mockito.anyInt());
      }
    } finally {
      Files.delete(reclaim(path));
    }
    flushWithSelector(id, 1);
    assertPendingFileWritten(id, 1);
  }

  @Test
  public void orderedRegistrationRefusesRegisteredHandleWithoutOwnerInPendingFixture()
      throws Exception {
    final long id = prepareUnpublishedHandleWithRetainedTail();
    final int internal = wowCache.internalFileId(id);
    final var path = pendingPath(id);
    final var handle = files.get(id);
    final var bytes = Files.readAllBytes(path);
    final var state = wowCache.logicalFiles().live(internal);
    assertSame(state.extents(), pendingOwners().remove(internal));
    try {
      assertPendingExtents(id);
      for (final var permission : expectedAndRecoveryPermissions()) {
        assertThrows(IOException.class, () -> registerForAdmission(id, permission));
        assertSame(handle, files.get(id));
        assertTrue(handle.isOpen());
        assertNull(pendingOwners().get(internal));
        assertSame(state, wowCache.logicalFiles().live(internal));
        assertPendingExtents(id);
        assertEquals(1, files.openFilesCount());
        assertRegistrationPathCount(1);
        assertArrayEquals(bytes, Files.readAllBytes(path));
      }
    } finally {
      pendingOwners().put(internal, state.extents());
      Mockito.reset(reclaim(handle));
    }
  }

  @Test
  public void orderedRegistrationPreservesRetainedTailAndCachedPageInOwnedPendingFixture()
      throws Exception {
    final long id = prepareUnpublishedHandleWithRetainedTail();
    final int internal = wowCache.internalFileId(id);
    final var path = pendingPath(id);
    final var handle = files.get(id);
    final var bytes = Files.readAllBytes(path);
    final var state = wowCache.logicalFiles().live(internal);
    final var retention = pageRetentionState();
    final var cached = wowCache.loadIfPresent(id, 2, false);
    assertNotNull(cached);
    try {
      final var image = new byte[PAGE_SIZE];
      cached.getBuffer().get(0, image);
      assertEquals(728, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      assertRetainedSegments(Set.of(1L));
      assertTrue(retention.hasRetainedContents(id));
      assertPendingExtents(id);
      for (final var permission : expectedAndRecoveryPermissions()) {
        assertTrue(registerForAdmission(id, permission));
        assertRetainedSegments(Set.of(1L));
        assertTrue(retention.hasRetainedContents(id));
        final var after = wowCache.loadIfPresent(id, 2, false);
        assertNotNull(after);
        try {
          final var actualImage = new byte[PAGE_SIZE];
          after.getBuffer().get(0, actualImage);
          assertSame(cached, after);
          assertArrayEquals(image, actualImage);
        } finally {
          after.decrementReadersReferrer();
        }
        assertSame(state, wowCache.logicalFiles().live(internal));
        assertSame(state.extents(), pendingOwners().get(internal));
        assertPendingExtents(id);
        assertSame(handle, files.get(id));
        assertTrue("Reused pending handle must stay open", handle.isOpen());
        assertEquals(1, files.openFilesCount());
        assertRegistrationPathCount(1);
        assertArrayEquals(bytes, Files.readAllBytes(path));
      }
    } finally {
      cached.decrementReadersReferrer();
      Mockito.reset(reclaim(handle));
    }
  }

  @Test(timeout = 60_000)
  public void orderedDirectCreationPublishesZeroInPendingFixtureBeforeLaterFlush()
      throws Exception {
    openLayout31Cache();
    int component = 9440;
    final var commitThread = flushExecutor().submit(Thread::currentThread)
        .get(10, TimeUnit.SECONDS);
    final var lsn = new LogSequenceNumber(2, 7);
    // The fixture creation LSN models a durable WAL record, not a new live WAL entry.
    final var wal = Mockito.spy(writeAheadLog);
    Mockito.doReturn(lsn).when(wal).getFlushedLsn();
    setCacheField("writeAheadLog", wal);
    for (final var permission : creatingPermissions()) {
      for (final boolean sync : List.of(false, true)) {
        assertDirectCreationPublishesZero(component++, commitThread, lsn, permission, sync);
      }
    }
  }

  private void assertDirectCreationPublishesZero(int component, Thread commitThread,
      LogSequenceNumber lsn, RecoveryFilePermission permission, boolean sync) throws Exception {
    final long id = preparePendingPage(component, lsn);
    final int internal = wowCache.internalFileId(id);
    final var original = wowCache.logicalFiles();
    final var state = original.live(internal);
    final var table = Mockito.spy(original);
    Mockito.doAnswer(call -> {
      final boolean published = (boolean) call.callRealMethod();
      assertSame("Zero-prefix publication must run on the commitExecutor() thread",
          commitThread, Thread.currentThread());
      assertTrue(published);
      return published;
    }).when(table).publishCompleted(internal, state.extents(), 0);
    final var retained = pageRetentionState();
    final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
    tracker.mark(internal, 19);
    setCacheField("callFsync", sync);
    setCacheField("logicalFiles", table);
    final var submitted = witnessRecoverySubmission();
    final var handle = new AtomicReference<File>();
    Mockito.doAnswer(call -> {
      final var created = Mockito.spy((File) call.callRealMethod());
      handle.set(created);
      return created;
    }).when(wowCache).createFileHandle(any(), eq(internal));
    try {
      final var cached = wowCache.loadIfPresent(id, 2, false);
      assertNotNull(cached);
      final var image = new byte[PAGE_SIZE];
      try {
        cached.getBuffer().get(0, image);
        onFlushExecutor(() -> retained.appendSucceeded(cached, 1L, true));
      } finally {
        // The exclusive-write selector needs a page with no readers.
        cached.decrementReadersReferrer();
      }
      final var gate = new ShrinkGate();
      final var creations = new java.util.concurrent.CopyOnWriteArrayList<Thread>();
      try (var observation = wowCache.observePhysicalCreation(
          created -> creations.add(Thread.currentThread()))) {
        final var tasks = new RegistrationTasks<Boolean>(gate);
        try (tasks) {
          tasks.predecessor = flushExecutor().submit(gate::block);
          awaitShrinkGate(gate.entered);
          tasks.caller = asyncFileExecutor.submit(() -> registerRecoveryMode(id, permission));
          awaitShrinkGate(submitted);
          assertFalse(tasks.caller.isDone());
          assertFalse(Files.exists(pendingPath(id)));
        }
        assertTrue(tasks.result);
        Mockito.verify(table).publishCompleted(internal, state.extents(), 0);
        assertEquals(List.of(commitThread), creations);
        final var published = wowCache.logicalFiles().live(internal);
        assertSame(state.extents(), published.extents());
        assertEquals(lsn, published.creationLsn());
        assertTrue("Direct creation must publish disk presence", published.diskPresent());
        assertEquals(0, published.diskExtent());
        assertEquals(3, published.logicalExtent());
        assertSame(handle.get(), files.get(id));
        assertEquals(1, files.openFilesCount());
        assertRegistrationPathCount(1);
        assertArrayEquals(new byte[0], Files.readAllBytes(pendingPath(id)));
        Mockito.verify(handle.get(), Mockito.times(sync ? 1 : 0)).synch();
        assertRetainedSegments(Set.of(1L));
        assertTrue(retained.hasRetainedContents(id));
        assertEquals(List.of(2L, 19L), changedPages(tracker, internal));
        final var after = wowCache.loadIfPresent(id, 2, false);
        assertNotNull(after);
        try {
          final var actual = new byte[PAGE_SIZE];
          after.getBuffer().get(0, actual);
          assertSame(cached, after);
          assertArrayEquals(image, actual);
        } finally {
          after.decrementReadersReferrer();
        }
        flushWithSelector(id, 1);
        assertPendingFileWritten(id, 1);
        assertSame(handle.get(), files.get(id));
        assertEquals(List.of(commitThread), creations);
      }
    } finally {
      setCacheField("logicalFiles", original);
      reclaim(wowCache).deleteFile(id);
    }
  }

  @Test(timeout = 60_000)
  public void orderedDirectCreationRequiresSavedRegistryInPendingFixture() throws Exception {
    int component = 9450;
    for (final var permission : creatingPermissions()) {
      final long id = prepareSavedNonDurablePendingPage(component++);
      final var saved = cacheField("savedNonDurableFileIds");
      try {
        setCacheField("savedNonDurableFileIds", new IntOpenHashSet());
        final var refusal = assertThrows(IOException.class, () -> registerRecoveryMode(id,
            permission));
        assertTrue(refusal.getMessage().contains("lacks registry evidence"));
        assertNull(cacheField("flushError"));
        assertNull(files.get(id));
        assertRegistrationPathCount(0);
        assertPendingExtents(id);
        setCacheField("savedNonDurableFileIds", saved);
        assertTrue(registerRecoveryMode(id, permission));
        assertSame(saved, cacheField("savedNonDurableFileIds"));
        assertArrayEquals(new byte[0], Files.readAllBytes(pendingPath(id)));
        flushWithSelector(id, 1);
        assertPendingFileWritten(id, 1);
      } finally {
        setCacheField("savedNonDurableFileIds", saved);
        reclaim(wowCache).deleteFile(id);
      }
    }
  }

  @Test(timeout = 60_000)
  public void orderedDirectCreationNeverOpensPathThatAppearsInPendingFixture() throws Exception {
    openLayout31Cache();
    int component = 9452;
    final var sentinel = new byte[PAGE_SIZE];
    sentinel[sentinel.length - 1] = 42;
    wowCache = Mockito.spy(wowCache);
    for (final var permission : creatingPermissions()) {
      final long id = preparePendingPage(component++, null);
      final int internal = wowCache.internalFileId(id);
      final var path = pendingPath(id);
      final var attempted = new AtomicReference<File>();
      Mockito.doAnswer(call -> {
        final var handle = Mockito.spy((File) call.callRealMethod());
        attempted.set(handle);
        Files.write(path, sentinel, java.nio.file.StandardOpenOption.CREATE_NEW);
        return handle;
      }).when(wowCache).createFileHandle(any(), eq(internal));
      try {
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
            () -> registerRecoveryMode(id, permission));
        Mockito.verify(attempted.get()).create();
        Mockito.verify(attempted.get(), Mockito.never()).open();
        Mockito.verify(attempted.get(), Mockito.never()).shrink(Mockito.anyLong());
        assertNull(cacheField("flushError"));
        assertNull(files.get(id));
        assertEquals(0, files.openFilesCount());
        assertRegistrationPathCount(1);
        assertArrayEquals(sentinel, Files.readAllBytes(path));
        assertPendingExtents(id);
      } finally {
        Files.deleteIfExists(reclaim(path));
        reclaim(wowCache).deleteFile(id);
      }
    }
  }

  @Test(timeout = 60_000)
  public void orderedDirectCreationDoesNotPublishAfterPendingFixtureAdmissionFails()
      throws Exception {
    openLayout31Cache();
    // Pause and drain the cache that owns the periodic flush task before making the spy.
    wowCache.pauseBackgroundFlush();
    files = Mockito.spy(files);
    setCacheField("files", files);
    wowCache = Mockito.spy(wowCache);
    int component = 9454;
    final var handle = new AtomicReference<File>();
    Mockito.doAnswer(call -> {
      final var created = (File) call.callRealMethod();
      handle.set(created);
      return created;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    for (final var permission : creatingPermissions()) {
      for (final boolean inserted : List.of(false, true)) {
        final long id = preparePendingPage(component++, null);
        final var failure = new IllegalStateException("Admission failed");
        Mockito.doAnswer(call -> {
          assertTrue(handle.get().isOpen());
          if (inserted) {
            call.callRealMethod();
          }
          throw failure;
        }).when(files).add(eq(id), any());
        try {
          assertSame(failure,
              assertThrows(IllegalStateException.class,
                  () -> registerRecoveryMode(id, permission)));
          assertEquals("Container ownership decides whether to close", inserted,
              handle.get().isOpen());
          assertSame(inserted ? handle.get() : null, files.get(id));
          assertEquals(inserted ? 1 : 0, files.openFilesCount());
          assertRegistrationPathCount(1);
          assertArrayEquals(new byte[0], Files.readAllBytes(pendingPath(id)));
          assertPendingExtents(id);
          assertNull(cacheField("flushError"));
          assertThrows(IOException.class, () -> registerRecoveryMode(id, permission));
        } finally {
          if (files.get(id) == null && handle.get() != null && handle.get().isOpen()) {
            handle.get().close();
          }
          reclaim(wowCache).deleteFile(id);
        }
      }
    }
  }

  @Test(timeout = 60_000)
  public void orderedDirectCreationReportsPendingFixturePublicationFailure() throws Exception {
    int component = 9458;
    for (final var permission : creatingPermissions()) {
      final long id = preparePendingPage(component++, null);
      final int internal = wowCache.internalFileId(id);
      final var original = wowCache.logicalFiles();
      final var table = Mockito.spy(original);
      final var token = table.live(internal).extents();
      setCacheField("logicalFiles", table);
      try {
        Mockito.doReturn(false).when(table).isCurrent(internal, token);
        final var obsolete = assertThrows(IOException.class, () -> registerRecoveryMode(id,
            permission));
        assertTrue(obsolete.getMessage().contains("Obsolete"));
        assertFalse(Files.exists(pendingPath(id)));
        assertNull(files.get(id));
        Mockito.doCallRealMethod().when(table).isCurrent(internal, token);
        Mockito.doReturn(false).when(table).publishCompleted(internal, token, 0);
        final var unpublished = assertThrows(IOException.class, () -> registerRecoveryMode(id,
            permission));
        assertTrue(unpublished.getMessage().contains("Cannot publish"));
        assertPendingExtents(id);
        assertNotNull(files.get(id));
        assertNull(cacheField("flushError"));
        assertArrayEquals(new byte[0], Files.readAllBytes(pendingPath(id)));
      } finally {
        setCacheField("logicalFiles", original);
        reclaim(wowCache).deleteFile(id);
      }
    }
  }

  private static List<Long> changedPages(ChangedPageTracker tracker, int internal) {
    tracker.saveOrderLock().lock();
    try {
      final var pages = new java.util.ArrayList<Long>();
      tracker.capture().active().forEachCandidate(internal, pages::add);
      return pages;
    } finally {
      tracker.saveOrderLock().unlock();
    }
  }

  private CountDownLatch witnessRecoverySubmission() {
    if (!Mockito.mockingDetails(wowCache).isSpy()) {
      wowCache = Mockito.spy(wowCache);
    }
    final var submitted = new CountDownLatch(1);
    Mockito.doAnswer(call -> {
      final var future = (Future<?>) call.callRealMethod();
      submitted.countDown();
      return future;
    }).when(wowCache).submitRegistrationStep(any(), any());
    return submitted;
  }

  private static List<RecoveryFilePermission> creatingPermissions() {
    return List.of(RecoveryFilePermission.REPLAY_CREATE, RecoveryFilePermission.RESTORE);
  }

  private boolean registerRecoveryMode(long id, RecoveryFilePermission permission)
      throws IOException {
    final var name = permission == RecoveryFilePermission.OPEN_ONLY ? null
        : PageFileNames.layout28(PageFileIdentity.decode(wowCache.internalFileId(id)));
    return wowCache.resolveRecoveryFile(name, id, permission);
  }

  private CountDownLatch witnessRegistrationSubmission(AtomicReference<Future<?>> step,
      RecoveryFilePermission permission) {
    if (!Mockito.mockingDetails(wowCache).isSpy()) {
      wowCache = Mockito.spy(wowCache);
    }
    final var submitted = new CountDownLatch(1);
    final Answer<Future<?>> witness = call -> {
      final var future = (Future<?>) call.callRealMethod();
      step.set(future);
      submitted.countDown();
      return future;
    };
    if (permission == null) {
      Mockito.doAnswer(witness).when(wowCache).submitRegistrationStep(any());
    } else {
      Mockito.doAnswer(witness).when(wowCache).submitRegistrationStep(any(), eq(permission));
    }
    return submitted;
  }

  private void assertPendingExtents(long id) {
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(id));
    assertFalse(state.diskPresent());
    assertEquals(0, state.diskExtent());
    assertEquals(3, state.logicalExtent());
  }

  private void assertPendingFileWritten(long id, int openFiles) throws Exception {
    assertEquals(openFiles, files.openFilesCount());
    assertNotNull(files.get(id));
    final var path = pendingPath(id);
    assertRegistrationPathCount(openFiles);
    final var bytes = Files.readAllBytes(path);
    assertEquals(3 * PAGE_SIZE, bytes.length);
    assertMaterializedContents(id, 3, 2, 728);
  }

  private void assertRetainedSegments(Set<Long> expected) throws Exception {
    final var retention = pageRetentionState();
    onFlushExecutor(() -> assertEquals("Retained DWL segments",
        expected, retention.retainedSegments()));
  }

  private PageRetentionState pageRetentionState() throws Exception {
    final var field = WOWCache.class.getDeclaredField("pageRetentionState");
    field.setAccessible(true);
    return (PageRetentionState) field.get(wowCache);
  }

  private static List<RecoveryFilePermission> expectedAndRecoveryPermissions() {
    // A null permission selects expected admission rather than recovery resolution.
    return java.util.Arrays.asList(null, RecoveryFilePermission.OPEN_ONLY,
        RecoveryFilePermission.REPLAY_CREATE, RecoveryFilePermission.RESTORE);
  }

  private boolean registerForAdmission(long id, RecoveryFilePermission permission)
      throws IOException {
    return permission == null ? registerOpenOnly(id) : registerRecoveryMode(id, permission);
  }

  private boolean registerOpenOnly(long id) throws IOException {
    return wowCache.admitExpectedFile(PageFileIdentity.decode(wowCache.internalFileId(id)));
  }

  @SuppressWarnings("unchecked")
  private Map<Integer, LogicalPageFileTable.Extents> pendingOwners()
      throws ReflectiveOperationException {
    return (Map<Integer, LogicalPageFileTable.Extents>) cacheField("pendingCreationHandles");
  }

  @Test
  public void selectedFlushOfUnknownFileWithCachedPagesLatchesFailure() throws Exception {
    final long id = preparePendingPage(9462, null);
    final var path = pendingPath(id);
    final int internal = wowCache.internalFileId(id);
    final var state = wowCache.logicalFiles().live(internal);
    wowCache.logicalFiles().forget(internal);
    try {
      final var failure = assertThrows(WriteCacheException.class, () -> wowCache.flush(id));
      final var latched = (PageFileFailure) cacheField("flushError");
      assertNotNull(latched);
      assertCause(failure, latched);
      assertFalse(Files.exists(path));
    } finally {
      setCacheField("flushError", null);
      wowCache.logicalFiles().register(PageFileNames.layout28(state.identity()), internal,
          false, 3, 0, false);
    }
  }

  // A shared pending batch drains each owned handle before admitting the next file.
  @Test
  public void periodicPendingBatchBalancesCopiesAndHandlesAtOneFileLimit() throws Exception {
    assertPendingAdmission(false);
  }

  // Fatal creation after an earlier completion keeps images protected and reaches the latch.
  @Test
  public void periodicPendingCreationFailureDrainsEarlierFileAtOneFileLimit() throws Exception {
    assertPendingAdmission(true);
  }

  private void assertPendingAdmission(boolean failCreation) throws Exception {
    openLayout31Cache();
    final var originalFiles = files;
    files = Mockito.spy(new ClosableLinkedContainer<Long, File>(1));
    final var handles = WOWCache.class.getDeclaredField("files");
    handles.setAccessible(true);
    handles.set(wowCache, files);
    final var held = new java.util.ArrayList<CachePointer>();
    final var ids = new java.util.ArrayList<Long>();
    for (int component = 9403; component < 9406; component++) {
      final long id = preparePendingPage(component, null);
      ids.add(id);
      held.add(wowCache.loadIfPresent(id, 2, false));
    }
    final var acquired = java.util.Collections.newSetFromMap(
        new java.util.IdentityHashMap<Object, Boolean>());
    final var acquisitions = new java.util.concurrent.atomic.AtomicInteger();
    Mockito.doAnswer(inv -> {
      final var entry = inv.callRealMethod();
      if (entry != null) {
        assertTrue(acquired.add(entry));
        acquisitions.incrementAndGet();
      }
      return entry;
    }).when(files).tryAcquire(Mockito.anyLong());
    Mockito.doAnswer(inv -> {
      assertTrue("Release must match a live acquisition", acquired.remove(inv.getArgument(0)));
      return inv.callRealMethod();
    }).when(files).release(any());
    final var poolField = WOWCache.class.getDeclaredField("bufferPool");
    poolField.setAccessible(true);
    final var pool = Mockito.spy(bufferPool);
    final var copies = java.util.Collections.newSetFromMap(
        new java.util.IdentityHashMap<
            com.jetbrains.youtrackdb.internal.common.directmemory.Pointer, Boolean>());
    Mockito.doAnswer(inv -> {
      final var copy = bufferPool.acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
      assertTrue(copies.add(copy));
      return copy;
    }).when(pool).acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
    Mockito.doAnswer(inv -> {
      assertTrue("A copy must be released exactly once", copies.remove(inv.getArgument(0)));
      bufferPool.release(inv.getArgument(0));
      return null;
    }).when(pool).release(any());
    poolField.set(wowCache, pool);
    final var walField = WOWCache.class.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    final var wal = Mockito.spy(writeAheadLog);
    when(wal.begin()).thenReturn(new LogSequenceNumber(3, 0));
    when(wal.end()).thenReturn(new LogSequenceNumber(4, 20));
    walField.set(wowCache, wal);
    wowCache = Mockito.spy(wowCache);
    Mockito.doReturn(java.util.concurrent.CompletableFuture.completedFuture(null))
        .when(wowCache).schedulePeriodicFlush(any(), Mockito.anyLong());
    final var creations = new java.util.concurrent.atomic.AtomicInteger();
    final var completions = new java.util.concurrent.atomic.AtomicInteger();
    final var firstId = new java.util.concurrent.atomic.AtomicLong();
    final var entered = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var injected = new IOException("later pending creation failed");
    final var observingWrites = new java.util.concurrent.atomic.AtomicBoolean(true);
    Mockito.doAnswer(inv -> {
      assertTrue("Admission must follow completion and handle release", acquired.isEmpty());
      final int number = creations.incrementAndGet();
      assertEquals(number - 1, completions.get());
      final File original = (File) inv.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      if (failCreation && number == 2) {
        Mockito.doThrow(injected).when(wrapper).create();
      }
      Mockito.doAnswer(write -> {
        final List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                write.getArgument(0);
        final var result = original.write(buffers);
        if (!observingWrites.get() || buffers.getFirst().first != 2L * PAGE_SIZE) {
          return result;
        }
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          if (number == 1) {
            firstId.set(wowCache.externalFileId((int) inv.getArgument(1)));
            entered.countDown();
            try {
              assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
              throw new IllegalStateException(interrupted);
            }
          }
          assertEquals(1, acquired.size());
          result.await();
          completions.incrementAndGet();
        };
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    final var paused = WOWCache.class.getDeclaredField("backgroundFlushPaused");
    paused.setAccessible(true);
    final var error = WOWCache.class.getDeclaredField("flushError");
    error.setAccessible(true);
    paused.set(wowCache, false);
    final var task = flushExecutor().submit(() -> new PeriodicFlushTask(wowCache).run());
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      assertEquals(1, creations.get());
      assertEquals(0, completions.get());
      release.countDown();
      task.get(10, TimeUnit.SECONDS);
      assertEquals(failCreation ? 2 : 3, creations.get());
      assertEquals(failCreation ? 1 : 3, completions.get());
      assertEquals(completions.get(), acquisitions.get());
      assertTrue(acquired.isEmpty());
      assertTrue(copies.isEmpty());
      Mockito.doCallRealMethod().when(files).release(any());
      Mockito.verify(pool, Mockito.times(3))
          .acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
      if (failCreation) {
        assertCause((Throwable) error.get(wowCache), injected);
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
        assertMaterializedContents(firstId.get(), 3, 2, 728);
        for (final long id : ids) {
          final var pointer = wowCache.loadIfPresent(id, 2, false);
          assertNotNull(pointer);
          assertEquals(728, pointer.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
          pointer.decrementReadersReferrer();
          if (id != firstId.get()) {
            assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
          }
        }
      } else {
        assertNull(error.get(wowCache));
        assertNull(earliestRetainedSegment());
        for (final long id : ids) {
          assertMaterializedContents(id, 3, 2, 728);
        }
      }
    } finally {
      release.countDown();
      task.get(10, TimeUnit.SECONDS);
      observingWrites.set(false);
      paused.set(wowCache, true);
      error.set(wowCache, null);
      walField.set(wowCache, writeAheadLog);
      poolField.set(wowCache, bufferPool);
      Mockito.doCallRealMethod().when(wowCache).createFileHandle(any(), Mockito.anyInt());
      Mockito.doCallRealMethod().when(files).release(any());
      for (final var pointer : held) {
        pointer.decrementReadersReferrer();
      }
      for (final long id : ids) {
        final var file = files.remove(id);
        if (file != null) {
          if (!file.isOpen()) {
            file.open();
          }
          originalFiles.add(id, file);
        }
      }
      files = originalFiles;
      handles.set(wowCache, files);
    }
  }

  // A dirty lower page without an image cannot become a blank gap under an upper changed page.
  @Test
  public void pendingMissingDirtyImageStopsMinLsnSelectionUntilAvailable() throws Exception {
    final long id = preparePendingPage(9382, null);
    final var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
    dirtyField.setAccessible(true);
    @SuppressWarnings("unchecked")
    final var dirty = (ConcurrentHashMap<PageKey, LogSequenceNumber>) dirtyField.get(wowCache);
    final var lower = new PageKey(wowCache.internalFileId(id), 1);
    dirty.put(lower, new LogSequenceNumber(3, 5));
    final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
    dwlField.setAccessible(true);
    final var original = dwlField.get(wowCache);
    final var dwl = mock(DoubleWriteLog.class);
    dwlField.set(wowCache, dwl);
    try {
      flushWithSelector(id, 2);
      Mockito.verify(dwl, Mockito.never()).write(any(), any(), any());
      assertNull(files.get(id));
      assertFalse(Files.exists(pendingPath(id)));
      final var localField = WOWCache.class.getDeclaredField("localDirtyPages");
      localField.setAccessible(true);
      assertTrue(((Map<?, ?>) localField.get(wowCache)).containsKey(lower));
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
      final var upper = wowCache.loadIfPresent(id, 2, false);
      assertNotNull(upper);
      upper.decrementReadersReferrer();
    } finally {
      dwlField.set(wowCache, original);
    }
    cacheUnwrittenImage(id, 1, 119);
    flushWithSelector(id, 2);
    assertMaterializedContents(id, 3, Map.of(1, 119, 2, 728));
    assertNull(earliestRetainedSegment());
  }

  // Each selector starts with no path or handle and completes checksummed gaps and data.
  @Test
  public void pendingBackgroundSelectorsMaterializeChangedPages() throws Exception {
    for (int selector = 1; selector <= 2; selector++) {
      final long id = preparePendingPage(9300 + selector, null);
      flushWithSelector(id, selector);
      assertMaterializedContents(id, 3, 2, 728);
      assertNull(earliestRetainedSegment());
      reclaim(wowCache).deleteFile(id);
    }
  }

  @Test
  public void selectedFlushOfPendingFileWithoutPagesNeedsNoHandle() throws Exception {
    wowCache.pauseBackgroundFlush();
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9468);
    final int internal = identity.internalId();
    final long id = wowCache.externalFileId(internal);
    wowCache.logicalFiles().register(PageFileNames.layout28(identity), internal, false, 0, 0,
        false);
    setCacheField("callFsync", true);

    wowCache.flush(id);

    assertFalse(wowCache.logicalFiles().live(internal).diskPresent());
    assertNull(files.get(id));
    assertFalse(Files.exists(pendingPath(id)));
    assertNull(cacheField("flushError"));
  }

  @Test
  public void selectedFlushSkipsReservedFileWithoutForcingWal() throws Exception {
    wowCache.pauseBackgroundFlush();
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 9460);
    final long id = wowCache.bookFileId(PageFileNames.layout28(identity),
        wowCache.externalFileId(identity.internalId()), false);
    assertTrue(wowCache.logicalFiles().reserved(identity.internalId()));
    final var wal = Mockito.spy(writeAheadLog);
    setCacheField("writeAheadLog", wal);

    wowCache.flush(id);

    Mockito.verify(wal, Mockito.never()).flush();
    assertNull(files.get(id));
  }

  /** Explicit flush skips a pending row removed by close after initial validation. */
  @Test
  public void explicitFlushSkipsPendingRowClearedDuringWalFlush() throws Exception {
    openLayout31Cache();
    final var cache = wowCache;
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9492);
    final long id = cache.addFile(PageFileNames.layout28(identity));
    final var closing = new ShrinkGate();
    final var forcingWal = new ShrinkGate();
    final var dwl = mock(DoubleWriteLog.class);
    Mockito.doAnswer(call -> {
      closing.block();
      return null;
    }).when(dwl).close();
    setCacheField("doubleWriteLog", dwl);
    final var wal = Mockito.spy(writeAheadLog);
    Mockito.doAnswer(call -> {
      forcingWal.block();
      return null;
    }).when(wal).flush();

    // DWL close runs after the final executor barrier and before the logical table is cleared.
    final var tasks = new RegistrationTasks<Void>(forcingWal);
    try (tasks) {
      try {
        tasks.predecessor = asyncFileExecutor.submit(() -> reclaim(cache).close());
        awaitShrinkGate(closing.entered);
        setCacheField("writeAheadLog", wal);
        tasks.caller = asyncFileExecutor.submit(() -> {
          cache.flush(id);
          return null;
        });
        awaitShrinkGate(forcingWal.entered);
        closing.release.countDown();
        tasks.predecessor.get(10, TimeUnit.SECONDS);
        assertNull(cache.logicalFiles().live(identity.internalId()));
      } finally {
        closing.release.countDown();
      }
    } finally {
      if (Boolean.TRUE.equals(cacheField("closed"))) {
        wowCache = null;
      }
    }
  }

  @Test
  public void wholeCloseDoesNotCreateAnEmptyPendingFile() throws Exception {
    openLayout31Cache();
    wowCache.pauseBackgroundFlush();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9422);
    final long id = wowCache.addFile(PageFileNames.layout28(identity),
        wowCache.externalFileId(identity.internalId()));
    final var path = pendingPath(id);
    assertFalse(Files.exists(path));
    assertEquals(0, wowCache.getFilledUpTo(id));

    assertArrayEquals(new long[0], reclaim(wowCache).close());
    wowCache = null;

    assertFalse(Files.exists(path));
    assertNull(files.get(id));
  }

  private long prepareSavedNonDurablePendingPage(int component) throws Exception {
    wowCache.pauseBackgroundFlush();
    if (wowCache.logicalFiles() == null) {
      openLayout31Cache();
    }
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, component);
    final var name = PageFileNames.layout28(identity);
    final long id = wowCache.addFile(name, wowCache.externalFileId(identity.internalId()), true);
    assertTrue(wowCache.isNonDurable(id));
    assertFalse(wowCache.logicalFiles().live(identity.internalId()).diskPresent());
    assertNull(files.get(id));
    cacheUnwrittenImage(id, 2, 728);
    return id;
  }

  private Path pendingPath(long fileId) {
    final var state = wowCache.logicalFiles().live(wowCache.internalFileId(fileId));
    final var name = PageFileNames.layout28(state.identity());
    final int dot = name.lastIndexOf('.');
    return storagePath.resolve(name.substring(0, dot) + "_" + state.identity().internalId()
        + name.substring(dot));
  }

  private long preparePendingPage(int component, LogSequenceNumber creating) throws Exception {
    final long fileId = registerPendingFixture(component, creating);
    cacheUnwrittenImage(fileId, 2, 728);
    return fileId;
  }

  private long registerPendingFixture(int component, LogSequenceNumber creating) throws Exception {
    wowCache.pauseBackgroundFlush();
    if (wowCache.logicalFiles() == null) {
      openLayout31Cache();
    }
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, component);
    final long fileId = wowCache.externalFileId(identity.internalId());
    wowCache.logicalFiles().register(PageFileNames.layout28(identity), identity.internalId(),
        false, 3, 0, false, creating);
    assertNull(files.get(fileId));
    assertFalse(Files.exists(pendingPath(fileId)));
    return fileId;
  }

  // With only one WAL segment, the real periodic task must use the exclusive phase.
  @Test
  public void periodicTaskMaterializesPendingExclusivePageWithoutOldestPhase() throws Exception {
    assertPendingPeriodicPhase(false);
  }

  // A reader-owned page is not exclusive. Only the oldest-segment phase can write it.
  @Test
  public void periodicTaskMaterializesPendingOldestPageWithoutExclusiveWork() throws Exception {
    assertPendingPeriodicPhase(true);
  }

  private void assertPendingPeriodicPhase(boolean oldest) throws Exception {
    final long id = preparePendingPage(9400, null);
    final var held = oldest ? wowCache.loadIfPresent(id, 2, false) : null;
    final var wal = Mockito.spy(writeAheadLog);
    when(wal.begin()).thenReturn(new LogSequenceNumber(3, 0));
    when(wal.end()).thenReturn(new LogSequenceNumber(oldest ? 4 : 3, 20));
    final var walField = WOWCache.class.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    walField.set(wowCache, wal);
    final var poolField = WOWCache.class.getDeclaredField("bufferPool");
    poolField.setAccessible(true);
    final var pool = Mockito.spy(bufferPool);
    poolField.set(wowCache, pool);
    wowCache = Mockito.spy(wowCache);
    Mockito.doReturn(java.util.concurrent.CompletableFuture.completedFuture(null))
        .when(wowCache).schedulePeriodicFlush(any(), Mockito.anyLong());
    final var paused = WOWCache.class.getDeclaredField("backgroundFlushPaused");
    paused.setAccessible(true);
    try {
      assertEquals(oldest ? 0 : 1, wowCache.getExclusiveWriteCachePagesSize());
      paused.set(wowCache, false);
      onFlushExecutor(() -> new PeriodicFlushTask(wowCache).run());
      assertMaterializedContents(id, 3, 2, 728);
      assertNull(earliestRetainedSegment());
      Mockito.verify(pool, Mockito.times(oldest ? 0 : 1))
          .acquireDirect(false, Intention.COPY_PAGE_DURING_EXCLUSIVE_PAGE_FLUSH);
      Mockito.verify(pool, Mockito.times(oldest ? 1 : 0))
          .acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
      Mockito.verify(wowCache).createFileHandle(any(), Mockito.anyInt());
    } finally {
      paused.set(wowCache, true);
      walField.set(wowCache, writeAheadLog);
      poolField.set(wowCache, bufferPool);
      if (held != null) {
        held.decrementReadersReferrer();
      }
    }
  }

  // The submitted public task must deduplicate a newer lower barrier shared by old segments.
  @Test(timeout = 30_000)
  public void publicSegmentFlushMaterializesPendingPagesAcrossDirtySegments() throws Exception {
    final long id = preparePendingPage(9401, null);
    cacheUnwrittenImage(id, 0, 100);
    cacheUnwrittenImage(id, 1, 101);
    final var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
    dirtyField.setAccessible(true);
    @SuppressWarnings("unchecked")
    final var dirty = (ConcurrentHashMap<PageKey, LogSequenceNumber>) dirtyField.get(wowCache);
    for (int page = 0; page < 3; page++) {
      dirty.put(new PageKey(wowCache.internalFileId(id), page),
          new LogSequenceNumber(page == 0 ? 4 : page + 1, 10));
    }
    final var poolField = WOWCache.class.getDeclaredField("bufferPool");
    poolField.setAccessible(true);
    final var pool = Mockito.spy(bufferPool);
    poolField.set(wowCache, pool);
    final var counts = new TreeMap<Long, Integer>();
    final var held = new java.util.ArrayList<CachePointer>();
    for (int page = 0; page < 3; page++) {
      held.add(wowCache.loadIfPresent(id, page, false));
    }
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(inv -> {
      final File original = (File) inv.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(write -> {
        final List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                write.getArgument(0);
        for (final var buffer : buffers) {
          for (long offset = buffer.first;
              offset < buffer.first + buffer.second.limit(); offset += PAGE_SIZE) {
            counts.merge(offset / PAGE_SIZE, 1, Integer::sum);
          }
        }
        return original.write(buffers);
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    try {
      wowCache.flushTillSegment(5);
      assertMaterializedContents(id, 3, Map.of(0, 100, 1, 101, 2, 728));
      assertEquals(Map.of(0L, 1, 1L, 1, 2L, 1), counts);
      Mockito.verify(pool, Mockito.times(3))
          .acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
      assertNull(earliestRetainedSegment());
      assertTrue(dirty.isEmpty());
    } finally {
      for (final var pointer : held) {
        pointer.decrementReadersReferrer();
      }
      poolField.set(wowCache, bufferPool);
    }
  }

  @Test
  public void pendingLogicalAllocationRejectsOversizedIndex() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9121);
    final var fileId = wowCache.externalFileId(identity.internalId());
    wowCache.logicalFiles().register(PageFileNames.layout28(identity), identity.internalId(),
        false, 0, 0, false);
    try {
      for (long index : new long[] {4294967296L, Long.MAX_VALUE,
          Integer.MAX_VALUE / PAGE_SIZE}) {
        assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, index, false));
        assertEquals(0, wowCache.getFilledUpTo(fileId));
      }
    } finally {
      wowCache.logicalFiles().forget(identity.internalId());
    }
  }

  // Both explicit flush forms create absent files, fill gaps and publish only completed data.
  @Test
  public void explicitFlushCreatesPendingFilesAndVerificationIncludesThem() throws Exception {
    final long first = preparePendingPage(9210, null);
    final long second = preparePendingPage(9211, null);
    final var notifications = new java.util.ArrayList<Integer>();
    try (var observation = wowCache.observePhysicalCreation(notifications::add)) {
      wowCache.flush(first);
      assertMaterializedContents(first, 3, 2, 728);
      assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(second)).diskPresent());
      wowCache.flush();
      assertMaterializedContents(second, 3, 2, 728);
      final long third = preparePendingPage(9212, null);
      final var messages = new StringBuilder();
      assertEquals(0, wowCache.checkStoredPages(messages::append).length);
      assertMaterializedContents(third, 3, 2, 728);
      assertTrue(messages.toString().contains("Start verification"));
      assertEquals(3, notifications.size());
      assertEquals(3, new java.util.HashSet<>(notifications).size());
      final var empty = new PageFileIdentity(PageFileRole.RECORD_DATA, 9213);
      wowCache.logicalFiles().register(PageFileNames.layout28(empty), empty.internalId(),
          false, 0, 0, false);
      assertEquals(0, wowCache.checkStoredPages(null).length);
      assertNull(files.get(wowCache.externalFileId(empty.internalId())));
      assertEquals(3, notifications.size());
    }
  }

  // Both selectors force the maximum creating/changing dependency before DWL, creation,
  // data submission and the existing file-force boundary. Null creation adds no dependency.
  @Test
  public void pendingBackgroundDependencyOrderAndForce() throws Exception {
    for (int selector = 1; selector <= 2; selector++) {
      for (int variant = 0; variant < 3; variant++) {
        final var creating = variant == 2 ? null : new LogSequenceNumber(8, 40);
        final var changing = new LogSequenceNumber(variant == 0 ? 7 : 9, 20);
        final var required = variant == 0 ? creating : changing;
        final long id = preparePendingPage(9350 + selector * 3 + variant, creating);
        cacheUnwrittenImage(id, 0, 100);
        cacheUnwrittenImage(id, 1, 101);
        final var setEnd = CachePointer.class.getDeclaredMethod("setEndLSN",
            LogSequenceNumber.class);
        setEnd.setAccessible(true);
        for (int page = 0; page < 3; page++) {
          final var pointer = wowCache.loadIfPresent(id, page, false);
          // The largest changing dependency is in the middle, not at either scan endpoint.
          setEnd.invoke(pointer, page == 1 ? changing : new LogSequenceNumber(6, page + 1));
          pointer.decrementReadersReferrer();
        }
        final var events = new java.util.ArrayList<String>();
        final var flushed = new java.util.concurrent.atomic.AtomicReference<>(
            new LogSequenceNumber(5, 0));
        final var advances = new java.util.ArrayDeque<>(List.of(
            new LogSequenceNumber(6, 2), new LogSequenceNumber(7, 20),
            new LogSequenceNumber(8, 40), new LogSequenceNumber(9, 20)));
        final var wal = Mockito.spy(writeAheadLog);
        when(wal.getFlushedLsn()).thenAnswer(inv -> flushed.get());
        Mockito.doAnswer(inv -> {
          events.add("wal");
          flushed.set(advances.removeFirst());
          return null;
        }).when(wal).flush();
        final var walField = WOWCache.class.getDeclaredField("writeAheadLog");
        walField.setAccessible(true);
        walField.set(wowCache, wal);
        final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
        dwlField.setAccessible(true);
        final var original = dwlField.get(wowCache);
        final var dwl = mock(DoubleWriteLog.class);
        when(dwl.write(any(), any(), any())).thenAnswer(inv -> {
          assertEquals(required, flushed.get());
          events.add("dwl");
          return new DoubleWriteLog.AppendResult(1L, true, 1L);
        });
        dwlField.set(wowCache, dwl);
        final var sync = WOWCache.class.getDeclaredField("callFsync");
        sync.setAccessible(true);
        sync.setBoolean(wowCache, true);
        if (!Mockito.mockingDetails(wowCache).isSpy()) {
          wowCache = Mockito.spy(wowCache);
        }
        Mockito.doAnswer(inv -> {
          final File file = (File) inv.callRealMethod();
          final var wrapper = mock(File.class, Mockito.withSettings()
              .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(file)));
          Mockito.doAnswer(write -> {
            assertTrue(events.contains("create"));
            events.add("data");
            return file.write(write.getArgument(0));
          }).when(wrapper).write(Mockito.anyList());
          Mockito.doAnswer(force -> {
            assertTrue(events.contains("data"));
            events.add("force");
            file.synch();
            return null;
          }).when(wrapper).synch();
          return wrapper;
        }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
        try (var observation = wowCache.observePhysicalCreation(file -> {
          assertEquals(required, flushed.get());
          assertEquals("dwl", events.getLast());
          assertTrue(events.subList(0, events.size() - 1).stream().allMatch("wal"::equals));
          events.add("create");
        })) {
          flushWithSelector(id, selector);
          assertEquals("force", events.getLast());
          assertMaterializedContents(id, 3, Map.of(0, 100, 1, 101, 2, 728));
        } finally {
          dwlField.set(wowCache, original);
          walField.set(wowCache, writeAheadLog);
          sync.setBoolean(wowCache, false);
        }
        reclaim(wowCache).deleteFile(id);
      }
    }
  }

  // Creation failure from either selector latches the original cause, keeps the only image
  // and its recovery boundary, and prevents a public retry from touching the path again.
  @Test
  public void pendingBackgroundCreationFailureLatchesAndRetainsProtection() throws Exception {
    for (int selector = 1; selector <= 2; selector++) {
      if (selector == 2) {
        setUp();
      }
      final long id = preparePendingPage(9370 + selector, null);
      final var cause = new IOException("background creation failure");
      final var notifications = new java.util.ArrayList<Integer>();
      try (var observation = wowCache.observePhysicalCreation(file -> {
        notifications.add(file);
        throw new java.io.UncheckedIOException(cause);
      })) {
        final int selected = selector;
        assertCause(assertThrows(Exception.class, () -> flushWithSelector(id, selected)), cause);
        assertEquals(Long.valueOf(3), earliestRetainedSegment());
        final var cached = wowCache.loadIfPresent(id, 2, false);
        assertNotNull(cached);
        assertEquals(728, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
        cached.decrementReadersReferrer();
        assertCause(assertThrows(Exception.class, () -> wowCache.flush(id)), cause);
        assertEquals(1, notifications.size());
      } finally {
        final var error = WOWCache.class.getDeclaredField("flushError");
        error.setAccessible(true);
        error.set(wowCache, null);
        reclaim(wowCache).deleteFile(id);
      }
    }
  }

  @Test(timeout = 60_000)
  public void pendingFixtureBackgroundAdmissionClosesOnlyIfContainerDoesNotOwnHandle()
      throws Exception {
    for (final boolean inserted : List.of(false, true)) {
      if (inserted) {
        setUp();
      }
      openLayout31Cache();
      files = Mockito.spy(files);
      setCacheField("files", files);
      wowCache = Mockito.spy(wowCache);
      final var handle = new AtomicReference<File>();
      Mockito.doAnswer(call -> {
        final var created = (File) call.callRealMethod();
        handle.set(created);
        return created;
      }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
      final var commitThread = flushExecutor().submit(Thread::currentThread)
          .get(10, TimeUnit.SECONDS);
      final long id = preparePendingPage(inserted ? 9373 : 9374, null);
      final int internalId = wowCache.internalFileId(id);
      final var path = pendingPath(id);
      final var failure = new IllegalStateException("Background admission failed");
      Mockito.doAnswer(call -> {
        assertTrue(handle.get().isOpen());
        if (inserted) {
          call.callRealMethod();
        }
        throw failure;
      }).when(files).add(eq(id), any());
      final var creationThread = new AtomicReference<Thread>();
      try (var observation =
          wowCache.observePhysicalCreation(created -> creationThread.set(Thread.currentThread()))) {
        final var reported = assertThrows(Exception.class, () -> flushWithSelector(id, 1));
        final var latched = (PageFileFailure) cacheField("flushError");
        assertNotNull(latched);
        assertSame(failure, latched.getCause());
        assertCause(reported, latched);
        assertSame(commitThread, creationThread.get());
        assertSame(inserted ? handle.get() : null, files.get(id));
        assertEquals("Container ownership decides whether to close", inserted,
            handle.get().isOpen());
        assertEquals(inserted ? 1 : 0, files.openFilesCount());
        assertRegistrationPathCount(1);
        assertArrayEquals(new byte[0], Files.readAllBytes(path));
        assertNull(pendingOwners().get(internalId));
        assertPendingExtents(id);
        final var cached = wowCache.loadIfPresent(id, 2, false);
        assertNotNull(cached);
        try {
          assertEquals(728, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
        } finally {
          cached.decrementReadersReferrer();
        }
      } finally {
        setCacheField("flushError", null);
        if (files.get(id) == null && handle.get() != null && handle.get().isOpen()) {
          handle.get().close();
        }
        reclaim(wowCache).deleteFile(id);
        Mockito.doCallRealMethod().when(files).add(eq(id), any());
      }
    }
  }

  // Exclusive creation refuses foreign bytes and latches the original filesystem cause.
  @Test
  public void pendingCreationRefusesExistingPathAndRetainsImage() throws Exception {
    final long fileId = preparePendingPage(9230, null);
    final var path = pendingPath(fileId);
    final byte[] sentinel = {1, 4, 9, 16};
    Files.write(path, sentinel);
    final var notifications = new java.util.ArrayList<Integer>();
    try (var observation = wowCache.observePhysicalCreation(notifications::add)) {
      final var failure = assertThrows(Exception.class, () -> wowCache.flush(fileId));
      Throwable cause = failure;
      while (cause.getCause() != null) {
        cause = cause.getCause();
      }
      assertTrue(cause.toString(), cause instanceof java.nio.file.FileAlreadyExistsException);
      assertArrayEquals(sentinel, Files.readAllBytes(path));
      assertTrue(notifications.isEmpty());
      assertNull(files.get(fileId));
      final var retained = wowCache.loadIfPresent(fileId, 2, false);
      assertNotNull(retained);
      retained.decrementReadersReferrer();
      assertThrows(Exception.class, () -> wowCache.flush());
    } finally {
      Files.deleteIfExists(reclaim(pendingPath(fileId)));
      setCacheField("flushError", null);
    }
  }

  // Notification precedes channel open. Failure afterward is fatal even for a non-durable file.
  @Test
  public void pendingHeaderFailureNotifiesOnceAndNeverRetries() throws Exception {
    final long fileId = prepareSavedNonDurablePendingPage(9231);
    final int internalId = wowCache.internalFileId(fileId);
    final var originalFailure = new IOException("channel setup denied");
    final var notifications = new java.util.ArrayList<Integer>();
    try (var observation = wowCache.observePhysicalCreation(id -> {
      notifications.add(id);
      throw new java.io.UncheckedIOException(originalFailure);
    })) {
      final var failure = assertThrows(Exception.class, () -> wowCache.flush(fileId));
      assertCause(failure, originalFailure);
      assertEquals(List.of(internalId), notifications);
      assertTrue(Files.exists(pendingPath(fileId)));
      assertFalse(wowCache.logicalFiles().live(internalId).diskPresent());
      assertNull(files.get(fileId));
      assertCause(assertThrows(Exception.class, () -> wowCache.flush(fileId)), originalFailure);
      assertEquals(1, notifications.size());
      final var retained = wowCache.loadIfPresent(fileId, 2, false);
      assertNotNull(retained);
      assertEquals(728, retained.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      retained.decrementReadersReferrer();
    } finally {
      Files.deleteIfExists(reclaim(pendingPath(fileId)));
      setCacheField("flushError", null);
    }
  }

  // Failure opening the created directory entry still follows exactly one creation notification.
  @Test
  public void pendingHeaderOpenFailureLatchesFilesystemCause() throws Exception {
    final long fileId = preparePendingPage(9232, null);
    final var notifications = new java.util.ArrayList<Integer>();
    try (var observation = wowCache.observePhysicalCreation(id -> {
      notifications.add(id);
      try {
        Files.delete(pendingPath(fileId));
        Files.createDirectory(pendingPath(fileId));
      } catch (IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
    })) {
      final var failure = assertThrows(Exception.class, () -> wowCache.flush(fileId));
      Throwable original = failure;
      while (original.getCause() != null) {
        original = original.getCause();
      }
      assertTrue(original.toString(), original instanceof java.nio.file.FileSystemException);
      assertEquals(List.of(wowCache.internalFileId(fileId)), notifications);
      assertNull(files.get(fileId));
      assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskPresent());
      assertCause(assertThrows(Exception.class, () -> wowCache.flush()), original);
    } finally {
      Files.deleteIfExists(reclaim(pendingPath(fileId)));
      setCacheField("flushError", null);
    }
  }

  // Several files share each durable batch. Both dependency orders span two batch boundaries.
  @Test
  public void sharedPendingBatchesForceEveryCreationAndCopyDependency() throws Exception {
    openLayout31Cache();
    final var wal = Mockito.spy(writeAheadLog);
    final var durable = new java.util.concurrent.atomic.AtomicLong();
    when(wal.getFlushedLsn()).thenAnswer(inv -> new LogSequenceNumber(durable.get(), 0));
    Mockito.doAnswer(inv -> {
      durable.incrementAndGet();
      return null;
    }).when(wal).flush();
    final var walField = WOWCache.class.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    walField.set(wowCache, wal);
    final var chunkLimit = WOWCache.class.getDeclaredField("chunkSize");
    chunkLimit.setAccessible(true);
    chunkLimit.set(wowCache, 1);
    final var dependencies = new java.util.HashMap<Integer, Long>();
    final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
    dwlField.setAccessible(true);
    final var original = dwlField.get(wowCache);
    final var dwl = mock(DoubleWriteLog.class);
    final var batches = new java.util.concurrent.atomic.AtomicInteger();
    when(dwl.write(any(), any(), any())).thenAnswer(inv -> {
      final it.unimi.dsi.fastutil.ints.IntArrayList ids = inv.getArgument(1);
      assertTrue("A batch must contain several files", ids.size() > 1);
      for (int i = 0; i < ids.size(); i++) {
        assertTrue("DWL dependency " + ids.getInt(i),
            durable.get() >= dependencies.get(ids.getInt(i)));
      }
      batches.incrementAndGet();
      return new DoubleWriteLog.AppendResult(1L, false, 1L);
    });
    dwlField.set(wowCache, dwl);
    try (var observation =
        wowCache.observePhysicalCreation(internal -> assertTrue("creation dependency " + internal,
            durable.get() >= dependencies.get(internal)))) {
      for (int order = 0; order < 2; order++) {
        durable.set(0);
        for (int index = 0; index < 8; index++) {
          final long creating = order == 0 ? 8 + index : 2;
          final long changing = order == 0 ? 2 : 20 + index;
          final long id = preparePendingPage(9280 + order * 8 + index,
              new LogSequenceNumber(creating, 0));
          dependencies.put(wowCache.internalFileId(id), Math.max(creating, changing));
          final var pointer = wowCache.loadIfPresent(id, 2, false);
          final var setEnd = CachePointer.class.getDeclaredMethod("setEndLSN",
              LogSequenceNumber.class);
          setEnd.setAccessible(true);
          setEnd.invoke(pointer, new LogSequenceNumber(changing, 0));
          pointer.decrementReadersReferrer();
        }
        wowCache.flush();
      }
      assertEquals(4, batches.get());
    } finally {
      dwlField.set(wowCache, original);
    }
  }

  // Memory-only registry membership cannot authorize physical creation or lose the changed image.
  @Test
  public void pendingCreationRejectsUnsavedRegistryMembership() throws Exception {
    final long id = preparePendingPage(9260, null);
    final int internal = wowCache.internalFileId(id);
    final var state = wowCache.logicalFiles().live(internal);
    wowCache.logicalFiles().register(PageFileNames.layout28(state.identity()), internal,
        true, 3, 0, false);
    final var registry = WOWCache.class.getDeclaredField("nonDurableFileIds");
    registry.setAccessible(true);
    registry.set(wowCache, new IntOpenHashSet(new int[] {internal}));
    try {
      assertThrows(Exception.class, () -> wowCache.flush(id));
      assertFalse(Files.exists(pendingPath(id)));
      assertNull(files.get(id));
      assertNotNull(cachedCoverage());
      final var retained = wowCache.loadIfPresent(id, 2, false);
      assertNotNull(retained);
      retained.decrementReadersReferrer();
      assertThrows(Exception.class, () -> wowCache.flush(id));
    } finally {
      registry.set(wowCache, new IntOpenHashSet());
      wowCache.logicalFiles().register(PageFileNames.layout28(state.identity()), internal,
          false, 3, 0, false);
      setCacheField("flushError", null);
    }
  }

  // A primary write failure after removal must not authorize a later memory-only re-registration.
  @Test
  public void pendingCreationRejectsRegistryEvidenceAfterFailedRemoval() throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9296);
    final long retainedId = prepareSavedNonDurablePendingPage(9297);
    final int internal = wowCache.internalFileId(id);
    final int retainedInternal = wowCache.internalFileId(retainedId);
    final var registry = WOWCache.class.getDeclaredField("nonDurableFileIds");
    registry.setAccessible(true);
    registry.set(wowCache, new IntOpenHashSet(new int[] {retainedInternal}));
    final var save = WOWCache.class.getDeclaredMethod("writeNonDurableRegistry");
    save.setAccessible(true);
    final var originalFailure = new IOException("primary registry write denied");
    final var writes = new java.util.concurrent.atomic.AtomicInteger();
    try (var io = Mockito.mockStatic(com.jetbrains.youtrackdb.internal.common.io.IOUtils.class,
        Mockito.CALLS_REAL_METHODS)) {
      io.when(() -> com.jetbrains.youtrackdb.internal.common.io.IOUtils.writeByteBuffer(
          any(ByteBuffer.class), any(java.nio.channels.FileChannel.class), Mockito.eq(0L)))
          .thenAnswer(inv -> {
            if (writes.incrementAndGet() == 2) {
              throw originalFailure;
            }
            return inv.callRealMethod();
          });
      assertSame(originalFailure,
          assertThrows(InvocationTargetException.class, () -> save.invoke(wowCache)).getCause());
    }
    assertEquals("shadow must finish before the primary write fails", 2, writes.get());
    final var read = WOWCache.class.getDeclaredMethod("readNonDurableRegistry");
    read.setAccessible(true);
    assertEquals(new IntOpenHashSet(new int[] {retainedInternal}), read.invoke(wowCache));

    // Re-register only in memory. The failed save must not restore this ID's creation evidence.
    registry.set(wowCache, new IntOpenHashSet(new int[] {internal, retainedInternal}));
    try {
      final var failure = assertThrows(Exception.class, () -> wowCache.flush(id));
      final var error = WOWCache.class.getDeclaredField("flushError");
      error.setAccessible(true);
      final var fatal = (Throwable) error.get(wowCache);
      assertNotNull(fatal);
      assertTrue(fatal.getMessage().contains("lacks registry evidence"));
      assertCause(failure, fatal);
      assertFalse(Files.exists(pendingPath(id)));
      assertNull(files.get(id));
      assertFalse(wowCache.logicalFiles().live(internal).diskPresent());
      final var retained = wowCache.loadIfPresent(id, 2, false);
      assertNotNull(retained);
      retained.decrementReadersReferrer();
      assertCause(assertThrows(Exception.class, () -> wowCache.flush(id)), fatal);
      assertSame(fatal, error.get(wowCache));
    } finally {
      save.invoke(wowCache);
      setCacheField("flushError", null);
    }
  }

  // A stale task cannot create the backing path of a replacement incarnation.
  @Test
  public void pendingCreationRejectsObsoleteIncarnation() throws Exception {
    final long id = preparePendingPage(9261, null);
    final int internal = wowCache.internalFileId(id);
    final var state = wowCache.logicalFiles().live(internal);
    wowCache.logicalFiles().forget(internal);
    wowCache.logicalFiles().register(PageFileNames.layout28(state.identity()), internal,
        false, 3, 0, false);
    final var create = WOWCache.class.getDeclaredMethod("createPendingPageFile",
        int.class, LogicalPageFileTable.State.class);
    create.setAccessible(true);
    try {
      final var failure = assertThrows(InvocationTargetException.class,
          () -> create.invoke(wowCache, internal, state));
      assertTrue(failure.getCause().getMessage().contains("Obsolete"));
      assertFalse(Files.exists(pendingPath(id)));
      assertThrows(Exception.class, () -> wowCache.flush(id));
    } finally {
      setCacheField("flushError", null);
    }
  }

  // Real creation and admission precede reservation failure, which is fatal for non-durable data.
  @Test
  public void pendingReservationFailureIsFatalAfterAdmission() throws Exception {
    pendingInitializationFailure(false);
  }

  // Failure of a blank gap write after admission keeps the image and the original fatal cause.
  @Test
  public void pendingBlankInitializationFailureIsFatalAfterAdmission() throws Exception {
    pendingInitializationFailure(true);
  }

  private void pendingInitializationFailure(boolean blank) throws Exception {
    final long id = prepareSavedNonDurablePendingPage(blank ? 9266 : 9265);
    final var originalFailure = new IOException("pending initialization denied");
    wowCache = Mockito.spy(wowCache);
    final var injectFailure = new java.util.concurrent.atomic.AtomicBoolean(true);
    final var admitted = new java.util.concurrent.atomic.AtomicReference<File>();
    Mockito.doAnswer(inv -> {
      final File original = (File) inv.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      if (blank) {
        Mockito.doAnswer(write -> {
          if (injectFailure.get()) {
            throw originalFailure;
          }
          return original.write(write.getArgument(0));
        }).when(wrapper).write(Mockito.anyList());
      } else {
        Mockito.doAnswer(reserve -> {
          if (injectFailure.get()) {
            throw originalFailure;
          }
          original.reserveSpaceThrough(reserve.getArgument(0));
          return null;
        }).when(wrapper).reserveSpaceThrough(Mockito.anyLong());
      }
      admitted.set(wrapper);
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    try {
      final var failure = assertThrows(Exception.class, () -> wowCache.flush(id));
      assertCause(failure, originalFailure);
      final var error = WOWCache.class.getDeclaredField("flushError");
      error.setAccessible(true);
      final var fatal = (Throwable) error.get(wowCache);
      assertNotNull(fatal);
      assertCause(fatal, originalFailure);
      for (final var permission : expectedAndRecoveryPermissions()) {
        assertCause(assertThrows(IOException.class, () -> registerForAdmission(id, permission)),
            fatal);
        assertPendingExtents(id);
      }
      assertSame(admitted.get(), files.get(id));
      assertTrue(Files.exists(pendingPath(id)));
      assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
      final var retained = wowCache.loadIfPresent(id, 2, false);
      assertNotNull(retained);
      retained.decrementReadersReferrer();
      assertCause(assertThrows(Exception.class, () -> wowCache.flush(id)), originalFailure);
      assertSame(fatal, error.get(wowCache));
      final var entry = files.acquire(id);
      assertNotNull(entry);
      files.release(entry);
    } finally {
      injectFailure.set(false);
      setCacheField("flushError", null);
    }
  }

  // In this pending fixture, expected admission reuses the handle after retryable data I/O.
  @Test
  public void pendingNonDurableBackgroundFailureRetriesOwnedHandle() throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9267);
    wowCache = Mockito.spy(wowCache);
    final var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
    Mockito.doAnswer(inv -> {
      final File original = (File) inv.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(write -> {
        final java.util.List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                write.getArgument(0);
        if (buffers.getFirst().first == 2L * PAGE_SIZE && fail.getAndSet(false)) {
          throw new IOException("retryable data failure");
        }
        return original.write(buffers);
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    flushWithSelector(id, 1);
    assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
    final var error = WOWCache.class.getDeclaredField("flushError");
    error.setAccessible(true);
    assertNull(error.get(wowCache));
    final var ownedHandle = files.get(id);
    final var bytes = Files.readAllBytes(pendingPath(id));
    for (final var permission : java.util.Arrays.asList(null, RecoveryFilePermission.OPEN_ONLY)) {
      assertTrue(registerForAdmission(id, permission));
      assertSame(ownedHandle, files.get(id));
      assertArrayEquals(bytes, Files.readAllBytes(pendingPath(id)));
      assertPendingExtents(id);
    }
    flushWithSelector(id, 1);
    assertMaterializedContents(id, 3, 2, 728);
    Mockito.verify(wowCache).createFileHandle(any(), Mockito.anyInt());
  }

  // Incomplete first data I/O must retain cache images and keep the disk route unpublished.
  @Test
  public void pendingFirstWritePublishesOnlyAfterCompletion() throws Exception {
    final long id = preparePendingPage(9268, null);
    final int internalId = wowCache.internalFileId(id);
    final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
    dwlField.setAccessible(true);
    final var originalDwl = dwlField.get(wowCache);
    final var dwl = mock(DoubleWriteLog.class);
    final var saved = new java.util.concurrent.atomic.AtomicReference<byte[]>();
    when(dwl.write(any(), any(), any())).thenAnswer(inv -> {
      final java.util.ArrayList<ByteBuffer> buffers = inv.getArgument(0);
      final byte[] bytes = new byte[PAGE_SIZE];
      buffers.getFirst().duplicate().position(0).get(bytes);
      saved.set(bytes);
      return new DoubleWriteLog.AppendResult(1L, false, 1L);
    });
    when(dwl.loadPage(eq(wowCache.internalFileId(id)), eq(2), any())).thenAnswer(inv -> {
      final var direct = bufferPool.acquireDirect(false, Intention.LOAD_PAGE_FROM_DISK);
      direct.getNativeByteBuffer().put(0, saved.get());
      return direct;
    });
    dwlField.set(wowCache, dwl);
    wowCache = Mockito.spy(wowCache);
    final var entered = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    Mockito.doAnswer(inv -> {
      final File original = (File) inv.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(write -> {
        final var result = original.write(write.getArgument(0));
        final java.util.List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                write.getArgument(0);
        if (buffers.getFirst().first != 2L * PAGE_SIZE) {
          return result;
        }
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          entered.countDown();
          try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
          } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
          }
          result.await();
        };
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    final var flush = asyncFileExecutor.submit(() -> {
      wowCache.flush(id);
      return null;
    });
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
      assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskExtent());
      assertTrue(cachedCoverage().covers(internalId, 2,
          wowCache.lifetimeToken(internalId)));
      final var retained = wowCache.loadIfPresent(id, 2, false);
      assertNotNull(retained);
      assertEquals(728, retained.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      retained.decrementReadersReferrer();
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
      final var load = WOWCache.class.getDeclaredMethod("loadFileContent",
          int.class, long.class, boolean.class, boolean.class, long.class);
      load.setAccessible(true);
      final var fromDwl = (CachePointer) load.invoke(wowCache,
          wowCache.internalFileId(id), 2L, true, false, 0L);
      assertNotNull(fromDwl);
      fromDwl.incrementReadersReferrer();
      assertEquals(728, fromDwl.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      fromDwl.decrementReadersReferrer();
      Mockito.verify(dwl).loadPage(eq(wowCache.internalFileId(id)), eq(2), any());
    } finally {
      release.countDown();
      flush.get(10, TimeUnit.SECONDS);
      dwlField.set(wowCache, originalDwl);
    }
    assertFalse(cachedCoverage().covers(internalId, 2,
        wowCache.lifetimeToken(internalId)));
    final var entry = files.acquire(id);
    assertNotNull(entry);
    files.release(entry);
    assertMaterializedContents(id, 3, 2, 728);
  }

  // The pending fixture leaves a gap below a changed page. Publication can cross the gap
  // after the loader misses the double-write log, while it still owns the shared page key.
  @Test
  public void pendingFixtureGapLoadRetriesAfterWrittenExtentPublication() throws Exception {
    final long id = preparePendingPage(9269, null);
    final int internalId = wowCache.internalFileId(id);
    final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
    dwlField.setAccessible(true);
    final var originalDwl = dwlField.get(wowCache);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(1L, false, 1L));
    final var missed = new CountDownLatch(1);
    final var resume = new CountDownLatch(1);
    when(dwl.loadPage(eq(internalId), eq(1), any())).thenAnswer(call -> {
      missed.countDown();
      assertTrue("Loader must resume after publication", resume.await(10, TimeUnit.SECONDS));
      return null;
    });
    dwlField.set(wowCache, dwl);

    // Block the read only after the gap write releases its exclusive page key.
    final var written = new CountDownLatch(1);
    final var publish = new CountDownLatch(1);
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(invocation -> {
      final File original = (File) invocation.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(call -> {
        final var result = original.write(call.getArgument(0));
        final List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                call.getArgument(0);
        if (buffers.getFirst().first != 2L * PAGE_SIZE) {
          return result;
        }
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          result.await();
          written.countDown();
          try {
            assertTrue("Writer must resume after the loader misses",
                publish.await(10, TimeUnit.SECONDS));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Writer gate interrupted", interrupted);
          }
        };
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), eq(internalId));

    final var flush = asyncFileExecutor.submit(() -> wowCache.flush(id));
    Future<Long> load = null;
    try {
      assertTrue("Gap must be written before the loader takes its key",
          written.await(10, TimeUnit.SECONDS));
      load = asyncFileExecutor.submit(() -> {
        final var page = wowCache.loadOrAdd(id, 1, true);
        try {
          return page.getBuffer().getLong(0);
        } finally {
          page.decrementReadersReferrer();
        }
      });
      assertTrue("Loader must miss before extent publication", missed.await(10, TimeUnit.SECONDS));
      publish.countDown();
      // Flush cleanup can need the loader's stripe. Wait only for extent publication here.
      final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (wowCache.logicalFiles().live(internalId).diskExtent() != 3
          && System.nanoTime() - deadline < 0) {
        Thread.onSpinWait();
      }
      assertEquals(3, wowCache.logicalFiles().live(internalId).diskExtent());
      resume.countDown();
      flush.get(10, TimeUnit.SECONDS);
      assertEquals(WOWCache.MAGIC_NUMBER_WITH_CHECKSUM, load.get(10, TimeUnit.SECONDS).longValue());
    } finally {
      publish.countDown();
      resume.countDown();
      try {
        flush.get(10, TimeUnit.SECONDS);
      } finally {
        try {
          if (load != null && !load.isDone()) {
            load.get(10, TimeUnit.SECONDS);
          }
        } finally {
          dwlField.set(wowCache, originalDwl);
        }
      }
    }
  }

  // Pending initialization failure drains writes already submitted for another pending file.
  @Test
  public void pendingInitializationFailureDrainsEarlierFileAndRetainsProtection() throws Exception {
    final long first = preparePendingPage(9270, null);
    final long second = preparePendingPage(9271, null);
    wowCache = Mockito.spy(wowCache);
    final var injectFailure = new java.util.concurrent.atomic.AtomicBoolean(true);
    final var writes = new java.util.concurrent.atomic.AtomicInteger();
    final var drained = new java.util.concurrent.atomic.AtomicBoolean();
    final var cause = new IOException("second pending reservation");
    Mockito.doAnswer(inv -> {
      final File original = (File) inv.callRealMethod();
      final var wrapper = mock(File.class, Mockito.withSettings()
          .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(original)));
      Mockito.doAnswer(reserve -> {
        if (injectFailure.get() && writes.get() > 0) {
          throw cause;
        }
        original.reserveSpaceThrough(reserve.getArgument(0));
        return null;
      }).when(wrapper).reserveSpaceThrough(Mockito.anyLong());
      Mockito.doAnswer(write -> {
        final var result = original.write(write.getArgument(0));
        final java.util.List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                write.getArgument(0);
        if (buffers.getFirst().first != 2L * PAGE_SIZE) {
          return result;
        }
        writes.incrementAndGet();
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          result.await();
          drained.set(true);
        };
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    try {
      assertCause(assertThrows(Exception.class, () -> wowCache.flush()), cause);
      assertTrue(drained.get());
      assertEquals(Long.valueOf(3), earliestRetainedSegment());
      for (long id : new long[] {first, second}) {
        final var retained = wowCache.loadIfPresent(id, 2, false);
        assertNotNull(retained);
        retained.decrementReadersReferrer();
        final var entry = files.acquire(id);
        assertNotNull(entry);
        files.release(entry);
      }
    } finally {
      injectFailure.set(false);
      setCacheField("flushError", null);
    }
  }

  // A pending canonical file exposes cached allocation to readers and backup without a handle.
  @Test
  public void pendingLogicalExtentSurvivesCacheMissAndShrinksWithoutDisk() throws Exception {
    openLayout31Cache();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9100);
    final var name = PageFileNames.layout28(identity);
    final var fileId = wowCache.externalFileId(identity.internalId());
    wowCache.logicalFiles().register(name, identity.internalId(), false, 0, 0, false);
    try {
      final var page = wowCache.loadOrAdd(fileId, 4, false);
      try {
        page.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, 731);
        wowCache.store(fileId, 4, page);
      } finally {
        page.decrementReadersReferrer();
      }
      assertEquals(5, wowCache.getFilledUpTo(fileId));
      assertEquals(5, wowCache.physicalSizeForBackupSnapshot(fileId));
      assertEquals(0, wowCache.logicalFiles().live(identity.internalId()).diskExtent());
      for (int reader = 0; reader < 3; reader++) {
        final var cached = reader == 0 ? wowCache.loadOrAdd(fileId, 4, false)
            : reader == 1 ? wowCache.loadIfPresent(fileId, 4, false)
                : wowCache.load(fileId, 4, new ModifiableBoolean(), false);
        try {
          assertEquals(731, cached.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
        } finally {
          cached.decrementReadersReferrer();
        }
      }
      final var gap = wowCache.loadOrAdd(fileId, 2, false);
      try {
        assertEquals(0, gap.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        gap.decrementReadersReferrer();
      }
      assertNull(wowCache.loadIfPresent(fileId, 3, false));
      assertNull(files.get(fileId));
      assertTrue(wowCache.shrinkFile(fileId, 2L * PAGE_SIZE));
      assertEquals(2, wowCache.physicalSizeForBackupSnapshot(fileId));
      assertNull(wowCache.loadIfPresent(fileId, 4, false));
      assertFalse(wowCache.shrinkFile(fileId, 2L * PAGE_SIZE));
    } finally {
      wowCache.shrinkFile(fileId, 0);
      wowCache.logicalFiles().forget(identity.internalId());
    }
  }

  // The maximum creating/changing dependency must be durable before DWL and actual creation.
  @Test
  public void pendingCreationForcesMaximumDependencyBeforeDwl() throws Exception {
    final var creating = new LogSequenceNumber(8, 40);
    final var changing = new LogSequenceNumber(9, 20);
    final long first = preparePendingPage(9220, creating);
    final long second = preparePendingPage(9221, null);
    final var pointer = wowCache.loadIfPresent(second, 2, false);
    final var setEnd = CachePointer.class.getDeclaredMethod("setEndLSN", LogSequenceNumber.class);
    setEnd.setAccessible(true);
    setEnd.invoke(pointer, changing);
    pointer.decrementReadersReferrer();
    final var wal = Mockito.spy(writeAheadLog);
    final var flushed = new java.util.concurrent.atomic.AtomicReference<LogSequenceNumber>();
    final var target = new java.util.concurrent.atomic.AtomicReference<>(creating);
    when(wal.getFlushedLsn()).thenAnswer(inv -> flushed.get());
    final var forces = new java.util.concurrent.atomic.AtomicInteger();
    Mockito.doAnswer(inv -> {
      // The cycle-start force has not covered the selected dependency yet.
      flushed.set(forces.incrementAndGet() % 2 == 1 ? new LogSequenceNumber(3, 10) : target.get());
      return null;
    }).when(wal).flush();
    final var walField = WOWCache.class.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    walField.set(wowCache, wal);
    final var dwlField = WOWCache.class.getDeclaredField("doubleWriteLog");
    dwlField.setAccessible(true);
    final var original = dwlField.get(wowCache);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenAnswer(inv -> {
      assertTrue(flushed.get().compareTo(target.get()) >= 0);
      return new DoubleWriteLog.AppendResult(1L, false, 1L);
    });
    dwlField.set(wowCache, dwl);
    try (var observation = wowCache.observePhysicalCreation(id -> {
      assertTrue(flushed.get().compareTo(target.get()) >= 0);
      assertFalse(wowCache.logicalFiles().live(id).diskPresent());
    })) {
      wowCache.flush(first);
      assertEquals(creating, flushed.get());
      target.set(changing);
      wowCache.flush(second);
      assertEquals(changing, flushed.get());
      assertMaterializedContents(first, 3, 2, 728);
      assertMaterializedContents(second, 3, 2, 728);
    } finally {
      dwlField.set(wowCache, original);
    }
  }

  // A locked lower image is a publication barrier, not a gap that may be overwritten.
  @Test
  public void pendingCreationPreservesBarrierAndConcurrentGrowth() throws Exception {
    final long fileId = preparePendingPage(9240, null);
    cacheUnwrittenImage(fileId, 0, 111);
    final var lower = wowCache.loadIfPresent(fileId, 0, false);
    final long stamp = lower.acquireExclusiveLock();
    final var token = wowCache.lifetimeToken(wowCache.internalFileId(fileId));
    try (var observation = wowCache.observePhysicalCreation(id -> token.allocateThrough(9))) {
      wowCache.flush(fileId);
      assertTrue(wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskPresent());
      assertEquals(0, wowCache.logicalFiles().live(wowCache.internalFileId(fileId)).diskExtent());
      assertEquals(9, wowCache.getFilledUpTo(fileId));
      assertSame(token, wowCache.lifetimeToken(wowCache.internalFileId(fileId)));
      final var retained = wowCache.loadIfPresent(fileId, 2, false);
      assertNotNull(retained);
      retained.decrementReadersReferrer();
    } finally {
      lower.releaseExclusiveLock(stamp);
      lower.decrementReadersReferrer();
    }
    wowCache.flush(fileId);
    assertMaterializedContents(fileId, 3, Map.of(0, 111, 2, 728));
    assertEquals(9, wowCache.getFilledUpTo(fileId));
  }

  // Creation cannot evict a newer cached image copied before the physical-create callback.
  @Test
  public void pendingCreationRetainsNewerImageUntilNextFlush() throws Exception {
    final long fileId = preparePendingPage(9241, null);
    final var page = wowCache.loadIfPresent(fileId, 2, false);
    try (var observation = wowCache.observePhysicalCreation(id -> {
      final long stamp = page.acquireExclusiveLock();
      try {
        page.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, 999);
        wowCache.store(fileId, 2, page);
      } finally {
        page.releaseExclusiveLock(stamp);
      }
    })) {
      wowCache.flush(fileId);
    } finally {
      page.decrementReadersReferrer();
    }
    final var retained = wowCache.loadIfPresent(fileId, 2, false);
    assertNotNull(retained);
    assertEquals(999, retained.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
    retained.decrementReadersReferrer();
    wowCache.flush(fileId);
    assertMaterializedContents(fileId, 3, 2, 999);
  }

  // A one-handle cache must drain the current file before admitting another pending file.
  @Test
  public void pendingMultiFileFlushCompletesAtOneHandleLimitAcrossBatches() throws Exception {
    openLayout31Cache();
    files = new ClosableLinkedContainer<>(1);
    final var handles = WOWCache.class.getDeclaredField("files");
    handles.setAccessible(true);
    handles.set(wowCache, files);
    final var chunkLimit = WOWCache.class.getDeclaredField("chunkSize");
    chunkLimit.setAccessible(true);
    chunkLimit.set(wowCache, 1);
    final var ids = new java.util.ArrayList<Long>();
    for (int component = 9250; component < 9256; component++) {
      ids.add(preparePendingPage(component, null));
    }
    wowCache.flush();
    for (final long fileId : ids) {
      assertMaterializedContents(fileId, 3, 2, 728);
    }
    assertTrue(files.openFilesCount() <= 1);
    for (final long fileId : ids) {
      final var entry = files.acquire(fileId);
      assertNotNull(entry);
      files.release(entry);
    }
    assertTrue(files.openFilesCount() <= 1);
  }

  private long prepareUnpublishedHandleWithRetainedTail() throws Exception {
    final long id = preparePendingPage(9343, null);
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(1L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(inv -> {
      final File file = (File) inv.callRealMethod();
      final var wrapper = Mockito.spy(file);
      Mockito.doAnswer(write -> {
        final List<
            com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject<ByteBuffer>> buffers =
                write.getArgument(0);
        final var result =
            (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) write.callRealMethod();
        if (buffers.getFirst().first != 2L * PAGE_SIZE) {
          return result;
        }
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          result.await();
          throw new IllegalStateException("First write completion failed");
        };
      }).when(wrapper).write(Mockito.anyList());
      return wrapper;
    }).when(wowCache).createFileHandle(any(), Mockito.anyInt());
    assertThrows(InvocationTargetException.class, () -> flushWithSelector(id, 1));
    assertFalse(wowCache.logicalFiles().live(wowCache.internalFileId(id)).diskPresent());
    assertEquals(3L * PAGE_SIZE, files.get(id).getUnderlyingFileSize());
    return id;
  }

  /** Refused operations neither create a file nor publish a logical row or dirty work. */
  @Test
  public void logicalCacheRefusesDeferredOperationsWithoutCreatingMapOrPageFile() throws Exception {
    openLayout31Cache();
    final var map = storagePath.resolve("name_id_map_v3.cm");
    Files.delete(map);
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 44);
    final var name = PageFileNames.layout28(identity);
    final var id = wowCache.externalFileId(identity.internalId());
    assertThrows(IllegalStateException.class,
        () -> wowCache.setStorageFormat(StorageFormat.LAYOUT_30));
    assertThrows(StorageException.class, () -> wowCache.renameFile(id, name));
    assertNull("identity recovery must not resurrect a map tombstone",
        wowCache.restoreFileById(id));
    assertThrows(IllegalArgumentException.class, () -> wowCache.loadOrAdd(id, 0, false));
    assertThrows(IllegalArgumentException.class, () -> wowCache.store(id, 0, null));
    assertFalse(Files.exists(standaloneIdentityPath(identity)));
    assertEquals(Map.of(), wowCache.files());
    assertEquals(-1, wowCache.fileIdByName(name));
    assertNull(wowCache.fileNameById(id));
    assertEquals(0, wowCache.getFilledUpTo(id));
    assertFalse(wowCache.exists(name));
    wowCache.flush();
    wowCache.close();
    wowCache = null;
    assertFalse(Files.exists(map));
  }

  // A null drop position uses the ordered live delete and surfaces unlink failures.
  @Test
  public void nullDropPositionEagerlyUnlinksAndReportsUnlinkFailure() throws Exception {
    final long id = preparePublishedFileWithRetainedPrefixAndTail();
    final var path = pendingPath(id);
    final var handle = spyAsyncHandle(id);
    final var failure = failNextUnlink(handle, path, () -> {
    });

    assertCause(
        assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id, null)),
        failure);
    assertTrue(Files.exists(path));
    reclaim(wowCache).deleteFile(id, null);
    assertFalse(Files.exists(path));
    assertNull(files.get(id));
  }

  @Test
  public void eagerDropRemovesPendingNonDurableRegistryWithoutCreatingPath() throws Exception {
    openLayout31Cache();
    wowCache.pauseBackgroundFlush();
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9422);
    final String name = PageFileNames.layout28(identity);
    final long id = wowCache.addFile(name, wowCache.externalFileId(identity.internalId()), true);
    final var path = pendingPath(id);
    assertFalse(Files.exists(path));
    assertTrue(savedRegistry().contains(identity.internalId()));

    final var creations = new java.util.ArrayList<Integer>();
    try (var observation = wowCache.observePhysicalCreation(creations::add)) {
      reclaim(wowCache).deleteFile(id);
    }

    assertTrue("Eager deletion must never create the pending file", creations.isEmpty());
    assertFalse(Files.exists(path));
    assertNull(files.get(id));
    assertFalse(wowCache.exists(name));
    assertFalse(wowCache.exists(id));
    assertFalse(wowCache.isNonDurable(id));
    assertFalse(savedRegistry().contains(identity.internalId()));
  }

  @Test
  public void orderedDeleteWaitsThroughFirstPageWriteCompletionAndDiscardsRetention()
      throws Exception {
    final long id = preparePendingPage(9410, null);
    final int internal = wowCache.internalFileId(id);
    final var path = pendingPath(id);
    final var gate = new ShrinkGate();
    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(41L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    setCacheField("callFsync", true);
    final var retention = pageRetentionState();
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(call -> {
      final File original = (File) call.callRealMethod();
      final var handle = Mockito.spy(original);
      Mockito.doAnswer(unlink -> {
        assertEquals(3, wowCache.logicalFiles().live(internal).diskExtent());
        assertEquals(Set.of(41L), retention.retainedSegments());
        return unlink.callRealMethod();
      }).when(handle).delete();
      Mockito.doAnswer(write -> {
        final var io =
            (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) write.callRealMethod();
        return (com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult) () -> {
          gate.block();
          io.await();
        };
      }).when(handle).write(Mockito.anyList());
      return handle;
    }).when(wowCache).createFileHandle(any(), Mockito.eq(internal));
    final var submitted = witnessDeleteSubmission();
    final var write = asyncFileExecutor.submit(() -> {
      flushWithSelector(id, 1);
      return null;
    });
    try {
      awaitShrinkGate(gate.entered);
      final var delete = asyncFileExecutor.submit(() -> {
        reclaim(wowCache).deleteFile(id);
        return null;
      });
      awaitShrinkGate(submitted);
      assertFalse(delete.isDone());
      assertTrue(Files.exists(path));
      assertNotNull(pendingOwners().get(internal));
      assertEquals(0, wowCache.logicalFiles().live(internal).diskExtent());
      gate.release.countDown();
      write.get(10, TimeUnit.SECONDS);
      delete.get(10, TimeUnit.SECONDS);
      assertTrue(wowCache.logicalFiles().deleted(internal));
      assertFalse(Files.exists(path));
      assertNull(files.get(id));
      assertNull(pendingOwners().get(internal));
      Mockito.verify(dwl).write(any(), any(), any());
      assertRetainedSegments(Set.of());
    } finally {
      gate.release.countDown();
    }
  }

  // Ordered delete cancels first creation and an old blank cannot affect the replacement.
  @Test
  public void orderedDeleteCancelsQueuedFirstCreationAndOldBlankAfterIdReuse() throws Exception {
    final long id = preparePendingPage(9411, null);
    final int internal = wowCache.internalFileId(id);
    final var path = pendingPath(id);
    final var oldState = wowCache.logicalFiles().live(internal);
    final var marks = new TrackerMarks(id, List.of(2L, 7L));
    marks.assertRetained(true);
    final var blank = new EnsurePageIsValidInFileTask(internal, 2, wowCache);
    final var submitted = witnessDeleteSubmission();
    final var beforeDelete = new ShrinkGate();
    final var beforeBlank = new ShrinkGate();
    final var blocker = flushExecutor().submit(beforeDelete::block);
    try {
      awaitShrinkGate(beforeDelete.entered);
      final var delete = asyncFileExecutor.submit(() -> {
        reclaim(wowCache).deleteFile(id);
        return null;
      });
      awaitShrinkGate(submitted);
      final var flush = flushExecutor().submit(new FileFlushTask(wowCache, Set.of(internal)));
      final var stale = flushExecutor().submit(() -> {
        beforeBlank.block();
        blank.run();
      });
      beforeDelete.release.countDown();
      blocker.get(10, TimeUnit.SECONDS);
      delete.get(10, TimeUnit.SECONDS);
      flush.get(10, TimeUnit.SECONDS);
      awaitShrinkGate(beforeBlank.entered);
      assertTrue(wowCache.logicalFiles().deleted(internal));
      assertFalse(Files.exists(path));
      assertNull(files.get(id));
      marks.assertRetained(false);

      assertEquals(id, wowCache.addFile(PageFileNames.layout28(oldState.identity()), id));
      final var replacement = wowCache.logicalFiles().live(internal);
      assertNotSame(oldState.extents(), replacement.extents());
      replacement.extents().allocateThrough(3);
      beforeBlank.release.countDown();
      stale.get(10, TimeUnit.SECONDS);
      assertFalse(Files.exists(path));
      assertEquals(0, replacement.diskExtent());
      cacheUnwrittenImage(id, 2, 876);
      wowCache.flush(id);
      assertMaterializedContents(id, 3, 2, 876);
    } finally {
      beforeDelete.release.countDown();
      beforeBlank.release.countDown();
    }
  }

  // An old pending blank cannot extend an admitted replacement with the same ID.
  @Test
  public void staleBlankFromPendingFixtureCannotWriteIntoHandleBackedReplacement()
      throws Exception {
    final long id = preparePendingPage(9411, null);
    final int internal = wowCache.internalFileId(id);
    final var oldState = wowCache.logicalFiles().live(internal);
    final var blank = new EnsurePageIsValidInFileTask(internal, 2, wowCache);
    final var replacementId = asyncFileExecutor.submit(() -> {
      reclaim(wowCache).deleteFile(id);
      assertTrue(wowCache.resolveRecoveryFile(
          PageFileNames.layout28(oldState.identity()), id, RecoveryFilePermission.RESTORE));
      return wowCache.externalFileId(oldState.identity().internalId());
    }).get(10, TimeUnit.SECONDS);
    assertEquals(id, replacementId.longValue());
    assertNotNull(files.get(id));
    final var replacement = wowCache.logicalFiles().live(internal);
    assertNotSame(oldState.extents(), replacement.extents());
    replacement.extents().allocateThrough(3);

    flushExecutor().submit(blank).get(10, TimeUnit.SECONDS);
    assertEquals(0, Files.size(pendingPath(id)));
    assertEquals(0, replacement.diskExtent());
  }

  @Test
  public void orderedDeleteRejectsCommitExecutorThreadBeforeTakingFilesLock() throws Exception {
    final long id = preparePendingPage(9412, null);
    wowCache = Mockito.spy(wowCache);
    final var lock = (ReadersWriterSpinLock) cacheField("filesLock");
    lock.acquireWriteLock();
    try {
      onFlushExecutor(() -> {
        final var error =
            assertThrows(IllegalStateException.class, () -> reclaim(wowCache).deleteFile(id));
        assertTrue(error.getMessage().contains("commitExecutor() thread"));
      });
    } finally {
      lock.releaseWriteLock();
    }
    Mockito.verify(wowCache, Mockito.never()).submitDeleteStep(Mockito.anyLong());
    assertTrue(wowCache.exists(id));
  }

  @Test
  public void orderedDeleteInterruptedCallerPersistsRegistryAndClearsMarksBeforeReturning()
      throws Exception {
    assertInterruptedDelete(false);
  }

  @Test
  public void orderedDeleteInterruptedCallerStillReceivesUnlinkFailure() throws Exception {
    assertInterruptedDelete(true);
  }

  @Test
  public void orderedDeleteKeepsRegistryIoFailureWhenWriteConsumesInterrupt() throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9415);
    prepareSavedNonDurablePendingPage(9416);
    final var failure = new java.nio.channels.ClosedByInterruptException();
    try (var io = Mockito.mockStatic(com.jetbrains.youtrackdb.internal.common.io.IOUtils.class,
        Mockito.CALLS_REAL_METHODS)) {
      io.when(() -> com.jetbrains.youtrackdb.internal.common.io.IOUtils.writeByteBuffer(
          any(ByteBuffer.class), any(FileChannel.class), Mockito.eq(0L))).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            assertTrue(Thread.interrupted());
            throw failure;
          });
      try {
        assertSame(failure,
            assertThrows(IOException.class, () -> reclaim(wowCache).deleteFile(id)));
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
    }
    assertFalse(wowCache.isNonDurable(id));
    assertTrue(wowCache.logicalFiles().deleted(wowCache.internalFileId(id)));
  }

  @Test
  public void orderedDeleteReopensSameHandleAndKeepsReadablePublishedPagesAndRetention()
      throws Exception {
    final long id = preparePublishedFileWithRetainedPrefixAndTail();
    final int internal = wowCache.internalFileId(id);
    final var before = wowCache.logicalFiles().live(internal);
    final long logicalExtent = before.logicalExtent();
    final long diskExtent = before.diskExtent();
    final var path = pendingPath(id);
    final var bytes = Files.readAllBytes(path);
    final var handle = spyAsyncHandle(id);
    final var unlink = failNextUnlink(handle, path, () -> {
    });

    assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
        unlink);
    assertEquals(0, unlink.getSuppressed().length);
    assertSame(handle, files.get(id));
    final var after = wowCache.logicalFiles().live(internal);
    assertSame(before, after);
    assertEquals(logicalExtent, after.logicalExtent());
    assertEquals(diskExtent, after.diskExtent());
    assertArrayEquals(bytes, Files.readAllBytes(path));
    assertRetainedSegments(Set.of(41L, 42L));
    Mockito.verify(handle).open();
    Mockito.verify(handle, Mockito.never()).synch();
    Mockito.verify(handle, Mockito.never()).create();
    assertUncachedPublishedPageReadable(id, handle);
    reclaim(wowCache).deleteFile(id);
    assertTrue(wowCache.logicalFiles().deleted(internal));
    assertFalse(Files.exists(path));
    assertRetainedSegments(Set.of());
  }

  @Test
  public void orderedDeleteRestoresCurrentPendingOwnershipAfterUnlinkFailure() throws Exception {
    assertPendingOwnershipAfterFailedUnlink(false);
  }

  @Test
  public void orderedDeleteDoesNotRestoreAnObsoletePendingOwnershipToken() throws Exception {
    assertPendingOwnershipAfterFailedUnlink(true);
  }

  @Test
  public void orderedDeleteSuppressesReopenFailureAndDoesNotRecreateMissingPath()
      throws Exception {
    final long id = preparePendingPage(9418, null);
    wowCache.flush(id);
    final int internal = wowCache.internalFileId(id);
    final var before = wowCache.logicalFiles().live(internal);
    final var path = pendingPath(id);
    final var handle = spyAsyncHandle(id);
    final var unlink = failNextUnlink(handle, path, () -> Files.delete(path));

    assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
        unlink);
    assertEquals(1, unlink.getSuppressed().length);
    assertTrue(unlink.getSuppressed()[0].getCause() instanceof java.nio.file.NoSuchFileException);
    assertFalse(handle.isOpen());
    assertNull(files.get(id));
    assertFalse(Files.exists(path));
    assertSame(before, wowCache.logicalFiles().live(internal));
    reclaim(wowCache).deleteFile(id);
    assertTrue(wowCache.logicalFiles().deleted(internal));
  }

  @Test
  public void orderedDeleteClosesReopenedChannelWhenRegistrationFails() throws Exception {
    final long id = preparePendingPage(9419, null);
    wowCache.flush(id);
    final int internal = wowCache.internalFileId(id);
    final var before = wowCache.logicalFiles().live(internal);
    final var path = pendingPath(id);
    final var handle = spyAsyncHandle(id);
    final var unlink = failNextUnlink(handle, path, () -> {
    });
    final var rejected = new InterruptedException("File admission interrupted");
    files = Mockito.spy(files);
    setCacheField("files", files);
    Mockito.doAnswer(call -> {
      assertTrue(handle.isOpen());
      throw rejected;
    }).when(files).add(id, handle);

    try {
      assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
          unlink);
      assertArrayEquals(new Throwable[] {rejected}, unlink.getSuppressed());
      assertFalse(handle.isOpen());
      assertNull(files.get(id));
      assertSame(before, wowCache.logicalFiles().live(internal));
      assertTrue(Files.exists(path));
      Mockito.verify(handle).open();
      Mockito.verify(handle, Mockito.never()).synch();
      reclaim(wowCache).deleteFile(id);
      assertFalse(Files.exists(path));
    } finally {
      handle.closeAfterFailedCreate();
    }
  }

  @Test
  public void orderedDeleteKeepsPublishedChannelWhenRegistrationThrowsAfterInsertion()
      throws Exception {
    final long id = preparePublishedFileWithRetainedPrefixAndTail();
    final var path = pendingPath(id);
    final var handle = spyAsyncHandle(id);
    final var unlink = failNextUnlink(handle, path, () -> {
    });
    final var registrationFailure = new AssertionError("Admission failed after insertion");
    files = Mockito.spy(files);
    setCacheField("files", files);
    Mockito.doAnswer(call -> {
      call.callRealMethod();
      throw registrationFailure;
    }).when(files).add(id, handle);

    final var error =
        assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id));
    assertSame(unlink, error.getCause().getCause());
    assertArrayEquals(new Throwable[] {registrationFailure}, unlink.getSuppressed());
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    assertUncachedPublishedPageReadable(id, handle);
    reclaim(wowCache).deleteFile(id);
    assertFalse(Files.exists(path));
  }

  @Test
  public void orderedDeleteRepairDoesNotRunDuringWholeCacheDelete() throws Exception {
    final long id = preparePendingPage(9420, null);
    wowCache.flush(id);
    final var path = pendingPath(id);
    final var handle = spyAsyncHandle(id);
    final var unlink = failNextUnlink(handle, path, () -> {
    });

    assertCause(assertThrows(WriteCacheException.class, wowCache::delete), unlink);
    assertEquals(0, unlink.getSuppressed().length);
    Mockito.verify(handle, Mockito.never()).open();
    assertFalse(handle.isOpen());
    assertNull(files.get(id));
    assertTrue(Files.exists(path));
  }

  @Test
  public void orderedDeleteDoesNotReopenAfterHandleFreeUnlinkFailure() throws Exception {
    final long id = preparePendingPage(9421, null);
    final int internal = wowCache.internalFileId(id);
    final var path = pendingPath(id);
    Files.createDirectory(path);
    final var child = Files.createFile(path.resolve("blocks-unlink"));
    wowCache = Mockito.spy(wowCache);
    final var attempted = new AtomicReference<File>();
    Mockito.doAnswer(call -> {
      final var file = Mockito.spy((File) call.callRealMethod());
      attempted.set(file);
      return file;
    }).when(wowCache).createFileHandle(any(), Mockito.eq(internal));

    try {
      assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id));
      Mockito.verify(attempted.get(), Mockito.never()).open();
      assertNull(files.get(id));
      assertTrue(wowCache.exists(id));
      assertTrue(Files.exists(child));
    } finally {
      Files.deleteIfExists(reclaim(child));
    }
    reclaim(wowCache).deleteFile(id);
    assertFalse(Files.exists(path));
  }

  // Deletion clears both cached images. The replacement has coverage only until its flush.
  @Test
  public void cacheCoverageFollowsStorePurgeReplacementAndFlush() throws Exception {
    final long id = preparePendingPage(9262, null);
    final int internal = wowCache.internalFileId(id);
    final var first = wowCache.lifetimeToken(internal);
    final var coverage = cachedCoverage();
    assertTrue(coverage.covers(internal, 2, first));
    cacheUnwrittenImage(id, 3, 333);
    assertTrue(wowCache.shrinkFile(id, 3L * PAGE_SIZE));
    assertFalse(coverage.covers(internal, 3, first));
    assertTrue(coverage.covers(internal, 2, first));
    wowCache.close(id, false);
    assertFalse(coverage.covers(internal, 2, first));
    final var state = wowCache.logicalFiles().live(internal);
    cacheUnwrittenImage(id, 2, 728);
    cacheUnwrittenImage(id, 3, 333);
    assertTrue(coverage.covers(internal, 2, first));
    assertTrue(coverage.covers(internal, 3, first));
    wowCache.deleteFile(id);
    assertFalse(coverage.covers(internal, 3, first));
    assertFalse(coverage.covers(internal, 2, first));
    wowCache.logicalFiles().forget(internal);
    wowCache.logicalFiles().register(PageFileNames.layout28(state.identity()), internal,
        false, 3, 0, false);
    cacheUnwrittenImage(id, 2, 728);
    final var next = wowCache.lifetimeToken(internal);
    assertNotSame(first, next);
    assertFalse(coverage.covers(internal, 0, first));
    assertTrue(coverage.covers(internal, 2, next));
    wowCache.flush(id);
    assertFalse(coverage.covers(internal, 0, next));
  }

  private void assertInterruptedDelete(boolean fail) throws Exception {
    final long id = prepareSavedNonDurablePendingPage(9413);
    final long survivor = prepareSavedNonDurablePendingPage(9414);
    final int internal = wowCache.internalFileId(id);
    wowCache.flush(id);
    final var tracker = (ChangedPageTracker) cacheField("changedPageTracker");
    tracker.mark(internal, 1);
    final var marks = tracker.beginBackup();
    final var gate = new ShrinkGate();
    final var handle = spyAsyncHandle(id);
    final var path = pendingPath(id);
    final var cause = new java.nio.file.AccessDeniedException(path.toString());
    Mockito.doAnswer(call -> {
      gate.block();
      if (fail) {
        handle.closeAfterFailedCreate();
        throw cause;
      }
      return call.callRealMethod();
    }).doCallRealMethod().when(handle).delete();

    final var sawInterrupt = new CountDownLatch(1);
    final var realStep = new AtomicReference<Future<?>>();
    final var observed = mock(Future.class);
    wowCache = Mockito.spy(wowCache);
    Mockito.doAnswer(call -> {
      final var real = (Future<?>) call.callRealMethod();
      realStep.set(real);
      when(observed.get()).thenAnswer(get -> {
        try {
          return real.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          sawInterrupt.countDown();
          throw interrupted;
        }
      });
      return observed;
    }).when(wowCache).submitDeleteStep(id);
    final var caller = new AtomicReference<Thread>();
    final var delete = asyncFileExecutor.submit(() -> {
      caller.set(Thread.currentThread());
      try {
        if (fail) {
          final var error =
              assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id));
          assertCause(error, cause);
          assertEquals(1, error.getSuppressed().length);
          assertTrue(error.getSuppressed()[0] instanceof ThreadInterruptedException);
        } else {
          assertThrows(ThreadInterruptedException.class, () -> reclaim(wowCache).deleteFile(id));
          assertTrue(wowCache.logicalFiles().deleted(internal));
        }
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
      if (!fail) {
        assertEquals(new IntOpenHashSet(new int[] {wowCache.internalFileId(survivor)}),
            savedRegistry());
      }
      return null;
    });
    try {
      awaitShrinkGate(gate.entered);
      caller.get().interrupt();
      awaitShrinkGate(sawInterrupt);
      final var lock = (ReadersWriterSpinLock) cacheField("filesLock");
      if (lock.tryAcquireReadLock(TimeUnit.MILLISECONDS.toNanos(100))) {
        lock.releaseReadLock();
        throw new AssertionError("Interrupted delete released filesLock before completion");
      }
      assertFalse(delete.isDone());
    } finally {
      gate.release.countDown();
      delete.get(10, TimeUnit.SECONDS);
    }
    Mockito.verify(observed, Mockito.never()).cancel(Mockito.anyBoolean());
    if (fail) {
      assertCause(assertThrows(ExecutionException.class,
          () -> realStep.get().get(10, TimeUnit.SECONDS)), cause);
    } else {
      assertNotNull(realStep.get().get(10, TimeUnit.SECONDS));
    }
    final var pages = new java.util.ArrayList<Long>();
    marks.pages().forEachCandidate(internal, pages::add);
    assertEquals(fail ? List.of(1L) : List.of(), pages);
    assertEquals(fail, wowCache.isNonDurable(id));
    assertEquals(fail, Files.exists(path));
    onFlushExecutor(() -> {
    });
  }

  private void assertUncachedPublishedPageReadable(long id, AsyncFile handle) throws IOException {
    // A fresh read cache does not contain this page. The write-cache purge removed its image.
    final var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    try {
      final var page = readCache.loadForRead(id, 2, wowCache, true);
      try {
        assertEquals(728,
            page.getCachePointer().getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        readCache.releaseFromRead(page);
      }
    } finally {
      readCache.clear();
    }

    Mockito.verify(handle).read(Mockito.eq(2L * PAGE_SIZE), any(ByteBuffer.class), eq(true));
  }

  private void assertPendingOwnershipAfterFailedUnlink(boolean replaceToken) throws Exception {
    final long id = prepareUnpublishedHandleWithRetainedTail();
    final int internal = wowCache.internalFileId(id);
    final var path = pendingPath(id);
    final var before = wowCache.logicalFiles().live(internal);
    assertSame(before.extents(), pendingOwners().get(internal));
    if (replaceToken) {
      wowCache.logicalFiles().forget(internal);
      wowCache.logicalFiles().register(PageFileNames.layout28(before.identity()), internal,
          false, before.logicalExtent(), before.diskExtent(), false);
    }
    final var state = wowCache.logicalFiles().live(internal);
    final long logicalExtent = state.logicalExtent();
    final long diskExtent = state.diskExtent();
    final var handle = spyAsyncHandle(id);
    final var unlink = failNextUnlink(handle, path, () -> {
    });

    assertCause(assertThrows(WriteCacheException.class, () -> reclaim(wowCache).deleteFile(id)),
        unlink);
    assertEquals(0, unlink.getSuppressed().length);
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    final var after = wowCache.logicalFiles().live(internal);
    assertSame(state, after);
    assertEquals(logicalExtent, after.logicalExtent());
    assertEquals(diskExtent, after.diskExtent());
    assertSame(replaceToken ? null : before.extents(), pendingOwners().get(internal));
    assertRetainedSegments(Set.of(1L));
    reclaim(wowCache).deleteFile(id);
    assertFalse(Files.exists(path));
    assertNull(pendingOwners().get(internal));
    assertRetainedSegments(Set.of());
  }

  private static IOException failNextUnlink(AsyncFile handle, Path path, FlushAction afterClose)
      throws Exception {
    final var unlink = new java.nio.file.AccessDeniedException(path.toString());
    Mockito.doAnswer(call -> {
      // Match real deletion: close the real channel without forcing before unlink fails.
      handle.closeAfterFailedCreate();
      assertFalse(handle.isOpen());
      afterClose.run();
      throw unlink;
    }).doCallRealMethod().when(handle).delete();
    return unlink;
  }

  private CountDownLatch witnessDeleteSubmission() {
    if (!Mockito.mockingDetails(wowCache).isSpy()) {
      wowCache = Mockito.spy(wowCache);
    }
    final var submitted = new CountDownLatch(1);
    Mockito.doAnswer(call -> {
      final var future = call.callRealMethod();
      submitted.countDown();
      return future;
    }).when(wowCache).submitDeleteStep(Mockito.anyLong());
    return submitted;
  }

  private IntOpenHashSet savedRegistry() throws ReflectiveOperationException {
    final var read = WOWCache.class.getDeclaredMethod("readNonDurableRegistry");
    read.setAccessible(true);
    return (IntOpenHashSet) read.invoke(wowCache);
  }

  private long preparePublishedFileWithRetainedPrefixAndTail() throws Exception {
    final long id = preparePendingPage(9351, null);
    cacheUnwrittenImage(id, 1, 119);
    wowCache.flush(id);
    assertMaterializedContents(id, 3, Map.of(1, 119, 2, 728));

    final var dwl = mock(DoubleWriteLog.class);
    when(dwl.write(any(), any(), any()))
        .thenReturn(new DoubleWriteLog.AppendResult(41L, false, 0),
            new DoubleWriteLog.AppendResult(42L, false, 0));
    setCacheField("doubleWriteLog", dwl);
    setCacheField("callFsync", true);
    cacheUnwrittenImage(id, 1, 119);
    flushWithSelector(id, 1);
    cacheUnwrittenImage(id, 2, 728);
    flushWithSelector(id, 1);
    assertRetainedSegments(Set.of(41L, 42L));
    return id;
  }

  private WOWCache newCache() {
    return newCache(false);
  }

  private WOWCache newCache(boolean callFsync) {
    return newCache(storagePath, 1, callFsync);
  }

  private WOWCache newCache(Path path, int cacheId) {
    return newCache(path, cacheId, false);
  }

  private WOWCache newCache(Path path, int cacheId, boolean callFsync) {
    return new WOWCache(
        PAGE_SIZE,
        false,
        bufferPool,
        writeAheadLog,
        new DoubleWriteLogNoOP(),
        PAGES_FLUSH_INTERVAL,
        SHUTDOWN_TIMEOUT,
        EXCLUSIVE_WRITE_CACHE_MAX_SIZE,
        path,
        storageName,
        files,
        cacheId,
        ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME,
        ChecksumMode.StoreAndVerify,
        null,
        null,
        callFsync,
        asyncFileExecutor);
  }

  @After
  public void tearDown() throws Exception {
    if (sharedFixture.mayTearDown()) {
      cleanUp();
      fixtureReclaimed = true;
    }
  }

  private void cleanUp() throws IOException {
    if (wowCache != null) {
      wowCache.delete();
      wowCache = null;
    }
    if (writeAheadLog != null) {
      writeAheadLog.delete();
      writeAheadLog = null;
    }
    if (asyncFileExecutor != null) {
      // Shut down the cached-thread-pool we passed into the WOWCache so each test method
      // does not leak non-daemon AsyncFile worker threads. WOWCache.delete already drains
      // pending work above; this only frees the underlying threads.
      stop(asyncFileExecutor);
      asyncFileExecutor = null;
    }
    if (storagePath != null && !Files.notExists(storagePath)) {
      try (var stream = Files.walk(storagePath)) {
        for (var path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  private static void stop(ExecutorService executor) {
    executor.shutdownNow();
    try {
      executor.awaitTermination(SHUTDOWN_TIMEOUT, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    assertTrue("Fixture executor did not terminate", executor.isTerminated());
  }

  private void overwritePage(long fileId, byte[] contents) throws IOException {
    var diskPath = storagePath.resolve(wowCache.nativeFileNameById(fileId));
    try (var channel = FileChannel.open(diskPath, StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.wrap(contents), 0);
    }
  }

  private RecoveryPageContext declare(int internalId, long pageIndex,
      LogSequenceNumber position) {
    var context = new RecoveryPageContext();
    var pages = new TreeMap<Long, LogSequenceNumber>();
    pages.put(pageIndex, position);
    context.setDeclaredPages(Map.of(internalId, pages));
    wowCache.setRecoveryPageContext(context);
    return context;
  }

  /**
   * Only a declared page with no DWL copy may be rebuilt. A checksum error and a missing
   * magic number both become an empty page with an unset header LSN during crash replay.
   */
  @Test
  public void declaredInvalidMagicAndChecksumRebuildWithoutDwlCopy() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    var position = new LogSequenceNumber(2, 12);
    declare(wowCache.internalFileId(fileId), 0, position);
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
      overwritePage(fileId, new byte[PAGE_SIZE]);
      var rebuilt = wowCache.loadOrAdd(fileId, 0, true);
      try {
        assertEquals(new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(rebuilt.getBuffer()));
        assertEquals(0, rebuilt.getBuffer().getLong(0));
        wowCache.updateDirtyPagesTable(rebuilt, position);
        wowCache.store(fileId, 0, rebuilt);
        var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
        dirtyField.setAccessible(true);
        var dirty = (ConcurrentHashMap<?, ?>) dirtyField.get(wowCache);
        assertEquals(position, dirty.get(new PageKey(wowCache.internalFileId(fileId), 0)));
        var cachedField = WOWCache.class.getDeclaredField("writeCachePages");
        cachedField.setAccessible(true);
        var cached = (ConcurrentHashMap<?, ?>) cachedField.get(wowCache);
        assertSame(rebuilt, cached.get(new PageKey(wowCache.internalFileId(fileId), 0)));
      } finally {
        rebuilt.decrementReadersReferrer();
      }
      assertTrue(warnings.warnedWithAll(FILE_NAME, "page 0", storageName,
          "empty page", "logged changes, if any"));
      wowCache.flush(fileId);
      assertNull(wowCache.getMinimalNotFlushedSegment());

      // Break only the CRC-covered data. The magic remains valid.
      var stamped = wowCache.loadOrAdd(fileId, 0, true);
      stamped.decrementReadersReferrer();
      var bytes = Files.readAllBytes(storagePath.resolve(wowCache.nativeFileNameById(fileId)));
      bytes[DurablePage.NEXT_FREE_POSITION] ^= 1;
      overwritePage(fileId, java.util.Arrays.copyOf(bytes, PAGE_SIZE));
      var checksumRebuilt = wowCache.loadOrAdd(fileId, 0, true);
      try {
        assertEquals(new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(checksumRebuilt.getBuffer()));
      } finally {
        checksumRebuilt.decrementReadersReferrer();
      }
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  /** A valid declared page stays unchanged, and a corrupt undeclared page still fails. */
  @Test
  public void validDeclaredPageIsPreservedAndUndeclaredDamageIsRejected() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    var diskPath = storagePath.resolve(wowCache.nativeFileNameById(fileId));
    var original = Files.readAllBytes(diskPath);
    declare(wowCache.internalFileId(fileId), 0, new LogSequenceNumber(1, 5));
    try {
      var page = wowCache.loadOrAdd(fileId, 0, true);
      try {
        var actual = new byte[PAGE_SIZE];
        page.getBuffer().duplicate().clear().get(actual);
        assertArrayEquals(java.util.Arrays.copyOf(original, PAGE_SIZE), actual);
      } finally {
        page.decrementReadersReferrer();
      }
      try (var channel = FileChannel.open(diskPath, StandardOpenOption.WRITE)) {
        channel.write(ByteBuffer.wrap(new byte[PAGE_SIZE]), PAGE_SIZE);
      }
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 1, true));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
    overwritePage(fileId, new byte[PAGE_SIZE]);
    assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 0, true));
  }

  /** A valid DWL copy wins over an empty rebuild even for a declared page. */
  @Test
  public void declaredPageUsesValidDwlCopyInsteadOfRebuilding() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    var diskBytes = Files.readAllBytes(storagePath.resolve(wowCache.nativeFileNameById(fileId)));
    var valid = java.util.Arrays.copyOf(diskBytes, PAGE_SIZE);
    var doubleWriteLog = mock(DoubleWriteLog.class);
    var field = WOWCache.class.getDeclaredField("doubleWriteLog");
    field.setAccessible(true);
    field.set(wowCache, doubleWriteLog);
    when(doubleWriteLog.loadPage(eq(wowCache.internalFileId(fileId)), eq(0), any()))
        .thenAnswer(inv -> {
          var pointer = bufferPool.acquireDirect(false, Intention.LOAD_PAGE_FROM_DISK);
          pointer.getNativeByteBuffer().put(valid).clear();
          return pointer;
        });
    declare(wowCache.internalFileId(fileId), 0, new LogSequenceNumber(1, 5));
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    overwritePage(fileId, new byte[PAGE_SIZE]);
    try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
      var loaded = wowCache.loadOrAdd(fileId, 0, true);
      try {
        var actual = new byte[PAGE_SIZE];
        loaded.getBuffer().duplicate().clear().get(actual);
        assertArrayEquals(valid, actual);
        assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
      } finally {
        loaded.decrementReadersReferrer();
      }
      when(doubleWriteLog.loadPage(eq(wowCache.internalFileId(fileId)), eq(0), any()))
          .thenAnswer(inv -> {
            var pointer = bufferPool.acquireDirect(false, Intention.LOAD_PAGE_FROM_DISK);
            pointer.getNativeByteBuffer().clear().put(new byte[PAGE_SIZE]).clear();
            return pointer;
          });
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 0, true));
      assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  /** Off, Store, and disabled verification never enter the recovery rebuild path. */
  @Test
  public void skippedVerificationDoesNotRebuildDeclaredPage() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    overwritePage(fileId, new byte[PAGE_SIZE]);
    declare(wowCache.internalFileId(fileId), 0, new LogSequenceNumber(1, 5));
    try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
      for (var mode : new ChecksumMode[] {ChecksumMode.Off, ChecksumMode.Store}) {
        wowCache.setChecksumMode(mode);
        var page = wowCache.loadOrAdd(fileId, 0, true);
        page.decrementReadersReferrer();
      }
      wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
      var page = wowCache.loadOrAdd(fileId, 0, false);
      page.decrementReadersReferrer();
      assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  @Test
  public void replayChecksEachExistingFileOnceAcrossManyUnitsAndRecords() throws Exception {
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = replayStorage(readCache);
    try {
      // Both crash recovery and backup replay revisit each file across committed units.
      for (boolean backupReplay : List.of(false, true)) {
        int units = backupReplay ? 6 : 24;
        long fileA = wowCache.addFile("replay-a-" + units + ".dat");
        long fileB = wowCache.addFile("replay-b-" + units + ".dat");
        var handleA = Mockito.spy(files.remove(fileA));
        var handleB = Mockito.spy(files.remove(fileB));
        files.add(fileA, handleA);
        files.add(fileB, handleB);
        var records = replayRecords(units, backupReplay ? 1 : 8, fileA, fileB);
        var context = backupReplay ? null : new RecoveryPageContext();
        wowCache.setRecoveryPageContext(context);
        replay(storage, context, records);
        // Each real AsyncFile.exists call delegates to Files.exists. The spies do not stub it.
        verify(handleA).exists();
        verify(handleB).exists();
      }
    } finally {
      wowCache.setRecoveryPageContext(null);
      readCache.clear();
    }
  }

  @Test
  public void replayRestoresFileAfterDeleteWithDifferentExternalId() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    var original = files.get(fileId);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = replayStorage(readCache);
    long backupId = (9L << 32) | wowCache.internalFileId(fileId);
    var initial = new TestPageOperation(0, fileId, 1, new LogSequenceNumber(-1, -1), 1);
    var deletion = new FileDeletedWALRecord(2, backupId);
    var last = new TestPageOperation(0, fileId, 3, new LogSequenceNumber(-1, -1), 2);
    try {
      replay(storage, null, List.of(initial, new AtomicUnitEndRecord(1, false, null),
          deletion, new AtomicUnitEndRecord(2, false, null),
          last, new AtomicUnitEndRecord(3, false, null)));

      assertNotSame(original, files.get(fileId));
      assertReplayedLsn(readCache, fileId, last.getLsn());
    } finally {
      readCache.clear();
    }
  }

  @Test
  public void secondReplayRestoresFileThatWentMissingBetweenRuns() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = replayStorage(readCache);
    var initial = new TestPageOperation(0, fileId, 1, new LogSequenceNumber(-1, -1), 1);
    var last = new TestPageOperation(0, fileId, 2, new LogSequenceNumber(-1, -1), 2);
    try {
      replay(storage, null, List.of(initial, new AtomicUnitEndRecord(1, false, null)));
      assertReplayedLsn(readCache, fileId, initial.getLsn());
      readCache.deleteFile(fileId, wowCache);
      assertFalse(wowCache.exists(fileId));

      replay(storage, null, List.of(last, new AtomicUnitEndRecord(2, false, null)));
      assertReplayedLsn(readCache, fileId, last.getLsn());
    } finally {
      readCache.clear();
    }
  }

  private void assertReplayedLsn(LockFreeReadCache readCache, long fileId,
      LogSequenceNumber expected) {
    var page = readCache.loadForRead(fileId, 0, wowCache, true);
    assertNotNull(page);
    try {
      assertEquals(expected, new DurablePage(page).getLsn());
    } finally {
      readCache.releaseFromRead(page);
    }
  }

  private AbstractStorage replayStorage(LockFreeReadCache readCache) throws Exception {
    var storage = Mockito.mock(AbstractStorage.class, Mockito.CALLS_REAL_METHODS);
    for (var value : Map.of(
        "writeCache", wowCache,
        "readCache", readCache,
        "name", storageName,
        "idGen", new AtomicOperationIdGen(),
        "deletedNonDurableFileIds", new IntOpenHashSet()).entrySet()) {
      var field = AbstractStorage.class.getDeclaredField(value.getKey());
      field.setAccessible(true);
      field.set(storage, value.getValue());
    }
    return storage;
  }

  private static void replay(AbstractStorage storage, RecoveryPageContext context,
      List<WriteableWALRecord> records) throws Exception {
    for (int i = 0; i < records.size(); i++) {
      records.get(i).setLsn(new LogSequenceNumber(1, i + 1));
    }
    var wal = mock(WriteAheadLog.class);
    var first = records.getFirst().getLsn();
    when(wal.read(first, 1_000)).thenReturn(records);
    when(wal.next(any(), anyInt())).thenReturn(List.of());
    var method = AbstractStorage.class.getDeclaredMethod("restoreFrom", WriteAheadLog.class,
        LogSequenceNumber.class, RecoveryPageContext.class);
    method.setAccessible(true);
    assertEquals(records.getLast().getLsn(), method.invoke(storage, wal, first, context));
  }

  private static List<WriteableWALRecord> replayRecords(int units, int pairs, long fileA,
      long fileB) {
    var records = new ArrayList<WriteableWALRecord>();
    var previousLsns = new LogSequenceNumber[] {
        new LogSequenceNumber(-1, -1), new LogSequenceNumber(-1, -1)};
    var changes = mock(WALChanges.class);
    for (int i = 0; i < units; i++) {
      int file = i % 2;
      long fileId = file == 0 ? fileA : fileB;
      long unit = i + 1;
      records.add(new AtomicUnitStartRecord(false, unit));
      if (i < 2) {
        records.add(new PageAllocatedWALRecord(0, fileId, unit));
      }
      for (int j = 0; j < pairs; j++) {
        var operation = new TestPageOperation(0, fileId, unit, previousLsns[file], j);
        records.add(operation);
        var operationLsn = new LogSequenceNumber(1, records.size());
        records.add(new UpdatePageRecord(0, fileId, unit, changes, operationLsn));
        previousLsns[file] = new LogSequenceNumber(1, records.size());
      }
      records.add(new AtomicUnitEndRecord(unit, false, null));
    }
    return records;
  }

  /**
   * A complete replay unit gap-fills a file shortened outside WAL history. A later complete
   * unit reading an intermediate page before validation must report damage, not rebuild data
   * that may have held an older committed value. Neither unit declares that gap page.
   */
  @Test
  public void completeUnitGapAfterFileTruncationReportsBrokenIntermediatePage() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    for (int pageIndex = 0; pageIndex <= 4; pageIndex++) {
      wowCache.loadOrAdd(fileId, pageIndex, false).decrementReadersReferrer();
    }
    wowCache.flush(fileId);
    // Model an out-of-band truncation to one page before crash replay opens the file.
    assertTrue(wowCache.shrinkFile(fileId, PAGE_SIZE));
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = Mockito.mock(AbstractStorage.class, Mockito.CALLS_REAL_METHODS);
    for (var fieldValue : Map.of(
        "writeCache", wowCache,
        "readCache", readCache,
        "name", storageName,
        "deletedNonDurableFileIds", new IntOpenHashSet()).entrySet()) {
      var field = AbstractStorage.class.getDeclaredField(fieldValue.getKey());
      field.setAccessible(true);
      field.set(storage, fieldValue.getValue());
    }
    var replay = AbstractStorage.class.getDeclaredMethod("restoreAtomicUnit", List.class,
        ModifiableBoolean.class, RecoveryPageContext.class);
    replay.setAccessible(true);
    var context = new RecoveryPageContext();
    wowCache.setRecoveryPageContext(context);
    var executorMethod = WOWCache.class.getDeclaredMethod("commitExecutor");
    executorMethod.setAccessible(true);
    var executor = (ScheduledExecutorService) executorMethod.invoke(wowCache);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var blocker = executor.submit(() -> {
      started.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      assertTrue(started.await(10, TimeUnit.SECONDS));
      // No declaration preloads page 4. The first unit's redo itself creates pages 1..4.
      var highPage = new TestPageOperation(4, fileId, 1,
          new LogSequenceNumber(-1, -1), 42);
      highPage.setLsn(new LogSequenceNumber(3, 10));
      replay.invoke(storage, List.of(new AtomicUnitStartRecord(false, 1), highPage,
          new AtomicUnitEndRecord(1, false, null)), new ModifiableBoolean(), context);
      assertEquals(5, wowCache.getFilledUpTo(fileId));

      var gapPage = new TestPageOperation(2, fileId, 2,
          new LogSequenceNumber(-1, -1), 43);
      gapPage.setLsn(new LogSequenceNumber(3, 30));
      try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
        var failure = assertThrows(InvocationTargetException.class,
            () -> replay.invoke(storage, List.of(new AtomicUnitStartRecord(false, 2), gapPage,
                new AtomicUnitEndRecord(2, false, null)), new ModifiableBoolean(), context));
        assertTrue(failure.getCause() instanceof StorageException);
        assertTrue(failure.getCause().getMessage().contains("verification failed for page `2`"));
        assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
      }
    } finally {
      release.countDown();
      blocker.get(10, TimeUnit.SECONDS);
      wowCache.setRecoveryPageContext(null);
      readCache.clear();
    }
  }

  /**
   * Extend branch: a fresh file has {@code currentSize == 0}; calling
   * {@code loadOrAdd(fileId, 0)} must take the one-page extend path, advance
   * {@code AsyncFile.size} to one page, and return a non-null {@link CachePointer} with
   * a clean buffer at position 0.
   */
  @Test
  public void extendBranchAllocatesAndReturnsEmptyPointer() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    assertEquals(
        "fresh file must start at 0 pages", 0L, wowCache.getFilledUpTo(fileId));

    final var pointer = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull("loadOrAdd must never return null on the extend branch", pointer);
      // The CachePointer's PageFrame buffer is freshly cleared by pageFramePool.acquire;
      // verify the buffer is positioned at 0 (callers expect a clean buffer state).
      final var buffer = pointer.getBuffer();
      assertNotNull(buffer);
      assertEquals("buffer should be positioned at 0", 0, buffer.position());
      // Magic-stamped empty buffer must carry LSN(-1, -1); the disk-side magic stamp
      // is written asynchronously by EnsurePageIsValidInFileTask but the in-memory LSN
      // is set directly by newEmptyCachePointer.
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(buffer));
    } finally {
      pointer.decrementReadersReferrer();
    }
    // After the extend, getFilledUpTo reflects the one new page allocated by AsyncFile.
    assertEquals(
        "extend branch must advance AsyncFile.size by one page",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /** The extend site must publish a fully zeroed page with an unset header LSN. */
  @Test
  public void extendPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    long fileId = wowCache.addFile(FILE_NAME);
    try (var publication = new PublicationFixture(fileId,
        Intention.ADD_NEW_PAGE_IN_DISK_CACHE, emptyPage())) {
      publication.check(wowCache.loadOrAdd(fileId, 0, false));
    }
  }

  /** Disk bytes, including the header and payload, must be complete before publication. */
  @Test
  public void plainDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    var image = preparePublicationImage(false);
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, image.complete())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
    }
  }

  /** An encrypted disk image must be decrypted, not merely read, before publication. */
  @Test
  public void encryptedDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    var image = preparePublicationImage(true);
    assertFalse("encrypted bytes must differ from the expected plaintext",
        java.util.Arrays.equals(image.disk(), image.complete()));
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, image.complete())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
    }
  }

  /** A corrupt disk page must be replaced with the complete DWL copy before publication. */
  @Test
  public void repairedDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    checkRepairPublication(false);
  }

  /** An encrypted DWL copy must also be decrypted before the repaired frame is published. */
  @Test
  public void encryptedRepairPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    checkRepairPublication(true);
  }

  private void checkRepairPublication(boolean encrypted) throws Exception {
    var image = preparePublicationImage(encrypted);
    overwritePage(image.fileId(), new byte[PAGE_SIZE]);
    var doubleWriteLog = mock(DoubleWriteLog.class);
    setCacheField("doubleWriteLog", doubleWriteLog);
    when(doubleWriteLog.loadPage(eq(wowCache.internalFileId(image.fileId())), eq(0), any()))
        .thenAnswer(invocation -> {
          var pointer = bufferPool.acquireDirect(false, Intention.LOAD_PAGE_FROM_DISK);
          pointer.getNativeByteBuffer().put(image.disk()).clear();
          return pointer;
        });
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, image.complete())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
      Mockito.verify(doubleWriteLog).loadPage(
          eq(wowCache.internalFileId(image.fileId())), eq(0), any());
    }
  }

  /** Replay must finish both the zero fill and the unset LSN before publishing a rebuild. */
  @Test
  public void rebuiltDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    var image = preparePublicationImage(false);
    var damaged = image.disk().clone();
    damaged[0] ^= 1;
    overwritePage(image.fileId(), damaged);
    declare(wowCache.internalFileId(image.fileId()), 0, new LogSequenceNumber(8, 20));
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, emptyPage())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  private static byte[] emptyPage() {
    var buffer = ByteBuffer.allocate(PAGE_SIZE).order(ByteOrder.nativeOrder());
    DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(-1, -1));
    return buffer.array();
  }

  private void setCacheField(String name, Object value) throws ReflectiveOperationException {
    var field = WOWCache.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(wowCache, value);
  }

  private record PublicationImage(long fileId, byte[] disk, byte[] complete) {
  }

  private PublicationImage preparePublicationImage(boolean encrypted) throws Exception {
    if (encrypted) {
      // Configure the real cache encryption before creating the image. No loader seam is used.
      setCacheField("aesKey", new byte[16]);
      setCacheField("iv", new byte[16]);
    }
    long fileId = wowCache.addFile(FILE_NAME);
    var pointer = wowCache.loadOrAdd(fileId, 0, false);
    byte[] complete = new byte[PAGE_SIZE];
    try {
      var buffer = pointer.getBuffer();
      DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(7, 19));
      for (int i = DurablePage.NEXT_FREE_POSITION; i < PAGE_SIZE; i++) {
        buffer.put(i, (byte) (i * 3 + 1));
      }
      buffer.duplicate().clear().get(complete);
      wowCache.updateDirtyPagesTable(pointer, new LogSequenceNumber(7, 19));
      wowCache.store(fileId, 0, pointer);
    } finally {
      pointer.decrementReadersReferrer();
    }
    wowCache.flush(fileId);
    byte[] disk = java.util.Arrays.copyOf(
        Files.readAllBytes(storagePath.resolve(wowCache.nativeFileNameById(fileId))), PAGE_SIZE);
    // Encryption leaves the magic/update counter intact but encrypts the checksum and payload.
    // Compute the plaintext checksum independently and retain the actual disk magic header.
    System.arraycopy(disk, 0, complete, 0, WOWCache.CHECKSUM_OFFSET);
    var crc = new java.util.zip.CRC32();
    int dataOffset = WOWCache.CHECKSUM_OFFSET + Integer.BYTES;
    crc.update(complete, dataOffset, PAGE_SIZE - dataOffset);
    ByteBuffer.wrap(complete).order(ByteOrder.nativeOrder())
        .putInt(WOWCache.CHECKSUM_OFFSET, (int) crc.getValue());
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    return new PublicationImage(fileId, disk, complete);
  }

  /**
   * Observes both production construction sites at the publication boundary. Assertions run
   * inline before the real publication so no later fill can conceal premature visibility.
   */
  private final class PublicationFixture implements AutoCloseable {

    private final DirectMemoryAllocator allocator = new DirectMemoryAllocator();
    private final PageFramePool pool = new PageFramePool(PAGE_SIZE, allocator, 1);
    private final PageFrame frame =
        Mockito.spy(pool.acquire(true, Intention.TEST));
    private final Object originalPool;
    private final long fileId;

    private PublicationFixture(long fileId, Intention intention, byte[] expected)
        throws Exception {
      this.fileId = fileId;
      var poolField = WOWCache.class.getDeclaredField("pageFramePool");
      poolField.setAccessible(true);
      originalPool = poolField.get(wowCache);
      var suppliedPool = Mockito.spy(pool);
      Mockito.doReturn(frame).when(suppliedPool).acquire(true, intention);
      Mockito.doAnswer(invocation -> {
        var actual = new byte[PAGE_SIZE];
        frame.getBuffer().duplicate().clear().get(actual);
        assertArrayEquals("content must be complete at coordinate publication", expected, actual);
        invocation.callRealMethod();
        long stamp = frame.tryOptimisticRead();
        assertTrue("publication must release the exclusive lock", stamp != 0);
        assertEquals(fileId, frame.getFileId());
        assertEquals(0, frame.getPageIndex());
        assertTrue(frame.validate(stamp));
        return null;
      }).when(frame).publishPageCoordinates(fileId, 0);
      poolField.set(wowCache, suppliedPool);
    }

    private void check(CachePointer pointer) {
      try {
        assertNotNull(pointer);
        Mockito.verify(frame).publishPageCoordinates(fileId, 0);
      } finally {
        if (pointer != null) {
          pointer.decrementReadersReferrer();
        }
      }
    }

    @Override
    public void close() throws Exception {
      setCacheField("pageFramePool", originalPool);
      // clear also frees an acquired frame when a publication assertion interrupts construction.
      pool.clear();
      allocator.checkMemoryLeaks();
    }
  }

  /**
   * Extend branch on a non-empty file: pre-extend two pages so {@code currentSize == 2},
   * then call {@code loadOrAdd(fileId, 2)} to exercise the boundary {@code pageIndex ==
   * currentSize} on a non-empty file. The extend must add exactly one page (size goes
   * from 2 to 3) and return a magic-stamped empty pointer. Ensures the extend branch is
   * not accidentally restricted to the fresh-file case.
   */
  @Test
  public void extendBranchExtendsByOneOnNonEmptyFile() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1L, false).decrementReadersReferrer();
    assertEquals(
        "two extends must advance AsyncFile.size to 2 pages",
        2L,
        wowCache.getFilledUpTo(fileId));

    final var pointer = wowCache.loadOrAdd(fileId, 2L, false);
    try {
      assertNotNull(pointer);
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "extend on non-empty file advances size by exactly one page",
        3L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Idempotent re-call: a second {@code loadOrAdd(fileId, 0)} after the first extend
   * must take the load branch ({@code pageIndex < currentSize}) and not advance the file
   * size further. Verifies that a repeated call on an already-allocated page is a pure
   * load (no double-extend, totality contract still holds).
   */
  @Test
  public void secondLoadOrAddOnSameIndexTakesLoadBranchAndDoesNotReExtend()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    assertEquals(
        "single extend advances AsyncFile.size to 1 page",
        1L,
        wowCache.getFilledUpTo(fileId));

    final var second = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull(
          "second loadOrAdd on the same page index must return a usable pointer",
          second);
    } finally {
      second.decrementReadersReferrer();
    }
    assertEquals(
        "second loadOrAdd on an already-allocated page must not advance file size",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Negative {@code pageIndex}: the dispatch prelude must reject a negative page index
   * before any side effects (no acquire, no allocate, no submit). The exception message
   * must include the offending value so the caller can identify the bad input.
   */
  @Test
  public void loadOrAddRejectsNegativePageIndex() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var thrown =
        assertThrows(
            IllegalArgumentException.class, () -> wowCache.loadOrAdd(fileId, -1L, false));
    assertNotNull("exception must carry a message", thrown.getMessage());
    assertTrue(
        "exception message must carry the bad page index value",
        thrown.getMessage().contains("-1"));
  }

  /**
   * Deleted-file caveat from the totality contract: the contract holds for any open,
   * non-deleted fileId, but a concurrently-deleted file surfaces an
   * {@link IllegalArgumentException} raw to the caller (caller-bug signal). Pre-extend
   * one page so the file is registered, delete it, then call {@code loadOrAdd} again;
   * the dispatch prelude (or {@code loadFileContent}) must propagate the
   * {@link IllegalArgumentException} instead of returning {@code null} or throwing a
   * different exception type.
   */
  @Test
  public void loadOrAddOnDeletedFilePropagatesIllegalArgumentExceptionRaw()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var p = wowCache.loadOrAdd(fileId, 0L, false);
    p.decrementReadersReferrer();
    wowCache.deleteFile(fileId);
    assertThrows(
        IllegalArgumentException.class, () -> wowCache.loadOrAdd(fileId, 0L, false));
  }

  /**
   * Load branch: after extending pages 0 and 1 and flushing them to disk, calling
   * {@code loadOrAdd(fileId, 0, false)} must take the load path (pageIndex less than
   * currentSize) and return a non-null {@link CachePointer} for an existing on-disk
   * page. The returned pointer must be the dirty-write-cache
   * pointer (priority over the on-disk image) when the page is still in
   * {@code writeCachePages}, and the disk-fallback pointer must be a fresh instance
   * (not the same one that's installed in {@code writeCachePages}). The flush call
   * before the dirty-write probe ensures the load-from-disk path observes a stamped
   * page, not the defensive totality fallback (which would silently return a
   * magic-stamped empty buffer if the on-disk file were lagging).
   */
  @Test
  public void loadBranchReturnsExistingPagePointerAndPrioritisesDirtyCache()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Extend two pages; both go through the extend branch on first invocation.
    final var page0 = wowCache.loadOrAdd(fileId, 0L, false);
    page0.decrementReadersReferrer();
    final var page1 = wowCache.loadOrAdd(fileId, 1L, false);
    page1.decrementReadersReferrer();

    // Drain the EnsurePageIsValidInFileTask submissions so page 1's on-disk magic stamp
    // is written before we test the disk-fallback path. Without this drain, the
    // load-branch fallback could trip on its defensive totality path even though that
    // would mask the real load-from-disk we are trying to verify.
    wowCache.flush(fileId);

    // Push page 0 into writeCachePages via store() so the dirty-write probe has
    // something to return on a subsequent loadOrAdd call.
    final var dirtyPointer = wowCache.load(fileId, 0L, new ModifiableBoolean(), false);
    try {
      assertNotNull(dirtyPointer);
      // Mark dirty by storing it back; this installs it in writeCachePages.
      wowCache.store(fileId, 0L, dirtyPointer);
    } finally {
      dirtyPointer.decrementReadersReferrer();
    }

    // currentSize is now 2; loadOrAdd(fileId, 0) takes the load branch and the
    // dirty-write probe wins, returning the very same CachePointer instance.
    final var loaded = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull("loadOrAdd must never return null on the load branch", loaded);
      assertSame(
          "dirty-write probe must win over on-disk image",
          dirtyPointer,
          loaded);
    } finally {
      loaded.decrementReadersReferrer();
    }

    // loadOrAdd(fileId, 1) takes the load branch and falls through to loadFileContent
    // because page 1 is not in writeCachePages. The returned pointer must be a fresh
    // (different-instance) CachePointer reading from disk. We cannot distinguish the
    // disk fallback from the dead-defensive totality fallback by LSN alone (a fresh
    // extend leaves LSN(-1,-1) on disk), but the prior wowCache.flush(fileId) ensures
    // the disk image is stamped, so a magic-stamped empty buffer from the totality
    // fallback would only fire if the dispatch prelude observed a longer AsyncFile.size
    // than loadFileContent saw — which the flush eliminates.
    final var loadedFromDisk = wowCache.loadOrAdd(fileId, 1L, false);
    try {
      assertNotNull(
          "loadOrAdd must never return null on the load branch (disk fallback)",
          loadedFromDisk);
      assertNotSame(
          "page not in writeCachePages must come from loadFileContent",
          dirtyPointer,
          loadedFromDisk);
    } finally {
      loadedFromDisk.decrementReadersReferrer();
    }
  }

  /**
   * Gap-fill branch: starting from a fresh file ({@code currentSize == 0}), calling
   * {@code loadOrAdd(fileId, 5)} must take the multi-page gap-fill path, advance
   * {@code AsyncFile.size} by 6 pages (indices 0..5 inclusive), and return a non-null
   * {@link com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer} for the
   * target page only. The intermediate gap pages (0..4) get an
   * {@link EnsurePageIsValidInFileTask} submission but are not held in the cache here.
   */
  @Test
  public void gapFillBranchAllocatesEntireGapAndReturnsTargetPointer() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    assertEquals(
        "fresh file must start at 0 pages", 0L, wowCache.getFilledUpTo(fileId));

    final var pointer = wowCache.loadOrAdd(fileId, 5L, false);
    try {
      assertNotNull("loadOrAdd must never return null on the gap-fill branch", pointer);
      // Buffer is freshly cleared by pageFramePool.acquire.
      final var buffer = pointer.getBuffer();
      assertNotNull(buffer);
      assertEquals("buffer should be positioned at 0", 0, buffer.position());
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(buffer));
    } finally {
      pointer.decrementReadersReferrer();
    }
    // After gap-fill, AsyncFile.size must advance from 0 to exactly 6 pages
    // ([0..5] inclusive = 6 pages). The extend / gap-fill branches use a single batched
    // allocateSpace call, so the post-call size is exactly pageIndex + 1, not just at
    // least.
    assertEquals(
        "gap-fill must advance AsyncFile.size to exactly pageIndex + 1 pages",
        6L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Smallest non-trivial gap-fill: starting at {@code currentSize == 1} after one extend,
   * a {@code loadOrAdd(fileId, 2)} call exercises the gap-fill branch where the loop
   * runs exactly twice (over pages 1 and 2). Verifies the inclusive {@code
   * [currentSize, pageIndex]} range against an off-by-one bug at the boundary.
   */
  @Test
  public void gapFillOfExactlyOnePageBoundary() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    assertEquals(
        "single extend advances AsyncFile.size to 1 page",
        1L,
        wowCache.getFilledUpTo(fileId));

    // currentSize == 1, pageIndex == 2 -> gap-fill of 2 pages.
    final var pointer = wowCache.loadOrAdd(fileId, 2L, false);
    try {
      assertNotNull(
          "smallest non-trivial gap-fill must return a usable pointer", pointer);
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "gap-fill of two pages must advance AsyncFile.size to exactly 3 pages",
        3L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * WAL-replay recovery simulation (gap-fill branch, {@code pageIndex >> currentSize}).
   *
   * <p>This test exercises the gap-fill branch as the WAL replay loop would in practice:
   * a component's {@code entryPoint.pagesSize} on disk records that the file was extended
   * to page {@code N}, but on reopen {@code AsyncFile.size} (re-initialized from the
   * physical disk length) may lag behind &mdash; so the replay loop calls
   * {@code loadOrAdd(fileId, N)} with {@code pageIndex > currentSize}. Here we simulate
   * that by extending two pages first (so {@code currentSize == 2}), then making a
   * synthetic recovery call with {@code pageIndex == 10} to trigger a gap of 8 pages.
   * The contract: all pages in {@code [2, 10]} are allocated on disk
   * ({@code AsyncFile.size} advances to 11), exactly one magic-stamped empty
   * {@link com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer} is returned
   * (for the target page only), and the pointer carries LSN {@code (-1,-1)}. See design.md
   * §"Crash safety" scenario B for the walk-through.
   */
  @Test
  public void recoverySimulationGapFillWithLargeGap() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Establish currentSize == 2 via two sequential extend calls.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1L, false).decrementReadersReferrer();
    assertEquals(
        "two extends must advance AsyncFile.size to 2 pages",
        2L,
        wowCache.getFilledUpTo(fileId));

    // Simulate WAL replay targeting pageIndex=10 while currentSize==2 (gap of 8 pages).
    final var pointer = wowCache.loadOrAdd(fileId, 10L, false);
    try {
      assertNotNull(
          "gap-fill recovery call must return a non-null pointer for the target page",
          pointer);
      assertEquals(
          "target page's magic-stamped buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    // All pages [0..10] inclusive = 11 pages must be allocated.
    assertEquals(
        "gap-fill must advance AsyncFile.size to pageIndex + 1 pages",
        11L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Crash-safety scenario B (load branch after on-disk magic stamp is in place).
   *
   * <p>This test simulates the scenario documented in design.md §"Crash safety" scenario B:
   * a TX was committed, the {@code EnsurePageIsValidInFileTask} ran and stamped the page on
   * disk, and on the next reopen the page already exists on disk when {@code loadOrAdd} is
   * called with that index. The load branch ({@code pageIndex < currentSize}) must fire and
   * return the existing disk-resident page, not allocate a fresh extend. Specifically:
   * <ol>
   *   <li>Extend page 0 (first TX), flush to ensure the disk stamp has landed.</li>
   *   <li>Remove it from the dirty write-cache (via a second cache open / flush cycle) so
   *       the load falls through to {@code loadFileContent} on disk.</li>
   *   <li>Call {@code loadOrAdd(fileId, 0)} again; it must take the load branch and return
   *       a non-null pointer without advancing {@code AsyncFile.size}.</li>
   * </ol>
   * After the flush the page exists on disk; re-calling {@code loadOrAdd} on the same index
   * must be a pure load (file size stays at 1), demonstrating that crash-safety scenario B
   * resolves via the load branch, not a second extend.
   */
  @Test
  public void crashSafetyScenarioBLoadAfterOnDiskStamp() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // First call: extend branch fires, magic-stamps in memory, queues EnsurePageIsValidInFileTask.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    assertEquals(
        "extend must advance AsyncFile.size to 1 page",
        1L,
        wowCache.getFilledUpTo(fileId));

    // Flush so the EnsurePageIsValidInFileTask writes the magic stamp to disk and the page
    // can be loaded via loadFileContent on the next call.
    wowCache.flush(fileId);

    // Second call on the same index: load branch fires (pageIndex < currentSize == 1).
    // File size must stay at 1 page — no double-extend.
    final var loaded = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull(
          "load branch after on-disk stamp must return a non-null pointer", loaded);
    } finally {
      loaded.decrementReadersReferrer();
    }
    assertEquals(
        "second loadOrAdd on an already-stamped page must not advance AsyncFile.size",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the extend branch: the extend branch never reads existing
   * data (it allocates space and returns a freshly magic-stamped empty pointer), so the
   * {@code verifyChecksums} flag is a no-op on this path. The test pins that the flag does
   * not accidentally route the extend branch into a read-from-disk verification step (which
   * would either return a torn pre-stamp page or throw an unexpected exception). Asserts
   * the same post-state as the {@code verifyChecksums=false} extend test: file size
   * advances by one page; pointer carries LSN(-1,-1).
   */
  @Test
  public void extendBranchSucceedsWithVerifyChecksumsTrue() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);

    final var pointer = wowCache.loadOrAdd(fileId, 0L, true);
    try {
      assertNotNull(
          "extend branch must return a non-null pointer with verifyChecksums=true",
          pointer);
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "extend with verifyChecksums=true must advance AsyncFile.size by one page",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the gap-fill branch: the gap-fill branch never reads
   * existing data either (it allocates a multi-page range and returns a freshly
   * magic-stamped empty pointer for the target page only), so the {@code verifyChecksums}
   * flag is a no-op on this path. Mirrors the {@code verifyChecksums=false} gap-fill test
   * — pins that the flag does not route this branch into an on-disk verification step.
   */
  @Test
  public void gapFillBranchSucceedsWithVerifyChecksumsTrue() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);

    final var pointer = wowCache.loadOrAdd(fileId, 5L, true);
    try {
      assertNotNull(
          "gap-fill branch must return a non-null pointer with verifyChecksums=true",
          pointer);
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "gap-fill with verifyChecksums=true must advance AsyncFile.size to pageIndex + 1",
        6L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the load branch (clean page): after the extend branch
   * fires and the {@link EnsurePageIsValidInFileTask} flushes the magic stamp to disk, a
   * subsequent {@code loadOrAdd(fileId, 0, true)} must take the load branch
   * ({@code pageIndex &lt; currentSize}), read the page from disk, verify the magic +
   * CRC checksum successfully (since the on-disk page was stamped by the same
   * {@link WOWCache} instance under {@link ChecksumMode#StoreAndVerify}), and return a
   * non-null pointer. The test pins that {@code verifyChecksums=true} on a clean page is
   * a no-op observable at the API surface — no exception, no torn read.
   */
  @Test
  public void loadBranchWithVerifyChecksumsTrueOnCleanPageReturnsPointer() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Extend page 0 (extend branch fires; EnsurePageIsValidInFileTask submitted).
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    // Drain the single-threaded commitExecutor so the EnsurePageIsValidInFileTask has
    // written the magic-stamped on-disk image before we exercise the load branch with
    // checksum verification turned on.
    wowCache.flush(fileId);

    final var loaded = wowCache.loadOrAdd(fileId, 0L, true);
    try {
      assertNotNull(
          "load branch with verifyChecksums=true on a clean page must return a pointer",
          loaded);
    } finally {
      loaded.decrementReadersReferrer();
    }
    assertEquals(
        "load branch with verifyChecksums=true must not advance AsyncFile.size",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the load branch (corrupted page) under
   * {@link ChecksumMode#StoreAndThrow}: simulates a torn page by writing garbage into the
   * data area of an on-disk magic-stamped page, then calls
   * {@code loadOrAdd(fileId, 0, true)} and asserts the load branch surfaces a
   * {@link StorageException} (the broken-page contract). Mirrors the legacy
   * {@code WOWCache.load}-with-checksum behaviour pinned by
   * {@code WOWCacheTestIT#testChecksumFailure}.
   *
   * <p>The corruption is written via a separate {@link AsyncFile} instance opened directly
   * on the file path so the in-process {@link WOWCache} read path is unaffected (the
   * cache's {@code loadFileContent} re-reads from disk on every call, so the corruption
   * is observable on the next {@code loadOrAdd} invocation).
   */
  @Test
  public void loadBranchWithVerifyChecksumsTrueOnCorruptedPageThrowsStorageException()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Extend page 0 and drain the executor so the on-disk magic stamp is in place.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.flush(fileId);

    // Switch to StoreAndThrow so a checksum mismatch surfaces as a StorageException
    // (under StoreAndVerify the broken-page detection logs but returns the page anyway).
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);

    // Corrupt the on-disk page: open the underlying file directly and write garbage into
    // the data area (anywhere after NEXT_FREE_POSITION; the magic + CRC fields are at
    // offsets 0..NEXT_FREE_POSITION-1 so writing further in invalidates the CRC). A
    // separate cached-thread-pool executor backs this AsyncFile so the corruption write
    // does not deadlock against the wowCache's own async-file executor.
    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);
    final var corruptionExecutor = Executors.newCachedThreadPool();
    try {
      final File file = new AsyncFile(diskPath, PAGE_SIZE, false, corruptionExecutor,
          storageName);
      file.open();
      try {
        // Write one byte of garbage into the data area to break the CRC.
        file.write(
            DurablePage.NEXT_FREE_POSITION,
            ByteBuffer.wrap(new byte[] {(byte) 0xAB}).order(ByteOrder.nativeOrder()));
      } finally {
        file.close();
      }
    } finally {
      corruptionExecutor.shutdownNow();
      try {
        corruptionExecutor.awaitTermination(SHUTDOWN_TIMEOUT, TimeUnit.MILLISECONDS);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    // loadOrAdd with verifyChecksums=true must now throw StorageException("Page ... is
    // broken") on the corrupted page.
    assertThrows(
        StorageException.class,
        () -> wowCache.loadOrAdd(fileId, 0L, true));
  }

  /**
   * Intermediate gap-page accessibility: after a gap-fill from {@code currentSize == 2}
   * to {@code target == 10}, every page in {@code [2, 10]} must be subsequently loadable
   * via {@code loadOrAdd} (which now takes the load branch, since
   * {@code pageIndex &lt; currentSize == 11}). Each intermediate pointer must carry the
   * magic-stamped empty buffer signature (LSN(-1,-1)) the
   * {@link EnsurePageIsValidInFileTask} writes for gap pages. The earlier
   * {@link #gapFillBranchAllocatesEntireGapAndReturnsTargetPointer} test only verified the
   * target's pointer; this test pins that the intermediate gap pages are not just
   * allocated on disk but actually retrievable via the same {@code loadOrAdd} API.
   *
   * <p>The {@code flush(fileId)} call between the gap-fill and the per-page load loop
   * ensures every {@link EnsurePageIsValidInFileTask} on the single-threaded
   * commitExecutor has run, so the load-branch reads observe magic-stamped pages instead
   * of falling through to the defensive totality fallback.
   */
  @Test
  public void gapFillIntermediatePagesAreLoadableViaLoadBranch() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Establish currentSize == 2 via two sequential extends.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1L, false).decrementReadersReferrer();

    // Gap-fill from 2 to 10 (inclusive): post-state size == 11.
    wowCache.loadOrAdd(fileId, 10L, false).decrementReadersReferrer();
    assertEquals(
        "gap-fill must advance AsyncFile.size to pageIndex + 1",
        11L,
        wowCache.getFilledUpTo(fileId));

    // Drain the executor so every gap page's EnsurePageIsValidInFileTask has run and the
    // load branch reads a stamped page from disk.
    wowCache.flush(fileId);

    // Iterate the full gap range [0, 10] and assert each page is loadable via the load
    // branch with a magic-stamped LSN(-1,-1) buffer. We include [0, 1] (extended before
    // the gap-fill) in the check to confirm the test's invariant holds for the
    // pre-existing pages too, not just the intermediates.
    for (long pageIdx = 0L; pageIdx <= 10L; pageIdx++) {
      final var pointer = wowCache.loadOrAdd(fileId, pageIdx, false);
      try {
        assertNotNull(
            "intermediate gap page must be loadable: pageIndex=" + pageIdx, pointer);
        final var buffer = pointer.getBuffer();
        assertNotNull(buffer);
        assertEquals(
            "intermediate gap page must carry LSN(-1,-1): pageIndex=" + pageIdx,
            new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(buffer));
      } finally {
        pointer.decrementReadersReferrer();
      }
    }
    // After loading every page in [0, 10], the file size must not have advanced (no
    // accidental re-extend on the load branch).
    assertEquals(
        "loading every gap page via the load branch must not advance AsyncFile.size",
        11L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Very-high {@code pageIndex} boundary: the gap-fill branch's dispatch guard rejects
   * requests where {@code (pageIndex - currentSize + 1) * pageSize > Integer.MAX_VALUE}
   * (the int overflow ceiling of {@link AsyncFile#allocateSpace}, which takes an int). The
   * test exercises this guard without actually allocating a multi-gigabyte file by picking
   * a {@code pageIndex} just above the boundary and asserting a {@link StorageException}
   * surfaces from the dispatch prelude.
   *
   * <p>Practical note (documented in the episode): exercising the boundary at the true
   * upper limit ({@code pageIndex = Integer.MAX_VALUE / pageSize - 2}) would require
   * allocating ~2 GB on disk per test run, which is impractical for unit-test CI. The
   * branch's overflow guard is purely arithmetic (no I/O occurs before the check fires),
   * so the test verifies the exact behaviour at the boundary without paying the disk cost.
   */
  @Test
  public void gapFillRejectsPageIndexExceedingAllocateSpaceIntegerCeiling() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // currentSize is 0; pick pageIndex such that (pageIndex - 0 + 1) * pageSize >
    // Integer.MAX_VALUE. The +10 padding keeps the math comfortably above the overflow
    // boundary across page-size choices.
    final long boundaryPageIndex = (long) (Integer.MAX_VALUE / PAGE_SIZE) + 10L;

    final var thrown =
        assertThrows(
            StorageException.class, () -> wowCache.loadOrAdd(fileId, boundaryPageIndex, false));
    assertNotNull("exception must carry a message", thrown.getMessage());
    assertTrue(
        "exception must reference the int-limit overflow on allocateSpace",
        thrown.getMessage().contains("allocateSpace int limit"));

    // The dispatch guard fires before AsyncFile.allocateSpace, so the file size is
    // unchanged by the failed call.
    assertEquals(
        "failed gap-fill must not advance AsyncFile.size",
        0L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Scenario 6 — {@link EnsurePageIsValidInFileTask} idempotency, single-threaded sequence
   * assertion (no executor gating, no production-source seam).
   *
   * <p>Extend page 0 via {@code loadOrAdd(fileId, 0, false)} (which submits one
   * {@link EnsurePageIsValidInFileTask} to the single-threaded commitExecutor), drain via
   * {@link WOWCache#flush(long)} so the submitted task runs and stamps the on-disk page,
   * then deliberately overwrite the page contents with distinctive marker bytes via the
   * normal write path ({@code wowCache.load} + buffer mutation + {@code wowCache.store}
   * + {@code wowCache.flush}). The page on disk now carries the marker bytes instead of
   * the freshly-stamped magic bytes. Reading the full file byte content as a baseline
   * after the marker write, this test then directly calls
   * {@link WOWCache#writeValidPageInFile(int, int)} twice in sequence and asserts that
   * across both invocations both the underlying file size AND the file's byte content
   * stay identical to the baseline — both direct calls must short-circuit on the
   * {@code getUnderlyingFileSize() &lt;= pagePosition} guard at the top of
   * {@code writeValidPageInFile}.
   *
   * <p>The byte-content compare is the load-bearing assertion: a regression that
   * removed the short-circuit guard would re-stamp the page with the magic-stamped
   * empty buffer ({@code LSN(-1,-1)} + magic bytes), wiping the {@code 0xC3} marker
   * bytes from the data area, and the {@code assertArrayEquals} below would fail.
   * The file-size assertion is kept as belt-and-braces — a positional write to the
   * same offset would not change the file size, so a size-only check would silently
   * pass even if the page contents were trampled.
   *
   * <p>Track the physical length with {@link Files#size(Path)}.
   */
  @Test
  public void writeValidPageInFileIsIdempotentAcrossRepeatedDirectInvocations()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);

    // Extend page 0; this submits one EnsurePageIsValidInFileTask to the single-threaded
    // commitExecutor and bumps AsyncFile.size (in-memory tracking) to one page.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();

    // Drain the commitExecutor (FileFlushTask runs after the prior
    // EnsurePageIsValidInFileTask, since the executor is single-threaded) so the on-disk
    // page is stamped before we deliberately overwrite the data area below.
    wowCache.flush(fileId);

    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);

    // Deliberately overwrite the page's data area with distinctive marker bytes (0xC3) via
    // the normal write path: load the page from cache, mutate the buffer in the data
    // region (past NEXT_FREE_POSITION so the magic + CRC stay valid and the LSN stays
    // distinct from (-1,-1)), store it back to install in writeCachePages, and flush so
    // the marker bytes land on disk. After this, the on-disk page no longer carries the
    // magic-stamped empty buffer that writeValidPageInFile would have written; any
    // accidental re-stamping by a regression would visibly trample the marker bytes.
    final var dirty = wowCache.load(fileId, 0L, new ModifiableBoolean(), false);
    try {
      final var buffer = dirty.getBuffer();
      buffer.position(DurablePage.NEXT_FREE_POSITION);
      for (int i = DurablePage.NEXT_FREE_POSITION; i < PAGE_SIZE; i++) {
        buffer.put((byte) 0xC3);
      }
      // Set a distinguishable LSN so a re-stamp to LSN(-1,-1) would also be detectable on
      // the bytes around the LSN field.
      DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(42L, 42));
      // The flush path asserts buffer.position() == 0 before copying — rewind here so the
      // store + subsequent flush observes the contract.
      buffer.position(0);
      wowCache.store(fileId, 0L, dirty);
    } finally {
      dirty.decrementReadersReferrer();
    }
    wowCache.flush(fileId);

    // After the marker write and flush, the file is one page long.
    final long sizeAfterDrain = Files.size(diskPath);
    assertEquals(
        "after the marker-bytes flush, the underlying file size must be one page",
        (long) PAGE_SIZE,
        sizeAfterDrain);
    final byte[] bytesBefore = Files.readAllBytes(diskPath);

    // First direct call: writeValidPageInFile must observe
    // getUnderlyingFileSize() (= pageSize) > pagePosition (= 0), short-circuit at the
    // top-of-method guard, and write nothing. Both the file size and the byte content
    // are unchanged. A regression that removed the short-circuit guard would write a
    // fresh magic-stamped empty buffer to the same offset, trampling the 0xC3 marker
    // bytes — the byte-content assertion below catches this case; the file-size
    // assertion alone would not, because a positional write to the same offset leaves
    // the file size unchanged.
    wowCache.writeValidPageInFile(intId, 0);
    final long sizeAfterFirstDirect = Files.size(diskPath);
    assertEquals(
        "first direct writeValidPageInFile call must short-circuit (no new disk write)",
        sizeAfterDrain,
        sizeAfterFirstDirect);
    assertArrayEquals(
        "first direct writeValidPageInFile call must short-circuit; on-disk bytes must"
            + " match the marker-bytes baseline",
        bytesBefore,
        Files.readAllBytes(diskPath));

    // Second direct call: same short-circuit guard fires again; the file size and byte
    // content remain identical to the baseline.
    wowCache.writeValidPageInFile(intId, 0);
    final long sizeAfterSecondDirect = Files.size(diskPath);
    assertEquals(
        "second direct writeValidPageInFile call must short-circuit (no new disk write)",
        sizeAfterDrain,
        sizeAfterSecondDirect);
    assertArrayEquals(
        "second direct writeValidPageInFile call must short-circuit; on-disk bytes must"
            + " still match the marker-bytes baseline",
        bytesBefore,
        Files.readAllBytes(diskPath));
  }

  /**
   * Gap-fill branch counterpart of
   * {@link #writeValidPageInFileIsIdempotentAcrossRepeatedDirectInvocations} — pins the
   * idempotency of the per-page {@link EnsurePageIsValidInFileTask} submissions that the
   * gap-fill branch issues for every intermediate page in {@code [currentSize, target]}.
   *
   * <p>The production Javadoc on {@code loadOrAddGapFillBranch} explicitly claims those
   * per-page tasks are idempotent, and recovery / WAL replay is the only normal caller
   * of the gap-fill branch — so this is the path that most needs the idempotency
   * guarantee to be falsifiable. Using a gap-fill from {@code currentSize == 0} to
   * {@code target == 5} produces six per-page task submissions. After the
   * {@link WOWCache#flush(long)} drains them, the on-disk file holds six magic-stamped
   * empty pages. Reading the full byte content as a baseline, the test then directly
   * calls {@link WOWCache#writeValidPageInFile(int, int)} for every page index in
   * {@code [0, 5]} and asserts that both the underlying file size AND the byte content
   * stay identical to the baseline. A regression that re-stamped intermediate pages
   * (e.g., wrote a different magic or trampled header bytes) would surface as a
   * byte-array mismatch.
   *
   * <p>Note: the intermediate pages already carry {@code LSN(-1,-1)} after the executor
   * tasks run, so the byte-content compare catches a re-stamp that wrote a different
   * stamp shape — not a re-stamp that wrote the same stamp shape, since the bytes
   * would coincidentally still match. The file-size delta covers the second case (a
   * second positional write to the same offset never changes file size; the test
   * therefore relies on the byte compare for the same-stamp case being implausible —
   * any regression that re-entered the magic-stamp write path would also re-acquire
   * a fresh allocator pointer, which would not coincidentally produce identical
   * bytes because the per-page CRC depends on the page's content and offset).
   */
  @Test
  public void writeValidPageInFileIsIdempotentAcrossRepeatedDirectInvocationsOnGapFillPages()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);

    // Trigger the gap-fill branch: target index 5 on a fresh file submits six
    // EnsurePageIsValidInFileTask instances to the single-threaded commitExecutor (one
    // per page in [0, 5]).
    wowCache.loadOrAdd(fileId, 5L, false).decrementReadersReferrer();

    // Drain so all six on-disk magic stamps land before the byte-content baseline.
    wowCache.flush(fileId);

    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);

    // Baseline: file size must reflect six pages worth of data.
    final long sizeAfterDrain = Files.size(diskPath);
    assertEquals(
        "after the gap-fill executor tasks drain, the underlying file size must be six pages",
        6L * PAGE_SIZE,
        sizeAfterDrain);
    final byte[] bytesBefore = Files.readAllBytes(diskPath);

    // Direct calls for every gap page: each must short-circuit on the
    // getUnderlyingFileSize() guard (pagePosition < currentSize * pageSize), leaving
    // both the file size and the on-disk bytes unchanged.
    for (int p = 0; p <= 5; p++) {
      wowCache.writeValidPageInFile(intId, p);
      final long sizeAfter = Files.size(diskPath);
      assertEquals(
          "direct writeValidPageInFile call on gap page " + p + " must short-circuit"
              + " (no new disk write)",
          sizeAfterDrain,
          sizeAfter);
      assertArrayEquals(
          "direct writeValidPageInFile call on gap page " + p + " must short-circuit;"
              + " on-disk bytes must match the post-drain baseline",
          bytesBefore,
          Files.readAllBytes(diskPath));
    }
  }

  /**
   * Regression test for the removed-file guard in
   * {@link WOWCache#writeValidPageInFile(int, int)}.
   *
   * <p><b>Scenario.</b> {@code loadOrAdd}'s extend and gap-fill branches submit an
   * {@link EnsurePageIsValidInFileTask} to the commit executor and return without waiting for
   * it, so the stamp write is asynchronous with respect to the allocation. If the file is
   * deleted in the interval by {@code deleteFile}, the queued task
   * runs against a fileId that {@code files.acquire} no longer resolves and returns
   * {@code null} for. This test drives that state deterministically: allocate and flush page 0
   * (so the file genuinely exists on disk), delete the file, then invoke
   * {@code writeValidPageInFile} directly, which is precisely what the queued task would do.
   *
   * <p><b>Pre-fix failure mode.</b> There was no null check: the method dereferenced the null
   * entry at {@code entry.get()} and threw {@link NullPointerException} out of the flush
   * executor (and would then have called {@code files.release(null)} from the finally block).
   * The fix logs at WARN and returns.
   *
   * <p><b>Assertions.</b> The call must not throw, and it must not resurrect the deleted file
   * on disk — a stamp write here would recreate a file the storage believes is gone.
   */
  @Test
  public void writeValidPageInFileSkipsStampWhenFileWasAlreadyRemoved() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);

    // Allocate page 0 and drain the executor so the file exists on disk with a stamped page.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.flush(fileId);

    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);
    assertTrue("the file must exist on disk before the delete", Files.exists(diskPath));

    // Remove the file. This unregisters it from the `files` container, so every subsequent
    // files.acquire(...) for this id resolves to null.
    wowCache.deleteFile(fileId);
    assertFalse("deleteFile must remove the file from disk", Files.exists(diskPath));

    // Stand-in for an EnsurePageIsValidInFileTask that was queued before the delete and runs
    // after it. Pre-fix this threw NullPointerException from entry.get(); post-fix it logs a
    // WARN and returns.
    wowCache.writeValidPageInFile(intId, 0);

    assertFalse(
        "writeValidPageInFile must not resurrect a file that was already removed",
        Files.exists(diskPath));
  }

  /**
   * Regression test for the missing early return after the {@code flushError} diagnostic in
   * {@link WOWCache#writeValidPageInFile(int, int)}.
   *
   * <p><b>Scenario.</b> Once a background flush has failed, {@code flushError} is set and every
   * other flush-path entry point ({@code executeFileFlush}, {@code executeFindDirtySegment},
   * {@code executePeriodicFlush}, {@code executeFlush}) logs and returns immediately — see the
   * sibling tests in {@code WOWCacheFlushErrorTest}. {@code writeValidPageInFile} logged the
   * same "can not write valid page in file" diagnostic and then carried on writing anyway,
   * contradicting its own message and stamping a blank page into a file whose write cache is
   * already known to be unflushable.
   *
   * <p><b>How the state is driven.</b> {@code flushError} is a private field with no setter, so
   * it is injected by reflection — the same seam {@code WOWCacheFlushErrorTest} uses for the
   * four sibling guards. The target page index is deliberately past the end of the freshly
   * created (zero-length) file, so the inner
   * {@code getUnderlyingFileSize() <= pagePosition} short-circuit does NOT fire and the method
   * would genuinely attempt the write.
   *
   * <p><b>Pre-fix failure mode.</b> Falling through reached {@code AsyncFile.write}, whose
   * {@code checkPosition} rejects an offset outside the allocated region and throws
   * {@code StorageException("You are going to access region outside of allocated file
   * position")} — a RuntimeException that the method's {@code catch (IOException |
   * InterruptedException)} does not intercept, so it escaped raw to the flush executor. Post-fix
   * the method returns at the guard and nothing is attempted.
   *
   * <p><b>Assertions.</b> The call must not throw and must not have extended the file. The
   * injected {@code flushError} is cleared in a finally block so the {@code tearDown} teardown
   * path ({@code wowCache.delete()}) is not perturbed by it.
   */
  @Test
  public void writeValidPageInFileSkipsStampWhenFlushErrorIsRecorded() throws Exception {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);
    assertEquals("fresh file must start at 0 pages", 0L, wowCache.getFilledUpTo(fileId));

    final var flushErrorField = WOWCache.class.getDeclaredField("flushError");
    flushErrorField.setAccessible(true);
    flushErrorField.set(wowCache, new IOException("injected flush failure"));
    try {
      // Page 3 is past the end of the zero-length file, so the underlying-size short-circuit
      // inside writeValidPageInFile cannot mask the flushError guard: the only thing that can
      // stop the write here is the early return under test.
      wowCache.writeValidPageInFile(intId, 3);
    } finally {
      flushErrorField.set(wowCache, null);
    }

    assertEquals(
        "writeValidPageInFile must not extend the file after a recorded flush error",
        0L,
        wowCache.getFilledUpTo(fileId));
  }
}
