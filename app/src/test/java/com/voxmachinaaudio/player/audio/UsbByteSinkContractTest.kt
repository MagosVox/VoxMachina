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
import org.junit.Assert.fail
import org.junit.Test

/**
 * Contract tests for the UsbByteSink boundary.
 *
 * These prove the Kotlin-side invariants without a real USB device:
 *   - StreamSpec validation on open
 *   - Frame-law enforcement on write
 *   - Diagnostics initialize truthfully
 *   - Counters advance correctly
 *
 * Uses a [FakeUsbByteSink] that enforces the same rules as
 * [NativeUsbByteSink] but without JNI.
 */
class UsbByteSinkContractTest {

    /** Reproduces NativeUsbByteSink's validation and counting without JNI. */
    private class FakeUsbByteSink : UsbByteSink {
        private var isOpen = false
        private var bytesPerFrame = 0
        private var totalBytesWritten = 0L
        private var totalFramesWritten = 0L
        private var writeCount = 0L

        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {
            check(!isOpen) { "Transport is already open." }
            require(streamSpec.payloadFormat == PayloadFormat.S24_3LE) {
                "Unsupported payload format: ${streamSpec.payloadFormat}."
            }
            require(streamSpec.subslotSize == 3) {
                "Unsupported subslot size: ${streamSpec.subslotSize}."
            }
            require(streamSpec.channelCount == 2) {
                "Unsupported channel count: ${streamSpec.channelCount}."
            }

            bytesPerFrame = FrameMath.bytesPerFrame(streamSpec.channelCount, streamSpec.subslotSize)
            totalBytesWritten = 0L
            totalFramesWritten = 0L
            writeCount = 0L
            isOpen = true
        }

        override fun notifySetCurResult(succeeded: Boolean) {
            // No-op in test fake — diagnostics-only method
        }

        override fun write(buffer: PackedAudioBuffer) {
            check(isOpen) { "Transport is not open." }
            require(buffer.bytes.size == buffer.frameCount * bytesPerFrame) {
                "Frame law violation: bytes.size=${buffer.bytes.size} but " +
                        "frameCount=${buffer.frameCount} * bytesPerFrame=$bytesPerFrame = " +
                        "${buffer.frameCount * bytesPerFrame}"
            }
            if (buffer.frameCount == 0) return
            writeCount++
            totalBytesWritten += buffer.bytes.size
            totalFramesWritten += buffer.frameCount
        }

        override fun close() {
            isOpen = false
        }

        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics(
            totalBytesWritten = totalBytesWritten,
            totalFramesWritten = totalFramesWritten,
            writeCount = writeCount,
        )
    }

