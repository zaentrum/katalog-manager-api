package com.nalet.katalog.web;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Ingest endpoint for file-internal chapter atoms (ffprobe-extracted
 * "Cold Open" / "Act 1" / "Tag" markers from the MKV/MP4 container).
 * Sibling to SegmentsController: chapters are descriptive, non-skippable,
 * and live outside the TIDB-aligned MediaSegments vocabulary — see
 * migration 018 for the split rationale.
 *
 *   PUT    /api/chapters/items/{itemId}  — replace the chapter set for an item.
 *   DELETE /api/chapters/items/{itemId}  — clear all chapters for an item.
 *
 * Like the segments endpoint this is idempotent (DELETE-then-batch-INSERT)
 * so the analyzer can re-run without worrying about duplicates.
 */
@Controller
@RequestMapping("/api/chapters")
public class ChaptersController {

  private static final Logger log = LoggerFactory.getLogger(ChaptersController.class);

  private final JdbcTemplate jdbc;

  public ChaptersController(JdbcTemplate jdbc) {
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

    Object raw = body == null ? null : body.get("chapters");
    if (!(raw instanceof List<?> list)) {
      return ResponseEntity.badRequest()
          .body(Map.of("error", "missing 'chapters' array"));
    }

    List<Object[]> rows = new ArrayList<>(list.size());
    Timestamp now = Timestamp.from(Instant.now());
    int ordinal = 0;
    for (Object o : list) {
      if (!(o instanceof Map<?, ?> ch)) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", "chapter entries must be objects"));
      }
      Long start  = asLong(ch.get("startMs"));
      Long end    = asLong(ch.get("endMs"));
      String title = asString(ch.get("title"));
      Integer ord = asInt(ch.get("ordinal"));
      if (start == null || end == null || end <= start || start < 0) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", "startMs/endMs invalid (need 0 <= start < end)"));
      }
      ordinal++;
      rows.add(new Object[] {
          UUID.randomUUID().toString(),
          now, now,
          itemId, start, end,
          // Title and ordinal are optional; if the client doesn't supply
          // ordinal, fall back to the position in the array. This
          // matches the migration-018 backfill which used row_number().
          title == null || title.isBlank() ? null : title,
          ord != null ? ord : ordinal
      });
    }

    jdbc.update("DELETE FROM com_nalet_katalog_itemchapters WHERE item_id = ?", itemId);
    if (!rows.isEmpty()) {
      jdbc.batchUpdate(
          "INSERT INTO com_nalet_katalog_itemchapters " +
          "(id, createdat, modifiedat, item_id, startms, endms, title, ordinal) " +
          "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
          rows);
    }

    log.info("chapters replace itemId={} count={}", itemId, rows.size());
    Map<String, Object> resp = new LinkedHashMap<>();
    resp.put("itemId", itemId);
    resp.put("written", rows.size());
    return ResponseEntity.ok(resp);
  }

  @DeleteMapping("/items/{itemId}")
  @ResponseBody
  public Map<String, Object> deleteForItem(@PathVariable("itemId") String itemId) {
    int n = jdbc.update("DELETE FROM com_nalet_katalog_itemchapters WHERE item_id = ?", itemId);
    log.info("chapters delete itemId={} removed={}", itemId, n);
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
  private static Integer asInt(Object o) {
    if (o instanceof Number n) return n.intValue();
    if (o instanceof String s) try { return Integer.parseInt(s); } catch (NumberFormatException ignored) {}
    return null;
  }
}
