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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crusade of the Tuning Studio, Gate G2 — proof artifacts for the pure,
 * Compose-free/Android-free crossing-detection layer [StudioHapticCrossings.kt]
 * dispatches on: [detentCrossings] (per-dB step / center / rail
 * classification), [bandCrossings] (swept-comb band-center detection), and
 * [StudioPaintHapticsDriver] (the per-stroke stateful wrapper). The actual
 * `VibrationEffect` dispatch ([StudioHaptics]) is carried on-device — see
 * [StudioHapticsTierTest] for the one piece of THAT layer that IS pure
 * (tier selection + the haptics-off gate).
 */
class StudioHapticCrossingsTest {

    // ---- detentCrossings — per-dB step (campaign item 1) ----

    @Test
    fun `detentCrossings — no motion returns empty`() {
        assertEquals(emptyList<DetentCrossing>(), detentCrossings(3.2f, 3.2f))
    }

    @Test
    fun `detentCrossings — motion within the same bucket crosses nothing`() {
        // 3.1 -> 3.9, both in bucket [3,4) at dbStep=1 — no boundary crossed.
        assertEquals(emptyList<DetentCrossing>(), detentCrossings(3.1f, 3.9f, dbStep = 1f))
    }

    @Test
    fun `detentCrossings — single ascending step crosses exactly one boundary`() {
        val crossings = detentCrossings(2.5f, 3.5f, dbStep = 1f)
        assertEquals(listOf(3f), crossings.map { it.valueDb })
    }

    @Test
    fun `detentCrossings — single descending step crosses exactly one boundary`() {
        val crossings = detentCrossings(3.5f, 2.5f, dbStep = 1f)
        assertEquals(listOf(3f), crossings.map { it.valueDb })
    }

    @Test
    fun `detentCrossings — multi-step ascending sweep crosses every intervening boundary in order`() {
        val crossings = detentCrossings(0.5f, 4.5f, dbStep = 1f)
        assertEquals(listOf(1f, 2f, 3f, 4f), crossings.map { it.valueDb })
    }

    @Test
    fun `detentCrossings — multi-step descending sweep crosses every intervening boundary in traversal order`() {
        val crossings = detentCrossings(4.5f, 0.5f, dbStep = 1f)
        assertEquals(listOf(4f, 3f, 2f, 1f), crossings.map { it.valueDb })
    }

    @Test
    fun `detentCrossings — crossing zero flags isCenter and only that crossing`() {
        val crossings = detentCrossings(-0.5f, 0.5f, dbStep = 1f)
        assertEquals(1, crossings.size)
        assertEquals(0f, crossings[0].valueDb, 0.0001f)
        assertTrue(crossings[0].isCenter)
        assertTrue(!crossings[0].isRail)
    }

    @Test
    fun `detentCrossings — landing exactly on the positive rail flags isRail`() {
        val crossings = detentCrossings(11.5f, 12f, dbStep = 1f, railDb = 12f)
        assertEquals(1, crossings.size)
        assertTrue(crossings[0].isRail)
        assertTrue(!crossings[0].isCenter)
    }

    @Test
    fun `detentCrossings — landing exactly on the negative rail flags isRail`() {
        val crossings = detentCrossings(-11.5f, -12f, dbStep = 1f, railDb = 12f)
        assertEquals(1, crossings.size)
        assertTrue(crossings[0].isRail)
    }

    @Test
    fun `detentCrossings — an interior step is neither center nor rail`() {
        val crossings = detentCrossings(4.5f, 5.5f, dbStep = 1f, railDb = 12f)
        assertEquals(1, crossings.size)
        assertTrue(!crossings[0].isCenter)
        assertTrue(!crossings[0].isRail)
    }

    @Test
    fun `detentCrossings — non-positive dbStep is defensive no-op`() {
        assertEquals(emptyList<DetentCrossing>(), detentCrossings(1f, 5f, dbStep = 0f))
        assertEquals(emptyList<DetentCrossing>(), detentCrossings(1f, 5f, dbStep = -1f))
    }

    @Test
    fun `detentCrossings — sub-1dB step granularity crosses proportionally more boundaries`() {
        // dbStep=0.5 across a 2dB sweep should cross 4 boundaries (0.5, 1.0, 1.5, 2.0).
        val crossings = detentCrossings(0f, 2f, dbStep = 0.5f)
        assertEquals(listOf(0.5f, 1.0f, 1.5f, 2.0f), crossings.map { it.valueDb })
    }

