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

package com.voxmachinaaudio.player.audio.aiff

import com.voxmachinaaudio.player.data.Id3v2Tags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Path-level proof that [AiffExtractor] surfaces `discNumber` from the ID3v2 TPOS frame
 * after the Rite of the Ordinal Witness Gate 2 (TPOS Extension).
 *
 * TA1: [AiffExtractor.buildMetadata] (internal) is called directly with a synthetic
 * [Id3v2Tags] carrying known `discNumber`. Tests the adapter call-site for the ID3v2
 * overlay; the private `toTextWitness()` extension is what transforms the Id3v2Tags.
 *
 * TA2: AIFF files with embedded ID3v2 TPOS tags now surface discNumber in Cantor Obscura.
 *
 * TA3: O-I1 — adapter surfaces discNumber verbatim. AiffExtractor had no KDoc entry
 * to update at Gate 2 (confirmed-clean per campaign §KDoc Sites); code-only touch only.
 *
 * Rite of the Ordinal Witness — Gate 2 (TPOS Extension). P0-Logis path-level-proof closure.
 */
class AiffExtractorDiscNumberSurfacingTest {

    private fun mockId3Tags(trackNumber: Int? = null, discNumber: Int? = null) = Id3v2Tags(
        title = "AIFF Track",
        artist = "AIFF Artist",
        album = "AIFF Album",
        trackNumber = trackNumber,
        discNumber = discNumber,
        year = 2022,
        picture = null,
    )

    @Test
    fun `AIFF ID3v2 TPOS is surfaced as discNumber by adapter`() {
        val id3 = mockId3Tags(trackNumber = 4, discNumber = 2)
        val meta = AiffExtractor.buildMetadata(
            stem = "track",
            mimeType = "audio/aiff",
            tags = null,
            id3 = id3,
            id3ChunkAbsOffset = null,
            sampleRate = 44100,
            bitDepth = 16,
            durationMs = 0L,
        )
        assertEquals(4, meta.trackNumber)
        assertEquals(2, meta.discNumber)
    }

    @Test
    fun `AIFF ID3v2 with no TPOS yields null discNumber`() {
        val id3 = mockId3Tags(trackNumber = 9, discNumber = null)
        val meta = AiffExtractor.buildMetadata(
            stem = "track",
            mimeType = "audio/aiff",
            tags = null,
            id3 = id3,
            id3ChunkAbsOffset = null,
            sampleRate = 44100,
            bitDepth = 16,
            durationMs = 0L,
        )
        assertEquals(9, meta.trackNumber)
        assertNull(meta.discNumber)
    }
}
