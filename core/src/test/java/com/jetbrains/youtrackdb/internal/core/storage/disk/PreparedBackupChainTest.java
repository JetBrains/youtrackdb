package com.jetbrains.youtrackdb.internal.core.storage.disk;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.core.exception.UnsupportedBackupException;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Covers the cleanup policy of the prepared copies of one restore request.
 *
 * <p>One request owns one prepared chain. The close of that chain removes every prepared copy and
 * the temporary directory of the request. A failed removal never decides the outcome of the
 * request, because leftover temporary files change no database.
 *
 * <p>Each test of this class states one scenario and one expected outcome in its own comment.
 */
public class PreparedBackupChainTest {

  private static final String DATABASE = "preparedChainDatabase";

  /** The source descriptor is unavailable before admission and after cleanup for either layout. */
  @Test
  public void sourceDescriptorHasThePreparedRequestLifetime() throws Exception {
    for (var format : List.of(StorageFormat.LAYOUT_29, StorageFormat.LAYOUT_30)) {
      var directory = Files.createDirectory(root.resolve(format.name()));
      var chain = new PreparedBackupChain(DATABASE, directory);
      assertThrows(IllegalStateException.class, chain::sourceFormat);
      chain.completePreparation(9, format);
      assertSame(format, chain.sourceFormat());
      chain.close();
      assertThrows(IllegalStateException.class, chain::sourceFormat);
    }
  }

  private Path root;

  /** Prepared restore accepts mixed backup encodings and copies every unit byte exactly. */
  @Test
  public void prepareMixedVersionChainPreservesBytesAndRejectsEitherHashFailure() throws Exception {
    var id = java.util.UUID.randomUUID();
    var names = new java.util.ArrayList<String>();
    for (int sequence = 0; sequence < 6; sequence++) {
      var version = sequence < 3 ? sequence + 3 : 5;
      names.add(BackupUnitFiles.writeUnit(root, id, DATABASE, sequence, sequence == 0,
          version, BackupUnitFiles.supportedFeatureFormat(),
          BackupUnitFiles.supportedLayoutVersion(),
          BackupUnitFiles.COMPLETED_CREATION_EVIDENCE, true));
      if (sequence >= 3) {
        var path = root.resolve(names.getLast());
        var bytes = Files.readAllBytes(path);
        Files.write(path, BackupUnitFiles.version6Bytes(new byte[19],
            java.util.Arrays.copyOfRange(bytes, bytes.length - 74, bytes.length),
            DiskStorage.BARRIER_PRESENT, sequence == 3 ? null
                : new DiskStorage.BackupContinuity(java.util.UUID.randomUUID(),
                    java.util.UUID.randomUUID())));
      }
    }
    if (com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.ProcessPageSize
        .kibibytes() != 8) {
      assertThrows(IllegalArgumentException.class,
          () -> DiskStorage.prepareBackupChain(DATABASE, root, id.toString()));
      return;
    }
    try (var chain = DiskStorage.prepareBackupChain(DATABASE, root, id.toString())) {
      assertEquals(names.size(), chain.units().size());
      for (int i = 0; i < names.size(); i++) {
        org.junit.Assert.assertArrayEquals(Files.readAllBytes(root.resolve(names.get(i))),
            Files.readAllBytes(chain.units().get(i).left()));
        assertEquals(i == 0, chain.units().get(i).rightBoolean());
      }
    }
    var path = root.resolve(names.getLast());
    var sound = Files.readAllBytes(path);
    for (boolean payloadDamage : new boolean[] {true, false}) {
      var damaged = sound.clone();
      damaged[payloadDamage ? 0 : damaged.length - 122 + 16] ^= 1;
      if (!payloadDamage) {
        BackupUnitFiles.repairVersion6Hashes(damaged, false, true);
      }
      Files.write(path, damaged);
      assertThrows(
          com.jetbrains.youtrackdb.internal.core.exception.UnsupportedBackupException.class,
          () -> DiskStorage.prepareBackupChain(DATABASE, root, id.toString()));
      org.junit.Assert.assertArrayEquals(damaged, Files.readAllBytes(path));
    }
  }

