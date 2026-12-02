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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Stated Room G3, cure C4 / T2 (Diagnosticus/Interrogus P2-1, Scrutator P2-4): the card's peak dB and peak Hz fall back AS A PAIR.
 * `projectConvolverRow` takes BOTH from the dynamic state when `dyn.activeIrPeakGainDb != null`, else BOTH from the structural (assembly-time) truth.
 * The pair is one kernel's figure (a dB and the frequency it sits at); a dB of the live room beside the Hz of the assembly-time room is a figure no kernel has.
 *
 * Hand figures (all literals): live room dyn = +9.0 dB at 12,000 Hz; assembly-time room struct = +3.0 dB at 6,000 Hz.
 */
class ConvolverPeakPairProjectionTest {

    private fun snapshot(structDb: Float?, structHz: Float?, dynDb: Float?, dynHz: Float?) = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
            pipelineDomain = PipelineDomain.FLOAT32, sourceSampleRateHz = 48_000, channelTransforms = emptyList(),
            resamplerMode = null, resampleRatio = null, fidelityPolicy = FidelityPolicy.WIDE, dsdTransportOverride = DsdTransportOverride.DEFAULT,
            dvcEnabled = false, dspChain = listOf(DspStage.CONVOLVER),
            convolverIrName = "bake", convolverIrTaps = 2_048, convolverIrPartitions = 2,
            convolverIrPeakGainDb = structDb, convolverIrPeakGainHz = structHz,
        ),
        dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(masterEnabled = false),
            convolver = ConvolverDynamicState(masterEnabled = true, activeIrPeakGainDb = dynDb, activeIrPeakGainHz = dynHz),
            dvc = DvcDynamicState(gainDb = 0f), channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
            ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
        ),
        version = 1L,
    )

    // TA1: (1) dyn (9 dB, 12,000 Hz) + struct (3 dB, 6,000 Hz) -> the row is (9, 12,000): the dyn pair wins whole.
    //   (2) dyn dB null, dyn Hz null + struct (3, 6,000) -> (3, 6,000): the struct pair fills in whole. (3) THE MIXED-PAIR TRAP: dyn (9 dB, Hz null: a finite gain with no measured frequency) + struct (3, 6,000) -> (9, null),
    //   NOT (9, 6,000): the live dB never takes the assembly-time room's Hz. (4) the converse: dyn dB null but a stray dyn Hz 12,000 + struct (3, 6,000) -> (3, 6,000): the struct pair, the dyn Hz ignored because the dyn dB is the
    //   pair's key. (5) a silent live kernel (dyn -infinity dB, Hz null; non-null so it keys the dyn pair) + struct (3, 6,000) -> (-infinity, null): the silent room is not replaced by the baked one's figures.
    //   (6) struct (3, null) and dyn null -> (3, null); everything null -> (null, null).
    // TA2: the card never prints a gain of one room at a frequency of another.
    // TA3: cure C4. MUTATION: the per-field elvis `dyn.hz ?: struct.hz` (the pre-cure code) -> case (3) reads Hz 6,000 and case (5) reads 6,000 -> those pins fail; a pair keyed on the Hz instead of the dB -> case (4) reads (3, 12,000) -> fails.
    @Test
    fun `the peak dB and Hz fall back as a pair, never mixed`() {
        val both = projectConvolverRow(snapshot(3f, 6_000f, 9f, 12_000f))
        assertEquals(9f, both.irPeakGainDb)
        assertEquals(12_000f, both.irPeakGainHz)

        val fallback = projectConvolverRow(snapshot(3f, 6_000f, null, null))
        assertEquals(3f, fallback.irPeakGainDb)
        assertEquals(6_000f, fallback.irPeakGainHz)

        val mixed = projectConvolverRow(snapshot(3f, 6_000f, 9f, null))
        assertEquals(9f, mixed.irPeakGainDb)
        assertNull("the live dB never borrows the baked room's Hz", mixed.irPeakGainHz)

        val strayHz = projectConvolverRow(snapshot(3f, 6_000f, null, 12_000f))
        assertEquals(3f, strayHz.irPeakGainDb)
        assertEquals("the pair is keyed on the dB", 6_000f, strayHz.irPeakGainHz)

        val silent = projectConvolverRow(snapshot(3f, 6_000f, Float.NEGATIVE_INFINITY, null))
        assertEquals(Float.NEGATIVE_INFINITY, silent.irPeakGainDb)
        assertNull(silent.irPeakGainHz)

        val structOnly = projectConvolverRow(snapshot(3f, null, null, null))
        assertEquals(3f, structOnly.irPeakGainDb)
        assertNull(structOnly.irPeakGainHz)

        val none = projectConvolverRow(snapshot(null, null, null, null))
        assertNull(none.irPeakGainDb)
        assertNull(none.irPeakGainHz)
    }
}
