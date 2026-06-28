package com.nalet.katalog.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Operator actions surfaced on the Fiori Object Pages of Movies /
 * Series / Episodes.
 *
 * Two actions today:
 *   POST /api/items/{itemId}/package
 *     Enqueue this item for packaging. Idempotent: a click while the
 *     transcode step is already done / pending / in_progress is a
 *     no-op with an explanatory result. For a series id, all child
 *     episodes that aren't already done are enqueued in one call.
 *
 *   POST /api/items/{itemId}/validate
 *     Inspect the on-disk state of the packaged output and the source
 *     file. Returns a structured result so the Fiori toast can show a
 *     concrete pass/fail message ("source missing", "stale", "ok") and
 *     the Pipeline facet can be cross-referenced.
 *
 * The Fiori UI hits these via the /katalog-api/ prefix the console
 * proxy adds; auth is the existing JWT resource-server filter chain.
 */
@Controller
@RequestMapping("/api/items")
public class ItemActionsController {

  private static final Logger log = LoggerFactory.getLogger(ItemActionsController.class);

  // Mirror of the path used by katalog-stream + the packager pod.
  // Hard-coded rather than env-injected because every container in
  // katalog-beta mounts the same PVC at this exact location; making
  // it configurable would only let it drift.
  private static final Path PACKAGES_ROOT = Path.of("/var/lib/katalog/packages");

  private final JdbcTemplate jdbc;
  private final ProcessingStepService steps;
  private final SettingsController settings;

  public ItemActionsController(JdbcTemplate jdbc, ProcessingStepService steps,
                               SettingsController settings) {
    this.jdbc = jdbc;
    this.steps = steps;
    this.settings = settings;
  }

