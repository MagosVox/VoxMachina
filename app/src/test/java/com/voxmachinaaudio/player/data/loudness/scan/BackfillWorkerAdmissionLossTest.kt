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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Admission-loss abandon test for [BackfillWorker]'s slice-boundary governor
 * re-check loop — Rite of the Unbidden Level, Gate 3. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.1, §6.2, §13 G3, INV-1, INV-14.
 *
 * **WorkManager's [androidx.work.CoroutineWorker] base class and Android
 * context are not available in unit-test scope (house precedent —
 * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryDailyPrecomputeWorkerTest]'s
 * own KDoc: "WorkManager's CoroutineWorker base class and Android context are
 * not available in unit-test scope").** This suite therefore mirrors
 * [BackfillWorker.doWork]'s governor re-check loop structure exactly (same
 * "known gap" caveat as the Rediscovery precedent: a future refactor to the
 * real `doWork` that reorders this logic will not be caught here — the
 * byte-identical-to-production guarantee is a future androidTest concern) and
 * proves the ABANDON contract: on a [ScanGovernor.Verdict.Halt], the loop
 * stops claiming NEW work at the current slice boundary and does not touch
 * any candidate beyond the halt point.
 */
class BackfillWorkerAdmissionLossTest {

    /** Mirrors [BackfillWorker.doWork]'s per-track admission-recheck loop
     *  shape: for each ordered entry, re-check the governor verdict; on
     *  [ScanGovernor.Verdict.Halt] stop immediately (uniform ABANDON, never
     *  mid-decode — this loop only ever "claims" by appending to
     *  [processed], mirroring the production loop's claim-then-measure
     *  shape at the granularity that matters for this test: whether
     *  claiming STOPS at the halt boundary). */
    private fun simulateBackfillLoop(
        orderedSongIds: List<Long>,
        verdictAt: (index: Int) -> ScanGovernor.Verdict,
    ): List<Long> {
        val processed = mutableListOf<Long>()
        for ((index, songId) in orderedSongIds.withIndex()) {
            val verdict = verdictAt(index)
            if (verdict is ScanGovernor.Verdict.Halt) {
                return processed // ABANDON at this slice boundary.
            }
            processed += songId
        }
        return processed
    }

    @Test
    fun `admitted verdict for every track processes the entire ordered list`() {
        val songIds = (1L..10L).toList()
        val processed = simulateBackfillLoop(songIds) { ScanGovernor.Verdict.Admitted(workerCeiling = 1) }

        assertEquals(songIds, processed)
    }

    @Test
    fun `a halt verdict mid-list abandons immediately — nothing past the halt point is processed`() {
        val songIds = (1L..10L).toList()
        val processed = simulateBackfillLoop(songIds) { index ->
            if (index < 4) ScanGovernor.Verdict.Admitted(workerCeiling = 1)
            else ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING)
        }

        assertEquals(listOf(1L, 2L, 3L, 4L), processed)
        assertTrue("nothing after the halt boundary may be processed", 5L !in processed)
    }

    @Test
    fun `a halt on the very first track processes nothing`() {
        val songIds = (1L..5L).toList()
        val processed = simulateBackfillLoop(songIds) { ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.NOT_CHARGING) }

        assertTrue("an immediate halt must process zero tracks", processed.isEmpty())
    }

    @Test
    fun `every documented halt reason abandons identically — the loop does not branch on reason`() {
        val songIds = listOf(1L, 2L, 3L)
        for (reason in ScanGovernor.HaltReason.entries) {
            val processed = simulateBackfillLoop(songIds) { index ->
                if (index == 1) ScanGovernor.Verdict.Halt(reason) else ScanGovernor.Verdict.Admitted(workerCeiling = 1)
            }
            assertEquals("reason=$reason must abandon identically at the same boundary", listOf(1L), processed)
        }
    }

    @Test
    fun `re-derivation after an abandoned pass is a fresh call — no cursor carried between passes (INV-14)`() {
        val songIds = (1L..6L).toList()

        // First pass: halted after 2 tracks.
        val firstPass = simulateBackfillLoop(songIds) { index ->
            if (index < 2) ScanGovernor.Verdict.Admitted(workerCeiling = 1)
            else ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.LOW_BATTERY)
        }
        assertEquals(listOf(1L, 2L), firstPass)

        // A second, independent pass over the SAME full ordered list (as a
        // fresh doWork() invocation re-derives from scratch, INV-14) — fully
        // admitted this time — must process the ENTIRE list again, including
        // the songIds the first pass already reached (idempotent re-measure;
        // the actual cache-first / claim logic that would skip an
        // already-measured track lives in measureOneBackfillTrack, not this
        // slice-boundary loop, which is the seam this test isolates).
        val secondPass = simulateBackfillLoop(songIds) { ScanGovernor.Verdict.Admitted(workerCeiling = 1) }
        assertEquals(songIds, secondPass)
    }
}
