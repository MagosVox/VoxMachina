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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Rite of the Released Producer — Half A regression tests for float and
 * integer PCM producer pipelines.
 *
 * For each primitive: wraps a non-exhausting (infinite) upstream, starts the
 * producer, calls stopAndJoin(), then asserts pipeline.source.isExhausted is true.
 *
 * The defect was: the finally block did not call signalEndOfStream(), so
 * isExhausted stayed false after graceful stop — the pacing loop would stall
 * for ≤5s instead of completing cleanly.
 *
 * These pipelines are prewarm-owned (PrewarmController stops them before a
 * staged-orphan can occur), so FIX 1 (consumer-closed exit) is NOT needed here.
 * Only the Half A EOS contract is verified.
 */
class BufferedProducerPipelineGracefulStopTest {

    private val format = SourceFormat(
        sampleRateHz = 44100,
        channelCount = 2,
        sourceBitDepth = 32,
    )

    // ---- Float pipeline (BufferedSourcePipeline) ----

    private fun infiniteFloatSource() = object : PcmFloatSource {
        override val sampleRateHz = 44100
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            target.fill(0.5f, 0, requestedFrames * channelCount)
            return requestedFrames
        }
        override fun close() {}
    }

    /**
     * Half A regression — float primitive (BufferedSourcePipeline).
     *
     * Confirms that pipeline.source.isExhausted becomes true after stopAndJoin()
     * on a non-exhausting upstream. Sibling of the DSD byte and DSD-PCM tests.
     */
    @Test
    fun `float pipeline -- graceful-stop signals EOS -- isExhausted true after stopAndJoin`() {
        val pipeline = BufferedSourcePipeline.wrap(
            upstream = infiniteFloatSource(),
            format = format,
            bufferCapacityFrames = 200,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        pipeline.stopAndJoin(timeoutMs = 1000)

        val drain = FloatArray(format.channelCount * 1024)
        var attempts = 0
        while (!pipeline.source.isExhausted && attempts++ < 200) {
            pipeline.source.readInterleaved(drain, 1024)
            Thread.sleep(1)
        }
        assertTrue(
            "pipeline.source.isExhausted must be true after stopAndJoin — Half A EOS contract",
            pipeline.source.isExhausted,
        )
    }

    // ---- Integer byte pipeline (BufferedByteSourcePipeline) ----

    private val byteFormat = SourceFormat(
        sampleRateHz = 44100,
        channelCount = 2,
        sourceBitDepth = 24,
    )

    private fun infiniteByteSource(): PcmByteSource = object : PcmByteSource {
        override val sampleRateHz = 44100
        override val channelCount = 2
        override val bitDepth = 24
        override val bytesPerSample = 3  // 24-bit
        override val isExhausted = false
        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            target.fill(0x55.toByte(), 0, requestedFrames * bytesPerFrame)
            return requestedFrames
        }
        override fun close() {}
    }

    /**
     * Half A regression — integer byte primitive (BufferedByteSourcePipeline).
     *
     * Confirms that pipeline.source.isExhausted becomes true after stopAndJoin()
     * on a non-exhausting upstream. Sibling of the DSD byte and DSD-PCM tests.
     */
    @Test
    fun `integer pipeline -- graceful-stop signals EOS -- isExhausted true after stopAndJoin`() {
        val pipeline = BufferedByteSourcePipeline.wrap(
            upstream = infiniteByteSource(),
            format = byteFormat,
            bufferCapacityFrames = 200,
            minReadyFrames = 10,
        )
        pipeline.producerThread.start()
        pipeline.readyLatch.await(2, TimeUnit.SECONDS)

        pipeline.stopAndJoin(timeoutMs = 1000)

        val drain = ByteArray(pipeline.bytesPerFrame * 1024)
        var attempts = 0
        while (!pipeline.source.isExhausted && attempts++ < 200) {
            pipeline.source.readBytes(drain, 1024)
            Thread.sleep(1)
        }
        assertTrue(
            "pipeline.source.isExhausted must be true after stopAndJoin — Half A EOS contract",
            pipeline.source.isExhausted,
        )
    }
}
