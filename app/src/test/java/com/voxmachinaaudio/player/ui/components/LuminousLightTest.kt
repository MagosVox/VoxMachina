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

import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Rite of the Luminous Immersion, G4a (K7, K8, K9, K11) -- the pure part of the effect stack (`LuminousLight.kt`):
 * ballistics, exposure, full scale, the palette, the strands and trails, the companion of the point history, and the
 * light's per-frame update. Virtual time throughout; the shape is a fixed fake so every figure is hand-checkable.
 *
 * TA2: the thread follows the music with a 12 ms attack and a 450 ms release; a full-scale code lights the ring and a
 * loud float does not; DSD lights no ring and does not bend the colour; trails fade exactly and never reach across an
 * epoch; a pause settles the picture flat. TA3: K7, K8, K9, K11, L8, L10. NOT covered: any pixel, and the wiring from the
 * ring's frames (`LuminousStageLookTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousLightTest {

    private val dt = 1f / 60f

    @After
    fun releaseRings() = TrailRingTestSupport.releaseAll()

    /** x over 0..100, the axis at y = 50, full scale 40 high everywhere, a ribbon floor of 0.5. */
    private object FlatShape : StageGeometry {
        override val boreArea = 1000f
        override val vanishX = 50f
        override val vanishY = 20f
        override val density = 1f
        override fun x(u: Float) = u * 100f
        override fun centreY(u: Float) = 50f
        override fun half(u: Float) = 40f
        override fun ribbonFloor(h: Float) = 0.5f
    }

    private class Bench {
        val history = LuminousPointHistory()
        val light = LuminousLight()
        val ring = TrailRingTestSupport.ring()

        fun point(min: Float, max: Float, sideSq: Float = 0f, frames: Int = 6, zc: Int = 0, fs: Int = 0, pcm: Boolean = true) {
            history.append((history.size + 1) * 6L, min, max, sideSq, frames, zc, fs, pcm)
        }

        fun fullScaleHit() = point(-0.2f, 0.2f, fs = 1)

        fun fill(n: Int, min: Float, max: Float, pcm: Boolean = true, zc: Int = 0, sideSq: Float = 0f) = repeat(n) { point(min, max, sideSq = sideSq, zc = zc, pcm = pcm) }

        fun update(dt: Float, live: Boolean = true, playing: Boolean = true, started: Boolean = true) =
            light.update(dt, live, playing, started, history, history.size, 48_000L, FlatShape, 1000f, ring)

        fun run(frames: Int, dt: Float = 1f / 60f, live: Boolean = true, playing: Boolean = true, started: Boolean = true) = repeat(frames) { update(dt, live, playing, started) }
    }

    // ---- the folded history ----

    /**
     * TA1 (K8, V9): the additive fields live IN `LuminousPointHistory` (G4b folded the parallel companion in): one head and
     *   one size serve all eight, so append, trim, wrap and clear keep every field index-aligned (the point's identity is
     *   encoded in the end stamp and every other field is a function of it); at a small capacity the wrap drops the same
     *   oldest for all eight; a clear empties all; the default capacity is the ring's own figure.
     */
    @Test
    fun theFoldedHistoryKeepsEveryFieldAligned() {
        assertEquals(LuminousPointHistory.DEFAULT_CAPACITY, LuminousRingFormat.RING_CAPACITY)
        fun check(h: LuminousPointHistory, why: String) {
            for (k in 0 until h.size) {
                val id = (h.endAt(k) / 10L).toInt()
                assertEquals("$why: min at $k", -id.toFloat(), h.minAt(k), 0f)
                assertEquals("$why: max at $k", id.toFloat(), h.maxAt(k), 0f)
                assertEquals("$why: frames at $k", 100 + id, h.framesAt(k))
                assertEquals("$why: side at $k", id.toFloat(), h.sideSqAt(k), 0f)
                assertEquals("$why: zc at $k", id % 7, h.zeroCrossAt(k))
                assertEquals("$why: fs at $k", id % 4, h.fullScaleAt(k))
                assertEquals("$why: pcm at $k", id % 2 == 0, h.isPcmAt(k))
            }
        }
        fun add(h: LuminousPointHistory, id: Int) =
            h.append(id * 10L, -id.toFloat(), id.toFloat(), id.toFloat(), 100 + id, id % 7, id % 4, id % 2 == 0)
        val h = LuminousPointHistory(64)
        for (id in 1..40) add(h, id)
        check(h, "filled")
        h.trimToWindow(30 * 10.0, 12)
        check(h, "trimmed")
        assertEquals(40 - 18, h.size)
        for (id in 41..200) add(h, id)
        assertEquals("wraps at capacity", 64, h.size)
        check(h, "wrapped")
        assertEquals(137, (h.endAt(0) / 10L).toInt())
        h.clear()
        assertEquals(0, h.size)
        for (id in 1..5) add(h, id)
        check(h, "after a clear")
        assertEquals(5, h.size)
    }

    // ---- R75: the DSD display gain; R76: DSD brightness ----

    /** A history of [n] identical points of one kind: [pcm] false is DSD. sideSq is sideRms^2 * frames. */
    private fun history(n: Int, min: Float, max: Float, pcm: Boolean, sideRms: Float = 0f, frames: Int = 6): LuminousPointHistory {
        val h = LuminousPointHistory()
        repeat(n) { i -> h.append((i + 1) * frames.toLong(), min, max, sideRms * sideRms * frames, frames, 0, 0, pcm) }
        return h
    }

    /**
     * TA1 (R75, E7, E6): the display gain of a DSD point is the square root of two, at the one door (loadWindow), keyed on the point's
     *   own kind. Constant points -0.25..0.4 with a side deviation of 0.1: as DSD the strand's band is -0.25 g..0.4 g (g = 1.41421356):
     *   hi = 50 - 0.4 g * 40, lo = 50 + 0.25 g * 40, the returned peak is 0.4 g, the ribbon half-thickness is 0.1 g * 40 * 2.2 + 0.5 (the
     *   side RMS scaled by the same gain); the same numbers as PCM are exactly what they were (hi 34, lo 60, peak 0.4, thickness 9.3). A
     *   history mixed by index (the first 84 points PCM, the rest DSD) scales only its DSD points.
     * TA2: SACD's quiet reference level draws at a height worth seeing; nothing about PCM moved.
     * TA3: R75 (named constant DSD_DISPLAY_GAIN), E6, E7.
     */
    @Test
    fun dsdPointsAreDrawnAtTheSquareRootOfTwoGainAndPcmIsUntouched() {
        val g = LuminousStrands.DSD_DISPLAY_GAIN
        assertEquals(1.41421356f, g, 1e-6f)
        val dsd = LuminousStrands()
        val peak = dsd.loadPresent(history(168, -0.25f, 0.4f, pcm = false, sideRms = 0.1f), 167, FlatShape)
        assertEquals(0.4f * g, peak, 1e-5f)
        assertEquals(50f - 0.4f * g * 40f, dsd.hi[84], 1e-3f)
        assertEquals(50f + 0.25f * g * 40f, dsd.lo[84], 1e-3f)
        assertEquals("the side RMS is scaled by the same gain", 0.1f * g * 40f * 2.2f + 0.5f, dsd.t[84], 1e-3f)
        val pcm = LuminousStrands()
        val pp = pcm.loadPresent(history(168, -0.25f, 0.4f, pcm = true, sideRms = 0.1f), 167, FlatShape)
        assertEquals(0.4f, pp, 0f)
        assertEquals(34f, pcm.hi[84], 1e-4f)
        assertEquals(60f, pcm.lo[84], 1e-4f)
        assertEquals(9.3f, pcm.t[84], 1e-3f)

        val mixed = LuminousPointHistory()
        repeat(168) { i -> mixed.append((i + 1) * 6L, -0.25f, 0.25f, 0f, 6, 0, 0, i < 84) }
        val m = LuminousStrands()
        m.loadPresent(mixed, 167, FlatShape)
        assertEquals("a PCM point keeps its height", 50f - 0.25f * 40f, m.hi[10], 1e-4f)
        assertEquals("a DSD point is gained", 50f - 0.25f * g * 40f, m.hi[150], 1e-3f)
    }

    /**
     * TA1 (R75, E7): the gain comes BEFORE the clamp and the +-1 clamp still bounds every drawn value, and NaN still reads 0. DSD points of
     *   -0.9..0.8 draw at exactly -1..+1 (hi 10, lo 90, peak 1); SACD's permitted maximum 0.70710678 reaches full height (hi 10 within 1e-3,
     *   not beyond it); an infinity clamps to the same; a NaN min reads 0 and the other extreme is gained (0.5 g); both NaN draw the axis
     *   (hi = lo = 50, peak 0); a NaN side energy reads 0 (the ribbon floor 0.5). PCM NaN reads 0 as before.
     * TA2: nothing draws beyond the frame, and one bad number cannot freeze the picture.
     * TA3: E7.
     */
    @Test
    fun theGainIsClampedAtOneAndNanStillReadsZero() {
        val g = LuminousStrands.DSD_DISPLAY_GAIN
        val clampS = LuminousStrands()
        assertEquals(1f, clampS.loadPresent(history(168, -0.9f, 0.8f, pcm = false), 167, FlatShape), 0f)
        assertEquals(10f, clampS.hi[5], 1e-4f)
        assertEquals(90f, clampS.lo[5], 1e-4f)
        val sacd = LuminousStrands()
        assertEquals(1f, sacd.loadPresent(history(168, -0.70710678f, 0.70710678f, pcm = false), 167, FlatShape), 1e-5f)
        assertEquals(10f, sacd.hi[5], 1e-3f)
        assertEquals(90f, sacd.lo[5], 1e-3f)
        val inf = LuminousStrands()
        assertEquals(1f, inf.loadPresent(history(168, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, pcm = false), 167, FlatShape), 0f)

        val halfNan = LuminousStrands()
        val pk = halfNan.loadPresent(history(168, Float.NaN, 0.5f, pcm = false), 167, FlatShape)
        assertEquals("a NaN min reads 0 (the axis)", 50f, halfNan.lo[5], 0f)
        assertEquals(50f - 0.5f * g * 40f, halfNan.hi[5], 1e-3f)
        assertEquals(0.5f * g, pk, 1e-5f)
        val bothNan = LuminousStrands()
        assertEquals(0f, bothNan.loadPresent(history(168, Float.NaN, Float.NaN, pcm = false), 167, FlatShape), 0f)
        assertEquals(50f, bothNan.hi[5], 0f)
        assertEquals(50f, bothNan.lo[5], 0f)
        val pcmNan = LuminousStrands()
        assertEquals(0f, pcmNan.loadPresent(history(168, Float.NaN, Float.NaN, pcm = true), 167, FlatShape), 0f)
        val sideNan = LuminousStrands()
        val h = LuminousPointHistory()
        repeat(168) { i -> h.append((i + 1) * 6L, -0.1f, 0.1f, Float.NaN, 6, 0, 0, false) }
        sideNan.loadPresent(h, 167, FlatShape)
        assertEquals("a NaN side energy reads 0: the ribbon floor", 0.5f, sideNan.t[80], 1e-6f)
    }

    /**
     * TA1 (R76, E8): DSD points drive the colour's brightness as PCM points do. Histories of 168 points of 11 stamps (a DSD64 native point:
     *   11 words) with one crossing in every fourth point (42 in all), read at the word rate 88 200 a second: the rate is
     *   0.5 * (42 / (168 * 11)) * 88200 = 1000 Hz and the centroid (ln 1000 - ln 250) / (ln 5000 - ln 250) = 0.4627; after five seconds of
     *   frames the warmth is there, for DSD and for PCM alike. A DSD history with one crossing in EVERY point reads 4009 Hz and the warmth is
     *   higher (0.925); one with no crossings holds the warmth at its 0.2 start. A DSD point carrying full-scale bits never raises the ring
     *   (the full-scale test stays PCM-only), while the same bit on a PCM point does.
     * TA2: a bright DSD track reads brighter than a dark one; DSD no longer holds the last PCM colour.
     * TA3: R76, E8; units: framesAt in words and stampsPerSecond in words a second.
     */
    @Test
    fun dsdCrossingsDriveTheBrightnessLikePcm_AndNoFullScaleRingRisesForDsd() {
        fun warmth(pcm: Boolean, every: Int, fs: Int = 0): Pair<Float, Float> {
            val b = Bench()
            repeat(168) { i -> b.history.append((i + 1) * 11L, -0.3f, 0.3f, 0f, 11, if (every > 0 && i % every == 0) 1 else 0, fs, pcm) }
            repeat(300) { b.light.update(1f / 60f, true, true, true, b.history, b.history.size, 88_200L, FlatShape, 1000f, b.ring) }
            return b.light.ballistics.warmth to b.light.fullScale.flash
        }
        val centroid = { f: Double -> ((ln(f) - ln(250.0)) / (ln(5000.0) - ln(250.0))).toFloat() }
        val dsd1k = warmth(pcm = false, every = 4).first
        val pcm1k = warmth(pcm = true, every = 4).first
        assertEquals(centroid(1000.0), dsd1k, 0.01f)
        assertEquals("DSD and PCM read alike", pcm1k, dsd1k, 0.005f)
        val dsd4k = warmth(pcm = false, every = 1).first
        assertEquals(centroid(0.5 * (1.0 / 11.0) * 88200.0), dsd4k, 0.01f)
        assertTrue("brighter than the 1 kHz track: $dsd4k vs $dsd1k", dsd4k > dsd1k + 0.3f)
        assertEquals("no crossings: the colour holds", 0.2f, warmth(pcm = false, every = 0).first, 0.001f)
        assertEquals("DSD never lights the full-scale ring even if bits were present", 0f, warmth(pcm = false, every = 4, fs = 1).second, 0f)
        assertTrue("while PCM with the same bit does", warmth(pcm = true, every = 4, fs = 1).second > 0.5f)
    }

    // ---- ballistics ----

    /**
     * TA1 (K9): attack 12 ms: with the peak held at 1, after 12 ms (twelve steps of 1 ms) the level is 1 - e^-1 = 0.632;
     *   release 450 ms: from 1, after 450 ms with the peak 0 it is e^-1 = 0.368; the release is the slower (after 12 ms
     *   of release the level is still 0.974); `lv` is `min(1, level * 1.6)`; the warmth follows the centroid with tau
     *   0.6 s (0.2 toward 1 over 0.6 s: 0.706); the glow lags the level.
     */
    @Test
    fun theBallisticsAreTwelveMillisecondsAndFourHundredFiftyMilliseconds() {
        assertEquals(0.012f, LuminousBallistics.ATTACK_S, 0f)
        assertEquals(0.45f, LuminousBallistics.RELEASE_S, 0f)
        val b = LuminousBallistics()
        repeat(12) { b.step(0.001f, 1f, 0.2f) }
        assertEquals(1f - exp(-1f), b.level, 0.002f)
        assertTrue("the glow lags the level", b.glow < b.level)
        repeat(2000) { b.step(0.001f, 1f, 0.2f) }
        assertEquals(1f, b.level, 0.001f)
        assertEquals(1f, b.lv, 0f)
        repeat(12) { b.step(0.001f, 0f, 0.2f) }
        assertEquals(exp(-0.012f / 0.45f), b.level, 0.002f)
        assertTrue(b.level > 0.97f)
        val c = LuminousBallistics()
        repeat(2000) { c.step(0.001f, 1f, 0.2f) }
        repeat(450) { c.step(0.001f, 0f, 0.2f) }
        assertEquals(exp(-1f), c.level, 0.004f)

        val d = LuminousBallistics()
        repeat(600) { d.step(0.001f, 0f, 1f) }
        assertEquals(0.2f + 0.8f * (1f - exp(-1f)), d.warmth, 0.003f)
        val half = LuminousBallistics()
        repeat(100) { half.step(0.001f, 0.25f, 0.2f) }
        assertEquals("lv has headroom: level * 1.6", half.level * 1.6f, half.lv, 1e-6f)
    }

    // ---- exposure ----

    /**
     * TA1 (K9): the exposure never brightens what is dim (a metered light below the ceiling 0.2 leaves it at 1), stops
     *   down toward `0.2 / mean` (a mean of 0.4 settles at 0.5) with tau 0.5 s (after 0.5 s: 1 - 0.5 * 0.632 = 0.684),
     *   and recovers more slowly, tau 1.2 s (from 0.5 toward 1: after 1.2 s 0.816).
     */
    @Test
    fun theExposureStopsDownFastAndRecoversSlowlyAndNeverBrightens() {
        assertEquals(0.2f, LuminousExposure.CEILING, 0f)
        val quiet = LuminousExposure()
        repeat(600) { quiet.step(dt, 0.1f) }
        assertEquals(1f, quiet.value, 0f)

        val down = LuminousExposure()
        repeat(500) { down.step(0.001f, 0.4f) }
        assertEquals(1f - 0.5f * (1f - exp(-1f)), down.value, 0.005f)
        repeat(1200) { down.step(0.01f, 0.4f) }
        assertEquals("settles at ceiling / mean", 0.5f, down.value, 0.002f)

        repeat(1200) { down.step(0.001f, 0f) }
        assertEquals(0.5f + 0.5f * (1f - exp(-1f)), down.value, 0.005f)
        // The same half second: stopping down covers 63% of its travel, recovering only 1 - e^(-0.5/1.2) = 34%.
        val stop = LuminousExposure().also { e -> repeat(500) { e.step(0.001f, 0.4f) } }
        val travelled = (1f - stop.value) / 0.5f
        val rec = LuminousExposure().also { e ->
            repeat(500) { e.step(0.01f, 0.4f) }
            repeat(500) { e.step(0.001f, 0f) }
        }
        val recovered = (rec.value - 0.5f) / 0.5f
        assertEquals(1f - exp(-1f), travelled, 0.01f)
        assertEquals(1f - exp(-0.5f / 1.2f), recovered, 0.01f)
        assertTrue("down is faster than up", travelled > recovered + 0.2f)
    }

    // ---- full scale ----

    /**
     * TA1 (K7): a hit sets the flash to 1 and remembers the point and the sign; the flash decays with tau 0.35 s; the
     *   hold rises with tau 0.4 s while it keeps being hit (after 0.4 s of hits 0.632) and falls with tau 1.5 s (from 1,
     *   after 1.5 s 0.368); a lone one-frame hit barely moves the hold (under 0.05) so a single code flashes and does not
     *   burn the ring.
     */
    @Test
    fun theFullScaleRingFlashesOnALoneHitAndBurnsOnARepeatedOne() {
        val lone = LuminousFullScale()
        lone.step(dt, true, 77, -1)
        assertEquals(77, lone.flashPoint)
        assertEquals(-1, lone.flashSign)
        assertEquals(exp(-dt / 0.35f), lone.flash, 1e-5f)
        assertTrue("a lone hit leaves a small hold: ${lone.hold}", lone.hold in 0.001f..0.05f)
        repeat(60) { lone.step(dt, false, 0, 1) }
        assertEquals(exp(-1f / 0.35f) * exp(-dt / 0.35f), lone.flash, 1e-3f)

        val burn = LuminousFullScale()
        repeat(400) { burn.step(0.001f, true, 5, 1) }
        assertEquals(1f - exp(-1f), burn.hold, 0.004f)
        repeat(3000) { burn.step(0.001f, true, 5, 1) }
        assertTrue(burn.hold > 0.99f)
        repeat(1500) { burn.step(0.001f, false, 0, 1) }
        assertEquals(exp(-1f), burn.hold, 0.01f)
        burn.reset()
        assertEquals(0f, burn.hold, 0f)
        assertEquals(0f, burn.flash, 0f)
    }

    /**
     * TA1 (K7): full scale is driven from the FLAGS only (`LuminousLight.update` over `history.fullScaleAt`): an entry
     *   whose flag bit 0 is set lights it (sign +1), bit 1 (sign -1), both (sign +1, the positive wins); a float at 1.0
     *   with NO flag, however loud, does not (flash and hold stay 0, though the thread reaches the top: the level is
     *   up); a flag on a point OUTSIDE the 168-point window does not light it; a DSD point with density reaching 1.0
     *   and no flag does not.
     */
    @Test
    fun fullScaleLightsFromTheFlagsAlone() {
        val loud = Bench()
        loud.fill(200, -1f, 1f)
        loud.run(30)
        assertEquals("no flag, no ring", 0f, loud.light.fullScale.flash, 0f)
        assertEquals(0f, loud.light.fullScale.hold, 0f)
        assertTrue("the thread did reach the top: ${loud.light.ballistics.level}", loud.light.ballistics.level > 0.9f)
        assertEquals("a float swinging -1..1 has its band at full height (50 - 40) and (50 + 40)", 10f, loud.light.strands.hi[0], 1e-4f)
        assertEquals(90f, loud.light.strands.lo[0], 1e-4f)
        assertEquals("and its centre line at the axis", 50f, loud.light.strands.y[0], 1e-4f)

        for ((bits, sign) in listOf(1 to 1, 2 to -1, 3 to 1)) {
            val b = Bench()
            b.fill(200, -0.2f, 0.2f)
            b.point(-0.2f, 0.2f, fs = bits)
            b.update(dt)
            assertEquals("bits $bits", sign, b.light.fullScale.flashSign)
            assertEquals(exp(-dt / 0.35f), b.light.fullScale.flash, 1e-4f)
            assertTrue(b.light.fullScale.hold > 0f)
            assertEquals("the flagged point is the window's last", 167, b.light.fullScale.flashPoint)
        }

        val old = Bench()
        old.fill(100, -0.2f, 0.2f)
        old.point(-0.2f, 0.2f, fs = 1)
        old.fill(400, -0.2f, 0.2f)
        old.run(5)
        assertEquals("a flag older than the window does not light it", 0f, old.light.fullScale.flash, 0f)
        assertEquals(0f, old.light.fullScale.hold, 0f)

        val dsd = Bench()
        dsd.fill(200, -1f, 1f, pcm = false, zc = 900)
        dsd.run(30)
        assertEquals("DSD lights no full-scale ring", 0f, dsd.light.fullScale.flash, 0f)
        assertEquals(0f, dsd.light.fullScale.hold, 0f)
        assertTrue("but it draws: ${dsd.light.ballistics.level}", dsd.light.ballistics.level > 0.9f)
    }

    /**
     * TA1 (K7, K9, R76): brightness comes from the zero-crossing rate: 42 crossings over 168 points of 6
     *   frames at 48 kHz is 1 kHz (0.5 * 42/1008 * 48000), so the warmth settles at (ln 1000 - ln 250) / (ln 5000 - ln 250)
     *   = 0.4627; since R76 the same crossings carried by DSD points read alike (the DSD-ignoring half of this pin is retired).
     */
    @Test
    fun brightnessReadsPcmAndDsdCrossingsAlike() {
        // 42 crossings in the window's first heard point of the 168.
        val b = Bench()
        repeat(200) { i -> b.point(-0.3f, 0.3f, zc = if (i == 200 - 168) 42 else 0) }
        b.run(900)
        val want = (ln(1000f) - ln(250f)) / (ln(5000f) - ln(250f))
        assertEquals(0.4627f, want, 0.0005f)
        assertEquals(want, b.light.ballistics.warmth, 0.01f)

        val dsd = Bench()
        repeat(200) { i -> dsd.point(-0.3f, 0.3f, zc = if (i == 200 - 168) 42 else 0, pcm = false) }
        dsd.run(900)
        assertEquals("R76: DSD points count, as PCM", want, dsd.light.ballistics.warmth, 0.01f)
    }

    // ---- the palette ----

    private fun px(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /**
     * TA1 (K9, L8): from a synthetic pixel array: a cover of one vivid red yields a red dark-tone colour (lightness
     *   0.62: red channel dominant) and a PALE red bright-tone colour (all channels above 200); a cover of 70% red and 30%
     *   blue yields red for dark and BLUE for bright (the clearly different second hue); a cover of 90% green with 10% red
     *   (weight under 12% of the top: 6% of the pixels) keeps the pale form of green.
     */
    @Test
    fun thePaletteTakesTheCoversHues() {
        val red = IntArray(400) { px(204, 34, 34) }
        val one = LuminousPalette.fromPixels(red)
        assertNotNull(one)
        one!!
        assertTrue("dark tone is red: ${one.toList()}", one[0] > one[1] + 60 && one[0] > one[2] + 60)
        assertTrue("bright tone is a pale red: ${one.toList()}", one[3] > 200 && one[4] > 150 && one[5] > 150 && one[3] > one[4])

        val two = LuminousPalette.fromPixels(IntArray(400) { if (it % 10 < 7) px(204, 34, 34) else px(34, 60, 204) })!!
        assertTrue("dark tone red: ${two.toList()}", two[0] > two[2])
        assertTrue("bright tone blue: ${two.toList()}", two[5] > two[3] && two[5] > 200)

        val weak = LuminousPalette.fromPixels(IntArray(400) { if (it % 16 == 0) px(204, 34, 34) else px(34, 190, 60) })!!
        assertTrue("dark tone green: ${weak.toList()}", weak[1] > weak[0] && weak[1] > weak[2])
        assertTrue("a faint second hue is not taken: bright tone stays a pale green ${weak.toList()}", weak[4] > weak[3] && weak[4] > 200)
    }

    /**
     * TA1 (K9): the FALLBACK: a cover with no vivid hue (grey, black, white, a near-black or near-white saturated pixel,
     *   or an empty array) returns null, and a null palette leaves the thread on its default colours (232, 160, 74) dark
     *   and (226, 234, 246) bright; a palette drifts the colour toward it with tau 0.9 s (0.9 s: 63%) and settles on it;
     *   `mix` blends by brightness and writes the alpha.
     */
    @Test
    fun noVividHueFallsBackToTheDefaultColours() {
        assertNull(LuminousPalette.fromPixels(IntArray(300) { px(128, 128, 128) }))
        assertNull(LuminousPalette.fromPixels(IntArray(300) { px(0, 0, 0) }))
        assertNull(LuminousPalette.fromPixels(IntArray(300) { px(255, 255, 255) }))
        assertNull("near-black, saturated", LuminousPalette.fromPixels(IntArray(300) { px(20, 0, 0) }))
        assertNull("near-white, saturated", LuminousPalette.fromPixels(IntArray(300) { px(255, 250, 250) }))

        val c = LuminousThreadColours()
        c.setTargets(null)
        repeat(300) { c.step(dt) }
        assertEquals(0xFF_E8_A0_4A.toInt(), c.mix(0f, 1f))
        assertEquals(0xFF_E2_EA_F6.toInt(), c.mix(1f, 1f))
        assertEquals("alpha is written", 0x80, c.mix(0f, 0.5f) ushr 24)
        val mid = c.mix(0.5f, 1f)
        assertEquals(((232 + 226) / 2).toDouble(), ((mid shr 16) and 0xFF).toDouble(), 1.0)

        val d = LuminousThreadColours()
        d.setTargets(intArrayOf(0, 0, 0, 255, 255, 255))
        repeat(54) { d.step(dt) }
        val r0 = (d.mix(0f, 1f) shr 16) and 0xFF
        assertEquals("after tau the red has moved 63% of the way down from 232", 232f * exp(-1f), r0.toFloat(), 3f)
        repeat(600) { d.step(dt) }
        assertEquals(0xFF000000.toInt(), d.mix(0f, 1f))
        assertEquals(0xFFFFFFFF.toInt(), d.mix(1f, 1f))
    }

    /** TA1: the HSL helpers carry known colours: pure red, green, blue and a mid grey round-trip (255,0,0 is hue 0; green 1/3; blue 2/3). */
    @Test
    fun theHslHelpersCarryKnownColours() {
        val hsl = DoubleArray(3)
        LuminousPalette.rgbToHsl(255, 0, 0, hsl)
        assertEquals(0.0, hsl[0], 1e-9); assertEquals(1.0, hsl[1], 1e-9); assertEquals(0.5, hsl[2], 1e-9)
        LuminousPalette.rgbToHsl(0, 255, 0, hsl)
        assertEquals(1.0 / 3.0, hsl[0], 1e-9)
        LuminousPalette.rgbToHsl(0, 0, 255, hsl)
        assertEquals(2.0 / 3.0, hsl[0], 1e-9)
        LuminousPalette.rgbToHsl(128, 128, 128, hsl)
        assertEquals(0.0, hsl[1], 0.0)
        assertEquals(listOf(255, 0, 0), LuminousPalette.hslToRgb(0.0, 1.0, 0.5).toList())
        assertEquals(listOf(0, 255, 0), LuminousPalette.hslToRgb(1.0 / 3.0, 1.0, 0.5).toList())
        assertEquals(listOf(0, 0, 255), LuminousPalette.hslToRgb(2.0 / 3.0, 1.0, 0.5).toList())
    }

    // ---- strands and trails ----

    /**
     * TA1 (K8, K9): the fade is exact: slot j (age 0.05 j s) carries 0.958 to the (60 * age)th power, i.e. 0.958^(3j), and
     *   shrinks by 0.9915^(3j); slot 0 is 1; 33 slots reach to 1.6 s; one 60th of a second is exactly 0.958. The ring's cut
     *   (R51/R53: LAST_SLOT 22, the taper from 18) lies inside the table, and its bound is the cut and one more. The history must retain
     *   what the window reads (R53: the present strand alone, 168 points; the trails are stamps) and that fits the history's capacity.
     */
    @Test
    fun theTrailsFadeByTheExactLawAndStopAtTheCutoff() {
        val s = LuminousStrands()
        assertEquals(168, s.points)
        assertEquals(1f, s.alpha[0], 0f)
        assertEquals(1f, s.scale[0], 0f)
        for (j in 0 until LuminousStrands.SLOTS) {
            assertEquals("alpha $j", 0.958f.pow(3f * j), s.alpha[j], 1e-5f)
            assertEquals("scale $j", 0.9915f.pow(3f * j), s.scale[j], 1e-5f)
        }
        assertEquals(0.958f.pow(60f * (1f / 60f)), 0.958f, 1e-6f)
        assertTrue("the ring's cut lies inside the table", LuminousTrailRing.LAST_SLOT + 1 < LuminousStrands.SLOTS)
        assertEquals(LuminousTrailRing.LAST_SLOT + 2, LuminousTrailRing.RING_MAX)
        assertEquals(8000f, LuminousStrands.POINTS_PER_SECOND, 0f)
        assertEquals(168, LuminousStrands.RETAIN_POINTS)
        assertTrue(LuminousStrands.RETAIN_POINTS < LuminousPointHistory.DEFAULT_CAPACITY)
    }

    /**
     * TA1 (K8): the strand keeps the point's LARGER-MAGNITUDE extreme (a code at full scale reaches the ring): a point
     *   -0.25..0.5 has band top 30 and bottom 60 (L10: the band is the true min/max; the centre line runs through its middle, 45), a point -0.75..0.5 has band 30..80 (centre 55); the window's peak (larger magnitude) is
     *   returned; the ribbon is the side deviation: a deviation of 0.1 gives a half-thickness of 0.1 * 40 * 2.2 + 0.5 =
     *   9.3 in the interior and never more than half of full scale (20); a mono point keeps the floor (0.5).
     */
    @Test
    fun theStrandKeepsTheLargerExtremeAndAHonestRibbon() {
        val h = LuminousPointHistory()
        for (i in 0 until 168) {
            // sideSq / frames = 0.01: a deviation of 0.1
            h.append((i + 1) * 6L, if (i % 2 == 0) -0.25f else -0.75f, 0.5f, 0.01f * 6f, 6, 0, 0, true)
        }
        val s = LuminousStrands()
        val peak = s.loadPresent(h, 167, FlatShape)
        assertEquals(0.75f, peak, 0f)
        assertEquals("centre of -0.25..0.5 is 0.125: 50 - 0.125 * 40", 45f, s.y[0], 1e-4f)
        assertEquals("its band: top 0.5 -> 30, bottom -0.25 -> 60", 30f, s.hi[0], 1e-4f)
        assertEquals(60f, s.lo[0], 1e-4f)
        assertEquals("centre of -0.75..0.5 is -0.125", 55f, s.y[1], 1e-4f)
        assertEquals(30f, s.hi[1], 1e-4f)
        assertEquals(80f, s.lo[1], 1e-4f)
        assertEquals(9.3f, s.t[10], 1e-3f)
        assertEquals(0f, s.x[0], 0f)
        assertEquals(100f, s.x[167], 1e-3f)
        val big = LuminousPointHistory()
        repeat(168) { i -> big.append((i + 1) * 6L, -1f, 1f, 6f * 4f, 6, 0, 0, true) }
        s.loadPresent(big, 167, FlatShape)
        assertEquals("never more than half of full scale", 20f, s.t[80], 1e-4f)
        val mono = LuminousPointHistory()
        repeat(168) { i -> mono.append((i + 1) * 6L, -0.5f, 0.5f, 0f, 6, 0, 0, true) }
        s.loadPresent(mono, 167, FlatShape)
        assertEquals("a mono signal keeps a visible line", 0.5f, s.t[80], 1e-4f)
    }

    /**
     * TA1 (K8, R53): the audio clock and the stream's identity. `audioSeconds` is the heard points since the history was
     *   cleared at 8000 a second (it counts the points that left the front too), holds while the strand is not live, and
     *   restarts from 0 after a clear; `streamEpoch` follows the history's clear count, so a clear is a new stream. A
     *   stage with nothing heard lets the trail gain fall (tau 0.3 s) rather than drop it at once.
     */
    @Test
    fun theAudioClockAndTheStreamFollowTheHistory() {
        val b = Bench()
        b.fill(8000, -0.5f, 0.5f)
        b.update(dt)
        assertEquals(1.0, b.light.audioSeconds, 1e-9)
        assertEquals(b.history.clears, b.light.streamEpoch)
        assertEquals(1f, b.light.trailGain, 0f)
        b.update(dt, live = false)
        assertEquals("the clock holds while not live", 1.0, b.light.audioSeconds, 1e-9)
        b.history.clear()
        b.fill(4000, -0.5f, 0.5f)
        b.update(dt)
        assertEquals(0.5, b.light.audioSeconds, 1e-9)
        assertEquals("a clear is a new stream", 1, b.light.streamEpoch)
        b.history.clear()
        b.light.update(dt, true, true, true, b.history, 0, 48_000L, FlatShape, 1000f, b.ring)
        assertEquals(2, b.light.streamEpoch)
        assertTrue("the gain eases, it does not drop", b.light.trailGain > 0.9f)
    }

    // ---- nothing playing ----

    /**
     * TA1 (K11): nothing playing: the thread settles flat with tau 0.2 s (after 1 s the present value is under 1% of
     *   what it was), the trails recede (the gain falls with tau 0.3 s),
     *   the hush rises toward 1 when a started stage is paused (tau 0.9 s) and falls when it plays (tau 0.35 s); a stage
     *   that never started is not hushed.
     */
    @Test
    fun aStoppedStageSettlesFlatAndHushes() {
        val b = Bench()
        b.fill(400, -0.9f, 0.9f)
        b.run(30)
        val top = b.light.strands.hi[100]
        assertEquals("band top at 0.9", 14f, top, 1e-4f)
        val peak = 0.9f
        assertEquals(0f, b.light.hush, 0f)
        b.run(60, live = false, playing = false)
        assertTrue("flat: ${b.light.strands.hi[100]}", 50f - b.light.strands.hi[100] < 0.01f * 36f + 0.0001f)
        assertTrue(b.light.strands.lo[100] - 50f < 0.01f * 36f + 0.0001f)
        assertEquals("hush after 1 s, tau 0.9: 1 - e^-1.11", 1f - exp(-1f / 0.9f), b.light.hush, 0.02f)
        b.run(60, live = false, playing = false)
        assertEquals(0f, b.light.trailGain, 0f)
        assertTrue(b.light.hush > 0.6f)
        val h = b.light.hush
        b.run(30, live = true, playing = true)
        assertTrue("play lifts the hush: ${b.light.hush} < $h", b.light.hush < h * 0.3f)

        val fresh = Bench()
        fresh.run(120, live = false, playing = false, started = false)
        assertEquals(0f, fresh.light.hush, 0f)
    }

    /**
     * TA1 (K9): the exposure through the update: a quiet thread leaves it at 1; a dense loud passage (every point full
     *   range with a wide side deviation, over a bore of 1000 px squared) stops it down well below 1 within two seconds.
     */
    @Test
    fun theUpdateMetersTheLightIntoTheExposure() {
        val quiet = Bench()
        quiet.fill(400, -0.01f, 0.01f)
        quiet.run(120)
        assertEquals(1f, quiet.light.exposure.value, 0f)
        val loud = Bench()
        loud.fill(2000, -1f, 1f, sideSq = 6f * 0.25f)
        loud.run(120)
        assertTrue("stopped down: ${loud.light.exposure.value}", loud.light.exposure.value < 0.5f)
        assertTrue(loud.light.exposure.value > 0f)
        assertEquals("one tick per frame", 120, loud.light.tick.intValue)
    }

    /**
     * TA1 (L10 envelope, cure): a HIGH tone, where each 1/8 ms point holds both a +0.7 and a -0.7, draws a BAND from
     *   -0.7 to +0.7 (hi at y = 50 - 28 = 22, lo at 78 on every point) with its centre line at 0 (y = 50), NOT a flat
     *   line at +0.7 (y = 22); the band's area is 168 * 56 * dx (dx = 100/167). Where min equals max (a low tone at 0.5)
     *   the band collapses to the line: hi == lo == y == 30 and the area is 0.
     */
    @Test
    fun aHighToneDrawsABandNotAFlatLine() {
        val b = Bench()
        b.fill(200, -0.7f, 0.7f)
        b.update(dt)
        val s = b.light.strands
        for (k in intArrayOf(0, 50, 167)) {
            assertEquals("hi at $k", 22f, s.hi[k], 1e-3f)
            assertEquals("lo at $k", 78f, s.lo[k], 1e-3f)
            assertEquals("centre at $k", 50f, s.y[k], 1e-3f)
        }
        assertEquals(168f * 56f * (100f / 167f), s.bandArea, 1f)

        val line = Bench()
        line.fill(200, 0.5f, 0.5f)
        line.update(dt)
        val l = line.light.strands
        for (k in intArrayOf(0, 80, 167)) {
            assertEquals(30f, l.hi[k], 1e-3f)
            assertEquals(30f, l.lo[k], 1e-3f)
            assertEquals(30f, l.y[k], 1e-3f)
        }
        assertEquals(0f, l.bandArea, 1e-3f)
    }

    /** TA1 (K7 cure): the full-scale hit REQUIRES PCM: a DSD point carrying a flag bit (the producer never sets one) lights nothing; the same flag on a PCM point lights. */
    @Test
    fun theFullScaleHitRequiresPcm() {
        val dsd = Bench()
        dsd.fill(200, -0.2f, 0.2f)
        dsd.point(-0.2f, 0.2f, fs = 1, pcm = false)
        dsd.run(5)
        assertEquals(0f, dsd.light.fullScale.flash, 0f)
        val pcm = Bench()
        pcm.fill(200, -0.2f, 0.2f)
        pcm.point(-0.2f, 0.2f, fs = 1, pcm = true)
        pcm.run(1)
        assertTrue(pcm.light.fullScale.flash > 0.9f)
    }

    /** TA1 (cure D5): an EMPTY cover array has no vivid hue: `fromPixels(IntArray(0))` returns null (no throw). */
    @Test
    fun anEmptyCoverFallsBack() {
        assertNull(LuminousPalette.fromPixels(IntArray(0)))
    }

    /**
     * TA1 (cure): `resetPicture(hushed = true)` (a paused stage returning from the background) starts HUSHED (hush 1)
     *   and does not flash lit: the ballistics are at 0 and the exposure at 1, the full-scale flash is 0, the trails are
     *   gone, and the present strand is flat on the next frame; a following paused frame keeps the hush near 1.
     *   `hushed = false` starts lifted (hush 0).
     */
    @Test
    fun resetPictureStartsHushedWhenPausedAndFlat() {
        val b = Bench()
        b.fill(2000, -1f, 1f, sideSq = 1.5f)
        b.fullScaleHit()
        b.run(120)
        assertTrue(b.light.ballistics.level > 0.5f)
        assertTrue(b.light.exposure.value < 0.9f)
        b.light.resetPicture(hushed = true)
        assertEquals(1f, b.light.hush, 0f)
        assertEquals(0f, b.light.ballistics.level, 0f)
        assertEquals(0f, b.light.ballistics.glow, 0f)
        assertEquals(1f, b.light.exposure.value, 0f)
        assertEquals(0f, b.light.fullScale.flash, 0f)
        assertEquals(0f, b.light.fullScale.hold, 0f)
        b.history.clear()
        b.update(dt, live = false, playing = false)
        assertEquals("a flat present strand", 50f, b.light.strands.hi[100], 1e-3f)
        assertEquals(50f, b.light.strands.lo[100], 1e-3f)
        assertTrue("still hushed: ${b.light.hush}", b.light.hush > 0.98f)
        b.light.resetPicture(hushed = false)
        assertEquals(0f, b.light.hush, 0f)
    }
}
