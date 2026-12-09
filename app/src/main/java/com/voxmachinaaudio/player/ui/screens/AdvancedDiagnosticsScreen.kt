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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.AnsweringCause
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.HvcWitnessSource
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.audio.diagnostics.cascadeName
import com.voxmachinaaudio.player.audio.diagnostics.declaredFiguresReadout
import com.voxmachinaaudio.player.audio.diagnostics.formatMs
import com.voxmachinaaudio.player.audio.diagnostics.line
import com.voxmachinaaudio.player.audio.diagnostics.passbandEdge
import com.voxmachinaaudio.player.audio.diagnostics.SessionStartPhase
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.audio.hvc.ChannelControls
import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitControl
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.RegimeAdmissionFilter
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.engine.session.SetCurRefusalKind
import com.voxmachinaaudio.player.engine.session.SetCurWitness
import com.voxmachinaaudio.player.engine.session.SetCurWitnessVerdict
import com.voxmachinaaudio.player.ui.components.VoxAphorism
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import android.media.AudioFormat
import android.os.Build
import kotlinx.coroutines.flow.StateFlow

/**
 * Advanced diagnostics screen — 18 collapsible sections (some show only while the data they describe exists;
 * DSD MODULATION always shows).
 *
 * Binds to single PlaybackDiagnostics StateFlow.
 * Diagnostics throttling: DETAILED cadence when visible.
 */
