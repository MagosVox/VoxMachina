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
 * Pure JVM tests for [UsbIsoMath].
 *
 * No Android dependencies.
 */
class UsbIsoMathTest {

    @Test
    fun `bInterval 1 gives 8000 Hz packet rate`() {
        assertEquals(8000, UsbIsoMath.packetRateHz(1, UsbSpeedClass.HIGH))
    }

    @Test
    fun `bInterval 2 gives 4000 Hz packet rate`() {
        assertEquals(4000, UsbIsoMath.packetRateHz(2, UsbSpeedClass.HIGH))
    }

    @Test
    fun `bInterval 3 gives 2000 Hz packet rate`() {
        assertEquals(2000, UsbIsoMath.packetRateHz(3, UsbSpeedClass.HIGH))
    }

    @Test
    fun `bInterval 4 gives 1000 Hz packet rate`() {
        assertEquals(1000, UsbIsoMath.packetRateHz(4, UsbSpeedClass.HIGH))
    }

    @Test
    fun `frames per packet at 48kHz 8000Hz`() {
        assertEquals(6, UsbIsoMath.framesPerPacket(48000, 8000))
    }

    @Test
    fun `frames per packet at 96kHz 8000Hz`() {
        assertEquals(12, UsbIsoMath.framesPerPacket(96000, 8000))
    }

    @Test
    fun `frames per packet at 192kHz 8000Hz`() {
        assertEquals(24, UsbIsoMath.framesPerPacket(192000, 8000))
    }

    @Test
    fun `frames per packet at 44100Hz 8000Hz`() {
        // 44100 / 8000 = 5 (integer division)
        assertEquals(5, UsbIsoMath.framesPerPacket(44100, 8000))
    }

    @Test
    fun `nominal packet length 48kHz stereo S24_3LE`() {
        // 48000/8000 = 6 frames, 6 * 6 bytes/frame = 36
        val bytesPerFrame = FrameMath.bytesPerFrame(channelCount = 2, subslotSize = 3)
        assertEquals(36, UsbIsoMath.nominalPacketLengthBytes(48000, 8000, bytesPerFrame))
    }

    @Test
    fun `nominal packet length 96kHz stereo S24_3LE`() {
        val bytesPerFrame = FrameMath.bytesPerFrame(channelCount = 2, subslotSize = 3)
        assertEquals(72, UsbIsoMath.nominalPacketLengthBytes(96000, 8000, bytesPerFrame))
    }

    @Test
    fun `aligned chunk frames 48kHz 8000Hz stays at 480`() {
        assertEquals(480, UsbIsoMath.alignedChunkFrames(48000, 8000))
    }

    @Test
    fun `aligned chunk frames 44_1kHz 1000Hz becomes 441`() {
        assertEquals(441, UsbIsoMath.alignedChunkFrames(44100, 1000))
    }

    @Test
    fun `aligned chunk frames 44_1kHz 8000Hz becomes 441`() {
        assertEquals(441, UsbIsoMath.alignedChunkFrames(44100, 8000))
    }

