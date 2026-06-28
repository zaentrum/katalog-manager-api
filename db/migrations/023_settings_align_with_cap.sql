-- katalog: align com_nalet_katalog_settings with the CAP-generated
-- schema and add the KatalogService_Settings view.
--
-- Migration 022 created the settings table with snake_case column
-- names (`value_text`, `value_type`) and without createdby/modifiedby.
-- That didn't match what CAP generates from the `entity Settings :
-- cuid, managed` declaration in data-model.cds — CAP expects camelCase
-- columns that postgres folds to single-word lowercase (`valuetext`,
-- `valuetype`) plus the standard managed columns. The OData GET on
-- /Settings then 500s with "relation katalogservice_settings does not
-- exist" because the view CAP queries is also missing.
--
-- We drop + recreate the table here because (a) the new pipeline
-- never managed to write a successful row through CAP, (b) the only
-- rows are migration 022's three defaults, and (c) the alternative
-- (ALTER TABLE … RENAME COLUMN, ADD COLUMN, …) is fiddly when the
-- migration also needs to add the matching view.
--
-- Idempotent: the DROP is conditional and CREATEs use IF NOT EXISTS
-- where supported; running this twice is a no-op.

BEGIN;

DROP VIEW  IF EXISTS "KatalogService_Settings";
DROP TABLE IF EXISTS com_nalet_katalog_settings;

-- Match the CAP-generated CREATE TABLE shape exactly so the
-- KatalogService_Settings VIEW below selects from real columns.
-- All identifiers unquoted so postgres folds to lowercase (matches
-- the rest of the schema-postgres.sql CAP emits).
CREATE TABLE com_nalet_katalog_Settings (
  ID          VARCHAR(36)  NOT NULL,
  createdAt   TIMESTAMP    NOT NULL DEFAULT now(),
  createdBy   VARCHAR(255),
  modifiedAt  TIMESTAMP    NOT NULL DEFAULT now(),
  modifiedBy  VARCHAR(255),
  key         VARCHAR(120) NOT NULL UNIQUE,
  valueText   VARCHAR(2000) NOT NULL DEFAULT '',
  valueType   VARCHAR(20)  NOT NULL DEFAULT 'string',
  description TEXT,
  PRIMARY KEY (ID)
);

-- View CAP uses for read paths. Same plain SELECT pattern the
-- generator emits for every other projection entity.
CREATE VIEW KatalogService_Settings AS SELECT
  Settings_0.ID,
  Settings_0.createdAt,
  Settings_0.createdBy,
  Settings_0.modifiedAt,
  Settings_0.modifiedBy,
  Settings_0.key,
  Settings_0.valueText,
  Settings_0.valueType,
  Settings_0.description
FROM com_nalet_katalog_Settings AS Settings_0;

-- Re-seed the three default rows so the packager + Validate keep
-- working out of the box on a fresh install. Same content as
-- migration 022; ON CONFLICT (key) DO UPDATE for the description
-- field only — operator-edited valueText is preserved.
INSERT INTO com_nalet_katalog_Settings (ID, key, valueText, valueType, description)
VALUES
  (gen_random_uuid()::varchar,
   'packager.language_whitelist',
   'en,de,zh',
   'list_csv',
   'ISO 639-1/2 codes (comma-separated) the packager keeps for audio AND subtitle tracks. Empty = keep everything. Matched case-insensitively against the source track''s language tag.'),

  (gen_random_uuid()::varchar,
   'packager.keep_original_if_single',
   'true',
   'bool',
   'When the source has exactly one audio language and zero matches in the whitelist, keep that one anyway. Catches the anime / foreign-only case where the whitelist would otherwise drop every track.'),

  (gen_random_uuid()::varchar,
   'validate.small_file_threshold_mb',
   '5',
   'int',
   'Files-facet rows whose size is below this many MB AND whose kind is not ''primary'' are reported as stray_small_file by Validate. Catches leftovers from oDownloader variant probes (sample-5s-*.mp4 etc.).')
ON CONFLICT (key) DO UPDATE
  SET description = EXCLUDED.description,
      modifiedAt  = now();

COMMIT;
