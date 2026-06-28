-- katalog: per-item processing-step audit trail + computed overall-status view.
--
-- Replaces the catch-all `items.analyzerstatus` / `items.enrichmentstatus`
-- columns (which conflate every pipeline into one bit) with a row-per-step
-- table so Fiori can render a checklist of (scan, tmdb, tidb, chapter,
-- chromaprint, blackframe, silence, subtitle, transcode) per item, and
-- ops can spot exactly which step a stuck item is wedged on.
--
-- The migration is additive: this PR introduces the new shape and
-- back-fills it from existing state. The old columns stay in place so
-- the claim queue and current Fiori header keep working. A follow-up
-- migration will redirect the claim queue at the new table and drop
-- the legacy columns.

BEGIN;

CREATE TABLE IF NOT EXISTS com_nalet_katalog_itemprocessingsteps (
  id          VARCHAR(36)  PRIMARY KEY,
  createdat   TIMESTAMP,
  createdby   VARCHAR(255),
  modifiedat  TIMESTAMP,
  modifiedby  VARCHAR(255),
  item_id     VARCHAR(36)  NOT NULL,
  step        VARCHAR(20)  NOT NULL,
  -- pending | in_progress | done | failed | skipped | not_applicable
  status      VARCHAR(20)  NOT NULL DEFAULT 'pending',
  startedat   TIMESTAMP,
  finishedat  TIMESTAMP,
  attempts    INTEGER      NOT NULL DEFAULT 0,
  error       VARCHAR(500),
  details     TEXT
);

-- One row per (item, step); upserts go through this index. Without it
-- the analyzer could race itself and end up with two rows for the same
-- pair after a retry.
CREATE UNIQUE INDEX IF NOT EXISTS idx_processingsteps_item_step
  ON com_nalet_katalog_itemprocessingsteps (item_id, step);

-- The /api/processing-steps endpoint will filter by (step, status) when
-- listing what's pending; the partial index keeps the scan tight.
CREATE INDEX IF NOT EXISTS idx_processingsteps_pending
  ON com_nalet_katalog_itemprocessingsteps (step)
  WHERE status = 'pending';

CREATE INDEX IF NOT EXISTS idx_processingsteps_inflight
  ON com_nalet_katalog_itemprocessingsteps (startedat)
  WHERE status = 'in_progress';

GRANT SELECT, INSERT, UPDATE, DELETE
  ON com_nalet_katalog_itemprocessingsteps
  TO cloud_katalog;

-- Backfill: seed one row per (item, applicable_step). Status is derived
-- from the data we already have so the Fiori checklist starts populated
-- on first deploy instead of blank.
--
-- Applicable-step sets per item type:
--   * movie    — scan, tmdb, tidb, chapter, blackframe, silence, subtitle, transcode
--   * episode  — scan, tmdb, tidb, chapter, chromaprint, blackframe, silence, subtitle, transcode
--   * series   — scan, tmdb            (no per-file pipelines on the parent)
--   * album    — scan, tmdb            (no analyzer for music yet)
WITH applicable AS (
  SELECT i.id, unnest(ARRAY[
    'scan','tmdb','tidb','chapter','blackframe','silence','subtitle','transcode'
  ]) AS step
  FROM com_nalet_katalog_items i
  WHERE i.type = 'movie'
  UNION ALL
  SELECT i.id, unnest(ARRAY[
    'scan','tmdb','tidb','chapter','chromaprint','blackframe','silence','subtitle','transcode'
  ]) AS step
  FROM com_nalet_katalog_items i
  WHERE i.type = 'episode'
  UNION ALL
  SELECT i.id, unnest(ARRAY['scan','tmdb']) AS step
  FROM com_nalet_katalog_items i
  WHERE i.type IN ('series','album')
)
INSERT INTO com_nalet_katalog_itemprocessingsteps (
  id, createdat, item_id, step, status, finishedat
)
SELECT
  gen_random_uuid()::varchar,
  NOW(),
  a.id,
  a.step,
  CASE
    -- scan: the row exists in items, so the scanner must have produced
    -- it. Mark done across the board.
    WHEN a.step = 'scan' THEN 'done'

    -- tmdb: derive from items.enrichmentstatus (legacy column).
    --   'complete'      → done
    --   'not_found' /'failed_*' → failed (lets ops see them in the checklist;
    --                            the existing enrichment service still owns
    --                            the retry logic).
    --   anything else   → pending
    WHEN a.step = 'tmdb' THEN
      CASE i.enrichmentstatus
        WHEN 'complete'         THEN 'done'
        WHEN 'not_found'        THEN 'failed'
        WHEN 'failed_not_found' THEN 'failed'
        WHEN 'failed'           THEN 'failed'
        ELSE                         'pending'
      END

    -- Analyzer per-file detectors + tidb: done if we already have at
    -- least one MediaSegment row with that source for the item; otherwise
    -- pending (the analyzer will pick it up on the next claim).
    WHEN a.step IN ('chapter','chromaprint','blackframe','silence','subtitle','tidb')
         AND EXISTS (
           SELECT 1 FROM com_nalet_katalog_mediasegments s
           WHERE s.item_id = i.id AND s.source = a.step
         )
      THEN 'done'

    -- transcode: no writer wired yet, leave pending.
    ELSE 'pending'
  END AS status,
  -- finishedat for backfilled 'done' rows: best-effort, points at
  -- enrichedAt for tmdb, NULL otherwise (we don't track per-detector
  -- finishedAt yet).
  CASE
    WHEN a.step = 'tmdb' AND i.enrichmentstatus = 'complete' THEN i.enrichedat
    ELSE NULL
  END AS finishedat
