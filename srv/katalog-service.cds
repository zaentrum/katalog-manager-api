using com.nalet.katalog as db from '../db/data-model';

service KatalogService @(path:'katalog-admin') {
  // Raw entities — full power-user surface + the admin scan view. `Items` is
  // the canonical redirect target for any association back to the underlying
  // Items table (otherwise the type-filtered projections below would be
  // ambiguous to CAP's auto-redirection).
  @cds.redirection.target
  entity Items as projection on db.Items {
    *,
    // Calculated columns so Fiori-Elements can render the artwork without
    // needing a custom control. Resolved server-side to the artwork
    // endpoint paths that ArtworkController serves.
    '/katalog-api/api/artwork/' || ID || '/poster'   as posterUrl   : String,
    '/katalog-api/api/artwork/' || ID || '/backdrop' as backdropUrl : String,
    // durationMs is stored in milliseconds; expose minutes for the UI so the
    // raw "5,880,000 ms" column becomes "98".
    durationMs / 60000 as runtimeMin : Integer,
    // Year as text so SAPUI5 doesn't apply integer thousands separators
    // (Common.IsCalendarYear alone is ignored on Edm.Int32 fields).
    cast(year as String) as yearText : String,
  };

  entity ScanJobs       as projection on db.ScanJobs;
  entity Genres         as projection on db.Genres;
  entity People         as projection on db.People;
  entity ItemGenres     as projection on db.ItemGenres;
  entity ItemPeople     as projection on db.ItemPeople;
  entity ItemTags       as projection on db.ItemTags;
  entity ItemArtwork    as projection on db.ItemArtwork;
  entity ItemExternalIds as projection on db.ItemExternalIds;
  entity PlaybackAssets  as projection on db.PlaybackAssets {
    *,
    // sizeBytes is fine for the database but operator-hostile in
    // the Files facet ("2,759,821,252" is hard to read at a glance).
    // Surface a MiB-rounded computed column for the UI; bytes stays
    // available for power-user / scripting access.
    sizeBytes / 1048576 as sizeMB : Integer
  };
  entity SubtitleAssets  as projection on db.SubtitleAssets;
  entity MediaSegments   as projection on db.MediaSegments;
  entity ItemChapters    as projection on db.ItemChapters;
  entity ItemTrailerLinks as projection on db.ItemTrailerLinks;
  entity ItemDiagnostics as projection on db.ItemDiagnostics;
  entity ItemProcessingSteps as projection on db.ItemProcessingSteps {
    *,
    // Map step status → Fiori Criticality so the LineItem column renders
    // a coloured ObjectStatus badge without a custom formatter.
    //   1 = Negative (red)    — failed
    //   2 = Critical (orange) — in_progress / pending
    //   3 = Positive (green)  — done
    //   0 = Neutral (grey)    — skipped, not_applicable, unknown
    case status
      when 'failed'      then 1
      when 'in_progress' then 2
      when 'pending'     then 2
      when 'done'        then 3
      else 0
    end as statusCriticality : Integer
  };
  // Read-only view rolled up from ItemProcessingSteps. Backed by the
  // Postgres view `com_nalet_katalog_itemoverallstatus` (see migration
  // 015). Surfaced as an association on every Items projection below
  // so the Fiori header can render a status badge per item without an
  // extra request.
  @readonly
  entity ItemOverallStatus as projection on db.ItemOverallStatus;

  // Lookup table for the enrichmentStatus value-help dialog.
  @readonly
  entity EnrichmentStatusCodes as projection on db.EnrichmentStatusCodes;

  // Global key/value settings (packager language whitelist, Validate
  // cleanup thresholds, …). The `key` column is the stable identity —
  // operator-visible — but Fiori still needs a UUID primary key for
  // the standard Object Page edit pattern. Inserts / deletes go
  // through the standard CAP CRUD on the entity (no custom handlers
  // needed at the schema level); migration 022 seeds the default rows.
  entity Settings as projection on db.Settings;

  // Type-filtered projections on the same underlying Items table. The Fiori
  // Elements list-reports for Movies / Series / Albums consume these so the
  // user gets a focused filter bar and column set per media type while the
  // catalog stays a single canonical store.
  @readonly @cds.redirection.target: false
  entity Movies as projection on db.Items {
    *,
    '/katalog-api/api/artwork/' || ID || '/poster'   as posterUrl   : String,
    '/katalog-api/api/artwork/' || ID || '/backdrop' as backdropUrl : String,
    // durationMs is stored in milliseconds; expose minutes for the UI so the
    // raw "5,880,000 ms" column becomes "98".
    durationMs / 60000 as runtimeMin : Integer,
    // Year as text so SAPUI5 doesn't apply integer thousands separators
    // (Common.IsCalendarYear alone is ignored on Edm.Int32 fields).
    cast(year as String) as yearText : String,
    // hev1.* / hvc1.* are the CMAF/HLS-packaged HEVC variants written by
    // shaka-packager. Source files are stored as 'hevc'/'h264'/'avc1.*' on
    // the primary asset; the packaged variants are separate rows with the
    // detailed codec string. Boolean here so the LineItem can render a
    // green/red badge without a formatter.
    case when exists assets[codec like 'hev1%' or codec like 'hvc1%']
         then true else false end as isPackaged : Boolean,
  } where type = 'movie';

  @readonly @cds.redirection.target: false
  entity Series as projection on db.Items {
    *,
    '/katalog-api/api/artwork/' || ID || '/poster'   as posterUrl   : String,
    '/katalog-api/api/artwork/' || ID || '/backdrop' as backdropUrl : String,
    // durationMs is stored in milliseconds; expose minutes for the UI so the
    // raw "5,880,000 ms" column becomes "98".
    durationMs / 60000 as runtimeMin : Integer,
    // Year as text so SAPUI5 doesn't apply integer thousands separators
    // (Common.IsCalendarYear alone is ignored on Edm.Int32 fields).
    cast(year as String) as yearText : String,
    // Episode children of this series. Redirected to the Episodes
    // projection so the Fiori "Episodes" facet on the Series object
    // page renders with the hasIntro / hasCredits / hasRecap badges.
    children : redirected to Episodes,
    // Series themselves have no playback files — episodes do. Treat the
    // series as "packaged" once every episode child has a hev1.*/hvc1.*
    // asset, so the list view can show full-vs-partial coverage at a
    // glance. The extra `exists children[type='episode']` guard keeps a
    // brand-new series with no scanned episodes from showing up as
    // "Packaged".
    case when exists children[type = 'episode']
              and not exists children[type = 'episode'
                                      and not exists assets[codec like 'hev1%' or codec like 'hvc1%']]
         then true else false end as isPackaged : Boolean,
  } where type = 'series';

  // Per-episode view used by the "Episodes" facet on the Series object
  // page. Carries season/episode coordinates plus boolean indicators for
  // which intro-skipper-style segments the analyzer has detected on each
  // file. Filter to type='episode' so the entity set only contains
  // episodes (not series/season containers).
  @readonly @cds.redirection.target: false
  entity Episodes as projection on db.Items {
    *,
    '/katalog-api/api/artwork/' || ID || '/poster'   as posterUrl   : String,
    '/katalog-api/api/artwork/' || ID || '/backdrop' as backdropUrl : String,
    durationMs / 60000 as runtimeMin : Integer,
    cast(year as String) as yearText : String,
    // Segment indicators driven by MediaSegments.kind. Exists-style
    // booleans so the Fiori column can render an ObjectStatus badge.
    case when exists segments[kind = 'intro']   then true else false end as hasIntro   : Boolean,
    case when exists segments[kind = 'credits'] then true else false end as hasCredits : Boolean,
    case when exists segments[kind = 'recap']   then true else false end as hasRecap   : Boolean,
    case when exists assets[codec like 'hev1%' or codec like 'hvc1%']
         then true else false end as isPackaged : Boolean,
  } where type = 'episode';

  @readonly @cds.redirection.target: false
  entity Albums as projection on db.Items {
    *,
    '/katalog-api/api/artwork/' || ID || '/poster'   as posterUrl   : String,
    '/katalog-api/api/artwork/' || ID || '/backdrop' as backdropUrl : String,
    // durationMs is stored in milliseconds; expose minutes for the UI so the
    // raw "5,880,000 ms" column becomes "98".
    durationMs / 60000 as runtimeMin : Integer,
    // Year as text so SAPUI5 doesn't apply integer thousands separators
    // (Common.IsCalendarYear alone is ignored on Edm.Int32 fields).
    cast(year as String) as yearText : String,
  } where type = 'album';

  // Tier-1 full-text search and NFS scan trigger are served via REST at
  // `/api/search` and `/api/scan` by the SearchController + ScanController
  // (Spring MVC). Keeping them out of OData avoids the typed-context
  // boilerplate (same pattern as infrastructure/alm's AiController).

  // Download plane read model. Read-only over OData — the
  // table is owned by DownloadEventConsumer (Kafka projection). The "New
  // download" / "Cancel" buttons call DownloadConsoleController (REST),
  // which forwards to the download-gateway; nothing edits this via OData.
  @readonly
  entity DownloadJobs as projection on db.DownloadJobs {
    *,
    // state -> Fiori Criticality (see migration 025 view for the values).
    case state
      when 'failed'      then 1
      when 'downloading' then 2
      when 'queued'      then 2
      when 'completed'   then 3
      else 0
    end as stateCriticality : Integer
  };
}

