package com.nalet.katalog.web;

import java.util.List;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.TimeUnit;

/**
 * Serves catalogue artwork bytes (poster, backdrop) cached locally in the
 * database. Keeps the rendering path self-contained — no external CDN
 * dependency on TMDB once enrichment has populated bytes.
 */
@RestController
@RequestMapping("/api/artwork")
public class ArtworkController {

  private final JdbcTemplate jdbc;

  public ArtworkController(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @GetMapping("/{itemId}/{kind}")
  public ResponseEntity<byte[]> get(
      @PathVariable("itemId") String itemId,
      @PathVariable("kind") String kind) {

    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT contenttype, bytes FROM com_nalet_katalog_itemartworkdata WHERE item_id = ? AND kind = ?",
        itemId, kind);
    if (rows.isEmpty()) return ResponseEntity.notFound().build();
    Map<String, Object> row = rows.get(0);
    Object data = row.get("bytes");
    if (!(data instanceof byte[] bytes) || bytes.length == 0) {
      return ResponseEntity.notFound().build();
    }
    String contentType = String.valueOf(row.getOrDefault("contenttype", "image/jpeg"));
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(contentType))
        .cacheControl(CacheControl.maxAge(7, TimeUnit.DAYS).cachePublic())
        .body(bytes);
  }
}
