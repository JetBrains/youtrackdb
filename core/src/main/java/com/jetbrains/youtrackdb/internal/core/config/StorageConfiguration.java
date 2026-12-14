package com.jetbrains.youtrackdb.internal.core.config;

import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import javax.annotation.Nullable;

public interface StorageConfiguration {

  String DEFAULT_CHARSET = "UTF-8";
  String DEFAULT_DATE_FORMAT = "yyyy-MM-dd";
  String DEFAULT_DATETIME_FORMAT = "yyyy-MM-dd HH:mm:ss";
  // Layouts 29, 30 and 31 use the three-level free-space map.
  // By default, this build creates layout 29. It opens layouts 29, 30 and 31.
  // Layouts 30 and 31 are for tests only.
  // This build accepts backups of layouts 29, 30 and 31.
  // A restore creates a database with the layout of the backup.
  // A name-id map file is a list of file names with their numeric identifiers.
  // Unlike layout 30, a database with layout 31 keeps no name-id map file.
  // A page file holds pages for a collection, an index, or the database configuration.
  // When layout 31 creates an empty collection or index, it waits until the first write to create
  // each page file.
  // A full restore starts each page file at zero length.
  // An incremental restore reuses a file if it exists.
  // If the file does not exist, the restore creates it, even if the entry has no pages.
  // Older layouts require export and import. Admission never converts an image.
  int CURRENT_VERSION = 29;
  int CURRENT_BINARY_FORMAT_VERSION = 14;

  SimpleDateFormat getDateTimeFormatInstance();

  SimpleDateFormat getDateFormatInstance();

  String getCharset();

  Locale getLocaleInstance();

  String getSchemaRecordId();

  int getMinimumCollections();

  String getIndexMgrRecordId();

  @Nullable TimeZone getTimeZone();

  String getDateFormat();

  String getDateTimeFormat();

  ContextConfiguration getContextConfiguration();

  String getLocaleCountry();

  String getLocaleLanguage();

  List<StorageEntryConfiguration> getProperties();

  String getCollectionSelection();

  String getConflictStrategy();

  boolean isValidationEnabled();

  @Nullable IndexEngineData getIndexEngine(String name, int defaultIndexId, AtomicOperation atomicOperation);

  String getRecordSerializer();

  int getRecordSerializerVersion();

  @SuppressWarnings("unused")
  int getBinaryFormatVersion(AtomicOperation atomicOperation);

  @SuppressWarnings("unused")
  int getVersion(AtomicOperation atomicOperation);

  @Nullable String getName();

  String getProperty(String graphConsistencyMode);

  @Nullable String getDirectory();

  List<StorageCollectionConfiguration> getCollections();

  String getCreatedAtVersion();

  Set<String> indexEngines(AtomicOperation atomicOperation);

  @SuppressWarnings("unused")
  int getPageSize(AtomicOperation atomicOperation);

  @SuppressWarnings("unused")
  int getFreeListBoundary(AtomicOperation atomicOperation);

  @SuppressWarnings("unused")
  int getMaxKeySize(AtomicOperation atomicOperation);

  void setUuid(AtomicOperation atomicOperation, final String uuid);

  String getUuid();
}
