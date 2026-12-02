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

import com.voxmachinaaudio.player.audio.hvc.FeatureUnitParser
import com.voxmachinaaudio.player.audio.hvc.HvcCapability
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G1 unit tests for HVC capability parsing logic.
 *
 * Covers:
 * - UAC1 Feature Unit bitmask parse (bControlSize=1 and bControlSize=2)
 * - UAC2 Feature Unit bit-pair parse
 * - [HvcVolumeRange] clamp model edge cases:
 *     - wMIN==0x8000 with usable range above (accept + clamp)
 *     - wMIN==0x8000 with NO usable range above (reject)
 *     - wRES==0 (reject)
 *     - wMIN > wMAX (reject)
 *     - wMIN == wMAX (reject)
 *     - Normal valid range (accept)
 * - Output terminal type classification (isPlaybackOutputTerminal)
 * - HvcChannelModel → HvcCapability derivation
 *
 * No Android types. No mock framework. Pure byte-array construction per USB Audio spec.
 */
class HvcCapabilityParserTest {

    // =========================================================================
    // UAC1 Feature Unit builders
    // =========================================================================

    /**
     * Build a UAC1 Feature Unit CS_INTERFACE descriptor with spec-correct trailing `iFeature`.
     *
     * Layout (UAC1 §4.3.2.5):
     * [0] bLength = 7 + (ch+1)*n
     * [1] 0x24 (CS_INTERFACE)
     * [2] 0x06 (FEATURE_UNIT)
     * [3] bUnitID
     * [4] bSourceID
     * [5] bControlSize n
     * [6..6+(ch+1)*n-1]  bmaControls runs (n bytes per run, ch+1 runs)
     * [6+(ch+1)*n]       iFeature (string descriptor index)
     *
     * **The trailing `iFeature` byte is the precise distinction this builder honors that the
     * pre-§G4-fixup parser DID NOT honor** — without it, every test descriptor here would be
     * missing the byte that the parser used to mistakenly read as a phantom channel run.
     */
    private fun buildUac1Fu(
        unitId: Int,
        sourceId: Int,
        bControlSize: Int,
        channelByte0s: List<Int>,  // byte 0 of each run (channel 0 = master, 1..N = per-channel)
        vendorExtBytes: List<Int> = emptyList(),  // extra bytes per run after byte 0 (bControlSize > 1)
        iFeature: Int = 0x00,  // string descriptor index; SET TO 0x02 OR ANY ODD VALUE TO TRIGGER P0-A
    ): ByteArray {
        val runCount = channelByte0s.size
        val totalBmaBytes = bControlSize * runCount
        val length = 7 + totalBmaBytes  // 6 header + bma + 1 iFeature
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte())
        bytes.add(0x24.toByte())
        bytes.add(0x06.toByte())
        bytes.add(unitId.toByte())
        bytes.add(sourceId.toByte())
        bytes.add(bControlSize.toByte())

