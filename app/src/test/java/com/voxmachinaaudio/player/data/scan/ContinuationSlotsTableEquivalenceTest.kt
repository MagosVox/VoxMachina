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

package com.voxmachinaaudio.player.data.scan

import com.voxmachinaaudio.player.data.loudness.scan.BackfillReChainDecision
import com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Table-equivalence proof — Enrichment Scheduling Redesign (design note
 * `design_enrichment_scheduling_mirror_backfill.md`, §1: "Guard the re-route
 * with a pure-function TABLE-EQUIVALENCE unit test proving extracted ==
 * current inline logic — trivial; bounds regression").
 *
 * [BackfillWorkerInitializer.nextContinuationSlot]/[BackfillReChainDecision.RECHAIN_DELAY_SECONDS]
 * were re-pointed to delegate to this package's [ContinuationSlots]/
 * [ReChainDecision] kernel objects (the anti-drift extraction this redesign
 * exists for). This suite proves the delegation is bit-identical to the
 * kernel across every input the pre-extraction inline logic was ever
 * evaluated against: [nextContinuationSlot] over null/SLOT_A/SLOT_B/an
 * unrecognized marker (the re-chain truth table is carried by BackfillReChainDecisionTest;
 * the kernel re-chain function was deleted as dead code). A future edit to either delegator that
 * silently diverges from the kernel (reintroducing the exact copy-drift this
 * redesign closes) fails this suite immediately.
 */
class ContinuationSlotsTableEquivalenceTest {

    // =========================================================================
    // nextContinuationSlot — BackfillWorkerInitializer's delegator vs. the
    // kernel, across every input the pre-extraction inline `when` handled.
    // =========================================================================

    @Test
    fun `nextContinuationSlot is bit-identical between BackfillWorkerInitializer and the kernel across null, SLOT_A, SLOT_B, and an unrecognized marker`() {
        val inputs = listOf(null, ContinuationSlots.SLOT_A, ContinuationSlots.SLOT_B, "some-corrupted-value")
        for (input in inputs) {
            assertEquals(
                "nextContinuationSlot($input) must agree between BackfillWorkerInitializer's " +
                    "delegator and ContinuationSlots itself — any divergence here is exactly " +
                    "the copy-drift this kernel extraction exists to close",
                ContinuationSlots.nextContinuationSlot(input),
                BackfillWorkerInitializer.nextContinuationSlot(input),
            )
        }
    }

    @Test
    fun `SLOT_A and SLOT_B marker constants are bit-identical between BackfillWorkerInitializer and the kernel`() {
        assertEquals(ContinuationSlots.SLOT_A, BackfillWorkerInitializer.SLOT_A)
        assertEquals(ContinuationSlots.SLOT_B, BackfillWorkerInitializer.SLOT_B)
    }

    @Test
    fun `continuationWorkNameForSlot resolves through the kernel's workNameForSlot for both markers`() {
        val names = ContinuationSlots.WorkNamePair(
            slotA = BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A,
            slotB = BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B,
        )
        assertEquals(
            ContinuationSlots.workNameForSlot(ContinuationSlots.SLOT_A, names),
            BackfillWorkerInitializer.continuationWorkNameForSlot(ContinuationSlots.SLOT_A),
        )
        assertEquals(
            ContinuationSlots.workNameForSlot(ContinuationSlots.SLOT_B, names),
            BackfillWorkerInitializer.continuationWorkNameForSlot(ContinuationSlots.SLOT_B),
        )
    }

    @Test
    fun `RECHAIN_DELAY_SECONDS is bit-identical between BackfillReChainDecision and the kernel`() {
        assertEquals(ReChainDecision.RECHAIN_DELAY_SECONDS, BackfillReChainDecision.RECHAIN_DELAY_SECONDS)
    }
}
