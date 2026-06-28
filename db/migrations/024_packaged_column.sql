-- katalog: add isPackaged calculated column to the Movies / Series /
-- Episodes Fiori projections so the operator can spot which titles
-- have been packaged as CMAF/HLS (codec hev1.*/hvc1.*) vs which still
-- need a packager run.
--
-- schema-postgres.sql carries the up-to-date view bodies but is only
-- run on first deploy; everything ongoing has to come through here
-- (same pattern as migration 015's KatalogService_ItemProcessingSteps
-- refresh). CREATE OR REPLACE so re-running this is a no-op.
--
-- The Series isPackaged is "every episode child has a hev1/hvc1 asset"
-- with a guard for "exists at least one episode" so a newly-scanned
-- empty series doesn't show up as Packaged. The Movies / Episodes
-- variant is the simpler "exists hev1/hvc1 on this item".

BEGIN;

CREATE OR REPLACE VIEW KatalogService_Movies AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0.year,
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText,
  CASE WHEN EXISTS (
    SELECT 1 FROM com_nalet_katalog_PlaybackAssets pa
     WHERE pa.item_ID = Items_0.ID
       AND (pa.codec LIKE 'hev1%' OR pa.codec LIKE 'hvc1%')
  ) THEN TRUE ELSE FALSE END AS isPackaged
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'movie';

CREATE OR REPLACE VIEW KatalogService_Series AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0.year,
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText,
  CASE WHEN
        EXISTS (SELECT 1 FROM com_nalet_katalog_Items c
                 WHERE c.parent_ID = Items_0.ID AND c.type = 'episode')
    AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_Items c
                     WHERE c.parent_ID = Items_0.ID AND c.type = 'episode'
                       AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_PlaybackAssets pa
                                        WHERE pa.item_ID = c.ID
                                          AND (pa.codec LIKE 'hev1%' OR pa.codec LIKE 'hvc1%')))
  THEN TRUE ELSE FALSE END AS isPackaged
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'series';

CREATE OR REPLACE VIEW KatalogService_Episodes AS SELECT
  Items_0.ID,
  Items_0.createdAt,
  Items_0.createdBy,
  Items_0.modifiedAt,
  Items_0.modifiedBy,
  Items_0.type,
  Items_0.title,
  Items_0.sortTitle,
  Items_0.year,
  Items_0.description,
  Items_0.rating,
  Items_0.durationMs,
  Items_0.parent_ID,
  Items_0.seasonNumber,
  Items_0.episodeNumber,
  Items_0.tagline,
  '/katalog-api/api/artwork/' || Items_0.ID || '/poster'   AS posterUrl,
  '/katalog-api/api/artwork/' || Items_0.ID || '/backdrop' AS backdropUrl,
  Items_0.durationMs / 60000 AS runtimeMin,
  CAST(Items_0.year AS VARCHAR(255)) AS yearText,
  CASE WHEN EXISTS (SELECT 1 FROM com_nalet_katalog_MediaSegments s
                     WHERE s.item_ID = Items_0.ID AND s.kind = 'intro')
       THEN TRUE ELSE FALSE END AS hasIntro,
  CASE WHEN EXISTS (SELECT 1 FROM com_nalet_katalog_MediaSegments s
                     WHERE s.item_ID = Items_0.ID AND s.kind = 'credits')
       THEN TRUE ELSE FALSE END AS hasCredits,
  CASE WHEN EXISTS (SELECT 1 FROM com_nalet_katalog_MediaSegments s
                     WHERE s.item_ID = Items_0.ID AND s.kind = 'recap')
       THEN TRUE ELSE FALSE END AS hasRecap,
  CASE WHEN EXISTS (
    SELECT 1 FROM com_nalet_katalog_PlaybackAssets pa
     WHERE pa.item_ID = Items_0.ID
       AND (pa.codec LIKE 'hev1%' OR pa.codec LIKE 'hvc1%')
  ) THEN TRUE ELSE FALSE END AS isPackaged
FROM com_nalet_katalog_Items AS Items_0
WHERE Items_0.type = 'episode';

GRANT SELECT ON KatalogService_Movies   TO cloud_katalog;
GRANT SELECT ON KatalogService_Series   TO cloud_katalog;
GRANT SELECT ON KatalogService_Episodes TO cloud_katalog;

COMMIT;
