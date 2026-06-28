-- katalog: remove orphan items rooted in dotfiles (transcoder scratch like
-- '.tdarr-tmp-...mkv', macOS '._' resource forks, fuse hidden files). The
-- scanner now skips dotfiles entirely (see NfsScanner.processFile), so this
-- one-shot is enough; no recurrence expected.
--
-- The scanner used to ingest these, classify them as movies/episodes, hand
-- them to TMDB enrichment, and leave behind a not_found row that confused
-- the library view. After this migration the row count drops by one
-- corresponding to the '.tdarr-tmp-...' file under the Beast Games show.

BEGIN;

-- Snapshot the offending item IDs first so the two deletes can both reference
-- them — otherwise deleting playbackassets would leave the items unreachable
-- via the join we'd want to use afterwards.
WITH dotfile_items AS (
  SELECT DISTINCT i.id
  FROM com_nalet_katalog_items i
  JOIN com_nalet_katalog_playbackassets p ON p.item_id = i.id
  WHERE p.path ~ '/\.[^/]+$'
),
del_assets AS (
  DELETE FROM com_nalet_katalog_playbackassets
  WHERE item_id IN (SELECT id FROM dotfile_items)
  RETURNING 1
)
DELETE FROM com_nalet_katalog_items
WHERE id IN (SELECT id FROM dotfile_items)
   OR id IN (
     SELECT i2.id FROM com_nalet_katalog_items i2
     WHERE i2.title LIKE 'tdarr-tmp-%'
        OR (i2.title LIKE '.%' AND i2.title !~ '\s')
   );

COMMIT;
