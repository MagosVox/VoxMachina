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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tests for [AiffMetadataDecoder] — 80-bit IEEE-754 extended-float decode (I4)
 * and COMM/native-text decoding.
 *
 * Campaign of the Honored Witnesses — G7.
 */
class AiffMetadataDecoderTest {

    // ─────────────────────────────────────────── 80-bit extended-float decode

    @Test
    fun decode80bit_44100_exact() {
        val bytes = byteArrayOf(
            0x40.toByte(), 0x0E.toByte(),
            0xAC.toByte(), 0x44.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertEquals(44100, AiffMetadataDecoder.decode80BitExtended(bytes))
    }

    @Test
    fun decode80bit_48000_exact() {
        // exponent = 16383 + 15 = 16398 = 0x400E; mantissa = 0xBB80000000000000
        val bytes = byteArrayOf(
            0x40.toByte(), 0x0E.toByte(),
            0xBB.toByte(), 0x80.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertEquals(48000, AiffMetadataDecoder.decode80BitExtended(bytes))
    }

    @Test
    fun decode80bit_96000_exact() {
        // exponent = 16383 + 16 = 16399 = 0x400F; mantissa = 0xBB80000000000000
        val bytes = byteArrayOf(
            0x40.toByte(), 0x0F.toByte(),
            0xBB.toByte(), 0x80.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertEquals(96000, AiffMetadataDecoder.decode80BitExtended(bytes))
    }

    @Test
    fun decode80bit_192000_exact() {
        // exponent = 16383 + 17 = 16400 = 0x4010; mantissa = 0xBB80000000000000
        val bytes = byteArrayOf(
            0x40.toByte(), 0x10.toByte(),
            0xBB.toByte(), 0x80.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertEquals(192000, AiffMetadataDecoder.decode80BitExtended(bytes))
    }

    @Test
    fun decode80bit_inf_nan_exponent_rejected() {
        val bytes = byteArrayOf(
            0x7F.toByte(), 0xFF.toByte(),
            0x80.toByte(), 0x00.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertNull(AiffMetadataDecoder.decode80BitExtended(bytes))
    }

    @Test
    fun decode80bit_denormal_mantissa_msb_zero_rejected() {
        // exponent ok but mantissa MSB == 0 → denormal reject
        val bytes = byteArrayOf(
            0x40.toByte(), 0x0E.toByte(),
            0x2C.toByte(), 0x44.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertNull(AiffMetadataDecoder.decode80BitExtended(bytes))
    }

    @Test
    fun decode80bit_truncated_returns_null() {
        assertNull(AiffMetadataDecoder.decode80BitExtended(ByteArray(9)))
    }

    // ─────────────────────────────────────────── COMM body

    private fun commBody(
        channels: Int,
        numSampleFrames: Long,
        sampleSize: Int,
        sampleRateBytes: ByteArray,
        aifcType: String? = null,
    ): ByteArray {
        val out = ByteBuffer.allocate(if (aifcType == null) 18 else 22).order(ByteOrder.BIG_ENDIAN)
        out.putShort(channels.toShort())
        out.putInt(numSampleFrames.toInt())
        out.putShort(sampleSize.toShort())
        out.put(sampleRateBytes)
        if (aifcType != null) out.put(aifcType.toByteArray(Charsets.US_ASCII))
        return out.array()
    }

    private fun sampleRate44100(): ByteArray = byteArrayOf(
        0x40.toByte(), 0x0E.toByte(),
        0xAC.toByte(), 0x44.toByte(),
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    )

    @Test
    fun aiff_comm_parses_fidelity() {
        val body = commBody(2, 44100L * 4, 16, sampleRate44100())
        val tags = AiffMetadataDecoder.decode("AIFF", body, null, null, null, null)
        assertNotNull(tags)
        val comm = tags!!.commFidelity!!
        assertEquals(44100, comm.sampleRate)
        assertEquals(16, comm.bitDepth)
        assertEquals(2, comm.numChannels)
        assertEquals(44100L * 4, comm.numSampleFrames)
        assertNull(comm.aifcCompressionType)
        assertEquals(true, comm.isPcmEquivalent)
    }

    @Test
    fun aifc_comm_with_sowt_is_pcm_equivalent_bitdepth_present() {
        val body = commBody(2, 88200L, 24, sampleRate44100(), aifcType = "sowt")
        val tags = AiffMetadataDecoder.decode("AIFC", body, null, null, null, null)
        val comm = tags!!.commFidelity!!
        assertEquals(24, comm.bitDepth)
        assertEquals("sowt", comm.aifcCompressionType)
        assertEquals(true, comm.isPcmEquivalent)
    }

    @Test
    fun aifc_comm_with_alaw_is_lossy_bitdepth_null() {
        val body = commBody(1, 8000L, 8, sampleRate44100(), aifcType = "alaw")
        val tags = AiffMetadataDecoder.decode("AIFC", body, null, null, null, null)
        val comm = tags!!.commFidelity!!
        assertNull(comm.bitDepth)
        assertEquals("alaw", comm.aifcCompressionType)
        assertEquals(false, comm.isPcmEquivalent)
    }

    @Test
    fun truncated_comm_returns_null() {
        assertNull(AiffMetadataDecoder.decode("AIFF", ByteArray(10), null, null, null, null))
    }

    @Test
    fun aifc_comm_too_short_for_4cc_returns_null() {
        val body = commBody(2, 1000L, 16, sampleRate44100())  // 18 bytes, no AIFC 4CC
        assertNull(AiffMetadataDecoder.decode("AIFC", body, null, null, null, null))
    }

    // ─────────────────────────────────────────── native text

    @Test
    fun two_source_independence_text_survives_truncated_comm() {
        // G7 post-audit Adnector-P1 closure 2026-05-13: malformed COMM must NOT
        // discard NAME/AUTH/ANNO. RiffInfoDecoder analog (G6: native text survives
        // truncated fmt). Charter A1 — witness emits what it has.
        val tags = AiffMetadataDecoder.decode(
            "AIFF",
            commBody = ByteArray(10),  // truncated — decodeComm returns null
            nameBody = "Title".toByteArray(Charsets.ISO_8859_1),
            authBody = "Artist".toByteArray(Charsets.ISO_8859_1),
            copyBody = null,
            annoBody = null,
        )
        assertNotNull("truncated COMM with valid NAME/AUTH must still surface text", tags)
        assertEquals("Title", tags!!.title)
        assertEquals("Artist", tags.artist)
        assertNull("commFidelity must be null when COMM truncated", tags.commFidelity)
    }

    @Test
    fun all_sources_null_returns_null() {
        // Two-source independence corollary: when EVERY witness is null, the
        // decoder yields null (nothing to say). Charter A1.
        assertNull(AiffMetadataDecoder.decode("AIFF", null, null, null, null, null))
    }

    @Test
    fun name_auth_anno_decoded_iso_trimmed() {
        val body = commBody(2, 1000L, 16, sampleRate44100())
        val tags = AiffMetadataDecoder.decode(
            "AIFF", body,
            nameBody = "Title  ".toByteArray(Charsets.ISO_8859_1),
            authBody = "Artist".toByteArray(Charsets.ISO_8859_1) + 0,
            copyBody = "(c) 2024 Studio".toByteArray(Charsets.ISO_8859_1),
            annoBody = "Some comment".toByteArray(Charsets.ISO_8859_1),
        )!!
        assertEquals("Title", tags.title)
        assertEquals("Artist", tags.artist)
        assertEquals(2024, tags.year)
        assertEquals("Some comment", tags.comment)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U3 year-guard proof — Rite of the Single Tongue — G1/U3 (Logis P0 closure).
    // parseYear (fed from the (c) copyright chunk) routes through asValidYear;
    // these pin the out-of-range/in-range boundary at the real parseYear call site.
    // Prior to U3 this site was completely unguarded.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun year_from_copyright_0042_out_of_plausible_range_returns_null() {
        val body = commBody(2, 1000L, 16, sampleRate44100())
        val tags = AiffMetadataDecoder.decode(
            "AIFF", body,
            nameBody = null, authBody = null,
            copyBody = "(c) 0042 Studio".toByteArray(Charsets.ISO_8859_1),
            annoBody = null,
        )
        assertNull(
            "U3: a 4-digit run parsing to 42 is out of the 1000..9999 plausible-year range " +
                "and must be nulled by asValidYear at the parseYear call site",
            tags?.year,
        )
    }

    @Test
    fun year_from_copyright_1998_in_range_survives() {
        val body = commBody(2, 1000L, 16, sampleRate44100())
        val tags = AiffMetadataDecoder.decode(
            "AIFF", body,
            nameBody = null, authBody = null,
            copyBody = "(c) 1998 Studio".toByteArray(Charsets.ISO_8859_1),
            annoBody = null,
        )!!
        assertEquals(1998, tags.year)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U1 real-decoder proof — Rite of the Single Tongue — G1/U1 (Logis P0 closure).
    // NAME/AUTH route through normalizeTagText; ANNO (comment) is exempt (free-text
    // annotation displayed verbatim, same class as cuesheet). Note: decodeIso stops
    // at the FIRST internal NUL (defensive terminator handling) before
    // normalizeTagText ever runs — so, as with RiffInfoDecoder, the "NUL-joined
    // multi-value" half of normalizeTagText is structurally unreachable here. The
    // control-byte-stripping half IS reachable: an embedded control byte (< 0x20,
    // not 0x00) survives decodeIso and must be stripped by normalizeTagText.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun NAME_title_with_embedded_control_byte_is_stripped_by_normalizeTagText() {
        val body = commBody(2, 1000L, 16, sampleRate44100())
        val nameBytes = byteArrayOf('R'.code.toByte(), 'o'.code.toByte(), 0x01, 'c'.code.toByte(), 'k'.code.toByte())
        val tags = AiffMetadataDecoder.decode(
            "AIFF", body,
            nameBody = nameBytes, authBody = null, copyBody = null, annoBody = null,
        )!!
        assertEquals(
            "U1: embedded control byte (0x01) in NAME text must be stripped by normalizeTagText",
            "Rock",
            tags.title,
        )
    }

    @Test
    fun AUTH_artist_with_embedded_control_byte_is_stripped_by_normalizeTagText() {
        val body = commBody(2, 1000L, 16, sampleRate44100())
        val authBytes = "Pink".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x1F) +
            "Floyd".toByteArray(Charsets.ISO_8859_1)
        val tags = AiffMetadataDecoder.decode(
            "AIFF", body,
            nameBody = null, authBody = authBytes, copyBody = null, annoBody = null,
        )!!
        assertEquals("PinkFloyd", tags.artist)
    }

    @Test
    fun ANNO_comment_with_embedded_control_byte_is_NOT_stripped_exempt_free_text() {
        // ANNO is exempt from normalizeTagText — same class as cuesheet/APIC description.
        // decodeIso's trailing-NUL/whitespace trim still applies; the internal control
        // byte (not NUL, not whitespace) survives untouched in the comment field.
        val body = commBody(2, 1000L, 16, sampleRate44100())
        val annoBytes = "Note".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x01) +
            "Here".toByteArray(Charsets.ISO_8859_1)
        val tags = AiffMetadataDecoder.decode(
            "AIFF", body,
            nameBody = null, authBody = null, copyBody = null, annoBody = annoBytes,
        )!!
        assertEquals(
            "ANNO is exempt from normalizeTagText — the control byte must survive verbatim",
            "Note" + 0x01.toChar() + "Here",
            tags.comment,
        )
    }

    /**
     * Negative control (load-bearing — proves [NAME_title_with_embedded_control_byte_is_stripped_by_normalizeTagText]
     * is not vacuous): without normalizeTagText, decodeIso's raw ISO-8859-1 decode of the
     * control bytes is a NON-EMPTY string (unprintable characters do not blank-fold on
     * their own — only normalizeTagText's `.trim().ifBlank { null }` does that), so
     * [AiffTags.title] would surface as that raw string, not null, without the fix.
     */
    @Test
    fun NAME_all_control_bytes_raw_payload_is_non_empty_proving_null_comes_from_normalization() {
        val raw = byteArrayOf(0x01, 0x02, 0x03)
        assertEquals(
            "sanity: the raw payload must be non-empty so the sibling assertion's null " +
                "result is attributable to normalizeTagText, not an empty input",
            3,
            String(raw, Charsets.ISO_8859_1).length,
        )
        val body = commBody(2, 1000L, 16, sampleRate44100())
        val tags = AiffMetadataDecoder.decode(
            "AIFF", body,
            nameBody = raw, authBody = null, copyBody = null, annoBody = null,
        )
        assertNull(tags?.title)
    }
}
