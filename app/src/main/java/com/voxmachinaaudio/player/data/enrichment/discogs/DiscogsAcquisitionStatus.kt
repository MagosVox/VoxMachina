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

package com.voxmachinaaudio.player.data.enrichment.discogs

import com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor

/**
 * Discogs-leg thin factory over [EnrichmentProgressStatus]. Mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentAcquisitionStatus]'s
 * own pure/impure split exactly — see that class's own KDoc for the full [fromX]-vs-[deriveLive]
 * rationale.
 *
 * **Host scoping — [HOSTS] = {DISCOGS} alone.** A single-host
 * list, not a bare [EnrichmentHostRateLimiter.Host] constant, so [deriveLive]
 * shares the IDENTICAL `HOSTS.maxOf { ... }` aggregation shape the AcoustID
 * twin uses — one code path, not a one-host special case.
 *
 * **No `missingToggle` parameter here, deliberately.**
 * Unlike [com.voxmachinaaudio.player.data.enrichment.EnrichmentAcquisitionStatus],
 * this leg has exactly ONE toggle (`discogsEgressConsentEnabled`,
 * no separate local-compute axis to disagree with), so there is no
 * two-toggle disagreement this leg can ever reach: [fromX]/[deriveLive]
 * below route through [EnrichmentProgressStatus.fromInputs]'s own
 * `missingToggle` parameter at its default `null`, meaning
 * [EnrichmentProgressStatus.MissingPrerequisite] is structurally unreachable
 * via this factory. See [EnrichmentProgressStatus.MissingPrerequisite]'s own
 * KDoc for the full story.
 */
public object DiscogsAcquisitionStatus {

    public val HOSTS: List<EnrichmentHostRateLimiter.Host> = listOf(EnrichmentHostRateLimiter.Host.DISCOGS)

    /** Mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentAcquisitionStatus.fromX] —
     *  PURE, see that method's own KDoc. */
    public fun fromX(
        snapshot: DiscogsEnrichmentCoverageWitness.Snapshot,
        haltReason: ScanGovernor.HaltReason?,
        isOnline: Boolean,
        suspensionRemainingMs: Long,
        pacingWidenMs: Long,
    ): EnrichmentProgressStatus = EnrichmentProgressStatus.fromInputs(
        x = snapshot.x,
        y = snapshot.y,
        haltReason = haltReason,
        isOnline = isOnline,
        suspensionRemainingMs = suspensionRemainingMs,
        pacingWidenMs = pacingWidenMs,
    )

    /** Mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentAcquisitionStatus.deriveLive] —
     *  the impure read boundary; [haltReason] here is derived from the
     *  Discogs leg's SINGLE `ENRICHMENT_FETCH` verdict only — there is no
     *  second `ENRICHMENT_FINGERPRINT`-class work-class on this leg
     *  ([DiscogsFetchStage]'s own class KDoc: "no fingerprint stage, no
     *  audio decode of any kind"), so no fingerprinting-front VERIFY
     *  concern applies to this leg (see [DiscogsScanner]'s own class KDoc:
     *  "a SINGLE loop, not two"). */
    public fun deriveLive(
        snapshot: DiscogsEnrichmentCoverageWitness.Snapshot,
        haltReason: ScanGovernor.HaltReason?,
        isOnline: Boolean,
        clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    ): EnrichmentProgressStatus {
        val suspensionRemainingMs = HOSTS.maxOf { EnrichmentHostRateLimiter.remainingSuspensionMs(it, clock) }
        val pacingWidenMs = HOSTS.maxOf { EnrichmentHostRateLimiter.pacingWidenMs(it, clock) }
        return fromX(
            snapshot = snapshot,
            haltReason = haltReason,
            isOnline = isOnline,
            suspensionRemainingMs = suspensionRemainingMs,
            pacingWidenMs = pacingWidenMs,
        )
    }
}
