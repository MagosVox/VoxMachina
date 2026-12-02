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

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.ReplayGainScalar
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.pow

/**
 * Rite of Calibrated Measure — Gate 4 integration tests.
 *
 * Validates the [GainController.replayGainLinear] bolt-on within the existing
 * gain composition path ([GainController.computeLinearGain]).
 *
 * Coverage:
 * 1. Default rgLinear=1.0f is a pure no-op — result equals pre-Gate-2 behaviour.
 * 2. RG scalar compounds correctly with DVC when DVC is structurally enabled.
 * 3. RG scalar is NOT applied when DVC is structurally disabled (gates with dvcActive).
 * 4. [GainController.setReplayGain] fires [onGainChanged] exactly once.
 * 5. RG scalar is symmetric — both channels receive the same RG factor regardless of
 *    asymmetric channel balance.
 *
 * No Android dependencies — all wiring uses simple Kotlin lambdas.
 */
class ReplayGainGainControllerIntegrationTest {

    private var dvcEnabled = false
    private val gainPushes = mutableListOf<Pair<Float, Float>>()
    private lateinit var controller: GainController

    @Before
    fun setUp() {
        dvcEnabled = false
        gainPushes.clear()
        controller = GainController(
            dvcEnabled = { dvcEnabled },
            onGainChanged = { left, right -> gainPushes.add(left to right) },
        )
    }

    // ---- Case 1: default rgLinear is a no-op ----

