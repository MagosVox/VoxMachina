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
import org.junit.Test

/**
 * Phase II Gate II.4 FIX — regression test for the dynamic-first precedence
 * of the ConvolverRowUiState projector.
 *
 * StructuralTruth.convolverIr* is captured at session assembly and does NOT
 * update on mid-session IR hot-swap. DynamicTruthSnapshot.convolver is
 * rebuilt by PlaybackEngine.recomputeLiveFidelity on every hot-swap. For an
 * IR-only swap the two sub-tiers disagree — dynamic is fresh, structural is
 * stale — and the correct precedence is dynamic ?: structural.
 *
 * The prior Gate II.4 commit had structural ?: dynamic, which silently
 * masked every hot-swap update because structural is never null once a
 * session has loaded an IR. This test proves the corrected precedence.
 */
class ConvolverRowProjectorTest {

    @Test
    fun `IR swap mid-session is visible — dynamic overrides stale structural`() {
        // Session was assembled with IR "old.wav" baked into structural.
        // Mid-session the user loaded "new.wav" — dynamic carries the fresh
        // metadata from recomputeLiveFidelity; structural is still stale.
        val snap = snapshotWithIrMetadata(
            structuralIrName = "old.wav",
            structuralIrTaps = 4096,
            structuralIrPartitions = 16,
            structuralIrPeakGainDb = -6.0f,
            dynamicIrName = "new.wav",
            dynamicIrTaps = 8192,
            dynamicIrPartitions = 32,
            dynamicIrPeakGainDb = -3.0f,
            convolverMasterEnabled = true,
        )

        val row = projectConvolverRow(snap)

        // Dynamic-first: the fresh metadata wins.
        assertEquals("new.wav", row.irName)
        assertEquals(8192, row.irTaps)
        assertEquals(32, row.irPartitions)
        assertEquals(-3.0f, row.irPeakGainDb!!, 0.0001f)
        assertEquals(true, row.masterEnabled)
    }

    @Test
    fun `structural is used as fallback when dynamic fields are null`() {
        // Edge case: a snapshot where dynamic.convolver has nulls (e.g.
        // master disabled, nothing loaded yet) but structural still holds
        // the assembly-time metadata. Structural should fill the gap.
        val snap = snapshotWithIrMetadata(
            structuralIrName = "bake.wav",
            structuralIrTaps = 2048,
            structuralIrPartitions = 8,
            structuralIrPeakGainDb = -9.0f,
            dynamicIrName = null,
            dynamicIrTaps = null,
            dynamicIrPartitions = null,
            dynamicIrPeakGainDb = null,
            convolverMasterEnabled = false,
        )

        val row = projectConvolverRow(snap)

        assertEquals("bake.wav", row.irName)
        assertEquals(2048, row.irTaps)
        assertEquals(8, row.irPartitions)
        assertEquals(-9.0f, row.irPeakGainDb!!, 0.0001f)
        assertEquals(false, row.masterEnabled)
    }

    @Test
    fun `masterEnabled always reads from dynamic, never from structural`() {
        // Structural has no masterEnabled field for the convolver — only
        // dynamic carries that bit. Just verify dyn drives it directly.
        val snap = snapshotWithIrMetadata(
            structuralIrName = "x.wav",
            structuralIrTaps = 1,
            structuralIrPartitions = 1,
            structuralIrPeakGainDb = 0f,
            dynamicIrName = "x.wav",
            dynamicIrTaps = 1,
            dynamicIrPartitions = 1,
            dynamicIrPeakGainDb = 0f,
            convolverMasterEnabled = true,
        )
        assertEquals(true, projectConvolverRow(snap).masterEnabled)
    }

    // ---- Rite of the Stated Room G2: the file's frame count rides the same dynamic-first projection (F-WR2 (a), SR-I5) ----

    // TA1: a cut IR in the convolver's dynamic state (48k file of 40,000 frames, 131,072 kept taps, the ceiling at 192k) reaches the row with irFileFrames 40,000, and the derivation the card and the DSP
    //   screen run on the row's own fields (irKeptRoom(irFileFrames, loadedIrSourceRateHz, irTaps, activeIrSampleRateHz)) yields cut = true with "683 ms of 833 ms" (131,072 / 192,000 = 0.682667 s;
    //   40,000 / 48,000 = 0.833333 s). An uncut IR (44.1k x 4,096 frames, 4,459 taps, session 48k, yield ceil(655,360 / 147) = 4,459) reaches the row with its frame count and derives cut = false: no row.
    // TA2: the card's "Kept" row appears for the cut room and only for it, from facts that travel with the room.
    // TA3: SR-I5 carry chain (dynamic state -> projectConvolverRow -> card derivation). The card's own composable cannot run on the JVM; this test runs the SAME call the card makes on the SAME fields.
    @Test
    fun `a cut IR reaches the row with its file length and derives the line, an uncut one derives none`() {
        val cut = projectConvolverRow(snapshotWithIrMetadata(
            structuralIrName = "room.wav", structuralIrTaps = 131_072, structuralIrPartitions = 128, structuralIrPeakGainDb = 0f,
            dynamicIrName = "room.wav", dynamicIrTaps = 131_072, dynamicIrPartitions = 128, dynamicIrPeakGainDb = 0f,
            convolverMasterEnabled = true,
            dynamicIrFileFrames = 40_000, dynamicSourceRateHz = 48_000, dynamicActiveRateHz = 192_000,
        ))
        assertEquals(40_000, cut.irFileFrames)
        val room = com.voxmachinaaudio.player.engine.dsp.irKeptRoom(cut.irFileFrames!!, cut.loadedIrSourceRateHz!!, cut.irTaps!!, cut.activeIrSampleRateHz!!)!!
        assertEquals(true, room.cut)
        assertEquals("683 ms of 833 ms", room.keptOfFileLabel())

        val whole = projectConvolverRow(snapshotWithIrMetadata(
            structuralIrName = "short.wav", structuralIrTaps = 4_459, structuralIrPartitions = 1, structuralIrPeakGainDb = 0f,
            dynamicIrName = "short.wav", dynamicIrTaps = 4_459, dynamicIrPartitions = 1, dynamicIrPeakGainDb = 0f,
            convolverMasterEnabled = true,
            dynamicIrFileFrames = 4_096, dynamicSourceRateHz = 44_100, dynamicActiveRateHz = 48_000,
        ))
        assertEquals(4_096, whole.irFileFrames)
        val wholeRoom = com.voxmachinaaudio.player.engine.dsp.irKeptRoom(whole.irFileFrames!!, whole.loadedIrSourceRateHz!!, whole.irTaps!!, whole.activeIrSampleRateHz!!)!!
        assertEquals(false, wholeRoom.cut)
    }

