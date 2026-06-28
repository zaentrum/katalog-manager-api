package com.nalet.katalog.web;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import com.nalet.katalog.download.DownloadGatewayClient;

/**
 * Command side of the Fiori "Downloads" tile. The List Report's
 * "New download" / "Cancel" buttons hit these endpoints, which forward to the
 * download-gateway. Reads do NOT come here — the tile binds the DownloadJobs
 * OData entity (the Kafka projection); this controller never queries it.
 *
 * Hit via the /katalog-api/ prefix the console reverse-proxy adds; auth is the
 * existing JWT resource-server filter chain (same as ItemActionsController).
 */
@Controller
@RequestMapping("/api/downloads")
public class DownloadConsoleController {

    private static final Logger log = LoggerFactory.getLogger(DownloadConsoleController.class);

    private final DownloadGatewayClient gateway;

    public DownloadConsoleController(DownloadGatewayClient gateway) {
        this.gateway = gateway;
    }

    /**
     * Enqueue a download. Body: { adapter, source, title?, wantedItemId? }.
     * `adapter` selects the client (odownloader | qbittorrent | nzbget) and
     * `source` is the URL / magnet / NZB the client understands.
     */
    @PostMapping
    @ResponseBody
    public ResponseEntity<Map<String, Object>> add(@RequestBody Map<String, Object> body) {
        String adapter = str(body, "adapter");
        String source = str(body, "source");
        String title = str(body, "title");
        String wantedItemId = str(body, "wantedItemId");
        if (adapter.isBlank() || source.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "adapter and source are required"));
        }
        try {
            Map<String, Object> res = gateway.add(adapter, source, title, wantedItemId);
            log.info("enqueued download via {}: {}", adapter, res.get("client_job_id"));
            return ResponseEntity.accepted().body(Map.of(
                    "ok", true,
                    "adapter", adapter,
                    "clientJobId", res.getOrDefault("client_job_id", ""),
                    "message", "Queued on " + adapter));
        } catch (DownloadGatewayClient.GatewayException e) {
            log.warn("download add failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", e.getMessage()));
        }
    }

    /** Cancel / remove a job by its (adapter, clientJobId) identity. */
    @DeleteMapping("/{adapter}/{clientJobId}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> cancel(
            @PathVariable("adapter") String adapter,
            @PathVariable("clientJobId") String clientJobId) {
        try {
            gateway.remove(adapter, clientJobId);
            return ResponseEntity.ok(Map.of("ok", true, "message", "Cancelled"));
        } catch (DownloadGatewayClient.GatewayException e) {
            log.warn("download cancel failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", e.getMessage()));
        }
    }

    /** Which adapters the gateway has configured — drives the dialog's dropdown. */
    @GetMapping("/clients")
    @ResponseBody
    public ResponseEntity<String> clients() {
        return ResponseEntity.ok(gateway.clients());
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : v.toString().trim();
    }
}
