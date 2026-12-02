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

import com.voxmachinaaudio.player.engine.usb.AcFunnel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3a path-level proof for [HvcClassifier.witnessIncomplete] — the tri-state witness-completion
 * projection (Rite of the Measured Step — G3a, INV-14/15).
 *
 * Law XIV compliance: covers entrypoint → changed branch → boundary effect for every case that
 * pins the semantic boundary: *fallback-eligible = transport-level incompletion only; a
 * parsed-and-rejected response is a completed witness of degeneracy.*
 *
 * Uses the same descriptor-builder and transfer-stubbing idiom as [HvcClassifierTest] /
 * [HvcClassifierRangeIntersectionTest]. Pure-JVM. No Android types. No MockK / Robolectric.
 *
 * Cases covered:
 * - negative `controlTransfer` return → TRANSFER_FAILED → witnessIncomplete true, verdict
 *   HVC_DEGENERATE (unchanged from pre-G3a).
 * - short (but non-negative) response → TRANSFER_FAILED → witnessIncomplete true.
 * - well-formed-but-degenerate triplet (wMIN==wMAX) → RESPONSE_REJECTED → witnessIncomplete
 *   FALSE, verdict HVC_DEGENERATE.
 * - valid triplet → WITNESSED → witnessIncomplete false, verdict usable.
 * - claimInterface failure → witnessIncomplete true, verdict HVC_DEGENERATE.
 * - descriptor-structural early exits (no OT, no FU, no Volume Control bits) →
 *   witnessIncomplete false (never touches the transport at all).
 * - BOTH ch1-TransferFailed + master-Witnessed → witnessIncomplete false (completed via
 *   the master fallback).
 * - BOTH ch1-TransferFailed + master-TransferFailed → witnessIncomplete true.
 * - PER_CHANNEL ch2-TransferFailed (ch1 witnessed) → witnessIncomplete false (ch1 already a
 *   completed witness; ch2's own failure does not taint the returned verdict).
 */
class HvcClassifierWitnessIncompleteTest {

    // =========================================================================
    // Descriptor builder utilities (mirrors HvcClassifierTest idiom)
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
    // MASTER path — the four core tri-state outcomes
    // =========================================================================

    /**
     * Negative `controlTransfer` return (e.g. stale connection / genuine STALL — Android's API
     * cannot distinguish the two) → TRANSFER_FAILED → witnessIncomplete TRUE, verdict
     * HVC_DEGENERATE (unchanged from pre-G3a).
     */
    @Test
    fun `MASTER negative controlTransfer — witnessIncomplete true, verdict HVC_DEGENERATE unchanged`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertTrue("negative controlTransfer must be fallback-eligible (INV-15)",
            classifier.witnessIncomplete)
    }

    /**
     * Short (but non-negative) response — fewer than the 8-byte minimum for a UAC2 GET RANGE
     * header+triplet — → TRANSFER_FAILED → witnessIncomplete TRUE, verdict HVC_DEGENERATE.
     */
    @Test
    fun `MASTER short response — witnessIncomplete true, verdict HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            // Returns 4 — a non-negative but incomplete response (< 8-byte minimum).
            controlTransferFn           = { _, _, _, _, _, _, _ -> 4 },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertTrue("a short but non-negative response is still a transport failure (INV-15)",
            classifier.witnessIncomplete)
    }

    /**
     * Well-formed-but-degenerate triplet (wMIN == wMAX, a complete 8-byte response) →
     * RESPONSE_REJECTED → witnessIncomplete FALSE, verdict HVC_DEGENERATE. A parsed-and-rejected
     * response is a completed witness of degeneracy, never fallback-eligible.
     */
    @Test
    fun `MASTER well-formed degenerate triplet — witnessIncomplete FALSE, verdict HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // wMIN == wMAX (-30dB both) — fromRaw's zero-span rejection.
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

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertFalse("a completed rejection is NOT fallback-eligible (INV-15)",
            classifier.witnessIncomplete)
    }

    /**
     * Valid triplet → WITNESSED → witnessIncomplete false, verdict usable.
     */
    @Test
    fun `MASTER valid triplet — witnessIncomplete false, verdict usable`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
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
        assertTrue(verdict.isUsable)
        assertFalse("a successful witness is not fallback-eligible", classifier.witnessIncomplete)
    }

    /**
     * claimInterface failure → witnessIncomplete TRUE, verdict HVC_DEGENERATE. The
     * interrogation never began — a transport-level incompletion by construction.
     */
    @Test
    fun `claimInterface failure — witnessIncomplete true, verdict HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        var transferCalled = false
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> transferCalled = true; 0 },
            claimInterfaceFn            = { _, _ -> false },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertTrue("claim failure must be fallback-eligible (INV-15)", classifier.witnessIncomplete)
        assertFalse("no transfer should fire when claim fails", transferCalled)
    }

    // =========================================================================
    // Descriptor-structural early exits — always completed (never fallback-eligible)
    // =========================================================================

    /**
     * No FU on playback path (structural, parses static bytes only) → HVC_ABSENT,
     * witnessIncomplete FALSE. Descriptor-structural verdicts cannot flake.
     */
    @Test
    fun `no FU on playback path — witnessIncomplete false`() {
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
        assertFalse("descriptor-structural exit is always a completed witness",
            classifier.witnessIncomplete)
    }

    /**
     * No Volume Control bits set on the resolved FU (structural) → HVC_ABSENT,
     * witnessIncomplete FALSE.
     */
    @Test
    fun `no Volume Control bits — witnessIncomplete false`() {
        // FU with all-zero bit-pairs: no Volume Control anywhere.
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_ABSENT, verdict)
        assertFalse(classifier.witnessIncomplete)
    }

    // =========================================================================
    // BOTH master-fallback path — witnessIncomplete tracks the RETURNED verdict's
    // own completion, not every channel probed along the way
    // =========================================================================

    /**
     * BOTH: ch1 TransferFailed, master Witnessed → the master fallback rescues the verdict.
     * The RETURNED verdict rests on a completed witness (master), so witnessIncomplete is
     * FALSE even though ch1 itself transport-failed.
     */
    @Test
    fun `BOTH ch1 TransferFailed master Witnessed — witnessIncomplete false via master rescue`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val masterResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                when (wValue and 0xFF) {
                    0x01 -> -1  // ch1 transport failure
                    0x02 -> -1  // ch2 not reached
                    else -> {   // master (0x00) witnessed
                        val c = minOf(masterResponse.size, length)
                        masterResponse.copyInto(buf, 0, 0, c)
                        c
                    }
                }
            },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, verdict)
        assertFalse("master rescue is itself a completed witness — the returned verdict governs",
            classifier.witnessIncomplete)
    }

    /**
     * BOTH: ch1 TransferFailed AND master TransferFailed → both routes are transport
     * failures → witnessIncomplete TRUE.
     */
    @Test
    fun `BOTH ch1 and master both TransferFailed — witnessIncomplete true`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertTrue("both transport routes failing must be fallback-eligible",
            classifier.witnessIncomplete)
    }

    /**
     * BOTH: ch1 ResponseRejected (well-formed but degenerate), NOT a transport failure → the
     * master-fallback rescue still fires (mirrors the TransferFailed branch's routing), and
     * since ch1's OWN failure was a completed rejection (not a transport failure), a
     * subsequent master Witnessed still yields witnessIncomplete FALSE.
     */
    @Test
    fun `BOTH ch1 ResponseRejected master Witnessed — witnessIncomplete false`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // ch1: well-formed but degenerate (wMIN == wMAX) — a completed rejection.
        val ch1Rejected = buildGetRangeResponse(rawMin = 0, rawMax = 0, rawRes = 256)
        val masterResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                when (wValue and 0xFF) {
                    0x01 -> {
                        val c = minOf(ch1Rejected.size, length)
                        ch1Rejected.copyInto(buf, 0, 0, c)
                        c
                    }
                    0x02 -> -1  // ch2 not reached
                    else -> {   // master (0x00) witnessed
                        val c = minOf(masterResponse.size, length)
                        masterResponse.copyInto(buf, 0, 0, c)
                        c
                    }
                }
            },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_CAPABLE_BOTH, verdict)
        assertFalse(classifier.witnessIncomplete)
    }

    /**
     * BOTH: ch1 TransferFailed (transport-level, not a rejection) → the master-fallback
     * rescue query fires ([HvcClassifier.queryMasterFallbackForBoth]), and the MASTER response
     * itself is well-formed but degenerate (wMIN == wMAX) → RESPONSE_REJECTED. This is a
     * completed witness of degeneracy at the master query — never fallback-eligible, even
     * though the route that reached it (ch1) was itself a transport failure. Asserts
     * HVC_DEGENERATE + witnessIncomplete == FALSE (Logis P2 — the missing case at
     * `queryMasterFallbackForBoth`'s ResponseRejected branch).
     */
    @Test
    fun `BOTH ch1 TransferFailed master ResponseRejected — HVC_DEGENERATE witnessIncomplete false`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // Master: well-formed but degenerate (wMIN == wMAX) — a completed rejection at the
        // master-fallback query itself, per queryMasterFallbackForBoth's ResponseRejected arm.
        val masterRejected = buildGetRangeResponse(rawMin = 0, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                when (wValue and 0xFF) {
                    0x01 -> -1  // ch1 transport failure (TransferFailed, routes to master rescue)
                    0x02 -> -1  // ch2 not reached
                    else -> {   // master (0x00) — well-formed but rejected
                        val c = minOf(masterRejected.size, length)
                        masterRejected.copyInto(buf, 0, 0, c)
                        c
                    }
                }
            },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertFalse("master ResponseRejected is a completed witness — not fallback-eligible " +
            "even though the route to it (ch1) transport-failed",
            classifier.witnessIncomplete)
    }

    // =========================================================================
    // PER_CHANNEL ch2 outcome does not taint a ch1-completed verdict
    // =========================================================================

    /**
     * PER_CHANNEL: ch1 Witnessed, ch2 TransferFailed → falls back to ch1's range (existing
     * pinned behavior), and since ch1 IS a completed witness, witnessIncomplete stays FALSE —
     * INV-15 governs the RETURNED verdict, not every channel probed along the way.
     */
    @Test
    fun `PER_CHANNEL ch1 Witnessed ch2 TransferFailed — witnessIncomplete false`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val ch1Response = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, wValue, _, buf, length, _ ->
                if ((wValue and 0xFF) == 0x01) {
                    val c = minOf(ch1Response.size, length)
                    ch1Response.copyInto(buf, 0, 0, c)
                    c
                } else {
                    -1  // ch2 transport failure
                }
            },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, verdict)
        assertFalse("ch1's completed witness governs; ch2's own failure does not taint it",
            classifier.witnessIncomplete)
    }

    /**
     * PER_CHANNEL: ch1 TransferFailed → no master to fall back to → HVC_DEGENERATE,
     * witnessIncomplete TRUE.
     */
    @Test
    fun `PER_CHANNEL ch1 TransferFailed — witnessIncomplete true, HVC_DEGENERATE`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, _, _, _ -> -1 },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertTrue(classifier.witnessIncomplete)
    }

    // =========================================================================
    // UAC1 path — short/negative mid-sequence transfer is TransferFailed
    // =========================================================================

    /**
     * UAC1 GET_RES returns -1 mid-sequence (GET_MIN and GET_MAX succeeded) →
     * TransferFailed → witnessIncomplete TRUE, verdict HVC_DEGENERATE.
     */
    @Test
    fun `UAC1 GET_RES transfer failure mid-sequence — witnessIncomplete true`() {
        val fuDescriptor = buildUac1Fu(
            unitId = 5, sourceId = 2,
            channelByte0s = listOf(0x02, 0x00),
        )
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0100,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, bRequest, _, _, buf, length, _ ->
                when (bRequest) {
                    0x82 -> {
                        val resp = buildQ78Response(-15360)
                        val c = minOf(resp.size, length); resp.copyInto(buf, 0, 0, c); c
                    }
                    0x83 -> {
                        val resp = buildQ78Response(0)
                        val c = minOf(resp.size, length); resp.copyInto(buf, 0, 0, c); c
                    }
                    0x84 -> -1
                    else -> -1
                }
            },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertTrue(classifier.witnessIncomplete)
    }

    /**
     * UAC1 well-formed-but-degenerate triplet (wMIN == wMAX) → RESPONSE_REJECTED →
     * witnessIncomplete FALSE, verdict HVC_DEGENERATE.
     */
    @Test
    fun `UAC1 well-formed degenerate triplet — witnessIncomplete false`() {
        val fuDescriptor = buildUac1Fu(
            unitId = 5, sourceId = 2,
            channelByte0s = listOf(0x02, 0x00),
        )
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0100,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, bRequest, _, _, buf, length, _ ->
                val value = when (bRequest) {
                    0x82 -> 0     // GET_MIN
                    0x83 -> 0     // GET_MAX == GET_MIN — zero-span degenerate
                    0x84 -> 256   // GET_RES
                    else -> return@HvcClassifier -1
                }
                val resp = buildQ78Response(value)
                val c = minOf(resp.size, length); resp.copyInto(buf, 0, 0, c); c
            },
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertFalse("a complete UAC1 triplet that fromRaw rejects is a completed witness",
            classifier.witnessIncomplete)
    }

    // =========================================================================
    // AC-funnel unavailability at the range-validation bracket — Rite of the
    // Undivided Claim, G4 (witness-truth fix). Funnel unavailability (timeout /
    // executor rejection) is a transport-level incompletion, NOT a device verdict:
    // the interrogation never reached the wire, so the resulting HVC_DEGENERATE must
    // be fallback-eligible (witnessIncomplete == true), never persisted as an
    // authoritative live witness. This is the fifth funnel family — the four Uac2
    // pre-open sites received the analogous diagnostic-truth flag in G2.
    //
    // Regression pin: before G4 the funnel's `onUnavailable = { false }` returned a
    // bare false with witnessIncomplete still false, so DescriptorScanner's
    // witness-completed arm persisted the DEGENERATE as authoritative — a
    // false-authoritative witness where the truth was "never interrogated."
    // =========================================================================

    /** An AcFunnel that is always unavailable — fires [onUnavailable] without ever running the
     *  block (models a funnel-wait timeout or a torn-down executor). */
    private val unavailableFunnel = object : AcFunnel {
        override fun <T> run(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T = onUnavailable()
    }

    /** An AcFunnel that runs the block on a DIFFERENT thread, blocking for the result — the
     *  faithful shape of the production single-thread actor executor. */
    private val crossThreadFunnel = object : AcFunnel {
        override fun <T> run(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T {
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "hvc-test-ac-thread")
            }
            try {
                return executor.submit(java.util.concurrent.Callable { block() }).get()
            } finally {
                executor.shutdown()
            }
        }
    }

    /**
     * G4 site-(a) pin: HvcClassifier invokes its injected [logFn] from INSIDE the
     * `runOnAcFn` bracket — on the actor thread in production. DescriptorScanner (at its
     * `HvcClassifier.from` call) captures the scan log sink by reference and passes
     * `logFn = { hvcLogSink?.add(it) }`, so the lines survive the thread hop. This test
     * mirrors that: a by-reference sink logFn + a genuinely cross-thread funnel. The
     * range-validation lines, emitted on "hvc-test-ac-thread", must still reach the sink —
     * the pre-G4 wiring (`{ currentLogLines.get()?.add(it) }`) would drop them.
     */
    @Test
    fun `logFn lines reach a by-reference sink even when the funnel runs validateVolumeRange cross-thread`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)
        val rangeResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 307)

        val captured = mutableListOf<String>()
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                val c = minOf(rangeResponse.size, length); rangeResponse.copyInto(buf, 0, 0, c); c
            },
            logFn                       = { line -> captured.add(line) },
            runOnAcFn                   = crossThreadFunnel,
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, verdict)
        assertTrue(
            "range-validation log lines emitted on the funnel thread must reach the by-ref " +
                "sink; got: $captured",
            captured.any { it.contains("validateVolumeRange: claimInterface") },
        )
    }

    @Test
    fun `range-validation AC-funnel unavailable — witnessIncomplete true, HVC_DEGENERATE, no transfer`() {
        val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0))
        val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        var transferCalled = false
        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            // A cooperative transfer — proving the DEGENERATE comes from funnel
            // unavailability, not from the device: if the block ran it would witness a
            // usable range. It must NOT run.
            controlTransferFn           = { _, _, _, _, buf, length, _ ->
                transferCalled = true
                val resp = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 307)
                val c = minOf(resp.size, length); resp.copyInto(buf, 0, 0, c); c
            },
            runOnAcFn                   = unavailableFunnel,
        )

        val verdict = classifier.classify()

        assertEquals(HvcCapability.HVC_DEGENERATE, verdict)
        assertTrue("AC-funnel unavailability is transport-level incompletion — must be " +
            "fallback-eligible (INV-15), never persisted as authoritative",
            classifier.witnessIncomplete)
        assertFalse("the range block must be skipped when the funnel is unavailable — " +
            "no transfer should fire", transferCalled)
    }
}
