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

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Coalesced Enrichment — G1 §5 item 1.
 *
 * Source-grep witness for I-CE-2 + I-CE-4 on `MediaAnnalist.buildEntity`'s
 * `SongEntity(...)` constructor. Locks that all five Wider Witness tag axes
 * (genre / composer / compilation / bpm / initialKey) are persisted inline
 * from the already-populated [TrackMetadata] AND `lastEnrichedDateModified`
 * is set to `scanItem.lastModified` so the Patient Witness sibling-pass
 * short-circuits these rows on the next sync.
 *
 * Behavioral verification of the field-passthrough mechanism would require an
 * Android Context (`buildEntity` opens a PFD via `ContentResolver`); the
 * load-bearing invariant is that the assignments exist and are wired to the
 * right `meta` / `scanItem` fields — source-grep is the architecturally honest
 * witness for that. Mirrors the T9 source-text assertion pattern from
 * `Mp3ExtractorTest`.
 */
class MediaAnnalistBuildEntityCoalescedEnrichmentSourceGrepTest {

    @Test
    fun buildEntity_persists_five_tag_axes_inline_per_I_CE_2() {
        val body = extractBuildEntitySongEntityBlock()

        assertTrue(
            "I-CE-2: buildEntity must persist `genre = meta.genre` inline",
            body.contains("genre = meta.genre"),
        )
        assertTrue(
            "I-CE-2: buildEntity must persist `composer = meta.composer` inline",
            body.contains("composer = meta.composer"),
        )
        assertTrue(
            "I-CE-2: buildEntity must persist `compilation = meta.compilation` inline",
            body.contains("compilation = meta.compilation"),
        )
        assertTrue(
            "I-CE-2: buildEntity must persist `bpm = meta.bpm` inline",
            body.contains("bpm = meta.bpm"),
        )
        assertTrue(
            "I-CE-2: buildEntity must persist `initialKey = meta.initialKey` inline",
            body.contains("initialKey = meta.initialKey"),
        )
    }

    @Test
    fun buildEntity_sets_lastEnrichedDateModified_per_I_CE_4() {
        val body = extractBuildEntitySongEntityBlock()
        assertTrue(
            "I-CE-4: buildEntity must stamp `lastEnrichedDateModified = scanItem.lastModified` " +
                "so the Patient Witness `tagEnrichmentCandidates` predicate short-circuits " +
                "these rows on the next sync, unless the read succeeded and the library asks " +
                "FFmpeg about the row (Rite of the Witnessed Family — G1).",
            Regex(
                "lastEnrichedDateModified = scanItem\\.lastModified\\s*" +
                    "\\.takeUnless \\{ !readFailed && wouldAskFfmpeg\\(scanItem\\.displayName, meta\\.codec\\) },",
            ).containsMatchIn(body),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers — mirror the readSourceFromDisk / brace-counter pattern used by
    // Mp3ExtractorPeekApeV2Test and Mp3ExtractorTest.
    // ─────────────────────────────────────────────────────────────────────────

    private fun readMediaAnnalistSource(): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/data/MediaAnnalist.kt",
            "src/main/java/com/voxmachinaaudio/player/data/MediaAnnalist.kt",
        )
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            for (rel in candidates) {
                val f = File(dir, rel)
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("MediaAnnalist.kt not found from CWD=$cwd")
    }

    /**
     * Locate the `return SongEntity(` block inside `buildEntity` and slice
     * from the opening `(` to the matching `)` via paren-counting.
     */
    private fun extractBuildEntitySongEntityBlock(): String {
        val source = readMediaAnnalistSource()
        val anchor = "return SongEntity("
        val anchorIdx = source.indexOf(anchor)
        check(anchorIdx >= 0) {
            "`return SongEntity(` anchor not found in MediaAnnalist.kt — buildEntity " +
                "construction site moved or was renamed."
        }
        val openIdx = anchorIdx + anchor.length - 1 // points at the `(`
        var depth = 0
        var idx = openIdx
        while (idx < source.length) {
            when (source[idx]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return source.substring(openIdx, idx + 1)
                }
            }
            idx++
        }
        throw IllegalStateException("Matching `)` not found for `return SongEntity(` in MediaAnnalist.kt")
    }
}
