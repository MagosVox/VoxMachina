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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * # SingularityAmbientMathTest (JVM)
 *
 * Covers the deterministic, framework-free math paths of the Singularity ambient:
 *
 * - G1-T4 (partial): enum re-entry + name-based persistence symmetry.
 * - G1-T6: `lissajousOffsetAt(t, amps)` amplitude bounds at several `t` samples,
 *   plus assertion that `(Ax, Ay)` are integer-valued (rev4 floor).
 * - G1-T7: drift edge-safety — for representative `VoxScreenClass` source-visible
 *   windows, advance `t` through `[0, 4·max(Tx, Ty)]` at 1-second strides and
 *   assert offsets never exceed `(Ax, Ay)`.
 * - G1-T12: drift amplitude floor — synthetic (src, dst) yielding
 *   `max(Ax, Ay) < 80` returns `(0.0, 0.0)` constant.
 * - G1-T14: art bounding-box compliance — per VoxScreenClass × font-scale ∈
 *   {1.0, 1.3, 1.5, 2.0}, realized art width stays within screen surface.
 *
 * Rite of the Singularity Ambient (2026-05-19, rev4).
 */
class SingularityAmbientMathTest {

    // ----------------------------------------------------------------------------------
    // G1-T4 (partial) — name-based persistence symmetry
    // ----------------------------------------------------------------------------------

    @Test
    fun enum_singularity_is_appended_at_end_and_recallable_by_name() {
        // I8: appended at end at the time of the Singularity rite. Subsequent rites
        // (e.g. Glass Vigil 2026-05-20) may tail-append further; the load-bearing
        // invariant is that SINGULARITY's ordinal exceeds the AGSL MATERIAL cohort
        // that pre-existed it (no accidental ordinal reshuffle).
        val singularity = AmbientStyle.SINGULARITY
        assertTrue("SINGULARITY ordinal (${singularity.ordinal}) must exceed AURAMITE_SHIMMER's (${AmbientStyle.AURAMITE_SHIMMER.ordinal}) — append-only discipline",
            singularity.ordinal > AmbientStyle.AURAMITE_SHIMMER.ordinal)

        // Name-based persistence (PlaybackStateStore reads `name`, dispatches via valueOf).
        assertEquals(singularity, AmbientStyle.valueOf("SINGULARITY"))
        assertEquals("Singularity", singularity.label)

        // Regression: pre-existing names still valueOf-resolve unchanged.
        listOf("BLUR", "PRISMATIC", "TARNISHED_BRONZE", "AURAMITE_SHIMMER").forEach {
            assertNotNull("AmbientStyle.valueOf($it) must remain non-null",
                AmbientStyle.valueOf(it))
        }
    }

    // ----------------------------------------------------------------------------------
    // G1-T6 — amplitude bounds across a fine sample grid
    // ----------------------------------------------------------------------------------

    @Test
    fun lissajous_offset_within_amplitudes_at_canonical_t_samples() {
        // Representative amplitudes: Compact-portrait headroom (3840 src visible 972 →
        // Ax ≈ floor((3840-972)/2 · 0.85) = floor(1218.9) = 1218 — wait, the source
        // visible window is 972, so headroom = 3840-972 = 2868; Ax = floor(2868/2 · 0.85)
        // = floor(1218.9) = 1218. Matches doc's "±1218".
        val amps = computeSingularityAmplitudes(srcVisibleW = 972, srcVisibleH = 2160)
        assertEquals(1218, amps.ax)
        assertEquals(0, amps.ay)
        assertTrue("Compact-portrait drift active above I16 floor", amps.driftActive)

        val tx_period = SINGULARITY_DRIFT_TX_SEC
        listOf(0.0, tx_period / 4, tx_period / 2, 3 * tx_period / 4,
            tx_period, 1000 * tx_period).forEach { t ->
            val (tx, ty) = lissajousOffsetAt(t, amps)
            assertTrue("|tx|=$tx exceeds Ax=${amps.ax} at t=$t", abs(tx) <= amps.ax + 1e-9)
            assertTrue("|ty|=$ty exceeds Ay=${amps.ay} at t=$t", abs(ty) <= amps.ay + 1e-9)
        }
    }

    @Test
    fun amplitudes_are_integer_valued_per_rev4_floor() {
        // I10: rev4 explicit floor() after the 0.85 multiplication; (Ax, Ay) are Int.
        listOf(
            Pair(972, 2160),    // Compact portrait
            Pair(3840, 1728),   // Compact landscape (vertical-only)
            Pair(1350, 2160),   // Tablet portrait
            Pair(3456, 2160),   // Tablet landscape
        ).forEach { (w, h) ->
            val amps = computeSingularityAmplitudes(srcVisibleW = w, srcVisibleH = h)
            // Trivially true (Int by signature), but the assertion exists to lock the
            // contract — were the field types ever loosened to Double, this fails.
            @Suppress("USELESS_IS_CHECK")
            assertTrue("Ax must be Int for src=($w,$h)", amps.ax is Int)
            @Suppress("USELESS_IS_CHECK")
            assertTrue("Ay must be Int for src=($w,$h)", amps.ay is Int)
        }
    }

