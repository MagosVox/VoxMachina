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

import com.voxmachinaaudio.player.ui.components.LuminousVariant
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
 * Rite of the Luminous Immersion, G4b (V3, R12) -- the LUMINOUS renderer pick persists under its OWN key. A real DataStore
 * round trip under Robolectric, the harness shape of `PlaybackStateStoreLuminousSlotTest`.
 *
 * TA1: on a fresh store the flow is NULL (never chosen: `LuminousVariant.parse` reads it as the Emblem, R12); after
 *   `setLuminousVariant("FILAMENT_COG")` it reads that and parses to the Filament and Cog; the user's `ambientStyle`
 *   (default "VESPER_SMOKE") and the LUMINOUS photograph slot (null, unseeded) are untouched by it; writing either of those leaves
 *   the variant where it was; a second store over the same file reads all three; a stored junk value parses as the Emblem.
 * TA2: the form the listener chose survives a restart and is not disturbed by changing either background (nor the reverse).
 * TA3: L11 / R12 / V3 ("its own key, defaulting to the Emblem; a pick writes only that slot"). NOT covered: the key's
 *   literal text (private to the store), the view model's restore collector (structural pin in
 *   `PlaybackViewModelLuminousVariantTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStoreLuminousVariantTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    @Test
    fun `the variant persists under its own key, defaulting to the Emblem`() = runBlocking {
        val store = newStore()
        assertNull(store.luminousVariant.first())
        assertEquals(LuminousVariant.EMBLEM, LuminousVariant.parse(store.luminousVariant.first()))
        assertEquals("VESPER_SMOKE", store.ambientStyle.first())
        assertNull(store.luminousAmbientStyle.first())

        store.setLuminousVariant(LuminousVariant.FILAMENT_COG.name)
        assertEquals("FILAMENT_COG", store.luminousVariant.first())
        assertEquals(LuminousVariant.FILAMENT_COG, LuminousVariant.parse(store.luminousVariant.first()))
        assertEquals("a variant write leaves the user's style", "VESPER_SMOKE", store.ambientStyle.first())
        assertNull("and the photograph slot", store.luminousAmbientStyle.first())

        store.setAmbientStyle("PRISMATIC")
        store.setLuminousAmbientStyle("DUAL_PARALLAX")
        assertEquals("neither background write moves the variant", "FILAMENT_COG", store.luminousVariant.first())

        val reopened = newStore()
        assertEquals("FILAMENT_COG", reopened.luminousVariant.first())
        assertEquals("PRISMATIC", reopened.ambientStyle.first())
        assertEquals("DUAL_PARALLAX", reopened.luminousAmbientStyle.first())

        store.setLuminousVariant(LuminousVariant.EMBLEM.name)
        assertEquals("EMBLEM", reopened.luminousVariant.first())
        store.setLuminousVariant("not a variant")
        assertEquals("junk is stored as given and read as the Emblem", LuminousVariant.EMBLEM, LuminousVariant.parse(store.luminousVariant.first()))
    }
}
