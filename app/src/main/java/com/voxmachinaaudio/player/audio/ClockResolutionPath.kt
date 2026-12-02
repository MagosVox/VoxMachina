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

package com.voxmachinaaudio.player.audio

/**
 * Selector control instruction: issue SET_CUR(CS_CLOCK_SELECTOR_CONTROL) on [selectorEntityId]
 * selecting [chosenSourceIndex] (1-based, per UAC2 spec §5.2.5.1).
 *
 * NOTE: intentionally left public (not `internal`) because [DescriptorProfile.selectorControls]
 * is a public `val` of type `List<SelectorControl>`. Marking this `internal` would break
 * [DescriptorProfile]'s public API surface.
 */
data class SelectorControl(
    val selectorEntityId: Int,
    /** 1-based index into the selector's source list (UAC2 §5.2.5.1). */
    val chosenSourceIndex: Int,
)

/**
 * Result of a single clock topology traversal attempt.
 *
 * [clockSourceId] is null when traversal failed.
 * [selectorControls] lists selector nodes traversed, root-to-leaf, for SET_CUR issuance.
 * Multiplier nodes do NOT appear in [selectorControls] — they are pass-through.
 */
internal data class ResolveResult(
    val clockSourceId: Int?,
    val path: ClockResolutionPath,
    val selectorControls: List<SelectorControl>,
)

/**
 * Diagnostic classification of the clock resolution path taken.
 *
 * NOTE: intentionally left public (not `internal`) because [DescriptorProfile.clockResolutionPath]
 * is a public `val` of type [ClockResolutionPath]. Marking this `internal` would break
 * [DescriptorProfile]'s public API surface.
 */
enum class ClockResolutionPath {
    /** terminal → source directly, no intermediate entities. */
    DIRECT,
    /** One or more selectors, no multipliers. */
    VIA_SELECTOR,
    /** One or more multipliers in path (dominates regardless of selectors). */
    VIA_MULTIPLIER,
    /** Two or more selectors, no multipliers. */
    MULTI_HOP,
    /** MAX_HOPS exceeded — path depth guard triggered. */
    DEPTH_FAIL,
    /** Cycle detected in the entity graph and stack exhausted with no source found. */
    CYCLE,
    /** Stack drained without reaching any clock source — unknown entity in graph. */
    UNKNOWN_ENTITY,
    /** Terminal has no clock link — UAC1 device or terminal not mapped. */
    NOT_UAC2,
}
