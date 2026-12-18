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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G0 foundation cure, Architect P0:
 * relane the browse payload off DIDL.
 *
 * **Why source-structural (house idiom, precedent: [LibrarySourceContractTest],
 * [SingularSentinelWiringSourceGrepTest]):** the invariant under proof is an
 * ABSENCE — "this file's compiled type surface never names a DLNA wire type"
 * — which a behavioral JVM test cannot witness (a missing import compiles to
 * nothing observable at runtime). Reading the source and grepping for the
 * DIDL type family is the only test that is RED against a regression that
 * reintroduces a DIDL parameter or return type on these seams.
 *
 * **Boundary asserted:** [LibrarySource], [BrowsePageResult], and
 * [NetworkTrack] (the lane-neutral browse contract's three surfaces) must
 * never import `DIDLItem`/`DIDLResource`/`DIDLContainer`/`BrowseResult` —
 * those remain the internal vocabulary of `network.content` plus
 * [NetworkLibrarySource]'s DIDL adapter (the one file this test does NOT
 * constrain — it is deliberately still the DLNA translation site).
 */
class LaneNeutralBrowseModelSourceGrepTest {

    // Matches an import of any DLNA wire type from network.content.
    private val didlImport = Regex(
        """import\s+com\.voxmachinaaudio\.player\.network\.content\.(DIDLItem|DIDLResource|DIDLContainer|BrowseResult)\b""",
    )

    @Test
    fun `LibrarySource does not import any DIDL wire type`() {
        val src = readSource("LibrarySource.kt")
        assertFalse(
            "LibrarySource.kt is the lane-neutral browse contract — a future " +
                "Subsonic/Jellyfin/Plex implementer must not be forced to fabricate " +
                "DIDL values. It must not import any DLNA wire type.",
            didlImport.containsMatchIn(src),
        )
    }

    @Test
    fun `BrowsePageResult does not import any DIDL wire type`() {
        val src = readSource("BrowsePageResult.kt")
        assertFalse(
            "BrowsePageResult.kt carries NetworkTrack/NetworkContainer only — " +
                "no DLNA wire type may appear on this sealed contract.",
            didlImport.containsMatchIn(src),
        )
    }

    @Test
    fun `NetworkTrack does not import any DIDL wire type`() {
        val src = readSource("NetworkTrack.kt")
        assertFalse(
            "NetworkTrack.kt is the lane-neutral track model — DIDL-specific " +
                "evidence lives inside Advertised.Didl (network.library), not as a " +
                "raw DIDL wire-type field on NetworkTrack itself.",
            didlImport.containsMatchIn(src),
        )
    }

    @Test
    fun `NetworkTrack carries the flat lane-neutral field surface`() {
        val src = readSource("NetworkTrack.kt")
        // Extended with the order and path fields the Jellyfin lane now fills beside Subsonic.
        for (field in listOf("serverId", "id", "uri", "title", "artist", "album", "albumArtUri", "durationMs", "advertised", "trackNumber", "discNumber", "fileName")) {
            assertTrue(
                "NetworkTrack.kt must declare a lane-neutral `val $field` — the flat " +
                    "surface consumers (UI/engine) actually read.",
                Regex("""val\s+$field\s*:""").containsMatchIn(src),
            )
        }
    }

    // Added with the search-only capability: the contract states it as a lane question whose default is
    // false, so a lane that never overrides it (DLNA, Jellyfin, Plex) never shows the search-only line.
    @Test
    fun `LibrarySource declares the search-only tracks root as a capability that defaults to false`() {
        val src = readSource("LibrarySource.kt")
        assertTrue(
            "LibrarySource.kt must declare `fun tracksRootIsSearchOnly(): Boolean = false`",
            Regex("""fun\s+tracksRootIsSearchOnly\(\)\s*:\s*Boolean\s*=\s*false""").containsMatchIn(src),
        )
    }

    @Test
    fun `NetworkLibrarySource remains the sole DIDL adapter for this seam`() {
        // Positive control: the adapter file legitimately imports DIDL types — this
        // pin exists so a future refactor that deletes the adapter (moving DIDL
        // knowledge back onto NetworkTrack directly) is caught by the OTHER three
        // tests above going red, not by this file silently losing its adapter role.
        val src = readSource("NetworkLibrarySource.kt")
        assertTrue(
            "NetworkLibrarySource.kt must still import DIDLItem — it is the adapter " +
                "boundary where DLNA evidence becomes lane-neutral.",
            src.contains("import com.voxmachinaaudio.player.network.content.DIDLItem"),
        )
    }

    private fun readSource(fileName: String): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/network/library/$fileName"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
