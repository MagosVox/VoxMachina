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

import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor

/**
 * AcoustID-leg thin factory over [EnrichmentProgressStatus].
 *
 * **Host scoping — [HOSTS] = {ACOUSTID, MUSICBRAINZ} ONLY.**
 * `Host.COVER_ART_ARCHIVE` is deliberately EXCLUDED — art is outside the
 * identification boundary ([AcoustIdEnrichmentCoverageWitness]'s own class KDoc: ART
 * counts as "done identifying" the instant its locator resolves, regardless
 * of whether the art BYTES ever download), so a CAA-only throttle must never
 * present this indicator as "Throttled" for a source whose identification
 * work is, in fact, unblocked.
 */
public object EnrichmentAcquisitionStatus {

    /** Public (not `private`) so a poll caller, or a test, can iterate the
         *  EXACT host set this leg's throttle reading is scoped to without
         *  re-declaring it — one list, one place. */
    public val HOSTS: List<EnrichmentHostRateLimiter.Host> = listOf(
        EnrichmentHostRateLimiter.Host.ACOUSTID,
        EnrichmentHostRateLimiter.Host.MUSICBRAINZ,
    )

    /**
         * The PURE factory. Every parameter is an already-read
         * plain value; this function performs no I/O, no clock read, no map
         * lookup of its own — a thin unwrap-and-delegate over
         * [EnrichmentProgressStatus.fromInputs] (the shared pure translator both
         * this class and
         * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAcquisitionStatus]
         * route through). [suspensionRemainingMs]/[pacingWidenMs] are expected to
         * already be the MAX across [HOSTS] (a suspension on
         * EITHER means throttled) — [deriveLive] below is the impure
         * convenience caller that computes that max and calls this method; a
         * caller wanting full control over the host-set aggregation (a test, a
         * future variant) may call this directly instead.
         *
         * **[fingerprintComputeEnabled]/[egressConsentEnabled].**
         * The AcoustID leg
         * alone has TWO independent toggles gating completion (unlike the
         * single-toggle Discogs leg); this factory derives
         * [EnrichmentProgressStatus.MissingToggle] from them (plus the snapshot's
         * own [AcoustIdEnrichmentCoverageWitness.Snapshot.pendingCount])
         * and passes it through to
         * [EnrichmentProgressStatus.fromInputs] — see [missingToggleFor]'s own
         * KDoc for the drainable-backlog-aware derivation.
         */
    public fun fromX(
        snapshot: AcoustIdEnrichmentCoverageWitness.Snapshot,
        haltReason: ScanGovernor.HaltReason?,
        isOnline: Boolean,
        suspensionRemainingMs: Long,
        pacingWidenMs: Long,
        fingerprintComputeEnabled: Boolean,
        egressConsentEnabled: Boolean,
    ): EnrichmentProgressStatus = EnrichmentProgressStatus.fromInputs(
        x = snapshot.x,
        y = snapshot.y,
        haltReason = haltReason,
        isOnline = isOnline,
        suspensionRemainingMs = suspensionRemainingMs,
        pacingWidenMs = pacingWidenMs,
        missingToggle = missingToggleFor(
            fingerprintComputeEnabled = fingerprintComputeEnabled,
            egressConsentEnabled = egressConsentEnabled,
            x = snapshot.x,
            y = snapshot.y,
            pendingCount = snapshot.pendingCount,
        ),
    )