    private val profile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 3,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 776,
        sampleRates = setOf(44100, 48000, 96000),
    )

    private val spec = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 776,
    )

    // ---- open() validation ----

    @Test
    fun `open rejects wrong payload format`() {
        val sink = FakeUsbByteSink()
        val wrongSpec = spec.copy(payloadFormat = PayloadFormat.S32_LE)
        try {
            sink.open(42, profile, wrongSpec)
            fail("Expected IllegalArgumentException for wrong payload format")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `open rejects wrong subslot size`() {
        val sink = FakeUsbByteSink()
        val wrongSpec = spec.copy(subslotSize = 4)
        try {
            sink.open(42, profile, wrongSpec)
            fail("Expected IllegalArgumentException for wrong subslot size")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `open rejects wrong channel count`() {
        val sink = FakeUsbByteSink()
        val wrongSpec = spec.copy(channelCount = 8)
        try {
            sink.open(42, profile, wrongSpec)
            fail("Expected IllegalArgumentException for wrong channel count")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `open succeeds for valid S24_3LE stereo spec`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)
        val diag = sink.diagnostics()
        // Static fields now in TransportConfig — diagnostics only has runtime
        assertEquals(0L, diag.totalBytesWritten)
        assertEquals(0L, diag.totalFramesWritten)
        assertEquals(0L, diag.writeCount)
        sink.close()
    }

    @Test
    fun `open rejects double open`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)
        try {
            sink.open(42, profile, spec)
            fail("Expected IllegalStateException for double open")
        } catch (e: IllegalStateException) {
            // Expected
        }
        sink.close()
    }

    // ---- write() frame law ----

    @Test
    fun `write rejects misaligned buffer`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)

        val bad = PackedAudioBuffer(
            bytes = ByteArray(7), // not divisible by 6
            frameCount = 1,
            clippedSamples = 0,
        )
        try {
            sink.write(bad)
            fail("Expected IllegalArgumentException for misaligned buffer")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
        sink.close()
    }

    @Test
    fun `write rejects frameCount mismatch`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)

        val bad = PackedAudioBuffer(
            bytes = ByteArray(12), // 2 frames worth
            frameCount = 3,       // claims 3 frames
            clippedSamples = 0,
        )
        try {
            sink.write(bad)
            fail("Expected IllegalArgumentException for frameCount mismatch")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
        sink.close()
    }

    @Test
    fun `write accepts valid buffer`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)

        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
        val buf = PackedAudioBuffer(
            bytes = ByteArray(bytesPerFrame * 10),
            frameCount = 10,
            clippedSamples = 0,
        )
        sink.write(buf)
        sink.close()
    }

    @Test
    fun `write rejects when not open`() {
        val sink = FakeUsbByteSink()
        val buf = PackedAudioBuffer(bytes = ByteArray(6), frameCount = 1, clippedSamples = 0)
        try {
            sink.write(buf)
            fail("Expected IllegalStateException for write when not open")
        } catch (e: IllegalStateException) {
            // Expected
        }
    }

    // ---- diagnostics and counters ----

    @Test
    fun `diagnostics initialize to zero`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)
        val diag = sink.diagnostics()
        assertEquals(0L, diag.totalBytesWritten)
        assertEquals(0L, diag.totalFramesWritten)
        assertEquals(0L, diag.writeCount)
        sink.close()
    }

    @Test
    fun `counters advance correctly across writes`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)

        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)

        // Write 10 frames
        sink.write(PackedAudioBuffer(ByteArray(bytesPerFrame * 10), 10, 0))
        var diag = sink.diagnostics()
        assertEquals(1L, diag.writeCount)
        assertEquals(60L, diag.totalBytesWritten)  // 10 × 6
        assertEquals(10L, diag.totalFramesWritten)

        // Write 5 more frames
        sink.write(PackedAudioBuffer(ByteArray(bytesPerFrame * 5), 5, 0))
        diag = sink.diagnostics()
        assertEquals(2L, diag.writeCount)
        assertEquals(90L, diag.totalBytesWritten)  // 60 + 30
        assertEquals(15L, diag.totalFramesWritten)

        // Write 1 more frame
        sink.write(PackedAudioBuffer(ByteArray(bytesPerFrame), 1, 0))
        diag = sink.diagnostics()
        assertEquals(3L, diag.writeCount)
        assertEquals(96L, diag.totalBytesWritten)  // 90 + 6
        assertEquals(16L, diag.totalFramesWritten)

        sink.close()
    }

    @Test
    fun `empty buffer write does not increment counters`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)

        sink.write(PackedAudioBuffer(ByteArray(0), 0, 0))
        val diag = sink.diagnostics()
        assertEquals(0L, diag.writeCount)
        assertEquals(0L, diag.totalBytesWritten)
        assertEquals(0L, diag.totalFramesWritten)

        sink.close()
    }

    // ---- Integration: source → packer → sink ----

    @Test
    fun `integration - silence flows through packer into sink`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)

        val source = GeneratedSilenceSource(sampleRateHz = 48000, channelCount = 2)
        val buf = FloatArray(200)
        source.readInterleaved(buf, 100)
        val packed = PcmPacker.pack(buf, spec)

        sink.write(packed)

        val diag = sink.diagnostics()
        assertEquals(100L, diag.totalFramesWritten)
        assertEquals(600L, diag.totalBytesWritten) // 100 × 6
        assertEquals(1L, diag.writeCount)

        sink.close()
    }

    @Test
    fun `integration - tone flows through packer into sink`() {
        val sink = FakeUsbByteSink()
        sink.open(42, profile, spec)

        val source = GeneratedToneSource(
            sampleRateHz = 48000, channelCount = 2, frequencyHz = 440.0
        )
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)

        // 10 writes of 48 frames each
        val buf = FloatArray(96) // 48 frames × 2 channels
        for (i in 0 until 10) {
            source.readInterleaved(buf, 48)
            val packed = PcmPacker.pack(buf, spec)
            assertEquals(48, packed.frameCount)
            assertEquals(48 * bytesPerFrame, packed.bytes.size)
            sink.write(packed)
        }

        val diag = sink.diagnostics()
        assertEquals(480L, diag.totalFramesWritten) // 10 × 48
        assertEquals(2880L, diag.totalBytesWritten) // 480 × 6
        assertEquals(10L, diag.writeCount)

        sink.close()
    }
}
