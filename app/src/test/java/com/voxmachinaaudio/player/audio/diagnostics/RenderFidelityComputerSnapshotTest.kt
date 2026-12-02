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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests for the brutally pure snapshot-based [RenderFidelityComputer.compute]
 * overload introduced in Phase Ib of the Constitutional Amendment.
 *
 * Verifies that:
 *   1. The classifier reads ONLY from `ClassificationInputSnapshot.structural`
 *      (specifically `dspChain` and `dvcEnabled`).
 *   2. Stages absent from `dspChain` do not contribute to the tier (per
 *      new `diag.F4` Stage Applicability) — even if their dynamic state
 *      shows `masterEnabled = true`.
 *   3. Aggregation rules per amended `diag.F2` (DSP > LP > BP precedence).
 *   4. The `_ATT` suffix is added orthogonally when
 *      `structural.dvcEnabled == true`.
 *
 * The legacy multi-parameter `compute(...)` overload is tested separately by
 * [RenderFidelityComputerTest]; that test file is removed in Phase Ic when
 * the legacy overload is deleted.
 */
class RenderFidelityComputerSnapshotTest {

    // ---- Aggregation rules ----

    @Test
    fun `BIT_PERFECT when dspChain is empty and DVC off`() {
        val input = snapshotWith(dspChain = emptyList(), dvcEnabled = false)
        assertEquals(RenderFidelity.BIT_PERFECT, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `BIT_PERFECT when dspChain has only BP-tier stages`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.MONO_TO_STEREO,
                DspStage.INTEGER_BYPASS,
            ),
            dvcEnabled = false,
        )
        assertEquals(RenderFidelity.BIT_PERFECT, RenderFidelityComputer.compute(input))
    }

    /** INV-WD1: a dspChain containing DOWNMIX_TO_STEREO badges DSP_ACTIVE-or-worse. */
    @Test
    fun `DSP_ACTIVE when dspChain contains DOWNMIX_TO_STEREO`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.DOWNMIX_TO_STEREO,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `LOSSLESS_PROCESSING when dspChain has at least one LP-tier stage`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.HEADROOM_APPLIER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
        )
        assertEquals(RenderFidelity.LOSSLESS_PROCESSING, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `DSP_ACTIVE when dspChain has at least one DSP-tier stage`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.EQUALIZER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `DSP_ACTIVE precedence over LOSSLESS_PROCESSING`() {
        // LP and DSP stages both present — DSP wins per F2 precedence rule.
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.HEADROOM_APPLIER,    // LP
                DspStage.RESAMPLER_IRON_FURNACE, // LP
                DspStage.EQUALIZER,            // DSP
                DspStage.PCM_PACKER_DITHERED,  // LP
            ),
            dvcEnabled = false,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `DSD decimation classifies as DSP_ACTIVE`() {
        // DSD-to-PCM fallback session — decimator in chain → DSP_ACTIVE.
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.DSD_TO_PCM_DECIMATION,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `Convolver in chain classifies as DSP_ACTIVE`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.HEADROOM_APPLIER,
                DspStage.CONVOLVER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    // ---- DVC orthogonal _ATT suffix ----

    @Test
    fun `BIT_PERFECT plus DVC equals DIGITALLY_ATTENUATED`() {
        // Theoretically unreachable per Rite of Clemency Phase C (DVC implies
        // quantization which implies LP), but the branch exists per Regent
        // decree. Test the pure-function behavior.
        val input = snapshotWith(dspChain = emptyList(), dvcEnabled = true)
        assertEquals(RenderFidelity.DIGITALLY_ATTENUATED, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `LOSSLESS_PROCESSING plus DVC equals LOSSLESS_PROCESSING_ATT`() {
        val input = snapshotWith(
            dspChain = listOf(DspStage.HEADROOM_APPLIER, DspStage.APPLY_GAIN_DITHERED),
            dvcEnabled = true,
        )
        assertEquals(RenderFidelity.LOSSLESS_PROCESSING_ATT, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `DSP_ACTIVE plus DVC equals DSP_ACTIVE_ATT`() {
        val input = snapshotWith(
            dspChain = listOf(DspStage.EQUALIZER, DspStage.APPLY_GAIN_DITHERED),
            dvcEnabled = true,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE_ATT, RenderFidelityComputer.compute(input))
    }

    // ---- Stage Applicability (diag.F4) ----

    @Test
    fun `EQ live but not in dspChain does not affect tier`() {
        // F4 enforcement: even though dynamic.eq.masterEnabled is true,
        // EQ is not in dspChain, so it does not contribute to the tier.
        val input = snapshotWith(
            dspChain = listOf(DspStage.SOURCE_DECODE, DspStage.INTEGER_BYPASS),
            dvcEnabled = false,
            eqMasterEnabled = true,
            convolverMasterEnabled = true,
        )
        assertEquals(RenderFidelity.BIT_PERFECT, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `Convolver live but not in dspChain does not affect tier`() {
        // Same as above but with Convolver instead of EQ.
        val input = snapshotWith(
            dspChain = listOf(DspStage.SOURCE_DECODE, DspStage.MONO_TO_STEREO, DspStage.INTEGER_BYPASS),
            dvcEnabled = false,
            convolverMasterEnabled = true,
        )
        assertEquals(RenderFidelity.BIT_PERFECT, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `EQ in dspChain classifies as DSP_ACTIVE regardless of dynamic state details`() {
        // Per F4 + the EQ "live but inert" doctrine: if EQUALIZER is in
        // dspChain, the chain is DSP_ACTIVE. The inner band state doesn't
        // matter to the classifier.
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.HEADROOM_APPLIER,
                DspStage.EQUALIZER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
            // Even with masterEnabled = false in the dynamic snapshot,
            // EQUALIZER's presence in dspChain alone makes the chain
            // DSP_ACTIVE. (In practice the hot-swap would mutate dspChain
            // alongside masterEnabled, but the classifier tests dspChain.)
            eqMasterEnabled = false,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    // ---- Real-session shapes ----

    @Test
    fun `Float pipeline session WIDE policy with EQ off classifies as LP`() {
        // WIDE policy: HeadroomApplier always wired. PcmPacker dithered for
        // sub-32-bit output. No EQ, no Convolver, no DVC.
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.HEADROOM_APPLIER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
            fidelityPolicy = FidelityPolicy.WIDE,
        )
        assertEquals(RenderFidelity.LOSSLESS_PROCESSING, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `Integer bypass session no DVC classifies as BIT_PERFECT`() {
        val input = snapshotWith(
            dspChain = listOf(DspStage.SOURCE_DECODE, DspStage.INTEGER_BYPASS),
            dvcEnabled = false,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
        )
        assertEquals(RenderFidelity.BIT_PERFECT, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `Integer bypass session with DVC classifies as LOSSLESS_PROCESSING_ATT`() {
        // Rite of Clemency Phase C: integer bypass + DVC routes through the
        // post-reservoir ApplyGain which applies a multiply+truncate
        // quantization step. dspChain has APPLY_GAIN_DITHERED → LP. DVC
        // engaged → _ATT suffix.
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.INTEGER_BYPASS,
                DspStage.APPLY_GAIN_DITHERED,
            ),
            dvcEnabled = true,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
        )
        assertEquals(RenderFidelity.LOSSLESS_PROCESSING_ATT, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `Float pipeline with EQ active classifies as DSP_ACTIVE`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.HEADROOM_APPLIER,
                DspStage.EQUALIZER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
            fidelityPolicy = FidelityPolicy.WIDE,
            eqMasterEnabled = true,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `Float pipeline with Convolver active classifies as DSP_ACTIVE`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.HEADROOM_APPLIER,
                DspStage.CONVOLVER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
            fidelityPolicy = FidelityPolicy.WIDE,
            convolverMasterEnabled = true,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `DSD Native session classifies as BIT_PERFECT`() {
        val input = snapshotWith(
            dspChain = listOf(DspStage.SOURCE_DECODE, DspStage.DSD_NATIVE),
            dvcEnabled = false,
            pipelineDomain = PipelineDomain.DSD_NATIVE,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
        )
        assertEquals(RenderFidelity.BIT_PERFECT, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `DoP transport session classifies as LOSSLESS_PROCESSING`() {
        val input = snapshotWith(
            dspChain = listOf(DspStage.SOURCE_DECODE, DspStage.DOP_TRANSPORT),
            dvcEnabled = false,
            pipelineDomain = PipelineDomain.DOP,
            fidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
        )
        assertEquals(RenderFidelity.LOSSLESS_PROCESSING, RenderFidelityComputer.compute(input))
    }

    @Test
    fun `DSD to PCM fallback session classifies as DSP_ACTIVE`() {
        val input = snapshotWith(
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.DSD_TO_PCM_DECIMATION,
                DspStage.HEADROOM_APPLIER,
                DspStage.PCM_PACKER_DITHERED,
            ),
            dvcEnabled = false,
            fidelityPolicy = FidelityPolicy.WIDE,
        )
        assertEquals(RenderFidelity.DSP_ACTIVE, RenderFidelityComputer.compute(input))
    }

    // ---- Classification Purity (diag.F5) — Gate Micro-3 regression ----

    /**
     * **diag.F5 / Gate Micro-3: classifier is blind to EqDiagnostics-derived values.**
     *
     * After Gate Micro-3, [EqDiagnostics.autoAttenuationDb] is the sole live UI
     * consumer of auto-attenuation. [RenderFidelityComputer.compute] must not read it
     * — the value exists only on the diagnostics surface, not in [ClassificationInputSnapshot].
     *
     * This test asserts that two snapshots differing ONLY in their EQ dynamic sub-tier
     * (nonzero preampDb + userHeadroomDb — the closest analog to EQ gain in the snapshot)
     * produce identical tier results when the structural dspChain is the same.
     * The classifier's tier decision must be strictly a function of dspChain + dvcEnabled.
     */
    @Test
    fun `F5 purity — nonzero EQ dynamic gain fields do not alter classifier tier`() {
        val bpChain = listOf(DspStage.SOURCE_DECODE, DspStage.INTEGER_BYPASS)

        // Snapshot A: no EQ dynamic state (zeroed).
        val snapA = snapshotWith(dspChain = bpChain, dvcEnabled = false, eqMasterEnabled = false)

        // Snapshot B: EQ dynamic sub-tier carries nonzero preamp + headroom values
        // (equivalent to what the EQ sub-tier holds mid-session when EQ was previously
        // active). The structural dspChain is identical to snap A.
        val snapB = ClassificationInputSnapshot(
            structural = snapA.structural,
            dynamic = snapA.dynamic.copy(
                eq = EqDynamicState(masterEnabled = false, preampDb = -6f, userHeadroomDb = -2f),
            ),
            version = snapA.version,
        )

        val tierA = RenderFidelityComputer.compute(snapA)
        val tierB = RenderFidelityComputer.compute(snapB)

        assertEquals(
            "Classifier tier must be identical regardless of EQ dynamic gain fields " +
                "(diag.F5 Classification Purity; Gate Micro-3 regression)",
            tierA,
            tierB,
        )
        assertEquals(
            "Both snapshots must classify as BIT_PERFECT (structural-only reads)",
            RenderFidelity.BIT_PERFECT,
            tierA,
        )
    }

    /**
     * **diag.F5 / Gate Micro-3: EQ active in dynamic sub-tier but absent from
     * dspChain must not promote the tier above BIT_PERFECT.**
     *
     * Extends the existing F4 Stage Applicability tests to cover the specific
     * scenario that motivates Gate Micro-3: a mid-session EQ disable where
     * `masterEnabled` is now false but the snapshot was built with EQ-derived
     * preamp values still live in the dynamic sub-tier.
     */
    @Test
    fun `F5 purity — EQ masterEnabled false with nonzero dynamic preamp stays BIT_PERFECT`() {
        val base = snapshotWith(
            dspChain = listOf(DspStage.SOURCE_DECODE, DspStage.INTEGER_BYPASS),
            dvcEnabled = false,
            eqMasterEnabled = false,
        )
        // Construct a snapshot where EqDynamicState.masterEnabled is false but the
        // preamp and userHeadroom fields carry nonzero residuals — exactly the
        // mid-session EQ-disable hot-swap scenario this test was meant to pin.
        // The classifier must ignore these residuals and read only dspChain.
        val input = ClassificationInputSnapshot(
            structural = base.structural,
            dynamic = base.dynamic.copy(
                eq = EqDynamicState(masterEnabled = false, preampDb = -4f, userHeadroomDb = -2f),
            ),
            version = base.version,
        )
        assertEquals(RenderFidelity.BIT_PERFECT, RenderFidelityComputer.compute(input))
    }

    /**
     * **diag.F5 / Gate Micro-3: dynamic EQ masterEnabled toggle does not alter
     * classifier tier when dspChain is identical.**
     *
     * This is the sharpest F5 violation vector — a classifier that accidentally
     * reads `dynamic.eq.masterEnabled` to toggle a tier would fail here. The
     * previous F5 tests varied `preampDb`/`userHeadroomDb` with `masterEnabled`
     * held at false; this one varies `masterEnabled` directly while holding
     * dspChain constant, isolating the boolean-toggle attack vector.
     */
    @Test
    fun `F5 purity — dynamic eq masterEnabled toggle does not alter classifier tier`() {
        val chain = listOf(DspStage.SOURCE_DECODE, DspStage.INTEGER_BYPASS)
        val snapA = snapshotWith(dspChain = chain, dvcEnabled = false, eqMasterEnabled = true)
        val snapB = snapshotWith(dspChain = chain, dvcEnabled = false, eqMasterEnabled = false)
        // Structural chain is identical; only dynamic.eq.masterEnabled differs.
        // Classifier must produce the same tier since dspChain is identical
        // (dspChain does NOT contain DspStage.EQ in either snapshot, so the
        // classifier has no path to observe the dynamic difference).
        assertEquals(
            RenderFidelityComputer.compute(snapA),
            RenderFidelityComputer.compute(snapB),
        )
    }

    // ---- Rite of the Shaped Bit, Gate 2-A: the modulated tier ----

    /**
     * TA1 (what tested): A dspChain holding PCM_TO_DSD_MODULATION classifies DSD_MODULATED when alone,
     *   when accompanied by BP-tier stages (SOURCE_DECODE), and when accompanied by DSP_ACTIVE
     *   (DOWNMIX_TO_STEREO) and LOSSLESS stages (RESAMPLER_IRON_FURNACE): the modulated tier
     *   dominates. With DVC enabled the result is still DSD_MODULATED (no _ATT twin). The same chain
     *   without the modulation stage keeps its old tier (DOWNMIX_TO_STEREO -> DSP_ACTIVE).
     * TA2 (user-observable): A modulated session shows the modulated badge, never the DSP-active badge
     *   because a 5.1 file was downmixed on its way in, and never an attenuated variant.
     * TA3 (semantics): Ruling F-C (its own tier; never a sub-badge) and `diag.F2` (aggregation by
     *   precedence) as amended by Gate 2-A; `diag.F1` (purity: the answer is a function of the chain).
     */
    @Test
    fun `DSD_MODULATED dominates every other tier in the chain and has no ATT twin`() {
        val modulation = DspStage.PCM_TO_DSD_MODULATION
        assertEquals(RenderFidelity.DSD_MODULATED, RenderFidelityComputer.compute(snapshotWith(listOf(modulation), dvcEnabled = false)))
        assertEquals(
            RenderFidelity.DSD_MODULATED,
            RenderFidelityComputer.compute(snapshotWith(listOf(DspStage.SOURCE_DECODE, modulation), dvcEnabled = false)),
        )
        assertEquals(
            RenderFidelity.DSD_MODULATED,
            RenderFidelityComputer.compute(
                snapshotWith(
                    listOf(DspStage.SOURCE_DECODE, DspStage.DOWNMIX_TO_STEREO, DspStage.RESAMPLER_IRON_FURNACE, modulation),
                    dvcEnabled = false,
                ),
            ),
        )
        assertEquals(RenderFidelity.DSD_MODULATED, RenderFidelityComputer.compute(snapshotWith(listOf(modulation), dvcEnabled = true)))
        assertEquals(
            RenderFidelity.DSP_ACTIVE,
            RenderFidelityComputer.compute(snapshotWith(listOf(DspStage.SOURCE_DECODE, DspStage.DOWNMIX_TO_STEREO), dvcEnabled = false)),
        )
    }

    // ---- Test fixture builder ----

    /**
     * Build a [ClassificationInputSnapshot] with sensible defaults for tests.
     * Tests can override individual fields for the specific scenario under
     * test. The default fixture is a quiescent integer-bypass session with
     * no DSP and no DVC — i.e. BIT_PERFECT.
     */
    private fun snapshotWith(
        dspChain: List<DspStage>,
        dvcEnabled: Boolean,
        eqMasterEnabled: Boolean = false,
        convolverMasterEnabled: Boolean = false,
        fidelityPolicy: FidelityPolicy = FidelityPolicy.WIDE,
        pipelineDomain: PipelineDomain = PipelineDomain.FLOAT32,
    ): ClassificationInputSnapshot {
        return ClassificationInputSnapshot(
            structural = StructuralTruth(
                outputSampleRateHz = 48_000,
                outputBitDepth = 24,
                outputChannelCount = 2,
                payloadFormat = PayloadFormat.S24_3LE,
                pipelineDomain = pipelineDomain,
                sourceSampleRateHz = 48_000,
                channelTransforms = emptyList(),
                resamplerMode = null,
                resampleRatio = null,
                fidelityPolicy = fidelityPolicy,
                dsdTransportOverride = DsdTransportOverride.DEFAULT,
                dvcEnabled = dvcEnabled,
                dspChain = dspChain,
            ),
            dynamic = DynamicTruthSnapshot(
                eq = EqDynamicState(masterEnabled = eqMasterEnabled),
                convolver = ConvolverDynamicState(masterEnabled = convolverMasterEnabled),
                dvc = DvcDynamicState(gainDb = 0f),
                channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
                ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
            ),
            version = 1L,
        )
    }
}
