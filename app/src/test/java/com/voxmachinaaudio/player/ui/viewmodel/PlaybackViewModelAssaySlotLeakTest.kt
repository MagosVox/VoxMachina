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

import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * INV-15 slot-leak EXCEPTION-INJECTION proof — Rite of the Unbidden Level,
 * Gate 5. `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.4,
 * §13 G5. Veritas [P0] fixup.
 *
 * **The bug this closes.** [PlaybackViewModel.runAssayDecodeAndHarvest] (the
 * assay decode thread's extracted body — see that function's own KDoc)
 * previously called [LoudnessDecodeBroker.assayFinished] as the first
 * statement AFTER the decode call returned. An uncaught throw from the
 * decode call meant that statement was never reached — the broker's
 * assay-in-flight slot leaked FOREVER, and since
 * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.decide]
 * halts ALL speculative acquisition while [LoudnessDecodeBroker.assayInFlight]
 * is true (§6.4), a single uncaught assay-decode exception silently stopped
 * the ENTIRE scanner/backfill pipeline — self-healing only if and when
 * another assay was ever summoned.
 *
 * **This suite calls the REAL production method directly** —
 * [PlaybackViewModel.runAssayDecodeAndHarvest] is `internal` specifically
 * for this test seam (that function's own KDoc) — with a throwing `decode`
 * lambda, on THIS test's calling thread (no background [Thread] needed; the
 * function itself has no thread-affinity requirement). This is a stronger
 * proof than a hand-mirrored mock: it is the actual code path
 * [PlaybackViewModel.triggerAssay] runs, not a shape-alike duplicate.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelAssaySlotLeakTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `an exception thrown by decode() still releases the broker's assay-in-flight slot`() {
        val vm = PlaybackViewModel()
        val broker = LoudnessDecodeBroker.shared
        val token = broker.assayStarted(songId = 999L)
        assertTrue("precondition: the slot must be held before the throwing decode runs", broker.assayInFlight)

        try {
            var thrown = false
            try {
                vm.runAssayDecodeAndHarvest(
                    decode = { throw RuntimeException("simulated decode failure") },
                    assayToken = token,
                    nextGen = 1L,
                    songId = 999L,
                    acquisitionIsEnabled = false,
                )
            } catch (e: RuntimeException) {
                thrown = true
            }

            assertTrue("the function must propagate the exception, not swallow it (KDoc: 'propagates, never swallows')", thrown)
            assertFalse(
                "INV-15: the broker's assay-in-flight slot must be released even though decode() threw — " +
                    "this is the exact leak the try/finally cures",
                broker.assayInFlight,
            )
        } finally {
            // Defensive cleanup in case the assertion above fails and leaves
            // the shared broker's slot held for a later test in this suite
            // or another suite sharing the process-wide singleton.
            if (broker.assayInFlight) broker.assayFinished(token)
        }
    }

    @Test
    fun `a normal (non-throwing) decode still releases the slot exactly as before — no regression`() {
        val vm = PlaybackViewModel()
        val broker = LoudnessDecodeBroker.shared
        val token = broker.assayStarted(songId = 998L)

        vm.runAssayDecodeAndHarvest(
            decode = { null }, // cancelled/no-result decode — the pre-existing null path
            assayToken = token,
            nextGen = 1L,
            songId = 998L,
            acquisitionIsEnabled = false,
        )

        assertFalse("the ordinary (non-exceptional) completion path must still release the slot", broker.assayInFlight)
    }

    @Test
    fun `a null assayToken (unconsented listener) never touches the broker at all, even on a throw`() {
        val broker = LoudnessDecodeBroker.shared
        val vm = PlaybackViewModel()
        val wasInFlightBefore = broker.assayInFlight

        var thrown = false
        try {
            vm.runAssayDecodeAndHarvest(
                decode = { throw RuntimeException("simulated decode failure") },
                assayToken = null,
                nextGen = 1L,
                songId = 997L,
                acquisitionIsEnabled = false,
            )
        } catch (e: RuntimeException) {
            thrown = true
        }

        assertTrue(thrown)
        assertEqualsBoolean(wasInFlightBefore, broker.assayInFlight)
    }

    private fun assertEqualsBoolean(expected: Boolean, actual: Boolean) {
        org.junit.Assert.assertEquals(expected, actual)
    }
}
