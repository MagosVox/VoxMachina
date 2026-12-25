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

import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.rekickBackfillForTempo
import com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * The background pass restart a crossfade slider asks for, through the real view model and preference stores. With
 * library measurement not consented to (the default here), every restart request ends in one "declined" log line and
 * touches no WorkManager, so those lines count the requests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsViewModelTempoRekickTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        // Consent off: the preference stores are process-wide and an earlier class may have left it on.
        runBlocking {
            TransitionPreferenceStore.clearAllForTest(context)
            LoudnessAcquisitionPreferenceStore.clearAllForTest(context)
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            TransitionPreferenceStore.clearAllForTest(context)
            LoudnessAcquisitionPreferenceStore.clearAllForTest(context)
        }
        scope.cancel()
        Dispatchers.resetMain()
    }

    /** A view model holding what `bindService` gives the two length setters: the context and the store. */
    private fun boundViewModel() = SettingsViewModel().also { vm ->
        fun set(name: String, value: Any) =
            SettingsViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
        set("preferenceContext", context)
        set("transitionPreferenceStore", TransitionPreferenceStore(context, scope))
    }

    private fun requests() = ShadowLog.getLogs().count { it.msg == "Backfill re-kick declined: disabled" }

    /** Commits one change and returns how many restarts it asked for. */
    private fun SettingsViewModel.requestsFrom(change: SettingsViewModel.() -> Unit): Int {
        val before = requests()
        change()
        runBlocking { withTimeout(10_000) { viewModelScope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
        return requests() - before
    }

    /**
     * TA1: under Wide, commits lengths one at a time and counts restart requests after each: the first length above 0
     *   asks once; further changes while one is above 0, and changes down to 0, ask nothing.
     * TA2: turning crossfade on starts the library's tempo measurement without waiting for another occasion, and
     *   moving a slider afterwards does not restart it again.
     * TA3: local contract: one request per committed change from both-zero.
     */
    @Test
    fun `raising a length from both-zero under Wide asks for one restart`() {
        runBlocking { PlaybackStateStore(context).saveFidelityPolicy(FidelityPolicy.WIDE) }
        val vm = boundViewModel()
        assertEquals("0 again", 0, vm.requestsFrom { setTransitionSeconds(0) })
        assertEquals("transition 0 to 5", 1, vm.requestsFrom { setTransitionSeconds(5) })
        assertEquals("transition 5 to 7", 0, vm.requestsFrom { setTransitionSeconds(7) })
        assertEquals("skip while transition is up", 0, vm.requestsFrom { setSkipSeconds(2) })
        assertEquals("transition to 0", 0, vm.requestsFrom { setTransitionSeconds(0) })
        assertEquals("skip to 0", 0, vm.requestsFrom { setSkipSeconds(0) })
        assertEquals("skip 0 to 1", 1, vm.requestsFrom { setSkipSeconds(1) })
    }

    /**
     * TA1: the same first commit under every policy, Heretical asking once and the others, Wide apart, never.
     * TA2: under Wide or Heretical, raising a length starts the tempo work; elsewhere it starts none.
     * TA3: local contract: the restart reads the one condition that governs tempo measurement.
     */
    @Test
    fun `raising a length outside Wide and Heretical asks for nothing`() {
        for (policy in FidelityPolicy.entries - FidelityPolicy.WIDE) {
            runBlocking {
                PlaybackStateStore(context).saveFidelityPolicy(policy)
                TransitionPreferenceStore.clearAllForTest(context)
            }
            val asked = if (policy == FidelityPolicy.HERETICAL) 1 else 0
            assertEquals("$policy", asked, boundViewModel().requestsFrom { setTransitionSeconds(5) })
        }
        runBlocking { PlaybackStateStore(context).saveFidelityPolicy(FidelityPolicy.WIDE) }
    }

    /**
     * TA1: calls the restart helper, the one the policy switch uses, under Wide with both lengths 0, under Wide with a
     *   length above 0, and under another policy with that length.
     * TA2: switching to Wide starts tempo measurement only when a crossfade is set.
     * TA3: local contract: the helper asks only while tempo is wanted.
     */
    @Test
    fun `the restart helper asks only while tempo is wanted`() = runBlocking {
        val state = PlaybackStateStore(context)
        suspend fun asked(): Int {
            val before = requests()
            rekickBackfillForTempo(context)
            return requests() - before
        }
        state.saveFidelityPolicy(FidelityPolicy.WIDE)
        assertEquals(0, asked())
        TransitionPreferenceStore(context, scope).setTransitionSeconds(5)
        assertEquals(1, asked())
        state.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT)
        assertEquals(0, asked())
        state.saveFidelityPolicy(FidelityPolicy.WIDE)
    }
}
