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

package com.voxmachinaaudio.player.ui.screens.settings

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.bt.BtRoute
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.route.HereticalUsbRoute
import com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
import com.voxmachinaaudio.player.ui.components.LuxBodyDivider
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The FIDELITY PATHS section body: the "The Sacred Paths" picker, the sacred-three/Heretical/Penitent
 * [PolicyOption] rows, the Heretical/Penitent [OutputDevicePicker] route pickers with their nested
 * ReplayGain/Loudness-Normalization subsections, and Transition Policy, with the two group headings,
 * their lines and the divider above Transition Policy. All mutation logic stays hoisted at the
 * [SettingsScreen] call site; this composable only assembles the existing
 * children exactly as [SettingsScreen] composed them inline.
 *
 * [PolicyOption], [OutputDevicePicker], and [HereticalThresholdLuxRule] are
 * FIDELITY PATHS-only helpers and live in this file. [ReplayGainSection] and
 * [LoudnessNormalizationSection] are shared with the OUTPUT section's
 * [HvcSection]/[DvcSection] (both gain-domain, fidelity-adjacent) and live in
 * `SettingsOutputSection.kt`, reachable here without import — same package.
 */
@Composable
internal fun SettingsPlaybackSection(
    currentPolicy: FidelityPolicy,
    onPolicyChanged: (FidelityPolicy) -> Unit,
    policyChangeEnabled: Boolean,
    hereticalRoutes: StateFlow<List<BtRoute>>?,
    hereticalUsbRoutes: StateFlow<List<HereticalUsbRoute>>?,
    hereticalRouteSelectionFlow: StateFlow<HereticalRouteSelection>,
    onHereticalRouteSelected: ((productName: String, profile: BtProfile) -> Unit)?,
    onHereticalSpeakerSelected: (() -> Unit)?,
    onHereticalUsbSelected: ((productName: String, deviceId: Int) -> Unit)?,
    wiredConnected: StateFlow<Boolean>?,
    onHereticalWiredSelected: (() -> Unit)?,
    hereticalRouteSettledFlow: StateFlow<Boolean>,
    replayGainEnabled: Boolean,
    onReplayGainEnabledChanged: ((Boolean) -> Unit)?,
    replayGainMode: ReplayGainMode,
    onReplayGainModeChanged: ((ReplayGainMode) -> Unit)?,
    normalizationSource: NormalizationSource,
    onLoudnessNormalizationHereticalToggle: ((Boolean) -> Unit)?,
    lnConsentAcknowledged: Boolean,
    onLnConsentAccept: (() -> Unit)?,
    lnAcquisitionEnabled: Boolean,
    lnMeasuredCoveragePercent: Int?,
    onLnInviteFullSpeedScan: (() -> Unit)?,
    /**
     * The creed's inputs as ONE published value (stored rate, the
     * Engine-held cap, the witnessed DAC profile). Nullable outer [StateFlow] (null = no Engine bound:
     * the creed's row greys and its dropdown is empty). Collected HERE, at the picker (the Steady-Picker
     * local-collect shape of [OutputDevicePicker]), so the session-static diagnostics need not carry it.
     */
    modulatedInputs: StateFlow<ModulatedRateInputs>? = null,
    /** The creed's rate SELECTION door (null disables the dropdown). */
    onModulatedRateSelected: ((DsdRate) -> Unit)? = null,
    wideTargetInputs: StateFlow<WideTargetInputs>? = null,
    onWideTargetSelected: ((com.voxmachinaaudio.player.common.WideOutputTargetState) -> Unit)? = null,
    /**
     * The stored crossfade lengths in whole seconds (0 = Seamless), kept when the
     * sliders are hidden off Wide and Heretical (the stored values still key the derived transition heading), and the doors that
     * commit a new length. Defaulted so existing callers compile.
     */
    transitionSeconds: Int = 0,
    skipSeconds: Int = 0,
    onTransitionSecondsChange: (Int) -> Unit = {},
    onSkipSecondsChange: (Int) -> Unit = {},
    /** The session-lock inputs (registry law: a greyed control keys to the SESSION's policy while a session is active). */
    isSessionActive: StateFlow<Boolean> = MutableStateFlow(false),
    sessionPolicy: FidelityPolicy? = null,
) {
    val voxDims = LocalVoxDimensions.current
    val modulated = modulatedInputs?.collectAsStateWithLifecycle()?.value ?: ModulatedRateInputs.Absent
    val wide = wideTargetInputs?.collectAsStateWithLifecycle()?.value ?: WideTargetInputs()
    val widePcmLessReason = widePolicyRowDisabledReason(wide.profiles)
    // The one lock base of the derived transition heading (registry law, "one lock base"): the SESSION's policy while
    // a session is active, else the selected one. The caller passes sessionPolicy only while the pipeline is not
    // Heretical (otherwise null, so a scan-stamped policy is never read under a Heretical session). The DVC
    // derivation, verbatim (SettingsOutputSection). The sliders are NOT keyed on it: they show on currentPolicy.
    val sessionActive = isSessionActive.collectAsStateWithLifecycle().value
    val lockPolicy = if (sessionActive) sessionPolicy ?: currentPolicy else currentPolicy

    // The crossfade lengths, shown inside whichever of Wide and Heretical is selected: one stored pair, always enabled
    // there, absent elsewhere and kept.
    val crossfadeLengths: @Composable () -> Unit = {
        PassageSliderRow(
            title = "Transition length",
            description = PASSAGE_TRANSITION_DESCRIPTION,
            value = transitionSeconds,
            max = TransitionPreferenceStore.MAX_TRANSITION_SECONDS,
            onCommit = onTransitionSecondsChange,
            enabled = true,
        )
        PassageSliderRow(
            title = "Skip length",
            description = PASSAGE_SKIP_DESCRIPTION,
            value = skipSeconds,
            max = TransitionPreferenceStore.MAX_SKIP_SECONDS,
            onCommit = onSkipSecondsChange,
            enabled = true,
        )
        Text(
            "The crossfade applies to every transition, continuous albums included, " +
                "and takes effect at the next track. Shuffle favours songs whose beats match. " +
                "Wide and Heretical share these two lengths.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }

    SectionHeader("FIDELITY PATHS")

    // Two named groups, each with a plain-fact line saying whether a USB DAC is
    // required (registry.V1 amendment). The Sacred Paths: the four USB-engine policies.
    Text("The Sacred Paths", style = MaterialTheme.typography.titleMedium, color = SoftWhite)
    Text("These paths require a USB DAC.", style = MaterialTheme.typography.bodySmall, color = DimWhite)
    Spacer(modifier = Modifier.height(8.dp))

    PolicyOption(
        name = "Wide",
        description = "The Engine holds one output format, chosen automatically or set below. All DSD is decimated to PCM.",
        selected = currentPolicy == FidelityPolicy.WIDE,
        onClick = { onPolicyChanged(FidelityPolicy.WIDE) },
        enabled = policyChangeEnabled && widePcmLessReason == null,
        disabledReason = widePcmLessReason,
    )
    if (currentPolicy == FidelityPolicy.WIDE) {
        WideOutputSubBlock(wide, policyChangeEnabled, onWideTargetSelected) {
            // The crossfade lengths, after the two pickers and before the sub-block's reason lines.
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            crossfadeLengths()
        }
    }
    PolicyOption(
        name = "Source Matching",
        description = "Selects the closest available format for each track, preferring native sample rate and bit depth when supported, and resamples only as a last resort.",
        selected = currentPolicy == FidelityPolicy.SOURCE_MATCHING,
        onClick = { onPolicyChanged(FidelityPolicy.SOURCE_MATCHING) },
        enabled = policyChangeEnabled,
    )
    PolicyOption(
        name = "Bit Perfect",
        description = "Delivers the source exactly as encoded. Integer bypass for PCM, native transport for DSD, " +
            "without any alteration whatsoever.",
        selected = currentPolicy == FidelityPolicy.BIT_PERFECT,
        onClick = { onPolicyChanged(FidelityPolicy.BIT_PERFECT) },
        enabled = policyChangeEnabled,
    )

    // The creed's row sits BELOW the
    // sacred three behind a registry.M1.1 body divider (the lesser form: a witnessed departure on the
    // Engine's own transport, not a crossing of the heresy threshold), with its rate sub-block while
    // current. The caption below then closes the four USB-engine policies, and the M1.2 rule stays the
    // SOLE threshold above Heretical.
    ModulatedDsdPolicyBlock(
        currentPolicy = currentPolicy,
        policyChangeEnabled = policyChangeEnabled,
        onPolicyChanged = onPolicyChanged,
        inputs = modulated,
        onRateSelected = onModulatedRateSelected,
    )

    // Caption closes the four USB-engine policies (the sacred three and the creed) and visually
    // separates them from Heretical (a pipeline flip, not a next-track re-stage).
    Text(
        "Changes take effect at the next track.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
        modifier = Modifier.padding(start = 16.dp, top = 4.dp),
    )
    // Pronounced lux rule — the SOLE divider cleaving the three bit-perfect-family policies
    // (the sacred three) from The Wayward Paths below. Optically centered between the caption above and
    // the Wayward heading below via SYMMETRIC padding (the heading is a bare Text with no inset), with NO
    // extra spacer. Wider/brighter than the canonical header lux underline (registry.H5).
    HereticalThresholdLuxRule()

    // The second group. Its line states a requirement, not a status (unconditional).
    Text("The Wayward Paths", style = MaterialTheme.typography.titleMedium, color = SoftWhite)
    Text(
        "These paths route through system audio, and do not require a USB DAC.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    Spacer(modifier = Modifier.height(8.dp))

    // HERETICAL PolicyOption.
    // Routes playback through the Android AudioTrack / Bluetooth stack.
    // The route trio (speaker / BT / shared USB) matches the picker categories rendered below.
    PolicyOption(
        name = "Heretical",
        description = "The Engine decodes the source and hands it off to the Android audio stack — " +
            "a speaker, a Bluetooth device, or a shared USB DAC. " +
            "What happens beyond is outside the Engine's witness.",
        selected = currentPolicy == FidelityPolicy.HERETICAL,
        onClick = { onPolicyChanged(FidelityPolicy.HERETICAL) },
        enabled = policyChangeEnabled,
    )
    // Route picker — materializes under HERETICAL.
    // Always shown under HERETICAL (Speaker row is always first,
    // even when no BT device is connected). hereticalRouteSelection == BuiltInSpeaker
    // covers both explicit Speaker and cold-start/default Speaker.
    if (currentPolicy == FidelityPolicy.HERETICAL) {
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Column(modifier = Modifier.padding(start = PolicyOptionTextIndent)) {
            OutputDevicePicker(
                hereticalRouteSelectionFlow = hereticalRouteSelectionFlow,
                hereticalRoutes = hereticalRoutes,
                hereticalUsbRoutes = hereticalUsbRoutes,
                wiredConnected = wiredConnected,
                onHereticalSpeakerSelected = onHereticalSpeakerSelected,
                onHereticalRouteSelected = onHereticalRouteSelected,
                onHereticalUsbSelected = onHereticalUsbSelected,
                onHereticalWiredSelected = onHereticalWiredSelected,
                hereticalRouteSettledFlow = hereticalRouteSettledFlow,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            crossfadeLengths()

            // On the HERETICAL path, ReplayGain IS applied and is the ONLY
            // gain stage — but the toggle and Track/Album mode picker are
            // normally unreachable (DVC/HVC sections do not render on this path).
            // Surfacing the same shared params here gives the listener access
            // without minting parallel state. DVC does NOT exist on this path, so
            // digitalVolumeEnabled=true (interactability is governed by sectionEnabled
            // alone) AND dvcCoupled=false (the section's DVC-dependency disclosure is
            // a falsehood here — RG does not require DVC on the heretical path).
            // ReplayGainSection self-titles via its CollapsibleSection header, so no
            // standalone label is added (that would render "ReplayGain" twice).
            //
            // Composes the same
            // normalizationSource == REPLAYGAIN selector the DVC/HVC RG toggles now
            // apply (dvcRgEnabled/hvcRgEnabled above). The heretical path has no
            // rgSink distinction (it rides the raw replayGainEnabled flag, not
            // GainController.rgSink), but the RG/LN mutual-exclusion law still applies:
            // under LOUDNESS on Heretical, this toggle must display OFF even if the
            // underlying replayGainEnabled flag is still true from before the flip —
            // computeHereticalGain (PlaybackService) is source-aware and will not
            // apply RG while normalizationSource == LOUDNESS regardless of this flag's
            // raw value, so the display must not claim otherwise.
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            ReplayGainSection(
                enabled = replayGainEnabled &&
                    normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN,
                onEnabledChanged = { newEnabled ->
                    onReplayGainEnabledChanged?.invoke(newEnabled)
                },
                mode = replayGainMode,
                onModeChanged = onReplayGainModeChanged ?: {},
                // DVC gating does not apply on the heretical path — RG is always
                // structurally active. Pass true so interactability is governed
                // by sectionEnabled alone.
                digitalVolumeEnabled = true,
                sectionEnabled = onReplayGainEnabledChanged != null,
                dvcCoupled = false, // no DVC on heretical — omit the DVC-dependency clause
            )

            // Heretical Loudness Normalization subsection.
            // LN applies on Heretical (active on Heretical, SOURCE_MATCHING, WIDE, and Bit
            // Perfect) — the RG/LN mutual-exclusion law is incoherent if RG is reachable
            // here with no LN sibling to switch to. Same shared
            // composable, same sibling-flip writer, same
            // sectionInteractable=true posture as the RG subsection
            // immediately above (no DVC on this path either way).
            //
            // The Heretical LN
            // toggle is wired through the DEDICATED
            // onLoudnessNormalizationHereticalToggle: (Boolean) -> Unit callback,
            // NOT the shared onLoudnessNormalizationToggle: (RgSink) -> Unit used
            // by DVC/HVC. The Heretical gain path is rgSink-blind
            // (HereticalGainResolver / computeHereticalGain never read it), so
            // routing this gesture through the shared sink callback would write
            // the global rgSink selector and clobber an independently-active
            // RG-on-HARDWARE selection on an unrelated policy — a pure
            // cross-transport leak. The
            // caller (MainActivity, mirroring onReplayGainEnabledChanged exactly)
            // discards the sink half of the NormalizationSiblingFlip.decideLoudnessToggle
            // decision entirely; only normalizationSource is ever applied here.
            //
            // The display predicate below (normalizationSource ==
            // LOUDNESS) is sink-blind BY DESIGN: the Heretical path has no sink
            // axis of its own, exactly mirroring the Heretical RG toggle's
            // sink-blind predicate (replayGainEnabled && normalizationSource ==
            // REPLAYGAIN at :295-296 above). This is a documented invariant, not a
            // leftover — do NOT compound it with rgSink.
            if (onLoudnessNormalizationHereticalToggle != null) {
                Spacer(modifier = Modifier.height(voxDims.spacerSm))
                LoudnessNormalizationSection(
                    enabled = normalizationSource == NormalizationSource.LOUDNESS,
                    sectionInteractable = true,
                    consentAcknowledged = lnConsentAcknowledged,
                    acquisitionEnabled = lnAcquisitionEnabled,
                    measuredCoveragePercent = lnMeasuredCoveragePercent,
                    onToggle = { newEnabled ->
                        onLoudnessNormalizationHereticalToggle.invoke(newEnabled)
                    },
                    onConsentAccept = onLnConsentAccept ?: {},
                    onInviteFullSpeedScan = onLnInviteFullSpeedScan,
                )
            }
        }
    }

    // PENITENT PolicyOption.
    // Petitions the Android HAL for AAudio EXCLUSIVE (MMAP NOIRQ) wherever the platform
    // permits it. SinkSelector statically rejects only Bt + UsbShared; every other route
    // (BuiltInSpeaker and WiredHeadset)
    // attempts the open, and the runtime grant is authoritative. WiredHeadset is a first-class
    // route with its own factory arm.
    // The Engine decodes to PCM and delivers it via the native AAudio stack at the lowest
    // latency Android exposes. GRANTED = EXCLUSIVE bound and stream started; whether the
    // mixer remains in the path past the buffer is unwitnessable in this NDK (no
    // "bypasses the mixer" claim). STARTED ≠ audible output.
    PolicyOption(
        name = "Penitent",
        description = "Petitions Android for an exclusive, low-latency stream that is not guaranteed; a refused petition falls to the heretical handoff. Even when granted, the Engine's sight reaches only to the buffer, and no further.",
        selected = currentPolicy == FidelityPolicy.PENITENT,
        onClick = { onPolicyChanged(FidelityPolicy.PENITENT) },
        enabled = policyChangeEnabled,
    )
    // Route picker — materializes under PENITENT; capability is witnessed at play, not previewed here.
    // The same route state (hereticalRouteSelection + callbacks) is shared with
    // the HERETICAL picker — picking a route under PENITENT sets it under both,
    // which is correct: the route choice is policy-independent.
    //
    // No pre-play eligibility badges on any row — capability is witnessed at play.
    // No ReplayGain subsection here — RG is HERETICAL-only.
    if (currentPolicy == FidelityPolicy.PENITENT) {
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Column(modifier = Modifier.padding(start = PolicyOptionTextIndent)) {
            OutputDevicePicker(
                hereticalRouteSelectionFlow = hereticalRouteSelectionFlow,
                hereticalRoutes = hereticalRoutes,
                hereticalUsbRoutes = hereticalUsbRoutes,
                wiredConnected = wiredConnected,
                onHereticalSpeakerSelected = onHereticalSpeakerSelected,
                onHereticalRouteSelected = onHereticalRouteSelected,
                onHereticalUsbSelected = onHereticalUsbSelected,
                onHereticalWiredSelected = onHereticalWiredSelected,
                hereticalRouteSettledFlow = hereticalRouteSettledFlow,
            )
        }
    }

    // registry.M1.1: the lesser body divider, Spacer(spacerSm) above and below, sets Transition Policy apart
    // so it reads as governing every path and not as part of The Wayward Paths.
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    LuxBodyDivider()
    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text("Transition Policy", style = MaterialTheme.typography.titleMedium, color = SoftWhite)
    Spacer(modifier = Modifier.height(4.dp))
    Column(modifier = Modifier.padding(start = PolicyOptionTextIndent)) {
        // The sacred three stage the next track ahead (PlaybackQueueCoordinator drain-swap,
        // PREWARMED_HARD_CUT) — "Seamless" is earned there. So does the Heretical road (HereticalJoin: the next chain
        // is built and swapped in under the one running AudioTrack), without the transport clause. The Penitent road
        // restarts a session per track and keeps the handoff register.
        // The creed's truth (each modulated track is its own loop
        // instance, reset at every splice; no continuity is claimed) - "Seamless" would overclaim.
        val creedCurrent = currentPolicy == FidelityPolicy.MODULATED_DSD
        // The heading reads "Crossfade" on Wide with a transition
        // length above zero (crossfadeHeading), and "Seamless" with a skip clause on Wide with transition zero and a skip
        // length above zero (skipOnlyFade); both are judged by lockPolicy (registry "one lock base") and outrank the
        // heretical / creed branches, being the running Wide session's truth. Under HERETICAL the heading and body follow
        // the selection. The sliders show only under WIDE or HERETICAL (hidden, not greyed, elsewhere; the stored lengths
        // are kept): when they show, the body reads "set above"; elsewhere it reads "set under Wide or Heretical". Every
        // other branch's label and body stand.
        val wideLocked = lockPolicy == FidelityPolicy.WIDE
        val crossfadeHeading = wideLocked && transitionSeconds > 0
        val skipOnlyFade = wideLocked && transitionSeconds == 0 && skipSeconds > 0
        val slidersShown = currentPolicy == FidelityPolicy.WIDE || currentPolicy == FidelityPolicy.HERETICAL
        val hereticalCrossfade = currentPolicy == FidelityPolicy.HERETICAL && transitionSeconds > 0
        val transitionLabel = when {
            crossfadeHeading -> PASSAGE_TRANSITION_LABEL
            skipOnlyFade -> PASSAGE_SEAMLESS_LABEL
            hereticalCrossfade -> PASSAGE_TRANSITION_LABEL
            currentPolicy == FidelityPolicy.HERETICAL -> "Seamless"
            currentPolicy.isHeretical() -> "Handoff"
            creedCurrent -> ModulatedDsdCopy.TRANSITION_LABEL
            else -> "Seamless"
        }
        val seamlessBody = "The next track is decoded and staged before the current one ends. " +
            "Same-format transitions are stream-continuous. Format changes require a brief transport restart."
        val transitionBody = if (crossfadeHeading) {
            if (slidersShown) PASSAGE_TRANSITION_BODY else PASSAGE_TRANSITION_BODY_UNDER_WIDE
        } else if (skipOnlyFade) {
            seamlessBody + if (slidersShown) PASSAGE_SKIP_CLAUSE else PASSAGE_SKIP_CLAUSE_UNDER_WIDE
        } else if (hereticalCrossfade) {
            PASSAGE_TRANSITION_BODY_HERETICAL
        } else if (currentPolicy == FidelityPolicy.HERETICAL) {
            "The next track is decoded and staged before the current one ends. Native DSD requires a brief restart." +
                if (skipSeconds > 0) PASSAGE_SKIP_CLAUSE else ""
        } else if (currentPolicy.isHeretical()) {
            "The Engine hands off one track at a time, and goes no further. " +
                "The mechanisms of the sacred paths refuse the unwitnessed road."
        } else if (creedCurrent) {
            ModulatedDsdCopy.TRANSITION_BODY
        } else {
            seamlessBody
        }
        Text(
            transitionLabel,
            style = MaterialTheme.typography.bodyLarge,
            color = SoftWhite,
        )
        Text(
            transitionBody,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))
}

/** The fixed square footprint of a [PolicyOption]'s radio glyph. */
private val PolicyRadioFootprint = 48.dp

/** The gap between a [PolicyOption]'s radio footprint and its text column. */
private val PolicyTextGap = 4.dp

/**
 * Where a [PolicyOption]'s name and description begin (the radio footprint plus the gap): every sub-block
 * under a policy row (the Heretical / Penitent route pickers, the creed's rate sub-block, the Transition
 * Policy body) indents by exactly this, so the sub-block's text sits under the policy name. ONE constant
 * tied to the row it aligns with - the footprint and gap above are the row's own.
 */
internal val PolicyOptionTextIndent: Dp = PolicyRadioFootprint + PolicyTextGap

/**
 * One policy row: a radio glyph, the [name], and the [description].
 *
 * [disabledReason], when given, is the row's PLAIN statement of why it is greyed (a readout beside a
 * control). It is drawn at normal secondary contrast - NOT under the row's disabled alpha, which would
 * fade the one line the listener needs - between the name and the description; the radio, the name and the
 * description keep the disabled alpha. Rows that pass none (the sacred three, Heretical, Penitent) compose
 * exactly as before.
 */
@Composable
internal fun PolicyOption(
    name: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    disabledReason: String? = null,
) {
    val view = LocalView.current
    val contentAlpha = if (enabled) 1f else 0.4f
    androidx.compose.foundation.layout.Row(
        modifier = Modifier
            .fillMaxWidth()
            // Constant modifier chain regardless of enabled: clickable(enabled=…) keeps the chain
            // structure fixed, so RadioButton MICS cannot vary the Row's measure pass.
            .clickable(enabled = enabled) {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                onClick()
            }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Pin RadioButton footprint to a constant 48dp square with centred content: when enabled
        // flips false during the heretical mini-flip's Preparing window, Material3 RadioButton
        // drops its MICS modifier and shrinks from ~48dp to ~20dp intrinsic, which would leave it
        // left/top-aligned inside the box and make the glyph jump to the upper-left until enabled
        // returns. size(48.dp) + contentAlignment=Center reproduces
        // the exact footprint of the enabled MICS touch-target in BOTH states, so the glyph
        // stays centred and never moves regardless of enabled-dependent intrinsic size.
        Box(
            modifier = Modifier.size(PolicyRadioFootprint),
            contentAlignment = Alignment.Center,
        ) {
            RadioButton(
                selected = selected,
                onClick = if (enabled) onClick else null,
                enabled = enabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = WarmWhiteAccent,
                    unselectedColor = DimWhite,
                    disabledSelectedColor = WarmWhiteAccent.copy(alpha = 0.4f),
                    disabledUnselectedColor = DimWhite.copy(alpha = 0.4f),
                ),
            )
        }
        Column(modifier = Modifier.padding(start = PolicyTextGap, top = 8.dp)) {
            Text(name, style = MaterialTheme.typography.bodyLarge,
                color = SoftWhite.copy(alpha = contentAlpha))
            if (disabledReason != null) {
                Text(disabledReason, style = MaterialTheme.typography.bodySmall, color = DimWhite)
            }
            Text(description, style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = contentAlpha))
        }
    }
}

/**
 * Pronounced lux rule cleaving The Wayward Paths (Heretical, Penitent) from the bit-perfect-family
 * policies (The Sacred Paths) above it in the fidelity section. A single divider, not a bracket.
 *
 * Deliberately wider (0.45f vs 0.3f) and brighter (peak alpha 0.85 vs 0.5) than the canonical
 * subscreen-header lux underline (registry.H5) — Heretical is a
 * pipeline-flip threshold and earns a more emphatic divider. Vertical padding is SYMMETRIC
 * (spacerMd above and below): the caption above and the Wayward heading below are both bare Text
 * with no fixed inset (see the implementation note). Self-centering horizontally (full-width outer
 * Box, centered inner bar) so it needs no ColumnScope receiver.
 */
@Composable
internal fun HereticalThresholdLuxRule() {
    // Vertical centering: the element above (the caption Text) has zero bottom inset, and the element
    // below (the "The Wayward Paths" heading Text) is likewise a bare Text with no inset before its visible
    // content, so symmetric bucket-scaled padding (spacerMd on both sides) optically centers the rule
    // across every VoxScreenClass. The Heretical PolicyOption's own top inset sits below the heading
    // and its line, not adjacent to the rule.
    val voxDims = LocalVoxDimensions.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                top = voxDims.spacerMd,
                bottom = voxDims.spacerMd,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.45f)
                .height(2.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.85f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        )
                    )
                ),
        )
    }
}

