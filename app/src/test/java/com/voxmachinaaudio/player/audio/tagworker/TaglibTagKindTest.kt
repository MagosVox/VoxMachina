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

package com.voxmachinaaudio.player.audio.tagworker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [TaglibTagKind.forMimeType] — plain JVM-testable (no Android/native
 * dependency; a pure `when` over a `String`). Rite of the Attested
 * Identity, Gate 7 ("Review UI") forward-apply encode primitive.
 */
class TaglibTagKindTest {

    @Test
    fun `Id3v2 mimes map to ID3V2_FRAMES`() {
        assertEquals(TaglibTagKind.ID3V2_FRAMES, TaglibTagKind.forMimeType("audio/mpeg"))
        assertEquals(TaglibTagKind.ID3V2_FRAMES, TaglibTagKind.forMimeType("audio/mp3"))
        assertEquals(TaglibTagKind.ID3V2_FRAMES, TaglibTagKind.forMimeType("AUDIO/MPEG"))
    }

    @Test
    fun `Xiph mimes map to XIPH_FIELDS`() {
        assertEquals(TaglibTagKind.XIPH_FIELDS, TaglibTagKind.forMimeType("audio/flac"))
        assertEquals(TaglibTagKind.XIPH_FIELDS, TaglibTagKind.forMimeType("audio/x-flac"))
        assertEquals(TaglibTagKind.XIPH_FIELDS, TaglibTagKind.forMimeType("audio/ogg"))
        assertEquals(TaglibTagKind.XIPH_FIELDS, TaglibTagKind.forMimeType("audio/opus"))
        assertEquals(TaglibTagKind.XIPH_FIELDS, TaglibTagKind.forMimeType("audio/vorbis"))
        assertEquals(TaglibTagKind.XIPH_FIELDS, TaglibTagKind.forMimeType("audio/speex"))
    }

    @Test
    fun `MP4 container mimes map to MP4_ITEMS`() {
        assertEquals(TaglibTagKind.MP4_ITEMS, TaglibTagKind.forMimeType("audio/mp4"))
        assertEquals(TaglibTagKind.MP4_ITEMS, TaglibTagKind.forMimeType("audio/x-m4a"))
        assertEquals(TaglibTagKind.MP4_ITEMS, TaglibTagKind.forMimeType("audio/mp4a-latm"))
    }

    /** A bare ADTS elementary stream is not an MP4 box-format container —
     *  see [TaglibTagKind.forMimeType]'s own KDoc for why this is
     *  deliberately left unmapped rather than guessed. */
    @Test
    fun `bare AAC mime is deliberately unmapped`() {
        assertNull(TaglibTagKind.forMimeType("audio/aac"))
    }

    @Test
    fun `APE-tag family mimes map to APE_ITEMS`() {
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/x-wavpack"))
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/wavpack"))
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/x-ape"))
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/ape"))
    }

    @Test
    fun `fenced and unrecognized mimes return null`() {
        assertNull(TaglibTagKind.forMimeType("audio/wav"))
        assertNull(TaglibTagKind.forMimeType("audio/x-aiff"))
        assertNull(TaglibTagKind.forMimeType("audio/x-dsf"))
        assertNull(TaglibTagKind.forMimeType("audio/x-mystery-format"))
    }
}
