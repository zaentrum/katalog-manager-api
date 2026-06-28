-- katalog: align MediaSegments with TIDB's 4-kind vocabulary by
-- relocating file-header chapter markers to a sibling ItemChapters
-- entity. After this migration `mediasegments.kind` only carries
-- TIDB-equivalent values (intro, recap, credits, preview); the
-- structural chapter markers that ffprobe extracts from MKV / MP4
-- files live in their own table where they belong.
--
-- Why split: TIDB (api.theintrodb.org) is the canonical upstream
-- source for skippable segments and only knows about intro / recap /
-- credits / preview. Mixing those with file-internal chapter atoms in
-- the same kind column conflates two different concepts (one is
-- "what to skip", the other is "what's in this file"), broke the UI
-- legend (`recap` and `chapter` shared a colour), and would also
-- silently lose TIDB `preview` rows because the Java whitelist
-- rejected them.
--
-- The legacy `sponsor` / `commercial` kinds are not in the TIDB
-- vocabulary either; they were added speculatively for a SponsorBlock-
-- style feature that never shipped, and the table has zero rows of
-- either today. They're dropped along with the chapter migration.
--
-- ORDER MATTERS:
--   1. Create the new com_nalet_katalog_itemchapters table.
--   2. Copy every kind='chapter' row across (label → title), preserving
--      timestamps, item ownership and CDS-managed columns.
--   3. Delete the relocated rows + any stray sponsor / commercial rows
--      from mediasegments.
--   4. Create the KatalogService_ItemChapters projection view so the
--      CAP entity exposed in katalog-service.cds has a backing relation
--      from day one.
--   5. Grant SELECT / INSERT / UPDATE / DELETE on both new objects to
--      cloud_katalog so the analyzer's chapter POST endpoint can write.

BEGIN;

-- 1. New table. Same shape as MediaSegments minus kind/source/confidence/
--    label, plus chapter-specific `title` (from the file's chapter atom)
--    and `ordinal` (the chapter index inside the source file).
CREATE TABLE IF NOT EXISTS com_nalet_katalog_itemchapters (
  id          VARCHAR(36)  PRIMARY KEY,
  createdat   TIMESTAMP,
  createdby   VARCHAR(255),
  modifiedat  TIMESTAMP,
  modifiedby  VARCHAR(255),
  item_id     VARCHAR(36)  NOT NULL,
  startms     BIGINT       NOT NULL,
  endms       BIGINT       NOT NULL,
  title       VARCHAR(120),
  ordinal     INTEGER
);

CREATE INDEX IF NOT EXISTS idx_itemchapters_item_id
  ON com_nalet_katalog_itemchapters (item_id);

-- 2. Move existing chapter rows over. ordinal is derived from row order
--    within each item (mediasegments has no ordinal of its own, but
--    startms gives a total ordering — chapters are non-overlapping).
INSERT INTO com_nalet_katalog_itemchapters
  (id, createdat, createdby, modifiedat, modifiedby,
   item_id, startms, endms, title, ordinal)
SELECT
  ms.id,
  ms.createdat, ms.createdby, ms.modifiedat, ms.modifiedby,
  ms.item_id, ms.startms, ms.endms,
  ms.label,
  row_number() OVER (PARTITION BY ms.item_id ORDER BY ms.startms)::int AS ordinal
FROM com_nalet_katalog_mediasegments ms
WHERE ms.kind = 'chapter';

-- 3. Drop the moved rows + any unused legacy kinds.
DELETE FROM com_nalet_katalog_mediasegments
WHERE kind IN ('chapter', 'sponsor', 'commercial');

-- 4. KatalogService projection view. CDS' service projection
--    `KatalogService.ItemChapters` reads from this view; without it,
--    CAP would 500 with "relation does not exist" on the first OData
--    request that touches the entity.
CREATE OR REPLACE VIEW KatalogService_ItemChapters AS
SELECT
  c.id,
  c.createdat,
  c.createdby,
  c.modifiedat,
  c.modifiedby,
  c.item_id,
  c.startms,
  c.endms,
  c.title,
  c.ordinal
FROM com_nalet_katalog_itemchapters AS c;

-- 5. Grants. Read + write on the underlying table for the analyzer's
--    PUT /api/chapters endpoint; read-only on the view is enough for
--    Fiori (CAP write paths go through the table).
GRANT SELECT, INSERT, UPDATE, DELETE ON com_nalet_katalog_itemchapters TO cloud_katalog;
GRANT SELECT ON KatalogService_ItemChapters TO cloud_katalog;

COMMIT;
