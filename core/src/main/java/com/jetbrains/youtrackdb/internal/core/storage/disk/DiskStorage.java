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

package com.jetbrains.youtrackdb.internal.core.storage.disk;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.parser.SystemVariableResolver;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ShortSerializer;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBConstants;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SharedContext;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.engine.local.EngineLocalPaginated;
import com.jetbrains.youtrackdb.internal.core.exception.BackupInProgressException;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.InvalidStorageEncryptionKeyException;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.UnsupportedBackupException;
import com.jetbrains.youtrackdb.internal.core.gremlin.BackupForceCapability;
import com.jetbrains.youtrackdb.internal.core.gremlin.BackupTailReadCapability;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.RecoveryFilePermission;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTracker;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerBackup;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerFile;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerStartup;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.PageRetentionState;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.PeriodicFlushTask;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogGL;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogNoOP;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StartupMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.FeatureFormatIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.LineageFloorAdoption;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.ProcessPageSize;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageAdmissionException;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageBootstrapMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageLineageIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageStartupMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.operationsfreezer.FreezeKind;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.AbsoluteChange;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import net.jpountz.xxhash.StreamingXXHash64;
import net.jpountz.xxhash.XXHash64;
import net.jpountz.xxhash.XXHashFactory;
import org.apache.commons.io.file.PathUtils;
import org.apache.commons.io.output.ProxyOutputStream;
import org.apache.tinkerpop.gremlin.util.iterator.IteratorUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DiskStorage extends AbstractStorage {

  public static final XXHash64 XX_HASH_64 = XXHashFactory.fastestInstance().hash64();
  public static final long XX_HASH_SEED = 0xAEF5634;

  private static final Logger logger = LoggerFactory.getLogger(DiskStorage.class);
  private static final AtomicBoolean fsyncWarningLogged = new AtomicBoolean();
  private static final AtomicReference<Consumer<DiskStorage>> RESTORE_BARRIER_TEST_ACTION =
      new AtomicReference<>();
  private final AtomicReference<IOException> checkpointFloorFailureForTesting =
      new AtomicReference<>();

  private record OpenIndicationTestAction(Path storagePath, Consumer<DiskStorage> action) {
  }

  private static final AtomicReference<OpenIndicationTestAction> OPEN_INDICATION_TEST_ACTION =
      new AtomicReference<>();
  private final AtomicReference<IOException> indicationFailureForTesting = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeIndicationTestAction = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeFinalFloorTestAction = new AtomicReference<>();

  private static final int REQUIRED_FORCE_CAUSE_LIMIT = 64;

  private static final String BACKUP_LOCK = "backup.ibl";

  private static final String ALGORITHM_NAME = "AES";
  private static final String TRANSFORMATION = "AES/CTR/NoPadding";

  private static final ThreadLocal<Cipher> CIPHER =
      ThreadLocal.withInitial(DiskStorage::getCipherInstance);

  static final String IBU_EXTENSION = ".ibu";
  /// The v3 tail is a 74-byte block at the end of the unit. The v4 tail prefixes this block
  /// with an 8-byte metadata checksum and a 4-byte force-barrier flag. The shared block stores
  /// version 3, 4, 5, 6 or 7 at EOF-74. The metadata checksum covers the flag and the 66 shared bytes before
  /// the full hash. The full hash covers every preceding byte, including ZIP, padding, checksum
  /// and flag. Zero padding places the 86-byte v4 tail inside one aligned 512-byte file sector.
  /// V6 adds a presence marker and two MSB-first UUIDs between the barrier and shared suffix.
  /// Its 122-byte tail keeps the discriminator at EOF-74. Both hashes cover the continuity block.
  /// V7 adds a 4-byte page size in KB after continuity. Its tail is 126 bytes.
  /// The discriminator stays at EOF-74 and both hashes cover the page size.
  /// The shared block has the following format:
  ///
  /// 1. Version of the backup metadata format is stored as a short value.
  /// 2. Database UUID (generated during database creation) is stored as two long values with 16
  /// bytes.
  /// 3. Number of the backup unit in sequence (stored as an int value).
  /// 4. Start LSN - value of LSN (exclusive) from which delta changes in the backup are stored. It
  /// is stored as long + int values, stored as (-1, -1) for the first (full) backup.
  /// 5. End LSN - the value of the last change stored in the backup (inclusive).
  /// 6. Last transaction ID (idGen counter) at the time of backup. Stored as a long value.
  /// 7. Feature format version of the backed-up database. Stored as an int value. A feature format
  /// names the storage features of one database.
  /// 8. Storage layout version of the backed-up database. Stored as an int value. A storage layout
  /// version names the on-disk layout of one database.
  /// 9. Creation completion evidence of the backed-up database. Stored as an int value. The value
  /// [#CREATION_COMPLETED_EVIDENCE] states a finished creation, and every other value states
  /// absent evidence.
  /// 10. The hash code of the file's content. Stored as a long value. The XX_HASH algorithm is used
  /// for hash code calculation.
  private static final int IBU_METADATA_SIZE =
      Short.BYTES + 2 * Long.BYTES + Integer.BYTES + 2 * (Long.BYTES + Integer.BYTES)
          + Long.BYTES + 3 * Integer.BYTES + Long.BYTES;

  static final int IBU_V4_METADATA_SIZE = IBU_METADATA_SIZE + Long.BYTES + Integer.BYTES;
  static final int IBU_V6_METADATA_SIZE = 122;
  static final int IBU_V7_METADATA_SIZE = 126;
  static final int IBU_MAX_METADATA_SIZE = IBU_V7_METADATA_SIZE;
  static final int CONTINUITY_PRESENT = 0x434F4E54;
  static final int CONTINUITY_ABSENT = 0;
  static final int IBU_SECTOR_SIZE = 512;
  static final long METADATA_HASH_SEED = 0x4D45544144415441L;
  static final int BARRIER_PRESENT = 0x42415252;
  static final int BARRIER_ABSENT = 0;

  /** Only the exact marker claims that the payload force completed. */
  static boolean hasBackupBarrier(byte[] tail) {
    return (tail.length == IBU_V4_METADATA_SIZE || tail.length == IBU_V6_METADATA_SIZE
        || tail.length == IBU_V7_METADATA_SIZE)
        && IntegerSerializer.deserializeLiteral(tail, Long.BYTES) == BARRIER_PRESENT;
  }

  private static boolean metadataChecksumMatches(byte[] tail) {
    return (tail.length == IBU_V4_METADATA_SIZE || tail.length == IBU_V6_METADATA_SIZE
        || tail.length == IBU_V7_METADATA_SIZE)
        && LongSerializer.deserializeLiteral(tail, 0)
            == XX_HASH_64.hash(tail, Long.BYTES,
                tail.length - 2 * Long.BYTES, METADATA_HASH_SEED);
  }

  private static final int IBU_METADATA_VERSION_OFFSET = 0;

  private static final int IBU_METADATA_UUID_LOW_OFFSET = IBU_METADATA_VERSION_OFFSET + Short.BYTES;
  private static final int IBU_METADATA_UUID_HIGH_OFFSET =
      IBU_METADATA_UUID_LOW_OFFSET + Long.BYTES;

  private static final int IBU_METADATA_SEQUENCE_OFFSET =
      IBU_METADATA_UUID_HIGH_OFFSET + Long.BYTES;

  private static final int IBU_METADATA_FIRST_LSN_SEGMENT_OFFSET =
      IBU_METADATA_SEQUENCE_OFFSET + Integer.BYTES;
  private static final int IBU_METADATA_START_LSN_POSITION_OFFSET =
      IBU_METADATA_FIRST_LSN_SEGMENT_OFFSET + Long.BYTES;

  private static final int IBU_METADATA_LAST_LSN_SEGMENT_OFFSET =
      IBU_METADATA_START_LSN_POSITION_OFFSET + Integer.BYTES;
  private static final int IBU_METADATA_LAST_LSN_POSITION_OFFSET =
      IBU_METADATA_LAST_LSN_SEGMENT_OFFSET + Long.BYTES;
  private static final int IBU_METADATA_LAST_TX_ID_OFFSET =
      IBU_METADATA_LAST_LSN_POSITION_OFFSET + Integer.BYTES;
  private static final int IBU_METADATA_FEATURE_FORMAT_OFFSET =
      IBU_METADATA_LAST_TX_ID_OFFSET + Long.BYTES;
  private static final int IBU_METADATA_LAYOUT_VERSION_OFFSET =
      IBU_METADATA_FEATURE_FORMAT_OFFSET + Integer.BYTES;
  private static final int IBU_METADATA_CREATION_EVIDENCE_OFFSET =
      IBU_METADATA_LAYOUT_VERSION_OFFSET + Integer.BYTES;
  private static final int IBU_METADATA_HASH_CODE_OFFSET =
      IBU_METADATA_CREATION_EVIDENCE_OFFSET + Integer.BYTES;

  /**
   * The backup metadata format version of this build.
   *
   * <p>This build writes version 7 with page size and optional tracker continuity.
   * It reads versions 3, 4, 5, 6, and 7.
   * Versions 3 to 6 record no page size and count as 8 KB.
   * Versions 4 to 7 carry a metadata checksum.
   * Versions 1 and 2 are unsupported.
   */
  static final int CURRENT_BACKUP_FORMAT_VERSION = 7;
  static final int PREVIOUS_BACKUP_FORMAT_VERSION = 4;
  static final int SUPPORTED_OLD_BACKUP_FORMAT_VERSION = 3;
  // Legacy headers have shorter tails, with the database UUID immediately after the version.
  private static final int VERSION_2_BACKUP_TAIL_SIZE = 62;
  private static final int VERSION_1_BACKUP_TAIL_SIZE = 54;
  private static final int LEGACY_UUID_LOW_OFFSET = Short.BYTES;
  private static final int LEGACY_UUID_HIGH_OFFSET = LEGACY_UUID_LOW_OFFSET + Long.BYTES;

  private static boolean hasBackupMetadataChecksum(int version) {
    return version == 4 || version == 5 || version == 6 || version == 7;
  }

  private static boolean isSupportedBackupVersion(int version) {
    return version == 3 || version == 4 || version == 5 || version == 6 || version == 7;
  }

  /** Unknown versions keep only the shared suffix for refusal diagnostics. */
  private static int backupMetadataSize(int version) {
    return switch (version) {
      case 4, 5 -> IBU_V4_METADATA_SIZE;
      case 6 -> IBU_V6_METADATA_SIZE;
      case 7 -> IBU_V7_METADATA_SIZE;
      default -> IBU_METADATA_SIZE;
    };
  }

  /**
   * States that the creation of the backed-up database finished.
   *
   * <p>The writer stores this value only for a source database that carries the durable genesis
   * completion marker. The value is one fixed marker, so an absent or truncated field never passes
   * as accepted creation completion evidence.
   */
  static final int CREATION_COMPLETED_EVIDENCE = 0x47454E43;

  /** States that the backed-up database carries no creation completion evidence. */
  static final int CREATION_EVIDENCE_ABSENT = 0;

  private static final String CONF_ENTRY_NAME = "database.ocf";
  static final String BACKUP_DATEFORMAT = "yyyy-MM-dd-HH-mm-ss";
  private static final String CONF_UTF_8_ENTRY_NAME = "database_utf8.ocf";
  private static final int UUID_LENGTH = 36;

  private static final String ENCRYPTION_IV = "encryption.iv";

  protected static final long IV_SEED = 234120934;

  private static final String IV_EXT = ".iv";
  protected static final String IV_NAME = "data" + IV_EXT;

  private static final String[] ALL_FILE_EXTENSIONS =
      PageFileNames.LAYOUT_29_FALLBACK_EXTENSIONS.toArray(String[]::new);

  private final int deleteMaxRetries;
  private final int deleteWaitTime;

  private static final FeatureFormatIdentity FEATURE_FORMAT = new FeatureFormatIdentity(1);

  private final StorageStartupMetadata startupMetadata;
  @Nullable private StorageBootstrapMetadata bootstrapMetadata;
  @Nullable private StorageBootstrapMetadata.Snapshot bootstrapSnapshot;

  private final Path storagePath;
  private final ClosableLinkedContainer<Long, File> files;
  // Replaced under lifecycle exclusion. Checkpoint callers retain storage state exclusion.
  // Cold-open tests sample the real task before it is handed to the scheduler.
  @Nullable Consumer<PeriodicFlushTask> beforeFirstCacheSubmissionForTesting;

  private volatile ChangedPageTracker changedPageTracker;
  private final ReentrantLock orderedCheckpointLock = new ReentrantLock();

  /**
   * Backup completion bridge. The caller holds storage state exclusion across completion, samples
   * outside tracker save order, and preflights inside it. Sibling sampling places in AbstractStorage
   * are fuzzy checkpoint, full flush and WAL vacuum. Those paths synchronize data and can cut
   * WAL. Backup completion only publishes tracker coverage.
   */
  class DiskBackupCoverageSource implements ChangedPageTrackerBackup.CoverageSource {

    @Override
    public long sampleBoundary() throws IOException {
      final long anchor = writeAheadLog.activeSegment();
      atomicOperationsTable.compactTable();
      final long operation = atomicOperationsTable.getSegmentEarliestNotPersistedOperation();
      // WOWCache waits on its executor. An inherited cancellation must not abort that wait.
      boolean restoreInterrupt = Thread.interrupted();
      final Long cache;
      try {
        cache = writeCache.getMinimalNotFlushedSegment();
      } catch (IllegalStateException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
          if (cause instanceof InterruptedException) {
            restoreInterrupt = true;
            break;
          }
        }
        throw failure;
      } finally {
        if (restoreInterrupt) {
          Thread.currentThread().interrupt();
        }
      }
      long fixed = anchor;
      if (operation >= 0) {
        fixed = Math.min(fixed, operation);
      }
      if (cache != null) {
        fixed = Math.min(fixed, cache);
      }
      return fixed;
    }

    @Override
    public WriteAheadLog.CutPreflight preflightCut(long fixedBoundary) throws IOException {
      return writeAheadLog.preflightCut(fixedBoundary);
    }
  }

  private Future<?> fuzzyCheckpointTask;
  private Future<?> recordsGcTask;

  private final long walMaxSegSize;
  private final long doubleWriteLogMaxSegSize;

  protected volatile byte[] iv;

  public DiskStorage(
      final String name,
      final String filePath,
      final int id,
      final ReadCache readCache,
      final ClosableLinkedContainer<Long, File> files,
      final long walMaxSegSize,
      long doubleWriteLogMaxSegSize,
      YouTrackDBInternalEmbedded context) {
    super(name, filePath, id, context, false);

    this.walMaxSegSize = walMaxSegSize;
    this.files = files;
    this.doubleWriteLogMaxSegSize = doubleWriteLogMaxSegSize;
    this.readCache = readCache;

    final var sp =
        SystemVariableResolver.resolveSystemVariables(
            FileUtils.getPath(new java.io.File(url).getPath()));

    storagePath = Paths.get(sp).normalize().toAbsolutePath();

    deleteMaxRetries = GlobalConfiguration.FILE_DELETE_RETRY.getValueAsInteger();
    deleteWaitTime = GlobalConfiguration.FILE_DELETE_DELAY.getValueAsInteger();

    startupMetadata =
        new StorageStartupMetadata(
            storagePath.resolve("dirty.fl"), storagePath.resolve("dirty.flb"));
    final var openAction = OPEN_INDICATION_TEST_ACTION.get();
    // Another storage must not consume the observer while test classes open disks in parallel.
    if (openAction != null && storagePath.equals(openAction.storagePath())
        && OPEN_INDICATION_TEST_ACTION.compareAndSet(openAction, null)) {
      openAction.action().accept(this);
    }
  }

  /** Installs a one-shot observer for the disk storage at the specified path. */
  public static void setOpenIndicationActionForTesting(
      Path storagePath, Consumer<DiskStorage> action) {
    var scopedAction = new OpenIndicationTestAction(
        storagePath.toAbsolutePath().normalize(), action);
    if (!OPEN_INDICATION_TEST_ACTION.compareAndSet(null, scopedAction)) {
      throw new IllegalStateException("An open indication action is already installed");
    }
  }

  public static void clearOpenIndicationActionForTesting() {
    OPEN_INDICATION_TEST_ACTION.set(null);
  }

  @SuppressWarnings("CanBeFinal")
  @Override
  public void create(final ContextConfiguration contextConfiguration) {
    create(contextConfiguration, null);
  }

  /** Births a restore target from the admitted source without ordinary birth selection. */
  public void createForRestore(ContextConfiguration configuration, StorageFormat sourceFormat) {
    create(configuration, java.util.Objects.requireNonNull(sourceFormat, "sourceFormat"));
  }

  private void create(ContextConfiguration contextConfiguration, StorageFormat sourceFormat) {
    try {
      stateLock.writeLock().lock();
      try {
        var previousCache = getRecordCache();
        try {
          doCreate(contextConfiguration, sourceFormat);
        } catch (Throwable failure) {
          // A rejected create must not detach the cache of an existing opening.
          if (getRecordCache() != previousCache) {
            retireRecordCacheOnClose();
          }
          throw failure;
        }
      } finally {
        stateLock.writeLock().unlock();
      }
    } catch (final RuntimeException e) {
      throw logAndPrepareForRethrow(e);
    } catch (final Error e) {
      throw logAndPrepareForRethrow(e);
    } catch (final Throwable t) {
      throw logAndPrepareForRethrow(t);
    }

    var fsyncAfterCreate =
        contextConfiguration.getValueAsBoolean(
            GlobalConfiguration.STORAGE_MAKE_FULL_CHECKPOINT_AFTER_CREATE);
    if (fsyncAfterCreate) {
      synch();
    }

    final var additionalArgs = new Object[] {getURL(), YouTrackDBConstants.getVersion()};
    LogManager.instance()
        .info(this, "Storage '%s' is created under YouTrackDB distribution : %s", additionalArgs);
  }

  @Override
  protected void doCreate(ContextConfiguration contextConfiguration)
      throws IOException, java.lang.InterruptedException {
    doCreate(contextConfiguration, null);
  }

  @Override
  protected void doCreate(ContextConfiguration contextConfiguration, StorageFormat sourceFormat)
      throws IOException, java.lang.InterruptedException {
    final var storageFolder = storagePath;
    if (!Files.exists(storageFolder)) {
      Files.createDirectories(storageFolder);
    }

    // Failed-create cleanup must find this folder, not fall back to its parent. Validate before
    // the base implementation writes the birth record or the initialization vector.
    validateStorageConfiguration(contextConfiguration);
    super.doCreate(contextConfiguration, sourceFormat);
  }

  @Override
  protected void prepareStorageBirth() {
    try {
      var birth = bootstrapMetadata().createBirth(StorageIdentity.random(),
          StorageLineageIdentity.random(), getStorageFormat());
      bootstrapSnapshot = birth;
      updateStorageIdentity(birth.storageIdentity(), birth.lineageIdentity());
    } catch (IOException exception) {
      throw BaseException.wrapException(
          new StorageException(name, "Cannot publish the storage bootstrap birth"),
          exception,
          name);
    }
  }

  /**
   * Forces every genesis artifact of this disk image to durable media.
   *
   * <p>The barrier flushes dirty index histogram data first. An index histogram is index
   * statistics data that the index engine keeps in a separate file. The barrier then flushes every
   * index engine. The barrier then flushes the write-ahead log. The barrier then flushes the write
   * cache, which synchronizes every storage file.
   *
   * <p>The plain flush helper {@code flushAllData} is insufficient alone. That helper skips index
   * histogram data by contract. The barrier therefore uses the wider path.
   *
   * <p>The barrier fails closed. A storage in the internal error state and a failed flush both
   * reach the caller. The creation path therefore publishes no active lifecycle state over content
   * that never reached durable media.
   */
  @Override
  protected void barrierOverGenesisArtifacts() {
    barrierWithOwnStateLock();
  }

  @Override
  protected void activateStorageBirth() {
    // Creation admits no outside writer before activation. Read after the genesis barrier so
    // timestamps issued by that barrier travel with the available state in one authority record.
    activateBootstrapSnapshot(
        "Cannot activate the storage bootstrap birth", getIdGen().getLastId());
  }

  /**
   * Publishes the restore-in-progress lifecycle state of this fresh restore target.
   *
   * <p>The restore path calls this method directly after the creation of the storage files. The
   * creation published the birth-in-progress lifecycle state, and this method replaces that state
   * without any activation. A restore target therefore never appears as an empty active database.
   */
  @Override
  public void beginRestoreLifecycle() {
    try {
      var current = java.util.Objects.requireNonNull(bootstrapSnapshot, "bootstrapSnapshot");
      bootstrapSnapshot = bootstrapMetadata().beginRestoreFromBirth(current);
    } catch (IOException exception) {
      throw BaseException.wrapException(
          new StorageException(name, "Cannot publish the restore-in-progress lifecycle state"),
          exception,
          name);
    }
  }

  /**
   * Deletes one interrupted restore target inside one exclusive unit.
   *
   * <p>A destructive restart is the full deletion of an interrupted restore target and a fresh
   * restore. This method performs the deletion part of that restart. The acceptance check and the
   * deletion run under the authority lock of the target, so two concurrent restarts never destroy
   * a healthy restored database. Before deletion, the unit attempts the existing normal database
   * lock without waiting and holds an acquired lock through content deletion. The deletion removes
   * every content file first and removes the authority copies last.
   *
   * <p>An absent target directory carries no evidence of an interrupted restore, so this method
   * refuses an absent target directory.
   *
   * @param storagePath the directory of the restore target
   * @throws StorageAdmissionException when the target is no interrupted restore target
   */
  public static void deleteInterruptedRestoreTarget(Path storagePath) throws IOException {
    requireExistingRestoreTargetDirectory(storagePath);
    new StorageBootstrapMetadata(storagePath, FEATURE_FORMAT)
        .deleteInterruptedRestoreTarget(DiskStorage::deleteRestoreTargetContent);
  }

  /**
   * Reports whether this image already holds content that a creation must not overwrite.
   *
   * <p>The deletion of a destructive restart keeps the authority lock file of the target. A
   * directory whose only entry is that lock file therefore holds no storage content, and a
   * creation over that directory overwrites nothing. The existence probe of the manager still
   * reports such a directory as one database, so the birth residue stays visible to an operator.
   */
  @Override
  protected boolean existsBeforeCreation() {
    try {
      if (status == STATUS.CLOSED
          && StorageBootstrapMetadata.holdsOnlyTheAuthorityLockFile(storagePath)) {
        return false;
      }
    } catch (IOException listingFailure) {
      throw BaseException.wrapException(
          new StorageException(name, "Cannot list the files of the storage directory"),
          listingFailure,
          name);
    }
    return exists();
  }

  /**
   * Checks that one directory is a valid destructive restart target and changes no content.
   *
   * <p>The caller runs this check before the caller discards any in-memory state of the named
   * database. A refused restart therefore keeps every file and every live session of a healthy
   * database. The deletion repeats the same check inside its own exclusive unit.
   *
   * <p>The check requires positive evidence on disk. An absent target directory holds no such
   * evidence, so the check refuses an absent target directory. The caller therefore never discards
   * the in-memory state of a database that the named directory does not back. One example of such
   * a database is a memory database of the same name.
   *
   * @param storagePath the directory of the restore target
   * @throws StorageAdmissionException when the target is no interrupted restore target
   */
  public static void requireInterruptedRestoreTarget(Path storagePath) throws IOException {
    requireExistingRestoreTargetDirectory(storagePath);
    new StorageBootstrapMetadata(storagePath, FEATURE_FORMAT).requireInterruptedRestoreTarget();
  }

  /**
   * Refuses a restore target whose directory exists nowhere.
   *
   * <p>The destructive restart reads the evidence of an interrupted restore from the target
   * directory. An absent directory holds no bootstrap authority record, so the restart reports the
   * missing-record admission reason for an absent directory.
   *
   * @param storagePath the directory of the restore target
   * @throws StorageAdmissionException when the directory exists nowhere
   */
  private static void requireExistingRestoreTargetDirectory(Path storagePath) throws IOException {
    if (isRealDirectory(storagePath)) {
      return;
    }
    throw new StorageAdmissionException(
        StorageAdmissionException.Reason.AUTHORITY_MISSING,
        storagePath,
        "The destructive restore restart requires an existing target directory");
  }

  /**
   * Reports whether the given path is a real directory.
   *
   * <p>The check reads the attributes of the path itself and follows no symbolic link. A symbolic
   * link named like a database would otherwise redirect a deletion outside of the databases
   * directory.
   *
   * @return false when the path exists nowhere
   * @throws IOException when the path exists and is no real directory
   */
  private static boolean isRealDirectory(Path storagePath) throws IOException {
    final BasicFileAttributes attributes;
    try {
      attributes =
          Files.readAttributes(storagePath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (NoSuchFileException absentPath) {
      return false;
    }
    if (!attributes.isDirectory()) {
      throw new IOException(
          "The destructive restore restart accepts a real directory only, and the path "
              + storagePath
              + " is no real directory");
    }
    return true;
  }

  /** Removes every file of one storage directory that is no bootstrap authority artifact. */
  private static void deleteRestoreTargetContent(Path storageDirectory) throws IOException {
    try (var entries = Files.list(storageDirectory)) {
      for (var entry : entries.toList()) {
        if (StorageBootstrapMetadata.isBootstrapArtifactName(
            entry.getFileName().toString())) {
          // The authority copies and the authority lock file leave after every content file.
          continue;
        }
        if (Files.isDirectory(entry)) {
          PathUtils.deleteDirectory(entry);
        } else {
          Files.deleteIfExists(entry);
        }
      }
    }
  }

  /**
   * Runs the single admission decision of this storage image.
   *
   * <p>Storage open calls this method before write-ahead log initialization and before recovery. A
   * write-ahead log records a change before that change reaches its final file. A rejected image
   * therefore never reaches recovery.
   */
  @Override
  protected void readStorageIdentity() {
    try {
      var active = bootstrapMetadata().readActiveRequired(
          StorageBootstrapMetadata.Snapshot::checkPageSize);
      requireUsableOperationIdFloor(
          active.sequenceFloor().highestIssued(), "bootstrap authority admission");
      bootstrapSnapshot = active;
      selectStorageFormat(active.storageFormat());
      updateStorageIdentity(active.storageIdentity(), active.lineageIdentity());
    } catch (StorageAdmissionException rejection) {
      // Keep general admission advice unless page-size or layout details guide the operator.
      throw BaseException.wrapException(
          new StorageException(
              name,
              "Cannot open database '" + name + "'. "
                  + rejection.operatorMessage()),
          rejection,
          name);
    } catch (IOException exception) {
      throw BaseException.wrapException(
          new StorageException(name, "Cannot read the storage bootstrap authority"),
          exception,
          name);
    }
  }

  @Override
  protected long operationIdFloorOnOpen(final long startupLastTxId) {
    final var active = java.util.Objects.requireNonNull(bootstrapSnapshot, "bootstrapSnapshot");
    final var startupFloor = Math.max(0, startupLastTxId);
    final var effectiveFloor =
        Math.max(active.sequenceFloor().highestIssued(), startupFloor);
    return requireUsableOperationIdFloor(effectiveFloor, "disk storage open");
  }

  private StorageBootstrapMetadata bootstrapMetadata() throws IOException {
    if (bootstrapMetadata == null) {
      bootstrapMetadata = new StorageBootstrapMetadata(storagePath, FEATURE_FORMAT);
    }
    return bootstrapMetadata;
  }

  void activateBootstrapSnapshot(String errorMessage) {
    activateBootstrapSnapshot(errorMessage, null);
  }

  /** Installs a one-shot action used to prove restore-barrier timestamp ordering. */
  static void setRestoreBarrierActionForTesting(final Consumer<DiskStorage> action) {
    if (!RESTORE_BARRIER_TEST_ACTION.compareAndSet(null, action)) {
      throw new IllegalStateException("A restore barrier test action is already installed");
    }
  }

  @Override
  protected void beforeDurabilityBarrierSynchronizationForTesting() {
    final var snapshot = bootstrapSnapshot;
    if (snapshot == null
        || snapshot.state() != StorageBootstrapMetadata.State.RESTORE_IN_PROGRESS) {
      return;
    }
    final var action = RESTORE_BARRIER_TEST_ACTION.getAndSet(null);
    if (action != null) {
      action.accept(this);
    }
  }

  /** Publishes restore activation with the post-barrier generator high-water mark. */
  void activateRestoredBootstrapSnapshot() {
    activateBootstrapSnapshot(
        "Cannot activate the restored storage lineage", getIdGen().getLastId());
  }

  private void activateBootstrapSnapshot(
      final String errorMessage, @Nullable final Long highestIssued) {
    try {
      final var pending =
          java.util.Objects.requireNonNull(bootstrapSnapshot, "bootstrapSnapshot");
      final var active =
          highestIssued == null
              ? bootstrapMetadata().activate(pending)
              : bootstrapMetadata().activate(pending, highestIssued);
      bootstrapSnapshot = active;
      updateStorageIdentity(active.storageIdentity(), active.lineageIdentity());
    } catch (IOException exception) {
      throw BaseException.wrapException(new StorageException(name, errorMessage), exception, name);
    }
  }

  @Override
  public final boolean exists() {
    try {
      if (status == STATUS.OPEN || isInError() || status == STATUS.MIGRATION) {
        return true;
      }

      return exists(storagePath);
    } catch (final RuntimeException e) {
      throw logAndPrepareForRethrow(e);
    } catch (final Error e) {
      throw logAndPrepareForRethrow(e, false);
    } catch (final Throwable t) {
      throw logAndPrepareForRethrow(t, false);
    }
  }

  @Override
  public String getURL() {
    return EngineLocalPaginated.NAME + ":" + url;
  }

  public final Path getStoragePath() {
    return storagePath;
  }

  @Override
  public String getType() {
    return EngineLocalPaginated.NAME;
  }

  @Override
  protected LogSequenceNumber copyWALToBackup(
      final ZipOutputStream zipOutputStream, final long startSegment) throws IOException {

    java.io.File[] nonActiveSegments;

    LogSequenceNumber lastLSN;
    // A TRANSIENT self-quiesce (the incremental-backup WAL copy): bounded by the copy body, so
    // schema commits may park behind it exactly like data commits.
    final var freezeId =
        getAtomicOperationsManager().freezeWriteOperations(FreezeKind.TRANSIENT_QUIESCE, null);
    try {
      lastLSN = writeAheadLog.end();
      writeAheadLog.flush();
      writeAheadLog.appendNewSegment();
      nonActiveSegments = writeAheadLog.nonActiveSegments(startSegment);
    } finally {
      getAtomicOperationsManager().unfreezeWriteOperations(freezeId);
    }

    for (final var nonActiveSegment : nonActiveSegments) {
      try (final var fileInputStream = new FileInputStream(nonActiveSegment)) {
        try (final var bufferedInputStream =
            new BufferedInputStream(fileInputStream)) {
          final var entry = new ZipEntry(nonActiveSegment.getName());
          zipOutputStream.putNextEntry(entry);
          try {
            final var buffer = new byte[4096];

            int br;

            while ((br = bufferedInputStream.read(buffer)) >= 0) {
              zipOutputStream.write(buffer, 0, br);
            }
          } finally {
            zipOutputStream.closeEntry();
          }
        }
      }
    }

    return lastLSN;
  }

  @Override
  protected java.io.File createWalTempDirectory() {
    final var walDirectory =
        new java.io.File(storagePath.toFile(), "walIncrementalBackupRestoreDirectory");

    if (walDirectory.exists()) {
      FileUtils.deleteRecursively(walDirectory);
    }

    if (!walDirectory.mkdirs()) {
      throw new StorageException(name,
          "Can not create temporary directory to store files created during incremental backup");
    }

    return walDirectory;
  }

  private static void addFileToDirectory(final String name, final InputStream stream,
      final java.io.File directory)
      throws IOException {
    final var buffer = new byte[4096];

    var rb = -1;
    var bl = 0;

    final var walBackupFile = new java.io.File(directory, name);
    if (!walBackupFile.toPath().normalize().startsWith(directory.toPath().normalize())) {
      throw new IllegalStateException("Bad zip entry " + name);
    }

    try (final var outputStream = new FileOutputStream(walBackupFile)) {
      try (final var bufferedOutputStream =
          new BufferedOutputStream(outputStream)) {
        do {
          while (bl < buffer.length && (rb = stream.read(buffer, bl, buffer.length - bl)) > -1) {
            bl += rb;
          }

          bufferedOutputStream.write(buffer, 0, bl);
          bl = 0;

        } while (rb >= 0);
      }
    }
  }

  @Override
  protected WriteAheadLog createWalFromIBUFiles(
      final java.io.File directory,
      final ContextConfiguration contextConfiguration,
      final Locale locale,
      byte[] iv)
      throws IOException {
    final var aesKeyEncoded =
        contextConfiguration.getValueAsString(GlobalConfiguration.STORAGE_ENCRYPTION_KEY);
    final var aesKey =
        Optional.ofNullable(aesKeyEncoded)
            .map(keyEncoded -> Base64.getDecoder().decode(keyEncoded))
            .orElse(null);

    return new CASDiskWriteAheadLog(
        name,
        storagePath,
        directory.toPath(),
        contextConfiguration.getValueAsString(ContextConfiguration.WAL_BASE_NAME,
            ContextConfiguration.WAL_DEFAULT_NAME),
        contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_CACHE_SIZE),
        contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_BUFFER_SIZE),
        aesKey,
        iv,
        contextConfiguration.getValueAsLong(GlobalConfiguration.WAL_SEGMENTS_INTERVAL)
            * 60
            * 1_000_000_000L,
        contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_MAX_SEGMENT_SIZE)
            * 1024
            * 1024L,
        10,
        true,
        locale,
        GlobalConfiguration.WAL_MAX_SIZE.getValueAsLong() * 1024 * 1024,
        contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_COMMIT_TIMEOUT),
        contextConfiguration.getValueAsBoolean(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT),
        contextConfiguration.getValueAsBoolean(GlobalConfiguration.STORAGE_CALL_FSYNC),
        contextConfiguration.getValueAsBoolean(
            GlobalConfiguration.STORAGE_PRINT_WAL_PERFORMANCE_STATISTICS),
        contextConfiguration.getValueAsInteger(
            GlobalConfiguration.STORAGE_PRINT_WAL_PERFORMANCE_INTERVAL));
  }

  @Override
  protected StartupMetadata checkIfStorageDirty() throws IOException {
    // open also handles a missing main with a valid backup under the main-file lock.
    startupMetadata.open(YouTrackDBConstants.getRawVersion());
    startupShutdown = startupMetadata.isDirty()
        ? ChangedPageTrackerStartup.ShutdownState.UNCLEAN
        : ChangedPageTrackerStartup.ShutdownState.CLEAN;

    return new StartupMetadata(startupMetadata.getLastTxId());
  }

  @Override
  protected void initConfiguration(
      final ContextConfiguration contextConfiguration,
      AtomicOperation atomicOperation) {
    configuration = new CollectionBasedStorageConfiguration(this);
    ((CollectionBasedStorageConfiguration) configuration)
        .load(contextConfiguration, atomicOperation);
    refreshRecordedMaxIndexKeySize(atomicOperation);
  }

  @Override
  protected Map<String, Object> preCloseSteps() {
    final var params = super.preCloseSteps();

    if (fuzzyCheckpointTask != null) {
      fuzzyCheckpointTask.cancel(false);
    }
    if (recordsGcTask != null) {
      recordsGcTask.cancel(false);
    }

    return params;
  }

  @Override
  protected void preCreateSteps() throws IOException {
    removeStaleChangedPageFiles(storagePath);
    startupMetadata.create(YouTrackDBConstants.getRawVersion());
  }

  /** A newly created database image must not keep side-file authority from another image. */
  static void removeStaleChangedPageFiles(Path directory) throws IOException {
    try {
      ChangedPageTrackerFile.cleanupForCreation(directory);
    } catch (IOException | SecurityException failure) {
      LogManager.instance().error(DiskStorage.class,
          "Cannot durably clear stale changed-page tracker files in " + directory, failure);
      throw failure;
    }
  }

  @Override
  protected void postCloseSteps(
      final boolean onDelete, final boolean internalError, final long lastTxId) throws IOException {
    finishClose(onDelete, internalError, lastTxId, true, false);
  }

  @Override
  protected void postShutdownSteps(boolean internalError, long lastTxId, boolean clean)
      throws IOException {
    if (usesOrderedCheckpoint()) {
      finishClose(false, internalError, lastTxId, clean, true);
    } else {
      super.postShutdownSteps(internalError, lastTxId, clean);
    }
  }

  private void finishClose(boolean onDelete, boolean internalError, long lastTxId, boolean clean,
      boolean checkCurrentError) throws IOException {
    if (onDelete) {
      startupMetadata.delete();
    } else {
      if (!internalError) {
        final var beforeFinalFloor = beforeFinalFloorTestAction.getAndSet(null);
        if (beforeFinalFloor != null) {
          beforeFinalFloor.run();
        }
        startupMetadata.publishLastTxIdFloor(lastTxId);
        if (clean && (!checkCurrentError || !isInError())) {
          startupMetadata.clearDirty();
        }
      }
      startupMetadata.close();
    }
  }

  @Override
  protected void postDeleteSteps() {
    var databasePath =
        SystemVariableResolver.resolveSystemVariables(url);
    deleteFilesFromDisc(name, deleteMaxRetries, deleteWaitTime, databasePath);
  }

  public static void deleteFilesFromDisc(
      final String name, final int maxRetries, final int waitTime, final String databaseDirectory) {
    var dbDir = new java.io.File(databaseDirectory);
    var usingParentDirectory = false;
    if (!dbDir.exists() || !dbDir.isDirectory()) {
      dbDir = dbDir.getParentFile();
      usingParentDirectory = true;
    }

    // RETRIES
    for (var i = 0; i < maxRetries; ++i) {
      if (dbDir != null && dbDir.exists() && dbDir.isDirectory()) {
        var notDeletedFiles = 0;

        final var storageFiles = dbDir.listFiles();
        if (storageFiles == null) {
          continue;
        }

        // TRY TO DELETE ALL THE FILES
        for (final var f : storageFiles) {
          // Tracker cleanup uses exact names so unrelated .cpt and .tmp files stay untouched.
          if (ChangedPageTrackerFile.isTrackerFile(f.getName())) {
            if (!f.delete()) {
              notDeletedFiles++;
              LogManager.instance().warn(DiskStorage.class,
                  "Cannot delete changed-page tracker file " + f.getAbsolutePath());
            }
            continue;
          }
          // Canonical layout 30 files in the parent are not ours. Skip them before the
          // layout 29 extension rule, since both layouts use the same extensions.
          if (PageFileNames.parseLayout28DiskName(f.getName()).isPresent()) {
            if (usingParentDirectory) {
              continue;
            }
            if (!f.delete()) {
              notDeletedFiles++;
            }
            continue;
          }
          // DELETE ONLY THE SUPPORTED FILES
          for (final var ext : ALL_FILE_EXTENSIONS) {
            if (f.getPath().endsWith(ext)) {
              if (!f.delete()) {
                notDeletedFiles++;
              }
              break;
            }
          }
        }

        if (notDeletedFiles == 0) {
          // TRY TO DELETE ALSO THE DIRECTORY IF IT'S EMPTY
          if (!dbDir.delete()) {
            LogManager.instance()
                .error(
                    DiskStorage.class,
                    "Cannot delete storage directory with path "
                        + dbDir.getAbsolutePath()
                        + " because directory is not empty. Files: "
                        + Arrays.toString(dbDir.listFiles()),
                    null);
          }
          return;
        }
      } else {
        return;
      }
      LogManager.instance()
          .debug(
              DiskStorage.class,
              "Cannot delete database files because they are still locked by the YouTrackDB process:"
                  + " waiting %d ms and retrying %d/%d...",
              logger, waitTime,
              i,
              maxRetries);
    }

    throw new StorageException(name,
        "Cannot delete database '"
            + name
            + "' located in: "
            + dbDir
            + ". Database files seem locked");
  }

  /** Installs a one-shot failure before the checkpoint writes the startup metadata floor. */
  public void failNextCheckpointFloorSaveForTesting(IOException failure) {
    if (!checkpointFloorFailureForTesting.compareAndSet(null, failure)) {
      throw new IllegalStateException("A checkpoint floor failure is already installed");
    }
  }

  public void setBeforeFinalFloorActionForTesting(Runnable action) {
    if (!beforeFinalFloorTestAction.compareAndSet(null, action)) {
      throw new IllegalStateException("A final floor test action is already installed");
    }
  }

  public void clearFloorActionsForTesting() {
    checkpointFloorFailureForTesting.set(null);
    beforeFinalFloorTestAction.set(null);
  }

  @Override
  protected void saveCheckpointFloor(long lastIssued) throws IOException {
    final var failure = checkpointFloorFailureForTesting.getAndSet(null);
    if (failure != null) {
      throw failure;
    }
    startupMetadata.publishLastTxIdFloor(lastIssued);
  }

  /** Reads persisted startup metadata for tests without opening a second live-file handle. */
  public byte[] readStartupMetadataForTesting() throws IOException {
    return startupMetadata.readMainForTesting();
  }

  /** Injects one indication-write failure in this storage, before the metadata update. */
  public void failNextRecoveryIndicationForTesting(IOException failure) {
    if (!indicationFailureForTesting.compareAndSet(null, failure)) {
      throw new IllegalStateException("A recovery indication failure is already installed");
    }
  }

  /** Installs a one-shot action immediately before writing the recovery indication. */
  public void setBeforeRecoveryIndicationActionForTesting(Runnable action) {
    if (!beforeIndicationTestAction.compareAndSet(null, action)) {
      throw new IllegalStateException("A recovery indication action is already installed");
    }
  }

  @Override
  public void ensureRecoveryIndicationBeforeTimestamp() throws IOException {
    if (startupMetadata.isDurablyDirty()) {
      return;
    }
    final var action = beforeIndicationTestAction.getAndSet(null);
    if (action != null) {
      action.run();
    }
    final var failure = indicationFailureForTesting.getAndSet(null);
    if (failure != null) {
      throw failure;
    }
    // makeDirty rechecks the confirmed flag under its own lock, so concurrent writers
    // cannot both perform a synced update after the same clear.
    makeStorageDirty();
  }

  @Override
  protected void makeStorageDirty() throws IOException {
    startupMetadata.makeDirty(YouTrackDBConstants.getRawVersion());
  }

  @Override
  protected void clearStorageDirty() throws IOException {
    if (!isInError()) {
      startupMetadata.clearDirty();
    }
  }

  @Override
  protected boolean isDirty() {
    return startupMetadata.isDirty();
  }

  @Override
  protected String getOpenedAtVersion() {
    return startupMetadata.getOpenedAtVersion();
  }

  @Override
  protected void initIv() throws IOException {
    try (final var ivFile =
        new RandomAccessFile(storagePath.resolve(IV_NAME).toAbsolutePath().toFile(), "rw")) {
      final var iv = new byte[16];

      final var random = new SecureRandom();
      random.nextBytes(iv);

      final var hashFactory = XXHashFactory.fastestInstance();
      final var hash64 = hashFactory.hash64();

      final var hash = hash64.hash(iv, 0, iv.length, IV_SEED);
      ivFile.write(iv);
      ivFile.writeLong(hash);
      ivFile.getFD().sync();

      this.iv = iv;
    }
  }

  @Override
  protected void readIv() throws IOException {
    final var ivPath = storagePath.resolve(IV_NAME).toAbsolutePath();
    if (!Files.exists(ivPath)) {
      LogManager.instance().info(this, "IV file is absent, will create new one.");
      initIv();
      return;
    }

    try (final var ivFile = new RandomAccessFile(ivPath.toFile(), "r")) {
      final var iv = new byte[16];
      ivFile.readFully(iv);

      final var storedHash = ivFile.readLong();

      final var hashFactory = XXHashFactory.fastestInstance();
      final var hash64 = hashFactory.hash64();

      final var expectedHash = hash64.hash(iv, 0, iv.length, IV_SEED);
      if (storedHash != expectedHash) {
        throw new StorageException(name, "iv data are broken");
      }

      this.iv = iv;
    }
  }

  @Override
  protected byte[] getIv() {
    return iv;
  }

  @Override
  protected ChangedPageTracker.CheckpointResult checkpointChangedPages(long fixedBoundary)
      throws IOException {
    startupHistoryBarrier();
    return changedPageTracker.checkpoint(
        storagePath.resolve(ChangedPageTrackerFile.FILE_NAME), writeAheadLog, fixedBoundary);
  }

  @Override
  protected boolean usesOrderedCheckpoint() {
    return getStorageFormat().usesLogicalPageFiles();
  }

  @Override
  protected boolean closeCacheForShutdown(boolean writesFrozen) throws IOException {
    if (!usesOrderedCheckpoint() || readCache == null || hasRecordedForceFailure()) {
      return super.closeCacheForShutdown(writesFrozen);
    }
    var cache = (WOWCache) writeCache;
    return cache.closeForShutdown(() -> ((LockFreeReadCache) readCache).drainAllEntries(cache),
        writesFrozen && !isInError() ? () -> confirmWalForce("close") : null,
        this::recordCheckpointForceFailure, DiskStorage::forceWasInterrupted, this::isInError);
  }

  /**
   * For a live durable page file in layout 31, the write-ahead log (WAL) keeps all records from
   * the start of the atomic unit that allocates page 0. The startup dirty flag stays set while
   * the file needs this protection. The fuzzy checkpoint, WAL cleanup at the size limit, full
   * flush, and close require a data force followed by a storage directory force before they
   * remove the protected WAL or clear the flag. An earlier force of the same file data counts.
   * For example, an append that triggers double-write log cleanup can force the data before
   * the releasing step. The full flush covers synch, freeze, import, and the end of recovery or
   * restore.
   *
   * <p>Windows skips the directory force. The data force is the last force this rule requires
   * there. Durability of the file name on Windows is common practice and is not documented.
   * A force that {@code STORAGE_CALL_FSYNC} disables counts as complete. A step can rely on the
   * drop instead of forcing the file only after a WAL flush covers the end record of the atomic
   * unit that drops the file. A checkpoint that confirmed an earlier WAL position may still need
   * to force the dropped file. Not every dropped file needs a data force. The drop commit alone
   * does not let a step remove the protected WAL or clear the startup dirty flag.
   * Database creation clears the flag before its first unit commits. A separate record marks
   * the database as incomplete. Open refuses an incomplete database.
   */
  @Override
  protected void checkpointOrdered(long boundary, boolean full, boolean clean) throws IOException {
    orderedCheckpointLock.lock();
    try {
      rejectRecordedForceFailure();
      startupHistoryBarrier();
      var preflight = ChangedPageTracker.preflightForCheckpoint(writeAheadLog, boundary);
      var writeCleanMarker = clean && !isInError();
      if (preflight == null || (!preflight.removesSegments() && !(writeCleanMarker && isDirty()))) {
        return;
      }
      // Persist the recovery indication before a required force can fail. Marker write failures
      // leave the release retryable and must not enter a required-force failure handler.
      startupMetadata.makeDirtyForCheckpoint(YouTrackDBConstants::getRawVersion);

      var cache = (WOWCache) writeCache;
      var flushed = confirmWalForce("checkpoint");
      // The data pass follows the WAL confirmation. The full flush repeats the file pass of its
      // preparation here, because a write can complete between that pass and the fixed limit.
      try {
        cache.syncCheckpointDataFiles(!full, flushed, this::recordCheckpointForceFailure);
      } catch (WOWCache.CheckpointDataForceException failure) {
        throw new OrderedCheckpointForceException(failure);
      }
      changedPageTracker.checkpointOrdered(changedPageSideFile(), writeAheadLog, preflight,
          cache.callsFsync(), this::recordCheckpointForceFailure);
      if (writeCleanMarker) {
        clearStorageDirty();
      }
    } finally {
      orderedCheckpointLock.unlock();
    }
  }

  private LogSequenceNumber confirmWalForce(String phase) throws IOException {
    var end = writeAheadLog.end();
    try {
      writeAheadLog.flush();
    } catch (RuntimeException failure) {
      if (failure.getCause() instanceof java.lang.InterruptedException) {
        // The wait for the WAL writer was interrupted. No force is known to have failed.
        Thread.currentThread().interrupt();
        throw failure;
      }
      throw recordCheckpointForceFailure(failure);
    } catch (Error failure) {
      recordCheckpointForceFailure(failure);
      throw failure;
    }
    var flushed = writeAheadLog.getFlushedLsn();
    if (end == null || flushed == null || flushed.compareTo(end) < 0) {
      throw recordCheckpointForceFailure(
          new IOException("WAL flush did not reach " + phase + " end " + end + ": " + flushed));
    }
    return flushed;
  }

  private static boolean forceWasInterrupted(Throwable failure) {
    var cause = failure;
    // A cycle or a deeper chain is not evidence of interruption.
    for (var depth = 0; depth < REQUIRED_FORCE_CAUSE_LIMIT && cause != null; depth++) {
      if (cause instanceof java.lang.InterruptedException
          || cause instanceof ClosedByInterruptException) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  private OrderedCheckpointForceException recordCheckpointForceFailure(Throwable cause) {
    var failure = new OrderedCheckpointForceException(cause);
    if (!forceWasInterrupted(cause)) {
      recordRequiredForceFailure(failure);
    }
    return failure;
  }

  @Override
  protected void validateStorageConfiguration(ContextConfiguration contextConfiguration) {
    PageRetentionState.validateSynchronizationLimit(contextConfiguration.getValueAsInteger(
        GlobalConfiguration.STORAGE_DOUBLE_WRITE_LOG_SYNCHRONIZATION_LIMIT));
  }

  @Override
  protected void initWalAndDiskCache(final ContextConfiguration contextConfiguration)
      throws IOException, java.lang.InterruptedException {
    buildWalAndDiskCache(contextConfiguration, new ChangedPageTracker());
  }

  @Override
  protected void prepareOpenResources() {
    writeCache = null;
    writeAheadLog = null;
  }

  @Override
  protected void initWalAndDiskCacheOnOpen(final ContextConfiguration contextConfiguration)
      throws IOException, java.lang.InterruptedException {
    startupOwner = new StartupOwner();
    startupOwner.history = ChangedPageTrackerStartup.load(changedPageSideFile());
    buildWalAndDiskCache(contextConfiguration, startupOwner.history.tracker());
  }

  // Access is confined to physical-open state write exclusion. Resource cleanup outlives this owner.
  private StartupOwner startupOwner;
  private ChangedPageTrackerStartup.ShutdownState startupShutdown;

  private static final class StartupOwner {
    private ChangedPageTrackerStartup.PendingHistory history;
    private WOWCache cache;
    private boolean replay;
  }

  private Path changedPageSideFile() {
    return storagePath.resolve(ChangedPageTrackerFile.FILE_NAME);
  }

  @Override
  protected void verifyStartupHistory() throws IOException {
    var owner = startupOwner;
    if (owner != null) {
      ChangedPageTrackerStartup.verify(owner.history, writeAheadLog, startupShutdown,
          new ChangedPageTrackerStartup.FileIds() {
            @Override
            public int internalFileId(long externalId) {
              return owner.cache.internalFileId(externalId);
            }

            @Override
            public String currentName(int internalId) {
              if (owner.cache.usesLogicalPageFiles()) {
                return currentRecoveryFileName(internalId);
              }
              return owner.cache.fileNameById(owner.cache.externalFileId(internalId));
            }
          });
      startupHistoryBarrier();
    }
  }

  // Startup verification precedes hydration, so it cannot use logical registration as evidence.
  private String currentRecoveryFileName(int internalId) {
    try {
      var identity = PageFileIdentity.decode(internalId);
      return Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity)))
          ? PageFileNames.layout28(identity) : null;
    } catch (IllegalArgumentException invalidId) {
      return null;
    }
  }

  @Override
  protected void startupHistoryBarrier() throws IOException {
    var owner = startupOwner;
    if (owner != null && owner.history != null && !owner.history.tracker().isTrusted()) {
      ChangedPageTrackerStartup.durableDistrust(changedPageSideFile(), owner.history);
    }
  }

  @Override
  protected void beginStartupReplay() {
    if (startupOwner != null) {
      startupOwner.cache.beginStartupReplayPreservation();
      startupOwner.replay = true;
    }
  }

  @Override
  protected void endStartupReplay() {
    if (startupOwner != null && startupOwner.replay) {
      startupOwner.cache.endStartupReplayPreservation();
      startupOwner.replay = false;
    }
  }

  @Override
  protected void startupReplayFailed() {
    if (startupOwner != null && startupOwner.history != null) {
      ChangedPageTrackerStartup.replayFailed(startupOwner.history);
    }
  }

  @Override
  protected void finishStartupHistory() throws IOException {
    startupHistoryBarrier();
    startupOwner = null;
    startupShutdown = null;
  }

  @Override
  protected void abortStartupHistory(Throwable primary) {
    if (startupOwner == null) {
      startupShutdown = null;
      return;
    }
    try {
      try {
        endStartupReplay();
      } catch (Throwable secondary) {
        suppressOpenFailure(primary, secondary);
      }
      try {
        startupReplayFailed();
      } catch (Throwable secondary) {
        suppressOpenFailure(primary, secondary);
      }
      try {
        if (startupOwner != null && startupOwner.history != null) {
          // This independent barrier still runs if PendingHistory resolution itself failed.
          startupOwner.history.tracker().durableDistrust(changedPageSideFile());
        }
      } catch (Throwable secondary) {
        suppressOpenFailure(primary, secondary);
      }
    } finally {
      startupOwner = null;
      startupShutdown = null;
    }
  }

  private void buildWalAndDiskCache(final ContextConfiguration contextConfiguration,
      final ChangedPageTracker tracker) throws IOException, java.lang.InterruptedException {
    final var callFsync =
        contextConfiguration.getValueAsBoolean(GlobalConfiguration.STORAGE_CALL_FSYNC);
    warnIfFsyncDisabled(callFsync);

    final var aesKeyEncoded =
        contextConfiguration.getValueAsString(GlobalConfiguration.STORAGE_ENCRYPTION_KEY);
    final var aesKey =
        Optional.ofNullable(aesKeyEncoded)
            .map(keyEncoded -> Base64.getDecoder().decode(keyEncoded))
            .orElse(null);

    fuzzyCheckpointTask =
        YouTrackDBEnginesManager.instance().getFuzzyCheckpointExecutor().scheduleWithFixedDelay(
            new PeriodicFuzzyCheckpoint(this),
            contextConfiguration.getValueAsInteger(
                GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL),
            contextConfiguration.getValueAsInteger(
                GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL),
            TimeUnit.SECONDS);

    int gcInterval = Math.max(1, contextConfiguration.getValueAsInteger(
        GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL));
    recordsGcTask =
        YouTrackDBEnginesManager.instance().getFuzzyCheckpointExecutor().scheduleWithFixedDelay(
            new PeriodicRecordsGc(this),
            gcInterval,
            gcInterval,
            TimeUnit.SECONDS);

    final var configWalPath =
        contextConfiguration.getValueAsString(GlobalConfiguration.WAL_LOCATION);
    final Path walPath;
    if (configWalPath == null) {
      walPath = null;
    } else {
      walPath = Paths.get(configWalPath);
    }

    writeAheadLog =
        new CASDiskWriteAheadLog(
            name,
            storagePath,
            walPath,
            contextConfiguration.getValueAsString(ContextConfiguration.WAL_BASE_NAME,
                ContextConfiguration.WAL_DEFAULT_NAME),
            contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_CACHE_SIZE),
            contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_BUFFER_SIZE),
            aesKey,
            iv,
            contextConfiguration.getValueAsLong(GlobalConfiguration.WAL_SEGMENTS_INTERVAL)
                * 60
                * 1_000_000_000L,
            walMaxSegSize,
            10,
            true,
            Locale.getDefault(),
            contextConfiguration.getValueAsLong(GlobalConfiguration.WAL_MAX_SIZE) * 1024 * 1024,
            contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_COMMIT_TIMEOUT),
            contextConfiguration.getValueAsBoolean(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT),
            callFsync,
            contextConfiguration.getValueAsBoolean(
                GlobalConfiguration.STORAGE_PRINT_WAL_PERFORMANCE_STATISTICS),
            contextConfiguration.getValueAsInteger(
                GlobalConfiguration.STORAGE_PRINT_WAL_PERFORMANCE_INTERVAL));
    writeAheadLog.addCheckpointListener(this);

    final var pageSize =
        ProcessPageSize.bytes();
    final var diskCacheSize =
        contextConfiguration.getValueAsLong(GlobalConfiguration.DISK_CACHE_SIZE) * 1024 * 1024;
    final var writeCacheSize =
        (long) (contextConfiguration.getValueAsInteger(GlobalConfiguration.DISK_WRITE_CACHE_PART)
            / 100.0
            * diskCacheSize);
    final DoubleWriteLog doubleWriteLog;
    if (contextConfiguration.getValueAsBoolean(
        GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG)) {
      doubleWriteLog = new DoubleWriteLogGL(doubleWriteLogMaxSegSize, callFsync);
    } else {
      doubleWriteLog = new DoubleWriteLogNoOP();
    }

    // Lifecycle exclusion keeps the storage coordinator and cache on the same selected tracker.
    // Existing-disk open selects loaded history. Creation is fresh and memory has no tracker.
    changedPageTracker = tracker;
    final var wowCache =
        new WOWCache(
            pageSize,
            contextConfiguration.getValueAsBoolean(GlobalConfiguration.FILE_LOG_DELETION),
            ByteBufferPool.instance(null),
            writeAheadLog,
            doubleWriteLog,
            contextConfiguration.getValueAsInteger(
                GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL),
            contextConfiguration.getValueAsInteger(GlobalConfiguration.WAL_SHUTDOWN_TIMEOUT),
            writeCacheSize,
            storagePath,
            getName(),
            files,
            getId(),
            contextConfiguration.getValueAsString(ContextConfiguration.DOUBLE_WRITE_LOG_NAME,
                ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME),
            contextConfiguration.getValueAsEnum(
                GlobalConfiguration.STORAGE_CHECKSUM_MODE, ChecksumMode.class),
            iv,
            aesKey,
            callFsync,
            context.getIoExecutor(),
            tracker,
            contextConfiguration.getValueAsInteger(
                GlobalConfiguration.STORAGE_DOUBLE_WRITE_LOG_SYNCHRONIZATION_LIMIT),
            getStorageFormat(),
            this::hasRecordedForceFailure,
            beforeFirstCacheSubmissionForTesting);

    // Failure cleanup must see the constructed cache even when registry loading fails.
    writeCache = wowCache;
    if (startupOwner != null) {
      startupOwner.cache = wowCache;
    }
    wowCache.loadRegisteredFiles();
    wowCache.addBackgroundExceptionListener(this);
    wowCache.addPageIsBrokenListener(this);
  }

  static boolean warnIfFsyncDisabled(final boolean callFsync) {
    if (callFsync || !fsyncWarningLogged.compareAndSet(false, true)) {
      return false;
    }

    logger.warn(
        "Storage durability barriers are disabled by youtrackdb.storage.callFsync. "
            + "A power loss can lose data. Use this mode only for tests.");
    return true;
  }

  public static boolean exists(final Path path) {
    try {
      final var exists = new boolean[1];
      if (Files.exists(path.normalize().toAbsolutePath())) {
        try (final var stream = Files.newDirectoryStream(path)) {
          stream.forEach(
              (p) -> {
                final var fileName = p.getFileName().toString();
                // A bootstrap authority artifact also proves an existing storage image. That
                // artifact set covers the authority copies, the authority lock file, and the
                // unfinished record candidate. An interrupted storage birth therefore stays
                // visible instead of reporting a missing storage.
                if (fileName.equals("database.ocf")
                    || (fileName.startsWith("config") && fileName.endsWith(".bd"))
                    || fileName.startsWith("dirty.fl")
                    || fileName.startsWith("dirty.flb")
                    || StorageBootstrapMetadata.isBootstrapArtifactName(fileName)
                    || PageFileNames.parseLayout28DiskName(fileName).isPresent()) {
                  exists[0] = true;
                }
              });
        }
        return exists[0];
      }

      return false;
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(null, "Error during fetching list of files"), e, (String) null);
    }
  }

  @Override
  public String fullBackup(Path backupDirectory) {
    return fullBackup(new IBULocalFileNamesSupplier(backupDirectory, name, uuid.toString()),
        new IBULocalFileOutputStreamSupplier(backupDirectory, name),
        new IBULocalFileRemover(backupDirectory, name));
  }

  @Override
  public String fullBackup(Supplier<Iterator<String>> ibuFilesSupplier,
      Function<String, OutputStream> ibuOutputStreamSupplier, Consumer<String> ibuFileRemover) {
    var dbUuidString = uuid.toString();
    var ibuFilesIterator = IteratorUtils.filter(ibuFilesSupplier.get(),
        fileName -> fileName.startsWith(dbUuidString) && fileName.endsWith(IBU_EXTENSION));
    var ibuFiles = IteratorUtils.list(ibuFilesIterator);

    for (var ibuFile : ibuFiles) {
      ibuFileRemover.accept(ibuFile);
    }

    return backup(org.apache.commons.collections4.IteratorUtils::emptyIterator,
        ibuFileName -> {
          throw new UnsupportedOperationException("File " + ibuFileName + " does not exist.");
        }, ibuOutputStreamSupplier,
        ibuFileName -> {
          throw new UnsupportedOperationException("File " + ibuFileName + " does not exist.");
        });
  }

  @Override
  public String backup(final Path backupDirectory) {
    checkBackupIsNotPerformedInStorageDir(backupDirectory);
    try {
      if (!Files.exists(backupDirectory)) {
        Files.createDirectories(backupDirectory);
      }
    } catch (IOException e) {
      throw BaseException.wrapException(new DatabaseException(name,
          "Can not create directories are needed to perform database backup."), e, name);
    }

    var dbUUIDString = uuid.toString();
    final var fileLockPath = backupDirectory.resolve(dbUUIDString + "-" + BACKUP_LOCK);
    try (final var lockChannel = FileChannel.open(fileLockPath, StandardOpenOption.CREATE,
        StandardOpenOption.WRITE, StandardOpenOption.READ)) {
      try (var ignored = lockChannel.lock()) {
        var currentTimeMillis = System.currentTimeMillis();

        var timeStampBuffer = ByteBuffer.allocate(Long.BYTES);
        if (lockChannel.size() == Long.BYTES) {
          IOUtils.readByteBuffer(timeStampBuffer, lockChannel);
          timeStampBuffer.rewind();

          var lastBackupMillis = timeStampBuffer.getLong();
          var minimalBackupTime = TimeUnit.MILLISECONDS.convert(
              configuration.getContextConfiguration()
                  .getValueAsInteger(GlobalConfiguration.STORAGE_BACKUP_MINIMUM_TIMEOUT_INTERVAL),
              TimeUnit.SECONDS);
          if (currentTimeMillis - lastBackupMillis < minimalBackupTime) {
            Thread.sleep(minimalBackupTime);
          }
        } else if (lockChannel.size() > 0) {
          lockChannel.truncate(0);
          lockChannel.force(true);

          var minimalBackupTime = TimeUnit.SECONDS.convert(configuration.getContextConfiguration()
              .getValueAsInteger(GlobalConfiguration.STORAGE_BACKUP_MINIMUM_TIMEOUT_INTERVAL),
              TimeUnit.MILLISECONDS);
          Thread.sleep(minimalBackupTime);
        }

        var newIbuFileName = backup(
            new IBULocalFileNamesSupplier(backupDirectory, name, dbUUIDString),
            new IBULocalFileInputStreamSupplier(backupDirectory, name),
            new IBULocalFileOutputStreamSupplier(backupDirectory, name),
            new IBULocalFileRemover(backupDirectory, name));

        timeStampBuffer.rewind();
        timeStampBuffer.putLong(System.currentTimeMillis());
        IOUtils.writeByteBuffer(timeStampBuffer, lockChannel, 0);
        lockChannel.force(true);

        return newIbuFileName;
      } catch (OverlappingFileLockException ofle) {
        LogManager.instance().error(this, "Can not lock file '%s'."
            + " File likely already locked by another process that performs database backup.",
            ofle, fileLockPath, ofle);
        throw ofle;
      } catch (InterruptedException e) {
        throw BaseException.wrapException(new DatabaseException(name, "Backup was interrupted"), e,
            name);
      }
    } catch (IOException e) {
      throw BaseException.wrapException(
          new DatabaseException(name, "Error during creation of database backup."), e,
          name);
    }
  }

  @Override
  public String backup(Supplier<Iterator<String>> ibuFilesSupplier,
      Function<String, InputStream> ibuInputStreamSupplier,
      Function<String, OutputStream> ibuOutputStreamSupplier,
      Consumer<String> ibuFileRemover) {
    checkOpennessAndMigration();

    String ibuNextFile;
    stateLock.readLock().lock();
    try {
      checkOpennessAndMigration();

      var owner = new BackupRequestOwner(changedPageTracker);
      if (backupLock.tryLock()) {
        try {
          var uuid = getUuid();
          var uuidString = uuid.toString();

          var existingFiles =
              IteratorUtils.list(IteratorUtils.filter(ibuFilesSupplier.get(),
                  fileName -> fileName.startsWith(uuidString)));

          existingFiles.sort(new IBUFileNamesComparator());

          // The inspection of the existing chain changes no existing backup file. The removal of
          // recognized incomplete output follows the complete inspection.
          var extension = inspectChainForExtension(existingFiles, ibuInputStreamSupplier, uuid);
          for (var removableFile : extension.removableFiles()) {
            LogManager.instance()
                .error(this, "Backup unit file %s is broken and will be removed.", null,
                    removableFile);
            ibuFileRemover.accept(removableFile);
          }
          var backupMetadata = extension.chainHead();

          int nextFileIndex;
          LogSequenceNumber fromLsn = null;

          if (backupMetadata == null) {
            nextFileIndex = 0;
          } else {
            nextFileIndex = backupMetadata.sequenceNumber + 1;
            fromLsn = backupMetadata.endLsn;
          }

          ibuNextFile = createIbuFileName(nextFileIndex, uuidString);
          LogManager.instance()
              .info(this, "Backup unit file %s will be created.", ibuNextFile);
          // The semantic identity comes from this open source database, and the read precedes
          // the content copy. The new unit therefore carries the identity of its own database.
          var semanticIdentity = currentBackupSemanticIdentity();
          var fileStream = ibuOutputStreamSupplier.apply(ibuNextFile);
          try {
            var xxHashStream = new XXHashOutputStream(fileStream);
            var lastLsn = storeBackupDataToStream(xxHashStream, fromLsn, owner,
                backupMetadata == null ? null : backupMetadata.continuity(),
                fileStream instanceof BackupForceCapability);
            writeBackupPadding(xxHashStream);
            xxHashStream.flush();
            var barrierPresent = false;
            if (fileStream instanceof BackupForceCapability forceCapability) {
              forceCapability.forceBackupData();
              barrierPresent = true;
            } else {
              LogManager.instance().info(this,
                  "Backup output stream for %s has no force capability. The barrier flag is absent.",
                  ibuNextFile);
            }
            writeBackupMetadata(xxHashStream, uuid, nextFileIndex, fromLsn, lastLsn,
                getIdGen().getLastId(), semanticIdentity, barrierPresent, pairFor(owner.context));
            // A custom supplier may publish writes only when flushed, rather than on close.
            xxHashStream.flush();
            // The barrier flag covers only the payload. Force the complete unit after its tail
            // is flushed. Successful close is still required before reporting backup success.
            if (fileStream instanceof BackupForceCapability forceCapability) {
              forceCapability.forceBackupData();
            }
          } catch (IOException | RuntimeException | Error failure) {
            // A caller-supplied stream can reuse its primary failure from close. Suppress only
            // distinct failures so cleanup cannot replace the primary with self-suppression.
            if (fileStream != null) {
              try {
                fileStream.close();
              } catch (IOException | RuntimeException | Error closeFailure) {
                if (failure != closeFailure) {
                  failure.addSuppressed(closeFailure);
                }
              }
            }
            throw failure;
          }
          if (fileStream != null) {
            fileStream.close();
          }

          // Explicit close succeeded, as did both forces when the output supports them.
          // The owner abandons non-capable output through the Context capability check.
          // Keep state and backup exclusion through completion publication or merge-back.
          owner.finish(changedPageSideFile(),
              new ChangedPageTrackerBackup.CompletionFacts(!owner.selectedRead, true),
              new DiskBackupCoverageSource(), message -> LogManager.instance().warn(this, message));
          LogManager.instance()
              .info(this,
                  "Backup of database '%s' is completed. Backup unit file %s was created.",
                  name, ibuNextFile);
        } catch (IOException | RuntimeException | Error primary) {
          owner.abort(primary);
          throw primary;
        } finally {
          backupLock.unlock();
        }
      } else {
        throw new BackupInProgressException(name,
            "You are trying to start incremental backup but it is in progress now, please wait till it will be finished");
      }
    } catch (final IOException ioe) {
      throw BaseException.wrapException(
          new DatabaseException(name, "Error during creation of database backup."), ioe, name);
    } finally {
      stateLock.readLock().unlock();
    }

    return ibuNextFile;
  }

  /**
   * Inspects every unit of one existing backup chain without any change of that chain.
   *
   * <p>The inspection walks from the newest unit to the oldest unit. The first supported unit
   * becomes the head of the extended chain. A unit above that head that this build recognizes as
   * its own incomplete output joins the removable set. The walk then continues below the head,
   * because one unsupported older unit refuses the extension of the whole chain.
   *
   * <p>With a tail read capability, a v4 to v7 head candidate with a valid metadata checksum
   * and a present barrier needs only header admission. A v3 head candidate needs full inspection.
   * A v4 to v7 candidate without a barrier also needs full inspection.
   * A candidate with a failed metadata checksum needs full inspection. Units below
   * the head use header admission from the tail, except when a failed checksum needs full
   * inspection. Without the capability, head candidates receive full inspection and older
   * units receive {@link #inspectBackupUnitHeader} through a complete read.
   *
   * <p>An unreadable or unclassifiable unit refuses the extension. Such a unit can hold an old
   * backup of real value, so this build never removes it. An operator resolves that unit and then
   * repeats the backup. A refusal reaches the caller before any removal, so a refused chain keeps
   * every file.
   *
   * @param existingFiles every existing unit of this database, ordered from oldest to newest
   * @param ibuInputStreamSupplier opens one existing unit for reading
   * @param uuid the database identifier (UUID) of this database
   * @throws UnsupportedBackupException when one inspected unit refuses the extension
   */
  private ChainExtension inspectChainForExtension(List<String> existingFiles,
      Function<String, InputStream> ibuInputStreamSupplier, UUID uuid) throws IOException {
    var remainingFiles = new ArrayList<>(existingFiles);
    var removableFiles = new ArrayList<String>();
    BackupMetadata chainHead = null;
    var tailReader = ibuInputStreamSupplier instanceof BackupTailReadCapability reader
        ? reader : null;
    if (tailReader == null && !remainingFiles.isEmpty()) {
      LogManager.instance().info(this,
          "Backup input supplier %s has no tail read capability. Reading complete units.",
          ibuInputStreamSupplier.getClass().getName());
    }

    while (!remainingFiles.isEmpty()) {
      var ibuLastFile = remainingFiles.removeLast();
      var headFound = chainHead != null;
      BackupUnitInspection inspection;
      if (tailReader == null) {
        try (var ibuStream = ibuInputStreamSupplier.apply(ibuLastFile)) {
          inspection = headFound
              ? inspectBackupUnitHeader(ibuLastFile, getName(), uuid, ibuStream, getStorageFormat())
              : inspectBackupUnit(ibuLastFile, getName(), uuid, ibuStream, null,
                  header -> signalHeadInspectionFallback(ibuLastFile, header), getStorageFormat());
        }
      } else {
        // Read the tail before opening any stream. A failed tail read propagates before removal.
        var tail = tailReader.readBackupTail(ibuLastFile, IBU_MAX_METADATA_SIZE);
        var needsFullInspection = tail.length < IBU_METADATA_SIZE || isZeroTail(tail);
        if (needsFullInspection) {
          LogManager.instance().warn(this,
              "Backup unit %s has a missing or empty tail. Inspecting the complete unit.",
              ibuLastFile);
        }
        if (!needsFullInspection) {
          var version = ShortSerializer.deserializeLiteral(tail, tail.length - IBU_METADATA_SIZE);
          var size = backupMetadataSize(version);
          if (tail.length < size) {
            needsFullInspection = true;
          } else if (hasBackupMetadataChecksum(version)) {
            tail = Arrays.copyOfRange(tail, tail.length - size, tail.length);
            if (!metadataChecksumMatches(tail)) {
              needsFullInspection = true;
            } else if (!headFound && !hasBackupBarrier(tail)) {
              signalHeadInspectionFallback(ibuLastFile, tail);
              needsFullInspection = true;
            }
          } else if (version == SUPPORTED_OLD_BACKUP_FORMAT_VERSION && !headFound) {
            signalHeadInspectionFallback(ibuLastFile, tail);
            needsFullInspection = true;
          }
        }
        if (needsFullInspection) {
          try (var ibuStream = ibuInputStreamSupplier.apply(ibuLastFile)) {
            inspection = inspectBackupUnit(ibuLastFile, getName(), uuid, ibuStream, null,
                null, getStorageFormat());
          }
        } else {
          inspection =
              inspectBackupUnitTail(ibuLastFile, getName(), uuid, tail, getStorageFormat());
        }
      }

      switch (inspection.classification()) {
        case SUPPORTED -> {
          if (!headFound) {
            chainHead = inspection.metadata();
          }
        }
        case RECOGNIZED_INCOMPLETE -> {
          if (headFound) {
            // A unit below the head is never removable, even when a failed metadata checksum
            // triggered a full inspection that found an incomplete unit.
            throw refusedChainExtension(ibuLastFile, inspection.detail());
          }
          removableFiles.add(ibuLastFile);
        }
        case UNCLASSIFIABLE -> throw refusedChainExtension(ibuLastFile, inspection.detail());
      }
    }

    return new ChainExtension(chainHead, removableFiles);
  }

  private void signalHeadInspectionFallback(String unit, @Nullable byte[] header) {
    if (header == null) {
      return;
    }
    var version = ShortSerializer.deserializeLiteral(header, header.length - IBU_METADATA_SIZE);
    if (version == SUPPORTED_OLD_BACKUP_FORMAT_VERSION) {
      LogManager.instance().info(this,
          "Backup unit %s is a version 3 head candidate. Inspecting the complete unit because"
              + " version 3 has no metadata checksum or force barrier.",
          unit);
    } else if (hasBackupMetadataChecksum(version)
        && metadataChecksumMatches(header) && !hasBackupBarrier(header)) {
      LogManager.instance().info(this,
          "Backup unit %s has no force barrier. Inspecting the complete head candidate.", unit);
    }
  }

  private static boolean isZeroTail(byte[] tail) {
    for (var value : tail) {
      if (value != 0) {
        return false;
      }
    }
    return true;
  }

  /** Builds the refusal of one chain extension. The refusal changes no backup unit file. */
  private UnsupportedBackupException refusedChainExtension(String ibuFileName, String detail) {
    return new UnsupportedBackupException(name,
        "The incremental backup of database '" + name + "' refuses to extend the chain,"
            + " because the backup unit file " + ibuFileName
            + " carries no supported backup header. " + detail
            + " This backup keeps every existing backup unit file. Resolve that file, or"
            + " create a full backup in a new empty location.");
  }

  /**
   * Reads the semantic identity of this open source database for one new backup unit.
   *
   * <p>The feature format comes from this build, and the storage open of this database accepted
   * that same feature format. The storage layout comes from the selected source descriptor.
   *
   * <p>The creation completion evidence comes from the durable genesis completion marker of this
   * database. A database without that marker therefore produces a backup unit without accepted
   * creation completion evidence. Every later restore of that unit refuses the unit.
   */
  private BackupSemanticIdentity currentBackupSemanticIdentity() {
    var genesisCompleted =
        Boolean.parseBoolean(configuration.getProperty(SharedContext.GENESIS_COMPLETED_PROPERTY));
    return new BackupSemanticIdentity(
        FEATURE_FORMAT.version(),
        getStorageFormat().layoutVersion(),
        genesisCompleted ? CREATION_COMPLETED_EVIDENCE : CREATION_EVIDENCE_ABSENT);
  }

  /** Returns the completed semantic identity for one supported source layout. */
  static BackupSemanticIdentity supportedBackupSemanticIdentity(StorageFormat format) {
    return new BackupSemanticIdentity(
        FEATURE_FORMAT.version(),
        format.layoutVersion(),
        CREATION_COMPLETED_EVIDENCE);
  }

  /** Returns the minimum zero padding that places the complete tail in one aligned sector. */
  static int backupPadding(long payloadLength) {
    if (IBU_V7_METADATA_SIZE > IBU_SECTOR_SIZE) {
      throw new IllegalStateException("Backup tail exceeds one sector");
    }
    var sectorOffset = (int) (payloadLength % IBU_SECTOR_SIZE);
    return sectorOffset + IBU_V7_METADATA_SIZE <= IBU_SECTOR_SIZE
        ? 0 : IBU_SECTOR_SIZE - sectorOffset;
  }

  /** Zero padding puts the complete tail in one sector counted from the start of the unit. */
  private static void writeBackupPadding(XXHashOutputStream stream) throws IOException {
    stream.write(new byte[backupPadding(stream.byteCount)]);
  }

  private static void writeBackupMetadata(XXHashOutputStream xxHashStream, UUID uuid,
      int nextFileIndex, LogSequenceNumber fromLsn, LogSequenceNumber lastLsn,
      long lastTxId, BackupSemanticIdentity semanticIdentity, boolean barrierPresent,
      @Nullable BackupContinuity continuity) throws IOException {
    var tailBytes = new ByteArrayOutputStream(IBU_V7_METADATA_SIZE);
    var dataOutputStream = new DataOutputStream(tailBytes);
    dataOutputStream.writeLong(0); // Filled after the fields covered by the metadata checksum.
    dataOutputStream.writeInt(barrierPresent ? BARRIER_PRESENT : BARRIER_ABSENT);
    // Present continuity is tracker-first and MSB-first. Absent slots are canonical zeros.
    dataOutputStream.writeInt(continuity == null ? CONTINUITY_ABSENT : CONTINUITY_PRESENT);
    dataOutputStream
        .writeLong(continuity == null ? 0 : continuity.trackerId().getMostSignificantBits());
    dataOutputStream
        .writeLong(continuity == null ? 0 : continuity.trackerId().getLeastSignificantBits());
    dataOutputStream
        .writeLong(continuity == null ? 0 : continuity.generationId().getMostSignificantBits());
    dataOutputStream
        .writeLong(continuity == null ? 0 : continuity.generationId().getLeastSignificantBits());
    dataOutputStream.writeInt(ProcessPageSize.kibibytes());
    dataOutputStream.writeShort(CURRENT_BACKUP_FORMAT_VERSION);

    dataOutputStream.writeLong(uuid.getLeastSignificantBits());
    dataOutputStream.writeLong(uuid.getMostSignificantBits());

    dataOutputStream.writeInt(nextFileIndex);
    if (fromLsn == null) {
      dataOutputStream.writeLong(-1);
      dataOutputStream.writeInt(-1);
    } else {
      dataOutputStream.writeLong(fromLsn.getSegment());
      dataOutputStream.writeInt(fromLsn.getPosition());
    }
    dataOutputStream.writeLong(lastLsn.getSegment());
    dataOutputStream.writeInt(lastLsn.getPosition());

    dataOutputStream.writeLong(lastTxId);

    dataOutputStream.writeInt(semanticIdentity.featureFormatVersion());
    dataOutputStream.writeInt(semanticIdentity.storageLayoutVersion());
    dataOutputStream.writeInt(semanticIdentity.creationEvidence());

    dataOutputStream.flush();
    var tail = tailBytes.toByteArray();
    var metadataChecksum = XX_HASH_64.hash(tail, Long.BYTES,
        IBU_V7_METADATA_SIZE - 2 * Long.BYTES, METADATA_HASH_SEED);
    ByteBuffer.wrap(tail).putLong(metadataChecksum);
    xxHashStream.xxHash64.update(tail, 0, tail.length);
    var completeTail = ByteBuffer.allocate(IBU_V7_METADATA_SIZE)
        .put(tail).putLong(xxHashStream.xxHash64.getValue()).array();
    // Exactly one downstream write publishes the entire sector-local tail.
    xxHashStream.write(completeTail);
  }

  private String createIbuFileName(int backupNumber, String uuid) {
    var date = new Date();
    var strDate = new SimpleDateFormat(BACKUP_DATEFORMAT, Locale.ROOT).format(date);
    return uuid + "-" + strDate + "-" + backupNumber + "-" + name + IBU_EXTENSION;
  }

  /**
   * Validates one backup unit and returns its metadata, or null for every rejected unit.
   *
   * <p>This method reports the decision alone. The caller that needs the reason of one rejection
   * calls {@link #inspectBackupUnit} instead.
   */
  @Nullable protected static BackupMetadata validateFileAndFetchBackupMetadata(String ibuFileName,
      String storageName,
      @Nullable UUID dbUUID,
      @Nonnull InputStream inputStream, @Nullable OutputStream copyStream)
      throws IOException {
    return inspectBackupUnit(ibuFileName, storageName, dbUUID, inputStream, copyStream).metadata();
  }

  /**
   * Reads one backup unit, copies the read bytes, and classifies the unit.
   *
   * <p>The classification separates three cases. A supported unit passes every header check and
   * every content check. A recognized incomplete unit carries the supported identity of this
   * database and fails its full hash. Versions 6 and 7 also require a valid continuity marker.
   * Version 7 also requires a valid recorded page size. A version 4 to 7 metadata checksum
   * mismatch with a valid full hash is unclassifiable and never removable.
   *
   * <p>The unclassifiable outcome covers an old header and a header of another build. It also
   * covers a header without accepted creation completion evidence. It covers a disagreeing file
   * name and unreadable output too.
   *
   * <p>The copy stream receives every read byte, including the bytes of a rejected unit. The
   * caller therefore validates and copies in one pass.
   *
   * @param ibuFileName the name of the inspected unit
   * @param storageName the database name that owns the inspection, used in the log only
   * @param dbUUID the expected database identifier (UUID), or null when the caller expects any
   * @param inputStream the source of the unit
   * @param copyStream the optional destination of every read byte
   */
  static BackupUnitInspection inspectBackupUnit(String ibuFileName,
      String storageName,
      @Nullable UUID dbUUID,
      @Nonnull InputStream inputStream, @Nullable OutputStream copyStream)
      throws IOException {
    return inspectBackupUnit(ibuFileName, storageName, dbUUID, inputStream, copyStream, null, null);
  }

  private static BackupUnitInspection inspectBackupUnit(String ibuFileName, String storageName,
      @Nullable UUID dbUUID, InputStream inputStream, @Nullable OutputStream copyStream,
      @Nullable Consumer<byte[]> tailObserver, @Nullable StorageFormat sourceFormat)
      throws IOException {
    try (var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(XX_HASH_SEED)) {
      var trailer =
          readBackupUnitTrailer(ibuFileName, storageName, inputStream, copyStream, xxHash64);
      if (tailObserver != null) {
        tailObserver.accept(trailer.header());
      }
      if (trailer.header() == null) {
        return unclassifiableUnit(trailer.failureDetail());
      }

      // The stored hash stays outside its own calculation for every tail size.
      xxHash64.update(trailer.header(), 0, trailer.header().length - Long.BYTES);
      return classifyBackupUnit(ibuFileName, storageName, dbUUID, trailer.header(),
          xxHash64.getValue(), sourceFormat);
    }
  }

  /**
   * Reads one backup unit and admits its header without a full hash check when the metadata
   * checksum agrees.
   *
   * <p>This stream-based inspection serves a supplier without the tail read capability. It reads
   * every byte of the unit but skips the full hash check when the header passes admission. A
   * supplier with the capability reads only the tail for this admission.
   *
   * <p>The admission checks the backup format version, the database feature format, the storage
   * layout version, the creation completion evidence, and the database identifier (UUID). A
   * failed version 4 to 7 metadata checksum triggers the full hash check. Only that fallback can
   * classify recognized incomplete output here.
   *
   * @param ibuFileName the name of the inspected unit
   * @param storageName the database name that owns the inspection, used in the log only
   * @param dbUUID the expected database identifier (UUID), or null when the caller expects any
   * @param inputStream the source of the unit
   */
  static BackupUnitInspection inspectBackupUnitHeader(String ibuFileName, String storageName,
      @Nullable UUID dbUUID, @Nonnull InputStream inputStream) throws IOException {
    return inspectBackupUnitHeader(ibuFileName, storageName, dbUUID, inputStream, null);
  }

  private static BackupUnitInspection inspectBackupUnitHeader(String ibuFileName,
      String storageName,
      @Nullable UUID dbUUID, InputStream inputStream, @Nullable StorageFormat sourceFormat)
      throws IOException {
    try (var hash = XXHashFactory.fastestInstance().newStreamingHash64(XX_HASH_SEED)) {
      var trailer = readBackupUnitTrailer(ibuFileName, storageName, inputStream, null, hash);
      if (trailer.header() == null) {
        return unclassifiableUnit(trailer.failureDetail());
      }
      var header = trailer.header();
      // A failed metadata checksum needs the full inspection even below the chain head.
      if (hasBackupMetadataChecksum(ShortSerializer.deserializeLiteral(header,
          header.length - IBU_METADATA_SIZE)) && !metadataChecksumMatches(header)) {
        hash.update(header, 0, header.length - Long.BYTES);
        return classifyBackupUnit(ibuFileName, storageName, dbUUID, header, hash.getValue(),
            sourceFormat);
      }
      return classifyBackupUnit(ibuFileName, storageName, dbUUID, header, null, sourceFormat);
    }
  }

  /** Admits a tail without reading the payload or checking the full hash. */
  private static BackupUnitInspection inspectBackupUnitTail(String unit, String storageName,
      UUID uuid, byte[] tail, StorageFormat sourceFormat) {
    var version = ShortSerializer.deserializeLiteral(tail, tail.length - IBU_METADATA_SIZE);
    var size = backupMetadataSize(version);
    // The caller sends short or damaged checksummed tails to full inspection instead.
    return classifyBackupUnit(unit, storageName, uuid,
        Arrays.copyOfRange(tail, tail.length - size, tail.length), null, sourceFormat);
  }

  /**
   * Reads one backup unit to its end and keeps the trailing header bytes of that unit.
   *
   * <p>The optional hash receives every byte outside the returned header. The optional copy
   * stream receives every read byte. A null hash therefore skips the content check of the caller.
   */
  private static BackupUnitTrailer readBackupUnitTrailer(String ibuFileName, String storageName,
      @Nonnull InputStream inputStream, @Nullable OutputStream copyStream,
      @Nullable StreamingXXHash64 xxHash64) throws IOException {
    var tail = new byte[IBU_MAX_METADATA_SIZE];
    var tailLength = 0;
    var buffer = new byte[64 << 10];
    int read;
    while ((read = inputStream.read(buffer)) != -1) {
      if (read == 0) {
        continue;
      }
      // Keep at most 126 bytes. Bytes before the selected layout return to the hash below.
      if (tailLength + read >= tail.length) {
        var displaced = tailLength + read - tail.length;
        var fromTail = Math.min(displaced, tailLength);
        updateHash(xxHash64, tail, 0, fromTail);
        updateHash(xxHash64, buffer, 0, displaced - fromTail);
        if (read >= tail.length) {
          System.arraycopy(buffer, read - tail.length, tail, 0, tail.length);
        } else {
          System.arraycopy(tail, fromTail, tail, 0, tailLength - fromTail);
          System.arraycopy(buffer, 0, tail, tailLength - fromTail, read);
        }
        tailLength = tail.length;
      } else {
        System.arraycopy(buffer, 0, tail, tailLength, read);
        tailLength += read;
      }
      if (copyStream != null) {
        copyStream.write(buffer, 0, read);
      }
    }
    if (tailLength < IBU_METADATA_SIZE) {
      LogManager.instance().warn(DiskStorage.class, storageName,
          "File %s does not contain a complete backup header.", ibuFileName);
      return new BackupUnitTrailer(null,
          "The file holds fewer bytes than one backup header needs.");
    }

    var sharedOffset = tailLength - IBU_METADATA_SIZE;
    var version = ShortSerializer.deserializeLiteral(tail, sharedOffset);
    var size = backupMetadataSize(version);
    if (tailLength < size) {
      return new BackupUnitTrailer(null,
          "The file holds fewer bytes than one backup header needs.");
    }
    var selectedOffset = tailLength - size;
    updateHash(xxHash64, tail, 0, selectedOffset);
    return new BackupUnitTrailer(Arrays.copyOfRange(tail, selectedOffset, tailLength), null);
  }

  /** Updates one optional hash, so a header-only read skips every hash update. */
  private static void updateHash(@Nullable StreamingXXHash64 xxHash64, byte[] bytes, int offset,
      int length) {
    if (xxHash64 != null) {
      xxHash64.update(bytes, offset, length);
    }
  }

  /**
   * Classifies one backup unit from its header, and from the content hash of the caller.
   *
   * <p>A null content hash states that no content check ran. The classification then reports a
   * supported unit or an unclassifiable unit, because only a content check produces recognized
   * incomplete output.
   *
   * @param metaDataCandidate the trailing header bytes of the unit
   * @param calculatedHashCode the hash of the read content, or null for a header-only admission
   */
  private static BackupUnitInspection classifyBackupUnit(String ibuFileName, String storageName,
      @Nullable UUID dbUUID, byte[] metaDataCandidate, @Nullable Long calculatedHashCode,
      @Nullable StorageFormat sourceFormat) {
    var sharedOffset = metaDataCandidate.length - IBU_METADATA_SIZE;
    var shared = Arrays.copyOfRange(metaDataCandidate, sharedOffset, metaDataCandidate.length);
    var metadataVersion = ShortSerializer.deserializeLiteral(shared, IBU_METADATA_VERSION_OFFSET);
    // The v4 through v7 checksum protects every metadata field except itself and the full hash.
    var checksumMatches = !hasBackupMetadataChecksum(metadataVersion)
        || metadataChecksumMatches(metaDataCandidate);
    var metadataUUIDLowerBits = LongSerializer.deserializeLiteral(shared,
        IBU_METADATA_UUID_LOW_OFFSET);
    var metadataUUIDHigherBits = LongSerializer.deserializeLiteral(shared,
        IBU_METADATA_UUID_HIGH_OFFSET);
    var metadataSequenceNumber = IntegerSerializer.deserializeLiteral(shared,
        IBU_METADATA_SEQUENCE_OFFSET);
    var metadataStartLsnSegment = LongSerializer.deserializeLiteral(shared,
        IBU_METADATA_FIRST_LSN_SEGMENT_OFFSET);
    var metadataStartLsnPosition = IntegerSerializer.deserializeLiteral(shared,
        IBU_METADATA_START_LSN_POSITION_OFFSET);
    var metadataLastLsnSegment = LongSerializer.deserializeLiteral(shared,
        IBU_METADATA_LAST_LSN_SEGMENT_OFFSET);
    var metadataEndLsnPosition = IntegerSerializer.deserializeLiteral(shared,
        IBU_METADATA_LAST_LSN_POSITION_OFFSET);
    var metadataLastTxId = LongSerializer.deserializeLiteral(shared,
        IBU_METADATA_LAST_TX_ID_OFFSET);
    var metadataFeatureFormat = IntegerSerializer.deserializeLiteral(shared,
        IBU_METADATA_FEATURE_FORMAT_OFFSET);
    var metadataLayoutVersion = IntegerSerializer.deserializeLiteral(shared,
        IBU_METADATA_LAYOUT_VERSION_OFFSET);
    var metadataCreationEvidence = IntegerSerializer.deserializeLiteral(shared,
        IBU_METADATA_CREATION_EVIDENCE_OFFSET);
    var metadataHashCode = LongSerializer.deserializeLiteral(shared,
        IBU_METADATA_HASH_CODE_OFFSET);

    var semanticIdentity = new BackupSemanticIdentity(metadataFeatureFormat,
        metadataLayoutVersion, metadataCreationEvidence);
    StorageFormat headerFormat;
    String layoutRefusal = null;
    try {
      headerFormat = StorageFormat.resolveBackupLayout(metadataLayoutVersion);
    } catch (IllegalArgumentException unsupportedLayout) {
      headerFormat = null;
      layoutRefusal = sourceFormat == null ? unsupportedLayout.getMessage()
          : StorageFormat.layoutVersionDisagreement("backup unit", metadataLayoutVersion,
              "open database", sourceFormat.layoutVersion());
    }
    // Malformed continuity or page size can never authorize removal.
    var marker = metadataVersion >= 6
        ? IntegerSerializer.deserializeLiteral(metaDataCandidate, 12) : CONTINUITY_ABSENT;
    var markerValid = marker == CONTINUITY_ABSENT || marker == CONTINUITY_PRESENT;
    int pageSizeKiB = metadataVersion == 7
        ? IntegerSerializer.deserializeLiteral(metaDataCandidate, 48) : 0;
    var pageSizeValid = metadataVersion != 7
        || StorageBootstrapMetadata.validPageSize(pageSizeKiB);
    // Generic admission has no source descriptor, but extension must not remove another layout.
    var recognized = isSupportedBackupVersion(metadataVersion) && markerValid && pageSizeValid
        && headerFormat != null
        && semanticIdentity.equals(supportedBackupSemanticIdentity(headerFormat))
        && (sourceFormat == null || sourceFormat == headerFormat)
        && dbUUID != null
        && dbUUID.getLeastSignificantBits() == metadataUUIDLowerBits
        && dbUUID.getMostSignificantBits() == metadataUUIDHigherBits;

    if (!checksumMatches) {
      LogManager.instance().warn(DiskStorage.class, storageName,
          "Metadata checksum of backup unit %s does not match.",
          ibuFileName);
    }

    // A shorter legacy tail may look like a current header when read at the shared offset.
    // Check the actual legacy version and its UUID against the file name before the hash check.
    if (!isSupportedBackupVersion(metadataVersion)) {
      var version2Start = IBU_METADATA_SIZE - VERSION_2_BACKUP_TAIL_SIZE;
      if (ShortSerializer.deserializeLiteral(metaDataCandidate, version2Start) == 2
          && ibuFileName.startsWith(new UUID(
              LongSerializer.deserializeLiteral(metaDataCandidate,
                  version2Start + LEGACY_UUID_HIGH_OFFSET),
              LongSerializer.deserializeLiteral(metaDataCandidate,
                  version2Start + LEGACY_UUID_LOW_OFFSET))
              .toString() + "-")) {
        return unsupportedBackupVersion(ibuFileName, storageName, 2);
      }
      var version1Start = IBU_METADATA_SIZE - VERSION_1_BACKUP_TAIL_SIZE;
      if (ShortSerializer.deserializeLiteral(metaDataCandidate, version1Start) == 1
          && ibuFileName.startsWith(new UUID(
              LongSerializer.deserializeLiteral(metaDataCandidate,
                  version1Start + LEGACY_UUID_HIGH_OFFSET),
              LongSerializer.deserializeLiteral(metaDataCandidate,
                  version1Start + LEGACY_UUID_LOW_OFFSET))
              .toString() + "-")) {
        return unsupportedBackupVersion(ibuFileName, storageName, 1);
      }
    }

    // The failed content check of a recognized header is the only removable outcome. Every
    // other failure below keeps its unit, because that unit can hold a valuable old backup.
    if (calculatedHashCode != null && calculatedHashCode != metadataHashCode) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "Hash code of the file %s is broken. Calculated hash code is %d but stored hash code is %d.",
              ibuFileName, calculatedHashCode, metadataHashCode);
      return incompleteOrUnclassifiableUnit(recognized,
          "The stored hash code of the file does not match its content.");
    }

    if (!checksumMatches) {
      // A failed metadata check alone cannot justify removing a unit with a valid full hash.
      return unclassifiableUnit("The metadata checksum of the file does not match its header.");
    }

    if (dbUUID != null) {
      if (dbUUID.getLeastSignificantBits() != metadataUUIDLowerBits
          || dbUUID.getMostSignificantBits() != metadataUUIDHigherBits) {
        var storedUUID = new UUID(metadataUUIDHigherBits, metadataUUIDLowerBits);
        LogManager.instance()
            .warn(DiskStorage.class, storageName,
                "Database identifier (UUID) of the file %s stored in metadata %s does not match "
                    + "the database identifier %s.",
                ibuFileName, storedUUID, dbUUID);
        return unclassifiableUnit("The header names another database than the expected one.");
      }
    }

    if (ibuFileName.length() < UUID_LENGTH) {
      LogManager.instance().warn(DiskStorage.class, storageName,
          "File name %s does not contain the database identifier (UUID).", ibuFileName);
      return unclassifiableUnit("The file name carries no database identifier (UUID).");
    }

    if (!isSupportedBackupVersion(metadataVersion)) {
      return unsupportedBackupVersion(ibuFileName, storageName, metadataVersion);
    }
    if (!markerValid) {
      return unclassifiableUnit("The header carries a malformed continuity presence marker.");
    }

    if (metadataFeatureFormat != FEATURE_FORMAT.version()) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "Feature format %d of the file %s does not match supported feature format %d.",
              metadataFeatureFormat, ibuFileName, FEATURE_FORMAT.version());
      return unclassifiableUnit("The header carries database feature format "
          + metadataFeatureFormat + ", and this build supports database feature format "
          + FEATURE_FORMAT.version() + " only.");
    }

    if (headerFormat == null) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "Storage layout version %d of the file %s is unsupported.",
              metadataLayoutVersion, ibuFileName);
      return unclassifiableUnit(layoutRefusal);
    }
    if (sourceFormat != null && sourceFormat != headerFormat) {
      return unclassifiableUnit(
          StorageFormat.layoutVersionDisagreement("backup unit", metadataLayoutVersion,
              "open database", sourceFormat.layoutVersion()));
    }

    if (metadataCreationEvidence != CREATION_COMPLETED_EVIDENCE) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "File %s carries no accepted creation completion evidence.", ibuFileName);
      return unclassifiableUnit("The header carries no accepted creation completion evidence.");
    }

    UUID fileNameUUID;
    try {
      fileNameUUID = UUID.fromString(ibuFileName.substring(0, UUID_LENGTH));
    } catch (IllegalArgumentException e) {
      LogManager.instance().warn(DiskStorage.class, storageName,
          "Database identifier (UUID) of the file %s is incorrect.", ibuFileName);
      return unclassifiableUnit("The file name carries no valid database identifier (UUID).");
    }

    if (fileNameUUID.getLeastSignificantBits() != metadataUUIDLowerBits
        || fileNameUUID.getMostSignificantBits() != metadataUUIDHigherBits) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "Database identifier (UUID) of the file %s does not match the database identifier"
                  + " %s.",
              ibuFileName, dbUUID);
    }

    //uuid-date-sequence number
    var sequenceNumberStart = UUID_LENGTH + 1 + BACKUP_DATEFORMAT.length() + 1;
    var afterSequenceDashIndex = ibuFileName.indexOf('-', sequenceNumberStart);
    // A name without that separator carries no readable sequence number. The refusal below is
    // controlled, so no index arithmetic of a foreign name ever reaches the caller.
    if (afterSequenceDashIndex == -1) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "File %s does not contain backup sequence number.", ibuFileName);
      return unclassifiableUnit("The file name carries no backup sequence number.");
    }

    int sequenceNumber;
    try {
      sequenceNumber = Integer.parseInt(
          ibuFileName.substring(sequenceNumberStart, afterSequenceDashIndex));
    } catch (NumberFormatException e) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "Sequence number of the file %s is incorrect.", ibuFileName);
      return unclassifiableUnit("The file name carries no valid backup sequence number.");
    }

    // A disagreement of the file name and the header is ambiguous, because an operator can have
    // renamed complete output. Such a unit therefore stays in place.
    if (metadataSequenceNumber != sequenceNumber) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "Sequence number of the file %s stored in metadata %s does not match DB "
                  + "sequence number %s.",
              ibuFileName, sequenceNumber, metadataSequenceNumber);
      return unclassifiableUnit(
          "The header and the file name name different backup sequence numbers.");
    }

    LogSequenceNumber startLsn = null;
    if (metadataStartLsnSegment != -1 && metadataStartLsnPosition != -1) {
      startLsn = new LogSequenceNumber(metadataStartLsnSegment, metadataStartLsnPosition);
    }
    if (metadataLastLsnSegment == -1 || metadataEndLsnPosition == -1) {
      LogManager.instance()
          .warn(DiskStorage.class, storageName,
              "Last LSN of the file %s stored in metadata is incorrect.",
              ibuFileName);
      return unclassifiableUnit("The header carries no valid last log sequence number.");
    }

    var lastLsn = new LogSequenceNumber(metadataLastLsnSegment, metadataEndLsnPosition);

    if (!pageSizeValid) {
      return unclassifiableUnit("The backup unit carries no valid page size."
          + " Obtain a valid backup.");
    }
    BackupContinuity continuity = null;
    if (metadataVersion >= 6 && marker == CONTINUITY_PRESENT) {
      continuity = new BackupContinuity(
          new UUID(LongSerializer.deserializeLiteral(metaDataCandidate, 16),
              LongSerializer.deserializeLiteral(metaDataCandidate, 24)),
          new UUID(LongSerializer.deserializeLiteral(metaDataCandidate, 32),
              LongSerializer.deserializeLiteral(metaDataCandidate, 40)));
    }
    return new BackupUnitInspection(
        BackupUnitClassification.SUPPORTED,
        new BackupMetadata(metadataVersion, fileNameUUID, sequenceNumber, startLsn, lastLsn,
            metadataLastTxId, semanticIdentity, continuity, pageSizeKiB),
        false,
        calculatedHashCode == null
            ? "The unit passes every header check."
            : "The unit passes every header check and every content check.");
  }

  /** Names the detected unsupported version and all five accepted versions. */
  private static BackupUnitInspection unsupportedBackupVersion(String ibuFileName,
      String storageName, int version) {
    LogManager.instance().warn(DiskStorage.class, storageName,
        "Version of the file %s stored in metadata %d is unsupported; supported versions are 3, 4, 5, 6, and 7.",
        ibuFileName, version);
    return unclassifiableUnit("The header carries backup format version "
        + version + ", and this build supports backup format versions 3, 4, 5, 6, and 7 only.");
  }

  /** Builds the inspection of one unit that this build cannot classify. */
  private static BackupUnitInspection unclassifiableUnit(String detail) {
    return new BackupUnitInspection(BackupUnitClassification.UNCLASSIFIABLE, null, false, detail);
  }

  /**
   * Builds the inspection of one unit that failed its full hash.
   *
   * @param recognized true when a version 3 to 7 unit carries this database's supported identity
   *     and matches the source layout when supplied. Versions 6 and 7 require a valid continuity
   *     marker. Version 7 also requires a valid recorded page size.
   */
  private static BackupUnitInspection incompleteOrUnclassifiableUnit(boolean recognized,
      String detail) {
    return new BackupUnitInspection(
        recognized
            ? BackupUnitClassification.RECOGNIZED_INCOMPLETE
            : BackupUnitClassification.UNCLASSIFIABLE,
        null,
        true,
        detail);
  }

  private LogSequenceNumber storeBackupDataToStream(OutputStream stream,
      LogSequenceNumber fromLsn, BackupRequestOwner owner, @Nullable BackupContinuity head,
      boolean capable)
      throws IOException {
    final var zipOutputStream = new ZipOutputStream(stream,
        Charset.forName(configuration.getCharset()));
    LogSequenceNumber backupLastLsn;
    try {
      final long startSegment;
      LogSequenceNumber freezeLsn = null;
      boolean retentionAdded = false;
      // Retention cleanup covers WAL setup and begin as well as copying. Begin may throw
      // after retention registration, before the request can publish a Context.
      try {
        // A TRANSIENT self-quiesce (the backup segment cut): bounded by the cut body, so schema
        // commits may park behind it exactly like data commits.
        final var newSegmentFreezeId =
            atomicOperationsManager.freezeWriteOperations(FreezeKind.TRANSIENT_QUIESCE, null);
        try {
          final var startLsn = writeAheadLog.end();
          if (startLsn != null) {
            freezeLsn = startLsn;
          } else {
            freezeLsn = new LogSequenceNumber(0, 0);
          }

          writeAheadLog.addCutTillLimit(freezeLsn);
          retentionAdded = true;

          writeAheadLog.appendNewSegment();
          startSegment = writeAheadLog.activeSegment();
          owner.begin(head, capable);
        } finally {
          atomicOperationsManager.unfreezeWriteOperations(newSegmentFreezeId);
        }

        backupIv(zipOutputStream);

        final var encryptionIv = new byte[16];
        final var secureRandom = new SecureRandom();
        secureRandom.nextBytes(encryptionIv);

        backupIBUEncryptionIv(zipOutputStream, encryptionIv);

        final var aesKeyEncoded =
            configuration
                .getContextConfiguration()
                .getValueAsString(GlobalConfiguration.STORAGE_ENCRYPTION_KEY);
        final var aesKey =
            aesKeyEncoded == null ? null : Base64.getDecoder().decode(aesKeyEncoded);

        if (aesKey != null
            && aesKey.length != 16
            && aesKey.length != 24
            && aesKey.length != 32) {
          throw new InvalidStorageEncryptionKeyException(name,
              "Invalid length of the encryption key, provided size is " + aesKey.length);
        }

        var lastLsn = backupPagesWithChanges(fromLsn, zipOutputStream, encryptionIv, aesKey, owner);
        // Page copying has finished at this check. Later trust loss cannot change the pages copied.
        // Completion rechecks live trust and the failure version, so lost history makes the next
        // unit read all pages.
        if (owner.selectedRead && !owner.context.isOwnedBoundaryTrusted()) {
          throw new IOException("Changed-page tracker trust lost during selected backup");
        }
        final var lastWALLsn =
            copyWALToBackup(zipOutputStream, startSegment);

        if (lastWALLsn != null && (lastLsn == null || lastWALLsn.compareTo(lastLsn) > 0)) {
          lastLsn = lastWALLsn;
        }

        backupLastLsn = lastLsn;
      } finally {
        if (retentionAdded) {
          writeAheadLog.removeCutTillLimit(freezeLsn);
        }
      }
    } catch (IOException | RuntimeException | Error failure) {
      try {
        finishBackupZip(zipOutputStream);
      } catch (IOException | RuntimeException | Error finalizationFailure) {
        if (failure != finalizationFailure) {
          failure.addSuppressed(finalizationFailure);
        }
      }
      throw failure;
    }
    // A finalization failure on an otherwise successful body must also stop tail publication.
    finishBackupZip(zipOutputStream);
    return backupLastLsn;
  }

  private static void finishBackupZip(ZipOutputStream zipOutputStream) throws IOException {
    zipOutputStream.finish();
    zipOutputStream.flush();
  }

  private void checkBackupIsNotPerformedInStorageDir(final Path backupDirectory) {
    var invalid = backupDirectory.equals(storagePath);
    if (invalid) {
      throw new StorageException(name, "Backup cannot be performed in the storage path");
    }
  }

  private void doEncryptionDecryption(
      final int mode,
      final byte[] aesKey,
      final long pageIndex,
      final long fileId,
      final byte[] backUpPage,
      final byte[] encryptionIv) {
    try {
      final var cipher = CIPHER.get();
      final SecretKey secretKey = new SecretKeySpec(aesKey, ALGORITHM_NAME);

      final var updatedIv = new byte[16];
      for (var i = 0; i < LongSerializer.LONG_SIZE; i++) {
        updatedIv[i] = (byte) (encryptionIv[i] ^ ((pageIndex >>> i) & 0xFF));
      }

      for (var i = 0; i < LongSerializer.LONG_SIZE; i++) {
        updatedIv[i + LongSerializer.LONG_SIZE] =
            (byte) (encryptionIv[i + LongSerializer.LONG_SIZE] ^ ((fileId >>> i) & 0xFF));
      }

      cipher.init(mode, secretKey, new IvParameterSpec(updatedIv));

      final var data =
          cipher.doFinal(
              backUpPage, LongSerializer.LONG_SIZE,
              backUpPage.length - LongSerializer.LONG_SIZE);
      System.arraycopy(
          data,
          0,
          backUpPage,
          LongSerializer.LONG_SIZE,
          backUpPage.length - LongSerializer.LONG_SIZE);
    } catch (InvalidKeyException e) {
      throw BaseException.wrapException(
          new InvalidStorageEncryptionKeyException(name, e.getMessage()),
          e, name);
    } catch (InvalidAlgorithmParameterException e) {
      throw new IllegalArgumentException("Invalid IV.", e);
    } catch (IllegalBlockSizeException | BadPaddingException e) {
      throw new IllegalStateException("Unexpected exception during CRT encryption.", e);
    }
  }

  private static void backupIBUEncryptionIv(final ZipOutputStream zipOutputStream,
      final byte[] encryptionIv)
      throws IOException {
    final var zipEntry = new ZipEntry(ENCRYPTION_IV);
    zipOutputStream.putNextEntry(zipEntry);

    zipOutputStream.write(encryptionIv);
    zipOutputStream.closeEntry();
  }

  private void backupIv(final ZipOutputStream zipOutputStream) throws IOException {
    final var zipEntry = new ZipEntry(IV_NAME);
    zipOutputStream.putNextEntry(zipEntry);

    zipOutputStream.write(this.iv);
    zipOutputStream.closeEntry();
  }

  private static byte[] restoreIv(final ZipInputStream zipInputStream) throws IOException {
    final var iv = new byte[16];
    IOUtils.readFully(zipInputStream, iv, 0, iv.length);

    return iv;
  }

  private LogSequenceNumber backupPagesWithChanges(
      final LogSequenceNumber changeLsn,
      final ZipOutputStream stream,
      final byte[] encryptionIv,
      final byte[] aesKey, BackupRequestOwner owner)
      throws IOException {
    final var files = writeCache.files();
    final var context = owner.context;
    // Inventory precedes the fixed mode choice. An empty candidate stream cannot prove trust.
    owner.selectedRead = context.selectionEligible() && context.sealHandle() != null
        && context.isOwnedBoundaryTrusted();
    final var lastLsn = new LogSequenceNumber[] {changeLsn};
    final var data = new byte[writeCache.pageSize() + LongSerializer.LONG_SIZE];

    for (var entry : files.entrySet()) {
      final var fileName = entry.getKey();

      long fileId = entry.getValue();
      fileId = writeCache.externalFileId(writeCache.internalFileId(fileId));

      final var filledUpTo = writeCache.physicalSizeForBackupSnapshot(fileId);
      final var zipEntry = new ZipEntry(fileName);

      stream.putNextEntry(zipEntry);

      final var binaryFileId = new byte[LongSerializer.LONG_SIZE];
      LongSerializer.serializeLiteral(fileId, binaryFileId, 0);
      stream.write(binaryFileId, 0, binaryFileId.length);

      if (owner.selectedRead && !writeCache.isNonDurable(fileId)) {
        final long compositeId = fileId;
        context.forEachCandidate(context.sealHandle(), writeCache.internalFileId(fileId),
            filledUpTo, pageIndex -> copyBackupPage(compositeId, pageIndex, changeLsn, stream,
                encryptionIv, aesKey, data, lastLsn));
      } else {
        for (long pageIndex = 0; pageIndex < filledUpTo; pageIndex++) {
          copyBackupPage(fileId, pageIndex, changeLsn, stream, encryptionIv, aesKey, data, lastLsn);
        }
      }

      stream.closeEntry();
    }

    return lastLsn[0];
  }

  /** The read cache has an int address boundary. Never let a long backup counter wrap there. */
  static int backupPageIndex(long pageIndex) throws IOException {
    if (pageIndex < 0 || pageIndex > Integer.MAX_VALUE) {
      throw new IOException("Backup page index outside read-cache range: " + pageIndex);
    }
    return (int) pageIndex;
  }

  void copyBackupPage(long fileId, long pageIndex, LogSequenceNumber changeLsn,
      ZipOutputStream stream, byte[] encryptionIv, byte[] aesKey, byte[] data,
      LogSequenceNumber[] lastLsn) throws IOException {
    final var cacheEntry =
        readCache.silentLoadForRead(fileId, backupPageIndex(pageIndex), writeCache, true);
    CachePointer fallbackPointer = null;
    if (cacheEntry == null && writeCache.usesLogicalPageFiles()) {
      // Only an allocated but unwritten page may be blank. Keep errors for written pages.
      if (pageIndex < writeCache.physicalSizeForBackupSnapshot(fileId)) {
        fallbackPointer = writeCache.loadOrAdd(fileId, pageIndex, true);
      }
      if (fallbackPointer == null) {
        throw new IOException("Missing backup page " + pageIndex + " of file " + fileId);
      }
    }

    // The fallback can return a live write-cache page that commits modify in place.
    final long sharedStamp = fallbackPointer == null
        ? cacheEntry.acquireSharedLock() : fallbackPointer.acquireSharedLock();
    try {
      var cachePointer = fallbackPointer == null ? cacheEntry.getCachePointer() : fallbackPointer;
      assert cachePointer != null;
      var cachePointerBuffer = cachePointer.getBuffer();
      assert cachePointerBuffer != null;
      final var pageLsn = DurablePage.getLogSequenceNumberFromPage(cachePointerBuffer);
      if (changeLsn == null || pageLsn.compareTo(changeLsn) > 0) {
        LongSerializer.serializeNative(pageIndex, data, 0);
        DurablePage.getPageData(cachePointerBuffer, data, LongSerializer.LONG_SIZE,
            writeCache.pageSize());
        if (aesKey != null) {
          doEncryptionDecryption(
              Cipher.ENCRYPT_MODE, aesKey, fileId, pageIndex, data, encryptionIv);
        }
        stream.write(data);
        if (lastLsn[0] == null || pageLsn.compareTo(lastLsn[0]) > 0) {
          lastLsn[0] = pageLsn;
        }
      }
    } finally {
      if (fallbackPointer == null) {
        cacheEntry.releaseSharedLock(sharedStamp);
        readCache.releaseFromRead(cacheEntry);
      } else {
        fallbackPointer.releaseSharedLock(sharedStamp);
        fallbackPointer.decrementReadersReferrer();
      }
    }
  }

  @Override
  public void restoreFromBackup(Path backupDirectory, String expectedUUID) {
    try {
      checkRequiredForceFailureAtAdmission();
      try (var prepared = prepareBackupChainForRestore(
          () -> prepareBackupChain(name, backupDirectory, expectedUUID))) {
        restorePreparedBackupChainWithStateLock(prepared);
      }
    } catch (Throwable failure) {
      retireRecordCacheForRestore();
      throw failure;
    }
  }

  @Override
  public void restoreFromBackup(Supplier<Iterator<String>> ibuFilesSupplier,
      Function<String, InputStream> ibuInputStreamSupplier, @Nullable String expectedUUID) {
    try {
      checkRequiredForceFailureAtAdmission();
      try (var prepared = prepareBackupChainForRestore(
          () -> prepareBackupChain(name, ibuFilesSupplier, ibuInputStreamSupplier, expectedUUID))) {
        restorePreparedBackupChainWithStateLock(prepared);
      }
    } catch (Throwable failure) {
      // A supplier can throw a checked exception even if its signature does not declare one.
      retireRecordCacheForRestore();
      throw failure;
    }
  }

  private PreparedBackupChain prepareBackupChainForRestore(Supplier<PreparedBackupChain> prepare) {
    try {
      return prepare.get();
    } catch (Throwable preparationFailure) {
      // A source error can prevent restore from reaching the check under the state write lock.
      try {
        checkRequiredForceFailureAtAdmission();
      } catch (StorageException refusal) {
        refusal.addSuppressed(preparationFailure);
        throw refusal;
      }
      throw preparationFailure;
    }
  }

  private void retireRecordCacheForRestore() {
    var cache = getRecordCache();
    if (cache != null) {
      cache.retire();
    }
  }

  /**
   * Returns the existing listing rule of one local backup directory.
   *
   * <p>The rule skips every directory entry and every entry without the backup unit extension. An
   * expected database identifier (UUID) additionally restricts the rule to the units of that
   * database.
   * The rule therefore keeps every unrelated file of the directory out of one restore.
   */
  public static Supplier<Iterator<String>> localBackupFileNames(String storageName,
      Path backupDirectory, @Nullable String expectedUUID) {
    return () -> {
      try (var filesStream = Files.list(backupDirectory)) {
        return filesStream.filter(path -> {
          if (Files.isDirectory(path)) {
            return false;
          }

          var fileName = path.getFileName();
          var strFileName = fileName.toString();
          return strFileName.endsWith(IBU_EXTENSION) && (expectedUUID == null
              || strFileName.startsWith(
                  expectedUUID));
        }).map(path -> path.getFileName().toString()).toList().iterator();
      } catch (IOException e) {
        throw BaseException.wrapException(new DatabaseException(storageName,
            "Can not list backup unit files in directory '" + backupDirectory + "'"), e,
            storageName);
      }
    };
  }

  /** Returns the existing read rule of one local backup directory. */
  public static Function<String, InputStream> localBackupFileStreams(String storageName,
      Path backupDirectory) {
    return new IBULocalFileInputStreamSupplier(backupDirectory, storageName);
  }

  /** Prepares the selected chain of one local backup directory. */
  public static PreparedBackupChain prepareBackupChain(String storageName, Path backupDirectory,
      @Nullable String expectedUUID) {
    return prepareBackupChain(storageName,
        localBackupFileNames(storageName, backupDirectory, expectedUUID),
        localBackupFileStreams(storageName, backupDirectory),
        expectedUUID);
  }

  /**
   * Copies one selected backup chain into request-owned temporary files and validates every copy.
   *
   * <p>The preparation runs before every target change. The preparation refuses an unsupported
   * header and a broken unit. The preparation also refuses a chain of two databases, a chain
   * without a full backup, and a chain with a gap. A refusal therefore precedes the creation, the
   * deletion, and the recreation of any restore target.
   *
   * <p>The returned chain owns the temporary copies and the temporary directory of one request.
   * The caller closes the chain, which removes both. The replay reads those same copies, so a
   * later change of the source never reaches the target.
   *
   * <p>The preparation holds no lock of the target, and the preparation opens one source stream at
   * a time. The preparation copies through one small buffer, so no chain-sized memory is needed.
   *
   * @param storageName the database name of the restore request
   * @param ibuFilesSupplier lists the candidate unit names of the source
   * @param ibuInputStreamSupplier opens one source unit for reading
   * @param expectedUUID the expected database identifier (UUID) of the source, or null for any
   * @throws UnsupportedBackupException when one selected unit carries no supported header
   */
  public static PreparedBackupChain prepareBackupChain(String storageName,
      Supplier<Iterator<String>> ibuFilesSupplier,
      Function<String, InputStream> ibuInputStreamSupplier,
      @Nullable String expectedUUID) {
    return prepareBackupChain(storageName, ibuFilesSupplier, ibuInputStreamSupplier, expectedUUID,
        null);
  }

  /**
   * Prepares one chain with an optional request-scoped output decorator used by failure tests.
   *
   * <p>Production callers pass no decorator. The decorator lets a manager test inject a checked
   * write failure after an output opens without changing source or filesystem semantics.
   */
  public static PreparedBackupChain prepareBackupChain(String storageName,
      Supplier<Iterator<String>> ibuFilesSupplier,
      Function<String, InputStream> ibuInputStreamSupplier,
      @Nullable String expectedUUID, @Nullable UnaryOperator<OutputStream> outputDecorator) {
    // The cheap checks of the request run before the first source read. An invalid expected
    // identifier therefore never triggers a chain-sized copy.
    ProcessPageSize.checkConfiguration(null);
    UUID uuidExpectedInBackup = null;
    if (expectedUUID != null) {
      expectedUUID = expectedUUID.trim();

      if (!expectedUUID.isEmpty()) {
        try {
          uuidExpectedInBackup = UUID.fromString(expectedUUID);
        } catch (IllegalArgumentException e) {
          LogManager.instance()
              .error(DiskStorage.class,
                  "Expected database identifier (UUID) %s of the backup of database '%s' is"
                      + " incorrect.",
                  e,
                  expectedUUID, storageName);
          throw e;
        }
      }
    }

    // The existing source-specific listing and naming rules select the units of the chain.
    List<String> ibuFiles;
    if (expectedUUID != null) {
      var expectedUUIDString = expectedUUID;
      ibuFiles = IteratorUtils.list(IteratorUtils.filter(ibuFilesSupplier.get(),
          fileName -> fileName.startsWith(expectedUUIDString)));
    } else {
      ibuFiles = IteratorUtils.list(ibuFilesSupplier.get());
    }
    ibuFiles.sort(new IBUFileNamesComparator());
    validateSelectedUnitNames(storageName, ibuFiles);

    final PreparedBackupChain chain;
    try {
      chain = new PreparedBackupChain(storageName,
          Files.createTempDirectory(storageName + "-ytdb-backup"));
    } catch (IOException creationFailure) {
      throw BaseException.wrapException(
          new StorageException(storageName, "Error during restore from backup"), creationFailure,
          storageName);
    }
    LogManager.instance()
        .info(DiskStorage.class,
            "Temporary directory for the backup restore of database '%s' created in %s.",
            storageName, chain.temporaryDirectory().toAbsolutePath());

    try {
      copyAndValidateChain(chain, ibuFiles, ibuInputStreamSupplier, uuidExpectedInBackup,
          outputDecorator);
      return chain;
    } catch (IOException copyFailure) {
      var failure = BaseException.wrapException(
          new StorageException(storageName, "Error during restore from backup"), copyFailure,
          storageName);
      chain.closeSuppressing(failure);
      throw failure;
    } catch (RuntimeException | Error failure) {
      // A partial preparation owns temporary copies as well, so the cleanup covers every exit.
      chain.closeSuppressing(failure);
      throw failure;
    }
  }

  /** Validates every selected name and refuses duplicates before creating any prepared copy. */
  private static void validateSelectedUnitNames(String storageName, List<String> ibuFiles) {
    var selectedNames = new HashSet<Path>();
    for (var ibuFile : ibuFiles) {
      var bareName = preparedCopyName(storageName, ibuFile);
      if (!selectedNames.add(bareName)) {
        throw new UnsupportedBackupException(storageName,
            "The backup source repeats the unit name '" + ibuFile
                + "'. The restore refuses duplicate unit names before any copy.");
      }
    }
  }

  /**
   * Resolves the prepared copy of one selected unit inside the temporary directory.
   *
   * <p>The name of one unit comes from the source of the request, and a stream source controls
   * that name completely. This method therefore accepts one bare file-name component alone. An
   * absolute name and a name with a directory component both reach a controlled refusal. A name
   * of one directory reaches that same refusal before any output stream opens.
   *
   * @param storageName the database name of the restore request
   * @param temporaryDirectory the request-owned directory of every prepared copy
   * @param ibuFile the selected name of one source unit
   * @throws UnsupportedBackupException when the name escapes the temporary directory
   */
  private static Path preparedCopyPath(String storageName, Path temporaryDirectory,
      String ibuFile) {
    var bareName = preparedCopyName(storageName, ibuFile);
    var ownedDirectory = temporaryDirectory.toAbsolutePath().normalize();
    var preparedCopy = ownedDirectory.resolve(bareName).normalize();
    // The containment check is the last word. A prepared copy always stays one direct child of
    // the request-owned directory, so no restore ever writes outside that directory.
    if (!ownedDirectory.equals(preparedCopy.getParent())) {
      throw refusedUnitName(storageName, ibuFile);
    }
    return preparedCopy;
  }

  /** Returns one validated bare unit name that a request-owned directory may contain. */
  private static Path preparedCopyName(String storageName, String ibuFile) {
    Path candidate;
    try {
      candidate = Path.of(ibuFile);
    } catch (InvalidPathException invalidName) {
      throw refusedUnitName(storageName, ibuFile);
    }

    var bareName = candidate.getFileName();
    if (candidate.isAbsolute()
        || candidate.getNameCount() != 1
        || bareName == null
        || !bareName.toString().equals(ibuFile)) {
      throw refusedUnitName(storageName, ibuFile);
    }
    return bareName;
  }

  /** Builds the refusal of one source unit name that no prepared copy can own. */
  private static UnsupportedBackupException refusedUnitName(String storageName, String ibuFile) {
    return new UnsupportedBackupException(storageName,
        "The backup source names the unit '" + ibuFile
            + "', which is no plain backup unit file name. The restore of database '"
            + storageName + "' refuses that name before any copy of it.");
  }

  /** A zero denotes a unit from an earlier format, whose page size is assumed to be 8 KB. */
  private static void requireBackupPageSize(int recorded) {
    int size = recorded == 0 ? 8 : recorded;
    if (size != ProcessPageSize.kibibytes()) {
      throw new IllegalArgumentException("Backup page size is " + size + " KB"
          + (recorded == 0 ? " (8 KB is assumed for an old-format backup unit)" : "")
          + ". Configured page size is " + ProcessPageSize.kibibytes()
          + " KB. Set youtrackdb.storage.diskCache.pageSize to the backup page size."
          + " Restart the process after you change the setting."
          + (recorded == 0
              ? " Do not set 8 unless the backup is known to come from an 8 KB process."
              : ""));
    }
  }

  /** Copies every selected unit into the prepared chain and validates the complete chain. */
  private static void copyAndValidateChain(PreparedBackupChain chain, List<String> ibuFiles,
      Function<String, InputStream> ibuInputStreamSupplier, @Nullable UUID uuidExpectedInBackup,
      @Nullable UnaryOperator<OutputStream> outputDecorator) throws IOException {
    var storageName = chain.storageName();
    UUID metadataUUID = null;
    Integer chainLayout = null;
    LogSequenceNumber lastLsn = null;
    long backupLastTxId = -1;

    for (var ibuFile : ibuFiles) {
      var tmpIBUFile = preparedCopyPath(storageName, chain.temporaryDirectory(), ibuFile);

      var isFullBackup = false;
      try (var ownedCopyStream = Files.newOutputStream(tmpIBUFile, StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
        var copyStream = outputDecorator == null
            ? ownedCopyStream
            : outputDecorator.apply(ownedCopyStream);
        try (copyStream; var bufferedCopyStream = new BufferedOutputStream(copyStream)) {

          BackupUnitInspection inspection;
          try (var ibuStream = ibuInputStreamSupplier.apply(ibuFile)) {
            inspection = inspectBackupUnit(ibuFile, storageName,
                uuidExpectedInBackup, ibuStream, bufferedCopyStream);
          }

          // The two refusals below stay separate. A failed content check names broken content,
          // even when no expected database identifier can prove that the unit is removable.
          if (inspection.contentCheckFailed()) {
            throw new UnsupportedBackupException(storageName, "Backup unit file " + ibuFile
                + " contains invalid content, restore from this backup is impossible. "
                + inspection.detail());
          }
          if (inspection.classification() == BackupUnitClassification.UNCLASSIFIABLE) {
            throw new UnsupportedBackupException(storageName, "Backup unit file " + ibuFile
                + " carries no supported backup header, restore from this backup is impossible. "
                + inspection.detail());
          }
          var backupMetadata = inspection.metadata();
          requireBackupPageSize(backupMetadata.pageSizeKiB());
          var unitLayout = backupMetadata.semanticIdentity().storageLayoutVersion();
          if (chainLayout == null) {
            chainLayout = unitLayout;
          } else if (chainLayout != unitLayout) {
            throw new UnsupportedBackupException(storageName,
                "Backup units carry different storage layout versions, restore is impossible.");
          }
          if (metadataUUID == null) {
            metadataUUID = backupMetadata.databaseId;
          } else if (!metadataUUID.equals(backupMetadata.databaseId)) {
            throw new DatabaseException(storageName, "Backup unit files from different databases "
                + "cannot be restored in the same database.");
          }

          if (lastLsn != null) {
            if (backupMetadata.startLsn == null) {
              throw new DatabaseException(storageName,
                  "There are two full backups in the backup, restore is impossible. ");
            }

            if (!backupMetadata.startLsn.equals(lastLsn)) {
              throw new DatabaseException(
                  "Backup files are not contiguous, some changes are missing, restore is impossible.");
            }
          }

          isFullBackup = backupMetadata.startLsn == null;
          lastLsn = backupMetadata.endLsn;
          if (backupMetadata.lastTxId > backupLastTxId) {
            backupLastTxId = backupMetadata.lastTxId;
          }
        }
      }

      chain.addUnit(tmpIBUFile, isFullBackup);
    }

    if (chain.units().isEmpty()) {
      throw new DatabaseException(storageName, "No backup unit files found in the backup.");
    }
    var firstBackupUnit = chain.units().getFirst();
    if (!firstBackupUnit.rightBoolean()) {
      throw new DatabaseException(storageName,
          "Full backup file is absent in the backup, restore is "
              + "impossible.");
    }
    chain.completePreparation(backupLastTxId, StorageFormat.resolveBackupLayout(chainLayout));
  }

  /**
   * Replays one prepared backup chain into this target and activates the target.
   *
   * <p>The caller prepared and validated every copy of the chain before this method runs. This
   * method therefore performs no source selection and no further copy. The replay consumes the
   * prepared copies alone, so a change of the source after the preparation never reaches this
   * target.
   *
   * <p>The existing final checks follow the replay. The restored content validation, the
   * durability barrier, and the activation keep their existing order and their existing scope.
   */
  @Override
  public void restoreFromPreparedBackupChain(PreparedBackupChain chain) {
    try {
      checkRequiredForceFailureAtAdmission();
      restorePreparedBackupChainWithStateLock(chain);
    } catch (Throwable failure) {
      // This also covers a failure to acquire the write lock or to release it.
      retireRecordCacheForRestore();
      throw failure;
    }
  }

  private void restorePreparedBackupChainWithStateLock(PreparedBackupChain chain) {
    stateLock.writeLock().lock();
    try {
      // A force may have failed during backup preparation. The state lock excludes other
      // required forces from this check through the start of restore preparation.
      checkRequiredForceFailureAtAdmission();
      chain.checkPageSize(configuration == null ? null : configuration.getContextConfiguration());
      final var aesKeyEncoded =
          configuration
              .getContextConfiguration()
              .getValueAsString(GlobalConfiguration.STORAGE_ENCRYPTION_KEY);
      final var aesKey =
          aesKeyEncoded == null ? null : Base64.getDecoder().decode(aesKeyEncoded);

      if (aesKey != null && aesKey.length != 16 && aesKey.length != 24 && aesKey.length != 32) {
        throw new InvalidStorageEncryptionKeyException(name,
            "Invalid length of the encryption key, provided size is " + aesKey.length);
      }

      if (chain.sourceFormat() != getStorageFormat()) {
        throw new UnsupportedBackupException(name,
            "Cannot restore storage layout version " + chain.sourceFormat().layoutVersion()
                + " in place into target layout version " + getStorageFormat().layoutVersion());
      }

      // Lookups do not take the state lock. Detach old metadata before the first mutation.
      retireRecordCacheForRestore();
      restoreAdmittedBackupChain(chain, aesKey);
    } catch (IOException e) {
      throw BaseException.wrapException(
          new StorageException(name, "Error during restore from backup"), e, name);
    } finally {
      // A rejected restore still clears the old generation. After replay, this also clears
      // markers that readers can place without taking the state lock.
      retireRecordCacheForRestore();
      stateLock.writeLock().unlock();
    }
  }

  private void restoreAdmittedBackupChain(PreparedBackupChain chain, byte[] aesKey)
      throws IOException {
    // A restored image never shares its storage lineage with the backup source. A storage
    // lineage is the identifier of the ancestry of one storage image. The production restore
    // path creates a fresh target. The birth publication of that fresh target already
    // generates a random storage identity and a random storage lineage. The call below is
    // therefore a no-operation for the production restore path, because the target already
    // carries the restore-in-progress lifecycle state. The call serves an in-place restore
    // into an already active storage, which only a test performs today.
    if (bootstrapSnapshot.state() == StorageBootstrapMetadata.State.ACTIVE
        && writeCache.usesLogicalPageFiles()
        && writeCache instanceof WOWCache cache) {
      cache.prepareForInPlaceRestore();
    }
    beginLineageReplacement();
    // Keep the target's open-time setting. No proof survives a lineage replacement.
    clearPureAdditionRanges();
    var result = preprocessingIncrementalRestore();
    for (var ibuFilePair : chain.units()) {
      var ibuPath = ibuFilePair.left();

      try (var inputStream = Files.newInputStream(ibuPath)) {
        try (var bufferedInputStream = new BufferedInputStream(inputStream)) {
          var isFullBackup = ibuFilePair.rightBoolean();
          restoreFromIncrementalBackup(
              result.charset,
              result.locale,
              result.contextConfiguration,
              aesKey,
              bufferedInputStream,
              isFullBackup);
        }
      }
    }

    var backupLastTxId = chain.lastTxId();
    if (backupLastTxId >= 0 && backupLastTxId >= getIdGen().getLastId()) {
      getIdGen().advanceToAtLeast(
          requireUsableOperationIdFloor(backupLastTxId, "backup restore"));
    }

    postProcessIncrementalRestore(result.contextConfiguration);
    // Track 24 restore order. The restore target reaches the active lifecycle state only
    // after the validation of the restored content and after the durability barrier over
    // that content. A failed validation therefore leaves the restore-in-progress state, and
    // the destructive restart entry accepts that state.
    validateRestoredContent(chain.sourceFormat());
    barrierWhileCallerOwnsStateLock();
    // Capture after the barrier because histogram and index flushing can issue operations.
    activateRestoredBootstrapSnapshot();
    dropStaleIndexLifecycles();
  }

  /**
   * Adopts a fresh storage lineage for an in-place restore into an already active storage.
   *
   * <p>A storage lineage is the identifier of the ancestry of one storage image. A restored image
   * never shares its storage lineage with the backup source. An in-place restore therefore
   * replaces the lineage of the target before the first content write.
   *
   * <p>This method performs no work for a target that already carries the restore-in-progress
   * lifecycle state. The production restore path creates a fresh target. The birth publication of
   * that fresh target already generated a random storage identity and a random storage lineage.
   * That fresh target therefore needs no replacement.
   *
   * <p>The production fresh target keeps its pending floor here. Restore activation publishes the
   * post-barrier generator high-water mark, and every later disk open consumes that durable floor.
   */
  void beginLineageReplacement() {
    try {
      var current = java.util.Objects.requireNonNull(bootstrapSnapshot, "bootstrapSnapshot");
      var pending = bootstrapMetadata().beginLineageReplacement(
          current, new LineageFloorAdoption(current.format(), current.sequenceFloor()));
      bootstrapSnapshot = pending;
    } catch (IOException exception) {
      throw BaseException.wrapException(
          new StorageException(name, "Cannot publish the storage restore authority"),
          exception,
          name);
    }
  }

  private IncrementalRestorePreprocessingResult preprocessingIncrementalRestore()
      throws IOException {
    final var contextConfiguration = configuration.getContextConfiguration();
    final var charset = configuration.getCharset();
    final var locale = configuration.getLocaleInstance();

    atomicOperationsManager.executeInsideAtomicOperation(
        atomicOperation -> {
          closeCollections();
          closeIndexes(atomicOperation);
          ((CollectionBasedStorageConfiguration) configuration).close(atomicOperation);
        });

    atomicOperationsManager.getBTreeFileStates().clear();
    configuration = null;

    return new IncrementalRestorePreprocessingResult(contextConfiguration, charset, locale);
  }

  /**
   * Validates the restored content before the activation of this restore target.
   *
   * <p>The validation covers two durable values of the restored image. The first value is the
   * storage layout version of the restored storage configuration. The storage layout version is
   * the version of the on-disk storage layout. The second value is the genesis marker. The genesis
   * marker is the durable property that records a finished genesis.
   *
   * <p>A failed validation leaves this target in the restore-in-progress lifecycle state, because
   * the activation follows this method.
   */
  private void validateRestoredContent(StorageFormat sourceFormat) throws IOException {
    final var restoredConfiguration = (CollectionBasedStorageConfiguration) configuration;
    final var restoredLayoutVersion =
        atomicOperationsManager.calculateInsideAtomicOperation(restoredConfiguration::getVersion);
    validateRestoredStorageLayoutVersion(name, restoredLayoutVersion, sourceFormat);
    validateRestoredGenesisMarker(
        name, restoredConfiguration.getProperty(SharedContext.GENESIS_COMPLETED_PROPERTY));
  }

  /**
   * Rejects a restored configuration layout that differs from the admitted source.
   *
   * <p>The refusal keeps the target
   * in the restore-in-progress lifecycle state. A drop discards that target and reports success.
   *
   * <p>This check is defense in depth. The configuration load of the restore reads the same value
   * earlier. That load reports the named inconsistent-metadata result for a disagreement. A real
   * backup with conflicting configuration therefore never reaches this check. This still guards the
   * case of a configuration load that stops comparing that value.
   */
  static void validateRestoredStorageLayoutVersion(String storageName, int restoredLayoutVersion,
      StorageFormat sourceFormat) {
    if (restoredLayoutVersion != sourceFormat.layoutVersion()) {
      throw new StorageException(
          storageName,
          "The restore of database '" + storageName + "' failed. "
              + StorageFormat.layoutVersionDisagreement("restored configuration",
                  restoredLayoutVersion, "admitted source", sourceFormat.layoutVersion())
              + " Drop database '" + storageName + "' to remove the unusable restore target.");
    }
  }

  /**
   * Rejects restored content without a set genesis marker.
   *
   * <p>The genesis marker is the durable property that records a finished genesis. A backup of an
   * incomplete database carries no such marker. The refusal keeps the target in the
   * restore-in-progress lifecycle state.
   */
  static void validateRestoredGenesisMarker(String storageName, String markerValue) {
    if (!Boolean.parseBoolean(markerValue)) {
      throw new StorageException(
          storageName,
          "The restore of database '"
              + storageName
              + "' failed. The backup content carries no genesis completion marker. The backup"
              + " therefore holds an incomplete database. Drop database '"
              + storageName
              + "' to remove the unusable restore target.");
    }
  }

  private void postProcessIncrementalRestore(ContextConfiguration contextConfiguration)
      throws IOException {
    if (writeCache.usesLogicalPageFiles()) {
      hydrateConfigurationFiles();
    }
    if (CollectionBasedStorageConfiguration.exists(writeCache)) {
      configuration = new CollectionBasedStorageConfiguration(this);
      atomicOperationsManager.executeInsideAtomicOperation(
          atomicOperation -> ((CollectionBasedStorageConfiguration) configuration)
              .load(contextConfiguration, atomicOperation));
    } else {
      configuration = new CollectionBasedStorageConfiguration(this);
      atomicOperationsManager.executeInsideAtomicOperation(
          atomicOperation -> ((CollectionBasedStorageConfiguration) configuration)
              .load(contextConfiguration, atomicOperation));
    }

    refreshRecordedMaxIndexKeySize(null);
    if (writeCache.usesLogicalPageFiles()) {
      atomicOperationsManager.executeInsideAtomicOperation(this::hydrateComponentFiles);
    }
    atomicOperationsManager.executeInsideAtomicOperation(this::seedComponentIds);
    atomicOperationsManager.executeInsideAtomicOperation(this::openCollections);
    linkCollectionsBTreeManager.close();

    atomicOperationsManager.executeInsideAtomicOperation(linkCollectionsBTreeManager::load);
    atomicOperationsManager.executeInsideAtomicOperation(this::openIndexes);

    flushAllData();

    // Recovery-time orphan-truncation pass on the incremental-restore path. Runs
    // post-flush (mirrors the open() entry point): running the truncate after
    // flushAllData() ensures writeCachePages cannot re-extend any in-scope file past
    // targetBytes via a dirty WAL-replay entry past the logical horizon, silently
    // re-creating the orphan the pass exists to remove.
    atomicOperationsManager.executeInsideAtomicOperation(this::truncateOrphansAfterRecovery);

    atomicOperationsManager.executeInsideAtomicOperation(this::generateDatabaseInstanceId);
  }

  private void restoreFromIncrementalBackup(
      final String charset,
      final Locale locale,
      final ContextConfiguration contextConfiguration,
      final byte[] aesKey,
      final InputStream inputStream,
      final boolean isFull)
      throws IOException {
    final List<String> currentFiles = new ArrayList<>(writeCache.files().keySet());
    final var bufferedInputStream = new BufferedInputStream(inputStream);
    final var zipInputStream =
        new ZipInputStream(bufferedInputStream, Charset.forName(charset));
    final var pageSize = writeCache.pageSize();

    ZipEntry zipEntry;
    LogSequenceNumber maxLsn = null;

    List<String> processedFiles = new ArrayList<>();
    if (isFull) {
      final var files = writeCache.files();
      for (var entry : files.entrySet()) {
        final var fileId = writeCache.fileIdByName(entry.getKey());

        assert entry.getValue().equals(fileId);
        readCache.deleteFile(fileId, writeCache);
      }
    }

    final var walTempDir = createWalTempDirectory();

    byte[] encryptionIv = null;
    byte[] walIv = null;

    entryLoop : while ((zipEntry = zipInputStream.getNextEntry()) != null) {
      switch (zipEntry.getName()) {
        case IV_NAME -> {
          walIv = restoreIv(zipInputStream);
          continue;
        }
        case ENCRYPTION_IV -> {
          encryptionIv = restoreEncryptionIv(zipInputStream);
          continue;
        }
        case CONF_ENTRY_NAME -> {
          replaceConfiguration(zipInputStream);

          continue;
        }
      }

      if (zipEntry.getName().equalsIgnoreCase("database_instance.uuid")) {
        continue;
      }

      if (zipEntry.getName().equals(CONF_UTF_8_ENTRY_NAME)) {
        replaceConfiguration(zipInputStream);

        continue;
      }

      if (zipEntry
          .getName()
          .toLowerCase(locale)
          .endsWith(CASDiskWriteAheadLog.WAL_SEGMENT_EXTENSION)) {
        final var walName = zipEntry.getName();
        final var segmentIndex =
            walName.lastIndexOf(
                '.',
                walName.length() - CASDiskWriteAheadLog.WAL_SEGMENT_EXTENSION.length() - 1);
        if (segmentIndex < 0) {
          throw new IllegalStateException("Can not find index of WAL segment");
        }

        addFileToDirectory(
            contextConfiguration.getValueAsString(ContextConfiguration.WAL_BASE_NAME,
                ContextConfiguration.WAL_DEFAULT_NAME) + walName.substring(segmentIndex),
            zipInputStream, walTempDir);
        continue;
      }

      if (aesKey != null && encryptionIv == null) {
        throw new SecurityException(name, "IV can not be null if encryption key is provided");
      }

      final var binaryFileId = new byte[LongSerializer.LONG_SIZE];
      IOUtils.readFully(zipInputStream, binaryFileId, 0, binaryFileId.length);

      final var expectedFileId = LongSerializer.deserializeLiteral(binaryFileId, 0);
      long fileId;

      var rootDirectory = storagePath;
      var zipEntryPath = rootDirectory.resolve(zipEntry.getName()).normalize();

      if (!zipEntryPath.startsWith(rootDirectory)) {
        throw new IllegalStateException("Bad zip entry " + zipEntry.getName());
      }
      if (!zipEntryPath.getParent().equals(rootDirectory)) {
        throw new IllegalStateException("Bad zip entry " + zipEntry.getName());
      }

      var fileName = zipEntryPath.getFileName().toString();
      if (writeCache.usesLogicalPageFiles()) {
        // Create the file even if the entry has no pages. WAL replay can write its first page.
        if (isFull) {
          writeCache.resolveFullRestoreFile(fileName, expectedFileId);
        } else {
          writeCache.resolveRecoveryFile(fileName, expectedFileId, RecoveryFilePermission.RESTORE);
        }
        fileId = writeCache.externalFileId(writeCache.internalFileId(expectedFileId));
      } else if (!writeCache.exists(fileName)) {
        fileId = readCache.addFile(fileName, expectedFileId, writeCache);
      } else {
        fileId = writeCache.fileIdByName(fileName);
      }

      if (!writeCache.fileIdsAreEqual(expectedFileId, fileId)) {
        throw new StorageException(name,
            "Can not restore database from backup because expected and actual file ids are not the"
                + " same");
      }

      while (true) {
        final var data = new byte[pageSize + LongSerializer.LONG_SIZE];

        var rb = 0;

        while (rb < data.length) {
          final var b = zipInputStream.read(data, rb, data.length - rb);

          if (b == -1) {
            if (rb > 0) {
              throw new StorageException(name, "Can not read data from file " + fileName);
            } else {
              processedFiles.add(fileName);
              continue entryLoop;
            }
          }

          rb += b;
        }

        final var pageIndex = LongSerializer.deserializeNative(data, 0);

        if (aesKey != null) {
          doEncryptionDecryption(
              Cipher.DECRYPT_MODE, aesKey, expectedFileId, pageIndex, data, encryptionIv);
        }

        // loadOrAddForWrite is total on disk (delegates to WriteCache.loadOrAdd which
        // gap-fills intermediate pages between currentSize and the recorded pageIndex);
        // incremental-backup restore only runs on the disk engine, so the disk-engine
        // totality is sufficient here.
        final var cacheEntry =
            readCache.loadOrAddForWrite(fileId, pageIndex, writeCache, true, null);
        // Incremental-backup restore is disk-only by construction, so an -ea assert
        // is sufficient here; AtomicOperationBinaryTracking.commitChanges documents
        // why the in-memory-reachable site throws instead.
        assert cacheEntry != null
            : "readCache.loadOrAddForWrite returned null during incremental backup restore"
                + " for fileId=" + fileId + " pageIndex=" + pageIndex
                + "; WriteCache.loadOrAdd totality contract violated";

        try {
          final var buffer = cacheEntry.getCachePointer().getBuffer();
          assert buffer != null;
          final var backedUpPageLsn =
              DurablePage.getLogSequenceNumber(LongSerializer.LONG_SIZE, data);
          if (isFull) {
            buffer.put(0, data, LongSerializer.LONG_SIZE,
                data.length - LongSerializer.LONG_SIZE);

            if (maxLsn == null || maxLsn.compareTo(backedUpPageLsn) < 0) {
              maxLsn = backedUpPageLsn;
            }
          } else {
            final var currentPageLsn =
                DurablePage.getLogSequenceNumberFromPage(buffer);
            if (backedUpPageLsn.compareTo(currentPageLsn) > 0) {
              buffer.put(
                  0, data, LongSerializer.LONG_SIZE, data.length - LongSerializer.LONG_SIZE);

              if (maxLsn == null || maxLsn.compareTo(backedUpPageLsn) < 0) {
                maxLsn = backedUpPageLsn;
              }
            }
          }

        } finally {
          readCache.releaseFromWrite(cacheEntry, writeCache, true);
        }
      }
    }

    currentFiles.removeAll(processedFiles);

    for (var file : currentFiles) {
      if (writeCache.exists(file)) {
        final var fileId = writeCache.fileIdByName(file);
        readCache.deleteFile(fileId, writeCache);
      }
    }

    try (final var restoreLog =
        createWalFromIBUFiles(walTempDir, contextConfiguration, locale, walIv)) {
      if (restoreLog != null) {
        final var beginLsn = restoreLog.begin();
        restoreFrom(restoreLog, beginLsn);
      }
    }

    if (maxLsn != null && writeAheadLog != null) {
      writeAheadLog.moveLsnAfter(maxLsn);
    }

    FileUtils.deleteRecursively(walTempDir);
  }

  private byte[] restoreEncryptionIv(final ZipInputStream zipInputStream) throws IOException {
    final var iv = new byte[16];
    var read = 0;
    while (read < iv.length) {
      final var localRead = zipInputStream.read(iv, read, iv.length - read);

      if (localRead < 0) {
        throw new StorageException(name,
            "End of stream is reached but IV data were not completely read");
      }

      read += localRead;
    }

    return iv;
  }

  @Override
  public int getAbsoluteLinkBagCounter(RID ownerId, String fieldName, RID key) {
    throw new UnsupportedOperationException();
  }

  @Override
  public AbsoluteChange getLinkBagCounter(DatabaseSessionEmbedded session,
      RecordIdInternal identity,
      String fieldName, RID rid) {
    throw new UnsupportedOperationException();
  }

  private static void replaceConfiguration(ZipInputStream zipInputStream) throws IOException {
    var buffer = new byte[1024];

    var rb = 0;
    while (true) {
      final var b = zipInputStream.read(buffer, rb, buffer.length - rb);

      if (b == -1) {
        break;
      }

      rb += b;

      if (rb == buffer.length) {
        var oldBuffer = buffer;

        buffer = new byte[buffer.length << 1];
        System.arraycopy(oldBuffer, 0, buffer, 0, oldBuffer.length);
      }
    }
  }

  private static Cipher getCipherInstance() {
    try {
      return Cipher.getInstance(TRANSFORMATION);
    } catch (NoSuchAlgorithmException | NoSuchPaddingException e) {
      throw BaseException.wrapException(
          new SecurityException((String) null,
              "Implementation of encryption " + TRANSFORMATION + " is absent"),
          e, (String) null);
    }
  }

  private record IncrementalRestorePreprocessingResult(
      ContextConfiguration contextConfiguration,
      String charset,
      Locale locale) {

  }

  protected record BackupMetadata(int backupFormatVersion,
      UUID databaseId,
      int sequenceNumber,
      LogSequenceNumber startLsn,
      LogSequenceNumber endLsn,
      long lastTxId,
      BackupSemanticIdentity semanticIdentity,
      @Nullable BackupContinuity continuity,
      int pageSizeKiB) {

  }

  /** Converts the admitted head without changing tracker-then-generation ordering. */
  static ChangedPageTrackerBackup.Continuity toFacadeContinuity(BackupContinuity head) {
    return new ChangedPageTrackerBackup.Continuity(head.trackerId(), head.generationId());
  }

  @Nullable static BackupContinuity pairFor(ChangedPageTrackerBackup.Context context) {
    Objects.requireNonNull(context);
    if (context.outcome() == ChangedPageTrackerBackup.BeginOutcome.PENDING_SEAL) {
      return null;
    }
    var generation = context.durabilityCapable()
        ? context.consumedIdentifier() : context.lastCompletedIdentifier();
    return generation == null ? null
        : new BackupContinuity(context.trackerIdentifier(), generation);
  }

  /** Single-threaded request authority. The caller owns output, writer pause and exclusion. */
  static final class BackupRequestOwner {
    enum State {
      CREATED, BEGUN_NEW, BEGUN_PENDING, COMPLETED, ABANDONED, CLEANUP_FAILED
    }

    private final ChangedPageTracker tracker;
    @Nullable private ChangedPageTrackerBackup.Context context;
    private State state = State.CREATED;
    private boolean cleanupAttempted;
    private boolean selectedRead;

    BackupRequestOwner(ChangedPageTracker tracker) {
      this.tracker = Objects.requireNonNull(tracker);
    }

    State state() {
      return state;
    }

    ChangedPageTrackerBackup.Context begin(@Nullable BackupContinuity head, boolean capable) {
      require(state == State.CREATED);
      context = ChangedPageTrackerBackup.begin(tracker,
          head == null ? null : toFacadeContinuity(head), capable);
      state = context.outcome() == ChangedPageTrackerBackup.BeginOutcome.NEW_BOUNDARY
          ? State.BEGUN_NEW : State.BEGUN_PENDING;
      return context;
    }

    ChangedPageTrackerBackup.Status finish(Path path,
        ChangedPageTrackerBackup.CompletionFacts facts,
        ChangedPageTrackerBackup.CoverageSource source, Consumer<String> warningSink) {
      require(state == State.BEGUN_NEW || state == State.BEGUN_PENDING);
      ChangedPageTrackerBackup.Status status;
      if (context.sealHandle() == null) {
        status = ChangedPageTrackerBackup.Status.NO_BOUNDARY;
        state = State.ABANDONED;
      } else if (!context.durabilityCapable() || !facts.completeUnitDurable()) {
        // Keep this abandon condition aligned with ChangedPageTrackerBackup.complete.
        // Unconfirmed output merges its seal and cannot publish a new completion.
        // Selected durable output needs no fullRead gating. The facade checks eligible live
        // history at completion before it can publish trusted continuity.
        status = abandonOnce(null);
      } else {
        try {
          status = ChangedPageTrackerBackup.complete(tracker, context, path, facts, source);
        } catch (RuntimeException | Error primary) {
          abandonOnce(primary);
          throw primary;
        }
        state = State.COMPLETED;
      }
      // A returned facade outcome is terminal before any diagnostic can reenter this owner.
      try {
        String warning = switch (status) {
          case SAVED_CONTINUITY, MERGED_NOT_CONSUMED -> null;
          case NO_BOUNDARY -> "Backup has a pending seal. Continuity is absent.";
          case SAVED_UNTRUSTED -> "Backup completion saved untrusted history.";
          case SAVE_FAILED_INVALIDATED -> "Backup completion save failed. History invalidated.";
          case SAVE_FAILED_INVALIDATION_FAILED -> "Backup completion save and invalidation failed.";
          case COVERAGE_UNAVAILABLE ->
              "Backup completion coverage unavailable. History invalidated.";
          case COVERAGE_UNAVAILABLE_INVALIDATION_FAILED ->
              "Backup completion coverage and invalidation unavailable.";
        };
        if (warning != null) {
          warningSink.accept(warning);
        }
      } catch (RuntimeException | Error diagnosticFailure) {
        // Diagnostics cannot revoke a returned result or acquire cleanup authority again.
      }
      return status;
    }

    void abort(@Nullable Throwable primary) {
      if (context == null || cleanupAttempted || state == State.COMPLETED
          || state == State.ABANDONED || state == State.CLEANUP_FAILED) {
        return;
      }
      abandonOnce(primary);
    }

    private ChangedPageTrackerBackup.Status abandonOnce(@Nullable Throwable primary) {
      cleanupAttempted = true;
      try {
        var status = ChangedPageTrackerBackup.abandon(tracker, context);
        state = State.ABANDONED;
        return status;
      } catch (RuntimeException | Error cleanup) {
        state = State.CLEANUP_FAILED;
        if (primary == null) {
          throw cleanup;
        }
        if (primary != cleanup) {
          try {
            primary.addSuppressed(cleanup);
          } catch (RuntimeException | Error suppressionFailure) {
            // Preserve the original failure even when suppression is unavailable.
          }
        }
        return null;
      }
    }

    private void require(boolean allowed) {
      if (!allowed) {
        throw new IllegalStateException("Backup request is " + state);
      }
    }
  }

  /** The optional immutable pair from an admitted unit, not live tracker authority. */
  protected record BackupContinuity(UUID trackerId, UUID generationId) {

    protected BackupContinuity {
      java.util.Objects.requireNonNull(trackerId);
      java.util.Objects.requireNonNull(generationId);
    }
  }

  /**
   * Names the semantic database format and the creation completion evidence of one backup unit.
   *
   * <p>The feature format names the storage features of the backed-up database. The storage layout
   * version names the on-disk layout of that database. The creation completion evidence states
   * whether the creation of that database finished.
   */
  protected record BackupSemanticIdentity(int featureFormatVersion,
      int storageLayoutVersion,
      int creationEvidence) {

  }

  /** Names the three outcomes of one backup unit inspection. */
  enum BackupUnitClassification {
    /** The unit passes every header check and every content check. */
    SUPPORTED,
    /**
     * A version 3 to 7 unit carries this database's supported identity and fails its full hash.
     * The unit matches the source layout when supplied. Versions 6 and 7 also require a valid
     * continuity marker. Version 7 also requires a valid recorded page size.
     *
     * <p>Such a unit is incomplete output of an interrupted backup of this build. An incremental
     * backup removes such trailing output before the backup extends the chain.
     */
    RECOGNIZED_INCOMPLETE,
    /**
     * This build cannot classify the unit.
     *
     * <p>An unsupported header, a header of another build, and a header without accepted creation
     * completion evidence reach this outcome. A file name that disagrees with the header,
     * unreadable output, and a version 4 to 7 metadata checksum mismatch with a valid full hash
     * reach it as well. A version 7 unit with an invalid recorded page size is unclassifiable even
     * when its full hash fails. An incremental backup refuses such a unit and keeps it in place.
     * Such a unit can hold a valuable backup of another build.
     */
    UNCLASSIFIABLE
  }

  /**
   * Reports the outcome of one backup unit inspection.
   *
   * @param metadata the metadata of one supported unit, and null for every rejected unit
   * @param contentCheckFailed true when the stored full hash disagrees
   * @param detail one sentence that names the outcome for a log entry or a failure message
   */
  record BackupUnitInspection(BackupUnitClassification classification,
      @Nullable BackupMetadata metadata,
      boolean contentCheckFailed,
      String detail) {

  }

  /**
   * Reports the trailing header bytes of one read backup unit.
   *
   * @param header the trailing header bytes, and null when the read found no header
   * @param failureDetail one sentence that names the missing header, and null for one header
   */
  private record BackupUnitTrailer(@Nullable byte[] header, @Nullable String failureDetail) {

  }

  /**
   * Reports the inspection result of one existing backup chain.
   *
   * @param chainHead the metadata of the newest supported unit, and null for an empty chain
   * @param removableFiles every recognized incomplete unit above that head, newest first. The
   *     inspection of the complete chain precedes every removal of these units.
   */
  private record ChainExtension(@Nullable BackupMetadata chainHead,
      List<String> removableFiles) {

  }

  private static final class XXHashOutputStream extends ProxyOutputStream {

    private long byteCount;
    private final StreamingXXHash64 xxHash64 =
        XXHashFactory.fastestInstance().newStreamingHash64(XX_HASH_SEED);

    XXHashOutputStream(OutputStream out) {
      super(out);
    }

    @Override
    public void write(byte[] bts) throws IOException {
      xxHash64.update(bts, 0, bts.length);
      out.write(bts);
      byteCount += bts.length;
    }

    @Override
    public void write(byte[] bts, int st, int end) throws IOException {
      xxHash64.update(bts, st, end);
      out.write(bts, st, end);
      byteCount += end;
    }

    @Override
    public void write(int b) throws IOException {
      xxHash64.update(new byte[] {(byte) b}, 0, 1);
      out.write(b);
      byteCount++;
    }

    @Override
    public void close() throws IOException {
      xxHash64.close();
      super.close();
    }
  }

  private static final class IBUFileNamesComparator implements Comparator<String> {

    @Override
    public int compare(String firstIbuName, String secondIbuName) {
      var firstNameLastDashIndex = firstIbuName.lastIndexOf('-');
      if (firstNameLastDashIndex == -1) {
        throw new IllegalArgumentException("Invalid backup unit file name: " + firstIbuName);
      }
      var firstNameWithoutDbName = firstIbuName.substring(0, firstNameLastDashIndex);

      var secondNameLastDashIndex = secondIbuName.lastIndexOf('-');
      if (secondNameLastDashIndex == -1) {
        throw new IllegalArgumentException("Invalid backup unit file name: " + secondIbuName);
      }

      var secondNameWithoutDbName = secondIbuName.substring(0, secondNameLastDashIndex);
      return firstNameWithoutDbName.compareTo(secondNameWithoutDbName);
    }
  }

  private record IBULocalFileNamesSupplier(Path backupDirectory, String databaseName,
      String dbUUID) implements Supplier<Iterator<String>> {

    @Override
    public Iterator<String> get() {
      try (var filesStream = Files.list(backupDirectory)) {
        return filesStream.filter(path -> {
          if (Files.isDirectory(path)) {
            return false;
          }

          var fileName = path.getFileName().toString();
          return fileName.endsWith(IBU_EXTENSION) && fileName.startsWith(dbUUID);
        }).map(path -> path.getFileName().toString()).toList().iterator();
      } catch (IOException e) {
        throw BaseException.wrapException(new DatabaseException(databaseName,
            "Can not list backup unit files in directory '" + backupDirectory + "'"), e,
            databaseName);
      }
    }
  }

  /** Opens a local file channel so tests can count bytes read by the production supplier. */
  interface BackupChannelOpener {

    FileChannel open(Path path) throws IOException;
  }

  static record IBULocalFileInputStreamSupplier(Path backupDirectory,
      String databaseName, BackupChannelOpener channelOpener) implements
      Function<String, InputStream>, BackupTailReadCapability {

    IBULocalFileInputStreamSupplier(Path backupDirectory, String databaseName) {
      this(backupDirectory, databaseName, path -> FileChannel.open(path, StandardOpenOption.READ));
    }

    @Override
    public byte[] readBackupTail(String ibuFileName, int byteCount) throws IOException {
      try (var channel = channelOpener.open(backupDirectory.resolve(ibuFileName))) {
        return readLocalBackupTail(channel, byteCount);
      }
    }

    @Override
    public InputStream apply(String ibuFileName) {
      var ibuPath = backupDirectory.resolve(ibuFileName);
      try {
        return new BufferedInputStream(
            Files.newInputStream(backupDirectory.resolve(ibuFileName)));
      } catch (IOException e) {
        throw BaseException.wrapException(new DatabaseException(databaseName,
            "Can open backup unit file " + ibuPath + " to read it."), e, databaseName);
      }
    }
  }

  /** Reads no more than the requested bytes, even for a file shorter than the v4 tail. */
  static byte[] readLocalBackupTail(FileChannel channel, int byteCount) throws IOException {
    if (byteCount < 0) {
      throw new IllegalArgumentException("The tail byte count must not be negative.");
    }
    var size = channel.size();
    var length = (int) Math.min(size, byteCount);
    var buffer = ByteBuffer.allocate(length);
    var position = size - length;
    while (buffer.hasRemaining()) {
      var read = channel.read(buffer, position);
      if (read < 0) {
        throw new IOException("Backup unit ended before its requested tail could be read.");
      }
      if (read == 0) {
        throw new IOException("Backup unit tail read made no progress.");
      }
      position += read;
    }
    return buffer.array();
  }

  private record IBULocalFileOutputStreamSupplier(Path backupDirectory,
      String databaseName) implements
      Function<String, OutputStream> {

    @Override
    public OutputStream apply(String ibuFileName) {
      var ibuPath = backupDirectory.resolve(ibuFileName);
      try {
        OutputStream os;
        var fileChannel = FileChannel.open(ibuPath, StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE);
        try {
          os = Channels.newOutputStream(fileChannel);
        } catch (Exception e) {
          fileChannel.close();
          throw e;
        }
        return new LocalBackupOutputStream(os, fileChannel, backupDirectory);
      } catch (IOException e) {
        throw BaseException.wrapException(
            new DatabaseException(databaseName,
                "Can create new backup unit file " + ibuPath + " ."),
            e, databaseName);
      }
    }
  }

  private static final class LocalBackupOutputStream extends ProxyOutputStream
      implements BackupForceCapability {

    private final FileChannel channel;
    private final Path backupDirectory;

    private LocalBackupOutputStream(OutputStream output, FileChannel channel,
        Path backupDirectory) {
      super(output);
      this.channel = channel;
      this.backupDirectory = backupDirectory;
    }

    @Override
    public void forceBackupData() throws IOException {
      flush();
      channel.force(true);
    }

    @Override
    public void close() throws IOException {
      try {
        forceBackupData();
      } catch (IOException | RuntimeException | Error forceFailure) {
        try {
          super.close();
        } catch (IOException | RuntimeException | Error closeFailure) {
          if (forceFailure != closeFailure) {
            forceFailure.addSuppressed(closeFailure);
          }
        }
        throw forceFailure;
      }
      super.close();
      // Directory synchronization makes the new file name durable where supported.
      try (var directoryChannel = FileChannel.open(backupDirectory)) {
        directoryChannel.force(true);
      } catch (IOException ignored) {
        // Directory synchronization is not supported on every file system.
      }
    }
  }

  private record IBULocalFileRemover(Path backupDirectory, String databaseName) implements
      Consumer<String> {

    @Override
    public void accept(String ibuFileName) {
      try {
        var ibuFilePath = backupDirectory.resolve(ibuFileName);
        Files.deleteIfExists(ibuFilePath);
        LogManager.instance().info(this, "Deleted backup unit file " + ibuFilePath);

        //trying to fsync directory changes making it visible to other processes
        try (var directoryChannel = FileChannel.open(backupDirectory)) {
          directoryChannel.force(true);
        } catch (IOException ignored) {
          //ignore if attempt is failed.
        }

      } catch (IOException e) {
        throw BaseException.wrapException(new DatabaseException(databaseName,
            "Can not delete backup unit file " + ibuFileName + " ."), e, databaseName);
      }
    }
  }
}