FROM applicable a
JOIN com_nalet_katalog_items i ON i.id = a.id
ON CONFLICT (item_id, step) DO NOTHING;

-- Derived overall-status view. Reads cheap on every Items render
-- (Fiori header status badge); the per-item GROUP BY is on a single
-- indexed FK column so cost stays low even at 50k items.
--
-- Status precedence (worst-first):
--   failed       — any step failed and nothing's pending/in-flight
--   processing   — at least one step in_progress
--   queued       — at least one step pending, nothing failed/in-flight
--   complete     — every applicable step is done (or skipped/N-A)
--   partial      — mix of done + failed (we still ran some things)
CREATE OR REPLACE VIEW com_nalet_katalog_itemoverallstatus AS
SELECT
  i.id AS item_id,
  CASE
    WHEN COUNT(s.id) FILTER (WHERE s.status NOT IN ('skipped','not_applicable')) = 0
      THEN 'pending'
    WHEN COUNT(*) FILTER (WHERE s.status = 'failed') > 0
         AND COUNT(*) FILTER (WHERE s.status IN ('pending','in_progress')) = 0
         AND COUNT(*) FILTER (WHERE s.status = 'done') > 0
      THEN 'partial_failure'
    WHEN COUNT(*) FILTER (WHERE s.status = 'failed') > 0
         AND COUNT(*) FILTER (WHERE s.status IN ('pending','in_progress')) = 0
      THEN 'failed'
    WHEN COUNT(*) FILTER (WHERE s.status = 'in_progress') > 0
      THEN 'processing'
    WHEN COUNT(*) FILTER (WHERE s.status = 'pending') > 0
      THEN 'queued'
    WHEN COUNT(*) FILTER (WHERE s.status = 'done') > 0
      THEN 'complete'
    ELSE 'not_applicable'
  END AS overallstatus,
  COUNT(*) FILTER (WHERE s.status = 'done')           AS donecount,
  COUNT(*) FILTER (WHERE s.status = 'pending')        AS pendingcount,
  COUNT(*) FILTER (WHERE s.status = 'failed')         AS failedcount,
  COUNT(*) FILTER (WHERE s.status = 'in_progress')    AS inprogresscount,
  COUNT(*) FILTER (WHERE s.status = 'not_applicable') AS notapplicablecount,
  COUNT(s.id)                                         AS totalsteps,
  MAX(s.finishedat)                                   AS laststepfinishedat
FROM com_nalet_katalog_items i
LEFT JOIN com_nalet_katalog_itemprocessingsteps s ON s.item_id = i.id
GROUP BY i.id;

GRANT SELECT ON com_nalet_katalog_itemoverallstatus TO cloud_katalog;

-- CAP exposes service projections as views named
-- `katalogservice_<entity>`. Migrations 010/011 created them by hand for
-- MediaSegments and the Items family; mirror that pattern here so the
-- runtime doesn't 500 with "relation does not exist" when Fiori first
-- touches the new entities.
CREATE OR REPLACE VIEW KatalogService_ItemProcessingSteps AS
SELECT
  s.ID,
  s.createdAt,
  s.createdBy,
  s.modifiedAt,
  s.modifiedBy,
  s.item_ID,
  s.step,
  s.status,
  s.startedAt,
  s.finishedAt,
  s.attempts,
  s.error,
  s.details,
  -- statusCriticality matches the calculated column in the CDS
  -- projection — keeps the LineItem badge colours correct without
  -- the service layer needing to compute it per row.
  CASE s.status
    WHEN 'failed'      THEN 1
    WHEN 'in_progress' THEN 2
    WHEN 'pending'     THEN 2
    WHEN 'done'        THEN 3
    ELSE 0
  END AS statusCriticality
FROM com_nalet_katalog_itemprocessingsteps AS s;

CREATE OR REPLACE VIEW KatalogService_ItemOverallStatus AS
SELECT * FROM com_nalet_katalog_itemoverallstatus;

GRANT SELECT, INSERT, UPDATE, DELETE ON KatalogService_ItemProcessingSteps TO cloud_katalog;
GRANT SELECT                          ON KatalogService_ItemOverallStatus  TO cloud_katalog;

COMMIT;
