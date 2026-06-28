package com.nalet.katalog.odownloader;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Thin client over oDownloader's REST API (v1).
 *
 * Calls hit the in-cluster Service hostname so we bypass the public route
 * + oauth2-proxy; the daemon's direct API port accepts a static bearer
 * token (see {@link OdownloaderProperties}).
 *
 * Methods exposed:
 *
 *   addLinks(urls, packageName)
 *       Queue one or more URLs as a package with autostart=true. Returns
 *       the JSON `AddLinksResult`, which carries the new link IDs.
 *
 *   listDownloadsByPackage(packageId)
 *       Read the current state of every link in a package. Used by the
 *       ingestion poller to spot FINISHED entries.
 *
 *   streamContent(downloadId, sink)
 *       Stream the finished file bytes to the given Sink (typically a
 *       BufferedOutputStream over an NFS path).
 *
 * Everything is best-effort: failures are logged at WARN with the
 * response body excerpt, and methods return null/empty rather than
 * throwing — the caller is the ingestion service, which retries on the
 * next poll anyway.
 */
@Component
@EnableConfigurationProperties(OdownloaderProperties.class)
public class OdownloaderClient {

    private static final Logger log = LoggerFactory.getLogger(OdownloaderClient.class);
    private static final ObjectMapper OM = new ObjectMapper();

    private final OdownloaderProperties props;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public OdownloaderClient(OdownloaderProperties props) {
        this.props = props;
        log.info("oDownloader integration {} (url={})",
                props.isEnabled() ? "enabled" : "disabled (missing url or token)",
                props.getUrl().isBlank() ? "<unset>" : props.getUrl());
    }

    public boolean isEnabled() {
        return props.isEnabled();
    }

    // -------------------------------------------------------------- DTOs

    /** Mirror of oDownloader's AddLinksResult.
     *
     *  Note: a single source URL frequently expands into multiple
     *  downloads — YouTube via the JD plugin returns 5 variants
     *  (.srt subtitle, .txt description, .jpg thumbnail, .m4a audio,
     *  .mp4 video). The daemon returns them as `downloadIds`; we
     *  don't try to match individual IDs back to the source URL up
     *  front, because the URL ↔ downloadId mapping isn't 1:1 and
     *  picking the right variant needs the *bytesTotal / name* we
     *  only get from listDownloadsByPackage. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AddLinksResult(String packageId, List<String> downloadIds) {}

    /** Subset of DownloadLinkView used by the importer. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DownloadStatus(
            String id, String packageId, String name,
            long bytesDone, long bytesTotal, long speedBytesPerSecond,
            String state, String message) {}

    // ------------------------------------------------------------ public

    /** Enqueue links as a single package. Returns null when integration
     *  is disabled or the daemon refuses the request. */
    public AddLinksResult addLinks(List<String> urls, String packageName, String comment) {
        if (!isEnabled()) return null;
        Map<String, Object> body = Map.of(
                "urls", urls,
                "packageName", packageName == null ? "" : packageName,
                "comment", comment == null ? "" : comment,
                "autostart", true
        );
        HttpResponse<String> resp = post("/api/v1/links/add", body);
        if (resp == null || resp.statusCode() >= 400) {
            log.warn("oDownloader.addLinks failed http={} body={}",
                    resp == null ? -1 : resp.statusCode(),
                    resp == null ? "" : resp.body().substring(0, Math.min(resp.body().length(), 300)));
            return null;
        }
        try {
            return OM.readValue(resp.body(), AddLinksResult.class);
        } catch (IOException e) {
            log.warn("oDownloader.addLinks parse error: {}", e.getMessage());
            return null;
        }
    }

    /** List the current state of every link inside a package. */
    public List<DownloadStatus> listDownloadsByPackage(String packageId) {
        if (!isEnabled() || packageId == null || packageId.isBlank()) return List.of();
        String q = "?packageId=" + URLEncoder.encode(packageId, StandardCharsets.UTF_8) + "&size=200";
        HttpResponse<String> resp = get("/api/v1/downloads" + q);
        if (resp == null || resp.statusCode() >= 400) {
            log.warn("oDownloader.listDownloadsByPackage failed http={} body={}",
                    resp == null ? -1 : resp.statusCode(),
                    resp == null ? "" : resp.body().substring(0, Math.min(resp.body().length(), 300)));
            return List.of();
        }
        try {
            JsonNode root = OM.readTree(resp.body());
            JsonNode items = root.path("items");
            List<DownloadStatus> out = new ArrayList<>(items.size());
            for (JsonNode it : items) {
                out.add(OM.treeToValue(it, DownloadStatus.class));
            }
            return out;
        } catch (IOException e) {
            log.warn("oDownloader.listDownloadsByPackage parse error: {}", e.getMessage());
            return List.of();
        }
    }

    /** Get one download's current state — used to confirm FINISHED
     *  immediately before opening the content stream. */
    public DownloadStatus getDownload(String downloadId) {
        if (!isEnabled()) return null;
        HttpResponse<String> resp = get("/api/v1/downloads/" + URLEncoder.encode(downloadId, StandardCharsets.UTF_8));
        if (resp == null || resp.statusCode() >= 400) {
            return null;
        }
        try {
            return OM.readValue(resp.body(), DownloadStatus.class);
        } catch (IOException e) {
            log.warn("oDownloader.getDownload parse error: {}", e.getMessage());
            return null;
        }
    }

    /** Stream the finished file bytes back to the caller. The caller
     *  is responsible for closing the returned InputStream after
     *  draining it; we deliberately don't try-with-resources here. */
    public InputStream openContent(String downloadId) throws IOException, InterruptedException {
        if (!isEnabled()) return null;
        HttpRequest req = HttpRequest.newBuilder(uri("/api/v1/downloads/"
                        + URLEncoder.encode(downloadId, StandardCharsets.UTF_8) + "/content"))
                .header("Authorization", "Bearer " + props.getToken())
                .GET()
                .build();
        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() >= 400) {
            log.warn("oDownloader.openContent http={} downloadId={}", resp.statusCode(), downloadId);
            resp.body().close();
            return null;
        }
        return resp.body();
    }

    // ----------------------------------------------------------- internal

    private HttpResponse<String> get(String path) {
        try {
            HttpRequest req = HttpRequest.newBuilder(uri(path))
                    .header("Authorization", "Bearer " + props.getToken())
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            return http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("oDownloader GET {} failed: {}", path, e.getMessage());
            return null;
        }
    }

    private HttpResponse<String> post(String path, Object body) {
        try {
            String json = OM.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder(uri(path))
                    .header("Authorization", "Bearer " + props.getToken())
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            return http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("oDownloader POST {} failed: {}", path, e.getMessage());
            return null;
        }
    }

    private URI uri(String path) {
        return URI.create(props.getUrl().replaceAll("/+$", "") + path);
    }
}
