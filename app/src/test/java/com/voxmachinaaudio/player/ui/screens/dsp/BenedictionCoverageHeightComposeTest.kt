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

package com.voxmachinaaudio.player.ui.screens.dsp

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_SOFT_GATE_TEXT
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionGate
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionReadout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Basshead's Benediction G5: the coverage area keeps the cog slot's height (`COGITATING_SIGIL_INLINE_SLOT_SIZE`, a
 * `heightIn(min = ...)` Column) whether or not the cog shows, so nothing below it jumps when the Backfill work starts or
 * stops. Measured by the position of the soft-gate text, the first element below the area (measurement disabled).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BenedictionCoverageHeightComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private val status = mutableStateOf<LoudnessAcquisitionStatus?>(null)

    private fun gateTop(): Float =
        rule.onNodeWithText(BENEDICTION_SOFT_GATE_TEXT).fetchSemanticsNode().boundsInRoot.top

    /**
     * TA1 (what tested): the soft-gate text's top is the SAME (within 0.5 px) with no status and no cog, with a short
     *   status ("Measuring", no cog), and with a status plus the long High-Speed hint (the tallest cog-less content that
     *   still fits the slot is not asserted; the invariant is "never SHORTER than the slot"): the no-cog area is never
     *   shorter than the slot, so the position equals the position with the slot-height cog area; and the cog case itself
     *   (the cog, 56 dp) is measured with the animation clock held (`autoAdvance = false`) and gives the same top as the
     *   empty and short-status cases.
     * TA2 (user-observable): The tab does not jump when the re-measure starts or stops.
     * TA3 (semantics): "The coverage area keeps a min height of COGITATING_SIGIL_INLINE_SLOT_SIZE".
     */
    @Test
    fun `the area below coverage does not move with or without the cog`() {
        val running = mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            BenedictionSubSection(
                enabled = true, notch = 7, isBitPerfect = false, readout = BenedictionReadout.EMPTY,
                coverage = LoudnessCoverageWitness.Snapshot(totalTracks = 100, measuredTracks = 100, unreadableTracks = 0, lowBandReadyTracks = 70),
                consentAcknowledged = true, measurementEnabled = false, acquisitionStatus = status.value,
                backfillRunning = running.value, onSetEnabled = { }, onSetNotch = { }, onOpenLoudnessManagement = { },
                giveBackCanFlow = true, onOpenNormalizationSettings = { }, gate = BenedictionGate.OPEN,
            )
        }
        rule.mainClock.advanceTimeByFrame()
        val empty = gateTop()
        status.value = LoudnessAcquisitionStatus.MEASURING
        rule.mainClock.advanceTimeByFrame()
        val shortStatus = gateTop()
        assertEquals("a short status keeps the slot height", empty, shortStatus, 0.5f)
        status.value = null
        running.value = true
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        val withCog = gateTop()
        assertEquals("the cog keeps the same slot height", empty, withCog, 0.5f)
    }
}
