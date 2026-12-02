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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.classifyMime

/**
 * Audio track metadata from MediaStore. Pure Kotlin data class.
 *
 * Android-edge boundary: [MusicRepository] populates from ContentResolver.
 * UI and engine consume this model without Android dependencies (Charter §I.6).
 */
data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val uri: String,
    val albumArtUri: String?,
    val folderPath: String,
    val dateAdded: Long,
    /**
     * Source bit depth if available. Witnessed at ingest via
     * [com.voxmachinaaudio.player.data.SourceFidelityProbe], independent of MediaStore,
     * across all formats and API tiers. Null for
     * unopenable/corrupt files — never fabricated — and, on a library row, null when the file
     * is lossy for certain: a stored codec classifies LOSSY, or, with no stored codec, the MIME
     * alone is lossy (MP3, AAC, Vorbis, Opus). The `toSong` mappers drop the depth MediaStore or
     * a float decoder reports for such a file through
     * [com.voxmachinaaudio.player.data.db.mappedBitDepth];
     * a no-codec row of an ambiguous container keeps it. The stored `SongEntity.bitDepth`
     * itself is untouched.
     */
    val bitDepth: Int? = null,
    /**
     * Source sample rate if available. Witnessed at ingest via
     * [com.voxmachinaaudio.player.data.SourceFidelityProbe], independent of MediaStore,
     * across all formats and API tiers. Null only when
     * the probe could not determine a rate (unopenable/corrupt file).
     */
    val sampleRate: Int? = null,
    /** Per-track embedded art file path. Null if no embedded art or not yet scanned. */
    val embeddedArtPath: String? = null,
    /** MIME type from MediaStore (e.g., "audio/flac"). Used for decoder selection in integer drain-swap. */
    val mimeType: String? = null,
    /**
     * True if this is a DSD file (any DSF/DFF/WavPack-DSD source). Determined at scan time
     * from MIME (DSD_MIME_TYPES) OR from compressionType 4CC (DSD_COMPRESSION_TYPES, covering
     * WVDSD / DST / uncompressed DSDIFF). Engine dispatch independently re-witnesses the
     * format at session creation — see SongEntity.compressionType KDoc.
     */
    val isDsd: Boolean = false,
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
     * Mirror of [com.voxmachinaaudio.player.data.db.SongEntity.lastEnrichedDateModified].
     *
     * Carried through the entity-to-domain mapper for read-back coherence. No domain
     * consumer reads this field directly — it is an enrichment-gate column at the
     * persistence layer. Null for rows not yet visited by the tag-enrichment pass.
     * Added in schema 24.
     *
     * **Schema 25:** the enrichment pass
     * inherits this field's semantics; five Rediscovery-bound axes (genre / composer /
     * compilation / bpm / initialKey) ride the same `lastEnrichedDateModified` gate via
     * the widened [com.voxmachinaaudio.player.data.db.SongDao.tagEnrichmentCandidates]
     * predicate. The five fields are NOT threaded
     * onto this domain class (structural exclusion guarding UI / scrobble / external surfaces).
     */
    val lastEnrichedDateModified: Long? = null,
    /** MusicBrainz track ID. Not populated from MediaStore — reserved for future enrichment. */
    val mbid: String? = null,
    /**
     * Audio file name (e.g. `"01 - Track Title.flac"`). Derived from [MediaStore.Audio.Media.DATA]
     * at scan time. Used for FILENAME sort within the folder browser.
     * Empty string if unavailable (legacy cache rows predating this field).
     */
    val fileName: String = "",
    /**
     * MediaStore DATE_MODIFIED timestamp. 0L for filesystem-origin entries
     * where the value is unavailable (treated as oldest in `MostRecent`
     * Canonical Preference comparisons).
     */
    val dateModified: Long = 0L,
    /**
     * File size in bytes. Null when unavailable (legacy cache rows before
     * schema 11; filesystem-origin rows where File.length()
     * could not be read). NULL sorts to the bottom of `LargestFile`
     * Canonical Preference comparisons — never fabricated from another
     * field.
     */
    val fileSize: Long? = null,
    /**
     * Release year (4-digit integer, e.g. 1985). Sourced from [MediaStore.Audio.Media.YEAR]
     * for MediaStore-origin songs, or from embedded tags (TYER/TDRC/DATE/©day) for
     * filesystem-origin songs via [MediaAnnalist]. Null when unavailable.
     * Added in schema 13.
     */
    val releaseYear: Int? = null,
    /**
     * Compressed-DSD codec discriminator for DSD-bearing entries. Null for non-DSD
     * sources and for raw-DSD (DSF/DFF) sources. `"WVDSD"` for WavPack-DSD.
     *
     * Added in schema 20. Append-only at the tail.
     * Future compressed-DSD codecs extend the dispatch `when` in
     * `SessionCreationDispatcher.acquireDsdByteSource`, not the field schema here.
     */
    val compressionType: String? = null,
    /**
     * On-disk container envelope name (e.g. `"flac"`, `"ogg"`, `"mov,mp4,m4a"`, `"wv"`).
     * Sanitized at the [com.voxmachinaaudio.player.data.SourceFidelityProbe]
     * boundary — never the C++ `"unknown"` sentinel, never blank.
     *
     * Null when:
     *  - Row is DSD-class (probe short-circuits; DSD envelope rides
     *    `SourceMetadata.envelope` via session-time parser stamping).
     *  - Probe failed or returned the sentinel.
     *  - Row predates the field (no backfill).
     *
     * Consumed only by the UI render seam (Pipeline Peek + Advanced Diagnostics)
     * via [com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle.envelopeFromContainerFormat].
     *
     * Added in schema 21. Append-only at the tail.
     */
    val containerFormat: String? = null,
    /**
     * The track's codec class, derived once per library row by
     * [com.voxmachinaaudio.player.data.db.codecClassOf] in the three `toSong` mappers
     * (MIME, the stored codec our readers found, and the DSD union, through the
     * codec-priority rule). The Lossless/Lossy filter and its counts
     * ([classifyLossyLossless]) and the fidelity badge's null-depth branch
     * ([AlbumFidelityClassifier.classifyTrack]) read it. The mappers give [bitDepth] as null
     * only when the row is lossy for certain (see
     * [com.voxmachinaaudio.player.data.db.mappedBitDepth]), so a LOSSY class with no stored
     * codec on an ambiguous container (`audio/mp4`, `audio/ogg`, `audio/x-ms-wma`) keeps its depth.
     *
     * The default, for a [Song] built anywhere but a library mapper (network rows, tests),
     * is the MIME table's verdict — exactly what a row with no stored codec derives, so
     * those songs classify as they always have.
     *
     * Append-only at the tail.
     */
    val codecClass: CodecClass = classifyMime(mimeType, isDsd),
    /**
     * The codec our own readers stored for this library row ([com.voxmachinaaudio.player.data.db.SongEntity.codec],
     * FFmpeg's names), set by the three `toSong` mappers. Read by [formatKey] and by the
     * bit-perfect scan's MIME sieve (`BitPerfectScanner.scan`).
     *
     * The default, for a [Song] built anywhere but a library mapper (network rows, tests), is
     * null, so those songs key the Format filter by their MIME as they always have.
     *
     * Append-only at the tail.
     */
    val codec: String? = null,
) {
    /**
     * The Format filter key: [com.voxmachinaaudio.player.data.db.formatKeyOf] over
     * [mimeType] and [codec]. Computed on each read, never stored, so a `copy` that changes
     * the MIME or the codec changes the key with it. Not part of `equals`.
     */
    val formatKey: String?
        get() = com.voxmachinaaudio.player.data.db.formatKeyOf(mimeType, codec)
}

