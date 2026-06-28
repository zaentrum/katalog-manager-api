-- katalog: split the single `transcode` step into a transcode→package
-- chain so the GPU-bound NVENC encode and the CPU-bound shaka-package
-- runs in their own pods and own ProcessingSteps rows.
--
-- State machine, post-this-migration:
--
--    Migrate button clicked
--          │
--          ▼
--    transcode = pending  (claimed by katalog-transcoder)
--          │
--          ├── source video already HEVC? ──► transcode = not_applicable
--          │                                  AND package = pending
--          │
--          └── needs encoding? ─────────────► NVENC HEVC → prepared.mkv
--                                             transcode = done
--                                             AND package = pending
--          ▼
--    package = pending  (claimed by katalog-packager)
--          │
--          └── shaka-package the prepared (or skipped) source
--              package = done
--
-- Backfill rule: every row where `transcode` has reached the terminal
-- state 'done' under the OLD semantics (= shaka completed successfully)
-- gets a matching `package = done` row, because under the new semantics
-- that's what 'done transcode' meant.
--
-- Also flip transcode=done → transcode=not_applicable for items that
-- the OLD packager handled without re-encoding video. Until the new
-- transcoder runs we can't know the source codec for certain, so a safe
-- default is "n_a" for the historical rows — they reached an HLS
-- output without the new GPU path, which is exactly what
-- not_applicable means in the new state machine. The Validate
-- invariant ("packaged codec must be hev1.*/hvc1.*") is what catches
-- any actually-non-HEVC slips, not this column.
--
-- A re-run of the new pipeline on any of these items will simply
-- re-upsert the rows; the (item_id, step) unique constraint takes care
-- of duplicates.

BEGIN;

-- 1. Backfill `package = done` for every item that already has
--    transcode = done (= shaka previously completed). The package
--    rows we insert here mirror the audit data (started_at /
--    finished_at) of the OLD transcode row so the Processing tile
--    keeps showing accurate dates.
INSERT INTO com_nalet_katalog_itemprocessingsteps
  (id, createdat, modifiedat, item_id, step, status,
   startedat, finishedat, attempts, error, details)
SELECT
  gen_random_uuid()::varchar,
  ps.modifiedat,
  now(),
  ps.item_id,
  'package',
  'done',
  ps.startedat,
  ps.finishedat,
  ps.attempts,
  ps.error,
  COALESCE(ps.details, '') || ' [migration 021: backfilled from transcode=done]'
FROM com_nalet_katalog_itemprocessingsteps ps
WHERE ps.step = 'transcode' AND ps.status = 'done'
  AND NOT EXISTS (
    SELECT 1 FROM com_nalet_katalog_itemprocessingsteps p
    WHERE p.item_id = ps.item_id AND p.step = 'package'
  );

-- 2. Re-stamp the existing transcode=done rows to not_applicable so the
--    new state machine reads cleanly: "we never ran the GPU path on
--    this item, but the package step completed". Use COALESCE to keep
--    the original error/details fields readable.
UPDATE com_nalet_katalog_itemprocessingsteps
SET status     = 'not_applicable',
    modifiedat = now(),
    details    = COALESCE(details, '') || ' [migration 021: pre-split row, treat as n/a]'
WHERE step = 'transcode' AND status = 'done';

COMMIT;
