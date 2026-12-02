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

package com.voxmachinaaudio.player.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Stated Encoding, G1 (campaign section 5, 7) - table test of [stateEncoding].
 *
 * TA1 (what tested): calls the pure [stateEncoding] with every WAV/AIFF PCM codec name, the
 *   WavPack container/codec with integerEligible true/false/null, the out-of-scope containers
 *   (w64, caf), lossy PCM-container codecs, FLAC/MP3 and null inputs; asserts the hand-written
 *   FLOAT / INTEGER / null from the campaign section 5 rule. Expected values are literals,
 *   never computed from the function.
 *
 * TA2 (user-observable): the Pipeline Peek Format row says "float" for a 32-bit float WAV and
 *   "int" for a 24-bit integer WAV, says nothing for MP3/FLAC/mu-law/ADPCM or an unwitnessed
 *   WavPack, and never paints "float" or "int" on a file whose encoding was not witnessed.
 *
 * TA3 (semantics): preserves the Rite of the Stated Encoding L2/L4 and I-SE-1 (SR5: never
 *   fabricated; null renders nothing); the WAV/AIFF codec name governs, integerEligible is not
 *   consulted there.
 */
class StateEncodingTest {

    private val wavPcmExpected: List<Pair<String, SampleEncoding>> = listOf(
        "pcm_s16le" to SampleEncoding.INTEGER,
        "pcm_s24le" to SampleEncoding.INTEGER,
        "pcm_s32le" to SampleEncoding.INTEGER,
        "pcm_s64le" to SampleEncoding.INTEGER,
        "pcm_u8" to SampleEncoding.INTEGER,
        "pcm_s8" to SampleEncoding.INTEGER,
        "pcm_f32le" to SampleEncoding.FLOAT,
        "pcm_f64le" to SampleEncoding.FLOAT,
        "pcm_s16be" to SampleEncoding.INTEGER,
        "pcm_s24be" to SampleEncoding.INTEGER,
        "pcm_s32be" to SampleEncoding.INTEGER,
        "pcm_f32be" to SampleEncoding.FLOAT,
        "pcm_f64be" to SampleEncoding.FLOAT,
    )

    @Test
    fun wav_everyPcmCodecName_isClassedFromTheName() {
        for ((codec, expected) in wavPcmExpected) {
            assertEquals("wav/$codec", expected, stateEncoding("wav", codec, null))
        }
    }

    @Test
    fun aiff_everyPcmCodecName_isClassedFromTheName() {
        for ((codec, expected) in wavPcmExpected) {
            assertEquals("aiff/$codec", expected, stateEncoding("aiff", codec, null))
        }
    }

    @Test
    fun wavAndAiff_integerEligibleIsNotConsulted() {
        assertEquals(SampleEncoding.INTEGER, stateEncoding("wav", "pcm_s24le", false))
        assertEquals(SampleEncoding.FLOAT, stateEncoding("wav", "pcm_f32le", true))
        assertEquals(SampleEncoding.FLOAT, stateEncoding("aiff", "pcm_f32be", true))
        assertEquals(SampleEncoding.INTEGER, stateEncoding("aiff", "pcm_s16be", false))
    }

    @Test
    fun wavPack_integerEligibleDecidesTheEncoding() {
        assertEquals(SampleEncoding.INTEGER, stateEncoding("wv", "wavpack", true))
        assertEquals(SampleEncoding.FLOAT, stateEncoding("wv", "wavpack", false))
        assertNull(stateEncoding("wv", "wavpack", null))
    }

    @Test
    fun wavPack_nonWavpackCodec_isNull() {
        assertNull(stateEncoding("wv", "pcm_s16le", true))
        assertNull(stateEncoding("wv", "pcm_f32le", false))
        assertNull(stateEncoding("wv", "flac", true))
    }

    @Test
    fun wavpackCodecOutsideWvContainer_isNull() {
        assertNull(stateEncoding("wav", "wavpack", true))
        assertNull(stateEncoding("wavpack", "wavpack", true))
    }

    @Test
    fun w64AndCaf_areOutOfScope() {
        assertNull(stateEncoding("w64", "pcm_f32le", null))
        assertNull(stateEncoding("caf", "pcm_f32le", null))
        assertNull(stateEncoding("w64", "pcm_s16le", true))
        assertNull(stateEncoding("caf", "pcm_s24le", false))
    }

    @Test
    fun lossyCodecsInWavAndAiff_areNull() {
        for (codec in listOf("pcm_mulaw", "pcm_alaw", "adpcm_ms", "adpcm_ima_wav", "mp3")) {
            assertNull("wav/$codec", stateEncoding("wav", codec, null))
            assertNull("wav/$codec eligible=true", stateEncoding("wav", codec, true))
            assertNull("aiff/$codec", stateEncoding("aiff", codec, null))
        }
    }

    @Test
    fun flacAndMp3_areNull() {
        assertNull(stateEncoding("flac", "flac", true))
        assertNull(stateEncoding("flac", "flac", false))
        assertNull(stateEncoding("mp3", "mp3", null))
        assertNull(stateEncoding("mp3", "mp3", true))
    }

    @Test
    fun nullInputs_areNull() {
        assertNull(stateEncoding(null, null, null))
        assertNull(stateEncoding(null, "pcm_f32le", null))
        assertNull(stateEncoding("wav", null, null))
        assertNull(stateEncoding("wv", null, true))
        assertNull(stateEncoding(null, "wavpack", true))
    }

    @Test
    fun matchingIsExact_notCaseFoldedNorSubstring() {
        assertNull(stateEncoding("WAV", "pcm_f32le", null))
        assertNull(stateEncoding("wav", "PCM_F32LE", null))
        assertNull(stateEncoding("wav,w64", "pcm_f32le", null))
    }
}