  /** Both ordinary v7 layouts prepare exact copies. Damaged content admits no chain. */
  @Test
  public void prepareVersionSevenLayoutsAndCleanUpOnCloseAndContentRefusal() throws Exception {
    for (var format : List.of(StorageFormat.LAYOUT_29, StorageFormat.LAYOUT_30)) {
      var id = UUID.randomUUID();
      var requestName = DATABASE + "-" + id;
      var sourceDirectory = Files.createDirectory(root.resolve(format.name()));
      var name = BackupUnitFiles.writeUnit(sourceDirectory, id, DATABASE, 0, true, 7,
          BackupUnitFiles.supportedFeatureFormat(), format.layoutVersion(),
          BackupUnitFiles.COMPLETED_CREATION_EVIDENCE, true);
      var source = sourceDirectory.resolve(name);
      var sound = Files.readAllBytes(source);
      Path copies;
      try (
          var chain = DiskStorage.prepareBackupChain(requestName, sourceDirectory, id.toString())) {
        assertSame(format, chain.sourceFormat());
        assertEquals(1, chain.units().size());
        assertTrue(chain.units().getFirst().rightBoolean());
        assertArrayEquals(sound, Files.readAllBytes(chain.units().getFirst().left()));
        copies = chain.temporaryDirectory();
      }
      assertFalse(Files.exists(copies));
      assertArrayEquals(sound, Files.readAllBytes(source));

      var damaged = sound.clone();
      // Mutate the payload without changing the identifiable header.
      damaged[0] ^= 1;
      Files.write(source, damaged);
      var refusal = assertThrows(UnsupportedBackupException.class,
          () -> DiskStorage.prepareBackupChain(requestName, sourceDirectory, id.toString()));
      assertTrue(refusal.getMessage(), refusal.getMessage().contains("contains invalid content"));
      try (var paths = Files.list(copies.getParent())) {
        assertFalse("a refused request must leave no prepared copies",
            paths.anyMatch(path -> path.getFileName().toString()
                .startsWith(requestName + "-ytdb-backup")));
      }
      assertArrayEquals(damaged, Files.readAllBytes(source));
    }
  }

  @Before
  public void createRoot() throws Exception {
    root = Files.createTempDirectory("prepared-chain-");
  }

  @After
  public void deleteRoot() {
    FileUtils.deleteRecursively(root.toFile());
  }

  /**
   * One close of a finished request removes every prepared copy.
   *
   * <p>The scenario prepares one temporary directory with one copy and closes the chain. The
   * expected outcome has two parts. The close reports no failure. The temporary directory leaves.
   */
  @Test
  public void closeRemovesEveryPreparedCopy() throws Exception {
    var temporaryDirectory = Files.createDirectories(root.resolve("request"));
    Files.writeString(temporaryDirectory.resolve("unit.ibu"), "prepared copy");
    var chain = new PreparedBackupChain(DATABASE, temporaryDirectory);

    chain.close();

    assertFalse("the close must remove the temporary directory",
        Files.exists(temporaryDirectory));
  }

