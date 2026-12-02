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

package com.voxmachinaaudio.player.data.enrichment

/**
 * Shared wall-clock-budget check for the enrichment passes and Backfill's pass
 * bound: [EnrichmentFetchPass.run] adopts [EnrichmentFingerprintPass]'s
 * `BATCH_WALL_CLOCK_BUDGET_MS` + per-row `ScanGovernor.decide` recheck at row
 * boundaries, as a shared one-liner rather than copy-paste.
 *
 * [EnrichmentFingerprintPass] originated this budget
 * to keep one WorkManager execution slice
 * (~10 minutes) from being blown by a handful of long whole-file decodes;
 * [EnrichmentFetchPass] and the Discogs pass share the identical shape rather than
 * inventing a variant of the same check, and Backfill's pass bound
 * ([com.voxmachinaaudio.player.data.loudness.scan.BackfillReChainDecision.PASS_BOUND_MS])
 * calls [budgetExceeded] with its own budget.
 */
internal object EnrichmentPassTiming {

    /** Wall-clock budget for one batch/pass — comfortably under WorkManager's
     *  own ~10-minute execution slice. Checked before STARTING each new
     *  row/candidate, never mid-decode/mid-network-call — an in-progress
     *  unit of work always runs to completion; only the START of the NEXT
     *  one is gated. Shared verbatim by [EnrichmentFetchPass], the Discogs pass and
     *  [EnrichmentFingerprintPass]; Backfill passes its own budget. */
    const val BATCH_WALL_CLOCK_BUDGET_MS: Long = 8 * 60 * 1000L

    /** True once [nowMs] has advanced at least [budgetMs] past [startMs] —
     *  the shared one-liner both passes call at each row/candidate boundary. */
    fun budgetExceeded(startMs: Long, nowMs: Long, budgetMs: Long = BATCH_WALL_CLOCK_BUDGET_MS): Boolean =
        (nowMs - startMs) >= budgetMs

    /**
     * **Per-stage reserved-budget fraction.**
     * Composes on [budgetExceeded] — this is NOT a second timing
     * primitive, it is the "remaining wall-clock ÷ remaining stage count"
     * formula both [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchPass]
     * and [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
     * evaluate at the START of each stage's own segment, so a saturated
     * earlier stage's backlog can never consume the WHOLE pass budget and
     * starve a later stage of every attempt.
     *
     * **HARD CONSTRAINT — the caller MUST pass [nowMs] freshly read at the
     * REAL start of the stage segment about to run, never a value cached
     * from an earlier point in the pass** — this is what makes the split
     * dynamic (slack from an under-saturated earlier stage is handed
     * forward to the next one) rather than a static up-front pre-allocation
     * of N fixed fractions (which would let a saturated earlier stage starve
     * a later one).
     *
     * A negative or zero result (the pass has already consumed [budgetMs]
     * or more before this stage's segment even began) is returned as-is,
     * never coerced to a positive floor — the caller's own [budgetExceeded]
     * check against that non-positive sub-budget correctly reads "already
     * exceeded," so the stage's loop bails on its very first row-boundary
     * check with zero rows attempted THIS tick: there is no budget left to give this stage.
     */
    fun stageSubBudgetMs(batchStartMs: Long, nowMs: Long, remainingStageCount: Int, budgetMs: Long = BATCH_WALL_CLOCK_BUDGET_MS): Long {
        val remaining = budgetMs - (nowMs - batchStartMs)
        return remaining / remainingStageCount
    }
}