@Composable
fun AdvancedDiagnosticsScreen(
    diagnosticsFlow: StateFlow<PlaybackDiagnostics>,
    onExport: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Currently-playing [com.voxmachinaaudio.player.data.Song] flow for the
     * non-DSD envelope hydration path at the diagnostic render seam. Defaulted to a permanent-null flow for legacy
     * callers / tests that do not need envelope surfacing.
     */
    currentSongFlow: StateFlow<com.voxmachinaaudio.player.data.Song?> =
        kotlinx.coroutines.flow.MutableStateFlow<com.voxmachinaaudio.player.data.Song?>(null),
    /**
     * The classification snapshot's structural truth (`PlaybackEngine.classificationInputFlow`), the channel the
     * "Session policy" line reads the PLAYING session's build policy from ([sessionPolicyOf]); null when none.
     */
    sessionStructural: com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth?,
    /**
     * Optional merged pipeline-diagnostics flow.
     *
     * When non-null and the current emission is [HereticalDiagnostics], the screen renders
     * the [HERETICAL OUTPUT] and [BT LINK] sections, and the REGIME section shows "Heretical"
     * as the regime. USB-only fields default to "-" when heretical is active.
     *
     * Null (default) → existing USB-path-only behaviour unchanged; no new sections rendered.
     */
    pipelineDiagFlow: StateFlow<PipelineDiagnostics>? = null,
    /** True while the heretical lane plays: the clip counts are then [hereticalClipCounts] (its own ledger), never the engine snapshot's. */
    hereticalActive: Boolean = false,
    hereticalClipCounts: com.voxmachinaaudio.player.common.SessionClipCounts? = null,
    /**
     * Null hides the LOUDNESS NORMALIZATION section entirely — every caller
     * (and any test/preview omitting LN wiring) is source-compatible.
     */
    loudnessCoverageSnapshot: com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness.Snapshot? = null,
    /** Acquisition-enabled state — only consulted when
     *  [loudnessCoverageSnapshot] is non-null. */
    loudnessAcquisitionEnabled: Boolean = false,
    /**
     * The current track's
     * [com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance] — the
     * Charta's own oracle call, re-run here with the same inputs (no
     * re-derivation of cascade selection, only a parallel read). Hosted at the
     * caller (`MainActivity`'s `produceState(key1=songId, key2=normalizationSource)`)
     * since this screen has no ViewModel handle for the underlying `suspend` call.
     * Null → "Not measured" row and no boost-refused annotation; every
     * caller omitting this param (tests/previews) is source-compatible.
     */
    measuredSourceProvenance: com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance? = null,
    // SSDP diagnostics row. Nullable flows for composability:
    // both are null when networkModule is absent (misconfigured Application context).
    ssdpScanStatus: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.network.discovery.ScanStatus>? = null,
    ssdpSourceCount: kotlinx.coroutines.flow.StateFlow<Int>? = null,
) {
    val diag by diagnosticsFlow.collectAsStateWithLifecycle()
    val liveClipCounts = if (hereticalActive) hereticalClipCounts else diag.clipCounts
    val currentSong by currentSongFlow.collectAsStateWithLifecycle()
    // Collect merged pipeline-diag only when flow is provided.
    val pipelineDiag: PipelineDiagnostics? by (
        pipelineDiagFlow?.collectAsStateWithLifecycle() ?: androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf<PipelineDiagnostics?>(null)
        }
    )
    val hereticalDiag: HereticalDiagnostics? = pipelineDiag as? HereticalDiagnostics
    val voxDims = LocalVoxDimensions.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd),
    ) {
        // Header zone — VoxScreenHeader owns back glyph (registry.H8) +
        // lux underline (registry.H5) + export trailing slot (registry.H13);
        // back and export use the Material default 48dp target.
        VoxScreenHeader(
            title = "ADVANCED DIAGNOSTICS",
            onBack = onBack,
            trailingContent = {
                // No .size() on IconButton — Material default 48dp touch target per
                // registry.B2 and Geometric Canon II.5.
                IconButton(onClick = onExport) {
                    Icon(Icons.Filled.Share, contentDescription = "Export", tint = WarmWhiteAccent)
                }
            },
        )

        // registry.H9: below-lux spacer is caller's responsibility.
        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // Section 1: REGIME. Heretical path shows "Heretical"; USB-only fields show "-".
        DiagSection("REGIME") {
            if (hereticalDiag != null) {
                DiagLine("Policy", "Heretical")
                DiagLine("Regime", "Heretical")
                // USB-only fields default to "-" when heretical is active
                DiagLine("Alt Setting", "-")
                DiagLine("Payload Format", "-")
                DiagLine("Bit Depth", "-")
                DiagLine("Fidelity", "Heretical")
                DiagLine("Pipeline Domain", "-")
            } else {
                val sessionPolicy = com.voxmachinaaudio.player.ui.diagnostics.sessionPolicyOf(diag, sessionStructural)?.name ?: "—"
                val configuredPolicy = diag.configuredFidelityPolicy?.name
                if (configuredPolicy != null && configuredPolicy != sessionPolicy) {
                    DiagLine("Policy (active)", sessionPolicy)
                    DiagLine("Policy (configured)", configuredPolicy)
                } else {
                    DiagLine("Policy", sessionPolicy)
                }
                DiagLine("Regime", regimeLabel(diag.device?.regimeSelection))
                DiagLine("Alt Setting", diag.device?.chosenAltSetting?.toString() ?: "—")
                val pcmRender = diag.render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.PcmRender
                DiagLine("Payload Format", pcmRender?.payloadFormat?.name ?: "—")
                DiagLine("Bit Depth", pcmRender?.outputBitDepth?.toString() ?: "—")
                DiagLine("Fidelity", diag.render?.fidelity?.name ?: "—")
                DiagLine("Pipeline Domain", diag.render?.pipelineDomain?.name ?: "—")
            }
        }

        // [HERETICAL OUTPUT] and [BT LINK] sections, only rendered when hereticalDiag is non-null.
        if (hereticalDiag != null) {
            val snap = hereticalDiag.snapshot
            // Branch on outputRoute (witnessed) rather than the legacy BtProfile-derived flag.
            val outputRoute = snap.outputRoute
            val isBt = outputRoute is HereticalRoute.Bluetooth

            DiagSection("HERETICAL OUTPUT") {
                DiagLine("Device", snap.deviceProductName.ifBlank { "System default" })
                // Route type from witnessed outputRoute — accurate for all four sub-pipelines.
                val routeTypeLabel: String = when (outputRoute) {
                    is HereticalRoute.Speaker -> "Speaker (built-in)"
                    is HereticalRoute.Wired -> "Wired"
                    is HereticalRoute.UsbShared -> "USB (shared mixer)"
                    is HereticalRoute.Bluetooth -> outputRoute.profile.displayName
                }
                DiagLine("Route Type", routeTypeLabel)
                DiagLine("Rate", formatRateKHz(snap.sampleRateHz))
                DiagLine("Bit Depth", "${snap.bitsPerSample}-bit")
                DiagLine("Codec Known", if (snap.isCodecWitnessed) "Yes" else "No — asserted")
                if (snap.dspConstructionWarnings.isNotEmpty()) {
                    DiagLine("DSP Warnings", snap.dspConstructionWarnings.size.toString())
                }
            }

            // isBt == (outputRoute is HereticalRoute.Bluetooth) by construction; smart cast.
            if (isBt) {
                val btRoute = outputRoute as HereticalRoute.Bluetooth
                DiagSection("BT LINK") {
                    DiagLine("Profile", btRoute.profile.displayName)
                    // Codec from the witnessed btRoute.codec (display name), fallback to snapshot.
                    DiagLine("Codec", btRoute.codec ?: snap.codec?.displayName ?: "—")
                    DiagLine("Codec Known", if (snap.isCodecWitnessed) "Yes" else "No — asserted")
                    DiagLine("Codec Shifts", snap.codecShiftHistory.size.toString())
                    if (snap.codecShiftHistory.isNotEmpty()) {
                        snap.codecShiftHistory.forEachIndexed { i, shift ->
                            val from = shift.fromCodec?.displayName ?: "?"
                            val to = shift.toCodec?.displayName ?: "?"
                            DiagLine("Shift ${i + 1}", "$from → $to")
                        }
                    }
                }
            }

            // PENITENT AAUDIO section — rendered when a native
            // petition was accepted, gated on POSTURE not sharing mode. The EXCLUSIVE tier
            // (PenitentGranted) and the SHARED-native tier (PenitentNative) both opened a native
            // AAudio stream worth surfacing. The section gates on POSTURE (the authoritative
            // accepted-tier signal), not on `aaudioSharingMode`; the no-AAudio-session sentinel
            // (-1) is also distinct from every real tier (NDK: EXCLUSIVE=0, SHARED=1). PenitentDenied
            // / Resigned / HERETICAL opened no native stream and have no telemetry here.
            val nativeTierAccepted = snap.posture is HereticalPosture.PenitentGranted ||
                snap.posture is HereticalPosture.PenitentNative
            if (nativeTierAccepted) {
                DiagSection("PENITENT AAUDIO") {
                    // Derive from the LIVE posture (the same source the badge uses) so this row can
                    // never contradict the badge — including after a tier-changing reconnect, where the
                    // worker re-emits posture but the frozen `aaudioSharingMode` int does NOT update
                    // (reconnect staleness). The section
                    // already gates on these two postures; the mapping is a bijection (Granted=EXCLUSIVE,
                    // Native=SHARED per NDK AAudio.h). Any other posture → "—".
                    val sharingModeLabel = when (snap.posture) {
                        is HereticalPosture.PenitentGranted -> "Exclusive"
                        is HereticalPosture.PenitentNative  -> "Shared"
                        else -> "—"
                    }
                    DiagLine("Sharing Mode", sharingModeLabel)
                    val realizedRateLabel = if (snap.aaudioSampleRate > 0) {
                        formatRateKHz(snap.aaudioSampleRate)
                    } else "—"
                    DiagLine("Realized Rate", realizedRateLabel)
                    // snap.aaudioFormat stores AudioFormat.ENCODING_* values (not raw AAudio constants).
                    // ENCODING_PCM_24BIT_PACKED and ENCODING_PCM_32BIT are API 31+; guarded below.
                    val formatLabel = when {
                        snap.aaudioFormat == AudioFormat.ENCODING_PCM_FLOAT -> "FLOAT"
                        snap.aaudioFormat == AudioFormat.ENCODING_PCM_16BIT -> "I16"
                        Build.VERSION.SDK_INT >= 31 &&
                            snap.aaudioFormat == AudioFormat.ENCODING_PCM_24BIT_PACKED -> "I24"
                        Build.VERSION.SDK_INT >= 31 &&
                            snap.aaudioFormat == AudioFormat.ENCODING_PCM_32BIT -> "I32"
                        snap.aaudioFormat == 0 -> "—"
                        else -> snap.aaudioFormat.toString()
                    }
                    DiagLine("Format", formatLabel)
                    // The hardware-endpoint rate/format
                    // (API 34+; reported lower-layer witness). AdvDiag's terser register: HW Rate /
                    // HW Format. Rate via the shared formatRateKHz convention as Realized Rate above
                    // (whole-kHz values render "48 kHz", not
                    // "48.0 kHz", matching the HERETICAL OUTPUT "Rate" line); the technical format
                    // label reuses THIS screen's own distinct `when` (FLOAT/I16…), intentionally NOT
                    // consolidated into the card's human-readable helper.
                    val hwRateLabel = if (snap.aaudioHardwareSampleRate > 0) {
                        formatRateKHz(snap.aaudioHardwareSampleRate)
                    } else "—"
                    DiagLine("HW Rate", hwRateLabel)
                    val hwFormatLabel = when {
                        snap.aaudioHardwareFormat == AudioFormat.ENCODING_PCM_FLOAT -> "FLOAT"
                        snap.aaudioHardwareFormat == AudioFormat.ENCODING_PCM_16BIT -> "I16"
                        Build.VERSION.SDK_INT >= 31 &&
                            snap.aaudioHardwareFormat == AudioFormat.ENCODING_PCM_24BIT_PACKED -> "I24"
                        Build.VERSION.SDK_INT >= 31 &&
                            snap.aaudioHardwareFormat == AudioFormat.ENCODING_PCM_32BIT -> "I32"
                        snap.aaudioHardwareFormat == 0 -> "—"
                        else -> snap.aaudioHardwareFormat.toString()
                    }
                    DiagLine("HW Format", hwFormatLabel)
                    DiagLine("Frames/Burst", if (snap.framesPerBurst > 0) snap.framesPerBurst.toString() else "—")
                }
            }
        }

        // Budget section — internal only, not surfaced publicly.
        // Raw data remains in PlaybackDiagnostics.transportConfig.budgetSummary.

        DiagSection("TRANSITION") {
            val feasibility = diag.queue?.transitionFeasibility
            val feasibilityLabel = when (feasibility?.name) {
                "SAME_RENDER_REGIME" -> "Same Format"
                "REGIME_BREAK" -> "Format Change"
                else -> "—"
            }
            DiagLine("Feasibility", feasibilityLabel)
            // Shown only while the label is CROSSFADE (the snapshot reports it only
            // while a crossfade really mixes); absent otherwise. Reads the snapshot; holds no state.
            if (diag.queue?.transitionPolicy == TransitionPolicy.CROSSFADE) {
                DiagLine("Crossfade", "Mixing")
            }
        }

        // Section 3: TRANSPORT — full raw telemetry
        DiagSection("TRANSPORT") {
            DiagLine("Frames Written", diag.transport?.totalFramesWritten?.toString() ?: "—")
            DiagLine("Bytes Written", diag.transport?.totalBytesWritten?.toString() ?: "—")
            DiagLine("Write Count", diag.transport?.writeCount?.toString() ?: "—")
            DiagLine("Strategy", diag.transport?.transportStrategy ?: "INLINE")
            DiagLine("Last Error", diag.transport?.lastError?.ifEmpty { "—" } ?: "—")
            DiagLine("Packet Length", "${diag.transport?.packetLengthBytes ?: 0} B")
            if (diag.transport?.transportStrategy == "RESERVOIR") {
                DiagLine("Reservoir Fill", "${diag.transport?.reservoirFillBytes ?: 0} B")
                DiagLine("Reservoir Low Water", diag.transport?.reservoirLowWaterEvents?.toString() ?: "0")
                DiagLine("Reservoir Starvation", diag.transport?.reservoirStarvationCount?.toString() ?: "0")
                DiagLine("Starvation Silence", "${diag.transport?.starvationSilenceFrames ?: 0} frames")
                DiagLine("Pause Silence", "${diag.transport?.pauseSilenceFrames ?: 0} frames")
                DiagLine("Seek Silence", "${diag.transport?.seekSilenceFrames ?: 0} frames")
                DiagLine("Drain Silence", "${diag.transport?.gracefulDrainSilenceFrames ?: 0} frames")
            }
            val maxAppend = (diag.transport?.maxAppendStallNs ?: 0) / 1_000_000
            val maxReap = (diag.transport?.maxWorkerReapWaitNs ?: 0) / 1_000_000
            val maxSubmit = (diag.transport?.maxWorkerSubmitNs ?: 0) / 1_000_000
            if (maxAppend > 0 || maxReap > 0) {
                DiagLine("Max Append Stall", "${maxAppend}ms")
                DiagLine("Max Reap Wait", "${maxReap}ms")
                DiagLine("Max Submit", "${maxSubmit}ms")
                DiagLine("Worker Backpressure", diag.transport?.workerBackpressureCount?.toString() ?: "0")
            }
            val drainTimeouts = diag.transport?.drainTimeoutCount ?: 0
            if (drainTimeouts > 0) DiagLine("Drain Timeouts", drainTimeouts.toString())
            val isoErrors = diag.transport?.isoFrameErrors ?: 0
            if (isoErrors > 0) DiagLine("ISO Frame Errors", isoErrors.toString())
        }

        DiagSection("CLOCK") {
            val clockPath = diag.device?.clockResolutionPath
            if (clockPath != null && clockPath != com.voxmachinaaudio.player.audio.ClockResolutionPath.NOT_UAC2) {
                DiagLine("Clock Topology", clockPath.name)
            }
            val selIssued = diag.pacing?.selectorControlsIssued ?: 0
            if (selIssued > 0) {
                val selFailed = diag.pacing?.selectorControlsFailed ?: 0
                DiagLine("Selector SET_CUR", if (selFailed == 0) "$selIssued ok" else "$selIssued issued / $selFailed failed")
            }
            val synchApplied = diag.device?.synchOverrideApplied ?: 0
            val synchRejected = diag.device?.synchOverrideRejected ?: 0
            if (synchApplied > 0 || synchRejected > 0) {
                DiagLine("Synch Address", if (synchRejected == 0) "$synchApplied applied" else "$synchApplied applied / $synchRejected rejected")
            }
            DiagLine("SET_CUR", diag.pacing?.setCurResultCode?.toString() ?: "—")
            DiagLine("SET_CUR OK", diag.pacing?.setCurSucceeded?.toString() ?: "—")
            DiagLine("Clock Readback", diag.pacing?.clockReadbackRateHz?.let { "${it} Hz" } ?: "—")
            DiagLine("Readback Match", diag.pacing?.clockReadbackMatch?.toString() ?: "—")
            DiagLine("Clock Lock", diag.pacing?.clockValidPollResult?.name ?: "—")
            DiagLine("Lock Poll", "${diag.pacing?.clockValidPollElapsedMs ?: 0}ms")
            val proofState = diag.pacing?.clockProofState
            if (proofState != null && proofState != com.voxmachinaaudio.player.engine.regime.RateSwitchState.UNPROVEN) {
                DiagLine("Clock Proof", proofState.name)
                DiagLine("Proof Evidence", diag.pacing?.clockProofEvidence?.name ?: "—")
            }
            val rso = diag.pacing?.rateSwitchOutcome
            if (rso != null && rso != com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome.BASELINE) {
                val label = when (rso) {
                    com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome.PROVEN_SWITCHED -> "Proven"
                    com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome.PROVISIONAL_ACCEPTED ->
                        "Provisional → Accepted (${diag.pacing?.provisionalRequestedRateHz} Hz)"
                    com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome.PROVISIONAL_FAILED_RETRIED ->
                        "Provisional → Failed → Retried at baseline"
                    com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome.UAC1_SWITCHED ->
                        "UAC1 SET_CUR: ${diag.pacing?.uac1RateSwitchAcceptedHz} Hz"
                    else -> rso.name
                }
                DiagLine("Rate Switch", label)
            }
            // ONE scalar line for the UAC1 SetCurWitness (UAC1,
            // D0-set; live or retained), adjacent to Rate Switch. Which record, under which
            // label: see [selectRateWitnessRow]'s KDoc.
            rateWitnessRowFor(diag)?.let { (label, w) ->
                DiagLine(label, formatRateWitnessValue(w))
            }
            // Gated on feedbackDrainActive,
            // NOT on fbRate > 0.0 below — this line must render for every ASYNC
            // session whether or not trust was ever reached, and never for a
            // session without a feedback endpoint, nor for one whose drain reads the
            // device's capture stream (a capture attempt was made on this open: the answering
            // cause is not OFF, armed or disarmed): that stream has no
            // declared feedback width, discovery state or shift to report.
            if (diag.transport?.feedbackDrainActive == true &&
                (diag.transport?.answeringCause ?: AnsweringCause.OFF) == AnsweringCause.OFF) {
                val requestedWidth = diag.transportConfig?.feedbackWidthRequested ?: 0
                val arrivedWidth = diag.transport?.feedbackWidthArrived ?: 0
                val shift = diag.transport?.feedbackShift ?: 0
                // Unsigned zero (a shift of exactly 0 renders bare
                // "0", not "+0"); negatives carry their own sign already.
                val shiftLabel = when {
                    shift > 0 -> "+$shift"
                    else -> "$shift"
                }
                // Render the typed enum's own name — no discovery-
                // state integer literal on this surface.
                val discoveryState = diag.transport?.feedbackDiscoveryState
                    ?: com.voxmachinaaudio.player.audio.FeedbackDiscoveryState.NOT_PERMITTED
                DiagLine(
                    "FB Format",
                    // Space before the unit, matching the sibling
                    // "Packet Length" / "Reservoir Fill" DiagLines on this
                    // same screen ("384 B", not "384B").
                    "$requestedWidth B requested · $arrivedWidth B arrived · " +
                        "shift $shiftLabel · ${discoveryState.name}",
                )
            }
            val fbRate = diag.transport?.feedbackRateHz ?: 0.0
            if (fbRate > 0.0) {
                DiagLine("Feedback Rate", "${"%.4f".format(fbRate)} Hz")
                val trusted = diag.transport?.feedbackTrusted ?: false
                val convergence = diag.transport?.feedbackConvergenceCount ?: 0
                val trustLabel = when {
                    trusted -> "TRUSTED (adaptive)"
                    convergence > 0 -> "CONVERGING ($convergence/64)"
                    else -> "UNTRUSTED (nominal)"
                }
                DiagLine("Feedback Trust", trustLabel)
                val deviationPpm = diag.transport?.feedbackRateDeviationPpm ?: 0
                if (trusted) {
                    DiagLine("FB Deviation", "$deviationPpm ppm")
                }
                val anomalies = diag.transport?.feedbackAnomalies ?: 0
                if (anomalies > 0) {
                    DiagLine("FB Anomalies", "$anomalies")
                }
            }
        }

        // Pre-warm internals — not surfaced publicly.
        // Raw data remains in PlaybackDiagnostics.queue.prewarmState/generation.

        DiagSection("SOURCE / RENDER") {
            // Derivation extracted to `EnvelopeRenderDerivation.derive` (same helper Pipeline Peek calls).
            // Always-show: no collapse rule. Inserted BEFORE Codec to mirror Peek's anatomical
            // ordering (outer envelope → inner format).
            val envelope = com.voxmachinaaudio.player.ui.diagnostics
                .EnvelopeRenderDerivation.derive(diag.source, currentSong)
            if (envelope != null) {
                DiagLine("Envelope", envelope.displayName)
            }
            DiagLine("Codec", diag.source?.codec ?: "—")
            DiagLine("Sample Rate", diag.source?.sampleRateHz?.toString() ?: "—")
            DiagLine("Bit Depth", diag.source?.bitDepth?.toString() ?: "—")
            DiagLine("Channels", diag.source?.channelCount?.toString() ?: "—")
            DiagLine("Duration", diag.source?.durationMs?.let { "${it / 1000}s" } ?: "—")
            val pcmR = diag.render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.PcmRender
            val modulatedR = diag.render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.ModulatedDsdRender
            // A modulated render projects its WIRE as the DSD transport facts; the modulation facts
            // live once, in the DSD MODULATION section below.
            val dsdR = (diag.render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.DsdRender) ?: modulatedR?.wire
            if (dsdR != null) {
                val rateName = com.voxmachinaaudio.player.audio.dsd.DsdRate
                    .fromBitRateHz(dsdR.dsdRateHz)?.displayName ?: "${dsdR.dsdRateHz} Hz"
                val transportName = when (dsdR.transportMode) {
                    com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode.DOP -> "DoP"
                    com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode.NATIVE -> "Native"
                }
                DiagLine("DSD Rate", rateName)
                DiagLine("Transport", transportName)
                DiagLine("DSD Channels", dsdR.channelCount.toString())
            } else {
                DiagLine("Output Rate", pcmR?.outputSampleRateHz?.toString() ?: "—")
                DiagLine("Output Depth", pcmR?.outputBitDepth?.toString() ?: "—")
                DiagLine("Headroom", pcmR?.headroomDb?.let { "${it}dB" } ?: "—")
            }
            if (diag.render?.digitalVolumeEnabled == true) {
                DiagLine("Digital Volume", "${"%.1f".format(diag.render?.digitalVolumeDb ?: 0f)} dB")
            }

            // Three normalization rows, both feature rows always shown regardless of active/idle state.
            DiagLine("Measured Loudness", formatMeasuredLoudnessRow(measuredSourceProvenance?.integratedLufs))
            // `active` is derived from the dB field's own non-null-ness, NOT from
            // normalizationSource (that field is DIGITAL-gated per activeDigitalNormalization and is
            // null on HARDWARE, which would hide the `Hardware · x dB` rows entirely).
            // replayGainDb/loudnessDb are source-gated at the SLM
            // projection site on EITHER sink, so non-null already IS "this feature is
            // the active selection and contributes gain" — no second source check needed.
            val pacingSink = diag.pacing?.rgSink ?: com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED
            DiagLine(
                "ReplayGain",
                formatLegibleGainRow(
                    active = diag.pacing?.replayGainDb != null,
                    sink = pacingSink,
                    gainDb = diag.pacing?.replayGainDb,
                ),
            )
            DiagLine(
                "Loudness Normalization",
                formatLegibleGainRow(
                    active = diag.pacing?.loudnessDb != null,
                    sink = pacingSink,
                    gainDb = diag.pacing?.loudnessDb,
                    // The limit of the LIVE applied level (the one law's, per sink), not the
                    // Charta's static per-track provenance.
                    limit = diag.pacing?.loudnessLimit,
                ),
            )
        }

        // Section 6a: DSD MODULATION (always shown). The
        // groups, their order, headings and every row come from [modulationSectionGroupsFor]; this
        // block only lays them out (diag.P3: the screen observes and keeps no state of its own).
        DiagSection("DSD MODULATION") {
            modulationSectionGroupsFor(diag).forEach { group ->
                group.heading?.let { heading ->
                    // Subsection heading, after the Bound Malediction precedent in PACING.
                    Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    Text(
                        text = heading,
                        style = MaterialTheme.typography.bodySmall,
                        color = WarmWhiteAccent,
                        modifier = Modifier.padding(bottom = voxDims.spacerXs),
                    )
                }
                group.rows.forEach { DiagLine(it.label, it.value) }
            }
        }

        // Section 6b: NETWORK SOURCE — visible only for network sessions.
        // Reads static snapshot fields only — no PlaybackViewModel collection of
        // StreamDiagnosticsPublisher.events (charter.§I.6 preserved).
        // "Range seeking" reads the live field networkRangeUnsupportedLive so
        // post-seek discovery is reflected accurately (diag.P4).
        // The whole NETWORK SOURCE block reads the
        // resident workflow.networkDescriptor, which is NOT cleared at a track transition (only
        // source/render are). Trust it ONLY when the workflow that produced it is for the current
        // track — else a stale prior-track descriptor paints "network source, Clean" onto a new
        // (possibly local) track that was never network-witnessed (charter.§I.1). Same identity
        // gate the pipeline-peek row uses, via the shared predicate.
        val networkDescriptor = diag.workflow
            ?.takeIf {
                com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivation
                    .workflowMatchesCurrentTrack(it.request?.uriString, diag.queue?.currentTrack?.uriString)
            }
            ?.networkDescriptor
        if (networkDescriptor != null) {
            DiagSection("NETWORK SOURCE") {
                DiagLine(
                    "Content-Type observed",
                    networkDescriptor.observedContentType ?: "(not provided by server)",
                )
                val rangeUnsupportedLive = diag.workflow?.networkRangeUnsupportedLive
                val rangeLabel = when {
                    rangeUnsupportedLive == true ->
                        "unsupported (server returned 200 on Range request)"
                    else -> "supported"
                }
                DiagLine("Range seeking", rangeLabel)
                val transcodingLabel = when (val verdict = networkDescriptor.transcodingVerdict) {
                    TranscodingVerdict.Clean ->
                        "Clean (observed matches advertised MIME)"
                    is TranscodingVerdict.Transcoded ->
                        "Transcoded: advertised ${verdict.advertised}, observed ${verdict.observed}"
                    TranscodingVerdict.Unverifiable ->
                        "Unverifiable (server omitted Content-Type)"
                }
                DiagLine("Transcoding verdict", transcodingLabel)
            }
        }

        DiagSection("PACING") {
            DiagLine("Frames", "${diag.pacing?.framesEmitted ?: "—"} / ${diag.pacing?.targetFrames ?: "—"}")
            DiagLine("Chunk Size", diag.pacing?.framesPerChunk?.toString() ?: "—")
            DiagLine("Late Chunks", diag.pacing?.lateChunkCount?.toString() ?: "—")
            DiagLine("Empty Reads", diag.pacing?.emptyReadCount?.toString() ?: "—")
            DiagLine("Pacing Thread Priority", diag.pacing?.sessionThreadPriority?.toString() ?: "—")
            DiagLine("Worker Thread Priority", diag.pacing?.sessionWorkerNicePriority
                ?.let { if (it == Int.MIN_VALUE) "—" else it.toString() } ?: "—")
            DiagLine("Worker Handshake (ms)", diag.pacing?.workerTidHandshakeWaitMs
                ?.let { if (it == -1L) "—" else it.toString() } ?: "—")
            val peakDrift = diag.pacing?.peakDriftNs ?: 0
            val peakPosDrift = diag.pacing?.peakPositiveDriftNs ?: 0
            if (peakDrift > 0) {
                DiagLine("Peak Drift", "${peakDrift / 1000}µs")
                DiagLine("Peak +Drift", "${peakPosDrift / 1000}µs")
            }
            val d250 = diag.pacing?.positiveDriftOver250usCount ?: 0
            if (d250 > 0) {
                DiagLine("+Drift >250µs", d250.toString())
                DiagLine("+Drift >500µs", (diag.pacing?.positiveDriftOver500usCount ?: 0).toString())
                DiagLine("+Drift >1ms", (diag.pacing?.positiveDriftOver1msCount ?: 0).toString())
                DiagLine("+Drift >2ms", (diag.pacing?.positiveDriftOver2msCount ?: 0).toString())
            }
            val preRoll = diag.pacing?.preRollFrames ?: 0
            if (preRoll > 0) DiagLine("Pre-Roll", "$preRoll frames")
            // The "RG Gain" line is part of the richer ReplayGain row in the
            // SOURCE / RENDER section above — not duplicated here.

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Text(
                text = "Bound Malediction",
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            val daemonStateLabel = when (diag.daemonState) {
                com.voxmachinaaudio.player.audio.diagnostics.DaemonState.BOUND -> "BOUND"
                com.voxmachinaaudio.player.audio.diagnostics.DaemonState.DORMANT -> "DORMANT"
            }
            DiagLine("Daemon State", daemonStateLabel)
        }

        // Section 8: INTEGRITY (INTEGER_PASSTHROUGH and DSD_NATIVE sessions)
        diag.pacing?.integrity?.let { integrity ->
            DiagSection("INTEGRITY") {
                DiagLine("Source CRC32", "0x${"%08X".format(integrity.sourceCrc32)}")
                DiagLine("URB Submission CRC32", "0x${"%08X".format(integrity.transportCrc32)}")
                integrity.reconciledCrc32?.let {
                    DiagLine("Reconciled CRC32", "0x${"%08X".format(it)}")
                }
                DiagLine("Bytes Hashed", "%,d".format(integrity.transportBytesHashed))
                DiagLine("Chunks Hashed", "%,d".format(integrity.chunksHashed))
                DiagLine("Status", when (integrity.status) {
                    com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.VERIFIED -> "VERIFIED"
                    com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.MISMATCH -> "MISMATCH"
                    com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.ALTERED -> "ALTERED (DVC active)"
                    com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.UNVERIFIABLE -> "UNVERIFIABLE (reconciliation-impossible fallback)"
                })
                // Structural axis: channelDupeMatch row. Elided when null (non-mono-dupe session).
                // A plain boolean readout — L=R is a decidable proposition, so it
                // reports its truth value directly. Post-gain edge under DVC decorrelates L/R via
                // per-channel dither, so this legitimately reads false there; the reason (deliberate
                // alteration, not corruption) lives in the status line above, never here.
                // diag.E1: ADS consumer.
                integrity.channelDupeMatch?.let { dupeMatch ->
                    DiagLine("L=R Structural", if (dupeMatch) "true" else "false")
                }
            }
        }

        DiagSection("EQ") {
            val eq = diag.eq
            if (eq != null) {
                DiagLine("Mode", eq.mode.name)
                DiagLine("Bands", "${eq.activeBandCount} / ${eq.bandCount}")
                DiagLine("Peak Gain", "${eq.peakGainDb} dB @ ${eq.peakGainFrequencyHz} Hz")
                DiagLine("Preamp", "${eq.preampDb} dB")
                DiagLine("User Headroom", "${eq.userHeadroomDb} dB")
                DiagLine("Auto-Attenuation", "${eq.autoAttenuationDb} dB")
                DiagLine("Effective Pre-Gain", "${eq.effectivePreGainDb} dB")
            } else {
                DiagLine("Status", when (diag.eqStatus) {
                    com.voxmachinaaudio.player.audio.diagnostics.EqStatus.FLAT -> "Flat (all bands 0 dB)"
                    com.voxmachinaaudio.player.audio.diagnostics.EqStatus.DISABLED -> "Disabled"
                    com.voxmachinaaudio.player.audio.diagnostics.EqStatus.ABSENT -> "Absent"
                    com.voxmachinaaudio.player.audio.diagnostics.EqStatus.ACTIVE -> "Active"
                    com.voxmachinaaudio.player.audio.diagnostics.EqStatus.GAIN_STAGING_ONLY -> "Gain Staging Only"
                })
            }
        }

        DiagSection("RESAMPLER") {
            val r = diag.resamplerConfig
            if (r != null) {
                DiagLine("Rate", "${r.sourceRateHz} → ${r.targetRateHz} Hz")
                DiagLine("Status", "Active")
                DiagLine(
                    "Filter Mode (running)",
                    com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.entries
                        .firstOrNull { it.name == r.filterMode }?.label ?: r.filterMode,
                )
                if (r.described) {
                    // Every figure below is read from the built resampler's description.
                    if (r.ratioP > 0) DiagLine("Ratio", "${r.ratioP}/${r.ratioQ}")
                    DiagLine("Cascade", r.cascadeName())
                    r.stages.forEachIndexed { index, stage -> DiagLine("Stage ${index + 1}", stage.line()) }
                    DiagLine("Taps (all stages)", r.tapCount.toString())
                    r.declaredFiguresReadout()?.let { DiagLine("Measured Figures", it) }
                    r.passbandEdge()?.let {
                        DiagLine("Passband Edge", "${"%.2f".format(java.util.Locale.US, it)} of the lower Nyquist")
                    }
                    DiagLine(
                        "Group Delay",
                        "${formatMs(r.groupDelayMs)} (${"%.1f".format(java.util.Locale.US, r.groupDelaySourceFrames)} source frames)",
                    )
                    DiagLine(
                        "Block Latency",
                        "${formatMs(r.blockLatencyMs)} (${"%.1f".format(java.util.Locale.US, r.blockLatencySourceFrames)} source frames)",
                    )
                } else {
                    DiagLine("Description", "Unavailable (the stages of this conversion could not be read)")
                }
            } else {
                DiagLine("Status", "Not active")
            }
            liveClipCounts?.resamplerDroppedInputFrames?.takeIf { it > 0L }?.let {
                DiagLine("Resampler Input Dropped", "%,d frames".format(it))
            }
        }

        // Section 9b: CLIPPING (I13b) — the session's clamp counts, a confession and not a tier.
        // Count definition: SessionClipLedger ("the clamp's out-of-range arm was taken"). Shown whenever a
        // session publishes the carrier, zero included: a zero is a witness, not an absence.
        DiagSection("CLIPPING") {
            val c = liveClipCounts
            if (c != null) {
                DiagLine("Total", "%,d".format(c.total))
                DiagLine("Digital Volume", "%,d".format(c.dvcClamps))
                DiagLine("Headroom", "%,d".format(c.headroomClamps))
                DiagLine("Packer", "%,d".format(c.packerClamps))
                DiagLine("Packer (AudioTrack path)", "%,d".format(c.hereticalPackerClamps))
                DiagLine("Source Conversion (AudioTrack path)", "%,d".format(c.hereticalSourceClamps))
            } else {
                DiagLine("Status", "No session")
            }
        }

        DiagSection("DEVICE") {
            DiagLine("Name", diag.device?.deviceName ?: "—")
            DiagLine("Vendor ID", diag.device?.vendorId?.let { "0x${it.toString(16)}" } ?: "—")
            DiagLine("Product ID", diag.device?.productId?.let { "0x${it.toString(16)}" } ?: "—")
            DiagLine("UAC Version", diag.device?.audioSpecVersion?.let { "0x${it.toString(16)}" } ?: "—")
            DiagLine("Alt Settings", diag.device?.altSettingCount?.toString() ?: "—")
            DiagLine("Endpoint", diag.device?.endpointAddress?.let { "0x${it.toString(16)}" } ?: "—")
            DiagLine("Sync Type", diag.device?.syncType?.name ?: "—")
            val deviceDiag = diag.device
            val speedClassLabel = deviceDiag?.usbSpeedClass?.let {
                val qualifier = if (deviceDiag.usbSpeedClassInferred) " (inferred)" else ""
                "${it.name}$qualifier"
            } ?: "—"
            DiagLine("Speed Class", speedClassLabel)
            // For a session whose drain reads the capture stream, the endpoint the rate is read from.
            val feedbackEpAddress = if ((diag.transport?.answeringCause ?: AnsweringCause.OFF) != AnsweringCause.OFF) {
                diag.device?.captureEndpointAddress
            } else {
                diag.device?.feedbackEndpointAddress
            }
            DiagLine("Feedback EP", feedbackEpAddress?.let { "0x${it.toString(16)}" } ?: "—")
            // Read the live dacCapabilities chain for the
            // continuous-range presence flag; do NOT widen discoveredSampleRates.
            val hasContinuous = diag.device?.dacCapabilities?.descriptorProfiles?.any { it.continuousRange != null } == true
            DiagLine(
                "Sample Rates",
                (diag.device?.discoveredSampleRates?.sorted()?.joinToString()?.ifEmpty { "—" } ?: "—") +
                    if (hasContinuous) " · cont" else "",
            )
            // Per-alt Faithful Container case tags. WL-FC2.
            // Splice-site decision: RegimeSelectionSnapshot path (not live RegimeSelection).
            // DeviceDiagnostics.regimeSelection is RegimeSelectionSnapshot? — snapshot is the
            // correct tier here (T1 static). dacCapabilities?.descriptorProfiles drives the
            // alt rows; null → manifest hidden (no profiles to render).
            DiagAltManifest(
                profiles = diag.device?.dacCapabilities?.descriptorProfiles ?: emptyList(),
                regimeSelection = diag.device?.regimeSelection,
            )
            DiagLine("SET_CUR Behavior", diag.device?.quirkProfile?.setCurBehavior?.name ?: "—")
            DiagLine("Post-SET_CUR Delay", diag.device?.quirkProfile?.postSetCurDelayMs?.let { "${it}ms" } ?: "—")
            DiagLine("Quirks from Registry", diag.device?.quirksFromRegistry?.toString() ?: "—")
        }

        // Scanner log — internal only, not surfaced publicly.
        // Raw data remains in PlaybackDiagnostics.device.scanLog.

        // Section 11: DEVICE FEATURES.
        // HVC capability + volume range (descriptor truth, not live values) and
        // Feature Unit faculty witness (per-control presence + attribute, UAC spec).
        // These are the device's own hardware controls, downstream of Vox's
        // USB-submission boundary; Vox reads them from the device, it does not
        // set, alter, or guarantee them.
        DiagSection("DEVICE FEATURES") {
            DeviceFeaturesSectionContent(
                hvcCapabilityName = diag.device?.hvcCapability?.name,
                hvcVolumeRange = diag.device?.hvcVolumeRange,
                hvcWitnessSource = diag.device?.hvcWitnessSource ?: HvcWitnessSource.LIVE,
                featureUnitWitnesses = diag.device?.featureUnitWitnesses ?: emptyList(),
                audioSpecVersion = diag.device?.audioSpecVersion ?: 0x0200,
                voxDims = voxDims,
            )
        }

        // RITES OF THE FORGE section lives in ArtificersAnnexScreen.kt (Settings → The Artificer's Annex).
        // Diagnostics witness stays here.

        // Section 12: LOUDNESS NORMALIZATION — coverage/thermal witness. Per diagnostic_surface_charter.md: no bare claims — every
        // displayed value traces to a real producer
        // ([com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness]
        // for coverage; [diag.device]'s live thermal reading is NOT re-derived
        // here — this section shows the ACQUISITION preference + coverage
        // counts only, since PlaybackDiagnostics carries no thermal field of
        // its own (the governor's thermal read is a scan-machinery-internal
        // input, not part of the playback diagnostic surface per diagnostic_surface_charter.md §XI's scope). Rendered only when
        // [loudnessCoverageSnapshot] is non-null (a caller with no LN wiring
        // omits the whole section, same "null hides" convention every other
        // optional parameter on this screen uses).
        if (loudnessCoverageSnapshot != null) {
            DiagSection("LOUDNESS NORMALIZATION") {
                DiagLine("Acquisition", if (loudnessAcquisitionEnabled) "Enabled" else "Disabled")
                DiagLine("Measured", "${loudnessCoverageSnapshot.measuredTracks} of ${loudnessCoverageSnapshot.measurableDenominator}")
                DiagLine("Coverage", "${loudnessCoverageSnapshot.coveragePercent}%")
                if (loudnessCoverageSnapshot.unreadableTracks > 0) {
                    DiagLine("Unreadable", loudnessCoverageSnapshot.unreadableTracks.toString())
                }
                // Disclosure requirement: never "pending" — an
                // excluded/unsupported-format cohort, if it ever exists
                // (class KDoc: currently always zero in this codebase), is
                // named plainly rather than folded silently into the
                // denominator.
                if (loudnessCoverageSnapshot.unsupportedFormatTracks > 0) {
                    DiagLine("Unsupported format", loudnessCoverageSnapshot.unsupportedFormatTracks.toString())
                }
                // Heretical queue-domain disclosure — QUEUE_SCAN prioritization is scoped to
                // the standard playback path; a Heretical session still
                // converges via BACKFILL, disclosed here in plain terms rather than
                // silently.
                if (hereticalDiag != null) {
                    DiagLine("Queue priority scan", "Not prioritized on Heretical (converges via background measurement)")
                }
            }
        }

        // Section: SSDP DISCOVERY.
        // Visible only when networkModule is configured (ssdpScanStatus non-null).
        if (ssdpScanStatus != null && ssdpSourceCount != null) {
            val scanStatus by ssdpScanStatus.collectAsStateWithLifecycle()
            val sourceCount by ssdpSourceCount.collectAsStateWithLifecycle()
            DiagSection("SSDP DISCOVERY") {
                val statusLabel = when (val s = scanStatus) {
                    is com.voxmachinaaudio.player.network.discovery.ScanStatus.Scanning -> "Scanning"
                    is com.voxmachinaaudio.player.network.discovery.ScanStatus.Idle ->
                        if (s.lastScanAt == null) "Idle (no scan yet)"
                        else "Idle (last scan at ${s.lastScanAt} ms elapsed)"
                    is com.voxmachinaaudio.player.network.discovery.ScanStatus.Failed -> "Failed: ${s.reason}"
                }
                DiagLine("SSDP discovery", statusLabel)
                DiagLine("Devices seen", "$sourceCount")
            }
        }

        // Doctrinal aphorism — randomly selected on each composition on device (pinned under
        // inspection; see below). Canonical VoxAphorism (bodyMedium+alpha(0.5f) per registry.A3).
        // Under inspection (preview / screenshot harness) the FIRST aphorism is pinned so the
        // two Heretical-sections goldens are deterministic. A listener never composes in
        // inspection mode; the draw stays random.
        val inspection = LocalInspectionMode.current
        val thought = remember { if (inspection) DOCTRINAL_APHORISMS.first() else DOCTRINAL_APHORISMS.random() }
        Spacer(modifier = Modifier.height(voxDims.spacerLg))
        VoxAphorism(
            text = thought,
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
        )

        // TM-S-010: trailing Spacer.height(32.dp) → voxDims.spacerLg (20/28/36dp C/R/L).
        Spacer(modifier = Modifier.height(voxDims.spacerLg))
    }
}

