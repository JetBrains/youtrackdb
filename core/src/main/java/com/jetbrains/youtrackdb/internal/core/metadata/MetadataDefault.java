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
package com.jetbrains.youtrackdb.internal.core.metadata;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SharedContext;
import com.jetbrains.youtrackdb.internal.core.metadata.function.FunctionLibrary;
import com.jetbrains.youtrackdb.internal.core.metadata.function.FunctionLibraryProxy;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaProxy;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Security;
import com.jetbrains.youtrackdb.internal.core.metadata.security.SecurityProxy;
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.SequenceLibrary;
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.SequenceLibraryProxy;
import com.jetbrains.youtrackdb.internal.core.schedule.Scheduler;
import com.jetbrains.youtrackdb.internal.core.schedule.SchedulerProxy;
import java.io.IOException;
import javax.annotation.Nullable;

public class MetadataDefault implements MetadataInternal {

  public static final String COLLECTION_INTERNAL_NAME = "internal";
  public static final String INDEX_BUILD_STATE_COLLECTION_NAME = "index_build_state";

  /**
   * The collection id of {@link #COLLECTION_INTERNAL_NAME}: always {@code 0} — it is the first
   * collection created inside the storage-create atomic operation, before any other collection
   * can claim a slot, on every storage profile.
   */
  public static final int COLLECTION_INTERNAL_ID = 0;

  /**
   * Name prefix of the storage-birth blob collections ({@code $blob0..N-1}). Shared between the
   * creator loop in {@code AbstractStorage.doCreate} and the register-only enumeration in
   * {@code SharedContext.create}, so the two sides of the name contract cannot drift apart. The
   * concrete {@code $blob<i>} shape itself is a design-pinned constant (Track 8 ruling R3) —
   * tests pin the literal independently on purpose.
   */
  public static final String BLOB_COLLECTION_NAME_PREFIX = "$blob";

  protected int schemaCollectionId;

  protected SchemaProxy schema;
  protected Security security;
  protected FunctionLibraryProxy functionLibrary;
  protected SchedulerProxy scheduler;
  protected SequenceLibraryProxy sequenceLibrary;

  private ImmutableSchema immutableSchema = null;
  private int immutableCount = 0;
  private DatabaseSessionEmbedded database;

  public MetadataDefault() {
  }

  public MetadataDefault(DatabaseSessionEmbedded databaseDocument) {
    this.database = databaseDocument;
  }

  @Deprecated
  public void load() {
  }

  @Deprecated
  public void create() throws IOException {
  }

  @Override
  public SchemaProxy getSchema() {
    return schema;
  }

  public SchemaInternal getSchemaInternal() {
    return schema;
  }

  @Override
  public void makeThreadLocalSchemaSnapshot() {
    if (this.immutableCount == 0) {
      if (schema != null) {
        this.immutableSchema = schema.makeSnapshot();
      }
    }
    this.immutableCount++;
  }

  @Override
  public void clearThreadLocalSchemaSnapshot() {
    this.immutableCount--;
    if (this.immutableCount == 0) {
      this.immutableSchema = null;
    }
  }

  /**
   * The current thread-local schema-snapshot pin depth — test observability for the commit
   * path's single-owner pin/clear pairing (every commit escape path must return the count to its
   * pre-commit value; a leak freezes the session's schema view, a double clear drives the count
   * negative and poisons the next pin). Not used by production code.
   */
  public int getThreadLocalSchemaSnapshotPinCount() {
    return immutableCount;
  }

  public void forceClearThreadLocalSchemaSnapshot() {
    if (this.immutableCount == 0) {
      this.immutableSchema = null;
    } else {
      throw new IllegalStateException("Attempted to force clear local schema snapshot for thread " +
          Thread.currentThread().getName() + " but the snapshot usage count is not zero: "
          + this.immutableCount);
    }
  }

  /**
   * Rebuilds the pinned thread-local snapshot in place, preserving the pin count. The schema-carry
   * commit pins its snapshot once at entry and holds that pin across the whole commit; after the
   * commit resolves provisional collection ids inside the transaction-local schema, the pinned
   * snapshot still serves the stale provisional view, and
   * {@link #forceClearThreadLocalSchemaSnapshot()} cannot refresh it (it throws while a pin is
   * held, by design). This method is that refresh: it requires a held pin and swaps the pinned
   * snapshot for a freshly built one.
   *
   * @throws IllegalStateException when no snapshot pin is held; with a zero count there is nothing
   *     to rebuild, and the caller should pin normally instead.
   */
  public void rebuildThreadLocalSchemaSnapshot() {
    if (this.immutableCount == 0) {
      throw new IllegalStateException(
          "Attempted to rebuild the thread-local schema snapshot for thread "
              + Thread.currentThread().getName()
              + " but no snapshot pin is held (usage count is zero)");
    }
    this.immutableSchema = schema.makeSnapshot();
  }

  /** Returns the pinned view without falling back to snapshot creation. */
  @Nullable public ImmutableSchema getPinnedSchemaSnapshot() {
    return immutableSchema;
  }

  @Nullable public ImmutableSchema getImmutableSchemaSnapshot() {
    if (immutableSchema == null) {
      if (schema == null) {
        return null;
      }
      return schema.makeSnapshot();
    }
    return immutableSchema;
  }

  public Security getSecurity() {
    return security;
  }

  public SharedContext init(SharedContext shared) {
    schemaCollectionId = database.getCollectionIdByName(COLLECTION_INTERNAL_NAME);

    schema = new SchemaProxy(shared.getSchema(), database);
    security = new SecurityProxy(shared.getSecurity(), database);
    functionLibrary = new FunctionLibraryProxy(shared.getFunctionLibrary(), database);
    sequenceLibrary = new SequenceLibraryProxy(shared.getSequenceLibrary(), database);
    scheduler = new SchedulerProxy(shared.getScheduler(), database);
    return shared;
  }

  /**
   * Reloads the internal objects.
   */
  public void reload() {
    // RELOAD ALL THE SHARED CONTEXT
    database.getSharedContext().reload(database);
    // ADD HERE THE RELOAD OF A PROXY OBJECT IF NEEDED
  }

  /**
   * Closes internal objects
   */
  @Deprecated
  public void close() {
    // DO NOTHING BECAUSE THE PROXY OBJECT HAVE NO DIRECT STATE
    // ADD HERE THE CLOSE OF A PROXY OBJECT IF NEEDED
  }

  protected DatabaseSessionEmbedded getDatabase() {
    return database;
  }

  public FunctionLibrary getFunctionLibrary() {
    return functionLibrary;
  }

  public SequenceLibrary getSequenceLibrary() {
    return sequenceLibrary;
  }

  @Override
  public Scheduler getScheduler() {
    return scheduler;
  }
}
