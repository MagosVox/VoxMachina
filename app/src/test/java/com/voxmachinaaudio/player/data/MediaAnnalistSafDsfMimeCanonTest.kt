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

import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P2-4 witness — SAF `.dsf` MIME canonicalization in [MediaAnnalist.buildEntity].
 *
 * ## Problem
 * When a SAF provider labels a `.dsf` file with a non-DSD OEM MIME (e.g. the OEM passes
 * through `audio/octet-stream`, or `audio/x-wav`, or any value that is NOT in
 * [SongEntity.DSD_MIME_TYPES]), the `isDsd` derivation in `toSong()` produces `false`
 * while playback correctly routes DSD — the library chip and playback disagree.
 *
 * ## Fix
 * After computing the raw MIME from the SAF provider / NICHE_EXTENSIONS fallback,
 * `buildEntity` overrides to the canonical DSD MIME (`"audio/dsf"`) whenever:
 *  - the file extension is `"dsf"` (case-insensitive), AND
 *  - the current MIME is not already in [SongEntity.DSD_MIME_TYPES].
 *
 * `.dff` is explicitly excluded — DFF rows carry a CMPR-derived `compressionType` set by
 * `DffContainerParser`, and `.dff` files already land in `DSD_MIME_TYPES` via the
 * NICHE_EXTENSIONS fallback or the True-Sigil filter.
 *
 * ## Testing approach
 * `buildEntity` requires Android `ContentResolver` / `ParcelFileDescriptor` and cannot
 * run pure-JVM end-to-end. The override logic is a standalone predicate; this test mirrors
 * it as a pure-Kotlin function and validates the decision table against
 * [SongEntity.DSD_MIME_TYPES] and [FilesystemScanPolicy.NICHE_EXTENSIONS].
 *
 * A source-grep witness verifies the override block is present in `MediaAnnalist.kt`.
 *
 * ## TA1
 * `.dsf` file with non-DSD OEM MIME → override to `"audio/dsf"`.
 *
 * ## TA2
 * `.dsf` file with already-canonical DSD MIME → unchanged (idempotent).
 *
 * ## TA3
 * `.dff` file with non-DSD MIME → NOT overridden (DFF excluded from this path).
 *
 * ## TA4
 * Non-DSF extension with non-DSD MIME → NOT overridden (only `.dsf` is targeted).
 *
 * ## TA5
 * Source-grep: the override block is present in `MediaAnnalist.kt` and scoped to `dsf` only.
 */
class MediaAnnalistSafDsfMimeCanonTest {

    // ── Mirror of the P2-4 override logic in buildEntity ──────────────────────

    /**
     * Pure-Kotlin mirror of the MIME canonicalization decision added by P2-4.
     * Must stay semantically identical to the production code in [MediaAnnalist.buildEntity].
     *
     * Production code:
     * ```kotlin
     * val mimeType = if (ext == "dsf" &&
     *     mimeTypeRaw.lowercase() !in SongEntity.DSD_MIME_TYPES) {
     *     FilesystemScanPolicy.NICHE_EXTENSIONS["dsf"] ?: mimeTypeRaw
     * } else {
     *     mimeTypeRaw
     * }
     * ```
     */
    private fun canonicalizeDsfMime(ext: String, mimeTypeRaw: String): String =
        if (ext == "dsf" && mimeTypeRaw.lowercase() !in SongEntity.DSD_MIME_TYPES) {
            FilesystemScanPolicy.NICHE_EXTENSIONS["dsf"] ?: mimeTypeRaw
        } else {
            mimeTypeRaw
        }

    // ── TA1: non-DSD OEM MIME on .dsf → override ──────────────────────────────

    @Test
    fun `TA1a dsf with audio slash octet-stream overrides to audio slash dsf`() {
        assertEquals(
            "P2-4: .dsf with generic audio/octet-stream must canonicalize to audio/dsf",
            "audio/dsf",
            canonicalizeDsfMime("dsf", "audio/octet-stream"),
        )
    }

    @Test
    fun `TA1b dsf with audio slash x-wav overrides to audio slash dsf`() {
        assertEquals(
            "P2-4: .dsf with OEM audio/x-wav must canonicalize to audio/dsf",
            "audio/dsf",
            canonicalizeDsfMime("dsf", "audio/x-wav"),
        )
    }