    @Test
    fun `aligned chunk frames 192kHz 8000Hz stays at 1920`() {
        assertEquals(1920, UsbIsoMath.alignedChunkFrames(192000, 8000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `bInterval 0 throws`() {
        UsbIsoMath.packetRateHz(0, UsbSpeedClass.HIGH)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `bInterval 17 throws`() {
        UsbIsoMath.packetRateHz(17, UsbSpeedClass.HIGH)
    }

    @Test
    fun `full-speed bInterval 1 gives 1000 Hz packet rate`() {
        assertEquals(1000, UsbIsoMath.packetRateHz(1, UsbSpeedClass.FULL))
    }

    @Test
    fun `full-speed bInterval 5 gives 200 Hz packet rate`() {
        assertEquals(200, UsbIsoMath.packetRateHz(5, UsbSpeedClass.FULL))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `packetRateHz 0 throws in framesPerPacket`() {
        UsbIsoMath.framesPerPacket(48000, 0)
    }

    // -------------------------------------------------------------------
    // Rite of the Discerned Cadence — B5: feedbackWidthRequested
    // -------------------------------------------------------------------

    /**
     * TA1 (what tested): Calls `UsbIsoMath.feedbackWidthRequested` with
     *   `feedbackEndpointAddress = 0` and then `-1` (descriptor and sync
     *   type otherwise valid/ASYNC); asserts both return 0.
     *
     * TA2 (user-observable): Advanced Diagnostics' "FB Format" line and the
     *   text export's `feedbackWidthRequested` key never show a plausible
     *   requested-width number for a session that has no feedback endpoint
     *   at all — a number there would misleadingly suggest a feedback
     *   request the transport never makes.
     *
     * TA3 (semantics): Campaign doc §2 B5 ("0 when there is no feedback
     *   endpoint"); INV-7 (the static field is 0 without a feedback
     *   endpoint).
     */
    @Test
    fun `feedbackWidthRequested is zero when there is no feedback endpoint`() {
        assertEquals(
            0,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 4,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
        assertEquals(
            0,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 4,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = -1,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `feedbackWidthRequested` with
     *   `descriptorMaxPacketSize = 3` and `speedClass = HIGH` (whose
     *   fallback would be 4); asserts the result is 3 — the descriptor,
     *   not the fallback table.
     *
     * TA2 (user-observable): The requested-width diagnostic reflects what
     *   the device's own descriptor actually declares, even when that
     *   value is unusual for the device's speed class — the diagnostic
     *   never silently substitutes a guessed value over a device-reported one.
     *
     * TA3 (semantics): Campaign doc §2 B5 ("descriptor if > 0 else
     *   speed-class fallback") — the descriptor is authoritative per
     *   `InitFeedbackDrainLocked`.
     */
    @Test
    fun `feedbackWidthRequested prefers the descriptor value over the speed-class fallback`() {
        // Descriptor says 3 (unusual but authoritative — primary per InitFeedbackDrainLocked).
        assertEquals(
            3,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 3,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `feedbackWidthRequested` with
     *   `descriptorMaxPacketSize = 0` across all three [UsbSpeedClass]
     *   values; asserts FULL -> 3, HIGH -> 4, SUPER -> 4.
     *
     * TA2 (user-observable): When a device's descriptor doesn't declare a
     *   feedback packet size, the diagnostic still shows the width the
     *   Engine will actually request over the wire (derived from the
     *   device's negotiated USB speed), not a blank or a wrong guess.
     *
     * TA3 (semantics): Campaign doc §2 B5's fallback table, census-pinned
     *   equal to `NativeUsbByteSink.kt`'s `feedbackPacketSize` table
     *   (Scrutator SF-4 drift guard); WL-PIN-1 §6b pin (g).
     */
    @Test
    fun `feedbackWidthRequested falls back to the speed-class table when the descriptor reports zero`() {
        assertEquals(
            3,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 0,
                speedClass = UsbSpeedClass.FULL,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
        assertEquals(
            4,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 0,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
        assertEquals(
            4,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 0,
                speedClass = UsbSpeedClass.SUPER,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `feedbackWidthRequested` with a descriptor
     *   value of 64 (implausibly large); asserts the result clamps to 4.
     *
     * TA2 (user-observable): A malformed or unusual descriptor can never
     *   make the requested-width diagnostic show an implausible byte count
     *   larger than the native feedback buffer actually accepts.
     *
     * TA3 (semantics): Census-pinned equal to native `kFeedbackBufferSize`
     *   (Scrutator SF-4 drift guard); WL-PIN-1 §6b pin (g).
     */
    @Test
    fun `feedbackWidthRequested clamps to 4 — census-pinned equal to native kFeedbackBufferSize`() {
        assertEquals(
            4,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 64,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `feedbackWidthRequested` with a valid
     *   descriptor and endpoint address but `syncType` set to `ADAPTIVE`
     *   and then `SYNCHRONOUS`; asserts both return 0. A third call with
     *   `ASYNCHRONOUS` (otherwise identical inputs) asserts the
     *   fallback/descriptor value is unaffected by the new parameter's
     *   presence.
     *
     * TA2 (user-observable): A SYNC or ADAPTIVE session's diagnostics never
     *   show a plausible requested feedback width — native's own drain
     *   never arms for a non-ASYNC endpoint (INV-8), so a width there would
     *   describe a request that is never actually issued over the wire,
     *   even if the descriptor happens to carry a feedback endpoint address.
     *
     * TA3 (semantics): Campaign doc §2 B5 rev4 (F-11) — "native's inactive-
     *   drain rule replicated whole, so the export never shows a width for
     *   a drain native would not arm"; INV-8 (SYNC/ADAPTIVE untouched).
     */
    @Test
    fun `feedbackWidthRequested is zero for a SYNC or ADAPTIVE endpoint, unchanged for ASYNC`() {
        assertEquals(
            0,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 4,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.ADAPTIVE,
            ),
        )
        assertEquals(
            0,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 4,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.SYNCHRONOUS,
            ),
        )
        assertEquals(
            4,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 4,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.ASYNCHRONOUS,
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `feedbackWidthRequested` once with `syncType
     *   = UNKNOWN` (a fourth, non-ASYNC [SyncType] value the earlier test
     *   does not cover) and asserts it also returns 0 — the gate is
     *   `syncType != SyncType.ASYNCHRONOUS`, not an enumerated allow-list of
     *   the two known non-ASYNC values.
     *
     * TA2 (user-observable): Same as the sibling ADAPTIVE/SYNCHRONOUS test —
     *   no session whose sync type is anything other than ASYNC ever shows
     *   a plausible requested feedback width, regardless of which non-ASYNC
     *   value it happens to be.
     *
     * TA3 (semantics): Campaign doc §2 B5 (F-12, architect re-verify
     *   P1-ARCH-RV-1) — the parameter is the typed `SyncType` enum, not
     *   native's raw ABI int; the gate compares directly against
     *   `SyncType.ASYNCHRONOUS`, with no re-hardcoded literal `1` in this
     *   file.
     */
    @Test
    fun `feedbackWidthRequested gates on the typed SyncType enum, not a re-hardcoded literal`() {
        assertEquals(
            0,
            UsbIsoMath.feedbackWidthRequested(
                descriptorMaxPacketSize = 4,
                speedClass = UsbSpeedClass.HIGH,
                feedbackEndpointAddress = 0x81,
                syncType = SyncType.UNKNOWN,
            ),
        )
    }
}
