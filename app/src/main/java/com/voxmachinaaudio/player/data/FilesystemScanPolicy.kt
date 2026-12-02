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

import com.voxmachinaaudio.player.common.foldForIdentity
import java.util.Locale

/**
 * Policy constants and pure functions for the filesystem scan phase.
 *
 * [NICHE_EXTENSIONS] is the canonical extension→MIME mapping for niche audio
 * formats Android's MIME registry doesn't recognise. Two roles:
 *   1. SAF walker admission OR-arm in [SafFilesystemScanner.discoverAllAudioPaths]
 *      (alongside [SafFilesystemScanner.STANDARD_AUDIO_EXTENSIONS]).
 *   2. MIME-type fallback in [MediaAnnalist] when SAF/MediaStore returns no MIME.
 *
 * New standard-format additions touch [SafFilesystemScanner.STANDARD_AUDIO_EXTENSIONS];
 * new niche additions touch this map. No lifecycle, no state. Pure functions only.
 */
object FilesystemScanPolicy {

    /**
     * Maximum SQLite bind parameters per IN (...) query.
     * SQLite's SQLITE_LIMIT_VARIABLE_NUMBER defaults to 999 on older Android SQLite builds.
     * All bulk-delete/query operations must chunk their inputs to this limit.
     *
     * Consumers include:
     * - [SongDao] bulk-delete/query operations (Room IPC).
     * - [LibrarySyncManager.queryMediaStoreSongs] MediaStore-IPC `_ID IN (...)` filtering
     */
    const val SQLITE_MAX_BIND_PARAMS = 999

    /**
     * Top-level directory names to skip during volume-surface walks (Pass 2).
     * These are either system-managed directories (READ_EXTERNAL_STORAGE does not
     * grant access under /Android/), media-type silos handled by MediaStore, or
     * SD card recovery artefacts with no user audio content.
     *
     * Comparison is case-insensitive at call sites. Names here use canonical casing.
     */
    val EXCLUDED_SCAN_DIR_NAMES: Set<String> = setOf(
        "Android",       // system app data — READ_EXTERNAL_STORAGE does not grant access
        "DCIM",          // camera captures
        "Pictures",      // images
        "Movies",        // video
        "Ringtones",     // system audio — indexed by MediaStore already
        "Notifications", // system audio
        "Alarms",        // system audio
        "LOST.DIR",      // SD card recovery directory
    )

    /**
     * Canonical extension → MIME mapping for niche audio formats: extensions Android's MIME
     * registry does not type as audio, and unambiguous extensions whose provider MIME is
     * unreliable.
     *
     * Keys are lowercase, without the leading dot. Standard formats (flac, mp3, aac, ogg,
     * wav) live in [SafFilesystemScanner.STANDARD_AUDIO_EXTENSIONS]; the SAF walker admits
     * both sets at [SafFilesystemScanner.discoverAllAudioPaths].
     *
     * Governing note: .opus is included here even though Android 10+ MediaStore indexes it,
     * because the deduplication check in [LibrarySyncManager.syncFilesystem] (by
     * canonicalLocation + fileName) prevents double-indexing when MediaStore has already
     * captured the file.
     *
     * The raw-stream entries ([RAW_STREAM_EXTENSIONS]: AC-3, E-AC-3, DTS; TrueHD and MLP; `mpc`):
     * `.ac3` is typed `audio/ac3` by Android; the other eight Dolby, DTS, TrueHD and MLP entries are typed
     * `application/octet-stream` and would be refused at the walker without an entry here. `.dtsma` and
     * `.dtshr` are eac3to's names for a DTS-HD Master Audio and High Resolution stream, admitted as
     * `.dtshd`. `audio/eac3`,
     * `audio/vnd.dts` and `audio/true-hd` are the registered names; `audio/x-mlp` is this table's own
     * key (MLP has none). `.mka` stays out (a multi-codec container).
     *
     * `.tta`, `.tak` and `.mpc` (TTA, TAK, Musepack): Android
     * types `.tta` and `.tak` as `application/octet-stream` and `.mpc` as `chemical/x-mopac-input`;
     * each is stored under its `x-` form (`audio/x-tta`, `audio/x-tak`, `audio/x-musepack`), the
     * convention for an unregistered type. `.mpc` alone is also a [RAW_STREAM_EXTENSIONS] key.
     */
    val NICHE_EXTENSIONS: Map<String, String> = mapOf(
        "dsf"   to "audio/dsf",
        "dff"   to "audio/dff",
        "ape"   to "audio/x-ape",
        "wv"    to "audio/x-wavpack",
        "aiff"  to "audio/aiff",
        "aif"   to "audio/aiff",
        "opus"  to "audio/opus",
        "ac3"   to "audio/ac3",
        "eac3"  to "audio/eac3",
        "ec3"   to "audio/eac3",
        "dts"   to "audio/vnd.dts",
        "dtshd" to "audio/vnd.dts",
        "dtsma" to "audio/vnd.dts",
        "dtshr" to "audio/vnd.dts",
        "thd"   to "audio/true-hd",
        "mlp"   to "audio/x-mlp",
        "tta"   to "audio/x-tta",
        "tak"   to "audio/x-tak",
        "mpc"   to "audio/x-musepack",
    )

