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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr as HereticalConvolverIr
import com.voxmachinaaudio.player.heretical.dsp.WavParseError as HereticalWavParseError
import com.voxmachinaaudio.player.heretical.dsp.WavParseResult as HereticalWavParseResult
import com.voxmachinaaudio.player.heretical.dsp.WavParser as HereticalWavParser

/**
 * Rite of the Stated Room G3, the MIRROR PAIRS (Juris P1-1): `ConvolverIr` and `WavParser` take the identical edit in the engine and the heretical lane.
 * One pin per fact, run against both lanes, so a lane that drifts from the other fails here and not in the field.
 *
 * - `peakGainHz: Float? = null` is the last constructor parameter (an old positional call still builds, with null), and it enters `equals` and `hashCode`
 *   NULL-SAFELY: two silent IRs (both null) are equal and hash alike, never NaN != NaN (Logis P1-4); a different Hz, or null against a figure, is unequal.
 * - The parser's frame refusal is `TOO_MANY_FRAMES` and fills `frames` (per channel) and `rateHz` (the file's); every other failure leaves both null.
 */
class StatedRoomG3MirrorPairTest {

    private fun engineIr(hz: Float?, name: String = "r") = ConvolverIr(
        samples = floatArrayOf(0.5f, 0.25f), taps = 2, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000,
        peakGainDb = 1.5f, displayName = name, sourceUri = null, rawSamples = floatArrayOf(0.5f, 0.25f), spectrumDb = null, peakGainHz = hz,
    )

    private fun hereticalIr(hz: Float?, name: String = "r") = HereticalConvolverIr(
        samples = floatArrayOf(0.5f, 0.25f), taps = 2, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000,
        peakGainDb = 1.5f, displayName = name, sourceUri = null, rawSamples = floatArrayOf(0.5f, 0.25f), spectrumDb = null, peakGainHz = hz,
    )

    // TA1: ConvolverIr (engine) built WITHOUT peakGainHz has peakGainHz null (the default, so every positional call in the old tests still compiles); built with 1,000.5f it reads 1,000.5f. equals: two IRs with null Hz are equal and have equal hashCodes
    //   (null-safe: a NaN field would make them unequal); two with the same figure are equal; 1,000.5f vs 2,000.5f unequal; null vs 1,000.5f unequal in BOTH directions; a differing hashCode is not required but the equal pairs must agree.
    // TA2: a re-fit IR that stays silent is still equal to its own copy, so a StateFlow of loaded IRs does not re-emit it forever.
    // TA3: Stated Room G3 production item 1 (carrier: "in both equals (null-safe, never NaN, so two silent IRs stay equal: Logis P1-4) and hashCode").
    @Test
    fun `engine ConvolverIr compares peakGainHz null-safely and defaults it to null`() {
        val noHz = ConvolverIr(
            samples = floatArrayOf(0.5f, 0.25f), taps = 2, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000,
            peakGainDb = 1.5f, displayName = "r", sourceUri = null, rawSamples = floatArrayOf(0.5f, 0.25f), spectrumDb = null,
        )
        assertNull("the default is null", noHz.peakGainHz)
        assertEquals(1_000.5f, engineIr(1_000.5f).peakGainHz)
        assertEquals(engineIr(null), engineIr(null))
        assertEquals(engineIr(null).hashCode(), engineIr(null).hashCode())
        assertEquals(noHz, engineIr(null))
        assertEquals(engineIr(1_000.5f), engineIr(1_000.5f))
        assertEquals(engineIr(1_000.5f).hashCode(), engineIr(1_000.5f).hashCode())
        assertNotEquals(engineIr(1_000.5f), engineIr(2_000.5f))
        assertNotEquals(engineIr(null), engineIr(1_000.5f))
        assertNotEquals(engineIr(1_000.5f), engineIr(null))
    }

