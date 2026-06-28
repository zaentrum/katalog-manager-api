package com.nalet.katalog.web;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Subtitle sidecars discovered by NfsScanner. Two endpoints:
 *   GET /api/subtitles/items/{itemId} — JSON list of available tracks
 *   GET /api/subtitles/{subId}        — serve the track as text/vtt
 *
 * The serve endpoint converts SRT to WebVTT on the fly because browsers
 * only accept VTT in <track src>. VTT files pass through unchanged.
 */
@Controller
@RequestMapping("/api/subtitles")
public class SubtitlesController {

  private static final Logger log = LoggerFactory.getLogger(SubtitlesController.class);
  private final JdbcTemplate jdbc;

  public SubtitlesController(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @GetMapping("/items/{itemId}")
  @ResponseBody
  public Map<String, Object> listForItem(@PathVariable("itemId") String itemId) {
    List<Map<String, Object>> rows;
    try {
      rows = jdbc.queryForList(
          "SELECT id, format, lang, label, isdefault " +
          "FROM com_nalet_katalog_subtitleassets WHERE item_id = ? " +
          "ORDER BY isdefault DESC, label ASC",
          itemId);
    } catch (org.springframework.dao.DataAccessException e) {
      // Table may not exist yet (migration not yet applied) — return empty
      // list so the player just hides the captions menu.
      log.debug("subtitles list query failed for {}: {}", itemId, e.getMessage());
      Map<String, Object> empty = new LinkedHashMap<>();
      empty.put("subtitles", List.of());
      return empty;
    }
    List<Map<String, Object>> out = new ArrayList<>(rows.size());
    for (Map<String, Object> r : rows) {
      Map<String, Object> sub = new LinkedHashMap<>();
      String id = String.valueOf(r.get("id"));
      sub.put("id", id);
      sub.put("lang", r.get("lang"));
      sub.put("label", r.get("label"));
      // Clients use `format` to pick the right renderer: text formats
      // (webvtt, srt) go through the native <track>/ExoPlayer text
      // pipeline; bitmap formats (pgs, vobsub, dvb) need an image
      // overlay (Media3's PgsDecoder on Android, libpgs-js on web,
      // a Swift CALayer on iOS).
      Object format = r.get("format");
      if (format != null) sub.put("format", format);
      sub.put("url", "/api/subtitles/" + id);
      Object def = r.get("isdefault");
      if (def instanceof Boolean b && b) sub.put("default", true);
      out.add(sub);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("subtitles", out);
    return body;
  }

  @GetMapping("/{subId}")
  public void serve(@PathVariable("subId") String subId, HttpServletResponse response) throws IOException {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT path, format FROM com_nalet_katalog_subtitleassets WHERE id = ? LIMIT 1",
        subId);
    if (rows.isEmpty()) {
      response.sendError(HttpStatus.NOT_FOUND.value(), "unknown subtitle");
      return;
    }
    Path path = Paths.get(String.valueOf(rows.get(0).get("path")));
    if (!Files.exists(path) || !Files.isReadable(path)) {
      log.warn("subtitles: missing file {}", path);
      response.sendError(HttpStatus.NOT_FOUND.value(), "file missing");
      return;
    }
    String format = String.valueOf(rows.get(0).get("format"));
    response.setHeader("Cache-Control", "private, max-age=300");

    // Bitmap subtitle formats (PGS/VobSub/DVB) are binary streams the
    // client renderer parses byte-for-byte; serve them with an
    // appropriate octet MIME and DO NOT transcode. Text formats keep
    // the WebVTT normalisation that the <track> element needs.
    if ("pgs".equalsIgnoreCase(format)) {
      response.setContentType("application/pgs");
      try (OutputStream out = response.getOutputStream()) {
        Files.copy(path, out);
      }
      return;
    }
    if ("vobsub".equalsIgnoreCase(format)) {
      response.setContentType("application/x-vobsub");
      try (OutputStream out = response.getOutputStream()) {
        Files.copy(path, out);
      }
      return;
    }
    if ("dvb".equalsIgnoreCase(format)) {
      response.setContentType("application/dvb-subtitles");
      try (OutputStream out = response.getOutputStream()) {
        Files.copy(path, out);
      }
      return;
    }

    response.setContentType("text/vtt; charset=utf-8");
    byte[] body = Files.readAllBytes(path);
    String text = new String(body, StandardCharsets.UTF_8);
    if ("srt".equalsIgnoreCase(format)) {
      text = srtToVtt(text);
    } else if (!text.startsWith("WEBVTT")) {
      // Be defensive: anything we serve via <track> needs the WEBVTT header.
      text = "WEBVTT\n\n" + text;
    }
    try (OutputStream out = response.getOutputStream()) {
      out.write(text.getBytes(StandardCharsets.UTF_8));
    }
  }

  /**
   * Minimal SRT → WebVTT: prepend the WEBVTT header, replace the SRT
   * comma-millisecond separator with the dot WebVTT requires.
   * Cue numbers are preserved as-is; modern parsers accept either form.
   */
  private static String srtToVtt(String srt) {
    String body = srt
        .replace("\r\n", "\n")
        .replaceAll("(\\d{2}:\\d{2}:\\d{2}),(\\d{3})", "$1.$2");
    return "WEBVTT\n\n" + body;
  }
}