    // Fix-pass (Logis P2) — locks the "exclude the start value" half of the
    // contract with the stroke START sitting EXACTLY on a boundary, in BOTH
    // directions. A regression that dropped the excluded-start guard (e.g. a
    // naive floor-bucket-difference) would spuriously re-report the start
    // value alongside the landed one.

    @Test
    fun `detentCrossings — ascending start exactly on a boundary excludes the start, includes the landing`() {
        val crossings = detentCrossings(-12.0f, -11.0f, dbStep = 1f, railDb = 12f)
        assertEquals(listOf(-11f), crossings.map { it.valueDb })
    }

    @Test
    fun `detentCrossings — descending start exactly on a boundary excludes the start, includes the landing`() {
        val crossings = detentCrossings(12.0f, 11.0f, dbStep = 1f, railDb = 12f)
        assertEquals(listOf(11f), crossings.map { it.valueDb })
    }

    // ---- bandCrossings — swept-comb (campaign item 3, dormant by default) ----

    @Test
    fun `bandCrossings — no motion returns empty`() {
        assertEquals(emptyList<Int>(), bandCrossings(100f, 100f, listOf(50f, 150f)))
    }

    @Test
    fun `bandCrossings — empty band-center list returns empty`() {
        assertEquals(emptyList<Int>(), bandCrossings(0f, 200f, emptyList()))
    }

    @Test
    fun `bandCrossings — ascending sweep crosses every band center strictly within the extent`() {
        val centers = listOf(10f, 50f, 90f, 200f)
        val crossed = bandCrossings(0f, 100f, centers)
        assertEquals(listOf(0, 1, 2), crossed) // 10, 50, 90 crossed; 200 is outside
    }

    @Test
    fun `bandCrossings — descending sweep crosses every band center strictly within the extent`() {
        // Ordering is index order (list-position), NOT x-traversal order —
        // see bandCrossings' own KDoc "Ordering" note.
        val centers = listOf(10f, 50f, 90f, 200f)
        val crossed = bandCrossings(100f, 0f, centers)
        assertEquals(listOf(0, 1, 2), crossed)
    }

    @Test
    fun `bandCrossings — a center exactly at prevX does not re-fire`() {
        val centers = listOf(50f)
        assertEquals(emptyList<Int>(), bandCrossings(50f, 100f, centers))
    }

    @Test
    fun `bandCrossings — a center exactly at newX DOES fire (landing on it counts)`() {
        val centers = listOf(100f)
        assertEquals(listOf(0), bandCrossings(50f, 100f, centers))
    }

    // Fix-pass (Logis P2) — the epsilon tolerance added alongside
    // detentCrossings' STUDIO_HAPTIC_EPSILON_DB: a center sitting within FP
    // rounding noise of prevX/newX still registers deterministically rather
    // than flickering across calls.

    @Test
    fun `bandCrossings — a center within FP noise of newX ascending still fires`() {
        val centers = listOf(100.0001f)
        assertEquals(listOf(0), bandCrossings(50f, 100f, centers))
    }

    @Test
    fun `bandCrossings — a center within FP noise of newX descending still fires`() {
        val centers = listOf(49.9999f)
        assertEquals(listOf(0), bandCrossings(100f, 50f, centers))
    }

    // ---- StudioPaintHapticsDriver — per-stroke stateful wrapper ----

    @Test
    fun `StudioPaintHapticsDriver — first sample of a stroke reports no crossings (nothing to cross yet)`() {
        val driver = StudioPaintHapticsDriver()
        val events = driver.onSample(xPx = 10f, gainDb = 5f, bandCenterXsPx = emptyList())
        assertTrue(events.isEmpty)
    }

    @Test
    fun `StudioPaintHapticsDriver — second sample reports detent crossings against the first`() {
        val driver = StudioPaintHapticsDriver(dbStep = 1f)
        driver.onSample(xPx = 0f, gainDb = 0.5f, bandCenterXsPx = emptyList())
        val events = driver.onSample(xPx = 0f, gainDb = 1.5f, bandCenterXsPx = emptyList())
        assertEquals(listOf(1f), events.detents.map { it.valueDb })
    }

    @Test
    fun `StudioPaintHapticsDriver — comb crossings are empty when combEnabled is false (dormant default)`() {
        val driver = StudioPaintHapticsDriver(combEnabled = false)
        driver.onSample(xPx = 0f, gainDb = 0f, bandCenterXsPx = listOf(50f))
        val events = driver.onSample(xPx = 100f, gainDb = 0f, bandCenterXsPx = listOf(50f))
        assertTrue(events.combIndices.isEmpty())
    }