    // TA1: the same pins on the HERETICAL lane's ConvolverIr (the mirror pair): default null, 1,000.5f read back, null-safe equals and hashCode, null vs a figure unequal both ways.
    // TA2 / TA3: as above; mirror parity (Juris P1-1): the two lanes' IRs behave identically on the one new field.
    @Test
    fun `heretical ConvolverIr compares peakGainHz null-safely and defaults it to null`() {
        val noHz = HereticalConvolverIr(
            samples = floatArrayOf(0.5f, 0.25f), taps = 2, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000,
            peakGainDb = 1.5f, displayName = "r", sourceUri = null, rawSamples = floatArrayOf(0.5f, 0.25f), spectrumDb = null,
        )
        assertNull("the default is null", noHz.peakGainHz)
        assertEquals(1_000.5f, hereticalIr(1_000.5f).peakGainHz)
        assertEquals(hereticalIr(null), hereticalIr(null))
        assertEquals(hereticalIr(null).hashCode(), hereticalIr(null).hashCode())
        assertEquals(noHz, hereticalIr(null))
        assertEquals(hereticalIr(1_000.5f), hereticalIr(1_000.5f))
        assertEquals(hereticalIr(1_000.5f).hashCode(), hereticalIr(1_000.5f).hashCode())
        assertNotEquals(hereticalIr(1_000.5f), hereticalIr(2_000.5f))
        assertNotEquals(hereticalIr(null), hereticalIr(1_000.5f))
        assertNotEquals(hereticalIr(1_000.5f), hereticalIr(null))
    }

    // TA1: the heretical WavParser: a 44,100 Hz mono file of 101 frames against a cap of 100 fails TOO_MANY_FRAMES with frames 101 and rateHz 44,100 (hand: the builder's arguments); a STEREO 96,000 Hz file of 7 frames per channel (14 samples) against a cap of 6
    //   reports frames 7 (per channel) and rate 96,000; a file exactly at the cap parses; the other failures (empty data chunk, missing fmt chunk, missing data chunk) carry null, null.
    // TA2: the refusal's length in time follows the file's own rate in both lanes alike.
    // TA3: Stated Room G3 production item 6 ("Both lanes identically (mirror pair)").
    @Test
    fun `heretical WavParser frame refusal carries the file's frames and rate and no other failure does`() {
        val over = HereticalWavParser.parse(WavBuilder.pcm16(44_100, 1, ShortArray(101) { 0 }), maxSamplesPerChannel = 100) as HereticalWavParseResult.Failure
        assertEquals(HereticalWavParseError.TOO_MANY_FRAMES, over.error)
        assertEquals(101L, over.frames)
        assertEquals(44_100, over.rateHz)
        val stereo = HereticalWavParser.parse(WavBuilder.pcm16(96_000, 2, ShortArray(14) { 0 }), maxSamplesPerChannel = 6) as HereticalWavParseResult.Failure
        assertEquals(7L, stereo.frames)
        assertEquals(96_000, stereo.rateHz)
        assertTrue("exactly the cap parses", HereticalWavParser.parse(WavBuilder.pcm16(44_100, 1, ShortArray(100) { 0 }), maxSamplesPerChannel = 100) is HereticalWavParseResult.Success)
        for (bytes in listOf(WavBuilder.emptyDataChunk(), WavBuilder.missingFmtChunk(), WavBuilder.missingDataChunk())) {
            val f = HereticalWavParser.parse(bytes, 1024) as HereticalWavParseResult.Failure
            assertNull("${f.error} carries no frames", f.frames)
            assertNull("${f.error} carries no rate", f.rateHz)
        }
    }

    // TA1: the ENGINE WavParser's twin of the above (stereo 96,000 Hz, 7 frames per channel against a cap of 6): frames 7, rate 96,000, TOO_MANY_FRAMES. (The mono 44,100 Hz case is in WavParserTest.)
    // TA2 / TA3: mirror parity of the two parsers on the new fields.
    @Test
    fun `engine WavParser frame refusal reports per-channel frames at the file's rate`() {
        val stereo = WavParser.parse(WavBuilder.pcm16(96_000, 2, ShortArray(14) { 0 }), maxSamplesPerChannel = 6) as WavParseResult.Failure
        assertEquals(WavParseError.TOO_MANY_FRAMES, stereo.error)
        assertEquals(7L, stereo.frames)
        assertEquals(96_000, stereo.rateHz)
    }
}