    /**
         * **The honest toggle-disagreement derivation.** Fetch admission
         * ([EnrichmentFetchAdmission.isFetchAdmitted]) is gated on
         * `egressConsentEnabled` ALONE, independent of the fingerprint toggle.
         * A PRE-FINGERPRINTED backlog (rows already sitting at MBID/RELEASE)
         * keeps draining via fetch with the fingerprint toggle off — `x` climbs,
         * the bar fills — so labeling it "stalled, turn
         * fingerprinting on" on any fingerprint-off/egress-on disagreement would
         * be a false-stall-over-real-progress LIE. This derivation therefore
         * splits the still-open `y - x` gap into its two
         * structurally-different components (using
         * [AcoustIdEnrichmentCoverageWitness.Snapshot.pendingCount], the bare
         * `pending_enrichment` table count already summed into `y`):
         * - **`drainableBacklog = pendingCount - x`** — rows already admitted to
         *   the pending table but not yet terminal; egress/fetch can advance
         *   these with NO fingerprint-compute involvement at all.
         * - **`eligibleFront = y - pendingCount`** — eligible-not-yet-enrolled
         *   songs that genuinely need fingerprint-compute to enroll into the
         *   pending table in the first place.
         *
         * Branches, in order:
         * 1. **`!egressConsentEnabled && x < y`** -> [EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF].
         *    Egress off freezes ALL completion (nothing — backlog or front —
         *    reaches a terminal stage without it), so this is honest whenever
         *    ANY gap remains, regardless of the fingerprint toggle's own state.
         * 2. **`egressConsentEnabled && !fingerprintComputeEnabled`** — fires
         *    [EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF]
         *    ONLY when `drainableBacklog <= 0 && eligibleFront > 0` — the
         *    drainable backlog is genuinely exhausted and only the
         *    un-fingerprintable front remains (e.g. a
         *    never-fingerprinted library has `pendingCount == 0 == x`, so
         *    `drainableBacklog == 0` from the first tick). While
         *    `drainableBacklog > 0`, returns `null` — the pipeline is honestly
         *    still [EnrichmentProgressStatus.Identifying] (the bar visibly
         *    climbs as fetch drains the backlog), never a lying "stalled."
         * 3. Else -> `null` (both toggles agree, or `x >= y` already closed the
         *    gap — the latter is moot in practice since [fromInputs] resolves
         *    [EnrichmentProgressStatus.AllProcessed] before this function is
         *    even reached, checked here only for this pure function's own
         *    input-independence).
         *
         * Mirrors
         * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.JOINT_REQUIREMENT_HINT]'s
         * own "both toggles are required" framing (see
         * [EnrichmentProgressStatus.MissingPrerequisite]'s own KDoc for the full
         * story), kept as a PURE plain-value derivation here — no I/O, no
         * clock, only the five already-read scalars.
         */
    internal fun missingToggleFor(
        fingerprintComputeEnabled: Boolean,
        egressConsentEnabled: Boolean,
        x: Int,
        y: Int,
        pendingCount: Int,
    ): EnrichmentProgressStatus.MissingToggle? = when {
        !egressConsentEnabled && x < y -> EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF
        egressConsentEnabled && !fingerprintComputeEnabled -> {
            val drainableBacklog = pendingCount - x
            val eligibleFront = y - pendingCount
            if (drainableBacklog <= 0 && eligibleFront > 0) {
                EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF
            } else {
                null
            }
        }
        else -> null
    }

    /**
         * **The impure read boundary.** Reads BOTH
         * [EnrichmentHostRateLimiter.remainingSuspensionMs] and
         * [EnrichmentHostRateLimiter.pacingWidenMs] for every host in [HOSTS]
         * and takes the MAX across the set, then calls the PURE [fromX] above.
         * [haltReason]/[isOnline] are supplied by the caller (the poll loop) —
         * this function performs NO [ScanGovernor] call and NO connectivity
         * check of its own, so the SAME governor-verdict pair the caller already
         * derived for BOTH `ENRICHMENT_FINGERPRINT` and `ENRICHMENT_FETCH`
         * is never re-derived here. Named distinctly from [fromX] so the
         * pure/impure boundary stays visible at every call site, not just in
         * KDoc.
         *
         * **[fingerprintComputeEnabled]/[egressConsentEnabled]**
         * are likewise supplied by the caller — the poll loop already
         * reads both once per tick to decide its own null-gate (neither toggle
         * on -> hide the section entirely), so this function reads no NEW
         * preference state; it only forwards the two booleans the caller already
         * has in hand.
         */
    public fun deriveLive(
        snapshot: AcoustIdEnrichmentCoverageWitness.Snapshot,
        haltReason: ScanGovernor.HaltReason?,
        isOnline: Boolean,
        fingerprintComputeEnabled: Boolean,
        egressConsentEnabled: Boolean,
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
            fingerprintComputeEnabled = fingerprintComputeEnabled,
            egressConsentEnabled = egressConsentEnabled,
        )
    }
}
