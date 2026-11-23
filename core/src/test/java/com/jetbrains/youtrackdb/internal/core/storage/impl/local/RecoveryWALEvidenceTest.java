package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache.composeFileId;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.UpdatePageRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALPageChangesPortion;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.CASWALPage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.jpountz.xxhash.XXHashFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RecoveryWALEvidenceTest {
  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private CASDiskWriteAheadLog open() throws Exception {
    Path path = folder.getRoot().toPath();
    return new CASDiskWriteAheadLog("evidence", path, path,
        ContextConfiguration.WAL_DEFAULT_NAME, 100, 64, null, null,
        Integer.MAX_VALUE, Integer.MAX_VALUE, 20, true, Locale.US, -1, 1000,
        false, false, false, 10);
  }

  private RecoveryWALEvidence collect(WriteAheadLog wal, LogSequenceNumber start)
      throws Exception {
    return RecoveryWALEvidence.collect(wal, start, null, true, Integer.MAX_VALUE);
  }

  private void begin(WriteAheadLog wal, long id) throws Exception {
    wal.log(new AtomicUnitStartRecord(false, id));
  }

  private LogSequenceNumber end(WriteAheadLog wal, long id) throws Exception {
    return wal.log(new AtomicUnitEndRecord(id, false, null));
  }

  /** Earlier units and late allocation declarations contribute globally, with normalized ids. */
  @Test
  public void allocationsAreWholeRangeAndIndependentOfPageChangeOrder() throws Exception {
    LogSequenceNumber start;
    LogSequenceNumber finish;
    try (var wal = open()) {
      start = wal.log(new AtomicUnitStartRecord(false, 1));
      wal.log(new PageAllocatedWALRecord(0, composeFileId(7, 11), 1));
      end(wal, 1);
      begin(wal, 2);
      wal.log(new UpdatePageRecord(0, composeFileId(8, 12), 2,
          new WALPageChangesPortion(), new LogSequenceNumber(0, 0)));
      wal.log(new PageAllocatedWALRecord(3, 13, 2));
      wal.log(new PageAllocatedWALRecord(0, composeFileId(9, 12), 2));
      finish = end(wal, 2);
    }
    try (var wal = open()) {
      var evidence = collect(wal, start);
      assertEquals(Set.of(11, 12), evidence.pageZeroFiles());
      assertEquals(start, evidence.start());
      assertEquals(finish, evidence.readableEnd());
      assertTrue(evidence.deletions().isEmpty());
      assertTrue(evidence.partialLeadingUnits().isEmpty());
      assertThrows(UnsupportedOperationException.class, () -> evidence.pageZeroFiles().add(99));
    }
  }

  /** Deletions publish at unit end, retain their own position, and latest normalized id wins. */
  @Test
  public void committedDeletionsWinButIncompleteDropsDoNot() throws Exception {
    LogSequenceNumber start;
    LogSequenceNumber first;
    LogSequenceNumber firstEnd;
    LogSequenceNumber latest;
    try (var wal = open()) {
      start = wal.log(new AtomicUnitStartRecord(false, 1));
      wal.log(new PageAllocatedWALRecord(0, 11, 1));
      first = wal.log(new FileDeletedWALRecord(1, composeFileId(7, 11)));
      firstEnd = end(wal, 1);
      begin(wal, 2);
      wal.log(new FileDeletedWALRecord(2, 11));
      latest = wal.log(new FileDeletedWALRecord(2, composeFileId(8, 11)));
      end(wal, 2);
      begin(wal, 3);
      wal.log(new FileDeletedWALRecord(3, 11));
      wal.log(new FileDeletedWALRecord(3, 12));
      wal.log(new PageAllocatedWALRecord(0, 12, 3));
    }
    try (var wal = open()) {
      var evidence = collect(wal, start);
      assertEquals(Set.of(11), evidence.pageZeroFiles());
      assertEquals(Map.of(11, latest), evidence.deletions());
      var sameUnit = RecoveryWALEvidence.collect(wal, start, firstEnd, true, Integer.MAX_VALUE);
      assertEquals(Map.of(11, first), sameUnit.deletions());
      var betweenRecords = new LogSequenceNumber(firstEnd.getSegment(), firstEnd.getPosition() - 1);
      var bounded =
          RecoveryWALEvidence.collect(wal, start, betweenRecords, true, Integer.MAX_VALUE);
      assertTrue(bounded.deletions().isEmpty());
      assertTrue(bounded.pageZeroFiles().isEmpty());
      assertEquals(first, bounded.readableEnd());
      var beforeCommit = RecoveryWALEvidence.collect(wal, start, first, true, Integer.MAX_VALUE);
      assertTrue(beforeCommit.deletions().isEmpty());
      assertTrue(beforeCommit.pageZeroFiles().isEmpty());
    }
  }

  /** A missing leading start disqualifies allocation, not committed deletion. Bounds are inclusive. */
  @Test
  public void partialLeadingUnitsAndExplicitEndExcludeUnavailableEvidence() throws Exception {
    LogSequenceNumber allocation;
    LogSequenceNumber deletion;
    LogSequenceNumber finish;
    try (var wal = open()) {
      begin(wal, 1);
      wal.log(new PageAllocatedWALRecord(0, 10, 1));
      allocation = wal.log(new PageAllocatedWALRecord(0, 11, 1));
      deletion = wal.log(new FileDeletedWALRecord(1, 11));
      finish = end(wal, 1);
      begin(wal, 2);
      wal.log(new PageAllocatedWALRecord(0, 12, 2));
      wal.log(new FileDeletedWALRecord(2, 12));
      end(wal, 2);
    }
    try (var wal = open()) {
      var evidence = RecoveryWALEvidence.collect(wal, allocation, finish, true, Integer.MAX_VALUE);
      assertTrue(evidence.pageZeroFiles().isEmpty());
      assertEquals(Map.of(11, deletion), evidence.deletions());
      assertEquals(Set.of(1L), evidence.partialLeadingUnits());
      assertEquals(finish, evidence.readableEnd());
    }
  }

  private Path segment(LogSequenceNumber position) {
    return folder.getRoot().toPath().resolve(
        ContextConfiguration.WAL_DEFAULT_NAME + "." + position.getSegment() + ".wal");
  }

  /** A broken final page is accepted only after unclean shutdown, never with a readable suffix. */
  @Test
  public void tornTailAndInteriorBrokenPageHaveDifferentOutcomes() throws Exception {
    LogSequenceNumber start;
    LogSequenceNumber finish;
    LogSequenceNumber broken;
    try (var wal = open()) {
      start = wal.log(new AtomicUnitStartRecord(false, 1));
      wal.log(new PageAllocatedWALRecord(0, 11, 1));
      finish = end(wal, 1);
      wal.appendNewSegment();
      broken = wal.log(new AtomicUnitStartRecord(false, 2));
    }
    byte[] bytes = Files.readAllBytes(segment(broken));
    bytes[0] ^= 1;
    Files.write(segment(broken), bytes);
    try (var wal = open()) {
      var evidence = collect(wal, start);
      assertEquals(Set.of(11), evidence.pageZeroFiles());
      assertEquals(finish, evidence.readableEnd());
      var cleanFailure = assertThrows(RecoveryWALEvidence.ReadFailure.class,
          () -> RecoveryWALEvidence.collect(wal, start, null, false, Integer.MAX_VALUE));
      assertEquals(finish, cleanFailure.lastReadablePosition());
    }
    // A later readable segment turns the same broken page into an interior failure.
    try (var wal = open()) {
      begin(wal, 3);
      end(wal, 3);
    }
    try (var wal = open()) {
      var failure = assertThrows(RecoveryWALEvidence.ReadFailure.class,
          () -> collect(wal, start));
      assertEquals(finish, failure.lastReadablePosition());
      assertNotNull(failure.failedPosition());
      assertNotNull(failure.getCause());
    }
  }

  /** Checksum-valid invalid payloads fail with the original decoder cause and exact valid prefix. */
  @Test
  public void decodeFailureKeepsCauseAndLastReadablePosition() throws Exception {
    LogSequenceNumber start;
    LogSequenceNumber finish;
    LogSequenceNumber bad;
    try (var wal = open()) {
      start = wal.log(new AtomicUnitStartRecord(false, 1));
      wal.log(new PageAllocatedWALRecord(0, 11, 1));
      finish = end(wal, 1);
      bad = wal.log(new AtomicUnitStartRecord(false, 2));
    }
    byte[] bytes = Files.readAllBytes(segment(bad));
    var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
    buffer.putShort(bad.getPosition() + Integer.BYTES, Short.MAX_VALUE);
    int pageStart = bad.getPosition() / CASWALPage.DEFAULT_PAGE_SIZE * CASWALPage.DEFAULT_PAGE_SIZE;
    int length = buffer.getShort(pageStart + CASWALPage.PAGE_SIZE_OFFSET);
    buffer.position(pageStart + CASWALPage.RECORDS_OFFSET);
    buffer.limit(pageStart + length);
    buffer.putLong(pageStart + CASWALPage.XX_OFFSET,
        XXHashFactory.fastestJavaInstance().hash64().hash(buffer, 0x9747b28cL));
    Files.write(segment(bad), bytes);
    try (var wal = open()) {
      var failure = assertThrows(RecoveryWALEvidence.ReadFailure.class, () -> collect(wal, start));
      assertEquals(finish, failure.lastReadablePosition());
      assertEquals(bad, failure.failedPosition());
      assertTrue(failure.getCause() instanceof IllegalStateException);
    }
  }

  /** The stand-in uses the proof API terminal I/O status and preserves the same cause object. */
  @Test
  public void ioFailureIsNeverTurnedIntoPartialSuccess() throws Exception {
    var wal = mock(WriteAheadLog.class);
    var reader = mock(WriteAheadLog.ProofReader.class);
    var start = new LogSequenceNumber(1, 32);
    var cause = new IOException("unreadable segment");
    when(wal.openProofReader(start, Integer.MAX_VALUE)).thenReturn(reader);
    when(reader.next(1)).thenReturn(new WriteAheadLog.ProofBatch(List.of(),
        WriteAheadLog.ProofStatus.IO_ERROR, start, false, cause));
    var failure = assertThrows(RecoveryWALEvidence.ReadFailure.class, () -> collect(wal, start));
    assertSame(cause, failure.getCause());
    assertNull(failure.lastReadablePosition());
    assertEquals(start, failure.failedPosition());
  }

  /** Opening failures are checked failures too, with no fabricated readable position. */
  @Test
  public void readerOpeningFailureIsReported() {
    var wal = mock(WriteAheadLog.class);
    var cause = new IllegalStateException("reader unavailable");
    var start = new LogSequenceNumber(1, 32);
    when(wal.openProofReader(start, Integer.MAX_VALUE)).thenThrow(cause);
    var failure = assertThrows(RecoveryWALEvidence.ReadFailure.class, () -> collect(wal, start));
    assertSame(cause, failure.getCause());
    assertNull(failure.lastReadablePosition());
  }
}
