package com.nalet.katalog.chaptersdb;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Minimal ChaptersDB API client. ChaptersDB is a community chapter
 * database keyed by tvdbId / imdbId, with chapter entries that often
 * carry meaningful names ("Opening Credits", "End Credits", scene
 * titles) — exactly the input our classifier needs to map a chapter
 * to intro / credits / chapter kinds.
 *
 * API is anonymous read. We scope this client to the two operations
 * we actually need:
 *   1. search for a show by title  →  /api/shows/search?q=<title>
 *   2. fetch chapter sets for a movie  →  /api/chapters/by-show/<id>
 *
 * TV episode chapters are a follow-up: chaptersdb stores them per
 * episode and we'd need to S/E-match each one — out of scope here.
 *
 * Disabled by default. Set CHAPTERSDB_ENABLED=true to turn on.
 * Base URL is configurable via CHAPTERSDB_BASE_URL for self-hosted
 * mirrors, defaulting to https://chaptersdb.com.
 */
@Component
public class ChaptersDbClient {

  private static final Logger log = LoggerFactory.getLogger(ChaptersDbClient.class);

  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  private final ObjectMapper json = new ObjectMapper();
  private final boolean enabled;
  private final String baseUrl;

  public ChaptersDbClient(
      @Value("${chaptersdb.enabled:false}") boolean enabled,
      @Value("${chaptersdb.base-url:https://chaptersdb.com}") String baseUrl) {
    this.enabled = enabled;
    this.baseUrl = baseUrl.replaceAll("/+$", "");
  }

  public boolean isEnabled() { return enabled; }

  // ------------------------------------------------------------------ search
  /**
   * Find the chaptersdb show record best matching {@code title} + {@code year}
   * for {@code type} ("movie" or "tv"). Disambiguates same-titled shows by
   * year; falls back to the first match if no year match exists.
   */
  public Optional<Show> findShow(String title, Integer year, String type) {
    if (!enabled || title == null || title.isBlank()) return Optional.empty();
    String url = baseUrl + "/api/shows/search?q=" + enc(title);
    JsonNode body = getJson(url).orElse(null);
    if (body == null || !body.isArray() || body.isEmpty()) return Optional.empty();

    Show yearMatch = null;
    Show typeMatch = null;
    for (JsonNode n : body) {
      Show s = asShow(n);
      if (s == null) continue;
      if (type != null && !type.equalsIgnoreCase(s.type)) continue;
      if (typeMatch == null) typeMatch = s;
      if (year != null && year.toString().equals(s.year)) {
        yearMatch = s;
        break;
      }
    }
    return Optional.ofNullable(yearMatch != null ? yearMatch : typeMatch);
  }

  // ------------------------------------------------------------------ chapters
  /**
   * Movie chapters live under /api/chapters/by-show/<showId>. The
   * response is a list of chapter <em>sets</em> — different uploaders
   * (DVD, Blu-ray, custom). We return the first set sorted by uploader
   * recency / popularity isn't exposed, so the first hit wins.
   */
  public List<ChapterEntry> getMovieChapters(String showId) {
    if (!enabled || showId == null) return List.of();
    String url = baseUrl + "/api/chapters/by-show/" + showId;
    JsonNode body = getJson(url).orElse(null);
    if (body == null || !body.isArray() || body.isEmpty()) return List.of();

    JsonNode set = body.get(0);
    JsonNode entries = set.path("entries");
    if (!entries.isArray()) return List.of();
    List<ChapterEntry> out = new ArrayList<>(entries.size());
    for (JsonNode e : entries) {
      Long ms = parseTimestampMs(e.path("time").asText(null));
      String name = e.path("name").asText(null);
      if (ms == null) continue;
      out.add(new ChapterEntry(ms, name));
    }
    out.sort((a, b) -> Long.compare(a.startMs, b.startMs));
    return out;
  }

  // ------------------------------------------------------------------ types
  public static class Show {
    public String id;
    public String slug;
    public String title;
    public String type;       // "movie" | "tv"
    public String year;
    public String tvdbId;
    public String imdbId;
  }

  public static class ChapterEntry {
    public final long startMs;
    public final String name;
    public ChapterEntry(long startMs, String name) { this.startMs = startMs; this.name = name; }
  }

  // ------------------------------------------------------------------ helpers
  private Optional<JsonNode> getJson(String url) {
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(15))
          .header("Accept", "application/json")
          .GET().build();
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (resp.statusCode() == 200) return Optional.of(json.readTree(resp.body()));
      log.debug("chaptersdb: {} returned {}", url, resp.statusCode());
      return Optional.empty();
    } catch (java.io.IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      log.debug("chaptersdb: {} failed: {}", url, e.getMessage());
      return Optional.empty();
    }
  }

  private static Show asShow(JsonNode n) {
    if (n == null || n.isMissingNode()) return null;
    Show s = new Show();
    s.id     = n.path("id").asText(null);
    s.slug   = n.path("slug").asText(null);
    s.title  = n.path("title").asText(null);
    s.type   = n.path("type").asText(null);
    s.year   = n.path("year").asText(null);
    s.tvdbId = n.path("tvdbId").asText(null);
    s.imdbId = n.path("imdbId").asText(null);
    return s.id == null ? null : s;
  }

  /** Parse "HH:MM:SS.mmm" → total milliseconds. */
  private static Long parseTimestampMs(String ts) {
    if (ts == null) return null;
    try {
      String[] parts = ts.split(":");
      if (parts.length != 3) return null;
      int hours   = Integer.parseInt(parts[0]);
      int minutes = Integer.parseInt(parts[1]);
      double seconds = Double.parseDouble(parts[2]);
      return (long) (hours * 3_600_000L + minutes * 60_000L + seconds * 1000L);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }
}
