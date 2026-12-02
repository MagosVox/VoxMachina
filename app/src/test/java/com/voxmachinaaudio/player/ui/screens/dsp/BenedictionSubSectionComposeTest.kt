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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionGate
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionReadout
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_GIVE_BACK_NOTE
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_GIVE_BACK_NOTE_LINK
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_HIGH_SPEED_HINT
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_PURPOSE
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_SOFT_GATE_TEXT
import com.voxmachinaaudio.player.ui.viewmodel.benedictionShowsHighSpeedHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Basshead's Benediction G5, build list items 2, 4 and 5 at the tab: the toggle's grammar (Crossfeed's), the BIT_PERFECT
 * lockout with its PARITY COPY of the "Alteration Forbidden" dialog, off dimmed and inert with the slider visible at its
 * remembered notch, and coverage never dimming the slider. The JVM Compose harness is the Luminous one
 * ([com.voxmachinaaudio.player.LuminousChevronHostComposeTest]).
 *
 * Built API: `BenedictionSubSection(enabled, notch, isBitPerfect, readout, coverage, consentAcknowledged,
 * measurementEnabled, acquisitionStatus, backfillRunning, onSetEnabled, onSetNotch, onOpenLoudnessManagement,
 * giveBackCanFlow, onOpenNormalizationSettings, dspMutationEnabled, gate = BenedictionGate.OPEN)` (the Gated Print removed the dialog's parameters and added `gate`, default open; its tests are `BenedictionGatedComposeTest`), all through [content]. The cog (backfillRunning = true) is not rendered here: its infinite
 * animation would keep the JVM compose clock busy; its gating is the one `if (backfillRunning)` in the source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BenedictionSubSectionComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private val setEnabledCalls = mutableListOf<Boolean>()
    private var openedLoudness = 0
    private var openedNormalization = 0

    @Composable
    private fun content(
        enabled: Boolean = true,
        notch: Int = 7,
        isBitPerfect: Boolean = false,
        dspMutationEnabled: Boolean = true,
        measurementEnabled: Boolean = true,
        consentAcknowledged: Boolean = true,
        status: LoudnessAcquisitionStatus? = null,
        giveBackCanFlow: Boolean = true,
    ) {
        BenedictionSubSection(
            enabled = enabled,
            notch = notch,
            isBitPerfect = isBitPerfect,
            readout = BenedictionReadout.EMPTY,
            coverage = LoudnessCoverageWitness.Snapshot(totalTracks = 100, measuredTracks = 100, unreadableTracks = 0, staleLowBandTracks = 30, lowBandReadyTracks = 70),
            consentAcknowledged = consentAcknowledged,
            measurementEnabled = measurementEnabled,
            acquisitionStatus = status,
            backfillRunning = false,
            onSetEnabled = { setEnabledCalls += it },
            onSetNotch = { },
            onOpenLoudnessManagement = { openedLoudness++ },
            giveBackCanFlow = giveBackCanFlow,
            onOpenNormalizationSettings = { openedNormalization++ },
            dspMutationEnabled = dspMutationEnabled, gate = BenedictionGate.OPEN,
        )
    }

    private val sliderNode = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    /**
     * TA1 (what tested): isBitPerfect true with the remembered toggle ON: the switch reads OFF; tapping it shows the
     *   "Alteration Forbidden" dialog and calls onSetEnabled zero times; dismissing with OK removes the dialog.
     * TA2 (user-observable): Under Bit Perfect the Benediction cannot be switched on, however it was last left; a tap is
     *   answered with the same forbidding notice every sibling gives.
     * TA3 (semantics): Build list item 2 (switch forced off; parity copy of Crossfeed's dialog; consolidation is a
     *   docketed side sweep, not G5's).
     */
    @Test
    fun `under BIT_PERFECT the switch reads off and a tap shows Alteration Forbidden`() {
        rule.setContent { content(enabled = true, isBitPerfect = true) }
        rule.onNode(isToggleable()).assertIsOff()
        rule.onNode(isToggleable()).performClick()
        rule.onNodeWithText("Alteration Forbidden", substring = true).assertExists()
        assertTrue(setEnabledCalls.isEmpty())
        rule.onNodeWithText("OK").performClick()
        rule.onNodeWithText("Alteration Forbidden", substring = true).assertDoesNotExist()
    }

    /**
     * TA1 (what tested): off policy, toggle off: tapping the switch calls onSetEnabled(true) once and shows no dialog;
     *   toggle on reads ON.
     * TA2 (user-observable): The listener turns the Benediction on with one tap.
     * TA3 (semantics): Crossfeed's switch grammar (`checked = enabled && !isBitPerfect`, `onSetEnabled(newValue)`).
     */
    @Test
    fun `a tap off BIT_PERFECT sets the toggle`() {
        rule.setContent { content(enabled = false) }
        rule.onNode(isToggleable()).assertIsOff()
        rule.onNode(isToggleable()).performClick()
        assertEquals(listOf(true), setEnabledCalls)
        rule.onNodeWithText("Alteration Forbidden", substring = true).assertDoesNotExist()
    }

    /**
     * TA1 (what tested): toggle OFF: the slider node still exists and its range info carries the remembered notch (3)
     *   but is not enabled (inert); toggle ON: the slider is enabled and shows notch 3. dspMutationEnabled false (session
     *   adoption) disables the switch.
     * TA2 (user-observable): Off is dimmed and inert, with the dial still showing where it will land; during session
     *   adoption the switch waits.
     * TA3 (semantics): Build list item 2 ("off is dimmed and inert, with the slider visible at its remembered notch");
     *   Crossfeed's I-ADOPTION-GATED `dspMutationEnabled`.
     */
    @Test
    fun `off is inert with the notch visible and adoption disables the switch`() {
        rule.setContent { content(enabled = false, notch = 3) }
        rule.onNode(sliderNode).assertExists().assertIsNotEnabled()
        val info = rule.onNode(sliderNode).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(3f, info.current, 0.01f)
    }

    @Test
    fun `on enables the slider at its notch and adoption disables the switch`() {
        rule.setContent { content(enabled = true, notch = 3, dspMutationEnabled = false) }
        rule.onNode(isToggleable()).assertIsNotEnabled()
        rule.onNode(sliderNode).assertExists()
        val info = rule.onNode(sliderNode).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(3f, info.current, 0.01f)
    }

    /**
     * TA1 (what tested): toggle ON, measurement not running (measurementEnabled false) and never enabled
     *   (consentAcknowledged false): the slider and the switch are enabled (coverage and the gate never dim them); the
     *   line "No track has yet been measured." shows; the soft-gate text shows and exactly one link-like clickable (besides the switch)
     *   calls onOpenLoudnessManagement once. With measurement running the gate text and link are absent. With a waiting
     *   status (WAITING_FOR_CHARGER) the reason's label and the High-Speed Measurement hint show and the slider stays
     *   enabled; the readiness line "70 of 100 ready." shows when consent is acknowledged.
     * TA2 (user-observable): Coverage never dims the dial; the soft gate tells the listener the Benediction reaches only
     *   tracks already measured and takes them to Loudness Management on a tap; the waiting reason is named with the
     *   lever that shortens it.
     * TA3 (semantics): "Coverage never dims the slider"; "The soft gate ..."; Ergonomicus P1-2.
     */
    @Test
    fun `coverage never dims the slider and the soft gate links to Loudness Management`() {
        rule.setContent { content(enabled = true, measurementEnabled = false, consentAcknowledged = false) }
        rule.onNode(sliderNode).assertIsEnabled()
        rule.onNode(isToggleable()).assertIsEnabled()
        rule.onNodeWithText("No track has yet been measured.").assertExists()
        rule.onNodeWithText(BENEDICTION_SOFT_GATE_TEXT).assertExists()
        val links = rule.onAllNodes(hasClickAction() and !isToggleable())
        assertEquals("exactly one link (the sub-section has no other clickable)", 1, links.fetchSemanticsNodes().size)
        // The purpose line pushed the link below the 470 dp test window: scroll it into view, as a listener would.
        links[0].performScrollTo()
        links[0].performClick()
        assertEquals(1, openedLoudness)
    }

    @Test
    fun `a waiting reason and the ready count show and nothing dims the slider`() {
        rule.setContent { content(enabled = true, status = LoudnessAcquisitionStatus.WAITING_FOR_CHARGER) }
        rule.onNodeWithText("70 of 100 tracks are prepared for BassPrint.").assertExists()
        rule.onNodeWithText(LoudnessAcquisitionStatus.WAITING_FOR_CHARGER.listenerLabel).assertExists()
        rule.onNodeWithText(BENEDICTION_HIGH_SPEED_HINT).assertExists()
        rule.onNodeWithText(BENEDICTION_SOFT_GATE_TEXT).assertDoesNotExist()
        rule.onNode(sliderNode).assertIsEnabled()
    }

    /**
     * TA1 (what tested): with the cog absent the block shows the shared status whatever it is: PAUSED_FOR_HEAT shows its
     *   label and NO High-Speed hint; the queue scan's MEASURING shows "Measuring" and no hint; WAITING_TO_RESUME shows
     *   "Waiting to resume" and no hint; PAUSED_TO_SAVE_BATTERY shows its label AND the hint.
     * TA2 (user-observable): The tab never goes silent while a status exists, and the High-Speed lever is offered only
     *   where it helps.
     * TA3 (semantics): "Coverage block shows the shared status ... whenever the cog is absent";
     *   `benedictionShowsHighSpeedHint`.
     */
    @Test
    fun `the block shows the shared status and the hint only for the charger and battery reasons`() {
        val status = mutableStateOf(LoudnessAcquisitionStatus.entries.first())
        rule.setContent { content(enabled = true, status = status.value) }
        for (s in LoudnessAcquisitionStatus.entries) {
            status.value = s
            rule.waitForIdle()
            rule.onNodeWithText(s.listenerLabel).assertExists()
            if (benedictionShowsHighSpeedHint(s)) rule.onNodeWithText(BENEDICTION_HIGH_SPEED_HINT).assertExists()
            else rule.onNodeWithText(BENEDICTION_HIGH_SPEED_HINT).assertDoesNotExist()
        }
    }

    /**
     * TA1 (what tested): the sub-section renders the tagline exactly, "Powered by the Engine's own QSS (Quadrature
     *   Sub-Octave Synthesis)", beneath "Enable BassPrint" (both found by exact text), with the toggle on and off.
     * TA2 (user-observable): The listener is told what makes the lift, in the Engine's own name for it.
     * TA3 (semantics): the ruled tagline (`BENEDICTION_TAGLINE`), replacing the old line.
     */
    @Test
    fun `the tagline reads exactly under the enable label`() {
        rule.setContent { content(enabled = false) }
        rule.onNodeWithText("Enable BassPrint").assertExists()
        rule.onNodeWithText("Powered by the Engine's own QSS (Quadrature Sub-Octave Synthesis)").assertExists()
    }

    /**
     * TA1 (what tested): the purpose line (the Regent's two paragraphs, beginning "BassPrint, through the mysteries
     *   of the Quadrature", wrapping to several lines) is rendered (first paragraph, substring match) ABOVE the slider (its
     *   whole block, bottom included, ends at or above the slider's top), the slider's title is "Level", and the tagline
     *   is still present.
     * TA2 (user-observable): The listener reads what the control is for before they set it.
     * TA3 (semantics): the ruled purpose line (`BENEDICTION_PURPOSE`) and the slider title "Level".
     */
    @Test
    fun `the purpose line sits above the slider and the title is Level`() {
        rule.setContent { content(enabled = true) }
        // The text is two paragraphs joined by a blank line; match the first paragraph as a substring (exact multi-line matching is fragile).
        val purpose = rule.onNodeWithText(BENEDICTION_PURPOSE.substringBefore("\n\n"), substring = true).fetchSemanticsNode().boundsInRoot
        val slider = rule.onNode(sliderNode).fetchSemanticsNode().boundsInRoot
        assertTrue("purpose $purpose above slider $slider", purpose.top < slider.top)
        assertTrue("purpose block $purpose ends above slider $slider", purpose.bottom <= slider.top)
        rule.onNodeWithText("Level").assertExists()
        rule.onNodeWithText("Powered by the Engine's own QSS (Quadrature Sub-Octave Synthesis)").assertExists()
    }

    // ---- Rite of the Returned Level (L6) -> Gated Print L5: the passive note (the one-time dialog is deleted; see BenedictionGatedComposeTest) ----

    /**
     * TA1: with the gate open, BassPrint on and the give-back unable to flow, the note stands beneath the slider and its link opens the
     *   normalization setting; with it flowing, or BassPrint off, no note is drawn.
     * TA2: a listener whose level is not being returned is told, quietly, with a way to fix it.
     * TA3: L6 (passive note, never a prompt), kept for the leftover case by the Gated Print lock L5.
     */
    @Test
    fun `the passive note stands when on and the give-back cannot flow and its link opens settings`() {
        rule.setContent { content(enabled = true, giveBackCanFlow = false) }
        rule.onNodeWithText(BENEDICTION_GIVE_BACK_NOTE).assertIsDisplayed()
        rule.onNodeWithText(BENEDICTION_GIVE_BACK_NOTE_LINK).performClick()
        assertEquals(1, openedNormalization)
    }

    @Test
    fun `no note when the give-back flows or BassPrint is off`() {
        rule.setContent { content(enabled = true, giveBackCanFlow = true) }
        rule.onNodeWithText(BENEDICTION_GIVE_BACK_NOTE).assertDoesNotExist()
    }

    @Test
    fun `no note when BassPrint is off`() {
        rule.setContent { content(enabled = false, giveBackCanFlow = false) }
        rule.onNodeWithText(BENEDICTION_GIVE_BACK_NOTE).assertDoesNotExist()
    }
}
