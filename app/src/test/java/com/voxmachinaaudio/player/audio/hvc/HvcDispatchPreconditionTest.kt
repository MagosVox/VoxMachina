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
 * Law XIV path-level proof for [HvcDispatchPrecondition.canAttemptWire].
 *
 * The predicate names the early-return conditions of
 * [com.voxmachinaaudio.player.service.PlaybackService.dispatchHvcSetCurLocked]; its
 * boolean result IS the dispatcher's wire-attempt gate, propagated as
 * [com.voxmachinaaudio.player.service.PlaybackService.HvcGestureOutcome.dispatched].
 *
 * IMPORTANT — persistence gate correction (I-PERSIST-USER-INTENT, Rite of the Durable Sink):
 * [HvcDispatchPrecondition.canAttemptWire] returning `false` means the wire was NOT attempted.
 * It does NOT mean "do not persist." Persistence is gated on
 * [com.voxmachinaaudio.player.service.PlaybackService.HvcGestureOutcome.survived]
 * (non-coalesced), which is independent of [canAttemptWire]'s result. A STALL-suppressed
 * survivor (suppressor latched → `canAttemptWire = false`, but `survived = true`) MUST persist
 * its intended setpoint. See [DispatchHvcSetCurReturnContractTest] for that gate-shape proof.
 *
 * This file tests only the predicate's own wire-gate semantics (all conditions → true/false).
 *
 * Rite of the Remembered Sink — G1 / Rite of the Durable Sink — G1.
 */
class HvcDispatchPreconditionTest {

    @Test
    fun `all preconditions satisfied — returns true`() {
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
    fun `suppressor latched — wire returns false (but survivor still persists per I-PERSIST-USER-INTENT)`() {
        // canAttemptWire = false → dispatched = false on the wire attempt.
        // This does NOT suppress persistence for a non-coalesced survivor.
        // The persist gate is outcome.survived (see DispatchHvcSetCurReturnContractTest).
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
    fun `null device — returns false`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = false,
                connectionNonNull = true,
                fuId = 5,
                acInterfaceNumber = 2,
                capability = HvcCapability.HVC_CAPABLE_MASTER,
            )
        )
    }

    @Test
    fun `null connection — returns false`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = true,
                connectionNonNull = false,
                fuId = 5,
                acInterfaceNumber = 2,
                capability = HvcCapability.HVC_CAPABLE_MASTER,
            )
        )
    }

    @Test
    fun `null fuId — returns false`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = null,
                acInterfaceNumber = 2,
                capability = HvcCapability.HVC_CAPABLE_MASTER,
            )
        )
    }

    @Test
    fun `null acInterfaceNumber — returns false`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = 5,
                acInterfaceNumber = null,
                capability = HvcCapability.HVC_CAPABLE_MASTER,
            )
        )
    }

    @Test
    fun `null capability — returns false`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = 5,
                acInterfaceNumber = 2,
                capability = null,
            )
        )
    }

    @Test
    fun `unusable capability HVC_DEGENERATE — returns false`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = 5,
                acInterfaceNumber = 2,
                capability = HvcCapability.HVC_DEGENERATE,
            )
        )
    }

    @Test
    fun `unusable capability HVC_ABSENT — returns false`() {
        assertFalse(
            HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = false,
                deviceNonNull = true,
                connectionNonNull = true,
                fuId = 5,
                acInterfaceNumber = 2,
                capability = HvcCapability.HVC_ABSENT,
            )
        )
    }
}
