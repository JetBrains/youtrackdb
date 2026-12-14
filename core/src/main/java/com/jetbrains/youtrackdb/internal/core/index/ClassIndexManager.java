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

package com.jetbrains.youtrackdb.internal.core.index;

import com.jetbrains.youtrackdb.internal.common.comparator.DefaultComparator;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityEmbeddedMapImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityEmbeddedSetImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkMapIml;
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkSetImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.MultiValueChangeEvent;
import com.jetbrains.youtrackdb.internal.core.db.record.MultiValueChangeTimeLine;
import com.jetbrains.youtrackdb.internal.core.db.record.TrackedMultiValue;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaImmutableClass;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Handles indexing when records change.
 */
public class ClassIndexManager {

  public static void checkIndexesAfterCreate(
      EntityImpl entity, FrontendTransaction transaction) {
    processIndexOnCreate(transaction, entity);
  }

  public static void reIndex(FrontendTransaction transaction, EntityImpl entity,
      Index index) {
    addIndexEntry(transaction, entity, entity.getIdentity(), index);
  }

  private static void processIndexOnCreate(FrontendTransaction transaction,
      EntityImpl entity) {
    SchemaImmutableClass cls = null;
    if (entity != null) {
      cls = entity.getImmutableSchemaClass(transaction.getDatabaseSession());
    }
    if (cls != null) {
      final Collection<Index> indexes = cls.getRawIndexes();
      addIndexesEntries(transaction, entity, indexes);
    }
  }

  public static void checkIndexesAfterUpdate(
      EntityImpl entity, FrontendTransaction transaction) {
    processIndexOnUpdate(transaction, entity);
  }

  private static void processIndexOnUpdate(FrontendTransaction transaction,
      EntityImpl entity) {
    SchemaImmutableClass cls = null;
    if (entity != null) {
      cls = entity.getImmutableSchemaClass(transaction.getDatabaseSession());
    }
    if (cls == null) {
      return;
    }

    final Collection<Index> indexes = cls.getRawIndexes();
    if (!indexes.isEmpty()) {
      var dirtyProperties = entity.getDirtyPropertiesBetweenCallbacksInternal(false, false);
      var dirtyFields = new HashSet<>(dirtyProperties);

      if (!dirtyFields.isEmpty()) {
        for (final var index : indexes) {
          processIndexUpdate(transaction, entity, dirtyFields, index);
        }
      }
    }
  }

  public static void checkIndexesAfterDelete(
      EntityImpl entity, FrontendTransaction transaction) {
    processIndexOnDelete(transaction, entity);
  }

