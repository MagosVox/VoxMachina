/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.WITNESSED_FAMILY_FORMAT_KEYS
import com.voxmachinaaudio.player.data.Song

/**
 * Room entity for cached library songs.
 *
 * Source of truth is MediaStore (for [SOURCE_MEDIASTORE] entries) and direct filesystem scan
 * (for [SOURCE_FILESYSTEM] entries). This is a cache — destructive migration is acceptable
 * because MediaStore entries rebuild from MediaStore, and filesystem entries rebuild from the
 * next [LibrarySyncManager.sync] filesystem phase.
 *
 * Art resolution: [embeddedArtPath] is populated by resolveArt — for [SOURCE_FILESYSTEM] rows
 * with non-null [apicOffset], via RandomAccessFile APIC read; otherwise via
 * MediaMetadataRetriever.embeddedPicture; with folder-art sidecar fallback when both return null.
 * [artResolved] distinguishes "not yet scanned" (false) from "scanned,
 * no embedded art found" (true + null path). charter.§I.1: truth, not convenience.
 */
@Entity(
    tableName = "songs",
    indices = [
        Index("artist"),
        Index("albumId"),
        Index("artResolved"),
        Index("dateAdded"),
        Index("mimeType"),
        Index("bitDepth"),
        Index("sampleRate"),
        Index("durationMs"),
        Index("releaseYear"),
        // One row per physical file: prevents double-indexing across discovery surfaces
        // (MediaStore and SAF walker) and provides the collision-detection anchor for
        // cross-source merge at ingest. The canonicalLocation funnel produces matching
        // strings for MS-side and SAF-side rows pointing at the same directory.
        Index(value = ["canonicalLocation", "fileName"], unique = true),
        // Secondary index for SAF-side scoped queries (per-tree mtime sweeps,
        // delete-by-tree-prefix).
        Index(value = ["treeAuthority", "parentDocId"]),
        // Indices for Rediscovery Augury shelf consumers.
        // bpm index deferred until the Tempo-Ladder shelf is measured.
        Index("genre"),
        Index("compilation"),
    ],
)
data class SongEntity(
    @PrimaryKey val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val uri: String,
    val albumArtUri: String?,
    val embeddedArtPath: String?,
    val artResolved: Boolean,
    /**
     * Canonical location string — the single funnel through
     * [com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer].
     * MS-side and SAF-side rows for
     * the same physical directory produce equal strings here, which is what
     * the `(canonicalLocation, fileName)` unique index relies on.
     */
    val canonicalLocation: String,
    /**
     * SAF tree-URI authority for rows discovered through the SAF walker
     * ([com.voxmachinaaudio.player.data.SafFilesystemScanner]).
     * Null for MediaStore-origin rows.
     */
    val treeAuthority: String? = null,
    /**
     * SAF document id of the parent directory for rows discovered through
     * the SAF walker. Null for MediaStore-origin rows.
     */
    val parentDocId: String? = null,
    val dateAdded: Long,
    val bitDepth: Int?,
    val sampleRate: Int?,
    /** MediaStore DATE_MODIFIED for staleness detection during diff sync. */
    val dateModified: Long = 0L,
    /**
     * Forge-witnessed MIME type (e.g., "audio/flac"). Used for decoder selection and the
     * Library Format facet. Prefers [com.voxmachinaaudio.player.data.FilesystemScanPolicy.NICHE_EXTENSIONS]
     * over the raw MediaStore value for the unambiguous niche-extension set (see
     * `witnessedMimeType` / `MediaAnnalist.buildFromMediaStoreSeed`); falls back to the raw
     * MediaStore MIME otherwise.
     */
    val mimeType: String? = null,
    /** Track number within album (1-based). Null if unavailable. */
    val trackNumber: Int? = null,
    /** Disc number for multi-disc albums (1-based). Null if unavailable. */
    val discNumber: Int? = null,
    /**
     * Album artist tag. Seeded from MediaStore on API 30+ (null on API 29 at that stage),
     * then wholesale-overwritten by the format-native tag-enrichment pass
     * ([com.voxmachinaaudio.player.data.LibrarySyncManager.enrichTagsParallel] →
     * `extractTagsOnly` — ALBUMARTIST/TPE2/aART/APEv2), which is not API-gated. MediaStore
     * is only the initial seed; the steady-state value is the Engine's own witnessed
     * format-native album-artist. Placeholder sentinels are censored at the enrichment
     * boundary rather than surfacing as a fabricated album-artist.
     */
    val albumArtist: String? = null,
    /**
     * Staleness gate for the tag-enrichment pass.
     *
     * Stores the value of [dateModified] at the time [LibrarySyncManager.enrichTagsParallel]
     * last visited this row. The [SongDao.tagEnrichmentCandidates] predicate selects rows
     * where this column is NULL (never visited) OR differs from the current [dateModified]
     * (file was re-tagged since last visit). Together with the atomicity invariant of the
     * [SongDao.batchUpdateTagEnrichment] `@Transaction`, this closes the idempotency
     * contract: second invocation on the same `(row, dateModified)` pair is a
     * structural no-op.
     *
     * NULL for rows created before schema 24 and for
     * rows that have not yet been visited by [LibrarySyncManager.enrichTagsParallel].
     * Default null for destructive-migration / new-ingest compatibility.
     *
     * **The same column gates the five newer tag axes** — [SongDao.tagEnrichmentCandidates]'
     * predicate ORs in any of the five tag axes still null. The squashed
     * `MIGRATION_23_24` ALTER TABLE lands every
     * row at NULL by default — an explicit reset is unnecessary because at v23 (the
     * last released schema) no row has the column at all. Do NOT add a separate
     * per-field visit marker without revisiting this column's contract.
     */
    val lastEnrichedDateModified: Long? = null,
    /**
     * MusicBrainz **track** ID. Not populated from MediaStore — reserved for future
     * enrichment. **Distinct from [albumMbid] (MusicBrainz RELEASE/album id, populated by
     * the tag-extraction pass) — never conflate.**
     */
    val mbid: String? = null,
    /**
     * Audio file name (e.g. `"01 - Track Title.flac"`). Derived from [MediaStore.Audio.Media.DATA].
     * Default empty string for destructive-migration compatibility (cache rebuilds on schema bump).
     */
    val fileName: String = "",
    /**
     * Entry origin: [SOURCE_MEDIASTORE] (default) or [SOURCE_FILESYSTEM].
     * Filesystem entries carry deterministic negative synthetic IDs (see [FilesystemScanPolicy]).
     * MediaStore entries carry positive IDs assigned by the OS.
     */
    @ColumnInfo(defaultValue = "0")
    val sourceType: Int = SOURCE_MEDIASTORE,
    /**
     * File size in bytes. Sourced from `MediaStore.Audio.Media.SIZE` for
     * MediaStore-origin entries, `File.length()` for filesystem-origin
     * entries. Nullable for backward compatibility — pre-schema-11 rows
     * carry NULL until the next sync re-upserts them.
     *
     * Consumed by the `LargestFile` Canonical
     * Preference rung. NULL sorts to the bottom of "largest first"
     * comparisons (treated as smallest) — never fabricated, never
     * inferred from another field.
     *
     * Added in schema 11.
     */
    val fileSize: Long? = null,
    /**
     * Absolute file offset (in bytes) of the image-byte payload inside the APIC frame.
     * Set during the niche-format extraction pass for [SOURCE_FILESYSTEM] rows that carry
     * an ID3v2 APIC frame; also set for arbitrated [SOURCE_MEDIASTORE] rows where MediaStore
     * was incapable and [MediaAnnalist.buildFromMediaStoreSeed] performed RAF extraction.
     *
     * APIC persistence for [SOURCE_FILESYSTEM] rows: populated from ID3v2 APIC during niche
     * extraction. APIC persistence for arbitrated [SOURCE_MEDIASTORE] rows: populated by
     * [MediaAnnalist] when MediaStore could not supply complete metadata (schema 14).
     *
     * **Capable [SOURCE_MEDIASTORE] rows:** not always null.
     * [com.voxmachinaaudio.player.data.LibrarySyncManager]'s `resolveArt`
     * typed complement walks a capable row's own file once (`extractPictureLocators`)
     * and, on a positive typed-front find plus a successful bake, persists the offset here
     * (conditional write; a failed/MMR-fallback resolve leaves the prior value, if
     * any, untouched). Absent that positive find, capable MS rows still default to null and
     * continue using MMR + albumArtUri.
     *
     * Added in schema 12; extended in schema 14 (arbitrated MediaStore rows).
     */
    val apicOffset: Long? = null,
    /**
     * Size (in bytes) of the APIC image-byte payload, corresponding to [apicOffset].
     * Null when [apicOffset] is null. Together they describe a RAF read window for art
     * extraction without re-parsing the full ID3v2 tag.
     *
     * Populated for [SOURCE_FILESYSTEM] rows with an ID3v2 APIC frame, and for arbitrated
     * [SOURCE_MEDIASTORE] rows where [MediaAnnalist.buildFromMediaStoreSeed] performed RAF
     * extraction. **Capable [SOURCE_MEDIASTORE] rows:**
     * see [apicOffset] — not unconditionally null; carries the typed-front size on the
     * same positive-find-plus-bake condition, arbitrated rows fall back to MMR + albumArtUri
     * absent that.
     *
     * Added in schema 12; extended in schema 14 (arbitrated MediaStore rows).
     */
    val apicSize: Int? = null,
    /**
     * Absolute path to the cached back-cover JPEG (`cacheDir/art/{id}_back.jpg`), or null
     * if no type-4 (back cover) embedded picture was found. **Display-only — deliberately
     * NOT surfaced on [com.voxmachinaaudio.player.data.Song] or any scrobble/external
     * surface** (mirrors the structural exclusion the five tag-axis fields
     * ([genre], [composer], [compilation], [bpm], [initialKey]) already follow — see [toSong] KDoc).
     * Populated by
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.resolveArt]'s back arm,
     * parallel to [embeddedArtPath]'s front arm, via the shared `resolveOneApicSlot` helper.
     *
     * Acquisition rides the same typed-decode pass that resolves [apicOffset] — the back
     * triad is populated whenever [apicOffsetBack] / [apicSizeBack] carry a persisted
     * locator AND the RAF bake succeeds. A row that has never had a back cover discovered
     * carries null here — literal absence, never a fabricated marker.
     */
    val embeddedArtPathBack: String? = null,
    /**
     * Absolute file offset (in bytes) of the image-byte payload inside the type-4
     * (back cover) typed picture — the back-slot twin of [apicOffset]. Sourced from:
     *  - FLAC PICTURE block type 4 via
     *    [com.voxmachinaaudio.player.audio.flac.FlacMetadataBlockWalker].
     *  - ID3v2 APIC (type 4) via [com.voxmachinaaudio.player.data.Id3v2FrameDecoder]
     *    (MP3/WAV/AIFF/DSF/DFF containers). **Taint contract:**
     *    a tag-level unsync taint (whole-TAG property)
     *    disqualifies BOTH offsets, but a PER-FRAME unsync taint does NOT — the back
     *    frame's own [com.voxmachinaaudio.player.data.Id3v2Tags.perFrameUnsyncOnBackApic]
     *    flag gates this offset independently of the front's
     *    [com.voxmachinaaudio.player.data.Id3v2Tags.perFrameUnsyncOnApic]. A v2.4 file
     *    can carry a clean front APIC alongside a per-frame-unsync'd back APIC (or the
     *    inverse); both are real and independently taint-gated.
     *  - MP4 `covr` entry[1] (positional convention) via
     *    [com.voxmachinaaudio.player.audio.mp4.Mp4AtomWalker] — **read-side carries a
     *    defensive persisted-vs-reparsed check** ([com.voxmachinaaudio.player.data.LibrarySyncManager.resolveArt]):
     *    the freshly re-parsed `covr[1]` offset at read time is diffed against this
     *    persisted value; a mismatch (external reorder) collapses to absence, never a
     *    mis-displayed picture.
     *  - APEv2 `Cover Art (Back)` (WavPack/Monkey's) via
     *    [com.voxmachinaaudio.player.data.ApeV2FrameDecoder] — a distinct item key,
     *    not a shared typed field.
     *
     * **Display-only — NOT surfaced on [com.voxmachinaaudio.player.data.Song] or
     * scrobble/external surfaces.** Null when no type-4 picture is present, the
     * containing tag/frame is unsync-tainted, or (MP4 only) the persisted-vs-reparsed
     * check fails.
     */
    val apicOffsetBack: Long? = null,
    /**
     * Size (in bytes) of the type-4 (back cover) image-byte payload, corresponding to
     * [apicOffsetBack] — the back-slot twin of [apicSize]. Null when [apicOffsetBack] is
     * null. Together they describe a RAF/PFD read window for back-cover extraction,
     * mirroring [apicOffset]/[apicSize]'s contract exactly.
     *
     * **Display-only — NOT surfaced on [com.voxmachinaaudio.player.data.Song] or
     * scrobble/external surfaces.**
     */
    val apicSizeBack: Int? = null,
    /**
     * Release year (4-digit integer, e.g. 1985). Populated from:
     *  - [MediaStore.Audio.Media.YEAR] for MediaStore-origin rows.
     *  - ID3v2 TYER (v2.3) / TDRC (v2.4) for DSF files via [MediaAnnalist].
     *  - Vorbis Comment DATE for OGG/FLAC filesystem-origin files.
     *  - MP4 ©day atom for M4A/AAC filesystem-origin files.
     * Null when unavailable or unparseable.
     *
     * Added in schema 13.
     */
    val releaseYear: Int? = null,
    /**
     * Compressed-DSD codec discriminator. NULL for raw DSF/DFF rows ingested under
     * [DSD_MIME_TYPES] — the [toSong] `isDsd` derivation falls back to the MIME set for
     * those. Set to `"WVDSD"` for WavPack-DSD ingest and `"DST "` for
     * DST-compressed DFF ingest by [com.voxmachinaaudio.player.data.MediaAnnalist].
     *
     * The column was added by `Migration(19, 20)` with no value backfill — the migration
     * body is `ALTER TABLE ADD COLUMN` only. Legacy rows remain NULL until re-ingested
     * through MediaAnnalist (the migration carries no inert UPDATE statements: the table
     * was empty after the MIGRATION_18_19 destructive recreate, and immutable migration
     * history refuses inert SQL).
     *
     * Trailing space on `"DST "` is the DFF/DSDIFF CMPR 4CC artifact and is stripped at
     * dispatch sites via [isDsdByMimeOrCompression] (`trimEnd(' ')`). The persisted form preserves the
     * 4CC convention for round-trip clarity.
     *
     * Consumed by:
     *  - [toSong] (and `SongListRow.toSong()`) — `isDsd` recognizes
     *    [isDsdByMimeOrCompression] over `DSD_COMPRESSION_TYPES` (set of `WVDSD` / `DST` / `DSD` 4CCs) in addition to the legacy DSD-MIME set.
     *  - `SessionCreationDispatcher.acquireDsdByteSource` `when` dispatch — reads the
     *    column only as a hint; `QueueEventBridge.activeDsdStreamInfo()` re-parses the
     *    file via `parseDsdHeader` for authoritative `compressionType` at playback time.
     *
     * Added in schema 20.
     */
    val compressionType: String? = null,

    /**
     * On-disk container envelope name, sanitized at the probe boundary.
     *
     * Added in schema 21.
     *
     * Populated at scan time by [com.voxmachinaaudio.player.data.SourceFidelityProbe]
     * from FFmpeg's `iformat->name` (non-FLAC path) or native FLAC bridge
     * (lowercased). Null when:
     *  - The row is DSD-class (probe short-circuits on DSD MIMEs at
     *    `SourceFidelityProbe.kt:83`; DSD envelope rides
     *    [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata.envelope]
     *    via session-time parser stamping).
     *  - The probe failed natively or returned the C++ `"unknown"` sentinel.
     *  - The row predates this column (no backfill — older rows render envelope
     *    as null and elide cleanly in Pipeline Peek / Advanced Diagnostics).
     *
     * Consumed only by the UI render seam (Pipeline Peek + Advanced Diagnostics)
     * via [com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle.envelopeFromContainerFormat].
     * Witness-only field.
     */
    val containerFormat: String? = null,
    /**
     * Genre is consumed only by the Rediscovery Augury surface (anticipated shelves:
     * Year+Genre cross-shelves, Decade+Genre, Genre-of-the-Day; see `RediscoveryAuguryShelves.kt`
     * once filed). Do NOT surface in track / album / now-playing / playlist-detail /
     * library-row / context-menu / share / Codex UI OR [com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata]
     * payloads OR any external data-export surface without doctrinal amendment.
     * Sibling-precedent: ReplayGain. Sibling-binding: `ScrobbleMetadata`.
     *
     * Added in schema 25.
     */
    val genre: String? = null,
    /**
     * Composer is consumed by the Rediscovery Augury surface (anticipated shelf: The
     * Composer's Shelf, composer-adjacency). Do NOT surface on [Song] / scrobble /
     * external surfaces. Sibling-precedent: ReplayGain.
     *
     * **Carve-out:** composer ALSO surfaces via
     * the Charta-scoped [ChartaProvenance] carrier ([SongDao.chartaProvenance]) ONLY,
     * consumed by the Pressing Sheet per-track overlay. This carves ONLY the Charta out
     * of the "do NOT surface in UI" restriction above — the carrier is not a [Song]
     * field, so the library / sort / facet / scrobble / external-surface exclusion is
     * otherwise unchanged and unweakened.
     *
     * Added in schema 25.
     */
    val composer: String? = null,
    /**
     * Compilation flag is consumed only by the Rediscovery Augury surface (anticipated shelf:
     * Compilation shelf, VA-distinction). Persisted as nullable INTEGER, three-state
     * (0/1/NULL). Do NOT surface in UI / scrobble / external surfaces.
     * Sibling-precedent: ReplayGain.
     *
     * Added in schema 25.
     */
    val compilation: Boolean? = null,
    /**
     * BPM is consumed only by the Rediscovery Augury surface (anticipated shelves:
     * Downtempo House, Same Tempo as Now Playing, Tempo Ladder). Domain 1..999.
     * Do NOT surface in UI / scrobble / external surfaces.
     * Sibling-precedent: ReplayGain. Sibling-binding: `ScrobbleMetadata`.
     *
     * For MP3 specifically, BOTH the full-scan and walker paths consult APEv2 secondary
     * when ID3v2 primary leaves this field null. Per Charter A1.3 + §I.1, the cascade
     * lives inside
     * [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor.extract] (the charter-
     * correct altitude — the seam that owns MP3 bpm/initialKey knowledge); the original
     * carve-out at
     * [com.voxmachinaaudio.player.data.MediaAnnalist.extractTagsOnly] is retained
     * as structural fail-safe.
     *
     * Added in schema 25.
     */
    val bpm: Int? = null,
    /**
     * Initial musical key is consumed only by the Rediscovery Augury surface
     * (anticipated shelves: Harmonic Next, Same Key shelf). Do NOT surface in UI /
     * scrobble / external surfaces. Sibling-precedent: ReplayGain.
     *
     * For MP3 specifically, BOTH the full-scan and walker paths consult APEv2 secondary
     * when ID3v2 primary leaves this field null. Per Charter A1.3 + §I.1, the cascade
     * lives inside
     * [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor.extract] (the charter-
     * correct altitude — the seam that owns MP3 bpm/initialKey knowledge); the original
     * carve-out at
     * [com.voxmachinaaudio.player.data.MediaAnnalist.extractTagsOnly] is retained
     * as structural fail-safe.
     *
     * Added in schema 25.
     */
    val initialKey: String? = null,
    /**
     * MusicBrainz **release** (album-level) id — rank 1 of the release
     * discriminator cascade. Part of the release-level discriminator that,
     * together with `album` + album-identity artist, widens album identity to
     * distinguish distinct pressings/editions of the same title by the same artist.
     *
     * **Distinct from [mbid] (track-level MusicBrainz id) — never conflate.** `mbid` is
     * reserved for future track-level enrichment and is not currently populated from any
     * source; `albumMbid` is the MusicBrainz RELEASE id witnessed at tag-extraction time
     * (Vorbis `MUSICBRAINZ_ALBUMID` / ID3v2 `TXXX` desc `MusicBrainz Album Id` / MP4
     * `----` `mean=com.apple.iTunes` `name=MusicBrainz Album Id`).
     */
    val albumMbid: String? = null,
    /**
     * Release-media discriminator (e.g. `"CD"`, `"Vinyl"`, `"SACD"`) — rank 2 of the
     * release discriminator cascade.
     */
    val albumMedia: String? = null,
    /**
     * Release-version / subtitle discriminator (e.g. `"Deluxe Edition"`, `"Remastered"`)
     * — rank 3 of the release discriminator cascade.
     */
    val albumVersion: String? = null,
    /**
     * Catalog-number discriminator — rank 4 (weakest rung) of the release
     * discriminator cascade.
     */
    val albumCatalogNumber: String? = null,
    /**
     * Release UPC/EAN barcode — rank 2 of the release discriminator
     * cascade (inserted between [albumMbid] and [albumMedia] at the consumer seam).
     * Album-level identity field, distinct from any future track-level barcode
     * lookalike (none exists today).
     */
    val albumBarcode: String? = null,
    /**
     * Record label / publisher — **display-only, NEVER enters the identity path**. A
     * label is a grouping attribute (dozens of albums share one; two editions of the
     * same album often share it) — it would distinguish almost nothing as a
     * discriminator while widening the identity surface. Surfaced on the Pressing Sheet
     * via a dedicated projection that bypasses the [Song] domain object
     * (structural exclusion), same pattern as the other Charta rows.
     *
     * Named `recordLabel`, not `label` — unambiguous against UI-label vocabulary and the
     * Sanctum share-card `label` field.
     */
    val recordLabel: String? = null,
    /**
     * **Enrichment-generation staleness marker.**
     *
     * A monotonically-increasing per-song counter, bumped by
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]
     * on the WRITE-LANDED fact — the atomic swap actually landing the new
     * tag bytes on disk — NOT on that same motion's later re-read/rebind
     * completing (that class's own `songEnrichmentGenerationDao` KDoc: two
     * call sites, one per post-swap re-read outcome, so a landed write bumps
     * this marker even when the post-swap re-read itself fails). SYNCHRONOUSLY
     * with an enrichment-apply tag write landing, never on a library sync /
     * MediaStore re-scan. This is the signal
     * [lastEnrichedDateModified] cannot provide:
     * that column is written ONLY
     * at MediaStore/library sync
     * ([com.voxmachinaaudio.player.data.MediaAnnalist]/
     * [com.voxmachinaaudio.player.data.LibrarySyncManager]), so it does
     * NOT move when an enrichment apply changes tags and lags indefinitely
     * for SAF writes — this column exists SPECIFICALLY so a re-query
     * staleness check has a signal that DOES move at the moment tags
     * actually change.
     *
     * **Scope — fires ONLY for enrichment-apply writes through
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator],
     * NOT for out-of-band external tag edits** (a listener editing the file
     * in a third-party tagger, then re-scanning the library, does NOT bump
     * this column — the correct, narrower scope for the
     * cross-source re-admission case).
     *
     * **Consumer:** [com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentDao]'s
     * own stale-terminal-row sweep compares a
     * [com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity]'s
     * own [com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity.admittedAtGeneration]
     * snapshot against THIS live column to decide re-admission — see that
     * field's own KDoc. **Deliberately placed on [SongEntity], not on
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity]** —
     * placing it on `EnrichmentEntity` would couple the marker to that
     * entity's shared-row work. Default `0L` for every pre-existing row
     * (destructive-migration-compatible default; the additive migration also
     * seeds `0` explicitly for every existing row, per that migration's own
     * KDoc).
     */
    val enrichmentWriteBackGeneration: Long = 0L,
    /**
     * MusicBrainz ISRC (International Standard Recording Code). **Column only** —
     * the harvested value is parsed/persisted onto
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.fetchedIsrc]
     * (the recording-scoped work-queue field); no writer touches this
     * column yet. This is the DURABLE library-side home the future write-back
     * path (codes + native `KeyTableForField` land together)
     * lands the accepted value on, mirroring [mbid]'s own "reserved for
     * future enrichment, not yet populated from any source" posture. Null
     * until a writer is wired.
     */
    val isrc: String? = null,
    /**
     * Original-release date witness — track/release-level identity string, e.g.
     * `"1987-07-15"` or a bare year. Sourced from the ID3v2 `TDOR` direct frame
     * (+ legacy `TORY`), Vorbis `ORIGINALDATE`, MP4 `----:com.apple.iTunes:ORIGINALDATE`
     * freeform, or APEv2 `Original Date`.
     *
     * **DISTINCT from [releaseYear]** — a deliberate type-widening, NOT a
     * duplicate/replacement. [releaseYear] parses the RECORDING date family
     * (`DATE`/`TYER`/`TDRC`/`©day`) down to a 4-digit `Int`; this column reads
     * the ORIGINAL-RELEASE date family (`TDOR`/`TORY`/`ORIGINALDATE`/
     * `Original Date`) verbatim as a `String`, never truncated to 4 characters.
     * The two arms never collide — disjoint keys, disjoint columns.
     */
    val releaseDate: String? = null,
    /**
     * Discogs-style musical style/subgenre tag (e.g. `"IDM"`, `"Ambient"`) —
     * DELIBERATELY NEVER merged with [genre] (Discogs' own genre/style taxonomy
     * distinction). Sourced from ID3v2 `TXXX:STYLE`, Vorbis `STYLE`, MP4
     * `----:com.apple.iTunes:STYLE` freeform, or APEv2 `Style`.
     */
    val style: String? = null,
    /**
     * Release-country witness (e.g. `"UK"`, `"US"`). Sourced from ID3v2
     * `TXXX:RELEASECOUNTRY`, Vorbis `RELEASECOUNTRY`, MP4
     * `----:com.apple.iTunes:MusicBrainz Album Release Country` freeform
     * (canonical taglib atom name, NOT the plain `RELEASECOUNTRY` name the
     * ID3v2/Vorbis arms use — mirror per-format, do not unify), or APEv2
     * `Release Country`.
     */
    val country: String? = null,
    /**
     * Producer credit, display-only. Sourced from a FLAT `TXXX:PRODUCER`
     * ID3v2 frame (deliberately NOT `TIPL`/`IPLS`, no involved-people-list
     * parser exists), Vorbis `PRODUCER`, MP4 `----:com.apple.iTunes:PRODUCER`
     * freeform, or APEv2 `Producer`.
     */
    val producer: String? = null,
    /**
     * Engineer credit, display-only. Sourced from a FLAT `TXXX:ENGINEER`
     * ID3v2 frame (deliberately NOT `TIPL`/`IPLS`), Vorbis `ENGINEER`, MP4
     * `----:com.apple.iTunes:ENGINEER` freeform, or APEv2 `Engineer`.
     */
    val engineer: String? = null,
    /**
     * Mixer credit, display-only. Sourced from a FLAT `TXXX:MIXER` ID3v2
     * frame (deliberately NOT `TIPL`/`IPLS`), Vorbis `MIXER`, MP4
     * `----:com.apple.iTunes:MIXER` freeform, or APEv2 `Mixer`.
     */
    val mixer: String? = null,
    /**
     * The codec our own readers found in the file, in FFmpeg's names (`"alac"`, `"aac"`,
     * `"flac"`, `"vorbis"`, `"pcm_mulaw"`, `"wmalossless"`...). Set only where a reader
     * knows it: [com.voxmachinaaudio.player.audio.mp4.Mp4Extractor] (the `stsd` entry),
     * [com.voxmachinaaudio.player.audio.ogg.OggExtractor] (the Vorbis id packet, and
     * `flac` from the Ogg-FLAC mapping header), the
     * WAV and AIFF / AIFF-C readers (PCM by width and byte order, and the listed compressed
     * formats), and the FFmpeg probe's decoder name when the codec table knows it. Null
     * everywhere else, and a null codec classifies by MIME exactly as before.
     *
     * Written by [com.voxmachinaaudio.player.data.MediaAnnalist.buildEntity],
     * [com.voxmachinaaudio.player.data.MediaAnnalist.arbitrateMsSeed], the Tier-2 probe
     * and the tag-enrichment pass (which never erases a stored codec), and carried over a changed
     * MediaStore row's rebuild. Read by [codecClassOf] and [mappedBitDepth] in the three
     * `toSong` mappers and in [SongDao.countLossless]'s fold, and by the tag-enrichment
     * candidate read as its cascade fallback.
     *
     * Added in schema 42.
     */
    val codec: String? = null,
) {
    companion object {
        const val SOURCE_MEDIASTORE = 0
        const val SOURCE_FILESYSTEM = 1

        /**
         * Canonical DSD MIME-type set. Source of truth across the engine, referenced
         * directly by `SourceFidelityProbe` (DSD short-circuit) and `LibrarySyncManager`
         * Tier 2 exclusion so no copy can drift.
         */
        internal val DSD_MIME_TYPES = setOf(
            "audio/dsf", "application/dsf", "audio/x-dsf",
            "audio/dff", "application/dff", "audio/x-dff", "audio/dsd", "audio/x-dsd",
        )

        /**
         * Canonical DSD compressionType-4CC set. Mirrors the [DSD_MIME_TYPES] pattern
         * for the symmetric column-side discriminator. All three 4CCs are written by
         * DffContainerParser (uncompressed DSDIFF default "DSD ", DST-compressed "DST"
         * from CMPR chunk) and WavpackExtractor ("WVDSD" literal).
         *
         * Consumed by:
         *  - [toSong] and [SongListRow.toSong] — `isDsd` recognizes
         *    compressionType in this set in addition to the DSD-MIME set, rescuing the
         *    narrow-MIME-edge cohort where a SAF provider supplies a non-canonical MIME
         *    that bypasses the MediaAnnalist fallback at MediaAnnalist.kt:911-915.
         */
        internal val DSD_COMPRESSION_TYPES = setOf("WVDSD", "DST", "DSD")
    }
}

