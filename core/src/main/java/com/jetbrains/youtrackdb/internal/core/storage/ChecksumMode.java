/*
 *
 *  *  Copyright YouTrackDB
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

package com.jetbrains.youtrackdb.internal.core.storage;

import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;

/**
 * Controls per-page checksums for the {@link WriteCache write cache}.
 */
public enum ChecksumMode {

  /**
   * The cache writes pages without a checksum.
   * It does not verify checksums when it loads pages.
   *
   * @deprecated Use {@link #StoreAndSwitchReadOnlyMode} instead.
   */
  @Deprecated
  Off,

  /**
   * The cache stores a checksum when it writes a page.
   * It does not verify checksums when it loads pages.
   *
   * @deprecated Use {@link #StoreAndSwitchReadOnlyMode} instead.
   */
  @Deprecated
  Store,

  /**
   * The cache stores a checksum when it writes a page.
   * On load, the cache compares checksums only if it reads from disk, the caller requests
   * verification, and the page has a stored checksum.
   * If a disk page fails verification and the cache cannot repair it, the cache logs the failure
   * without throwing an exception for it.
   * On such a failure during normal operation, the load returns the damaged page.
   *
   * @deprecated Use {@link #StoreAndSwitchReadOnlyMode} instead.
   */
  @Deprecated
  StoreAndVerify,

  /**
   * The cache stores a checksum when it writes a page.
   * On load, the cache compares checksums only if it reads from disk, the caller requests
   * verification, and the page has a stored checksum.
   * The cache throws an exception if a disk page fails verification and the cache cannot repair
   * it.
   *
   * @deprecated Use {@link #StoreAndSwitchReadOnlyMode} instead.
   */
  @Deprecated
  StoreAndThrow,

  /**
   * The cache stores a checksum when it writes a page.
   * On load, the cache compares checksums only if it reads from disk, the caller requests
   * verification, and the page has a stored checksum.
   *
   * <p>After an unclean shutdown, crash recovery attempts to replay logged changes when the
   * database next opens. The double-write log keeps temporary copies of pages. During crash
   * recovery, the cache can replace a page that fails verification with a valid copy from the
   * double-write log.
   *
   * <p>During normal operation, if a disk page fails verification on load, the cache logs the
   * failure and returns the damaged page. If the storage is open, it enters an error state. In
   * that state, an operation fails if it requests a storage component lock through the atomic
   * operations manager. Reads that make no such request can still succeed.
   *
   * <p>For an embedded database, close the YouTrackDB instance that owns it and open the database
   * again. For a server database, restart the server. Opening the database again does not
   * guarantee repair of the damaged page.
   */
  StoreAndSwitchReadOnlyMode
}
