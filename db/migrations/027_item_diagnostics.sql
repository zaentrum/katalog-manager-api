-- katalog: per-item diagnostic snapshot — what the source side actually
-- looks like, captured once and stored so the operator doesn't need
-- to re-probe every time something looks off.
--
-- ffprobeData carries the full ffprobe -show_streams -show_format JSON
-- of the primary source file. folderListing carries a JSON array of
-- {name, size, mtime, role} for every file in the source's containing
-- directory (so external .sup / .srt / NFO files are visible even when
-- the catalog doesn't track them yet).
--
-- Column naming: CDS emits the camelCase entity field, Postgres folds
-- the unquoted identifier to single-word lowercase. Using snake_case
-- here would silently drift from what CAP's view reads.
--
-- All columns nullable except item_id — a row may exist with just the
-- metadata header before the probe completes.

BEGIN;

CREATE TABLE IF NOT EXISTS com_nalet_katalog_itemdiagnostics (
  id            VARCHAR(36) PRIMARY KEY,
  item_id       VARCHAR(36) NOT NULL UNIQUE,
  generatedat   TIMESTAMP,
  sourcepath    VARCHAR(2048),
  sourcesize    BIGINT,
  sourcemtime   TIMESTAMP,
  ffprobedata   TEXT,
  folderlisting TEXT,
  notes         VARCHAR(1024)
);

-- The view CAP serves as KatalogService_ItemDiagnostics. DROP + CREATE
-- pattern matches the rest of the views in this codebase (ownership
-- mismatch means CREATE OR REPLACE doesn't always work).
DROP VIEW IF EXISTS katalogservice_itemdiagnostics CASCADE;

CREATE VIEW katalogservice_itemdiagnostics AS
SELECT
  id,
  item_id,
  generatedat   AS generatedAt,
  sourcepath    AS sourcePath,
  sourcesize    AS sourceSize,
  sourcemtime   AS sourceMtime,
  ffprobedata   AS ffprobeData,
  folderlisting AS folderListing,
  notes
FROM com_nalet_katalog_itemdiagnostics;

GRANT SELECT, INSERT, UPDATE, DELETE ON com_nalet_katalog_itemdiagnostics TO cloud_katalog;
GRANT SELECT ON katalogservice_itemdiagnostics TO cloud_katalog;

COMMIT;
