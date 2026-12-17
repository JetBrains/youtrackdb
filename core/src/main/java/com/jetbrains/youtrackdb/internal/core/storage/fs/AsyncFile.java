package com.jetbrains.youtrackdb.internal.core.storage.fs;

import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.Counter;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.TimeRate;
import com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.CompletionHandler;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.annotation.Nullable;

public final class AsyncFile implements File {

  private final boolean logFileDeletion;
  private final ScalableRWLock lock = new ScalableRWLock();
  private volatile Path osFile;

  private final AtomicLong dirtyCounter = new AtomicLong();
  private final Object flushSemaphore = new Object();

  private final AtomicLong size = new AtomicLong(-1);
  private AsynchronousFileChannel fileChannel;

  private final int pageSize;
  private final ExecutorService executor;
  private final String dbName;
  private final boolean callFsync;
  private final Runnable creationNotification;
  private final boolean drainInterruptedReads;
  private final boolean trackTruncations;

  private final Counter dataFileFsyncCount;
  private final TimeRate diskReadMeter;
  private final TimeRate diskWriteMeter;

  private final Semaphore syncSemaphore = new Semaphore(Integer.MAX_VALUE);
  private static final Set<OpenOption> options;

  static {
    options = new HashSet<>();
    options.add(StandardOpenOption.READ);
    options.add(StandardOpenOption.WRITE);
  }

  public AsyncFile(
      final Path osFile, final int pageSize, boolean logFileDeletion, ExecutorService executor,
      String dbName) {
    this(osFile, pageSize, logFileDeletion, executor, dbName, true);
  }

  public AsyncFile(
      final Path osFile, final int pageSize, boolean logFileDeletion, ExecutorService executor,
      String dbName, boolean callFsync) {
    this(osFile, pageSize, logFileDeletion, executor, dbName, callFsync, () -> {
    });
  }

  /** Notifies the observer after exclusive creation and before opening the file. */
  public AsyncFile(
      Path osFile, int pageSize, boolean logFileDeletion, ExecutorService executor,
      String dbName, boolean callFsync, Runnable creationNotification) {
    this(osFile, pageSize, logFileDeletion, executor, dbName, callFsync, creationNotification,
        false);
  }

  public AsyncFile(
      Path osFile, int pageSize, boolean logFileDeletion, ExecutorService executor,
      String dbName, boolean callFsync, Runnable creationNotification,
      boolean drainInterruptedReads) {
    this(osFile, pageSize, logFileDeletion, executor, dbName, callFsync, creationNotification,
        drainInterruptedReads, false);
  }

  public AsyncFile(
      Path osFile, int pageSize, boolean logFileDeletion, ExecutorService executor,
      String dbName, boolean callFsync, Runnable creationNotification,
      boolean drainInterruptedReads, boolean trackTruncations) {
    this.trackTruncations = trackTruncations;
    this.drainInterruptedReads = drainInterruptedReads;
    this.creationNotification = creationNotification;
    this.osFile = osFile;
    this.pageSize = pageSize;
    this.executor = executor;
    this.logFileDeletion = logFileDeletion;
    this.dbName = dbName;
    this.callFsync = callFsync;
    this.dataFileFsyncCount = YouTrackDBEnginesManager.instance().getMetricsRegistry()
        .globalMetric(CoreMetrics.DATA_FILE_FSYNC_COUNT);

    this.diskReadMeter = YouTrackDBEnginesManager.instance()
        .getMetricsRegistry()
        .databaseMetric(CoreMetrics.DISK_READ_RATE, dbName);
    this.diskWriteMeter = YouTrackDBEnginesManager.instance()
        .getMetricsRegistry()
        .databaseMetric(CoreMetrics.DISK_WRITE_RATE, dbName);
  }

