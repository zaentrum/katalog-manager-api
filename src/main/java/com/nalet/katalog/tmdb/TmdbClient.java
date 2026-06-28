package com.nalet.katalog.tmdb;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Minimal TMDB v3 API client. Covers just the surface area we actually need:
 *   - search a movie by title (+ optional year)
 *   - fetch full movie details (overview, genres, runtime, rating)
 *   - fetch credits (director + top-billed cast)
 *   - fetch image URLs (poster + backdrop)
 *
 * The API key is read from the env var TMDB_API_KEY. If it's unset the client
 * is disabled and all calls return Optional.empty() — callers stay correct,
 * enrichment just becomes a no-op until the key is provisioned.
 */
@Component
public class TmdbClient {

  private static final Logger log = LoggerFactory.getLogger(TmdbClient.class);
  private static final String API_BASE  = "https://api.themoviedb.org/3";
  private static final String IMAGE_BASE = "https://image.tmdb.org/t/p";

  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();
  private final ObjectMapper json = new ObjectMapper();

  @Value("${tmdb.api-key:}")
  private String apiKey;

  @Value("${tmdb.language:en-US}")
  private String language;

  public boolean isEnabled() {
    return apiKey != null && !apiKey.isBlank();
  }

  /** Search for a movie by title and optional year. Returns the first hit's TMDB id.
   *  Falls back to a year-less search when a year-filtered query returns no results —
   *  cheap insurance against year extraction picking up a franchise number ("Blade
   *  Runner 2049") or a file labelled with a re-release year. */
  public Optional<Long> searchMovie(String title, Integer year) {
    if (!isEnabled() || title == null || title.isBlank()) {
      return Optional.empty();
    }
    Optional<Long> first = searchMovieOnce(title, year);
    if (first.isPresent() || year == null) return first;
    log.debug("tmdb: retrying '{}' without year filter (was {})", title, year);
    return searchMovieOnce(title, null);
  }

  private Optional<Long> searchMovieOnce(String title, Integer year) {
    String url = API_BASE + "/search/movie?language=" + enc(language)
        + "&query=" + enc(title)
        + (year == null ? "" : "&year=" + year);
    JsonNode body = getJson(url).orElse(null);
    if (body == null) return Optional.empty();
    JsonNode results = body.path("results");
    if (!results.isArray() || results.isEmpty()) {
      log.debug("tmdb: no match for '{}' ({})", title, year);
      return Optional.empty();
    }
    long id = results.get(0).path("id").asLong(0);
    return id > 0 ? Optional.of(id) : Optional.empty();
  }

  /** Fetch full movie details. */
  public Optional<TmdbMovie> getMovie(long tmdbId) {
    if (!isEnabled()) return Optional.empty();
    String url = API_BASE + "/movie/" + tmdbId + "?language=" + enc(language);
    return getJson(url).map(TmdbClient::asMovie);
  }

  /** Fetch credits for a movie. */
  public Optional<TmdbCredits> getCredits(long tmdbId) {
    if (!isEnabled()) return Optional.empty();
    String url = API_BASE + "/movie/" + tmdbId + "/credits?language=" + enc(language);
    return getJson(url).map(TmdbClient::asCredits);
  }

  /** Search for a TV show by title and optional year. Returns the first hit's TMDB id.
   *  Same year-less fallback as {@link #searchMovie}. */
  public Optional<Long> searchTv(String title, Integer year) {
    if (!isEnabled() || title == null || title.isBlank()) {
      return Optional.empty();
    }
    Optional<Long> first = searchTvOnce(title, year);
    if (first.isPresent() || year == null) return first;
    log.debug("tmdb tv: retrying '{}' without year filter (was {})", title, year);
    return searchTvOnce(title, null);
  }

  private Optional<Long> searchTvOnce(String title, Integer year) {
    String url = API_BASE + "/search/tv?language=" + enc(language)
        + "&query=" + enc(title)
        + (year == null ? "" : "&first_air_date_year=" + year);
    JsonNode body = getJson(url).orElse(null);
    if (body == null) return Optional.empty();
    JsonNode results = body.path("results");
    if (!results.isArray() || results.isEmpty()) {
      log.debug("tmdb tv: no match for '{}' ({})", title, year);
      return Optional.empty();
    }
    long id = results.get(0).path("id").asLong(0);
    return id > 0 ? Optional.of(id) : Optional.empty();
  }

  /** Fetch full TV show details. */
  public Optional<TmdbTv> getTv(long tmdbId) {
    if (!isEnabled()) return Optional.empty();
    String url = API_BASE + "/tv/" + tmdbId + "?language=" + enc(language);
    return getJson(url).map(TmdbClient::asTv);
  }

