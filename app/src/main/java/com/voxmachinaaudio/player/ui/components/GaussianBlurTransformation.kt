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
import coil3.size.Dimension
import coil3.size.Size
import coil3.transform.Transformation
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A Coil 3 [Transformation] that delivers the artwork already blurred by a TRUE Gaussian of [sigmaPx] (in the pixels of
 * the box the image is drawn into), optionally colour-filtered first, at a REDUCED size: the caller draws the small
 * bitmap over its box as one bilinear quad, in place of a per-frame render-effect blur.
 * Beside [StackBlurTransformation], whose triangle kernel is not a Gaussian.
 *
 * Steps, each exact to the stated bound:
 * 1. Centre-crop the decoded bitmap to the request's aspect (what `ContentScale.Crop` does at draw time), so the clamped
 *    edge of the blur is the box's edge, as a render effect on the box's layer clamps it. Draw the result with
 *    `ContentScale.FillBounds`.
 * 2. Apply [colourMatrix] (a 4x5 Android colour matrix, translation column in 0..255) to each non-premultiplied pixel
 *    and clamp to 8 bits, as a colour filter does before a blur reads the layer.
 * 3. Area-average (premultiplied, float) down by `k = floor(sigma / 8)` per axis: the low-resolution blur then has
 *    sigma_L = sigma / k >= 8 px. A bilinear read of a Gaussian-smoothed signal errs by at most 0.030 / sigma_L^2 of its
 *    range (under 0.0005, below half an 8-bit level of 0.00196). The box average's own variance (k^2 / 12) is taken out
 *    of the low-resolution sigma, so the total blur is sigma.
 * 4. Gaussian, separable, float, radius 4 sigma_L (the truncated tail is below 7e-5), edges clamped as the render
 *    effect's `TileMode.CLAMP` does; then the outer texels are bent a quarter-step toward the true edge value (the quad's
 *    bilinear clamp holds a texel's value out to the image edge, half a cell beyond its centre).
 *
 * **Cache key.** Carries sigma, k and the matrix, so two instances differing in any resolve as independent Coil entries
 * (Coil also keys the resolved box size).
 *
 * **Hardware bitmaps.** Callers MUST build the request with `allowHardware(false)` ([Bitmap.getPixels] throws on them).
 */
