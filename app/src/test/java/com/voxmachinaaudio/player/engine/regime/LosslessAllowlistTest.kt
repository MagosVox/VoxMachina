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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the BIT_PERFECT lossless allowlist gate (§SR6).
 *
 * BIT_PERFECT is only lawful for verified lossless codecs.
 * Lossy codecs produce reconstructed approximations — no bit-perfect delivery is possible.
 */
class LosslessAllowlistTest {

    @Test
    fun `BIT_PERFECT with LOSSLESS codec is admitted`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue("LOSSLESS should be admitted", result is RegimeSelection.Selected)
    }

    @Test
    fun `BIT_PERFECT with UNCOMPRESSED codec is admitted`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.UNCOMPRESSED,
        )
        assertTrue("UNCOMPRESSED should be admitted", result is RegimeSelection.Selected)
    }

    @Test
    fun `BIT_PERFECT with LOSSY codec is rejected`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSY,
        )
        assertTrue("LOSSY should be rejected", result is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.LOSSY_NOT_BIT_PERFECT, (result as RegimeSelection.Rejected).reason)
    }

    @Test
    fun `BIT_PERFECT with UNKNOWN codec is rejected`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.UNKNOWN,
        )
        assertTrue("UNKNOWN should be rejected", result is RegimeSelection.Rejected)
    }

    @Test
    fun `BIT_PERFECT with null codec is rejected`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = null,
        )
        assertTrue("null codecClass should be rejected", result is RegimeSelection.Rejected)
    }

    @Test
    fun `WIDE with LOSSY codec is NOT rejected — allowlist only gates BIT_PERFECT`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            codecClass = CodecClass.LOSSY,
        )
        assertTrue("WIDE should admit LOSSY codecs", result is RegimeSelection.Selected)
    }

    @Test
    fun `SOURCE_MATCHING with LOSSY codec is NOT rejected`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = source,
            codecClass = CodecClass.LOSSY,
        )
        assertTrue("SOURCE_MATCHING should admit LOSSY codecs", result is RegimeSelection.Selected)
    }
}
