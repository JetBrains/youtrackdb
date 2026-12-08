package com.jetbrains.youtrackdb.internal.core.index.engine.v1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.core.index.engine.V1IndexEngine;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree.FormatPolicy;
import org.junit.Test;

/**
 * Tests for constructor validation and basic SPI accessors on the B-tree index engines.
 *
 * <p>Covers:
 * <ul>
 *   <li>Each engine accepts its supported versions and reports the error for each rejected
 *       version.</li>
 *   <li>{@link SingleValueIndexEngine#isMultiValue()} default: returns {@code false}.</li>
 *   <li>{@link MultiValueIndexEngine#isMultiValue()} default: returns {@code true}.</li>
 *   <li>{@link V1IndexEngine#getEngineAPIVersion()} default: returns {@code V1IndexEngine.API_VERSION}.</li>
 *   <li>{@link BTreeSingleValueIndexEngine#getId()} / {@link BTreeSingleValueIndexEngine#getName()}</li>
 * </ul>
 */
public class BTreeEngineConstructorValidationTest {

  /** Every layout-30 tree uses its engine format policy and its own data-role lock. */
  @Test
  public void layout30EnginesUseSeparateRoleLockDomains() throws Exception {
    var storage = BTreeEngineTestFixtures.createMockStorage();
    when(storage.getStorageFormat()).thenReturn(StorageFormat.LAYOUT_30);
    for (int version : new int[] {3, 4, 5}) {
      var single = new BTreeSingleValueIndexEngine(1, 123, "logical", storage, version);
      assertTree(single, "sbTree", "ytdb-p28-index-123-tree-data.cbt", version);
    }
    for (int version : new int[] {4, 5}) {
      var multi = new BTreeMultiValueIndexEngine(2, 123, "logical", storage, version);
      var regular = assertTree(multi, "svTree", "ytdb-p28-index-123-tree-data.cbt", version);
      var nullKeys = assertTree(multi, "nullTree", "ytdb-p28-index-123-null-key-data.cbt",
          version);
      assertNotEquals(regular.getLockName(), nullKeys.getLockName());
    }
  }

  /** Layout 29 and an unstubbed layout use legacy lock names and per-engine format policies. */
  @Test
  public void legacyAndUnstubbedLayoutsKeepLegacyTreeDomains() throws Exception {
    for (var format : new StorageFormat[] {null, StorageFormat.LAYOUT_29}) {
      var storage = BTreeEngineTestFixtures.createMockStorage();
      if (format != null) {
        when(storage.getStorageFormat()).thenReturn(format);
      }
      for (int version : new int[] {3, 4, 5}) {
        var single = new BTreeSingleValueIndexEngine(1, 123, "logical", storage, version);
        assertTree(single, "sbTree", "ie_123.cbt", version);
      }
      for (int version : new int[] {4, 5}) {
        var multi = new BTreeMultiValueIndexEngine(2, 123, "logical", storage, version);
        assertTree(multi, "svTree", "ie_123.cbt", version);
        assertTree(multi, "nullTree", "ie_123$null.cbt", version);
      }
    }
  }

  private static BTree<?> assertTree(Object engine, String fieldName, String lockName, int version)
      throws Exception {
    var field = engine.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    var tree = (BTree<?>) field.get(engine);
    assertEquals(lockName, tree.getLockName());
    assertEquals(fieldName + " policy for version " + version,
        version == 5 ? FormatPolicy.LAZY_PAGES : FormatPolicy.EAGER_PAGES, tree.getFormatPolicy());
    return tree;
  }

  // ═══════════════════════════════════════════════════════════════════════
  // BTreeSingleValueIndexEngine — constructor version guard
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Version 3 is accepted; the engine is constructed without error.
   */
  @Test
  public void singleValue_version3_constructsSuccessfully() {
    var engine = new BTreeSingleValueIndexEngine(
        7, 7, "sv-v3", BTreeEngineTestFixtures.createMockStorage(), 3);
    // getId and getName are covered by this construction path
    assertEquals("Engine id must match constructor arg", 7, engine.getId());
    assertEquals("Engine name must match constructor arg", "sv-v3", engine.getName());
  }

  /**
   * Version 4 is accepted; the engine is constructed without error.
   */
  @Test
  public void singleValue_version4_constructsSuccessfully() {
    var engine = new BTreeSingleValueIndexEngine(
        0, 0, "sv-v4", BTreeEngineTestFixtures.createMockStorage(), 4);
    assertEquals(0, engine.getId());
    assertEquals("sv-v4", engine.getName());
  }

  /**
   * Version 2 is rejected by the single-value engine.
   */
  @Test(expected = IllegalStateException.class)
  public void singleValue_version2_throwsIllegalStateException() {
    new BTreeSingleValueIndexEngine(
        0, 0, "sv", BTreeEngineTestFixtures.createMockStorage(), 2);
  }

  /**
   * Version 1 (legacy) is also rejected with {@link IllegalStateException}.
   */
  @Test(expected = IllegalStateException.class)
  public void singleValue_version1_throwsIllegalStateException() {
    new BTreeSingleValueIndexEngine(
        0, 0, "sv", BTreeEngineTestFixtures.createMockStorage(), 1);
  }

