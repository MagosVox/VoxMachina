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

package com.voxmachinaaudio.player.data.scan

/**
 * Shared pure kernel for WorkManager rotating-slot self-rechain scheduling.
 *
 * **Extracted from [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer]
 * so the rotating-slot self-REPLACE-cure invariant lives in ONE implementation
 * (a continuation's own enqueue must never cancel the WorkSpec it is running
 * under; see that class's `CONTINUATION_WORK_NAME_A` KDoc, "The cure" section).
 * BACKFILL is its one consumer; the kernel stays a pure module so it remains
 * testable with no WorkManager.**
 *
 * **Deliberately a PURE, stateless module — zero WorkManager/Context
 * coupling.** Every function here is a plain function of plain values; no
 * Android framework type, no `androidx.work` type, appears anywhere in this
 * file. This is what makes [nextContinuationSlot] directly unit-testable with
 * zero `WorkManager`/Robolectric dependency, and what makes the table-equivalence
 * proof against the pre-extraction inline logic
 * ([com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer]'s
 * own now-delegating `nextContinuationSlot`/`continuationWorkNameForSlot`)
 * possible without any Android test infrastructure.
 *
 * **Do NOT share the shell.** Each
 * `*Initializer`/companion object (constraints, period, work-name constants,
 * `scheduleContinuation` request builder, cancel, and the external-trigger
 * enqueue policy) stays with its consumer (BACKFILL) — this
 * kernel is not parameterized by a constraint set. This module carries only the
 * work-name-agnostic slot-alternation arithmetic and the re-chain gap constant;
 * nothing else.
 */
object ContinuationSlots {

    /** Slot-A marker value — the hop-1 default (a fresh, non-continuation
     *  invocation, or an unrecognized marker, always targets this slot; see
     *  [nextContinuationSlot]). */
    const val SLOT_A: String = "a"

    /** Slot-B marker value — [nextContinuationSlot]'s target from [SLOT_A]. */
    const val SLOT_B: String = "b"

    /** `inputData` key carrying which continuation slot a fired worker
     *  request is running under — `null`/absent means "not a continuation"
     *  (the periodic anchor, or a bare external-trigger kick). Only a given
     *  worker's OWN `inputData` is ever read back by that same worker. */
    const val KEY_CONTINUATION_SLOT: String = "continuation_slot"

    /** A consumer's pair of rotating-slot unique WorkManager work names —
     *  deliberately TWO distinct names, mirroring
     *  [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A]/
     *  `CONTINUATION_WORK_NAME_B`'s own pre-extraction pair. */
    data class WorkNamePair(val slotA: String, val slotB: String)

    /**
     * The slot-alternation helper — side-effect-free. Given the slot
     * [currentSlot] the CURRENTLY RUNNING worker is executing under (`null`
     * = not a continuation at all — the periodic anchor, or a bare external
     * kick), returns the slot the NEXT hop must target — always the OTHER
     * slot from [currentSlot], or [SLOT_A] when [currentSlot] is `null` or
     * unrecognized (the hop-1 case: there is no "other slot" from nothing,
     * so hop 1 always starts the rotation at A). This is the invariant that
     * makes a continuation's own self-REPLACE enqueue never cancel the
     * WorkSpec it is itself running under — see
     * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer]'s
     * own class KDoc, "The cure" section, for the full defect this closes.
     */
    fun nextContinuationSlot(currentSlot: String?): String = when (currentSlot) {
        SLOT_A -> SLOT_B
        SLOT_B -> SLOT_A
        else -> SLOT_A
    }

    /** Resolve a slot marker to its unique WorkManager work name within
     *  [names] — an unrecognized/absent marker degrades to [names]'s slot-A
     *  name (the same "no slot in inputData" default [nextContinuationSlot]
     *  itself resolves to), never a throw. */
    fun workNameForSlot(slot: String, names: WorkNamePair): String = when (slot) {
        SLOT_B -> names.slotB
        else -> names.slotA
    }
}

/**
 * The re-chain gap constant. The decision itself, and the wake-storm guard it carries, live in
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillReChainDecision];
 * BACKFILL is this object's one consumer.
 */
object ReChainDecision {

    /** The re-chain gap after a governor halt — long enough that a rapid
     *  governor flap does not produce a hot re-enqueue loop. A pass that ended
     *  on its own time bound after progress re-chains with no gap
     *  ([com.voxmachinaaudio.player.data.loudness.scan.BackfillReChainDecision.reChainDelaySeconds]).
     *  Mirrors
     *  [com.voxmachinaaudio.player.data.loudness.scan.BackfillReChainDecision.RECHAIN_DELAY_SECONDS]'s
     *  own value. */
    const val RECHAIN_DELAY_SECONDS: Long = 60L
}
