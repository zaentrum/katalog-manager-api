package com.nalet.katalog.web;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Shared upsert helper for the {@code com_nalet_katalog_itemprocessingsteps}
 * audit table. Both the analyzer service (per-pipeline) and the TMDB
 * enrichment service write step rows; centralising the SQL + validation
 * here keeps the schema in one place and lets the two callers share the
 * same type-cast quirks (postgres infers {@code ?} placeholders inside
 * CASE branches as {@code text} without explicit {@code ::timestamp}).
 */
@Service
public class ProcessingStepService {

  public static final Set<String> ALLOWED_STATUS = Set.of(
      "pending", "in_progress", "done", "failed", "skipped", "not_applicable");

  /** Step names recognised by the analyzer + enrichment + transcoder +
   *  packager services. Two video-prep steps:
   *    transcode  — owned by katalog-transcoder (GPU). Re-encode video to
   *                 HEVC NVENC when source isn't already HEVC. Skipped
   *                 (not_applicable) when source is already HEVC.
   *    package    — owned by katalog-packager (CPU). shaka-package the
   *                 prepared (or skipped) source into the CMAF/HLS tree.
   *                 transcode → package is a strict chain: package only
   *                 becomes pending after transcode reaches done/n_a. */
  public static final Set<String> ALLOWED_STEPS = Set.of(
      "scan", "tmdb", "tidb", "chapter", "chromaprint",
      "blackframe", "silence", "subtitle", "transcode", "package");

  private final JdbcTemplate jdbc;

  public ProcessingStepService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Idempotent upsert of one (item, step) row. Sticky {@code startedAt} on
   * the first transition into {@code in_progress}; sticky {@code finishedAt}
   * on the first transition into a terminal status; {@code attempts}
   * auto-increments on every conflict.
   *
   * @return the number of affected rows (1 for insert or update of an
   *         existing row; 0 only on database failure).
   * @throws IllegalArgumentException for unknown step / status.
   */
  public int upsert(String itemId, String step, String status, String error, String details) {
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("itemId is required");
    }
    if (!ALLOWED_STEPS.contains(step)) {
      throw new IllegalArgumentException("unknown step: " + step + "; allowed=" + ALLOWED_STEPS);
    }
    if (!ALLOWED_STATUS.contains(status)) {
      throw new IllegalArgumentException("unknown status: " + status + "; allowed=" + ALLOWED_STATUS);
    }
    String safeError = error;
    if (safeError != null && safeError.length() > 500) safeError = safeError.substring(0, 500);

    Timestamp now = Timestamp.from(Instant.now());
    // Explicit `::timestamp` casts on every `?` that binds a Timestamp
    // inside a CASE branch. Without them postgres looks at the
    // `WHEN ? = 'in_progress'` comparator and infers ALL the
    // placeholders in the CASE expression as `text` — including the THEN
    // value — which 500s with "expression is of type text" the first
    // time we try to write to a `timestamp` column.
    return jdbc.update(
        "INSERT INTO com_nalet_katalog_itemprocessingsteps " +
        "       (id, createdat, item_id, step, status, startedat, finishedat, attempts, error, details) " +
        "VALUES (gen_random_uuid()::varchar, ?::timestamp, ?, ?, ?, " +
        "        CASE WHEN ? = 'in_progress' THEN ?::timestamp ELSE NULL END, " +
        "        CASE WHEN ? IN ('done','failed','skipped') THEN ?::timestamp ELSE NULL END, " +
        "        1, ?, ?) " +
        "ON CONFLICT (item_id, step) DO UPDATE SET " +
        "  status = EXCLUDED.status, " +
        "  modifiedat = ?::timestamp, " +
        "  attempts = com_nalet_katalog_itemprocessingsteps.attempts + 1, " +
        "  startedat = CASE WHEN EXCLUDED.status = 'in_progress' AND com_nalet_katalog_itemprocessingsteps.startedat IS NULL " +
        "                   THEN ?::timestamp ELSE com_nalet_katalog_itemprocessingsteps.startedat END, " +
        "  finishedat = CASE WHEN EXCLUDED.status IN ('done','failed','skipped') THEN ?::timestamp " +
        "                    ELSE com_nalet_katalog_itemprocessingsteps.finishedat END, " +
        "  error = EXCLUDED.error, " +
        "  details = EXCLUDED.details",
        now, itemId, step, status,
        status, now,
        status, now,
        safeError, details,
        now,
        now,
        now);
  }

  /**
   * Bulk-reset every step row for the given items back to {@code pending}.
   * Used by the series-level analyzer reset endpoint when an operator
   * wants to force re-analysis under a new pipeline mix. Leaves
   * {@code attempts} bumped — the audit trail is preserved.
   */
  public int resetForItems(List<String> itemIds, Set<String> steps) {
    if (itemIds == null || itemIds.isEmpty() || steps == null || steps.isEmpty()) return 0;
    return jdbc.update(
        "UPDATE com_nalet_katalog_itemprocessingsteps SET " +
        "  status = 'pending', startedat = NULL, finishedat = NULL, error = NULL, " +
        "  modifiedat = now() " +
        "WHERE item_id = ANY (?) AND step = ANY (?)",
        itemIds.toArray(new String[0]),
        steps.toArray(new String[0]));
  }
}
