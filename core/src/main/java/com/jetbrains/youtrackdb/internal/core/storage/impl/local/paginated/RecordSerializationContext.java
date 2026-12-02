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

package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated;

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Predicate;

/**
 * Accumulates record serialization operations and executes them within an atomic operation.
 *
 * @since 11/26/13
 */
public class RecordSerializationContext {
  @FunctionalInterface
  public interface TreeWriteObserver {

    void observe(LinkBagPointer pointer, RID primary, RID secondary, int count, boolean inserted);
  }

  private final Deque<RecordSerializationOperation> operations = new ArrayDeque<>();

  public void push(RecordSerializationOperation operation) {
    operations.push(operation);
  }

  public void executeOperations(
      AtomicOperation atomicOperation, AbstractStorage storage) {
    for (var operation : operations) {
      operation.execute(atomicOperation, storage);
    }
    operations.clear();
  }

  /** Returns false if an operation can have effects that the observer cannot account for. */
  public boolean executeOperations(AtomicOperation atomicOperation, AbstractStorage storage,
      Predicate<LinkBagPointer> watch, TreeWriteObserver observer) {
    boolean allEffectsKnown = true;
    for (var operation : operations) {
      if (operation.getClass() == LinkBagUpdateSerializationOperation.class) {
        var update = (LinkBagUpdateSerializationOperation) operation;
        update.execute(atomicOperation, storage, watch.test(update.pointer()) ? observer : null);
      } else {
        if (operation.getClass() == LinkBagDeleteSerializationOperation.class) {
          observer.observe(((LinkBagDeleteSerializationOperation) operation).pointer(),
              null, null, 0, false);
        } else {
          allEffectsKnown = false;
        }
        operation.execute(atomicOperation, storage);
      }
    }

    operations.clear();
    return allEffectsKnown;
  }

  public void clear() {
    operations.clear();
  }
}
