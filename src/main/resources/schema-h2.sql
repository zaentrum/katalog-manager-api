
DROP VIEW IF EXISTS KatalogService_DownloadJobs;
DROP VIEW IF EXISTS KatalogService_Albums;
DROP VIEW IF EXISTS KatalogService_Episodes;
DROP VIEW IF EXISTS KatalogService_Series;
DROP VIEW IF EXISTS KatalogService_Movies;
DROP VIEW IF EXISTS KatalogService_Settings;
DROP VIEW IF EXISTS KatalogService_EnrichmentStatusCodes;
DROP VIEW IF EXISTS KatalogService_ItemChapters;
DROP VIEW IF EXISTS KatalogService_ScanJobs;
DROP VIEW IF EXISTS KatalogService_ItemTags;
DROP VIEW IF EXISTS KatalogService_People;
DROP VIEW IF EXISTS KatalogService_ItemPeople;
DROP VIEW IF EXISTS KatalogService_Genres;
DROP VIEW IF EXISTS KatalogService_ItemGenres;
DROP VIEW IF EXISTS KatalogService_ItemOverallStatus;
DROP VIEW IF EXISTS KatalogService_ItemProcessingSteps;
DROP VIEW IF EXISTS KatalogService_ItemDiagnostics;
DROP VIEW IF EXISTS KatalogService_ItemTrailerLinks;
DROP VIEW IF EXISTS KatalogService_MediaSegments;
DROP VIEW IF EXISTS KatalogService_SubtitleAssets;
DROP VIEW IF EXISTS KatalogService_PlaybackAssets;
DROP VIEW IF EXISTS KatalogService_ItemArtworkData;
DROP VIEW IF EXISTS KatalogService_ItemArtwork;
DROP VIEW IF EXISTS KatalogService_ItemExternalIds;
DROP VIEW IF EXISTS KatalogService_Items;
DROP TABLE IF EXISTS cds_outbox_Messages;
DROP TABLE IF EXISTS com_nalet_katalog_EnrichmentJobs;
DROP TABLE IF EXISTS com_nalet_katalog_DownloadJobs;
DROP TABLE IF EXISTS com_nalet_katalog_Settings;
DROP TABLE IF EXISTS com_nalet_katalog_EnrichmentStatusCodes;
DROP TABLE IF EXISTS com_nalet_katalog_ItemChapters;
DROP TABLE IF EXISTS com_nalet_katalog_ScanJobs;
DROP TABLE IF EXISTS com_nalet_katalog_ItemTags;
DROP TABLE IF EXISTS com_nalet_katalog_People;
DROP TABLE IF EXISTS com_nalet_katalog_ItemPeople;
DROP TABLE IF EXISTS com_nalet_katalog_Genres;
DROP TABLE IF EXISTS com_nalet_katalog_ItemGenres;
DROP TABLE IF EXISTS com_nalet_katalog_ItemProcessingSteps;
DROP TABLE IF EXISTS com_nalet_katalog_ItemDiagnostics;
DROP TABLE IF EXISTS com_nalet_katalog_ItemTrailerLinks;
DROP TABLE IF EXISTS com_nalet_katalog_MediaSegments;
DROP TABLE IF EXISTS com_nalet_katalog_SubtitleAssets;
DROP TABLE IF EXISTS com_nalet_katalog_PlaybackAssets;
DROP TABLE IF EXISTS com_nalet_katalog_ItemArtworkData;
DROP TABLE IF EXISTS com_nalet_katalog_ItemArtwork;
DROP TABLE IF EXISTS com_nalet_katalog_ItemExternalIds;
DROP TABLE IF EXISTS com_nalet_katalog_Items;

