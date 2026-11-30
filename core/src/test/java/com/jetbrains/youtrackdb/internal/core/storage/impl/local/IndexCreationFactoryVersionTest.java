package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.config.IndexEngineData;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.index.IndexException;
import com.jetbrains.youtrackdb.internal.core.index.IndexFactory;
import com.jetbrains.youtrackdb.internal.core.index.IndexUnique;
import com.jetbrains.youtrackdb.internal.core.index.Indexes;
import com.jetbrains.youtrackdb.internal.core.index.engine.BaseIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** Tests index version selection with a scoped addition to the process-wide factory registry. */
@Category(SequentialTest.class)
public class IndexCreationFactoryVersionTest extends DbTestBase {

  private static final String CUSTOM_TYPE = "FULLTEXT";
  private static final String BTREE = "BTREE";

  private Field factoryCache;
  private Object originalFactories;

  @After
  @Override
  public void afterTest() {
    try {
      super.afterTest();
    } finally {
      if (factoryCache != null) {
        try {
          factoryCache.set(null, originalFactories);
        } catch (IllegalAccessException e) {
          throw new AssertionError("Could not restore the index factory cache", e);
        }
      }
    }
  }

  @Test
  public void immediateCreationKeepsImplicitVersionForCustomBtreeFactory() throws Exception {
    assertCustomFactoryKeepsImplicitVersion(false);
  }

  @Test
  public void deferredCreationKeepsImplicitVersionForCustomBtreeFactory() throws Exception {
    assertCustomFactoryKeepsImplicitVersion(true);
  }

  private void assertCustomFactoryKeepsImplicitVersion(boolean deferred) throws Exception {
    var cls = session.createClass("CustomIndexClass");
    cls.createProperty("val", PropertyType.STRING);
    var indexName = "CustomIndexClass.val";

    // Keep the service-loaded providers in order. Keep the fixture registered through database
    // teardown because dropping a database can reopen its indexes.
    var factories = new LinkedHashSet<IndexFactory>();
    Indexes.getAllFactories().forEachRemaining(factories::add);
    var cache = Indexes.class.getDeclaredField("FACTORIES");
    cache.setAccessible(true);
    originalFactories = cache.get(null);
    var custom = new CustomBtreeFactory();
    factories.add(custom);
    cache.set(null, Collections.unmodifiableSet(factories));
    factoryCache = cache;

    assertSame(custom, Indexes.getFactory(CUSTOM_TYPE, BTREE));
    Runnable create =
        () -> cls.createIndex(indexName, CUSTOM_TYPE, null, null, BTREE, new String[] {"val"});
    if (deferred) {
      session.executeInTx(tx -> create.run());
    } else {
      create.run();
    }

    var index = session.getSharedContext().getIndexManager().getIndex(indexName);
    var version = session.computeInTx(
        tx -> tx.loadEntity(index.getIdentity()).<Integer>getProperty(Index.INDEX_VERSION));
    assertEquals("descriptor version", Integer.valueOf(-1), version);
    var storage = session.getStorage();
    var data = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
        op -> storage.configuration.getIndexEngine(indexName, -1, op));
    assertEquals("stored engine version", -1, data.getVersion());
  }

  @Test
  public void unsupportedPairsKeepCreationLookupErrorsInBothArms() {
    var cls = session.createClass("InvalidIndexClass");
    cls.createProperty("val", PropertyType.STRING);
    assertCreationLookupError("UNKNOWN_TEST_TYPE", BTREE);
    assertCreationLookupError("UNIQUE", "UNKNOWN_TEST_ALGORITHM");
    assertCreationLookupError("UNIQUE", "btree");
  }

  private void assertCreationLookupError(String type, String algorithm) {
    var cls = session.getMetadata().getSchema().getClass("InvalidIndexClass");
    var expected = assertThrows(IndexException.class,
        () -> Indexes.createIndexInstance(type, algorithm, session.getStorage()));
    Runnable create = () -> cls.createIndex("InvalidIndexClass.val", type, null, null,
        algorithm, new String[] {"val"});

    var immediate = assertThrows(IndexException.class, create::run);
    assertEquals(expected.getClass(), immediate.getClass());
    assertEquals(expected.getMessage(), immediate.getMessage());

    session.begin();
    try {
      var deferred = assertThrows(IndexException.class, create::run);
      assertEquals(expected.getClass(), deferred.getClass());
      assertEquals(expected.getMessage(), deferred.getMessage());
    } finally {
      session.rollback();
    }
  }

  private static final class CustomBtreeFactory implements IndexFactory {

    @Override
    public int getLastVersion(String algorithm) {
      return 4;
    }

    @Override
    public Set<String> getTypes() {
      return Set.of(CUSTOM_TYPE);
    }

    @Override
    public Set<String> getAlgorithms() {
      return Set.of(BTREE);
    }

    @Override
    public Index createIndex(String indexType, @Nonnull Storage storage) {
      return new IndexUnique(storage);
    }

    @Override
    public Index createIndex(String indexType, @Nullable RID identity,
        @Nonnull FrontendTransactionImpl transaction, @Nonnull Storage storage) {
      return new IndexUnique(identity, transaction, storage);
    }

    @Override
    public BaseIndexEngine createIndexEngine(Storage storage, IndexEngineData data) {
      assertEquals("version passed to the custom factory", -1, data.getVersion());
      return new BTreeSingleValueIndexEngine(data.getIndexId(), data.getFileBaseId(),
          data.getName(), (AbstractStorage) storage, 4);
    }
  }
}
