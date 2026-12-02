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

package com.voxmachinaaudio.player.data.enrichment.submission

import androidx.work.BackoffPolicy
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [ContributionWorker]'s retry-backoff wiring — Rite of the Retired
 * Offering, Gate 1 gate-close remediation, Noosphericus P1 ("coordinate
 * WorkManager backoff with the rate limiter"). `memory/proposed/
 * campaign_rite_of_the_retired_offering.md` §2 G1.
 *
 * Before this fixup, [ContributionWorker.enqueueOnce] built its
 * [androidx.work.OneTimeWorkRequest] with NO `setBackoffCriteria` call, so a
 * `Result.retry()` outcome fell to WorkManager's own default
 * [BackoffPolicy.EXPONENTIAL] (30s, ratcheting toward a 5-HOUR cap) —
 * uncoordinated with the shared
 * [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.ACOUSTID]
 * rate limiter's own much shorter (~65-125s) `Retry-After` suspension
 * window. This test would FAIL against that prior shape (its default
 * `backoffPolicy` reads [BackoffPolicy.EXPONENTIAL], not [BackoffPolicy.LINEAR]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContributionWorkerBackoffTest {

    @Test
    fun `the one-time contribution request carries a LINEAR backoff policy at the 10s WorkManager floor`() {
        val request = ContributionWorker.contributionRequest()

        assertEquals(BackoffPolicy.LINEAR, request.workSpec.backoffPolicy)
        // WorkManager clamps any smaller requested delay up to its own
        // hard-coded 10s minimum (WorkRequest.MIN_BACKOFF_MILLIS) — this
        // assertion is therefore also proof the requested floor is at or
        // below that clamp, not merely that SOME value was set.
        assertEquals(10_000L, request.workSpec.backoffDelayDuration)
    }
}
