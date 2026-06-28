-- katalog: drop the legacy single-column status indicators on Items.
--
-- Migration 015 introduced com_nalet_katalog_itemprocessingsteps + the
-- com_nalet_katalog_itemoverallstatus rollup view; every per-pipeline
-- status now lives there. The original catch-all columns
--   - enrichmentStatus / enrichedAt   (set by EnrichmentService)
--   - analyzerStatus / analyzerStartedAt / analyzerError (set by the
--     analyzer worker via the legacy SegmentsController and
--     AnalyzerController paths)
-- become dead schema once this migration runs.
--
-- ORDER MATTERS:
--   1. Drop the four KatalogService_* views that project those columns
--      (with their dependent KatalogService_Episodes) — CASCADE so the
--      drop succeeds in one shot.
--   2. Drop the partial indexes built on analyzerStatus.
--   3. ALTER TABLE … DROP COLUMN for each of the five columns.
--   4. Recreate the views without the dropped columns.
--   5. Re-grant SELECT.
--
-- The analyzer + enrichment services have been updated in the same
-- commit to read/write via the new processing-step table, so by the
-- time this migration applies, nothing in the codebase still touches
-- the legacy columns.

BEGIN;

-- 1. Drop the views that project the soon-to-be-dropped columns.
DROP VIEW IF EXISTS
  katalogservice_movies, katalogservice_series, katalogservice_albums,
  katalogservice_items,  katalogservice_episodes
CASCADE;

-- 2. Drop the analyzer-status partial indexes (added in migration 011).
DROP INDEX IF EXISTS idx_items_analyzer_pending;
DROP INDEX IF EXISTS idx_items_analyzer_inflight;

-- 3. Drop the columns themselves. IF EXISTS for idempotency on re-runs.
ALTER TABLE com_nalet_katalog_items
  DROP COLUMN IF EXISTS enrichmentstatus,
  DROP COLUMN IF EXISTS enrichedat,
  DROP COLUMN IF EXISTS analyzerstatus,
  DROP COLUMN IF EXISTS analyzerstartedat,
  DROP COLUMN IF EXISTS analyzererror;

-- 4. Recreate the views. Same column set as migration 013 minus the
--    dropped five. CAP's auto-generated KatalogService projection
--    expects these by name; without them every /odata/v4/katalog/Items
--    request would 500 with "relation does not exist".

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
  Items_0.tagline,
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
  Items_0.tagline,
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
  Items_0.tagline,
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
  Items_0.tagline,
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
  Items_0.tagline,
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

-- 5. Re-grant SELECT on the recreated views so the runtime can read them.
DO $$
DECLARE r record;
BEGIN
  FOR r IN
    SELECT viewname FROM pg_views
    WHERE schemaname='public'
      AND viewname IN ('katalogservice_items','katalogservice_movies',
                       'katalogservice_series','katalogservice_albums',
                       'katalogservice_episodes')
  LOOP
    EXECUTE format('GRANT SELECT ON %I TO cloud_katalog', r.viewname);
  END LOOP;
END$$;

COMMIT;
