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

import androidx.work.Configuration
import androidx.work.WorkManager
import com.voxmachinaaudio.player.data.WorkManagerTeardown
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [BackfillWorkerInitializer.scheduleContinuation] — Rite of the Unbidden
 * Level, Remediation Wave 1 [P1] cure ("WorkManager envelope re-shape").
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.2, §16.
 *
 * **No `androidx.work:work-testing` dependency exists in this codebase**
 * (confirmed — [BackfillWorkerCompositionTest]'s own KDoc documents the same
 * constraint, and [BackfillWorkerInitializerFullSpeedTest]'s KDoc documents
 * the genuine Robolectric cross-thread SQLite defect a live
 * `getWorkInfosForUniqueWork(...).get()` query hits), so this suite proves
 * the NO-THROW-under-real-WorkManager-enqueue property only — the same
 * ceiling [LoudnessAcquisitionControllerTest] already accepts for
 * `scheduleBackfill`/`cancelBackfill`. [BackfillReChainDecisionTest] covers
 * the decision LOGIC (when to call this) independently, with zero
 * WorkManager dependency.
 *
 * **Manual [WorkManager.initialize] in [setUp]** — same documented escape
 * hatch [LoudnessAcquisitionControllerTest] uses (Robolectric does not
 * auto-run the manifest's `WorkManagerInitializer` `ContentProvider` in this
 * project's test configuration).
 *
 * **Rotating-slot cure (debugger-diagnosed self-cancelling-continuation
 * fault) — [CONTINUATION_WORK_NAME_A]/[CONTINUATION_WORK_NAME_B]**
 * ([BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A]'s own KDoc, "The
 * cure" section) replaces the original single `CONTINUATION_WORK_NAME`.
 * [scheduleContinuation] now requires an explicit `currentSlot` — every call
 * below passes `currentSlot = null` (the "not itself a continuation" case,
 * e.g. a bare `doWork` running under the periodic anchor), which resolves to
 * always targeting [BackfillWorkerInitializer.SLOT_A] — [BackfillWorkerInitializer.nextContinuationSlot]'s
 * own default. [BackfillWorkerInitializer.nextContinuationSlot] itself is
 * covered directly, with zero WorkManager dependency, by this file's own
 * "slot-alternation helper" section below.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillWorkerInitializerContinuationTest {

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        if (!isWorkManagerInitialized(context)) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
    }

    private fun isWorkManagerInitialized(context: android.content.Context): Boolean = try {
        WorkManager.getInstance(context)
        true
    } catch (_: IllegalStateException) {
        false
    }

    @After
    fun tearDown() {
        try {
            val context = RuntimeEnvironment.getApplication()
            WorkManager.getInstance(context).cancelUniqueWork(BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A)
            WorkManager.getInstance(context).cancelUniqueWork(BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B)
        } finally {
            WorkManagerTeardown.tearDown()
        }
    }

    // TA1: calls scheduleContinuation with the explicit 60-second halt gap under a real WorkManager; asserts ONLY that the enqueue does
    //      not throw (the enqueued request cannot be queried under Robolectric, the documented defect in
    //      BackfillWorkerInitializerFullSpeedTest, so nothing is asserted here about its delay, slot or constraints; the delay is
    //      pinned in AbidingMeasureWiringPinsTest).
    // TA2: a worker that re-chains after a halt hands over to the next slot without crashing, so the listener's measurement carries on.
    // TA3: L8 (the gap is passed in, 60 s after a halt); the rotating-slot rule itself is carried by the nextContinuationSlot tests below and the source pins in AbidingMeasureWiringPinsTest, not by this no-throw test.
    @Test
    fun `scheduleContinuation with no current slot enqueues without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        // Must not throw — the real production call BackfillWorker.doWork makes
        // when BackfillReChainDecision.shouldReChainAfterPass returns true.
        BackfillWorkerInitializer.scheduleContinuation(context, currentSlot = null, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
    }

    // TA1: calls scheduleContinuation with the explicit 60-second halt gap under a real WorkManager; asserts ONLY that the enqueue does
    //      not throw (the enqueued request cannot be queried under Robolectric, the documented defect in
    //      BackfillWorkerInitializerFullSpeedTest, so nothing is asserted here about its delay, slot or constraints; the delay is
    //      pinned in AbidingMeasureWiringPinsTest).
    // TA2: a worker that re-chains after a halt hands over to the next slot without crashing, so the listener's measurement carries on.
    // TA3: L8 (the gap is passed in, 60 s after a halt); the rotating-slot rule itself is carried by the nextContinuationSlot tests below and the source pins in AbidingMeasureWiringPinsTest, not by this no-throw test.
    @Test
    fun `scheduleContinuation twice in a row from the same slot does not throw`() {
        val context = RuntimeEnvironment.getApplication()
        // A second continuation enqueued while the first is still pending
        // (e.g. a rapid succession of governor re-checks) must REPLACE, not
        // throw or stack duplicate unique-name requests. Both calls pass the
        // SAME currentSlot=null here — mirrors two DIFFERENT non-continuation
        // passes (e.g. two periodic-anchor ticks), both resolving to SLOT_A.
        BackfillWorkerInitializer.scheduleContinuation(context, currentSlot = null, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
        BackfillWorkerInitializer.scheduleContinuation(context, currentSlot = null, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
    }

    // TA1: calls scheduleContinuation with the explicit 60-second halt gap under a real WorkManager; asserts ONLY that the enqueue does
    //      not throw (the enqueued request cannot be queried under Robolectric, the documented defect in
    //      BackfillWorkerInitializerFullSpeedTest, so nothing is asserted here about its delay, slot or constraints; the delay is
    //      pinned in AbidingMeasureWiringPinsTest).
    // TA2: a worker that re-chains after a halt hands over to the next slot without crashing, so the listener's measurement carries on.
    // TA3: L8 (the gap is passed in, 60 s after a halt); the rotating-slot rule itself is carried by the nextContinuationSlot tests below and the source pins in AbidingMeasureWiringPinsTest, not by this no-throw test.
    @Test
    fun `scheduleContinuation called from SLOT_A enqueues without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        // The exact scenario the debugger diagnosed: a worker itself running
        // under SLOT_A self-rechaining must target SLOT_B, never SLOT_A again
        // — a same-slot REPLACE is the self-cancelling-continuation defect
        // this rotating pair exists to close.
        BackfillWorkerInitializer.scheduleContinuation(context, currentSlot = BackfillWorkerInitializer.SLOT_A, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
    }

    // TA1: calls scheduleContinuation with the explicit 60-second halt gap under a real WorkManager; asserts ONLY that the enqueue does
    //      not throw (the enqueued request cannot be queried under Robolectric, the documented defect in
    //      BackfillWorkerInitializerFullSpeedTest, so nothing is asserted here about its delay, slot or constraints; the delay is
    //      pinned in AbidingMeasureWiringPinsTest).
    // TA2: a worker that re-chains after a halt hands over to the next slot without crashing, so the listener's measurement carries on.
    // TA3: L8 (the gap is passed in, 60 s after a halt); the rotating-slot rule itself is carried by the nextContinuationSlot tests below and the source pins in AbidingMeasureWiringPinsTest, not by this no-throw test.
    @Test
    fun `scheduleContinuation called from SLOT_B enqueues without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        BackfillWorkerInitializer.scheduleContinuation(context, currentSlot = BackfillWorkerInitializer.SLOT_B, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
    }

    // TA1: calls scheduleContinuation with the explicit 60-second halt gap under a real WorkManager; asserts ONLY that the enqueue does
    //      not throw (the enqueued request cannot be queried under Robolectric, the documented defect in
    //      BackfillWorkerInitializerFullSpeedTest, so nothing is asserted here about its delay, slot or constraints; the delay is
    //      pinned in AbidingMeasureWiringPinsTest).
    // TA2: a worker that re-chains after a halt hands over to the next slot without crashing, so the listener's measurement carries on.
    // TA3: L8 (the gap is passed in, 60 s after a halt); the continuation carries the pass's own politeness constraints (Veritas Wave 1 fixup), charging and idle in ordinary mode.
    @Test
    fun `scheduleContinuation in ordinary mode enqueues without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        // Explicit ordinary (non-full-speed) constraint set — the continuation
        // must carry the SAME charging+idle constraints the just-run pass
        // ran under (the wake-storm cure's second half: an unconstrained
        // continuation was the FIRST cure's own defect).
        BackfillWorkerInitializer.scheduleContinuation(context, fullSpeed = false, currentSlot = null, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
    }

    // TA1: calls scheduleContinuation with the explicit 60-second halt gap under a real WorkManager; asserts ONLY that the enqueue does
    //      not throw (the enqueued request cannot be queried under Robolectric, the documented defect in
    //      BackfillWorkerInitializerFullSpeedTest, so nothing is asserted here about its delay, slot or constraints; the delay is
    //      pinned in AbidingMeasureWiringPinsTest).
    // TA2: a worker that re-chains after a halt hands over to the next slot without crashing, so the listener's measurement carries on.
    // TA3: L8 (the gap is passed in, 60 s after a halt); the continuation carries the relaxed High-Speed constraint set (campaign Unbidden Level section 9.3).
    @Test
    fun `scheduleContinuation in full-speed mode enqueues without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        BackfillWorkerInitializer.scheduleContinuation(context, fullSpeed = true, currentSlot = null, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
    }

    // TA1: calls scheduleContinuation with a gap of zero (the bound-end path), in both modes and from each slot, under a real
    //      WorkManager; asserts the enqueue does not throw. (That the zero reaches setInitialDelay is a source pin in
    //      AbidingMeasureWiringPinsTest: a live WorkInfo query is unavailable here, see BackfillWorkerInitializerFullSpeedTest.)
    // TA2: a pass that ran its five minutes hands over to the next request at once, without the enqueue failing, so measurement
    //      does not stall at the handover.
    // TA3: L8 (a pass that ended on its bound enqueues a fresh request with no delay); I-AM-12.
    @Test
    fun `scheduleContinuation with a zero gap enqueues with no throw in both modes and from each slot`() {
        val context = RuntimeEnvironment.getApplication()
        for (fullSpeed in listOf(false, true)) {
            for (slot in listOf<String?>(null, BackfillWorkerInitializer.SLOT_A, BackfillWorkerInitializer.SLOT_B)) {
                BackfillWorkerInitializer.scheduleContinuation(context, fullSpeed = fullSpeed, currentSlot = slot, delaySeconds = 0L)
            }
        }
    }

    @Test
    fun `CONTINUATION_WORK_NAME_A and CONTINUATION_WORK_NAME_B are both distinct from the periodic WORK_NAME and from each other`() {
        assertNotEquals(
            "the continuation must use a SEPARATE unique work name from the periodic anchor " +
                "— sharing a name would risk the continuation's ExistingWorkPolicy colliding " +
                "with the periodic request's own ExistingPeriodicWorkPolicy lineage",
            BackfillWorkerInitializer.WORK_NAME,
            BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A,
        )
        assertNotEquals(
            BackfillWorkerInitializer.WORK_NAME,
            BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B,
        )
        assertNotEquals(
            "the two rotating slots must themselves be distinct unique work names — a " +
                "self-rechain's own REPLACE targets the OTHER slot, which only works if the " +
                "two names are genuinely different",
            BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A,
            BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B,
        )
    }

    /**
     * [BackfillWorkerInitializer.kickBackfillNow] — Fabricator fixup (F1,
     * Regent field-caught, 2026-07-07): a prompt, no-delay one-shot BACKFILL
     * pass fired on acquisition-enable/full-speed-enable, so the
     * whole-library pass does not wait for the periodic anchor's ~12h first
     * window. Deliberately enqueued under [BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A]
     * (a kick and a self-rechain continuation are the same one-shot-pass
     * shape; [kickBackfillNow] is never itself called from a running
     * `BackfillWorker`, so it always starts the rotation fresh at SLOT_A) —
     * proven here the same NO-THROW-under-real-WorkManager-enqueue way this
     * suite already proves `scheduleContinuation`.
     */
    @Test
    fun `kickBackfillNow enqueues without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        BackfillWorkerInitializer.kickBackfillNow(context)
    }

    @Test
    fun `kickBackfillNow twice in a row does not throw`() {
        val context = RuntimeEnvironment.getApplication()
        BackfillWorkerInitializer.kickBackfillNow(context)
        BackfillWorkerInitializer.kickBackfillNow(context)
    }

    @Test
    fun `kickBackfillNow in full-speed mode enqueues without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        BackfillWorkerInitializer.kickBackfillNow(context, fullSpeed = true)
    }

    // TA1: calls scheduleContinuation (60-second halt gap, no slot) and then kickBackfillNow (the user's immediate kick, same SLOT_A name,
    //      REPLACE) under a real WorkManager; asserts ONLY that neither call throws (the surviving request cannot be queried under
    //      Robolectric, the documented defect in BackfillWorkerInitializerFullSpeedTest).
    // TA2: a worker that re-chains after a halt hands over to the next slot without crashing, so the listener's measurement carries on.
    // TA3: L8 (the gap is passed in, 60 s after a halt); the single-slot collapse of a pending continuation and a fresh kick (both resolve to SLOT_A, REPLACE).
    @Test
    fun `a continuation followed by a kick enqueue in a row without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        // Exercises the exact collapse this fixup relies on: a pending
        // self-rechain continuation with no currentSlot (SLOT_A) must not
        // survive alongside a fresh kick (also always SLOT_A) as a second
        // concurrent request under the same unique name.
        BackfillWorkerInitializer.scheduleContinuation(context, currentSlot = null, delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
        BackfillWorkerInitializer.kickBackfillNow(context)
    }

    // =========================================================================
    // The slot-alternation helper itself — side-effect-free, no WorkManager
    // dependency (debugger-diagnosed self-cancelling-continuation cure).
    // =========================================================================

    @Test
    fun `nextContinuationSlot(null) resolves to SLOT_A — the hop-1 case`() {
        assertEquals(
            BackfillWorkerInitializer.SLOT_A,
            BackfillWorkerInitializer.nextContinuationSlot(null),
        )
    }

    @Test
    fun `nextContinuationSlot(SLOT_A) resolves to SLOT_B — never the slot it runs under`() {
        assertEquals(
            BackfillWorkerInitializer.SLOT_B,
            BackfillWorkerInitializer.nextContinuationSlot(BackfillWorkerInitializer.SLOT_A),
        )
    }

    @Test
    fun `nextContinuationSlot(SLOT_B) resolves to SLOT_A — alternates forever`() {
        assertEquals(
            BackfillWorkerInitializer.SLOT_A,
            BackfillWorkerInitializer.nextContinuationSlot(BackfillWorkerInitializer.SLOT_B),
        )
    }

    @Test
    fun `an unrecognized slot marker degrades to SLOT_A, never a throw`() {
        assertEquals(
            BackfillWorkerInitializer.SLOT_A,
            BackfillWorkerInitializer.nextContinuationSlot("some-corrupted-value"),
        )
    }

    @Test
    fun `continuationWorkNameForSlot resolves each marker to its own unique work name`() {
        assertEquals(
            BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A,
            BackfillWorkerInitializer.continuationWorkNameForSlot(BackfillWorkerInitializer.SLOT_A),
        )
        assertEquals(
            BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B,
            BackfillWorkerInitializer.continuationWorkNameForSlot(BackfillWorkerInitializer.SLOT_B),
        )
    }
}
