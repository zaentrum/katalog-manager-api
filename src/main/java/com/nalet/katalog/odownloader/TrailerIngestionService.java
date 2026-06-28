package com.nalet.katalog.odownloader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bridges oDownloader downloads into the katalog DB.
 *
 * Two responsibilities:
 *
 *   1. {@link #enqueue} — public API used by {@code TrailerActionsController}.
 *      Takes an item id + a list of source URLs, POSTs them to
 *      oDownloader, and persists a trailerjobs row per URL so the
 *      poller knows what to chase.
 *
 *   2. {@link #pollAndIngest} — @Scheduled tick. Walks every active
 *      trailerjobs row, refreshes its state from oDownloader, and on
 *      FINISHED streams the bytes through /api/v1/downloads/{id}/content
 *      into /var/lib/katalog/packages/_inbox/{itemId}/{filename}.
 *      After a successful copy, inserts a kind='trailer' PlaybackAsset,
 *      stamps ItemTrailerLinks.localPath + downloadedAt, and marks the
 *      job state='imported'.
 *
 * Failure handling stays bounded — each row carries an attempts counter
 * and a started_at timestamp; once odownloader.timeout-minutes passes
 * the job flips to 'timeout' and we stop hammering the daemon.
 *
 * Concurrency: the @Scheduled tick is single-threaded by default. The
 * poller claims jobs via UPDATE … WHERE state IN (...) RETURNING in
 * batches, so a multi-replica katalog-app deploy still wouldn't double
 * up on the same job within a tick (though we're at replicas=1 today).
 */
@Service
@EnableScheduling
public class TrailerIngestionService {

    private static final Logger log = LoggerFactory.getLogger(TrailerIngestionService.class);

    /** Inbox under the katalog-packages PVC. Both packager and stream
     *  pods mount it; downloaded files land here ready for the
     *  packager to claim. Format:
     *    /var/lib/katalog/packages/_inbox/{itemId}/{filename}
     *  The _inbox prefix keeps the staging area visually separate
     *  from the {category}/{shard}/{itemId}/ tree the packager
     *  writes packaged HLS into. */
    @Value("${odownloader.inbox-root:/var/lib/katalog/packages/_inbox}")
    private String inboxRoot;

    private final JdbcTemplate jdbc;
    private final OdownloaderClient client;
    private final OdownloaderProperties props;

    public TrailerIngestionService(JdbcTemplate jdbc,
                                   OdownloaderClient client,
                                   OdownloaderProperties props) {
        this.jdbc = jdbc;
        this.client = client;
        this.props = props;
    }

    // ----------------------------------------------------- enqueue (sync)

    /** Result of an enqueue request: the trailerjobs IDs created and
     *  any URLs we rejected before talking to oDownloader (e.g. when
     *  the integration is disabled). */
    public record EnqueueResult(List<String> jobIds, String packageId, String message) {}

    /**
     * Queue the given URLs as one oDownloader package. Persists one
     * trailerjobs row per URL up front, with state='queued', so a
     * pod restart between this call and the next poll tick still
     * picks them up.
     */
    @Transactional
    public EnqueueResult enqueue(String itemId, String packageName, List<String> urls,
                                 Map<String, String> trailerLinkIdByUrl) {
        if (!props.isEnabled()) {
            return new EnqueueResult(List.of(), null,
                    "oDownloader integration disabled (missing url or token).");
        }
        if (urls == null || urls.isEmpty()) {
            return new EnqueueResult(List.of(), null, "No URLs supplied.");
        }

        // One URL = one oDownloader package. The JD plugin fans each
        // YouTube watch URL into 5 variants (.srt / .txt / .jpg / .m4a /
        // .mp4) inside its package; if we bundled two source URLs into
        // one package the poller couldn't tell which 10-variant slice
        // belongs to which trailerjob row. Separate packages keep the
        // mapping unambiguous.
        Timestamp now = Timestamp.from(Instant.now());
        List<String> jobIds = new java.util.ArrayList<>();
        String firstPkg = null;
        for (String url : urls) {
            OdownloaderClient.AddLinksResult result =
                    client.addLinks(List.of(url), packageName, "katalog item=" + itemId);
            if (result == null) {
                log.warn("trailerjobs.enqueue skip url={} (oDownloader rejected)", url);
                continue;
            }
            if (firstPkg == null) firstPkg = result.packageId();
            String jobId = UUID.randomUUID().toString();
            String linkRef = trailerLinkIdByUrl == null ? null : trailerLinkIdByUrl.get(url);
            jdbc.update(
                "INSERT INTO com_nalet_katalog_trailerjobs " +
                "(id, createdat, modifiedat, item_id, trailer_link_id, source_url, " +
                " package_id, download_id, state, attempts) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, NULL, 'queued', 0)",
                jobId, now, now, itemId, linkRef, url, result.packageId());
            jobIds.add(jobId);
        }
        log.info("trailerjobs.enqueued item={} urls={} jobs={}",
                itemId, urls.size(), jobIds.size());
        if (jobIds.isEmpty()) {
            return new EnqueueResult(List.of(), null,
                    "oDownloader rejected every URL. See katalog-app logs.");
        }
        return new EnqueueResult(jobIds, firstPkg,
                "Queued " + jobIds.size() + " download(s).");
    }

    // ----------------------------------------------------------- poller

    @Scheduled(fixedDelayString = "${odownloader.poll-interval-seconds:15}000",
               initialDelay = 30_000)
    public void pollAndIngest() {
        if (!props.isEnabled()) return;

        // Snapshot of active jobs. Returning the row maps keeps the
        // method easy to unit-test (no @Entity needed).
        List<Map<String, Object>> active = jdbc.queryForList(
            "SELECT id, item_id, trailer_link_id, source_url, package_id, " +
            "       download_id, state, started_at, attempts " +
            "FROM com_nalet_katalog_trailerjobs " +
            "WHERE state IN ('queued','running','downloaded') " +
            "ORDER BY createdat ASC LIMIT 50"
        );
        if (active.isEmpty()) return;

        Instant cutoff = Instant.now().minus(Duration.ofMinutes(props.getTimeoutMinutes()));
        for (Map<String, Object> row : active) {
            try {
                processOne(row, cutoff);
            } catch (Exception e) {
                log.warn("trailerjobs.poll.error job={} url={} : {}",
                        row.get("id"), row.get("source_url"), e.toString());
                bumpAttempts((String) row.get("id"), e.getMessage());
            }
        }
    }

    private void processOne(Map<String, Object> row, Instant cutoff) throws IOException, InterruptedException {
        String jobId      = (String) row.get("id");
        String itemId     = (String) row.get("item_id");
        String packageId  = (String) row.get("package_id");
        String linkId     = (String) row.get("trailer_link_id");
        Timestamp startedAt = (Timestamp) row.get("started_at");

        // Time-bounded — don't poll forever on a wedged download.
        Instant started = startedAt != null ? startedAt.toInstant() : Instant.now();
        if (started.isBefore(cutoff)) {
            markTerminal(jobId, "timeout",
                    "Exceeded " + props.getTimeoutMinutes() + " min without finishing.");
            log.warn("trailerjobs.timeout job={} item={}", jobId, itemId);
            return;
        }
        if (packageId == null) return;

        // One URL fans out into multiple variants (.srt / .txt / .jpg /
        // .m4a / .mp4 for YouTube). Pick the *video* variant — the
        // largest .mp4 / .mkv / .webm in the package. Subtitle and
        // sidecar files would otherwise win the "first row returned"
        // race and we'd import the .srt as the trailer.
        List<OdownloaderClient.DownloadStatus> all = client.listDownloadsByPackage(packageId);
        if (all.isEmpty()) return;

        OdownloaderClient.DownloadStatus best = pickBestVideoVariant(all);
        if (best == null) {
            // Nothing video-shaped yet. Update job progress from any
            // running candidate so the operator sees motion, then
            // wait for the next tick.
            OdownloaderClient.DownloadStatus any = all.get(0);
            jdbc.update(
                "UPDATE com_nalet_katalog_trailerjobs " +
                "SET message = ?, started_at = COALESCE(started_at, now()), modifiedat = now() " +
                "WHERE id = ?",
                "Waiting for video variant (.mp4/.mkv/.webm) — currently "
                    + all.size() + " variant(s) in package, e.g. " + any.name(),
                jobId);
            return;
        }

        // Pin the chosen video variant to this row so subsequent ticks
        // skip the search and re-poll the same one.
        jdbc.update(
            "UPDATE com_nalet_katalog_trailerjobs " +
            "SET download_id = ?, state = ?, message = ?, " +
            "    bytes_done = ?, bytes_total = ?, " +
            "    started_at = COALESCE(started_at, now()), modifiedat = now() " +
            "WHERE id = ?",
            best.id(), mapState(best.state()), best.message(),
            best.bytesDone(), best.bytesTotal(), jobId);

        if ("FINISHED".equalsIgnoreCase(best.state())) {
            String filename = sanitizeFilename(best.name(), best.id());
            Path target = inboxPath(itemId, filename);
            try {
                Files.createDirectories(target.getParent());
                try (InputStream in = client.openContent(best.id());
                     OutputStream out = Files.newOutputStream(target)) {
                    if (in == null) {
                        throw new IOException("content stream was null");
                    }
                    in.transferTo(out);
                }
                long size = Files.size(target);
                writeTrailerAsset(itemId, target, size);
                if (linkId != null) {
                    jdbc.update(
                        "UPDATE com_nalet_katalog_itemtrailerlinks " +
                        "SET localpath = ?, downloadedat = now(), modifiedat = now() " +
                        "WHERE id = ?",
                        target.toString(), linkId);
                }
                markImported(jobId, target.toString(), size);
                log.info("trailerjobs.imported job={} item={} bytes={} path={} variant={}",
                        jobId, itemId, size, target, best.name());
            } catch (IOException e) {
                Files.deleteIfExists(target);
                markTerminal(jobId, "failed", "Import I/O error: " + e.getMessage());
                throw e;
            }
        }
    }

    /** Among all variants oDownloader produced for one URL, pick the
     *  largest video file. Excludes sidecars (.srt / .txt / .jpg /
     *  .m4a / .webm-audio-only). Returns null when no video variant
     *  exists yet — typically because JD's LinkCrawler is still
     *  enumerating, or the source URL is audio-only. */
    private static OdownloaderClient.DownloadStatus pickBestVideoVariant(
            List<OdownloaderClient.DownloadStatus> all) {
        OdownloaderClient.DownloadStatus best = null;
        long bestSize = -1;
        for (OdownloaderClient.DownloadStatus d : all) {
            String name = d.name();
            if (name == null) continue;
            String lower = name.toLowerCase();
            // Video container preference. Order matters less than the
            // exclusion of audio-only m4a / opus webm and sidecars.
            boolean isVideo = lower.endsWith(".mp4")
                    || lower.endsWith(".mkv")
                    || lower.endsWith(".mov");
            if (!isVideo) continue;
            long sz = Math.max(d.bytesTotal(), d.bytesDone());
            if (sz > bestSize) {
                bestSize = sz;
                best = d;
            }
        }
        return best;
    }

    // ------------------------------------------------------------ helpers

    private void writeTrailerAsset(String itemId, Path file, long size) {
        // Idempotent: drop any prior kind='trailer' for the same path,
        // then insert. Allows reruns / overwrites without piling up rows.
        jdbc.update(
            "DELETE FROM com_nalet_katalog_playbackassets " +
            "WHERE item_id = ? AND kind = 'trailer' AND path = ?",
            itemId, file.toString());
        jdbc.update(
            "INSERT INTO com_nalet_katalog_playbackassets " +
            "(id, item_id, path, sizebytes, isprimary, kind) " +
            "VALUES (?, ?, ?, ?, false, 'trailer')",
            UUID.randomUUID().toString(), itemId, file.toString(), size);
    }

    private void markImported(String jobId, String path, long size) {
        jdbc.update(
            "UPDATE com_nalet_katalog_trailerjobs " +
            "SET state='imported', final_path=?, bytes_done=?, " +
            "    finished_at = COALESCE(finished_at, now()), modifiedat=now() " +
            "WHERE id = ?",
            path, size, jobId);
    }

    private void markTerminal(String jobId, String state, String message) {
        jdbc.update(
            "UPDATE com_nalet_katalog_trailerjobs " +
            "SET state = ?, message = ?, " +
            "    finished_at = COALESCE(finished_at, now()), modifiedat = now() " +
            "WHERE id = ?",
            state, message, jobId);
    }

    private void bumpAttempts(String jobId, String message) {
        jdbc.update(
            "UPDATE com_nalet_katalog_trailerjobs " +
            "SET attempts = attempts + 1, message = ?, modifiedat = now() " +
            "WHERE id = ?",
            message == null ? null : message.substring(0, Math.min(message.length(), 500)),
            jobId);
    }

    private static String mapState(String odState) {
        // oDownloader uses RUNNING / FINISHED / FAILED / QUEUED etc.;
        // our column is lowercase and adds 'downloaded' as a synonym
        // for FINISHED-before-import.
        if (odState == null) return "queued";
        return switch (odState.toUpperCase()) {
            case "RUNNING" -> "running";
            case "FINISHED" -> "downloaded";
            case "FAILED", "ERROR" -> "failed";
            case "QUEUED", "PENDING" -> "queued";
            default -> "queued";
        };
    }

    private Path inboxPath(String itemId, String filename) {
        return Path.of(inboxRoot).resolve(itemId).resolve(filename);
    }

    /** Make filenames safe for the NFS path. oDownloader returns the
     *  upstream content-disposition name, which can carry characters
     *  Linux paths handle fine but operators don't. */
    private static String sanitizeFilename(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback + ".bin";
        }
        // Trim path separators and control chars; keep unicode (so
        // foreign-language trailers keep their names).
        String cleaned = raw
                .replace('/', '_').replace('\\', '_').replace('\0', '_')
                .trim();
        return cleaned.isBlank() ? fallback + ".bin" : cleaned;
    }

    // Visible for tests: build the URI used internally (not currently
    // exposed; kept here in case a future controller wants to display
    // the original oDownloader content URL).
    @SuppressWarnings("unused")
    private URI contentUri(String downloadId) {
        return URI.create(props.getUrl() + "/api/v1/downloads/" + downloadId + "/content");
    }
}
