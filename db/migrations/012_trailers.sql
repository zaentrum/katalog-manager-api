-- katalog: trailer support, two parts in one migration.
--
-- Part 1: PlaybackAssets gains a `kind` column ('primary' default, with
-- 'trailer' / 'sample' / 'featurette' / 'behindthescenes' as the other
-- recognised values). NfsScanner attaches files matching common trailer
-- naming conventions (`trailer.<ext>`, `<name>-trailer.<ext>`, files
-- under a `<movie-dir>/trailers/` subdirectory) to the *parent* movie's
-- Item with kind='trailer' instead of creating a new Item.
--
-- Part 2: new ItemTrailerLinks table holds remote trailer URLs fetched
-- from TMDB's /movie/{id}/videos endpoint during enrichment. A future
-- crawler service (separate pod, yt-dlp + ffmpeg) picks rows where
-- downloadedAt IS NULL, fetches them, drops the file at localPath, and
-- stamps downloadedAt. The next NFS scan then picks the file up via
-- Part 1 and the loop closes.

BEGIN;

-- --------------------------------------------------------------- Part 1
ALTER TABLE com_nalet_katalog_playbackassets
  ADD COLUMN IF NOT EXISTS kind VARCHAR(20) DEFAULT 'primary';

-- Recreate the projection view so CAP runtime metadata sees the new column.
DROP VIEW IF EXISTS katalogservice_playbackassets CASCADE;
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
  PlaybackAssets_0.kind
FROM com_nalet_katalog_PlaybackAssets AS PlaybackAssets_0;

-- Cheap secondary index for the "give me all trailers for item X" query the
-- player will make for the Watch-Trailer button.
CREATE INDEX IF NOT EXISTS idx_playbackassets_kind
  ON com_nalet_katalog_playbackassets (item_id, kind)
  WHERE kind <> 'primary';

-- --------------------------------------------------------------- Part 2
CREATE TABLE IF NOT EXISTS com_nalet_katalog_ItemTrailerLinks (
  ID           VARCHAR(36) NOT NULL,
  createdAt    TIMESTAMP,
  createdBy    VARCHAR(255),
  modifiedAt   TIMESTAMP,
  modifiedBy   VARCHAR(255),
  item_ID      VARCHAR(36) NOT NULL,
  source       VARCHAR(20) NOT NULL,
  site         VARCHAR(40),
  externalId   VARCHAR(120),
  url          VARCHAR(2048) NOT NULL,
  title        VARCHAR(255),
  durationSec  INTEGER,
  publishedAt  TIMESTAMP,
  downloadedAt TIMESTAMP,
  localPath    VARCHAR(2048),
  PRIMARY KEY(ID)
);

CREATE INDEX IF NOT EXISTS idx_trailerlinks_item_id
  ON com_nalet_katalog_ItemTrailerLinks (item_ID);

-- Partial index for the crawler: "give me trailer links not yet downloaded".
CREATE INDEX IF NOT EXISTS idx_trailerlinks_pending_download
  ON com_nalet_katalog_ItemTrailerLinks (item_ID)
  WHERE downloadedAt IS NULL;

CREATE OR REPLACE VIEW KatalogService_ItemTrailerLinks AS
SELECT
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

-- Grants. cloud_katalog reads + writes both tables (the Spring app inserts
-- trailer-link rows during enrichment; the future crawler updates them).
GRANT SELECT, INSERT, UPDATE, DELETE ON com_nalet_katalog_ItemTrailerLinks TO cloud_katalog;
GRANT SELECT ON KatalogService_ItemTrailerLinks                            TO cloud_katalog;
GRANT SELECT ON KatalogService_PlaybackAssets                              TO cloud_katalog;

COMMIT;
