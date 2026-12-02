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

import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Multi-FU enumeration test for [DescriptorScanner.enumerateFuWitnesses].
 *
 * Verifies that a synthetic AC interface carrying two Feature Unit descriptors
 * yields exactly two [com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness]
 * entries — proving the witness is not single-FU like the HVC classifier
 * (§Pre-Merge Path-Level Proof Obligations, item 2).
 *
 * Builds raw descriptor byte arrays directly per USB Audio Class spec, with no
 * Android types and no mock framework.
 *
 * Rite of the Disclosed Faculty — G1. Law XIV + Law XXV.
 */
class DescriptorScannerFuEnumerationTest {

    // =========================================================================
    // Raw descriptor builder helpers
    // =========================================================================

    /** Standard Interface descriptor (USB spec 9.6.5). */
    private fun interfaceDescriptor(
        interfaceNumber: Int,
        altSetting: Int,
        ifClass: Int,
        ifSubclass: Int,
    ): ByteArray = byteArrayOf(
        9,                          // bLength
        0x04,                       // bDescriptorType = INTERFACE
        interfaceNumber.toByte(),   // bInterfaceNumber
        altSetting.toByte(),        // bAlternateSetting
        0,                          // bNumEndpoints
        ifClass.toByte(),           // bInterfaceClass
        ifSubclass.toByte(),        // bInterfaceSubClass
        0,                          // bInterfaceProtocol
        0,                          // iInterface
    )

    /** Class-specific AC HEADER descriptor (UAC1 §4.3.2.1 / UAC2 §4.7.2.1). */
    private fun acHeaderDescriptor(specVersion: Int): ByteArray = byteArrayOf(
        9,                                            // bLength
        0x24,                                         // bDescriptorType = CS_INTERFACE
        0x01,                                         // bDescriptorSubtype = HEADER
        (specVersion and 0xFF).toByte(),              // bcdADC[0]
        ((specVersion shr 8) and 0xFF).toByte(),      // bcdADC[1]
        0, 0, 0,                                      // padding
        0,                                            // inCollection
    )

    /** UAC1 Feature Unit descriptor with one master run (bControlSize=1). */
    private fun uac1FuDescriptor(
        unitId: Int,
        sourceId: Int,
        masterControlByte: Int,
        iFeature: Int = 0x00,
    ): ByteArray {
        // bLength = 7 + (1 run * 1 byte) = 8; includes 1 iFeature byte.
        return byteArrayOf(
            8,                      // bLength = 8
            0x24,                   // bDescriptorType = CS_INTERFACE
            0x06,                   // bDescriptorSubtype = FEATURE_UNIT
            unitId.toByte(),        // bUnitID
            sourceId.toByte(),      // bSourceID
            1,                      // bControlSize = 1
            masterControlByte.toByte(),  // bmaControls[0]
            iFeature.toByte(),      // iFeature
        )
    }

    /** UAC2 Feature Unit descriptor with one master entry (4-byte bmaControls). */
    private fun uac2FuDescriptor(
        unitId: Int,
        sourceId: Int,
        masterWord: Int,
        iFeature: Int = 0x00,
    ): ByteArray {
        // bLength = 5 + 4*1 + 1 = 10
        return byteArrayOf(
            10,                     // bLength = 10
            0x24,                   // bDescriptorType = CS_INTERFACE
            0x06,                   // bDescriptorSubtype = FEATURE_UNIT
            unitId.toByte(),        // bUnitID
            sourceId.toByte(),      // bSourceID
            (masterWord and 0xFF).toByte(),          // bmaControls[0] byte 0
            ((masterWord shr 8) and 0xFF).toByte(),  // byte 1
            ((masterWord shr 16) and 0xFF).toByte(), // byte 2
            ((masterWord shr 24) and 0xFF).toByte(), // byte 3
            iFeature.toByte(),      // iFeature
        )
    }

