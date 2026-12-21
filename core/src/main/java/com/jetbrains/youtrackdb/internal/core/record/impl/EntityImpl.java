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
package com.jetbrains.youtrackdb.internal.core.record.impl;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.collection.MultiValue;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityEmbeddedListImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityEmbeddedMapImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityEmbeddedSetImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkListImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkMapIml;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkSetImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.MultiValueChangeEvent.ChangeType;
import com.jetbrains.youtrackdb.internal.core.db.record.MultiValueChangeTimeLine;
import com.jetbrains.youtrackdb.internal.core.db.record.RecordElement;
import com.jetbrains.youtrackdb.internal.core.db.record.StorageBackedMultiValue;
import com.jetbrains.youtrackdb.internal.core.db.record.TrackedMultiValue;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Blob;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge;
import com.jetbrains.youtrackdb.internal.core.db.record.record.EmbeddedEntity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.SchemaException;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.exception.ValidationException;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchemaProperty;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaImmutableClass;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.GlobalProperty;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Identity;
import com.jetbrains.youtrackdb.internal.core.metadata.security.PropertyAccess;
import com.jetbrains.youtrackdb.internal.core.metadata.security.PropertyEncryption;
import com.jetbrains.youtrackdb.internal.core.metadata.security.PropertyEncryptionNone;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedList;
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedMap;
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedSet;
import com.jetbrains.youtrackdb.internal.core.query.collection.links.LinkList;
import com.jetbrains.youtrackdb.internal.core.query.collection.links.LinkMap;
import com.jetbrains.youtrackdb.internal.core.query.collection.links.LinkSet;
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.BinaryField;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.BytesContainer;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.InPlaceComparator;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.ReadBinaryField;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.ReadBytesContainer;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.RecordSerializerBinary;
import com.jetbrains.youtrackdb.internal.core.sql.SQLHelper;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ResultInternal;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailedException;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.BTreeBasedLinkBag;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.RidPair;
import com.jetbrains.youtrackdb.internal.core.util.DateHelper;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Entity representation to handle values dynamically. Can be used in schema-less, schema-mixed and
 * schema-full modes. Fields can be added at run-time. Instances can be reused across calls by using
 * the reset() before re-use.
 */
@SuppressWarnings({"unchecked"})
public class EntityImpl extends RecordAbstract implements Entity {

  public static final char OPPOSITE_LINK_CONTAINER_PREFIX = '#';
  public static final byte RECORD_TYPE = 'd';

  public static final String RESULT_PROPERTY_TYPES = "$propertyTypes";

  // Precision boundaries for safe integer-to-floating-point conversion (matching InPlaceComparator)
  private static final int FLOAT_EXACT_INT_MAX = 1 << 24; // 2^24 = 16_777_216
  private static final long DOUBLE_EXACT_LONG_MAX = 1L << 53; // 2^53
  private int propertiesCount;

  private Map<String, EntityEntry> properties;

  // Guards against re-entrant full deserialization triggered by setDirty()
  // when modifying a partially-deserialized property. See setDirty() for details.
  private boolean deserializingProperties;

  private boolean lazyLoad = true;
  protected WeakReference<RecordElement> owner = null;

  private ImmutableSchema schema;
  private String className;
  private SchemaImmutableClass immutableClazz;

  @Nullable private ArrayList<BTreeBasedLinkBag> linkBagsToDelete;

  private int immutableSchemaVersion = 1;

  public PropertyAccess propertyAccess;
  public PropertyEncryption propertyEncryption;

  private boolean propertyConversionInProgress = false;

  // Zero-copy PageFrame fields (set by fillFromPage, cleared by clearPageFrame)
  @Nullable private PageFrame pageFrame;
  private long pageStamp;
  private int pageContentOffset;
  private int pageContentLength;

  // Reusable container for in-place comparison — avoids allocating a new
  // ReadBytesContainer + ByteBuffer.slice() on every compareFromPageFrame call.
  private final ReadBytesContainer comparisonRbc = new ReadBytesContainer();

  /**
   * Internal constructor used on unmarshalling.
   */
  public EntityImpl(@Nonnull RecordIdInternal recordId, @Nonnull DatabaseSessionEmbedded session) {
    super(recordId, session);
    assert session.assertIfNotActive();

    setup();
  }

  /**
   * Internal constructor used on unmarshalling.
   */
  public EntityImpl(@Nonnull DatabaseSessionEmbedded database,
      RecordIdInternal rid) {
    super(rid, database);
    assert assertIfAlreadyLoaded(rid);

    setup();
  }

  /**
   * Creates a new instance in memory of the specified class.
   * <b>Can be used only for newly created entities</b>
   *
   * @param session    the session the instance will be attached to
   * @param iClassName Class name
   */
  public EntityImpl(@Nonnull RecordIdInternal recordId, @Nonnull DatabaseSessionEmbedded session,
      final String iClassName) {
    super(recordId, session);

    status = STATUS.LOADED;
    assert session.assertIfNotActive();
    setup();
    setClassNameWithoutPropertiesPostProcessing(iClassName);

    var cls = getImmutableSchemaClass(session);
    if (cls != null) {
      if (!isEmbedded() && cls.isAbstract()) {
        throw new SchemaException(session,
            "Standalone entities can be only of non-abstract classes. Provided class : "
                + cls.getName() + " is abstract.");
      }
    }
  }

  /// Returns the name of the property that contains the link bag that is used for tracking
  /// consistency of the links in the database.
  ///
  /// This property is a system property (see [#isSystemProperty(String)]) and is not visible to the
  /// user.
  @Nonnull
  public static String getOppositeLinkBagPropertyName(String propertyName) {
    return OPPOSITE_LINK_CONTAINER_PREFIX + propertyName;
  }

  @Override
  @Nonnull
  public Vertex asVertex() {
    checkForBinding();
    if (this instanceof Vertex vertex) {
      return vertex;
    }

    throw new IllegalStateException("Entity is not a vertex");
  }

  @Override
  public boolean sourceIsParsedByProperties() {
    // A PageFrame-loaded record has source == null but is NOT yet parsed —
    // it needs deserialization at property-access time.
    if (pageFrame != null) {
      return false;
    }
    return super.sourceIsParsedByProperties() || (properties != null && !properties.isEmpty());
  }

  @Nullable @Override
  public Vertex asVertexOrNull() {
    checkForBinding();
    if (this instanceof Vertex vertex) {
      return vertex;
    }

    return null;
  }

  @Override
  public boolean isVertex() {
    checkForBinding();
    if (this instanceof Vertex) {
      return true;
    }

    SchemaClass type = this.getImmutableSchemaClass(session);
    if (type == null) {
      return false;
    }

    return type.isVertexType();
  }

  @Override
  public boolean isEdge() {
    checkForBinding();
    if (this instanceof Edge) {
      return true;
    }

    SchemaClass type = this.getImmutableSchemaClass(session);
    if (type == null) {
      return false;
    }

    return type.isEdgeType();
  }

  @Override
  @Nonnull
  public Edge asEdge() {
    checkForBinding();
    if (this instanceof Edge edge) {
      return edge;
    }

    throw new DatabaseException("Entity is not an edge");
  }

  @Override
  @Nullable public Edge asEdgeOrNull() {
    checkForBinding();
    if (this instanceof Edge edge) {
      return edge;
    }

    return null;
  }

  @Override
  public boolean isProjection() {
    return false;
  }

  List<String> calculatePropertyNames(boolean includeSystemProperties, boolean checkAccess) {
    checkForBinding();

    if (status == RecordElement.STATUS.LOADED && source != null) {
      // DESERIALIZE FIELD NAMES ONLY (SUPPORTED ONLY BY BINARY SERIALIZER)
      final var propertyNames = recordSerializer.getFieldNames(session, this, source);
      if (propertyNames != null) {
        var properties = new ArrayList<String>();
        if (checkAccess && (propertyAccess != null && propertyAccess.hasFilters())) {
          for (var propertyName : propertyNames) {
            if ((includeSystemProperties || !isSystemProperty(propertyName))
                && propertyAccess.isReadable(propertyName)) {
              properties.add(propertyName);
            }
          }
        } else {
          for (var propertyName : propertyNames) {
            if ((includeSystemProperties || !isSystemProperty(propertyName))) {
              properties.add(propertyName);
            }
          }
        }
        return properties;
      }
    }

    checkForProperties();

    if (properties == null || properties.isEmpty()) {
      return new ArrayList<>();
    }

    var properties = new ArrayList<String>();
    if (checkAccess && (propertyAccess != null && propertyAccess.hasFilters())) {
      for (var entry : this.properties.entrySet()) {
        var propertyName = entry.getKey();
        if (entry.getValue().exists() && (includeSystemProperties || !isSystemProperty(
            propertyName)) &&
            propertyAccess.isReadable(propertyName)) {
          properties.add(entry.getKey());
        }
      }
    } else {
      for (var entry : this.properties.entrySet()) {
        if (entry.getValue().exists()) {
          var propertyName = entry.getKey();
          if (includeSystemProperties || !isSystemProperty(propertyName)) {
            properties.add(propertyName);
          }
        }
      }
    }

    return properties;
  }

  @Override
  public @Nonnull List<String> getPropertyNames() {
    return getPropertyNamesInternal(false, true);
  }

  public List<String> getPropertyNamesInternal(boolean includeSystemProperties,
      boolean checkAccess) {
    return calculatePropertyNames(includeSystemProperties, checkAccess);
  }

  /**
   * retrieves a property value from the current entity
   *
   * @param propertyName The property name, it can contain any character (it's not evaluated as an
   *                     expression, as in #eval()
   * @return the property value. Null if the property does not exist.
   */
  @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <RET> RET getProperty(final @Nonnull String propertyName) {
    session.checkCommitOutcomeListenerAccess();
    validatePropertyName(propertyName, true);

    if (!isPropertyAccessible(propertyName)) {
      return null;
    }

    return getPropertyAndChooseReturnValue(propertyName, lazyLoad, true,
        PropertyOperationReturnValue.propertyValue());
  }

  /// Retrieve a property value along with its type from the current entity. If the property does
  /// not exist or is not accessible, this method will return `null`.
  @Nullable public <RET> ValueAndType<RET> getPropertyAndType(final @Nonnull String propertyName) {
    session.checkCommitOutcomeListenerAccess();
    validatePropertyName(propertyName, true);

    if (!isPropertyAccessible(propertyName)) {
      return null;
    }

    return getPropertyAndChooseReturnValue(
        propertyName, lazyLoad, false,
        PropertyOperationReturnValue.propertyValueAndType());
  }

  @Nullable @Override
  public EmbeddedEntity getEmbeddedEntity(@Nonnull String name) {
    var propertyValue = getProperty(name);
    if (propertyValue == null) {
      return null;
    }
    if (propertyValue instanceof EmbeddedEntity entity) {
      return entity;
    }

    throw new DatabaseException("Property " + name + " does not contain an embedded entity");
  }

  @Override
  @Nullable public Entity getEntity(@Nonnull String name) {
    var property = getProperty(name);

    return switch (property) {
      case null -> null;
      case Entity entity -> entity;
      case Identifiable identifiable -> {
        var transaction = session.getActiveTransaction();
        yield transaction.loadEntity(identifiable);
      }
      default -> throw new DatabaseException(session.getDatabaseName(),
          "Property "
              + name
              + " is not an entity property, it is a "
              + property.getClass().getName());
    };
  }

  @Override
  @Nullable public Result getResult(@Nonnull String name) {
    return getEntity(name);
  }

  @Override
  @Nullable public Blob getBlob(@Nonnull String propertyName) {
    var property = getProperty(propertyName);

    return switch (property) {
      case null -> null;
      case Blob blob -> blob;
      case Identifiable identifiable -> {
        var transaction = session.getActiveTransaction();
        yield transaction.loadBlob(identifiable);
      }
      default -> throw new DatabaseException(session.getDatabaseName(),
          "Property "
              + propertyName
              + " is not a blob property, it is a "
              + property.getClass().getName());
    };
  }

  @SuppressWarnings("TypeParameterUnusedInFormals")
  public <RET> RET getPropertyInternal(String name) {
    session.checkCommitOutcomeListenerAccess();
    return getPropertyAndChooseReturnValue(name, isLazyLoad(), false,
        PropertyOperationReturnValue.propertyValue());
  }

  @Nullable @SuppressWarnings("TypeParameterUnusedInFormals")
  public <RET> RET getPropertyInternal(String name, boolean lazyLoad) {
    session.checkCommitOutcomeListenerAccess();
    return getPropertyAndChooseReturnValue(name, lazyLoad, false,
        PropertyOperationReturnValue.propertyValue());
  }

  /// This method will return `null` if the property doesn't exist. If it exists, it'll return
  /// whatever is chosen by `returnValue`.
  @Nullable private <T> T getPropertyAndChooseReturnValue(
      String name, boolean lazyLoad, boolean reuseFrameAdmission,
      PropertyOperationReturnValue<T> returnValue) {
    if (name == null) {
      return null;
    }

    checkBindingState();
    if (!name.isEmpty() && name.charAt(0) == '@') {
      final var value = EntityHelper.getRecordAttribute(this, name);
      if (value != null) {
        return returnValue.choose(null, value);
      }
    }

    checkPropertiesAfterBinding(reuseFrameAdmission, name);

    final var entry = properties.get(name);
    if (entry == null || !entry.exists()) {
      // property doesn't exist, returning null
      return null;
    }

    var value = entry.value;
    if (value == null) {
      return returnValue.choose(entry.type, null);
    }

    if (value instanceof RID rid && lazyLoad) {
      try {
        value = session.load(rid);
      } catch (RecordNotFoundException e) {
        return returnValue.choose(entry.type, null);
      }
    }

    return returnValue.choose(entry.type, convertToGraphElement(value));
  }

  /**
   * Compares a property's value to the given object without triggering full deserialization.
   * Checks the in-memory properties map first; if the property is not yet deserialized, compares
   * directly against the serialized bytes in {@code source}.
   *
   * @return {@link InPlaceResult#TRUE} if equal, {@link InPlaceResult#FALSE} if not equal,
   *     {@link InPlaceResult#FALLBACK} if the comparison could not be performed in-place
   */
  public InPlaceResult isPropertyEqualTo(String name, Object value) {
    checkForBinding();

    if (status != STATUS.LOADED) {
      return InPlaceResult.FALLBACK;
    }
    if (propertyAccess != null && !propertyAccess.isReadable(name)) {
      return InPlaceResult.FALLBACK;
    }

    // Check the deserialized properties map first (without triggering deserialization)
    if (properties != null && properties.containsKey(name)) {
      return compareDeserialized(name, value);
    }

    // Fall back to serialized comparison via source bytes
    if (source != null) {
      return compareFromSource(name, value);
    }

    // Fall back to PageFrame zero-copy comparison
    if (pageFrame != null) {
      return compareFromPageFrame(name, value);
    }

    return InPlaceResult.FALLBACK;
  }

  /**
   * Compares a property's value to the given object, returning ordering information, without
   * triggering full deserialization. Checks the in-memory properties map first; if the property
   * is not yet deserialized, compares directly against the serialized bytes in {@code source}.
   *
   * @return comparison result (negative, zero, positive) or empty if fallback is needed
   */
  public OptionalInt comparePropertyTo(String name, Object value) {
    checkForBinding();

    if (status != STATUS.LOADED) {
      return OptionalInt.empty();
    }
    if (propertyAccess != null && !propertyAccess.isReadable(name)) {
      return OptionalInt.empty();
    }

    // Check the deserialized properties map first (without triggering deserialization)
    if (properties != null && properties.containsKey(name)) {
      return compareDeserializedOrdering(name, value);
    }

    // Fall back to serialized comparison via source bytes
    if (source != null) {
      return compareFromSourceOrdering(name, value);
    }

    // Fall back to PageFrame zero-copy comparison
    if (pageFrame != null) {
      return compareFromPageFrameOrdering(name, value);
    }

    return OptionalInt.empty();
  }

  /**
   * Compare against the deserialized value in the properties map (equality check).
   */
  private InPlaceResult compareDeserialized(String name, Object value) {
    var entry = properties.get(name);
    if (entry == null || !entry.exists()) {
      return InPlaceResult.FALLBACK;
    }
    var entryValue = entry.value;
    if (entryValue == null || value == null) {
      return InPlaceResult.FALLBACK;
    }
    if (entry.type == null) {
      return InPlaceResult.FALLBACK;
    }
    // Non-default collation (e.g. CI) requires collation transforms that
    // in-place comparison does not apply — fall back to the standard path.
    if (hasNonDefaultCollation(name)) {
      return InPlaceResult.FALLBACK;
    }

    // Type-aware comparison using the same conversion logic as InPlaceComparator
    return compareJavaValues(entry.type, entryValue, value);
  }

  /**
   * Compare against the deserialized value in the properties map (ordering).
   */
  private OptionalInt compareDeserializedOrdering(String name, Object value) {
    var entry = properties.get(name);
    if (entry == null || !entry.exists()) {
      return OptionalInt.empty();
    }
    var entryValue = entry.value;
    if (entryValue == null || value == null) {
      return OptionalInt.empty();
    }
    if (entry.type == null) {
      return OptionalInt.empty();
    }
    // Non-default collation (e.g. CI) requires collation transforms that
    // in-place comparison does not apply — fall back to the standard path.
    if (hasNonDefaultCollation(name)) {
      return OptionalInt.empty();
    }

    return compareJavaValuesOrdering(entry.type, entryValue, value);
  }

  /**
   * Returns {@code true} if the named property has a non-default collation
   * (e.g. case-insensitive) in the schema. Properties without a schema definition
   * or with the default collation return {@code false}.
   */
  private boolean hasNonDefaultCollation(String name) {
    var schemaClass = getImmutableSchemaClass(session);
    if (schemaClass == null) {
      return false;
    }
    var prop = schemaClass.getPropertyInternal(name);
    if (prop == null) {
      return false;
    }
    var collate = prop.getCollate();
    return collate != null && !(collate instanceof DefaultCollate);
  }

