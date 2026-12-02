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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Law XIV proof tests for the §G2 sub-defect 2 fix in [HvcClassifier] —
 * asymmetric-range intersection clamp (I-CLAMP-ON-WRITTEN-CHANNEL).
 *
 * Covers proof obligation (b) from the G2 campaign spec:
 * - An asymmetric-range FU (ch1 range != ch2 range) stores the intersection
 *   [max(min1,min2) .. min(max1,max2)] with coarser step.
 * - A symmetric FU stores the single range unchanged.
 * - A ch2-query failure falls back to ch1's range (not degenerate).
 * - MASTER capability queries ch0 only — single range, pre-G2 behavior preserved.
 *
 * Uses the same descriptor-builder and transfer-stubbing idiom as [HvcClassifierTest].
 * Pure-JVM. No Android types. No MockK / Robolectric.
 */
class HvcClassifierRangeIntersectionTest {

    // =========================================================================
    // Descriptor builder utilities (copied from HvcClassifierTest idiom)
    // =========================================================================

    private fun buildInterfaceDescriptor(
        interfaceNumber: Int = 0,
        iClass: Int = 0x01,
        iSubclass: Int = 0x01,
    ): ByteArray = byteArrayOf(
        9, 0x04, interfaceNumber.toByte(), 0, 0,
        iClass.toByte(), iSubclass.toByte(), 0x20, 0,
    )