    @Test
    fun `TA1c dsf with audio slash star star fallback overrides to audio slash dsf`() {
        // 'audio/*' is the final fallback in buildEntity when NICHE_EXTENSIONS has no entry.
        // DSF is in NICHE_EXTENSIONS so this only occurs if NICHE_EXTENSIONS["dsf"] is null
        // (which should never happen in production — belt-and-suspenders path).
        assertEquals(
            "P2-4: .dsf with 'audio/*' fallback MIME must canonicalize to audio/dsf",
            "audio/dsf",
            canonicalizeDsfMime("dsf", "audio/*"),
        )
    }

    // ── TA2: already-canonical DSD MIME on .dsf → no change ───────────────────

    @Test
    fun `TA2a dsf with audio slash dsf is idempotent`() {
        assertEquals(
            "P2-4: .dsf already labelled audio/dsf must pass through unchanged",
            "audio/dsf",
            canonicalizeDsfMime("dsf", "audio/dsf"),
        )
    }

    @Test
    fun `TA2b dsf with audio slash x-dsf is idempotent`() {
        assertEquals(
            "P2-4: .dsf labelled audio/x-dsf (already DSD) must pass through unchanged",
            "audio/x-dsf",
            canonicalizeDsfMime("dsf", "audio/x-dsf"),
        )
    }

    @Test
    fun `TA2c dsf with application slash dsf is idempotent`() {
        assertEquals(
            "P2-4: .dsf labelled application/dsf (DSD_MIME_TYPES member) must pass through unchanged",
            "application/dsf",
            canonicalizeDsfMime("dsf", "application/dsf"),
        )
    }

    @Test
    fun `TA2d dsf with uppercase Audio slash DSF passes through unchanged`() {
        // 'Audio/DSF'.lowercase() = 'audio/dsf' which IS in DSD_MIME_TYPES → the predicate
        // condition fires as false (already a recognizable DSD MIME after lowercasing) →
        // the override does NOT apply → raw value passes through.
        //
        // This is correct behaviour for P2-4: isDsd derivation in toSong() already uses
        // mimeType?.lowercase() in DSD_MIME_TYPES, so 'Audio/DSF' produces isDsd=true.
        // Mixed-case SQL COUNT undercounts are addressed by P2-5 (LOWER(mimeType) in SQL).
        assertEquals(
            "P2-4: .dsf with 'Audio/DSF' (recognizable DSD MIME when lowercased) passes through " +
                "unchanged — the predicate checks lowercase membership, so it is not overridden",
            "Audio/DSF",
            canonicalizeDsfMime("dsf", "Audio/DSF"),
        )
    }

    // ── TA3: .dff excluded from the override ──────────────────────────────────

    @Test
    fun `TA3 dff with non-DSD MIME is NOT overridden`() {
        assertEquals(
            "P2-4: .dff must NOT be touched by the .dsf canonicalization — DFF uses CMPR path",
            "audio/x-wav",
            canonicalizeDsfMime("dff", "audio/x-wav"),
        )
    }

    // ── TA4: non-DSF extension not overridden ─────────────────────────────────

    @Test
    fun `TA4 wv with non-DSD MIME is NOT overridden by dsf canon`() {
        assertEquals(
            "P2-4: .wv must not be affected by the .dsf canonicalization path",
            "audio/x-wavpack",
            canonicalizeDsfMime("wv", "audio/x-wavpack"),
        )
    }

    @Test
    fun `TA4b flac with non-DSD MIME is NOT overridden`() {
        assertEquals(
            "P2-4: .flac is not touched by the dsf canon gate",
            "audio/flac",
            canonicalizeDsfMime("flac", "audio/flac"),
        )
    }

    // ── TA5: source-grep — block present, scoped to dsf only ──────────────────

    @Test
    fun `TA5 source contains dsf MIME override block`() {
        val source = loadMediaAnnalistSource()
        assertTrue(
            "P2-4: MediaAnnalist.kt must contain the .dsf MIME override guard " +
                "'ext == \"dsf\"' as the canonicalization gate.",
            source.contains("ext == \"dsf\""),
        )
        assertTrue(
            "P2-4: the override must gate on DSD_MIME_TYPES membership check.",
            source.contains("mimeTypeRaw.lowercase() !in SongEntity.DSD_MIME_TYPES"),
        )
    }

    private fun loadMediaAnnalistSource(): String {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/data/MediaAnnalist.kt"
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, rel), File(dir, rel.removePrefix("app/")))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("MediaAnnalist.kt not found from CWD=$cwd")
    }
}