  private static void processCompositeIndexUpdate(
      FrontendTransaction transaction,
      final Index index,
      final Set<String> dirtyFields,
      final EntityImpl record) {
    final var indexDefinition =
        (CompositeIndexDefinition) index.getDefinition();

    final var indexProperties = indexDefinition.getProperties();
    // Only dirty components of this index affect routing. Unrelated properties do not
    // require reconstructing the old collection or its Cartesian product.
    var definitions = indexDefinition.getIndexDefinitions();
    var dirtyComponents = indexProperties.stream().filter(dirtyFields::contains).toList();
    if (dirtyComponents.isEmpty()) {
      return;
    }
    index.refreshForFreshWork(transaction);
    if (dirtyComponents.size() == 1
        && definitions.stream().filter(IndexDefinitionMultiValue.class::isInstance).count() == 1) {
      String field = dirtyComponents.getFirst();
      int position = indexProperties.indexOf(field);
      var timeline = record.getCollectionTimeLine(field);
      if (definitions.get(position) instanceof IndexDefinitionMultiValue component
          && timeline != null) {
        var scalars = new ArrayList<Object>(indexProperties.size());
        for (int j = 0; j < indexProperties.size(); j++) {
          Object value = j == position ? null : definitions.get(j)
              .createValue(transaction, record.<Object>getPropertyInternal(indexProperties.get(j)));
          if (j != position && value == null && indexDefinition.isNullValuesIgnored()) {
            return;
          }
          scalars.add(value);
        }
        processIndexUpdateEvents(transaction, index, record, component,
            record.getPropertyInternal(field), timeline, key -> {
              var composite = new CompositeKey();
              for (int j = 0; j < scalars.size(); j++) {
                composite.addKey(j == position ? key : scalars.get(j));
              }
              return composite;
            }, true);
        return;
      }
    }
    for (final var indexField : indexProperties) {
      if (dirtyFields.contains(indexField)) {
        final List<Object> origValues = new ArrayList<>(indexProperties.size());
        for (var i = 0; i < indexProperties.size(); i++) {
          final var indexProperty = indexProperties.get(i);

          if (!indexDefinition.isMultivaluePropertyIndex(i)) {
            if (dirtyFields.contains(indexProperty)) {
              origValues.add(record.getOriginalValue(indexProperty));
            } else {
              origValues.add(record.getProperty(indexProperty));
            }
          } else {
            final MultiValueChangeTimeLine<?, ?> multiValueChangeTimeLine =
                record.getCollectionTimeLine(
                    indexProperty);
            if (multiValueChangeTimeLine == null) {
              if (dirtyFields.contains(indexProperty)) {
                origValues.add(
                    record.getOriginalValue(indexProperty));
              } else {
                origValues.add(
                    record.getPropertyInternal(indexProperty));
              }
            } else {
              @SuppressWarnings("rawtypes")
              final TrackedMultiValue fieldValue = record.getPropertyInternal(indexProperty);
              @SuppressWarnings("unchecked")
              final var restoredMultiValue = fieldValue.returnOriginalState(transaction,
                  multiValueChangeTimeLine.getMultiValueChangeEvents());
              origValues.add(restoredMultiValue);
            }
          }
        }

        if (!indexDefinition.hasMultiValueProperties()) {
          final var origValue = indexDefinition.createValue(transaction, origValues);
          final var newValue = indexDefinition.getDocumentValueToIndex(transaction, record);

          if (!indexDefinition.isNullValuesIgnored() || origValue != null) {
            addRemove(transaction, index, origValue, record);
          }

          if (!indexDefinition.isNullValuesIgnored() || newValue != null) {
            addPut(transaction, index, newValue, record.getIdentity());
          }
        } else {
          final var origValue = indexDefinition.createValue(transaction, origValues);
          final var newValue = indexDefinition.getDocumentValueToIndex(transaction, record);
          processIndexUpdateFieldAssignment(transaction, index, record, origValue, newValue);
        }
        return;
      }
    }
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void processSingleIndexUpdate(
      final Index index,
      final Set<String> dirtyFields,
      final EntityImpl iRecord,
      FrontendTransaction transaction) {
    final var indexDefinition = index.getDefinition();
    final var indexFields = indexDefinition.getProperties();

    if (indexFields.isEmpty()) {
      return;
    }

    final var indexField = indexFields.getFirst();
    if (!dirtyFields.contains(indexField)) {
      return;
    }
    index.refreshForFreshWork(transaction);

    final MultiValueChangeTimeLine<?, ?> multiValueChangeTimeLine =
        iRecord.getCollectionTimeLine(indexField);
    if (multiValueChangeTimeLine != null) {
      processIndexUpdateEvents(transaction, index, iRecord,
          (IndexDefinitionMultiValue) indexDefinition, iRecord.getPropertyInternal(indexField),
          multiValueChangeTimeLine, Function.identity(), false);

    } else {
      final var origValue =
          indexDefinition.createValue(transaction, iRecord.getOriginalValue(indexField));
      final var newValue = indexDefinition.getDocumentValueToIndex(transaction, iRecord);

      processIndexUpdateFieldAssignment(transaction, index, iRecord, origValue, newValue);
    }
  }

  private static void processIndexUpdateFieldAssignment(
      FrontendTransaction transaction, Index index, EntityImpl iRecord, final Object origValue,
      final Object newValue) {
    final var indexDefinition = index.getDefinition();
    if ((origValue instanceof Collection) && (newValue instanceof Collection)) {
      final var oldKeys = preparedKeys(index, (Collection<?>) origValue);
      final var newKeys = preparedKeys(index, (Collection<?>) newValue);
      for (var entry : oldKeys.entrySet()) {
        if (!newKeys.containsKey(entry.getKey())
            && (!indexDefinition.isNullValuesIgnored() || entry.getKey() != null)) {
          addRemove(transaction, index, entry.getValue(), iRecord);
        }
      }
      for (var entry : newKeys.entrySet()) {
        if (!oldKeys.containsKey(entry.getKey())
            && (!indexDefinition.isNullValuesIgnored() || entry.getKey() != null)) {
          addPut(transaction, index, entry.getValue(), iRecord);
        }
      }
    } else {
      deleteIndexKey(transaction, index, iRecord, origValue);
      if (newValue instanceof Collection) {
        for (final var newValueItem : (Collection<?>) newValue) {
          addPut(transaction, index, newValueItem, iRecord.getIdentity());
        }
      } else if (!indexDefinition.isNullValuesIgnored() || newValue != null) {
        addPut(transaction, index, newValue, iRecord.getIdentity());
      }
    }
  }

  private static Map<Object, Object> preparedKeys(Index index, Collection<?> values) {
    // Compare binary keys by content. Keep raw representatives for the mutation APIs,
    // which apply collation and shortening themselves.
    final var keys = new TreeMap<Object, Object>(DefaultComparator.INSTANCE);
    for (var value : values) {
      keys.putIfAbsent(index.getCollatingValue(value), value);
    }
    return keys;
  }

  private static final class TouchedKey {
    final Object raw;
    int delta;
    int current;
    Object lookup;

    TouchedKey(Object raw) {
      this.raw = raw;
    }
  }

  private static void processIndexUpdateEvents(FrontendTransaction transaction, Index index,
      EntityImpl record, IndexDefinitionMultiValue definition, Object current,
      MultiValueChangeTimeLine<?, ?> timeline, Function<Object, Object> wrap,
      boolean composite) {
    boolean[] directSet = {directEmbeddedSetCounts(index, definition, current)};
    int setPrefixLength = directSet[0] ? index.keyPrefixLength() : -1;
    var touched = new TreeMap<Object, TouchedKey>(DefaultComparator.INSTANCE);
    BiFunction<Object, Integer, TouchedKey> touch = (raw, delta) -> {
      Object lookup = definition.createSingleValue(transaction, raw);
      // Check converted event keys only. Keep the same conservative UTF-8 margin as maps.
      if (directSet[0] && setPrefixLength >= 0 && lookup instanceof String string
          && 3L * string.length() >= (long) setPrefixLength - 3) {
        directSet[0] = false;
      }
      Object key = wrap.apply(lookup);
      var counts = touched.computeIfAbsent(index.getCollatingValue(key),
          ignored -> new TouchedKey(key));
      counts.delta += delta;
      counts.lookup = lookup;
      return counts;
    };
    boolean directMap = (current instanceof EntityEmbeddedMapImpl<?>
        || current.getClass() == EntityLinkMapIml.class)
        && definition instanceof PropertyMapIndexDefinition mapDefinition
        && mapDefinition.getIndexBy() == PropertyMapIndexDefinition.INDEX_BY.KEY
        && componentCollateClass(index, definition)
            == com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate.class;
    int prefixLength = directMap ? index.keyPrefixLength() : -1;
    boolean byKey = (definition instanceof PropertyMapIndexDefinition map
        && map.getIndexBy() == PropertyMapIndexDefinition.INDEX_BY.KEY)
        || definition instanceof PropertyLinkBagIndexDefinition;
    int sizeDelta = 0;
    if (current instanceof Map<?, ?> map) {
      // The first event identifies the old entry. A current lookup supplies its final state.
      // In particular, a phantom ADD from replace on an absent key contributes no delta.
      var firstEvents = new java.util.HashMap<Object, MultiValueChangeEvent<?, ?>>();
      for (var event : timeline.getMultiValueChangeEvents()) {
        firstEvents.putIfAbsent(event.getKey(), event);
        // UTF-16 units bound UTF-8 bytes conservatively, including surrogate pairs.
        // Leave room for a stored prefix that stops before a four-byte code point.
        if (directMap && prefixLength >= 0 && event.getKey() instanceof String key
            && 3L * key.length() >= (long) prefixLength - 3) {
          directMap = false;
        }
      }
      for (var entry : firstEvents.entrySet()) {
        var event = entry.getValue();
        boolean wasPresent = event.getChangeType() != MultiValueChangeEvent.ChangeType.ADD;
        boolean isPresent = map.containsKey(entry.getKey());
        if (wasPresent) {
          touch.apply(byKey ? entry.getKey() : event.getOldValue(), -1).current =
              byKey && isPresent ? 1 : 0;
        }
        if (isPresent) {
          touch.apply(byKey ? entry.getKey() : map.get(entry.getKey()), 1).current =
              byKey ? 1 : 0;
        }
        sizeDelta += (isPresent ? 1 : 0) - (wasPresent ? 1 : 0);
      }
    } else {
      // Lists, sets and bags emit one delta per tracked item change.
      for (var event : timeline.getMultiValueChangeEvents()) {
        if (event.getChangeType() != MultiValueChangeEvent.ChangeType.ADD) {
          var unused = touch.apply(byKey ? event.getKey() : event.getOldValue(), -1);
        }
        if (event.getChangeType() != MultiValueChangeEvent.ChangeType.REMOVE) {
          var unused = touch.apply(byKey ? event.getKey() : event.getValue(), 1);
        }
        sizeDelta += switch (event.getChangeType()) {
          case ADD -> 1;
          case REMOVE -> -1;
          case UPDATE -> 0;
        };
      }
    }
    Object nullKey = wrap.apply(null);
    Object preparedNull = index.getCollatingValue(nullKey);
    var nullCounts = touched.computeIfAbsent(preparedNull, ignored -> new TouchedKey(nullKey));
    int[] size = {0};
    if (directSet[0]) {
      var set = (EntityEmbeddedSetImpl<?>) current;
      size[0] = set.size();
      for (var counts : touched.values()) {
        // Several raw events can normalize to one key. Only the converted value has
        // the membership relation proved by the final set's exact type record.
        counts.current = set.contains(counts == nullCounts ? null : counts.lookup) ? 1 : 0;
      }
    } else if (directMap) {
      size[0] = ((Map<?, ?>) current).size();
    } else if (directLinkCounts(index, definition)
        && ((definition instanceof PropertyLinkBagIndexDefinition && current instanceof LinkBag)
            || (definition instanceof PropertyListIndexDefinition
                && current.getClass() == EntityLinkSetImpl.class))) {
      size[0] = current instanceof LinkBag bag ? bag.size() : ((EntityLinkSetImpl) current).size();
      for (var counts : touched.values()) {
        RID rid = counts == nullCounts ? null
            : ((Identifiable) java.util.Objects.requireNonNull(counts.lookup)).getIdentity();
        counts.current = current instanceof LinkBag bag ? bag.getCount(rid)
            : ((EntityLinkSetImpl) current).getDelegate().getCount(rid);
      }
    } else {
      // BY KEY normalization sets current counts even for ineligible maps. Clear them
      // before the fallback scan accumulates the actual counts.
      touched.values().forEach(counts -> counts.current = 0);
      forEachIndexItem(current, definition, raw -> {
        size[0]++;
        Object key = wrap.apply(definition.createSingleValue(transaction, raw));
        var counts = touched.get(index.getCollatingValue(key));
        if (counts != null) {
          counts.current++;
        }
      });
    }
    // Old counts come from deltas, never a copy or replay of the old collection.
    // YTDB-1558 tracks missing or incorrect events that this path cannot reconstruct.
    int oldSize = Math.max(0, size[0] - sizeDelta);
    boolean ignored = index.getDefinition().isNullValuesIgnored();
    boolean collapsesSingleton = definition instanceof PropertyMapIndexDefinition;
    for (var counts : touched.values()) {
      int oldCount = Math.max(0, counts.current - counts.delta);
      boolean before = counts == nullCounts
          ? collectionNullKeyPresent(composite, ignored, collapsesSingleton, oldSize, oldCount)
          : oldCount > 0;
      boolean after = counts == nullCounts
          ? collectionNullKeyPresent(composite, ignored, collapsesSingleton, size[0],
              counts.current)
          : counts.current > 0;
      if (before && !after) {
        addRemove(transaction, index, counts.raw, record);
      } else if (!before && after) {
        addPut(transaction, index, counts.raw, record);
      }
    }
  }

  /**
   * Creation's collection-level null rule. Empty composites contribute a null part when
   * indexed. A singleton map collapses to a scalar, so ignored nulls suppress that key.
   * Lists and bags retain null items as collection components instead.
   */
  static boolean collectionNullKeyPresent(boolean composite, boolean ignored,
      boolean collapsesSingleton, int size, int nullCount) {
    if (!composite) {
      return !ignored && nullCount > 0;
    }
    if (ignored) {
      return nullCount > 0 && !(collapsesSingleton && size == 1);
    }
    return nullCount > 0 || size == 0;
  }

  private static boolean directEmbeddedSetCounts(Index index,
      IndexDefinitionMultiValue definition, Object current) {
    // Lists share the definition but not set membership semantics. Subclasses can override it.
    if (current.getClass() != EntityEmbeddedSetImpl.class
        || !(definition instanceof PropertyListIndexDefinition)) {
      return false;
    }
    Class<?> keyClass = switch (definition.getTypes()[0]) {
      case BOOLEAN -> Boolean.class;
      case BYTE -> Byte.class;
      case SHORT -> Short.class;
      case INTEGER -> Integer.class;
      case LONG -> Long.class;
      case FLOAT -> Float.class;
      case DOUBLE -> Double.class;
      case STRING -> String.class;
      default -> null;
    };
    if (keyClass == null || !((EntityEmbeddedSetImpl<?>) current).hasExactItemClass(keyClass)) {
      return false;
    }
    var collate = componentCollateClass(index, definition);
    return collate == com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate.class
        || (keyClass != String.class
            && collate
                == com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate.class);
  }

  private static boolean directLinkCounts(Index index, IndexDefinitionMultiValue definition) {
    // Secondary bag definitions index opposite vertices and still need the collection scan.
    if (!(definition instanceof PropertyLinkBagIndexDefinition)
        && !(definition instanceof PropertyListIndexDefinition
            && definition.getTypes()[0] == PropertyTypeInternal.LINK)) {
      return false;
    }
    var collate = componentCollateClass(index, definition);
    // Subclasses may transform links. Only these exact built-ins preserve primary identities.
    return collate == com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate.class
        || collate == com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate.class;
  }

  private static Class<?> componentCollateClass(
      Index index, IndexDefinitionMultiValue definition) {
    var collate = index.getDefinition().getCollate();
    if (index.getDefinition() instanceof CompositeIndexDefinition composite) {
      if (!(collate instanceof CompositeCollate components)) {
        return null;
      }
      // Use identity, not equals: equal definitions can have distinct component collations.
      var definitions = composite.getIndexDefinitions();
      for (int i = 0; i < definitions.size(); i++) {
        if (definitions.get(i) == definition) {
          return components.getCollates().get(i).getClass();
        }
      }
      throw new IllegalStateException("Missing collection index component");
    }
    return collate.getClass();
  }

  private static void forEachIndexItem(Object current, IndexDefinitionMultiValue definition,
      Consumer<Object> consumer) {
    if (current instanceof LinkBag bag) {
      for (var item : bag) {
        consumer.accept(definition instanceof PropertyLinkBagIndexDefinition
            ? item.primaryRid() : item.secondaryRid());
      }
    } else if (current instanceof Map<?, ?> map) {
      var values = ((PropertyMapIndexDefinition) definition).getIndexBy()
          == PropertyMapIndexDefinition.INDEX_BY.KEY ? map.keySet() : map.values();
      values.forEach(consumer);
    } else {
      ((Iterable<?>) current).forEach(consumer);
    }
  }

  private static boolean processCompositeIndexDelete(
      FrontendTransaction transaction,
      final Index index,
      final Set<String> dirtyFields,
      final EntityImpl record) {
    final var indexDefinition =
        (CompositeIndexDefinition) index.getDefinition();

    final var indexProperties = indexDefinition.getProperties();
    for (final var indexProperty : indexProperties) {
      // REMOVE IT
      if (dirtyFields.contains(indexProperty)) {
        final List<Object> origValues = new ArrayList<>(indexProperties.size());

        var multiValueIndex = -1;
        for (var i = 0; i < indexProperties.size(); ++i) {
          final var property = indexProperties.get(i);
          if (!indexDefinition.isMultivaluePropertyIndex(i)) {
            if (dirtyFields.contains(property)) {
              origValues.add(record.getOriginalValue(property));
            } else {
              origValues.add(record.getProperty(property));
            }
          } else {
            var multiValueChangeTimeLine = record.getCollectionTimeLine(property);
            if (multiValueChangeTimeLine != null) {
              @SuppressWarnings("rawtypes")
              final TrackedMultiValue propertyValue = record.getProperty(
                  property);
              @SuppressWarnings("unchecked")
              final var restoredMultiValue =
                  propertyValue.returnOriginalState(transaction,
                      multiValueChangeTimeLine.getMultiValueChangeEvents());
              origValues.add(multiValueIndex, restoredMultiValue);
            } else if (dirtyFields.contains(property)) {
              origValues.add(multiValueIndex, record.getOriginalValue(property));
            } else {
              origValues.add(multiValueIndex, record.getProperty(property));
            }
          }
        }

        final var origValue = indexDefinition.createValue(transaction, origValues);
        deleteIndexKey(transaction, index, record, origValue);
        return true;
      }
    }
    return false;
  }

  private static void deleteIndexKey(
      FrontendTransaction transaction, final Index index, final EntityImpl iRecord,
      final Object origValue) {
    final var indexDefinition = index.getDefinition();
    if (origValue instanceof Collection) {
      for (final var valueItem : (Collection<?>) origValue) {
        if (!indexDefinition.isNullValuesIgnored() || valueItem != null) {
          addRemove(transaction, index, valueItem, iRecord);
        }
      }
    } else if (!indexDefinition.isNullValuesIgnored() || origValue != null) {
      addRemove(transaction, index, origValue, iRecord);
    }
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static boolean processSingleIndexDelete(
      FrontendTransaction transaction,
      final Index index,
      final Set<String> dirtyFields,
      final EntityImpl iRecord) {
    final var indexDefinition = index.getDefinition();

    final var indexFields = indexDefinition.getProperties();
    if (indexFields.isEmpty()) {
      return false;
    }

    final var indexField = indexFields.getFirst();
    if (dirtyFields.contains(indexField)) {
      final MultiValueChangeTimeLine<?, ?> multiValueChangeTimeLine =
          iRecord.getCollectionTimeLine(indexField);

      final Object origValue;
      if (multiValueChangeTimeLine != null) {
        final TrackedMultiValue fieldValue = iRecord.getProperty(indexField);
        final var restoredMultiValue =
            fieldValue.returnOriginalState(transaction,
                multiValueChangeTimeLine.getMultiValueChangeEvents());
        origValue = indexDefinition.createValue(transaction, restoredMultiValue);
      } else {
        origValue = indexDefinition.createValue(transaction, iRecord.getOriginalValue(indexField));
      }
      deleteIndexKey(transaction, index, iRecord, origValue);
      return true;
    }
    return false;
  }

  public static void processIndexUpdate(
      FrontendTransaction transaction,
      EntityImpl entity,
      Set<String> dirtyFields,
      Index index) {
    if (index.getDefinition() instanceof CompositeIndexDefinition) {
      processCompositeIndexUpdate(transaction, index, dirtyFields, entity);
    } else {
      processSingleIndexUpdate(index, dirtyFields, entity, transaction);
    }
  }

  public static void addIndexesEntries(
      FrontendTransaction transaction, EntityImpl entity, final Collection<Index> indexes) {
    // STORE THE RECORD IF NEW, OTHERWISE ITS RID
    final Identifiable rid = entity.getIdentity();

    for (final var index : indexes) {
      index.refreshForFreshWork(transaction);
      addIndexEntry(transaction, entity, rid, index);
    }
  }

  private static void addIndexEntry(
      FrontendTransaction transaction, EntityImpl entity, Identifiable rid, Index index) {
    final var indexDefinition = index.getDefinition();
    final var key = indexDefinition.getDocumentValueToIndex(transaction, entity);
    if (key instanceof Collection) {
      for (final var keyItem : (Collection<?>) key) {
        if (!indexDefinition.isNullValuesIgnored() || keyItem != null) {
          addPut(transaction, index, keyItem, rid);
        }
      }
    } else if (!indexDefinition.isNullValuesIgnored() || key != null) {
      addPut(transaction, index, key, rid);
    }
  }

  public static void processIndexOnDelete(FrontendTransaction transaction,
      EntityImpl entity) {
    SchemaImmutableClass cls = null;
    if (entity != null) {
      cls = entity.getImmutableSchemaClass(transaction.getDatabaseSession());
    }
    if (cls == null) {
      return;
    }

    final Collection<Index> indexes = new ArrayList<>(cls.getRawIndexes());
    for (final var index : indexes) {
      index.refreshForFreshWork(transaction);
    }

    if (!indexes.isEmpty()) {
      var dirtyProperties = entity.getDirtyPropertiesBetweenCallbacksInternal(false, false);
      var dirtyFields = new HashSet<>(dirtyProperties);

      if (!dirtyFields.isEmpty()) {
        // REMOVE INDEX OF ENTRIES FOR THE OLD VALUES
        final var indexIterator = indexes.iterator();

        while (indexIterator.hasNext()) {
          final var index = indexIterator.next();

          final boolean result;
          if (index.getDefinition() instanceof CompositeIndexDefinition) {
            result = processCompositeIndexDelete(transaction, index, dirtyFields, entity);
          } else {
            result = processSingleIndexDelete(transaction, index, dirtyFields, entity);
          }

          if (result) {
            indexIterator.remove();
          }
        }
      }
    }

    // REMOVE INDEX OF ENTRIES FOR THE NON CHANGED ONLY VALUES
    for (final var index : indexes) {
      final var key = index.getDefinition().getDocumentValueToIndex(transaction, entity);
      deleteIndexKey(transaction, index, entity, key);
    }
  }

  private static void addPut(FrontendTransaction transaction, Index index, Object key,
      Identifiable value) {
    index.stagePut(transaction, key, value);
  }

  private static void addRemove(FrontendTransaction transaction, Index index, Object key,
      Identifiable value) {
    index.stageRemove(transaction, key, value);
  }
}
