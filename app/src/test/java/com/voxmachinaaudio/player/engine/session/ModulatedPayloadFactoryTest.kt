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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorApi
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ScriptedModulatorUnit
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.MonoToStereoPcmSource
import com.voxmachinaaudio.player.audio.transform.MultichannelToStereoPcmSource
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Shaped Bit, Gate 2-A - [ModulatedPayloadFactory] (the one construction of a modulated
 * payload, shared by cold start and prewarm) and [TransformationFactory.conformChannelsToStereo] (the
 * channel conform the factory applies). The decoder, the modulating unit and the description are
 * scripted fakes; the factory's real code runs. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class ModulatedPayloadFactoryTest {

    private class PlainSource(override val channelCount: Int) : PcmFloatSource {
        override val sampleRateHz: Int = 44_100
        override val sourceBitDepth: Int = 16
        override val isExhausted: Boolean = false
        var closes = 0
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() { closes++ }
    }

    private val description = DsdModulatorBridge.Description(
        headroomDb = -6.02, loopOrder = 7, rationalFrontEnd = false, rationalP = 0, rationalQ = 0, stageCount = 6,
        groupDelayFrames = 55.0, groupDelayMs = 1.2, leadingDelayTrimmed = true, tailFlushFrames = 0,
    )

    private fun pipeline(upstream: PcmFloatSource, thread: Thread = Thread {}) = BufferedSourcePipeline.Pipeline(
        source = upstream,
        producerThread = thread,
        format = SourceFormat(upstream.sampleRateHz, upstream.channelCount, 16),
        readyLatch = CountDownLatch(1),
        stopFlag = AtomicBoolean(false),
        upstream = upstream,
        buffer = PcmFloatBuffer(upstream.channelCount, 1024),
    )

    private fun build(
        pipeline: BufferedSourcePipeline.Pipeline,
        factory: DsdModulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) },
        expectedSourceRateHz: Int = pipeline.upstream.sampleRateHz,
    ) = ModulatedPayloadFactory.build(
        pipeline = pipeline,
        target = DsdRate.DSD128,
        expectedSourceRateHz = expectedSourceRateHz,
        modulatorFactory = factory,
        describe = { _, _ -> description },
    )

    /**
     * TA1 (what tested): Building from a never-started pipeline over a stereo seekable decoder returns a
     *   payload whose reader has 2 channels and the DSD128 target, whose spec carries the decoder's rate
     *   (44 100), the DSD128 target and the injected description, and whose `dsdRate` is the spec's
     *   target (DSD128); the decoder is NOT closed by building; `release()` closes it exactly once.
     * TA2 (user-observable): A prewarmed or cold-started modulated track owns exactly one decoder and
     *   gives it back exactly once at teardown - no leak, no double close under a live read.
     * TA3 (semantics): The factory's decoder-ownership law (the reader owns the decoder from here;
     *   idempotent close) and `ModulatedStreamSpec` truth-from-description (`dsdRate` derived, never a
     *   second copy of the target).
     */
    @Test
    fun `a never-started pipeline yields a payload that owns its decoder once`() {
        val decoder = ScriptedPcmSource(totalFrames = 1_000L)
        val payload = build(pipeline(decoder))
        assertEquals(2, payload.reader.channelCount)
        assertEquals(DsdRate.DSD128, payload.dsdRate)
        assertEquals(DsdRate.DSD128.bitRateHz, payload.reader.dsdRateHz)
        assertEquals(44_100, payload.spec.sourceRateHz)
        assertEquals(DsdRate.DSD128, payload.spec.target)
        assertEquals(description, payload.spec.description)
        assertEquals(0, decoder.closes)
        payload.release()
        payload.release()
        assertEquals(1, decoder.closes)
    }

    /**
     * TA1 (what tested): A mono decoder and a 6-channel decoder each yield a 2-channel reader, and the
     *   unit is created with the conformed channel count (2) in both cases.
     * TA2 (user-observable): Mono and 5.1 recordings are modulated as stereo, never as a channel count
     *   the unit does not take.
     * TA3 (semantics): The classifier's channel rule (mono fan-out, 3.0/5.1 downmix) as executed at
     *   build.
     */
    @Test
    fun `mono and surround decoders are conformed to a stereo wire before the unit`() {
        for (channels in listOf(1, 6)) {
            var unitChannels = -1
            val payload = build(
                pipeline(ScriptedPcmSource(channelCount = channels, totalFrames = 1_000L)),
                DsdModulatorFactory { _, _, c -> unitChannels = c; ScriptedModulatorUnit(channels = 2) },
            )
            assertEquals("$channels ch reader", 2, payload.reader.channelCount)
            assertEquals("$channels ch unit", 2, unitChannels)
            payload.release()
        }
    }

    /**
     * TA1 (what tested): A pipeline whose producer thread has been started is refused with
     *   [IllegalStateException] and the decoder is closed exactly once by the factory; a pipeline over a
     *   non-seekable upstream is refused the same way; a modulator factory that throws propagates its
     *   exception, with the decoder closed exactly once.
     * TA2 (user-observable): A failed build never leaves a decoder open behind it (no leaked native
     *   handle), and a decoder a running producer would close under the reader is never accepted.
     * TA3 (semantics): The factory's failure contract ("on any failure the decoder is closed here") and
     *   the never-started precondition.
     */
    @Test
    fun `every refusal closes the decoder exactly once`() {
        val startedDecoder = ScriptedPcmSource(totalFrames = 1_000L)
        val started = Thread { Thread.sleep(50) }
        started.start()
        assertThrows(IllegalStateException::class.java) { build(pipeline(startedDecoder, started)) }
        assertEquals(1, startedDecoder.closes)
        started.join()

        val plain = PlainSource(channelCount = 2)
        assertThrows(IllegalStateException::class.java) { build(pipeline(plain)) }
        assertEquals(1, plain.closes)

        val throwing = ScriptedPcmSource(totalFrames = 1_000L)
        val boom = assertThrows(IllegalArgumentException::class.java) {
            build(pipeline(throwing), DsdModulatorFactory { _, _, _ -> throw IllegalArgumentException("unit refused") })
        }
        assertEquals("unit refused", boom.message)
        assertEquals(1, throwing.closes)
    }

    /**
     * TA1 (what tested): [ModulatedPayloadFactory.totalSourceFrames] returns the fallback for a decoder
     *   that reports no length (a plain source); [ModulatedPayloadFactory.packedTargetFrames] of 441 000
     *   source frames at 44.1 kHz into a 176 400 Hz packed rate is 1 764 000.
     * TA2 (user-observable): The session's reported track length is the decoder's, scaled exactly to the
     *   wire, so the seek bar and the end of track agree with the audio.
     * TA3 (semantics): [ModulatedTimeline.framesAtRate] (multiply-first); hand-figured.
     */
    @Test
    fun `length derivations fall back and scale exactly`() {
        assertEquals(12_345L, ModulatedPayloadFactory.totalSourceFrames(PlainSource(2), 12_345L))
        val payload = build(pipeline(ScriptedPcmSource(totalFrames = 1_000L)))
        assertEquals(1_764_000L, ModulatedPayloadFactory.packedTargetFrames(payload.spec, 441_000L, 176_400L))
        payload.release()
    }

    /**
     * TA1 (what tested): [TransformationFactory.conformChannelsToStereo] returns the SAME instance for 2
     *   channels, a [MonoToStereoPcmSource] reporting 2 channels for 1, a [MultichannelToStereoPcmSource]
     *   reporting 2 channels for 3 and for 6, and throws [IllegalArgumentException] for 4, 5, 7 and 8.
     * TA2 (user-observable): Exactly the layouts the Engine can fold to stereo are accepted; others are
     *   refused rather than folded by guesswork.
     * TA3 (semantics): The classifier's channel rule (`DownmixSupport`: 3.0 and 5.1 only) and the
     *   existing phase-0 transforms it reuses.
     */
    @Test
    fun `channel conform accepts mono, stereo, 3_0 and 5_1 and refuses the rest`() {
        val stereo = PlainSource(2)
        assertSame(stereo, TransformationFactory.conformChannelsToStereo(stereo))
        val mono = TransformationFactory.conformChannelsToStereo(PlainSource(1))
        assertTrue(mono is MonoToStereoPcmSource)
        assertEquals(2, mono.channelCount)
        for (channels in listOf(3, 6)) {
            val folded = TransformationFactory.conformChannelsToStereo(PlainSource(channels))
            assertTrue("$channels", folded is MultichannelToStereoPcmSource)
            assertEquals(2, folded.channelCount)
        }
        for (channels in listOf(4, 5, 7, 8)) {
            assertThrows("$channels", IllegalArgumentException::class.java) {
                TransformationFactory.conformChannelsToStereo(PlainSource(channels))
            }
        }
    }

    /** A seekable multichannel decoder serving the constant [level] on every channel of every frame. */
    private class ConstantLevelSource(override val channelCount: Int, private val level: Float) : SeekablePcmSource {
        override val sampleRateHz: Int = 44_100
        override val sourceBitDepth: Int = 16
        override val isExhausted: Boolean = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            for (i in 0 until requestedFrames * channelCount) target[i] = level
            return requestedFrames
        }
        override fun seekTo(framePosition: Long) {}
        override fun close() {}
    }

    /** Wraps the scripted unit and records the largest sample magnitude it was ever handed. */
    private class RecordingUnit(private val inner: ScriptedModulatorUnit) : DsdModulatorApi by inner {
        var maxAbs = 0f
        var framesSeen = 0L
        override fun process(pcm: FloatArray, frames: Int, out: ByteArray, outBytesPerChannel: Int): DsdModulatorBridge.ProcessResult {
            for (i in 0 until frames * 2) maxAbs = maxOf(maxAbs, kotlin.math.abs(pcm[i]))
            framesSeen += frames
            return inner.process(pcm, frames, out, outBytesPerChannel)
        }
    }

    /**
     * TA1 (what tested): A 5.1 decoder whose every channel carries 0.9 (the downmix sum is about 2.1728,
     *   hand-figured 0.9 x (1 + 0.7071068 + 0.7071068)) is built into a modulated payload and read: the
     *   largest sample the UNIT is handed is above 2.0 (the sum arrives unclamped), where a feed built with
     *   the downmix's default clamp would have capped it at 1.0; the conform returns a
     *   [MultichannelToStereoPcmSource] for 3 and 6 channels whose first frame is likewise above 1.0.
     * TA2 (user-observable): A loud surround recording is clamped once, in the modulator, where the clamp
     *   is counted in the diagnostics; it is not clamped uncounted a stage earlier.
     * TA3 (semantics): Seat E P0 F2: `TransformationFactory.conformChannelsToStereo` builds the downmix
     *   with `clampToUnity = false`; the unit's own input clamp (counted, host-tested natively) is the
     *   sole clamp of the modulated chain.
     */
    @Test
    fun `a surround sum above full scale reaches the unit unclamped`() {
        val recording = RecordingUnit(ScriptedModulatorUnit(channels = 2))
        val payload = build(
            pipeline(ConstantLevelSource(channelCount = 6, level = 0.9f)),
            DsdModulatorFactory { _, _, _ -> recording },
        )
        val buf = ByteArray(2 * 64)
        payload.reader.readBytes(buf, 64)
        assertTrue("the unit was fed", recording.framesSeen > 0)
        assertTrue("the sum arrives unclamped: ${recording.maxAbs}", recording.maxAbs > 2.0f)
        payload.release()

        val folded = TransformationFactory.conformChannelsToStereo(ConstantLevelSource(channelCount = 3, level = 1.0f))
        val out = FloatArray(2)
        assertEquals(1, folded.readInterleaved(out, 1))
        assertTrue("3.0 sum 1.7071 is not clamped: ${out[0]}", out[0] > 1.7f)
    }

    /**
     * TA1 (what tested): [ModulatedPayloadFactory.adoptable] is false for a DSD64 payload against a
     *   DSD128 wire and true for DSD128 against DSD128; [ModulatedPayloadFactory.adoptOrClose] returns
     *   null for the mismatch with the payload's decoder closed exactly once (a second `release()`, the
     *   installer's, leaves the count at 1), and returns the SAME payload for the match with the
     *   decoder still open (0 closes).
     * TA2 (user-observable): A prewarmed track baked at the old rate never plays under a wire of a
     *   new rate (a rate change or a step-down mid-queue): the launch rebuilds at the right rate,
     *   instead of playing the wrong density or halting.
     * TA3 (semantics): The adopted-prewarm guard of `buildModulated` (the Logis G2-A fixup finding):
     *   `spec.target` is the rate the reader was built at; the real factory builds both payloads, the
     *   decoder and unit are scripted.
     */
    @Test
    fun `a prewarm baked at another rate is refused and closed once, an equal one is adopted`() {
        val decoder64 = ScriptedPcmSource(totalFrames = 1_000L)
        val at64 = ModulatedPayloadFactory.build(
            pipeline = pipeline(decoder64),
            target = DsdRate.DSD64,
            expectedSourceRateHz = decoder64.sampleRateHz,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) },
            describe = { _, _ -> description },
        )
        assertTrue(!ModulatedPayloadFactory.adoptable(at64, DsdRate.DSD128))
        assertTrue(ModulatedPayloadFactory.adoptable(at64, DsdRate.DSD64))
        assertEquals(null, ModulatedPayloadFactory.adoptOrClose(at64, DsdRate.DSD128))
        assertEquals(1, decoder64.closes)
        at64.release()
        assertEquals(1, decoder64.closes)

        val decoder128 = ScriptedPcmSource(totalFrames = 1_000L)
        val at128 = build(pipeline(decoder128))
        assertSame(at128, ModulatedPayloadFactory.adoptOrClose(at128, DsdRate.DSD128))
        assertEquals(0, decoder128.closes)
        at128.release()
        assertEquals(1, decoder128.closes)
    }

    /**
     * TA1 (what tested): A decoder that runs at 48 000 Hz under a track classified at 44 100 Hz is refused
     *   TYPED before any unit is created: `build` throws [ModulatedSourceRateRefused] carrying the creed's
     *   source-rate reason (MODULATED_DSD_SOURCE_RATE_FAMILY) and both rates, never a
     *   `DsdModulatorRefusedException`; the modulator factory is never called; the decoder is closed
     *   exactly once. A decoder that agrees (44 100 / 44 100) builds.
     * TA2 (user-observable): A file whose decoder disagrees with its probe is skipped as a track the
     *   DSD policy does not carry (E36), not allowed to halt the queue with an untyped fault.
     * TA3 (semantics): Gate 2-B ITEM 13(c) (native seat F7); the classifier admitted the PROBED rate, the
     *   unit is built for the decoder's. DECLARED fakes: the scripted decoder and a factory that records calls.
     */
    @Test
    fun `a decoder rate that disagrees with the classified rate is refused typed before any unit exists`() {
        var created = 0
        val factory = DsdModulatorFactory { _, _, _ ->
            created++
            ScriptedModulatorUnit(channels = 2)
        }
        val decoder = ScriptedPcmSource(sampleRateHz = 48_000, totalFrames = 1_000L)
        val refused = try {
            build(pipeline(decoder), factory, expectedSourceRateHz = 44_100)
            null
        } catch (e: ModulatedSourceRateRefused) {
            e
        }
        assertTrue("must be the typed refusal", refused != null)
        assertEquals(TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY, refused!!.reason)
        assertEquals(44_100, refused.probedRateHz)
        assertEquals(48_000, refused.decoderRateHz)
        assertEquals("no unit may be created for a refused rate", 0, created)
        assertEquals(1, decoder.closes)

        val agreeing = ScriptedPcmSource(sampleRateHz = 44_100, totalFrames = 1_000L)
        val built = build(pipeline(agreeing), factory, expectedSourceRateHz = 44_100)
        assertEquals(44_100, built.spec.sourceRateHz)
        built.release()
    }
}
