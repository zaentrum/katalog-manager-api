package com.nalet.katalog.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Work-queue API for the GPU analyzer service (Phase 2 — Python, deployed to
 * the GPU node pool). Two endpoints:
 *
 *   POST /api/analyze/claim?pass=per_file&limit=N
 *     Atomically claims up to N items in 'pending' state, marks them
 *     'in_progress', and returns them with their primary playback path.
 *     Multiple workers can call this concurrently — Postgres SKIP LOCKED
 *     keeps the dequeue race-free.
 *
 *   POST /api/analyze/items/{itemId}/fail
 *     Marks an item as 'failed' with an error message. Workers call this
 *     when they hit a non-retriable error (codec unsupported, file missing,
 *     etc). The success path is via PUT /api/segments/items/{itemId}, which
 *     auto-transitions to 'done' (see SegmentsController).
 *
 * Stuck items (in_progress older than the timeout) are not auto-recovered
 * here; that's a separate cron/janitor concern.
 */
@Controller
@RequestMapping("/api/analyze")
public class AnalyzerController {

  private static final Logger log = LoggerFactory.getLogger(AnalyzerController.class);

  // Pass kinds:
  //   per_file    — full ML cycle: chapter + subtitle + blackframe + silence
  //                 + chromaprint + tidb, runs on the GPU pool, ~60 s/item.
  //   tidb_first  — TIDB-only sweep: cheap network call (~0.5 s) that
  //                 short-circuits the slow per-file detectors when TIDB
  //                 has authoritative data for the item. Worker marks the
  //                 ML steps as not_applicable on success so the existing
  //                 per_file claim won't pick the same item up later.
  //   transcoder  — NVENC HEVC re-encode when the source video isn't
  //                 already HEVC. Runs on the GPU pool. Claim filter is
  //                 the `transcode` step. On success or skip the worker
  //                 also flips `package=pending` so the packager pod
  //                 picks the item up next.
  //   packager    — Shaka-packager run that builds the CMAF/HLS streaming
  //                 tree under /var/lib/katalog/packages. Slow (~minutes)
  //                 and ffmpeg-bound; lives in its own katalog-packager
  //                 pod so a crash doesn't take down the analyzer's
  //                 in-memory TIDB sweep or per-file ML loop. Claim filter
  //                 is the `package` step — only set to pending by the
  //                 transcoder after it has finished (or skipped).
  private static final Set<String> ALLOWED_PASSES =
      Set.of("per_file", "tidb_first", "transcoder", "packager");

  private final JdbcTemplate jdbc;
  private final ProcessingStepService steps;

  public AnalyzerController(JdbcTemplate jdbc, ProcessingStepService steps) {
    this.jdbc = jdbc;
    this.steps = steps;
  }

  // Steps a per-file analyzer run actually owns. Movies don't get
  // chromaprint (no sibling fingerprint match without a series); albums /
  // series / tracks don't go through the analyzer at all and don't
  // appear here.
  private static final Set<String> ANALYZER_STEPS = Set.of(
      "chapter", "chromaprint", "blackframe", "silence", "subtitle", "tidb");

