-- katalog: scaffold for the intro-skipper-style segment metadata.
--
-- One row per detected non-content segment (intro / credits / recap /
-- chapter / commercial / sponsor) inside a media item. Populated by the
-- Phase 2 analyzer service (Python + ffmpeg + faster-whisper, deployed to
-- the GPU node pool) via the POST /api/segments ingest endpoint exposed
-- by the katalog Spring app. This migration just creates the table, the
-- KatalogService view, and the grants — no seed data; the table stays
-- empty until the analyzer runs.

BEGIN;

CREATE TABLE IF NOT EXISTS com_nalet_katalog_MediaSegments (
  ID         VARCHAR(36) NOT NULL,
  createdAt  TIMESTAMP,
  createdBy  VARCHAR(255),
  modifiedAt TIMESTAMP,
  modifiedBy VARCHAR(255),
  item_ID    VARCHAR(36) NOT NULL,
  kind       VARCHAR(20) NOT NULL,
  startMs    BIGINT NOT NULL,
  endMs      BIGINT NOT NULL,
  source     VARCHAR(30) NOT NULL,
  confidence DECIMAL(3, 2),
  label      VARCHAR(120),
  PRIMARY KEY(ID)
);

-- Most queries are "give me all segments for item X", so index on item_ID.
CREATE INDEX IF NOT EXISTS idx_mediasegments_item_id
  ON com_nalet_katalog_MediaSegments (item_ID);

CREATE OR REPLACE VIEW KatalogService_MediaSegments AS
SELECT
  MediaSegments_0.ID,
  MediaSegments_0.createdAt,
  MediaSegments_0.createdBy,
  MediaSegments_0.modifiedAt,
  MediaSegments_0.modifiedBy,
  MediaSegments_0.item_ID,
  MediaSegments_0.kind,
  MediaSegments_0.startMs,
  MediaSegments_0.endMs,
  MediaSegments_0.source,
  MediaSegments_0.confidence,
  MediaSegments_0.label
FROM com_nalet_katalog_MediaSegments AS MediaSegments_0;

GRANT SELECT, INSERT, UPDATE, DELETE ON com_nalet_katalog_MediaSegments TO cloud_katalog;
GRANT SELECT, INSERT, UPDATE, DELETE ON KatalogService_MediaSegments    TO cloud_katalog;

COMMIT;