// ---------------------------------------------------------------------------
// Common annotations on the calculated artwork URLs so Fiori renders them
// as <img> rather than as URLs.
//
// @cds.search opts each projection into OData $search, which Fiori Elements
// surfaces as the free-text "Search" input in the filter bar (contains-style
// match against the listed fields, not exact-match).
// ---------------------------------------------------------------------------
annotate KatalogService.Movies with @cds.search: { title, description };
annotate KatalogService.Movies with {
  posterUrl   @( Core.IsURL, UI.IsImageURL );
  backdropUrl @( Core.IsURL, UI.IsImageURL );
  description @UI.MultiLineText;
  tagline     @UI.MultiLineText;
  year        @Common.IsCalendarYear;
};
annotate KatalogService.Series with @cds.search: { title, description };
annotate KatalogService.Series with {
  posterUrl   @( Core.IsURL, UI.IsImageURL );
  backdropUrl @( Core.IsURL, UI.IsImageURL );
  description @UI.MultiLineText;
  tagline     @UI.MultiLineText;
  year        @Common.IsCalendarYear;
};
annotate KatalogService.Albums with @cds.search: { title, description };
annotate KatalogService.Albums with {
  posterUrl   @( Core.IsURL, UI.IsImageURL );
  backdropUrl @( Core.IsURL, UI.IsImageURL );
  description @UI.MultiLineText;
  tagline     @UI.MultiLineText;
  year        @Common.IsCalendarYear;
};
annotate KatalogService.Items with @cds.search: { title, description };
annotate KatalogService.Items with {
  posterUrl   @( Core.IsURL, UI.IsImageURL );
  backdropUrl @( Core.IsURL, UI.IsImageURL );
  description @UI.MultiLineText;
  tagline     @UI.MultiLineText;
  year        @Common.IsCalendarYear;
};

// ---------------------------------------------------------------------------
// Genres: label + self-referencing value list so any filter field that ends
// up pointing at Genres.name gets a value-help dialog populated from the
// Genres entity (used by the SelectionFields path `genres.genre.name` on the
// list reports below).
// ---------------------------------------------------------------------------
annotate KatalogService.Genres with {
  name @(
    Common.Label: 'Genre',
    Common.ValueList: {
      CollectionPath: 'Genres',
      Parameters: [
        { $Type: 'Common.ValueListParameterInOut', LocalDataProperty: name, ValueListProperty: 'name' }
      ]
    }
  );
};

// ---------------------------------------------------------------------------
// Filter-bar labels. The legacy single-column status filter
// (enrichmentStatus + a ValueList) was replaced in migration 017 by the
// computed overallStatus from the ItemProcessingSteps audit table — see
// `overallStatus.overallStatus` referenced from each ListReport's
// SelectionFields below. EnrichmentStatusCodes survives as a lookup
// because the same code set drives the LineItem badge on the Pipeline
// facet's `tmdb` row, just not as a top-level filter anymore.
// ---------------------------------------------------------------------------
annotate KatalogService.EnrichmentStatusCodes with {
  code @Common.Label: 'Status';
  name @Common.Label: 'Status';
};

annotate KatalogService.Movies with {
  title      @Common.Label: 'Title';
  year       @Common.Label: 'Year';
  rating     @Common.Label: 'Rating';
  isPackaged @Common.Label: 'Packaged';
};

annotate KatalogService.Series with {
  title      @Common.Label: 'Title';
  year       @Common.Label: 'Year';
  rating     @Common.Label: 'Rating';
  isPackaged @Common.Label: 'Packaged';
};

annotate KatalogService.Albums with {
  title  @Common.Label: 'Title';
  year   @Common.Label: 'Year';
  rating @Common.Label: 'Rating';
};

