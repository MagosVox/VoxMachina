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

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.diagnostics.DistressCanary
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.widePcmCapabilityWitnesses
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.honoursDsdTransportOverride
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.ui.components.DsdRateDropdown
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import com.voxmachinaaudio.player.ui.components.TheConsignment
import com.voxmachinaaudio.player.ui.components.TheDescent
import com.voxmachinaaudio.player.ui.components.deriveConsignmentReel
import com.voxmachinaaudio.player.ui.components.VoxAphorism
import com.voxmachinaaudio.player.ui.components.VoxCheckbox
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.diagnostics.sessionPolicyOf

import com.voxmachinaaudio.player.ui.screens.annex.annexComputeAdmissiblePcmRates
import com.voxmachinaaudio.player.ui.screens.annex.annexComputeMismatchReason
import com.voxmachinaaudio.player.ui.screens.annex.annexFormatRateHz
import com.voxmachinaaudio.player.ui.screens.annex.computeAdmittedPairs
import com.voxmachinaaudio.player.ui.screens.annex.annexActive
import com.voxmachinaaudio.player.ui.screens.annex.wideAnnexPairRateHz
import com.voxmachinaaudio.player.ui.screens.annex.wideOutputDepthBits
import com.voxmachinaaudio.player.ui.screens.settings.wideEffectivePcmPair
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.StateFlow

/**
 * The Artificer's Annex — power-user tinkering bench.
 *
 * **Portrait-only posture.** Scales across Compact / Regular / Large screen classes
 * without truncation. All structural dp via [LocalVoxDimensions]; sp for text.
 *
 * **Layout:** main Column is `horizontalAlignment = Alignment.CenterHorizontally`.
 * All section titles and explanatory paragraphs use `Modifier.fillMaxWidth()` +
 * `textAlign = TextAlign.Center`.
 *
 * **Section title styling:**
 * - "THE INSTRUMENTS" — ALL-CAPS super-header, centered, `bodyLarge` / [WarmWhiteAccent].
 * - Each instrument title is title-case, centered, `bodyLarge` / [WarmWhiteAccent]:
 *   `The Wright's Whetstone`, `DSD Transport`.
 *
 * **THE INSTRUMENTS intro:** two centered body paragraphs describe the Annex scope and
 * float-domain requirement, followed by the DSD Transport + Transport Stabilization
 * collapsibles, then a long gradient divider before the Whetstone.
 *
 * **Dividers:**
 * - Long gradient divider (AnnexLibraryDivider) between the transport collapsibles and the Whetstone.
 * - Library-style gradient dividers (AnnexLibraryDivider) before and after The Movement.
 *
 * **Empty states:**
 * - Whetstone: [VoxAphorism] when `!dacConnected`; greyed chips when DAC connected but the session output is not sub-32-bit (or Annex inactive).
 *
 * **Strike button:** conforms to the DSP "Apply Now" template — dark container colors,
 * plus a caption "Press to commit the staged selection" in `labelSmall` / [DimWhite] 0.5 alpha.
 *
 * Geometric invariant table:
 * - Discrete point targets (switches, radio rows, dropdown triggers, chip rows) floored at
 *   ≥ 48 dp via Material3 defaults / `minimumInteractiveComponentSize()`; sliders
 *   are full-width continuous controls (exempt).
 * - Structural dp (`start` indent, label/section spacers, sub-row bottom-pads,
 *   dropdown/bubble horizontal pads) sourced from [voxDims] tokens.
 *   Remaining sub-bucket sentinels within this file (genuine micro-pads, not voxDims-granular):
 *   2.dp top-pad on Auto/ForceDoPCeiling/ForcePcm sub-rows + 2.dp vertical on the
 *   radio row; 4.dp vertical on dropdown trigger rows; 6.dp inner vertical on the
 *   warning bubble.
 * - Raw [androidx.compose.material3.Slider] / [androidx.compose.material3.Switch]
 *   `SliderDefaults.colors` / `SwitchDefaults.colors` retain [WarmWhiteAccent] tint
 *   as an accepted power-user-surface tolerance (no new hex introduced).
 *
 * **Screen layout — three labeled benches:**
 * - **Bench ①: THE INSTRUMENTS** — staged controls (Whetstone,
 *   Strike, TheMovement). Strike is the sole committer for this bench.
 * - **Bench ②: DSD Transport** — per-DAC route preference; applies on next session.
 *   Wraps [AnnexDsdTransportSubsection] which owns its own internal title + description.
 * - **Bench ③: TRANSPORT STABILIZATION** — immediate-apply stabilization knobs, wrapped
 *   in a [CollapsibleSection] and collapsed by default. All six knobs (Post-Communion
 *   Stabilization, Interface Stilling, Communion Attempts, Force Conduit
 *   Reset, Reservoir Depth, Bound Malediction Daemon) live inside the collapsed body.
 *
 * **Deliverables:**
 * - **Staged Whetstone mode** — a plain staged flag (rawTruncation), single source of truth for the
 *   Whetstone. Strike is the sole committer.
 * - **The Wright's Whetstone** — Honed / The Burr toggle. Enabled wherever the packer
 *   dithers: a Wide session whose output depth is below 32 bits (the Wide target's depth, else Wide Auto's),
 *   or a Source Matching non-DSD session whose output lands on a sub-32-bit depth.
 * - **Strike** — commits the staged flag to the engine synchronously + the store
 *   (async) + `requestRegimeRebuild`. Enabled only when it differs from the committed flag.
 *
 * @param whetstoneRawTruncation Committed (persisted) Whetstone mode flag (The Burr = no dither).
 *                              Sourced from WhetstoneOverrideStore via MainActivity. False = Honed.
 * @param wideTarget            The listener's saved Wide output choice for this DAC (null until it is loaded,
 *                              read as Auto); the Whetstone reads its depth under Wide.
 * @param wideRefusedRatesHz    Rates this connection's DAC refused (Wide reads a refused rate as Auto).
 * @param sessionStructural     The classification snapshot's structural truth (`PlaybackEngine.classificationInputFlow`), the
 *                              channel [sessionPolicyOf] reads the PLAYING session's build policy from; null when none.
 * @param onAnnexStrike         Called when Strike is committed. Receives the staged Whetstone flag (The Burr = true).
 *                              Pushes it to the engine synchronously + the store + rebuild.
 */
