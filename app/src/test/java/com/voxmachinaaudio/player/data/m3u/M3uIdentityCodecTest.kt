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

import com.voxmachinaaudio.player.data.m3u.M3uParser.M3uEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [M3uIdentityCodec] — the lossless `#VOX-UNAVAILABLE:` identity codec (G1).
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.1 "Identity encoding", §7 G1 Tests
 * "Identity codec".
 */
class M3uIdentityCodecTest {

    private val samples: List<String> = buildList {
        add("")
        add(" leading")
        add("trailing ")
        add("\u00A0nbsp\u00A0")
        add("back\\slash")
        add("100%")
        add("%41 looks encoded")
        add("/storage/emulated/0/Música/é.flac")
        add("emoji 😀 file")
        for (c in 0x00..0x1F) add("a${c.toChar()}b")
        add("del\u007Fx")
        for (c in 0x80..0x9F) add("a${c.toChar()}b")
        add("ls\u2028ps\u2029x")
        add("tab\there")
    }

    /**
     * TA1: Encodes then decodes every sample: edge whitespace, NBSP, every C0, DEL, every C1, U+2028/9,
     *   backslash, percent, a literal-looking `%41`, non-ASCII letters and a non-BMP code point.
     * TA2: An unavailable track's path or opaque identity comes back byte-for-byte, so the track
     *   returns as itself rather than as a near miss.
     * TA3: Preserves I2 (identities are lossless) and §5.1 "Identity encoding (lossless)".
     */
    @Test
    fun `every sample round trips exactly`() {
        for (s in samples) {
            assertEquals("round trip of ${s.map { it.code }}", s, M3uIdentityCodec.decode(M3uIdentityCodec.encode(s)))
        }
    }

    /**
     * TA1: Inspects the encoded form of every sample for whitespace, framing characters and a
     *   backslash, and runs a `#VOX-UNAVAILABLE:` line holding it through the parser.
     * TA2: An identity with a trailing space or NBSP is not silently changed by the file reader's
     *   line trimming — the file always reads back the identity it was given.
     * TA3: Preserves §5.1 "the parser's trim() cannot change an encoded value" and I2.
     */
    @Test
    fun `an encoded value holds nothing the parser could trim or rewrite`() {
        for (s in samples) {
            val enc = M3uIdentityCodec.encode(s)
            assertEquals(enc, enc.trim())
            assertFalse(enc.any { it.isWhitespace() || M3uFraming.isFramingChar(it) || it == '\\' })
            val parsed = M3uParser.parse("#VOX-UNAVAILABLE:$enc")!!.entries.single() as M3uEntry.Unavailable
            assertEquals(s, parsed.identity)
        }
    }

    /**
     * TA1: Encodes specific characters and compares with hand-written `%XX` over UTF-8 bytes.
     * TA2: The file's identity text is stable and readable by other tools as ordinary percent-encoding.
     * TA3: Preserves §5.1 ("written as %XX over their UTF-8 bytes"; non-ASCII letters pass through).
     */
    @Test
    fun `encoding is uppercase percent over UTF-8 bytes`() {
        assertEquals("a%20b", M3uIdentityCodec.encode("a b"))
        assertEquals("100%25", M3uIdentityCodec.encode("100%"))
        assertEquals("%5C", M3uIdentityCodec.encode("\\"))
        assertEquals("%C2%A0", M3uIdentityCodec.encode("\u00A0"))
        assertEquals("%E2%80%A8%E2%80%A9", M3uIdentityCodec.encode("\u2028\u2029"))
        assertEquals("%C2%85", M3uIdentityCodec.encode("\u0085"))
        assertEquals("%7F", M3uIdentityCodec.encode("\u007F"))
        assertEquals("%00%1F", M3uIdentityCodec.encode("\u0000\u001F"))
        assertEquals("/Música/é", M3uIdentityCodec.encode("/Música/é"))
        assertEquals("😀", M3uIdentityCodec.encode("😀"))
    }

    /**
     * TA1: Decodes `%ZZ`, a dangling `%4`, a lowercase `%e9%9f%b3`, and `%FF` (one escaped byte that is
     *   not valid UTF-8).
     * TA2: A hand-edited or foreign file with a stray percent sign never crashes the import; at worst
     *   one entry carries its text literally, or the replacement character where its escaped bytes are
     *   not UTF-8.
     * TA3: Preserves §5.1 robustness (decode is total): a `%` not followed by two hex digits is kept
     *   literally, and escaped bytes that do not form valid UTF-8 decode to U+FFFD (the codec's own
     *   KDoc); neither case throws.
     */
    @Test
    fun `decode is total on malformed escapes`() {
        assertEquals("%ZZ", M3uIdentityCodec.decode("%ZZ"))
        assertEquals("a%4", M3uIdentityCodec.decode("a%4"))
        assertEquals("音", M3uIdentityCodec.decode("%e9%9f%b3"))
        assertTrue(M3uIdentityCodec.decode("%FF").contains('�'))
    }
}