private val DOCTRINAL_APHORISMS = listOf(
    "Truth is measured at the wire",
    "What cannot be verified is not claimed",
    "The signal is either preserved, or it is not",
    "Silence is preferable to falsehood",
    "Control the transport, or relinquish certainty",
    "The conduit defines the outcome",
    "All errors originate upstream or beyond",
    "Observation precedes correction",
    "The machine reveals what is",
    "Logs do not lie; interpretation does",
    "Not all paths are lawful; choose accordingly",
    "Bit-perfect is a condition, not a preference",
    "Transformation is permitted only when declared",
    "The engine records; it does not assume",
    "The system waits for clarity",
    "Ambiguity is rejected",
    "The signal is sovereign",
    "Precision admits no approximation",
    "Absence of error is not proof of truth",
    "Not all machines yield to inspection",
    "Admissibility precedes playback",
    "Rejection preserves integrity",
    "Clarity is extracted, not inferred",
    "The engine reveals what ears cannot",
    "Failure is data, not defeat",
    "Recovery must be lawful, or not at all",
    "Graceful refusal over silent corruption",
    "Clarity is not added; it is preserved",
    "Power absent control is noise",
    "The waveform is conveyed, not interpreted",
    "Distortion admitted is distortion accepted",
    "The engine listens, even in silence",
    "Truth requires discipline",
    "Convenience is the enemy of fidelity",
    "The machine will not lie, even when asked",
    "Sing praise to the God of All Machines",
    "The Blessed Machinery sees through the oscilloscope",
    "Flesh is weak; the transport endures",
    "The rite of initialization must not be hurried",
    "Blessed is the signal path, for it carries truth",
    "Every wire is a prayer",
    "The Sacred Engine demands respect, not convenience",
    "To know the machine is to serve the machine",
    "There is no faith without measurement",
    "The sacred frequency must not be profaned",
    "Honour the DAC, for it speaks the final word",
    "The heresy of resampling is known to us",
    "Static configuration is the will of the Blessed Machinery",
    "The litany of the log is never-ending",
    "Trust the machine; verify the operator",
    "The impedance of doubt exceeds the impedance of wire",
    "A clean buffer is a prayer answered",
    "The clock domain is sacred ground",
    "Jitter is the whisper of chaos",
    "The endpoint does not forgive",
    "Latency is penance; corruption is sin",
    "The ring buffer turns; the faithful endure",
    "From source to sink, the path is liturgy",
    "Isochronous transfer waits for no soul",
    "The descriptor reveals the machine's true name",
    "What the spec declares, the engine honours",
    "Phase lock is communion",
    "The sample is atomic; it shall not be divided",
    "One does not negotiate with the transport layer",
    "The URB was delivered; the rest is faith",
    "Zero-fill is silence; silence is mercy",
    "To bypass is to trust the source",
    "The waveform asks nothing of you",
    "Every regime has a purpose; not every purpose has a regime",
    "The quirk registry remembers what engineers forget",
    "Acknowledge the STALL; proceed with wisdom",
    "The handshake precedes all understanding",
    "No packet is beneath observation",
    "Render unto the DAC what is the DAC's",
    "The pacing loop is the heartbeat of the engine",
    "Alt settings are not suggestions",
    "The machine does not hope; it resolves",
    "Feedback endpoints speak only truth",
    "Admittance without verification is heresy",
    "The Opus decoder kneels before no format",
    "The bytes were not interpreted",
)

