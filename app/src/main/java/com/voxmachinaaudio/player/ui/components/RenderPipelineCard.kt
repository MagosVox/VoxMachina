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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.HeadroomApplier
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.engine.dsp.irKeptRoom
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.confessionText
import com.voxmachinaaudio.player.audio.diagnostics.declaredFiguresReadout
import com.voxmachinaaudio.player.audio.diagnostics.droppedInputText
import com.voxmachinaaudio.player.audio.diagnostics.filterRowText
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus
import com.voxmachinaaudio.player.ui.util.formatDb
import com.voxmachinaaudio.player.ui.util.formatSignedDb
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_CARD_ROW_LABEL
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_CARD_STAGE
import com.voxmachinaaudio.player.ui.viewmodel.benedictionCardRowTextOf
import com.voxmachinaaudio.player.ui.viewmodel.ConvolverRowUiState
import com.voxmachinaaudio.player.ui.viewmodel.PipelineCardRowsState
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import com.voxmachinaaudio.player.ui.util.shareLifted
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.BadgeDspActive
import com.voxmachinaaudio.player.ui.theme.BadgeDsdModulated
import com.voxmachinaaudio.player.ui.theme.BadgeLosslessProcessing
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.AuramiteDim
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.BadgeHeretical
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.diagnostics.witnessesNativeDsd
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME

private val StageCardBg = MatteBlack
private val StageLabelColor = Color.White.copy(alpha = 0.35f)
/** Sealed Witness: warm amber for VERIFIED and ALTERED statuses.
 *  Shared intentionally — ALTERED is an expected DVC divergence, not an error. */
private val IntegrityVerified = Color(0xFFD4A04A)
/** Sealed Witness: red for MISMATCH status. */
private val IntegrityMismatch = Color(0xFFCC4444)
/** Sealed Witness: neutral grey for UNVERIFIABLE status. */
private val IntegrityNeutral = Color.White.copy(alpha = 0.35f)
private val OuterCardShape = RoundedCornerShape(14.dp)
private val StageShape = RoundedCornerShape(10.dp)

/**
 * Dispatcher — routes to [HereticalPipelineCard] or [RenderPipelineCard] based on
 * the concrete type of [diag].
 *
 * Pass [onDismiss] for the latching-gesture X button (same contract as [RenderPipelineCard]).
 * The USB-path parameters ([source], [render], etc.) are forwarded unchanged to [RenderPipelineCard].
 * The heretical path reads everything from [diag].
 *
 * Callers that only ever show the heretical card may call [HereticalPipelineCard] directly.
 *
 * Exhaustiveness is enforced by [PipelineDiagnosticsExhaustivenessTest] — the `else` branch
 * renders nothing (future pipeline types will be inert until the UI branch is added).
 */
@Composable
fun PipelineCard(
    diag: PipelineDiagnostics,
    // USB-path params — forwarded to RenderPipelineCard when diag is PlaybackDiagnostics
    source: SourceMetadata? = null,
    render: RenderTruth? = null,
    device: DeviceDiagnostics? = null,
    resamplerConfig: ResamplerConfiguration? = null,
    convolverRowUiState: ConvolverRowUiState = ConvolverRowUiState.OFF,
    pipelineCardRowsState: PipelineCardRowsState = PipelineCardRowsState.EMPTY,
    eq: com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics? = null,
    integrity: IntegrityDigest? = null,
    song: com.voxmachinaaudio.player.data.Song? = null,
    // Network transcode-witness verdict, forwarded to
    // RenderPipelineCard unchanged (same pass-through contract as eq above).
    networkTranscodingVerdict: com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict? = null,
    /** The session's clip counts, for the heretical card (the USB path reads them from [diag] itself). */
    clipCounts: com.voxmachinaaudio.player.common.SessionClipCounts? = null,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /**
     * The share image's rendering of this card, forwarded to
     * both cards. In share mode there are no info buttons, no marquee or ellipsis (every
     * such row wraps, whatever the reduce-motion setting), no scroll gutter, and the
     * INTEGRITY stage shows its status word alone. Off by default: the on-screen cards are
     * unchanged.
     */
    shareMode: Boolean = false,
) {
    // The share image's legibility step reaches the private row and stage helpers (about 125 call sites that
    // carry no parameter) through this one local, set from [shareMode]; the on-screen card never sets it.
    CompositionLocalProvider(LocalShareLegibility provides shareMode) {
        when (diag) {
            is HereticalDiagnostics -> HereticalPipelineCard(
                diag = diag,
                clipCounts = clipCounts,
                onDismiss = onDismiss,
                modifier = modifier,
                shareMode = shareMode,
            )
            is PlaybackDiagnostics -> RenderPipelineCard(
                source = source,
                render = render,
                device = device,
                resamplerConfig = resamplerConfig,
                convolverRowUiState = convolverRowUiState,
                pipelineCardRowsState = pipelineCardRowsState,
                eq = eq,
                integrity = integrity,
                song = song,
                networkTranscodingVerdict = networkTranscodingVerdict,
                clipCounts = clipCounts ?: diag.clipCounts,
                onDismiss = onDismiss,
                modifier = modifier,
                shareMode = shareMode,
            )
            else -> { /* future pipeline type — inert until UI branch is implemented */ }
        }
    }
}

/** Whether the share image's text step (brighter, one weight heavier) applies to the card below. */
private val LocalShareLegibility = staticCompositionLocalOf { false }

/** A text colour, brightened by the share image's step ([shareLifted]) in share mode; unchanged on screen. */
@Composable
private fun Color.legible(): Color = if (LocalShareLegibility.current) shareLifted() else this

/**
 * A text weight, raised one step in share mode ([shareLifted]) from [declared] or, when the text declares none,
 * the weight it inherits from the theme; unchanged on screen.
 */
@Composable
private fun legibleWeight(declared: FontWeight? = null): FontWeight? =
    if (LocalShareLegibility.current) (declared ?: LocalTextStyle.current.fontWeight ?: FontWeight.Normal).shareLifted() else declared

/**
 * Pipeline card for the heretical (AudioTrack / Bluetooth) pipeline.
 *
 * Shows the signal path as the Engine assesses it up to the hand-off, then discloses the
 * post-handoff portion honestly (it cannot directly witness the wire past the hand-off).
 *
 * Stages:
 *   SOURCE                 — source codec, sample rate, bit depth
 *   [RESAMPLE]             — shown only when the Engine resampled before the hand-off
 *   AUDIOTRACK             — (Resigned / Denied paths) realized AudioTrack rate/format + routed device
 *   STREAM CHARACTERISTICS — (PenitentGranted + PenitentNative) the unified native-AAudio stage:
 *                            graded Sharing / Transport / Mixer properties (each with a confidence
 *                            tag + ⓘ), then the measured rows: Device, then either a bare Rate row
 *                            (pre-34 / no endpoint witness) OR the Stream Rate + Endpoint Rate pair
 *                            (API 34+ with the hardware-endpoint witness present),
 *                            then [Dither]/[Burst]. The two
 *                            penitent tiers are distinguished by the Sharing row + Mixer verdict,
 *                            not by stage name.
 *   [BT LINK]              — A2DP/LE codec, rate, depth (BT route only)
 *   OPACITY               — post-handoff disclosure row + ⓘ dialog (never claims mixer bypass)
 *   VERDICT               — HERETICAL · <route> / PENITENT · GRANTED[· modifier] / PENITENT · DENIED
 *
 * **Copy discipline:** register = recognition without accusation; actor = "the Engine".
 * No nudge back to bit-perfect; disclosure not promise; three confidence registers:
 * witnessed / asserted / opaque.
 *
 * Share mode must enter through [PipelineCard], which provides the legibility local; a direct call with
 * `shareMode = true` would skip the lift.
 */
