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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Rite of Calibrated Measure — Gate 4 mode-switch scalar tests.
 *
 * Tests the [ReplayGainScalar.compute] behaviour across mode transitions — specifically
 * the scenarios where the active mode changes while tags remain constant (the "live mode
 * change" contract from the campaign doc §Gate 2 "Live mode-change contract").
 *
 * [ReplayGainScalarTest] covers the eleven mandated single-call cases exhaustively.
 * This file focuses on the mode-switch axis:
 *
 * 1. Track-only tags + ALBUM mode → scalar equals TRACK mode (album absent → track fallback).
 * 2. Full tags + ALBUM mode → scalar uses albumGainDb (different from TRACK mode).
 * 3. Full tags + TRACK mode → scalar uses trackGainDb (not albumGainDb).
 * 4. Live switch: compute TRACK, then compute ALBUM on same full tags → new scalar differs.
 * 5. Live switch: full tags ALBUM → TRACK → scalar restores to TRACK value.
 * 6. Live switch: track-only tags, ALBUM → TRACK → scalar unchanged (fallback equality preserved).
 *
 * No engine or DataStore dependencies. [ReplayGainScalar] is a pure object.
 */
class ReplayGainModeChangeTest {

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    /** Tags with only track fields populated — album mode must fall back to track. */
    private val trackOnlyTags = ReplayGainTags(
        trackGainDb = -3.0f,
        albumGainDb = null,
        trackPeakLinear = 0.88f,
        albumPeakLinear = null,
    )

    /** Tags with both track and album fields populated — mode selection is meaningful. */
    private val fullTags = ReplayGainTags(
        trackGainDb = -2.0f,
        albumGainDb = -6.0f,
        trackPeakLinear = 0.95f,
        albumPeakLinear = 0.80f,
    )

    // Expected pre-computed scalars for fullTags:
    // TRACK: adjustedDb = -2 + (-5) = -7 → 10^(-7/20) ≈ 0.4467f
    // ALBUM: adjustedDb = -6 + (-5) = -11 → 10^(-11/20) ≈ 0.2818f
    private val expectedTrackScalar =
        Math.pow(10.0, (-2.0 + ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB) / 20.0).toFloat()
    private val expectedAlbumScalar =
        Math.pow(10.0, (-6.0 + ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB) / 20.0).toFloat()

    // ---------------------------------------------------------------------------
    // Case 1 — Track-only tags: ALBUM mode falls back to track gain (scalar == TRACK)
    // ---------------------------------------------------------------------------

    /**
     * Campaign §Album-mode fallback policy (locked): albumGainDb absent + trackGainDb present
     * → fall back to track gain+peak. ALBUM and TRACK must produce the same scalar.
     */
    @Test
    fun `ALBUM mode with track-only tags equals TRACK scalar via fallback`() {
        val trackResult = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = trackOnlyTags,
            isOpus = false,
        )
        val albumResult = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.ALBUM,
            tags = trackOnlyTags,
            isOpus = false,
        )
        assertEquals(
            "Track-only tags: ALBUM fallback must equal TRACK scalar",
            trackResult, albumResult, 0.0001f,
        )
    }

    // ---------------------------------------------------------------------------
    // Case 2 — Full tags: ALBUM mode uses albumGainDb (distinct from track scalar)
    // ---------------------------------------------------------------------------

    /**
     * When both track and album tags are present, ALBUM mode must select albumGainDb
     * and produce a scalar different from TRACK mode.
     */
    @Test
    fun `ALBUM mode with full tags uses albumGainDb and differs from TRACK scalar`() {
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.ALBUM,
            tags = fullTags,
            isOpus = false,
        )
        assertEquals("ALBUM mode must produce album-gain scalar", expectedAlbumScalar, result, 0.0001f)
        assertNotEquals(
            "ALBUM and TRACK scalars must differ when both gain tags are present",
            expectedTrackScalar, result,
        )
    }

    // ---------------------------------------------------------------------------
    // Case 3 — Full tags: TRACK mode uses trackGainDb (not albumGainDb)
    // ---------------------------------------------------------------------------

    @Test
    fun `TRACK mode with full tags uses trackGainDb and ignores albumGainDb`() {
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = fullTags,
            isOpus = false,
        )
        assertEquals("TRACK mode must produce track-gain scalar", expectedTrackScalar, result, 0.0001f)
    }

    // ---------------------------------------------------------------------------
    // Case 4 — Live switch: TRACK → ALBUM, full tags, produces new scalar
    // ---------------------------------------------------------------------------

    /**
     * Simulates the engine's live mode-change path:
     * 1. Session seeds tags with TRACK mode → scalar A.
     * 2. User changes mode to ALBUM → engine recomputes from same cached tags → scalar B.
     * B must differ from A (full tags, different gain values).
     *
     * The engine call path is:
     *   setReplayGainMode(ALBUM) → compute(enabled, ALBUM, cachedTags, cachedIsOpus) → setReplayGain(B)
     * This test exercises that pure scalar path without engine instantiation.
     */
    @Test
    fun `live TRACK to ALBUM switch produces different scalar on full tags`() {
        val scalarAtTrack = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = fullTags,
            isOpus = false,
        )
        // User switches to ALBUM — engine recomputes
        val scalarAtAlbum = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.ALBUM,
            tags = fullTags,   // same cached tags
            isOpus = false,
        )

        assertEquals("Initial TRACK scalar", expectedTrackScalar, scalarAtTrack, 0.0001f)
        assertEquals("Post-switch ALBUM scalar", expectedAlbumScalar, scalarAtAlbum, 0.0001f)
        assertNotEquals(
            "Mode switch must produce a different scalar on full tags",
            scalarAtTrack, scalarAtAlbum,
        )
    }

    // ---------------------------------------------------------------------------
    // Case 5 — Live switch: ALBUM → TRACK, full tags, scalar restores to track value
    // ---------------------------------------------------------------------------

    /**
     * Verify that switching back from ALBUM to TRACK restores the TRACK scalar.
     * Regression guard: a stateful recomputation bug might not restore correctly.
     */
    @Test
    fun `live ALBUM to TRACK switch restores track scalar on full tags`() {
        // Start at ALBUM
        val scalarAtAlbum = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.ALBUM,
            tags = fullTags,
            isOpus = false,
        )
        // Switch back to TRACK
        val scalarRestoredToTrack = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = fullTags,
            isOpus = false,
        )

        assertEquals("ALBUM scalar", expectedAlbumScalar, scalarAtAlbum, 0.0001f)
        assertEquals("Restored TRACK scalar must equal original TRACK value",
            expectedTrackScalar, scalarRestoredToTrack, 0.0001f)
        assertNotEquals("ALBUM and restored TRACK must differ", scalarAtAlbum, scalarRestoredToTrack)
    }

    // ---------------------------------------------------------------------------
    // Case 6 — Live switch: track-only tags, ALBUM → TRACK, scalar unchanged
    // ---------------------------------------------------------------------------

    /**
     * When tags are track-only, ALBUM uses the fallback (track gain). Switching
     * back from ALBUM to TRACK should produce the same scalar — there was no mode
     * divergence in the first place. Tests the stability of the fallback path.
     */
    @Test
    fun `live ALBUM to TRACK switch on track-only tags leaves scalar unchanged`() {
        val scalarAtAlbum = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.ALBUM,
            tags = trackOnlyTags,
            isOpus = false,
        )
        val scalarAtTrack = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = trackOnlyTags,
            isOpus = false,
        )
        assertEquals(
            "Track-only: ALBUM fallback and TRACK must yield the same scalar",
            scalarAtAlbum, scalarAtTrack, 0.0001f,
        )
    }

    // ---------------------------------------------------------------------------
    // Case 7 — Mode change with enabled=false always yields 1.0f regardless
    // ---------------------------------------------------------------------------

    /**
     * Simulates the engine's setReplayGainEnabled(false) path:
     * replayGainEnabledLive is false → compute() returns 1.0f for all modes.
     * Verifies that a live mode switch while disabled cannot accidentally reactivate gain.
     */
    @Test
    fun `all modes return unity when RG is disabled even with full tags present`() {
        for (mode in ReplayGainMode.entries) {
            val result = ReplayGainScalar.compute(
                enabled = false,
                mode = mode,
                tags = fullTags,
                isOpus = false,
            )
            assertEquals(
                "RG disabled: compute must return 1.0f for mode=$mode",
                1.0f, result, 0.0001f,
            )
        }
    }

    // ---------------------------------------------------------------------------
    // Case 8 — Transition to enabled=true from disabled, TRACK mode, correct scalar
    // ---------------------------------------------------------------------------

    /**
     * Simulates the session rebuild path: after the next track boundary (session rebuild),
     * seedReplayGain is called with enabled=true. Verifies the first post-enable computation
     * is correct (no stale 1.0f residue).
     */
    @Test
    fun `first compute after enable true with full tags produces correct track scalar`() {
        // Simulate: was disabled (1.0f)
        val whileDisabled = ReplayGainScalar.compute(
            enabled = false,
            mode = ReplayGainMode.TRACK,
            tags = fullTags,
            isOpus = false,
        )
        assertEquals("Disabled must return 1.0f", 1.0f, whileDisabled, 0.0001f)

        // Session rebuilt with enabled=true
        val afterEnable = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = fullTags,
            isOpus = false,
        )
        assertEquals("First post-enable compute must use trackGainDb", expectedTrackScalar, afterEnable, 0.0001f)
    }
}
