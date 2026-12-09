package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.io.IOException;
import org.junit.Test;

public class PageFileFailureTest {

  @Test
  public void constructorsPreserveMessageAndOptionalCause() {
    var cause = new IOException("file read failed");
    var withoutCause = new PageFileFailure("file missing");
    var withCause = new PageFileFailure("file could not be read", cause);

    assertEquals("file missing", withoutCause.getMessage());
    assertNull(withoutCause.getCause());
    assertEquals("file could not be read", withCause.getMessage());
    assertSame(cause, withCause.getCause());
  }
}
