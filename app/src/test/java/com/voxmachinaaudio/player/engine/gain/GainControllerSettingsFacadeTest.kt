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

package com.voxmachinaaudio.player.engine.gain

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G3 path-level proof for [GainControllerSettingsFacade] writer-narrowing invariant
 * (Rite of the Ceded Gain §G3, I-COMPILE-ENFORCED-WRITER-NARROWING).
 *
 * Verifies:
 * - Calling [GainControllerSettingsFacade.setRgSink] through the facade updates
 *   [GainController.rgSink] StateFlow correctly.
 * - Calling [GainControllerSettingsFacade.setHvcVolumeDb] through the facade updates
 *   [GainController.hvcVolumeDb] StateFlow correctly.
 * - Calling [GainControllerSettingsFacade.setHvcBalanceLeftDb] / [setHvcBalanceRightDb]
 *   through the facade updates [GainController.hvcBalanceLeftDb] / [hvcBalanceRightDb]
 *   StateFlows correctly, with coercion to [-24..0].
 * - All setters are `internal` on [GainController] — the facade is the ONLY public
 *   write path. This is a compile-time structural assertion (if GainController
 *   re-exposed them as public, this test file would compile fine but Veritas grep
 *   would catch the regression; the structural enforcement is the `internal` modifier
 *   itself, which prevents external module callers).
 *
 * The inline [FacadeUnderTest] simulates the SettingsViewModel implementation — a thin
 * delegation wrapper. All business logic is in GainController; the facade is a pass-through.
 *
 * Law XIV — path-level proof (no Android framework required).
 */
class GainControllerSettingsFacadeTest {

    private val DELTA = 0.001f

    /**
     * Minimal [GainControllerSettingsFacade] implementation for testing.
     * Mirrors the SettingsViewModel delegation shape exactly.
     */
    private inner class FacadeUnderTest(
        private val gainController: GainController,
    ) : GainControllerSettingsFacade {
        override fun setRgSink(sink: RgSink) {
            gainController.setRgSink(sink)
        }
        override fun setHvcVolumeDb(db: Float) {
            gainController.setHvcVolumeDb(db)
        }
        override fun setHvcBalanceLeftDb(db: Float) {
            gainController.setHvcBalanceLeftDb(db)
        }
        override fun setHvcBalanceRightDb(db: Float) {
            gainController.setHvcBalanceRightDb(db)
        }
    }

    private fun buildController(): GainController {
        return GainController(
            dvcEnabled = { false },
            onGainChanged = { _, _ -> },
        )
    }

    // =========================================================================
    // setRgSink delegation
    // =========================================================================

    @Test
    fun `setRgSink HARDWARE through facade updates gainController rgSink to HARDWARE`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setRgSink(RgSink.HARDWARE)

        assertEquals(RgSink.HARDWARE, gc.rgSink.value)
    }

    @Test
    fun `setRgSink DIGITAL through facade updates gainController rgSink to DIGITAL`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        // Start at DISABLED; switch to DIGITAL
        gc.setRgSink(RgSink.DISABLED)
        facade.setRgSink(RgSink.DIGITAL)

        assertEquals(RgSink.DIGITAL, gc.rgSink.value)
    }

    @Test
    fun `setRgSink DISABLED through facade updates gainController rgSink to DISABLED`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        // Start at DIGITAL (default); disable
        facade.setRgSink(RgSink.DISABLED)

        assertEquals(RgSink.DISABLED, gc.rgSink.value)
    }

    // =========================================================================
    // setHvcVolumeDb delegation
    // =========================================================================

    @Test
    fun `setHvcVolumeDb through facade updates gainController hvcVolumeDb`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcVolumeDb(-15.0f)

        assertEquals(-15.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb through facade admits sub-60 dB values — wMIN below -60 cohort`() {
        // §G4-fixup absorbed F1: engine envelope is Q7.8 range; DAC range is enforced at dispatch.
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcVolumeDb(-100.0f)

        assertEquals(-100.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb through facade admits positive headroom — wMAX above 0 cohort`() {
        // §G4-fixup absorbed F1: positive-headroom DACs must not be silently truncated.
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcVolumeDb(10.0f)

        assertEquals(10.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb through facade clamps Q7_8 out-of-range — corruption guard`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcVolumeDb(500.0f)
        assertEquals(128.0f, gc.hvcVolumeDb.value, DELTA)
        facade.setHvcVolumeDb(-500.0f)
        assertEquals(-128.0f, gc.hvcVolumeDb.value, DELTA)
    }

    // =========================================================================
    // I-RG-SIBLING-FLIP: single mutator semantics
    // =========================================================================

    @Test
    fun `sibling flip — setting HARDWARE after DIGITAL replaces the selection`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setRgSink(RgSink.DIGITAL)
        facade.setRgSink(RgSink.HARDWARE)

        // Only one value at a time — HARDWARE replaces DIGITAL
        assertEquals(RgSink.HARDWARE, gc.rgSink.value)
    }

    @Test
    fun `sibling flip — setting DIGITAL after HARDWARE replaces the selection`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setRgSink(RgSink.HARDWARE)
        facade.setRgSink(RgSink.DIGITAL)

        assertEquals(RgSink.DIGITAL, gc.rgSink.value)
    }

    // =========================================================================
    // setHvcBalanceLeftDb / setHvcBalanceRightDb delegation (G3 per-channel balance)
    // =========================================================================

    @Test
    fun `setHvcBalanceLeftDb through facade updates gainController hvcBalanceLeftDb`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcBalanceLeftDb(-6.0f)

        assertEquals(-6.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb through facade updates gainController hvcBalanceRightDb`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcBalanceRightDb(-12.0f)

        assertEquals(-12.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb through facade defaults to 0 dB before any write`() {
        val gc = buildController()

        // No write — default must be 0 dB (surfaced enabled at 0 dB per G3 spec).
        assertEquals(0.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb through facade defaults to 0 dB before any write`() {
        val gc = buildController()

        assertEquals(0.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb through facade is coerced to lower bound at -24f`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcBalanceLeftDb(-30.0f)

        assertEquals(-24.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb through facade is coerced to lower bound at -24f`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcBalanceRightDb(-99.0f)

        assertEquals(-24.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb through facade is coerced to upper bound at 0f`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcBalanceLeftDb(5.0f)

        assertEquals(0.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb through facade is coerced to upper bound at 0f`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcBalanceRightDb(10.0f)

        assertEquals(0.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb and setHvcBalanceRightDb are independent — different values`() {
        val gc = buildController()
        val facade = FacadeUnderTest(gc)

        facade.setHvcBalanceLeftDb(-3.0f)
        facade.setHvcBalanceRightDb(-9.0f)

        assertEquals(-3.0f, gc.hvcBalanceLeftDb.value, DELTA)
        assertEquals(-9.0f, gc.hvcBalanceRightDb.value, DELTA)
    }
}
