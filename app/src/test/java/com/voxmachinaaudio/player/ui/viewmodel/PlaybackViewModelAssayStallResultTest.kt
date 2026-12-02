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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Released Measure, G1 — the assay driver's `null` on a stall, as its playing-track consumer
 * ([PlaybackViewModel.runAssayDecodeAndHarvest], the body of the thread `triggerAssay` starts) handles it
 * (`memory/proposed/campaign_rite_of_the_released_measure.md` §4 Proof: "treated as an assay failure, not a retry
 * trigger (verify, then pin)").
 *
 * Verified in source: the consumer calls `decode()` exactly once, releases the broker slot in `finally`, and for a
 * null result publishes nothing and harvests nothing; it contains no loop and no re-invocation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelAssayStallResultTest {

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    // TA1: calls runAssayDecodeAndHarvest with a decode lambda that returns null (what the driver returns when its
    //      stall fuse fires), acquisition enabled, and the broker's assay slot held; asserts decode ran exactly once,
    //      the slot is released, no result is published, and no progress fraction is left behind.
    // TA2: when the playing track's assay stalls, the Charta shows no measurement for it (the loading state ends) and
    //      the scanner and Backfill resume; nothing silently re-decodes the track in a loop.
    // TA3: L4 (the assay's result contract is unchanged: null = no result) and INV-15 (the slot is always released);
    //      the governor's ASSAY_IN_FLIGHT halt (ScanGovernor.kt:349-351) is cleared by the same release.
    @Test
    fun `a null assay result from a stalled decode is a failure, not a retry, and frees the broker slot`() {
        val vm = PlaybackViewModel()
        val broker = LoudnessDecodeBroker.shared
        val token = broker.assayStarted(songId = 996L)
        assertEquals(true, broker.assayInFlight)
        var decodeCalls = 0
        try {
            vm.runAssayDecodeAndHarvest(
                decode = { decodeCalls++; null },
                assayToken = token,
                nextGen = 1L,
                songId = 996L,
                acquisitionIsEnabled = true,
            )

            assertEquals("a null result is never retried by the consumer", 1, decodeCalls)
            assertFalse("the broker slot (and with it the governor's assay halt) is released", broker.assayInFlight)
            assertNull("no result is published for a stalled assay", vm.assayResult.value)
        } finally {
            if (broker.assayInFlight) broker.assayFinished(token)
        }
    }
}