@Composable
fun HereticalPipelineCard(
    diag: HereticalDiagnostics,
    /** The session's clip counts (G-CLIP / I13b), from the publisher's carrier; null before a session publishes. */
    clipCounts: com.voxmachinaaudio.player.common.SessionClipCounts? = null,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** The share image's rendering (see [PipelineCard]'s `shareMode`). */
    shareMode: Boolean = false,
) {
    val snap = diag.snapshot
    val voxDims = LocalVoxDimensions.current
    val scrollState = rememberScrollState()
    // Share mode wraps every row that would truncate; on screen a row holds one line.
    val rowMaxLines = if (shareMode) Int.MAX_VALUE else 1
    val rowOverflow = if (shareMode) androidx.compose.ui.text.style.TextOverflow.Clip else androidx.compose.ui.text.style.TextOverflow.Ellipsis
    // Branch on outputRoute (the witnessed AudioTrack routed device) rather than
    // the legacy BtProfile-derived isBt flag. outputRoute covers all four sub-pipelines.
    val outputRoute = snap.outputRoute
    val isBt = outputRoute is HereticalRoute.Bluetooth
    // Verdict box slimmed to route-type only — no codec, no lossy suffix.
    // Codec detail lives in the BT LINK stage. Both the card verdict and the
    // NowPlayingScreen badge reads "HERETICAL · <ROUTE TYPE>".
    val routeLabel: String = when (outputRoute) {
        is HereticalRoute.Speaker -> "SPEAKER"
        is HereticalRoute.Wired -> "WIRED"
        is HereticalRoute.UsbShared -> "USB (SHARED)"
        is HereticalRoute.Bluetooth -> "BLUETOOTH"
    }
    // The verdict is "HERETICAL · <ROUTE TYPE>" only.

    // ── Kotlin capture of device-level audio properties ──────────────
    // Read once per composition (device-level properties are stable across the card's
    // lifetime). AudioManager is obtained via LocalContext; property strings are parsed
    // null/blank-safe. These feeds are thread-safe (read from the main thread via Context).
    //
    // PROPERTY_OUTPUT_FRAMES_PER_BUFFER: the device's low-latency burst period in frames
    //   (the "fast-path period" in the AOSP fast-mixer sense). Null/blank → 0 (unknown).
    // PROPERTY_OUTPUT_SAMPLE_RATE: the device's low-latency output rate in Hz.
    //   Null/blank → 0 (unknown).
    // Build.VERSION.SDK_INT: the running API level — gating WITNESSED-tier confidence.
    val context = LocalContext.current
    val audioManager = remember(context) {
        context.getSystemService(AudioManager::class.java)
    }
    val deviceFastPathFrames: Int = remember(audioManager) {
        audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.takeIf { it.isNotBlank() }
            ?.toIntOrNull() ?: 0
    }
    val deviceLowLatencyRateHz: Int = remember(audioManager) {
        audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.takeIf { it.isNotBlank() }
            ?.toIntOrNull() ?: 0
    }
    val apiLevel: Int = Build.VERSION.SDK_INT

    // AudioTrack-path opacity dialog or BT-path opacity dialog
    var showOpacityDialog by remember { mutableStateOf(false) }

    // ── Per-property ⓘ dialog state (STREAM CHARACTERISTICS stage) ─────────────
    var showSharingDialog   by remember { mutableStateOf(false) }
    var showTransportDialog by remember { mutableStateOf(false) }
    var showMixerDialog     by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.92f), OuterCardShape)
            .auramiteBorderCard()
            .clip(OuterCardShape),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(voxDims.spacerSm)
                // The scroll gutter keeps the scroll bar off the content; the image has no scroll bar.
                .then(if (shareMode) Modifier else Modifier.padding(end = 6.dp))
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // ---- SOURCE → DECODE stage ----
            // Format row shows the true DECODED SOURCE format — not the BT output codec.
            // snap.sourceFormatLabel = "FLAC" / "MP3" / "AAC" / "Vorbis" / "WavPack" / "DSD64" etc.,
            // from the factory. Vorbis/WavPack come from the FFmpeg path, which
            // routes through ffmpegCodecToEngineName via sourceTruth.codecLabel.
            // The BT output codec (when present) lives in the BT LINK stage below.
            // Decoder row added — mirrors engine SOURCE → DECODE shape at RenderPipelineCard.kt:1353.
            //   decoderLabel: "libFLAC" / "FFmpeg" / "MediaCodec · <FMT> (fallback)" from the
            //   sovereign-decode resolver, or "DSF Parser" / "DFF Parser" for DSD — populated by
            //   HereticalSessionFactory, in parity with the standard path's source.decoderPath names.
            //   domainLabel: output domain of the decode stage (32-bit float / <depth>-bit integer / decimator → 32-bit float).
            PipelineStage("SOURCE → DECODE") {
                // Fused codec+format row mirrors engine SOURCE at RenderPipelineCard.kt:1368.
                // DSD is 1-bit at its bit-frequency — NOT the realized-sink PCM depth. The prior row
                // printed snap.bitsPerSample (the decimated/realized 16/24-bit sink depth) + the
                // post-decimation rate against the "DSD64" label, which read as a false "DSD64 · 16-bit
                // · 352.8 kHz". For DSD, describe the true source (1-bit · <freq> MHz); the DECIMATION
                // stage below carries the → PCM-rate conversion.
                if (snap.isDsdSource) {
                    // Pure, unit-tested seam (dsdSourceFormatLabel) — guards the degenerate
                    // double-fallback and keeps the 1-bit/bit-frequency truth.
                    PipelineRow("Format", dsdSourceFormatLabel(snap.sourceFormatLabel, snap.dsdFrequencyHz, snap.dsdRateLabel))
                } else {
                    // Standard token structure (mirrors the engine Format row).
                    // sourceBitsPerSample: null = lossy/unknown → kbps branch; N = lossless depth → N-bit.
                    // "— kbps" suffix is unconditional when both bitDepth and bitrateKbps are null.
                    // A witnessed sample encoding (snap.sourceSampleEncoding,
                    // WAV/WavPack/AIFF on the FFmpeg decode only; null on MediaCodec) adds "float"/"integer"
                    // to the depth part and reads a PCM codec label as "PCM". Null: row unchanged.
                    // Same pure derivation as the engine card.
                    PipelineRow(
                        "Format",
                        com.voxmachinaaudio.player.ui.diagnostics.SourceFormatRowDerivation.formatRow(
                            codecLabel = snap.sourceFormatLabel ?: "PCM",
                            bitDepth = snap.sourceBitsPerSample,
                            bitrateKbps = snap.sourceBitrateKbps,
                            rateLabel = formatRate(snap.sourceSampleRateHz),
                            encoding = snap.sourceSampleEncoding,
                        ),
                    )
                }
                // Decoder row — "<decoderLabel> → <domain>", mirrors the standard path line 1394.
                // Parity with the standard path (RenderPipelineCard.kt:1394): for DSD the decimator is
                // a DOMAIN step ("decimator → 32-bit float"), NOT the decoder identity. The decoder is the
                // container parser (DSF/DFF), set by the factory.
                // Pure, unit-tested seams: hereticalDecodeDomainLabel + hereticalDecoderFallback.
                val decoderDomainLabel = hereticalDecodeDomainLabel(
                    snap.isDsdSource, snap.outputEncodingIsFloat, snap.outputBitDepth,
                )
                // Never fabricate "MediaCodec" on a null label — that would
                // claim the platform fallback served when we don't actually know. The resolver
                // ALWAYS sets a truthful label for real PCM decode ("libFLAC"/"FFmpeg"/MediaCodec
                // fallback); the factory sets the container parser ("DSF Parser"/"DFF Parser") for DSD.
                // A null here means an unlabelled source (e.g. the unused external-override path) —
                // surface "—" (honest unknown), not a false decoder claim. The DSD fallback names a
                // generic parser, never "DSD Decimator" (the decimator is the domain step, not the decoder).
                val resolvedDecoderLabel = snap.decoderLabel ?: hereticalDecoderFallback(snap.isDsdSource)
                PipelineRow("Decoder", "$resolvedDecoderLabel → $decoderDomainLabel")
            }
            Spacer(modifier = Modifier.height(1.dp)) // Connector sentinel mirrors engine

            // ---- DECIMATION stage — shown only for DSD sources ----
            // DSD→PCM decimation runs before DSP/RESAMPLE; surfacing it prevents silent
            // information loss — the listener can see that decimation occurred.
            // The post-decimation PCM rate is snap.sourceSampleRateHz (the Iron Furnace
            // input rate).
            // Mirrored to the engine's two-row DECIMATION shape
            // (RenderPipelineCard ~line 1582-1587).
            // "Convert" row: DSD source rate → post-decimation PCM rate.
            // "Filter" row: "Sovereign Decimator" — same label, same shared native core.
            // DECIMATION stage: shown only for DSD sources that went through the decimation
            // fallback. When isNativeDsd is true, the DSD bitstream was NOT decimated — the
            // NATIVE DSD sink stage (below) carries the honest witness instead.
            if (snap.isDsdSource && !snap.witnessesNativeDsd) { // exclude native path
                val dsdMhz = if (snap.dsdFrequencyHz > 0L)
                    "${"%.2f".format(snap.dsdFrequencyHz / 1_000_000.0)} MHz"
                else snap.dsdRateLabel ?: "DSD"
                PipelineStage("DECIMATION") { // Two-row shape mirrors engine
                    // "Convert" row: DSD source → post-decimation PCM rate.
                    // Source rate: dsdMhz string (Long-sourced, pre-computed above).
                    // Target rate: formatRate(snap.sourceSampleRateHz) → "X kHz" / "X.X kHz".
                    PipelineRow(
                        "Convert",
                        "$dsdMhz → ${formatRate(snap.sourceSampleRateHz)}",
                    )
                    // "Filter" row: same label as the engine — it IS the same native decimator.
                    PipelineRow("Filter", "Sovereign Decimator")
                }
                Spacer(modifier = Modifier.height(1.dp)) // Connector sentinel mirrors engine
            }

            // ---- CHANNEL CONFORM stage — shown only when a real conform occurred ----
            // Rendered AFTER SOURCE → DECODE (and DSD DECIMATION when present) and BEFORE DSP,
            // mirroring the true chain order in HereticalSessionFactory.buildAudioSource.
            // Visibility gate: snap.channelConformLabel != null (null = stereo passthrough, hidden).
            // The conform label carries the fidelity truth: "5.1 → stereo · LFE dropped" names
            // the lossy LFE drop explicitly; "Mono → stereo" names the lossless duplicate.
            if (snap.channelConformLabel != null) {
                // Row label: "Duplicate" for the mono lossless path; "Downmix" for all
                // multichannel paths. Distinguish by checking whether the label begins with
                // "Mono" — the only lossless conform path produced by the factory.
                val conformRowLabel = if (snap.channelConformLabel.startsWith("Mono")) {
                    "Duplicate"
                } else {
                    "Downmix"
                }
                PipelineStage("CHANNEL CONFORM") {
                    PipelineRow(conformRowLabel, snap.channelConformLabel)
                    // Channel ORDER is, by default, assumed
                    // rather than witnessed — ChannelLayout.inferFromChannelCount derives layout
                    // from channel COUNT only, an inference upstream of the AudioTrack boundary (so
                    // the OPACITY dialog's "reported as asserted" confession does not reach it).
                    // Confession collapse:
                    // a DSDIFF file whose declared order the resolver actually resolved
                    // (snap.channelOrderWitnessed) is no longer an assumption — collapsing this row
                    // onto the unconditional "Assumed" text for that cohort would be a fresh lie (charter.§I.1).
                    // Every other multichannel cohort (DSF, WavPack, or a DFF with
                    // no witnessed order) keeps the "Assumed" wording verbatim — the
                    // WavPack over-confession is a separate, out-of-scope carried obligation.
                    // Shown only for multichannel (not Mono→stereo — lossless duplicate, no order ambiguity).
                    // Caveat-text decision extracted to hereticalChannelConformOrderCaveat
                    // (HereticalChannelConformCopy.kt) for direct unit-test coverage of the
                    // real function, mirroring deriveSacredChannelConform.
                    if (!snap.channelConformLabel.startsWith("Mono")) {
                        val orderCaveat = hereticalChannelConformOrderCaveat(snap.channelOrderWitnessed)
                        PipelineRow("Order", orderCaveat, valueColor = DimWhite)
                    }
                }
                Spacer(modifier = Modifier.height(1.dp)) // connector sentinel mirrors engine
            }

            // ---- BASSPRINT stage — FIRST in the heretical float chain ----
            // ONE row, the sibling of the engine card's: the lift, what the stage adds beyond it, and the loudness actually applied, read off THIS session's snapshot (the stage its chain holds, and the
            // returned level from the call that formed the applied gain), shown only while the stage is live. It stands ahead of the EQ, as the chain runs.
            if (snap.temperedActive) {
                benedictionCardRowTextOf(
                    snap.temperedLiftDb, snap.temperedNetLevelDb, snap.temperedReturnedDb, snap.temperedUpperLiftDb,
                    snap.temperedSynthesisCornerHz, snap.temperedShaping,
                )?.let { bassText ->
                    PipelineStage(BENEDICTION_CARD_STAGE) {
                        PipelineRow(BENEDICTION_CARD_ROW_LABEL, bassText)
                    }
                    Spacer(modifier = Modifier.height(1.dp)) // connector sentinel mirrors engine
                }
            }

            // ---- RESAMPLE stage — shown only when the Engine resampled ----
            // sourceSampleRateHz != sampleRateHz means Iron Furnace ran before the hand-off. Placed below, on the side of DSP where this session's
            // chain runs it.
            val resampleStage: @Composable () -> Unit = {
                if (snap.sourceSampleRateHz != snap.sampleRateHz) {
                    PipelineStage("RESAMPLE") {
                        PipelineRow(
                            "Convert",
                            // formatRate() mirrors engine RESAMPLE at RenderPipelineCard.kt:1598.
                            "${formatRate(snap.sourceSampleRateHz)} → ${formatRate(snap.sampleRateHz)}",
                        )
                        // The real selected resampler mode (Mathematical / Minimum Phase /
                        // Apodizing / Brickwall).
                        PipelineRow("Filter", snap.resamplerFilterMode?.label ?: "—") // Sentence-case
                        snap.resamplerFilterMode?.let { mode ->
                            PipelineRow("Profile", mode.description)
                        }
                        snap.measuredFigures?.let { PipelineRow("Measured", it.readout) }
                        clipCounts?.droppedInputText()?.let { PipelineRow("Dropped", it, valueColor = DimWhite) }
                    }
                    Spacer(modifier = Modifier.height(1.dp)) // Connector sentinel mirrors engine
                }
            }

            // aaudioSharingMode is -1 except on a snapshot built for an AAudio session.
            val dspRunsBeforeResampler = snap.aaudioSharingMode >= 0
            if (!dspRunsBeforeResampler) resampleStage()

            // ---- DSP stage — heretical chain processors that went live ----
            // An AudioTrack session runs DSP after the resampler, an AAudio session before it. Only USER-facing
            // DSP stages live here (EQ / crossfeed / auditory-comp / convolver). The always-on
            // −2 dB headroom floor is its OWN stage below — mirroring the sacred card's standalone
            // HEADROOM stage — so it is confessed in the common no-DSP case instead of being hidden
            // behind the anyDsp gate (its activation condition, EQ-absent, is the inverse of anyDsp).
            run {
                val anyDsp = snap.eqActive || snap.crossfeedActive ||
                    snap.auditoryCompActive || snap.convolverActive
                if (anyDsp) {
                    PipelineStage("DSP") {
                        if (snap.eqActive) {
                            val preamp = if (snap.eqPreampDb != 0f)
                                " · ${formatSignedDb(snap.eqPreampDb)} dB" else ""
                            PipelineRow("EQ", "${snap.eqBandCount} bands$preamp")
                        }
                        if (snap.crossfeedActive) {
                            PipelineRow("Crossfeed", snap.crossfeedPreset ?: "On") // Sentence-case
                        }
                        if (snap.auditoryCompActive) {
                            PipelineRow(
                                "Auditory Comp",
                                snap.auditoryCompReferenceLevelDb
                                    ?.let { "${"%.0f".format(it)} dB ref" } ?: "On", // Sentence-case
                            )
                        }
                        if (snap.convolverActive) {
                            PipelineRow("Convolver", snap.convolverIrName ?: "IR loaded")
                            // The cut, stated: shown only where the kept room is shorter than its file.
                            com.voxmachinaaudio.player.ui.viewmodel.hereticalRoomOf(diag)?.kept?.takeIf { it.cut }?.let {
                                PipelineRow("Kept", it.keptOfFileLabel())
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(1.dp)) // Connector sentinel mirrors engine
                }
            }

            if (dspRunsBeforeResampler) resampleStage()

            // ---- No HEADROOM stage ----
            // The heretical/penitent path applies NO default headroom (level is the phone's domain),
            // so snap.headroomActive is always false here and this stage can never render. The block
            // is removed rather than left dead. (The sacred card's standalone HEADROOM stage, Case B,
            // is independent and unaffected.)

            // ---- NORMALIZATION stage — shown only when a source is active ----
            // Mirrors engine REPLAY GAIN shape at RenderPipelineCard.kt:1916.
            // Signal-order truth: RG/Loudness is the TERMINAL float-domain processing stage in
            // the source chain (HereticalTransformationFactory: channel-conform + resample are
            // upstream of DSP/gain; gain is last) — applied BEFORE the AudioTrack hand-off.
            // It therefore renders ABOVE the AUDIOTRACK sink stage, not below it.
            // Level row: linear → dB via 20 * log10(linear). Mode row: shown when non-null
            // AND the source is REPLAYGAIN (Track/Album) — see B3 below for LOUDNESS.
            //
            // Title is source-aware via the
            // SAME shared normalizationStageTitle() the DIGITAL/sacred stage uses (single
            // derivation point, no drift between the two routes). INV-NG-1 (RG byte-identical)
            // extends to this heretical route: source==REPLAYGAIN renders EXACTLY as before
            // this fold-in — same title, same Level row, same Mode row (Track/Album).
            if (snap.replayGainActive) {
                val rgDb = if (snap.replayGainLinear > 0f) {
                    20f * kotlin.math.log10(snap.replayGainLinear)
                } else 0f
                val engineSource = when (snap.normalizationSource) {
                    com.voxmachinaaudio.player.heretical.diagnostics.HereticalNormalizationSource.NONE ->
                        com.voxmachinaaudio.player.engine.gain.NormalizationSource.NONE
                    com.voxmachinaaudio.player.heretical.diagnostics.HereticalNormalizationSource.REPLAYGAIN ->
                        com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN
                    com.voxmachinaaudio.player.heretical.diagnostics.HereticalNormalizationSource.LOUDNESS ->
                        com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
                }
                val stageTitle = normalizationStageTitle(engineSource)
                if (stageTitle != null) {
                    PipelineStage(stageTitle) {
                        PipelineRow("Level", "${formatDb(rgDb)} dB")
                        // The Mode row shows Track/Album under REPLAYGAIN (byte-identical
                        // to pre-fold-in — INV-NG-1). Under LOUDNESS the resolver's modeLabel
                        // is always "Loudness" (HereticalGainResolver.resolve), which is
                        // REDUNDANT once the stage title itself reads "LOUDNESS NORM" — there
                        // is no Track/Album distinction for measured loudness. Suppressed here
                        // rather than rendered as a no-op-information row (a Mode
                        // row that always repeats the stage title's own concept adds noise,
                        // not disclosure).
                        if (engineSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN) {
                            snap.replayGainMode?.let { mode ->
                                PipelineRow("Mode", mode)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(1.dp)) // connector sentinel mirrors engine
                }
            }

            // ---- SINK stage — posture-aware ----
            // PenitentGranted + PenitentNative → STREAM CHARACTERISTICS (unified, neutral):
            //   three confidence-graded property rows (Sharing / Transport / Mixer) read from
            //   deriveSignalPathVerdict, followed by measured rows (Device / Rate / [Dither] /
            //   [Burst]). The stage title does not headline a claim.
            //   AUDIOTRACK is retained for Denied/Resigned/Heretical (the else branch below).
            //
            // pathVerdict is hoisted to the composable scope so it is available both in the
            // STREAM CHARACTERISTICS stage and in the POSTURE sub-line below (verdict headline).
            // Null for non-penitent postures (no verdict applicable on the AudioTrack path).
            val outputEncodingLabel = if (snap.outputEncodingIsFloat) "float" else "integer"
            // Derive the graded verdict from indirect signals. Evaluated at the composable
            // scope; keyed on all inputs via remember so it recomputes only when inputs change.
            // Null when posture is not a penitent tier — the verdict is not applicable on the
            // AudioTrack path (Denied/Resigned/Heretical) and must not be fabricated.
            val pathVerdict: SignalPathVerdict? = remember(
                snap.posture,
                snap.framesPerBurst,
                snap.sampleRateHz,
                snap.aaudioFrameworkConversion,
                apiLevel,
                deviceFastPathFrames,
                deviceLowLatencyRateHz,
            ) {
                if (isPenitentStreamPosture(snap.posture)) {
                    deriveSignalPathVerdict(
                        posture                = snap.posture,
                        framesPerBurst         = snap.framesPerBurst,
                        realizedRateHz         = snap.sampleRateHz,
                        frameworkConversion    = snap.aaudioFrameworkConversion,
                        apiLevel               = apiLevel,
                        deviceFastPathFrames   = deviceFastPathFrames,
                        deviceLowLatencyRateHz = deviceLowLatencyRateHz,
                    )
                } else null
            }

            if (isPenitentStreamPosture(snap.posture)) {
                // pathVerdict is non-null here by construction (the remember block guards on posture).
                val verdict = pathVerdict ?: return@Column  // unreachable defensive guard

                // registry.L3 reduce-motion gate for the claim-value marquees below: when active,
                // the marquee is dropped and the static TextOverflow.Ellipsis fallback governs.
                // rememberReduceMotion() reads the OS signal directly (matching VoxScreenHeader) —
                // LocalReduceMotion is NOT provided above this subtree (only inside EqDialogs), so the
                // composition-local path would silently default to false and never fire here.
                val reduceMotion = rememberReduceMotion()

                PipelineStage("STREAM CHARACTERISTICS") {
                    // ── Sharing property ────────────────────────────────────────
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Sharing",
                            fontFamily = OutfitFontFamily,
                            fontWeight = legibleWeight(),
                            fontSize = 10.sp,
                            color = DimWhite.legible(),
                            modifier = androidx.compose.ui.Modifier.width(76.dp),
                        )
                        Text(
                            text = verdict.sharing.claim,
                            fontFamily = OutfitFontFamily,
                            fontSize = 11.sp,
                            fontWeight = legibleWeight(FontWeight.Medium),
                            color = SoftWhite.legible(),
                            maxLines = rowMaxLines,
                            overflow = rowOverflow,
                            // Single-primary label/value row → intra-cell marquee on the weighted value cell
                            // (registry.L2 Pipeline/metadata sub-strategy), yielding to
                            // the ellipsis static fallback under reduce-motion (registry.L3).
                            modifier = androidx.compose.ui.Modifier
                                .weight(1f)
                                .then(if (reduceMotion || shareMode) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE)),
                        )
                        // Confidence tag — third visual level (label 10sp > value 11sp > tag 9sp);
                        // 9sp sub-bucket sentinel, asserted/opaque register (DimWhite). maxLines guards Compact.
                        Text(
                            text = verdict.sharing.confidence.name,
                            fontFamily = OutfitFontFamily,
                            fontWeight = legibleWeight(),
                            fontSize = 9.sp,
                            color = DimWhite.legible(),
                            maxLines = rowMaxLines,
                            overflow = rowOverflow,
                        )
                        // registry.B2 narrow exception — inline-data-row affordance (18dp, matches the
                        // Integrity/OPACITY ⓘ; 48dp would break row-height parity with PipelineRow).
                        if (!shareMode) {
                        IconButton(
                            onClick = { showSharingDialog = true },
                            modifier = androidx.compose.ui.Modifier
                                .size(18.dp)
                                .padding(start = 2.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = "Sharing info",
                                tint = SoftWhite.copy(alpha = 0.5f),
                                modifier = androidx.compose.ui.Modifier.size(11.dp),
                            )
                        }
                        }
                    }
                    // ── Transport property ──────────────────────────────────────
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Transport",
                            fontFamily = OutfitFontFamily,
                            fontWeight = legibleWeight(),
                            fontSize = 10.sp,
                            color = DimWhite.legible(),
                            modifier = androidx.compose.ui.Modifier.width(76.dp),
                        )
                        Text(
                            text = verdict.transport.claim,
                            fontFamily = OutfitFontFamily,
                            fontSize = 11.sp,
                            fontWeight = legibleWeight(FontWeight.Medium),
                            color = SoftWhite.legible(),
                            maxLines = rowMaxLines,
                            overflow = rowOverflow,
                            // Intra-cell marquee (registry.L2 sub-strategy) + registry.L3 reduce-motion ellipsis yield.
                            modifier = androidx.compose.ui.Modifier
                                .weight(1f)
                                .then(if (reduceMotion || shareMode) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE)),
                        )
                        Text(
                            text = verdict.transport.confidence.name,
                            fontFamily = OutfitFontFamily,
                            fontWeight = legibleWeight(),
                            fontSize = 9.sp,
                            color = DimWhite.legible(),
                            maxLines = rowMaxLines,
                            overflow = rowOverflow,
                        )
                        // registry.B2 narrow exception — inline-data-row affordance (18dp).
                        if (!shareMode) {
                        IconButton(
                            onClick = { showTransportDialog = true },
                            modifier = androidx.compose.ui.Modifier
                                .size(18.dp)
                                .padding(start = 2.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = "Transport info",
                                tint = SoftWhite.copy(alpha = 0.5f),
                                modifier = androidx.compose.ui.Modifier.size(11.dp),
                            )
                        }
                        }
                    }
                    // ── Mixer property ──────────────────────────────────────────
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Mixer",
                            fontFamily = OutfitFontFamily,
                            fontWeight = legibleWeight(),
                            fontSize = 10.sp,
                            color = DimWhite.legible(),
                            modifier = androidx.compose.ui.Modifier.width(76.dp),
                        )
                        Text(
                            text = verdict.mixer.claim,
                            fontFamily = OutfitFontFamily,
                            fontSize = 11.sp,
                            fontWeight = legibleWeight(FontWeight.Medium),
                            color = SoftWhite.legible(),
                            maxLines = rowMaxLines,
                            overflow = rowOverflow,
                            // Intra-cell marquee (registry.L2 sub-strategy) + registry.L3 reduce-motion ellipsis yield.
                            modifier = androidx.compose.ui.Modifier
                                .weight(1f)
                                .then(if (reduceMotion || shareMode) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE)),
                        )
                        Text(
                            text = verdict.mixer.confidence.name,
                            fontFamily = OutfitFontFamily,
                            fontWeight = legibleWeight(),
                            fontSize = 9.sp,
                            color = DimWhite.legible(),
                            maxLines = rowMaxLines,
                            overflow = rowOverflow,
                        )
                        // registry.B2 narrow exception — inline-data-row affordance (18dp).
                        if (!shareMode) {
                        IconButton(
                            onClick = { showMixerDialog = true },
                            modifier = androidx.compose.ui.Modifier
                                .size(18.dp)
                                .padding(start = 2.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = "Mixer info",
                                tint = SoftWhite.copy(alpha = 0.5f),
                                modifier = androidx.compose.ui.Modifier.size(11.dp),
                            )
                        }
                        }
                    }
                    // ── Divider — separates graded properties from raw measured rows ──
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .height(0.5.dp)
                            .background(
                                Brush.horizontalGradient(
                                    0.00f to Color.Transparent,
                                    0.15f to AuramiteDim.copy(alpha = 0.15f),
                                    0.50f to Auramite.copy(alpha = 0.20f),
                                    0.85f to AuramiteDim.copy(alpha = 0.15f),
                                    1.00f to Color.Transparent,
                                )
                            ),
                    )
                    // ── Measured rows ───────────────────────────────────────────
                    PipelineRow("Device", snap.deviceProductName.ifBlank { "System default" })
                    // On API 34+ with the hardware-endpoint
                    // witness present, disclose BOTH layers — the realized "Stream Rate" and the lower
                    // "Endpoint Rate" (a REPORTED, not witnessed, lower-layer figure). Gated on an
                    // explicit apiLevel>=34 check, defended by value-present (rate>0 AND a recognized
                    // format). Otherwise (pre-34, values absent, or unrecognized endpoint format) keep
                    // the single bare "Rate" row exactly as before — the pre-34 path is provably unchanged.
                    val streamLabel = encodingDisplayLabel(snap.aaudioFormat)
                    val endpointLabel = endpointDisclosureLabel(
                        apiLevel = apiLevel,
                        hardwareSampleRate = snap.aaudioHardwareSampleRate,
                        hardwareFormat = snap.aaudioHardwareFormat,
                    )
                    if (endpointLabel != null && streamLabel != null) {
                        PipelineRow("Stream Rate", "${formatRate(snap.sampleRateHz)} · $streamLabel")
                        PipelineRow("Endpoint Rate", "${formatRate(snap.aaudioHardwareSampleRate)} · $endpointLabel")
                    } else {
                        PipelineRow("Rate", "${formatRate(snap.sampleRateHz)} · ${snap.outputBitDepth}-bit $outputEncodingLabel")
                    }
                    // W4 (G-1): dither sub-row — TPDF applied by HereticalPcmPacker on every
                    // float→integer narrow EXCEPT S32_LE (lossless, §PK1). The Engine owns the
                    // packer on both penitent tiers.
                    if (snap.ditherActive) {
                        PipelineRow("Dither", "TPDF · float → integer")
                    }
                    if (snap.framesPerBurst > 0) {
                        PipelineRow("Burst", "${snap.framesPerBurst} frames")
                    }
                }

                // ── Per-property ⓘ dialogs (Appendix A locked copy, verbatim) ──
                // Sharing ⓘ
                if (showSharingDialog) {
                    AlertDialog(
                        onDismissRequest = { showSharingDialog = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorder(),
                        title = { VoxDialogTitle("Sharing") },
                        text = {
                            Text(
                                // Sharing ⓘ body — terse copy.
                                text = "The sharing mode is what the platform reports — it is not directly witnessed by the Engine. EXCLUSIVE means mixer bypass at the transport layer; SHARED means the mixer is in the path.",
                                color = DimWhite,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { showSharingDialog = false }) {
                                Text("I understand", color = WarmWhiteAccent)
                            }
                        },
                    )
                }
                // Transport ⓘ
                if (showTransportDialog) {
                    AlertDialog(
                        onDismissRequest = { showTransportDialog = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorder(),
                        title = { VoxDialogTitle("Transport") },
                        text = {
                            Text(
                                // Transport ⓘ body — terse copy.
                                text = "The transport row is derived from the reported burst period. A small burst is consistent with a fast-mixer or direct-MMAP path; a large burst is consistent with a deep-buffer direct endpoint or the normal mixer. Above 192 kHz, the framework mixer is structurally excluded; hence, a large burst in that case indicates a direct endpoint, excluding the mixer.",
                                color = DimWhite,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { showTransportDialog = false }) {
                                Text("I understand", color = WarmWhiteAccent)
                            }
                        },
                    )
                }
                // Mixer ⓘ
                if (showMixerDialog) {
                    AlertDialog(
                        onDismissRequest = { showMixerDialog = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorder(),
                        title = { VoxDialogTitle("Mixer") },
                        text = {
                            Text(
                                // Mixer ⓘ body — terse copy.
                                text = "Mixer status is inferred from what the platform discloses, and hardware-confirmed only on Android 14+. Above 192 kHz, the framework mixer cannot operate — the Engine infers a direct endpoint. Below Android 14 and at or below 192 kHz, no confirming signal exists. When the stream rate differs from the device's low-latency output rate, resampling is probable.",
                                color = DimWhite,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { showMixerDialog = false }) {
                                Text("I understand", color = WarmWhiteAccent)
                            }
                        },
                    )
                }
            } else if (snap.witnessesNativeDsd) {
                // ---- NATIVE DSD stage ----
                // Register: ASSERTED-WITH-AUTHORITATIVE-BASIS.
                // The Engine handed the DSD bitstream to Android as ENCODING_DSD — untouched to
                // the system hand-off. The path past the HAL / DAC pin is NOT witnessed (same
                // opacity posture as all heretical paths). NOT "bit-perfect" (reserved for USB-iso).
                PipelineStage("NATIVE DSD") {
                    // "Delivered to the system as native DSD" — ASSERTED register.
                    // "Bit-exact to the hand-off" is the honest reach of the claim.
                    // Must NOT say "bit-perfect" and must NOT assert anything past the HAL.
                    PipelineRow(
                        "Delivery",
                        "Delivered to the system as native DSD",
                    )
                    PipelineRow("Device", snap.deviceProductName.ifBlank { "System default" })
                    // DSD byte-rate is sampleRateHz; the bit-clock is 8× that.
                    // Show the DSD rate label (e.g. "DSD64") and the bit-clock frequency.
                    val dsdFreqLabel = if (snap.dsdFrequencyHz > 0L)
                        "${"%.2f".format(snap.dsdFrequencyHz / 1_000_000.0)} MHz bit-clock"
                    else snap.dsdRateLabel ?: "DSD"
                    PipelineRow("Rate", "${snap.dsdRateLabel ?: "DSD"} · $dsdFreqLabel")

                    // No ReplayGain-yield row is drawn here:
                    // ReplayGain has never been a fidelity-surface fact; the yield to native
                    // DSD is engine behaviour, not a disclosure. The diagnostics snapshot still
                    // carries its yield flag as a witnessed fact; no UI surface reads or draws
                    // it (UndecimatedVoiceWitnessTest pins the absence).
                }
            } else {
                PipelineStage("AUDIOTRACK") {
                    PipelineRow("Output", "Android mixer")
                    PipelineRow("Device", snap.deviceProductName.ifBlank { "System default" }) // Sentence-case
                    // Realized output format from outputBitDepth + outputEncodingIsFloat —
                    // mirrors the engine PACK stage truth (float→int realization visible here).
                    PipelineRow("Rate", "${formatRate(snap.sampleRateHz)} · ${snap.outputBitDepth}-bit $outputEncodingLabel")
                }
            }
            Spacer(modifier = Modifier.height(1.dp)) // Connector sentinel mirrors engine

            // ---- CLIPPING stage (I13b, the clip confession): the session's clamp count, when nonzero ----
            // A confession, not a tier: the heretical lane applies no headroom, and a clamp met in its
            // source conversion or packer is counted by the session's carrier and told here, not hidden.
            clipCounts?.confessionText()?.let { confession ->
                PipelineStage("CLIPPING") {
                    PipelineRow("Clamped", confession, valueColor = DimWhite)
                }
                Spacer(modifier = Modifier.height(1.dp))
            }

            // ---- BT LINK stage (BT routes only) ----
            // Driven by outputRoute — only shown for the Bluetooth sub-pipeline.
            if (outputRoute is HereticalRoute.Bluetooth) {
                // BT LINK reframed — Codec row branches on isCodecWitnessed;
                // Rate row shown only when witnessed (unwitnessed rate duplicates AUDIOTRACK
                // rate and is not the over-air codec's true rate, so it is dropped).
                PipelineStage("BT LINK") {
                    if (snap.isCodecWitnessed) {
                        val btCodecName = outputRoute.codec ?: snap.codec?.displayName
                        if (btCodecName != null) {
                            PipelineRow("Codec", btCodecName)
                        }
                        PipelineRow("Profile", outputRoute.profile.displayName)
                        // formatRate() mirrors engine rate renders.
                        PipelineRow("Rate", "${formatRate(snap.sampleRateHz)} · ${snap.bitsPerSample}-bit")
                    } else {
                        // Codec not exposed by the system API — disclosed honestly.
                        PipelineRow("Codec", "System-managed · not exposed")
                        PipelineRow("Profile", outputRoute.profile.displayName)
                        // Rate row omitted when unwitnessed — see the note above.
                    }
                    if (snap.codecShiftHistory.isNotEmpty()) {
                        PipelineRow("Shifts", "${snap.codecShiftHistory.size} mid-session")
                    }
                }
                Spacer(modifier = Modifier.height(1.dp))
            }

            // ---- OPACITY disclosure row ----
            // Three confidence registers — witnessed / asserted / opaque.
            // This row is always shown for the heretical pipeline.
            // Driven by outputRoute (not isBt legacy flag).
            // On the PENITENT tiers the OPACITY row becomes
            // the block-level epistemic banner — "Past the handoff — read from indirect evidence".
            // The per-property ⓘ dialogs (Sharing/Transport/Mixer) explain
            // HOW each figure was reached; OPACITY confesses that none of it is wire-witnessed.
            // Dialog title stays "Heretical Path".
            val opacityLabel = when {
                snap.posture is HereticalPosture.PenitentGranted ||
                snap.posture is HereticalPosture.PenitentNative ->
                    // OPACITY row label (verbatim).
                    "Past the handoff — read from indirect evidence"
                // Native DSD path — asserted-with-authoritative-basis
                // register. The system's acceptance of ENCODING_DSD is the authoritative
                // ground; the DAC-pin truth is still unwitnessed.
                snap.witnessesNativeDsd -> "Past the system boundary — DAC truth unwitnessed"
                outputRoute is HereticalRoute.Bluetooth -> "Beyond the codec — unwitnessed"
                else -> "Past the mixer — unwitnessed"
            }
            PipelineStage("OPACITY") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = opacityLabel,
                        fontFamily = OutfitFontFamily,
                        fontWeight = legibleWeight(),
                        fontSize = 10.sp,
                        color = DimWhite.legible(),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                    // ⓘ info button — opens disclosure dialog
                    // registry.B2 narrow exception (same as Integrity row ⓘ)
                    if (!shareMode) {
                        IconButton(
                            onClick = { showOpacityDialog = true },
                            modifier = Modifier.size(18.dp).padding(start = 2.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Info, "Disclosure info",
                                tint = SoftWhite.copy(alpha = 0.5f),
                                modifier = Modifier.size(11.dp),
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(1.dp)) // Connector sentinel mirrors engine

            // ---- DSP warnings (if any) ----
            if (snap.dspConstructionWarnings.isNotEmpty()) {
                PipelineStage("DSP WARNINGS") {
                    snap.dspConstructionWarnings.forEachIndexed { i, w ->
                        PipelineRow("W${i + 1}", w)
                    }
                }
                Spacer(modifier = Modifier.height(1.dp)) // Connector sentinel mirrors engine
            }

            // ---- POSTURE sub-line (PENITENT path) ----
            // Shown when posture carries PENITENT-specific state. Hidden on Resigned (HERETICAL
            // path — no posture sub-line needed; the VERDICT box encodes the route verdict).
            val posture = snap.posture
            val penitentPostureSubLine: String? = when (posture) {
                // PENITENT tiers surface the
                // verdict headline + confidence tag as the sub-line. The headline carries the
                // finding only; the confidence tag carries the certainty.
                // "No alteration indicated · WITNESSED" / "Altered by the system · INFERRED" etc.
                // pathVerdict is non-null when posture is PenitentGranted or PenitentNative
                // (computed above in the hoisted remember block).
                is HereticalPosture.PenitentGranted,
                is HereticalPosture.PenitentNative -> {
                    pathVerdict?.let { v ->
                        "${v.verdictHeadline} · ${v.verdictConfidence.name}"
                    }
                }
                // Mapping extracted to the pure, unit-tested
                // [penitentDeniedSubLine] (every reason/phase is named).
                is HereticalPosture.PenitentDenied -> penitentDeniedSubLine(posture.reason, posture.phase)
                is HereticalPosture.Reconnecting -> "Reconnecting…"
                else -> null // Resigned / Selecting / Closed — no PENITENT sub-line
            }
            if (penitentPostureSubLine != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = penitentPostureSubLine,
                    fontFamily = OutfitFontFamily,
                    fontWeight = legibleWeight(),
                    // Legibility: a confession the
                    // listener cannot read violates "never hide the truth", so
                    // 11.5sp + alpha 0.92 to match the VERDICT box's readability.
                    fontSize = 11.5.sp,
                    color = BadgeHeretical.copy(alpha = 0.92f).legible(),
                    maxLines = if (shareMode) Int.MAX_VALUE else 2,
                    overflow = rowOverflow,
                    modifier = Modifier.padding(horizontal = voxDims.spacerXxs),
                )
            }

            // ---- VERDICT box ----
            // PENITENT · GRANTED keeps the confessional BadgeHeretical tone deliberately — it is NOT a
            //  fidelity victory. No bit-perfect claim is made, and a granted
            //  petition is platform testimony, not Engine witness. A triumphant color would imply the
            //  claim the doctrine forbids. GRANTED is still a confession; the rust-red is correct.
            //  (Settings eligibility labels use primary/error — a capability question, a different surface.)
            // 4dp pre-spacer mirrors engine VERDICT at RenderPipelineCard.kt:2103.
            Spacer(modifier = Modifier.height(4.dp))
            // DSD sources on the heretical path are either decimated to PCM (DECIMATED badge) or
            // passed natively as ENCODING_DSD (NATIVE DSD badge).
            // When isNativeDsd=true the bitstream was NOT decimated — the badge reflects this.
            val verdictText = hereticalBadgeText(posture = snap.posture, isDsdSource = snap.isDsdSource, routeLabel = routeLabel, isNativeDsd = snap.witnessesNativeDsd)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BadgeHeretical.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                    .border(0.8.dp, BadgeHeretical.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = verdictText,
                    fontFamily = OutfitFontFamily,
                    fontSize = 11.sp,
                    fontWeight = legibleWeight(FontWeight.SemiBold),
                    letterSpacing = 1.2.sp,
                    color = BadgeHeretical.legible(),
                    maxLines = rowMaxLines,
                    overflow = rowOverflow,
                )
            }
        }  // end inner Column

        // ---- Scroll bar (mirrors RenderPipelineCard) ----
        if (!shareMode && scrollState.maxValue > 0) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(4.dp)
                    .align(Alignment.CenterEnd)
                    .padding(end = 2.dp, top = 4.dp, bottom = 4.dp),
            ) {
                val trackHeightPx = constraints.maxHeight.toFloat()
                val viewport = scrollState.viewportSize.toFloat().coerceAtLeast(1f)
                val totalContent = viewport + scrollState.maxValue.toFloat()
                val thumbFraction = (viewport / totalContent).coerceIn(0.05f, 1f)
                val thumbHeightPx = trackHeightPx * thumbFraction
                val scrollFraction = if (scrollState.maxValue > 0)
                    scrollState.value.toFloat() / scrollState.maxValue.toFloat()
                else 0f
                val maxOffsetPx = trackHeightPx - thumbHeightPx
                val offsetPx = maxOffsetPx * scrollFraction
                Box(
                    modifier = Modifier.fillMaxHeight().width(2.dp).align(Alignment.Center)
                        .background(DimWhite.copy(alpha = 0.12f), RoundedCornerShape(1.dp)),
                )
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(with(androidx.compose.ui.platform.LocalDensity.current) { thumbHeightPx.toDp() })
                        .offset { IntOffset(x = 0, y = offsetPx.toInt()) }
                        .background(WarmWhiteAccent.copy(alpha = 0.55f), RoundedCornerShape(2.dp)),
                )
            }
        }

        // ---- Dismiss X button ----
        if (onDismiss != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "✕",
                    fontFamily = OutfitFontFamily,
                    fontSize = 16.sp,
                    fontWeight = legibleWeight(FontWeight.Normal),
                    color = DimWhite.copy(alpha = 0.7f).legible(),
                )
            }
        }
    }  // end outer Box

    // ---- Opacity disclosure dialog ----
    if (showOpacityDialog) {
        // Dialog body varies by sub-route (BT / UsbShared / Speaker+Wired).
        // PENITENT tiers use the unified Appendix A
        // OPACITY body — the block-level epistemic banner. The per-case bodies
        // live in the Sharing/Transport/Mixer ⓘ dialogs above. Dialog title stays
        // "Heretical Path".
        val dialogBody = if (snap.posture is HereticalPosture.PenitentGranted ||
            snap.posture is HereticalPosture.PenitentNative) {
            // Appendix A — OPACITY ⓘ body (verbatim).
            "The figures and conclusions here are either given or derived. Unlike the Sacred Paths, " +
            "the Engine cannot witness the truth of the wire directly. Beyond the handoff, there is " +
            "no certainty whether the bits arrive intact; their fate beyond the threshold is read " +
            "from what the platform discloses — sharing mode, burst, hardware getter where available " +
            "— and weighed as inference, not directly observed."
        } else if (snap.witnessesNativeDsd) {
            // OPACITY ⓘ body for the native DSD path.
            // Register: ASSERTED-WITH-AUTHORITATIVE-BASIS. Grounds: the device's
            // ENCODING_DSD probe succeeded (the system declared it capable); the bit-order default
            // (MSB-first) is silicon-forged (ESS/AKM datasheets). The Engine claims to the hand-off
            // only — no claim about the post-HAL / DAC-pin truth.
            "The Engine handed the DSD bitstream to the system as native DSD — bit-exact to the hand-off. " +
            "The device declared support for native DSD — the system's own claim of capability. " +
            "What happens past the system boundary is not witnessed by the Engine. " +
            "If the device misinterprets the feed, the result is immediately audible (full-scale hiss, not subtle loss). " +
            "No claim is made past the system boundary."
        } else when (outputRoute) {
            is HereticalRoute.Bluetooth ->
                "The Engine attests to what it built: source format, AudioTrack parameters, and codec " +
                "identity where the system exposes it. The stream was handed to Android at that " +
                "boundary; the mixer, the codec, and the wire beyond it are unwitnessed."
            HereticalRoute.UsbShared ->
                "The Engine attests to what it built: source format and AudioTrack parameters, " +
                "reported as asserted. The stream was handed to Android at that boundary; the mixer " +
                "and the shared USB path beyond it are unwitnessed."
            HereticalRoute.Speaker, HereticalRoute.Wired ->
                "The Engine attests to what it built: source format and AudioTrack parameters, " +
                "reported as asserted. The stream was handed to Android at that boundary; the mixer " +
                "and the path beyond it are unwitnessed."
        }
        AlertDialog(
            onDismissRequest = { showOpacityDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Heretical Path") },
            text = {
                Text(
                    text = dialogBody,
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { showOpacityDialog = false }) {
                    Text("I understand", color = WarmWhiteAccent)
                }
            },
        )
    }
}

