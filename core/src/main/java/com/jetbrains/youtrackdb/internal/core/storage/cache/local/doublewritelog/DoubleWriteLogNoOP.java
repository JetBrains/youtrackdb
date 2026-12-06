package com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog;

import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.directmemory.Pointer;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Stub for double write log
 */
public class DoubleWriteLogNoOP implements DoubleWriteLog {

  @Override
  public AppendResult write(ArrayList<ByteBuffer> buffers, IntArrayList fileId,
      IntArrayList pageIndex) {
    return new AppendResult(null, false, 0);
  }

  @Override
  public void acknowledgeSync(long syncToken) {
  }

  @Override
  public void completeSyncKeepingSegments(long syncToken) {
  }

  @Override
  public void truncate(Set<Long> retainedSegments) {
  }

  @Override
  public void open(String storageName, String baseName, Path storagePath, int pageSize) {
  }

  @Nullable @Override
  public Pointer loadPage(int fileId, int pageIndex, ByteBufferPool bufferPool) {
    return null;
  }

  @Override
  public void restoreModeOn() throws IOException {
  }

  @Override
  public void restoreModeOff() {
  }

  @Override
  public void close() throws IOException {
  }

  @Override
  public void closeKeepingSegments() {
  }

  @Override
  public void startCheckpoint() {
  }

  @Override
  public void endCheckpoint() {
  }
}
