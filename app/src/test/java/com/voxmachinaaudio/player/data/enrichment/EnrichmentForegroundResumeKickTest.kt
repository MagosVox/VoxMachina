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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure decision-extraction proof for [EnrichmentForegroundResumeKick] — the
 * app-foreground resume-SIGNAL for the persistent
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]
 * poll loop ("Build the REAL fix" campaign; class KDoc history section for
 * why this is no longer a WorkManager kick). A "no `Context`/`WorkManager`,
 * directly unit-testable with plain values" extraction shape — this suite
 * proves the decision logic ONLY; the real
 * [EnrichmentForegroundResumeKick.ForegroundObserver]/[EnrichmentForegroundResumeKick.install]
 * ProcessLifecycleOwner wiring is exercised on-device.
 */
class EnrichmentForegroundResumeKickTest {

    @Test
    fun `shouldEnsureRunning is true when enrichment-enabled is on, egress off`() {
        assertEquals(
            true,
            EnrichmentForegroundResumeKick.shouldEnsureRunning(enrichmentEnabled = true, egressConsentEnabled = false),
        )
    }

    @Test
    fun `shouldEnsureRunning is true when egress consent is on, enrichment off`() {
        assertEquals(
            true,
            EnrichmentForegroundResumeKick.shouldEnsureRunning(enrichmentEnabled = false, egressConsentEnabled = true),
        )
    }

    @Test
    fun `shouldEnsureRunning is true when both are on`() {
        assertEquals(
            true,
            EnrichmentForegroundResumeKick.shouldEnsureRunning(enrichmentEnabled = true, egressConsentEnabled = true),
        )
    }

    @Test
    fun `shouldEnsureRunning is false only when both toggles are off`() {
        assertEquals(
            false,
            EnrichmentForegroundResumeKick.shouldEnsureRunning(enrichmentEnabled = false, egressConsentEnabled = false),
        )
    }
}
