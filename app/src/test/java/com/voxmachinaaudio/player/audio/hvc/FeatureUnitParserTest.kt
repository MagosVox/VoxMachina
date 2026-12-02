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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [FeatureUnitParser.witnessUac1] and [FeatureUnitParser.witnessUac2].
 *
 * Covers all five test axes required by the G1 pre-merge proof obligations
 * (§Pre-Merge Path-Level Proof Obligations):
 *
 * (a) UAC2 multi-control decode including `10`→ABSENT and no 16th control.
 * (b) UAC1 `bControlSize=2` decodes Bass Boost + Loudness from byte 1 —
 *     regression guard against the byte-0-only trap.
 * (c) UAC1 set bit → PRESENT, never HOST_PROGRAMMABLE (I-UAC1-NO-ATTR).
 * (d) Multi-channel FU emits per-channel [ChannelControls] for master + each logical channel.
 * (e) Malformed/short descriptors yield empty/safe result (null).
 * (f) Multi-FU enumeration via [DescriptorScanner.enumerateFuWitnesses] produces one
 *     witness per FU (tested via direct parser calls — the enumeration is exercised by
 *     [DescriptorScannerFuEnumerationTest]).
 *
 * No Android types. No mock framework. Pure byte-array construction per USB Audio spec.
 *
 * Rite of the Disclosed Faculty — G1. Law XIV + Law XXV.
 */
class FeatureUnitParserTest {

    // =========================================================================
    // Builder helpers — mirror HvcCapabilityParserTest's approach
    // =========================================================================

