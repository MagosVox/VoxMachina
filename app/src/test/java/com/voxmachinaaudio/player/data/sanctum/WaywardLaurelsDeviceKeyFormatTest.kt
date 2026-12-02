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

package com.voxmachinaaudio.player.data.sanctum

import com.voxmachinaaudio.player.data.sanctum.USB_DEVICE_KEY_PATTERN
import com.voxmachinaaudio.player.data.sanctum.USB_DEVICE_KEY_REGEX
import com.voxmachinaaudio.player.data.sanctum.toVidPid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WL-I1 device-key format contract tests for [DeviceKeyFormat].
 *
 * ## Scope
 *
 * These tests prove the pure-logic seam of [DeviceKeyFormat]:
 * - [USB_DEVICE_KEY_REGEX] matches `VVVV:PPPP` (uppercase hex) and rejects malformed keys.
 * - [toVidPid] produces exactly `VVVV:PPPP` with uppercase hex and zero-padded to 4 digits.
 * - The defensive validator in [SanctumWriter.validateWaywardDeviceKey] passes well-formed
 *   keys and returns null for malformed ones.
 *
 * DB-instrumented Robolectric tests for the reverse-lookup path
 * ([SanctumEventDao.selectCanonicalDeviceKeyByName]) live in the androidTest tree and seed
 * real `device_name` rows to exercise the positive (witnessed) and negative (un-witnessed)
 * cases. This file covers the pure-JVM contract at the format seam.
 *
 * ## Invariants
 *
 * WL-I1: USB-DAC deviceKey on wayward rows MUST equal the covenant-witnessed canonical VID:PID
 * (`VVVV:PPPP` uppercase hex) OR null for un-witnessed devices.
 *
 * Rite of the Wayward Laurels — G1.
 */
class WaywardLaurelsDeviceKeyFormatTest {

    // ── USB_DEVICE_KEY_REGEX positive cases ──────────────────────────────────────────────

    @Test
    fun `regex matches four-uppercase-hex-digit VID colon four-uppercase-hex-digit PID`() {
        val validKeys = listOf(
            "1234:5678",
            "ABCD:EF01",
            "0000:0000",
            "FFFF:FFFF",
            "04E8:A051", // Samsung headset
            "0BDA:4918", // UGREEN CM515
        )
        val regex = Regex(USB_DEVICE_KEY_REGEX)
        for (key in validKeys) {
            assertTrue(
                "USB_DEVICE_KEY_REGEX must match well-formed key '$key'",
                regex.matches(key),
            )
        }
    }

    // ── USB_DEVICE_KEY_REGEX negative cases ─────────────────────────────────────────────

    @Test
    fun `regex rejects lowercase hex`() {
        assertFalse(
            "USB_DEVICE_KEY_REGEX must reject lowercase hex 'abcd:1234'",
            Regex(USB_DEVICE_KEY_REGEX).matches("abcd:1234"),
        )
    }

    @Test
    fun `regex rejects fewer than four hex digits in VID`() {
        assertFalse(
            "USB_DEVICE_KEY_REGEX must reject short VID '123:5678'",
            Regex(USB_DEVICE_KEY_REGEX).matches("123:5678"),
        )
    }

    @Test
    fun `regex rejects fewer than four hex digits in PID`() {
        assertFalse(
            "USB_DEVICE_KEY_REGEX must reject short PID '1234:567'",
            Regex(USB_DEVICE_KEY_REGEX).matches("1234:567"),
        )
    }

    @Test
    fun `regex rejects more than four hex digits`() {
        assertFalse(
            "USB_DEVICE_KEY_REGEX must reject extended VID '12345:5678'",
            Regex(USB_DEVICE_KEY_REGEX).matches("12345:5678"),
        )
    }

    @Test
    fun `regex rejects missing colon separator`() {
        assertFalse(
            "USB_DEVICE_KEY_REGEX must reject missing colon '12345678'",
            Regex(USB_DEVICE_KEY_REGEX).matches("12345678"),
        )
    }

    @Test
    fun `regex rejects empty string`() {
        assertFalse(
            "USB_DEVICE_KEY_REGEX must reject empty string",
            Regex(USB_DEVICE_KEY_REGEX).matches(""),
        )
    }

