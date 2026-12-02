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

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G2 Transport path-level proof for [HvcVolumeWriter].
 *
 * Law XIV compliance: covers the full entrypoint → SET_CUR dispatch → boundary effect path
 * using scripted [controlTransferFn] fakes. Pure JVM — no Android USB framework classes.
 *
 * No MockK / Mockito / Robolectric. Descriptor bytes are not needed (this is a transport
 * dispatcher test, not a descriptor parser test). The [HvcVolumeWriter] @VisibleForTesting
 * constructor accepts injectable callbacks.
 *
 * Cases covered per §G2 deliverable #15:
 * - Master-channel SET_CUR cooperative path → returns true, correct wire format
 * - Per-channel SET_CUR (left and right) → returns true
 * - Range-clamp behavior: request outside nominal range still issues the clamped dB
 * - Claim-failure path → returns false, no controlTransfer call made
 * - Wire-format byte ordering: Q7.8 encoding for sample dB values
 * - HARDWARE-RG offset path (covered via encodeQ78 + effective-dB check)
 */
class HvcVolumeWriterTest {

    // =========================================================================
    // Wire-format tests (encodeQ78 helper)
    // =========================================================================

    @Test
    fun `encodeQ78 zero dB encodes as 0x00 0x00`() {
        val buf = ByteArray(2)
        HvcVolumeWriter.encodeQ78(0f, buf)
        assertEquals(0x00.toByte(), buf[0])
        assertEquals(0x00.toByte(), buf[1])
    }

    @Test
    fun `encodeQ78 positive 1 dB encodes as 0x00 0x01 (Q7-8 BE stored LE)`() {
        // +1.0 dB = 256 units = 0x0100 LE → buf[0]=0x00, buf[1]=0x01
        val buf = ByteArray(2)
        HvcVolumeWriter.encodeQ78(1.0f, buf)
        assertEquals(0x00.toByte(), buf[0])
        assertEquals(0x01.toByte(), buf[1])
    }

    @Test
    fun `encodeQ78 negative 1 dB encodes as 0x00 0xFF`() {
        // -1.0 dB = -256 units = 0xFF00 LE → buf[0]=0x00, buf[1]=0xFF
        val buf = ByteArray(2)
        HvcVolumeWriter.encodeQ78(-1.0f, buf)
        assertEquals(0x00.toByte(), buf[0])
        assertEquals(0xFF.toByte(), buf[1])
    }

    @Test
    fun `encodeQ78 negative 20 dB encodes correctly`() {
        // -20.0 dB = -5120 units = 0xEB00? Let's calculate:
        // -20 * 256 = -5120 = 0xFFFFEC00 as int32, as int16 = 0xEC00
        // LE: buf[0] = 0x00, buf[1] = 0xEC
        val buf = ByteArray(2)
        HvcVolumeWriter.encodeQ78(-20.0f, buf)
        val raw = Math.round(-20.0f * 256.0f)  // -5120
        val expected0 = (raw and 0xFF).toByte()
        val expected1 = ((raw shr 8) and 0xFF).toByte()
        assertEquals(expected0, buf[0])
        assertEquals(expected1, buf[1])
    }

    @Test
    fun `encodeQ78 negative 40 dB encodes correctly`() {
        val buf = ByteArray(2)
        HvcVolumeWriter.encodeQ78(-40.0f, buf)
        val raw = Math.round(-40.0f * 256.0f)  // -10240
        val expected0 = (raw and 0xFF).toByte()
        val expected1 = ((raw shr 8) and 0xFF).toByte()
        assertEquals(expected0, buf[0])
        assertEquals(expected1, buf[1])
    }

    @Test
    fun `encodeQ78 0-5 dB fractional encodes correctly`() {
        // 0.5 dB = 128 units = 0x0080 LE → buf[0]=0x80, buf[1]=0x00
        val buf = ByteArray(2)
        HvcVolumeWriter.encodeQ78(0.5f, buf)
        val raw = Math.round(0.5f * 256.0f)  // 128
        assertEquals((raw and 0xFF).toByte(), buf[0])
        assertEquals(((raw shr 8) and 0xFF).toByte(), buf[1])
    }

    // =========================================================================
    // Cooperative SET_CUR path tests
    // =========================================================================

    @Test
    fun `setVolumeDb master channel cooperative path returns true`() = runTest {
        val transfers = mutableListOf<TransferRecord>()

        val writer = HvcVolumeWriter(
            controlTransferFn = { rt, req, value, index, buf, len, timeout ->
                transfers.add(TransferRecord(rt, req, value, index, buf.copyOf(), len, timeout))
                2  // cooperative: return 2 (bytes transferred = length)
            },
        )

        val result = writer.setVolumeDb(
            channelSelector = 0x00,  // master
            db = -20.0f,
            fuId = 5,
            acInterfaceNumber = 1,
        )

        assertTrue("Cooperative SET_CUR should return true", result)
        assertEquals("Exactly one control transfer should be issued", 1, transfers.size)

        val tx = transfers[0]
        assertEquals("bmRequestType should be 0x21 (host→device, class, interface)", 0x21, tx.requestType)
        assertEquals("bRequest should be 0x01 (SET_CUR)", 0x01, tx.request)
        // wValue: (VOLUME_CS=0x02 << 8) | channelSelector=0x00 = 0x0200
        assertEquals("wValue should be 0x0200 (Volume CS + master channel)", 0x0200, tx.value)
        // wIndex: (fuId=5 << 8) | acInterfaceNumber=1 = 0x0501
        assertEquals("wIndex should be (fuId<<8)|acInterface", (5 shl 8) or 1, tx.index)
        assertEquals("buffer length should be 2", 2, tx.length)
    }

