package com.nalet.katalog.manager.web;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Service-to-service REST surface for the catalog manager.
 *
 * <p>This is the write-side entrypoint that sibling zaentrum services call
 * when they need to mutate catalog state without going through the Fiori
 * UI. Read-only consumers should hit {@code katalog-api} instead; this
 * controller is gated on the {@code cloud_katalog_admin} role.
 *
 * <p>TODO: expose write endpoints for:
 * <ul>
 *   <li>{@code acquire} - register newly-discovered candidate items,
 *       confirm release group + quality profile matches.</li>
 *   <li>{@code subtitles} - attach a downloaded subtitle blob to an item.</li>
 *   <li>{@code katalog-ingest} - bulk-upsert items from a scheduled
 *       Kafka consume cycle. Idempotent by external id.</li>
 *   <li>{@code metadata-enricher} - patch metadata fields with values
 *       computed from the LLM enrichment job.</li>
 * </ul>
 *
 * <p>Each endpoint must:
 * <ul>
 *   <li>Validate the caller's service account audience claim (the
 *       per-service Keycloak client id).</li>
 *   <li>Emit an audit log line per mutation.</li>
 *   <li>Produce a corresponding {@code stube.library.item.*} Kafka
 *       event after the DB write commits.</li>
 * </ul>
 */
@RestController
@RequestMapping("/svc/v1")
public class KatalogManagerRestController {
    // TODO: inject CdsRuntime / JdbcTemplate / KafkaProducer once endpoints land.
}
