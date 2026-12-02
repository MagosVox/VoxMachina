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

import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor

/**
 * The "paced, no number to show"
 * label shared verbatim by [EnrichmentProgressStatus.PacingThrottled] and
 * [EnrichmentProgressStatus.RateLimited]'s own floor case (a suspension
 * whose countdown has rounded to nothing left worth showing). One string,
 * never two independently-worded near-duplicates.
 */
private const val PACING_RESUMING_SHORTLY_LABEL = "Paced by the server — resuming shortly"

/**
 * The two required-toggle-off labels. The screen retires the word
 * "fingerprint"; the toggle is titled "Take each song's acoustic signature".
 * Data-layer-owned plain strings, mirroring
 * [PACING_RESUMING_SHORTLY_LABEL]'s own convention (this file never imports
 * `ui.screens.enrichment.EnrichmentReviewCopy` — a `data` -> `ui` dependency
 * would be a layering violation, see [formatRetryCountdown]'s own KDoc), NOT
 * a live reference to that screen's [EnrichmentAcquisitionStatus]-adjacent
 * copy pool.
 */
private const val MISSING_FINGERPRINT_TOGGLE_LABEL = "Acoustic signature is off — turn it on to identify"
private const val MISSING_NETWORK_LOOKUP_TOGGLE_LABEL = "The open music archives are off — turn them on to identify"

/**
 * Listener-vocabulary progress status for ONE enrichment source's
 * identification pipeline. See [x]/[y] and [MissingPrerequisite] below.
 *
 * **Mirrors [LoudnessAcquisitionStatus]'s own shape** (enum-like closed
 * hierarchy + a `listenerLabel`, translated by a pure factory) but as a
 * `sealed class` rather than a plain `enum class` — several states here
 * carry data (the live `(x, y)` reading every variant carries, plus
 * [RateLimited.remainingMs] / [Paused.reason] / [MissingPrerequisite.missingToggle])
 * that a bare enum constant cannot express.
 *
 * **ONE shared type for BOTH sources (build discipline — no duplicated
 * status hierarchy between the AcoustID and Discogs legs).**
 * [EnrichmentAcquisitionStatus] (AcoustID) and
 * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAcquisitionStatus]
 * are each a THIN per-source factory — supplying that source's own
 * `Snapshot` type and [EnrichmentHostRateLimiter.Host] set to [fromInputs]
 * below — rather than two independent state hierarchies that would drift
 * out of vocabulary lockstep over time.
 *
 * **[fromInputs] is a genuinely pure, side-effect-free
 * translator.** Every parameter is an ALREADY-READ plain value (an `Int`
 * pair, two `Long` millisecond readings, a nullable enum, a `Boolean`) — no
 * DB access, no `SystemClock` read, no [ScanGovernor] call happens inside
 * this function. The per-source `fromX(...)` wrapper objects own every
 * impure read (the coverage-witness transaction, the rate-limiter
 * accessors, [ScanGovernor.decide], the connectivity check) and pass their
 * results in as plain data, mirroring
 * [LoudnessAcquisitionStatus.fromVerdict]'s own "translation only, the
 * caller already did the reading" contract.
 *
 * **Every variant carries the LIVE `(x, y)` reading
 * (`abstract val x`/`y`, overridden per-variant).** A variant without the
 * reading would force the composable to hold a "last reading" that resets
 * to `0`/`0` on every fresh composition (screen re-entry): a listener with
 * 300-of-500 already identified who reopened the screen mid-429 would see an
 * EMPTY 0%-filled bar under "Paced by the server — resuming in 4 min" — a
 * false-progress presentation (the bar never shows 100% while songs remain un-identified,
 * and, by the same fidelity-truth logic, never a false EMPTY either). The
 * witness reads `x`/`y` on EVERY tick regardless of throttle/pause/offline
 * state (the coverage-witness snapshot is read unconditionally, BEFORE the
 * halt/online/suspension checks below ever run) — carrying them onto every
 * variant costs nothing new to compute, only a wider constructor, and lets
 * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentSourceProgressSection]
 * drive the bar directly from `status.x`/`status.y` with no held-state
 * reset hack at all.
 */
public sealed class EnrichmentProgressStatus(public val listenerLabel: String) {

