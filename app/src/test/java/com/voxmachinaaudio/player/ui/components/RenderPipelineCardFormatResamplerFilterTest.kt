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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerStageInfo
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.lang.reflect.Method

/**
 * Rite of the Even Interval G2 (re-bound from the Malleable Furnace's Gate 2 display tests): the Pipeline Card's Filter row
 * is built from the [ResamplerConfiguration]'s fields. `formatResamplerFilter` is file-private in RenderPipelineCard.kt and
 * now takes ONE argument (the activeFilterMode string parameter is gone: the configuration's `filterMode` IS the running
 * mode). Reached by reflection on `RenderPipelineCardKt`.
 */
class RenderPipelineCardFormatResamplerFilterTest {

    private val method: Method by lazy {
        Class.forName("com.voxmachinaaudio.player.ui.components.RenderPipelineCardKt")
            .getDeclaredMethod("formatResamplerFilter", ResamplerConfiguration::class.java)
            .also { it.isAccessible = true }
    }

    private fun row(config: ResamplerConfiguration?): String = method.invoke(null, config) as String

    private fun fake(filterMode: String, fftTaps: Int, tapsPerPhase: Int, cut: Double, blockLatencyMs: Double) = ResamplerConfiguration(
        mode = ResampleMode.POLYPHASE_WINDOWED_SINC, sourceRateHz = 44_100, targetRateHz = 48_000,
        filterMode = filterMode,
        stages = listOf(
            ResamplerStageInfo(3, 1, 1, 44_100, 44_100, fftTaps, 4_096, 0, cut, 9.0, 0.0),
            ResamplerStageInfo(2, 160, 147, 44_100, 48_000, tapsPerPhase * 160, 0, tapsPerPhase, 0.5, 8.0, 0.0),
        ),
        blockLatencyMs = blockLatencyMs, described = true,
    )

    // TA1: a fake configuration with known figures renders THOSE figures: (1687 FFT taps, 28 taps per phase, cut 0.98 -> edge 0.96, 92.88 ms) gives exactly
    //   "Linear-phase cascade · 1687-tap FFT stage + polyphase, 28 taps per phase · passband to 0.96 of the lower Nyquist · 93 ms block latency"; (2049, 24 taps per phase, cut 0.995 -> 0.99, 8.8 ms) gives
    //   "Linear-phase cascade · 2049-tap FFT stage + polyphase, 24 taps per phase · passband to 0.99 of the lower Nyquist · 8.8 ms block latency";
    //   the minimum-phase mode names its own cascade (the wording is the Even Interval G2 copy, 82e3ee56f). The row contains none of the retired kernel's words ("-tap Blackman-Harris", "8192", "95%", "Polyphase sinc").
    // TA2: the card shows the filter that runs, with its built figures.
    // TA3: formatResamplerFilter(resamplerConfig) -> filterRowText; the three literal builders are gone.
    @Test
    fun `the Filter row renders the fields it is given`() {
        assertEquals(
            "Linear-phase cascade · 1687-tap FFT stage + polyphase, 28 taps per phase · passband to 0.96 of the lower Nyquist · 93 ms block latency",
            row(fake("MATHEMATICAL", 1_687, 28, 0.98, 4_096.0 * 1000.0 / 44_100.0)),
        )
        assertEquals(
            "Linear-phase cascade · 2049-tap FFT stage + polyphase, 24 taps per phase · passband to 0.99 of the lower Nyquist · 8.8 ms block latency",
            row(fake("BRICKWALL", 2_049, 24, 0.995, 8.8)),
        )
        val min = row(fake("MINIMUM_PHASE", 1_687, 28, 0.98, 93.0))
        assertEquals(true, min.startsWith("Minimum-phase cascade · "))
        for (r in listOf(row(fake("MATHEMATICAL", 1_687, 28, 0.98, 93.0)), min)) {
            for (b in listOf("Blackman-Harris", "8192", "95%", "Polyphase sinc", "Kaiser")) assertFalse("'$b' in '$r'", r.contains(b))
        }
    }

    // TA1: no configuration -> "Cascade", a name with no figure (the pre-rite fallback "Polyphase sinc" named a kernel that no longer exists).
    // TA2: a card with nothing to say claims nothing.
    // TA3: formatResamplerFilter null arm.
    @Test
    fun `a null configuration names no figure`() {
        assertEquals("Cascade", row(null))
    }
}
