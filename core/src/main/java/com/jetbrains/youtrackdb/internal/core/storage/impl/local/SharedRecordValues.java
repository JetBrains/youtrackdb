package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import javax.annotation.Nullable;

/** Decoded properties that belong to the same stored bytes. */
public interface SharedRecordValues {

  record Item(String name, @Nullable Object value, @Nullable PropertyTypeInternal type) {
    public Item {
      Objects.requireNonNull(name);
      if (value == null) {
        type = null;
      } else if (!matchesSharedType(value, type)) {
        throw new IllegalArgumentException("Unsupported shared value for type " + type);
      }
    }

    private static boolean matchesSharedType(Object value, @Nullable PropertyTypeInternal type) {
      return switch (type) {
        case STRING -> value instanceof String;
        case BOOLEAN -> value instanceof Boolean;
        case BYTE -> value instanceof Byte;
        case SHORT -> value instanceof Short;
        case INTEGER -> value instanceof Integer;
        case LONG -> value instanceof Long;
        case FLOAT -> value instanceof Float;
        case DOUBLE -> value instanceof Double;
        case DECIMAL -> value.getClass() == BigDecimal.class;
        case LINK -> value instanceof RecordId id && id.isPersistent();
        case null, default -> false;
      };
    }
  }

  @Nullable Item get(String name);

  boolean isEmpty();

  /** Returns the weight already charged for this holder, including the advance. */
  int chargedWeight();

  /**
   * Adds a shareable value. The callback must charge the additional weight before returning.
   * The callback must not add to the same holder.
   */
  void add(Item item, IntConsumer chargeMore);

  static SharedRecordValues empty() {
    return new HashSharedRecordValues();
  }
}

final class HashSharedRecordValues implements SharedRecordValues {

  static final int ADVANCE = 128;

  private volatile ConcurrentHashMap<String, Item> items;
  private int estimate;
  private volatile int charged = ADVANCE;

  @Override
  public @Nullable Item get(String name) {
    var map = items;
    return map == null ? null : map.get(name);
  }

  @Override
  public boolean isEmpty() {
    return items == null;
  }

  @Override
  public int chargedWeight() {
    return charged;
  }

  @Override
  public synchronized void add(Item item, IntConsumer chargeMore) {
    if (get(item.name()) != null) {
      return;
    }
    int next = Math.toIntExact(estimate + estimateItem(item));
    if (next > charged) {
      // Hold the same lock through charging and publication for all names in this record.
      chargeMore.accept(next - charged);
      charged = next;
    }
    var map = items;
    if (map == null) {
      // Empty entries allocate only the holder. Publish the map with its first item in place.
      map = new ConcurrentHashMap<>();
      map.put(item.name(), item);
      items = map;
    } else {
      map.put(item.name(), item);
    }
    estimate = next;
  }

  private static long estimateItem(Item item) {
    long payload = switch (item.type()) {
      case STRING -> 2L * ((String) item.value()).length();
      // The signed unscaled integer needs one sign bit in addition to its bit length.
      case DECIMAL ->
          Integer.BYTES + 1L + ((BigDecimal) item.value()).unscaledValue().bitLength() / 8;
      case null -> 0;
      // The fixed part already covers values with a fixed payload size.
      case BOOLEAN, BYTE, SHORT, INTEGER, LONG, FLOAT, DOUBLE, LINK -> 0;
      default -> throw new IllegalArgumentException("Unsupported shared value");
    };
    return 32 + 2L * item.name().length() + payload;
  }
}