    // TA1: an IR swapped mid-session: structural still holds the OLD file (4,096 frames), dynamic holds the NEW (40,000): the row's irFileFrames is 40,000 (dynamic first), so the line follows the live IR,
    //   never the assembly-time one. With dynamic null the structural 4,096 fills the gap; with both null the row carries null (no line).
    // TA2: the row's file length is the dynamic state's when it has one and the assembly-time one otherwise. This test proves the projector's precedence only; that the dynamic state's own facts come from one kernel is proved by StatedRoomLiveStateTest.
    // TA3: SR-I5 + the Gate II.4 precedence (dynamic ?: structural). Mutation: structural ?: dynamic -> 4,096 wins -> a pin fails.
    @Test
    fun `the file length follows the dynamic-first precedence`() {
        val swapped = projectConvolverRow(snapshotWithIrMetadata(
            structuralIrName = "old.wav", structuralIrTaps = 4_096, structuralIrPartitions = 1, structuralIrPeakGainDb = 0f,
            dynamicIrName = "new.wav", dynamicIrTaps = 65_536, dynamicIrPartitions = 16, dynamicIrPeakGainDb = 0f,
            convolverMasterEnabled = true,
            structuralIrFileFrames = 4_096, dynamicIrFileFrames = 40_000,
        ))
        assertEquals(40_000, swapped.irFileFrames)
        val fallback = projectConvolverRow(snapshotWithIrMetadata(
            structuralIrName = "bake.wav", structuralIrTaps = 4_096, structuralIrPartitions = 1, structuralIrPeakGainDb = 0f,
            dynamicIrName = null, dynamicIrTaps = null, dynamicIrPartitions = null, dynamicIrPeakGainDb = null,
            convolverMasterEnabled = false,
            structuralIrFileFrames = 4_096, dynamicIrFileFrames = null,
        ))
        assertEquals(4_096, fallback.irFileFrames)
        val none = projectConvolverRow(snapshotWithIrMetadata(
            structuralIrName = null, structuralIrTaps = null, structuralIrPartitions = null, structuralIrPeakGainDb = null,
            dynamicIrName = null, dynamicIrTaps = null, dynamicIrPartitions = null, dynamicIrPeakGainDb = null,
            convolverMasterEnabled = false,
        ))
        assertEquals(null, none.irFileFrames)
    }

    private fun snapshotWithIrMetadata(
        structuralIrName: String?,
        structuralIrTaps: Int?,
        structuralIrPartitions: Int?,
        structuralIrPeakGainDb: Float?,
        dynamicIrName: String?,
        dynamicIrTaps: Int?,
        dynamicIrPartitions: Int?,
        dynamicIrPeakGainDb: Float?,
        convolverMasterEnabled: Boolean,
        structuralIrFileFrames: Int? = null,
        dynamicIrFileFrames: Int? = null,
        dynamicSourceRateHz: Int? = null,
        dynamicActiveRateHz: Int? = null,
    ): ClassificationInputSnapshot {
        return ClassificationInputSnapshot(
            structural = StructuralTruth(
                outputSampleRateHz = 48_000,
                outputBitDepth = 24,
                outputChannelCount = 2,
                payloadFormat = PayloadFormat.S24_3LE,
                pipelineDomain = PipelineDomain.FLOAT32,
                sourceSampleRateHz = 48_000,
                channelTransforms = emptyList(),
                resamplerMode = null,
                resampleRatio = null,
                fidelityPolicy = FidelityPolicy.WIDE,
                dsdTransportOverride = DsdTransportOverride.DEFAULT,
                dvcEnabled = false,
                dspChain = listOf(DspStage.CONVOLVER),
                convolverIrName = structuralIrName,
                convolverIrTaps = structuralIrTaps,
                convolverIrPartitions = structuralIrPartitions,
                convolverIrPeakGainDb = structuralIrPeakGainDb,
                convolverIrFileFrames = structuralIrFileFrames,
            ),
            dynamic = DynamicTruthSnapshot(
                eq = EqDynamicState(masterEnabled = false),
                convolver = ConvolverDynamicState(
                    masterEnabled = convolverMasterEnabled,
                    loadedIrName = dynamicIrName,
                    loadedIrSourceSampleRateHz = dynamicSourceRateHz,
                    activeIrSampleRateHz = dynamicActiveRateHz,
                    activeIrTaps = dynamicIrTaps,
                    activeIrPartitions = dynamicIrPartitions,
                    activeIrPeakGainDb = dynamicIrPeakGainDb,
                    activeIrFileFrames = dynamicIrFileFrames,
                ),
                dvc = DvcDynamicState(gainDb = 0f),
                channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
                ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
            ),
            version = 1L,
        )
    }
}
