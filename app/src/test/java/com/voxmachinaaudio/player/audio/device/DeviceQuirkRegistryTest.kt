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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceQuirkRegistryTest {

    @Test
    fun `unregistered device returns DEFAULT profile`() {
        val profile = DeviceQuirkRegistry.profileFor(0x3302, 0x43DB)
        assertEquals(DeviceQuirkRegistry.DEFAULT, profile)
        assertEquals(SetCurBehavior.OPTIONAL, profile.setCurBehavior)
        assertEquals(50L, profile.postSetCurDelayMs)
        assertTrue(profile.clockRangeQueryReliable)
        assertTrue(profile.stableSampleRatesHz.isNotEmpty())
    }

    @Test
    fun `unknown device returns DEFAULT`() {
        val profile = DeviceQuirkRegistry.profileFor(0xFFFF, 0xFFFF)
        assertEquals(SetCurBehavior.OPTIONAL, profile.setCurBehavior)
        assertEquals(50L, profile.postSetCurDelayMs)
        assertTrue(profile.clockRangeQueryReliable)
        assertEquals(setOf(44100, 48000, 96000, 192000), profile.stableSampleRatesHz)
    }

    @Test
    fun `DEFAULT is never null`() {
        val profile = DeviceQuirkRegistry.profileFor(0, 0)
        assertNotNull(profile)
        assertEquals(DeviceQuirkRegistry.DEFAULT, profile)
    }

    @Test
    fun `isKnown returns false for unregistered device`() {
        assertFalse(DeviceQuirkRegistry.isKnown(0x3302, 0x43DB))
    }

    @Test
    fun `isKnown returns false for unknown device`() {
        assertFalse(DeviceQuirkRegistry.isKnown(0xFFFF, 0xFFFF))
    }

    @Test
    fun `different productId same vendorId returns DEFAULT`() {
        val profile = DeviceQuirkRegistry.profileFor(0x3302, 0x0001)
        assertEquals(DeviceQuirkRegistry.DEFAULT, profile)
        assertFalse(DeviceQuirkRegistry.isKnown(0x3302, 0x0001))
    }

    @Test
    fun `stableSampleRatesHz never empty for DEFAULT`() {
        assertTrue(DeviceQuirkRegistry.DEFAULT.stableSampleRatesHz.isNotEmpty())
    }

    @Test
    fun `DEFAULT stableSampleRatesHz contains standard fallback rates`() {
        val profile = DeviceQuirkRegistry.profileFor(0x3302, 0x43DB)
        assertEquals(setOf(44100, 48000, 96000, 192000), profile.stableSampleRatesHz)
    }

    @Test
    fun `DEFAULT setCurBehavior is OPTIONAL — try then fallback`() {
        assertEquals(SetCurBehavior.OPTIONAL, DeviceQuirkRegistry.DEFAULT.setCurBehavior)
        assertEquals(50L, DeviceQuirkRegistry.DEFAULT.postSetCurDelayMs)
    }

    @Test
    fun `DEFAULT has no blacklisted alternate settings`() {
        assertTrue(DeviceQuirkRegistry.DEFAULT.blacklistedAlternateSettings.isEmpty())
    }

    @Test
    fun `DEFAULT rateSwitchPrior is UNKNOWN — devices use PROVISIONAL`() {
        assertEquals(RateSwitchPrior.UNKNOWN, DeviceQuirkRegistry.DEFAULT.rateSwitchPrior)
    }

    @Test
    fun `DEFAULT clockReadbackSupport is PROBE`() {
        assertEquals(ClockReadbackSupport.PROBE, DeviceQuirkRegistry.DEFAULT.clockReadbackSupport)
    }

    @Test
    fun `DEFAULT postOpenStabilizationMs is 0`() {
        assertEquals(0L, DeviceQuirkRegistry.DEFAULT.postOpenStabilizationMs)
    }
}
