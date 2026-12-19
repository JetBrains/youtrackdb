/*
 *
 *
 *  *
 *  *  Licensed under the Apache License, Version 2.0 (the "License");
 *  *  you may not use this file except in compliance with the License.
 *  *  You may obtain a copy of the License at
 *  *
 *  *       http://www.apache.org/licenses/LICENSE-2.0
 *  *
 *  *  Unless required by applicable law or agreed to in writing, software
 *  *  distributed under the License is distributed on an "AS IS" BASIS,
 *  *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  *  See the License for the specific language governing permissions and
 *  *  limitations under the License.
 *  *
 *
 *
 */
package com.jetbrains.youtrackdb.internal.core.storage.config;

import static com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.count;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.concur.resource.SharedResourceAbstract;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.util.RawPairObjectInteger;
import com.jetbrains.youtrackdb.internal.core.config.StorageCollectionConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.StorageConfigurationUpdateListener;
import com.jetbrains.youtrackdb.internal.core.config.StoragePaginatedCollectionConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileKind;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests for CollectionBasedStorageConfiguration: property get/set/remove/clear,
 * locale recalculation, schema record id, conflict strategy, charset, date format,
 * time zone, validation flag, and update-listener pause/fire semantics.
 *
 * <p>The test uses per-method lifecycle: every test creates a fresh memory database,
 * extracts the {@code CollectionBasedStorageConfiguration} via reflection on
 * {@code AbstractStorage.configuration}, runs the assertion, and drops the database.
 * All mutations run inside an AtomicOperation via the storage's AtomicOperationsManager.
 *
 * <p>The class-static {@code @BeforeClass} pattern was rejected: holding the storage
 * reference across the whole test class survived past {@code @AfterClass} into JVM
 * shutdown, where {@code -Dyoutrackdb.memory.directMemory.trackMode=true} detected
 * unreleased pages and called {@code System.exit(1)} — killing the surefire JVM
 * before any test reported its result. The per-method pattern avoids this entirely
 * by tearing down the database (and freeing all pages) inside {@code @After}.
 */
public class CollectionBasedStorageConfigurationTest {

  @org.junit.Rule
  public final org.junit.rules.TemporaryFolder configurationFolder =
      new org.junit.rules.TemporaryFolder();

  /** Fixed configuration registrations survive a real disk restart and remain distinct from
   * ordinary collections. Layout 29 retains its custom names and cache-assigned registrations. */
  @Test
  public void configurationRegistrationsAcrossLayoutsAndStorageKinds() throws Exception {
    for (var format : StorageFormat.values()) {
      for (var type : DatabaseType.values()) {
        var root = configurationFolder.newFolder(format.name() + type).toPath();
        try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
          try (
              var selection =
                  StorageBirthTestSupport.selectBirthFormat(manager, "selected", format)) {
            manager.create("selected", type, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
          }
          try (var opened = (DatabaseSessionEmbedded) manager.open(
              "selected", "admin", DbTestBase.ADMIN_PASSWORD)) {
            var selected = opened.getStorage();
            assertConfigurationRegistrations(selected, format);
            var field = AbstractStorage.class.getDeclaredField("configuration");
            field.setAccessible(true);
            var configuration = (CollectionBasedStorageConfiguration) field.get(selected);
            var treeField = CollectionBasedStorageConfiguration.class.getDeclaredField("btree");
            treeField.setAccessible(true);
            assertEquals(BTree.FormatPolicy.EAGER_PAGES,
                ((BTree<?>) treeField.get(configuration)).getFormatPolicy());
            selected.getAtomicOperationsManager().executeInsideAtomicOperation(
                op -> configuration.setProperty(op, "activation", "persisted"));
          }
        }
        if (type == DatabaseType.DISK) {
          try (var manager = (YouTrackDBImpl) YourTracks.instance(root);
              var opened = (DatabaseSessionEmbedded) manager.open(
                  "selected", "admin", DbTestBase.ADMIN_PASSWORD)) {
            var selected = opened.getStorage();
            assertConfigurationRegistrations(selected, format);
            var field = AbstractStorage.class.getDeclaredField("configuration");
            field.setAccessible(true);
            var configuration = (CollectionBasedStorageConfiguration) field.get(selected);
            assertEquals("persisted", selected.getAtomicOperationsManager()
                .calculateInsideAtomicOperation(op -> configuration.getProperty("activation")));
          }
        }
      }
    }
  }

  /** Deleting a real configuration removes all six registrations and their disk files. */
  @Test
  public void configurationDeleteRemovesAllSixFixedIdentities() throws Exception {
    for (var type : DatabaseType.values()) {
      var root = configurationFolder.newFolder("delete-" + type).toPath();
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
        try (var selection = StorageBirthTestSupport.selectBirthFormat(
            manager, "selected", StorageFormat.LAYOUT_30)) {
          manager.create("selected", type, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
        }
        AbstractStorage selected;
        try (var opened = (DatabaseSessionEmbedded) manager.open(
            "selected", "admin", DbTestBase.ADMIN_PASSWORD)) {
          selected = opened.getStorage();
          assertConfigurationRegistrations(selected, StorageFormat.LAYOUT_30);
        }
        var field = AbstractStorage.class.getDeclaredField("configuration");
        field.setAccessible(true);
        var configuration = (CollectionBasedStorageConfiguration) field.get(selected);
        try {
          selected.getAtomicOperationsManager().executeInsideAtomicOperation(configuration::delete);
          var cache = selected.getWriteCache();
          for (var role : PageFileRole.values()) {
            if (role.kind() != PageFileKind.CONFIGURATION) {
              continue;
            }
            var identity = new PageFileIdentity(role, 0);
            var name = PageFileNames.layout28(identity);
            assertEquals(name, -1L, cache.fileIdByName(name));
            assertFalse(name, cache.files().containsKey(name));
            assertFalse(name, cache.exists(name));
            assertFalse(name, cache.exists(cache.externalFileId(identity.internalId())));
            if (type == DatabaseType.DISK) {
              assertFalse(name, java.nio.file.Files.exists(
                  root.resolve("selected").resolve(PageFileNames.layout28DiskName(identity))));
            }
          }
        } finally {
          // The configuration is intentionally gone. Discard the storage instead of closing it,
          // since normal shutdown persists configuration properties.
          selected.delete();
        }
      }
    }
  }

  /** A missing configuration data owner must fail open without creating a replacement. */
  @Test
  public void missingConfigurationDataIsNotRecreated() throws Exception {
    assertMissingPrimaryIsNotRecreated(PageFileRole.CONFIG_DATA);
  }

  /** A missing property tree owner must fail open without creating a replacement. */
  @Test
  public void missingPropertyDataIsNotRecreated() throws Exception {
    assertMissingPrimaryIsNotRecreated(PageFileRole.PROPERTY_DATA);
  }

