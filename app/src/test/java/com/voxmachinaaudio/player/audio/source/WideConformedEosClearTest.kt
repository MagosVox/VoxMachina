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

package com.voxmachinaaudio.player.audio.source

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.transform.MonoToStereoPcmSource
import com.voxmachinaaudio.player.audio.transform.MultichannelToStereoPcmSource
import com.voxmachinaaudio.player.audio.transform.StereoToMonoPcmSource
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.engine.session.FloatPayloadAssembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G1 fold 4 (T19): the post-seek end-of-stream clear reaches the ring buffer THROUGH every
 * Wide conform wrapper, including the new mono fold. The conformed chains are built by the PRODUCTION builder
 * ([TransformationFactory.conformToWidePair]), not hand-assembled, so the wrapper nesting under test is the one a session
 * holds. Plain JVM. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideConformedEosClearTest {

    private fun buffered(channels: Int): BufferedPcmFloatSource =
        BufferedPcmFloatSource(
            SourceFormat(sampleRateHz = 48_000, channelCount = channels, sourceBitDepth = 24),
            PcmFloatBuffer(channelCount = channels, capacityFrames = 256),
        )

    /** The EOS flag is raised on [b]'s ring buffer; true if it is up. */
    private fun raise(b: BufferedPcmFloatSource): Boolean { b.buffer.signalEndOfStream(); return b.buffer.isEndOfStream }

    private class Chain(val name: String, val buffered: BufferedPcmFloatSource, val outer: PcmFloatSource)

    private fun chains(): List<Chain> {
        val b2mono = buffered(2); val b6mono = buffered(6); val b1 = buffered(1); val b6 = buffered(6); val bare = buffered(2)
        return listOf(
            Chain("StereoToMono(Buffered)", b2mono, TransformationFactory.conformToWidePair(b2mono, 1).also { assertTrue(it is StereoToMonoPcmSource) }),
            Chain(
                "StereoToMono(Multichannel(Buffered))", b6mono,
                TransformationFactory.conformToWidePair(b6mono, 1).also {
                    assertTrue(it is StereoToMonoPcmSource && (it.upstream is MultichannelToStereoPcmSource))
                },
            ),
            Chain("MonoToStereo(Buffered)", b1, TransformationFactory.conformToWidePair(b1, 2).also { assertTrue(it is MonoToStereoPcmSource) }),
            Chain("Multichannel(Buffered)", b6, TransformationFactory.conformToWidePair(b6, 2).also { assertTrue(it is MultichannelToStereoPcmSource) }),
            Chain("bare Buffered", bare, bare),
        )
    }

    /**
     * TA1 (what tested): for each of five live sources (StereoToMono over Buffered, StereoToMono over Multichannel over
     *   Buffered, MonoToStereo over Buffered, Multichannel over Buffered, and a bare Buffered), built by
     *   `conformToWidePair`, installed in a real [SwappablePcmSource]: the ring buffer's end-of-stream flag is raised, then
     *   `clearBufferEos()` is called; asserts the flag was up before and is DOWN after (the buffer's `resetForSeek` was
     *   reached through the wrappers) for every chain.
     * TA2 (user-observable): after the user seeks in a track that had already reached its end (or its last second) on a
     *   Wide session, including a surround or stereo track played as mono on a mono-only DAC, playback resumes from the
     *   new position instead of ending the track or skipping to the next.
     * TA3 (semantics): the post-seek EOS-clear law (§SC6, the Drain-Wait Crossing seek-latch cure) holds for every Wide
     *   conform shape; fold 4 item 3 (recursive unwrap, mono fold included).
     */
    @Test
    fun `T19 SwappablePcmSource clearBufferEos reaches the ring buffer through every conform wrapper`() {
        for (c in chains()) {
            assertTrue("${c.name}: flag raised", raise(c.buffered))
            SwappablePcmSource(c.outer).clearBufferEos()
            assertFalse("${c.name}: resetForSeek reached", c.buffered.buffer.isEndOfStream)
        }
    }

    /**
     * TA1 (what tested): the NON-queue [HotSwappableResamplerSource] (its `inner` is the conformed chain itself, no
     *   [SwappablePcmSource] between), in bypass (equal rates, no native resampler), over each of the five chains built by
     *   `conformToWidePair`: the ring buffer's end-of-stream flag is raised, `clearBufferEos()` is called; asserts the flag
     *   was up before and is DOWN after for every chain (`resetForSeek` reached through the conform wrapper).
     * TA2 (user-observable): after a seek in a track that had already ended, on a Wide session whose float source is
     *   conformed (surround folded to stereo, stereo folded to mono, mono doubled), playback resumes from the new
     *   position instead of ending the track.
     * TA3 (semantics): the post-seek EOS-clear law (§SC6, Seam 10: the resampler wrapper is the sole egress) holds for
     *   every conform shape, as `SwappablePcmSource.clearBufferEos` does (T19 above); Chosen Measure G1 fold 5 item 5
     *   (`unwrapConformWrappers` in the non-queue branch). Fails on the pre-fold-5 `inner as? BufferedPcmFloatSource` cast
     *   for the four wrapped chains (verified by the cast reading only the outermost class).
     */
    @Test
    fun `T26 non-queue HotSwappableResamplerSource clearBufferEos reaches the ring buffer through every conform wrapper`() {
        for (c in chains()) {
            val subject = HotSwappableResamplerSource(
                inner = c.outer, inputRateHz = 48_000, outputRateHz = 48_000, resamplerFactory = { up, _ -> up },
            )
            assertTrue("${c.name}: flag raised", raise(c.buffered))
            subject.clearBufferEos()
            assertFalse("${c.name}: resetForSeek reached", c.buffered.buffer.isEndOfStream)
        }
    }

    private val spec = StreamSpec(
        sampleRateHz = 48_000, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    /**
     * TA1 (what tested): the same five chains, each wrapped in a [SwappablePcmSource] as the session's float source and
     *   handed to a real [FloatPayloadAssembler]; the EOS flag is raised; `assembler.clearExhaustion()` is called; asserts
     *   the flag is DOWN afterwards (the assembler's cast-ladder reaches the buffer for the mono-fold shapes too), and
     *   that the assembler's own `isExhausted` is false after (it was true before for the empty ended buffer).
     * TA2 (user-observable): a post-seek resume on a Wide mono-wire session is not cut short by a stale end-of-stream
     *   latch: the track keeps playing from the seek point.
     * TA3 (semantics): Rite of the True Mirror invariant I15 (every conform shape unwraps before the cast-ladder) extended
     *   to the Wide mono wire; §SC6; fold 4 item 3 (every other wrapper-type-aware consumer).
     */
    @Test
    fun `T19 FloatPayloadAssembler clearExhaustion reaches the ring buffer through every conform wrapper`() {
        for (c in chains()) {
            val swappable = SwappablePcmSource(c.outer)
            val assembler = FloatPayloadAssembler(
                source = swappable, spec = spec, framesPerChunk = 64, bitPerfect = true,
                eqProcessorProvider = { null }, ledger = IntegrityLedger(16),
            )
            assertTrue("${c.name}: flag raised", raise(c.buffered))
            assertTrue("${c.name}: the empty ended buffer is exhausted", assembler.isExhausted)
            assembler.clearExhaustion()
            assertFalse("${c.name}: resetForSeek reached", c.buffered.buffer.isEndOfStream)
            assertFalse("${c.name}: no longer exhausted", assembler.isExhausted)
        }
        assertEquals(5, chains().size)
    }
}
