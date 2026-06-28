package com.nalet.katalog.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Read side of the download CQRS split: projects the gateway's
 * stube.download.client.{started,progress,completed,failed} events into the
 * DownloadJobs table that the Fiori "Downloads" tile reads.
 *
 * The gateway's poll loop is the durable signal — its own in-memory job list
 * is lost on restart, so Kafka + this projection are the source of truth for
 * what the operator sees. v1 wire format is JSON (gateway events.go); the
 * field names below mirror its snake_case structs exactly.
 *
 * Bean only exists when download-gateway.events-enabled=true so the default /
 * dev profile (no broker) boots without a Kafka consumer.
 */
@Component
@ConditionalOnProperty(prefix = "download-gateway", name = "events-enabled", havingValue = "true")
public class DownloadEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(DownloadEventConsumer.class);
    private static final ObjectMapper OM = new ObjectMapper();

    private final JdbcTemplate jdbc;

    public DownloadEventConsumer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        log.info("download event consumer active (projecting stube.download.client.* -> DownloadJobs)");
    }

    @KafkaListener(
            topicPattern = "stube\\.download\\.client\\..*",
            groupId = "${download-gateway.kafka.group-id:stube-katalog-manager}",
            containerFactory = "downloadKafkaListenerContainerFactory")
    public void onEvent(@Payload(required = false) String payload,
                        @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
        if (payload == null || payload.isBlank()) {
            return;
        }
        try {
            JsonNode e = OM.readTree(payload);
            String kind = topic.substring(topic.lastIndexOf('.') + 1);
            String adapter = text(e, "adapter");
            String clientId = text(e, "client_id");
            if (adapter == null || clientId == null) {
                log.warn("dropping {} event with no adapter/client_id: {}", kind, excerpt(payload));
                return;
            }
            switch (kind) {
                case "started"   -> onStarted(adapter, clientId, e);
                case "progress"  -> onProgress(adapter, clientId, e);
                case "completed" -> onCompleted(adapter, clientId, e);
                case "failed"    -> onFailed(adapter, clientId, e);
                default          -> log.debug("ignoring unknown download event kind '{}'", kind);
            }
        } catch (Exception ex) {
            // Never let a poison message stall the partition — log and move on.
            log.warn("failed to project download event from {}: {}", topic, ex.getMessage());
        }
    }

    // -------------------------------------------------------------- handlers

    private void onStarted(String adapter, String clientId, JsonNode e) {
        upsertCore(adapter, clientId,
                text(e, "title"), text(e, "wanted_item_id"),
                "queued", null,
                longOrNull(e, "size_bytes"),
                tsMs(e, "started_at"), tsMs(e, "started_at"));
    }

    private void onProgress(String adapter, String clientId, JsonNode e) {
        String state = e.hasNonNull("state") ? e.get("state").asText() : "downloading";
        Timestamp now = tsMs(e, "emitted_at");
        jdbc.update(
            "INSERT INTO com_nalet_katalog_DownloadJobs " +
            "(ID, createdAt, adapter, clientJobId, state, progressPct, downloadedBytes, " +
            " sizeBytes, speedBps, etaSec, lastEventAt) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT (adapter, clientJobId) DO UPDATE SET " +
            "  state = CASE WHEN com_nalet_katalog_DownloadJobs.state IN ('completed','failed') " +
            "               THEN com_nalet_katalog_DownloadJobs.state ELSE EXCLUDED.state END, " +
            "  progressPct = EXCLUDED.progressPct, " +
            "  downloadedBytes = EXCLUDED.downloadedBytes, " +
            "  sizeBytes = COALESCE(EXCLUDED.sizeBytes, com_nalet_katalog_DownloadJobs.sizeBytes), " +
            "  speedBps = EXCLUDED.speedBps, " +
            "  etaSec = EXCLUDED.etaSec, " +
            "  lastEventAt = EXCLUDED.lastEventAt",
            derivedId(adapter, clientId), now, adapter, clientId, state,
            doubleOrZero(e, "progress_pct"), longOrZero(e, "downloaded_bytes"),
            longOrNull(e, "size_bytes"), longOrNull(e, "speed_bps"), intOrNull(e, "eta_sec"),
            now);
    }

    private void onCompleted(String adapter, String clientId, JsonNode e) {
        String files = e.has("files") ? e.get("files").toString() : "[]";
        Timestamp now = tsMs(e, "completed_at");
        jdbc.update(
            "INSERT INTO com_nalet_katalog_DownloadJobs " +
            "(ID, createdAt, adapter, clientJobId, wantedItemId, state, progressPct, " +
            " sizeBytes, files, completedAt, lastEventAt) " +
            "VALUES (?, ?, ?, ?, ?, 'completed', 100, ?, ?, ?, ?) " +
            "ON CONFLICT (adapter, clientJobId) DO UPDATE SET " +
            "  state = 'completed', progressPct = 100, " +
            "  wantedItemId = COALESCE(EXCLUDED.wantedItemId, com_nalet_katalog_DownloadJobs.wantedItemId), " +
            "  sizeBytes = COALESCE(EXCLUDED.sizeBytes, com_nalet_katalog_DownloadJobs.sizeBytes), " +
            "  files = EXCLUDED.files, completedAt = EXCLUDED.completedAt, " +
            "  lastEventAt = EXCLUDED.lastEventAt",
            derivedId(adapter, clientId), now, adapter, clientId, text(e, "wanted_item_id"),
            longOrNull(e, "size_bytes"), files, now, now);
    }

    private void onFailed(String adapter, String clientId, JsonNode e) {
        Timestamp now = tsMs(e, "failed_at");
        jdbc.update(
            "INSERT INTO com_nalet_katalog_DownloadJobs " +
            "(ID, createdAt, adapter, clientJobId, state, errorMessage, lastEventAt) " +
            "VALUES (?, ?, ?, ?, 'failed', ?, ?) " +
            "ON CONFLICT (adapter, clientJobId) DO UPDATE SET " +
            "  state = 'failed', errorMessage = EXCLUDED.errorMessage, " +
            "  lastEventAt = EXCLUDED.lastEventAt",
            derivedId(adapter, clientId), now, adapter, clientId, text(e, "error"), now);
    }

    /** Insert-or-touch the identity + title columns (started + a safety net). */
    private void upsertCore(String adapter, String clientId, String title, String wantedItemId,
                            String state, Double progressPct, Long sizeBytes,
                            Timestamp startedAt, Timestamp lastEventAt) {
        jdbc.update(
            "INSERT INTO com_nalet_katalog_DownloadJobs " +
            "(ID, createdAt, adapter, clientJobId, title, wantedItemId, state, progressPct, " +
            " sizeBytes, startedAt, lastEventAt) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT (adapter, clientJobId) DO UPDATE SET " +
            "  title = COALESCE(EXCLUDED.title, com_nalet_katalog_DownloadJobs.title), " +
            "  wantedItemId = COALESCE(EXCLUDED.wantedItemId, com_nalet_katalog_DownloadJobs.wantedItemId), " +
            "  startedAt = COALESCE(com_nalet_katalog_DownloadJobs.startedAt, EXCLUDED.startedAt), " +
            "  lastEventAt = EXCLUDED.lastEventAt",
            derivedId(adapter, clientId), lastEventAt, adapter, clientId, title, wantedItemId,
            state, progressPct == null ? 0d : progressPct, sizeBytes, startedAt, lastEventAt);
    }

    // -------------------------------------------------------------- helpers

    /** Deterministic UUID from the gateway's (adapter, client_id) composite key. */
    private static String derivedId(String adapter, String clientId) {
        return UUID.nameUUIDFromBytes((adapter + ":" + clientId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String text(JsonNode e, String f) {
        return e.hasNonNull(f) && !e.get(f).asText().isEmpty() ? e.get(f).asText() : null;
    }
    private static Long longOrNull(JsonNode e, String f) {
        return e.hasNonNull(f) ? e.get(f).asLong() : null;
    }
    private static long longOrZero(JsonNode e, String f) {
        return e.hasNonNull(f) ? e.get(f).asLong() : 0L;
    }
    private static Integer intOrNull(JsonNode e, String f) {
        return e.hasNonNull(f) ? e.get(f).asInt() : null;
    }
    private static double doubleOrZero(JsonNode e, String f) {
        return e.hasNonNull(f) ? e.get(f).asDouble() : 0d;
    }
    /** Epoch-millis field -> Timestamp; falls back to now() if absent/zero. */
    private static Timestamp tsMs(JsonNode e, String f) {
        long ms = e.hasNonNull(f) ? e.get(f).asLong() : 0L;
        return Timestamp.from(ms > 0 ? Instant.ofEpochMilli(ms) : Instant.now());
    }
    private static String excerpt(String s) {
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }
}