    private fun buildUac2Fu(
        unitId: Int,
        sourceId: Int,
        channelBitPairs: List<Int>,
    ): ByteArray {
        val bmaSize = 4 * channelBitPairs.size
        val length = 5 + bmaSize + 1
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte()); bytes.add(0x24.toByte()); bytes.add(0x06.toByte())
        bytes.add(unitId.toByte()); bytes.add(sourceId.toByte())
        for (bitPair in channelBitPairs) {
            bytes.add(((bitPair shl 2) and 0x0C).toByte())
            repeat(3) { bytes.add(0x00.toByte()) }
        }
        bytes.add(0x00.toByte())  // iFeature
        return bytes.toByteArray()
    }

    private fun buildUac1Fu(
        unitId: Int,
        sourceId: Int,
        channelByte0s: List<Int>,
    ): ByteArray {
        val length = 6 + channelByte0s.size + 1
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte()); bytes.add(0x24.toByte()); bytes.add(0x06.toByte())
        bytes.add(unitId.toByte()); bytes.add(sourceId.toByte()); bytes.add(1.toByte())
        for (b in channelByte0s) bytes.add(b.toByte())
        bytes.add(0x00.toByte())  // iFeature
        return bytes.toByteArray()
    }

    private fun buildOutputTerminal(unitId: Int, terminalType: Int, sourceId: Int): ByteArray =
        byteArrayOf(
            8, 0x24.toByte(), 0x03.toByte(), unitId.toByte(),
            (terminalType and 0xFF).toByte(), ((terminalType shr 8) and 0xFF).toByte(),
            0, sourceId.toByte(),
        )

    private fun buildRawDescriptors(vararg cs: ByteArray, acInterfaceNumber: Int = 0): ByteArray {
        val parts = mutableListOf(buildInterfaceDescriptor(interfaceNumber = acInterfaceNumber))
        parts.addAll(cs)
        val total = parts.sumOf { it.size }
        val out = ByteArray(total); var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    /** UAC2 GET RANGE response: wNumSubRanges=1 + triplet LE. */
    private fun buildGetRangeResponse(rawMin: Int, rawMax: Int, rawRes: Int): ByteArray =
        byteArrayOf(
            1, 0,
            (rawMin and 0xFF).toByte(), ((rawMin shr 8) and 0xFF).toByte(),
            (rawMax and 0xFF).toByte(), ((rawMax shr 8) and 0xFF).toByte(),
            (rawRes and 0xFF).toByte(), ((rawRes shr 8) and 0xFF).toByte(),
        )

    /** UAC1 GET_MIN/MAX/RES single Q7.8 LE word. */
    private fun buildQ78Response(rawValue: Int): ByteArray = byteArrayOf(
        (rawValue and 0xFF).toByte(), ((rawValue shr 8) and 0xFF).toByte(),
    )

    // =========================================================================
    // Intersection tests — UAC2 PER_CHANNEL path
    // =========================================================================

    /**
     * Asymmetric ch1 / ch2 ranges (UAC2 PER_CHANNEL): [resolvedRange] must be the
     * intersection — widest floor, narrowest ceiling, coarser step.
     *
     * ch1: min=-60dB (-15360), max=0dB (0), res=1dB (256)
     * ch2: min=-40dB (-10240), max=+6dB (1536), res=2dB (512)
     *
     * Intersection: min=max(-60,-40)=-40dB, max=min(0,+6)=0dB, res=max(1,2)=2dB
     */
    @Test
    fun `UAC2 PER_CHANNEL asymmetric ranges — resolvedRange is intersection`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // ch1 response: min=-15360 (-60dB), max=0, res=256 (1dB)
        val ch1Response = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)
        // ch2 response: min=-10240 (-40dB), max=1536 (+6dB), res=512 (2dB)
        val ch2Response = buildGetRangeResponse(rawMin = -10240, rawMax = 1536, rawRes = 512)

        // The classifier calls controlTransferFn twice: first with wValue encoding ch=1,
        // then ch=2. We distinguish by the wValue low byte (channel selector).
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                val channelSelector = wValue and 0xFF
                val response = if (channelSelector == 0x01) ch1Response else ch2Response
                val copyLen = minOf(response.size, length)
                response.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        val verdict = classifier.classify()
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, verdict)

        val range = classifier.resolvedRange
        assertNotNull("resolvedRange must be set after successful classification", range)
        requireNotNull(range)

        // Intersection floor: max(-60, -40) = -40 dB = -10240/256 = -40.0f
        assertEquals("intersection usableMinDb", -40.0f, range.usableMinDb, 0.01f)
        // Intersection ceiling: min(0, +6) = 0 dB
        assertEquals("intersection maxDb", 0.0f, range.maxDb, 0.01f)
        // Coarser step: max(1, 2) = 2 dB = 512/256
        assertEquals("intersection resDb (coarser)", 512.0f / 256.0f, range.resDb, 0.01f)
    }

    /**
     * G1b (Rejection Harmony): two individually-VALID channels whose INTERSECTION is
     * narrower than the coarsened step (span < intersectRes) must fall back to ch1's
     * range — NOT construct a sub-step degenerate range. This is the direct-construction
     * counterpart to [HvcVolumeRange.fromRaw]'s non-sentinel `span < wRES` rejection.
     *
     * ch1: min=-10dB (-2560), max=0dB (0), res=0.5dB (128) — valid, span 10 dB.
     * ch2: min=-0.375dB (-96), max=10dB (2560), res=0.5dB (128) — valid, span 10.375 dB.
     * Intersection: min=max(-10,-0.375)=-0.375, max=min(0,10)=0, res=0.5 → span 0.375 < 0.5.
     * Guard fires → fall back to ch1 range [-10 .. 0], res 0.5.
     */
    @Test
    fun `UAC2 PER_CHANNEL sub-step intersection — falls back to ch1 range not degenerate`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val ch1Response = buildGetRangeResponse(rawMin = -2560, rawMax = 0, rawRes = 128)
        val ch2Response = buildGetRangeResponse(rawMin = -96, rawMax = 2560, rawRes = 128)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                val channelSelector = wValue and 0xFF
                val response = if (channelSelector == 0x01) ch1Response else ch2Response
                val copyLen = minOf(response.size, length)
                response.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        val verdict = classifier.classify()
        // Not degenerate — a working DAC is not regressed over an exotic asymmetric range.
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, verdict)

        val range = classifier.resolvedRange
        assertNotNull("resolvedRange must fall back to ch1, not null", range)
        requireNotNull(range)
        // ch1 range, NOT the sub-step intersection [-0.375 .. 0].
        assertEquals("fallback usableMinDb == ch1", -10.0f, range.usableMinDb, 0.01f)
        assertEquals("fallback maxDb == ch1", 0.0f, range.maxDb, 0.01f)
        assertEquals("fallback resDb == ch1", 0.5f, range.resDb, 0.01f)
    }

    /**
     * Symmetric ch1 / ch2 ranges (UAC2 PER_CHANNEL): [resolvedRange] equals the single
     * per-channel range (intersection of two identical ranges = that range).
     */
    @Test
    fun `UAC2 PER_CHANNEL symmetric ranges — resolvedRange equals per-channel range`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // Both channels: min=-15360 (-60dB), max=0, res=256 (1dB)
        val symmetricResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(symmetricResponse.size, length)
                symmetricResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        val verdict = classifier.classify()
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, verdict)

        val range = classifier.resolvedRange
        assertNotNull(range)
        requireNotNull(range)
        assertEquals(-60.0f, range.usableMinDb, 0.01f)
        assertEquals(0.0f, range.maxDb, 0.01f)
        assertEquals(1.0f, range.resDb, 0.01f)
    }

    /**
     * ch2 query failure (UAC2 PER_CHANNEL): classifier falls back to ch1's range,
     * NOT to HVC_DEGENERATE.
     *
     * Proof obligation (b): ch2-failure fallback path.
     */
    @Test
    fun `UAC2 PER_CHANNEL ch2 query failure — falls back to ch1 range not degenerate`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val ch1Response = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                val channelSelector = wValue and 0xFF
                if (channelSelector == 0x01) {
                    // ch1 succeeds
                    val copyLen = minOf(ch1Response.size, length)
                    ch1Response.copyInto(buf, 0, 0, copyLen)
                    copyLen
                } else {
                    // ch2 STALLs
                    -1
                }
            },
        )

        // Must not degrade to HVC_DEGENERATE
        val verdict = classifier.classify()
        assertEquals(
            "ch2 failure must not regress working DAC to HVC_DEGENERATE",
            HvcCapability.HVC_CAPABLE_PER_CHANNEL, verdict,
        )

        // resolvedRange must be ch1's range
        val range = classifier.resolvedRange
        assertNotNull("resolvedRange must be set from ch1 fallback", range)
        requireNotNull(range)
        assertEquals(-60.0f, range.usableMinDb, 0.01f)
        assertEquals(0.0f, range.maxDb, 0.01f)
        assertEquals(1.0f, range.resDb, 0.01f)
    }

    /**
     * ch1 failure (UAC2 PER_CHANNEL) → HVC_DEGENERATE.
     *
     * First-channel failure degrades as today — no fallback when ch1 is unavailable.
     */
    @Test
    fun `UAC2 PER_CHANNEL ch1 query failure — HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },  // all fail
        )

        assertEquals(HvcCapability.HVC_DEGENERATE, classifier.classify())
        assertNull("resolvedRange must be null on ch1 failure", classifier.resolvedRange)
    }

    // =========================================================================
    // Intersection tests — UAC2 BOTH path
    // =========================================================================

    /**
     * BOTH capability (master + per-channel): dispatch writes ch1 + ch2, so the
     * classifier must query ch1 and ch2 and store the intersection.
     *
     * Pre-G2 bug: BOTH queried master (0x00). After fix: BOTH queries ch1+ch2.
     * Proof: ch0 response is never used; only ch1/ch2 responses matter.
     */
    @Test
    fun `UAC2 BOTH queries ch1 and ch2 not master — intersection stored`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val ch1Response = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)
        val ch2Response = buildGetRangeResponse(rawMin = -10240, rawMax = 0, rawRes = 256)

        var masterQueried = false
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                val channelSelector = wValue and 0xFF
                when (channelSelector) {
                    0x00 -> { masterQueried = true; -1 }  // master must not be queried
                    0x01 -> { val r = ch1Response; val c = minOf(r.size, length); r.copyInto(buf, 0, 0, c); c }
                    0x02 -> { val r = ch2Response; val c = minOf(r.size, length); r.copyInto(buf, 0, 0, c); c }
                    else -> -1
                }
            },
        )

        val verdict = classifier.classify()
        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, verdict)
        assertNotNull("resolvedRange must be set", classifier.resolvedRange)

        // Intersection: floor = max(-60, -40) = -40dB; ceiling = min(0, 0) = 0dB
        val range = classifier.resolvedRange!!
        assertEquals(-40.0f, range.usableMinDb, 0.01f)
        assertEquals(0.0f, range.maxDb, 0.01f)

        // Master must never have been queried
        assertFalse("BOTH must not query master channel 0x00", masterQueried)
    }

    // =========================================================================
    // Master path — unchanged behavior (ch0 only)
    // =========================================================================

    /**
     * MASTER capability (UAC2): queries ch0 only. Range stored is the master range.
     * Verifies that the pre-G2 master path is not regressed.
     */
    @Test
    fun `UAC2 MASTER queries ch0 only — master range stored unchanged`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val masterResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        var ch1Queried = false; var ch2Queried = false
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                val channelSelector = wValue and 0xFF
                when (channelSelector) {
                    0x01 -> { ch1Queried = true; -1 }
                    0x02 -> { ch2Queried = true; -1 }
                    else -> {  // ch0 = master
                        val copyLen = minOf(masterResponse.size, length)
                        masterResponse.copyInto(buf, 0, 0, copyLen)
                        copyLen
                    }
                }
            },
        )

        val verdict = classifier.classify()
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, verdict)

        val range = classifier.resolvedRange
        assertNotNull(range)
        requireNotNull(range)
        assertEquals(-60.0f, range.usableMinDb, 0.01f)
        assertEquals(0.0f, range.maxDb, 0.01f)
        assertEquals(1.0f, range.resDb, 0.01f)

        assertFalse("MASTER must not query ch1", ch1Queried)
        assertFalse("MASTER must not query ch2", ch2Queried)
    }

    // =========================================================================
    // UAC1 intersection path
    // =========================================================================

    /**
     * UAC1 PER_CHANNEL asymmetric ranges: intersection stored via GET_MIN/MAX/RES sequences.
     *
     * ch1: min=-60dB (-15360), max=0, res=256 (1dB)
     * ch2: min=-30dB (-7680), max=0, res=512 (2dB)
     * Intersection: min=-30dB, max=0dB, res=2dB
     */
    @Test
    fun `UAC1 PER_CHANNEL asymmetric ranges — resolvedRange is intersection`() {
        // UAC1 FU: master absent (byte0=0x00), ch1=Volume (0x02), ch2=Volume (0x02)
        val fuDescriptor = buildUac1Fu(
            unitId = 5, sourceId = 2,
            channelByte0s = listOf(0x00, 0x02, 0x02),
        )
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // ch1 responses:  MIN=-15360, MAX=0, RES=256
        val ch1Min = buildQ78Response(-15360)
        val ch1Max = buildQ78Response(0)
        val ch1Res = buildQ78Response(256)
        // ch2 responses:  MIN=-7680, MAX=0, RES=512
        val ch2Min = buildQ78Response(-7680)
        val ch2Max = buildQ78Response(0)
        val ch2Res = buildQ78Response(512)

        // Track which channel + request is being served.
        // The classifier issues: ch1 GET_MIN, ch1 GET_MAX, ch1 GET_RES, ch2 GET_MIN, ch2 GET_MAX, ch2 GET_RES
        // wValue encodes (VOLUME_CS << 8) | channelSelector; channel = wValue & 0xFF
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0100,  // UAC1
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, bRequest, wValue, _, buf, length, _ ->
                val ch = wValue and 0xFF
                val response = when {
                    ch == 0x01 && bRequest == 0x82 -> ch1Min
                    ch == 0x01 && bRequest == 0x83 -> ch1Max
                    ch == 0x01 && bRequest == 0x84 -> ch1Res
                    ch == 0x02 && bRequest == 0x82 -> ch2Min
                    ch == 0x02 && bRequest == 0x83 -> ch2Max
                    ch == 0x02 && bRequest == 0x84 -> ch2Res
                    else -> null
                } ?: return@HvcClassifier -1

                val copyLen = minOf(response.size, length)
                response.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        val verdict = classifier.classify()
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, verdict)

        val range = classifier.resolvedRange
        assertNotNull(range)
        requireNotNull(range)

        // Intersection: floor = max(-60, -30) = -30dB = -7680/256
        assertEquals(-30.0f, range.usableMinDb, 0.01f)
        assertEquals(0.0f, range.maxDb, 0.01f)
        // Coarser step: max(256, 512)/256 = 2dB
        assertEquals(2.0f, range.resDb, 0.01f)
    }

    // =========================================================================
    // BOTH + ch1 failure → master fallback (FIX 1 proof tests)
    // =========================================================================

    /**
     * BOTH DAC: ch1 (0x01) GET RANGE STALLs, but master (0x00) GET RANGE answers a valid
     * range. Must classify HVC_CAPABLE_BOTH (NOT degenerate) and [resolvedRange] must equal
     * the master range.
     *
     * Pre-G2 regression: this cohort would have been served correctly (master queried).
     * G2 broke it by querying ch1 first with no fallback. FIX 1 restores it.
     */
    @Test
    fun `UAC2 BOTH ch1 stalls master answers — classifies BOTH with master range`() {
        // BOTH FU: master bit-pair=3, ch1 bit-pair=3, ch2 bit-pair=3
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // Master response: min=-60dB (-15360), max=0, res=256 (1dB)
        val masterResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                val channelSelector = wValue and 0xFF
                when (channelSelector) {
                    0x01 -> -1  // ch1 STALLs
                    0x02 -> -1  // ch2 not reached in this path
                    0x00 -> {   // master answers
                        val copyLen = minOf(masterResponse.size, length)
                        masterResponse.copyInto(buf, 0, 0, copyLen)
                        copyLen
                    }
                    else -> -1
                }
            },
        )

        val verdict = classifier.classify()
        assertEquals(
            "BOTH DAC with stalling ch1 but answering master must not regress to HVC_DEGENERATE",
            HvcCapability.HVC_CAPABLE_BOTH, verdict,
        )

        val range = classifier.resolvedRange
        assertNotNull("resolvedRange must be set from master fallback", range)
        requireNotNull(range)
        assertEquals("master fallback usableMinDb", -60.0f, range.usableMinDb, 0.01f)
        assertEquals("master fallback maxDb", 0.0f, range.maxDb, 0.01f)
        assertEquals("master fallback resDb", 1.0f, range.resDb, 0.01f)
    }

    /**
     * BOTH DAC: both ch1 (0x01) AND master (0x00) fail — must classify HVC_DEGENERATE.
     *
     * Confirms the double-failure degrade path introduced by FIX 1.
     */
    @Test
    fun `UAC2 BOTH ch1 and master both fail — HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },  // all fail
        )

        assertEquals(
            "BOTH DAC with all channel queries failing must classify HVC_DEGENERATE",
            HvcCapability.HVC_DEGENERATE, classifier.classify(),
        )
        assertNull("resolvedRange must be null on double failure", classifier.resolvedRange)
    }

    /**
     * PER_CHANNEL DAC: ch1 (0x01) fails — must NOT get the master fallback and must
     * classify HVC_DEGENERATE. The master fallback is a BOTH-only rescue.
     *
     * Confirms FIX 1 does not accidentally widen the fallback to PER_CHANNEL.
     */
    @Test
    fun `UAC2 PER_CHANNEL ch1 failure — no master fallback HVC_DEGENERATE`() {
        // PER_CHANNEL FU: master bit-pair=0 (absent), ch1 bit-pair=3, ch2 bit-pair=3
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        var masterQueried = false
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, _, _, _ ->
                val channelSelector = wValue and 0xFF
                if (channelSelector == 0x00) masterQueried = true
                -1  // all fail
            },
        )

        assertEquals(
            "PER_CHANNEL ch1 failure must classify HVC_DEGENERATE (no master fallback)",
            HvcCapability.HVC_DEGENERATE, classifier.classify(),
        )
        assertNull("resolvedRange must be null", classifier.resolvedRange)
        assertFalse("PER_CHANNEL must never attempt master fallback query", masterQueried)
    }

    /**
     * UAC1 PER_CHANNEL ch2 failure: falls back to ch1 range, not HVC_DEGENERATE.
     */
    @Test
    fun `UAC1 PER_CHANNEL ch2 failure — falls back to ch1 range not degenerate`() {
        val fuDescriptor = buildUac1Fu(
            unitId = 5, sourceId = 2,
            channelByte0s = listOf(0x00, 0x02, 0x02),
        )
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val ch1Min = buildQ78Response(-15360)
        val ch1Max = buildQ78Response(0)
        val ch1Res = buildQ78Response(256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0100,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, bRequest, wValue, _, buf, length, _ ->
                val ch = wValue and 0xFF
                if (ch == 0x02) return@HvcClassifier -1  // ch2 always fails

                val response = when (bRequest) {
                    0x82 -> ch1Min
                    0x83 -> ch1Max
                    0x84 -> ch1Res
                    else -> return@HvcClassifier -1
                }
                val copyLen = minOf(response.size, length)
                response.copyInto(buf, 0, 0, copyLen)
                copyLen
            },
        )

        val verdict = classifier.classify()
        assertEquals(
            "ch2 failure must not regress to HVC_DEGENERATE",
            HvcCapability.HVC_CAPABLE_PER_CHANNEL, verdict,
        )

        val range = classifier.resolvedRange
        assertNotNull(range)
        requireNotNull(range)
        assertEquals(-60.0f, range.usableMinDb, 0.01f)
        assertEquals(0.0f, range.maxDb, 0.01f)
        assertEquals(1.0f, range.resDb, 0.01f)
    }
}
