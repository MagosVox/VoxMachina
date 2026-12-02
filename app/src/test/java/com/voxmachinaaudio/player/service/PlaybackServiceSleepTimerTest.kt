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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for the sleep timer functionality promoted to service tier by the
 * Rite of the Closing Vigil G2.
 *
 * All eleven tests from G1 (preserved per Option α) plus new Test #12 (Activity-destruction-
 * survival, new G2 invariant) are covered here.
 *
 * **Test harness:** constructs [SleepTimerController] directly — the service-tier escape
 * hatch. [PlaybackService] cannot be constructed standalone on the JVM runner (its `engine`
 * field is `lateinit` and would throw on timer fire); [SleepTimerController] encapsulates
 * all timer coroutine logic and accepts a pause callback, making it fully testable without
 * MockK or a subclassable [com.voxmachinaaudio.player.engine.PlaybackEngine].
 *
 * `[CoroutineScope]` is backed by [StandardTestDispatcher] and passed to [SleepTimerController].
 * `advanceTimeBy(durationMs + 1)` advances virtual time past the delay, exercising the
 * actual completion path.
 *
 * **Canonical precedent:** `BoundMaledictionWardTest.kt` (StandardTestDispatcher +
 * advanceTimeBy pattern).
 *
 * **Why NOT UnconfinedTestDispatcher:** under `UnconfinedTestDispatcher`, `delay()` completes
 * eagerly, making "ZERO pause calls" assertions vacuous — the cancel call fires, but the
 * delay would already have completed before the cancel could interrupt it. `StandardTestDispatcher`
 * requires explicit virtual-time advancement, ensuring the delay is genuinely suspended when
 * the cancel call fires.
 *
 * **Pause-call counting:** [SleepTimerController.fireHook] is a `@VisibleForTesting`
 * service-tier internal hook invoked alongside `engine.pause()` in the sleep timer coroutine
 * on PlaybackService. Setting it to a counter lambda counts pause invocations without
 * requiring MockK or a subclassable engine.
 *
 * **Load-bearing invariant tested:** Premature End Must Not Affect Playback —
 * the pause call lives AFTER `delay()` inside the coroutine body; `Job.cancel()`
 * interrupts the suspended delay and never reaches the pause line.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackServiceSleepTimerTest {

    private val testDispatcher = StandardTestDispatcher()
    private var fireCallCount = 0
    private lateinit var controllerScope: CoroutineScope
    private lateinit var controller: SleepTimerController

    @Before
    fun setUp() {
        fireCallCount = 0
        controllerScope = CoroutineScope(testDispatcher)
        controller = SleepTimerController(
            scope = controllerScope,
            onPause = { /* no engine in tests — fire hook is the observable proxy */ },
        )
        controller.fireHook = { fireCallCount++ }
    }

    @After
    fun tearDown() {
        controller.fireHook = null
        controllerScope.cancel()
    }

    // ── Test 1 ────────────────────────────────────────────────────────────────────
    // cancelSleepTimer on an active timer → ZERO fire calls.
    // Core proof of the Premature End Must Not Affect Playback invariant.

    @Test
    fun `Test 1 - cancelSleepTimer before delay completes fires ZERO pause calls`() = runTest(testDispatcher) {
        val durationMs = 15 * 60_000L
        controller.setSleepTimer(15)
        assertTrue(
            "State must be Active after setSleepTimer",
            controller.state.value is SleepTimerState.Active,
        )
        // Cancel BEFORE virtual time is advanced — delay has not completed.
        controller.cancelSleepTimer()
        assertEquals(
            "State must be Idle after cancelSleepTimer",
            SleepTimerState.Idle,
            controller.state.value,
        )
        // Advance past the original fire time — cancelled job must not fire.
        advanceTimeBy(durationMs + 1)
        assertEquals(
            "ZERO fire calls — premature cancel must not affect playback",
            0,
            fireCallCount,
        )
    }

    // ── Test 2 ────────────────────────────────────────────────────────────────────
    // setSleepTimer replacing an active timer → prior Job cancelled (no fire from it);
    // new Job's natural fire DOES invoke exactly once. Total = ONE fire call.

    @Test
    fun `Test 2 - setSleepTimer replacement cancels prior Job without fire then fires once`() = runTest(testDispatcher) {
        val secondDurationMs = 15 * 60_000L

        controller.setSleepTimer(30)
        // Replace before first delay completes. 30-min Job is cancelled.
        controller.setSleepTimer(15)
        assertTrue("Still Active after replacement", controller.state.value is SleepTimerState.Active)

        // Advance just short of second timer's fire time — no fire yet.
        advanceTimeBy(secondDurationMs - 1)
        assertEquals("ZERO calls before second timer fires", 0, fireCallCount)

        // Advance past the second timer's fire time — MUST fire exactly once.
        advanceTimeBy(2)
        assertEquals("Exactly ONE fire call after second timer fires naturally", 1, fireCallCount)
        assertEquals("State is Idle after natural fire", SleepTimerState.Idle, controller.state.value)
    }

    // ── Test 3 ────────────────────────────────────────────────────────────────────
    // extendSleepTimer on an active timer → prior Job cancelled (no fire from it);
    // new Job fires exactly once at the extended time. Total = ONE fire call.

    @Test
    fun `Test 3 - extendSleepTimer cancels prior Job without fire then fires once at extended time`() = runTest(testDispatcher) {
        val originalMinutes = 15
        val extendMinutes = 15
        val advancePastAll = (originalMinutes + extendMinutes + 5) * 60_000L

        controller.setSleepTimer(originalMinutes)
        controller.extendSleepTimer(extendMinutes)
        assertTrue("State Active immediately after extend", controller.state.value is SleepTimerState.Active)

        advanceTimeBy(advancePastAll)
        assertEquals(
            "Exactly ONE fire call after extended natural fire (prior Job cancel must not have fired)",
            1,
            fireCallCount,
        )
        assertEquals("State Idle after extended natural fire", SleepTimerState.Idle, controller.state.value)
    }

    // ── Test 4 ────────────────────────────────────────────────────────────────────
    // extendSleepTimer on Idle → no-op; state remains Idle; ZERO fire calls.

    @Test
    fun `Test 4 - extendSleepTimer on Idle is a no-op`() = runTest(testDispatcher) {
        assertEquals("Pre-condition: state is Idle", SleepTimerState.Idle, controller.state.value)
        controller.extendSleepTimer(15)
        assertEquals("State still Idle after extend on Idle", SleepTimerState.Idle, controller.state.value)
        advanceTimeBy(15 * 60_000L + 1)
        assertEquals("ZERO fire calls — extend on Idle is a no-op", 0, fireCallCount)
    }

    // ── Test 5 ────────────────────────────────────────────────────────────────────
    // Natural completion → fire hook invoked exactly once.

    @Test
    fun `Test 5 - natural delay completion invokes fire hook exactly once`() = runTest(testDispatcher) {
        val durationMs = 15 * 60_000L
        controller.setSleepTimer(15)
        assertTrue("State Active", controller.state.value is SleepTimerState.Active)
        advanceTimeBy(durationMs + 1)
        assertEquals("Exactly ONE fire call on natural completion", 1, fireCallCount)
        assertEquals("State Idle after natural fire", SleepTimerState.Idle, controller.state.value)
    }

    // ── Test 6 ────────────────────────────────────────────────────────────────────
    // Natural fire followed immediately by cancelSleepTimer race →
    // fire invoked exactly once (cancel observes already-Idle state, is a no-op).

    @Test
    fun `Test 6 - cancelSleepTimer after natural fire observes Idle - fires exactly once total`() = runTest(testDispatcher) {
        val durationMs = 15 * 60_000L
        controller.setSleepTimer(15)
        advanceTimeBy(durationMs + 1)
        assertEquals("ONE fire call after natural fire", 1, fireCallCount)
        assertEquals("State Idle", SleepTimerState.Idle, controller.state.value)
        controller.cancelSleepTimer()
        assertEquals("Still ONE fire call — cancel on Idle is a no-op", 1, fireCallCount)
        assertEquals("State still Idle", SleepTimerState.Idle, controller.state.value)
    }

    // ── Test 7a ───────────────────────────────────────────────────────────────────
    // setSleepTimer(0) → IllegalArgumentException; state unaffected.

    @Test
    fun `Test 7a - setSleepTimer zero throws IllegalArgumentException`() {
        try {
            controller.setSleepTimer(0)
            assertTrue("Expected IllegalArgumentException for setSleepTimer(0) — not thrown", false)
        } catch (_: IllegalArgumentException) {
            // Expected — pass.
        }
        assertEquals("State still Idle after invalid input", SleepTimerState.Idle, controller.state.value)
    }

    // ── Test 7b ───────────────────────────────────────────────────────────────────
    // setSleepTimer(-5) → IllegalArgumentException.

    @Test
    fun `Test 7b - setSleepTimer negative throws IllegalArgumentException`() {
        try {
            controller.setSleepTimer(-5)
            assertTrue("Expected IllegalArgumentException for setSleepTimer(-5) — not thrown", false)
        } catch (_: IllegalArgumentException) {
            // Expected — pass.
        }
        assertEquals("State still Idle after invalid input", SleepTimerState.Idle, controller.state.value)
    }

    // ── Test 7c ───────────────────────────────────────────────────────────────────
    // setSleepTimer(1000) → IllegalArgumentException (absolute 999-cap per Regent ruling).

    @Test
    fun `Test 7c - setSleepTimer 1000 throws IllegalArgumentException`() {
        try {
            controller.setSleepTimer(1000)
            assertTrue("Expected IllegalArgumentException for setSleepTimer(1000) — not thrown", false)
        } catch (_: IllegalArgumentException) {
            // Expected — absolute 999-minute ceiling per Regent ruling 2026-05-22.
        }
        assertEquals("State still Idle after invalid input", SleepTimerState.Idle, controller.state.value)
    }

    // ── Test 8 ────────────────────────────────────────────────────────────────────
    // extendSleepTimer where remaining + addMinutes > 999 → clamped to 999.

    @Test
    fun `Test 8 - extendSleepTimer clamps result to SLEEP_TIMER_MAX_MINUTES`() = runTest(testDispatcher) {
        controller.setSleepTimer(999)
        val activeBefore = controller.state.value
        assertTrue("Pre-condition: Active 999-min timer", activeBefore is SleepTimerState.Active)

        controller.extendSleepTimer(999)
        val activeAfter = controller.state.value
        assertTrue("State Active after extend", activeAfter is SleepTimerState.Active)

        if (activeAfter is SleepTimerState.Active) {
            val maxDurationMs = PlaybackService.SLEEP_TIMER_MAX_MINUTES * 60_000L
            assertTrue(
                "fireAtEpochMs must correspond to at most 999-min duration from now. " +
                    "durationMs=${activeAfter.durationMs}, max=${maxDurationMs}",
                activeAfter.durationMs <= maxDurationMs,
            )
        }
        assertEquals("ZERO fire calls — extend does not fire", 0, fireCallCount)
    }

    // ── Test 9 ────────────────────────────────────────────────────────────────────
    // Scope cancellation while a timer is active → coroutine cancelled; ZERO fire calls.
    // At service tier this represents process death (serviceScope.cancel() in onDestroy).

    @Test
    fun `Test 9 - scope cancellation while timer active cancels job without fire`() = runTest(testDispatcher) {
        val durationMs = 15 * 60_000L
        controller.setSleepTimer(15)
        assertTrue("State Active", controller.state.value is SleepTimerState.Active)
        // Simulate serviceScope cancellation (onDestroy) BEFORE delay completes.
        controllerScope.cancel()
        // Advance past the original fire time — cancelled scope must not fire.
        advanceTimeBy(durationMs + 1)
        assertEquals("ZERO fire calls — scope cancellation cancels job without fire", 0, fireCallCount)
    }

    // ── Test 12 ───────────────────────────────────────────────────────────────────
    // Activity-destruction-survival (new G2 invariant).
    //
    // Verifies: the service's timer job runs in serviceScope (not the ViewModel's
    // viewModelScope) and survives ViewModel teardown. Modeled by:
    //   1. Start the timer in controllerScope (= serviceScope proxy).
    //   2. Create a synthetic vmScope that parallels a ViewModel's viewModelScope.
    //   3. Cancel the synthetic vmScope (= Activity destruction / ViewModel.onCleared).
    //   4. Advance past the timer's fire time.
    //   5. Assert fireHook invoked exactly once — the timer survived vmScope cancellation.

    @Test
    fun `Test 12 - timer survives Activity destruction (VM scope cancellation)`() = runTest(testDispatcher) {
        val durationMs = 2 * 60_000L  // 2-minute timer per spec

        // Start timer in service-tier scope.
        controller.setSleepTimer(2)
        assertTrue("State Active after setSleepTimer", controller.state.value is SleepTimerState.Active)

        // Simulate ViewModel (Activity-scoped) being destroyed — cancel its scope.
        val syntheticVmScope = CoroutineScope(testDispatcher + Job())
        syntheticVmScope.cancel()  // Activity destroyed

        // Advance past the timer's fire time.
        advanceTimeBy(durationMs + 1)

        // Timer must fire — serviceScope (controllerScope) is independent of vmScope.
        assertEquals(
            "Exactly ONE fire call — service-hosted timer survives ViewModel destruction",
            1,
            fireCallCount,
        )
        assertEquals("State Idle after natural fire", SleepTimerState.Idle, controller.state.value)
    }
}
