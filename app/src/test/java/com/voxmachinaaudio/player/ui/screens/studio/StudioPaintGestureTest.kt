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

import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Tuning Studio Gate G1 (paint core) — proof artifacts for the pure,
 * Compose-free layer [studioPaintGesture] dispatches on: [OneEuroFilter],
 * [canvasYToGainDb] / [freqToCanvasX] (the y↔gain / freq↔x mappings, inverted
 * from `FrequencyResponseCurve`'s own render math), [sampleStrokeYAtX],
 * [paintStrokeToBands] (batched write, local-stroke x-extent, gain-only
 * field isolation), and [strokeExceedsTouchSlop]. The Composable gesture
 * owner itself is exercised only by inspection — this repo has no working
 * JVM Compose harness (`TuningStudioShellRoutingAndGuardsTest` KDoc
 * precedent, `RackFocusGuardTest`).
 */
class StudioPaintGestureTest {

    private fun band(freq: Float, gain: Float, enabled: Boolean = true) =
        BiquadBand(frequency = freq, gainDb = gain, q = 1.0f, type = FilterType.PEAK, enabled = enabled)

    // ---- OneEuroFilter — lag/smoothing behavior ----

    @Test
    fun `OneEuroFilter — first sample passes through unfiltered (bootstrap)`() {
        val filter = OneEuroFilter()
        assertEquals(10f, filter.filter(10f, 0L), 0.0001f)
    }

    @Test
    fun `OneEuroFilter — small motion tracks crisply at the 20 Hz min-cutoff (responsiveness feel fix)`() {
        val filter = OneEuroFilter()
        filter.filter(0f, 0L)
        // A tiny step sustained over a long, slow interval (100ms) — low
        // instantaneous velocity keeps the adaptive cutoff near minCutoff.
        // STUDIO_PAINT_ONE_EURO_MIN_CUTOFF_HZ was deliberately raised from
        // 1.0f to 20.0f (a feel fix: the old 1 Hz floor made even small,
        // deliberate strokes lag noticeably behind the finger). At 20 Hz
        // minCutoff, this same step tracks the raw 1.0 target crisply
        // (computed output ≈0.926) rather than lagging behind it.
        val filtered = filter.filter(1f, 100_000_000L)
        assertTrue(
            "Expected small motion to track crisply toward the raw 1.0 step under the 20 Hz " +
                "min-cutoff (responsiveness feel fix), got $filtered",
            filtered > 0.85f,
        )
    }

    @Test
    fun `OneEuroFilter — sustained fast motion lags by fewer step-equivalents than sustained slow motion`() {
        // Steady-state property of the adaptive filter: for a constant-velocity
        // ramp sampled at a FIXED rate, lag (target - filtered) grows sublinearly
        // with velocity (adaptiveCutoff rises with |velocity|, shrinking the
        // effective time-constant) — so lag NORMALIZED by per-step velocity
        // (i.e., "how many steps behind, in ramp-step-equivalents") shrinks as
        // sustained velocity increases. This is the actual "low lag at speed"
        // property the campaign brief asks for — NOT a same-step, different-dt
        // comparison (which instead measures how much wall-clock time elapsed
        // per call, a different and unrelated axis).
        fun rampLagInSteps(deltaPerStep: Float, steps: Int): Float {
            val filter = OneEuroFilter()
            var t = 0L
            var target = 0f
            var filtered = target
            repeat(steps) {
                target += deltaPerStep
                t += 16_000_000L // fixed ~60fps sample rate
                filtered = filter.filter(target, t)
            }
            return (target - filtered) / deltaPerStep
        }

        val slowLagSteps = rampLagInSteps(deltaPerStep = 0.05f, steps = 120)
        val fastLagSteps = rampLagInSteps(deltaPerStep = 2.0f, steps = 120)

        assertTrue(
            "Expected sustained fast motion to lag by FEWER step-equivalents than slow motion: " +
                "slowLagSteps=$slowLagSteps fastLagSteps=$fastLagSteps",
            fastLagSteps < slowLagSteps,
        )
    }

    @Test
    fun `OneEuroFilter — converges to a sustained constant value`() {
        val filter = OneEuroFilter()
        var result = filter.filter(0f, 0L)
        var t = 0L
        repeat(50) {
            t += 16_000_000L // ~60fps
            result = filter.filter(5f, t)
        }
        assertEquals(5f, result, 0.05f)
    }

    // ---- canvasYToGainDb — y→gain mapping incl. clamping ----

    @Test
    fun `canvasYToGainDb — center y maps to 0 dB`() {
        assertEquals(0f, canvasYToGainDb(50f, canvasHeightPx = 100f), 0.0001f)
    }

    @Test
    fun `canvasYToGainDb — top maps to +maxDb, bottom maps to -maxDb`() {
        assertEquals(12f, canvasYToGainDb(0f, canvasHeightPx = 100f, maxDb = 12f), 0.0001f)
        assertEquals(-12f, canvasYToGainDb(100f, canvasHeightPx = 100f, maxDb = 12f), 0.0001f)
    }

    @Test
    fun `canvasYToGainDb — clamps beyond-canvas y to the envelope`() {
        assertEquals(12f, canvasYToGainDb(-50f, canvasHeightPx = 100f, maxDb = 12f), 0.0001f)
        assertEquals(-12f, canvasYToGainDb(250f, canvasHeightPx = 100f, maxDb = 12f), 0.0001f)
    }

    @Test
    fun `canvasYToGainDb — zero-height canvas returns 0 rather than dividing by zero`() {
        assertEquals(0f, canvasYToGainDb(10f, canvasHeightPx = 0f), 0.0001f)
    }

    @Test
    fun `canvasYToGainDb — round-trips against FrequencyResponseCurve's own y formula`() {
        // Mirrors FrequencyResponseCurve.kt:158 exactly: y = h/2 - (db/maxDb) * (h/2).
        val h = 240f
        val maxDb = 12f
        for (db in listOf(-12f, -6f, -1f, 0f, 3.5f, 12f)) {
            val y = h / 2f - (db / maxDb) * (h / 2f)
            assertEquals(
                "round-trip failed for db=$db",
                db,
                canvasYToGainDb(y, h, maxDb),
                0.001f,
            )
        }
    }

    // ---- freqToCanvasX ----

    @Test
    fun `freqToCanvasX — minFreq maps to x=0, maxFreq maps to x=width`() {
        assertEquals(0f, freqToCanvasX(20f, 1000f, 20f, 20000f), 0.01f)
        assertEquals(1000f, freqToCanvasX(20000f, 1000f, 20f, 20000f), 0.01f)
    }

    @Test
    fun `freqToCanvasX — 1kHz on a 20-20000Hz decade axis lands past the midpoint`() {
        // log10(20)=1.301, log10(20000)=4.301, log10(1000)=3 -> frac = (3-1.301)/3 = 0.566
        val x = freqToCanvasX(1000f, 1000f, 20f, 20000f)
        assertTrue("Expected x in (500,650) for 1kHz, got $x", x in 500f..650f)
    }

    @Test
    fun `freqToCanvasX — clamps out-of-range frequency into the axis bounds`() {
        assertEquals(0f, freqToCanvasX(1f, 1000f, 20f, 20000f), 0.01f)
        assertEquals(1000f, freqToCanvasX(40000f, 1000f, 20f, 20000f), 0.01f)
    }

    // ---- sampleStrokeYAtX ----

    @Test
    fun `sampleStrokeYAtX — interpolates linearly between two bracketing points`() {
        val points = listOf(StrokeSample(0f, 0f), StrokeSample(100f, 100f))
        assertEquals(50f, sampleStrokeYAtX(points, 50f), 0.001f)
    }

    @Test
    fun `sampleStrokeYAtX — extends flat beyond the stroke's own extent`() {
        val points = listOf(StrokeSample(20f, 5f), StrokeSample(80f, 40f))
        assertEquals(5f, sampleStrokeYAtX(points, 0f), 0.001f)
        assertEquals(40f, sampleStrokeYAtX(points, 200f), 0.001f)
    }

    @Test
    fun `sampleStrokeYAtX — out-of-temporal-order points are sorted by x before interpolating`() {
        // A backward finger motion (right-to-left) still produces a coherent function-of-x.
        val points = listOf(StrokeSample(100f, 100f), StrokeSample(0f, 0f))
        assertEquals(50f, sampleStrokeYAtX(points, 50f), 0.001f)
    }

    // ---- sampleSortedStrokeYAtX — same contract as sampleStrokeYAtX, no internal sort ----

    @Test
    fun `sampleSortedStrokeYAtX — matches sampleStrokeYAtX on already-sorted input (interpolation)`() {
        val points = listOf(StrokeSample(0f, 0f), StrokeSample(100f, 100f))
        assertEquals(sampleStrokeYAtX(points, 50f), sampleSortedStrokeYAtX(points, 50f), 0.0001f)
    }

    @Test
    fun `sampleSortedStrokeYAtX — matches sampleStrokeYAtX endpoint extension`() {
        val points = listOf(StrokeSample(20f, 5f), StrokeSample(80f, 40f))
        assertEquals(sampleStrokeYAtX(points, 0f), sampleSortedStrokeYAtX(points, 0f), 0.0001f)
        assertEquals(sampleStrokeYAtX(points, 200f), sampleSortedStrokeYAtX(points, 200f), 0.0001f)
    }

    @Test
    fun `sampleSortedStrokeYAtX — exact-x hits return the exact point`() {
        val points = listOf(StrokeSample(0f, 5f), StrokeSample(50f, 25f), StrokeSample(100f, 100f))
        assertEquals(25f, sampleSortedStrokeYAtX(points, 50f), 0.0001f)
    }

    // ---- paintStrokeToBands — GRAPHIC fixed centers / PARAMETRIC live freq (collapsed) ----

    @Test
    fun `paintStrokeToBands — a stroke over a single band's x sets ONLY that band's gain`() {
        val bands = listOf(
            band(freq = 100f, gain = 0f),
            band(freq = 1000f, gain = 0f),
            band(freq = 10000f, gain = 0f),
        )
        val bandX = freqToCanvasX(1000f, 1000f)
        val points = listOf(StrokeSample(bandX, 0f)) // top of canvas -> +12dB
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)

        assertEquals(0f, result[0].gainDb, 0.001f) // untouched — outside stroke's single-point extent
        assertTrue("Expected the 1kHz band's gain to move toward +12dB, got ${result[1].gainDb}", result[1].gainDb > 10f)
        assertEquals(0f, result[2].gainDb, 0.001f) // untouched
        // Field isolation — everything but gainDb is byte-identical.
        assertEquals(bands[1].frequency, result[1].frequency, 0.001f)
        assertEquals(bands[1].q, result[1].q, 0.001f)
        assertEquals(bands[1].type, result[1].type)
    }

    @Test
    fun `paintStrokeToBands — local stroke leaves out-of-extent bands untouched (same instance)`() {
        val untouchedLow = band(freq = 50f, gain = 3f)
        val touched = band(freq = 1000f, gain = 0f)
        val untouchedHigh = band(freq = 15000f, gain = -2f)
        val bands = listOf(untouchedLow, touched, untouchedHigh)

        val strokeXAt1k = freqToCanvasX(1000f, 1000f)
        val points = listOf(
            StrokeSample(strokeXAt1k - 10f, 100f),
            StrokeSample(strokeXAt1k + 10f, 50f),
        )
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)

        // Untouched bands: SAME BiquadBand instance, not just equal values.
        assertSame(untouchedLow, result[0])
        assertSame(untouchedHigh, result[2])
        assertNotSame(touched, result[1])
    }

    @Test
    fun `paintStrokeToBands — a stroke crossing N bands updates all N in ONE call (emit-coalescing proof)`() {
        val bands = listOf(
            band(freq = 100f, gain = 0f),
            band(freq = 500f, gain = 0f),
            band(freq = 1000f, gain = 0f),
            band(freq = 5000f, gain = 0f),
        )
        // Stroke spans the whole axis at a fixed, non-center y (+6dB-ish).
        val points = listOf(StrokeSample(0f, 50f), StrokeSample(1000f, 50f))
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)

        // A SINGLE paintStrokeToBands call updated every one of the 4 bands —
        // the structural proof that a multi-band stroke needs exactly one
        // bands-list reassignment, never N per-band-writer calls.
        val expectedGain = canvasYToGainDb(50f, 200f)
        for (i in bands.indices) {
            assertEquals("band $i should have moved to the sampled gain", expectedGain, result[i].gainDb, 0.01f)
        }
        assertNotSame(bands, result)
    }

    @Test
    fun `paintStrokeToBands — disabled bands are never touched`() {
        val disabled = band(freq = 1000f, gain = 0f, enabled = false)
        val bands = listOf(disabled)
        val points = listOf(StrokeSample(freqToCanvasX(1000f, 1000f), 0f))
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertSame(disabled, result[0])
    }

    @Test
    fun `paintStrokeToBands — no-op stroke returns the SAME list reference (nothing changed)`() {
        val bands = listOf(band(freq = 100f, gain = 0f))
        // Stroke entirely off to the left of the only band's x position.
        val bandX = freqToCanvasX(100f, 1000f)
        val points = listOf(StrokeSample(bandX + 500f, 50f), StrokeSample(bandX + 600f, 50f))
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertSame(bands, result)
    }

    @Test
    fun `paintStrokeToBands — empty stroke or degenerate canvas returns bands unchanged`() {
        val bands = listOf(band(freq = 1000f, gain = 2f))
        assertSame(bands, paintStrokeToBands(bands, emptyList(), 1000f, 200f))
        assertSame(bands, paintStrokeToBands(bands, listOf(StrokeSample(0f, 0f)), 0f, 200f))
        assertSame(bands, paintStrokeToBands(bands, listOf(StrokeSample(0f, 0f)), 1000f, 0f))
    }

    @Test
    fun `paintStrokeToBands — parametric mode band at a non-ISO live frequency is sampled correctly`() {
        // Simulates a PARAMETRIC band whose frequency is user-editable and NOT one of the
        // fixed GRAPHIC ISO centers — same code path, no mode branching needed.
        val liveFreqBand = band(freq = 733f, gain = -4f)
        val bands = listOf(liveFreqBand)
        val bandX = freqToCanvasX(733f, 1000f)
        val points = listOf(StrokeSample(bandX, 200f)) // bottom -> -12dB
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertTrue(result[0].gainDb < -10f)
        assertEquals(733f, result[0].frequency, 0.001f) // frequency never touched
    }

    @Test
    fun `paintStrokeToBands — strokePointsSorted=true on a sorted list matches the default unsorted path (fast-path parity)`() {
        val bands = listOf(
            band(freq = 100f, gain = 0f),
            band(freq = 500f, gain = 0f),
            band(freq = 1000f, gain = 0f),
            band(freq = 5000f, gain = 0f),
        )
        // Already ascending by x — the shape StudioPaintStroke's TreeMap store hands in.
        val sortedPoints = listOf(
            StrokeSample(0f, 20f), StrokeSample(250f, 80f), StrokeSample(600f, 150f), StrokeSample(1000f, 50f),
        )
        val default = paintStrokeToBands(bands, sortedPoints, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        val fastPath = paintStrokeToBands(
            bands, sortedPoints, canvasWidthPx = 1000f, canvasHeightPx = 200f, strokePointsSorted = true,
        )
        for (i in bands.indices) {
            assertEquals("band $i gain should match between sorted and unsorted paths", default[i].gainDb, fastPath[i].gainDb, 0.0001f)
        }
    }

    // ---- gain deadband (STUDIO_PAINT_GAIN_DEADBAND_DB) — dwell/micro-tremor coalescing ----

    @Test
    fun `paintStrokeToBands — a sub-deadband gain change yields the SAME bands reference (no emit)`() {
        val startGain = 0f
        val bands = listOf(band(freq = 1000f, gain = startGain))
        val bandX = freqToCanvasX(1000f, 1000f)
        // Choose a y whose implied gain is just UNDER the deadband away from startGain.
        val targetGain = startGain + STUDIO_PAINT_GAIN_DEADBAND_DB * 0.5f
        val targetY = 100f - (targetGain / 12f) * 100f // invert canvasYToGainDb's h=200 formula
        val points = listOf(StrokeSample(bandX, targetY))
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertSame("A sub-deadband dwell sample must not re-record the bands list", bands, result)
    }

    @Test
    fun `paintStrokeToBands — a beyond-deadband gain change emits a new bands list`() {
        val startGain = 0f
        val bands = listOf(band(freq = 1000f, gain = startGain))
        val bandX = freqToCanvasX(1000f, 1000f)
        val targetGain = startGain + STUDIO_PAINT_GAIN_DEADBAND_DB * 3f
        val targetY = 100f - (targetGain / 12f) * 100f
        val points = listOf(StrokeSample(bandX, targetY))
        val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertNotSame("A beyond-deadband sample must re-record the bands list", bands, result)
        assertEquals(targetGain, result[0].gainDb, 0.05f)
    }

    @Test
    fun `paintStrokeToBands — cumulative slow drift past the deadband eventually emits (no missed edit)`() {
        // Simulate a slow, deliberate movement sampled at many sub-deadband
        // increments — each individual frame is a no-op, but the drift must
        // still be landed once it clears the deadband, never silently lost.
        var currentGain = 0f
        var bands = listOf(band(freq = 1000f, gain = currentGain))
        val bandX = freqToCanvasX(1000f, 1000f)
        var emitted = false
        var steps = 0
        val stepGain = STUDIO_PAINT_GAIN_DEADBAND_DB * 0.3f
        while (!emitted && steps < 50) {
            currentGain += stepGain
            val targetY = 100f - (currentGain / 12f) * 100f
            val points = listOf(StrokeSample(bandX, targetY))
            val result = paintStrokeToBands(bands, points, canvasWidthPx = 1000f, canvasHeightPx = 200f)
            if (result !== bands) {
                emitted = true
                assertEquals(currentGain, result[0].gainDb, 0.05f)
            }
            bands = result
            steps++
        }
        assertTrue("Expected cumulative drift to eventually clear the deadband and emit", emitted)
    }

    @Test
    fun `paintStrokeToBandsFromStore — a sub-deadband gain change yields the SAME bands reference (no emit)`() {
        val startGain = 0f
        val bands = listOf(band(freq = 1000f, gain = startGain))
        val bandX = freqToCanvasX(1000f, 1000f)
        val targetGain = startGain + STUDIO_PAINT_GAIN_DEADBAND_DB * 0.5f
        val targetY = 100f - (targetGain / 12f) * 100f
        // Bracket bandX with floor/ceil integer keys (flat at targetY) so the
        // TreeMap store's [minX, maxX] extent reliably contains bandX
        // regardless of which side Math.round would have landed on — a
        // single rounded-to-int key can otherwise sit just outside bandX's
        // float position and spuriously filter the band out via the
        // extent gate, independent of the deadband under test here.
        val store = java.util.TreeMap<Int, Float>()
        store[kotlin.math.floor(bandX).toInt()] = targetY
        store[kotlin.math.ceil(bandX).toInt()] = targetY
        val result = paintStrokeToBandsFromStore(bands, store, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertSame("A sub-deadband dwell sample must not re-record the bands list", bands, result)
    }

    @Test
    fun `paintStrokeToBandsFromStore — a beyond-deadband gain change emits a new bands list`() {
        val startGain = 0f
        val bands = listOf(band(freq = 1000f, gain = startGain))
        val bandX = freqToCanvasX(1000f, 1000f)
        val targetGain = startGain + STUDIO_PAINT_GAIN_DEADBAND_DB * 3f
        val targetY = 100f - (targetGain / 12f) * 100f
        val store = java.util.TreeMap<Int, Float>()
        store[kotlin.math.floor(bandX).toInt()] = targetY
        store[kotlin.math.ceil(bandX).toInt()] = targetY
        val result = paintStrokeToBandsFromStore(bands, store, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertNotSame("A beyond-deadband sample must re-record the bands list", bands, result)
        assertEquals(targetGain, result[0].gainDb, 0.05f)
    }

    // ---- sampleTreeMapYAtX / paintStrokeToBandsFromStore — TreeMap-direct hot path parity ----

    @Test
    fun `sampleTreeMapYAtX — matches sampleSortedStrokeYAtX on identical integer-keyed points`() {
        val store = java.util.TreeMap<Int, Float>()
        store[0] = 5f
        store[50] = 25f
        store[100] = 100f
        val sortedPoints = listOf(StrokeSample(0f, 5f), StrokeSample(50f, 25f), StrokeSample(100f, 100f))

        for (x in listOf(-10f, 0f, 10f, 25f, 50f, 50.001f, 75f, 99.9f, 100f, 150f)) {
            assertEquals(
                "sampleTreeMapYAtX diverged from sampleSortedStrokeYAtX at x=$x",
                sampleSortedStrokeYAtX(sortedPoints, x),
                sampleTreeMapYAtX(store, x),
                0.0001f,
            )
        }
    }

    @Test
    fun `sampleTreeMapYAtX — single-entry store returns that entry's y everywhere`() {
        val store = java.util.TreeMap<Int, Float>()
        store[42] = 7f
        assertEquals(7f, sampleTreeMapYAtX(store, -100f), 0.0001f)
        assertEquals(7f, sampleTreeMapYAtX(store, 42f), 0.0001f)
        assertEquals(7f, sampleTreeMapYAtX(store, 500f), 0.0001f)
    }

    @Test
    fun `sampleTreeMapYAtX — empty store returns 0`() {
        assertEquals(0f, sampleTreeMapYAtX(java.util.TreeMap(), 10f), 0.0001f)
    }

    @Test
    fun `paintStrokeToBandsFromStore — matches paintStrokeToBands on an equivalent sorted point list`() {
        val bands = listOf(
            band(freq = 100f, gain = 0f),
            band(freq = 500f, gain = 0f),
            band(freq = 1000f, gain = 0f),
            band(freq = 5000f, gain = 0f),
        )
        val store = java.util.TreeMap<Int, Float>()
        store[0] = 20f
        store[250] = 80f
        store[600] = 150f
        store[1000] = 50f
        val sortedPoints = store.map { (x, y) -> StrokeSample(x.toFloat(), y) }

        val viaList = paintStrokeToBands(
            bands, sortedPoints, canvasWidthPx = 1000f, canvasHeightPx = 200f, strokePointsSorted = true,
        )
        val viaStore = paintStrokeToBandsFromStore(bands, store, canvasWidthPx = 1000f, canvasHeightPx = 200f)

        for (i in bands.indices) {
            assertEquals(
                "band $i gain should match between the List-based and TreeMap-direct paths",
                viaList[i].gainDb, viaStore[i].gainDb, 0.0001f,
            )
        }
    }

    @Test
    fun `paintStrokeToBandsFromStore — empty store or degenerate canvas returns bands unchanged`() {
        val bands = listOf(band(freq = 1000f, gain = 2f))
        val store = java.util.TreeMap<Int, Float>()
        assertSame(bands, paintStrokeToBandsFromStore(bands, store, 1000f, 200f))
        store[0] = 0f
        assertSame(bands, paintStrokeToBandsFromStore(bands, store, 0f, 200f))
        assertSame(bands, paintStrokeToBandsFromStore(bands, store, 1000f, 0f))
    }

    // ---- paintStrokeToBandsFromStore — plain store interpolation (grab handling moved to StudioPaintStroke.paint) ----

    @Test
    fun `paintStrokeToBandsFromStore — samples purely from the store, no direct-manipulation override`() {
        // paintStrokeToBandsFromStore no longer accepts a current-sample
        // override (fix-pass 2 below) — it is unconditionally pure store
        // interpolation. The grab/snap behavior now lives entirely in
        // StudioPaintStroke.paint, which writes the grab INTO the store
        // before calling this function — see the StudioPaintStroke tests
        // below for the snap+persist proof.
        val band1k = band(freq = 1000f, gain = 0f)
        val bands = listOf(band1k)
        val bandX = freqToCanvasX(1000f, 1000f)

        val store = java.util.TreeMap<Int, Float>()
        val nearbyGain = 4f
        val nearbyY = 100f - (nearbyGain / 12f) * 100f
        store[(bandX - 8f).toInt()] = nearbyY
        store[(bandX + 8f).toInt()] = nearbyY

        val result = paintStrokeToBandsFromStore(bands, store, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertEquals(nearbyGain, result[0].gainDb, 0.05f)
    }

    // ---- StudioPaintStroke#paint — direct-manipulation grab, now PERSISTED into the store (fix-pass 2) ----

    @Test
    fun `StudioPaintStroke#paint — grabbing a band PERSISTS the grab, moving away does NOT revert it (Regent repro)`() {
        // Regent field report, fix-pass 2: "when you move away from the band,
        // it snaps back to where it was." Root cause: fix-pass 1's direct-grab
        // set the nearest band's gain for the CURRENT frame only, never
        // recording it in the stroke's TreeMap store — so once a DIFFERENT
        // band became "nearest," the grabbed band was re-derived from
        // sampleTreeMapYAtX(store, bandX), which never learned about the
        // grab, and it reverted to its pre-grab value. This is the direct
        // proof that the grab is now written into the store at the band's
        // own x-column and therefore survives the finger moving away.
        val stroke = StudioPaintStroke()
        val startGainBand1 = -6f
        val band1 = band(freq = 200f, gain = startGainBand1)
        val band2 = band(freq = 8000f, gain = 0f)
        val bands = listOf(band1, band2)
        val band1X = freqToCanvasX(200f, 1000f)
        val band2X = freqToCanvasX(8000f, 1000f)

        // Grab band1: finger lands (with a large dt so the 1-Euro filter
        // passes the raw sample through nearly unchanged) exactly at band1's x.
        stroke.addRawPoint(band1X, 100f, 0L)
        val grabSample = stroke.addRawPoint(band1X, 100f, 5_000_000_000L)
        val grabbedGain = canvasYToGainDb(grabSample.yPx, 200f)
        val afterGrab = stroke.paint(
            bands, canvasWidthPx = 1000f, canvasHeightPx = 200f,
            currentSampleXPx = grabSample.xPx, currentSampleYPx = grabSample.yPx,
        )
        assertEquals(
            "Expected band1 to snap to the grabbed gain on the grab frame",
            grabbedGain, afterGrab[0].gainDb, 0.05f,
        )

        // Move the finger AWAY — band2 is now nearest. Feed a sample there
        // and paint again.
        val moveSample = stroke.addRawPoint(band2X, 190f, 10_000_000_000L)
        val afterMove = stroke.paint(
            afterGrab, canvasWidthPx = 1000f, canvasHeightPx = 200f,
            currentSampleXPx = moveSample.xPx, currentSampleYPx = moveSample.yPx,
        )

        // THE FIX: band1 must STILL hold the grabbed gain, not revert to
        // startGainBand1 (the old bug) nor drift toward some interpolated
        // blend with band2's new sample.
        assertEquals(
            "band1 must remain at the grabbed gain after the finger moves to a different band " +
                "(the exact Regent repro: 'when you move away from the band, it snaps back')",
            grabbedGain, afterMove[0].gainDb, 0.05f,
        )
        assertTrue(
            "band1's persisted gain must not have reverted toward its pre-grab value",
            abs(afterMove[0].gainDb - startGainBand1) > 1f,
        )
    }

    @Test
    fun `StudioPaintStroke#paint — sweep across bands sets each and each one PERSISTS`() {
        // "Sweep still works": sweeping across multiple bands sets each to
        // the finger's y as it passes, and each stays put (persisted) rather
        // than being re-derived and reverting once the finger moves on.
        val stroke = StudioPaintStroke()
        val band1 = band(freq = 100f, gain = 0f)
        val band2 = band(freq = 1000f, gain = 0f)
        val band3 = band(freq = 10000f, gain = 0f)
        var bands = listOf(band1, band2, band3)

        val x1 = freqToCanvasX(100f, 1000f)
        val x2 = freqToCanvasX(1000f, 1000f)
        val x3 = freqToCanvasX(10000f, 1000f)

        var t = 0L
        fun sweepTo(x: Float, y: Float): List<BiquadBand> {
            t += 5_000_000_000L // large dt -> 1-Euro passes through nearly unchanged
            val sample = stroke.addRawPoint(x, y, t)
            bands = stroke.paint(
                bands, canvasWidthPx = 1000f, canvasHeightPx = 200f,
                currentSampleXPx = sample.xPx, currentSampleYPx = sample.yPx,
            )
            return bands
        }

        sweepTo(x1, 20f) // band1 -> high gain
        sweepTo(x2, 100f) // band2 -> ~0 gain
        val afterSweep = sweepTo(x3, 180f) // band3 -> low gain

        val gain1 = canvasYToGainDb(20f, 200f)
        val gain2 = canvasYToGainDb(100f, 200f)
        val gain3 = canvasYToGainDb(180f, 200f)

        assertEquals("band1 should have persisted its swept-past gain", gain1, afterSweep[0].gainDb, 0.5f)
        assertEquals("band2 should have persisted its swept-past gain", gain2, afterSweep[1].gainDb, 0.5f)
        assertEquals("band3 should hold the finger's current gain", gain3, afterSweep[2].gainDb, 0.05f)
    }

    @Test
    fun `StudioPaintStroke#paint — threading the current filtered sample snaps the grabbed band (integration)`() {
        val stroke = StudioPaintStroke()
        val bands = listOf(band(freq = 1000f, gain = -3f))
        val bandX = freqToCanvasX(1000f, 1000f)

        // Wiggle near the band's x, ending exactly at bandX with a distinct target y.
        stroke.addRawPoint(bandX - 5f, 0f, 0L)
        stroke.addRawPoint(bandX + 5f, 190f, 5_000_000_000L) // large dt -> filter nearly passes through
        val current = stroke.addRawPoint(bandX, 0f, 10_000_000_000L)

        val snapped = stroke.paint(
            bands, canvasWidthPx = 1000f, canvasHeightPx = 200f,
            currentSampleXPx = current.xPx, currentSampleYPx = current.yPx,
        )
        val unsnapped = stroke.paint(bands, canvasWidthPx = 1000f, canvasHeightPx = 200f)

        assertEquals(
            "Threading the current sample should snap the band to canvasYToGainDb(current.yPx)",
            canvasYToGainDb(current.yPx, 200f), snapped[0].gainDb, 0.05f,
        )
        // The no-current-sample call now re-samples the STORE (which the
        // grab above just wrote into) rather than a separate override path —
        // it should still land on the grabbed value (persisted), not merely
        // "some in-envelope number."
        assertEquals(
            "A no-current-sample call must read back the persisted grab from the store",
            canvasYToGainDb(current.yPx, 200f), unsnapped[0].gainDb, 0.05f,
        )
    }

    // ---- strokeExceedsTouchSlop ----

    @Test
    fun `strokeExceedsTouchSlop — below or at slop is false, beyond is true`() {
        assertFalse(strokeExceedsTouchSlop(5f, 8f))
        assertFalse(strokeExceedsTouchSlop(8f, 8f))
        assertTrue(strokeExceedsTouchSlop(9f, 8f))
    }

    // ---- StudioPaintStroke — the per-stroke accumulator (1-Euro + sampling wired together) ----

    @Test
    fun `StudioPaintStroke — filters raw points before they reach paintStrokeToBands`() {
        val stroke = StudioPaintStroke()
        val bands = listOf(band(freq = 1000f, gain = 0f))
        val bandX = freqToCanvasX(1000f, 1000f)

        // First point seeds the filter (passes through), single point can't
        // yet span an x-extent around bandX in a meaningful way, so add two
        // points bracketing bandX.
        stroke.addRawPoint(bandX - 50f, 0f, 0L)
        stroke.addRawPoint(bandX + 50f, 100f, 16_000_000L)

        val result = stroke.paint(bands, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        // Two DISTINCT x-columns (bandX-50, bandX+50) -> 2 store entries. This
        // no longer means "one entry per addRawPoint call" in general — see
        // the bounding regression test below, where thousands of calls over a
        // narrow x-range collapse to a handful of columns.
        assertEquals(2, stroke.pointCount())
        // Somewhere between the two sampled y's worth of gain — proves the
        // pipeline (filter -> record -> sample -> map) is wired end-to-end.
        assertTrue(abs(result[0].gainDb) <= 12f)
    }

    @Test
    fun `StudioPaintStroke — pointCount stays bounded on a long dwelling, backtracking stroke (regression)`() {
        // Regent field report: "wandering back over previous bands and
        // dwelling, without lifting the finger, makes it very unresponsive."
        // Root cause was an unbounded points list growing 1:1 with drag
        // callbacks. Simulate exactly that: thousands of samples jittering
        // within a narrow ~30px x-range, plus several full back-and-forth
        // sweeps across a wider span — a stroke duration/callback-count that
        // would have produced thousands of unbounded list entries pre-fix.
        val stroke = StudioPaintStroke()
        var t = 0L
        val narrowBaseX = 500f
        var callCount = 0

        fun dwellAndSweepBlock() {
            // ~2000 calls oscillating within a 30px column band — dwelling.
            repeat(2000) { i ->
                val jitterX = narrowBaseX + (i % 30)
                val y = 50f + (i % 40)
                t += 1_000_000L
                stroke.addRawPoint(jitterX, y, t)
                callCount++
            }
            // A few full back-and-forth sweeps across a wider 400px span — backtracking.
            repeat(4) { sweep ->
                val xs = if (sweep % 2 == 0) (0..400 step 2) else (400 downTo 0 step 2)
                for (x in xs) {
                    t += 1_000_000L
                    stroke.addRawPoint(x.toFloat(), 60f, t)
                    callCount++
                }
            }
        }

        dwellAndSweepBlock()
        val pointCountAfterFirstBlock = stroke.pointCount()
        val callCountAfterFirstBlock = callCount

        // The direct regression proof: repeating the IDENTICAL dwell+sweep
        // motion a second time (never lifting the finger) revisits the same
        // x-columns rather than appending ~2804 more entries — pre-fix, this
        // second block would have doubled pointCount() (unbounded list,
        // 1 entry per call); post-fix it should barely move, because every
        // x-column it touches was already recorded in the first block.
        dwellAndSweepBlock()

        assertTrue(
            "Expected pointCount() to stay essentially flat on a repeated identical stroke motion " +
                "(first block=$pointCountAfterFirstBlock, after repeat=${stroke.pointCount()}, " +
                "total addRawPoint calls=$callCount) — an unbounded store would have grown by " +
                "roughly another ${callCount - callCountAfterFirstBlock} entries",
            stroke.pointCount() <= pointCountAfterFirstBlock + 20,
        )
        // Sanity: bounded well below the total call count either way (proves
        // the store is columns-bounded, not merely "grew slower").
        assertTrue(
            "Expected pointCount() (${stroke.pointCount()}) to stay far below total addRawPoint " +
                "calls ($callCount) — the whole point of x-quantization",
            stroke.pointCount() < callCount / 4,
        )
    }

    @Test
    fun `StudioPaintStroke — revisiting the same x-column overwrites its y (last-write-wins backtrack)`() {
        val stroke = StudioPaintStroke()
        var t = 0L

        // Converge the 1-Euro-filtered x tightly onto `targetX` using a FEW
        // LARGE-dt reps rather than many small-dt reps. OneEuroFilter.filter's
        // recurrence `filtered_{k+1} = alpha*target + (1-alpha)*filtered_k`
        // means the residual `target - filtered_k` shrinks GEOMETRICALLY by
        // exactly `(1 - alpha)` every rep for a FIXED target — and large dt
        // (~5s) pushes `alpha` toward 1 (`tau/dt` shrinks — see
        // OneEuroFilter.alpha), so `(1 - alpha)` is small (~0.03) and 4 reps
        // collapses even a 600px jump to sub-0.02px residual. This converges
        // in ~1-2 intermediate x-columns rather than the dozens a small,
        // 16ms-dt "settle" would touch mid-ramp (rejected design — that
        // produced 10+ spurious columns and made the exact target column
        // untestable).
        fun convergeTo(targetX: Float, y: Float, reps: Int = 4) {
            repeat(reps) {
                t += 5_000_000_000L
                stroke.addRawPoint(targetX, y, t)
            }
        }

        // Two far-apart anchors — wide enough that the few-px transitional
        // residue from convergence never threatens the [minX, maxX] extent
        // check or collides with the other anchor's column.
        stroke.addRawPoint(200f, 0f, 0L) // bootstrap: left anchor, EXACT 200.0, y = 0 (canvas top)
        convergeTo(800f, 0f) // right anchor, converges to ~800, y = 0 (canvas top)
        val countAfterTwoAnchors = stroke.pointCount()

        // A band sampled close to the LEFT anchor (x=250, well inside [200,
        // ~800] but weighted heavily toward the left anchor) — this is what
        // makes the left anchor's y dominate the interpolated sample, so a
        // change to ONLY the left anchor's y is clearly visible in the
        // sampled gain.
        val freqForX = { x: Float, w: Float ->
            // Inverse of freqToCanvasX on the default 20-20000Hz axis.
            val logMin = kotlin.math.log10(20f)
            val logMax = kotlin.math.log10(20000f)
            Math.pow(10.0, (logMin + (x / w) * (logMax - logMin)).toDouble()).toFloat()
        }
        val bands = listOf(band(freq = freqForX(250f, 1000f), gain = 0f))

        // Both anchors are currently at canvas y=0 (top) -> the sample near
        // the left anchor is also near-top -> a high positive gain.
        val highResult = stroke.paint(bands, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertTrue("Expected near-top y to paint a high positive gain, got ${highResult[0].gainDb}", highResult[0].gainDb > 10f)

        // Backtrack: revisit the LEFT anchor's x-column at the BOTTOM of the
        // canvas (y=200) — the intuitive backtrack behavior is that the
        // finger's CURRENT position at that column wins, not the first pass.
        // The RIGHT anchor is left untouched at y=0.
        convergeTo(200f, 200f)

        // The convergence touches at most a couple of NEW transitional
        // columns on the way back (never one per call) — nowhere near
        // growing 1:1 with the reps, and it re-converges onto the SAME left
        // anchor column the bootstrap call established, overwriting its y.
        assertTrue(
            "Expected the revisit convergence to add only a few transitional columns, " +
                "not grow with call count (before=$countAfterTwoAnchors, after=${stroke.pointCount()})",
            stroke.pointCount() <= countAfterTwoAnchors + 3,
        )

        val lowResult = stroke.paint(bands, canvasWidthPx = 1000f, canvasHeightPx = 200f)
        assertTrue(
            "Expected the revisited (y=200, bottom of canvas) left-anchor pass to pull the " +
                "near-left-anchor sampled gain DOWN from ${highResult[0].gainDb}, got ${lowResult[0].gainDb}",
            lowResult[0].gainDb < highResult[0].gainDb - 5f,
        )
    }
}
