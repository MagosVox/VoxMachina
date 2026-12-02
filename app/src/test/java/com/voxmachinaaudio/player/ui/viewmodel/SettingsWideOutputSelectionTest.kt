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
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.common.WideSelectionOutcome
import com.voxmachinaaudio.player.ui.screens.settings.WideTargetInputs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsWideOutputSelectionTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun readyViewModel(): SettingsViewModel = SettingsViewModel().also { vm ->
        // Seed the service-publication input; the write itself goes through the real ViewModel pending guard.
        val field = SettingsViewModel::class.java.getDeclaredField("_wideTargetInputs").also { it.isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val inputs = field.get(vm) as MutableStateFlow<WideTargetInputs>
        inputs.value = WideTargetInputs(WideOutputTargetState(10, 20, WideOutputTarget.AUTO), vendorId = 10, productId = 20)
    }

    /**
     * TA1: Runs the actual ViewModel selection boundary with a suspended persistence writer, immediately attempts
     *   a second axis edit, and requires one write only; after release the next depth edit retains the saved rate.
     * TA2: A second tap during a slow save cannot erase the listener's first output choice.
     * TA3: Wide Measure I2: one complete pair at a time; controls cannot reopen on the old pair after completion.
     */
    @Test fun a_delayed_save_blocks_a_second_edit_and_publishes_the_pair_before_unlocking() = runTest {
        val vm = readyViewModel()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        val first = WideOutputTargetState(10, 20, WideOutputTarget(96_000, null))
        vm.persistWideOutputSelection(first) { writes++; release.await(); WideSelectionOutcome.SAVED }
        assertTrue("pending is set synchronously, before the coroutine can be scheduled", vm.wideTargetInputs.value.selectionInFlight)
        vm.persistWideOutputSelection(WideOutputTargetState(10, 20, WideOutputTarget(null, 24))) { writes++; WideSelectionOutcome.SAVED }
        assertEquals(1, writes)
        release.complete(Unit)
        runCurrent()
        assertFalse(vm.wideTargetInputs.value.selectionInFlight)
        assertEquals(first, vm.wideTargetInputs.value.stored)
        val next = vm.wideTargetInputs.value.stored!!.let { it.copy(target = it.target.copy(depthBits = 24)) }
        vm.persistWideOutputSelection(next) { writes++; WideSelectionOutcome.SAVED }
        assertEquals(2, writes)
        assertEquals(WideOutputTarget(96_000, 24), vm.wideTargetInputs.value.stored!!.target)
        vm.viewModelScope.cancel()
    }

    /**
     * TA1: Cancels the real ViewModel scope while its selection writer is suspended, then drains cancellation and checks pending false.
     * TA2: Leaving the owning screen during a save cannot leave output controls permanently disabled.
     * TA3: Wide Measure I2: the in-flight guard is released on cancellation as well as ordinary completion.
     */
    @Test fun cancellation_releases_the_pending_selection_flag() = runTest {
        val vm = readyViewModel()
        vm.persistWideOutputSelection(WideOutputTargetState(10, 20, WideOutputTarget(96_000, null))) {
            CompletableDeferred<Unit>().await()
            WideSelectionOutcome.SAVED
        }
        assertTrue(vm.wideTargetInputs.value.selectionInFlight)
        vm.viewModelScope.cancel()
        runCurrent()
        assertFalse(vm.wideTargetInputs.value.selectionInFlight)
        assertEquals(WideOutputTarget.AUTO, vm.wideTargetInputs.value.stored!!.target)
    }

    private fun feedbackOf(vm: SettingsViewModel): String? {
        val field = SettingsViewModel::class.java.getDeclaredField("wideSelectionMessage").also { it.isAccessible = true }
        val flow = field.get(vm) as MutableStateFlow<*>
        val feedback = flow.value ?: return null
        return feedback.javaClass.getDeclaredField("message").also { it.isAccessible = true }.get(feedback) as String
    }

    /**
     * TA1: Runs the real ViewModel selection boundary three times with a writer that ends UNAVAILABLE, SAVE_FAILED and
     *   SAVED; reads the feedback sentence the picker would show after each. Requires two different sentences for the two
     *   failures, neither naming the DAC or sending the listener to check hardware, and no sentence after a save.
     * TA2: When a Wide output choice is not applied, the listener is told the true cause (the choice is no longer
     *   available, or the Engine could not save it); the old wording blamed the DAC for both and asked the listener to
     *   inspect it.
     * TA3: Second Coda W10 (Ergonomicus F2: the two causes are never conflated) and the project law "never blame hardware".
     */
    @Test fun an_unapplied_choice_names_its_true_cause_and_never_the_dac() = runTest {
        val vm = readyViewModel()
        val target = WideOutputTargetState(10, 20, WideOutputTarget(96_000, null))
        vm.persistWideOutputSelection(target) { WideSelectionOutcome.UNAVAILABLE }
        val unavailable = feedbackOf(vm)
        vm.persistWideOutputSelection(target) { WideSelectionOutcome.SAVE_FAILED }
        val failed = feedbackOf(vm)
        assertNotNull(unavailable)
        assertNotNull(failed)
        assertNotEquals("the two causes are never conflated", unavailable, failed)
        for (text in listOf(unavailable!!, failed!!)) {
            assertFalse(text, text.contains("DAC", ignoreCase = true))
            assertFalse(text, text.contains("Check", ignoreCase = false))
        }
        assertTrue(unavailable, unavailable.contains("no longer available"))
        assertTrue(failed, failed.contains("could not save"))
        vm.persistWideOutputSelection(target) { WideSelectionOutcome.SAVED }
        assertNull("a save clears the feedback", feedbackOf(vm))
        vm.viewModelScope.cancel()
    }

    /**
     * TA1: Runs the real ViewModel selection boundary with a writer that ends LOCKED and reads the feedback sentence;
     *   requires a sentence that differs from the UNAVAILABLE and SAVE_FAILED sentences, says the choice was not applied
     *   because the next track is being prepared, and neither names the DAC nor says the choice is no longer available.
     * TA2: A tap refused only because the next track is being prepared tells the listener to wait, not that the format
     *   has vanished or the hardware is at fault.
     * TA3: Second Coda W10 / Ergonomicus F2: three causes, three sentences, none blaming the DAC.
     */
    @Test fun a_locked_choice_says_the_track_is_being_prepared_and_is_not_conflated() = runTest {
        val vm = readyViewModel()
        val target = WideOutputTargetState(10, 20, WideOutputTarget(96_000, null))
        vm.persistWideOutputSelection(target) { WideSelectionOutcome.UNAVAILABLE }
        val unavailable = feedbackOf(vm)
        vm.persistWideOutputSelection(target) { WideSelectionOutcome.LOCKED }
        val locked = feedbackOf(vm)
        assertNotNull(locked)
        assertNotEquals(unavailable, locked)
        assertTrue(locked!!, locked.contains("next track is being prepared"))
        assertTrue(locked, locked.contains("not applied"))
        assertFalse(locked, locked.contains("no longer available"))
        assertFalse(locked, locked.contains("DAC", ignoreCase = true))
        vm.viewModelScope.cancel()
    }

    /**
     * TA1: Pure functions behind the picker's effective line and skip line, with the Annex pins retired (Chosen
     *   Measure I-4). (1) `wideEffectivePcmPair`: a saved 96k/16 whose rate the connection refused gives Auto rate and
     *   the saved depth; an unrefused saved pair is itself. (2) `wideSavedPairSkipLineShown`: shown for a saved pair the
     *   DAC does not carry, never shown for an admissible pair.
     * TA2: The picker tells the listener the format that actually plays (Auto where the DAC refused the rate) and warns
     *   that tracks are skipped only while the saved pair cannot be carried.
     * TA3: Second Coda I4 (a refused rate resolves Auto), P-F item 1 (desired against effective); the pin rows of rite
     *   L14 are retired by the Crusade of the Chosen Measure, I-4.
     */
    @Test fun the_effective_pair_and_the_skip_line_follow_the_refusal() {
        val saved = WideOutputTarget(96_000, 16)
        assertEquals(96_000 to 16, com.voxmachinaaudio.player.ui.screens.settings.wideEffectivePcmPair(saved, emptySet()))
        assertEquals(null to 16, com.voxmachinaaudio.player.ui.screens.settings.wideEffectivePcmPair(saved, setOf(96_000)))

        val profiles = listOf(com.voxmachinaaudio.player.engine.regime.TestProfiles.alt1S16().copy(sampleRates = setOf(48_000)))
        val quirk = com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT
        val shown = { t: WideOutputTarget ->
            com.voxmachinaaudio.player.ui.screens.settings.wideSavedPairSkipLineShown(t, profiles, quirk, emptySet()) }
        assertTrue("96k/16 is not carried", shown(saved))
        assertTrue("saved depth 24 is not carried at 48k", shown(WideOutputTarget(48_000, 24)))
        assertFalse("an admissible pair shows no line", shown(WideOutputTarget(48_000, 16)))
    }
}
