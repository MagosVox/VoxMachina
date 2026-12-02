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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EnrichmentFingerprintWorker.shouldKickFetch] — the throughput-cure FIX 1
 * producer→consumer kick decision (cures "stuck at identifying": freshly
 * fingerprinted `pending_enrichment` rows otherwise sit unpicked for up to
 * [EnrichmentFetchWorker]'s own 24h periodic anchor). Mirrors
 * [EnrichmentFingerprintWorkerPlanContinuationTest]'s own shape exactly — no
 * `Context`, no `WorkManager`, no Robolectric — the extracted decision is a
 * plain function of plain values.
 */
class EnrichmentFingerprintWorkerKickFetchTest {

    @Test
    fun `processedCount greater than 0 AND egress consent on -- kicks`() {
        assertTrue(EnrichmentFingerprintWorker.shouldKickFetch(processedCount = 1, egressConsentEnabled = true))
        assertTrue(EnrichmentFingerprintWorker.shouldKickFetch(processedCount = 4, egressConsentEnabled = true))
    }

    @Test
    fun `egress consent off -- never kicks, regardless of processedCount`() {
        assertFalse(EnrichmentFingerprintWorker.shouldKickFetch(processedCount = 1, egressConsentEnabled = false))
        assertFalse(EnrichmentFingerprintWorker.shouldKickFetch(processedCount = 4, egressConsentEnabled = false))
    }

    @Test
    fun `processedCount is zero -- never kicks, even with egress consent on`() {
        assertFalse(EnrichmentFingerprintWorker.shouldKickFetch(processedCount = 0, egressConsentEnabled = true))
    }

    @Test
    fun `both false -- never kicks`() {
        assertFalse(EnrichmentFingerprintWorker.shouldKickFetch(processedCount = 0, egressConsentEnabled = false))
    }
}