    /**
     * The raw-stream extensions of [NICHE_EXTENSIONS]: a file with one of these extensions is
     * a bare codec stream, so the extension names its codec. On the folder walk
     * ([MediaAnnalist.buildEntity]) their [NICHE_EXTENSIONS] MIME outranks the provider's,
     * the precedence the MediaStore seed and the MediaStore cursor (`witnessedMimeType`)
     * already give every NICHE key. Every other NICHE key keeps the walk's existing order
     * (the provider's MIME unless it is a placeholder; `.dsf` by its own rule).
     *
     * Musepack (`.mpc`, a bare SV7 or SV8 stream) is among them: its provider MIME
     * (`chemical/x-mopac-input`) is no placeholder and so would otherwise be kept.
     */
    val RAW_STREAM_EXTENSIONS: Set<String> = setOf("ac3", "eac3", "ec3", "dts", "dtshd", "dtsma", "dtshr", "thd", "mlp", "mpc")

    /**
     * Whether [codec] is a codec of the witnessed family, by the names the library's codec
     * table stores ([com.voxmachinaaudio.player.common.WITNESSED_FAMILY_FORMAT_KEYS]: `dts`,
     * `dts_hd_ma`, `ac3`, `eac3`, `truehd`, `mlp`). The only FFmpeg codec names the
     * MP4 reader keeps for an entry it does not name ([com.voxmachinaaudio.player.audio.mp4.Mp4Extractor.codecName])
     * and the tag-only path keeps when a WAV or MP4 reader named none
     * ([MediaAnnalist.extractTagsOnly]); any other name yields null there.
     */
    fun isWitnessedFamilyCodec(codec: String?): Boolean =
        codec in com.voxmachinaaudio.player.common.WITNESSED_FAMILY_FORMAT_KEYS

    /**
     * Playlist-class MIMEs registered under the `audio/` namespace by legacy convention.
     */
    val PLAYLIST_MIME_TYPES: Set<String> = setOf(
        "audio/x-mpegurl",
        "audio/mpegurl",
        "audio/x-scpls",
        "audio/x-ms-wax",
        "audio/x-ms-wpl",
        // application/ variants — FORWARD-CONTRACT ONLY.
        // These do NOT pass the existing audio/ admission arm at
        // SafFilesystemScanner.kt:608; they are reachable only if a future
        // admission code path admits on raw MIME without the audio/ prefix
        // check. Listed here so the blacklist is the single canonical source
        // of "playlist MIMEs" for any such future path. They close no current
        // admission gap.
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "application/pls+xml",
    )

    /** Playlist-class extensions. Walker refuses on extension regardless of MIME. */
    val PLAYLIST_EXTENSIONS: Set<String> = setOf(
        "m3u", "m3u8", "pls", "wax", "wpl", "asx",
    )

    /**
     * Derive a stable negative synthetic ID from an absolute file path.
     *
     * Uses 64-bit FNV-1a hash, forced into the negative Long range.
     * MediaStore assigns positive IDs — the negative space never conflicts.
     *
     * Collision probability: ~3 × 10⁻¹⁰ across 100k distinct paths.
     * Collision handling: on the astronomically improbable event of an FNV-1a collision
     * between two distinct file paths, the second file is skipped with a warning log.
     * The first file's cache entry is preserved unmodified. The skipped file will not appear
     * in the library until the collision resolves (which cannot happen naturally).
     * Caller: [LibrarySyncManager.syncFilesystem] enforces this with a collision-detecting
     * map build rather than [associateBy].
     */
    fun syntheticId(absolutePath: String): Long {
        var h = -3750763034362895579L  // FNV-1a 64-bit offset basis
        for (c in absolutePath) {
            h = h xor c.code.toLong()
            h *= 1099511628211L         // FNV-1a 64-bit prime
        }
        return if (h < 0) h else h.inv()
    }