/**
 * The ONE statement of the DSD union: a row is DSD by EITHER signal, its MIME type (case-folded) in
 * [SongEntity.DSD_MIME_TYPES], or its compression type (trailing SPACES trimmed: the DSDIFF CMPR 4CC is printable
 * ASCII, so a space is the only whitespace it can carry, and SQL `RTRIM` in [SongDao.staleDsdDecimatorCandidates]
 * trims exactly that) in [SongEntity.DSD_COMPRESSION_TYPES]. The library and loudness sites (the mappers' `isDsd`,
 * [BackfillCandidateRow.isDsd], [isDsdContent], the loudness decoder's dispatch) call this; the SQL predicate
 * restates it from the same two sets and cannot drift from them. Two fences restate the compression half on their own
 * terms and are NOT this union: `TagWriteBackOrchestrator.isFencedCompressionType` (`trimEnd()`, any whitespace, which
 * errs toward fencing) and the SQL write fence, `WRITABLE_FORMAT_FENCE_SQL` (`TRIM` over its own list; the one copy, shared by the fingerprint and Discogs queries). On the printable-ASCII 4CC the
 * three readings agree.
 */
internal fun isDsdByMimeOrCompression(mimeType: String?, compressionType: String?): Boolean =
    mimeType?.lowercase() in SongEntity.DSD_MIME_TYPES ||
        compressionType?.trimEnd(' ') in SongEntity.DSD_COMPRESSION_TYPES

