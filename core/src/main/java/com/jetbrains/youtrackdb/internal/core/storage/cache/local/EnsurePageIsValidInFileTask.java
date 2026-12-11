package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

final class EnsurePageIsValidInFileTask implements Runnable {

  private final int internalFileId;
  private final int pageIndex;
  private final LogicalPageFileTable.Extents token;

  private final WOWCache writeCache;

  EnsurePageIsValidInFileTask(int internalFileId, int pageIndex, WOWCache writeCache) {
    this.internalFileId = internalFileId;
    this.pageIndex = pageIndex;
    this.writeCache = writeCache;
    this.token = writeCache.lifetimeToken(internalFileId);
  }

  @Override
  public void run() {
    if (writeCache.usesLogicalPageFiles()) {
      writeCache.writeValidPageInFile(internalFileId, pageIndex, token);
    } else {
      writeCache.writeValidPageInFile(internalFileId, pageIndex);
    }
  }
}
