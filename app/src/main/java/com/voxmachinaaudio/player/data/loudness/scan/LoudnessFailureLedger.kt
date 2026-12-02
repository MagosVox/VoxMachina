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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.loudness.LoudnessRetryBackoff
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity

/**
 * The one writer and the one eligibility reader of the retry/park ledger, shared by the two scanning arms
 * ([BackfillWorker] and [QueueDomainScanner]) so neither keeps a second copy. Both arms charge a failed or stalled measure through [recordFailure] and honour the same
 * exponential backoff through [isRetryEligible]; the thresholds themselves live in [LoudnessRetryBackoff].
 */
internal object LoudnessFailureLedger {

    /**
     * Record one failure and park if [LoudnessRetryBackoff.shouldPark] fires on the post-increment count.
     * [priorFailCount] stays a parameter: the caller read the row once, at the point its
     * own flow requires, and passes the count it saw.
     */
    suspend fun recordFailure(
        failureDao: LoudnessScanFailureDao,
        songId: Long,
        priorFailCount: Int,
    ) {
        val newCount = priorFailCount + 1
        failureDao.upsert(
            LoudnessScanFailureEntity(
                songId = songId,
                failCount = newCount,
                lastFailedAtMs = System.currentTimeMillis(),
                parked = LoudnessRetryBackoff.shouldPark(newCount),
            ),
        )
    }

    /**
     * Retry-backoff eligibility: true when [existingFailure] is absent, or its exponential backoff
     * window has elapsed at [nowMs], or its stamp is in the future (a clock set back; decided in
     * [LoudnessRetryBackoff.isRetryEligible]). It does not consult `parked` itself: the verdict is the backoff's
     * alone, and a parked row is excluded elsewhere (the work-list query for Backfill, the caller's own parked check for
     * the queue arm). A parked row leaves the ledger only through a file change or the song's deletion.
     */
    fun isRetryEligible(existingFailure: LoudnessScanFailureEntity?, nowMs: Long): Boolean =
        existingFailure == null ||
            LoudnessRetryBackoff.isRetryEligible(
                priorFailCount = existingFailure.failCount,
                lastFailedAtMs = existingFailure.lastFailedAtMs,
                nowMs = nowMs,
            )
}
