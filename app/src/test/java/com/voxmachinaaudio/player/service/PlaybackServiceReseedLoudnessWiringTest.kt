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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Compact III Law XXVI item 4 attestation for the Rite of the Unbidden Level —
 * Gate A wiring site: [com.voxmachinaaudio.player.engine.PlaybackEngine
 * .reseedLoudnessGainForCurrentTrack] is called from inside the
 * `engine.normalizationSourceFlow` collector in `PlaybackService.onCreate`,
 * immediately after `requestHereticalGainRefresh()` — see `PlaybackService.kt`
 * ~line 2212.
 *
 * **Feasibility note.** As with [PlaybackServiceRgLambdaWiringTest] (whose class
 * KDoc explains the constraint in full), `PlaybackService` cannot be instantiated
 * in a pure-JVM unit test, and Robolectric would exercise far more than this
 * wiring axis. This test mirrors that file's structural-source-scan approach:
 * it reads `PlaybackService.kt` as text and asserts the call appears inside the
 * `normalizationSourceFlow` collector block, positioned after
 * `requestHereticalGainRefresh()` — guarding against a future refactor silently
 * dropping the call or moving it out of the collector.
 *
 * The scan cannot vacuously pass: removing the `:2212` call, or moving it outside
 * the collector block / ahead of `requestHereticalGainRefresh()`, fails the
 * relevant assertion below.
 */
class PlaybackServiceReseedLoudnessWiringTest {

    private fun loadSource(): String {
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
        )
        val src = candidates.firstOrNull { it.isFile }
            ?: error("PlaybackService.kt source not found at any known relative location " +
                "(cwd=${File(".").absolutePath}); candidates checked: " +
                candidates.joinToString { it.path })
        return src.readText()
    }

    /**
     * Extracts the `engine.normalizationSourceFlow.collect { source -> ... }` block
     * by locating its start and taking a generous tail window (the collector body
     * is well under 4 KB of source) — same coarse-but-stable convention
     * [PlaybackServiceRgLambdaWiringTest] uses for `onDestroy`.
     */
    private fun normalizationSourceFlowCollectorBlock(src: String): String {
        val collectorStart = src.indexOf("engine.normalizationSourceFlow.collect")
        assertNotEquals(
            "engine.normalizationSourceFlow.collect { ... } must exist in PlaybackService " +
                "— this is the collector reseedLoudnessGainForCurrentTrack() must be wired into.",
            -1,
            collectorStart,
        )
        return src.substring(collectorStart, minOf(collectorStart + 4_000, src.length))
    }

    @Test
    fun `engine_reseedLoudnessGainForCurrentTrack is called inside the normalizationSourceFlow collector`() {
        val block = normalizationSourceFlowCollectorBlock(loadSource())
        assertTrue(
            "engine.reseedLoudnessGainForCurrentTrack() must be called inside the " +
                "engine.normalizationSourceFlow collector block (Rite of the Unbidden Level, " +
                "Gate A wiring). If this fails, the call has been dropped from the collector " +
                "entirely, or moved somewhere the scan's 4KB window no longer reaches — either " +
                "way, a LOUDNESS flip would stop reseeding the digital gain immediately.",
            "engine\\.reseedLoudnessGainForCurrentTrack\\s*\\(\\s*\\)".toRegex().containsMatchIn(block),
        )
    }

    @Test
    fun `engine_reseedLoudnessGainForCurrentTrack is called after requestHereticalGainRefresh in the same collector`() {
        val block = normalizationSourceFlowCollectorBlock(loadSource())
        val refreshIdx = block.indexOf("requestHereticalGainRefresh()")
        assertNotEquals(
            "requestHereticalGainRefresh() must exist in the normalizationSourceFlow collector " +
                "— it is the established sibling call reseedLoudnessGainForCurrentTrack() rides " +
                "alongside (Remediation Wave 1 [P0] cure).",
            -1,
            refreshIdx,
        )
        val reseedIdx = block.indexOf(
            "engine.reseedLoudnessGainForCurrentTrack()",
            startIndex = refreshIdx,
        )
        assertTrue(
            "engine.reseedLoudnessGainForCurrentTrack() must appear AFTER " +
                "requestHereticalGainRefresh() within the same normalizationSourceFlow collector " +
                "block — guarding the structural placement Logis flagged at gate close " +
                "(a future refactor that silently drops or relocates the :1547 call ahead of, " +
                "or entirely out of, this collector must fail this assertion).",
            reseedIdx != -1,
        )
    }
}
