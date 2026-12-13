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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.HeadroomApplier
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.dsp.Bs2bReference
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Path-level proof for the crossfeed stage: a stereo buffer is read by [FloatPayloadAssembler] through a
 * `crossfeedProcessorProvider`, runs the chain, and leaves as packed 24-bit bytes; the bytes are decoded
 * and held to the independent reference in [Bs2bReference]. No production arithmetic computes an expected
 * value. The headroom constant is read only to reproduce the pre-chain gain the non-bit-perfect path applies.
 */
class FloatPayloadAssemblerCrossfeedPathTest {

    private val framesPerChunk = 256
    private val chunks = 12

    private fun specAt(rate: Int) = StreamSpec(
        sampleRateHz = rate,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 576,
    )

    /** Left: 300 Hz at 0.5 (bass, hard-pan-like). Right: 1 kHz at 0.2 (a different signal). */
    private fun program(rate: Int): FloatArray {
        val frames = framesPerChunk * chunks
        val buf = FloatArray(frames * 2)
        for (n in 0 until frames) {
            buf[2 * n] = (0.5 * sin(2.0 * PI * 300.0 * n / rate)).toFloat()
            buf[2 * n + 1] = (0.2 * sin(2.0 * PI * 1000.0 * n / rate)).toFloat()
        }
        return buf
    }

    private fun decodeS24(bytes: ByteArray, sampleCount: Int): IntArray = IntArray(sampleCount) { i ->
        val b0 = bytes[3 * i].toInt() and 0xFF
        val b1 = bytes[3 * i + 1].toInt() and 0xFF
        val b2 = bytes[3 * i + 2].toInt() // sign-extends
        (b2 shl 16) or (b1 shl 8) or b0
    }

    /** Drives the whole [input] through a fresh assembler; returns the packed output decoded to integers. */
    private fun driveAssembler(
        rate: Int,
        preset: CrossfeedPreset,
        bitPerfect: Boolean,
        input: FloatArray,
        withCrossfeed: Boolean = true,
        custom: CrossfeedVoicing = CrossfeedVoicing.of(1700, 125),
    ): IntArray {
        val spec = specAt(rate)
        val frames = input.size / 2
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(
            format = SourceFormat(sampleRateHz = rate, channelCount = 2, sourceBitDepth = 32),
            buffer = buffer,
        )
        buffer.write(input, 0, frames)
        val processor = CrossfeedProcessor(rate, preset, custom)
        val assembler = FloatPayloadAssembler(
            source = source,
            spec = spec,
            framesPerChunk = framesPerChunk,
            bitPerfect = bitPerfect,
            eqProcessorProvider = { null },
            crossfeedProcessorProvider = { if (withCrossfeed) processor else null },
            ledger = IntegrityLedger(16),
        )
        val packedBuf = ByteArray(framesPerChunk * 2 * 3)
        val out = IntArray(input.size)
        var written = 0
        repeat(chunks) {
            val result = assembler.assembleChunk(framesPerChunk, packedBuf)
            assertTrue("chunk must be produced, got $result", result is AssembleResult.Produced)
            val produced = (result as AssembleResult.Produced).framesProduced
            assertEquals("full chunk", framesPerChunk, produced)
            val decoded = decodeS24(packedBuf, produced * 2)
            decoded.copyInto(out, written)
            written += decoded.size
        }
        assertEquals(input.size, written)
        return out
    }

    private fun assertMatchesReference(
        label: String, rate: Int, cutHz: Double, feedDb: Double, preset: CrossfeedPreset, bitPerfect: Boolean,
        custom: CrossfeedVoicing = CrossfeedVoicing.of(1700, 125),
    ) {
        val input = program(rate)
        val actual = driveAssembler(rate, preset, bitPerfect, input, custom = custom)
        // What the chain is handed: the non-bit-perfect path with no equalizer attenuates ahead of it.
        val chainInput = if (bitPerfect) input else FloatArray(input.size) { input[it] * HeadroomApplier.STABLE_HEADROOM_LINEAR }
        val expected = Bs2bReference.Filter(cutHz, feedDb, rate).run(chainInput)
        var worst = 0
        for (i in actual.indices) {
            val expectedPacked = (expected[i].toFloat() * 8_388_607.0f).roundToInt()
            worst = max(worst, abs(actual[i] - expectedPacked))
        }
        assertTrue("$label @$rate bitPerfect=$bitPerfect: worst packed-sample error $worst LSB exceeds 2", worst <= 2)
    }

