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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.ui.screens.settings.SettingsPlaybackSection
import com.voxmachinaaudio.player.ui.screens.settings.WideTargetInputs
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Woven Passage, G3 fold: the Transition Policy heading of the REAL [SettingsPlaybackSection], rendered
 * (the repo has no host-side Compose harness, so this lives beside `WideOutputPickerComposeTest` as an instrumented
 * test; the source shape of the heading is pinned on the JVM by `PassageSlidersSurfacePinTest`). Every expected
 * string below is spelled out LITERALLY, never read from the production constants, so a reverted or reworded cure
 * cannot pass by agreeing with itself. Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * Reading the label: under Wide the slider rows themselves print "Seamless" (their value line and endpoint), so the
 * label is judged by the exact "Crossfade" node count and the body is judged by its full exact text.
 */
@RunWith(AndroidJUnit4::class)
class SettingsPlaybackTransitionHeadingComposeTest {
    @get:Rule val rule = createComposeRule()

    private val seamless =
        "The next track is decoded and staged before the current one ends. " +
            "Same-format transitions are stream-continuous. Format changes require a brief transport restart."
    private val crossfadeAbove =
        "The closing seconds of each track are blended into the opening of the next, for up to the transition length set above."
    private val crossfadeUnderWide =
        "The closing seconds of each track are blended into the opening of the next, for up to the transition length set under Wide."
    private val skipAbove = " A skip is blended into the next track for up to the skip length set above."
    private val skipUnderWide = " A skip is blended into the next track for up to the skip length set under Wide."

