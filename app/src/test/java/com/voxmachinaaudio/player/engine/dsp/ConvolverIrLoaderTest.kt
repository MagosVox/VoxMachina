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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10

/**
 * Sacred Imprint Phase B/C Step 2 — IR loader orchestration tests.
 *
 * Exercises the full load pipeline (parse → validate → resample → cap →
 * compute peak gain → wrap as ConvolverIr) with a [FakeIrResampleDispatcher]
 * standing in for the native Iron Furnace resampler. Tests run on JVM only.
 *
 * Covers:
 * - Happy path: source rate matches target → no resample, samples passed through
 * - Happy path: source rate mismatches target → fake dispatcher invoked,
 *   output is the dispatcher's result
 * - Stereo IR + mono signal rejection
 * - Resample failure → RESAMPLE_FAILED
 * - Post-resample length cap (truncation, not rejection)
 * - Peak gain computation
 * - WAV parse errors translate to the corresponding loader FailureReason
 */
class ConvolverIrLoaderTest {

    @Test
    fun `load passes through when source rate matches target`() {
        val raw = shortArrayOf(0, 16384, -16384, 32767, -32768)
        val bytes = WavBuilder.pcm16(48000, 1, raw)
        val dispatcher = FakeIrResampleDispatcher(strictNoCallExpected = true)
        val measurer = FakeIrPeakGainMeasurer(figure = 7.5f)
        val loader = ConvolverIrLoader(dispatcher, measurer)

        val result = loader.load(
            bytes = bytes,
            displayName = "test-mono",
            sourceUri = "content://test/mono.wav",
            targetRateHz = 48000,
            signalChannelCount = 1,
        )

        val ir = (result as ConvolverIrLoader.LoadResult.Success).ir
        assertEquals(5, ir.taps)
        assertEquals(1, ir.channels)
        assertEquals(48000, ir.originalRateHz)
        assertEquals(48000, ir.finalRateHz)
        assertEquals("test-mono", ir.displayName)
        assertEquals("content://test/mono.wav", ir.sourceUri)
        // Rite of the Stated Room G1 (JVM): the stored figure is the injected measurer's, 7.5 dB. The file's TAP peak is 32768/32768 = 1.0 = 0 dB, so a loader
        // that still scanned the taps would store 0 and fail here. The measurer was handed the file's own samples (no resample at an equal rate).
        assertEquals(7.5f, ir.peakGainDb, 0f)
        // Stated Room G3 (F-SR3): the frequency is the measurer's, at the rate the kernel plays at. The fake returns 0.125 x the rate it is handed: 0.125 x 48,000 = 6,000 Hz.
        assertEquals(48_000, measurer.lastRateHz)
        assertEquals(6_000f, ir.peakGainHz)
        assertEquals(1, measurer.callCount)
        assertEquals(1, measurer.lastChannels)
        assertEquals(5, measurer.lastSamples!!.size)
        assertEquals(0, dispatcher.callCount)
    }

    @Test
    fun `load dispatches to resampler when rates differ`() {
        // 4 input frames stereo @ 44100 → expect dispatcher invocation for 48000
        val raw = shortArrayOf(0, 0, 16384, -16384, -16384, 16384, 0, 0)
        val bytes = WavBuilder.pcm16(44100, 2, raw)
        val dispatcher = FakeIrResampleDispatcher().apply {
            // Fake: stretch by exactly 4/3 (i.e. 4 input frames → 5 output frames stereo)
            programResampleStretch(srcFrames = 4, dstFrames = 5, channels = 2)
        }
        val measurer = FakeIrPeakGainMeasurer(figure = 2.5f)
        val loader = ConvolverIrLoader(dispatcher, measurer)

        val result = loader.load(
            bytes = bytes,
            displayName = "test-stereo",
            sourceUri = null,
            targetRateHz = 48000,
            signalChannelCount = 2,
        )

        val ir = (result as ConvolverIrLoader.LoadResult.Success).ir
        assertEquals(5, ir.taps)  // post-resample frame count
        assertEquals(2, ir.channels)
        assertEquals(44100, ir.originalRateHz)
        assertEquals(48000, ir.finalRateHz)
        assertEquals(1, dispatcher.callCount)
        assertEquals(44100, dispatcher.lastSourceRate)
        assertEquals(48000, dispatcher.lastTargetRate)
        // Stated Room G3 (Logis P1-5, the rate base): the kernel is measured at the rate it PLAYS at, 48,000, not the file's 44,100: 0.125 x 48,000 = 6,000 Hz (never 0.125 x 44,100 = 5,512.5).
        assertEquals(48_000, measurer.lastRateHz)
        assertEquals(6_000f, ir.peakGainHz)
    }

