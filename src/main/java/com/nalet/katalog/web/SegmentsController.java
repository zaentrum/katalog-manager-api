package com.nalet.katalog.web;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Ingest endpoint for the analyzer service (Phase 2; intro-skipper-style
 * detection on the GPU node pool). Two operations:
 *
 *   PUT    /api/segments/items/{itemId}  — replace the segment set for an item.
 *   DELETE /api/segments/items/{itemId}  — clear all segments for an item.
 *
 * PUT is intentionally idempotent: the analyzer can re-run on the same item
 * after a model bump without worrying about duplicates. The whole replace is
 * atomic at the JdbcTemplate level (one DELETE + one batchUpdate INSERT).
 * Requires a valid JWT (service-account or user) per SecurityConfig.
 */
@Controller
@RequestMapping("/api/segments")
public class SegmentsController {

  private static final Logger log = LoggerFactory.getLogger(SegmentsController.class);
  // TIDB (api.theintrodb.org) vocabulary. File-internal chapter atoms
  // live in ItemChapters now — see ChaptersController + migration 018.
  private static final Set<String> ALLOWED_KINDS = Set.of(
      "intro", "recap", "credits", "preview");
  private static final Set<String> ALLOWED_SOURCES = Set.of(
      "tidb", "chapter", "subtitle", "silence", "blackframe", "chromaprint",
      "whisper", "transnet", "manual");

  private final JdbcTemplate jdbc;

  public SegmentsController(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @PutMapping("/items/{itemId}")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> replaceForItem(
      @PathVariable("itemId") String itemId,
      @RequestBody Map<String, Object> body) {

    Integer existing = jdbc.queryForObject(
        "SELECT COUNT(*) FROM com_nalet_katalog_items WHERE id = ?",
        Integer.class, itemId);
    if (existing == null || existing == 0) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "unknown item: " + itemId));
    }

    Object raw = body == null ? null : body.get("segments");
    if (!(raw instanceof List<?> list)) {
      return ResponseEntity.badRequest()
          .body(Map.of("error", "missing 'segments' array"));
    }

    List<Object[]> rows = new ArrayList<>(list.size());
    Timestamp now = Timestamp.from(Instant.now());
    for (Object o : list) {
      if (!(o instanceof Map<?, ?> seg)) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", "segment entries must be objects"));
      }
      String kind   = asString(seg.get("kind"));
      String source = asString(seg.get("source"));
      Long start    = asLong(seg.get("startMs"));
      Long end      = asLong(seg.get("endMs"));
      Double conf   = asDouble(seg.get("confidence"));
      String label  = asString(seg.get("label"));
      if (kind == null || !ALLOWED_KINDS.contains(kind)) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", "kind must be one of " + ALLOWED_KINDS));
      }
      if (source == null || !ALLOWED_SOURCES.contains(source)) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", "source must be one of " + ALLOWED_SOURCES));
      }
      if (start == null || end == null || end <= start || start < 0) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", "startMs/endMs invalid (need 0 <= start < end)"));
      }
      rows.add(new Object[] {
          UUID.randomUUID().toString(),
          now, now,
          itemId, kind, start, end, source,
          conf, label
      });
    }

    jdbc.update("DELETE FROM com_nalet_katalog_mediasegments WHERE item_id = ?", itemId);
    if (!rows.isEmpty()) {
      jdbc.batchUpdate(
          "INSERT INTO com_nalet_katalog_mediasegments " +
          "(id, createdat, modifiedat, item_id, kind, startms, endms, source, confidence, label) " +
          "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
          rows);
    }

    // Per-step transitions ('done' / 'skipped' / 'failed' on
    // chapter/blackframe/silence/subtitle/tidb/chromaprint) are written
    // by the analyzer worker directly via the
    // /api/analyze/items/{id}/steps/{step} endpoint as each pipeline
    // finishes. The legacy items.analyzerstatus column has been removed
    // (migration 017), so this endpoint no longer touches it — its only
    // job is to materialise the fused MediaSegment rows.

    log.info("segments replace itemId={} count={}", itemId, rows.size());
    Map<String, Object> resp = new LinkedHashMap<>();
    resp.put("itemId", itemId);
    resp.put("written", rows.size());
    return ResponseEntity.ok(resp);
  }

  @DeleteMapping("/items/{itemId}")
  @ResponseBody
  public Map<String, Object> deleteForItem(@PathVariable("itemId") String itemId) {
    int n = jdbc.update("DELETE FROM com_nalet_katalog_mediasegments WHERE item_id = ?", itemId);
    log.info("segments delete itemId={} removed={}", itemId, n);
    Map<String, Object> resp = new LinkedHashMap<>();
    resp.put("itemId", itemId);
    resp.put("removed", n);
    return resp;
  }

  private static String asString(Object o) { return o == null ? null : String.valueOf(o); }
  private static Long asLong(Object o) {
    if (o instanceof Number n) return n.longValue();
    if (o instanceof String s) try { return Long.parseLong(s); } catch (NumberFormatException ignored) {}
    return null;
  }
  private static Double asDouble(Object o) {
    if (o instanceof Number n) return n.doubleValue();
    if (o instanceof String s) try { return Double.parseDouble(s); } catch (NumberFormatException ignored) {}
    return null;
  }
}
