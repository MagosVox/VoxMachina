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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that [DsdMimeTypes] constant sets are non-overlapping, complete, and
 * correctly partitioned.
 *
 * Campaign III: Rite of the Pure Bitstream — WL-19.
 */
class DsdMimeTypesTest {

    @Test
    fun `DSF MIME set is non-empty`() {
        assertTrue(DsdMimeTypes.DSD_DSF_MIMES.isNotEmpty())
    }

    @Test
    fun `DFF MIME set is non-empty`() {
        assertTrue(DsdMimeTypes.DSD_DFF_MIMES.isNotEmpty())
    }

    @Test
    fun `GENERIC MIME set is non-empty`() {
        assertTrue(DsdMimeTypes.DSD_GENERIC_MIMES.isNotEmpty())
    }

    @Test
    fun `DSF and DFF sets are disjoint`() {
        val intersection = DsdMimeTypes.DSD_DSF_MIMES intersect DsdMimeTypes.DSD_DFF_MIMES
        assertTrue(
            "DSF and DFF MIME sets must be disjoint, but found overlap: $intersection",
            intersection.isEmpty(),
        )
    }

    @Test
    fun `DSF and GENERIC sets are disjoint`() {
        val intersection = DsdMimeTypes.DSD_DSF_MIMES intersect DsdMimeTypes.DSD_GENERIC_MIMES
        assertTrue(
            "DSF and GENERIC MIME sets must be disjoint, but found overlap: $intersection",
            intersection.isEmpty(),
        )
    }

    @Test
    fun `DFF and GENERIC sets are disjoint`() {
        val intersection = DsdMimeTypes.DSD_DFF_MIMES intersect DsdMimeTypes.DSD_GENERIC_MIMES
        assertTrue(
            "DFF and GENERIC MIME sets must be disjoint, but found overlap: $intersection",
            intersection.isEmpty(),
        )
    }

    @Test
    fun `ALL_DSD_MIMES is the union of the three sub-sets`() {
        val expected = DsdMimeTypes.DSD_DSF_MIMES + DsdMimeTypes.DSD_DFF_MIMES + DsdMimeTypes.DSD_GENERIC_MIMES
        assertEquals(expected, DsdMimeTypes.ALL_DSD_MIMES)
    }

    @Test
    fun `canonical DSF MIMEs are present`() {
        assertTrue("audio/dsf missing", "audio/dsf" in DsdMimeTypes.DSD_DSF_MIMES)
        assertTrue("audio/x-dsf missing", "audio/x-dsf" in DsdMimeTypes.DSD_DSF_MIMES)
        assertTrue("application/dsf missing", "application/dsf" in DsdMimeTypes.DSD_DSF_MIMES)
    }

    @Test
    fun `canonical DFF MIMEs are present`() {
        assertTrue("audio/dff missing", "audio/dff" in DsdMimeTypes.DSD_DFF_MIMES)
        assertTrue("audio/x-dff missing", "audio/x-dff" in DsdMimeTypes.DSD_DFF_MIMES)
        assertTrue("application/dff missing", "application/dff" in DsdMimeTypes.DSD_DFF_MIMES)
    }

    @Test
    fun `foobar2000 audio x-dsd is in GENERIC set`() {
        // Noosphericus P2: foobar2000 server emits audio/x-dsd.
        assertTrue("audio/x-dsd missing from GENERIC set", "audio/x-dsd" in DsdMimeTypes.DSD_GENERIC_MIMES)
    }

    @Test
    fun `audio dsd is in GENERIC set`() {
        assertTrue("audio/dsd missing from GENERIC set", "audio/dsd" in DsdMimeTypes.DSD_GENERIC_MIMES)
    }

    @Test
    fun `ALL_DSD_MIMES contains all individual members`() {
        for (mime in DsdMimeTypes.DSD_DSF_MIMES) {
            assertTrue("$mime not in ALL_DSD_MIMES", mime in DsdMimeTypes.ALL_DSD_MIMES)
        }
        for (mime in DsdMimeTypes.DSD_DFF_MIMES) {
            assertTrue("$mime not in ALL_DSD_MIMES", mime in DsdMimeTypes.ALL_DSD_MIMES)
        }
        for (mime in DsdMimeTypes.DSD_GENERIC_MIMES) {
            assertTrue("$mime not in ALL_DSD_MIMES", mime in DsdMimeTypes.ALL_DSD_MIMES)
        }
    }

    @Test
    fun `non-DSD MIMEs are not in any set`() {
        val nonDsdMimes = listOf("audio/flac", "audio/mpeg", "audio/aac", "application/octet-stream", "")
        for (mime in nonDsdMimes) {
            assertFalse("$mime should not be in DSD_DSF_MIMES", mime in DsdMimeTypes.DSD_DSF_MIMES)
            assertFalse("$mime should not be in DSD_DFF_MIMES", mime in DsdMimeTypes.DSD_DFF_MIMES)
            assertFalse("$mime should not be in DSD_GENERIC_MIMES", mime in DsdMimeTypes.DSD_GENERIC_MIMES)
            assertFalse("$mime should not be in ALL_DSD_MIMES", mime in DsdMimeTypes.ALL_DSD_MIMES)
        }
    }
}