annotate KatalogService.Items with {
  type   @Common.Label: 'Type';
  title  @Common.Label: 'Title';
  year   @Common.Label: 'Year';
  rating @Common.Label: 'Rating';
};

// overallStatus is shared across all four projections — annotate it
// once at the source. ItemOverallStatus.overallStatus carries the
// rollup string ('complete', 'queued', 'processing', 'failed', etc.).
annotate KatalogService.ItemOverallStatus with {
  overallStatus @Common.Label: 'Pipeline status';
};

// ---------------------------------------------------------------------------
// Movies — list (with poster thumb, rating visual, genre filter, status chip)
// and object page (backdrop header + About / Files / Subtitles / Identifiers
// / Metadata facets).
// ---------------------------------------------------------------------------
annotate KatalogService.Movies with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Movie',
      TypeNamePlural : 'Movies',
      Title          : { Value: title },
      Description    : { Value: tagline },
      ImageUrl       : posterUrl
    },

    // Filter bar. genres.genre.name lets the user filter by one or more
    // genres via the value-help dialog wired up on Genres.name above —
    // Fiori turns this into $filter=genres/any(g: g/genre/name eq …).
    SelectionFields: [ title, year, rating, overallStatus.overallStatus, isPackaged, genres.genre.name ],

    // List table: thumbnail + key columns.
    LineItem: [
      { $Type: 'UI.DataField', Value: posterUrl,        Label: ' '          },
      { $Type: 'UI.DataField', Value: title,            Label: 'Title'      },
      { $Type: 'UI.DataField', Value: yearText, Label: 'Year' },
      { $Type: 'UI.DataField', Value: rating,           Label: 'Rating'     },
      { $Type: 'UI.DataField', Value: runtimeMin, Label: 'Runtime (min)'   },
      { $Type: 'UI.DataField', Value: overallStatus.overallStatus, Label: 'Status' },
      { $Type: 'UI.DataField', Value: isPackaged,       Label: 'Packaged'   },
      { $Type: 'UI.DataField', Value: createdAt,        Label: 'Added'      }
    ],

    // Hero-style header chips on the object page.
    HeaderFacets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#HeaderStats',  Label: 'At a glance' }
    ],

    Facets: [
      { $Type: 'UI.ReferenceFacet',  Target: '@UI.FieldGroup#About',       Label: 'About',        ID: 'About' },
      { $Type: 'UI.ReferenceFacet',  Target: 'genres/@UI.LineItem',        Label: 'Genres',       ID: 'Genres' },
      { $Type: 'UI.ReferenceFacet',  Target: 'people/@UI.LineItem',        Label: 'Cast & Crew',  ID: 'Cast' },
      { $Type: 'UI.ReferenceFacet',  Target: 'assets/@UI.LineItem',        Label: 'Files',        ID: 'Files' },
      { $Type: 'UI.ReferenceFacet',  Target: 'subtitles/@UI.LineItem',     Label: 'Subtitles',    ID: 'Subtitles' },
      { $Type: 'UI.ReferenceFacet',  Target: 'segments/@UI.LineItem',      Label: 'Segments',     ID: 'Segments' },
      { $Type: 'UI.ReferenceFacet',  Target: 'trailerLinks/@UI.LineItem',  Label: 'Trailers',     ID: 'Trailers' },
      { $Type: 'UI.ReferenceFacet',  Target: 'externalIds/@UI.LineItem',   Label: 'Links',        ID: 'Links' },
      { $Type: 'UI.ReferenceFacet',  Target: 'processingSteps/@UI.LineItem', Label: 'Pipeline',  ID: 'Pipeline' },
      { $Type: 'UI.ReferenceFacet',  Target: 'diagnostics/@UI.LineItem',   Label: 'Diagnostics',  ID: 'Diagnostics' },
      { $Type: 'UI.ReferenceFacet',  Target: '@UI.FieldGroup#Identifiers', Label: 'Identifiers',  ID: 'Identifiers' },
      { $Type: 'UI.ReferenceFacet',  Target: '@UI.FieldGroup#Metadata',    Label: 'Metadata',     ID: 'Metadata' }
    ],

    FieldGroup #HeaderStats: {
      Data: [
        { $Type: 'UI.DataField', Value: yearText, Label: 'Year' },
        { $Type: 'UI.DataField', Value: rating,     Label: 'Rating'   },
        { $Type: 'UI.DataField', Value: runtimeMin, Label: 'Runtime (min)' }
      ]
    },

    FieldGroup #About: {
      Data: [
        { $Type: 'UI.DataField', Value: tagline,     Label: 'Tagline'  },
        { $Type: 'UI.DataField', Value: description, Label: 'Overview' }
      ]
    },

    FieldGroup #Identifiers: {
      Data: [
        { $Type: 'UI.DataField', Value: ID, Label: 'Internal ID' }
      ]
    },

    FieldGroup #Metadata: {
      Data: [
        { $Type: 'UI.DataField', Value: createdAt,        Label: 'Added'             },
        { $Type: 'UI.DataField', Value: modifiedAt,       Label: 'Modified'          },
        { $Type: 'UI.DataField', Value: sortTitle,        Label: 'Sort Title'        }
      ]
    },

    PresentationVariant: {
      SortOrder      : [ { Property: createdAt, Descending: true } ],
      Visualizations : [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// Episodes — surfaced as a nested facet on the Series object page. The
// hasIntro / hasCredits / hasRecap booleans come from MediaSegments via
// the projection's exists predicates; Fiori renders them as checkbox
// icons in the table.
// ---------------------------------------------------------------------------
annotate KatalogService.Episodes with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Episode',
      TypeNamePlural : 'Episodes',
      Title          : { Value: title },
      Description    : { Value: yearText },
      ImageUrl       : posterUrl
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: seasonNumber,  Label: 'Season'   },
      { $Type: 'UI.DataField', Value: episodeNumber, Label: 'Ep'       },
      { $Type: 'UI.DataField', Value: title,         Label: 'Title'    },
      { $Type: 'UI.DataField', Value: runtimeMin,    Label: 'Runtime'  },
      { $Type: 'UI.DataField', Value: isPackaged,    Label: 'Packaged' },
      { $Type: 'UI.DataField', Value: hasIntro,      Label: 'Intro'    },
      { $Type: 'UI.DataField', Value: hasCredits,    Label: 'Credits'  },
      { $Type: 'UI.DataField', Value: hasRecap,      Label: 'Recap'    }
    ],
    PresentationVariant: {
      SortOrder: [
        { Property: seasonNumber },
        { Property: episodeNumber }
      ],
      // Group rows by season so each "Season N" block collapses
      // visually in the Series → Episodes table. sap.m.ResponsiveTable
      // (the children/@UI.LineItem table type) honours GroupBy as a
      // header separator between groups.
      GroupBy: [ seasonNumber ],
      Visualizations: [ '@UI.LineItem' ]
    },

    // Object page for a single episode. Same shape as the Movie page —
    // segments live here (per-file = per-episode), not on Series.
    HeaderFacets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#EpisodeStats', Label: 'At a glance' }
    ],

    // Facet order: About (one-line overview) → Timeline (injected
    // here by the manifest's SegmentTimelineSection so it's the
    // second tab — most-clicked content first) → Files / Subtitles
    // (playback assets) → Segments (raw table view of what the
    // timeline shows visually) → Metadata (admin-only).
    Facets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#EpisodeAbout',    Label: 'About',     ID: 'About' },
      { $Type: 'UI.ReferenceFacet', Target: 'assets/@UI.LineItem',            Label: 'Files',     ID: 'Files' },
      { $Type: 'UI.ReferenceFacet', Target: 'subtitles/@UI.LineItem',         Label: 'Subtitles', ID: 'Subtitles' },
      { $Type: 'UI.ReferenceFacet', Target: 'segments/@UI.LineItem',          Label: 'Segments',  ID: 'Segments' },
      { $Type: 'UI.ReferenceFacet', Target: 'processingSteps/@UI.LineItem',   Label: 'Pipeline',  ID: 'Pipeline' },
      { $Type: 'UI.ReferenceFacet', Target: 'diagnostics/@UI.LineItem',       Label: 'Diagnostics', ID: 'Diagnostics' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#EpisodeMetadata', Label: 'Metadata',  ID: 'Metadata' }
    ],

    FieldGroup #EpisodeStats: {
      Data: [
        { $Type: 'UI.DataField', Value: seasonNumber,  Label: 'Season' },
        { $Type: 'UI.DataField', Value: episodeNumber, Label: 'Episode' },
        { $Type: 'UI.DataField', Value: runtimeMin,    Label: 'Runtime (min)' },
        { $Type: 'UI.DataField', Value: isPackaged,    Label: 'Packaged' },
        { $Type: 'UI.DataField', Value: hasIntro,      Label: 'Intro' },
        { $Type: 'UI.DataField', Value: hasCredits,    Label: 'Credits' },
        { $Type: 'UI.DataField', Value: hasRecap,      Label: 'Recap' }
      ]
    },

    FieldGroup #EpisodeAbout: {
      Data: [
        { $Type: 'UI.DataField', Value: description, Label: 'Overview' }
      ]
    },

    // Slim Metadata: only the fields admins routinely look at. ID,
    // enrichedAt and analyzerStartedAt were noise for non-debug use;
    // they're still on the Items power-user view if anyone needs them.
    FieldGroup #EpisodeMetadata: {
      Data: [
        { $Type: 'UI.DataField', Value: createdAt,        Label: 'Added' },
        { $Type: 'UI.DataField', Value: modifiedAt,       Label: 'Modified' }
      ]
    }
  }
);
annotate KatalogService.Episodes with {
  seasonNumber  @( Common.Label: 'Season',     Common.FieldControl: #ReadOnly );
  episodeNumber @( Common.Label: 'Episode',    Common.FieldControl: #ReadOnly );
  hasIntro      @( Common.Label: 'Intro' );
  hasCredits    @( Common.Label: 'Credits' );
  hasRecap      @( Common.Label: 'Recap' );
  isPackaged    @( Common.Label: 'Packaged' );
};

// ---------------------------------------------------------------------------
// Series — list + object page. Episode children render in a dedicated
// "Episodes" facet pulled from the Episodes projection (with badges).
// ---------------------------------------------------------------------------
annotate KatalogService.Series with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Show',
      TypeNamePlural : 'Shows',
      Title          : { Value: title },
      Description    : { Value: tagline },
      ImageUrl       : posterUrl
    },

    SelectionFields: [ title, year, rating, overallStatus.overallStatus, isPackaged, genres.genre.name ],

    LineItem: [
      { $Type: 'UI.DataField', Value: posterUrl,        Label: ' '      },
      { $Type: 'UI.DataField', Value: title,            Label: 'Title'  },
      { $Type: 'UI.DataField', Value: yearText, Label: 'Year' },
      { $Type: 'UI.DataField', Value: rating,           Label: 'Rating' },
      { $Type: 'UI.DataField', Value: overallStatus.overallStatus, Label: 'Status' },
      { $Type: 'UI.DataField', Value: isPackaged,       Label: 'Packaged' },
      { $Type: 'UI.DataField', Value: createdAt,        Label: 'Added'  }
    ],

    HeaderFacets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#HeaderStats', Label: 'At a glance' }
    ],

    Facets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#About',       Label: 'About',        ID: 'About' },
      // Use PresentationVariant (not bare LineItem) so the SortOrder
      // by seasonNumber, episodeNumber on the Episodes projection
      // actually reaches the rendered table — bare LineItem only
      // carries column layout, not sort/group state.
      { $Type: 'UI.ReferenceFacet', Target: 'children/@UI.PresentationVariant', Label: 'Episodes',     ID: 'Episodes' },
      { $Type: 'UI.ReferenceFacet', Target: 'genres/@UI.LineItem',        Label: 'Genres',       ID: 'Genres' },
      { $Type: 'UI.ReferenceFacet', Target: 'people/@UI.LineItem',        Label: 'Cast & Crew',  ID: 'Cast' },
      // No Subtitles facet on Series: subtitle sidecars live next to the
      // individual episode files, not the series container. They render
      // on the Episodes object page instead.
      // No Segments facet on Series: segments are per-file (per-episode).
      // Click into an episode row to see its timeline.
      { $Type: 'UI.ReferenceFacet', Target: 'trailerLinks/@UI.LineItem',  Label: 'Trailers',     ID: 'Trailers' },
      { $Type: 'UI.ReferenceFacet', Target: 'externalIds/@UI.LineItem',   Label: 'Links',        ID: 'Links' },
      // Pipeline facet on Series shows only the series-level steps
      // (scan, tmdb); per-episode pipelines live on the Episodes object
      // page.
      { $Type: 'UI.ReferenceFacet', Target: 'processingSteps/@UI.LineItem', Label: 'Pipeline',   ID: 'Pipeline' },
      { $Type: 'UI.ReferenceFacet', Target: 'diagnostics/@UI.LineItem',     Label: 'Diagnostics', ID: 'Diagnostics' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Identifiers', Label: 'Identifiers',  ID: 'Identifiers' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Metadata',    Label: 'Metadata',     ID: 'Metadata' }
    ],

    FieldGroup #HeaderStats: {
      Data: [
        { $Type: 'UI.DataField', Value: yearText, Label: 'Year' },
        { $Type: 'UI.DataField', Value: rating, Label: 'Rating' }
      ]
    },

    FieldGroup #About: {
      Data: [
        { $Type: 'UI.DataField', Value: tagline,     Label: 'Tagline'  },
        { $Type: 'UI.DataField', Value: description, Label: 'Overview' }
      ]
    },

    FieldGroup #Identifiers: {
      Data: [
        { $Type: 'UI.DataField', Value: ID, Label: 'Internal ID' }
      ]
    },

    FieldGroup #Metadata: {
      Data: [
        { $Type: 'UI.DataField', Value: createdAt,        Label: 'Added'             },
        { $Type: 'UI.DataField', Value: modifiedAt,       Label: 'Modified'          }
      ]
    },

    PresentationVariant: {
      SortOrder      : [ { Property: createdAt, Descending: true } ],
      Visualizations : [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// Albums — list + object page, no playback assets list (music gets a tracks
// view in a later pass).
// ---------------------------------------------------------------------------
annotate KatalogService.Albums with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Album',
      TypeNamePlural : 'Albums',
      Title          : { Value: title },
      Description    : { Value: tagline },
      ImageUrl       : posterUrl
    },

    SelectionFields: [ title, year, rating, genres.genre.name ],

    LineItem: [
      { $Type: 'UI.DataField', Value: posterUrl, Label: ' '      },
      { $Type: 'UI.DataField', Value: title,     Label: 'Title'  },
      { $Type: 'UI.DataField', Value: yearText, Label: 'Year' },
      { $Type: 'UI.DataField', Value: rating,    Label: 'Rating' },
      { $Type: 'UI.DataField', Value: createdAt, Label: 'Added'  }
    ],

    Facets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#About',    Label: 'About',    ID: 'About' },
      { $Type: 'UI.ReferenceFacet', Target: 'genres/@UI.LineItem',     Label: 'Genres',   ID: 'Genres' },
      { $Type: 'UI.ReferenceFacet', Target: 'people/@UI.LineItem',     Label: 'Credits',  ID: 'Credits' },
      { $Type: 'UI.ReferenceFacet', Target: 'externalIds/@UI.LineItem',Label: 'Links',    ID: 'Links' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Metadata', Label: 'Metadata', ID: 'Metadata' }
    ],

    FieldGroup #About: {
      Data: [
        { $Type: 'UI.DataField', Value: description, Label: 'Description' }
      ]
    },

    FieldGroup #Metadata: {
      Data: [
        { $Type: 'UI.DataField', Value: createdAt,  Label: 'Added'    },
        { $Type: 'UI.DataField', Value: modifiedAt, Label: 'Modified' }
      ]
    },

    PresentationVariant: {
      SortOrder      : [ { Property: createdAt, Descending: true } ],
      Visualizations : [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// Items — unified power-user view across all types.
// ---------------------------------------------------------------------------
annotate KatalogService.Items with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Item',
      TypeNamePlural : 'Items',
      Title          : { Value: title },
      Description    : { Value: type },
      ImageUrl       : posterUrl
    },

    SelectionFields: [ type, year, rating, overallStatus.overallStatus, genres.genre.name ],

    LineItem: [
      { $Type: 'UI.DataField', Value: posterUrl,        Label: ' '      },
      { $Type: 'UI.DataField', Value: title,            Label: 'Title'  },
      { $Type: 'UI.DataField', Value: type,             Label: 'Type'   },
      { $Type: 'UI.DataField', Value: yearText, Label: 'Year' },
      { $Type: 'UI.DataField', Value: rating,           Label: 'Rating' },
      { $Type: 'UI.DataField', Value: overallStatus.overallStatus, Label: 'Status' },
      { $Type: 'UI.DataField', Value: createdAt,        Label: 'Added'  }
    ],

    Facets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#About',       Label: 'About',        ID: 'About' },
      { $Type: 'UI.ReferenceFacet', Target: 'genres/@UI.LineItem',        Label: 'Genres',       ID: 'Genres' },
      { $Type: 'UI.ReferenceFacet', Target: 'people/@UI.LineItem',        Label: 'Cast & Crew',  ID: 'Cast' },
      { $Type: 'UI.ReferenceFacet', Target: 'assets/@UI.LineItem',        Label: 'Files',        ID: 'Files' },
      { $Type: 'UI.ReferenceFacet', Target: 'subtitles/@UI.LineItem',     Label: 'Subtitles',    ID: 'Subtitles' },
      { $Type: 'UI.ReferenceFacet', Target: 'segments/@UI.LineItem',      Label: 'Segments',     ID: 'Segments' },
      { $Type: 'UI.ReferenceFacet', Target: 'externalIds/@UI.LineItem',   Label: 'Links',        ID: 'Links' },
      { $Type: 'UI.ReferenceFacet', Target: 'processingSteps/@UI.LineItem', Label: 'Pipeline',  ID: 'Pipeline' },
      { $Type: 'UI.ReferenceFacet', Target: 'diagnostics/@UI.LineItem',     Label: 'Diagnostics', ID: 'Diagnostics' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Metadata',    Label: 'Metadata',     ID: 'Metadata' }
    ],

    FieldGroup #About: {
      Data: [
        { $Type: 'UI.DataField', Value: tagline,     Label: 'Tagline'  },
        { $Type: 'UI.DataField', Value: description, Label: 'Overview' }
      ]
    },

    FieldGroup #Metadata: {
      Data: [
        { $Type: 'UI.DataField', Value: createdAt,        Label: 'Added'             },
        { $Type: 'UI.DataField', Value: modifiedAt,       Label: 'Modified'          }
      ]
    },

    PresentationVariant: {
      SortOrder      : [ { Property: createdAt, Descending: true } ],
      Visualizations : [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// PlaybackAssets — Files facet table on the object page. The `kind` column
// distinguishes the primary feature ('primary') from trailers / extras
// ('trailer', and future 'featurette' / 'behindthescenes' / 'sample').
// ---------------------------------------------------------------------------
annotate KatalogService.PlaybackAssets with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'File',
      TypeNamePlural : 'Files',
      Title          : { Value: path },
      Description    : { Value: kind }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: kind,               Label: 'Kind'        },
      { $Type: 'UI.DataField', Value: codec,              Label: 'Video codec' },
      { $Type: 'UI.DataField', Value: resolution,         Label: 'Resolution'  },
      { $Type: 'UI.DataField', Value: bitrateKbps,        Label: 'Video kbps'  },
      { $Type: 'UI.DataField', Value: audioCodec,         Label: 'Audio codec' },
      { $Type: 'UI.DataField', Value: audioLanguage,      Label: 'Audio lang'  },
      { $Type: 'UI.DataField', Value: audioChannels,      Label: 'Channels'    },
      { $Type: 'UI.DataField', Value: audioTrackCount,    Label: 'Audio #'     },
      { $Type: 'UI.DataField', Value: subtitleTrackCount, Label: 'Subs #'      },
      { $Type: 'UI.DataField', Value: durationMs,         Label: 'Duration ms' },
      { $Type: 'UI.DataField', Value: sizeMB,             Label: 'Size (MB)'   },
      { $Type: 'UI.DataField', Value: isPrimary,          Label: 'Primary'     },
      { $Type: 'UI.DataField', Value: path,               Label: 'Path'        }
    ]
  }
);

