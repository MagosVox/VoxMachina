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

package com.voxmachinaaudio.player.audio.device

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Encode/decode round-trip + parse-failure fallback tests for the
 * [DsdTransportOverride] sealed type.
 *
 * Rite of Restraint, Phase E.
 */
class DsdTransportOverrideTest {

    @Test
    fun `Auto preferDoP false round-trip`() {
        val original = DsdTransportOverride.Auto(preferDoP = false)
        val encoded = DsdTransportOverride.encode(original)
        assertEquals("AUTO:false", encoded)
        assertEquals(original, DsdTransportOverride.decode(encoded))
    }

    @Test
    fun `Auto preferDoP true round-trip`() {
        val original = DsdTransportOverride.Auto(preferDoP = true)
        val encoded = DsdTransportOverride.encode(original)
        assertEquals("AUTO:true", encoded)
        assertEquals(original, DsdTransportOverride.decode(encoded))
    }

    @Test
    fun `ForceDoP round-trip`() {
        val encoded = DsdTransportOverride.encode(DsdTransportOverride.ForceDoP)
        assertEquals("FORCE_DOP", encoded)
        assertEquals(DsdTransportOverride.ForceDoP, DsdTransportOverride.decode(encoded))
    }

    @Test
    fun `ForceDoPCeiling round-trip for each DSD rate`() {
        for (rate in DsdRate.entries) {
            val original = DsdTransportOverride.ForceDoPCeiling(rate)
            val encoded = DsdTransportOverride.encode(original)
            assertEquals("FORCE_DOP_CEILING:${rate.name}", encoded)
            assertEquals(original, DsdTransportOverride.decode(encoded))
        }
    }

    @Test
    fun `ForcePcm round-trip`() {
        val original = DsdTransportOverride.ForcePcm(192_000)
        val encoded = DsdTransportOverride.encode(original)
        assertEquals("FORCE_PCM:192000", encoded)
        assertEquals(original, DsdTransportOverride.decode(encoded))
    }

    @Test
    fun `decode null returns DEFAULT`() {
        assertEquals(DsdTransportOverride.DEFAULT, DsdTransportOverride.decode(null))
    }

    @Test
    fun `decode empty string returns DEFAULT`() {
        assertEquals(DsdTransportOverride.DEFAULT, DsdTransportOverride.decode(""))
    }

    @Test
    fun `decode garbage returns DEFAULT`() {
        assertEquals(DsdTransportOverride.DEFAULT, DsdTransportOverride.decode("not a real value"))
    }

    @Test
    fun `decode FORCE_DOP_CEILING with unknown rate returns DEFAULT`() {
        assertEquals(
            DsdTransportOverride.DEFAULT,
            DsdTransportOverride.decode("FORCE_DOP_CEILING:DSD9999"),
        )
    }

    @Test
    fun `decode FORCE_PCM with non-numeric rate returns DEFAULT`() {
        assertEquals(
            DsdTransportOverride.DEFAULT,
            DsdTransportOverride.decode("FORCE_PCM:notanumber"),
        )
    }

    @Test
    fun `decode AUTO without value defaults to preferDoP false`() {
        assertEquals(
            DsdTransportOverride.Auto(preferDoP = false),
            DsdTransportOverride.decode("AUTO"),
        )
    }

    @Test
    fun `DEFAULT is Auto preferDoP false`() {
        assertEquals(DsdTransportOverride.Auto(preferDoP = false), DsdTransportOverride.DEFAULT)
    }
}
