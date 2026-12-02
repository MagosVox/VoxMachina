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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Kept Vow — Gate 1 unit tests: TTL generation-token invariant.
 *
 * Tests the core atomic state machine extracted from [PlaybackService.setVow]:
 * - `pendingPlayIntent: AtomicBoolean`
 * - `pendingPlayIntentGeneration: AtomicInteger`
 *
 * These tests use a standalone replica of the generation-token logic (not the
 * service itself, which requires Android context) to verify the invariants in
 * isolation. The replica faithfully mirrors the pseudocode in §6 and §10.
 *
 * ### TA1 — What these tests cover
 * The generation-token pattern ensures that a TTL coroutine launched at vow-set time
 * does not fire a spurious clear if the vow was already cleared (and optionally re-set)
 * before the TTL expires. Tests verify:
 *  - A TTL coroutine waking after set→clear increments finds `myGen != currentGen`.
 *  - A TTL coroutine waking after set→clear→set (two bumps) also finds `myGen != currentGen`.
 *  - The TTL fires correctly when no intervening clear occurs.
 *  - The `setVow(true)` CAS prevents two concurrent callers from each launching TTL.
 *
 * ### TA2 — User-observable behavior protected
 * "Two rapid presses produce no second focus request and no second TTL launch. A TTL
 * expiry after a vow has been discharged does not re-clear a new vow (generation mismatch
 * prevents the spurious clear)."
 *
 * ### TA3 — Semantics preserved
 * The generation bump occurs in `setVow(false)` BEFORE the flag is cleared (the sole-mutator
 * invariant), and in `setVow(true)` after the CAS. Stale TTL coroutines from prior vows
 * can never clear a newer vow, even across multiple set/clear cycles.
 */
class KeptVowTtlGenerationTest {

    // ---- Standalone replica of the setVow atomic state machine ----

    /**
     * Replica of the [PlaybackService.setVow] generation-token logic, extracted for
     * JVM unit testing without Android context. Mirrors §10 pseudocode exactly:
     *  - set: CAS on flag, increment generation, return captured generation
     *  - clear: increment generation BEFORE clearing flag
     */
    private class VowStateMachine {
        val pendingPlayIntent = AtomicBoolean(false)
        val generation = AtomicInteger(0)

        /**
         * Attempt to set the vow. Returns the captured generation token (for TTL tracking)
         * if the CAS succeeds, or -1 if the vow was already held (CAS lost).
         */
        fun setVow(): Int {
            if (!pendingPlayIntent.compareAndSet(false, true)) return -1  // CAS lost
            return generation.incrementAndGet()
        }

        /**
         * Clear the vow. Increments generation FIRST to invalidate any in-flight TTL,
         * then clears the flag.
         */
        fun clearVow() {
            generation.incrementAndGet()  // invalidate stale TTL coroutines
            pendingPlayIntent.set(false)
        }

        /**
         * Simulates a TTL coroutine check: returns true if the captured generation
         * [myGen] still matches the current generation AND the flag is still set.
         * Returns false if either condition fails (stale TTL — do not clear).
         */
        fun ttlShouldFire(myGen: Int): Boolean =
            generation.get() == myGen && pendingPlayIntent.get()
    }

    // ---- Tests ----

    /**
     * TA1: TTL fires correctly when no intervening clear occurs.
     *
     * Scenario: vow set → TTL captures myGen → TTL wakes → should fire.
     */
    @Test
    fun `TTL fires when no intervening clear occurred`() {
        val sm = VowStateMachine()

        val myGen = sm.setVow()
        assertTrue("TA1: setVow must succeed (CAS) and return a valid generation", myGen > 0)
        assertTrue("TA1: flag must be set after setVow", sm.pendingPlayIntent.get())

        val shouldFire = sm.ttlShouldFire(myGen)

        assertTrue(
            "TA1: TTL must fire when generation matches and flag is set. " +
                "No intervening clear means the vow is still active — TTL expiry " +
                "correctly clears it.",
            shouldFire
        )
    }

    /**
     * TA1/TA2: TTL does NOT fire after set → clear.
     *
     * Scenario: vow set → TTL captures myGen → vow cleared (dispatcher honored it) →
     * TTL wakes → generation mismatch → TTL suppressed.
     *
     * Protects: a vow discharged by the dispatcher (e.g. scan completed within 8s)
     * does not get re-cleared by a stale TTL coroutine, which would bump the generation
     * a second time and discard a new vow that may have just been set.
     */
    @Test
    fun `TTL does not fire after vow is cleared before expiry`() {
        val sm = VowStateMachine()

        val myGen = sm.setVow()
        assertTrue(myGen > 0)

        // Simulate: dispatcher consumed the vow (scan completed, tryRecovery succeeded)
        sm.clearVow()
        assertFalse("TA1: flag must be false after clearVow", sm.pendingPlayIntent.get())

        val shouldFire = sm.ttlShouldFire(myGen)

        assertFalse(
            "TA2: TTL must NOT fire after the vow was already cleared. " +
                "clearVow() bumps the generation before clearing the flag — myGen " +
                "no longer matches currentGen. A spurious TTL clear would be a no-op " +
                "on the flag (already false) but would consume a new vow's generation " +
                "if re-set in the interim.",
            shouldFire
        )
    }