    /**
     * TA1 (what tested): Builds a FloatPayloadAssembler (S24_3LE, 256-frame chunks, no equalizer) whose
     *   crossfeedProcessorProvider returns a production CrossfeedProcessor; reads 12 chunks of a stereo program
     *   (300 Hz left, 1 kHz right) from a buffered source, decodes the packed bytes and asserts each sample is
     *   within 2 LSB of the Bs2bReference recursion run over the same input. Runs at LOW, MEDIUM and HIGH, at
     *   44.1, 96 and 192 kHz, bit-perfect-flagged and not (the latter reproducing the 2 dB pre-chain gain).
     *
     * TA2 (user-observable): With crossfeed on, the bytes that reach the DAC carry exactly the reference
     *   crossfeed of the music at every preset and rate; the crossfeed stage is wired into the
     *   playback path, not only correct in isolation.
     *
     * TA3 (semantics): Preserves, end to end, the processor's coefficients and response equalling the libbs2b
     *   derivation on the path the listener's audio takes and the chain order: the stage sits after the pre-chain
     *   headroom and before the packer, with nothing else wrapping or normalising its output.
     */
    @Test
    fun `packed output of the assembler equals the reference crossfeed at every preset and rate`() {
        val presets = listOf(
            Triple("LOW", CrossfeedPreset.LOW, 650.0 to 9.5),
            Triple("MEDIUM", CrossfeedPreset.MEDIUM, 700.0 to 6.0),
            Triple("HIGH", CrossfeedPreset.HIGH, 700.0 to 4.5),
        )
        for ((name, preset, nums) in presets) for (rate in intArrayOf(44_100, 96_000, 192_000)) {
            for (bitPerfect in listOf(true, false)) {
                assertMatchesReference(name, rate, nums.first, nums.second, preset, bitPerfect)
            }
        }
    }

    /**
     * TA1 (what tested): Builds the same assembler with a production CrossfeedProcessor under CUSTOM at 300 Hz
     *   with 15.0 dB, 2000 Hz with 1.0 dB and 1250 Hz with 7.5 dB, at 44.1, 96 and 192 kHz, bit-perfect-flagged
     *   and not, and asserts the packed output is within 2 LSB of the Bs2bReference recursion over the same two
     *   plain numbers.
     *
     * TA2 (user-observable): With Custom chosen, the bytes that reach the DAC carry exactly the crossfeed of
     *   the cut and separation the listener set, including near the ends of both sliders.
     *
     * TA3 (semantics): Preserves, end to end, the processor running the carried custom voicing under CUSTOM,
     *   and the chain order (after the pre-chain headroom, before the packer).
     */
    @Test
    fun `packed output of the assembler equals the reference crossfeed under custom voicings`() {
        val voicings = listOf(300 to 150, 2000 to 10, 1250 to 75)
        for ((cut, tenths) in voicings) for (rate in intArrayOf(44_100, 96_000, 192_000)) {
            for (bitPerfect in listOf(true, false)) {
                assertMatchesReference(
                    "CUSTOM $cut Hz $tenths/10 dB", rate, cut.toDouble(), tenths / 10.0, CrossfeedPreset.CUSTOM, bitPerfect,
                    custom = CrossfeedVoicing.of(cut, tenths),
                )
            }
        }
    }

    /**
     * TA1 (what tested): Runs the same hard-left program (bass on L, silence on R) through the assembler
     *   once with crossfeed off and once with MEDIUM; asserts that off the right channel is silent, and
     *   that on the right channel carries bass in phase with the left input (positive correlation) at a
     *   level the reference gives (within 2 LSB).
     *
     * TA2 (user-observable): Switching crossfeed on moves some of a hard-left bass note into the right ear,
     *   in phase, and switching it off leaves the right ear silent: the on/off provider is what the
     *   listener's setting controls.
     *
     * TA3 (semantics): Preserves the hot-swap contract that a null crossfeed provider is the identity
     *   (no stage runs) and a non-null provider is applied on the same chunk path.
     */
    @Test
    fun `provider off leaves the far ear silent and provider on feeds it in phase`() {
        val rate = 44_100
        val frames = framesPerChunk * chunks
        val input = FloatArray(frames * 2)
        for (n in 0 until frames) input[2 * n] = (0.5 * sin(2.0 * PI * 100.0 * n / rate)).toFloat()

        val off = driveAssembler(rate, CrossfeedPreset.MEDIUM, bitPerfect = true, input = input, withCrossfeed = false)
        val on = driveAssembler(rate, CrossfeedPreset.MEDIUM, bitPerfect = true, input = input)

        var offRightPeak = 0
        var onRightPeak = 0
        var correlation = 0.0
        for (n in 0 until frames) {
            offRightPeak = max(offRightPeak, abs(off[2 * n + 1]))
            onRightPeak = max(onRightPeak, abs(on[2 * n + 1]))
            correlation += input[2 * n].toDouble() * on[2 * n + 1].toDouble()
        }
        assertEquals("far ear silent with the provider off", 0, offRightPeak)
        assertTrue("far ear must carry bass with the provider on", onRightPeak > 0)
        assertTrue("far-ear bass must be in phase with the left input, correlation $correlation", correlation > 0.0)

        val expected = Bs2bReference.Filter(700.0, 6.0, rate).run(input)
        var worst = 0
        for (i in on.indices) {
            worst = max(worst, abs(on[i] - (expected[i].toFloat() * 8_388_607.0f).roundToInt()))
        }
        assertTrue("worst packed-sample error $worst LSB exceeds 2", worst <= 2)
    }
}
