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

import com.voxmachinaaudio.player.ui.components.AmbientStyle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Luminous Immersion, G3 -- the LUMINOUS background slot persists under its OWN key (L13, F5; P10).
 * Real DataStore round trip under Robolectric, the harness shape of `PlaybackStateStoreModulatedDsdTest`.
 *
 * The key's literal (`luminous_ambient_style`) is private to the store; independence from `ambient_style` is what
 * is observable, and is what is asserted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStoreLuminousSlotTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    /**
     * TA1 (what tested): on a fresh store the slot flow is NULL (unseeded: the view model seeds it once) while the
     *   user's `ambientStyle` flow reads its own default "VESPER_SMOKE"; after `setLuminousAmbientStyle("DUAL_PARALLAX")`
     *   the slot reads it and `ambientStyle` still reads "VESPER_SMOKE"; after `setAmbientStyle("PRISMATIC")` the user's
     *   style reads PRISMATIC and the slot still reads DUAL_PARALLAX; a second store over the same file reads both.
     * TA2 (user-observable): the immersive background the listener chose survives an app restart and is not
     *   disturbed by changing their normal ambient (nor the reverse).
     * TA3 (semantics): L13 / F5 / P10 ("persists under its own key"). NOT covered: that the view model's collector
     *   seeds it (structural pin in `PlaybackViewModelLuminousSlotTest`), the key's literal text.
     */
    @Test
    fun `the slot persists under its own key, independent of the user's style`() = runBlocking {
        val store = newStore()
        assertNull(store.luminousAmbientStyle.first())
        assertEquals("VESPER_SMOKE", store.ambientStyle.first())

        store.setLuminousAmbientStyle("DUAL_PARALLAX")
        assertEquals("DUAL_PARALLAX", store.luminousAmbientStyle.first())
        assertEquals("the user's style is untouched by a slot write", "VESPER_SMOKE", store.ambientStyle.first())

        store.setAmbientStyle("PRISMATIC")
        assertEquals("PRISMATIC", store.ambientStyle.first())
        assertEquals("the slot is untouched by a user-style write", "DUAL_PARALLAX", store.luminousAmbientStyle.first())

        val reopened = newStore()
        assertEquals("DUAL_PARALLAX", reopened.luminousAmbientStyle.first())
        assertEquals("PRISMATIC", reopened.ambientStyle.first())
    }

    /**
     * TA1 (what tested): R66, the seed value Chromatic Drift is a slot value like any other: `setLuminousAmbientStyle("CHROMATIC_DRIFT")` reads back
     *   as CHROMATIC_DRIFT, a second store over the same file reads it, and the user's `ambientStyle` still reads its default.
     * TA2 (user-observable): a listener who is seeded (or picks) Chromatic Drift for the immersive view finds it after a restart.
     * TA3 (semantics): R66 / L13. NOT covered: the view model's gate (`PlaybackViewModelLuminousSlotTest`).
     */
    @Test
    fun `a Chromatic Drift selection persists under the slots own key`() = runBlocking {
        val store = newStore()
        store.setLuminousAmbientStyle("CHROMATIC_DRIFT")
        assertEquals("CHROMATIC_DRIFT", store.luminousAmbientStyle.first())
        assertEquals("VESPER_SMOKE", store.ambientStyle.first())
        assertEquals("CHROMATIC_DRIFT", newStore().luminousAmbientStyle.first())
    }

    /**
     * TA1 (what tested): on a fresh store `ambientStyle` reads "VESPER_SMOKE" and that name parses with
     *   `AmbientStyle.valueOf`; after `setAmbientStyle("BLUR")` it reads "BLUR", and a second store over the same file
     *   reads "BLUR" too (a stored choice is kept, not replaced by the default).
     * TA2 (user-observable): a listener who never chose a style gets Vesper Smoke; one who chose Blur keeps Blur
     *   after a restart.
     * TA3 (semantics): the absent-key fallback of the ambient style flow. NOT covered: the view model's use of the value.
     */
    @Test
    fun `a fresh store reads Vesper Smoke and a stored Blur is kept`() = runBlocking {
        val store = newStore()
        val fresh = store.ambientStyle.first()
        assertEquals("VESPER_SMOKE", fresh)
        assertEquals(AmbientStyle.VESPER_SMOKE, AmbientStyle.valueOf(fresh))

        store.setAmbientStyle("BLUR")
        assertEquals("BLUR", store.ambientStyle.first())
        assertEquals("BLUR", newStore().ambientStyle.first())
    }
}
