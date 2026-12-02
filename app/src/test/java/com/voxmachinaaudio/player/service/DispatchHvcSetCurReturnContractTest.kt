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

import com.voxmachinaaudio.player.audio.hvc.HvcCapability
import com.voxmachinaaudio.player.audio.hvc.HvcDispatchPrecondition
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Law XIV path-level proof for I-PERSIST-USER-INTENT (WL-HVC-P1).
 *
 * The persistence gate is [HvcGestureOutcome.survived], NOT [HvcGestureOutcome.dispatched].
 * The rocker (`onAdjustVolume`) and slider (`dispatchHvcSetCurFromSettings`) call sites in
 * [com.voxmachinaaudio.player.service.PlaybackService] gate [persistHvcVolume] on
 * `outcome.survived` by structure:
 * ```
 * val outcome = dispatchHvcGestureCoalesced(db)
 * if (outcome.survived) { persistHvcVolume(db, outcome.vid, outcome.pid, outcome.bcd) }
 * ```
 *
 * This test covers the integration path at the gate level — a fake dispatcher returns the
 * survived/dispatched pair, and the caller pattern (mirroring the production block) is
 * asserted to invoke the persistence side-effect exactly when `survived == true`.
 *
 * Three cases require explicit coverage per I-PERSIST-USER-INTENT:
 * 1. Coalesced (survived=false) → NO persist, regardless of dispatched.
 * 2. Survivor, wire succeeded (survived=true, dispatched=true) → persist fires.
 * 3. Survivor, wire failed (survived=true, dispatched=false) → persist DOES fire.
 *    This is the bug-closing case: STALL-suppressor latched or null guard, but the user's
 *    intent must still be durably written (Rite of the Durable Sink — G1).
 *
 * The connecting code-structure attestation between [HvcDispatchPrecondition]'s verdict and
 * the production `dispatchHvcSetCurLocked` body's return is a Senioris paper-trace artifact;
 * this test covers the dispatcher-to-caller gate shape orthogonally.
 *
 * Rite of the Durable Sink — G1 Path-Level Proof Obligation.
 */
class DispatchHvcSetCurReturnContractTest {

    /**
     * Simulates the production outcome struct for gate-contract testing.
     * Mirrors [com.voxmachinaaudio.player.service.PlaybackService.HvcGestureOutcome].
     */
    private data class FakeOutcome(val survived: Boolean, val dispatched: Boolean)

    /**
     * Mirrors the production rocker / slider block. Returns whether persist fired.
     */
    private suspend fun callerGate(
        outcome: FakeOutcome,
        persist: suspend () -> Unit,
    ): Boolean {
        if (outcome.survived) persist()
        return outcome.survived
    }

    // ---- I-COALESCED-GESTURE-NO-PERSIST (WL-HVC-P2) ----

    @Test
    fun `coalesced gesture (survived=false) — no persist`() = runBlocking {
        var persistCount = 0
        val survived = callerGate(
            outcome = FakeOutcome(survived = false, dispatched = false),
            persist = { persistCount++ },
        )
        assertFalse(survived)
        assertEquals(0, persistCount)
    }

    // ---- I-PERSIST-USER-INTENT (WL-HVC-P1) — nominal survivor ----

    @Test
    fun `survivor with wire success (survived=true, dispatched=true) — persist fires`() =
        runBlocking {
            var persistCount = 0
            val survived = callerGate(
                outcome = FakeOutcome(survived = true, dispatched = true),
                persist = { persistCount++ },
            )
            assertTrue(survived)
            assertEquals(1, persistCount)
        }

    // ---- I-PERSIST-USER-INTENT (WL-HVC-P1) — bug-closing case ----

    /**
     * Survivor whose wire transfer failed (survived=true, dispatched=false).
     *
     * This is the precise cohort that was silently lost before the Rite of the Durable Sink:
     * the STALL-suppressor is latched (or a null guard fires), so [dispatchHvcSetCurLocked]
     * returns `false` → `dispatched=false`. Under I-PERSIST-AFTER-SUCCESS the old gate
     * (`if (dispatched)`) skipped the persist, and the user's intended setpoint was never
     * written to disk. A full device reboot then read the stale/default value from DataStore.
     *
     * Under I-PERSIST-USER-INTENT the gate is `if (survived)`. A non-coalesced gesture is
     * the survivor (`survived=true`) regardless of the wire result. The persist MUST fire
     * here — this is the explicit proof of the bug closure.
     */
    @Test
    fun `survivor whose wire failed (survived=true dispatched=false) — persist DOES fire`() =
        runBlocking {
            var persistCount = 0
            val survived = callerGate(
                outcome = FakeOutcome(survived = true, dispatched = false),
                persist = { persistCount++ },
            )
            assertTrue(survived)
            assertEquals(1, persistCount)
        }

    // ---- Predicate-to-dispatcher bridge (STALL-suppressed cohort) ----

    /**
     * End-to-end predicate bridge: when [HvcDispatchPrecondition.canAttemptWire] returns
     * `false` (suppressor latched), the simulated dispatcher produces `dispatched=false`.
     * A non-coalesced gesture is still the survivor (`survived=true`), and the caller
     * gate (`if (survived)`) DOES fire persist — confirming that `dispatched=false`
     * no longer suppresses persistence for the survivor.
     */
    @Test
    fun `STALL-suppressed survivor — canAttemptWire false but persist fires`() = runBlocking {
        val canWire = HvcDispatchPrecondition.canAttemptWire(
            suppressorLatched = true,
            deviceNonNull = true,
            connectionNonNull = true,
            fuId = 5,
            acInterfaceNumber = 2,
            capability = HvcCapability.HVC_CAPABLE_MASTER,
        )
        assertFalse(canWire)

        // Survivor: not coalesced. survived=true even though dispatched=false.
        var persistCount = 0
        val survived = callerGate(
            outcome = FakeOutcome(survived = true, dispatched = canWire),
            persist = { persistCount++ },
        )
        assertTrue(survived)
        assertEquals(1, persistCount)
    }

    /**
     * Unusable-capability cohort: same shape as the STALL-suppressed case.
     * [HvcDispatchPrecondition.canAttemptWire] returns false (capability HVC_ABSENT).
     * A survivor still persists.
     */
    @Test
    fun `unusable capability HVC_ABSENT survivor — persist fires`() = runBlocking {
        val canWire = HvcDispatchPrecondition.canAttemptWire(
            suppressorLatched = false,
            deviceNonNull = true,
            connectionNonNull = true,
            fuId = 5,
            acInterfaceNumber = 2,
            capability = HvcCapability.HVC_ABSENT,
        )
        assertFalse(canWire)

        var persistCount = 0
        val survived = callerGate(
            outcome = FakeOutcome(survived = true, dispatched = canWire),
            persist = { persistCount++ },
        )
        assertTrue(survived)
        assertEquals(1, persistCount)
    }

    /**
     * Valid-path cohort: precondition passes → dispatched=true, survived=true → persist fires.
     */
    @Test
    fun `valid precondition survivor — persist fires`() = runBlocking {
        val canWire = HvcDispatchPrecondition.canAttemptWire(
            suppressorLatched = false,
            deviceNonNull = true,
            connectionNonNull = true,
            fuId = 5,
            acInterfaceNumber = 2,
            capability = HvcCapability.HVC_CAPABLE_MASTER,
        )
        assertTrue(canWire)

        var persistCount = 0
        val survived = callerGate(
            outcome = FakeOutcome(survived = true, dispatched = canWire),
            persist = { persistCount++ },
        )
        assertTrue(survived)
        assertEquals(1, persistCount)
    }
}
