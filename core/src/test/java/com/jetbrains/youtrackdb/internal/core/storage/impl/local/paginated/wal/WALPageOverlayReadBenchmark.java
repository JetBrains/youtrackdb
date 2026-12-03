package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal;

import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Compares direct overlay reads with the allocating path. Run with the JMH GC profiler
 * ({@code -prof gc}) to measure bytes allocated per operation.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 8, time = 1)
@Fork(value = 3, jvmArgs = {"-Xms512m", "-Xmx512m"})
public class WALPageOverlayReadBenchmark {

  @State(Scope.Thread)
  public static class ModifiedPage {

    ByteBuffer page;
    WALPageChangesPortion changes;
    int modifiedOffset;

    @Setup
    public void setUp() {
      page = newPage();
      changes = new WALPageChangesPortion(page.capacity());
      modifiedOffset = 53;
      changes.setIntValue(page, 0x12345678, modifiedOffset);
      changes.setByteValue(page, (byte) 0x7f, 63);
    }
  }

  @State(Scope.Thread)
  public static class IntRead {

    public enum Location {
      MODIFIED, UNTOUCHED, CLEAN_SAME_CHUNK, CLEAN_CROSS_CHUNK, MIXED_CROSS_CHUNK
    }

    @Param
    public Location location;

    ByteBuffer page;
    WALPageChangesPortion changes;
    int offset;

    @Setup
    public void setUp() {
      var modified = new ModifiedPage();
      modified.setUp();
      page = modified.page;
      changes = switch (location) {
        case CLEAN_SAME_CHUNK, CLEAN_CROSS_CHUNK -> new WALPageChangesPortion(page.capacity());
        default -> modified.changes;
      };
      offset = switch (location) {
        case MODIFIED, CLEAN_SAME_CHUNK -> modified.modifiedOffset;
        case UNTOUCHED -> 69;
        case CLEAN_CROSS_CHUNK, MIXED_CROSS_CHUNK -> 61;
      };
    }
  }

  @Benchmark
  public byte directByte(ModifiedPage state) {
    return state.changes.getByteValue(state.page, state.modifiedOffset);
  }

  @Benchmark
  public byte copyByte(ModifiedPage state) {
    return state.changes.getBinaryValue(state.page, state.modifiedOffset, 1)[0];
  }

  @Benchmark
  public int directInt(IntRead state) {
    return state.changes.getIntValue(state.page, state.offset);
  }

  @Benchmark
  public int copyInt(IntRead state) {
    // getBinaryValue allocates the same array and calls the same readData method as the
    // copy-based int getter. Decode the result with the same serializer.
    var bytes = state.changes.getBinaryValue(state.page, state.offset, Integer.BYTES);
    return IntegerSerializer.deserializeNative(bytes, 0);
  }

  private static ByteBuffer newPage() {
    var bytes = new byte[8 * WALPageChangesPortion.PORTION_BYTES];
    new Random(1824).nextBytes(bytes);
    return ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder()).put(0, bytes);
  }
}
