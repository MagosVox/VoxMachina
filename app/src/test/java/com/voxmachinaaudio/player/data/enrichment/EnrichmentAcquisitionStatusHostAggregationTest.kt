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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAcquisitionStatus
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsEnrichmentCoverageWitness
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * [EnrichmentAcquisitionStatus.deriveLive] / [DiscogsAcquisitionStatus.deriveLive]
 * — the host-SET aggregation (G1-INV-5) — Rite of the Legible Vigil, Gate 1,
 * Logis P0 build-mode cure (no proof artifacts). `memory/proposed/
 * campaign_rite_of_the_legible_vigil.md` §5 G1, §6 G1-INV-5.
 *
 * Drives the REAL [EnrichmentHostRateLimiter] singleton (process-wide state,
 * per that class's own KDoc) with an injected clock — same idiom as
 * [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiterTest] —
 * rather than the pure [EnrichmentAcquisitionStatus.fromX]/
 * [DiscogsAcquisitionStatus.fromX] seam, precisely BECAUSE the host-set
 * aggregation itself lives in the impure `deriveLive` wrapper (`HOSTS.maxOf {
 * ... }`), not in the pure translator. `Snapshot` values are hand-built
 * plain data (no Room/DB involved) so this stays a pure-JVM unit test.
 */
class EnrichmentAcquisitionStatusHostAggregationTest {

    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    private val identifyingSnapshot = AcoustIdEnrichmentCoverageWitness.Snapshot(x = 1, y = 10, pendingCount = 10)
    private val discogsIdentifyingSnapshot = DiscogsEnrichmentCoverageWitness.Snapshot(x = 1, y = 10)

    @Before
    fun setUp() {
        EnrichmentHostRateLimiter.resetForTest()
    }

    @After
    fun tearDown() {
        EnrichmentHostRateLimiter.resetForTest()
    }

    // =========================================================================
    // AcoustID leg — HOSTS = {ACOUSTID, MUSICBRAINZ}.
    // =========================================================================

    @Test
    fun `a suspension on ACOUSTID alone throttles the AcoustID leg's status`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.ACOUSTID, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = EnrichmentAcquisitionStatus.deriveLive(
            snapshot = identifyingSnapshot, haltReason = null, isOnline = true, fingerprintComputeEnabled = true, egressConsentEnabled = true, clock = clock::get,
        )
        assertTrue(
            "a suspension on Host.ACOUSTID must throttle the AcoustID leg — a suspension on EITHER " +
                "member of {ACOUSTID, MUSICBRAINZ} means throttled",
            status is EnrichmentProgressStatus.RateLimited,
        )
    }

    @Test
    fun `a suspension on MUSICBRAINZ alone ALSO throttles the AcoustID leg's status — the maxOf-across-HOSTS aggregation`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.MUSICBRAINZ, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = EnrichmentAcquisitionStatus.deriveLive(
            snapshot = identifyingSnapshot, haltReason = null, isOnline = true, fingerprintComputeEnabled = true, egressConsentEnabled = true, clock = clock::get,
        )
        assertTrue(
            "MUSICBRAINZ is a member of AcoustIdEnrichmentCoverageWitness's own HOSTS set — a " +
                "suspension there must ALSO throttle the AcoustID leg's status",
            status is EnrichmentProgressStatus.RateLimited,
        )
    }

    @Test
    fun `a suspension on COVER_ART_ARCHIVE never throttles the AcoustID leg's status — G1-INV-5 host scoping`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = EnrichmentAcquisitionStatus.deriveLive(
            snapshot = identifyingSnapshot, haltReason = null, isOnline = true, fingerprintComputeEnabled = true, egressConsentEnabled = true, clock = clock::get,
        )
        assertEquals(
            "Host.COVER_ART_ARCHIVE is EXCLUDED from AcoustIdEnrichmentCoverageWitness's own HOSTS " +
                "— art is outside the X-boundary, so a CAA-only throttle must never present the " +
                "AcoustID leg as throttled",
            EnrichmentProgressStatus.Identifying(x = 1, y = 10),
            status,
        )
    }

    @Test
    fun `a suspension on DISCOGS never throttles the AcoustID leg's status`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.DISCOGS, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = EnrichmentAcquisitionStatus.deriveLive(
            snapshot = identifyingSnapshot, haltReason = null, isOnline = true, fingerprintComputeEnabled = true, egressConsentEnabled = true, clock = clock::get,
        )
        assertEquals(EnrichmentProgressStatus.Identifying(x = 1, y = 10), status)
    }

    @Test
    fun `the AcoustID leg's suspensionRemainingMs is the MAX across ACOUSTID and MUSICBRAINZ, not merely one of them`() {
        val clock = AtomicLong(0L)
        // ACOUSTID: shorter deadline. MUSICBRAINZ: longer deadline.
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.ACOUSTID, retryAfterMs = 5_000L, clock = clock::get, rng = ZeroRandom,
        )
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.MUSICBRAINZ, retryAfterMs = 50_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = EnrichmentAcquisitionStatus.deriveLive(
            snapshot = identifyingSnapshot, haltReason = null, isOnline = true, fingerprintComputeEnabled = true, egressConsentEnabled = true, clock = clock::get,
        )
        assertTrue(status is EnrichmentProgressStatus.RateLimited)
        val remaining = (status as EnrichmentProgressStatus.RateLimited).remainingMs
        assertEquals(
            "the reported remainingMs must be the LONGER (MUSICBRAINZ) deadline, the max across HOSTS",
            50_000L,
            remaining,
        )
    }

    // =========================================================================
    // Discogs leg — HOSTS = {DISCOGS} alone.
    // =========================================================================

    @Test
    fun `a suspension on DISCOGS throttles the Discogs leg's status`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.DISCOGS, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = DiscogsAcquisitionStatus.deriveLive(
            snapshot = discogsIdentifyingSnapshot, haltReason = null, isOnline = true, clock = clock::get,
        )
        assertTrue(status is EnrichmentProgressStatus.RateLimited)
    }

    @Test
    fun `a suspension on ACOUSTID never throttles the Discogs leg's status — the two legs' host sets are disjoint`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.ACOUSTID, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = DiscogsAcquisitionStatus.deriveLive(
            snapshot = discogsIdentifyingSnapshot, haltReason = null, isOnline = true, clock = clock::get,
        )
        assertEquals(DiscogsEnrichmentDefaultIdentifying, status)
    }

    @Test
    fun `a suspension on MUSICBRAINZ never throttles the Discogs leg's status`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.MUSICBRAINZ, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = DiscogsAcquisitionStatus.deriveLive(
            snapshot = discogsIdentifyingSnapshot, haltReason = null, isOnline = true, clock = clock::get,
        )
        assertEquals(DiscogsEnrichmentDefaultIdentifying, status)
    }

    @Test
    fun `a suspension on COVER_ART_ARCHIVE never throttles the Discogs leg's status`() {
        val clock = AtomicLong(0L)
        EnrichmentHostRateLimiter.recordSuspension(
            EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, retryAfterMs = 30_000L, clock = clock::get, rng = ZeroRandom,
        )

        val status = DiscogsAcquisitionStatus.deriveLive(
            snapshot = discogsIdentifyingSnapshot, haltReason = null, isOnline = true, clock = clock::get,
        )
        assertEquals(DiscogsEnrichmentDefaultIdentifying, status)
    }

    private val DiscogsEnrichmentDefaultIdentifying = EnrichmentProgressStatus.Identifying(x = 1, y = 10)
}
