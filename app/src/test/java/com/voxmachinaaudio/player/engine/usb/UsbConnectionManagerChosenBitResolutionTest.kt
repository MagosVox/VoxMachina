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

package com.voxmachinaaudio.player.engine.usb

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import org.junit.Assert.assertEquals
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * The device diagnostics the connection manager builds carry the declared bit resolution
 * of the profile handed to the builder, beside its alt number.
 *
 * Calls the REAL [UsbConnectionManager.buildDeviceDiagnostics] on an instance allocated without its constructor (the idiom of
 * UsbConnectionManagerBoundIdentityTest).
 *
 * TA1: profiles declaring 16, 24 and 32 bits each yield chosenBitResolution equal to their own bitResolution and chosenAltSetting
 *   equal to their own alternate setting, even when a sibling profile in the scanned list declares a different resolution.
 * TA2: the Mode row's alt number and its depth come from one profile, so they cannot describe different alts.
 * TA3: the declared depth is the opened profile's, never derived.
 */
class UsbConnectionManagerChosenBitResolutionTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun managerWithProfiles(profiles: List<DescriptorProfile>): UsbConnectionManager {
        val mgr = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
        val field = UsbConnectionManager::class.java.getDeclaredField("currentProfiles")
        field.isAccessible = true
        field.set(mgr, profiles)
        return mgr
    }

    private fun profile(alt: Int, bitResolution: Int, subslot: Int) = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = alt,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = subslot,
        bitResolution = bitResolution,
        maxPacketSize = 294,
        sampleRates = setOf(44_100),
    )

    @Test
    fun `the bound profile declared resolution and alt are carried together`() {
        val p16 = profile(1, 16, 2)
        val p24 = profile(2, 24, 3)
        val p32 = profile(3, 32, 4)
        val mgr = managerWithProfiles(listOf(p16, p24, p32))
        for ((bound, bits, alt) in listOf(Triple(p16, 16, 1), Triple(p24, 24, 2), Triple(p32, 32, 3))) {
            val diag = mgr.buildDeviceDiagnostics(bound, scanLog = emptyList())
            assertEquals(bits, diag.chosenBitResolution)
            assertEquals(alt, diag.chosenAltSetting)
        }
    }
}
