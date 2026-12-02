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

package com.voxmachinaaudio.player.data.enrichment.network

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [EnrichmentFetchCache] — Rite of the Fuller Witness, Gate 2 remediation
 * (G2 Veritas — Logis [P0] + Scrutator [P1], the persistence-boundary
 * coverage gap). `memory/proposed/campaign_rite_of_the_fuller_witness.md`.
 *
 * [EnrichmentFetchCache] had no test file of its own — the album-cluster
 * dedup payoff [EnrichmentFetchCache.ReleaseResolution] exists for
 * ([EnrichmentFetchCache] class KDoc) was only ever exercised indirectly
 * through [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPassTest]'s
 * cached-sibling scenarios. This file asserts the cache's OWN
 * `putRelease` → `cachedRelease` round-trip directly, in particular that
 * [EnrichmentFetchCache.ReleaseResolution.fetchedGenre] /
 * [EnrichmentFetchCache.ReleaseResolution.fetchedIsrc] /
 * [EnrichmentFetchCache.ReleaseResolution.fetchedComposer] (the three
 * fields this rite added) survive the round-trip unmangled, and that a
 * genuinely-absent value (`null` in) round-trips as `null` out — never a
 * fabricated blank (honest-absence, per [EnrichmentFetchCache.ReleaseResolution]'s
 * own KDoc).
 */
class EnrichmentFetchCacheTest {

    @After
    fun tearDown() {
        EnrichmentFetchCache.resetForTest()
    }

    @Test
    fun `putRelease then cachedRelease round-trips fetchedGenre, fetchedIsrc, and fetchedComposer verbatim`() {
        // Three DISTINCT values per field, deliberately never equal to any
        // OTHER field's own value — a slot transposition in the cache's
        // storage or a copy() call elsewhere would fail this test rather
        // than silently passing.
        val resolution = EnrichmentFetchCache.ReleaseResolution(
            releaseMbid = "rel-1",
            fetchedGenre = "Shoegaze",
            fetchedIsrc = "USRC17607839",
            fetchedComposer = "Kevin Shields",
        )

        EnrichmentFetchCache.putRelease("rec-1", resolution)
        val cached = EnrichmentFetchCache.cachedRelease("rec-1")

        assertEquals("Shoegaze", cached?.fetchedGenre)
        assertEquals("USRC17607839", cached?.fetchedIsrc)
        assertEquals("Kevin Shields", cached?.fetchedComposer)
    }

    @Test
    fun `putRelease then cachedRelease round-trips a null fetchedGenre, fetchedIsrc, and fetchedComposer as honest absence`() {
        val resolution = EnrichmentFetchCache.ReleaseResolution(
            releaseMbid = "rel-2",
            fetchedGenre = null,
            fetchedIsrc = null,
            fetchedComposer = null,
        )

        EnrichmentFetchCache.putRelease("rec-2", resolution)
        val cached = EnrichmentFetchCache.cachedRelease("rec-2")

        assertNull("a genuinely-absent genre must round-trip null, never a fabricated blank", cached?.fetchedGenre)
        assertNull("a genuinely-absent ISRC must round-trip null, never a fabricated blank", cached?.fetchedIsrc)
        assertNull("a genuinely-absent composer must round-trip null, never a fabricated blank", cached?.fetchedComposer)
    }

    @Test
    fun `cachedRelease is a genuine cache miss — null — for a recordingMbid never put`() {
        assertNull(EnrichmentFetchCache.cachedRelease("never-put"))
    }
}
