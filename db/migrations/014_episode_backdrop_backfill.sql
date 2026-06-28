-- katalog: backfill episode backdrop artwork from existing poster rows.
--
-- The TMDB episode endpoint only ships a single 16:9 still, which
-- earlier enrichment runs stored as kind='poster' only. chino-web's
-- EpisodesList renders the per-episode thumbnail from `backdropUrl`
-- (matching the 16:9 aspect), so those rows render as broken images.
--
-- The accompanying code change persists the still under BOTH kinds for
-- new enrichment runs; this migration retrofits the existing rows by
-- duplicating each episode's poster artwork into a backdrop row.

BEGIN;

INSERT INTO com_nalet_katalog_itemartworkdata
  (id, item_id, kind, contenttype, bytes, fetchedat)
SELECT
  gen_random_uuid()::text AS id,
  p.item_id,
  'backdrop'              AS kind,
  p.contenttype,
  p.bytes,
  p.fetchedat
FROM com_nalet_katalog_itemartworkdata p
JOIN com_nalet_katalog_items i ON i.id = p.item_id
WHERE p.kind = 'poster'
  AND i.type = 'episode'
  AND NOT EXISTS (
    SELECT 1 FROM com_nalet_katalog_itemartworkdata b
    WHERE b.item_id = p.item_id AND b.kind = 'backdrop'
  );

-- Mirror the metadata row (ItemArtwork is the URL pointer; ItemArtworkData
-- is the bytes blob). Some routes look up ItemArtwork first for the
-- URL — keeping both in sync prevents an unnecessary re-fetch.
INSERT INTO com_nalet_katalog_itemartwork (id, item_id, kind, url)
SELECT
  gen_random_uuid()::text AS id,
  a.item_id,
  'backdrop'              AS kind,
  a.url
FROM com_nalet_katalog_itemartwork a
JOIN com_nalet_katalog_items i ON i.id = a.item_id
WHERE a.kind = 'poster'
  AND i.type = 'episode'
  AND NOT EXISTS (
    SELECT 1 FROM com_nalet_katalog_itemartwork b
    WHERE b.item_id = a.item_id AND b.kind = 'backdrop'
  );

COMMIT;