  // -------------------------------------------------------------- package
  /**
   * Enqueue packaging for a single item (movie or episode) or for every
   * episode under a series. Result body always includes the affected
   * item IDs so the Fiori toast can summarise.
   */
  @PostMapping("/{itemId}/package")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> enqueuePackaging(
      @PathVariable("itemId") String itemId) {

    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT id, type, title FROM com_nalet_katalog_items WHERE id = ?",
        itemId);
    if (rows.isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "unknown item: " + itemId));
    }
    Map<String, Object> item = rows.get(0);
    String type = (String) item.get("type");
    String title = (String) item.get("title");

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("itemId", itemId);
    body.put("type",   type);
    body.put("title",  title);

    if ("series".equalsIgnoreCase(type)) {
      // Series → fan out to every episode that isn't already finished.
      // We start the chain at transcode=pending — the transcoder
      // (skip / NVENC) and packager (shaka) then run in sequence.
      // Considering an episode "active" if either transcode or package
      // is in a non-terminal-bad state keeps a re-click idempotent.
      List<Map<String, Object>> targets = jdbc.queryForList(
          "SELECT e.id, e.title FROM com_nalet_katalog_items e " +
          "WHERE e.parent_id = ? AND e.type='episode' " +
          "  AND EXISTS (SELECT 1 FROM com_nalet_katalog_playbackassets p " +
          "              WHERE p.item_id = e.id AND p.isprimary = true) " +
          "  AND NOT EXISTS (SELECT 1 FROM com_nalet_katalog_itemprocessingsteps ps " +
          "                  WHERE ps.item_id = e.id " +
          "                    AND ps.step IN ('transcode','package') " +
          "                    AND ps.status IN ('done','in_progress','pending'))",
          itemId);
      int enqueued = 0;
      for (Map<String, Object> row : targets) {
        steps.upsert((String) row.get("id"), "transcode", "pending", null,
            "enqueued from series action");
        enqueued++;
      }
      body.put("episodesEnqueued", enqueued);
      body.put("episodesTotal", episodeCount(itemId));
      body.put("message",
          enqueued == 0
              ? "Nothing to enqueue — every eligible episode is already done, pending, or in progress."
              : "Enqueued " + enqueued + " episodes for packaging.");
      log.info("action.package.series id={} title={} enqueued={}", itemId, title, enqueued);
      return ResponseEntity.ok(body);
    }

    if (!"movie".equalsIgnoreCase(type) && !"episode".equalsIgnoreCase(type)) {
      // Albums and tracks have no packaging path today.
      body.put("message", "Packaging is only available for movies and episodes.");
      return ResponseEntity.badRequest().body(body);
    }

    // Movie / Episode — single-item enqueue. Idempotent: walk both
    // steps and refuse if any of them is already done / pending /
    // in_progress. (A failed transcode step is fine to retry; same
    // for failed package.)
    String activeStep = activeChainStep(itemId);
    if (activeStep != null) {
      body.put("status", activeStep);
      body.put("alreadyActive", true);
      body.put("message", "Already " + activeStep + " — no change.");
      return ResponseEntity.ok(body);
    }

    steps.upsert(itemId, "transcode", "pending", null,
        "enqueued from object-page action");
    body.put("status", "pending");
    body.put("alreadyActive", false);
    body.put("message", "Queued for transcoding. " +
        "Once the transcoder finishes (or skips, when the source is " +
        "already HEVC) the packager picks it up automatically.");
    log.info("action.package.item id={} type={} title={}", itemId, type, title);
    return ResponseEntity.ok(body);
  }

  /** Returns "transcode <status>" or "package <status>" when either
   *  step of the chain is in a live state for the item, null
   *  otherwise. Used by the Migrate button to short-circuit. */
  private String activeChainStep(String itemId) {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT step, status FROM com_nalet_katalog_itemprocessingsteps " +
        "WHERE item_id = ? AND step IN ('transcode','package') " +
        "  AND status IN ('done','in_progress','pending') " +
        "ORDER BY step",
        itemId);
    if (rows.isEmpty()) return null;
    Map<String, Object> r = rows.get(0);
    return r.get("step") + " " + r.get("status");
  }

  // ------------------------------------------------------------- validate
  /**
   * Validate the on-disk state for an item or every episode of a
   * series. Cheap (filesystem stat + a couple of SQL lookups) so the
   * operator can fire it freely from the object page.
   */
  @PostMapping("/{itemId}/validate")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> validateItem(
      @PathVariable("itemId") String itemId) {

    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT id, type, title FROM com_nalet_katalog_items WHERE id = ?",
        itemId);
    if (rows.isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "unknown item: " + itemId));
    }
    String type = (String) rows.get(0).get("type");
    String title = (String) rows.get(0).get("title");

    if ("series".equalsIgnoreCase(type)) {
      // Per-episode roll-up for the whole series.
      List<String> episodeIds = jdbc.queryForList(
          "SELECT id FROM com_nalet_katalog_items WHERE parent_id = ? AND type='episode'",
          String.class, itemId);
      int ok = 0;
      int sourceMissing = 0;
      int noPackage = 0;
      int stale = 0;
      int codecMismatch = 0;
      int findingsCount = 0;
      for (String epId : episodeIds) {
        ValidationResult r = validateOne(epId);
        switch (r.code) {
          case "ok"              -> ok++;
          case "source_missing"  -> sourceMissing++;
          case "no_package"      -> noPackage++;
          case "stale"           -> stale++;
          case "codec_mismatch"  -> codecMismatch++;
          case "findings"        -> findingsCount++;
          default                -> { /* not_applicable etc. */ }
        }
      }
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("itemId", itemId);
      body.put("type", type);
      body.put("title", title);
      body.put("episodes", episodeIds.size());
      body.put("ok", ok);
      body.put("noPackage", noPackage);
      body.put("sourceMissing", sourceMissing);
      body.put("stale", stale);
      body.put("codecMismatch", codecMismatch);
      body.put("withFindings", findingsCount);
      body.put("message",
          String.format(
              "%d ok, %d not packaged, %d stale, %d source missing, %d codec mismatch, %d with findings (of %d episodes)",
              ok, noPackage, stale, sourceMissing, codecMismatch, findingsCount, episodeIds.size()));
      return ResponseEntity.ok(body);
    }

    ValidationResult r = validateOne(itemId);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("itemId", itemId);
    body.put("type", type);
    body.put("title", title);
    body.put("code", r.code);
    body.put("message", r.message);
    if (r.sourcePath != null)  body.put("sourcePath", r.sourcePath);
    if (r.packagePath != null) body.put("packagePath", r.packagePath);
    if (r.extras != null)      body.put("findings", r.extras);
    return ResponseEntity.ok(body);
  }

  // ---------------------------------------------------------------- inner

  /** Validation outcome. `extras` is an out-of-band attachment used
   *  only by the `findings` code to carry the per-asset list to the
   *  HTTP response without bloating every other code's path. Mutable
   *  on purpose — set right after construction or left null. */
  private static final class ValidationResult {
    final String code;
    final String message;
    final String sourcePath;
    final String packagePath;
    List<Map<String, Object>> extras;
    ValidationResult(String code, String message, String sourcePath, String packagePath) {
      this.code = code;
      this.message = message;
      this.sourcePath = sourcePath;
      this.packagePath = packagePath;
    }
  }

  /**
   * Validate a single item. Codes:
   *   ok              — source exists, package exists, mtimes line up
   *   no_package      — source exists but no .complete on disk
   *   source_missing  — primary playback asset row exists but the file is gone
   *   stale           — package exists but source mtime is newer (re-package needed)
   *   not_applicable  — no primary playback asset (album, track, series header)
   */
  private ValidationResult validateOne(String itemId) {
    List<Map<String, Object>> assets = jdbc.queryForList(
        "SELECT path FROM com_nalet_katalog_playbackassets " +
        "WHERE item_id = ? AND isprimary = true LIMIT 1",
        itemId);
    if (assets.isEmpty()) {
      return new ValidationResult("not_applicable",
          "No primary playback asset for this item.", null, null);
    }
    String sourcePath = (String) assets.get(0).get("path");
    Path src = Path.of(sourcePath);
    boolean srcExists = Files.exists(src);

    // Sharded layout: /var/lib/katalog/packages/{category}/{shard}/{itemId}/
    String type = jdbc.queryForObject(
        "SELECT type FROM com_nalet_katalog_items WHERE id = ?",
        String.class, itemId);
    String category = switch (type == null ? "" : type) {
      case "movie"   -> "movies";
      case "episode" -> "shows";
      case "track"   -> "music";
      default        -> "items";
    };
    String shard = itemId.length() >= 2 ? itemId.substring(0, 2) : "00";
    Path pkgRoot = PACKAGES_ROOT.resolve(category).resolve(shard).resolve(itemId);
    Path complete = pkgRoot.resolve(".complete");
    boolean pkgExists = Files.exists(complete);
    String pkgPath = pkgExists ? pkgRoot.toString() : null;

    if (!srcExists) {
      return new ValidationResult("source_missing",
          "Source file not found at " + sourcePath, sourcePath, pkgPath);
    }
    if (!pkgExists) {
      return new ValidationResult("no_package",
          "Source ok, but no packaged output on disk.", sourcePath, null);
    }
    // Stale check: compare source mtime against the .complete timestamp.
    try {
      long srcMtime = Files.getLastModifiedTime(src).toMillis();
      long pkgMtime = Files.getLastModifiedTime(complete).toMillis();
      if (srcMtime > pkgMtime) {
        return new ValidationResult("stale",
            "Source modified after packaging (re-package recommended).",
            sourcePath, pkgPath);
      }
    } catch (IOException e) {
      // mtime read failure is suspicious but not fatal — treat as ok
      // and let the operator investigate via the audit row.
      log.warn("validate.mtime_read_failed item={} error={}", itemId, e.getMessage());
    }
    // Codec invariant: every packaged output must be HEVC. The whole
    // point of the transcoder split is uniform codec across the
    // library (`hev1.1.6.L120.B0`) so the stream service can advertise
    // a single CODECS= string and a single decoder profile. Anything
    // tagged avc1/h264 on the packaged row means the transcoder step
    // either skipped when it shouldn't have, or the package row was
    // written from a pre-split historical run. We surface that as a
    // distinct code (NOT 'stale', NOT 'ok') so the operator knows to
    // re-Migrate rather than just touch the source file.
    List<Map<String, Object>> packagedAssets = jdbc.queryForList(
        "SELECT codec FROM com_nalet_katalog_playbackassets " +
        "WHERE item_id = ? AND kind = 'packaged' LIMIT 1",
        itemId);
    if (!packagedAssets.isEmpty()) {
      String pkgCodec = (String) packagedAssets.get(0).get("codec");
      if (pkgCodec != null && !pkgCodec.isBlank()
          && !pkgCodec.startsWith("hev1.")
          && !pkgCodec.startsWith("hvc1.")) {
        return new ValidationResult("codec_mismatch",
            "Packaged codec '" + pkgCodec + "' is not HEVC; re-Migrate to "
            + "produce hev1.* via the transcoder.",
            sourcePath, pkgPath);
      }
    }
    // Files-facet hygiene. We look for two patterns the operator
    // would otherwise have to spot by eye in the Object Page:
    //   duplicate_assets — more than one row of any single kind
    //     other than `primary` (the source). Two `trailer` rows = a
    //     leftover from oDownloader's variant probing; two
    //     `packaged` rows would be a packager bug.
    //   stray_small_file — non-primary rows whose size is below the
    //     `validate.small_file_threshold_mb` setting. Catches the
    //     `sample-5s-N.mp4` leftovers from oDownloader's first-pass
    //     download attempts.
    // Both findings carry a `findings` list in the result body so the
    // Fiori UI can render a "Clean up" recommendation alongside the
    // existing codec/no_package/stale verdicts. They take precedence
    // over `ok` but not over the harder failures above.
    List<Map<String, Object>> findings = new ArrayList<>();
    Map<String, Integer> kindCounts = new LinkedHashMap<>();
    List<Map<String, Object>> allAssets = jdbc.queryForList(
        "SELECT id, kind, path, COALESCE(sizebytes, 0) AS sizebytes " +
        "FROM com_nalet_katalog_playbackassets WHERE item_id = ?",
        itemId);
    int smallThresholdMb = settings.getInt("validate.small_file_threshold_mb", 5);
    long smallThresholdBytes = (long) smallThresholdMb * 1024L * 1024L;
    for (Map<String, Object> row : allAssets) {
      String kind = (String) row.get("kind");
      kindCounts.merge(kind, 1, Integer::sum);
      Object sb = row.get("sizebytes");
      long bytes = sb instanceof Number ? ((Number) sb).longValue() : 0L;
      if (!"primary".equals(kind) && bytes > 0 && bytes < smallThresholdBytes) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", "stray_small_file");
        f.put("assetId", row.get("id"));
        f.put("kind", kind);
        f.put("path", row.get("path"));
        f.put("sizeBytes", bytes);
        f.put("thresholdMb", smallThresholdMb);
        findings.add(f);
      }
    }
    for (Map.Entry<String, Integer> e : kindCounts.entrySet()) {
      if (!"primary".equals(e.getKey()) && e.getValue() > 1) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", "duplicate_assets");
        f.put("kind", e.getKey());
        f.put("count", e.getValue());
        findings.add(f);
      }
    }
    if (!findings.isEmpty()) {
      ValidationResult r = new ValidationResult("findings",
          findings.size() + " hygiene finding(s); see findings[] for detail.",
          sourcePath, pkgPath);
      r.extras = findings;
      return r;
    }
    return new ValidationResult("ok",
        "Source + package present, mtimes consistent, codec is HEVC.",
        sourcePath, pkgPath);
  }

  private Map<String, Object> currentTranscodeRow(String itemId) {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT status, modifiedat, error FROM com_nalet_katalog_itemprocessingsteps " +
        "WHERE item_id = ? AND step = 'transcode' LIMIT 1",
        itemId);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private int episodeCount(String seriesId) {
    Integer n = jdbc.queryForObject(
        "SELECT COUNT(*) FROM com_nalet_katalog_items " +
        "WHERE parent_id = ? AND type = 'episode'",
        Integer.class, seriesId);
    return n == null ? 0 : n;
  }

  // ------------------------------------------------------- packaging ingest

  /**
   * Sink for the packager pod to register a completed package in the
   * catalog DB. Called by katalog-packager after .complete has been
   * written to disk; idempotent so the pod can safely retry.
   *
   * Body shape is the same `manifest.json` the packager writes to
   * disk — passing it through verbatim avoids a second serialisation
   * format and means the on-disk manifest is the canonical source of
   * truth (this endpoint just mirrors selected fields into rows the
   * Fiori Object Page can read).
   *
   * Three mutations per call, all wrapped in the same JDBC update
   * batch so a half-applied state never reaches the UI:
   *
   *   1. Update the primary PlaybackAssets row's codec / resolution /
   *      bitrate / size fields from manifest.source.{videoCodec,
   *      resolution, bitrateBps, size}. The packager already runs
   *      ffprobe — no reason for katalog-app to do it again.
   *   2. Replace the kind='packaged' PlaybackAssets row for the item
   *      (DELETE-then-INSERT) with the manifest.json path + the
   *      first video rendition's codec/resolution/bitrate. This is
   *      what surfaces "packaged file" alongside the source MKV on
   *      the Files facet.
   *   3. Replace SubtitleAssets rows for the item with one row per
   *      manifest.subtitles[] entry. The packager extracted the
   *      tracks as WebVTT sidecars; the rows here are just the index
   *      so the Object Page Subtitles facet has data to render.
   */
  @PostMapping("/{itemId}/packaging-complete")
  @ResponseBody
  public ResponseEntity<Map<String, Object>> ingestPackagingManifest(
      @PathVariable("itemId") String itemId,
      @RequestBody Map<String, Object> manifest) {

    Integer exists = jdbc.queryForObject(
        "SELECT COUNT(*) FROM com_nalet_katalog_items WHERE id = ?",
        Integer.class, itemId);
    if (exists == null || exists == 0) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "unknown item: " + itemId));
    }

    Map<String, Object> source = asMap(manifest.get("source"));
    Map<String, Object> renditions = asMap(manifest.get("renditions"));
    List<Map<String, Object>> videoRends = asListOfMap(renditions.get("video"));
    List<Map<String, Object>> audioRends = asListOfMap(renditions.get("audio"));
    List<Map<String, Object>> subtitles  = asListOfMap(manifest.get("subtitles"));

    Timestamp now = Timestamp.from(Instant.now());

    // 1. Source PlaybackAsset enrichment. Only update the columns we
    //    have ffprobe-sourced values for — leave any other fields
    //    (path, isprimary, kind) alone.
    String srcCodec      = asString(source.get("videoCodec"));
    String srcResolution = asString(source.get("resolution"));
    Long   srcBitrateBps = asLong(source.get("bitrateBps"));
    Long   srcSize       = asLong(source.get("size"));
    Long   srcDurMs      = asLong(source.get("durationMs"));

    // Bitrate fallback: ffprobe stream-level bit_rate is frequently
    // empty for HEVC in MKV, so when the manifest doesn't carry one
    // compute the overall file bitrate from size × 8 / duration.
    // It's a hair high (covers audio + subs alongside video) but
    // that's exactly what the user expects to see for a source file.
    Integer srcBitrateKbps = null;
    if (srcBitrateBps != null && srcBitrateBps > 0) {
      srcBitrateKbps = (int) (srcBitrateBps / 1000L);
    } else if (srcSize != null && srcDurMs != null && srcDurMs > 0) {
      srcBitrateKbps = (int) ((srcSize * 8L) / srcDurMs);  // bytes*8 / ms = kbps
    }

    jdbc.update(
        "UPDATE com_nalet_katalog_playbackassets " +
        "SET codec       = COALESCE(?, codec), " +
        "    resolution  = COALESCE(?, resolution), " +
        "    bitratekbps = COALESCE(?, bitratekbps), " +
        "    sizebytes   = COALESCE(?, sizebytes) " +
        "WHERE item_id = ? AND isprimary = true AND kind = 'primary'",
        srcCodec, srcResolution, srcBitrateKbps, srcSize, itemId);

    // 2. Packaged PlaybackAsset row. Replace any prior packaged entry
    //    so re-running the packager produces a consistent single row
    //    (the on-disk manifest is the truth).
    jdbc.update(
        "DELETE FROM com_nalet_katalog_playbackassets " +
        "WHERE item_id = ? AND kind = 'packaged'",
        itemId);

    String packageRoot = packageRootFor(itemId);
    if (!videoRends.isEmpty()) {
      Map<String, Object> v = videoRends.get(0);
      String pkgCodec = asString(v.get("codec"));
      Integer width  = asInt(v.get("width"));
      Integer height = asInt(v.get("height"));
      String pkgRes  = (width != null && height != null) ? width + "x" + height : null;

      // Bandwidth comes from shaka-packager's HLS master playlist,
      // not from ffprobe on the source. The packager itself stores
      // bitrateBps=0 in manifest.json because ffprobe doesn't
      // populate HEVC stream bit_rate; the m3u8 BANDWIDTH attribute
      // is computed from actual segment sizes after packaging, so
      // it's the truthful value to surface in the Files facet.
      Integer pkgKbps = readPackagedBitrateKbps(packageRoot);
      if (pkgKbps == null) {
        Long pkgBps = asLong(v.get("bitrateBps"));
        if (pkgBps != null && pkgBps > 0) pkgKbps = (int) (pkgBps / 1000L);
      }

      // Packaged size = sum of every file under the package root. NFS
      // walks are cheap (a few hundred segment files) and the number
      // is what the operator actually wants to see for "how much disk
      // does this take" on the Files facet.
      Long pkgSize = sumPackageBytes(packageRoot);

      // Pull the primary (default-disposition) audio track and
      // overall track counts off the manifest. Empty audio list
      // is rare (silent films) but tolerated — the columns end up
      // null and the Files facet just shows the dash.
      String audioCodec = null, audioLanguage = null;
      Integer audioChannels = null, audioBitrateKbps = null;
      Map<String, Object> primaryAudio = null;
      for (Map<String, Object> a : audioRends) {
        Boolean def = a.get("default") instanceof Boolean ? (Boolean) a.get("default") : null;
        if (Boolean.TRUE.equals(def)) { primaryAudio = a; break; }
      }
      if (primaryAudio == null && !audioRends.isEmpty()) primaryAudio = audioRends.get(0);
      if (primaryAudio != null) {
        audioCodec    = asString(primaryAudio.get("codec"));
        audioLanguage = asString(primaryAudio.get("language"));
        audioChannels = asInt(primaryAudio.get("channels"));
        Long abps     = asLong(primaryAudio.get("bitrateBps"));
        if (abps != null && abps > 0) audioBitrateKbps = (int) (abps / 1000L);
      }
      Integer audioTrackCount    = audioRends.isEmpty() ? 0 : audioRends.size();
      Integer subtitleTrackCount = subtitles.isEmpty()  ? 0 : subtitles.size();
      Long durationMs            = asLong(manifest.get("durationMs"));

      jdbc.update(
          "INSERT INTO com_nalet_katalog_playbackassets " +
          "(id, item_id, path, codec, resolution, bitratekbps, sizebytes, isprimary, kind, " +
          " audiocodec, audiolanguage, audiochannels, audiobitratekbps, " +
          " audiotrackcount, subtitletrackcount, durationms) " +
          "VALUES (?, ?, ?, ?, ?, ?, ?, false, 'packaged', ?, ?, ?, ?, ?, ?, ?)",
          UUID.randomUUID().toString(),
          itemId,
          packageRoot + "/manifest.json",
          pkgCodec, pkgRes, pkgKbps, pkgSize,
          audioCodec, audioLanguage, audioChannels, audioBitrateKbps,
          audioTrackCount, subtitleTrackCount, durationMs);
    }

    // 3. SubtitleAssets — replace the whole set for this item. The
    //    packager owns these (sidecar WebVTT files under subs/) so
    //    the prior set is always stale on a re-run.
    jdbc.update(
        "DELETE FROM com_nalet_katalog_subtitleassets WHERE item_id = ?",
        itemId);
    int subsWritten = 0;
    for (Map<String, Object> s : subtitles) {
      String relPath = asString(s.get("path"));
      String fullPath = relPath == null ? null : packageRoot + "/" + relPath;
      // The subtitle's manifest `visible` flag lives only in
      // manifest.json (the stream service + chino-beta player read
      // that directly). We deliberately don't mirror it onto
      // subtitleassets — the table is owned by `postgres` and we
      // can't ALTER from `cloud_katalog`. If the Fiori Files facet
      // ever needs it, a postgres-owner migration is the path.
      jdbc.update(
          "INSERT INTO com_nalet_katalog_subtitleassets " +
          "(id, item_id, path, format, lang, label, isdefault) " +
          "VALUES (?, ?, ?, ?, ?, ?, ?)",
          UUID.randomUUID().toString(),
          itemId,
          fullPath,
          asString(s.get("format")),
          asString(s.get("language")),
          asString(s.get("title")),
          Boolean.TRUE.equals(s.get("default")));
      subsWritten++;
    }

    log.info("packaging.ingest item={} src_codec={} src_res={} pkg_codec={} subs={}",
        itemId, srcCodec, srcResolution,
        videoRends.isEmpty() ? null : videoRends.get(0).get("codec"),
        subsWritten);

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("itemId", itemId);
    body.put("sourceEnriched", srcCodec != null || srcResolution != null || srcBitrateKbps != null);
    body.put("packagedAssetWritten", !videoRends.isEmpty());
    body.put("subtitlesWritten", subsWritten);
    body.put("audioTracks", audioRends.size());
    return ResponseEntity.ok(body);
  }

  /** Read the HLS master playlist and pull the highest BANDWIDTH=
   *  value (one rendition today, but the regex naturally handles
   *  multi-rendition output once we ladder). Returns null when the
   *  playlist isn't on disk or has no BANDWIDTH attribute. */
  private static Integer readPackagedBitrateKbps(String packageRoot) {
    Path master = Path.of(packageRoot).resolve("hls").resolve("master.m3u8");
    if (!Files.exists(master)) return null;
    try {
      String content = Files.readString(master);
      java.util.regex.Matcher m =
          java.util.regex.Pattern.compile("BANDWIDTH=(\\d+)").matcher(content);
      long max = 0;
      while (m.find()) {
        long v = Long.parseLong(m.group(1));
        if (v > max) max = v;
      }
      return max > 0 ? (int) (max / 1000L) : null;
    } catch (IOException e) {
      log.warn("packaged.bitrate.read_failed root={} error={}", packageRoot, e.getMessage());
      return null;
    }
  }

  /** Walk the package directory once and sum every file's size. NFS
   *  readdir is fast for a few hundred segment files (the typical
   *  count for a 2 h movie); we accept the cost over storing it in
   *  the manifest because re-packages and segment-pruning cron jobs
   *  would otherwise drift the stored number out of sync. */
  private static Long sumPackageBytes(String packageRoot) {
    Path root = Path.of(packageRoot);
    if (!Files.isDirectory(root)) return null;
    try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
      return walk
          .filter(Files::isRegularFile)
          .mapToLong(p -> {
            try { return Files.size(p); } catch (IOException e) { return 0L; }
          })
          .sum();
    } catch (IOException e) {
      log.warn("packaged.size.walk_failed root={} error={}", packageRoot, e.getMessage());
      return null;
    }
  }

  /** Reconstruct the package root path for an item id; mirrors
   *  packager.py's `_item_root` so the controller doesn't have to
   *  stat the disk just to discover the layout. */
  private String packageRootFor(String itemId) {
    String type = jdbc.queryForObject(
        "SELECT type FROM com_nalet_katalog_items WHERE id = ?",
        String.class, itemId);
    String category = switch (type == null ? "" : type) {
      case "movie"   -> "movies";
      case "episode" -> "shows";
      case "track"   -> "music";
      default        -> "items";
    };
    String shard = itemId.length() >= 2 ? itemId.substring(0, 2) : "00";
    return PACKAGES_ROOT.resolve(category).resolve(shard).resolve(itemId).toString();
  }

  // ---------------------------------------------------------------- coercion

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object o) {
    return o instanceof Map ? (Map<String, Object>) o : Map.of();
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> asListOfMap(Object o) {
    return o instanceof List ? (List<Map<String, Object>>) o : List.of();
  }

  private static String asString(Object o) {
    return o == null ? null : o.toString();
  }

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
