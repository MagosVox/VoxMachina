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

package com.voxmachinaaudio.player.network.jellyfin

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Mirrored Hand, Gate 3 ("HONEST SORT")
 * C-Q4 drift guard. Mirrors
 * [com.voxmachinaaudio.player.ui.nav.TapToNowPlayingParitySourceGrepTest]'s
 * own source-grep idiom.
 *
 * [JellyfinApiClient.getTracksByAlbum] carries a `SortBy=ParentIndexNumber,
 * IndexNumber` + `SortOrder=Ascending` pin (Gate B cure, predating this
 * rite) that reconstructs an album's authored disc/track sequence — Jellyfin's
 * own `/Items` default sort is alphabetical by title, which would otherwise
 * scramble multi-disc or normally-numbered albums. Gate 3's ratified rulings
 * (C-Q1/C-Q4) build the sort control to NEVER reach this method at all
 * ([JellyfinLibrarySource.sortCapabilities] returns [emptySet] for every
 * `ALBUM_PREFIX`-shaped containerId, so the UI never offers a sort choice
 * there) — this pin is the belt-and-braces guarantee that a future edit
 * cannot ALSO thread a `BrowseSort` parameter into this specific method and
 * silently override its own authored-order pin.
 */
class JellyfinGetTracksByAlbumSortPinSourceGrepTest {

    /**
     * TA1 (what tested): Extracts the brace-balanced body of the
     *   `getTracksByAlbum` function declaration from `JellyfinApiClient.kt`'s
     *   literal source text and asserts it still contains the literal
     *   `"SortBy" to "ParentIndexNumber,IndexNumber"` and
     *   `"SortOrder" to "Ascending"` query-param entries.
     * TA2 (user-observable): a multi-disc or normally-numbered Jellyfin
     *   album always plays back in its authored disc-then-track order, never
     *   alphabetical-by-title order — the audio itself is unaffected either
     *   way, but the SEQUENCE the listener hears would silently scramble if
     *   this pin ever regressed.
     * TA3 (semantics): Preserves the C-Q4 ratified ruling — album-track
     *   containers keep AUTHORED ORDER with no sort control reaching this
     *   method — as a build-time guard independent of
     *   [JellyfinLibrarySource.sortCapabilities]'s own UI-gating half of the
     *   same contract.
     */
    @Test
    fun `getTracksByAlbum still sends the ParentIndexNumber,IndexNumber authored-order pin`() {
        val src = readJellyfinApiClientSource()
        val window = functionBodyWindow(src, "suspend fun getTracksByAlbum(")
        assertTrue(
            "JellyfinApiClient.kt's getTracksByAlbum must still send SortBy=ParentIndexNumber,IndexNumber -- " +
                "this is the C-Q4 authored-order pin the Rite of the Mirrored Hand Gate 3 sort control is " +
                "built to never reach (sortCapabilities returns emptySet for ALBUM_PREFIX containers).",
            window.contains("\"SortBy\" to \"ParentIndexNumber,IndexNumber\""),
        )
        assertTrue(
            "JellyfinApiClient.kt's getTracksByAlbum must still send SortOrder=Ascending alongside the pin above.",
            window.contains("\"SortOrder\" to \"Ascending\""),
        )
    }

    /**
     * Extracts the brace-balanced body of the function whose declaration
     * begins with the literal [functionSignaturePrefix] (e.g.
     * `"suspend fun getTracksByAlbum("`), starting from the FIRST `{` after
     * the prefix (the function's own opening brace, past its parameter list
     * and return-type declaration).
     */
    private fun functionBodyWindow(src: String, functionSignaturePrefix: String): String {
        val sigIdx = src.indexOf(functionSignaturePrefix)
        require(sigIdx >= 0) { "function signature '$functionSignaturePrefix' not found in source" }
        val braceOpen = src.indexOf('{', sigIdx)
        require(braceOpen >= 0) { "no opening brace found after signature '$functionSignaturePrefix'" }
        var depth = 0
        var i = braceOpen
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(braceOpen, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced braces scanning function body for '$functionSignaturePrefix'")
    }

    private fun readJellyfinApiClientSource(): String {
        val file = findJellyfinApiClientFile()
            ?: throw IllegalStateException("JellyfinApiClient.kt not found under app/src/main/java")
        return file.readText()
    }

    private fun findJellyfinApiClientFile(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/network/jellyfin/JellyfinApiClient.kt"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/network/jellyfin/JellyfinApiClient.kt"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
