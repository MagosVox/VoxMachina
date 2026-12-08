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

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Drives the real film holders (no stubbed arithmetic): a `TextureView` is bound at a view size, the holder's
 * `applyTransform` runs at several times, and the matrix it pushed to the view is read back. The horizontal translation
 * (matrix translation minus the part the scale-about-centre contributes) must never exceed the picture's slack
 * `(sx - 1) * viewW / 2`, and where the slack covers the drift it must equal the unfitted drift.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class FilmDriftFitHolderTest {

    private val times = listOf(0.0, 3.1, 7.3, 19.9, 31.1, 57.7, 113.7, 241.3)

    private fun zoomFillScaleX(srcW: Int, srcH: Int, viewW: Int, viewH: Int): Double {
        val viewAspect = viewW.toDouble() / viewH
        val srcAspect = srcW.toDouble() / srcH
        return if (srcAspect > viewAspect) srcAspect / viewAspect else 1.0
    }

    /** The visible source size the composables derive from the screen. */
    private fun visibleSrc(srcW: Int, srcH: Int, screenW: Int, screenH: Int): Pair<Int, Int> {
        val scale = maxOf(screenW.toDouble() / srcW, screenH.toDouble() / srcH)
        return (screenW / scale).toInt().coerceAtMost(srcW) to (screenH / scale).toInt().coerceAtMost(srcH)
    }

    private fun newView(): Pair<TextureView, SurfaceTexture> {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return TextureView(context) to SurfaceTexture(0)
    }

    /** The horizontal translation beyond the scale-about-centre, read back from the view's matrix, plus its X scale. */
    private fun readBack(tv: TextureView, viewW: Int): Pair<Double, Double> {
        val m = Matrix()
        tv.getTransform(m)
        val v = FloatArray(9)
        m.getValues(v)
        val scaleX = v[Matrix.MSCALE_X].toDouble()
        val tx = v[Matrix.MTRANS_X] - (viewW / 2.0) * (1.0 - scaleX)
        return tx to scaleX
    }

    private fun glassTranslations(viewW: Int, viewH: Int, ax: Int): Pair<List<Double>, Double> {
        val (tv, st) = newView()
        val holder = GlassVigilPlaybackHolder()
        holder.bind(ApplicationProvider.getApplicationContext(), tv, st, viewW, viewH, ax)
        val out = ArrayList<Double>()
        var scaleX = 0.0
        for (t in times) {
            holder.applyTransform(tSeconds = t, ax = ax)
            val (tx, sx) = readBack(tv, viewW)
            out += tx
            scaleX = sx
        }
        return out to scaleX
    }

    @Test
    fun `glass vigil holder bound at the tablet landscape view never pans horizontally`() {
        val viewW = 1920
        val viewH = 994
        val (vis, _) = visibleSrc(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, 1920, 1200)
        val ax = computeGlassVigilAmplitude(srcVisibleW = vis)
        assertTrue("an unfitted amplitude is what panned off the edge: $ax", ax > 0)
        val (translations, scaleX) = glassTranslations(viewW, viewH, ax)
        assertEquals("the holder pushed no matrix (bind did not reach applyTransform)", 1.0, scaleX, 1e-4)
        val slack = (zoomFillScaleX(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, viewW, viewH) - 1.0) * viewW / 2.0
        assertEquals("slack", 0.0, slack, 0.0)
        for (tx in translations) assertEquals("translation", 0.0, tx, 1e-3)
    }

    @Test
    fun `glass vigil holder bound at the G8 portrait view keeps the unfitted drift exactly`() {
        val viewW = 1440
        val viewH = 2668
        val (vis, _) = visibleSrc(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, 1440, 3120)
        val ax = computeGlassVigilAmplitude(srcVisibleW = vis)
        val sx = zoomFillScaleX(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, viewW, viewH)
        val (translations, scaleX) = glassTranslations(viewW, viewH, ax)
        assertEquals("X scale", sx, scaleX, 1e-3)
        var largest = 0.0
        for ((i, t) in times.withIndex()) {
            val unfitted = glassVigilDriftOffsetAt(t, ax).first / GLASS_VIGIL_SRC_WIDTH * viewW * sx
            assertEquals("translation at t=$t", unfitted, translations[i], 0.01)
            largest = maxOf(largest, abs(unfitted))
        }
        assertTrue("the drift must actually move the picture: $largest", largest > 100.0)
    }

    private fun singularityTranslations(viewW: Int, viewH: Int, amps: SingularityAmplitudes): Triple<List<Double>, Double, SingularityPlaybackHolder> {
        val (tv, st) = newView()
        val holder = SingularityPlaybackHolder()
        holder.bind(ApplicationProvider.getApplicationContext(), tv, st, viewW, viewH, amps)
        val out = ArrayList<Double>()
        var scaleX = 0.0
        for (t in times) {
            holder.applyTransform(tSeconds = t, amps = amps)
            val (tx, sx) = readBack(tv, viewW)
            out += tx
            scaleX = sx
        }
        return Triple(out, scaleX, holder)
    }

    @Test
    fun `singularity holder bound at the tablet landscape view never pans horizontally`() {
        val viewW = 1920
        val viewH = 994
        val (visW, visH) = visibleSrc(SINGULARITY_SRC_WIDTH, SINGULARITY_SRC_HEIGHT, 1920, 1200)
        val amps = computeSingularityAmplitudes(srcVisibleW = visW, srcVisibleH = visH)
        assertTrue("an unfitted amplitude is what panned off the edge: ${amps.ax}", amps.ax > 0)
        val (translations, scaleX, holder) = singularityTranslations(viewW, viewH, amps)
        assertEquals("the holder pushed no matrix (bind did not reach applyTransform)", 1.0, scaleX, 1e-4)
        for (tx in translations) assertEquals("translation", 0.0, tx, 1e-3)
        assertEquals("the ship's X factor", 0.0, holder.driftFitX, 0.0)
    }

    @Test
    fun `singularity holder bound at the G8 portrait view keeps the unfitted drift exactly`() {
        val viewW = 1440
        val viewH = 2668
        val (visW, visH) = visibleSrc(SINGULARITY_SRC_WIDTH, SINGULARITY_SRC_HEIGHT, 1440, 3120)
        val amps = computeSingularityAmplitudes(srcVisibleW = visW, srcVisibleH = visH)
        val sx = zoomFillScaleX(SINGULARITY_SRC_WIDTH, SINGULARITY_SRC_HEIGHT, viewW, viewH)
        val (translations, scaleX, holder) = singularityTranslations(viewW, viewH, amps)
        assertEquals("X scale", sx, scaleX, 1e-3)
        var largest = 0.0
        for ((i, t) in times.withIndex()) {
            val unfitted = lissajousOffsetAt(t, amps).first / SINGULARITY_SRC_WIDTH * viewW * sx
            assertEquals("translation at t=$t", unfitted, translations[i], 0.01)
            largest = maxOf(largest, abs(unfitted))
        }
        assertTrue("the drift must actually move the picture: $largest", largest > 100.0)
        assertEquals("the ship's X factor", 1.0, holder.driftFitX, 0.0)
    }
}
