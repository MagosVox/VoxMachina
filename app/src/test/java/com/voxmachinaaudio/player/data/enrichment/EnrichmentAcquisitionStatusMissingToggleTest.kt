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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [EnrichmentAcquisitionStatus.missingToggleFor] / [EnrichmentAcquisitionStatus.fromX]
 * — Rite of the Legible Vigil, Gate 3, LV-1 [P1] Fix-2 REWORK (Magos Juris
 * fidelity-truth P0 cure — the naive first-pass derivation fired
 * `FINGERPRINT_COMPUTE_OFF` on ANY fingerprint-off/egress-on disagreement,
 * even while a pre-fingerprinted backlog was honestly draining via fetch, a
 * false-stall-over-real-progress lie). `memory/proposed/
 * campaign_rite_of_the_legible_vigil.md` §15 Gate 3 record. Proves the pure
 * drainable-backlog-aware derivation in isolation from
 * [EnrichmentHostRateLimiter]/[ScanGovernor] — no clock, no process-wide
 * singleton — mirroring [EnrichmentProgressStatusTest]'s own pure-JVM
 * posture.
 */
class EnrichmentAcquisitionStatusMissingToggleTest {

    // -------------------------------------------------------------------
    // Both toggles agree -> always null, regardless of the backlog split.
    // -------------------------------------------------------------------

