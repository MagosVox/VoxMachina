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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * [EnrichmentFetchCache] — Rite of the Steadfast Courtesy, Gate C, sub-item
 * C4 ("bounded eviction"). `memory/proposed/
 * campaign_rite_of_the_steadfast_courtesy.md` Gate C, C4, SC-INV-9.
 *
 * **Proves eldest-entry eviction, not the pre-C4 full-flush.** The original
 * shape called `.clear()` on reaching `MAX_ENTRIES` (20_000) — dropping
 * every cached release/art entry, including a hot album-cluster entry
 * touched moments earlier. This suite fills PAST the cap and asserts only
 * the OLDEST entry is gone while a recently-touched one survives — this
 * would FAIL against the pre-C4 full-flush shape (every entry, including the
 * recent one, would be gone).
 */
class EnrichmentFetchCacheEvictionTest {

    @Before
    fun setUp() {
        EnrichmentFetchCache.resetForTest()
    }

    @After
    fun tearDown() {
        EnrichmentFetchCache.resetForTest()
    }

    /** `MAX_ENTRIES` is `private` — mirrored here rather than exposed, same
     *  "cap is an internal capacity detail, not public API" posture the
     *  class's own KDoc implies by keeping it `private`. Must be kept in
     *  sync with `EnrichmentFetchCache.kt`'s own `MAX_ENTRIES = 20_000` if
     *  that constant is ever retuned. */
    private val cap = 20_000

    @Test
    fun `putRelease past MAX_ENTRIES evicts only the OLDEST entry, never the whole cache`() {
        // Fill exactly to the cap. Deliberately no `cachedRelease` read of
        // rec-0 in between — LruCache orders eviction by ACCESS recency, so
        // reading rec-0 here would itself mark it recently-used and mask the
        // eviction this test exists to prove.
        for (i in 0 until cap) {
            EnrichmentFetchCache.putRelease("rec-$i", EnrichmentFetchCache.ReleaseResolution(releaseMbid = "rel-$i"))
        }

        // One more put crosses the cap — LruCache evicts the LEAST-recently-
        // used entry (rec-0, never touched since insertion) to make room.
        EnrichmentFetchCache.putRelease("rec-overflow", EnrichmentFetchCache.ReleaseResolution(releaseMbid = "rel-overflow"))

        assertNull(
            "the oldest, untouched entry must be evicted once the cache exceeds MAX_ENTRIES",
            EnrichmentFetchCache.cachedRelease("rec-0"),
        )
        // A recently-inserted entry (the album-cluster payoff this class
        // exists for) survives the cap-crossing put — the whole point of
        // eldest-eviction over the pre-C4 full-flush.
        val hot = EnrichmentFetchCache.cachedRelease("rec-${cap - 1}")
        assertNotNull("a hot, recently-touched entry must survive a cross-cap fill", hot)
        assertEquals("rel-${cap - 1}", hot!!.releaseMbid)
        assertEquals("rel-overflow", EnrichmentFetchCache.cachedRelease("rec-overflow")!!.releaseMbid)
    }

    @Test
    fun `putArt past MAX_ENTRIES evicts only the OLDEST entry, never the whole cache`() {
        // Same "no interleaved read" discipline as the putRelease sibling
        // above — a read of rel-0 before the overflow put would mark it
        // recently-used and mask the eviction.
        for (i in 0 until cap) {
            EnrichmentFetchCache.putArt("rel-$i", EnrichmentFetchCache.ArtResolution(artLocator = "art-$i"))
        }

        EnrichmentFetchCache.putArt("rel-overflow", EnrichmentFetchCache.ArtResolution(artLocator = "art-overflow"))

        assertNull(
            "the oldest, untouched art entry must be evicted once the cache exceeds MAX_ENTRIES",
            EnrichmentFetchCache.cachedArt("rel-0"),
        )
        val hot = EnrichmentFetchCache.cachedArt("rel-${cap - 1}")
        assertNotNull("a hot, recently-touched art entry must survive a cross-cap fill", hot)
        assertEquals("art-${cap - 1}", hot!!.artLocator)
    }

    @Test
    fun `a put value below the cap still returns via cachedRelease cachedArt — signature unchanged`() {
        EnrichmentFetchCache.putRelease("rec-1", EnrichmentFetchCache.ReleaseResolution(releaseMbid = "rel-1"))
        EnrichmentFetchCache.putArt("rel-1", EnrichmentFetchCache.ArtResolution(artLocator = "art-1"))

        assertEquals("rel-1", EnrichmentFetchCache.cachedRelease("rec-1")!!.releaseMbid)
        assertEquals("art-1", EnrichmentFetchCache.cachedArt("rel-1")!!.artLocator)
    }

    @Test
    fun `resetForTest clears both caches entirely (evictAll)`() {
        EnrichmentFetchCache.putRelease("rec-1", EnrichmentFetchCache.ReleaseResolution(releaseMbid = "rel-1"))
        EnrichmentFetchCache.putArt("rel-1", EnrichmentFetchCache.ArtResolution(artLocator = "art-1"))

        EnrichmentFetchCache.resetForTest()

        assertNull(EnrichmentFetchCache.cachedRelease("rec-1"))
        assertNull(EnrichmentFetchCache.cachedArt("rel-1"))
    }
}