  /**
   * One failed cleanup after a successful request reports no failure to the caller.
   *
   * <p>A successful restore already activated its target when the cleanup runs. A cleanup failure
   * therefore stays a warning of the log, and the restore keeps its success. The scenario removes
   * the temporary directory of the request from outside, which fails the later cleanup. The
   * expected outcome is one close without any failure.
   */
  @Test
  public void failedCleanupAfterSuccessReportsNoFailure() throws Exception {
    var temporaryDirectory = Files.createDirectories(root.resolve("request"));
    var chain = new PreparedBackupChain(DATABASE, temporaryDirectory);
    var warning = new AtomicReference<LogRecord>();
    var logger = Logger.getLogger(PreparedBackupChain.class.getName());
    var previousLevel = logger.getLevel();
    var expectedPath = temporaryDirectory.toAbsolutePath().toString();
    var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        if (record.getLevel().intValue() >= Level.WARNING.intValue()
            && record.getMessage().contains(expectedPath)) {
          warning.set(record);
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    handler.setLevel(Level.ALL);
    logger.setLevel(Level.ALL);
    logger.addHandler(handler);
    // The removal from outside fails the cleanup of the request, because the cleanup then finds
    // no directory of its own.
    Files.delete(temporaryDirectory);

    try {
      chain.close();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }

    assertFalse("the temporary directory must stay absent", Files.exists(temporaryDirectory));
    assertNotNull("the failed cleanup must report one warning", warning.get());
    assertTrue("the warning must name the temporary directory, saw: " + warning.get().getMessage(),
        warning.get().getMessage().contains(temporaryDirectory.toAbsolutePath().toString()));
  }

  /**
   * One failed cleanup of a failed request keeps the primary failure primary.
   *
   * <p>The request reports its own failure, and the cleanup failure joins that failure as one
   * suppressed failure. The scenario removes the temporary directory from outside and then closes
   * the chain behind one primary failure.
   *
   * <p>The expected outcome has three parts. The primary
   * failure stays unchanged. The primary failure carries one suppressed cleanup failure. That
   * suppressed failure names the temporary directory.
   */
  @Test
  public void failedCleanupOfAFailedRequestStaysSuppressed() throws Exception {
    var temporaryDirectory = Files.createDirectories(root.resolve("request"));
    var chain = new PreparedBackupChain(DATABASE, temporaryDirectory);
    var primaryFailure = new IllegalStateException("the primary failure of this request");
    Files.delete(temporaryDirectory);

    chain.closeSuppressing(primaryFailure);

    assertEquals("the primary failure must keep its message",
        "the primary failure of this request", primaryFailure.getMessage());
    assertEquals("the cleanup failure must join the primary failure",
        1, primaryFailure.getSuppressed().length);
    assertTrue(
        "the suppressed failure must name the temporary directory, saw: "
            + primaryFailure.getSuppressed()[0].getMessage(),
        primaryFailure.getSuppressed()[0].getMessage()
            .contains(temporaryDirectory.toAbsolutePath().toString()));
  }

  /**
   * One second close of one chain removes nothing and reports nothing.
   *
   * <p>The scenario closes one chain twice. The expected outcome is one silent second close, so
   * an owner that closes twice never reports a failure of an absent directory.
   */
  @Test
  public void secondCloseReportsNoFailure() throws Exception {
    var temporaryDirectory = Files.createDirectories(root.resolve("request"));
    var chain = new PreparedBackupChain(DATABASE, temporaryDirectory);

    chain.close();
    chain.close();

    assertFalse("the temporary directory must stay absent", Files.exists(temporaryDirectory));
  }

  /**
   * One replay of a closed chain reports the closed state.
   *
   * <p>The completeness check of one replay is defense in depth. The scenario closes one complete
   * chain and then requests a replay of that chain. The expected outcome is one refusal that
   * names the closed chain.
   */
  @Test
  public void replayOfAClosedChainIsRefused() throws Exception {
    var temporaryDirectory = Files.createDirectories(root.resolve("request"));
    var chain = new PreparedBackupChain(DATABASE, temporaryDirectory);
    chain.completePreparation(7, StorageFormat.LAYOUT_29);
    chain.close();

    var refusal = assertThrows(IllegalStateException.class, chain::requireComplete);

    assertTrue("the refusal must name the closed chain, saw: " + refusal.getMessage(),
        refusal.getMessage().contains("closed already"));
  }

  /**
   * One replay of an unvalidated chain reports the missing validation.
   *
   * <p>The scenario requests a replay of one chain without any complete preparation. The expected
   * outcome is one refusal that names the missing validation.
   */
  @Test
  public void replayOfAnUnvalidatedChainIsRefused() throws Exception {
    var temporaryDirectory = Files.createDirectories(root.resolve("request"));
    var chain = new PreparedBackupChain(DATABASE, temporaryDirectory);

    var refusal = assertThrows(IllegalStateException.class, chain::requireComplete);

    assertTrue("the refusal must name the missing validation, saw: " + refusal.getMessage(),
        refusal.getMessage().contains("no complete validation"));
  }

  /**
   * One prepared chain reports its units in the order of the chain.
   *
   * <p>The scenario adds one full backup and one increment to the chain.
   *
   * <p>The expected outcome has
   * three parts. The unit list keeps the order of the chain. The full-backup flag of each unit
   * survives. The last transaction identifier of the chain reaches the owner.
   */
  @Test
  public void preparedChainReportsItsUnitsInChainOrder() throws Exception {
    var temporaryDirectory = Files.createDirectories(root.resolve("request"));
    var chain = new PreparedBackupChain(DATABASE, temporaryDirectory);
    var fullBackup = temporaryDirectory.resolve("full.ibu");
    var increment = temporaryDirectory.resolve("increment.ibu");

    chain.addUnit(fullBackup, true);
    chain.addUnit(increment, false);
    chain.completePreparation(11, StorageFormat.LAYOUT_30);

    assertEquals("the chain must keep two units", 2, chain.units().size());
    assertSame("the full backup must open the chain", fullBackup, chain.units().getFirst().left());
    assertTrue("the first unit must carry the full-backup flag",
        chain.units().getFirst().rightBoolean());
    assertFalse("the second unit must carry no full-backup flag",
        chain.units().get(1).rightBoolean());
    assertEquals("the chain must report its last transaction identifier", 11, chain.lastTxId());
  }
}
