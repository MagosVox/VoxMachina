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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * G1 path-level proof for [HvcClassifier.classify].
 *
 * Law XIV compliance: covers the full entrypoint → changed branch → boundary effect path
 * from raw descriptor bytes + scripted GET transfer responses through to the final
 * [HvcCapability] verdict returned by [HvcClassifier.classify].
 *
 * **Test injection pattern:** uses the `@VisibleForTesting` secondary constructor, which
 * accepts [controlTransferFn] and claim/release callbacks in place of real
 * [android.hardware.usb.UsbDeviceConnection] / [android.hardware.usb.UsbDevice] objects.
 * This enables pure-JVM execution — no Android USB framework classes required.
 *
 * No MockK / Mockito / Robolectric. No Android types. Descriptor bytes are hand-built
 * per the USB Audio Class spec.
 *
 * Cases covered (per P0-2 finding brief):
 * - Cooperative UAC2: valid GET RANGE triplet → HVC_CAPABLE_MASTER / PER_CHANNEL / BOTH
 * - Cooperative UAC1: valid GET_MIN/MAX/RES responses → HVC_CAPABLE_MASTER
 * - Degenerate range: wMIN == wMAX → HVC_DEGENERATE
 * - 0x8000 clamp accept: wMIN=0x8000 with wMAX > wMIN+wRES → HVC_CAPABLE_MASTER
 * - 0x8000 reject: wMIN=0x8000 with wMAX <= wMIN+wRES → HVC_DEGENERATE
 * - No FU on playback path: FU absent from descriptor → HVC_ABSENT
 * - Exception path: controlTransfer returns -1 → HVC_DEGENERATE (no throw)
 */
class HvcClassifierTest {

    // =========================================================================
    // Descriptor builder utilities
    // =========================================================================

    /**
     * USB standard interface descriptor (bDescriptorType = 0x04).
     * Used to trigger the first-AC-wins guard in [HvcClassifier.parseAcDescriptors].
     *
     * @param interfaceNumber  bInterfaceNumber
     * @param altSetting       bAlternateSetting
     * @param iClass           bInterfaceClass (0x01 = Audio)
     * @param iSubclass        bInterfaceSubclass (0x01 = AudioControl, 0x02 = AudioStreaming)
     */
    private fun buildInterfaceDescriptor(
        interfaceNumber: Int = 0,
        altSetting: Int = 0,
        iClass: Int = 0x01,      // USB_CLASS_AUDIO
        iSubclass: Int = 0x01,   // USB_SUBCLASS_AUDIO_CONTROL
    ): ByteArray {
        // bLength(1)+bDescriptorType(1)+bInterfaceNumber(1)+bAlternateSetting(1)+
        // bNumEndpoints(1)+bInterfaceClass(1)+bInterfaceSubclass(1)+bInterfaceProtocol(1)+
        // iInterface(1) = 9 bytes
        return byteArrayOf(
            9,                          // bLength
            0x04,                       // bDescriptorType = INTERFACE
            interfaceNumber.toByte(),   // bInterfaceNumber
            altSetting.toByte(),        // bAlternateSetting
            0,                          // bNumEndpoints
            iClass.toByte(),            // bInterfaceClass
            iSubclass.toByte(),         // bInterfaceSubclass
            0x20,                       // bInterfaceProtocol
            0,                          // iInterface
        )
    }