/**
 * Output device picker shared between the HERETICAL and PENITENT policy blocks.
 *
 * Renders "Output device" label + Speaker row + BT rows + USB shared-mixer rows,
 * using the Material3 canonical radio-row pattern (Row.selectable + RadioButton onClick=null).
 *
 * No pre-play eligibility badges are rendered on any row under either policy — a route's
 * actual capability is witnessed at play time in the player.
 *
 * Route state and callbacks are shared with both callers — picking a route here sets it for
 * both HERETICAL and PENITENT (the route choice is policy-independent).
 *
 * Caller is responsible for the `Column(Modifier.padding(start = PolicyOptionTextIndent))` wrapper that aligns
 * this block under the RadioButton glyph of the parent PolicyOption row.
 */
@Composable
internal fun OutputDevicePicker(
    hereticalRouteSelectionFlow: StateFlow<HereticalRouteSelection>,
    /**
     * Live list of qualifying Bluetooth audio output devices.
     * Nullable outer [StateFlow] (null when [PlaybackViewModel.hereticalBtRoutes] is not
     * yet wired). Collected INSIDE this composable, joining the existing Steady-Picker
     * collection block; the `?: emptyList()` default is applied here when null.
     */
    hereticalRoutes: StateFlow<List<BtRoute>>?,
    /**
     * Live list of USB audio output devices available via the Android shared mixer.
     * Nullable outer [StateFlow] (null when the ViewModel source is not yet wired —
     * matches [PlaybackViewModel.hereticalUsbRoutes] nullability). Collected INSIDE this
     * composable, joining the existing Steady-Picker
     * collection block; the `?: emptyList()` default is applied here when null.
     */
    hereticalUsbRoutes: StateFlow<List<HereticalUsbRoute>>?,
    /**
     * True when at least one analog wired headphone output is currently connected.
     * The wired row is rendered only when true; invisible when the jack is unplugged.
     * Nullable outer [StateFlow] (null when the ViewModel source is not yet wired —
     * matches [PlaybackViewModel.wiredConnected] nullability). Collected INSIDE this
     * composable; the `?: false` default is applied when null.
     */
    wiredConnected: StateFlow<Boolean>?,
    onHereticalSpeakerSelected: (() -> Unit)?,
    onHereticalRouteSelected: ((productName: String, profile: BtProfile) -> Unit)?,
    onHereticalUsbSelected: ((productName: String, deviceId: Int) -> Unit)?,
    /**
     * Called when the user taps the wired headphones row.
     * Null disables the tap (row renders greyed).
     */
    onHereticalWiredSelected: (() -> Unit)?,
    hereticalRouteSettledFlow: StateFlow<Boolean>, // true = enabled
) {
    val voxDims = LocalVoxDimensions.current

    // Collect the route state HERE, at the picker — not at
    // SettingsRoute. Collecting at the screen top threaded a per-tap-changing value through the
    // non-skippable SettingsScreen, recomposing the ENTIRE screen on every selection (the
    // whole-screen flash, present even when idle). Reading the StateFlows locally confines
    // recomposition to this picker subtree.
    // Plain `val` (not `by`) so the `is HereticalRouteSelection.Bt/UsbShared/...` smart-casts
    // in the row logic below still work; reading `.value` here keeps the subscription — and
    // thus the recomposition scope — local to this picker.
    //
    // hereticalUsbRoutes and wiredConnected are collected HERE too, joining this existing
    // block (not a parallel collector). The nullable `?: emptyList()` / `?: false` defaults
    // live in the consumer-local collection.
    val hereticalRouteSelection = hereticalRouteSelectionFlow.collectAsStateWithLifecycle().value
    val hereticalRouteSettled = hereticalRouteSettledFlow.collectAsStateWithLifecycle().value
    val btRoutes = hereticalRoutes?.collectAsStateWithLifecycle()?.value ?: emptyList<BtRoute>()
    val usbRoutes = hereticalUsbRoutes?.collectAsStateWithLifecycle()?.value ?: emptyList<HereticalUsbRoute>()
    val isWiredConnected = wiredConnected?.collectAsStateWithLifecycle()?.value ?: false

    Text(
        "Output device",
        style = MaterialTheme.typography.bodyMedium,
        color = SoftWhite,
    )
    Spacer(modifier = Modifier.height(voxDims.spacerXs))

    // Speaker (phone) row — always first.
    // Selected for both explicit BuiltInSpeaker and cold-start/default BuiltInSpeaker.
    val speakerSelected = hereticalRouteSelection is HereticalRouteSelection.BuiltInSpeaker
    val speakerPickEnabled = hereticalRouteSettled && onHereticalSpeakerSelected != null
    // Material3 canonical radio-row pattern: hoist the click to Row.selectable,
    // set RadioButton.onClick = null. Fixes flicker + leftward ripple-ghost from
    // dual click handlers.
    androidx.compose.foundation.layout.Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(
                selected = speakerSelected,
                onClick = { onHereticalSpeakerSelected?.invoke() },
                enabled = speakerPickEnabled,
                role = Role.RadioButton,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = speakerSelected,
            onClick = null, // Row.selectable handles the click
            enabled = speakerPickEnabled,
            colors = RadioButtonDefaults.colors(
                selectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical,
                unselectedColor = DimWhite,
                disabledSelectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical.copy(alpha = 0.4f),
                disabledUnselectedColor = DimWhite.copy(alpha = 0.4f),
            ),
        )
        Column(modifier = Modifier.padding(start = 4.dp)) {
            Text(
                "Speaker (phone)",
                style = MaterialTheme.typography.bodyMedium,
                color = SoftWhite.copy(alpha = if (speakerPickEnabled) 1f else 0.4f),
            )
        }
    }

    // btRoutes is collected locally above.
    btRoutes.forEach { route ->
        // BT row selected only when Bt state matches this route.
        val isSelected = hereticalRouteSelection is HereticalRouteSelection.Bt
            && hereticalRouteSelection.productName == route.productName
            && hereticalRouteSelection.profile == route.profile
        val pickEnabled = hereticalRouteSettled && onHereticalRouteSelected != null
        // Material3 canonical radio-row pattern (see Speaker row).
        androidx.compose.foundation.layout.Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = isSelected,
                    onClick = { onHereticalRouteSelected?.invoke(route.productName, route.profile) },
                    enabled = pickEnabled,
                    role = Role.RadioButton,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = isSelected,
                onClick = null, // Row.selectable handles the click
                enabled = pickEnabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical,
                    unselectedColor = DimWhite,
                    disabledSelectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical.copy(alpha = 0.4f),
                    disabledUnselectedColor = DimWhite.copy(alpha = 0.4f),
                ),
            )
            Column(modifier = Modifier.padding(start = 4.dp)) {
                Text(
                    route.productName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite.copy(alpha = if (pickEnabled) 1f else 0.4f),
                    maxLines = 1, // long DAC names must not soft-wrap the row
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${route.profile.displayName}${route.codec?.let { " · ${it.displayName}" } ?: ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite.copy(alpha = if (pickEnabled) 1f else 0.4f),
                )
            }
        }
    }

    // USB shared-mixer device rows.
    // Rendered after BT rows. An empty list renders nothing.
    // usbRoutes is collected locally above.
    usbRoutes.forEach { usbRoute ->
        val isUsbSelected = hereticalRouteSelection is HereticalRouteSelection.UsbShared
            && hereticalRouteSelection.productName == usbRoute.productName
            && hereticalRouteSelection.deviceId == usbRoute.deviceId
        val usbPickEnabled = hereticalRouteSettled && onHereticalUsbSelected != null
        // Material3 canonical radio-row pattern (see Speaker row).
        androidx.compose.foundation.layout.Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = isUsbSelected,
                    onClick = { onHereticalUsbSelected?.invoke(usbRoute.productName, usbRoute.deviceId) },
                    enabled = usbPickEnabled,
                    role = Role.RadioButton,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = isUsbSelected,
                onClick = null, // Row.selectable handles the click
                enabled = usbPickEnabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical,
                    unselectedColor = DimWhite,
                    disabledSelectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical.copy(alpha = 0.4f),
                    disabledUnselectedColor = DimWhite.copy(alpha = 0.4f),
                ),
            )
            Column(modifier = Modifier.padding(start = 4.dp)) {
                Text(
                    usbRoute.productName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite.copy(alpha = if (usbPickEnabled) 1f else 0.4f),
                    maxLines = 1, // long DAC names must not soft-wrap the row
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "USB · shared mixer",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite.copy(alpha = if (usbPickEnabled) 1f else 0.4f),
                )
            }
        }
    }

    // Wired Headphones row.
    // Rendered ONLY when isWiredConnected == true (a TYPE_WIRED_HEADPHONES or
    // TYPE_WIRED_HEADSET device is currently attached). The row is invisible when the
    // jack is unplugged.
    // isWiredConnected is collected locally above.
    //
    // Position: after USB rows, consistent with route ordering (Speaker → BT → USB → Wired).
    // Wired follows USB because both are "direct analog output" routes distinct from wireless.
    if (isWiredConnected) {
        val isWiredSelected = hereticalRouteSelection is HereticalRouteSelection.WiredHeadset
        val wiredPickEnabled = hereticalRouteSettled && onHereticalWiredSelected != null
        // Material3 canonical radio-row pattern (see Speaker row above).
        androidx.compose.foundation.layout.Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = isWiredSelected,
                    onClick = { onHereticalWiredSelected?.invoke() },
                    enabled = wiredPickEnabled,
                    role = Role.RadioButton,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = isWiredSelected,
                onClick = null, // Row.selectable handles the click
                enabled = wiredPickEnabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical,
                    unselectedColor = DimWhite,
                    disabledSelectedColor = com.voxmachinaaudio.player.ui.theme.BadgeHeretical.copy(alpha = 0.4f),
                    disabledUnselectedColor = DimWhite.copy(alpha = 0.4f),
                ),
            )
            Column(modifier = Modifier.padding(start = 4.dp)) {
                Text(
                    "Wired Headphones",
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite.copy(alpha = if (wiredPickEnabled) 1f else 0.4f),
                )
                Text(
                    "Analog output · headset jack",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite.copy(alpha = if (wiredPickEnabled) 1f else 0.4f),
                )
            }
        }
    }
}