CREATE TABLE com_nalet_katalog_Items (
  ID NVARCHAR(36) NOT NULL,
  createdAt TIMESTAMP(7),
  createdBy NVARCHAR(255),
  modifiedAt TIMESTAMP(7),
  modifiedBy NVARCHAR(255),
  type NVARCHAR(20) NOT NULL,
  title NVARCHAR(255) NOT NULL,
  sortTitle NVARCHAR(255),
  "YEAR" INTEGER,
  description NCLOB,
  rating DECIMAL(3, 1),
  durationMs BIGINT,
  parent_ID NVARCHAR(36),
  seasonNumber INTEGER,
  episodeNumber INTEGER,
  tagline NVARCHAR(500),
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemExternalIds (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  source NVARCHAR(30) NOT NULL,
  externalId NVARCHAR(120) NOT NULL,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemArtwork (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  kind NVARCHAR(20) NOT NULL,
  url NVARCHAR(2048) NOT NULL,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemArtworkData (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  kind NVARCHAR(20) NOT NULL,
  contentType NVARCHAR(80) NOT NULL,
  bytes BINARY LARGE OBJECT,
  fetchedAt TIMESTAMP(7),
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_PlaybackAssets (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  path NVARCHAR(2048) NOT NULL,
  codec NVARCHAR(40),
  resolution NVARCHAR(40),
  bitrateKbps INTEGER,
  sizeBytes BIGINT,
  hash NVARCHAR(160),
  isPrimary BOOLEAN DEFAULT FALSE,
  kind NVARCHAR(20) DEFAULT 'primary',
  audioCodec NVARCHAR(40),
  audioLanguage NVARCHAR(10),
  audioChannels INTEGER,
  audioBitrateKbps INTEGER,
  audioTrackCount INTEGER,
  subtitleTrackCount INTEGER,
  durationMs BIGINT,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_SubtitleAssets (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  path NVARCHAR(2048) NOT NULL,
  format NVARCHAR(10),
  lang NVARCHAR(10),
  label NVARCHAR(120),
  isDefault BOOLEAN DEFAULT FALSE,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_MediaSegments (
  ID NVARCHAR(36) NOT NULL,
  createdAt TIMESTAMP(7),
  createdBy NVARCHAR(255),
  modifiedAt TIMESTAMP(7),
  modifiedBy NVARCHAR(255),
  item_ID NVARCHAR(36) NOT NULL,
  kind NVARCHAR(20) NOT NULL,
  startMs BIGINT NOT NULL,
  endMs BIGINT NOT NULL,
  source NVARCHAR(30) NOT NULL,
  confidence DECIMAL(3, 2),
  label NVARCHAR(120),
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemTrailerLinks (
  ID NVARCHAR(36) NOT NULL,
  createdAt TIMESTAMP(7),
  createdBy NVARCHAR(255),
  modifiedAt TIMESTAMP(7),
  modifiedBy NVARCHAR(255),
  item_ID NVARCHAR(36) NOT NULL,
  source NVARCHAR(20) NOT NULL,
  site NVARCHAR(40),
  externalId NVARCHAR(120),
  url NVARCHAR(2048) NOT NULL,
  title NVARCHAR(255),
  durationSec INTEGER,
  publishedAt TIMESTAMP(7),
  downloadedAt TIMESTAMP(7),
  localPath NVARCHAR(2048),
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemDiagnostics (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  generatedAt TIMESTAMP(7),
  sourcePath NVARCHAR(2048),
  sourceSize BIGINT,
  sourceMtime TIMESTAMP(7),
  ffprobeData NCLOB,
  folderListing NCLOB,
  notes NVARCHAR(1024),
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemProcessingSteps (
  ID NVARCHAR(36) NOT NULL,
  createdAt TIMESTAMP(7),
  createdBy NVARCHAR(255),
  modifiedAt TIMESTAMP(7),
  modifiedBy NVARCHAR(255),
  item_ID NVARCHAR(36) NOT NULL,
  step NVARCHAR(20) NOT NULL,
  status NVARCHAR(20) NOT NULL DEFAULT 'pending',
  startedAt TIMESTAMP(7),
  finishedAt TIMESTAMP(7),
  attempts INTEGER DEFAULT 0,
  error NVARCHAR(500),
  details NCLOB,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemGenres (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  genre_ID NVARCHAR(36) NOT NULL,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_Genres (
  ID NVARCHAR(36) NOT NULL,
  name NVARCHAR(80) NOT NULL,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemPeople (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  person_ID NVARCHAR(36) NOT NULL,
  role NVARCHAR(40) NOT NULL,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_People (
  ID NVARCHAR(36) NOT NULL,
  name NVARCHAR(255) NOT NULL,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemTags (
  ID NVARCHAR(36) NOT NULL,
  item_ID NVARCHAR(36) NOT NULL,
  tag NVARCHAR(120) NOT NULL,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ScanJobs (
  ID NVARCHAR(36) NOT NULL,
  source NVARCHAR(20) NOT NULL,
  status NVARCHAR(20) NOT NULL DEFAULT 'queued',
  startedAt TIMESTAMP(7),
  finishedAt TIMESTAMP(7),
  errorMessage NCLOB,
  filesSeen INTEGER DEFAULT 0,
  itemsInserted INTEGER DEFAULT 0,
  itemsUpdated INTEGER DEFAULT 0,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_ItemChapters (
  ID NVARCHAR(36) NOT NULL,
  createdAt TIMESTAMP(7),
  createdBy NVARCHAR(255),
  modifiedAt TIMESTAMP(7),
  modifiedBy NVARCHAR(255),
  item_ID NVARCHAR(36) NOT NULL,
  startMs BIGINT NOT NULL,
  endMs BIGINT NOT NULL,
  title NVARCHAR(120),
  ordinal INTEGER,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_EnrichmentStatusCodes (
  code NVARCHAR(20) NOT NULL,
  name NVARCHAR(40),
  PRIMARY KEY(code)
);

CREATE TABLE com_nalet_katalog_Settings (
  ID NVARCHAR(36) NOT NULL,
  createdAt TIMESTAMP(7),
  createdBy NVARCHAR(255),
  modifiedAt TIMESTAMP(7),
  modifiedBy NVARCHAR(255),
  "KEY" NVARCHAR(120) NOT NULL,
  valueText NVARCHAR(2000) NOT NULL DEFAULT '',
  valueType NVARCHAR(20) NOT NULL DEFAULT 'string',
  description NCLOB,
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_DownloadJobs (
  ID NVARCHAR(36) NOT NULL,
  createdAt TIMESTAMP(7),
  createdBy NVARCHAR(255),
  modifiedAt TIMESTAMP(7),
  modifiedBy NVARCHAR(255),
  adapter NVARCHAR(40) NOT NULL,
  clientJobId NVARCHAR(255) NOT NULL,
  title NVARCHAR(500),
  wantedItemId NVARCHAR(80),
  state NVARCHAR(20) NOT NULL DEFAULT 'queued',
  progressPct DECIMAL(5, 2) DEFAULT 0,
  downloadedBytes BIGINT DEFAULT 0,
  sizeBytes BIGINT,
  speedBps BIGINT,
  etaSec INTEGER,
  files NCLOB,
  errorMessage NCLOB,
  startedAt TIMESTAMP(7),
  completedAt TIMESTAMP(7),
  lastEventAt TIMESTAMP(7),
  PRIMARY KEY(ID)
);

CREATE TABLE com_nalet_katalog_EnrichmentJobs (
  ID NVARCHAR(36) NOT NULL,
  status NVARCHAR(20) NOT NULL DEFAULT 'queued',
  startedAt TIMESTAMP(7),
  finishedAt TIMESTAMP(7),
  errorMessage NCLOB,
  itemsConsidered INTEGER DEFAULT 0,
  itemsEnriched INTEGER DEFAULT 0,
  itemsFailed INTEGER DEFAULT 0,
  PRIMARY KEY(ID)
);

CREATE TABLE cds_outbox_Messages (
  ID NVARCHAR(36) NOT NULL,
  timestamp TIMESTAMP(7),
  target NVARCHAR(255),
  msg NCLOB,
  attempts INTEGER DEFAULT 0,
  "PARTITION" INTEGER DEFAULT 0,
  lastError NCLOB,
  lastAttemptTimestamp TIMESTAMP(7),
  status NVARCHAR(23),
  task NVARCHAR(255),
  appid NVARCHAR(255),
  PRIMARY KEY(ID)
);

CREATE VIEW KatalogService_Items AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0."YEAR",
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0."YEAR" AS NVARCHAR(255)) AS yearText
FROM com_nalet_katalog_Items AS Items_0;

CREATE VIEW KatalogService_ItemExternalIds AS SELECT
  ItemExternalIds_0.ID,
  ItemExternalIds_0.item_ID,
  ItemExternalIds_0.source,
  ItemExternalIds_0.externalId
FROM com_nalet_katalog_ItemExternalIds AS ItemExternalIds_0;

CREATE VIEW KatalogService_ItemArtwork AS SELECT
  ItemArtwork_0.ID,
  ItemArtwork_0.item_ID,
  ItemArtwork_0.kind,
  ItemArtwork_0.url
FROM com_nalet_katalog_ItemArtwork AS ItemArtwork_0;

CREATE VIEW KatalogService_ItemArtworkData AS SELECT
  ItemArtworkData_0.ID,
  ItemArtworkData_0.item_ID,
  ItemArtworkData_0.kind,
  ItemArtworkData_0.contentType,
  ItemArtworkData_0.bytes,
  ItemArtworkData_0.fetchedAt
FROM com_nalet_katalog_ItemArtworkData AS ItemArtworkData_0;

CREATE VIEW KatalogService_PlaybackAssets AS SELECT
  PlaybackAssets_0.ID,
  PlaybackAssets_0.item_ID,
  PlaybackAssets_0.path,
  PlaybackAssets_0.codec,
  PlaybackAssets_0.resolution,
  PlaybackAssets_0.bitrateKbps,
  PlaybackAssets_0.sizeBytes,
  PlaybackAssets_0.hash,
  PlaybackAssets_0.isPrimary,
  PlaybackAssets_0.kind,
  PlaybackAssets_0.audioCodec,
  PlaybackAssets_0.audioLanguage,
  PlaybackAssets_0.audioChannels,
  PlaybackAssets_0.audioBitrateKbps,
  PlaybackAssets_0.audioTrackCount,
  PlaybackAssets_0.subtitleTrackCount,
  PlaybackAssets_0.durationMs,
  PlaybackAssets_0.sizeBytes / 1048576 AS sizeMB
FROM com_nalet_katalog_PlaybackAssets AS PlaybackAssets_0;

CREATE VIEW KatalogService_SubtitleAssets AS SELECT
  SubtitleAssets_0.ID,
  SubtitleAssets_0.item_ID,
  SubtitleAssets_0.path,
  SubtitleAssets_0.format,
  SubtitleAssets_0.lang,
  SubtitleAssets_0.label,
  SubtitleAssets_0.isDefault
FROM com_nalet_katalog_SubtitleAssets AS SubtitleAssets_0;

CREATE VIEW KatalogService_MediaSegments AS SELECT
  MediaSegments_0.ID,
  MediaSegments_0.createdAt,
  MediaSegments_0.createdBy,
  MediaSegments_0.modifiedAt,
  MediaSegments_0.modifiedBy,
  MediaSegments_0.item_ID,
  MediaSegments_0.kind,
  MediaSegments_0.startMs,
  MediaSegments_0.endMs,
  MediaSegments_0.source,
  MediaSegments_0.confidence,
  MediaSegments_0.label
FROM com_nalet_katalog_MediaSegments AS MediaSegments_0;

CREATE VIEW KatalogService_ItemTrailerLinks AS SELECT
  ItemTrailerLinks_0.ID,
  ItemTrailerLinks_0.createdAt,
  ItemTrailerLinks_0.createdBy,
  ItemTrailerLinks_0.modifiedAt,
  ItemTrailerLinks_0.modifiedBy,
  ItemTrailerLinks_0.item_ID,
  ItemTrailerLinks_0.source,
  ItemTrailerLinks_0.site,
  ItemTrailerLinks_0.externalId,
  ItemTrailerLinks_0.url,
  ItemTrailerLinks_0.title,
  ItemTrailerLinks_0.durationSec,
  ItemTrailerLinks_0.publishedAt,
  ItemTrailerLinks_0.downloadedAt,
  ItemTrailerLinks_0.localPath
FROM com_nalet_katalog_ItemTrailerLinks AS ItemTrailerLinks_0;

CREATE VIEW KatalogService_ItemDiagnostics AS SELECT
  ItemDiagnostics_0.ID,
  ItemDiagnostics_0.item_ID,
  ItemDiagnostics_0.generatedAt,
  ItemDiagnostics_0.sourcePath,
  ItemDiagnostics_0.sourceSize,
  ItemDiagnostics_0.sourceMtime,
  ItemDiagnostics_0.ffprobeData,
  ItemDiagnostics_0.folderListing,
  ItemDiagnostics_0.notes
FROM com_nalet_katalog_ItemDiagnostics AS ItemDiagnostics_0;

CREATE VIEW KatalogService_ItemProcessingSteps AS SELECT
  ItemProcessingSteps_0.ID,
  ItemProcessingSteps_0.createdAt,
  ItemProcessingSteps_0.createdBy,
  ItemProcessingSteps_0.modifiedAt,
  ItemProcessingSteps_0.modifiedBy,
  ItemProcessingSteps_0.item_ID,
  ItemProcessingSteps_0.step,
  ItemProcessingSteps_0.status,
  ItemProcessingSteps_0.startedAt,
  ItemProcessingSteps_0.finishedAt,
  ItemProcessingSteps_0.attempts,
  ItemProcessingSteps_0.error,
  ItemProcessingSteps_0.details,
  CASE ItemProcessingSteps_0.status WHEN 'failed' THEN 1 WHEN 'in_progress' THEN 2 WHEN 'pending' THEN 2 WHEN 'done' THEN 3 ELSE 0 END AS statusCriticality
FROM com_nalet_katalog_ItemProcessingSteps AS ItemProcessingSteps_0;

CREATE VIEW KatalogService_ItemOverallStatus AS SELECT
  ItemOverallStatus_0.item_ID,
  ItemOverallStatus_0.overallStatus,
  ItemOverallStatus_0.doneCount,
  ItemOverallStatus_0.pendingCount,
  ItemOverallStatus_0.failedCount,
  ItemOverallStatus_0.inProgressCount,
  ItemOverallStatus_0.notApplicableCount,
  ItemOverallStatus_0.totalSteps,
  ItemOverallStatus_0.lastStepFinishedAt
FROM com_nalet_katalog_ItemOverallStatus AS ItemOverallStatus_0;

CREATE VIEW KatalogService_ItemGenres AS SELECT
  ItemGenres_0.ID,
  ItemGenres_0.item_ID,
  ItemGenres_0.genre_ID
FROM com_nalet_katalog_ItemGenres AS ItemGenres_0;

CREATE VIEW KatalogService_Genres AS SELECT
  Genres_0.ID,
  Genres_0.name
FROM com_nalet_katalog_Genres AS Genres_0;

CREATE VIEW KatalogService_ItemPeople AS SELECT
  ItemPeople_0.ID,
  ItemPeople_0.item_ID,
  ItemPeople_0.person_ID,
  ItemPeople_0.role
FROM com_nalet_katalog_ItemPeople AS ItemPeople_0;

CREATE VIEW KatalogService_People AS SELECT
  People_0.ID,
  People_0.name
FROM com_nalet_katalog_People AS People_0;

CREATE VIEW KatalogService_ItemTags AS SELECT
  ItemTags_0.ID,
  ItemTags_0.item_ID,
  ItemTags_0.tag
FROM com_nalet_katalog_ItemTags AS ItemTags_0;

CREATE VIEW KatalogService_ScanJobs AS SELECT
  ScanJobs_0.ID,
  ScanJobs_0.source,
  ScanJobs_0.status,
  ScanJobs_0.startedAt,
  ScanJobs_0.finishedAt,
  ScanJobs_0.errorMessage,
  ScanJobs_0.filesSeen,
  ScanJobs_0.itemsInserted,
  ScanJobs_0.itemsUpdated
FROM com_nalet_katalog_ScanJobs AS ScanJobs_0;

CREATE VIEW KatalogService_ItemChapters AS SELECT
  ItemChapters_0.ID,
  ItemChapters_0.createdAt,
  ItemChapters_0.createdBy,
  ItemChapters_0.modifiedAt,
  ItemChapters_0.modifiedBy,
  ItemChapters_0.item_ID,
  ItemChapters_0.startMs,
  ItemChapters_0.endMs,
  ItemChapters_0.title,
  ItemChapters_0.ordinal
FROM com_nalet_katalog_ItemChapters AS ItemChapters_0;

CREATE VIEW KatalogService_EnrichmentStatusCodes AS SELECT
  EnrichmentStatusCodes_0.code,
  EnrichmentStatusCodes_0.name
FROM com_nalet_katalog_EnrichmentStatusCodes AS EnrichmentStatusCodes_0;

CREATE VIEW KatalogService_Settings AS SELECT
  Settings_0.ID,
  Settings_0.createdAt,
  Settings_0.createdBy,
  Settings_0.modifiedAt,
  Settings_0.modifiedBy,
  Settings_0."KEY",
  Settings_0.valueText,
  Settings_0.valueType,
  Settings_0.description
FROM com_nalet_katalog_Settings AS Settings_0;

CREATE VIEW KatalogService_Movies AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0."YEAR",
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0."YEAR" AS NVARCHAR(255)) AS yearText,
  CASE WHEN EXISTS (SELECT
      1 AS dummy
    FROM com_nalet_katalog_PlaybackAssets AS _assets_exists_1
    WHERE _assets_exists_1.item_ID = Items_0.ID AND (_assets_exists_1.codec LIKE 'hev1%' OR _assets_exists_1.codec LIKE 'hvc1%')) THEN TRUE ELSE FALSE END AS isPackaged
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'movie';

CREATE VIEW KatalogService_Series AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0."YEAR",
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0."YEAR" AS NVARCHAR(255)) AS yearText,
  CASE WHEN EXISTS (SELECT
      1 AS dummy
    FROM com_nalet_katalog_Items AS _children_exists_1
    WHERE _children_exists_1.parent_ID = Items_0.ID AND _children_exists_1.type = 'episode') AND NOT EXISTS (SELECT
      1 AS dummy
    FROM com_nalet_katalog_Items AS _children_exists_2
    WHERE _children_exists_2.parent_ID = Items_0.ID AND (_children_exists_2.type = 'episode' AND NOT EXISTS (SELECT
        1 AS dummy
      FROM com_nalet_katalog_PlaybackAssets AS _assets_exists_3
      WHERE _assets_exists_3.item_ID = _children_exists_2.ID AND (_assets_exists_3.codec LIKE 'hev1%' OR _assets_exists_3.codec LIKE 'hvc1%')))) THEN TRUE ELSE FALSE END AS isPackaged
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'series';

CREATE VIEW KatalogService_Episodes AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0."YEAR",
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0."YEAR" AS NVARCHAR(255)) AS yearText,
  CASE WHEN EXISTS (SELECT
      1 AS dummy
    FROM com_nalet_katalog_MediaSegments AS _segments_exists_1
    WHERE _segments_exists_1.item_ID = Items_0.ID AND _segments_exists_1.kind = 'intro') THEN TRUE ELSE FALSE END AS hasIntro,
  CASE WHEN EXISTS (SELECT
      1 AS dummy
    FROM com_nalet_katalog_MediaSegments AS _segments_exists_2
    WHERE _segments_exists_2.item_ID = Items_0.ID AND _segments_exists_2.kind = 'credits') THEN TRUE ELSE FALSE END AS hasCredits,
  CASE WHEN EXISTS (SELECT
      1 AS dummy
    FROM com_nalet_katalog_MediaSegments AS _segments_exists_3
    WHERE _segments_exists_3.item_ID = Items_0.ID AND _segments_exists_3.kind = 'recap') THEN TRUE ELSE FALSE END AS hasRecap,
  CASE WHEN EXISTS (SELECT
      1 AS dummy
    FROM com_nalet_katalog_PlaybackAssets AS _assets_exists_4
    WHERE _assets_exists_4.item_ID = Items_0.ID AND (_assets_exists_4.codec LIKE 'hev1%' OR _assets_exists_4.codec LIKE 'hvc1%')) THEN TRUE ELSE FALSE END AS isPackaged
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'episode';

CREATE VIEW KatalogService_Albums AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0."YEAR",
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0."YEAR" AS NVARCHAR(255)) AS yearText
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'album';

CREATE VIEW KatalogService_DownloadJobs AS SELECT
  DownloadJobs_0.ID,
  DownloadJobs_0.createdAt,
  DownloadJobs_0.createdBy,
  DownloadJobs_0.modifiedAt,
  DownloadJobs_0.modifiedBy,
  DownloadJobs_0.adapter,
  DownloadJobs_0.clientJobId,
  DownloadJobs_0.title,
  DownloadJobs_0.wantedItemId,
  DownloadJobs_0.state,
  DownloadJobs_0.progressPct,
  DownloadJobs_0.downloadedBytes,
  DownloadJobs_0.sizeBytes,
  DownloadJobs_0.speedBps,
  DownloadJobs_0.etaSec,
  DownloadJobs_0.files,
  DownloadJobs_0.errorMessage,
  DownloadJobs_0.startedAt,
  DownloadJobs_0.completedAt,
  DownloadJobs_0.lastEventAt,
  CASE DownloadJobs_0.state WHEN 'failed' THEN 1 WHEN 'downloading' THEN 2 WHEN 'queued' THEN 2 WHEN 'completed' THEN 3 ELSE 0 END AS stateCriticality
FROM com_nalet_katalog_DownloadJobs AS DownloadJobs_0;