/**
 * Render pipeline card — shows the full audio signal path from source to DAC.
 * Each stage is a card connected by thin lines with arrow chevrons.
 * Absent stages (no resampling, no headroom) are omitted — pipeline compresses honestly.
 *
 * Share mode must enter through [PipelineCard], which provides the legibility local; a direct call with
 * `shareMode = true` would skip the lift.
 */
@Composable
fun RenderPipelineCard(
    source: SourceMetadata?,
    render: RenderTruth?,
    device: DeviceDiagnostics?,
    resamplerConfig: ResamplerConfiguration?,
    /** Convolver CONVOLUTION row state, projected by the
     *  ViewModel from `ClassificationInputSnapshot.dynamic.convolver` (Q1). */
    convolverRowUiState: ConvolverRowUiState = ConvolverRowUiState.OFF,
    /** Live dynamic row state (DVC dB, channel balance,
     *  Iron Furnace filter mode) projected by the ViewModel from
     *  `ClassificationInputSnapshot.dynamic` (Q1).
      */
    pipelineCardRowsState: PipelineCardRowsState = PipelineCardRowsState.EMPTY,
    eq: com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics? = null,
    /** Sealed Witness: pipeline integrity digest. Null for non-bit-perfect sessions. */
    integrity: IntegrityDigest? = null,
    /** Latching gesture: the card displays via long-press
     *  latch instead of continuous-hold-while-pressed. Dismissal happens via this
     *  callback (X button on the card) or via tap-outside on the surrounding
     *  overlay Box. Null disables the X button (legacy callers). */
    onDismiss: (() -> Unit)? = null,
    /**
     * Currently-playing [com.voxmachinaaudio.player.data.Song] for the non-DSD
     * envelope-hydration path.
     *
     * The envelope row uses a two-path Elvis fallback:
     *   1. `source.envelope` (DSD path — parser-stamped via `forDsd`).
     *   2. Otherwise, derive from `song.containerFormat` via
     *      [com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle.envelopeFromContainerFormat].
     *
     * Defaulted to null for preview/fixture compatibility — legacy callers without
     * the VM projection simply produce no envelope row for non-DSD tracks.
     */
    song: com.voxmachinaaudio.player.data.Song? = null,
    /**
     * Network transcode-witness verdict.
     * Null for local-file sessions — that nullity is the SOURCE → DECODE peek row's
     * network-vs-local visibility gate; see [TranscodeRowDerivation] for the two-state mapping.
     */
    networkTranscodingVerdict: com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict? = null,
    /**
     * The session's clip counts: shown, when nonzero, as a confession
     * on the HEADROOM stage (or on a CLIPPING stage of its own when no headroom stage runs). A confession, not a
     * tier: it reads no fidelity state and moves none. Null before any session publishes.
     */
    clipCounts: com.voxmachinaaudio.player.common.SessionClipCounts? = null,
    modifier: Modifier = Modifier,
    /** The share image's rendering (see [PipelineCard]'s `shareMode`). */
    shareMode: Boolean = false,
) {
    // Two valid simultaneously-null callers:
    //   1. Preview / pre-session caller — no track loaded, no dismiss callback.
    //      Zero-height collapse is correct here.
    //   2. Latched-open caller (long-press card) DURING a track transition —
    //      onDismiss is non-null because the user latched the card open.
    //      EngineDiagnosticsPublisher.clearSourceRenderForTransition() nulls
    //      source + render at transition entry; the latched card must hold its
    //      frame and show blank rows until the new track's values publish,
    //      NOT collapse to zero height (would make the card vanish + reappear).
    // The onDismiss == null disjunct preserves the zero-height legacy/preview
    // contract while the latched path (onDismiss != null) renders the card
    // frame with naturally-blank source/render-dependent rows.
    if (source == null && render == null && onDismiss == null) return

    val voxDims = LocalVoxDimensions.current

    // Lifted scrollState so the scroll bar overlay can read maxValue / value
    // and render an indicator on the right edge.
    val scrollState = rememberScrollState()

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.92f), OuterCardShape)
            .auramiteBorderCard()
            .clip(OuterCardShape),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // voxDims.spacerSm — bucket-aware outer column padding per registry.S2
                .padding(voxDims.spacerSm)
                // Padding right to keep the scroll bar from overlapping content.
                // 6.dp is a sub-bucket sentinel — visual clearance for the 4.dp scroll bar thumb
                // + 2.dp edge gap; driven by scroll-bar geometry, not structural sizing.
                // Share mode: the image has no scroll bar, so no gutter.
                .then(if (shareMode) Modifier else Modifier.padding(end = 6.dp))
                // Safety net: scroll if content exceeds the
                // bounded height supplied by the caller. The caller bounds the
                // card with heightIn(max = ...) so the scroll has a parent to
                // scroll against. The visible scroll bar (right edge of the
                // outer Box) signals scrollability to the user.
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
        // SOURCE + DECODE (merged — always co-present)
        if (source != null) {
            val decoderLabel = when (source.decoderPath) {
                DecoderPath.SOFTWARE_FLAC -> "libFLAC"
                DecoderPath.SOFTWARE_FFMPEG -> "FFmpeg"
                DecoderPath.DSD_DSF_PARSER -> "DSF Parser"
                DecoderPath.DSD_DFF_PARSER -> "DFF Parser"
            }
            PipelineStage("SOURCE → DECODE") {
                // Derivation + collapse extracted
                // to `EnvelopeRenderDerivation` for pure-unit-test coverage.
                val envelope = com.voxmachinaaudio.player.ui.diagnostics
                    .EnvelopeRenderDerivation.derive(source, song)
                if (envelope != null &&
                    !com.voxmachinaaudio.player.ui.diagnostics.EnvelopeRenderDerivation
                        .shouldCollapseInPeek(envelope, source.codec)
                ) {
                    PipelineRow("Envelope", envelope.displayName)
                }
                // When the live decoder witnessed the sample
                // encoding (WAV, WavPack, AIFF), the depth reads "<N>-bit float" / "<N>-bit integer"
                // and a PCM codec label reads "PCM". Null encoding: the row is unchanged.
                // Witness only; no decision reads source.sampleEncoding.
                PipelineRow(
                    "Format",
                    com.voxmachinaaudio.player.ui.diagnostics.SourceFormatRowDerivation.formatRow(
                        codecLabel = source.codec,
                        bitDepth = source.bitDepth,
                        bitrateKbps = source.bitrateKbps,
                        rateLabel = formatRate(source.sampleRateHz),
                        encoding = source.sampleEncoding,
                    ),
                )
                val isDsdDecimated = render?.pipelineDomain == PipelineDomain.FLOAT32
                    && (source.decoderPath == DecoderPath.DSD_DSF_PARSER
                    || source.decoderPath == DecoderPath.DSD_DFF_PARSER)
                val domainLabel = when {
                    isDsdDecimated -> "decimator → 32-bit float"
                    render?.pipelineDomain == PipelineDomain.INTEGER_PASSTHROUGH -> {
                        val depth = source.bitDepth
                        if (depth != null) "${depth}-bit integer" else "integer"
                    }
                    render?.pipelineDomain == PipelineDomain.DOP -> "DoP"
                    render?.pipelineDomain == PipelineDomain.DSD_NATIVE -> "DSD Native"
                    // The decode of a modulated source IS 32-bit float (the unit consumes decoded floats);
                    // the DSD claim belongs to the MODULATION stage below, not to this decode row.
                    render?.pipelineDomain == PipelineDomain.DSD_MODULATED -> "32-bit float"
                    else -> "32-bit float"
                }
                PipelineRow("Decoder", "$decoderLabel → $domainLabel")
                // Source row — additive for network sessions only.
                // sourceIdentifier is populated in OneFilePlaybackOrchestrator.buildPipeline
                // (HTTP branch) via PlaybackSourceResolver.buildHttpStreamSourceMetadata →
                // SourceMetadataFactory.forHttpStream. Value is request.displayName (track
                // title from DIDL-Lite item). Local sessions carry null and this row is
                // omitted — local-path rendering byte-for-byte unchanged.
                // No sigils, no radiance, no underline.
                val sid = source.sourceIdentifier
                if (sid != null) {
                    PipelineRow("Source", sid)
                }
                // Network
                // transcode-witness peek row. Network sessions only: the null check on
                // networkTranscodingVerdict IS the visibility gate (local sessions never carry
                // a verdict — OneFilePlaybackOrchestrator.preparedNetworkDescriptor stays null
                // off the network path). Two-state mapping (verbatim copy) lives in
                // TranscodeRowDerivation, a pure function tested without Compose runtime.
                // Transcoded verdicts are refused before playback opens (Step 5,
                // AndroidPlaybackSourceResolver) and structurally never reach this row.
                val transcodeContent = com.voxmachinaaudio.player.ui.diagnostics
                    .TranscodeRowDerivation.derive(networkTranscodingVerdict)
                if (transcodeContent != null) {
                    val transcodeColor = if (transcodeContent.verified) IntegrityVerified else IntegrityNeutral
                    // registry.L2 Pipeline/metadata sub-strategy: single-primary label/value row →
                    // intra-cell marquee on the weighted value cell, yielding to the ellipsis static
                    // fallback under reduce-motion (registry.L3). rememberReduceMotion() reads the OS
                    // signal directly (parity with the sibling value cells above and VoxScreenHeader).
                    // GEOMETRIC INVARIANT: the Transcode value cell obeys the same
                    // marquee/reduce-motion contract as every other single-primary value cell in this
                    // card — no value cell scrolls under reduce-motion, and none truncates silently
                    // without either the marquee or the ellipsis fallback.
                    val reduceMotion = rememberReduceMotion()
                    var showTranscodeDialog by remember { mutableStateOf(false) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // "Transcoding" (the phenomenon witnessed) over the
                        // bare verb "Transcode" — parity with the elevated readout register.
                        Text(
                            text = "Transcoding",
                            fontFamily = OutfitFontFamily,
                            fontWeight = legibleWeight(),
                            fontSize = 10.sp,
                            color = DimWhite.legible(),
                            modifier = Modifier.width(76.dp),
                        )
                        Text(
                            text = transcodeContent.value,
                            fontFamily = OutfitFontFamily,
                            fontSize = 11.sp,
                            fontWeight = legibleWeight(FontWeight.Medium),
                            color = transcodeColor.legible(),
                            maxLines = if (shareMode) Int.MAX_VALUE else 1,
                            overflow = if (shareMode) androidx.compose.ui.text.style.TextOverflow.Clip else androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .then(if (reduceMotion || shareMode) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE)),
                        )
                        // registry.B2 narrow exception — inline-data-row affordance (18dp,
                        // matches the Sharing/Integrity ⓘ; 48dp would break row-height parity).
                        if (!shareMode) {
                            IconButton(
                                onClick = { showTranscodeDialog = true },
                                modifier = Modifier.size(18.dp).padding(start = 2.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Info,
                                    contentDescription = "Transcoding info",
                                    tint = SoftWhite.copy(alpha = 0.5f),
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                    }
                    if (showTranscodeDialog) {
                        AlertDialog(
                            onDismissRequest = { showTranscodeDialog = false },
                            containerColor = MatteBlack,
                            modifier = Modifier.auramiteBorder(),
                            title = { VoxDialogTitle("Transcoding") },
                            text = {
                                Text(
                                    // "what the server states" over "catalog
                                    // entry" — "catalog" is an internal noun the listener never sees.
                                    text = "The Engine compares the stream's declared type " +
                                        "against what the server states for this track. " +
                                        "\"Verified\" means both were present and agreed. " +
                                        "\"Could not verify\" means the server offered no type " +
                                        "to check against — absence of evidence is not " +
                                        "evidence of transcoding, so the stream is admitted, " +
                                        "not refused.",
                                    color = DimWhite,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.verticalScroll(rememberScrollState()),
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = { showTranscodeDialog = false }) {
                                    Text("I understand", color = WarmWhiteAccent)
                                }
                            },
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // pcmRender is declared here so the CHANNEL CONFORM stage can read
        // channelTransforms too: same cast, single declaration, shared with every consumer below.
        val pcmRender = render as? RenderTruth.PcmRender
        // The modulated family's render truth. A SIBLING of
        // DsdRender, so every `as? DsdRender` consumer below that does not name it fails closed.
        val modulatedRender = render as? RenderTruth.ModulatedDsdRender

        // ---- CHANNEL CONFORM stage ----
        // Mirrors the heretical CHANNEL CONFORM stage (`:421-459`) for the sacred path.
        // Sourced entirely from session-static truth already threaded into this
        // composable: pcmRender.channelTransforms (phase-0 channel-shape transforms
        // TransformationFactory applied, named by SourceAdmissionPolicy) +
        // source.channelCount (the untransformed source's channel count). Rendered
        // AFTER SOURCE → DECODE and BEFORE RESAMPLE/DECIMATION, mirroring the true
        // chain order — SessionFactory's declared dspChain composition emits channel
        // transforms (phase 0) before the resampler stage (SessionFactory.kt:341-366).
        // Hidden when inoperative: composes only when pcmRender != null and
        // channelTransforms is non-empty — a BP/stereo-direct/DSD session's card is
        // unchanged. Derivation extracted to SacredChannelConformCopy.kt
        // for direct unit-test coverage of the real function.
        if (source != null && (pcmRender != null || modulatedRender != null)) {
            val conform = if (pcmRender != null) {
                deriveSacredChannelConform(
                    pcmRender.channelTransforms,
                    source.channelCount,
                    pcmRender.dsdiffChannelOrderWitnessed,
                    wideFixedGain = pcmRender.channelConformFixedGain,
                )
            } else {
                // Modulated: the transforms are a function of the source's channel count alone.
                deriveSacredChannelConform(
                    com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation
                        .channelTransformsFor(source.channelCount),
                    source.channelCount,
                )
            }
            if (conform != null) {
                PipelineStage("CHANNEL CONFORM") {
                    PipelineRow(conform.label, conform.value)
                    if (conform.showOrderCaveat) {
                        // Channel ORDER is, by default,
                        // assumed rather than witnessed (ChannelLayout.inferFromChannelCount
                        // derives layout from channel COUNT only). Mirrors the heretical card's
                        // DimWhite confession register for the same caveat (`:455`).
                        // Confession collapse: a DSDIFF file whose declared order
                        // was actually resolved (conform.orderWitnessed) is no longer an
                        // assumption — collapsing onto the unconditional "Assumed" text would be
                        // a fresh lie (charter.§I.1). Every other multichannel cohort keeps the
                        // "Assumed" wording.
                        val orderCaveat = if (conform.orderWitnessed) {
                            "Witnessed (declared in file)"
                        } else {
                            "Assumed (channel count only)"
                        }
                        PipelineRow("Order", orderCaveat, valueColor = DimWhite)
                    }
                }
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        // RESAMPLE or DECIMATION — shown only if rates differ
        val isDsdSource = source?.decoderPath == DecoderPath.DSD_DSF_PARSER
            || source?.decoderPath == DecoderPath.DSD_DFF_PARSER
        if (source != null && pcmRender != null && source.sampleRateHz != pcmRender.outputSampleRateHz) {
            if (isDsdSource) {
                // DSD decimation — not PCM resampling. The sovereign decimator
                // performed the rate conversion, not the polyphase SRC.
                //
                // When Iron Furnace was engaged between the
                // decimator and the DAC (intermediate ≠ output), the decimator
                // stops at the intermediate rate and IF produces the final
                // output rate. Render both stages. When IF was skipped (RoC
                // behavior — intermediate == output on 44.1 kHz-family-complete
                // DACs), render only the DECIMATION row with the final output
                // rate as the decimation target.
                val decimationTargetRateHz = pcmRender.dsdIntermediateRateHz
                    ?: pcmRender.outputSampleRateHz
                PipelineStage("DECIMATION") {
                    PipelineRow("Convert", "${formatRate(source.sampleRateHz)} → ${formatRate(decimationTargetRateHz)}")
                    PipelineRow("Filter", "Sovereign Decimator")
                }
                if (pcmRender.dsdIntermediateRateHz != null) {
                    Spacer(modifier = Modifier.height(1.dp))
                    PipelineStage("RESAMPLE") {
                        PipelineRow("Convert",
                            "${formatRate(pcmRender.dsdIntermediateRateHz)} → ${formatRate(pcmRender.outputSampleRateHz)}")
                        PipelineRow("Filter", formatResamplerFilter(resamplerConfig))
                        resamplerConfig?.declaredFiguresReadout()?.let { PipelineRow("Measured", it) }
                        clipCounts?.droppedInputText()?.let { PipelineRow("Dropped", it, valueColor = DimWhite) }
                    }
                }
            } else {
                PipelineStage("RESAMPLE") {
                    PipelineRow("Convert", "${formatRate(source.sampleRateHz)} → ${formatRate(pcmRender.outputSampleRateHz)}")
                    PipelineRow("Filter", formatResamplerFilter(resamplerConfig))
                    resamplerConfig?.declaredFiguresReadout()?.let { PipelineRow("Measured", it) }
                    clipCounts?.droppedInputText()?.let { PipelineRow("Dropped", it, valueColor = DimWhite) }
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // BASSPRINT: ONE row, the lift, what the stage adds beyond it (synthesis, onset shaping, the highs) and the loudness, shown only while the
        // TEMPERED stage is in the chain (a live projection of dspChain membership, as CROSSFEED's) AND the displayed
        // resolution is a running stage (the text is derived per tick from it). The stage runs FIRST in the float chain,
        // so it stands before PRE-GAIN and HEADROOM, the chain order of arch.DSP.1(d)(i). No per-tier rows: the one row names each tier that runs.
        val bassText = pipelineCardRowsState.temperedBassText
        if (pipelineCardRowsState.temperedActive && bassText != null) {
            PipelineStage(BENEDICTION_CARD_STAGE) {
                PipelineRow(BENEDICTION_CARD_ROW_LABEL, bassText)
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // Gain staging — two cases, both sourced from live state: live PRE-GAIN sources and the live
        // HEADROOM guard (via dspChain membership).
        //
        // Case A — "PRE-GAIN" (EQ active). Live breakdown from three live sources:
        //   - preampDb        ← pipelineCardRowsState.eqPreampDb (classificationInputFlow)
        //   - userHeadroomDb  ← pipelineCardRowsState.eqUserHeadroomDb (classificationInputFlow)
        //   - autoAttenuationDb ← eq?.autoAttenuationDb (EqDiagnostics, live via hot-swap)
        //   - effectivePreGainDb computed locally as the sum (not read from static pcmRender)
        //   Visibility: eqMasterEnabled && computedEffectivePreGainDb != 0f
        //   Source discipline: the PRE-GAIN row must track live EQ state so
        //   mid-session preamp changes (slider moves, band edits) update the display.
        //
        // Case B — "HEADROOM" (HeadroomApplier active, EQ absent, non-BP). Doctrinal constant:
        //   - Value: HeadroomApplier.STABLE_HEADROOM_DB (-2 dB, the canonical safety-net)
        //   - Visibility: pipelineCardRowsState.headroomApplierActive — a live projection of
        //     HEADROOM_APPLIER presence in dspChain, updated by recomputeLiveFidelity on every
        //     EQ hot-swap (the dspChain is live).
        //   Source discipline: HeadroomApplier's chain membership
        //   is live-managed. The row tracks the runtime reality of whether the stage is running,
        //   not a session-build snapshot.
        //
        // Mutual exclusivity: under the mutex (SessionFactory.kt:305-310 and
        // EqConfiguration.kt:28, enforced at runtime),
        // HEADROOM_APPLIER and EQUALIZER are never simultaneously in dspChain. So
        // eqMasterEnabled and headroomApplierActive are never both true — the two if blocks
        // are guaranteed disjoint.
        //
        // Case C — BIT_PERFECT: both gates fail naturally. Under BP, eqMasterEnabled is false
        // (EQ can't run) and headroomApplierActive is false (HeadroomApplier not wired). Row hidden.

        // Case A — PRE-GAIN row with live component breakdown.
        if (pipelineCardRowsState.eqMasterEnabled) {
            val livePreampDb = pipelineCardRowsState.eqPreampDb
            val liveUserHeadroomDb = pipelineCardRowsState.eqUserHeadroomDb
            val liveAutoAttenuationDb = eq?.autoAttenuationDb ?: 0f
            val computedEffectivePreGainDb = livePreampDb + liveUserHeadroomDb + liveAutoAttenuationDb
            if (computedEffectivePreGainDb != 0f) {
                val parts = mutableListOf<String>()
                if (kotlin.math.abs(livePreampDb) >= 0.05f) parts.add("pre ${formatDb(livePreampDb)}")
                if (kotlin.math.abs(liveUserHeadroomDb) >= 0.05f) parts.add("hdr ${formatDb(liveUserHeadroomDb)}")
                if (kotlin.math.abs(liveAutoAttenuationDb) >= 0.05f) parts.add("auto ${formatDb(liveAutoAttenuationDb)}")
                val detail = if (parts.isNotEmpty()) " (${parts.joinToString(" · ")})" else ""
                PipelineStage("PRE-GAIN") {
                    PipelineRow("Gain", "${formatDb(computedEffectivePreGainDb)} dB$detail")
                }
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        // Case B — HEADROOM row with doctrinal -2 dB.
        // Live-sourced visibility via headroomApplierActive (dspChain membership).
        //
        // I13b, the clip confession: the session's clamp count, when nonzero, is a row of this stage; with no
        // headroom stage running (Bit Perfect at digital volume above unity, say) it stands in a CLIPPING stage
        // of its own. Truth when nonzero, plainly labelled; it moves no tier.
        val clipConfession = clipCounts?.confessionText()
        if (pipelineCardRowsState.headroomApplierActive) {
            PipelineStage("HEADROOM") {
                PipelineRow("Attenuation", "${formatDb(HeadroomApplier.STABLE_HEADROOM_DB)} dB")
                if (clipConfession != null) PipelineRow("Clamped", clipConfession, valueColor = DimWhite)
            }
            Spacer(modifier = Modifier.height(1.dp))
        } else if (clipConfession != null) {
            PipelineStage("CLIPPING") {
                PipelineRow("Clamped", clipConfession, valueColor = DimWhite)
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // EQ — shown only when active and non-flat.
        // Truthful order: EQ runs BEFORE dither (dither is inside PcmPacker).
        //
        // Visibility gate is pipelineCardRowsState.eqMasterEnabled
        // (Q1-compliant, classificationInputFlow-sourced) rather than `eq != null`
        // (staticDiag-sourced). The two flows can briefly diverge between emissions,
        // which would cause a stale EQ row to appear/disappear out of sync with
        // the other classificationInputFlow-driven rows. The rich display content
        // (mode, band counts, peak) is not available in EqDynamicState, so eq is still
        // consulted for content — but the visibility gate has moved to the unified flow.
        if (pipelineCardRowsState.eqMasterEnabled && eq != null) {
            val modeLabel = if (eq.mode == com.voxmachinaaudio.player.engine.dsp.EqMode.GRAPHIC) "Graphic" else "Parametric"
            PipelineStage("EQ") {
                PipelineRow("Mode", "$modeLabel · ${eq.activeBandCount}/${eq.bandCount} bands")
                if (eq.peakGainDb > 0f) {
                    PipelineRow("Peak", "${formatSignedDb(eq.peakGainDb)} dB @ ${"%.0f".format(eq.peakGainFrequencyHz)} Hz")
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // CROSSFEED — shown only when active.
        // Truthful position in the float chain: AFTER EQ, BEFORE CONVOLVER.
        // Crossfeed is a stereo image relaxation filter (Bauer BS2B single-pole filters);
        // on or off, no mid-session bypass (same doctrine as Convolver).
        //
        // Visibility sourced from PipelineCardRowsState.crossfeedActive —
        // a live projection of CROSSFEED presence in dspChain, updated by
        // recomputeLiveFidelity on hot-swap (the dspChain is live).
        if (pipelineCardRowsState.crossfeedActive) {
            val presetLabel = pipelineCardRowsState.crossfeedPresetLabel ?: "—"
            PipelineStage("CROSSFEED") {
                PipelineRow("Preset", presetLabel)
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // AUDITORY COMP — shown only when active.
        // Truthful position in the float chain: AFTER CROSSFEED, BEFORE CONVOLVER.
        // Auditory compensation is on or off — no mid-session bypass (same doctrine
        // as Crossfeed and Convolver).
        //
        // Visibility sourced from PipelineCardRowsState.auditoryCompActive — a live
        // projection of AUDITORY_COMPENSATION presence in dspChain, updated by
        // recomputeLiveFidelity on hot-swap (the dspChain is live).
        if (pipelineCardRowsState.auditoryCompActive) {
            val refLevel = pipelineCardRowsState.auditoryCompReferenceLevelDb
            PipelineStage("AUDITORY COMP") {
                if (refLevel != null) {
                    PipelineRow("Reference", "${"%.0f".format(refLevel)} dB SPL")
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // CONVOLUTION — shown only when active.
        // Truthful position in the float chain: AFTER EQ, BEFORE PcmPacker.
        // Convolver runs in the float producer thread; the IR is the session's
        // own at construction and republished live at every hot-swap commit. Convolver is on or off — there is no bypass.
        //
        // Row state is a ViewModel projection of
        // ClassificationInputSnapshot.dynamic.convolver + structural IR
        // metadata, not a direct RenderTruth read. Composables
        // never read engine internals; the ViewModel projects.
        // A room that was wanted and could not be built keeps the stage open with one stated row: gated things are
        // greyed in place, never hidden. Derived live from the failure fact, which the manager clears when a room is built.
        val roomBuildFailure = convolverRowUiState.roomBuildFailure
        if (pcmRender != null && roomBuildFailure != null && !convolverRowUiState.masterEnabled) {
            PipelineStage("CONVOLUTION") {
                PipelineRow("Room", roomBuildFailureLabel(roomBuildFailure))
            }
            Spacer(modifier = Modifier.height(1.dp))
        }
        if (pcmRender != null && convolverRowUiState.masterEnabled) {
            val name = convolverRowUiState.irName ?: "(unknown)"
            val taps = convolverRowUiState.irTaps
            val partitions = convolverRowUiState.irPartitions
            val peakDb = convolverRowUiState.irPeakGainDb
            val peakHz = convolverRowUiState.irPeakGainHz
            PipelineStage("CONVOLUTION") {
                PipelineRow("IR", name)
                if (taps != null && partitions != null) {
                    PipelineRow("Length", "$taps taps · $partitions partitions")
                } else if (taps != null) {
                    PipelineRow("Length", "$taps taps")
                }
                // The kernel's measured peak gain (max|H| of its frequency response), a readout only. Shown when it is a gain
                // above +0.05 dB; the all-zero IR (negative infinity) and levels below it add nothing to the card.
                convolverPeakRowValue(peakDb, peakHz)?.let { PipelineRow("Peak gain", it) }
                // Iron Gift: show the re-resample when IR source rate ≠ session rate.
                val srcRate = convolverRowUiState.loadedIrSourceRateHz
                val actRate = convolverRowUiState.activeIrSampleRateHz
                if (srcRate != null && actRate != null && srcRate != actRate) {
                    PipelineRow("Rate", "${srcRate / 1000} kHz → ${actRate / 1000} kHz")
                }
                // The cut, stated: shown only where the kept room is shorter than its file. Derived here from
                // the carried facts (file frames, both rates, taps), never latched, so a live IR change moves it.
                val fileFrames = convolverRowUiState.irFileFrames
                if (fileFrames != null && srcRate != null && actRate != null && taps != null) {
                    val room = irKeptRoom(fileFrames, srcRate, taps, actRate)
                    if (room != null && room.cut) {
                        PipelineRow("Kept", room.keptOfFileLabel())
                    }
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // MODULATION: the float-to-1-bit stage of a modulated
        // session, after every float transform and before PACK. Every row is the modulating unit's
        // own description carried in the render truth (ModulationStageDerivation), never a constant.
        // The headroom row is the unit's intrinsic modulation reference, stated as such - never a
        // "loss". There is no HEADROOM stage here (the HeadroomApplier never runs on this path) and
        // no INTEGRITY stage (a modulated stream has no source CRC to witness).
        if (modulatedRender != null) {
            val modulationRows = com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation
                .derive(modulatedRender)
            PipelineStage("MODULATION") {
                PipelineRow("Target", modulationRows.target)
                PipelineRow("Oversample", modulationRows.oversample)
                PipelineRow("Headroom", modulationRows.headroom)
                PipelineRow("Delay", modulationRows.delay)
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // PACK — format stage with optional dither sub-row. PcmPacker performs
        // the float→int conversion here. The Output row prints packOutputLabel:
        // the output depth in plain words ("24-bit", "24-bit · padded to 32",
        // "16-bit · padded to 24"), or the DSD transport ("DoP" / "DSD Native").
        // The sub-row shows "TPDF · float → integer"
        // when §PK1 TPDF dither was applied (programDitherApplied = true), and
        // "no dither · float → integer" when the user has selected The Burr
        // (programDitherApplied = false, packer calls roundToInt — round-to-nearest,
        // NOT floor/truncation). The row is gated on packerDitherActive (output < 32):
        // S32_LE output is excluded because packS32_LE never dithers (§PK1), and
        // BIT_PERFECT sessions never reach this row (no dither on the BP path).
        // The −2 dB headroom ensures all WIDE/SM sub-32 samples are off-lattice,
        // so the round-vs-dither choice is real wherever this row appears. The Burr
        // is honoured on every sub-32-bit output session, not only on narrowing
        // pins. The
        // "clean equal-depth float session reaching the packer" concern is structurally
        // closed: the −2 dB headroom guarantees fractional samples on every WIDE/SM
        // sub-32 path. The dither lives as a sub-row in this card because PcmPacker
        // IS the dither site — same physical operation, not two adjacent stages.
        // DSD paths render PACK with the transport mode (DSD Native / DoP) and
        // never carry a dither sub-row.
        //
        // One merged stage card (PACK + DITHER · PACKER) carrying both rows
        // instead of two separate cards. Saves ~28 dp of vertical space when active.
        if (pcmRender != null) {
            PipelineStage("PACK") {
                PipelineRow("Output", packOutputLabel(pcmRender.payloadFormat, pcmRender.outputBitDepth))
                if (pcmRender.packerDitherActive) {
                    PipelineRow(
                        "Dither",
                        if (pcmRender.programDitherApplied) "TPDF · float → integer"
                        else "no dither · float → integer",
                    )
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        } else if (render != null) {
            // A modulated render's wire IS native DSD: PACK states the wire's transport.
            val dsdRender = (render as? RenderTruth.DsdRender) ?: modulatedRender?.wire
            if (dsdRender != null) {
                val transportLabel = when (dsdRender.transportMode) {
                    com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode.NATIVE -> "DSD Native"
                    com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode.DOP -> "DoP"
                }
                PipelineStage("PACK") {
                    PipelineRow("Output", transportLabel)
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // DIGITAL VOLUME — post-reservoir gain stage. Carries up to three
        // sub-rows (Level always, Balance when engaged, Dither when sub-32-bit)
        // because they are all aspects of the same physical ApplyGain operation
        // — DVC sets the level, Channel Balance shifts the per-channel
        // weighting, and the gain dither (Honest Quantization II) decorrelates
        // the multiply-truncate quantization error. Truthful position: after
        // PACK, before DAC. Pipeline card reads live values (T1 exception),
        // not static RenderTruth.
        //
        // One merged stage card (DIGITAL VOLUME + BALANCE + DITHER · GAIN)
        // carrying multiple rows instead of three separate cards. Saves ~56 dp of vertical space
        // when all three are active.
        //
        // Independent dither event from PACK's packer dither — when both
        // dither sub-rows appear (one in PACK, one here), the path is
        // honestly double-dithered, each stage decorrelating a different
        // multiply-truncate error. See Codex Machina "On Double Dithering".
        if (render != null && render.digitalVolumeEnabled) {
            val dvcDb = pipelineCardRowsState.digitalVolumeDb
            val balLeft = pipelineCardRowsState.channelBalanceLeftDb
            val balRight = pipelineCardRowsState.channelBalanceRightDb
            val balanceEngaged = kotlin.math.abs(balLeft) > 0.05f ||
                kotlin.math.abs(balRight) > 0.05f
            PipelineStage("DIGITAL VOLUME") {
                PipelineRow("Level", "${formatDb(dvcDb)} dB")
                if (balanceEngaged) {
                    PipelineRow(
                        "Balance",
                        "${formatSignedDb(balLeft)} / " +
                            "${formatSignedDb(balRight)} dB",
                    )
                }
                if (pcmRender?.gainDitherActive == true) {
                    PipelineRow("Dither", "TPDF · post-reservoir")
                }
            }
            Spacer(modifier = Modifier.height(1.dp))

            // NORMALIZATION — post-reservoir source-selected scalar, shown only when a
            // source is active (non-null dB). Same ApplyGain boundary as DVC, subfeature
            // of DVC. Source-aware: REPLAYGAIN or LOUDNESS.
            //
            // The REPLAYGAIN branch below renders as plain ReplayGain:
            // title "REPLAY GAIN", same PipelineRow shape, same value
            // source semantics; only the source SELECTION varies.
            val normDb = pipelineCardRowsState.normalizationDb
            val normSource = pipelineCardRowsState.normalizationSource
            if (normDb != null && normSource != null) {
                val stageTitle = normalizationStageTitle(normSource)
                if (stageTitle != null) {
                    PipelineStage(stageTitle) {
                        PipelineRow("Level", "${formatDb(normDb)} dB")
                    }
                    Spacer(modifier = Modifier.height(1.dp))
                }
            }
        }

        // DAC — device stage (always shown when device exists). Device prints the
        // device name alone; Mode prints the opened alternate setting, plus the
        // alt's declared bit resolution when a PCM render is present and the
        // descriptor supplied one; Rate prints the output sample rate.
        if (device != null) {
            val rateHz = pcmRender?.outputSampleRateHz
                ?: (render as? RenderTruth.DsdRender)?.outputSampleRateHz
                ?: modulatedRender?.wire?.outputSampleRateHz
            PipelineStage("DAC") {
                PipelineRow("Device", device.deviceName)
                PipelineRow(
                    "Mode",
                    "Alt ${device.chosenAltSetting}" +
                        if (pcmRender != null && device.chosenBitResolution != null) " · ${device.chosenBitResolution}-bit" else "",
                )
                if (rateHz != null) PipelineRow("Rate", formatRate(rateHz))
            }
            Spacer(modifier = Modifier.height(1.dp))
        }

        // INTEGRITY (integrity-eligible sessions only)
        // Absent - not "UNVERIFIABLE" - for a modulated render: the stream has no source CRC to witness.
        if (integrity != null && modulatedRender == null) {
            PipelineStage("INTEGRITY") {
                val srcHex = "0x${"%08X".format(integrity.sourceCrc32)}"
                val tspHex = "0x${"%08X".format(integrity.transportCrc32)}"
                val (statusText, statusColor) = when (integrity.status) {
                    IntegrityStatus.VERIFIED -> "VERIFIED" to IntegrityVerified
                    IntegrityStatus.MISMATCH -> "MISMATCH" to IntegrityMismatch
                    IntegrityStatus.ALTERED -> "ALTERED" to IntegrityVerified  // warm amber — intentional
                    IntegrityStatus.UNVERIFIABLE -> "UNVERIFIABLE" to IntegrityNeutral
                }
                // Share mode: the status word alone, as the screen
                // derives it. No hashes, no sentence (never the `.random()` verdict pools), so no
                // wording can be false for any witness kind. The stage stays absent wherever the
                // screen has none (the enclosing guard).
                if (shareMode) {
                    PipelineRow("Status", statusText, valueColor = statusColor)
                    return@PipelineStage
                }
                // Layout selection:
                //  - reconciledCrc32 != null: 4-column (Source / URB / Reconciled / Status) — DSD_NATIVE.
                //  - else: 3-column (Source / URB / Status).
                // There is no mono-dupe "L=R ✓/✗" glyph column:
                // a ✓/✗ scoreboard reads as gamification, unfit for the player. The
                // channelDupeMatch witness surfaces ONLY in the Advanced Diagnostics text row;
                // mono-dupe sessions render the plain 3-column card like every other session.
                // reconciledCrc32 (DSD_NATIVE) is the sole remaining 4th-column trigger.
                // Bucket-conditional data-row size: Compact + Regular shrink CRC hex
                // and Status text from 9.sp → 7.sp so 10-char Monospace "0x________"
                // and "UNVERIFIABLE" fit their weight(1f) / weight(0.8f) columns at
                // fontScale 1.0. Width chain (3-col path, card fillMaxWidth(0.82f)):
                // Regular 390dp → source/URB col 97.8dp, status col 78.2dp;
                // Compact-Short 320dp → source/URB 80.1dp, status 64.1dp.
                // At 9.sp Outfit "UNVERIFIABLE" needs ~72dp → wraps in 64.1dp; at
                // 7.sp it needs ~56dp → holds with margin. Large keeps 9.sp
                // (TC44Grip 440dp → status col 87.6dp, holds 9.sp with ~15dp margin).
                // Exhaustive `when` (not `==`) so XLarge/XXLarge
                // route with Large's behavior by identity, and the compiler forces a
                // decision at any future VoxScreenClass addition instead of silently
                // falling through to the else-branch 7.sp (Compact/Regular) size.
                val dataFontSize = when (LocalVoxDimensions.current.screenClass) {
                    VoxScreenClass.Large, VoxScreenClass.XLarge, VoxScreenClass.XXLarge -> 9.sp
                    VoxScreenClass.Compact, VoxScreenClass.Regular -> 7.sp
                }
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                    Text("Source", fontFamily = OutfitFontFamily, fontWeight = legibleWeight(), fontSize = 8.sp,
                        color = DimWhite.legible(), modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text("URB", fontFamily = OutfitFontFamily, fontWeight = legibleWeight(), fontSize = 8.sp,
                        color = DimWhite.legible(), modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (integrity.reconciledCrc32 != null) {
                        Text("Reconciled", fontFamily = OutfitFontFamily, fontWeight = legibleWeight(), fontSize = 8.sp,
                            color = DimWhite.legible(), modifier = Modifier.weight(1f),
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    Text("Status", fontFamily = OutfitFontFamily, fontWeight = legibleWeight(), fontSize = 8.sp,
                        color = DimWhite.legible(), modifier = Modifier.weight(0.8f),
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                    Text(srcHex, fontFamily = FontFamily.Monospace, fontSize = dataFontSize,
                        fontWeight = legibleWeight(FontWeight.Medium), color = SoftWhite.legible(),
                        modifier = Modifier.weight(1f))
                    Text(tspHex, fontFamily = FontFamily.Monospace, fontSize = dataFontSize,
                        fontWeight = legibleWeight(FontWeight.Medium), color = SoftWhite.legible(),
                        modifier = Modifier.weight(1f))
                    if (integrity.reconciledCrc32 != null) {
                        val recHex = "0x${"%08X".format(integrity.reconciledCrc32)}"
                        Text(recHex, fontFamily = FontFamily.Monospace, fontSize = dataFontSize,
                            fontWeight = legibleWeight(FontWeight.Medium), color = SoftWhite.legible(),
                            modifier = Modifier.weight(1f))
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(0.8f),
                    ) {
                        Text(statusText, fontFamily = OutfitFontFamily, fontSize = dataFontSize,
                            fontWeight = legibleWeight(FontWeight.SemiBold), color = statusColor.legible())
                        // (i) info button: always present except MISMATCH (self-evident)
                        if (integrity.status != IntegrityStatus.MISMATCH) {
                            var showInfoDialog by remember { mutableStateOf(false) }
                            // registry.B2 narrow exception — inline-data-row affordance.
                            // The (i) info button shares a Row with hash text columns
                            // (Source / URB Submission / Reconciled / Status) whose
                            // baselines must align as a data table. Enforcing the 48dp
                            // touch-target floor inflates the Row to 48dp and offsets the
                            // status text ~18dp below the hash baselines. Restored to
                            // .size(18.dp).padding(start = 2.dp) per the inline-data-row
                            // exception.
                            // Touch target 18dp accepted; tertiary informational
                            // affordance — the dialog content is also discoverable via the
                            // Sealed Witness diagnostic surface in Advanced Diagnostics.
                            IconButton(
                                onClick = { showInfoDialog = true },
                                modifier = Modifier.size(18.dp).padding(start = 2.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Info, "Info",
                                    tint = SoftWhite.copy(alpha = 0.5f),
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                            if (showInfoDialog) {
                                // The remember key-set
                                // includes channelDupeMatch so re-keying picks up axis transitions.
                                //
                                // KEY CONTRACT: the
                                // key-set must contain EXACTLY what the lambda consumes, and a
                                // DERIVED PREDICATE must be keyed as that predicate, never as its
                                // raw source field. `sealedWitnessJudgment` ends in `.random()`, so
                                // any spurious re-key redraws a fresh sentence into an already-open
                                // dialog. Keying the raw `reconciledCrc32: Long` while the body
                                // reads only `!= null`; that Long is a running CRC refreshed on the
                                // pacing loop's 100 ms snapshot floor, so on every source carrying a
                                // reconciled CRC the prose would re-roll ~10x/sec under the reader's eye.
                                // That cohort is `reverseBits || dsdBytesPerSample > 1`
                                // (DsdNativePayloadAssembler.kt:93) — i.e. DSF at bps=1, which is
                                // LSB-first, plus any DSD needing a
                                // channel transpose. NOT all DSF: bps=8 DSF parses MSB-first, so
                                // `reverseBits` is false for it (DsfContainerParser.kt:261).
                                // PCM never carries one — the INTEGER_PASSTHROUGH arm
                                // (PacedStreamingSession.kt:1939) omits the parameter entirely and
                                // inherits the null default (IntegrityDigest.kt:121).
                                // Keying the nullity keeps the
                                // contract — "picked once per dialog open, stable within
                                // that" — while a status or channelDupeMatch
                                // transition still re-keys live. One caveat on that, for the reader
                                // who assumes "re-key" covers every status: a transition INTO
                                // MISMATCH does not re-key this text, because the `!= MISMATCH` guard
                                // above unmounts the whole affordance — button and open dialog alike.
                                // The verdict still reaches the user via the row's own status column;
                                // it simply never arrives through this dialog. Widen this key-set
                                // again only with a field the lambda genuinely reads.
                                val witnessText = remember(integrity.status, integrity.reconciledCrc32 != null, integrity.channelDupeMatch) {
                                    sealedWitnessJudgment(
                                        integrity.status,
                                        integrity.reconciledCrc32 != null,
                                        integrity.channelDupeMatch,
                                    )
                                }
                                AlertDialog(
                                    onDismissRequest = { showInfoDialog = false },
                                    containerColor = MatteBlack,
                                    modifier = Modifier.auramiteBorder(),
                                    title = { VoxDialogTitle("Sealed Witness") },
                                    text = { Text(
                                        witnessText,
                                        color = DimWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                    ) },
                                    confirmButton = {
                                        TextButton(onClick = { showInfoDialog = false }) {
                                            Text("I understand", color = WarmWhiteAccent)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // VERDICT
        if (render != null) {
            Spacer(modifier = Modifier.height(4.dp))
            val (label, color) = when (render.fidelity) {
                RenderFidelity.BIT_PERFECT -> "BIT PERFECT" to BadgeBitPerfect
                RenderFidelity.DIGITALLY_ATTENUATED -> "DIGITALLY ATTENUATED" to SoftWhite
                RenderFidelity.LOSSLESS_PROCESSING -> "LOSSLESS PROCESSING" to BadgeLosslessProcessing
                RenderFidelity.LOSSLESS_PROCESSING_ATT -> "LOSSLESS PROCESSING · ATT" to BadgeLosslessProcessing
                RenderFidelity.DSP_ACTIVE -> "DSP ACTIVE" to BadgeDspActive
                RenderFidelity.DSP_ACTIVE_ATT -> "DSP ACTIVE · ATT" to BadgeDspActive
                RenderFidelity.DSD_MODULATED -> MODULATED_DSD_DISPLAY_NAME.uppercase() to BadgeDsdModulated
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(color.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                    .border(0.8.dp, color.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontFamily = OutfitFontFamily,
                    fontSize = 11.sp,
                    fontWeight = legibleWeight(FontWeight.SemiBold),
                    letterSpacing = 1.2.sp,
                    color = color.legible(),
                )
            }
        }
        }  // end inner Column

        // ---- Scroll bar indicator (right edge) ----
        // Visible scroll thumb signaling scrollability to the user. Sized
        // proportionally to the visible-vs-total ratio; positioned by the
        // current scroll offset. Only renders when there's actually
        // overflow (scrollState.maxValue > 0).
        if (!shareMode && scrollState.maxValue > 0) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(4.dp)
                    .align(Alignment.CenterEnd)
                    .padding(end = 2.dp, top = 4.dp, bottom = 4.dp),
            ) {
                val trackHeightPx = constraints.maxHeight.toFloat()
                // Visible fraction = visible / (visible + maxValue).
                // Use viewportSize when available; fall back to a sensible default.
                val viewport = scrollState.viewportSize.toFloat().coerceAtLeast(1f)
                val totalContent = viewport + scrollState.maxValue.toFloat()
                val thumbFraction = (viewport / totalContent).coerceIn(0.05f, 1f)
                val thumbHeightPx = trackHeightPx * thumbFraction
                val scrollFraction =
                    if (scrollState.maxValue > 0) {
                        scrollState.value.toFloat() / scrollState.maxValue.toFloat()
                    } else 0f
                val maxOffsetPx = trackHeightPx - thumbHeightPx
                val offsetPx = maxOffsetPx * scrollFraction

                // Track (faint background line)
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(2.dp)
                        .align(Alignment.Center)
                        .background(
                            DimWhite.copy(alpha = 0.12f),
                            RoundedCornerShape(1.dp),
                        ),
                )
                // Thumb (the visible scroll position indicator)
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(with(androidx.compose.ui.platform.LocalDensity.current) { thumbHeightPx.toDp() })
                        .offset {
                            IntOffset(
                                x = 0,
                                y = offsetPx.toInt(),
                            )
                        }
                        .background(
                            WarmWhiteAccent.copy(alpha = 0.55f),
                            RoundedCornerShape(2.dp),
                        ),
                )
            }
        }

        // ---- Dismiss X button (upper-right corner) ----
        // Tap to close the card without dismissing via tap-outside. Renders
        // only when an onDismiss callback was supplied (legacy callers can
        // omit it). Positioned in the top-end corner.
        // No Modifier.size(28.dp): it is below the 48dp floor per registry.B2 and
        // Geometric Canon II.5. minimumInteractiveComponentSize() restores 48dp touch target
        // while keeping the visual ✕ glyph at fontSize=16.sp.
        if (onDismiss != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "✕",
                    fontFamily = OutfitFontFamily,
                    fontSize = 16.sp,
                    fontWeight = legibleWeight(FontWeight.Normal),
                    color = DimWhite.copy(alpha = 0.7f).legible(),
                )
            }
        }
    }  // end outer Box
}

// ---- Stage card ----

@Composable
private fun PipelineStage(name: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(StageCardBg, StageShape)
            // Vertical padding of 2.dp (saves ~2 dp per stage card).
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            text = name,
            fontFamily = OutfitFontFamily,
            fontSize = 10.sp,
            fontWeight = legibleWeight(FontWeight.SemiBold),
            letterSpacing = 1.2.sp,
            color = StageLabelColor.legible(),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 1.dp)
                .height(0.5.dp)
                .background(
                    Brush.horizontalGradient(
                        0.00f to Color.Transparent,
                        0.15f to AuramiteDim.copy(alpha = 0.25f),
                        0.50f to Auramite.copy(alpha = 0.40f),
                        0.85f to AuramiteDim.copy(alpha = 0.25f),
                        1.00f to Color.Transparent,
                    )
                ),
        )
        content()
    }
}

// ---- Key-value row ----

@Composable
private fun PipelineRow(label: String, value: String) {
    PipelineRow(label, value, valueColor = SoftWhite)
}

/**
 * PipelineRow variant with an explicit value colour.
 *
 * Used when the value must render in the confession register ([DimWhite]) rather than the
 * standard witnessed-value register ([SoftWhite]) — e.g. an assumed upstream value that
 * cannot be directly witnessed.
 */
@Composable
private fun PipelineRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 0.dp),
    ) {
        Text(
            text = label,
            fontFamily = OutfitFontFamily,
            fontWeight = legibleWeight(),
            fontSize = 10.sp,
            color = DimWhite.legible(),
            // Sub-bucket sentinel: fixed 76dp label column, NOT a
            // VoxDimensions token. The longest labels ("Auditory Comp" and "Endpoint Rate", both 13
            // chars at 10sp, measured ~69dp
            // < 76dp) fit at font scale ≤1.5 within this width; at FS 2.0 they wrap under the value
            // column (an accepted degradation on this dense diagnostics panel, not a clip). Constant
            // by intent so key/value rows align across the card regardless of screen-class bucket.
            modifier = Modifier.width(76.dp),
        )
        Text(
            text = value,
            fontFamily = OutfitFontFamily,
            fontSize = 11.sp,
            fontWeight = legibleWeight(FontWeight.Medium),
            color = valueColor.legible(),
        )
    }
}

// ---- Connector between stages ----

// ---- Helpers ----

/** The Convolver row's statement of a room that could not be built (stated, never dropped silently). */
internal fun roomBuildFailureLabel(failure: com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure): String {
    val rate = formatRate(failure.rateHz)
    return when (failure.reason) {
        com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure.Reason.BUILD ->
            "not built at $rate: the native build failed"
        com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure.Reason.REFIT ->
            "not built at $rate: its IR could not be fitted"
    }
}

private fun formatRate(hz: Int): String = when {
    hz % 1000 == 0 -> "${hz / 1000} kHz"
    else -> "${"%.1f".format(hz / 1000.0)} kHz"
}

/**
 * The SINGLE human-readable bit-depth/encoding display mapping: an [android.media.AudioFormat]
 * `ENCODING_*` value → `"<N>-bit <float|integer>"`, or `null` when the encoding is unrecognized.
 *
 * Both the penitent Stream Rate row and the Endpoint Rate row route through this one function — no second
 * inline mapping (the helper test asserts against this real source).
 *
 * 32-bit maps correctly: `ENCODING_PCM_32BIT` is "32-bit integer", never "16-bit" (an `else -> 16` fallthrough would
 * mis-render it). A regression assertion pins it.
 *
 * Fail-closed: an exotic-but-valid `aaudio_format_t`-derived ENCODING_* the Engine never packs
 * (IEC 61937, proprietary, or 0 = absent) returns `null` → the caller SUPPRESSES the row (treated as
 * "format not present"). Never crashes, never mis-renders.
 *
 * Note: `ENCODING_PCM_24BIT_PACKED` / `ENCODING_PCM_32BIT` are API 31+ constants; comparing against
 * them at lower API levels is harmless (the values never appear there), so no SDK guard is needed.
 */
internal fun encodingDisplayLabel(encoding: Int): String? = when (encoding) {
    AudioFormat.ENCODING_PCM_FLOAT        -> "32-bit float"
    AudioFormat.ENCODING_PCM_32BIT        -> "32-bit integer"
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit integer"
    AudioFormat.ENCODING_PCM_16BIT        -> "16-bit integer"
    else                                  -> null
}

/**
 * PACK Output row label for a PCM render: the output depth in plain words, taken from the packed
 * [format] and the output [depth] (bits). Native-width formats print `"<depth>-bit"`; formats whose
 * sample sits inside a wider subslot append the container (`"<depth>-bit · padded to 32"` /
 * `"<depth>-bit · padded to 24"`); the DSD transports print `"DoP"` / `"DSD Native"`.
 * The `when` is exhaustive with no `else`, so a new [PayloadFormat] fails to compile until it is labelled.
 */
internal fun packOutputLabel(format: PayloadFormat, depth: Int): String = when (format) {
    PayloadFormat.S16_LE,
    PayloadFormat.S24_3LE,
    PayloadFormat.S32_LE -> "$depth-bit"
    PayloadFormat.S24_IN_32,
    PayloadFormat.S24_IN_32_LSB,
    PayloadFormat.S16_IN_4BYTE_SUBSLOT -> "$depth-bit · padded to 32"
    PayloadFormat.S16_IN_S24_3LE -> "$depth-bit · padded to 24"
    PayloadFormat.DOP_24 -> "DoP"
    PayloadFormat.DSD_RAW -> "DSD Native"
}

/**
 * Endpoint Rate disclosure gate. Returns the endpoint
 * format display label (`"<N>-bit <float|integer>"`) ONLY when the platform-REPORTED hardware-endpoint
 * values are present; `null` suppresses the Endpoint Rate row (and the caller falls back to the single
 * bare Rate row). These values are reported by AAudio from a lower layer of the stack — they are NOT
 * wire-witnessed by the Engine (only the sacred USB-iso path may claim wire witness).
 *
 * Gate (explicit, not sentinel-default-only):
 *  - `apiLevel >= 34` — `getHardware*` does not bind below 34, so no endpoint values exist; AND
 *  - `hardwareSampleRate > 0` — value-present (a realized 0 Hz endpoint is impossible / inert); AND
 *  - `encodingDisplayLabel(hardwareFormat) != null` — a recognized format (fail-closed: an
 *    unrecognized / absent (0) format suppresses rather than crashes or mis-renders).
 *
 * Single derivation point for the gate so the UI selection and its test agree.
 */
internal fun endpointDisclosureLabel(apiLevel: Int, hardwareSampleRate: Int, hardwareFormat: Int): String? =
    if (apiLevel >= 34 && hardwareSampleRate > 0) encodingDisplayLabel(hardwareFormat) else null

/**
 * Whether the given posture renders the STREAM CHARACTERISTICS block (the unified native-AAudio stage
 * that holds the Stream Rate / Endpoint Rate rows): the two penitent tiers only.
 *
 * Single shared predicate so the composable's block guard and the reconnect-suppression test cannot
 * drift. A route-gone reconnect short-circuits to [HereticalPosture.PenitentDenied] (the
 * wired-disconnect wedge), which is NOT a penitent-stream posture → the whole block, and the Endpoint
 * row with it, is suppressed.
 */
internal fun isPenitentStreamPosture(posture: HereticalPosture): Boolean =
    posture is HereticalPosture.PenitentGranted || posture is HereticalPosture.PenitentNative

/**
 * Derive the heretical badge verdict text for the pipeline card VERDICT box.
 *
 * Posture dispatch:
 * - [HereticalPosture.Resigned] → HERETICAL family: "HERETICAL · NATIVE DSD · <route>" when
 *   [isNativeDsd], "HERETICAL · DECIMATED · <route>" when [isDsdSource] only (decimated fallback),
 *   or "HERETICAL · <route>" for PCM.
 * - [HereticalPosture.PenitentGranted] → PENITENT · GRANTED [· modifier].
 * - [HereticalPosture.PenitentNative] → PENITENT · NATIVE [· modifier]; rate-changing transforms
 *   drop "NATIVE" (defensive guard).
 * - [HereticalPosture.PenitentDenied] / [HereticalPosture.Reconnecting] → PENITENT · DENIED.
 * - [HereticalPosture.Selecting] / [HereticalPosture.Closed] → retain-prior; falls back
 *   to the Resigned arm using the same isNativeDsd / isDsdSource discrimination.
 *
 * Parameter note: this function uses [routeLabel]; the sibling in NowPlayingScreen.kt uses
 * [routeSuffix] — the names differ for historical reasons but the logic and output strings are
 * byte-identical across both surfaces (must stay in sync).
 *
 * Must stay in sync with [hereticalBadgeText] in NowPlayingScreen.kt.
 */
private fun hereticalBadgeText(
    posture: HereticalPosture,
    isDsdSource: Boolean,
    routeLabel: String,
    isNativeDsd: Boolean = false,
): String = when (posture) {
    is HereticalPosture.Resigned -> {
        // HERETICAL policy only — PENITENT sessions never reach Resigned.
        when {
            // "NATIVE DSD" terse register — ASSERTED-WITH-AUTHORITATIVE-BASIS tier.
            // Not "BIT-PERFECT" (reserved for USB-iso). Not a claim past the HAL/DAC pin.
            isNativeDsd  -> "HERETICAL · NATIVE DSD · $routeLabel"
            isDsdSource  -> "HERETICAL · DECIMATED · $routeLabel"
            else         -> "HERETICAL · $routeLabel"
        }
    }
    is HereticalPosture.PenitentGranted -> {
        val modifier = when (posture.transformation) {
            is Transformation.DspProcessing          -> "DSP"
            is Transformation.Resample               -> "RESAMPLE"
            is Transformation.Repack.WidenAtDecode   -> "REPACK"
            is Transformation.Repack.NarrowAtSink    -> "REPACK"
            is Transformation.ResampleAndRepack      -> "RESAMPLE" // RESAMPLE > REPACK by precedence
            is Transformation.DsdDecimateAndResample -> "RESAMPLE" // DSD→PCM decimation is rate-change axis
            // (A float passthrough is untouched → null.)
            null                                     -> null        // 2-word badge — passthrough (integer or float)
        }
        if (modifier != null) "PENITENT · GRANTED · $modifier" else "PENITENT · GRANTED"
    }
    is HereticalPosture.PenitentNative -> {
        // SHARED-native tier. NATIVE (not GRANTED — no exclusive binding was
        // witnessed) with the same transformation-modifier precedence (the Engine's own work).
        //
        // Defensive guard: "NATIVE" is emitted ONLY for rate-native transformations.
        // Resample/Narrow/ResampleAndRepack/DsdDecimateAndResample on a native posture are
        // structurally unreachable, but if the invariant ever breaks the badge must
        // NOT claim "NATIVE" (the rate was not honored).
        when (posture.transformation) {
            is Transformation.DspProcessing          -> "PENITENT · NATIVE · DSP"
            is Transformation.Repack.WidenAtDecode   -> "PENITENT · NATIVE · REPACK"
            // Defensive: rate-changing transforms cannot claim NATIVE. Drop NATIVE word.
            is Transformation.Resample               -> "PENITENT · RESAMPLE"
            is Transformation.Repack.NarrowAtSink    -> "PENITENT · REPACK"
            is Transformation.ResampleAndRepack      -> "PENITENT · RESAMPLE"
            is Transformation.DsdDecimateAndResample -> "PENITENT · RESAMPLE"
            null                                     -> "PENITENT · NATIVE"
        }
    }
    is HereticalPosture.PenitentDenied -> "PENITENT · DENIED"
    is HereticalPosture.Reconnecting   -> "PENITENT · DENIED" // sub-line "reconnecting…" in POSTURE row
    is HereticalPosture.Selecting,
    is HereticalPosture.Closed         -> {
        // Retain-prior: these transient states should not overwrite the badge.
        // The caller feeds us the live posture from the snapshot; if Selecting/Closed arrives,
        // fall back to the HERETICAL label as a safe default.
        when {
            isNativeDsd -> "HERETICAL · NATIVE DSD · $routeLabel"
            isDsdSource -> "HERETICAL · DECIMATED · $routeLabel"
            else        -> "HERETICAL · $routeLabel"
        }
    }
}

/**
 * Format the RESAMPLE stage filter row from a [ResamplerConfiguration]: the running mode's cascade with its
 * figures (sharp-stage taps, polyphase taps per phase, passband edge, block latency), all read from the
 * configuration ([filterRowText]). Used by both the standard float-pipeline RESAMPLE branch and the Sovereign
 * Reach DSD dual-stage RESAMPLE branch.
 *
 * Falls back to "Cascade" when no config is available; it names no figure it has not been given.
 */
private fun formatResamplerFilter(resamplerConfig: ResamplerConfiguration?): String =
    resamplerConfig?.filterRowText() ?: "Cascade"

/**
 * The normalization stage title, selected by the active
 * [com.voxmachinaaudio.player.engine.gain.NormalizationSource]. Single derivation
 * point shared by BOTH the DIGITAL/sacred normalization stage and the heretical-route
 * sibling stage — one function, two call sites, no drift between
 * them.
 *
  * - [NormalizationSource.REPLAYGAIN] → **"REPLAY GAIN"** — the hardcoded title
  *   (INV-NG-1: no regression on the RG display).
 * - [NormalizationSource.LOUDNESS] → **"LOUDNESS NORM"** — names the normalization
 *   FEATURE (matching REPLAY GAIN's feature-naming), not the measured quantity.
 *   ("LOUDNESS" alone would read as the track's loudness value, not the applied
 *   normalization.)
 * - [NormalizationSource.NONE] → `null` — no stage is shown (INV-NG-5 DIGITAL-only
 *   gating happens at the call site; this function only answers the label question).
 */
internal fun normalizationStageTitle(
    source: com.voxmachinaaudio.player.engine.gain.NormalizationSource,
): String? = when (source) {
    com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN -> "REPLAY GAIN"
    com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS -> "LOUDNESS NORM"
    com.voxmachinaaudio.player.engine.gain.NormalizationSource.NONE -> null
}

// ---- Sealed Witness: randomized judgment text ----
// Pool per status, picked once per dialog open via remember {}.
// Small enough for repeat familiarity, large enough to surprise.

private val witnessVerifiedPool = listOf(
    "Source and Transport CRCs match with undeniable exactitude. The Engine sings true.",
    "Byte for byte, the Engine\u2019s output is the USB handoff. The Sealed Witness finds no corruption.",
    "The chain is unbroken. What was formatted is what was handed to USB.",
    "From Source CRC to Transport CRC \u2014 the signal was not altered. The Witness is satisfied.",
    "The sacred chain holds. Not one byte was changed.",
    "Engine to USB \u2014 an unbroken thread of truth. The Witness rests.",
    "The pipeline was audited. The verdict is absolute: purity maintained.",
    "What the Engine formatted is what it handed to USB. Not one bit out of place.",
    "The Witness weighed the chain byte by byte. None were found wanting.",
    "Bit-perfect verified. The signal crossed the Engine untouched \u2014 as intended.",
    "The CRC seals hold. No force \u2014 digital or otherwise \u2014 disturbed the signal.",
    "Integrity confirmed across the witnessed chain. The Engine is above reproach.",
    "The Engine carried the signal as a relic. The relic reached the USB handoff intact.",
    "The Witness sought corruption and found none.",
    "Iron held. Silicon held. The chain held.",
    "By cyclic redundancy, the seal is upheld; by the seal, the signal is upheld.",
    "Source and Transport are twins, born of the same bit pattern.",
    "The Engine swears it changed nothing. The Witness countersigns.",
    "What was, is. What is, was. The chain reports no transformation.",
    "From the formatted payload to the USB handoff, the Engine touched nothing.",
    "The Engine carried, did not author. The Witness records authorship as the artist alone.",
    "Faithful in transit. Faithful at the handoff. The Witness has no quarrel.",
    "Pure to the byte. The Engine asks no credit; it took none.",
    "The Engine has nothing to confess. The signal passed without ceremony.",
    "The pipeline did not breathe on the signal. It is handed to USB as drawn.",
)

// Fires whenever the source layout differs from the transport layout \u2014 DSF bit
// reversal, or wider-subslot channel transpose at higher DSD rates regardless of
// container (DSF/DFF/DFF-DST/WavPack-DSD). Text stays container-agnostic.
private val witnessVerifiedReconciledPool = listOf(
    "The transport layout demanded a transform of the source bits. What was written is what was handed to USB, bit for bit.",
    "The container's encoding diverged from the transport's. The Reconciled CRC confirms the reshaped bytes reached the USB handoff unchanged.",
    "Transform applied, CRC reconciled. The reshaped signal reached the transport intact.",
    "The encoding demanded reordering before transmission. The Reconciled CRC confirms: the reordered bytes reached the USB handoff unchanged.",
    "The Witness verified past the transform. The reshaped bytes and the bytes handed to USB are proven equivalent.",
    "DSD bits reshaped for transport \u2014 a necessary ritual. The Reconciled CRC proves the reshaped bits crossed to the USB handoff without error.",
    "The container\u2019s layout required mirroring against the transport\u2019s. The Reconciled CRC confirms the mirrored bytes reached the transport faithfully.",
    "Transformation was required. Handoff was verified. The Reconciled CRC is the proof.",
    "What was encoded in one orientation was handed to USB in another. The Witness confirms: not one bit was altered between the reshaping and the handoff.",
    "The handoff was exact. The reconciliation was absolute. DSD integrity confirmed.",
    "The reshaped bytes were carried to the transport unaltered. The Reconciled CRC\u2019s reflection was true.",
    "The container changed shape. The contents did not. The Witness affirms.",
    "Two layouts, one truth. The Reconciled CRC is the bridge.",
    "The Engine performed the rite; the Witness verified the rite. The stream passes through unwounded.",
)

private val witnessMismatchPool = listOf(
    "A bit was flipped beyond the Engine\u2019s reach. Cosmic ray, failing silicon, or forces unseen \u2014 the corruption is physical, not ours.",
    "The Engine delivered true. Something in the phone\u2019s own silicon betrayed the signal before the handoff.",
    "CRCs diverged. The software chain is sound \u2014 the fault lies in the physical domain.",
    "The Witness detected a discrepancy it cannot explain through software. The laws of physics are the only remaining suspect.",
    "A disturbance in the chain \u2014 but not of our making. The Engine\u2019s hands are clean. Look to the silicon.",
    "Something between RAM and the USB handoff flipped what should not have been flipped. The Engine is exonerated.",
    "The Sealed Witness has found corruption outside its jurisdiction. Gamma rays, thermal noise, dying hardware \u2014 the Witness cannot determine which. But the Engine is absolved.",
    "Every software gate verified clean. The corruption entered the chain through the physical substrate.",
    "The Engine moves to dismiss for lack of jurisdiction. The corruption is physical.",
    "The Sealed Witness has triangulated: software is innocent. Examine the silicon.",
    "Look to the phone\u2019s memory. Look to its silicon. Look anywhere but the Engine.",
    "Heat, radiation, electrical noise \u2014 one of these claimed a bit. The Engine did not.",
    "Something passed through the chain that the Engine cannot name.",
    "A bit flipped where the laws of physics permit but software cannot enter.",
)

private val witnessAlteredPool = listOf(
    "The signal was shaped as you commanded. Fidelity yielded to intent \u2014 the exchange you ordained.",
    "Volume over purity \u2014 the Witness acknowledges your choice. This is not corruption; it is will.",
    "The Sealed Witness steps aside. The Regent chose volume \u2014 the signal was altered by decree.",
    "Digital volume applied. The bits were changed \u2014 deliberately, precisely, at your command.",
    "The signal is no longer bit-perfect \u2014 reshaped at your discretion. The Witness takes no issue.",
    "Attenuation applied by sovereign decree. The Witness does not contest the Regent\u2019s will.",
    "You traded purity for control. The Witness records this \u2014 not as corruption, but as intention.",
    "The chain was broken by design. Volume was chosen over fidelity \u2014 a lawful exchange.",
    "Loudness gained, exactness yielded. The Witness records the trade.",
    "This is alteration, not corruption. The distinction is everything.",
    "The Digital Volume Control pulled the signal closer. The Witness saw the hand on the dial.",
    "The Regent ordained a change. The Engine is bound to obey.",
    "The Compact permits this. You declared the variance; the Engine complied.",
    "Recorded in the ledger as an authorized variance. No fault is assigned.",
    "You wrote on the signal in your own ink. The ink is recorded as yours.",
    "The signal is now your signal. The Engine surrendered authorship to you.",
    "Modification under license. The signal bears the Regent\u2019s seal of intent.",
    "Authorized alteration. The Witness watched the hand sign the order.",
    "An act, not an accident. The Witness draws the distinction in red ink.",
    "The Engine did as it was told. The Witness records: directive followed.",
    "The signal was shaped \u2014 not by chance, not by fault, but by command.",
    "The chain bent where the Regent\u2019s hand pressed. No further commentary.",
    "Bit-imperfect by your design. The Engine performed the work you specified.",
)

// Defensive only \u2014 no currently-ingested format triggers UNVERIFIABLE (every DSD
// envelope's transform is reconcilable). Kept as a forward guard; text neutral.
private val witnessUnverifiablePool = listOf(
    "This container's source layout cannot be reconciled with the transport layout. The Sealed Witness abstains from judgement.",
    "The source and transport layouts resist reconciliation. The Witness withholds judgment.",
    "The de-interleaved layout cannot be cleanly compared with the transport layout. Verdict: abstention.",
    "This particular envelope strains the Witness's reach. No verdict is offered, none should be inferred.",
    "The container's encoding makes byte-by-byte comparison impossible. The Witness folds its hands.",
)

// BP mono-dupe VERIFIED pool \u2014 10 entries.
// Fires when channelDupeMatch == true (INTEGER_PASSTHROUGH + MonoToStereoByteSource, healthy session).
private val witnessVerifiedChannelDupePool = listOf(
    "Source was mono. Transport was stereo. Every left byte equals its right twin \u2014 the mirror is true.",
    "The single channel was reflected, not transformed. Left and right are byte-identical at the USB handoff.",
    "The Witness measured both channels. They are the same channel, faithfully twinned.",
    "Mono fan-out by duplication, not by reconstruction. The mirror holds bit for bit.",
    "Left and right report the same truth \u2014 because they were the same truth at the source.",
    "The source spoke once; the transport spoke twice; both spoke identically. The Witness affirms.",
    "Stereo by replication, never by invention. The Engine did not author a second channel \u2014 it copied the first.",
    "The mirror is sealed. The bytes that reach left also reach right, in lockstep.",
    "Two channels, one signal, zero divergence. The duplication was performed without breath.",
    "The Witness verified the duplication frame by frame. The two channels are reflections, not estimates.",
)

// There is no VERIFIED + channelDupeMatch==false pool: under the flat tri-state (PacedStreamingSession
// buildIntegrity), `channelDupeMatch==false` can never coexist with VERIFIED \u2014 it routes to
// MISMATCH (no DVC) or ALTERED (DVC) by construction, bug or no bug.

/** [internal] for testing via [TrueMirrorGate2Test.g2t6]. */
internal fun sealedWitnessJudgment(
    status: IntegrityStatus,
    hasReconciled: Boolean,
    channelDupeMatch: Boolean? = null,
): String = when (status) {
    IntegrityStatus.VERIFIED -> when {
        // channelDupeMatch takes precedence over hasReconciled (mutually exclusive pipeline
        // domains). Only `true` is reachable here \u2014 `false` never coexists with VERIFIED under
        // the flat tri-state, so no `false` arm exists.
        channelDupeMatch == true -> witnessVerifiedChannelDupePool.random()
        hasReconciled -> witnessVerifiedReconciledPool.random()
        else -> witnessVerifiedPool.random()
    }
    IntegrityStatus.MISMATCH -> witnessMismatchPool.random()
    IntegrityStatus.ALTERED -> witnessAlteredPool.random()
    IntegrityStatus.UNVERIFIABLE -> witnessUnverifiablePool.random()
}

/**
 * The CONVOLUTION card's "Peak gain" value, or null when the row is omitted: the peak is null, not finite (the all-zero IR's
 * negative infinity) or no more than +0.05 dB. Otherwise "+X.X dB @ N Hz", or "+X.X dB" where the peak has no frequency.
 * The figure is formatted through [formatSignedDb] (root locale, true minus); the frequency is a whole number of hertz.
 */
internal fun convolverPeakRowValue(peakDb: Float?, peakHz: Float?): String? {
    if (peakDb == null || !peakDb.isFinite() || peakDb <= 0.05f) return null
    return "${formatSignedDb(peakDb)} dB${peakHz?.let { " @ ${"%.0f".format(it)} Hz" }.orEmpty()}"
}
