-- Subtitle sidecar registry. Required for /api/subtitles/* endpoints and
-- the NfsScanner sidecar pass. Apply once against the katalog Postgres,
-- as the role that owns the schema. Postgres folds unquoted identifiers
-- to lowercase, so the table is actually `com_nalet_katalog_subtitleassets`.
CREATE TABLE IF NOT EXISTS com_nalet_katalog_SubtitleAssets (
  ID VARCHAR(36) NOT NULL,
  item_ID VARCHAR(36) NOT NULL,
  path VARCHAR(2048) NOT NULL,
  format VARCHAR(10),
  lang VARCHAR(10),
  label VARCHAR(120),
  isDefault BOOLEAN DEFAULT FALSE,
  PRIMARY KEY(ID)
);

CREATE INDEX IF NOT EXISTS idx_subtitleassets_item
  ON com_nalet_katalog_SubtitleAssets(item_ID);

-- Read access for the OData consumer role (the application role can already
-- read everything in the schema; this just keeps grants consistent with the
-- existing tables).
GRANT SELECT, INSERT, UPDATE, DELETE
  ON com_nalet_katalog_SubtitleAssets
  TO cloud_katalog;