  /** Fetch TV credits (aggregate top-billed cast across all seasons). */
  public Optional<TmdbCredits> getTvCredits(long tmdbId) {
    if (!isEnabled()) return Optional.empty();
    String url = API_BASE + "/tv/" + tmdbId + "/credits?language=" + enc(language);
    return getJson(url).map(TmdbClient::asCredits);
  }

  /**
   * Fetch a single episode's details. TMDB exposes name + overview +
   * runtime + air_date + still_path at this endpoint. Used by the
   * per-episode enrichment pass that walks the show's child items.
   */
  public Optional<TmdbEpisode> getTvEpisode(long tmdbId, int season, int episode) {
    if (!isEnabled()) return Optional.empty();
    String url = API_BASE + "/tv/" + tmdbId + "/season/" + season + "/episode/" + episode
        + "?language=" + enc(language);
    return getJson(url).map(TmdbClient::asEpisode);
  }

  public static class TmdbEpisode {
    public long id;
    public String name;
    public String overview;
    public String airDate;        // YYYY-MM-DD
    public int    runtime;        // minutes; 0 when TMDB doesn't have it
    public double voteAverage;
    public String stillPath;      // /xxx.jpg — feed through imageUrl()
    public int    seasonNumber;
    public int    episodeNumber;
  }

  private static TmdbEpisode asEpisode(JsonNode n) {
    TmdbEpisode e = new TmdbEpisode();
    e.id            = n.path("id").asLong(0);
    e.name          = n.path("name").asText(null);
    e.overview      = n.path("overview").asText(null);
    e.airDate       = n.path("air_date").asText(null);
    e.runtime       = n.path("runtime").asInt(0);
    e.voteAverage   = n.path("vote_average").asDouble(0.0);
    e.stillPath     = n.path("still_path").asText(null);
    e.seasonNumber  = n.path("season_number").asInt(0);
    e.episodeNumber = n.path("episode_number").asInt(0);
    return e;
  }

  /** Build the absolute image URL for a poster/backdrop path returned by TMDB. */
  public String imageUrl(String path, String size) {
    if (path == null || path.isBlank()) return null;
    String sz = (size == null || size.isBlank()) ? "original" : size;
    return IMAGE_BASE + "/" + sz + path;
  }

