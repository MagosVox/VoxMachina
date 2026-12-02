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
 * Assembly boundary proof for [DescriptorScanner.applyBSynchAddressOverride].
 *
 * Tests the override logic that writes [DescriptorScanner.EndpointInfo.feedbackEndpointAddress]
 * and increments [ScannerResult.synchOverrideApplied] / [ScannerResult.synchOverrideRejected].
 *
 * Calls the extracted internal function directly — no Android types required.
 */
class SynchAddressOverrideTest {

    // ---- Fixture helpers ----

    private fun altKey(iface: Int = 1, alt: Int = 1) =
        DescriptorScanner.AltKey(iface, alt)

    private fun asyncOutEndpointInfo(
        feedbackAddress: Int = 0,
        feedbackMps: Int = 0,
        feedbackInterval: Int = 1,
        inIsoGeometry: Map<Int, EndpointGeometry> = emptyMap(),
    ) = DescriptorScanner.EndpointInfo().also { ep ->
        ep.dataEndpointAddress      = 0x01
        ep.dataEndpointMaxPacketSize = 192
        ep.dataEndpointSyncType     = SyncType.ASYNCHRONOUS
        ep.dataEndpointInterval     = 1
        ep.feedbackEndpointAddress  = feedbackAddress
        ep.feedbackEndpointMaxPacketSize = feedbackMps
        ep.feedbackEndpointInterval = feedbackInterval
        ep.inIsoGeometry.putAll(inIsoGeometry)
    }

    private fun emptyScannerResult() =
        ScannerResult(profiles = emptyList(), logLines = emptyList())

    // =====================================================================
    // Case: valid synch address, matching inIsoGeometry entry
    // =====================================================================

    @Test
    fun `valid synch address and geometry present - address and geometry overridden`() {
        val key      = altKey()
        val epInfo   = asyncOutEndpointInfo(
            feedbackAddress  = 0x00,
            inIsoGeometry    = mapOf(0x83 to EndpointGeometry(maxPacketSize = 16, interval = 4)),
        )
        val synchMap = mapOf(key to DescriptorScanner.SynchAddressEntry(feedbackAddress = 0x83))
        val result   = emptyScannerResult()

        DescriptorScanner.applyBSynchAddressOverride(key, epInfo, synchMap, result)

        assertEquals(0x83, epInfo.feedbackEndpointAddress)
        assertEquals(16,   epInfo.feedbackEndpointMaxPacketSize)
        assertEquals(4,    epInfo.feedbackEndpointInterval)
        assertEquals(1,    result.synchOverrideApplied)
        assertEquals(0,    result.synchOverrideRejected)
    }

    // =====================================================================
    // Case: valid synch address, but target endpoint not in inIsoGeometry
    // =====================================================================

    @Test
    fun `valid synch address but endpoint not in inIsoGeometry - override skipped rejected incremented`() {
        val key      = altKey()
        val epInfo   = asyncOutEndpointInfo(
            feedbackAddress  = 0x00,
            inIsoGeometry    = emptyMap(),  // 0x83 not present
        )
        val synchMap = mapOf(key to DescriptorScanner.SynchAddressEntry(feedbackAddress = 0x83))
        val result   = emptyScannerResult()

        DescriptorScanner.applyBSynchAddressOverride(key, epInfo, synchMap, result)

        // Fields unchanged — attribute binding remains
        assertEquals(0x00, epInfo.feedbackEndpointAddress)
        assertEquals(0,    result.synchOverrideApplied)
        assertEquals(1,    result.synchOverrideRejected)
    }

    // =====================================================================
    // Case: no synchAddressMap entry for key
    // =====================================================================

    @Test
    fun `no synchAddressMap entry for key - no change no counter increment`() {
        val key      = altKey()
        val epInfo   = asyncOutEndpointInfo(feedbackAddress = 0x82)
        val synchMap = emptyMap<DescriptorScanner.AltKey, DescriptorScanner.SynchAddressEntry>()
        val result   = emptyScannerResult()

        DescriptorScanner.applyBSynchAddressOverride(key, epInfo, synchMap, result)

        assertEquals(0x82, epInfo.feedbackEndpointAddress)
        assertEquals(0,    result.synchOverrideApplied)
        assertEquals(0,    result.synchOverrideRejected)
    }

    // =====================================================================
    // Case: non-async dataEndpointSyncType (defence-in-depth guard)
    // =====================================================================

    @Test
    fun `non-async dataEndpointSyncType - defence guard fires no override`() {
        val key      = altKey()
        val epInfo   = asyncOutEndpointInfo(
            feedbackAddress  = 0x00,
            inIsoGeometry    = mapOf(0x83 to EndpointGeometry(maxPacketSize = 16, interval = 4)),
        ).also { it.dataEndpointSyncType = SyncType.ADAPTIVE }
        val synchMap = mapOf(key to DescriptorScanner.SynchAddressEntry(feedbackAddress = 0x83))
        val result   = emptyScannerResult()

        DescriptorScanner.applyBSynchAddressOverride(key, epInfo, synchMap, result)

        assertEquals(0x00, epInfo.feedbackEndpointAddress)
        assertEquals(0,    result.synchOverrideApplied)
        assertEquals(0,    result.synchOverrideRejected)
    }

    // =====================================================================
    // Counter accumulation: multiple calls increment correctly
    // =====================================================================

    @Test
    fun `synchOverrideApplied counter increments once per applied override`() {
        val key1 = altKey(1, 1)
        val key2 = altKey(1, 2)
        val geomMap = mapOf(0x83 to EndpointGeometry(maxPacketSize = 16, interval = 4))
        val ep1  = asyncOutEndpointInfo(inIsoGeometry = geomMap)
        val ep2  = asyncOutEndpointInfo(inIsoGeometry = geomMap)
        val synchMap = mapOf(
            key1 to DescriptorScanner.SynchAddressEntry(0x83),
            key2 to DescriptorScanner.SynchAddressEntry(0x83),
        )
        val result = emptyScannerResult()

        DescriptorScanner.applyBSynchAddressOverride(key1, ep1, synchMap, result)
        DescriptorScanner.applyBSynchAddressOverride(key2, ep2, synchMap, result)

        assertEquals(2, result.synchOverrideApplied)
        assertEquals(0, result.synchOverrideRejected)
    }

    @Test
    fun `synchOverrideRejected counter increments once per rejected override`() {
        val key1 = altKey(1, 1)
        val key2 = altKey(1, 2)
        val ep1  = asyncOutEndpointInfo(inIsoGeometry = emptyMap())
        val ep2  = asyncOutEndpointInfo(inIsoGeometry = emptyMap())
        val synchMap = mapOf(
            key1 to DescriptorScanner.SynchAddressEntry(0x83),
            key2 to DescriptorScanner.SynchAddressEntry(0x84),
        )
        val result = emptyScannerResult()

        DescriptorScanner.applyBSynchAddressOverride(key1, ep1, synchMap, result)
        DescriptorScanner.applyBSynchAddressOverride(key2, ep2, synchMap, result)

        assertEquals(0, result.synchOverrideApplied)
        assertEquals(2, result.synchOverrideRejected)
    }
}
