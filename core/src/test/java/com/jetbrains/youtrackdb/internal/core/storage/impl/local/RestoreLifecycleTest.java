package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.types.ModifiableBoolean;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseLifecycleListener;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SharedContext;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.UnsupportedBackupException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPage;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionStateV2;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.disk.BackupUnitFiles;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.BootstrapMetadataTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.FeatureFormatIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.ProcessPageSize;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageAdmissionException;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageBootstrapMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageLineageIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.WalTestUtils;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AbstractPageWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileCreatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileTruncatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.OperationUnitBodyRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.TestPageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.UpdatePageRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALPageChangesPortion;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.CASWALPage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.WriteableWALRecord;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import javax.annotation.Nonnull;
import org.apache.commons.collections4.IteratorUtils;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Covers the restore order and the destructive restart entry of Track 24.
 *
 * <p>Restore creates the restore target without genesis and without activation. Genesis is the
 * creation of the initial database metadata. Genesis creates the schema, the index manager, the
 * index statistics, and the default users. A destructive restart is the full deletion of an
 * interrupted restore target and a fresh restore of the same backup.
 *
 * <p>Storage admission is the decision that accepts an existing storage image for use. Admission
 * reports one named reason for every rejected image. The lifecycle state of a restore target is
 * therefore observable through the admission reason of that target.
 *
 * <p>Each test of this class states one scenario and one expected outcome in its own comment.
 */
public class RestoreLifecycleTest {

  private static final String ADMIN = "admin";
  private static final String PASSWORD = "adminpwd";
  private static final String RECORD_CLASS = "RestoredClass";
  private static final String SOURCE = "restoreSource";
  private static final String UNUSABLE_SOURCE = "unusableRestoreSource";
  // Scope the temporary-chain oracle to this test instance, including across JVMs.
  private final String target = "restoreTarget-" + UUID.randomUUID();
  private static final FeatureFormatIdentity FEATURE_FORMAT = new FeatureFormatIdentity(1);

  private Path root;
  private Path databasesPath;
  private Path backupPath;
  private Path emptyBackupPath;
  private Path unusableBackupPath;
  private boolean unusableBackupCreated;

  @Before
  public void createDirectories() throws Exception {
    root = Files.createTempDirectory("restore-lifecycle-");
    databasesPath = Files.createDirectories(root.resolve("databases"));
    backupPath = Files.createDirectories(root.resolve("backup"));
    emptyBackupPath = Files.createDirectories(root.resolve("empty-backup"));
    unusableBackupPath = Files.createDirectories(root.resolve("unusable-backup"));
  }

  @After
  public void deleteDirectories() {
    FileUtils.deleteRecursively(root.toFile());
  }

  /**
   * No restore target exists while the restore reads its source, and the finished target is
   * active.
   *
   * <p>The restore prepares and validates the complete backup chain before any change of the
   * target. The scenario probes the target directory from inside the read of every backup file.
   * The expected outcome has three parts. No probe sees a target directory, which proves that
   * every source read precedes the target creation. The finished restore leaves an accepted image,
   * which proves the active lifecycle state. The restored database opens and carries the content
   * of the backup.
   */
  @Test
  public void restoreCreatesNoTargetBeforeSourceValidationAndActivatesAfterward()
      throws Exception {
    createSourceDatabaseAndBackup();
    var observedTargets = new ArrayList<Boolean>();

    try (var youTrackDB = openManager()) {
      internalOf(youTrackDB).restore(
          target,
          this::backupFileNames,
          fileName -> {
            observedTargets.add(Files.exists(databasesPath.resolve(target)));
            return openBackupFile(fileName);
          },
          null,
          null);

      assertFalse("the restore must read at least one backup file", observedTargets.isEmpty());
      for (var targetExists : observedTargets) {
        assertFalse(
            "no source read may follow the creation of the restore target", targetExists);
      }
      assertNull(
          "the finished restore must publish the active lifecycle state",
          admissionReasonOf(target));
    }

    try (var youTrackDB = openManager();
        var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
      assertTrue(
          "the restored database must carry the content of the backup",
          session.getMetadata().getSchema().existsClass(RECORD_CLASS));
    }
  }

  /** A restored configuration replaces the target's created limit before indexes reopen. */
  @Test
  public void restorePublishesTheBackedUpKeyLimitInsteadOfTheTargetCreationLimit()
      throws Exception {
    try (var youTrackDB = openManager()) {
      createSourceDatabase(youTrackDB);
      var source = storageOf(youTrackDB, SOURCE);
      assertTrue(source.getRecordedMaxIndexKeySize() > 0);
      var configuration = (CollectionBasedStorageConfiguration) source.configuration;
      source.getAtomicOperationsManager().executeInsideAtomicOperation(
          op -> configuration.setMaxKeySize(op, -1));
      assertNotNull(source.fullBackup(backupPath));
      internalOf(youTrackDB).restore(target, backupPath.toString(), null, null);
      assertEquals(-1, storageOf(youTrackDB, target).getRecordedMaxIndexKeySize());
      try (var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
        assertEquals(-1,
            ((DatabaseSessionEmbedded) session).getStorage().getRecordedMaxIndexKeySize());
      }
    }
    try (var youTrackDB = openManager();
        var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
      assertEquals(-1,
          ((DatabaseSessionEmbedded) session).getStorage().getRecordedMaxIndexKeySize());
    }
  }

  /**
   * A restore without any backup content creates no target at all.
   *
   * <p>The chain validation of the restore refuses an empty source before any target change. The
   * scenario restores from an empty backup directory. The expected outcome has two parts. The
   * restore reports a failure. No database and no directory of the target name exist afterwards.
   */
  @Test
  public void restoreWithoutBackupContentCreatesNoTarget() throws Exception {
    try (var youTrackDB = openManager()) {
      assertThrows(
          RuntimeException.class,
          () -> internalOf(youTrackDB).restore(target, emptyBackupPath.toString(), null, null));

      assertFalse("the refused restore must create no database", youTrackDB.exists(target));
    }
    assertFalse(
        "the refused restore must create no directory",
        Files.exists(databasesPath.resolve(target)));
  }

  /**
   * A restore of a truncated source creates no target at all.
   *
   * <p>A truncated unit holds no valid hash code, so the chain validation refuses that unit before
   * any target change. The scenario truncates the stream of every backup file. The expected
   * outcome has two parts. The restore reports a failure. No directory of the target name exists
   * afterwards.
   */
  @Test
  public void restoreOfTruncatedSourceCreatesNoTarget() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      assertThrows(
          RuntimeException.class,
          () -> internalOf(youTrackDB).restore(
              target,
              this::backupFileNames,
              this::openTruncatedBackupFile,
              null,
              null));