  /**
   * Compare against the serialized bytes in source using InPlaceComparator (equality check).
   */
  private InPlaceResult compareFromSource(String name, Object value) {
    var field = deserializeFieldForComparison(name, value);
    if (field == null) {
      return InPlaceResult.FALLBACK;
    }
    var dbTimeZone = DateHelper.getDatabaseTimeZone(session);
    // InPlaceComparator.isEqual returns 1 for equal, 0 for not equal
    var result = InPlaceComparator.isEqual(field, value, dbTimeZone);
    if (result.isEmpty()) {
      return InPlaceResult.FALLBACK;
    }
    return result.getAsInt() == 1 ? InPlaceResult.TRUE : InPlaceResult.FALSE;
  }

  /**
   * Compare against the serialized bytes in source using InPlaceComparator (ordering).
   */
  private OptionalInt compareFromSourceOrdering(String name, Object value) {
    var field = deserializeFieldForComparison(name, value);
    if (field == null) {
      return OptionalInt.empty();
    }
    var dbTimeZone = DateHelper.getDatabaseTimeZone(session);
    return InPlaceComparator.compare(field, value, dbTimeZone);
  }

  /**
   * Shared setup for source-bytes comparison: validates preconditions, locates the field
   * in the serialized record, and checks collation. Returns null if any guard fails.
   */
  @Nullable private BinaryField deserializeFieldForComparison(String name, Object value) {
    if (value == null) {
      return null;
    }
    if (propertyEncryption != null && propertyEncryption.isEncrypted(name)) {
      return null;
    }

    var immutableSchema = session.getMetadata().getImmutableSchemaSnapshot();
    var schemaClass = getImmutableSchemaClass(session, immutableSchema);
    var serializer = RecordSerializerBinary.INSTANCE.getSerializer(source[0]);
    var bytes = new BytesContainer(source, 1);
    var field = serializer.deserializeField(
        session, bytes, schemaClass, name, isEmbedded(),
        immutableSchema, propertyEncryption);

    if (field == null) {
      return null;
    }
    if (field.collate != null && !(field.collate instanceof DefaultCollate)) {
      return null;
    }
    return field;
  }

  /**
   * Locates a field in the PageFrame's serialized record and returns a {@link ReadBinaryField}
   * for in-place comparison. Returns null if the field is not found, the record is encrypted,
   * or the field uses a non-default collation.
   *
   * <p>Does not validate the PageFrame stamp — callers must validate after using the result.
   *
   * @param localPageFrame the already-captured PageFrame reference from the caller
   * @param localOffset    the already-captured content offset from the caller
   * @param localLength    the already-captured content length from the caller
   * @param fieldNameBytes pre-computed UTF-8 bytes of the field name (avoids per-call allocation)
   */
  @Nullable private ReadBinaryField deserializeFieldForComparisonFromPageFrame(
      String name, Object value,
      PageFrame localPageFrame, int localOffset, int localLength,
      byte[] fieldNameBytes) {
    if (value == null) {
      return null;
    }
    if (propertyEncryption != null && propertyEncryption.isEncrypted(name)) {
      return null;
    }
    if (localLength <= 0) {
      return null;
    }

    var buf = localPageFrame.getBuffer();
    var serializerVersion = buf.get(localOffset);
    var serializer = RecordSerializerBinary.INSTANCE.getSerializer(serializerVersion);
    comparisonRbc.reset(buf, localOffset + 1, localLength - 1);

    var immutableSchema = session.getMetadata().getImmutableSchemaSnapshot();
    var schemaClass = getImmutableSchemaClass(session, immutableSchema);
    var field = serializer.deserializeField(
        session, comparisonRbc, schemaClass, name, fieldNameBytes, isEmbedded(),
        immutableSchema, propertyEncryption);

    if (field == null) {
      return null;
    }
    if (field.collate() != null && !(field.collate() instanceof DefaultCollate)) {
      return null;
    }
    return field;
  }

  /**
   * Compare against the PageFrame's serialized bytes using InPlaceComparator (equality check).
   * Validates the PageFrame stamp after comparison to detect torn reads from concurrent
   * page modification. Falls back on any RuntimeException because torn reads can
   * manifest as various exception types (BufferUnderflowException, IllegalArgumentException
   * from VarInt decoding, NullPointerException from invalid type/property IDs, etc.).
   */
  private InPlaceResult compareFromPageFrame(String name, Object value) {
    var localPageFrame = this.pageFrame;
    var localStamp = this.pageStamp;
    var localOffset = this.pageContentOffset;
    var localLength = this.pageContentLength;
    if (localPageFrame == null) {
      return InPlaceResult.FALLBACK;
    }

    try {
      var fieldNameBytes = name.getBytes(StandardCharsets.UTF_8);
      var field = deserializeFieldForComparisonFromPageFrame(
          name, value, localPageFrame, localOffset, localLength, fieldNameBytes);
      if (field == null) {
        return InPlaceResult.FALLBACK;
      }
      var dbTimeZone = DateHelper.getDatabaseTimeZone(session);
      var result = InPlaceComparator.isEqual(field, value, dbTimeZone);

      // Validate stamp after reading — detect torn reads
      if (!localPageFrame.validate(localStamp)) {
        return InPlaceResult.FALLBACK;
      }

      if (result.isEmpty()) {
        return InPlaceResult.FALLBACK;
      }
      return result.getAsInt() == 1 ? InPlaceResult.TRUE : InPlaceResult.FALSE;
    } catch (RuntimeException e) {
      // Torn read from concurrent page modification — fall back
      return InPlaceResult.FALLBACK;
    }
  }

  /**
   * Compare against the PageFrame's serialized bytes using InPlaceComparator (ordering).
   * Validates the PageFrame stamp after comparison to detect torn reads from concurrent
   * page modification. Falls back on any RuntimeException because torn reads can
   * manifest as various exception types (BufferUnderflowException, IllegalArgumentException
   * from VarInt decoding, NullPointerException from invalid type/property IDs, etc.).
   */
  private OptionalInt compareFromPageFrameOrdering(String name, Object value) {
    var localPageFrame = this.pageFrame;
    var localStamp = this.pageStamp;
    var localOffset = this.pageContentOffset;
    var localLength = this.pageContentLength;
    if (localPageFrame == null) {
      return OptionalInt.empty();
    }

    try {
      var fieldNameBytes = name.getBytes(StandardCharsets.UTF_8);
      var field = deserializeFieldForComparisonFromPageFrame(
          name, value, localPageFrame, localOffset, localLength, fieldNameBytes);
      if (field == null) {
        return OptionalInt.empty();
      }
      var dbTimeZone = DateHelper.getDatabaseTimeZone(session);
      var result = InPlaceComparator.compare(field, value, dbTimeZone);

      // Validate stamp after reading — detect torn reads
      if (!localPageFrame.validate(localStamp)) {
        return OptionalInt.empty();
      }

      return result;
    } catch (RuntimeException e) {
      // Torn read from concurrent page modification — fall back
      return OptionalInt.empty();
    }
  }

  /**
   * Type-aware equality comparison of two Java values. Handles LINK equality directly
   * (comparing RID components), then delegates to {@link #compareJavaValuesOrdering}
   * for all other types.
   */
  private static InPlaceResult compareJavaValues(
      PropertyTypeInternal type, Object entryValue, Object value) {
    // LINK: equality via RID components (ordering is not supported)
    if (type == PropertyTypeInternal.LINK) {
      return compareLinkJavaValues(entryValue, value);
    }
    var cmp = compareJavaValuesOrdering(type, entryValue, value);
    if (cmp.isEmpty()) {
      return InPlaceResult.FALLBACK;
    }
    return cmp.getAsInt() == 0 ? InPlaceResult.TRUE : InPlaceResult.FALSE;
  }

  /**
   * LINK equality: compare cluster ID and cluster position from both Identifiable instances.
   */
  private static InPlaceResult compareLinkJavaValues(Object entryValue, Object value) {
    if (!(entryValue instanceof Identifiable entryId)
        || !(value instanceof Identifiable valueId)) {
      return InPlaceResult.FALLBACK;
    }
    var entryRid = entryId.getIdentity();
    var valueRid = valueId.getIdentity();
    return (entryRid.getCollectionId() == valueRid.getCollectionId()
        && entryRid.getCollectionPosition() == valueRid.getCollectionPosition())
            ? InPlaceResult.TRUE : InPlaceResult.FALSE;
  }

  /**
   * Type-aware ordering comparison of two Java values, using the same semantics as
   * InPlaceComparator (Float.compare, BigDecimal.compareTo, etc.). Float/Double values
   * are rejected for integer types to match InPlaceComparator's fallback behavior.
   * byte[] uses Arrays.compare since byte[] does not implement Comparable.
   */
  @SuppressWarnings("unchecked")
  private static OptionalInt compareJavaValuesOrdering(
      PropertyTypeInternal type, Object entryValue, Object value) {
    try {
      return switch (type) {
        case INTEGER, LONG, SHORT, BYTE -> {
          if (!(entryValue instanceof Number entryNum) || !(value instanceof Number valNum)) {
            yield OptionalInt.empty();
          }
          // Float/Double -> integer: fall back to match InPlaceComparator behavior
          if (valNum instanceof Float || valNum instanceof Double) {
            yield OptionalInt.empty();
          }
          yield OptionalInt.of(Long.compare(entryNum.longValue(), valNum.longValue()));
        }
        case FLOAT -> {
          if (!(entryValue instanceof Float f) || !(value instanceof Number n)) {
            yield OptionalInt.empty();
          }
          if (value instanceof Double d) {
            yield OptionalInt.of(Double.compare(f, d));
          }
          // Guard: integer values beyond float's exact range must fall back
          // to match InPlaceComparator.convertToFloat precision boundaries
          if (!(n instanceof Float)) {
            long lv = n.longValue();
            if (lv > FLOAT_EXACT_INT_MAX || lv < -FLOAT_EXACT_INT_MAX) {
              yield OptionalInt.empty();
            }
          }
          yield OptionalInt.of(Float.compare(f, n.floatValue()));
        }
        case DOUBLE -> {
          if (!(entryValue instanceof Double d) || !(value instanceof Number n)) {
            yield OptionalInt.empty();
          }
          // Guard: long values beyond double's exact range must fall back
          // to match InPlaceComparator.convertToDouble precision boundaries
          if (n instanceof Long || n instanceof Integer) {
            long lv = n.longValue();
            if (lv > DOUBLE_EXACT_LONG_MAX || lv < -DOUBLE_EXACT_LONG_MAX) {
              yield OptionalInt.empty();
            }
          }
          yield OptionalInt.of(Double.compare(d, n.doubleValue()));
        }
        case DECIMAL -> {
          if (!(entryValue instanceof BigDecimal bd)) {
            yield OptionalInt.empty();
          }
          BigDecimal converted;
          if (value instanceof BigDecimal bdv) {
            converted = bdv;
          } else if (value instanceof Number n) {
            if (n instanceof Double || n instanceof Float) {
              double dv = n.doubleValue();
              if (Double.isNaN(dv) || Double.isInfinite(dv)) {
                yield OptionalInt.empty();
              }
              converted = BigDecimal.valueOf(dv);
            } else {
              converted = BigDecimal.valueOf(n.longValue());
            }
          } else {
            yield OptionalInt.empty();
          }
          yield OptionalInt.of(bd.compareTo(converted));
        }
        case BINARY -> {
          // byte[] does not implement Comparable; use Arrays.compare
          if (entryValue instanceof byte[] entryBytes && value instanceof byte[] valBytes) {
            yield OptionalInt.of(java.util.Arrays.compare(entryBytes, valBytes));
          }
          yield OptionalInt.empty();
        }
        case LINK -> OptionalInt.empty(); // ordering not supported for LINKs
        default -> {
          if (entryValue instanceof Comparable c) {
            try {
              yield OptionalInt.of(c.compareTo(value));
            } catch (ClassCastException e) {
              // compareTo type mismatch — fall back
              yield OptionalInt.empty();
            }
          }
          yield OptionalInt.empty();
        }
      };
    } catch (Exception e) {
      return OptionalInt.empty();
    }
  }

  @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <RET> RET getPropertyOnLoadValue(@Nonnull String name) {
    validatePropertyName(name, false);

    return getPropertyOnLoadValueInternal(name);
  }

  @Override
  public @Nonnull List<String> getDirtyProperties() {
    return getDirtyPropertiesInternal(false, true);
  }

  @Override
  public @Nonnull List<String> getDirtyPropertiesBetweenCallbacks() {
    return getDirtyPropertiesBetweenCallbacksInternal(false, true);
  }

  @Nullable @SuppressWarnings("TypeParameterUnusedInFormals")
  public <RET> RET getPropertyOnLoadValueInternal(@Nonnull String name) {
    checkForBinding();
    checkForProperties();

    var property = properties.get(name);
    if (property != null) {
      var onLoadValue = (RET) property.getOnLoadValue(session);
      if (onLoadValue instanceof LinkBag) {
        throw new IllegalArgumentException(
            "getPropertyOnLoadValue(name) is not designed to work with Edge properties");
      }
      if (onLoadValue instanceof RID orid) {
        if (isLazyLoad()) {
          try {
            return session.load(orid);
          } catch (RecordNotFoundException e) {
            return null;
          }
        } else {
          return onLoadValue;
        }
      }
      if (onLoadValue instanceof DBRecord record) {
        if (isLazyLoad()) {
          return onLoadValue;
        } else {
          return (RET) record.getIdentity();
        }
      }
      return onLoadValue;
    } else {
      return getPropertyInternal(name);
    }
  }

  private static <RET> RET convertToGraphElement(RET value) {
    if (value instanceof Entity entity) {
      if (entity.isVertex()) {
        value = (RET) entity.asVertex();
      } else {
        if (entity.isEdge()) {
          value = (RET) entity.asEdge();
        }
      }
    }
    return value;
  }

  /**
   * This method similar to {@link Result#getProperty(String)} but unlike before mentioned method it
   * does not load links automatically.
   *
   * @param propertyName the name of the link property
   * @return the link property value, or null if the property does not exist
   * @throws IllegalArgumentException if requested property is not a link.
   * @see Result#getProperty(String)
   */
  @Override
  @Nullable public RID getLink(@Nonnull String propertyName) {
    validatePropertyName(propertyName, true);
    if (!isPropertyAccessible(propertyName)) {
      session.checkCommitOutcomeListenerAccess();
      return null;
    }

    return getLinkPropertyInternal(propertyName);
  }

  @Nullable public RID getLinkPropertyInternal(String name) {
    var result = getPropertyInternal(name, false);

    return switch (result) {
      case null -> null;
      case RecordAbstract recordAbstract -> recordAbstract.getIdentity();
      case Identifiable identifiable -> identifiable.getIdentity();
      default -> throw new IllegalArgumentException(
          "Property " + name + " is not a link type, but " + result.getClass().getName());
    };
  }

  @Override
  @Nullable public <T> EmbeddedList<T> getEmbeddedList(@Nonnull String name) {
    var value = getProperty(name);
    if (value == null) {
      return null;
    }

    if (value instanceof EntityEmbeddedListImpl<?> list) {
      return (EmbeddedList<T>) list;
    }

    throw new DatabaseException(
        "Property " + name + " is not an embedded list type, but " + value.getClass().getName());
  }

  @Override
  @Nullable public LinkList getLinkList(@Nonnull String name) {
    var value = getProperty(name);

    if (value == null) {
      return null;
    }

    if (value instanceof EntityLinkListImpl list) {
      return list;
    }

    throw new DatabaseException(
        "Property " + name + " is not a link list type, but " + value.getClass().getName());
  }

  @Override
  @Nullable public <T> EmbeddedMap<T> getEmbeddedMap(@Nonnull String name) {
    var value = getProperty(name);

    if (value == null) {
      return null;
    }

    if (value instanceof EntityEmbeddedMapImpl<?> map) {
      return (EmbeddedMap<T>) map;
    }

    throw new DatabaseException(
        "Property " + name + " is not an embedded map type, but " + value.getClass().getName());
  }

  @Override
  @Nullable public LinkMap getLinkMap(@Nonnull String name) {
    var value = getProperty(name);

    if (value == null) {
      return null;
    }

    if (value instanceof EntityLinkMapIml map) {
      return map;
    }

    throw new DatabaseException(
        "Property " + name + " is not a link map type, but " + value.getClass().getName());
  }

  @Override
  @Nullable public <T> EmbeddedSet<T> getEmbeddedSet(@Nonnull String name) {
    var value = getProperty(name);

    if (value == null) {
      return null;
    }

    if (value instanceof EntityEmbeddedSetImpl<?> set) {
      return (EmbeddedSet<T>) set;
    }

    throw new DatabaseException(
        "Property " + name + " is not an embedded set type, but " + value.getClass().getName());
  }

  @Override
  @Nullable public LinkSet getLinkSet(@Nonnull String name) {
    var value = getProperty(name);

    if (value == null) {
      return null;
    }

    if (value instanceof EntityLinkSetImpl set) {
      return set;
    }

    throw new DatabaseException(
        "Property " + name + " is not a link set type, but " + value.getClass().getName());
  }

  private void validatePropertyUpdate(String propertyName, Object propertyValue,
      boolean allowMetadata) {
    validatePropertyName(propertyName, allowMetadata);
    validatePropertyValue(propertyName, propertyValue);

    if (!isPropertyAccessible(propertyName)) {
      throw new SecurityException("Property " + propertyName + " is not accessible");
    }
  }