/** [isDsdByMimeOrCompression] of this persisted row, for callers that hold the entity and not the mapped song (the loudness scanners' cache-first test). */
internal fun SongEntity.isDsdContent(): Boolean = isDsdByMimeOrCompression(mimeType, compressionType)

/**
 * The ONE derivation of a library row's [CodecClass]: the codec-priority rule
 * ([LosslessContainerOracle.classify]) over the row's MIME, its stored [SongEntity.codec] and the
 * DSD union above. The three `toSong` mappers call it once per row; the Sanctum's
 * [SongDao.countLossless] folds its grouped rows through it. A null codec classifies exactly as
 * the MIME table alone does (step 2 of the rule yields UNKNOWN and step 3 decides).
 */
internal fun codecClassOf(mimeType: String?, codec: String?, compressionType: String?): CodecClass =
    LosslessContainerOracle.classify(mimeType, codec, isDsdByMimeOrCompression(mimeType, compressionType))

/**
 * The ONE derivation of a library row's Format filter key, read by the facet count
 * (`FacetQueryHelper.computeCounts`) and both match sites (`FacetQueryHelper.applyFilterExcept`,
 * [com.voxmachinaaudio.player.data.MusicRepository.applyFilter]) through [Song.formatKey].
 * Null when [mimeType] is null. When the stored [codec] is ALAC, FLAC or WMA Lossless, or a codec
 * of the witnessed family ([WITNESSED_FAMILY_FORMAT_KEYS]; the key names the codec), the key names
 * that codec (`audio/alac`,
 * `audio/flac`, `audio/x-ms-wma-lossless`, or the family's key) whatever its container; every other codec, and a null codec, keys by
 * [com.voxmachinaaudio.player.data.normalizeMimeForFacet] (lowercase, DSD MIMEs folded to
 * `audio/dsd`). The codec is matched as [LosslessContainerOracle.classifyCodec] matches it:
 * lowercase, ASCII space/tab/newline/CR trimmed. Every key the codec table yields resolves through a named
 * `formatLabel` arm.
 */