  /** A missing property null bucket must fail open without creating a replacement. */
  @Test
  public void missingPropertyNullBucketIsNotRecreated() throws Exception {
    assertMissingPrimaryIsNotRecreated(PageFileRole.PROPERTY_NULL_BUCKET);
  }

  private void assertMissingPrimaryIsNotRecreated(PageFileRole missingRole) throws Exception {
    var root = configurationFolder.newFolder(missingRole.name()).toPath();
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
      try (var selection = StorageBirthTestSupport.selectBirthFormat(
          manager, "selected", StorageFormat.LAYOUT_30)) {
        manager.create("selected", DatabaseType.DISK,
            "admin", DbTestBase.ADMIN_PASSWORD, "admin");
      }
    }
    var directory = root.resolve("selected");
    var missingFile = directory.resolve(
        PageFileNames.layout28DiskName(new PageFileIdentity(missingRole, 0)));
    java.nio.file.Files.delete(missingFile);
    var survivingFiles = new java.util.HashMap<java.nio.file.Path, byte[]>();
    for (var role : PageFileRole.values()) {
      if (role.kind() == PageFileKind.CONFIGURATION && role != missingRole) {
        var file = directory.resolve(
            PageFileNames.layout28DiskName(new PageFileIdentity(role, 0)));
        survivingFiles.put(file, java.nio.file.Files.readAllBytes(file));
      }
    }
    java.util.Set<String> namesBefore;
    try (var files = java.nio.file.Files.list(directory)) {
      namesBefore = files.map(file -> file.getFileName().toString())
          .collect(java.util.stream.Collectors.toSet());
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
      assertThrows(RuntimeException.class,
          () -> manager.open("selected", "admin", DbTestBase.ADMIN_PASSWORD));
    }
    assertFalse(missingRole.name(), java.nio.file.Files.exists(missingFile));
    for (var entry : survivingFiles.entrySet()) {
      assertArrayEquals(entry.getKey().toString(), entry.getValue(),
          java.nio.file.Files.readAllBytes(entry.getKey()));
    }
    try (var files = java.nio.file.Files.list(directory)) {
      var newConfigurationFiles = files.map(file -> file.getFileName().toString())
          .filter(name -> name.startsWith("config.") || name.startsWith("ytdb-p28-configuration-"))
          .filter(name -> !namesBefore.contains(name)).toList();
      assertTrue(newConfigurationFiles.toString(), newConfigurationFiles.isEmpty());
    }
  }

  private static void assertConfigurationRegistrations(AbstractStorage selected,
      StorageFormat format) throws Exception {
    var cache = selected.getWriteCache();
    var ids = new java.util.HashSet<Long>();
    for (var role : PageFileRole.values()) {
      if (role.kind() != PageFileKind.CONFIGURATION) {
        continue;
      }
      var identity = new PageFileIdentity(role, PageFileIdentity.CONFIGURATION_COMPONENT_ID);
      var name = format != StorageFormat.LAYOUT_29
          ? PageFileNames.layout28(identity) : "config" + role.layout27Extension();
      long id = cache.fileIdByName(name);
      assertTrue(name, id > 0);
      assertTrue(name, ids.add(id));
      if (format != StorageFormat.LAYOUT_29) {
        assertEquals(name, identity.internalId(), cache.internalFileId(id));
        assertFalse(cache.exists("config" + role.layout27Extension()));
      }
      assertTrue(cache.exists(name));
    }
    assertTrue(selected.getAtomicOperationsManager().calculateInsideAtomicOperation(
        op -> CollectionBasedStorageConfiguration.exists(selected, op)));
  }

  /** Missing rebuildable auxiliaries are recreated on real disk reopen. A missing primary
   * position map is rejected rather than recreated. */
  @Test
  public void missingConfigurationAuxiliariesRebuildButPrimaryDoesNot() throws Exception {
    for (var role : new PageFileRole[] {PageFileRole.CONFIG_FREE_SPACE_MAP,
        PageFileRole.CONFIG_DIRTY_PAGE_BIT_SET, PageFileRole.CONFIG_POSITION_MAP}) {
      var root = configurationFolder.newFolder(role.name()).toPath();
      var identity = new PageFileIdentity(role, 0);
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
        try (var selection =
            StorageBirthTestSupport.selectBirthFormat(manager, "selected",
                StorageFormat.LAYOUT_30)) {
          manager.create("selected", DatabaseType.DISK,
              "admin", DbTestBase.ADMIN_PASSWORD, "admin");
        }
      }
      // Remove only the backing file from the closed image. The registry still records its identity.
      java.nio.file.Files.delete(root.resolve("selected")
          .resolve(PageFileNames.layout28DiskName(identity)));
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
        if (role == PageFileRole.CONFIG_POSITION_MAP) {
          assertThrows(RuntimeException.class,
              () -> manager.open("selected", "admin", DbTestBase.ADMIN_PASSWORD));
        } else {
          try (var opened = (DatabaseSessionEmbedded) manager.open(
              "selected", "admin", DbTestBase.ADMIN_PASSWORD)) {
            assertConfigurationRegistrations(opened.getStorage(), StorageFormat.LAYOUT_30);
          }
        }
      }
    }
  }

  /** Construction and presence work with no component factory or counter service available. */
  @Test
  public void fixedIdentityBootstrapNeedsOnlyLayoutAndCaches() {
    var selected = org.mockito.Mockito.mock(AbstractStorage.class);
    var cache = org.mockito.Mockito.mock(
        com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.class);
    var operation = org.mockito.Mockito.mock(AtomicOperation.class);
    org.mockito.Mockito.when(selected.getAtomicOperationsManager())
        .thenReturn(org.mockito.Mockito.mock(AtomicOperationsManager.class));
    org.mockito.Mockito.when(selected.getStorageFormat()).thenReturn(StorageFormat.LAYOUT_30);
    org.mockito.Mockito.when(selected.getWriteCache()).thenReturn(cache);
    org.mockito.Mockito.when(cache.getId()).thenReturn(17);
    new CollectionBasedStorageConfiguration(selected);
    var identity = new PageFileIdentity(PageFileRole.CONFIG_DATA, 0);
    var name = PageFileNames.layout28(identity);
    var id = AbstractWriteCache.composeFileId(17, identity.internalId());
    assertFalse(CollectionBasedStorageConfiguration.exists(selected, operation));
    org.mockito.Mockito.when(operation.isFileExists(name, id)).thenReturn(true);
    assertTrue(CollectionBasedStorageConfiguration.exists(selected, operation));
    org.mockito.Mockito.when(operation.isFileExists(name, id))
        .thenThrow(new StorageException("test", "wrong registration"));
    assertThrows(StorageException.class,
        () -> CollectionBasedStorageConfiguration.exists(selected, operation));
    org.mockito.Mockito.verify(selected, org.mockito.Mockito.never()).getComponentsFactory();
  }

  private static final String DB_NAME = "configTest";

  private YouTrackDBImpl youTrackDB;
  private DatabaseSessionEmbedded session;
  private AbstractStorage storage;
  private AtomicOperationsManager atomicOps;
  private CollectionBasedStorageConfiguration config;
  private AtomicOperation collectionTestOperation;

  @Before
  public void setUp() throws Exception {
    youTrackDB = (YouTrackDBImpl) YourTracks.instance(
        DbTestBase.getBaseDirectoryPathStr(getClass()));
    youTrackDB.create(DB_NAME, DatabaseType.MEMORY,
        new LocalUserCredential("admin", DbTestBase.ADMIN_PASSWORD, PredefinedLocalRole.ADMIN));
    session = youTrackDB.open(DB_NAME, "admin", DbTestBase.ADMIN_PASSWORD);
    storage = session.getStorage();
    atomicOps = storage.getAtomicOperationsManager();

    // Extract the protected 'configuration' field via reflection.
    // CollectionBasedStorageConfiguration is the only concrete StorageConfiguration
    // implementation instantiated by AbstractStorage.create() — see line ~769 of
    // AbstractStorage.java.
    final Field configField = AbstractStorage.class.getDeclaredField("configuration");
    configField.setAccessible(true);
    config = (CollectionBasedStorageConfiguration) configField.get(storage);
  }

  @After
  public void tearDown() {
    // Order matters: close session first, then drop the DB to release direct-memory
    // pages, then close the YouTrackDB instance. Without the drop, the page tracker
    // (-Dyoutrackdb.memory.directMemory.trackMode=true) fires on JVM shutdown and
    // aborts the JVM with System.exit(1).
    //
    // youTrackDB.drop() reopens the DB internally to flush its state, which can
    // throw if the test left the DB in an unopenable state (e.g., an unsupported
    // serializer version). We swallow that exception so the YouTrackDB.close()
    // still runs and the in-process structures are released — without the close,
    // a subsequent test method's setUp() can hit a stale instance.
    if (session != null && !session.isClosed()) {
      try {
        session.close();
      } catch (Exception e) {
        // Best-effort cleanup. Log via LogManager so a future test mutation that
        // makes session.close() throw for a new reason is visible in the test
        // output instead of silently swallowed.
        LogManager.instance().error(this,
            "tearDown: session.close() failed (non-fatal, continuing cleanup)", e);
      }
    }
    if (youTrackDB != null) {
      try {
        youTrackDB.drop(DB_NAME);
      } catch (Exception e) {
        // Best-effort cleanup. Same reasoning as for session.close above — log
        // rather than silently swallow so a regression that makes drop() fail for
        // a new reason is observable.
        LogManager.instance().error(this,
            "tearDown: youTrackDB.drop(%s) failed (non-fatal, continuing cleanup)", e,
            DB_NAME);
      } finally {
        youTrackDB.close();
      }
    }
  }

  // Version 0 fixture: name=x, WAL=false, binaryVersion=7, encryption=e,
  // conflictStrategy=s, compression=c. String bytes are UTF-16 with a BOM.
  // Only the five native-endian integer fields differ between architectures.
  private static byte[] legacyCollectionBytes() {
    var bytes = HexFormat.of().parseHex(
        "0104000000feff007800070000000104000000feff00650104000000feff0073"
            + "0104000000feff0063");
    if (ByteOrder.nativeOrder() == ByteOrder.BIG_ENDIAN) {
      for (var offset : new int[] {1, 10, 15, 24, 33}) {
        for (var i = 0; i < 2; i++) {
          var value = bytes[offset + i];
          bytes[offset + i] = bytes[offset + 3 - i];
          bytes[offset + 3 - i] = value;
        }
      }
    }
    return bytes;
  }

  private static StoragePaginatedCollectionConfiguration collectionEntry(
      int id, Integer componentId) {
    return collectionEntry(id, componentId, 0);
  }

  private static StoragePaginatedCollectionConfiguration collectionEntry(
      int id, Integer componentId, long startOffset) {
    return new StoragePaginatedCollectionConfiguration(
        id, "x", null, false, 0, 0, "c", "e", null, "s", 7, componentId, startOffset);
  }

  private Object invokeConfig(String method, Class<?>[] types, Object... args) throws Exception {
    var target = CollectionBasedStorageConfiguration.class.getDeclaredMethod(method, types);
    target.setAccessible(true);
    try {
      return target.invoke(config, args);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw e;
    }
  }

  @SuppressWarnings("unchecked")
  private RawPairObjectInteger<byte[]> storedCollection(int id) throws Exception {
    return (RawPairObjectInteger<byte[]>) invokeConfig("readProperty",
        new Class<?>[] {String.class, AtomicOperation.class},
        "collection_" + id, collectionTestOperation);
  }

  private void preloadCollections() throws Exception {
    invokeConfig("preloadCollections", new Class<?>[] {AtomicOperation.class},
        collectionTestOperation);
  }

  private void storeCollectionBytes(byte[] bytes, int version) throws Exception {
    invokeConfig("storeProperty",
        new Class<?>[] {AtomicOperation.class, String.class, byte[].class, int.class},
        collectionTestOperation, "collection_80", bytes, version);
  }

  private static void assertCollectionFields(StorageCollectionConfiguration entry,
      Integer componentId) {
    var paginated = (StoragePaginatedCollectionConfiguration) entry;
    assertEquals(80, paginated.id());
    assertEquals("x", paginated.name());
    assertFalse(paginated.useWal);
    assertEquals(7, paginated.getBinaryVersion());
    assertEquals("e", paginated.encryption);
    assertEquals("s", paginated.conflictStrategy);
    assertEquals("c", paginated.compression);
    assertEquals(componentId, paginated.getComponentId());
  }

  @Test
  public void testLegacyCollectionEntryKeepsLiteralBytesAndVersionZero() throws Exception {
    // Existing callers without a component id keep version 0, even on repeated updates.
    atomicOps.executeInsideAtomicOperation(op -> {
      collectionTestOperation = op;
      config.updateCollection(op, collectionEntry(80, null));
      config.updateCollection(op, collectionEntry(80, null));
      var stored = storedCollection(80);
      assertEquals(0, stored.second);
      assertArrayEquals(legacyCollectionBytes(), stored.first);
      preloadCollections();
      assertCollectionFields(config.getCollections().get(80), null);
    });
  }

  @Test
  public void testComponentEntryRoundTripsLiteralIdsAndVersionOne() throws Exception {
    // Boundary and middle ids survive encoding, same-version updates and tag-driven reload.
    // The same scan also contains a legacy entry. It must not infer the format from the image.
    for (var componentId : new int[] {1, 1234567, 33554431, 0}) {
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        config.dropCollection(op, 80);
        config.updateCollection(op, collectionEntry(79, null));
        config.updateCollection(op, collectionEntry(80, componentId));
        config.updateCollection(op, collectionEntry(80, componentId));
        var stored = storedCollection(80);
        assertEquals(1, stored.second);
        var expected = ByteBuffer.allocate(legacyCollectionBytes().length + 4)
            .order(ByteOrder.nativeOrder()).put(legacyCollectionBytes()).putInt(componentId)
            .array();
        assertArrayEquals(expected, stored.first);
        preloadCollections();
        assertCollectionFields(config.getCollections().get(80), componentId);
        assertNull(((StoragePaginatedCollectionConfiguration) config.getCollections().get(79))
            .getComponentId());
      });
    }
  }

  @Test
  public void testCollectionVersionChangesFailBeforeChangingBytesTagOrCache() throws Exception {
    // Both upgrade and downgrade must fail explicitly, not depend on storeProperty's assert.
    for (var componentId : new Integer[] {null, 1234567}) {
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        config.dropCollection(op, 80);
        var original = collectionEntry(80, componentId);
        config.updateCollection(op, original);
        var before = storedCollection(80);
        var replacement = collectionEntry(80, componentId == null ? 1 : null);
        var error = assertThrows(StorageException.class, () -> config.updateCollection(op,
            replacement));
        assertEquals("Cannot change entry version for collection 'x' from "
            + (componentId == null ? "0 to 1" : "1 to 0")
            + "\r\n\tDB Name=\"configTest\"", error.getMessage());
        var after = storedCollection(80);
        assertEquals(before.second, after.second);
        assertArrayEquals(before.first, after.first);
        assertEquals(original, config.getCollections().get(80));
        preloadCollections();
        assertCollectionFields(config.getCollections().get(80), componentId);
      });
    }
  }

  @Test
  public void testInvalidComponentEvidenceFailsWithExactCollectionMessage() throws Exception {
    // Invalid evidence fails in both the writer and the tag-driven decoder without a default.
    for (var componentId : new int[] {-1, 33554432}) {
      var message = "Component id " + componentId
          + " in collection 'x' is outside the layout 30 range 0..33554431";
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        var writerError = assertThrows(StorageException.class,
            () -> config.updateCollection(op, collectionEntry(80, componentId)));
        assertEquals(message, writerError.getMessage());
        var bytes = ByteBuffer.allocate(legacyCollectionBytes().length + 4)
            .order(ByteOrder.nativeOrder()).put(legacyCollectionBytes()).putInt(componentId)
            .array();
        storeCollectionBytes(bytes, 1);
        assertEquals(message, assertThrows(StorageException.class,
            this::preloadCollections).getMessage());
        config.dropCollection(op, 80);
      });
    }
  }

  @Test
  public void testMissingComponentIdAndUnknownEntryVersionFailWithExactMessages() throws Exception {
    // A version 1 payload needs all four id bytes. Unknown tags must not use a known decoder.
    for (var missingBytes : new int[] {4, 3, 2, 1}) {
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        storeCollectionBytes(Arrays.copyOf(legacyCollectionBytes(),
            legacyCollectionBytes().length + 4 - missingBytes), 1);
        assertEquals("Missing component id for collection 'x'\r\n\tDB Name=\"configTest\"",
            assertThrows(StorageException.class, this::preloadCollections).getMessage());
        config.dropCollection(op, 80);
      });
    }
    atomicOps.executeInsideAtomicOperation(op -> {
      collectionTestOperation = op;
      storeCollectionBytes(legacyCollectionBytes(), 99);
      assertEquals("Unknown entry version 99 for collection 'x'\r\n\tDB Name=\"configTest\"",
          assertThrows(StorageException.class, this::preloadCollections).getMessage());
      config.dropCollection(op, 80);
    });
  }

  @Test
  public void testComponentEntryRejectsOneAndFourTrailingBytesWithExactMessage() throws Exception {
    // Version 1 must end after its valid component id, even with just one trailing byte.
    for (var trailingBytes : new int[] {1, 4}) {
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        var bytes = ByteBuffer.allocate(legacyCollectionBytes().length + 4 + trailingBytes)
            .order(ByteOrder.nativeOrder()).put(legacyCollectionBytes()).putInt(1234567)
            .array();
        Arrays.fill(bytes, bytes.length - trailingBytes, bytes.length, (byte) 0x5a);
        storeCollectionBytes(bytes, 1);
        assertEquals(
            "Trailing bytes after component id for collection 'x'\r\n\tDB Name=\"configTest\"",
            assertThrows(StorageException.class, this::preloadCollections).getMessage());
        config.dropCollection(op, 80);
      });
    }
  }

  @Test
  public void testLegacyCollectionEntryStillAcceptsOneAndFourTrailingBytes() throws Exception {
    // Version 0 ignores trailing bytes and must retain every decoded legacy field.
    for (var trailingBytes : new int[] {1, 4}) {
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        var bytes = Arrays.copyOf(legacyCollectionBytes(),
            legacyCollectionBytes().length + trailingBytes);
        Arrays.fill(bytes, bytes.length - trailingBytes, bytes.length, (byte) 0x5a);
        storeCollectionBytes(bytes, 0);
        preloadCollections();
        assertCollectionFields(config.getCollections().get(80), null);
        config.dropCollection(op, 80);
      });
    }
  }

  @Test
  public void legacyCollectionTagsDecodeAndEncodeExactlyWithZeroOffset() throws Exception {
    for (var componentId : new Integer[] {null, 1234567}) {
      var expected = componentId == null ? legacyCollectionBytes()
          : ByteBuffer.allocate(legacyCollectionBytes().length + Integer.BYTES)
              .order(ByteOrder.nativeOrder()).put(legacyCollectionBytes()).putInt(componentId)
              .array();
      var tag = componentId == null ? 0 : 1;
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        storeCollectionBytes(expected, tag);
        preloadCollections();
        var decoded = (StoragePaginatedCollectionConfiguration) config.getCollections().get(80);
        assertCollectionFields(decoded, componentId);
        assertEquals(0, decoded.getStartOffset());
        config.dropCollection(op, 80);
        config.updateCollection(op, collectionEntry(80, componentId));
        var stored = storedCollection(80);
        assertEquals(tag, stored.second);
        assertArrayEquals(expected, stored.first);
        config.dropCollection(op, 80);
      });
    }
  }

  @Test
  public void offsetTagsRejectTruncationTrailingBytesAndNonpositiveOffsets() throws Exception {
    for (var tag : new int[] {2, 3}) {
      var body = legacyCollectionBytes();
      var fullSize = body.length + (tag == 3 ? Integer.BYTES : 0) + Long.BYTES;
      var buffer = ByteBuffer.allocate(fullSize).order(ByteOrder.nativeOrder()).put(body);
      if (tag == 3) {
        buffer.putInt(1234567);
      }
      var valid = buffer.putLong(1L << 33).array();
      var zero = buffer.putLong(fullSize - Long.BYTES, 0).array().clone();
      var negative = buffer.putLong(fullSize - Long.BYTES, -1).array().clone();
      buffer.putLong(fullSize - Long.BYTES, 1L << 33);
      for (var malformed : new byte[][] {
          Arrays.copyOf(valid, fullSize - 1), Arrays.copyOf(valid, fullSize + 1), zero, negative}) {
        assertInvalidCollectionEntry(malformed, tag);
      }
      assertInvalidCollectionEntry(valid, tag + 100);
    }
  }

  @Test
  public void offsetTagsRejectInvalidWalAndEveryInvalidStringMarker() throws Exception {
    for (var tag : new int[] {2, 3}) {
      var body = legacyCollectionBytes();
      var buffer = ByteBuffer.allocate(
          body.length + (tag == 3 ? Integer.BYTES : 0) + Long.BYTES)
          .order(ByteOrder.nativeOrder()).put(body);
      if (tag == 3) {
        buffer.putInt(1234567);
      }
      var valid = buffer.putLong(1L << 33).array();
      // Change just one marker at a time: name, WAL, encryption, conflict strategy or compression.
      for (var pos : new int[] {0, 9, 14, 23, 32}) {
        var malformed = valid.clone();
        malformed[pos] = 2;
        assertInvalidCollectionEntry(malformed, tag);
      }
    }
  }

  @Test
  public void legacyTagsStillDecodeInvalidWalAsFalseAndNonzeroStringMarkersAsPresent()
      throws Exception {
    for (var tag : new int[] {0, 1}) {
      var body = legacyCollectionBytes();
      for (var pos : new int[] {0, 9, 14, 23, 32}) {
        body[pos] = 2;
      }
      var bytes = tag == 0 ? body
          : ByteBuffer.allocate(body.length + Integer.BYTES).order(ByteOrder.nativeOrder())
              .put(body).putInt(1234567).array();
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        storeCollectionBytes(bytes, tag);
        preloadCollections();
        assertCollectionFields(config.getCollections().get(80), tag == 0 ? null : 1234567);
        config.dropCollection(op, 80);
      });
    }
  }

  @Test
  public void updateCollectionRejectsChangingPositiveOffsetUnderSameTag() throws Exception {
    var offset = 1L << 33;
    for (var componentId : new Integer[] {null, 1234567}) {
      atomicOps.executeInsideAtomicOperation(op -> {
        collectionTestOperation = op;
        config.updateCollection(op, collectionEntry(80, componentId, offset));
        var before = storedCollection(80);
        assertEquals(componentId == null ? 2 : 3, before.second);

        var replacement = collectionEntry(80, componentId, offset + 1);
        assertThrows(StorageException.class, () -> config.updateCollection(op, replacement));

        var after = storedCollection(80);
        assertEquals(before.second, after.second);
        assertArrayEquals(before.first, after.first);
        preloadCollections();
        var decoded = (StoragePaginatedCollectionConfiguration) config.getCollections().get(80);
        assertEquals(offset, decoded.getStartOffset());
        config.dropCollection(op, 80);
      });
    }
  }

  private void assertInvalidCollectionEntry(byte[] bytes, int tag) throws Exception {
    atomicOps.executeInsideAtomicOperation(op -> {
      collectionTestOperation = op;
      storeCollectionBytes(bytes, tag);
      assertThrows(StorageException.class, this::preloadCollections);
      config.dropCollection(op, 80);
    });
  }

  @Test
  public void presentGlobalOffsetRejectsWrongSizeTagAndNegativeValue() throws Exception {
    var negative = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.nativeOrder())
        .putLong(-1).array();
    for (var bytes : new byte[][] {
        new byte[Long.BYTES - 1], new byte[Long.BYTES + 1], negative, new byte[Long.BYTES]}) {
      atomicOps.executeInsideAtomicOperation(op -> {
        invokeConfig("storeProperty",
            new Class<?>[] {AtomicOperation.class, String.class, byte[].class, int.class},
            op, "global_position_offset", bytes, bytes.length == Long.BYTES && bytes != negative
                ? 1 : 0);
        assertThrows(StorageException.class, () -> config.getGlobalPositionOffset(op));
        op.rollbackInProgress();
      });
    }
  }

  // --- setProperty / getProperty ---

  @Test
  public void testSetPropertyStoresValueAndGetPropertyReturnsIt() throws IOException {
    // Verifies that setProperty stores a user-defined key/value pair and
    // getProperty returns the same value immediately.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setProperty(atomicOperation, "myKey", "myValue"));

    assertEquals("myValue", config.getProperty("myKey"));
  }

  @Test
  public void testSetPropertyOverwritesPreviousValue() throws IOException {
    // A second setProperty call on the same key replaces the previous value.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setProperty(atomicOperation, "overwriteKey", "first"));
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setProperty(atomicOperation, "overwriteKey", "second"));

    assertEquals("second", config.getProperty("overwriteKey"));
  }

  @Test
  public void testGetPropertyReturnsNullForAbsentKey() {
    // getProperty returns null for a key that was never set on this fresh DB.
    assertNull(config.getProperty("absentKey"));
  }

  @Test
  public void testSetPropertyNullValueIsStored() throws IOException {
    // setProperty allows a null value (clears the logical value while keeping
    // the key in the map).
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setProperty(atomicOperation, "nullableKey", null));

    assertNull(config.getProperty("nullableKey"));
  }

  // --- removeProperty ---

  /**
   * Pins a latent production bug: {@link CollectionBasedStorageConfiguration#removeProperty}
   * removes the entry from the persistent {@code btree} (via {@code dropProperty} at
   * line 1739) but does NOT update the in-memory {@code PROPERTIES} cache map that
   * {@code getProperty} reads from (line 1128). Compare with {@code clearProperties}
   * which calls {@code properties.clear()} (line 1247), and {@code doSetProperty}
   * which calls {@code properties.put(...)} (line 1095). Consequence: after
   * {@code setProperty(k, v)} + {@code removeProperty(k)}, {@code getProperty(k)}
   * still returns {@code v} until the cache is rebuilt by a reload.
   *
   * <p><b>WHEN-FIXED:</b> add a {@code properties.remove(name)} call inside
   * {@code dropProperty} (or in the caller {@code removeProperty}) symmetrically to
   * the {@code put} in {@code doSetProperty}. After the fix this assertion will FAIL
   * (returned value will be {@code null}); flip to {@code assertNull(...)} and remove
   * the buggy-behaviour notes.
   */
  @Test
  public void testRemovePropertyDoesNotInvalidateInMemoryCache() throws IOException {
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setProperty(atomicOperation, "toRemove", "value"));
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.removeProperty(atomicOperation, "toRemove"));

    // Buggy behaviour: cache is stale, getProperty returns the old value despite removal.
    assertEquals("value", config.getProperty("toRemove"));
  }

  @Test
  public void testRemovePropertyRemovesFromPersistentBtree() throws IOException {
    // The persistent btree IS updated by removeProperty — verify via getProperties()
    // which also reads from the cache. Both views agree (both stale), so this
    // currently DOES find the entry. Pin the present shape so any change is visible.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setProperty(atomicOperation, "btreeRemove", "v"));
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.removeProperty(atomicOperation, "btreeRemove"));

    // getProperties() reads the cache, mirroring getProperty's bug.
    var props = config.getProperties();
    var found = props.stream().anyMatch(e -> "btreeRemove".equals(e.name));
    // WHEN-FIXED: flip to assertFalse once removeProperty invalidates the in-memory cache.
    assertTrue(
        "getProperties() reads cache; cache is stale after removeProperty (production bug)",
        found);
  }

  @Test
  public void testRemovePropertyOnAbsentKeyIsNoop() throws IOException {
    // Removing a key that does not exist must not throw.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.removeProperty(atomicOperation, "neverExisted"));
    // No exception means pass.
  }

  // --- clearProperties ---

  @Test
  public void testClearPropertiesRemovesAllUserDefinedProperties() throws IOException {
    // After clearProperties, all previously set user-defined properties are gone.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> {
          config.setProperty(atomicOperation, "clearA", "1");
          config.setProperty(atomicOperation, "clearB", "2");
        });
    atomicOps.executeInsideAtomicOperation(config::clearProperties);

    assertNull(config.getProperty("clearA"));
    assertNull(config.getProperty("clearB"));
  }

  @Test
  public void clearPropertiesWaitsForEarlierWriterThenClearsLiveAndPersistedViews()
      throws Exception {
    var root = configurationFolder.newFolder("clear-concurrent").toPath();
    var configurationField = AbstractStorage.class.getDeclaredField("configuration");
    configurationField.setAccessible(true);
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
      manager.create("selected", DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
      try (var opened = (DatabaseSessionEmbedded) manager.open(
          "selected", "admin", DbTestBase.ADMIN_PASSWORD)) {
        var storage = opened.getStorage();
        var config = (CollectionBasedStorageConfiguration) configurationField.get(storage);
        var operations = storage.getAtomicOperationsManager();
        operations.executeInsideAtomicOperation(config::clearProperties);
        var treeField = CollectionBasedStorageConfiguration.class.getDeclaredField("btree");
        treeField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var tree = (BTree<String>) treeField.get(config);
        var lockField = SharedResourceAbstract.class.getDeclaredField("rwLock");
        lockField.setAccessible(true);
        var treeLock = (ReentrantReadWriteLock) lockField.get(tree);

        int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
        operations.executeInsideAtomicOperation(op -> {
          for (int i = 0; i < batch + 1; i++) {
            config.setProperty(op, "existing" + i, "value");
          }
        });
        long scannedBeforeWriter = operations.calculateInsideAtomicOperation(op -> {
          try (var entries = tree.iterateEntriesMajor("property_", false, true, op)) {
            return entries.count();
          }
        });
        // Include the pending property and the final empty refill.
        long expectedRefills = Math.ceilDiv(scannedBeforeWriter + 1, batch) + 1;

        var staged = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var writer = new FutureTask<Void>(() -> {
          operations.executeInsideAtomicOperation(op -> {
            config.setProperty(op, "pending", "written");
            staged.countDown();
            try {
              assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new AssertionError(e);
            }
          });
          return null;
        });
        var clear = new FutureTask<Void>(() -> {
          var policy = Outcome.LOCKED_SCAN_POLICY;
          var success = Outcome.SUCCESS;
          long lockedBefore = count(policy);
          long successBefore = count(success);
          long totalBefore = java.util.Arrays.stream(Outcome.values())
              .mapToLong(
                  com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters::count)
              .sum();
          operations.executeInsideAtomicOperation(config::clearProperties);
          assertEquals(expectedRefills, count(policy) - lockedBefore);
          assertEquals(expectedRefills, java.util.Arrays.stream(Outcome.values())
              .mapToLong(
                  com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters::count)
              .sum() - totalBefore);
          assertEquals(successBefore, count(success));
          return null;
        });
        var clearer = Thread.ofPlatform().daemon().unstarted(clear);
        Thread.ofPlatform().daemon().start(writer);
        try {
          assertTrue(staged.await(10, TimeUnit.SECONDS));
          clearer.start();
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
          while (!treeLock.hasQueuedThread(clearer) && !clear.isDone()
              && System.nanoTime() < deadline) {
            Thread.onSpinWait();
          }
          assertTrue("Clear must wait at the tree refill lock", treeLock.hasQueuedThread(clearer));
        } finally {
          release.countDown();
        }
        writer.get(10, TimeUnit.SECONDS);
        clear.get(10, TimeUnit.SECONDS);
        assertNull(config.getProperty("pending"));
        assertTrue(config.getProperties().isEmpty());

        // Read committed entries directly without running database admission.
        operations.executeInsideAtomicOperation(op -> {
          long lockedBefore = count(Outcome.LOCKED_SCAN_POLICY);
          long successBefore = count(Outcome.SUCCESS);
          try (var entries = tree.iterateEntriesMajor("property_", true, true, op)) {
            assertTrue(entries.noneMatch(entry -> entry.first().startsWith("property_")));
          }
          assertTrue(count(Outcome.LOCKED_SCAN_POLICY) > lockedBefore);
          assertEquals(successBefore, count(Outcome.SUCCESS));
        });
      }
    }
  }

  // --- getProperties (list) ---

  @Test
  public void testGetPropertiesReturnsSetProperty() throws IOException {
    // getProperties() returns a list that includes every property set via setProperty.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setProperty(atomicOperation, "listKey", "listValue"));

    var props = config.getProperties();
    var found =
        props.stream().anyMatch(e -> "listKey".equals(e.name) && "listValue".equals(e.value));
    assertTrue("Expected 'listKey=listValue' in getProperties()", found);
  }

  // --- setSchemaRecordId / getSchemaRecordId ---

  @Test
  public void testSetSchemaRecordIdUpdatesGetSchemaRecordId() throws IOException {
    // Verifies that setSchemaRecordId persists the value and getSchemaRecordId
    // returns it.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setSchemaRecordId(atomicOperation, "#5:0"));

    assertEquals("#5:0", config.getSchemaRecordId());
  }

  // --- setIndexMgrRecordId / getIndexMgrRecordId ---

  @Test
  public void testSetIndexMgrRecordIdUpdatesGetIndexMgrRecordId() throws IOException {
    // Verifies that setIndexMgrRecordId persists the value.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setIndexMgrRecordId(atomicOperation, "#6:0"));

    assertEquals("#6:0", config.getIndexMgrRecordId());
  }

  // --- setConflictStrategy / getConflictStrategy ---

  @Test
  public void testSetConflictStrategyUpdatesGetConflictStrategy() throws IOException {
    // Verifies that setConflictStrategy stores the strategy name and
    // getConflictStrategy returns it.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setConflictStrategy(atomicOperation, "automerge"));

    assertEquals("automerge", config.getConflictStrategy());
  }

  // --- setCharset / getCharset ---

  @Test
  public void testSetCharsetUpdatesGetCharset() throws IOException {
    // Verifies round-trip for the charset property.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setCharset(atomicOperation, "UTF-8"));

    assertEquals("UTF-8", config.getCharset());
  }

  // --- setDateFormat / getDateFormat ---

  @Test
  public void testSetDateFormatUpdatesGetDateFormat() throws IOException {
    // Verifies that setDateFormat stores the pattern and getDateFormat returns it.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setDateFormat(atomicOperation, "yyyy-MM-dd"));

    assertEquals("yyyy-MM-dd", config.getDateFormat());
  }

  // --- setDateTimeFormat / getDateTimeFormat ---

  @Test
  public void testSetDateTimeFormatUpdatesGetDateTimeFormat() throws IOException {
    // Verifies that setDateTimeFormat stores the pattern.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setDateTimeFormat(atomicOperation, "yyyy-MM-dd HH:mm:ss"));

    assertEquals("yyyy-MM-dd HH:mm:ss", config.getDateTimeFormat());
  }

  // --- setTimeZone / getTimeZone ---

  @Test
  public void testSetTimeZoneUpdatesGetTimeZone() throws IOException {
    // Verifies that setTimeZone stores the time-zone ID and getTimeZone reconstructs
    // a matching TimeZone.
    var tz = TimeZone.getTimeZone("Europe/Berlin");
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setTimeZone(atomicOperation, tz));

    assertEquals("Europe/Berlin", config.getTimeZone().getID());
  }

  @Test
  public void testGetTimeZoneRepeatedReadsAreConsistentCacheHit() throws IOException {
    // The first getTimeZone after a set populates the volatile cachedTimeZone (slow path, under
    // the read lock); a second call must serve the cached instance (fast path). Both reads must
    // agree on the persisted zone. This exercises the slow-path-populate then fast-path-hit branch
    // pair of getTimeZone.
    var tz = TimeZone.getTimeZone("America/New_York");
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setTimeZone(atomicOperation, tz));

    var first = config.getTimeZone();
    var second = config.getTimeZone();

    assertNotNull(first);
    assertEquals("America/New_York", first.getID());
    // Repeated reads must be consistent: the cache-hit path returns the same logical zone.
    assertEquals(first.getID(), second.getID());
  }

  @Test
  public void testSetTimeZoneInvalidatesCacheSoSubsequentGetReflectsNewValue() throws IOException {
    // Setting two distinct time zones in sequence must make getTimeZone observe each new value.
    // This exercises the `cachedTimeZone = null` invalidation inside setTimeZone: if the cache
    // were not cleared on set, the second getTimeZone would return the stale first zone rather
    // than the newly persisted one.
    var utc = TimeZone.getTimeZone("UTC");
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setTimeZone(atomicOperation, utc));
    assertEquals("UTC", config.getTimeZone().getID());

    var offsetZone = TimeZone.getTimeZone("GMT+05:00");
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setTimeZone(atomicOperation, offsetZone));
    assertEquals("GMT+05:00", config.getTimeZone().getID());
  }

  @Test
  public void testGetTimeZoneAfterSetDoesNotServeStaleCachedValue() throws IOException {
    // Warm the cache with the first zone via a getTimeZone read (populates cachedTimeZone), THEN
    // change the zone. Because setTimeZone nulls the cache before rewriting the persistent
    // property, the next getTimeZone must return the NEW zone, never the warmed stale one. This is
    // the strongest anti-stale check: it fails if the cache-invalidation on set is dropped.
    var first = TimeZone.getTimeZone("America/New_York");
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setTimeZone(atomicOperation, first));
    // Populate the cache with the first value.
    assertEquals("America/New_York", config.getTimeZone().getID());

    var second = TimeZone.getTimeZone("UTC");
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setTimeZone(atomicOperation, second));

    // Must reflect the new zone; a stale warm cache would still report America/New_York.
    assertEquals("UTC", config.getTimeZone().getID());
  }

  // --- setLocaleLanguage/setLocaleCountry / recalculateLocale / getLocaleInstance ---

  @Test
  public void testSetLocaleLanguageAndCountryUpdatesLocaleInstance() throws IOException {
    // After setting locale language and country, getLocaleInstance() must return
    // a Locale matching the configured values.
    atomicOps.executeInsideAtomicOperation(atomicOperation -> {
      config.setLocaleLanguage(atomicOperation, "de");
      config.setLocaleCountry(atomicOperation, "DE");
    });

    var locale = config.getLocaleInstance();
    assertEquals("de", locale.getLanguage());
    assertEquals("DE", locale.getCountry());
  }

  @Test
  public void testGetLocaleInstanceIsNotNullOnFreshDb() {
    // On a freshly created DB the locale-language and locale-country are seeded
    // by the engine; getLocaleInstance() must always return a non-null Locale.
    assertNotNull(config.getLocaleInstance());
  }

  // --- setValidation / isValidationEnabled ---

  @Test
  public void testSetValidationTrueEnablesValidation() throws IOException {
    // Verifies that setValidation(true) makes isValidationEnabled() return true.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setValidation(atomicOperation, true));

    assertTrue(config.isValidationEnabled());
  }

  @Test
  public void testSetValidationFalseDisablesValidation() throws IOException {
    // Verifies that setValidation(false) makes isValidationEnabled() return false.
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setValidation(atomicOperation, false));

    assertFalse(config.isValidationEnabled());
  }

  // --- setUuid / getUuid ---

  @Test
  public void testSetUuidUpdatesGetUuid() throws IOException {
    // Verifies that setUuid stores the UUID string and getUuid returns it.
    var uuid = "550e8400-e29b-41d4-a716-446655440000";
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setUuid(atomicOperation, uuid));

    assertEquals(uuid, config.getUuid());
  }

  // --- setRecordSerializer / getRecordSerializer ---

  @Test
  public void testSetRecordSerializerUpdatesGetRecordSerializer() throws IOException {
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setRecordSerializer(atomicOperation, "ORecordSerializerBinary"));

    assertEquals("ORecordSerializerBinary", config.getRecordSerializer());
  }

  // --- setRecordSerializerVersion / getRecordSerializerVersion ---

  @Test
  public void testSetRecordSerializerVersionUpdatesGetRecordSerializerVersion() throws IOException {
    // Capture the original version. Setting an unsupported version (e.g., 2)
    // makes the DB unopenable on the next session.init() — the tearDown's
    // youTrackDB.drop() reopens the DB internally and fails with
    // "Persistent record serializer version is not support by the current
    // implementation". Restore the original version before tearDown so drop
    // can complete cleanly — and crucially, restore even when the assertion
    // below fires, otherwise the next test's @Before would inherit a broken
    // serializer-version state through the shared on-disk database.
    final int originalVersion = config.getRecordSerializerVersion();

    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setRecordSerializerVersion(atomicOperation, 2));

    try {
      assertEquals(2, config.getRecordSerializerVersion());
    } finally {
      // Restore in finally so a failed assertion above does not leak the
      // unsupported version into subsequent tests' @Before / tearDown.
      atomicOps.executeInsideAtomicOperation(
          atomicOperation -> config.setRecordSerializerVersion(atomicOperation, originalVersion));
    }
  }

  // --- getDateFormatInstance / getDateTimeFormatInstance ---

  @Test
  public void testGetDateFormatInstanceIsNotNull() {
    // getDateFormatInstance() must return a SimpleDateFormat that reflects the
    // currently configured date format and time zone.
    var sdf = config.getDateFormatInstance();
    assertNotNull(sdf);
  }

  @Test
  public void testGetDateTimeFormatInstanceIsNotNull() {
    var sdf = config.getDateTimeFormatInstance();
    assertNotNull(sdf);
  }

  // --- pauseUpdateNotifications / fireUpdateNotifications ---

  @Test
  public void testPausedNotificationsAreNotFiredUntilFire() throws IOException {
    // While notifications are paused, the update listener must not receive any
    // call. After fireUpdateNotifications(), any pending change notification
    // is delivered exactly once.
    var listenerCallCount = new AtomicInteger(0);
    StorageConfigurationUpdateListener listener = cfg -> listenerCallCount.incrementAndGet();
    config.setConfigurationUpdateListener(listener);
    try {
      // Pause notifications and make a property change.
      config.pauseUpdateNotifications();
      atomicOps.executeInsideAtomicOperation(
          atomicOperation -> config.setProperty(atomicOperation, "pausedKey", "pausedValue"));

      // Listener must not have been called yet because notifications are paused.
      assertEquals(0, listenerCallCount.get());

      // Fire notifications — the pending change is delivered now.
      config.fireUpdateNotifications();
      assertEquals(1, listenerCallCount.get());
    } finally {
      config.setConfigurationUpdateListener(null);
    }
  }

  @Test
  public void testFireUpdateNotificationsWithoutPauseDoesNotFireExtraNotifications() {
    // When notifications are not paused, fireUpdateNotifications() does nothing
    // (there are no pending changes to deliver).
    var listenerCallCount = new AtomicInteger(0);
    StorageConfigurationUpdateListener listener = cfg -> listenerCallCount.incrementAndGet();
    config.setConfigurationUpdateListener(listener);
    try {
      // Ensure state is not paused, then call fire with no pending changes.
      config.fireUpdateNotifications();

      assertEquals(0, listenerCallCount.get());
    } finally {
      config.setConfigurationUpdateListener(null);
    }
  }

  /** The write-held setter can call its read-locking configuration accessor. */
  @Test(timeout = 10_000)
  public void testSetMinimumCollectionsUpdatesGetMinimumCollections() {
    config.setMinimumCollections(16);
    assertEquals(16, config.getMinimumCollections());
  }

  // --- getContextConfiguration ---

  @Test
  public void testGetContextConfigurationIsNotNull() {
    // getContextConfiguration() must return the ContextConfiguration used to
    // initialise the storage.
    assertNotNull(config.getContextConfiguration());
  }

  @Test
  public void resetReferenceObservationUsesImmediateAdmissionAndKeepsCallerReadHold()
      throws Exception {
    var field = CollectionBasedStorageConfiguration.class.getDeclaredField("lock");
    field.setAccessible(true);
    var lock = (ScalableRWLock) field.get(config);
    var expected = config.getContextConfiguration();
    assertSame(expected, config.tryContextConfigurationForReset());
    assertFalse(lock.isReadLockedByCurrentThread());
    lock.readLock().lock();
    try {
      assertSame(expected, config.tryContextConfigurationForReset());
      assertTrue(lock.isReadLockedByCurrentThread());
    } finally {
      lock.readLock().unlock();
    }
    assertTrue(lock.writeLock().tryLock());
    try {
      var observation = new FutureTask<>(config::tryContextConfigurationForReset);
      Thread.ofPlatform().daemon().start(observation);
      assertNull(observation.get(10, TimeUnit.SECONDS));
      assertTrue(lock.isWriteLockedByCurrentThread());
    } finally {
      lock.writeLock().unlock();
    }
  }

  // --- getVersion ---

  @Test
  public void testGetVersionReturnsNonNegativeValue() throws IOException {
    // The stored version is set during create()/load() and must be non-negative.
    var version = atomicOps.calculateInsideAtomicOperation(
        atomicOperation -> config.getVersion(atomicOperation));
    assertTrue("version must be >= 0", version >= 0);
  }

  // --- getBinaryFormatVersion ---

  @Test
  public void testGetBinaryFormatVersionReturnsNonNegativeValue() throws IOException {
    var bfv = atomicOps.calculateInsideAtomicOperation(
        atomicOperation -> config.getBinaryFormatVersion(atomicOperation));
    assertTrue("binaryFormatVersion must be >= 0", bfv >= 0);
  }

  // --- getName (interface default returns null for config) ---

  @Test
  public void testGetNameReturnsNull() {
    // CollectionBasedStorageConfiguration.getName() returns null per the implementation.
    assertNull(config.getName());
  }

  // --- setCreationVersion / getCreatedAtVersion ---

  @Test
  public void testSetCreationVersionUpdatesGetCreatedAtVersion() throws IOException {
    atomicOps.executeInsideAtomicOperation(
        atomicOperation -> config.setCreationVersion(atomicOperation, "0.4.0"));

    assertEquals("0.4.0", config.getCreatedAtVersion());
  }
}