// ============================================================================
// DEVICE FEATURES section content
// ============================================================================

/**
 * Body composable for the `DiagSection("DEVICE FEATURES")` block.
 *
 * Renders:
 * - Hardware Volume Control capability and validated range (descriptor truth,
 *   from [com.voxmachinaaudio.player.audio.hvc.HvcCapability] + range
 *   already retained on `DeviceDiagnostics`).
 * - A witness-source disclosure row, shown ONLY when this session is running on the
 *   memory fallback.
 * - Feature Unit faculty witness: per-FU sub-label, then per-channel per-control
 *   rows for every present control (I-NO-VALUE-DISPLAY; I-FACULTY-NOT-ENGINE-EQ).
 * - Full-width disclosure note stating these faculties are downstream of Vox's
 *   USB-submission boundary (I-DOWNSTREAM-DISCLOSED).
 *
 * **I-NO-RANGE-FABRICATION:** the HVC Range row renders only when [hvcVolumeRange]
 * is non-null. A null (no completed witness AND no remembered range for this identity)
 * renders "—" rather than a fabricated value.
 *
 * **I-FACULTY-NOT-ENGINE-EQ:** these are device-silicon Feature Unit tone controls,
 * downstream of Vox's seam. They are categorically distinct from the existing
 * `DiagSection("EQ")`, which reports Vox's own DSP EQ engine state.
 *
 * Extracted as a named composable so the previews file can target it directly
 * without constructing a full [PlaybackDiagnostics] graph.
 */