  @PostMapping("/claim")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> claim(
      @RequestParam(name = "pass", defaultValue = "per_file") String pass,
      @RequestParam(name = "limit", defaultValue = "4") int limit) {

    if (!ALLOWED_PASSES.contains(pass)) {
      return ResponseEntity.badRequest()
          .body(Map.of("error", "unknown pass '" + pass + "'; allowed: " + ALLOWED_PASSES));
    }
    int safeLimit = Math.max(1, Math.min(limit, 32));

    // Atomic dequeue: pick N pending items, lock them with SKIP LOCKED so
    // concurrent workers don't collide, flip their status to in_progress,
    // and return both the items and their primary playback path in one
    // round trip. Tracks (movies) and series-container rows have no
    // playback asset of their own so they're filtered out — workers only
    // see something they can actually open with ffmpeg.
    //
    // Order DESC by createdat: the analyzer should chew through the
    // newest titles first, since those are the ones the user is most
    // likely to play and therefore the ones where Skip-Intro /
    // Skip-Credits has the highest immediate payoff.
    // Pull season/episode + parent series TMDB ID alongside the rest so
    // the analyzer's TIDB pipeline can answer
    // `GET /v2/media?tmdb_id=…&season=…&episode=…` without a follow-up
    // round-trip. ExtId join is LEFT — movies / series without a TMDB ID
    // fall through with a null and the TIDB pipeline simply skips.
    //
    // tidb_first variant: narrows the candidate set to items whose tidb
    // step is specifically pending (not just "any ML step is pending"),
    // requires a TMDB id (without one TIDB has nothing to look up), and
    // drops the playback-asset requirement (TIDB doesn't read the file).
    // The worker hits the network and either short-circuits the per_file
    // pipeline on a TIDB hit or leaves the per_file steps pending for
    // the slow ML pass on a miss.
    //
    // Claim criterion: at least one analyzer-owned step is pending AND
    // no step on the same item is currently in_progress (which would
    // mean a sibling pod is already chewing through it). SKIP LOCKED on
    // the items row prevents two pods grabbing the same one within the
    // claim transaction; once the worker flips its first step to
    // in_progress (~ms after this method returns), the
    // "NOT EXISTS in_progress" clause keeps anyone else out from then on.
    List<Map<String, Object>> claimed;
    if ("tidb_first".equals(pass)) {
      claimed = jdbc.queryForList(
          "WITH next_items AS (" +
          "  SELECT i.id" +
          "  FROM com_nalet_katalog_items i" +
          "  WHERE i.type IN ('movie', 'episode')" +
          // Must have a TMDB id (own for movies, parent's for episodes)
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_itemexternalids x" +
          "                WHERE x.source='tmdb'" +
          "                  AND ((i.type='movie'   AND x.item_id = i.id)" +
          "                    OR (i.type='episode' AND x.item_id = i.parent_id)))" +
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                WHERE s.item_id = i.id AND s.step='tidb' AND s.status='pending')" +
          "    AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                    WHERE s.item_id = i.id AND s.status = 'in_progress')" +
          "  ORDER BY i.createdat DESC NULLS LAST" +
          "  FOR UPDATE SKIP LOCKED" +
          "  LIMIT ?" +
          ") " +
          "SELECT i.id, i.type, i.title, i.year, i.durationms, NULL::text AS path," +
          "       i.seasonnumber, i.episodenumber," +
          "       parent_ext.externalid AS series_tmdb_id," +
          "       self_ext.externalid   AS movie_tmdb_id " +
          "FROM next_items n " +
          "JOIN com_nalet_katalog_items i ON i.id = n.id " +
          "LEFT JOIN com_nalet_katalog_itemexternalids parent_ext " +
          "       ON parent_ext.item_id = i.parent_id AND parent_ext.source = 'tmdb' " +
          "LEFT JOIN com_nalet_katalog_itemexternalids self_ext " +
          "       ON self_ext.item_id = i.id AND self_ext.source = 'tmdb'",
          safeLimit);
    } else if ("transcoder".equals(pass)) {
      // GPU NVENC pass. Claims items whose transcode step is still
      // pending. A `package` row may or may not exist yet — the
      // transcoder is the one that flips it to pending after finishing,
      // so the packager claim won't fight us mid-encode.
      claimed = jdbc.queryForList(
          "WITH next_items AS (" +
          "  SELECT i.id" +
          "  FROM com_nalet_katalog_items i" +
          "  WHERE i.type IN ('movie', 'episode')" +
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_playbackassets p" +
          "                WHERE p.item_id = i.id AND p.isprimary = true)" +
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                WHERE s.item_id = i.id" +
          "                  AND s.step='transcode' AND s.status='pending')" +
          "    AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                    WHERE s.item_id = i.id AND s.status = 'in_progress')" +
          "  ORDER BY i.createdat DESC NULLS LAST" +
          "  FOR UPDATE SKIP LOCKED" +
          "  LIMIT ?" +
          ") " +
          "SELECT i.id, i.type, i.title, i.year, i.durationms, p.path," +
          "       i.seasonnumber, i.episodenumber," +
          "       parent_ext.externalid AS series_tmdb_id," +
          "       self_ext.externalid   AS movie_tmdb_id " +
          "FROM next_items n " +
          "JOIN com_nalet_katalog_items i ON i.id = n.id " +
          "JOIN com_nalet_katalog_playbackassets p ON p.item_id = i.id AND p.isprimary = true " +
          "LEFT JOIN com_nalet_katalog_itemexternalids parent_ext " +
          "       ON parent_ext.item_id = i.parent_id AND parent_ext.source = 'tmdb' " +
          "LEFT JOIN com_nalet_katalog_itemexternalids self_ext " +
          "       ON self_ext.item_id = i.id AND self_ext.source = 'tmdb'",
          safeLimit);
    } else if ("packager".equals(pass)) {
      // Shaka-package pass. Claims items whose `package` step is
      // pending (set by the transcoder after it finishes or skips).
      // The transcode step must be in a terminal state (done /
      // not_applicable / failed / skipped) — explicitly guarded so a
      // re-queue of transcode=pending pauses the packager from
      // re-running while the transcoder is mid-encode.
      claimed = jdbc.queryForList(
          "WITH next_items AS (" +
          "  SELECT i.id" +
          "  FROM com_nalet_katalog_items i" +
          "  WHERE i.type IN ('movie', 'episode')" +
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_playbackassets p" +
          "                WHERE p.item_id = i.id AND p.isprimary = true)" +
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                WHERE s.item_id = i.id" +
          "                  AND s.step='package' AND s.status='pending')" +
          "    AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                    WHERE s.item_id = i.id AND s.status = 'in_progress')" +
          "    AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                    WHERE s.item_id = i.id AND s.step='transcode' AND s.status='pending')" +
          "  ORDER BY i.createdat DESC NULLS LAST" +
          "  FOR UPDATE SKIP LOCKED" +
          "  LIMIT ?" +
          ") " +
          "SELECT i.id, i.type, i.title, i.year, i.durationms, p.path," +
          "       i.seasonnumber, i.episodenumber," +
          "       parent_item.title     AS series_title," +
          "       parent_ext.externalid AS series_tmdb_id," +
          "       self_ext.externalid   AS movie_tmdb_id " +
          "FROM next_items n " +
          "JOIN com_nalet_katalog_items i ON i.id = n.id " +
          "JOIN com_nalet_katalog_playbackassets p ON p.item_id = i.id AND p.isprimary = true " +
          // Series title for episodes: i.parent_id points at the
          // series Items row. NULL for movies (no parent). The
          // packager writes this into the manifest so each episode
          // package is self-describing when the DB is gone.
          "LEFT JOIN com_nalet_katalog_items parent_item " +
          "       ON parent_item.id = i.parent_id " +
          "LEFT JOIN com_nalet_katalog_itemexternalids parent_ext " +
          "       ON parent_ext.item_id = i.parent_id AND parent_ext.source = 'tmdb' " +
          "LEFT JOIN com_nalet_katalog_itemexternalids self_ext " +
          "       ON self_ext.item_id = i.id AND self_ext.source = 'tmdb'",
          safeLimit);
    } else {
      String[] analyzerSteps = ANALYZER_STEPS.toArray(new String[0]);
      claimed = jdbc.queryForList(
          "WITH next_items AS (" +
          "  SELECT i.id" +
          "  FROM com_nalet_katalog_items i" +
          "  WHERE i.type IN ('movie', 'episode')" +
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_playbackassets p" +
          "                WHERE p.item_id = i.id AND p.isprimary = true)" +
          "    AND EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                WHERE s.item_id = i.id" +
          "                  AND s.status = 'pending'" +
          "                  AND s.step = ANY (?))" +
          "    AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps s" +
          "                    WHERE s.item_id = i.id AND s.status = 'in_progress')" +
          "  ORDER BY i.createdat DESC NULLS LAST" +
          "  FOR UPDATE SKIP LOCKED" +
          "  LIMIT ?" +
          ") " +
          "SELECT i.id, i.type, i.title, i.year, i.durationms, p.path," +
          "       i.seasonnumber, i.episodenumber," +
          "       parent_ext.externalid AS series_tmdb_id," +
          "       self_ext.externalid   AS movie_tmdb_id " +
          "FROM next_items n " +
          "JOIN com_nalet_katalog_items i ON i.id = n.id " +
          "JOIN com_nalet_katalog_playbackassets p ON p.item_id = i.id AND p.isprimary = true " +
          "LEFT JOIN com_nalet_katalog_itemexternalids parent_ext " +
          "       ON parent_ext.item_id = i.parent_id AND parent_ext.source = 'tmdb' " +
          "LEFT JOIN com_nalet_katalog_itemexternalids self_ext " +
          "       ON self_ext.item_id = i.id AND self_ext.source = 'tmdb'",
          analyzerSteps, safeLimit);
    }

