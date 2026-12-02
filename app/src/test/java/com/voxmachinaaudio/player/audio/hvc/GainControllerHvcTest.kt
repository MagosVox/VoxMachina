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

package com.voxmachinaaudio.player.audio.hvc

import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.RgSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G2 Compose path-level proof for [GainController] HVC sink extension.
 *
 * Law XIV compliance: covers the I-NO-DOUBLE-RG invariant through [RgSink] gate
 * behavior in [GainController.computeLinearGain], the [GainController.replayGainDb]
 * conversion, the [GainController.hvcVolumeDb] StateFlow, and the [GainController.rgSink]
 * StateFlow.
 *
 * Cases covered per §G2 deliverable #16:
 * - rgSink==DIGITAL && dvcActive==true → PCM scalar gets replayGainLinear (DIGITAL RG active)
 * - rgSink==DIGITAL && dvcActive==false → PCM scalar gets unity (DVC structural gate)
 * - rgSink==HARDWARE → HVC sink carries replayGainDb; PCM scalar gets unity
 * - rgSink==DISABLED → neither path applies RG
 * - setHvcVolumeDb coercion at boundaries
 * - replayGainDb conversion from linear to dB
 * - rgSink StateFlow reflects writes immediately
 */
class GainControllerHvcTest {

    private val DELTA = 0.001f

    // =========================================================================
    // Test infrastructure
    // =========================================================================

    /**
     * Build a GainController with the given [dvcActive] structural gate.
     * The [onGainChanged] callback is captured to verify that calls occur.
     *
     * @param dvcActive  Simulates [PlaybackEngine.structuralDvcEnabled].
     * @param gainSink   Mutable list that receives (left, right) gain pairs.
     */
    private fun buildController(
        dvcActive: Boolean,
        gainSink: MutableList<Pair<Float, Float>> = mutableListOf(),
    ): GainController {
        return GainController(
            dvcEnabled = { dvcActive },
            onGainChanged = { l, r -> gainSink.add(l to r) },
        )
    }

    // =========================================================================
    // I-NO-DOUBLE-RG: DIGITAL RG path
    // =========================================================================

    @Test
    fun `rgSink DIGITAL with dvcActive true applies replayGainLinear to PCM scalar`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(0.5f)  // -6 dB normalization

        val (left, right) = gc.computeLinearGain()