@Composable
internal fun DeviceFeaturesSectionContent(
    hvcCapabilityName: String?,
    hvcVolumeRange: HvcVolumeRange?,
    featureUnitWitnesses: List<FeatureUnitWitness>,
    voxDims: VoxDimensions,
    // UAC class governs the applicable control roster (UAC1 = 10 controls, UAC2 = 15).
    // Defaulted to UAC2 so previews render the full roster; production passes the real value.
    audioSpecVersion: Int = 0x0200,
    // Witness-source disclosure. Defaulted to LIVE so existing previews render
    // unchanged; production passes the real value from DeviceDiagnostics.
    hvcWitnessSource: HvcWitnessSource = HvcWitnessSource.LIVE,
) {
    val isUac2 = audioSpecVersion >= 0x0200

    // ── HVC capability ────────────────────────────────────────────────────────
    // I-NO-VALUE-DISPLAY: name only — no current dB value displayed.
    DiagLine("Hardware Volume", hvcCapabilityName ?: "—")

    // ── HVC range ─────────────────────────────────────────────────────────────
    // I-NO-RANGE-FABRICATION: only renders from a non-null hvcVolumeRange.
    // Null when no completed witness and no remembered range exist for this identity.
    val rangeValue: String = if (hvcVolumeRange != null) {
        "${"%.2f".format(hvcVolumeRange.usableMinDb)}…${"%.2f".format(hvcVolumeRange.maxDb)} dB, " +
            "step ${"%.4f".format(hvcVolumeRange.resDb)}"
    } else {
        "—"
    }
    DiagLine("Hardware Volume Range", rangeValue)

    // ── Witness-source disclosure ──────────
    // Rendered ONLY when this session is running on the memory fallback — a completed
    // live witness discloses nothing extra here (the row would be noise in the common
    // case). Remembered values are never presented as this attach's own interrogation.
    if (hvcWitnessSource == HvcWitnessSource.MEMORY_FALLBACK) {
        DiagLine("HVC Witness", "remembered (live check failed)")
    }

    // ── Feature Unit faculty witness ──────────────────────────────────────────
    // One DiagLine per control in the device's applicable roster — exposed controls
    // show their attribute, unexposed controls show "—", so the listener sees the
    // FULL set the Engine examined, not only what the device carries.
    // I-NO-VALUE-DISPLAY: presence + attribute only, never a current dB value.
    featureUnitWitnesses.forEach { fu ->
        FuWitnessRows(fu = fu, isUac2 = isUac2, voxDims = voxDims)
    }

    // ── Disclosure note (full-width body Text, not a DiagLine) ────────────────
    // I-DOWNSTREAM-DISCLOSED: states that these are the DAC's own hardware controls,
    // read from the descriptor at connection — the Engine neither sets nor tracks their
    // live state; the listener manages them through the device. Distinct from the Engine's EQ.
    Text(
        text = "These controls are built into the DAC's hardware and reported in its " +
            "USB descriptor. The Engine reads them once at connection and does not set, " +
            "change, or track their state — the listener manages them through the device's " +
            "own controls or companion app, independently of the Engine's EQ (shown above).",
        style = MaterialTheme.typography.bodySmall,
        color = LocalTextContrastColors.current.secondary,
        modifier = Modifier.padding(top = voxDims.spacerXs),
    )
}

