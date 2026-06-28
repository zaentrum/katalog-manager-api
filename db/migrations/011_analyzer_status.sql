-- katalog: add analyzer pass tracking to Items and recreate all dependent
-- KatalogService views with the new columns visible.
--
-- The analyzer service (Phase 2; Python + CUDA, deployed to the GPU node
-- pool) claims items via SELECT ... FOR UPDATE SKIP LOCKED, marks them
-- in_progress, uploads detected segments via PUT /api/segments, then
-- transitions to 'done'. Failure path: POST /api/analyze/items/{id}/fail
-- writes the error and flips status to 'failed'.

BEGIN;

ALTER TABLE com_nalet_katalog_items
  ADD COLUMN IF NOT EXISTS analyzerStatus    VARCHAR(20) DEFAULT 'pending',
  ADD COLUMN IF NOT EXISTS analyzerStartedAt TIMESTAMP,
  ADD COLUMN IF NOT EXISTS analyzerError     VARCHAR(500);

-- The KatalogService_* views each list every Items column explicitly so
-- adding columns means we have to drop + recreate them. CAP's runtime
-- metadata expects the new columns to appear; without this step every
-- /odata/v4/katalog/* request that touches one of these would 500 with
-- "column t0.analyzerstatus does not exist".
DROP VIEW IF EXISTS
  katalogservice_movies, katalogservice_series, katalogservice_albums,
  katalogservice_items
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
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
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
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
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
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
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
  Items_0.enrichmentStatus,
  Items_0.enrichedAt,
  Items_0.tagline,
  Items_0.analyzerStatus,
  Items_0.analyzerStartedAt,
  Items_0.analyzerError,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster' AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'album';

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

-- Cheap partial index for the work-queue claim: each claim is "give me up to
-- N items where analyzerStatus = 'pending'", and stuck-job recovery filters
-- on analyzerStartedAt < now() - interval. A partial index on the pending
-- subset keeps the scan tight even when the catalog grows.
CREATE INDEX IF NOT EXISTS idx_items_analyzer_pending
  ON com_nalet_katalog_items (id)
  WHERE analyzerStatus = 'pending';

CREATE INDEX IF NOT EXISTS idx_items_analyzer_inflight
  ON com_nalet_katalog_items (analyzerStartedAt)
  WHERE analyzerStatus = 'in_progress';

COMMIT;