@Composable
fun ArtificersAnnexScreen(
    diagnosticsFlow: StateFlow<PlaybackDiagnostics>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    // ── The Movement — playback state threaded from MainActivity. ──────────────
    isPlaying: Boolean = false,
    positionMs: Long = 0L,
    durationMs: Long = 0L,
    onPlayPause: () -> Unit = {},
    postSetCurDelayMs: Int = 50,
    onPostSetCurDelayChanged: (Int) -> Unit = {},
    reservoirSizeMb: Int = 0,
    onReservoirSizeChanged: (Int) -> Unit = {},
    postSetInterfaceDelayMs: Int = PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS,
    onPostSetInterfaceDelayChanged: (Int) -> Unit = {},
    setInterfaceRetryCount: Int = PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT,
    onSetInterfaceRetryCountChanged: (Int) -> Unit = {},
    forceIfaceReset: Boolean = true,
    onForceIfaceResetChanged: (Boolean) -> Unit = {},
    dsdOverride: DsdTransportOverride = DsdTransportOverride.DEFAULT,
    onDsdOverrideChanged: (DsdTransportOverride) -> Unit = {},
    daemonEnabled: Boolean = true,
    onDaemonEnabledChanged: (Boolean) -> Unit = {},
    whetstoneRawTruncation: Boolean = false,
    // ── Strike — commits the Whetstone ───────────────────────────────────────
    // MainActivity wires this to the engine synchronous push + the store + requestRegimeRebuild.
    onAnnexStrike: (Boolean) -> Unit = {},
    // ── The Wide output choice, which sets the depth the Whetstone's Burr acts on under Wide ──
    wideTarget: WideOutputTarget? = null,
    wideRefusedRatesHz: Set<Int> = emptySet(),
    // ── The build's own policy, for the witnesses (the reel) ─────────────────
    sessionStructural: StructuralTruth?,
) {
    val diag by diagnosticsFlow.collectAsStateWithLifecycle()
    val voxDims = LocalVoxDimensions.current

    val capabilities = diag.device?.dacCapabilities
    val descriptorProfiles = capabilities?.descriptorProfiles ?: emptyList()
    val quirkProfile = diag.device?.quirkProfile ?: DeviceQuirkRegistry.DEFAULT
    val dacConnected = diag.device != null

    val admissibleRates = remember(descriptorProfiles, quirkProfile) {
        annexComputeAdmissiblePcmRates(descriptorProfiles, quirkProfile)
    }

    // Co-satisfaction: pairs from PCM alts (DSD excluded).
    val admitted = remember(descriptorProfiles) {
        computeAdmittedPairs(descriptorProfiles)
    }

    // Two policies, never fused:
    //  - `intentPolicy` is the CONFIGURED policy, what the NEXT session will be built under. It feeds the Whetstone offer,
    //    `underWide` and the policy-mismatch banner.
    //  - `sessionPolicy` is the WITNESS: the policy the PLAYING session was built under (`sessionPolicyOf`, the one session
    //    lock base). It feeds the Descent's reel and the Wide pair rate of the playing PCM.
    val intentPolicy = diag.configuredFidelityPolicy ?: diag.device?.regimeSelection?.policy
    val sessionPolicy = sessionPolicyOf(diag, sessionStructural)

    // ── Staged Whetstone mode ─────────────────
    // Initialized from the committed store value on entry or DAC change.
    // The Whetstone (rawTruncation) reads from and writes to this flag. Strike is the sole committer.
    var staged by remember(whetstoneRawTruncation) { mutableStateOf(whetstoneRawTruncation) }

    // Committed mode — what Strike last sent to the engine / what the store holds.
    val committed = whetstoneRawTruncation

    // ── The Whetstone offer ───────────────────────────────────────────────────
    // The Burr is offered iff the NEXT session would pack PCM below 32 bits. `annexActive` is the one decision, over
    // the source/render states: under Source Matching it READS the playing render's own fact where that render was built
    // under Source Matching (`packerDitherActive`, the decimated render's depth), and otherwise (no render, or one built
    // under another policy) takes the pre-render rules and the capability heuristic [whetstoneEnabled].
    // Under Wide the offer never reads the render's dither fact; the output depth is the Wide target's: the explicit depth, else Wide Auto's -
    // the highest depth the wire-carrying witnesses reach at the pair rate (the explicit rate, else the rate of the PCM now
    // playing when that session was built under Wide, else the current Wide selection's chosen bit resolution, else the
    // highest witnessed depth at any rate). `regimeSelection` is the scan-time WIDE probe's selection until a session is
    // adopted, and that session's after; either way it is Wide's own depth when its policy is WIDE, and it is ignored
    // otherwise. BIT_PERFECT is excluded by construction.
    val wideWitnesses = remember(descriptorProfiles, quirkProfile) {
        widePcmCapabilityWitnesses(descriptorProfiles, quirkProfile)
    }
    val playingPcmRateHz = (diag.render as? RenderTruth.PcmRender)?.outputSampleRateHz
    val selectionSnapshot = diag.device?.regimeSelection
    val wideSelectionDepth = selectionSnapshot?.takeIf { it.policy == FidelityPolicy.WIDE && it.selected }?.chosenBitResolution
    val wideDepthBits = remember(wideTarget, wideRefusedRatesHz, wideWitnesses, playingPcmRateHz, sessionPolicy, wideSelectionDepth) {
        val target = wideTarget ?: WideOutputTarget.AUTO
        val (explicitRateHz, _) = wideEffectivePcmPair(target, wideRefusedRatesHz)
        val pairRateHz = wideAnnexPairRateHz(explicitRateHz, sessionPolicy, playingPcmRateHz)
        wideOutputDepthBits(target.depthBits, wideWitnesses, pairRateHz, wideSelectionDepth)
    }
    val whetstoneOffered = annexActive(
        diag = diag,
        intentPolicy = intentPolicy,
        sessionPolicy = sessionPolicy,
        dacReady = dacConnected && admissibleRates.isNotEmpty(),
        wideOutputDepthBits = wideDepthBits,
        admitted = admitted,
    )

    // Strike is enabled only when staged differs from committed, and only while the Whetstone is offered.
    val strikeEnabled = whetstoneOffered && staged != committed

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            // No BOTTOM padding — the Descent's DAC board lands flush at the nav-controls border.
            .padding(start = voxDims.horizontalPadding, end = voxDims.horizontalPadding, top = voxDims.spacerMd),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        VoxScreenHeader(
            title = "THE ARTIFICER'S ANNEX",
            onBack = onBack,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // ── BENCH ①: THE INSTRUMENTS — staged; Strike commits ────────────────
        Text(
            text = "THE INSTRUMENTS",
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
        )

        Text(
            text = "The Artificer's Annex exposes some of the finer controls for the Engine's inner workings. Ordinary listening does not require the listener's input here — the Forge has seen to that. Nevertheless, they remain available for the curious and the restless, and when active, will be visibly reflected in the audio pipeline in full fidelity.",
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerSm),
        )

        Text(
            text = "The Artificer's Annex serves only two of the Sacred Paths: Wide and Source Matching. The float domain is required, for the manipulation of bare integers will inevitably result in distorted output. Bit Perfect remains and always will be sacrosanct.",
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerSm),
        )

        // ── DSD Transport + Transport Stabilization — hoisted above the instruments (transport
        //    route + conduit-stabilization belong with the device, before the instruments) ──
        CollapsibleSection(title = "DSD Transport", interactable = true) {
            AnnexDsdTransportSubsection(
                diagnosticsFlow = diagnosticsFlow,
                diag = diag,
                intentPolicy = intentPolicy,
                configuredOverride = dsdOverride,
                onOverrideChanged = onDsdOverrideChanged,
                voxDimsStartIndent = voxDims.spacerLg,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // ── TRANSPORT STABILIZATION — immediate-apply; collapsed by default ──
        CollapsibleSection(title = "Transport Stabilization", interactable = true) {
            Text(
                text = "Post-Communion Stabilization (postSetCurDelayMs)",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier.padding(bottom = voxDims.spacerXs),
            )
            Text(
                text = "Time granted to the Sacred Engine after clock communion with the DAC. " +
                    "Reduce only if guided by the Forge.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
            var sliderValue by remember(postSetCurDelayMs) {
                mutableStateOf(postSetCurDelayMs.toFloat())
            }
            androidx.compose.material3.Slider(
                value = sliderValue,
                onValueChange = { sliderValue = it },
                onValueChangeFinished = { onPostSetCurDelayChanged(sliderValue.roundToInt()) },
                valueRange = 0f..500f,
                steps = 9,
                colors = androidx.compose.material3.SliderDefaults.colors(
                    thumbColor = WarmWhiteAccent,
                    activeTrackColor = WarmWhiteAccent.copy(alpha = 0.7f),
                    inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                ),
            )
            Text(
                text = "${sliderValue.roundToInt()}ms (default: 50ms)",
                style = MaterialTheme.typography.bodySmall,
                color = if (sliderValue.roundToInt() != 50) WarmWhiteAccent else LocalTextContrastColors.current.lead,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Text(
                text = "Interface Stilling (postSetInterfaceDelayMs)",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier.padding(bottom = voxDims.spacerXs),
            )
            Text(
                text = "Time the engine holds silent after the conduit opens, before the stream is " +
                    "permitted to speak. Increase if the DAC clicks or skips when changing modes.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
            var ifaceDelaySlider by remember(postSetInterfaceDelayMs) {
                mutableStateOf(postSetInterfaceDelayMs.toFloat())
            }
            androidx.compose.material3.Slider(
                value = ifaceDelaySlider,
                onValueChange = { ifaceDelaySlider = it },
                onValueChangeFinished = { onPostSetInterfaceDelayChanged(ifaceDelaySlider.roundToInt()) },
                valueRange = 0f..500f,
                steps = 19,
                colors = androidx.compose.material3.SliderDefaults.colors(
                    thumbColor = WarmWhiteAccent,
                    activeTrackColor = WarmWhiteAccent.copy(alpha = 0.7f),
                    inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                ),
            )
            Text(
                text = "${ifaceDelaySlider.roundToInt()}ms (default: " +
                    "${PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS}ms)",
                style = MaterialTheme.typography.bodySmall,
                color = if (ifaceDelaySlider.roundToInt() != PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS) {
                    WarmWhiteAccent
                } else {
                    LocalTextContrastColors.current.lead
                },
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Text(
                text = "Communion Attempts (setInterfaceRetryCount)",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier.padding(bottom = voxDims.spacerXs),
            )
            Text(
                text = "How many times the Engine asks to select the stream when the request is refused. " +
                    "On a refusal that may be brief, it asks again after a growing wait; if it is still " +
                    "refused, it repeats the whole opening up to two more times. At 1, it asks once " +
                    "and does not retry.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
            var retrySlider by remember(setInterfaceRetryCount) {
                mutableStateOf(setInterfaceRetryCount.toFloat())
            }
            androidx.compose.material3.Slider(
                value = retrySlider,
                onValueChange = { retrySlider = it },
                onValueChangeFinished = { onSetInterfaceRetryCountChanged(retrySlider.roundToInt()) },
                valueRange = 1f..5f,
                steps = 3,
                colors = androidx.compose.material3.SliderDefaults.colors(
                    thumbColor = WarmWhiteAccent,
                    activeTrackColor = WarmWhiteAccent.copy(alpha = 0.7f),
                    inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                ),
            )
            Text(
                text = "${retrySlider.roundToInt()} (default: ${PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT})",
                style = MaterialTheme.typography.bodySmall,
                color = if (retrySlider.roundToInt() != PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT) WarmWhiteAccent else LocalTextContrastColors.current.lead,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Text(
                text = "Force Conduit Reset (forceIfaceReset)",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier.padding(bottom = voxDims.spacerXs),
            )
            Text(
                text = "Before opening a new session, the conduit is returned to its resting state. " +
                    "Guards against wedge conditions in firmware that retains prior stream posture.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (forceIfaceReset) "Enabled" else "Disabled",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (forceIfaceReset) WarmWhiteAccent else LocalTextContrastColors.current.lead,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.Switch(
                    checked = forceIfaceReset,
                    onCheckedChange = onForceIfaceResetChanged,
                    colors = androidx.compose.material3.SwitchDefaults.colors(
                        checkedThumbColor = WarmWhiteAccent,
                        checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.4f),
                        uncheckedThumbColor = DimWhite,
                        uncheckedTrackColor = DimWhite.copy(alpha = 0.2f),
                    ),
                )
            }

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Text(
                text = "Reservoir Depth",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier.padding(bottom = voxDims.spacerXs),
            )
            Text(
                text = "Audio buffer depth in MB. Larger values absorb longer disruptions. " +
                    "0 = budget default. Takes effect on next session.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
            var reservoirSlider by remember(reservoirSizeMb) {
                mutableStateOf(reservoirSizeMb.toFloat())
            }
            androidx.compose.material3.Slider(
                value = reservoirSlider,
                onValueChange = { reservoirSlider = it },
                onValueChangeFinished = { onReservoirSizeChanged(reservoirSlider.roundToInt()) },
                valueRange = 0f..PlaybackStateStore.MAX_RESERVOIR_SIZE_MB.toFloat(),
                steps = PlaybackStateStore.MAX_RESERVOIR_SIZE_MB / 5 - 1,
                colors = androidx.compose.material3.SliderDefaults.colors(
                    thumbColor = WarmWhiteAccent,
                    activeTrackColor = WarmWhiteAccent.copy(alpha = 0.7f),
                    inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                ),
            )
            Text(
                text = if (reservoirSlider.roundToInt() == 0) "Budget default"
                    else "${reservoirSlider.roundToInt()} MB",
                style = MaterialTheme.typography.bodySmall,
                color = if (reservoirSlider.roundToInt() != 0) WarmWhiteAccent else LocalTextContrastColors.current.lead,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Text(
                text = "Bound Malediction Daemon",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier.padding(bottom = voxDims.spacerXs),
            )
            Text(
                text = "When enabled, the Engine holds a silent audio session anchor during " +
                    "active playback to anchor our process to the system audio scheduler, " +
                    "reducing brief dropouts when other apps launch. The anchor carries no audio. " +
                    "Disable if you prefer no AudioFlinger session or wish to diagnose scheduler " +
                    "behaviour without the anchor.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (daemonEnabled) "Enabled" else "Disabled",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (daemonEnabled) WarmWhiteAccent else LocalTextContrastColors.current.lead,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.Switch(
                    checked = daemonEnabled,
                    onCheckedChange = onDaemonEnabledChanged,
                    colors = androidx.compose.material3.SwitchDefaults.colors(
                        checkedThumbColor = WarmWhiteAccent,
                        checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.4f),
                        uncheckedThumbColor = DimWhite,
                        uncheckedTrackColor = DimWhite.copy(alpha = 0.2f),
                    ),
                )
            }
        }

        // Long gradient divider separating the transport collapsibles from the instruments
        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        AnnexLibraryDivider()
        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // ── THE WRIGHT'S WHETSTONE — dither finish ──────────────────────────────────
        AnnexWhetstoneSection(
            whetstoneEnabled = whetstoneOffered,
            staged = staged,
            dacConnected = dacConnected,
            onStagedChange = { newStaged -> staged = newStaged },
            modifier = Modifier.padding(bottom = voxDims.spacerMd),
        )

        // ── STRIKE — unified commit ─────────────────────────────────────────────────
        AnnexStrikeSection(
            staged = staged,
            committed = committed,
            strikeEnabled = strikeEnabled,
            onStrike = { onAnnexStrike(staged) },
            modifier = Modifier.padding(bottom = voxDims.spacerMd),
        )

        // Library-style gradient divider before The Movement
        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        AnnexLibraryDivider()
        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // ── THE WITNESSED DESCENT — the VERTICAL mechanism ──
        // The cog (driver + transport) drives a schematic assembly line that
        // witnesses the signal flow, derived from the live diagnostics this screen
        // already holds. All reels witnessed: M (WIDE/SM PCM transform), B (BIT_PERFECT
        // pipe), D1/D2 (DSD native / DoP pipe), D3 (DSD-decimated); null reel → bare cog.
        // The reel is keyed on the WITNESS (the playing session's policy), never on the configured policy.
        val consignmentReel = remember(diag, sessionPolicy) {
            deriveConsignmentReel(diag, sessionPolicy)
        }
        TheDescent(
            reel = consignmentReel,
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
            onPlayPause = onPlayPause,
        )

        // The Descent's DAC board sits at the very foot — no divider/padding below it, so the
        // circuit-board lands flush at the nav-controls border.
    }
}


/**
 * A horizontal gradient divider replicating the LibraryDivider from LibraryScreen.
 *
 * LibraryDivider is private in LibraryScreen.kt; this is a local copy for the Annex.
 * Used before and after [TheMovement] to visually bracket the transport section.
 */
@Composable
private fun AnnexLibraryDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(
                Brush.horizontalGradient(
                    listOf(
                        WarmWhiteAccent.copy(alpha = 0f),
                        WarmWhiteAccent.copy(alpha = 0.15f),
                        WarmWhiteAccent.copy(alpha = 0f),
                    )
                )
            )
    )
}

// ============================================================================
// THE WRIGHT'S WHETSTONE — dither finish
// ============================================================================

/** Label colour for a Whetstone chip: dimmed when disabled, accent when selected. */
private fun whetstoneLabelColor(selected: Boolean, enabled: Boolean): Color = when {
    !enabled -> DimWhite.copy(alpha = 0.3f)
    selected -> WarmWhiteAccent
    else -> DimWhite
}

/**
 * The Wright's Whetstone — quantization finish toggle (Honed vs The Burr).
 *
 * Layout: title + explanatory text always present.
 * - When [dacConnected]: both finishes ("Honed (TPDF)" / "The Burr (no dither)") are
 *   surfaced side by side.  They are enabled wherever the packer dithers — i.e. whenever
 *   the session output is sub-32-bit on an active Annex — via the pre-computed
 *   [whetstoneEnabled] flag from [WhetstoneEnablePredicate.whetstoneEnabled].
 * - When no DAC: the empty-state [AnnexAphorism] is shown (same as the others).
 *
 * **Honed** = TPDF dither (the engine default for non-BP float sessions).
 * **The Burr** = round without dither — disables TPDF dither wherever output < 32 bits.
 *
 * Title: "The Wright's Whetstone" — title-case, centered, `bodyLarge` / [WarmWhiteAccent].
 *
 * Staging rawTruncation modifies the staged flag. Strike commits it.
 *
 * **I-BP:** [whetstoneEnabled] is `false` for BIT_PERFECT sessions by construction
 * (the caller's [annexActive] guard excludes BP). The chips are therefore never active
 * on a BP session.
 */
@Composable
private fun AnnexWhetstoneSection(
    whetstoneEnabled: Boolean,
    staged: Boolean,
    dacConnected: Boolean,
    onStagedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current

    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = "The Wright's Whetstone",
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
        )

        // Explanatory text always present.
        Text(
            text = "By default the Engine dithers every conversion to a finite bit depth — TPDF, turning correlated quantization error into an uncorrelated noise floor. The Whetstone may withhold it: under The Burr the signal is rounded without dither. This bears only where rounding happens — outputs below 32 bits; a 32-bit conversion is exact and needs none.",
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerSm),
        )

        if (dacConnected) {
            // Both finishes are always surfaced, side by side. Enabled wherever the packer
            // dithers (output < 32-bit on an active Annex); greyed + inert otherwise.
            val buttonsEnabled = whetstoneEnabled
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm, Alignment.CenterHorizontally),
                modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerSm),
            ) {
                item {
                    VoxChip(
                        selected = !staged,
                        enabled = buttonsEnabled,
                        onClick = { onStagedChange(false) },
                        label = {
                            Text(
                                "Honed (TPDF)",
                                style = MaterialTheme.typography.bodySmall,
                                color = whetstoneLabelColor(selected = !staged, enabled = buttonsEnabled),
                            )
                        },
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    )
                }
                item {
                    VoxChip(
                        selected = staged,
                        enabled = buttonsEnabled,
                        onClick = { onStagedChange(true) },
                        label = {
                            Text(
                                "The Burr (no dither)",
                                style = MaterialTheme.typography.bodySmall,
                                color = whetstoneLabelColor(selected = staged, enabled = buttonsEnabled),
                            )
                        },
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    )
                }
            }
        } else {
            // Empty state (no DAC) — aphorism, same as the others.
            VoxAphorism(
                text = remember { com.voxmachinaaudio.player.widget.LesserWitnessAphorismPool.entries.random() },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = LocalVoxDimensions.current.spacerSm),
            )
        }
    }
}

