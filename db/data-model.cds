namespace com.nalet.katalog;

using { cuid, managed } from '@sap/cds/common';

// ---------------------------------------------------------------------------
// Canonical media item. Movies, series, seasons, episodes, albums, tracks, and
// books all live in one table with a `type` discriminator and a `parent`
// self-association (season -> series, episode -> season, track -> album).
// ---------------------------------------------------------------------------
entity Items : cuid, managed {
  type        : String(20) not null;       // 'movie' | 'series' | 'season' | 'episode' | 'album' | 'track' | 'book'
  title       : String(255) not null;
  sortTitle   : String(255);
  year        : Integer;
  description : LargeString;
  rating      : Decimal(3,1);
  durationMs  : Integer64;
  parent      : Association to Items;
  // Reverse self-association so a series object page can expose its
  // child episodes (or a season its episodes) as a nested table in Fiori.
  // No DB column; resolved at query time via `parent_ID = $self.ID`.
  children    : Association to many Items on children.parent = $self;
  // Episode coordinates parsed from the filename's `SxxEyy` pattern (or
  // `/Season N/` directory). Populated at scan time by NfsScanner.
  // Backfilled for existing rows in migration 013. NULL for non-episode
  // items.
  seasonNumber  : Integer;
  episodeNumber : Integer;
  // Enrichment + analyzer state used to live as catch-all columns here
  // (enrichmentStatus, enrichedAt, analyzerStatus, analyzerStartedAt,
  // analyzerError). Migration 017 dropped them in favour of the
  // per-step audit in `ItemProcessingSteps` + the rollup view exposed
  // via `overallStatus`. Both are joined onto every Items projection
  // below.
  tagline          : String(500);

  externalIds : Composition of many ItemExternalIds  on externalIds.item = $self;
  artwork     : Composition of many ItemArtwork      on artwork.item     = $self;
  artworkData : Composition of many ItemArtworkData  on artworkData.item = $self;
  assets       : Composition of many PlaybackAssets   on assets.item       = $self;
  subtitles    : Composition of many SubtitleAssets   on subtitles.item    = $self;
  segments     : Composition of many MediaSegments    on segments.item     = $self;
  trailerLinks : Composition of many ItemTrailerLinks on trailerLinks.item = $self;
  // Diagnostics is one-row-per-item; modelled as Composition of many
  // for symmetry with the other facets and to side-step the CAP
  // limitation around to-one compositions with cross-key associations.
  diagnostics  : Composition of many ItemDiagnostics  on diagnostics.item  = $self;
  // Per-step processing audit trail. One row per (item, step); see the
  // ItemProcessingSteps entity below for the catalogue of step names.
  processingSteps : Composition of many ItemProcessingSteps on processingSteps.item = $self;
  // Computed overall status — derived from `processingSteps` by the
  // Postgres view `item_overall_status`. Read-only.
  overallStatus   : Association to one ItemOverallStatus on overallStatus.item = $self;
  genres      : Association to many ItemGenres       on genres.item      = $self;
  people      : Association to many ItemPeople       on people.item      = $self;
  tags        : Association to many ItemTags         on tags.item        = $self;
}

entity Genres : cuid {
  name : String(80) not null;
}

entity ItemGenres : cuid {
  item  : Association to Items not null;
  genre : Association to Genres not null;
}

entity People : cuid {
  name : String(255) not null;
}

entity ItemPeople : cuid {
  item   : Association to Items  not null;
  person : Association to People not null;
  role   : String(40) not null;            // director, actor, composer, artist, narrator…
}

entity ItemTags : cuid {
  item : Association to Items not null;
  tag  : String(120) not null;
}

entity ItemExternalIds : cuid {
  item       : Association to Items not null;
  source     : String(30) not null;        // tmdb, tvdb, imdb, musicbrainz, openlibrary
  externalId : String(120) not null;
}

entity ItemArtwork : cuid {
  item : Association to Items not null;
  kind : String(20) not null;              // poster, backdrop, logo, thumbnail
  url  : String(2048) not null;
}

// Artwork bytes stored in the database. Keyed by (item_id, kind), one blob per
// kind per item. Served by /api/artwork/{itemId}/{kind}. Storing in DB keeps
// backup + replication simple while item counts stay in the 10^4..10^5 range.
entity ItemArtworkData : cuid {
  item        : Association to Items not null;
  kind        : String(20) not null;
  contentType : String(80) not null;
  bytes       : LargeBinary;
  fetchedAt   : Timestamp;
}

