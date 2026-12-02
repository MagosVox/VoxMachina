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
import org.junit.Assert.assertNull
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Rite of the Reported Rate, G2 (the Named Sink): the device diagnostics the connection manager
 * builds carry the duplicate-alt census and the identity of the bound profile.
 *
 * Calls the REAL [UsbConnectionManager.buildDeviceDiagnostics] on an instance allocated without
 * its constructor (the constructor needs an Android context and a USB manager; the idiom of
 * `KeptVowUsbProfilesPresentTest`), with only the scanned-profile list injected. No device, scan
 * result or DSD profile is attached, which the builder reads as absent.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in
 * the TA3 lines are its section 6 invariants).
 */
class UsbConnectionManagerBoundIdentityTest {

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

    private fun profile(
        interfaceNumber: Int,
        alternateSetting: Int,
        endpointAddress: Int,
        d0: Boolean = false,
        terminalType: Int? = null,
    ) = DescriptorProfile(
        interfaceNumber = interfaceNumber,
        alternateSetting = alternateSetting,
        endpointAddress = endpointAddress,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 294,
        sampleRates = setOf(44_100),
        endpointSamplingFreqControl = d0,
        terminalType = terminalType,
    )

    /**
     * TA1: injects four scanned profiles (interface 1 alts 1 and 2, interface 2 alts 1 and 2 --
     *   two interfaces sharing alts 1 and 2, listed out of order) and calls the real builder with
     *   interface 2 alt 1 as the bound profile; asserts `duplicateAltNumbers` is [1, 2] ascending and
     *   that the interface, alt, endpoint address, sampling-frequency-control and terminal-type
     *   rows equal that profile's.
     * TA2: when a DAC offers two stream interfaces that use the same alt numbers, the exported
     *   report names the clash and states exactly which interface, alt and endpoint the Engine
     *   selected (and, once a track has started, opened), so a reader can tell that stream from
     *   its same-numbered twin.
     * TA3: INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`, dossier only)
     *   and the static tier of `diag.T1` (`Doctrine/diagnostic_surface_charter.md:29`): the
     *   identity rows are built from the profile handed to the builder at adoption.
     */
    @Test
    fun `two interfaces sharing alts are counted ascending and the bound rows equal the profile handed in`() {
        val bound = profile(2, 1, 0x02, d0 = true, terminalType = 0x0605)
        val mgr = managerWithProfiles(
            listOf(profile(2, 2, 0x02), profile(1, 1, 0x01), bound, profile(1, 2, 0x01)),
        )
        val diag = mgr.buildDeviceDiagnostics(bound, scanLog = emptyList())
        assertEquals(listOf(1, 2), diag.duplicateAltNumbers)
        assertEquals(2, diag.boundInterfaceNumber)
        assertEquals(1, diag.boundAlternateSetting)
        assertEquals(0x02, diag.boundEndpointAddress)
        assertEquals(true, diag.boundEndpointSamplingFreqControl)
        assertEquals(0x0605, diag.boundTerminalType)
    }

    /**
     * TA1: injects profiles whose alt numbers are each carried by one interface only (interface 1
     *   alts 1 and 2; interface 2 alt 3) and calls the builder; asserts the census is empty and the
     *   bound terminal type is null when the profile has none. Also calls the pure census with two
     *   alts of the SAME interface sharing a number twice listed and asserts it is not a clash.
     * TA2: a DAC whose streams are all distinctly numbered is reported as having no clash, and a
     *   stream with no declared output kind is reported as such, not given a guessed one.
     * TA3: INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`) and `diag.X1`
     *   (`Doctrine/diagnostic_surface_charter.md:158`, absence is carried, not invented).
     */
    @Test
    fun `unique alt numbers give an empty census and an absent terminal type stays null`() {
        val bound = profile(1, 1, 0x01)
        val mgr = managerWithProfiles(listOf(bound, profile(1, 2, 0x01), profile(2, 3, 0x02)))
        val diag = mgr.buildDeviceDiagnostics(bound, scanLog = emptyList())
        assertEquals(emptyList<Int>(), diag.duplicateAltNumbers)
        assertNull(diag.boundTerminalType)
        assertEquals(false, diag.boundEndpointSamplingFreqControl)
        assertEquals(
            "one interface listing an alt twice is not two interfaces sharing it",
            emptyList<Int>(),
            com.voxmachinaaudio.player.audio.diagnostics.duplicateAltNumbersOf(
                listOf(profile(1, 1, 0x01), profile(1, 1, 0x01)),
            ),
        )
    }
}
