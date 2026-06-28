package com.nalet.katalog.scanner;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nalet.katalog.tmdb.EnrichmentService;

/**
 * Deliberately simple NFS file-system walker. Classifies media files under a
 * single mount root by extension and path prefix, then upserts items and
 * primary playback assets. No TMDB/TVDB/MusicBrainz lookup — metadata
 * enrichment is a separate concern (E-C7 / erzahler).
 *
 * Re-scans are idempotent: if a file path already maps to an item, only the
 * asset row is touched.
 */
@Component
public class NfsScanner {

  private static final Logger log = LoggerFactory.getLogger(NfsScanner.class);

  private static final Set<String> VIDEO_EXTS = Set.of(".mkv", ".mp4", ".avi", ".mov", ".m4v", ".webm");
  private static final Set<String> AUDIO_EXTS = Set.of(".flac", ".mp3", ".ogg", ".m4a", ".opus", ".wav");
  private static final Set<String> SUB_EXTS   = Set.of(".srt", ".vtt", ".ass", ".ssa");

  // Recognise the trailing language code on sidecar files:
  // `Movie.en.srt`, `Movie.eng.srt`, `Movie.en-US.srt`.
  private static final Pattern LANG_SUFFIX = Pattern.compile("\\.([a-zA-Z]{2,3}(?:[-_][a-zA-Z]{2,4})?)$");

  private static final Pattern EPISODE_PATTERN    = Pattern.compile("(?i)\\bS(\\d{1,2})E(\\d{1,3})\\b");
  // The canonical library layout puts the release year in parens: "Title (YYYY)".
  // We prefer this form because some films *have* a year-like title (1917, 2012,
  // 2067, ...). Falling back to a bare 4-digit year only triggers when no
  // parenthesized year is present.
  private static final Pattern PAREN_YEAR_PATTERN = Pattern.compile("\\(((?:19|20)\\d{2})\\)");
  private static final Pattern YEAR_PATTERN       = Pattern.compile("\\b(19|20)\\d{2}\\b");
  private static final Pattern CLEANUP_PATTERN    = Pattern.compile("[._]+");

  private final JdbcTemplate jdbc;

  @Value("${scanner.nfs.root:/var/lib/katalog/media}")
  private String rootPath;

  public NfsScanner(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Result scan() throws IOException {
    Result r = new Result();
    Path root = Paths.get(rootPath);
    if (!Files.exists(root)) {
      log.warn("NFS root does not exist: {}", rootPath);
      return r;
    }
    Files.walkFileTree(root, new SimpleFileVisitor<>() {
      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        try {
          processFile(root, file, attrs, r);
        } catch (Exception e) {
          log.warn("skip {}: {}", file, e.getMessage());
        }
        return FileVisitResult.CONTINUE;
      }
    });
    return r;
  }

