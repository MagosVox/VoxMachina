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

import android.net.Uri
import kotlinx.coroutines.runBlocking
import com.voxmachinaaudio.player.audio.dsd.DffContainerParser
import com.voxmachinaaudio.player.audio.dsd.DstDffSyntheticBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Census Gate 6 — Restored Annalist (2026-05-08).
 * Updated: Campaign of the Honored Witnesses G2 (2026-05-13).
 *
 * Coverage:
 *  - R1 (G2 update): FLAC now routes through [com.voxmachinaaudio.player.audio.flac.FlacExtractor]
 *        which reads tags directly from the FLAC container (Vorbis Comment + STREAMINFO), bypassing
 *        [SourceFidelityProbe]. The test verifies container-sourced tag and fidelity fields.
 *        **Behavioral change from Census Gate 6:** [SourceFidelityProbe] is NOT consulted for FLAC
 *        (campaign of the Honored Witnesses G2 routing intent — container-native tags + cueSheetRaw
 *        passthrough requires the direct container path).
 *  - R3: FLAC with an empty file (walker returns null) → fallback to filename-title / "<unknown>"
 *        without consulting the probe. Preserves R3's "no MMR fallback" contract.
 *
 * The probe is injected as a fake subclass that overrides [SourceFidelityProbe.probe].
 * Native bridges are NOT exercised — those are covered by hardware-validation gates.
 * Subclass instantiates the parent with a null [android.content.ContentResolver]; the
 * overridden [probe] never touches the resolver, so this is safe.
 */
class MediaAnnalistFidelityProbeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val noMmr: (String) -> MmrResult = { error("MMR must NOT be called on standard-format path") }

    // -------------------------------------------------------------------------
    // FLAC fixture builder (mirrors VorbisWitnessSnapshotTest inline format)
    // -------------------------------------------------------------------------

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun encodeStreamInfo(sampleRate: Int, bitsPerSample: Int = 24, channels: Int = 2, totalSamples: Long = 96000L): ByteArray {
        val b = ByteArray(34)
        val sr = sampleRate.toLong(); val ch = (channels - 1).toLong(); val bm1 = (bitsPerSample - 1).toLong()
        b[10] = ((sr shr 12) and 0xFF).toByte(); b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (totalSamples shr 32)).toByte()
        b[14] = ((totalSamples shr 24) and 0xFF).toByte(); b[15] = ((totalSamples shr 16) and 0xFF).toByte()
        b[16] = ((totalSamples shr 8) and 0xFF).toByte(); b[17] = (totalSamples and 0xFF).toByte()
        return b
    }

    private fun flacBlock(type: Int, body: ByteArray, isLast: Boolean): ByteArray {
        val hdr = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
        val len = body.size
        return byteArrayOf(hdr, ((len shr 16) and 0xFF).toByte(), ((len shr 8) and 0xFF).toByte(), (len and 0xFF).toByte()) + body
    }

    private fun buildFlacWithVc(sampleRate: Int, bitsPerSample: Int, vararg vcEntries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        out.write(flacBlock(0, encodeStreamInfo(sampleRate, bitsPerSample), isLast = false))
        val vendor = "test".toByteArray(Charsets.UTF_8)
        val vcBody = ByteArrayOutputStream().also { v ->
            v.write(leU32(vendor.size)); v.write(vendor)
            v.write(leU32(vcEntries.size))
            for (e in vcEntries) { val eb = e.toByteArray(Charsets.UTF_8); v.write(leU32(eb.size)); v.write(eb) }
        }.toByteArray()
        out.write(flacBlock(4, vcBody, isLast = true))
        return out.toByteArray()
    }

    private class StubProbe(
        private val result: FidelityProbeResult?,
    ) : SourceFidelityProbe(contentResolver = null) {
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? = result
    }

    @Test
    fun `R1 — FlacExtractor container-native path probe NOT consulted for FLAC`() {
        // G2 update: FLAC routes through FlacExtractor (container-native), NOT SourceFidelityProbe.
        // Tags (title/artist/album/year) come from the FLAC Vorbis Comment block.
        // Audio properties (sampleRate, bitDepth) come from the FLAC STREAMINFO block.
        // The StubProbe is deliberately present but will NOT be consulted for FLAC files.
        val probeShouldNotBeCalledForFlac = StubProbe(
            FidelityProbeResult(sampleRateHz = 1, bitDepth = null, title = "PROBE_SHOULD_NOT_APPEAR")
        )
        val annalist = MediaAnnalist(
            mmrExtract = noMmr,
            sourceFidelityProbe = probeShouldNotBeCalledForFlac,
        )

        // Write a valid FLAC file with STREAMINFO (96kHz/24-bit) + Vorbis Comment tags.
        val file = tmp.newFile("song.flac")
        file.writeBytes(buildFlacWithVc(96_000, 24, "TITLE=Aria", "ARTIST=Yosi", "ALBUM=Bloom", "DATE=2014"))
        val meta = runBlocking { annalist.extractMetadata(file, "audio/flac") }

        // Tags from container Vorbis Comment block:
        assertEquals("Aria", meta.title)
        assertEquals("Yosi", meta.artist)
        assertEquals("Bloom", meta.album)
        assertEquals(2014, meta.year)
        // Audio props from STREAMINFO:
        assertEquals(24, meta.bitDepth)
        assertEquals(96_000, meta.sampleRate)
        // Probe title must NOT appear — confirms FlacExtractor used, not SourceFidelityProbe:
        assertTrue("probe title must not appear in output", meta.title != "PROBE_SHOULD_NOT_APPEAR")
    }

    @Test
    fun `R3 — null probe result falls back to filename-title without MMR`() {
        val annalist = MediaAnnalist(
            mmrExtract = noMmr, // MUST NOT be called — guards against regression to MMR fallback.
            sourceFidelityProbe = StubProbe(null),
        )

        val file: File = tmp.newFile("nameless.flac")
        val meta = runBlocking { annalist.extractMetadata(file, "audio/flac") }

        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        assertEquals(0L, meta.durationMs)
        assertNull(meta.bitDepth)
        assertNull(meta.sampleRate)
        assertNull(meta.year)
    }

    // ============================================================================
    // G1 post-audit (Errant P2-3) — MediaAnnalist DST DFF round-trip.
    //
    // Two tests, separated per Errant E2-MA-P1 (round 2):
    //
    //  1. `extractDff via DST-aware dffParse lambda surfaces DffMetadata + TrackMetadata fields`
    //     uses an INTERCEPTING `dffParse` stub typed `(InputStream, Long) -> DffMetadata?`
    //     per the Rite of the DSDIFF Counted String + Truncated Form. The lambda receives
    //     the file size and forwards to `DffContainerParser.parse(stream, fileSize)`.
    //     Asserts at both the DffMetadata level (parser-output truth) AND the TrackMetadata
    //     level (plumbing). This pins the CONTRACT SHAPE of the lambda the production wiring
    //     is expected to honor — but because the test supplies its own lambda, it does NOT
    //     detect a regression in the production default. That's the gap closed by the
    //     second test below.
    //
    //  2. `production default dffParse admits DST DFFs (Crusade G4 regression contract)`
    //     constructs `MediaAnnalist()` with NO `dffParse` argument — relying entirely on
    //     the production default. If a future refactor re-introduces a DST-rejection guard,
    //     `DffContainerParser.parse(stream, fileSize)` would throw on DST input; extractDff
    //     would fall through to fallback(), surfacing durationMs=0 and sampleRate=null. The
    //     test asserts at the TrackMetadata level.
    // ============================================================================

    @Test
    fun `extractDff surfaces DffMetadata and TrackMetadata fields for DST DFF`() {
        // Path A (Ruling 3): DffExtractor calls DffContainerParser directly; no injection.
        // Call the parser on fixture bytes to capture DffMetadata truth, then verify
        // TrackMetadata plumbing end-to-end through DffExtractor.
        val dffBytes = DstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 8623L,
            frameRate = 75,
            dstPayloadSize = 64L,
        )
        val file = tmp.newFile("dst-track.dff")
        file.writeBytes(dffBytes)

        // Capture parser output directly (Ruling 3: DffExtractor calls parser directly).
        val captured: DffContainerParser.DffMetadata? =
            file.inputStream().use { DffContainerParser.parse(it, file.length()) }

        val annalist = MediaAnnalist(
            mmrExtract = { _ -> error("MMR must NOT be called on DFF path under test") },
            sourceFidelityProbe = StubProbe(null),
        )

        val meta = runBlocking { annalist.extractMetadata(file, "audio/dff") }

        // Parser-level assertions on the captured DffMetadata.
        assertNotNull("Captured DffMetadata must not be null", captured)
        assertEquals("DST ", captured!!.compressionType)
        assertEquals(8623L, captured!!.numFrames)
        assertEquals(75, captured!!.frameRate)
        assertTrue("captured.durationMs must be > 0", captured!!.durationMs > 0)
        assertEquals(2_822_400L, captured!!.sampleRateHz)
        assertEquals(2, captured!!.channelCount)

        // TrackMetadata-level assertions (audio properties plumbed through extractDff).
        assertTrue("durationMs must be > 0", meta.durationMs > 0)
        assertEquals(2_822_400, meta.sampleRate)
        assertEquals("audio/dff", meta.mimeType)
        assertNull("bitDepth is always null for DFF (DSD is inherently 1-bit)", meta.bitDepth)
        // DSD pipeline trace P2 #2: compressionType must propagate from DffMetadata
        // through all four DFF builders (buildFromId3Dff / buildFromDiin / buildFromMmrDff /
        // buildContainerOnlyFallbackDff) to surfaced TrackMetadata. Mirrors the WVDSD
        // symmetry pattern at MediaAnnalist.kt:163.
        assertEquals(
            "TrackMetadata.compressionType must mirror DffMetadata.compressionType for DST DFF",
            "DST ",
            meta.compressionType,
        )
    }

    @Test
    fun `DffContainerParser admits DST DFFs end-to-end (Crusade G4 regression contract)`() {
        // Path A (Ruling 3): DffExtractor calls DffContainerParser.parse directly.
        // If a future refactor re-introduces DST rejection in DffContainerParser or
        // DffExtractor, durationMs=0 and sampleRate=null surface here.
        val dffBytes = DstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 8623L,
            frameRate = 75,
            dstPayloadSize = 64L,
        )
        val file = tmp.newFile("dst-default-lambda.dff")
        file.writeBytes(dffBytes)

        val annalist = MediaAnnalist(
            // mmrExtract default permitted — DFF path does not consult MMR.
            sourceFidelityProbe = StubProbe(null),
        )

        val meta = runBlocking { annalist.extractMetadata(file, "audio/dff") }

        assertTrue("durationMs > 0 (DffContainerParser admits DST DFFs end-to-end post-G4)", meta.durationMs > 0)
        assertEquals(2_822_400, meta.sampleRate)
        assertEquals("audio/dff", meta.mimeType)
    }
}
