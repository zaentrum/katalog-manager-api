-- katalog: seed processing-step rows for `track` items (music files).
--
-- Migration 015's backfill covered movie / episode / series / album but
-- not `track` (the children of albums). The catalog has ~59k tracks and
-- they were all showing 'pending' in the overall-status rollup with no
-- step rows underneath — misleading. Tracks get the same minimal step
-- set as albums (scan + tmdb); we don't run intro/credits/transcode
-- pipelines on music yet.
--
-- Idempotent via the existing unique (item_id, step) index — the ON
-- CONFLICT DO NOTHING clause makes re-running a no-op.

BEGIN;

WITH applicable AS (
  SELECT i.id, unnest(ARRAY['scan','tmdb']) AS step
  FROM com_nalet_katalog_items i
  WHERE i.type = 'track'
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
    -- The row exists, so the scanner ran.
    WHEN a.step = 'scan' THEN 'done'
    -- Mirror migration 015's tmdb mapping. Most tracks won't have a
    -- TMDB ID (music goes to MusicBrainz, not TMDB), so they stay
    -- 'pending' until a music-side enricher writes a step row that
    -- flips them to skipped or done.
    WHEN a.step = 'tmdb' THEN
      CASE i.enrichmentstatus
        WHEN 'complete'         THEN 'done'
        WHEN 'not_found'        THEN 'failed'
        WHEN 'failed_not_found' THEN 'failed'
        WHEN 'failed'           THEN 'failed'
        ELSE                         'pending'
      END
    ELSE 'pending'
  END,
  CASE
    WHEN a.step = 'tmdb' AND i.enrichmentstatus = 'complete' THEN i.enrichedat
    ELSE NULL
  END
FROM applicable a
JOIN com_nalet_katalog_items i ON i.id = a.id
ON CONFLICT (item_id, step) DO NOTHING;

COMMIT;
