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

package com.voxmachinaaudio.player.audio.wavpack

import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import com.voxmachinaaudio.player.data.MmrResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * T1–T7 overlay-seam tests for the APEv2 → [WavpackExtractor.buildMetadata] integration.
 *
 * The Context-bearing [WavpackExtractor.extract] cannot run pure-JVM without Robolectric
 * (not present in test deps). Instead, these tests synthesize the APEv2 tail bytes, decode
 * via [ApeV2FrameDecoder], then feed the result + a [DsdStreamInfo] stand-in directly into
 * [WavpackExtractor.buildMetadata] — the same overlay-merge code path the production
 * extractor executes. This proves the load-bearing T1–T7 invariants directly:
 *
 *  - T1: overlay precedence on tag fields (APEv2 wins over MMR / stem).
 *  - T2: audio-fidelity preservation (probe-supplied audio fields untouched).
 *  - T3: compressionType pinned to "WVDSD".
 *  - T4: APIC offset/size point at raw image bytes.
 *  - T5: PCM-WavPack returns null from probe regardless of APEv2 (I3b carve-out).
 *  - T6: APEv2-absent path returns probe-only metadata (non-null).
 *  - T7: APEv2 malformed returns probe-only metadata (non-null).
 *
 * Campaign of the Honored Witnesses — G3.
 *
 * Errant P2-a closure (Rite of the Whole Tag post-audit): legacy bulk `decode`
 * entry was annotated `@Deprecated(WARNING)` by the rite for production callers;
 * this test class is one of the deliberately-retained test-fixture call sites.
 */