      assertFalse("the refused restore must create no database", youTrackDB.exists(target));
    }
    assertFalse(
        "the refused restore must create no directory",
        Files.exists(databasesPath.resolve(target)));
  }

  /**
   * A failure inside the replay leaves the target in the restore-in-progress state.
   *
   * <p>The scenario restores one admitted chain whose content carries an unsupported storage
   * layout version. The chain passes admission, so the replay starts and then fails.
   *
   * <p>The expected outcome has four parts. The restore reports a failure. The target stays
   * visible and reports the interrupted-restore reason. An open of the target repeats that same
   * rejection. No temporary directory of the failed request survives, because the request owns
   * its prepared copies until the request ends.
   */
  @Test
  public void replayFailureLeavesRestoreInProgressTarget() throws Exception {
    var temporaryDirectoriesBefore = temporaryChainDirectories();

    try (var youTrackDB = openManager()) {
      interruptRestoreOfTarget(youTrackDB);

      assertEquals(
          "the failed replay must remove every prepared copy",
          temporaryDirectoriesBefore,
          temporaryChainDirectories());

      assertTrue("the interrupted restore target must stay visible", youTrackDB.exists(target));
      assertEquals(
          StorageAdmissionException.Reason.INTERRUPTED_RESTORE, admissionReasonOf(target));
      var openFailure =
          assertThrows(RuntimeException.class, () -> youTrackDB.open(target, ADMIN, PASSWORD));
      assertEquals(
          "an open must reject the interrupted restore target",
          StorageAdmissionException.Reason.INTERRUPTED_RESTORE,
          admissionReason(openFailure));
    }
  }

  /**
   * A backup of a database without a finished creation never reaches any target.
   *
   * <p>The genesis marker is the durable property that records a finished genesis. Every backup
   * header carries the creation completion evidence of its source database. The scenario clears
   * that marker in the source database, takes a backup, and restores that backup.
   *
   * <p>The expected outcome has three parts. The restore names the missing creation completion
   * evidence. No directory of the target name exists afterwards. The source database keeps every
   * file.
   */
  @Test
  public void restoreOfBackupWithoutCreationEvidenceCreatesNoTarget() throws Exception {
    try (var youTrackDB = openManager()) {
      createSourceDatabase(youTrackDB);
      storageOf(youTrackDB, SOURCE).setProperty(SharedContext.GENESIS_COMPLETED_PROPERTY, "false");
      storageOf(youTrackDB, SOURCE).fullBackup(backupPath);
    }

    try (var youTrackDB = openManager()) {
      var failure =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB).restore(target, backupPath.toString(), null, null));

      assertTrue(
          "the failure must name the missing creation completion evidence, saw: "
              + rootMessage(failure),
          rootMessage(failure).contains("no accepted creation completion evidence"));
      assertFalse("the refused restore must create no database", youTrackDB.exists(target));
    }
    assertFalse(
        "the refused restore must create no directory",
        Files.exists(databasesPath.resolve(target)));
    assertFalse(
        "the source database must keep every file",
        entryNames(databasesPath.resolve(SOURCE)).isEmpty());
  }

  /**
   * A backup of an unsupported storage layout version stays discardable.
   *
   * <p>The storage layout version is the version of the on-disk storage layout. The scenario
   * rewrites that version in the source database, takes a backup, and restores that backup. The
   * expected outcome has four parts. The restore reports a failure. The destructive restart
   * repeats that same failure and names the disagreeing storage layout versions, so the restart
   * alone cannot clear the target. The refused restart leaves the restore-in-progress state. A
   * drop discards the target and reports success.
   *
   * <p>The reachable refusal comes from the layout consistency check of the configuration load.
   * That load runs inside the restore, before the restore validation of the restored content.
   */
  @Test
  public void restoreOfUnsupportedStorageLayoutVersionStaysDiscardable() throws Exception {
    try (var youTrackDB = openManager()) {
      createSourceDatabase(youTrackDB);
      var storage = storageOf(youTrackDB, SOURCE);
      var configuration = (CollectionBasedStorageConfiguration) storage.configuration;
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(
          atomicOperation -> configuration.updateVersionForTesting(atomicOperation, 23));
      storage.fullBackup(backupPath);
    }

    try (var youTrackDB = openManager()) {
      assertThrows(
          RuntimeException.class,
          () -> internalOf(youTrackDB).restore(target, backupPath.toString(), null, null));
      assertEquals(
          StorageAdmissionException.Reason.INTERRUPTED_RESTORE, admissionReasonOf(target));

      var restartFailure =
          assertThrows(
              "the destructive restart must repeat the failure of the unusable backup",
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore(target, backupPath.toString(), null, null));
      assertTrue(
          "the restart must name the unsupported layout version of the backup, saw: "
              + rootMessage(restartFailure),
          rootMessage(restartFailure)
              .contains("The storage configuration reports storage layout version 23"));
      assertEquals(
          "the repeated restart must leave the restore-in-progress state",
          StorageAdmissionException.Reason.INTERRUPTED_RESTORE,
          admissionReasonOf(target));

      youTrackDB.drop(target);
      assertFalse("the drop must discard the unusable restore target", youTrackDB.exists(target));
    }
  }

  /**
   * The destructive restart deletes an interrupted restore target and restores the backup.
   *
   * <p>The scenario interrupts one restore and then restarts that restore with a complete backup.
   * The expected outcome has two parts. The restart leaves an accepted image, which proves the
   * active lifecycle state. The restarted database opens and carries the content of the backup.
   */
  @Test
  public void restartDeletesInterruptedTargetAndRestoresTheBackup() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      interruptRestoreOfTarget(youTrackDB);

      internalOf(youTrackDB).restartInterruptedRestore(target, backupPath.toString(), null, null);

      assertNull("the restart must publish the active lifecycle state", admissionReasonOf(target));
      try (var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
        assertTrue(
            "the restarted database must carry the content of the backup",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * The destructive restart refuses a healthy database and deletes nothing.
   *
   * <p>The scenario restarts the restore of a healthy database. The expected outcome has two
   * parts. The restart names the reason for a target that is no interrupted restore. The healthy
   * database still opens and still carries its own content.
   */
  @Test
  public void restartRefusesHealthyDatabaseAndKeepsEveryFile() throws Exception {
    try (var youTrackDB = openManager()) {
      createSourceDatabase(youTrackDB);
      storageOf(youTrackDB, SOURCE).fullBackup(backupPath);

      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore(SOURCE, backupPath.toString(), null, null));

      assertEquals(
          "the restart must refuse an active target by name",
          StorageAdmissionException.Reason.RESTART_TARGET_NOT_RESTORE_IN_PROGRESS,
          admissionReason(refusal));
      try (var session = youTrackDB.open(SOURCE, ADMIN, PASSWORD)) {
        assertTrue(
            "the refused database must keep its own content",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * The destructive restart refuses an interrupted storage birth and deletes nothing.
   *
   * <p>The scenario publishes one birth record without any further creation step, which is the
   * residue of an interrupted creation. The expected outcome has two parts. The restart names the
   * interrupted-birth reason, which a drop tolerates. The bootstrap authority artifact survives
   * the refusal.
   */
  @Test
  public void restartRefusesInterruptedBirthTarget() throws Exception {
    createSourceDatabaseAndBackup();
    var birthDirectory = Files.createDirectories(databasesPath.resolve("birthResidue"));
    new StorageBootstrapMetadata(birthDirectory, FEATURE_FORMAT)
        .createBirth(StorageIdentity.random(), StorageLineageIdentity.random());

    try (var youTrackDB = openManager()) {
      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore(
                      "birthResidue", backupPath.toString(), null, null));

      assertEquals(
          StorageAdmissionException.Reason.INTERRUPTED_BIRTH, admissionReason(refusal));
      assertFalse(
          "the refused image must keep its bootstrap authority artifact",
          bootstrapArtifactNames(birthDirectory).isEmpty());
    }
  }

  /**
   * The destructive restart accepts the residue of a crash inside an earlier restart deletion.
   *
   * <p>The deletion of a restart removes every content file first and every authority copy last,
   * and the deletion keeps the authority lock file. A crash in the tail of that deletion
   * therefore leaves one directory whose only entry is the authority lock file. The scenario
   * builds exactly that shape. The expected outcome has two parts. The restart accepts that
   * residue. The restarted database opens and carries the content of the backup.
   */
  @Test
  public void restartAcceptsResidueOfInterruptedDeletion() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      interruptRestoreOfTarget(youTrackDB);
    }
    deleteEveryEntryExceptTheAuthorityLockFile(databasesPath.resolve(target));

    try (var youTrackDB = openManager()) {
      internalOf(youTrackDB).restartInterruptedRestore(target, backupPath.toString(), null, null);

      assertNull("the restart must publish the active lifecycle state", admissionReasonOf(target));
      try (var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
        assertTrue(
            "the restarted database must carry the content of the backup",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * The destructive restart refuses a directory without any bootstrap authority artifact.
   *
   * <p>A bootstrap authority record names one storage identity, one storage lineage, and one
   * lifecycle state. A database of an earlier format holds real content and no such record. The
   * scenario names such a directory in a restart. The expected outcome has three parts. The
   * restart refuses the target with the missing-record reason. Every content file survives the
   * refusal. The refusal creates no bootstrap authority artifact.
   */
  @Test
  public void restartRefusesDirectoryWithoutAuthorityRecordAndKeepsEveryFile() throws Exception {
    createSourceDatabaseAndBackup();
    var earlierFormatDirectory = Files.createDirectories(databasesPath.resolve("earlierFormat"));
    Files.writeString(earlierFormatDirectory.resolve("database.ocf"), "payload");
    Files.writeString(earlierFormatDirectory.resolve("config.bd"), "payload");

    try (var youTrackDB = openManager()) {
      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore(
                      "earlierFormat", backupPath.toString(), null, null));

      assertEquals(
          "the restart must refuse a target without any readable authority record",
          StorageAdmissionException.Reason.AUTHORITY_MISSING,
          admissionReason(refusal));
    }

    assertEquals(
        "the refused directory must keep every file",
        List.of("config.bd", "database.ocf"),
        entryNames(earlierFormatDirectory));
  }

  /**
   * The destructive restart refuses a directory that holds content and one authority lock file.
   *
   * <p>The authority lock file is the durable file that gives mutual exclusion over the authority
   * copies. A directory that holds that lock file and content files carries no readable authority
   * record, so the directory can hold a database of an earlier format. The scenario names such a
   * directory in a restart. The expected outcome has two parts. The restart refuses the target
   * with the interrupted-birth reason. Every content file survives the refusal.
   */
  @Test
  public void restartRefusesContentWithLockFileAndKeepsEveryFile() throws Exception {
    createSourceDatabaseAndBackup();
    var residueDirectory = Files.createDirectories(databasesPath.resolve("lockedResidue"));
    Files.writeString(residueDirectory.resolve("database.ocf"), "payload");
    Files.createFile(residueDirectory.resolve("storage-bootstrap.bsml"));

    try (var youTrackDB = openManager()) {
      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore("lockedResidue", backupPath.toString(), null, null));

      assertEquals(
          "the restart must refuse content without any readable authority record",
          StorageAdmissionException.Reason.INTERRUPTED_BIRTH,
          admissionReason(refusal));
    }

    assertEquals(
        "the refused directory must keep every file",
        List.of("database.ocf", "storage-bootstrap.bsml"),
        entryNames(residueDirectory));
  }

  /**
   * The destructive restart refuses a database name that escapes the databases directory.
   *
   * <p>The name of a single dot resolves to the databases directory itself. A deletion of that
   * target would destroy every database of the manager. The scenario names a single dot and a
   * double dot in two restarts. The expected outcome has two parts. Both restarts refuse the
   * name. The database directory of the source database survives both refusals.
   */
  @Test
  public void restartRefusesPathEscapingNameAndKeepsEveryDatabase() throws Exception {
    createSourceDatabaseAndBackup();
    var sourceEntriesBeforeRestart = entryNames(databasesPath.resolve(SOURCE));
    assertFalse("the source database must hold files", sourceEntriesBeforeRestart.isEmpty());

    try (var youTrackDB = openManager()) {
      for (var escapingName : List.of(".", "..")) {
        var refusal =
            assertThrows(
                "the restart must refuse the escaping name " + escapingName,
                RuntimeException.class,
                () -> internalOf(youTrackDB)
                    .restartInterruptedRestore(escapingName, backupPath.toString(), null, null));
        assertTrue(
            "the refusal must name the invalid database name, saw: " + rootMessage(refusal),
            rootMessage(refusal).contains("Invalid database name"));
      }
    }

    assertTrue("the databases directory must survive", Files.isDirectory(databasesPath));
    assertEquals(
        "the source database must keep every file",
        sourceEntriesBeforeRestart,
        entryNames(databasesPath.resolve(SOURCE)));
  }

  /**
   * The destructive restart refuses a reserved name prefix before any deletion.
   *
   * <p>The two reserved prefixes are the prefix for graph traversal names and the prefix for
   * server names. Both name checks of the restart use one lower-case rule, so an upper-case
   * spelling reaches the same refusal. The scenario names a directory with an upper-case reserved
   * prefix. The expected outcome has two parts. The restart refuses the name. The content file of
   * that directory survives the refusal.
   */
  @Test
  public void restartRefusesReservedNamePrefixBeforeAnyDeletion() throws Exception {
    createSourceDatabaseAndBackup();
    var reservedDirectory = Files.createDirectories(databasesPath.resolve("SERVERtarget"));
    Files.writeString(reservedDirectory.resolve("database.ocf"), "payload");

    try (var youTrackDB = openManager()) {
      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore("SERVERtarget", backupPath.toString(), null, null));

      assertTrue(
          "the refusal must name the reserved prefix, saw: " + rootMessage(refusal),
          rootMessage(refusal).contains("server"));
    }

    assertEquals(
        "the refused directory must keep every file",
        List.of("database.ocf"),
        entryNames(reservedDirectory));
  }

  /**
   * A refused destructive restart keeps every live session of the named database.
   *
   * <p>The acceptance check of the restart runs before the restart touches any in-memory state.
   * The scenario holds one open session of a healthy database and restarts that database. The
   * expected outcome has three parts. The restart refuses the healthy target. The held session
   * still reads its own content. The registered storage of that database survives the refusal.
   */
  @Test
  public void restartRefusalKeepsFilesAndLiveSession() throws Exception {
    try (var youTrackDB = openManager()) {
      createSourceDatabase(youTrackDB);
      storageOf(youTrackDB, SOURCE).fullBackup(backupPath);

      try (var liveSession = youTrackDB.open(SOURCE, ADMIN, PASSWORD)) {
        var registeredStorage = storageOf(youTrackDB, SOURCE);

        var refusal =
            assertThrows(
                RuntimeException.class,
                () -> internalOf(youTrackDB)
                    .restartInterruptedRestore(SOURCE, backupPath.toString(), null, null));

        assertEquals(
            "the restart must refuse an active target by name",
            StorageAdmissionException.Reason.RESTART_TARGET_NOT_RESTORE_IN_PROGRESS,
            admissionReason(refusal));
        assertTrue(
            "the live session must still read its own content",
            liveSession.getMetadata().getSchema().existsClass(RECORD_CLASS));
        assertEquals(
            "the refusal must keep the registered storage of the healthy database",
            registeredStorage,
            internalOf(youTrackDB).getStorage(SOURCE));
      }
    }
  }

  /**
   * The destructive restart excludes a concurrent creation of the same database name.
   *
   * <p>The restart holds one exclusion over the deletion and over the new restore. A creation
   * that runs between the deletion and the new restore would leave an empty active database under
   * the name of the restore target. The scenario runs one restart while a second thread creates
   * the same name in a loop.
   *
   * <p>The barrier of this test removes every vacuous pass. The restart starts only after the
   * competitor finished its first attempt. The test also counts the attempts of the competitor
   * during the restart, so a competitor that never ran fails this test.
   *
   * <p>The expected outcome has
   * three parts. The restart finishes. The competitor attempts at least one creation during the
   * restart. The database of that name carries the content of the backup, so no empty database
   * survived.
   */
  @Test(timeout = 300_000)
  public void restartExcludesAConcurrentCreationOfTheSameName() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      interruptRestoreOfTarget(youTrackDB);

      var competitorRuns = new java.util.concurrent.atomic.AtomicBoolean(true);
      var competitorAttempts = new AtomicInteger();
      var firstAttemptFinished = new java.util.concurrent.CountDownLatch(1);
      var competitor =
          new Thread(
              () -> {
                while (competitorRuns.get()) {
                  try {
                    youTrackDB.createIfNotExists(target, DatabaseType.DISK, ADMIN, PASSWORD, ADMIN);
                  } catch (RuntimeException expectedFailure) {
                    // Every refusal of the competing creation is expected. Only the final state
                    // of the database decides this test.
                  }
                  competitorAttempts.incrementAndGet();
                  firstAttemptFinished.countDown();
                }
              });
      competitor.start();
      // The restart starts after the first attempt of the competitor, so the competitor is
      // running when the exclusive part of the restart begins.
      assertTrue("the competitor must reach its first attempt",
          firstAttemptFinished.await(2, java.util.concurrent.TimeUnit.MINUTES));
      var attemptsBeforeRestart = competitorAttempts.get();
      try {
        internalOf(youTrackDB).restartInterruptedRestore(target, backupPath.toString(), null, null);
      } finally {
        competitorRuns.set(false);
        competitor.join();
      }

      assertTrue(
          "the competitor must attempt at least one creation during the restart",
          competitorAttempts.get() > attemptsBeforeRestart);
      try (var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
        assertTrue(
            "no empty database may survive the restart",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * The destructive restart refuses a symbolic link that carries a database name.
   *
   * <p>A symbolic link would redirect the deletion of the restart outside of the databases
   * directory. The scenario links one database name to a directory outside of the databases
   * directory. The expected outcome has two parts. The restart refuses the link. The content of
   * the linked directory survives the refusal.
   */
  @Test
  public void restartRefusesSymbolicLinkTargetAndKeepsTheLinkedContent() throws Exception {
    createSourceDatabaseAndBackup();
    var outsideDirectory = Files.createDirectories(root.resolve("outside"));
    var outsideFile = Files.writeString(outsideDirectory.resolve("precious.txt"), "payload");
    try {
      Files.createSymbolicLink(databasesPath.resolve("linkedTarget"), outsideDirectory);
    } catch (UnsupportedOperationException | IOException linksUnsupported) {
      org.junit.Assume.assumeNoException("symbolic links are unsupported", linksUnsupported);
    }

    try (var youTrackDB = openManager()) {
      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore("linkedTarget", backupPath.toString(), null, null));

      assertTrue(
          "the refusal must name the missing real directory, saw: " + rootMessage(refusal),
          rootMessage(refusal).contains("no real directory"));
    }

    assertTrue("the linked content must survive the refusal", Files.exists(outsideFile));
  }

  /**
   * Two opens of one unchanged image report the same admission reason.
   *
   * <p>An admission that creates the authority lock file would turn a directory without any
   * bootstrap authority artifact into birth residue. The second open would then report the
   * interrupted-birth reason and would advise a drop. The scenario opens one directory of an
   * earlier format twice. The expected outcome has two parts. Both opens report the
   * missing-record reason. The two opens create no bootstrap authority artifact.
   */
  @Test
  public void twoOpensOfOneUnchangedImageReportTheSameAdmissionReason() throws Exception {
    var earlierFormatDirectory = Files.createDirectories(databasesPath.resolve("earlierFormat"));
    Files.writeString(earlierFormatDirectory.resolve("database.ocf"), "payload");

    try (var youTrackDB = openManager()) {
      var firstFailure =
          assertThrows(
              RuntimeException.class,
              () -> youTrackDB.open("earlierFormat", ADMIN, PASSWORD));
      var secondFailure =
          assertThrows(
              RuntimeException.class,
              () -> youTrackDB.open("earlierFormat", ADMIN, PASSWORD));

      assertEquals(
          "the first open must report the missing-record reason",
          StorageAdmissionException.Reason.AUTHORITY_MISSING,
          admissionReason(firstFailure));
      assertEquals(
          "the second open must report the same reason as the first open",
          StorageAdmissionException.Reason.AUTHORITY_MISSING,
          admissionReason(secondFailure));
    }

    assertEquals(
        "an admission must create no bootstrap authority artifact",
        List.of(),
        bootstrapArtifactNames(earlierFormatDirectory));
  }

  /**
   * The public restart entry deletes an interrupted target and restores the backup.
   *
   * <p>Every earlier restart test of this class calls the internal manager directly. The public
   * entry converts the configuration of the caller and then delegates. The scenario interrupts one
   * restore and then calls the public entry of the manager with one Apache configuration. The
   * expected outcome has three parts. The public entry finishes. The target reaches the active
   * lifecycle state. The restarted database opens and carries the content of the backup.
   */
  @Test
  public void publicRestartEntryDeletesInterruptedTargetAndRestoresTheBackup() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      interruptRestoreOfTarget(youTrackDB);

      // The public entry accepts an Apache configuration, which the embedded entry never sees.
      youTrackDB.restartInterruptedRestore(
          target, backupPath.toString(), null, new BaseConfiguration());

      assertNull(
          "the public restart must publish the active lifecycle state",
          admissionReasonOf(target));
      try (var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
        assertTrue(
            "the restarted database must carry the content of the backup",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * The public restart entry accepts an absent configuration and uses the default configuration.
   *
   * <p>The scenario interrupts one restore and then calls the public entry with a null
   * configuration. The expected outcome has two parts. The public entry finishes. The restarted
   * database opens and carries the content of the backup.
   */
  @Test
  public void publicRestartEntryAcceptsAnAbsentConfiguration() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      interruptRestoreOfTarget(youTrackDB);

      youTrackDB.restartInterruptedRestore(target, backupPath.toString(), null, null);

      assertNull(
          "the public restart must publish the active lifecycle state",
          admissionReasonOf(target));
      try (var session = youTrackDB.open(target, ADMIN, PASSWORD)) {
        assertTrue(
            "the restarted database must carry the content of the backup",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * Every connection other than an embedded connection refuses the restart entry.
   *
   * <p>The restart deletes a whole database directory of the host that stores the database, so a
   * remote connection must never run the restart. The interface therefore carries a refusing
   * default method, and only the embedded implementation overrides that method. The scenario calls
   * the default method through a proxy that implements the interface and nothing else. The
   * expected outcome has two parts. The call reports an unsupported operation. The message names
   * the database and prescribes the embedded connection.
   */
  @Test
  public void nonEmbeddedRestartEntryRefusesAndNamesTheDatabase() {
    var connectionWithoutOverride =
        (YouTrackDB) Proxy.newProxyInstance(
            YouTrackDB.class.getClassLoader(),
            new Class<?>[] {YouTrackDB.class},
            (proxy, method, arguments) -> InvocationHandler.invokeDefault(proxy, method,
                arguments));

    var refusal =
        assertThrows(
            UnsupportedOperationException.class,
            () -> connectionWithoutOverride.restartInterruptedRestore(
                target, backupPath.toString(), null, null));

    assertTrue(
        "the refusal must name the database, saw: " + refusal.getMessage(),
        refusal.getMessage().contains(target));
    assertTrue(
        "the refusal must prescribe an embedded connection, saw: " + refusal.getMessage(),
        refusal.getMessage().contains("embedded connection"));
  }

  /**
   * The restored target carries a fresh storage identity and a fresh storage lineage.
   *
   * <p>A storage identity is the unique identifier of one storage image. A storage lineage is the
   * identifier of the ancestry of one storage image. A restored image never shares either value
   * with the backup source, because the restore target adopts both values at its birth
   * publication. The scenario restores one backup into a new database name. The expected outcome
   * has two parts. The restored target carries another storage identity than the source database.
   * The restored target carries another storage lineage than the source database.
   */
  @Test
  public void restoredTargetCarriesFreshIdentityAndFreshLineage() throws Exception {
    StorageIdentity sourceIdentity;
    StorageLineageIdentity sourceLineage;
    try (var youTrackDB = openManager()) {
      createSourceDatabase(youTrackDB);
      var sourceStorage = storageOf(youTrackDB, SOURCE);
      sourceIdentity = sourceStorage.getStorageIdentity();
      sourceLineage = sourceStorage.getStorageLineageIdentity();
      sourceStorage.fullBackup(backupPath);
    }

    try (var youTrackDB = openManager()) {
      internalOf(youTrackDB).restore(target, backupPath.toString(), null, null);
      var restoredStorage = storageOf(youTrackDB, target);

      assertNotEquals(
          "the restored target must carry a fresh storage identity",
          sourceIdentity,
          restoredStorage.getStorageIdentity());
      assertNotEquals(
          "the restored target must carry a fresh storage lineage",
          sourceLineage,
          restoredStorage.getStorageLineageIdentity());
    }
  }

  /**
   * A restore refuses a database name that already exists, and keeps every file of that database.
   *
   * <p>The scenario opens the source database and then restores one backup into the name of that
   * healthy database. The expected outcome has three parts. The restore refuses the name and names
   * the existing database. The refusal keeps the registered storage of the healthy database, so no
   * fresh storage of the refused restore replaces that registration. The source database still
   * opens and still carries its own content.
   */
  @Test
  public void restoreRefusesAnExistingDatabaseName() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      try (var ignored = youTrackDB.open(SOURCE, ADMIN, PASSWORD)) {
        var registeredStorage = storageOf(youTrackDB, SOURCE);

        var refusal =
            assertThrows(
                RuntimeException.class,
                () -> internalOf(youTrackDB).restore(SOURCE, backupPath.toString(), null, null));

        assertTrue(
            "the refusal must name the existing database, saw: " + rootMessage(refusal),
            rootMessage(refusal).contains("already exists"));
        assertSame(
            "the refusal must keep the registered storage of the existing database",
            registeredStorage,
            internalOf(youTrackDB).getStorage(SOURCE));
      }
      try (var session = youTrackDB.open(SOURCE, ADMIN, PASSWORD)) {
        assertTrue(
            "the refused database must keep its own content",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * A restore refuses a reserved database name prefix and creates no directory.
   *
   * <p>The two reserved prefixes are the prefix for graph traversal names and the prefix for
   * server names. The scenario restores one backup into a name with an upper-case reserved prefix.
   * The expected outcome has two parts. The restore refuses the name. The restore creates no
   * directory under that name.
   */
  @Test
  public void restoreRefusesAReservedNamePrefix() throws Exception {
    createSourceDatabaseAndBackup();

    try (var youTrackDB = openManager()) {
      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restore("SERVERrestore", backupPath.toString(), null, null));

      assertTrue(
          "the refusal must name the reserved prefix, saw: " + rootMessage(refusal),
          rootMessage(refusal).contains("server"));
    }

    assertFalse(
        "the refused restore must create no directory",
        Files.exists(databasesPath.resolve("SERVERrestore")));
  }

  /**
   * A restore runs no database creation listener, and a plain creation still runs that listener.
   *
   * <p>A database creation listener runs after a creation published a usable database. A restore
   * target is no such database, because the backup content replaces every genesis artifact. The
   * scenario registers one counting listener and then runs one restore and one plain creation. The
   * expected outcome has two parts. The restore runs the listener zero times. The plain creation
   * runs the listener at least one time.
   *
   * <p>The listener registry belongs to the whole virtual machine, and a sibling test class can
   * create a database at the same time. The counting listener therefore counts one call per
   * database name, and both assertions read the counter of one name of this test only. The name of
   * the plain creation also carries the name of this test, so no sibling class can raise that
   * counter.
   *
   * <p>The creation assertion names no exact count on purpose. The create path of the manager
   * calls the listener set twice for one plain creation, which predates Track 24. This test
   * therefore proves the presence of the call and never freezes the count of that call.
   */
  @Test
  public void restoreRunsNoCreationListenerAndCreationStillRunsThatListener() throws Exception {
    createSourceDatabaseAndBackup();
    var plainCreationName = "restoreLifecycleListenerPlainCreation";
    var creationCountsByName = new ConcurrentHashMap<String, AtomicInteger>();
    DatabaseLifecycleListener countingListener =
        new DatabaseLifecycleListener() {
          @Override
          public void onCreate(@Nonnull DatabaseSessionEmbedded session) {
            creationCountsByName
                .computeIfAbsent(session.getDatabaseName(), name -> new AtomicInteger())
                .incrementAndGet();
          }
        };

    YouTrackDBEnginesManager.instance().addDbLifecycleListener(countingListener);
    try (var youTrackDB = openManager()) {
      internalOf(youTrackDB).restore(target, backupPath.toString(), null, null);

      assertEquals(
          "a restore must run no database creation listener for the restore target",
          0,
          creationCountOf(creationCountsByName, target));

      youTrackDB.create(plainCreationName, DatabaseType.DISK, ADMIN, PASSWORD, ADMIN);
      assertTrue(
          "a plain creation must still run the database creation listener, saw "
              + creationCountOf(creationCountsByName, plainCreationName)
              + " calls",
          creationCountOf(creationCountsByName, plainCreationName) >= 1);
    } finally {
      YouTrackDBEnginesManager.instance().removeDbLifecycleListener(countingListener);
    }
  }

  /** Returns the counted creation listener calls of one database name. */
  private static int creationCountOf(
      ConcurrentHashMap<String, AtomicInteger> creationCountsByName, String databaseName) {
    var counter = creationCountsByName.get(databaseName);
    return counter == null ? 0 : counter.get();
  }

  /**
   * The destructive restart refuses a live memory database and keeps that database working.
   *
   * <p>The registration map of the manager holds one storage per database name, and a memory
   * database keeps no directory at all. A restart that trusts the registration map alone would
   * shut down that memory database without any evidence on disk. The scenario creates one memory
   * database and then names that memory database in a restart. The expected outcome has three
   * parts. The restart refuses the name with the missing-record reason. The registered storage of
   * the memory database survives the refusal. The memory database still opens and still carries
   * its own content.
   */
  @Test
  public void restartRefusesALiveMemoryDatabaseAndKeepsThatDatabaseWorking() throws Exception {
    createSourceDatabaseAndBackup();
    var memoryName = "memoryRestartTarget";

    try (var youTrackDB = openManager()) {
      youTrackDB.create(memoryName, DatabaseType.MEMORY, ADMIN, PASSWORD, ADMIN);
      try (var session = youTrackDB.open(memoryName, ADMIN, PASSWORD)) {
        session.getMetadata().getSchema().createClass(RECORD_CLASS);
      }
      var registeredStorage = storageOf(youTrackDB, memoryName);

      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore(memoryName, backupPath.toString(), null, null));

      assertEquals(
          "the restart must refuse a name without any evidence on disk",
          StorageAdmissionException.Reason.AUTHORITY_MISSING,
          admissionReason(refusal));
      assertSame(
          "the refusal must keep the registered storage of the memory database",
          registeredStorage,
          internalOf(youTrackDB).getStorage(memoryName));
      try (var session = youTrackDB.open(memoryName, ADMIN, PASSWORD)) {
        assertTrue(
            "the memory database must still carry its own content",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * The plain restore refuses a database name that escapes the databases directory.
   *
   * <p>The name of a single dot resolves to the databases directory itself, and the name of a
   * double dot resolves to the parent of that directory. A restore into such a target would write
   * storage files over the databases directory. The scenario names a single dot and a double dot
   * in two plain restores. The expected outcome has two parts. Both restores refuse the name. The
   * database directory of the source database survives both refusals.
   */
  @Test
  public void plainRestoreRefusesPathEscapingNameAndKeepsEveryDatabase() throws Exception {
    createSourceDatabaseAndBackup();
    var sourceEntriesBeforeRestore = entryNames(databasesPath.resolve(SOURCE));
    assertFalse("the source database must hold files", sourceEntriesBeforeRestore.isEmpty());

    try (var youTrackDB = openManager()) {
      for (var escapingName : List.of(".", "..")) {
        var refusal =
            assertThrows(
                "the plain restore must refuse the escaping name " + escapingName,
                RuntimeException.class,
                () -> internalOf(youTrackDB)
                    .restore(escapingName, backupPath.toString(), null, null));
        assertTrue(
            "the refusal must name the invalid database name, saw: " + rootMessage(refusal),
            rootMessage(refusal).contains("Invalid database name"));
      }
    }

    assertTrue("the databases directory must survive", Files.isDirectory(databasesPath));
    assertEquals(
        "the source database must keep every file",
        sourceEntriesBeforeRestore,
        entryNames(databasesPath.resolve(SOURCE)));
  }

  /**
   * The destructive restart accepts a directory that holds the authority lock file alone.
   *
   * <p>Two events produce that directory shape. The deletion of an earlier restart produces the
   * shape, because the deletion keeps the authority lock file. An interrupted storage birth also
   * produces the shape, because the birth creates the authority lock file before the birth writes
   * the first record. The shape holds no content file under either event, so the restart accepts
   * the shape and destroys no data.
   *
   * <p>The scenario builds the shape of an interrupted storage birth, which holds the authority
   * lock file alone. The expected outcome has two parts. The restart accepts that directory. The
   * restarted database opens and carries the content of the backup.
   */
  @Test
  public void restartAcceptsTheLockFileOnlyShapeOfAnInterruptedBirth() throws Exception {
    createSourceDatabaseAndBackup();
    var birthResidueName = "lockFileOnlyBirthResidue";
    var birthResidueDirectory = Files.createDirectories(databasesPath.resolve(birthResidueName));
    // The name of the authority lock file. A storage birth creates that file first.
    Files.createFile(birthResidueDirectory.resolve("storage-bootstrap.bsml"));

    try (var youTrackDB = openManager()) {
      internalOf(youTrackDB)
          .restartInterruptedRestore(birthResidueName, backupPath.toString(), null, null);

      assertNull(
          "the restart must publish the active lifecycle state",
          admissionReasonOf(birthResidueName));
      try (var session = youTrackDB.open(birthResidueName, ADMIN, PASSWORD)) {
        assertTrue(
            "the restarted database must carry the content of the backup",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
    }
  }

  /**
   * The destructive restart refuses a registered storage that another directory backs.
   *
   * <p>The registration map of the manager holds one storage per database name. A restart that
   * trusts that map alone would shut down a storage of another directory. The scenario registers
   * one memory database under the target name and then builds the accepted restart shape on disk
   * under the same name. The accepted restart shape is a directory whose only entry is the
   * authority lock file. The disk evidence therefore passes the acceptance check, and the restart
   * reaches the registration check afterwards.
   *
   * <p>The expected outcome has four parts. The restart refuses the name and names the resolved
   * target directory. The registered storage of the memory database survives the refusal. The
   * memory database still opens and still carries its own content. The target directory keeps its
   * single entry, so the refusal deletes no file.
   *
   * <p>This test reaches the registration check directly. The sibling test of a live memory
   * database without any directory never reaches the registration check, because the absent
   * directory refuses first.
   */
  @Test
  public void restartRefusesARegisteredStorageOfAnotherDirectory() throws Exception {
    createSourceDatabaseAndBackup();
    var mismatchName = "registrationMismatchTarget";

    try (var youTrackDB = openManager()) {
      // The memory database occupies the name first. A memory database creates no directory, so
      // the creation sees no existing database of that name.
      youTrackDB.create(mismatchName, DatabaseType.MEMORY, ADMIN, PASSWORD, ADMIN);
      try (var session = youTrackDB.open(mismatchName, ADMIN, PASSWORD)) {
        session.getMetadata().getSchema().createClass(RECORD_CLASS);
      }
      var registeredStorage = storageOf(youTrackDB, mismatchName);

      // The disk evidence of an interrupted storage birth follows the registration. The restart
      // accepts this directory shape, so the acceptance check passes and the guard decides.
      var targetDirectory = Files.createDirectories(databasesPath.resolve(mismatchName));
      Files.createFile(targetDirectory.resolve("storage-bootstrap.bsml"));

      var refusal =
          assertThrows(
              RuntimeException.class,
              () -> internalOf(youTrackDB)
                  .restartInterruptedRestore(mismatchName, backupPath.toString(), null, null));

      assertTrue(
          "the refusal must name the resolved target directory, saw: " + rootMessage(refusal),
          rootMessage(refusal).contains(targetDirectory.toAbsolutePath().normalize().toString()));
      assertSame(
          "the refusal must keep the registered storage of the memory database",
          registeredStorage,
          internalOf(youTrackDB).getStorage(mismatchName));
      try (var session = youTrackDB.open(mismatchName, ADMIN, PASSWORD)) {
        assertTrue(
            "the memory database must still carry its own content",
            session.getMetadata().getSchema().existsClass(RECORD_CLASS));
      }
      assertEquals(
          "the refusal must delete no file of the target directory",
          List.of("storage-bootstrap.bsml"),
          entryNames(targetDirectory));
    }
  }

  /**
   * Both source layouts survive restore with an opposing birth scope, including persisted
   * authority and configuration, data, and a cold reopen.
   */
  @Test
  public void restoreUsesSourceLayoutDespiteOpposingBirthSelection() throws Exception {
    for (var format : StorageFormat.values()) {
      var target = this.target + format.layoutVersion();
      var backup = Files.createDirectory(root.resolve("source" + format.layoutVersion()));
      try (var manager = openManager()) {
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
          createSourceDatabase(manager);
        }
        storageOf(manager, SOURCE).fullBackup(backup);
        var opposite = opposite(format);
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, target, opposite)) {
          internalOf(manager).restore(target, backup.toString(), null, null);
          assertRestoredLayoutAndData(manager, target, format);
          manager.drop(target);
          manager.create(target, DatabaseType.DISK, ADMIN, PASSWORD, ADMIN);
          assertEquals("restore must leave the opposing birth scope unconsumed", opposite,
              storageOf(manager, target).getStorageFormat());
        }
        manager.drop(target);
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, target, opposite)) {
          internalOf(manager).restore(target, backup.toString(), null, null);
          assertRestoredLayoutAndData(manager, target, format);
        }
        manager.drop(SOURCE);
      }
      try (var manager = openManager()) {
        assertRestoredLayoutAndData(manager, target, format);
      }
    }
    assertNotEquals(StorageFormat.LAYOUT_27.layoutVersion(),
        StorageFormat.LAYOUT_28.layoutVersion());
  }

  // The actual disk restore must rebuild the identity-keyed loaded map and resolve stored bags.
  @Test
  public void identityTreeAndPopulatedBagSurviveActualRestoreAndColdOpen() throws Exception {
    com.jetbrains.youtrackdb.internal.core.db.record.record.RID rid;
    com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer pointer;
    int collectionId;
    try (var manager = openManager()) {
      try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
          StorageFormat.LAYOUT_28)) {
        createSourceDatabase(manager);
      }
      try (var session = (DatabaseSessionEmbedded) manager.open(SOURCE, ADMIN, PASSWORD)) {
        var cls = session.getMetadata().getSchema().createClass("RestoreBag", 1);
        collectionId = cls.getCollectionIds()[0];
        rid = session.computeInTx(tx -> tx.newEntity("RestoreBag").getIdentity());
        var linked = rid;
        var storage = session.getStorage();
        pointer = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
          var p = session.getBTreeCollectionManager().createBTree(collectionId, op, session);
          session.getBTreeCollectionManager().loadIsolatedBTree(p).put(op, linked,
              new com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.LinkBagValue(
                  1, linked.getCollectionId(), linked.getCollectionPosition(), false));
          return p;
        });
        var kept = pointer;
        session.getConfiguration().setValue(
            com.jetbrains.youtrackdb.api.config.GlobalConfiguration.LINK_COLLECTION_BTREE_TO_EMBEDDED_THRESHOLD,
            -1);
        session.executeInTx(tx -> tx.loadEntity(linked).setProperty("bag",
            new com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag(session,
                new com.jetbrains.youtrackdb.internal.core.storage.ridbag.BTreeBasedLinkBag(
                    session, kept, 1, Integer.MAX_VALUE)),
            com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG));
      }
      storageOf(manager, SOURCE).fullBackup(backupPath);
      internalOf(manager).restore(target, backupPath.toString(), null, null);
      assertRestoredBag(manager, collectionId, rid, pointer);
    }
    try (var manager = openManager()) {
      assertRestoredBag(manager, collectionId, rid, pointer);
    }
  }

  private void assertRestoredBag(YouTrackDBImpl manager, int id,
      com.jetbrains.youtrackdb.internal.core.db.record.record.RID rid,
      com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer pointer)
      throws Exception {
    try (var session = (DatabaseSessionEmbedded) manager.open(target, ADMIN, PASSWORD)) {
      var storage = session.getStorage();
      var trees =
          (com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkCollectionsBTreeManagerShared) storage
              .getLinkCollectionsBtreeCollectionManager();
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        var owner = storage.captureCollectionOwner(id, op);
        var identity =
            new com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity(
                com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.LINK_BAG_TREE,
                owner.componentId());
        var name = com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames
            .layout28(identity);
        assertEquals(identity.internalId(),
            com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache.extractFileId(
                op.fileIdByName(name)));
        assertNotNull(trees.requireComponent(owner, op));
        assertEquals(1, trees.loadIsolatedBTree(pointer).get(rid, op).counter());
      });
      session.executeInTx(tx -> {
        com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag bag =
            tx.loadEntity(rid).getProperty("bag");
        assertEquals(pointer, bag.getPointer());
        assertEquals(rid, bag.iterator().next().primaryRid());
      });
    }
  }

  /**
   * A crash at activation leaves an interrupted image. Retry admits the opposite source layout
   * and replaces the interrupted target. Its data and layout survive a cold reopen.
   */
  @Test
  public void activationCrashAndRetryUseTheirOwnAdmittedSourceData() throws Exception {
    for (var format : StorageFormat.values()) {
      var target = this.target + format.layoutVersion();
      var backup = Files.createDirectory(root.resolve("crash" + format.layoutVersion()));
      var retryBackup = Files.createDirectory(root.resolve("retry" + format.layoutVersion()));
      try (var manager = openManager()) {
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
          createSourceDatabase(manager);
        }
        storageOf(manager, SOURCE).fullBackup(backup);
        manager.drop(SOURCE);
        try (var scope =
            StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, opposite(format))) {
          createSourceDatabase(manager, "retry source");
        }
        storageOf(manager, SOURCE).fullBackup(retryBackup);
        try (
            var scope =
                StorageBirthTestSupport.selectBirthFormat(manager, target, format);
            var crash = BootstrapMetadataTestSupport.failRestoreActivationPublication(
                databasesPath.resolve(target), format, () -> {
                  var storage = storageOf(manager, target);
                  try {
                    assertEquals(format.layoutVersion(),
                        storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
                            storage.configuration::getVersion).intValue());
                  } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                  }
                })) {
          assertThrows(RuntimeException.class,
              () -> internalOf(manager).restore(target, backup.toString(), null, null));
          assertTrue("the third publication must be activation",
              crash.activationMoveObserved().get());
          assertTrue(crash.candidateObserved().get());
        }
        assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE,
            admissionReasonOf(target));
        assertRawLayout(target, format);
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, target, format)) {
          internalOf(manager).restartInterruptedRestore(target, retryBackup.toString(), null, null);
          assertRestoredLayoutAndData(manager, target, opposite(format), "retry source");
        }
        manager.drop(SOURCE);
      }
      try (var manager = openManager()) {
        assertRestoredLayoutAndData(manager, target, opposite(format), "retry source");
      }
    }
  }

  /** Old configuration values must never activate a restored source with either supported layout. */
  @Test
  public void oldRestoredConfigurationPreventsActivation()
      throws Exception {
    for (var format : StorageFormat.values()) {
      var target = this.target + format.layoutVersion();
      var backup = Files.createDirectory(root.resolve("conflict" + format.layoutVersion()));
      try (var manager = openManager()) {
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
          createSourceDatabase(manager);
        }
        var storage = storageOf(manager, SOURCE);
        var configuration = (CollectionBasedStorageConfiguration) storage.configuration;
        storage.getAtomicOperationsManager().executeInsideAtomicOperation(
            operation -> configuration.updateVersionForTesting(operation,
                25));
        storage.fullBackup(backup);
        var failure = assertThrows(RuntimeException.class,
            () -> internalOf(manager).restore(target, backup.toString(), null, null));
        assertTrue(rootMessage(failure).contains("storage layout version"));
        assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE,
            admissionReasonOf(target));
        assertRawLayout(target, format);
        // Restore the source configuration before closing it.
        storage.getAtomicOperationsManager().executeInsideAtomicOperation(
            operation -> configuration.updateVersionForTesting(operation, format.layoutVersion()));
        manager.drop(SOURCE);
      }
    }
  }

  /**
   * In-place old-layout restore refuses at admission without changing authority bytes,
   * lineage, or content. The original target stays usable and accepts another transaction.
   */
  @Test
  public void inPlaceOldLayoutRefusalLeavesTheActiveTargetUnchanged() throws Exception {
    for (var format : StorageFormat.values()) {
      var backup = Files.createDirectory(root.resolve("inplace" + format.layoutVersion()));
      try (var manager = openManager()) {
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
          createSourceDatabase(manager);
        }
        storageOf(manager, SOURCE).fullBackup(backup);
        try (var scope =
            StorageBirthTestSupport.selectBirthFormat(manager, target, format)) {
          manager.create(target, DatabaseType.DISK, ADMIN, PASSWORD, ADMIN);
        }
        try (var session = manager.open(target, ADMIN, PASSWORD)) {
          session.getMetadata().getSchema().createClass("TargetOnly");
          session.begin();
          session.newEntity("TargetOnly").setProperty("value", "kept");
          session.commit();
        }
        var storage = storageOf(manager, target);
        var lineage = storage.getStorageLineageIdentity();
        var first =
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-0.bsm"));
        var second =
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-1.bsm"));
        // Forge old-layout tails while preserving both checksums.
        try (var units = Files.list(backup)) {
          for (var unit : units.toList()) {
            var bytes = Files.readAllBytes(unit);
            var tail = bytes.length - 126;
            java.nio.ByteBuffer.wrap(bytes).putInt(bytes.length - 16, 25);
            java.nio.ByteBuffer.wrap(bytes).putLong(tail,
                DiskStorage.XX_HASH_64.hash(bytes, tail + 8, 110, 0x4D45544144415441L));
            java.nio.ByteBuffer.wrap(bytes).putLong(bytes.length - 8,
                DiskStorage.XX_HASH_64.hash(bytes, 0, bytes.length - 8, DiskStorage.XX_HASH_SEED));
            Files.write(unit, bytes);
          }
        }
        var failure = assertThrows(UnsupportedBackupException.class,
            () -> storage.restoreFromBackup(backup, null));
        assertTrue(failure.getMessage().contains("Export the database"));
        assertTrue(Arrays.equals(first,
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-0.bsm"))));
        assertTrue(Arrays.equals(second,
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-1.bsm"))));
        assertEquals(lineage, storage.getStorageLineageIdentity());
        try (var session = manager.open(target, ADMIN, PASSWORD)) {
          try (var rows = session.query("select from TargetOnly")) {
            assertEquals("kept", rows.next().getProperty("value"));
            assertFalse(rows.hasNext());
          }
          assertFalse(session.getMetadata().getSchema().existsClass(RECORD_CLASS));
        }
        try (var session = manager.open(target, ADMIN, PASSWORD)) {
          session.begin();
          session.newEntity("TargetOnly").setProperty("value", "still usable");
          session.commit();
        }
        manager.drop(target);
        manager.drop(SOURCE);
      }
    }
  }

  /** Supported but conflicting configuration values must never activate an admitted source. */
  @Test
  public void conflictingRestoredConfigurationPreventsActivationInBothDirections()
      throws Exception {
    for (var format : StorageFormat.values()) {
      var target = this.target + format.layoutVersion();
      var backup = Files.createDirectory(root.resolve("conflict" + format.layoutVersion()));
      try (var manager = openManager()) {
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
          createSourceDatabase(manager);
        }
        var storage = storageOf(manager, SOURCE);
        var configuration = (CollectionBasedStorageConfiguration) storage.configuration;
        storage.getAtomicOperationsManager().executeInsideAtomicOperation(
            operation -> configuration.updateVersionForTesting(operation,
                opposite(format).layoutVersion()));
        storage.fullBackup(backup);
        var failure = assertThrows(RuntimeException.class,
            () -> internalOf(manager).restore(target, backup.toString(), null, null));
        assertTrue(rootMessage(failure).contains("storage layout version"));
        assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE,
            admissionReasonOf(target));
        assertRawLayout(target, format);
        // Restore the source configuration before closing it.
        storage.getAtomicOperationsManager().executeInsideAtomicOperation(
            operation -> configuration.updateVersionForTesting(operation, format.layoutVersion()));
        manager.drop(SOURCE);
      }
    }
  }

  @Test(timeout = 120_000)
  public void inPlaceRestoreUnlinksCoveredDropBeforeRestoringContents() throws Exception {
    assertInPlaceRestoreDeferredDrop(true);
  }

  @Test(timeout = 120_000)
  public void inPlaceRestoreRefusesUncoveredDropWithoutChangingPageOrBootstrapBytes()
      throws Exception {
    assertInPlaceRestoreDeferredDrop(false);
  }

  private void assertInPlaceRestoreDeferredDrop(boolean covered) throws Exception {
    // Keep periodic maintenance outside the test timeout. Backup can rotate the WAL, so also
    // disable checkpoint requests from segment rotation and the WAL size limit.
    final var config = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL,
            3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT, false)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_MAX_SIZE, -1)
        .build();
    try (var manager = openManager()) {
      try (var scope = StorageBirthTestSupport.selectBirthFormat(
          manager, SOURCE, StorageFormat.LAYOUT_28)) {
        createSourceDatabase(manager, "restored", config);
      }
      final var storage = (DiskStorage) storageOf(manager, SOURCE);
      assertNotNull(storage.fullBackup(backupPath));
      final var cache = storage.getWriteCache();
      cache.pauseBackgroundFlush();
      final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 9459);
      // Materialize a page created after the backup so the drop has a raw path and image.
      final var id = writeBackupPages(manager, storage, identity, true, 42);
      cache.flush(id);
      final var rootPath = databasesPath.resolve(SOURCE);
      final var path = rootPath.resolve(PageFileNames.layout28DiskName(identity));
      final var original = Files.readAllBytes(path);
      final var dropEnd = new LogSequenceNumber(Long.MAX_VALUE - 1, 10);
      cache.deleteFile(id, dropEnd);
      assertFalse(cache.exists(id));
      final var lineage = storage.getStorageLineageIdentity();

      // Drain pending WAL writes before any inventory read. The synthetic drop remains uncovered.
      final var realWal = storage.writeAheadLog;
      realWal.flush();
      // Control the position reported to the cache when restore explicitly forces the WAL.
      final var wal = mock(WriteAheadLog.class, org.mockito.AdditionalAnswers.delegatesTo(realWal));
      final var flushed = new java.util.concurrent.atomic.AtomicReference<LogSequenceNumber>();
      final var firstForce = new java.util.concurrent.atomic.AtomicBoolean(true);
      org.mockito.Mockito.doAnswer(call -> flushed.get()).when(wal).getFlushedLsn();
      org.mockito.Mockito.doAnswer(call -> {
        if (firstForce.getAndSet(false)) {
          assertEquals("The preflight force must precede lineage replacement", lineage,
              storage.getStorageLineageIdentity());
          assertTrue(Files.exists(path));
        }
        realWal.flush();
        if (covered) {
          flushed.set(dropEnd);
        }
        return null;
      }).when(wal).flush();
      final var walField = cache.getClass().getDeclaredField("writeAheadLog");
      walField.setAccessible(true);
      walField.set(cache, wal);
      WriteCache restoreCache = cache;
      try {
        if (covered) {
          // The original cache is paused. Observe the first inventory read on the restore cache.
          final var observedCache = org.mockito.Mockito.spy(cache);
          final var inventoryRead = new java.util.concurrent.atomic.AtomicBoolean();
          org.mockito.Mockito.doAnswer(call -> {
            if (!inventoryRead.getAndSet(true)) {
              assertFalse("Unlink must precede the restore inventory read", Files.exists(path));
            }
            return call.callRealMethod();
          }).when(observedCache).files();
          restoreCache = observedCache;
          storage.writeCache = observedCache;
          storage.restoreFromBackup(backupPath, null);
          assertTrue(inventoryRead.get());
          assertFalse(Files.exists(path));
          assertNotEquals(lineage, storage.getStorageLineageIdentity());
        } else {
          final var inventory = restoreTargetInventory(rootPath);
          final var before = new java.util.HashMap<Path, byte[]>();
          for (var entry : inventory) {
            final var name = entry.getFileName().toString();
            if (PageFileNames.parseLayout28DiskName(name).isPresent()
                || name.matches("storage-bootstrap-[0-2]\\.bsm")
                || name.equals("storage-bootstrap.bsml")) {
              before.put(entry, Files.readAllBytes(rootPath.resolve(entry)));
            }
          }
          final var walDirectory = Path.of("walIncrementalBackupRestoreDirectory");
          assertFalse(inventory.contains(walDirectory));
          assertTrue(before.containsKey(Path.of("storage-bootstrap-0.bsm")));
          assertTrue(before.containsKey(Path.of("storage-bootstrap-1.bsm")));
          assertTrue(before.keySet().stream()
              .filter(entry -> PageFileNames.parseLayout28DiskName(entry.toString()).isPresent())
              .count() > 1);
          final var failure = assertThrows(
              com.jetbrains.youtrackdb.internal.core.exception.StorageException.class,
              () -> storage.restoreFromBackup(backupPath, null));
          assertTrue(failure.getCause().getMessage().contains("drop is still hidden"));
          assertEquals(inventory, restoreTargetInventory(rootPath));
          for (var entry : before.entrySet()) {
            assertArrayEquals(entry.getKey().toString(), entry.getValue(),
                Files.readAllBytes(rootPath.resolve(entry.getKey())));
          }
          assertArrayEquals(original, Files.readAllBytes(path));
          assertEquals(lineage, storage.getStorageLineageIdentity());
        }
        org.mockito.Mockito.verify(wal, org.mockito.Mockito.atLeastOnce()).flush();
      } finally {
        walField.set(cache, realWal);
        walField.set(restoreCache, realWal);
      }
    }
  }

  private static List<Path> restoreTargetInventory(Path rootPath) throws IOException {
    try (var entries = Files.walk(rootPath)) {
      return entries.map(rootPath::relativize).sorted().toList();
    }
  }

  /**
   * In-place cross-layout restore refuses after admission without changing authority bytes,
   * lineage, or content. The original target stays usable and accepts another transaction.
   */
  @Test
  public void inPlaceCrossLayoutRefusalLeavesTheActiveTargetUnchanged() throws Exception {
    for (var format : StorageFormat.values()) {
      var backup = Files.createDirectory(root.resolve("inplace" + format.layoutVersion()));
      try (var manager = openManager()) {
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
          createSourceDatabase(manager);
        }
        storageOf(manager, SOURCE).fullBackup(backup);
        try (var scope =
            StorageBirthTestSupport.selectBirthFormat(manager, target, opposite(format))) {
          manager.create(target, DatabaseType.DISK, ADMIN, PASSWORD, ADMIN);
        }
        try (var session = manager.open(target, ADMIN, PASSWORD)) {
          session.getMetadata().getSchema().createClass("TargetOnly");
          session.begin();
          session.newEntity("TargetOnly").setProperty("value", "kept");
          session.commit();
        }
        var storage = storageOf(manager, target);
        var lineage = storage.getStorageLineageIdentity();
        var first =
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-0.bsm"));
        var second =
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-1.bsm"));
        var failure = assertThrows(UnsupportedBackupException.class,
            () -> storage.restoreFromBackup(backup, null));
        assertTrue(failure.getMessage().contains("in place"));
        assertTrue(Arrays.equals(first,
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-0.bsm"))));
        assertTrue(Arrays.equals(second,
            Files.readAllBytes(databasesPath.resolve(target).resolve("storage-bootstrap-1.bsm"))));
        assertEquals(lineage, storage.getStorageLineageIdentity());
        try (var session = manager.open(target, ADMIN, PASSWORD)) {
          try (var rows = session.query("select from TargetOnly")) {
            assertEquals("kept", rows.next().getProperty("value"));
            assertFalse(rows.hasNext());
          }
          assertFalse(session.getMetadata().getSchema().existsClass(RECORD_CLASS));
        }
        try (var session = manager.open(target, ADMIN, PASSWORD)) {
          session.begin();
          session.newEntity("TargetOnly").setProperty("value", "still usable");
          session.commit();
        }
        manager.drop(target);
        manager.drop(SOURCE);
      }
    }
  }

  /** Whole-range page-0 evidence admits a missing file and makes repeated replay idempotent. */
  @Test
  public void identityReplayCreatesOnlyWithEvidenceAndIsIdempotent() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = storage.getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12000);
      var name = PageFileNames.layout28(identity);
      long id = cache.externalFileId(identity.internalId());
      assertNull(cache.registeredFileId(name));
      var allocation = new PageAllocatedWALRecord(0, id, 1);
      allocation.setLsn(new LogSequenceNumber(1, 10));
      var records = new ArrayList<WriteableWALRecord>(List.of(
          new AtomicUnitStartRecord(false, 1), allocation,
          new AtomicUnitEndRecord(1, false, null)));
      for (int i = 0; i < records.size(); i++) {
        records.get(i).setLsn(new LogSequenceNumber(1, i + 1));
      }
      for (int replay = 0; replay < 2; replay++) {
        var wal = mockReplayWal(records);
        when(wal.read(records.getFirst().getLsn(), 1000)).thenReturn(records);
        when(wal.next(records.getLast().getLsn(), 1000)).thenReturn(List.of());
        assertEquals(records.getLast().getLsn(),
            storage.restoreFrom(wal, records.getFirst().getLsn()));
      }
      assertEquals(1, cache.getFilledUpTo(id));
      assertEquals(Integer.valueOf(identity.internalId()), cache.registeredFileId(name));
      storage.restoreAtomicUnit(List.of(new FileDeletedWALRecord(2, id),
          new AtomicUnitEndRecord(2, false, null)), new ModifiableBoolean());
      assertFalse(Files.exists(databasesPath.resolve(SOURCE)
          .resolve(PageFileNames.layout28DiskName(identity))));
    }
  }

  /**
   * Without whole-range evidence, a transitional creation cannot create or admit a missing file.
   * Nonzero allocations fail even when the unit has a start and a matching creation record,
   * regardless of record order.
   */
  @Test
  public void identityStandaloneCreationDoesNotAuthorizeMissingFile() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = storage.getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12013);
      var name = PageFileNames.layout28(identity);
      long id = cache.externalFileId(identity.internalId());
      var path = databasesPath.resolve(SOURCE).resolve(PageFileNames.layout28DiskName(identity));
      var creation = new FileCreatedWALRecord(1, name, id);
      var start = new AtomicUnitStartRecord(false, 1);
      var end = new AtomicUnitEndRecord(1, false, null);
      storage.restoreAtomicUnit(List.of(start, creation, end), new ModifiableBoolean());
      assertFalse("a creation record alone must not create the file", Files.exists(path));
      assertNull("a creation record must not admit logical membership",
          cache.registeredFileId(name));

      var allocation = new PageAllocatedWALRecord(1, id, 1);
      allocation.setLsn(new LogSequenceNumber(1, 10));
      for (var unit : List.of(List.<WALRecord>of(start, allocation, creation, end),
          List.<WALRecord>of(start, creation, allocation, end))) {
        assertThrows(IOException.class,
            () -> storage.restoreAtomicUnit(unit, new ModifiableBoolean()));
        assertFalse("pending creation must not create the file", Files.exists(path));
        assertNull(cache.registeredFileId(name));
      }

      // Once the file exists, the same transitional record must not prevent page replay.
      assertTrue(cache.resolveRecoveryFile(name, id, WriteCache.RecoveryFilePermission.RESTORE));
      storage.restoreAtomicUnit(List.of(start, creation, allocation, end), new ModifiableBoolean());
      assertEquals(2, cache.getFilledUpTo(id));
      cache.deleteFile(id);
    }
  }

  /** Repeated page redo admits and allocates a present file without any map access. */
  @Test
  public void identityPageReplayNeverAccessesMaps() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = (com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache) storage
          .getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12012);
      var name = PageFileNames.layout28(identity);
      var registry = databasesPath.resolve(SOURCE).resolve("name_id_map_v3.cm");
      long id = cache.externalFileId(identity.internalId());
      assertTrue(cache.resolveRecoveryFile(name, id, WriteCache.RecoveryFilePermission.RESTORE));
      StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
      StorageBirthTestSupport.seedNameIdMap(cache, name, -identity.internalId(), "");
      var mapBytes = Files.readAllBytes(registry);
      try (var ignored = StorageBirthTestSupport.poisonSessionMaps(cache)) {
        for (int i = 0; i < 4; i++) {
          var allocation = new PageAllocatedWALRecord(i, id, i + 1);
          allocation.setLsn(new LogSequenceNumber(1, i + 10));
          List<WALRecord> unit = List.of(new AtomicUnitStartRecord(false, i + 1), allocation,
              new AtomicUnitEndRecord(i + 1, false, null));
          storage.restoreAtomicUnit(unit, new ModifiableBoolean());
          storage.restoreAtomicUnit(unit, new ModifiableBoolean());
        }
        assertEquals(id, cache.fileIdByName(name));
        assertEquals(4, cache.getFilledUpTo(id));
      }
      org.junit.Assert.assertArrayEquals(mapBytes, Files.readAllBytes(registry));
      cache.deleteFile(id);
    }
  }

  /** Neither an absent map entry nor a deleted-map tombstone authorizes blank recovery pages. */
  @Test
  public void identityReplayRejectsMissingFileIncludingLostDrop() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = storage.getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12001);
      var name = PageFileNames.layout28(identity);
      long id = cache.externalFileId(identity.internalId());
      var allocation = new PageAllocatedWALRecord(0, id, 1);
      allocation.setLsn(new LogSequenceNumber(1, 10));
      List<WALRecord> unit = List.of(new AtomicUnitStartRecord(false, 1), allocation,
          new AtomicUnitEndRecord(1, false, null));
      assertThrows(IOException.class,
          () -> storage.restoreAtomicUnit(unit, new ModifiableBoolean()));
      cache.resolveRecoveryFile(name, id, WriteCache.RecoveryFilePermission.REPLAY_CREATE);
      cache.deleteFile(id); // Model a physical drop whose WAL record was lost before force.
      assertThrows(IOException.class,
          () -> storage.restoreAtomicUnit(unit, new ModifiableBoolean()));
      assertEquals("the fallback fixture must contain an explicit tombstone",
          Integer.valueOf(-identity.internalId()), cache.registeredFileId(name));
      assertNull(cache.restoreFileById(id));
      assertEquals(Integer.valueOf(-identity.internalId()), cache.registeredFileId(name));
      assertFalse(Files.exists(databasesPath.resolve(SOURCE)
          .resolve(PageFileNames.layout28DiskName(identity))));

      // A later committed drop supplies skip evidence, unlike the lost drop above.
      var records = new ArrayList<>(unit.stream().map(WriteableWALRecord.class::cast).toList());
      records.add(new AtomicUnitStartRecord(false, 2));
      records.add(new FileDeletedWALRecord(2, id));
      records.add(new AtomicUnitEndRecord(2, false, null));
      for (int i = 0; i < records.size(); i++) {
        records.get(i).setLsn(new LogSequenceNumber(1, i + 1));
      }
      var wal = mockReplayWal(records);
      when(wal.read(records.getFirst().getLsn(), 1000)).thenReturn(records);
      when(wal.next(records.get(2).getLsn(), 1000)).thenReturn(records.subList(3, 6));
      when(wal.next(records.getLast().getLsn(), 1000)).thenReturn(List.of());
      assertEquals(records.getLast().getLsn(),
          storage.restoreFrom(wal, records.getFirst().getLsn()));
      assertFalse(Files.exists(databasesPath.resolve(SOURCE)
          .resolve(PageFileNames.layout28DiskName(identity))));
    }
  }

  /** A transitional creation without its start has no effect, with or without a later drop. */
  @Test
  public void identityCutCreationIgnoredWithOrWithoutLaterCommittedDrop() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12010);
      long id = storage.getWriteCache().externalFileId(identity.internalId());
      var creation = new FileCreatedWALRecord(1, PageFileNames.layout28(identity), id);
      var end = new AtomicUnitEndRecord(1, false, null);
      creation.setLsn(new LogSequenceNumber(1, 1));
      end.setLsn(new LogSequenceNumber(1, 2));
      storage.restoreAtomicUnit(List.of(creation, end), new ModifiableBoolean());
      assertNull(storage.getWriteCache().registeredFileId(PageFileNames.layout28(identity)));
      assertFalse(Files.exists(databasesPath.resolve(SOURCE)
          .resolve(PageFileNames.layout28DiskName(identity))));
      var records = new ArrayList<WriteableWALRecord>(List.of(creation, end,
          new AtomicUnitStartRecord(false, 2), new FileDeletedWALRecord(2, id),
          new AtomicUnitEndRecord(2, false, null)));
      for (int i = 0; i < records.size(); i++) {
        records.get(i).setLsn(new LogSequenceNumber(1, i + 1));
      }
      var wal = mockReplayWal(records);
      when(wal.read(creation.getLsn(), 1000)).thenReturn(records);
      when(wal.next(end.getLsn(), 1000)).thenReturn(records.subList(2, 5));
      when(wal.next(records.getLast().getLsn(), 1000)).thenReturn(List.of());
      assertEquals(records.getLast().getLsn(), storage.restoreFrom(wal, creation.getLsn()));
      assertFalse(Files.exists(databasesPath.resolve(SOURCE)
          .resolve(PageFileNames.layout28DiskName(identity))));
    }
  }

  /** Supplies the immutable proof view as well as ordinary replay reads for synthetic WALs. */
  private static WriteAheadLog mockReplayWal(List<WriteableWALRecord> records) {
    var wal = mock(WriteAheadLog.class);
    when(wal.preOpenExtent()).thenReturn(new WriteAheadLog.PreOpenExtent(List.of(
        new WriteAheadLog.SegmentExtent(1, 1000))));
    var proof = mock(WriteAheadLog.ProofReader.class);
    var index = new AtomicInteger();
    when(proof.next(1)).thenAnswer(invocation -> {
      int i = index.getAndIncrement();
      return new WriteAheadLog.ProofBatch(List.of(records.get(i)),
          i == records.size() - 1 ? WriteAheadLog.ProofStatus.REACHED_END
              : WriteAheadLog.ProofStatus.MORE,
          records.get(i).getLsn(), false, null);
    });
    when(wal.openSegmentProofReader(records.getFirst().getLsn(), Integer.MAX_VALUE))
        .thenReturn(proof);
    return wal;
  }

  /** Startup owner names are nullable for absent paths and invalid identities, without map reads. */
  @Test
  public void identityStartupOwnerNameUsesPhysicalPresence() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = (DiskStorage) storageOf(manager, SOURCE);
      var cache = (com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache) storage
          .getWriteCache();
      var lookup = DiskStorage.class.getDeclaredMethod("currentRecoveryFileName", int.class);
      lookup.setAccessible(true);
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12011);
      var name = PageFileNames.layout28(identity);
      assertNull(lookup.invoke(storage, identity.internalId()));
      assertNull(lookup.invoke(storage, -1));
      long id = cache.externalFileId(identity.internalId());
      assertTrue(cache.resolveRecoveryFile(name, id, WriteCache.RecoveryFilePermission.RESTORE));
      StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
      assertEquals(name, lookup.invoke(storage, identity.internalId()));
      cache.deleteFile(id);
      assertNull(lookup.invoke(storage, identity.internalId()));
    }
  }

  /** A cut creating unit leaves only page redo. Reopen must use disk identity, not the map. */
  @Test(timeout = 120_000)
  public void identityWalCutReopenOpensPresentFileWithoutMap() throws Exception {
    runIdentityCrashChild(false, false);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12005);
    try (var manager = openManager(); var session = manager.open(SOURCE, ADMIN, PASSWORD)) {
      var storage = storageOf(manager, SOURCE);
      assertTrue("the dirty image must enter storage recovery",
          storage.wereDataRestoredAfterOpen());
      assertEquals(1, storage.getWriteCache().getFilledUpTo(
          storage.getWriteCache().externalFileId(identity.internalId())));
      var cache = storage.getWriteCache();
      long id = cache.externalFileId(identity.internalId());
      assertEquals(id, cache.loadFile(PageFileNames.layout28(identity)));
      assertEquals(Integer.valueOf(identity.internalId()),
          cache.registeredFileId(PageFileNames.layout28(identity)));
    }
  }

  /** Dirty storage open must delete an unregistered non-durable file and persist that removal. */
  @Test(timeout = 120_000)
  public void identityDirtyReopenDeletesNonDurableComputedPath() throws Exception {
    runIdentityCrashChild(true, false);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12005);
    var path = databasesPath.resolve(SOURCE).resolve(PageFileNames.layout28DiskName(identity));
    assertTrue("the crash must leave a physical cleanup candidate", Files.exists(path));
    for (int attempt = 0; attempt < 2; attempt++) {
      try (var manager = openManager(); var session = manager.open(SOURCE, ADMIN, PASSWORD)) {
        var storage = storageOf(manager, SOURCE);
        if (attempt == 0) {
          assertTrue(storage.wereDataRestoredAfterOpen());
        }
        assertFalse("cleanup must delete the computed path", Files.exists(path));
        assertFalse("cleanup must remove the registry entry", storage.getWriteCache().isNonDurable(
            storage.getWriteCache().externalFileId(identity.internalId())));
      }
    }
  }

  /** Creation WAL admits an absent file. A later cold open needs explicit unconfigured admission. */
  @Test(timeout = 120_000)
  public void identityCompleteCreationReplayIsMapFreeAndReopenNeedsAdmission() throws Exception {
    runIdentityCrashChild(false, true);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12005);
    for (int attempt = 0; attempt < 2; attempt++) {
      try (var manager = openManager(); var session = manager.open(SOURCE, ADMIN, PASSWORD)) {
        var storage = storageOf(manager, SOURCE);
        var cache = storage.getWriteCache();
        if (attempt > 0) {
          assertFalse(cache.exists(PageFileNames.layout28(identity)));
          assertTrue(cache.admitExpectedFile(identity));
        }
        long id = cache.loadFile(PageFileNames.layout28(identity));
        assertEquals(cache.externalFileId(identity.internalId()), id);
        assertEquals(1, cache.getFilledUpTo(id));
        var entry = storage.getReadCache().loadForRead(id, 0, cache, false);
        assertNotNull(entry);
        storage.getReadCache().releaseFromRead(entry);
      }
    }
  }

  private void runIdentityCrashChild(boolean nonDurable, boolean completeCreation)
      throws Exception {
    var process = new ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Dyoutrackdb.storage.diskCache.pageSize=" + ProcessPageSize.kibibytes(),
        "-cp",
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
        RestoreLifecycleTest.class.getName(), databasesPath.toString(),
        Boolean.toString(nonDurable), Boolean.toString(completeCreation))
        .redirectErrorStream(true).start();
    var output = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
      try {
        return new String(process.getInputStream().readAllBytes(),
            java.nio.charset.StandardCharsets.UTF_8);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    });
    try {
      assertTrue("crash child timed out",
          process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(output.get(10, java.util.concurrent.TimeUnit.SECONDS), 0, process.exitValue());
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
      }
      assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
    }
  }

  /** Builds a real dirty image with a forced WAL tail and no persisted map entry for its file. */
  public static void main(String[] arguments) throws Exception {
    var nonDurable = Boolean.parseBoolean(arguments[1]);
    var completeCreation = Boolean.parseBoolean(arguments[2]);
    var manager = (YouTrackDBImpl) YourTracks.instance(arguments[0]);
    try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
        StorageFormat.LAYOUT_28)) {
      manager.create(SOURCE, DatabaseType.DISK, ADMIN, PASSWORD, ADMIN);
    }
    var session = manager.open(SOURCE, ADMIN, PASSWORD);
    var storage = (AbstractStorage) session.getStorage();
    storage.synch();
    var cache = (com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache) storage
        .getWriteCache();
    cache.pauseBackgroundFlush();
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12005);
    var name = PageFileNames.layout28(identity);
    long id = cache.externalFileId(identity.internalId());
    if (nonDurable) {
      cache.addFile(name, id, true);
      assertTrue(cache.isNonDurable(id));
    }
    assertTrue(cache.resolveRecoveryFile(name, id, WriteCache.RecoveryFilePermission.RESTORE));
    StorageBirthTestSupport.removeNameIdMaps(Path.of(arguments[0]).resolve(SOURCE));
    storage.makeStorageDirty();
    var wal = storage.getWALInstance();
    long unit = storage.getIdGen().nextId();
    wal.log(new AtomicUnitStartRecord(false, unit));
    wal.log(new FileCreatedWALRecord(unit, PageFileNames.layout28(identity), id));
    if (!completeCreation) {
      wal.appendNewSegment();
    }
    var position = wal.log(new PageAllocatedWALRecord(0, id, unit));
    wal.log(new AtomicUnitEndRecord(unit, false, null));
    wal.flush();
    if (completeCreation) {
      StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
      Files.delete(Path.of(arguments[0]).resolve(SOURCE)
          .resolve(PageFileNames.layout28DiskName(identity)));
    } else {
      assertTrue("the WAL cut must remove the creating unit", wal.cutTill(position));
    }
    Runtime.getRuntime().halt(0);
  }

  /** Drop redo must delete physical content before hydration, including on repeated replay. */
  @Test(timeout = 30_000)
  public void identityDropReplayDeletesWithoutHydrationOrMap() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = (com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache) storage
          .getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12006);
      long id = cache.externalFileId(identity.internalId());
      assertTrue(cache.resolveRecoveryFile(PageFileNames.layout28(identity), id,
          WriteCache.RecoveryFilePermission.RESTORE));
      var path = databasesPath.resolve(SOURCE).resolve(PageFileNames.layout28DiskName(identity));
      StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
      assertTrue(Files.exists(path));
      List<WALRecord> unit = List.of(new AtomicUnitStartRecord(false, 1),
          new FileDeletedWALRecord(1, id), new AtomicUnitEndRecord(1, false, null));
      storage.restoreAtomicUnit(unit, new ModifiableBoolean());
      storage.restoreAtomicUnit(unit, new ModifiableBoolean());
      assertFalse("caller must not skip an unhydrated file", Files.exists(path));
      var namesField = cache.getClass().getDeclaredField("nameIdMap");
      namesField.setAccessible(true);
      var names = (java.util.Map<?, ?>) namesField.get(cache);
      assertNull("handle-free deletion must not publish a map entry",
          names.get(PageFileNames.layout28(identity)));
      assertEquals("logical deletion remains visible without map publication",
          Integer.valueOf(-identity.internalId()),
          cache.registeredFileId(PageFileNames.layout28(identity)));
      assertFalse(cache.exists(id));
    }
  }

  @Test
  public void replayRefusedUnlinkFinalizesDropAndAppliesLaterPageRedo() throws Exception {
    assertDropRedo(DropRedo.REFUSED);
  }

  @Test
  public void replayHandleFreeRefusalFinalizesDropAndAppliesLaterPageRedo() throws Exception {
    assertDropRedo(DropRedo.HANDLE_FREE);
  }

  @Test
  public void replayCloseFailureRepairsHandleAndStopsBeforeLaterPageRedo() throws Exception {
    assertDropRedo(DropRedo.CLOSE_FAILURE);
  }

  @Test
  public void legacyReplayRefusedUnlinkStillStopsBeforeLaterPageRedo() throws Exception {
    assertDropRedo(DropRedo.LEGACY);
  }

  @Test
  public void replayCloseMissingFilePublishesDropWithoutWarningAndAppliesLaterRedo()
      throws Exception {
    assertDropRedo(DropRedo.CLOSE_MISSING);
  }

  @Test
  public void uncheckedReplayUnlinkRefusalPublishesDropAndAppliesLaterRedo() throws Exception {
    assertDropRedo(DropRedo.UNCHECKED);
  }

  @Test
  public void replayUnlinkErrorRepairsHandleAndStopsBeforeLaterRedo() throws Exception {
    assertDropRedo(DropRedo.UNLINK_ERROR);
  }

  private enum DropRedo {
    REFUSED, HANDLE_FREE, CLOSE_FAILURE, LEGACY, CLOSE_MISSING, UNCHECKED, UNLINK_ERROR
  }

  private void assertDropRedo(DropRedo scenario) throws Exception {
    var format = scenario == DropRedo.LEGACY ? StorageFormat.LAYOUT_27 : StorageFormat.LAYOUT_28;
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = (WOWCache) storage.getWriteCache();
      cache.pauseBackgroundFlush();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12020);
      long id = cache.externalFileId(identity.internalId());
      String name = format == StorageFormat.LAYOUT_28 ? PageFileNames.layout28(identity)
          : "replay-drop.bin";
      if (format == StorageFormat.LAYOUT_28) {
        assertTrue(cache.resolveRecoveryFile(name, id, WriteCache.RecoveryFilePermission.RESTORE));
      } else {
        cache.addFile(name, id);
      }
      var path = databasesPath.resolve(SOURCE).resolve(cache.nativeFileNameById(id));
      var files = replayFiles(cache);
      var unlinks = new AtomicInteger();
      Throwable refusal = switch (scenario) {
        case UNCHECKED -> new SecurityException("unlink refused");
        case UNLINK_ERROR -> new LinkageError("unlink failed");
        default -> new AccessDeniedException(path.toString());
      };
      AsyncFile observed = null;
      Path retainedBytes = path;
      if (scenario == DropRedo.HANDLE_FREE) {
        StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
        Files.delete(path);
        Files.createDirectory(path);
        retainedBytes = Files.writeString(path.resolve("retained"), "leftover contents");
      } else {
        var original = (AsyncFile) files.remove(id);
        observed = mock(AsyncFile.class, withSettings().spiedInstance(original)
            .defaultAnswer(call -> {
              if (call.getMethod().getName().equals("unlink")) {
                unlinks.incrementAndGet();
                throw refusal;
              }
              return call.callRealMethod();
            }));
        files.add(id, observed);
        if (scenario == DropRedo.CLOSE_FAILURE || scenario == DropRedo.CLOSE_MISSING) {
          failReplayChannelClose(observed, scenario == DropRedo.CLOSE_MISSING
              ? new NoSuchFileException(path.toString()) : new IOException("close failed"));
        }
      }
      byte[] before = Files.readAllBytes(retainedBytes);
      var later = new PageFileIdentity(PageFileRole.RECORD_DATA, 12021);
      long laterId = cache.externalFileId(later.internalId());
      String laterName = format == StorageFormat.LAYOUT_28 ? PageFileNames.layout28(later)
          : "replay-later.bin";
      var laterPath = databasesPath.resolve(SOURCE).resolve(format == StorageFormat.LAYOUT_28
          ? PageFileNames.layout28DiskName(later) : "replay-later_" + later.internalId() + ".bin");
      assertFalse(Files.exists(laterPath));
      List<WriteableWALRecord> records = new ArrayList<>(List.of(
          new AtomicUnitStartRecord(false, 1), new FileDeletedWALRecord(1, id),
          new AtomicUnitEndRecord(1, false, null)));
      var laterPage = appendLaterPage(records, laterName, laterId, 2);
      // Run the replay loop on a spy so we can observe the failure hook directly.
      var replay = spy(storage);
      try (var warnings = LogRecordCollector.attachTo(WOWCache.class);
          var failures = LogRecordCollector.attachTo(storage.getClass())) {
        boolean tolerated = scenario == DropRedo.REFUSED || scenario == DropRedo.HANDLE_FREE
            || scenario == DropRedo.UNCHECKED;
        boolean completes = tolerated || scenario == DropRedo.CLOSE_MISSING;
        // Identity replay fails closed on close failures and Errors. Legacy replay returns null.
        IOException replayFailure = null;
        LogSequenceNumber position = null;
        if (!completes && format == StorageFormat.LAYOUT_28) {
          replayFailure = assertThrows(IOException.class, () -> replayRecords(replay, records));
          assertTrue(replayFailure.getMessage().contains("WAL replay failed at record"));
        } else {
          position = replayRecords(replay, records);
        }
        assertArrayEquals(before, Files.readAllBytes(retainedBytes));
        var unlinkWarnings = warnings.records().stream()
            .filter(record -> record.getLevel() == Level.WARNING
                && record.getMessage().contains(path.toString()))
            .toList();
        assertEquals(tolerated ? 1 : 0, unlinkWarnings.size());
        var replayFailures = failures.records().stream()
            .filter(record -> record.getMessage()
                .contains("Data restore was paused because of exception"))
            .toList();
        assertEquals(scenario == DropRedo.LEGACY ? 1 : 0, replayFailures.size());
        if (completes) {
          verify(replay, never()).startupReplayFailed();
        } else {
          verify(replay).startupReplayFailed();
        }
        if (tolerated) {
          var warning = unlinkWarnings.getFirst();
          assertEquals("%s: cannot unlink dropped page file %s (file id %d)"
              .formatted(cache.getStorageName(), path, id), warning.getMessage());
          if (scenario == DropRedo.HANDLE_FREE) {
            assertTrue(warning.getThrown() instanceof DirectoryNotEmptyException);
          } else {
            assertSame(refusal, warning.getThrown());
            assertFalse(observed.isOpen());
          }
        }
        if (completes) {
          if (scenario == DropRedo.CLOSE_MISSING) {
            assertFalse(observed.isOpen());
            verify(observed, never()).open();
          }
          assertEquals(records.getLast().getLsn(), position);
          assertFalse(cache.exists(id));
          assertFalse(cache.exists(name));
          assertEquals(Integer.valueOf(-identity.internalId()), cache.registeredFileId(name));
          assertNull(files.get(id));
          assertReplayedPage(cache, laterId, laterPath, laterPage);
        } else {
          assertNull(position);
          assertFalse(Files.exists(laterPath));
          assertFalse(cache.exists(laterId));
          if (scenario == DropRedo.UNLINK_ERROR) {
            // The caller wraps writer-task failures. The original Error must reach replay.
            Throwable failure = replayFailure;
            while (failure != null && failure != refusal) {
              failure = failure.getCause();
            }
            assertSame(refusal, failure);
          }
          if (scenario == DropRedo.CLOSE_FAILURE || scenario == DropRedo.UNLINK_ERROR) {
            assertSame(observed, files.get(id));
            assertTrue(observed.isOpen());
            assertTrue(cache.exists(id));
            verify(observed).open();
          } else {
            assertNull(files.get(id));
          }
        }
        assertEquals(switch (scenario) {
          case REFUSED, LEGACY, UNCHECKED, UNLINK_ERROR -> 1;
          default -> 0;
        }, unlinks.get());
      } finally {
        if (scenario == DropRedo.LEGACY && files.get(id) == null) {
          // Legacy redo keeps the map row but detaches the closed handle on failure.
          // Restore the handle for the manager's cleanup after observing that result.
          observed.open();
          files.add(id, observed);
        }
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static ClosableLinkedContainer<Long, File> replayFiles(WOWCache cache) throws Exception {
    var field = WOWCache.class.getDeclaredField("files");
    field.setAccessible(true);
    return (ClosableLinkedContainer<Long, File>) field.get(cache);
  }

  private static void failReplayChannelClose(AsyncFile handle, IOException failure)
      throws Exception {
    var field = AsyncFile.class.getDeclaredField("fileChannel");
    field.setAccessible(true);
    var realChannel = (AsynchronousFileChannel) field.get(handle);
    var channel = mock(AsynchronousFileChannel.class);
    doAnswer(call -> {
      // Simulate a close that releases its channel but still reports an I/O failure.
      realChannel.close();
      field.set(handle, null);
      throw failure;
    }).when(channel).close();
    field.set(handle, channel);
  }

  @Test
  public void replayDropsPathlessFileWithoutCreationAndAppliesLaterPageRedo()
      throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = (WOWCache) storage.getWriteCache();
      cache.pauseBackgroundFlush();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12022);
      var later = new PageFileIdentity(PageFileRole.RECORD_DATA, 12023);
      long id = cache.externalFileId(identity.internalId());
      long laterId = cache.externalFileId(later.internalId());
      var name = PageFileNames.layout28(identity);
      var directory = databasesPath.resolve(SOURCE);
      var path = directory.resolve(PageFileNames.layout28DiskName(identity));
      var laterPath = directory.resolve(PageFileNames.layout28DiskName(later));
      assertEquals(id, cache.addFile(name, id));
      assertFalse(Files.exists(path));
      StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
      assertFalse(cache.exists(id));
      assertFalse(Files.exists(laterPath));

      // A transitional creation cannot materialize the path. Drop replay still finalizes it.
      var original = storage.getReadCache();
      var observed = mock(ReadCache.class, delegatesTo(original));
      doAnswer(call -> {
        assertFalse(cache.exists(id));
        assertFalse(Files.exists(path));
        original.deleteFileForReplay(id, cache);
        assertFalse(Files.exists(path));
        return null;
      }).when(observed).deleteFileForReplay(id, cache);
      storage.readCache = observed;
      try {
        List<WriteableWALRecord> records = new ArrayList<>(List.of(
            new AtomicUnitStartRecord(false, 1), new FileCreatedWALRecord(1, name, id),
            new AtomicUnitEndRecord(1, false, null), new AtomicUnitStartRecord(false, 2),
            new FileDeletedWALRecord(2, id), new AtomicUnitEndRecord(2, false, null)));
        var laterPage = appendLaterPage(records, PageFileNames.layout28(later), laterId, 3);
        var position = replayRecords(storage, records);
        assertEquals(records.getLast().getLsn(), position);
        verify(observed).deleteFileForReplay(id, cache);
        assertFalse(Files.exists(path));
        assertFalse(cache.exists(id));
        assertFalse(cache.exists(name));
        assertEquals(Integer.valueOf(-identity.internalId()), cache.registeredFileId(name));
        assertReplayedPage(cache, laterId, laterPath, laterPage);
      } finally {
        storage.readCache = original;
      }
    }
  }

  private static TestPageOperation appendLaterPage(List<WriteableWALRecord> records,
      String name, long id, long unit) {
    var page = new TestPageOperation(0, id, unit, new LogSequenceNumber(-1, -1), 0);
    records.addAll(List.of(new AtomicUnitStartRecord(false, unit), page,
        new FileCreatedWALRecord(unit, name, id), new PageAllocatedWALRecord(0, id, unit),
        new AtomicUnitEndRecord(unit, false, null)));
    return page;
  }

  private static LogSequenceNumber replayRecords(AbstractStorage storage,
      List<WriteableWALRecord> records) throws IOException {
    for (int i = 0; i < records.size(); i++) {
      records.get(i).setLsn(new LogSequenceNumber(1, i + 1));
    }
    var wal = mockReplayWal(records);
    when(wal.read(records.getFirst().getLsn(), 1000)).thenReturn(records);
    when(wal.next(records.getLast().getLsn(), 1000)).thenReturn(List.of());
    return storage.restoreFrom(wal, records.getFirst().getLsn());
  }

  private static void assertReplayedPage(WOWCache cache, long id, Path path,
      TestPageOperation page) throws IOException {
    cache.flush(id);
    byte[] bytes = Files.readAllBytes(path);
    assertEquals(File.HEADER_SIZE + cache.pageSize(), bytes.length);
    assertEquals(page.getLsn(), DurablePage.getLogSequenceNumber(File.HEADER_SIZE, bytes));
  }

  /** A transitional creation leaves present bytes and logical membership unchanged. */
  @Test
  public void identityCreationReplayPreservesPresentContentWithoutHydration() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = (com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache) storage
          .getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12007);
      var name = PageFileNames.layout28(identity);
      long id = cache.externalFileId(identity.internalId());
      assertTrue(cache.resolveRecoveryFile(name, id, WriteCache.RecoveryFilePermission.RESTORE));
      var path = databasesPath.resolve(SOURCE).resolve(PageFileNames.layout28DiskName(identity));
      cache.pauseBackgroundFlush();
      var bytes = new byte[cache.pageSize()];
      Arrays.fill(bytes, (byte) 42);
      StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
      Files.write(path, bytes, java.nio.file.StandardOpenOption.APPEND);
      var before = Files.readAllBytes(path);
      List<WALRecord> unit = List.of(new AtomicUnitStartRecord(false, 1),
          new FileCreatedWALRecord(1, name, id), new AtomicUnitEndRecord(1, false, null));
      storage.restoreAtomicUnit(unit, new ModifiableBoolean());
      assertNull("creation dispatch must not admit the physical extent",
          cache.registeredFileId(name));
      storage.restoreAtomicUnit(unit, new ModifiableBoolean());
      assertTrue(Arrays.equals(before, Files.readAllBytes(path)));
      assertTrue(cache.admitExpectedFile(identity));
      assertEquals(1, cache.getFilledUpTo(id));
      assertEquals(id, cache.loadFile(name));
      cache.deleteFile(id);
    }
  }

  /** Real archives reject wrong names and ids before activation and accept unchanged pairs. */
  @Test
  public void identityRestoreArchiveValidatesNameAndExpectedId() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = (DiskStorage) storageOf(manager, SOURCE);
      var cache = storage.getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12009);
      var name = PageFileNames.layout28(identity);
      long id = cache.addFile(name, cache.externalFileId(identity.internalId()));
      var unit = backupPath.resolve(storage.fullBackup(backupPath));
      var original = Files.readAllBytes(unit);
      for (int variant = 0; variant < 3; variant++) {
        Files.write(unit, original);
        BackupUnitFiles.changeFileIdentity(
            unit, name, variant == 0 ? "wrong.pcl" : name, variant == 1 ? id + 1 : id);
        var restoredName = target + "-" + variant;
        if (variant < 2) {
          var changedName = variant == 0 ? "wrong.pcl" : name;
          BackupUnitFiles.rewriteArchive(unit, entries -> {
            var ordered = new java.util.LinkedHashMap<String, byte[]>();
            ordered.put(changedName, entries.remove(changedName));
            ordered.putAll(entries);
            entries.clear();
            entries.putAll(ordered);
          });
          var failure = assertThrows(IllegalArgumentException.class,
              () -> internalOf(manager).restore(target, backupPath.toString(), null, null));
          assertTrue(failure.getMessage(), failure.getMessage().contains(variant == 0
              ? "Not a canonical layout 28 logical name: wrong.pcl"
              : "Page-file name and id disagree: " + name));
          Files.write(unit, original);
          assertInterruptedRestoreAndRetry(manager, backupPath);
          manager.drop(target);
        } else {
          internalOf(manager).restore(restoredName, backupPath.toString(), null, null);
          assertRestoredLayoutAndData(manager, restoredName, StorageFormat.LAYOUT_28);
          assertTrue(Files.exists(databasesPath.resolve(restoredName)
              .resolve(PageFileNames.layout28DiskName(identity))));
        }
      }
    }
  }

  /** The archive reader rejects a wrong canonical name or id and admits unchanged identity pairs. */
  @Test
  public void identityRestoreArchiveReaderValidatesNameAndExpectedId() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = (DiskStorage) storageOf(manager, SOURCE);
      var cache = (com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache) storage
          .getWriteCache();
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12009);
      var name = PageFileNames.layout28(identity);
      long id = cache.addFile(name, cache.externalFileId(identity.internalId()));
      var entries = new java.util.LinkedHashMap<>(cache.files());
      StorageBirthTestSupport.detachRecoveryIdentity(cache, id);
      var first = entries.entrySet().iterator().next();
      var restore = DiskStorage.class.getDeclaredMethod("restoreFromIncrementalBackup",
          String.class, java.util.Locale.class,
          com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration.class,
          byte[].class, InputStream.class, boolean.class, StorageFormat.class, String.class);
      restore.setAccessible(true);
      var segments = backupWalSegments(wal -> {
        wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
        wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
      });
      for (int variant = 0; variant < 3; variant++) {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
          for (var entry : entries.entrySet()) {
            boolean corrupt = entry.getKey().equals(first.getKey());
            zip.putNextEntry(new java.util.zip.ZipEntry(
                corrupt && variant == 0 ? "wrong.pcl" : entry.getKey()));
            var prefix = new byte[2 * Long.BYTES];
            LongSerializer.serializeLiteral(
                entry.getValue() + (corrupt && variant == 1 ? 1 : 0), prefix, 0);
            // An inventory-only entry preserves the current length. Only the detached file is
            // empty. A zero length for a live component would remove its pages.
            long byteLength = entry.getKey().equals(name)
                ? 0 : cache.getFilledUpTo(entry.getValue()) * cache.pageSize();
            LongSerializer.serializeLiteral(byteLength, prefix, Long.BYTES);
            zip.write(prefix);
            zip.closeEntry();
          }
          for (var entry : segments.entrySet()) {
            zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
            zip.write(entry.getValue());
            zip.closeEntry();
          }
        }
        var input = new ByteArrayInputStream(bytes.toByteArray());
        if (variant < 2) {
          var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
              () -> restore.invoke(storage, "UTF-8", java.util.Locale.US,
                  storage.getContextConfiguration(), null, input, false, StorageFormat.LAYOUT_28,
                  "identity-test.ibu"));
          assertTrue(failure.getCause().toString(),
              failure.getCause() instanceof IllegalArgumentException);
        } else {
          restore.invoke(storage, "UTF-8", java.util.Locale.US,
              storage.getContextConfiguration(), null, input, false, StorageFormat.LAYOUT_28,
              "identity-test.ibu");
        }
      }
    }
  }

  /** Abort handles CLOSED, absent configuration and failed releases without skipping later owners. */
  @Test
  public void failedRestoreReleaseDoesNotDependOnConfigurationOrOpenStatus() throws Exception {
    var cache = mock(com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache.class);
    var wal = mock(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog.class);
    var storage = mock(DiskStorage.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    var trees = mock(
        com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkCollectionsBTreeManagerShared.class);
    for (var entry : java.util.Map.<String, Object>of(
        "stateLock", new com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock(),
        "indexEngines", new ArrayList<>(), "idGen", new AtomicOperationIdGen(),
        "linkCollectionsBTreeManager", trees, "writeCache", cache, "writeAheadLog", wal,
        "status", AbstractStorage.STATUS.CLOSED).entrySet()) {
      var field = AbstractStorage.class.getDeclaredField(entry.getKey());
      field.setAccessible(true);
      field.set(storage, entry.getValue());
    }
    var primary = new IllegalArgumentException("restore failed");
    var cacheFailure = new IllegalStateException("cache close failed");
    var walFailure = new IllegalStateException("WAL close failed");
    org.mockito.Mockito.doThrow(cacheFailure).when(cache).closeAfterFailedRestore(null, primary);
    org.mockito.Mockito.doThrow(walFailure).when(wal).closeAfterFailedRestore(primary);
    storage.closeAfterFailedRestore(primary);
    assertTrue(Arrays.asList(primary.getSuppressed()).contains(cacheFailure));
    assertTrue(Arrays.asList(primary.getSuppressed()).contains(walFailure));
    org.mockito.Mockito.verify(trees).close();
    org.mockito.Mockito.verify(wal).closeAfterFailedRestore(primary);
    org.mockito.Mockito.verify(cache, org.mockito.Mockito.never()).flush();
    org.mockito.Mockito.verify(cache, org.mockito.Mockito.never()).syncDataFiles();
    org.mockito.Mockito.verify((AbstractStorage) storage, org.mockito.Mockito.never())
        .checkpointChangedPages(org.mockito.ArgumentMatchers.anyLong());
    org.mockito.Mockito.verify((AbstractStorage) storage).postCloseSteps(false, true, 0);
    // With no resources acquired yet, abort still attempts the metadata release.
    storage.writeCache = null;
    storage.writeAheadLog = null;
    storage.closeAfterFailedRestore(primary);
    assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
  }

  /** Failed creation keeps birth authority, releases resources, and permits drop then restore. */
  @Test
  public void creationFailureReleasesRestoreTargetWithoutChangingBirthAuthority() throws Exception {
    try (var manager = openManager()) {
      createSourceDatabase(manager);
      storageOf(manager, SOURCE).fullBackup(backupPath);
      var config = com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig.builder()
          .addGlobalConfigurationParameter(
              com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_BLOB_COLLECTIONS_COUNT,
              -1)
          .build();
      var failure =
          assertThrows(com.jetbrains.youtrackdb.internal.core.exception.StorageException.class,
              () -> internalOf(manager).restore(target, backupPath.toString(), null, config));
      assertTrue(failure.getCause().getMessage(),
          failure.getCause().getMessage().contains("blob-collections count"));
      assertNull(internalOf(manager).getStorage(target));
      assertEquals(StorageAdmissionException.Reason.INTERRUPTED_BIRTH, admissionReasonOf(target));
      var openFailure = assertThrows(
          com.jetbrains.youtrackdb.internal.core.exception.DatabaseException.class,
          () -> manager.open(target, ADMIN, PASSWORD));
      assertEquals(StorageAdmissionException.Reason.INTERRUPTED_BIRTH,
          admissionReason(openFailure));
      manager.drop(target);
      internalOf(manager).restore(target, backupPath.toString(), null, null);
      assertRestoredLayoutAndData(manager, target, StorageFormat.LAYOUT_27);
    }
  }

  @Test
  public void negativeStoredLengthRefusesRestoreBeforeWritingTheFile() throws Exception {
    assertInvalidLayout28FileEntry(InvalidFileEntry.NEGATIVE_LENGTH);
  }

  @Test
  public void unalignedStoredLengthRefusesRestoreBeforeWritingTheFile() throws Exception {
    assertInvalidLayout28FileEntry(InvalidFileEntry.UNALIGNED_LENGTH);
  }

  @Test
  public void shortStoredLengthRefusesRestoreBeforeWritingTheFile() throws Exception {
    assertInvalidLayout28FileEntry(InvalidFileEntry.SHORT_LENGTH);
  }

  @Test
  public void pageAtStoredLengthRefusesRestoreBeforeWritingTheFile() throws Exception {
    assertInvalidLayout28FileEntry(InvalidFileEntry.INDEX_AT_LENGTH);
  }

  @Test
  public void pageFarPastStoredLengthRefusesRestoreBeforeWritingTheFile() throws Exception {
    assertInvalidLayout28FileEntry(InvalidFileEntry.INDEX_PAST_LENGTH);
  }

  @Test
  public void negativePageIndexRefusesRestoreBeforeWritingTheFile() throws Exception {
    assertInvalidLayout28FileEntry(InvalidFileEntry.NEGATIVE_INDEX);
  }

  @Test
  public void pageIndexAboveIntRangeRefusesRestoreBeforeWritingTheFile() throws Exception {
    assertInvalidLayout28FileEntry(InvalidFileEntry.INDEX_ABOVE_INT_RANGE);
  }

  private enum InvalidFileEntry {
    NEGATIVE_LENGTH, UNALIGNED_LENGTH, SHORT_LENGTH, INDEX_AT_LENGTH, INDEX_PAST_LENGTH, NEGATIVE_INDEX, INDEX_ABOVE_INT_RANGE;

    private String apply(Map<String, byte[]> entries, String file, int pageSize) {
      var bytes = entries.get(file);
      assertEquals("The fixture must contain exactly one page record", 24 + pageSize, bytes.length);
      assertEquals(pageSize, LongSerializer.deserializeLiteral(bytes, 8));
      assertEquals(0, LongSerializer.deserializeNative(bytes, 16));
      switch (this) {
        case NEGATIVE_LENGTH, UNALIGNED_LENGTH -> {
          long length = this == NEGATIVE_LENGTH ? -pageSize : pageSize + 1L;
          LongSerializer.serializeLiteral(length, bytes, 8);
          return "File length " + length + " must be a nonnegative multiple of " + pageSize + ".";
        }
        case SHORT_LENGTH -> {
          entries.put(file, Arrays.copyOf(bytes, 15));
          return "The file length is missing or short.";
        }
        default -> {
          long index = switch (this) {
            case INDEX_AT_LENGTH -> 1;
            case INDEX_PAST_LENGTH -> 128;
            case NEGATIVE_INDEX -> -1;
            case INDEX_ABOVE_INT_RANGE -> 1L << 32;
            default -> throw new AssertionError(this);
          };
          LongSerializer.serializeNative(index, bytes, 16);
          if (this == INDEX_ABOVE_INT_RANGE) {
            // The index fits the declared file but would wrap to zero at the cache boundary.
            LongSerializer.serializeLiteral((index + 1) * pageSize, bytes, 8);
            return "Page index " + index + " exceeds the supported maximum page index of "
                + Integer.MAX_VALUE + ".";
          }
          if (this == NEGATIVE_INDEX) {
            return "Page index " + index + " must be nonnegative.";
          }
          return "Page index " + index + " must be less than the stored file length of 1 pages.";
        }
      }
    }
  }

  private void assertInvalidLayout28FileEntry(InvalidFileEntry fault) throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var cache = storage.getWriteCache();
      var file = PageFileNames.layout28(BACKUP_FILE);
      long id = cache.addFile(file, cache.externalFileId(BACKUP_FILE.internalId()));
      var page = storage.getReadCache().loadOrAddForWrite(id, 0, cache, true, null);
      storage.getReadCache().releaseFromWrite(page, cache, true);
      var unit = backupPath.resolve(storage.fullBackup(backupPath));
      assertEquals(8, BackupUnitFiles.formatVersion(unit));
      var expected = new java.util.concurrent.atomic.AtomicReference<String>();
      BackupUnitFiles.rewriteArchive(unit, entries -> expected.set(
          fault.apply(entries, file, cache.pageSize())));

      var internal = internalOf(manager);
      var engineField = YouTrackDBInternalEmbedded.class.getDeclaredField("disk");
      engineField.setAccessible(true);
      var engine = (com.jetbrains.youtrackdb.internal.core.engine.Engine) engineField.get(internal);
      var observer = org.mockito.Mockito.spy(engine);
      var observedExtent = new java.util.concurrent.atomic.AtomicLong(-1);
      org.mockito.Mockito.doAnswer(invocation -> {
        var targetStorage = (DiskStorage) invocation.callRealMethod();
        targetStorage.observeFailedRestoreForTesting(observed -> {
          // Read the logical extent before abort discards cached pages.
          var targetCache = observed.getWriteCache();
          observedExtent.set(targetCache.exists(file)
              ? targetCache.getFilledUpTo(targetCache.fileIdByName(file)) : 0);
        });
        return targetStorage;
      }).when(observer).createStorage(org.mockito.ArgumentMatchers.anyString(),
          org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
          org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.same(internal));

      engineField.set(internal, observer);
      try {
        var failure = assertThrows(StorageException.class,
            () -> internal.restore(target, backupPath.toString(), null, null));
        assertEquals(StorageException.class, failure.getClass());
        assertTrue(failure.getMessage(),
            failure.getMessage().contains("Error during restore from backup"));
        assertNotNull(failure.getCause());
        assertEquals(IOException.class, failure.getCause().getClass());
        assertEquals("Backup unit " + unit.getFileName() + ", file " + file + ": " + expected.get(),
            failure.getCause().getMessage());
      } finally {
        engineField.set(internal, engine);
      }
      assertEquals("the refused record must not allocate a page", 0, observedExtent.get());
      assertNull("failed restore must unregister its target", internal.getStorage(target));
      assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE, admissionReasonOf(target));
      var refusal =
          assertThrows(com.jetbrains.youtrackdb.internal.core.exception.DatabaseException.class,
              () -> manager.open(target, ADMIN, PASSWORD));
      assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE, admissionReason(refusal));
    }
  }

  /** Partial page data fails publicly and leaves no resources blocking a same-process restart. */
  @Test
  public void incompletePageRecordReleasesRestoreTarget() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var unit = backupPath.resolve(storage.fullBackup(backupPath));
      var original = Files.readAllBytes(unit);
      var name = storage.getWriteCache().files().keySet().iterator().next();
      BackupUnitFiles.rewriteArchive(unit, entries -> {
        var bytes = entries.get(name);
        entries.put(name, Arrays.copyOf(bytes, bytes.length + 1));
      });
      var failure =
          assertThrows(com.jetbrains.youtrackdb.internal.core.exception.StorageException.class,
              () -> internalOf(manager).restore(target, backupPath.toString(), null, null));
      assertTrue(failure.getMessage(), failure.getMessage().contains("Can not read data from file "
          + name));
      Files.write(unit, original);
      assertInterruptedRestoreAndRetry(manager, backupPath);
    }
  }

  /** A replay exception stops backup restore, while the same-process clean retry succeeds. */
  @Test
  public void walReplayErrorReleasesRestoreTarget() throws Exception {
    try (var manager = openManager()) {
      prepareBackupWal(manager, wal -> {
        wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
        wal.log(new PageAllocatedWALRecord(0, BACKUP_FILE.internalId(), BACKUP_UNIT));
        backupUpdate(wal);
        wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
      }, entries -> {
      });
      var goodBackup = Files.createDirectory(root.resolve("good"));
      storageOf(manager, SOURCE).fullBackup(goodBackup);
      var injected = new IllegalStateException("injected backup replay failure");
      try (var identities = org.mockito.Mockito.mockStatic(PageFileIdentity.class,
          org.mockito.Mockito.CALLS_REAL_METHODS)) {
        identities.when(() -> PageFileIdentity.decode(BACKUP_FILE.internalId()))
            .thenThrow(injected);
        var failure = assertThrows(StorageException.class,
            () -> internalOf(manager).restore(target, backupPath.toString(), null, null));
        var replayFailure = failure.getCause();
        assertTrue(String.valueOf(replayFailure), replayFailure instanceof IOException);
        assertTrue(replayFailure.getMessage(),
            replayFailure.getMessage().contains("WAL replay failed at record"));
        assertSame(injected, replayFailure.getCause());
      }
      assertInterruptedRestoreAndRetry(manager, goodBackup);
    }
  }

  /** Every checkpoint observer fires before status checks or resource access can skip its body. */
  @Test
  public void checkpointEntryObserverCoversEveryCheckpointRoute() throws Exception {
    AbstractStorage storage = mock(DiskStorage.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    var entries = new java.util.ArrayList<String>();
    var stop = new AssertionError("stop at checkpoint entry");
    storage.observeCheckpointEntriesForTesting(entry -> {
      entries.add(entry);
      throw stop;
    });
    for (org.junit.function.ThrowingRunnable checkpoint : List.<
        org.junit.function.ThrowingRunnable>of(
            storage::requestCheckpoint, storage::makeFuzzyCheckpoint, storage::flushAllData,
            storage::runWALVacuum, () -> storage.checkpointChangedPages(0),
            () -> storage.saveCheckpointFloor(0))) {
      org.junit.Assert.assertSame(stop, assertThrows(AssertionError.class, checkpoint));
    }
    assertEquals(List.of("requestCheckpoint", "makeFuzzyCheckpoint", "flushAllData",
        "runWALVacuum", "checkpointChangedPages", "saveCheckpointFloor"), entries);
  }

  /**
   * A real damaged WAL page fails public restore. Dirty target pages are discarded before retry,
   * and the abort never enters a cache flush or any storage checkpoint entry point.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void brokenWalPageDiscardsTargetPagesWithoutPersistence() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = storageOf(manager, SOURCE);
      var unit = backupPath.resolve(source.fullBackup(backupPath));
      var original = Files.readAllBytes(unit);
      BackupUnitFiles.rewriteArchive(unit, entries -> {
        var damaged = entries.entrySet().stream()
            .filter(entry -> entry.getKey().endsWith(".wal") && entry.getValue().length > 0)
            .findFirst().orElseThrow();
        // Corrupt the magic number. The archive helper repairs the outer hashes.
        damaged.getValue()[0] ^= 1;
      });
      var internal = internalOf(manager);
      var engineField = YouTrackDBInternalEmbedded.class.getDeclaredField("disk");
      engineField.setAccessible(true);
      var engine = (com.jetbrains.youtrackdb.internal.core.engine.Engine) engineField.get(internal);
      var wrapper = org.mockito.Mockito.spy(engine);
      var captured = new java.util.concurrent.atomic.AtomicReference<DiskStorage>();
      var checkpointEntries = new java.util.concurrent.ConcurrentLinkedQueue<String>();
      org.mockito.Mockito.doAnswer(invocation -> {
        var storage = (DiskStorage) invocation.callRealMethod();
        captured.set(storage);
        storage.observeFailedRestoreForTesting(observed -> {
          try {
            var cache =
                (com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache) observed
                    .getWriteCache();
            cache.pauseBackgroundFlush();
            assertEquals(AbstractStorage.STATUS.CLOSING, storage.getStatus());
            for (var taskName : List.of("fuzzyCheckpointTask", "recordsGcTask")) {
              var task = (java.util.concurrent.Future<?>) fieldValue(storage, taskName);
              if (task != null) {
                assertTrue(taskName, task.isCancelled());
              }
            }
            assertFalse("target must contain dirty pages",
                ((java.util.Map<?, ?>) fieldValue(cache, "writeCachePages")).isEmpty());
            assertTrue("target must hold read-cache frames", readPagesFor(storage) > 0);
            var observedCache = org.mockito.Mockito.spy(cache);
            var cacheField = AbstractStorage.class.getDeclaredField("writeCache");
            cacheField.setAccessible(true);
            cacheField.set(storage, observedCache);
            // Observe calls at entry, even when CLOSING makes a checkpoint return immediately.
            storage.observeCheckpointEntriesForTesting(checkpointEntries::add);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        });
        return storage;
      }).when(wrapper).createStorage(org.mockito.ArgumentMatchers.anyString(),
          org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
          org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.same(internal));
      engineField.set(internal, wrapper);
      try {
        var failure = assertThrows(StorageException.class,
            () -> internal.restore(target, backupPath.toString(), null, null));
        var readFailure = failure.getCause();
        assertTrue(String.valueOf(readFailure),
            readFailure instanceof RecoveryWALEvidence.ReadFailure);
        assertTrue(readFailure.getMessage(),
            readFailure.getMessage().contains("Cannot read WAL evidence at"));
        assertTrue(readFailure.getMessage(),
            readFailure.getMessage().contains("last readable record"));
        var cause = readFailure.getCause();
        assertNotNull(cause);
        assertTrue(cause.getMessage(), cause.getMessage().contains("BROKEN_PAGE"));
        assertEquals(Arrays.toString(failure.getSuppressed()), 0, failure.getSuppressed().length);
        assertEquals(Arrays.toString(readFailure.getSuppressed()), 0,
            readFailure.getSuppressed().length);
        var failed = captured.get();
        assertNotNull(failed);
        assertTrue("abort must not enter checkpoints: " + checkpointEntries,
            checkpointEntries.isEmpty());
        org.mockito.Mockito.verify(failed.getWriteCache(), org.mockito.Mockito.never()).flush();
        org.mockito.Mockito.verify(failed.getWriteCache(), org.mockito.Mockito.never())
            .syncDataFiles();
        assertEquals(0, readPagesFor(failed));
        assertTrue(((java.util.Map<?, ?>) fieldValue(failed.getWriteCache(),
            "writeCachePages")).isEmpty());
        assertTrue(((java.util.Map<?, ?>) fieldValue(failed.getWriteCache(),
            "dirtyPages")).isEmpty());
        assertEquals(0, failed.getWriteCache().getExclusiveWriteCachePagesSize());
      } finally {
        engineField.set(internal, engine);
      }
      Files.write(unit, original);
      assertInterruptedRestoreAndRetry(manager, backupPath);
    }
  }

  private static Object fieldValue(Object object, String name) throws Exception {
    var field = object.getClass();
    while (field != null) {
      try {
        var member = field.getDeclaredField(name);
        member.setAccessible(true);
        return member.get(object);
      } catch (NoSuchFieldException ignored) {
        field = field.getSuperclass();
      }
    }
    throw new NoSuchFieldException(name);
  }

  @SuppressWarnings("unchecked")
  private static long readPagesFor(AbstractStorage storage) throws Exception {
    var data = (com.jetbrains.youtrackdb.internal.common.collection.ConcurrentFilePageMap<
        com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry>) fieldValue(
            storage.getReadCache(), "data");
    var count = new java.util.concurrent.atomic.AtomicLong();
    data.forEach((fileId, pageIndex, entry) -> {
      if (com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache
          .extractStorageId(fileId) == storage.getWriteCache().getId()) {
        count.incrementAndGet();
      }
    });
    return count.get();
  }

  /** A post-loop configuration rejection also releases the cache, WAL and directory lock. */
  @Test
  public void invalidRestoredConfigurationReleasesTarget() throws Exception {
    try (var manager = openManager()) {
      createSourceDatabase(manager);
      storageOf(manager, SOURCE).fullBackup(backupPath);
      createUnusableBackup(manager);
      var failure =
          assertThrows(
              com.jetbrains.youtrackdb.internal.core.exception.InconsistentStorageMetadataException.class,
              () -> internalOf(manager).restore(target, unusableBackupPath.toString(), null, null));
      assertTrue(failure.getMessage(), failure.getMessage().contains("23"));
      assertInterruptedRestoreAndRetry(manager, backupPath);
    }
  }

  /** Verifies inactive admission and exercises lock and resource reuse in the same process. */
  private void assertInterruptedRestoreAndRetry(YouTrackDBImpl manager, Path backup)
      throws Exception {
    assertNull("failed restore must unregister its target", internalOf(manager).getStorage(target));
    assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE, admissionReasonOf(target));
    var failure =
        assertThrows(com.jetbrains.youtrackdb.internal.core.exception.DatabaseException.class,
            () -> manager.open(target, ADMIN, PASSWORD));
    assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE, admissionReason(failure));
    internalOf(manager).restartInterruptedRestore(target, backup.toString(), null, null);
    try (var session = manager.open(target, ADMIN, PASSWORD);
        var rows = session.query("select from " + RECORD_CLASS)) {
      assertEquals("restored", rows.next().getProperty("value"));
      assertFalse(rows.hasNext());
    }
  }

  private static final PageFileIdentity BACKUP_FILE =
      new PageFileIdentity(PageFileRole.RECORD_DATA, 100000);
  private static final long BACKUP_UNIT = 1000000;
  private static final String PREFIX_FILE = "restore-prefix.dat";
  private static final String INCREMENT_CLASS = "IncrementClass";
  /** A fresh collection page stores this value at the offset that the WAL update changes. */
  private static final int ARCHIVED_VALUE = -1;
  private static final int WAL_ONLY_VALUE = 0x12345678;
  /** The record limit of one replay fetch in AbstractStorage.RecoveryWALCursor. */
  private static final int REPLAY_FETCH_LIMIT = 1_000;

  @FunctionalInterface
  private interface BackupRecords {
    void append(WriteAheadLog wal) throws Exception;
  }

  /**
   * Builds a real admitted backup, then replaces only its embedded WAL with selected records.
   * ZIP CRCs and the outer hashes are repaired so failures reach WAL evidence or replay.
   */
  private void prepareBackupWal(YouTrackDBImpl manager, BackupRecords records,
      java.util.function.Consumer<java.util.Map<String, byte[]>> change) throws Exception {
    try (var paths = Files.list(backupPath)) {
      for (var path : paths.toList()) {
        Files.delete(path);
      }
    }
    try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
        StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
    }
    storageOf(manager, SOURCE).fullBackup(backupPath);
    var segments = backupWalSegments(records);
    var unit = backupPath.resolve(backupFileNames().next());
    com.jetbrains.youtrackdb.internal.core.storage.disk.BackupUnitFiles.rewriteZipEntries(unit,
        entries -> {
          entries.keySet().removeIf(name -> name.endsWith(".wal"));
          entries.putAll(segments);
          change.accept(entries);
        });
  }

  private java.util.Map<String, byte[]> backupWalSegments(BackupRecords records) throws Exception {
    var directory = Files.createDirectory(root.resolve("wal-" + UUID.randomUUID()));
    try (var wal = openBackupWal(directory)) {
      records.append(wal);
    }
    var segments = new java.util.LinkedHashMap<String, byte[]>();
    try (var paths = Files.list(directory)) {
      for (var path : paths.filter(p -> p.toString().endsWith(".wal")).sorted().toList()) {
        segments.put(path.getFileName().toString(), Files.readAllBytes(path));
      }
    }
    return segments;
  }

  private static CASDiskWriteAheadLog openBackupWal(Path directory) throws IOException {
    return new CASDiskWriteAheadLog("backupEvidence", directory, directory,
        ContextConfiguration.WAL_DEFAULT_NAME, 100, 64, null, null, Integer.MAX_VALUE,
        Integer.MAX_VALUE, 20, true, java.util.Locale.US, -1, 1000, false, false, false, 10);
  }

  private static void backupUpdate(WriteAheadLog wal) throws Exception {
    var changes =
        new com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALPageChangesPortion();
    changes.setIntValue(null, 0x12345678,
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage.NEXT_FREE_POSITION);
    wal.log(
        new com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.UpdatePageRecord(
            0, BACKUP_FILE.internalId(), BACKUP_UNIT, changes, new LogSequenceNumber(0, 0)));
  }

  /** Supplies a zero-length archived file with its independent restore admission authority. */
  private static void archiveBackupFile(java.util.Map<String, byte[]> entries) {
    var bytes = new byte[2 * Long.BYTES];
    com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer.serializeLiteral(
        BACKUP_FILE.internalId(), bytes, 0);
    entries.put(PageFileNames.layout28(BACKUP_FILE), bytes);
  }

  /**
   * An incomplete archived page fails before WAL replay on either layout. Cleanup must close
   * the incomplete target without publishing a checkpoint or making it available to open.
   */
  @Test
  public void incompleteArchivedPageClosesFailedRestoreOnBothLayouts() throws Exception {
    for (var format : StorageFormat.values()) {
      try (var manager = openManager()) {
        try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, format)) {
          createSourceDatabase(manager);
        }
        var storage = storageOf(manager, SOURCE);
        storage.fullBackup(backupPath);
        var fileNames = storage.getWriteCache().files().keySet();
        var unit = backupPath.resolve(backupFileNames().next());
        com.jetbrains.youtrackdb.internal.core.storage.disk.BackupUnitFiles.rewriteZipEntries(unit,
            entries -> {
              var file = entries.keySet().stream().filter(fileNames::contains).findFirst()
                  .orElseThrow();
              // Preserve the entry prefix and leave one byte of the first page record.
              int prefixSize = format == StorageFormat.LAYOUT_28 ? 16 : 8;
              entries.put(file, Arrays.copyOf(entries.get(file), prefixSize + 1));
            });
        assertBackupWalFailure(manager, "Can not read data from file");
        manager.drop(target);
        manager.drop(SOURCE);
      }
      try (var paths = Files.list(backupPath)) {
        for (var path : paths.toList()) {
          Files.delete(path);
        }
      }
    }
  }

  /** Every backup stop must close cleanly and leave a dirty, interrupted restore target. */
  private Throwable assertBackupWalFailure(YouTrackDBImpl manager, String expected)
      throws IOException {
    var failure = assertThrows(RuntimeException.class,
        () -> internalOf(manager).restore(target, backupPath.toString(), null, null));
    assertTrue(rootMessage(failure), rootMessage(failure).contains(expected));
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      assertEquals("failed-restore cleanup must not add a suppressed shutdown failure",
          0, cause.getSuppressed().length);
    }
    // The failed target is unregistered and closed, so no live metadata handle owns this file.
    assertTrue("a failed restore must retain the recovery indication",
        Files.readAllBytes(databasesPath.resolve(target).resolve("dirty.fl"))[12] != 0);
    assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE, admissionReasonOf(target));
    var openFailure = assertThrows(RuntimeException.class,
        () -> manager.open(target, ADMIN, PASSWORD));
    assertEquals(StorageAdmissionException.Reason.INTERRUPTED_RESTORE,
        admissionReason(openFailure));
    return failure;
  }

  /**
   * Whole-range page zero creates an unarchived file even when its allocation follows the update.
   * A separate archived file opens without any page-zero evidence in the backup WAL.
   */
  @Test
  public void backupWalCreatesFromPageZeroAndOpensArchivedFileWithoutEvidence() throws Exception {
    for (boolean archived : new boolean[] {false, true}) {
      try (var manager = openManager()) {
        prepareBackupWal(manager, wal -> {
          wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
          backupUpdate(wal);
          if (!archived) {
            wal.log(new PageAllocatedWALRecord(0, BACKUP_FILE.internalId(), BACKUP_UNIT));
          }
          wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
        }, entries -> {
          if (archived) {
            archiveBackupFile(entries);
          }
        });
        internalOf(manager).restore(target, backupPath.toString(), null, null);
        assertRestoredLayoutAndData(manager, target, StorageFormat.LAYOUT_28);
        try (var session = manager.open(target, ADMIN, PASSWORD)) {
          var storage = session.getStorage();
          var cache = storage.getWriteCache();
          long id = cache.externalFileId(BACKUP_FILE.internalId());
          var page = storage.getReadCache().loadForRead(id, 0, cache, false);
          try {
            assertEquals(0x12345678, page.getCachePointer().getBuffer().getInt(
                com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage.NEXT_FREE_POSITION));
          } finally {
            storage.getReadCache().releaseFromRead(page);
          }
        }
        manager.drop(target);
        manager.drop(SOURCE);
      }
    }
  }

  /** A file absent from the full backup is created solely from a later increment's WAL. */
  @Test
  public void backupWalCreatesFileIntroducedAfterFullBackup() throws Exception {
    assertIncrementalWalCreation(false);
  }

  /** Cancelled-file redo is skipped while a surviving WAL-only file restores from the increment. */
  @Test
  public void incrementalWalCancellationAndSurvivingCreationRestoreTogether() throws Exception {
    assertIncrementalWalCreation(true);
  }

  private void assertIncrementalWalCreation(boolean cancel) throws Exception {
    var cancelled = new PageFileIdentity(PageFileRole.RECORD_DATA, 12043);
    try (var manager = openManager()) {
      try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
          StorageFormat.LAYOUT_28)) {
        createSourceDatabase(manager);
      }
      var storage = (DiskStorage) storageOf(manager, SOURCE);
      var seed = new PageFileIdentity(PageFileRole.RECORD_DATA, 12012);
      writeBackupPages(manager, storage, seed, true, 1);
      storage.fullBackup(backupPath);
      // A changed baseline page guarantees that the incremental scan reads a page.
      writeBackupPages(manager, storage, seed, false, 2);
      var created = new java.util.concurrent.atomic.AtomicBoolean();
      var original = storage.readCache;
      var delegate = delegatesTo(original);
      // The file inventory is fixed before the first archived page is read. Commit a real
      // creation there so only the increment's unmodified writer WAL can supply the new file.
      storage.readCache = mock(ReadCache.class, call -> {
        if (call.getMethod().getName().equals("silentLoadForRead")
            && created.compareAndSet(false, true)) {
          var wal = storage.getWALInstance();
          var before = wal.end();
          if (cancel) {
            WalTestUtils.commitFixtureChange(manager, storage, op -> {
              long file = op.addFile(PageFileNames.layout28(cancelled), false);
              var page = op.allocatePageForWrite(file, 0);
              try {
                new PaginatedCollectionStateV2(page).setFileSize(99);
              } finally {
                op.releasePageFromWrite(page);
              }
              op.flushPendingOperations();
              op.deleteFile(file);
              return file;
            });
            assertFalse("The cancelled source file must have no disk path",
                Files.exists(storage.getStoragePath()
                    .resolve(PageFileNames.layout28DiskName(cancelled))));
          }
          long id = writeBackupPages(manager, storage, BACKUP_FILE, true, 0x12345678);
          wal.flush();
          var records = wal.next(before, 1_000);
          if (cancel) {
            assertEquals("The increment must retain exactly one real cancellation record", 1,
                records.stream().filter(record -> record instanceof FileDeletedWALRecord drop
                    && storage.getWriteCache().internalFileId(drop.getFileId())
                        == cancelled.internalId())
                    .count());
          }
          assertFalse("Real layout 28 WAL must omit creation records",
              records.stream().anyMatch(FileCreatedWALRecord.class::isInstance));
          assertTrue("Real writer WAL must retain page-zero allocation",
              records.stream().anyMatch(record -> record instanceof PageAllocatedWALRecord page
                  && page.getPageIndex() == 0
                  && storage.getWriteCache().fileIdsAreEqual(id, page.getFileId())));
        }
        return delegate.answer(call);
      });
      final String increment;
      try {
        increment = storage.backup(backupPath);
      } finally {
        storage.readCache = original;
      }
      assertTrue("Creation must run inside the incremental scan", created.get());
      com.jetbrains.youtrackdb.internal.core.storage.disk.BackupUnitFiles.rewriteZipEntries(
          backupPath.resolve(increment), entries -> {
            assertFalse("The new file must not have archive admission",
                entries.containsKey(PageFileNames.layout28(BACKUP_FILE)));
            if (cancel) {
              assertFalse("The cancelled file must not have archive admission",
                  entries.containsKey(PageFileNames.layout28(cancelled)));
            }
            assertTrue("The increment must contain the real writer WAL",
                entries.keySet().stream().anyMatch(name -> name.endsWith(".wal")));
          });
      internalOf(manager).restore(target, backupPath.toString(), null, null);
      assertRestoredLayoutAndData(manager, target, StorageFormat.LAYOUT_28);
    }
    try (var manager = openManager();
        var session = manager.open(target, ADMIN, PASSWORD)) {
      var storage = session.getStorage();
      var cache = storage.getWriteCache();
      assertTrue(cache.admitExpectedFile(BACKUP_FILE));
      assertEquals("The new file must retain its real page-operation payload", 0x12345678,
          readBackupPageValue(manager, (DiskStorage) storage,
              cache.externalFileId(BACKUP_FILE.internalId()), 0));
      if (cancel) {
        assertFalse("Cancelled redo must not recreate its disk file",
            Files.exists(databasesPath.resolve(target)
                .resolve(PageFileNames.layout28DiskName(cancelled))));
        assertFalse(cache.exists(PageFileNames.layout28(cancelled)));
      }
    }
  }

  /** An error reported after the checkpoint must still close the WAL and reach CLOSED. */
  @Test
  public void shutdownReadsErrorReportedAfterCheckpoint() throws Exception {
    try (var manager = openManager()) {
      createSourceDatabase(manager);
      var storage = storageOf(manager, SOURCE);
      var wal = storage.writeAheadLog;
      storage.setAfterShutdownRemarkActionForTesting(
          () -> storage.onException(new IOException("late shutdown flush failure")));
      try {
        storage.doShutdown();
        assertEquals(com.jetbrains.youtrackdb.internal.core.storage.Storage.STATUS.CLOSED,
            storage.getStatus());
        var closedWal = assertThrows(IllegalStateException.class,
            () -> wal.preflightCut(Long.MAX_VALUE));
        assertEquals("Cannot preflight a closed disk WAL", closedWal.getMessage());
        assertTrue(Files.readAllBytes(databasesPath.resolve(SOURCE).resolve("dirty.fl"))[12] != 0);
      } finally {
        // Also release the target on a regression failure so the leak checker stays informative.
        if (storage.getStatus()
            != com.jetbrains.youtrackdb.internal.core.storage.Storage.STATUS.CLOSED) {
          storage.doShutdown();
        }
      }
    }
  }

  /** A full backup reads a pending page file and restores every byte of that file. */
  @Test(timeout = 120_000)
  public void fullBackupRestoresPendingPageFileBytes() throws Exception {
    restorePendingPageFiles(false);
  }

  /** An incremental unit updates the base file and adds a second file that is still pending. */
  @Test(timeout = 120_000)
  public void incrementalBackupRestoresChangedBaseFileAndPendingPageFileBytes() throws Exception {
    restorePendingPageFiles(true);
  }

  private void restorePendingPageFiles(boolean incremental) throws Exception {
    // Backup rotates the WAL. Prevent that rotation from requesting a checkpoint that flushes pages.
    var config = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT, false)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL, 3600)
        .addGlobalConfigurationParameter(
            GlobalConfiguration.STORAGE_BACKUP_MINIMUM_TIMEOUT_INTERVAL,
            0)
        .addGlobalConfigurationParameter(
            GlobalConfiguration.STORAGE_MAKE_FULL_CHECKPOINT_AFTER_CREATE,
            false)
        .addGlobalConfigurationParameter(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL,
            0)
        .build();
    var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 12010);
    var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 12011);
    try (var manager = openManager()) {
      try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
          StorageFormat.LAYOUT_28)) {
        manager.create(SOURCE, DatabaseType.DISK, config, ADMIN, PASSWORD, ADMIN);
      }
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var cache = source.getWriteCache();
      try (AutoCloseable resumeFlush = cache::resumeBackgroundFlush) {
        cache.pauseBackgroundFlush();
        // Only the base backup supplies page 1. The incremental unit changes page 0.
        long firstId = writeBackupPages(manager, source, first, true, 42, 45);
        assertEquals("The base must contain the original value", 42,
            readBackupPageValue(manager, source, firstId, 0));
        assertEquals("The base must contain the unchanged second page", 45,
            readBackupPageValue(manager, source, firstId, 1));
        var base = observePendingBackupPage(source, first, firstId,
            () -> source.fullBackup(backupPath));
        assertEquals(List.of(base), IteratorUtils.toList(backupFileNames()));

        cache.flush(firstId);
        var firstPath = source.getStoragePath().resolve(PageFileNames.layout28DiskName(first));
        assertEquals("The flushed base source must contain two pages",
            File.HEADER_SIZE + 2L * cache.pageSize(), Files.size(firstPath));
        byte[] secondBytes = null;
        if (incremental) {
          writeBackupPages(manager, source, first, false, 43);
          assertEquals("The incremental unit must contain the new value", 43,
              readBackupPageValue(manager, source, firstId, 0));
          long secondId = writeBackupPages(manager, source, second, true, 44);
          assertTrue("The base file must exist before the incremental backup",
              Files.isRegularFile(firstPath));
          var tail = observePendingBackupPage(source, second, secondId,
              () -> source.backup(backupPath));
          assertEquals("The backup directory must contain the original base and one tail",
              Stream.of(base, tail).sorted().toList(), IteratorUtils.toList(backupFileNames()));
          cache.flush(firstId);
          cache.flush(secondId);
          secondBytes = Files.readAllBytes(
              source.getStoragePath().resolve(PageFileNames.layout28DiskName(second)));
        }
        var firstBytes = Files.readAllBytes(firstPath);

        // Restore admission checks that the first unit is full and the tail starts at its end LSN.
        internalOf(manager).restore(target, backupPath.toString(), config);
        var restored = storageOf(manager, target);
        assertEquals(StorageFormat.LAYOUT_28, restored.getStorageFormat());
        assertFalse(restored.getContextConfiguration().getValueAsBoolean(
            GlobalConfiguration.STORAGE_MAKE_FULL_CHECKPOINT_AFTER_CREATE));
        // Zero disables periodic flushing from target creation through restore.
        assertEquals(0, restored.getContextConfiguration().getValueAsInteger(
            GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL));
        var restoredPath = databasesPath.resolve(target);
        assertArrayEquals("Restored base-file bytes", firstBytes,
            Files.readAllBytes(restoredPath.resolve(PageFileNames.layout28DiskName(first))));
        if (incremental) {
          assertArrayEquals("Restored incremental-file bytes", secondBytes,
              Files.readAllBytes(restoredPath.resolve(PageFileNames.layout28DiskName(second))));
        }
      }
    }
  }

  /** A configuration-load refusal must close without a second failure or a clean marker. */
  @Test
  public void configurationLoadFailureKeepsRestoreDirty() throws Exception {
    try (var manager = openManager()) {
      try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
          StorageFormat.LAYOUT_28)) {
        createSourceDatabase(manager);
      }
      var storage = storageOf(manager, SOURCE);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(
          operation -> ((CollectionBasedStorageConfiguration) storage.configuration)
              .updateVersionForTesting(operation, 23));
      storage.fullBackup(backupPath);
      assertBackupWalFailure(manager,
          "The storage configuration reports storage layout version 23");
    }
  }

  /** Evidence and replay both cross a real numeric WAL segment gap without losing page redo. */
  @Test
  public void backupWalReplaysAcrossNumericSegmentGap() throws Exception {
    try (var manager = openManager()) {
      prepareBackupWal(manager, wal -> {
        wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
        backupUpdate(wal);
        wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
        wal.moveLsnAfter(new LogSequenceNumber(wal.end().getSegment() + 10, 0));
        wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT + 1));
        wal.log(new PageAllocatedWALRecord(0, BACKUP_FILE.internalId(), BACKUP_UNIT + 1));
        wal.log(new AtomicUnitEndRecord(BACKUP_UNIT + 1, false, null));
        // Page-zero permission must survive the gap and authorize this earlier unit's redo.
      }, entries -> {
        var segments = entries.keySet().stream().filter(name -> name.endsWith(".wal"))
            .map(name -> Long.parseLong(name.split("\\.")[1])).sorted().toList();
        assertTrue("fixture must contain a numeric segment gap",
            segments.getLast() - segments.getFirst() > segments.size() - 1);
      });
      internalOf(manager).restore(target, backupPath.toString(), null, null);
      assertRestoredLayoutAndData(manager, target, StorageFormat.LAYOUT_28);
      try (var session = manager.open(target, ADMIN, PASSWORD)) {
        var storage = session.getStorage();
        var cache = storage.getWriteCache();
        assertTrue(cache.admitExpectedFile(BACKUP_FILE));
        var page = storage.getReadCache().loadForRead(
            cache.externalFileId(BACKUP_FILE.internalId()), 0, cache, false);
        try {
          assertEquals(0x12345678, page.getCachePointer().getBuffer().getInt(
              com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage.NEXT_FREE_POSITION));
        } finally {
          storage.getReadCache().releaseFromRead(page);
        }
      }
    }
  }

  /** A later committed deletion skips obsolete allocations and updates, present or absent. */
  @Test
  public void backupWalDeletionWinsBeforeFileAccess() throws Exception {
    for (boolean present : new boolean[] {true, false}) {
      try (var manager = openManager()) {
        prepareBackupWal(manager, wal -> {
          wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
          wal.log(new PageAllocatedWALRecord(1, BACKUP_FILE.internalId(), BACKUP_UNIT));
          backupUpdate(wal);
          wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
          wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT + 1));
          wal.log(new FileDeletedWALRecord(BACKUP_UNIT + 1, BACKUP_FILE.internalId()));
          wal.log(new AtomicUnitEndRecord(BACKUP_UNIT + 1, false, null));
        }, entries -> {
          if (present) {
            archiveBackupFile(entries);
          }
        });
        // Fail specifically on backup replay resolution, not on archive admission or deletion.
        // A present file must be skipped before even this identity-resolution interaction.
        try (var identities = org.mockito.Mockito.mockStatic(PageFileIdentity.class,
            org.mockito.Mockito.CALLS_REAL_METHODS)) {
          identities.when(() -> PageFileIdentity.decode(BACKUP_FILE.internalId()))
              .thenAnswer(invocation -> {
                assertFalse("a later deletion must prevent replay file resolution",
                    StackWalker.getInstance().walk(frames -> frames.anyMatch(
                        frame -> frame.getMethodName().equals("resolveRecoveryFile"))));
                return invocation.callRealMethod();
              });
          internalOf(manager).restore(target, backupPath.toString(), null, null);
        }
        assertRestoredLayoutAndData(manager, target, StorageFormat.LAYOUT_28);
        assertFalse(Files.exists(databasesPath.resolve(target)
            .resolve(PageFileNames.layout28DiskName(BACKUP_FILE))));
        manager.drop(target);
        manager.drop(SOURCE);
      }
    }
  }

  /** A transitional creation record and a partial-leading page zero cannot hide a lost file. */
  @Test
  public void backupWalMissingFileReportsIdentityAndBounds() throws Exception {
    try (var manager = openManager()) {
      prepareBackupWal(manager, wal -> {
        wal.log(new FileCreatedWALRecord(BACKUP_UNIT, PageFileNames.layout28(BACKUP_FILE),
            BACKUP_FILE.internalId()));
        wal.log(new PageAllocatedWALRecord(0, BACKUP_FILE.internalId(), BACKUP_UNIT));
        backupUpdate(wal);
        wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
      }, entries -> {
      });
      var failure =
          assertBackupWalFailure(manager, "page-0 allocation evidence is absent or unusable");
      var message = rootMessage(failure);
      for (var fact : List.of(BACKUP_FILE.toString(), "kind " + BACKUP_FILE.kind(),
          PageFileNames.layout28DiskName(BACKUP_FILE), "replay bounds [",
          "Restoration from backup is required", "last successfully applied record",
          "evidence readable end")) {
        assertTrue(message, message.contains(fact));
      }
    }
  }

  /**
   * A broken page, cut record followed by content, and a torn final page all reject the restore.
   * The otherwise valid complete prefix must never turn any of these stops into success.
   */
  @Test
  public void backupWalRejectsEveryEvidenceStop() throws Exception {
    for (int scenario = 0; scenario < 3; scenario++) {
      final int selected = scenario;
      final var bad = new LogSequenceNumber[1];
      try (var manager = openManager()) {
        prepareBackupWal(manager, wal -> {
          wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
          wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
          wal.appendNewSegment();
          bad[0] = wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT + 1));
          if (selected < 2) {
            wal.appendNewSegment();
            wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT + 2));
            wal.log(new AtomicUnitEndRecord(BACKUP_UNIT + 2, false, null));
          }
        }, entries -> {
          var bytes = entries.get(
              com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration.WAL_DEFAULT_NAME
                  + "." + bad[0].getSegment() + ".wal");
          if (selected == 1) {
            // A checksum-valid length extends past the immutable segment extent.
            var buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.nativeOrder());
            buffer.putInt(bad[0].getPosition(), 1000000);
            int length = buffer.getShort(
                com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.CASWALPage.PAGE_SIZE_OFFSET);
            buffer.position(
                com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.CASWALPage.RECORDS_OFFSET);
            buffer.limit(length);
            long hash = net.jpountz.xxhash.XXHashFactory.fastestJavaInstance().hash64()
                .hash(buffer, 0x9747b28cL);
            buffer.putLong(
                com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.CASWALPage.XX_OFFSET,
                hash);
          } else {
            bytes[com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.CASWALPage.RECORDS_OFFSET] ^=
                1;
          }
        });
        var failure = assertBackupWalFailure(manager, "Cannot read WAL evidence at");
        assertTrue(rootMessage(failure), rootMessage(failure).contains("last readable record"));
        manager.drop(target);
        manager.drop(SOURCE);
      }
    }
  }

  /**
   * Even a complete page-zero declaration cannot grant backup replay damaged-page rebuilding.
   * Install a damaged physical page after evidence collection, before the first replay file open.
   */
  @Test
  public void backupWalNeverRebuildsDamagedExistingPage() throws Exception {
    try (var manager = openManager()) {
      prepareBackupWal(manager, wal -> {
        wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
        wal.log(new PageAllocatedWALRecord(0, BACKUP_FILE.internalId(), BACKUP_UNIT));
        backupUpdate(wal);
        wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
      }, entries -> {
      });
      byte[] damaged = new byte[com.jetbrains.youtrackdb.internal.core.storage.fs.File.HEADER_SIZE
          + com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE
              .getValueAsInteger() * 1024];
      Arrays.fill(damaged, (byte) 42);
      var path = databasesPath.resolve(target).resolve(PageFileNames.layout28DiskName(BACKUP_FILE));
      try (var evidence = org.mockito.Mockito.mockStatic(RecoveryWALEvidence.class,
          org.mockito.Mockito.CALLS_REAL_METHODS)) {
        evidence.when(() -> RecoveryWALEvidence.collect(
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.eq(false), org.mockito.ArgumentMatchers.anyInt()))
            .thenAnswer(invocation -> {
              var result = invocation.callRealMethod();
              Files.write(path, damaged);
              return result;
            });
        assertBackupWalFailure(manager, "Magic number or check sum verification failed");
      }
      org.junit.Assert.assertArrayEquals(damaged, Files.readAllBytes(path));
    }
  }

  /** A runtime replay fault retains its original cause and leaves the target interrupted. */
  @Test
  public void backupWalRuntimeFailureDoesNotActivateTarget() throws Exception {
    try (var manager = openManager()) {
      prepareBackupWal(manager, wal -> {
        wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT));
        wal.log(new PageAllocatedWALRecord(0, BACKUP_FILE.internalId(), BACKUP_UNIT));
        backupUpdate(wal);
        wal.log(new AtomicUnitEndRecord(BACKUP_UNIT, false, null));
      }, entries -> {
      });
      var injected = new IllegalStateException("injected backup replay failure");
      try (var identities = org.mockito.Mockito.mockStatic(PageFileIdentity.class,
          org.mockito.Mockito.CALLS_REAL_METHODS)) {
        identities.when(() -> PageFileIdentity.decode(BACKUP_FILE.internalId()))
            .thenThrow(injected);
        var failure = assertBackupWalFailure(manager, "WAL replay failed at record");
        boolean found = false;
        for (var cause = failure; cause != null; cause = cause.getCause()) {
          found |= cause == injected;
        }
        assertTrue("the original runtime cause must remain attached", found);
      }
    }
  }

  /**
   * Layout 27 restore keeps the readable prefix of a write-ahead log (WAL) read batch.
   * The full unit's WAL holds one committed page update, and the next WAL page is damaged.
   * No page image in the chain holds the updated value, so only the kept prefix supplies it.
   * Restore returns normally, logs the broken page, applies the incremental unit and
   * activates the target.
   */
  @Test
  public void layout27RestoreKeepsSameBatchPrefixBeforeBrokenWalPage() throws Exception {
    try (var manager = openManager()) {
      var chain = layout27BackupChain(manager);
      var image = readLayout27PageImage(chain);

      var fileId = LongSerializer.deserializeLiteral(image, 0);
      var pageLsn = DurablePage.getLogSequenceNumber(2 * Long.BYTES, image);
      var positions = new LogSequenceNumber[2];
      var segments = backupWalSegments(wal -> {
        // Replay skips an update that is not newer than the archived page.
        wal.moveLsnAfter(pageLsn);
        positions[0] = appendCommittedBackupUpdate(wal, BACKUP_UNIT, fileId, pageLsn);
        wal.appendNewSegment();
        positions[1] = wal.log(new AtomicUnitStartRecord(false, BACKUP_UNIT + 1));
      });
      var brokenSegment = backupWalName(positions[1]);
      var brokenPage = segments.get(brokenSegment);
      assertNotNull(brokenPage);
      // The damaged page is page zero of the segment that follows the committed update.
      assertEquals(CASWALPage.DEFAULT_PAGE_SIZE, brokenPage.length);
      brokenPage[CASWALPage.MAGIC_NUMBER_OFFSET] ^= 1;
      assertOneFetchReturnsCommitAndReachesBrokenPage(segments, positions[0], brokenSegment);
      replaceBackupWal(chain.full(), segments);

      assertLayout27PageImagesUnchanged(chain, image, fileId);

      try (var log = new RestoreLogCapture(CASDiskWriteAheadLog.class)) {
        manager.restore(target, backupPath.toString());
        assertTrue(log.messages().toString(), log.records.stream().anyMatch(
            record -> record.getMessage().endsWith(brokenWalPageMessage(brokenSegment))));
      }
      assertLayout27ChainActive(manager);
      assertLayout27PageValue(manager, WAL_ONLY_VALUE);
    }
  }

  /** A shorter incremental entry removes the tail and preserves the exact kept page values. */
  @Test
  public void layout28IncrementShortensFileAndKeepsPrefixPages() throws Exception {
    assertLayout28IncrementShortensFile(2, false);
  }

  /** Restore synchronizes a file that the inventory-only increment only shortens. */
  @Test
  public void layout28IncrementSynchronizesShortenedFileBeforeActivation() throws Exception {
    assertLayout28IncrementShortensFile(2, true);
  }

  /** Shrinking a populated file to zero before WAL replay leaves its registration and path. */
  @Test
  public void layout28ZeroLengthIncrementKeepsFileWithoutPagesBeforeWalReplay() throws Exception {
    assertLayout28IncrementShortensFile(0, false);
  }

  /** A changed prefix page is already installed when its incremental entry trims the old tail. */
  @Test
  public void layout28IncrementInstallsChangedPageBeforeRemovingOldTail() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var sourceCache = source.getWriteCache();
      var fileName = PageFileNames.layout28(BACKUP_FILE);
      long sourceId = writeBackupPages(manager, source, BACKUP_FILE, true, 17, 31, 53, 71);
      int pageSize = sourceCache.pageSize();
      long targetBytes = 2L * pageSize;
      int prefixBytes = 2 * Long.BYTES;
      var full = backupPath.resolve(source.fullBackup(backupPath));
      var fullEntry = BackupUnitFiles.archiveEntries(full).get(fileName);
      assertEquals(4L * pageSize, LongSerializer.deserializeLiteral(fullEntry, Long.BYTES));
      assertEquals(prefixBytes + 4 * (Long.BYTES + pageSize), fullEntry.length);

      source.getReadCache().shrinkFile(sourceId, targetBytes, sourceCache);
      WalTestUtils.commitFixtureChange(manager, source, op -> {
        var page = op.loadPageForWrite(op.loadFile(fileName), 1, 1, true);
        try {
          new PaginatedCollectionStateV2(page).setFileSize(101);
        } finally {
          op.releasePageFromWrite(page);
        }
        return null;
      });
      var increment = backupPath.resolve(source.backup(backupPath));
      var entries = BackupUnitFiles.archiveEntries(increment);
      var entry = entries.get(fileName);
      assertEquals(sourceId, LongSerializer.deserializeLiteral(entry, 0));
      assertEquals(targetBytes, LongSerializer.deserializeLiteral(entry, Long.BYTES));
      assertEquals("only page 1 may appear in the page stream",
          prefixBytes + Long.BYTES + pageSize, entry.length);
      assertEquals(1, LongSerializer.deserializeNative(entry, prefixBytes));
      for (var record : readBackupWalRecords(backupWalEntries(entries))) {
        assertFalse("WAL replay must not change the inherited tail: " + record,
            switch (record) {
              case AbstractPageWALRecord page ->
                  sourceCache.fileIdsAreEqual(sourceId, page.getFileId())
                      && page.getPageIndex() >= 2;
              case FileTruncatedWALRecord truncate ->
                  sourceCache.fileIdsAreEqual(sourceId, truncate.getFileId());
              case FileCreatedWALRecord create ->
                  sourceCache.fileIdsAreEqual(sourceId, create.getFileId());
              case FileDeletedWALRecord delete ->
                  sourceCache.fileIdsAreEqual(sourceId, delete.getFileId());
              default -> false;
            });
      }

      var checked = new AtomicInteger();
      try (var observer =
          observeRestoreReadCache(manager, (storage, real) -> mock(ReadCache.class, call -> {
            if (call.getMethod().getName().equals("shrinkFile")) {
              long id = call.getArgument(0);
              long bytes = call.getArgument(1);
              WriteCache cache = call.getArgument(2);
              if (cache.internalFileId(id) == BACKUP_FILE.internalId() && bytes == targetBytes) {
                assertEquals(4, cache.getFilledUpTo(id));
                var page = real.loadForRead(id, 1, cache, true);
                assertNotNull(page);
                try {
                  assertEquals("page 1 must be installed before shrink",
                      101, new PaginatedCollectionStateV2(page).getFileSize());
                } finally {
                  real.releaseFromRead(page);
                }
                checked.incrementAndGet();
              }
            }
            return delegatesTo(real).answer(call);
          }))) {
        manager.restore(target, backupPath.toString());
      }

      assertEquals("the shortening entry must call shrink", 1, checked.get());
      var restored = (DiskStorage) storageOf(manager, target);
      var cache = restored.getWriteCache();
      long id = cache.fileIdByName(fileName);
      assertEquals(2, cache.getFilledUpTo(id));
      var path = restored.getStoragePath().resolve(PageFileNames.layout28DiskName(BACKUP_FILE));
      assertEquals(File.HEADER_SIZE + targetBytes, Files.size(path));
      assertEquals(17, readBackupPageValue(manager, restored, id, 0));
      assertEquals(101, readBackupPageValue(manager, restored, id, 1));
    }
  }

  /** Growth committed after the length sample survives removal of the old tail. */
  @Test
  public void layout28IncrementReplaysCommittedGrowthAfterRemovingOldTail() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var cache = source.getWriteCache();
      var fileName = PageFileNames.layout28(BACKUP_FILE);
      long id = writeBackupPages(manager, source, BACKUP_FILE, true, 17, 31, 53, 71);
      int pageSize = cache.pageSize();
      var full = backupPath.resolve(source.fullBackup(backupPath));
      var fullEntry = BackupUnitFiles.archiveEntries(full).get(fileName);
      assertEquals(4L * pageSize, LongSerializer.deserializeLiteral(fullEntry, Long.BYTES));
      assertEquals(2 * Long.BYTES + 4 * (Long.BYTES + pageSize), fullEntry.length);

      // Model a shorter source between units with the real cache shrink. The full unit still
      // gives the target four old pages, so the one-page sample must actually trim it.
      source.getReadCache().shrinkFile(id, pageSize, cache);
      var sampled = new java.util.concurrent.atomic.AtomicBoolean();
      var sampling = mock(WriteCache.class, delegatesTo(cache));
      var writer = java.util.concurrent.Executors.newSingleThreadExecutor();
      org.mockito.Mockito.doAnswer(call -> {
        long sampledId = call.getArgument(0);
        long extent = cache.physicalSizeForBackupSnapshot(sampledId);
        if (sampledId == id && sampled.compareAndSet(false, true)) {
          assertEquals(1, extent);
          writer.submit(() -> WalTestUtils.commitFixtureChange(manager, source, op -> {
            op.loadFile(fileName);
            for (int pageIndex = 1; pageIndex <= 2; pageIndex++) {
              var page = op.allocatePageForWrite(id, pageIndex);
              try {
                new PaginatedCollectionStateV2(page).setFileSize(100 + pageIndex);
              } finally {
                op.releasePageFromWrite(page);
              }
            }
            return null;
          })).get(30, java.util.concurrent.TimeUnit.SECONDS);
          assertEquals(3, cache.physicalSizeForBackupSnapshot(id));
        }
        return extent;
      }).when(sampling).physicalSizeForBackupSnapshot(org.mockito.ArgumentMatchers.anyLong());

      var storage = (AbstractStorage) source;
      Path increment;
      try {
        storage.writeCache = sampling;
        increment = backupPath.resolve(source.backup(backupPath));
      } finally {
        storage.writeCache = cache;
        writer.shutdownNow();
        assertTrue(writer.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS));
      }

      assertTrue("growth must follow the first length sample", sampled.get());
      assertEquals(BackupUnitFiles.VERSION_8, BackupUnitFiles.formatVersion(increment));
      var entries = BackupUnitFiles.archiveEntries(increment);
      var entry = entries.get(fileName);
      assertEquals(id, LongSerializer.deserializeLiteral(entry, 0));
      assertEquals(pageSize, LongSerializer.deserializeLiteral(entry, Long.BYTES));
      assertEquals("the grown pages must not appear in the page stream", 2 * Long.BYTES,
          entry.length);
      var segments = backupWalEntries(entries);
      assertFalse(segments.isEmpty());
      var records = readBackupWalRecords(segments);
      var allocations = records.stream().filter(PageAllocatedWALRecord.class::isInstance)
          .map(PageAllocatedWALRecord.class::cast)
          .filter(record -> cache.internalFileId(record.getFileId()) == BACKUP_FILE.internalId())
          .toList();
      assertEquals("WAL entries " + segments.keySet() + ", decoded records " + records,
          List.of(1L, 2L),
          allocations.stream().map(PageAllocatedWALRecord::getPageIndex).toList());
      long unitId = allocations.getFirst().getOperationUnitId();
      assertEquals(List.of(1L, 2L), records.stream().filter(PageOperation.class::isInstance)
          .map(PageOperation.class::cast)
          .filter(record -> record.getOperationUnitId() == unitId
              && cache.internalFileId(record.getFileId()) == BACKUP_FILE.internalId())
          .map(PageOperation::getPageIndex).sorted().toList());
      assertTrue("the growth operation must finish within this WAL part",
          records.stream().anyMatch(record -> record instanceof AtomicUnitEndRecord end
              && end.getOperationUnitId() == unitId && !end.isRollback()));

      manager.restore(target, backupPath.toString());
      var restored = (DiskStorage) storageOf(manager, target);
      var restoredCache = restored.getWriteCache();
      long restoredId = restoredCache.fileIdByName(fileName);
      assertEquals(3, restoredCache.getFilledUpTo(restoredId));
      var path = restored.getStoragePath().resolve(PageFileNames.layout28DiskName(BACKUP_FILE));
      assertEquals(File.HEADER_SIZE + 3L * pageSize, Files.size(path));
      assertEquals(17, readBackupPageValue(manager, restored, restoredId, 0));
      assertEquals(101, readBackupPageValue(manager, restored, restoredId, 1));
      assertEquals(102, readBackupPageValue(manager, restored, restoredId, 2));
    }
  }

  /** A real dirty page from the full unit must not return at the next disk flush. */
  @Test
  public void layout28IncrementDiscardsDirtyTailBeforeLaterFlush() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var fileName = PageFileNames.layout28(BACKUP_FILE);
      writeBackupPages(manager, source, BACKUP_FILE, true, 17, 31, 53);
      int pageSize = source.getWriteCache().pageSize();
      source.fullBackup(backupPath);
      var increment = backupPath.resolve(source.backup(backupPath));
      // Model a source shortened between units. Real restore supplies the dirty tail when
      // it installs the full unit's images, not from an out-of-bounds incremental record.
      replaceInventoryLength(increment, fileName, pageSize);
      assertNoBackupWalFileChanges(increment);

      var paused = new java.util.concurrent.atomic.AtomicBoolean();
      var checked = new AtomicInteger();
      try (var observer =
          observeRestoreReadCache(manager, (storage, real) -> mock(ReadCache.class, call -> {
            var args = call.getArguments();
            if (call.getMethod().getName().equals("loadOrAddForWrite")
                && (long) args[1] == 0
                && storage.getWriteCache().internalFileId((long) args[0])
                    == BACKUP_FILE.internalId()
                && paused.compareAndSet(false, true)) {
              storage.getWriteCache().pauseBackgroundFlush();
            }
            if (call.getMethod().getName().equals("shrinkFile") && (long) args[1] == pageSize
                && storage.getWriteCache().internalFileId((long) args[0])
                    == BACKUP_FILE.internalId()) {
              var cache = storage.getWriteCache();
              assertEquals(3, cache.getFilledUpTo((long) args[0]));
              long id = (long) args[0];
              assertTrue("the restored tail must still be dirty when shrink begins",
                  hasDirtyTail(cache, id, 2));
              real.shrinkFile(id, pageSize, cache);
              assertFalse("no dirty page past the stored length may survive shrink",
                  hasDirtyTail(cache, id, 1));
              checked.incrementAndGet();
              return null;
            }
            return delegatesTo(real).answer(call);
          }))) {
        manager.restore(target, backupPath.toString());
      }

      var restored = (DiskStorage) storageOf(manager, target);
      var cache = restored.getWriteCache();
      try {
        long restoredId = cache.fileIdByName(fileName);
        cache.flush(restoredId);
        assertEquals(1, cache.getFilledUpTo(restoredId));
        var path = restored.getStoragePath().resolve(PageFileNames.layout28DiskName(BACKUP_FILE));
        assertEquals(File.HEADER_SIZE + (long) pageSize, Files.size(path));
        assertEquals(17, readBackupPageValue(manager, restored, restoredId, 0));
        assertEquals(1, checked.get());
      } finally {
        cache.resumeBackgroundFlush();
      }
    }
  }

  /** A real pinned tail refuses removal and leaves the target available for a clean restart. */
  @Test
  public void layout28PinnedTailFailureClosesInactiveRestoreTarget() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var fileName = PageFileNames.layout28(BACKUP_FILE);
      writeBackupPages(manager, source, BACKUP_FILE, true, 17, 31);
      int pageSize = source.getWriteCache().pageSize();
      source.fullBackup(backupPath);
      var increment = backupPath.resolve(source.backup(backupPath));
      // Model a shorter file in the incremental unit. Hold a read pin from its restored
      // base image only during the real shrink. Release it before failed-restore cleanup.
      replaceInventoryLength(increment, fileName, pageSize);
      assertNoBackupWalFileChanges(increment);

      var failed = new java.util.concurrent.atomic.AtomicReference<AbstractStorage>();
      var pinnedFailure = new java.util.concurrent.atomic.AtomicReference<StorageException>();
      try (var observer = observeRestoreReadCache(manager, (storage, real) -> {
        failed.set(storage);
        var delegate = delegatesTo(real);
        return mock(ReadCache.class, call -> {
          if (!call.getMethod().getName().equals("shrinkFile")) {
            return delegate.answer(call);
          }
          long id = call.getArgument(0);
          long bytes = call.getArgument(1);
          WriteCache cache = call.getArgument(2);
          if (cache.internalFileId(id) != BACKUP_FILE.internalId() || bytes != pageSize) {
            real.shrinkFile(id, bytes, cache);
            return null;
          }
          assertEquals(2, cache.getFilledUpTo(id));
          var tail = real.loadForRead(id, 1, cache, true);
          assertNotNull(tail);
          try {
            real.shrinkFile(id, bytes, cache);
          } catch (StorageException e) {
            assertEquals(StorageException.class, e.getClass());
            assertEquals(new StorageException(cache.getStorageName(),
                "Page with index 1 for file id " + id + " is used and cannot be removed")
                .getMessage(), e.getMessage());
            pinnedFailure.set(e);
            throw e;
          } finally {
            real.releaseFromRead(tail);
          }
          return null;
        });
      })) {
        var failure = assertThrows(StorageException.class,
            () -> manager.restore(target, backupPath.toString()));
        assertEquals(StorageException.class, failure.getClass());
        assertNotNull(failure.getCause());
        assertEquals(IOException.class, failure.getCause().getClass());
        assertEquals("Backup unit " + increment.getFileName() + ", file " + fileName
            + ": Could not remove pages past the stored length.", failure.getCause().getMessage());
        assertNotNull(pinnedFailure.get());
        assertSame(pinnedFailure.get(), failure.getCause().getCause());
        assertEquals(Arrays.toString(failure.getSuppressed()), 0, failure.getSuppressed().length);
        assertEquals(0, failure.getCause().getSuppressed().length);
        assertEquals(0, pinnedFailure.get().getSuppressed().length);
      }
      assertInactiveRestoreReleasesResourcesAndRestarts(manager, failed.get(), fileName);
    }
  }

  /** A checked failure from shrink keeps the unit and file context and permits a restart. */
  @Test
  public void layout28CheckedShrinkFailureClosesInactiveRestoreTarget() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var fileName = PageFileNames.layout28(BACKUP_FILE);
      writeBackupPages(manager, source, BACKUP_FILE, true, 17, 31);
      int pageSize = source.getWriteCache().pageSize();
      source.fullBackup(backupPath);
      var increment = backupPath.resolve(source.backup(backupPath));
      replaceInventoryLength(increment, fileName, pageSize);
      assertNoBackupWalFileChanges(increment);

      var failed = new java.util.concurrent.atomic.AtomicReference<AbstractStorage>();
      var injected = new IOException("injected shrink failure");
      try (var observer = observeRestoreReadCache(manager, (storage, real) -> {
        failed.set(storage);
        return mock(ReadCache.class, call -> {
          if (call.getMethod().getName().equals("shrinkFile")) {
            long id = call.getArgument(0);
            long bytes = call.getArgument(1);
            WriteCache cache = call.getArgument(2);
            if (cache.internalFileId(id) == BACKUP_FILE.internalId() && bytes == pageSize) {
              assertEquals(2, cache.getFilledUpTo(id));
              // Inject a checked I/O failure only for this shortening entry.
              throw injected;
            }
          }
          return delegatesTo(real).answer(call);
        });
      })) {
        var failure = assertThrows(StorageException.class,
            () -> manager.restore(target, backupPath.toString()));
        assertNotNull(failure.getCause());
        assertEquals(IOException.class, failure.getCause().getClass());
        assertEquals("Backup unit " + increment.getFileName() + ", file " + fileName
            + ": Could not remove pages past the stored length.", failure.getCause().getMessage());
        assertSame(injected, failure.getCause().getCause());
      }
      assertInactiveRestoreReleasesResourcesAndRestarts(manager, failed.get(), fileName);
    }
  }

  private void assertInactiveRestoreReleasesResourcesAndRestarts(YouTrackDBImpl manager,
      AbstractStorage storage, String fileName) throws Exception {
    assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
    assertEquals(0, readPagesFor(storage));
    assertTrue(((Map<?, ?>) fieldValue(storage.getWriteCache(), "writeCachePages")).isEmpty());
    assertTrue(((Map<?, ?>) fieldValue(storage.getWriteCache(), "dirtyPages")).isEmpty());
    assertEquals(0, storage.getWriteCache().getExclusiveWriteCachePagesSize());
    var wal = storage.getWALInstance();
    assertEquals("Cannot preflight a closed disk WAL",
        assertThrows(IllegalStateException.class, () -> wal.preflightCut(Long.MAX_VALUE))
            .getMessage());
    assertInterruptedRestoreAndRetry(manager, backupPath);
    var restored = (DiskStorage) storageOf(manager, target);
    var cache = restored.getWriteCache();
    long restoredId = cache.fileIdByName(fileName);
    assertEquals(1, cache.getFilledUpTo(restoredId));
    assertEquals(17, readBackupPageValue(manager, restored, restoredId, 0));
  }

  /** The maximum shrink target reaches the cache unchanged, while a full-range extent skips it. */
  @Test
  public void layout28StoredLengthUsesExactAddressableShrinkBoundary() throws Exception {
    try (var manager = openManager();
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var fileName = PageFileNames.layout28(BACKUP_FILE);
      writeBackupPages(manager, source, BACKUP_FILE, true, 17);
      int pageSize = source.getWriteCache().pageSize();
      var full = backupPath.resolve(source.fullBackup(backupPath));
      var increment = backupPath.resolve(source.backup(backupPath));
      long fullRangeBytes = (Integer.MAX_VALUE + 1L) * pageSize;
      long largestShrinkBytes = (long) Integer.MAX_VALUE * pageSize;
      // Synthetic sparse extents avoid creating a huge source. Keep the writer's page-zero
      // record in the base and the writer's inventory-only entry in the increment.
      BackupUnitFiles.rewriteArchive(full, entries -> {
        var entry = entries.get(fileName);
        assertEquals(3 * Long.BYTES + pageSize, entry.length);
        assertEquals(0, LongSerializer.deserializeNative(entry, 2 * Long.BYTES));
        LongSerializer.serializeLiteral(fullRangeBytes, entry, Long.BYTES);
      });
      replaceInventoryLength(increment, fileName, largestShrinkBytes);
      assertNoBackupWalFileChanges(increment);

      var calls = new ArrayList<Long>();
      try (var observer =
          observeRestoreReadCache(manager, (storage, real) -> mock(ReadCache.class, call -> {
            var args = call.getArguments();
            if (call.getMethod().getName().equals("shrinkFile")
                && storage.getWriteCache().internalFileId((long) args[0])
                    == BACKUP_FILE.internalId()) {
              calls.add((long) args[1]);
            }
            return delegatesTo(real).answer(call);
          }))) {
        manager.restore(target, backupPath.toString());
      }

      assertEquals(List.of(largestShrinkBytes), calls);
      var restored = (DiskStorage) storageOf(manager, target);
      var cache = restored.getWriteCache();
      long id = cache.fileIdByName(fileName);
      assertEquals(1, cache.getFilledUpTo(id));
      var path = restored.getStoragePath().resolve(PageFileNames.layout28DiskName(BACKUP_FILE));
      assertEquals(File.HEADER_SIZE + (long) pageSize, Files.size(path));
      assertEquals(17, readBackupPageValue(manager, restored, id, 0));
    }
  }

  private static boolean hasDirtyTail(WriteCache cache, long id, int fromPage) throws Exception {
    var dirty = (Map<?, ?>) fieldValue(cache, "writeCachePages");
    return dirty.values().stream().map(CachePointer.class::cast)
        .anyMatch(pointer -> cache.fileIdsAreEqual(id, pointer.getFileId())
            && pointer.getPageIndex() >= fromPage);
  }

  private static void replaceInventoryLength(Path unit, String fileName, long bytes)
      throws IOException {
    BackupUnitFiles.rewriteArchive(unit, entries -> {
      var entry = entries.get(fileName);
      assertEquals(2 * Long.BYTES, entry.length);
      LongSerializer.serializeLiteral(bytes, entry, Long.BYTES);
    });
  }

  private static AutoCloseable observeRestoreReadCache(YouTrackDBImpl manager,
      java.util.function.BiFunction<AbstractStorage, ReadCache, ReadCache> wrapper)
      throws Exception {
    var internal = internalOf(manager);
    var diskField = YouTrackDBInternalEmbedded.class.getDeclaredField("disk");
    diskField.setAccessible(true);
    var engine = (com.jetbrains.youtrackdb.internal.core.engine.Engine) diskField.get(internal);
    var observer = org.mockito.Mockito.spy(engine);
    var targetStorage = new java.util.concurrent.atomic.AtomicReference<AbstractStorage>();
    var originalReads = new java.util.concurrent.atomic.AtomicReference<ReadCache>();
    org.mockito.Mockito.doAnswer(call -> {
      var storage = (AbstractStorage) call.callRealMethod();
      var real = storage.getReadCache();
      originalReads.set(real);
      targetStorage.set(storage);
      // Abort needs the concrete read cache to drain the target's shared read frames.
      storage.observeFailedRestoreForTesting(failed -> failed.readCache = real);
      storage.readCache = wrapper.apply(storage, real);
      return storage;
    }).when(observer).createStorage(org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
        org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.same(internal));
    diskField.set(internal, observer);
    return () -> {
      diskField.set(internal, engine);
      var storage = targetStorage.get();
      if (storage != null) {
        storage.readCache = originalReads.get();
        storage.observeFailedRestoreForTesting(null);
      }
    };
  }

  private void assertLayout28IncrementShortensFile(int keptPages, boolean observeSynchronization)
      throws Exception {
    var config = new BaseConfiguration();
    if (observeSynchronization) {
      config.setProperty(GlobalConfiguration.STORAGE_CALL_FSYNC.getKey(), true);
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(databasesPath.toString(), config);
        var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
            StorageFormat.LAYOUT_28)) {
      createSourceDatabase(manager);
      var source = (DiskStorage) storageOf(manager, SOURCE);
      var fileName = PageFileNames.layout28(BACKUP_FILE);
      int[] values = {17, 31, 53, 71};
      writeBackupPages(manager, source, BACKUP_FILE, true, values);
      int pageSize = source.getWriteCache().pageSize();
      int prefixSize = 2 * Long.BYTES;
      var full = backupPath.resolve(source.fullBackup(backupPath));
      var fullEntry = BackupUnitFiles.archiveEntries(full).get(fileName);
      assertEquals((long) values.length * pageSize,
          LongSerializer.deserializeLiteral(fullEntry, Long.BYTES));
      assertEquals(prefixSize + values.length * (Long.BYTES + pageSize), fullEntry.length);

      var increment = backupPath.resolve(source.backup(backupPath));
      var incrementEntry = BackupUnitFiles.archiveEntries(increment).get(fileName);
      assertEquals(prefixSize, incrementEntry.length);
      assertEquals(LongSerializer.deserializeLiteral(fullEntry, 0),
          LongSerializer.deserializeLiteral(incrementEntry, 0));

      // The writer records the current logical length, which cannot shrink online.
      // Model a shorter sample by replacing only the length in the real inventory entry.
      BackupUnitFiles.rewriteArchive(increment, entries -> {
        var entry = entries.get(fileName).clone();
        LongSerializer.serializeLiteral((long) keptPages * pageSize, entry, Long.BYTES);
        entries.put(fileName, entry);
      });
      assertNoBackupWalFileChanges(increment);

      if (observeSynchronization) {
        restoreAndCheckShrinkSynchronization(manager, (long) keptPages * pageSize);
      } else {
        manager.restore(target, backupPath.toString());
      }
      var restored = (DiskStorage) storageOf(manager, target);
      var cache = restored.getWriteCache();
      assertTrue(cache.exists(fileName));
      long restoredId = cache.fileIdByName(fileName);
      assertEquals(BACKUP_FILE.internalId(), cache.internalFileId(restoredId));
      assertEquals(keptPages, cache.getFilledUpTo(restoredId));
      var path = restored.getStoragePath().resolve(PageFileNames.layout28DiskName(BACKUP_FILE));
      assertEquals(File.HEADER_SIZE + (long) keptPages * pageSize, Files.size(path));
      for (int page = 0; page < keptPages; page++) {
        assertEquals("page " + page, values[page],
            readBackupPageValue(manager, restored, restoredId, page));
      }
    }
  }

  private void restoreAndCheckShrinkSynchronization(YouTrackDBImpl manager, long keptBytes)
      throws Exception {
    var shortenedFile = new AtomicReference<File>();
    var statesAfterShrink = new ArrayList<Boolean>();
    try (var observer =
        observeRestoreReadCache(manager, (storage, real) -> mock(ReadCache.class, call -> {
          if (call.getMethod().getName().equals("shrinkFile")) {
            long id = call.getArgument(0);
            long bytes = call.getArgument(1);
            WriteCache cache = call.getArgument(2);
            if (cache.internalFileId(id) == BACKUP_FILE.internalId() && bytes == keptBytes) {
              // Persist and synchronize the base images before the inventory-only shrink.
              cache.flush(id);
              var file = restoreFileHandle(cache, id);
              assertTrue(file.getUnderlyingFileSize() > keptBytes);
              assertFalse(file.needsSynchronizationOnClose());
              var result = delegatesTo(real).answer(call);
              statesAfterShrink.add(file.needsSynchronizationOnClose());
              shortenedFile.set(file);
              return result;
            }
          }
          return delegatesTo(real).answer(call);
        }))) {
      manager.restore(target, backupPath.toString());
    }
    assertEquals("The truncate must be synchronized", List.of(true), statesAfterShrink);
    assertFalse("Activation must not leave the truncate pending",
        shortenedFile.get().needsSynchronizationOnClose());
  }

  @SuppressWarnings("unchecked")
  private static File restoreFileHandle(WriteCache cache, long id) throws Exception {
    return ((ClosableLinkedContainer<Long, File>) fieldValue(cache, "files")).get(id);
  }

  private void assertNoBackupWalFileChanges(Path unit) throws IOException {
    var records = readBackupWalRecords(backupWalEntries(BackupUnitFiles.archiveEntries(unit)));
    // No WAL file operations means the observed file length is also its pre-replay length.
    assertTrue("WAL replay must not change the file",
        records.stream().noneMatch(OperationUnitBodyRecord.class::isInstance));
  }

  private static Map<String, byte[]> backupWalEntries(Map<String, byte[]> archive) {
    var segments = new java.util.LinkedHashMap<>(archive);
    segments.keySet().removeIf(n -> !n.endsWith(CASDiskWriteAheadLog.WAL_SEGMENT_EXTENSION));
    return segments;
  }

  private List<WriteableWALRecord> readBackupWalRecords(Map<String, byte[]> segments)
      throws IOException {
    if (segments.isEmpty()) {
      return List.of();
    }
    var records = new ArrayList<WriteableWALRecord>();
    try (var wal = openBackupWal(copyBackupWalSegments(segments))) {
      // A fetch can stop at the WAL page budget before it reaches the record limit.
      var batch = wal.readForRecovery(wal.begin(), REPLAY_FETCH_LIMIT);
      while (!batch.isEmpty()) {
        records.addAll(batch);
        batch = wal.nextForRecovery(batch.getLast().getLsn(), REPLAY_FETCH_LIMIT);
      }
    }
    return records;
  }

  private static byte[] readLayout27PageImage(BackupChain chain) throws IOException {
    var image = BackupUnitFiles.archiveEntries(chain.full()).get(PREFIX_FILE);
    assertNotNull(image);
    // The entry holds the file id and exactly one page record, page zero with the old value.
    assertEquals(2 * Long.BYTES + DurablePage.MAX_PAGE_SIZE_BYTES, image.length);
    var imageBytes = ByteBuffer.wrap(image).order(ByteOrder.nativeOrder());
    assertEquals(0, imageBytes.getLong(Long.BYTES));
    assertEquals(ARCHIVED_VALUE,
        imageBytes.getInt(2 * Long.BYTES + DurablePage.NEXT_FREE_POSITION));
    return image;
  }

  private static void assertLayout27PageImagesUnchanged(BackupChain chain, byte[] image,
      long fileId) throws IOException {
    // The full unit has the old value. The increment carries only the file id.
    org.junit.Assert.assertArrayEquals(image,
        BackupUnitFiles.archiveEntries(chain.full()).get(PREFIX_FILE));
    var incrementEntry = BackupUnitFiles.archiveEntries(chain.increment()).get(PREFIX_FILE);
    assertNotNull(incrementEntry);
    assertEquals(Long.BYTES, incrementEntry.length);
    assertEquals(fileId, LongSerializer.deserializeLiteral(incrementEntry, 0));
  }

  private void assertLayout27PageValue(YouTrackDBImpl manager, int expectedValue)
      throws Exception {
    try (var session = manager.open(target, ADMIN, PASSWORD)) {
      var storage = session.getStorage();
      var cache = storage.getWriteCache();
      var page = storage.getReadCache().loadForRead(cache.fileIdByName(PREFIX_FILE), 0, cache,
          true);
      assertNotNull(page);
      try {
        assertEquals(expectedValue,
            page.getCachePointer().getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
      } finally {
        storage.getReadCache().releaseFromRead(page);
      }
    }
  }

  /**
   * Reads the damaged log once with the record limit of a replay fetch. That single read
   * returns the committed update and also reaches the broken page, so both share one batch.
   */
  private void assertOneFetchReturnsCommitAndReachesBrokenPage(Map<String, byte[]> segments,
      LogSequenceNumber commit, String brokenSegment) throws Exception {
    try (var wal = openBackupWal(copyBackupWalSegments(segments));
        var log = new RestoreLogCapture(CASDiskWriteAheadLog.class)) {
      var records = wal.readForRecovery(wal.begin(), REPLAY_FETCH_LIMIT);
      assertTrue(log.messages().toString(), log.records.stream().anyMatch(
          record -> record.getMessage().endsWith(brokenWalPageMessage(brokenSegment))));
      // The read ended at the broken page, not at the record limit.
      assertTrue(records.size() < REPLAY_FETCH_LIMIT);
      assertTrue(records.getLast() instanceof AtomicUnitEndRecord);
      assertEquals(commit, records.getLast().getLsn());
      assertTrue(records.stream().anyMatch(record -> record instanceof UpdatePageRecord update
          && update.getOperationUnitId() == BACKUP_UNIT));
    }
  }

  private static String brokenWalPageMessage(String segment) {
    return "WAL page 0 of segment " + segment + " is broken, read of records will be stopped";
  }

  /**
   * Layout 27 restore logs a runtime replay failure and skips the next committed update
   * in the same WAL fetch. The target keeps the full unit's page image, receives the
   * incremental unit's data and becomes active.
   */
  @Test
  public void layout27RestoreContinuesAfterRuntimeReplayFailure() throws Exception {
    try (var manager = openManager()) {
      var chain = layout27BackupChain(manager);
      var image = readLayout27PageImage(chain);
      var fileId = LongSerializer.deserializeLiteral(image, 0);
      var pageLsn = DurablePage.getLogSequenceNumber(2 * Long.BYTES, image);
      int missingId = Integer.MAX_VALUE - 1;
      var sourceCache = storageOf(manager, SOURCE).getWriteCache();
      assertFalse(sourceCache.exists(sourceCache.externalFileId(missingId)));

      var commits = new LogSequenceNumber[2];
      var segments = backupWalSegments(wal -> {
        // The log holds no create or deletion that could let replay handle the missing file.
        wal.moveLsnAfter(pageLsn);
        commits[0] = appendCommittedBackupUpdate(wal, BACKUP_UNIT, missingId,
            new LogSequenceNumber(0, 0));
        commits[1] = appendCommittedBackupUpdate(wal, BACKUP_UNIT + 1, fileId, pageLsn);
      });
      try (var wal = openBackupWal(copyBackupWalSegments(segments))) {
        var records = wal.readForRecovery(wal.begin(), REPLAY_FETCH_LIMIT);
        assertEquals(List.of(commits[0], commits[1]), records.stream()
            .filter(AtomicUnitEndRecord.class::isInstance)
            .map(record -> record.getLsn())
            .toList());
      }
      replaceBackupWal(chain.full(), segments);
      assertLayout27PageImagesUnchanged(chain, image, fileId);

      try (var log = new RestoreLogCapture(DiskStorage.class)) {
        manager.restore(target, backupPath.toString());
        assertTrue(log.messages().toString(), log.records.stream().anyMatch(record -> record
            .getMessage().endsWith("Data restore was paused because of exception. The rest of"
                + " changes will be rolled back.")
            && record.getThrown() instanceof StorageException failure
            && failure.getMessage().contains(
                "File with id " + missingId + " was deleted from storage")));
      }
      assertLayout27ChainActive(manager);
      assertLayout27PageValue(manager, ARCHIVED_VALUE);
    }
  }

  private Path copyBackupWalSegments(Map<String, byte[]> segments) throws IOException {
    var directory = Files.createDirectory(root.resolve("wal-" + UUID.randomUUID()));
    for (var segment : segments.entrySet()) {
      Files.write(directory.resolve(segment.getKey()), segment.getValue());
    }
    return directory;
  }

  private record BackupChain(Path full, Path increment) {
  }

  /**
   * Creates a layout 27 source and takes a full backup and then an incremental backup. The
   * entity of the increment class exists only in the incremental unit.
   */
  private BackupChain layout27BackupChain(YouTrackDBImpl manager) throws Exception {
    try (var scope = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
        StorageFormat.LAYOUT_27)) {
      createSourceDatabase(manager);
    }
    try (var session = manager.open(SOURCE, ADMIN, PASSWORD)) {
      session.getMetadata().getSchema().createClass(INCREMENT_CLASS);
      var storage = (DiskStorage) session.getStorage();
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(operation -> {
        var id = operation.addFile(PREFIX_FILE, false);
        try (var page = operation.allocatePageForWrite(id, 0)) {
          // A commit accepts a durable page change only with a registered page operation.
          new CollectionPage(page).init();
        }
      });
      var full = storage.fullBackup(backupPath);
      session.begin();
      session.newEntity(INCREMENT_CLASS).setProperty("value", "increment");
      session.commit();
      return new BackupChain(backupPath.resolve(full),
          backupPath.resolve(storage.backup(backupPath)));
    }
  }

  /** Logs one committed update of page zero and returns the position of its end record. */
  private static LogSequenceNumber appendCommittedBackupUpdate(WriteAheadLog wal, long unitId,
      long fileId, LogSequenceNumber pageLsn) throws IOException {
    var changes = new WALPageChangesPortion();
    changes.setIntValue(null, WAL_ONLY_VALUE, DurablePage.NEXT_FREE_POSITION);
    wal.log(new AtomicUnitStartRecord(false, unitId));
    wal.log(new UpdatePageRecord(0, fileId, unitId, changes, pageLsn));
    return wal.log(new AtomicUnitEndRecord(unitId, false, null));
  }

  private static String backupWalName(LogSequenceNumber position) {
    return ContextConfiguration.WAL_DEFAULT_NAME + "." + position.getSegment() + ".wal";
  }

  private static void replaceBackupWal(Path unit, Map<String, byte[]> segments) throws IOException {
    BackupUnitFiles.rewriteArchive(unit, entries -> {
      entries.keySet().removeIf(name -> name.endsWith(".wal"));
      entries.putAll(segments);
    });
  }

  /**
   * Checks the active layout 27 target, the record of the full unit and the record that only
   * the incremental unit supplies.
   */
  private void assertLayout27ChainActive(YouTrackDBImpl manager) throws Exception {
    assertRestoredLayoutAndData(manager, target, StorageFormat.LAYOUT_27);
    try (var session = manager.open(target, ADMIN, PASSWORD);
        var rows = session.query("select from " + INCREMENT_CLASS)) {
      assertEquals("increment", rows.next().getProperty("value"));
      assertFalse(rows.hasNext());
    }
  }

  /** Captures only log records from the synchronous restore call on this thread. */
  private static final class RestoreLogCapture extends Handler implements AutoCloseable {

    private final List<LogRecord> records = new ArrayList<>();
    private final long threadId = Thread.currentThread().threadId();
    private final Logger logger;

    private RestoreLogCapture(Class<?> owner) {
      logger = Logger.getLogger(owner.getName());
      logger.addHandler(this);
    }

    @Override
    public void publish(LogRecord record) {
      if (record.getLongThreadID() == threadId) {
        records.add(record);
      }
    }

    private List<String> messages() {
      return records.stream().map(LogRecord::getMessage).toList();
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
      logger.removeHandler(this);
    }
  }

  private static long writeBackupPages(YouTrackDBImpl manager, DiskStorage source,
      PageFileIdentity identity, boolean create, int... values)
      throws IOException, ReflectiveOperationException {
    var name = PageFileNames.layout28(identity);
    return WalTestUtils.commitFixtureChange(manager, source, op -> {
      long id = create ? op.addFile(name, false) : op.loadFile(name);
      for (int index = 0; index < values.length; index++) {
        var page = create ? op.allocatePageForWrite(id, index)
            : op.loadPageForWrite(id, index, 1, true);
        try {
          new PaginatedCollectionStateV2(page).setFileSize(values[index]);
        } finally {
          op.releasePageFromWrite(page);
        }
      }
      return id;
    });
  }

  private static int readBackupPageValue(YouTrackDBImpl manager, DiskStorage source, long id,
      long index) throws IOException, ReflectiveOperationException {
    return WalTestUtils.commitFixtureChange(manager, source, op -> {
      try (var page = op.loadPageForRead(id, index)) {
        return new PaginatedCollectionStateV2(page).getFileSize();
      }
    });
  }

  // A pending file has a logical registration but no path. Observe it at the actual backup read.
  private static String observePendingBackupPage(DiskStorage source, PageFileIdentity identity,
      long fileId, java.util.function.Supplier<String> backup) {
    var path = source.getStoragePath().resolve(PageFileNames.layout28DiskName(identity));
    var cache = source.getWriteCache();
    assertTrue(cache.exists(fileId));
    assertTrue("The backup source must have no page-file path", Files.notExists(path));
    assertEquals(0, source.getContextConfiguration().getValueAsInteger(
        GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL));
    var calls = new AtomicInteger();
    AbstractStorage storage = source;
    var original = storage.readCache;
    var delegate = delegatesTo(original);
    storage.readCache = mock(ReadCache.class, call -> {
      if (call.getMethod().getName().equals("silentLoadForRead")
          && cache.fileIdsAreEqual(fileId, call.getArgument(0))) {
        assertTrue("The page file must still be pending at the backup read", Files.notExists(path));
        calls.incrementAndGet();
      }
      return delegate.answer(call);
    });
    try {
      var unit = backup.get();
      assertNotNull(unit);
      assertTrue("The backup must read the pending file", calls.get() > 0);
      assertTrue("Backup must not materialize the source file", Files.notExists(path));
      return unit;
    } finally {
      storage.readCache = original;
    }
  }

  private static StorageFormat opposite(StorageFormat format) {
    return format == StorageFormat.LAYOUT_27 ? StorageFormat.LAYOUT_28 : StorageFormat.LAYOUT_27;
  }

  /** Reads configuration through storage independently of both bootstrap records and the descriptor. */
  private void assertRestoredLayoutAndData(YouTrackDBImpl manager, String target,
      StorageFormat format) throws Exception {
    assertRestoredLayoutAndData(manager, target, format, "restored");
  }

  /** Checks the admitted layout and the data unique to the selected backup, including cold opens. */
  private void assertRestoredLayoutAndData(YouTrackDBImpl manager, String target,
      StorageFormat format, String expectedValue) throws Exception {
    try (var session = manager.open(target, ADMIN, PASSWORD);
        var rows = session.query("select from " + RECORD_CLASS)) {
      assertEquals(expectedValue, rows.next().getProperty("value"));
      assertFalse(rows.hasNext());
      var storage = storageOf(manager, target);
      assertEquals(format.layoutVersion(),
          storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
              storage.configuration::getVersion).intValue());
    }
    assertEquals(format, new StorageBootstrapMetadata(databasesPath.resolve(target), FEATURE_FORMAT)
        .readActiveRequired().storageFormat());
    assertRawLayout(target, format);
  }

  private void assertRawLayout(String target, StorageFormat format) throws IOException {
    for (var slot : new int[] {0, 1}) {
      var bytes = Files.readAllBytes(databasesPath.resolve(target)
          .resolve("storage-bootstrap-" + slot + ".bsm"));
      assertEquals(format.layoutVersion(), java.nio.ByteBuffer.wrap(bytes).getInt(28));
    }
  }

  /** Creates the source database with one class and one record, and then takes one full backup. */
  private void createSourceDatabaseAndBackup() {
    try (var youTrackDB = openManager()) {
      createSourceDatabase(youTrackDB);
      assertNotNull(storageOf(youTrackDB, SOURCE).fullBackup(backupPath));
    }
  }

  /**
   * Interrupts one restore of the target and leaves the restore-in-progress lifecycle state.
   *
   * <p>The prepared chain passes the admission of the restore. Every header of that chain carries
   * the accepted database format and the accepted creation completion evidence. The replay then
   * fails, because the content of that backup carries an unsupported storage layout version. The
   * target therefore keeps every file and reports the interrupted-restore reason.
   */
  private void interruptRestoreOfTarget(YouTrackDBImpl youTrackDB) throws Exception {
    createUnusableBackup(youTrackDB);

    assertThrows(
        RuntimeException.class,
        () -> internalOf(youTrackDB).restore(target, unusableBackupPath.toString(), null, null));
    assertEquals(
        "the interrupted restore must leave the restore-in-progress state",
        StorageAdmissionException.Reason.INTERRUPTED_RESTORE,
        admissionReasonOf(target));
  }

  /**
   * Creates one backup whose headers pass admission and whose content fails the replay.
   *
   * <p>The source database of that backup carries an unsupported storage layout version. The
   * backup header records the layout version of this build, so the admission of a later restore
   * accepts the chain. The configuration load of the replay then refuses the restored content.
   */
  private void createUnusableBackup(YouTrackDBImpl youTrackDB) throws Exception {
    if (unusableBackupCreated) {
      return;
    }
    unusableBackupCreated = true;
    youTrackDB.create(UNUSABLE_SOURCE, DatabaseType.DISK, ADMIN, PASSWORD, ADMIN);
    var storage = storageOf(youTrackDB, UNUSABLE_SOURCE);
    var configuration = (CollectionBasedStorageConfiguration) storage.configuration;
    storage.getAtomicOperationsManager().executeInsideAtomicOperation(
        atomicOperation -> configuration.updateVersionForTesting(atomicOperation, 23));
    storage.fullBackup(unusableBackupPath);
  }

  /** Creates the source database with one class and one record. */
  private void createSourceDatabase(YouTrackDBImpl youTrackDB) {
    createSourceDatabase(youTrackDB, "restored");
  }

  /** Creates a source whose single record identifies the backup used by a restore. */
  private void createSourceDatabase(YouTrackDBImpl youTrackDB, String value) {
    createSourceDatabase(youTrackDB, value, YouTrackDBConfig.defaultConfig());
  }

  private void createSourceDatabase(YouTrackDBImpl youTrackDB, String value,
      YouTrackDBConfig config) {
    youTrackDB.create(SOURCE, DatabaseType.DISK, config, ADMIN, PASSWORD, ADMIN);
    try (var session = youTrackDB.open(SOURCE, ADMIN, PASSWORD)) {
      session.getMetadata().getSchema().createClass(RECORD_CLASS);
      session.begin();
      var entity = session.newEntity(RECORD_CLASS);
      entity.setProperty("value", value);
      session.commit();
    }
  }

  private YouTrackDBImpl openManager() {
    return (YouTrackDBImpl) YourTracks.instance(databasesPath.toString());
  }

  private static YouTrackDBInternalEmbedded internalOf(YouTrackDBImpl youTrackDB) {
    return (YouTrackDBInternalEmbedded) youTrackDB.internal;
  }

  private static AbstractStorage storageOf(YouTrackDBImpl youTrackDB, String databaseName) {
    var storage = internalOf(youTrackDB).getStorage(databaseName);
    assertNotNull("the database must hold one registered storage", storage);
    return storage;
  }

  /** Returns the temporary chain directories of restore requests of the target name. */
  private List<String> temporaryChainDirectories() throws IOException {
    var temporaryRoot = Path.of(System.getProperty("java.io.tmpdir"));
    try (var paths = Files.list(temporaryRoot)) {
      return paths
          .map(path -> path.getFileName().toString())
          .filter(name -> name.startsWith(target + "-ytdb-backup"))
          .sorted()
          .toList();
    }
  }

  /** Returns the admission reason of one database directory, or null for an accepted image. */
  private StorageAdmissionException.Reason admissionReasonOf(String databaseName) {
    try {
      new StorageBootstrapMetadata(databasesPath.resolve(databaseName), FEATURE_FORMAT)
          .readActiveRequired();
      return null;
    } catch (StorageAdmissionException rejection) {
      return rejection.reason();
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /** Returns the admission reason inside the cause chain of one failure. */
  private static StorageAdmissionException.Reason admissionReason(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof StorageAdmissionException admission) {
        return admission.reason();
      }
    }
    return null;
  }

  /** Joins every message of the cause chain of one failure. */
  private static String rootMessage(Throwable failure) {
    var message = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      message.append(cause.getMessage()).append(' ');
    }
    return message.toString();
  }

  private Iterator<String> backupFileNames() {
    try (var paths = Files.list(backupPath)) {
      List<String> names =
          paths.map(path -> path.getFileName().toString()).filter(name -> name.endsWith(".ibu"))
              .sorted()
              .toList();
      return names.iterator();
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  private InputStream openBackupFile(String fileName) {
    try {
      return Files.newInputStream(backupPath.resolve(fileName));
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /** Returns a truncated stream of one backup file, which interrupts the content stage. */
  private InputStream openTruncatedBackupFile(String fileName) {
    try {
      var content = Files.readAllBytes(backupPath.resolve(fileName));
      return new ByteArrayInputStream(Arrays.copyOf(content, Math.min(64, content.length)));
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /** Removes every entry of one target and keeps the authority lock file. */
  private static void deleteEveryEntryExceptTheAuthorityLockFile(Path storageDirectory)
      throws IOException {
    try (var paths = Files.list(storageDirectory)) {
      for (var path : paths.toList()) {
        if (!path.getFileName().toString().endsWith(".bsml")) {
          FileUtils.deleteRecursively(path.toFile());
        }
      }
    }
  }

  /** Returns the sorted names of every entry of one directory. */
  private static List<String> entryNames(Path directory) throws IOException {
    try (var paths = Files.list(directory)) {
      return paths.map(path -> path.getFileName().toString()).sorted().toList();
    }
  }

  private static List<String> bootstrapArtifactNames(Path storageDirectory) throws IOException {
    try (var paths = Files.list(storageDirectory)) {
      return paths
          .map(path -> path.getFileName().toString())
          .filter(StorageBootstrapMetadata::isBootstrapArtifactName)
          .sorted()
          .toList();
    }
  }
}
