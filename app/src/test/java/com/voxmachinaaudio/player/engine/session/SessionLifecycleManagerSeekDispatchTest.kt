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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SNC Step 8c — Logis P1 test-coverage closure (2026-05-18).
 *
 * Dedicated unit test for the WL-16 guard + §SC16 seek-after-start +
 * Living Volume preserve-pause three-way interaction on
 * [dispatchSeekAfterStartAndPreservePause] — the pure-helper extraction of
 * the inline block in [SessionLifecycleManager.executeTrialSession]
 * (post-WL-16 Option A landing).
 *
 * **Why a dedicated unit:** the three-way interaction (non-seekable source
 * + staged pending seeks + paused state) had no JVM proof artifact prior
 * to this rite. Coverage existed for each invariant separately at the
 * integration tier but never with all three in one composition.
 *
 * **Test seam (Step 8c refactor):** the inline block was extracted to a
 * package-level pure helper taking [Boolean]? source-seekability, getter/setter
 * lambdas for the three pending fields, a sample-rate getter, the current
 * track offset frames (immutable snapshot), and `seekTo`/`pause` action callbacks.
 * The instance method is now a thin shim; behavior is verbatim.
 *
 * **Case 1 — WL-16 fires when DSD source is non-seekable + both pending seeks set + paused:**
 *   isDsdSourceSeekable=false, pendingFrame=1000, pendingPositionMs=5000, paused=true.
 *   Asserts: both pending-seek fields cleared, paused cleared, pause() called,
 *   seekTo() NOT called, ordering pause-before-(caller's-start).
 *
 * **Case 2 — non-network DSD seek + paused (no WL-16 suppression):**
 *   isDsdSourceSeekable=true, pendingFrame=1000, paused=true.
 *   Asserts: seekTo invoked with trackOffsetFrames + 1000, pause() called.
 *
 * **Case 3 — no active DSD source (PCM session) + positionMs seek + paused:**
 *   isDsdSourceSeekable=null, pendingPositionMs=2000, sampleRate=88_200, paused=true.
 *   Asserts: seekTo invoked with converted frame, pause() called.
 *
 * **Case 4 — WL-16 + only positionMs staged (no frame):**
 *   isDsdSourceSeekable=false, pendingFrame=null, pendingPositionMs=5000, paused=false.
 *   Asserts: pendingPositionMs cleared, seekTo NOT called, pause NOT called.
 */
class SessionLifecycleManagerSeekDispatchTest {

    /** Stateful fixture tracking the four mutable fields + the recorded action sequence. */
    private class Fixture(
        var pendingFrame: Long?,
        var pendingPositionMs: Long?,
        var pendingPaused: Boolean,
        val sampleRate: Int? = 88_200,
        val trackOffsetFrames: Long = 0L,
    ) {
        /** Ordered action log (seek absolute-frames or "pause"). */
        val actions: MutableList<String> = mutableListOf()

        fun run(isDsdSourceSeekable: Boolean?) {
            dispatchSeekAfterStartAndPreservePause(
                isDsdSourceSeekable = isDsdSourceSeekable,
                getPendingStartSeekFrame = { pendingFrame },
                setPendingStartSeekFrame = { pendingFrame = it },
                getPendingStartSeekPositionMs = { pendingPositionMs },
                setPendingStartSeekPositionMs = { pendingPositionMs = it },
                getPendingStartPaused = { pendingPaused },
                setPendingStartPaused = { pendingPaused = it },
                getCurrentSampleRateHz = { sampleRate },
                trackOffsetFrames = trackOffsetFrames,
                seekTo = { absoluteFrame -> actions += "seek=$absoluteFrame" },
                pause = { actions += "pause" },
            )
        }
    }

    // ---- Case 1: WL-16 fires — both pending seeks staged + paused + non-seekable DSD ----

    @Test
    fun `Case 1 - WL-16 suppresses both pending seek fields and preserve-pause still fires before start`() {
        val fixture = Fixture(
            pendingFrame = 1_000L,
            pendingPositionMs = 5_000L,
            pendingPaused = true,
        )

        fixture.run(isDsdSourceSeekable = false)

        // WL-16: both seek fields cleared.
        assertNull("WL-16 must clear pendingStartSeekFrame", fixture.pendingFrame)
        assertNull("WL-16 must clear pendingStartSeekPositionMs", fixture.pendingPositionMs)
        // §SC16 preserve-pause: pause field consumed (cleared) and pause() fired.
        assertFalse("§SC16 preserve-pause must clear pendingStartPaused", fixture.pendingPaused)
        // WL-16 suppressed seekTo; only "pause" appears.
        assertEquals(
            "WL-16 must suppress seekTo and preserve-pause must fire BEFORE caller's session.start()",
            listOf("pause"),
            fixture.actions,
        )
        // Defensive: explicit check that no seek action was logged.
        assertTrue(
            "seekTo MUST NOT be called when WL-16 suppresses",
            fixture.actions.none { it.startsWith("seek=") },
        )
    }

    // ---- Case 2: Seekable DSD + frame seek + paused (no WL-16) ----

    @Test
    fun `Case 2 - seekable DSD source allows frame seek and preserve-pause`() {
        val fixture = Fixture(
            pendingFrame = 1_000L,
            pendingPositionMs = null,
            pendingPaused = true,
            trackOffsetFrames = 0L,
        )

        fixture.run(isDsdSourceSeekable = true)

        assertNull("Frame field consumed-and-cleared after dispatch", fixture.pendingFrame)
        assertFalse("Paused field consumed-and-cleared", fixture.pendingPaused)
        assertEquals(
            "seek(offset + frame) precedes pause; pause precedes caller's start",
            listOf("seek=1000", "pause"),
            fixture.actions,
        )
    }

    // ---- Case 3: PCM session (no DSD source) + positionMs seek + paused ----

    @Test
    fun `Case 3 - null DSD source path executes positionMs seek with new-session rate conversion`() {
        val fixture = Fixture(
            pendingFrame = null,
            pendingPositionMs = 2_000L,
            pendingPaused = true,
            sampleRate = 88_200,
            trackOffsetFrames = 0L,
        )

        fixture.run(isDsdSourceSeekable = null)

        // positionMs=2000ms at 88200Hz → 2000 * 88200 / 1000 = 176_400 frames.
        assertNull("PositionMs field consumed-and-cleared", fixture.pendingPositionMs)
        assertFalse("Paused field consumed-and-cleared", fixture.pendingPaused)
        assertEquals(
            "Adopt-time conversion uses NEW session rate; pause follows seek; precedes start",
            listOf("seek=176400", "pause"),
            fixture.actions,
        )
    }

    // ---- Case 4: WL-16 with only positionMs staged + no pause ----

    @Test
    fun `Case 4 - WL-16 clears positionMs alone and does nothing else when no pause is staged`() {
        val fixture = Fixture(
            pendingFrame = null,
            pendingPositionMs = 5_000L,
            pendingPaused = false,
        )

        fixture.run(isDsdSourceSeekable = false)

        assertNull("WL-16 must clear pendingStartSeekPositionMs", fixture.pendingPositionMs)
        assertFalse("Paused must remain false", fixture.pendingPaused)
        assertTrue(
            "No seekTo and no pause when only positionMs is staged under WL-16 with paused=false",
            fixture.actions.isEmpty(),
        )
    }

    // ---- Ordering proof: pause MUST be the LAST action emitted by the helper ----

    @Test
    fun `Pause-before-start ordering - pause is the final action recorded by the helper`() {
        // The helper does not invoke start() itself; the caller does. But within
        // the helper, pause() must be the last logged action so the caller's
        // subsequent session.start() observes session-paused state. We assert
        // this on a composition where both a seek and a pause are required.
        val fixture = Fixture(
            pendingFrame = 500L,
            pendingPositionMs = null,
            pendingPaused = true,
            trackOffsetFrames = 100L,
        )

        fixture.run(isDsdSourceSeekable = true)

        assertEquals(
            "Pause must follow seek so the caller's session.start() sees paused state",
            "pause",
            fixture.actions.last(),
        )
        assertEquals(
            "seek action emitted with offset + frame, then pause",
            listOf("seek=600", "pause"),
            fixture.actions,
        )
    }
}
