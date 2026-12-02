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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy

/**
 * Ranks admitted candidates by fidelity policy.
 *
 * Produces a total ordering — no ties are possible for a conformant DAC.
 * [alternateSetting] ascending is the final tiebreaker, then the interface number: an alt number
 * is unique only WITHIN one audio-streaming interface, so two interfaces may carry the same alt
 * number, and the interface number (unique per interface within a configuration) settles those.
 * Alt comes FIRST exactly as before, so a DAC whose alt numbers are all unique ranks exactly as
 * it did; interface number is a secondary key for equal alts only.
 *
 * Charter Laws:
 * - I.1 (Build for truth): principle is named at selection time, not implied.
 *   No consumer infers which ranking dimension was decisive.
 * - I.2 (Policy precedes runtime): ranking settled before streaming begins.
 * - B3 (Policy output carries truth): [RankResult] carries winner + governing principle.
 * - E2 (Transport is not policy): ranker does not reach into session internals.
 * - VI.1 (No silent fallback): empty candidates → null, never a fabricated winner.
 *
 * Policy-specific ranking:
 * - WIDE: signal quality → bandwidth efficiency → stability → alt tiebreak.
 * - SOURCE_MATCHING: bit-depth proximity → directional preference
 *   (upward/lossless over downward/lossy) → container efficiency → alt tiebreak.
 * - BIT_PERFECT: strict exact delivery per WL-FC1 / WL-FC1b / WL-FC2 disjunctive predicate.
 *   BIT_PERFECT ranking sorts by container efficiency (subslot ascending) then alt-number
 *   ascending. The subslot-ascending sort correctly prefers a tight-pack alt (subslot=3)
 *   when a DAC offers both subslot=3 and subslot=4 for 24-bit or 16-bit material.
 *   Candidates' `profile.bitResolution` may diverge from `sourceBitDepth` for WL-FC1b
 *   Case B candidates (descriptor `bitResolution=32`, source `sourceBitDepth=24`) AND for
 *   WL-FC2 Case C candidates (descriptor `bitResolution=24`, source `sourceBitDepth=16`) AND
 *   for WL-FC2 Case D candidates (descriptor `bitResolution∈{24,32}`, source `sourceBitDepth=16`)
 *   — this divergence is intentional: the bit-resolution correction lives at the post-ranking
 *   `TransportRegime`/`StreamSpec` construction site in [RegimeClassifier], not at the
 *   candidate level. Sort logic is unaffected because it does not consume `bitResolution`.
 *   See RegimeClassifier.kt (predicate + construction-site KDoc); WL-FC1 / WL-FC1b / WL-FC2 for the
 *   doctrinal extension.
 *
 * Pure Kotlin. No Android dependencies. JVM-testable.
 */
object RegimeRanker {

    /**
     * Ranking outcome: the winner and the principle that determined selection.
     */
    data class RankResult(
        val winner: TransportRegimeCandidate,
        val principle: RegimeSelectionPrinciple,
    )

