package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jetbrains.youtrackdb.internal.core.config.StorageConfiguration;
import org.junit.Test;

public class StorageFormatTest {

  /** Exactly layouts 29 and 30 describe admitted images. */
  @Test
  public void supportedStoredLayoutsResolveExactly() {
    assertThat(StorageFormat.resolve(29)).isSameAs(StorageFormat.LAYOUT_29);
    assertThat(StorageFormat.resolve(29).layoutVersion()).isEqualTo(29);
    assertThat(StorageFormat.resolve(30)).isSameAs(StorageFormat.LAYOUT_30);
    assertThat(StorageFormat.resolve(30).layoutVersion()).isEqualTo(30);
    assertThat(StorageFormat.resolve(29)).isNotSameAs(StorageFormat.resolve(30));
  }

  /** Both supported descriptors have independent persisted discriminators. */
  @Test
  public void supportedSetContainsOnlyLayouts29And30() {
    assertThat(StorageFormat.values())
        .containsExactlyInAnyOrder(StorageFormat.LAYOUT_29, StorageFormat.LAYOUT_30);
    assertThat(StorageFormat.values()).extracting(StorageFormat::layoutVersion)
        .containsExactlyInAnyOrder(29, 30);
  }

  /** Ordinary creation uses layout 29 even though this build also supports layout 30. */
  @Test
  public void productionDefaultUsesLayout29() {
    assertThat(StorageFormat.productionDefault()).isSameAs(StorageFormat.resolve(29));
    assertThat(StorageFormat.productionDefault().layoutVersion()).isEqualTo(29);
    assertThat(StorageConfiguration.CURRENT_VERSION).isEqualTo(29);
    assertThat(StorageFormat.productionDefault()).isNotSameAs(StorageFormat.resolve(30));
  }

  /** Historical layouts, unknown future values, and integer extremes reject without fallback. */
  @Test
  public void unsupportedStoredLayoutsAreExplicitlyRejected() {
    for (int version = -25; version < 29; version++) {
      assertUnsupported(version);
    }
    assertUnsupported(Integer.MIN_VALUE);
    assertUnsupported(31);
    assertUnsupported(32);
    assertUnsupported(Integer.MAX_VALUE);
  }

  private static void assertUnsupported(final int version) {
    var guidance = version >= 25 && version <= 28
        ? ". Export the database with the older YouTrackDB version."
            + " Import that export with the new YouTrackDB version."
        : version > 30
            ? ". A newer YouTrackDB version created this database. Open it with that version."
            : ". This build supports storage layout versions 29 and 30 only.";
    assertThatThrownBy(() -> StorageFormat.resolve(version))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Unsupported storage layout version: " + version + guidance);
  }

  /** Old layouts require export and import, future and unknown layouts have distinct advice. */
  @Test
  public void obsoleteLayoutsRequireExportAndImport() {
    for (var version : new int[] {25, 26, 27, 28}) {
      assertThatThrownBy(() -> StorageFormat.resolve(version))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Unsupported storage layout version: " + version
              + ". Export the database with the older YouTrackDB version."
              + " Import that export with the new YouTrackDB version.");
    }
  }

  /** Newer layouts explain their origin, including the largest stored integer. */
  @Test
  public void newerLayoutsNameTheCreatingVersion() {
    for (var version : new int[] {31, 99, Integer.MAX_VALUE}) {
      assertThatThrownBy(() -> StorageFormat.resolve(version))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Unsupported storage layout version: " + version
              + ". A newer YouTrackDB version created this database. Open it with that version.");
    }
  }

  /** Stored disagreements name both authorities, including a missing configuration value. */
  @Test
  public void disagreementsDoNotGiveImageAdmissionAdvice() {
    for (var version : new Integer[] {24, 25, 26, 27, 28, 30, null}) {
      assertThat(StorageFormat.layoutVersionDisagreement("stored value", version, "image", 29))
          .isEqualTo("The stored value reports storage layout version "
              + (version == null ? "<missing>" : version)
              + ". The image reports storage layout version 29."
              + " The stored storage layout versions disagree.")
          .doesNotContain("Export", "Import", "A newer YouTrackDB version");
    }
  }

  /** Other values, including zero and the smallest integer, receive a generic refusal. */
  @Test
  public void unknownLayoutsDoNotSuggestMigration() {
    for (var version : new int[] {Integer.MIN_VALUE, -1, 0, 24}) {
      assertThatThrownBy(() -> StorageFormat.resolve(version))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Unsupported storage layout version: " + version
              + ". This build supports storage layout versions 29 and 30 only.");
    }
  }
}
