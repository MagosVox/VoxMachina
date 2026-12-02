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

package com.voxmachinaaudio.player.persistence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [TransitionPreferenceStore] - Rite of the Woven Passage, G1a ("The slider store"). Real DataStore
 * under Robolectric, in the shape of [LoudnessAcquisitionPreferenceStoreTest]: per-test isolation via
 * clearAllForTest and per-test scope cancellation (the Context-scoped DataStore file survives between
 * methods).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransitionPreferenceStoreTest {

    private val jobs = mutableListOf<Job>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        runBlocking { TransitionPreferenceStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    @After
    fun tearDown() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        Dispatchers.resetMain()
    }

    /** DataStore delivers to the StateFlow asynchronously; wait (bounded) for the expected value. */
    private fun assertSettled(expected: Int, flow: kotlinx.coroutines.flow.StateFlow<Int>) {
        val end = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < end && flow.value != expected) Thread.sleep(10)
        assertEquals(expected, flow.value)
    }

    private fun newStore(): TransitionPreferenceStore {
        val job = SupervisorJob()
        jobs += job
        return TransitionPreferenceStore(RuntimeEnvironment.getApplication(), CoroutineScope(UnconfinedTestDispatcher() + job))
    }

    /**
     * TA1 (what tested): Writes L=5 and S=2, clears the DataStore (clearAllForTest), then constructs a
     *   fresh store; asserts transitionSeconds and
     *   skipSeconds settle back to 0 (the write really happened first, so 0 is the default, not an
     *   untouched store), the one-shot readers return 0 for both, and the ceilings are 12 and 3.
     *
     * TA2 (user-observable): A listener who never touched the sliders, including every existing install
     *   on upgrade, has both at Seamless: gapless playback exactly as before.
     *
     * TA3 (semantics): Preserves F-II-6 (L 0-12, S 0-3, default 0) and CII-0 "zero regression":
     *   nothing is built for the fade until a listener asks.
     */
    @Test
    fun `defaults are both zero and the ceilings are 12 and 3`() = runBlocking {
        val writer = newStore()
        writer.setTransitionSeconds(5)
        writer.setSkipSeconds(2)
        assertSettled(5, writer.transitionSeconds)
        assertSettled(2, writer.skipSeconds)
        TransitionPreferenceStore.clearAllForTest(RuntimeEnvironment.getApplication())
        val store = newStore()
        assertSettled(0, store.transitionSeconds)
        assertSettled(0, store.skipSeconds)
        val ctx = RuntimeEnvironment.getApplication()
        assertEquals(0, TransitionPreferenceStore.readTransitionSecondsOnce(ctx))
        assertEquals(0, TransitionPreferenceStore.readSkipSecondsOnce(ctx))
        assertEquals(12, TransitionPreferenceStore.MAX_TRANSITION_SECONDS)
        assertEquals(3, TransitionPreferenceStore.MAX_SKIP_SECONDS)
    }

    /**
     * TA1 (what tested): Writes L=7 through setTransitionSeconds and S=2 through setSkipSeconds; asserts
     *   each StateFlow and each one-shot reader returns the value written, and that writing one leaves the
     *   other untouched (independent keys).
     *
     * TA2 (user-observable): The crossfade lengths a listener picks are what they get after the app or
     *   service restarts, and setting one never moves the other.
     *
     * TA3 (semantics): Preserves F-II-6 (the two lengths are independent) and the
     *   LoudnessAcquisitionPreferenceStore idiom (instance StateFlows plus one-shot readers for the
     *   process-start seed).
     */
    @Test
    fun `values round-trip independently through the flows and the one-shot readers`() = runBlocking {
        val store = newStore()
        store.setTransitionSeconds(7)
        assertSettled(7, store.transitionSeconds)
        assertSettled(0, store.skipSeconds)
        store.setSkipSeconds(2)
        assertSettled(7, store.transitionSeconds)
        assertSettled(2, store.skipSeconds)
        val ctx = RuntimeEnvironment.getApplication()
        assertEquals(7, TransitionPreferenceStore.readTransitionSecondsOnce(ctx))
        assertEquals(2, TransitionPreferenceStore.readSkipSecondsOnce(ctx))
        store.setTransitionSeconds(0)
        assertSettled(0, store.transitionSeconds)
        assertSettled(2, store.skipSeconds)
    }

    /**
     * TA1 (what tested): Persists out-of-range raw values (L=99, S=99, then L=-5, S=-1) as a stale or
     *   hand-edited file would hold them; asserts the flows and the one-shot readers clamp to 12 and 3,
     *   then 0 and 0. Also the pure clamp functions at their edges (null, 0, 12, 13, 3, 4).
     *
     * TA2 (user-observable): A corrupt or future-version setting can never produce a crossfade longer than
     *   the mixer was built for (or a negative one); the listener gets the nearest valid length.
     *
     * TA3 (semantics): Preserves the store's contract "out-of-range values are clamped on read" and
     *   F-II-6's ranges; the hold buffer's sizing (a slider raise never outgrows it) depends on it.
     */
    @Test
    fun `out-of-range persisted values are clamped on read`() = runBlocking {
        val store = newStore()
        val ctx = RuntimeEnvironment.getApplication()
        store.setTransitionSeconds(99)
        store.setSkipSeconds(99)
        assertSettled(12, store.transitionSeconds)
        assertSettled(3, store.skipSeconds)
        assertEquals(12, TransitionPreferenceStore.readTransitionSecondsOnce(ctx))
        assertEquals(3, TransitionPreferenceStore.readSkipSecondsOnce(ctx))
        store.setTransitionSeconds(-5)
        store.setSkipSeconds(-1)
        assertSettled(0, store.transitionSeconds)
        assertSettled(0, store.skipSeconds)
        assertEquals(0, TransitionPreferenceStore.readTransitionSecondsOnce(ctx))
        assertEquals(0, TransitionPreferenceStore.readSkipSecondsOnce(ctx))
        assertEquals(0, TransitionPreferenceStore.clampTransitionSeconds(null))
        assertEquals(12, TransitionPreferenceStore.clampTransitionSeconds(12))
        assertEquals(12, TransitionPreferenceStore.clampTransitionSeconds(13))
        assertEquals(3, TransitionPreferenceStore.clampSkipSeconds(3))
        assertEquals(3, TransitionPreferenceStore.clampSkipSeconds(4))
        assertEquals(0, TransitionPreferenceStore.clampSkipSeconds(null))
    }
}