entity PlaybackAssets : cuid {
  item        : Association to Items not null;
  path        : String(2048) not null;
  codec       : String(40);
  resolution  : String(40);
  bitrateKbps : Integer;
  sizeBytes   : Integer64;
  hash        : String(160);
  isPrimary   : Boolean default false;
  // Asset role: 'primary' (the actual film/episode), 'trailer', 'sample',
  // 'featurette', 'behindthescenes', 'deleted_scene', 'interview'. Recognised
  // by NfsScanner from common trailer naming conventions (trailer.<ext>,
  // <name>-trailer.<ext>, or <movie-dir>/trailers/<anything>.<ext>). Future
  // crawler downloads from ItemTrailerLinks land here as kind='trailer'.
  kind        : String(20) default 'primary';
  // Audio + subtitle detail captured by the packager. Reflected from
  // the on-disk manifest.json via ItemActionsController. The track
  // count fields signal "click in for more" when a file has multiple
  // tracks; the audio_codec/language/channels columns hold the primary
  // (default-disposition) track.
  audioCodec          : String(40);
  audioLanguage       : String(10);
  audioChannels       : Integer;
  audioBitrateKbps    : Integer;
  audioTrackCount     : Integer;
  subtitleTrackCount  : Integer;
  durationMs          : Integer64;
}

// ---------------------------------------------------------------------------
// Persistent per-item diagnostic snapshot of the source side. Captured
// once by a populator pass and refreshed when needed. Lets the operator
// see what files exist next to the source MKV (external .sup, .srt,
// NFOs) without re-probing — and gives the Fiori Object Page a single
// place to drop the raw ffprobe JSON for inspection.
// ---------------------------------------------------------------------------
entity ItemDiagnostics : cuid {
  item          : Association to Items not null;
  // When the snapshot was captured. Stale snapshots are an operator
  // signal to re-run the populator rather than rely on the data.
  generatedAt   : Timestamp;
  // Resolved primary source path. Useful even when the catalog moves —
  // diff against PlaybackAssets.path to detect drift.
  sourcePath    : String(2048);
  sourceSize    : Integer64;
  sourceMtime   : Timestamp;
  // Full ffprobe JSON (-show_streams + -show_format). LargeString so
  // CAP renders it as a scrollable text area in the Fiori facet.
  ffprobeData   : LargeString;
  // JSON array of {name, size, mtime, role}. role is a heuristic
  // ("source", "external_sub_pgs", "external_sub_srt", "trailer",
  // "nfo", ...) derived from extension + filename pattern.
  folderListing : LargeString;
  notes         : String(1024);
}

// ---------------------------------------------------------------------------
// Remote trailer URLs (TMDB /movie/{id}/videos and friends). Stored so a
// future crawler service (Chunk C — yt-dlp on a worker pod) can pick the
// rows where downloadedAt IS NULL, fetch the video, drop it next to the
// movie in the standard library layout, and stamp downloadedAt + localPath.
// The next NFS scan then picks the file up as PlaybackAssets.kind='trailer'.
// ---------------------------------------------------------------------------
entity ItemTrailerLinks : cuid, managed {
  item         : Association to Items not null;
  source       : String(20) not null;       // 'tmdb' | 'manual'
  site         : String(40);                // 'YouTube' | 'Vimeo'
  externalId   : String(120);               // YouTube video id etc.
  url          : String(2048) not null;
  title        : String(255);               // e.g. "Official Trailer"
  durationSec  : Integer;
  publishedAt  : Timestamp;
  // Crawler bookkeeping. localPath is the on-disk file once the crawler
  // has saved it; downloadedAt is the wall-clock timestamp of the save.
  // Both are NULL until the crawler runs.
  downloadedAt : Timestamp;
  localPath    : String(2048);
}