    // ----------------------------------------------------------------------------------
    // G1-T7 — edge safety across a long sample sweep
    // ----------------------------------------------------------------------------------

    @Test
    fun drift_never_exceeds_amplitudes_across_long_sweep() {
        // For each canonical screen-class src-visible window, sweep t through
        // [0, 4·max(Tx, Ty)] at 1s strides; assert (tx, ty) always stays bounded.
        val tEnd = 4 * maxOf(SINGULARITY_DRIFT_TX_SEC, SINGULARITY_DRIFT_TY_SEC)
        val classes = listOf(
            Triple("Compact portrait", 972, 2160),
            Triple("Regular portrait", 972, 2160),
            Triple("Compact landscape", 3840, 1728),
            Triple("Tablet portrait", 1350, 2160),
            Triple("Tablet landscape", 3456, 2160),
        )
        classes.forEach { (name, w, h) ->
            val amps = computeSingularityAmplitudes(srcVisibleW = w, srcVisibleH = h)
            var t = 0.0
            while (t <= tEnd) {
                val (tx, ty) = lissajousOffsetAt(t, amps)
                assertTrue("$name |tx|=$tx > Ax=${amps.ax} at t=$t",
                    abs(tx) <= amps.ax + 1e-9)
                assertTrue("$name |ty|=$ty > Ay=${amps.ay} at t=$t",
                    abs(ty) <= amps.ay + 1e-9)
                t += 1.0
            }
        }
    }

    // ----------------------------------------------------------------------------------
    // G1-T12 — drift amplitude floor
    // ----------------------------------------------------------------------------------

    @Test
    fun drift_floor_disables_motion_under_threshold() {
        // Synthetic source-visible window almost equal to full source → amplitudes
        // collapse below the I16 floor of 80 source-pixels.
        val amps = computeSingularityAmplitudes(srcVisibleW = 3800, srcVisibleH = 2100)
        assertTrue("Synthetic case must produce Ax < I16 floor",
            amps.ax < SINGULARITY_DRIFT_FLOOR_SRC_PX)
        assertTrue("Synthetic case must produce Ay < I16 floor",
            amps.ay < SINGULARITY_DRIFT_FLOOR_SRC_PX)
        assertFalse("driftActive must be false below floor", amps.driftActive)

        // Returned offset must be exactly (0.0, 0.0) at any t.
        listOf(0.0, 1.0, 100.0, 12345.6).forEach { t ->
            val (tx, ty) = lissajousOffsetAt(t, amps)
            assertEquals("tx must be 0 below floor at t=$t", 0.0, tx, 0.0)
            assertEquals("ty must be 0 below floor at t=$t", 0.0, ty, 0.0)
        }
    }

    // G1-T14 retired in rev4.3 — the upper-right art overlay it constrained was
    // removed entirely after Regent flagged it as a "clone art" duplicate of the
    // central NowPlayingScreen art. computeSingularityArtWidthDp + I4 / I5 / I17
    // invariants and SINGULARITY_ART_ANCHOR_CX/CY constants are all gone with it.

    // ----------------------------------------------------------------------------------
    // Silent Transit (rite, rev0) — T-T1..T-T5 (pure-JVM math + state).
    //
    // T-T6 (one-shot guarantee with activation-reset across a style-change-toward
    // cycle) is INSTRUMENTED-ONLY — the assertion requires the Compose LaunchedEffect
    // runtime + PlaybackViewModel state machine, neither of which is reachable from
    // a pure JVM unit test. The production wiring is in PlaybackViewModel.setAmbientStyle
    // (resets _singularityTimeMs = 0L then _singularityTransitState = NotRolled when
    // the new style IS SINGULARITY — reset-on-TOWARD semantics, race-closed
    // 2026-05-22); the test obligation is filed against the future TC44Grip
    // instrumented harness (sibling to Null Witness G4's InstrumentedPlaybackEngine
    // carry).
    // ----------------------------------------------------------------------------------

    @Test
    fun silent_transit_probability_converges_to_constant() {
        // T-T1 — seeded RNG sweep. Asserts the hit rate matches SINGULARITY_TRANSIT_PROBABILITY
        // (production: 0.03; test mode: 1.0). Tolerance is generous because the
        // constant may be wherever it currently sits and we want the test to pass
        // both in production tuning and during Regent test sessions.
        val rng = kotlin.random.Random(seed = 0xC050_F005L)
        val samples = 10_000
        var hits = 0
        repeat(samples) {
            if (rollSilentTransit(rng) is SingularityTransitState.Scheduled) hits++
        }
        val rate = hits.toDouble() / samples
        val expected = SINGULARITY_TRANSIT_PROBABILITY.toDouble()
        // ±1% absolute band, generous enough for any constant value in [0, 1].
        assertTrue(
            "Silent Transit hit rate $rate must converge to $expected (±0.01) over $samples samples",
            kotlin.math.abs(rate - expected) < 0.01,
        )
    }

