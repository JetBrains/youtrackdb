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
package com.jetbrains.youtrackdb.internal.core.metadata.schema;

import com.jetbrains.youtrackdb.internal.common.listener.ProgressListener;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.metadata.function.FunctionLibraryImpl;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Role;
import com.jetbrains.youtrackdb.internal.core.metadata.security.SecurityPolicy;
import com.jetbrains.youtrackdb.internal.core.metadata.security.SecurityUserImpl;
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.schedule.ScheduledEvent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class SchemaImmutableClass implements SchemaClassInternal {

  /**
   * use SchemaClass.EDGE_CLASS_NAME instead
   */
  @Deprecated
  public static final String EDGE_CLASS_NAME = SchemaClass.EDGE_CLASS_NAME;

  /**
   * use SchemaClass.EDGE_CLASS_NAME instead
   */
  @Deprecated
  public static final String VERTEX_CLASS_NAME = SchemaClass.VERTEX_CLASS_NAME;

  private boolean inited = false;
  private final boolean isAbstract;
  private final boolean strictMode;
  private final String name;
  private final String streamAbleName;
  private final Map<String, SchemaPropertyInternal> properties;
  private Map<String, SchemaProperty> allPropertiesMap;
  private Collection<SchemaProperty> allProperties;
  private final CollectionSelectionStrategy collectionSelection;
  private final int[] collectionIds;
  private final int[] polymorphicCollectionIds;
  private final Collection<String> baseClassesNames;
  private final List<String> superClassesNames;

  private final Map<String, String> customFields;
  private final String description;

  private final ImmutableSchema schema;
  // do not do it volatile it is already SAFE TO USE IT in MT mode.
  private final List<SchemaImmutableClass> superClasses;
  private volatile List<SchemaImmutableClass> subclasses;
  private volatile List<SchemaClass> allSubclasses;
  private boolean isVertexType;
  private boolean isEdgeType;
  private boolean function;
  private boolean scheduler;
  private boolean sequence;
  private boolean user;
  private boolean role;
  private boolean securityPolicy;
  private HashSet<Index> indexes;

  @Nonnull
  private final SchemaClassImpl original;

  public SchemaImmutableClass(@Nonnull DatabaseSessionEmbedded session,
      @Nonnull final SchemaClassImpl oClass,
      final ImmutableSchema schema) {

    isAbstract = oClass.isAbstract();
    strictMode = oClass.isStrictMode();
    this.schema = schema;

    superClassesNames = oClass.getSuperClassesNames();
    superClasses = new ArrayList<>(superClassesNames.size());

    name = oClass.getName();
    streamAbleName = oClass.getStreamableName();
    collectionSelection = oClass.getCollectionSelection();
    collectionIds = oClass.getCollectionIds();
    polymorphicCollectionIds = oClass.getPolymorphicCollectionIds();

    baseClassesNames = new ArrayList<>();
    for (var baseClass : oClass.getSubclasses()) {
      baseClassesNames.add(baseClass.getName());
    }

    properties = new HashMap<>();
    for (var p : oClass.declaredProperties()) {
      properties.put(p.getName(),
          new ImmutableSchemaProperty(session, p, this));
    }

    Map<String, String> customFields = new HashMap<>();
    for (var key : oClass.getCustomKeys()) {
      customFields.put(key, oClass.getCustom(key));
    }

    this.customFields = Collections.unmodifiableMap(customFields);
    this.description = oClass.getDescription();

    this.original = oClass;
  }

  public void init(DatabaseSessionEmbedded session) {
    if (!inited) {
      initSuperClasses(session);

      final Collection<SchemaProperty> allProperties = new ArrayList<>();
      final Map<String, SchemaProperty> allPropsMap = new HashMap<>(20);
      for (var i = superClasses.size() - 1; i >= 0; i--) {
        allProperties.addAll(superClasses.get(i).allProperties);
        allPropsMap.putAll(superClasses.get(i).allPropertiesMap);
      }
      allProperties.addAll(properties.values());
      for (SchemaProperty p : properties.values()) {
        final var propName = p.getName();

        if (!allPropsMap.containsKey(propName)) {
          allPropsMap.put(propName, p);
        }
      }

      this.allProperties = Collections.unmodifiableCollection(allProperties);
      this.allPropertiesMap = Collections.unmodifiableMap(allPropsMap);
      this.isVertexType = isSubClassOf(SchemaClass.VERTEX_CLASS_NAME);
      this.isEdgeType = isSubClassOf(SchemaClass.EDGE_CLASS_NAME);
      this.function = isSubClassOf(FunctionLibraryImpl.CLASSNAME);
      this.scheduler = isSubClassOf(ScheduledEvent.CLASS_NAME);
      this.sequence = isSubClassOf(DBSequence.CLASS_NAME);
      this.user = isSubClassOf(SecurityUserImpl.CLASS_NAME);
      this.role = isSubClassOf(Role.CLASS_NAME);
      this.securityPolicy = isSubClassOf(SecurityPolicy.CLASS_NAME);
      this.indexes = new HashSet<>();
      getRawIndexes(session, indexes);
    }

    inited = true;
  }

  public boolean isSecurityPolicy() {
    return securityPolicy;
  }

  @Override
  public boolean isAbstract() {
    return isAbstract;
  }

  @Override
  public SchemaClass setAbstract(boolean iAbstract) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean isStrictMode() {
    return strictMode;
  }

  @Override
  public void setStrictMode(boolean iMode) {
    throw new UnsupportedOperationException();
  }

  @Override
  public List<SchemaClass> getSuperClasses() {
    return Collections.unmodifiableList(superClasses);
  }

  @Override
  public boolean hasSuperClasses() {
    return !superClasses.isEmpty();
  }

  @Override
  public List<String> getSuperClassesNames() {
    return superClassesNames;
  }

  @Override
  public SchemaClass setSuperClasses(List<? extends SchemaClass> classes) {
    throw new UnsupportedOperationException();
  }

  @Override
  public SchemaClass addSuperClass(SchemaClass superClass) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void removeSuperClass(SchemaClass superClass) {
    throw new UnsupportedOperationException();
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public SchemaClass setName(String iName) {
    throw new UnsupportedOperationException();
  }

  @Override
  public String getStreamableName() {
    return streamAbleName;
  }

  @Override
  public Collection<SchemaProperty> getDeclaredProperties() {
    return Collections.unmodifiableCollection(properties.values());
  }

  @Override
  public Collection<SchemaProperty> getProperties() {
    return allProperties;
  }

  @Override
  public Map<String, SchemaProperty> getPropertiesMap() {
    return allPropertiesMap;
  }

  @Override
  public SchemaProperty getProperty(String propertyName) {
    return getPropertyInternal(propertyName);
  }

  @Override
  public SchemaPropertyInternal getPropertyInternal(String propertyName) {
    var p = properties.get(propertyName);

    if (p != null) {
      return p;
    }

    for (var i = 0; i < superClasses.size() && p == null; i++) {
      p = superClasses.get(i).getPropertyInternal(propertyName);
    }

    return p;
  }

  @Override
  public SchemaProperty createProperty(String iPropertyName,
      PropertyType iType) {
    throw new UnsupportedOperationException();
  }

  @Override
  public SchemaProperty createProperty(String iPropertyName,
      PropertyType iType,
      SchemaClass iLinkedClass) {
    throw new UnsupportedOperationException();
  }

  @Override
  public SchemaProperty createProperty(String iPropertyName,
      PropertyType iType,
      PropertyType iLinkedType) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void dropProperty(String iPropertyName) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean existsProperty(String propertyName) {
    var result = properties.containsKey(propertyName);
    if (result) {
      return true;
    }
    for (var superClass : superClasses) {
      result = superClass.existsProperty(propertyName);

      if (result) {
        return true;
      }
    }

    return false;
  }

  @Override
  public int getCollectionForNewInstance(final EntityImpl entity) {
    return collectionSelection.getCollection(entity.getBoundedToSession(), this, entity);
  }

  @Override
  public int[] getCollectionIds() {
    return collectionIds;
  }

  @Override
  public CollectionSelectionStrategy getCollectionSelection() {
    return collectionSelection;
  }

  @Override
  public int[] getPolymorphicCollectionIds() {
    return Arrays.copyOf(polymorphicCollectionIds, polymorphicCollectionIds.length);
  }

  public ImmutableSchema getSchema() {
    return schema;
  }

  @Override
  public Collection<SchemaClass> getSubclasses() {
    return new ArrayList<>(directSubclasses());
  }

  /** Returns the read-only list of distinct descendants in this snapshot. */
  @Override
  public Collection<SchemaClass> getAllSubclasses() {
    var result = allSubclasses;
    if (result == null) {
      synchronized (this) {
        result = allSubclasses;
        if (result == null) {
          result = collectAllSubclasses();
          allSubclasses = result;
        }
      }
    }
    return result;
  }

  private List<SchemaClass> collectAllSubclasses() {
    var children = directSubclasses();
    if (children.isEmpty()) {
      return List.of();
    }

    // Walk direct links only. A query on this class does not fill descendant closure caches.
    var pending = new ArrayDeque<>(children);
    var visited = new HashSet<SchemaClass>(children);
    while (!pending.isEmpty()) {
      for (var child : pending.removeFirst().directSubclasses()) {
        if (visited.add(child)) {
          pending.addLast(child);
        }
      }
    }
    return List.copyOf(visited);
  }

  @Override
  public Collection<SchemaClass> getAllSuperClasses() {
    Set<SchemaClass> ret = new HashSet<>();
    getAllSuperClasses(ret);
    return ret;
  }

  private void getAllSuperClasses(Set<SchemaClass> set) {
    set.addAll(superClasses);
    for (var superClass : superClasses) {
      superClass.getAllSuperClasses(set);
    }
  }

  @Override
  public long count(DatabaseSessionEmbedded session) {
    return count(session, true);
  }

  @Override
  public long count(DatabaseSessionEmbedded session, boolean isPolymorphic) {
    assert session.assertIfNotActive();
    return session.countClass(name, isPolymorphic);
  }

  @Override
  public long approximateCount(DatabaseSessionEmbedded session) {
    return approximateCount(session, true);
  }

  @Override
  public long approximateCount(DatabaseSessionEmbedded session, boolean isPolymorphic) {
    assert session.assertIfNotActive();
    return session.approximateCountClass(name, isPolymorphic);
  }

  public long countImpl(boolean isPolymorphic, DatabaseSessionEmbedded session) {
    assert session.assertIfNotActive();

    if (isPolymorphic) {
      return session
          .countCollectionElements(
              SchemaClassImpl.readableCollections(session, polymorphicCollectionIds, name));
    }

    return session
        .countCollectionElements(SchemaClassImpl.readableCollections(session, collectionIds, name));
  }

  public long approximateCountImpl(boolean isPolymorphic, DatabaseSessionEmbedded session) {
    assert session.assertIfNotActive();

    if (isPolymorphic) {
      return session
          .getApproximateCollectionElementsCount(
              SchemaClassImpl.readableCollections(session, polymorphicCollectionIds, name));
    }

    return session
        .getApproximateCollectionElementsCount(
            SchemaClassImpl.readableCollections(session, collectionIds, name));
  }

  @Override
  public void truncate() {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean isSubClassOf(final String iClassName) {
    if (iClassName == null) {
      return false;
    }

    if (iClassName.equals(name)) {
      return true;
    }

    for (var superClass : superClasses) {
      if (superClass.isSubClassOf(iClassName)) {
        return true;
      }
    }

    return false;
  }

  @Override
  public boolean isSubClassOf(final SchemaClass clazz) {
    if (clazz == null) {
      return false;
    }
    if (equals(clazz)) {
      return true;
    }

    for (var superClass : superClasses) {
      if (superClass.isSubClassOf(clazz)) {
        return true;
      }
    }
    return false;
  }

  @Override
  public boolean isSuperClassOf(SchemaClass clazz) {
    return clazz != null && clazz.isSubClassOf(this);
  }

  @Override
  public String getDescription() {
    return description;
  }

  @Override
  public SchemaClass setDescription(String iDescription) {
    throw new UnsupportedOperationException();
  }

  public Object get(ATTRIBUTES iAttribute) {
    if (iAttribute == null) {
      throw new IllegalArgumentException("attribute is null");
    }

    return switch (iAttribute) {
      case NAME -> name;
      case SUPERCLASSES -> getSuperClasses();
      case STRICT_MODE -> strictMode;
      case ABSTRACT -> isAbstract;
      case CUSTOM -> customFields;
      case DESCRIPTION -> description;
    };

  }

  @Override
  public void createIndex(String iName, INDEX_TYPE iType,
      String... fields) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void createIndex(String iName, String iType,
      String... fields) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void createIndex(
      String iName, INDEX_TYPE iType,
      ProgressListener iProgressListener,
      String... fields) {
    throw new UnsupportedOperationException();
  }

  @Override
  public Set<String> getInvolvedIndexes(DatabaseSessionEmbedded session,
      Collection<String> fields) {
    initSuperClasses(session);

    final Set<String> result = new HashSet<>(getClassInvolvedIndexes(session, fields));

    for (var superClass : superClasses) {
      result.addAll(superClass.getInvolvedIndexes(session, fields));
    }
    return result;
  }

  @Override
  public Set<Index> getInvolvedIndexesInternal(DatabaseSessionEmbedded session,
      Collection<String> fields) {
    initSuperClasses(session);

    final Set<Index> result = new HashSet<>(getClassInvolvedIndexesInternal(session, fields));
    for (var superClass : superClasses) {
      result.addAll(superClass.getInvolvedIndexesInternal(session, fields));
    }

    return result;
  }

  @Override
  public Set<String> getInvolvedIndexes(DatabaseSessionEmbedded session, String... fields) {
    return getInvolvedIndexes(session, Arrays.asList(fields));
  }

  @Override
  public Set<Index> getInvolvedIndexesInternal(DatabaseSessionEmbedded session, String... fields) {
    return getInvolvedIndexesInternal(session, Arrays.asList(fields));
  }

  @Override
  public Set<String> getClassInvolvedIndexes(DatabaseSessionEmbedded session,
      Collection<String> fields) {
    return getClassInvolvedIndexesInternal(session, fields).stream().map(Index::getName)
        .collect(HashSet::new, HashSet::add, HashSet::addAll);
  }

  @Override
  public Set<Index> getClassInvolvedIndexesInternal(DatabaseSessionEmbedded session,
      Collection<String> fields) {
    final var indexManager = session.getSharedContext().getIndexManager();
    return indexManager.getClassInvolvedIndexes(session, name, fields);
  }

  @Override
  public Set<String> getClassInvolvedIndexes(DatabaseSessionEmbedded session, String... fields) {
    assert session.assertIfNotActive();
    return getClassInvolvedIndexes(session, Arrays.asList(fields));
  }

  @Override
  public Set<Index> getClassInvolvedIndexesInternal(DatabaseSessionEmbedded session,
      String... fields) {
    assert session.assertIfNotActive();
    return getClassInvolvedIndexesInternal(session, Arrays.asList(fields));
  }

  @Override
  public boolean areIndexed(DatabaseSessionEmbedded session, Collection<String> fields) {
    assert session.assertIfNotActive();
    final var indexManager = session.getSharedContext().getIndexManager();
    final var currentClassResult = indexManager.areIndexed(session, name, fields);

    initSuperClasses(session);

    if (currentClassResult) {
      return true;
    }
    for (var superClass : superClasses) {
      if (superClass.areIndexed(session, fields)) {
        return true;
      }
    }
    return false;
  }

  @Override
  public boolean areIndexed(DatabaseSessionEmbedded session, String... fields) {
    assert session.assertIfNotActive();
    return areIndexed(session, Arrays.asList(fields));
  }

  @Override
  public Set<String> getClassIndexes() {
    return this.indexes.stream().map(Index::getName).collect(HashSet::new, HashSet::add,
        HashSet::addAll);
  }

  @Override
  public SchemaProperty createProperty(String iPropertyName,
      PropertyTypeInternal iType, PropertyTypeInternal iLinkedType, boolean unsafe) {
    throw new UnsupportedOperationException();
  }

  @Override
  public SchemaProperty createProperty(String iPropertyName,
      PropertyTypeInternal iType, SchemaClass iLinkedClass, boolean unsafe) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void createIndex(String iName, String iType,
      ProgressListener iProgressListener, Map<String, Object> metadata, String algorithm,
      String... fields) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void createIndex(String iName, String iType,
      ProgressListener iProgressListener, Map<String, Object> metadata, String... fields) {
    throw new UnsupportedOperationException();
  }

  @Override
  public Set<Index> getClassIndexesInternal() {
    return this.indexes;
  }

  @Override
  public Index getClassIndex(DatabaseSessionEmbedded session, String name) {
    assert session.assertIfNotActive();
    return session
        .getSharedContext()
        .getIndexManager()
        .getClassIndex(session, this.name, name);
  }

  public void getClassIndexes(DatabaseSessionEmbedded session, final Collection<Index> indexes) {
    assert session.assertIfNotActive();
    session.getSharedContext().getIndexManager()
        .getClassIndexes(session, name, indexes);
  }

  public void getRawClassIndexes(DatabaseSessionEmbedded session, final Collection<Index> indexes) {
    assert session.assertIfNotActive();
    session.getSharedContext().getIndexManager()
        .getClassRawIndexes(session, name, indexes);
  }

  @Override
  public void getIndexesInternal(DatabaseSessionEmbedded session, final Collection<Index> indexes) {
    initSuperClasses(session);

    getClassIndexes(session, indexes);
    for (SchemaClassInternal superClass : superClasses) {
      superClass.getIndexesInternal(session, indexes);
    }
  }

  public void getRawIndexes(DatabaseSessionEmbedded session, final Collection<Index> indexes) {
    initSuperClasses(session);

    getRawClassIndexes(session, indexes);
    for (var superClass : superClasses) {
      superClass.getRawIndexes(session, indexes);
    }
  }

  @Override
  public Set<String> getIndexes() {
    return this.indexes.stream().map(Index::getName).collect(HashSet::new, HashSet::add,
        HashSet::addAll);
  }

  @Override
  public Set<Index> getIndexesInternal() {
    return this.indexes;
  }

  public Set<Index> getRawIndexes() {
    return indexes;
  }

  @Override
  public String toString() {
    return name;
  }

  @Override
  public String getCustom(final String iName) {
    return customFields.get(iName);
  }

  @Override
  public SchemaClass setCustom(String iName, String iValue) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void removeCustom(String iName) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void clearCustom() {
    throw new UnsupportedOperationException();
  }

  @Override
  public Set<String> getCustomKeys() {
    return Collections.unmodifiableSet(customFields.keySet());
  }

  @Override
  public boolean hasCollectionId(int collectionId) {
    return Arrays.binarySearch(collectionIds, collectionId) >= 0;
  }

  @Override
  public boolean hasPolymorphicCollectionId(final int collectionId) {
    return Arrays.binarySearch(polymorphicCollectionIds, collectionId) >= 0;
  }

  @Override
  public SchemaClass set(ATTRIBUTES attribute, Object value) {
    throw new UnsupportedOperationException();
  }

  private void initSuperClasses(DatabaseSessionEmbedded session) {
    if (superClassesNames != null && superClassesNames.size() != superClasses.size()) {
      superClasses.clear();
      for (var superClassName : superClassesNames) {
        var superClass = (SchemaImmutableClass) schema.getClass(superClassName);
        superClass.init(session);
        superClasses.add(superClass);
      }
    }
  }

  private List<SchemaImmutableClass> directSubclasses() {
    var result = subclasses;
    if (result == null) {
      var children = new ArrayList<SchemaImmutableClass>(baseClassesNames.size());
      for (var clsName : baseClassesNames) {
        children.add((SchemaImmutableClass) schema.getClass(clsName));
      }

      // Racing readers can build equivalent lists without taking another class's monitor.
      result = List.copyOf(children);
      subclasses = result;
    }
    return result;
  }

  @Override
  public boolean isEdgeType() {
    return isEdgeType;
  }

  @Override
  public boolean isVertexType() {
    return isVertexType;
  }

  public boolean isFunction() {
    return function;
  }

  public boolean isScheduler() {
    return scheduler;
  }

  public boolean isUser() {
    return user;
  }

  public boolean isRole() {
    return role;
  }

  public boolean isSequence() {
    return sequence;
  }

  @Override
  public SchemaClassImpl getImplementation() {
    return original;
  }

  @Override
  public int hashCode() {
    return name.hashCode();
  }

  @Override
  public boolean equals(Object obj) {
    if (obj == this) {
      return true;
    }

    if (obj instanceof SchemaClassInternal schemaClass) {
      return schemaClass.getBoundToSession() == null && name.equals(schemaClass.getName());
    }

    return false;
  }

  @Nullable @Override
  public DatabaseSessionEmbedded getBoundToSession() {
    return null;
  }
}
