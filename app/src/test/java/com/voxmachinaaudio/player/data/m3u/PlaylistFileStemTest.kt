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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaylistTransfer.sanitizeFileStem] — the pure file-name sanitizer of the export (G1).
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.4.4 "Filename", §7 G1 Tests
 * "PlaylistTransfer with a fake DocumentWritePort" (the sanitizer, the 200-byte cap on CJK names).
 */
class PlaylistFileStemTest {

    private fun stem(name: String) = PlaylistTransfer.sanitizeFileStem(name)
    private fun utf8Len(s: String) = s.toByteArray(Charsets.UTF_8).size

    /**
     * TA1: Sanitizes names holding each of `/ \ : * ? " < > |` and framing characters.
     * TA2: A playlist called "AC/DC: Live?" is saved as a file the folder provider accepts, with a
     *   readable name.
     * TA3: Preserves §5.4.4 (those characters and the framing classes are replaced by `_`).
     */
    @Test
    fun `unsafe and framing characters become underscores`() {
        assertEquals("a_b_c_d_e_f_g_h_i_j", stem("a/b\\c:d*e?f\"g<h>i|j"))
        assertEquals("AC_DC_ Live_", stem("AC/DC: Live?"))
        assertEquals("x_y_z", stem("x\ny\u2028z"))
    }

    /**
     * TA1: Sanitizes names with leading/trailing dots and spaces, an all-dots name, and an empty name.
     * TA2: A name such as ".." or "  " never produces a hidden file or an empty file name; it is saved
     *   as "Playlist".
     * TA3: Preserves §5.4.4 (leading/trailing dots and spaces trimmed; "Playlist" if empty).
     */
    @Test
    fun `dots and spaces are trimmed and an empty result is Playlist`() {
        assertEquals("name", stem(" ..name.. "))
        assertEquals("Playlist", stem("..."))
        assertEquals("Playlist", stem(""))
        assertEquals("Playlist", stem("  "))
        assertEquals("___", stem("///")) // slashes are replaced, never trimmed away
    }

    /**
     * TA1: Sanitizes a 100-character CJK name (3 UTF-8 bytes each) and a run of 4-byte emoji.
     * TA2: A long Japanese or Chinese playlist name is cut cleanly — never mid-character — so the
     *   folder provider's 255-byte name limit cannot make the export fail.
     * TA3: Preserves §5.4.4 "Capped at 200 UTF-8 bytes on a code-point boundary".
     */
    @Test
    fun `the cap is 200 UTF-8 bytes on a code point boundary`() {
        val cjk = stem("曲".repeat(100))
        assertEquals(66, cjk.length)
        assertEquals(198, utf8Len(cjk))
        val emoji = stem("😀".repeat(60))
        assertEquals(50, emoji.codePointCount(0, emoji.length))
        assertEquals(200, utf8Len(emoji))
        assertTrue(utf8Len("a".repeat(500).let(::stem)) == 200)
    }

    /**
     * TA1: Sanitizes a name whose 200-byte cut would end on a space.
     * TA2: A cut name never ends with a space or dot the provider would strip or reject.
     * TA3: Preserves §5.4.4 (trim of trailing dots and spaces), applied after the cap as well.
     */
    @Test
    fun `a cut that exposes a trailing space is trimmed again`() {
        val s = stem("a".repeat(199) + " b")
        assertEquals("a".repeat(199), s)
    }
}
