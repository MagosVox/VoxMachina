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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [SynchAddressParser.parse] — stateful single-pass extraction of
 * bSynchAddress from raw UAC1 USB descriptor byte arrays.
 *
 * No Android types required. All test data is hand-crafted from the UAC1 spec
 * descriptor layouts defined in the campaign document.
 */
class SynchAddressParserTest {

    // ---- Descriptor builder helpers ----

    /** USB INTERFACE descriptor (type 0x04, length 9). */
    private fun interfaceDescriptor(
        interfaceNumber: Int,
        altSetting: Int,
        ifaceClass: Int = 0x01,       // USB_CLASS_AUDIO
        ifaceSubclass: Int = 0x02,    // AUDIO_STREAMING by default
    ): ByteArray = byteArrayOf(
        0x09,                         // bLength
        0x04,                         // bDescriptorType = INTERFACE
        interfaceNumber.toByte(),
        altSetting.toByte(),
        0x01,                         // bNumEndpoints (not used by parser)
        ifaceClass.toByte(),
        ifaceSubclass.toByte(),
        0x00,                         // bInterfaceProtocol
        0x00,                         // iInterface
    )

    /** CS_INTERFACE AC HEADER (type 0x24, subtype 0x01). Contains audioSpecVersion LE. */
    private fun csAcHeader(specVersionLo: Int, specVersionHi: Int): ByteArray = byteArrayOf(
        0x09,                         // bLength
        0x24,                         // bDescriptorType = CS_INTERFACE
        0x01,                         // bDescriptorSubtype = CS_AC_HEADER
        specVersionLo.toByte(),
        specVersionHi.toByte(),
        0x00, 0x00, 0x00, 0x00,       // rest of header (wTotalLength, bInCollection, …)
    )

    /**
     * Standard ENDPOINT descriptor (type 0x05, length 9) — UAC1 layout.
     *
     * bmAttributes encoding:
     *   bits 1:0 = transfer type (0x01 = isochronous)
     *   bits 3:2 = sync type     (0x01 = async, 0x02 = adaptive, 0x03 = synchronous)
     *   bits 5:4 = usage type    (0x00 = data, 0x01 = feedback, 0x02 = implicit)
     */
    private fun endpointDescriptor(
        address: Int,
        bmAttributes: Int,
        bSynchAddress: Int = 0x00,
    ): ByteArray = byteArrayOf(
        0x09,                         // bLength
        0x05,                         // bDescriptorType = ENDPOINT
        address.toByte(),
        bmAttributes.toByte(),
        0x04, 0x00,                   // wMaxPacketSize = 4 (small, irrelevant here)
        0x01,                         // bInterval
        0x00,                         // bRefresh
        bSynchAddress.toByte(),       // bSynchAddress
    )

    /** Concatenate a sequence of descriptor byte arrays into one buffer. */
    private fun descriptors(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (part in parts) {
            part.copyInto(out, pos)
            pos += part.size
        }
        return out
    }

    // bmAttributes values for common endpoint configurations
    // iso (bits 1:0 = 0x01) | async (bits 3:2 = 0x01<<2 = 0x04) = 0x05
    private val BM_ISO_ASYNC_OUT = 0x05

    // iso | adaptive (bits 3:2 = 0x02<<2 = 0x08) = 0x09
    private val BM_ISO_ADAPTIVE_OUT = 0x09

    // iso | synchronous (bits 3:2 = 0x03<<2 = 0x0C) = 0x0D
    private val BM_ISO_SYNC_OUT = 0x0D

    // UAC1 AC interface subclass = 0x01
    private val AC_SUBCLASS = 0x01

    // =====================================================================
    // Core happy-path tests
    // =====================================================================