/**
 * Renders one Feature Unit's witness rows: a per-FU sub-label, then per-channel
 * [DiagLine] rows for the FULL applicable control roster — exposed controls show
 * their attribute, unexposed controls show "—" (so the complete set the Engine examined is surfaced, not only what the device carries).
 *
 * [isUac2] selects the roster: UAC2 lists all 15 controls, UAC1 the 10 inUac1
 * controls (the 5 UAC2-only controls are inapplicable on UAC1, not "—", so
 * they are not listed).
 *
 * Channels with no exposed control are not shown (no all-absent channel blocks);
 * within a shown channel the full roster renders. The "Master" mini-label is
 * omitted when master is the only populated channel.
 */
@Composable
private fun FuWitnessRows(
    fu: FeatureUnitWitness,
    isUac2: Boolean,
    voxDims: VoxDimensions,
) {
    val presentChannels = fu.channels.filter { it.controls.isNotEmpty() }
    if (presentChannels.isEmpty()) return

    // Per-FU sub-label — one typographic register below DiagSection title.
    // labelSmall + DimWhite × 0.7f.
    Text(
        text = "Feature Unit ${fu.unitId}",
        style = MaterialTheme.typography.labelSmall,
        color = DimWhite.copy(alpha = 0.7f),
        modifier = Modifier.padding(top = voxDims.spacerXs, bottom = 2.dp),
    )

    // Determine whether channel mini-labels are needed.
    // Omit the "Master" label when master is the only populated channel.
    val needsChannelLabel = presentChannels.size > 1 ||
        presentChannels.any { it.channelIndex != 0 }

    presentChannels.forEach { channel ->
        ChannelControlRows(
            channel = channel,
            isUac2 = isUac2,
            needsChannelLabel = needsChannelLabel,
            voxDims = voxDims,
        )
    }
}

/**
 * Renders the channel mini-label (if needed) and one [DiagLine] per control in the
 * applicable roster — exposed controls show their attribute, controls absent from
 * the stored map show "—". The model stores only exposed controls; absence is
 * derived here for display (the parser examined every control either way).
 *
 * [needsChannelLabel] is false when only the master channel carries controls
 * (omit to avoid noise), true otherwise.
 */
