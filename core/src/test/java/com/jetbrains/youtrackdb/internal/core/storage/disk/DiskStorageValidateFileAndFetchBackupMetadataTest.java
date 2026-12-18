package com.jetbrains.youtrackdb.internal.core.storage.disk;

import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import net.jpountz.xxhash.XXHashFactory;
import org.junit.Assert;
import org.junit.Test;

public class DiskStorageValidateFileAndFetchBackupMetadataTest {

  /** Literal v6 offsets preserve all shared fields, optional pairs and both hash boundaries. */
  @Test
  public void versionSixContinuityAndEveryByteAreValidated() throws Exception {
    var id = UUID.randomUUID();
    var name = BackupUnitFiles.unitFileName(id, "db", 1);
    var sharedUnit = backupUnitWithHeader(id, 1, 5,
        BackupUnitFiles.supportedFeatureFormat(), BackupUnitFiles.supportedLayoutVersion(),
        BackupUnitFiles.COMPLETED_CREATION_EVIDENCE, true);
    var shared = java.util.Arrays.copyOfRange(sharedUnit, sharedUnit.length - 74,
        sharedUnit.length);
    var pair = new DiskStorage.BackupContinuity(new UUID(0x123456789abcdefL, 0x23456789abcdef1L),
        new UUID(0x3456789abcdef12L, 0x456789abcdef123L));
    for (var length : new int[] {390, 391, 511, 512, 65539}) {
      for (var continuity : new DiskStorage.BackupContinuity[] {null, pair}) {
        var unit = BackupUnitFiles.version6Bytes(new byte[length], shared,
            DiskStorage.BARRIER_PRESENT, continuity);
        var tail = unit.length - 122;
        Assert.assertTrue(tail % 512 <= 390);
        Assert.assertEquals(6, java.nio.ByteBuffer.wrap(unit).getShort(unit.length - 74));
        Assert.assertEquals(continuity == null ? 0 : 0x434F4E54,
            java.nio.ByteBuffer.wrap(unit).getInt(tail + 12));
        if (continuity != null) {
          Assert.assertEquals(pair.trackerId().getMostSignificantBits(),
              java.nio.ByteBuffer.wrap(unit).getLong(tail + 16));
        }
        for (int chunk : new int[] {1, 13, 65536}) {
          var copy = new ByteArrayOutputStream();
          var input = new ByteArrayInputStream(unit) {
            private boolean zero;

            @Override
            public synchronized int read(byte[] bytes, int offset, int count) {
              zero = !zero;
              return zero ? 0 : super.read(bytes, offset, Math.min(chunk, count));
            }
          };
          var result = DiskStorage.inspectBackupUnit(name, "db", id, input, copy);
          Assert.assertArrayEquals(unit, copy.toByteArray());
          Assert.assertEquals(continuity, result.metadata().continuity());
          Assert.assertEquals(id, result.metadata().databaseId());
          Assert.assertEquals(1, result.metadata().sequenceNumber());
          Assert.assertEquals(42, result.metadata().lastTxId());
          Assert.assertEquals(DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29),
              result.metadata().semanticIdentity());
        }
      }
    }
    var sound = BackupUnitFiles.version6Bytes(new byte[103], shared,
        DiskStorage.BARRIER_PRESENT, pair);
    var tail = sound.length - 122;
    // UUIDs, marker, barrier and checksum must not escape either integrity check.
    for (int offset = 0; offset < 48; offset++) {
      for (boolean repairMetadata : new boolean[] {true, false}) {
        var damaged = sound.clone();
        damaged[tail + offset] ^= 1;
        BackupUnitFiles.repairVersion6Hashes(damaged, repairMetadata, !repairMetadata);
        var copied = new ByteArrayOutputStream();
        var result = DiskStorage.inspectBackupUnit(name, "db", id,
            new ByteArrayInputStream(damaged), copied);
        Assert.assertArrayEquals(damaged, copied.toByteArray());
        // Repairing the checksum erases a mutation to the checksum itself.
        if (repairMetadata && offset < 8) {
          Assert.assertNotNull(result.metadata());
        } else {
          Assert.assertNull("offset " + offset, result.metadata());
          Assert.assertEquals(repairMetadata, result.contentCheckFailed());
        }
      }
    }
    for (int marker : new int[] {0, 0x434F4E54, 1, -1}) {
      var unit = sound.clone();
      java.nio.ByteBuffer.wrap(unit).putInt(tail + 12, marker);
      BackupUnitFiles.repairVersion6Hashes(unit, true, true);
      var result = DiskStorage.inspectBackupUnit(name, "db", id,
          new ByteArrayInputStream(unit), null);
      if (marker == 0 || marker == 0x434F4E54) {
        Assert.assertEquals(marker == 0 ? null : pair, result.metadata().continuity());
      } else {
        Assert.assertEquals(DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
            result.classification());
        Assert.assertTrue(result.detail().contains("marker"));
        unit[0] ^= 1;
        result = DiskStorage.inspectBackupUnit(name, "db", id,
            new ByteArrayInputStream(unit), null);
        Assert.assertTrue(result.contentCheckFailed());
        Assert.assertEquals(DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
            result.classification());
      }
    }
    for (int size : new int[] {0, 73, 74, 85, 86, 121}) {
      var shortUnit = java.util.Arrays.copyOfRange(sound, sound.length - size, sound.length);
      Assert.assertNull(DiskStorage.inspectBackupUnit(name, "db", id,
          new ByteArrayInputStream(shortUnit), null).metadata());
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadata() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataWithContent() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance()
            .newStreamingHash64(DiskStorage.XX_HASH_SEED)) {

      final var content = new byte[1024];
      for (var i = 0; i < content.length; i++) {
        content[i] = (byte) i;
      }

      outputStream.write(content);
      xxHash64.update(content, 0, content.length);

      try (var dataOutputStream = new DataOutputStream(outputStream)) {
        dataOutputStream.writeShort(backupFormatVersion);
        dataOutputStream.writeLong(uuid.getLeastSignificantBits());
        dataOutputStream.writeLong(uuid.getMostSignificantBits());
        dataOutputStream.writeInt(sequenceNumber);
        dataOutputStream.writeLong(startLsn.getSegment());
        dataOutputStream.writeInt(startLsn.getPosition());
        dataOutputStream.writeLong(endLsn.getSegment());
        dataOutputStream.writeInt(endLsn.getPosition());
        dataOutputStream.writeLong(42L);
        writeSupportedSemanticIdentity(dataOutputStream);

        dataOutputStream.flush();

        final var metadata = outputStream.toByteArray();
        xxHash64.update(metadata, content.length, metadata.length - content.length);

        final var hashCode = xxHash64.getValue();
        dataOutputStream.writeLong(hashCode);
        dataOutputStream.flush();

        try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray());
            var copyStream = new ByteArrayOutputStream()) {
          final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

          final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
              inputStream, copyStream);

