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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G1 fold (ruling G-1 "Yes, downmix"): the fixed per-layout NORM gain of the Wide mixdown
 * ([MultichannelToStereoPcmSource] with `fixedNormalize = true`, built by `TransformationFactory.applyIfNeeded` under
 * Wide), driven through the real transform, the real factory entry and the real Modulated conform. Plain JVM; the fake
 * source is a deterministic frame list (no mocking framework), as in [MultichannelDownmixTest].
 *
 * Not provable here: that `SessionFactory.createSession` passes `fixedNormalize = (fidelityPolicy == WIDE)` (the session
 * build needs a USB device and connection); the factory entry it calls is proven below for both values.
 */
class MultichannelFixedNormalizeTest {

    private class FrameSource(
        override val channelCount: Int,
        private val frames: List<FloatArray>,
    ) : PcmFloatSource {
        override val sampleRateHz: Int = 48_000
        override val sourceBitDepth: Int = 32
        private var position = 0
        override val isExhausted: Boolean get() = position >= frames.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, frames.size - position)
            var o = 0
            for (f in position until position + n) for (s in frames[f]) target[o++] = s
            position += n
            return n
        }
        override fun close() {}
    }

    private val c = DownmixCoefficients.CENTER_ATTEN
    private val s = DownmixCoefficients.SURROUND_ATTEN

    private fun run(layout: ChannelLayout, frame: FloatArray, normalize: Boolean?, clamp: Boolean? = null): Pair<FloatArray, Long> {
        val src = FrameSource(frame.size, listOf(frame))
        val t = when {
            normalize == null && clamp == null -> MultichannelToStereoPcmSource(src, layout)
            clamp == null -> MultichannelToStereoPcmSource(src, layout, fixedNormalize = normalize!!)
            else -> MultichannelToStereoPcmSource(src, layout, clampToUnity = clamp, fixedNormalize = normalize ?: false)
        }
        val out = FloatArray(2)
        assertEquals(1, t.readInterleaved(out, 1))
        return out to t.diagnostics().clippedSamples
    }

    /**
     * TA1 (what tested): the NORM gain constants against their defining formula (3.0: 1/(1+1/sqrt2); 5.1: 1/(1+2/sqrt2)),
     *   and the worst-case sum of full-scale inputs times the gain: for 3.0 `(1 + CENTER_ATTEN) * gain` and for 5.1
     *   `(1 + CENTER_ATTEN + SURROUND_ATTEN) * gain`, each within one float ulp of 1.0 and never above it by more.
     * TA2 (user-observable): a loud surround recording folded to stereo under Wide cannot be pushed past full scale by
     *   the fold itself; the gain is chosen so the loudest possible frame lands exactly at full scale.
     * TA3 (semantics): Chosen Measure G-1 (a fixed per-layout scale on top of the BS.775 ratios; no dynamic
     *   normalisation, so the same recording always folds the same way).
     */
    @Test
    fun `the norm gains are the reciprocal of the worst case sum`() {
        val r2 = Math.sqrt(2.0)
        assertEquals(1.0 / (1.0 + 1.0 / r2), DownmixCoefficients.THREE_ZERO_NORM_GAIN.toDouble(), 1e-7)
        assertEquals(1.0 / (1.0 + 2.0 / r2), DownmixCoefficients.FIVE_ONE_NORM_GAIN.toDouble(), 1e-7)
        val three = (1.0 + c) * DownmixCoefficients.THREE_ZERO_NORM_GAIN
        val five = (1.0 + c + s) * DownmixCoefficients.FIVE_ONE_NORM_GAIN
        assertEquals(1.0, three, 1e-6)
        assertEquals(1.0, five, 1e-6)
    }

    /**
     * TA1 (what tested): with `fixedNormalize = true`, a 3.0 frame and a 5.1 frame with EVERY channel at +1.0, and their
     *   negations at -1.0 (the 5.1 LFE included), through the default counted clamp; asserts both outputs have
     *   |out| <= 1.0 and `diagnostics().clippedSamples == 0`, and equal 1.0 within 1e-6 (the worst case lands at full
     *   scale, not below it). Control: the same frames WITHOUT `fixedNormalize` clamp at 1.0 and count their clamps.
     * TA2 (user-observable): a surround file at full scale in every channel is heard folded to stereo without a clipped
     *   sample and without the counted-clip warning; it is no quieter than it must be.
     * TA3 (semantics): Chosen Measure G-1 (the mixdown NEVER clips; the counted clamp stays as a guard, not a mechanism)
     *   and CI-8 (the default construction is unchanged: still the BS.775 matrix and the clamp).
     */
    @Test
    fun `fixed normalize never clips a full scale frame in either layout`() {
        for (sign in listOf(1.0f, -1.0f)) {
            for ((layout, n) in listOf(ChannelLayout.THREE_POINT_ZERO to 3, ChannelLayout.FIVE_POINT_ONE to 6)) {
                val frame = FloatArray(n) { sign }
                val (out, clips) = run(layout, frame, normalize = true)
                for (i in 0..1) {
                    assertTrue("$layout sign=$sign out[$i]=${out[i]}", Math.abs(out[i]) <= 1.0f)
                    assertEquals("$layout sign=$sign out[$i]", sign.toDouble(), out[i].toDouble(), 1e-6)
                }
                assertEquals("$layout sign=$sign clipped", 0L, clips)
                // Control: the default construction is the unnormalised matrix, clamped and counted.
                val (plain, plainClips) = run(layout, frame, normalize = null)
                assertEquals(sign, plain[0], 0.0f)
                assertEquals("$layout default counts its clamps", 2L, plainClips)
            }
        }
    }

    /**
     * TA1 (what tested): with `fixedNormalize = true`, ordinary (non-clipping) 3.0 and 5.1 frames with distinct per-channel
     *   values, including a non-zero LFE; asserts each output sample equals the BS.775 matrix (L + C*CENTER_ATTEN [+ LS*
     *   SURROUND_ATTEN], right likewise) times the layout's NORM gain within 1e-6, the LFE is dropped, and the L:R ratio of
     *   a hard-left frame is preserved (the right output stays 0).
     * TA2 (user-observable): the fold keeps the recording's balance and relative levels (centre, surround, left against
     *   right); it only scales the whole mix by one fixed amount.
     * TA3 (semantics): Chosen Measure G-1 (ratios preserved, a fixed scale only) over the BS.775 coefficients the
     *   existing `MultichannelDownmixTest` pins.
     */
    @Test
    fun `fixed normalize preserves the matrix ratios and scales by the layout gain`() {
        val g3 = DownmixCoefficients.THREE_ZERO_NORM_GAIN
        val g5 = DownmixCoefficients.FIVE_ONE_NORM_GAIN
        val f3 = floatArrayOf(0.30f, -0.20f, 0.50f)
        val (o3, k3) = run(ChannelLayout.THREE_POINT_ZERO, f3, normalize = true)
        assertEquals((f3[0] + c * f3[2]) * g3, o3[0], 1e-6f)
        assertEquals((f3[1] + c * f3[2]) * g3, o3[1], 1e-6f)
        assertEquals(0L, k3)

        val f5 = floatArrayOf(0.30f, -0.20f, 0.50f, 0.90f, 0.10f, -0.40f)
        val (o5, k5) = run(ChannelLayout.FIVE_POINT_ONE, f5, normalize = true)
        assertEquals((f5[0] + c * f5[2] + s * f5[4]) * g5, o5[0], 1e-6f)
        assertEquals((f5[1] + c * f5[2] + s * f5[5]) * g5, o5[1], 1e-6f)
        assertEquals(0L, k5)

        val hardLeft = floatArrayOf(0.8f, 0f, 0f, 0f, 0f, 0f)
        val (ol, _) = run(ChannelLayout.FIVE_POINT_ONE, hardLeft, normalize = true)
        assertEquals(0.8f * g5, ol[0], 1e-6f)
        assertEquals(0f, ol[1], 0f)
    }

    /**
     * TA1 (what tested): [TransformationFactory.conformToWidePair] (the Wide build, fixedNormalize) and [TransformationFactory.applyIfNeeded] (default, unnormalised; fold 4 removed its fixedNormalize parameter) on a 6-channel full-scale
     *   source, once with `fixedNormalize = true` and once with the default; reads the stereo output. Then
     *   [TransformationFactory.conformChannelsToStereo] (the Modulated DSD conform) on a 3-channel full-scale source.
     * TA2 (user-observable): a Wide listener's surround file is folded without clipping; a Modulated DSD listener's fold
     *   still reaches the modulator whole, where its clips are counted, exactly as before.
     * TA3 (semantics): Chosen Measure G-1 (the Wide build normalises) and its carve-out ("Modulated DSD's unclamped conform
     *   is UNCHANGED"); CI-8.
     */
    @Test
    fun `the factory normalises on request and the modulated conform is untouched`() {
        fun admission() = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            reasons = listOf(AdmissionReason.MULTICHANNEL_SOURCE),
        )
        fun fold(normalize: Boolean?): FloatArray {
            val src = FrameSource(6, listOf(FloatArray(6) { 1.0f }))
            val t = if (normalize == true) TransformationFactory.conformToWidePair(src, 2)
            else TransformationFactory.applyIfNeeded(src, admission())
            assertEquals(2, t.channelCount)
            val out = FloatArray(2)
            assertEquals(1, t.readInterleaved(out, 1))
            return out
        }
        val normalized = fold(true)
        assertEquals(1.0f, normalized[0], 1e-6f)
        assertEquals(1.0f, normalized[1], 1e-6f)
        for (default in listOf(fold(null), fold(false))) {
            assertEquals("unnormalised default clamps at full scale", 1.0f, default[0], 0.0f)
        }
        // The unclamped, unnormalised Modulated conform: 3.0 at full scale is 1 + CENTER_ATTEN, above unity.
        val three = TransformationFactory.conformChannelsToStereo(FrameSource(3, listOf(FloatArray(3) { 1.0f })))
        val out = FloatArray(2)
        assertEquals(1, three.readInterleaved(out, 1))
        assertEquals(1.0f + c, out[0], 0.0f)
        assertTrue("the Modulated conform stays above unity", out[0] > 1.5f)
    }
}
