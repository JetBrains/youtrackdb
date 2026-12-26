package com.jetbrains.youtrackdb.internal.core.storage.fs;

import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.TimeRate;
import com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.CompletionHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.MockedStatic;

public class AsyncFileTest {

  /** Only issued page-file force calls count, including failures and retries. */
  @org.junit.experimental.categories.Category(com.jetbrains.youtrackdb.internal.SequentialTest.class)
  @Test
  public void fsyncMetricCountsIssuedCallsOnly() throws Exception {
    com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager.startUp(false);
    var counter = com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager.instance()
        .getMetricsRegistry().globalMetric(
            com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics.DATA_FILE_FSYNC_COUNT);
    for (boolean enabled : new boolean[] {false, true}) {
      var channel = mock(AsynchronousFileChannel.class);
      var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, enabled);
      var channelField = AsyncFile.class.getDeclaredField("fileChannel");
      channelField.setAccessible(true);
      channelField.set(file, channel);
      var dirtyField = AsyncFile.class.getDeclaredField("dirtyCounter");
      dirtyField.setAccessible(true);
      var dirty = (java.util.concurrent.atomic.AtomicLong) dirtyField.get(file);
      dirty.set(1);
      long before = counter.getValue();
      file.synch();
      Assert.assertEquals(before + (enabled ? 1 : 0), counter.getValue().longValue());
      file.synch();
      Assert.assertEquals(before + (enabled ? 1 : 0), counter.getValue().longValue());
      if (enabled) {
        dirty.set(1);
        org.mockito.Mockito.doThrow(new java.io.IOException("force failure"))
            .when(channel).force(true);
        Assert.assertThrows(StorageException.class, file::synch);
        Assert.assertEquals(before + 2, counter.getValue().longValue());
        Assert.assertEquals(1, dirty.get());
        org.mockito.Mockito.doNothing().when(channel).force(true);
        file.synch();
        Assert.assertEquals(before + 3, counter.getValue().longValue());
      }
      file.close();
    }
  }

  private static Path buildDirectoryPath;

  private static final String STORAGE_NAME = AsyncFileTest.class.getSimpleName();

  /**
   * Shared executor used by every {@link AsyncFile} construction in the tests below.
   * Allocated in {@link #before()} and shut down in {@link #after()} so the surefire
   * JVM does not accumulate ~24 cached thread pools (with non-daemon worker threads)
   * across the lifetime of this class. {@code testCopyToCopiesAllData} keeps its own
   * second executor for the destination AsyncFile and shuts it down inline.
   */
  private ExecutorService executor;

  @BeforeClass
  public static void beforeClass() {
    var buildDirectory = System.getProperty("buildDirectory");
    if (buildDirectory == null || buildDirectory.isEmpty()) {
      buildDirectory = ".";
    }

    buildDirectory += File.separator + "localPaginatedCollectionTestV2";
    buildDirectoryPath = Paths.get(buildDirectory);
  }

  @Before
  public void before() {
    FileUtils.deleteRecursively(buildDirectoryPath.toFile());
    executor = Executors.newCachedThreadPool();
  }

  @After
  public void after() {
    // Shut down the per-test executor FIRST so any AsyncFile worker threads release
    // their file channels before the working directory is wiped — otherwise the
    // deleteRecursively call below could race with an in-flight write on platforms
    // that hold an OS-level lock until the channel actually closes.
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
    // Ensure the test artifact file is removed after each test so it is not left
    // untracked in the working tree after the last test in this class completes.
    FileUtils.deleteRecursively(buildDirectoryPath.toFile());
  }

  @Test
  public void physicalCreationNotifiesOnceButOpenAndCollisionDoNotNotify() throws Exception {
    var notifications = new AtomicInteger();
    var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false,
        () -> {
          Assert.assertTrue(Files.isRegularFile(buildDirectoryPath));
          notifications.incrementAndGet();
        });
    try {
      file.create();
      Assert.assertEquals(1, notifications.get());
      file.close();
      file.open();
      Assert.assertEquals(1, notifications.get());
      file.close();
      Assert.assertThrows(java.nio.file.FileAlreadyExistsException.class, file::create);
      Assert.assertEquals(1, notifications.get());
    } finally {
      file.close();
    }
  }

  @Test
  public void testWrite() throws Exception {
    final AsyncFile file =
        new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    file.allocateSpace(128);
    file.allocateSpace(256);

    final var position = file.allocateSpace(1024);
    Assert.assertEquals(128 + 256, position);

    final var data = new byte[1024];
    final var random = new Random();

    random.nextBytes(data);

    file.write(position, ByteBuffer.wrap(data));

    final var result = ByteBuffer.allocate(1024).order(ByteOrder.nativeOrder());
    file.read(position, result, true);

    Assert.assertArrayEquals(data, result.array());
    file.close();
  }

  @Test
  public void testOpenWrite() throws Exception {
    AsyncFile file = new AsyncFile(buildDirectoryPath, 1, false, executor,
        STORAGE_NAME);
    file.create();

    file.allocateSpace(128);
    file.allocateSpace(256);

    final var position = file.allocateSpace(1024);
    Assert.assertEquals(128 + 256, position);

    final var data = new byte[1024];
    final var random = new Random();

    random.nextBytes(data);

    file.write(position, ByteBuffer.wrap(data));

    file.close();
    file.open();

    final var result = ByteBuffer.allocate(1024).order(ByteOrder.nativeOrder());
    file.read(position, result, true);
    Assert.assertArrayEquals(data, result.array());

    file.close();
  }

  @Test
  public void testWriteSeveralChunks() throws Exception {
    AsyncFile file = new AsyncFile(buildDirectoryPath, 1, false, executor,
        STORAGE_NAME);
    file.create();

    final var position1 = file.allocateSpace(128);
    final var position2 = file.allocateSpace(256);
    final var position3 = file.allocateSpace(1024);

    Assert.assertEquals(0, position1);
    Assert.assertEquals(128, position2);
    Assert.assertEquals(128 + 256, position3);

    final var data1 = new byte[128];
    final var data2 = new byte[256];
    final var data3 = new byte[1024];

    final var random = new Random();

    random.nextBytes(data1);
    random.nextBytes(data2);
    random.nextBytes(data3);

    final List<RawPairLongObject<ByteBuffer>> buffers = new ArrayList<>();

    buffers.add(new RawPairLongObject<>(position1, ByteBuffer.wrap(data1)));
    buffers.add(new RawPairLongObject<>(position2, ByteBuffer.wrap(data2)));
    buffers.add(new RawPairLongObject<>(position3, ByteBuffer.wrap(data3)));

    final var result = file.write(buffers);
    result.await();

    final var result1 = ByteBuffer.allocate(128);
    final var result2 = ByteBuffer.allocate(256);
    final var result3 = ByteBuffer.allocate(1024);

    file.read(position1, result1, true);
    file.read(position2, result2, true);
    file.read(position3, result3, true);

    Assert.assertArrayEquals(result1.array(), data1);
    Assert.assertArrayEquals(result2.array(), data2);
    Assert.assertArrayEquals(result3.array(), data3);

    file.close();
  }

  @Test
  public void testOpenWriteSeveralChunks() throws Exception {
    AsyncFile file = new AsyncFile(buildDirectoryPath, 1, false, executor,
        STORAGE_NAME);
    file.create();

    final var position1 = file.allocateSpace(128);
    final var position2 = file.allocateSpace(256);
    final var position3 = file.allocateSpace(1024);

    final var data1 = new byte[128];
    final var data2 = new byte[256];
    final var data3 = new byte[1024];

    final var random = new Random();

    random.nextBytes(data1);
    random.nextBytes(data2);
    random.nextBytes(data3);

    final List<RawPairLongObject<ByteBuffer>> buffers = new ArrayList<>();

    buffers.add(new RawPairLongObject<>(position1, ByteBuffer.wrap(data1)));
    buffers.add(new RawPairLongObject<>(position2, ByteBuffer.wrap(data2)));
    buffers.add(new RawPairLongObject<>(position3, ByteBuffer.wrap(data3)));

    final var result = file.write(buffers);
    result.await();
    file.close();
    file.open();

    final var result1 = ByteBuffer.allocate(128);
    final var result2 = ByteBuffer.allocate(256);
    final var result3 = ByteBuffer.allocate(1024);

    file.read(position1, result1, true);
    file.read(position2, result2, true);
    file.read(position3, result3, true);

    Assert.assertArrayEquals(result1.array(), data1);
    Assert.assertArrayEquals(result2.array(), data2);
    Assert.assertArrayEquals(result3.array(), data3);

    file.close();
  }

  @Test
  public void testOpenWriteSeveralChunksTwo() throws Exception {
    AsyncFile file = new AsyncFile(buildDirectoryPath, 1, false, executor,
        STORAGE_NAME);
    file.create();

    final var position1 = file.allocateSpace(128);
    final var position2 = file.allocateSpace(256);
    final var position3 = file.allocateSpace(1024);

    final var data1 = new byte[128];
    final var data2 = new byte[256];
    final var data3 = new byte[1024];

    final var random = new Random();

    random.nextBytes(data1);
    random.nextBytes(data2);
    random.nextBytes(data3);

    final List<RawPairLongObject<ByteBuffer>> buffers = new ArrayList<>();

    buffers.add(new RawPairLongObject<>(position1, ByteBuffer.wrap(data1)));
    buffers.add(new RawPairLongObject<>(position2, ByteBuffer.wrap(data2)));

    final var result = file.write(buffers);
    result.await();

    file.write(position3, ByteBuffer.wrap(data3));

    final var result1 = ByteBuffer.allocate(128);
    final var result2 = ByteBuffer.allocate(256);
    final var result3 = ByteBuffer.allocate(1024);

    file.read(position1, result1, true);
    file.read(position2, result2, true);
    file.read(position3, result3, true);

    Assert.assertArrayEquals(result1.array(), data1);
    Assert.assertArrayEquals(result2.array(), data2);
    Assert.assertArrayEquals(result3.array(), data3);

    file.close();
  }

  @Test
  public void testOpenWriteSeveralChunksThree() throws Exception {
    AsyncFile file = new AsyncFile(buildDirectoryPath, 1, false, executor,
        STORAGE_NAME);
    file.create();

    final var position1 = file.allocateSpace(128 * 1024);
    final var position2 = file.allocateSpace(256 * 1024);
    final var position3 = file.allocateSpace(1024 * 1024);

    Assert.assertEquals(0, position1);
    Assert.assertEquals(128 * 1024, position2);
    Assert.assertEquals(128 * 1024 + 256 * 1024, position3);

    final var data1 = new byte[128 * 1024];
    final var data2 = new byte[256 * 1024];
    final var data3 = new byte[1024 * 1024];

    final var random = new Random();

    random.nextBytes(data1);
    random.nextBytes(data2);
    random.nextBytes(data3);

    final List<RawPairLongObject<ByteBuffer>> buffers = new ArrayList<>();

    buffers.add(new RawPairLongObject<>(position1, ByteBuffer.wrap(data1)));
    buffers.add(new RawPairLongObject<>(position2, ByteBuffer.wrap(data2)));
    buffers.add(new RawPairLongObject<>(position3, ByteBuffer.wrap(data3)));

    final var result = file.write(buffers);
    result.await();
    file.close();
    file.open();

    final var result1 = ByteBuffer.allocate(128 * 1024);
    final var result2 = ByteBuffer.allocate(256 * 1024);
    final var result3 = ByteBuffer.allocate(1024 * 1024);

    file.read(position1, result1, true);
    file.read(position2, result2, true);
    file.read(position3, result3, true);

    Assert.assertArrayEquals(result1.array(), data1);
    Assert.assertArrayEquals(result2.array(), data2);
    Assert.assertArrayEquals(result3.array(), data3);

    file.close();
  }

  @Test
  public void testOpenClose() throws Exception {
    AsyncFile file = new AsyncFile(buildDirectoryPath, 1, false, executor,
        STORAGE_NAME);
    Assert.assertFalse(file.isOpen());

    file.create();
    Assert.assertTrue(file.isOpen());

    file.close();

    Assert.assertFalse(file.isOpen());
    file.open();
    Assert.assertTrue(file.isOpen());
    file.close();
    Assert.assertFalse(file.isOpen());
  }

  @Test
  public void testExistsAndGetName() throws Exception {
    // Verifies exists() returns true after create(), getName() returns the path's
    // file name component, and exists() returns false after delete().
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    Assert.assertFalse(file.exists());

    file.create();
    Assert.assertTrue(file.exists());
    Assert.assertFalse(file.getName().isEmpty());

    file.close();
    Assert.assertTrue(file.exists()); // file still on disk after close
    file.open();
    file.delete();
    Assert.assertFalse(file.exists());
  }

  @Test
  public void testGetFileSizeAndGetUnderlyingFileSize() throws Exception {
    // Verifies that getFileSize() tracks logical allocations and
    // getUnderlyingFileSize() matches the physical bytes written.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    Assert.assertEquals(0, file.getFileSize());

    final var pos = file.allocateSpace(512);
    Assert.assertEquals(512, file.getFileSize());

    final var data = new byte[512];
    new java.util.Random().nextBytes(data);
    file.write(pos, ByteBuffer.wrap(data));
    file.synch();

    // Underlying file size == logical (no partial writes for this allocation)
    Assert.assertEquals(512, file.getUnderlyingFileSize());

    file.close();
  }

  @Test
  public void testShrink() throws Exception {
    // Verifies shrink() truncates the file so that getFileSize() reports 0
    // and allocations after the shrink work from position 0.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    file.allocateSpace(1024);
    Assert.assertEquals(1024, file.getFileSize());

    file.shrink(0);
    Assert.assertEquals(0, file.getFileSize());

    file.close();
  }

  @Test
  public void testShrinkPartial() throws Exception {
    // Scenario: a file holding K full pages (allocated and written, so the
    // physical channel actually carries K pages of data) is partially shrunk
    // to M pages (0 < M < K). The fix to AsyncFile.shrink must:
    //   (a) report the new logical size as M*pageSize via getFileSize(),
    //   (b) actually truncate the underlying file channel to
    //       M*pageSize.
    // Before the fix, shrink unconditionally reset the in-memory size to 0
    // regardless of the target argument, so a subsequent allocateSpace would
    // have returned a position that overlaps the still-physically-present
    // pages 0..(mPages - 1) — silent data corruption.
    final int pageSize = 512;
    final int kPages = 4;
    final int mPages = 2;
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    // Allocate AND write K pages so the underlying file channel physically
    // holds kPages * pageSize bytes. allocateSpace alone
    // only bumps the in-memory size counter — the channel grows on write.
    final var pageContent = new byte[pageSize];
    new Random(42L).nextBytes(pageContent);
    for (int i = 0; i < kPages; i++) {
      final long position = file.allocateSpace(pageSize);
      Assert.assertEquals((long) i * pageSize, position);
      file.write(position, ByteBuffer.wrap(pageContent));
    }
    file.synch();
    Assert.assertEquals(kPages * pageSize, file.getFileSize());
    Assert.assertEquals(
        "physical file size must equal logical size before shrink",
        (long) kPages * pageSize, file.getUnderlyingFileSize());

    file.shrink((long) mPages * pageSize);

    Assert.assertEquals(
        "logical size must equal the partial shrink target",
        (long) mPages * pageSize, file.getFileSize());
    Assert.assertEquals(
        "physical file must be truncated to the target",
        (long) mPages * pageSize, file.getUnderlyingFileSize());

    file.close();
  }

  @Test
  public void testShrinkNoOpWhenTargetGreaterOrEqual() throws Exception {
    // Scenario: shrink() is called with a target >= current logical size.
    // Expected outcome: the file is unchanged — both logical size and the
    // underlying file channel size are preserved. This pins the pre-flight
    // no-op guard added in the same commit; without it, shrink(2048) on a
    // 1024-byte file would silently zero the in-memory counter while
    // extending the channel via fileChannel.truncate, leaving the
    // logical/physical accounting inconsistent (and on the equal-target
    // path, would still zero the in-memory counter even though the file
    // ought to remain untouched).
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    // Allocate AND write so the physical channel actually carries the bytes
    // — the no-op guard must preserve both the in-memory size counter and
    // the on-disk file length.
    final var pageContent = new byte[1024];
    new Random(7L).nextBytes(pageContent);
    final long position = file.allocateSpace(1024);
    file.write(position, ByteBuffer.wrap(pageContent));
    file.synch();
    Assert.assertEquals(1024, file.getFileSize());
    final long underlyingBefore = file.getUnderlyingFileSize();
    Assert.assertEquals(1024, underlyingBefore);

    // Equal target: must be a no-op.
    file.shrink(1024);
    Assert.assertEquals(1024, file.getFileSize());
    Assert.assertEquals(underlyingBefore, file.getUnderlyingFileSize());

    // Larger target: must also be a no-op (shrink is one-way).
    file.shrink(2048);
    Assert.assertEquals(1024, file.getFileSize());
    Assert.assertEquals(underlyingBefore, file.getUnderlyingFileSize());

    file.close();
  }

  @Test
  public void testRenameTo() throws Exception {
    // Verifies renameTo() closes the original file, moves it to the new path,
    // and reopens at the new location so subsequent reads succeed.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    final var pos = file.allocateSpace(128);
    final var data = new byte[128];
    new java.util.Random().nextBytes(data);
    file.write(pos, ByteBuffer.wrap(data));
    file.synch();

    // Rename to a sibling path in the same build directory
    final var newPath = buildDirectoryPath.resolveSibling(
        buildDirectoryPath.getFileName().toString() + "_renamed");
    file.renameTo(newPath);

    Assert.assertEquals(newPath.getFileName().toString(), file.getName());
    Assert.assertTrue(file.isOpen());

    // Data must still be readable at the same offset via the renamed file
    final var result = ByteBuffer.allocate(128);
    file.read(pos, result, true);
    Assert.assertArrayEquals(data, result.array());

    file.close();
    // Clean up renamed file
    com.jetbrains.youtrackdb.internal.common.io.FileUtils.deleteRecursively(newPath.toFile());
  }

  @Test
  public void testReplaceContentWith() throws Exception {
    // Verifies replaceContentWith() replaces the file's data with the contents
    // of a second file, so a subsequent read returns the new data.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    final var pos = file.allocateSpace(256);
    final var oldData = new byte[256];
    new java.util.Random().nextBytes(oldData);
    file.write(pos, ByteBuffer.wrap(oldData));
    file.synch();
    file.close();

    // Create a second file with different content of the same size
    final var sourcePath = buildDirectoryPath.resolveSibling(
        buildDirectoryPath.getFileName().toString() + "_source");
    final AsyncFile source = new AsyncFile(
        sourcePath, 1, false, executor, STORAGE_NAME);
    source.create();
    final var posSource = source.allocateSpace(256);
    final var newData = new byte[256];
    new java.util.Random().nextBytes(newData);
    source.write(posSource, ByteBuffer.wrap(newData));
    source.synch();
    source.close();

    // Re-open the target file and replace its content
    file.open();
    file.replaceContentWith(sourcePath);

    final var result = ByteBuffer.allocate(256);
    file.read(posSource, result, true);
    Assert.assertArrayEquals(newData, result.array());

    file.close();
    com.jetbrains.youtrackdb.internal.common.io.FileUtils.deleteRecursively(sourcePath.toFile());
  }

  @Test
  public void testReadDoesNotThrowOnEof() throws Exception {
    // Verifies that read() with throwOnEof=false stops silently at EOF rather than
    // propagating an EOFException, AND that the bytes successfully read before EOF
    // match what was written. Without the post-read content check, this test could
    // not distinguish "EOF handled silently" from "junk data returned" — a
    // regression that turned the EOF branch into a hard failure but left the
    // assertion intact would still pass otherwise.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    // Allocate and write 128 bytes, but try to read 256: should not throw.
    final var pos = file.allocateSpace(128);
    final var data = new byte[128];
    new java.util.Random().nextBytes(data);
    file.write(pos, ByteBuffer.wrap(data));

    // Extend the logical size so checkPosition passes for a 256-byte read
    file.allocateSpace(128);
    final var result = ByteBuffer.allocate(256).order(ByteOrder.nativeOrder());
    // Should complete without EOFException
    file.read(pos, result, false);

    // Verify the first 128 bytes of the result match the data we wrote — this is
    // the assertion that distinguishes a silent-EOF success from a silent-EOF that
    // also corrupted the buffer somehow.
    final var first128 = new byte[128];
    result.position(0);
    result.get(first128);
    Assert.assertArrayEquals(
        "First 128 bytes read back must match what was written", data, first128);

    file.close();
  }

  /**
   * Pins the throwOnEof=true branch of {@link AsyncFile#read(long, ByteBuffer, boolean)}.
   * The complementary {@code testReadDoesNotThrowOnEof} only covers the silent-EOF path;
   * removing the {@code throw new EOFException(...)} statement from the production read
   * loop would not fail any pre-existing test.
   *
   * <p>This test allocates 128 bytes, writes them, extends the logical file by another
   * 128 bytes (so {@code checkPosition} passes for a 256-byte read), then asks for 256
   * bytes with {@code throwOnEof=true}: the read must throw {@link
   * java.io.EOFException} because the second half is past the end of the file's actual
   * content (the channel's read() returns -1 once it crosses the OS-level file end).
   */
  @Test
  public void testReadThrowsOnEofWhenRequested() throws Exception {
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    final var pos = file.allocateSpace(128);
    final var data = new byte[128];
    new java.util.Random().nextBytes(data);
    file.write(pos, ByteBuffer.wrap(data));

    // Extend the logical size so checkPosition passes for a 256-byte read.
    file.allocateSpace(128);
    final var result = ByteBuffer.allocate(256).order(ByteOrder.nativeOrder());

    try {
      file.read(pos, result, /* throwOnEof= */ true);
      Assert.fail("Expected EOFException when reading past end with throwOnEof=true");
    } catch (java.io.EOFException expected) {
      // Pin the message format — production builds the message from the file path so
      // diagnostic logs identify the file. A regression that swallowed the file path
      // would still throw EOFException but with a less useful message.
      Assert.assertNotNull("EOFException must carry a non-null message", expected.getMessage());
      Assert.assertTrue(
          "EOFException message must mention the end of file",
          expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("end of file"));
    } finally {
      file.close();
    }
  }

  @Test
  public void testWriteToClosedFileThrowsStorageException() throws Exception {
    // Verifies that write() on a closed AsyncFile throws StorageException (via
    // checkForClose). The message-content assertion narrows the failure mode so that
    // a StorageException raised for an unrelated reason (e.g. an NPE wrapped at a
    // different site) would not satisfy the test.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    final var pos = file.allocateSpace(128);
    file.close();

    try {
      file.write(pos, ByteBuffer.allocate(128));
      Assert.fail("Expected StorageException for write on closed file");
    } catch (com.jetbrains.youtrackdb.internal.core.exception.StorageException e) {
      Assert.assertNotNull("StorageException must carry a message", e.getMessage());
      Assert.assertTrue(
          "Message must explicitly indicate the file is closed: " + e.getMessage(),
          e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("is closed"));
    }
  }

  @Test
  public void testReadToClosedFileThrowsStorageException() throws Exception {
    // Verifies that read() on a closed AsyncFile throws StorageException (via
    // checkForClose). The message-content assertion narrows the failure mode the
    // same way as testWriteToClosedFileThrowsStorageException.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    final var pos = file.allocateSpace(128);
    final var data = new byte[128];
    file.write(pos, ByteBuffer.wrap(data));
    file.close();

    try {
      file.read(pos, ByteBuffer.allocate(128), true);
      Assert.fail("Expected StorageException for read on closed file");
    } catch (com.jetbrains.youtrackdb.internal.core.exception.StorageException e) {
      Assert.assertNotNull("StorageException must carry a message", e.getMessage());
      Assert.assertTrue(
          "Message must explicitly indicate the file is closed: " + e.getMessage(),
          e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("is closed"));
    }
  }

  @Test
  public void testWriteOutOfBoundsThrowsStorageException() throws Exception {
    // Verifies that write() at an offset beyond the allocated size throws
    // StorageException (via checkPosition). The message-content assertion ensures the
    // StorageException is the position-validation exception rather than an unrelated
    // failure mode that also happens to wrap as StorageException.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    // No space allocated; offset 0 is already out of bounds.
    try {
      file.write(0, ByteBuffer.allocate(128));
      Assert.fail("Expected StorageException for out-of-bounds write");
    } catch (com.jetbrains.youtrackdb.internal.core.exception.StorageException e) {
      Assert.assertNotNull("StorageException must carry a message", e.getMessage());
      Assert.assertTrue(
          "Message must mention the requested position: " + e.getMessage(),
          e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("position"));
    } finally {
      file.close();
    }
  }

  @Test
  public void testCreateAlreadyOpenedThrowsStorageException() throws Exception {
    // Verifies that calling create() on an already-open AsyncFile throws
    // StorageException — not some other StorageException that happens to be triggered
    // by the underlying filesystem state. The message-content assertion narrows the
    // failure mode.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    try {
      file.create();
      Assert.fail("Expected StorageException for double create");
    } catch (com.jetbrains.youtrackdb.internal.core.exception.StorageException e) {
      Assert.assertNotNull("StorageException must carry a message", e.getMessage());
      Assert.assertTrue(
          "Message must indicate the file is already opened: " + e.getMessage(),
          e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("already opened"));
    } finally {
      file.close();
    }
  }

  @Test
  public void testSynchOnCleanFileIsNoOp() throws Exception {
    // Verifies that synch() can be called on a file with no dirty pages without error.
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    // No writes — dirtyCounter is 0; synch should be a no-op
    file.synch();
    file.close();
  }

  @Test
  public void testAsyncWriteListAndAwait() throws Exception {
    // Verifies the async write(List<RawPairLongObject<ByteBuffer>>) path completes
    // without error and the data is readable afterwards (covers WriteHandler.completed).
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();

    final var pos1 = file.allocateSpace(64);
    final var pos2 = file.allocateSpace(64);
    final var data1 = new byte[64];
    final var data2 = new byte[64];
    new java.util.Random().nextBytes(data1);
    new java.util.Random().nextBytes(data2);

    final List<RawPairLongObject<ByteBuffer>> buffers = new ArrayList<>();
    buffers.add(new RawPairLongObject<>(pos1, ByteBuffer.wrap(data1)));
    buffers.add(new RawPairLongObject<>(pos2, ByteBuffer.wrap(data2)));

    final var ioResult = file.write(buffers);
    ioResult.await();

    final var r1 = ByteBuffer.allocate(64);
    final var r2 = ByteBuffer.allocate(64);
    file.read(pos1, r1, true);
    file.read(pos2, r2, true);
    Assert.assertArrayEquals(data1, r1.array());
    Assert.assertArrayEquals(data2, r2.array());

    file.close();
  }

  @Test
  public void testDeleteWithLoggingEnabledLogsAndDeletesFile() throws Exception {
    // Verifies that creating an AsyncFile with logFileDeletion=true and then deleting it
    // successfully removes the file from disk (covers the logFileDeletion=true branch in delete()).
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, true, executor, STORAGE_NAME);
    file.create();
    Assert.assertTrue(file.exists());

    // delete() with logFileDeletion=true logs "File ... has been deleted." and removes the file
    file.delete();
    Assert.assertFalse(file.exists());
  }

  @Test
  public void testCheckPositionWithNegativeOffsetThrowsStorageException() throws Exception {
    // Verifies that write() at a negative offset triggers checkPosition()'s offset<0 guard
    // and throws StorageException, covering the negative-offset branch of checkPosition().
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    // Allocate some space so the file is non-empty; negative offsets should still be rejected.
    file.allocateSpace(128);
    try {
      file.write(-1, ByteBuffer.allocate(1));
      Assert.fail("Expected StorageException for negative offset write");
    } catch (StorageException e) {
      // The checkPosition() guard rejects offset < 0 with the same "outside of allocated
      // file position" message used for offset >= fileSize. The message-content assertion
      // narrows the failure mode so an unrelated StorageException would not satisfy it.
      Assert.assertNotNull("StorageException must carry a message", e.getMessage());
      Assert.assertTrue(
          "Message must mention the requested position: " + e.getMessage(),
          e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("position"));
    } finally {
      file.close();
    }
  }

  /**
   * A dirty non-durable file closes without forcing, remains readable, and closes its channel.
   */
  @Test
  public void testCloseSkipsForceWhenFsyncIsDisabled() throws Exception {
    final var data = new byte[] {1, 2, 3, 4};
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    final var channel = installDelegatingChannelSpy(file);
    file.allocateSpace(data.length);
    file.write(0, ByteBuffer.wrap(data));

    file.close();

    Assert.assertEquals(
        "disabled fsync must suppress every force invocation",
        0,
        countInvocations(channel, "force"));
    verify(channel).close();
    Assert.assertFalse(file.isOpen());

    final var reopened =
        new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    reopened.open();
    final var result = ByteBuffer.allocate(data.length);
    reopened.read(0, result, true);
    Assert.assertArrayEquals(data, result.array());
    reopened.close();
  }

  /**
   * The explicit durable mode forces a dirty file before closing its channel.
   */
  @Test
  public void testCloseForcesWhenFsyncIsEnabled() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var channel = installDelegatingChannelSpy(file);
    file.allocateSpace(1);
    file.write(0, ByteBuffer.wrap(new byte[] {1}));

    file.close();

    verify(channel).force(true);
    verify(channel).close();
  }

  /**
   * The legacy five-argument constructor keeps durable forcing enabled.
   */
  @Test
  public void testLegacyConstructorDefaultsToFsyncEnabled() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    final var channel = installDelegatingChannelSpy(file);
    file.allocateSpace(1);
    file.write(0, ByteBuffer.wrap(new byte[] {1}));

    file.close();

    verify(channel).force(true);
  }

  /** An open that cannot read the file size closes its new channel and permits a clean retry. */
  @Test
  public void failedOpenClosesChannelAndAllowsRetry() throws Exception {
    Files.createFile(buildDirectoryPath);
    final var realChannel = AsynchronousFileChannel.open(buildDirectoryPath,
        Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), executor);
    final var channel = mock(AsynchronousFileChannel.class, delegatesTo(realChannel));
    final var sizeFailure = new java.io.IOException("injected size failure");
    org.mockito.Mockito.doThrow(sizeFailure).when(channel).size();
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    try (MockedStatic<AsynchronousFileChannel> opens =
        mockStatic(AsynchronousFileChannel.class, CALLS_REAL_METHODS)) {
      opens.when(() -> AsynchronousFileChannel.open(buildDirectoryPath,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), executor))
          .thenReturn(channel);
      final var failure = Assert.assertThrows(StorageException.class, file::open);
      Assert.assertSame(sizeFailure, failure.getCause());
      verify(channel).close();
      Assert.assertFalse("failed open must not retain its channel", file.isOpen());
    } finally {
      realChannel.close();
    }
    file.open();
    Assert.assertTrue("another open can initialize the file", file.isOpen());
    file.close();
  }

  /** A failed cleanup preserves both the original open error and the close error. */
  @Test
  public void failedOpenAndClosePreservesOriginalFailureWithSuppressedClose() throws Exception {
    Files.createFile(buildDirectoryPath);
    final var realChannel = AsynchronousFileChannel.open(buildDirectoryPath,
        Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), executor);
    final var channel = mock(AsynchronousFileChannel.class, delegatesTo(realChannel));
    final var sizeFailure = new java.io.IOException("injected size failure");
    final var closeFailure = new java.io.IOException("injected close failure");
    final var closeAttempts = new AtomicInteger();
    org.mockito.Mockito.doThrow(sizeFailure).when(channel).size();
    doAnswer(invocation -> {
      if (closeAttempts.incrementAndGet() == 1) {
        throw closeFailure;
      }
      realChannel.close();
      return null;
    }).when(channel).close();
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    try (MockedStatic<AsynchronousFileChannel> opens =
        mockStatic(AsynchronousFileChannel.class, CALLS_REAL_METHODS)) {
      opens.when(() -> AsynchronousFileChannel.open(buildDirectoryPath,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), executor))
          .thenReturn(channel);
      final var failure = Assert.assertThrows(StorageException.class, file::open);
      Assert.assertSame("the size error remains primary", sizeFailure, failure.getCause());
      Assert.assertArrayEquals(new Throwable[] {closeFailure},
          sizeFailure.getSuppressed());
      Assert.assertTrue("failed close retains the handle for cleanup", file.isOpen());
    } finally {
      file.closeAfterFailedCreate();
      realChannel.close();
    }
    Assert.assertFalse(file.isOpen());
  }

  @Test
  public void physicalShrinkDefersOneForceUntilSynchronization() throws Exception {
    assertTruncationForce(false, true, false);
  }

  @Test
  public void incompletePageTrimOnOpenDefersOneForceUntilSynchronization() throws Exception {
    assertTruncationForce(true, true, false);
  }

  @Test
  public void failedShrinkPropagatesErrorWithoutAddingPendingForce() throws Exception {
    assertTruncationForce(false, true, true);
  }

  @Test
  public void failedTrimOnOpenPropagatesErrorWithoutAddingPendingForce() throws Exception {
    assertTruncationForce(true, true, true);
  }

  @Test
  public void shrinkAddsNoForceWithTruncationTrackingDisabled() throws Exception {
    assertTruncationForce(false, false, false);
  }

  @Test
  public void trimOnOpenAddsNoForceWithTruncationTrackingDisabled() throws Exception {
    assertTruncationForce(true, false, false);
  }

  private void assertTruncationForce(boolean trimOnOpen, boolean trackTruncations,
      boolean failTruncate) throws Exception {
    final int pageSize = 512;
    final int initialSize = trimOnOpen ? pageSize + 1 : 2 * pageSize;
    // Seed the file outside AsyncFile so truncation is its only change.
    Files.write(buildDirectoryPath, new byte[initialSize]);

    final var file = new AsyncFile(buildDirectoryPath, pageSize, false, executor, STORAGE_NAME,
        true, () -> {
        }, false, trackTruncations);
    final var options = Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE);
    try (var realChannel = AsynchronousFileChannel.open(buildDirectoryPath, options, executor)) {
      final var channel = mock(AsynchronousFileChannel.class, delegatesTo(realChannel));
      final var truncateFailure = new IOException("injected truncate failure");
      if (failTruncate) {
        doThrow(truncateFailure).when(channel).truncate(pageSize);
      }

      // Install the probe at channel open so it sees the truncate inside initSize.
      try (var opens = mockStatic(AsynchronousFileChannel.class, CALLS_REAL_METHODS)) {
        opens.when(() -> AsynchronousFileChannel.open(buildDirectoryPath, options, executor))
            .thenReturn(channel);
        if (!trimOnOpen) {
          file.open();
        }
        Assert.assertFalse("the fixture must start without a pending force",
            file.needsSynchronizationOnClose());

        if (failTruncate) {
          if (trimOnOpen) {
            final var failure = Assert.assertThrows(StorageException.class, file::open);
            Assert.assertSame(truncateFailure, failure.getCause());
          } else {
            Assert.assertSame(truncateFailure,
                Assert.assertThrows(IOException.class, () -> file.shrink(pageSize)));
          }
        } else if (trimOnOpen) {
          file.open();
        } else {
          file.shrink(pageSize);
        }

        verify(channel).truncate(pageSize);
        Assert.assertEquals(failTruncate ? initialSize : pageSize, Files.size(buildDirectoryPath));
        Assert.assertEquals("truncation must not force the file", 0,
            countInvocations(channel, "force"));
        final boolean expectForce = trackTruncations && !failTruncate;
        Assert.assertEquals("only successful tracked truncations leave a pending force",
            expectForce, file.needsSynchronizationOnClose());
        if (!failTruncate) {
          file.synch();
          Assert.assertEquals("synchronization must force only a tracked truncation",
              expectForce ? 1 : 0, countInvocations(channel, "force"));
          Assert.assertFalse(file.needsSynchronizationOnClose());
        }
      } finally {
        file.closeWithoutSynchronization();
      }
    }
  }

  /** A failed force reaches the caller and leaves the dirty file pending for another force. */
  @Test
  public void failedForceRetainsPendingSynchronizationUntilRetrySucceeds() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var channel = installDelegatingChannelSpy(file);
    file.allocateSpace(1);
    file.write(0, ByteBuffer.wrap(new byte[] {1}));
    final var forces = new AtomicInteger();
    doAnswer(invocation -> {
      if (forces.incrementAndGet() == 1) {
        throw new java.io.IOException("injected force failure");
      }
      return null;
    }).when(channel).force(true);

    try {
      Assert.assertThrows(StorageException.class, file::synch);
      Assert.assertTrue(file.isOpen());
      file.synch();
      Assert.assertEquals("retry must force the same dirty file", 2, forces.get());
    } finally {
      file.close();
    }
  }

  /** A failed eviction force closes the channel and keeps the dirty marker through reopen. */
  @Test
  public void failedEvictionForceIsRetriedAfterReopen() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    file.allocateSpace(1);
    file.write(0, ByteBuffer.wrap(new byte[] {1}));
    final var firstChannel = installDelegatingChannelSpy(file);
    org.mockito.Mockito.doThrow(new java.io.IOException("first force failed"))
        .when(firstChannel).force(true);

    file.closeForEviction();
    final var order = org.mockito.Mockito.inOrder(firstChannel);
    order.verify(firstChannel).force(true);
    order.verify(firstChannel).close();
    Assert.assertFalse(file.isOpen());

    file.open();
    final var reopenedChannel = installDelegatingChannelSpy(file);
    final var attempts = new AtomicInteger();
    doAnswer(invocation -> {
      if (attempts.incrementAndGet() == 1) {
        throw new java.io.IOException("retry failed");
      }
      return null;
    }).when(reopenedChannel).force(true);
    try {
      Assert.assertThrows(StorageException.class, file::synch);
      file.synch();
      Assert.assertEquals("dirty marker survives close and the failed retry", 2, attempts.get());
      file.synch();
      Assert.assertEquals("success clears the dirty marker", 2, attempts.get());
    } finally {
      file.close();
    }
  }

  /** A first physical close failure is retried without another force attempt. */
  @Test
  public void evictionRetriesFailedChannelCloseOnce() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var calls = new AtomicInteger();
    final var firstFailure = new java.io.IOException("transient close failure");
    doAnswer(invocation -> {
      if (calls.incrementAndGet() == 1) {
        throw firstFailure;
      }
      realChannel.close();
      return null;
    }).when(channel).close();
    final var logger = Logger.getLogger(AsyncFile.class.getName());
    final var causes = new ArrayList<Throwable>();
    final var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        if (record.getThrown() != null) {
          causes.add(record.getThrown());
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    logger.addHandler(handler);
    try (var logs = LogRecordCollector.attachTo(AsyncFile.class)) {
      file.closeForEviction();
      Assert.assertTrue("the warning names the file even if the retry succeeds",
          logs.warnedWithAll("Failed to close file", buildDirectoryPath.toString(), "Retrying"));
      Assert.assertTrue("the warning keeps the first close error as its cause",
          causes.contains(firstFailure));
    } finally {
      logger.removeHandler(handler);
    }
    Assert.assertEquals(2, calls.get());
    Assert.assertFalse(file.isOpen());
  }

  @Test
  public void replayDeleteReturnsUnlinkRefusalAfterClosingAndCanRetry() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    Files.createDirectory(buildDirectoryPath);
    final var child = Files.createFile(buildDirectoryPath.resolve("retained"));
    final var channel = mock(AsynchronousFileChannel.class);
    setChannel(file, channel);

    Assert.assertTrue(file.deleteForReplay() instanceof java.nio.file.DirectoryNotEmptyException);
    verify(channel).close();
    Assert.assertFalse(file.isOpen());
    Assert.assertTrue(Files.exists(child));
    Files.delete(child);
    Assert.assertNull(file.deleteForReplay());
    Assert.assertFalse(Files.exists(buildDirectoryPath));
    Assert.assertNull(file.deleteForReplay());
  }

  @Test
  public void replayDeletePropagatesCloseFailureWithoutUnlinking() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var failure = new java.nio.file.NoSuchFileException(buildDirectoryPath.toString());
    org.mockito.Mockito.doThrow(failure).when(channel).close();
    try {
      Assert.assertSame(failure,
          Assert.assertThrows(java.io.IOException.class, file::deleteForReplay));
      Assert.assertTrue(file.isOpen());
      Assert.assertTrue(Files.exists(buildDirectoryPath));
    } finally {
      setChannel(file, realChannel);
      file.close();
    }
  }

  /** Both physical close failures leave the entry owned and report the first cause. */
  @Test
  public void evictionReportsTwoChannelCloseFailures() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var first = new java.io.IOException("first close failure");
    final var second = new java.io.IOException("second close failure");
    org.mockito.Mockito.doThrow(first, second).when(channel).close();
    try {
      final var failure = Assert.assertThrows(StorageException.class, file::closeForEviction);
      Assert.assertSame(first, failure.getCause());
      Assert.assertArrayEquals(new Throwable[] {second}, first.getSuppressed());
      Assert.assertTrue(file.isOpen());
    } finally {
      realChannel.close();
    }
  }

  /** Both failed cleanup closes preserve the first error and leave the channel available. */
  @Test
  public void failedCreationCleanupRetriesOnceAndSuppressesSecondCloseFailure() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var first = new java.io.IOException("first cleanup close failed");
    final var second = new java.io.IOException("second cleanup close failed");
    org.mockito.Mockito.doThrow(first, second).when(channel).close();

    try {
      final var failure = Assert.assertThrows(java.io.IOException.class,
          file::closeAfterFailedCreate);
      Assert.assertSame(first, failure);
      Assert.assertArrayEquals(new Throwable[] {second}, failure.getSuppressed());
      Assert.assertEquals(2, countInvocations(channel, "close"));
      Assert.assertEquals("cleanup must not force the channel", 0,
          countInvocations(channel, "force"));
      Assert.assertTrue("both failed closes retain the channel reference", file.isOpen());
    } finally {
      realChannel.close();
    }
  }

  /** A successful second cleanup close clears the channel but still reports the first error. */
  @Test
  public void failedCreationCleanupSecondCloseSucceedsAndReportsFirstFailure() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var first = new java.io.IOException("first cleanup close failed");
    final var calls = new AtomicInteger();
    doAnswer(invocation -> {
      if (calls.incrementAndGet() == 1) {
        throw first;
      }
      realChannel.close();
      return null;
    }).when(channel).close();

    try {
      final var failure = Assert.assertThrows(java.io.IOException.class,
          file::closeAfterFailedCreate);
      Assert.assertSame(first, failure);
      Assert.assertEquals(0, failure.getSuppressed().length);
      Assert.assertEquals(2, calls.get());
      Assert.assertEquals("cleanup must not force the channel", 0,
          countInvocations(channel, "force"));
      Assert.assertFalse("successful retry must clear the channel reference", file.isOpen());
    } finally {
      realChannel.close();
    }
  }

  /** An unchecked retry failure is suppressed under the first cleanup IOException. */
  @Test
  public void failedCreationCleanupSuppressesUncheckedRetryFailure() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var first = new java.io.IOException("first cleanup close failed");
    final var second = new IllegalStateException("retry cleanup close failed");
    org.mockito.Mockito.doThrow(first, second).when(channel).close();

    try {
      final var failure = Assert.assertThrows(java.io.IOException.class,
          file::closeAfterFailedCreate);
      Assert.assertSame(first, failure);
      Assert.assertArrayEquals(new Throwable[] {second}, failure.getSuppressed());
      Assert.assertEquals(2, countInvocations(channel, "close"));
      Assert.assertEquals(0, countInvocations(channel, "force"));
      Assert.assertTrue(file.isOpen());
    } finally {
      realChannel.close();
    }
  }

  /** An unchecked first close failure is reported after a successful retry clears the handle. */
  @Test
  public void failedCreationCleanupRetriesUncheckedFailureAndReportsIt() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var first = new IllegalStateException("first cleanup close failed");
    final var calls = new AtomicInteger();
    doAnswer(invocation -> {
      if (calls.incrementAndGet() == 1) {
        throw first;
      }
      realChannel.close();
      return null;
    }).when(channel).close();

    try {
      final var failure = Assert.assertThrows(IllegalStateException.class,
          file::closeAfterFailedCreate);
      Assert.assertSame(first, failure);
      Assert.assertEquals(0, failure.getSuppressed().length);
      Assert.assertEquals(2, calls.get());
      Assert.assertEquals(0, countInvocations(channel, "force"));
      Assert.assertFalse("successful retry must clear the channel reference", file.isOpen());
    } finally {
      realChannel.close();
    }
  }

  /** A retry that throws the same exception instance keeps that instance primary. */
  @Test
  public void failedCreationCleanupDoesNotSuppressFirstFailureOnItself() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var first = new java.io.IOException("both cleanup closes failed");
    org.mockito.Mockito.doThrow(first, first).when(channel).close();

    try {
      final var failure = Assert.assertThrows(java.io.IOException.class,
          file::closeAfterFailedCreate);
      Assert.assertSame(first, failure);
      Assert.assertEquals(0, failure.getSuppressed().length);
      Assert.assertEquals(2, countInvocations(channel, "close"));
      Assert.assertEquals(0, countInvocations(channel, "force"));
      Assert.assertTrue(file.isOpen());
    } finally {
      realChannel.close();
    }
  }

  /** An Error from the first close stays primary when the retry fails with IOException. */
  @Test
  public void failedCreationCleanupRetriesErrorAndSuppressesCheckedRetryFailure() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var realChannel = getChannel(file);
    final var channel = installDelegatingChannelSpy(file);
    final var first = new AssertionError("first cleanup close failed");
    final var second = new java.io.IOException("retry cleanup close failed");
    org.mockito.Mockito.doThrow(first, second).when(channel).close();

    try {
      final var failure = Assert.assertThrows(AssertionError.class,
          file::closeAfterFailedCreate);
      Assert.assertSame(first, failure);
      Assert.assertArrayEquals(new Throwable[] {second}, failure.getSuppressed());
      Assert.assertEquals(2, countInvocations(channel, "close"));
      Assert.assertEquals(0, countInvocations(channel, "force"));
      Assert.assertTrue(file.isOpen());
    } finally {
      realChannel.close();
    }
  }

  /** A failed close reports the force error without losing ownership of the open channel. */
  @Test
  public void failedCloseLeavesChannelOpenForSynchronizationRetry() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, true);
    file.create();
    final var channel = installDelegatingChannelSpy(file);
    file.allocateSpace(1);
    file.write(0, ByteBuffer.wrap(new byte[] {1}));
    final var forces = new AtomicInteger();
    doAnswer(invocation -> {
      if (forces.incrementAndGet() == 1) {
        throw new java.io.IOException("injected force failure");
      }
      return null;
    }).when(channel).force(true);

    try {
      Assert.assertThrows(StorageException.class, file::close);
      Assert.assertTrue("failed close keeps its channel", file.isOpen());
      file.close();
      Assert.assertEquals(2, forces.get());
      verify(channel).close();
    } finally {
      if (file.isOpen()) {
        file.close();
      }
    }
  }

  /**
   * Closing without fsync still waits for an asynchronous write completion callback.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  @Test
  public void testCloseWithoutFsyncDrainsInFlightWrite() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    final var realChannel = getChannel(file);
    realChannel.close();

    final var channel = mock(AsynchronousFileChannel.class);
    final var handler = new AtomicReference<CompletionHandler<Integer, Object>>();
    final var attachment = new AtomicReference<Object>();
    final var writtenBuffer = new AtomicReference<ByteBuffer>();
    doAnswer(
        invocation -> {
          writtenBuffer.set(invocation.getArgument(0));
          attachment.set(invocation.getArgument(2));
          handler.set(invocation.getArgument(3));
          return null;
        })
        .when(channel)
        .write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);

    file.allocateSpace(1);
    file.write(
        List.of(new RawPairLongObject<>(0L, ByteBuffer.wrap(new byte[] {42}))));
    final var closeStarted = new CountDownLatch(1);
    final var closingThread = new AtomicReference<Thread>();
    final var closeFuture =
        executor.submit(
            () -> {
              closingThread.set(Thread.currentThread());
              closeStarted.countDown();
              file.close();
            });
    Assert.assertTrue("close task must start", closeStarted.await(5, TimeUnit.SECONDS));
    awaitSemaphoreWait(closingThread.get());
    Assert.assertFalse("close must remain blocked before the write callback", closeFuture.isDone());

    writtenBuffer.get().position(writtenBuffer.get().limit());
    handler.get().completed(1, attachment.get());

    closeFuture.get(5, TimeUnit.SECONDS);
    verify(channel).close();
    Assert.assertFalse(file.isOpen());
  }

  /** A checked callback failure is wrapped in a storage exception. */
  @Test
  public void testAwaitWrapsCheckedCallbackFailure() throws Exception {
    final var failure = new java.io.IOException("injected callback failure");

    final var thrown = awaitCallbackFailure(failure);

    Assert.assertEquals(StorageException.class, thrown.getClass());
    Assert.assertSame(failure, thrown.getCause());
  }

  /** A runtime callback failure is wrapped instead of being rethrown directly. */
  @Test
  public void testAwaitWrapsRuntimeCallbackFailure() throws Exception {
    final var failure = new IllegalStateException("injected callback failure");

    final var thrown = awaitCallbackFailure(failure);

    Assert.assertEquals(StorageException.class, thrown.getClass());
    Assert.assertSame(failure, thrown.getCause());
  }

  /** An error callback failure is wrapped instead of being rethrown directly. */
  @Test
  public void testAwaitWrapsErrorCallbackFailure() throws Exception {
    final var failure = new AssertionError("injected callback failure");

    final var thrown = awaitCallbackFailure(failure);

    Assert.assertEquals(StorageException.class, thrown.getClass());
    Assert.assertSame(failure, thrown.getCause());
  }

  /** A high-level callback failure keeps its original identity through exception wrapping. */
  @Test
  public void testAwaitPreservesHighLevelCallbackFailure() throws Exception {
    final var failure =
        new RecordNotFoundException(STORAGE_NAME, new RecordId(7, 42));

    final var thrown = awaitCallbackFailure(failure);

    Assert.assertSame(failure, thrown);
  }

  /** Partial submission returns an awaitable result which drains every issued write. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  @Test
  public void testPartialSubmissionWaitsForIssuedWrite() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    getChannel(file).close();

    final var channel = mock(AsynchronousFileChannel.class);
    final var handler = new AtomicReference<CompletionHandler<Integer, Object>>();
    final var attachment = new AtomicReference<Object>();
    final var writtenBuffer = new AtomicReference<ByteBuffer>();
    final var submissions = new AtomicInteger();
    final var submissionFailure =
        new StorageException(STORAGE_NAME, "injected submission failure");
    doAnswer(
        invocation -> {
          if (submissions.getAndIncrement() == 1) {
            throw submissionFailure;
          }
          writtenBuffer.set(invocation.getArgument(0));
          attachment.set(invocation.getArgument(2));
          handler.set(invocation.getArgument(3));
          return null;
        })
        .when(channel)
        .write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);

    file.allocateSpace(2);
    final var result =
        file.write(
            List.of(
                new RawPairLongObject<>(0L, ByteBuffer.wrap(new byte[] {1})),
                new RawPairLongObject<>(1L, ByteBuffer.wrap(new byte[] {2}))));
    final var awaitStarted = new CountDownLatch(1);
    final var awaitingThread = new AtomicReference<Thread>();
    final var awaitFuture =
        executor.submit(
            () -> {
              awaitingThread.set(Thread.currentThread());
              awaitStarted.countDown();
              result.await();
            });

    try {
      try {
        Assert.assertTrue("await task must start", awaitStarted.await(5, TimeUnit.SECONDS));
        awaitCountDownLatchWait(awaitingThread.get());
        Assert.assertFalse(
            "await must retain the first buffer until completion", awaitFuture.isDone());
      } finally {
        writtenBuffer.get().position(writtenBuffer.get().limit());
        handler.get().completed(1, attachment.get());
      }

      try {
        awaitFuture.get(5, TimeUnit.SECONDS);
        Assert.fail("the partial submission failure must be reported after draining");
      } catch (final java.util.concurrent.ExecutionException expected) {
        Assert.assertEquals(StorageException.class, expected.getCause().getClass());
        Assert.assertSame(submissionFailure, expected.getCause().getCause());
      }
    } finally {
      file.close();
    }
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private Throwable awaitCallbackFailure(final Throwable failure) throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    getChannel(file).close();

    final var channel = mock(AsynchronousFileChannel.class);
    final var handler = new AtomicReference<CompletionHandler<Integer, Object>>();
    final var attachment = new AtomicReference<Object>();
    doAnswer(
        invocation -> {
          attachment.set(invocation.getArgument(2));
          handler.set(invocation.getArgument(3));
          return null;
        })
        .when(channel)
        .write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);

    file.allocateSpace(1);
    final var result =
        file.write(List.of(new RawPairLongObject<>(0L, ByteBuffer.wrap(new byte[] {1}))));
    handler.get().failed(failure, attachment.get());

    try {
      try {
        result.await();
      } catch (final Throwable thrown) {
        return thrown;
      }
      Assert.fail("the callback failure must be reported");
      return null;
    } finally {
      file.close();
    }
  }

  private static void awaitCountDownLatchWait(Thread thread) {
    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      final var waitingInLatch =
          java.util.Arrays.stream(thread.getStackTrace())
              .anyMatch(
                  frame -> frame.getClassName().equals("java.util.concurrent.CountDownLatch")
                      && frame.getMethodName().equals("await"));
      if (thread.getState() == Thread.State.WAITING && waitingInLatch) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
    Assert.fail("await thread did not block in CountDownLatch.await");
  }

  /**
   * A metrics error on a partial write must leave its continuation and buffer owned until
   * completion.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  @Test
  public void testPartialWriteMetricsFailureDoesNotSettleBeforeContinuation() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    getChannel(file).close();
    final var channel = mock(AsynchronousFileChannel.class);
    final var handler = new AtomicReference<CompletionHandler<Integer, Object>>();
    final var attachment = new AtomicReference<Object>();
    final var buffer = new AtomicReference<ByteBuffer>();
    final var submissions = new AtomicInteger();
    doAnswer(invocation -> {
      submissions.incrementAndGet();
      buffer.set(invocation.getArgument(0));
      attachment.set(invocation.getArgument(2));
      handler.set(invocation.getArgument(3));
      return null;
    }).when(channel).write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);
    final var meter = mock(TimeRate.class);
    org.mockito.Mockito.doThrow(new AssertionError("injected metrics failure"))
        .when(meter).record(anyLong());
    final var meterField = AsyncFile.class.getDeclaredField("diskWriteMeter");
    meterField.setAccessible(true);
    meterField.set(file, meter);

    file.allocateSpace(2);
    final var result = file.write(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(2))));
    final var awaitStarted = new CountDownLatch(1);
    final var awaitingThread = new AtomicReference<Thread>();
    final var awaitFuture = executor.submit(() -> {
      awaitingThread.set(Thread.currentThread());
      awaitStarted.countDown();
      result.await();
    });
    try {
      Assert.assertTrue("await task must start", awaitStarted.await(5, TimeUnit.SECONDS));
      awaitCountDownLatchWait(awaitingThread.get());
      buffer.get().position(1);
      handler.get().completed(1, attachment.get());
      Assert.assertEquals("metrics failure must not stop the continuation", 2, submissions.get());
      final var semaphoreField = AsyncFile.class.getDeclaredField("syncSemaphore");
      semaphoreField.setAccessible(true);
      final var semaphore = (Semaphore) semaphoreField.get(file);
      Assert.assertEquals("the continued write still owns its slot", Integer.MAX_VALUE - 1,
          semaphore.availablePermits());
      Assert.assertFalse("await must retain the buffer until continuation completes",
          awaitFuture.isDone());
      buffer.get().position(2);
      handler.get().completed(1, attachment.get());
      awaitFuture.get(5, TimeUnit.SECONDS);
      Assert.assertEquals(Integer.MAX_VALUE, semaphore.availablePermits());
    } finally {
      // Release the slot on an assertion failure so close cannot hang on the mock channel.
      handler.get().failed(new AssertionError("test cleanup"), attachment.get());
      file.close();
    }
  }

  /** A partial callback followed by a rejected continuation must settle its slot once. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  @Test
  public void testRejectedContinuationCompletesGroupAndAllowsClose() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    getChannel(file).close();
    final var channel = mock(AsynchronousFileChannel.class);
    final var submissions = new AtomicInteger();
    final var handler = new AtomicReference<CompletionHandler<Integer, Object>>();
    final var attachment = new AtomicReference<Object>();
    final var buffer = new AtomicReference<ByteBuffer>();
    final var rejection = new IllegalStateException("continuation rejected");
    doAnswer(invocation -> {
      if (submissions.getAndIncrement() == 0) {
        buffer.set(invocation.getArgument(0));
        attachment.set(invocation.getArgument(2));
        handler.set(invocation.getArgument(3));
      } else {
        throw rejection;
      }
      return null;
    }).when(channel).write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);
    file.allocateSpace(2);
    final var result = file.write(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(2))));
    buffer.get().position(1);
    handler.get().completed(1, attachment.get());
    final var awaitFuture = executor.submit(result::await);
    try {
      awaitFuture.get(5, TimeUnit.SECONDS);
      Assert.fail("rejected continuation must fail the group");
    } catch (java.util.concurrent.ExecutionException e) {
      Assert.assertSame(rejection, e.getCause().getCause());
    }
    // A buggy second terminal callback must not release a second permit.
    handler.get().failed(rejection, attachment.get());
    final var semaphoreField = AsyncFile.class.getDeclaredField("syncSemaphore");
    semaphoreField.setAccessible(true);
    final var semaphore = (Semaphore) semaphoreField.get(file);
    Assert.assertEquals(Integer.MAX_VALUE, semaphore.availablePermits());
    Assert.assertEquals(2, submissions.get());
    executor.submit(file::close).get(5, TimeUnit.SECONDS);
    verify(channel).close();
  }

  /** The earliest callback error wins over a later rejected submission in the same group. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  @Test
  public void testGroupRetainsFirstFailureAndAllowsClose() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    getChannel(file).close();
    final var channel = mock(AsynchronousFileChannel.class);
    final var firstFailure = new IllegalStateException("first callback failed");
    final var laterFailure = new IllegalStateException("second submission rejected");
    final var submissions = new AtomicInteger();
    doAnswer(invocation -> {
      if (submissions.getAndIncrement() == 0) {
        final CompletionHandler<Integer, Object> handler = invocation.getArgument(3);
        handler.failed(firstFailure, invocation.getArgument(2));
      } else {
        throw laterFailure;
      }
      return null;
    }).when(channel).write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);
    file.allocateSpace(2);
    final var result = file.write(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1)),
        new RawPairLongObject<>(1L, ByteBuffer.allocate(1))));
    try {
      result.await();
      Assert.fail("the first failure must propagate");
    } catch (StorageException e) {
      Assert.assertSame(firstFailure, e.getCause());
    }
    executor.submit(file::close).get(5, TimeUnit.SECONDS);
    verify(channel).close();
  }

  /** Interrupted await still owns the buffer until the callback settles the write. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  @Test
  public void testInterruptedAwaitDrainsWriteAndRestoresInterrupt() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    getChannel(file).close();
    final var channel = mock(AsynchronousFileChannel.class);
    final var handler = new AtomicReference<CompletionHandler<Integer, Object>>();
    final var attachment = new AtomicReference<Object>();
    final var buffer = new AtomicReference<ByteBuffer>();
    doAnswer(invocation -> {
      buffer.set(invocation.getArgument(0));
      attachment.set(invocation.getArgument(2));
      handler.set(invocation.getArgument(3));
      return null;
    }).when(channel).write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);
    file.allocateSpace(1);
    final var result = file.write(List.of(new RawPairLongObject<>(0L, ByteBuffer.allocate(1))));
    final var waiterStarted = new CountDownLatch(1);
    final var waiter = new AtomicReference<Thread>();
    final var interruptRestored = new AtomicBoolean();
    final var awaitFuture = executor.submit(() -> {
      waiter.set(Thread.currentThread());
      waiterStarted.countDown();
      try {
        result.await();
        Assert.fail("interruption must be reported after completion");
      } catch (com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException e) {
        interruptRestored.set(Thread.currentThread().isInterrupted());
      }
    });
    try {
      Assert.assertTrue(waiterStarted.await(5, TimeUnit.SECONDS));
      awaitCountDownLatchWait(waiter.get());
      waiter.get().interrupt();
      // AQS clears the flag when it takes the InterruptedException path. Wait for that
      // acknowledgment before releasing the latch, including after a spurious wakeup.
      final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (waiter.get().isInterrupted() && System.nanoTime() < deadline) {
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
      }
      Assert.assertFalse("await must consume the interrupt before write completion",
          waiter.get().isInterrupted());
      Assert.assertFalse("interruption must not release the buffer", awaitFuture.isDone());
      buffer.get().position(1);
      handler.get().completed(1, attachment.get());
      awaitFuture.get(5, TimeUnit.SECONDS);
      Assert.assertTrue("interrupt flag must be restored", interruptRestored.get());
    } finally {
      // Settle a pending write on assertion failure so the waiter and close cannot hang.
      handler.get().failed(new AssertionError("test cleanup"), attachment.get());
      executor.submit(file::close).get(5, TimeUnit.SECONDS);
    }
    verify(channel).close();
  }

  /**
   * A rejection on the second of three slots must settle the never-submitted third slot.
   * The result remains awaitable until the first write finishes.
   * Close must not wait for unused permits.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  @Test
  public void testRejectedGroupSubmissionReleasesUnstartedSlot() throws Exception {
    final var file = new AsyncFile(buildDirectoryPath, 1, false, executor, STORAGE_NAME, false);
    file.create();
    getChannel(file).close();
    final var channel = mock(AsynchronousFileChannel.class);
    final var handler = new AtomicReference<CompletionHandler<Integer, Object>>();
    final var attachment = new AtomicReference<Object>();
    final var buffer = new AtomicReference<ByteBuffer>();
    final var rejection = new IllegalStateException("second submission rejected");
    final var submissions = new AtomicInteger();
    doAnswer(invocation -> {
      if (submissions.getAndIncrement() == 0) {
        buffer.set(invocation.getArgument(0));
        attachment.set(invocation.getArgument(2));
        handler.set(invocation.getArgument(3));
      } else {
        throw rejection;
      }
      return null;
    }).when(channel).write(any(ByteBuffer.class), anyLong(), any(), any(CompletionHandler.class));
    setChannel(file, channel);
    file.allocateSpace(3);
    final var writeFuture = executor.submit(() -> {
      final var result = file.write(List.of(
          new RawPairLongObject<>(0L, ByteBuffer.allocate(1)),
          new RawPairLongObject<>(1L, ByteBuffer.allocate(1)),
          new RawPairLongObject<>(2L, ByteBuffer.allocate(1))));
      result.await();
    });
    // Keep the first write pending while the second submission fails. The third slot must
    // be settled without a channel submission so the caller can drain the first callback.
    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (submissions.get() < 2 && System.nanoTime() < deadline) {
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
    Assert.assertEquals("second submission must be rejected", 2, submissions.get());
    Assert.assertNotNull("first submission must start", handler.get());
    Assert.assertFalse("await must drain the first callback", writeFuture.isDone());
    buffer.get().position(buffer.get().limit());
    handler.get().completed(1, attachment.get());
    try {
      writeFuture.get(5, TimeUnit.SECONDS);
      Assert.fail("submission rejection must propagate");
    } catch (java.util.concurrent.ExecutionException e) {
      Assert.assertSame(rejection, e.getCause().getCause());
    }
    final var semaphoreField = AsyncFile.class.getDeclaredField("syncSemaphore");
    semaphoreField.setAccessible(true);
    final var semaphore = (Semaphore) semaphoreField.get(file);
    Assert.assertEquals("every group slot must return its permit", Integer.MAX_VALUE,
        semaphore.availablePermits());
    Assert.assertEquals("third buffer must never reach the channel", 2,
        countInvocations(channel, "write"));
    executor.submit(file::close).get(5, TimeUnit.SECONDS);
    verify(channel).close();
  }

  private static void awaitSemaphoreWait(Thread thread) {
    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      final var waitingInSemaphore =
          java.util.Arrays.stream(thread.getStackTrace())
              .anyMatch(
                  frame -> frame.getClassName().equals("java.util.concurrent.Semaphore")
                      && frame.getMethodName().equals("acquireUninterruptibly"));
      if (thread.getState() == Thread.State.WAITING && waitingInSemaphore) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
    Assert.fail("close thread did not block in Semaphore.acquireUninterruptibly");
  }

  private static long countInvocations(Object mock, String methodName) {
    return mockingDetails(mock).getInvocations().stream()
        .filter(invocation -> invocation.getMethod().getName().equals(methodName))
        .count();
  }

  private static AsynchronousFileChannel installDelegatingChannelSpy(AsyncFile file)
      throws Exception {
    final var realChannel = getChannel(file);
    final var channel =
        mock(AsynchronousFileChannel.class, delegatesTo(realChannel));
    setChannel(file, channel);
    return channel;
  }

  private static AsynchronousFileChannel getChannel(AsyncFile file) throws Exception {
    final Field field = AsyncFile.class.getDeclaredField("fileChannel");
    field.setAccessible(true);
    return (AsynchronousFileChannel) field.get(file);
  }

  private static void setChannel(AsyncFile file, AsynchronousFileChannel channel)
      throws Exception {
    final Field field = AsyncFile.class.getDeclaredField("fileChannel");
    field.setAccessible(true);
    field.set(file, channel);
  }

  @Test
  public void singleAndBatchWritesPlacePagesAtRawOffsets() throws Exception {
    final int pageSize = 2048;
    final var file = new AsyncFile(buildDirectoryPath, pageSize, false, executor, STORAGE_NAME);
    file.create();
    try {
      Assert.assertEquals(0L, Files.size(buildDirectoryPath));
      final var expected = new byte[3 * pageSize];
      java.util.Arrays.fill(expected, 0, pageSize, (byte) 1);
      java.util.Arrays.fill(expected, pageSize, 2 * pageSize, (byte) 2);
      java.util.Arrays.fill(expected, 2 * pageSize, expected.length, (byte) 3);
      file.allocateSpace(expected.length);
      file.write(pageSize, ByteBuffer.wrap(expected, pageSize, pageSize).slice());
      file.write(List.of(
          new RawPairLongObject<>(0, ByteBuffer.wrap(expected, 0, pageSize).slice()),
          new RawPairLongObject<>(2L * pageSize,
              ByteBuffer.wrap(expected, 2 * pageSize, pageSize).slice())))
          .await();
      Assert.assertArrayEquals(expected, Files.readAllBytes(buildDirectoryPath));
      final var middlePage = ByteBuffer.allocate(pageSize);
      file.read(pageSize, middlePage, true);
      Assert.assertArrayEquals(java.util.Arrays.copyOfRange(expected, pageSize, 2 * pageSize),
          middlePage.array());
      file.shrink(0);
      Assert.assertEquals(0L, Files.size(buildDirectoryPath));
    } finally {
      file.close();
    }
  }

  @Test
  public void reopeningSameHandleRejectsWholePagesBeyondLogicalSize() throws Exception {
    final int pageSize = 2048;
    final var file = new AsyncFile(buildDirectoryPath, pageSize, false, executor, STORAGE_NAME);
    file.create();
    file.close();

    Files.write(buildDirectoryPath, new byte[pageSize], StandardOpenOption.APPEND);
    Assert.assertThrows(IllegalStateException.class, file::open);
    Assert.assertFalse(file.isOpen());
    Assert.assertEquals(0L, file.getFileSize());
    Assert.assertEquals(pageSize, Files.size(buildDirectoryPath));
  }

  @Test
  public void testOpenReopensFileWithPartialPageTruncation() throws Exception {
    // Verifies that opening an existing file whose physical content area is not aligned
    // to the page size triggers the truncation path in initSize() (lines that truncate
    // the file and log a warning about partially-written data pages).
    //
    // Setup: create a file with pageSize=512, allocate one full page, write data,
    // close. Then append extra bytes directly to the raw file so the content area
    // is no longer a multiple of 512. Reopening a new AsyncFile on the same path
    // must exercise the truncation branch.
    final int PAGE_SIZE = 512;
    final AsyncFile file = new AsyncFile(
        buildDirectoryPath, PAGE_SIZE, false, executor, STORAGE_NAME);
    file.create();

    // Allocate and populate one full page so the file is non-trivial
    final long pos = file.allocateSpace(PAGE_SIZE);
    final var data = new byte[PAGE_SIZE];
    new Random().nextBytes(data);
    file.write(pos, ByteBuffer.wrap(data));
    file.synch();
    file.close();

    // Append 100 bytes so the raw length of 612 bytes is no longer page aligned.
    final var extraBytes = new byte[100];
    Files.write(buildDirectoryPath.toFile().toPath(), extraBytes, StandardOpenOption.APPEND);

    // Reopen the file and verify that the partial page is gone.
    final AsyncFile reopened = new AsyncFile(
        buildDirectoryPath, PAGE_SIZE, false, executor, STORAGE_NAME);
    reopened.open();

    // After truncation the logical file size must equal exactly one page
    Assert.assertEquals(PAGE_SIZE, reopened.getFileSize());
    Assert.assertEquals(PAGE_SIZE, Files.size(buildDirectoryPath));
    Assert.assertArrayEquals(data, Files.readAllBytes(buildDirectoryPath));

    reopened.close();
  }
}
