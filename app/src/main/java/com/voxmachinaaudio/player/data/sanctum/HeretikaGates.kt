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

package com.voxmachinaaudio.player.data.sanctum

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Sealed identity type for the seven Codex Heretika entries.
 *
 * Seven `object` singletons — Frontispiece plus Entries I through VI.
 * The [ordered] list is the canonical render order of the dais TOC.
 *
 * ## All implementations MUST be `object` (singleton, no constructor parameters).
 *
 * The pin test asserts correctness via:
 * ```kotlin
 * ordered.toSet() == HeretikaEntryId::class.sealedSubclasses
 *     .mapNotNull { it.objectInstance }.toSet()
 * ```
 * A parametered class implementation would produce a null `objectInstance`,
 * silently dropping from BOTH sides of the equality and masking drift.
 * The object-only convention is structurally required for the pin to work;
 * future maintainers MUST honor it.
 *
 * ## No Entry VII
 * The codex ends at VI by the book's own silence. The sealed type enforces this:
 * adding VII is a compile error at every exhaustive `when` over this type, not a
 * runtime defect. No VII object shall be added.
 */
public sealed interface HeretikaEntryId {
    /** The frontispiece — the hectic acolyte. Requires Sanctum unlock + the XXVII read-sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV). */
    public object Frontispiece : HeretikaEntryId

    /** Entry I — "the edge of the eye." Requires ≥25 heretical natural completions. */
    public object I : HeretikaEntryId

    /** Entry II — "depths of the dark." Requires ≥50 heretical natural completions. */
    public object II : HeretikaEntryId

    /** Entry III — "seal we do not forge." Requires ≥100 heretical natural completions. */
    public object III : HeretikaEntryId

    /** Entry IV — "suffered heresy." Requires ≥200 heretical natural completions. */
    public object IV : HeretikaEntryId

    /** Entry V — "limb that can be cut." Requires ≥400 heretical natural completions. */
    public object V : HeretikaEntryId

    /** Entry VI — "sealed vessels." Requires ≥800 heretical natural completions. */
    public object VI : HeretikaEntryId

    public companion object {
        /**
         * Canonical render order of the dais TOC — Frontispiece first, then I through VI.
         *
         * All render loops MUST iterate this list, never an integer count or unconstrained
         * loop. This ensures no VII row can be produced through any code path.
         */
        public val ordered: List<HeretikaEntryId> =
            listOf(Frontispiece, I, II, III, IV, V, VI)
    }
}

/**
 * Immutable snapshot of the current Codex Heretika gate state.
 *
 * Derives all seven unlock predicates from three primitive inputs:
 * - [sanctumUnlocked] — whether the Sanctum Anamnesium has been opened (10-tap rite).
 * - [xxviiRead] — whether XXXIV's unlocked body has been dwelled in for ≥3s (sentinel).
 * - [hereticalCompletions] — cumulative count of natural heretical-pipeline EOS completions.
 *
 * Produced by [heretikaGatesFlow] via Room-backed reactive sources, de-duplicated by
 * structural equality (`distinctUntilChanged()`). Inserts that leave all three fields
 * unchanged collapse; because [hereticalCompletions] is a value field, a new completion
 * does re-emit. The *unlock predicates* ([isUnlocked]) flip at exactly seven crossings
 * over a listener's lifetime (Frontispiece + I–VI); the snapshot tracks the live count
 * between them.
 *
 * ## Progressive Reveal — render implication
 *
 * The dais TOC renders only entries that are unlocked OR are the first locked entry:
 * ```kotlin
 * val visibleEntries: List<HeretikaEntryId> = HeretikaEntryId.ordered
 *     .filterIndexed { i, id ->
 *         gates.isUnlocked(id) || HeretikaEntryId.ordered.take(i).all { gates.isUnlocked(it) }
 *     }
 * ```
 * Only the first locked entry carries a hint; deeper entries render redacted-no-hint.
 *
 * ## No Entry VII
 * The exhaustive `when` in [isUnlocked] is a compile-time guard: adding a VII object
 * to [HeretikaEntryId] forces a new branch here, preventing silent omission.
 */
public data class HeretikaGates(
    val sanctumUnlocked: Boolean,
    val xxviiRead: Boolean,
    val hereticalCompletions: Long,
) {
    /**
     * Returns `true` if the given Heretika entry is unlocked under the current gate state.
     *
     * Thresholds:
     * - Frontispiece: Sanctum unlocked AND XXVII read (3-second viewport dwell sentinel).
     * - I: ≥25 natural heretical completions.
     * - II: ≥50; III: ≥100; IV: ≥200; V: ≥400; VI: ≥800.
     *
     * The `when` is exhaustive over the sealed type. Any future addition of an Entry VII
     * object to [HeretikaEntryId] is a compile error here — not a runtime defect.
     */
    public fun isUnlocked(id: HeretikaEntryId): Boolean = when (id) {
        HeretikaEntryId.Frontispiece -> sanctumUnlocked && xxviiRead
        HeretikaEntryId.I            -> hereticalCompletions >= 25
        HeretikaEntryId.II           -> hereticalCompletions >= 50
        HeretikaEntryId.III          -> hereticalCompletions >= 100
        HeretikaEntryId.IV           -> hereticalCompletions >= 200
        HeretikaEntryId.V            -> hereticalCompletions >= 400
        HeretikaEntryId.VI           -> hereticalCompletions >= 800
    }
}

/**
 * Reactive combiner that produces a [Flow] of [HeretikaGates] derived from three
 * Room-backed sources.
 *
 * Terminates with [distinctUntilChanged] so repeated identical snapshots collapse: inserts
 * that do not alter any of the three fields (e.g. `heretical_listening` /
 * `heretical_session_start` rows, which leave the completion count untouched) pass through
 * the [HeretikaGates] structural-equality filter silently. A `heretical_completion` insert
 * increments [HeretikaGates.hereticalCompletions] and therefore does re-emit; the *unlock
 * state* itself flips at seven crossings (Frontispiece, I, II, III, IV, V, VI) over a
 * listener's lifetime.
 *
 * ## Sources
 * - [sanctumUnlockedFlow]: from [com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.sanctumUnlocked].
 * - [xxviiReadFlow]: from [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.codexXxviiReadFlow].
 * - [hereticalCompletionsFlow]: from [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.hereticalCompletionsCount].
 *
 * ## C1 Hermeticity
 * This function and its enclosing file are in `data.sanctum` — no `engine.*` or
 * `audio.*` imports (charter.H1, Hermeticity).
 *
 * @param sanctumUnlockedFlow reactive Sanctum unlock state.
 * @param xxviiReadFlow reactive XXVII read-sentinel state (false until the read emit fires).
 * @param hereticalCompletionsFlow reactive count of natural heretical completions.
 * @return a cold Flow that emits a new [HeretikaGates] only when the gate state changes.
 */
public fun heretikaGatesFlow(
    sanctumUnlockedFlow: Flow<Boolean>,
    xxviiReadFlow: Flow<Boolean>,
    hereticalCompletionsFlow: Flow<Long>,
): Flow<HeretikaGates> =
    combine(
        sanctumUnlockedFlow,
        xxviiReadFlow,
        hereticalCompletionsFlow,
    ) { sanctumUnlocked, xxviiRead, completions ->
        HeretikaGates(
            sanctumUnlocked = sanctumUnlocked,
            xxviiRead = xxviiRead,
            hereticalCompletions = completions,
        )
    }.distinctUntilChanged()