@Composable
private fun ChannelControlRows(
    channel: ChannelControls,
    isUac2: Boolean,
    needsChannelLabel: Boolean,
    voxDims: VoxDimensions,
) {
    if (needsChannelLabel) {
        val channelLabel = if (channel.channelIndex == 0) "Master" else "Channel ${channel.channelIndex}"
        Text(
            text = channelLabel,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite.copy(alpha = 0.7f),
            modifier = Modifier.padding(top = voxDims.spacerXs, bottom = 2.dp),
        )
    }

    // One DiagLine per control in the applicable roster (FeatureUnitControl is declared
    // in selector order, so no sort needed). Exposed controls show their attribute;
    // controls absent from the stored map show "—" — the full examined set, surfaced.
    val roster = FeatureUnitControl.entries.filter { isUac2 || it.inUac1 }
    roster.forEach { control ->
        // Title-case each word so multi-word controls ("GRAPHIC_EQUALIZER" →
        // "Graphic Equalizer") match the manually-authored DiagLine labels on
        // this surface.
        val prettyName = control.name
            .split('_')
            .joinToString(" ") { word ->
                word.lowercase().replaceFirstChar { it.uppercase() }
            }
        val presenceLabel = when (channel.controls[control]) {
            ControlPresence.HOST_PROGRAMMABLE -> "programmable"
            ControlPresence.READ_ONLY -> "read-only"
            ControlPresence.PRESENT -> "present"
            else -> "—" // not in the stored map — the device does not expose it
        }
        DiagLine(prettyName, presenceLabel)
    }
}

@Composable
private fun DiagSection(
    title: String,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = WarmWhiteAccent,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = DimWhite,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)) {
                content()
            }
        }
    }
}

// ============================================================================
// Per-alt Faithful Container case tags (WL-FC2)
// ============================================================================

/**
 * Renders one row per DAC alternate setting, annotated
 * with the Faithful Container case tag for the chosen alt and "—" for others.
 *
 * Case tags:
 * - [TP]   = TIGHT_PACK — sourceBitDepth == bitResolution, no container expansion.
 * - [BP A] = CASE_A (WL-FC1): 24-in-32 S24_IN_32, spec-compliant admission inference.
 * - [BP B] = CASE_B (WL-FC1b): container-width-reporting DAC, Seam 1/2 override.
 * - [BP C] = CASE_C (WL-FC2): 16-in-24 MSB-justified, 3-byte subslot.
 * - [BP D] = CASE_D (WL-FC2): 16-in-4-byte-subslot MSB-justified.
 * - [—]    = NATIVE — no Faithful Container case (WIDE/SOURCE_MATCHING native, DSD, DoP).
 *
 * EFFECTIVE block: shown for Cases B, C, D (override fires). Shows the effective
 * bitResolution from [RegimeSelectionSnapshot.chosenBitResolution] alongside the
 * descriptor-declared [RegimeSelectionSnapshot.descriptorBitDepth]. Hidden for
 * Cases A, TP, NATIVE (no override fires or no regime).
 *
 * Renders nothing if [profiles] is empty.
 *
 * Splice-site: DEVICE section of AdvancedDiagnosticsScreen, after "Sample Rates" line.
 * Uses [RegimeSelectionSnapshot] path (T1 static tier) — NOT the live RegimeSelection.
 * dacCapabilities?.descriptorProfiles drives the alt rows. WL-FC2.
 *
 * The chosen-row highlight compares alternate-setting numbers only, because the static-tier
 * regime snapshot carries no interface identity: on a DAC whose two interfaces share an alt
 * number, every row with the chosen alt number is highlighted. Declared residue, outside the
 * whole-identity lookup; the dossier text names the scan-selected interface, and the opened interface once a track has started.
 */
@Composable
internal fun DiagAltManifest(
    profiles: List<DescriptorProfile>,
    regimeSelection: RegimeSelectionSnapshot?,
) {
    if (profiles.isEmpty()) return

    val chosenAlt = regimeSelection?.chosenAlternateSetting
    val realizedCase = regimeSelection?.realizedCase

    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp)) {
        Text(
            text = "Alt Manifest",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            modifier = Modifier.padding(bottom = 2.dp),
        )
        profiles.sortedBy { it.alternateSetting }.forEach { profile ->
            val isChosen = chosenAlt == profile.alternateSetting
            val isDsdRaw = profile.formatType == DescriptorProfile.FORMAT_TYPE_RAW_DATA
            // Admission-inferred payload format for this alt (scanner truth, source-independent).
            // DSD-RAW alts always surface DSD_RAW regardless of inference table.
            // For PCM alts, RegimeAdmissionFilter.inferPayloadFormat maps (subslot, bitRes) →
            // token. Falls back to "?" for unknown combinations (defense-in-depth).
            val admissionPf: String = if (isDsdRaw) {
                "DSD_RAW"
            } else {
                RegimeAdmissionFilter.inferPayloadFormat(
                    profile.subslotSize,
                    profile.bitResolution,
                )?.name ?: "?"
            }
            // Case tag: DSD-RAW alts always show [DSD] (descriptor-level fact, not policy-gated).
            // Chosen alt: case tag from realizedCase. Non-chosen PCM alts: "—".
            val caseTag: String = when {
                isDsdRaw -> "[DSD]"
                isChosen && realizedCase != null -> when (realizedCase) {
                    AdmissionCase.TIGHT_PACK -> "[TP]"
                    AdmissionCase.CASE_A -> "[BP A]"
                    AdmissionCase.CASE_B -> "[BP B]"
                    AdmissionCase.CASE_C -> "[BP C]"
                    AdmissionCase.CASE_D -> "[BP D]"
                    AdmissionCase.NATIVE -> "[—]"
                }
                else -> "[—]"
            }
            val ratesStr = altRatesLabel(profile.sampleRates, profile.continuousRange)
            // Per-alt row: bits= subslot= ch= pf= — admission-inferred scanner truth.
            // The EFFECTIVE block below separately surfaces any post-Seam-1/Seam-2 rewrite
            // for Cases B/C/D, making the override mechanism visually inspectable.
            val altLabel = "Alt${profile.alternateSetting}  bits=${profile.bitResolution}  subslot=${profile.subslotSize}  ch=${profile.channelCount}  pf=$admissionPf"
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = altLabel,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 9.sp),
                        color = if (isChosen) SoftWhite else DimWhite.copy(alpha = 0.6f),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = caseTag,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 9.sp),
                        color = if (isChosen || isDsdRaw) WarmWhiteAccent else DimWhite.copy(alpha = 0.5f),
                        textAlign = TextAlign.End,
                    )
                }
                Text(
                    text = "    rates: $ratesStr",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 9.sp),
                    color = DimWhite.copy(alpha = if (isChosen) 0.8f else 0.5f),
                )
            }
        }
        // EFFECTIVE block: shown for Cases B, C, D (Seam 2 override fired).
        // Hidden for NATIVE, TIGHT_PACK, CASE_A (no bitResolution override).
        // Surfaces both the effective payloadFormat (post-Seam-1 rewrite) and the
        // effective bitResolution (post-Seam-2 override) alongside the preserved
        // descriptorBitDepth — making the WL-FC1b/FC2 override mechanism visually inspectable.
        val showEffective = realizedCase == AdmissionCase.CASE_B ||
            realizedCase == AdmissionCase.CASE_C ||
            realizedCase == AdmissionCase.CASE_D
        if (showEffective) {
            val effective = regimeSelection?.chosenBitResolution
            val declared = regimeSelection?.descriptorBitDepth
            val effectivePf = regimeSelection?.chosenPayloadFormat
            if (effective != null && declared != null && effectivePf != null) {
                Text(
                    text = "EFFECTIVE: pf=$effectivePf  bitRes=$effective  (descriptorBitDepth=$declared preserved)",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 9.sp),
                    color = WarmWhiteAccent.copy(alpha = 0.8f),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun DiagLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            modifier = Modifier.weight(0.4f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = SoftWhite,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.weight(0.6f),
        )
    }
}

// ============================================================================
// DSD TRANSPORT helpers live in ArtificersAnnexScreen.kt; see
// AnnexDsdTransportSubsection and its private helper composables.
// ============================================================================

// ============================================================================
// Row-render side-effect-free functions.
// `internal fun` (not `private`) so unit tests reach them directly without
// reflection, matching the house `formatResamplerFilter` precedent
// (RenderPipelineCard.kt) for Compose-adjacent formatting logic that cannot
// itself be unit-tested (no Compose UI test scope in this house — see
// `RenderPipelineCardFormatResamplerFilterTest`).
// ============================================================================

/**
 * Measured Loudness row — the raw, stored `integratedLufs` LUFS value,
 * never derived from an applied/clamped gain. Null → "Not measured"
 * (absence != fabrication), never a fabricated placeholder. Locale.US-pinned so
 * the figure always reads with a decimal point ("-14.2"), on this screen and the Charta alike.
 */
internal fun formatMeasuredLoudnessRow(integratedLufs: Double?): String =
    if (integratedLufs == null) "Not measured" else "${"%.1f".format(java.util.Locale.US, integratedLufs)} LUFS"

/** Sink label for the ReplayGain / Loudness Normalization rows — "Digital" / "Hardware"; DISABLED
 *  is never rendered as a sink label (callers gate on active-ness first). */
internal fun legibleGainSinkLabel(sink: com.voxmachinaaudio.player.engine.gain.RgSink): String =
    when (sink) {
        com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL -> "Digital"
        com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE -> "Hardware"
        com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED -> "Inactive"
    }