  private void processFile(Path root, Path file, BasicFileAttributes attrs, Result r) {
    String name = file.getFileName().toString();
    // Skip hidden / transcoder-scratch dotfiles ('.tdarr-tmp-...', '.fuse_hidden...',
    // macOS '._' resource forks, etc). They never represent a real catalog entry
    // and previously polluted the library with a not_found ghost row.
    if (name.startsWith(".")) return;
    int dot = name.lastIndexOf('.');
    if (dot < 0) return;
    String ext = name.substring(dot).toLowerCase(Locale.ROOT);
    boolean isVideo = VIDEO_EXTS.contains(ext);
    boolean isAudio = AUDIO_EXTS.contains(ext);
    if (!isVideo && !isAudio) return;

    r.filesSeen++;

    String rel = root.relativize(file).toString().replace('\\', '/');
    String absPath = file.toAbsolutePath().toString();

    // Trailer / extras: common library naming. Attach the file as a
    // kind='trailer' PlaybackAsset on the parent movie's Item instead of
    // inserting a brand-new Item. If the parent isn't in the catalog yet
    // (trailer scanned before main file), skip and pick it up next sweep.
    if (isVideo && isTrailerPath(absPath, name)) {
      attachTrailer(file, absPath, attrs, r);
      return;
    }

    String type = classify(rel, isVideo, isAudio);
    String title = extractTitle(name, type);
    Integer year = extractYear(name);
    // For episodes, persist the season + episode coordinates parsed from
    // the canonical `SxxEyy` token so the Series object page can render a
    // sortable / groupable table without re-parsing at query time.
    Integer seasonNumber = null;
    Integer episodeNumber = null;
    if ("episode".equals(type)) {
      Matcher em = EPISODE_PATTERN.matcher(name);
      if (em.find()) {
        try { seasonNumber  = Integer.parseInt(em.group(1)); } catch (NumberFormatException ignored) {}
        try { episodeNumber = Integer.parseInt(em.group(2)); } catch (NumberFormatException ignored) {}
      }
    }

    String existingItemId = jdbc.query(
        "SELECT item_id FROM com_nalet_katalog_playbackassets WHERE path = ? LIMIT 1",
        rs -> rs.next() ? rs.getString(1) : null,
        absPath);

    Timestamp now = Timestamp.from(Instant.now());
    String itemId;
    if (existingItemId == null) {
      itemId = UUID.randomUUID().toString();
      jdbc.update(
          "INSERT INTO com_nalet_katalog_items " +
          "(id, type, title, sorttitle, year, seasonnumber, episodenumber, createdat, modifiedat) " +
          "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
          itemId, type, title, title.toLowerCase(Locale.ROOT), year,
          seasonNumber, episodeNumber, now, now);
      r.itemsInserted++;
    } else {
      itemId = existingItemId;
      // Only touch the modifiedAt heartbeat on existing rows. Title / sort /
      // year are owned by the TMDB enrichment pipeline once it's run; the
      // filename heuristic must not clobber the canonical metadata on every
      // scan (the previous behaviour wiped 1700+ enriched titles back to
      // filename form). For never-enriched rows the title was already set
      // at INSERT time, so this is a no-op for them too.
      jdbc.update(
          "UPDATE com_nalet_katalog_items SET modifiedat = ? WHERE id = ?",
          now, itemId);
      r.itemsUpdated++;
    }

    // Upsert the asset row keyed on path. We already know if path exists from
    // existingItemId; update vs insert directly. H2's MERGE INTO ... KEY(path)
    // syntax is not Postgres-portable so we avoid it.
    if (existingItemId != null) {
      jdbc.update(
          "UPDATE com_nalet_katalog_playbackassets SET sizebytes = ?, isprimary = ? WHERE path = ?",
          attrs.size(), true, absPath);
    } else {
      jdbc.update(
          "INSERT INTO com_nalet_katalog_playbackassets " +
          " (id, item_id, path, sizebytes, isprimary) VALUES (?, ?, ?, ?, ?)",
          UUID.randomUUID().toString(), itemId, absPath, attrs.size(), true);
    }

    if (isVideo) {
      scanSidecars(file, itemId);
    }
  }