    @Test
    fun `StudioPaintHapticsDriver — comb crossings fire when combEnabled is true`() {
        val driver = StudioPaintHapticsDriver(combEnabled = true)
        driver.onSample(xPx = 0f, gainDb = 0f, bandCenterXsPx = listOf(50f))
        val events = driver.onSample(xPx = 100f, gainDb = 0f, bandCenterXsPx = listOf(50f))
        assertEquals(listOf(0), events.combIndices)
    }

    @Test
    fun `StudioPaintHapticsDriver — the shipped default STUDIO_HAPTIC_COMB_ENABLED constant is false`() {
        // Locks the dormant-by-default judgment call (StudioHapticCrossings.kt
        // KDoc) — a future accidental flip of this constant should fail THIS
        // test, not silently ship the comb tier before the on-device carry
        // the campaign doc's sequencing intent requires.
        assertTrue(!STUDIO_HAPTIC_COMB_ENABLED)
    }

    @Test
    fun `StudioPaintHapticsDriver — a full stroke sequence reports both center and rail detents in order`() {
        val driver = StudioPaintHapticsDriver(dbStep = 1f, railDb = 12f)
        driver.onSample(xPx = 0f, gainDb = -1f, bandCenterXsPx = emptyList())
        val centerEvents = driver.onSample(xPx = 0f, gainDb = 0.5f, bandCenterXsPx = emptyList())
        assertTrue(centerEvents.detents.any { it.isCenter })
        driver.onSample(xPx = 0f, gainDb = 11.5f, bandCenterXsPx = emptyList())
        val railEvents = driver.onSample(xPx = 0f, gainDb = 12f, bandCenterXsPx = emptyList())
        assertTrue(railEvents.detents.any { it.isRail })
    }

    // ---- Fix-pass (Logis P1, re-audit) — emit=false must track position
    // WITHOUT detecting crossings, so re-enabling mid-stroke resumes cleanly
    // from the CURRENT position instead of bursting the whole disabled
    // window's accumulated crossings in one frame. ----

    @Test
    fun `StudioPaintHapticsDriver — emit=false returns empty and still advances position`() {
        val driver = StudioPaintHapticsDriver(dbStep = 1f)
        driver.onSample(xPx = 0f, gainDb = 0.5f, bandCenterXsPx = emptyList())
        // Disabled window: drag from 0.5dB to 11.6dB across several samples,
        // crossing 10 integer-dB detents along the way — none of them
        // should be detected while emit=false.
        val disabledEvents = driver.onSample(xPx = 0f, gainDb = 11.6f, bandCenterXsPx = emptyList(), emit = false)
        assertTrue(disabledEvents.isEmpty)
        // Re-enable at the SAME position (no motion since the disabled
        // sample) — position was tracked through the disabled window, so
        // there is nothing left to cross.
        val reenabledEvents = driver.onSample(xPx = 0f, gainDb = 11.6f, bandCenterXsPx = emptyList(), emit = true)
        assertTrue(reenabledEvents.isEmpty)
    }

    @Test
    fun `StudioPaintHapticsDriver — re-enabling after a disabled window reports only the step since the prior sample, not a burst`() {
        val driver = StudioPaintHapticsDriver(dbStep = 1f, railDb = 12f)
        // Establish a baseline sample at 0.5dB.
        driver.onSample(xPx = 0f, gainDb = 0.5f, bandCenterXsPx = emptyList())
        // Disabled window: drag from 0.5dB straight to 11.6dB with emit=false
        // — this crosses 11 integer-dB detents (1..11) that must NOT be
        // reported now, and must NOT be reported later either.
        val disabledEvents = driver.onSample(xPx = 0f, gainDb = 11.6f, bandCenterXsPx = emptyList(), emit = false)
        assertTrue(disabledEvents.isEmpty)
        // Re-enable and take one more sample, landing on 12.6dB — only the
        // ONE step from 11.6 -> 12.6 (crossing the 12dB rail) should
        // appear; the 10 backlog crossings from the disabled window
        // (1dB..11dB) must NOT reappear as a burst.
        val reenabledEvents = driver.onSample(xPx = 0f, gainDb = 12.6f, bandCenterXsPx = emptyList(), emit = true)
        assertEquals(listOf(12f), reenabledEvents.detents.map { it.valueDb })
        assertTrue(reenabledEvents.detents.single().isRail)
    }
}
