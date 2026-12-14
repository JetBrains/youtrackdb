package com.jetbrains.youtrackdb.internal.core.metadata.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Rule.ResourceGeneric;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ResultInternal;
import java.util.Set;
import java.util.function.Consumer;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class RecordLevelSecurityTransactionTest {

  private static final String DB_NAME = RecordLevelSecurityTransactionTest.class.getSimpleName();
  private static final String PASSWORD = "testPassword";
  private static final String SUBJECT = "database.class.Subject";
  private static final String READ_NAME = "name = 'visible'";
  private static final String CUSTOM_READER = "customReader";
  private static final String CONVERT_NAME_TO_INTEGER = "name.asInteger() > 0";
  private static YouTrackDBImpl youTrackDB;
  private DatabaseSessionEmbedded session;

  @BeforeClass
  public static void openDatabaseManager() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.CREATE_DEFAULT_USERS.getKey(), false);
    youTrackDB = (YouTrackDBImpl) YourTracks.instance(
        DbTestBase.getBaseDirectoryPathStr(RecordLevelSecurityTransactionTest.class), config);
  }

  @AfterClass
  public static void closeDatabaseManager() {
    youTrackDB.close();
  }

  @Before
  public void createDatabase() {
    youTrackDB.create(DB_NAME, DatabaseType.MEMORY,
        new LocalUserCredential("admin", PASSWORD, PredefinedLocalRole.ADMIN),
        new LocalUserCredential("writer", PASSWORD, PredefinedLocalRole.WRITER),
        new LocalUserCredential("reader", PASSWORD, PredefinedLocalRole.READER));
    session = youTrackDB.open(DB_NAME, "admin", PASSWORD);
    session.createClass("Subject");
  }

  @After
  public void dropDatabase() {
    session.close();
    youTrackDB.drop(DB_NAME);
  }

  @Test
  public void classCreateMarksTransactionAtCommit() {
    bindPolicy("writer", SUBJECT, policy -> policy.setCreateRule(READ_NAME));
    openAs("writer");
    var tx = session.begin();
    session.newEntity("Subject").setProperty("name", "visible");
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
    session.commit();
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void classReadMarksTransaction() {
    seed("Subject", "visible");
    bindPolicy("reader", SUBJECT, policy -> policy.setReadRule(READ_NAME));
    openAs("reader");
    var tx = session.begin();
    assertSingleName("Subject", "visible");
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void classReadMarksTransactionWhenItHidesRecord() {
    seed("Subject", "hidden");
    bindPolicy("reader", SUBJECT, policy -> policy.setReadRule(READ_NAME));
    openAs("reader");
    var tx = session.begin();
    assertNoRows("Subject");
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void classBeforeUpdateMarksRequestingTransactionAtCommit() {
    seed("Subject", "visible");
    bindPolicy("writer", SUBJECT, policy -> policy.setBeforeUpdateRule(READ_NAME));
    updateNameAndAssertMarked("renamed");
  }

  @Test
  public void classAfterUpdateMarksTransactionAtCommit() {
    seed("Subject", "hidden");
    bindPolicy("writer", SUBJECT, policy -> policy.setAfterUpdateRule(READ_NAME));
    updateNameAndAssertMarked("visible");
  }

  @Test
  public void classDeleteMarksTransactionDuringDelete() {
    seed("Subject", "visible");
    bindPolicy("writer", SUBJECT, policy -> policy.setDeleteRule(READ_NAME));
    openAs("writer");
    var tx = session.begin();
    try (var rows = session.query("select from Subject")) {
      var row = rows.next();
      assertFalse(tx.hasRunRecordLevelSecurityCondition());
      session.delete(row.asEntity());
    }
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
    session.commit();
  }

  @Test
  public void throwingDeletePredicateMarksRequestingTransaction() {
    seed("Subject", "visible");
    bindPolicy("writer", SUBJECT, policy -> policy.setDeleteRule(CONVERT_NAME_TO_INTEGER));
    openAs("writer");
    var tx = session.begin();
    try (var rows = session.query("select from Subject")) {
      var record = rows.next().asEntity();
      assertFalse(tx.hasRunRecordLevelSecurityCondition());
      var error = assertThrows(SecurityException.class, () -> session.delete(record));
      assertTrue(error.getMessage().startsWith("Cannot execute security predicate"));
      assertTrue(error.getCause() instanceof NumberFormatException);
    }
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void throwingBeforeUpdatePredicateMarksRequestingTransaction() {
    seed("Subject", "visible");
    bindPolicy("writer", SUBJECT, policy -> policy.setBeforeUpdateRule(CONVERT_NAME_TO_INTEGER));
    openAs("writer");
    var tx = session.begin();
    try (var rows = session.query("select from Subject")) {
      // The predicate reads the original nonnumeric name, not the new numeric text.
      rows.next().asEntity().setProperty("name", "1");
    }
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
    var error = assertThrows(SecurityException.class, session::commit);
    assertTrue(error.getMessage().startsWith("Cannot execute security predicate"));
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void propertyReadMarksTransactionWhenItHidesProperty() {
    seed("Subject", "hidden");
    bindPolicy("reader", SUBJECT + ".name", policy -> policy.setReadRule(READ_NAME));
    openAs("reader");
    var tx = session.begin();
    assertSingleName("Subject", null);
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void propertyWriteMarksRequestingTransactionDuringStorageValidation() {
    seed("Subject", "visible");
    bindPolicy("writer", SUBJECT + ".name", policy -> policy.setBeforeUpdateRule(READ_NAME));
    updateNameAndAssertMarked("renamed");
  }

  @Test
  public void superclassReadRuleMarksTransactionForSubclassRecord() {
    session.createClass("Child", "Subject");
    seed("Child", "visible");
    bindPolicy("reader", SUBJECT, policy -> policy.setReadRule(READ_NAME));
    openAs("reader");
    var tx = session.begin();
    assertSingleName("Child", "visible");
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void classWildcardReadRuleMarksTransaction() {
    seed("Subject", "visible");
    bindPolicy("reader", "database.class.*", policy -> policy.setReadRule(READ_NAME));
    openAs("reader");
    var tx = session.begin();
    assertSingleName("Subject", "visible");
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void readWithoutPolicyDoesNotMarkTransaction() {
    seed("Subject", "visible");
    createCustomReader();
    openAs(CUSTOM_READER);
    var tx = session.begin();
    var role = customReaderRole();
    assertTrue(role.allow(ResourceGeneric.CLASS, "Subject", Role.PERMISSION_READ));
    assertTrue(
        session.getSharedContext().getSecurity().getSecurityPolicies(session, role).isEmpty());
    assertSingleName("Subject", "visible");
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void literalTrueDoesNotMarkTransaction() {
    seed("Subject", "visible");
    bindPolicy("reader", SUBJECT, policy -> {
      policy.setReadRule("true");
      // Keep this class in the policy dispatch map even though READ is unrestricted.
      policy.setDeleteRule("false");
    });
    openAs("reader");
    var tx = session.begin();
    assertSingleName("Subject", "visible");
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void literalFalseHidesRecordWithoutMarkingTransaction() {
    seed("Subject", "visible");
    bindPolicy("reader", SUBJECT, policy -> policy.setReadRule("false"));
    openAs("reader");
    var tx = session.begin();
    assertNoRows("Subject");
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void ruleForAnotherClassDoesNotMarkTransaction() {
    session.createClass("Other");
    seed("Other", "visible");
    createCustomReader();
    bindPolicy(CUSTOM_READER, SUBJECT, policy -> policy.setReadRule(READ_NAME));
    openAs(CUSTOM_READER);
    var tx = session.begin();
    var role = customReaderRole();
    assertTrue(role.allow(ResourceGeneric.CLASS, "Other", Role.PERMISSION_READ));
    var policies = session.getSharedContext().getSecurity().getSecurityPolicies(session, role);
    assertEquals(Set.of(SUBJECT), policies.keySet());
    assertEquals(READ_NAME, policies.get(SUBJECT).getReadRule());
    assertSingleName("Other", "visible");
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void recordPredicateReturnsDenialWithoutStartingTransactionOnIdleSession() {
    openAs("writer");
    DBRecord record = session.computeInTx(tx -> session.newEntity("Subject"));

    // A query starts a read transaction, so call the evaluator on the idle session directly.
    assertFalse(session.isTxActive());
    assertFalse(SecurityEngine.evaluateSecuirtyPolicyPredicate(
        session, SecurityEngine.parsePredicate("1 = 0"), record));
    assertFalse(session.isTxActive());
  }

  @Test
  public void missingRecordPredicateStillAllowsWithoutMarkingTransaction() {
    openAs("writer");
    var tx = session.begin();
    DBRecord record = session.newEntity("Subject");
    assertTrue(SecurityEngine.evaluateSecuirtyPolicyPredicate(session, null, record));
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void missingResultPredicateStillThrowsWithoutMarkingTransaction() {
    openAs("writer");
    var tx = session.begin();
    assertThrows(SecurityException.class, () -> SecurityEngine
        .evaluateSecuirtyPolicyPredicate(session, null, new ResultInternal(session)));
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void nestedBeginKeepsMarkAndNextTransactionAfterCommitStartsClear() {
    beginMarkedRead();
    var tx = session.getActiveTransaction();
    assertSame(tx, session.begin());
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
    session.commit();
    session.commit();

    // The session supports starting another transaction on the same transaction object.
    session.begin(tx);
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  @Test
  public void nextTransactionAfterRollbackStartsClear() {
    beginMarkedRead();
    var tx = session.getActiveTransaction();
    session.rollback();

    session.begin(tx);
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
  }

  private void beginMarkedRead() {
    seed("Subject", "visible");
    bindPolicy("reader", SUBJECT, policy -> policy.setReadRule(READ_NAME));
    openAs("reader");
    var tx = session.begin();
    assertSingleName("Subject", "visible");
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  private void updateNameAndAssertMarked(String name) {
    openAs("writer");
    var tx = session.begin();
    try (var rows = session.query("select from Subject")) {
      rows.next().asEntity().setProperty("name", name);
    }
    assertFalse(tx.hasRunRecordLevelSecurityCondition());
    session.commit();
    assertTrue(tx.hasRunRecordLevelSecurityCondition());
  }

  private void seed(String className, String name) {
    session.executeInTx(tx -> session.newEntity(className).setProperty("name", name));
  }

  private void createCustomReader() {
    var security = session.getSharedContext().getSecurity();
    session.executeInTx(tx -> {
      var role = security.createRole(session, CUSTOM_READER);
      role.addRule(session, ResourceGeneric.DATABASE, null, Role.PERMISSION_READ);
      role.addRule(session, ResourceGeneric.SCHEMA, null, Role.PERMISSION_READ);
      role.addRule(session, ResourceGeneric.CLASS, null, Role.PERMISSION_READ);
      role.addRule(session, ResourceGeneric.COLLECTION, null, Role.PERMISSION_READ);
      role.addRule(session, ResourceGeneric.COMMAND, null, Role.PERMISSION_READ);
      role.save(session);
      security.createUser(session, CUSTOM_READER, PASSWORD, new Role[] {role});
    });
  }

  private SecurityRole customReaderRole() {
    var roles = session.getCurrentUser().getRoles();
    assertEquals(1, roles.size());
    var role = roles.iterator().next();
    assertEquals(CUSTOM_READER, role.getName(session));
    assertNull(role.getParentRole());
    return role;
  }

  private void bindPolicy(
      String role, String resource, Consumer<SecurityPolicyImpl> configure) {
    var security = session.getSharedContext().getSecurity();
    session.executeInTx(tx -> {
      var policy = security.createSecurityPolicy(session, "testPolicy");
      policy.setActive(true);
      configure.accept(policy);
      security.saveSecurityPolicy(session, policy);
      security.setSecurityPolicy(session, security.getRole(session, role), resource, policy);
    });
  }

  private void openAs(String user) {
    session.close();
    session = youTrackDB.open(DB_NAME, user, PASSWORD);
  }

  private void assertSingleName(String className, String expected) {
    try (var rows = session.query("select from " + className)) {
      assertTrue(rows.hasNext());
      assertEquals(expected, rows.next().getProperty("name"));
      assertFalse(rows.hasNext());
    }
  }

  private void assertNoRows(String className) {
    try (var rows = session.query("select from " + className)) {
      assertFalse(rows.hasNext());
    }
  }
}
