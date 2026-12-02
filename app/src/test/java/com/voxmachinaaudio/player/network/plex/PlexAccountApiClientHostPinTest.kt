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

package com.voxmachinaaudio.player.network.plex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — [PlexAccountApiClient]'s own two named host
 * literals. Mirrors [PlexClientIdentityHeadersSourceGrepTest]'s own idiom.
 *
 * **W-B11 cure — expectation MOVED, not weakened.** The prior version of
 * this test pinned "`PlexAccountApiClient` executable code never mentions
 * `clients.plex.tv`" — that claim was TRUE only while [createPin]/[pollPinOnce]
 * wrongly targeted [PlexAccountApiClient.PLEX_TV_AUTHORITY]; it was already
 * stale the moment GT-D4 introduced [PlexAccountApiClient.CLIENTS_PLEX_TV_AUTHORITY]
 * as a live-used executable literal for [PlexAccountApiClient.fetchAuthNonce]/
 * [PlexAccountApiClient.rotateToken]. The corrected pin below asserts the
 * ACTUAL, ground-truthed split: [createPin], [pollPinOnce],
 * [PlexAccountApiClient.fetchAuthNonce], and [PlexAccountApiClient.rotateToken]
 * all target `clients.plex.tv` (`MyPlexJWTLogin`'s `PINS`/`AUTH` constants,
 * cached reference `myplex.py` ~:2063-2064); only [PlexAccountApiClient.getResources]/
 * [PlexAccountApiClient.getUser] still target plain `plex.tv`.
 */
class PlexAccountApiClientHostPinTest {

    private fun readSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/network/plex/PlexAccountApiClient.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    @Test
    fun `PLEX_TV_AUTHORITY is exactly https--plex-tv`() {
        assertEquals("https://plex.tv", PlexAccountApiClient.PLEX_TV_AUTHORITY)
    }

    @Test
    fun `CLIENTS_PLEX_TV_AUTHORITY is exactly https--clients-plex-tv (W-B11 cure)`() {
        assertEquals("https://clients.plex.tv", PlexAccountApiClient.CLIENTS_PLEX_TV_AUTHORITY)
    }

    private fun stripComments(src: String): String =
        src.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//[^\n]*"""), "")

    /**
     * Isolates one method body by name (naive brace-matching from the
     * `fun ... {` opening brace to its matching close) — enough to pin which
     * of the two named host constants each call-building method actually
     * prefixes, without needing a real Kotlin parser.
     */
    private fun methodBody(src: String, signaturePrefix: String): String {
        val start = src.indexOf(signaturePrefix)
        assertTrue("method not found: $signaturePrefix", start >= 0)
        val braceOpen = src.indexOf('{', start)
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
        throw IllegalStateException("unbalanced braces for $signaturePrefix")
    }

    @Test
    fun `createPin and pollPinOnce target CLIENTS_PLEX_TV_AUTHORITY (W-B11 cure)`() {
        val src = stripComments(readSource())
        assertTrue(methodBody(src, "suspend fun createPin").contains("CLIENTS_PLEX_TV_AUTHORITY"))
        assertTrue(methodBody(src, "suspend fun pollPinOnce").contains("CLIENTS_PLEX_TV_AUTHORITY"))
    }

    @Test
    fun `fetchAuthNonce and rotateToken still target CLIENTS_PLEX_TV_AUTHORITY (unchanged since GT-D4)`() {
        val src = stripComments(readSource())
        assertTrue(methodBody(src, "suspend fun fetchAuthNonce").contains("CLIENTS_PLEX_TV_AUTHORITY"))
        assertTrue(methodBody(src, "suspend fun rotateToken").contains("CLIENTS_PLEX_TV_AUTHORITY"))
    }

    @Test
    fun `getResources and getUser still target plain plex-tv, never clients-plex-tv`() {
        val src = stripComments(readSource())
        assertTrue(!methodBody(src, "suspend fun getResources").contains("CLIENTS_PLEX_TV_AUTHORITY"))
        assertTrue(!methodBody(src, "private suspend fun fetchResourcesOnce").contains("CLIENTS_PLEX_TV_AUTHORITY"))
        assertTrue(!methodBody(src, "suspend fun getUser").contains("CLIENTS_PLEX_TV_AUTHORITY"))
    }
}
