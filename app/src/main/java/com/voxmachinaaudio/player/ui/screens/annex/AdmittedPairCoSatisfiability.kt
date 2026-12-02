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

package com.voxmachinaaudio.player.ui.screens.annex

import com.voxmachinaaudio.player.audio.DescriptorProfile

/**
 * Pure co-satisfiability helpers: the (rate, depth) pairs a DAC advertises, and the grey-out / auto-revert rules
 * over them. Read by the Wide output picker (`WideOutputPicker`) and the Source Matching Whetstone's enable predicate.
 *
 * Its only readers are the Wide output choice and the Whetstone.
 *
 * **Problem:** the Wide picker's rate and depth jointly constrain alt selection. One alt carries BOTH
 * `(rateHz, bitResolution)`. The UI must grey out values on one axis that cannot be co-satisfied with the
 * current choice on the other axis — i.e. no single admitted alt carries both the candidate value AND the
 * other axis's current choice simultaneously.
 *
 * **Grey-out, never narrow-down:** every advertised value is always shown.
 * Non-co-satisfiable values are rendered disabled; they are never removed from the UI.
 *
 * **Conflict / auto-revert rule:** when choosing axis A orphans axis B's existing choice
 * (no alt carries both the new A value and the existing B choice), B is automatically
 * reverted to `null` (Auto).
 *
 * **Pure Kotlin. No Android dependencies. JVM-testable.**
 */

// ── Data types ─────────────────────────────────────────────────────────────────

/**
 * The advertised PCM (rate, depth) pairs that survive co-satisfaction analysis.
 *
 * Derived once from [profiles] via [computeAdmittedPairs]; serves as the stable
 * input to all co-satisfiability queries so the pair-extraction is not repeated
 * per query.
 */
internal data class AdmittedPairs(
    /** All (rateHz, bitResolution) pairs from admitted PCM alts. */
    val pairs: List<Pair<Int, Int>>,
    /** Distinct PCM rates advertised across all admitted alts, ascending. */
    val advertisedRates: List<Int>,
    /** Distinct bit depths advertised across all admitted alts, ascending. */
    val advertisedDepths: List<Int>,
)

// ── Pair extraction ────────────────────────────────────────────────────────────

/**
 * Extracts all (rateHz, bitResolution) pairs from the DAC's admitted PCM descriptor profiles.
 *
 * DSD alts (`FORMAT_TYPE_RAW_DATA`) are excluded — they carry no PCM rate/depth co-satisfaction
 * semantics. Continuous-range alts contribute every rate in [DescriptorProfile.sampleRates]
 * (the canonical ladder expansion) paired with their `bitResolution`.
 *
 * @param profiles Descriptor profiles from `dacCapabilities.descriptorProfiles`.
 * @return A [AdmittedPairs] with all pairs and distinct sorted axes.
 */
internal fun computeAdmittedPairs(profiles: List<DescriptorProfile>): AdmittedPairs {
    val pairs = mutableListOf<Pair<Int, Int>>()
    for (profile in profiles) {
        // DSD alts are PCM-orthogonal — exclude from co-satisfaction.
        if (profile.formatType == DescriptorProfile.FORMAT_TYPE_RAW_DATA) continue
        val depth = profile.bitResolution
        for (rate in profile.sampleRates) {
            pairs += rate to depth
        }
    }
    val advertisedRates = pairs.map { it.first }.toSortedSet().toList()
    val advertisedDepths = pairs.map { it.second }.toSortedSet().toList()
    return AdmittedPairs(pairs, advertisedRates, advertisedDepths)
}

// ── Enabled-axis queries ───────────────────────────────────────────────────────

/**
 * Computes the set of rate values that are **enabled** (co-satisfiable) given the current
 * [chosenDepth].
 *
 * A rate `r` is enabled iff some admitted pair `(r, d)` exists where `d == chosenDepth`
 * (or [chosenDepth] is null — all advertised rates are enabled when depth is Auto).
 *
 * @param admitted The pre-computed [AdmittedPairs] for the connected DAC.
 * @param chosenDepth The currently chosen depth, or `null` for Auto (no choice).
 * @return Set of enabled rate values. Empty iff [admitted.pairs] is empty.
 */
internal fun enabledRates(admitted: AdmittedPairs, chosenDepth: Int?): Set<Int> {
    if (chosenDepth == null) return admitted.advertisedRates.toHashSet()
    return admitted.pairs
        .filter { (_, depth) -> depth == chosenDepth }
        .map { (rate, _) -> rate }
        .toHashSet()
}

/**
 * Computes the set of depth values that are **enabled** (co-satisfiable) given the current
 * [chosenRate].
 *
 * A depth `d` is enabled iff some admitted pair `(r, d)` exists where `r == chosenRate`
 * (or [chosenRate] is null — all advertised depths are enabled when rate is Auto).
 *
 * @param admitted The pre-computed [AdmittedPairs] for the connected DAC.
 * @param chosenRate The currently chosen rate in Hz, or `null` for Auto (no choice).
 * @return Set of enabled bit-depth values. Empty iff [admitted.pairs] is empty.
 */
internal fun enabledDepths(admitted: AdmittedPairs, chosenRate: Int?): Set<Int> {
    if (chosenRate == null) return admitted.advertisedDepths.toHashSet()
    return admitted.pairs
        .filter { (rate, _) -> rate == chosenRate }
        .map { (_, depth) -> depth }
        .toHashSet()
}

// ── Conflict / auto-revert ─────────────────────────────────────────────────────

/**
 * Applies the conflict / auto-revert rule: if staging a new [newRate] orphans the existing
 * [currentDepth] choice (no admitted pair carries both), returns `null` (revert depth to Auto).
 * Otherwise returns [currentDepth] unchanged.
 *
 * **Rate → depth direction:** called when the user picks a rate in the Wide picker.
 *
 * @param admitted The pre-computed [AdmittedPairs] for the connected DAC.
 * @param newRate The rate being chosen.
 * @param currentDepth The currently chosen depth.
 * @return [currentDepth] if co-satisfiable; `null` (Auto) if orphaned.
 */
internal fun resolveDepthAfterRateChange(
    admitted: AdmittedPairs,
    newRate: Int,
    currentDepth: Int?,
): Int? {
    if (currentDepth == null) return null  // already Auto; nothing to revert
    val coSatisfiable = admitted.pairs.any { (r, d) -> r == newRate && d == currentDepth }
    return if (coSatisfiable) currentDepth else null
}

/**
 * Applies the conflict / auto-revert rule in the depth → rate direction: if staging a new
 * [newDepth] orphans the existing [currentRate] choice (no admitted pair carries both), returns
 * `null` (revert rate to Auto). Otherwise returns [currentRate] unchanged.
 *
 * **Depth → rate direction:** called when the user picks a depth in the Wide picker.
 *
 * @param admitted The pre-computed [AdmittedPairs] for the connected DAC.
 * @param newDepth The depth being chosen.
 * @param currentRate The currently chosen rate in Hz.
 * @return [currentRate] if co-satisfiable; `null` (Auto) if orphaned.
 */
internal fun resolveRateAfterDepthChange(
    admitted: AdmittedPairs,
    newDepth: Int,
    currentRate: Int?,
): Int? {
    if (currentRate == null) return null  // already Auto; nothing to revert
    val coSatisfiable = admitted.pairs.any { (r, d) -> r == currentRate && d == newDepth }
    return if (coSatisfiable) currentRate else null
}
