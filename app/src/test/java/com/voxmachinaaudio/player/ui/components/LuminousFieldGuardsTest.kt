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

import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Rite of the Luminous Immersion, the final sweep's crash guards G1 and G2, RUN (G3 is pinned in `FilamentCogMetalTest`).
 *
 * TA1: G1 -- the light field's cap loop is bounded (`FIELD_MAX_REDUCTION`): a box with an infinite extent, which doubled the
 *   reduction to 0 and spun the field lane forever, now ends (a frame or a thrown failure, the lane's to catch) within seconds; a tall
 *   finite box raises the reduction until it fits the pixel cap, as before. G2 -- NaN, infinite and negative values entering the
 *   history read as silence at the one door (`loadWindow`): the strand, the level, the glow and the exposure stay finite.
 * TA2 (user-observable): one bad point never freezes the light or hangs the trails.
 * TA3 (semantics): G1, G2 of the final sweep. NOT covered: the lane's own catch (pinned by the ring's lifecycle tests).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class LuminousFieldGuardsTest {

    @After
    fun releaseRings() = TrailRingTestSupport.releaseAll()

    private fun snapshot(yPeak: Float): StrandSnapshot {
        val s = StrandSnapshot(8)
        for (k in 0 until 8) {
            s.x[k] = k * 250f
            s.y[k] = 0f
            s.t[k] = 0f
            s.hi[k] = 0f
            s.lo[k] = 0f
        }
        s.y[3] = yPeak
        s.lv = 0.5f
        s.exposure = 1f
        s.density = 1f
        s.trailGain = 1f
        s.glow = 0.5f
        s.stageWidthPx = 2000f
        return s
    }

    /** Runs [body] on a worker thread and fails the test if it has not ended within [seconds]; returns its failure, or null. */
    private fun <T> endsWithin(seconds: Long, body: () -> T): Pair<T?, Throwable?> {
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r).also { it.isDaemon = true } }
        try {
            val f = exec.submit<T> { body() }
            return try {
                f.get(seconds, TimeUnit.SECONDS) to null
            } catch (e: java.util.concurrent.TimeoutException) {
                throw AssertionError("the field render did not end within $seconds s: the cap loop spins", e)
            } catch (e: java.util.concurrent.ExecutionException) {
                null to e.cause
            }
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun g1_aBoxWithAnInfiniteExtent_endsAndDoesNotSpinTheLane() {
        for (bad in floatArrayOf(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN)) {
            val (frame, failure) = endsWithin(20) { LuminousTrailRaster.fieldFrame(snapshot(bad)) }
            // A frame or a failure: both end the job; the lane catches the failure (F1). What must not happen is a hang.
            frame?.fields?.bitmaps { it.recycle() }
            assertTrue("ended for $bad (frame ${frame != null}, failure $failure)", frame != null || failure != null)
        }
        assertEquals("the bound is the documented figure", 64, LuminousTrailRaster.FIELD_MAX_REDUCTION)
    }

    @Test
    fun g1_aTallFiniteBox_stillRaisesTheReductionUntilItFitsThePixelCap() {
        val (frame, failure) = endsWithin(20) { LuminousTrailRaster.fieldFrame(snapshot(8000f)) }
        assertTrue("no failure: $failure", failure == null)
        val fields = checkNotNull(frame).fields!!
        for ((name, sp) in listOf("mid" to fields.bloomMid, "wide" to fields.bloomWide)) {
            val px = sp.bitmap.width.toLong() * sp.bitmap.height
            assertTrue("$name: reduction ${sp.reduction} raised past its start", sp.reduction >= 8)
            assertTrue("$name: $px px within the cap (plus the grid's rounding)", px <= LuminousTrailRaster.FIELD_MAX_PX * 12L / 10L)
            assertTrue(sp.reduction <= LuminousTrailRaster.FIELD_MAX_REDUCTION)
        }
        fields.bitmaps { it.recycle() }
    }

    private fun finite(vararg v: Float) = v.all { it.isFinite() }

    @Test
    fun g2_nanInfiniteAndNegativeHistoryPoints_readAsSilence_andTheLightStaysFinite() {
        val history = LuminousPointHistory()
        val light = LuminousLight()
        val ring = TrailRingTestSupport.ring()
        val shape = object : StageGeometry {
            override val boreArea = 1000f
            override val vanishX = 50f
            override val vanishY = 20f
            override val density = 1f
            override fun x(u: Float) = u * 100f
            override fun centreY(u: Float) = 50f
            override fun half(u: Float) = 40f
            override fun ribbonFloor(h: Float) = 0.5f
        }
        var n = 0L
        fun point(min: Float, max: Float, sideSq: Float, frames: Int = 6) {
            n++
            history.append(n * 6L, min, max, sideSq, frames, 0, 0, true)
        }
        // Clean points, then the bad ones: NaN extremes, a NaN side energy, a negative one, infinite extremes, zero frames.
        repeat(300) { point(-0.3f, 0.3f, 0.01f) }
        repeat(20) { point(Float.NaN, Float.NaN, 0.01f) }
        repeat(20) { point(-0.3f, 0.3f, Float.NaN) }
        repeat(20) { point(-0.3f, 0.3f, -5f) }
        repeat(20) { point(Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY) }
        repeat(20) { point(-0.3f, 0.3f, 1f, frames = 0) }
        repeat(60) {
            light.update(1f / 60f, true, true, true, history, history.size, 48_000L, shape, 1000f, ring)
        }
        val st = light.strands
        assertTrue("the strand is finite", st.x.all { it.isFinite() } && st.y.all { it.isFinite() } && st.hi.all { it.isFinite() } && st.lo.all { it.isFinite() } && st.t.all { it.isFinite() })
        assertTrue(
            "level ${light.ballistics.level}, glow ${light.ballistics.glow}, exposure ${light.exposure.value}",
            finite(light.ballistics.level, light.ballistics.glow, light.exposure.value, st.lv, st.bandArea, st.ribbonArea, st.pathLength),
        )
        // And it recovers: clean points again lift the level from silence, it was never held at NaN.
        repeat(400) { point(-0.5f, 0.5f, 0.02f) }
        repeat(60) { light.update(1f / 60f, true, true, true, history, history.size, 48_000L, shape, 1000f, ring) }
        assertTrue("the level moves again: ${light.ballistics.level}", light.ballistics.level.isFinite() && light.ballistics.level > 0f)
        // The raw door, run directly: a NaN reads as 0 and an infinite extreme clamps to the unit.
        val h2 = LuminousPointHistory()
        h2.append(6L, Float.NaN, Float.POSITIVE_INFINITY, -1f, 6, 0, 0, true)
        val l2 = LuminousLight()
        repeat(2) { l2.update(1f / 60f, true, true, true, h2, h2.size, 48_000L, shape, 1000f, ring) }
        assertTrue(l2.strands.y.all { it.isFinite() })
    }
}
