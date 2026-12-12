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

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionGate
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionReadout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Basshead's Coda G3, the tab itself under Robolectric: the line that names the highs is shown in the existing line slot, and the tab holds exactly one toggle and one slider.
 *
 * TA1 (what tested): composes [BenedictionSubSection] (the nearest existing Compose test's call, `BenedictionSubSectionComposeTest`) with a readout whose heard line is the
 *   with-the-term sentence; asserts that exact text is displayed once, that exactly one node is toggleable and exactly one carries range info (the slider), and that the text
 *   of the line is not duplicated into a second node (no second row for the figure).
 * TA2 (user-observable): a listener opening the BassPrint tab reads the highs figure in the one line they already read, and finds the same single switch and single slider as before; nothing new to operate.
 * TA3 (semantics): the campaign's F7, "Existing row and line" (no second row, no new control); Geometric Canon's one-line-per-statement discipline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BenedictionUpperLiftTabComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private val line = "Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22125.6 dB."

    @Test
    fun `the line with the highs figure shows once and the tab keeps one switch and one slider`() {
        rule.setContent {
            BenedictionSubSection(
                enabled = true, notch = 7, isBitPerfect = false, readout = BenedictionReadout(heardLine = line, applying = false),
                coverage = LoudnessCoverageWitness.Snapshot(totalTracks = 100, measuredTracks = 100, unreadableTracks = 0, staleLowBandTracks = 30, lowBandReadyTracks = 70),
                consentAcknowledged = true, measurementEnabled = true, acquisitionStatus = null, backfillRunning = false,
                onSetEnabled = { }, onSetNotch = { }, onOpenLoudnessManagement = { },
                giveBackCanFlow = true, onOpenNormalizationSettings = { }, dspMutationEnabled = true, gate = BenedictionGate.OPEN,
            )
        }
        rule.onNodeWithText(line).assertExists()
        assertEquals("the figure rides in the one line", 1, rule.onAllNodes(SemanticsMatcher("shows the highs figure") { n ->
            n.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains("highs up to +3.4 dB") } == true
        }).fetchSemanticsNodes().size)
        assertEquals("one switch", 1, rule.onAllNodes(isToggleable()).fetchSemanticsNodes().size)
        assertEquals("one slider", 1, rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).fetchSemanticsNodes().size)
    }
}