    private val dac = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 1, feedbackEndpointAddress = 0,
            syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024, sampleRates = setOf(44_100, 96_000, 352_800),
        ),
    )

    /** Renders the section with the given selected policy, session (null = none), and stored lengths L and S. */
    private fun render(selected: FidelityPolicy, session: FidelityPolicy?, l: Int, s: Int) {
        rule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 1400)) {
                    Column {
                        SettingsPlaybackSection(
                            currentPolicy = selected,
                            onPolicyChanged = {},
                            policyChangeEnabled = true,
                            hereticalRoutes = null,
                            hereticalUsbRoutes = null,
                            hereticalRouteSelectionFlow = MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
                            onHereticalRouteSelected = null,
                            onHereticalSpeakerSelected = null,
                            onHereticalUsbSelected = null,
                            wiredConnected = null,
                            onHereticalWiredSelected = null,
                            hereticalRouteSettledFlow = MutableStateFlow(true),
                            replayGainEnabled = false,
                            onReplayGainEnabledChanged = null,
                            replayGainMode = ReplayGainMode.TRACK,
                            onReplayGainModeChanged = null,
                            normalizationSource = NormalizationSource.REPLAYGAIN,
                            onLoudnessNormalizationHereticalToggle = null,
                            lnConsentAcknowledged = false,
                            onLnConsentAccept = null,
                            lnAcquisitionEnabled = false,
                            lnMeasuredCoveragePercent = null,
                            onLnInviteFullSpeedScan = null,
                            wideTargetInputs = MutableStateFlow(
                                WideTargetInputs(
                                    WideOutputTargetState(10, 20, WideOutputTarget.AUTO),
                                    vendorId = 10, productId = 20, profiles = dac,
                                ),
                            ),
                            onWideTargetSelected = {},
                            transitionSeconds = l,
                            skipSeconds = s,
                            isSessionActive = MutableStateFlow(session != null),
                            sessionPolicy = session,
                        )
                    }
                }
            }
        }
    }

    /** A scan-time regime stamp as `UsbConnectionManager` writes it: always WIDE, whatever the listener's policy. */
    private val staleWideStamp = RegimeSelectionSnapshot(
        policy = FidelityPolicy.WIDE, selected = true, chosenAlternateSetting = 1, chosenBitResolution = 32,
        chosenSubslotSize = 4, chosenPayloadFormat = "S32_LE", descriptorBitDepth = 32, principle = null,
        rejectionReason = null, totalCandidates = 1, admittedCandidates = 1, excludedCandidates = 0,
        selectionLog = emptyList(), realizedCase = null,
    )

    private val deviceWithWideStamp = DeviceDiagnostics(
        vendorId = 10, productId = 20, deviceName = "Test DAC", audioSpecVersion = 0x0200, altSettingCount = 1,
        chosenAltSetting = 1, endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS,
        clockRangeQuerySucceeded = true, setCurSucceeded = true, discoveredSampleRates = setOf(44_100, 96_000),
        scanLog = emptyList(), regimeSelection = staleWideStamp,
    )

    /**
     * Renders the REAL [SettingsScreen] (the call sites that hand the section its lock base) with Heretical selected,
     * a session active, a NON-null witness [sessionPolicy] (the policy the playing session was built under; the device still
     * carries the scan-time WIDE stamp, which the screen no longer reads), and [usbPipelineActive] saying which pipeline runs.
     * A non-null witness is what lets the Heretical cases prove the `takeIf { usbPipelineActive }` guard: remove it and they go red.
     */
    private fun renderScreen(usbPipelineActive: Boolean, l: Int, s: Int, sessionPolicy: FidelityPolicy? = FidelityPolicy.WIDE) {
        rule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    currentPolicy = FidelityPolicy.HERETICAL,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    device = deviceWithWideStamp,
                    isSessionActive = MutableStateFlow(true),
                    usbPipelineActive = usbPipelineActive,
                    // Since the Concordant Postures G2 the lock base is the WITNESS handed in (the policy the playing session was built under).
                    sessionPolicy = sessionPolicy,
                    transitionSeconds = l,
                    skipSeconds = s,
                )
            }
        }
    }

    private fun assertBodyOnly(expected: String, vararg absentFragments: String) {
        rule.onNodeWithText(expected).assertExists()
        for (f in absentFragments) rule.onAllNodesWithText(f, substring = true).assertCountEquals(0)
    }

    private fun assertCrossfadeLabel(count: Int) = rule.onAllNodesWithText("Crossfade").assertCountEquals(count)

    /**
     * TA1 (what tested): Renders the real section with Wide selected, no session, L=6 s, S=2 s; asserts the label node
     *   "Crossfade" exists once and the Transition body is exactly the blend sentence ending "set above.", with no
     *   "set under Wide" text anywhere.
     * TA2 (user-observable): A listener who set a crossfade under Wide reads "Crossfade", and a body that points up to
     *   the sliders visible on the same screen.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "the heading is derived" (`crusade_of_the_chosen_measure.md:180`; withdrawn gate base at :181); the body
     *   points "above" only while the sliders are shown (`registry` lock-base law).
     */
    @Test fun wide_with_a_transition_length_reads_crossfade_pointing_above() {
        render(FidelityPolicy.WIDE, session = null, l = 6, s = 2)
        assertCrossfadeLabel(1)
        assertBodyOnly(crossfadeAbove, "set under Wide")
    }

    /**
     * TA1 (what tested): Session on Wide, selected Source Matching (sliders hidden), L=6; asserts "Crossfade" once and
     *   the body exactly the blend sentence ending "set under Wide.", with no "set above" text.
     * TA2 (user-observable): A listener whose Wide session is crossfading, browsing another policy, is told where the
     *   length is set instead of being sent to sliders that are not on screen.
     * TA3 (semantics): the Regent's 2026-11-05 rulings "the heading is derived" and "Point to Wide"; the heading follows the SESSION's policy
     *   (`ui_canonical_registry.md` lock base; `crusade_of_the_chosen_measure.md:180-181`).
     */
    @Test fun a_wide_session_viewed_on_another_policy_points_under_wide() {
        render(FidelityPolicy.SOURCE_MATCHING, session = FidelityPolicy.WIDE, l = 6, s = 2)
        assertCrossfadeLabel(1)
        assertBodyOnly(crossfadeUnderWide, "set above")
    }

    /**
     * TA1 (what tested): Wide selected, no session, L=0, S=2; asserts the body is exactly the Seamless body plus the
     *   skip clause ending "set above.", and that no "Crossfade" label exists.
     * TA2 (user-observable): A listener with only a skip fade is told Next/Previous blends, not that every track
     *   crossfades, and is pointed to the visible skip slider.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "Seamless + skip clause": `skipOnlyFade` keeps the label "Seamless" and appends the skip clause (fidelity truth: the gapless boundary stays
     *   gapless; only a skip fades).
     */
    @Test fun wide_with_only_a_skip_length_reads_seamless_with_the_skip_clause_above() {
        render(FidelityPolicy.WIDE, session = null, l = 0, s = 2)
        assertCrossfadeLabel(0)
        assertBodyOnly(seamless + skipAbove, "set under Wide")
    }

    /**
     * TA1 (what tested): Session on Wide, selected Bit Perfect (sliders hidden), L=0, S=2; asserts the Seamless body
     *   plus the skip clause ending "set under Wide.", with no "set above" text and no "Crossfade" label.
     * TA2 (user-observable): The skip fade of a running Wide session is disclosed, and located, while another policy is
     *   browsed.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "Point to Wide" (sliders hidden, so the body ends "set under Wide"), with
     *   "Seamless + skip clause"; lock base from the session (`ui_canonical_registry.md`).
     */
    @Test fun a_wide_session_with_only_a_skip_length_viewed_elsewhere_points_under_wide() {
        render(FidelityPolicy.BIT_PERFECT, session = FidelityPolicy.WIDE, l = 0, s = 2)
        assertCrossfadeLabel(0)
        assertBodyOnly(seamless + skipUnderWide, "set above")
    }

    /**
     * TA1 (what tested): Wide selected, no session, L=0, S=0; asserts the body is exactly the Seamless body and no
     *   "A skip is blended" text and no "Crossfade" label exist.
     * TA2 (user-observable): With both lengths at zero the listener reads the Seamless text they always have, with no
     *   claim of any blending.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "the heading is derived" (`crusade_of_the_chosen_measure.md:180`: "At 0, or off Wide, today's Seamless / Handoff text is unchanged"); Seamless is earned only by staged gapless
     *   transitions (fidelity truth).
     */
    @Test fun wide_with_both_lengths_zero_reads_the_plain_seamless_body() {
        render(FidelityPolicy.WIDE, session = null, l = 0, s = 0)
        assertCrossfadeLabel(0)
        assertBodyOnly(seamless, "A skip is blended", "set above", "set under Wide")
    }

    /**
     * TA1 (what tested): Session on Source Matching, Wide selected (sliders shown), L=6, S=2; asserts the body is
     *   exactly the Seamless body, with no "Crossfade" label and no blend or skip text.
     * TA2 (user-observable): Selecting Wide does not claim a crossfade the running session is not performing; the
     *   heading changes when the session does.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "the heading is derived" and the registry lock base (`ui_canonical_registry.md`;
     *   `crusade_of_the_chosen_measure.md:180-181`): the heading follows the session, never the picker.
     */
    @Test fun a_session_on_another_policy_keeps_the_plain_seamless_body_though_wide_is_selected() {
        render(FidelityPolicy.WIDE, session = FidelityPolicy.SOURCE_MATCHING, l = 6, s = 2)
        assertCrossfadeLabel(0)
        assertBodyOnly(seamless, "A skip is blended", "blended into the opening")
    }

    /**
     * TA1 (what tested): No session, Source Matching selected, L=6, S=2 (stored lengths kept, sliders absent);
     *   asserts the plain Seamless body and no "Crossfade" label.
     * TA2 (user-observable): A listener who set a crossfade under Wide and then selects another policy, with nothing
     *   playing, reads the ordinary Seamless text.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "the heading is derived" (`crusade_of_the_chosen_measure.md:180`): off Wide, with no
     *   Wide session, today's Seamless text is unchanged.
     */
    @Test fun stored_lengths_off_wide_with_no_session_change_nothing() {
        render(FidelityPolicy.SOURCE_MATCHING, session = null, l = 6, s = 2)
        assertCrossfadeLabel(0)
        assertBodyOnly(seamless, "A skip is blended", "blended into the opening")
    }

    /**
     * TA1 (what tested): Session on Wide, Heretical selected, L=0, S=2; asserts the Seamless body plus the "set under
     *   Wide" skip clause, no "Handoff" label and no "The Engine hands off" text.
     * TA2 (user-observable): The heading tells the truth of the running Wide session (a skip fades), not the selected
     *   Heretical road's own copy.
     * TA3 (semantics): the Regent's 2026-11-05 rulings "Seamless + skip clause" (the skip-only Seamless label takes precedence over the
     *   heretical and creed branches) and "Point to Wide" (sliders hidden under the selected Heretical, so "set under Wide").
     */
    @Test fun a_wide_session_skip_fade_outranks_the_heretical_handoff_copy() {
        render(FidelityPolicy.HERETICAL, session = FidelityPolicy.WIDE, l = 0, s = 2)
        assertCrossfadeLabel(0)
        assertBodyOnly(seamless + skipUnderWide, "The Engine hands off")
        rule.onAllNodesWithText("Handoff").assertCountEquals(0)
    }

    // The Heretical road stages the next track too; it has no transport to restart, so no format clause.
    private val hereticalBody = "The next track is decoded and staged before the current one ends."

    /**
     * TA1 (what tested): Renders the real SettingsScreen with Heretical selected, a session active, a non-null witness
     *   `sessionPolicy` of WIDE (the device still carries a scan-time WIDE stamp), `usbPipelineActive = false` (a Heretical session) and L = 4 s; asserts the
     *   label "Seamless" exists once, the body is exactly the Heretical staged-next-track text, and there is no "Crossfade" node and
     *   no "set under Wide" or "set above" text.
     * TA2 (user-observable): A listener playing through the Heretical road with a DAC attached and a crossfade length
     *   stored under Wide reads the Heretical copy, not a "Crossfade" heading for a blend the Heretical road never performs.
     * TA3 (semantics): the Regent's lock-base law (`ui_canonical_registry.md`: a greyed control keys to the SESSION's
     *   policy) and fidelity truth: the lock base is the witness (`sessionPolicy`, Concordant Postures G2), and a non-USB session never reads it even when it is non-null (the `takeIf { usbPipelineActive }` guard).
     */
    @Test fun a_heretical_session_with_the_stale_wide_stamp_and_a_crossfade_length_reads_seamless() {
        renderScreen(usbPipelineActive = false, l = 4, s = 0)
        assertCrossfadeLabel(0)
        rule.onAllNodesWithText("Seamless").assertCountEquals(1)
        rule.onAllNodesWithText("Handoff").assertCountEquals(0)
        assertBodyOnly(hereticalBody, "The Engine hands off", "transition length set", "skip length set", "A skip is blended")
    }

    /**
     * TA1 (what tested): The same real screen with a non-null WIDE witness, `usbPipelineActive = false`, L = 0 and S = 2 s;
     *   asserts the label "Seamless", the exact Heretical body, and no "A skip is blended" text and no "Crossfade" node.
     * TA2 (user-observable): The same listener with only a skip length stored is not told that a skip blends into the
     *   next track, which the Heretical road never does.
     * TA3 (semantics): lock-base law as above; the Regent's 2026-11-05 closing-fold ruling "Heading + A1 + A2 + A3" (the heading reads the session policy only while a
     *   USB pipeline is active, so the skip clause belongs to a running Wide USB session only).
     */
    @Test fun a_heretical_session_with_the_stale_wide_stamp_and_a_skip_length_reads_seamless_without_the_clause() {
        renderScreen(usbPipelineActive = false, l = 0, s = 2)
        assertCrossfadeLabel(0)
        rule.onAllNodesWithText("Seamless").assertCountEquals(1)
        rule.onAllNodesWithText("Handoff").assertCountEquals(0)
        assertBodyOnly(hereticalBody, "The Engine hands off", "A skip is blended", "transition length set", "skip length set")
    }

    /**
     * TA1 (what tested): CONTROL. The same real screen, a WIDE witness and L = 4 s, but `usbPipelineActive = true`
     *   (a USB session, whose witness is its own); asserts the label "Crossfade" exists once and the "set under Wide" body.
     * TA2 (user-observable): The cure does not blind the heading to a genuine Wide USB session: a listener hearing a
     *   crossfade while browsing another policy is still told so.
     * TA3 (semantics): the lock base is the witness `sessionPolicy` when the session is the USB one (registry law; Concordant Postures G2); proves
     *   the two defect cases above fail for the pipeline signal, not because the heading was disabled outright.
     */
    @Test fun a_usb_session_with_the_wide_stamp_still_reads_crossfade_while_heretical_is_browsed() {
        renderScreen(usbPipelineActive = true, l = 4, s = 0)
        assertCrossfadeLabel(1)
        assertBodyOnly(crossfadeUnderWide, "set above")
    }

    /**
     * TA1 (what tested): Renders the real SettingsScreen with Wide selected (the Digital Volume Control is shown), a
     *   session active, and a witness (`sessionPolicy`) of MODULATED_DSD (the one policy that refuses software
     *   volume), then flips `usbPipelineActive` inside the one composition. Finds the DVC switch by its place (the first
     *   toggleable composed after the "Digital Volume Control" title, unmerged tree) and asserts it is disabled with the
     *   pipeline active (the witness greys it) and enabled once the session is Heretical.
     * TA2 (user-observable): A listener playing through the Heretical road, with a DAC attached whose last scan stamped
     *   the DSD Modulated creed, can switch Digital Volume Control on while browsing Wide; the switch is not greyed by a
     *   USB stamp the Heretical session never ran under.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "Cure it" (stale stamp, `crusade_of_the_chosen_measure.md`, Post-seal
     *   rulings) and the lock-base law (`ui_canonical_registry.md`: a greyed control keys to the SESSION's policy, and a
     *   Heretical session has no USB stamp). ASSUMPTION: the Switch's semantics id follows the title's (it is the header Row's
     *   trailing content, composed after the title; a header that composed a toggleable between them moves the handle); the repo has no host-side Compose harness, so this
     *   runs only on a device or emulator.
     */
    @Test fun a_heretical_session_does_not_grey_the_dvc_switch_for_a_stale_modulated_stamp() {
        val modulatedStamp = deviceWithWideStamp.copy(
            regimeSelection = staleWideStamp.copy(policy = FidelityPolicy.MODULATED_DSD),
        )
        val pipelineActive = mutableStateOf(true)
        rule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    device = modulatedStamp,
                    isSessionActive = MutableStateFlow(true),
                    usbPipelineActive = pipelineActive.value,
                    sessionPolicy = FidelityPolicy.MODULATED_DSD, // the witness: the session was built under the creed
                    digitalVolumeEnabled = false,
                    onDigitalVolumeEnabledChanged = {},
                )
            }
        }
        // The DVC switch is the toggleable on the same row as the "Digital Volume Control" title: the screen's rows are flat
        // siblings in the unmerged tree (the first emulator run found 3 switches under a sibling matcher), so the handle is the
        // first toggleable composed after the title (the Switch is the header row's trailing content, so its semantics id
        // follows the title's). Bounds cannot serve: the section sits below the fold, where every node reports a zero rect.
        // Fetched outside any matcher: a matcher runs on the main thread and may not fetch.
        fun dvcSwitchDisabled(): Boolean {
            val titleId = rule.onNodeWithText("Digital Volume Control", useUnmergedTree = true).fetchSemanticsNode().id
            val switch = rule.onAllNodes(isToggleable(), useUnmergedTree = true).fetchSemanticsNodes()
                .filter { it.id > titleId }.minBy { it.id }
            return SemanticsProperties.Disabled in switch.config
        }
        assertTrue("a stale MODULATED stamp greys the DVC while a USB pipeline is active", dvcSwitchDisabled())
        rule.runOnIdle { pipelineActive.value = false }
        rule.waitForIdle()
        assertFalse("off a USB pipeline the stale stamp no longer greys the DVC", dvcSwitchDisabled())
    }
}