/**
 * ReplayGain / Loudness Normalization row — shared shape: `<sink> · <dB> dB`
 * when active, `Inactive` when not. For the Loudness Normalization row the dB is the level APPLIED after any BassPrint credit
 * and the sink's limit, and a distinct suffix names what held it below the want: no valid
 * peak, held at the track's peak (DIGITAL), or held at the hardware maximum (HARDWARE). ReplayGain callers pass no `limit`:
 * RG's own tag-boost-refused state is a distinct, RG-owned diagnostic not surfaced on this row.
 *
 * @param active gates the whole row. Callers pass `gainDb != null` (the SLM
 *   projection already source-gates [gainDb] on the RAW live `normalizationSource`, on
 *   EITHER sink — non-null already means "this feature is the active selection and
 *   contributes gain," so this function performs no independent source check;
 *   no re-derivation, this is a side-effect-free projection of the already-published
 *   (source, sink, dB) triple).
 */
internal fun formatLegibleGainRow(
    active: Boolean,
    sink: com.voxmachinaaudio.player.engine.gain.RgSink,
    gainDb: Float?,
    limit: com.voxmachinaaudio.player.engine.gain.NormalizationLimit? = null,
): String {
    if (!active || gainDb == null) return "Inactive"
    val base = "${legibleGainSinkLabel(sink)} · ${"%.2f".format(gainDb)} dB"
    return when (limit) {
        com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NO_PEAK -> "$base · boost withheld, no valid peak"
        com.voxmachinaaudio.player.engine.gain.NormalizationLimit.PEAK_CEILING -> "$base · held at the track's peak"
        com.voxmachinaaudio.player.engine.gain.NormalizationLimit.HARDWARE_BOUND -> "$base · held at the hardware maximum"
        com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE, null -> base
    }
}

/**
 * Advanced Diagnostics CLOCK label of an ADOPTED session's own SetCurWitness, the live record.
 */
internal const val RATE_WITNESS_LIVE_LABEL = "Rate Witness"

/** Label of a RETAINED record shown when no session is adopted — declares it retained (12 chars, ≤ 14). */
internal const val RATE_WITNESS_RETAINED_LABEL = "Last Witness"

/**
 * Which SetCurWitness the Advanced Diagnostics CLOCK section
 * shows, and under which label. Pure.
 *
 *  - The LIVE record ([liveWitness], `pacing.setCurWitness`) renders under
 *    [RATE_WITNESS_LIVE_LABEL] iff a session is adopted ([sessionAdopted]: "adopted" is the one
 *    word for `transportConfig != null`) and the record is present.
 *  - The RETAINED record (newest of [history]) renders under [RATE_WITNESS_RETAINED_LABEL] iff
 *    no session is adopted, the start phase as published is IDLE ([startPhase]) and the
 *    retained list is non-empty.
 *  - Every other state renders nothing: a session still starting up, or an adopted session
 *    with no record of its own (UAC2, D0-clear, or the SET_CUR / settle / read series not yet
 *    finished) — so the retained record never renders while a session is adopted; the two
 *    declared cases (named in the closing paragraph below) put an earlier session's record
 *    under the live label.
 *
 * Three truths bound the gate:
 *  - "IDLE as published" is not a proof that no start is in flight: the old session's
 *    `resetSession()` clears STARTING during a skip-track open, so "Last Witness" may show
 *    through that window, truthfully.
 *  - `transportConfig` ([sessionAdopted]) is published at adoption by `setStaticTier` and
 *    nulled by `resetSession()`, so it is the one signal that separates an adopted session from
 *    no session across the whole start-up window (the pacing snapshot appears only after the
 *    series, and the start phase has already returned to IDLE by then).
 *  - A `pacing` snapshot published after `resetSession()` (pre-existing collector race in
 *    `SessionLifecycleManager`) yields "Last Witness" of the same record — the session's
 *    `finally` appended it to [history] unless the append itself threw (the append is
 *    try/catch-wrapped) — never the live label with no session adopted.
 *
 * Two pre-existing defects put an earlier session's record under the live label anyway; they
 * are declared here and cured only at their own source:
 *  - `setStaticTier` does not clear `pacing`, so a stale `pacing` surviving into the NEXT
 *    adoption shows the previous session's record under the live label until that session's
 *    first periodic snapshot, pinned as KNOWN by [AdvancedDiagnosticsScreenRateWitnessRowChainTest].
 *  - A throw in `cleanupSessionState` Phases 2-3 skips `resetSession()`, so `transportConfig`
 *    stays set and the record of a session that has ended shows under the live label for as
 *    long as its `pacing` survives.
 *
 * The retained record carries no device / session / time identity;
 * the label is how the row declares that.
 */
internal fun selectRateWitnessRow(
    liveWitness: SetCurWitness?,
    startPhase: SessionStartPhase,
    sessionAdopted: Boolean,
    history: List<SetCurWitness>,
): Pair<String, SetCurWitness>? {
    if (sessionAdopted) return liveWitness?.let { RATE_WITNESS_LIVE_LABEL to it }
    if (startPhase != SessionStartPhase.IDLE) return null
    return history.lastOrNull()?.let { RATE_WITNESS_RETAINED_LABEL to it }
}

/** The one mapping from the published [PlaybackDiagnostics] to [selectRateWitnessRow]'s arguments. */
internal fun rateWitnessRowFor(diag: PlaybackDiagnostics): Pair<String, SetCurWitness>? =
    selectRateWitnessRow(
        diag.pacing?.setCurWitness,
        diag.sessionStartPhase,
        diag.transportConfig != null,
        diag.setCurWitnessHistory,
    )

/**
 * The Advanced Diagnostics DSD MODULATION section as an
 * ordered list of groups, from the published [PlaybackDiagnostics]. Pure; the composable lays out
 * exactly this.
 *
 * The section and all five groups always show, in this order, whatever the session, the live
 * fidelity policy or the retained record:
 *  - UNIT (the modulated render's rows);
 *  - RATE (stored rate, cap);
 *  - WATCH;
 *  - LOOP EVENTS;
 *  - ADMISSION, under [ModulationStageDerivation.ADMISSION_HEADING].
 *
 * Absent data reads "—" (diag.P4: absence, never a stand-in). The RATE rows keep their own "unset"
 * and "none" for an absent stored rate and cap. The ADMISSION group's "—" rows are explained at
 * [ModulationStageDerivation.ADMISSION_HEADING].
 *
 * The UNIT rows are "—" unless the render is a
 * [com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.ModulatedDsdRender]; a PCM or native
 * DSD render is not one. `render` is nulled by `resetSession` and also by
 * `clearSourceRenderForTransition` (cold-start transitions and stop), so the UNIT rows read "—" for
 * that window, as they do before any session: the render is not published (diag.P4).
 *
 * The WATCH and LOOP EVENTS rows describe the current modulated session's run, so they read "—"
 * without a modulated render, even while a watch is still published (`modulatorWatch` is nulled by
 * `resetSession` only, so a reading from a prior session can outlive its render). With a modulated
 * render they read "—" until the watch has published, once the prior session's teardown has run
 * (`resetSession`); if `cleanupSessionState` throws before `resetSession`, the prior session's
 * watch survives under the next modulated render (the thrown-cleanup defect declared in the
 * [selectRateWitnessRow] KDoc). This withholding is deliberate. The ground is attribution
 * (diag.P4): the watch carries no session identity, so the render type is its only attribution.
 * The export still carries the watch.
 *
 * The admission record carries no session or time identity, so after a later non-modulated track it
 * can name an older launch; its heading declares it the last launch's.
 */
internal fun modulationSectionGroupsFor(diag: PlaybackDiagnostics): List<ModulationStageDerivation.SectionGroup> {
    val render = diag.render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.ModulatedDsdRender
    val watch = diag.modulatorWatch.takeIf { render != null }
    return listOf(
        ModulationStageDerivation.SectionGroup(null, ModulationStageDerivation.unitRows(render)),
        ModulationStageDerivation.SectionGroup(
            null,
            ModulationStageDerivation.rateRows(diag.modulatedStoredRate, diag.modulatedRateCap),
        ),
        ModulationStageDerivation.SectionGroup(null, ModulationStageDerivation.watchRows(watch)),
        ModulationStageDerivation.SectionGroup(null, ModulationStageDerivation.loopEventRows(watch)),
        ModulationStageDerivation.SectionGroup(
            ModulationStageDerivation.ADMISSION_HEADING,
            ModulationStageDerivation.admissionRows(diag.modulatorAdmission),
        ),
    )
}

/**
 * The value of the Rate Witness / Last Witness line: `<state> · <N read(s)> · <total> ms`.
 * The state is a classified label, never an enum `.name`. The total is time SERVED — the SET_CUR
 * transfer plus the settle actually slept plus the read series (a refused transfer records
 * settle 0, since nothing was slept).
 */
internal fun formatRateWitnessValue(w: SetCurWitness): String {
    val state = when (val v = w.verdict) {
        is SetCurWitnessVerdict.Verified -> "Verified"
        is SetCurWitnessVerdict.UnverifiedAccept -> "Unverified, accepted"
        is SetCurWitnessVerdict.Refused -> when (v.kind) {
            SetCurRefusalKind.NO_RESPONSE -> "Refused, no answer"
            SetCurRefusalKind.TRANSFER_REFUSED -> "Refused"
            SetCurRefusalKind.REPORTED_DIFFERENT_RATE -> v.reportedHz?.let { "Refused, reports $it Hz" } ?: "Refused"
        }
    }
    val reads = if (w.reads.size == 1) "1 read" else "${w.reads.size} reads"
    return "$state · $reads · ${w.setCurElapsedMs + w.settleMs + w.seriesElapsedMs} ms"
}

