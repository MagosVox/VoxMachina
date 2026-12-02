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
import android.graphics.ColorMatrix
import coil3.size.Size
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max

/**
 * Rite of the Luminous Immersion, R48 -- [GaussianBlurTransformation] against the ANALYTIC Gaussian, at the production
 * sigmas and reductions (the lit cover: 28 dp at 2.625 = 73.5 px, k = 9; the ambient: 80 dp = 210 px, decoded at a QUARTER of the box since R68 D1, so the transformation sees sigma 52.5 px on a 270 by 480 image). The
 * low-resolution output is read back by the same bilinear read the caller's quad makes (the output pixel `i` is centred at
 * `(i + 0.5) * box / low`), and compared with the closed-form blur of the same input at every full-size pixel.
 *
 * Input shapes (their blurs are separable closed forms in the normal CDF): a SQUARE impulse of side 2 sigma (a lone pixel's
 * response is far below a level and would prove nothing), and a STEP. The input edge's CLAMP is exact for both: the
 * extension of a constant (or of the black ground the impulse sits on) is the same constant.
 * Behavioural: a real transform, run, compared per pixel.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class GaussianBlurTransformationTest {

    private class Result(val w: Int, val h: Int, val lw: Int, val lh: Int, val low: IntArray)

    private fun transform(t: GaussianBlurTransformation, w: Int, h: Int, px: (Int, Int) -> Int): Result {
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        src.setPixels(IntArray(w * h) { px(it % w, it / w) }, 0, w, 0, 0, w, h)
        val out = runBlocking { t.transform(src, Size(w, h)) }
        val low = IntArray(out.width * out.height)
        out.getPixels(low, 0, out.width, 0, 0, out.width, out.height)
        return Result(w, h, out.width, out.height, low)
    }

    /** Channel [shift] of the low-resolution output read bilinearly at the full-size pixel (x, y), as the caller's quad reads it. */
    private fun bilinear(r: Result, x: Int, y: Int, shift: Int): Float {
        val kx = r.w.toFloat() / r.lw
        val ky = r.h.toFloat() / r.lh
        val u = (x + 0.5f) / kx - 0.5f
        val v = (y + 0.5f) / ky - 0.5f
        val x0 = floor(u).toInt()
        val y0 = floor(v).toInt()
        val fx = u - x0
        val fy = v - y0
        fun at(i: Int, j: Int) = ((r.low[j.coerceIn(0, r.lh - 1) * r.lw + i.coerceIn(0, r.lw - 1)] shr shift) and 255).toFloat()
        return (at(x0, y0) * (1 - fx) + at(x0 + 1, y0) * fx) * (1 - fy) + (at(x0, y0 + 1) * (1 - fx) + at(x0 + 1, y0 + 1) * fx) * fy
    }

    /** The normal CDF (Abramowitz and Stegun 7.1.26, error 1.5e-7, times 255 under 4e-5 of a level). */
    private fun phi(z: Double): Double {
        val t = 1.0 / (1.0 + 0.3275911 * abs(z) / Math.sqrt(2.0))
        val y = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-z * z / 2.0)
        return if (z >= 0) 0.5 * (1.0 + y) else 0.5 * (1.0 - y)
    }

    private fun boxResponse(centre: Double, lo: Double, hi: Double, sigma: Double) = phi((hi - centre) / sigma) - phi((lo - centre) / sigma)

    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    private fun impulseError(sigma: Float, w: Int, h: Int): Pair<Float, Float> {
        val t = GaussianBlurTransformation(sigma)
        val side = (2 * sigma).toInt() / 2 * 2   // even, about 2 sigma
        val x0 = w / 2 - side / 2
        val y0 = h / 2 - side / 2
        val r = transform(t, w, h) { x, y -> if (x in x0 until x0 + side && y in y0 until y0 + side) white else black }
        assertEquals("the low-resolution width is the box over k", ceil(w.toFloat() / t.k).toInt(), r.lw)
        assertEquals(ceil(h.toFloat() / t.k).toInt(), r.lh)
        var worst = 0f
        var peak = 0f
        var worstAt = ""
        var worstInside = 0f
        for (y in 0 until h) for (x in 0 until w) {
            // separable: the x factor at this pixel's own x times the y factor
            val want = 255.0 * boxResponse(x + 0.5, x0.toDouble(), (x0 + side).toDouble(), sigma.toDouble()) *
                boxResponse(y + 0.5, y0.toDouble(), (y0 + side).toDouble(), sigma.toDouble())
            peak = max(peak, want.toFloat())
            val got = bilinear(r, x, y, 16)
            val err = abs(got - want.toFloat())
            if (err > worst) worstAt = "($x,$y) got=%.2f want=%.2f".format(got, want.toFloat())
            worst = max(worst, err)
            // The outer half cell of the low-resolution bitmap: a bilinear read clamps to the edge texel there, whose centre is half a cell inside.
            if (x >= t.k && x < w - t.k && y >= t.k && y < h - t.k) worstInside = max(worstInside, err)
        }
        println("GAUSS impulse sigma=$sigma worst $worst at $worstAt; worst away from the outer cell (${t.k} px): $worstInside")
        return worst to peak
    }

    @Test(timeout = 30_000)
    fun aSquareImpulseAtTheLitCoverSigmaIsTheAnalyticGaussianWithinOneLevel() {
        val (worst, peak) = impulseError(73.5f, 1080, 1080)
        println("GAUSS impulse sigma=73.5 k=9: peak=%.1f levels, worst error=%.3f levels".format(peak, worst))
        assertTrue("the impulse's peak response is large enough to prove something ($peak)", peak > 30f)
        assertTrue("worst error $worst levels", worst <= 1f)
    }

    @Test(timeout = 30_000)
    fun aSquareImpulseAtTheAmbientSigmaIsTheAnalyticGaussianWithinOneLevel() {
        val (worst, peak) = impulseError(52.5f, 270, 480)
        println("GAUSS impulse sigma=52.5 (quarter of 210): peak=%.1f levels, worst error=%.3f levels".format(peak, worst))
        assertTrue("the impulse's peak response is large enough to prove something ($peak)", peak > 30f)
        assertTrue("worst error $worst levels", worst <= 1f)
    }

    private fun stepError(sigma: Float, w: Int, h: Int): Float {
        val t = GaussianBlurTransformation(sigma)
        val edge = w / 2 + 3   // not on a low-resolution cell boundary
        val r = transform(t, w, h) { x, _ -> if (x >= edge) white else black }
        var worst = 0f
        for (y in intArrayOf(0, h / 2, h - 1)) for (x in 0 until w) {
            val want = 255.0 * phi((x + 0.5 - edge) / sigma)
            worst = max(worst, abs(bilinear(r, x, y, 16) - want.toFloat()))
        }
        return worst
    }

    @Test(timeout = 30_000)
    fun aStepAtTheProductionSigmasIsTheAnalyticErfWithinOneLevelEdgesIncluded() {
        val lit = stepError(73.5f, 1080, 1080)
        val ambient = stepError(52.5f, 270, 480)
        println("GAUSS step worst error: sigma 73.5 -> %.3f, sigma 52.5 -> %.3f levels".format(lit, ambient))
        assertTrue("lit-cover step error $lit levels", lit <= 1f)
        assertTrue("ambient step error $ambient levels", ambient <= 1f)
    }

    @Test(timeout = 30_000)
    fun aFlatImageStaysFlatToTheEdgeAndTheClampAddsNoDarkOrBrightRim() {
        for (sigma in floatArrayOf(73.5f, 52.5f)) {
            val t = GaussianBlurTransformation(sigma)
            val r = transform(t, 540, 960) { _, _ -> 0xFFC86432.toInt() }
            for (i in r.low.indices) {
                assertEquals("alpha", 255, r.low[i] ushr 24)
                assertTrue("red ${(r.low[i] shr 16) and 255}", abs(((r.low[i] shr 16) and 255) - 200) <= 1)
                assertTrue("green ${(r.low[i] shr 8) and 255}", abs(((r.low[i] shr 8) and 255) - 100) <= 1)
                assertTrue("blue ${r.low[i] and 255}", abs((r.low[i] and 255) - 50) <= 1)
            }
            // A translucent flat image: the unpremultiplied colour survives (the alpha is the only thing that was 128).
            val q = transform(t, 540, 960) { _, _ -> 0x80C86432.toInt() }
            for (i in q.low.indices) {
                assertTrue("alpha ${q.low[i] ushr 24}", abs((q.low[i] ushr 24) - 128) <= 1)
                assertTrue("red ${(q.low[i] shr 16) and 255}", abs(((q.low[i] shr 16) and 255) - 200) <= 2)
                assertTrue("green ${(q.low[i] shr 8) and 255}", abs(((q.low[i] shr 8) and 255) - 100) <= 2)
                assertTrue("blue ${q.low[i] and 255}", abs((q.low[i] and 255) - 50) <= 2)
            }
        }
    }

    @Test(timeout = 30_000)
    fun theColourMatrixIsAppliedBeforeTheBlurNotAfter() {
        val sigma = 73.5f
        val w = 1080
        val h = 540
        val edge = w / 2
        // Red doubles (clamped to 255): a step 0 | 200 becomes 0 | 255 BEFORE the blur; blurring first and doubling after
        // would read min(255, 400 * Phi) = 200 at the edge itself, where the matrix-first blur reads 255 * 0.5.
        val doubleRed = floatArrayOf(
            2f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )
        val r = transform(GaussianBlurTransformation(sigma, doubleRed), w, h) { x, _ -> if (x >= edge) 0xFFC80000.toInt() else black }
        var worst = 0f
        for (x in 0 until w) {
            val matrixFirst = 255.0 * phi((x + 0.5 - edge) / sigma)
            worst = max(worst, abs(bilinear(r, x, h / 2, 16) - matrixFirst.toFloat()))
        }
        val atEdge = bilinear(r, edge, h / 2, 16)
        println("GAUSS matrix-first: worst error %.3f levels, red at the edge %.1f (matrix-first 127.5, blur-first 200)".format(worst, atEdge))
        assertTrue("matrix-first response within one level ($worst)", worst <= 1f)
        assertTrue("at the edge the matrix-first blur reads about 127.5, not the blur-first 200 ($atEdge)", abs(atEdge - 127.5f) < 3f)

        // The translation column is in 0..255 units: +50 on a flat 100 reads 150 (and clamps at 255).
        val lift = floatArrayOf(
            1f, 0f, 0f, 0f, 50f,
            0f, 1f, 0f, 0f, 50f,
            0f, 0f, 1f, 0f, 200f,
            0f, 0f, 0f, 1f, 0f,
        )
        val f = transform(GaussianBlurTransformation(sigma, lift), 300, 300) { _, _ -> 0xFF646464.toInt() }
        val c = f.low[f.low.size / 2]
        assertTrue("red ${(c shr 16) and 255}", abs(((c shr 16) and 255) - 150) <= 1)
        assertTrue("blue clamps ${c and 255}", (c and 255) == 255)

        // The lit cover's own matrix (saturation 1.35 then x1.05) on a flat grey: grey is a fixed point of saturation, so 100 -> 105.
        val m = ColorMatrix().apply {
            setSaturation(1.35f)
            postConcat(ColorMatrix().apply { setScale(1.05f, 1.05f, 1.05f, 1f) })
        }.array
        val grey = transform(GaussianBlurTransformation(73.5f, m), 300, 300) { _, _ -> 0xFF646464.toInt() }
        val g = grey.low[grey.low.size / 2]
        assertTrue("grey 100 -> ${(g shr 16) and 255}", abs(((g shr 16) and 255) - 105) <= 1)
    }

    @Test
    fun theCacheKeyChangesWithSigmaTheReductionAndTheMatrix() {
        val m1 = floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
        val m2 = m1.copyOf().also { it[6] = 1.35f }
        val base = GaussianBlurTransformation(73.5f, m1)
        assertEquals("the same sigma and matrix resolve as the same entry", base.cacheKey, GaussianBlurTransformation(73.5f, m1.copyOf()).cacheKey)
        // Same reduction (k = 9), different sigma.
        assertEquals(9, base.k)
        val s2 = GaussianBlurTransformation(75.0f, m1)
        assertEquals(9, s2.k)
        assertNotEquals("sigma alone changes the key", base.cacheKey, s2.cacheKey)
        // A different reduction (k = 26).
        val big = GaussianBlurTransformation(210f, m1)
        assertEquals(26, big.k)
        assertNotEquals("sigma and k change the key", base.cacheKey, big.cacheKey)
        assertTrue("the key names k", big.cacheKey.contains("k=26") && base.cacheKey.contains("k=9"))
        // The matrix alone.
        assertNotEquals("the matrix alone changes the key", base.cacheKey, GaussianBlurTransformation(73.5f, m2).cacheKey)
        assertNotEquals("no matrix differs from an identity matrix", base.cacheKey, GaussianBlurTransformation(73.5f).cacheKey)
    }

    @Test(timeout = 30_000)
    fun aSourceOfAnotherAspectIsCentreCroppedToTheBoxLikeContentScaleCrop() {
        // A 2:1 source into a 1:1 box: the box shows the CENTRE half of the width. Left quarter black, centre half white, right quarter black.
        val t = GaussianBlurTransformation(16f)
        val src = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
        src.setPixels(IntArray(800 * 400) { if (it % 800 in 200 until 600) white else black }, 0, 800, 0, 0, 800, 400)
        val out = runBlocking { t.transform(src, Size(400, 400)) }
        assertEquals("the output has the box's aspect", out.width, out.height)
        assertEquals(ceil(400f / t.k).toInt(), out.width)
        val px = IntArray(out.width * out.height)
        out.getPixels(px, 0, out.width, 0, 0, out.width, out.height)
        // All white after the crop (the box's own edges clamp), so every pixel is white: an uncropped source would show black margins.
        for (i in px.indices) assertTrue("pixel $i = ${Integer.toHexString(px[i])}", ((px[i] shr 16) and 255) >= 253)
    }
}
