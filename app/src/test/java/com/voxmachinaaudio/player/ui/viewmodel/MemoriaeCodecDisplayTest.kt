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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-function proof for [memoriaeCodecDisplayName] — the codec-token → display-string
 * mapping for the Memoriae Sacrae §Of the Sound lineage rows.
 *
 * Path-level proof (Law XIV): entrypoint (a codec token) → mapping branch → display
 * string (or null = Open-Hand omit). The mapping is doctrinal verbatim chrome per the
 * corrected Appendix C §3a (Regent ruling 2026-06-27); a drift here ships a false or
 * leaked witness.
 *
 * Rite of the Reaching Hand — Gate 4.
 */
class MemoriaeCodecDisplayTest {

    @Test
    fun `named codec tokens map to their verbatim display forms`() {
        assertEquals("FLAC bitstream", memoriaeCodecDisplayName("FLAC"))
        assertEquals("ALAC bitstream", memoriaeCodecDisplayName("ALAC"))
        assertEquals("MP3 bitstream", memoriaeCodecDisplayName("MP3"))
        assertEquals("AAC bitstream", memoriaeCodecDisplayName("AAC"))
        assertEquals("Opus bitstream", memoriaeCodecDisplayName("Opus"))
        assertEquals("Vorbis bitstream", memoriaeCodecDisplayName("Vorbis"))
        assertEquals("Ogg Vorbis bitstream", memoriaeCodecDisplayName("OGG"))
        assertEquals("WavPack bitstream", memoriaeCodecDisplayName("WavPack"))
        assertEquals("Monkey's Audio bitstream", memoriaeCodecDisplayName("APE"))
        assertEquals("WMA bitstream", memoriaeCodecDisplayName("WMA"))
        assertEquals("AIFF stream", memoriaeCodecDisplayName("AIFF"))
        assertEquals("WAV stream", memoriaeCodecDisplayName("WAV"))
        assertEquals("PCM stream", memoriaeCodecDisplayName("PCM"))
    }

    @Test
    fun `DSD family maps each rate token (and the bare token) to its own bitstream row`() {
        // One row per DSD rate (Regent ruling 2026-06-27): the rate numeral is
        // load-bearing and must survive verbatim into the display string.
        assertEquals("DSD bitstream", memoriaeCodecDisplayName("DSD"))
        assertEquals("DSD64 bitstream", memoriaeCodecDisplayName("DSD64"))
        assertEquals("DSD128 bitstream", memoriaeCodecDisplayName("DSD128"))
        assertEquals("DSD256 bitstream", memoriaeCodecDisplayName("DSD256"))
        assertEquals("DSD512 bitstream", memoriaeCodecDisplayName("DSD512"))
        assertEquals("DSD1024 bitstream", memoriaeCodecDisplayName("DSD1024"))
        assertEquals("DSD2048 bitstream", memoriaeCodecDisplayName("DSD2048"))
    }

    @Test
    fun `unmapped tokens are omitted (null) per Open Hand`() {
        // Unknown / future FFmpeg-uppercased fallback tokens — omit, never leak.
        assertNull(memoriaeCodecDisplayName("TRUEHD"))
        assertNull(memoriaeCodecDisplayName(""))
        assertNull(memoriaeCodecDisplayName("Unknown"))
        // Case sensitivity is load-bearing: the real axis token is title-case "Opus",
        // not "OPUS"; an uppercase miss must NOT silently match.
        assertNull(memoriaeCodecDisplayName("OPUS"))
        assertNull(memoriaeCodecDisplayName("flac"))
    }

    @Test
    fun `DSD regex does not over-match render-route or adjacent tokens`() {
        // "DSD_NATIVE"/"DSD_DOP" are render_route axis values, NOT codec tokens; they
        // must never reach a "DSD_NATIVE bitstream" lineage row.
        assertNull(memoriaeCodecDisplayName("DSD_NATIVE"))
        assertNull(memoriaeCodecDisplayName("DSD_DOP"))
        // Anchored: a leading char before DSD fails.
        assertNull(memoriaeCodecDisplayName("ADSD"))
        assertNull(memoriaeCodecDisplayName("DSD64x"))
        assertNull(memoriaeCodecDisplayName(" DSD64"))
    }
}