internal fun formatKeyOf(mimeType: String?, codec: String?): String? {
    if (mimeType == null) return null
    val normalizedCodec = codec?.lowercase()?.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
    WITNESSED_FAMILY_FORMAT_KEYS[normalizedCodec]?.let { return it }
    return when (normalizedCodec) {
        "alac" -> "audio/alac"
        "flac" -> "audio/flac"
        "wmalossless" -> "audio/x-ms-wma-lossless"
        else -> com.voxmachinaaudio.player.data.normalizeMimeForFacet(mimeType)
    }
}

/**
 * The ONE projection of a [CodecClass] onto "lossless" for the library: LOSSLESS and
 * UNCOMPRESSED are; LOSSY and UNKNOWN are not. Read by the Lossless filter
 * ([com.voxmachinaaudio.player.data.classifyLossyLossless]) and the Sanctum count
 * ([SongDao.countLossless]), so the two cannot disagree.
 */
internal fun isLosslessClass(codecClass: CodecClass): Boolean = when (codecClass) {
    CodecClass.LOSSLESS, CodecClass.UNCOMPRESSED -> true
    CodecClass.LOSSY, CodecClass.UNKNOWN -> false
}

/**
 * The bit depth the three `toSong` mappers publish: the stored figure, or null when the row is
 * lossy for certain. Certain means a reader's codec classified it LOSSY ([codecClass], derived by
 * [codecClassOf]), or, with no stored codec, a MIME that is lossy on its own
 * ([LosslessContainerOracle.canRejectByMimeAlone]: MP3, AAC, Vorbis, Opus). A null-codec row of
 * an ambiguous container (`audio/mp4`, `audio/ogg`, `audio/x-ms-wma`) keeps its depth exactly as
 * at base. The stored figure itself stays on the row for the loudness stamps.
 */
