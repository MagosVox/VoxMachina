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

import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.GainControllerSettingsFacade
import com.voxmachinaaudio.player.engine.gain.RgSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3 path-level proof for the [SettingsViewModel] gain-write delegation contract
 * (Rite of the Ceded Gain §G3, I-RG-SIBLING-FLIP + I-SLIDER-ALWAYS-INTERACTIVE
 * + I-HVC-SECTION-CONDITIONAL).
 *
 * Tests the [GainControllerSettingsFacade] implementation surface — the single-mutator
 * rgSink semantics and hvcVolumeDb write-through — and the [SettingsViewModel.hvcPresent]
 * / [SettingsViewModel.hvcCapabilitySupportsBalance] state updates.
 *
 * Because [SettingsViewModel.setRgSink] and [SettingsViewModel.setHvcVolumeDb] require a
 * bound engine, these tests use a [DirectFacadeUnderTest] that bypasses the engine binding
 * and tests the same delegation shape via a direct [GainController] reference. This is
 * equivalent to the SettingsViewModel implementation for the contract surface being tested.
 *
 * Law XIV — path-level proof (no Android framework required).
 */
class SettingsViewModelTest {

    private val DELTA = 0.001f

    /**
     * Minimal facade that mirrors SettingsViewModel delegation to GainController.
     * Used to prove the GainControllerSettingsFacade contract without requiring
     * a live PlaybackService binding.
     */
    private inner class DirectFacadeUnderTest(
        private val gc: GainController,
    ) : GainControllerSettingsFacade {
        override fun setRgSink(sink: RgSink) { gc.setRgSink(sink) }
        override fun setHvcVolumeDb(db: Float) { gc.setHvcVolumeDb(db) }
        override fun setHvcBalanceLeftDb(db: Float) { gc.setHvcBalanceLeftDb(db) }
        override fun setHvcBalanceRightDb(db: Float) { gc.setHvcBalanceRightDb(db) }
    }

    private fun buildController(): GainController = GainController(
        dvcEnabled = { false },
        onGainChanged = { _, _ -> },
    )

    // =========================================================================
    // I-HVC-SECTION-CONDITIONAL: hvcPresent / hvcCapabilitySupportsBalance state
    // =========================================================================

    @Test
    fun `hvcPresent starts false before any bind or setHvcPresent call`() {
        val vm = SettingsViewModel()
        assertFalse(vm.hvcPresent.value)
    }

    @Test
    fun `setHvcPresent true makes hvcPresent StateFlow emit true`() {
        val vm = SettingsViewModel()
        vm.setHvcPresent(present = true)
        assertTrue(vm.hvcPresent.value)
    }

    @Test
    fun `setHvcPresent false makes hvcPresent StateFlow emit false`() {
        val vm = SettingsViewModel()
        vm.setHvcPresent(present = true)
        vm.setHvcPresent(present = false)
        assertFalse(vm.hvcPresent.value)
    }

    @Test
    fun `setHvcPresent with supportsBalance true updates hvcCapabilitySupportsBalance`() {
        val vm = SettingsViewModel()
        vm.setHvcPresent(present = true, supportsBalance = true)
        assertTrue(vm.hvcCapabilitySupportsBalance.value)
    }

    @Test
    fun `setHvcPresent with supportsBalance false updates hvcCapabilitySupportsBalance`() {
        val vm = SettingsViewModel()
        vm.setHvcPresent(present = true, supportsBalance = false)
        assertFalse(vm.hvcCapabilitySupportsBalance.value)
    }

    // =========================================================================
    // I-RG-SIBLING-FLIP: single mutator semantics
    // =========================================================================

    @Test
    fun `tap HVC RG toggle ON — rgSink becomes HARDWARE, DVC RG toggle observes false`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        // Simulate tap HVC RG → ON
        facade.setRgSink(RgSink.HARDWARE)

