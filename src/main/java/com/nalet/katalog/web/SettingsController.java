package com.nalet.katalog.web;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only HTTP surface for the global settings the worker pods need
 * (packager language whitelist, anime fallback, Validate small-file
 * threshold). The CAP-generated OData entity at
 * {@code /odata/v4/katalog-admin/Settings} carries CRUD for the Fiori
 * Settings tile; this controller exists so the workers can pull the
 * values with a single cheap GET without learning OData.
 *
 * <p>Workers cache the response for ~5 minutes — long enough to avoid
 * hammering the DB on every claim cycle, short enough that an
 * operator's edit in the Fiori form is visible to a freshly-claimed
 * item within one cycle of the next claim.
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

  private final JdbcTemplate jdbc;

  public SettingsController(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Return every setting as a map keyed by `key`. Each value is a
   * {@code {valueText, valueType}} object so a caller can pick the
   * right parsing path without a second round trip. Inactive /
   * unknown keys are simply absent — the caller falls back to a
   * compile-time default.
   */
  @GetMapping
  public Map<String, Object> list() {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT key, valueText, valueType FROM com_nalet_katalog_settings");
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map<String, Object> r : rows) {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("valueText", r.get("valueText"));
      entry.put("valueType", r.get("valueType"));
      out.put((String) r.get("key"), entry);
    }
    return out;
  }

  /**
   * Helper for in-process Java consumers (ItemActionsController's
   * Validate logic). Returns the value of one key as a trimmed string,
   * or {@code null} if the row doesn't exist. Callers handle their own
   * type coercion + defaults.
   */
  public String getOrNull(String key) {
    List<String> hits = jdbc.queryForList(
        "SELECT valueText FROM com_nalet_katalog_settings WHERE key = ?",
        String.class, key);
    return hits.isEmpty() ? null : hits.get(0);
  }

  /** Comma-separated list helper. Returns lowercased, trimmed tokens
   *  with empty entries dropped. An unset key returns an empty list —
   *  the caller decides if that means "no filter" or "use defaults". */
  public List<String> getCsv(String key) {
    String raw = getOrNull(key);
    if (raw == null || raw.isBlank()) return List.of();
    return Arrays.stream(raw.split(","))
        .map(String::trim).map(String::toLowerCase)
        .filter(s -> !s.isEmpty())
        .toList();
  }

  /** Integer helper with a fallback. Bad / missing values quietly
   *  return {@code fallback} — operator-facing controls should never
   *  500 because someone typed "five" in the form. */
  public int getInt(String key, int fallback) {
    String raw = getOrNull(key);
    if (raw == null) return fallback;
    try { return Integer.parseInt(raw.trim()); }
    catch (NumberFormatException e) { return fallback; }
  }

  /** Boolean helper. Treats "true" / "1" / "yes" (case-insensitive)
   *  as true; anything else (incl. null) as {@code fallback}. */
  public boolean getBool(String key, boolean fallback) {
    String raw = getOrNull(key);
    if (raw == null) return fallback;
    String v = raw.trim().toLowerCase();
    if (v.equals("true") || v.equals("1") || v.equals("yes")) return true;
    if (v.equals("false") || v.equals("0") || v.equals("no")) return false;
    return fallback;
  }
}
