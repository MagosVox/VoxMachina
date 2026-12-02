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

import java.util.concurrent.ConcurrentHashMap

/**
 * Process-lifetime (NEVER persisted) cache of the server's own `Retry-After`
 * hint per `songId`.
 *
 * **Mirrors [EnrichmentFetchCache]'s own "process-wide object, not a DB
 * table" posture** — no schema migration, no new
 * `pending_enrichment` column. A hint carries a DURATION (milliseconds since
 * the attempt that produced it), not an absolute timestamp — the same unit
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff.nextBackoffMs]
 * already works in, so
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff.isEligibleForAttempt]'s
 * `(nowMs - lastAttemptAtMs) >= interval` shape needs no new coordinate
 * system to honor it.
 *
 * **Losing this cache across a process restart is a courtesy lapse, never a
 * correctness hazard** — a row with no hint simply falls back to
 * [EnrichmentBackoff]'s ordinary exponential schedule (a hint only ever
 * floors the interval; it does not gate whether a row ever retries — no
 * attempt-count or age ceiling exists, an operational failure retries
 * indefinitely regardless of whether a hint was ever recorded).
 */
internal object EnrichmentRetryAfterHints {
    private val retryAfterMsBySongId = ConcurrentHashMap<Long, Long>()

    /** Record that [songId]'s NEXT attempt should wait at least
     *  [retryAfterMs] since its last attempt — set when a 429/503 response
     *  carries a parseable `Retry-After`. Overwrites any prior hint (the
     *  freshest server reading wins). */
    fun record(songId: Long, retryAfterMs: Long) {
        retryAfterMsBySongId[songId] = retryAfterMs
    }

    /** The current hint for [songId], or `null` if none is recorded. */
    fun get(songId: Long): Long? = retryAfterMsBySongId[songId]

    /** Clear [songId]'s hint — called once its attempt cycle resolves to
     *  anything OTHER than a fresh rate-limited reading (advance, terminal,
     *  or a differently-classified transient), so a stale hint never
     *  mis-floors a LATER, unrelated stage's own backoff (a stage transition
     *  already resets [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.attemptCount]
     *  to zero; the hint must reset with it). */
    fun clear(songId: Long) {
        retryAfterMsBySongId.remove(songId)
    }

    /** Test-only teardown — mirrors [EnrichmentFetchCache.resetForTest]'s own
     *  Robolectric-survives-across-tests rationale. */
    fun resetForTest() {
        retryAfterMsBySongId.clear()
    }
}