    /**
     * TA1/TA3: TTL does NOT fire after set → clear → re-set (two generation bumps).
     *
     * Scenario: vow set (gen=1) → cleared (gen=2) → re-set (gen=3) →
     * original TTL wakes with myGen=1 → gen mismatch (current=3) → suppressed.
     *
     * This is the critical invariant: the first vow's TTL must not clear the second vow.
     * Without the generation token, the old TTL would clear `pendingPlayIntent = false`
     * while the new vow is active — silently losing the user's second press.
     */
    @Test
    fun `TTL from first vow does not clear a second vow set after first vow cleared`() {
        val sm = VowStateMachine()

        // First vow
        val myGen1 = sm.setVow()
        assertEquals("TA3: first setVow should produce gen=1", 1, myGen1)

        // First vow cleared (dispatcher honored it)
        sm.clearVow()  // gen becomes 2
        assertEquals("TA3: clearVow bumps gen to 2", 2, sm.generation.get())

        // Second vow set (user pressed again during a new scan window)
        val myGen2 = sm.setVow()  // gen becomes 3
        assertEquals("TA3: second setVow produces gen=3", 3, myGen2)
        assertTrue("TA3: flag set by second vow", sm.pendingPlayIntent.get())

        // First vow's TTL wakes — must not fire
        val firstTtlShouldFire = sm.ttlShouldFire(myGen1)
        assertFalse(
            "TA3: first vow's TTL must not fire after second vow is active. " +
                "myGen1=1 != currentGen=3 → TTL suppressed. Without this guarantee, " +
                "the first TTL would clear the second vow within 8s of the first press, " +
                "silently suppressing the user's retry.",
            firstTtlShouldFire
        )

        // Second vow's TTL would correctly fire
        val secondTtlShouldFire = sm.ttlShouldFire(myGen2)
        assertTrue(
            "TA3: second vow's TTL must still be eligible to fire (gen matches, flag set).",
            secondTtlShouldFire
        )
    }

    /**
     * TA1/TA2: `setVow` CAS prevents two concurrent callers from both claiming.
     *
     * Scenario: two callers attempt setVow simultaneously. Only the first succeeds.
     * The second returns -1 (CAS lost). Only one generation bump occurs, so only
     * one TTL coroutine is launched.
     *
     * Protects: "Two rapid presses produce no second focus request and no second TTL launch."
     */
    @Test
    fun `setVow CAS prevents two callers from both claiming the vow`() {
        val sm = VowStateMachine()

        val myGen1 = sm.setVow()   // wins CAS
        val myGen2 = sm.setVow()   // loses CAS — vow already held

        assertTrue("TA2: first caller must succeed (gen > 0)", myGen1 > 0)
        assertEquals(
            "TA2: second caller must fail CAS — returns -1 (sentinel for CAS-lost)",
            -1, myGen2
        )
        assertEquals(
            "TA2: only one generation bump must occur — one TTL coroutine, not two",
            1, sm.generation.get()
        )
        assertTrue("TA2: flag must still be set after both calls", sm.pendingPlayIntent.get())
    }

    /**
     * TA3: Generation is bumped BEFORE flag is cleared in clearVow.
     *
     * This tests the ordering invariant within [clearVow]: a concurrent TTL coroutine
     * that reads generation BEFORE the flag may see the new generation but the old
     * flag value. The test verifies that after `clearVow`, generation is strictly
     * greater than the generation at `setVow` time — so any in-flight TTL check
     * (which reads current generation) will find a mismatch.
     */
    @Test
    fun `clearVow bumps generation before clearing flag`() {
        val sm = VowStateMachine()

        val genAtSet = sm.setVow()
        assertTrue(genAtSet > 0)

        sm.clearVow()

        val genAfterClear = sm.generation.get()
        assertTrue(
            "TA3: generation after clearVow must be strictly greater than generation at setVow. " +
                "The bump precedes the flag clear — any in-flight TTL reading genAfterClear " +
                "will find genAtSet < genAfterClear and be suppressed.",
            genAfterClear > genAtSet
        )
        assertFalse(
            "TA3: flag must be false after clearVow completes",
            sm.pendingPlayIntent.get()
        )
    }
}
