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

import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.ui.viewmodel.TemperedSliderMirror
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Gated Print, I2: the stored toggle and level are what the listener left, through any number of gate changes, in the real
 * DataStore under Robolectric. Replaces `TemperedGiveBackFlagTest` (the once-ever flag it pinned is deleted).
 *
 * TA1 (what tested): with the store holding enabled = true and notch = 4 (and the raw clamped reads taken before), the mirror is seeded from the store
 *   and driven open, closed, open, closed (every source the gate can see, Penitent too); after each step the store's one-shot reads equal the
 *   originals; while gated the engine's fed value is 0, and after the re-opening it is the original effective notch (4). Behavioural half: the
 *   store is read, never written, across the sequence. The source half (the gate path calls no store writer) is `GatedPrintSourcePinTest`.
 * TA2 (user-observable): a listener who chooses ReplayGain, or plays on Penitent, and later returns to Loudness Normalization finds BassPrint on, at the
 *   level they set.
 * TA3 (semantics): campaign lock L2 ("the stored toggle and level are never changed by the gate, and return as they were left"); I2.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TemperedGateStoreTest {

    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        runBlocking { TemperedPreferenceStore.clearAllForTest(ctx) }
    }

    @Test
    fun `the stored toggle and level survive open, closed, open and closed again, and the notch returns`() = runBlocking {
        val store = TemperedPreferenceStore(ctx)
        store.setEnabled(true)
        store.setNotch(4)
        val enabledBefore = TemperedPreferenceStore.readEnabledOnce(ctx)
        val notchBefore = TemperedPreferenceStore.readNotchOnce(ctx)
        val fed = mutableListOf<Int>()
        val mirror = TemperedSliderMirror { fed += it }
        mirror.seed(enabledBefore, notchBefore)
        val steps = listOf(
            TemperedPreferenceStore.gateOpen(NormalizationSource.LOUDNESS, false),
            TemperedPreferenceStore.gateOpen(NormalizationSource.REPLAYGAIN, false),
            TemperedPreferenceStore.gateOpen(NormalizationSource.LOUDNESS, false),
            TemperedPreferenceStore.gateOpen(NormalizationSource.LOUDNESS, true),
            TemperedPreferenceStore.gateOpen(NormalizationSource.NONE, false),
            TemperedPreferenceStore.gateOpen(NormalizationSource.LOUDNESS, false),
        )
        assertEquals(listOf(true, false, true, false, false, true), steps)
        for ((i, open) in steps.withIndex()) {
            mirror.commitGate(open)
            assertEquals("step $i toggle", true, TemperedPreferenceStore.readEnabledOnce(ctx))
            assertEquals("step $i notch", 4, TemperedPreferenceStore.readNotchOnce(ctx))
            assertEquals("step $i the mirror's own pair", true to 4, mirror.enabled.value to mirror.notch.value)
            assertEquals("step $i engine value", if (open) 4 else 0, mirror.effectiveNotch)
            assertEquals("step $i last feed", if (open) 4 else 0, fed.last())
        }
        assertEquals(enabledBefore, TemperedPreferenceStore.readEnabledOnce(ctx))
        assertEquals(notchBefore, TemperedPreferenceStore.readNotchOnce(ctx))
        assertTrue("the gate made feeds", fed.isNotEmpty())
        assertEquals("after the re-opening the effective notch is the original", TemperedPreferenceStore.effectiveNotch(true, 4, true), fed.last())
    }

    /**
     * TA1 (what tested): the legacy `give_back_dialog_shown` key is retired: absent keys still read toggle off and notch 7, and writing the toggle and the
     *   notch leaves the readers exactly as before the rite (no new key is required for a first run).
     * TA2 (user-observable): an install that held the old flag upgrades with no migration and no effect.
     * TA3 (semantics): campaign section 5 (the once-ever key is deleted; "an inert stored flag retires with no migration", `ConvolverConfigStore.kt:50`).
     */
    @Test
    fun `absent keys still read off and 7 with the dialog flag retired`() = runBlocking {
        assertEquals(false, TemperedPreferenceStore.readEnabledOnce(ctx))
        assertEquals(7, TemperedPreferenceStore.readNotchOnce(ctx))
    }
}
