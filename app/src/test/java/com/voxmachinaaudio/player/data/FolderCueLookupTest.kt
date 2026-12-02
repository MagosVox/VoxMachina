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

import com.voxmachinaaudio.player.audio.metadata.CueTrackEnrichment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Folder Witnesses — Gate 4 closure-collapse (I18). Sanity over the
 * [FolderCueLookup] pair: both fields nullable, value-equality via data class.
 */
class FolderCueLookupTest {

    @Test
    fun `both fields null is a valid lookup shape`() {
        val lookup = FolderCueLookup(enrichment = null, rawSidecar = null)
        assertNull(lookup.enrichment)
        assertNull(lookup.rawSidecar)
    }

    @Test
    fun `equality is structural`() {
        val a = FolderCueLookup(
            enrichment = enrichment("Title"),
            rawSidecar = "FILE \"x.dff\" WAVE",
        )
        val b = FolderCueLookup(
            enrichment = enrichment("Title"),
            rawSidecar = "FILE \"x.dff\" WAVE",
        )
        assertEquals(a, b)
    }

    @Test
    fun `differing rawSidecar breaks equality`() {
        val a = FolderCueLookup(enrichment = null, rawSidecar = "A")
        val b = FolderCueLookup(enrichment = null, rawSidecar = "B")
        assertNotEquals(a, b)
    }

    @Test
    fun `enrichment-only lookup keeps rawSidecar null`() {
        val lookup = FolderCueLookup(enrichment = enrichment("only-text"), rawSidecar = null)
        assertNull(lookup.rawSidecar)
    }

    private fun enrichment(title: String) = CueTrackEnrichment(
        trackTitle = title,
        trackArtist = null,
        albumTitle = null,
        albumArtist = null,
        year = null,
        trackNumber = 1,
        genre = null,
    )
}