// ---------------------------------------------------------------------------
// ItemTrailerLinks — Trailers facet table. Surfaces the remote trailer URLs
// fetched from TMDB during enrichment. The `localPath` column is populated
// once the crawler service (Chunk C) has downloaded the file — until then
// the URL is the only thing pointing at the trailer.
// ---------------------------------------------------------------------------
annotate KatalogService.ItemTrailerLinks with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Trailer',
      TypeNamePlural : 'Trailers',
      Title          : { Value: title },
      Description    : { Value: site }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: title,        Label: 'Title'        },
      { $Type: 'UI.DataField', Value: site,         Label: 'Site'         },
      { $Type: 'UI.DataField', Value: url,          Label: 'URL'          },
      { $Type: 'UI.DataField', Value: durationSec,  Label: 'Duration (s)' },
      { $Type: 'UI.DataField', Value: publishedAt,  Label: 'Published'    },
      { $Type: 'UI.DataField', Value: downloadedAt, Label: 'Downloaded'   },
      { $Type: 'UI.DataField', Value: localPath,    Label: 'Local Path'   }
    ],
    PresentationVariant: {
      SortOrder: [ { Property: publishedAt, Descending: true } ],
      Visualizations: [ '@UI.LineItem' ]
    }
  }
);
annotate KatalogService.ItemTrailerLinks with {
  url @( Core.IsURL );
};

