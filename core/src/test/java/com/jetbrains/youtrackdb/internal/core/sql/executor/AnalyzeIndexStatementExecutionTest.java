package com.jetbrains.youtrackdb.internal.core.sql.executor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.index.IndexEngineTestSupport;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexHistogramManager;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeMultiValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.Assert;
import org.junit.Test;

/**
 * ANALYZE INDEX execution tests (Section 10.9.2 of the ADR).
 *
 * <p>Verifies end-to-end SQL execution of ANALYZE INDEX: named index with
 * property verification, wildcard (*) across multiple indexes, non-existent
 * index error, empty index zero counts, and concurrent background rebalance
 * wait behavior.
 */
public class AnalyzeIndexStatementExecutionTest extends DbTestBase {

  @Test
  public void analyzeNamedIndexReturnsHistogramProperties() {
    // Given: a class with an index and 100 distinct string values
    var className = "AnalyzeTestClass";
    var indexName = className + "keyIdx";
    var schema = session.getMetadata().getSchema();
    var clazz = schema.createClass(className);
    clazz.createProperty("key", PropertyType.STRING);
    clazz.createIndex(indexName, SchemaClass.INDEX_TYPE.NOTUNIQUE, "key");

    session.begin();
    for (int i = 0; i < 100; i++) {
      var doc = session.newEntity(className);
      doc.setProperty("key", "value" + i);
    }
    session.commit();

    // When: ANALYZE INDEX is executed
    var result = session.execute("ANALYZE INDEX " + indexName);

    // Then: result contains all expected properties with correct values
    assertTrue(result.hasNext());
    var row = result.next();
    assertEquals("analyze index", row.getProperty("operation"));
    assertEquals(indexName, row.getProperty("indexName"));
    assertEquals(100L, (long) (Long) row.getProperty("totalCount"));
    assertEquals(100L, (long) (Long) row.getProperty("distinctCount"));
    assertEquals(0L, (long) (Long) row.getProperty("nullCount"));
    assertTrue("bucketCount should be > 0",
        (Integer) row.getProperty("bucketCount") > 0);
    assertFalse(result.hasNext());
    result.close();
  }

  @Test
  public void analyzeAllIndexesReturnMultipleRows() {
    // Given: two classes with separate indexes
    var schema = session.getMetadata().getSchema();
    var clazz1 = schema.createClass("AnalyzeAll1");
    clazz1.createProperty("key", PropertyType.STRING);
    clazz1.createIndex("idx1", SchemaClass.INDEX_TYPE.NOTUNIQUE, "key");

    var clazz2 = schema.createClass("AnalyzeAll2");
    clazz2.createProperty("key", PropertyType.INTEGER);
    clazz2.createIndex("idx2", SchemaClass.INDEX_TYPE.NOTUNIQUE, "key");

    session.begin();
    for (int i = 0; i < 10; i++) {
      var doc1 = session.newEntity("AnalyzeAll1");
      doc1.setProperty("key", "v" + i);
      var doc2 = session.newEntity("AnalyzeAll2");
      doc2.setProperty("key", i);
    }
    session.commit();

    // When: ANALYZE INDEX * is executed
    var result = session.execute("ANALYZE INDEX *");

    // Then: at least 2 rows returned (one per automatic index)
    int count = 0;
    while (result.hasNext()) {
      var row = result.next();
      assertEquals("analyze index", row.getProperty("operation"));
      assertNotNull(row.getProperty("indexName"));
      count++;
    }
    assertTrue("Expected at least 2 analyzed indexes, got " + count, count >= 2);
    result.close();
  }

  @Test
  public void analyzeNonExistentIndexThrowsError() {
    // When/Then: ANALYZE INDEX on a non-existent index throws an exception
    try {
      session.execute("ANALYZE INDEX nonExistentIndex");
      Assert.fail("Expected exception for non-existent index");
    } catch (Exception e) {
      assertTrue(e.getMessage().contains("not found"));
    }
  }

  @Test
  public void analyzeEmptyIndexReturnsZeroCounts() {
    // Given: an index with no data
    var schema = session.getMetadata().getSchema();
    var clazz = schema.createClass("AnalyzeEmpty");
    clazz.createProperty("key", PropertyType.STRING);
    var indexName = "AnalyzeEmptyIdx";
    clazz.createIndex(indexName, SchemaClass.INDEX_TYPE.NOTUNIQUE, "key");

    // When: ANALYZE INDEX is executed on an empty index
    var result = session.execute("ANALYZE INDEX " + indexName);

    // Then: counts are zero, no histogram (bucketCount=0)
    assertTrue(result.hasNext());
    var row = result.next();
    assertEquals("analyze index", row.getProperty("operation"));
    assertEquals(0L, (long) (Long) row.getProperty("totalCount"));
    assertEquals(0L, (long) (Long) row.getProperty("distinctCount"));
    assertEquals(0L, (long) (Long) row.getProperty("nullCount"));
    assertEquals(0, (int) (Integer) row.getProperty("bucketCount"));
    assertFalse(result.hasNext());
    result.close();
  }

