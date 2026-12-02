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

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function / coroutine tests for [CodexGates] and [codexGatesFlow].
 *
 * Coverage:
 * - [CodexGates] data class structural equality (all-false, all-true, mixed).
 * - [codexGatesFlow] combines four Boolean flows into the correct [CodexGates] snapshot.
 * - [distinctUntilChanged] collapses identical successive snapshots (regression guard
 *   for inserts that leave all four fields unchanged).
 * - Boundary: each field flipping independently produces a distinct emission.
 *
 * All tests are pure-function or coroutine-test — no Room, no Android runtime.
 *
 * Rite of the Reaching Hand, Gate G5; extended by Rite of the Memento Mori, Gate 2
 * (fourth signal — [CodexGates.firstLossGraduated]).
 */
class CodexGatesTest {

    // ── CodexGates data-class equality ───────────────────────────────────────────────────

    @Test
    fun `codexGates_equality_allFalse`() {
        val a = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = false)
        val b = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = false)
        assertEquals("Two all-false CodexGates must be structurally equal.", a, b)
    }

    @Test
    fun `codexGates_equality_allTrue`() {
        val a = CodexGates(sanctumUnlocked = true, firstAuguryFired = true, reliquariumUnlocked = true, firstLossGraduated = true)
        val b = CodexGates(sanctumUnlocked = true, firstAuguryFired = true, reliquariumUnlocked = true, firstLossGraduated = true)
        assertEquals("Two all-true CodexGates must be structurally equal.", a, b)
    }

    @Test
    fun `codexGates_inequality_when_sanctumUnlocked_differs`() {
        val a = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = false)
        val b = CodexGates(sanctumUnlocked = true, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = false)
        assertTrue("CodexGates with differing sanctumUnlocked must not be equal.", a != b)
    }

    @Test
    fun `codexGates_inequality_when_firstAuguryFired_differs`() {
        val a = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = false)
        val b = CodexGates(sanctumUnlocked = false, firstAuguryFired = true, reliquariumUnlocked = false, firstLossGraduated = false)
        assertTrue("CodexGates with differing firstAuguryFired must not be equal.", a != b)
    }

    @Test
    fun `codexGates_inequality_when_reliquariumUnlocked_differs`() {
        val a = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = false)
        val b = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = true, firstLossGraduated = false)
        assertTrue("CodexGates with differing reliquariumUnlocked must not be equal.", a != b)
    }

    @Test
    fun `codexGates_inequality_when_firstLossGraduated_differs`() {
        val a = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = false)
        val b = CodexGates(sanctumUnlocked = false, firstAuguryFired = false, reliquariumUnlocked = false, firstLossGraduated = true)
        assertTrue("CodexGates with differing firstLossGraduated must not be equal.", a != b)
    }

    // ── codexGatesFlow combines four Boolean flows ────────────────────────────────────────

    @Test
    fun `codexGatesFlow_combines_allFalse_into_correct_snapshot`() = runTest {
        val flow = codexGatesFlow(
            sanctumUnlockedFlow = flowOf(false),
            firstAuguryFiredFlow = flowOf(false),
            reliquariumUnlockedFlow = flowOf(false),
            firstLossGraduatedFlow = flowOf(false),
        )
        val results = flow.toList()
        assertEquals("codexGatesFlow must emit exactly one snapshot for single-element inputs.", 1, results.size)
        val snapshot = results[0]
        assertFalse("sanctumUnlocked must be false.", snapshot.sanctumUnlocked)
        assertFalse("firstAuguryFired must be false.", snapshot.firstAuguryFired)
        assertFalse("reliquariumUnlocked must be false.", snapshot.reliquariumUnlocked)
        assertFalse("firstLossGraduated must be false.", snapshot.firstLossGraduated)
    }

    @Test
    fun `codexGatesFlow_combines_allTrue_into_correct_snapshot`() = runTest {
        val flow = codexGatesFlow(
            sanctumUnlockedFlow = flowOf(true),
            firstAuguryFiredFlow = flowOf(true),
            reliquariumUnlockedFlow = flowOf(true),
            firstLossGraduatedFlow = flowOf(true),
        )
        val results = flow.toList()
        assertEquals("codexGatesFlow must emit exactly one snapshot for single-element inputs.", 1, results.size)
        val snapshot = results[0]
        assertTrue("sanctumUnlocked must be true.", snapshot.sanctumUnlocked)
        assertTrue("firstAuguryFired must be true.", snapshot.firstAuguryFired)
        assertTrue("reliquariumUnlocked must be true.", snapshot.reliquariumUnlocked)
        assertTrue("firstLossGraduated must be true.", snapshot.firstLossGraduated)
    }

    @Test
    fun `codexGatesFlow_combines_mixed_state_correctly`() = runTest {
        // sanctum=true, augury=false, reliquarium=true, loss=false
        val flow = codexGatesFlow(
            sanctumUnlockedFlow = flowOf(true),
            firstAuguryFiredFlow = flowOf(false),
            reliquariumUnlockedFlow = flowOf(true),
            firstLossGraduatedFlow = flowOf(false),
        )
        val results = flow.toList()
        assertEquals(1, results.size)
        val snapshot = results[0]
        assertTrue("sanctumUnlocked must be true.", snapshot.sanctumUnlocked)
        assertFalse("firstAuguryFired must be false.", snapshot.firstAuguryFired)
        assertTrue("reliquariumUnlocked must be true.", snapshot.reliquariumUnlocked)
        assertFalse("firstLossGraduated must be false.", snapshot.firstLossGraduated)
    }

    // ── distinctUntilChanged collapses identical successive snapshots ─────────────────────

    @Test
    fun `codexGatesFlow_distinctUntilChanged_collapses_identical_successive_snapshots`() = runTest {
        // Two identical emissions on each input: the combiner sees (F,F,F,F) twice, then (T,F,F,F).
        // distinctUntilChanged must collapse the duplicate and emit only two total snapshots.
        val flow = codexGatesFlow(
            sanctumUnlockedFlow = flowOf(false, false, true),
            firstAuguryFiredFlow = flowOf(false),
            reliquariumUnlockedFlow = flowOf(false),
            firstLossGraduatedFlow = flowOf(false),
        )
        val results = flow.toList()
        // Must have exactly 2 distinct snapshots: (F,F,F,F) and (T,F,F,F).
        assertEquals(
            "distinctUntilChanged must collapse repeated (F,F,F,F) snapshots into one emission; " +
                "then emit (T,F,F,F) when sanctumUnlocked flips.",
            2,
            results.size,
        )
        assertFalse("First snapshot: sanctumUnlocked=false.", results[0].sanctumUnlocked)
        assertTrue("Second snapshot: sanctumUnlocked=true.", results[1].sanctumUnlocked)
    }

    @Test
    fun `codexGatesFlow_emits_new_snapshot_when_reliquariumUnlocked_flips`() = runTest {
        val flow = codexGatesFlow(
            sanctumUnlockedFlow = flowOf(true),
            firstAuguryFiredFlow = flowOf(true),
            reliquariumUnlockedFlow = flowOf(false, true),
            firstLossGraduatedFlow = flowOf(false),
        )
        val results = flow.toList()
        // Expect (T,T,F,F) then (T,T,T,F) — the flip on reliquariumUnlocked must produce a new emission.
        assertEquals(
            "codexGatesFlow must emit a new snapshot when reliquariumUnlocked flips false→true.",
            2,
            results.size,
        )
        assertFalse("First snapshot: reliquariumUnlocked=false.", results[0].reliquariumUnlocked)
        assertTrue("Second snapshot: reliquariumUnlocked=true.", results[1].reliquariumUnlocked)
        // Other fields stable across both snapshots.
        assertTrue("sanctumUnlocked stable at true across both snapshots.", results[0].sanctumUnlocked && results[1].sanctumUnlocked)
        assertTrue("firstAuguryFired stable at true across both snapshots.", results[0].firstAuguryFired && results[1].firstAuguryFired)
    }

    @Test
    fun `codexGatesFlow_emits_new_snapshot_when_firstLossGraduated_flips`() = runTest {
        // Rite of the Memento Mori, Gate 2 — the fourth signal must compose exactly like
        // the other three: a flip on firstLossGraduated alone produces a new distinct
        // snapshot, and the other three fields remain stable across it.
        val flow = codexGatesFlow(
            sanctumUnlockedFlow = flowOf(true),
            firstAuguryFiredFlow = flowOf(true),
            reliquariumUnlockedFlow = flowOf(true),
            firstLossGraduatedFlow = flowOf(false, true),
        )
        val results = flow.toList()
        // Expect (T,T,T,F) then (T,T,T,T) — the flip on firstLossGraduated must produce a new emission.
        assertEquals(
            "codexGatesFlow must emit a new snapshot when firstLossGraduated flips false→true.",
            2,
            results.size,
        )
        assertFalse("First snapshot: firstLossGraduated=false.", results[0].firstLossGraduated)
        assertTrue("Second snapshot: firstLossGraduated=true.", results[1].firstLossGraduated)
        // Other three fields stable at true across both snapshots.
        assertTrue("sanctumUnlocked stable at true across both snapshots.", results[0].sanctumUnlocked && results[1].sanctumUnlocked)
        assertTrue("firstAuguryFired stable at true across both snapshots.", results[0].firstAuguryFired && results[1].firstAuguryFired)
        assertTrue("reliquariumUnlocked stable at true across both snapshots.", results[0].reliquariumUnlocked && results[1].reliquariumUnlocked)
    }
}