    @Test
    fun `both toggles on yields no missing prerequisite`() {
        assertNull(
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = true, egressConsentEnabled = true,
                x = 0, y = 200, pendingCount = 0,
            ),
        )
    }

    @Test
    fun `both toggles off yields NETWORK_LOOKUP_OFF whenever a gap remains — egress-off freezes ALL completion regardless of the fingerprint toggle`() {
        // Defensive-only in production (the poll's own NOR null-gate hides
        // the section entirely before this function is ever reached with
        // both toggles off) — but the pure function's own honest answer is
        // NETWORK_LOOKUP_OFF here, not null: egress off means NEITHER the
        // drainable backlog NOR the un-fingerprintable front can ever reach
        // a terminal stage, so naming the network toggle is the honest
        // "why," independent of what the fingerprint toggle happens to read.
        assertEquals(
            EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF,
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = false, egressConsentEnabled = false,
                x = 0, y = 200, pendingCount = 0,
            ),
        )
    }

    // -------------------------------------------------------------------
    // Egress off (fingerprint toggle irrelevant) -> NETWORK_LOOKUP_OFF
    // whenever x < y. This is the totalizing branch: egress gates ALL
    // completion, so it fires regardless of drainableBacklog/eligibleFront.
    // -------------------------------------------------------------------

    @Test
    fun `egress off with a real gap open yields NETWORK_LOOKUP_OFF even with a large drainable backlog still present`() {
        assertEquals(
            EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF,
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = true, egressConsentEnabled = false,
                x = 3, y = 40, pendingCount = 40,
            ),
        )
    }

    @Test
    fun `egress off with x already equal to y yields null — no gap left for it to explain`() {
        assertNull(
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = true, egressConsentEnabled = false,
                x = 40, y = 40, pendingCount = 40,
            ),
        )
    }

    // -------------------------------------------------------------------
    // THE FIDELITY-TRUTH P0 CURE — fingerprint off, egress ON. Fires
    // FINGERPRINT_COMPUTE_OFF ONLY once the drainable backlog is exhausted
    // (drainableBacklog = pendingCount - x <= 0) AND there is still an
    // un-fingerprintable front to explain (eligibleFront = y - pendingCount
    // > 0). While the backlog is still draining, returns null — the pipeline
    // is honestly Identifying, not lying "stalled."
    // -------------------------------------------------------------------

    @Test
    fun `fingerprint off, egress on, with a NON-empty drainable backlog yields null — the honest cure for the Juris P0`() {
        // pendingCount=300, x=100 -> drainableBacklog=200 (still draining via
        // fetch alone, independent of the fingerprint toggle). The naive
        // first-pass derivation would have fired FINGERPRINT_COMPUTE_OFF
        // here — a false stall over 200 rows of genuinely-progressing work.
        assertNull(
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = false, egressConsentEnabled = true,
                x = 100, y = 500, pendingCount = 300,
            ),
        )
    }

    @Test
    fun `fingerprint off, egress on, with the backlog EXACTLY exhausted and a front remaining yields FINGERPRINT_COMPUTE_OFF`() {
        // pendingCount=300, x=300 -> drainableBacklog=0 (nothing left for
        // egress alone to advance); eligibleFront = y - pendingCount = 200 >
        // 0 -> genuinely stuck on the fingerprint toggle now.
        assertEquals(
            EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = false, egressConsentEnabled = true,
                x = 300, y = 500, pendingCount = 300,
            ),
        )
    }

    @Test
    fun `fingerprint off, egress on, pure LV-1 case — never-fingerprinted library (pendingCount=0=x) yields FINGERPRINT_COMPUTE_OFF from the first tick`() {
        // pendingCount=0, x=0 -> drainableBacklog=0 immediately;
        // eligibleFront = y - 0 = y > 0. This is the original LV-1 cohort
        // this campaign was built for — a library that has never been
        // fingerprinted at all — and it must still fire on tick one.
        assertEquals(
            EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = false, egressConsentEnabled = true,
                x = 0, y = 3000, pendingCount = 0,
            ),
        )
    }

    @Test
    fun `fingerprint off, egress on, backlog exhausted but front ALSO exhausted yields null — nothing left to explain (moot in production, x would already equal y)`() {
        // pendingCount=500, x=500 -> drainableBacklog=0; eligibleFront =
        // y - pendingCount = 500 - 500 = 0 -> neither component open. In
        // production this input is unreachable (x >= y already resolves to
        // AllProcessed before fromInputs ever calls this function) — proven
        // here only for this pure function's own input-independence.
        assertNull(
            EnrichmentAcquisitionStatus.missingToggleFor(
                fingerprintComputeEnabled = false, egressConsentEnabled = true,
                x = 500, y = 500, pendingCount = 500,
            ),
        )
    }

    // -------------------------------------------------------------------
    // fromX threading — the derivation reaches MissingPrerequisite/
    // Identifying through the full pure translator, using the snapshot's
    // own pendingCount.
    // -------------------------------------------------------------------

    @Test
    fun `fromX threads a backlog-exhausted fingerprint-off snapshot through to MissingPrerequisite when nothing else is in flight`() {
        val status = EnrichmentAcquisitionStatus.fromX(
            snapshot = AcoustIdEnrichmentCoverageWitness.Snapshot(x = 0, y = 200, pendingCount = 0),
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
            fingerprintComputeEnabled = false,
            egressConsentEnabled = true,
        )
        assertEquals(
            EnrichmentProgressStatus.MissingPrerequisite(
                x = 0,
                y = 200,
                missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
            ),
            status,
        )
    }

    @Test
    fun `fromX with a draining backlog and the fingerprint toggle off yields Identifying, NOT a lying MissingPrerequisite — the Juris P0 cure end to end`() {
        val status = EnrichmentAcquisitionStatus.fromX(
            snapshot = AcoustIdEnrichmentCoverageWitness.Snapshot(x = 100, y = 500, pendingCount = 300),
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
            fingerprintComputeEnabled = false,
            egressConsentEnabled = true,
        )
        assertEquals(EnrichmentProgressStatus.Identifying(x = 100, y = 500), status)
    }

    @Test
    fun `fromX with both toggles on and nothing else in flight yields ordinary Identifying`() {
        val status = EnrichmentAcquisitionStatus.fromX(
            snapshot = AcoustIdEnrichmentCoverageWitness.Snapshot(x = 5, y = 200, pendingCount = 200),
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
            fingerprintComputeEnabled = true,
            egressConsentEnabled = true,
        )
        assertEquals(EnrichmentProgressStatus.Identifying(x = 5, y = 200), status)
    }
}
