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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionGate
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionReadout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Gated Print, I6 and the surface (lock L2, L3, L5): the BassPrint tab with the gate closed, open, and on Penitent, through the JVM Compose
 * harness of [BenedictionSubSectionComposeTest]. The two lines are pinned as LITERALS (the Regent's rulings, 2026-11-15). The ReplayGain gate's own
 * grammar (switch shown OFF, section greyed and inert, stored state untouched) is the pattern; its source pin is
 * `SettingsScreenRgToggleDisplayCompositionTest`, and no Compose-level test of it exists to copy, so this is the first to drive the grammar.
 *
 * Built API: `BenedictionSubSection(..., gate: BenedictionGate = OPEN)`; the dialog's parameters and `penitent` are gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BenedictionGatedComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private val gatedLine = "BassPrint requires Loudness Normalization to be enabled, and reaches each track once it has been measured."
    private val penitentLine = "BassPrint is withheld under the Penitent fidelity policy."
    private val link = "Open normalization settings"
    private val note = "The level BassPrint takes from a track is not being returned, because the present output cannot carry it."

    private val setEnabledCalls = mutableListOf<Boolean>()
    private val setNotchCalls = mutableListOf<Int>()
    private var openedNormalization = 0
    private var openedLoudness = 0

    private val sliderNode = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    @Composable
    private fun content(
        gate: BenedictionGate,
        enabled: Boolean = true,
        isBitPerfect: Boolean = false,
        giveBackCanFlow: Boolean = true,
        heardLine: String = "",
        measurementEnabled: Boolean = true,
    ) {
        BenedictionSubSection(
            enabled = enabled,
            notch = 7,
            isBitPerfect = isBitPerfect,
            readout = BenedictionReadout(heardLine = heardLine, applying = false),
            coverage = LoudnessCoverageWitness.Snapshot(totalTracks = 100, measuredTracks = 100, unreadableTracks = 0, staleLowBandTracks = 30, lowBandReadyTracks = 70),
            consentAcknowledged = true,
            measurementEnabled = measurementEnabled,
            acquisitionStatus = null,
            backfillRunning = false,
            onSetEnabled = { setEnabledCalls += it },
            onSetNotch = { setNotchCalls += it },
            onOpenLoudnessManagement = { openedLoudness++ },
            giveBackCanFlow = giveBackCanFlow,
            onOpenNormalizationSettings = { openedNormalization++ },
            dspMutationEnabled = true,
            gate = gate,
        )
    }

    private fun count(text: String) = rule.onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size

    /**
     * TA1 (what tested): gate NOT_LOUDNESS with the STORED toggle ON: the switch reads OFF and is not enabled, the slider is shown and not enabled, the
     *   reason line (the literal above) is present exactly once, and the link "Open normalization settings" exactly once; "Enable BassPrint" and the
     *   purpose line still show; the kept passive note is NOT shown even though `giveBackCanFlow` is false (the toggle shows off); the heard line is not
     *   repeated beside the reason (the readout's gated line is the same sentence). Tapping the link calls the opener once and no setter.
     * TA2 (user-observable): with ReplayGain (or no normalization) chosen, BassPrint is visibly withheld, says why in one line, and offers the one way
     *   out; the control looks and acts like the ReplayGain row withheld under a disabled Digital Volume.
     * TA3 (semantics): campaign lock L2 ("Greyed, with reason and link"), L5 (the note only for the leftover case), I2 (stored state untouched: the
     *   switch is a display).
     */
    @Test
    fun `gated shows the switch off, the section inert, the reason once and the link once`() {
        rule.setContent { content(BenedictionGate.NOT_LOUDNESS, enabled = true, giveBackCanFlow = false, heardLine = gatedLine) }
        rule.onNode(isToggleable()).assertIsOff().assertIsNotEnabled()
        rule.onNode(sliderNode).assertExists().assertIsNotEnabled()
        rule.onNodeWithText("Enable BassPrint").assertExists()
        assertEquals("the reason line, once (the heard line is not repeated)", 1, count(gatedLine))
        assertEquals("the link, once", 1, count(link))
        assertEquals("the kept note does not stand while gated", 0, count(note))
        rule.onNodeWithText(link).performScrollTo().performClick()
        assertEquals(1, openedNormalization)
        assertTrue(setEnabledCalls.isEmpty() && setNotchCalls.isEmpty())
    }

    /**
     * TA1 (what tested): gate PENITENT, stored toggle ON, measurement running: the switch reads OFF and is not enabled, the slider is not enabled, the Penitent
     *   line (literal) is present exactly once, the gated line is absent, and there is NO link: no node carries a click action but the switch (zero
     *   non-toggle clickables) and the link text is absent.
     * TA2 (user-observable): on the Penitent path, where no setting can lift the gate, the listener reads the path's line and is offered nothing to tap.
     * TA3 (semantics): lock L3 ("a line of its own and NO link, since no setting lifts the gate on that path"); I4.
     */
    @Test
    fun `Penitent shows its own line and no link`() {
        rule.setContent { content(BenedictionGate.PENITENT, enabled = true, giveBackCanFlow = false, heardLine = penitentLine) }
        rule.onNode(isToggleable()).assertIsOff().assertIsNotEnabled()
        rule.onNode(sliderNode).assertIsNotEnabled()
        assertEquals(1, count(penitentLine))
        assertEquals(0, count(gatedLine))
        assertEquals(0, count(link))
        assertEquals("nothing but the switch can be clicked", 0, rule.onAllNodes(hasClickAction() and !isToggleable()).fetchSemanticsNodes().size)
        assertEquals(0, count(note))
    }

    /**
     * TA1 (what tested): I6, with touch injection (a semantics action would not prove the pointer path): while gated on either state, a click on the switch
     *   and a swipe across the slider call no setter (`onSetEnabled`, `onSetNotch` never called), open no dialog ("Alteration Forbidden" absent, no
     *   dialog node), and leave the switch reading OFF. With the stored toggle OFF and gated, the same.
     * TA2 (user-observable): nothing the listener touches on a withheld BassPrint changes a setting or interrupts them with a popup.
     * TA3 (semantics): I6 ("No tap on the gated section changes a setting or opens a dialog"); I2.
     */
    @Test
    fun `taps on the gated section change nothing and open nothing`() {
        val gateState = mutableStateOf(BenedictionGate.NOT_LOUDNESS)
        val storedState = mutableStateOf(true)
        rule.setContent { content(gateState.value, enabled = storedState.value) }
        for (gate in listOf(BenedictionGate.NOT_LOUDNESS, BenedictionGate.PENITENT)) for (stored in listOf(true, false)) {
            gateState.value = gate
            storedState.value = stored
            rule.waitForIdle()
            rule.onNode(isToggleable()).performTouchInput { click() }
            rule.onNode(sliderNode).performTouchInput { swipeRight() }
            rule.waitForIdle()
            assertTrue("$gate stored=$stored setEnabled $setEnabledCalls", setEnabledCalls.isEmpty())
            assertTrue("$gate stored=$stored setNotch $setNotchCalls", setNotchCalls.isEmpty())
            rule.onNodeWithText("Alteration Forbidden", substring = true).assertDoesNotExist()
            rule.onNodeWithText("OK").assertDoesNotExist()
            rule.onNode(isToggleable()).assertIsOff()
        }
    }

    /**
     * TA1 (what tested): the gate OPEN with the toggle ON: the switch reads ON and is enabled, the slider enabled, neither gated line nor a gate link shows;
     *   a tap on the switch calls `onSetEnabled(false)` once. With the gate open, the toggle ON and `giveBackCanFlow` false (Loudness Normalization on
     *   but no output can carry the level), the kept note shows once with its link, and the link opens the setting once; with the toggle OFF no note shows.
     * TA2 (user-observable): a listener on Loudness Normalization with BassPrint on is not gated, and the one who cannot be given the level back still
     *   reads the quiet note, unchanged.
     * TA3 (semantics): lock L5 ("Keep today's note for it"); I3 (the surface is gated exactly when the predicate says so).
     */
    @Test
    fun `an open gate is the plain tab and the kept note stands only for the leftover case`() {
        rule.setContent { content(BenedictionGate.OPEN, enabled = true, giveBackCanFlow = true) }
        rule.onNode(isToggleable()).assertIsOn().assertIsEnabled()
        rule.onNode(sliderNode).assertIsEnabled()
        assertEquals(0, count(gatedLine) + count(penitentLine) + count(link))
        rule.onNode(isToggleable()).performClick()
        assertEquals(listOf(false), setEnabledCalls)
    }

    @Test
    fun `the kept note shows with the gate open when the level cannot flow, and not when the toggle is off`() {
        rule.setContent { content(BenedictionGate.OPEN, enabled = true, giveBackCanFlow = false) }
        assertEquals(1, count(note))
        assertEquals(1, count(link))
        assertEquals(0, count(gatedLine) + count(penitentLine))
        rule.onNodeWithText(link).performScrollTo().performClick()
        assertEquals(1, openedNormalization)
    }

    @Test
    fun `no note with the gate open and the toggle off`() {
        rule.setContent { content(BenedictionGate.OPEN, enabled = false, giveBackCanFlow = false) }
        assertEquals(0, count(note))
    }

    /**
     * TA1 (what tested): the Bit Perfect creed AND a closed gate: the switch reads OFF and a tap calls no setter. WHICH of the lockout dialog or the gate
     *   line shows is deliberately not pinned (see the report): the built surface lets the creed's lockout stand and a tap opens "Alteration Forbidden",
     *   where I6 read literally says no dialog; that conflict is for the caller to rule.
     * TA2 (user-observable): under Bit Perfect a withheld BassPrint cannot be switched on.
     * TA3 (semantics): I6; the registry's lock-base clause (a fidelity-policy lockout is not the gate's to replace).
     */
    @Test
    fun `under Bit Perfect and a closed gate the switch is off and nothing is set`() {
        rule.setContent { content(BenedictionGate.NOT_LOUDNESS, enabled = true, isBitPerfect = true) }
        rule.onNode(isToggleable()).assertIsOff()
        rule.onNode(isToggleable()).performTouchInput { click() }
        rule.waitForIdle()
        assertTrue(setEnabledCalls.isEmpty() && setNotchCalls.isEmpty())
    }

    /**
     * TA1 (what tested): the coverage region (the readiness line "70 of 100 tracks are prepared for BassPrint.", the soft-gate text and its "Open
     *   Loudness Measurement" link) is ABSENT under PENITENT (measurement paused, so the soft gate would otherwise show) and PRESENT under
     *   NOT_LOUDNESS and OPEN (the same inputs).
     * TA2 (user-observable): on the Penitent path, where BassPrint is withheld whatever is measured, the tab does not talk of tracks being prepared or
     *   of measurement; where a setting can lift the gate, the readiness and the measurement link remain.
     * TA3 (semantics): the Regent's Penitent surface ruling (item 4 of the Gated Print cure pass); lock L3.
     */
    @Test
    fun `the coverage region is absent under Penitent and present otherwise`() {
        val ready = "70 of 100 tracks are prepared for BassPrint."
        val soft = "Loudness Measurement is not in operation, so BassPrint reaches only the tracks already measured."
        val softLink = "Open Loudness Measurement"
        val gateState = mutableStateOf(BenedictionGate.PENITENT)
        rule.setContent { content(gateState.value, measurementEnabled = false) }
        assertEquals(0, count(ready) + count(soft) + count(softLink))
        for (g in listOf(BenedictionGate.NOT_LOUDNESS, BenedictionGate.OPEN)) {
            gateState.value = g
            rule.waitForIdle()
            assertEquals("$g ready", 1, count(ready))
            assertEquals("$g soft gate", 1, count(soft))
            assertEquals("$g soft link", 1, count(softLink))
        }
    }
}
