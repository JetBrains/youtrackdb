package com.jetbrains.youtrackdb.benchmarks.manual;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.jetbrains.youtrackdb.benchmarks.manual.WriteWorkload.CacheState;
import java.util.ArrayDeque;
import java.util.stream.IntStream;
import org.junit.Test;
import org.openjdk.jmh.annotations.Param;

public class WriteWorkloadTest {

  @Test
  public void defaultsSelectOneRecordAndSkipCacheChecks() throws ReflectiveOperationException {
    assertDefault("recordsPerCommit", "1");
    assertDefault("cacheState", "UNCHECKED");
  }

  private static void assertDefault(String field, String value)
      throws ReflectiveOperationException {
    assertArrayEquals(new String[] {value},
        WriteWorkload.class.getField(field).getAnnotation(Param.class).value());
  }

  @Test
  public void baselineAcceptsOnlyAProductWithoutTheCacheApi() {
    CacheState.BASELINE.verifyStorage(false, false);
    assertThrows(IllegalArgumentException.class, () -> CacheState.BASELINE.verifyStorage(true,
        false));
  }

  @Test
  public void offAcceptsNoCacheAndRejectsAnEnabledCache() {
    CacheState.OFF.verifyStorage(true, false);
    assertThrows(IllegalArgumentException.class, () -> CacheState.OFF.verifyStorage(true, true));
  }

  @Test
  public void enabledVariantsRejectAMissingCache() {
    for (var state : new CacheState[] {CacheState.EMPTY, CacheState.FULL}) {
      state.verifyStorage(true, true);
      assertThrows(IllegalArgumentException.class, () -> state.verifyStorage(true, false));
    }
  }

  @Test
  public void emptyAcceptsAbsentEntriesAndRejectsPresentEntries() {
    CacheState.EMPTY.verifyEntry("record", false);
    assertThrows(IllegalArgumentException.class,
        () -> CacheState.EMPTY.verifyEntry("record", true));
  }

  @Test
  public void fullAcceptsPresentEntriesAndRejectsAbsentEntries() {
    CacheState.FULL.verifyEntry("record", true);
    assertThrows(IllegalArgumentException.class,
        () -> CacheState.FULL.verifyEntry("record", false));
  }

  @Test
  public void fullSetupFillsAllEntriesThenRejectsAnEntryEvictedByMaintenance() {
    int recordCount = 24;
    // Run Caffeine's queued tasks on the test thread only during the maintenance checkpoint.
    var pending = new ArrayDeque<Runnable>();
    var cache = Caffeine.newBuilder().maximumWeight(1024)
        .weigher((Integer key, Integer value) -> 64).executor(pending::addLast).build();

    var failure = assertThrows("FULL setup must reject a missing record",
        IllegalArgumentException.class, () -> WriteWorkload.verifyFullCache(fill -> {
          if (!fill) {
            assertTrue("FULL verification must follow maintenance", pending.isEmpty());
          }
          for (int record = 0; record < recordCount; record++) {
            if (fill) {
              cache.put(record, record);
            } else {
              CacheState.FULL.verifyEntry(record, cache.asMap().containsKey(record));
            }
          }
        }, () -> {
          assertTrue("All records must be present before maintenance",
              IntStream.range(0, recordCount).allMatch(cache.asMap()::containsKey));
          assertFalse("Maintenance must be pending", pending.isEmpty());
          while (!pending.isEmpty()) {
            pending.removeFirst().run();
          }
        }));

    int missing = IntStream.range(0, recordCount)
        .filter(record -> !cache.asMap().containsKey(record)).findFirst().orElseThrow();
    assertEquals("FULL: unexpected cache state for " + missing + ", entry present=false",
        failure.getMessage());
  }
}
