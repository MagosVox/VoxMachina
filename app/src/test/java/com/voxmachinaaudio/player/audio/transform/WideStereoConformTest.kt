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
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Chosen Measure Campaign I, G1 fold 2 (Scrutator P0): the ONE Wide stereo conform per source,
 * `TransformationFactory.conformToWidePair`, and its policy predicate `wideStereoConformApplies`. Plain JVM; the fake
 * source is a deterministic frame list (no mocking framework). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideStereoConformTest {

    private class FrameSource(
        override val channelCount: Int,
        private val frames: List<FloatArray>,
        override val sampleRateHz: Int = 48_000,
    ) : PcmFloatSource {
        override val sourceBitDepth: Int = 24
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

    private fun conformWire2(source: PcmFloatSource): PcmFloatSource = TransformationFactory.conformToWidePair(source, 2)

    private val c = DownmixCoefficients.CENTER_ATTEN
    private val s = DownmixCoefficients.SURROUND_ATTEN

    private fun readOne(source: PcmFloatSource): FloatArray {
        val out = FloatArray(2)
        assertEquals(1, source.readInterleaved(out, 1))
        return out
    }

    /**
     * TA1 (what tested): `conformToWidePair` (wire 2) on a 2-channel source returns the very same instance (identity), and on a
     *   1-channel source returns a 2-channel source whose frame is the input sample in both channels (mono fan-out), at the
     *   input's sample rate.
     * TA2 (user-observable): a stereo file under Wide plays untouched; a mono file under Wide is heard centred, equally in
     *   both ears, at its own rate.
     * TA3 (semantics): Chosen Measure G-1 / fold 2 (every Wide source is stereo before it reaches the swappable); the stereo
     *   pass-through preserves the bit-perfect charter (no stage on a stereo source).
     */
    @Test
    fun `stereo passes through as the same instance and mono fans out`() {
        val stereo = FrameSource(2, listOf(floatArrayOf(0.25f, -0.5f)))
        assertSame(stereo, conformWire2(stereo))

        val mono = conformWire2(FrameSource(1, listOf(floatArrayOf(0.375f)), sampleRateHz = 44_100))
        assertEquals(2, mono.channelCount)
        assertEquals(44_100, mono.sampleRateHz)
        val out = readOne(mono)
        assertEquals(0.375f, out[0], 0f)
        assertEquals(0.375f, out[1], 0f)
    }

    /**
     * TA1 (what tested): `conformToWidePair` (wire 2) on 3.0 and 5.1 sources with distinct per-channel values (LFE non-zero), then
     *   with every channel at +1.0 and -1.0; asserts each output equals the BS.775 ratios times the layout NORM gain within
     *   1e-6, the LFE is dropped, and the full-scale frame lands at +-1.0 with `diagnostics().clippedSamples == 0` (the
     *   result is the fixed-normalise downmix behind the counted clamp guard).
     * TA2 (user-observable): a surround file under Wide is folded with its balance kept and never clips, whichever surround
     *   layout it is.
     * TA3 (semantics): Chosen Measure G-1 (fixed per-layout NORM gain, ratios preserved, counted clamp as a guard) carried
     *   to the per-source conform of fold 2.
     */
    @Test
    fun `three zero and five one fold at the ratios times the norm gain and never clip`() {
        val g3 = DownmixCoefficients.THREE_ZERO_NORM_GAIN
        val g5 = DownmixCoefficients.FIVE_ONE_NORM_GAIN

        val f3 = floatArrayOf(0.30f, -0.20f, 0.50f)
        val o3 = readOne(conformWire2(FrameSource(3, listOf(f3))))
        assertEquals((f3[0] + c * f3[2]) * g3, o3[0], 1e-6f)
        assertEquals((f3[1] + c * f3[2]) * g3, o3[1], 1e-6f)

        val f5 = floatArrayOf(0.30f, -0.20f, 0.50f, 0.90f, 0.10f, -0.40f)
        val c5 = conformWire2(FrameSource(6, listOf(f5)))
        assertEquals(2, c5.channelCount)
        val o5 = readOne(c5)
        assertEquals((f5[0] + c * f5[2] + s * f5[4]) * g5, o5[0], 1e-6f)
        assertEquals((f5[1] + c * f5[2] + s * f5[5]) * g5, o5[1], 1e-6f)

        for (sign in listOf(1.0f, -1.0f)) {
            for (n in listOf(3, 6)) {
                val src = conformWire2(FrameSource(n, listOf(FloatArray(n) { sign })))
                val out = readOne(src)
                for (i in 0..1) {
                    assertTrue("$n ch sign=$sign out[$i]=${out[i]}", Math.abs(out[i]) <= 1.0f)
                    assertEquals("$n ch sign=$sign out[$i]", sign.toDouble(), out[i].toDouble(), 1e-6)
                }
                val clips = (src as MultichannelToStereoPcmSource).diagnostics().clippedSamples
                assertEquals("$n ch sign=$sign clipped", 0L, clips)
            }
        }
    }

    /**
     * TA1 (what tested): `conformToWidePair` (wire 2) on 4-, 5-, 7- and 8-channel sources; asserts each throws
     *   IllegalArgumentException, and that 4 channels refuses with the same message as `conformChannelsToStereo`.
     * TA2 (user-observable): a layout Wide cannot fold is never played as garbled stereo; the classifier refuses it by name
     *   before any source is conformed, and this refusal is the backstop.
     * TA3 (semantics): Chosen Measure G-1 (only 3.0 and 5.1 fold) and the Modulated conform precedent (callers reach the
     *   conform only after the classifier admitted).
     */
    @Test
    fun `layouts with no stereo mixdown are refused`() {
        for (n in listOf(4, 5, 7, 8)) {
            try {
                conformWire2(FrameSource(n, listOf(FloatArray(n))))
                fail("$n channels must be refused")
            } catch (expected: IllegalArgumentException) {
                // refused
            }
        }
        val wide = runCatching { conformWire2(FrameSource(4, emptyList())) }.exceptionOrNull()
        val modulated = runCatching { TransformationFactory.conformChannelsToStereo(FrameSource(4, emptyList())) }.exceptionOrNull()
        assertEquals(modulated?.message, wide?.message)
    }

    /**
     * TA1 (what tested): `wideStereoConformApplies` for every [FidelityPolicy] value; true for WIDE and false for each other.
     * TA2 (user-observable): Source Matching and Bit-Perfect listeners keep their sources exactly as before (no new stereo
     *   stage); only a Wide listener's sources are conformed.
     * TA3 (semantics): fold 2 Logis P1-1 (the policy decision is one JVM-pinnable predicate read at every conform site) and
     *   the bit-perfect charter (no transformation outside Wide's declared downmix).
     */
    @Test
    fun `the conform applies under wide only`() {
        for (policy in FidelityPolicy.values()) {
            assertEquals("$policy", policy == FidelityPolicy.WIDE, wideStereoConformApplies(policy))
        }
    }

    private fun wire1(source: PcmFloatSource): PcmFloatSource = TransformationFactory.conformToWidePair(source, 1)

    /**
     * TA1 (what tested): `conformToWidePair(…, 1)` on a 1-channel source returns the same instance (identity); on a 2-channel
     *   source returns a 1-channel `StereoToMonoPcmSource` whose sample is (l + r) * 0.5f; on a 3.0 and a 5.1 source with
     *   distinct per-channel values returns 1 channel equal to the fixed-normalised downmix then (l + r) * 0.5f within 1e-6.
     *   The rate is carried.
     * TA2 (user-observable): on a mono-only DAC under Wide a mono file plays untouched, a stereo file is heard as its centred
     *   sum, and a surround file is heard as its stereo fold summed, each at its own rate and balance.
     * TA3 (semantics): Chosen Measure G-4 (one mono wire; every source folded to it) over G-1 (3.0/5.1 fold with the fixed
     *   per-layout NORM gain); the bit-perfect charter (mono source on a mono wire has no stage).
     */
    @Test
    fun `wire one folds each source to one channel and a mono source is untouched`() {
        val mono = FrameSource(1, listOf(floatArrayOf(0.375f)))
        assertSame(mono, wire1(mono))

        val st = wire1(FrameSource(2, listOf(floatArrayOf(0.25f, -0.5f)), sampleRateHz = 44_100))
        assertEquals(1, st.channelCount)
        assertEquals(44_100, st.sampleRateHz)
        assertEquals((0.25f + -0.5f) * 0.5f, readN(st, 1)[0], 0f)

        val g3 = DownmixCoefficients.THREE_ZERO_NORM_GAIN
        val f3 = floatArrayOf(0.30f, -0.20f, 0.50f)
        val o3 = readN(wire1(FrameSource(3, listOf(f3))), 1)[0]
        assertEquals(((f3[0] + c * f3[2]) * g3 + (f3[1] + c * f3[2]) * g3) * 0.5f, o3, 1e-6f)

        val g5 = DownmixCoefficients.FIVE_ONE_NORM_GAIN
        val f5 = floatArrayOf(0.30f, -0.20f, 0.50f, 0.90f, 0.10f, -0.40f)
        val src5 = wire1(FrameSource(6, listOf(f5)))
        assertEquals(1, src5.channelCount)
        val l = (f5[0] + c * f5[2] + s * f5[4]) * g5
        val r = (f5[1] + c * f5[2] + s * f5[5]) * g5
        assertEquals((l + r) * 0.5f, readN(src5, 1)[0], 1e-6f)
    }

    private fun readN(source: PcmFloatSource, frames: Int): FloatArray {
        val out = FloatArray(frames * source.channelCount)
        assertEquals(frames, source.readInterleaved(out, frames))
        return out
    }

    /**
     * TA1 (what tested): `conformToWidePair(…, 1)` on 3.0 and 5.1 sources with every channel at +1.0 and at -1.0 (all one
     *   sign, full scale); asserts |out| <= 1.0, out == sign within 1e-6, and `clippedSamples == 0` on BOTH stages (the
     *   `StereoToMonoPcmSource` and the `MultichannelToStereoPcmSource` beneath it). Also refuses 4, 5, 7 and 8 channels
     *   with IllegalArgumentException, and refuses a wire count other than 1 or 2.
     * TA2 (user-observable): the loudest surround master folded all the way to mono never clips; layouts that cannot fold are
     *   never played as a wrong subset of channels.
     * TA3 (semantics): Chosen Measure G-4 ("never clipping, fixed gain") and G-1 (only 3.0 and 5.1 fold).
     */
    @Test
    fun `wire one full scale never clips on either stage and unfoldable layouts are refused`() {
        for (sign in listOf(1.0f, -1.0f)) {
            for (n in listOf(3, 6)) {
                val src = wire1(FrameSource(n, listOf(FloatArray(n) { sign })))
                val out = readN(src, 1)[0]
                assertTrue("$n ch sign=$sign out=$out", Math.abs(out) <= 1.0f)
                assertEquals("$n ch sign=$sign", sign.toDouble(), out.toDouble(), 1e-6)
                val mono = src as StereoToMonoPcmSource
                assertEquals("$n ch sign=$sign mono stage clipped", 0L, mono.diagnostics().clippedSamples)
                assertEquals("$n ch sign=$sign downmix stage clipped", 0L,
                    (mono.upstream as MultichannelToStereoPcmSource).diagnostics().clippedSamples)
            }
        }
        for (n in listOf(4, 5, 7, 8)) {
            try {
                wire1(FrameSource(n, listOf(FloatArray(n))))
                fail("$n channels must be refused at wire 1")
            } catch (expected: IllegalArgumentException) {
                // refused
            }
        }
        try {
            TransformationFactory.conformToWidePair(FrameSource(2, emptyList()), 3)
            fail("wire 3 must be refused")
        } catch (expected: IllegalArgumentException) {
            // refused
        }
    }

    /**
     * TA1 (what tested): `wideConformStages(channelCount, wireChannels)` for every channel count 1..8 at wire 2 (the fold-2
     *   lists: 1 -> [DUPLICATE_MONO_TO_STEREO], 2 -> [], 3/6 -> [DOWNMIX_TO_STEREO]) and at wire 1 (1 -> [], 2 -> [FOLD_TO_MONO],
     *   3/6 -> [DOWNMIX_TO_STEREO, FOLD_TO_MONO]), in that order.
     * TA2 (user-observable): the Pipeline Card names exactly the folds the player applied to the current track: a surround
     *   file on a mono-only DAC is listed as a downmix then a fold, a mono file on it as nothing.
     * TA3 (semantics): Chosen Measure G-4 (disclosure: DOWNMIX_TO_STEREO then FOLD_TO_MONO) and fidelity truth (the card
     *   names what was done); queue.TR6 (readout follows the conform).
     */
    @Test
    fun `conform stages name the downmix then the fold at wire one and are unchanged at wire two`() {
        val dup = TransformationRequirement.DUPLICATE_MONO_TO_STEREO
        val down = TransformationRequirement.DOWNMIX_TO_STEREO
        val fold = TransformationRequirement.FOLD_TO_MONO
        assertEquals(listOf(dup), TransformationFactory.wideConformStages(1, 2))
        assertEquals(emptyList<TransformationRequirement>(), TransformationFactory.wideConformStages(2, 2))
        assertEquals(listOf(down), TransformationFactory.wideConformStages(3, 2))
        assertEquals(listOf(down), TransformationFactory.wideConformStages(6, 2))
        assertEquals(emptyList<TransformationRequirement>(), TransformationFactory.wideConformStages(1, 1))
        assertEquals(listOf(fold), TransformationFactory.wideConformStages(2, 1))
        assertEquals(listOf(down, fold), TransformationFactory.wideConformStages(3, 1))
        assertEquals(listOf(down, fold), TransformationFactory.wideConformStages(6, 1))
    }
}
