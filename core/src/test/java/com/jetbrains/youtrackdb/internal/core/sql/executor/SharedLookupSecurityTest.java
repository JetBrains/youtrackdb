package com.jetbrains.youtrackdb.internal.core.sql.executor;

import static com.jetbrains.youtrackdb.internal.core.sql.executor.SharedLookupPlanTest.assertIndexReadCaller;
import static com.jetbrains.youtrackdb.internal.core.sql.executor.SharedLookupPlanTest.publishObservedPlan;
import static com.jetbrains.youtrackdb.internal.core.sql.executor.SharedLookupPlanTest.resetIndexObservation;
import static com.jetbrains.youtrackdb.internal.core.sql.executor.SharedLookupPlanTest.sourceIndex;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.BaseMemoryInternalDatabase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Role;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Rule.ResourceGeneric;
import com.jetbrains.youtrackdb.internal.core.sql.SQLEngine;
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSelectStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.YqlExecutionPlanCache;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class SharedLookupSecurityTest extends BaseMemoryInternalDatabase {

  private static final String SQL = "SELECT FROM SecuredLookup WHERE code = :code";
  private static final Observation VISIBLE = new Observation(List.of("visible"), null, null);

  @Before
  public void createIndexedRow() {
    var schema = session.getMetadata().getSchema();
    var type = schema.createClass("SecuredLookup", schema.getClass("V"));
    type.createProperty("code", PropertyType.STRING);
    type.createProperty("secret", PropertyType.STRING);
    type.createIndex("SecuredLookup.code", SchemaClass.INDEX_TYPE.UNIQUE, "code");
    session.begin();
    var row = session.newVertex("SecuredLookup");
    row.setProperty("code", "key");
    row.setProperty("secret", "visible");
    session.commit();
  }

  @Test
  public void classReadDenialFollowsTheRunnerInBothPublicationOrders() throws Exception {
    grantNoRead(ResourceGeneric.CLASS, List.of("SecuredLookup"));
    compareRoutes(Observation::denied);
  }

  @Test
  public void collectionReadDenialFollowsTheRunnerInBothPublicationOrders() throws Exception {
    var ids = session.getMetadata().getSchema().getClass("SecuredLookup").getCollectionIds();
    grantNoRead(ResourceGeneric.COLLECTION,
        Arrays.stream(ids).mapToObj(session::getCollectionNameById).toList());
    compareRoutes(Observation::denied);
  }

  @Test
  public void rowReadPredicateFollowsTheRunnerInBothPublicationOrders() throws Exception {
    applyPolicy("database.class.SecuredLookup", "secret = 'allowed'");
    compareRoutes(result -> assertEquals(new Observation(List.of(), null, null), result));
  }

  @Test
  public void hiddenPropertyFollowsTheRunnerInBothPublicationOrders() throws Exception {
    applyPolicy("database.class.SecuredLookup.secret", "false");
    compareRoutes(
        result -> assertEquals(new Observation(Arrays.asList((String) null), null, null), result));
  }

  private void grantNoRead(ResourceGeneric resource, List<String> names) {
    session.begin();
    var security = session.getSharedContext().getSecurity();
    var role = security.getRole(session, "reader");
    for (var name : names) {
      role.addRule(session, resource, name, Role.PERMISSION_NONE);
    }
    role.save(session);
    session.commit();
  }

  private void applyPolicy(String resource, String predicate) {
    session.begin();
    var security = session.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(session, "lookupRead");
    policy.setActive(true);
    policy.setReadRule(predicate);
    security.saveSecurityPolicy(session, policy);
    security.setSecurityPolicy(session, security.getRole(session, "reader"), resource, policy);
    session.commit();
  }

  private void compareRoutes(java.util.function.Consumer<Observation> assertRestricted)
      throws Exception {
    var admin = session;
    var cache = YqlExecutionPlanCache.instance(admin);
    try (var reader = openDatabase(readerUser, readerPassword)) {
      assertSame(cache, YqlExecutionPlanCache.instance(reader));
      for (var publisher : List.of(admin, reader)) {
        var runner = publisher == admin ? reader : admin;
        cache.invalidate();
        publisher.activateOnCurrentThread();
        publisher.begin();
        var statement = (SQLSelectStatement) SQLEngine.parse(SQL, publisher);
        // Plan without pulling rows. A publisher does not need permission to read this row.
        var cold = publishObservedPlan(statement, context(publisher));
        try (AutoCloseable close = cold::close) {
          assertEquals(SelectExecutionPlan.class, cold.getClass());
          assertTrue(cache.contains(SQL));
          publisher.rollback();

          runner.activateOnCurrentThread();
          runner.begin();
          try {
            // Execute the ordinary copy before testing the shared route.
            var ordinary = observe(runner, cold.copy(context(runner)), SelectExecutionPlan.class);
            if (runner == reader) {
              assertRestricted.accept(ordinary);
            } else {
              assertEquals(VISIBLE, ordinary);
            }
            var hits = cache.getHits();
            var shared = statement.createExecutionPlan(context(runner), false);
            assertEquals(hits + 1, cache.getHits());
            var index = sourceIndex(cold);
            resetIndexObservation(index);
            var actual = observe(runner, shared, SharedLookupPlan.class);
            verify(index).getDefinition();
            assertIndexReadCaller(index, FetchFromIndexStep.SharedEqualityStep.class);
            assertEquals(ordinary, actual);
          } finally {
            runner.rollback();
            publisher.activateOnCurrentThread();
          }
        }
      }
      reader.activateOnCurrentThread();
    } finally {
      admin.activateOnCurrentThread();
    }
  }

  private static Observation observe(DatabaseSessionEmbedded runner, InternalExecutionPlan plan,
      Class<?> route) {
    assertEquals(route, plan.getClass());
    assertSame(runner, plan.getContext().getDatabaseSession());
    try (var rows = new LocalResultSet(runner, plan)) {
      var values = new ArrayList<String>();
      rows.forEachRemaining(row -> values.add(row.getProperty("secret")));
      return new Observation(values, null, null);
    } catch (SecurityException | RecordNotFoundException denied) {
      return new Observation(List.of(), denied.getClass(), denied.getMessage());
    } finally {
      plan.close();
    }
  }

  private static BasicCommandContext context(DatabaseSessionEmbedded db) {
    var ctx = new BasicCommandContext();
    ctx.setDatabaseSession(db);
    ctx.setInputParameters(Map.of("code", "key"));
    return ctx;
  }

  private record Observation(List<String> secrets, Class<?> error, String message) {

    private void denied() {
      assertTrue(error != null || secrets.isEmpty());
      assertFalse(equals(VISIBLE));
    }
  }
}
