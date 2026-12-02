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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion, R55 -- the shared stack-blur kernel against the algorithm as it stood before the
 * refactor (`git show HEAD:.../StackBlurTransformation.kt`, copied below as the REFERENCE, minus its dead lookup tables).
 *
 * TA1: on a fixed pseudo-random 41 x 29 picture, [StackBlurKernel.blur] and [StackBlurTransformation] leave exactly the
 *   bytes the old per-bitmap algorithm left, at radii 1, 3, 8 and 20 (the old sum arrays were the picture's size, the new
 *   ones the window's: the output must not move), and a one-channel picture (the light fields' coverage in the low byte)
 *   blurs alike. A blur that did nothing is excluded (the output differs from the input).
 * TA2: the ambient's fallback blur and the Cog's silhouette (both `StackBlurTransformation`) are unchanged.
 * TA3: R55 "output unchanged". NOT covered: the pixels of any real cover.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StackBlurKernelTest {

    private val w = 41
    private val h = 29

    private fun picture(): IntArray {
        val rng = Random(2026)
        return IntArray(w * h) { rng.nextInt() }
    }

    @Test
    fun theKernelLeavesTheBytesTheOldAlgorithmLeft() {
        for (r in intArrayOf(1, 3, 8, 20)) {
            val src = picture()
            val want = src.copyOf().also { referenceStackBlur(it, w, h, r) }
            val got = src.copyOf().also { StackBlurKernel.blur(it, w, h, r) }
            assertArrayEquals("radius $r", want, got)
            assertTrue("radius $r: the blur did something", !src.contentEquals(got))
        }
    }

    @Test
    fun theTransformationLeavesTheBytesTheOldAlgorithmLeft() {
        for (r in intArrayOf(1, 5, 12)) {
            val src = picture()
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap.setPixels(src, 0, w, 0, 0, w, h)
            val out = runBlocking { StackBlurTransformation(r).transform(bitmap, Size(w, h)) }
            val got = IntArray(w * h)
            out.getPixels(got, 0, w, 0, 0, w, h)
            val want = src.copyOf().also { referenceStackBlur(it, w, h, r) }
            assertArrayEquals("radius $r", want, got)
        }
    }

    @Test
    fun aSingleChannelFieldBlursAlike() {
        val rng = Random(9)
        val src = IntArray(w * h) { rng.nextInt(256) }
        val want = src.copyOf().also { referenceStackBlur(it, w, h, 6) }
        val got = src.copyOf().also { StackBlurKernel.blur(it, w, h, 6) }
        assertArrayEquals(want, got)
    }

    /**
     * TA1 (R57): [StackBlurKernel.blurAlpha] (one channel, bytes [stride] apart, an optional per-column gain) agrees byte for
     *   byte with the 4-channel [StackBlurKernel.blur] on the same one channel in the low byte: with a stride wider than
     *   the width (the padding bytes are left as they were), with no gain and with a column gain (the 4-channel result
     *   times the gain, rounded), and where the radius exceeds the width, the height, or both.
     * TA2: the light fields' blur (the lit mask, the blooms) is the same blur the ambient's stack kernel makes.
     * TA3: R57. NOT covered: a real field.
     */
    @Test
    fun theOneChannelStridedBlurAgreesWithTheFourChannelBlur_includingARadiusBeyondTheImage() {
        for ((cw, ch, r) in listOf(Triple(23, 17, 4), Triple(7, 5, 9), Triple(5, 19, 8), Triple(21, 4, 10))) {
            val rng = Random(cw * 100 + ch)
            val vals = IntArray(cw * ch) { rng.nextInt(256) }
            val stride = cw + 5
            val pad = 0x5A.toByte()
            for (gain in listOf<FloatArray?>(null, FloatArray(cw) { 0.25f + 0.75f * it / cw })) {
                val bytes = ByteArray(stride * ch) { pad }
                for (y in 0 until ch) for (x in 0 until cw) bytes[y * stride + x] = vals[y * cw + x].toByte()
                StackBlurKernel.blurAlpha(bytes, cw, ch, stride, r, gain)
                val four = vals.copyOf().also { StackBlurKernel.blur(it, cw, ch, r) }
                for (y in 0 until ch) {
                    for (x in 0 until cw) {
                        val base = four[y * cw + x] and 0xff
                        val want = if (gain == null) base else (base * gain[x] + 0.5f).toInt()
                        assertEquals("${cw}x$ch r=$r gain=${gain != null} at ($x,$y)", want, bytes[y * stride + x].toInt() and 0xff)
                    }
                    for (x in cw until stride) assertEquals("the padding is untouched", pad, bytes[y * stride + x])
                }
            }
        }
    }

    /** The pre-R55 `StackBlurTransformation.stackBlur`, verbatim in its arithmetic; the sum arrays are the picture's size as they were. */
    private fun referenceStackBlur(pix: IntArray, w: Int, h: Int, radius: Int) {
        val r = radius
        val wm = w - 1
        val hm = h - 1
        val wh = w * h
        val div = r + r + 1
        val vmin = IntArray(maxOf(w, h))
        val rSum = IntArray(wh)
        val gSum = IntArray(wh)
        val bSum = IntArray(wh)
        val aSum = IntArray(wh)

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
                pix[yOffset + x] = ((rTotal / divisor) shl 24) or ((gTotal / divisor) shl 16) or ((bTotal / divisor) shl 8) or (aTotal / divisor)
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
                pix[y * w + x] = ((rTotal / divisor) shl 24) or ((gTotal / divisor) shl 16) or ((bTotal / divisor) shl 8) or (aTotal / divisor)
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
}
