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

import com.voxmachinaaudio.player.audio.PayloadFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [packOutputLabel] is the single PACK Output words for a payload token.
 * Expected strings are hand-written; none is computed by the production function.
 *
 * TA1: every PayloadFormat token maps to its exact string.
 * TA2: a listener never sees a raw token (no underscore, no upper-case code name) on a PCM row.
 * TA3: the "padded to" width is the token's subslot (24 for S16_IN_S24_3LE, 32 for the 4-byte tokens); the depth is the one passed in.
 */
class PackOutputLabelTest {

    @Test fun s16Le_isDepthAlone() = assertEquals("16-bit", packOutputLabel(PayloadFormat.S16_LE, 16))

    @Test fun s24_3Le_isDepthAlone() = assertEquals("24-bit", packOutputLabel(PayloadFormat.S24_3LE, 24))

    @Test fun s32Le_isDepthAlone() = assertEquals("32-bit", packOutputLabel(PayloadFormat.S32_LE, 32))

    @Test fun s24In32_isPaddedToThirtyTwo() = assertEquals("24-bit · padded to 32", packOutputLabel(PayloadFormat.S24_IN_32, 24))

    @Test fun s24In32Lsb_isPaddedToThirtyTwo() = assertEquals("24-bit · padded to 32", packOutputLabel(PayloadFormat.S24_IN_32_LSB, 24))

    @Test fun s16In4ByteSubslot_isPaddedToThirtyTwo() =
        assertEquals("16-bit · padded to 32", packOutputLabel(PayloadFormat.S16_IN_4BYTE_SUBSLOT, 16))

    @Test fun s16InS24_3Le_isPaddedToTwentyFour() =
        assertEquals("16-bit · padded to 24", packOutputLabel(PayloadFormat.S16_IN_S24_3LE, 16))

    @Test fun dop_isDoP() = assertEquals("DoP", packOutputLabel(PayloadFormat.DOP_24, 24))

    @Test fun dsdRaw_isDsdNative() = assertEquals("DSD Native", packOutputLabel(PayloadFormat.DSD_RAW, 1))

    @Test fun depthPassedInIsTheDepthPrinted() {
        assertEquals("20-bit", packOutputLabel(PayloadFormat.S24_3LE, 20))
        assertEquals("24-bit · padded to 32", packOutputLabel(PayloadFormat.S16_IN_4BYTE_SUBSLOT, 24))
    }

    /** A new PayloadFormat token fails here until it is given a hand-written expectation. */
    @Test fun everyTokenHasAnExpectation() {
        val expected = mapOf(
            PayloadFormat.S16_LE to "16-bit",
            PayloadFormat.S24_3LE to "16-bit",
            PayloadFormat.S24_IN_32 to "16-bit · padded to 32",
            PayloadFormat.S24_IN_32_LSB to "16-bit · padded to 32",
            PayloadFormat.S32_LE to "16-bit",
            PayloadFormat.DOP_24 to "DoP",
            PayloadFormat.DSD_RAW to "DSD Native",
            PayloadFormat.S16_IN_S24_3LE to "16-bit · padded to 24",
            PayloadFormat.S16_IN_4BYTE_SUBSLOT to "16-bit · padded to 32",
        )
        for (format in PayloadFormat.entries) {
            val want = expected[format] ?: error("PayloadFormat.${format.name} has no expected PACK label: add it here and to packOutputLabel")
            val got = packOutputLabel(format, 16)
            assertEquals("PACK label of ${format.name}", want, got)
            assertTrue("no raw token in the label of ${format.name}: $got", !got.contains("_") && !got.contains(format.name))
        }
        assertEquals(expected.keys, PayloadFormat.entries.toSet())
    }
}