/**
 * Display/sort key for album-artist surfaces. Returns the file's `albumArtist` tag if present
 * and non-blank; falls back to `artist` otherwise.
 *
 * Idiom mirrors the ingest precedent at the extractor write sites: extractors persist raw
 * `albumArtist` strings without blank-stripping (see [`Mp3Extractor.kt:557`], [`CueSheetParser.kt:70/261`],
 * [`Mp4Extractor.kt:241`], [`WitnessOverlayMerger.kt:136/183`]). Some paths can therefore land
 * blank-not-null values in the DB. Pure `?: artist` would miss those rows and sort them under
 * empty-string before "A". `?.takeUnless { it.isBlank() } ?: artist` catches both null and blank.
 *
 * **Scope: display/sort surfaces only.** Do NOT use for refrain-key, dedup-fingerprint, or any
 * identity-comparison consumer — those want the raw `albumArtist` field (null-or-blank IS the
 * identity, not a fallback target). This helper exists to consolidate the display-layer fallback
 * pattern; pulling it into identity-tier surfaces would mask tag-state distinctions that those
 * surfaces need to preserve.
 */
internal fun Song.effectiveAlbumArtist(): String =
    albumArtist?.takeUnless { it.isBlank() } ?: artist

/**
 * THE single disc-number normalization derivation point for all disc-sort and disc-group
 * surfaces. Folds `null`, zero, and negative [Song.discNumber] to disc `1`.
 *
 * **Rationale.** `DISCNUMBER=0` is a real "unknown" Vorbis-comment tagger convention
 * (admitted by [com.voxmachinaaudio.player.data.VorbisCommentDecoder], which parses the
 * raw `DISCNUMBER` tag verbatim). A `0` therefore does NOT mean "disc zero" — it means the
 * tagger left the disc unknown, physically a single-disc pressing. Sorting or grouping such a
 * track under a phantom "DISC 0" that sits *before* disc 1 is visual disorder; it must land in
 * the disc-1 run alongside `null`/absent-disc tracks. Negatives are coerced identically as
 * defensive garbage-tag handling.
 *
 * **Single derivation point.** Every disc-sort / disc-group site
 * — `MusicRepository.tracksByAlbum`, `MusicRepository.sorted()` (ALBUM / TRACK_NUMBER arms),
 * `groupTracksByDisc` (AlbumDetailScreen), `albumLookup` (CantorObscuraPanel), `tracksForAlbum`
 * (NowPlayingScreen), and `folderTrackComparator` / ALBUM folder-sort (LibraryScreen) — routes
 * its disc key through THIS function; folding inline at individual sites produces cross-surface
 * disorder for `DISCNUMBER=0` tracks. Future disc-sort surfaces MUST call this helper — do not
 * re-inline the fold.
 */