internal class GaussianBlurTransformation(
    private val sigmaPx: Float,
    private val colourMatrix: FloatArray? = null,
) : Transformation() {
    /** The reduction per axis (>= 1); the low-resolution sigma is `sigmaPx / k` at least [MIN_LOW_RES_SIGMA]. */
    val k: Int = max(1, floor(sigmaPx / MIN_LOW_RES_SIGMA).toInt())

    override val cacheKey: String = "GaussianBlur-s=$sigmaPx-k=$k-m=${colourMatrix?.joinToString(",") ?: "none"}"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val src = if (input.config == Bitmap.Config.ARGB_8888) input else input.copy(Bitmap.Config.ARGB_8888, false)
        val boxW = (size.width as? Dimension.Pixels)?.px ?: src.width
        val boxH = (size.height as? Dimension.Pixels)?.px ?: src.height
        // Step 1: the centre crop of the source to the box's aspect.
        var cw = src.width
        var ch = src.height
        if (cw.toLong() * boxH > ch.toLong() * boxW) cw = max(1, (ch.toLong() * boxW / boxH).toInt())
        else ch = max(1, (cw.toLong() * boxH / boxW).toInt())
        val x0 = (src.width - cw) / 2
        val y0 = (src.height - ch) / 2

        val lw = max(1, ceil(boxW.toFloat() / k).toInt())
        val lh = max(1, ceil(boxH.toFloat() / k).toInt())
        // Steps 2 and 3: colour, premultiply, area-average horizontally (cw -> lw) then vertically (ch -> lh).
        val wide = FloatArray(lw * ch * 4)
        val row = FloatArray(cw * 4)
        // The source is read a row at a time, never held whole as a crop.
        val srcRow = IntArray(cw)
        for (y in 0 until ch) {
            src.getPixels(srcRow, 0, cw, x0, y0 + y, cw, 1)
            for (x in 0 until cw) premultiplied(srcRow[x], row, x * 4)
            reduce(row, 4, cw, wide, y * lw * 4, 4, lw)
        }
        val low = FloatArray(lw * lh * 4)
        val col = FloatArray(ch * 4)
        val colOut = FloatArray(lh * 4)
        for (x in 0 until lw) {
            for (y in 0 until ch) System.arraycopy(wide, (y * lw + x) * 4, col, y * 4, 4)
            reduce(col, 4, ch, colOut, 0, 4, lh)
            for (y in 0 until lh) System.arraycopy(colOut, y * 4, low, (y * lw + x) * 4, 4)
        }
        // Step 4: the Gaussian at low resolution, in each axis's own sigma (the box width and height need not divide by k).
        val kx = boxW.toFloat() / lw
        val ky = boxH.toFloat() / lh
        gaussian(low, lw, lh, lowSigma(kx), horizontal = true)
        gaussian(low, lw, lh, lowSigma(ky), horizontal = false)
        bendEdges(low, lw, lh)

        val out = IntArray(lw * lh)
        for (i in out.indices) out[i] = unpremultiplied(low, i * 4)
        val bitmap = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(out, 0, lw, 0, 0, lw, lh)
        return bitmap
    }

    /** sigma_L for a reduction of [kAxis] box px per low-resolution px: the box average's variance is taken out. */
    private fun lowSigma(kAxis: Float): Float = sqrt(max(1e-6f, sigmaPx * sigmaPx - kAxis * kAxis / 12f)) / kAxis

    /** Pixel [argb] (non-premultiplied) through the matrix, clamped, premultiplied, into [dst] at [at]: r, g, b, a in 0..255. */
    private fun premultiplied(argb: Int, dst: FloatArray, at: Int) {
        var a = (argb ushr 24).toFloat()
        var r = ((argb shr 16) and 0xFF).toFloat()
        var g = ((argb shr 8) and 0xFF).toFloat()
        var b = (argb and 0xFF).toFloat()
        val m = colourMatrix
        if (m != null) {
            val nr = m[0] * r + m[1] * g + m[2] * b + m[3] * a + m[4]
            val ng = m[5] * r + m[6] * g + m[7] * b + m[8] * a + m[9]
            val nb = m[10] * r + m[11] * g + m[12] * b + m[13] * a + m[14]
            val na = m[15] * r + m[16] * g + m[17] * b + m[18] * a + m[19]
            r = clamp8(nr)
            g = clamp8(ng)
            b = clamp8(nb)
            a = clamp8(na)
        }
        val f = a / 255f
        dst[at] = r * f
        dst[at + 1] = g * f
        dst[at + 2] = b * f
        dst[at + 3] = a
    }

    private fun clamp8(v: Float): Float = min(255f, max(0f, v.roundToInt().toFloat()))

    private fun unpremultiplied(low: FloatArray, at: Int): Int {
        val a = low[at + 3]
        if (a <= 0.5f) return 0
        val f = 255f / a
        val ai = a.roundToInt().coerceIn(0, 255)
        val r = (low[at] * f).roundToInt().coerceIn(0, 255)
        val g = (low[at + 1] * f).roundToInt().coerceIn(0, 255)
        val b = (low[at + 2] * f).roundToInt().coerceIn(0, 255)
        return (ai shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** Area-average [srcLen] samples of [stride] floats at [src] into [dstLen] bins at [dst] + [dstOff]: bin i spans [i, i+1) * srcLen / dstLen. */
    private fun reduce(src: FloatArray, stride: Int, srcLen: Int, dst: FloatArray, dstOff: Int, dstStride: Int, dstLen: Int) {
        val span = srcLen.toFloat() / dstLen
        for (i in 0 until dstLen) {
            val s0 = i * span
            val s1 = min(srcLen.toFloat(), (i + 1) * span)
            var acc0 = 0f
            var acc1 = 0f
            var acc2 = 0f
            var acc3 = 0f
            var p = floor(s0).toInt()
            while (p < srcLen && p < s1) {
                val w = min(p + 1f, s1) - max(p.toFloat(), s0)
                if (w > 0f) {
                    acc0 += src[p * stride] * w
                    acc1 += src[p * stride + 1] * w
                    acc2 += src[p * stride + 2] * w
                    acc3 += src[p * stride + 3] * w
                }
                p++
            }
            val inv = 1f / (s1 - s0)
            dst[dstOff + i * dstStride] = acc0 * inv
            dst[dstOff + i * dstStride + 1] = acc1 * inv
            dst[dstOff + i * dstStride + 2] = acc2 * inv
            dst[dstOff + i * dstStride + 3] = acc3 * inv
        }
    }

    /**
     * The caller's bilinear quad clamps in the outer half cell, where a texel's value holds from the image's edge to the
     * texel's centre while the true blur keeps changing (by half the step to the next texel). Each outer texel is moved a
     * quarter of its step to its neighbour toward the true value at the edge, which halves the worst error in that half cell
     * (and in the cell inside it) at no cost elsewhere: a flat image has no step to bend by.
     */
    private fun bendEdges(img: FloatArray, w: Int, h: Int) {
        if (w >= 2) for (y in 0 until h) {
            val l = y * w * 4
            val r = (y * w + w - 1) * 4
            for (c in 0 until 4) {
                val a = img[l + c]
                val z = img[r + c]
                img[l + c] = a - (img[l + 4 + c] - a) * 0.25f
                img[r + c] = z - (img[r - 4 + c] - z) * 0.25f
            }
        }
        if (h >= 2) for (x in 0 until w) {
            val t = x * 4
            val b = ((h - 1) * w + x) * 4
            for (c in 0 until 4) {
                val a = img[t + c]
                val z = img[b + c]
                img[t + c] = a - (img[t + w * 4 + c] - a) * 0.25f
                img[b + c] = z - (img[b - w * 4 + c] - z) * 0.25f
            }
        }
    }

    /** One separable Gaussian pass over [img] ([w] x [h], four floats a pixel), edges clamped, in place. */
    private fun gaussian(img: FloatArray, w: Int, h: Int, sigma: Float, horizontal: Boolean) {
        val radius = max(1, ceil(KERNEL_SIGMAS * sigma).toInt())
        val kernel = FloatArray(2 * radius + 1)
        var sum = 0f
        for (i in -radius..radius) {
            val v = exp(-0.5f * i * i / (sigma * sigma))
            kernel[i + radius] = v
            sum += v
        }
        for (i in kernel.indices) kernel[i] /= sum
        val lineLen = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val line = FloatArray(lineLen * 4)
        for (l in 0 until lines) {
            for (i in 0 until lineLen) {
                val at = (if (horizontal) l * w + i else i * w + l) * 4
                line[i * 4] = img[at]
                line[i * 4 + 1] = img[at + 1]
                line[i * 4 + 2] = img[at + 2]
                line[i * 4 + 3] = img[at + 3]
            }
            for (i in 0 until lineLen) {
                var a0 = 0f
                var a1 = 0f
                var a2 = 0f
                var a3 = 0f
                for (t in -radius..radius) {
                    val j = (i + t).coerceIn(0, lineLen - 1)
                    val wgt = kernel[t + radius]
                    a0 += line[j * 4] * wgt
                    a1 += line[j * 4 + 1] * wgt
                    a2 += line[j * 4 + 2] * wgt
                    a3 += line[j * 4 + 3] * wgt
                }
                val at = (if (horizontal) l * w + i else i * w + l) * 4
                img[at] = a0
                img[at + 1] = a1
                img[at + 2] = a2
                img[at + 3] = a3
            }
        }
    }

    companion object {
        /** The least low-resolution sigma, px: it bounds the bilinear read's error under half an 8-bit level. */
        const val MIN_LOW_RES_SIGMA = 8f

        /** The kernel's radius in sigmas. */
        const val KERNEL_SIGMAS = 4f
    }
}