    /** The live numerator/denominator reading this status was derived from
     *  — carried on EVERY variant (see class KDoc), so the
     *  bar never has to fall back to a stale or reset-to-zero held value. */
    public abstract val x: Int
    public abstract val y: Int

    /** In progress — the count IS the liveness proof ("the climbing
     *  count and the spinning cog already prove liveness"). */
    public data class Identifying(override val x: Int, override val y: Int) :
        EnrichmentProgressStatus("Identifying… ($x of $y)")

    /** Hard `suspendedUntilMs` — a real countdown (tier 1, checked
     *  FIRST). [remainingMs] is the raw millisecond reading the
     *  per-source factory read from
     *  [EnrichmentHostRateLimiter.remainingSuspensionMs]; [listenerLabel]
     *  formats it via [formatRetryCountdown]: "Paced by the server —
     *  resuming in {T}", unifying the tier-1/tier-2 vocabulary with
     *  [PacingThrottled]. When
     *  [formatRetryCountdown] floors to nothing left to show (the deadline
     *  has effectively elapsed by render time), this reads identically to
     *  [PacingThrottled] ("…resuming shortly") rather than ever rendering a
     *  degenerate "0 sec" countdown. */
    public data class RateLimited(override val x: Int, override val y: Int, val remainingMs: Long) :
        EnrichmentProgressStatus(
            formatRetryCountdown(remainingMs)?.let { "Paced by the server — resuming in $it" }
                ?: PACING_RESUMING_SHORTLY_LABEL,
        )

    /** AIMD widen ABOVE floor with NO hard suspension recorded — the
     *  distinct no-deadline variant (tier 2: "a countdown
     *  label with an empty timer" is the wrong shape this state exists to
     *  avoid). Carries [x]/[y] like every other variant (the bar's
     *  own reading). Shares [PACING_RESUMING_SHORTLY_LABEL]
     *  with [RateLimited]'s own floor case (the same "still paced, no number
     *  to show" meaning either way it is reached). */
    public data class PacingThrottled(override val x: Int, override val y: Int) :
        EnrichmentProgressStatus(PACING_RESUMING_SHORTLY_LABEL)

    /** [ScanGovernor.Verdict.Halt] — device-posture pause (thermal/battery-
     *  saver/low-battery/assay-in-flight). [reason] REUSES
     *  [LoudnessAcquisitionStatus]'s own governor-to-listener-vocabulary
     *  translation ([LoudnessAcquisitionStatus.fromVerdict] applied to a
     *  [ScanGovernor.Verdict.Halt]) rather than re-deriving a second
     *  ScanGovernor-halt-reason phrase table — the ONE canonical mapping,
     *  never re-worded per surface. **Structurally, [reason] is always one
     *  of the four `PAUSED_*`/`WAITING_FOR_CHARGER` constants** — never
     *  [LoudnessAcquisitionStatus.MEASURING] — because every call site here
     *  constructs [Paused] only from a [ScanGovernor.Verdict.Halt] (see
     *  [fromInputs]'s own `haltReason` parameter, which is `null` for the
     *  [ScanGovernor.Verdict.Admitted] case and never reaches this
     *  branch); [LoudnessAcquisitionStatus.MEASURING] is therefore
     *  UNREACHABLE via this constructor in production, though the Kotlin
     *  type system cannot express that narrower constraint without a new
     *  restricted enum that is deliberately not built (reuse over
     *  a parallel near-duplicate type). */
    public data class Paused(override val x: Int, override val y: Int, val reason: LoudnessAcquisitionStatus) :
        EnrichmentProgressStatus(reason.listenerLabel)

    /** No live connectivity signal — distinct from [RateLimited]/
     *  [PacingThrottled] (a genuine absence of network, not a server-side
     *  courtesy limit). See [EnrichmentConnectivityWitness]'s own KDoc for
     *  the PREMISE CONTACT this state's data source required. Carries
     *  [x]/[y] like every sibling. */
    public data class Offline(override val x: Int, override val y: Int) :
        EnrichmentProgressStatus("Offline — waiting for a connection")

