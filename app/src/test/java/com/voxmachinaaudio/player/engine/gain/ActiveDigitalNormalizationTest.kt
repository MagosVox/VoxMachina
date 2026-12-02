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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Named Gain — coverage for [GainController.activeDigitalNormalization],
 * the source-aware DIGITAL-sink projection consumed by
 * [com.voxmachinaaudio.player.engine.session.SessionLifecycleManager]'s
 * pacing-diagnostics site to feed the render pipeline card's normalization stage.
 *
 * Mirrors [GainControllerHvcTest]'s harness style. Cases per campaign §7 (Test Plan):
 * - source==LOUDNESS && rgSink==DIGITAL && dvcActive → pair == (LOUDNESS, loudnessLinear)
 * - source==REPLAYGAIN && rgSink==DIGITAL && dvcActive → pair == (REPLAYGAIN, replayGainLinear) — unchanged
 * - source==NONE → null
 * - rgSink==HARDWARE → null regardless of source (INV-NG-2)
 * - rgSink==DIGITAL && dvcActive==false → null (INV-NG-5 / structural gate parity with computeLinearGain)
 */
class ActiveDigitalNormalizationTest {

    private val DELTA = 0.001f

    private fun buildController(dvcActive: Boolean): GainController {
        return GainController(
            dvcEnabled = { dvcActive },
            onGainChanged = { _, _ -> },
        )
    }

    @Test
    fun `LOUDNESS plus DIGITAL plus dvcActive surfaces LOUDNESS source and loudnessLinear`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.5f)

        val result = gc.activeDigitalNormalization

        assertEquals(NormalizationSource.LOUDNESS, result?.first)
        assertEquals(0.5f, result?.second ?: -1f, DELTA)
    }

    @Test
    fun `REPLAYGAIN plus DIGITAL plus dvcActive surfaces REPLAYGAIN source and replayGainLinear — unchanged`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setReplayGain(0.5f)

        val result = gc.activeDigitalNormalization

        assertEquals(NormalizationSource.REPLAYGAIN, result?.first)
        assertEquals(0.5f, result?.second ?: -1f, DELTA)
    }

    @Test
    fun `NONE source yields null regardless of rgSink or dvcActive`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.NONE)

        assertNull(gc.activeDigitalNormalization)
    }

    @Test
    fun `HARDWARE rgSink yields null even when a source is active — INV-NG-2`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.5f)

        assertNull(
            "HARDWARE sink must never surface DIGITAL normalization on the pipeline card",
            gc.activeDigitalNormalization,
        )
    }

    @Test
    fun `DISABLED rgSink yields null even when a source is active`() {
        val gc = buildController(dvcActive = true)
        gc.setRgSink(RgSink.DISABLED)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setReplayGain(0.5f)

        assertNull(gc.activeDigitalNormalization)
    }

    @Test
    fun `DIGITAL rgSink with dvcActive false yields null — structural gate parity with computeLinearGain`() {
        val gc = buildController(dvcActive = false)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLinear(0.5f)

        assertNull(gc.activeDigitalNormalization)
    }
}