internal fun mappedBitDepth(
    bitDepth: Int?,
    mimeType: String?,
    codec: String?,
    compressionType: String?,
    codecClass: CodecClass,
): Int? {
    val certainlyLossy = if (codec != null) {
        codecClass == CodecClass.LOSSY
    } else {
        LosslessContainerOracle.canRejectByMimeAlone(mimeType, isDsdByMimeOrCompression(mimeType, compressionType))
    }
    return bitDepth.takeUnless { certainlyLossy }
}

/**
 * Convert entity to domain model. Resolved art takes priority over album art.
 *
 * **Structural exclusion (load-bearing).**
 * The five tag-axis fields ([genre], [composer], [compilation], [bpm], [initialKey])
 * are deliberately NOT threaded onto [Song]. Reason: this prevents future edits
 * from accidentally surfacing them on UI / scrobble / external surfaces by autocomplete
 * on `song.genre` — the field is structurally absent from the domain class. These
 * fields are consumed only by the Rediscovery Augury surface via direct
 * [SongEntity] / [com.voxmachinaaudio.player.data.MediaAnnalist.TrackMetadata]
 * access at the consumer site (sibling-precedent: ReplayGain).
 *
 * `SongDomainExclusionTest` enforces this via `toString()`-parse on a `Song(...)`
 * instance asserting none of the five field names appear in the output.
 */