    /**
     * Derive a stable synthetic album ID from an (album, album-identity-artist) pair.
     *
     * Doctrine anchor: library.L2
     *
     * The second argument names the *album-identity artist* — the value that disambiguates
     * one album from another sharing the same title. By doctrine and by every tagging tool's
     * convention this is the album-level artist (`albumArtist`), not the per-track artist.
     * Live callers cascade `albumArtist?.takeUnless { it.isBlank() } ?: artist` before
     * passing the value here ([MediaAnnalist.kt:1016], [LibrarySyncManager.kt:5945]) so that:
     *   - single-artist albums where `albumArtist == artist` (or `albumArtist` is absent)
     *     hash exactly as the two-field key does (dominant cohort, backward-compatible),
     *   - compilations and CUE-enriched DSD with per-track PERFORMER variation but a shared
     *     album-level PERFORMER collapse onto one identity (the Cantor's albumId-equality
     *     grouping then renders the album as one).
     *
     * Uses 64-bit FNV-1a hash of the normalized key, forced into the negative Long
     * range. MediaStore assigns positive album IDs — the negative space never conflicts.
     * Inputs are folded via [foldForIdentity] (`trim()` + `lowercase(Locale.ROOT)` + NFD-strip
     * of combining diacritics) before hashing.
     * Locale-invariant, and ASCII-byte-identical to the plain `trim().lowercase(Locale.ROOT)`
     * fold, so non-diacritic albums keep their existing `albumId` (no gratuitous re-key). The
     * diacritic step collapses `"Tiësto"`/`"Tiesto"` album-identity-artists onto one `albumId`,
     * matching the artist-tab fold ([MusicRepository]'s `foldKey`). The discriminator segment
     * (below) is NOT diacritic-folded — it is an exact identifier (MBID/barcode/catalog), not a
     * name.
     *
     * The separator between album and identity-artist is U+001F (ASCII Unit Separator), a
     * control character that cannot appear in trimmed music-metadata strings from any codec
     * path (ID3v2 decoding strips all control bytes; MediaMetadataRetriever returns plain
     * Java strings). A printable space would be boundary-ambiguous: `("A", "B C")` and
     * `("A B", "C")` both normalise to `"a b c"`, colliding before FNV-1a runs.
     *
     * Degenerate case: both inputs are "<unknown>" (MediaAnnalist fallback) →
     * all genuinely-untagged niche files hash to the same ID and group together.
     * This is documented behavior, not a defect.
     */
    fun syntheticAlbumId(album: String, artist: String): Long {
        // U+001F (0x1F) Unit Separator -- renders invisibly between the two "" literals below.
        val key = album.foldForIdentity() + "" + artist.foldForIdentity()
        return fnv1aNegative(key)
    }

    /**
     * Derive a stable synthetic album ID from an (album, album-identity-artist, edition-
     * discriminator) triple -- the widening of
     * [syntheticAlbumId].
     *
     * **Byte-identity (CRITICAL -- the load-bearing contract of this overload):** when
     * [discriminator] is null or blank, the third U+001F segment is OMITTED ENTIRELY --
     * the computed key collapses to EXACTLY `album + U+001F + artist`, byte-identical to
     * the two-arg [syntheticAlbumId] overload's key. This is not an approximation; it is
     * the same [fnv1aNegative] call over the same key string. An untagged library (no
     * discriminator ever resolved) therefore produces the identical partition AND the
     * identical `albumId` hash as the two-arg overload -- no reshuffle, no Cantor re-split, no
     * Sanctum desync for the untagged cohort. See `FilesystemScanPolicyTest` for
     * the byte-identity regression guard.
     *
     * **When [discriminator] is present (non-null, non-blank):** the key becomes
     * `album + U+001F + artist + U+001F + discriminator.trim().lowercase()` -- U+001F
     * separates every PRESENT field, per `library.L2`. The caller
     * ([com.voxmachinaaudio.player.data.LibrarySyncManager]'s identity-recompute
     * sweep) is responsible for resolving [discriminator] via the PURE FIVE-TAG cascade
     * (albumMbid -> albumBarcode -> albumMedia -> albumVersion -> albumCatalogNumber ->
     * absent), per track by
     * `LibrarySyncManager.resolveTrackDiscriminator`; this function is a pure hash -- it does not itself implement the
     * cascade or the cohort-completeness gate (keying lives in `LibrarySyncManager`,
     * not here).
     */
    fun syntheticAlbumId(album: String, artist: String, discriminator: String?): Long {
        val normalizedDiscriminator = discriminator?.trim()?.takeUnless { it.isBlank() }
        // U+001F (0x1F) Unit Separator -- renders invisibly between the two "" literals below.
        val baseKey = album.foldForIdentity() + "" + artist.foldForIdentity()
        val key = if (normalizedDiscriminator == null) {
            baseKey
        } else {
            // U+001F (0x1F) Unit Separator -- renders invisibly between the two "" literals below.
            baseKey + "" + normalizedDiscriminator.lowercase(Locale.ROOT)
        }
        return fnv1aNegative(key)
    }

    /**
     * Shared FNV-1a 64-bit hash core for [syntheticAlbumId] (both overloads). Forces the
     * result into the negative Long range -- MediaStore assigns positive album IDs, so the
     * negative space never conflicts. Both overloads share this one hash implementation.
     */
    private fun fnv1aNegative(key: String): Long {
        var h = -3750763034362895579L  // FNV-1a 64-bit offset basis
        for (c in key) {
            h = h xor c.code.toLong()
            h *= 1099511628211L         // FNV-1a 64-bit prime
        }
        return if (h < 0) h else h.inv()
    }
}