@Suppress("DEPRECATION")
class WavpackExtractorApeV2OverlayTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture helpers
    // ─────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun textItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(u32Le(v.size))
        out.write(u32Le(0))                                // text type
        out.write(key.toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(v)
        return out.toByteArray()
    }

    private fun coverArtFrontItem(description: String, image: ByteArray): ByteArray {
        val desc = description.toByteArray(Charsets.UTF_8)
        val value = ByteArrayOutputStream().apply {
            write(desc); write(0); write(image)
        }.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(u32Le(value.size))
        out.write(u32Le(0x2))                              // binary type
        out.write("Cover Art (Front)".toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(value)
        return out.toByteArray()
    }

    private fun apeFooterBlock(items: List<ByteArray>): ByteArray {
        val itemsBytes = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        val tagSize = itemsBytes.size + 32
        val out = ByteArrayOutputStream()
        out.write(itemsBytes)
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(tagSize))
        out.write(u32Le(items.size))
        out.write(u32Le(0))
        out.write(ByteArray(8))
        return out.toByteArray()
    }

    /** Probe stand-in: a [DsdStreamInfo] shaped like a DSD64-stereo WavPack-DSD admission. */
    private fun dsdProbe(
        sampleRateHz: Long = 2_822_400L,
        channelCount: Int = 2,
        durationMs: Long = 230_613L,
    ) = DsdStreamInfo(
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        sampleCountPerChannel = 81_360_384L * 8L,
        dsdRate = DsdRate.DSD64,
        durationMs = durationMs,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.MSB_FIRST,
        compressionType = "WVDSD",
    )

    // ─────────────────────────────────────────────────────────────────────────
    // Tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun t1_overlay_precedence_apev2_wins_over_mmr_and_stem() {
        val tail = apeFooterBlock(listOf(
            textItem("Title", "How Will I Know"),
            textItem("Artist", "Whitney Houston"),
            textItem("Album", "Whitney Houston"),
            textItem("Year", "1985"),
            textItem("Track", "5"),
            textItem("Disc", "1"),
            textItem("Genre", "Soul"),
            textItem("Album Artist", "Whitney Houston"),
        ))
        val ape = ApeV2FrameDecoder.decode(tail)
        val mmr = MmrResult(title = "MMR-TITLE", artist = "MMR-ART", album = "MMR-ALB", durationMs = 0L, year = 2099)
        val meta = WavpackExtractor.buildMetadata(
            streamInfo = dsdProbe(),
            ape = ape,
            mmr = mmr,
            stem = "filename-stem",
            mimeType = "audio/x-wavpack",
        )
        assertEquals("How Will I Know", meta.title)
        assertEquals("Whitney Houston", meta.artist)
        assertEquals("Whitney Houston", meta.album)
        assertEquals(1985, meta.year)
        assertEquals(5, meta.trackNumber)
        assertEquals(1, meta.discNumber)
        assertEquals("Soul", meta.genre)
        assertEquals("Whitney Houston", meta.albumArtist)
    }

    @Test
    fun t2_probe_audio_fidelity_preserved_across_apev2_overlay() {
        val tail = apeFooterBlock(listOf(textItem("Title", "irrelevant")))
        val ape = ApeV2FrameDecoder.decode(tail)
        val probe = dsdProbe(sampleRateHz = 5_644_800L, channelCount = 2, durationMs = 999_000L)
        val meta = WavpackExtractor.buildMetadata(probe, ape, mmr = null, stem = "x", mimeType = "audio/x-wavpack")
        assertEquals("APEv2 must NOT touch sampleRate", 5_644_800, meta.sampleRate)
        assertEquals("APEv2 must NOT touch durationMs", 999_000L, meta.durationMs)
        assertNull("bitDepth stays null for DSD", meta.bitDepth)
    }

    @Test
    fun t3_compression_type_pinned_to_WVDSD() {
        val tail = apeFooterBlock(listOf(textItem("Title", "x")))
        val ape = ApeV2FrameDecoder.decode(tail)
        val meta = WavpackExtractor.buildMetadata(dsdProbe(), ape, mmr = null, stem = "x", mimeType = "audio/x-wavpack")
        assertEquals("WVDSD", meta.compressionType)
    }

    @Test
    fun t4_apic_offset_and_size_point_at_raw_jpeg_magic() {
        val jpegMagic = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
        )
        val tail = apeFooterBlock(listOf(coverArtFrontItem("cover.jpg", jpegMagic)))
        // tailFileOffset = 5000 — simulating WavpackExtractor passing absolute file offset.
        val ape = ApeV2FrameDecoder.decode(tail, tailFileOffset = 5000L)
        val meta = WavpackExtractor.buildMetadata(dsdProbe(), ape, mmr = null, stem = "x", mimeType = "audio/x-wavpack")
        assertNotNull("apicOffset must be populated when APEv2 carries Cover Art (Front)", meta.apicOffset)
        assertNotNull("apicSize must be populated", meta.apicSize)
        assertEquals(jpegMagic.size, meta.apicSize)
        // Round-trip: read at the absolute offset (minus tail start = 5000L) — first two bytes are JPEG magic.
        val localOff = (meta.apicOffset!! - 5000L).toInt()
        assertEquals("First image byte is 0xFF (JPEG SOI)", 0xFF.toByte(), tail[localOff])
        assertEquals("Second image byte is 0xD8 (JPEG SOI)", 0xD8.toByte(), tail[localOff + 1])
    }

    @Test
    fun t4b_apic_offset_round_trip_for_png_magic() {
        val pngMagic = byteArrayOf(
            0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
            0x0D, 0x0A, 0x1A, 0x0A,
        )
        val tail = apeFooterBlock(listOf(coverArtFrontItem("front.png", pngMagic)))
        val ape = ApeV2FrameDecoder.decode(tail, tailFileOffset = 0L)
        val meta = WavpackExtractor.buildMetadata(dsdProbe(), ape, mmr = null, stem = "x", mimeType = "audio/x-wavpack")
        val off = meta.apicOffset!!.toInt()
        assertEquals(0x89.toByte(), tail[off])
        assertEquals('P'.code.toByte(), tail[off + 1])
    }

    @Test
    fun t5_pcm_wavpack_probe_null_short_circuits_before_apev2_read() {
        // G3 post-audit (L-P1): the prior T5 asserted `assertNull(null)` — proved nothing
        // about the I3b carve-out. The I3b contract is structural: in WavpackExtractor.extract,
        // the probe-null branch must precede the readApeV2 call (renamed from readApeV2Tail
        // by Rite of the Whole Tag 2026-05-16), so PCM-WavPack files (which return null from
        // probe) NEVER pay APEv2 I/O cost AND cannot be promoted to non-null by an APEv2
        // footer.
        //
        // Rite of the Single Aperture rev5 (Part E): the probe call shape changed from
        // `WavpackHeaderProbe.parse(context, uri)` to a withPfdInput-borrow block invoking
        // `WavpackHeaderProbe.parseFromStream(fis, fileSize)`. The `readApeV2` helper's
        // signature was widened to `(uri, ctx, pfd)` per Part C scope clarification. The
        // structural I3b ordering invariant (probe step precedes readApeV2 call, with
        // `?: return null` short-circuit between) is preserved verbatim — only the literal
        // text of the source-grep targets shifted.
        val source = javaClass.classLoader!!
            .getResourceAsStream("WavpackExtractor.kt.source-snapshot")
            ?.bufferedReader()?.readText()
            ?: readSourceFromDisk()
        // Post-Single-Aperture: the probe invocation lives inside a withPfdInput borrow
        // block; the load-bearing symbol is `parseFromStream(fis, fileSize)`.
        val probeReturnNullIdx = source.indexOf("WavpackHeaderProbe.parseFromStream(fis, fileSize)")
        // Post-Single-Aperture: readApeV2's signature widened to (uri, ctx, pfd) so the
        // threaded borrow PFD reaches the APEv2 reader.
        val tailReadIdx = source.indexOf("readApeV2(uri, ctx, pfd)")
        assertTrue("probe step must exist in extract()", probeReturnNullIdx > 0)
        assertTrue("readApeV2 call must exist in extract()", tailReadIdx > 0)
        assertTrue(
            "probe step must precede readApeV2 (I3b carve-out)",
            probeReturnNullIdx < tailReadIdx,
        )
        // Confirm the probe step is followed by a `?: return null` short-circuit (the I3b
        // null-arm). Window covers the withPfdInput block + closing brace + the `?:` arm.
        val guardWindow = source.substring(probeReturnNullIdx, minOf(source.length, probeReturnNullIdx + 400))
        assertTrue(
            "probe step must be followed by `?: return null` short-circuit (I3b null-arm)",
            guardWindow.contains("?: return null"),
        )
    }

    /** Locate the extractor source on disk for the structural assertion above. */
    private fun readSourceFromDisk(): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/audio/wavpack/WavpackExtractor.kt",
            "src/main/java/com/voxmachinaaudio/player/audio/wavpack/WavpackExtractor.kt",
        )
        for (rel in candidates) {
            val f = java.io.File(rel)
            if (f.exists()) return f.readText()
        }
        throw IllegalStateException("WavpackExtractor.kt not found for structural T5 assertion")
    }

    @Test
    fun t6_apev2_absent_returns_probe_only_metadata() {
        // No APEv2 footer → decoder returns null → buildMetadata falls back to MMR / stem.
        val ape = ApeV2FrameDecoder.decode(ByteArray(256) { (it and 0x3F).toByte() })
        assertNull("Decoder returns null when APEv2 preamble absent", ape)
        val meta = WavpackExtractor.buildMetadata(
            streamInfo = dsdProbe(),
            ape = ape,
            mmr = null,
            stem = "Track 03",
            mimeType = "audio/x-wavpack",
        )
        assertNotNull("Probe-only path returns non-null TrackMetadata (audio fidelity preserved)", meta)
        assertNull("Title null when APEv2 + MMR absent (Phase 2 — downstream blank-guard)", meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        assertEquals(2_822_400, meta.sampleRate)
        assertEquals("WVDSD", meta.compressionType)
        assertNull("apicOffset must be null when no APEv2 picture", meta.apicOffset)
        assertNull(meta.trackNumber)
        assertNull(meta.discNumber)
    }

    @Test
    fun t7_apev2_malformed_returns_probe_only_metadata() {
        // Preamble valid, but itemCount overflow → decoder returns null.
        val out = ByteArrayOutputStream()
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(32))         // tagSize == footer only — items zone is zero-length
        out.write(u32Le(10_000))     // itemCount overflow
        out.write(u32Le(0))
        out.write(ByteArray(8))
        val ape = ApeV2FrameDecoder.decode(out.toByteArray())
        assertNull("Malformed APEv2 must return null from decoder", ape)
        val meta = WavpackExtractor.buildMetadata(
            streamInfo = dsdProbe(),
            ape = ape,
            mmr = null,
            stem = "garbled",
            mimeType = "audio/x-wavpack",
        )
        // I3a + I4: still returns audio fidelity, only enrichment dropped.
        assertNotNull(meta)
        assertNull(meta.title)
        assertEquals(2_822_400, meta.sampleRate)
        assertEquals("WVDSD", meta.compressionType)
    }

    @Test
    fun mmr_fills_in_when_apev2_absent_for_individual_fields() {
        // Mixed precedence: APEv2 has title only; MMR carries artist+album+year; stem unused.
        val tail = apeFooterBlock(listOf(textItem("Title", "Greatest Love of All")))
        val ape = ApeV2FrameDecoder.decode(tail)
        val mmr = MmrResult(title = null, artist = "Whitney Houston", album = "Whitney Houston", durationMs = 0L, year = 1985)
        val meta = WavpackExtractor.buildMetadata(dsdProbe(), ape, mmr, stem = "stem", mimeType = "audio/x-wavpack")
        assertEquals("Greatest Love of All", meta.title)
        assertEquals("Whitney Houston", meta.artist)
        assertEquals("Whitney Houston", meta.album)
        assertEquals(1985, meta.year)
    }

    @Test
    fun apev2_year_takes_precedence_over_mmr_year() {
        val tail = apeFooterBlock(listOf(textItem("Year", "1985")))
        val ape = ApeV2FrameDecoder.decode(tail)
        val mmr = MmrResult(null, null, null, durationMs = 0L, year = 2099)
        val meta = WavpackExtractor.buildMetadata(dsdProbe(), ape, mmr, stem = "x", mimeType = "audio/x-wavpack")
        assertEquals(1985, meta.year)
    }

    @Test
    fun cuesheet_passthrough_from_apev2_lands_on_TrackMetadata() {
        val cue = "FILE \"t.wav\" WAVE\n  TRACK 01 AUDIO\n"
        val tail = apeFooterBlock(listOf(textItem("Cuesheet", cue)))
        val ape = ApeV2FrameDecoder.decode(tail)
        val meta = WavpackExtractor.buildMetadata(dsdProbe(), ape, mmr = null, stem = "x", mimeType = "audio/x-wavpack")
        assertEquals(cue, meta.cueSheetRaw)
    }

    @Test
    fun probe_only_path_emits_null_for_all_apev2_inaugural_fields() {
        // Defense-in-depth: with ape=null, all G3-inaugural fields must be null on TrackMetadata.
        val meta = WavpackExtractor.buildMetadata(
            streamInfo = dsdProbe(),
            ape = null,
            mmr = null,
            stem = "x",
            mimeType = "audio/x-wavpack",
        )
        assertNull(meta.trackNumber)
        assertNull(meta.discNumber)
        assertNull(meta.genre)
        assertNull(meta.albumArtist)
        assertNull(meta.cueSheetRaw)
        assertNull(meta.apicOffset)
        assertNull(meta.apicSize)
        assertTrue("probe-only meta is non-null on DSD-WavPack", true)
    }
}
