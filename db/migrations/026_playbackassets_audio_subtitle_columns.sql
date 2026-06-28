-- katalog: surface the audio + subtitle detail the packager already
-- captures (codec, language, channels, track counts, duration) so the
-- Movies / Episodes Files facet can stop showing only video metadata.
--
-- v2 of the package manifest already has every field — they just never
-- had a home in com_nalet_katalog_playbackassets. ItemActionsController's
-- ingestPackagingManifest writes them straight to these new columns; a
-- one-shot backfill (separate) walks each on-disk manifest.json and
-- replays the upsert for items packaged before this lands.
--
-- Column names match the CDS-generated CREATE TABLE shape: CAP emits
-- camelCase (`audioCodec`), Postgres folds the unquoted identifier to
-- single-word lowercase (`audiocodec`). Using snake_case here would
-- silently drift from what CAP's view reads.
--
-- All columns are nullable: the legacy NfsScanner only knows path/size,
-- so the primary asset row keeps NULL audio/subtitle columns until
-- something runs a full ffprobe over it (separate followup).

BEGIN;

ALTER TABLE com_nalet_katalog_playbackassets
  ADD COLUMN IF NOT EXISTS audiocodec         VARCHAR(40),
  ADD COLUMN IF NOT EXISTS audiolanguage      VARCHAR(10),
  ADD COLUMN IF NOT EXISTS audiochannels      INTEGER,
  ADD COLUMN IF NOT EXISTS audiobitratekbps   INTEGER,
  ADD COLUMN IF NOT EXISTS audiotrackcount    INTEGER,
  ADD COLUMN IF NOT EXISTS subtitletrackcount INTEGER,
  ADD COLUMN IF NOT EXISTS durationms         BIGINT;

-- DROP + CREATE (matches 019; CREATE OR REPLACE would fail on owner
-- mismatch). Re-projects every column the existing view had, plus the
-- seven new columns. sizeMB calc preserved verbatim.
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
  sizebytes / 1048576 AS sizemb,
  hash,
  isprimary,
  kind,
  audiocodec,
  audiolanguage,
  audiochannels,
  audiobitratekbps,
  audiotrackcount,
  subtitletrackcount,
  durationms
FROM com_nalet_katalog_playbackassets;

GRANT SELECT ON katalogservice_playbackassets TO cloud_katalog;

COMMIT;
