package com.nalet.katalog.web;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Direct HTTP byte-range streaming of catalogue items. Reads the primary
 * playback_asset path for the item and serves the file from the NFS mount.
 *
 * Writes bytes straight to the servlet output stream instead of returning a
 * ResourceRegion: Spring's converter machinery refuses to write
 * ResourceRegion bodies for video/x-matroska (and any other Content-Type the
 * default ResourceRegionHttpMessageConverter doesn't accept). Doing the
 * range parsing + copy by hand sidesteps that entirely.
 */
@Controller
@RequestMapping("/api/play")
public class PlayController {

  private static final Logger log = LoggerFactory.getLogger(PlayController.class);
  private static final int BUFFER = 64 * 1024;

  private final JdbcTemplate jdbc;

  public PlayController(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @GetMapping("/{itemId}")
  public void stream(
      @PathVariable("itemId") String itemId,
      HttpServletRequest request,
      HttpServletResponse response) throws IOException {

    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT path FROM com_nalet_katalog_playbackassets WHERE item_id = ? AND isprimary = true LIMIT 1",
        itemId);
    if (rows.isEmpty()) {
      rows = jdbc.queryForList(
          "SELECT path FROM com_nalet_katalog_playbackassets WHERE item_id = ? ORDER BY path LIMIT 1",
          itemId);
    }
    if (rows.isEmpty()) {
      response.sendError(HttpStatus.NOT_FOUND.value(), "no playback asset for item");
      return;
    }

    Path filePath = Paths.get(String.valueOf(rows.get(0).get("path")));
    if (!Files.exists(filePath) || !Files.isReadable(filePath)) {
      log.warn("play: missing file {}", filePath);
      response.sendError(HttpStatus.NOT_FOUND.value(), "file not found on filesystem");
      return;
    }

    long contentLength = Files.size(filePath);
    MediaType mediaType = MediaTypeFactory.getMediaType(new FileSystemResource(filePath))
        .orElse(MediaType.APPLICATION_OCTET_STREAM);

    response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
        "inline; filename=\"" + filePath.getFileName() + "\"");
    response.setContentType(mediaType.toString());

    String range = request.getHeader(HttpHeaders.RANGE);
    long start = 0;
    long end = contentLength - 1;
    boolean partial = false;

    if (range != null && range.startsWith("bytes=")) {
      String spec = range.substring(6).trim();
      int dash = spec.indexOf('-');
      if (dash < 0) {
        response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength);
        response.sendError(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
        return;
      }
      String s = spec.substring(0, dash).trim();
      String e = spec.substring(dash + 1).trim();
      // Only honor the first range if a multi-range request comes in.
      int comma = e.indexOf(',');
      if (comma >= 0) e = e.substring(0, comma).trim();
      try {
        if (s.isEmpty()) {
          // suffix range: last N bytes
          long suffix = Long.parseLong(e);
          if (suffix <= 0) throw new NumberFormatException("non-positive suffix");
          start = Math.max(0, contentLength - suffix);
          end = contentLength - 1;
        } else {
          start = Long.parseLong(s);
          end = e.isEmpty() ? contentLength - 1 : Long.parseLong(e);
        }
      } catch (NumberFormatException nfe) {
        response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength);
        response.sendError(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
        return;
      }
      if (start < 0 || end >= contentLength || start > end) {
        response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength);
        response.sendError(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
        return;
      }
      partial = true;
    }

    long length = end - start + 1;
    if (partial) {
      response.setStatus(HttpStatus.PARTIAL_CONTENT.value());
      response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + contentLength);
    } else {
      response.setStatus(HttpStatus.OK.value());
    }
    response.setHeader(HttpHeaders.CONTENT_LENGTH, Long.toString(length));

    try (InputStream in = Files.newInputStream(filePath);
         OutputStream out = response.getOutputStream()) {
      if (start > 0) {
        long skipped = 0;
        while (skipped < start) {
          long s = in.skip(start - skipped);
          if (s <= 0) {
            // skip() can return 0 on some streams; fall back to read+discard
            long remaining = start - skipped;
            byte[] discard = new byte[(int) Math.min(BUFFER, remaining)];
            int r = in.read(discard);
            if (r < 0) return;
            skipped += r;
          } else {
            skipped += s;
          }
        }
      }
      byte[] buf = new byte[BUFFER];
      long remaining = length;
      while (remaining > 0) {
        int toRead = (int) Math.min(buf.length, remaining);
        int read = in.read(buf, 0, toRead);
        if (read < 0) break;
        out.write(buf, 0, read);
        remaining -= read;
      }
      out.flush();
    } catch (IOException ioe) {
      // ClientAbortException (browser scrubbed / seeked / closed tab) is
      // routine here — log at debug to avoid flooding the warn channel.
      String cn = ioe.getClass().getName();
      if (cn.endsWith("ClientAbortException")) {
        log.debug("play: client aborted {} bytes={}–{}", filePath.getFileName(), start, end);
      } else {
        log.warn("play: stream error {} bytes={}–{}: {}", filePath.getFileName(), start, end, ioe.getMessage());
      }
    }
  }
}