  @Override
  public void create() throws IOException {
    lock.exclusiveLock();
    try {
      if (fileChannel != null) {
        throw new StorageException(dbName, "File " + osFile + " is already opened.");
      }

      Files.createFile(osFile);
      creationNotification.run();
      doOpen();
      // Synchronize the new file before the cache publishes its name and ID.
      markForSynchronization();
    } finally {
      lock.exclusiveUnlock();
    }
  }

  private void initSize() throws IOException {
    var currentSize = fileChannel.size();

    if (currentSize % pageSize != 0) {
      final var initialSize = currentSize;

      currentSize = (currentSize / pageSize) * pageSize;
      fileChannel.truncate(currentSize);
      if (trackTruncations) {
        markForSynchronization();
      }

      LogManager.instance()
          .warn(
              this,
              "Data page in file {} was partially written and will be truncated, "
                  + "initial size {}, truncated size {}",
              osFile,
              initialSize,
              currentSize);
    }

    if (size.get() < 0) {
      size.set(currentSize);
    } else if (currentSize > size.get()) {
      throw new IllegalStateException(
          "Physical size of the file " + currentSize + " but logical size is " + size.get());
    }
  }

  @Override
  public void open() {
    lock.exclusiveLock();
    try {
      doOpen();
    } catch (IOException e) {
      throw BaseException.wrapException(new StorageException(dbName, "Can not open file " + osFile),
          e, dbName);
    } finally {
      lock.exclusiveUnlock();
    }
  }