// ---------------------------------------------------------------------------
// Skippable segments inside a playback asset, aligned with the TIDB
// (api.theintrodb.org) vocabulary: intro / recap / credits / preview.
// Written by the analyzer service via PUT /api/segments. Each segment
// is `[startMs, endMs)` in milliseconds from the start of the file and
// is tagged with the signal that produced it so the UI can show
// provenance and the player can prefer high-confidence sources for
// auto-skip.
//
// File-internal *structural* chapter markers (the ffprobe-extracted
// "Act 1" / "Cold Open" atoms) live in the sibling ItemChapters entity
// below — they are a different concept (descriptive, not skippable)
// and a different vocabulary (free-form titles, not TIDB kinds), so
// conflating them in the same table only confused both readers and the
// UI legend. See migration 018 for the split.
// ---------------------------------------------------------------------------
entity MediaSegments : cuid, managed {
  item       : Association to Items not null;
  kind       : String(20) not null;        // 'intro' | 'recap' | 'credits' | 'preview'
  startMs    : Integer64 not null;
  endMs      : Integer64 not null;
  // Provenance: 'tidb' (api.theintrodb.org), 'chapter' (ffprobe chapter
  // atom titled as intro/recap/credits), 'subtitle' (sidecar/embedded
  // text), 'silence', 'blackframe', 'chromaprint', 'whisper',
  // 'transnet', 'manual'.
  source     : String(30) not null;
  confidence : Decimal(3,2);               // 0.00..1.00
  label      : String(120);                // human-readable detail from the analyzer
}

// ---------------------------------------------------------------------------
// File-internal chapter atoms extracted by ffprobe from MKV / MP4
// containers. Distinct from MediaSegments: chapters describe the file's
// structure ("Cold Open", "Act 2", "Tag"), they are non-skippable, they
// have a free-form title rather than a TIDB-aligned kind, and they
// cover the full timeline contiguously. Written by the analyzer via
// PUT /api/chapters/items/{itemId}.
// ---------------------------------------------------------------------------
entity ItemChapters : cuid, managed {
  item    : Association to Items not null;
  startMs : Integer64 not null;
  endMs   : Integer64 not null;
  title   : String(120);                   // chapter atom title; may be null
  ordinal : Integer;                       // 1-based index within the file
}

// ---------------------------------------------------------------------------
// Per-step audit trail of every processing pass we apply to an Item.
//
// Replaces the single `items.analyzerstatus` / `items.enrichmentstatus`
// columns with a row-per-step audit so Fiori can render a checklist (TMDB
// done, TIDB done, chromaprint pending, …) and ops can spot which step a
// stuck item is wedged on. The applicable step set depends on the item's
// type — see migration 015 for which steps are seeded per type:
//
//   * scan        — file discovered on NFS by the scanner
//   * tmdb        — TMDB enrichment (title, description, artwork, cast)
//   * tidb        — theintrodb.org lookup for intro / recap / credits
//   * chapter     — mp4 chapter atom extraction (per-file)
//   * chromaprint — cross-episode acoustic fingerprint (episodes only)
//   * blackframe  — ffmpeg blackdetect (per-file)
//   * silence     — ffmpeg silencedetect (per-file)
//   * subtitle    — sidecar SRT/VTT parse (per-file)
//   * transcode   — pre-transcoded streaming variant (reserved; no
//                    writer yet, surfaces as `pending` until one lands)
//
// Status enum: 'pending' | 'in_progress' | 'done' | 'failed' | 'skipped'
//             | 'not_applicable'. The fuser's source priority lives in
// the analyzer; this table is purely about *which* pipelines have run.
entity ItemProcessingSteps : cuid, managed {
  item       : Association to Items not null;
  step       : String(20) not null;
  status     : String(20) not null default 'pending';
  startedAt  : Timestamp;
  finishedAt : Timestamp;
  attempts   : Integer default 0;
  error      : String(500);
  details    : LargeString;                 // free-form JSON when useful
}

// Derived overall-status rollup per item, backed by the Postgres view
// `item_overall_status` created in migration 015. CDS treats this as a
// pre-existing database object so the runtime doesn't try to recreate
// it on deploy; the view itself does the GROUP BY.
@cds.persistence.exists
entity ItemOverallStatus {
  key item              : Association to Items;
  overallStatus      : String(20);   // complete | partial_failure | failed | processing | queued | pending | not_applicable
  doneCount          : Integer;
  pendingCount       : Integer;
  failedCount        : Integer;
  inProgressCount    : Integer;
  notApplicableCount : Integer;
  totalSteps         : Integer;
  lastStepFinishedAt : Timestamp;
}

// Sidecar subtitle files discovered on the filesystem next to the primary
// playback asset (e.g. `Movie.en.srt` next to `Movie.mkv`). Embedded tracks
// inside MKV containers are NOT extracted here — that requires shelling out
// to ffmpeg and is left for a later pass.
entity SubtitleAssets : cuid {
  item    : Association to Items not null;
  path    : String(2048) not null;
  format  : String(10);                    // 'srt' | 'vtt' | 'ass' | 'ssa'
  lang    : String(10);                    // 'en', 'eng', 'de', … from filename suffix
  label   : String(120);                   // Display label, e.g. "English"
  isDefault : Boolean default false;
}