// ---------------------------------------------------------------------------
// SubtitleAssets — Subtitles facet table on the object page.
// ---------------------------------------------------------------------------
annotate KatalogService.SubtitleAssets with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Subtitle',
      TypeNamePlural : 'Subtitles',
      Title          : { Value: label },
      Description    : { Value: lang }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: label,     Label: 'Track'    },
      { $Type: 'UI.DataField', Value: lang,      Label: 'Language' },
      { $Type: 'UI.DataField', Value: format,    Label: 'Format'   },
      { $Type: 'UI.DataField', Value: isDefault, Label: 'Default'  }
    ]
  }
);

// ---------------------------------------------------------------------------
// ItemDiagnostics — persistent per-item snapshot of the source side.
// Shows up as a Diagnostics facet on Movies / Episodes Object Pages so
// the operator can read the full ffprobe output and folder listing
// without manually re-probing. The two JSON blobs render as plain
// scrollable text areas — Fiori Elements doesn't pretty-print JSON,
// but the raw payload is searchable and copy-pastable.
// ---------------------------------------------------------------------------
annotate KatalogService.ItemDiagnostics with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Diagnostics',
      TypeNamePlural : 'Diagnostics',
      Title          : { Value: sourcePath },
      Description    : { Value: generatedAt }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: generatedAt, Label: 'Captured' },
      { $Type: 'UI.DataField', Value: sourcePath,  Label: 'Source path' },
      { $Type: 'UI.DataField', Value: sourceSize,  Label: 'Source size (B)' },
      { $Type: 'UI.DataField', Value: sourceMtime, Label: 'Source mtime' }
      // The two JSON payloads are surfaced through a "View JSON" toolbar
      // action wired in the UI manifest (DiagnosticsActions.viewJson)
      // rather than as inline columns — a 20 KB ffprobe blob makes the
      // row uselessly tall when rendered as MultiLineText. The action
      // opens a sap.m.Dialog with two IconTabBar tabs (ffprobe + folder
      // listing) where the same JSON renders pretty in CodeEditor.
    ],
    FieldGroup #Header: {
      Data: [
        { $Type: 'UI.DataField', Value: generatedAt, Label: 'Captured at' },
        { $Type: 'UI.DataField', Value: sourcePath,  Label: 'Source path' },
        { $Type: 'UI.DataField', Value: sourceSize,  Label: 'Source size (B)' },
        { $Type: 'UI.DataField', Value: sourceMtime, Label: 'Source mtime' },
        { $Type: 'UI.DataField', Value: notes,       Label: 'Notes' }
      ]
    },
    FieldGroup #Probe: {
      Data: [
        { $Type: 'UI.DataField', Value: ffprobeData, Label: 'ffprobe JSON',
          ![@UI.MultiLineText]: true }
      ]
    },
    FieldGroup #Folder: {
      Data: [
        { $Type: 'UI.DataField', Value: folderListing, Label: 'Folder listing',
          ![@UI.MultiLineText]: true }
      ]
    },
    Facets: [
      { $Type: 'UI.ReferenceFacet', Label: 'Header',
        Target: '@UI.FieldGroup#Header' },
      { $Type: 'UI.ReferenceFacet', Label: 'ffprobe',
        Target: '@UI.FieldGroup#Probe' },
      { $Type: 'UI.ReferenceFacet', Label: 'Folder listing',
        Target: '@UI.FieldGroup#Folder' }
    ]
  }
);