    /**
     * Build a UAC1 Feature Unit descriptor (UAC1 §4.3.2.5).
     *
     * Layout: bLength (7 + numRuns*bControlSize) | 0x24 | 0x06 | unitId | sourceId |
     *         bControlSize | [bma runs: bControlSize bytes each] | iFeature
     *
     * [runBytes]: one list per run (master first). Each inner list is the bControlSize
     * bytes for that run. If shorter than bControlSize, padded with 0x00.
     */
    private fun buildUac1Fu(
        unitId: Int,
        sourceId: Int,
        bControlSize: Int,
        runBytes: List<List<Int>>,
        iFeature: Int = 0x00,
    ): ByteArray {
        val totalBmaBytes = bControlSize * runBytes.size
        val length = 7 + totalBmaBytes
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte())
        bytes.add(0x24.toByte())
        bytes.add(0x06.toByte())
        bytes.add(unitId.toByte())
        bytes.add(sourceId.toByte())
        bytes.add(bControlSize.toByte())
        for (run in runBytes) {
            for (b in 0 until bControlSize) {
                bytes.add((if (b < run.size) run[b] else 0x00).toByte())
            }
        }
        bytes.add(iFeature.toByte())
        return bytes.toByteArray()
    }

    /**
     * Build a UAC2 Feature Unit descriptor (UAC2 §4.7.2.8).
     *
     * Layout: bLength (5 + 4*N + 1) | 0x24 | 0x06 | unitId | sourceId |
     *         [bmaControls: 4 bytes per entry, N entries] | iFeature
     *
     * [channelWords]: the raw 32-bit LE word for each channel entry (master first).
     * Use [makeBmaWord] to build a word from individual bit-pair assignments.
     */
    private fun buildUac2Fu(
        unitId: Int,
        sourceId: Int,
        channelWords: List<Int>,
        iFeature: Int = 0x00,
    ): ByteArray {
        val length = 5 + 4 * channelWords.size + 1
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte())
        bytes.add(0x24.toByte())
        bytes.add(0x06.toByte())
        bytes.add(unitId.toByte())
        bytes.add(sourceId.toByte())
        for (word in channelWords) {
            bytes.add((word and 0xFF).toByte())
            bytes.add(((word shr 8) and 0xFF).toByte())
            bytes.add(((word shr 16) and 0xFF).toByte())
            bytes.add(((word shr 24) and 0xFF).toByte())
        }
        bytes.add(iFeature.toByte())
        return bytes.toByteArray()
    }

    /**
     * Build a UAC2 bmaControls 32-bit word from a map of selector → 2-bit attribute.
     * Attribute 0=absent, 1=read-only, 3=host-programmable.
     */
    private fun makeBmaWord(vararg selAttrs: Pair<FeatureUnitControl, Int>): Int {
        var word = 0
        for ((ctrl, attr) in selAttrs) {
            val bitPos = (ctrl.selector - 1) * 2
            word = word or ((attr and 0x03) shl bitPos)
        }
        return word
    }

    // =========================================================================
    // (a) UAC2 multi-control decode — 10→ABSENT, no 16th control
    // =========================================================================

    @Test
    fun `UAC2 multi-control decode — present controls decode correctly`() {
        // Single master channel; set MUTE=host-programmable(3), VOLUME=read-only(1),
        // BASS=absent(0), TREBLE=host-programmable(3).
        val word = makeBmaWord(
            FeatureUnitControl.MUTE  to 3,
            FeatureUnitControl.VOLUME to 1,
            FeatureUnitControl.BASS  to 0,
            FeatureUnitControl.TREBLE to 3,
        )
        val raw = buildUac2Fu(unitId = 1, sourceId = 2, channelWords = listOf(word))
        val witness = FeatureUnitParser.witnessUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        assertEquals(1, witness!!.unitId)
        assertEquals(2, witness.sourceId)
        assertEquals(1, witness.channels.size)
        val ch = witness.channels[0]
        assertEquals(0, ch.channelIndex)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, ch.controls[FeatureUnitControl.MUTE])
        assertEquals(ControlPresence.READ_ONLY, ch.controls[FeatureUnitControl.VOLUME])
        // BASS is absent — must NOT be in the map
        assertTrue("BASS must be absent (not stored)", !ch.controls.containsKey(FeatureUnitControl.BASS))
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, ch.controls[FeatureUnitControl.TREBLE])
    }

    @Test
    fun `UAC2 bit-pair 10 (reserved) decodes as ABSENT — not stored`() {
        // Bit-pair 10 (= 2) is reserved/illegal — must map to ABSENT and not be stored.
        val word = makeBmaWord(FeatureUnitControl.MUTE to 2)   // 10 = reserved
        val raw = buildUac2Fu(unitId = 3, sourceId = 1, channelWords = listOf(word))
        val witness = FeatureUnitParser.witnessUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        assertTrue("Bit-pair 10 (reserved) must not appear in controls map",
            !ch.controls.containsKey(FeatureUnitControl.MUTE))
    }

    @Test
    fun `UAC2 does not decode a 16th control (LATENCY selector 0x10 is Reserved)`() {
        // Build a word with bits 31:30 set (which would be "selector 16" = D31:30 = Reserved).
        // The word encodes bits 29:0 for selectors 1..15 only; bits 31:30 should be ignored.
        val reservedBits = (0x03 shl 30)   // D31:30 = 11 = "host-programmable" if a 16th ctrl existed
        val word = reservedBits
        val raw = buildUac2Fu(unitId = 4, sourceId = 5, channelWords = listOf(word))
        val witness = FeatureUnitParser.witnessUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        // All 15 enum entries should be absent; none correspond to selector 0x10.
        for (ctrl in FeatureUnitControl.entries) {
            assertTrue("Control ${ctrl.name} should be absent when only reserved bits are set",
                !ch.controls.containsKey(ctrl))
        }
        // Enum has exactly 15 entries, no 16th.
        assertEquals(15, FeatureUnitControl.entries.size)
    }

    // =========================================================================
    // (b) UAC1 bControlSize=2 — Bass Boost D8 and Loudness D9 in byte 1
    // =========================================================================

    @Test
    fun `UAC1 bControlSize=2 decodes Bass Boost from byte 1 bit 0 (D8)`() {
        // Bass Boost = selector 0x09, bit position = 0x09-1 = 8 → byte 1 bit 0 (little-endian).
        // Master run: byte0=0x00 (no byte-0 controls), byte1=0x01 (bit 0 = Bass Boost D8).
        val raw = buildUac1Fu(
            unitId = 10, sourceId = 1, bControlSize = 2,
            runBytes = listOf(
                listOf(0x00, 0x01),   // master: byte0 clear, byte1 bit0 = Bass Boost
            ),
        )
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        assertEquals(ControlPresence.PRESENT, ch.controls[FeatureUnitControl.BASS_BOOST])
        // No byte-0 controls should appear
        assertTrue("MUTE must be absent", !ch.controls.containsKey(FeatureUnitControl.MUTE))
        assertTrue("VOLUME must be absent", !ch.controls.containsKey(FeatureUnitControl.VOLUME))
    }

    @Test
    fun `UAC1 bControlSize=2 decodes Loudness from byte 1 bit 1 (D9)`() {
        // Loudness = selector 0x0A, bit position = 0x0A-1 = 9 → byte 1 bit 1.
        // Master run: byte0=0x00, byte1=0x02 (bit 1 = Loudness D9).
        val raw = buildUac1Fu(
            unitId = 11, sourceId = 2, bControlSize = 2,
            runBytes = listOf(
                listOf(0x00, 0x02),   // master: byte0 clear, byte1 bit1 = Loudness
            ),
        )
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        assertEquals(ControlPresence.PRESENT, ch.controls[FeatureUnitControl.LOUDNESS])
        assertTrue("BASS_BOOST must be absent", !ch.controls.containsKey(FeatureUnitControl.BASS_BOOST))
    }

    @Test
    fun `UAC1 bControlSize=2 decodes Bass Boost AND Loudness from byte 1`() {
        // byte1 = 0x03: bit0=Bass Boost(D8), bit1=Loudness(D9).
        val raw = buildUac1Fu(
            unitId = 12, sourceId = 3, bControlSize = 2,
            runBytes = listOf(
                listOf(0x00, 0x03),
            ),
        )
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        assertEquals(ControlPresence.PRESENT, ch.controls[FeatureUnitControl.BASS_BOOST])
        assertEquals(ControlPresence.PRESENT, ch.controls[FeatureUnitControl.LOUDNESS])
    }

    @Test
    fun `UAC1 bControlSize=1 does NOT see Bass Boost or Loudness (only 8 bits in byte 0)`() {
        // bControlSize=1 → only byte 0 → bits 0..7 → selectors 1..8 (MUTE..DELAY).
        // Selectors 9 (Bass Boost) and 10 (Loudness) need bit positions 8 and 9
        // which do not exist in a 1-byte run. Parser must not synthesize them.
        val raw = buildUac1Fu(
            unitId = 13, sourceId = 4, bControlSize = 1,
            runBytes = listOf(listOf(0xFF)),   // all byte-0 bits set
        )
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        // Selectors 1..8 (bit positions 0..7) should be present
        assertEquals(ControlPresence.PRESENT, ch.controls[FeatureUnitControl.MUTE])
        assertEquals(ControlPresence.PRESENT, ch.controls[FeatureUnitControl.DELAY])
        // Selectors 9/10 (bit positions 8/9) don't exist in a 1-byte run — absent
        assertTrue("BASS_BOOST absent in bControlSize=1", !ch.controls.containsKey(FeatureUnitControl.BASS_BOOST))
        assertTrue("LOUDNESS absent in bControlSize=1", !ch.controls.containsKey(FeatureUnitControl.LOUDNESS))
    }

    // =========================================================================
    // (c) I-UAC1-NO-ATTR — set bit → PRESENT, never HOST_PROGRAMMABLE
    // =========================================================================

    @Test
    fun `UAC1 set bit decodes as PRESENT not HOST_PROGRAMMABLE (I-UAC1-NO-ATTR)`() {
        // All byte-0 bits set: MUTE, VOLUME, BASS, MID, TREBLE, GRAPHIC_EQUALIZER,
        // AUTOMATIC_GAIN, DELAY must all be PRESENT, never HOST_PROGRAMMABLE.
        val raw = buildUac1Fu(
            unitId = 20, sourceId = 1, bControlSize = 1,
            runBytes = listOf(listOf(0xFF)),
        )
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        for (ctrl in FeatureUnitControl.entries.filter { it.inUac1 && it.selector <= 8 }) {
            val presence = ch.controls[ctrl]
            assertNotNull("${ctrl.name} should be present", presence)
            assertEquals("${ctrl.name} must be PRESENT not HOST_PROGRAMMABLE (I-UAC1-NO-ATTR)",
                ControlPresence.PRESENT, presence)
        }
        // HOST_PROGRAMMABLE must NEVER appear in a UAC1 witness
        for ((_, presence) in ch.controls) {
            assertTrue("HOST_PROGRAMMABLE must never appear in UAC1 witness (I-UAC1-NO-ATTR)",
                presence != ControlPresence.HOST_PROGRAMMABLE)
        }
    }

    // =========================================================================
    // (d) Multi-channel: emits ChannelControls for master + each logical channel
    // =========================================================================

    @Test
    fun `UAC1 multi-channel emits ChannelControls for master and two logical channels`() {
        // 3 runs: master + 2 logical channels, each with distinct controls set.
        // master: MUTE(bit0), ch1: VOLUME(bit1), ch2: BASS(bit2).
        val raw = buildUac1Fu(
            unitId = 30, sourceId = 5, bControlSize = 1,
            runBytes = listOf(
                listOf(0x01),   // master: MUTE D0
                listOf(0x02),   // ch1: VOLUME D1
                listOf(0x04),   // ch2: BASS D2
            ),
        )
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        assertEquals(3, witness!!.channels.size)
        assertEquals(0, witness.channels[0].channelIndex)
        assertEquals(1, witness.channels[1].channelIndex)
        assertEquals(2, witness.channels[2].channelIndex)
        assertEquals(ControlPresence.PRESENT, witness.channels[0].controls[FeatureUnitControl.MUTE])
        assertEquals(ControlPresence.PRESENT, witness.channels[1].controls[FeatureUnitControl.VOLUME])
        assertEquals(ControlPresence.PRESENT, witness.channels[2].controls[FeatureUnitControl.BASS])
        // No cross-contamination
        assertTrue("ch1 should not have MUTE", !witness.channels[1].controls.containsKey(FeatureUnitControl.MUTE))
        assertTrue("ch2 should not have VOLUME", !witness.channels[2].controls.containsKey(FeatureUnitControl.VOLUME))
    }

    @Test
    fun `UAC2 multi-channel emits ChannelControls for master and two logical channels`() {
        // master: MUTE=HOST_PROGRAMMABLE, ch1: VOLUME=READ_ONLY, ch2: TREBLE=HOST_PROGRAMMABLE
        val masterWord = makeBmaWord(FeatureUnitControl.MUTE to 3)
        val ch1Word    = makeBmaWord(FeatureUnitControl.VOLUME to 1)
        val ch2Word    = makeBmaWord(FeatureUnitControl.TREBLE to 3)
        val raw = buildUac2Fu(
            unitId = 31, sourceId = 6,
            channelWords = listOf(masterWord, ch1Word, ch2Word),
        )
        val witness = FeatureUnitParser.witnessUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        assertEquals(3, witness!!.channels.size)
        assertEquals(0, witness.channels[0].channelIndex)
        assertEquals(1, witness.channels[1].channelIndex)
        assertEquals(2, witness.channels[2].channelIndex)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, witness.channels[0].controls[FeatureUnitControl.MUTE])
        assertEquals(ControlPresence.READ_ONLY, witness.channels[1].controls[FeatureUnitControl.VOLUME])
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, witness.channels[2].controls[FeatureUnitControl.TREBLE])
    }

    // =========================================================================
    // (e) Malformed/short descriptors — safe null return
    // =========================================================================

    @Test
    fun `UAC1 too short — returns null`() {
        val tooShort = byteArrayOf(7, 0x24.toByte(), 0x06, 1, 2, 1, 0x00)  // bLength=7 < 8
        assertNull(FeatureUnitParser.witnessUac1(tooShort, 0, 7))
    }

    @Test
    fun `UAC1 offset beyond array — returns null`() {
        val raw = byteArrayOf(10, 0x24.toByte(), 0x06, 1, 2, 1, 0x00, 0x00, 0x00)
        assertNull(FeatureUnitParser.witnessUac1(raw, 5, 10))  // offset+length > raw.size
    }

    @Test
    fun `UAC1 bControlSize zero — returns null`() {
        val raw = byteArrayOf(10, 0x24.toByte(), 0x06, 1, 2, 0, 0x00, 0x00, 0x00, 0x00)
        assertNull(FeatureUnitParser.witnessUac1(raw, 0, 10))
    }

    @Test
    fun `UAC1 totalBmaBytes not divisible by bControlSize — returns null`() {
        // bControlSize=2, length=10 → totalBmaBytes=3, 3%2!=0
        val raw = byteArrayOf(10, 0x24.toByte(), 0x06, 1, 2, 2, 0, 0, 0, 0)
        assertNull(FeatureUnitParser.witnessUac1(raw, 0, 10))
    }

    @Test
    fun `UAC2 too short — returns null`() {
        val tooShort = byteArrayOf(9, 0x24.toByte(), 0x06, 1, 2, 0, 0x0C.toByte(), 0, 0)
        assertNull(FeatureUnitParser.witnessUac2(tooShort, 0, 9))  // min is 10
    }

    @Test
    fun `UAC2 bma region not multiple of 4 — returns null`() {
        // length=13: bmaSize=13-6=7, 7%4!=0
        val raw = byteArrayOf(13, 0x24.toByte(), 0x06, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0)
        assertNull(FeatureUnitParser.witnessUac2(raw, 0, 13))
    }

    // =========================================================================
    // ABSENT not stored — maps contain only present controls
    // =========================================================================

    @Test
    fun `UAC2 all-zero controls — no entries stored in controls map`() {
        val raw = buildUac2Fu(unitId = 50, sourceId = 1, channelWords = listOf(0x00000000))
        val witness = FeatureUnitParser.witnessUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        // Channel is emitted (it exists) but controls map is empty (all absent)
        assertEquals(1, witness!!.channels.size)
        assertTrue("All-absent FU must have empty controls map",
            witness.channels[0].controls.isEmpty())
    }

    @Test
    fun `UAC1 all-zero byte — no entries stored in controls map`() {
        val raw = buildUac1Fu(unitId = 51, sourceId = 1, bControlSize = 1,
            runBytes = listOf(listOf(0x00)))
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        assertEquals(1, witness!!.channels.size)
        assertTrue("All-zero byte must yield empty controls map",
            witness.channels[0].controls.isEmpty())
    }

    // =========================================================================
    // unitId and sourceId are correctly propagated
    // =========================================================================

    @Test
    fun `UAC1 unitId and sourceId propagated correctly`() {
        val raw = buildUac1Fu(unitId = 7, sourceId = 3, bControlSize = 1,
            runBytes = listOf(listOf(0x00)))
        val witness = FeatureUnitParser.witnessUac1(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        assertEquals(7, witness!!.unitId)
        assertEquals(3, witness.sourceId)
    }

    @Test
    fun `UAC2 unitId and sourceId propagated correctly`() {
        val raw = buildUac2Fu(unitId = 0xAB, sourceId = 0xCD, channelWords = listOf(0))
        val witness = FeatureUnitParser.witnessUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        assertEquals(0xAB, witness!!.unitId)
        assertEquals(0xCD, witness.sourceId)
    }

    // =========================================================================
    // UAC2 full 15-control read — all present controls decoded across all selectors
    // =========================================================================

    @Test
    fun `UAC2 all 15 controls host-programmable — all 15 appear in map`() {
        // Set all 15 bit-pairs to 11 (host-programmable). Selectors 1..15,
        // bit positions 0..29. Bit-pairs 30..31 (D31:30) are Reserved — not decoded.
        var word = 0
        for (ctrl in FeatureUnitControl.entries) {
            val bitPos = (ctrl.selector - 1) * 2
            word = word or (0x03 shl bitPos)
        }
        // Sanity: D31:30 should be 0 (selectors only go to 0x0F=15, bit pos 28)
        val raw = buildUac2Fu(unitId = 60, sourceId = 1, channelWords = listOf(word))
        val witness = FeatureUnitParser.witnessUac2(raw, 0, raw[0].toInt() and 0xFF)
        assertNotNull(witness)
        val ch = witness!!.channels[0]
        assertEquals("All 15 controls must be present", 15, ch.controls.size)
        for (ctrl in FeatureUnitControl.entries) {
            assertEquals("${ctrl.name} must be HOST_PROGRAMMABLE",
                ControlPresence.HOST_PROGRAMMABLE, ch.controls[ctrl])
        }
    }
}
