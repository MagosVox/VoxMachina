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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Disclosed Envelope — G1 parser-stamping test (G1-T13).
 *
 * Asserts each DSD parser stamps the correct [SourceEnvelope] on
 * [DsdStreamInfo.dsdContainer] at construction, and that
 * [DsdStreamUtils.deriveDsdEnvelope] is a trivial passthrough of the
 * parser-stamped value. The `compressionType + interleaveMode` discriminator-chain
 * anti-pattern is retired — each parser owns its identity.
 *
 * WavPack parser stamping is verified via end-to-end probe in
 * `WavpackHeaderProbeTest` against the fixture corpus (the unit-test scope here
 * covers DSF/DFF construction seams via `toStreamInfo` plus the helper
 * passthrough contract).
 */
class DsdParserEnvelopeStampingTest {

    /**
     * DSF parser stamps DSF identity via [DsfContainerParser.DsfMetadata.toStreamInfo].
     */
    @Test
    fun `DsfMetadata toStreamInfo stamps DSF envelope`() {
        val meta = DsfContainerParser.DsfMetadata(
            totalFileSize = 10_000_000L,
            metadataOffset = 0L,
            formatVersion = 1,
            formatId = 0,
            channelType = 2,
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            bitsPerSample = 1,
            sampleCountPerChannel = 5_644_800L,
            blockSizePerChannel = 4096,
            reserved = 0,
            dataOffset = 92L,
            dataSize = 5_644_800L * 2L,
            dsdRate = DsdRate.DSD64,
            durationMs = 2_000L,
            bitOrder = DsdBitOrder.LSB_FIRST,
        )

        val info = meta.toStreamInfo()

        assertEquals(SourceEnvelope.DSF, info.dsdContainer)
        assertEquals(DsdStreamUtils.deriveDsdEnvelope(info), info.dsdContainer)
        assertEquals(SourceEnvelope.DSF, DsdStreamUtils.deriveDsdEnvelope(info))
    }

    /**
     * DFF parser stamps DFF identity for raw DSD payload (compressionType `"DSD "`).
     */
    @Test
    fun `DffMetadata toStreamInfo stamps DFF envelope for raw DSD`() {
        val meta = DffContainerParser.DffMetadata(
            formDataSize = 10_000_000L,
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            compressionType = "DSD ",
            sampleCountPerChannel = 5_644_800L,
            dataOffset = 80L,
            dataSize = 5_644_800L * 2L,
            dsdRate = DsdRate.DSD64,
            durationMs = 2_000L,
        )

        val info = meta.toStreamInfo()

        assertEquals(SourceEnvelope.DFF, info.dsdContainer)
        assertEquals(SourceEnvelope.DFF, DsdStreamUtils.deriveDsdEnvelope(info))
    }

    /**
     * DFF parser stamps DFF_DST identity when compressionType is `"DST "`. The
     * discriminator is the compressionType the parser just parsed — no
     * interleaveMode classifier, no derivation chain.
     */
    @Test
    fun `DffMetadata toStreamInfo stamps DFF_DST envelope for DST-compressed DSD`() {
        val meta = DffContainerParser.DffMetadata(
            formDataSize = 5_000_000L,
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            compressionType = "DST ",
            sampleCountPerChannel = 5_644_800L,
            dataOffset = 80L,
            dataSize = 1_234_567L,
            dsdRate = DsdRate.DSD64,
            durationMs = 2_000L,
        )

        val info = meta.toStreamInfo()

        assertEquals(SourceEnvelope.DFF_DST, info.dsdContainer)
        assertEquals(SourceEnvelope.DFF_DST, DsdStreamUtils.deriveDsdEnvelope(info))
    }

    /**
     * deriveDsdEnvelope is a trivial passthrough — returns null when no parser has
     * stamped the field. Surface elides cleanly at the UI render seam.
     */
    @Test
    fun `deriveDsdEnvelope returns null on unstamped DsdStreamInfo`() {
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 5_644_800L,
            dsdRate = DsdRate.DSD64,
            durationMs = 2_000L,
            blockSizePerChannel = 4096,
            dataOffset = 0L,
            dataSize = 5_644_800L * 2L,
            // dsdContainer omitted — defaults to null per the data class default
        )

        assertNull(info.dsdContainer)
        assertNull(DsdStreamUtils.deriveDsdEnvelope(info))
    }

    /**
     * Cross-rite-ready: when Rising Sun's WSD parser stamps
     * `dsdContainer = SourceEnvelope.WSD`, the helper passes it through. No
     * forDsd call-site special-casing required — Adnector A-P0 closure.
     */
    @Test
    fun `deriveDsdEnvelope passes through WSD reservation slot`() {
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 5_644_800L,
            dsdRate = DsdRate.DSD64,
            durationMs = 2_000L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 5_644_800L * 2L,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            dsdContainer = SourceEnvelope.WSD,
        )

        assertEquals(SourceEnvelope.WSD, DsdStreamUtils.deriveDsdEnvelope(info))
    }
}
