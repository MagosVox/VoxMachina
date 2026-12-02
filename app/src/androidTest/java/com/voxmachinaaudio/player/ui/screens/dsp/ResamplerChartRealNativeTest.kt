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

package com.voxmachinaaudio.player.ui.screens.dsp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Even Interval G2 (Scrutator F1): the resampler charts against the REAL native bridge. The JVM chart tests drive `buildResamplerChartData`
 * over a FAKE native, and the fake masked a contract mismatch: the native returned (taps - 1) for the prototypes of even polyphase stages, so the chart's
 * refusal "a tap count that is not the stage's" fired and no chart was drawn for 161 of 164 polyphase pairs; no test saw it. This class reads the real
 * `describe`, the real handle-less per-stage design `nativeDesignTaps(src, tgt, mode, stageIndex, out)`, and the real chart builder.
 */
@RunWith(AndroidJUnit4::class)
class ResamplerChartRealNativeTest {

    @Before
    fun requireNative() {
        assumeTrue("native transport library unavailable on this ABI", FlacNativeBridge.isAvailable())
    }

    private val pairs = listOf(
        44_100 to 48_000, 48_000 to 44_100, 96_000 to 44_100, 88_200 to 48_000, 44_100 to 96_000, 192_000 to 44_100, 176_400 to 48_000, 48_000 to 192_000,
    )

    // TA1: for 44.1 -> 48 kHz and seven more pairs of S, in all four modes: `buildResamplerChartData` over the REAL bridge is NON-NULL, its response has 512 points, its axis maximum is max(source, target)/2; and for EVERY stage
    //   of the real description the real handle-less design returns EXACTLY the description's tap count (the per-stage count equality the chart's refusal depends on), one entry per stage; a one-short array returns the NEGATED required length and is left untouched, and an index past the stage list returns 0 (the nativeDesignTaps contract). The failures are collected over the whole grid and
    //   reported together, so a mismatch on a family of pairs names its members. (This test failed on the build where even polyphase prototypes exported taps - 1.)
    // TA2: the Pipeline Card's charts exist for the pairs a listener plays and are drawn from the taps an engine of that pair is built from; a design that disagreed with describe on a tap count, or wrote into a short array, would draw a filter nobody runs or corrupt the caller's buffer.
    // TA3: ResamplerChartData.buildResamplerChartData / BridgeResamplerChartNative.stageTaps / NativeResamplerBridge.nativeDesignTaps vs NativeResamplerBridge.describe (stage taps); the G1-B per-stage design contract (count, negated required length, 0 past the list).
    @Test
    fun theChartsAreBuildableOnTheRealNative_andEveryStageExportsExactlyTheDescribedTaps() {
        val problems = ArrayList<String>()
        for ((src, tgt) in pairs) for (mode in ResamplerFilterMode.entries) {
            val label = "$src->$tgt ${mode.name}"
            val description = NativeResamplerBridge.describe(src, tgt, mode.nativeValue, 2)
            assertNotNull("$label: describe", description)
            description!!
            if (description.status != 0) { problems.add("$label: describe status ${description.status}"); continue }
            description.stages.forEachIndexed { i, st ->
                val out = FloatArray(st.taps)
                val got = BridgeResamplerChartNative.stageTaps(src, tgt, mode.nativeValue, i, out)
                if (got != st.taps) problems.add("$label: stage $i kind ${st.kind} describes ${st.taps} taps, design returned $got")
                val short = FloatArray(st.taps - 1)
                val refused = NativeResamplerBridge.nativeDesignTaps(src, tgt, mode.nativeValue, i, short)
                if (refused != -st.taps) problems.add("$label: stage $i a short array returned $refused, not the negated required length ${-st.taps}")
                if (short.any { it != 0f }) problems.add("$label: stage $i a short array was written to (it must be left untouched)")
            }
            val beyond = NativeResamplerBridge.nativeDesignTaps(src, tgt, mode.nativeValue, description.stages.size, FloatArray(8))
            if (beyond != 0) problems.add("$label: a stage index past the list returned $beyond, not 0")
            val data = buildResamplerChartData(ResamplerChartKey(mode, src, tgt, 2))
            if (data == null) problems.add("$label: buildResamplerChartData returned null")
            else {
                if (data.frequencyResponseDb.size != CHART_POINTS) problems.add("$label: response has ${data.frequencyResponseDb.size} points")
                if (data.axisMaxHz != maxOf(src, tgt) / 2f) problems.add("$label: axis max ${data.axisMaxHz}")
                if (data.coefficients.isEmpty()) problems.add("$label: no plotted taps")
            }
        }
        assertTrue("charts unreachable on the real native (${problems.size}):\n" + problems.joinToString("\n"), problems.isEmpty())
        assertEquals(0, problems.size)
    }
}