    /** `y == 0` — nothing in scope to identify (consent off / empty library
     *  / everything excluded). Shown, never hidden ("a legible line,
     *  not a hidden/absent widget that reads as 'feature missing'"). Stays a
     *  singleton `object`: [x]/[y] are forced to `0`/`0` here by construction
     *  — `y <= 0` is this variant's own trigger condition, and the coherent
     *  single-transaction X≤Y invariant ("Coherent single read") means
     *  `x` cannot exceed a non-positive `y` while staying non-negative, so
     *  there is no live per-call reading to carry (unlike every other
     *  variant, which DOES carry a genuinely-varying live pair) — and the
     *  composable never renders the bar for this state regardless. */
    public object NothingToIdentify : EnrichmentProgressStatus("Nothing to identify") {
        override val x: Int = 0
        override val y: Int = 0
    }

    /** `x >= y`, `y > 0` — the terminal state; the cog stops here and
     *  the poll caller stops re-querying the expensive
     *  eligible-not-enrolled `COUNT`. [total] is `y` — carried
     *  so a listener-vocabulary "N processed" variant is available without a
     *  second read, though the default [listenerLabel] deliberately omits
     *  the number ("processed, not identified" wording governs the FINAL
     *  copy; this default is a sane placeholder only). [x]/[y] are DERIVED
     *  `total` (both are `total` by
     *  this state's own `x >= y` trigger condition — see [fromInputs]), not
     *  independent constructor parameters, so this state's `equals`/
     *  `hashCode`/`copy` stay keyed on [total] alone. */
    public data class AllProcessed(val total: Int) : EnrichmentProgressStatus("All songs processed") {
        override val x: Int get() = total
        override val y: Int get() = total
    }

    /**
     * **The AcoustID leg genuinely, currently CANNOT reach a terminal state
     * without the OFF toggle flipped on.** A poll null-gate that is a NOR
     * (`!fingerprintComputeEnabled && !egressConsentEnabled` -> hide the
     * section entirely) is wrong: with EITHER toggle alone on, the poll runs and,
     * absent any halt/offline/throttle signal, `fromInputs` would fall through to
     * [Identifying] forever whenever BOTH the fingerprint front and the
     * egress-fed backlog were exhausted: an honest-looking
     * "Identifying… (N of N-ish)" cog that in truth could never advance,
     * because the very toggle needed to advance it is off.
     *
     * **Why the toggle fires only once the backlog is exhausted.** Firing
     * `FINGERPRINT_COMPUTE_OFF` on ANY fingerprint-off/egress-on
     * disagreement, unconditionally, would be wrong: fetch admission
     * ([EnrichmentFetchAdmission.isFetchAdmitted]) is gated on
     * `egressConsentEnabled` ALONE. A pre-fingerprinted backlog (rows
     * already at MBID/RELEASE) keeps draining via fetch with the
     * fingerprint toggle off — `x` climbs, the bar fills — while that naive
     * derivation would label it "stalled, turn fingerprinting on": a
     * false-stall-over-real-progress lie, the inverse of the false-100%/
     * false-0% presentations. [EnrichmentAcquisitionStatus.missingToggleFor]
     * splits the gap into a drainable backlog (advances via egress
     * alone) and an un-fingerprintable front (needs the fingerprint toggle),
     * firing `FINGERPRINT_COMPUTE_OFF` ONLY once the backlog is genuinely
     * exhausted — see that function's own KDoc for the full derivation.
     *
     * Mirrors the review queue's own `EnrichmentReviewCopy.JOINT_REQUIREMENT_HINT`
     * framing ("both toggles are required before anything is ever found")
     * but covers BOTH directions that hint's own empty-state trigger does
     * not — fingerprint-off-egress-on (the un-fingerprintable front can
     * never enroll, once the backlog drains) AND the symmetric
     * fingerprint-on-egress-off (nothing — backlog or front — ever reaches
     * a terminal `x` count without egress). NOT reachable via the Discogs
     * leg — [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAcquisitionStatus]
     * (single-toggle leg, `missingToggle` always `null` there — no
     * fingerprint-compute axis to disagree on).
     */
    public data class MissingPrerequisite(override val x: Int, override val y: Int, val missingToggle: MissingToggle) :
        EnrichmentProgressStatus(missingToggle.listenerLabel)

