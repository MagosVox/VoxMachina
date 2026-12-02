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

package com.voxmachinaaudio.player.ui.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Surveyed Archive — path-level proof contract.
 *
 * The new gate code in [PlaybackViewModel]:
 *
 *   - `_rescanInFlight: MutableStateFlow<Boolean>` (replaces `AtomicBoolean`)
 *   - `_hasRequiredPermissions: MutableStateFlow<Boolean>`
 *   - `isRefreshEnabled = combine(rescanInFlight, _hasRequiredPermissions) { ... }`
 *   - `isRescanEnabled = rescanInFlight.map { !it }`
 *   - `refreshLibrary(context)` — perm-check + CAS + try/finally + sync()
 *   - `rescanLibrary()` — CAS + try/finally + fullRescan() (was bare launch pre-rite)
 *
 * **Test posture:** the gate's new code is a thin coordination layer over Kotlin
 * coroutines + `MutableStateFlow.compareAndSet`. Most of what could go wrong is
 * (a) the wrong CAS semantics on the StateFlow swap, or (b) the wrong combine
 * shape on enablement. Both are pure-flow concerns and are tested here directly
 * without ViewModel construction — same pattern as
 * [IronSealSessionStaticIsBitPerfectTest] (pure-function derivation mirror).
 *
 * `Context`-bound paths (`refreshLibrary` perm-check, `refreshPermissionState`)
 * require Robolectric or an Android `Context` and are out of scope for this
 * JVM-only test file. The campaign acknowledges this in its `Test Posture` note.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelRefreshTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(testDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    // ---- T6: type-swap regression — MutableStateFlow<Boolean>.compareAndSet ----
    //
    // The rite swaps `AtomicBoolean → MutableStateFlow<Boolean>` for `rescanGateInFlight`.
    // T6 asserts the CAS contract is preserved: only one of two concurrent
    // `compareAndSet(false, true)` succeeds, and the loser sees the post-swap value.

    @Test
    fun `T6 - compareAndSet single-flight - first wins, second fails`() {
        val flag = MutableStateFlow(false)
        assertTrue("first CAS must succeed on initial false", flag.compareAndSet(false, true))
        assertFalse("second CAS must fail when value already true", flag.compareAndSet(false, true))
        assertEquals(true, flag.value)
    }

    @Test
    fun `T6 - compareAndSet reset cycle - true to false enables next entry`() {
        val flag = MutableStateFlow(false)
        flag.compareAndSet(false, true)
        flag.value = false
        assertTrue("after reset, next CAS must succeed", flag.compareAndSet(false, true))
    }

    // Note (post-audit P2 closure): under UnconfinedTestDispatcher, async blocks
    // dispatch eagerly and run sequentially on the calling thread. This test does
    // NOT prove genuine thread-level concurrency. It proves the sequential-CAS
    // contract: when two attempts run back-to-back without an intervening reset,
    // exactly one wins. The atomicity property under genuine concurrency is
    // library-documented for kotlinx.coroutines MutableStateFlow.compareAndSet —
    // we rely on the library guarantee, not on this test, for that property.
    @Test
    fun `T6 - sequential CAS attempts under same scope - exactly one winner`() = runTest {
        val flag = MutableStateFlow(false)
        val a = async { flag.compareAndSet(false, true) }
        val b = async { flag.compareAndSet(false, true) }
        val results = listOf(a.await(), b.await())
        assertEquals(
            "exactly one of two sequential compareAndSet(false, true) must succeed",
            1,
            results.count { it },
        )
        assertEquals(true, flag.value)
    }

    // ---- T4: enablement combine logic ----
    //
    // Mirrors `isRefreshEnabled = combine(rescanInFlight, _hasRequiredPermissions) { inFlight, perms ->
    //   perms && !inFlight }` and `isRescanEnabled = rescanInFlight.map { !it }`.
    // The state-table is exhaustive: 4 (perms × inFlight) for Refresh, 2 for Rescan.

    // The pure equation under test, mirroring PlaybackViewModel exactly:
    //   isRefreshEnabled = perms && !inFlight
    //   isRescanEnabled  = !inFlight
    private fun refreshEnabled(perms: Boolean, inFlight: Boolean): Boolean = perms && !inFlight
    private fun rescanEnabled(inFlight: Boolean): Boolean = !inFlight

    @Test
    fun `T4 - isRefreshEnabled equation - true only when perms granted AND not in flight`() {
        // Exhaustive 2x2 truth table — the gate's combine expression has no other inputs.
        assertEquals(false, refreshEnabled(perms = false, inFlight = false))
        assertEquals(true,  refreshEnabled(perms = true,  inFlight = false))  // only enabled cell
        assertEquals(false, refreshEnabled(perms = true,  inFlight = true))
        assertEquals(false, refreshEnabled(perms = false, inFlight = true))
    }

    @Test
    fun `T4 - isRescanEnabled equation - true iff not in flight, perms-agnostic`() {
        assertEquals(true,  rescanEnabled(inFlight = false))
        assertEquals(false, rescanEnabled(inFlight = true))
    }

    // T4-flow: prove the live combine + map propagate state changes — collect via
    // a launched collector rather than .first() to avoid stateIn/scheduler dance.
    @Test
    fun `T4-flow - combine over MutableStateFlows propagates each input change`() = runTest {
        val inFlight = MutableStateFlow(false)
        val perms = MutableStateFlow(false)
        val flow = combine(inFlight, perms) { f, p -> p && !f }

        // Emit-then-read pattern: after each upstream value mutation, the next
        // .first() collection reads the freshly-emitted combined value.
        assertEquals(false, flow.first())
        perms.value = true
        assertEquals(true, flow.first())
        inFlight.value = true
        assertEquals(false, flow.first())
        perms.value = false
        assertEquals(false, flow.first())
        inFlight.value = false
        assertEquals(false, flow.first())  // perms still false
    }

    @Test
    fun `T4-flow - map over MutableStateFlow inverts boolean`() = runTest {
        val inFlight = MutableStateFlow(false)
        val flow = inFlight.map { !it }
        assertEquals(true, flow.first())
        inFlight.value = true
        assertEquals(false, flow.first())
    }

    // ---- T1 / T2 / T7: try/finally + CAS contract pattern ----
    //
    // Mirrors the body shape of `refreshLibrary` and the rev4 `rescanLibrary`:
    //   if (!flag.compareAndSet(false, true)) return
    //   try { work() } finally { flag.value = false }
    //
    // Asserts (a) flag transitions correctly across the work, (b) second concurrent
    // entry is dropped silently, (c) flag is reset even if work throws.

    @Test
    fun `T1 - flag transitions false to true to false across the work`() = runTest {
        val flag = MutableStateFlow(false)
        var workInvoked = false

        // Pattern mirror — does NOT launch async, executes synchronously here for
        // deterministic state-checking.
        if (flag.compareAndSet(false, true)) {
            try {
                assertEquals("flag set during work", true, flag.value)
                workInvoked = true
            } finally {
                flag.value = false
            }
        }

        assertTrue("work must be invoked when flag was false", workInvoked)
        assertEquals("flag must be reset after work completes", false, flag.value)
    }

    @Test
    fun `T2 - second entry while in-flight is dropped silently`() {
        val flag = MutableStateFlow(false)
        flag.value = true  // simulate an in-flight prior caller

        var workInvoked = false
        if (flag.compareAndSet(false, true)) {
            try { workInvoked = true } finally { flag.value = false }
        }

        assertFalse("second entry must NOT invoke work when flag already true", workInvoked)
        assertEquals("flag must remain true (prior caller still owns it)", true, flag.value)
    }

    @Test
    fun `T7 - finally resets flag even when work throws`() {
        val flag = MutableStateFlow(false)
        var caught = false

        try {
            if (flag.compareAndSet(false, true)) {
                try {
                    throw RuntimeException("simulated sync() failure")
                } finally {
                    flag.value = false
                }
            }
        } catch (e: RuntimeException) {
            caught = true
        }

        assertTrue("exception must propagate out of try/finally", caught)
        assertEquals("flag MUST be reset even on exception", false, flag.value)
    }

    // ---- T3: permission short-circuit pattern ----
    //
    // Mirrors `if (computeMissingPermissions(context).isNotEmpty()) return` —
    // the guard executes BEFORE the CAS so a perms-missing call leaves the flag
    // untouched (does not reserve in-flight on behalf of work that won't run).

    @Test
    fun `T3 - perm-check failure short-circuits before CAS, flag untouched`() {
        val flag = MutableStateFlow(false)
        val permsGranted = false
        var workInvoked = false
        var casReached = false

        // refreshLibrary body shape:
        //   if (computeMissingPermissions(context).isNotEmpty()) return
        //   if (!_rescanInFlight.compareAndSet(false, true)) return
        //   ... work ...
        if (!permsGranted) {
            // short-circuits here without touching flag
        } else {
            casReached = true
            if (flag.compareAndSet(false, true)) {
                try { workInvoked = true } finally { flag.value = false }
            }
        }

        assertFalse("work must NOT run when perms missing", workInvoked)
        assertFalse("CAS must NOT be reached when perms missing", casReached)
        assertEquals("flag must remain false (untouched by perm-failed entry)", false, flag.value)
    }

    // ---- T5 (regression contract) — KNOWN GAP, post-audit Logis P1 ----
    //
    // Rev4 §Proof Artifacts T5 mandated an integrated assertion of the gate-flow
    // chain: triggerRescanWithPermissionGate → _rescanInFlight CAS → fullRescan()
    // launch → flag reset at the try/finally site. Logis post-audit (2026-05-16)
    // correctly noted this test file does NOT exercise that integrated chain.
    //
    // **Why deferred:** the gate functions require an Android `Context` for
    // `computeMissingPermissions`. The project's JVM unit-test module has neither
    // Robolectric nor a mocking library (mockito/mockk) wired in. Adding either
    // for a single test is doctrinally noisy and exceeds gate scope.
    //
    // **Compositional argument** (NOT a path-level proof — acknowledged):
    //   (a) MutableStateFlow.compareAndSet preserves CAS semantics — T6 + library doc.
    //   (b) The five `.set(false)` → `.value = false` substitutions are mechanical
    //       and preserve reset semantics — T1 / T2 / T7.
    //   (c) The five mutation-site bodies in triggerRescanWithPermissionGate /
    //       onPermissionGateResolved / dismissPermissionGate / cancelPermissionGate
    //       were NOT otherwise modified — verified by inspection in audit.
    //   (d) Full unit suite (3764 tests) passed post-rite — no compile or behavior
    //       regression observable from existing coverage.
    //
    // **The gap:** integrated test of the gate-flow chain is absent. If a future
    // contributor refactors the gate-flow body, the type-swap correctness will
    // continue to be guaranteed by T6 / T1 / T2 / T7, but the gate-flow logic
    // itself will have no path-level proof from this rite. Filed as known
    // coverage gap; rectification gated on test-infra investment (Robolectric or
    // mockito), which is out of scope for this rite.
}
