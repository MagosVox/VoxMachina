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

import com.voxmachinaaudio.player.ui.components.FilterState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit test for Gate 4 (I18) — Format facet collapse for DSD MIME variants.
 *
 * ## TA1
 * [FacetQueryHelper.counts] aggregates all DSD MIME variants (`audio/dsf`, `audio/x-dsf`,
 * `audio/dsd`, etc. — see [com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES])
 * into a single canonical `"audio/dsd"` entry in [FacetCounts.formats].
 *
 * ## TA2
 * The Discerning Sieve dialog surfaces a single "DSD" entry rather than up to 8 near-duplicate
 * MIME chips that would baffle the user.
 *
 * ## TA3
 * `FacetQueryHelper.computeCounts` groups by [Song.formatKey], which keys a row with no stored
 * ALAC, FLAC or WMA Lossless codec by [normalizeMimeForFacet].
 *
 * Rite of the Triune Witness — Gate 4 (I18).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FacetQueryHelperDsdCollapseTest {

    private fun song(
        id: Long,
        mime: String,
        sampleRate: Int? = null,
    ) = Song(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        mimeType = mime,
        sampleRate = sampleRate,
    )

    @Test
    fun `format facet collapses DSD MIME variants to canonical audio dsd key`() = runTest {
        val songs = listOf(
            song(1L, "audio/dsf"),
            song(2L, "audio/x-dsf"),
            song(3L, "audio/dsd"),
        )
        val helper = FacetQueryHelper(
            baseSet = flowOf(songs),
            draftFilterState = flowOf(FilterState()),
        )

        val counts = helper.counts.first()

        assertEquals(
            "format facet must surface a single canonical audio/dsd key",
            setOf("audio/dsd"),
            counts.formats.keys,
        )
        assertEquals(
            "the canonical audio/dsd count must be the union of all DSD MIME variants",
            3,
            counts.formats["audio/dsd"],
        )
    }

    /**
     * Forge World [P2] post-audit closure — covers the [FacetQueryHelper.applyFilterExcept]
     * membership seam (line 198). The collapse test above exercises only the `groupingBy`
     * site; if the membership site regressed back to raw-MIME equality
     * (`song.mimeType in effective.formats`), all other Gate 4 tests would still pass
     * because:
     *   - [FacetQueryHelperDsdCollapseTest] (above) uses an empty filter, so the membership
     *     branch is never taken.
     *   - [MusicRepositoryDsdFilterTest] exercises [MusicRepository.applyFilter] line 800,
     *     a different membership site.
     *
     * This test pins the cross-facet path: when the user has selected the canonical "DSD"
     * Format chip, every other facet's count denominator routes through
     * `applyFilterExcept(excludeFormat=false)` — which is the line-175 site. Raw-MIME
     * songs (`audio/dsf`, etc.) must match the canonical filter key (`"audio/dsd"`)
     * via [normalizeMimeForFacet] on the song side.
     *
     * Counterexample if regressed: with a filter `formats=setOf("audio/dsd")` and a
     * library of 2 DSF songs (44100 Hz) + 1 FLAC (96000 Hz), the cross-facet sampleRate
     * counts would exclude the DSF songs (raw `"audio/dsf" in setOf("audio/dsd")` = false)
     * — the test below asserts the DSF songs ARE counted.
     */
    @Test
    fun `cross-facet counts honor canonical audio dsd filter against raw-MIME songs`() = runTest {
        val songs = listOf(
            song(1L, "audio/dsf", sampleRate = 2822400),
            song(2L, "audio/x-dsf", sampleRate = 2822400),
            song(3L, "audio/flac", sampleRate = 96000),
        )
        val helper = FacetQueryHelper(
            baseSet = flowOf(songs),
            draftFilterState = flowOf(FilterState(formats = setOf("audio/dsd"))),
        )

        val counts = helper.counts.first()

        assertEquals(
            "with formats=setOf(audio/dsd) selected, only the 2 DSD-variant songs " +
                "must contribute to the sampleRate facet — proves applyFilterExcept's " +
                "membership site (line 175) normalizes the song side before testing " +
                "against the canonical filter key",
            mapOf(2822400 to 2),
            counts.sampleRates,
        )
    }
}