fun SongEntity.toSong(): Song {
    val codecClass = codecClassOf(mimeType, codec, compressionType)
    return Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = durationMs,
        uri = uri,
        albumArtUri = embeddedArtPath ?: albumArtUri,
        // DTO's folderPath field is sourced from canonicalLocation (identity
        // passthrough at this seam).
        folderPath = canonicalLocation,
        dateAdded = dateAdded,
        bitDepth = mappedBitDepth(bitDepth, mimeType, codec, compressionType, codecClass),
        sampleRate = sampleRate,
        embeddedArtPath = embeddedArtPath,
        mimeType = mimeType,
        // isDsd recognizes WavPack-DSD,
        // DST-compressed DFF, and uncompressed DSDIFF rows via
        // `isDsdByMimeOrCompression`, in addition to the legacy
        // DSD-MIME set. Two load-bearing derivation sites (this site for non-UI consumers;
        // the mirror in `SongListRow.toSong()` for the reactive UI publisher path). Any
        // future widening of the DSD-recognition predicate is a single-line
        // `DSD_COMPRESSION_TYPES` set extension; the derivation expression at both sites
        // should NOT be modified directly.
        isDsd = isDsdByMimeOrCompression(mimeType, compressionType),
        compressionType = compressionType,
        trackNumber = trackNumber,
        discNumber = discNumber,
        albumArtist = albumArtist,
        lastEnrichedDateModified = lastEnrichedDateModified,
        mbid = mbid,
        fileName = fileName,
        dateModified = dateModified,
        fileSize = fileSize,
        releaseYear = releaseYear,
        containerFormat = containerFormat,
        codecClass = codecClass,
        codec = codec,
    )
}

