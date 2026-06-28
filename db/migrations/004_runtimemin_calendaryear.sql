-- katalog: add runtimeMin calculated column to katalogservice_* views.
BEGIN;

DROP VIEW IF EXISTS
  katalogservice_movies, katalogservice_series, katalogservice_albums,
  katalogservice_items, katalogservice_itemexternalids,
  katalogservice_itemartwork, katalogservice_itemartworkdata,
  katalogservice_playbackassets, katalogservice_subtitleassets,
  katalogservice_itemgenres, katalogservice_genres,
  katalogservice_itempeople, katalogservice_people,
  katalogservice_itemtags, katalogservice_scanjobs
CASCADE;

CREATE VIEW KatalogService_Items AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0.year,
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin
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
  PlaybackAssets_0.isPrimary
FROM com_nalet_katalog_PlaybackAssets AS PlaybackAssets_0;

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

CREATE VIEW KatalogService_SubtitleAssets AS SELECT
  SubtitleAssets_0.ID,
  SubtitleAssets_0.item_ID,
  SubtitleAssets_0.path,
  SubtitleAssets_0.format,
  SubtitleAssets_0.lang,
  SubtitleAssets_0.label,
  SubtitleAssets_0.isDefault
FROM com_nalet_katalog_SubtitleAssets AS SubtitleAssets_0;

CREATE VIEW KatalogService_Movies AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0.year,
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin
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
  Items_0.year,
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'series';

CREATE VIEW KatalogService_Albums AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0.year,
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'album';


DO $$
DECLARE r record;
BEGIN
  FOR r IN
    SELECT viewname FROM pg_views WHERE schemaname='public' AND viewname LIKE 'katalogservice_%'
  LOOP
    EXECUTE format('GRANT SELECT ON %I TO cloud_katalog', r.viewname);
  END LOOP;
END$$;

-- One-shot title cleanup for not_found items: strip the format suffixes the
-- filename heuristic left behind so the UI shows something readable instead
-- of "Foo Bar Bluray-1080p".
UPDATE com_nalet_katalog_items
SET title = btrim(regexp_replace(title,
  '\s*(Bluray|Remux|WEBDL|WEBRip|BRRip|DVDRip|HDTV|SDTV)(-?(\s|))?(1080p|2160p|720p|480p|Proper|HDR|x264|x265|HEVC|H\.264|H\.265|AAC|AC3)?\s*$',
  '', 'gi'))
WHERE type IN ('movie','series')
  AND title ~ '(Bluray|Remux|WEBDL|WEBRip|BRRip|DVDRip|HDTV|SDTV|-1080p|-2160p|-720p)';

COMMIT;
