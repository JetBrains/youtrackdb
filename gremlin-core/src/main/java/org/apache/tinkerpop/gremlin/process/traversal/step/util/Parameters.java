/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.tinkerpop.gremlin.process.traversal.step.util;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.GValue;
import org.apache.tinkerpop.gremlin.process.traversal.step.GValueHolder;
import org.apache.tinkerpop.gremlin.process.traversal.step.Scoping;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.ChildAdmission;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalUtil;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.util.iterator.IteratorUtils;

import java.io.Serializable;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The parameters held by a {@link Traversal}.
 *
 * @author Marko A. Rodriguez (http://markorodriguez.com)
 * @author Stephen Mallette (http://stephen.genoprime.com)
 */
public class Parameters implements Cloneable, Serializable {

    private static final long serialVersionUID = 6345356650103575453L;

    public static final Parameters EMPTY = new Parameters();

    private static final Object[] EMPTY_ARRAY = new Object[0];

    protected Map<Object, List<Object>> parameters = new HashMap<>();
    protected Set<String> referencedLabels = new HashSet<>();

    /**
     * A cached list of traversals that serve as parameter values. The list is cached on calls to
     * {@link #set(TraversalParent, Object...)} because when the parameter map is large the cost of iterating it repeatedly on the
     * high number of calls to {@link #getTraversals()} is great.
     */
    protected List<Traversal.Admin<?, ?>> traversals = new ArrayList<>();

    /**
     * Checks for existence of key in parameter set.
     *
     * @param key the key to check
     * @return {@code true} if the key is present and {@code false} otherwise
     */
    public boolean contains(final Object key) {
        return this.parameters.containsKey(key);
    }

    /**
     * Checks for existence of a key and value in a parameter set.
     *
     * @param key the key to check
     * @param value the value to check
     * @return {@code true} if the key and value are present and {@code false} otherwise
     */
    public boolean contains(final Object key, final Object value) {
        return this.contains(key) && this.parameters.get(key).contains(value);
    }

    /**
     * Returns the size of parameter set.
     *
     * @return number of parameters (keys)
     */
    public int size() {
        return parameters.size();
    }

    /**
     * Check if the parameter set is empty.
     *
     * @return {@code true} if the size is zero
     */
    public boolean isEmpty() {
        return parameters.isEmpty();
    }

    /**
     * Renames a key in the parameter set.
     *
     * @param oldKey the key to rename
     * @param newKey the new name of the key
     */
    public void rename(final Object oldKey, final Object newKey) {
        // An occupied destination keeps its existing key unless the removal vacates that slot.
        if (!(newKey instanceof Traversal.Admin<?, ?> child)
                || (!Objects.equals(oldKey, newKey) && this.parameters.containsKey(newKey))) {
            this.parameters.put(newKey, this.parameters.remove(oldKey));
            return;
        }
        try (final ChildAdmission admission = ChildAdmission.reserve(child)) {
            final List<Object> values = this.parameters.remove(oldKey);
            admission.publish(child);
            this.parameters.put(newKey, values);
        }
    }

    /**
     * Gets the list of values for a key, while resolving the values of any parameters that are {@link Traversal}
     * objects.
     */
    public <S, E> List<E> get(final Traverser.Admin<S> traverser, final Object key, final Supplier<E> defaultValue) {
        final List<E> values = (List<E>) this.parameters.get(key);
        if (null == values) return Collections.singletonList(defaultValue.get());
        final List<E> result = new ArrayList<>();
        for (final Object value : values) {
            result.add(value instanceof Traversal.Admin ? TraversalUtil.apply(traverser, (Traversal.Admin<S, E>) value) : (E) value);
        }
        return result;
    }

    /**
     * Gets the value of a key and if that key isn't present returns the default value from the {@link Supplier}.
     *
     * @param key          the key to retrieve
     * @param defaultValue the default value generator which if null will return an empty list
     */
    public <E> List<E> get(final Object key, final Supplier<E> defaultValue) {
        final List<E> list = (List<E>) this.parameters.get(key);
        return (null == list) ? (null == defaultValue ? Collections.emptyList() : Collections.singletonList(defaultValue.get())) : writableView(list);
    }

    /**
     * Remove a key from the parameter set.
     *
     * @param key the key to remove
     * @return the value of the removed key
     */
    public Object remove(final Object key) {
        final List<Object> o = parameters.remove(key);

        // once a key is removed, it's possible that the traversal/label cache will need to be regenerated
        if (IteratorUtils.anyMatch(o.iterator(), p -> p instanceof Traversal.Admin)) {
            traversals.clear();
            traversals = new ArrayList<>();
            for (final List<Object> list : this.parameters.values()) {
                for (final Object object : list) {
                    if (object instanceof Traversal.Admin) {
                        final Traversal.Admin t = (Traversal.Admin) object;
                        addTraversal(t);
                    }
                }
            }
        }

        return o;
    }

    /**
     * Gets the array of keys/values of the parameters while resolving parameter values that contain
     * {@link Traversal} instances.
     */
    public <S> Object[] getKeyValues(final Traverser.Admin<S> traverser, final Object... exceptKeys) {
        if (this.parameters.isEmpty()) return EMPTY_ARRAY;
        final List<Object> keyValues = new ArrayList<>();
        for (final Map.Entry<Object, List<Object>> entry : this.parameters.entrySet()) {
            if (!ArrayUtils.contains(exceptKeys, entry.getKey())) {
                for (final Object value : entry.getValue()) {
                    keyValues.add(entry.getKey() instanceof Traversal.Admin ? TraversalUtil.apply(traverser, (Traversal.Admin<S, ?>) entry.getKey()) : entry.getKey());
                    keyValues.add(value instanceof Traversal.Admin ? TraversalUtil.apply(traverser, (Traversal.Admin<S, ?>) value) : value);
                }
            }
        }
        return keyValues.toArray(new Object[keyValues.size()]);
    }

    /**
     * Gets an immutable set of the parameters without evaluating them in the context of a {@link Traverser} as
     * is done in {@link #getKeyValues(Traverser.Admin, Object...)}.
     *
     * @param exceptKeys keys to not include in the returned {@link Map}
     */
    public Map<Object, List<Object>> getRaw(final Object... exceptKeys) {
        if (parameters.isEmpty()) return Collections.emptyMap();
        final List<Object> exceptions = Arrays.asList(exceptKeys);
        final Map<Object, List<Object>> raw = new HashMap<>();
        for (Map.Entry<Object, List<Object>> entry : parameters.entrySet()) {
            if (!exceptions.contains(entry.getKey())) raw.put(entry.getKey(), writableView(entry.getValue()));
        }

        return Collections.unmodifiableMap(raw);
    }

    /**
     * Set parameters given key/value pairs.
     */
    public void set(final TraversalParent parent, final Object... keyValues) {
        setReplacing(parent, null, keyValues);
    }

    /** Internal mutation-step operation that replaces a parameter only after admission. */
    public void setReplacing(final TraversalParent parent, final T replacedKey, final Object... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw Element.Exceptions.providedKeyValuesMustBeAMultipleOfTwo();
        }

        // Snapshot the caller's array so callbacks cannot substitute an unreserved operand.
        final Object[] operands = keyValues.clone();
        try (final ChildAdmission admission = reserve(Arrays.asList(operands))) {
            if (replacedKey != null) {
                remove(replacedKey);
            }
            setSnapshot(parent, admission, operands);
        }
    }

    /** Validate forwarded operands before publishing from the same snapshot. */
    public void setReserved(final TraversalParent parent, final ChildAdmission admission, final Object... keyValues) {
        final Object[] operands = keyValues.clone();
        for (final Object operand : operands) {
            if (operand instanceof Traversal.Admin<?, ?> child) {
                admission.checkOperand(child);
            }
        }
        setSnapshot(parent, admission, operands);
    }

    private void setSnapshot(final TraversalParent parent, final ChildAdmission admission, final Object[] keyValues) {
        for (int ix = 0; ix < keyValues.length; ix = ix + 2) {
            if (!(keyValues[ix] instanceof String) && !(keyValues[ix] instanceof T) && !(keyValues[ix] instanceof Traversal))
                throw new IllegalArgumentException("The provided key/value array must have a String, T, or Traversal on even array indices");
            if (keyValues[ix+1] instanceof GValue) {
                throw new IllegalArgumentException("The provided key/value array must not contain GValues");
            }

            // check both key and value for traversal instances. track the list of traversals that are present so
            // that elsewhere in Parameters there is no need to iterate all values to not find any. also grab
            // available labels in traversal values
            for (int iy = 0; iy < 2; iy++) {
                if (keyValues[ix + iy] instanceof Traversal.Admin) {
                    final Traversal.Admin t = (Traversal.Admin) keyValues[ix + iy];
                    if (admission.hasReservations()) {
                        if (parent == null) {
                            admission.publish(t);
                        } else {
                            parent.integrateChild(t, admission);
                        }
                        addTraversal(t);
                    } else {
                        addTraversal(t);
                        if (parent != null) {
                            parent.integrateChild(t);
                        }
                    }
                }
            }

            List<Object> values = this.parameters.get(keyValues[ix]);
            if (null == values) {
                values = new ArrayList<>();
                values.add(keyValues[ix + 1]);
                this.parameters.put(keyValues[ix], values);
            } else {
                values.add(keyValues[ix + 1]);
            }
        }
    }

    /**
     * Gets all the {@link Traversal.Admin} objects in the map of parameters.
     */
    public <S, E> List<Traversal.Admin<S, E>> getTraversals() {
        // stupid generics - just need to return "traversals"
        return writableView((List<Traversal.Admin<S, E>>) (Object) this.traversals);
    }

    /**
     * Gets a list of all labels held in parameters that have a traversal as a value.
     */
    public Set<String> getReferencedLabels() {
        return referencedLabels;
    }

    public Parameters clone() {
        try {
            final Parameters clone = (Parameters) super.clone();
            clone.parameters = new HashMap<>();
            clone.traversals = new ArrayList<>();
            for (final Map.Entry<Object, List<Object>> entry : this.parameters.entrySet()) {
                final List<Object> values = new ArrayList<>();
                for (final Object value : entry.getValue()) {
                    if (value instanceof Traversal.Admin) {
                        final Traversal.Admin<?, ?> traversalClone = ((Traversal.Admin) value).clone();
                        clone.traversals.add(traversalClone);
                        values.add(traversalClone);
                    } else
                        values.add(value);
                }
                if (entry.getKey() instanceof Traversal.Admin) {
                    final Traversal.Admin<?, ?> traversalClone = ((Traversal.Admin) entry.getKey()).clone();
                    clone.traversals.add(traversalClone);
                    clone.parameters.put(traversalClone, values);
                } else
                    clone.parameters.put(entry.getKey(), values);
            }
            clone.referencedLabels = new HashSet<>(this.referencedLabels);
            return clone;
        } catch (final CloneNotSupportedException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Parameters that = (Parameters) o;
        return Objects.equals(parameters, that.parameters) && Objects.equals(referencedLabels, that.referencedLabels) && Objects.equals(traversals, that.traversals);
    }

    @Override
    public int hashCode() {
        int result = 1;
        for (final Map.Entry<Object, List<Object>> entry : this.parameters.entrySet()) {
            result ^= entry.getKey().hashCode();
            for (final Object value : entry.getValue()) {
                result ^= Integer.rotateLeft(Objects.hashCode(value), entry.getKey().hashCode());
            }
        }
        return result;
    }

    public String toString() {
        return this.parameters.toString();
    }

    /** Reserve the exact arguments that will be passed to the concrete step. */
    public static ChildAdmission reserveConversion(final Object[]... groups) {
        final List<Traversal.Admin<?, ?>> children = new ArrayList<>();
        for (final Object[] group : groups) {
            for (final Object operand : group) {
                if (operand instanceof Traversal.Admin<?, ?> child) {
                    children.add(child);
                }
            }
        }
        return ChildAdmission.reserveAll(children);
    }

    /** Copy configuration pairs without interpreting their values as holder variables. */
    public Object[] snapshotPairs() {
        final List<Object> pairs = new ArrayList<>();
        getRaw().forEach((key, values) -> values.forEach(value -> {
            pairs.add(key);
            pairs.add(value);
        }));
        return pairs.toArray();
    }

    /** Read-only projection of the values used by mutation placeholder conversion. */
    public static final class Conversion {
        private final Map<String, Object> variables = new LinkedHashMap<>();

        public Conversion(final Collection<GValue<?>> values) {
            values.forEach(value -> variables.put(value.getName(), value.get()));
        }

        public Object resolve(final Object operand) {
            if (operand instanceof GValue<?> value) {
                return variables.containsKey(value.getName()) ? variables.get(value.getName()) : value.get();
            }
            return operand;
        }

        public Object[] properties(final Map<Object, List<Object>> properties) {
            final List<Object> pairs = new ArrayList<>();
            properties.forEach((key, values) -> {
                // updateVariable replaces the whole list on the first matching variable update.
                for (final Map.Entry<String, Object> variable : variables.entrySet()) {
                    if (values.stream().anyMatch(value -> value instanceof GValue<?> g
                            && variable.getKey().equals(g.getName()))) {
                        pairs.add(key);
                        pairs.add(variable.getValue());
                        return;
                    }
                }
                for (final Object value : values) {
                    pairs.add(key);
                    pairs.add(resolve(value));
                }
            });
            return pairs.toArray();
        }

        public boolean hasUpdate(final GValue<?> value) {
            return variables.containsKey(value.getName());
        }

        public void update(final GValueHolder<?, ?> holder) {
            applyUpdates(holder::updateVariable);
        }

        public void applyUpdates(final BiConsumer<String, Object> update) {
            variables.forEach(update);
        }
    }

    private static ChildAdmission reserve(final Iterable<?> operands) {
        final List<Traversal.Admin<?, ?>> children = new ArrayList<>();
        for (final Object operand : operands) {
            if (operand instanceof Traversal.Admin<?, ?> child) {
                children.add(child);
            }
        }
        return ChildAdmission.reserveAll(children);
    }

    private static void publish(final ChildAdmission admission, final Object operand) {
        if (operand instanceof Traversal.Admin<?, ?> child) {
            admission.publish(child);
        }
    }

    private static <E> List<E> writableView(final List<E> values) {
        return values == null ? null : new ParameterList<>(values, values.getClass() == ArrayList.class);
    }

    /** Live view. Retention alone does not integrate a child or rebuild the parameter cache. */
    private static final class ParameterList<E> extends AbstractList<E> implements RandomAccess, Serializable {
        private final List<E> values;
        private final boolean arrayListStorage;

        private ParameterList(final List<E> values, final boolean arrayListStorage) {
            this.values = values;
            this.arrayListStorage = arrayListStorage;
        }

        @Override
        public E get(final int index) {
            return values.get(index);
        }

        @Override
        public int size() {
            return values.size();
        }

        // Use the backing cursors so independent views share the backing list's fail-fast state.
        @Override
        public Iterator<E> iterator() {
            return new ParameterIterator<>(values.iterator());
        }

        @Override
        public ListIterator<E> listIterator(final int index) {
            return new ParameterListIterator(values.listIterator(index));
        }

        private class ParameterIterator<I extends Iterator<E>> implements Iterator<E> {
            final I delegate;

            private ParameterIterator(final I delegate) {
                this.delegate = delegate;
            }

            @Override
            public boolean hasNext() {
                return delegate.hasNext();
            }

            @Override
            public E next() {
                return delegate.next();
            }

            @Override
            public void forEachRemaining(final Consumer<? super E> action) {
                delegate.forEachRemaining(action);
            }

            @Override
            public void remove() {
                delegate.remove();
                modCount++;
            }
        }

        private final class ParameterListIterator extends ParameterIterator<ListIterator<E>>
                implements ListIterator<E> {
            private ParameterListIterator(final ListIterator<E> delegate) {
                super(delegate);
            }

            @Override
            public boolean hasPrevious() {
                return delegate.hasPrevious();
            }

            @Override
            public E previous() {
                return delegate.previous();
            }

            @Override
            public int nextIndex() {
                return delegate.nextIndex();
            }

            @Override
            public int previousIndex() {
                return delegate.previousIndex();
            }

            @Override
            public void set(final E value) {
                write(value, delegate::set);
            }

            @Override
            public void add(final E value) {
                write(value, delegate::add);
                modCount++;
            }

            private void write(final E value, final Consumer<E> edit) {
                if (value instanceof Traversal.Admin<?, ?> child) {
                    try (final ChildAdmission admission = ChildAdmission.reserve(child)) {
                        edit.accept(value);
                        admission.publish(child);
                    }
                } else {
                    edit.accept(value);
                }
            }
        }

        @Override
        public E set(final int index, final E value) {
            Objects.checkIndex(index, size());
            try (final ChildAdmission admission = reserve(Collections.singletonList(value))) {
                publish(admission, value);
                return values.set(index, value);
            }
        }

        @Override
        public void add(final int index, final E value) {
            addAll(index, Collections.singletonList(value));
        }

        @Override
        public boolean addAll(final Collection<? extends E> incoming) {
            return addAll(size(), incoming);
        }

        @Override
        public boolean addAll(final int index, final Collection<? extends E> incoming) {
            Objects.checkIndex(index, size() + 1);
            final List<E> snapshot = new ArrayList<>(incoming);
            try (final ChildAdmission admission = reserve(snapshot)) {
                snapshot.forEach(value -> publish(admission, value));
                final boolean changed = values.addAll(index, snapshot);
                if (changed) {
                    modCount++;
                }
                return changed;
            }
        }

        @Override
        public E remove(final int index) {
            final E removed = values.remove(index);
            modCount++;
            return removed;
        }

        @Override
        public void clear() {
            values.clear();
            modCount++;
        }

        @Override
        public List<E> subList(final int fromIndex, final int toIndex) {
            return new ParameterList<>(values.subList(fromIndex, toIndex), arrayListStorage);
        }

        @Override
        public List<E> reversed() {
            return new ParameterList<>(values.reversed(), arrayListStorage);
        }

        @Override
        public void replaceAll(final UnaryOperator<E> operator) {
            Objects.requireNonNull(operator);
            try (final var pending = new Replacement()) {
                try {
                    // Delegate the order. A reversed view can replace in backing order.
                    values.replaceAll(value -> {
                        pending.commitStore();
                        final E result = operator.apply(value);
                        pending.reserveResult(result);
                        return result;
                    });
                } catch (final ConcurrentModificationException failure) {
                    if (arrayListStorage) {
                        // ArrayList and its views store a returned result before checking modCount.
                        // A callback that throws leaves no pending result.
                        pending.commitStore();
                    }
                    throw failure;
                }
                pending.commitStore();
            }
        }

        /** Hold only the result between its callback and confirmation of the backing store. */
        private static final class Replacement implements AutoCloseable {
            private Traversal.Admin<?, ?> child;
            private ChildAdmission admission;

            private void reserveResult(final Object result) {
                if (result instanceof Traversal.Admin<?, ?> operand) {
                    admission = ChildAdmission.reserve(operand);
                    child = operand;
                }
            }

            private void commitStore() {
                if (admission != null) {
                    final ChildAdmission reserved = admission;
                    admission = null;
                    try (reserved) {
                        reserved.publish(child);
                    } finally {
                        child = null;
                    }
                }
            }

            @Override
            public void close() {
                if (admission != null) {
                    admission.close();
                }
            }
        }
    }

    private void addTraversal(final Traversal.Admin t) {
        this.traversals.add(t);
        for (final Object ss : t.getSteps()) {
            if (ss instanceof Scoping) {
                for (String label : ((Scoping) ss).getScopeKeys()) {
                    this.referencedLabels.add(label);
                }
            }
        }
    }
}
