package com.nalet.katalog.web;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nalet.katalog.tmdb.EnrichmentService;
import com.nalet.katalog.tmdb.TmdbClient;

@RestController
@RequestMapping("/api/enrich")
public class EnrichmentController {

  private static final Logger log = LoggerFactory.getLogger(EnrichmentController.class);

  private final EnrichmentService service;
  private final TmdbClient tmdb;
  private final JdbcTemplate jdbc;
  private final ExecutorService bg;

  public EnrichmentController(EnrichmentService service, TmdbClient tmdb, JdbcTemplate jdbc) {
    this.service = service;
    this.tmdb = tmdb;
    this.jdbc = jdbc;
    this.bg = Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "katalog-enrich");
      t.setDaemon(true);
      return t;
    });
  }

  @GetMapping("/status")
  public Map<String, Object> status() {
    Map<String,Object> r = new LinkedHashMap<>();
    r.put("tmdbEnabled", tmdb.isEnabled());
    return r;
  }

  /** Synchronously enrich one item by id. */
  @PostMapping("/items/{id}")
  public ResponseEntity<Map<String, Object>> enrichItem(@PathVariable("id") String id) {
    EnrichmentService.Result r = service.enrichOne(id);
    return ResponseEntity.ok(r.toMap());
  }

  /**
   * Kick off a background sweep of up to {@code limit} pending items.
   * Optional {@code type=movie|series} narrows the sweep; default = both.
   */
  @PostMapping("/pending")
  public ResponseEntity<Map<String, Object>> enrichPending(
      @RequestParam(value = "limit", defaultValue = "50") int limit,
      @RequestParam(value = "type", required = false) String type) {
    int lim = limit <= 0 || limit > 1000 ? 50 : limit;
    String typeFilter = (type == null || type.isBlank()) ? null : type;
    Map<String, Object> resp = new LinkedHashMap<>();
    resp.put("queued", lim);
    resp.put("type", typeFilter == null ? "movie+series" : typeFilter);
    bg.submit(() -> {
      try {
        EnrichmentService.BulkResult r = service.enrichPending(lim, typeFilter);
        log.info("enrich pending: type={} considered={} enriched={} failed={}",
            typeFilter == null ? "movie+series" : typeFilter,
            r.itemsConsidered, r.itemsEnriched, r.itemsFailed);
      } catch (Exception e) {
        log.error("enrich pending failed", e);
      }
    });
    return ResponseEntity.accepted().body(resp);
  }

  /**
   * One-shot backfill: clone every episode's {@code kind='poster'} artwork
   * row into a {@code kind='backdrop'} row. TMDB ships a single 16:9
   * still per episode, which earlier enrichment runs persisted only as
   * {@code poster}; chino-web's EpisodesList thumbnail reads
   * {@code backdropUrl} so those episodes render as broken images.
   * Idempotent — skips items that already have a backdrop row.
   * Returns the count of rows inserted.
   */
  @PostMapping("/backfill-episode-backdrops")
  public ResponseEntity<Map<String, Object>> backfillEpisodeBackdrops() {
    // ItemArtworkData is cuid-only (no managed mixin), so the table has
    // only id / item_id / kind / contenttype / bytes / fetchedat.
    // gen_random_uuid() rather than a substring-tweak of the poster id —
    // the latter collides when two source poster ids happen to share the
    // first 24 chars + differ only in the swapped slot.
    int bytesInserted = jdbc.update(
        "INSERT INTO com_nalet_katalog_itemartworkdata " +
        "  (id, item_id, kind, contenttype, bytes, fetchedat) " +
        "SELECT gen_random_uuid()::text, p.item_id, 'backdrop', " +
        "       p.contenttype, p.bytes, p.fetchedat " +
        "FROM com_nalet_katalog_itemartworkdata p " +
        "JOIN com_nalet_katalog_items i ON i.id = p.item_id " +
        "WHERE p.kind = 'poster' AND i.type = 'episode' " +
        "  AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemartworkdata b " +
        "                  WHERE b.item_id = p.item_id AND b.kind = 'backdrop')");
    int urlsInserted = jdbc.update(
        "INSERT INTO com_nalet_katalog_itemartwork (id, item_id, kind, url) " +
        "SELECT gen_random_uuid()::text, a.item_id, 'backdrop', a.url " +
        "FROM com_nalet_katalog_itemartwork a " +
        "JOIN com_nalet_katalog_items i ON i.id = a.item_id " +
        "WHERE a.kind = 'poster' AND i.type = 'episode' " +
        "  AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemartwork b " +
        "                  WHERE b.item_id = a.item_id AND b.kind = 'backdrop')");
    log.info("backfill-episode-backdrops: data_rows={} url_rows={}", bytesInserted, urlsInserted);
    return ResponseEntity.ok(Map.of("artworkData", bytesInserted, "artwork", urlsInserted));
  }

  /**
   * Reset every {@code skipped} tmdb step (= TMDB previously returned
   * "not found") back to {@code pending} so the next
   * {@code /api/enrich/pending} sweep retries them. Use after improving
   * the title-normalisation logic, or when a TMDB outage previously
   * caused mass not-founds. Optional {@code type} narrows the reset.
   */
  @PostMapping("/retry-not-found")
  public ResponseEntity<Map<String, Object>> retryNotFound(
      @RequestParam(value = "type", required = false) String type) {
    int n;
    if (type == null || type.isBlank()) {
      n = jdbc.update(
          "UPDATE com_nalet_katalog_itemprocessingsteps SET " +
          "  status = 'pending', startedat = NULL, finishedat = NULL, error = NULL, " +
          "  modifiedat = now() " +
          "WHERE step = 'tmdb' AND status = 'skipped'");
    } else {
      n = jdbc.update(
          "UPDATE com_nalet_katalog_itemprocessingsteps s SET " +
          "  status = 'pending', startedat = NULL, finishedat = NULL, error = NULL, " +
          "  modifiedat = now() " +
          "FROM com_nalet_katalog_items i " +
          "WHERE s.step = 'tmdb' AND s.status = 'skipped' " +
          "  AND s.item_id = i.id AND i.type = ?",
          type);
    }
    log.info("enrich retry-not-found: type={} reset={}", type == null ? "*" : type, n);
    return ResponseEntity.ok(Map.of("reset", n, "type", type == null ? "*" : type));
  }
}