    /**
     * UAC1 Feature Unit CS_INTERFACE descriptor — spec-correct per UAC1 §4.3.2.5.
     *
     * Layout: `bLength = 7 + (ch+1)*n` where ch = logical channels, n = bControlSize.
     * Header (6 bytes) + bmaControls runs + trailing iFeature byte.
     *
     * **§G4-fixup P0-A:** the trailing `iFeature` byte is mandatory. Without it the
     * pre-fixup parser arithmetic happened to work; with the post-fixup parser, the
     * descriptor MUST honor the spec layout.
     *
     * @param unitId        bUnitID
     * @param sourceId      bSourceID (points to upstream unit or Input Terminal)
     * @param bControlSize  Number of bytes per channel run (typically 1)
     * @param channelByte0s byte 0 of each run (index 0 = master, 1..N = per-channel)
     * @param iFeature      string descriptor index (set to 0 by default)
     */
    private fun buildUac1Fu(
        unitId: Int,
        sourceId: Int,
        bControlSize: Int = 1,
        channelByte0s: List<Int>,
        iFeature: Int = 0x00,
    ): ByteArray {
        val totalBmaBytes = bControlSize * channelByte0s.size
        val length = 6 + totalBmaBytes + 1  // +1 for iFeature
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte())
        bytes.add(0x24.toByte())  // CS_INTERFACE
        bytes.add(0x06.toByte())  // FEATURE_UNIT
        bytes.add(unitId.toByte())
        bytes.add(sourceId.toByte())
        bytes.add(bControlSize.toByte())
        for (runIdx in 0 until channelByte0s.size) {
            bytes.add(channelByte0s[runIdx].toByte())
            // Additional bytes in the run (vendor-defined filler)
            repeat(bControlSize - 1) { bytes.add(0x00.toByte()) }
        }
        // Trailing iFeature byte per UAC1 §4.3.2.5
        bytes.add(iFeature.toByte())
        return bytes.toByteArray()
    }

    /**
     * UAC2 Feature Unit CS_INTERFACE descriptor — spec-correct per UAC2 §4.7.2.8.
     *
     * Layout: 5 fixed header bytes + bmaControls(4 bytes per channel, master + p logical) +
     * 1 trailing iFeature byte. **No `bNrChannels` field** — channel count is derived from
     * `bLength`.
     *
     * **§G4-fixup absorbed P0:** the pre-fixup parser misread `bmaControls(0)[0]` as a
     * phantom `bNrChannels` count and shifted `bmaControls` to offset+6. Spec-correct
     * layout has bmaControls beginning immediately at offset+5 and iFeature at length-1.
     *
     * @param unitId           bUnitID
     * @param sourceId         bSourceID
     * @param channelBitPairs  Volume Control bit-pair per channel (index 0 = master):
     *                         0=absent, 1=read-only, 3=host-programmable.
     *                         The bit-pair occupies bits[3:2] of byte 0 of the 4-byte block.
     * @param iFeature         string descriptor index (set to 0 by default)
     */
    private fun buildUac2Fu(
        unitId: Int,
        sourceId: Int,
        channelBitPairs: List<Int>,
        iFeature: Int = 0x00,
    ): ByteArray {
        val bmaSize = 4 * channelBitPairs.size
        val length = 5 + bmaSize + 1  // 5 fixed header + bma + 1 iFeature
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte())
        bytes.add(0x24.toByte())
        bytes.add(0x06.toByte())
        bytes.add(unitId.toByte())
        bytes.add(sourceId.toByte())
        // bmaControls begins immediately after bSourceID — no bNrChannels byte
        for (bitPair in channelBitPairs) {
            val byte0 = (bitPair shl 2) and 0x0C
            bytes.add(byte0.toByte())
            repeat(3) { bytes.add(0x00.toByte()) }
        }
        // Trailing iFeature byte per UAC2 §4.7.2.8
        bytes.add(iFeature.toByte())
        return bytes.toByteArray()
    }

    /**
     * Output Terminal CS_INTERFACE descriptor.
     *
     * @param unitId       bTerminalID
     * @param terminalType wTerminalType LE (e.g. 0x0302 = Headphones)
     * @param sourceId     bSourceID (points upstream toward FU or Input Terminal)
     */
    private fun buildOutputTerminal(
        unitId: Int,
        terminalType: Int,
        sourceId: Int,
    ): ByteArray {
        // bLength(1)+bDescriptorType(1)+subtype(1)+bTerminalID(1)+wTerminalType(2)+
        // bAssocTerminal(1)+bSourceID(1) = 8 bytes (UAC1 minimum)
        return byteArrayOf(
            8,
            0x24.toByte(),                   // CS_INTERFACE
            0x03.toByte(),                   // OUTPUT_TERMINAL
            unitId.toByte(),
            (terminalType and 0xFF).toByte(),
            ((terminalType shr 8) and 0xFF).toByte(),
            0,                               // bAssocTerminal
            sourceId.toByte(),
        )
    }

    /**
     * Assemble a raw descriptor byte array that includes a standard interface descriptor
     * header followed by the supplied CS_INTERFACE descriptors.
     *
     * The standard interface header is required for [HvcClassifier.parseAcDescriptors]'s
     * first-AC-wins guard to enter collection mode.
     */
    private fun buildRawDescriptors(
        vararg csDescriptors: ByteArray,
        acInterfaceNumber: Int = 0,
    ): ByteArray {
        val parts = mutableListOf<ByteArray>()
        parts.add(buildInterfaceDescriptor(interfaceNumber = acInterfaceNumber))
        parts.addAll(csDescriptors)
        val total = parts.sumOf { it.size }
        val result = ByteArray(total)
        var pos = 0
        for (part in parts) {
            part.copyInto(result, pos)
            pos += part.size
        }
        return result
    }

    /**
     * Build a UAC2 GET RANGE response buffer encoding one {wMIN, wMAX, wRES} triplet.
     * Response format: wNumSubRanges(2LE) + wMIN(2LE) + wMAX(2LE) + wRES(2LE).
     */
    private fun buildGetRangeResponse(rawMin: Int, rawMax: Int, rawRes: Int): ByteArray {
        return byteArrayOf(
            1, 0,                                                    // wNumSubRanges = 1 LE
            (rawMin and 0xFF).toByte(), ((rawMin shr 8) and 0xFF).toByte(),
            (rawMax and 0xFF).toByte(), ((rawMax shr 8) and 0xFF).toByte(),
            (rawRes and 0xFF).toByte(), ((rawRes shr 8) and 0xFF).toByte(),
        )
    }

    /**
     * Build a single 2-byte LE Q7.8 word response (used for UAC1 GET_MIN/MAX/RES).
     */
    private fun buildQ78Response(rawValue: Int): ByteArray = byteArrayOf(
        (rawValue and 0xFF).toByte(),
        ((rawValue shr 8) and 0xFF).toByte(),
    )

    // =========================================================================
    // Test cases
    // =========================================================================

    /**
     * Cooperative UAC2 master-only: valid GET RANGE triplet → HVC_CAPABLE_MASTER.
     *
     * Topology: AC interface → OT (Headphones 0x0302) ← FU (master Volume only) ← IT
     * UAC2 FU: master bit-pair=3 (host-programmable), channels 1/2 bit-pair=0 (absent)
     * GET RANGE: wMIN=-15360 (-60dB), wMAX=0 (0dB), wRES=307 (~1.2dB)
     */
    @Test
    fun `UAC2 cooperative master-only — valid GET RANGE yields HVC_CAPABLE_MASTER`() {
        // FU id=5 upstream of OT id=6; FU source=2 (Input Terminal, not parsed)
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // Prepare GET RANGE response: wMIN=-15360, wMAX=0, wRES=307
        val rangeResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 307)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,  // UAC2
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                // Copy response into the buffer
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, classifier.classify())
    }

    /**
     * Cooperative UAC2 per-channel only: valid GET RANGE → HVC_CAPABLE_PER_CHANNEL.
     *
     * FU: master bit-pair=0, ch1=3, ch2=3.
     */
    @Test
    fun `UAC2 cooperative per-channel only — valid GET RANGE yields HVC_CAPABLE_PER_CHANNEL`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val rangeResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, classifier.classify())
    }

    /**
     * Cooperative UAC2 both master and per-channel: valid GET RANGE → HVC_CAPABLE_BOTH.
     *
     * FU: master=3, ch1=3, ch2=3.
     */
    @Test
    fun `UAC2 cooperative both master and per-channel — valid GET RANGE yields HVC_CAPABLE_BOTH`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val rangeResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, classifier.classify())
    }

    /**
     * Cooperative UAC1 master-only: valid GET_MIN/MAX/RES → HVC_CAPABLE_MASTER.
     *
     * UAC1 FU: master byte0=0x02 (Volume bit set), ch1 byte0=0x00
     * GET_MIN=-15360, GET_MAX=0, GET_RES=307
     */
    @Test
    fun `UAC1 cooperative master-only — valid GET_MIN_MAX_RES yields HVC_CAPABLE_MASTER`() {
        val fuDescriptor = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x02, 0x00),  // master=Volume, ch1=none
        )
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // Track call count: GET_MIN(0x82)=call0, GET_MAX(0x83)=call1, GET_RES(0x84)=call2
        var callCount = 0
        val responses = listOf(
            buildQ78Response(-15360),  // GET_MIN = -60 dB
            buildQ78Response(0),       // GET_MAX = 0 dB
            buildQ78Response(307),     // GET_RES ≈ 1.2 dB
        )

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0100,  // UAC1
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, bRequest, _, _, buf, length, _ ->
                // UAC1: GET_MIN=0x82, GET_MAX=0x83, GET_RES=0x84 in that order
                val idx = when (bRequest) {
                    0x82 -> 0
                    0x83 -> 1
                    0x84 -> 2
                    else -> callCount
                }
                callCount++
                val resp = responses[idx]
                val copyLen = minOf(resp.size, length)
                resp.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, classifier.classify())
    }

    /**
     * Degenerate range path: GET RANGE returns wMIN == wMAX → HVC_DEGENERATE.
     *
     * UAC2 FU with master Volume host-programmable; range validation rejects MIN==MAX.
     */
    @Test
    fun `UAC2 degenerate range wMIN==wMAX — classify yields HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // wMIN == wMAX → degenerate (no usable range)
        val rangeResponse = buildGetRangeResponse(rawMin = -7680, rawMax = -7680, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_DEGENERATE, classifier.classify())
    }

    /**
     * 0x8000 clamp accept: wMIN=0x8000 with wMAX > wMIN+wRES → HVC_CAPABLE_MASTER.
     *
     * Silence sentinel is present but there is a usable range above it.
     * Per §Ruling 7 / Linux mixer.c model: accept and clamp the floor.
     */
    @Test
    fun `UAC2 wMIN=0x8000 with usable range above — classify yields HVC_CAPABLE_MASTER`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // wMIN = 0x8000 (SILENCE_SENTINEL = -32768), wMAX = 0 (0 dB), wRES = 256 (1 dB)
        // wMAX (0) > wMIN+wRES (-32768+256 = -32512) → usable range exists → accept
        val rawMin = HvcVolumeRange.SILENCE_SENTINEL  // -32768
        val rangeResponse = buildGetRangeResponse(rawMin = rawMin, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, classifier.classify())
    }

    /**
     * 0x8000 reject path: wMIN=0x8000 AND wMAX <= wMIN+wRES → HVC_DEGENERATE.
     *
     * wMIN=-32768, wRES=256, wMAX=-32512 = wMIN+wRES → no usable positions → reject.
     */
    @Test
    fun `UAC2 wMIN=0x8000 with no usable range above — classify yields HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // wMIN = -32768, wRES = 256, wMAX = -32512 = wMIN + wRES → boundary reject
        val rawMin = HvcVolumeRange.SILENCE_SENTINEL
        val rawRes = 256
        val rawMax = rawMin + rawRes  // -32512: exactly at the clamp boundary → rejected
        val rangeResponse = buildGetRangeResponse(rawMin = rawMin, rawMax = rawMax, rawRes = rawRes)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_DEGENERATE, classifier.classify())
    }

    /**
     * G1b (Rejection Harmony) entrypoint proof: a non-sentinel range narrower than its own
     * step (span < wRES) is rejected at the [HvcClassifier.classify] boundary as
     * HVC_DEGENERATE — the classifier-level counterpart to the pure
     * [HvcVolumeRange.fromRaw] rejection, matching the convention this file already
     * establishes for the wMIN==wMAX and 0x8000 rejection branches.
     */
    @Test
    fun `UAC2 span narrower than wRES — classify yields HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // wMIN=0, wMAX=1 (span 1/256 dB), wRES=200 (~0.78 dB) → span < wRES → degenerate.
        val rangeResponse = buildGetRangeResponse(rawMin = 0, rawMax = 1, rawRes = 200)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        assertEquals(HvcCapability.HVC_DEGENERATE, classifier.classify())
    }

    /**
     * No FU on playback path: the descriptor has only an OT with no upstream FU →
     * [HvcClassifier.classify] returns HVC_ABSENT without issuing any transfers.
     */
    @Test
    fun `No FU on playback path — classify yields HVC_ABSENT without transfer`() {
        // OT with bSourceID=2 which is an Input Terminal (not a FU)
        // No FU descriptor in the stream at all
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 2)
        val rawDescriptors = buildRawDescriptors(otDescriptor)

        var transferCalled = false
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ ->
                transferCalled = true
                -1
            },
        )

        assertEquals(HvcCapability.HVC_ABSENT, classifier.classify())
        // No transfer should have been issued — no FU to probe
        assert(!transferCalled) { "controlTransfer should not be called when no FU is found" }
    }

    /**
     * Exception path: GET RANGE returns -1 (stale/failed connection) → HVC_DEGENERATE.
     *
     * The classifier must not throw; it should fall back to HVC_DEGENERATE via the
     * "response too short" branch in queryRangeUac2.
     */
    @Test
    fun `GET RANGE returns -1 stale connection — classify yields HVC_DEGENERATE without throwing`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },  // stale connection
        )

        // Must not throw; must degrade gracefully
        val result = classifier.classify()
        assertEquals(HvcCapability.HVC_DEGENERATE, result)
    }

    /**
     * claimInterface returns false: the interface could not be claimed →
     * HVC_DEGENERATE (range treated as unvalidated).
     *
     * Verifies the P1-3 claimInterface bracket: when claim fails, no transfer fires.
     */
    @Test
    fun `claimInterface returns false — classify yields HVC_DEGENERATE without transfer`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        var transferCalled = false
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ ->
                transferCalled = true
                0
            },
            claimInterfaceFn            = { _, _ -> false },  // claim fails
        )

        assertEquals(HvcCapability.HVC_DEGENERATE, classifier.classify())
        assert(!transferCalled) { "controlTransfer should not fire when claimInterface fails" }
    }

    // =========================================================================
    // resolvedFuId unit coverage (G2 fixup-3, P2 finding)
    // =========================================================================

    /**
     * Cooperative UAC2 master-only: classify() returns CAPABLE; resolvedFuId matches
     * the FU unitId in the descriptor fixture.
     *
     * Covers the cache-miss arm population path in DescriptorScanner, which reads
     * [HvcClassifier.resolvedFuId] after classify() returns.
     */
    @Test
    fun `UAC2 cooperative master-only — resolvedFuId equals FU unitId after classify`() {
        val fuDescriptor = buildUac2Fu(unitId = 7, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
        val otDescriptor = buildOutputTerminal(unitId = 8, terminalType = 0x0302, sourceId = 7)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)
        val rangeResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 307)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        val verdict = classifier.classify()
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, verdict)
        assertEquals(7, classifier.resolvedFuId)
    }

    /**
     * No FU on playback path: classify() returns HVC_ABSENT; resolvedFuId is null.
     *
     * Verifies that the null case (no FU found during reverse-path traversal) is correctly
     * represented as a null resolvedFuId after classify() returns.
     */
    @Test
    fun `No FU on playback path — resolvedFuId is null after classify`() {
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 2)
        val rawDescriptors = buildRawDescriptors(otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },
        )

        val verdict = classifier.classify()
        assertEquals(HvcCapability.HVC_ABSENT, verdict)
        assertNull(classifier.resolvedFuId)
    }

    /**
     * UAC1 GET_RES returns -1 (transfer failure mid-sequence) → HVC_DEGENERATE.
     *
     * Verifies that a partial failure in the three-round-trip UAC1 sequence gracefully
     * degrades to HVC_DEGENERATE without throwing.
     */
    @Test
    fun `UAC1 GET_RES transfer failure — classify yields HVC_DEGENERATE`() {
        val fuDescriptor = buildUac1Fu(
            unitId = 5, sourceId = 2, bControlSize = 1,
            channelByte0s = listOf(0x02, 0x00),
        )
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0100,  // UAC1
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, bRequest, _, _, buf, length, _ ->
                when (bRequest) {
                    0x82 -> {  // GET_MIN: succeed
                        val resp = buildQ78Response(-15360)
                        val copyLen = minOf(resp.size, length)
                        resp.copyInto(buf, 0, 0, copyLen)
                        copyLen
                    }
                    0x83 -> {  // GET_MAX: succeed
                        val resp = buildQ78Response(0)
                        val copyLen = minOf(resp.size, length)
                        resp.copyInto(buf, 0, 0, copyLen)
                        copyLen
                    }
                    0x84 -> -1  // GET_RES: stale connection
                    else -> -1
                }
            },
        )

        assertEquals(HvcCapability.HVC_DEGENERATE, classifier.classify())
    }
}
