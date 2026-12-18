package com.jetbrains.youtrackdb.internal.core.storage.cache.chm;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import java.io.IOException;
import org.junit.Test;

public class FileCleanupFailuresTest {

  @Test
  public void rethrowKeepsFirstRuntimeFailureAndSuppressesDistinctLaterFailuresInOrder() {
    var cause = new IOException("cleanup I/O failure");
    var first = new IllegalStateException("first", cause);
    var later = new IllegalStateException("later");
    var sameMessage = new IllegalStateException("later");
    var pinnedRefusal = new StorageException("storage", "file is pinned");

    var failures = FileCleanupFailures.record(null, first);
    FileCleanupFailures.record(failures, first);
    FileCleanupFailures.record(failures, later);
    FileCleanupFailures.record(failures, later);
    FileCleanupFailures.record(failures, sameMessage);

    var thrown = assertThrows(IllegalStateException.class, () -> failures.rethrow(pinnedRefusal));
    assertSame(first, thrown);
    assertSame(cause, thrown.getCause());
    assertArrayEquals(new Throwable[] {later, sameMessage, pinnedRefusal}, thrown.getSuppressed());
  }

  @Test
  public void rethrowKeepsSingleErrorWithoutSuppressedFailures() {
    var fatal = new AssertionError("cleanup failed");
    var failures = FileCleanupFailures.record(null, fatal);

    var thrown = assertThrows(AssertionError.class, () -> failures.rethrow(null));
    assertSame(fatal, thrown);
    assertArrayEquals(new Throwable[0], thrown.getSuppressed());
  }
}
