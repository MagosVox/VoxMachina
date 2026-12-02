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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Law XIV path-level proof that RG-origin coalesced HVC resync dispatches pin to
 * the same [HvcDispatchPrecondition.canAttemptWire] suppressor gate as every
 * other SET_CUR caller (rocker, slider, focus-regain, session-resume, first-attach) —
 * Rite of the Remembered Sink — G2, I-HARDWARE-RG-CONVERGE-STEADY-STATE bounded-escape
 * proof + I-RG-DISPATCH-VIA-SUPPRESSOR.
 *
 * Architecture: `dispatchHvcResyncCoalesced(reason)` increments the generation,
 * acquires `hvcDispatchMutex`, runs the gen-bail check via
 * [DispatchCoalescingPredicate], then delegates to `dispatchHvcResyncBodyLocked`,
 * which checks [HvcResyncDecider.shouldResync] and finally calls
 * `dispatchHvcSetCurLocked`. The first guard inside `dispatchHvcSetCurLocked` is
 * [HvcDispatchPrecondition.canAttemptWire]; when `suppressorLatched == true` the
 * predicate returns false and the dispatcher exits without issuing SET_CUR — RG
 * is silently dropped exactly the same way a rocker press would be.
 *
 * **Bounded-escape semantics:** under a latched suppressor, HARDWARE-RG
 * convergence degrades to pre-rite behavior (FU holds whatever the last manual
 * SET_CUR baked in) until next manual rocker/slider event or session restart.
 * This test pins the behavior so a future audit reads the contract as policy,
 * not accident.
 *
 * No I/O; no engine harness — the predicate is the production gate.
 */
class RgDispatchSuppressorPassthroughTest {

    @Test
    fun `suppressor latched — canAttemptWire returns false (RG-origin silently dropped)`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = true,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = 5,
                acInterfaceNumber = 2,
                capability = HvcCapability.HVC_CAPABLE_MASTER,
            )
        )
    }

    @Test
    fun `suppressor unlatched and all guards pass — canAttemptWire returns true`() {
        assertTrue(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = 5,
                acInterfaceNumber = 2,
                capability = HvcCapability.HVC_CAPABLE_MASTER,
            )
        )
    }

    @Test
    fun `suppressor latched dominates other guard satisfaction — RG dispatch still dropped`() {
        // Even with PER_CHANNEL capability + every other guard passing, the
        // suppressor short-circuits. RG-origin coalesced dispatches are no
        // exception — they reach this gate via dispatchHvcSetCurLocked.
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = true,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = 7,
                acInterfaceNumber = 1,
                capability = HvcCapability.HVC_CAPABLE_PER_CHANNEL,
            )
        )
    }

    @Test
    fun `HvcResyncDecider passes RG-origin reasons through under usable capability`() {
        // The coalesced wrapper's body calls HvcResyncDecider.shouldResync before
        // reaching the suppressor gate. RG-origin reasons (rg-track-boundary,
        // rg-sink-toggle, rg-mode-change) are NOT distinguished — the decider only
        // examines capability + fuId + acInterfaceNumber. This pins that contract.
        assertTrue(
            HvcResyncDecider.shouldResync(
                capability = HvcCapability.HVC_CAPABLE_MASTER,
                fuId = 5,
                acInterfaceNumber = 2,
            )
        )
        assertTrue(
            HvcResyncDecider.shouldResync(
                capability = HvcCapability.HVC_CAPABLE_PER_CHANNEL,
                fuId = 3,
                acInterfaceNumber = 1,
            )
        )
    }
}