// ============================================================================
// STRIKE — unified commit
// ============================================================================

/**
 * Strike section — shows the pending staged selection and the Strike button.
 *
 * Strike is enabled only when [strikeEnabled]: the staged selection differs from the committed one AND the Whetstone is
 * currently offered (`annexActive`).
 * Pressing Strike calls [onStrike] which pushes the selection to the engine
 * synchronously + persists to stores + requests a regime rebuild.
 *
 * Button colors conform to the DSP "Apply Now" template (ResamplerSubSection.kt).
 * A caption "Press to commit the staged selection" is shown below the button.
 * A "committed" badge shows what is currently active on the engine.
 */
@Composable
private fun AnnexStrikeSection(
    staged: Boolean,
    committed: Boolean,
    strikeEnabled: Boolean,
    onStrike: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (strikeEnabled) {
            val whetstoneLabel = if (staged) "The Burr" else "Honed"
            Text(
                text = "Pending: $whetstoneLabel",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent.copy(alpha = 0.7f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
            )
        }

        Button(
            onClick = onStrike,
            enabled = strikeEnabled,
            modifier = Modifier.minimumInteractiveComponentSize(),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF2A2A2A),
                contentColor = WarmWhiteAccent,
                disabledContainerColor = Color(0xFF1A1A1A),
                disabledContentColor = DimWhite.copy(alpha = 0.3f),
            ),
        ) {
            Text(
                text = "STRIKE",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // Apply-Now-style caption below the button.
        Text(
            text = "Press to commit the staged selection",
            style = MaterialTheme.typography.labelSmall,
            color = LocalTextContrastColors.current.tertiary,
            fontSize = 10.sp,
        )

        // Committed badge — what is currently active on the engine (shown only for the non-default finish).
        if (committed) {
            val commitWhetstoneLabel = "The Burr"
            Text(
                text = "Active: $commitWhetstoneLabel",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent.copy(alpha = 0.5f),
                modifier = Modifier.padding(top = voxDims.spacerXs),
            )
        }
    }
}

