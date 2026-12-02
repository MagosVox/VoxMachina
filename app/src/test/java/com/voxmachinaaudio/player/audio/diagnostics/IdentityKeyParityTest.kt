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

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Cross-language parity tests for [IdentityKey.normalize] and [IdentityKey.of].
 *
 * Every vector here must match the TypeScript `normalize()` in
 * `functions/witness.ts` character-for-character. When new TypeScript vectors
 * are added to `identity_key_parity.test.ts`, the corresponding Kotlin vectors
 * must be added here — and vice versa.
 *
 * **Normalize algorithm (load-bearing contract):**
 * 1. NFC normalization.
 * 2. Trim leading/trailing whitespace.
 * 3. Lowercase with Locale.ROOT.
 * 4. Replace every run of ASCII whitespace `[ \t\n\r]+` with a single space.
 *
 * **VID+PID hex form (load-bearing contract):**
 * `"vid:%04X|pid:%04X"` with Locale.ROOT — uppercase, 4-char zero-padded.
 *
 * Rite of the Witnessing — G2 Test 7 (IdentityKeyParityTest).
 */
@RunWith(Parameterized::class)
class IdentityKeyParityTest(
    private val description: String,
    private val input: String,
    private val expected: String,
) {

    @Test
    fun `normalize — cross-language parity`() {
        assertEquals("[$description]", expected, IdentityKey.normalize(input))
    }

    companion object {

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): List<Array<Any>> = listOf(
            // --- Basic ASCII ---
            arrayOf("plain lowercase", "topping e50", "topping e50"),
            arrayOf("already trimmed mixed case", "Topping E50", "topping e50"),
            arrayOf("all uppercase", "TOPPING E50", "topping e50"),
            arrayOf("leading space", " topping e50", "topping e50"),
            arrayOf("trailing space", "topping e50 ", "topping e50"),
            arrayOf("leading and trailing spaces", "  topping e50  ", "topping e50"),
            arrayOf("empty string", "", ""),
            arrayOf("single space", " ", ""),
            arrayOf("only spaces", "   ", ""),

            // --- Whitespace collapse ---
            arrayOf("double internal space", "topping  e50", "topping e50"),
            arrayOf("tab between words", "topping\te50", "topping e50"),
            arrayOf("newline between words", "topping\ne50", "topping e50"),
            arrayOf("carriage return between words", "topping\re50", "topping e50"),
            arrayOf("mixed whitespace run", "topping \t\r\n e50", "topping e50"),
            arrayOf("multiple internal runs", "a  b   c    d", "a b c d"),

            // --- Punctuation / numbers (not stripped) ---
            arrayOf("with hyphen", "E-MU 0202 USB", "e-mu 0202 usb"),
            arrayOf("with parentheses", "DAC (USB 2.0)", "dac (usb 2.0)"),
            arrayOf("slash in name", "AudioQuest DragonFly Red/Black", "audioquest dragonfly red/black"),
            arrayOf("version number", "D90 III Sabre", "d90 iii sabre"),

            // --- Unicode: NFC normalization ---
            // Decomposed 'é' (U+0065 U+0301) → NFC → U+00E9, then lowercase
            arrayOf("NFD e-acute decomposed", "Café", "café"),
            // Precomposed 'é' → no change in NFC, lowercase
            arrayOf("NFC precomposed e-acute", "Café", "café"),
            // German ü (U+00FC) — lowercase of Ü
            arrayOf("German umlaut Ü → ü", "RME ADI-2 Über DAC", "rme adi-2 über dac"),
            // Japanese name — no ASCII whitespace, NFC, lowercase does nothing (already lower)
            arrayOf("non-ASCII no whitespace", "UD-505", "ud-505"),

            // --- Locale.ROOT specifics ---
            // Turkish I: toUpperCase(Turkish) produces İ; toLowerCase(ROOT) must NOT produce ı
            // Kotlin lowercase(Locale.ROOT): 'I' → 'i' (ROOT, not Turkish locale)
            arrayOf("uppercase I stays as i with ROOT locale", "USB INTERFACE", "usb interface"),
            // Dotless i: Locale.ROOT lowercase of Ï is ï
            arrayOf("I with diaeresis Ï → ï", "Ï/O box", "ï/o box"),

            // --- Trailing/leading non-ASCII whitespace ignored (only ASCII regex) ---
            // U+00A0 NO-BREAK SPACE is NOT matched by [ \t\n\r]+ — stays in output
            arrayOf(
                "NO-BREAK SPACE not collapsed (not in ASCII regex)",
                "topping e50",
                "topping e50",
            ),

            // --- Real-world DAC names ---
            arrayOf("Chord Mojo", "Chord Mojo", "chord mojo"),
            arrayOf("iFi iDSD Nano", "iFi iDSD Nano", "ifi idsd nano"),
            arrayOf("Dragonfly Cobalt v1.0", "Dragonfly Cobalt v1.0", "dragonfly cobalt v1.0"),
        )
    }
}

/**
 * Cross-language parity tests for the VID+PID hex form of [IdentityKey.of].
 *
 * Exercises the `"vid:%04X|pid:%04X"` branch with Locale.ROOT formatting.
 * Five vectors per spec.
 *
 * Rite of the Witnessing — G2 Test 7 (VID/PID hex vectors).
 */
class IdentityKeyVidPidParityTest {

    private fun makeDevice(vid: Int, pid: Int): DeviceDiagnostics =
        DeviceDiagnostics(
            vendorId = vid,
            productId = pid,
            deviceName = "Ignored when VID+PID non-zero",
            audioSpecVersion = 0x0200,
            altSettingCount = 1,
            chosenAltSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
            clockRangeQuerySucceeded = true,
            setCurSucceeded = true,
            discoveredSampleRates = setOf(44_100),
            scanLog = emptyList(),
            dacCapabilities = null,
        )

    @Test
    fun `vid hex — 0x2972 → 2972 uppercase`() {
        assertEquals("vid:2972|pid:0047", IdentityKey.of(makeDevice(0x2972, 0x0047)))
    }

    @Test
    fun `vid hex — single nibble zero-padded to 4`() {
        assertEquals("vid:0001|pid:0002", IdentityKey.of(makeDevice(0x0001, 0x0002)))
    }

    @Test
    fun `vid hex — full 16-bit uppercase A-F`() {
        assertEquals("vid:ABCD|pid:EF01", IdentityKey.of(makeDevice(0xABCD, 0xEF01)))
    }

    @Test
    fun `vid hex — all F → FFFF`() {
        assertEquals("vid:FFFF|pid:FFFF", IdentityKey.of(makeDevice(0xFFFF, 0xFFFF)))
    }

    @Test
    fun `vid hex — mixed case digits — Locale ROOT guarantees uppercase`() {
        // 0x1a2b = 6699 decimal → hex "1A2B" with Locale.ROOT uppercase
        assertEquals("vid:1A2B|pid:3C4D", IdentityKey.of(makeDevice(0x1A2B, 0x3C4D)))
    }
}