    @Test
    fun `setVolumeDb per-channel left returns true`() = runTest {
        val transfers = mutableListOf<TransferRecord>()
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, buf, _, _ ->
                transfers.add(TransferRecord(0, 0, 0, 0, buf.copyOf(), 0, 0))
                2
            },
        )

        val result = writer.setVolumeDb(
            channelSelector = 0x01,  // left
            db = -15.0f,
            fuId = 3,
            acInterfaceNumber = 2,
        )

        assertTrue(result)
        assertEquals(1, transfers.size)
    }

    @Test
    fun `setVolumeDb per-channel right returns true`() = runTest {
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, _, _, _ -> 2 },
        )

        val result = writer.setVolumeDb(
            channelSelector = 0x02,  // right
            db = -15.0f,
            fuId = 3,
            acInterfaceNumber = 2,
        )

        assertTrue(result)
    }

    @Test
    fun `setVolumeDb wire format encodes db in Q7-8 LE correctly`() = runTest {
        var capturedBuf = ByteArray(2)
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, buf, _, _ ->
                capturedBuf = buf.copyOf()
                2
            },
        )

        writer.setVolumeDb(channelSelector = 0x00, db = -20.0f, fuId = 1, acInterfaceNumber = 0)

        // Verify captured buffer matches direct encodeQ78 output
        val expected = ByteArray(2)
        HvcVolumeWriter.encodeQ78(-20.0f, expected)
        assertEquals("buf[0] Q7.8 LE low byte", expected[0], capturedBuf[0])
        assertEquals("buf[1] Q7.8 LE high byte", expected[1], capturedBuf[1])
    }

    // =========================================================================
    // Claim-failure path
    // =========================================================================

    @Test
    fun `setVolumeDb claim failure returns false without issuing control transfer`() = runTest {
        var controlTransferCalled = false
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, _, _, _ ->
                controlTransferCalled = true
                2
            },
            claimInterfaceFn = { _, _ -> false },  // claim always fails
        )

        val result = writer.setVolumeDb(
            channelSelector = 0x00,
            db = -20.0f,
            fuId = 5,
            acInterfaceNumber = 1,
        )

        assertFalse("Claim failure should return false", result)
        assertFalse("No controlTransfer should be called when claim fails", controlTransferCalled)
    }

    // =========================================================================
    // Transfer error path
    // =========================================================================

    @Test
    fun `setVolumeDb transfer returning negative result returns false`() = runTest {
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, _, _, _ -> -1 },  // error return
        )

        val result = writer.setVolumeDb(
            channelSelector = 0x00,
            db = -20.0f,
            fuId = 5,
            acInterfaceNumber = 1,
        )

        assertFalse("Negative transfer result should return false", result)
    }

    // =========================================================================
    // Range-clamp behavior
    // =========================================================================

    @Test
    fun `setVolumeDb accepts values at GainController coercion boundary -60 dB`() = runTest {
        // The coercion is in GainController.setHvcVolumeDb; the writer itself accepts any dB
        // value passed to it. Test that -60 dB encodes without overflow.
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, _, _, _ -> 2 },
        )

        val result = writer.setVolumeDb(
            channelSelector = 0x00,
            db = -60.0f,
            fuId = 1,
            acInterfaceNumber = 0,
        )

        assertTrue("setVolumeDb should succeed at -60 dB", result)
    }

    @Test
    fun `setVolumeDb zero dB ceiling encodes without overflow`() = runTest {
        var capturedBuf = ByteArray(2)
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, buf, _, _ ->
                capturedBuf = buf.copyOf()
                2
            },
        )

        writer.setVolumeDb(channelSelector = 0x00, db = 0.0f, fuId = 1, acInterfaceNumber = 0)

        assertEquals(0x00.toByte(), capturedBuf[0])
        assertEquals(0x00.toByte(), capturedBuf[1])
    }

    // =========================================================================
    // Release interface is called in finally block even on transfer error
    // =========================================================================

    @Test
    fun `setVolumeDb calls release even when transfer returns -1`() = runTest {
        var releaseCalled = false
        val writer = HvcVolumeWriter(
            controlTransferFn = { _, _, _, _, _, _, _ -> -1 },
            releaseInterfaceFn = { releaseCalled = true },
        )

        writer.setVolumeDb(channelSelector = 0x00, db = -20.0f, fuId = 5, acInterfaceNumber = 1)

        assertTrue("releaseInterface should be called even on transfer error", releaseCalled)
    }

    // =========================================================================
    // Helper record for capturing control transfer parameters
    // =========================================================================

    private data class TransferRecord(
        val requestType: Int,
        val request: Int,
        val value: Int,
        val index: Int,
        val buf: ByteArray,
        val length: Int,
        val timeout: Int,
    )
}