    @Test
    fun `UAC1 async OUT with bSynchAddress - entry recorded`() {
        val raw = descriptors(
            // AC interface → CS_AC_HEADER (specVersion = 0x0100)
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
            // AS interface iface=1, alt=1
            interfaceDescriptor(1, 1),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_ASYNC_OUT, bSynchAddress = 0x83),
        )
        val result = SynchAddressParser.parse(raw)
        assertEquals(1, result.entries.size)
        assertEquals(0x83, result.entries[Pair(1, 1)])
    }

    @Test
    fun `UAC1 async OUT with bSynchAddress zero - not recorded`() {
        val raw = descriptors(
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
            interfaceDescriptor(1, 1),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_ASYNC_OUT, bSynchAddress = 0x00),
        )
        val result = SynchAddressParser.parse(raw)
        assertTrue(result.entries.isEmpty())
    }

    // =====================================================================
    // Direction guard: IN endpoints are skipped
    // =====================================================================

    @Test
    fun `UAC1 async IN endpoint - not recorded (IN endpoints are feedback, not data)`() {
        val raw = descriptors(
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
            interfaceDescriptor(1, 1),
            // address 0x83 = IN (bit 7 set)
            endpointDescriptor(address = 0x83, bmAttributes = BM_ISO_ASYNC_OUT, bSynchAddress = 0x84),
        )
        val result = SynchAddressParser.parse(raw)
        assertTrue(result.entries.isEmpty())
    }

    // =====================================================================
    // Sync type guards: adaptive and synchronous are skipped
    // =====================================================================

    @Test
    fun `UAC1 adaptive OUT with non-zero bSynchAddress - parser skips non-async`() {
        val raw = descriptors(
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
            interfaceDescriptor(1, 1),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_ADAPTIVE_OUT, bSynchAddress = 0x83),
        )
        val result = SynchAddressParser.parse(raw)
        assertTrue(result.entries.isEmpty())
    }

    @Test
    fun `UAC1 synchronous OUT with non-zero bSynchAddress - parser skips non-async`() {
        val raw = descriptors(
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
            interfaceDescriptor(1, 1),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_SYNC_OUT, bSynchAddress = 0x83),
        )
        val result = SynchAddressParser.parse(raw)
        assertTrue(result.entries.isEmpty())
    }

    // =====================================================================
    // UAC version guard
    // =====================================================================

    @Test
    fun `UAC2 - AC header version 0x0200 - synchAddressMap empty`() {
        val raw = descriptors(
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x02),    // audioSpecVersion = 0x0200
            interfaceDescriptor(1, 1),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_ASYNC_OUT, bSynchAddress = 0x83),
        )
        val result = SynchAddressParser.parse(raw)
        assertTrue(result.entries.isEmpty())
    }

    // =====================================================================
    // Ordering guarantee: AS endpoint before AC header is skipped
    // =====================================================================

    @Test
    fun `AS endpoint before AC header - skipped because acParsed is false at that stream position`() {
        // Type 0x05 appears before CS_AC_HEADER → acParsed=false → extraction skipped
        val raw = descriptors(
            // AS interface and endpoint BEFORE the AC header
            interfaceDescriptor(1, 1),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_ASYNC_OUT, bSynchAddress = 0x83),
            // AC interface + CS_AC_HEADER appears after
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
        )
        val result = SynchAddressParser.parse(raw)
        // No crash; empty because acParsed was false when the endpoint was encountered
        assertTrue(result.entries.isEmpty())
    }

    // =====================================================================
    // Malformed / edge cases
    // =====================================================================

    @Test
    fun `malformed endpoint descriptor length less than 9 - skipped no crash`() {
        // Craft a type-0x05 descriptor with bLength=7 (< 9 required)
        val shortEp = byteArrayOf(
            0x07,   // bLength = 7 (too short)
            0x05,   // bDescriptorType = ENDPOINT
            0x01,   // bEndpointAddress
            0x05,   // bmAttributes (async OUT)
            0x04, 0x00,  // wMaxPacketSize
            0x01,   // bInterval
            // bRefresh and bSynchAddress missing → length < 9
        )
        val raw = descriptors(
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
            interfaceDescriptor(1, 1),
            shortEp,
        )
        val result = SynchAddressParser.parse(raw)
        // Short descriptor is skipped; no crash; map is empty
        assertTrue(result.entries.isEmpty())
    }

    @Test
    fun `empty byte array - returns empty map no crash`() {
        val result = SynchAddressParser.parse(ByteArray(0))
        assertTrue(result.entries.isEmpty())
    }

    @Test
    fun `multiple alts - each async OUT gets its own entry`() {
        val raw = descriptors(
            interfaceDescriptor(0, 0, ifaceSubclass = AC_SUBCLASS),
            csAcHeader(0x00, 0x01),
            // AS iface=1, alt=1
            interfaceDescriptor(1, 1),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_ASYNC_OUT, bSynchAddress = 0x83),
            // AS iface=1, alt=2
            interfaceDescriptor(1, 2),
            endpointDescriptor(address = 0x01, bmAttributes = BM_ISO_ASYNC_OUT, bSynchAddress = 0x84),
        )
        val result = SynchAddressParser.parse(raw)
        assertEquals(2, result.entries.size)
        assertEquals(0x83, result.entries[Pair(1, 1)])
        assertEquals(0x84, result.entries[Pair(1, 2)])
    }

    // =====================================================================
    // resolveGeometry tests
    // =====================================================================

    @Test
    fun `resolveGeometry - address present - returns geometry`() {
        val geomMap = mapOf(
            0x83 to EndpointGeometry(maxPacketSize = 16, interval = 4),
        )
        val geom = SynchAddressParser.resolveGeometry(0x83, geomMap)
        assertEquals(EndpointGeometry(16, 4), geom)
    }

    @Test
    fun `resolveGeometry - address absent - returns null`() {
        val geomMap = mapOf(
            0x83 to EndpointGeometry(maxPacketSize = 16, interval = 4),
        )
        val geom = SynchAddressParser.resolveGeometry(0x81, geomMap)
        assertNull(geom)
    }

    @Test
    fun `resolveGeometry - empty map - returns null`() {
        val geom = SynchAddressParser.resolveGeometry(0x83, emptyMap())
        assertNull(geom)
    }
}
