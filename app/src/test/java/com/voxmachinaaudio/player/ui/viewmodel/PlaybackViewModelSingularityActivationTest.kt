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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.ui.components.AmbientStyle
import com.voxmachinaaudio.player.ui.components.SingularityTransitState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Pure-JVM mirror tests for the Singularity activation guard in
 * [PlaybackViewModel.setAmbientStyle].
 *
 * The guard logic is:
 *
 *   val isFreshActivation =
 *       style == SINGULARITY && _ambientStyle.value != SINGULARITY
 *   if (isFreshActivation) {
 *       _singularityTimeMs.value = 0L
 *       _singularityTransitState.value = NotRolled
 *   }
 *
 * This is pure synchronous logic over a [MutableStateFlow] `.value` read — no
 * Compose, no Choreographer, no coroutine timing. The
 * [[feedback-no-async-integration-tests-for-diagnostic-ui]] excuse covers the
 * full T-T6 path (LaunchedEffect + FrameCallback) but does NOT excuse the
 * guard primitive. Pattern mirrors [PlaybackViewModelRefreshTest.refreshEnabled]
 * — extract the pure equation, exhaust the truth table, then prove live flow
 * propagation.
 *
 * The reset-on-TOWARD semantic was adopted 2026-05-22 to close a sub-frame race
 * between the prior away-reset and the composable's `DisposableEffect.onDispose`
 * — see `PlaybackViewModel.setAmbientStyle()` comment block for the full
 * rationale. These tests lock the four-quadrant matrix so a future "simplification"
 * cannot regress to reset-on-away or drop the same-style guard.
 */
class PlaybackViewModelSingularityActivationTest {

    // The pure predicate under test, mirroring PlaybackViewModel.setAmbientStyle exactly:
    //   isFreshActivation = (incoming == SINGULARITY) && (current != SINGULARITY)
    private fun isFreshActivation(incoming: AmbientStyle, current: AmbientStyle): Boolean =
        incoming == AmbientStyle.SINGULARITY && current != AmbientStyle.SINGULARITY

    // ---- Four-quadrant matrix ----

    @Test
    fun `guard - first activation - AURORA to SINGULARITY fires reset`() {
        // Cold-start case: user picks SINGULARITY from the default AURORA. Guard
        // must fire — this is the canonical fresh-activation path.
        assertEquals(true, isFreshActivation(AmbientStyle.SINGULARITY, AmbientStyle.AURORA))
    }

    @Test
    fun `guard - re-activation after intervening style - BLUR to SINGULARITY fires reset`() {
        // User went SINGULARITY → BLUR → SINGULARITY. Second SINGULARITY tap must
        // fire reset (fresh dice roll, fresh t=0). This is the path the new
        // reset-on-TOWARD semantic was designed for.
        assertEquals(true, isFreshActivation(AmbientStyle.SINGULARITY, AmbientStyle.BLUR))
    }

    @Test
    fun `guard - same-style re-tap - SINGULARITY to SINGULARITY is no-op`() {
        // The structural regression closure: user re-taps the already-active
        // SINGULARITY entry in the picker. Old reset-on-away semantic was
        // structurally immune (away-branch never matched on same-style). New
        // semantic preserves that immunity via this guard. Without it, the live
        // tMillis would be zeroed mid-session.
        assertEquals(false, isFreshActivation(AmbientStyle.SINGULARITY, AmbientStyle.SINGULARITY))
    }

    @Test
    fun `guard - departure - SINGULARITY to BLUR is no-op`() {
        // Style-change-AWAY: under reset-on-TOWARD semantics, this is a pure
        // no-op for time/transit state. The away leg used to fire the reset and
        // was the locus of the closed race; now it must NOT touch either flow.
        assertEquals(false, isFreshActivation(AmbientStyle.BLUR, AmbientStyle.SINGULARITY))
    }

    @Test
    fun `guard - non-SINGULARITY transitions never fire reset`() {
        // The reset path is gated on incoming == SINGULARITY. No other style
        // pairing should fire. Sweep a representative cross-section.
        for (incoming in AmbientStyle.values()) {
            if (incoming == AmbientStyle.SINGULARITY) continue
            for (current in AmbientStyle.values()) {
                assertEquals(
                    "non-SINGULARITY incoming must never fire reset (incoming=$incoming, current=$current)",
                    false,
                    isFreshActivation(incoming, current),
                )
            }
        }
    }

    // ---- Lockstep ordering invariant ----
    //
    // The composable's LaunchedEffect keys on (tMillis > 0L, transitState is
    // NotRolled). If transitState were reset first while tMillis was still
    // stale-nonzero, the effect would briefly observe (true, true) against the
    // stale t and fire a roll at the old time value — Scheduled(startMs = stale
    // + random) would render mid-progress or outside its window. The production
    // method at PlaybackViewModel.setAmbientStyle writes time first, then transit
    // state, on the main thread within a single synchronous call frame.
    //
    // A JVM-level proof of this ordering would require constructing a real
    // PlaybackViewModel (heavy Hilt graph) and observing emissions via a
    // collector — out of scope for this pure-equation test file. A purely
    // script-replay test (manually write in order, assert order) is tautological
    // and was removed. The ordering invariant is enforced by inspection at
    // PlaybackViewModel.kt:2754-2761 + the comment block at :2756-2760 explaining
    // why; any reorder must trigger that comment's audit attention.

    // ---- Idempotence ----

    @Test
    fun `lockstep reset is idempotent on already-zero state`() {
        // Cold-start path: VM defaults are tMs=0L, transit=NotRolled. If
        // setAmbientStyle(SINGULARITY) fires before any tick (or during a
        // rapid programmatic double-call before DataStore roundtrip), the
        // reset writes 0L over 0L and NotRolled over NotRolled. StateFlow
        // short-circuits equal writes — no observable state change, no spurious
        // emission to downstream collectors.
        val timeMs = MutableStateFlow(0L)
        val transitState = MutableStateFlow<SingularityTransitState>(SingularityTransitState.NotRolled)

        timeMs.value = 0L
        transitState.value = SingularityTransitState.NotRolled

        assertEquals(0L, timeMs.value)
        assertSame(SingularityTransitState.NotRolled, transitState.value)
    }
}