    /**
     * Rank admitted candidates. Returns null if [candidates] is empty, for `BIT_PERFECT` without a
     * source format, and for `MODULATED_DSD` (which ranks no PCM alternate); otherwise exactly one
     * winner.
     *
     * @param candidates Admitted candidates from [RegimeAdmissionFilter].
     * @param policy Active fidelity policy.
     * @param sourceFormat Source format for SOURCE_MATCHING/BIT_PERFECT.
     * @param quirkProfile Device quirk profile for device-proven stability ranking.
     * @param requestedSampleRateHz Requested sample rate for stability check.
     */
    fun rank(
        candidates: List<TransportRegimeCandidate>,
        policy: FidelityPolicy,
        sourceFormat: SourceFormat? = null,
        quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
        requestedSampleRateHz: Int,
    ): RankResult? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) {
            return RankResult(
                winner = candidates.first(),
                principle = RegimeSelectionPrinciple.ONLY_CANDIDATE,
            )
        }

        return when (policy) {
            FidelityPolicy.WIDE -> rankWide(candidates, quirkProfile, requestedSampleRateHz)
            FidelityPolicy.SOURCE_MATCHING -> {
                if (sourceFormat != null) rankSourceMatching(candidates, sourceFormat)
                else rankWide(candidates, quirkProfile, requestedSampleRateHz)
            }
            FidelityPolicy.BIT_PERFECT -> {
                if (sourceFormat != null) rankBitPerfect(candidates, sourceFormat)
                else null // Classifier handles null-source rejection
            }
            // MODULATED_DSD never ranks a PCM alternate: the classifier's PCM arm refuses a PCM
            // source before admission and a DSD source never reaches the ranker. A null here is the
            // fail-closed answer (the classifier turns it into a typed rejection), never a winner.
            // (The single-candidate short-circuit above would hand a lone candidate to a creed
            // caller as a winner; it is unreachable for the creed only because the classifier
            // refuses first, before any candidate set exists.)
            FidelityPolicy.MODULATED_DSD -> null
            FidelityPolicy.HERETICAL -> error("unreachable — HERETICAL forks at the service; the engine never receives it")
            FidelityPolicy.PENITENT -> error("unreachable — PENITENT forks at the service before reaching engine regime ranking")
        }
    }

    /**
     * WIDE stable-policy ordering.
     *
     * Priority 1: Signal quality — bitResolution descending.
     * Priority 2: Bandwidth efficiency — subslotSize ascending (at equal bitResolution).
     * Priority 3: Device-proven stability — rate in stableSampleRatesHz preferred.
     * Priority 4: Deterministic tiebreak — alternateSetting ascending, then interface number
     * ascending (the interface number only separates two interfaces sharing an alt number).
     *
     * Total ordering guaranteed for a conformant DAC: the pair (alternateSetting, interfaceNumber)
     * is unique per candidate.
     */
    private fun rankWide(
        candidates: List<TransportRegimeCandidate>,
        quirkProfile: DeviceQuirkProfile,
        requestedSampleRateHz: Int,
    ): RankResult {
        val sorted = candidates.sortedWith(
            compareByDescending<TransportRegimeCandidate> { it.profile.bitResolution }
                .thenBy { it.profile.subslotSize }
                // L6: Known no-op — requestedSampleRateHz is constant across candidates,
                // so this evaluates identically for all. Retained for sort stability.
                // Revisit with fleet data to make per-candidate if needed.
                .thenBy { if (requestedSampleRateHz in quirkProfile.stableSampleRatesHz) 0 else 1 }
                .thenBy { it.profile.alternateSetting }
                .thenBy { it.profile.interfaceNumber }
        )

        val winner = sorted.first()
        val principle = attributePrinciple(winner, sorted, quirkProfile, requestedSampleRateHz)

        return RankResult(winner = winner, principle = principle)
    }

    /**
     * Determine which principle was decisive for the winner.
     *
     * Walks the ranking dimensions in priority order. The first
     * dimension where the winner is strictly better than all others
     * is the attributed principle.
     */
    private fun attributePrinciple(
        winner: TransportRegimeCandidate,
        sorted: List<TransportRegimeCandidate>,
        quirkProfile: DeviceQuirkProfile,
        requestedSampleRateHz: Int,
    ): RegimeSelectionPrinciple {
        val others = sorted.drop(1)

        // Priority 1: Signal quality — winner has strictly higher bitResolution?
        if (others.all { it.profile.bitResolution < winner.profile.bitResolution }) {
            return RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY
        }

        // Among those with same bitResolution as winner
        val sameBitRes = others.filter {
            it.profile.bitResolution == winner.profile.bitResolution
        }

        // Priority 2: Bandwidth efficiency — winner has strictly smaller subslot?
        if (sameBitRes.isNotEmpty() && sameBitRes.all {
                it.profile.subslotSize > winner.profile.subslotSize
            }) {
            return RegimeSelectionPrinciple.BANDWIDTH_EFFICIENCY
        }

        // Priority 3/4: Deterministic tiebreak — alternateSetting ascending, then interface number
        return RegimeSelectionPrinciple.DETERMINISTIC_TIEBREAK
    }


    /**
     * SOURCE_MATCHING ranking: proximity to source format.
     *
     * Priority 1: Bit-depth proximity — |bitResolution - sourceBitDepth| ascending.
     * Priority 2: Direction preference — upward (bitRes >= source) preferred over
     *             downward (bitRes < source). Upward requires only zero-padding (lossless);
     *             downward requires truncation (lossy).
     * Priority 3: Container efficiency — subslotSize ascending.
     * Priority 4: Deterministic tiebreak — alternateSetting ascending, then interface number
     * ascending (the interface number only separates two interfaces sharing an alt number).
     *
     * Total ordering guaranteed for a conformant DAC: the pair (alternateSetting, interfaceNumber)
     * is unique per candidate.
     */
    private fun rankSourceMatching(
        candidates: List<TransportRegimeCandidate>,
        sourceFormat: SourceFormat,
    ): RankResult {
        val sorted = candidates.sortedWith(
            compareBy<TransportRegimeCandidate> {
                kotlin.math.abs(it.profile.bitResolution - sourceFormat.sourceBitDepth)
            }
                .thenBy { if (it.profile.bitResolution >= sourceFormat.sourceBitDepth) 0 else 1 }
                .thenBy { it.profile.subslotSize }
                .thenBy { it.profile.alternateSetting }
                .thenBy { it.profile.interfaceNumber }
        )

        val winner = sorted.first()
        val principle = attributeSourceMatchingPrinciple(winner, sorted, sourceFormat)
        return RankResult(winner = winner, principle = principle)
    }

    /**
     * Determine which principle was decisive for SOURCE_MATCHING.
     */
    private fun attributeSourceMatchingPrinciple(
        winner: TransportRegimeCandidate,
        sorted: List<TransportRegimeCandidate>,
        sourceFormat: SourceFormat,
    ): RegimeSelectionPrinciple {
        val winnerDistance = kotlin.math.abs(winner.profile.bitResolution - sourceFormat.sourceBitDepth)
        val others = sorted.drop(1)

        // Exact bit-depth match
        if (winnerDistance == 0) return RegimeSelectionPrinciple.EXACT_SOURCE_MATCH

        // Winner has strictly closer proximity than all others
        if (others.all {
                kotlin.math.abs(it.profile.bitResolution - sourceFormat.sourceBitDepth) > winnerDistance
            }) {
            return RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY
        }

        // Equal proximity — winner resolved by direction, container, or tiebreak
        val sameDistance = others.filter {
            kotlin.math.abs(it.profile.bitResolution - sourceFormat.sourceBitDepth) == winnerDistance
        }
        val winnerUpward = winner.profile.bitResolution >= sourceFormat.sourceBitDepth
        if (winnerUpward && sameDistance.any { it.profile.bitResolution < sourceFormat.sourceBitDepth }) {
            return RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY
        }

        // Same distance and direction — container efficiency or alt tiebreak
        val sameDirectionAndDistance = sameDistance.filter {
            (it.profile.bitResolution >= sourceFormat.sourceBitDepth) == winnerUpward
        }
        if (sameDirectionAndDistance.isNotEmpty() && sameDirectionAndDistance.all {
                it.profile.subslotSize > winner.profile.subslotSize
            }) {
            return RegimeSelectionPrinciple.BANDWIDTH_EFFICIENCY
        }

        return RegimeSelectionPrinciple.DETERMINISTIC_TIEBREAK
    }


    /**
     * BIT_PERFECT ranking: ranks candidates by container efficiency, then tiebreak.
     *
     * **Precondition (per WL-FC1 / WL-FC1b / WL-FC2 disjunctive admission)**: The classifier's
     * BIT_PERFECT gate in [RegimeClassifier] admits candidates under the disjunctive
     * predicate (tight-pack OR Case A container expansion OR Case B container-width-reporting
     * OR Case C 16-in-S24_3LE OR Case D 16-in-4-byte-subslot).
     * Candidates entering this function have their `payloadFormat` already corrected at Seam 1
     * in the classifier (Case B: `S32_LE → S24_IN_32`; Case C: `S24_3LE → S16_IN_S24_3LE`;
     * Case D: `S24_IN_32|S32_LE → S16_IN_4BYTE_SUBSLOT`).
     * However, `profile.bitResolution` may diverge from `sourceBitDepth` at this stage for
     * WL-FC1b Case B AND for WL-FC2 Case C / Case D candidates — the bit-resolution correction
     * is applied at the post-ranking `TransportRegime`/`StreamSpec` construction site (Seam 2),
     * not here. Sort logic is unaffected because it does not consume `bitResolution`; the
     * subslot-ascending sort correctly prefers a tight-pack alt (subslot=3) over a
     * container-expansion alt (subslot=4) regardless of which case admitted the candidate.
     *
     * Among admitted survivors:
     * Priority 1: Container efficiency — subslotSize ascending (tight-pack preferred).
     * Priority 2: Deterministic tiebreak — alternateSetting ascending, then interface number
     * ascending (the interface number only separates two interfaces sharing an alt number).
     *
     * Principle is always [EXACT_SOURCE_MATCH] (multiple survivors)
     * or [ONLY_CANDIDATE] (single survivor, handled by caller).
     */
    private fun rankBitPerfect(
        candidates: List<TransportRegimeCandidate>,
        @Suppress("UNUSED_PARAMETER") sourceFormat: SourceFormat,
    ): RankResult? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) {
            return RankResult(candidates.first(), RegimeSelectionPrinciple.ONLY_CANDIDATE)
        }

        val sorted = candidates.sortedWith(
            compareBy<TransportRegimeCandidate> { it.profile.subslotSize }
                .thenBy { it.profile.alternateSetting }
                .thenBy { it.profile.interfaceNumber }
        )

        return RankResult(winner = sorted.first(), principle = RegimeSelectionPrinciple.EXACT_SOURCE_MATCH)
    }
}
