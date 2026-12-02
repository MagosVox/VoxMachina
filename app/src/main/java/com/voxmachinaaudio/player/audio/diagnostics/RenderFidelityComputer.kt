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

/**
 * Computes [RenderFidelity] from a [ClassificationInputSnapshot].
 *
 * Sub-charter Law F1, F2, F3, F4 (Stage Applicability), F5 (Classification Purity).
 *
 * **Constitutional Amendment Phase Ic** completed the migration to the
 * single-input snapshot signature. The legacy multi-parameter `compute(...)`
 * and `computeDsd(...)` overloads were deleted in this phase. The single
 * remaining [compute] method is the post-amendment canonical classifier per
 * amended `diag.F1` — single sacred seam, brutally pure, reads from exactly
 * one source ([ClassificationInputSnapshot]).
 *
 * sharpened quantization doctrine:
 * Any quantization step (float→int conversion, multiply-and-truncate, bit
 * depth reduction) is a transform — lossless if performed correctly with
 * dither, slightly-less-lossless if performed with bare truncation, but
 * always a transform. Quantization does NOT activate DSP_ACTIVE, but it
 * DOES disqualify BIT_PERFECT.
 *
 * Dither is the optimal technique within a quantization step, not a
 * separate transform. A dithered float→int conversion and a non-dithered
 * truncation produce the same fidelity classification (LOSSLESS_PROCESSING)
 * — both are quantization, the dither just produces less correlated noise.
 *
 * BIT_PERFECT is only reachable via integer bypass with format-matched
 * source/DAC and no DSP, OR via DSD Native to a DSD-capable DAC. Float
 * pipeline sessions never reach BIT_PERFECT because of the float→int
 * quantization at PcmPacker.
 */
object RenderFidelityComputer {

    /**
     * **Constitutional Amendment Phase Ib — the brutally pure classifier.**
     *
     * Compute the render fidelity tier from a single
     * [ClassificationInputSnapshot]. This is the post-amendment canonical
     * signature per amended `diag.F1` (Fidelity is a pure function of
     * `ClassificationInputSnapshot`) and new `diag.F5` (Classification
     * Purity — no cached badge state, no retained classification flags, no
     * UI-side condition evaluation, no helpful reconstruction).
     *
     * Algorithm per amended `diag.F2`:
     *   1. Iterate `input.structural.dspChain` (per new `diag.F4` Stage
     *      Applicability — stages absent from dspChain are ignored entirely).
     *   2. Call [StageClassification.classify] for each in-chain stage,
     *      reading from the canonical in-code table at
     *      `audio/diagnostics/StageClassification.kt`.
     *   3. Aggregate per-stage tiers: DSD_MODULATED > DSP_ACTIVE > LOSSLESS_PROCESSING > BIT_PERFECT
     *      (the modulated tier is reached only through the modulation
     *      stage and dominates every other tier).
     *   4. Apply the `_ATT` suffix orthogonally when
     *      `input.structural.dvcEnabled == true`. This is the contained
     *      heresy axis (DVC is the sole DSP-toggle permitted under BP).
     *
     * The dynamic sub-tier ([ClassificationInputSnapshot.dynamic]) is NOT
     * read by this function. The classifier's tier decisions depend ONLY
     * on what stages are in [StructuralTruth.dspChain] and on
     * [StructuralTruth.dvcEnabled]. The dynamic sub-tier exists in the
     * snapshot for atomic-publication purposes (so the pipeline card can
     * read coherent (structural, dynamic) pairs without temporal tearing
     * per amended `diag.T5(b)`), but the classifier itself is policy-clean.
     *
     * No two-read pattern. No per-stage flow access. No legacy classification
     * inputs.
     */
    fun compute(input: ClassificationInputSnapshot): RenderFidelity {
        val structural = input.structural

        // Iterate dspChain per diag.F4. Stages absent from dspChain are
        // ignored entirely regardless of any dynamic state — global EQ
        // preferences cannot influence a session whose pipeline lacks the
        // EQ stage.
        var hasDsdModulated = false
        var hasDspActive = false
        var hasLosslessProcessing = false
        for (stage in structural.dspChain) {
            when (StageClassification.classify(stage)) {
                StageTier.DSD_MODULATED -> hasDsdModulated = true
                StageTier.DSP_ACTIVE -> hasDspActive = true
                StageTier.LOSSLESS_PROCESSING -> hasLosslessProcessing = true
                StageTier.BIT_PERFECT -> {
                    // BP stages don't promote the chain's tier — BP is the
                    // baseline. Their presence is meaningful (the chain
                    // includes a bijective stage) but doesn't change the
                    // aggregate.
                }
            }
        }

        // Aggregate: DSP > LP > BP precedence. The modulated tier (its own badge,
        // never a sub-badge) is reached only through the modulation stage and dominates: a
        // modulated chain's downmix stage must not demote it to DSP_ACTIVE.
        val baseTier = when {
            hasDsdModulated -> RenderFidelity.DSD_MODULATED
            hasDspActive ->RenderFidelity.DSP_ACTIVE
            hasLosslessProcessing -> RenderFidelity.LOSSLESS_PROCESSING
            else -> RenderFidelity.BIT_PERFECT
        }

        // Apply _ATT suffix orthogonally per the contained heresy doctrine.
        // DIGITALLY_ATTENUATED is structurally unreachable under the
        // sharpened quantization doctrine — DVC
        // engagement always implies a quantization step which puts the
        // chain in LOSSLESS_PROCESSING_ATT or above. The branch is preserved.
        return if (structural.dvcEnabled) {
            when (baseTier) {
                RenderFidelity.DSP_ACTIVE -> RenderFidelity.DSP_ACTIVE_ATT
                RenderFidelity.LOSSLESS_PROCESSING -> RenderFidelity.LOSSLESS_PROCESSING_ATT
                RenderFidelity.BIT_PERFECT -> RenderFidelity.DIGITALLY_ATTENUATED
                // Other tiers are already _ATT or exotic — return as-is.
                RenderFidelity.LOSSLESS_PROCESSING_ATT -> baseTier
                RenderFidelity.DSP_ACTIVE_ATT -> baseTier
                RenderFidelity.DIGITALLY_ATTENUATED -> baseTier
                // No _ATT twin: digital volume is refused under the policy that yields this tier.
                RenderFidelity.DSD_MODULATED -> baseTier
            }
        } else {
            baseTier
        }
    }

}
