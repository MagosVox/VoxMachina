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

package com.voxmachinaaudio.player.data.m3u

import com.voxmachinaaudio.player.data.m3u.M3uTextDecoder.Encoding
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [M3uTextDecoder] — bytes to text for a picked playlist file (G1; cures D7, UTF-8-only import).
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.3 "Reading and decoding".
 */
class M3uTextDecoderTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /**
     * TA1: Decodes the UTF-8 bytes of "#EXTM3U\nÉtude ♪" with no BOM.
     * TA2: A modern playlist with accented or non-Latin titles shows them correctly.
     * TA3: Preserves §5.3 (strict UTF-8 first; encoding recorded as UTF-8).
     */
    @Test
    fun `plain UTF-8 decodes as UTF-8`() {
        val d = M3uTextDecoder.decode("#EXTM3U\nÉtude ♪".toByteArray(Charsets.UTF_8))
        assertEquals("#EXTM3U\nÉtude ♪", d.text)
        assertEquals(Encoding.UTF_8, d.encoding)
    }

    /**
     * TA1: Decodes UTF-8 bytes led by `EF BB BF`.
     * TA2: A playlist saved by Windows tools reads cleanly — the first line is a header, not a path.
     * TA3: Preserves §5.3 "UTF-8 BOM. Stripped."
     */
    @Test
    fun `a UTF-8 BOM is stripped and the encoding stays UTF-8`() {
        val body = "#EXTM3U\n/a.flac".toByteArray(Charsets.UTF_8)
        val d = M3uTextDecoder.decode(bytes(0xEF, 0xBB, 0xBF) + body)
        assertEquals("#EXTM3U\n/a.flac", d.text)
        assertEquals(Encoding.UTF_8, d.encoding)
    }

    /**
     * TA1: Decodes UTF-16 little-endian and big-endian text, each with its BOM.
     * TA2: A playlist saved as "Unicode" by a desktop player imports instead of failing as garbage.
     * TA3: Preserves §5.3 "A UTF-16 BOM (FE FF or FF FE) means UTF-16"; the encoding is recorded.
     */
    @Test
    fun `UTF-16 little and big endian are read by their BOM`() {
        val text = "#EXTM3U\nÉ/a.flac"
        val le = M3uTextDecoder.decode(bytes(0xFF, 0xFE) + text.toByteArray(Charsets.UTF_16LE))
        assertEquals(text, le.text)
        assertEquals(Encoding.UTF_16LE, le.encoding)
        val be = M3uTextDecoder.decode(bytes(0xFE, 0xFF) + text.toByteArray(Charsets.UTF_16BE))
        assertEquals(text, be.text)
        assertEquals(Encoding.UTF_16BE, be.encoding)
    }

    /**
     * TA1: Decodes bytes holding a lone `E9` and a `80` (invalid UTF-8, valid Windows-1252).
     * TA2: An old playlist from a Western-European system shows "é" and "€", not replacement marks,
     *   and the summary can say it was read as a legacy encoding.
     * TA3: Preserves §5.3 "strict UTF-8 decode, falling back to Windows-1252 on any malformed input.
     *   The encoding is recorded whenever it is not UTF-8."
     */
    @Test
    fun `malformed UTF-8 falls back to Windows-1252 and says so`() {
        val d = M3uTextDecoder.decode(bytes('#'.code, 'a'.code, 0xE9, 0x80, '\n'.code))
        assertEquals("#aé€\n", d.text)
        assertEquals(Encoding.WINDOWS_1252, d.encoding)
    }

    /**
     * TA1: Decodes a UTF-8 BOM followed by a malformed body.
     * TA2: A legacy file with a stray BOM does not begin its first line with "ï»¿" garbage.
     * TA3: Preserves §5.3 (BOM stripped before the fallback), so the header line still parses.
     */
    @Test
    fun `a BOM ahead of a legacy body does not leak into the text`() {
        val d = M3uTextDecoder.decode(bytes(0xEF, 0xBB, 0xBF, '#'.code, 0xE9))
        assertEquals("#é", d.text)
        assertEquals(Encoding.WINDOWS_1252, d.encoding)
    }

    /**
     * TA1: Decodes an empty byte array.
     * TA2: An empty file is read as empty text (and then refused for having no entries), never crashing.
     * TA3: Preserves §5.3 robustness of the bounded read's output into the decoder.
     */
    @Test
    fun `empty input decodes to empty UTF-8`() {
        val d = M3uTextDecoder.decode(ByteArray(0))
        assertEquals("", d.text)
        assertEquals(Encoding.UTF_8, d.encoding)
    }
}
