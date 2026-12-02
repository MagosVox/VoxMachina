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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.common.SampleEncoding
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Stated Encoding, G1 (campaign section 5 heretical, 7) - the heretical source-truth
 * factory's encoding witness.
 *
 * TA1 (what tested): calls HereticalSourceTruthFactory.forFfmpeg with (container, codec,
 *   integerEligible) and asserts the truth's encoding word: wv/wavpack true -> INTEGER,
 *   false -> FLOAT, null -> null; mp3 -> null.
 *
 * TA2 (user-observable): a WavPack float file on the heretical lane reads "float", an integer
 *   one reads "int", and a file whose open gave no witness reads nothing.
 *
 * TA3 (semantics): Rite of the Stated Encoding I-SE-1 (never fabricated: a null witness is null,
 *   not false) and F-SE-2 (heretical Peek states it through the shared function).
 */
class HereticalStatedEncodingWitnessTest {

    private fun truth(container: String?, codec: String, eligible: Boolean?, depth: Int = 24) =
        HereticalSourceTruthFactory.forFfmpeg(
            ffmpegCodecName = codec,
            rawBitDepth = depth,
            bitrateBps = 0,
            containerFormat = container,
            integerEligible = eligible, profile = -99,
        )

    @Test
    fun wavPack_true_isInteger() = assertEquals(SampleEncoding.INTEGER, truth("wv", "wavpack", true).sampleEncoding)

    @Test
    fun wavPack_false_isFloat() = assertEquals(SampleEncoding.FLOAT, truth("wv", "wavpack", false, 32).sampleEncoding)

    @Test
    fun wavPack_nullWitness_isNull() = assertNull(truth("wv", "wavpack", null).sampleEncoding)

    @Test
    fun outOfScopeContainer_isNull() = assertNull(truth("mp3", "mp3", null).sampleEncoding)
}
