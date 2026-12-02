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
 * Immutable snapshot of the four Codex covenant-reveal gate signals.
 *
 * Consolidates the four reactive inputs that drive locked/unlocked rendering across
 * the Codex screen:
 * - [sanctumUnlocked] — whether the Sanctum Anamnesium has been opened (10-tap rite).
 * - [firstAuguryFired] — whether the Engine has ever conferred at least one Augury
 *   (axis='augury_unlock' EXISTS sentinel; survives cross-device restore via .vox-annal).
 * - [reliquariumUnlocked] — whether the Reliquarium Threshold join sentinel exists in
 *   sanctum_events (axis='reliquarium_traced'; written by SanctumWriter.recordReliquariumTraced
 *   on tap-to-join completion; also EXISTS-predicate from reliquariumUnlockedFlow).
 * - [firstLossGraduated] — whether any loss has graduated to `sanctum_loss_ledger`
 *   (whole-table EXISTS sentinel from firstLossGraduatedFlow). The reveal credential
 *   for Codex entry XXXVII, conjoined with
 *   [sanctumUnlocked] at the render site so XXXVII cannot reveal pre-Sanctum.
 *
 * Produced by [codexGatesFlow] via Room-backed reactive sources, de-duplicated by
 * structural equality (distinctUntilChanged). The combiner takes independent Boolean
 * flows, not a single wider query, as in the heretikaGatesFlow precedent.
 *
 * ## C1 Hermeticity
 * This file is in `data.sanctum` — no `engine.*` or `audio.*` imports (charter.H1, Hermeticity).
 */
public data class CodexGates(
    val sanctumUnlocked: Boolean,
    val firstAuguryFired: Boolean,
    val reliquariumUnlocked: Boolean,
    val firstLossGraduated: Boolean,
)

/**
 * Reactive combiner that produces a [Flow] of [CodexGates] from four Room-backed sources.
 *
 * Consolidates the Auguries + Memoriae Sacrae EXISTS→Flow gates and the Sanctum
 * latch into one reactive snapshot, mirroring [heretikaGatesFlow]. Terminates with
 * [distinctUntilChanged] so repeated identical snapshots collapse — inserts that leave all
 * four fields unchanged (e.g. non-covenant sanctum_events rows) pass through the
 * [CodexGates] structural-equality filter silently.
 *
 * ## Sources
 * - [sanctumUnlockedFlow]: from
 *   [com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.sanctumUnlocked].
 * - [firstAuguryFiredFlow]: from
 *   [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.auguryUnlockedFlow].
 * - [reliquariumUnlockedFlow]: from
 *   [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.reliquariumUnlockedFlow].
 * - [firstLossGraduatedFlow]: from
 *   [com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao.firstLossGraduatedFlow].
 *
 * ## C1 Hermeticity
 * This function and its enclosing file are in `data.sanctum` — no `engine.*` or
 * `audio.*` imports (charter.H1, Hermeticity).
 *
 * @param sanctumUnlockedFlow reactive Sanctum unlock state.
 * @param firstAuguryFiredFlow reactive first-Augury-conferred sentinel (false until
 *   any augury_unlock row exists in sanctum_events).
 * @param reliquariumUnlockedFlow reactive Reliquarium join sentinel (false until the
 *   reliquarium_traced one-shot row exists in sanctum_events).
 * @param firstLossGraduatedFlow reactive loss-ledger sentinel (false until any row
 *   exists in sanctum_loss_ledger; from
 *   [com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao.firstLossGraduatedFlow]).
 * @return a cold Flow that emits a new [CodexGates] only when any gate state changes.
 */
public fun codexGatesFlow(
    sanctumUnlockedFlow: Flow<Boolean>,
    firstAuguryFiredFlow: Flow<Boolean>,
    reliquariumUnlockedFlow: Flow<Boolean>,
    firstLossGraduatedFlow: Flow<Boolean>,
): Flow<CodexGates> =
    combine(
        sanctumUnlockedFlow,
        firstAuguryFiredFlow,
        reliquariumUnlockedFlow,
        firstLossGraduatedFlow,
    ) { s, a, r, l ->
        CodexGates(
            sanctumUnlocked = s,
            firstAuguryFired = a,
            reliquariumUnlocked = r,
            firstLossGraduated = l,
        )
    }.distinctUntilChanged()
