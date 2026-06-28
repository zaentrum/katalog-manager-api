-- katalog: re-sync sorttitle with the (already-cleaned) title column.
--
-- Background: rows enriched before commit 16e53bc kept the scanner's
-- filename-derived `sorttitle = title.toLowerCase()` even after migration 004
-- cleaned `title`. Result: ~1,800 rows with title="Bumblebee" but
-- sorttitle="bumblebee bluray-1080p".
--
-- Design intent (see NfsScanner + EnrichmentService) is that sorttitle is
-- always literally lower(title). This migration enforces that invariant
-- across the whole table, which is safe because every code path that writes
-- sorttitle already writes lower(title).

BEGIN;

UPDATE com_nalet_katalog_items
SET sorttitle = lower(title)
WHERE sorttitle IS NOT NULL
  AND sorttitle != lower(title);

COMMIT;
