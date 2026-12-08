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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Proof for the heretical SOURCE → DECODE display seams — the rows that printed the false
 * "DSD64 · 16-bit · 352.8 kHz" and "DSD Decimator → float32" before the Rite of the Honest Petition.
 * Exercises the REAL production functions the card calls (Law XXV).
 */
class HereticalSourceDecodeCopyTest {

    // ── dsdSourceFormatLabel: DSD is 1-bit at its bit-frequency, never the sink PCM depth ──

    @Test
    fun dsd64_format_isOneBitAtBitFrequency() {
        // DSD64 = 64 × 44.1 kHz = 2_822_400 Hz → "2.82 MHz".
        val label = dsdSourceFormatLabel("DSD64", 2_822_400L, "DSD64")
        assertEquals("DSD64 · 1-bit · 2.82 MHz", label)
        assertFalse("DSD must never print a PCM sink depth", label.contains("16-bit"))
        assertFalse(label.contains("24-bit"))
    }

    @Test
    fun dsd128_format_scales() {
        // DSD128 = 128 × 44.1 kHz = 5_644_800 Hz → "5.64 MHz".
        assertEquals("DSD128 · 1-bit · 5.64 MHz", dsdSourceFormatLabel("DSD128", 5_644_800L, "DSD128"))
    }

    @Test
    fun dsd_format_noDoubleDsdFallback() {
        // Degenerate state: no format label, no frequency, no rate label. Must NOT render
        // "DSD · 1-bit · DSD" (the double-fallback). Rate falls back to "—".
        val label = dsdSourceFormatLabel(null, 0L, null)
        assertEquals("DSD · 1-bit · —", label)
        assertFalse("must not duplicate the DSD token across format and rate", label.endsWith("· DSD"))
    }

    @Test
    fun dsd_format_rateLabelFallback_whenFrequencyUnknown() {
        // Frequency absent but a rate label present → use the label, not "—".
        assertEquals("DSD64 · 1-bit · DSD64", dsdSourceFormatLabel("DSD64", 0L, "DSD64"))
    }

    // ── hereticalDecodeDomainLabel: DSD decimator is a DOMAIN step (parity with standard) ──

    @Test
    fun dsdFloat_domain_isDecimatorFloat() {
        assertEquals("decimator → 32-bit float", hereticalDecodeDomainLabel(isDsdSource = true, outputEncodingIsFloat = true, outputBitDepth = 32))
    }

    @Test
    fun pcmFloat_domain_is32BitFloat() {
        assertEquals("32-bit float", hereticalDecodeDomainLabel(isDsdSource = false, outputEncodingIsFloat = true, outputBitDepth = 32))
    }

    @Test
    fun pcmInteger_domain_isBitDepthInteger() {
        assertEquals("16-bit integer", hereticalDecodeDomainLabel(isDsdSource = false, outputEncodingIsFloat = false, outputBitDepth = 16))
        assertEquals("24-bit integer", hereticalDecodeDomainLabel(isDsdSource = false, outputEncodingIsFloat = false, outputBitDepth = 24))
        assertEquals("32-bit integer", hereticalDecodeDomainLabel(isDsdSource = false, outputEncodingIsFloat = false, outputBitDepth = 32))
    }

    @Test
    fun dsdSourceWithIntegerOutput_domain_isBitDepthInteger() {
        // The decimator arm requires a float output; a DSD source with an integer output falls to the integer arm.
        assertEquals("24-bit integer", hereticalDecodeDomainLabel(isDsdSource = true, outputEncodingIsFloat = false, outputBitDepth = 24))
    }

    // ── hereticalDecoderFallback: never "DSD Decimator" ──

    @Test
    fun decoderFallback_dsd_isGenericParser_notDecimator() {
        val fallback = hereticalDecoderFallback(isDsdSource = true)
        assertEquals("DSD Parser", fallback)
        assertFalse("the decimator is the domain step, never the decoder identity", fallback.contains("Decimator"))
    }

    @Test
    fun decoderFallback_nonDsd_isHonestUnknown() {
        // Never a fabricated "MediaCodec" claim — "—" when the decoder is genuinely unknown.
        assertEquals("—", hereticalDecoderFallback(isDsdSource = false))
    }
}
