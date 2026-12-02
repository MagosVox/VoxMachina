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

import com.voxmachinaaudio.player.data.loudness.LoudnessRetryBackoff
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decision-table tests for [BackfillReChainDecision] — Rite of the Unbidden
 * Level, Remediation Wave 1 [P1] cure ("WorkManager envelope re-shape"),
 * Veritas Wave 1 fixup [P0] (progress-gate — closes the wake-storm defect).
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.2, §16.
 *
 * Plain JVM, no WorkManager/Robolectric dependency — [BackfillReChainDecision.shouldReChainAfterPass]
 * is a side-effect-free function of its three boolean inputs, mirroring
 * [BackfillWorkerInitializer.buildBackfillConstraints]'s own extraction
 * rationale (testable without a live WorkManager/Robolectric-backed
 * WorkDatabase).
 */
class BackfillReChainDecisionTest {

    @Test
    fun `work remaining, progress made, and not stopped re-chains`() {
        assertTrue(
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = true, madeProgress = true, endedOnBound = false, isStopped = false),
        )
    }

    @Test
    fun `no work remaining does not re-chain — the periodic anchor re-derives at its own next tick`() {
        assertFalse(
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = false, madeProgress = true, endedOnBound = false, isStopped = false),
        )
    }

    @Test
    fun `isStopped suppresses re-chain even when work remains and progress was made — an authoritative WorkManager decision wins`() {
        assertFalse(
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = true, madeProgress = true, endedOnBound = false, isStopped = true),
        )
    }

    @Test
    fun `no work remaining and isStopped does not re-chain`() {
        assertFalse(
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = false, madeProgress = false, endedOnBound = false, isStopped = true),
        )
    }

    // =========================================================================
    // Remaining truth-table rows — exhaustive coverage of all 8 combinations
    // of the three boolean inputs (2^3). The rows above and below this marker
    // together cover all 8; these two close the previously-uncovered pair
    // Veritas's re-verify flagged as missing.
    // =========================================================================

    @Test
    fun `no work remaining, no progress, not stopped does not re-chain`() {
        assertFalse(
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = false, madeProgress = false, endedOnBound = false, isStopped = false),
        )
    }

    @Test
    fun `work remaining, no progress, and isStopped does not re-chain`() {
        assertFalse(
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = true, madeProgress = false, endedOnBound = false, isStopped = true),
        )
    }

    @Test
    fun `no work remaining, progress made, and isStopped does not re-chain`() {
        assertFalse(
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = false, madeProgress = true, endedOnBound = false, isStopped = true),
        )
    }

    // =========================================================================
    // Wake-storm guard — the Veritas Wave 1 fixup [P0] itself.
    // =========================================================================

    @Test
    fun `zero progress (halted at the very first governor check) does NOT re-chain — the wake-storm guard`() {
        // Rite of the Abiding Measure: the re-chain rule is unchanged (I-AM-5). A heat or examination halt with no
        // progress no longer ends at the periodic anchor either: it is answered by WorkManager's own capped retry
        // (BackfillRetryDecision; BackfillRetryDecisionTest proves the two are exclusive). The other no-progress
        // halts (not charging, Battery Saver, low battery) still wait for the anchor's constraints.
        // The exact scenario the fixup closes: the device is off-charger for
        // the entire window, the governor halts before any track is claimed,
        // workRemaining is true (the ordered list is nonempty and untouched),
        // but madeProgress is false. Re-chaining here would produce an
        // unconstrained wake-and-immediately-halt loop every
        // RECHAIN_DELAY_SECONDS, forever, off-charger.
        assertFalse(
            "zero progress must never re-chain, regardless of workRemaining — this is " +
                "the exact wake-storm scenario (device off-charger the whole window, " +
                "governor halts at the first check) — re-chaining here would wake the " +
                "device every RECHAIN_DELAY_SECONDS forever with no possibility of " +
                "progress until the device's own condition changes",
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = true, madeProgress = false, endedOnBound = false, isStopped = false),
        )
    }

    @Test
    fun `some progress before the window closed mid-pass DOES re-chain — the legitimate case`() {
        // Distinguishes the wake-storm case from the case the cure is
        // actually FOR: some tracks were measured, then the window closed
        // (charger unplugged mid-pass, thermal ceiling engaged after
        // progress) — more wall-time in THIS window reclaims real
        // convergence, so re-chaining is correct here.
        assertTrue(
            "progress WAS made this pass before the window closed — re-chaining is " +
                "the whole point of this cure in this scenario",
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining = true, madeProgress = true, endedOnBound = false, isStopped = false),
        )
    }

    @Test
    fun `a cadence of persistent zero-progress passes produces NO continuation across repeated calls`() {
        // (Re-chain only: a no-progress heat halt is retried by WorkManager under a cap, not re-chained.)
        // Simulates several consecutive doWork invocations (e.g. the periodic
        // anchor firing night after night) where the device never becomes
        // charging/idle — every single pass reports zero progress. Not one
        // of them may trigger a re-chain; the wake-storm guard must hold
        // across an arbitrary number of repeated evaluations, not just once.
        repeat(10) { attempt ->
            assertFalse(
                "attempt $attempt: a persistent-halt pass (zero progress) must never " +
                    "produce a continuation, no matter how many times this is evaluated",
                BackfillReChainDecision.shouldReChainAfterPass(workRemaining = true, madeProgress = false, endedOnBound = false, isStopped = false),
            )
        }
    }

    // TA1: reads RECHAIN_DELAY_SECONDS, the gap kept after a halt; asserts it is positive, under an hour, and (hand-written) 60.
    // TA2: a heat or power stop is never answered by an immediate re-enqueue into the same stop: the listener's phone waits its
    //      minute. (Only a pass that ended on its time bound re-chains with no gap; the tests below pin that.)
    // TA3: L8 (the 60-second gap stands after a halt); Unbidden Level Wave 1 (a within-window re-arm, far inside the 12 h anchor).
    @Test
    fun `RECHAIN_DELAY_SECONDS, the gap kept after a halt, is a short, non-zero, sub-period delay`() {
        assertTrue(
            "the gap after a halt is positive (a halt is never answered by an immediate re-enqueue; only a bound end has no gap)",
            BackfillReChainDecision.RECHAIN_DELAY_SECONDS > 0L,
        )
        assertEquals("the gap after a halt, in seconds", 60L, BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
        // Sanity bound: must be far shorter than the periodic anchor's own
        // 12h period — this is a within-window re-arm, not a substitute
        // period. (12h = 43_200s; require at least two orders of magnitude
        // headroom so the continuation cannot itself drift toward the next
        // periodic tick.)
        assertTrue(
            "the re-chain delay must be far shorter than the 12h periodic anchor",
            BackfillReChainDecision.RECHAIN_DELAY_SECONDS < 3_600L,
        )
    }

    // =========================================================================
    // Rite of the Abiding Measure G2 (as amended by the Regent's "So ruled"): how a pass ended, and the gap that follows.
    // A pass that ended on its bound with work remaining ALWAYS leaves a successor, even when a worker also halted.
    // =========================================================================

    private val bound = BackfillWorkerEnd.Bound
    private val exhausted = BackfillWorkerEnd.Exhausted
    private val storeDead = BackfillWorkerEnd.StoreDead
    private val heat = BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.THERMAL_CEILING)
    private val examination = BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT)
    private val power = BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.NOT_CHARGING)

    /**
     * ADAPTATION POINT: the one place this file calls the gap decision. The gap is zero only for a bound end that made progress
     * with no worker halted; every other re-chain keeps 60 s.
     */
    private fun gap(ends: List<BackfillWorkerEnd>, endedOnBound: Boolean, madeProgress: Boolean): Long =
        BackfillReChainDecision.reChainDelaySeconds(endedOnBound, madeProgress, ends.any { it is BackfillWorkerEnd.Halted })

    // TA1: shouldReChainAfterPass over all sixteen (workRemaining, madeProgress, endedOnBound, isStopped) rows, expected values
    //      hand-written; asserts exactly three rows are true: work remaining, not stopped, and either progress (with or without
    //      the bound) or a bound end without progress.
    // TA2: a pass that measured something continues; a pass that ran its five minutes without measuring (it slept through them)
    //      still leaves a successor; a pass that did nothing and did not run its five minutes leaves none, so a phone is never
    //      woken in a loop of empty requests; a stopped pass leaves none.
    // TA3: L8 as amended; I-AM-12 as amended; I-AM-5 (the rule for a pass that did not end on the bound is unchanged).
    @Test
    fun `shouldReChainAfterPass is true on exactly the three right rows of sixteen`() {
        // (workRemaining, madeProgress, endedOnBound, isStopped) -> expected
        val table = listOf(
            listOf(false, false, false, false) to false,
            listOf(false, false, false, true) to false,
            listOf(false, false, true, false) to false,
            listOf(false, false, true, true) to false,
            listOf(false, true, false, false) to false,
            listOf(false, true, false, true) to false,
            listOf(false, true, true, false) to false,
            listOf(false, true, true, true) to false,
            listOf(true, false, false, false) to false,
            listOf(true, false, false, true) to false,
            listOf(true, false, true, false) to true,
            listOf(true, false, true, true) to false,
            listOf(true, true, false, false) to true,
            listOf(true, true, false, true) to false,
            listOf(true, true, true, false) to true,
            listOf(true, true, true, true) to false,
        )
        assertEquals("every row once", 16, table.map { it.first }.toSet().size)
        for ((row, expected) in table) {
            assertEquals(
                "remaining=${row[0]} progress=${row[1]} bound=${row[2]} stopped=${row[3]}",
                expected,
                BackfillReChainDecision.shouldReChainAfterPass(row[0], row[1], row[2], row[3]),
            )
        }
        assertEquals(3, table.count { it.second })
    }

    // TA1: the gap decision over all eight (endedOnBound, madeProgress, a worker halted) rows, hand-written; asserts 0 for exactly one
    //      row, a bound end with progress and no worker halted, and 60 for the other seven.
    // TA2: a phone whose pass ran its five minutes, measured, and met no halt continues at once; one that also met heat or an
    //      unplugged charger, or measured nothing, waits its minute, so a stop never earns an instant successor.
    // TA3: L8 as amended ("zero only when ended on the bound and made progress and no worker halted"); I-AM-15 as amended.
    @Test
    fun `the gap is none only for a bound end with progress and no halted worker`() {
        // (endedOnBound, madeProgress, aWorkerHalted) -> seconds
        val table = listOf(
            Triple(true, true, false) to 0L,
            Triple(true, true, true) to 60L,
            Triple(true, false, false) to 60L,
            Triple(true, false, true) to 60L,
            Triple(false, true, false) to 60L,
            Triple(false, true, true) to 60L,
            Triple(false, false, false) to 60L,
            Triple(false, false, true) to 60L,
        )
        for ((row, expected) in table) {
            val ends: List<BackfillWorkerEnd> = if (row.third) listOf(heat) else listOf(exhausted)
            assertEquals("bound=${row.first} progress=${row.second} halted=${row.third}", expected, gap(ends, row.first, row.second))
        }
    }

    // TA1: endedOnBound(ends, workRemaining) over hand-written worker-end lists; asserts that with work remaining it is true exactly
    //      when some worker ended on the bound (a halted worker does NOT exclude it), and that with no work remaining it is false
    //      for every list.
    // TA2: a pass that ran its five minutes while another worker met heat or an unplugged charger is still a pass that ran its five
    //      minutes, so it leaves a successor; a pass that finished the whole library as the five minutes ran out leaves none.
    // TA3: the Regent's ruling "So ruled" (a pass ending on its bound with work remaining always leaves a successor); I-AM-17.
    @Test
    fun `endedOnBound is true for any bound worker when work remains`() {
        val table = listOf(
            Triple("all bound", listOf(bound, bound), true),
            Triple("one bound", listOf(bound), true),
            Triple("bound and exhausted", listOf(bound, exhausted), true),
            Triple("bound and store-dead", listOf(bound, storeDead), true),
            Triple("bound and heat", listOf(bound, heat), true),
            Triple("bound and examination", listOf(bound, examination), true),
            Triple("bound and power", listOf(bound, power), true),
            Triple("heat, bound, exhausted", listOf(heat, bound, exhausted), true),
            Triple("all exhausted", listOf(exhausted, exhausted), false),
            Triple("store-dead alone", listOf(storeDead), false),
            Triple("heat alone", listOf(heat), false),
            Triple("heat and power", listOf(heat, power), false),
            Triple("empty", emptyList<BackfillWorkerEnd>(), false),
        )
        for ((name, ends, whenRemaining) in table) {
            assertEquals("$name, work remaining", whenRemaining, BackfillReChainDecision.endedOnBound(ends, workRemaining = true))
            assertFalse("$name, nothing remaining", BackfillReChainDecision.endedOnBound(ends, workRemaining = false))
        }
    }

    // TA1: the bound itself; asserts PASS_BOUND_MS is five minutes (300,000 ms), hand-written.
    // TA2: a pass stops starting tracks five minutes in, leaving five of the ten minutes after which Android tallies a job.
    // TA3: L7; campaign section 3 (the ten-minute tally).
    @Test
    fun `the pass bound is five minutes`() {
        assertEquals(300_000L, BackfillReChainDecision.PASS_BOUND_MS)
    }

    // TA1: reads the pass bound and the production retry backoff for the last failure a track can have before it is parked
    //      (backoffDurationMs of the park threshold less one); asserts the bound is longer.
    // TA2: a pass whose only work is a track waiting out its retry backoff and which ends on the bound finds that track eligible
    //      at the successor's start, so the chain makes progress on it instead of spinning on a track that is never ready.
    // TA3: L8 (the no-progress successor); Released Measure G1.1 (the parking cadence); I-AM-15.
    @Test
    fun `the pass bound is longer than the longest retry backoff a deferral can wait`() {
        val longestBeforePark = LoudnessRetryBackoff.backoffDurationMs(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD - 1)
        assertTrue(
            "bound ${BackfillReChainDecision.PASS_BOUND_MS} ms vs longest backoff before parking $longestBeforePark ms",
            BackfillReChainDecision.PASS_BOUND_MS > longestBeforePark,
        )
    }

    private data class Fold(val retries: Boolean, val reChains: Boolean, val gapSeconds: Long?)

    private class FoldCase(val name: String, val ends: List<BackfillWorkerEnd>, val progress: Boolean, val expected: Fold)

    /** What doWork composes from a pass's worker ends: the retry first; else the re-chain rule; the gap inside the re-chain. */
    private fun fold(ends: List<BackfillWorkerEnd>, workRemaining: Boolean, madeProgress: Boolean, isStopped: Boolean = false): Fold {
        val retryableHalt = BackfillRetryDecision.isRetryableHalt(ends)
        val endedOnBound = BackfillReChainDecision.endedOnBound(ends, workRemaining)
        val retries = BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, madeProgress)
        val reChains = !retries && BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)
        return Fold(retries, reChains, if (reChains) gap(ends, endedOnBound, madeProgress) else null)
    }

    // TA1: for fifteen worker-end lists with work remaining and not stopped, runs the real retry, re-chain and gap decisions; asserts
    //      the (retry, re-chain, gap) triple against hand-written values: all bound with progress (re-chain, 0); bound alone and
    //      all bound without progress (re-chain, 60); bound + heat, bound + examination and bound + power, each with and without
    //      progress (re-chain, 60: NOT zero, and no retry); all heat without progress (retry, no re-chain); all heat with progress
    //      (re-chain, 60); bound + exhausted (0 with progress, 60 without); all exhausted without progress (nothing); and for the
    //      bound + heat list with no work remaining, with isStopped, both: nothing.
    // TA2: a phone that measured for five minutes and met no stop continues at once; one that ran its five minutes and also met heat,
    //      an examination or an unplugged charger waits its minute, whether or not it measured, and is never also retried; one that
    //      met heat before doing anything and ran no bound is retried by the system; a finished or stopped pass leaves nothing.
    // TA3: the Regent's ruling "So ruled"; I-AM-12 as amended, I-AM-13, I-AM-14, I-AM-15 as amended, I-AM-17; L8 as amended.
    @Test
    fun `the mixed endings fold into the right retry, re-chain and gap`() {
        val cases = listOf(
            FoldCase("all bound, progress", listOf(bound, bound), true, Fold(false, true, 0L)),
            FoldCase("all bound, no progress", listOf(bound, bound), false, Fold(false, true, 60L)),
            FoldCase("bound alone, no progress", listOf(bound), false, Fold(false, true, 60L)),
            FoldCase("bound + heat, no progress", listOf(bound, heat), false, Fold(false, true, 60L)),
            FoldCase("bound + heat, progress", listOf(bound, heat), true, Fold(false, true, 60L)),
            FoldCase("bound + examination, no progress", listOf(bound, examination), false, Fold(false, true, 60L)),
            FoldCase("bound + examination, progress", listOf(bound, examination), true, Fold(false, true, 60L)),
            FoldCase("bound + power halt, no progress", listOf(bound, power), false, Fold(false, true, 60L)),
            FoldCase("bound + power halt, progress", listOf(bound, power), true, Fold(false, true, 60L)),
            FoldCase("all heat, no progress", listOf(heat, heat), false, Fold(true, false, null)),
            FoldCase("all heat, progress", listOf(heat, heat), true, Fold(false, true, 60L)),
            FoldCase("bound + exhausted, progress", listOf(bound, exhausted), true, Fold(false, true, 0L)),
            FoldCase("bound + exhausted, no progress", listOf(bound, exhausted), false, Fold(false, true, 60L)),
            FoldCase("bound + store-dead, no progress", listOf(bound, storeDead), false, Fold(false, true, 60L)),
            FoldCase("all exhausted, no progress", listOf(exhausted, exhausted), false, Fold(false, false, null)),
        )
        for (c in cases) {
            assertEquals(c.name, c.expected, fold(c.ends, workRemaining = true, madeProgress = c.progress))
        }
        // The bound fell as the last track finished (nothing remains): not a bound end, no successor, whatever else ended.
        val nothing = Fold(false, false, null)
        for (ends in listOf(listOf(bound, bound), listOf(bound, heat), listOf(bound, power))) {
            for (progress in listOf(true, false)) {
                assertEquals("$ends progress=$progress, nothing remaining", nothing, fold(ends, workRemaining = false, madeProgress = progress))
                assertEquals("$ends progress=$progress, stopped", nothing, fold(ends, workRemaining = true, madeProgress = progress, isStopped = true))
            }
        }
    }

    // TA1: over every worker-end list of up to two workers drawn from the six endings (plus the empty list), both progress values
    //      and both work-remaining values, runs the composed decision; asserts: a zero gap implies some bound, NO halted worker,
    //      progress, work remaining and no retry; a re-chain that made no progress implies some bound worker (halted workers
    //      allowed) with work remaining and a gap of exactly 60 (no storm: it needs a bound worker); every other gap is 60; every
    //      bound end with work remaining re-chains and is never retried (gap 0 only if progress and no halted worker, else 60);
    //      and isStopped never re-chains.
    // TA2: an empty request can only follow five minutes of elapsed time (the bound) and waits a minute, so the phone is never woken
    //      in a fast loop; a zero-gap successor follows measured work with no stop in it.
    // TA3: I-AM-15 as amended; I-AM-12 as amended; I-AM-17; the wake-storm guard (Released Measure I10) as amended by L8.
    @Test
    fun `the gap is zero only without a halt and no re-chain without progress lacks a bound`() {
        val kinds = listOf(bound, exhausted, storeDead, heat, examination, power)
        val lists: List<List<BackfillWorkerEnd>> =
            listOf(emptyList<BackfillWorkerEnd>()) + kinds.map { listOf(it) } + kinds.flatMap { a -> kinds.map { b -> listOf(a, b) } }
        var zeroGaps = 0
        var noProgressReChains = 0
        var mixedReChains = 0
        for (ends in lists) for (progress in listOf(true, false)) for (remaining in listOf(true, false)) {
            val label = "$ends progress=$progress remaining=$remaining"
            val result = fold(ends, workRemaining = remaining, madeProgress = progress)
            val hasBound = ends.any { it === bound }
            val hasHalt = ends.any { it is BackfillWorkerEnd.Halted }
            val boundEnd = hasBound && remaining
            when (result.gapSeconds) {
                0L -> {
                    zeroGaps++
                    assertTrue("$label: zero gap needs a bound end", boundEnd)
                    assertFalse("$label: zero gap needs no halted worker", hasHalt)
                    assertTrue("$label: zero gap needs progress", progress)
                    assertFalse("$label: zero gap is never a retry", result.retries)
                }
                null -> assertFalse("$label: no gap means no re-chain", result.reChains)
                else -> assertEquals("$label: every other re-chain keeps the sixty-second gap", 60L, result.gapSeconds)
            }
            if (result.reChains && !progress) {
                noProgressReChains++
                assertTrue("$label: a re-chain without progress needs a bound end (no storm)", boundEnd)
                assertEquals("$label: and waits sixty seconds", 60L, result.gapSeconds)
            }
            if (result.reChains) assertTrue("$label: a re-chain needs work remaining", remaining)
            if (boundEnd) {
                assertFalse("$label: a bound end is never retried", result.retries)
                assertTrue("$label: a bound end with work remaining re-chains", result.reChains)
                assertEquals("$label: gap by progress and halts", if (progress && !hasHalt) 0L else 60L, result.gapSeconds)
                if (hasHalt) mixedReChains++
            }
            assertFalse("$label: a stopped pass never re-chains", fold(ends, remaining, progress, isStopped = true).reChains)
        }
        assertTrue("the zero gap is reachable", zeroGaps > 0)
        assertTrue("the no-progress successor is reachable", noProgressReChains > 0)
        assertTrue("the mixed bound-and-halt successor is reachable", mixedReChains > 0)
    }
}
