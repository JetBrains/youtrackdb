package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Opens the two birth completion boundaries of one storage to a test.
 *
 * <p>Storage birth is the creation of a new storage image. Genesis is the creation of the initial
 * database metadata. A durability barrier forces earlier writes to durable media before later
 * work. The creation path runs genesis, then the durability barrier, and then the activation.
 *
 * <p>A test needs both boundaries to build the on-disk image of a crash at each boundary. The two
 * boundaries live inside one final method of the storage, so no subclass can reach them. This
 * class therefore exposes the package-private observer seam of the storage to a test of another
 * package.
 */
public final class StorageBirthTestSupport {

  private StorageBirthTestSupport() {
  }

  /** Appends explicit stale legacy evidence without invoking the live registration path. */
  public static void seedNameIdMap(WOWCache cache, String name, int id, String physical)
      throws Exception {
    var entryClass = Class.forName(
        "com.jetbrains.youtrackdb.internal.core.storage.cache.local.NameFileIdEntry");
    var constructor = entryClass.getDeclaredConstructor(String.class, int.class, String.class);
    constructor.setAccessible(true);
    var writer = WOWCache.class.getDeclaredMethod("writeNameIdEntry",
        java.nio.channels.FileChannel.class, entryClass, boolean.class);
    writer.setAccessible(true);
    try (var channel = java.nio.channels.FileChannel.open(
        cache.getRootDirectory().resolve("name_id_map_v3.cm"),
        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.READ,
        java.nio.file.StandardOpenOption.WRITE)) {
      writer.invoke(cache, channel, constructor.newInstance(name, id, physical), false);
    }
  }

  /** Rejects even transient session-map access until the caller closes this scope. */
  public static AutoCloseable poisonSessionMaps(WOWCache cache) throws Exception {
    var fields = new java.lang.reflect.Field[2];
    var originals = new Object[2];
    var names = new String[] {"nameIdMap", "idNameMap"};
    for (int i = 0; i < fields.length; i++) {
      var field = WOWCache.class.getDeclaredField(names[i]);
      field.setAccessible(true);
      fields[i] = field;
      originals[i] = field.get(cache);
      field.set(cache, org.mockito.Mockito.mock(field.getType(), invocation -> {
        throw new AssertionError("Unexpected session-map access: " + invocation.getMethod());
      }));
    }
    return () -> {
      for (int i = 0; i < fields.length; i++) {
        fields[i].set(cache, originals[i]);
      }
    };
  }

  /** Selects one birth layout for one manager and database on the current thread. */
  public static AutoCloseable selectBirthFormat(
      com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl manager,
      String databaseName,
      com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat format) {
    return AbstractStorage.useBirthFormatForCurrentThread(
        (com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded) manager.internal,
        databaseName, format);
  }

  /**
   * Installs two observers of one storage birth on the current thread.
   *
   * @param afterGenesis  runs after genesis finished and before the durability barrier starts
   * @param afterBarrier  runs after the durability barrier finished and before the activation
   * @return the scope that removes both observers again
   */
  public static AutoCloseable observeBirthCompletion(
      final Consumer<AbstractStorage> afterGenesis,
      final Consumer<AbstractStorage> afterBarrier) {
    Objects.requireNonNull(afterGenesis, "afterGenesis");
    Objects.requireNonNull(afterBarrier, "afterBarrier");
    return AbstractStorage.useBirthCompletionObserverForCurrentThread(
        new AbstractStorage.BirthCompletionObserver() {

          @Override
          public void afterGenesisBeforeBarrier(final AbstractStorage storage) {
            afterGenesis.accept(storage);
          }

          @Override
          public void afterBarrierBeforeActivation(final AbstractStorage storage) {
            afterBarrier.accept(storage);
          }
        });
  }
}
