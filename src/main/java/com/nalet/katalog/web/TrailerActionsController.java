package com.nalet.katalog.web;

import com.nalet.katalog.odownloader.TrailerIngestionService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Movie / Episode Object Page → "Download Trailer" button.
 *
 * Hits one endpoint:
 *
 *   POST /api/items/{itemId}/fetch-trailers
 *
 * Server-side flow:
 *   1. Read ItemTrailerLinks for the item (already populated by the
 *      TMDB refresh action — Refresh-from-TMDB writes the YouTube URLs
 *      there).
 *   2. Drop any link whose localPath is already set (= we already
 *      downloaded it on a previous click).
 *   3. POST the remaining URLs as a single oDownloader package via
 *      TrailerIngestionService.enqueue.
 *   4. Return a JSON summary the Fiori toast can render.
 *
 * The actual file landing + PlaybackAsset insert happens asynchronously
 * in the @Scheduled poller — it'll show up in the Files facet ~15 s
 * after the download finishes on oDownloader's side.
 */
@Controller
@RequestMapping("/api/items")
public class TrailerActionsController {

    private static final Logger log = LoggerFactory.getLogger(TrailerActionsController.class);

    private final JdbcTemplate jdbc;
    private final TrailerIngestionService ingestion;

    public TrailerActionsController(JdbcTemplate jdbc, TrailerIngestionService ingestion) {
        this.jdbc = jdbc;
        this.ingestion = ingestion;
    }

    @PostMapping("/{itemId}/fetch-trailers")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> fetchTrailers(@PathVariable("itemId") String itemId) {
        List<Map<String, Object>> item = jdbc.queryForList(
            "SELECT title FROM com_nalet_katalog_items WHERE id = ?", itemId);
        if (item.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", "unknown item: " + itemId));
        }
        String title = (String) item.get(0).get("title");

        // Pull every trailer link that isn't already downloaded. localPath
        // is set by the ingestion poller after a successful import, so a
        // second click only picks up genuinely-new TMDB submissions.
        List<Map<String, Object>> linkRows = jdbc.queryForList(
            "SELECT id, url, title FROM com_nalet_katalog_itemtrailerlinks " +
            "WHERE item_id = ? AND (localpath IS NULL OR localpath = '')",
            itemId);

        if (linkRows.isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("itemId", itemId);
            body.put("title", title);
            body.put("enqueued", 0);
            body.put("message",
                "No trailers to fetch. Either none are known yet (click " +
                "Refresh from TMDB first) or every known trailer is " +
                "already downloaded.");
            return ResponseEntity.ok(body);
        }

        // De-dup by URL so a duplicate row doesn't produce two downloads.
        Set<String> uniqueUrls = new LinkedHashSet<>();
        Map<String, String> trailerLinkIdByUrl = new LinkedHashMap<>();
        for (Map<String, Object> r : linkRows) {
            String url = (String) r.get("url");
            if (url == null || url.isBlank()) continue;
            if (uniqueUrls.add(url)) {
                trailerLinkIdByUrl.put(url, (String) r.get("id"));
            }
        }

        TrailerIngestionService.EnqueueResult res = ingestion.enqueue(
            itemId, title, List.copyOf(uniqueUrls), trailerLinkIdByUrl);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("itemId", itemId);
        body.put("title", title);
        body.put("enqueued", res.jobIds().size());
        body.put("packageId", res.packageId());
        body.put("jobIds", res.jobIds());
        body.put("message", res.message());
        log.info("action.trailers.fetch item={} title={} urls={} jobs={} pkg={}",
            itemId, title, uniqueUrls.size(), res.jobIds().size(), res.packageId());
        return ResponseEntity.ok(body);
    }
}