// ---------------------------------------------------------------------------
// ItemPeople — Cast & Crew facet on the object page. Shows the role plus the
// person's name (via the `person` association). Sorting by role groups
// directors / actors / composers together in the table.
// ---------------------------------------------------------------------------
annotate KatalogService.ItemPeople with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Cast Member',
      TypeNamePlural : 'Cast & Crew',
      Title          : { Value: person.name },
      Description    : { Value: role }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: role,        Label: 'Role' },
      { $Type: 'UI.DataField', Value: person.name, Label: 'Name' }
    ],
    PresentationVariant: {
      SortOrder: [
        { Property: role },
        { Property: person.name }
      ],
      Visualizations: [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// ItemGenres — Genres facet on the object page. Single-column table of genre
// names pulled via the `genre` association.
// ---------------------------------------------------------------------------
annotate KatalogService.ItemGenres with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Genre',
      TypeNamePlural : 'Genres',
      Title          : { Value: genre.name }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: genre.name, Label: 'Genre' }
    ],
    PresentationVariant: {
      SortOrder: [ { Property: genre.name } ],
      Visualizations: [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// MediaSegments — Segments facet on the object page. Sorted by start time
// so the table reads top-to-bottom in playback order. Populated by the
// Phase 2 analyzer service running on GPU nodes; until that ships the
// table is empty and the facet renders the standard "no entries" state.
// ---------------------------------------------------------------------------
annotate KatalogService.MediaSegments with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Segment',
      TypeNamePlural : 'Segments',
      Title          : { Value: kind },
      Description    : { Value: source }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: kind,       Label: 'Kind'       },
      { $Type: 'UI.DataField', Value: startMs,    Label: 'Start (ms)' },
      { $Type: 'UI.DataField', Value: endMs,      Label: 'End (ms)'   },
      { $Type: 'UI.DataField', Value: source,     Label: 'Source'     },
      { $Type: 'UI.DataField', Value: confidence, Label: 'Confidence' },
      { $Type: 'UI.DataField', Value: label,      Label: 'Detail'     }
    ],
    PresentationVariant: {
      SortOrder: [ { Property: startMs } ],
      Visualizations: [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// ItemProcessingSteps — Pipeline / Checklist facet on the object page.
// One row per (item, step). Ops uses this to spot which step a stuck
// item is wedged on; reviewers use it to confirm TMDB / TIDB / transcode
// have all run before they trust the Fiori header.
// ---------------------------------------------------------------------------
annotate KatalogService.ItemProcessingSteps with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Processing step',
      TypeNamePlural : 'Pipeline',
      Title          : { Value: step },
      Description    : { Value: status }
    },
    // Filter bar for the standalone "Processing" tile. Status + step are
    // the primary filters; modifiedAt lets ops narrow to the live window;
    // item.type + item.title cover the natural "show me everything wedged
    // on chromaprint for Family Guy" question.
    SelectionFields: [
      status,
      step,
      modifiedAt,
      item.type,
      item.title
    ],
    LineItem: [
      // item.title surfaces *which* item the row belongs to — without
      // this the standalone list is just step/status without context.
      // The per-item Pipeline facet still renders this column too; it's
      // redundant there but harmless.
      { $Type: 'UI.DataField',         Value: item.title, Label: 'Item'        },
      { $Type: 'UI.DataField',         Value: item.type,  Label: 'Type'        },
      { $Type: 'UI.DataField',         Value: step,       Label: 'Step'        },
      { $Type: 'UI.DataField',         Value: status,     Label: 'Status',     Criticality: statusCriticality },
      { $Type: 'UI.DataField',         Value: attempts,   Label: 'Attempts'    },
      { $Type: 'UI.DataField',         Value: startedAt,  Label: 'Started'     },
      { $Type: 'UI.DataField',         Value: finishedAt, Label: 'Finished'    },
      { $Type: 'UI.DataField',         Value: modifiedAt, Label: 'Modified'    },
      { $Type: 'UI.DataField',         Value: error,      Label: 'Error'       }
    ],
    PresentationVariant: {
      // Most recent activity at the top — when ops opens the tile they
      // care about what's moving *now*, not the alphabetical order of
      // step names. The per-item facet (which still uses this same
      // annotation) reads top-down by step naturally because each item
      // has at most one row per step.
      SortOrder: [ { Property: modifiedAt, Descending: true } ],
      Visualizations: [ '@UI.LineItem' ]
    }
  }
);
annotate KatalogService.ItemProcessingSteps with {
  // Hide the numeric helper column from the list-report so reviewers
  // don't see "Status Criticality = 3" in a column header.
  statusCriticality @UI.Hidden;
};

