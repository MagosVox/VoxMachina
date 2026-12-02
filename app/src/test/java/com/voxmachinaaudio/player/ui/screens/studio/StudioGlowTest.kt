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

package com.voxmachinaaudio.player.ui.screens.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Crusade of the Tuning Studio, Gate G2b — proof artifacts for the pure,
 * Compose-free/Android-free half of [StudioGlow.kt]: [studioGlowWeightForEvents]
 * (glow-event generation given [StudioHapticEvents], weighted by detent
 * class). The Compose-rendering half ([StudioGlowController],
 * [Modifier.studioGlowOverlay]'s actual `RadialGradientShader` draw) and the
 * `!reduceMotion`-gates-glow wiring at the [TuningStudioShell] call site are
 * carried on-device — see [StudioPaintGesture.kt]'s own KDoc precedent for
 * why (no JVM Compose harness in this repo).
 */
class StudioGlowTest {

    // ---- studioGlowWeightForEvents ----

    @Test
    fun `no detent crossings yields no glow pulse`() {
        val events = StudioHapticEvents(detents = emptyList(), combIndices = emptyList())
        assertNull(studioGlowWeightForEvents(events))
    }

    @Test
    fun `a single LIGHT (non-center, non-rail) crossing yields a LIGHT pulse`() {
        val events = StudioHapticEvents(
            detents = listOf(DetentCrossing(valueDb = 3f, isCenter = false, isRail = false)),
            combIndices = emptyList(),
        )
        assertEquals(StudioGlowWeight.LIGHT, studioGlowWeightForEvents(events))
    }

    @Test
    fun `a center crossing yields a HEAVY pulse`() {
        val events = StudioHapticEvents(
            detents = listOf(DetentCrossing(valueDb = 0f, isCenter = true, isRail = false)),
            combIndices = emptyList(),
        )
        assertEquals(StudioGlowWeight.HEAVY, studioGlowWeightForEvents(events))
    }

    @Test
    fun `a rail crossing yields a HEAVY pulse`() {
        val events = StudioHapticEvents(
            detents = listOf(DetentCrossing(valueDb = 12f, isCenter = false, isRail = true)),
            combIndices = emptyList(),
        )
        assertEquals(StudioGlowWeight.HEAVY, studioGlowWeightForEvents(events))
    }

    @Test
    fun `a fast-flick sample carrying BOTH light and heavy crossings collapses to ONE HEAVY pulse`() {
        // A single drag-callback sample can cross several dB steps at once
        // (detentCrossings' multi-step sweep) — mirrors StudioHapticCrossingsTest's
        // own "multi-step ascending sweep" case, here feeding straight into
        // the glow classifier's KDoc-documented one-pulse-per-sample collapse.
        val events = StudioHapticEvents(
            detents = listOf(
                DetentCrossing(valueDb = 1f, isCenter = false, isRail = false),
                DetentCrossing(valueDb = 2f, isCenter = false, isRail = false),
                DetentCrossing(valueDb = 12f, isCenter = false, isRail = true),
            ),
            combIndices = emptyList(),
        )
        assertEquals(StudioGlowWeight.HEAVY, studioGlowWeightForEvents(events))
    }

    @Test
    fun `multiple LIGHT crossings in one sample still collapse to a single LIGHT pulse`() {
        val events = StudioHapticEvents(
            detents = listOf(
                DetentCrossing(valueDb = 1f, isCenter = false, isRail = false),
                DetentCrossing(valueDb = 2f, isCenter = false, isRail = false),
            ),
            combIndices = emptyList(),
        )
        assertEquals(StudioGlowWeight.LIGHT, studioGlowWeightForEvents(events))
    }

    @Test
    fun `comb-only events (no detents) yield no glow pulse — the comb tier has no glow analog`() {
        val events = StudioHapticEvents(detents = emptyList(), combIndices = listOf(0, 1))
        assertNull(studioGlowWeightForEvents(events))
    }

    // ---- StudioPaintHapticsDriver integration — same driver the haptic engine uses ----

    @Test
    fun `a real stroke's crossings, fed through the driver, classify correctly for glow`() {
        val driver = StudioPaintHapticsDriver(dbStep = 1f, railDb = 12f)
        driver.onSample(xPx = 0f, gainDb = 2.5f, bandCenterXsPx = emptyList())
        val ascending = driver.onSample(xPx = 0f, gainDb = 3.5f, bandCenterXsPx = emptyList())
        assertEquals(StudioGlowWeight.LIGHT, studioGlowWeightForEvents(ascending))

        driver.onSample(xPx = 0f, gainDb = -0.5f, bandCenterXsPx = emptyList())
        val throughCenter = driver.onSample(xPx = 0f, gainDb = 0.5f, bandCenterXsPx = emptyList())
        assertEquals(StudioGlowWeight.HEAVY, studioGlowWeightForEvents(throughCenter))
    }

    // ---- studioGlowPulseForSample — the reduce-motion gate (composable-level
    // `rememberReduceMotion()` wiring at TuningStudioShell is Android-only
    // and carried on-device; this pure composition of the gate + the
    // classifier IS directly testable, mirroring shouldDispatchStudioHaptic's
    // "gate first, before touching anything else" contract for haptics). ----

    @Test
    fun `glowAllowed=false (reduce-motion ON) fully suppresses — even with real detent crossings`() {
        val events = StudioHapticEvents(
            detents = listOf(DetentCrossing(valueDb = 0f, isCenter = true, isRail = false)),
            combIndices = emptyList(),
        )
        assertNull(studioGlowPulseForSample(events, glowAllowed = false))
    }

    @Test
    fun `glowAllowed=true (reduce-motion OFF) passes through the classifier's weight unchanged`() {
        val heavyEvents = StudioHapticEvents(
            detents = listOf(DetentCrossing(valueDb = 12f, isCenter = false, isRail = true)),
            combIndices = emptyList(),
        )
        assertEquals(StudioGlowWeight.HEAVY, studioGlowPulseForSample(heavyEvents, glowAllowed = true))

        val lightEvents = StudioHapticEvents(
            detents = listOf(DetentCrossing(valueDb = 3f, isCenter = false, isRail = false)),
            combIndices = emptyList(),
        )
        assertEquals(StudioGlowWeight.LIGHT, studioGlowPulseForSample(lightEvents, glowAllowed = true))
    }

    @Test
    fun `glowAllowed=false with no crossings at all also yields no pulse (both suppressors agree)`() {
        val events = StudioHapticEvents(detents = emptyList(), combIndices = emptyList())
        assertNull(studioGlowPulseForSample(events, glowAllowed = false))
    }

    @Test
    fun `glowAllowed=true with no crossings yields no pulse — the gate does not fabricate one`() {
        val events = StudioHapticEvents(detents = emptyList(), combIndices = emptyList())
        assertNull(studioGlowPulseForSample(events, glowAllowed = true))
    }

    // ---- STUDIO_GLOW_MAX_CONCURRENT_PULSES — the trail-length bound (Gate
    // G2b feel fix-pass, 2026-07-16, Regent field report — "separated dots,
    // like a low-fps render"). [StudioGlowController.fire]'s eviction
    // behavior itself is NOT exercised here: the controller drives a Compose
    // `Animatable` via `scope.launch { progress.animateTo(...) }`, and this
    // file's own KDoc precedent (and StudioPaintGesture.kt's) is that the
    // Compose-rendering half has no JVM Compose harness in this repo — a
    // fake/`UnconfinedTestDispatcher` scope cannot synchronously drive
    // `animateTo` here without instantiating real Compose animation
    // machinery, which this suite deliberately does not attempt. The cap's
    // runtime eviction behavior (continuous per-sample firing → bounded,
    // overlapping on-screen trail) is carried to the on-device witness list
    // instead. What IS directly testable, and asserted below, is the
    // constant's own sanity as a trail-length invariant.
    //
    // The old assertion here (`<= 4`) asserted the PRE-fix-pass "storm cap"
    // policy — small on purpose, because glow used to fire only on detent
    // crossings and the cap existed to stop a fast flick's burst of
    // crossings from accumulating a comet-trail. That policy is exactly what
    // the Regent flagged as reading like "separated dots, like a low-fps
    // render": firing only at crossings PLUS a tiny cap meant most of a
    // pulse's own life elapsed before the next one could even join it
    // onscreen. Now that [Modifier.studioPaintGesture] fires a glow pulse on
    // EVERY drag sample (STUDIO_PAINT_GAIN_DEADBAND / co-choreography KDoc),
    // the cap's job flipped from "storm defense" to "how many recent
    // positions glow at once" — i.e. trail length — so the old upper bound
    // is UPDATED here, not preserved, per the Regent's explicit ask for a
    // continuous trail. ----

    @Test
    fun `STUDIO_GLOW_MAX_CONCURRENT_PULSES permits at least the current pulse`() {
        assert(STUDIO_GLOW_MAX_CONCURRENT_PULSES >= 1) {
            "cap must be >= 1 or fire() could never retain even the pulse it just appended"
        }
    }

    @Test
    fun `STUDIO_GLOW_MAX_CONCURRENT_PULSES is bounded — codifies the trail-length intent, not a storm defense`() {
        assert(STUDIO_GLOW_MAX_CONCURRENT_PULSES in 8..24) {
            "cap should trace roughly one pulse-lifetime's worth of per-sample fires " +
                "(a continuous trail) without growing unbounded"
        }
    }
}
