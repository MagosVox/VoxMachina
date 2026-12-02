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

package com.voxmachinaaudio.player.ui.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Mirrored Hand, Gate 1 cure wave
 * (Veritas Logis P0: no path-level proof artifact exercises the local
 * `onSongTap` / network `onNetworkTrackTap` → Now Playing wiring). Compose
 * wiring in `MainActivity.kt` is untestable in `src/test` — project doctrine
 * holds no Robolectric Compose harness exists, so the JVM gate-close suite
 * cannot drive the composable tree to prove tap→navigate. Per house
 * precedent ([com.voxmachinaaudio.player.network.stream.ServerDeclaredTranscodeThreadingSourceGrepTest],
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicDownloadWitnessSourceGrepTest]),
 * the discharge is a source-grep pin: it reads `MainActivity.kt`'s literal
 * text and asserts, brace-balanced, that every `onSongTap` (local) lambda AND
 * the `onNetworkTrackTap` (network) lambda invoke `onShowNowPlaying()` in
 * their own body — the exact parity Gate 1 established (Regent 2026-09-06:
 * network tap now advances to Now Playing to match the local canon).
 *
 * This is a REGRESSION pin, not a fresh-invariant discovery: it exists so
 * that Gate 2's contemplated shared-row refactor (or any future edit) cannot
 * silently drop the network navigation call while leaving the local one
 * intact (or vice versa) without failing the build.
 *
 * SCOPE (Veritas Logis P1 cure, 2026-09-06): the presence check runs against
 * the lambda window with `//` line-comments stripped first, so a bare
 * deletion of `onShowNowPlaying()` AND a `// onShowNowPlaying()` comment-out
 * are both caught. It does NOT catch a block-commented (`/* ... */`) call, nor
 * a call moved behind a dead branch (e.g. `if (false) { onShowNowPlaying() }`)
 * — those remain a named residual, textually present but never executed,
 * whose runtime truth is covered only by the owed Gate 1 device-proof, not by
 * this source-grep pin.
 */
class TapToNowPlayingParitySourceGrepTest {