    @Test
    fun `stereo IR with mono signal is rejected`() {
        val raw = shortArrayOf(0, 0, 16384, -16384)
        val bytes = WavBuilder.pcm16(48000, 2, raw)
        val loader = ConvolverIrLoader(FakeIrResampleDispatcher(), FakeIrPeakGainMeasurer())

        val result = loader.load(
            bytes = bytes,
            displayName = "stereo",
            sourceUri = null,
            targetRateHz = 48000,
            signalChannelCount = 1,
        )

        val failure = result as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.STEREO_IR_MONO_SIGNAL, failure.reason)
    }

    @Test
    fun `resample dispatcher null return becomes RESAMPLE_FAILED`() {
        val raw = shortArrayOf(0, 16384, -16384)
        val bytes = WavBuilder.pcm16(44100, 1, raw)
        val dispatcher = FakeIrResampleDispatcher().apply { programFailure() }
        val loader = ConvolverIrLoader(dispatcher, FakeIrPeakGainMeasurer())

        val result = loader.load(
            bytes = bytes,
            displayName = "x",
            sourceUri = null,
            targetRateHz = 48000,
            signalChannelCount = 1,
        )

        assertEquals(
            ConvolverIrLoader.FailureReason.RESAMPLE_FAILED,
            (result as ConvolverIrLoader.LoadResult.Failure).reason,
        )
    }

    @Test
    fun `post-resample length is capped at the room ceiling for the rate, not rejected`() {
        // Build a stereo IR with 100 frames, then have the fake dispatcher
        // return 131,072 + 1000 frames worth of samples — the loader should
        // truncate to exactly 131,072 (the ceiling at 48 kHz: min(131,072, 65,536 * 768,000 / 48,000 = 1,048,576))
        // rather than rejecting.
        val raw = ShortArray(200) { 1 }  // 100 stereo frames
        val bytes = WavBuilder.pcm16(44100, 2, raw)
        val dispatcher = FakeIrResampleDispatcher().apply {
            programResampleStretch(
                srcFrames = 100,
                dstFrames = 131_072 + 1000,
                channels = 2,
            )
        }
        val loader = ConvolverIrLoader(dispatcher, FakeIrPeakGainMeasurer())

        val result = loader.load(
            bytes = bytes,
            displayName = "huge",
            sourceUri = null,
            targetRateHz = 48000,
            signalChannelCount = 2,
        )

        val ir = (result as ConvolverIrLoader.LoadResult.Success).ir
        assertEquals(131_072, ir.taps)
        assertEquals(131_072 * 2, ir.samples.size)
    }

    // TA1: The loader's cut follows the SESSION RATE: the fake dispatcher returns ceiling + 1000 frames at each target rate, and the loaded taps are the hand ceiling: 768,000 Hz -> 65,536
    //   (65,536 * 768,000 / 768,000), 705,600 Hz -> 71,331 (50,331,648,000 / 705,600 = 71,331.7, rounded down), 384,000 Hz -> 131,072 (the clamp; the formula gives 131,072 exactly), 352,800 Hz -> 131,072
    //   (the formula gives 142,663.4, held to the clamp). An IR one frame SHORTER than the ceiling is kept whole. ConvolverIr itself refuses a tap count past the rate's ceiling.
    // TA2: a listener's room at a very high DAC rate is cut where the chunk's cost stays at the 768 kHz baseline, and at a lower rate keeps the longer room.
    // TA3: Rite of the Anchored Ceiling G1 (the ceiling, one function, read by the loader's cut and ConvolverIr's range require), AC-I1, AC-I5.
    @Test
    fun `the loader cut follows the session rate's ceiling`() {
        val bytes = WavBuilder.pcm16(44100, 1, ShortArray(100) { 1 })
        val cases = listOf(768_000 to 65_536, 705_600 to 71_331, 384_000 to 131_072, 352_800 to 131_072)
        for ((rate, ceilingTaps) in cases) {
            val over = ConvolverIrLoader(
                FakeIrResampleDispatcher().apply { programResampleStretch(srcFrames = 100, dstFrames = ceilingTaps + 1000, channels = 1) },
                FakeIrPeakGainMeasurer(),
            ).load(bytes, "over", null, rate, 1)
            assertEquals("$rate: the cut", ceilingTaps, (over as ConvolverIrLoader.LoadResult.Success).ir.taps)
            val under = ConvolverIrLoader(
                FakeIrResampleDispatcher().apply { programResampleStretch(srcFrames = 100, dstFrames = ceilingTaps - 1, channels = 1) },
                FakeIrPeakGainMeasurer(),
            ).load(bytes, "under", null, rate, 1)
            assertEquals("$rate: one short of the ceiling is kept whole", ceilingTaps - 1, (under as ConvolverIrLoader.LoadResult.Success).ir.taps)
        }
        val tooMany = assertThrows(IllegalArgumentException::class.java) {
            ConvolverIr(
                samples = FloatArray(65_537), taps = 65_537, channels = 1, originalRateHz = 44_100, finalRateHz = 768_000,
                peakGainDb = 0f, displayName = "x", sourceUri = null, rawSamples = FloatArray(10),
            )
        }
        assertTrue(tooMany.message!!.contains("65536"))
        // At 48 kHz the same 65,537 taps are lawful.
        assertEquals(65_537, ConvolverIr(
            samples = FloatArray(65_537), taps = 65_537, channels = 1, originalRateHz = 44_100, finalRateHz = 48_000,
            peakGainDb = 0f, displayName = "x", sourceUri = null, rawSamples = FloatArray(10),
        ).taps)
    }

    // TA1: The loader's FRAME REFUSAL is its own literal, 262,144 frames per channel, and does not move with the room's ceiling: a 262,144-frame mono file loads (equal rate, 44,100 Hz, so it is cut to the ceiling 131,072),
    //   and a 262,145-frame file is refused TOO_MANY_FRAMES, at a 48 kHz target AND at a 768 kHz target (where the ceiling is 65,536).
    // TA2: a file the listener could load before still loads, and a longer one is refused, whichever rate the DAC runs at.
    // TA3: Rite of the Anchored Ceiling section 1 item 2 (the refusal stays at 262,144, ConvolverIrLoader.MAX_FILE_FRAMES).
    @Test
    fun `the frame refusal stays at 262144 whatever the ceiling`() {
        assertEquals(262_144, ConvolverIrLoader.MAX_FILE_FRAMES)
        val atLimit = WavBuilder.pcm16(44100, 1, ShortArray(262_144) { 1 })
        val over = WavBuilder.pcm16(44100, 1, ShortArray(262_145) { 1 })
        for (rate in listOf(44_100, 768_000)) {
            val dispatcher = FakeIrResampleDispatcher().apply {
                if (rate != 44_100) programResampleStretch(srcFrames = 262_144, dstFrames = 70_000, channels = 1)
            }
            val ok = ConvolverIrLoader(dispatcher, FakeIrPeakGainMeasurer()).load(atLimit, "limit", null, rate, 1)
            assertTrue("$rate: 262,144 frames load", ok is ConvolverIrLoader.LoadResult.Success)
            assertEquals("$rate: cut to the rate's ceiling", if (rate == 44_100) 131_072 else 65_536, (ok as ConvolverIrLoader.LoadResult.Success).ir.taps)
            val refused = ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer()).load(over, "over", null, rate, 1)
            val failure = refused as ConvolverIrLoader.LoadResult.Failure
            assertEquals("$rate: 262,145 frames refused as TOO_MANY_FRAMES", ConvolverIrLoader.FailureReason.TOO_MANY_FRAMES, failure.reason)
            // Stated Room G3 (F-SR4): the refusal carries the file's own frames and rate, so the sentence can state them. The file is 262,145 frames at 44,100 Hz.
            assertEquals("$rate: the refusal's frames", 262_145L, failure.frameRefusal!!.frames)
            assertEquals("$rate: the refusal's rate is the FILE's, not the target's", 44_100, failure.frameRefusal!!.rateHz)
        }
    }

    // TA1: Loads a 44100 Hz mono WAV for a 48000 Hz target through a fake dispatcher that returns a distinctive array (every
    //   sample 0.25f, 6 frames, not derived from the WAV), then again with 131,072 + 10 such frames (the ceiling at 48 kHz). Asserts the loaded IR's samples
    //   are EXACTLY the dispatcher's samples (first case: every value 0.25f, unscaled, same length; second: the leading 131,072
    //   frames, every value still 0.25f), the peak is the injected measurer's 3.25 dB (never the tap peak 20*log10(0.25)) and rawSamples are the parsed file's, not the output.
    // TA2: A listener's convolver room keeps the level the resampler's single, deliberate scale gave it: the loader neither
    //   boosts nor cuts it a second time, so the Peak row and the reverb level read the file's own gain and not a doubled correction.
    // TA3: WK-I1 (the scale is applied exactly once, in the dispatcher; the loader never rescales); campaign section 6A, Scrutator
    //   docket T1 (a JVM pin that the loader never rescales); P1 (none of the dispatcher's callers scales).
    @Test
    fun `load stores exactly the dispatcher's samples after the cap with no rescale`() {
        val bytes = WavBuilder.pcm16(44100, 1, shortArrayOf(0, 16384, -16384, 8192))
        val distinct = FloatArray(6) { 0.25f }
        val dispatcher = FakeIrResampleDispatcher().apply { programFixedOutput(distinct) }
        val measurer = FakeIrPeakGainMeasurer(figure = 3.25f)
        val ir = (ConvolverIrLoader(dispatcher, measurer).load(bytes, "fixed", null, 48000, 1)
            as ConvolverIrLoader.LoadResult.Success).ir

        assertEquals(6, ir.taps)
        assertTrue("every stored sample is the dispatcher's 0.25f, unscaled", ir.samples.all { it == 0.25f })
        assertEquals(6, ir.samples.size)
        // Stated Room G1 (JVM, re-derived): the figure is the measurer's 3.25 dB, NOT the tap peak 20*log10(0.25) = -12.04 dB the old scan read; and the measurer
        // was handed exactly the stored samples (the dispatcher's output after the cap), mono.
        assertEquals(3.25f, ir.peakGainDb, 0f)
        assertSame(distinct, measurer.lastSamples)
        assertEquals(1, measurer.lastChannels)
        assertTrue("rawSamples are the parsed file's, not the resample", ir.rawSamples.size == 4 && ir.rawSamples.any { it != 0.25f })

        val long = FloatArray(131_072 + 10) { 0.25f }
        val cappedMeasurer = FakeIrPeakGainMeasurer(figure = 3.25f)
        val capped = (ConvolverIrLoader(FakeIrResampleDispatcher().apply { programFixedOutput(long) }, cappedMeasurer)
            .load(bytes, "fixed-long", null, 48000, 1) as ConvolverIrLoader.LoadResult.Success).ir
        assertEquals(131_072, capped.taps)
        assertEquals(131_072, capped.samples.size)
        assertTrue("capped samples are still the dispatcher's 0.25f", capped.samples.all { it == 0.25f })
        assertEquals(3.25f, capped.peakGainDb, 0f)
        assertEquals("the measurer sees the CAPPED kernel, not the dispatcher's longer output", 131_072, cappedMeasurer.lastSamples!!.size)
    }

    // TA1 (JVM): a float32 mono file {0, 0.25, -0.5, 0.4} (tap peak 0.5 = -6.02 dB) loaded with a fake measurer returning 4.5 dB stores 4.5 dB, and the measurer was handed the file's four samples. A measurer returning null
    //   refuses the load as UNREADABLE (no IR is stored with an unstated gain); a measurer returning -infinity stores -infinity (the silent kernel).
    // TA2: the Peak gain row reads the room's measured gain, never the loudest sample of the file, and an IR whose gain cannot be measured is refused rather than shown with a wrong number.
    // TA3: Stated Room G1 section 4 production items 1-2 and Test (e) (re-derived, never copied: the fake's figure differs from the tap peak).
    @Test
    fun `peak gain is the measurers figure, never the largest tap`() {
        val raw = floatArrayOf(0f, 0.25f, -0.5f, 0.4f)
        val bytes = WavBuilder.float32(48000, 1, raw)
        val measurer = FakeIrPeakGainMeasurer(figure = 4.5f)
        val ir = (ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), measurer).load(bytes, "peak", null, 48000, 1)
            as ConvolverIrLoader.LoadResult.Success).ir
        assertEquals(4.5f, ir.peakGainDb, 0f)
        assertTrue("not the tap peak -6.02 dB", abs(ir.peakGainDb - 20f * log10(0.5f)) > 1f)
        assertEquals(4, measurer.lastSamples!!.size)

        val refused = ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer(figure = null))
            .load(bytes, "peak", null, 48000, 1)
        assertEquals(ConvolverIrLoader.FailureReason.UNREADABLE, (refused as ConvolverIrLoader.LoadResult.Failure).reason)

        val silent = (ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer(figure = Float.NEGATIVE_INFINITY))
            .load(bytes, "peak", null, 48000, 1) as ConvolverIrLoader.LoadResult.Success).ir
        assertEquals(Float.NEGATIVE_INFINITY, silent.peakGainDb, 0f)
        assertNull("a silent kernel states no frequency (hz is null exactly when db is not finite)", silent.peakGainHz)
    }

    @Test
    fun `wav parse errors translate to loader failure reasons`() {
        val loader = ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer())

        val truncated = loader.load(
            WavBuilder.truncatedJustHeader(), "x", null, 48000, 2,
        ) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.TRUNCATED, truncated.reason)

        val badMagic = loader.load(
            WavBuilder.badRiffMagic(), "x", null, 48000, 2,
        ) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.BAD_RIFF_MAGIC, badMagic.reason)

        val noFmt = loader.load(
            WavBuilder.missingFmtChunk(), "x", null, 48000, 2,
        ) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.MISSING_FMT_CHUNK, noFmt.reason)

        val noData = loader.load(
            WavBuilder.missingDataChunk(), "x", null, 48000, 2,
        ) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.MISSING_DATA_CHUNK, noData.reason)

        val surround = loader.load(
            WavBuilder.pcm16Surround(48000, 8), "x", null, 48000, 2,
        ) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.BAD_CHANNEL_COUNT, surround.reason)

        val pcm8 = loader.load(
            WavBuilder.pcm8Bit(), "x", null, 48000, 2,
        ) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.UNSUPPORTED_FORMAT, pcm8.reason)
    }

    // TA1 (JVM): the frame refusal carries the FILE's own frames and rate, at any file rate and channel count. Mono 44,100 Hz x 262,145 frames; mono 192,000 Hz x 262,145; mono 384,000 Hz x 300,000; STEREO 48,000 Hz x 262,145 frames per channel
    //   (524,290 interleaved samples: the figure is per channel); each is refused TOO_MANY_FRAMES at a 48 kHz target with frameRefusal = (frames, the FILE's rate). Every OTHER failure (truncated, bad magic, empty data, bad channels, a null-resample)
    //   carries frameRefusal null: the typed fact exists only where the refusal is by frames. The loader never dispatches a resample for a refused file.
    // TA2: the sentence the listener reads is built from the file's frames and its own rate, so it states a length that is true at that rate.
    // TA3: Stated Room G3 production item 6 (F-SR4), SR-I10; Juris P1-4, Logis P1-8.
    @Test
    fun `the frame refusal carries the file's frames and rate and no other failure does`() {
        class Case(val rate: Int, val channels: Int, val framesPerChannel: Int)
        for (c in listOf(Case(44_100, 1, 262_145), Case(192_000, 1, 262_145), Case(384_000, 1, 300_000), Case(48_000, 2, 262_145))) {
            val bytes = WavBuilder.pcm16(c.rate, c.channels, ShortArray(c.framesPerChannel * c.channels) { 1 })
            val loader = ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer())
            val failure = loader.load(bytes, "big", null, 48_000, 2) as ConvolverIrLoader.LoadResult.Failure
            val label = "${c.framesPerChannel} frames x ${c.channels} ch @ ${c.rate}"
            assertEquals("$label reason", ConvolverIrLoader.FailureReason.TOO_MANY_FRAMES, failure.reason)
            assertEquals("$label frames (per channel)", c.framesPerChannel.toLong(), failure.frameRefusal!!.frames)
            assertEquals("$label rate (the file's)", c.rate, failure.frameRefusal!!.rateHz)
        }
        val others = listOf(
            WavBuilder.truncatedJustHeader(), WavBuilder.badRiffMagic(), WavBuilder.missingFmtChunk(), WavBuilder.missingDataChunk(),
            WavBuilder.emptyDataChunk(), WavBuilder.pcm16Surround(48_000, 8), WavBuilder.pcm8Bit(),
        )
        for ((i, bytes) in others.withIndex()) {
            val failure = ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer())
                .load(bytes, "x", null, 48_000, 2) as ConvolverIrLoader.LoadResult.Failure
            assertNull("failure #$i (${failure.reason}) carries no frame refusal", failure.frameRefusal)
        }
        val failedResample = ConvolverIrLoader(FakeIrResampleDispatcher().apply { programFailure() }, FakeIrPeakGainMeasurer())
            .load(WavBuilder.pcm16(44_100, 1, shortArrayOf(0, 16384, -16384)), "x", null, 48_000, 1) as ConvolverIrLoader.LoadResult.Failure
        assertNull(failedResample.frameRefusal)
    }

    @Test
    fun `bad target rate is rejected`() {
        val loader = ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer())
        val bytes = WavBuilder.pcm16(48000, 1, shortArrayOf(0, 1))
        val result = loader.load(bytes, "x", null, targetRateHz = 0, signalChannelCount = 1)
        assertEquals(
            ConvolverIrLoader.FailureReason.BAD_SAMPLE_RATE,
            (result as ConvolverIrLoader.LoadResult.Failure).reason,
        )
    }

    @Test
    fun `bad signal channel count is rejected`() {
        val loader = ConvolverIrLoader(FakeIrResampleDispatcher(strictNoCallExpected = true), FakeIrPeakGainMeasurer())
        val bytes = WavBuilder.pcm16(48000, 1, shortArrayOf(0, 1))
        val result = loader.load(bytes, "x", null, 48000, signalChannelCount = 5)
        assertEquals(
            ConvolverIrLoader.FailureReason.BAD_CHANNEL_COUNT,
            (result as ConvolverIrLoader.LoadResult.Failure).reason,
        )
    }
}

