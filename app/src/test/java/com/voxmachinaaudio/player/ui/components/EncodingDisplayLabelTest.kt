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

import android.media.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Disclosed Endpoint ([A1]/[A2]/[A4]) — tests for [encodingDisplayLabel].
 *
 * [encodingDisplayLabel] is the SINGLE human-readable `ENCODING_* → "<N>-bit <float|integer>"` mapping
 * (Regent ruling 2; Law XXV). Both the penitent Stream Rate row and the new Endpoint Rate row route
 * through it, so asserting against this real function pins both rows' display truth at one point.
 *
 * Contracts pinned:
 *  1. Recognized encodings → exact "<N>-bit <float|integer>" strings (16/24/32-int + 32-float).
 *  2. **32-bit regression ([A2]):** ENCODING_PCM_32BIT → "32-bit integer", NOT "16-bit". This pins the
 *     healed pre-existing bug (the old `outputBitDepth` ladder mapped 32BIT via `else -> 16`) so it
 *     cannot silently regress.
 *  3. **Fail-closed ([A4]):** an unrecognized / absent encoding (0, or any exotic value) → `null`,
 *     so the caller SUPPRESSES the row (never crashes, never mis-renders).
 */
class EncodingDisplayLabelTest {

    @Test
    fun float_isThirtyTwoBitFloat() {
        assertEquals("32-bit float", encodingDisplayLabel(AudioFormat.ENCODING_PCM_FLOAT))
    }

    @Test
    fun sixteenBit_isSixteenBitInt() {
        assertEquals("16-bit integer", encodingDisplayLabel(AudioFormat.ENCODING_PCM_16BIT))
    }

    @Test
    fun twentyFourBitPacked_isTwentyFourBitInt() {
        assertEquals("24-bit integer", encodingDisplayLabel(AudioFormat.ENCODING_PCM_24BIT_PACKED))
    }

    @Test
    fun thirtyTwoBit_isThirtyTwoBitInt() {
        // [A2] 32-bit regression assertion — must be "32-bit integer", NEVER "16-bit".
        val label = encodingDisplayLabel(AudioFormat.ENCODING_PCM_32BIT)
        assertEquals("32-bit integer", label)
        assert(label != "16-bit integer") { "32-bit-int regression: ENCODING_PCM_32BIT mislabeled as 16-bit" }
    }

    @Test
    fun absentEncoding_zero_suppresses() {
        // 0 = inert default (no endpoint witness / pre-34) → null → row suppressed ([A4]).
        assertNull(encodingDisplayLabel(0))
    }

    @Test
    fun exoticUnrecognizedEncoding_suppresses() {
        // An exotic-but-valid encoding the Engine never packs (e.g. IEC 61937 / proprietary) →
        // fail-closed null. 0x7FFF is not a recognized PCM ENCODING_* constant.
        assertNull(encodingDisplayLabel(0x7FFF))
    }
}
