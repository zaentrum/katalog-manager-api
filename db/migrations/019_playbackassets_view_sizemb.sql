-- katalog: recreate KatalogService_PlaybackAssets to include the
-- sizeMB calculated column added in commit 5fc5709.
--
-- The CAP CDS service projection now does:
--   entity PlaybackAssets as projection on db.PlaybackAssets {
--     *,
--     sizeBytes / 1048576 as sizeMB : Integer
--   };
-- which the OData runtime maps to a SELECT against the
-- `katalogservice_playbackassets` view. The view in production was
-- created by an earlier deploy without this column, and CAP-Java
-- doesn't auto-rebuild existing views on app startup — every
-- subsequent OData read of /assets failed with:
--   ERROR: column t1.sizemb does not exist
--
-- This migration is the same pattern as 017's view recreates:
-- DROP + CREATE (we can't CREATE OR REPLACE because the existing
-- view's owner is postgres, not cloud_katalog, and ALTER VIEW
-- requires owner permissions).

BEGIN;

DROP VIEW IF EXISTS katalogservice_playbackassets CASCADE;

CREATE VIEW katalogservice_playbackassets AS
SELECT
  id,
  item_id,
  path,
  codec,
  resolution,
  bitratekbps,
  sizebytes,
  -- Operator-friendly view of the byte count. The Files facet on
  -- every Object Page reads this column under the "Size (MB)"
  -- header — sizeBytes / 1048576 (1 MiB) keeps the math obvious
  -- and matches what tools like `du -h` show.
  sizebytes / 1048576 AS sizemb,
  hash,
  isprimary,
  kind
FROM com_nalet_katalog_playbackassets;

GRANT SELECT ON katalogservice_playbackassets TO cloud_katalog;

COMMIT;
