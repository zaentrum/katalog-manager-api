-- katalog: tiny lookup table for the enrichmentStatus dropdown on the
-- Fiori filter bar. Five static codes mirroring the five values that
-- EnrichmentService and NfsScanner write to Items.enrichmentStatus.
--
-- CAP exposes this via KatalogService_EnrichmentStatusCodes; the value-help
-- annotation on Movies/Series/Items.enrichmentStatus points the filter bar
-- at it. Read-only at runtime — no Java/CDS code mutates this table.

BEGIN;

CREATE TABLE IF NOT EXISTS com_nalet_katalog_EnrichmentStatusCodes (
  code VARCHAR(20) NOT NULL,
  name VARCHAR(40),
  PRIMARY KEY(code)
);

INSERT INTO com_nalet_katalog_EnrichmentStatusCodes (code, name) VALUES
  ('pending',     'Pending'),
  ('in_progress', 'In Progress'),
  ('done',        'Done'),
  ('failed',      'Failed'),
  ('not_found',   'Not Found')
ON CONFLICT (code) DO UPDATE SET name = EXCLUDED.name;

CREATE OR REPLACE VIEW KatalogService_EnrichmentStatusCodes AS
SELECT
  EnrichmentStatusCodes_0.code,
  EnrichmentStatusCodes_0.name
FROM com_nalet_katalog_EnrichmentStatusCodes AS EnrichmentStatusCodes_0;

GRANT SELECT ON com_nalet_katalog_EnrichmentStatusCodes TO cloud_katalog;
GRANT SELECT ON KatalogService_EnrichmentStatusCodes    TO cloud_katalog;

COMMIT;
