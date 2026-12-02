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

package com.voxmachinaaudio.player.ui.screens.settings

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second Coda of the Wide Measure, D2: the picker's "saved pair unavailable, tracks are skipped" line is shown exactly
 * when the runtime would skip a PCM track (`wideSavedPairSkipLineShown`, reading the shared `wideConsumedAxes`).
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideSkipLineTest {
    private val quirk = DeviceQuirkRegistry.DEFAULT
    private val dac96k24: List<DescriptorProfile> = listOf(TestProfiles.alt2S24().copy(sampleRates = setOf(96_000)))
    private val dac48k16: List<DescriptorProfile> = listOf(TestProfiles.alt1S16().copy(sampleRates = setOf(48_000)))

    private fun shown(
        target: WideOutputTarget, profiles: List<DescriptorProfile>, refused: Set<Int> = emptySet(),
    ) = wideSavedPairSkipLineShown(target = target, profiles = profiles, quirkProfile = quirk, refusedRatesHz = refused)

    /**
     * TA1 (what tested): Calls `wideSavedPairSkipLineShown` for (1) a saved 192k/24 on a DAC that carries only 96k/24
     *   (shown), (2) a saved 96k/24 on that DAC (hidden), (3) Auto/Auto (hidden). (Modified by Chosen Measure G1: the Annex-pin
     *   rows, `annexRate`/`annexDepth`, are deleted with the Bellows and the Gauge, I-4; known issue
     *   `wide_skip_line_silent_under_unsatisfiable_annex_pin` is closed by the retirement.)
     * TA2 (user-observable): The warning appears exactly when a saved choice is what plays and the DAC cannot carry it.
     * TA3 (semantics): Second Coda D2 (the line is true exactly when runtime skips), reading the shared `wideConsumedAxes`.
     */
    @Test
    fun `the skip line is shown exactly when the saved pair is uncarried`() {
        assertTrue("pair uncarried", shown(WideOutputTarget(192_000, 24), dac96k24))
        assertFalse("pair carried", shown(WideOutputTarget(96_000, 24), dac96k24))
        assertFalse("Auto consumes nothing", shown(WideOutputTarget.AUTO, dac96k24))
    }

    /**
     * TA1 (what tested): Calls `wideSavedPairSkipLineShown` with refused-rate cases: a saved 96k/16 whose rate is refused
     *   (hidden, where without the refusal it is shown), a refused rate with an uncarried saved depth (shown), and a
     *   refused rate-only pair (hidden).
     * TA2 (user-observable): A rate the connection refused is not blamed on the saved pair, but a depth that still fails is.
     * TA3 (semantics): Second Coda D2 and I4 (a refused rate resolves Auto): consumption reads `refusedRatesHz`.
     *   Guards `target.rateHz !in refusedRatesHz` (via `wideConsumedAxes`) and `wideEffectivePcmPair`'s refused handling.
     *   (The mixed-pin row is deleted with the pins.)
     */
    @Test
    fun `a refused rate decides the skip line by what actually plays`() {
        assertTrue("control: unrefused saved 96k/16 is uncarried", shown(WideOutputTarget(96_000, 16), dac48k16))
        assertFalse("refused rate reads Auto; 16-bit is carried", shown(WideOutputTarget(96_000, 16), dac48k16, refused = setOf(96_000)))
        assertTrue("refused rate, but the saved depth is still uncarried", shown(WideOutputTarget(96_000, 24), dac48k16, refused = setOf(96_000)))
        assertFalse("a refused rate-only pair consumes nothing", shown(WideOutputTarget(96_000, null), dac48k16, refused = setOf(96_000)))
    }
}