/**
 * Convert domain model to entity for initial cache insert (art unresolved).
 *
 * WARNING: [sourceType] is hardcoded to [SongEntity.SOURCE_MEDIASTORE]. This function
 * is only valid for MediaStore-origin songs. Do not use to round-trip a
 * [SongEntity.SOURCE_FILESYSTEM] song through the domain model — it will corrupt the
 * sourceType field to 0.
 *
 * **WARNING:** round-tripping a WavPack-DSD or any
 * niche-ingest [Song] through this function is OUT OF CONTRACT. `compressionType` IS
 * propagated by name to preserve the discriminator across the seam, but the
 * `treeAuthority`/`parentDocId` SAF coordinates are NOT carried by the domain [Song]
 * and would be wiped to null on round-trip. Niche-ingest rows must persist via
 * [com.voxmachinaaudio.player.data.MediaAnnalist.buildEntity] only.
 */
fun Song.toEntity() = SongEntity(
    id = id,
    title = title,
    artist = artist,
    album = album,
    albumId = albumId,
    durationMs = durationMs,
    uri = uri,
    albumArtUri = albumArtUri,
    embeddedArtPath = embeddedArtPath,
    artResolved = false,
    // DTO's folderPath is treated as a canonicalLocation
    // string at this seam. Round-tripping a SOURCE_FILESYSTEM Song is already
    // prohibited (see WARNING above); the SAF round-trip via this function is
    // similarly out of contract (treeAuthority/parentDocId are not carried by Song).
    canonicalLocation = folderPath,
    dateAdded = dateAdded,
    bitDepth = bitDepth,
    sampleRate = sampleRate,
    dateModified = dateModified,
    mimeType = mimeType,
    trackNumber = trackNumber,
    discNumber = discNumber,
    albumArtist = albumArtist,
    lastEnrichedDateModified = lastEnrichedDateModified,
    mbid = mbid,
    fileName = fileName,
    fileSize = fileSize,
    releaseYear = releaseYear,
    compressionType = compressionType,
    containerFormat = containerFormat,
)

