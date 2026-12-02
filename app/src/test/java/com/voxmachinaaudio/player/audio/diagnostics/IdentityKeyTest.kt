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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.SyncType
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * JVM unit tests for [IdentityKey.of] and [IdentityKey.normalize].
 *
 * **Invariants tested (Test 6 per campaign spec):**
 * - VID+PID both non-zero → hex form `"vid:XXXX|pid:XXXX"` with Locale.ROOT
 *   uppercase hex, 4-char zero-padded.
 * - VID=0, PID=0 → normalize(deviceName).
 * - Empty device name with VID=0/PID=0 → `""`.
 * - Trailing/leading whitespace trimmed in normalize path.
 *
 * Rite of the Witnessing — G2 Test 6.
 */
@RunWith(Parameterized::class)
class IdentityKeyTest(
    private val description: String,
    private val deviceName: String,
    private val vid: Int,
    private val pid: Int,
    private val expected: String,
) {

    @Test
    fun `IdentityKey of — correct key form`() {
        val device = makeDevice(deviceName, vid, pid)
        assertEquals("[$description]", expected, IdentityKey.of(device))
    }

    companion object {

        private fun makeDevice(
            name: String,
            vid: Int,
            pid: Int,
        ): DeviceDiagnostics = DeviceDiagnostics(
            vendorId = vid,
            productId = pid,
            deviceName = name,
            audioSpecVersion = 0x0200,
            altSettingCount = 1,
            chosenAltSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            syncType = SyncType.ASYNCHRONOUS,
            clockRangeQuerySucceeded = true,
            setCurSucceeded = true,
            discoveredSampleRates = setOf(44_100),
            scanLog = emptyList(),
            dacCapabilities = null,
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): List<Array<Any>> = listOf(
            // VID+PID present — hex form, uppercase, 4-char zero-padded
            arrayOf(
                "Topping E50 (vid=0x2972, pid=0x0047) → vid:2972|pid:0047",
                "Topping E50",
                0x2972,
                0x0047,
                "vid:2972|pid:0047",
            ),
            // Single-digit VID/PID — zero-padded to 4 chars
            arrayOf(
                "vid=0x0001, pid=0x0002 → vid:0001|pid:0002",
                "Some DAC",
                0x0001,
                0x0002,
                "vid:0001|pid:0002",
            ),
            // Large values — upper 16-bit
            arrayOf(
                "vid=0xFFFF, pid=0xABCD → vid:FFFF|pid:ABCD",
                "Some DAC",
                0xFFFF,
                0xABCD,
                "vid:FFFF|pid:ABCD",
            ),
            // VID=0, PID=0 → normalize path
            arrayOf(
                "vid=0, pid=0 (Topping E50) → lowercase trimmed",
                "Topping E50",
                0,
                0,
                "topping e50",
            ),
            // Trailing space — trimmed in normalize
            arrayOf(
                "vid=0, pid=0 (trailing space) → trimmed",
                "Topping E50 ",
                0,
                0,
                "topping e50",
            ),
            // Leading space — trimmed
            arrayOf(
                "vid=0, pid=0 (leading space) → trimmed",
                " Topping E50",
                0,
                0,
                "topping e50",
            ),
            // Empty name with vid=0, pid=0 → empty string
            arrayOf(
                "vid=0, pid=0, empty name → empty string",
                "",
                0,
                0,
                "",
            ),
            // VID=0, PID non-zero — falls back to normalize (BOTH must be non-zero)
            arrayOf(
                "vid=0, pid=0x0047 → normalize path (only PID present)",
                "Some DAC",
                0,
                0x0047,
                "some dac",
            ),
            // VID non-zero, PID=0 — falls back to normalize
            arrayOf(
                "vid=0x2972, pid=0 → normalize path (only VID present)",
                "Some DAC",
                0x2972,
                0,
                "some dac",
            ),
        )
    }
}
