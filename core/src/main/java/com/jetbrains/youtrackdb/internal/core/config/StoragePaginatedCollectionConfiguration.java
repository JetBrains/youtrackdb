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

package com.jetbrains.youtrackdb.internal.core.config;

/**
 * Configuration for a paginated storage collection.
 *
 * @since 09.07.13
 */
public class StoragePaginatedCollectionConfiguration implements StorageCollectionConfiguration {

  public static final float DEFAULT_GROW_FACTOR = (float) 1.2;
  public float recordOverflowGrowFactor = DEFAULT_GROW_FACTOR;
  public float recordGrowFactor = DEFAULT_GROW_FACTOR;
  public String compression;
  public String encryption;
  public String encryptionKey;
  public int id;
  public String name;
  public String location;
  public boolean useWal = true;
  public String conflictStrategy;
  private final int binaryVersion;
  /**
   * The component id is never reused and identifies the collection's layout 30 page files.
   * The collection id ({@link #id}) is part of each record id and can be reused after a drop.
   * Null means a layout 29 entry without a component id.
   */
  private final Integer componentId;
  private final long startOffset;

  public StoragePaginatedCollectionConfiguration(
      final int id,
      final String name,
      final String location,
      final boolean useWal,
      final float recordOverflowGrowFactor,
      final float recordGrowFactor,
      final String compression,
      final String iEncryption,
      final String iEncryptionKey,
      final String conflictStrategy,
      int binaryVersion) {
    this(id, name, location, useWal, recordOverflowGrowFactor, recordGrowFactor, compression,
        iEncryption, iEncryptionKey, conflictStrategy, binaryVersion, null);
  }

  public StoragePaginatedCollectionConfiguration(
      final int id,
      final String name,
      final String location,
      final boolean useWal,
      final float recordOverflowGrowFactor,
      final float recordGrowFactor,
      final String compression,
      final String iEncryption,
      final String iEncryptionKey,
      final String conflictStrategy,
      final int binaryVersion,
      final Integer componentId) {
    this(id, name, location, useWal, recordOverflowGrowFactor, recordGrowFactor, compression,
        iEncryption, iEncryptionKey, conflictStrategy, binaryVersion, componentId, 0);
  }

  public StoragePaginatedCollectionConfiguration(
      final int id,
      final String name,
      final String location,
      final boolean useWal,
      final float recordOverflowGrowFactor,
      final float recordGrowFactor,
      final String compression,
      final String iEncryption,
      final String iEncryptionKey,
      final String conflictStrategy,
      final int binaryVersion,
      final Integer componentId,
      final long startOffset) {
    if (startOffset < 0) {
      throw new IllegalArgumentException("Negative collection start offset: " + startOffset);
    }
    this.startOffset = startOffset;
    this.componentId = componentId;
    this.id = id;
    this.name = name;
    this.location = location;
    this.useWal = useWal;
    this.recordOverflowGrowFactor = recordOverflowGrowFactor;
    this.recordGrowFactor = recordGrowFactor;
    this.compression = compression;
    this.encryption = iEncryption;
    this.encryptionKey = iEncryptionKey;
    this.conflictStrategy = conflictStrategy;
    this.binaryVersion = binaryVersion;
  }

  /**
   * Returns the component id, which is never reused and identifies the collection's layout 30 page
   * files. The collection id ({@link #id}) is part of each record id and can be reused after a drop.
   * Null means a layout 29 entry without a component id.
   */
  public Integer getComponentId() {
    return componentId;
  }

  public long getStartOffset() {
    return startOffset;
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public String getLocation() {
    return location;
  }

  @Override
  public int getDataSegmentId() {
    return -1;
  }

  @Override
  public int getBinaryVersion() {
    return binaryVersion;
  }
}
