package com.nalet.katalog.web;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nalet.katalog.scanner.NfsScanner;

/**
 * Manual NFS scan trigger + status. Authorization is enforced by the Spring
 * Security filter chain (JWT with audience=katalog).
 */
@RestController
@RequestMapping("/api/scan")
public class ScanController {

  private static final Logger log = LoggerFactory.getLogger(ScanController.class);

  private final JdbcTemplate jdbc;
  private final NfsScanner scanner;
  private final ExecutorService scanExecutor;

  public ScanController(JdbcTemplate jdbc, NfsScanner scanner) {
    this.jdbc = jdbc;
    this.scanner = scanner;
    this.scanExecutor = Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "katalog-scan");
      t.setDaemon(true);
      return t;
    });
  }

  @PostMapping
  public ResponseEntity<Map<String, Object>> trigger(@RequestParam(value = "source", defaultValue = "nfs") String source) {
    if (!"nfs".equals(source)) {
      return ResponseEntity.status(HttpStatus.BAD_REQUEST)
          .body(Map.of("error", "unsupported scan source: " + source));
    }

    String jobId = UUID.randomUUID().toString();
    Timestamp now = Timestamp.from(Instant.now());
    jdbc.update(
        "INSERT INTO com_nalet_katalog_scanjobs " +
        "(id, source, status, startedat, filesseen, itemsinserted, itemsupdated) " +
        "VALUES (?, ?, 'running', ?, 0, 0, 0)",
        jobId, source, now);

    final String fixedJobId = jobId;
    scanExecutor.submit(() -> runScan(fixedJobId));

    Map<String, Object> resp = new LinkedHashMap<>();
    resp.put("ID", jobId);
    resp.put("source", source);
    resp.put("status", "running");
    resp.put("startedAt", now.toString());
    return ResponseEntity.accepted().body(resp);
  }

  @GetMapping("/{id}")
  public ResponseEntity<Map<String, Object>> get(@PathVariable("id") String id) {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT id, source, status, startedat, finishedat, errormessage, " +
        " filesseen, itemsinserted, itemsupdated FROM com_nalet_katalog_scanjobs WHERE id = ?", id);
    if (rows.isEmpty()) return ResponseEntity.notFound().build();
    return ResponseEntity.ok(rows.get(0));
  }

  @GetMapping
  public List<Map<String, Object>> list(@RequestParam(value = "limit", defaultValue = "50") int limit) {
    int lim = limit <= 0 || limit > 200 ? 50 : limit;
    return jdbc.queryForList(
        "SELECT id, source, status, startedat, finishedat, errormessage, " +
        " filesseen, itemsinserted, itemsupdated FROM com_nalet_katalog_scanjobs " +
        " ORDER BY startedat DESC LIMIT ?", lim);
  }

  private void runScan(String jobId) {
    try {
      NfsScanner.Result result = scanner.scan();
      Timestamp end = Timestamp.from(Instant.now());
      jdbc.update(
          "UPDATE com_nalet_katalog_scanjobs SET status='done', finishedat=?, filesseen=?, itemsinserted=?, itemsupdated=? WHERE id=?",
          end, result.filesSeen, result.itemsInserted, result.itemsUpdated, jobId);
      log.info("scan job {} done: {} files, {} inserted, {} updated", jobId,
          result.filesSeen, result.itemsInserted, result.itemsUpdated);
    } catch (Exception e) {
      Timestamp end = Timestamp.from(Instant.now());
      String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      jdbc.update(
          "UPDATE com_nalet_katalog_scanjobs SET status='failed', finishedat=?, errormessage=? WHERE id=?",
          end, msg, jobId);
      log.error("scan job {} failed", jobId, e);
    }
  }
}
