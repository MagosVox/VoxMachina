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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the DSDIFF Counted String + Truncated Form — MediaAnnalist album-mining seam.
 *
 * Covers T12 (file-path album surfaced from COMT), T13 (multi-comment first-match-wins),
 * T14 (fallback to `<unknown>` when COMT absent or no matching comment). The URI-native
 * path (extractDffUri) is verified by I7 seam-symmetry invariant; the file-path tests
 * exercise the same `mineSacdExtractAlbum` + `buildFromDiin*` logic.
 *
 * **Path A (Ruling 3):** DffExtractor calls DffContainerParser directly. No parser injection.
 * Tests supply real DFF fixture bytes via [buildDff] with [rawComments] for multi-comment
 * scenarios (first-match-wins and no-match fallback).
 */
class MediaAnnalistDsdiffAlbumTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val noMmr: (String) -> MmrResult = { error("MMR must NOT be called on this path") }

    private class StubProbe(
        private val result: FidelityProbeResult?,
    ) : SourceFidelityProbe(contentResolver = null) {
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? = result
    }

    // -------------------------------------------------------------------------
    // Byte-array utilities (shared with ExtractorSnapshotTest pattern)
    // -------------------------------------------------------------------------

    private fun beI16(n: Int): ByteArray = ByteBuffer.allocate(2)
        .order(ByteOrder.BIG_ENDIAN).putShort(n.toShort()).array()

    private fun beI32(n: Int): ByteArray = ByteBuffer.allocate(4)
        .order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun beI64(n: Long): ByteArray = ByteBuffer.allocate(8)
        .order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

    // -------------------------------------------------------------------------
    // DFF fixture builder
    // -------------------------------------------------------------------------

    /**
     * Build a minimal DFF/DSDIFF file with optional DIIN (title+artist) and COMT chunks.
     *
     * [rawComments] is a list of full comment-text strings. When provided, a COMT chunk
     * with one entry per string is written — this supports multi-comment first-match-wins
     * tests (T13) and no-match fallback tests (T14b) that need multiple entries.
     *
     * [albumViaComt] is a convenience shorthand: when non-null it adds a single comment
     * `"Material ripped from SACD: <album>"`. Mutually exclusive with [rawComments]; use
     * [rawComments] for multi-comment scenarios.
     *
     * CMPR body = compressionType(4) only (subSize=4 < 5 → count-byte check skipped).
     */
    private fun buildDff(
        sampleRateHz: Long = 2_822_400L,
        channelCount: Int = 2,
        compressionType: String = "DSD ",
        title: String? = "Tail Title",
        artist: String? = "Tail Artist",
        albumViaComt: String? = null,
        rawComments: List<String>? = null,
    ): ByteArray {
        require(compressionType.length == 4) { "compressionType must be exactly 4 bytes" }
        require(albumViaComt == null || rawComments == null) {
            "albumViaComt and rawComments are mutually exclusive"
        }

        fun ByteArrayOutputStream.writeIffChunk(id: String, body: ByteArray) {
            write(ascii(id))
            write(beI64(body.size.toLong()))
            write(body)
            if (body.size % 2 != 0) write(0)
        }

        // PROP chunk
        val propBody = ByteArrayOutputStream()
        propBody.write(ascii("SND "))
        propBody.writeIffChunk("FS  ", beI32(sampleRateHz.toInt()))
        propBody.writeIffChunk("CHNL", beI16(channelCount))
        propBody.writeIffChunk("CMPR", ascii(compressionType))

        val formBody = ByteArrayOutputStream()
        formBody.write(ascii("DSD "))
        formBody.writeIffChunk("PROP", propBody.toByteArray())

        // Optional DIIN chunk
        if (title != null || artist != null) {
            val diinBody = ByteArrayOutputStream()
            if (title != null) {
                val t = ascii(title)
                val ditiBody = ByteArrayOutputStream()
                ditiBody.write(beI32(t.size)); ditiBody.write(t)
                if (t.size % 2 != 0) ditiBody.write(0)
                diinBody.writeIffChunk("DITI", ditiBody.toByteArray())
            }
            if (artist != null) {
                val a = ascii(artist)
                val diarBody = ByteArrayOutputStream()
                diarBody.write(beI32(a.size)); diarBody.write(a)
                if (a.size % 2 != 0) diarBody.write(0)
                diinBody.writeIffChunk("DIAR", diarBody.toByteArray())
            }
            formBody.writeIffChunk("DIIN", diinBody.toByteArray())
        }

        // Optional COMT chunk
        val commentTexts: List<String>? = when {
            albumViaComt != null -> listOf("Material ripped from SACD: $albumViaComt")
            rawComments != null -> rawComments
            else -> null
        }
        if (commentTexts != null) {
            val comtBody = ByteArrayOutputStream()
            comtBody.write(beI16(commentTexts.size))
            for (text in commentTexts) {
                val textBytes = ascii(text)
                // Comment entry header: year(2)+month(1)+day(1)+hour(1)+min(1)+cmtType(2)+cmtRef(2)+count(4)
                comtBody.write(beI16(2022))
                comtBody.write(byteArrayOf(5, 13, 0, 0))
                comtBody.write(beI16(3))
                comtBody.write(beI16(0))
                comtBody.write(beI32(textBytes.size))
                comtBody.write(textBytes)
                if (textBytes.size % 2 != 0) comtBody.write(0)
            }
            formBody.writeIffChunk("COMT", comtBody.toByteArray())
        }

        // DSD data chunk (minimal 64-byte payload)
        formBody.writeIffChunk("DSD ", ByteArray(64))

        val formBodyBytes = formBody.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(ascii("FRM8"))
        out.write(beI64(formBodyBytes.size.toLong()))
        out.write(formBodyBytes)
        return out.toByteArray()
    }

    // ── T12 — sacd_extract album convention surfaces through extractDff ─────────

    @Test
    fun `T12 -- COMT sacd_extract album mined into TrackMetadata album`() {
        // Real DFF bytes — DIIN provides title+artist; COMT provides album via sacd_extract
        // convention. DffExtractor calls DffContainerParser directly (Path A — Ruling 3).
        val dffBytes = buildDff(
            title = "Tail Title",
            artist = "Tail Artist",
            albumViaComt = "Axis: Bold As Love",
        )
        val file = tmp.newFile("track.dff")
        file.writeBytes(dffBytes)

        val annalist = MediaAnnalist(
            mmrExtract = noMmr,
            sourceFidelityProbe = StubProbe(null),
        )
        val meta = runBlocking { annalist.extractMetadata(file, "audio/dff") }
        assertEquals("Axis: Bold As Love", meta.album)
    }

    // ── T13 — Multi-comment first-match-wins ────────────────────────────────────

    @Test
    fun `T13 -- multi-comment COMT first match wins`() {
        // Three COMT entries: first two match the sacd_extract prefix, third does not.
        // mineSacdExtractAlbum must return "Album A" (first match).
        val dffBytes = buildDff(
            title = "Tail Title",
            artist = "Tail Artist",
            rawComments = listOf(
                "Material ripped from SACD: Album A",
                "Material ripped from SACD: Album B",
                "Provenance: SACD extract 0.3.9.3",
            ),
        )
        val file = tmp.newFile("track.dff")
        file.writeBytes(dffBytes)

        val annalist = MediaAnnalist(
            mmrExtract = noMmr,
            sourceFidelityProbe = StubProbe(null),
        )
        val meta = runBlocking { annalist.extractMetadata(file, "audio/dff") }
        assertEquals("Album A", meta.album)
    }

    // ── T14 — Fallback to <unknown> when COMT absent or no matching comment ────

    @Test
    fun `T14a -- comments=null yields unknown album`() {
        // No COMT chunk at all. DIIN has title+artist but no album → container-only album.
        val dffBytes = buildDff(
            title = "Tail Title",
            artist = "Tail Artist",
            albumViaComt = null,
            rawComments = null,
        )
        val file = tmp.newFile("track.dff")
        file.writeBytes(dffBytes)

        val annalist = MediaAnnalist(
            mmrExtract = noMmr,
            sourceFidelityProbe = StubProbe(null),
        )
        val meta = runBlocking { annalist.extractMetadata(file, "audio/dff") }
        assertNull(meta.album)
    }

    @Test
    fun `T14b -- COMT present but no matching comment yields unknown album`() {
        // Two COMT entries; neither carries the "Material ripped from SACD: " prefix.
        // mineSacdExtractAlbum returns null → album falls back to <unknown>.
        val dffBytes = buildDff(
            title = "Tail Title",
            artist = "Tail Artist",
            rawComments = listOf(
                "Provenance: SACD extract 0.3.9.3",
                "DstEncUi 4.0.3",
            ),
        )
        val file = tmp.newFile("track.dff")
        file.writeBytes(dffBytes)

        val annalist = MediaAnnalist(
            mmrExtract = noMmr,
            sourceFidelityProbe = StubProbe(null),
        )
        val meta = runBlocking { annalist.extractMetadata(file, "audio/dff") }
        assertNull(meta.album)
    }

    @Test
    fun `T14c -- empty COMT (emptyList) yields unknown album`() {
        // Zero-entry COMT: numComments = 0. No entries to iterate; album = <unknown>.
        val dffBytes = buildDff(
            title = "Tail Title",
            artist = "Tail Artist",
            rawComments = emptyList(),
        )
        val file = tmp.newFile("track.dff")
        file.writeBytes(dffBytes)

        val annalist = MediaAnnalist(
            mmrExtract = noMmr,
            sourceFidelityProbe = StubProbe(null),
        )
        val meta = runBlocking { annalist.extractMetadata(file, "audio/dff") }
        assertNull(meta.album)
    }
}