  private void doOpen() throws IOException {
    if (fileChannel != null) {
      throw new StorageException(dbName, "File " + osFile + " is already opened.");
    }
    fileChannel = AsynchronousFileChannel.open(osFile, options, executor);
    try {
      initSize();
    } catch (IOException | RuntimeException | Error failure) {
      try {
        doClose();
      } catch (IOException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  @Override
  public long getFileSize() {
    return size.get();
  }

  @Override
  public long getUnderlyingFileSize() throws IOException {
    return Files.size(osFile);
  }

  @Override
  public String getName() {
    return osFile.getFileName().toString();
  }

  @Override
  public boolean isOpen() {
    lock.sharedLock();
    try {
      return fileChannel != null;
    } finally {
      lock.sharedUnlock();
    }
  }

  @Override
  public boolean exists() {
    return Files.exists(osFile);
  }

  @Override
  public void write(long offset, ByteBuffer buffer) {
    syncSemaphore.acquireUninterruptibly();
    lock.sharedLock();
    try {
      buffer.rewind();

      checkForClose();
      checkPosition(offset);
      checkPosition(offset + buffer.limit() - 1);

      var written = 0;
      do {
        buffer.position(written);
        final var writeFuture = fileChannel.write(buffer, offset + written);
        try {
          written += writeFuture.get();
        } catch (java.lang.InterruptedException e) {
          throw BaseException.wrapException(
              new ThreadInterruptedException("File write was interrupted"), e, dbName);
        } catch (ExecutionException e) {
          throw BaseException.wrapException(
              new StorageException(dbName, "Error during write operation to the file " + osFile), e,
              dbName);
        }
      } while (written < buffer.limit());

      dirtyCounter.incrementAndGet();
      assert written == buffer.limit();
    } finally {
      lock.sharedUnlock();
      syncSemaphore.release();
    }
  }

  @Override
  public IOResult write(List<RawPairLongObject<ByteBuffer>> buffers) {
    final var latch = new CountDownLatch(buffers.size());
    final var asyncIOResult = new AsyncIOResult(latch, dbName);

    lock.sharedLock();
    var submitted = 0;
    syncSemaphore.acquireUninterruptibly(buffers.size());
    try {
      checkForClose();
      for (final var pair : buffers) {
        checkPosition(pair.first);
        checkPosition(pair.first + pair.second.limit() - 1);
      }

      for (final var pair : buffers) {
        final var byteBuffer = pair.second;
        byteBuffer.rewind();
        final var position = pair.first;
        final var handler = new WriteHandler(byteBuffer, asyncIOResult, position, syncSemaphore);
        // A callback may run inline before write returns. Count the slot only once.
        submitted++;
        try {
          fileChannel.write(byteBuffer, position, latch, handler);
        } catch (final Throwable failure) {
          handler.failed(failure, latch);
          throw failure;
        }
      }
    } catch (final Throwable failure) {
      // Return an awaitable result even after partial submission. The caller must retain every
      // source buffer until the issued writes finish, while permits for unissued writes return
      // immediately.
      asyncIOResult.recordFailure(failure);
      for (var i = submitted; i < buffers.size(); i++) {
        latch.countDown();
        syncSemaphore.release();
      }
    } finally {
      lock.sharedUnlock();
    }

    return asyncIOResult;
  }

  @Override
  public void read(long offset, ByteBuffer buffer, boolean throwOnEof) throws IOException {
    lock.sharedLock();
    var read = 0;
    try {
      checkForClose();
      checkPosition(offset);

      do {
        buffer.position(read);
        final var readFuture = fileChannel.read(buffer, offset + read);
        final int bytesRead;
        if (drainInterruptedReads) {
          bytesRead = awaitRead(readFuture, throwOnEof);
        } else {
          bytesRead = awaitOrdinaryRead(readFuture);
        }

        if (bytesRead == -1) {
          if (throwOnEof) {
            throw new EOFException("End of file " + osFile + " is reached.");
          }
          break;
        }

        read += bytesRead;
      } while (read < buffer.limit());
    } finally {
      lock.sharedUnlock();
      diskReadMeter.record(read);
    }
  }

  private int awaitOrdinaryRead(Future<Integer> readFuture) {
    try {
      return readFuture.get();
    } catch (InterruptedException e) {
      throw BaseException.wrapException(
          new ThreadInterruptedException("File write was interrupted"), e, dbName);
    } catch (ExecutionException e) {
      throw BaseException.wrapException(
          new StorageException(dbName, "Error during read operation from the file " + osFile),
          e, dbName);
    }
  }

  private int awaitRead(Future<Integer> readFuture, boolean throwOnEof) throws EOFException {
    InterruptedException interrupted = null;
    ExecutionException readFailure = null;
    int bytesRead = 0;
    try {
      while (true) {
        try {
          bytesRead = readFuture.get();
          break;
        } catch (InterruptedException e) {
          // The caller can release the buffer when we return. Keep waiting for this read.
          if (interrupted == null) {
            interrupted = e;
          }
        }
      }
    } catch (ExecutionException e) {
      readFailure = e;
    }

    // A future that completes as the interrupt arrives can return without clearing the flag.
    if (interrupted == null && Thread.currentThread().isInterrupted()) {
      interrupted = new InterruptedException();
    }
    final var eof = bytesRead == -1 && throwOnEof
        ? new EOFException("End of file " + osFile + " is reached.") : null;
    if (interrupted != null) {
      Thread.currentThread().interrupt();
      final var failure = BaseException.wrapException(
          new ThreadInterruptedException("File read was interrupted"), interrupted, dbName);
      if (readFailure != null) {
        failure.addSuppressed(readFailure.getCause());
      } else if (eof != null) {
        failure.addSuppressed(eof);
      }
      throw failure;
    }
    if (readFailure != null) {
      throw BaseException.wrapException(
          new StorageException(dbName, "Error during read operation from the file " + osFile),
          readFailure, dbName);
    }
    if (eof != null) {
      throw eof;
    }
    return bytesRead;
  }

  @Override
  public void reserveSpaceThrough(long size) {
    this.size.accumulateAndGet(size, Math::max);
  }

  @Override
  public long allocateSpace(int size) {
    return this.size.getAndAdd(size);
  }

  /**
   * Truncates this file's logical size to {@code size} bytes. A no-op when
   * {@code size >= getFileSize()}.
   *
   * @apiNote Callers MUST hold {@code WOWCache.filesLock.writeLock} (or an equivalent
   *     lock that excludes
   *     {@link com.jetbrains.youtrackdb.internal.core.storage.fs.File#allocateSpace(int)
   *     allocateSpace} on this file). {@code AsyncFile.lock.exclusiveLock} acquired
   *     inside this method does NOT serialise against {@code allocateSpace} — the
   *     {@code this.size.get()} read at the pre-flight guard would race otherwise. See
   *     the in-body comment for the layered rationale.
   */
  @Override
  public void shrink(long size) throws IOException {
    lock.exclusiveLock();
    try {
      checkForClose();

      // Pre-flight guard inside the exclusive-lock window: a shrink that does not
      // actually reduce the logical size is a no-op. The structural placement matters
      // for two reasons:
      // (a) lock.exclusiveLock excludes other AsyncFile.shrink callers and serialises
      //     this entire body against fileChannel.truncate on this AsyncFile — that is
      //     the lock's purpose here.
      // (b) The exclusion of concurrent AsyncFile.allocateSpace happens one layer up,
      //     not inside this method. allocateSpace bumps this.size via a bare
      //     AtomicLong.getAndAdd without acquiring lock.exclusiveLock, so the read of
      //     this.size below is NOT in itself race-free against allocateSpace. The real
      //     exclusion is at the WOWCache layer: shrinkFile and createFile hold
      //     filesLock.writeLock, which
      //     excludes the loadOrAdd-path callers that are the only callers of
      //     AsyncFile.allocateSpace.
      // Placing the check inside the exclusive-lock window is still correct (moving it
      // out would race against a sibling shrink); the comment just makes the layered
      // rationale honest.
      if (size >= this.size.get()) {
        return;
      }

      // Set the in-memory logical size to the target. A partial shrink must preserve
      // the size for subsequent allocateSpace calls.
      this.size.set(size);
      fileChannel.truncate(size);
      if (trackTruncations) {
        // Count conservatively. A shrink that only lowers the reserved size also counts.
        // This can only add one extra force.
        markForSynchronization();
      }
    } finally {
      lock.exclusiveUnlock();
    }
  }

  /** Marks a file that needs a force even if no page write dirtied it. */
  public void markForSynchronization() {
    dirtyCounter.incrementAndGet();
  }

  @Override
  public void synch() {
    synch(null);
  }

  @Override
  public void synch(@Nullable Consumer<Throwable> forceFailureRecorder) {
    lock.sharedLock();
    try {
      doSynch(forceFailureRecorder);
    } finally {
      lock.sharedUnlock();
    }
  }

  private void doSynch() {
    doSynch(null);
  }

  private void doSynch(@Nullable Consumer<Throwable> forceFailureRecorder) {
    // Drain in-flight writes even when fsync is disabled because close relies on this barrier.
    syncSemaphore.acquireUninterruptibly(Integer.MAX_VALUE);
    try {
      synchronized (flushSemaphore) {
        var dirtyCounterValue = dirtyCounter.get();
        if (dirtyCounterValue > 0) {
          if (callFsync) {
            dataFileFsyncCount.add(1);
            try {
              fileChannel.force(true);
            } catch (final IOException e) {
              if (forceFailureRecorder != null) {
                forceFailureRecorder.accept(e);
              }
              // Keep the dirty count so the next synchronization tries this file again.
              throw BaseException.wrapException(
                  new StorageException(dbName, "Error synchronizing file " + osFile), e, dbName);
            } catch (RuntimeException | Error failure) {
              if (forceFailureRecorder != null) {
                forceFailureRecorder.accept(failure);
              }
              throw failure;
            }

            dirtyCounter.addAndGet(-dirtyCounterValue);
          }
        }
      }
    } finally {
      syncSemaphore.release(Integer.MAX_VALUE);
    }
  }

  @Override
  public void close() {
    lock.exclusiveLock();
    try {
      doSynch();
      doClose();
    } catch (IOException e) {
      throw BaseException.wrapException(
          new StorageException(dbName, "Error during closing the file " + osFile), e, dbName);
    } finally {
      lock.exclusiveUnlock();
    }
  }

  @Override
  public boolean needsSynchronizationOnClose() {
    return callFsync && dirtyCounter.get() > 0;
  }

  /** Closes an idle file after a failed sync so another storage can use its slot. */
  @Override
  public void closeForEviction() {
    lock.exclusiveLock();
    try {
      try {
        doSynch();
      } catch (RuntimeException syncFailure) {
        // The dirty counter remains set. The owning storage retries on its next sync barrier.
        LogManager.instance().warn(this, "Failed to synchronize file %s during eviction",
            syncFailure, osFile);
      }

      try {
        doClose();
      } catch (IOException | RuntimeException | Error firstFailure) {
        LogManager.instance().warn(this, "Failed to close file %s during eviction. Retrying",
            firstFailure, osFile);
        try {
          doClose();
        } catch (IOException | RuntimeException | Error retryFailure) {
          if (retryFailure != firstFailure) {
            firstFailure.addSuppressed(retryFailure);
          }
          throw BaseException.wrapException(
              new StorageException(dbName, "Error during eviction close of file " + osFile),
              firstFailure, dbName);
        }
      }
    } finally {
      lock.exclusiveUnlock();
    }
  }

  /** Attempts to release a newly opened but unregistered file after creation fails. */
  public void closeAfterFailedCreate() throws IOException {
    closeWithoutSynchronization();
  }

  /**
   * Releases the channel without forcing it. The caller must first drain every file write.
   */
  public void closeWithoutSynchronization() throws IOException {
    lock.exclusiveLock();
    try {
      try {
        doClose();
      } catch (IOException | RuntimeException | Error firstFailure) {
        // See docs-internal/storage/file-close.md for the one-retry close rationale.
        // Keep the original error even if retry succeeds, so cleanup never appears successful.
        try {
          doClose();
        } catch (IOException | RuntimeException | Error retryFailure) {
          if (retryFailure != firstFailure) {
            firstFailure.addSuppressed(retryFailure);
          }
        }
        throw firstFailure;
      }
    } finally {
      lock.exclusiveUnlock();
    }
  }

  private void doClose() throws IOException {
    // ignore if closed
    if (fileChannel != null) {
      fileChannel.close();
      fileChannel = null;
    }
  }

  @Override
  public void delete() throws IOException {
    lock.exclusiveLock();
    try {
      closeForDeletion();
      unlink();
    } finally {
      lock.exclusiveUnlock();
    }
  }

  /**
   * Returns null if unlink succeeds or reports a missing path. Returns the exception for any
   * other unlink refusal. Close failures and errors propagate.
   */
  public Exception deleteForReplay() throws IOException {
    lock.exclusiveLock();
    try {
      closeForDeletion();
      try {
        unlink();
      } catch (NoSuchFileException missing) {
        return null;
      } catch (Exception refusal) {
        return refusal;
      }
      return null;
    } finally {
      lock.exclusiveUnlock();
    }
  }

  private void closeForDeletion() throws IOException {
    doClose();
    if (logFileDeletion) {
      LogManager.instance().info(this, "File " + osFile + " has been deleted.");
    }
  }

  protected void unlink() throws IOException {
    Files.delete(osFile);
  }

  @Override
  public void renameTo(Path newFile) throws IOException {
    lock.exclusiveLock();
    try {
      doClose();

      //noinspection NonAtomicOperationOnVolatileField
      osFile = Files.move(osFile, newFile);

      doOpen();
    } finally {
      lock.exclusiveUnlock();
    }
  }

  @Override
  public void replaceContentWith(final Path newContentFile) throws IOException {
    lock.exclusiveLock();
    try {
      doClose();

      Files.copy(newContentFile, osFile, StandardCopyOption.REPLACE_EXISTING);

      doOpen();
    } finally {
      lock.exclusiveUnlock();
    }
  }

  private void checkPosition(long offset) {
    final var fileSize = size.get();
    if (offset < 0 || offset >= fileSize) {
      throw new StorageException(dbName,
          "You are going to access region outside of allocated file position. File size = "
              + fileSize
              + ", requested position "
              + offset);
    }
  }

  private void checkForClose() {
    if (fileChannel == null) {
      throw new StorageException(dbName, "File " + osFile + " is closed");
    }
  }

  private final class WriteHandler implements CompletionHandler<Integer, CountDownLatch> {

    private final ByteBuffer byteBuffer;
    private final AsyncIOResult ioResult;
    private final long position;

    private final Semaphore syncSemaphore;
    private final AtomicBoolean terminal = new AtomicBoolean();

    private WriteHandler(
        ByteBuffer byteBuffer, AsyncIOResult ioResult, long position, Semaphore syncSemaphore) {
      this.byteBuffer = byteBuffer;
      this.ioResult = ioResult;
      this.position = position;
      this.syncSemaphore = syncSemaphore;
    }

    @Override
    public void completed(Integer bytesWritten, CountDownLatch attachment) {
      // Metrics must not settle a slot after the continuation has started using its buffer.
      // A metrics failure does not change the outcome of the physical write.
      try {
        diskWriteMeter.record(bytesWritten);
      } catch (Throwable ignored) {
        // Continue the write even if recording its rate fails.
      }

      boolean continuationSubmitted = false;
      try {
        if (byteBuffer.remaining() > 0) {
          lock.sharedLock();
          try {
            checkForClose();
            // A rejected continuation does not call failed() on this handler.
            fileChannel.write(byteBuffer, position + byteBuffer.position(), attachment, this);
            continuationSubmitted = true;
          } finally {
            lock.sharedUnlock();
          }
        } else {
          finish(null, attachment);
        }
      } catch (Throwable t) {
        if (continuationSubmitted) {
          // Unlock failed after submission. The continuation callback still owns the buffer
          // and must settle the slot, even when its caller observes an error here.
          ioResult.recordFailure(t);
        } else {
          finish(t, attachment);
        }
      }
    }

    @Override
    public void failed(Throwable exc, CountDownLatch attachment) {
      finish(exc, attachment);
    }

    private void finish(Throwable exc, CountDownLatch attachment) {
      if (!terminal.compareAndSet(false, true)) {
        return;
      }
      if (exc != null) {
        ioResult.recordFailure(exc);
      }
      dirtyCounter.incrementAndGet();
      attachment.countDown();
      syncSemaphore.release();
      if (exc != null) {
        LogManager.instance().error(this, "Error during write operation to the file " + osFile,
            exc);
      }
    }
  }

  private static final class AsyncIOResult implements IOResult {

    private final CountDownLatch latch;
    private final AtomicReference<Throwable> exc = new AtomicReference<>();
    private final String dbName;

    private AsyncIOResult(CountDownLatch latch, String dbName) {
      this.latch = latch;
      this.dbName = dbName;
    }

    private void recordFailure(final Throwable failure) {
      exc.compareAndSet(null, failure);
    }

    @Override
    public void await() {
      java.lang.InterruptedException interrupted = null;
      while (true) {
        try {
          latch.await();
          break;
        } catch (java.lang.InterruptedException e) {
          if (interrupted == null) {
            interrupted = e;
            recordFailure(e);
          }
        }
      }
      if (interrupted != null) {
        Thread.currentThread().interrupt();
      }
      final var failure = exc.get();
      if (failure instanceof java.lang.InterruptedException e) {
        throw BaseException.wrapException(
            new ThreadInterruptedException("File write was interrupted"), e, dbName);
      }
      if (failure != null) {
        throw BaseException.wrapException(new StorageException(dbName, "Error during IO operation"),
            failure, dbName);
      }
    }
  }
}
