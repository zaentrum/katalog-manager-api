-- katalog: prepare the 182 not_found movies for re-enrichment.
--
-- Three classes of breakage diagnosed against the live DB:
--   A. 4 rows have empty titles because the scanner's old YEAR_PATTERN
--      stripped numeric-only film titles (1917, 2012, 2067, 1992) along
--      with the actual release year.
--   B. 167 rows have a release-group suffix (Proper / TELESYNC / SDTV /
--      DVD / Repack / Remastered ...) still in the title because the
--      previous cleanTitle() token list did not cover them.
--   C. 11 rows have a clean title but TMDB returned 0 hits anyway —
--      usually because the franchise/sequel number was extracted as
--      the release year (e.g. Blade Runner 2049 -> year 2049).
--
-- We can't fix (A) at scan time alone — the rows are already in the DB
-- with empty title. This migration re-derives title and year from the
-- standard library directory layout "/movies/<title> (<year>)/". For (B)
-- we strip the dirty suffix in-place using the same token vocabulary
-- the updated cleanTitle() now covers, so re-enrichment hits a clean
-- title even if TMDB happens to be down at retry time. For (C) we
-- just reset to pending and rely on the new year-less fallback in
-- TmdbClient.searchMovie.
--
-- Final step: reset enrichmentstatus = 'pending' for every not_found
-- movie/series so the next /api/enrich/pending sweep picks them up,
-- and re-sync sortTitle.

BEGIN;

-- (A) Re-derive title + year for empty-title rows from the parenthesized
-- year in the playback-asset path. Only touches movies whose primary asset
-- lives under "/movies/<title> (<year>)/".
UPDATE com_nalet_katalog_items i
SET
  title = trim(regexp_replace(
    (regexp_match(p.path, '/movies/([^/]+)/'))[1],
    '\s*\((?:19|20)\d{2}\)\s*$', ''
  )),
  year = ((regexp_match(p.path, '\(((?:19|20)\d{2})\)'))[1])::int
FROM com_nalet_katalog_playbackassets p
WHERE p.item_id = i.id
  AND p.isprimary = true
  AND i.type = 'movie'
  AND (i.title IS NULL OR i.title = '')
  AND p.path ~ '/movies/[^/]+/'
  AND p.path ~ '\((?:19|20)\d{2}\)';

-- (B) Strip release-group / format / quality tokens from existing titles.
-- Same vocabulary as cleanTitle() in EnrichmentService.java; expressed as
-- a chain of regexp_replace calls because PG regex doesn't have JS-style
-- alternation-of-anchored-tokens. Applied to both movies and series.
UPDATE com_nalet_katalog_items
SET title = btrim(regexp_replace(
              regexp_replace(
                regexp_replace(
                  regexp_replace(
                    regexp_replace(
                      regexp_replace(title,
                        '\m(Remux|Bluray|WEB-?DL|WEB-?Rip|HDTV|BDRip|BRRip)-?\d{3,4}p?\M', '', 'gi'),
                      '\m(DVDRip|DVDScr|TELESYNC)\M', '', 'gi'),
                    '\m(SDTV|DVD|Proper|Repack|Remastered|Internal|Limited)\M', '', 'gi'),
                  '\m\d{3,4}p\M', '', 'gi'),
                '\m(HEVC|x26[45]|h\.?26[45]|AAC|AC3|HDR(10\+?)?)\M', '', 'gi'),
              '\s+', ' ', 'g'))
WHERE type IN ('movie','series')
  AND title ~* '\m(Remux|Bluray|WEB-?DL|WEB-?Rip|HDTV|BDRip|BRRip|DVDRip|TELESYNC|SDTV|Proper|Repack|Remastered)\M';

-- (C) and the rest: reset every not_found movie/series back to pending so
-- the next enrichment sweep retries them with the new code paths
-- (extended cleanTitle vocabulary, year-less TMDB fallback).
UPDATE com_nalet_katalog_items
SET enrichmentstatus = 'pending'
WHERE type IN ('movie','series') AND enrichmentstatus = 'not_found';

-- Keep sortTitle in lockstep with the cleaned title.
UPDATE com_nalet_katalog_items
SET sorttitle = lower(title)
WHERE sorttitle IS NOT NULL AND sorttitle != lower(title);

COMMIT;
