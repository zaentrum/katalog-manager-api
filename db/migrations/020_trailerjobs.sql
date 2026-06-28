-- katalog: per-item trailer download tracker.
--
-- Mirrors oDownloader's in-progress state into the catalog DB so we
-- survive pod restarts: when the TrailerActionsController fires a
-- /api/v1/links/add, the resulting downloadId is persisted here. A
-- @Scheduled poller (TrailerIngestionService) then walks every
-- non-terminal row every 15 s, asks oDownloader for the current
-- status, and on FINISHED streams the bytes into
-- /var/lib/katalog/packages/_inbox/{itemId}/{filename}, inserts a
-- PlaybackAsset kind='trailer', updates ItemTrailerLinks.localpath
-- and downloadedat, and flips state='imported'.
--
-- Why a separate table rather than reusing ItemTrailerLinks: the
-- TrailerLinks row is the *catalog of available trailers* (from TMDB
-- /videos); a download job is the *act of fetching one*, with its own
-- retry/timeout lifecycle. Mixing them would collapse two distinct
-- concerns into one row.
--
-- State machine:
--   queued     — POSTed to oDownloader, waiting for state to advance
--   running    — oDownloader reports active transfer
--   downloaded — oDownloader reports FINISHED; bytes still on its PVC
--   imported   — bytes copied into katalog-packages, PlaybackAsset row in
--   failed     — oDownloader reported FAILED, or import I/O error
--   timeout    — exceeded odownloader.timeout-minutes without finishing

BEGIN;

CREATE TABLE IF NOT EXISTS com_nalet_katalog_trailerjobs (
  id              VARCHAR(36)   PRIMARY KEY,
  createdat       TIMESTAMP     NOT NULL DEFAULT now(),
  modifiedat      TIMESTAMP     NOT NULL DEFAULT now(),
  item_id         VARCHAR(36)   NOT NULL,
  trailer_link_id VARCHAR(36),
  source_url      VARCHAR(2048) NOT NULL,
  package_id      VARCHAR(120),
  download_id     VARCHAR(120),
  state           VARCHAR(20)   NOT NULL DEFAULT 'queued',
  message         VARCHAR(500),
  bytes_done      BIGINT,
  bytes_total     BIGINT,
  final_path      VARCHAR(2048),
  attempts        INTEGER       NOT NULL DEFAULT 0,
  started_at      TIMESTAMP,
  finished_at     TIMESTAMP
);

-- The poll path scans WHERE state IN ('queued','running','downloaded');
-- partial index keeps it cheap once the table accumulates terminal rows.
CREATE INDEX IF NOT EXISTS idx_trailerjobs_active
  ON com_nalet_katalog_trailerjobs (state)
  WHERE state IN ('queued', 'running', 'downloaded');

-- For UI lookups of "what jobs exist for this item".
CREATE INDEX IF NOT EXISTS idx_trailerjobs_item
  ON com_nalet_katalog_trailerjobs (item_id);

COMMIT;
