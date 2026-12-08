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

import com.voxmachinaaudio.player.common.SampleEncoding
import com.voxmachinaaudio.player.ui.diagnostics.SourceFormatRowDerivation
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Stated Encoding, G1 (campaign section 5 Render, 7) - the pure Format-row
 * derivation shared by the engine Peek card and the heretical Peek card.
 *
 * TA1 (what tested): feeds the derivation (codec label, depth, bitrate, rate, encoding) and
 *   asserts the hand-written Format-row string. Witnessed rows gain " float"/" integer" on the depth
 *   part and a "PCM*" codec label relabels to "PCM"; a null encoding, a FLAC row and an MP3 row
 *   return the pre-rite string byte-for-byte; a witnessed encoding with no depth adds no word.
 *
 * TA2 (user-observable): a 32-bit float WAV reads "PCM · 32-bit float · 96 kHz" in the Pipeline
 *   Peek on either lane; a 64-bit float WAV reads "PCM · 64-bit float · ..." not "PCM_F64LE";
 *   FLAC and MP3 rows look exactly as before.
 *
 * TA3 (semantics): Rite of the Stated Encoding L1/L5, I-SE-1 (null renders nothing, no depth
 *   means no word) and I-SE-2 (every Peek outside L2 byte-for-byte unchanged).
 *
 * Bound to SourceFormatRowDerivation.formatRow. Pre-rite strings are the existing "$codec · $depth · $rate"
 * with depth "N-bit" or "<kbps|—> kbps", rate via formatRate ("96 kHz", "44.1 kHz").
 */
class StatedEncodingFormatRowTest {

    /** Thin adapter over SourceFormatRowDerivation.formatRow. */
    private fun row(
        codec: String,
        bitDepth: Int?,
        bitrateKbps: Int?,
        rateHz: Int,
        encoding: SampleEncoding?,
    ): String = SourceFormatRowDerivation.formatRow(codec, bitDepth, bitrateKbps, rateLabel(rateHz), encoding)

    /** Hand-written rate labels (formatRate is private in the card); the pre-rite oracle strings. */
    private fun rateLabel(hz: Int): String = when (hz) {
        96_000 -> "96 kHz"
        48_000 -> "48 kHz"
        44_100 -> "44.1 kHz"
        8_000 -> "8 kHz"
        else -> error("no hand-written label for $hz")
    }

    @Test
    fun float32Wav_readsFloatWord() {
        assertEquals("PCM · 32-bit float · 96 kHz", row("PCM", 32, null, 96_000, SampleEncoding.FLOAT))
    }

    @Test
    fun int24Wav_readsIntWord() {
        assertEquals("PCM · 24-bit integer · 48 kHz", row("PCM", 24, null, 48_000, SampleEncoding.INTEGER))
    }

    @Test
    fun relabel_pcmF64le_floatSixtyFour_readsPcm() {
        assertEquals("PCM · 64-bit float · 96 kHz", row("PCM_F64LE", 64, null, 96_000, SampleEncoding.FLOAT))
    }

    @Test
    fun relabel_isCaseInsensitiveAndCoversOtherPcmLabels() {
        assertEquals("PCM · 64-bit integer · 44.1 kHz", row("PCM_S64LE", 64, null, 44_100, SampleEncoding.INTEGER))
        assertEquals("PCM · 32-bit float · 48 kHz", row("pcm_f32be", 32, null, 48_000, SampleEncoding.FLOAT))
    }

    @Test
    fun wavPack_codecLabelIsNotRelabelled() {
        assertEquals("WavPack · 24-bit integer · 44.1 kHz", row("WavPack", 24, null, 44_100, SampleEncoding.INTEGER))
        assertEquals("WavPack · 32-bit float · 96 kHz", row("WavPack", 32, null, 96_000, SampleEncoding.FLOAT))
    }

    @Test
    fun nullEncoding_isPreRiteStringByteForByte() {
        assertEquals("PCM · 32-bit · 96 kHz", row("PCM", 32, null, 96_000, null))
        assertEquals("PCM_F64LE · 64-bit · 96 kHz", row("PCM_F64LE", 64, null, 96_000, null))
        assertEquals("PCM_MULAW · — kbps · 8 kHz", row("PCM_MULAW", null, null, 8_000, null))
    }

    @Test
    fun depthNull_noWord_evenWithWitnessedEncoding() {
        assertEquals("PCM · — kbps · 96 kHz", row("PCM", null, null, 96_000, SampleEncoding.FLOAT))
        assertEquals("PCM · 320 kbps · 96 kHz", row("PCM", null, 320, 96_000, SampleEncoding.INTEGER))
    }

    @Test
    fun flacRow_unchanged() {
        assertEquals("FLAC · 24-bit · 96 kHz", row("FLAC", 24, null, 96_000, null))
    }

    @Test
    fun mp3Row_unchanged() {
        assertEquals("MP3 · 320 kbps · 44.1 kHz", row("MP3", null, 320, 44_100, null))
        assertEquals("MP3 · — kbps · 44.1 kHz", row("MP3", null, null, 44_100, null))
    }
}
