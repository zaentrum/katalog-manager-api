package com.nalet.katalog.download;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Command side of the download CQRS split: a thin client over the
 * download-gateway's REST control plane. Reads come the other way, through
 * Kafka ({@link DownloadEventConsumer}); this class only issues commands.
 *
 * Endpoints used:
 *   POST   /api/v1/downloads                  — enqueue (adapter, source, title)
 *   DELETE /api/v1/downloads/{adapter}/{id}   — cancel / remove
 *   GET    /api/v1/clients                     — which adapters are configured
 *
 * Calls hit the in-cluster Service hostname; the gateway is unauthenticated
 * inside the namespace (fronted by the console proxy + the OData service's
 * own auth on the way in). Failures throw {@link GatewayException} so the
 * REST controller can surface a concrete toast.
 */
@Component
@EnableConfigurationProperties(DownloadGatewayProperties.class)
public class DownloadGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(DownloadGatewayClient.class);
    private static final ObjectMapper OM = new ObjectMapper();

    private final DownloadGatewayProperties props;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public DownloadGatewayClient(DownloadGatewayProperties props) {
        this.props = props;
        log.info("download-gateway command client {} (url={})",
                props.isEnabled() ? "enabled" : "disabled (missing url)",
                props.getUrl().isBlank() ? "<unset>" : props.getUrl());
    }

    public boolean isEnabled() {
        return props.isEnabled();
    }

    /** Thrown on any non-2xx / transport error; carries an operator-readable message. */
    public static class GatewayException extends RuntimeException {
        public GatewayException(String message) { super(message); }
    }

    private void requireEnabled() {
        if (!props.isEnabled()) {
            throw new GatewayException("download-gateway integration is disabled (download-gateway.url unset)");
        }
    }

    /**
     * Enqueue a download. Returns the gateway's response body (adapter +
     * client_job_id) parsed into a Map so the controller can echo the id.
     */
    public Map<String, Object> add(String adapter, String source, String title, String wantedItemId) {
        requireEnabled();
        try {
            String body = OM.writeValueAsString(Map.of(
                    "adapter", adapter,
                    "source", source,
                    "title", title == null ? "" : title,
                    "wanted_item_id", wantedItemId == null ? "" : wantedItemId));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(props.getUrl() + "/api/v1/downloads"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new GatewayException("gateway add failed: HTTP " + resp.statusCode()
                        + " " + excerpt(resp.body()));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = OM.readValue(resp.body(), Map.class);
            return parsed;
        } catch (GatewayException e) {
            throw e;
        } catch (Exception e) {
            throw new GatewayException("gateway add error: " + e.getMessage());
        }
    }

    /** Cancel / remove a job by its (adapter, clientJobId) identity. */
    public void remove(String adapter, String clientJobId) {
        requireEnabled();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(props.getUrl() + "/api/v1/downloads/"
                            + enc(adapter) + "/" + enc(clientJobId)))
                    .timeout(Duration.ofSeconds(15))
                    .DELETE()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new GatewayException("gateway remove failed: HTTP " + resp.statusCode()
                        + " " + excerpt(resp.body()));
            }
        } catch (GatewayException e) {
            throw e;
        } catch (Exception e) {
            throw new GatewayException("gateway remove error: " + e.getMessage());
        }
    }

    /** List the adapters the gateway has configured (e.g. ["odownloader"]). */
    public String clients() {
        if (!props.isEnabled()) {
            return "[]";
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(props.getUrl() + "/api/v1/clients"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() / 100 == 2 ? resp.body() : "[]";
        } catch (Exception e) {
            log.warn("gateway clients() failed: {}", e.getMessage());
            return "[]";
        }
    }

    private static String enc(String s) {
        // Path segment encoding — clientJobIds are opaque (packageId / infohash).
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String excerpt(String body) {
        if (body == null) return "";
        return body.length() > 200 ? body.substring(0, 200) + "…" : body;
    }
}
