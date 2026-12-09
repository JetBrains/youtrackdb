package com.jetbrains.youtrackdb.internal.core.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import java.util.List;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;

public class IndexPropertyMembershipTest extends DbTestBase {

  private static final String OWNER = "MembershipOwner";
  private static final String PROPERTY = "p";
  private static final String OTHER_PROPERTY = "q";
  private static final String UNIQUE_INDEX = "MembershipOwner.uniqueP";
  private static final String OTHER_INDEX = "MembershipOwner.otherP";

  private IndexManagerEmbedded manager;
  private SchemaClass owner;

  @Override
  @Before
  public void beforeTest() throws Exception {
    super.beforeTest();
    manager = (IndexManagerEmbedded) session.getSharedContext().getIndexManager();
    owner = session.getMetadata().getSchema().createClass(OWNER);
    owner.createProperty(PROPERTY, PropertyType.STRING);
    owner.createProperty(OTHER_PROPERTY, PropertyType.STRING);
  }

  private Index createIndex(String name, SchemaClass.INDEX_TYPE type, String... fields) {
    owner.createIndex(name, type, fields);
    return manager.getIndex(name);
  }

  @Test
  public void registeredUniqueIndexIsProvenInAnOrdinaryTransaction() {
    var index = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);

    session.begin();
    try {
      assertNull(session.getTxSchemaState());
      assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, index));
    } finally {
      session.rollback();
    }
  }

  @Test
  public void sameNameReplacementDoesNotProveOldIndexMembership() {
    var oldIndex = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);
    manager.dropIndex(session, UNIQUE_INDEX);
    var replacement = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);

    assertNotSame(oldIndex, replacement);
    assertEquals(oldIndex, replacement);
    assertFalse(manager.isRegisteredForProperty(session, OWNER, PROPERTY, oldIndex));
    assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, replacement));
  }

  @Test
  public void propertyBucketProvesEachOfItsIndexesButNotAnIndexOnAnotherProperty() {
    var unique = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);
    var other = createIndex(OTHER_INDEX, SchemaClass.INDEX_TYPE.NOTUNIQUE, PROPERTY);
    var foreign = createIndex("MembershipOwner.q", SchemaClass.INDEX_TYPE.NOTUNIQUE,
        OTHER_PROPERTY);

    assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, unique));
    assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, other));
    assertFalse(manager.isRegisteredForProperty(session, OWNER, PROPERTY, foreign));
  }

  @Test
  public void indexStillRegisteredByNameIsNotProvenAfterItsPropertyMembershipIsRemoved() {
    var removed = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);
    var remaining = createIndex(OTHER_INDEX, SchemaClass.INDEX_TYPE.NOTUNIQUE, PROPERTY);

    // Use the manager's removal path to change only property membership.
    manager.removeClassPropertyIndex(session, removed);

    assertSame(removed, manager.getIndex(UNIQUE_INDEX));
    assertTrue(manager.areIndexed(session, OWNER, PROPERTY));
    assertFalse(manager.isRegisteredForProperty(session, OWNER, PROPERTY, removed));
    assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, remaining));
  }

  @Test
  public void inheritedIndexIsProvenOnlyWhenItsOwnerIsNamed() {
    var index = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);
    var child = session.getMetadata().getSchema().createClass("MembershipChild", owner);

    assertFalse(manager.isRegisteredForProperty(session, child.getName(), PROPERTY, index));
    assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, index));
  }

  @Test
  public void compositeIndexInThePropertyBucketIsNotProven() {
    var composite = createIndex("MembershipOwner.pq", SchemaClass.INDEX_TYPE.NOTUNIQUE,
        PROPERTY, OTHER_PROPERTY);

    assertTrue(manager.areIndexed(session, OWNER, PROPERTY));
    assertFalse(manager.isRegisteredForProperty(session, OWNER, PROPERTY, composite));
  }

  @Test
  public void definitionReportingTwoPropertiesIsNotProvenForOneProperty() {
    var index = manager.createIndex(session, "MembershipOwner.reportedPair",
        SchemaClass.INDEX_TYPE.NOTUNIQUE.name(), new TwoReportedPropertiesDefinition(),
        owner.getCollectionIds(), null, Map.of("ignoreNullValues", true));

    // Registration uses the inherited parameter count of one, so the handle is in the p bucket.
    assertNull(session.getTxSchemaState());
    assertTrue(manager.areIndexed(session, OWNER, PROPERTY));
    assertFalse(manager.getClassInvolvedIndexes(session, OWNER, List.of(PROPERTY)).contains(index));
    assertFalse(manager.isRegisteredForProperty(session, OWNER, PROPERTY, index));
  }

  @Test
  public void unrelatedSchemaChangePreventsProofUntilRollback() {
    var index = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);
    assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, index));

    session.begin();
    try {
      session.getMetadata().getSchema().createClass("MembershipUnrelated");
      assertNotNull(session.getTxSchemaState());
      assertFalse(manager.isRegisteredForProperty(session, OWNER, PROPERTY, index));
    } finally {
      session.rollback();
    }

    assertNull(session.getTxSchemaState());
    assertTrue(manager.isRegisteredForProperty(session, OWNER, PROPERTY, index));
  }

  @Test
  public void unknownOwnerAndUnknownPropertyAreNotProven() {
    var index = createIndex(UNIQUE_INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY);

    assertFalse(manager.isRegisteredForProperty(session, "MissingOwner", PROPERTY, index));
    assertFalse(manager.isRegisteredForProperty(session, OWNER, "missingProperty", index));
  }

  public static final class TwoReportedPropertiesDefinition extends PropertyIndexDefinition {

    public TwoReportedPropertiesDefinition() {
      super(OWNER, PROPERTY, PropertyTypeInternal.STRING);
    }

    @Override
    public List<String> getProperties() {
      return List.of(PROPERTY, OTHER_PROPERTY);
    }

    @Override
    public PropertyTypeInternal[] getTypes() {
      // Storage requires a key type for each reported property when it creates the engine.
      return new PropertyTypeInternal[] {PropertyTypeInternal.STRING, PropertyTypeInternal.STRING};
    }
  }
}
