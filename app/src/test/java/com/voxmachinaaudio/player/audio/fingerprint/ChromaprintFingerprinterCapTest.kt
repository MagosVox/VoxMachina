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

package com.voxmachinaaudio.player.audio.fingerprint

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure cap-arithmetic test for [ChromaprintFingerprinter.computeFramesToFeed]
 * — Rite of the Attested Identity, Gate 2 ("Fingerprint tap, native").
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G2:
 * "~120s cap."
 *
 * Deliberately does NOT exercise [ChromaprintFingerprinter] end-to-end via
 * JNI — `System.loadLibrary("voxmachina_chromaprint")` is not loadable on
 * the JVM-only Robolectric/Gradle unit-test environment (confirmed
 * precedent:
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoderDsdDecimationTest]'s
 * own KDoc documents the identical native-library ceiling for a sibling
 * bridge). The cap-trimming MATH was extracted into a pure, directly
 * testable function specifically so this class's most important safety
 * property — "never feeds past the cap, regardless of native availability"
 * — has a genuine unit-test proof rather than being buried inside an
 * unreachable JNI call.
 */
class ChromaprintFingerprinterCapTest {

    @Test
    fun `feeds the full slice while under the cap`() {
        val fed = ChromaprintFingerprinter.computeFramesToFeed(
            requestedFrames = 1000,
            framesFedSoFar = 0L,
            capFrames = 120L * 44_100,
        )
        assertEquals(1000, fed)
    }

    @Test
    fun `trims the slice when it would cross the cap`() {
        val capFrames = 120L * 44_100
        val fed = ChromaprintFingerprinter.computeFramesToFeed(
            requestedFrames = 1000,
            framesFedSoFar = capFrames - 500,
            capFrames = capFrames,
        )
        assertEquals(500, fed)
    }

    @Test
    fun `feeds nothing once the cap is already reached`() {
        val capFrames = 120L * 44_100
        val fed = ChromaprintFingerprinter.computeFramesToFeed(
            requestedFrames = 1000,
            framesFedSoFar = capFrames,
            capFrames = capFrames,
        )
        assertEquals(0, fed)
    }

    @Test
    fun `feeds nothing once the cap is exceeded`() {
        val capFrames = 120L * 44_100
        val fed = ChromaprintFingerprinter.computeFramesToFeed(
            requestedFrames = 1000,
            framesFedSoFar = capFrames + 1,
            capFrames = capFrames,
        )
        assertEquals(0, fed)
    }

    @Test
    fun `zero or negative requested frames is always zero`() {
        assertEquals(0, ChromaprintFingerprinter.computeFramesToFeed(0, 0L, 1000L))
        assertEquals(0, ChromaprintFingerprinter.computeFramesToFeed(-5, 0L, 1000L))
    }

    @Test
    fun `never returns more than requested even with an enormous remaining budget`() {
        val fed = ChromaprintFingerprinter.computeFramesToFeed(
            requestedFrames = 200,
            framesFedSoFar = 0L,
            capFrames = Long.MAX_VALUE / 2,
        )
        assertEquals(200, fed)
    }
}
