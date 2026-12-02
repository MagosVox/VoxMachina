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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JVM tests for [ProbeRatePicker].
 *
 * No Android dependencies, no mocks.
 * See Rite of the Open Range G1 (§10).
 */
class ProbeRatePickerTest {

    @Test
    fun `prefers 48000 when present alongside 96000`() {
        assertEquals(48000, ProbeRatePicker.pick(setOf(48000, 96000), null))
    }

    @Test
    fun `prefers 44100 when 48000 absent`() {
        assertEquals(44100, ProbeRatePicker.pick(setOf(44100, 88200), null))
    }

    @Test
    fun `prefers 96000 when 48000 and 44100 absent`() {
        assertEquals(96000, ProbeRatePicker.pick(setOf(96000, 192000), null))
    }

    @Test
    fun `returns sole sub-32000 rate when no preferred rate present`() {
        assertEquals(22050, ProbeRatePicker.pick(setOf(22050), null))
    }

    @Test
    fun `empty rates with continuous range returns range floor`() {
        assertEquals(8000, ProbeRatePicker.pick(emptySet(), 8000..32000))
    }

    @Test
    fun `empty rates with null continuous range returns 48000 fallback`() {
        assertEquals(48000, ProbeRatePicker.pick(emptySet(), null))
    }

    @Test
    fun `populated rates unaffected by present continuousRange`() {
        assertEquals(48000, ProbeRatePicker.pick(setOf(48000), 20000..96000))
    }
}
