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
import coil3.size.Size
import coil3.transform.Transformation

/**
 * A Coil 3 [Transformation] that applies a StackBlur to the decoded bitmap.
 *
 * Used on API < 31 (Android 10–11) where [android.graphics.RenderEffect] is unavailable.
 * The three image-based ambient styles (Blur, Dual Parallax, Prismatic) use this to deliver
 * a pre-blurred bitmap to [coil3.compose.AsyncImage], so Compose renders the blurred result
 * directly without any per-frame GPU blur cost.
 *
 * **Algorithm.** StackBlur is O(n) regardless of radius — approximately 2–4 ms on a
 * screen-resolution bitmap, sub-millisecond at half-resolution. It is visually
 * indistinguishable from a Gaussian behind a scrim + 1.5× scale + Lissajous motion.
 *
 * **Cache key.** Qualified with [radius] so that two [StackBlurTransformation] instances
 * with different radii (e.g., DualParallax deep=35 vs. near=12) resolve as independent
 * Coil memory-cache entries.
 *
 * **Hardware bitmaps.** The singleton ImageLoader sets `allowHardware(false)` globally.
 * Callers using a standalone ImageLoader MUST set `.allowHardware(false)` per-request;
 * [Bitmap.getPixels] throws [IllegalStateException] on HARDWARE-config bitmaps (supported
 * from API 26).
 */
internal class StackBlurTransformation(private val radius: Int) : Transformation() {

    override val cacheKey: String = "StackBlur-$radius"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        if (radius < 1) return input

        // Ensure we have a mutable ARGB_8888 bitmap — HARDWARE bitmaps cannot be read via
        // getPixels(); non-ARGB_8888 configs may lose precision. Copy only when necessary.
        val src: Bitmap = if (input.config == Bitmap.Config.ARGB_8888 && input.isMutable) {
            input
        } else {
            input.copy(Bitmap.Config.ARGB_8888, true)
        }

        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        StackBlurKernel.blur(pixels, w, h, radius)

        src.setPixels(pixels, 0, w, 0, 0, w, h)
        return src
    }
}

/**
 * The stack-blur kernel (Zhu/Ryo sliding window), on plain arrays: the one blur the Engine's pre-blurs share. The
 * transformation calls it on a decoded bitmap ([blur], four channels); the Luminous worker calls [blurAlpha] on a light
 * field.
 */
