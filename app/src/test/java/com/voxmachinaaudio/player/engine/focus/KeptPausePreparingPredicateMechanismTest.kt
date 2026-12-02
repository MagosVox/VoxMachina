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

package com.voxmachinaaudio.player.engine.focus

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Structural source-scan test — Rite of the Kept Pause Preparing-window hardening.
 *
 * ## Why this test exists
 *
 * `PlaybackService.handleFocusAction` computes `wasPlaying` from a `TransportState` snapshot
 * before dispatching a focus event to `decideFocusAction`. The predicate must be:
 *
 *   `it == TransportState.Playing || it == TransportState.Preparing`
 *
 * `Preparing` was added by the Rite of the Kept Pause Preparing-window hardening so that a
 * focus-pause arriving while a track is mid-prepare (auto-advancing or initial load) still
 * arms `resumeOnFocusGain = true` and correctly resumes after the call ends.
 *
 * `PlaybackService` is not JVM-constructable (requires `android.content.Context`). The
 * mapping `TransportState.Preparing → wasPlaying=true` therefore has no end-to-end JVM test
 * reaching it. This structural scan closes that gap: it reads the source and asserts that
 * BOTH `TransportState.Playing` AND `TransportState.Preparing` appear in the `wasPlaying`
 * predicate, so a future edit dropping `Preparing` from that predicate fails immediately.
 *
 * ## Test tier
 *
 * Source-reading structural test — same tier as the T14 source pin in
 * [com.voxmachinaaudio.player.engine.queue.HeardLevelBoundaryTest].
 * Matches meaningful identifiers, not exact whitespace, so reformatting does not break it.
 */
class KeptPausePreparingPredicateMechanismTest {

    private fun readPlaybackServiceSource(): String {
        val candidates = listOf(
            java.io.File("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
            java.io.File("app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error(
                "PlaybackService.kt not found at any known path; " +
                    "cwd=${java.io.File(".").absolutePath}"
            )
    }

    /**
     * The `wasPlaying` snapshot predicate in `handleFocusAction` must include
     * `TransportState.Playing` AND `TransportState.Preparing` in the same expression.
     *
     * A future edit that drops `Preparing` — reverting the Preparing-window hardening —
     * will fail this assertion, alerting the author before the regression ships.
     */
    @Test
    fun `wasPlaying predicate includes both TransportState-Playing and TransportState-Preparing`() {
        val src = readPlaybackServiceSource()

        // The predicate is built as a `let` block assigned to `wasPlaying`.
        // We look for the val wasPlaying assignment and verify that both state names
        // appear within a 10-line window after it (robust to minor reformatting).
        val lines = src.lines()
        val wasPlayingIdx = lines.indexOfFirst { "val wasPlaying" in it }

        assertTrue(
            "PlaybackService.kt must contain `val wasPlaying` assignment in handleFocusAction",
            wasPlayingIdx >= 0,
        )

        // Grab the predicate window: the assignment line + up to 9 lines following it.
        val window = lines.drop(wasPlayingIdx).take(10).joinToString("\n")

        assertTrue(
            "wasPlaying predicate must include TransportState.Playing " +
                "(found in window starting at line ${wasPlayingIdx + 1})",
            "TransportState.Playing" in window,
        )

        assertTrue(
            "wasPlaying predicate must include TransportState.Preparing " +
                "(Rite of the Kept Pause Preparing-window hardening — " +
                "dropping this reverts the fix and breaks focus-resume after a call " +
                "that arrives during track load/auto-advance). " +
                "Window starting at line ${wasPlayingIdx + 1}:\n$window",
            "TransportState.Preparing" in window,
        )
    }

    /**
     * The `wasPlaying` predicate must use `||` (OR) — both states are "intent to play",
     * not an AND relationship. An accidental `&&` would make the predicate always false
     * (a state cannot be both Playing and Preparing simultaneously).
     */
    @Test
    fun `wasPlaying predicate uses OR not AND between Playing and Preparing`() {
        val src = readPlaybackServiceSource()
        val lines = src.lines()
        val wasPlayingIdx = lines.indexOfFirst { "val wasPlaying" in it }

        assertTrue(
            "PlaybackService.kt must contain `val wasPlaying` assignment",
            wasPlayingIdx >= 0,
        )

        val window = lines.drop(wasPlayingIdx).take(10).joinToString("\n")

        // Both tokens must be connected by || somewhere in the window.
        // We verify by checking the window contains || between the two TransportState refs.
        assertTrue(
            "wasPlaying predicate must use `||` to combine Playing and Preparing — " +
                "`&&` is always false (a state cannot be both simultaneously). " +
                "Window:\n$window",
            "TransportState.Playing || it == TransportState.Preparing" in window ||
                "TransportState.Preparing || it == TransportState.Playing" in window,
        )
    }
}