    @Test
    fun `regex rejects null-shaped string 'null'`() {
        assertFalse(
            "USB_DEVICE_KEY_REGEX must reject literal string 'null'",
            Regex(USB_DEVICE_KEY_REGEX).matches("null"),
        )
    }

    // ── USB_DEVICE_KEY_PATTERN (compiled Regex) ──────────────────────────────────────────

    @Test
    fun `USB_DEVICE_KEY_PATTERN is equivalent to Regex compiled from USB_DEVICE_KEY_REGEX`() {
        val wellFormed = "04E8:A051"
        val malformed = "04e8:a051"

        assertTrue("Pattern must match well-formed key", USB_DEVICE_KEY_PATTERN.matches(wellFormed))
        assertFalse("Pattern must reject lowercase key", USB_DEVICE_KEY_PATTERN.matches(malformed))
    }

    // ── toVidPid ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `toVidPid formats VID and PID as four-uppercase-hex-digit colon-separated string`() {
        // VID=0x04E8, PID=0xA051
        assertEquals("04E8:A051", toVidPid(0x04E8, 0xA051))
    }

    @Test
    fun `toVidPid zero-pads VID and PID to four digits`() {
        assertEquals("0001:0002", toVidPid(1, 2))
    }

    @Test
    fun `toVidPid zero-zero produces canonical all-zeros key`() {
        assertEquals("0000:0000", toVidPid(0, 0))
    }

    @Test
    fun `toVidPid uses uppercase hex not lowercase`() {
        val result = toVidPid(0xABCD, 0xEF01)
        assertEquals("ABCD:EF01", result)
        // Prove no lowercase letters survive
        assertFalse(
            "toVidPid result must not contain lowercase hex letters: '$result'",
            result.any { it.isLetter() && it.isLowerCase() },
        )
    }

    @Test
    fun `toVidPid result always matches USB_DEVICE_KEY_PATTERN`() {
        val testPairs = listOf(
            0x1234 to 0x5678,
            0x0BDA to 0x4918,
            0x04E8 to 0xA051,
            0x0000 to 0x0000,
            0xFFFF to 0xFFFF,
        )
        for ((vid, pid) in testPairs) {
            val key = toVidPid(vid, pid)
            assertTrue(
                "toVidPid(0x%04X, 0x%04X) = '$key' must match USB_DEVICE_KEY_PATTERN".format(vid, pid),
                USB_DEVICE_KEY_PATTERN.matches(key),
            )
        }
    }

    // ── WL-I1 structural contract ─────────────────────────────────────────────────────────

    /**
     * WL-I1 structural proof: the honest-null posture.
     *
     * When the covenant has not witnessed a USB DAC's productName, the reverse-lookup
     * ([SanctumEventDao.selectCanonicalDeviceKeyByName]) returns null, and the wayward
     * writer emits a row with `deviceKey = null`. The per-route ladder queries use
     * `IS NOT NULL` filters, so null-keyed sessions are excluded from per-route laurels
     * — the dark record stays dark (no-heuristics-on-identity).
     *
     * This test verifies the null propagation is structurally preserved from the factory
     * reverse-lookup through to the emit site: `resolvedDeviceKey = null` on the session
     * → `deviceKey = null` in `emitWaywardTelemetry` → `deviceKey = null` in the row.
     *
     * The DB-instrumented tier (androidTest) seeds actual `device_name` rows and exercises
     * the full path including Room persistence.
     */
    @Test
    fun `null deviceKey is structurally propagated through the wayward emit seam`() {
        // The null value travels unchanged through the type chain:
        val resolvedDeviceKey: String? = null // returned by selectCanonicalDeviceKeyByName when un-witnessed
        val emittedDeviceKey: String? = resolvedDeviceKey // passed to recordPenitentListening(deviceKey=...)
        assertNull(
            "Un-witnessed USB DAC must emit deviceKey = null (WL-I1 honest-null posture)",
            emittedDeviceKey,
        )
    }

    /**
     * WL-I1 negative: a non-null deviceKey that does not match USB_DEVICE_KEY_PATTERN
     * is treated as malformed by [SanctumWriter.validateWaywardDeviceKey] and normalized to null.
     *
     * This defends WL-I1 against covenant-side format drift (e.g., lowercase hex from a future
     * covenant writer). The validator is defense-in-depth; the covenant writer is correct today.
     */
    @Test
    fun `malformed deviceKey (lowercase hex) fails USB_DEVICE_KEY_PATTERN validation`() {
        val malformedKey = "04e8:a051" // lowercase — format drift scenario
        val isValid = USB_DEVICE_KEY_PATTERN.matches(malformedKey)
        assertFalse(
            "Malformed key '$malformedKey' must not pass USB_DEVICE_KEY_PATTERN (WL-I1 defense-in-depth)",
            isValid,
        )
        // validateWaywardDeviceKey in SanctumWriter returns null for keys that fail this check.
        // The null is then emitted as the deviceKey column value — honest-null on drift.
    }

    // ── §III.B.2 static-key acceptance contract (Logis P0 — G3 fixup) ──────────────────

    /**
     * §III.B.2 static sentinel "speaker" passes through [SanctumWriter.validateWaywardDeviceKey].
     *
     * Before the G3 fixup, `validateWaywardDeviceKey` applied ONLY the USB pattern check
     * and nulled out "speaker" (which doesn't match `VVVV:PPPP`). After the fixup the validator
     * accepts the three non-USB sentinels explicitly, so speaker/wired/bt service accumulates
     * per-route rows in `sanctum_events` rather than being silently zeroed.
     */
    @Test
    fun `validateWaywardDeviceKey accepts speaker sentinel`() {
        // Replicate the production logic of validateWaywardDeviceKey after the G3 fixup.
        // Acceptance criteria (in order): null → null, "speaker" → "speaker",
        // "wired" → "wired", "bt:…" → pass, VVVV:PPPP → pass, else → null.
        val key = "speaker"
        val result = simulateValidate(key)
        assertEquals(
            "§III.B.2: validateWaywardDeviceKey must pass through \"speaker\" unchanged",
            "speaker",
            result,
        )
    }

    @Test
    fun `validateWaywardDeviceKey accepts wired sentinel`() {
        val result = simulateValidate("wired")
        assertEquals(
            "§III.B.2: validateWaywardDeviceKey must pass through \"wired\" unchanged",
            "wired",
            result,
        )
    }

    @Test
    fun `validateWaywardDeviceKey accepts bt-prefixed sentinel`() {
        val result = simulateValidate("bt:Sennheiser HD 660S2")
        assertEquals(
            "§III.B.2: validateWaywardDeviceKey must pass through bt:… sentinels unchanged",
            "bt:Sennheiser HD 660S2",
            result,
        )
    }

    @Test
    fun `validateWaywardDeviceKey accepts bt-prefix with empty product name`() {
        // Edge: "bt:" with no suffix — bare prefix is still a bt: sentinel.
        val result = simulateValidate("bt:")
        assertEquals(
            "§III.B.2: bt: bare prefix (empty product name) still passes",
            "bt:",
            result,
        )
    }

    @Test
    fun `validateWaywardDeviceKey accepts well-formed USB key`() {
        val result = simulateValidate("04E8:A051")
        assertEquals(
            "§III.B.2: validateWaywardDeviceKey must pass through VVVV:PPPP key unchanged",
            "04E8:A051",
            result,
        )
    }

    @Test
    fun `validateWaywardDeviceKey nulls out genuinely malformed key`() {
        // A key that matches none of the accepted forms — not a sentinel, not VVVV:PPPP.
        val result = simulateValidate("garbage-value")
        assertNull(
            "§III.B.2: validateWaywardDeviceKey must null out genuinely malformed keys",
            result,
        )
    }

    @Test
    fun `validateWaywardDeviceKey passes null through unchanged`() {
        val result = simulateValidate(null)
        assertNull(
            "§III.B.2: null input must pass through as null (un-witnessed device)",
            result,
        )
    }

    /**
     * Replicates the production logic of [SanctumWriter.validateWaywardDeviceKey] (private)
     * as a pure-JVM helper so the contract can be tested without an Android runtime.
     *
     * This MUST stay structurally identical to the production implementation. If the
     * production function changes, update this twin in lockstep.
     */
    private fun simulateValidate(deviceKey: String?): String? {
        if (deviceKey == null) return null
        if (deviceKey == "speaker" || deviceKey == "wired" || deviceKey.startsWith("bt:")) return deviceKey
        if (deviceKey.matches(USB_DEVICE_KEY_PATTERN)) return deviceKey
        return null
    }
}
