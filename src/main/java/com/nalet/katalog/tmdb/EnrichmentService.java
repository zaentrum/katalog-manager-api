package com.nalet.katalog.tmdb;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.nalet.katalog.web.ProcessingStepService;

/**
 * Per-item metadata enrichment via TMDB. Follows the usual movie-provider +
 * image-provider shape, simplified for one media type (movies) in MVP.
 * Series + albums come later.
 *
 * Flow per item:
 *  1. If item already has a `tmdb` external_id, fetch by id; else search by
 *     (title, year).
 *  2. Pull full movie details + top-billed credits.
 *  3. Update Items.description, rating, durationMs, tagline.
 *  4. Upsert genres + Items↔genres rows.
 *  5. Upsert people (cast + directors) + Items↔people rows.
 *  6. Fetch poster + backdrop bytes via the TMDB CDN and persist into
 *     com_nalet_katalog_itemartworkdata.
 *  7. Mark Items.enrichmentStatus = 'done' (or 'not_found' / 'failed').
 */
@Service
public class EnrichmentService {

  private static final Logger log = LoggerFactory.getLogger(EnrichmentService.class);

  private final TmdbClient tmdb;
  private final com.nalet.katalog.chaptersdb.ChaptersDbClient chaptersDb;
  private final JdbcTemplate jdbc;
  private final ProcessingStepService steps;

  public EnrichmentService(TmdbClient tmdb,
                            com.nalet.katalog.chaptersdb.ChaptersDbClient chaptersDb,
                            JdbcTemplate jdbc,
                            ProcessingStepService steps) {
    this.tmdb = tmdb;
    this.chaptersDb = chaptersDb;
    this.jdbc = jdbc;
    this.steps = steps;
  }

  /** Enrich a single item identified by its id. Idempotent. */
  public Result enrichOne(String itemId) {
    Map<String, Object> row;
    try {
      row = jdbc.queryForMap(
          "SELECT id, type, title, year FROM com_nalet_katalog_items WHERE id = ?", itemId);
    } catch (Exception e) {
      return Result.failed(itemId, "item not found: " + e.getMessage());
    }
    return enrichRow(row);
  }

  /**
   * Enrich up to `limit` pending items still in 'pending' status.
   *
   * @param limit max items to process
   * @param type  optional filter ('movie', 'series'). Null/blank = both.
   */
  public BulkResult enrichPending(int limit, String type) {
    if (limit <= 0 || limit > 1000) limit = 50;
    String typeFilter;
    Object[] args;
    if (type == null || type.isBlank()) {
      typeFilter = "type IN ('movie','series')";
      args = new Object[] { limit };
    } else {
      typeFilter = "type = ?";
      args = new Object[] { type, limit };
    }
    // Pull the queue from the new processing-step audit: anything whose
    // `tmdb` step is still pending (or has no row at all yet — fresh
    // scan that hasn't been seeded).
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT i.id, i.type, i.title, i.year FROM com_nalet_katalog_items i " +
        "WHERE " + typeFilter + " AND (" +
        "  EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s " +
        "          WHERE s.item_id = i.id AND s.step = 'tmdb' AND s.status = 'pending')" +
        "  OR NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s " +
        "                 WHERE s.item_id = i.id AND s.step = 'tmdb')" +
        ") ORDER BY i.createdat ASC LIMIT ?", args);

