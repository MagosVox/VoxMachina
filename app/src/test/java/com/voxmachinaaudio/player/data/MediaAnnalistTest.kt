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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.audio.dsd.DffContainerParser
import com.voxmachinaaudio.player.audio.dsd.DsfContainerParser
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Unit tests for [MediaAnnalist].
 *
 * No Android framework dependencies. MMR calls are injected via mmrExtract lambda.
 * SourceFidelityProbe is injected for the standard-format path.
 *
 * NOTE (granted-tree-resurrection): The `dsfParse`/`dffParse` constructor injection seams
 * were removed in Campaign of the Honored Witnesses G1 (ExtractorContext Path A refactor —
 * extractors now call real parsers directly). Tests that previously used those seams to inject
 * fake DSF/DFF metadata are disabled below with TODO comments. The behavioral assertions they
 * guarded (Triune Witness bitDepth=null, fallback shape, sampleRate propagation) survive
 * intact in the extractor-level unit tests (DsfExtractorTest, DffExtractorTest).
 *
 * The `buildEntity(File)` entry point was replaced by `buildEntity(ScanItem)` in Granted Tree
 * Gate 2 (SAF migration). All `buildEntity(File)` call sites are disabled below.
 */
class MediaAnnalistTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun noMmr(): (String) -> MmrResult = { error("MMR should not be called") }

    private fun mmrReturning(
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        durationMs: Long? = null,
    ): (String) -> MmrResult = { MmrResult(title, artist, album, durationMs) }

    // TODO(granted-tree-resurrection): fakeDsfMeta / fakeDffMeta helpers retained as
    // documentation of the old injection shape. They are unused now that dsfParse/dffParse
    // seams are removed. Remove during the Adnector F5/F6 cleanup gate.

    @Suppress("unused")
    private fun fakeDsfMeta(
        sampleRateHz: Long = 2_822_400L,
        bitsPerSample: Int = 1,
        durationMs: Long = 3_600_000L,
        channelCount: Int = 2,
    ) = DsfContainerParser.DsfMetadata(
        totalFileSize = 0L,
        metadataOffset = 0L,
        formatVersion = 1,
        formatId = 0,
        channelType = 2,
        channelCount = channelCount,
        sampleRateHz = sampleRateHz,
        bitsPerSample = bitsPerSample,
        sampleCountPerChannel = sampleRateHz * (durationMs / 1000),
        blockSizePerChannel = 4096,
        reserved = 0,
        dataOffset = 92L,
        dataSize = 0L,
        dsdRate = DsdRate.fromBitRateHz(sampleRateHz),
        durationMs = durationMs,
        bitOrder = if (bitsPerSample == 1) DsdBitOrder.LSB_FIRST else DsdBitOrder.MSB_FIRST,
    )

    @Suppress("unused")
    private fun fakeDffMeta(
        sampleRateHz: Long = 5_644_800L,
        durationMs: Long = 2_700_000L,
        channelCount: Int = 2,
    ) = DffContainerParser.DffMetadata(
        formDataSize = 0L,
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        compressionType = "DSD ",
        sampleCountPerChannel = sampleRateHz * (durationMs / 1000),
        dataOffset = 0L,
        dataSize = 0L,
        dsdRate = DsdRate.fromBitRateHz(sampleRateHz),
        durationMs = durationMs,
    )

    /**
     * Builds a [MediaAnnalist] with injected mmrExtract + optional probe.
     * dsfParse/dffParse injection is no longer possible (seam removed in HW G1 Path A).
     */
    private fun annalist(
        mmr: (String) -> MmrResult = mmrReturning(),
        probe: SourceFidelityProbe? = null,
    ) = MediaAnnalist(
        mmrExtract = mmr,
        sourceFidelityProbe = probe,
    )

    /** Census Gate 6 stub: standard-format path now consults SourceFidelityProbe, not MMR. */
    private class StubProbe(private val result: FidelityProbeResult?) : SourceFidelityProbe(contentResolver = null) {
        override suspend fun probe(uri: android.net.Uri?, mimeType: String?): FidelityProbeResult? = result
    }
    private fun probeReturning(
        title: String = "",
        artist: String = "",
        album: String = "",
        durationMs: Long = 0L,
        bitDepth: Int? = null,
        sampleRate: Int = 0,
        year: Int? = null,
    ): SourceFidelityProbe = StubProbe(
        FidelityProbeResult(
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
            title = title,
            artist = artist,
            album = album,
            year = year,
        )
    )

    private fun fileWithExt(name: String): File = tmp.newFile(name)

    // -------------------------------------------------------------------------
    // DSF routing — DISABLED: dsfParse injection seam removed in HW G1 Path A
    // -------------------------------------------------------------------------
    // TODO(granted-tree-resurrection): DSF routing tests were disabled because the
    // dsfParse lambda injection seam was removed in Campaign of the Honored Witnesses
    // G1 (ExtractorContext Path A). DsfExtractor now calls DsfContainerParser.parse()
    // directly; there is no test-level injection point for fake DsfMetadata at the
    // MediaAnnalist level. These behavioral assertions (bitDepth=null Triune Witness,
    // sampleRate propagation, title-fallback) are covered by DsfExtractorTest which
    // owns real-binary fixtures. Restore only if a new MediaAnnalist-level injection
    // seam is introduced (unlikely post-Granted-Tree since buildEntity(File) is also gone).

    // -------------------------------------------------------------------------
    // DFF routing — DISABLED: dffParse injection seam removed in HW G1 Path A
    // -------------------------------------------------------------------------
    // TODO(granted-tree-resurrection): Same reasoning as DSF above. DffExtractorTest covers
    // the behavioral assertions.

    // -------------------------------------------------------------------------
    // APE / WavPack / AIFF / OPUS — Census Gate 6 probe path (post-G6 contract)
    // -------------------------------------------------------------------------
    // These tests use extractMetadata(file, mimeType) [internal] to verify that the
    // standard-format probe path correctly surfaces fidelity + tags via SourceFidelityProbe.
    // MMR must NOT be invoked on this path.

    @Test
    fun `APE - probe path supplies fidelity and tags, MMR not invoked`() {
        val ex = annalist(
            mmr = noMmr(),
            probe = probeReturning(
                title = "Monkey", artist = "APE Artist", album = "Lossless",
                durationMs = 240_000L, bitDepth = 24, sampleRate = 96_000,
            ),
        )
        val file = fileWithExt("audio.ape")
        val result = runBlocking { ex.extractMetadata(file, "audio/x-ape") }

        assertEquals("Monkey", result.title)
        assertEquals("APE Artist", result.artist)
        assertEquals("Lossless", result.album)
        assertEquals(240_000L, result.durationMs)
        assertEquals(24, result.bitDepth)
        assertEquals(96_000, result.sampleRate)
    }

    @Test
    fun `WavPack — probe path supplies fidelity + tags`() {
        val ex = annalist(
            mmr = noMmr(),
            probe = probeReturning(title = "Wave", durationMs = 180_000L, bitDepth = 16, sampleRate = 44_100),
        )
        val file = fileWithExt("track.wv")
        val result = runBlocking { ex.extractMetadata(file, "audio/x-wavpack") }
        assertEquals("Wave", result.title)
        assertEquals(16, result.bitDepth)
        assertEquals(44_100, result.sampleRate)
    }

    // -------------------------------------------------------------------------
    // Universal fallback on parse/extract failure
    // -------------------------------------------------------------------------

    // -------------------------------------------------------------------------
    // buildEntity(File) — DISABLED: replaced by buildEntity(ScanItem) in Granted Tree Gate 2
    // -------------------------------------------------------------------------
    // TODO(granted-tree-resurrection): buildEntity(File) was removed; these tests need
    // ScanItem construction + real Context + URI to exercise the new entry point.
    // The assertions below are preserved as documentation; they remain commented out
    // until a ScanItem-based equivalent is authored in a dedicated integration test.
    //
    // Assertions that were in these tests:
    //   buildEntity sets SOURCE_FILESYSTEM on entity
    //   buildEntity produces negative synthetic ID
    //   buildEntity uri uses file scheme  [now content:// on SAF path]
    //   buildEntity folderPath matches file parent  [field renamed to canonicalLocation]
    //   buildEntity fileName matches file name
    //   buildEntity albumId is synthetic negative
    //   buildEntity artResolved is false
    //   buildEntity nullable decoration fields are null
    //   buildEntity propagates mimeType from NICHE_EXTENSIONS
    //   buildEntity for DSF emits bitDepth null and propagates sampleRate (Triune Witness G1 I12)
    //   buildEntity on fallback still sets SOURCE_FILESYSTEM and negative ID
}
