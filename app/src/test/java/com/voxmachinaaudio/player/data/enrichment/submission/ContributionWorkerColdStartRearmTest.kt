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

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [ContributionWorker.rearmPeriodicIfConsented] — Rite of the Steadfast
 * Courtesy, Gate C, sub-item C1 (SC-INV-6). `memory/proposed/
 * campaign_rite_of_the_steadfast_courtesy.md` Gate C, C1.
 *
 * Proves the consent gate directly (injected fakes, no `WorkManager`/
 * `Context` needed) — the same testability ceiling
 * [ContributionWorkerPeriodicBackstopWiringTest] and
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorkerPeriodicTest]
 * document for this codebase (no `androidx.work:work-testing` dependency, so
 * a real `WorkInfo` query is not available); [ContributionWorker.rearmPeriodicIfConsented]
 * was factored out of `MainActivity`'s third startup `LaunchedEffect(Unit)`
 * block specifically so this gate is unit-testable without either ceiling.
 *
 * The "attested-but-unsent row present" scenario named in the campaign's own
 * test description is the MOTIVATING field case (a batch stranded post
 * force-stop) — [rearmPeriodicIfConsented] itself gates ONLY on submission
 * consent (it does not read [ContributionPass]'s own row state; the periodic
 * worker's [ContributionPass.run] re-derives remaining work on its own next
 * tick), so these tests exercise the actual gate the function implements.
 */
class ContributionWorkerColdStartRearmTest {

    @Test
    fun `consent true — periodic re-arm is invoked`() = runTest {
        var scheduleCalls = 0

        ContributionWorker.rearmPeriodicIfConsented(
            submissionConsentEnabled = { true },
            schedulePeriodic = { scheduleCalls++ },
        )

        assertEquals(
            "submission consent ON must re-arm the periodic drain on cold start, matching the " +
                "fingerprint/fetch worker startup re-arm parity",
            1,
            scheduleCalls,
        )
    }

    @Test
    fun `consent false — periodic re-arm is NEVER invoked`() = runTest {
        var scheduleCalls = 0

        ContributionWorker.rearmPeriodicIfConsented(
            submissionConsentEnabled = { false },
            schedulePeriodic = { scheduleCalls++ },
        )

        assertEquals(
            "default-DENY parity — with submission consent OFF, ContributionWorker must never be " +
                "scheduled from the startup re-arm path",
            0,
            scheduleCalls,
        )
    }

    @Test
    fun `a throwing consent read propagates — never silently treated as consented (fail-closed by construction)`() = runTest {
        var scheduleCalls = 0
        var caught: Throwable? = null

        try {
            ContributionWorker.rearmPeriodicIfConsented(
                submissionConsentEnabled = { throw IllegalStateException("synthetic corrupted preferences file") },
                schedulePeriodic = { scheduleCalls++ },
            )
        } catch (e: Throwable) {
            caught = e
        }

        // No try/catch inside rearmPeriodicIfConsented itself (unlike
        // EnrichmentFingerprintTapWiring's own admission-read fault
        // isolation) — a consent-read failure here has no loudness-scan
        // sibling bookkeeping to protect, so it propagates unchanged rather
        // than silently degrading toward "consented." schedulePeriodic must
        // never fire on this path.
        assertEquals("synthetic corrupted preferences file", caught?.message)
        assertEquals(0, scheduleCalls)
    }
}
