package com.jetbrains.youtrackdb.internal.core.exception;

import com.jetbrains.youtrackdb.api.exception.HighLevelException;

/** Reports that the expected owner may not continue the index build. */
public final class IndexBuildOwnerRejectedException extends BaseException
    implements HighLevelException {

  public IndexBuildOwnerRejectedException(String dbName, String message) {
    super(message, dbName);
  }

  public IndexBuildOwnerRejectedException(IndexBuildOwnerRejectedException exception) {
    super(exception);
  }
}
