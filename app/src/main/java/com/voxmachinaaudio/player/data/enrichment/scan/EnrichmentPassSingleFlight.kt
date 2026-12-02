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

package com.voxmachinaaudio.player.data.enrichment.scan

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide single-flight guard for the two ENRICHMENT_FETCH/
 * ENRICHMENT_FINGERPRINT whole-pass drains.
 *
 * **The gap this closes.** [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.run]
 * has NO per-row claim of its own (unlike the fingerprint pass, which already
 * single-flights per-song decode through
 * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.tryClaimForScan]).
 * Once [EnrichmentScanner]'s own persistent loop exists ALONGSIDE
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]'s
 * WorkManager periodic backstop / self-rechain continuation, TWO independent
 * drivers can legitimately be alive at once — a `run()` call from the
 * loop racing a `run()` call from a WorkManager tick would let both walk the
 * SAME `pending_enrichment` snapshot concurrently, double-spending rate-
 * limited AcoustID/MusicBrainz/CAA calls on the identical row and racing
 * each other's `UPDATE` statements. This object is the whole-pass mutual-
 * exclusion primitive that prevents that: only one `EnrichmentFetchPass.run`
 * (and, symmetrically, one `EnrichmentFingerprintPass.run`) may be in flight
 * process-wide at any instant, regardless of which driver (loop, WorkManager
 * tick, manual kick) attempted it.
 *
 * **Shape choice — a process-wide "pass in flight" flag, not a per-row
 * claim.** A per-row claim would require threading a claim/release pair
 * through every stage handler inside
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass].
 * Because each
 * `run()` call already snapshots and walks its ENTIRE eligible work list in
 * one invocation (that class's own KDoc: "Snapshot the ENTIRE per-stage work
 * list up front"), a coarser whole-pass mutex achieves the identical
 * no-double-drive guarantee with zero changes to the pass itself — a second
 * caller arriving while a pass is in flight simply finds nothing new to do a
 * few seconds later once the first pass's own poll/self-rechain cadence
 * revisits the same rows. The trade (a second caller waits rather than
 * running a disjoint subset concurrently) is the SAME trade
 * [com.voxmachinaaudio.player.data.scan.ContinuationSlots]'s own
 * self-rechain discipline already makes ("ensure a chain is alive, never
 * restart it") — never a regression in coverage, only in wall-clock latency
 * of a redundant concurrent attempt that would have raced anyway.
 *
 * **`AtomicBoolean.compareAndSet`, not a `Mutex`.** A losing caller must
 * never SUSPEND waiting for the winner — it must return immediately (`null`)
 * so the polling loop's own `delay(GOVERNOR_POLL_MS)` cadence, not a queued
 * mutex acquisition, governs when it next attempts the pass. This mirrors
 * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.tryClaimForScan]'s
 * own "a claim failure is contention, not failure — silently skip" posture,
 * just at whole-pass rather than per-file granularity.
 */
internal object EnrichmentPassSingleFlight {
    private val fetchInFlight = AtomicBoolean(false)
    private val fingerprintInFlight = AtomicBoolean(false)

    /** The Discogs read pipeline's OWN pass-in-flight slot, separate from
     *  [fetchInFlight] (AcoustID) — the two pipelines share no state and
     *  must not serialize against each other; each gets its own
     *  [AtomicBoolean]. */
    private val discogsFetchInFlight = AtomicBoolean(false)

    /**
     * Run [block] (an [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.run]
     * invocation, in production) iff no OTHER caller currently holds the
     * ENRICHMENT_FETCH pass-in-flight slot. Returns `null` — never throws,
     * never blocks — when the slot is already held; the caller (the loop's
     * `fetchLoop`, or [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.doWork])
     * treats a `null` exactly like "nothing to report this tick."
     */
    suspend fun <T> runFetchExclusive(block: suspend () -> T): T? {
        if (!fetchInFlight.compareAndSet(false, true)) return null
        return try {
            block()
        } finally {
            fetchInFlight.set(false)
        }
    }

    /** Symmetric ENRICHMENT_FINGERPRINT sibling of [runFetchExclusive]. */
    suspend fun <T> runFingerprintExclusive(block: suspend () -> T): T? {
        if (!fingerprintInFlight.compareAndSet(false, true)) return null
        return try {
            block()
        } finally {
            fingerprintInFlight.set(false)
        }
    }

    /** Symmetric Discogs sibling of [runFetchExclusive], guarding
     *  [discogsFetchInFlight] instead — [DiscogsFetchPass.run]'s own
     *  production wrapper. */
    suspend fun <T> runDiscogsFetchExclusive(block: suspend () -> T): T? {
        if (!discogsFetchInFlight.compareAndSet(false, true)) return null
        return try {
            block()
        } finally {
            discogsFetchInFlight.set(false)
        }
    }

    /** Test-only reset — clears every slot (including [discogsFetchInFlight])
     *  so test ordering never leaks a stuck `true` from one test into the
     *  next (JVM test-suite process is shared across test classes, mirroring
     *  every other process-wide singleton's own `resetForTest` idiom in this
     *  codebase, e.g.
     *  [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache.resetForTest]). */
    internal fun resetForTest() {
        fetchInFlight.set(false)
        fingerprintInFlight.set(false)
        discogsFetchInFlight.set(false)
    }
}
