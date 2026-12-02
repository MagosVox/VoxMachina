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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.SampleEncoding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Stated Encoding, G1 (campaign section 5 Carriage, 6 I-SE-3) - the engine factories
 * put the passed encoding on SourceMetadata.
 *
 * TA1 (what tested): calls SourceMetadataFactory.forFfmpeg and forHttpStream with one
 *   encoding and with null and asserts SourceMetadata.sampleEncoding equals the value passed.
 *   Expected values are the literal arguments.
 *
 * TA2 (user-observable): the encoding witnessed at open reaches the Pipeline Peek of a local or
 *   network WAV/WavPack/AIFF track; a dropped value would blank the "float"/"int" word, a
 *   swapped value would state the wrong encoding.
 *
 * TA3 (semantics): Rite of the Stated Encoding I-SE-3 (every track carries the witness) and
 *   I-SE-1 (null stays null, never defaulted).
 */
class SourceMetadataSampleEncodingCarriageTest {

    private fun ffmpeg(enc: SampleEncoding?) = SourceMetadataFactory.forFfmpeg(
        codecName = "pcm_f32le",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 96_000,
        channelCount = 2,
        bitDepth = 32,
        durationMs = 1_000L,
        bitrateKbps = null,
        sampleEncoding = enc,
    )

    private fun http(enc: SampleEncoding?) = SourceMetadataFactory.forHttpStream(
        codecName = "pcm_s24le",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 48_000,
        channelCount = 2,
        bitDepth = 24,
        durationMs = 1_000L,
        bitrateKbps = null,
        sourceIdentifier = "track",
        sampleEncoding = enc,
    )

    @Test
    fun forFfmpeg_carriesFloat() = assertEquals(SampleEncoding.FLOAT, ffmpeg(SampleEncoding.FLOAT).sampleEncoding)

    @Test
    fun forFfmpeg_nullStaysNull() = assertNull(ffmpeg(null).sampleEncoding)

    @Test
    fun forHttpStream_carriesInteger() = assertEquals(SampleEncoding.INTEGER, http(SampleEncoding.INTEGER).sampleEncoding)

    @Test
    fun forHttpStream_nullStaysNull() = assertNull(http(null).sampleEncoding)
}