        // With DVC at 0 dB (unity), duck=0, balance=0, RG=0.5, DVC active:
        // leftLinear = 1.0 * 0.5 = 0.5
        assertEquals("DIGITAL RG should apply when dvcActive", 0.5f, left, DELTA)
        assertEquals("DIGITAL RG should apply symmetrically", 0.5f, right, DELTA)
    }

    @Test
    fun `rgSink DIGITAL with dvcActive false resolves to unity PCM scalar`() {
        // I-NO-DOUBLE-RG: DIGITAL RG is gated on BOTH rgSink==DIGITAL AND dvcActive.
        // When dvcActive==false, the structural gate kills DIGITAL RG.
        val gc = buildController(dvcActive = false)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(0.5f)  // would be -6 dB if gate passed

        val (left, right) = gc.computeLinearGain()

        // dvcActive==false → rgLinear = 1.0f (unity), all DVC components = 0 dB
        assertEquals("DIGITAL RG should NOT apply when dvcActive=false", 1.0f, left, DELTA)
        assertEquals("DIGITAL RG should NOT apply when dvcActive=false", 1.0f, right, DELTA)
    }

    // =========================================================================
    // I-NO-DOUBLE-RG: HARDWARE RG path
    // =========================================================================

    @Test
    fun `rgSink HARDWARE PCM scalar is unity regardless of dvcActive`() {
        // HARDWARE RG travels via SET_CUR — NOT the PCM scalar. PCM scalar must be unity.
        val gcDvcOn = buildController(dvcActive = true)
        gcDvcOn.setRgSink(RgSink.HARDWARE)
        gcDvcOn.setReplayGain(0.5f)  // RG is 0.5x linear

        val (leftOn, rightOn) = gcDvcOn.computeLinearGain()
        assertEquals("HARDWARE RG: PCM scalar should be unity even with dvcActive=true", 1.0f, leftOn, DELTA)
        assertEquals("HARDWARE RG: PCM scalar should be unity even with dvcActive=true", 1.0f, rightOn, DELTA)

        val gcDvcOff = buildController(dvcActive = false)
        gcDvcOff.setRgSink(RgSink.HARDWARE)
        gcDvcOff.setReplayGain(0.5f)

        val (leftOff, rightOff) = gcDvcOff.computeLinearGain()
        assertEquals("HARDWARE RG: PCM scalar should be unity with dvcActive=false", 1.0f, leftOff, DELTA)
        assertEquals("HARDWARE RG: PCM scalar should be unity with dvcActive=false", 1.0f, rightOff, DELTA)
    }

    @Test
    fun `rgSink HARDWARE replayGainDb returns correct dB for RG linear`() {
        val gc = buildController(dvcActive = true)
        gc.setReplayGain(0.5f)  // linear 0.5 = -6.02 dB

        val db = gc.replayGainDb

        // 20 * log10(0.5) ≈ -6.021
        assertEquals("replayGainDb should be ~-6.021 for 0.5 linear", -6.021f, db, 0.01f)
    }

    @Test
    fun `rgSink HARDWARE replayGainDb for unity linear returns 0 dB`() {
        val gc = buildController(dvcActive = true)
        gc.setReplayGain(1.0f)  // unity

        val db = gc.replayGainDb

        assertEquals("Unity linear should produce 0 dB", 0.0f, db, DELTA)
    }

    // =========================================================================
    // I-NO-DOUBLE-RG: DISABLED path
    // =========================================================================

    @Test
    fun `rgSink DISABLED neither path applies RG`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DISABLED)
        gc.setReplayGain(0.5f)

        val (left, right) = gc.computeLinearGain()

        // DISABLED: rgLinear = 1.0f, DVC at unity
        assertEquals("DISABLED: PCM scalar should be unity", 1.0f, left, DELTA)
        assertEquals("DISABLED: PCM scalar should be unity", 1.0f, right, DELTA)

        // replayGainDb still returns the conversion — it's used by the HARDWARE path externally
        // when rgSink==HARDWARE; with DISABLED, callers won't use it.
        // No assertion here — just confirm it doesn't throw.
        gc.replayGainDb  // must not throw
    }

    // =========================================================================
    // rgSink StateFlow reflects writes
    // =========================================================================

    @Test
    fun `rgSink StateFlow reflects setRgSink writes immediately`() {
        val gc = buildController(dvcActive = true)

        // Default is DIGITAL (backward-compatible with pre-G2 RG-via-DVC-scalar behavior).
        assertEquals("Initial rgSink should be DIGITAL", RgSink.DIGITAL, gc.rgSink.value)

        gc.setRgSink(RgSink.DIGITAL)
        assertEquals("After setRgSink(DIGITAL)", RgSink.DIGITAL, gc.rgSink.value)

        gc.setRgSink(RgSink.HARDWARE)
        assertEquals("After setRgSink(HARDWARE)", RgSink.HARDWARE, gc.rgSink.value)

        gc.setRgSink(RgSink.DISABLED)
        assertEquals("After setRgSink(DISABLED)", RgSink.DISABLED, gc.rgSink.value)
    }

    // =========================================================================
    // hvcVolumeDb StateFlow and coercion
    // =========================================================================

    @Test
    fun `hvcVolumeDb StateFlow seeds at -20 dB default`() {
        val gc = buildController(dvcActive = false)

        assertEquals("Default hvcVolumeDb should be -20.0f", -20.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb reflects in StateFlow immediately`() {
        val gc = buildController(dvcActive = false)
        gc.setHvcVolumeDb(-30.0f)

        assertEquals("hvcVolumeDb should be -30.0 after set", -30.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb admits positive headroom — wMAX greater than 0 dB cohort`() {
        // §G4-fixup absorbed F1: GainController envelope widened to Q7.8 representable range
        // (-128f..128f) so DAC ranges with wMAX > 0 dB (positive-headroom DACs) are not
        // silently truncated at the engine setter. Wire-side clamping to the DAC's actual
        // [wMIN, wMAX] is authoritative at the dispatch site via HvcRangeClamp.clampAndSnap.
        val gc = buildController(dvcActive = false)
        gc.setHvcVolumeDb(5.0f)
        assertEquals("hvcVolumeDb retains +5.0f (within Q7.8 envelope)", 5.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb admits values below -60 dB — sub-range DAC cohort`() {
        // §G4-fixup absorbed F1: same rationale for DACs with wMIN below -60 dB
        // (rare but spec-legal). Wire-side clamping handles the DAC's actual minimum.
        val gc = buildController(dvcActive = false)
        gc.setHvcVolumeDb(-80.0f)
        assertEquals("hvcVolumeDb retains -80.0f (within Q7.8 envelope)", -80.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDb still coerces Q7_8 out-of-range values — corruption guard`() {
        // The (-128f, 128f) bracket remains the defensive corruption guard against
        // pathological persisted values that fall outside the Q7.8 representable range.
        val gc = buildController(dvcActive = false)
        gc.setHvcVolumeDb(500.0f)
        assertEquals("clamps to +128f for far-above-Q7.8 input", 128.0f, gc.hvcVolumeDb.value, DELTA)
        gc.setHvcVolumeDb(-500.0f)
        assertEquals("clamps to -128f for far-below-Q7.8 input", -128.0f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `seedHvcVolumeDb seeds the StateFlow value`() {
        val gc = buildController(dvcActive = false)
        gc.seedHvcVolumeDb(-15.0f)

        assertEquals("seedHvcVolumeDb should set the initial value", -15.0f, gc.hvcVolumeDb.value, DELTA)
    }

    // =========================================================================
    // DVC scalar path unchanged (regression guard)
    // =========================================================================

    @Test
    fun `existing DVC path unaffected by HVC extension - unity at 0 dB volume`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DISABLED)
        // digitalVolumeDb = 0, duckGain = 0, balance = 0 → unity

        val (left, right) = gc.computeLinearGain()

        assertEquals("DVC path: left should be unity at 0 dB", 1.0f, left, DELTA)
        assertEquals("DVC path: right should be unity at 0 dB", 1.0f, right, DELTA)
    }

    @Test
    fun `existing DVC path unaffected - attenuation with DISABLED rgSink`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DISABLED)
        gc.setDigitalVolumeDb(-20.0f)

        val (left, right) = gc.computeLinearGain()

        // -20 dB → linear = 10^(-20/20) = 0.1
        val expected = Math.pow(10.0, (-20.0 / 20.0)).toFloat()
        assertEquals("DVC -20 dB should produce correct linear gain", expected, left, DELTA)
        assertEquals("DVC -20 dB should produce correct linear gain", expected, right, DELTA)
    }

    // =========================================================================
    // G3 per-channel HVC balance state (Rite of the Ceded Gain §G3)
    // =========================================================================

    @Test
    fun `hvcBalanceLeftDb StateFlow defaults to 0 dB`() {
        val gc = buildController(dvcActive = false)

        assertEquals("Default hvcBalanceLeftDb should be 0.0f", 0.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `hvcBalanceRightDb StateFlow defaults to 0 dB`() {
        val gc = buildController(dvcActive = false)

        assertEquals("Default hvcBalanceRightDb should be 0.0f", 0.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb reflects in StateFlow immediately`() {
        val gc = buildController(dvcActive = false)
        gc.setHvcBalanceLeftDb(-6.0f)

        assertEquals("hvcBalanceLeftDb should be -6.0f after set", -6.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb reflects in StateFlow immediately`() {
        val gc = buildController(dvcActive = false)
        gc.setHvcBalanceRightDb(-12.0f)

        assertEquals("hvcBalanceRightDb should be -12.0f after set", -12.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceLeftDb coerces above 0 dB to 0 dB`() {
        val gc = buildController(dvcActive = false)
        gc.setHvcBalanceLeftDb(3.0f)

        assertEquals("hvcBalanceLeftDb should be coerced to 0.0f", 0.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `setHvcBalanceRightDb coerces below -24 dB to -24 dB`() {
        val gc = buildController(dvcActive = false)
        gc.setHvcBalanceRightDb(-30.0f)

        assertEquals("hvcBalanceRightDb should be coerced to -24.0f", -24.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `hvcBalance fields are independent — left write does not affect right`() {
        val gc = buildController(dvcActive = false)
        gc.setHvcBalanceLeftDb(-3.0f)

        assertEquals("Right balance should remain at 0 dB default", 0.0f, gc.hvcBalanceRightDb.value, DELTA)
    }

    @Test
    fun `hvcBalance fields are independent — right write does not affect left`() {
        val gc = buildController(dvcActive = false)
        gc.setHvcBalanceRightDb(-9.0f)

        assertEquals("Left balance should remain at 0 dB default", 0.0f, gc.hvcBalanceLeftDb.value, DELTA)
    }

    @Test
    fun `hvcBalance does NOT affect computeLinearGain PCM scalar — balance is hardware-domain only`() {
        // Errant 5 ruling: HVC is post-pipeline hardware control. Balance must NOT bleed
        // into the PCM scalar path. This is the gate-invariant test.
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DISABLED)
        gc.setDigitalVolumeDb(0f)  // unity DVC level
        gc.setHvcBalanceLeftDb(-12.0f)   // significant left attenuation
        gc.setHvcBalanceRightDb(-6.0f)   // significant right attenuation

        val (left, right) = gc.computeLinearGain()

        // PCM scalar must be unity — HVC balance is applied at SET_CUR dispatch, not here.
        assertEquals("HVC balance must not contaminate PCM left scalar", 1.0f, left, DELTA)
        assertEquals("HVC balance must not contaminate PCM right scalar", 1.0f, right, DELTA)
    }
}