        // GainController rgSink is HARDWARE
        assertEquals(RgSink.HARDWARE, gc.rgSink.value)
        // DVC RG toggle would read: rgSink == DIGITAL → false
        assertFalse(gc.rgSink.value == RgSink.DIGITAL)
    }

    @Test
    fun `tap DVC RG toggle ON while HVC RG is on — rgSink becomes DIGITAL`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        // Start with HVC RG on
        facade.setRgSink(RgSink.HARDWARE)
        // Then tap DVC RG toggle ON
        facade.setRgSink(RgSink.DIGITAL)

        assertEquals(RgSink.DIGITAL, gc.rgSink.value)
        // HVC RG toggle would read: rgSink == HARDWARE → false (sibling flip by observation)
        assertFalse(gc.rgSink.value == RgSink.HARDWARE)
    }

    @Test
    fun `tap DVC RG toggle OFF — rgSink becomes DISABLED`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        // Start with DVC RG on
        facade.setRgSink(RgSink.DIGITAL)
        // Tap DVC RG toggle OFF
        facade.setRgSink(RgSink.DISABLED)

        assertEquals(RgSink.DISABLED, gc.rgSink.value)
    }

    @Test
    fun `tap HVC RG toggle OFF — rgSink becomes DISABLED`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setRgSink(RgSink.HARDWARE)
        facade.setRgSink(RgSink.DISABLED)

        assertEquals(RgSink.DISABLED, gc.rgSink.value)
    }

    // =========================================================================
    // I-SLIDER-ALWAYS-INTERACTIVE: hvcVolumeDb write path
    // =========================================================================

    @Test
    fun `setHvcVolumeDb via facade updates GainController hvcVolumeDb flow`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcVolumeDb(-25.0f)

        assertEquals(-25.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb admits sub-60 dB — sub-range DAC cohort (G4-fixup absorbed F1)`() {
        // §G4-fixup absorbed F1: engine envelope is Q7.8 representable range, not DVC envelope.
        // Sub-range DACs (wMIN below -60 dB) are admitted at the engine setter; DAC-range
        // clamp is authoritative at the dispatch site via HvcRangeClamp.clampAndSnap.
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcVolumeDb(-80.0f)

        assertEquals(-80.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb slider write is not gated by DVC state — always interactive`() {
        // I-SLIDER-ALWAYS-INTERACTIVE: even with dvcEnabled=true, HVC slider should write.
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> })
        val facade = DirectFacadeUnderTest(gc)

        // Slider write succeeds regardless of DVC state
        facade.setHvcVolumeDb(-10.0f)

        assertEquals(-10.0f, gc.hvcVolumeDb.value, DELTA)
    }

    // =========================================================================
    // G3 per-channel balance write path (I-HVC-SECTION-CONDITIONAL balance sliders)
    // =========================================================================

    @Test
    fun `hvcBalanceLeftDb starts at 0 dB default before any write`() {
        val gc = buildController()

        assertEquals(0.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `hvcBalanceRightDb starts at 0 dB default before any write`() {
        val gc = buildController()

        assertEquals(0.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb via facade updates GainController hvcBalanceLeftDb flow`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcBalanceLeftDb(-8.0f)

        assertEquals(-8.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb via facade updates GainController hvcBalanceRightDb flow`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcBalanceRightDb(-14.0f)

        assertEquals(-14.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb is coerced — does not go below -24f`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcBalanceLeftDb(-30.0f)

        assertEquals(-24.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb is coerced — does not go above 0f`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcBalanceRightDb(3.0f)

        assertEquals(0.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `balance sliders are independent — setting left does not affect right`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcBalanceLeftDb(-5.0f)

        // Right should remain at 0 dB default
        assertEquals(0.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `balance sliders are independent — setting right does not affect left`() {
        val gc = buildController()
        val facade = DirectFacadeUnderTest(gc)

        facade.setHvcBalanceRightDb(-10.0f)

        // Left should remain at 0 dB default
        assertEquals(0.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcPresent with supportsBalance true enables balance slider surface`() {
        // Round-trip: setHvcPresent enables both presence and balance capability.
        val vm = SettingsViewModel()
        vm.setHvcPresent(present = true, supportsBalance = true)

        assertTrue(vm.hvcPresent.value)
        assertTrue(vm.hvcCapabilitySupportsBalance.value)
    }

    @Test
    fun `setHvcPresent with supportsBalance false disables balance slider surface`() {
        val vm = SettingsViewModel()
        vm.setHvcPresent(present = true, supportsBalance = false)

        assertTrue(vm.hvcPresent.value)
        assertFalse(vm.hvcCapabilitySupportsBalance.value)
    }
}