// ---------------------------------------------------------------------------
// ItemExternalIds — Links facet on the object page. Just source + id; the
// caller can paste the id into the matching service. Building real URLs
// requires a calculated column (which is a view migration), deferred.
// ---------------------------------------------------------------------------
annotate KatalogService.ItemExternalIds with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'External Link',
      TypeNamePlural : 'Links',
      Title          : { Value: externalId },
      Description    : { Value: source }
    },
    LineItem: [
      { $Type: 'UI.DataField', Value: source,     Label: 'Source' },
      { $Type: 'UI.DataField', Value: externalId, Label: 'ID'     }
    ],
    PresentationVariant: {
      SortOrder: [ { Property: source } ],
      Visualizations: [ '@UI.LineItem' ]
    }
  }
);

// ---------------------------------------------------------------------------
// ScanJobs — admin view of the NFS scan history.
// ---------------------------------------------------------------------------
annotate KatalogService.ScanJobs with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Scan job',
      TypeNamePlural : 'Scan jobs',
      Title          : { Value: source },
      Description    : { Value: status }
    },
    SelectionFields: [ source, status ],
    LineItem: [
      { $Type: 'UI.DataField', Value: source,        Label: 'Source'         },
      { $Type: 'UI.DataField', Value: status,        Label: 'Status'         },
      { $Type: 'UI.DataField', Value: startedAt,     Label: 'Started At'     },
      { $Type: 'UI.DataField', Value: finishedAt,    Label: 'Finished At'    },
      { $Type: 'UI.DataField', Value: filesSeen,     Label: 'Files Seen'     },
      { $Type: 'UI.DataField', Value: itemsInserted, Label: 'Items Inserted' },
      { $Type: 'UI.DataField', Value: itemsUpdated,  Label: 'Items Updated'  }
    ],
    Facets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Run',    Label: 'Run',    ID: 'Run' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Counts', Label: 'Counts', ID: 'Counts' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Error',  Label: 'Error',  ID: 'Error' }
    ],
    FieldGroup #Run: {
      Data: [
        { $Type: 'UI.DataField', Value: ID,         Label: 'ID'          },
        { $Type: 'UI.DataField', Value: source,     Label: 'Source'      },
        { $Type: 'UI.DataField', Value: status,     Label: 'Status'      },
        { $Type: 'UI.DataField', Value: startedAt,  Label: 'Started At'  },
        { $Type: 'UI.DataField', Value: finishedAt, Label: 'Finished At' }
      ]
    },
    FieldGroup #Counts: {
      Data: [
        { $Type: 'UI.DataField', Value: filesSeen,     Label: 'Files Seen'     },
        { $Type: 'UI.DataField', Value: itemsInserted, Label: 'Items Inserted' },
        { $Type: 'UI.DataField', Value: itemsUpdated,  Label: 'Items Updated'  }
      ]
    },
    FieldGroup #Error: {
      Data: [
        { $Type: 'UI.DataField', Value: errorMessage, Label: 'Error' }
      ]
    },
    PresentationVariant: {
      SortOrder      : [ { Property: startedAt, Descending: true } ],
      Visualizations : [ '@UI.LineItem' ]
    }
  }
);