        for (runIdx in 0 until runCount) {
            bytes.add(channelByte0s[runIdx].toByte())
            // Additional bytes within the run (vendor-defined, must NOT be parsed for Volume)
            for (extIdx in 1 until bControlSize) {
                val extByte = if (vendorExtBytes.size > (runIdx * (bControlSize - 1) + (extIdx - 1))) {
                    vendorExtBytes[runIdx * (bControlSize - 1) + (extIdx - 1)]
                } else {
                    0xFF  // deliberately set to 0xFF to verify they are not parsed
                }
                bytes.add(extByte.toByte())
            }
        }
        // Trailing iFeature byte per UAC1 §4.3.2.5
        bytes.add(iFeature.toByte())
        return bytes.toByteArray()
    }

    // =========================================================================
    // UAC2 Feature Unit builders
    // =========================================================================

    /**
     * Build a UAC2 Feature Unit CS_INTERFACE descriptor per UAC2 §4.7.2.8 +
     * `linux/usb/audio-v2.h DECLARE_UAC2_FEATURE_UNIT_DESCRIPTOR`.
     *
     * Layout (spec-correct — no bNrChannels field; iFeature is the final byte):
     * ```
     * [0]              bLength = 5 + 4*(channelBitPairs.size) + 1
     * [1]              0x24 (CS_INTERFACE)
     * [2]              0x06 (FEATURE_UNIT)
     * [3]              bUnitID
     * [4]              bSourceID
     * [5..5+4*N-1]     bmaControls — 4 bytes per channel, N = channelBitPairs.size
     *                    bmaControls(0) at offset 5  (master)
     *                    bmaControls(1) at offset 9  (logical channel 1)
     *                    ...
     * [length-1]       iFeature  (string descriptor index)
     * ```
     *
     * **The trailing `iFeature` byte is the precise distinction this builder honors that the
     * pre-§G4-fixup parser DID NOT honor (mirror of the UAC1 P0-A pattern on the sibling
     * spec axis).** Setting `iFeature` to a value with bit 1 set is irrelevant to UAC2
     * decoding (UAC2 uses 4-byte bit-pair blocks, not 1-byte Volume-bit-1 blocks), but
     * `iFeature` MUST exist at `offset+length-1` for the descriptor to be spec-shaped, and
     * its presence affects the channel-count arithmetic the parser uses.
     *
     * [channelBitPairs] encodes the Volume bit-pair for each channel:
     *   0 = absent, 1 = read-only, 3 = host-programmable.
     * The bit-pair occupies bits[3:2] of byte 0 of each 4-byte block.
     */
    private fun buildUac2Fu(
        unitId: Int,
        sourceId: Int,
        channelBitPairs: List<Int>,  // index 0 = master, 1..N = per-channel
        iFeature: Int = 0x00,
    ): ByteArray {
        val bmaSize = 4 * channelBitPairs.size
        // 5 fixed header bytes + bmaControls + 1 iFeature byte
        val length = 5 + bmaSize + 1
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte())
        bytes.add(0x24.toByte())
        bytes.add(0x06.toByte())
        bytes.add(unitId.toByte())
        bytes.add(sourceId.toByte())
        // bmaControls begins immediately after bSourceID — no bNrChannels byte
        for (bitPair in channelBitPairs) {
            // Volume bit-pair at bits[3:2] of byte 0
            val byte0 = (bitPair shl 2) and 0x0C  // only bits 3:2
            bytes.add(byte0.toByte())
            bytes.add(0x00.toByte())
            bytes.add(0x00.toByte())
            bytes.add(0x00.toByte())
        }
        // Trailing iFeature byte per UAC2 §4.7.2.8
        bytes.add(iFeature.toByte())
        return bytes.toByteArray()
    }

    // =========================================================================
    // UAC1 Feature Unit parse tests
    // =========================================================================

    @Test
    fun `UAC1 bControlSize=1 master Volume bit set — masterPresent`() {
        // Master channel run: byte 0 = 0x02 (bit 1 set = Volume)
        // Channel 1 run: byte 0 = 0x00 (no Volume)
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x02, 0x00, 0x00),  // master=Volume, ch1=none, ch2=none
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull("model should not be null", model)
        assertTrue("master should be present", model!!.masterPresent)
        assertEquals("perChannelCount should be 0", 0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC1 bControlSize=1 per-channel Volume bit set — perChannelOnly`() {
        // Master: 0x00 (no Volume), ch1: 0x02, ch2: 0x02
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x00, 0x02, 0x02),
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertFalse("master should NOT be present", model!!.masterPresent)
        assertEquals("perChannelCount should be 2", 2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC1 bControlSize=1 both master and per-channel Volume — HVC_CAPABLE_BOTH`() {
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x02, 0x02, 0x02),  // master + 2 channels
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC1 bControlSize=1 no Volume bits — HVC_ABSENT`() {
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x01, 0x01),  // bit 0 = Mute only; bit 1 = Volume is clear
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertFalse(model!!.masterPresent)
        assertEquals(0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_ABSENT, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC1 bControlSize=2 Volume bit in byte 0 only — vendor bytes in byte 1 NOT parsed`() {
        // bControlSize=2: master run = [0x02, 0xFF], ch1 run = [0x00, 0xFF]
        // byte 1 of each run is 0xFF — all bits set — but must NOT be parsed for Volume.
        // Only byte 0 bit 1 determines Volume.
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 2,
            channelByte0s = listOf(0x02, 0x00),  // master=Volume, ch1=none
            vendorExtBytes = listOf(0xFF, 0xFF),  // byte 1 of each run — not parsed
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue("master Volume should be present (byte 0 bit 1)", model!!.masterPresent)
        assertEquals("ch1 should NOT contribute (byte 0 bit 1 is clear)", 0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC1 bControlSize=2 both channels Volume — perChannelCount correct`() {
        // bControlSize=2: master=[0x02,0xFF], ch1=[0x02,0xFF], ch2=[0x02,0xFF]
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 2,
            channelByte0s = listOf(0x02, 0x02, 0x02),
            vendorExtBytes = List(6) { 0xFF },
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC1 descriptor too short — returns null`() {
        val tooShort = byteArrayOf(5, 0x24.toByte(), 0x06, 1, 2)  // only 5 bytes, need >= 8
        val model = FeatureUnitParser.parseUac1(tooShort, 0, 5)
        assertNull("should return null for too-short descriptor", model)
    }

    // =========================================================================
    // §G4-fixup P0-A regression: UAC1 parser must NOT read iFeature as a channel run
    // =========================================================================

    @Test
    fun `P0-A regression — master-only with iFeature=0x02 must NOT synthesize phantom logical channel`() {
        // Master-only DAC, bControlSize=1, master Volume bit set.
        // iFeature = 0x02 (string descriptor index 2): bit 1 set — would be misread as
        // "phantom channel-1 Volume Control present" under the pre-fixup formula.
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x02),  // ONLY master run
            iFeature = 0x02,                // string index 2 — bit 1 set; canary for the bug
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull("model should not be null", model)
        assertTrue("master must be present", model!!.masterPresent)
        assertEquals("perChannelCount MUST be 0 — iFeature must not be parsed as a channel",
            0, model.perChannelCount)
        assertEquals("must classify as HVC_CAPABLE_MASTER, NOT _BOTH",
            HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `P0-A regression — master-only iFeature=0xFF (all bits set) still classifies as MASTER only`() {
        // Worst-case iFeature: every bit set. Pre-fixup parser would read it as
        // "Volume bit present" → phantom logical channel → HVC_CAPABLE_BOTH.
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x02),
            iFeature = 0xFF,
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `P0-A regression — iFeature=0x00 (no string) also classifies cleanly as MASTER`() {
        // The non-bug case under the old parser (iFeature=0 = even = bit 1 clear).
        // Verify it still passes after the fixup.
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x02),
            iFeature = 0x00,
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `P0-A regression — per-channel-only with iFeature bit 1 set must not inflate channel count`() {
        // 2 logical channels, no master, iFeature=0x02 — must still report exactly 2 channels.
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x00, 0x02, 0x02),  // master=none, ch1=Vol, ch2=Vol
            iFeature = 0x02,
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertFalse(model!!.masterPresent)
        assertEquals("perChannelCount must be 2, not 3 — iFeature is NOT a third channel",
            2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, model.toCapabilityPreRange())
    }

    @Test
    fun `P0-A regression — bControlSize=2 master-only with iFeature=0x02 still classifies as MASTER`() {
        // bControlSize=2 path: total bma bytes = 2 × 1 run = 2; (length-7)=2 divides evenly by 2.
        val raw = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 2,
            channelByte0s = listOf(0x02),
            vendorExtBytes = listOf(0xFF),  // master vendor byte
            iFeature = 0x02,
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `P0-A sanity — bControlSize=2 length-7 not divisible by bControlSize rejected`() {
        // Hand-craft a malformed descriptor: bControlSize=2, but (length-7) is odd.
        // Header 6 + 3 bma bytes + 1 iFeature = length 10. (10-7)=3, %2 != 0 → reject.
        val raw = byteArrayOf(
            10,            // bLength = 10
            0x24.toByte(), // bDescriptorType
            0x06,          // bDescriptorSubtype FU
            5,             // bUnitID
            2,             // bSourceID
            2,             // bControlSize = 2
            0x02,          // bma master byte 0
            0xFF.toByte(), // master vendor byte
            0x02,          // straggler — would be channel-1 byte 0 if even-divide passed
            0x00,          // iFeature
        )
        val model = FeatureUnitParser.parseUac1(raw, 0, 10)
        assertNull("malformed (length-7) % bControlSize != 0 must be rejected", model)
    }

    // =========================================================================
    // UAC2 Feature Unit parse tests
    // =========================================================================

    @Test
    fun `UAC2 master host-programmable (bit-pair=3) — HVC_CAPABLE_MASTER`() {
        // Master bit-pair = 3 (11 = host-programmable), ch1 bit-pair = 0 (absent)
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(3, 0, 0),  // master=3, ch1=0, ch2=0
        )
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC2 per-channel host-programmable only — HVC_CAPABLE_PER_CHANNEL`() {
        // Master bit-pair = 0 (absent), ch1 = 3, ch2 = 3
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(0, 3, 3),
        )
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertFalse(model!!.masterPresent)
        assertEquals(2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC2 both master and per-channel — HVC_CAPABLE_BOTH`() {
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(3, 3, 3),  // master + 2 channels all programmable
        )
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC2 read-only (bit-pair=1) NOT counted as host-programmable`() {
        // bit-pair=1 means present read-only — NOT host-programmable — should not count
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(1, 1),  // read-only on both — none programmable
        )
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertFalse(model!!.masterPresent)
        assertEquals(0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_ABSENT, model.toCapabilityPreRange())
    }

    @Test
    fun `UAC2 descriptor too short — returns null`() {
        val tooShort = byteArrayOf(9, 0x24.toByte(), 0x06, 1, 2, 0, 0x0C.toByte(), 0, 0)  // only 9 bytes
        val model = FeatureUnitParser.parseUac2(tooShort, 0, 9)
        assertNull("should return null for too-short UAC2 descriptor", model)
    }

    // =========================================================================
    // §G4-fixup absorbed-P0 regression: UAC2 parser must NOT read bmaControls[0][0] as
    // bNrChannels, and must honor iFeature as the trailing byte (mirrors UAC1 P0-A).
    // =========================================================================

    @Test
    fun `P0 regression UAC2 — master-only stereo cooperative DAC classifies as MASTER`() {
        // Mirrors Topping / common stereo UAC2 DAC: master Volume host-programmable;
        // L+R channels also exist (bmaControls field carries them) but with no Volume
        // bits. The Linux-aligned arithmetic must derive numEntries = (length-6)/4 from
        // a descriptor with 1 master + 2 logical channels = 3 entries × 4 bytes = 12 +
        // 5 header + 1 iFeature = 18 bytes total. Master bit-pair = 3, L = 0, R = 0.
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(3, 0, 0),  // master programmable; L+R no Volume
            iFeature = 0x05,
        )
        // Descriptor length = 5 + 4*3 + 1 = 18 bytes.
        assertEquals("descriptor length sanity", 18, raw.size)
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull("model must not be null on cooperative stereo UAC2", model)
        assertTrue("master must be present", model!!.masterPresent)
        assertEquals("perChannelCount must be 0 — L/R have no Volume bits",
            0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `P0 regression UAC2 — master+L+R all programmable classifies as BOTH`() {
        // Spec-correct stereo DAC, all three programmable. Pre-fixup parser would
        // misread bmaControls[0][0] = 0x0C → channel count 12 → demand 52-byte bma →
        // reject → HVC_ABSENT. Fixed parser derives 3 entries → master + 2 = BOTH.
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(3, 3, 3),
            iFeature = 0x02,
        )
        assertEquals("descriptor length sanity", 18, raw.size)
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, model.toCapabilityPreRange())
    }

    @Test
    fun `P0 regression UAC2 — per-channel only stereo classifies as PER_CHANNEL`() {
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(0, 3, 3),  // master absent; L+R programmable
            iFeature = 0xFF,
        )
        assertEquals("descriptor length sanity", 18, raw.size)
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertFalse(model!!.masterPresent)
        assertEquals(2, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, model.toCapabilityPreRange())
    }

    @Test
    fun `P0 regression UAC2 — master-only mono DAC classifies as MASTER`() {
        // Mono UAC2 DAC: only master (no logical channels). Descriptor = 5 + 4*1 + 1 = 10.
        val raw = buildUac2Fu(
            unitId = 7, sourceId = 3,
            channelBitPairs = listOf(3),  // master only, programmable
            iFeature = 0x02,
        )
        assertEquals("descriptor length sanity", 10, raw.size)
        val model = FeatureUnitParser.parseUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(model)
        assertTrue(model!!.masterPresent)
        assertEquals(0, model.perChannelCount)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, model.toCapabilityPreRange())
    }

    @Test
    fun `P0 regression UAC2 — bma region not multiple of 4 rejected`() {
        // Hand-craft malformed: 5 header + 7 bma bytes + 1 iFeature = length 13.
        // (13-6) = 7, %4 != 0 → reject.
        val raw = byteArrayOf(
            13,            // bLength = 13
            0x24.toByte(),
            0x06,
            7,             // bUnitID
            3,             // bSourceID
            0x0C,          // bmaControls(0)[0]
            0x00, 0x00, 0x00,
            0x0C,          // straggler byte that would be bmaControls(1)[0] but misaligned
            0x00, 0x00,    // truncated
            0x00,          // iFeature
        )
        val model = FeatureUnitParser.parseUac2(raw, 0, 13)
        assertNull("malformed (length-6) %% 4 != 0 must be rejected", model)
    }

    // =========================================================================
    // HvcVolumeRange clamp model edge cases
    // =========================================================================

    @Test
    fun `normal valid range — accepted`() {
        // wMIN = -60 dB = -60 * 256 = -15360 = 0xC400
        // wMAX = 0 dB = 0x0000, wRES = 1.2 dB = 307 ≈ 0x0133
        val rawMin = (-15360).toShort().toInt()  // = 0xC400 sign-extended
        val rawMax = 0
        val rawRes = 307
        val range = HvcVolumeRange.fromRaw(rawMin, rawMax, rawRes)
        assertNotNull("normal range should be accepted", range)
        assertTrue("usableMin should be < max", range!!.usableMinDb < range.maxDb)
        assertEquals(0.0f, range.maxDb, 0.001f)
    }

    @Test
    fun `wMIN == 0x8000 with usable range above silence — accepted with clamp`() {
        // Sentinel: rawMin = 0x8000 = -32768 (Int16), rawMax = 0 (0 dB), rawRes = 256 (1 dB)
        val rawMin = HvcVolumeRange.SILENCE_SENTINEL  // -32768
        val rawMax = 0       // 0 dB
        val rawRes = 256     // 1 dB (Q7.8: 256 = 1.0 dB)
        val range = HvcVolumeRange.fromRaw(rawMin, rawMax, rawRes)
        assertNotNull("sentinel with usable range above should be accepted", range)
        // usableMin should be clamped to rawMin + rawRes = -32768 + 256 = -32512 → -127.0 dB
        assertEquals(-127.0f, range!!.usableMinDb, 0.01f)
        assertEquals(0.0f, range.maxDb, 0.001f)
    }

    @Test
    fun `wMIN == 0x8000 with NO usable range above silence — rejected`() {
        // Sentinel: rawMin = -32768, rawMax = -32768 + 100 = -32668, rawRes = 256
        // wMAX <= wMIN + wRES: -32668 <= -32768 + 256 = -32512 → -32668 < -32512 → false actually
        // Let's construct a case where wMAX <= wMIN + wRES:
        // rawMin = -32768, rawRes = 256, rawMax must be <= -32768 + 256 = -32512
        // Set rawMax = -32768 (same as sentinel → wMAX == wMIN)
        val rawMin = HvcVolumeRange.SILENCE_SENTINEL
        val rawMax = HvcVolumeRange.SILENCE_SENTINEL  // wMAX == wMIN: no usable range
        val rawRes = 256
        val range = HvcVolumeRange.fromRaw(rawMin, rawMax, rawRes)
        assertNull("sentinel with wMAX==wMIN should be rejected", range)
    }

    @Test
    fun `wMIN == 0x8000 wMAX just at the clamp boundary — rejected`() {
        // wMIN = -32768, wRES = 256, wMAX = -32512 = -32768 + 256 = wMIN + wRES
        // Clamp rule: reject when wMAX <= wMIN + wRES, so wMAX == wMIN + wRES should be rejected
        val rawMin = HvcVolumeRange.SILENCE_SENTINEL
        val rawRes = 256
        val rawMax = rawMin + rawRes  // exactly at boundary = -32512
        val range = HvcVolumeRange.fromRaw(rawMin, rawMax, rawRes)
        assertNull("wMAX == wMIN + wRES (boundary) should be rejected", range)
    }

    @Test
    fun `wMIN == 0x8000 wMAX just above clamp boundary — accepted`() {
        // wMIN = -32768, wRES = 256, wMAX = -32511 = wMIN + wRES + 1 → one usable position
        val rawMin = HvcVolumeRange.SILENCE_SENTINEL
        val rawRes = 256
        val rawMax = rawMin + rawRes + 1  // -32511: strictly above boundary
        val range = HvcVolumeRange.fromRaw(rawMin, rawMax, rawRes)
        assertNotNull("one usable position above sentinel should be accepted", range)
    }

    @Test
    fun `wRES == 0 — rejected`() {
        val range = HvcVolumeRange.fromRaw(-15360, 0, 0)
        assertNull("wRES==0 should be rejected", range)
    }

    @Test
    fun `wMIN greater than wMAX — rejected`() {
        val range = HvcVolumeRange.fromRaw(0, -15360, 256)  // min=0 dB > max=-60 dB
        assertNull("wMIN > wMAX should be rejected", range)
    }

    @Test
    fun `wMIN == wMAX — rejected`() {
        val range = HvcVolumeRange.fromRaw(-7680, -7680, 256)
        assertNull("wMIN == wMAX should be rejected", range)
    }

    // =========================================================================
    // HvcVolumeRange.fromQ78Word conversion
    // =========================================================================

    @Test
    fun `fromQ78Word 0x0000 = 0 dB`() {
        assertEquals(0.0f, HvcVolumeRange.fromQ78Word(0x0000), 0.001f)
    }

    @Test
    fun `fromQ78Word 0x0100 = +1 dB`() {
        assertEquals(1.0f, HvcVolumeRange.fromQ78Word(0x0100), 0.001f)
    }

    @Test
    fun `fromQ78Word 0xFF00 signed = -1 dB`() {
        // 0xFF00 as signed Int16 = -256 → -256/256 = -1 dB
        val word = 0xFF00.toShort().toInt()  // sign-extend → -256
        assertEquals(-1.0f, HvcVolumeRange.fromQ78Word(word), 0.001f)
    }

    @Test
    fun `fromQ78Word 0x8001 ≈ -127_996 dB`() {
        val word = 0x8001.toShort().toInt()  // -32767 → -32767/256 ≈ -127.996
        val db = HvcVolumeRange.fromQ78Word(word)
        assertTrue("should be approximately -127.996 dB", db < -127.9f && db > -128.0f)
    }

    // =========================================================================
    // Output terminal type classification
    // =========================================================================

    @Test
    fun `Speaker 0x0301 is playback output`() {
        assertTrue(FeatureUnitParser.isPlaybackOutputTerminal(0x0301))
    }

    @Test
    fun `Headphones 0x0302 is playback output`() {
        assertTrue(FeatureUnitParser.isPlaybackOutputTerminal(0x0302))
    }

    @Test
    fun `LFE Speaker 0x0307 is playback output`() {
        assertTrue(FeatureUnitParser.isPlaybackOutputTerminal(0x0307))
    }

    @Test
    fun `Microphone 0x0201 is NOT playback output`() {
        assertFalse(FeatureUnitParser.isPlaybackOutputTerminal(0x0201))
    }

    @Test
    fun `USB Streaming 0x0101 is NOT playback output`() {
        assertFalse(FeatureUnitParser.isPlaybackOutputTerminal(0x0101))
    }

    @Test
    fun `Generic Output Terminal 0x0300 is playback output (base mask)`() {
        // 0x0300 has (0x0300 & 0xFF00) == 0x0300 — matches the family mask
        assertTrue(FeatureUnitParser.isPlaybackOutputTerminal(0x0300))
    }

    // =========================================================================
    // HvcCapability properties
    // =========================================================================

    @Test
    fun `HVC_CAPABLE_MASTER isUsable = true`() {
        assertTrue(HvcCapability.HVC_CAPABLE_MASTER.isUsable)
    }

    @Test
    fun `HVC_CAPABLE_PER_CHANNEL supportsHardwareBalance = true`() {
        assertTrue(HvcCapability.HVC_CAPABLE_PER_CHANNEL.supportsHardwareBalance)
    }

    @Test
    fun `HVC_CAPABLE_BOTH supportsHardwareBalance = true`() {
        assertTrue(HvcCapability.HVC_CAPABLE_BOTH.supportsHardwareBalance)
    }

    @Test
    fun `HVC_CAPABLE_MASTER supportsHardwareBalance = false`() {
        assertFalse(HvcCapability.HVC_CAPABLE_MASTER.supportsHardwareBalance)
    }

    @Test
    fun `HVC_DEGENERATE isUsable = false`() {
        assertFalse(HvcCapability.HVC_DEGENERATE.isUsable)
    }

    @Test
    fun `HVC_ABSENT isUsable = false`() {
        assertFalse(HvcCapability.HVC_ABSENT.isUsable)
    }
}
