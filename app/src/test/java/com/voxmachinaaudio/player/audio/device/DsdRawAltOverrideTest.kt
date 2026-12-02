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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guard tests for the inert [DsdRawAltOverride] seed table (Gate 1,
 * `campaign_rite_of_the_unmarked_voice`).
 *
 * These do not test behaviour (there is no consumer yet) — they pin the
 * safety invariants that make the groundwork harmless: the table ships dead,
 * the 2b mode-switch cohort can never slip in, and only the packer's emittable
 * format is present.
 */
class DsdRawAltOverrideTest {

    /**
     * ITF-USB / "2b" cohort — kernel `QUIRK_FLAG_ITF_USB_DSD_DAC`. These reuse
     * one shared alt for PCM and DSD and require a vendor mode-switch control
     * transfer; a bare RAW_DATA override would stream DSD into a PCM-mode
     * endpoint → noise. They must NEVER appear in the seed table.
     * (campaign_rite_of_the_unmarked_voice §Appendix — inquisitor-verified.)
     */
    private val itfUsbDenyList: List<Pair<Int, Int>> = listOf(
        0x0644 to 0x8043, 0x0644 to 0x8044, 0x0644 to 0x804a,
        0x0644 to 0x806b, 0x0644 to 0x806c, 0x0644 to 0x807d,
        0x154e to 0x1002, 0x154e to 0x1003,
        0x154e to 0x3005, 0x154e to 0x3006,
        0x1852 to 0x5062, 0x1852 to 0x5065, 0x3255 to 0x0000,
    )

    @Test
    fun `every seeded entry ships inert (trusted=false)`() {
        // GROUNDWORK invariant: the table ships dead. No entry may fire until a
        // real device earns trust via field validation (Gate 4).
        DsdRawAltOverride.all().forEach {
            assertFalse("Entry '${it.model}' must ship trusted=false", it.trusted)
        }
    }

    @Test
    fun `no ITF-USB (2b) device is present in the 2a table`() {
        itfUsbDenyList.forEach { (vid, pid) ->
            assertNull(
                "ITF-USB device ${"0x%04x".format(vid)}:${"0x%04x".format(pid)} must be " +
                    "absent — it needs a mode-switch; a bare override would noise it",
                DsdRawAltOverride.overrideFor(vid, pid),
            )
        }
    }

    @Test
    fun `every seeded entry is U32_BE (the only format the packer emits)`() {
        DsdRawAltOverride.all().forEach {
            assertEquals(
                "Entry '${it.model}' must be U32_BE",
                DsdRawAltOverride.Format.U32_BE,
                it.format,
            )
        }
    }

    @Test
    fun `lookup round-trips a known device and returns null for an unknown one`() {
        val hegel = DsdRawAltOverride.overrideFor(0x0d8c, 0x0316)
        assertEquals("Hegel HD12 DSD", hegel?.model)
        assertEquals(3, hegel?.altSetting)
        assertEquals(DsdRawAltOverride.Format.U32_BE, hegel?.format)
        assertNull(DsdRawAltOverride.overrideFor(0x1234, 0x5678))
    }

    @Test
    fun `Amanero 071a is firmware-gated to BE revisions only`() {
        val amanero = DsdRawAltOverride.overrideFor(0x16d0, 0x071a)
        assertEquals(setOf(0x19b, 0x203), amanero?.bcdDeviceAllow)
        // 0x199 (the U32_LE firmware rev) is deliberately excluded — packer emits BE only.
        assertFalse(amanero?.bcdDeviceAllow?.contains(0x199) ?: true)
    }

    @Test
    fun `the two altsetting families are intact (XMOS-first alt 2, general alt 3)`() {
        // Spot-check one representative of each family so a future re-transcription
        // that flips an altsetting is caught.
        assertEquals(2, DsdRawAltOverride.overrideFor(0x20b1, 0x3089)?.altSetting) // Mola-Mola, alt 2
        assertEquals(3, DsdRawAltOverride.overrideFor(0x1db5, 0x0003)?.altSetting) // Bryston BDA3, alt 3
    }

    @Test
    fun `seed cohort size is the expected 29 entries`() {
        // A tripwire on accidental add/drop during future edits.
        assertEquals(29, DsdRawAltOverride.all().size)
    }
}