    /** Concatenate byte arrays into a single raw descriptor block. */
    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val result = ByteArray(total)
        var pos = 0
        for (part in parts) {
            part.copyInto(result, pos)
            pos += part.size
        }
        return result
    }

    // USB class/subclass constants (mirror DescriptorScanner private constants)
    private val USB_CLASS_AUDIO = 0x01
    private val USB_SUBCLASS_AUDIO_CONTROL = 0x01

    // =========================================================================
    // Multi-FU enumeration: UAC1 two FUs → two witnesses
    // =========================================================================

    @Test
    fun `UAC1 two FU descriptors on first AC interface yield two witnesses`() {
        // Build: AC INTERFACE + AC HEADER + FU(id=1) + FU(id=2)
        val raw = concat(
            interfaceDescriptor(0, 0, USB_CLASS_AUDIO, USB_SUBCLASS_AUDIO_CONTROL),
            acHeaderDescriptor(specVersion = 0x0100),
            uac1FuDescriptor(unitId = 1, sourceId = 10, masterControlByte = 0x01), // MUTE
            uac1FuDescriptor(unitId = 2, sourceId = 11, masterControlByte = 0x02), // VOLUME
        )

        val witnesses = DescriptorScanner.enumerateFuWitnesses(raw, audioSpecVersion = 0x0100)

        assertEquals("Two FU descriptors must yield two witnesses", 2, witnesses.size)
        assertEquals(1, witnesses[0].unitId)
        assertEquals(10, witnesses[0].sourceId)
        assertEquals(2, witnesses[1].unitId)
        assertEquals(11, witnesses[1].sourceId)
        // FU(1): MUTE present
        assertEquals(ControlPresence.PRESENT,
            witnesses[0].channels[0].controls[FeatureUnitControl.MUTE])
        // FU(2): VOLUME present
        assertEquals(ControlPresence.PRESENT,
            witnesses[1].channels[0].controls[FeatureUnitControl.VOLUME])
    }

    // =========================================================================
    // Multi-FU enumeration: UAC2 two FUs → two witnesses
    // =========================================================================

    @Test
    fun `UAC2 two FU descriptors on first AC interface yield two witnesses`() {
        // FU(id=5): MUTE=host-programmable (bit-pair at bits[1:0])
        val fuWord1 = 0x03  // MUTE selector=1, bit pos=0, bit-pair=11
        // FU(id=6): VOLUME=read-only (selector=2, bit pos=2, bit-pair=01)
        val fuWord2 = (0x01 shl 2)  // VOLUME=01

        val raw = concat(
            interfaceDescriptor(0, 0, USB_CLASS_AUDIO, USB_SUBCLASS_AUDIO_CONTROL),
            acHeaderDescriptor(specVersion = 0x0200),
            uac2FuDescriptor(unitId = 5, sourceId = 20, masterWord = fuWord1),
            uac2FuDescriptor(unitId = 6, sourceId = 21, masterWord = fuWord2),
        )

        val witnesses = DescriptorScanner.enumerateFuWitnesses(raw, audioSpecVersion = 0x0200)

        assertEquals("Two UAC2 FU descriptors must yield two witnesses", 2, witnesses.size)
        assertEquals(5, witnesses[0].unitId)
        assertEquals(6, witnesses[1].unitId)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE,
            witnesses[0].channels[0].controls[FeatureUnitControl.MUTE])
        assertEquals(ControlPresence.READ_ONLY,
            witnesses[1].channels[0].controls[FeatureUnitControl.VOLUME])
    }

    // =========================================================================
    // First-AC-wins: FU on second AC interface NOT enumerated
    // =========================================================================

    @Test
    fun `FU on second AC interface is NOT enumerated (first-AC-wins limit)`() {
        // First AC interface has one FU; second AC interface has another FU.
        // Only the first AC FU should appear in witnesses.
        val raw = concat(
            interfaceDescriptor(0, 0, USB_CLASS_AUDIO, USB_SUBCLASS_AUDIO_CONTROL),
            acHeaderDescriptor(specVersion = 0x0100),
            uac1FuDescriptor(unitId = 1, sourceId = 10, masterControlByte = 0x01),
            // Second AC interface (interfaceNumber=1) — its FU must be ignored
            interfaceDescriptor(1, 0, USB_CLASS_AUDIO, USB_SUBCLASS_AUDIO_CONTROL),
            acHeaderDescriptor(specVersion = 0x0100),
            uac1FuDescriptor(unitId = 2, sourceId = 20, masterControlByte = 0x02),
        )

        val witnesses = DescriptorScanner.enumerateFuWitnesses(raw, audioSpecVersion = 0x0100)

        assertEquals("Only FUs on the first AC interface are enumerated", 1, witnesses.size)
        assertEquals(1, witnesses[0].unitId)
    }

    // =========================================================================
    // Empty raw → empty list
    // =========================================================================

    @Test
    fun `empty raw descriptor yields empty witness list`() {
        val witnesses = DescriptorScanner.enumerateFuWitnesses(ByteArray(0), 0x0100)
        assertTrue("Empty raw must yield empty list", witnesses.isEmpty())
    }

    // =========================================================================
    // No FU descriptors → empty list
    // =========================================================================

    @Test
    fun `AC interface with no FU descriptors yields empty witness list`() {
        val raw = concat(
            interfaceDescriptor(0, 0, USB_CLASS_AUDIO, USB_SUBCLASS_AUDIO_CONTROL),
            acHeaderDescriptor(specVersion = 0x0100),
        )
        val witnesses = DescriptorScanner.enumerateFuWitnesses(raw, audioSpecVersion = 0x0100)
        assertTrue("No FU descriptors must yield empty list", witnesses.isEmpty())
    }

    // =========================================================================
    // Spec-invalid duplicate unitId — both witnesses retained (ordered List)
    // =========================================================================

    @Test
    fun `Spec-invalid duplicate unitId — both FU descriptors yielded (List preserves order)`() {
        // Two FU descriptors with the same unitId. A Map would clobber one; a List preserves both.
        val raw = concat(
            interfaceDescriptor(0, 0, USB_CLASS_AUDIO, USB_SUBCLASS_AUDIO_CONTROL),
            acHeaderDescriptor(specVersion = 0x0100),
            uac1FuDescriptor(unitId = 99, sourceId = 1, masterControlByte = 0x01),
            uac1FuDescriptor(unitId = 99, sourceId = 2, masterControlByte = 0x02),
        )
        val witnesses = DescriptorScanner.enumerateFuWitnesses(raw, audioSpecVersion = 0x0100)
        assertEquals("Duplicate unitId must yield two witnesses (List, not Map)", 2, witnesses.size)
        assertEquals(1, witnesses[0].sourceId)
        assertEquals(2, witnesses[1].sourceId)
    }
}