    /**
     * TA1 (what tested): Extracts the brace-balanced lambda body of every
     *   `onSongTap = { ... }` call-site assignment in `MainActivity.kt`
     *   (the local-library and local-playlist tap handlers), strips `//`
     *   line-comments from each window, and asserts EACH stripped window
     *   contains an `onShowNowPlaying()` invocation — so a bare deletion or a
     *   `//`-commented-out drop of the call both fail the pin. Block-commented
     *   or dead-branched calls are out of scope (see class doc SCOPE note).
     *
     * TA2 (user-observable): Tapping a song in the local library or a local
     *   playlist starts playback AND advances the listener to the Now
     *   Playing screen — this is the "local canon" behavior Gate 1 names as
     *   the standard the network path was brought into parity with; if a
     *   future edit strips the navigation call from either local site, a
     *   listener would see playback start silently with no Now Playing
     *   transition, a regression this pin catches at build time.
     *
     * TA3 (semantics): Preserves the Rite of the Mirrored Hand Gate 1 parity
     *   ruling (Regent 2026-09-06) — "network tap now advances to Now
     *   Playing to match the local canon (play, then navigate)" — on the
     *   LOCAL side of that parity, which this pin treats as the fixed
     *   reference the network side (below) is held to.
     */
    @Test
    fun `every local onSongTap handler invokes onShowNowPlaying`() {
        val src = readMainActivitySource()
        val windows = lambdaAssignmentWindows(src, "onSongTap = {")
        assertTrue(
            "expected at least one `onSongTap = { ... }` call site in MainActivity.kt -- " +
                "if this is zero, the local tap-handler wiring itself has moved or been renamed " +
                "and this pin's own anchor needs updating, not silently deleting",
            windows.isNotEmpty(),
        )
        windows.forEachIndexed { i, window ->
            assertTrue(
                "MainActivity.kt's onSongTap call site #${i + 1} must invoke onShowNowPlaying() -- " +
                    "this is the LOCAL half of the Rite of the Mirrored Hand Gate 1 tap-to-navigate " +
                    "parity (local play-then-navigate is the canon the network path was brought into " +
                    "line with). If this fails, a local tap regressed to starting playback without " +
                    "advancing to Now Playing (including a `//`-commented-out drop of the call).",
                stripLineComments(window).contains("onShowNowPlaying()"),
            )
        }
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced lambda body of the
     *   `onNetworkTrackTap = { ... }` call-site assignment in
     *   `MainActivity.kt`, strips `//` line-comments from the window, and
     *   asserts the stripped text contains an `onShowNowPlaying()`
     *   invocation, mirroring the local-side assertion above. A bare deletion
     *   OR a `//`-commented-out drop of the call both fail this assertion;
     *   block-commented or dead-branched calls are out of scope (class doc
     *   SCOPE note).
     *
     * TA2 (user-observable): Tapping a track in a network browse (Subsonic /
     *   DLNA / Jellyfin / Plex content directory) starts playback AND
     *   advances the listener to the Now Playing screen, identically to a
     *   local library tap — this is the exact behavior Gate 1 introduced
     *   (previously the network path started playback but left the listener
     *   on the browse screen). If a future edit — especially Gate 2's
     *   contemplated shared-row refactor — silently drops this call, or
     *   comments it out, while leaving the local side intact, this pin fails
     *   the build before a listener discovers the asymmetry.
     *
     * TA3 (semantics): Preserves the Rite of the Mirrored Hand Gate 1 ruling
     *   (Regent 2026-09-06, `memory/proposed/campaign_rite_of_the_mirrored_hand.md`)
     *   that network tap-to-playback must match the local canon's
     *   play-then-navigate sequencing; this is the NETWORK half of the
     *   parity the sibling test above pins on the local side.
     */
    @Test
    fun `the network onNetworkTrackTap handler invokes onShowNowPlaying, matching the local onSongTap parity`() {
        val src = readMainActivitySource()
        val windows = lambdaAssignmentWindows(src, "onNetworkTrackTap = {")
        assertEquals(
            "expected exactly one `onNetworkTrackTap = { ... }` call site in MainActivity.kt -- " +
                "if this count changed, the network tap-handler wiring itself moved and this pin's " +
                "own anchor needs updating, not silently deleting",
            1,
            windows.size,
        )
        assertTrue(
            "MainActivity.kt's onNetworkTrackTap call site must invoke onShowNowPlaying() -- this is " +
                "the NETWORK half of the Rite of the Mirrored Hand Gate 1 tap-to-navigate parity with " +
                "the local onSongTap canon (see sibling test in this file). If this fails, a network " +
                "browse tap regressed to starting playback without advancing to Now Playing (including " +
                "a `//`-commented-out drop of the call), breaking the parity Gate 1 established.",
            stripLineComments(windows.single()).contains("onShowNowPlaying()"),
        )
    }

    /**
     * For every literal occurrence of [assignmentPrefix] (e.g. `"onSongTap = {"`)
     * in [src], extracts the brace-balanced lambda body starting at the `{`
     * that is the prefix's own last character, so per-call-site checks cannot
     * be fooled by an unrelated same-named parameter elsewhere in the file.
     */
    private fun lambdaAssignmentWindows(src: String, assignmentPrefix: String): List<String> {
        val windows = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val idx = src.indexOf(assignmentPrefix, searchFrom)
            if (idx < 0) break
            val braceOpen = idx + assignmentPrefix.length - 1
            var depth = 0
            var i = braceOpen
            var closed = false
            while (i < src.length) {
                when (src[i]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            windows.add(src.substring(braceOpen, i + 1))
                            closed = true
                        }
                    }
                }
                if (closed) break
                i++
            }
            if (!closed) {
                throw IllegalStateException(
                    "unbalanced braces scanning lambda assignment at index $idx for prefix '$assignmentPrefix'",
                )
            }
            searchFrom = i + 1
        }
        return windows
    }

    /**
     * Drops everything from the first `//` to end-of-line, per line, then
     * rejoins -- so a call left in the source only as a `// onShowNowPlaying()`
     * line-comment no longer satisfies a `contains(...)` presence check.
     * Deliberately does not understand block comments (`/* ... */`) or string
     * literals containing `//`; MainActivity.kt's lambda bodies under test
     * carry no such literals, and widening this beyond the line-comment
     * vector is out of scope for this cure (see class doc SCOPE note).
     */
    private fun stripLineComments(window: String): String =
        window.lineSequence()
            .joinToString("\n") { line -> line.substringBefore("//") }

    private fun readMainActivitySource(): String {
        val file = findMainActivityFile()
            ?: throw IllegalStateException("MainActivity.kt not found under app/src/main/java")
        return file.readText()
    }

    private fun findMainActivityFile(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/MainActivity.kt"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/MainActivity.kt"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
