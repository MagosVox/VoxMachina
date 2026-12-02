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

/**
 * Structural source-text proof for I7 (dual-path unification) at the MediaStore ingest
 * seam — [LibrarySyncManager.queryMediaStoreSongs]'s cursor-to-[com.voxmachinaaudio.player.data.db.SongEntity]
 * construction.
 *
 * **Why structural, not a real-cursor invocation test:** per the Regent Option-1 ruling
 * documented in [LibrarySyncManagerDsdBitDepthTest] (2026-05-10) and demonstrated by
 * [LibrarySyncManagerForgivingQueryTest], a pure-JVM `Cursor` stub cannot drive
 * `queryMediaStoreSongs` end-to-end: `MediaStore.Audio.Media.EXTERNAL_CONTENT_URI` is a
 * static Android stub returning `null` under plain JUnit, and
 * `ContentUris.withAppendedId(null, id).toString()` NPEs before any `albumId` assertion
 * could run. The established house pattern for this exact constraint is a structural
 * source-text assertion on the production body (see [LibrarySyncManagerDsdBitDepthTest]
 * KDoc for the precedent; also [com.voxmachinaaudio.player.data.MediaAnnalistExtractTagsOnlyTest]
 * for the sibling pattern on a different Context-bearing seam).
 *
 * **What this locks:**
 *  1. `SongEntity.albumId` is assigned from a LOCAL VARIABLE computed via
 *     `FilesystemScanPolicy.syntheticAlbumId(...)` — NOT from the raw cursor
 *     `MediaStore.Audio.Media.ALBUM_ID` value.
 *  2. The raw OS `ALBUM_ID` cursor read is threaded ONLY into `albumArtUri` (which MUST
 *     keep using it — Android's MediaProvider content:// art URI scheme is keyed on the
 *     OS's own album id, decoupled from our identity column) — never into
 *     `SongEntity.albumId`.
 *
 * A Fabricator who reverts I7 by re-wiring `SongEntity.albumId = <raw OS id local var>`
 * would silently regress dual-path unification; this test turns red at that regression
 * even though no JVM-reachable execution path can exercise the real cursor loop.
 *
 * Rite of the Sundered Pressing — Gate 2.
 */
class LibrarySyncManagerSyntheticAlbumIdSourceTest {

    private val source: String by lazy {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt",
            "../app/src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt",
        )
        val file = candidates.map { java.io.File(it) }.firstOrNull { it.isFile }
            ?: error("Could not locate LibrarySyncManager.kt at any of: " + candidates.joinToString(", "))
        file.readText()
    }

    /**
     * Extract the body of `queryMediaStoreSongs` for substring assertions. Bounded by the
     * function header and the closing brace (depth-tracked, mirrors
     * [MediaAnnalistExtractTagsOnlyTest]'s `extractTagsOnlyBody` extraction helper).
     */
    private val queryMediaStoreSongsBody: String by lazy {
        val start = source.indexOf("internal open suspend fun queryMediaStoreSongs(")
        require(start >= 0) { "queryMediaStoreSongs declaration not found in LibrarySyncManager.kt" }
        var i = source.indexOf('{', start)
        require(i >= 0) { "queryMediaStoreSongs opening brace not found" }
        var depth = 1
        i++
        while (i < source.length && depth > 0) {
            when (source[i]) {
                '{' -> depth++
                '}' -> depth--
            }
            i++
        }
        require(depth == 0) { "queryMediaStoreSongs closing brace not found" }
        source.substring(start, i)
    }

    @Test
    fun `SongEntity albumId is assigned from the synthetic local var, not the raw OS cursor value`() {
        val body = queryMediaStoreSongsBody
        assertTrue(
            "queryMediaStoreSongs must compute a synthetic albumId via " +
                "FilesystemScanPolicy.syntheticAlbumId — I7 dual-path unification",
            body.contains("FilesystemScanPolicy.syntheticAlbumId("),
        )
        assertTrue(
            "SongEntity(...) construction must assign albumId from the synthetic local var",
            body.contains("albumId = syntheticAlbumIdValue"),
        )
        assertTrue(
            "SongEntity(...) construction must NOT assign albumId from a raw-OS-id-named " +
                "local var — the raw OS id may ONLY feed albumArtUri",
            !body.contains("albumId = albumId,") && !body.contains("albumId = it.getLong(albumIdCol)"),
        )
    }

    @Test
    fun `albumArtUri keeps using the raw OS ALBUM_ID — frozen and decoupled, per campaign mandate`() {
        val body = queryMediaStoreSongsBody
        assertTrue(
            "albumArtUri must be derived from the raw OS album id local var " +
                "(osAlbumIdForArtUriOnly) — Android's MediaProvider art URI scheme is keyed " +
                "on the OS's own id; changing this would break album-art resolution",
            body.contains("albumArtUri = ContentUris.withAppendedId(ALBUM_ART_URI, osAlbumIdForArtUriOnly)"),
        )
        assertTrue(
            "the raw OS ALBUM_ID cursor read must still exist somewhere in the function body " +
                "(feeding albumArtUri only) — I7 does not mean deleting the OS id read entirely",
            body.contains("it.getLong(albumIdCol)"),
        )
    }

    @Test
    fun `synthetic albumId cascades albumArtist before per-track artist, mirroring the SAF path`() {
        // Same cascade discipline as MediaAnnalist.buildEntity and the 0L-backfill sweep:
        // albumArtist (when present and non-blank) wins; falls back to per-track artist.
        val body = queryMediaStoreSongsBody
        val idx = body.indexOf("val syntheticAlbumIdValue = FilesystemScanPolicy.syntheticAlbumId(")
        require(idx >= 0) { "syntheticAlbumIdValue assignment not found" }
        val window = body.substring(idx, (idx + 300).coerceAtMost(body.length))
        assertTrue(
            "the synthetic albumId computation must cascade albumArtist ?: resolvedArtist, " +
                "matching the SAF-path / 0L-backfill discipline",
            window.contains("albumArtist?.takeUnless { it.isBlank() } ?: resolvedArtist"),
        )
    }
}
