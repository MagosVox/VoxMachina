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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for TPOS (disc number) parsing in [Id3v2FrameDecoder].
 *
 * All fixtures are built programmatically. Tests mirror the existing TRCK test
 * discipline in [Id3v2FrameDecoderTest] — same edge-case coverage applied to
 * the new TPOS / TPA arm.
 *
 * TA1 (what is tested): [Id3v2FrameDecoder.decode] correctly parses the TPOS
 * frame (ID3v2.3/2.4) and TPA frame (ID3v2.2), producing the integer disc
 * number in [Id3v2Tags.discNumber].
 *
 * TA2 (user-observable behavior): Multi-disc box sets encoded with TPOS tags
 * now surface discNumber in Cantor Obscura, enabling correct disc+track sort
 * order rather than filename-stem fallback.
 *
 * TA3 (invariants): TPOS parsing is identical in shape to TRCK parsing:
 *   `raw?.substringBefore('/')?.trim()?.toIntOrNull()`. Malformed input → null.
 *   Empty frame → null via existing [Id3v2FrameDecoder] decodeTextFrame guard.
 *
 * Rite of the Ordinal Witness — Gate 2 (TPOS Extension).
 */
class Id3v2FrameDecoderTposTest {

    // ── Fixture builders ─────────────────────────────────────────────────────────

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

    private fun be3(n: Int): ByteArray = byteArrayOf(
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

    /** Build an ID3v2.3 (4-byte ID, big-endian size, 2-byte flags) text frame. */
    private fun frame3(id: String, body: ByteArray): ByteArray =
        concat(id.toByteArray(Charsets.ISO_8859_1), be4(body.size), byteArrayOf(0, 0), body)

    /** Build an ID3v2.2 (3-byte ID, 3-byte big-endian size) text frame. */
    private fun frame2(id: String, body: ByteArray): ByteArray =
        concat(id.toByteArray(Charsets.ISO_8859_1), be3(body.size), body)

    /** Assemble a complete ID3v2 tag chunk (major version 2, 3, or 4). */
    private fun buildTag(majorVersion: Int, frames: ByteArray): ByteArray {
        val sizeBytes = synchsafe4(frames.size)
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            majorVersion.toByte(), 0x00, 0x00,
            sizeBytes[0], sizeBytes[1], sizeBytes[2], sizeBytes[3],
        )
        return concat(header, frames)
    }

    /** Latin-1 text frame body: encoding byte 0x00 + ISO-8859-1 text. */
    private fun latin1(text: String): ByteArray =
        byteArrayOf(0x00) + text.toByteArray(Charsets.ISO_8859_1)

    // ── Minimal TIT2 frame so the tag has at least one usable field ───────────────

    private fun minimalTit2() = frame3("TIT2", latin1("T"))

    // ── Tests ────────────────────────────────────────────────────────────────────

    /**
     * Well-formed TPOS "2/3" → discNumber = 2.
     * Denominator is stripped by substringBefore('/').
     */
    @Test
    fun `TPOS denominator format 2slash3 yields discNumber 2`() {
        val tag = buildTag(3, concat(minimalTit2(), frame3("TPOS", latin1("2/3"))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertEquals(2, result?.discNumber)
    }

    /**
     * Bare TPOS "2" (no denominator) → discNumber = 2.
     */
    @Test
    fun `TPOS bare value 2 yields discNumber 2`() {
        val tag = buildTag(3, concat(minimalTit2(), frame3("TPOS", latin1("2"))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertEquals(2, result?.discNumber)
    }

    /**
     * Leading-zero TPOS "02" → discNumber = 2 (toIntOrNull parses leading zeros).
     */
    @Test
    fun `TPOS leading-zero 02 yields discNumber 2`() {
        val tag = buildTag(3, concat(minimalTit2(), frame3("TPOS", latin1("02"))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertEquals(2, result?.discNumber)
    }

    /**
     * Malformed TPOS "two" → null (toIntOrNull returns null on non-numeric input).
     */
    @Test
    fun `TPOS malformed text yields null discNumber`() {
        val tag = buildTag(3, concat(minimalTit2(), frame3("TPOS", latin1("two"))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertNull(result?.discNumber)
    }

    /**
     * TPOS with encoding byte only (no text content) → null via decodeTextFrame guard.
     * Body = [encoding byte 0x00] only; decodeTextFrame requires size >= 2.
     */
    @Test
    fun `TPOS body with only encoding byte yields null discNumber`() {
        val body = byteArrayOf(0x00)  // encoding byte, no text
        val tag = buildTag(3, concat(minimalTit2(), frame3("TPOS", body)))
        val result = Id3v2FrameDecoder.decode(tag)
        assertNull(result?.discNumber)
    }

    /**
     * TPOS with whitespace-only text → null (ifBlank guard in decodeString).
     */
    @Test
    fun `TPOS whitespace-only text yields null discNumber`() {
        val tag = buildTag(3, concat(minimalTit2(), frame3("TPOS", latin1("   "))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertNull(result?.discNumber)
    }

    /**
     * TPOS "2" with preceding encoding byte (simulates encoding-byte strip).
     * Latin-1 body: 0x00 (encoding) + "2". Same as the standard latin1() helper.
     * Verifies the 1-byte encoding prefix is consumed correctly.
     */
    @Test
    fun `TPOS with encoding-byte prefix strips correctly`() {
        val tag = buildTag(3, concat(minimalTit2(), frame3("TPOS", latin1("2"))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertEquals(2, result?.discNumber)
    }

    /**
     * No TPOS frame present → discNumber = null (absent field, no fabrication).
     */
    @Test
    fun `tag with no TPOS frame has null discNumber`() {
        val tag = buildTag(3, concat(minimalTit2(), frame3("TRCK", latin1("5"))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertNull(result?.discNumber)
        assertEquals(5, result?.trackNumber)  // TRCK still parsed
    }

    /**
     * ID3v2.2 TPA frame "1" → discNumber = 1.
     * TPA is the v2.2 equivalent of TPOS (3-char frame ID, 3-byte size, no flags).
     */
    @Test
    fun `ID3v2_2 TPA frame yields discNumber`() {
        val tag = buildTag(2, concat(frame2("TT2", latin1("Title")), frame2("TPA", latin1("1"))))
        val result = Id3v2FrameDecoder.decode(tag)
        assertEquals(1, result?.discNumber)
    }

    /**
     * Both TPOS and TRCK present: both parsed independently.
     */
    @Test
    fun `TPOS and TRCK coexist correctly`() {
        val tag = buildTag(3, concat(
            minimalTit2(),
            frame3("TRCK", latin1("7/12")),
            frame3("TPOS", latin1("2/3")),
        ))
        val result = Id3v2FrameDecoder.decode(tag)
        assertEquals(7, result?.trackNumber)
        assertEquals(2, result?.discNumber)
    }
}