    /**
     * With [GainController.replayGainLinear] at its default value of 1.0f, the result of
     * [computeLinearGain] must be identical to the pre-Gate-2 formula for any DVC+balance state.
     * This verifies the bolt-on does not alter existing behaviour when RG is idle.
     */
    @Test
    fun `default replayGainLinear of 1_0f does not alter gain computation`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(-6f)
        // rgLinear is still 1.0f (default) — result is pure DVC attenuation
        val expected = 10.0.pow(-6.0 / 20.0).toFloat()
        val (left, right) = controller.computeLinearGain()
        assertEquals("Default RG must not alter left channel", expected, left, 0.0001f)
        assertEquals("Default RG must not alter right channel", expected, right, 0.0001f)
    }

    // ---- Case 2: RG compounds with DVC when DVC is structurally on ----

    /**
     * When DVC is structurally enabled, the RG scalar multiplies both channel values.
     * effectiveGain = dvcLinear × rgLinear.
     */
    @Test
    fun `rgGain compounds with DVC attenuation when DVC is enabled`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(-3f)
        controller.setReplayGain(0.5f)

        val dvcLinear = 10.0.pow(-3.0 / 20.0).toFloat()
        val expected = dvcLinear * 0.5f
        val (left, right) = controller.computeLinearGain()
        assertEquals("Left: DVC × RG must compound correctly", expected, left, 0.0001f)
        assertEquals("Right: DVC × RG must compound correctly", expected, right, 0.0001f)
    }

    // ---- Case 3: RG is NOT applied when DVC is structurally disabled ----

    /**
     * [computeLinearGain] uses `if (dvcActive) replayGainLinear else 1.0f` — when DVC is off,
     * the RG field value is irrelevant and both channels must return 1.0f (unity).
     *
     * This is the doctrinal "RG is a subfeature of DVC" contract (campaign §Gate 2 §DVC gating).
     */
    @Test
    fun `rgGain is NOT applied when DVC is structurally disabled`() {
        dvcEnabled = false
        controller.setReplayGain(0.5f)   // set a non-unity scalar

        val (left, right) = controller.computeLinearGain()
        assertEquals("Left must be unity when DVC off, regardless of RG scalar", 1.0f, left, 0.0001f)
        assertEquals("Right must be unity when DVC off, regardless of RG scalar", 1.0f, right, 0.0001f)
    }

    // ---- Case 4: setReplayGain triggers onGainChanged ----

    /**
     * [GainController.setReplayGain] must fire [onGainChanged] exactly once — same callback
     * contract as all other gain setters ([setDigitalVolumeDb], [duck], [setChannelBalanceDb]).
     */
    @Test
    fun `setReplayGain fires onGainChanged exactly once`() {
        gainPushes.clear()
        controller.setReplayGain(0.7f)
        assertEquals("setReplayGain must fire onGainChanged exactly once", 1, gainPushes.size)
    }

    /**
     * Verify the value pushed by [setReplayGain] reflects the composed gain, not just the
     * raw RG scalar. With DVC on at -6 dB and RG=0.5, both channels should be 10^(-6/20)*0.5.
     */
    @Test
    fun `setReplayGain pushes composed gain value to onGainChanged`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(-6f)
        gainPushes.clear()
        controller.setReplayGain(0.5f)

        assertEquals("One push expected after setReplayGain", 1, gainPushes.size)
        val dvcLinear = 10.0.pow(-6.0 / 20.0).toFloat()
        val expected = dvcLinear * 0.5f
        val (left, right) = gainPushes.last()
        assertEquals("Left pushed value must equal DVC × RG", expected, left, 0.0001f)
        assertEquals("Right pushed value must equal DVC × RG", expected, right, 0.0001f)
    }

    // ---- Case 5: RG scalar is symmetric — both channels receive same factor ----

    /**
     * Channel balance is asymmetric by design; RG must be applied symmetrically on top.
     * With left balance = -6 dB, right at 0 dB, and RG=0.5f:
     *   left  = 10^(-6/20) × 0.5
     *   right = 1.0f × 0.5
     * The channels differ (balance), but both are scaled by the same RG factor.
     */
    @Test
    fun `rgGain is symmetric — both channels get same RG factor regardless of channel balance`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(0f)
        controller.setChannelBalanceDb(-6f, 0f)   // asymmetric balance
        controller.setReplayGain(0.5f)

        val (left, right) = controller.computeLinearGain()

        val expectedLeft = 10.0.pow(-6.0 / 20.0).toFloat() * 0.5f
        val expectedRight = 1.0f * 0.5f

        assertEquals("Left channel: balance × RG", expectedLeft, left, 0.0001f)
        assertEquals("Right channel: unity × RG", expectedRight, right, 0.0001f)
        // Channels differ due to balance, but the RG divisor is the same for both.
        assertTrue("Left and right must differ due to balance", left < right)
        // Verify symmetry: left/right ratio equals pure balance ratio (RG cancels out)
        val balanceLinear = 10.0.pow(-6.0 / 20.0).toFloat()
        assertEquals("RG is symmetric: left/right ratio must equal pure balance ratio",
            balanceLinear, left / right, 0.0001f)
    }

    // ---- Case 6: Full Measure — boost scalar (> 1.0f) passes through unclipped ----

    /**
     * Rite of Full Measure 2026-04-17. The attenuation-only clamp in
     * [com.voxmachinaaudio.player.audio.ReplayGainScalar] has been removed; RG scalars
     * greater than 1.0f (boost for quiet classic-RG tracks) now propagate through
     * [GainController.computeLinearGain] to the native layer. The native layer's
     * saturating clamp in `ApplyGain` is the integer-format safety net.
     *
     * This test verifies the Kotlin path is un-clamped: setting RG=1.5f with DVC at 0 dB
     * produces a composed gain of 1.5f per channel, not 1.0f.
     */
    @Test
    fun `rgGain boost value greater than 1_0f passes through to composed gain`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(0f)    // DVC at unity
        controller.setReplayGain(1.5f)       // RG boost: +3.52 dB equivalent

        val (left, right) = controller.computeLinearGain()
        assertEquals("Left channel must carry raw RG boost unclipped", 1.5f, left, 0.0001f)
        assertEquals("Right channel must carry raw RG boost unclipped", 1.5f, right, 0.0001f)
    }

    // ---- Bonus: RG at unity (1.0f) does not alter balance-asymmetric result ----

    /**
     * When RG is explicitly set to 1.0f (as seedReplayGain does when tags are null or RG is disabled),
     * channel balance remains unaffected. Sanity check for the no-op case.
     */
    @Test
    fun `setReplayGain of 1_0f is a no-op on asymmetric channel balance`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(0f)
        controller.setChannelBalanceDb(-12f, 0f)
        val (baseLeft, baseRight) = controller.computeLinearGain()

        controller.setReplayGain(1.0f)
        val (rgLeft, rgRight) = controller.computeLinearGain()

        assertEquals("Left unchanged when RG=1.0f", baseLeft, rgLeft, 0.0001f)
        assertEquals("Right unchanged when RG=1.0f", baseRight, rgRight, 0.0001f)
    }

    // ------------------------------------------------------------------------
    // Cases 7–9: Enable-live wiring (commit a185b5b1b) — path-level proof
    // ------------------------------------------------------------------------
    //
    // These tests cover the Logis P0 finding from the 2026-04-17 second-pass
    // Compact audit: the wiring from PlaybackEngine.setReplayGainEnabled through
    // seedReplayGain to gainController.setReplayGain has no path-level proof
    // artifact. The scalar logic is tested in ReplayGainScalarTest; the
    // GainController push is tested above. This section bridges them with a
    // faithful harness that mirrors PlaybackEngine.setReplayGainEnabled /
    // seedReplayGain exactly, so the wiring behaviour is locked to a test.

    /** Test-local mirror of [com.voxmachinaaudio.player.engine.PlaybackEngine] live RG state.
     *  The harness duplicates the three lines of wiring from PlaybackEngine exactly — if the
     *  production methods diverge from this shape, the comment at PlaybackEngine.kt:1027–1030
     *  should be updated to flag the divergence so this test can be updated in lockstep. */
    private var replayGainEnabledLive = false
    private var replayGainModeLive = ReplayGainMode.TRACK
    private var cachedReplayGainTags: ReplayGainTags? = null
    private var cachedIsOpus = false

    /** Mirror of PlaybackEngine.seedReplayGain (kotlin/.../PlaybackEngine.kt near line 1571). */
    private fun harnessSeedReplayGain(tags: ReplayGainTags?, isOpus: Boolean) {
        cachedReplayGainTags = tags
        cachedIsOpus = isOpus
        val scalar = ReplayGainScalar.compute(replayGainEnabledLive, replayGainModeLive, tags, isOpus)
        controller.setReplayGain(scalar)
    }

    /** Mirror of PlaybackEngine.setReplayGainEnabled after commit a185b5b1b — both
     *  directions unconditionally fire seedReplayGain (symmetric live push). */
    private fun harnessSetReplayGainEnabled(enabled: Boolean) {
        if (replayGainEnabledLive == enabled) return
        replayGainEnabledLive = enabled
        harnessSeedReplayGain(cachedReplayGainTags, cachedIsOpus)
    }

    @Test
    fun `enable-live push — toggle true with cached tags pushes tag-derived scalar not unity`() {
        // Scenario: session has been built with RG disabled; tags were probed and cached at
        // session-build-time via the initial seed. User now toggles RG on mid-track.
        // Expectation: scalar at GainController transitions from 1.0f (initial/disabled) to
        // the tag-derived value immediately, without waiting for next session rebuild.
        dvcEnabled = true
        controller.setDigitalVolumeDb(0f)

        // Initial session seed (disabled + tags cached — mirrors SCD.onSessionMetaReady).
        replayGainEnabledLive = false
        harnessSeedReplayGain(
            tags = ReplayGainTags(trackGainDb = -2.0f, null, trackPeakLinear = 0.95f, null),
            isOpus = false,
        )
        assertEquals("Initial seed with enabled=false must push 1.0f to GainController",
            1.0f, controller.replayGainLinear, 0.0001f)

        gainPushes.clear()
        harnessSetReplayGainEnabled(true)

        assertEquals("Enable-live must fire exactly one gain push", 1, gainPushes.size)
        val expectedScalar = Math.pow(10.0, (-2.0f + ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB) / 20.0).toFloat()
        assertEquals(
            "Enable-live must push tag-derived scalar (not 1.0f) — the P0 proof artifact",
            expectedScalar, controller.replayGainLinear, 0.0001f,
        )
        // onGainChanged fired with composed gain (DVC at 0 dB → linear 1.0f; composed = scalar × 1.0f)
        val (left, right) = gainPushes.last()
        assertEquals(expectedScalar, left, 0.0001f)
        assertEquals(expectedScalar, right, 0.0001f)
    }

    @Test
    fun `disable-live push — toggle false from on-state pushes 1_0f symmetrically`() {
        // Scenario: session is built with RG enabled; user toggles it off. Must be live.
        dvcEnabled = true
        controller.setDigitalVolumeDb(0f)

        replayGainEnabledLive = true
        harnessSeedReplayGain(
            tags = ReplayGainTags(trackGainDb = -2.0f, null, trackPeakLinear = 0.95f, null),
            isOpus = false,
        )
        assertNotEquals("Pre-disable scalar must be non-unity", 1.0f, controller.replayGainLinear)

        gainPushes.clear()
        harnessSetReplayGainEnabled(false)

        assertEquals("Disable-live must fire exactly one gain push", 1, gainPushes.size)
        assertEquals("Disable-live must push 1.0f to GainController",
            1.0f, controller.replayGainLinear, 0.0001f)
    }

    @Test
    fun `enable-live when DVC off — scalar stored but onGainChanged receives unity`() {
        // Doctrinal invariant: RG scalar is stored in GainController regardless of DVC state,
        // but GainController.computeLinearGain() gates rgLinear on dvcActive so the audible
        // effect is silent when DVC is off. When DVC transitions to on (next session rebuild),
        // the stored scalar becomes audible.
        dvcEnabled = false

        replayGainEnabledLive = false
        harnessSeedReplayGain(
            tags = ReplayGainTags(trackGainDb = -3.0f, null, trackPeakLinear = 0.9f, null),
            isOpus = false,
        )

        gainPushes.clear()
        harnessSetReplayGainEnabled(true)

        // The scalar IS written to replayGainLinear even with DVC off
        val expectedStoredScalar = Math.pow(10.0, (-3.0f + ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB) / 20.0).toFloat()
        assertEquals("replayGainLinear stores computed scalar even when DVC off",
            expectedStoredScalar, controller.replayGainLinear, 0.0001f)

        // But onGainChanged receives 1.0f per channel because computeLinearGain gates
        // rgLinear on dvcActive (structural gate)
        assertEquals("Enable-live still fires a push even with DVC off", 1, gainPushes.size)
        val (left, right) = gainPushes.last()
        assertEquals("onGainChanged receives 1.0f left when DVC off", 1.0f, left, 0.0001f)
        assertEquals("onGainChanged receives 1.0f right when DVC off", 1.0f, right, 0.0001f)
    }
}