internal fun normalizedDiscNumber(discNumber: Int?): Int = discNumber?.takeIf { it > 0 } ?: 1

/**
 * Aggregate exemplar preference: picks the album-art URI for a cohort of [tracks],
 * one shared function for every aggregator.
 *
 * [tracks]' bare `firstNotNullOfOrNull { it.albumArtUri }` (still the
 * exact fallback below) picks an ARBITRARY exemplar — for a cohort where the
 * enrichment-changed track has a fresh baked [Song.embeddedArtPath] but a sibling merely
 * resolved to a raw live-MediaStore [Song.albumArtUri], iteration order (not freshness)
 * decides which wins, and a sibling's stale URI could shadow the changed track's own fresh
 * cache.
 *
 * **Guardrails:**
 *  1. **Deterministic order + `songId` tiebreak** — `sortedBy { it.id }` before the
 *     scan, so a batch re-bake sharing same-second mtimes (or any future tie)
 *     always resolves to the SAME track, never flickering between recompositions.
 *  2. **No regression for correct-today albums** — this prefers a BAKED local
 *     cache over a raw MediaStore URI; it does not stat files or compare mtimes,
 *     so a compilation/multi-disc album's legitimate distinct per-track art is
 *     untouched unless one of those tracks specifically carries baked art.
 *  3. **No null-regression WITHIN a cohort** — when no track in [tracks] carries a
 *     non-null [Song.embeddedArtPath], this falls back to
 *     `firstNotNullOfOrNull { it.albumArtUri }` over the SAME [tracks] cohort — a
 *     cohort that has art via [Song.albumArtUri] alone never regresses to null.
 *  4. **No file I/O** — [Song.embeddedArtPath] is an already-loaded in-memory
 *     field (populated by every `toSong()`/`toEntity()` mapper); this function
 *     never calls `File.lastModified()` or touches the filesystem, keeping every
 *     aggregator that calls it pure, zero-I/O, safe-on-every-Flow-emission.
 *
 * **This is the per-COHORT exemplar primitive — callers decide the cohort shape.**
 * [tracks] here is whatever cohort the caller passes (it does not necessarily return
 * what the bare `firstNotNullOfOrNull { it.albumArtUri }` expression would, once
 * [MusicRepository.artists]/[MusicRepository.albumArtists] aggregate across MULTIPLE albums):
 *  - **Applied FLAT to a single-album cohort** — [MusicRepository.albums] (one
 *    `albumId` per group already) and
 *    [com.voxmachinaaudio.player.ui.components.artistLookup]/`CantorObscuraPanel`
 *    (`albumSongs`, already one album) pass the whole cohort straight through.
 *  - **Applied PER-ALBUM-GROUP by a multi-album aggregator** —
 *    [MusicRepository.artists]/[MusicRepository.albumArtists] group their own
 *    (possibly multi-album) track list by `albumId` FIRST, then call this
 *    function once per album group and take the first album (first-encounter
 *    order) that yields a non-null result — a grouped "first album with art
 *    wins" selection while still layering THIS function's
 *    own embedded-art preference within whichever album is chosen.
 *
 * **Single implementation.** Every call site
 * ([MusicRepository.albums]/[MusicRepository.artists]/
 * [MusicRepository.albumArtists], and [com.voxmachinaaudio.player.ui.components.artistLookup]
 * in CantorObscuraPanel / NowPlaying's discography panel) shares this ONE implementation,
 * each supplying its own cohort shape per the split above.
 */
internal fun exemplarAlbumArtUri(tracks: List<Song>): String? =
    tracks.sortedBy { it.id }.firstNotNullOfOrNull { it.embeddedArtPath }
        ?: tracks.firstNotNullOfOrNull { it.albumArtUri }
