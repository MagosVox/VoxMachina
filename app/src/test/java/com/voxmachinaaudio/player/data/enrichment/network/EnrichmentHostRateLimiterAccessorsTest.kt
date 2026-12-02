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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * [EnrichmentHostRateLimiter.remainingSuspensionMs] and
 * [EnrichmentHostRateLimiter.pacingWidenMs] — Rite of the Legible Vigil, Gate
 * 1 ("Data & derived state"), Logis P0 build-mode cure (no proof artifacts).
 * `memory/proposed/campaign_rite_of_the_legible_vigil.md` §5 G1, §4 "Retry
 * countdown"/"Status vocabulary".
 *
 * Mirrors [EnrichmentHostRateLimiterTest]'s own injected-clock +
 * `resetForTest()` idiom exactly — a SEPARATE file (not an addition to that
 * existing, already-large class) so this Gate's own new-surface tests stay
 * visibly scoped to the two new G1 accessors, without touching the prior
 * Gate's own file.
 */
class EnrichmentHostRateLimiterAccessorsTest {

    // Rite of the Tempered Drip (TD-1) — a zero-returning [Random] so a
    // deterministic `until == clock() + base` deadline (and this Gate's own
    // deterministic remainingSuspensionMs readings) are not perturbed by the
    // jitter draw. Mirrors EnrichmentHostRateLimiterTest's own ZeroRandom.
    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    @Before
    fun setUp() {
        EnrichmentHostRateLimiter.resetForTest()
    }

    // =========================================================================
    // remainingSuspensionMs
    // =========================================================================

    @Test
    fun `remainingSuspensionMs reads 0 for a host that has never been suspended`() {
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID
        val clock = AtomicLong(0L)
        assertEquals(0L, EnrichmentHostRateLimiter.remainingSuspensionMs(host, clock = clock::get))
    }

    @Test
    fun `remainingSuspensionMs reads 0 once the clock has passed the recorded deadline — floored, never negative`() {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 10_000L, clock = clock::get, rng = ZeroRandom)

        clock.set(20_000L) // well past the 10s deadline
        assertEquals(0L, EnrichmentHostRateLimiter.remainingSuspensionMs(host, clock = clock::get))
    }

    @Test
    fun `remainingSuspensionMs reads the exact whole-millisecond remainder mid-window`() {
        val host = EnrichmentHostRateLimiter.Host.DISCOGS
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 10_000L, clock = clock::get, rng = ZeroRandom)

        clock.set(4_000L)
        assertEquals(6_000L, EnrichmentHostRateLimiter.remainingSuspensionMs(host, clock = clock::get))
    }

    @Test
    fun `remainingSuspensionMs and isSuspended agree by construction for any shared clock reading`() {
        val host = EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 5_000L, clock = clock::get, rng = ZeroRandom)

        listOf(0L, 1_000L, 4_999L, 5_000L, 5_001L, 50_000L).forEach { now ->
            clock.set(now)
            val remaining = EnrichmentHostRateLimiter.remainingSuspensionMs(host, clock = clock::get)
            val suspended = EnrichmentHostRateLimiter.isSuspended(host, clock = clock::get)
            assertEquals(
                "at clock=$now, isSuspended must equal (remainingSuspensionMs > 0)",
                suspended,
                remaining > 0L,
            )
        }
    }

    // =========================================================================
    // pacingWidenMs
    // =========================================================================

    @Test
    fun `pacingWidenMs reads 0 for a host that has never widened`() {
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID
        val clock = AtomicLong(0L)
        assertEquals(0L, EnrichmentHostRateLimiter.pacingWidenMs(host, clock = clock::get))
    }

    @Test
    fun `pacingWidenMs reads the immediate un-decayed gap right after a widen`() {
        val host = EnrichmentHostRateLimiter.Host.MUSICBRAINZ // floor 1000ms
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)

        // One widen: floor(1000) -> 2000, so the gap above floor is 1000.
        assertEquals(1_000L, EnrichmentHostRateLimiter.pacingWidenMs(host, clock = clock::get))
    }

    @Test
    fun `pacingWidenMs decays toward 0 over the AIMD half-life, mirroring effectiveIntervalMs`() {
        val host = EnrichmentHostRateLimiter.Host.DISCOGS // floor 1010ms
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)
        // Two widens: 1010 -> 2020 -> 4040, gap above floor = 3030 immediately.
        assertEquals(3_030L, EnrichmentHostRateLimiter.pacingWidenMs(host, clock = clock::get))

        clock.set(EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS)
        val afterOneHalfLife = EnrichmentHostRateLimiter.pacingWidenMs(host, clock = clock::get)
        assertTrue(
            "one half-life later, the widen must have decayed to roughly half the original gap " +
                "(~1515), was $afterOneHalfLife",
            Math.abs(afterOneHalfLife - 1_515L) <= 2L,
        )
    }

    @Test
    fun `pacingWidenMs reads back to 0 once the widen has fully decayed away — many half-lives later`() {
        val host = EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(host, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)

        clock.set(EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS * 20)
        assertEquals(0L, EnrichmentHostRateLimiter.pacingWidenMs(host, clock = clock::get))
    }

    @Test
    fun `pacingWidenMs is unaffected by a DIFFERENT host's own widen`() {
        val widenedHost = EnrichmentHostRateLimiter.Host.DISCOGS
        val unaffectedHost = EnrichmentHostRateLimiter.Host.ACOUSTID
        val clock = AtomicLong(0L)

        EnrichmentHostRateLimiter.recordSuspension(widenedHost, retryAfterMs = 1_000L, clock = clock::get, rng = ZeroRandom)

        assertTrue(EnrichmentHostRateLimiter.pacingWidenMs(widenedHost, clock = clock::get) > 0L)
        assertEquals(0L, EnrichmentHostRateLimiter.pacingWidenMs(unaffectedHost, clock = clock::get))
    }

    @Test
    fun `pacingWidenMs widens from recordTransientDistress exactly the same as from recordSuspension`() {
        val host = EnrichmentHostRateLimiter.Host.ACOUSTID // floor 334ms
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordTransientDistress(host, clock = clock::get)

        // One widen: floor(334) -> 668, gap above floor is 334.
        assertEquals(334L, EnrichmentHostRateLimiter.pacingWidenMs(host, clock = clock::get))
    }
}
