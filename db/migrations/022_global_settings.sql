-- katalog: global key/value settings used by the packager (language
-- whitelist, anime-single-language fallback) and ItemActionsController
-- (Validate cleanup thresholds). One row per logical setting; the value
-- column carries either a scalar or a JSON-encoded list depending on
-- the key's schema.
--
-- Design:
--   * `key` is a stable string ID (`packager.language_whitelist`, …).
--     No surrogate UUID — operator-visible keys are easier to debug.
--   * `value_text` stores the canonical representation. For list-typed
--     keys (language whitelist) the value is a comma-separated string
--     so the Settings Fiori form can edit it as a plain text input;
--     the packager splits on commas + lowercases.
--   * `value_type` is informational only (Fiori uses it to pick the
--     right control later, but the storage layer is text). Allowed:
--       'string' | 'list_csv' | 'bool' | 'int' | 'float'
--   * Default rows are inserted unconditionally; the upsert lets
--     operators rerun the migration without clobbering edited values.
--
-- These keys are read at runtime — there is no compile-time coupling
-- to the Java side. Adding a new key here is one INSERT and one
-- consumer change away.

CREATE TABLE IF NOT EXISTS com_nalet_katalog_settings (
  id          varchar(36)  PRIMARY KEY,
  createdat   timestamp    NOT NULL DEFAULT now(),
  modifiedat  timestamp    NOT NULL DEFAULT now(),
  key         varchar(120) NOT NULL UNIQUE,
  value_text  text         NOT NULL DEFAULT '',
  value_type  varchar(20)  NOT NULL DEFAULT 'string',
  description text         NOT NULL DEFAULT ''
);

-- Default settings. ON CONFLICT (key) DO NOTHING — preserve any
-- operator edits across re-runs of the migration. The description
-- column is intentionally written every time so docs in the Settings
-- form stay current with the migration file.
INSERT INTO com_nalet_katalog_settings (id, key, value_text, value_type, description)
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
    modifiedat  = now();

-- NOTE: No schema change on com_nalet_katalog_subtitleassets here.
-- That table is owned by `postgres`, not `cloud_katalog`, so a plain
-- ALTER fails with "must be owner of table". Per-track visibility
-- lives in manifest.json (read by the stream service + chino-beta
-- player). If the Fiori Files facet ever needs the flag too, the
-- column can be added in a postgres-owner-run migration; in the
-- meantime nothing downstream is blocked.
