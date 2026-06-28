package com.nalet.katalog.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tier-1 full-text search across the catalog. Backed by Postgres
 * {@code tsvector} + {@code pg_trgm}; the H2 branch falls back to a simple
 * {@code ILIKE} so local dev keeps working.
 */
@RestController
@RequestMapping("/api/search")
public class SearchController {

  private final JdbcTemplate jdbc;

  @Value("${spring.datasource.platform:postgres}")
  private String platform;

  public SearchController(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @GetMapping("/items")
  public Map<String, Object> searchItems(
      @RequestParam(value = "q", required = false) String q,
      @RequestParam(value = "type", required = false) String type,
      @RequestParam(value = "genre", required = false) String genre,
      @RequestParam(value = "year", required = false) Integer year,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "offset", required = false) Integer offset) {

    int lim = limit == null || limit <= 0 || limit > 200 ? 50 : limit;
    int off = offset == null || offset < 0 ? 0 : offset;

    List<Map<String, Object>> rows;
    if (isPostgres()) {
      rows = postgresSearch(q, type, genre, year, lim, off);
    } else {
      rows = h2Search(q, type, genre, year, lim, off);
    }

    Map<String, Object> resp = new LinkedHashMap<>();
    resp.put("items", rows);
    resp.put("total", rows.size());
    resp.put("limit", lim);
    resp.put("offset", off);
    return resp;
  }

  private List<Map<String, Object>> postgresSearch(String q, String type, String genre, Integer year, int lim, int off) {
    StringBuilder sql = new StringBuilder(
        "SELECT id, type, title, year, rating, " +
        " CASE WHEN ? = '' OR ? IS NULL THEN 0 ELSE " +
        "   ts_rank_cd(search_vector, websearch_to_tsquery('simple', unaccent(?)))" +
        " END AS score " +
        " FROM com_nalet_katalog_items WHERE 1=1");
    List<Object> args = new ArrayList<>();
    args.add(q == null ? "" : q);
    args.add(q);
    args.add(q == null ? "" : q);

    if (q != null && !q.isBlank()) {
      sql.append(" AND (search_vector @@ websearch_to_tsquery('simple', unaccent(?))" +
          " OR unaccent(title) ILIKE ?)");
      args.add(q);
      args.add("%" + q + "%");
    }
    if (type != null && !type.isBlank()) { sql.append(" AND type = ?"); args.add(type); }
    if (year != null) { sql.append(" AND year = ?"); args.add(year); }
    if (genre != null && !genre.isBlank()) {
      sql.append(" AND EXISTS (SELECT 1 FROM com_nalet_katalog_itemgenres ig" +
          " JOIN com_nalet_katalog_genres g ON g.id = ig.genre_id" +
          " WHERE ig.item_id = com_nalet_katalog_items.id AND g.name ILIKE ?)");
      args.add(genre);
    }

    if (q != null && !q.isBlank()) {
      sql.append(" ORDER BY score DESC, similarity(unaccent(title), unaccent(?)) DESC, createdat DESC");
      args.add(q);
    } else {
      sql.append(" ORDER BY createdat DESC");
    }
    sql.append(" LIMIT ? OFFSET ?");
    args.add(lim); args.add(off);

    return jdbc.queryForList(sql.toString(), args.toArray());
  }

  private List<Map<String, Object>> h2Search(String q, String type, String genre, Integer year, int lim, int off) {
    StringBuilder sql = new StringBuilder(
        "SELECT id, type, title, year, rating, 0 AS score FROM com_nalet_katalog_items WHERE 1=1");
    List<Object> args = new ArrayList<>();
    if (q != null && !q.isBlank()) {
      sql.append(" AND LOWER(title) LIKE LOWER(?)");
      args.add("%" + q + "%");
    }
    if (type != null && !type.isBlank()) { sql.append(" AND type = ?"); args.add(type); }
    if (year != null) { sql.append(" AND year = ?"); args.add(year); }
    sql.append(" ORDER BY createdat DESC LIMIT ? OFFSET ?");
    args.add(lim); args.add(off);
    return jdbc.queryForList(sql.toString(), args.toArray());
  }

  private boolean isPostgres() {
    return platform != null && platform.toLowerCase().contains("postgres");
  }
}