// ---------------------------------------------------------------------------
// Scan jobs. One row per scan invocation. The custom `triggerScan` action
// creates a row with status='running'; the worker updates it on completion.
// ---------------------------------------------------------------------------
entity ScanJobs : cuid {
  source        : String(20) not null;     // 'nfs'
  status        : String(20) not null default 'queued';
  startedAt     : Timestamp;
  finishedAt    : Timestamp;
  errorMessage  : LargeString;
  filesSeen     : Integer default 0;
  itemsInserted : Integer default 0;
  itemsUpdated  : Integer default 0;
}

// ---------------------------------------------------------------------------
// Tiny code-list for the enrichmentStatus enum on Items. Drives a value-help
// dropdown on the Fiori filter bar via Common.ValueList. Seeded once in
// migration 007; no Java/CDS code mutates this table at runtime.
// ---------------------------------------------------------------------------
entity EnrichmentStatusCodes {
  key code : String(20);
  name     : String(40);
}

// ---------------------------------------------------------------------------
// Enrichment jobs. One row per metadata-enrichment invocation across the
// catalog (or a subset). Status fields mirror ScanJobs.
// ---------------------------------------------------------------------------
entity EnrichmentJobs : cuid {
  status          : String(20) not null default 'queued';
  startedAt       : Timestamp;
  finishedAt      : Timestamp;
  errorMessage    : LargeString;
  itemsConsidered : Integer default 0;
  itemsEnriched   : Integer default 0;
  itemsFailed     : Integer default 0;
}

// ---------------------------------------------------------------------------
// Global key/value settings (one row per logical knob). The packager reads
// language whitelist + anime fallback here; ItemActionsController reads the
// Validate small-file threshold. New consumers add a row to migration 022
// and grep their key from `findByKey`. Surfaced in the Fiori launchpad as
// the "Settings" tile.
// ---------------------------------------------------------------------------
entity Settings : cuid, managed {
  // CDS reserves `key` as a primary-key declaration keyword, so the
  // operator-visible identity column is wrapped in the `![key]` escape
  // syntax. The DB column stays `key` (postgres treats it as a
  // non-reserved identifier and accepts it unquoted).
  ![key]      : String(120) not null;
  valueText   : String(2000) not null default '';
  valueType   : String(20)   not null default 'string';  // string | list_csv | bool | int | float
  description : LargeString;
}

// ---------------------------------------------------------------------------
// Download jobs — the CQRS *read model* for the download plane.
// The download-gateway is the write side: it drives the clients and emits
// `stube.download.client.{started,progress,completed,failed}` onto Kafka.
// DownloadEventConsumer projects those events into this table; the Fiori
// "Downloads" tile reads it. Commands (add / cancel) go the other way —
// synchronously over REST to the gateway (DownloadConsoleController), never
// by writing this table directly.
//
// Identity: the gateway keys events by the composite (adapter, clientJobId).
// We fold that into a deterministic UUID (nameUUIDFromBytes of
// "adapter:clientJobId") so the consumer can upsert without a prior read and
// Fiori still gets the single-UUID key its ObjectPage navigation expects.
// ---------------------------------------------------------------------------
entity DownloadJobs : cuid, managed {
  adapter         : String(40)  not null;            // odownloader | qbittorrent | nzbget
  clientJobId     : String(255) not null;            // the client's own id (packageId, infohash, nzbid)
  title           : String(500);
  wantedItemId    : String(80);                      // optional katalog item this fulfils
  state           : String(20)  not null default 'queued';  // queued|downloading|completed|failed
  progressPct     : Decimal(5,2) default 0;
  downloadedBytes : Integer64 default 0;
  sizeBytes       : Integer64;
  speedBps        : Integer64;
  etaSec          : Integer;
  files           : LargeString;                     // JSON array of finished file paths
  errorMessage    : LargeString;
  startedAt       : Timestamp;
  completedAt     : Timestamp;
  // Last event time, distinct from `managed.modifiedAt` (which CAP would
  // also bump on our own upserts) — this is the gateway's event clock.
  lastEventAt     : Timestamp;
}