          Assert.assertNotNull(result);
          Assert.assertEquals(backupMetadata, result);
          Assert.assertArrayEquals(outputStream.toByteArray(), copyStream.toByteArray());
        }
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataBrokenHash() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      dataOutputStream.writeLong(123);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataBrokenUUID() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits() + 1);
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataBrokenSequenceNumber() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber + 1);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataFileTooShort() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

    try (var outputStream = new ByteArrayOutputStream()) {
      outputStream.write(new byte[10]);

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  /**
   * An old backup header carries backup format version 2 and is unsupported.
   *
   * <p>Version 2 holds no semantic database format and no creation completion evidence. The
   * validation therefore rejects the unit, even when the rest of the header is well formed.
   */
  @Test
  public void testValidateFileAndFetchBackupMetadataVersionMismatch() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 2;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataFileNameTooShort() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = "short.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataInvalidFileNameUUID() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = "invalid-uuid-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataInvalidLastLsn() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(-1, -1);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataInvalidSequenceNumberInFileName()
      throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-invalid-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataEmptyInputStream() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

    try (var inputStream = new ByteArrayInputStream(new byte[0])) {
      final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
          inputStream, null);

      Assert.assertNull(result);
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataWithNullDbUUID() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        // Pass null for dbUUID - should skip UUID validation
        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", null,
            inputStream, null);

        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataWithNullStartLsn() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    // When startLsn is (-1, -1), the returned metadata should have null startLsn
    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, null, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(-1); // startLsn segment
      dataOutputStream.writeInt(-1); // startLsn position
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
        Assert.assertNull(result.startLsn());
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataWithLargeContent() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance()
            .newStreamingHash64(DiskStorage.XX_HASH_SEED)) {

      // Content larger than 64KB buffer to exercise multiple read iterations
      // and the shifting metadata logic
      final var content = new byte[(100 << 10)]; // 100KB
      for (var i = 0; i < content.length; i++) {
        content[i] = (byte) i;
      }

      outputStream.write(content);
      xxHash64.update(content, 0, content.length);

      try (var dataOutputStream = new DataOutputStream(outputStream)) {
        dataOutputStream.writeShort(backupFormatVersion);
        dataOutputStream.writeLong(uuid.getLeastSignificantBits());
        dataOutputStream.writeLong(uuid.getMostSignificantBits());
        dataOutputStream.writeInt(sequenceNumber);
        dataOutputStream.writeLong(startLsn.getSegment());
        dataOutputStream.writeInt(startLsn.getPosition());
        dataOutputStream.writeLong(endLsn.getSegment());
        dataOutputStream.writeInt(endLsn.getPosition());
        dataOutputStream.writeLong(42L);
        writeSupportedSemanticIdentity(dataOutputStream);

        dataOutputStream.flush();

        final var metadataBytes = outputStream.toByteArray();
        xxHash64.update(metadataBytes, content.length, metadataBytes.length - content.length);

        final var hashCode = xxHash64.getValue();
        dataOutputStream.writeLong(hashCode);
        dataOutputStream.flush();

        try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray());
            var copyStream = new ByteArrayOutputStream()) {
          final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

          final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
              inputStream, copyStream);

          Assert.assertNotNull(result);
          Assert.assertEquals(backupMetadata, result);
          Assert.assertArrayEquals(outputStream.toByteArray(), copyStream.toByteArray());
        }
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataInvalidLastLsnSegmentOnly() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(-1); // Invalid segment
      dataOutputStream.writeInt(2); // Valid position
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataInvalidLastLsnPositionOnly()
      throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(2); // Valid segment
      dataOutputStream.writeInt(-1); // Invalid position
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataFileNameUUIDMismatch() throws IOException {
    final var metadataUuid = UUID.randomUUID();
    final var fileNameUuid = UUID.randomUUID(); // Different UUID in filename
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    // The result should still be returned (with warning logged) using the filename UUID
    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, fileNameUuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(metadataUuid.getLeastSignificantBits());
      dataOutputStream.writeLong(metadataUuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        // Use fileNameUuid in filename but metadataUuid in content
        final var fileName = fileNameUuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        // Pass null dbUUID to skip the first UUID check, testing only filename vs metadata UUID mismatch
        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", null,
            inputStream, null);

        // Should return metadata with filename UUID (warning only, no rejection)
        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataBrokenUUIDHigherBits() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits() + 1); // Different higher bits
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull(result);
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataPartialStartLsnSegmentOnly()
      throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    // When only segment is -1, startLsn should be null
    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, null, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(-1); // startLsn segment is -1
      dataOutputStream.writeInt(1); // startLsn position is valid
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
        Assert.assertNull(result.startLsn());
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataPartialStartLsnPositionOnly()
      throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    // When only position is -1, startLsn should be null
    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, null, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(1); // startLsn segment is valid
      dataOutputStream.writeInt(-1); // startLsn position is -1
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
        Assert.assertNull(result.startLsn());
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataMissingDashAfterSequenceNumber()
      throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        // The file name carries no dash after the sequence number, because the database name
        // part is missing.
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + ".ibu";

        // The inspection refuses such a name in a controlled way. The unit stays
        // unclassifiable, so no automatic removal ever covers it.
        final var inspection = DiskStorage.inspectBackupUnit(fileName, "db", uuid,
            inputStream, null);

        Assert.assertNull("a name without the sequence dash must reject the unit",
            inspection.metadata());
        Assert.assertEquals(
            "a name without the sequence dash must stay unclassifiable",
            DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
            inspection.classification());
        Assert.assertTrue(
            "the detail must name the missing sequence number, saw: " + inspection.detail(),
            inspection.detail().contains("no backup sequence number"));
      }
    }
  }

  @Test
  public void testValidateFileAndFetchBackupMetadataWithSmallChunkReading() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance()
            .newStreamingHash64(DiskStorage.XX_HASH_SEED)) {

      // Content larger than metadata size to establish metadataCandidate
      final var content = new byte[100];
      for (var i = 0; i < content.length; i++) {
        content[i] = (byte) i;
      }

      outputStream.write(content);
      xxHash64.update(content, 0, content.length);

      try (var dataOutputStream = new DataOutputStream(outputStream)) {
        dataOutputStream.writeShort(backupFormatVersion);
        dataOutputStream.writeLong(uuid.getLeastSignificantBits());
        dataOutputStream.writeLong(uuid.getMostSignificantBits());
        dataOutputStream.writeInt(sequenceNumber);
        dataOutputStream.writeLong(startLsn.getSegment());
        dataOutputStream.writeInt(startLsn.getPosition());
        dataOutputStream.writeLong(endLsn.getSegment());
        dataOutputStream.writeInt(endLsn.getPosition());
        dataOutputStream.writeLong(42L);
        writeSupportedSemanticIdentity(dataOutputStream);

        dataOutputStream.flush();

        final var metadataBytes = outputStream.toByteArray();
        xxHash64.update(metadataBytes, content.length, metadataBytes.length - content.length);

        final var hashCode = xxHash64.getValue();
        dataOutputStream.writeLong(hashCode);
        dataOutputStream.flush();

        final var fullData = outputStream.toByteArray();

        // Custom InputStream that returns data in small chunks
        try (var smallChunkInputStream = new InputStream() {
          private int position = 0;
          private static final int chunkSize = 10; // Small chunk size to exercise shifting logic

          @Override
          public int read() throws IOException {
            if (position >= fullData.length) {
              return -1;
            }
            return fullData[position++] & 0xFF;
          }

          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            if (position >= fullData.length) {
              return -1;
            }
            var bytesToRead = Math.min(chunkSize, Math.min(len, fullData.length - position));
            System.arraycopy(fullData, position, b, off, bytesToRead);
            position += bytesToRead;
            return bytesToRead;
          }
        }) {
          final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

          final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
              smallChunkInputStream, null);

          Assert.assertNotNull(result);
          Assert.assertEquals(backupMetadata, result);
        }
      }
    }
  }

  /**
   * Test to cover lines 1037-1038: the case when inputStream.read() returns 0. This is a defensive
   * code path that handles streams that may return 0 bytes read. The test returns 0 on the first
   * read, then returns actual data on subsequent reads.
   */
  @Test
  public void testValidateFileAndFetchBackupMetadataWithZeroReadInputStream() throws IOException {
    final var uuid = UUID.randomUUID();
    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, uuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      final var fullData = outputStream.toByteArray();

      // Custom InputStream that returns 0 on the first read to trigger the continue branch
      // at lines 1037-1038, then returns actual data on subsequent reads
      try (var zeroReadInputStream = new InputStream() {
        private int position = 0;
        private boolean returnedZero = false;

        @Override
        public int read() throws IOException {
          if (position >= fullData.length) {
            return -1;
          }
          return fullData[position++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
          // Return 0 on the first read to exercise the continue branch (lines 1037-1038)
          if (!returnedZero) {
            returnedZero = true;
            return 0;
          }
          if (position >= fullData.length) {
            return -1;
          }
          var bytesToRead = Math.min(len, fullData.length - position);
          System.arraycopy(fullData, position, b, off, bytesToRead);
          position += bytesToRead;
          return bytesToRead;
        }
      }) {
        final var fileName = uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", uuid,
            zeroReadInputStream, null);

        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
      }
    }
  }

  /**
   * Test to cover line 1167: the most significant bits comparison in the filename UUID vs metadata
   * UUID check. This test creates UUIDs where least significant bits match but most significant
   * bits differ, forcing evaluation of the second part of the OR condition at line 1167.
   */
  @Test
  public void testValidateFileAndFetchBackupMetadataFileNameUUIDMostSignificantBitsMismatch()
      throws IOException {
    // Create two UUIDs with same least significant bits but different most significant bits
    final var leastSignificantBits = 0x123456789ABCDEF0L;
    final var metadataMostSignificantBits = 0xFEDCBA9876543210L;
    final var fileNameMostSignificantBits = 0xFEDCBA9876543211L; // Different by 1

    final var metadataUuid = new UUID(metadataMostSignificantBits, leastSignificantBits);
    final var fileNameUuid = new UUID(fileNameMostSignificantBits, leastSignificantBits);

    final var sequenceNumber = 1;
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);
    final var backupFormatVersion = 3;

    // The result should still be returned (with warning logged) using the filename UUID
    final var backupMetadata = new DiskStorage.BackupMetadata(backupFormatVersion, fileNameUuid,
        sequenceNumber, startLsn, endLsn, 42L,
        DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29), null, 0);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {

      dataOutputStream.writeShort(backupFormatVersion);
      // Write metadata UUID (different most significant bits than filename)
      dataOutputStream.writeLong(metadataUuid.getLeastSignificantBits());
      dataOutputStream.writeLong(metadataUuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      writeSupportedSemanticIdentity(dataOutputStream);

      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      xxHash64.update(metadata, 0, metadata.length);

      final var hashCode = xxHash64.getValue();
      dataOutputStream.writeLong(hashCode);
      dataOutputStream.flush();

      try (var inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
        // Use fileNameUuid in filename (same least significant bits, different most significant bits)
        final var fileName = fileNameUuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";

        // Pass null dbUUID to skip the first UUID check at lines 1131-1140
        // This test specifically covers line 1167 where:
        // - fileNameUUID.getLeastSignificantBits() == metadataUUIDLowerBits (first condition is FALSE)
        // - fileNameUUID.getMostSignificantBits() != metadataUUIDHigherBits (second condition at line 1167 is TRUE)
        final var result = DiskStorage.validateFileAndFetchBackupMetadata(fileName, "db", null,
            inputStream, null);

        // Should return metadata with filename UUID (warning only, no rejection)
        Assert.assertNotNull(result);
        Assert.assertEquals(backupMetadata, result);
      }
    }
  }

  /**
   * Writes the three semantic identity fields that this build accepts in one backup header.
   *
   * <p>The fields are the database feature format, the storage layout version, and the creation
   * completion evidence. Every valid header of this build carries these accepted values.
   */
  private static void writeSupportedSemanticIdentity(DataOutputStream dataOutputStream)
      throws IOException {
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    dataOutputStream.writeInt(identity.featureFormatVersion());
    dataOutputStream.writeInt(identity.storageLayoutVersion());
    dataOutputStream.writeInt(identity.creationEvidence());
  }

  /**
   * Builds one complete backup unit with a chosen header.
   *
   * <p>The unit holds the header alone, which is enough for every header check. A caller chooses
   * the backup format version, the three semantic identity fields, and the validity of the hash
   * code.
   *
   * @param validHash true for a hash code that matches the content
   */
  private static byte[] backupUnitWithHeader(UUID uuid, int sequenceNumber,
      int backupFormatVersion, int featureFormat, int layoutVersion, int creationEvidence,
      boolean validHash) throws IOException {
    final var startLsn = new LogSequenceNumber(1, 1);
    final var endLsn = new LogSequenceNumber(2, 2);

    try (var outputStream = new ByteArrayOutputStream();
        var xxHash64 = XXHashFactory.fastestInstance().newStreamingHash64(DiskStorage.XX_HASH_SEED);
        var dataOutputStream = new DataOutputStream(outputStream)) {
      if (backupFormatVersion == BackupUnitFiles.VERSION_4
          || backupFormatVersion == BackupUnitFiles.VERSION_5) {
        dataOutputStream.writeLong(0);
        dataOutputStream.writeInt(DiskStorage.BARRIER_ABSENT);
      }
      dataOutputStream.writeShort(backupFormatVersion);
      dataOutputStream.writeLong(uuid.getLeastSignificantBits());
      dataOutputStream.writeLong(uuid.getMostSignificantBits());
      dataOutputStream.writeInt(sequenceNumber);
      dataOutputStream.writeLong(startLsn.getSegment());
      dataOutputStream.writeInt(startLsn.getPosition());
      dataOutputStream.writeLong(endLsn.getSegment());
      dataOutputStream.writeInt(endLsn.getPosition());
      dataOutputStream.writeLong(42L);
      dataOutputStream.writeInt(featureFormat);
      dataOutputStream.writeInt(layoutVersion);
      dataOutputStream.writeInt(creationEvidence);
      dataOutputStream.flush();

      final var metadata = outputStream.toByteArray();
      if (backupFormatVersion == BackupUnitFiles.VERSION_4
          || backupFormatVersion == BackupUnitFiles.VERSION_5) {
        java.nio.ByteBuffer.wrap(metadata).putLong(DiskStorage.XX_HASH_64.hash(metadata,
            Long.BYTES, metadata.length - Long.BYTES, DiskStorage.METADATA_HASH_SEED));
      }
      xxHash64.update(metadata, 0, metadata.length);
      outputStream.reset();
      outputStream.write(metadata);
      dataOutputStream.writeLong(validHash ? xxHash64.getValue() : xxHash64.getValue() + 1);
      dataOutputStream.flush();

      var unit = outputStream.toByteArray();
      if (backupFormatVersion == 7) {
        unit = BackupUnitFiles.version7Bytes(new byte[0], unit,
            com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.ProcessPageSize
                .kibibytes());
        if (!validHash) {
          unit[unit.length - 1] ^= 1;
        }
      } else if (backupFormatVersion == BackupUnitFiles.VERSION_6) {
        unit = BackupUnitFiles.version6Bytes(new byte[0], unit, 0, null);
        if (!validHash) {
          unit[unit.length - 1] ^= 1;
        }
      }
      return unit;
    }
  }

  /** Only layouts 29, 30 and 31 are admitted or recognized as incomplete backup output. */
  @Test
  public void layoutAdmissionUsesExactSupportedSet() throws IOException {
    var uuid = UUID.randomUUID();
    for (var layout : new int[] {10, 24, 25, 26, 27, 28, 29, 30, 31, 32}) {
      for (var version : new int[] {3, 4, 5, 7}) {
        for (var validHash : new boolean[] {true, false}) {
          var unit = backupUnitWithHeader(uuid, 1, version,
              BackupUnitFiles.supportedFeatureFormat(), layout,
              BackupUnitFiles.COMPLETED_CREATION_EVIDENCE, validHash);
          var result = inspect(unit, unitFileName(uuid, 1), uuid);
          var supported = layout == 29 || layout == 30 || layout == 31;
          var expected = !supported ? DiskStorage.BackupUnitClassification.UNCLASSIFIABLE
              : validHash ? DiskStorage.BackupUnitClassification.SUPPORTED
                  : DiskStorage.BackupUnitClassification.RECOGNIZED_INCOMPLETE;
          var scenario = "encoding " + version + ", layout " + layout + ", valid hash " + validHash;
          Assert.assertEquals(scenario, expected, result.classification());
          Assert.assertEquals(scenario, !validHash, result.contentCheckFailed());
          if (supported && validHash) {
            Assert.assertEquals(layout,
                result.metadata().semanticIdentity().storageLayoutVersion());
          } else {
            Assert.assertNull(result.metadata());
          }
          var header = inspectHeader(unit, unitFileName(uuid, 1), uuid);
          Assert.assertEquals(scenario, supported ? DiskStorage.BackupUnitClassification.SUPPORTED
              : DiskStorage.BackupUnitClassification.UNCLASSIFIABLE, header.classification());
          if (!supported) {
            var guidance = switch (layout) {
              case 25, 26, 27, 28 -> "Export the database with the older YouTrackDB version."
                  + " Import that export with the new YouTrackDB version.";
              case 32 -> "A newer YouTrackDB version created this database."
                  + " Open it with that version.";
              default -> "This build supports storage layout versions 29, 30 and 31 only.";
            };
            var detail = "Unsupported storage layout version: " + layout + ". " + guidance;
            Assert.assertEquals(scenario, detail, header.detail());
            if (validHash) {
              Assert.assertEquals(scenario, detail, result.detail());
            }
          }
        }
      }
    }
  }

  /** Returns the unit file name of one database identifier and one sequence number. */
  private static String unitFileName(UUID uuid, int sequenceNumber) {
    return uuid + "-2021-01-01-00-00-00-" + sequenceNumber + "-db.ibu";
  }

  /** Inspects one prepared backup unit without any copy of its bytes. */
  private static DiskStorage.BackupUnitInspection inspect(byte[] unit, String fileName, UUID dbUUID)
      throws IOException {
    try (var inputStream = new ByteArrayInputStream(unit)) {
      return DiskStorage.inspectBackupUnit(fileName, "db", dbUUID, inputStream, null);
    }
  }

  /** Admits the header of one prepared backup unit without any content check. */
  private static DiskStorage.BackupUnitInspection inspectHeader(byte[] unit, String fileName,
      UUID dbUUID) throws IOException {
    try (var inputStream = new ByteArrayInputStream(unit)) {
      return DiskStorage.inspectBackupUnitHeader(fileName, "db", dbUUID, inputStream);
    }
  }

  /**
   * A header of another database feature format is unsupported.
   *
   * <p>The scenario writes an otherwise valid header whose feature format differs from the feature
   * format of this build. The expected outcome has two parts. The validation rejects the unit. The
   * classification refuses every automatic removal of the unit.
   */
  @Test
  public void featureFormatMismatchIsUnclassifiable() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion() + 1, identity.storageLayoutVersion(),
            identity.creationEvidence(), true);

    final var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertNull("a foreign feature format must reject the unit", inspection.metadata());
    Assert.assertEquals(
        "a foreign feature format must stay unclassifiable",
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
        inspection.classification());
  }

  /**
   * Old and future layouts retain actionable guidance in full and header-only admission.
   *
   * <p>Integrity-valid units for layouts 25 to 28 and 32 remain unclassifiable and cannot authorize
   * automatic removal. Old layouts direct export/import. Future layouts direct a newer version.
   */
  @Test
  public void storageLayoutMismatchIsUnclassifiable() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(StorageFormat.LAYOUT_29);
    for (var layout : new int[] {25, 26, 27, 28, 32}) {
      final var unit =
          backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
              identity.featureFormatVersion(), layout, identity.creationEvidence(), true);

      for (var inspection : new DiskStorage.BackupUnitInspection[] {
          inspect(unit, unitFileName(uuid, 1), uuid),
          inspectHeader(unit, unitFileName(uuid, 1), uuid)}) {
        Assert.assertNull("a foreign layout version must reject the unit", inspection.metadata());
        Assert.assertEquals(
            "a foreign layout version must stay unclassifiable",
            DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
            inspection.classification());
        var guidance = layout == 32
            ? "A newer YouTrackDB version created this database. Open it with that version."
            : "Export the database with the older YouTrackDB version."
                + " Import that export with the new YouTrackDB version.";
        Assert.assertEquals("Unsupported storage layout version: " + layout + ". " + guidance,
            inspection.detail());
      }
    }
  }

  /**
   * A header without creation completion evidence is unsupported.
   *
   * <p>The scenario writes a header of the supported format, of this feature format, and of this
   * layout version. That header carries no creation completion evidence. Such a unit is complete
   * output of a database without a finished creation.
   *
   * <p>The expected outcome has three parts. The validation rejects the unit. The failure names
   * the missing evidence. The classification refuses every automatic removal of the unit.
   */
  @Test
  public void absentCreationEvidenceIsUnclassifiable() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            DiskStorage.CREATION_EVIDENCE_ABSENT, true);

    final var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertNull(
        "absent creation completion evidence must reject the unit", inspection.metadata());
    Assert.assertTrue(
        "the detail must name the missing creation completion evidence, saw: "
            + inspection.detail(),
        inspection.detail().contains("creation completion evidence"));
    Assert.assertEquals(
        "absent creation completion evidence must stay unclassifiable",
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
        inspection.classification());
  }

  /**
   * A header with an unknown creation completion evidence value is unsupported.
   *
   * <p>The accepted evidence is one fixed marker. The scenario writes another value in that field.
   * The expected outcome is one rejected unit, so a random or truncated value never passes as
   * accepted evidence.
   */
  @Test
  public void foreignCreationEvidenceIsRejected() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            DiskStorage.CREATION_COMPLETED_EVIDENCE + 1, true);

    final var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertNull(
        "an unknown evidence value must reject the unit", inspection.metadata());
    Assert.assertEquals(
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE, inspection.classification());
  }

  /**
   * A complete supported header of this database with a broken hash is removable output.
   *
   * <p>The scenario writes the complete accepted header of one database and breaks the stored hash
   * code. The expected outcome has two parts. The validation rejects the unit. The classification
   * names recognized incomplete output, which an incremental backup removes before it extends the
   * chain.
   */
  @Test
  public void brokenHashOfRecognizedHeaderIsRemovableOutput() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), false);

    final var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertNull("a broken hash code must reject the unit", inspection.metadata());
    Assert.assertEquals(
        "a recognized header with a broken hash code must stay removable",
        DiskStorage.BackupUnitClassification.RECOGNIZED_INCOMPLETE,
        inspection.classification());
  }

  /**
   * An old header with a broken hash stays unclassifiable and therefore protected.
   *
   * <p>The scenario writes a header of the old backup format version and breaks the stored hash
   * code. The expected outcome is the unclassifiable classification, so no automatic removal ever
   * covers a unit of an earlier build.
   */
  @Test
  public void brokenHashOfOldHeaderStaysUnclassifiable() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, BackupUnitFiles.VERSION_2,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), false);

    final var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(
        "an old header must never become removable output",
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
        inspection.classification());
  }

  /**
   * An incomplete version 3 unit remains removable under the develop cleanup rule.
   *
   * <p>Develop removes a recognized incomplete version 3 unit. Version 5 does not change that rule.
   */
  @Test
  public void brokenHashOfVersion3HeaderIsRecognizedIncomplete() throws IOException {
    var uuid = UUID.randomUUID();
    var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    var unit = backupUnitWithHeader(uuid, 1, BackupUnitFiles.PREVIOUS_BACKUP_FORMAT_VERSION,
        identity.featureFormatVersion(), identity.storageLayoutVersion(),
        identity.creationEvidence(), false);

    var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(DiskStorage.BackupUnitClassification.RECOGNIZED_INCOMPLETE,
        inspection.classification());
    Assert.assertTrue(inspection.contentCheckFailed());
  }

  /**
   * Versions 3, 4, and 5 pass full and header-only admission with their proper layouts.
   */
  @Test
  public void previousAndCurrentVersionHeadersAreSupported() throws IOException {
    var uuid = UUID.randomUUID();
    var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    for (var version : new int[] {BackupUnitFiles.VERSION_3, BackupUnitFiles.VERSION_4,
        BackupUnitFiles.VERSION_5}) {
      var unit = backupUnitWithHeader(uuid, 1, version, identity.featureFormatVersion(),
          identity.storageLayoutVersion(), identity.creationEvidence(), true);
      var fileName = unitFileName(uuid, 1);

      for (var inspection : new DiskStorage.BackupUnitInspection[] {
          inspect(unit, fileName, uuid), inspectHeader(unit, fileName, uuid)}) {
        Assert.assertEquals(DiskStorage.BackupUnitClassification.SUPPORTED,
            inspection.classification());
        Assert.assertEquals(version, inspection.metadata().backupFormatVersion());
        Assert.assertNull(inspection.metadata().continuity());
      }
    }
  }

  /**
   * Neither version 2 nor version 8 passes full or header-only admission.
   *
   * <p>The refusal must name the encountered version and all five supported versions.
   */
  @Test
  public void unsupportedVersionHeadersNameTheSupportedSet() throws IOException {
    var uuid = UUID.randomUUID();
    var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    for (var version : new int[] {BackupUnitFiles.OLD_BACKUP_FORMAT_VERSION,
        BackupUnitFiles.FUTURE_BACKUP_FORMAT_VERSION}) {
      var unit = backupUnitWithHeader(uuid, 1, version, identity.featureFormatVersion(),
          identity.storageLayoutVersion(), identity.creationEvidence(), true);
      var fileName = unitFileName(uuid, 1);

      for (var inspection : new DiskStorage.BackupUnitInspection[] {
          inspect(unit, fileName, uuid), inspectHeader(unit, fileName, uuid)}) {
        Assert.assertEquals(DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
            inspection.classification());
        Assert.assertTrue(inspection.detail(), inspection.detail().contains("version " + version));
        Assert.assertTrue(inspection.detail(),
            inspection.detail().contains("versions 3, 4, 5, 6, and 7"));
      }
    }
  }

  /**
   * A recognized header of another database stays unclassifiable.
   *
   * <p>The scenario writes the complete accepted header of one database and inspects that unit
   * against another database identifier. The expected outcome is the unclassifiable
   * classification, so one database never removes the backup units of another database.
   */
  @Test
  public void recognizedHeaderOfAnotherDatabaseStaysUnclassifiable() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), false);

    final var inspection = inspect(unit, unitFileName(uuid, 1), UUID.randomUUID());

    Assert.assertEquals(
        "a unit of another database must never become removable output",
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
        inspection.classification());
  }

  /**
   * A supported unit reports its semantic identity to the caller.
   *
   * <p>The scenario writes the complete accepted header of one database. The expected outcome has
   * two parts. The inspection accepts the unit. The returned metadata carries the accepted
   * semantic identity of this build.
   */
  @Test
  public void supportedUnitCarriesTheAcceptedSemanticIdentity() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), true);

    final var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(
        DiskStorage.BackupUnitClassification.SUPPORTED, inspection.classification());
    Assert.assertNotNull(inspection.metadata());
    Assert.assertEquals(identity, inspection.metadata().semanticIdentity());
  }

  /**
   * A file name that disagrees with the header stays unclassifiable and therefore protected.
   *
   * <p>An operator can rename complete output of this build. The content check of such a unit
   * passes, so the disagreement alone proves nothing about the content. The scenario writes the
   * complete accepted header of one database under a file name of another sequence number. The
   * expected outcome has two parts. The validation rejects the unit. The classification stays
   * unclassifiable, so no automatic removal ever covers the renamed unit.
   */
  @Test
  public void namingDisagreementOfARecognizedHeaderStaysUnclassifiable() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), true);

    final var inspection = inspect(unit, unitFileName(uuid, 7), uuid);

    Assert.assertNull("a renamed unit must reject the restore", inspection.metadata());
    Assert.assertEquals(
        "a naming disagreement must never become removable output",
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
        inspection.classification());
  }

  /**
   * A file name without a valid sequence number stays unclassifiable and therefore protected.
   *
   * <p>The scenario writes the complete accepted header of one database under a file name whose
   * sequence part holds no number. The expected outcome is the unclassifiable classification, so
   * a foreign name never turns complete output into removable output.
   */
  @Test
  public void unreadableSequenceNumberOfARecognizedHeaderStaysUnclassifiable() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), true);

    final var inspection =
        inspect(unit, uuid + "-2021-01-01-00-00-00-invalid-db.ibu", uuid);

    Assert.assertEquals(
        "an unreadable sequence number must never become removable output",
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
        inspection.classification());
  }

  /**
   * An authentic unit of the earlier version 2 format stays unclassifiable and protected.
   *
   * <p>A version 2 tail is twelve bytes shorter than the shared v3 to v7 suffix.
   * Its hash code covers every byte before that hash code. This build reads the last bytes of the
   * content as header fields. The scenario inspects such a unit against the database identifier
   * (UUID) of its own database. The expected outcome has two parts. The validation rejects the
   * unit. The classification stays unclassifiable, so an incremental backup never deletes a real
   * legacy chain.
   */
  @Test
  public void authenticVersion2UnitStaysUnclassifiableForItsOwnDatabase() throws IOException {
    final var uuid = UUID.randomUUID();
    final var unit = BackupUnitFiles.legacyVersion2UnitBytes(uuid, "db", 1, true);

    final var inspection = inspect(unit, unitFileName(uuid, 1), uuid);

    Assert.assertNull("a version 2 unit must reject the restore", inspection.metadata());
    Assert.assertEquals(
        "a version 2 unit must never become removable output",
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
        inspection.classification());
  }

  /**
   * An authentic version 2 unit stays unclassifiable without any expected database identifier.
   *
   * <p>A restore of one backup directory expects any database identifier (UUID) when the caller
   * names none. The scenario inspects one authentic version 2 unit in that form. The expected
   * outcome has two parts. The validation rejects the unit. The detail names the unsupported
   * backup format version.
   */
  @Test
  public void authenticVersion2UnitStaysUnclassifiableWithoutAnExpectedIdentifier()
      throws IOException {
    final var uuid = UUID.randomUUID();
    final var unit = BackupUnitFiles.legacyVersion2UnitBytes(uuid, "db", 1, true);

    final var inspection = inspect(unit, unitFileName(uuid, 1), null);

    Assert.assertEquals(
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE, inspection.classification());
    Assert.assertTrue(
        "the detail must name the unsupported backup format version, saw: " + inspection.detail(),
        inspection.detail().contains("backup format version"));
  }

  /**
   * The header-only admission accepts one supported unit below the head of a chain.
   *
   * <p>An incremental backup admits every unit below the head of the chain from its header alone.
   * The scenario inspects one supported unit in that form. The expected outcome has two parts.
   * The admission accepts the unit. The returned metadata carries the sequence number of the
   * header.
   */
  @Test
  public void headerOnlyAdmissionAcceptsASupportedUnit() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), true);

    final var inspection = inspectHeader(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(
        DiskStorage.BackupUnitClassification.SUPPORTED, inspection.classification());
    Assert.assertNotNull(inspection.metadata());
    Assert.assertEquals(1, inspection.metadata().sequenceNumber());
  }

  /**
   * The header-only admission runs no content check and therefore removes nothing.
   *
   * <p>The head of one chain proves the content of every older unit. The scenario breaks the
   * stored hash code of one otherwise supported unit and admits that unit from its header alone.
   * The expected outcome is the supported classification, which proves that this admission reads
   * no content hash and never reports removable output.
   */
  @Test
  public void headerOnlyAdmissionSkipsTheContentCheck() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), false);

    final var inspection = inspectHeader(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(
        "the header-only admission must report no content failure",
        DiskStorage.BackupUnitClassification.SUPPORTED,
        inspection.classification());
  }

  /**
   * The header-only admission refuses an old header below the head of a chain.
   *
   * <p>The scenario admits one unit of the earlier backup format version from its header alone.
   * The expected outcome is the unclassifiable classification, so one unsupported older unit
   * refuses the extension of its chain.
   */
  @Test
  public void headerOnlyAdmissionRefusesAnOldHeader() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, BackupUnitFiles.VERSION_2,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            identity.creationEvidence(), true);

    final var inspection = inspectHeader(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE, inspection.classification());
  }

  /**
   * The header-only admission refuses a header without creation completion evidence.
   *
   * <p>The scenario admits one unit of the accepted database format without creation completion
   * evidence from its header alone. The expected outcome has two parts. The admission refuses the
   * unit. The detail names the missing creation completion evidence.
   */
  @Test
  public void headerOnlyAdmissionRefusesAbsentCreationCompletionEvidence() throws IOException {
    final var uuid = UUID.randomUUID();
    final var identity = DiskStorage.supportedBackupSemanticIdentity(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat.LAYOUT_29);
    final var unit =
        backupUnitWithHeader(uuid, 1, DiskStorage.CURRENT_BACKUP_FORMAT_VERSION,
            identity.featureFormatVersion(), identity.storageLayoutVersion(),
            DiskStorage.CREATION_EVIDENCE_ABSENT, true);

    final var inspection = inspectHeader(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE, inspection.classification());
    Assert.assertTrue(
        "the detail must name the missing creation completion evidence, saw: "
            + inspection.detail(),
        inspection.detail().contains("creation completion evidence"));
  }

  /**
   * The header-only admission refuses an authentic unit of the earlier version 2 format.
   *
   * <p>The scenario admits one authentic version 2 unit from its header alone. The expected
   * outcome is the unclassifiable classification. One real legacy unit below the head of a chain
   * therefore refuses the extension of that chain, and no deletion follows.
   */
  @Test
  public void headerOnlyAdmissionRefusesAnAuthenticVersion2Unit() throws IOException {
    final var uuid = UUID.randomUUID();
    final var unit = BackupUnitFiles.legacyVersion2UnitBytes(uuid, "db", 1, true);

    final var inspection = inspectHeader(unit, unitFileName(uuid, 1), uuid);

    Assert.assertEquals(
        DiskStorage.BackupUnitClassification.UNCLASSIFIABLE, inspection.classification());
  }

  /**
   * A real version 2 UUID can also look like the current-layout UUID at the wrong offset.
   *
   * <p>The old-layout identifier still proves version 2 in both inspection modes. Neither
   * inspection may report the version read at the current-layout position instead.
   */
  @Test
  public void legacyVersion2UuidCollisionNamesVersion2InBothInspections() throws IOException {
    var uuid = UUID.fromString("73650002-6572-2072-6572-2072656c6561");
    var unit = BackupUnitFiles.legacyVersion2UnitBytes(uuid, "db", 1, true);
    var name = unitFileName(uuid, 1);

    for (var inspection : new DiskStorage.BackupUnitInspection[] {
        inspect(unit, name, uuid), inspectHeader(unit, name, uuid)}) {
      Assert.assertEquals(DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
          inspection.classification());
      assertUnsupportedVersion(inspection, 2);
    }
  }

  /** Real version 1 tails name version 1 in full and header-only inspection. */
  @Test
  public void authenticVersion1UnitNamesItsVersionInBothInspections() throws IOException {
    var uuid = UUID.randomUUID();
    var unit = BackupUnitFiles.legacyVersion1UnitBytes(uuid, "db", 1, true);
    var name = unitFileName(uuid, 1);

    for (var inspection : new DiskStorage.BackupUnitInspection[] {
        inspect(unit, name, uuid), inspectHeader(unit, name, uuid)}) {
      Assert.assertEquals(DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
          inspection.classification());
      assertUnsupportedVersion(inspection, 1);
    }
  }

  /** A legacy version remains a refusal detail even when its stored hash is damaged. */
  @Test
  public void authenticLegacyUnitsWithBrokenHashesStillNameTheirVersions() throws IOException {
    var uuid = UUID.randomUUID();
    for (var version : new int[] {1, 2}) {
      var unit = version == 1
          ? BackupUnitFiles.legacyVersion1UnitBytes(uuid, "db", 1, true)
          : BackupUnitFiles.legacyVersion2UnitBytes(uuid, "db", 1, true);
      unit[unit.length - 1] ^= 1;
      var inspection = inspect(unit, unitFileName(uuid, 1), uuid);
      Assert.assertEquals(DiskStorage.BackupUnitClassification.UNCLASSIFIABLE,
          inspection.classification());
      assertUnsupportedVersion(inspection, version);
    }
  }

  private static void assertUnsupportedVersion(DiskStorage.BackupUnitInspection inspection,
      int version) {
    Assert.assertTrue(inspection.detail(),
        inspection.detail().contains("backup format version " + version + ","));
    Assert.assertTrue(inspection.detail(),
        inspection.detail().contains("versions 3, 4, 5, 6, and 7"));
  }
}