    BulkResult r = new BulkResult();
    r.itemsConsidered = rows.size();
    for (Map<String, Object> row : rows) {
      Result one = enrichRow(row);
      if (one.status == Status.DONE)       r.itemsEnriched++;
      else if (one.status == Status.FAILED) r.itemsFailed++;
    }
    return r;
  }

  // Back-compat overload used by older callers / curl helpers.
  public BulkResult enrichPending(int limit) {
    return enrichPending(limit, null);
  }

  private Result enrichRow(Map<String, Object> row) {
    String id    = String.valueOf(row.get("id"));
    String type  = String.valueOf(row.get("type"));
    String title = String.valueOf(row.get("title"));
    Integer year = row.get("year") == null ? null : ((Number) row.get("year")).intValue();

    // The NFS scanner extracts the year from standard library filenames,
    // but library entries scanned before that pass landed (or with a less
    // common layout — e.g. `Bodies (2023)/Season 1/...`) carry the year
    // embedded in the title and nothing in the year column. Pull it out
    // here so TMDB search gets both signals.
    if (year == null && title != null) {
      java.util.regex.Matcher m =
          java.util.regex.Pattern.compile("\\((19\\d{2}|20\\d{2})\\)").matcher(title);
      if (m.find()) {
        try { year = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
      }
    }

    if (!tmdb.isEnabled()) {
      return Result.skip(id, "TMDB API key not configured");
    }
    if ("movie".equals(type))  return enrichMovie(id, title, year);
    if ("series".equals(type)) return enrichSeries(id, title, year);
    return Result.skip(id, "type '" + type + "' not implemented yet");
  }

  private Result enrichMovie(String id, String title, Integer year) {
    String searchTitle = cleanTitle(title);
    markStatus(id, "in_progress", null);
    try {
      Long tmdbId = existingTmdbId(id).orElseGet(() -> tmdb.searchMovie(searchTitle, year).orElse(null));
      if (tmdbId == null) {
        markStatus(id, "not_found", null);
        return Result.notFound(id);
      }
      upsertExternalId(id, "tmdb", String.valueOf(tmdbId));

      TmdbClient.TmdbMovie m = tmdb.getMovie(tmdbId).orElse(null);
      if (m == null) {
        markStatus(id, "failed", "movie detail fetch returned nothing");
        return Result.failed(id, "movie detail fetch returned nothing");
      }
      applyMovie(id, m);

      tmdb.getCredits(tmdbId).ifPresent(c -> applyCredits(id, c));

      // Trailer URLs (YouTube / Vimeo) — stored for the future crawler
      // service to download into the movie's directory as a kind='trailer'
      // PlaybackAsset. Idempotent per item.
      applyTrailerLinks(id, tmdb.getMovieVideos(tmdbId));

      // Community-curated chapter markers from chaptersdb.com. Movie
      // chapters here often have meaningful names ("Opening Credits",
      // "End Credits", scene titles) that our chapter-name classifier
      // can map to intro / credits / chapter kinds. Disabled by
      // default; opt-in via CHAPTERSDB_ENABLED.
      applyChaptersDb(id, m.title, year, m.runtime > 0 ? m.runtime * 60_000L : null);

      // Poster + backdrop
      String posterUrl   = tmdb.imageUrl(m.posterPath,   "w780");
      String backdropUrl = tmdb.imageUrl(m.backdropPath, "w1280");
      if (posterUrl != null)   persistArtwork(id, "poster",   posterUrl);
      if (backdropUrl != null) persistArtwork(id, "backdrop", backdropUrl);

      markStatus(id, "done", null);
      return Result.done(id);
    } catch (RuntimeException e) {
      String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      markStatus(id, "failed", msg);
      log.warn("movie enrichment failed for {} '{}' ({}): {}", id, title, year, msg);
      return Result.failed(id, msg);
    }
  }

  private Result enrichSeries(String id, String title, Integer year) {
    String searchTitle = cleanTitle(title);
    markStatus(id, "in_progress", null);
    try {
      Long tmdbId = existingTmdbId(id).orElseGet(() -> tmdb.searchTv(searchTitle, year).orElse(null));
      if (tmdbId == null) {
        markStatus(id, "not_found", null);
        return Result.notFound(id);
      }
      upsertExternalId(id, "tmdb", String.valueOf(tmdbId));

      TmdbClient.TmdbTv t = tmdb.getTv(tmdbId).orElse(null);
      if (t == null) {
        markStatus(id, "failed", "tv detail fetch returned nothing");
        return Result.failed(id, "tv detail fetch returned nothing");
      }
      applyTv(id, t);

      tmdb.getTvCredits(tmdbId).ifPresent(c -> applyCredits(id, c));

      applyTrailerLinks(id, tmdb.getTvVideos(tmdbId));

      String posterUrl   = tmdb.imageUrl(t.posterPath,   "w780");
      String backdropUrl = tmdb.imageUrl(t.backdropPath, "w1280");
      if (posterUrl != null)   persistArtwork(id, "poster",   posterUrl);
      if (backdropUrl != null) persistArtwork(id, "backdrop", backdropUrl);

      // Walk this series' episodes and replace their filename-derived
      // titles with the canonical TMDB episode name (+ overview, runtime,
      // still). Best-effort: a missing TMDB episode (specials, S0,
      // numbering mismatches) leaves the row's filename title intact.
      int upserts = enrichEpisodesOf(id, tmdbId);
      log.info("series enrichment {} '{}' tmdbId={} episodes_enriched={}", id, title, tmdbId, upserts);

      markStatus(id, "done", null);
      return Result.done(id);
    } catch (RuntimeException e) {
      String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      markStatus(id, "failed", msg);
      log.warn("series enrichment failed for {} '{}' ({}): {}", id, title, year, msg);
      return Result.failed(id, msg);
    }
  }

  /**
   * Iterate every child episode of {@code seriesId} that has a
   * (seasonNumber, episodeNumber) and request the matching TMDB
   * episode endpoint. Updates title / description / durationMs +
   * stamps the episode item's own externalIds so a later re-run is
   * a no-op. Caches the per-episode still as the episode poster.
   *
   * Returns the number of episodes successfully enriched.
   */
  private int enrichEpisodesOf(String seriesId, long tmdbTvId) {
    List<Map<String, Object>> episodes = jdbc.queryForList(
        "SELECT id, seasonnumber, episodenumber FROM com_nalet_katalog_items " +
        "WHERE parent_id = ? AND type = 'episode' " +
        "  AND seasonnumber IS NOT NULL AND episodenumber IS NOT NULL",
        seriesId);
    int ok = 0;
    for (Map<String, Object> row : episodes) {
      String epId  = String.valueOf(row.get("id"));
      Integer sNum = (Integer) row.get("seasonnumber");
      Integer eNum = (Integer) row.get("episodenumber");
      if (sNum == null || eNum == null) continue;
      try {
        TmdbClient.TmdbEpisode ep = tmdb.getTvEpisode(tmdbTvId, sNum, eNum).orElse(null);
        if (ep == null || ep.name == null || ep.name.isBlank()) continue;
        applyEpisode(epId, ep);
        ok++;
      } catch (RuntimeException e) {
        log.debug("episode enrichment skipped {} S{}E{}: {}", epId, sNum, eNum, e.getMessage());
      }
    }
    return ok;
  }

  /**
   * Persist a TMDB episode payload onto an episode item. Same COALESCE
   * pattern as applyMovie / applyTv so we don't blank pre-existing
   * fields when TMDB returns nulls.
   */
  private void applyEpisode(String itemId, TmdbClient.TmdbEpisode ep) {
    Integer year = ep.airDate == null ? null : parseYear(ep.airDate);
    Long durationMs = ep.runtime > 0 ? (long) ep.runtime * 60_000L : null;
    Double rating = ep.voteAverage > 0 ? ep.voteAverage : null;
    String canonicalTitle = (ep.name != null && !ep.name.isBlank()) ? ep.name : null;
    jdbc.update(
        "UPDATE com_nalet_katalog_items SET " +
        "  title = COALESCE(?, title), " +
        "  sorttitle = COALESCE(?, sorttitle), " +
        "  description = COALESCE(?, description), " +
        "  rating = COALESCE(?, rating), " +
        "  durationms = COALESCE(?, durationms), " +
        "  year = COALESCE(?, year), " +
        "  modifiedat = now() " +
        "WHERE id = ?",
        canonicalTitle,
        canonicalTitle == null ? null : canonicalTitle.toLowerCase(),
        ep.overview, rating, durationMs, year, itemId);
    // Episode-side completion writes the tmdb step row through the
    // same audit path that the rest of the codebase uses.
    steps.upsert(itemId, "tmdb", "done", null, null);

    if (ep.id > 0) {
      upsertExternalId(itemId, "tmdb-episode", String.valueOf(ep.id));
    }
    // Episode still is the only artwork TMDB ships per episode and it's
    // a 16:9 image (not a 2:3 poster). Persist it under BOTH `poster`
    // and `backdrop` kinds so the admin Fiori cell (which pulls
    // posterUrl) and chino-web's EpisodesList thumbnail (which pulls
    // backdropUrl, expecting 16:9) both resolve.
    if (ep.stillPath != null && !ep.stillPath.isBlank()) {
      String still = tmdb.imageUrl(ep.stillPath, "w500");
      if (still != null) {
        persistArtwork(itemId, "poster",   still);
        persistArtwork(itemId, "backdrop", still);
      }
    }
  }

  // ---------------------------------------------------------------------------
  // helpers
  // ---------------------------------------------------------------------------
  private java.util.Optional<Long> existingTmdbId(String itemId) {
    return jdbc.query(
        "SELECT externalid FROM com_nalet_katalog_itemexternalids WHERE item_id = ? AND source = 'tmdb'",
        rs -> rs.next() ? java.util.Optional.of(Long.parseLong(rs.getString(1))) : java.util.Optional.<Long>empty(),
        itemId);
  }

  private void upsertExternalId(String itemId, String source, String externalId) {
    Integer exists = jdbc.queryForObject(
        "SELECT count(*) FROM com_nalet_katalog_itemexternalids WHERE item_id = ? AND source = ?",
        Integer.class, itemId, source);
    if (exists != null && exists > 0) {
      jdbc.update(
          "UPDATE com_nalet_katalog_itemexternalids SET externalid = ? WHERE item_id = ? AND source = ?",
          externalId, itemId, source);
    } else {
      jdbc.update(
          "INSERT INTO com_nalet_katalog_itemexternalids (id, item_id, source, externalid) VALUES (?, ?, ?, ?)",
          UUID.randomUUID().toString(), itemId, source, externalId);
    }
  }

  private void applyMovie(String itemId, TmdbClient.TmdbMovie m) {
    Integer year = m.releaseDate == null ? null : parseYear(m.releaseDate);
    Long durationMs = m.runtime > 0 ? (long) m.runtime * 60_000L : null;
    Double rating = m.voteAverage > 0 ? m.voteAverage : null;
    String canonicalTitle = (m.title != null && !m.title.isBlank()) ? m.title : null;
    jdbc.update(
        "UPDATE com_nalet_katalog_items SET " +
        "  title = COALESCE(?, title), " +
        "  sorttitle = COALESCE(?, sorttitle), " +
        "  description = COALESCE(?, description), " +
        "  rating = COALESCE(?, rating), " +
        "  durationms = COALESCE(?, durationms), " +
        "  year = COALESCE(?, year), " +
        "  tagline = ?, " +
        "  modifiedat = now() " +
        "WHERE id = ?",
        canonicalTitle,
        canonicalTitle == null ? null : canonicalTitle.toLowerCase(),
        m.overview, rating, durationMs, year, m.tagline, itemId);

    upsertGenres(itemId, m.genres);
    if (m.imdbId != null && !m.imdbId.isBlank()) {
      upsertExternalId(itemId, "imdb", m.imdbId);
    }
  }

  private void applyTv(String itemId, TmdbClient.TmdbTv t) {
    Integer year = t.firstAirDate == null ? null : parseYear(t.firstAirDate);
    Long durationMs = t.episodeRunTime > 0 ? (long) t.episodeRunTime * 60_000L : null;
    Double rating = t.voteAverage > 0 ? t.voteAverage : null;
    String canonicalTitle = (t.name != null && !t.name.isBlank()) ? t.name : null;
    jdbc.update(
        "UPDATE com_nalet_katalog_items SET " +
        "  title = COALESCE(?, title), " +
        "  sorttitle = COALESCE(?, sorttitle), " +
        "  description = COALESCE(?, description), " +
        "  rating = COALESCE(?, rating), " +
        "  durationms = COALESCE(?, durationms), " +
        "  year = COALESCE(?, year), " +
        "  tagline = ?, " +
        "  modifiedat = now() " +
        "WHERE id = ?",
        canonicalTitle,
        canonicalTitle == null ? null : canonicalTitle.toLowerCase(),
        t.overview, rating, durationMs, year, t.tagline, itemId);

    upsertGenres(itemId, t.genres);
  }

  private void upsertGenres(String itemId, List<String> genres) {
    if (genres == null || genres.isEmpty()) return;
    Set<String> seen = new HashSet<>();
    for (String name : genres) {
      if (name == null || name.isBlank() || !seen.add(name)) continue;
      String genreId = jdbc.query(
          "SELECT id FROM com_nalet_katalog_genres WHERE name = ?",
          rs -> rs.next() ? rs.getString(1) : null, name);
      if (genreId == null) {
        genreId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO com_nalet_katalog_genres (id, name) VALUES (?, ?)", genreId, name);
      }
      Integer linked = jdbc.queryForObject(
          "SELECT count(*) FROM com_nalet_katalog_itemgenres WHERE item_id = ? AND genre_id = ?",
          Integer.class, itemId, genreId);
      if (linked == null || linked == 0) {
        jdbc.update(
            "INSERT INTO com_nalet_katalog_itemgenres (id, item_id, genre_id) VALUES (?, ?, ?)",
            UUID.randomUUID().toString(), itemId, genreId);
      }
    }
  }

  private void applyCredits(String itemId, TmdbClient.TmdbCredits c) {
    if (c.crew != null) for (String director : c.crew) upsertPerson(itemId, director, "director");
    if (c.cast != null) for (String actor : c.cast)    upsertPerson(itemId, actor, "actor");
  }

  /**
   * Idempotently replace the TMDB-sourced trailer links for an item. Drop
   * existing rows where source='tmdb' (manually-added rows survive) and
   * insert the fresh batch. The future yt-dlp crawler pod reads rows where
   * downloadedAt IS NULL and downloads the URL.
   */
  private void applyTrailerLinks(String itemId, List<TmdbClient.TmdbVideo> videos) {
    if (videos == null || videos.isEmpty()) return;
    jdbc.update(
        "DELETE FROM com_nalet_katalog_itemtrailerlinks " +
        "WHERE item_id = ? AND source = 'tmdb' AND downloadedat IS NULL",
        itemId);
    Timestamp now = Timestamp.from(Instant.now());
    for (TmdbClient.TmdbVideo v : videos) {
      Timestamp published = parseTmdbTs(v.publishedAt);
      jdbc.update(
          "INSERT INTO com_nalet_katalog_itemtrailerlinks " +
          "(id, createdat, modifiedat, item_id, source, site, externalid, url, title, publishedat) " +
          "VALUES (?, ?, ?, ?, 'tmdb', ?, ?, ?, ?, ?)",
          UUID.randomUUID().toString(),
          now, now,
          itemId,
          v.site,
          v.externalId,
          v.url,
          v.name,
          published);
    }
  }

  /**
   * Pull chapter markers from chaptersdb.com for a movie and persist
   * them. Idempotent: replaces existing source='chaptersdb' rows on
   * MediaSegments and clears the matching ItemChapters rows before
   * re-inserting. Other sources (ffprobe chapter, blackframe, …) are
   * untouched. Silently no-ops when the integration is disabled or
   * no match is found.
   *
   * Routing follows the migration-018 split: entries whose name maps
   * to a TIDB kind (intro / recap / credits) land in MediaSegments
   * with source='chaptersdb'; entries without a recognised label are
   * stored as structural ItemChapters where they belong (descriptive
   * markers, not skippable boundaries).
   */
  private void applyChaptersDb(String itemId, String title, Integer year, Long durationMs) {
    if (!chaptersDb.isEnabled()) return;
    com.nalet.katalog.chaptersdb.ChaptersDbClient.Show show =
        chaptersDb.findShow(title, year, "movie").orElse(null);
    if (show == null) return;
    var entries = chaptersDb.getMovieChapters(show.id);
    if (entries.isEmpty()) return;

    Timestamp now = Timestamp.from(Instant.now());
    // Clear out previous chaptersdb-sourced rows on both sides so the
    // replace is atomic per item.
    jdbc.update(
        "DELETE FROM com_nalet_katalog_mediasegments WHERE item_id = ? AND source = 'chaptersdb'",
        itemId);
    jdbc.update(
        "DELETE FROM com_nalet_katalog_itemchapters WHERE item_id = ?",
        itemId);

    int segmentsWritten = 0;
    int chaptersWritten = 0;
    for (int i = 0; i < entries.size(); i++) {
      var entry = entries.get(i);
      long startMs = entry.startMs;
      long endMs;
      if (i + 1 < entries.size()) {
        endMs = entries.get(i + 1).startMs;
      } else if (durationMs != null && durationMs > startMs) {
        endMs = durationMs;
      } else {
        // No next-chapter boundary and no runtime — keep the chapter as
        // a 1-second point marker rather than dropping it on the floor.
        endMs = startMs + 1000;
      }
      if (endMs <= startMs) continue;

      String kind = classifyChapterName(entry.name);
      String label = entry.name == null ? null
          : entry.name.length() > 120 ? entry.name.substring(0, 120) : entry.name;
      if (kind != null) {
        // Labelled boundary → skippable segment (TIDB vocabulary).
        jdbc.update(
            "INSERT INTO com_nalet_katalog_mediasegments " +
            "(id, createdat, modifiedat, item_id, kind, startms, endms, source, confidence, label) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, 'chaptersdb', ?, ?)",
            UUID.randomUUID().toString(), now, now, itemId,
            kind, startMs, endMs,
            0.95,  // explicit credit/intro/recap names are high signal
            label);
        segmentsWritten++;
      } else {
        // Generic / unlabelled "Chapter N" → structural marker only.
        jdbc.update(
            "INSERT INTO com_nalet_katalog_itemchapters " +
            "(id, createdat, modifiedat, item_id, startms, endms, title, ordinal) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.randomUUID().toString(), now, now, itemId,
            startMs, endMs, label, i + 1);
        chaptersWritten++;
      }
    }
    log.info("chaptersdb enrichment: item={} segments={} chapters={} title='{}' year={}",
        itemId, segmentsWritten, chaptersWritten, title, year);
  }

  private static final java.util.regex.Pattern CREDITS_NAME_RE =
      java.util.regex.Pattern.compile("\\b(end credits|closing credits|credits)\\b",
          java.util.regex.Pattern.CASE_INSENSITIVE);
  private static final java.util.regex.Pattern INTRO_NAME_RE =
      java.util.regex.Pattern.compile("\\b(opening credits|opening titles|main titles|intro(?:duction)?|title sequence)\\b",
          java.util.regex.Pattern.CASE_INSENSITIVE);
  private static final java.util.regex.Pattern RECAP_NAME_RE =
      java.util.regex.Pattern.compile("\\b(recap|previously on)\\b",
          java.util.regex.Pattern.CASE_INSENSITIVE);

  /** Returns a TIDB-aligned kind (intro / recap / credits) when the
   *  name explicitly indicates a skippable boundary, otherwise null —
   *  caller treats null as "store as a structural chapter, not a
   *  segment". */
  private static String classifyChapterName(String name) {
    if (name == null) return null;
    if (CREDITS_NAME_RE.matcher(name).find()) return "credits";
    if (INTRO_NAME_RE.matcher(name).find())   return "intro";
    if (RECAP_NAME_RE.matcher(name).find())   return "recap";
    return null;
  }

  private static Timestamp parseTmdbTs(String iso) {
    if (iso == null || iso.isBlank()) return null;
    try { return Timestamp.from(Instant.parse(iso)); }
    catch (DateTimeParseException ignored) { return null; }
  }

  private void upsertPerson(String itemId, String name, String role) {
    if (name == null || name.isBlank()) return;
    String personId = jdbc.query(
        "SELECT id FROM com_nalet_katalog_people WHERE name = ?",
        rs -> rs.next() ? rs.getString(1) : null, name);
    if (personId == null) {
      personId = UUID.randomUUID().toString();
      jdbc.update("INSERT INTO com_nalet_katalog_people (id, name) VALUES (?, ?)", personId, name);
    }
    Integer linked = jdbc.queryForObject(
        "SELECT count(*) FROM com_nalet_katalog_itempeople WHERE item_id = ? AND person_id = ? AND role = ?",
        Integer.class, itemId, personId, role);
    if (linked == null || linked == 0) {
      jdbc.update(
          "INSERT INTO com_nalet_katalog_itempeople (id, item_id, person_id, role) VALUES (?, ?, ?, ?)",
          UUID.randomUUID().toString(), itemId, personId, role);
    }
  }

  private void persistArtwork(String itemId, String kind, String url) {
    // Store the URL in the regular artwork table for completeness
    Integer linked = jdbc.queryForObject(
        "SELECT count(*) FROM com_nalet_katalog_itemartwork WHERE item_id = ? AND kind = ? AND url = ?",
        Integer.class, itemId, kind, url);
    if (linked == null || linked == 0) {
      jdbc.update(
          "INSERT INTO com_nalet_katalog_itemartwork (id, item_id, kind, url) VALUES (?, ?, ?, ?)",
          UUID.randomUUID().toString(), itemId, kind, url);
    }

    // Fetch bytes and stash them in the artworkdata table so the UI doesn't
    // have to fan out to the TMDB CDN on every request.
    byte[] bytes = tmdb.fetchImage(url).orElse(null);
    if (bytes == null || bytes.length == 0) return;
    String contentType = url.endsWith(".png") ? "image/png" : "image/jpeg";

    Integer existing = jdbc.queryForObject(
        "SELECT count(*) FROM com_nalet_katalog_itemartworkdata WHERE item_id = ? AND kind = ?",
        Integer.class, itemId, kind);
    Timestamp now = Timestamp.from(Instant.now());
    if (existing != null && existing > 0) {
      jdbc.update(
          "UPDATE com_nalet_katalog_itemartworkdata SET contenttype = ?, bytes = ?, fetchedat = ? " +
          " WHERE item_id = ? AND kind = ?",
          contentType, bytes, now, itemId, kind);
    } else {
      jdbc.update(
          "INSERT INTO com_nalet_katalog_itemartworkdata (id, item_id, kind, contenttype, bytes, fetchedat) " +
          " VALUES (?, ?, ?, ?, ?, ?)",
          UUID.randomUUID().toString(), itemId, kind, contentType, bytes, now);
    }
  }

  /**
   * Funnel every enrichment-service status transition through the
   * processing-step audit table. Status values map onto the step
   * vocabulary:
   *
   *   - "in_progress" → "in_progress"  (claim lock)
   *   - "done"        → "done"
   *   - "not_found"   → "skipped"      (TMDB had no match; not a bug)
   *   - "failed"      → "failed"       (transport / parse error)
   *
   * Any deviation drops into the catch-all upsert as the literal status
   * string and the ProcessingStepService's allowlist will reject it
   * with a 400-equivalent IllegalArgumentException — i.e. fail loud
   * rather than silently mismap to a wrong audit row.
   */
  private void markStatus(String itemId, String status, String error) {
    String mapped = switch (status) {
      case "not_found" -> "skipped";
      default          -> status;
    };
    steps.upsert(itemId, "tmdb", mapped, error, null);
  }

  /**
   * Strip release-group / format suffixes from a filename title before
   * sending it to TMDB. TMDB's title index doesn't know about "Bluray-2160p"
   * so without this step a large fraction of items come back as not_found.
   * Mirrors the cleanup most media servers run before remote provider lookup.
   */
  public static String cleanTitle(String raw) {
    if (raw == null) return null;
    String s = raw;
    // Common quality / source / codec tokens (case-insensitive). Order matters:
    // strip composite tokens (e.g. WEBDL-1080p) before individual tokens.
    String[] tokens = {
      "\\bRemux-?\\d+p?\\b", "\\bWEB[ -]?DL[ -]?\\d+p?\\b",
      "\\bWEB[ -]?Rip[ -]?\\d+p?\\b", "\\bBluray-?\\d+p?\\b",
      "\\bHDTV-?\\d+p?\\b", "\\bBDRip-?\\d+p?\\b",
      "\\bDVDRip\\b", "\\bDVDScr\\b", "\\bBRRip\\b",
      "\\b\\d{3,4}p\\b", "\\b\\d{3,4}i\\b",
      "\\b(2160|1080|720|480)p\\b",
      "\\bWEB[ -]?DL\\b", "\\bWEB\\b", "\\bBluray\\b",
      // Additional quality markers + standalone source labels that the
      // original list missed. "DVD" alone (not DVDRip) showed up on ~40
      // SDTV/DVD-quality rips; "SDTV" / "TELESYNC" / "Proper" / "Repack"
      // are the long tail of release-group suffixes that TMDB cannot match.
      "\\bSDTV\\b", "\\bDVD\\b", "\\bTELESYNC\\b", "\\bProper\\b",
      "\\bRepack\\b", "\\bRemastered\\b", "\\bInternal\\b", "\\bLimited\\b",
      "\\bHDR(10\\+?)?\\b", "\\bDV\\b", "\\bDolby[ -]?Vision\\b",
      "\\b(?:h|x)\\.?26[45]\\b", "\\bHEVC\\b", "\\bAVC\\b",
      "\\bDTS(?:[ -]?HD)?\\b", "\\bDDP?5\\.1\\b", "\\bAAC\\b",
      "\\bTrueHD\\b", "\\bAtmos\\b",
      "\\bIMAX\\b", "\\b4K\\b", "\\bUHD\\b",
      "\\bExtended\\b", "\\bDirector'?s? Cut\\b", "\\bUnrated\\b",
      "\\bMultiSubs?\\b", "\\bMulti\\b", "\\bDual[ -]?Audio\\b",
      "\\b(?:Eng|Ger|Fre|Spa|Ita|Jpn|Chi)(?:Sub|Audio)?\\b"
    };
    for (String t : tokens) s = s.replaceAll("(?i)" + t, " ");
    // Brackets / hyphens left dangling
    s = s.replaceAll("[\\[\\](){}]", " ");
    s = s.replaceAll("[-_.]+\\s*$", " ");
    s = s.replaceAll("\\s+", " ").trim();
    return s.isEmpty() ? raw : s;
  }

  private static Integer parseYear(String releaseDate) {
    try {
      LocalDate d = LocalDate.parse(releaseDate);
      return d.getYear();
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  // ---------------------------------------------------------------------------
  public enum Status { DONE, NOT_FOUND, FAILED, SKIPPED }

  public static class Result {
    public final String itemId;
    public final Status status;
    public final String message;
    private Result(String id, Status s, String m) { this.itemId = id; this.status = s; this.message = m; }
    public static Result done(String id)              { return new Result(id, Status.DONE, null); }
    public static Result notFound(String id)          { return new Result(id, Status.NOT_FOUND, null); }
    public static Result failed(String id, String m)  { return new Result(id, Status.FAILED, m); }
    public static Result skip(String id, String m)    { return new Result(id, Status.SKIPPED, m); }
    public Map<String,Object> toMap() {
      Map<String,Object> r = new LinkedHashMap<>();
      r.put("itemId", itemId);
      r.put("status", status.name().toLowerCase());
      if (message != null) r.put("message", message);
      return r;
    }
  }

  public static class BulkResult {
    public int itemsConsidered;
    public int itemsEnriched;
    public int itemsFailed;
    public Map<String,Object> toMap() {
      Map<String,Object> r = new LinkedHashMap<>();
      r.put("itemsConsidered", itemsConsidered);
      r.put("itemsEnriched", itemsEnriched);
      r.put("itemsFailed", itemsFailed);
      return r;
    }
  }
}
