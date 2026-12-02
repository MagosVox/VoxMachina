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

// Rite of the Witnessed Family G3, §3.4.1: Heretical shows the opened source's length when the extractor gives none.
// Zero engine.* or audio.* imports — Hard Seal.
package com.voxmachinaaudio.player.heretical.decode

import android.content.Context
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [HereticalDecodeResolver.openWith] with injected rungs (the HereticalDecodeResolverLadderTest strategy): the probed
 * duration is kept when the extractor gives one; when it gives none (-1) the sovereign source's own stated length is
 * carried instead; a source that states none leaves -1; the MediaCodec fallback rung is untouched.
 *
 * DECLARED SEAMS: the Robolectric sdk-34 runner (openWith's `Uri.parse` / `Log`); the rungs and the length reader are
 * in-test closures, so no decoder runs. The default length reader is asked of a non-FFmpeg source (it states none).
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WitnessedFamilyHereticalLengthTest {

    private val roboContext: Context = RuntimeEnvironment.getApplication()
    private val uri = "content://com.example.test/audio/1"

    private class FakeSeekableSource : SeekablePcmSource {
        override val sampleRateHz: Int = 48_000
        override val channelCount: Int = 2
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun seekTo(framePosition: Long) = Unit
        override fun close() = Unit
    }

    private fun open(probedMs: Long, sourceMs: Long) = HereticalDecodeResolver.openWith(
        context = roboContext,
        uriString = uri,
        probe = { _, _ -> "audio/true-hd" to probedMs },
        sovereign = { _, _, _ -> FakeSeekableSource() to "FFmpeg" },
        fallback = { _, _ -> error("the fallback is not reached when the sovereign opens") },
        codecNameOf = { "truehd" },
        sourceDurationMsOf = { sourceMs },
    )!!

    /**
     * TA1 (what tested): probe -1 with a source stating 10,000 ms carries 10,000; probe 9,000 keeps 9,000 whatever the
     *   source states; probe -1 with a source stating none (-1) stays -1.
     * TA2 (user-observable): on Heretical, a file Android's extractor cannot time (an .mka TrueHD, a raw AC-3/DTS
     *   stream) shows the length FFmpeg states; a file the extractor times shows what it showed before.
     * TA3 (semantics): §3.4.1; display only (the content target is the worker's unknown ceiling).
     */
    @Test
    fun `the source's length is shown only when the extractor gives none`() {
        assertEquals(10_000L, open(-1L, 10_000L).probedDurationMs)
        assertEquals(9_000L, open(9_000L, 10_000L).probedDurationMs)
        assertEquals(-1L, open(-1L, -1L).probedDurationMs)
    }

    /**
     * TA1 (what tested): the default length reader returns -1 for a source that is not the FFmpeg source.
     * TA2 (user-observable): a libFLAC-decoded file's shown length is unchanged.
     * TA3 (semantics): §3.4.1 reaches the FFmpeg arm only.
     */
    @Test
    fun `a non-FFmpeg source states no length to the resolver`() {
        assertEquals(-1L, HereticalDecodeResolver.ffmpegSourceDurationMs(FakeSeekableSource()))
    }

    /** A real Heretical [FfmpegPcmSource] with the rate and total its native open would have set, planted by reflection. */
    private fun openedFfmpeg(rateHz: Int, totalFrames: Long): FfmpegPcmSource {
        val s = FfmpegPcmSource(roboContext, android.net.Uri.parse(uri))
        fun field(n: String) = FfmpegPcmSource::class.java.getDeclaredField(n).also { it.isAccessible = true }
        field("_sampleRateHz").setInt(s, rateHz)
        field("_totalFrames").setLong(s, totalFrames)
        return s
    }

    /**
     * TA1 (what tested): the DEFAULT length reader ([HereticalDecodeResolver.ffmpegSourceDurationMs], the one `openWith`
     *   uses when none is injected) over a real Heretical [FfmpegPcmSource]: 480,000 frames at 48 kHz states 10,000 ms;
     *   441,000 at 44.1 kHz states 10,000 ms; no total (0, a raw TrueHD/MLP open) states none (-1). Then the real
     *   `openWith` with that reader left at its default and an extractor that gives none (-1) carries 10,000 ms.
     * TA2 (user-observable): on Heretical, a file Android's extractor cannot time (a TrueHD `.mka`, a raw AC-3 or DTS
     *   stream) shows the length FFmpeg states, in place of no length.
     * TA3 (semantics): lock §3.4.1. Mutation caught that the injected-closure tests did not: the default reader
     *   returning -1 always, or dividing by the wrong rate.
     */
    @Test
    fun `the default length reader states an FFmpeg source's own length`() {
        assertEquals(10_000L, HereticalDecodeResolver.ffmpegSourceDurationMs(openedFfmpeg(48_000, 480_000L)))
        assertEquals(10_000L, HereticalDecodeResolver.ffmpegSourceDurationMs(openedFfmpeg(44_100, 441_000L)))
        assertEquals(-1L, HereticalDecodeResolver.ffmpegSourceDurationMs(openedFfmpeg(48_000, 0L)))
        val opened = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = uri,
            probe = { _, _ -> "audio/x-matroska" to -1L },
            sovereign = { _, _, _ -> openedFfmpeg(48_000, 480_000L) to "FFmpeg" },
            fallback = { _, _ -> error("the fallback is not reached when the sovereign opens") },
            codecNameOf = { "truehd" },
        )!!
        assertEquals(10_000L, opened.probedDurationMs)
    }
}