/**
 * Convert the narrow [SongListRow] projection to the domain [Song].
 *
 * **Doctrinal twin of [SongEntity.toSong].** Line-for-line transcription of the
 * full-entity mapper for the columns this projection carries — same
 * `embeddedArtPath ?: albumArtUri` priority, same `canonicalLocation` passthrough
 * to `folderPath`, same isDsd derivation (DSD-MIME-set membership OR
 * [isDsdByMimeOrCompression] over `DSD_COMPRESSION_TYPES`). The five tag-axis fields
 * ([SongEntity.genre], [SongEntity.composer], [SongEntity.compilation],
 * [SongEntity.bpm], [SongEntity.initialKey]) are structurally absent from
 * [SongListRow] — they are not on [Song].
 *
 * **Asymmetry note:** [SongListRow] is the reactive
 * UI publisher path only; [SongEntity] retains other consumption paths
 * (Rediscovery via [SongDao.allSongsForRediscovery], `SongEntity`-direct
 * readers, ingest UPSERT mappers). Any future widening of the DSD-recognition
 * predicate MUST be applied at both [SongEntity.toSong] and this mirror site
 * — see KDoc on `isDsd` at the [SongEntity.toSong] site for the canonical twin.
 */
fun SongListRow.toSong(): Song {
    val codecClass = codecClassOf(mimeType, codec, compressionType)
    return Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = durationMs,
        uri = uri,
        albumArtUri = embeddedArtPath ?: albumArtUri,
        folderPath = canonicalLocation,
        dateAdded = dateAdded,
        bitDepth = mappedBitDepth(bitDepth, mimeType, codec, compressionType, codecClass),
        sampleRate = sampleRate,
        embeddedArtPath = embeddedArtPath,
        mimeType = mimeType,
        // isDsd recognizes WavPack-DSD,
        // DST-compressed DFF, and uncompressed DSDIFF rows via the `compressionType`
        // 4CC column (set in [DSD_COMPRESSION_TYPES]) in addition to the legacy DSD-MIME
        // set. Both narrow arms exist to rescue the narrow-MIME-edge cohort where a
        // SAF provider supplies a non-canonical MIME (not null, not octet-stream, not
        // in DSD_MIME_TYPES) that the MediaAnnalist fallback chain at MediaAnnalist.kt:911-915
        // honors as-is. The compressionType arm is the per-row classification rescue;
        // engine playback never trusts this flag (re-parses at session creation).
        isDsd = isDsdByMimeOrCompression(mimeType, compressionType),
        compressionType = compressionType,
        trackNumber = trackNumber,
        discNumber = discNumber,
        albumArtist = albumArtist,
        lastEnrichedDateModified = lastEnrichedDateModified,
        mbid = mbid,
        fileName = fileName,
        dateModified = dateModified,
        fileSize = fileSize,
        releaseYear = releaseYear,
        containerFormat = containerFormat,
        codecClass = codecClass,
        codec = codec,
    )
}

/**
 * Convert a [SongDao.RootKeyedRow] to the domain [Song].
 *
 * **Doctrinal twin of [SongEntity.toSong] and [SongListRow.toSong].** Line-for-line
 * transcription for the columns this projection carries. [RootKeyedRow] carries
 * `treeAuthority`/`parentDocId` for root-key dispatch but the domain [Song]
 * does NOT carry those fields (structural exclusion — [Song] is charter-bound to
 * omit SAF coordinates). The root-key dispatch happens in the ViewModel hide-filter
 * BEFORE this conversion; by the time toSong() is called, the row has already passed
 * the availability predicate.
 *
 * DSD recognition: same dual-arm as [SongListRow.toSong] — MIME set OR compressionType
 * 4CC. Any future widening MUST be applied at all three conversion sites.
 */
fun SongDao.RootKeyedRow.toSong(): Song {
    val codecClass = codecClassOf(mimeType, codec, compressionType)
    return Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = durationMs,
        uri = uri,
        albumArtUri = embeddedArtPath ?: albumArtUri,
        folderPath = canonicalLocation,
        dateAdded = dateAdded,
        bitDepth = mappedBitDepth(bitDepth, mimeType, codec, compressionType, codecClass),
        sampleRate = sampleRate,
        embeddedArtPath = embeddedArtPath,
        mimeType = mimeType,
        isDsd = isDsdByMimeOrCompression(mimeType, compressionType),
        compressionType = compressionType,
        trackNumber = trackNumber,
        discNumber = discNumber,
        albumArtist = albumArtist,
        lastEnrichedDateModified = lastEnrichedDateModified,
        mbid = mbid,
        fileName = fileName,
        dateModified = dateModified,
        fileSize = fileSize,
        releaseYear = releaseYear,
        containerFormat = containerFormat,
        codecClass = codecClass,
        codec = codec,
    )
}
