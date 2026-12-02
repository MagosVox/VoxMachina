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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - [ModulationStageDerivation]: the real functions the Signal Path
 * card, the Now Playing format line and the advanced diagnostics call. Expected strings are
 * hand-written from the render truth's fields. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulationStageDerivationTest {

    /**
     * TA1 (what tested): [ModulationStageDerivation.derive] for a DSD256, 7th-order, "x64", -6.02 dB,
     *   trimmed render returns target "DSD256 · 7th order", oversample "×64" (glyph), headroom
     *   "−6.02 dB · intrinsic — SACD 50 % modulation reference" (U+2212 minus), delay "trimmed"; for a
     *   "147/80 -> x32" stage with loop order 3 and an untrimmed unit returns "147/80 → ×32",
     *   "3rd order", "not trimmed"; a wire rate outside [DsdRate] renders as "<n> Hz"; no row contains
     *   the word "loss".
     * TA2 (user-observable): The MODULATION stage states what the unit really did for this track -
     *   the rate, the loop order, the oversampling, the intrinsic reference, the delay posture - and
     *   never frames the headroom as a loss.
     * TA3 (semantics): The derivation's KDoc (the render-derived rows come from the render truth;
     *   no row text describes the headroom as a loss); `charter.I` (fidelity truth).
     */
    @Test
    fun `the four rows are the render truth's own figures`() {
        val a = ModulationStageDerivation.derive(ModulatedRenderFixtures.modulated())
        assertEquals("DSD256 · 7th order", a.target)
        assertEquals("×64", a.oversample)
        assertEquals("−6.02 dB · intrinsic — SACD 50 % modulation reference", a.headroom)
        assertEquals("trimmed", a.delay)

        val b = ModulationStageDerivation.derive(
            ModulatedRenderFixtures.modulated(rate = DsdRate.DSD128, oversampleStage = "147/80 -> x32", loopOrder = 3, leadingDelayTrimmed = false),
        )
        assertEquals("DSD128 · 3rd order", b.target)
        assertEquals("147/80 → ×32", b.oversample)
        assertEquals("not trimmed", b.delay)

        val odd = ModulatedRenderFixtures.modulated().let { it.copy(wire = it.wire.copy(dsdRateHz = 12_345_678L)) }
        assertEquals("12345678 Hz · 7th order", ModulationStageDerivation.derive(odd).target)

        listOf(a, b).forEach { rows ->
            assertFalse(listOf(rows.target, rows.oversample, rows.headroom, rows.delay).any { it.contains("loss", ignoreCase = true) })
        }
    }

    /**
     * TA1 (what tested): [ModulationStageDerivation.formatLine] for FLAC 44.1 kHz / 16-bit into DSD256
     *   is "FLAC 44.1 kHz / 16 → DSD256"; for 48 kHz / 24-bit into DSD128 "FLAC 48 kHz / 24 → DSD128";
     *   a lossy source (bit depth null) omits the depth: "MP3 44.1 kHz → DSD64"; a non-integer kHz
     *   (22 050 Hz) prints its true rate with trailing zeros trimmed: "22.05 kHz" (never rounded to "22.1").
     * TA2 (user-observable): The format line under the artist states the source as it is and the DSD
     *   rate it was modulated to; a bit depth is never invented for a lossy file.
     * TA3 (semantics): `charter.I` (fidelity readout is truth, never cut) and the format-line KDoc
     *   (placeholder copy until the Linguistica pass at G3: this test pins structure, and is amended
     *   with the copy).
     */
    @Test
    fun `the format line states the source and the rate it was modulated to`() {
        assertEquals("FLAC 44.1 kHz / 16 → DSD256", ModulationStageDerivation.formatLine(ModulatedRenderFixtures.modulated()))
        val flac24: SourceMetadata = ModulatedRenderFixtures.source(sampleRateHz = 48_000, bitDepth = 24)
        assertEquals(
            "FLAC 48 kHz / 24 → DSD128",
            ModulationStageDerivation.formatLine(ModulatedRenderFixtures.modulated(rate = DsdRate.DSD128, source = flac24)),
        )
        val mp3 = ModulatedRenderFixtures.source(codec = "MP3", codecClass = CodecClass.LOSSY, bitDepth = null)
        assertEquals(
            "MP3 44.1 kHz → DSD64",
            ModulationStageDerivation.formatLine(ModulatedRenderFixtures.modulated(rate = DsdRate.DSD64, source = mp3)),
        )
        val odd = ModulatedRenderFixtures.source(sampleRateHz = 22_050)
        assertTrue(ModulationStageDerivation.formatLine(ModulatedRenderFixtures.modulated(source = odd)).contains("22.05 kHz"))
    }

    /**
     * TA1 (what tested): [ModulationStageDerivation.channelTransformsFor] returns
     *   DUPLICATE_MONO_TO_STEREO for 1 channel, an empty list for 2, DOWNMIX_TO_STEREO for 3 and 6;
     *   `ordinal` renders 1st 2nd 3rd 4th 11th 12th 13th 21st 22nd; `signedDb` renders -6.02 as
     *   "−6.02 dB", 0.0 as "0.00 dB" and 1.5 as "1.50 dB".
     * TA2 (user-observable): The channel-conform stage names mono fan-out and surround downmix for a
     *   modulated track exactly as the PCM path names them; the numbers read cleanly.
     * TA3 (semantics): The one `deriveSacredChannelConform` derivation reused (no second one) and the
     *   session's actual conform ([com.voxmachinaaudio.player.audio.transform.TransformationFactory]).
     */
    @Test
    fun `channel transforms, ordinals and signed dB`() {
        assertEquals(listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO), ModulationStageDerivation.channelTransformsFor(1))
        assertEquals(emptyList<TransformationRequirement>(), ModulationStageDerivation.channelTransformsFor(2))
        assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), ModulationStageDerivation.channelTransformsFor(3))
        assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), ModulationStageDerivation.channelTransformsFor(6))

        val expected = mapOf(1 to "1st", 2 to "2nd", 3 to "3rd", 4 to "4th", 7 to "7th", 11 to "11th", 12 to "12th", 13 to "13th", 21 to "21st", 22 to "22nd")
        expected.forEach { (n, s) -> assertEquals(s, ModulationStageDerivation.ordinal(n)) }

        assertEquals("−6.02 dB", ModulationStageDerivation.signedDb(-6.02))
        assertEquals("0.00 dB", ModulationStageDerivation.signedDb(0.0))
        assertEquals("1.50 dB", ModulationStageDerivation.signedDb(1.5))
    }
}
