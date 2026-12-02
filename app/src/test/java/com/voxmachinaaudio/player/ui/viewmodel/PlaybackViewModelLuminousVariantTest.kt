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

import com.voxmachinaaudio.player.data.lyrics.MainSource
import com.voxmachinaaudio.player.ui.components.AmbientStyle
import com.voxmachinaaudio.player.ui.components.LuminousVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G4b (V3, R12) -- the LUMINOUS renderer pick on the view model.
 *
 * What runs and what is pinned. The setter's behaviour runs on a bare view model (no store bound, so nothing persists
 * and nothing is launched against a store). The restore lives in the `bindService` store collector, which needs a
 * bound service and cannot be driven in a plain JVM test: it is pinned STRUCTURALLY (source text), and the store's key is
 * proved behaviourally in `PlaybackStateStoreLuminousVariantTest`. Shape of `PlaybackViewModelLuminousSlotTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelLuminousVariantTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun String.lf() = replace("\r\n", "\n")

    /**
     * TA1 (V3, R12): on a fresh view model the variant is the Emblem; `setLuminousVariant` moves it to each entry and
     *   back; and across all of it the LUMINOUS photograph slot (BLUR, its pre-seed value) and the user's `ambientStyle`
     *   are exactly as they were.
     * TA2: choosing the form in the immersive picker changes the renderer and nothing else.
     * TA3: L11 / R12 / V3. NOT covered: persistence (the store test), the restore (structural, below).
     */
    @Test
    fun theSetterMovesTheVariantAndNothingElse() {
        val vm = PlaybackViewModel()
        val userStyle = vm.ambientStyle.value
        val slot = vm.luminousAmbientStyle.value
        assertEquals(LuminousVariant.EMBLEM, vm.luminousVariant.value)
        assertEquals(AmbientStyle.BLUR, slot)
        for (v in listOf(LuminousVariant.FILAMENT_COG, LuminousVariant.EMBLEM, LuminousVariant.FILAMENT_COG)) {
            vm.setLuminousVariant(v)
            assertEquals(v, vm.luminousVariant.value)
            assertEquals("a variant pick never moves the user's style", userStyle, vm.ambientStyle.value)
            assertEquals("nor the photograph slot", slot, vm.luminousAmbientStyle.value)
        }
        vm.setLuminousAmbientStyle(AmbientStyle.PRISMATIC)
        assertEquals("a photograph pick never moves the variant", LuminousVariant.FILAMENT_COG, vm.luminousVariant.value)
    }

    /**
     * TA1 (V3, structural): in `PlaybackViewModel.kt` (1) the body of `setLuminousVariant` writes `_luminousVariant` and the
     *   store's `setLuminousVariant(variant.name)` and names neither `setAmbientStyle`, `_ambientStyle`,
     *   `_luminousAmbientStyle` nor `setLuminousAmbientStyle`; (2) neither style setter names the variant; (3) the restore
     *   reads the stored slot through `LuminousVariant.parse` (so none stored, or junk, is the Emblem), assigns the flow,
     *   and never writes the store (no seeding: the default is the Emblem and needs no persisting); (4) the default of
     *   the flow is `LuminousVariant.DEFAULT`; (5) the variant has ONE writer (the setter) and ONE restore.
     */
    @Test
    fun theVariantSlotIsPinnedInSource() {
        val vm = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").lf()
        val setter = vm.substringAfter("fun setLuminousVariant(variant:").substringBefore("\n    }")
        assertTrue(setter.contains("_luminousVariant.value = variant"))
        assertTrue(setter.contains("stateStore?.setLuminousVariant(variant.name)"))
        for (banned in listOf("setAmbientStyle", "_ambientStyle", "_luminousAmbientStyle", "setLuminousAmbientStyle")) {
            assertFalse("a variant pick never touches $banned", setter.contains(banned))
        }
        val userSetter = vm.substringAfter("    fun setAmbientStyle(style:").substringBefore("\n    }")
        val slotSetter = vm.substringAfter("fun setLuminousAmbientStyle(style:").substringBefore("\n    }")
        assertFalse(userSetter.contains("ariant"))
        assertFalse(slotSetter.contains("ariant"))

        val restoreFrom = vm.indexOf("_luminousVariant.value = com.voxmachinaaudio.player.ui.components.LuminousVariant.parse(store.luminousVariant.first())")
        val restore = vm.substring(vm.lastIndexOf("viewModelScope.launch {", restoreFrom), vm.indexOf("viewModelScope.launch {", restoreFrom))
        assertTrue(restore.contains("_luminousVariant.value = com.voxmachinaaudio.player.ui.components.LuminousVariant.parse(store.luminousVariant.first())"))
        assertFalse("the restore never writes the store", restore.contains("setLuminousVariant") || restore.contains("store.set"))
        assertTrue(vm.contains("MutableStateFlow(com.voxmachinaaudio.player.ui.components.LuminousVariant.DEFAULT)"))
        assertEquals("one writer of the flow's value besides the restore", 2, Regex("""_luminousVariant\.value = """).findAll(vm).count())
        assertEquals("one store write", 1, Regex("""stateStore\?\.setLuminousVariant\(""").findAll(vm).count())
    }
}