  @Override
  public @Nonnull <T> EmbeddedList<T> getOrCreateEmbeddedList(@Nonnull String name) {
    var value = this.<EmbeddedList<T>>getProperty(name);

    if (value == null) {
      value = new EntityEmbeddedListImpl<>(this);
      return (EmbeddedList<T>) setProperty(name, value, PropertyType.EMBEDDEDLIST);
    }

    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedList<T> getOrCreateEmbeddedList(@Nonnull String name,
      @Nonnull PropertyType linkedType) {
    var value = this.<EntityEmbeddedListImpl<T>>getProperty(name);

    if (value == null) {
      value = new EntityEmbeddedListImpl<>(this);
      setProperty(name, value, PropertyType.EMBEDDEDLIST, linkedType);
    } else {
      var linkedTypeProperty = PropertyTypeInternal.getTypeByValue(value);
      if (linkedTypeProperty.getPublicPropertyType() != linkedType) {
        throw new IllegalArgumentException(
            "Property " + name + " is not of type " + linkedType + ", but " + linkedTypeProperty);
      }
    }

    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedList<T> newEmbeddedList(@Nonnull String name) {
    var value = new EntityEmbeddedListImpl<T>(this);
    return (EmbeddedList<T>) setProperty(name, value, PropertyType.EMBEDDEDLIST);
  }

  @Override
  @Nonnull
  public <T> EmbeddedList<T> newEmbeddedList(@Nonnull String name,
      @Nonnull PropertyType linkedType) {
    var value = new EntityEmbeddedListImpl<T>(this);
    setProperty(name, value, PropertyType.EMBEDDEDLIST, linkedType);
    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedList<T> newEmbeddedList(@Nonnull String name, @Nonnull Collection<T> source) {
    var value = (EmbeddedList<T>) PropertyTypeInternal.EMBEDDEDLIST.copy(source, session);
    return (EmbeddedList<T>) setProperty(name, value, PropertyType.EMBEDDEDLIST);
  }

  @Override
  @Nonnull
  public <T> EmbeddedList<T> newEmbeddedList(@Nonnull String name, @Nonnull Collection<T> source,
      @Nonnull PropertyType linkedType) {
    var value = (EmbeddedList<T>) PropertyTypeInternal.EMBEDDEDLIST.copy(source, session);
    setProperty(name, value, PropertyType.EMBEDDEDLIST, linkedType);
    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedList<T> newEmbeddedList(@Nonnull String name, T[] source) {
    var componentType = source.getClass().getComponentType();
    var linkedType = PropertyTypeInternal.getTypeByClass(componentType);

    if (linkedType == null) {
      throw new IllegalArgumentException("Unsupported type: " + componentType);
    }

    var value = (EmbeddedList<T>) PropertyTypeInternal.EMBEDDEDLIST.copy(source, session);
    setProperty(name, value, PropertyType.EMBEDDEDLIST, linkedType.getPublicPropertyType());
    return value;
  }

  @Override
  @Nonnull
  public EmbeddedList<Byte> newEmbeddedList(@Nonnull String name, byte[] source) {
    var value = new EntityEmbeddedListImpl<Byte>(source.length);
    for (var b : source) {
      value.add(b);
    }
    setProperty(name, value, PropertyType.EMBEDDEDLIST, PropertyType.BYTE);
    return value;
  }

  @Override
  @Nonnull
  public EmbeddedList<Short> newEmbeddedList(@Nonnull String name, short[] source) {
    var value = new EntityEmbeddedListImpl<Short>(source.length);
    for (var s : source) {
      value.add(s);
    }

    setProperty(name, value, PropertyType.EMBEDDEDLIST, PropertyType.SHORT);
    return value;
  }

  @Override
  @Nonnull
  public EmbeddedList<Integer> newEmbeddedList(@Nonnull String name, int[] source) {
    var value = new EntityEmbeddedListImpl<Integer>(source.length);
    for (var i : source) {
      value.add(i);
    }

    setProperty(name, value, PropertyType.EMBEDDEDLIST,
        PropertyType.INTEGER);
    return value;
  }

  @Override
  @Nonnull
  public EmbeddedList<Long> newEmbeddedList(@Nonnull String name, long[] source) {
    var value = new EntityEmbeddedListImpl<Long>(source.length);
    for (var l : source) {
      value.add(l);
    }
    setProperty(name, value, PropertyType.EMBEDDEDLIST, PropertyType.LONG);
    return value;
  }

  @Override
  @Nonnull
  public EmbeddedList<Boolean> newEmbeddedList(@Nonnull String name, boolean[] source) {
    var value = new EntityEmbeddedListImpl<Boolean>(source.length);
    for (var b : source) {
      value.add(b);
    }
    setProperty(name, value, PropertyType.EMBEDDEDLIST, PropertyType.BOOLEAN);
    return value;
  }

  @Override
  @Nonnull
  public EmbeddedList<Float> newEmbeddedList(@Nonnull String name, float[] source) {
    var value = new EntityEmbeddedListImpl<Float>(source.length);
    for (var f : source) {
      value.add(f);
    }
    setProperty(name, value, PropertyType.EMBEDDEDLIST, PropertyType.FLOAT);
    return value;
  }

  @Override
  @Nonnull
  public EmbeddedList<Double> newEmbeddedList(@Nonnull String name, double[] source) {
    var value = new EntityEmbeddedListImpl<Double>(source.length);
    for (var d : source) {
      value.add(d);
    }
    setProperty(name, value, PropertyType.EMBEDDEDLIST, PropertyType.DOUBLE);
    return value;
  }

  @Override
  public @Nonnull <T> EmbeddedSet<T> getOrCreateEmbeddedSet(@Nonnull String name) {
    var value = this.<EmbeddedSet<T>>getProperty(name);
    if (value == null) {
      value = new EntityEmbeddedSetImpl<>(this);
      return (EmbeddedSet<T>) setProperty(name, value, PropertyType.EMBEDDEDSET);
    }

    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedSet<T> getOrCreateEmbeddedSet(@Nonnull String name,
      @Nonnull PropertyType linkedType) {
    var value = this.<EmbeddedSet<T>>getProperty(name);
    if (value == null) {
      value = new EntityEmbeddedSetImpl<>(this);
      setProperty(name, value, PropertyType.EMBEDDEDSET, linkedType);
    } else {
      var linkedTypeProperty = PropertyTypeInternal.getTypeByValue(value);
      if (linkedTypeProperty.getPublicPropertyType() != linkedType) {
        throw new IllegalArgumentException(
            "Property " + name + " is not of type " + linkedType + ", but " + linkedTypeProperty);
      }
    }

    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedSet<T> newEmbeddedSet(@Nonnull String name) {
    var value = new EntityEmbeddedSetImpl<T>(this);
    return (EmbeddedSet<T>) setProperty(name, value, PropertyType.EMBEDDEDSET);
  }

  @Override
  @Nonnull
  public <T> EmbeddedSet<T> newEmbeddedSet(@Nonnull String name, @Nonnull PropertyType linkedType) {
    var value = new EntityEmbeddedSetImpl<T>(this);
    setProperty(name, value, PropertyType.EMBEDDEDSET, linkedType);
    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedSet<T> newEmbeddedSet(@Nonnull String name, @Nonnull Collection<T> source) {
    var value = (EmbeddedSet<T>) PropertyTypeInternal.EMBEDDEDSET.copy(source, session);
    return (EmbeddedSet<T>) setProperty(name, value, PropertyType.EMBEDDEDSET);
  }

  @Override
  @Nonnull
  public <T> EmbeddedSet<T> newEmbeddedSet(@Nonnull String name, Collection<T> source,
      @Nonnull PropertyType linkedType) {
    var value = (EmbeddedSet<T>) PropertyTypeInternal.EMBEDDEDSET.copy(source, session);
    setProperty(name, value, PropertyType.EMBEDDEDSET, linkedType);
    return value;
  }

  @Override
  public @Nonnull <T> EmbeddedMap<T> getOrCreateEmbeddedMap(@Nonnull String name) {
    var value = this.<EmbeddedMap<T>>getProperty(name);
    if (value == null) {
      value = new EntityEmbeddedMapImpl<>(this);
      return (EmbeddedMap<T>) setProperty(name, value, PropertyType.EMBEDDEDMAP);
    }

    return value;
  }

  @Override
  @Nonnull
  public <T> Map<String, T> getOrCreateEmbeddedMap(@Nonnull String name,
      @Nonnull PropertyType linkedType) {
    var value = this.<Map<String, T>>getProperty(name);
    if (value == null) {
      value = new EntityEmbeddedMapImpl<>(this);
      setProperty(name, value, PropertyType.EMBEDDEDMAP, linkedType);
    } else {
      var linkedTypeProperty = PropertyTypeInternal.getTypeByValue(value);
      if (linkedTypeProperty.getPublicPropertyType() != linkedType) {
        throw new IllegalArgumentException(
            "Property " + name + " is not of type " + linkedType + ", but " + linkedTypeProperty);
      }
    }

    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedMap<T> newEmbeddedMap(@Nonnull String name) {
    var value = new EntityEmbeddedMapImpl<T>(this);
    return (EmbeddedMap<T>) setProperty(name, value, PropertyType.EMBEDDEDMAP);
  }

  @Override
  public @Nonnull <T> EmbeddedMap<T> newEmbeddedMap(@Nonnull String name,
      @Nonnull PropertyType linkedType) {
    var value = new EntityEmbeddedMapImpl<T>(this);
    setProperty(name, value, PropertyType.EMBEDDEDMAP, linkedType);
    return value;
  }

  @Override
  @Nonnull
  public <T> EmbeddedMap<T> newEmbeddedMap(@Nonnull String name, Map<String, T> source) {
    var value = (EmbeddedMap<T>) PropertyTypeInternal.EMBEDDEDMAP.copy(source, session);
    return (EmbeddedMap<T>) setProperty(name, value, PropertyType.EMBEDDEDMAP);
  }

  @Override
  @Nonnull
  public <T> EmbeddedMap<T> newEmbeddedMap(@Nonnull String name, Map<String, T> source,
      @Nonnull PropertyType linkedType) {
    var value = (EmbeddedMap<T>) PropertyTypeInternal.EMBEDDEDMAP.copy(source, session);
    setProperty(name, value, PropertyType.EMBEDDEDMAP, linkedType);
    return value;
  }

  @Override
  public @Nonnull LinkList getOrCreateLinkList(@Nonnull String name) {
    var value = this.<LinkList>getProperty(name);
    if (value == null) {
      value = new EntityLinkListImpl(this);
      return (LinkList) setProperty(name, value, PropertyType.LINKLIST);
    }

    return value;
  }

  @Override
  @Nonnull
  public LinkList newLinkList(@Nonnull String name) {
    var value = new EntityLinkListImpl(this);
    return (LinkList) setProperty(name, value, PropertyType.LINKLIST);
  }

  @Override
  @Nonnull
  public LinkList newLinkList(@Nonnull String name, Collection<? extends Identifiable> source) {
    var value = new EntityLinkListImpl(this);
    value.addAll(source);
    return (LinkList) setProperty(name, value, PropertyType.LINKLIST);
  }

  @Override
  @Nonnull
  public LinkSet getOrCreateLinkSet(@Nonnull String name) {
    var value = this.<EntityLinkSetImpl>getProperty(name);
    if (value == null) {
      value = new EntityLinkSetImpl(this);
      return (LinkSet) setProperty(name, value, PropertyType.LINKSET);
    }

    return value;
  }

  @Override
  @Nonnull
  public LinkSet newLinkSet(@Nonnull String name) {
    var value = new EntityLinkSetImpl(this);
    return (LinkSet) setProperty(name, value, PropertyType.LINKSET);
  }

  @Override
  @Nonnull
  public LinkSet newLinkSet(@Nonnull String name, Collection<? extends Identifiable> source) {
    var value = new EntityLinkSetImpl(this);
    value.addAll(source);
    return (LinkSet) setProperty(name, value, PropertyType.LINKSET);
  }

  @Override
  @Nonnull
  public LinkMap getOrCreateLinkMap(@Nonnull String name) {
    var value = this.<LinkMap>getProperty(name);
    if (value == null) {
      value = new EntityLinkMapIml(this);
      return (LinkMap) setProperty(name, value, PropertyType.LINKMAP);
    }

    return value;
  }

  @Override
  @Nonnull
  public LinkMap newLinkMap(@Nonnull String name) {
    var value = new EntityLinkMapIml(this);
    return (LinkMap) setProperty(name, value, PropertyType.LINKMAP);
  }

  @Override
  @Nonnull
  public LinkMap newLinkMap(@Nonnull String name,
      Map<String, ? extends Identifiable> source) {
    var value = new EntityLinkMapIml(this);
    value.putAll(source);
    return (LinkMap) setProperty(name, value, PropertyType.LINKMAP);
  }

  protected void validatePropertyName(String propertyName, boolean allowMetadata) {
    if (isCommonPropertyName(propertyName)) {
      return;
    }
    final var c = SchemaShared.checkPropertyNameIfValid(propertyName);
    if (allowMetadata && (propertyName.charAt(0) == '@' || propertyName.charAt(0) == '~')) {
      return;
    }

    if (c != null) {
      throw new IllegalArgumentException(
          "Invalid property name '" + propertyName);
    }

    var firstChar = propertyName.charAt(0);
    if (firstChar != '_' && !Character.isLetter(firstChar)) {
      throw new DatabaseException(
          "Property name has to start with a letter or underscore, provided " + propertyName);
    }
  }

  // The first character is a letter or underscore, so trim leaves it in place.
  // The scan rules out all five forbidden characters before trim.
  // Trim can only shorten the end of this name, so its result cannot contain any of them.
  private static boolean isCommonPropertyName(String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    char first = name.charAt(0);
    if (first != '_' && !isAsciiLetter(first) && !Character.isLetter(first)) {
      return false;
    }
    for (int i = 1, length = name.length(); i < length; i++) {
      char c = name.charAt(i);
      if (c == ':' || c == ',' || c == ';' || c == '=' || c == ' ') {
        return false;
      }
    }
    return true;
  }

  private static boolean isAsciiLetter(char c) {
    int lower = c | 0x20;
    return lower >= 'a' && lower <= 'z';
  }

  /**
   * Moves property values from one entity to another. Only properties with different values are
   * marked as dirty in result of such change. This rule is applied for all properties except of
   * <code>RidBag</code>. Only embedded <code>RidBag</code>s are compared but tree based are
   * always assigned to avoid performance overhead.
   *
   * @param from    Entity from which properties are moved.
   * @param exclude Field names to exclude from move.
   */
  public void movePropertiesFromOtherEntity(@Nonnull EntityImpl from, String... exclude) {
    checkForProperties();
    from.checkForProperties();

    if (from.properties.isEmpty()) {
      return;
    }

    var fromFields = new HashMap<>(from.properties);
    var sameCollection = from.recordId.getCollectionId() == recordId.getCollectionId();
    var excludeSet = new HashSet<String>();

    if (exclude.length > 0) {
      Collections.addAll(excludeSet, exclude);
    }

    for (var mapEntry : fromFields.entrySet()) {
      if (mapEntry.getValue().exists()) {
        var propertyName = mapEntry.getKey();
        if (excludeSet.contains(propertyName)) {
          continue;
        }

        var fromEntry = mapEntry.getValue();
        var currentEntry = properties.get(mapEntry.getKey());
        var currentValue = currentEntry != null ? currentEntry.value : null;
        var fromValue = fromEntry.value;

        var fromType = fromEntry.type;

        from.removePropertyInternal(mapEntry.getKey());

        if (fromValue != null && currentValue == null) {
          setPropertyInternal(propertyName,
              copyRidBagIfNecessary(session, fromValue, sameCollection), fromType);
        } else if (fromValue == null && currentValue != null) {
          setPropertyInternal(propertyName, null, currentEntry.type);
        } else if (fromValue.getClass() != currentValue.getClass()) {
          setPropertyInternal(propertyName,
              copyRidBagIfNecessary(session, fromValue, sameCollection),
              fromType);
        } else {
          if (!(currentValue instanceof LinkBag linkBag)) {
            if (!Objects.equals(fromType, currentEntry.type)) {
              setPropertyInternal(propertyName, fromValue, fromType);
            }
          } else {
            if (linkBag.isEmbedded() || ((LinkBag) fromValue).isEmbedded()) {
              if (!Objects.equals(fromType, currentEntry.type)) {
                setPropertyInternal(propertyName,
                    copyRidBagIfNecessary(session,
                        copyRidBagIfNecessary(session, fromValue, sameCollection), sameCollection),
                    fromType);
              }
            } else {
              setPropertyInternal(propertyName,
                  copyRidBagIfNecessary(session, fromValue, sameCollection), fromType);
            }
          }
        }
      }
    }
  }

  /**
   * All tree based ridbags are partitioned by collections, so if we move entity to another
   * collection we need to copy ridbags to avoid inconsistency.
   */
  private static Object copyRidBagIfNecessary(DatabaseSessionEmbedded seession, Object value,
      boolean sameCollection) {
    if (sameCollection) {
      return value;
    }

    if (!(value instanceof LinkBag linkBag)) {
      return value;
    }

    if (linkBag.isEmbedded()) {
      return linkBag;
    }

    var ridBagCopy = new LinkBag(seession);
    for (var ridPair : linkBag) {
      ridBagCopy.add(ridPair.primaryRid(), ridPair.secondaryRid());
    }

    return ridBagCopy;
  }

  /**
   * Sets a property value
   *
   * @param propertyName  The property name
   * @param propertyValue The property value
   */
  @Override
  public void setProperty(final @Nonnull String propertyName, @Nullable Object propertyValue) {
    setPropertyInternal(propertyName, propertyValue, null, null, PropertyValidationMode.FULL);
  }

  /**
   * Sets a property value
   *
   * @param propertyName  The property name
   * @param propertyValue The property value
   * @param type          Forced type (not auto-determined)
   */
  @Override
  public Object setProperty(@Nonnull String propertyName, Object propertyValue,
      @Nonnull PropertyType type) {
    return setPropertyInternal(
        propertyName, propertyValue,
        PropertyTypeInternal.convertFromPublicType(type), null,
        PropertyValidationMode.FULL);
  }

  @Override
  public void setProperty(@Nonnull String propertyName, @Nullable Object propertyValue,
      @Nonnull PropertyType propertyType, @Nonnull PropertyType linkedType) {

    setPropertyInternal(
        propertyName, propertyValue,
        PropertyTypeInternal.convertFromPublicType(propertyType),
        PropertyTypeInternal.convertFromPublicType(linkedType),
        PropertyValidationMode.FULL);
  }

  /// Set the value of the property and return its computed property type.
  @Nullable public PropertyType setPropertyAndReturnType(@Nonnull String propertyName,
      @Nullable Object propertyValue) {
    return setPropertyAndChooseReturnValue(
        propertyName, propertyValue, null, null,
        PropertyValidationMode.FULL, PropertyOperationReturnValue.propertyType());
  }

  public void compareAndSetPropertyInternal(String name, Object value, PropertyTypeInternal type) {
    checkForBinding();

    var oldValue = getPropertyInternal(name);
    if (!Objects.equals(oldValue, value)) {
      setPropertyInternal(name, value, type);
    }
  }

  public void setPropertyInternal(String name, Object value) {
    setPropertyInternal(name, value, null);
  }

  public void setPropertyInternal(
      String name, Object value,
      @Nullable PropertyTypeInternal type) {
    setPropertyInternal(name, value, type, null, PropertyValidationMode.SKIP);
  }

  public Object setPropertyInternal(
      String name, Object value,
      @Nullable PropertyTypeInternal type,
      @Nullable PropertyTypeInternal linkedType,
      PropertyValidationMode validationMode) {
    return setPropertyAndChooseReturnValue(
        name, value, type, linkedType, validationMode,
        PropertyOperationReturnValue.propertyValue());
  }

  private <T> T setPropertyAndChooseReturnValue(
      String name, Object value,
      @Nullable PropertyTypeInternal type,
      @Nullable PropertyTypeInternal linkedType,
      PropertyValidationMode validationMode,
      PropertyOperationReturnValue<T> returnValue) {
    session.checkCommitOutcomeListenerAccess();
    if (name == null) {
      throw new IllegalArgumentException("Field is null");
    }

    if (name.isEmpty()) {
      throw new IllegalArgumentException("Field name is empty");
    }

    if (validationMode != PropertyValidationMode.SKIP) {
      validatePropertyUpdate(name, value, validationMode == PropertyValidationMode.ALLOW_METADATA);
    }

    checkBindingState();

    if (type == null && value instanceof EntityImpl entity && entity.isEmbedded()) {
      type = PropertyTypeInternal.EMBEDDED;
    }

    if (value instanceof RecordAbstract recordAbstract) {
      recordAbstract.checkForBinding();

      if (recordAbstract.getSession() != session) {
        throw new DatabaseException(getSession().getDatabaseName(),
            "Entity instance is bound to another session instance");
      }
    }

    final var begin = name.charAt(0);
    if (begin == '@') {
      switch (name.toLowerCase(Locale.ROOT)) {
        case EntityHelper.ATTRIBUTE_RID -> {
          throw new DatabaseException(getSession().getDatabaseName(),
              "Attribute " + EntityHelper.ATTRIBUTE_RID + " is read-only");
        }
        case EntityHelper.ATTRIBUTE_VERSION -> {
          if (status == STATUS.UNMARSHALLING) {
            setVersion(Integer.parseInt(value.toString()));
          }
          throw new DatabaseException(getSession().getDatabaseName(),
              "Attribute " + EntityHelper.ATTRIBUTE_VERSION + " is read-only");
        }
        default -> {
          throw new DatabaseException(session.getDatabaseName(),
              "Attribute " + name + " can not be set");
        }
      }
    }

    checkPropertiesAfterBinding(true);

    var entry = properties.get(name);
    final boolean knownProperty;
    final Object oldValue;
    final PropertyTypeInternal oldType;

    if (entry == null) {
      entry = new EntityEntry();

      propertiesCount++;
      properties.put(name, entry);

      entry.markCreated();

      knownProperty = false;
      oldValue = null;
      oldType = null;
    } else {
      knownProperty = entry.exists();
      oldValue = entry.value;
      oldType = entry.type;
    }

    if (value instanceof Enum) {
      value = value.toString();
    }

    var propertyType = derivePropertyType(name, type, value);
    value = convertField(session, this, name, propertyType, linkedType, value);

    if (knownProperty) {
      try {
        if (propertyType == oldType) {
          if (value instanceof byte[] && Arrays.equals((byte[]) value, (byte[]) oldValue)) {
            return returnValue.choose(propertyType, value);
          }
          if (PropertyTypeInternal.isSingleValueType(value) && Objects.equals(oldValue, value)) {
            return returnValue.choose(propertyType, value);
          }
          // skipping the update if the value is the same instance of a multi-value type,
          // otherwise the code below will remove any tracking data from it, and we can lose
          // an update.
          if (oldValue == value) {
            return returnValue.choose(propertyType, value);
          }
        }
      } catch (Exception e) {
        LogManager.instance()
            .warn(
                this,
                "Error on checking the value of property %s against the record %s",
                e,
                name,
                getIdentity());
      }
    }

    preprocessRemovedValue(oldValue);
    value = preprocessAssignedValue(value, propertyType);

    if (oldType != propertyType) {
      entry.type = propertyType;
    }

    entry.disableTracking(this, oldValue);
    entry.value = value;

    if (!entry.exists()) {
      entry.setExists(true);
      propertiesCount++;
    }

    entry.enableTracking(this);

    if (!entry.isChanged()) {
      entry.original = oldValue;
      entry.markChanged();
    }

    markDirtyAfterAdmission();
    return returnValue.choose(propertyType, value);
  }

  private void preprocessRemovedValue(Object oldValue) {
    switch (oldValue) {
      case LinkBag linkBag -> linkBag.setOwner(null);
      case EntityImpl entity -> entity.removeOwner(this);
      case RecordElement recordElement -> {
        if (!(oldValue instanceof Blob)) {
          recordElement.setOwner(null);
        }
      }
      case null, default -> {
      }
    }
  }

  public void setDeserializedPropertyInternal(String name, Object value,
      PropertyTypeInternal propertyType) {
    if (this.properties == null) {
      this.properties = new HashMap<>();
    }

    // If this property was already deserialized (e.g. via partial deserialization)
    // and has been modified in-memory, keep the modified version. Full
    // deserialization from source bytes would overwrite it with the original
    // (pre-modification) data, losing any changes made since the partial
    // deserialization.
    //
    // We check both isModified() (set when tracking is disabled) and
    // getTimeLine() (populated when tracking is enabled, e.g. for LinkBag
    // properties whose changes are recorded via the tracker rather than
    // setting the dirty flag directly).
    var existingEntry = properties.get(name);
    if (existingEntry != null
        && existingEntry.value instanceof TrackedMultiValue<?, ?> tmv) {
      if (tmv.isModified()) {
        return;
      }
      var timeLine = tmv.getTimeLine();
      if (timeLine != null && !timeLine.getMultiValueChangeEvents().isEmpty()) {
        return;
      }
    }

    var entry = new EntityEntry();
    if (existingEntry == null) {
      propertiesCount++;
    }
    properties.put(name, entry);

    value = preprocessAssignedValue(value, propertyType);

    if (propertyType == null) {
      assert value == null;
      propertyType = derivePropertyType(name, null, value);
    }

    entry.type = propertyType;
    entry.value = value;

    entry.enableTracking(this);
  }

  @Nullable private Object preprocessAssignedValue(Object value,
      PropertyTypeInternal propertyType) {
    switch (value) {
      case EntityImpl entity -> {
        if (propertyType == PropertyTypeInternal.EMBEDDED) {
          entity.setOwner(this);
          return entity;
        }

        return entity.getIdentity();
      }
      case StorageBackedMultiValue storageBackedMultiValue -> {
        storageBackedMultiValue.setOwner(this);
      }
      case RecordElement element -> {
        if (!(element instanceof Blob)) {
          element.setOwner(this);
        }
      }
      case RID rid -> {
        value = session.refreshRid(rid);
      }
      case null, default -> {
      }
    }

    return value;
  }

  @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <RET> RET removeProperty(@Nonnull final String name) {
    return removePropertyInternal(name, PropertyValidationMode.FULL);
  }

  public void removePropertyInternal(String name) {
    removePropertyInternal(name, PropertyValidationMode.SKIP);
  }

  @Nullable @SuppressWarnings("TypeParameterUnusedInFormals")
  public <RET> RET removePropertyInternal(String name, PropertyValidationMode validationMode) {

    session.checkCommitOutcomeListenerAccess();
    if (validationMode != PropertyValidationMode.SKIP) {
      validatePropertyName(name, validationMode == PropertyValidationMode.ALLOW_METADATA);
    }
    checkForBinding();
    checkForProperties();

    if (EntityHelper.ATTRIBUTE_RID.equalsIgnoreCase(name)) {
      throw new DatabaseException(session.getDatabaseName(),
          "Attribute " + EntityHelper.ATTRIBUTE_RID + " is read-only");
    } else if (EntityHelper.ATTRIBUTE_VERSION.equalsIgnoreCase(name)) {
      if (EntityHelper.ATTRIBUTE_VERSION.equalsIgnoreCase(name)) {
        throw new DatabaseException(session.getDatabaseName(),
            "Attribute " + EntityHelper.ATTRIBUTE_VERSION + " is read-only");
      }
    } else if (EntityHelper.ATTRIBUTE_CLASS.equalsIgnoreCase(name)) {
      throw new DatabaseException(session.getDatabaseName(),
          "Attribute " + EntityHelper.ATTRIBUTE_CLASS + " is read-only");
    }

    final var entry = properties.get(name);
    if (entry == null) {
      return null;
    }

    var oldValue = entry.value;

    if (entry.exists()) {
      // SAVE THE OLD VALUE IN A SEPARATE MAP
      if (entry.original == null) {
        entry.original = entry.value;
        if (entry.original instanceof TrackedMultiValue<?, ?> trackedMultiValue) {
          trackedMultiValue.rollbackChanges(session.getTransactionInternal());
        }
      }

      entry.value = null;
      entry.setExists(false);
      entry.markChanged();
    } else {
      properties.remove(name);
    }

    propertiesCount--;
    entry.disableTracking(this, oldValue);

    preprocessRemovedValue(oldValue);

    setDirty();

    return (RET) oldValue;
  }

  private static void validatePropertiesSecurity(@Nonnull DatabaseSessionEmbedded session,
      EntityImpl iRecord)
      throws ValidationException {
    iRecord.checkForBinding();

    var security = session.getSharedContext().getSecurity();

    for (var mapEntry : iRecord.properties.entrySet()) {
      var entry = mapEntry.getValue();
      if (entry != null && (entry.isTxChanged() || entry.isTxTrackedModified())) {
        if (!security.isAllowedWrite(session, iRecord, mapEntry.getKey())) {
          throw new SecurityException(session.getDatabaseName(),
              String.format(
                  "Change of property '%s' is not allowed for user '%s'",
                  iRecord.getSchemaClassName() + "." + mapEntry.getKey(),
                  session.getCurrentUser().getName(session)));
        }
      }
    }
  }

  private static void validateProperty(
      DatabaseSessionEmbedded session, ImmutableSchema schema, EntityImpl iRecord,
      ImmutableSchemaProperty p)
      throws ValidationException {
    iRecord.checkForBinding();

    final Object propertyValue;
    var entry = iRecord.properties.get(p.getName());
    if (entry != null && entry.exists()) {
      // AVOID CONVERSIONS: FASTER!
      propertyValue = entry.value;

      if (p.isNotNull() && propertyValue == null)
      // NULLITY
      {
        throw new ValidationException(session.getDatabaseName(),
            "The property '" + p.getFullName() + "' cannot be null, record: " + iRecord);
      }

      if (propertyValue != null && p.getRegexp() != null && p.getType() == PropertyType.STRING) {
        // REGEXP
        if (!((String) propertyValue).matches(p.getRegexp())) {
          throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' does not match the regular expression '"
                  + p.getRegexp()
                  + "'. Field value is: "
                  + propertyValue
                  + ", record: "
                  + iRecord);
        }
      }

    } else {
      if (p.isMandatory()) {
        throw new ValidationException(session.getDatabaseName(),
            "The property '"
                + p.getFullName()
                + "' is mandatory, but not found on record: "
                + iRecord);
      }
      propertyValue = null;
    }

    final var type = p.getType();

    if (propertyValue != null && type != null) {
      // CHECK TYPE
      switch (type) {
        case LINK -> validateLink(schema, session, p, propertyValue, false);
        case LINKLIST -> {
          if (!(propertyValue instanceof EntityLinkListImpl)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as LINKLIST but an incompatible type is used. Value: "
                    + propertyValue);
          }
          validateLinkCollection(session, schema, p, (Collection<Object>) propertyValue, entry);
        }
        case LINKSET -> {
          if (!(propertyValue instanceof EntityLinkSetImpl)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as LINKSET but an incompatible type is used. Value: "
                    + propertyValue);
          }
          validateLinkCollection(session, schema, p, (Collection<Object>) propertyValue, entry);
        }
        case LINKMAP -> {
          if (!(propertyValue instanceof EntityLinkMapIml)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as LINKMAP but an incompatible type is used. Value: "
                    + propertyValue);
          }
          validateLinkCollection(session, schema, p, ((Map<?, Object>) propertyValue).values(),
              entry);
        }
        case LINKBAG -> {
          if (!(propertyValue instanceof LinkBag)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as LINKBAG but an incompatible type is used. Value: "
                    + propertyValue);
          }
          validateLinkCollection(session, schema, p, (Iterable<Object>) propertyValue, entry);
        }
        case EMBEDDED -> validateEmbedded(session, p, propertyValue);
        case EMBEDDEDLIST -> {
          if (!(propertyValue instanceof EntityEmbeddedListImpl<?>)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as EMBEDDEDLIST but an incompatible type is used. Value:"
                    + " "
                    + propertyValue);
          }
          if (p.getLinkedClass() != null) {
            for (var item : ((List<?>) propertyValue)) {
              validateEmbedded(session, p, item);
            }
          } else {
            if (p.getLinkedType() != null) {
              for (var item : ((List<?>) propertyValue)) {
                validateType(session, p, item);
              }
            }
          }
        }
        case EMBEDDEDSET -> {
          if (!(propertyValue instanceof EntityEmbeddedSetImpl<?>)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as EMBEDDEDSET but an incompatible type is used. Value: "
                    + propertyValue);
          }
          if (p.getLinkedClass() != null) {
            for (var item : ((Set<?>) propertyValue)) {
              validateEmbedded(session, p, item);
            }
          } else {
            if (p.getLinkedType() != null) {
              for (var item : ((Set<?>) propertyValue)) {
                validateType(session, p, item);
              }
            }
          }
        }
        case EMBEDDEDMAP -> {
          if (!(propertyValue instanceof EntityEmbeddedMapImpl<?>)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as EMBEDDEDMAP but an incompatible type is used. Value: "
                    + propertyValue);
          }
          if (p.getLinkedClass() != null) {
            for (var colleEntry : ((Map<?, ?>) propertyValue).entrySet()) {
              validateEmbedded(session, p, colleEntry.getValue());
            }
          } else {
            if (p.getLinkedType() != null) {
              for (var collEntry : ((Map<?, ?>) propertyValue).entrySet()) {
                validateType(session, p, collEntry.getValue());
              }
            }
          }
        }
        default -> {
          // other types don't need validation
        }
      }
    }

    if (p.getMin() != null && propertyValue != null) {
      // MIN
      final var min = p.getMin();
      if (p.getMinComparable().compareTo(propertyValue) > 0) {
        switch (p.getType()) {
          case STRING -> throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' contains fewer characters than "
                  + min
                  + " requested");
          case DATE, DATETIME -> throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' contains the date "
                  + propertyValue
                  + " which precedes the first acceptable date ("
                  + min
                  + ")");
          case BINARY -> throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' contains fewer bytes than "
                  + min
                  + " requested");
          case EMBEDDEDLIST, EMBEDDEDSET, LINKLIST, LINKSET, EMBEDDEDMAP, LINKMAP ->
              throw new ValidationException(session.getDatabaseName(),
                  "The property '"
                      + p.getFullName()
                      + "' contains fewer items than "
                      + min
                      + " requested");
          default -> throw new ValidationException(session.getDatabaseName(),
              "The property '" + p.getFullName() + "' is less than " + min);
        }
      }
    }

    if (p.getMaxComparable() != null && propertyValue != null) {
      final var max = p.getMax();
      if (p.getMaxComparable().compareTo(propertyValue) < 0) {
        switch (p.getType()) {
          case STRING -> throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' contains more characters than "
                  + max
                  + " requested");
          case DATE, DATETIME -> throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' contains the date "
                  + propertyValue
                  + " which is after the last acceptable date ("
                  + max
                  + ")");
          case BINARY -> throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' contains more bytes than "
                  + max
                  + " requested");
          case EMBEDDEDLIST, EMBEDDEDSET, LINKLIST, LINKSET, EMBEDDEDMAP, LINKMAP ->
              throw new ValidationException(session.getDatabaseName(),
                  "The property '"
                      + p.getFullName()
                      + "' contains more items than "
                      + max
                      + " requested");
          default -> throw new ValidationException(session.getDatabaseName(),
              "The property '" + p.getFullName() + "' is greater than " + max);
        }
      }
    }

    if (p.isReadonly()) {
      if (entry != null
          && (entry.isTxChanged() || entry.isTxTrackedModified())
          && !entry.isTxCreated()) {
        // check if the property is actually changed by equal.
        // this is due to a limitation in the merge algorithm used server side marking all
        // non-simple properties as dirty
        var orgVal = entry.getOnLoadValue(session);
        var simple =
            propertyValue != null ? PropertyTypeInternal.isSimpleValueType(propertyValue)
                : PropertyTypeInternal.isSimpleValueType(orgVal);
        if (simple || (propertyValue != null && orgVal == null) || propertyValue == null
            || !Objects.deepEquals(propertyValue, orgVal)) {
          throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' is immutable and cannot be altered. Field value is: "
                  + entry.value);
        }
      }
    }
  }

  private static void validateLinkCollection(
      DatabaseSessionEmbedded db, ImmutableSchema schema,
      final SchemaProperty property,
      Iterable<Object> values,
      EntityEntry value) {
    if (property.getLinkedClass() != null) {
      if (value.getTimeLine() != null) {
        var event =
            value.getTimeLine().getMultiValueChangeEvents();
        for (var object : event) {
          if (object.getChangeType() == ChangeType.ADD
              || (object.getChangeType() == ChangeType.UPDATE
                  && object.getValue() != null)) {
            validateLink(schema, db, property, object.getValue(), true);
          }
        }
      } else {
        for (var object : values) {
          validateLink(schema, db, property, object, true);
        }
      }
    }
  }

  private static void validateType(DatabaseSessionEmbedded session, final SchemaProperty p,
      final Object value) {
    if (value != null) {
      try {
        if (PropertyTypeInternal.convertFromPublicType(p.getLinkedType())
            .convert(value, PropertyTypeInternal.convertFromPublicType(p.getLinkedType()),
                p.getLinkedClass(), session)
            == null) {
          throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' has been declared as "
                  + p.getType()
                  + " of type '"
                  + p.getLinkedType()
                  + "' but the value is "
                  + value);
        }
      } catch (DatabaseException e) {
        throw BaseException.wrapException(new ValidationException(session.getDatabaseName(),
            "The property '"
                + p.getFullName()
                + "' has been declared as "
                + p.getType()
                + " of type '"
                + p.getLinkedType()
                + "' but the value is "
                + value),
            e, session);
      }

    }
  }

  private static void validateLink(
      ImmutableSchema schema, @Nonnull DatabaseSessionEmbedded session, final SchemaProperty p,
      final Object propertyValue, boolean allowNull) {
    if (propertyValue == null) {
      if (allowNull) {
        return;
      } else {
        throw new ValidationException(session.getDatabaseName(),
            "The property '"
                + p.getFullName()
                + "' has been declared as "
                + p.getType()
                + " but contains a null record (probably a deleted record?)");
      }
    }

    final RID rid;
    if (propertyValue instanceof RidPair ridPair) {
      rid = ridPair.primaryRid();
    } else if (propertyValue instanceof Identifiable identifiable) {
      rid = identifiable.getIdentity();
    } else {
      throw new ValidationException(session.getDatabaseName(),
          "The property '"
              + p.getFullName()
              + "' has been declared as "
              + p.getType()
              + " but the value is not a record or a record-id");
    }

    final var schemaClass = p.getLinkedClass();
    if (schemaClass != null && !schemaClass.isSubClassOf(Identity.CLASS_NAME)) {
      // DON'T VALIDATE OUSER AND OROLE FOR SECURITY RESTRICTIONS
      if (!schemaClass.hasPolymorphicCollectionId(rid.getCollectionId())) {
        // AT THIS POINT CHECK THE CLASS ONLY IF != NULL BECAUSE IN CASE OF GRAPHS THE RECORD
        // COULD BE PARTIAL
        SchemaClass cls;
        var collectionId = rid.getCollectionId();
        if (collectionId != RID.COLLECTION_ID_INVALID) {
          cls = schema.getClassByCollectionId(rid.getCollectionId());
        } else if (propertyValue instanceof EntityImpl entity) {
          cls = entity.getImmutableSchemaClass(session);
        } else {
          cls = null;
        }

        if (cls != null && !schemaClass.isSuperClassOf(cls)) {
          throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' has been declared as "
                  + p.getType()
                  + " of type '"
                  + schemaClass.getName()
                  + "' but the value is the entity "
                  + rid
                  + " of class '"
                  + cls
                  + "'");
        }
      }
    }
  }

  private static void validateEmbedded(@Nonnull DatabaseSessionEmbedded session,
      final SchemaProperty p,
      final Object propertyValue) {
    if (propertyValue == null) {
      return;
    }
    if (propertyValue instanceof RecordIdInternal) {
      throw new ValidationException(session.getDatabaseName(),
          "The property '"
              + p.getFullName()
              + "' has been declared as "
              + p.getType()
              + " but the value is the RecordID "
              + propertyValue);
    } else {
      if (propertyValue instanceof Identifiable embedded) {
        if (((RecordIdInternal) embedded.getIdentity()).isValidPosition()) {
          throw new ValidationException(session.getDatabaseName(),
              "The property '"
                  + p.getFullName()
                  + "' has been declared as "
                  + p.getType()
                  + " but the value is a entity with the valid RecordID "
                  + propertyValue);
        }

        if (embedded instanceof EntityImpl entity) {
          final var embeddedClass = p.getLinkedClass();
          if (entity.isVertex()) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as "
                    + p.getType()
                    + " with linked class '"
                    + embeddedClass
                    + "' but the record is of class '"
                    + entity.getImmutableSchemaClass(session).getName()
                    + "' that is vertex class");
          }

          if (entity.isEdge()) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as "
                    + p.getType()
                    + " with linked class '"
                    + embeddedClass
                    + "' but the record is of class '"
                    + entity.getImmutableSchemaClass(session).getName()
                    + "' that is edge class");
          }
        }

        final var embeddedClass = p.getLinkedClass();
        if (embeddedClass != null) {
          if (!(embedded instanceof EntityImpl entity)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as "
                    + p.getType()
                    + " with linked class '"
                    + embeddedClass
                    + "' but the record was not a entity");
          }

          if (entity.getImmutableSchemaClass(session) == null) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as "
                    + p.getType()
                    + " with linked class '"
                    + embeddedClass
                    + "' but the record has no class");
          }

          if (!entity.getImmutableSchemaClass(session).isSubClassOf(embeddedClass)) {
            throw new ValidationException(session.getDatabaseName(),
                "The property '"
                    + p.getFullName()
                    + "' has been declared as "
                    + p.getType()
                    + " with linked class '"
                    + embeddedClass
                    + "' but the record is of class '"
                    + entity.getImmutableSchemaClass(session).getName()
                    + "' that is not a subclass of that");
          }

          entity.validate();
        }

      } else {
        throw new ValidationException(session.getDatabaseName(),
            "The property '"
                + p.getFullName()
                + "' has been declared as "
                + p.getType()
                + " but an incompatible type is used. Value: "
                + propertyValue + " . Value class is :" + propertyValue.getClass());
      }
    }
  }

  public boolean hasSameContentOf(final EntityImpl iOther) {
    iOther.checkForBinding();
    checkForBinding();

    return EntityHelper.hasSameContentOf(this, session, iOther, session, null);
  }

  @Override
  public byte[] toStream() {
    checkForBinding();

    // If loaded from PageFrame but not yet deserialized, trigger deserialization
    // so the serializer can produce bytes from the parsed properties.
    if (source == null && pageFrame != null) {
      checkForProperties();
    }

    var prev = status;
    status = STATUS.MARSHALLING;
    try {
      if (source == null) {
        source = recordSerializer.toStream(session, this);
      }
    } finally {
      status = prev;
    }

    return source;
  }

  public void copyProperties(EntityImpl entity) {
    for (var propertyName : entity.getPropertyNames()) {
      var propertyValue = entity.getProperty(propertyName);

      if (propertyValue == null) {
        setProperty(propertyName, null);
      } else {
        var type = PropertyTypeInternal.convertFromPublicType(entity.getPropertyType(propertyName));
        setProperty(propertyName, type.copy(propertyValue, session));
      }
    }
  }

  /**
   * Returns the entity as Map String,Object . If the entity has identity, then the @rid entry is
   * valued. If the entity has a class, then the @class entry is valued.
   *
   * @since 2.0
   */
  @Override
  public @Nonnull Map<String, Object> toMap() {
    return toMap(true);
  }

  @Override
  @Nonnull
  public Map<String, Object> toMap(boolean includeMetadata) {
    checkForBinding();
    checkForProperties();

    final Map<String, Object> map = new LinkedHashMap<>();
    if (includeMetadata) {
      if (isEmbedded()) {
        map.put(EntityHelper.ATTRIBUTE_EMBEDDED, true);
      } else {
        if (recordId.isValidPosition()) {
          map.put(EntityHelper.ATTRIBUTE_RID, recordId.copy());
        }
      }

      if (className != null) {
        map.put(EntityHelper.ATTRIBUTE_CLASS, className);
      }

      if (!isEmbedded()) {
        if (isDirty()) {
          map.put(EntityHelper.ATTRIBUTE_VERSION, getVersion() + 1);
        } else {
          map.put(EntityHelper.ATTRIBUTE_VERSION, getVersion());
        }
      }
    }

    for (var entry : properties.entrySet()) {
      var propertyName = entry.getKey();
      var propertyEntry = entry.getValue();

      if (!propertyEntry.exists()) {
        continue;
      }
      var value = propertyEntry.value;

      if (propertyAccess == null || propertyAccess.isReadable(propertyName)) {
        if (!isSystemProperty(propertyName)) {
          map.put(propertyName, ResultInternal.toMapValue(value, true));
        }
      }
    }

    return map;
  }

  /**
   * Dumps the instance as string.
   */
  @Override
  public String toString() {
    if (isUnloaded()) {
      return "Unloaded record {" + getIdentity() + ", v" + getVersion() + "}";
    }

    return toString(new HashSet<>());
  }

  /**
   * Returns the set of property names.
   */
  public String[] propertyNames() {
    return getPropertyNames().toArray(new String[0]);
  }

  /**
   * Returns the array of property values.
   */
  public Object[] propertyValues() {
    var propertyNames = calculatePropertyNames(false, true);

    if (propertyNames != null) {
      var values = new Object[propertyNames.size()];

      var index = 0;
      for (var name : propertyNames) {
        values[index] = getProperty(name);
        index++;
      }
      return values;
    }

    return new Object[0];
  }

  public EntityImpl setPropertyInChain(final String iFieldName, Object iPropertyValue) {
    setProperty(iFieldName, iPropertyValue);
    return this;
  }

  /**
   * Fills a entity passing the property names/values.
   */
  public EntityImpl properties(
      final String propertyName, final Object propertyValue, final Object... properties) {
    checkForBinding();

    if (properties != null && properties.length % 2 != 0) {
      throw new IllegalArgumentException("Fields must be passed in pairs as name and value");
    }

    setProperty(propertyName, propertyValue);
    if (properties != null && properties.length > 0) {
      for (var i = 0; i < properties.length; i += 2) {
        final var iFieldName1 = properties[i].toString();
        setProperty(iFieldName1, properties[i + 1]);
      }
    }
    return this;
  }

  @Override
  public void updateFromResult(@Nonnull Result result) {
    checkForBinding();

    var cls = getImmutableSchemaClass(this.session);
    Map<String, String> propertyTypes = null;

    if (result instanceof ResultInternal resultInternal) {
      propertyTypes = (Map<String, String>) resultInternal.getMetadata(RESULT_PROPERTY_TYPES);
    }
    if (propertyTypes == null) {
      propertyTypes = Collections.emptyMap();
    }

    for (var propertyName : result.getPropertyNames()) {
      var value = result.getProperty(propertyName);
      if (propertyName.charAt(0) == '@') {
        switch (propertyName) {
          case EntityHelper.ATTRIBUTE_CLASS -> {
            if (!Objects.equals(getSchemaClassName(), value)) {
              throw new IllegalArgumentException("Invalid  entity class name provided: "
                  + value + " expected: " + getSchemaClassName());
            }
          }
          case EntityHelper.ATTRIBUTE_RID -> {
            if (value instanceof RecordIdInternal rid) {
              if (!rid.equals(recordId)) {
                throw new IllegalArgumentException("Invalid  entity record id provided: "
                    + rid + " expected: " + recordId);
              }
            } else {
              throw new IllegalArgumentException("Invalid  entity record id provided: "
                  + value + " expected: " + recordId);
            }
          }
          case EntityHelper.ATTRIBUTE_EMBEDDED -> {
            if (Boolean.parseBoolean(value.toString()) != isEmbedded()) {
              throw new IllegalArgumentException("Invalid  entity embedded flag provided: "
                  + value + " expected: " + isEmbedded());
            }
          }
          case EntityHelper.ATTRIBUTE_VERSION -> {
            //skip it
          }
          default -> {
            throw new IllegalArgumentException(
                "Invalid  entity attribute provided: " + propertyName);
          }
        }
      }
      if (isSystemProperty(propertyName)) {
        throw new IllegalArgumentException(
            "System properties can not be updated from result : " + propertyName);
      }

      var property = cls != null ? cls.getProperty(propertyName) : null;
      var type = property != null ? property.getType() : null;

      if (type == null) {
        var typeName = propertyTypes.get(propertyName);

        if (typeName != null) {
          type = PropertyTypeInternal.valueOf(typeName).getPublicPropertyType();
        }
      }

      switch (type) {
        case LINKLIST -> updateLinkListFromMapValue(value, propertyName);
        case LINKSET -> updateLinkSetFromMapValue(value, propertyName);
        case LINKBAG -> updateLinkBagFromMapValue(value, session, propertyName);
        case LINKMAP -> updateLinkMapFromMapValue(value, propertyName);
        case EMBEDDEDLIST -> updateEmbeddedListFromMapValue(session, value, propertyName);
        case EMBEDDEDSET -> updateEmbeddedSetFromMapValue(session, value, propertyName);
        case EMBEDDEDMAP -> updateEmbeddedMapFromMapValue(session, value, propertyName);
        case EMBEDDED -> updateEmbeddedFromMapValue(value, session, propertyName);
        case null -> updatePropertyFromNonTypedMapValue(value, session, propertyName);
        default -> setPropertyInternal(propertyName, value);
      }
    }
  }

  /**
   * Fills a entity passing the property names/values as a Map String,Object where the keys are the
   * property names and the values are the property values. It accepts also @rid for record id and
   */
  @Override
  public void updateFromMap(@Nonnull final Map<String, ?> map) {
    checkForBinding();

    var cls = getImmutableSchemaClass(this.session);
    for (var entry : map.entrySet()) {
      var key = entry.getKey();
      if (key.isEmpty()) {
        continue;
      }

      if (key.equals(EntityHelper.ATTRIBUTE_CLASS)) {
        var className = (String) entry.getValue();

        if (className == null) {
          throw new IllegalArgumentException("Invalid  entity class name provided: " + className);
        }

        if (!Objects.equals(getSchemaClassName(), className)) {
          var immutableSchemaClass = getImmutableSchemaClass(session);
          var providedClass = schema.getClass(className);

          if (!providedClass.equals(immutableSchemaClass)) {
            throw new IllegalArgumentException("Invalid  entity class name provided: "
                + className + " expected: " + getSchemaClassName());
          }
        }
      }

      if (key.equals(EntityHelper.ATTRIBUTE_RID)) {
        var ridValue = entry.getValue();
        RecordIdInternal rid;

        if (ridValue instanceof RecordIdInternal ridVal) {
          rid = ridVal;
        } else if (ridValue instanceof String ridString) {
          rid = RecordIdInternal.fromString(ridString, false);
        } else {
          throw new IllegalArgumentException("Invalid  entity record id provided: " + ridValue);
        }

        if (!rid.equals(recordId)) {
          throw new IllegalArgumentException("Invalid  entity record id provided: "
              + rid + " expected: " + recordId);
        }
      }

      if (key.equals(EntityHelper.ATTRIBUTE_EMBEDDED)) {
        var embedded = (Boolean) entry.getValue();

        if (embedded == null) {
          throw new IllegalArgumentException("Invalid  entity embedded flag provided: " + embedded);
        }

        if (embedded != isEmbedded()) {
          throw new IllegalArgumentException("Invalid  entity embedded flag provided: "
              + embedded + " expected: " + isEmbedded());
        }
      }

      if (key.equals(EntityHelper.ATTRIBUTE_VERSION)) {
        var version = (Integer) entry.getValue();
        if (version == null) {
          throw new IllegalArgumentException("Invalid  entity version provided: " + version);
        }
        if (version != getVersion()) {
          throw new IllegalArgumentException("Invalid  entity version provided: "
              + version + " expected: " + getVersion());
        }
      }

      if (key.charAt(0) == '@') {
        continue;
      }
      if (isSystemProperty(key)) {
        throw new IllegalArgumentException(
            "System properties can not be updated from map : " + key);
      }

      var property = cls != null ? cls.getProperty(key) : null;
      var type = property != null ? property.getType() : null;

      switch (type) {
        case LINKLIST -> updateLinkListFromMapValue(entry.getValue(), key);
        case LINKSET -> updateLinkSetFromMapValue(entry.getValue(), key);
        case LINKBAG -> updateLinkBagFromMapValue(entry.getValue(), session, key);
        case LINKMAP -> updateLinkMapFromMapValue(entry.getValue(), key);
        case EMBEDDEDLIST -> updateEmbeddedListFromMapValue(session, entry.getValue(), key);
        case EMBEDDEDSET -> updateEmbeddedSetFromMapValue(session, entry.getValue(), key);
        case EMBEDDEDMAP -> updateEmbeddedMapFromMapValue(session, entry.getValue(), key);
        case EMBEDDED -> updateEmbeddedFromMapValue(entry.getValue(), session, key);
        case null -> updatePropertyFromNonTypedMapValue(entry.getValue(), session, key);
        default -> setPropertyInternal(key, entry.getValue());
      }
    }
  }

  private void updatePropertyFromNonTypedMapValue(Object value,
      DatabaseSessionEmbedded session, String key) {
    value = convertMapValue(session, value);
    setPropertyInternal(key, value);
  }

  private Object convertMapValue(DatabaseSessionEmbedded session, Object value) {
    if (value instanceof Map<?, ?>) {
      var mapValue = (Map<String, ?>) value;

      var className = mapValue.get(EntityHelper.ATTRIBUTE_CLASS);
      var rid = mapValue.get(EntityHelper.ATTRIBUTE_RID);
      var embedded = mapValue.get(EntityHelper.ATTRIBUTE_EMBEDDED);

      if (embedded != null && Boolean.parseBoolean(embedded.toString())) {
        Entity embeddedEntity;
        if (className != null) {
          embeddedEntity = session.newEmbeddedEntity(className.toString());
        } else {
          embeddedEntity = session.newEmbeddedEntity();
        }

        embeddedEntity.updateFromMap(mapValue);
        value = embeddedEntity;
      } else if (rid != null) {
        var record = session.load(RecordIdInternal.fromString(rid.toString(), false));
        if (record instanceof EntityImpl entity) {
          if (className != null && !className.equals(entity.getSchemaClassName())) {
            throw new IllegalArgumentException("Invalid  entity class name provided: "
                + className + " expected: " + entity.getSchemaClassName());
          }
          entity.updateFromMap(mapValue);
          value = entity;
        } else if (record instanceof Blob) {
          if (mapValue.size() > 1) {
            throw new IllegalArgumentException(
                "Invalid value for LINK: " + value);
          }
          value = record;
        } else {
          throw new IllegalArgumentException(
              "Invalid value, record expectd, provided : " + value);
        }
      } else if (className != null) {
        var entity = session.newEntity(className.toString());
        entity.updateFromMap(mapValue);
        value = entity;
      } else {
        var trackedMap = new EntityEmbeddedMapImpl<>(this);
        for (var mapEntry : mapValue.entrySet()) {
          trackedMap.put(mapEntry.getKey(), convertMapValue(session, mapEntry.getValue()));
        }
        value = trackedMap;
      }
    } else if (value instanceof List<?> list) {
      var trackedList = new EntityEmbeddedListImpl<>(this);
      for (var item : list) {
        trackedList.add(convertMapValue(session, item));
      }
      value = trackedList;
    } else if (value instanceof Set<?> set) {
      var trackedSet = new EntityEmbeddedSetImpl<>(this);
      for (var item : set) {
        trackedSet.add(convertMapValue(session, item));
      }
      value = trackedSet;
    }

    return value;
  }

  private void updateEmbeddedFromMapValue(Object value, DatabaseSessionEmbedded session,
      String key) {
    Entity embedded;
    if (value instanceof Map<?, ?> mapValue) {
      embedded = session.newEmbeddedEntity();
      embedded.updateFromMap((Map<String, ?>) mapValue);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for EMBEDDED: " + value);
    }

    setPropertyInternal(key, embedded);
  }

  private void updateEmbeddedMapFromMapValue(DatabaseSessionEmbedded session,
      Object value, String key) {
    if (value instanceof Map<?, ?> mapValue) {
      var embeddedMap = new EntityEmbeddedMapImpl<>(this);
      for (var mapEntry : mapValue.entrySet()) {
        embeddedMap.put(mapEntry.getKey().toString(),
            convertMapValue(session, mapEntry.getValue()));
      }
      setPropertyInternal(key, embeddedMap);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for EMBEDDEDMAP: " + value);
    }
  }

  private void updateEmbeddedSetFromMapValue(DatabaseSessionEmbedded session,
      Object value, String key) {
    if (value instanceof Collection<?> collection) {
      var embeddedSet = new EntityEmbeddedSetImpl<>(this);
      for (var item : collection) {
        embeddedSet.add(convertMapValue(session, item));
      }
      setPropertyInternal(key, embeddedSet);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for EMBEDDEDSET: " + value);
    }
  }

  private void updateEmbeddedListFromMapValue(DatabaseSessionEmbedded session,
      Object value, String key) {
    if (value instanceof Collection<?> collection) {
      var embeddedList = new EntityEmbeddedListImpl<>(this);
      for (var item : collection) {
        embeddedList.add(convertMapValue(session, item));
      }
      setPropertyInternal(key, embeddedList);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for EMBEDDEDLIST: " + value);
    }
  }

  private void updateLinkMapFromMapValue(Object value, String key) {
    if (value instanceof Map<?, ?> mapValue) {
      var linkMap = new EntityLinkMapIml(this);
      for (var mapEntry : mapValue.entrySet()) {
        if (mapEntry.getKey() instanceof String keyString) {
          if (mapEntry.getValue() instanceof Identifiable identifiable) {
            linkMap.put(keyString, identifiable);
          } else {
            throw new IllegalArgumentException(
                "Invalid value for LINKMAP: " + mapEntry.getValue());
          }
        } else {
          throw new IllegalArgumentException(
              "Invalid key for LINKMAP: " + mapEntry.getKey());
        }
      }
      setPropertyInternal(key, linkMap);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for LINKMAP: " + value);
    }
  }

  private void updateLinkBagFromMapValue(Object value, DatabaseSessionEmbedded session,
      String key) {
    if (value instanceof Collection<?> collection) {
      var linkBag = new LinkBag(session);
      for (var item : collection) {
        if (item instanceof Identifiable identifiable) {
          linkBag.add(identifiable.getIdentity());
        } else {
          throw new IllegalArgumentException("Invalid value for LINKBAG: " + item);
        }
      }
      setPropertyInternal(key, linkBag);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for LINKBAG: " + value);
    }
  }

  private void updateLinkSetFromMapValue(Object value, String key) {
    if (value instanceof Collection<?> collection) {
      var linkSet = new EntityLinkSetImpl(this);
      for (var item : collection) {
        if (item instanceof Identifiable identifiable) {
          linkSet.add(identifiable);
        } else {
          throw new IllegalArgumentException("Invalid value for LINKSET: " + item);
        }
      }
      setPropertyInternal(key, linkSet);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for LINKSET: " + value);
    }
  }

  private void updateLinkListFromMapValue(Object value, String key) {
    if (value instanceof Collection<?> collection) {
      var linkList = new EntityLinkListImpl(session);
      for (var item : collection) {
        if (item instanceof Identifiable identifiable) {
          linkList.add(identifiable);
        } else {
          throw new IllegalArgumentException("Invalid value for LINKLIST: " + item);
        }
      }
      setPropertyInternal(key, linkList);
    } else {
      throw new IllegalArgumentException(
          "Invalid value for LINKLIST: " + value);
    }
  }

  @Override
  public final EntityImpl updateFromJSON(final String iSource, final String iOptions) {
    return super.updateFromJSON(iSource, iOptions);
  }

  /**
   * Returns list of changed properties. There are two types of changes:
   *
   * <ol>
   *   <li>Value of property itself was changed by calling of {@link #setProperty(String, Object)} method for
   *       example.
   *   <li>Internal state of property was changed but was not saved. This case currently is applicable
   *       for for collections only.
   * </ol>
   */
  public List<String> getDirtyPropertiesBetweenCallbacksInternal(boolean includeSystemFields,
      boolean checkAccess) {
    checkForBinding();

    if (properties == null || properties.isEmpty()) {
      return Collections.emptyList();
    }

    final List<String> dirtyFields = new ArrayList<>();
    for (var entry : properties.entrySet()) {
      var propertyName = entry.getKey();

      if (checkAccess) {
        if (includeSystemFields || !isSystemProperty(propertyName)) {
          if (propertyAccess == null || propertyAccess.isReadable(propertyName)) {
            if (entry.getValue().isChanged() || entry.getValue().isTrackedModified()) {
              dirtyFields.add(propertyName);
            }
          }
        }
      } else if (includeSystemFields || !isSystemProperty(propertyName)) {
        if (entry.getValue().isChanged() || entry.getValue().isTrackedModified()) {
          dirtyFields.add(propertyName);
        }
      }
    }

    return Collections.unmodifiableList(dirtyFields);
  }

  @Nonnull
  public List<String> getDirtyPropertiesInternal(boolean includeSystemProperties,
      boolean checkAccess) {
    checkForBinding();

    if (properties == null || properties.isEmpty()) {
      return Collections.emptyList();
    }

    final List<String> dirtyFields = new ArrayList<>();
    for (var entry : properties.entrySet()) {
      var propertyName = entry.getKey();
      if (checkAccess) {
        if (includeSystemProperties || !isSystemProperty(propertyName)) {
          if (propertyAccess == null || propertyAccess.isReadable(propertyName)) {
            if (entry.getValue().isTxChanged() || entry.getValue().isTxTrackedModified()) {
              dirtyFields.add(propertyName);
            }
          }
        }
      } else if (includeSystemProperties || !isSystemProperty(propertyName)) {
        if (entry.getValue().isTxChanged() || entry.getValue().isTxTrackedModified()) {
          dirtyFields.add(propertyName);
        }
      }
    }

    return Collections.unmodifiableList(dirtyFields);
  }

  /**
   * Returns the original value of a property before it has been changed.
   *
   * @param iFieldName Property name to retrieve the original value
   */
  @Nullable public Object getOriginalValue(final String iFieldName) {
    checkForBinding();

    if (properties != null) {
      var entry = properties.get(iFieldName);
      if (entry != null) {
        return entry.original;
      }
    }

    return null;
  }

  @Nullable public MultiValueChangeTimeLine<Object, Object> getCollectionTimeLine(final String iFieldName) {
    checkForBinding();

    var entry = properties != null ? properties.get(iFieldName) : null;
    return entry != null ? entry.getTimeLine() : null;
  }

  /**
   * Checks if a property exists.
   *
   * @return True if exists, otherwise false.
   */
  @Override
  public boolean hasProperty(final @Nonnull String propertyName) {
    checkForBinding();

    if (checkForProperties(propertyName)
        && (propertyAccess == null || propertyAccess.isReadable(propertyName))) {
      var entry = properties.get(propertyName);
      return entry != null && entry.exists();
    } else {
      return false;
    }
  }

  @Override
  public @Nonnull Result detach() {
    checkForBinding();
    checkForProperties();

    var result = new ResultInternal(session);
    convertToResult(result);
    result.setSession(null);
    return result;
  }

  /// Checks if passed in property name is a name of system property.
  ///
  /// System properties are not exposed to the user and are used internally by YouTrackDB.
  ///
  /// Property is treated to be system property if it starts with non-letter character except of '_'
  /// .
  public static boolean isSystemProperty(String propertyName) {
    if (propertyName != null && !propertyName.isEmpty()) {
      var firstChar = propertyName.charAt(0);
      return firstChar != '_' && !Character.isLetter(firstChar);
    }

    return false;
  }

  private void convertToResult(ResultInternal result) {
    var propertyTypes = new HashMap<String, String>();

    var cls = getImmutableSchemaClass(session);
    for (var entry : properties.entrySet()) {
      var name = entry.getKey();

      if (propertyAccess == null || propertyAccess.isReadable(name)) {
        result.setProperty(name, entry.getValue().value);

        SchemaProperty prop = null;
        if (cls != null) {
          prop = cls.getProperty(name);
        }
        PropertyTypeInternal propertyType = null;
        if (prop != null) {
          propertyType = PropertyTypeInternal.convertFromPublicType(prop.getType());
        }
        if (propertyType == null) {
          propertyType = entry.getValue().type;
        }
        if (propertyType == null) {
          propertyType = PropertyTypeInternal.getTypeByValue(entry.getValue().value);
        }
        if (propertyType != null) {
          propertyTypes.put(name, propertyType.getName());
        }
      }
    }

    if (className != null) {
      result.setProperty(EntityHelper.ATTRIBUTE_CLASS, className);
    }
    if (!isEmbedded()) {
      result.setProperty(EntityHelper.ATTRIBUTE_RID, recordId);
      if (isDirty()) {
        result.setProperty(EntityHelper.ATTRIBUTE_VERSION, recordVersion + 1);
      } else {
        result.setProperty(EntityHelper.ATTRIBUTE_VERSION, recordVersion);
      }
    } else {
      result.setProperty(EntityHelper.ATTRIBUTE_EMBEDDED, true);
    }

    result.setMetadata(RESULT_PROPERTY_TYPES, propertyTypes);
  }

  /**
   * Returns true if the record has some owner.
   */
  public boolean hasOwners() {
    return owner != null && owner.get() != null;
  }

  @Override
  public RecordElement getOwner() {
    if (owner == null) {
      return null;
    }
    return owner.get();
  }

  @Deprecated
  public Iterable<RecordElement> getOwners() {
    if (owner == null || owner.get() == null) {
      return Collections.emptyList();
    }

    final List<RecordElement> result = new ArrayList<>();
    result.add(owner.get());
    return result;
  }

  /**
   * Propagates the dirty status to the owner, if any. This happens when the object is embedded in
   * another one.
   */
  @Override
  protected void markDirtyAfterAdmission() {
    if (propertyConversionInProgress) {
      return;
    }

    // Force-load all properties from source bytes before they are discarded.
    // Skip if properties are currently being deserialized — this can happen when
    // a partially-deserialized property (e.g., a LinkBag) is modified, firing
    // setDirty() via the tracker/owner chain, which would re-enter
    // checkForProperties() and trigger full deserialization from the original
    // source bytes, overwriting the just-modified property with stale data.
    if (!deserializingProperties) {
      checkBindingState();
      checkPropertiesAfterBinding();
    }
    super.markDirtyAfterAdmission();

    if (status != STATUS.UNMARSHALLING) {
      source = null;
      clearPageFrame();
    }

    if (owner != null) {
      // PROPAGATES TO THE OWNER
      var ownerEntity = owner.get();

      if (ownerEntity != null) {
        ownerEntity.setDirty();
      }
    }
  }

  @Override
  public void setDirtyNoChanged() {
    session.checkCommitOutcomeListenerAccess();
    if (owner != null) {
      // PROPAGATES TO THE OWNER
      var ownerEntity = owner.get();
      if (ownerEntity != null) {
        ownerEntity.setDirtyNoChanged();
      }
    }

    // Force-load all properties from source bytes before they are discarded
    // (super.setDirtyNoChanged() nulls source when status != UNMARSHALLING).
    // Skip if properties are currently being deserialized — mirrors the guard
    // in setDirty() to prevent re-entrant checkForProperties() from overwriting
    // a just-modified property with stale source bytes.
    if (!deserializingProperties) {
      checkForProperties();
    }
    clearPageFrame();

    super.setDirtyNoChanged();
  }

  @Override
  public final EntityImpl fromStream(final byte[] iRecordBuffer) {
    var session = getSession();
    if (dirty > 0) {
      throw new DatabaseException(session.getDatabaseName(),
          "Cannot call fromStream() on dirty records");
    }

    status = STATUS.UNMARSHALLING;
    try {
      clearPageFrame();
      removeAllCollectionChangeListeners();

      properties = null;
      propertiesCount = 0;
      contentChanged = false;
      schema = null;

      fetchSchema();
      super.fromStream(iRecordBuffer);

      return this;
    } finally {
      status = STATUS.LOADED;
    }
  }

  /**
   * Returns the forced property type if any.
   *
   * @param propertyName name of property to check
   */
  @Override
  @Nullable public PropertyType getPropertyType(final @Nonnull String propertyName) {
    checkForBinding();
    validatePropertyName(propertyName, false);

    checkForProperties(propertyName);

    var entry = properties.get(propertyName);
    if (entry != null && entry.exists()) {
      if (propertyAccess == null || propertyAccess.isReadable(propertyName)) {
        if (entry.type != null) {
          return entry.type.getPublicPropertyType();
        }

        return null;
      } else {
        return null;
      }
    }

    return null;
  }

  @Nullable public PropertyTypeInternal getPropertyTypeInternal(String propertyName) {
    checkForBinding();
    checkForProperties(propertyName);

    var entry = properties.get(propertyName);
    if (entry != null) {
      return entry.type;
    }

    return null;
  }

  @Override
  public void unload() {
    if (status == RecordElement.STATUS.NOT_LOADED) {
      return;
    }

    if (dirty > 0) {
      throw new IllegalStateException("Can not unload dirty entity");
    }

    internalReset();
    super.unload();
  }

  @Override
  public void delete() {
    checkForBinding();
    checkForProperties();

    linkBagsToDelete = new ArrayList<>();

    for (var entry : properties.entrySet()) {
      var value = entry.getValue();
      if (value.exists()) {
        var propertyValue = value.value;
        var originalValue = value.original;

        if (propertyValue != null) {
          if (propertyValue instanceof LinkBag linkBag && !linkBag.isEmbedded()) {
            linkBagsToDelete.add((BTreeBasedLinkBag) linkBag.getDelegate());
          } else if (propertyValue instanceof EntityLinkSetImpl linkSet && !linkSet.isEmbedded()) {
            linkBagsToDelete.add((BTreeBasedLinkBag) linkSet.getDelegate());
          }
        } else if (originalValue instanceof LinkBag linkBag && !linkBag.isEmbedded()) {
          linkBagsToDelete.add((BTreeBasedLinkBag) linkBag.getDelegate());
        } else if (originalValue instanceof EntityLinkSetImpl linkSet && !linkSet.isEmbedded()) {
          linkBagsToDelete.add((BTreeBasedLinkBag) linkSet.getDelegate());
        }
      }
    }

    try {
      super.delete();
    } catch (Exception e) {
      linkBagsToDelete = null;
      throw e;
    }
    internalReset();
  }

  @Nullable public ArrayList<BTreeBasedLinkBag> getLinkBagsToDelete() {
    return linkBagsToDelete;
  }

  /**
   * Rollbacks changes to the loaded version without reloading the entity.
   */
  public void undo() {
    if (properties != null) {
      final var vals = properties.entrySet().iterator();

      while (vals.hasNext()) {
        final var next = vals.next();
        final var val = next.getValue();
        if (val.isCreated()) {
          vals.remove();
        } else {
          val.undo();
        }
      }

      propertiesCount = properties.size();
    }
  }

  public void undo(final String property) {
    checkForBinding();

    if (properties != null) {
      final var value = properties.get(property);
      if (value != null) {
        if (value.isCreated()) {
          properties.remove(property);
        } else {
          value.undo();
        }
      }
    }

  }

  public boolean isLazyLoad() {
    checkBindingState();

    return lazyLoad;
  }

  public void setLazyLoad(final boolean iLazyLoad) {
    checkForBinding();

    this.lazyLoad = iLazyLoad;
    checkForProperties();
  }

  public void clearTrackData() {
    if (properties != null) {
      // FREE RESOURCES
      for (var cur : properties.entrySet()) {
        if (cur.getValue().exists()) {
          cur.getValue().clear();
          cur.getValue().enableTracking(this);
        } else {
          cur.getValue().clearNotExists();
        }
      }
    }
  }

  public void clearTransactionTrackData() {
    if (properties != null) {
      // FREE RESOURCES
      var iter = properties.entrySet().iterator();
      while (iter.hasNext()) {
        var cur = iter.next();
        if (cur.getValue().exists()) {
          cur.getValue().transactionClear();
        } else {
          iter.remove();
        }
      }
    }
  }

  public int getPropertiesCount() {
    checkForBinding();
    checkForProperties();

    return propertiesCount;
  }

  public boolean isEmpty() {
    checkForBinding();

    checkForProperties();
    return properties == null || properties.isEmpty();
  }

  @Override
  public boolean isEmbedded() {
    return owner != null;
  }

  /*
   * Initializes the object if has been unserialized
   */
  public boolean deserializeProperties(String... propertyNames) {
    session.checkCommitOutcomeListenerAccess();
    return deserializeAfterAdmission(false, propertyNames);
  }

  private boolean deserializeAfterAdmission(boolean reuseFrameAdmission, String... propertyNames) {
    if (status != STATUS.LOADED) {
      return false;
    }

    List<String> additional = null;
    if (source == null && pageFrame == null)
    // ALREADY UNMARSHALLED OR JUST EMPTY
    {
      return true;
    }

    checkBindingState();
    if (propertyNames != null && propertyNames.length > 0) {
      // EXTRACT REAL FIELD NAMES
      for (final var f : propertyNames) {
        if (f != null && !(!f.isEmpty() && f.charAt(0) == '@')) {
          var pos1 = f.indexOf('[');
          var pos2 = f.indexOf('.');
          if (pos1 > -1 || pos2 > -1) {
            var pos = pos1 > -1 ? pos1 : pos2;
            if (pos2 > -1 && pos2 < pos) {
              pos = pos2;
            }

            // REPLACE THE FIELD NAME
            if (additional == null) {
              additional = new ArrayList<>();
            }
            additional.add(f.substring(0, pos));
          }
        }
      }

      if (additional != null) {
        var copy = new String[propertyNames.length + additional.size()];
        System.arraycopy(propertyNames, 0, copy, 0, propertyNames.length);
        var next = propertyNames.length;
        for (var s : additional) {
          copy[next++] = s;
        }
        propertyNames = copy;
      }

      // CHECK IF HAS BEEN ALREADY UNMARSHALLED
      if (properties != null && !properties.isEmpty()) {
        var allFound = true;
        for (var f : propertyNames) {
          if (f != null && !(!f.isEmpty() && f.charAt(0) == '@') && !properties.containsKey(
              f)) {
            allFound = false;
            break;
          }
        }

        if (allFound)
        // ALL THE REQUESTED FIELDS HAVE BEEN LOADED BEFORE AND AVAILABLE, AVOID UNMARSHALLING
        {
          return true;
        }
      }
    }

    if (pageFrame != null && source == null) {
      // PageFrame zero-copy path: speculative deserialization with stamp validation
      return deserializeFromPageFrame(reuseFrameAdmission, propertyNames);
    }

    deserializingProperties = true;
    status = RecordElement.STATUS.UNMARSHALLING;
    try {
      checkPropertiesAfterBinding();
      recordSerializer.fromStream(session, source, this, propertyNames);
    } finally {
      status = RecordElement.STATUS.LOADED;
      deserializingProperties = false;
    }

    if (!checkDeserializedProperties(propertyNames)) {
      return false;
    }

    // Full unmarshalling — release the byte[] source and PageFrame reference
    if ((propertyNames == null || propertyNames.length == 0) && source != null) {
      source = null;
      clearPageFrame();
    }

    return true;
  }

  /**
   * Speculatively deserializes this entity from the held PageFrame reference.
   * After deserialization, validates the PageFrame stamp. If the stamp is invalid
   * (page was modified concurrently) or deserialization throws (torn page), restores
   * the properties snapshot and falls back to a byte[] re-read from storage.
   *
   * @param reuseFrameAdmission true when the property getter or setter checked access
   *     before requesting this decode
   * @param propertyNames null/empty for full deserialization, or specific property names
   *     for partial deserialization
   * @return true if properties were successfully deserialized, false otherwise
   */
  private boolean deserializeFromPageFrame(boolean reuseFrameAdmission, String[] propertyNames) {
    assert pageFrame != null && source == null
        : "deserializeFromPageFrame called without active PageFrame";

    // Empty content: no data to deserialize. Clear PageFrame and return.
    if (pageContentLength <= 0) {
      clearPageFrame();
      return true;
    }

    boolean isPartial = propertyNames != null && propertyNames.length > 0;

    // Capture all PageFrame references locally. The serializer's deserialize()
    // calls clearSource() on full deserialization, which triggers
    // clearPageFrame(). We need frame, stamp, offset, and length for
    // post-deserialization validation even after the entity's fields are cleared.
    var localFrame = pageFrame;
    var localStamp = pageStamp;
    var localOffset = pageContentOffset;
    var localLength = pageContentLength;

    boolean speculativeSuccess = false;
    try {
      // Cache the buffer reference to avoid repeated SoftReference lookups
      var buf = localFrame.getBuffer();

      // Read serializer version byte from absolute position
      byte serializerVersion = buf.get(localOffset);

      // Create ReadBytesContainer from a slice starting after the version byte
      var container = new ReadBytesContainer(
          buf.slice(localOffset + 1, localLength - 1));

      deserializingProperties = true;
      status = RecordElement.STATUS.UNMARSHALLING;
      try {
        if (reuseFrameAdmission) {
          checkBindingState();
          checkPropertiesAfterBinding();
        } else {
          checkForProperties();
        }
        recordSerializer.fromStream(
            session, serializerVersion, container, this, propertyNames);
      } finally {
        status = RecordElement.STATUS.LOADED;
        deserializingProperties = false;
      }

      speculativeSuccess = true;
    } catch (RuntimeException e) {
      // Treat any exception during speculative deserialization as a torn page
      // (equivalent to stamp invalidation). Fall through to re-read from storage.
      // If the data is genuinely corrupt, the byte[]-backed re-read will also
      // throw and propagate the error. This catch only suppresses transient
      // exceptions caused by reading from a concurrently modified page.
    }

    if (speculativeSuccess) {
      // Precondition: this RawPageBuffer came from a validated optimistic storage read.
      // Its final scope check already verified cached-frame identity before the result
      // reached fillFromPage. A cached frame changes only under its exclusive frame lock.
      // A frame that left the cache gets new content only after the frame pool takes its
      // exclusive lock on reuse. Either way, any earlier stamp becomes invalid.
      // A valid stamp therefore proves that these bytes equal the bytes that passed the
      // read's final identity check.
      // Validate stamp AFTER deserialization — optimistic read pattern.
      // Use localFrame/localStamp since the entity's fields may have been
      // cleared by the serializer's clearSource() call during deserialization.
      if (localFrame.validate(localStamp)) {
        // Stamp valid: speculative results are correct.
        // For full deserialization, the serializer already called clearSource()
        // which cleared the PageFrame fields. For partial, keep PageFrame
        // for subsequent calls.
        if (!isPartial || pageFrame == null) {
          clearPageFrame();
        }
        return checkDeserializedProperties(propertyNames);
      }

      // Stamp invalid: page was modified during deserialization — fall through to re-read
    }

    // Speculative deserialization failed or stamp invalid. Clear PageFrame and
    // re-read the raw bytes from storage. We only populate the source field
    // WITHOUT calling fromStream() — fromStream() nulls `properties`, which
    // would destroy any in-memory modifications (e.g., LinkBag entries added
    // during callback processing). The subsequent byte-array decode
    // goes through setDeserializedPropertyInternal(), which has a guard to
    // preserve modified properties.
    clearPageFrame();

    // Re-read raw bytes from storage into `source`
    rePopulateSourceBytes();

    assert source != null
        : "rePopulateSourceBytes must populate byte[] source for fallback deserialization";
    assert pageFrame == null
        : "pageFrame must be cleared before fallback deserialization";

    // Re-enter deserialization using the byte[] path (source is now set).
    // This goes through setDeserializedPropertyInternal() which preserves
    // properties that have been modified in-memory.
    return reuseFrameAdmission ? deserializeAfterAdmission(true, propertyNames)
        : deserializeProperties(propertyNames);
  }

  /**
   * Re-reads raw bytes from storage into the entity's {@code source} field
   * WITHOUT calling {@link #fromStream(byte[])}. This preserves the in-memory
   * properties map (which may contain modifications not yet committed to storage).
   *
   * <p>Used as the fallback in {@link #deserializeFromPageFrame(boolean, String[])} when
   * stamp validation fails but the entity may have in-memory modifications
   * (e.g., LinkBag entries added during callback processing). The caller
   * then decodes the bytes through
   * {@link #setDeserializedPropertyInternal} to safely merge storage data
   * with existing in-memory modifications.
   */
  private void rePopulateSourceBytes() {
    var storage = session.getStorage();
    // Resolve through the session's effective-read seam so a re-read inside a
    // fresh-committed-read scope (the tx-local schema seed) does not fall back to the
    // transaction's begin-time snapshot and resurrect the stale record state the scope
    // exists to bypass. Outside a scope this is exactly the active transaction's operation.
    var atomicOp = session.getEffectiveReadAtomicOperation();

    while (true) {
      var readResult = storage.readRecord(getIdentity(), atomicOp);
      try {
        var rawBuffer = readResult.toRawBuffer();
        fill(rawBuffer.version(), rawBuffer.buffer(), false);
        source = rawBuffer.buffer();
        return;
      } catch (OptimisticReadFailedException e) {
        // Stamp was invalidated — retry
      }
    }
  }

  /**
   * Checks whether the requested properties were found after deserialization.
   * Returns {@code true} if no specific properties were requested (full
   * unmarshalling) or if at least one requested property/attribute was found.
   * Returns {@code false} if specific properties were requested but none
   * were found in the deserialized state.
   */
  private boolean checkDeserializedProperties(String[] propertyNames) {
    if (propertyNames != null && propertyNames.length > 0) {
      // Check for attribute requests (prefixed with '@')
      for (var property : propertyNames) {
        if (property != null && !property.isEmpty() && property.charAt(0) == '@') {
          return true;
        }
      }

      // Partial unmarshalling — check if any requested property was found
      if (properties != null && !properties.isEmpty()) {
        for (var f : propertyNames) {
          if (f != null && properties.containsKey(f)) {
            return true;
          }
        }
      }

      return false;
    }

    return true;
  }

  public void setClassNameIfExists(final String iClassName) {
    if (Objects.equals(className, iClassName)) {
      return;
    }

    checkForBinding();

    immutableClazz = null;
    immutableSchemaVersion = -1;
    className = iClassName;

    if (iClassName == null) {
      initPropertyAccess();
      return;
    }

    final var _clazz = session.getMetadata().getImmutableSchemaSnapshot()
        .getClass(iClassName);
    if (_clazz != null) {
      className = _clazz.getName();
      convertPropertiesToClassAndInitDefaultValues(_clazz);
    }
  }

  @Nullable @Override
  public SchemaClass getSchemaClass() {
    checkForBinding();

    if (className == null) {
      fetchClassName(session);
    }

    if (className == null) {
      return null;
    }

    return session.getMetadata().getSchema().getClass(className);
  }

  @Override
  @Nullable public String getSchemaClassName() {
    if (className == null) {
      fetchClassName(session);
    }

    return className;
  }

  public void setClassNameWithoutPropertiesPostProcessing(@Nullable final String className) {
    if (Objects.equals(className, this.className)) {
      return;
    }

    immutableClazz = null;
    immutableSchemaVersion = -1;

    this.className = className;

    if (className == null) {
      return;
    }

    var metadata = session.getMetadata();

    var schemaSnapshot = metadata.getImmutableSchemaSnapshot();
    this.immutableClazz = (SchemaImmutableClass) schemaSnapshot.getClass(className);

    if (this.immutableClazz != null) {
      this.immutableSchemaVersion = schemaSnapshot.getVersion();
      this.schema = schemaSnapshot;
    } else {
      metadata.getSchema().getOrCreateClass(className);
      schemaSnapshot = metadata.getImmutableSchemaSnapshot();

      this.immutableClazz = (SchemaImmutableClass) schemaSnapshot.getClass(className);
      this.immutableSchemaVersion = schemaSnapshot.getVersion();
      this.schema = schemaSnapshot;
    }

    if (this.immutableClazz == null) {
      throw new DatabaseException(session,
          "Class '" + className + "' not found in the database");
    }

    this.className = this.immutableClazz.getName();
  }

  /**
   * Validates the record following the declared constraints defined in schema such as mandatory,
   * notNull, min, max, regexp, etc. If the schema is not defined for the current class or there are
   * no constraints then the validation is ignored.
   *
   * @throws ValidationException if the entity breaks some validation constraints defined in the
   *                             schema
   * @see SchemaProperty
   */
  public void validate() throws ValidationException {
    checkForBinding();
    checkForProperties();

    validatePropertiesSecurity(session, this);
    if (!session.isValidationEnabled()) {
      return;
    }

    final var immutableSchemaClass = getImmutableSchemaClass(session);
    if (immutableSchemaClass != null) {
      if (immutableSchemaClass.isStrictMode()) {
        // CHECK IF ALL FIELDS ARE DEFINED
        for (var f : propertyNames()) {
          if (immutableSchemaClass.getProperty(f) == null) {
            throw new ValidationException(session.getDatabaseName(),
                "Found additional property '"
                    + f
                    + "'. It cannot be added because the schema class '"
                    + immutableSchemaClass.getName()
                    + "' is defined as STRICT");
          }
        }
      }

      final var immutableSchema = session.getMetadata().getImmutableSchemaSnapshot();
      for (var p : immutableSchemaClass.getProperties()) {
        validateProperty(session, immutableSchema, this, (ImmutableSchemaProperty) p);
      }
    }
  }

  protected String toString(Set<DBRecord> inspected) {
    checkForBinding();

    if (inspected.contains(this)) {
      return "<recursion:rid=" + recordId + ">";
    } else {
      inspected.add(this);
    }

    final var buffer = new StringBuilder(128);

    if (!session.isClosed()) {
      final var clsName = getSchemaClassName();
      if (clsName != null) {
        buffer.append(clsName);
      }
    }

    if (recordId.isValidPosition()) {
      buffer.append(recordId);
    }

    var first = true;
    if (sourceIsParsedByProperties()) {
      for (var propertyName : calculatePropertyNames(false, true)) {
        buffer.append(first ? '{' : ',');
        buffer.append(propertyName);
        buffer.append(':');
        var propertyValue = getPropertyInternal(propertyName);
        if (propertyValue == null) {
          buffer.append("null");
        } else {
          if (propertyValue instanceof Collection<?>
              || propertyValue instanceof Map<?, ?>
              || propertyValue.getClass().isArray()) {
            buffer.append('[');
            buffer.append(MultiValue.getSize(propertyValue));
            buffer.append(']');
          } else {
            if (propertyValue instanceof RecordAbstract record) {
              if (record.getIdentity().isValidPosition()) {
                record.getIdentity().toString(buffer);
              } else {
                if (record instanceof EntityImpl entity) {
                  buffer.append(entity.toString(inspected));
                } else {
                  buffer.append(record);
                }
              }
            } else {
              buffer.append(propertyValue);
            }
          }
        }

        if (first) {
          first = false;
        }
      }
      if (!first) {
        buffer.append('}');
      }
    }

    if (recordId.isValidPosition()) {
      buffer.append(" v");
      buffer.append(recordVersion);
    }

    return buffer.toString();
  }

  @Override
  protected final RecordAbstract fillAfterAdmission(
      final long version, final byte[] buffer, final boolean dirty) {
    var session = getSession();
    if (this.dirty > 0) {
      throw new DatabaseException(session.getDatabaseName(),
          "Cannot call fill() on dirty records");
    }

    clearPageFrame();
    schema = null;
    fetchSchema();
    return super.fillAfterAdmission(version, buffer, dirty);
  }

  /**
   * Fills this entity from a PageFrame reference for zero-copy deserialization.
   * The PageFrame is kept for lazy deserialization at property-access time.
   * The stamp is validated after speculative deserialization; if invalid, the entity
   * falls back to a byte[] re-read from storage.
   *
   * @param version      the record version
   * @param recordType   the record type byte (unused here, but matches fill() signature pattern)
   * @param pageFrame    the PageFrame containing the record data
   * @param stamp        the optimistic read stamp from the PageFrame's StampedLock
   * @param contentOffset the byte offset within the PageFrame buffer where record content starts
   * @param contentLength the byte length of the record content
   */
  public void fillFromPage(long version, byte recordType, PageFrame pageFrame,
      long stamp, int contentOffset, int contentLength) {
    // recordType comes from the storage page header. EntityImpl subclasses
    // (VertexEntityImpl, EdgeEntityImpl) have different RECORD_TYPE values
    // ('v', 'e'), so we only assert it's a known entity-family type.
    assert recordType == RECORD_TYPE
        || recordType == VertexEntityImpl.RECORD_TYPE
        || recordType == EdgeEntityImpl.RECORD_TYPE
        : "Unexpected record type for EntityImpl: " + recordType;

    // Use getSession() for the session-active assertion, matching fill()'s
    // pattern. Do NOT call checkForBinding() — it rejects NOT_LOADED status
    // which is the normal state for freshly factory-created records.
    var session = getSession();

    if (pageFrame == null) {
      throw new IllegalArgumentException("PageFrame must not be null");
    }
    if (contentOffset < 0) {
      throw new IllegalArgumentException(
          "contentOffset must be non-negative: " + contentOffset);
    }
    if (contentLength < 0) {
      throw new IllegalArgumentException(
          "contentLength must be non-negative: " + contentLength);
    }

    if (dirty > 0) {
      throw new DatabaseException(session.getDatabaseName(),
          "Cannot call fillFromPage() on dirty records");
    }

    clearPageFrame();
    removeAllCollectionChangeListeners();
    properties = null;
    propertiesCount = 0;
    contentChanged = false;
    schema = null;

    fetchSchema();

    this.pageFrame = pageFrame;
    this.pageStamp = stamp;
    this.pageContentOffset = contentOffset;
    this.pageContentLength = contentLength;

    this.recordVersion = version;
    this.size = contentLength;

    this.source = null;

    this.status = STATUS.LOADED;
  }

  /**
   * Clears the PageFrame reference and associated fields, releasing the reference
   * for GC. Called from lifecycle methods that invalidate the record's data source
   * (internalReset, fromStream, fill, clearSource).
   */
  public void clearPageFrame() {
    pageFrame = null;
    pageStamp = 0;
    pageContentOffset = 0;
    pageContentLength = 0;
  }

  @Nullable public PageFrame getPageFrame() {
    return pageFrame;
  }

  public long getPageStamp() {
    return pageStamp;
  }

  public int getPageContentOffset() {
    return pageContentOffset;
  }

  public int getPageContentLength() {
    return pageContentLength;
  }

  /**
   * Clears the byte[] source while retaining the PageFrame reference, forcing
   * subsequent deserialization to use the speculative PageFrame zero-copy path
   * ({@link #deserializeFromPageFrame}). This simulates a lazy-extraction
   * scenario where fillFromPage defers byte extraction until property access.
   *
   * <p>Package-private: intended for tests that verify the PageFrame
   * deserialization + stamp validation + fallback re-read paths.
   */
  void clearSourceKeepPageFrame() {
    assert pageFrame != null : "clearSourceKeepPageFrame called without PageFrame";
    this.source = null;
  }

  @Override
  public void clearSource() {
    clearPageFrame();
    source = null;
    schema = null;
  }

  public GlobalProperty getGlobalPropertyById(int id) {
    checkBindingState();
    if (schema == null) {
      var metadata = session.getMetadata();
      schema = metadata.getImmutableSchemaSnapshot();
    }
    var prop = schema.getGlobalPropertyById(id);
    if (prop == null) {
      if (session.isClosed()) {
        throw new DatabaseException(session.getDatabaseName(),
            "Cannot unmarshall the entity because no database is active, use detach for use the"
                + " entity outside the database session scope");
      }

      var metadata = session.getMetadata();
      metadata.reload();

      metadata.makeThreadLocalSchemaSnapshot();
      try {
        schema = metadata.getImmutableSchemaSnapshot();
        prop = schema.getGlobalPropertyById(id);
      } finally {
        metadata.clearThreadLocalSchemaSnapshot();
      }
    }
    return prop;
  }

  @Nullable public SchemaImmutableClass getImmutableSchemaClass(
      @Nonnull DatabaseSessionEmbedded session) {
    return getImmutableSchemaClass(session,
        session.getMetadata().getImmutableSchemaSnapshot());
  }

  @Nullable private SchemaImmutableClass getImmutableSchemaClass(
      @Nonnull DatabaseSessionEmbedded session,
      @Nullable ImmutableSchema immutableSchema) {
    if (this.session != null && this.session != session) {
      throw new DatabaseException("The entity is bounded to another session");
    }

    if (immutableClazz == null) {
      if (className == null) {
        fetchClassName(session);
      }

      if (className != null) {
        if (immutableSchema == null) {
          return null;
        }
        //noinspection deprecation
        immutableSchemaVersion = immutableSchema.getVersion();
        immutableClazz = (SchemaImmutableClass) immutableSchema.getClass(className);
      }
    } else if (immutableSchemaVersion != immutableSchema.getVersion()) {
      immutableClazz = null;
      return getImmutableSchemaClass(session, immutableSchema);
    }

    return immutableClazz;
  }

  public boolean rawContainsProperty(final String iFiledName) {
    checkBindingState();
    return properties != null && properties.containsKey(iFiledName);
  }

  /**
   * Internal.
   */
  @Override
  public byte getRecordType() {
    return RECORD_TYPE;
  }

  /**
   * Internal.
   */
  @Override
  public void setOwner(final RecordElement iOwner) {
    if (iOwner == null) {
      return;
    }

    checkForBinding();
    if (!isEmbedded()) {
      throw new IllegalStateException(
          "Only embedded entities (created using DatabaseSessionEmbedded.newEmbeddedEntity) can have an owner");
    }
    var owner = getOwner();
    if (owner != null && !owner.equals(iOwner)) {
      throw new IllegalStateException(
          "This entity is already owned by data container "
              + owner
              + " if you want to use it in other data container create new entity instance and copy"
              + " content of current one.");
    }

    if (recordId.isPersistent()) {
      throw new DatabaseException(session.getDatabaseName(),
          "Cannot add owner to a persistent entity");
    }

    this.owner = new WeakReference<>(iOwner);
  }

  public void removeOwner(final RecordElement iRecordElement) {
    session.checkCommitOutcomeListenerAccess();
    if (owner != null && owner.get() == iRecordElement) {
      assert !recordId.isPersistent();
      owner = null;
    }
  }

  public boolean checkPropertyAccess(String propertyName) {
    if (propertyAccess != null) {
      return propertyAccess.isReadable(propertyName);
    }

    return true;
  }

  public void checkAllMultiValuesAreTrackedVersions() {
    checkForBinding();
    if (properties == null) {
      return;
    }
    propertyConversionInProgress = true;
    try {

      for (var propertyEntry : properties.entrySet()) {
        var entry = propertyEntry.getValue();
        final var propertyValue = entry.value;
        if (propertyValue instanceof LinkBag linkBag) {
          if (isEmbedded()) {
            throw new DatabaseException(session.getDatabaseName(),
                "RidBag are supported only at entity root");
          }
          linkBag.checkAndConvert();
        }
        if (!(propertyValue instanceof Collection<?>)
            && !(propertyValue instanceof Map<?, ?>)
            && !(propertyValue instanceof EntityImpl)) {
          continue;
        }

        if (propertyValue instanceof EntityImpl entity && entity.isEmbedded()) {
          entity.checkAllMultiValuesAreTrackedVersions();
          continue;
        }

        var propertyType = entry.type;
        if (propertyType == null) {
          SchemaClass clazz = getImmutableSchemaClass(session);
          if (clazz != null) {
            final var prop = clazz.getProperty(propertyEntry.getKey());
            propertyType =
                prop != null ? PropertyTypeInternal.convertFromPublicType(prop.getType()) : null;
          }
        }
        if (propertyType == null) {
          propertyType = PropertyTypeInternal.getTypeByValue(propertyValue);
        }

        switch (propertyType) {
          case EMBEDDEDLIST -> {
            if (propertyValue instanceof List<?>
                && !(propertyValue instanceof EntityEmbeddedListImpl<?>)) {
              throw new DatabaseException(session.getDatabaseName(),
                  "Property " + propertyEntry.getKey() + " is supposed to be TrackedList but is "
                      + propertyValue.getClass());
            }
          }
          case EMBEDDEDSET -> {
            if (propertyValue instanceof Set<?>
                && !(propertyValue instanceof EntityEmbeddedSetImpl<?>)) {
              throw new DatabaseException(session.getDatabaseName(),
                  "Property " + propertyEntry.getKey() + " is supposed to be TrackedSet but is "
                      + propertyValue.getClass());
            }
          }
          case EMBEDDEDMAP -> {
            if (propertyValue instanceof Map<?, ?>
                && !(propertyValue instanceof EntityEmbeddedMapImpl)) {
              throw new DatabaseException(session.getDatabaseName(),
                  "Property " + propertyEntry.getKey() + " is supposed to be TrackedMap but is "
                      + propertyValue.getClass());
            }
          }
          case LINKLIST -> {
            if (propertyValue instanceof List<?>
                && !(propertyValue instanceof EntityLinkListImpl)) {
              throw new DatabaseException(session.getDatabaseName(),
                  "Property " + propertyEntry.getKey() + " is supposed to be LinkList but is "
                      + propertyValue.getClass());
            }
          }
          case LINKSET -> {
            if (propertyValue instanceof Set<?> && !(propertyValue instanceof EntityLinkSetImpl)) {
              throw new DatabaseException(session.getDatabaseName(),
                  "Property " + propertyEntry.getKey() + " is supposed to be LinkSet but is "
                      + propertyValue.getClass());
            }
          }
          case LINKMAP -> {
            if (propertyValue instanceof Map<?, ?>
                && !(propertyValue instanceof EntityLinkMapIml)) {
              throw new DatabaseException(session.getDatabaseName(),
                  "Property " + propertyEntry.getKey() + " is supposed to be LinkMap but is "
                      + propertyValue.getClass());
            }
          }
          case LINKBAG -> {
            if (!(propertyValue instanceof LinkBag)) {
              throw new DatabaseException(session.getDatabaseName(),
                  "Property " + propertyEntry.getKey() + " is supposed to be RidBag but is "
                      + propertyValue.getClass());
            }
          }
          default -> {
            // other types don't need collection type validation
          }
        }
      }
    } finally {
      propertyConversionInProgress = false;
    }
  }

  @Override
  protected void internalReset() {
    clearPageFrame();
    removeAllCollectionChangeListeners();
    if (properties != null) {
      properties.clear();
    }

    propertiesCount = 0;
  }

  public boolean checkForProperties(final String... properties) {
    checkForBinding();
    return checkPropertiesAfterBinding(properties);
  }

  private boolean checkPropertiesAfterBinding(String... properties) {
    return checkPropertiesAfterBinding(false, properties);
  }

  private boolean checkPropertiesAfterBinding(boolean reuseFrameAdmission, String... properties) {
    if (status == RecordElement.STATUS.LOADED || status == RecordElement.STATUS.UNMARSHALLING) {
      if (this.properties == null) {
        this.properties = new HashMap<>();
      }

      if (source != null || pageFrame != null) {
        return deserializeAfterAdmission(reuseFrameAdmission, properties);
      }

      return true;
    }

    return false;
  }

  public void initPropertyAccess() {
    var security = session.getSharedContext().getSecurity();
    var filtered = security.getFilteredProperties(session, this);
    propertyAccess = filtered.isEmpty()
        ? PropertyAccess.NO_FILTER
        : new PropertyAccess(filtered);
    propertyEncryption = PropertyEncryptionNone.instance();
  }

  @Nullable Object accessProperty(final String property) {
    checkForBinding();

    if (checkForProperties(property)) {
      if (propertyAccess == null || propertyAccess.isReadable(property)) {
        var entry = properties.get(property);
        if (entry != null) {
          return entry.value;
        } else {
          return null;
        }
      } else {
        return null;
      }
    } else {
      return null;
    }
  }

  private boolean isPropertyAccessible(final String property) {
    return propertyAccess == null || propertyAccess.isReadable(property);
  }

  private void setup() {
    if (session != null) {
      recordSerializer = session.getSerializer();
    }

    if (recordSerializer == null) {
      recordSerializer = session.getSerializer();
    }
  }

  public Set<Entry<String, EntityEntry>> getRawEntries() {
    checkForBinding();

    checkForProperties();
    return properties == null ? new HashSet<>() : properties.entrySet();
  }

  public List<Entry<String, EntityEntry>> getFilteredEntries() {
    checkForBinding();
    checkForProperties();

    if (properties == null) {
      return Collections.emptyList();
    } else {
      if (propertyAccess == null) {
        return properties.entrySet().stream()
            .filter((x) -> x.getValue().exists())
            .collect(Collectors.toList());
      } else {
        return properties.entrySet().stream()
            .filter((x) -> x.getValue().exists() && propertyAccess.isReadable(x.getKey()))
            .collect(Collectors.toList());
      }
    }
  }

  private void fetchSchema() {
    if (schema == null) {
      var metadata = session.getMetadata();
      schema = metadata.getImmutableSchemaSnapshot();
    }
  }

  private void fetchClassName(DatabaseSessionEmbedded session) {
    if (recordId.getCollectionId() >= 0) {
      final Schema schema = session.getMetadata().getImmutableSchemaSnapshot();
      if (schema != null) {
        var clazz = schema.getClassByCollectionId(recordId.getCollectionId());
        if (clazz != null) {
          className = clazz.getName();
        }
      }
    }
  }

  /**
   * Checks and convert the property of the entity matching the types specified by the class.
   */
  public final void convertPropertiesToClassAndInitDefaultValues(final SchemaClass clazz) {
    for (var prop : clazz.getProperties()) {
      var entry = properties != null ? properties.get(prop.getName()) : null;
      if (entry != null && entry.exists()) {
        if (entry.type == null || entry.type != PropertyTypeInternal.convertFromPublicType(
            prop.getType())) {
          var preChanged = entry.isChanged();
          var preCreated = entry.isCreated();
          var propertyName = prop.getName();
          var propertyType = prop.getType();
          setProperty(propertyName, entry.value, propertyType);
          if (recordId.isNew()) {
            if (preChanged) {
              entry.markChanged();
            } else {
              entry.unmarkChanged();
            }
            if (preCreated) {
              entry.markCreated();
            } else {
              entry.unmarkCreated();
            }
          }
        }
      } else {
        var defValue = prop.getDefaultValue();
        if (defValue != null && !hasProperty(prop.getName())) {
          var curFieldValue = SQLHelper.parseDefaultValue(session, this, defValue, prop);
          var propertyValue = convertField(session,
              this, prop.getName(), PropertyTypeInternal.convertFromPublicType(prop.getType()),
              PropertyTypeInternal.convertFromPublicType(prop.getLinkedType()), curFieldValue);
          final var propertyName = prop.getName();
          setPropertyInternal(propertyName, propertyValue,
              PropertyTypeInternal.convertFromPublicType(prop.getType()));
        }
      }
    }
  }

  private PropertyTypeInternal derivePropertyType(String propertyName,
      PropertyTypeInternal propertyType, Object value) {
    SchemaClass clazz = getImmutableSchemaClass(session);
    if (clazz != null) {
      // SCHEMA-FULL?
      final var prop = clazz.getProperty(propertyName);
      if (prop != null) {
        propertyType = PropertyTypeInternal.convertFromPublicType(prop.getType());
      }
    }

    if (propertyType == null) {
      propertyType = PropertyTypeInternal.getTypeByValue(value);
    }

    if (propertyType == null && value != null) {
      throw new DatabaseException(session,
          "Cannot determine the type of the property " + propertyName);
    }

    return propertyType;
  }

  private void validatePropertyValue(String propertyName, @Nullable Object propertyValue) {
    var error = checkPropertyValue(propertyName, propertyValue);
    if (error != null) {
      throw new IllegalArgumentException("[" + session.getDatabaseName() + "]:" + error);
    }
  }

  @Nullable protected String checkPropertyValue(String propertyName, @Nullable Object propertyValue) {
    if (propertyValue == null) {
      return null;
    }
    if (PropertyTypeInternal.isSingleValueType(propertyValue)) {
      return null;
    }

    var cls = propertyValue.getClass();
    if (cls.isArray() && cls.getComponentType() == byte.class) {
      return null;
    }

    if (cls.isEnum()) {
      return null;
    }

    if (propertyValue instanceof TrackedMultiValue<?, ?> trackedMultiValue) {
      var owner = trackedMultiValue.getOwner();
      if (owner != null && owner != this) {
        return "The collection is already owned by another entity : " + owner;
      }

      return null;
    }

    if (propertyValue instanceof Collection<?> || propertyValue instanceof Map<?, ?>) {
      return "Data containers have to be created using appropriate getOrCreateXxx methods";
    }

    if (propertyValue instanceof RecordAbstract recordAbstract) {
      recordAbstract.checkForBinding();

      if (recordAbstract.getSession() != session) {
        throw new DatabaseException(getSession().getDatabaseName(),
            "Entity instance is bound to another session instance");
      }
    }

    if (propertyValue instanceof Identifiable) {
      return null;
    }

    return "Invalid value for property. " + propertyName + " : " + propertyValue.getClass() + " : "
        + propertyValue;
  }

  private void removeAllCollectionChangeListeners() {
    if (properties == null) {
      return;
    }

    for (final var property : properties.entrySet()) {
      var entityEntry = property.getValue();

      var value = entityEntry.value;
      entityEntry.disableTracking(this, value);
    }
  }

  public void checkClass(DatabaseSessionEmbedded session) {
    checkBindingState();
    if (className == null) {
      fetchClassName(session);
    }

    final Schema immutableSchema = session.getMetadata().getImmutableSchemaSnapshot();
    if (immutableSchema == null) {
      return;
    }

    if (immutableClazz == null) {
      //noinspection deprecation
      immutableSchemaVersion = immutableSchema.getVersion();
      immutableClazz = (SchemaImmutableClass) immutableSchema.getClass(className);
    } else {
      //noinspection deprecation
      if (immutableSchemaVersion < immutableSchema.getVersion()) {
        //noinspection deprecation
        immutableSchemaVersion = immutableSchema.getVersion();
        immutableClazz = (SchemaImmutableClass) immutableSchema.getClass(className);
      }
    }
  }

  @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
  @Nullable private static <RET> RET convertField(
      @Nonnull DatabaseSessionEmbedded session, @Nonnull final EntityImpl entity,
      @Nonnull final String fieldName,
      @Nullable PropertyTypeInternal type,
      @Nullable PropertyTypeInternal linkedType,
      @Nullable Object value) {
    if (value == null) {
      return null;
    }

    if (type == null) {
      type = PropertyTypeInternal.getTypeByValue(value);
    }

    if (type == null) {
      return (RET) value;
    }

    var immutableSchemaClass = entity.getImmutableSchemaClass(session);
    var property =
        immutableSchemaClass != null ? immutableSchemaClass.getProperty(fieldName) : null;
    if (linkedType == null) {
      linkedType =
          property != null ? PropertyTypeInternal.convertFromPublicType(property.getLinkedType())
              : null;
    }

    value = type.convert(value, linkedType,
        property != null ? property.getLinkedClass() : null, session);

    return (RET) value;
  }

  public ImmutableSchema getImmutableSchema() {
    return schema;
  }

  void checkEmbeddable() {
    checkForBinding();

    var cls = getImmutableSchemaClass(session);
    if (cls != null && !cls.isAbstract()) {
      throw new DatabaseException(session,
          "Embedded entities can be only of abstract classes. Provided class : " + cls.getName()
              + " is not abstract");
    }
    if (isVertex() || isEdge()) {
      throw new DatabaseException(session.getDatabaseName(),
          "Vertices or Edges cannot be stored as embedded");
    }
  }

  public void clearSystemProps() {
    checkForBinding();
    checkForProperties();

    for (var prop : getPropertyNamesInternal(true, false)) {
      if (isSystemProperty(prop)) {
        removePropertyInternal(prop);
      }
    }
  }

  public void markAllLinksAsChanged() {
    checkForBinding();
    checkForProperties();

    var dirty = false;
    for (var rawEntry : getRawEntries()) {
      final var value = rawEntry.getValue();

      if (value.type.isLink()) {
        value.markCreated();
        value.markChanged();
        dirty = true;
      }
    }
    if (dirty) {
      setDirty();
    }
  }

  public enum PropertyValidationMode {
    SKIP, ALLOW_METADATA, FULL,
  }

  /// Component that chooses the return value for `getProperty*` and `setProperty*` operations.
  private interface PropertyOperationReturnValue<T> {

    /// Return type of the property
    static PropertyOperationReturnValue<PropertyType> propertyType() {
      return PROPERTY_TYPE;
    }

    /// Return value of the property
    static <T> PropertyOperationReturnValue<T> propertyValue() {
      return (PropertyOperationReturnValue<T>) PROPERTY_VALUE;
    }

    /// Return both value and type of the property
    static <T> PropertyOperationReturnValue<T> propertyValueAndType() {
      return (PropertyOperationReturnValue<T>) PROPERTY_VALUE_AND_TYPE;
    }

    PropertyOperationReturnValue<Object> PROPERTY_VALUE =
        (propertyType, value) -> value;

    PropertyOperationReturnValue<PropertyType> PROPERTY_TYPE =
        (propertyType, value) -> propertyType == null ? null : propertyType.getPublicPropertyType();

    PropertyOperationReturnValue<ValueAndType<Object>> PROPERTY_VALUE_AND_TYPE =
        (propertyType, value) -> new ValueAndType<>(
            value,
            propertyType == null ? null : propertyType.getPublicPropertyType());

    /// Choose the value to return
    @Nullable T choose(PropertyTypeInternal propertyType, Object value);
  }

  public record ValueAndType<T>(T value, PropertyType type) {

  }
}