// ============================================================================
// DSD Transport subsection
// ============================================================================

/**
 * DSD Transport subsection.
 *
 * Title: "DSD Transport" — title-case, centered, `bodyLarge` / [WarmWhiteAccent].
 *
 * Renders the four override modes (Auto, Force DoP, Force DoP ceiling,
 * Force PCM) as radio buttons with conditional dropdowns. Capability-driven:
 * the Force DoP ceiling dropdown lists only DoP-capable rates, and the
 * Force PCM dropdown is filtered by a speculative admission probe so users
 * can only pick rates that would actually pass [RegimeAdmissionFilter].
 *
 * Two warning rows: capability mismatch (configured override references
 * unavailable capability) and CPU distress (compound canary, 3s sustained,
 * RESERVOIR-only, gated past startup + seek windows).
 *
 * [voxDimsStartIndent] drives the start-padding for sub-rows (radio option
 * children); callers pass [com.voxmachinaaudio.player.ui.util.VoxDimensions.spacerLg]
 * for the sub-row start indent.
 */
@Composable
private fun AnnexDsdTransportSubsection(
    diagnosticsFlow: StateFlow<PlaybackDiagnostics>,
    diag: PlaybackDiagnostics,
    /** The CONFIGURED policy (the Annex's one `intentPolicy`): what the next session is built under. */
    intentPolicy: FidelityPolicy?,
    configuredOverride: DsdTransportOverride,
    onOverrideChanged: (DsdTransportOverride) -> Unit,
    voxDimsStartIndent: androidx.compose.ui.unit.Dp,
) {
    val voxDimsLocal = LocalVoxDimensions.current
    val capabilities = diag.device?.dacCapabilities
    val descriptorProfiles = capabilities?.descriptorProfiles ?: emptyList()
    val quirkProfile = diag.device?.quirkProfile
        ?: DeviceQuirkRegistry.DEFAULT
    val dopCapableRates = remember(capabilities) {
        capabilities?.dsdProfile?.dopCapableRates?.sortedByDescending { it.bitRateHz } ?: emptyList()
    }
    val admissiblePcmRates = remember(descriptorProfiles, quirkProfile) {
        annexComputeAdmissiblePcmRates(descriptorProfiles, quirkProfile)
    }
    val dacConnected = diag.device != null

    Text(
        text = "Per-DAC override for high-rate DSD playback. Auto follows " +
            "the configured fidelity policy. Force modes are route " +
            "preferences for Source Matching alone — they are " +
            "inactive under every other policy.",
        style = MaterialTheme.typography.bodySmall,
        color = LocalTextContrastColors.current.secondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(bottom = voxDimsLocal.spacerSm),
    )

    val isAuto = configuredOverride is DsdTransportOverride.Auto
    AnnexDsdTransportRadio(
        label = "Automatic",
        selected = isAuto,
        onSelect = { onOverrideChanged(DsdTransportOverride.Auto(preferDoP = false)) },
    )
    if (isAuto) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = voxDimsStartIndent, top = 2.dp, bottom = voxDimsLocal.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val auto = configuredOverride as DsdTransportOverride.Auto
            VoxCheckbox(
                checked = auto.preferDoP,
                onCheckedChange = { checked ->
                    onOverrideChanged(DsdTransportOverride.Auto(preferDoP = checked))
                },
            )
            Text(
                text = "Prefer DoP over Native",
                style = MaterialTheme.typography.bodySmall,
                color = SoftWhite,
            )
        }
    }

    val isForceDoP = configuredOverride === DsdTransportOverride.ForceDoP
    AnnexDsdTransportRadio(
        label = "Force DoP",
        selected = isForceDoP,
        onSelect = { onOverrideChanged(DsdTransportOverride.ForceDoP) },
        helper = "Skip Native. DoP for any rate the DAC carries; PCM at DAC max otherwise.",
    )

    val isForceDoPCeiling = configuredOverride is DsdTransportOverride.ForceDoPCeiling
    AnnexDsdTransportRadio(
        label = "Force DoP, up to ceiling",
        selected = isForceDoPCeiling,
        onSelect = {
            val default = dopCapableRates.firstOrNull()
                ?: com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD128
            onOverrideChanged(DsdTransportOverride.ForceDoPCeiling(default))
        },
        helper = "DoP only for rates ≤ ceiling. Higher sources fall back to PCM at the ceiling's natural carrier rate.",
    )
    if (isForceDoPCeiling) {
        val current = (configuredOverride as DsdTransportOverride.ForceDoPCeiling).maxDsdRate
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = voxDimsStartIndent, top = 2.dp, bottom = voxDimsLocal.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DsdRateDropdown( // shared with the Settings creed's target-rate picker
                items = dopCapableRates,
                selected = current,
                enabled = dacConnected && dopCapableRates.isNotEmpty(),
                onItemSelected = { rate -> onOverrideChanged(DsdTransportOverride.ForceDoPCeiling(rate)) },
            )
        }
    }

    val isForcePcm = configuredOverride is DsdTransportOverride.ForcePcm
    AnnexDsdTransportRadio(
        label = "Force PCM",
        selected = isForcePcm,
        onSelect = {
            val default = admissiblePcmRates.firstOrNull() ?: 192_000
            onOverrideChanged(DsdTransportOverride.ForcePcm(default))
        },
        helper = "Decimate + resample to a fixed PCM rate.",
    )
    if (isForcePcm) {
        val current = (configuredOverride as DsdTransportOverride.ForcePcm).outputRateHz
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = voxDimsStartIndent, top = 2.dp, bottom = voxDimsLocal.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnnexPcmRateDropdown(
                items = admissiblePcmRates,
                selected = current,
                enabled = dacConnected && admissiblePcmRates.isNotEmpty(),
                onItemSelected = { rate -> onOverrideChanged(DsdTransportOverride.ForcePcm(rate)) },
            )
        }
    }

    val mismatchReason = remember(configuredOverride, dopCapableRates, admissiblePcmRates) {
        annexComputeMismatchReason(configuredOverride, dopCapableRates, admissiblePcmRates)
    }
    var dismissedMismatch by remember(diag.device?.vendorId, diag.device?.productId) {
        mutableStateOf(false)
    }
    if (mismatchReason != null && !dismissedMismatch && dacConnected) {
        AnnexWarningBubble(
            text = "$mismatchReason Playing under Automatic. Stored preference unchanged.",
            onDismiss = { dismissedMismatch = true },
        )
    }

    // ---- Warning 1b: policy mismatch ----
    // The banner speaks of what the NEXT session will do with the override: the INTENT policy (the configured one),
    // not the witness of the session now playing (the Annex's one `intentPolicy`, passed in).
    // Chosen Measure: the DSD-transport override acts under SOURCE_MATCHING alone (the classifier collapses it
    // to Auto under every other USB policy - [honoursDsdTransportOverride]); `annexActive` (the Whetstone) is
    // a separate WIDE / SOURCE_MATCHING allowlist.
    val policyInactive = configuredOverride !is DsdTransportOverride.Auto
        && intentPolicy != null && !intentPolicy.isHeretical() && !intentPolicy.honoursDsdTransportOverride()
    var dismissedPolicyMismatch by remember(diag.device?.vendorId, diag.device?.productId, intentPolicy) {
        mutableStateOf(false)
    }
    if (policyInactive && !dismissedPolicyMismatch && dacConnected) {
        AnnexWarningBubble(
            text = "This override is inactive under " +
                when (intentPolicy) {
                    FidelityPolicy.MODULATED_DSD -> "the ${ModulatedDsdCopy.NAME} policy"
                    FidelityPolicy.WIDE -> "Wide"
                    else -> "Bit Perfect"
                } + ". " +
                "Switch fidelity policy to Source Matching in Settings to use it. " +
                "Stored preference unchanged.",
            onDismiss = { dismissedPolicyMismatch = true },
        )
    }

    val canary = remember { DistressCanary() }
    var distressActive by remember { mutableStateOf(false) }
    LaunchedEffect(canary) {
        diagnosticsFlow.collect { d -> distressActive = canary.update(d) }
    }
    var dismissedDistress by remember(diag.device?.vendorId, diag.device?.productId) {
        mutableStateOf(false)
    }
    if (distressActive && !dismissedDistress) {
        AnnexWarningBubble(
            text = "DSD playback is CPU-bound. Consider enabling a transport override above.",
            onDismiss = { dismissedDistress = true },
        )
    }
}