    /** Which of the AcoustID leg's two independent toggles is the blocking
     *  one — see [MissingPrerequisite]'s own KDoc. On-vocabulary wording:
     *  the screen retired the word "fingerprint"; the toggle is titled "Take
     *  each song's acoustic signature," so [MISSING_FINGERPRINT_TOGGLE_LABEL]
     *  says "Acoustic signature," never "Fingerprinting." */
    public enum class MissingToggle(public val listenerLabel: String) {
        FINGERPRINT_COMPUTE_OFF(MISSING_FINGERPRINT_TOGGLE_LABEL),
        NETWORK_LOOKUP_OFF(MISSING_NETWORK_LOOKUP_TOGGLE_LABEL),
    }

    public companion object {
        /**
         * **The pure translator.** Precedence (checked in this
         * exact order):
         *
         * 1. `y <= 0` -> [NothingToIdentify] (nothing owed, regardless of
         *    every other input).
         * 2. `x >= y` (`y > 0`) -> [AllProcessed].
         * 3. [haltReason] non-null -> [Paused] (a device-posture halt means
         *    NO work of this source's admitted work-classes proceeds at
         *    all, right now, regardless of network/host state — the most
         *    totalizing signal).
         * 4. **[missingToggle] non-null** -> [MissingPrerequisite] — checked
         *    HERE, ABOVE [Offline]/[RateLimited]/[PacingThrottled]. A toggle
         *    left off is a state that will NEVER self-resolve — no elapsed
         *    time, no restored connectivity, and no expired suspension changes
         *    it — so a STALE throttle/offline signal ("resuming in 2 hr",
         *    "waiting for a connection") must never mask it; the toggle is the
         *    true actionable root and stays visible even if the device happens
         *    to also be offline or mid-suspension at the same tick. Ranked
         *    BELOW only [Paused] (a device-posture halt is a harder, more
         *    totalizing stop — nothing proceeds regardless of any toggle) and
         *    the two terminal states above it.
         * 5. `!isOnline` -> [Offline].
         * 6. `suspensionRemainingMs > 0` -> [RateLimited] (tier 1,
         *    checked before tier 2: suspend-first ordering).
         * 7. `pacingWidenMs > 0` -> [PacingThrottled] (tier 2).
         * 8. else -> [Identifying].
         */
        public fun fromInputs(
            x: Int,
            y: Int,
            haltReason: ScanGovernor.HaltReason?,
            isOnline: Boolean,
            suspensionRemainingMs: Long,
            pacingWidenMs: Long,
            missingToggle: MissingToggle? = null,
        ): EnrichmentProgressStatus = when {
            y <= 0 -> NothingToIdentify
            x >= y -> AllProcessed(total = y)
            haltReason != null -> Paused(x = x, y = y, reason = LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Halt(haltReason)))
            missingToggle != null -> MissingPrerequisite(x = x, y = y, missingToggle = missingToggle)
            !isOnline -> Offline(x = x, y = y)
            suspensionRemainingMs > 0L -> RateLimited(x = x, y = y, remainingMs = suspensionRemainingMs)
            pacingWidenMs > 0L -> PacingThrottled(x = x, y = y)
            else -> Identifying(x = x, y = y)
        }
    }
}

/**
 * **Countdown formatter** — `"{h} hr {m} min"` /
 * `"{m} min {s} sec"` / `"{s} sec"`, no external dependency (deliberately NOT
 * reusing [com.voxmachinaaudio.player.ui.util.formatLongVigilDurationLong]
 * or any `ui.*`-package formatter — this file lives in `data.enrichment`, and
 * a `data` -> `ui` dependency would be a layering violation).
 *
 * **Returns `null` at the floor** (a non-positive or sub-second remaining
 * reading) rather than a degenerate `"0 sec"` — a suspension whose deadline
 * has technically already elapsed by the time the label renders (the NEXT
 * poll tick's [EnrichmentProgressStatus.fromInputs] call will have already
 * moved on to a different state by then; this is a one-tick display edge,
 * not a correctness concern). [EnrichmentProgressStatus.RateLimited] treats a
 * `null` return as "nothing left to count down to" and falls back to the SAME
 * "resuming shortly" wording [EnrichmentProgressStatus.PacingThrottled] uses
 * — no "0 sec" countdown is ever rendered, by construction.
 */
internal fun formatRetryCountdown(remainingMs: Long): String? {
    val totalSeconds = remainingMs / 1000L
    if (totalSeconds <= 0L) return null
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return when {
        hours > 0L -> "$hours hr $minutes min"
        minutes > 0L -> "$minutes min $seconds sec"
        else -> "$seconds sec"
    }
}
