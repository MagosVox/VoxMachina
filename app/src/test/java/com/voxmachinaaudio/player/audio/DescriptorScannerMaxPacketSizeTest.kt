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
 * Rite of the Shaped Bit, native fixup gate A2: [DescriptorScanner.normalizeMaxPacketSize] is the single
 * decode of a USB endpoint's raw wMaxPacketSize (bits 10:0 payload bytes, bits 12:11 additional
 * transactions per microframe). The native transport takes the decoded value as given; the native half of
 * this pin is `OpenGeometry.DecodedPacketSizeReachesTheTransportUnchanged` in usb_iso_integrity_tests.cpp.
 */
class DescriptorScannerMaxPacketSizeTest {

    /**
     * TA1 (what tested): [DescriptorScanner.normalizeMaxPacketSize] maps raw 0x0C00 to 2048, 0x1400 to 3072,
     *   0x0A00 to 1024 and 0x02C4 to 708 (payload bits times the transaction count).
     * TA2 (user-observable): the packet size a high-bandwidth DAC endpoint is opened with (the DSD512 and
     *   DSD1024 native geometries of 2048 and 3072 bytes per interval) is the size its descriptor declares,
     *   so the stream is neither refused nor sent in short packets.
     * TA3 (semantics): USB 2.0 specification, wMaxPacketSize endpoint-descriptor encoding (section 9.6.6);
     *   Rite of the Shaped Bit native fixup gate A2 (single decode site).
     */
    @Test
    fun `raw wMaxPacketSize decodes once to bytes per service interval`() {
        assertEquals(2048, DescriptorScanner.normalizeMaxPacketSize(0x0C00))
        assertEquals(3072, DescriptorScanner.normalizeMaxPacketSize(0x1400))
        assertEquals(1024, DescriptorScanner.normalizeMaxPacketSize(0x0A00))
        assertEquals(708, DescriptorScanner.normalizeMaxPacketSize(0x02C4))
    }

    /**
     * TA1 (what tested): decoding the already-decoded 2048 again yields 0 (payload bits of 0x0800 are
     *   zero), which is why a second decode anywhere downstream is a defect and not a no-op.
     * TA2 (user-observable): a 2048-byte endpoint never reaches the transport as a zero-byte packet buffer.
     * TA3 (semantics): USB 2.0 specification, wMaxPacketSize encoding; Rite of the Shaped Bit native fixup
     *   gate A2.
     */
    @Test
    fun `a decoded value is not itself a valid raw encoding`() {
        val once = DescriptorScanner.normalizeMaxPacketSize(0x0C00)
        assertEquals(2048, once)
        assertEquals(0, DescriptorScanner.normalizeMaxPacketSize(once))
    }
}
