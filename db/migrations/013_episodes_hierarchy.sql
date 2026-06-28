-- katalog: episodes-on-series view.
--
-- Adds seasonNumber + episodeNumber to Items (parsed from the
-- `SxxEyy` token NfsScanner already recognises), and creates a new
-- KatalogService_Episodes view that exposes hasIntro / hasCredits /
-- hasRecap booleans computed from MediaSegments. The Series object
-- page picks this up via a new "Episodes" facet showing each episode
-- of the show with badges for the segments the analyzer detected.

BEGIN;

-- ----------------------------------------------------------------- columns
ALTER TABLE com_nalet_katalog_items
  ADD COLUMN IF NOT EXISTS seasonNumber  INTEGER,
  ADD COLUMN IF NOT EXISTS episodeNumber INTEGER;

-- Backfill from the primary playback asset's filename. The canonical
-- library layout has "<show> - S01E02 - <title>.mkv" in the basename;
-- the regex captures both numbers in one pass.
UPDATE com_nalet_katalog_items i
SET seasonNumber  = (substring(p.path, 'S(\d{1,2})E\d{1,3}'))::int,
    episodeNumber = (substring(p.path, 'S\d{1,2}E(\d{1,3})'))::int
FROM com_nalet_katalog_playbackassets p
WHERE p.item_id = i.id
  AND p.isprimary = true
  AND i.type = 'episode'
  AND p.path ~ 'S\d{1,2}E\d{1,3}'
  AND i.seasonNumber IS NULL;

-- ----------------------------------------------------------------- indexes
CREATE INDEX IF NOT EXISTS idx_items_parent_id
  ON com_nalet_katalog_items (parent_id)
  WHERE parent_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_items_episode_coords
  ON com_nalet_katalog_items (parent_id, seasonNumber, episodeNumber)
  WHERE type = 'episode';

-- ----------------------------------------------------------------- views
-- ALTER on Items requires every CAP projection view that lists Items
-- columns to be dropped + recreated so CAP runtime metadata can see the
-- new columns. The new Episodes view also has to be created here.
DROP VIEW IF EXISTS
  katalogservice_movies, katalogservice_series, katalogservice_albums,
  katalogservice_items, katalogservice_episodes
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
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText
FROM com_nalet_katalog_Items AS Items_0;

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
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText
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
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText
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
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'album';

CREATE VIEW KatalogService_Episodes AS SELECT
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
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText,
  CASE WHEN EXISTS (SELECT 1 FROM com_nalet_katalog_MediaSegments s
                    WHERE s.item_ID = Items_0.ID AND s.kind = 'intro')   THEN TRUE ELSE FALSE END AS hasIntro,
  CASE WHEN EXISTS (SELECT 1 FROM com_nalet_katalog_MediaSegments s
                    WHERE s.item_ID = Items_0.ID AND s.kind = 'credits') THEN TRUE ELSE FALSE END AS hasCredits,
  CASE WHEN EXISTS (SELECT 1 FROM com_nalet_katalog_MediaSegments s
                    WHERE s.item_ID = Items_0.ID AND s.kind = 'recap')   THEN TRUE ELSE FALSE END AS hasRecap
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'episode';

-- Re-grant after recreate.
DO $$
DECLARE r record;
BEGIN
  FOR r IN
    SELECT viewname FROM pg_views WHERE schemaname='public' AND viewname LIKE 'katalogservice_%'
  LOOP
    EXECUTE format('GRANT SELECT ON %I TO cloud_katalog', r.viewname);
  END LOOP;
END$$;

COMMIT;
