-- katalog: download plane read model.
--
-- The download-gateway emits stube.download.client.{started,progress,
-- completed,failed} onto Kafka; DownloadEventConsumer upserts them into
-- com_nalet_katalog_DownloadJobs. The Fiori "Downloads" tile reads the
-- KatalogService_DownloadJobs view. Commands (add / cancel) do NOT write
-- here — they go synchronously to the gateway over REST.
--
-- schema-postgres.sql carries the up-to-date definition but only runs on a
-- fresh deploy; ongoing environments pick the table + view up here. The
-- consumer needs INSERT/UPDATE/DELETE on the table (it owns the upsert);
-- the view is read-only for the Fiori projection.

BEGIN;

CREATE TABLE IF NOT EXISTS com_nalet_katalog_DownloadJobs (
  ID              VARCHAR(36) NOT NULL,
  createdAt       TIMESTAMP,
  createdBy       VARCHAR(255),
  modifiedAt      TIMESTAMP,
  modifiedBy      VARCHAR(255),
  adapter         VARCHAR(40)  NOT NULL,
  clientJobId     VARCHAR(255) NOT NULL,
  title           VARCHAR(500),
  wantedItemId    VARCHAR(80),
  state           VARCHAR(20)  NOT NULL DEFAULT 'queued',
  progressPct     DECIMAL(5, 2) DEFAULT 0,
  downloadedBytes BIGINT DEFAULT 0,
  sizeBytes       BIGINT,
  speedBps        BIGINT,
  etaSec          INTEGER,
  files           TEXT,
  errorMessage    TEXT,
  startedAt       TIMESTAMP,
  completedAt     TIMESTAMP,
  lastEventAt     TIMESTAMP,
  PRIMARY KEY(ID)
);

-- The gateway's natural key. The consumer derives ID deterministically from
-- (adapter, clientJobId) so upserts are idempotent, but keep a unique index
-- as a backstop against a drifting derivation.
CREATE UNIQUE INDEX IF NOT EXISTS idx_downloadjobs_client
  ON com_nalet_katalog_DownloadJobs (adapter, clientJobId);

-- Tile default sort is "most recently active first".
CREATE INDEX IF NOT EXISTS idx_downloadjobs_lastevent
  ON com_nalet_katalog_DownloadJobs (lastEventAt DESC);

CREATE OR REPLACE VIEW KatalogService_DownloadJobs AS SELECT
  DownloadJobs_0.ID,
  DownloadJobs_0.createdAt,
  DownloadJobs_0.createdBy,
  DownloadJobs_0.modifiedAt,
  DownloadJobs_0.modifiedBy,
  DownloadJobs_0.adapter,
  DownloadJobs_0.clientJobId,
  DownloadJobs_0.title,
  DownloadJobs_0.wantedItemId,
  DownloadJobs_0.state,
  DownloadJobs_0.progressPct,
  DownloadJobs_0.downloadedBytes,
  DownloadJobs_0.sizeBytes,
  DownloadJobs_0.speedBps,
  DownloadJobs_0.etaSec,
  DownloadJobs_0.files,
  DownloadJobs_0.errorMessage,
  DownloadJobs_0.startedAt,
  DownloadJobs_0.completedAt,
  DownloadJobs_0.lastEventAt,
  -- Map state -> Fiori Criticality so the LineItem renders a coloured
  -- ObjectStatus badge with no client-side formatter.
  --   1 = Negative (red)    — failed
  --   2 = Critical (orange) — downloading / queued
  --   3 = Positive (green)  — completed
  --   0 = Neutral (grey)    — anything else
  CASE DownloadJobs_0.state
    WHEN 'failed'      THEN 1
    WHEN 'downloading' THEN 2
    WHEN 'queued'      THEN 2
    WHEN 'completed'   THEN 3
    ELSE 0
  END AS stateCriticality
FROM com_nalet_katalog_DownloadJobs AS DownloadJobs_0;

GRANT SELECT, INSERT, UPDATE, DELETE ON com_nalet_katalog_DownloadJobs TO cloud_katalog;
GRANT SELECT ON KatalogService_DownloadJobs TO cloud_katalog;

COMMIT;