  /**
   * Scan the directory containing {@code videoFile} for sidecar subtitle files
   * that share the video's basename. Recognises optional language suffixes
   * (`Movie.en.srt`, `Movie.eng.srt`, `Movie.en-US.srt`). The first hit is
   * marked as default; the rest are alternates.
   */
  private void scanSidecars(Path videoFile, String itemId) {
    String videoBase = stripExt(videoFile.getFileName().toString());
    Path dir = videoFile.getParent();
    if (dir == null) return;
    try (var stream = Files.newDirectoryStream(dir)) {
      boolean defaultPicked = false;
      for (Path candidate : stream) {
        if (!Files.isRegularFile(candidate)) continue;
        String name = candidate.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 0) continue;
        String ext = name.substring(dot).toLowerCase(Locale.ROOT);
        if (!SUB_EXTS.contains(ext)) continue;
        String base = stripExt(name);
        // base may carry a lang suffix; strip it before comparing to videoBase.
        String lang = null;
        String label = null;
        Matcher m = LANG_SUFFIX.matcher(base);
        String baseNoLang = base;
        if (m.find() && base.substring(0, m.start()).equalsIgnoreCase(videoBase)) {
          baseNoLang = base.substring(0, m.start());
          lang = m.group(1).toLowerCase(Locale.ROOT);
          label = languageLabel(lang);
        }
        if (!baseNoLang.equalsIgnoreCase(videoBase)) continue;
        if (label == null) label = "Subtitles";

        String absPath = candidate.toAbsolutePath().toString();
        try {
          Integer existing = jdbc.query(
              "SELECT 1 FROM com_nalet_katalog_subtitleassets WHERE path = ? LIMIT 1",
              rs -> rs.next() ? 1 : null,
              absPath);
          if (existing != null) {
            jdbc.update(
                "UPDATE com_nalet_katalog_subtitleassets SET item_id = ?, format = ?, lang = ?, label = ? WHERE path = ?",
                itemId, ext.substring(1), lang, label, absPath);
          } else {
            jdbc.update(
                "INSERT INTO com_nalet_katalog_subtitleassets " +
                "(id, item_id, path, format, lang, label, isdefault) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), itemId, absPath,
                ext.substring(1), lang, label, !defaultPicked);
            defaultPicked = true;
          }
        } catch (org.springframework.dao.DataAccessException dae) {
          // Table not yet provisioned — log once at debug, keep walking.
          log.debug("sidecar upsert skipped for {}: {}", absPath, dae.getMessage());
        }
      }
    } catch (IOException e) {
      log.debug("sidecar scan {} failed: {}", dir, e.getMessage());
    }
  }

  private static String stripExt(String name) {
    int dot = name.lastIndexOf('.');
    return dot < 0 ? name : name.substring(0, dot);
  }

  private static String languageLabel(String lang) {
    String l = lang.toLowerCase(Locale.ROOT).replace('_', '-');
    int dash = l.indexOf('-');
    String primary = dash < 0 ? l : l.substring(0, dash);
    String name = switch (primary) {
      case "en", "eng" -> "English";
      case "de", "deu", "ger" -> "Deutsch";
      case "fr", "fra", "fre" -> "Français";
      case "es", "spa" -> "Español";
      case "it", "ita" -> "Italiano";
      case "pt", "por" -> "Português";
      case "nl", "nld", "dut" -> "Nederlands";
      case "ja", "jpn" -> "日本語";
      case "zh", "chi", "zho" -> "中文";
      case "ko", "kor" -> "한국어";
      case "ru", "rus" -> "Русский";
      case "pl", "pol" -> "Polski";
      case "tr", "tur" -> "Türkçe";
      case "ar", "ara" -> "العربية";
      case "sv", "swe" -> "Svenska";
      case "no", "nor" -> "Norsk";
      case "da", "dan" -> "Dansk";
      case "fi", "fin" -> "Suomi";
      default -> primary.toUpperCase(Locale.ROOT);
    };
    return name;
  }

  private static String classify(String relPath, boolean isVideo, boolean isAudio) {
    String lower = relPath.toLowerCase(Locale.ROOT);
    if (isAudio) {
      return "track";
    }
    if (lower.contains("/series/") || lower.contains("/tv/") || EPISODE_PATTERN.matcher(relPath).find()) {
      return "episode";
    }
    return "movie";
  }

  // ---------------------------------------------------------------- trailers
  /**
   * Recognise common trailer naming conventions:
   *   - filename is literally `trailer.<ext>` (case-insensitive)
   *   - filename ends with `-trailer`, `.trailer`, `_trailer`, or ` trailer`
   *     before the extension
   *   - file lives under a directory segment named `trailers/`
   */
  private static boolean isTrailerPath(String absPath, String filename) {
    String lower = filename.toLowerCase(Locale.ROOT);
    int dot = lower.lastIndexOf('.');
    String base = dot > 0 ? lower.substring(0, dot) : lower;
    if (base.equals("trailer")) return true;
    if (base.endsWith("-trailer") || base.endsWith(".trailer")
        || base.endsWith("_trailer") || base.endsWith(" trailer")) {
      return true;
    }
    return absPath.toLowerCase(Locale.ROOT).contains("/trailers/");
  }

  /**
   * Attach `trailerFile` to the parent movie's Item as a PlaybackAsset with
   * kind='trailer'. If a previous scan accidentally created its own Item
   * for the trailer (pre-trailer-support behaviour), re-point the existing
   * asset and drop the orphan Item.
   */
  private void attachTrailer(Path trailerFile, String absPath,
                              BasicFileAttributes attrs, Result r) {
    Path movieDir = trailerFile.getParent();
    if (movieDir != null && "trailers".equalsIgnoreCase(movieDir.getFileName().toString())) {
      movieDir = movieDir.getParent();
    }
    if (movieDir == null) {
      log.info("trailer skipped (no parent dir): {}", absPath);
      return;
    }
    String parentPrefix = movieDir.toString() + "/";
    String parentItemId = jdbc.query(
        "SELECT item_id FROM com_nalet_katalog_playbackassets " +
        "WHERE isprimary = true AND path LIKE ? LIMIT 1",
        rs -> rs.next() ? rs.getString(1) : null,
        parentPrefix + "%");
    if (parentItemId == null) {
      // Parent movie not yet ingested; will catch up on the next scan.
      log.info("trailer skipped (no parent movie under {}): {}", movieDir, absPath);
      return;
    }

    Timestamp now = Timestamp.from(Instant.now());
    String existingItemId = jdbc.query(
        "SELECT item_id FROM com_nalet_katalog_playbackassets WHERE path = ? LIMIT 1",
        rs -> rs.next() ? rs.getString(1) : null,
        absPath);

    if (existingItemId == null) {
      jdbc.update(
          "INSERT INTO com_nalet_katalog_playbackassets " +
          "(id, item_id, path, sizebytes, isprimary, kind) " +
          "VALUES (?, ?, ?, ?, false, 'trailer')",
          UUID.randomUUID().toString(), parentItemId, absPath, attrs.size());
      r.itemsInserted++;
    } else {
      jdbc.update(
          "UPDATE com_nalet_katalog_playbackassets SET " +
          "  item_id = ?, sizebytes = ?, kind = 'trailer', isprimary = false " +
          "WHERE path = ?",
          parentItemId, attrs.size(), absPath);
      r.itemsUpdated++;
      // If the previous scan stored this trailer as its own Item, that
      // orphan now has no remaining playback assets. Delete it cleanly.
      if (!parentItemId.equals(existingItemId)) {
        Integer remaining = jdbc.queryForObject(
            "SELECT COUNT(*) FROM com_nalet_katalog_playbackassets WHERE item_id = ?",
            Integer.class, existingItemId);
        if (remaining != null && remaining == 0) {
          jdbc.update("DELETE FROM com_nalet_katalog_items WHERE id = ?", existingItemId);
        }
      }
    }
    // Bump the parent movie's modifiedAt so anything watching for
    // change-of-asset signals (the analyzer, UI badges) sees it.
    jdbc.update("UPDATE com_nalet_katalog_items SET modifiedat = ? WHERE id = ?", now, parentItemId);
  }

  private static String extractTitle(String filename, String type) {
    String name = filename;
    int dot = name.lastIndexOf('.');
    if (dot > 0) name = name.substring(0, dot);
    name = CLEANUP_PATTERN.matcher(name).replaceAll(" ");
    // Strip only the parenthesized year (canonical library form). Bare
    // 4-digit numbers stay so that numeric film titles ("1917", "2012", "2067")
    // survive. If no parenthesized year is present, fall back to stripping a
    // bare year only when it's clearly a trailing token (space + digits at end).
    if (PAREN_YEAR_PATTERN.matcher(name).find()) {
      name = PAREN_YEAR_PATTERN.matcher(name).replaceAll("");
    } else {
      name = name.replaceAll("\\s+(?:19|20)\\d{2}(?=\\s|$)", "");
    }
    name = name.replace('(', ' ').replace(')', ' ').replace('[', ' ').replace(']', ' ');
    if ("episode".equals(type)) {
      name = EPISODE_PATTERN.matcher(name).replaceAll(" ");
    }
    name = name.replaceAll("\\s+", " ").trim();
    // Strip release-group / format suffixes (Bluray-1080p, Remux-2160p, WEBDL,
    // x264, HDR, ...). Without this, not_found items keep "<title> Bluray-1080p"
    // forever and sortTitle inherits the dirty value, since enrichment only
    // overwrites both fields when TMDB returns a canonical match.
    return EnrichmentService.cleanTitle(name);
  }

  private static Integer extractYear(String s) {
    Matcher pm = PAREN_YEAR_PATTERN.matcher(s);
    if (pm.find()) {
      try {
        return Integer.parseInt(pm.group(1));
      } catch (NumberFormatException ignored) {
        return null;
      }
    }
    Matcher m = YEAR_PATTERN.matcher(s);
    if (m.find()) {
      try {
        return Integer.parseInt(m.group());
      } catch (NumberFormatException ignored) {
        return null;
      }
    }
    return null;
  }

  public static class Result {
    public int filesSeen;
    public int itemsInserted;
    public int itemsUpdated;
  }
}