internal object StackBlurKernel {
    /**
     * Blurs [pix] (ARGB_8888 ints, [w] by [h]) in place with a stack (triangle) kernel of [radius] pixels, edges clamped.
     * Each of the four bytes is blurred alike.
     */
    @Suppress("NAME_SHADOWING")
    fun blur(pix: IntArray, w: Int, h: Int, radius: Int) {
        val r = radius
        val wm = w - 1
        val hm = h - 1
        val div = r + r + 1

        val vmin = IntArray(maxOf(w, h))

        // Sliding-window sum accumulators — one per ARGB_8888 channel.
        // Extraction order: ushr 24 = A, ushr 16 = R, ushr 8 = G, and 0xff = B.
        // Variable names (rSum/gSum/bSum/aSum) are from the original Zhu/Ryo source;
        // the round-trip is consistent (same extraction and reassembly order).
        val rSum = IntArray(div)
        val gSum = IntArray(div)
        val bSum = IntArray(div)
        val aSum = IntArray(div)

        // Horizontal pass
        for (y in 0 until h) {
            var rIn = 0; var gIn = 0; var bIn = 0; var aIn = 0
            var rOut = 0; var gOut = 0; var bOut = 0; var aOut = 0
            var rTotal = 0; var gTotal = 0; var bTotal = 0; var aTotal = 0

            val yOffset = y * w
            var p = pix[yOffset]
            var ra = (p ushr 24) and 0xff
            var ga = (p ushr 16) and 0xff
            var ba = (p ushr 8) and 0xff
            var aa = p and 0xff

            for (i in 0..r) {
                rSum[i] = ra; gSum[i] = ga; bSum[i] = ba; aSum[i] = aa
                rTotal += ra * (i + 1); gTotal += ga * (i + 1)
                bTotal += ba * (i + 1); aTotal += aa * (i + 1)
                rOut += ra; gOut += ga; bOut += ba; aOut += aa
            }
            for (i in 1..r) {
                val offset = if (i <= wm) yOffset + i else yOffset + wm
                p = pix[offset]
                ra = (p ushr 24) and 0xff; ga = (p ushr 16) and 0xff
                ba = (p ushr 8) and 0xff; aa = p and 0xff
                rSum[i + r] = ra; gSum[i + r] = ga; bSum[i + r] = ba; aSum[i + r] = aa
                rTotal += ra * (r + 1 - i); gTotal += ga * (r + 1 - i)
                bTotal += ba * (r + 1 - i); aTotal += aa * (r + 1 - i)
                rIn += ra; gIn += ga; bIn += ba; aIn += aa
            }

            var sp = r
            var xp = r
            for (x in 0 until w) {
                val divisor = (r + 1) * (r + 1)
                pix[yOffset + x] = ((rTotal / divisor) shl 24) or
                    ((gTotal / divisor) shl 16) or
                    ((bTotal / divisor) shl 8) or
                    (aTotal / divisor)

                rTotal -= rOut; gTotal -= gOut; bTotal -= bOut; aTotal -= aOut

                val stackStart = sp + div - r
                var sir = stackStart % div
                rOut -= rSum[sir]; gOut -= gSum[sir]; bOut -= bSum[sir]; aOut -= aSum[sir]

                if (xp < wm) { ++xp; vmin[x] = xp } else vmin[x] = wm
                p = pix[yOffset + vmin[x]]
                ra = (p ushr 24) and 0xff; ga = (p ushr 16) and 0xff
                ba = (p ushr 8) and 0xff; aa = p and 0xff

                rSum[sir] = ra; gSum[sir] = ga; bSum[sir] = ba; aSum[sir] = aa
                rIn += ra; gIn += ga; bIn += ba; aIn += aa
                rTotal += rIn; gTotal += gIn; bTotal += bIn; aTotal += aIn

                sp = (sp + 1) % div
                sir = sp

                rOut += rSum[sir]; gOut += gSum[sir]; bOut += bSum[sir]; aOut += aSum[sir]
                rIn -= rSum[sir]; gIn -= gSum[sir]; bIn -= bSum[sir]; aIn -= aSum[sir]
            }
        }

        // Vertical pass
        for (x in 0 until w) {
            var rIn = 0; var gIn = 0; var bIn = 0; var aIn = 0
            var rOut = 0; var gOut = 0; var bOut = 0; var aOut = 0
            var rTotal = 0; var gTotal = 0; var bTotal = 0; var aTotal = 0

            var p = pix[x]
            var ra = (p ushr 24) and 0xff
            var ga = (p ushr 16) and 0xff
            var ba = (p ushr 8) and 0xff
            var aa = p and 0xff

            for (i in 0..r) {
                rSum[i] = ra; gSum[i] = ga; bSum[i] = ba; aSum[i] = aa
                rTotal += ra * (i + 1); gTotal += ga * (i + 1)
                bTotal += ba * (i + 1); aTotal += aa * (i + 1)
                rOut += ra; gOut += ga; bOut += ba; aOut += aa
            }
            for (i in 1..r) {
                val offset = if (i <= hm) i * w + x else hm * w + x
                p = pix[offset]
                ra = (p ushr 24) and 0xff; ga = (p ushr 16) and 0xff
                ba = (p ushr 8) and 0xff; aa = p and 0xff
                rSum[i + r] = ra; gSum[i + r] = ga; bSum[i + r] = ba; aSum[i + r] = aa
                rTotal += ra * (r + 1 - i); gTotal += ga * (r + 1 - i)
                bTotal += ba * (r + 1 - i); aTotal += aa * (r + 1 - i)
                rIn += ra; gIn += ga; bIn += ba; aIn += aa
            }

            var sp = r
            var yp = r
            for (y in 0 until h) {
                val divisor = (r + 1) * (r + 1)
                pix[y * w + x] = ((rTotal / divisor) shl 24) or
                    ((gTotal / divisor) shl 16) or
                    ((bTotal / divisor) shl 8) or
                    (aTotal / divisor)

                rTotal -= rOut; gTotal -= gOut; bTotal -= bOut; aTotal -= aOut

                val stackStart = sp + div - r
                var sir = stackStart % div
                rOut -= rSum[sir]; gOut -= gSum[sir]; bOut -= bSum[sir]; aOut -= aSum[sir]

                if (yp < hm) { ++yp; vmin[y] = yp * w + x } else vmin[y] = hm * w + x
                p = pix[vmin[y]]
                ra = (p ushr 24) and 0xff; ga = (p ushr 16) and 0xff
                ba = (p ushr 8) and 0xff; aa = p and 0xff

                rSum[sir] = ra; gSum[sir] = ga; bSum[sir] = ba; aSum[sir] = aa
                rIn += ra; gIn += ga; bIn += ba; aIn += aa
                rTotal += rIn; gTotal += gIn; bTotal += bIn; aTotal += aIn

                sp = (sp + 1) % div
                sir = sp

                rOut += rSum[sir]; gOut += gSum[sir]; bOut += bSum[sir]; aOut += aSum[sir]
                rIn -= rSum[sir]; gIn -= gSum[sir]; bIn -= bSum[sir]; aIn -= aSum[sir]
            }
        }
    }

