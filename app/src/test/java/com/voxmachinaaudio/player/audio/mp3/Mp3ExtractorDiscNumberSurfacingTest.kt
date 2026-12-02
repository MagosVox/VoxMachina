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

package com.voxmachinaaudio.player.audio.mp3

import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Path-level proof that [Mp3Extractor] surfaces `discNumber` from the ID3v2 TPOS frame
 * after the Rite of the Ordinal Witness Gate 2 (TPOS Extension).
 *
 * TA1: [Mp3Extractor.decodeFromBuffers] (internal) is called directly with a
 * hand-built ID3v2 head buffer containing TPOS + TRCK frames. This exercises the full
 * adapter call-site without requiring Android Context (no withPfdInput needed).
 *
 * TA2: MP3 files with TPOS tags now surface discNumber in Cantor Obscura, enabling
 * correct multi-disc sort order for MP3 libraries.
 *
 * TA3: O-I1 — adapter surfaces discNumber verbatim (no filtering). Gate 2 closes the
 * O-I7 gap for all five ID3v2 consumer adapters.
 *
 * Rite of the Ordinal Witness — Gate 2 (TPOS Extension). P0-Logis path-level-proof closure.
 */
class Mp3ExtractorDiscNumberSurfacingTest {

    // ── ID3v2.3 frame / tag builders ─────────────────────────────────────────────

    private fun synchsafe4(n: Int): ByteArray = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(),
        ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(),
        (n and 0x7F).toByte(),
    )

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total); var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    private fun latin1Frame(id: String, text: String): ByteArray {
        val body = byteArrayOf(0x00) + text.toByteArray(Charsets.ISO_8859_1)
        return concat(id.toByteArray(Charsets.ISO_8859_1), be4(body.size), byteArrayOf(0, 0), body)
    }

    private fun buildId3v23Tag(vararg frames: ByteArray): ByteArray {
        val body = concat(*frames)
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00,
            synchsafe4(body.size)[0], synchsafe4(body.size)[1],
            synchsafe4(body.size)[2], synchsafe4(body.size)[3],
        )
        return concat(header, body)
    }

    private val nullCtx = ExtractorContext(
        context = null,
        sourceFidelityProbe = null,
        probeMmr = null,
        probeMmrUri = null,
        readAndDecodeId3v2 = null,
        readAndDecodeId3v2Uri = null,
        probeUriFor = null,
    )

    // ── Tests ────────────────────────────────────────────────────────────────────

    /**
     * TPOS=2, TRCK=5 → both surfaced by the ID3v2 adapter via decodeFromBuffers.
     * P0-Logis path-level proof for Mp3Extractor.
     */
    @Test
    fun `MP3 ID3v2 TPOS and TRCK are surfaced by adapter`() {
        val head = buildId3v23Tag(
            latin1Frame("TIT2", "Title"),
            latin1Frame("TPE1", "Artist"),
            latin1Frame("TALB", "Album"),
            latin1Frame("TRCK", "5/12"),
            latin1Frame("TPOS", "2/3"),
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head,
            tail = null,
            tailFileOffset = 0L,
            stem = "track",
            mimeType = "audio/mpeg",
            probeResult = null,
        )
        assertEquals(5, meta.trackNumber)
        assertEquals(2, meta.discNumber)
    }

    /**
     * No TPOS frame → discNumber = null (absent field, no fabrication).
     */
    @Test
    fun `MP3 ID3v2 with no TPOS yields null discNumber`() {
        val head = buildId3v23Tag(
            latin1Frame("TIT2", "Title"),
            latin1Frame("TRCK", "7"),
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head,
            tail = null,
            tailFileOffset = 0L,
            stem = "track",
            mimeType = "audio/mpeg",
            probeResult = null,
        )
        assertEquals(7, meta.trackNumber)
        assertNull(meta.discNumber)
    }
}
