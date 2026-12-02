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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.engine.FidelityPolicyRefusal

/**
 * What one run of the locked policy-apply body actually did.
 *
 * `PlaybackService.applyFidelityPolicy` keeps its `FidelityPolicyRefusal?` contract for its callers; the
 * private locked body returns this typed outcome so a caller that holds the flip lock itself - the creed's
 * witness decision - never infers success from a `null` (a `null` return also covered the "a flip is
 * already in flight" no-op). Note what the body does BEFORE it can report anything but a pre-check
 * refusal: it PUBLISHES the selected policy unconditionally, and when asked to persist it also writes
 * ahead (I-INTENT-WRITE-AHEAD) and clears the pending creed; the physical change comes after. Only a
 * pre-check [Refused] leaves everything as it was.
 */
internal sealed interface ApplyOutcome {
    /** The policy was admitted and carried through (published, and persisted when asked). */
    data object Applied : ApplyOutcome

    /** The Engine refused the policy (at the pre-check or at the relay); the typed verdict rides along. */
    data class Refused(val refusal: FidelityPolicyRefusal) : ApplyOutcome

    /**
     * The engine relay did not happen: a flip is already in flight ([flipInProgress] = true, the
     * `ReleasingUsb` window) or the owner/policy combination is not one the body handles. The selected
     * policy has ALREADY been published (unconditionally), and when the call persisted the write-ahead
     * and `clearPending` have run too (I-INTENT-WRITE-AHEAD, intended: the in-flight flip lands on the
     * persisted value). Only the store write, `clearPending` and the notice flag are persist-gated; a
     * non-persisting `Ignored` has still published the selected policy, so the caller's realignment
     * (or the next witnessed profile) is what brings the UI back to what the engine holds.
     */
    data class Ignored(val flipInProgress: Boolean) : ApplyOutcome
}