@Composable
private fun AnnexDsdTransportRadio(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    helper: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() }
            .minimumInteractiveComponentSize()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect,
            colors = androidx.compose.material3.RadioButtonDefaults.colors(
                selectedColor = WarmWhiteAccent,
                unselectedColor = DimWhite,
            ),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = SoftWhite,
            )
            if (helper != null) {
                Text(
                    text = helper,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                )
            }
        }
    }
}

@Composable
private fun AnnexPcmRateDropdown(
    items: List<Int>,
    selected: Int,
    enabled: Boolean,
    onItemSelected: (Int) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .clickable(enabled = enabled) { expanded = true }
                .minimumInteractiveComponentSize()
                .padding(horizontal = voxDims.spacerSm, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (items.isEmpty()) "—" else annexFormatRateHz(selected),
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            )
            Icon(
                Icons.Filled.ArrowDropDown,
                contentDescription = null,
                tint = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            items.forEach { rateHz ->
                DropdownMenuItem(
                    text = { Text(annexFormatRateHz(rateHz), color = SoftWhite) },
                    onClick = {
                        expanded = false
                        onItemSelected(rateHz)
                    },
                )
            }
        }
    }
}

@Composable
private fun AnnexWarningBubble(text: String, onDismiss: () -> Unit) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = voxDims.spacerXs)
            .background(WarmWhiteAccent.copy(alpha = 0.08f))
            .padding(horizontal = voxDims.spacerSm, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "⚠ $text",
            style = MaterialTheme.typography.bodySmall,
            color = WarmWhiteAccent,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss) {
            Icon(Icons.Filled.Close, "Dismiss", tint = DimWhite)
        }
    }
}

// annexFormatRateHz / annexComputeAdmissiblePcmRates / annexComputeMismatchReason
// live in ui/screens/annex/AnnexDsdRateLogic.kt (pure, testable seam).