  /**
   * T1: ANALYZE INDEX * with two classes having different property types and
   * enough data (>1500) to build histograms. Verifies that the result has
   * rows for both indexes with non-zero totalCount, distinctCount, and
   * bucketCount > 0.
   */
  @Test
  public void analyzeAllIndexes_multipleClassesAboveMinSize_returnsHistograms() {
    // Given: two classes with different property types and indexes
    var schema = session.getMetadata().getSchema();

    var personClass = schema.createClass("AnalyzePerson");
    personClass.createProperty("age", PropertyType.INTEGER);
    personClass.createIndex(
        "AnalyzePersonAgeIdx", SchemaClass.INDEX_TYPE.NOTUNIQUE, "age");

    var productClass = schema.createClass("AnalyzeProduct");
    productClass.createProperty("price", PropertyType.DOUBLE);
    productClass.createIndex(
        "AnalyzeProductPriceIdx", SchemaClass.INDEX_TYPE.NOTUNIQUE, "price");

    // Insert 1500+ records into each class
    session.begin();
    for (int i = 0; i < 1600; i++) {
      var person = session.newEntity("AnalyzePerson");
      person.setProperty("age", i % 120);
      var product = session.newEntity("AnalyzeProduct");
      product.setProperty("price", i * 0.99);
    }
    session.commit();

    // When: ANALYZE INDEX * is executed
    var result = session.execute("ANALYZE INDEX *");

    // Then: result has rows for both indexes with non-zero stats
    boolean foundPerson = false;
    boolean foundProduct = false;
    while (result.hasNext()) {
      var row = result.next();
      assertEquals("analyze index", row.getProperty("operation"));
      String indexName = row.getProperty("indexName");
      assertNotNull(indexName);
      long totalCount =
          ((Number) row.getProperty("totalCount")).longValue();
      long distinctCount =
          ((Number) row.getProperty("distinctCount")).longValue();
      int bucketCount =
          ((Number) row.getProperty("bucketCount")).intValue();

      if ("AnalyzePersonAgeIdx".equals(indexName)) {
        foundPerson = true;
        assertTrue("Person totalCount should be >= 1600, was: "
            + totalCount, totalCount >= 1600);
        assertTrue("Person distinctCount should be > 0, was: "
            + distinctCount, distinctCount > 0);
        assertTrue("Person bucketCount should be > 0, was: "
            + bucketCount, bucketCount > 0);
      } else if ("AnalyzeProductPriceIdx".equals(indexName)) {
        foundProduct = true;
        assertTrue("Product totalCount should be >= 1600, was: "
            + totalCount, totalCount >= 1600);
        assertTrue("Product distinctCount should be > 0, was: "
            + distinctCount, distinctCount > 0);
        assertTrue("Product bucketCount should be > 0, was: "
            + bucketCount, bucketCount > 0);
      }
    }
    result.close();

    assertTrue("Should have found AnalyzePersonAgeIdx in results",
        foundPerson);
    assertTrue("Should have found AnalyzeProductPriceIdx in results",
        foundProduct);
  }

  @Test
  public void analyzeWhileScanIsRunningWaitsAndReturnsItsOwnScan()
      throws Exception {
    // Given: an index with enough data to have a histogram
    var className = "AnalyzeConcurrent";
    var indexName = className + "keyIdx";
    var schema = session.getMetadata().getSchema();
    var clazz = schema.createClass(className);
    clazz.createProperty("key", PropertyType.INTEGER);
    clazz.createIndex(indexName, SchemaClass.INDEX_TYPE.NOTUNIQUE, "key");

    session.begin();
    for (int i = 0; i < 200; i++) {
      var doc = session.newEntity(className);
      doc.setProperty("key", i);
    }
    session.commit();

    var engine = (BTreeMultiValueIndexEngine) IndexEngineTestSupport.engine(session, indexName);
    var manager = engine.getHistogramManager();
    var releaseFirstScan = new CountDownLatch(1);
    var scanning = new CountDownLatch(1);
    var firstScanEnded = new CountDownLatch(1);
    var scans = new AtomicInteger();
    var waitHook = IndexHistogramManager.class.getDeclaredMethod(
        "setBeforeAnalyzeWaitForTest", Runnable.class);
    waitHook.setAccessible(true);
    waitHook.invoke(manager, (Runnable) releaseFirstScan::countDown);
    manager.setKeyStreamSupplier(op -> {
      int scan = scans.incrementAndGet();
      if (scan == 1) {
        scanning.countDown();
        try {
          assertTrue(releaseFirstScan.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
        return IntStream.range(0, 200).mapToObj(key -> (Object) key)
            .onClose(firstScanEnded::countDown);
      }
      assertEquals("ANALYZE must not start before the first scan closes", 0,
          firstScanEnded.getCount());
      return IntStream.range(0, 50).mapToObj(key -> (Object) key);
    });
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = executor.submit(manager::analyzeIndex);
      try {
        assertTrue(scanning.await(10, TimeUnit.SECONDS));
        try (var result = session.execute("ANALYZE INDEX " + indexName)) {
          assertTrue(result.hasNext());
          var row = result.next();
          assertEquals("analyze index", row.getProperty("operation"));
          assertEquals(200L, (long) (Long) row.getProperty("totalCount"));
          assertEquals(50L, (long) (Long) row.getProperty("distinctCount"));
        }
      } finally {
        releaseFirstScan.countDown();
      }
      assertEquals(200L, first.get(10, TimeUnit.SECONDS).stats().distinctCount());
      assertEquals(2, scans.get());
    } finally {
      waitHook.invoke(manager, (Object) null);
      manager.setRebuildKeyStreamSupplier(engine::rawKeyStreamForHistogram);
    }
  }
}