  /**
   * Negative version is rejected with {@link IllegalStateException}.
   */
  @Test(expected = IllegalStateException.class)
  public void singleValue_negativeVersion_throwsIllegalStateException() {
    new BTreeSingleValueIndexEngine(
        0, 0, "sv", BTreeEngineTestFixtures.createMockStorage(), -1);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // BTreeMultiValueIndexEngine — constructor version guard
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * The multi-value engine accepts version 4.
   */
  @Test
  public void multiValue_version4_constructsSuccessfully() {
    var engine = new BTreeMultiValueIndexEngine(
        5, 5, "mv-v4", BTreeEngineTestFixtures.createMockStorage(), 4);
    assertEquals("Engine id must match constructor arg", 5, engine.getId());
    assertEquals("Engine name must match constructor arg", "mv-v4", engine.getName());
  }

  /** Multi-value versions 1 to 3 report that the index version is unsupported. */
  @Test
  public void multiValueRejectsOldVersionsWithUnsupportedIndexError() {
    var storage = BTreeEngineTestFixtures.createMockStorage();
    for (int version : new int[] {1, 2, 3}) {
      var error = assertThrows(IllegalArgumentException.class,
          () -> new BTreeMultiValueIndexEngine(0, 0, "mv", storage, version));
      assertEquals(IllegalArgumentException.class, error.getClass());
      assertEquals("Unsupported version of index : " + version, error.getMessage());
    }
  }

  /** Other unsupported multi-value formats report an invalid tree version. */
  @Test
  public void multiValueRejectsOtherUnsupportedVersionsWithInvalidTreeError() {
    var storage = BTreeEngineTestFixtures.createMockStorage();
    for (int version : new int[] {-1, 0, 6, 99}) {
      var error = assertThrows(IllegalStateException.class,
          () -> new BTreeMultiValueIndexEngine(0, 0, "mv", storage, version));
      assertEquals(IllegalStateException.class, error.getClass());
      assertEquals("Invalid tree version " + version, error.getMessage());
    }
  }

  /** Version 6 is not a supported continuation of the new single-value format. */
  @Test
  public void singleValueRejectsVersion6() {
    var error = assertThrows(IllegalStateException.class,
        () -> new BTreeSingleValueIndexEngine(0, 0, "sv",
            BTreeEngineTestFixtures.createMockStorage(), 6));
    assertEquals(IllegalStateException.class, error.getClass());
    assertEquals("Invalid tree version 6", error.getMessage());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // isMultiValue() default interface implementations
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * {@link BTreeSingleValueIndexEngine} inherits {@code isMultiValue()} from
   * {@link SingleValueIndexEngine}, which returns {@code false}.
   */
  @Test
  public void singleValueEngine_isMultiValue_returnsFalse() {
    var engine = new BTreeSingleValueIndexEngine(
        0, 0, "sv", BTreeEngineTestFixtures.createMockStorage(), 4);
    assertFalse("Single-value engine must report isMultiValue() = false",
        engine.isMultiValue());
  }

  /**
   * {@link BTreeMultiValueIndexEngine} inherits {@code isMultiValue()} from
   * {@link MultiValueIndexEngine}, which returns {@code true}.
   */
  @Test
  public void multiValueEngine_isMultiValue_returnsTrue() {
    var engine = new BTreeMultiValueIndexEngine(
        0, 0, "mv", BTreeEngineTestFixtures.createMockStorage(), 4);
    assertTrue("Multi-value engine must report isMultiValue() = true",
        engine.isMultiValue());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // getEngineAPIVersion() default
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Both engine types inherit {@code getEngineAPIVersion()} from {@link V1IndexEngine},
   * which returns {@link V1IndexEngine#API_VERSION} (currently 1).
   */
  @Test
  public void singleValueEngine_getEngineAPIVersion_returnsV1ApiVersion() {
    var engine = new BTreeSingleValueIndexEngine(
        0, 0, "sv", BTreeEngineTestFixtures.createMockStorage(), 4);
    assertEquals("getEngineAPIVersion must return V1IndexEngine.API_VERSION",
        V1IndexEngine.API_VERSION, engine.getEngineAPIVersion());
  }

  @Test
  public void multiValueEngine_getEngineAPIVersion_returnsV1ApiVersion() {
    var engine = new BTreeMultiValueIndexEngine(
        0, 0, "mv", BTreeEngineTestFixtures.createMockStorage(), 4);
    assertEquals("getEngineAPIVersion must return V1IndexEngine.API_VERSION",
        V1IndexEngine.API_VERSION, engine.getEngineAPIVersion());
  }

  /**
   * The {@link CellBTreeSingleValue} identity-seam defaults ({@code setHistoryFileBaseId},
   * {@code setNullTree}, {@code setDisplayName}) are no-ops by contract: implementations that do
   * not participate in GC or user-facing diagnostics may ignore them, and the owning engine's
   * construction-time calls must be safe against such implementations. Pinned by invoking the
   * real default bodies on an implementation that overrides none of them.
   */
  @Test
  public void cellBTreeIdentitySeamDefaultsAreNoOps() {
    var tree = org.mockito.Mockito.mock(
        com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.CellBTreeSingleValue.class,
        org.mockito.Mockito.CALLS_REAL_METHODS);
    // Must not throw — the defaults are deliberate no-ops.
    tree.setHistoryFileBaseId(7);
    tree.setNullTree(true);
    tree.setDisplayName("logical-name");
  }
}