/**
 * Test double for [IrResampleDispatcher]. Tests configure expected behavior
 * via the `program*` methods, then read [callCount] / [lastSourceRate] /
 * [lastTargetRate] for assertions.
 */
private class FakeIrResampleDispatcher(
    private val strictNoCallExpected: Boolean = false,
) : IrResampleDispatcher {

    var callCount: Int = 0
    var lastSourceRate: Int = 0
    var lastTargetRate: Int = 0

    private var failureProgrammed = false
    private var stretchSrcFrames = -1
    private var stretchDstFrames = -1
    private var stretchChannels = -1

    fun programFailure() {
        failureProgrammed = true
    }

    private var fixedOutput: FloatArray? = null

    /** The next resample returns exactly [output] (the same array), whatever the input. */
    fun programFixedOutput(output: FloatArray) {
        fixedOutput = output
    }

    fun programResampleStretch(srcFrames: Int, dstFrames: Int, channels: Int) {
        stretchSrcFrames = srcFrames
        stretchDstFrames = dstFrames
        stretchChannels = channels
    }

    override fun resample(
        samples: FloatArray,
        channels: Int,
        sourceRate: Int,
        targetRate: Int,
    ): FloatArray? {
        if (strictNoCallExpected) {
            error("FakeIrResampleDispatcher.resample called when strictNoCallExpected=true")
        }
        callCount++
        lastSourceRate = sourceRate
        lastTargetRate = targetRate
        if (failureProgrammed) return null
        fixedOutput?.let { return it }
        if (stretchSrcFrames > 0 && samples.size / channels == stretchSrcFrames) {
            // Synthesize an arbitrary stretched output of the requested size
            return FloatArray(stretchDstFrames * channels) { i ->
                samples[i % samples.size]
            }
        }
        return samples.copyOf()
    }
}