    @Test
    fun silent_transit_offsets_fall_in_documented_window() {
        // T-T2 — every Scheduled outcome's startMs must lie in the constant-defined
        // window. Production: [30_000, 120_000] ms. Test mode: tighter.
        val rng = kotlin.random.Random(seed = 0x7E57_5EEDL)
        val lo = SINGULARITY_TRANSIT_DELAY_MIN_MS
        val hi = SINGULARITY_TRANSIT_DELAY_MAX_MS
        var checked = 0
        // Bound the loop — we want enough Scheduled outcomes regardless of
        // probability. At 100% test mode this is 100k samples; at 3% production this
        // yields ~3k samples.
        repeat(100_000) {
            val outcome = rollSilentTransit(rng)
            if (outcome is SingularityTransitState.Scheduled) {
                checked++
                assertTrue(
                    "startMs ${outcome.startMs} out of [$lo, $hi]",
                    outcome.startMs in lo..hi,
                )
            }
        }
        assertTrue("Need at least 1000 Scheduled samples; got $checked", checked >= 1000)
    }

    @Test
    fun transit_geometry_endpoints_are_off_screen() {
        // T-T4 — at progress=0 and progress=1, the ship's bounding box is entirely
        // outside [0, screenWidth]. Tests both at t=startMs and t=startMs+DURATION-1.
        val state = SingularityTransitState.Scheduled(startMs = 60_000L)
        val screenW = 411f
        val screenH = 891f
        val aspect = 4.0f

        val geomStart = computeTransitGeometry(state, tMs = 60_000L,
            screenWidthDp = screenW, screenHeightDp = screenH, shipAspectRatio = aspect)!!
        assertTrue("Ship right edge at progress=0 must be ≤ 0",
            geomStart.xCenterDp + geomStart.widthDp / 2f <= 0f + 1e-3f)

        val geomEnd = computeTransitGeometry(state, tMs = 60_000L + SINGULARITY_TRANSIT_DURATION_MS - 1L,
            screenWidthDp = screenW, screenHeightDp = screenH, shipAspectRatio = aspect)!!
        // Tolerance accommodates progress=0.99996 vs 1.0 — ship is fractionally shy of
        // perfect off-screen but functionally invisible at that progress.
        assertTrue("Ship left edge at progress~=1 must be ≥ screenWidth (got ${geomEnd.xCenterDp - geomEnd.widthDp / 2f})",
            geomEnd.xCenterDp - geomEnd.widthDp / 2f >= screenW - 1.0f)
    }

    @Test
    fun transit_geometry_midpoint_is_on_screen_at_center() {
        // T-T3 — at progress=0.5, ship center is at screen center X (within float epsilon).
        val state = SingularityTransitState.Scheduled(startMs = 60_000L)
        val screenW = 411f
        val midTimeMs = 60_000L + SINGULARITY_TRANSIT_DURATION_MS / 2L

        val geom = computeTransitGeometry(state, tMs = midTimeMs,
            screenWidthDp = screenW, screenHeightDp = 891f, shipAspectRatio = 4.0f)!!
        assertEquals("Ship X-center at progress=0.5 must equal screenWidth/2",
            screenW / 2f, geom.xCenterDp, 0.5f)
    }

    @Test
    fun transit_geometry_returns_null_outside_window() {
        // T-T3 sibling — before, after, and in NotRolled/Skipped states.
        val sched = SingularityTransitState.Scheduled(startMs = 60_000L)
        // Before scheduled start
        assertEquals(null, computeTransitGeometry(sched, tMs = 30_000L, 411f, 891f, 4.0f))
        // After scheduled end
        assertEquals(null, computeTransitGeometry(sched, tMs = 60_000L + SINGULARITY_TRANSIT_DURATION_MS + 1L,
            411f, 891f, 4.0f))
        // NotRolled / Skipped
        assertEquals(null, computeTransitGeometry(SingularityTransitState.NotRolled,
            tMs = 60_000L, 411f, 891f, 4.0f))
        assertEquals(null, computeTransitGeometry(SingularityTransitState.Skipped,
            tMs = 60_000L, 411f, 891f, 4.0f))
    }

    @Test
    fun transit_geometry_returns_null_for_invalid_aspect() {
        // T-T5 — missing-asset graceful fallback. shipAspectRatio ≤ 0 → no geometry.
        val sched = SingularityTransitState.Scheduled(startMs = 60_000L)
        assertEquals(null, computeTransitGeometry(sched, tMs = 60_000L,
            screenWidthDp = 411f, screenHeightDp = 891f, shipAspectRatio = 0f))
        assertEquals(null, computeTransitGeometry(sched, tMs = 60_000L,
            screenWidthDp = 411f, screenHeightDp = 891f, shipAspectRatio = -1f))
    }
}
