package com.nalet.katalog.handlers;

import com.sap.cds.services.handler.EventHandler;
import com.sap.cds.services.handler.annotations.ServiceName;
import org.springframework.stereotype.Component;

/**
 * Placeholder CAP event handler for KatalogService. Custom unbound actions
 * (search, scan trigger) are served via Spring REST at `/api/search` and
 * `/api/scan` instead of OData actions — same pattern as alm's AiController.
 * Keeping this class so CAP can pick up @Before/@After/@On handlers on the
 * standard CRUD events as the catalog grows (e.g. recording lifecycle changes
 * or fanning out `library.item.*` events once NATS arrives).
 */
@Component
@ServiceName("KatalogService")
public class KatalogServiceHandler implements EventHandler {
}