  /** Fetch image bytes (raw). */
  public Optional<byte[]> fetchImage(String absoluteUrl) {
    if (absoluteUrl == null || absoluteUrl.isBlank()) return Optional.empty();
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(absoluteUrl))
          .timeout(Duration.ofSeconds(30))
          .GET().build();
      HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
      if (resp.statusCode() == 200) return Optional.of(resp.body());
      log.warn("tmdb image {} returned {}", absoluteUrl, resp.statusCode());
    } catch (Exception e) {
      log.warn("tmdb image fetch failed: {}", e.getMessage());
    }
    return Optional.empty();
  }

  private Optional<JsonNode> getJson(String url) {
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(15))
          .header("Accept", "application/json")
          .header("Authorization", "Bearer " + apiKey)
          .GET().build();
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (resp.statusCode() == 200) {
        return Optional.of(json.readTree(resp.body()));
      }
      log.warn("tmdb {} -> {}", redact(url), resp.statusCode());
    } catch (Exception e) {
      log.warn("tmdb call failed: {}", e.getMessage());
    }
    return Optional.empty();
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  private static String redact(String url) {
    // Auth is now sent via Authorization: Bearer header, so the URL has no
    // secret to redact, but keep the helper for log-call consistency.
    return url;
  }

  private static TmdbMovie asMovie(JsonNode n) {
    TmdbMovie m = new TmdbMovie();
    m.id = n.path("id").asLong(0);
    m.title = n.path("title").asText(null);
    m.originalTitle = n.path("original_title").asText(null);
    m.tagline = n.path("tagline").asText(null);
    m.overview = n.path("overview").asText(null);
    m.releaseDate = n.path("release_date").asText(null);
    m.runtime = n.path("runtime").asInt(0);
    m.voteAverage = n.path("vote_average").asDouble(0.0);
    m.posterPath = n.path("poster_path").asText(null);
    m.backdropPath = n.path("backdrop_path").asText(null);
    m.imdbId = n.path("imdb_id").asText(null);

    List<String> genres = new ArrayList<>();
    JsonNode gs = n.path("genres");
    if (gs.isArray()) for (JsonNode g : gs) {
      String name = g.path("name").asText(null);
      if (name != null && !name.isBlank()) genres.add(name);
    }
    m.genres = genres;
    return m;
  }

  private static TmdbCredits asCredits(JsonNode n) {
    TmdbCredits c = new TmdbCredits();
    c.cast = new ArrayList<>();
    c.crew = new ArrayList<>();
    JsonNode cast = n.path("cast");
    if (cast.isArray()) {
      int i = 0;
      for (JsonNode p : cast) {
        if (i++ >= 12) break;
        c.cast.add(p.path("name").asText());
      }
    }
    JsonNode crew = n.path("crew");
    if (crew.isArray()) {
      for (JsonNode p : crew) {
        if ("Director".equalsIgnoreCase(p.path("job").asText())) {
          c.crew.add(p.path("name").asText());
        }
      }
    }
    return c;
  }

  public static class TmdbMovie {
    public long id;
    public String title;
    public String originalTitle;
    public String tagline;
    public String overview;
    public String releaseDate;
    public int runtime;
    public double voteAverage;
    public String posterPath;
    public String backdropPath;
    public String imdbId;
    public List<String> genres = Collections.emptyList();
  }

  public static class TmdbTv {
    public long id;
    public String name;
    public String originalName;
    public String tagline;
    public String overview;
    public String firstAirDate;
    public int episodeRunTime; // first entry from episode_run_time array
    public double voteAverage;
    public String posterPath;
    public String backdropPath;
    public List<String> genres = Collections.emptyList();
  }

  private static TmdbTv asTv(JsonNode n) {
    TmdbTv t = new TmdbTv();
    t.id = n.path("id").asLong(0);
    t.name = n.path("name").asText(null);
    t.originalName = n.path("original_name").asText(null);
    t.tagline = n.path("tagline").asText(null);
    t.overview = n.path("overview").asText(null);
    t.firstAirDate = n.path("first_air_date").asText(null);
    JsonNode runtimes = n.path("episode_run_time");
    t.episodeRunTime = (runtimes.isArray() && !runtimes.isEmpty()) ? runtimes.get(0).asInt(0) : 0;
    t.voteAverage = n.path("vote_average").asDouble(0.0);
    t.posterPath = n.path("poster_path").asText(null);
    t.backdropPath = n.path("backdrop_path").asText(null);
    List<String> genres = new ArrayList<>();
    JsonNode gs = n.path("genres");
    if (gs.isArray()) for (JsonNode g : gs) {
      String name = g.path("name").asText(null);
      if (name != null && !name.isBlank()) genres.add(name);
    }
    t.genres = genres;
    return t;
  }

  public static class TmdbCredits {
    public List<String> cast;
    public List<String> crew; // directors only in MVP
  }

  // ----------------------------------------------------------------- trailers
  /**
   * Fetch the TMDB videos list for a movie / show and filter to the
   * trailers (and teasers) hosted on YouTube or Vimeo. Returned in TMDB's
   * own ordering, which roughly tracks recency. Bitmap-only or audio-only
   * sites are dropped; the goal is something a yt-dlp crawler can later
   * download.
   */
  public List<TmdbVideo> getMovieVideos(long tmdbId) {
    return getVideos("/movie/" + tmdbId + "/videos");
  }

  public List<TmdbVideo> getTvVideos(long tmdbId) {
    return getVideos("/tv/" + tmdbId + "/videos");
  }

  private List<TmdbVideo> getVideos(String pathSuffix) {
    if (!isEnabled()) return List.of();
    String url = API_BASE + pathSuffix + "?language=" + enc(language);
    JsonNode body = getJson(url).orElse(null);
    if (body == null) return List.of();
    JsonNode results = body.path("results");
    if (!results.isArray()) return List.of();
    List<TmdbVideo> out = new ArrayList<>();
    for (JsonNode v : results) {
      String type = v.path("type").asText("");
      String site = v.path("site").asText("");
      if (!"Trailer".equalsIgnoreCase(type) && !"Teaser".equalsIgnoreCase(type)) continue;
      if (!"YouTube".equalsIgnoreCase(site) && !"Vimeo".equalsIgnoreCase(site)) continue;
      TmdbVideo tv = new TmdbVideo();
      tv.externalId = v.path("key").asText(null);
      tv.site       = site;
      tv.name       = v.path("name").asText(null);
      tv.publishedAt = v.path("published_at").asText(null);
      if (tv.externalId == null || tv.externalId.isBlank()) continue;
      tv.url = "YouTube".equalsIgnoreCase(site)
          ? "https://www.youtube.com/watch?v=" + tv.externalId
          : "https://vimeo.com/" + tv.externalId;
      out.add(tv);
    }
    return out;
  }

  public static class TmdbVideo {
    public String externalId;   // YouTube video id, Vimeo numeric id, etc.
    public String site;         // "YouTube" | "Vimeo"
    public String url;          // canonical playback URL
    public String name;         // e.g. "Official Trailer #1"
    public String publishedAt;  // ISO 8601 timestamp string
  }
}