    /**
     * The same stack blur on ONE channel, in place on [a] (bytes, rows [stride] apart, [w] by [h]), with a radius of
     * [radius] pixels and edges clamped: the arithmetic of [blur] per channel, with `2 * radius + 1` working sums and no
     * copy. [columnGain], when given (one factor per column, 0 to 1), is applied to the result in the vertical pass.
     */
    fun blurAlpha(a: ByteArray, w: Int, h: Int, stride: Int, radius: Int, columnGain: FloatArray? = null) {
        val r = radius
        val wm = w - 1
        val hm = h - 1
        val div = r + r + 1
        val divisor = (r + 1) * (r + 1)
        val sum = IntArray(div)

        for (y in 0 until h) {
            val row = y * stride
            var sumIn = 0
            var sumOut = 0
            var total = 0
            val first = a[row].toInt() and 0xff
            for (i in 0..r) {
                sum[i] = first
                total += first * (i + 1)
                sumOut += first
            }
            for (i in 1..r) {
                val v = a[row + if (i <= wm) i else wm].toInt() and 0xff
                sum[i + r] = v
                total += v * (r + 1 - i)
                sumIn += v
            }
            var sp = r
            var xp = r
            for (x in 0 until w) {
                a[row + x] = (total / divisor).toByte()
                total -= sumOut
                var sir = (sp + div - r) % div
                sumOut -= sum[sir]
                val at = if (xp < wm) ++xp else wm
                val v = a[row + at].toInt() and 0xff
                sum[sir] = v
                sumIn += v
                total += sumIn
                sp = (sp + 1) % div
                sir = sp
                sumOut += sum[sir]
                sumIn -= sum[sir]
            }
        }

        for (x in 0 until w) {
            var sumIn = 0
            var sumOut = 0
            var total = 0
            val first = a[x].toInt() and 0xff
            for (i in 0..r) {
                sum[i] = first
                total += first * (i + 1)
                sumOut += first
            }
            for (i in 1..r) {
                val v = a[(if (i <= hm) i else hm) * stride + x].toInt() and 0xff
                sum[i + r] = v
                total += v * (r + 1 - i)
                sumIn += v
            }
            val gain = columnGain?.get(x)
            var sp = r
            var yp = r
            for (y in 0 until h) {
                val out = total / divisor
                a[y * stride + x] = (if (gain == null) out else (out * gain + 0.5f).toInt()).toByte()
                total -= sumOut
                var sir = (sp + div - r) % div
                sumOut -= sum[sir]
                val at = if (yp < hm) ++yp else hm
                val v = a[at * stride + x].toInt() and 0xff
                sum[sir] = v
                sumIn += v
                total += sumIn
                sp = (sp + 1) % div
                sir = sp
                sumOut += sum[sir]
                sumIn -= sum[sir]
            }
        }
    }
}