annotate KatalogService.ScanJobs with {
  errorMessage @UI.MultiLineText;
};

// ---------------------------------------------------------------------------
// Global Settings — key/value form for the packager language whitelist,
// Validate cleanup thresholds, etc. One ListReport / ObjectPage pair
// keyed by `key` (visible) on a UUID surrogate primary key (CAP
// requirement). Migration 022 seeds the default rows.
// ---------------------------------------------------------------------------
annotate KatalogService.Settings with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Setting',
      TypeNamePlural : 'Settings',
      Title          : { Value: ![key] },
      Description    : { Value: valueText }
    },
    SelectionFields: [ ![key], valueType ],
    LineItem: [
      { $Type: 'UI.DataField', Value: ![key],      Label: 'Key'         },
      { $Type: 'UI.DataField', Value: valueText,   Label: 'Value'       },
      { $Type: 'UI.DataField', Value: valueType,   Label: 'Type'        },
      { $Type: 'UI.DataField', Value: description, Label: 'Description' },
      { $Type: 'UI.DataField', Value: modifiedAt,  Label: 'Modified'    }
    ],
    Facets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#General', Label: 'Setting', ID: 'General' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Audit',   Label: 'Audit',   ID: 'Audit' }
    ],
    FieldGroup #General: {
      Data: [
        { $Type: 'UI.DataField', Value: ![key],      Label: 'Key'         },
        { $Type: 'UI.DataField', Value: valueText,   Label: 'Value'       },
        { $Type: 'UI.DataField', Value: valueType,   Label: 'Type'        },
        { $Type: 'UI.DataField', Value: description, Label: 'Description' }
      ]
    },
    FieldGroup #Audit: {
      Data: [
        { $Type: 'UI.DataField', Value: ID,          Label: 'ID'         },
        { $Type: 'UI.DataField', Value: createdAt,   Label: 'Created At' },
        { $Type: 'UI.DataField', Value: modifiedAt,  Label: 'Modified'   }
      ]
    },
    PresentationVariant: {
      SortOrder      : [ { Property: ![key] } ],
      Visualizations : [ '@UI.LineItem' ]
    }
  }
);

annotate KatalogService.Settings with {
  // The schema-doc string belongs in the description field, but
  // multi-line wrapping in the ListReport row is awful — let the
  // ObjectPage form render it as a textarea instead.
  description @UI.MultiLineText;
  // `key` is operator-visible identity; nobody should rename a key
  // in production (existing consumers grep for the exact string).
  // Force read-only in the form so accidental clicks don't break
  // the packager / Validate path.
  ![key] @Common.FieldControl: #ReadOnly;
};

// ---------------------------------------------------------------------------
// Download plane — Fiori "Downloads" tile annotations.
// ---------------------------------------------------------------------------
annotate KatalogService.DownloadJobs with @(
  UI: {
    HeaderInfo: {
      TypeName       : 'Download',
      TypeNamePlural : 'Downloads',
      Title          : { Value: title },
      Description    : { Value: adapter }
    },
    // Progress as a gauge data point so the LineItem can render a bar.
    DataPoint #Progress: {
      Value         : progressPct,
      TargetValue   : 100,
      Visualization : #Progress
    },
    // Colour the state text by the computed criticality column.
    DataPoint #State: {
      Value       : state,
      Criticality : stateCriticality
    },
    SelectionFields: [ adapter, state ],
    LineItem: [
      { $Type: 'UI.DataField',               Value: title,   Label: 'Title'    },
      { $Type: 'UI.DataField',               Value: adapter, Label: 'Client'   },
      { $Type: 'UI.DataFieldForAnnotation',  Target: '@UI.DataPoint#State',    Label: 'State'    },
      { $Type: 'UI.DataFieldForAnnotation',  Target: '@UI.DataPoint#Progress', Label: 'Progress' },
      { $Type: 'UI.DataField',               Value: speedBps,    Label: 'Speed (B/s)' },
      { $Type: 'UI.DataField',               Value: etaSec,      Label: 'ETA (s)'     },
      { $Type: 'UI.DataField',               Value: lastEventAt, Label: 'Updated'     }
    ],
    Facets: [
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Job',      Label: 'Job',      ID: 'Job' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Progress', Label: 'Progress', ID: 'Progress' },
      { $Type: 'UI.ReferenceFacet', Target: '@UI.FieldGroup#Result',   Label: 'Result',   ID: 'Result' }
    ],
    FieldGroup #Job: {
      Data: [
        { $Type: 'UI.DataField', Value: title,        Label: 'Title'        },
        { $Type: 'UI.DataField', Value: adapter,      Label: 'Client'       },
        { $Type: 'UI.DataField', Value: clientJobId,  Label: 'Client Job ID'},
        { $Type: 'UI.DataField', Value: wantedItemId, Label: 'Katalog Item' },
        { $Type: 'UI.DataFieldForAnnotation', Target: '@UI.DataPoint#State', Label: 'State' }
      ]
    },
    FieldGroup #Progress: {
      Data: [
        { $Type: 'UI.DataFieldForAnnotation', Target: '@UI.DataPoint#Progress', Label: 'Progress' },
        { $Type: 'UI.DataField', Value: downloadedBytes, Label: 'Downloaded (bytes)' },
        { $Type: 'UI.DataField', Value: sizeBytes,       Label: 'Total (bytes)'     },
        { $Type: 'UI.DataField', Value: speedBps,        Label: 'Speed (B/s)'       },
        { $Type: 'UI.DataField', Value: etaSec,          Label: 'ETA (s)'           },
        { $Type: 'UI.DataField', Value: startedAt,       Label: 'Started At'        },
        { $Type: 'UI.DataField', Value: lastEventAt,     Label: 'Last Event'        }
      ]
    },
    FieldGroup #Result: {
      Data: [
        { $Type: 'UI.DataField', Value: completedAt,  Label: 'Completed At' },
        { $Type: 'UI.DataField', Value: files,        Label: 'Files'        },
        { $Type: 'UI.DataField', Value: errorMessage, Label: 'Error'        }
      ]
    },
    PresentationVariant: {
      SortOrder      : [ { Property: lastEventAt, Descending: true } ],
      Visualizations : [ '@UI.LineItem' ]
    }
  }
);

annotate KatalogService.DownloadJobs with {
  files        @UI.MultiLineText;
  errorMessage @UI.MultiLineText;
};
