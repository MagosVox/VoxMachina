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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Pure predicate naming the early-return conditions of
 * [com.voxmachinaaudio.player.service.PlaybackService.dispatchHvcSetCurLocked]
 * (the locked body all three dispatch wrappers invoke —
 * [com.voxmachinaaudio.player.service.PlaybackService.dispatchHvcSetCur],
 * the resync body, and the gesture-coalesced wrapper).
 *
 * Returns true when ALL preconditions for a wire-attempt are satisfied (STALL
 * suppressor not latched, device + connection present, fuId + acInterfaceNumber
 * non-null, capability non-null AND usable). Returns false when any precondition
 * fails — the locked body then returns false without issuing SET_CUR. This result
 * propagates to [HvcGestureOutcome.dispatched], which is a DIAGNOSTIC field only.
 * Persistence is NOT gated on [HvcGestureOutcome.dispatched]; it is gated on
 * [HvcGestureOutcome.survived] (the not-coalesced signal).
 * A survivor whose wire attempt failed still persists.
 *
 * Mirrors the [HvcResyncDecider] extraction pattern. No I/O. The boolean is the
 * sum of the dispatcher's null-guards excluding the actual control-transfer
 * outcome — a transfer that STALLs at the wire still counts as "attempted"
 * (mutex was acquired, suppressor counter is updated).
 *
 */
internal object HvcDispatchPrecondition {

    fun canAttemptWire(
        suppressorLatched: Boolean,
        deviceNonNull: Boolean,
        connectionNonNull: Boolean,
        fuId: Int?,
        acInterfaceNumber: Int?,
        capability: HvcCapability?,
    ): Boolean {
        if (suppressorLatched) return false
        if (!deviceNonNull || !connectionNonNull) return false
        if (fuId == null || acInterfaceNumber == null) return false
        if (capability == null || !capability.isUsable) return false
        return true
    }
}