    List<Map<String, Object>> items = new ArrayList<>(claimed.size());
    for (Map<String, Object> row : claimed) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("id",            String.valueOf(row.get("id")));
      item.put("type",          row.get("type"));
      item.put("title",         row.get("title"));
      item.put("year",          row.get("year"));
      item.put("durationMs",    row.get("durationms"));
      item.put("path",          row.get("path"));
      item.put("seasonNumber",  row.get("seasonnumber"));
      item.put("episodeNumber", row.get("episodenumber"));
      // Series title for episodes (NULL for movies, only present for
      // the packager pass which adds the parent_item join). The
      // packager copies this into the manifest so each episode
      // package can self-describe ("Ghosts S01E03 Spies") even after
      // a DB loss.
      if (row.containsKey("series_title")) {
        item.put("seriesTitle", row.get("series_title"));
      }
      // Movies put their TMDB ID on the item itself; episodes inherit
      // it from the parent series. The analyzer only needs the one
      // that's actually populated for this row's media type.
      item.put("seriesTmdbId",  row.get("series_tmdb_id"));
      item.put("movieTmdbId",   row.get("movie_tmdb_id"));
      items.add(item);
    }
    // Flip the tidb step of every claimed item to in_progress so the
    // "NOT EXISTS in_progress" clause keeps a concurrent claim out, no
    // matter which worker (per_file or tidb_first) is the next to look.
    // per_file does the same thing for its first detector step the
    // moment it starts; tidb_first does it explicitly because it only
    // touches the tidb step.
    if ("tidb_first".equals(pass) && !items.isEmpty()) {
      for (Map<String, Object> item : items) {
        String id = (String) item.get("id");
        steps.upsert(id, "tidb", "in_progress", null, null);
      }
    } else if ("transcoder".equals(pass) && !items.isEmpty()) {
      // Flip the transcode step → in_progress at claim time so a
      // concurrent claim from a sibling transcoder pod doesn't grab
      // the same item before the worker can start.
      for (Map<String, Object> item : items) {
        String id = (String) item.get("id");
        steps.upsert(id, "transcode", "in_progress", null, null);
      }
    } else if ("packager".equals(pass) && !items.isEmpty()) {
      // Same trick on the package step.
      for (Map<String, Object> item : items) {
        String id = (String) item.get("id");
        steps.upsert(id, "package", "in_progress", null, null);
      }
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("pass",   pass);
    body.put("claimed", items.size());
    body.put("items",  items);
    log.info("analyze claim pass={} claimed={}", pass, items.size());
    return ResponseEntity.ok(body);
  }

  /**
   * Return the current status of every analyzer-owned step for an item.
   * Used by the per_file worker to skip pipelines whose step is already
   * {@code done} or {@code not_applicable} (the latter is how
   * {@code tidb_first} signals "we already have TIDB data, don't waste
   * a 60-second ML cycle on this"). Cheap enough that calling it once
   * per claim doesn't matter — the round trip is dwarfed by the
   * ffmpeg / chromaprint passes the worker is about to run.
   */
  @GetMapping("/items/{itemId}/steps")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> stepsForItem(
      @PathVariable("itemId") String itemId) {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT step, status FROM com_nalet_katalog_itemprocessingsteps " +
        "WHERE item_id = ?",
        itemId);
    Map<String, String> stepStatus = new LinkedHashMap<>();
    for (Map<String, Object> r : rows) {
      stepStatus.put((String) r.get("step"), (String) r.get("status"));
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("itemId", itemId);
    body.put("steps",  stepStatus);
    return ResponseEntity.ok(body);
  }

  /**
   * Bulk-mark a list of analyzer steps as {@code not_applicable} for one
   * item. Used by the {@code tidb_first} worker to tell the per_file
   * pipeline "TIDB gave us authoritative data, don't re-run blackframe /
   * silence / subtitle / chromaprint on this file". Idempotent and
   * cheap; the per-step path (PUT /api/analyze/items/{id}/steps/{step})
   * still works, this just batches N PUTs into one round trip.
   */
  @PostMapping("/items/{itemId}/steps/skip")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> markStepsNotApplicable(
      @PathVariable("itemId") String itemId,
      @RequestBody Map<String, Object> body) {

    Object raw = body == null ? null : body.get("steps");
    if (!(raw instanceof List<?> list) || list.isEmpty()) {
      return ResponseEntity.badRequest()
          .body(Map.of("error", "missing 'steps' array"));
    }
    String reason = body.get("reason") instanceof String s && !s.isBlank()
        ? s
        : "tidb_first short-circuited the per_file pipeline";
    int updated = 0;
    for (Object o : list) {
      if (!(o instanceof String step) || step.isBlank()) continue;
      try {
        updated += steps.upsert(itemId, step, "not_applicable", reason, null);
      } catch (IllegalArgumentException ignored) {
        // unknown step name — caller bug, but don't fail the whole batch
      }
    }
    return ResponseEntity.ok(Map.of("itemId", itemId, "updated", updated));
  }

  /**
   * Return up to {@code limit} sibling episodes of the same series +
   * season as {@code itemId}, with their primary playback paths.
   * Used by the analyzer's chromaprint pipeline to fingerprint the
   * recurring intro / credit-roll across episodes that share a theme
   * tune. Returns an empty list when the item is not a series episode,
   * its parent series has no other episodes of the same season, or none
   * of the siblings have a primary playback asset on disk.
   */
  /**
   * Single-item lookup with the primary playback asset path attached.
   * Used by the packager flow (POST /api/package/{itemId} in
   * katalog-analyzer): the chino-api admin endpoint passes only the
   * item id, the analyzer resolves the on-disk source via this call
   * before handing it to shaka-packager. Returns 404 if the item has
   * no primary playback asset (which the packager can't act on).
   */
  @GetMapping("/items/{itemId}")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> getItem(
      @PathVariable("itemId") String itemId) {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT i.id, i.type, i.title, i.year, i.durationms, p.path " +
        "FROM com_nalet_katalog_items i " +
        "JOIN com_nalet_katalog_playbackassets p " +
        "  ON p.item_id = i.id AND p.isprimary = true " +
        "WHERE i.id = ? LIMIT 1",
        itemId);
    if (rows.isEmpty()) {
      return ResponseEntity.notFound().build();
    }
    Map<String, Object> row = rows.get(0);
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("id",         String.valueOf(row.get("id")));
    item.put("type",       row.get("type"));
    item.put("title",      row.get("title"));
    item.put("year",       row.get("year"));
    item.put("durationMs", row.get("durationms"));
    item.put("path",       row.get("path"));
    return ResponseEntity.ok(item);
  }

  @GetMapping("/items/{itemId}/siblings")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> siblings(
      @PathVariable("itemId") String itemId,
      @RequestParam(value = "limit", defaultValue = "5") int limit) {

    int safeLimit = Math.max(1, Math.min(limit, 12));
    List<Map<String, Object>> siblings = jdbc.queryForList(
        "SELECT s.id, s.type, s.title, s.year, s.durationms, p.path " +
        "FROM com_nalet_katalog_items me " +
        "JOIN com_nalet_katalog_items s ON s.parent_id = me.parent_id " +
        "  AND s.id <> me.id " +
        "  AND s.seasonnumber = me.seasonnumber " +
        "  AND s.type = 'episode' " +
        "JOIN com_nalet_katalog_playbackassets p " +
        "  ON p.item_id = s.id AND p.isprimary = true " +
        "WHERE me.id = ? " +
        "ORDER BY s.episodenumber NULLS LAST " +
        "LIMIT ?",
        itemId, safeLimit);

    List<Map<String, Object>> items = new ArrayList<>(siblings.size());
    for (Map<String, Object> row : siblings) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("id",         String.valueOf(row.get("id")));
      item.put("type",       row.get("type"));
      item.put("title",      row.get("title"));
      item.put("year",       row.get("year"));
      item.put("durationMs", row.get("durationms"));
      item.put("path",       row.get("path"));
      items.add(item);
    }
    return ResponseEntity.ok(Map.of("itemId", itemId, "items", items));
  }

  /**
   * Reset every episode of a given series back to analyzer-pending so the
   * worker re-claims and re-analyses them under the new pipeline (e.g.
   * after adding chromaprint). For curated re-analysis without touching
   * the rest of the queue.
   */
  @PostMapping("/series/{seriesId}/reset")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> resetSeries(@PathVariable("seriesId") String seriesId) {
    // Bumping createdat moves the just-reset episodes to the head of
    // the analyzer claim queue (claim orders by createdat DESC).
    // Without this, re-running a series that was ingested months ago
    // would sit behind every freshly-scanned item.
    int n = jdbc.update(
        "UPDATE com_nalet_katalog_items " +
        "SET createdat = now() " +
        "WHERE parent_id = ? AND type = 'episode'",
        seriesId);
    // Reset every analyzer-owned step row back to pending for the
    // affected episodes. The audit-trail attempts counter survives
    // (resetForItems doesn't reset it) so ops can see how many times
    // the series has been re-run over its life.
    List<String> episodeIds = jdbc.queryForList(
        "SELECT id FROM com_nalet_katalog_items WHERE parent_id = ? AND type = 'episode'",
        String.class, seriesId);
    int stepsReset = steps.resetForItems(episodeIds, ANALYZER_STEPS);
    // Also drop any previous chromaprint-sourced segments so the new
    // pass can write fresh ones without the fuser bumping confidence
    // on stale ranges.
    int segs = jdbc.update(
        "DELETE FROM com_nalet_katalog_mediasegments " +
        "WHERE source = 'chromaprint' AND item_id IN (" +
        "  SELECT id FROM com_nalet_katalog_items WHERE parent_id = ? AND type = 'episode')",
        seriesId);
    log.info("analyze reset series={} episodes={} stepsReset={} segments_purged={}",
        seriesId, n, stepsReset, segs);
    return ResponseEntity.ok(Map.of(
        "seriesId", seriesId, "episodes", n,
        "stepsReset", stepsReset, "segmentsPurged", segs));
  }

  @PostMapping("/items/{itemId}/fail")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> fail(
      @PathVariable("itemId") String itemId,
      @RequestBody(required = false) Map<String, Object> body) {

    String reason = body == null ? null : asString(body.get("reason"));
    if (reason == null || reason.isBlank()) reason = "unspecified analyzer error";

    // Catastrophic failures the worker can't pin on a specific pipeline
    // (file not found, OOM, hard process kill) get attributed to the
    // synthetic `scan` step — that's the only one that can fail before
    // any pipeline runs, and the audit row is cheaper than dragging in
    // a whole new step name. Mark every still-pending analyzer step as
    // skipped so the rollup view doesn't show the item as queued for
    // work that'll never happen.
    int sn = steps.upsert(itemId, "scan", "failed", reason, null);
    if (sn == 0) {
      return ResponseEntity.status(500).body(Map.of("error", "step upsert affected 0 rows"));
    }
    int skipped = jdbc.update(
        "UPDATE com_nalet_katalog_itemprocessingsteps " +
        "SET status = 'skipped', finishedat = COALESCE(finishedat, now()), modifiedat = now() " +
        "WHERE item_id = ? AND status IN ('pending','in_progress') AND step = ANY (?)",
        itemId, ANALYZER_STEPS.toArray(new String[0]));
    log.info("analyze fail itemId={} reason={} stepsSkipped={}", itemId, reason, skipped);
    return ResponseEntity.ok(Map.of("itemId", itemId, "status", "failed", "stepsSkipped", skipped));
  }

  /**
   * Upsert one processing-step row for {@code itemId}. Called by the
   * analyzer worker after every pipeline (one PUT per pipeline per item),
   * and by the future tmdb/transcode services as they ship.
   *
   * Body: {@code { step: "tidb", status: "done", error?: "...", details?: "..." }}.
   * Status one of: {@code pending}, {@code in_progress}, {@code done},
   * {@code failed}, {@code skipped}, {@code not_applicable}.
   *
   * The unique (item_id, step) constraint plus ON CONFLICT lets a worker
   * upsert without checking existence first. attempts auto-increments;
   * startedAt is set on the first transition into in_progress, finishedAt
   * on the transition into done/failed/skipped.
   */
  @PutMapping("/items/{itemId}/steps/{step}")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> upsertStep(
      @PathVariable("itemId") String itemId,
      @PathVariable("step") String step,
      @RequestBody Map<String, Object> body) {

    String status = body == null ? null : asString(body.get("status"));
    if (status == null || status.isBlank()) {
      return ResponseEntity.badRequest().body(Map.of("error", "status is required"));
    }
    String error = body == null ? null : asString(body.get("error"));
    String details = body == null ? null : asString(body.get("details"));

    try {
      int n = steps.upsert(itemId, step, status, error, details);
      if (n == 0) {
        return ResponseEntity.status(500).body(Map.of("error", "upsert affected 0 rows"));
      }
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    // Chain promotion: transcode -> package. When the transcoder
    // finishes (status done, not_applicable, or skipped) we seed a
    // package=pending row so the packager pool picks the item up next.
    // Inserted only when no row exists yet — re-runs of the
    // transcoder on the same item must not overwrite an already-done
    // package row (the operator can Reset to re-do that). Failed
    // transcodes intentionally do NOT push the chain forward; the
    // operator triages first.
    if ("transcode".equals(step)
        && ("done".equals(status)
            || "not_applicable".equals(status)
            || "skipped".equals(status))) {
      try {
        steps.upsert(itemId, "package", "pending", null,
            "auto-promoted after transcode=" + status);
      } catch (Exception e) {
        // Best-effort: if the promotion fails we still return 200 for
        // the transcoder's upsert because the transcode row IS now
        // terminal. The janitor + a re-Migrate will recover.
        log.warn("upsertStep.chain_promote_failed item={} error={}",
            itemId, e.getMessage());
      }
    }
    return ResponseEntity.ok(Map.of("itemId", itemId, "step", step, "status", status));
  }

  private static String asString(Object o) { return o == null ? null : String.valueOf(o); }
}
