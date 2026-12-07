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

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.IdentityKey
import com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.common.refusesSoftwareVolume
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.ui.components.BpPlaylistBullet
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.rememberWitnessBreath
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.screens.CollapsibleSection
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/**
 * OUTPUT section body: Output-device witness row, auto-play toggle, [HvcSection], [DvcSection].
 * Fidelity-adjacent (HVC/DVC/balance/RG/LN): every flag/callback is passed through from the
 * [SettingsScreen] call site, with no logic here.
 *
 * The Advanced Diagnostics + Artificer's Annex rows live in [SettingsAdvancedToolsSection]
 * (RIGHT pane).
 *
 * [HvcSection], [DvcSection], [ChannelBalanceSlidersBody],
 * [ReplayGainSection], [LoudnessNormalizationSection], [WitnessGlyph],
 * [WitnessFlourish], and [FlourishEvent] all live in this file — OUTPUT-only
 * except [ReplayGainSection]/[LoudnessNormalizationSection], which are also
 * called from the FIDELITY PATHS section's Heretical block
 * (`SettingsPlaybackSection.kt`, same package, no import needed).
 */
@Composable
internal fun SettingsOutputSection(
    currentPolicy: FidelityPolicy,
    device: DeviceDiagnostics?,
    witnessedModels: Set<String>?,
    onWitnessTap: (DeviceDiagnostics) -> Unit,
    flourishTrigger: Int,
    /** The one lock base ([SettingsScreen]'s `lockSessionPolicy`): the policy the playing session was built under (the witness) on a USB pipeline, else `null`. */
    sessionPolicy: FidelityPolicy?,
    autoPlayOnConnect: Boolean,
    onAutoPlayChanged: ((Boolean) -> Unit)?,
    hvcPresent: Boolean,
    hvcVolumeRange: HvcVolumeRange?,
    hvcVolumeDb: Float,
    onHvcVolumeDbChanged: ((Float) -> Unit)?,
    hvcStepN: Int,
    onHvcStepNChanged: ((Int) -> Unit)?,
    rgSink: RgSink,
    onRgSinkChanged: ((RgSink) -> Unit)?,
    replayGainMode: ReplayGainMode,
    onReplayGainModeChanged: ((ReplayGainMode) -> Unit)?,
    hvcBalanceLeftDb: Float,
    hvcBalanceRightDb: Float,
    onHvcBalanceChanged: ((leftDb: Float, rightDb: Float) -> Unit)?,
    hvcCapabilitySupportsHardwareBalance: Boolean,
    normalizationSource: NormalizationSource,
    onLoudnessNormalizationToggle: ((RgSink) -> Unit)?,
    lnConsentAcknowledged: Boolean,
    onLnConsentAccept: (() -> Unit)?,
    lnAcquisitionEnabled: Boolean,
    lnMeasuredCoveragePercent: Int?,
    onLnInviteFullSpeedScan: (() -> Unit)?,
    digitalVolumeEnabled: Boolean,
    onDigitalVolumeEnabledChanged: ((Boolean) -> Unit)?,
    positionMs: StateFlow<Long>,
    durationMs: StateFlow<Long>,
    isSessionActive: StateFlow<Boolean>,
    digitalVolumeLevel: Int,
    onDigitalVolumeLevelChanged: ((Int) -> Unit)?,
    channelBalanceLeftDb: Float,
    channelBalanceRightDb: Float,
    onChannelBalanceChanged: ((leftDb: Float, rightDb: Float) -> Unit)?,
    replayGainEnabled: Boolean,
    onReplayGainEnabledChanged: ((Boolean) -> Unit)?,
) {
    val voxDims = LocalVoxDimensions.current

    SectionHeader("OUTPUT AND VOLUME")

    // The Row lets the pulsing ◈ glyph occupy the trailing edge without disturbing the Column's layout.
    // USB-witness row is USB-only — hidden under HERETICAL
    // (no DAC connection in the heretical path; witnessing is a USB-descriptor rite).
    if (!currentPolicy.isHeretical()) run {
        // Glyph visibility predicate:
        // - loading sentinel cleared (witnessedModels != null)
        // - device present AND name non-blank
        // - this device not already witnessed
        val showWitnessGlyph = device != null &&
            witnessedModels != null &&
            device.deviceName.isNotBlank() &&
            IdentityKey.of(device) !in witnessedModels

        // Dialog visibility — local state, pure-presentation (not lifted to VM).
        var showWitnessDialog by remember { mutableStateOf(false) }

        // Flourish state — null until the ViewModel's flourishTrigger fires.
        var flourishEvent by remember { mutableStateOf<FlourishEvent?>(null) }
        // Glyph center in the parent Box/Row local coordinate space — captured via
        // onGloballyPositioned (positionInParent + half measured size) so the bloom
        // is anchored precisely even after the glyph leaves the tree.
        var glyphCenterInParent by remember { mutableStateOf(Offset.Zero) }

        // Production flourish path.
        // Fires when WitnessViewModel.flourishEvents emits (post-enqueue, not
        // post-tap), satisfying the process-death durability contract.
        // The trigger counter starts at 0; each ViewModel emission increments it
        // by 1 in SettingsRoute, and this LaunchedEffect fires once per change.
        LaunchedEffect(flourishTrigger) {
            if (flourishTrigger > 0) {
                flourishEvent = FlourishEvent(centerInParent = glyphCenterInParent)
            }
        }

        Box(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text(
                        "Output device",
                        style = MaterialTheme.typography.bodyLarge,
                        color = SoftWhite,
                    )
                    Text(
                        text = device?.deviceName ?: "No conduit detected.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (device != null) WarmWhiteAccent else DimWhite,
                    )
                }
                if (showWitnessGlyph) {
                    device?.let { nonNullDevice ->
                        WitnessGlyph(
                            modifier = Modifier.onGloballyPositioned { coords ->
                                val topLeft = coords.positionInParent()
                                glyphCenterInParent = topLeft + Offset(
                                    coords.size.width / 2f,
                                    coords.size.height / 2f,
                                )
                            },
                            onClick = { showWitnessDialog = true },
                        )
                    }
                }
            }

            // Consummation flourish overlay — ~800ms WarmWhiteAccent radial bloom.
            // Rendered as a sibling Box inside the row's local coordinate space.
            flourishEvent?.let { event ->
                WitnessFlourish(
                    event = event,
                    onFinished = { flourishEvent = null },
                    modifier = Modifier.matchParentSize(),
                )
            }
        }

        // Witness dialog — canonical AlertDialog form per registry.D1.
        if (showWitnessDialog) {
            device?.let { nonNullDevice ->
                AlertDialog(
                    onDismissRequest = { showWitnessDialog = false },
                    containerColor = MatteBlack,
                    modifier = Modifier.auramiteBorder(),
                    title = { VoxDialogTitle("The Rite of the Witnessing") },
                    text = {
                        Column {
                            // Prose body — locked copy.
                            Text(
                                text = "Your DAC has communed with the Engine. This rite transmits its silicon identity to the Forge's record: the device name as the Engine names it, its USB vendor and product identifiers, and the full descriptor the Engine has scanned — interfaces, sample rates, bit depths, sync types. A single-use nonce travels with each delivery; it carries no identifying value and expires within seven days. No listener data crosses the wire. Nothing about the phone the DAC is connected to crosses either — no host model, no Android version, no fingerprint. The descriptor concerns only the silicon at the other end of the cable, identical for every unit of this DAC model.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = DimWhite,
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            // URL block — separate monospace Text per spec.
                            Text(
                                text = "https://voxmachina.audio/dossiers/",
                                fontFamily = FontFamily.Monospace,
                                fontSize = MaterialTheme.typography.bodySmall.fontSize,
                                color = WarmWhiteAccent.copy(alpha = 0.7f),
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { showWitnessDialog = false },
                            colors = ButtonDefaults.textButtonColors(contentColor = WarmWhiteAccent),
                        ) {
                            Text("Not yet")
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                showWitnessDialog = false
                                // Production path: onWitnessTap → WitnessViewModel.commitWitness
                                // → DataStore write → WorkManager enqueue → flourishTrigger++
                                // → LaunchedEffect(flourishTrigger) fires the bloom.
                                // Flourish is NOT fired here on tap; it is fired by the
                                // LaunchedEffect above when the ViewModel confirms durability.
                                // Process-death durability contract: gated on enqueue.
                                onWitnessTap(nonNullDevice)
                            },
                            colors = ButtonDefaults.textButtonColors(contentColor = WarmWhiteAccent),
                        ) {
                            Text("Attest")
                        }
                    },
                )
            }
        }
    }

    // USB-only controls hidden under HERETICAL / PENITENT (no DAC connection).
    if (!currentPolicy.isHeretical()) {
        ToggleSetting(
            title = "Auto-play when DAC connects",
            checked = autoPlayOnConnect,
            onCheckedChange = onAutoPlayChanged ?: {},
            enabled = onAutoPlayChanged != null,
        )
    }

    // ---- Hardware Volume Control ----
    //
    // I-SINK-PRIORITY-REFLECTS-PRIMACY:
    // HVC sits above DVC when present — the same primacy the Rocker Priority Rule
    // encodes in the audio domain ("rocker actuates HVC first when it can").
    // When HVC absent (no usable Feature Unit), the section is not rendered at all
    // (no header, no collapsed shell — I-HVC-SECTION-CONDITIONAL). When present,
    // renders collapsed by default (mirrors DVC posture).
    // HVC is USB-only — hidden under HERETICAL / PENITENT.
    if (hvcPresent && !currentPolicy.isHeretical()) {
        HvcSection(
            hvcVolumeDb = hvcVolumeDb,
            hvcVolumeRange = hvcVolumeRange,
            onHvcVolumeDbChanged = onHvcVolumeDbChanged,
            hvcStepN = hvcStepN,
            onHvcStepNChanged = onHvcStepNChanged,
            rgSink = rgSink,
            onRgSinkChanged = onRgSinkChanged,
            replayGainMode = replayGainMode,
            onReplayGainModeChanged = onReplayGainModeChanged,
            hvcBalanceLeftDb = hvcBalanceLeftDb,
            hvcBalanceRightDb = hvcBalanceRightDb,
            onHvcBalanceChanged = onHvcBalanceChanged,
            supportsHardwareBalance = hvcCapabilitySupportsHardwareBalance,
            normalizationSource = normalizationSource,
            onLoudnessNormalizationToggle = onLoudnessNormalizationToggle,
            lnConsentAcknowledged = lnConsentAcknowledged,
            onLnConsentAccept = onLnConsentAccept,
            lnAcquisitionEnabled = lnAcquisitionEnabled,
            lnMeasuredCoveragePercent = lnMeasuredCoveragePercent,
            onLnInviteFullSpeedScan = onLnInviteFullSpeedScan,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
    }

    // ---- Digital Volume Control ----
    //
    // [DvcSection] collects the session flows (positionMs / durationMs / isSessionActive)
    // inside itself, confining per-tick and mini-flip recomposition to the DVC
    // subtree only. It is a bare child of this Column — no wrapper, no
    // additional padding modifier — mirroring the [HvcSection] call-site pattern above.
    // It calls LocalVoxDimensions.current itself; closuring over the parent's voxDims
    // would bypass the child's own resolution and is forbidden.
    DvcSection(
        currentPolicy = currentPolicy,
        sessionPolicy = sessionPolicy,
        digitalVolumeEnabled = digitalVolumeEnabled,
        onDigitalVolumeEnabledChanged = onDigitalVolumeEnabledChanged,
        positionMs = positionMs,
        durationMs = durationMs,
        isSessionActive = isSessionActive,
        digitalVolumeLevel = digitalVolumeLevel,
        onDigitalVolumeLevelChanged = onDigitalVolumeLevelChanged,
        channelBalanceLeftDb = channelBalanceLeftDb,
        channelBalanceRightDb = channelBalanceRightDb,
        onChannelBalanceChanged = onChannelBalanceChanged,
        replayGainEnabled = replayGainEnabled,
        onReplayGainEnabledChanged = onReplayGainEnabledChanged,
        replayGainMode = replayGainMode,
        onReplayGainModeChanged = onReplayGainModeChanged,
        rgSink = rgSink,
        onRgSinkChanged = onRgSinkChanged,
        normalizationSource = normalizationSource,
        onLoudnessNormalizationToggle = onLoudnessNormalizationToggle,
        lnConsentAcknowledged = lnConsentAcknowledged,
        onLnConsentAccept = onLnConsentAccept,
        lnAcquisitionEnabled = lnAcquisitionEnabled,
        lnMeasuredCoveragePercent = lnMeasuredCoveragePercent,
        onLnInviteFullSpeedScan = onLnInviteFullSpeedScan,
    )

    // DSD transport is chosen per DAC by `DsdTransportOverride` in
    // Advanced Diagnostics → Rites of the Forge → DSD TRANSPORT; there is no DoP/Native toggle here.

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
}

/**
 * Channel Balance: two sliders for per-channel attenuation.
 *
 * Both sliders are bounded [-24.0, 0.0] dB. 0.0 is centered (no attenuation);
 * the slider value displays as "0.0 dB" or e.g. "-3.5 dB". Filed as a
 * sub-feature INSIDE the DVC contained heresy: the sliders are greyed out
 * when DVC is off, because the engine gates the audible effect on
 * `structuralDvcEnabled` to keep the badge honest in real-time. When
 * DVC is on, balance shifts the per-channel weighting WITHIN the existing
 * heresy — no extra badge consequence beyond what DVC already declared.
 */

@Composable
internal fun ChannelBalanceSlidersBody(
    leftDb: Float,
    rightDb: Float,
    onChanged: (leftDb: Float, rightDb: Float) -> Unit,
    enabled: Boolean,
) {
    // Body-only: emits the description + two sliders (L/R) as a vertical column.
    // This body is inlined directly into the DVC CollapsibleSection
    // body (no peer "Channel Balance" header), mirroring HVC's inline balance pattern.
    Text(
        text = "Per-channel attenuation, \u221224 to 0 dB. Requires Digital Volume Control to be enabled.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite.copy(alpha = if (enabled) 0.7f else 0.35f),
        modifier = Modifier.padding(bottom = 8.dp),
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "L",
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) SoftWhite else DimWhite.copy(alpha = 0.4f),
            modifier = Modifier.width(24.dp),
        )
        Slider(
            value = leftDb,
            onValueChange = { onChanged(it, rightDb) },
            valueRange = -24f..0f,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = WarmWhiteAccent,
                activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
            ),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "%+.1f dB".format(leftDb),
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            modifier = Modifier.width(56.dp).padding(start = 8.dp),
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "R",
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) SoftWhite else DimWhite.copy(alpha = 0.4f),
            modifier = Modifier.width(24.dp),
        )
        Slider(
            value = rightDb,
            onValueChange = { onChanged(leftDb, it) },
            valueRange = -24f..0f,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = WarmWhiteAccent,
                activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
            ),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "%+.1f dB".format(rightDb),
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            modifier = Modifier.width(56.dp).padding(start = 8.dp),
        )
    }
}


/**
 * Event emitted when the Witness rite is consummated (Attest tapped + commit
 * sequence succeeds). Carries the root-space anchor position of the ◈ glyph
 * at the moment of confirmation — used to anchor the radial bloom.
 *
 * Created from WitnessViewModel.flourishEvents.
 */
internal data class FlourishEvent(
    /**
     * Center of the ◈ glyph in the parent Row/Box local coordinate space,
     * captured via [LayoutCoordinates.positionInParent] + half the glyph's measured size.
     * Held independently of the glyph composable so the bloom survives glyph removal.
     */
    val centerInParent: Offset,
)

/**
 * Warm-white pulsing ◈ glyph with 48dp touch target.
 *
 * Pulse: `EaseInOutSine` breath animation — sinusoidal invitation-register
 * (intentional divergence from BP-Playlist `LinearEasing` active-state register).
 *
 * Period: 900ms × Reverse = 1.8s.
 * Alpha range: 0.55–1.0 (0.55 floor — contrast on MatteBlack).
 * Scale range: 1.0–1.25, co-phased with alpha on the same transition. The
 * subtle lift converts the resting state from a passive fade (reads as
 * ornament) into an interactive "tap me" breath (reads as a live affordance)
 * without altering the invitation register. `.scale()` is a draw-layer
 * transform — it does NOT re-measure, so the 48dp touch target and the
 * Output-row layout are unaffected.
 */
@Composable
internal fun WitnessGlyph(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The breath (EaseInOutSine, 900 ms reversed, alpha 0.55-1.0, scale 1.0-1.25, co-phased) is the shared spec in
    // ui/components/WitnessBreath.kt, hoisted so the Luminous Immersion chevron uses the same one.
    val breath = rememberWitnessBreath(label = "witnessGlyph")
    val alpha by breath.alpha
    val scale by breath.scale

    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BpPlaylistBullet(
            color = WarmWhiteAccent.copy(alpha = alpha),
            // Base glyph at +40% over bodyMedium so the ◈ reads at a glance.
            // Comfortably inside the 48dp touch box; the scale-breath rides on top.
            fontSize = MaterialTheme.typography.bodyMedium.fontSize * 1.4f,
            modifier = Modifier.scale(scale),
        )
    }
}

/**
 * ~800ms radial bloom anchored on [event]'s position. Rendered as a sibling
 * `Box` overlay in the Output device row's local coordinate space.
 *
 * Color: [WarmWhiteAccent] (glyph-self bloom — reads as the glyph illuminating, not an achievement tint). Expands from
 * a point to a radius of ~64dp. Alpha fades from 0.8 to 0 over the duration.
 *
 * On completion [onFinished] is invoked so the caller clears [FlourishEvent]
 * state, allowing the overlay Box to leave the composition.
 */
@Composable
internal fun WitnessFlourish(
    event: FlourishEvent,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Drive the bloom via a single one-shot 800ms animated float (0→1).
    // LaunchedEffect + Animatable gives a non-repeating animation; onFinished fires at completion.
    val progress = remember { Animatable(0f) }
    LaunchedEffect(event) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 800, easing = EaseInOutCubic),
        )
        onFinished()
    }

    val p = progress.value
    // Bloom radius: 0dp → 64dp
    val bloomRadiusDp = 64.dp * p
    // Alpha: 0.8 → 0
    val bloomAlpha = 0.8f * (1f - p)

    Box(
        modifier = modifier
            // Pointer-pass-through — the bloom is purely visual.
            // No clickable modifier; it floats over sibling content.
            .alpha(bloomAlpha),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                color = WarmWhiteAccent,
                radius = bloomRadiusDp.toPx(),
                // centerInParent is captured in the same Box-local coordinate space
                // that this Canvas draws in — no coordinate conversion required.
                center = event.centerInParent,
                alpha = 1f,
            )
        }
    }
}


/** Mock [DeviceDiagnostics] for Topping E50 (VID=0x2972, PID=0x0047). */
private fun mockToppingE50(): DeviceDiagnostics = DeviceDiagnostics(
    vendorId = 0x2972,
    productId = 0x0047,
    deviceName = "Topping E50",
    audioSpecVersion = 0x0200,
    altSettingCount = 4,
    chosenAltSetting = 1,
    endpointAddress = 0x01,
    feedbackEndpointAddress = 0x81,
    syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
    clockRangeQuerySucceeded = true,
    setCurSucceeded = true,
    discoveredSampleRates = setOf(44100, 96000, 192000, 384000),
    scanLog = emptyList(),
    quirkProfile = com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
    dacCapabilities = null,
)

/** Identity key for the mock Topping E50: `"vid:2972|pid:0047"`. */
private val mockToppingE50Key: String get() = IdentityKey.of(mockToppingE50())

/**
 * WitnessGlyph in isolation — pulsing warm-white ◈.
 *
 * Preview: observe sinusoidal breath animation (EaseInOutSine, 1.8s period).
 */
@Preview(name = "WitnessGlyph_Preview", showBackground = true, backgroundColor = 0xFF1A1A1A)
@Composable
private fun WitnessGlyph_Preview() {
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier.size(64.dp),
            contentAlignment = Alignment.Center,
        ) {
            WitnessGlyph(onClick = {})
        }
    }
}

/**
 * OUTPUT device row with glyph PRESENT — device not yet in witnessed set.
 * Preview: glyph visible at trailing edge; inner Column padding preserved.
 */
@Preview(name = "OutputDeviceRow_Witnessed_Preview", showBackground = true, backgroundColor = 0xFF1A1A1A, widthDp = 360)
@Composable
private fun OutputDeviceRow_Witnessed_Preview() {
    val mock = mockToppingE50()
    VoxMachinaSecundusTheme {
        // Render just the OUTPUT section row in isolation for focused visual review.
        // showWitnessGlyph = true: device present, not yet witnessed — glyph unconditional here.
        var showDialog by remember { mutableStateOf(false) }
        var flourish by remember { mutableStateOf<FlourishEvent?>(null) }
        var glyphCenterInParent by remember { mutableStateOf(Offset.Zero) }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MatteBlack)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text("Output device", style = MaterialTheme.typography.bodyLarge, color = SoftWhite)
                    Text(
                        text = mock.deviceName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = WarmWhiteAccent,
                    )
                }
                WitnessGlyph(
                    modifier = Modifier.onGloballyPositioned { coords ->
                        val topLeft = coords.positionInParent()
                        glyphCenterInParent = topLeft + Offset(
                            coords.size.width / 2f,
                            coords.size.height / 2f,
                        )
                    },
                    onClick = { showDialog = true },
                )
            }
            flourish?.let {
                WitnessFlourish(event = it, onFinished = { flourish = null }, modifier = Modifier.matchParentSize())
            }
        }

        if (showDialog) {
            AlertDialog(
                onDismissRequest = { showDialog = false },
                containerColor = MatteBlack,
                modifier = Modifier.auramiteBorder(),
                title = { VoxDialogTitle("The Rite of the Witnessing") },
                text = {
                    Column {
                        Text(
                            text = "Your DAC has communed with the Engine. This rite transmits its silicon identity to the Forge's record: the device name as the Engine names it, its USB vendor and product identifiers, and the full descriptor the Engine has scanned — interfaces, sample rates, bit depths, sync types. A single-use nonce travels with each delivery; it carries no identifying value and expires within seven days. No listener data crosses the wire. Nothing about the phone the DAC is connected to crosses either — no host model, no Android version, no fingerprint. The descriptor concerns only the silicon at the other end of the cable, identical for every unit of this DAC model.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = DimWhite,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "https://voxmachina.audio/dossiers/",
                            fontFamily = FontFamily.Monospace,
                            fontSize = MaterialTheme.typography.bodySmall.fontSize,
                            color = WarmWhiteAccent.copy(alpha = 0.7f),
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showDialog = false },
                        colors = ButtonDefaults.textButtonColors(contentColor = WarmWhiteAccent),
                    ) { Text("Not yet") }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showDialog = false
                            flourish = FlourishEvent(centerInParent = glyphCenterInParent)
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = WarmWhiteAccent),
                    ) { Text("Attest") }
                },
            )
        }
    }
}

/**
 * OUTPUT device row with glyph ABSENT — device IS in witnessed set.
 * Preview: glyph not rendered; name shown in WarmWhiteAccent; no trailing element.
 */
@Preview(name = "OutputDeviceRow_AlreadyWitnessed_Preview", showBackground = true, backgroundColor = 0xFF1A1A1A, widthDp = 360)
@Composable
private fun OutputDeviceRow_AlreadyWitnessed_Preview() {
    val mock = mockToppingE50()
    val witnessed = setOf(mockToppingE50Key)
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MatteBlack)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text("Output device", style = MaterialTheme.typography.bodyLarge, color = SoftWhite)
                    Text(
                        text = mock.deviceName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = WarmWhiteAccent,
                    )
                }
                // Glyph hidden — device already witnessed; no trailing element.
            }
        }
    }
}

/**
 * OUTPUT device row — device = null ("No conduit detected.").
 * Preview: glyph hidden; device name shown in DimWhite.
 */
@Preview(name = "OutputDeviceRow_NoDevice_Preview", showBackground = true, backgroundColor = 0xFF1A1A1A, widthDp = 360)
@Composable
private fun OutputDeviceRow_NoDevice_Preview() {
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MatteBlack)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text("Output device", style = MaterialTheme.typography.bodyLarge, color = SoftWhite)
                    Text(
                        text = "No conduit detected.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite,
                    )
                }
                // device == null → glyph condition false; nothing at trailing edge.
            }
        }
    }
}

/**
 * OUTPUT device row — `witnessedModels = null` (loading sentinel).
 * Preview: glyph hidden (cold-start flicker prevention); name rendered normally.
 */
@Preview(name = "OutputDeviceRow_Loading_Preview", showBackground = true, backgroundColor = 0xFF1A1A1A, widthDp = 360)
@Composable
private fun OutputDeviceRow_Loading_Preview() {
    val mock = mockToppingE50()
    // witnessedModels = null → loading sentinel → glyph invisible.
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MatteBlack)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text("Output device", style = MaterialTheme.typography.bodyLarge, color = SoftWhite)
                    Text(
                        text = mock.deviceName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = WarmWhiteAccent,
                    )
                }
                // witnessedModels == null → loading sentinel → glyph invisible.
            }
        }
    }
}

/**
 * Witness dialog rendered standalone (not gated behind a tap) for review
 * of the dialog copy/shape in isolation.
 */
@Preview(name = "WitnessDialog_Preview", showBackground = true, backgroundColor = 0xFF1A1A1A)
@Composable
private fun WitnessDialog_Preview() {
    VoxMachinaSecundusTheme {
        AlertDialog(
            onDismissRequest = {},
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("The Rite of the Witnessing") },
            text = {
                Column {
                    Text(
                        text = "Your DAC has communed with the Engine. This rite transmits its silicon identity to the Forge's record: the device name as the Engine names it, its USB vendor and product identifiers, and the full descriptor the Engine has scanned — interfaces, sample rates, bit depths, sync types. A single-use nonce travels with each delivery; it carries no identifying value and expires within seven days. No listener data crosses the wire. Nothing about the phone the DAC is connected to crosses either — no host model, no Android version, no fingerprint. The descriptor concerns only the silicon at the other end of the cable, identical for every unit of this DAC model.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "https://voxmachina.audio/dossiers/",
                        fontFamily = FontFamily.Monospace,
                        fontSize = MaterialTheme.typography.bodySmall.fontSize,
                        color = WarmWhiteAccent.copy(alpha = 0.7f),
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {},
                    colors = ButtonDefaults.textButtonColors(contentColor = WarmWhiteAccent),
                ) { Text("Not yet") }
            },
            confirmButton = {
                TextButton(
                    onClick = {},
                    colors = ButtonDefaults.textButtonColors(contentColor = WarmWhiteAccent),
                ) { Text("Attest") }
            },
        )
    }
}


/**
 * ReplayGain settings sub-section.
 *
 * Collapsed by default. Header shows only `[chevron] ReplayGain            [switch]`.
 * Tapping the chevron/title area expands the section to reveal the descriptive blurb
 * and the centred Track/Album mode selector. The toggle remains independently tappable
 * in both states. Changes to enabled/mode are applied live (mode nudge + disable both
 * push the native scalar immediately) — no next-track warning is appropriate.
 *
 * **DVC gating:** ReplayGain is a subfeature of Digital
 * Volume Control. The engine silences the RG scalar when DVC is off
 * ([GainController.computeLinearGain] drops `rgLinear` to `1.0f` when `dvcActive == false`).
 * The UI mirrors that reality: when `digitalVolumeEnabled == false`, the Switch displays
 * as OFF regardless of the persisted RG state, the whole section is greyed, and the
 * toggle + pills are non-interactive. The chevron remains functional so the user can
 * still expand the blurb to learn why. The persisted RG state is never silently mutated;
 * when DVC comes back on, the RG toggle returns to its prior setting.
 */
@Composable
internal fun ReplayGainSection(
    enabled: Boolean,
    onEnabledChanged: (Boolean) -> Unit,
    mode: ReplayGainMode,
    onModeChanged: (ReplayGainMode) -> Unit,
    digitalVolumeEnabled: Boolean,
    sectionEnabled: Boolean = true,
    // When false, the description omits the "Requires Digital Volume Control" clause.
    // The heretical path has no DVC — RG is the sole gain stage there, so the DVC-dependency
    // disclosure would be a falsehood. Defaults true to preserve the engine (DVC/HVC) copy.
    dvcCoupled: Boolean = true,
) {
    // DVC structural gate — see class KDoc. Interactable iff section active AND DVC on.
    // displayedEnabled forces the Switch visual to OFF when DVC is off, even if the
    // persisted RG state is true. The persisted state is preserved for when DVC returns.
    val interactable = sectionEnabled && digitalVolumeEnabled
    val displayedEnabled = enabled && digitalVolumeEnabled

    CollapsibleSection(
        title = "ReplayGain",
        interactable = interactable,
        trailingHeaderContent = {
            Switch(
                checked = displayedEnabled,
                onCheckedChange = onEnabledChanged,
                enabled = interactable,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = WarmWhiteAccent,
                    checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                    uncheckedThumbColor = DimWhite,
                    uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                    uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                ),
            )
        },
    ) {
        val dvcClause = if (dvcCoupled) {
            "Requires Digital Volume Control — inert when DVC is off. "
        } else {
            ""
        }
        Text(
            text = "Tag-based loudness normalisation. " + dvcClause +
                "Attenuates loud tracks toward \u221223\u00a0LUFS " +
                "(EBU\u00a0R128); lifts quiet tracks only when the file carries a peak tag. " +
                "Track mode normalises each track individually; " +
                "Album mode preserves relative inter-track dynamics.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = if (interactable) 0.7f else 0.35f),
            modifier = Modifier.padding(bottom = 12.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            for (rgMode in ReplayGainMode.entries) {
                val isSelected = mode == rgMode
                val modeLabel = when (rgMode) {
                    ReplayGainMode.TRACK -> "Track"
                    ReplayGainMode.ALBUM -> "Album"
                }
                Box(
                    modifier = Modifier
                        .padding(horizontal = 6.dp)
                        .border(
                            width = 1.dp,
                            color = if (isSelected) WarmWhiteAccent.copy(alpha = if (interactable) 0.8f else 0.4f)
                                    else DimWhite.copy(alpha = if (interactable) 0.3f else 0.15f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .then(if (interactable) Modifier.clickable { onModeChanged(rgMode) } else Modifier)
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = modeLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isSelected) WarmWhiteAccent.copy(alpha = if (interactable) 1f else 0.5f)
                                else DimWhite.copy(alpha = if (interactable) 0.5f else 0.25f),
                    )
                }
            }
        }
    }
}


/**
 * Detent-dot threshold for the HVC granularity slider (INV-20). When the slider's selectable position count
 * (`nMax - nMin + 1`) is at or below this, ticks render one dot per position — legible.
 * Above it (an ultra-fine DAC's wide N range), dots are dropped and the track renders as a
 * continuous line; the drag value still snaps to the nearest integer `N` live (the model,
 * not the dots, carries the discreteness) and the wire-truth label communicates the exact
 * step.
 */
private const val GRANULARITY_TICK_THRESHOLD = 24

/**
 * Hardware Volume Control settings section.
 *
 * Rendered only when [hvcPresent] is true (I-HVC-SECTION-CONDITIONAL). Collapsed by default.
 * Header reads "Hardware Volume Control" (parallel to "Digital Volume Control").
 *
 * **Contents:**
 * - HVC volume slider: continuous, always interactive (I-SLIDER-ALWAYS-INTERACTIVE).
 *   Range: DAC-adaptive [usableMinDb]..[maxDb] when [hvcVolumeRange] is non-null;
 *   falls back to -60..0 dB when null (I-NULL-RANGE-CONSERVATIVE). No step
 *   quantization — native-res-fine.
 * - HVC balance sliders: L/R per-channel attenuation, 0 to -24 dB.
 *   Rendered only when [supportsHardwareBalance] is true (per-channel topology present).
 * - HVC ReplayGain toggle: reads [rgSink] == [RgSink.HARDWARE]. On tap:
 *   calls [onRgSinkChanged] with HARDWARE (to on) or DISABLED (to off).
 *   Sibling DVC-section toggle observes the same [rgSink] and flips automatically
 *   (I-RG-SIBLING-FLIP by observation — no animation, no transient label).
 *
 * @param hvcVolumeDb              Current HVC setpoint in dB.
 * @param hvcVolumeRange           DAC-reported volume range. Non-null → slider uses
 *                                 [usableMinDb]..[maxDb]; null → -60..0 fallback
 *                                 (I-NULL-RANGE-CONSERVATIVE).
 * @param onHvcVolumeDbChanged     Slider drag callback. Null disables the slider.
 * @param rgSink                   Current RG sink (shared with DVC section).
 * @param onRgSinkChanged          RG sink write callback (single mutator, I-RG-SIBLING-FLIP).
 * @param replayGainMode           Current ReplayGain mode (Track/Album) — shared state
 *                                 with DVC RG section. The mode is a logical RG semantic;
 *                                 whichever surface the listener changes it from, the
 *                                 engine sees the same value.
 * @param onReplayGainModeChanged  Mode write callback. Null disables the picker.
 * @param hvcBalanceLeftDb         Left-channel balance, 0 to -24 dB.
 * @param hvcBalanceRightDb        Right-channel balance, 0 to -24 dB.
 * @param onHvcBalanceChanged      Balance sliders callback. Null hides balance sliders.
 * @param supportsHardwareBalance  True when per-channel HVC topology supports hardware balance.
 */
@Composable
internal fun HvcSection(
    hvcVolumeDb: Float,
    hvcVolumeRange: HvcVolumeRange?,
    onHvcVolumeDbChanged: ((Float) -> Unit)?,
    hvcStepN: Int,
    onHvcStepNChanged: ((Int) -> Unit)?,
    rgSink: RgSink,
    onRgSinkChanged: ((RgSink) -> Unit)?,
    replayGainMode: ReplayGainMode,
    onReplayGainModeChanged: ((ReplayGainMode) -> Unit)?,
    hvcBalanceLeftDb: Float,
    hvcBalanceRightDb: Float,
    onHvcBalanceChanged: ((leftDb: Float, rightDb: Float) -> Unit)?,
    supportsHardwareBalance: Boolean,
    /**
     * Policy-symmetry parity. Same
     * six parameters [DvcSection] carries, mirrored here so the HVC-section
     * LN toggle is never absent while its RG sibling is visible in the same
     * section — the RG/LN mutual-exclusion law is incoherent otherwise (a
     * listener seeing RG ON here with no LN control to switch to would read
     * the exclusion as one-directional). See [LoudnessNormalizationSection]
     * for the shared rendering body.
     */
    normalizationSource: NormalizationSource = NormalizationSource.REPLAYGAIN,
    onLoudnessNormalizationToggle: ((RgSink) -> Unit)? = null,
    lnConsentAcknowledged: Boolean = false,
    onLnConsentAccept: (() -> Unit)? = null,
    lnAcquisitionEnabled: Boolean = false,
    lnMeasuredCoveragePercent: Int? = null,
    onLnInviteFullSpeedScan: (() -> Unit)? = null,
) {
    val voxDims = LocalVoxDimensions.current
    // I-SLIDER-ALWAYS-INTERACTIVE: slider is always interactive, no DVC-state gating.
    val sliderEnabled = onHvcVolumeDbChanged != null

    // I-RG-SIBLING-FLIP: HVC RG toggle reads rgSink == HARDWARE.
    // Composes the selector, same
    // reasoning as DvcSection's dvcRgEnabled sibling: under LOUDNESS, RG's toggle must
    // display OFF regardless of rgSink's own value (SettingsViewModel.normalizationSource's
    // claimed contract).
    val hvcRgEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE &&
        normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN
    val rgToggleEnabled = onRgSinkChanged != null

    CollapsibleSection(
        title = "Hardware Volume Control",
        interactable = true,  // HVC section is always actionable when present.
    ) {
        // ---- HVC Volume Slider ----
        // Continuous, always interactive (I-SLIDER-ALWAYS-INTERACTIVE).
        // Range: DAC-adaptive [hvcVolumeRange.usableMinDb]..[hvcVolumeRange.maxDb] when
        // range is non-null; -60..0 dB conservative fallback when null
        // (I-NULL-RANGE-CONSERVATIVE).
        // No step quantization — native-res-fine.
        // I-LABEL-IS-WIRE-TRUTH: label reads hvcVolumeDb (the engine-clamped StateFlow
        // value), not the raw gesture float. Slider value also tracks hvcVolumeDb on
        // recompose so steady-state display == clamped wire value. No second truth source.
        val hvcSliderRange = hvcVolumeRange?.let { it.usableMinDb..it.maxDb } ?: (-60f..0f)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = 2.dp),
        ) {
            Slider(
                value = hvcVolumeDb,
                onValueChange = { db -> onHvcVolumeDbChanged?.invoke(db) },
                valueRange = hvcSliderRange,
                enabled = sliderEnabled,
                colors = SliderDefaults.colors(
                    thumbColor = WarmWhiteAccent,
                    activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                    inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                ),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "%+.1f dB".format(hvcVolumeDb),
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite.copy(alpha = if (sliderEnabled) 0.7f else 0.35f),
                // Widened to voxDims.volumeLabelWidth (64dp) to accommodate deep-range
                // labels like "-127.0 dB". maxLines/Ellipsis guards against wrap at
                // system fontScale ≥ 1.3 in the fixed-width box.
                modifier = Modifier.width(voxDims.volumeLabelWidth),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "Hardware attenuation via the DAC's Feature Unit. " +
                "The signal on the wire is untouched by volume — the DAC adjusts in silicon.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.7f),
            modifier = Modifier.padding(bottom = voxDims.spacerSm),
        )

        // ---- HVC rocker/panel step granularity (fine floor + tick rule) ----
        // Below the volume slider, above channel balance. Discrete "N native steps per press"
        // control (each press moves N * resDb dB). Hidden when the DAC affords fewer than two
        // selectable positions (collapsed: nMax <= nMin, the fine-floor bound) or the range is
        // momentarily null. Transport Stabilization
        // template: stepped Slider + centered default-aware label. The value is the integer
        // multiple N; the label reads the effective dB (N * resDb) — label-is-truth.
        val stepRange = hvcVolumeRange
        if (stepRange != null && onHvcStepNChanged != null) {
            val stepNMax = HvcStepGranularity.nMax(stepRange)
            val stepNMin = HvcStepGranularity.nMin(stepRange)
            // stepNMax <= stepNMin is exactly HvcStepGranularity.collapsed(stepRange) — fewer
            // than two selectable positions; hide the dead slider (as the master-only balance
            // case hides its dead sliders and shows a note). nMax/nMin are already computed here
            // for the Slider's valueRange, so guarding on them directly avoids a redundant
            // collapsed() recomputation.
            if (stepNMax > stepNMin) {
                val stepDefaultN =
                    HvcStepGranularity.defaultN(stepRange)
                val stepResDb = stepRange.resDb
                Text(
                    text = "Rocker step size",
                    style = MaterialTheme.typography.bodySmall,
                    color = WarmWhiteAccent,
                    modifier = Modifier.padding(bottom = voxDims.spacerXs),
                )
                Text(
                    text = "How far each volume-key press moves the DAC. Coarser steps cross the " +
                        "range in fewer presses; finer steps land more precisely.",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    modifier = Modifier.padding(bottom = voxDims.spacerSm),
                )
                var stepSlider by remember(hvcStepN) { mutableStateOf(hvcStepN.toFloat()) }
                // Tick rule: detent dots render only when the position count is
                // countable. Above it, dots are dropped (track
                // line kept) but the drag value still snaps to the nearest integer N live in
                // onValueChange — the snap is the data model, not the dots, so the thumb and the
                // wire-truth label never show a between-steps value even without visible ticks.
                val stepPositionCount = stepNMax - stepNMin + 1
                val stepShowTicks = stepPositionCount <= GRANULARITY_TICK_THRESHOLD
                Slider(
                    value = stepSlider,
                    onValueChange = { raw ->
                        stepSlider = if (stepShowTicks) {
                            raw
                        } else {
                            raw.roundToInt().toFloat().coerceIn(stepNMin.toFloat(), stepNMax.toFloat())
                        }
                    },
                    onValueChangeFinished = { onHvcStepNChanged(Math.round(stepSlider)) },
                    valueRange = stepNMin.toFloat()..stepNMax.toFloat(),
                    steps = if (stepShowTicks) (stepPositionCount - 2).coerceAtLeast(0) else 0,
                    colors = SliderDefaults.colors(
                        thumbColor = WarmWhiteAccent,
                        activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                        inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                    ),
                )
                val stepCurN = Math.round(stepSlider)
                // Decimals sufficient to distinguish adjacent choices. One-decimal
                // resolution is 0.1 dB, so adjacent N's collide whenever resDb < 0.1 (e.g.
                // resDb=0.06: N=3 → 0.18 → "0.2" and N=4 → 0.24 → "0.2" — same label, two
                // different steps). Two decimals disambiguate. Single derivation point:
                // HvcStepGranularity.labelDecimals.
                val stepDecimals =
                    HvcStepGranularity.labelDecimals(stepResDb)
                val stepLabelFormat = if (stepDecimals == 2) {
                    "%.2f dB per press · default %.2f"
                } else {
                    "%.1f dB per press · default %.1f"
                }
                Text(
                    text = stepLabelFormat.format(
                        stepCurN * stepResDb, stepDefaultN * stepResDb,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (stepCurN != stepDefaultN) WarmWhiteAccent else LocalTextContrastColors.current.lead,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    // Shorter format reduces wrap likelihood, and maxLines=2 +
                    // Ellipsis degrades a coarse-DAC + high-fontScale label to a graceful two-line
                    // wrap rather than clipping mid-sentence in this full-width centered caption.
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerSm),
                )
            }
        }

        // ---- HVC Balance: per-channel sliders, or master-only witnessed-absence note ----
        // Per-channel topology (PER_CHANNEL / BOTH) renders L/R hardware balance sliders.
        // Master-only topology renders a short explanatory note in their place — a
        // deliberate flip of the prior "simply absent" choice: balance requires per-channel
        // Feature Unit controls this DAC lacks, and the note routes the listener to DVC and
        // names the fidelity cost. registry.II.5: the note is static prose, not a greyed
        // continuous control, so the exemption is unaffected.
        if (supportsHardwareBalance && onHvcBalanceChanged != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Text(
                text = "Per-channel balance (hardware). Additive attenuation per side, -24 to 0 dB.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.7f),
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "L",
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite,
                    modifier = Modifier.width(24.dp),
                )
                Slider(
                    value = hvcBalanceLeftDb,
                    onValueChange = { onHvcBalanceChanged(it, hvcBalanceRightDb) },
                    valueRange = -24f..0f,
                    enabled = true,
                    colors = SliderDefaults.colors(
                        thumbColor = WarmWhiteAccent,
                        activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                        inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                    ),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "%+.1f dB".format(hvcBalanceLeftDb),
                    style = MaterialTheme.typography.bodySmall,
                    color = WarmWhiteAccent,
                    modifier = Modifier.width(56.dp).padding(start = 8.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "R",
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite,
                    modifier = Modifier.width(24.dp),
                )
                Slider(
                    value = hvcBalanceRightDb,
                    onValueChange = { onHvcBalanceChanged(hvcBalanceLeftDb, it) },
                    valueRange = -24f..0f,
                    enabled = true,
                    colors = SliderDefaults.colors(
                        thumbColor = WarmWhiteAccent,
                        activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                        inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                    ),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "%+.1f dB".format(hvcBalanceRightDb),
                    style = MaterialTheme.typography.bodySmall,
                    color = WarmWhiteAccent,
                    modifier = Modifier.width(56.dp).padding(start = 8.dp),
                )
            }
        } else if (!supportsHardwareBalance) {
            // Master-only topology: witnessed-absence note in place of the balance sliders.
            // Routes the listener to DVC for balance and names the fidelity trade.
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Text(
                text = "This DAC's Feature Unit carries a master level only — no " +
                    "per-channel controls, so balance cannot be done in hardware. For " +
                    "left/right balance, use Digital Volume Control.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.7f),
                modifier = Modifier.padding(bottom = voxDims.spacerSm),
            )
        }

        // ---- HVC ReplayGain toggle ----
        // Bare "ReplayGain" label (matches existing DVC-section toggle pattern at L1663;
        // the section heading "Hardware Volume Control" provides the Hardware context).
        // I-RG-SIBLING-FLIP: single mutator — tapping to ON sets HARDWARE, to OFF sets DISABLED.
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        CollapsibleSection(
            title = "ReplayGain",
            interactable = rgToggleEnabled,
            trailingHeaderContent = {
                Switch(
                    checked = hvcRgEnabled,
                    onCheckedChange = { newValue ->
                        onRgSinkChanged?.invoke(
                            if (newValue) RgSink.HARDWARE
                            else RgSink.DISABLED
                        )
                    },
                    enabled = rgToggleEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = WarmWhiteAccent,
                        checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                        uncheckedThumbColor = DimWhite,
                        uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                        uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                    ),
                )
            },
        ) {
            Text(
                text = "Tag-based loudness normalisation via the DAC's hardware volume. " +
                    "Applied through the Feature Unit — the signal on the wire is untouched by volume. " +
                    "Attenuates loud tracks toward −23 LUFS (EBU R128); " +
                    "lifts quiet tracks only when the file carries a peak tag. " +
                    "Enabling this disables ReplayGain on the Digital Volume path. " +
                    "Track mode normalises each track individually; " +
                    "Album mode preserves relative inter-track dynamics.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = if (rgToggleEnabled) 0.7f else 0.35f),
                modifier = Modifier.padding(bottom = 12.dp),
            )
            // Track/Album mode picker — shared state with DVC RG section.
            // Whichever surface the listener taps, the engine receives the same flip
            // (HVC RG must not omit the mode picker).
            val modePickerInteractable = rgToggleEnabled && onReplayGainModeChanged != null
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
            ) {
                for (rgMode in ReplayGainMode.entries) {
                    val isSelected = replayGainMode == rgMode
                    val modeLabel = when (rgMode) {
                        ReplayGainMode.TRACK -> "Track"
                        ReplayGainMode.ALBUM -> "Album"
                    }
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 6.dp)
                            .border(
                                width = 1.dp,
                                color = if (isSelected) WarmWhiteAccent.copy(alpha = if (modePickerInteractable) 0.8f else 0.4f)
                                        else DimWhite.copy(alpha = if (modePickerInteractable) 0.3f else 0.15f),
                                shape = RoundedCornerShape(16.dp),
                            )
                            .then(if (modePickerInteractable) Modifier.clickable { onReplayGainModeChanged?.invoke(rgMode) } else Modifier)
                            .padding(horizontal = 20.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = modeLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isSelected) WarmWhiteAccent.copy(alpha = if (modePickerInteractable) 1f else 0.5f)
                                    else DimWhite.copy(alpha = if (modePickerInteractable) 0.5f else 0.25f),
                        )
                    }
                }
            }
        }

        // ---- Loudness Normalization (sink-aware toggle + display predicate) ----
        // Mirrors the DVC-section placement exactly — same shared composable,
        // same sibling-flip writer, seated beside the HVC-section RG toggle
        // immediately above so the RG/LN mutual exclusion is visible from
        // wherever RG itself is visible.
        //
        // hvcLnEnabled composes the selector exactly as hvcRgEnabled does above (:1047-1048):
        // under a LOUDNESS-on-DIGITAL state, this HVC-section LN toggle must display OFF —
        // "LOUDNESS is active" alone is not "LOUDNESS is active ON THIS SINK."
        val hvcLnEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE &&
            normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
        if (onLoudnessNormalizationToggle != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            LoudnessNormalizationSection(
                enabled = hvcLnEnabled,
                sectionInteractable = true, // HVC is not DVC-gated — always interactable when the section is present
                consentAcknowledged = lnConsentAcknowledged,
                acquisitionEnabled = lnAcquisitionEnabled,
                measuredCoveragePercent = lnMeasuredCoveragePercent,
                onToggle = { newEnabled ->
                    onLoudnessNormalizationToggle.invoke(
                        if (newEnabled) RgSink.HARDWARE
                        else RgSink.DISABLED
                    )
                },
                onConsentAccept = onLnConsentAccept ?: {},
                onInviteFullSpeedScan = onLnInviteFullSpeedScan,
            )
        }
    }
}


// DvcSection — Digital Volume Control child composable
//
// The session [StateFlow] params (positionMs / durationMs / isSessionActive) are
// collected INSIDE this child, confining per-tick and mini-flip recomposition to
// this subtree only. The parent passes raw StateFlows; collecting them at the
// parent (SettingsRoute) and threading bare values into the non-skippable
// SettingsScreen monolith causes a whole-screen flicker.
//
// NO outer horizontal padding. This is a bare child of the
// root Column in [SettingsScreen]; the Column already carries
// `voxDims.horizontalPadding` via its own `.padding(horizontal=...)`. Adding
// a wrapper with its own padding would double-inset and break pixel-identity.
// [DvcSection] calls [LocalVoxDimensions.current] itself — it must NOT closure
// over the parent's voxDims.

/**
 * Digital Volume Control section — the entire DVC CollapsibleSection and its
 * derivations, extracted from [SettingsScreen] so session flows are collected
 * locally.
 *
 * Carries NO outer horizontal padding — it is a bare child of the root Column
 * in [SettingsScreen], mirroring the [HvcSection] call-site pattern. Calls
 * [LocalVoxDimensions.current] itself; do not pass voxDims as a parameter.
 *
 * [positionMs], [durationMs], and [isSessionActive] are [StateFlow] params
 * collected here via [collectAsState]. The [dvcEndOfTrackGreyout] boolean
 * is wrapped in [derivedStateOf] so this composable recomposes only when the
 * boolean threshold flips, not on every position tick.
 *
 * [currentPolicy] is a plain value param — the policy-change recompose is
 * deliberate (accepted as a low-frequency, single-tap action).
 *
 * [sessionPolicy] is the policy the playing session was built under (the session witness,
 * `StaticDiagnostics.sessionPolicy`), passed only while the pipeline is not Heretical (null
 * otherwise): the one lock base, the same value the FIDELITY PATHS heading reads (a scan-stamped policy is
 * never read). The greying keys on it while a USB session is active, so a
 * policy change greys the switch at the next track, not at once; with no session, or off
 * a USB pipeline (a Heretical session), the live [currentPolicy] stands in and decides at once.
 */
@Composable
internal fun DvcSection(
    currentPolicy: FidelityPolicy,
    /** The active session's regime policy; `null` when the regime is not yet published. */
    sessionPolicy: FidelityPolicy? = null,
    digitalVolumeEnabled: Boolean,
    onDigitalVolumeEnabledChanged: ((Boolean) -> Unit)?,
    /**
     * Current track position in ms. [StateFlow] collected locally; the
     * [dvcEndOfTrackGreyout] derivation is wrapped in [derivedStateOf] so
     * the section recomposes only when the greyout boolean flips, not on
     * every position tick.
     */
    positionMs: StateFlow<Long>,
    /**
     * Current track duration in ms as emitted by [PlaybackViewModel.durationMs]. A value of
     * `0L` is the sentinel for unknown / no session / DSD native. [DvcSection] applies
     * `takeIf { it > 0L }` at the collection site.
     * [StateFlow] collected locally alongside [positionMs].
     */
    durationMs: StateFlow<Long>,
    /**
     * True when an active playback session exists. Gates Invariant 12a
     * tail-greyout. [StateFlow] collected locally.
     */
    isSessionActive: StateFlow<Boolean>,
    digitalVolumeLevel: Int,
    onDigitalVolumeLevelChanged: ((Int) -> Unit)?,
    channelBalanceLeftDb: Float,
    channelBalanceRightDb: Float,
    onChannelBalanceChanged: ((leftDb: Float, rightDb: Float) -> Unit)?,
    replayGainEnabled: Boolean,
    onReplayGainEnabledChanged: ((Boolean) -> Unit)?,
    replayGainMode: ReplayGainMode,
    onReplayGainModeChanged: ((ReplayGainMode) -> Unit)?,
    rgSink: RgSink,
    onRgSinkChanged: ((RgSink) -> Unit)?,
    /**
     * Activation surface. Current
     * [NormalizationSource]
     * selection — drives the LN toggle's displayed state (`== LOUDNESS`).
     */
    normalizationSource: NormalizationSource = NormalizationSource.REPLAYGAIN,
    /** LN toggle gesture — sink-aware,
     *  mirrors [onRgSinkChanged]. Null hides the section entirely
     *  (Heretical/Penitent callers that have not wired this surface). */
    onLoudnessNormalizationToggle: ((RgSink) -> Unit)? = null,
    /** One-time consent gate — true once the listener has accepted the
     *  consent dialog at least once. */
    lnConsentAcknowledged: Boolean = false,
    /** Consent dialog Accept action. */
    onLnConsentAccept: (() -> Unit)? = null,
    /** Acquisition-enabled state — feeds the coverage witness text. */
    lnAcquisitionEnabled: Boolean = false,
    /** Measured-coverage percentage (0-100), or null if unknown/not
     *  yet computed. Feeds the activation-time coverage witness. */
    lnMeasuredCoveragePercent: Int? = null,
    /** "Invited full-speed scan" one-tap entry — null hides the CTA. */
    onLnInviteFullSpeedScan: (() -> Unit)? = null,
) {
    // Resolve voxDims locally — not closured from the parent.
    val voxDims = LocalVoxDimensions.current

    // Unified single CollapsibleSection containing the three DVC controls (volume slider, channel
    // balance, ReplayGain) (I-MIRRORED-GRAMMAR) — mirrors HVC's HvcSection pattern.
    //
    // Living Volume UI guards (Invariants 12 + 12a):
    //   12  — γ-debounce: 2s per-control lockout after each toggle.
    //   12a — end-of-track greyout: switch disabled when remaining time ≤ 2s.
    // Cooldown state is an observable boolean. LaunchedEffect flips it true on toggle, delays the
    // cooldown window, then flips false. Switch reads `dvcInCooldown` directly.
    val dvcCooldownUntilMs = remember { mutableStateOf(0L) }
    var dvcInCooldown by remember { mutableStateOf(false) }
    LaunchedEffect(dvcCooldownUntilMs.value) {
        val delayMs = dvcCooldownUntilMs.value - System.currentTimeMillis()
        dvcInCooldown = delayMs > 0L
        if (delayMs > 0L) {
            kotlinx.coroutines.delay(delayMs)
            dvcInCooldown = false
        }
    }

    // Session flow collection
    //
    // Collected HERE, inside DvcSection, not at SettingsRoute. This confines the
    // per-tick positionMs recompose — and the mini-flip burst (isSessionActive
    // false→true + position reset) — to this subtree only.
    //
    // The State<T> objects (not .value) are held so derivedStateOf can read them
    // reactively — derivedStateOf reads .value of a State<T> and tracks it as a
    // Compose snapshot dependency. Assigning to a plain val and reading inside
    // derivedStateOf would NOT establish the dependency.
    val positionMsState = positionMs.collectAsStateWithLifecycle()
    val durationMsState = durationMs.collectAsStateWithLifecycle()
    val isSessionActiveState = isSessionActive.collectAsStateWithLifecycle()

    // derivedStateOf: dvcEndOfTrackGreyout is a boolean threshold
    // (`remainingMs <= 2000L`). Wrapping it in derivedStateOf means DvcSection
    // recomposes only when the boolean flips, not on every position tick.
    // Tail-greyout (Invariant 12a) only applies during active sessions. When no
    // session is active, position/duration values can be stale or unchanging; the
    // switch must remain enabled regardless of the (stale) remainingMs computation.
    val dvcEndOfTrackGreyout by remember {
        androidx.compose.runtime.derivedStateOf {
            // `takeIf { it > 0L }` sentinel: treat 0L duration as null
            // (unknown / no session / DSD native).
            val effectiveDuration = durationMsState.value.takeIf { it > 0L }
            val remaining = if (effectiveDuration != null) (effectiveDuration - positionMsState.value) else null
            isSessionActiveState.value && remaining != null && remaining <= 2000L
        }
    }
    // The creed holds the software volume OFF. The Switch keeps
    // showing the STORED value but is not interactable; the children read the EFFECTIVE value so
    // the existing gates grey them. Keyed to the SESSION's policy while a USB session is active (the
    // one lock base of every greyed control; effect at the next track); else, with no session or
    // off a USB pipeline (Heretical), the live selection stands in and greys at once.
    // The row's own text states "held off by the DSD Modulated policy" while the creed holds it
    // (Charter I.1; `ModulatedDsdCopy.DVC_HELD_OFF`, shown in place of the description below).
    // `dvcEffective` is a presentation projection of the accessor's formula
    // (`GainController.digitalVolumeEffective` = stored && !policy.refusesSoftwareVolume());
    // the engine and service consume the accessor itself. Under the creed the Switch greys IN
    // PLACE showing the STORED value (`checked = stored`), and the children grey by their
    // existing gates (they read `dvcEffective`).
    val lockPolicy = if (isSessionActiveState.value) sessionPolicy ?: currentPolicy else currentPolicy
    val dvcEffective = digitalVolumeEnabled && !lockPolicy.refusesSoftwareVolume()
    val dvcSwitchEnabled = onDigitalVolumeEnabledChanged != null &&
        !dvcEndOfTrackGreyout &&
        !dvcInCooldown &&
        !lockPolicy.refusesSoftwareVolume()

    // DVC is USB-only — hidden under HERETICAL / PENITENT.
    if (!currentPolicy.isHeretical()) CollapsibleSection(
        title = "Digital Volume Control",
        interactable = onDigitalVolumeEnabledChanged != null,
        trailingHeaderContent = {
            Switch(
                checked = digitalVolumeEnabled,
                onCheckedChange = { newValue ->
                    if (dvcSwitchEnabled) {
                        dvcCooldownUntilMs.value = System.currentTimeMillis() + 2000L
                        onDigitalVolumeEnabledChanged?.invoke(newValue)
                    }
                },
                enabled = dvcSwitchEnabled,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = WarmWhiteAccent,
                    checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                    uncheckedThumbColor = DimWhite,
                    uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                    uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                ),
            )
        },
    ) {
        val sliderDb = (digitalVolumeLevel / 100f) * 60f - 60f
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = 2.dp),
        ) {
            Slider(
                value = sliderDb,
                onValueChange = { db ->
                    val level = ((db + 60f) / 60f * 100f).toInt().coerceIn(0, 100)
                    onDigitalVolumeLevelChanged?.invoke(level)
                },
                valueRange = -60f..0f,
                enabled = dvcEffective && onDigitalVolumeLevelChanged != null,
                colors = SliderDefaults.colors(
                    thumbColor = WarmWhiteAccent,
                    activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                    inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
                ),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "%+.1f dB".format(sliderDb),
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite.copy(alpha = if (dvcEffective) 0.7f else 0.35f),
                // Widened to voxDims.volumeLabelWidth (64dp) for sibling symmetry with
                // HVC label box. maxLines/Ellipsis guards against wrap at fontScale ≥ 1.3.
                modifier = Modifier.width(voxDims.volumeLabelWidth),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = if (lockPolicy.refusesSoftwareVolume()) {
                com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy.DVC_HELD_OFF
            } else {
                "Enables software volume control. Integer bypass survives the heresy " +
                    "— attenuation is applied in the integer domain at the post-reservoir " +
                    "gain stage. DSD Native and DoP yield to PCM fallback at the highest rate " +
                    "your DAC supports. Toggle takes effect immediately, after a brief gap."
            },
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = if (onDigitalVolumeEnabledChanged != null) 0.7f else 0.35f),
        )

        // ---- DVC Channel Balance (inlined) ----
        // Mirrors HvcSection inline-balance pattern: section body rather than nested as a
        // peer CollapsibleSection. The engine gates balance on `structuralDvcEnabled` to
        // keep LP_ATT badge honest. ChannelBalanceSlidersBody emits its own description.
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        ChannelBalanceSlidersBody(
            leftDb = channelBalanceLeftDb,
            rightDb = channelBalanceRightDb,
            onChanged = onChannelBalanceChanged ?: { _, _ -> },
            enabled = onChannelBalanceChanged != null && dvcEffective,
        )

        // ---- DVC ReplayGain (nested CollapsibleSection — mirrors HVC pattern) ----
        // `ReplayGainSection` IS itself a CollapsibleSection; calling it from inside
        // the DVC body produces a nested CollapsibleSection, structurally identical to
        // HVC's nested RG CollapsibleSection inside HvcSection.
        //
        // I-RG-SIBLING-FLIP:
        // The DVC ReplayGain toggle switch displays state from `rgSink == DIGITAL`.
        // Tapping it to ON calls `onRgSinkChanged(DIGITAL)`; tapping it to OFF calls
        // `onRgSinkChanged(DISABLED)`. The sibling HVC-section RG toggle observes the
        // same `rgSink` and automatically reflects the flip — no transient confession
        // label, no animation.
        //
        // Mode picker (Track/Album) renders here AND in HVC's RG body — both surfaces
        // read and write the same `replayGainMode` state. The mode is a logical RG
        // semantic; whichever surface the listener taps it on, the engine sees the same
        // flip.
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        // Composes the selector, making
        // SettingsViewModel.normalizationSource's own claimed contract true: "rgSink != DISABLED
        // && normalizationSource == REPLAYGAIN," not rgSink alone. Under LOUDNESS, this toggle
        // must display OFF even if rgSink is still DIGITAL/HARDWARE from before the flip — RG
        // is not the source actually applying.
        val dvcRgEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL &&
            normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN
        ReplayGainSection(
            enabled = if (onRgSinkChanged != null) dvcRgEnabled else replayGainEnabled,
            onEnabledChanged = { newEnabled ->
                if (onRgSinkChanged != null) {
                    onRgSinkChanged(
                        if (newEnabled) RgSink.DIGITAL
                        else RgSink.DISABLED
                    )
                } else {
                    // Legacy path (no rgSink wiring): fallback to old callback.
                    onReplayGainEnabledChanged?.invoke(newEnabled)
                }
            },
            mode = replayGainMode,
            onModeChanged = onReplayGainModeChanged ?: {},
            digitalVolumeEnabled = dvcEffective,
            sectionEnabled = onRgSinkChanged != null || onReplayGainEnabledChanged != null,
        )

        // ---- Loudness Normalization (sink-aware toggle + display predicate) ----
        // Seated beside ReplayGain: the Loudness Normalization application toggle lives with
        // ReplayGain in the audio/DSP settings, where the RG/LN mutual exclusion is enforced and visible.
        // Mirrors the RG section's nested-CollapsibleSection placement exactly.
        //
        // dvcLnEnabled composes the selector exactly as dvcRgEnabled does above (:1661-1662):
        // under a LOUDNESS-on-HARDWARE state, this DVC-section LN toggle must display OFF —
        // "LOUDNESS is active" alone is not "LOUDNESS is active ON THIS SINK."
        val dvcLnEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL &&
            normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS
        if (onLoudnessNormalizationToggle != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            LoudnessNormalizationSection(
                enabled = dvcLnEnabled,
                sectionInteractable = dvcEffective,
                consentAcknowledged = lnConsentAcknowledged,
                acquisitionEnabled = lnAcquisitionEnabled,
                measuredCoveragePercent = lnMeasuredCoveragePercent,
                onToggle = { newEnabled ->
                    onLoudnessNormalizationToggle.invoke(
                        if (newEnabled) RgSink.DIGITAL
                        else RgSink.DISABLED
                    )
                },
                onConsentAccept = onLnConsentAccept ?: {},
                onInviteFullSpeedScan = onLnInviteFullSpeedScan,
            )
        }
    }
}

/**
 * Loudness Normalization settings sub-section.
 *
 * Mirrors [ReplayGainSection]'s collapsed-by-default shape exactly (single
 * canonical form for this class of DSP-adjacent toggle sub-section). The
 * FIRST-ever flip to ON — gated on ![consentAcknowledged] — shows the
 * consent dialog INSTEAD of immediately toggling; the dialog's Accept action
 * calls BOTH [onConsentAccept] (persists consent + enables acquisition) AND
 * [onToggle] (flips the LN selector) in the same gesture. Every subsequent
 * flip (post-consent, either direction) calls [onToggle] directly with no
 * dialog — matching RG's own toggle behavior.
 */
@Composable
internal fun LoudnessNormalizationSection(
    enabled: Boolean,
    // This composable is shared by BOTH the
    // DVC-section AND HVC-section call sites (HvcSection has no DVC state to
    // gate on at all — see that call site's own comment). The DVC caller
    // passes its own `digitalVolumeEnabled`; the HVC caller passes `true`
    // (HVC is never DVC-gated, mirrors the RG-toggle sibling's own
    // `interactable` posture in that section).
    sectionInteractable: Boolean,
    consentAcknowledged: Boolean,
    acquisitionEnabled: Boolean,
    measuredCoveragePercent: Int?,
    onToggle: (Boolean) -> Unit,
    onConsentAccept: () -> Unit,
    onInviteFullSpeedScan: (() -> Unit)?,
) {
    var showConsentDialog by remember { mutableStateOf(false) }
    val interactable = sectionInteractable
    val displayedEnabled = enabled && sectionInteractable

    CollapsibleSection(
        title = "Loudness Normalization",
        interactable = interactable,
        trailingHeaderContent = {
            Switch(
                checked = displayedEnabled,
                onCheckedChange = { newValue ->
                    if (newValue && !consentAcknowledged) {
                        showConsentDialog = true
                    } else {
                        onToggle(newValue)
                    }
                },
                enabled = interactable,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = WarmWhiteAccent,
                    checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                    uncheckedThumbColor = DimWhite,
                    uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                    uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                ),
            )
        },
    ) {
        Text(
            text = "Measures every track's own loudness and levels playback to one " +
                "consistent target — the Engine's own measurement, never a file tag. " +
                "It never writes tags and never alters the ReplayGain values in your files. " +
                "Enabling this disables ReplayGain.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = if (interactable) 0.7f else 0.35f),
            // Matches ReplayGainSection's 12.dp description-row padding (the class KDoc's
            // "mirrors exactly" claim).
            modifier = Modifier.padding(bottom = 12.dp),
        )
        // Activation-time coverage witness — shown once consent has
        // been given, whenever LN is the active surface being viewed. Names
        // measured coverage plainly and offers the one-tap full-speed
        // invitation, never a toll.
        if (consentAcknowledged) {
            val coverageText = when {
                !acquisitionEnabled -> "Measurement is paused. Leveling still applies wherever a track has already been measured."
                measuredCoveragePercent == null -> "Measuring coverage…"
                measuredCoveragePercent >= 100 -> "Every track in your library stands measured."
                else -> "$measuredCoveragePercent% of your library is measured. Leveling applies wherever measurement has reached."
            }
            Text(
                text = coverageText,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                // Matches ReplayGainSection's 12.dp padding, as the description Text above.
                modifier = Modifier.padding(bottom = 12.dp),
            )
            if (onInviteFullSpeedScan != null && acquisitionEnabled && (measuredCoveragePercent ?: 0) < 100) {
                TextButton(onClick = onInviteFullSpeedScan) {
                    Text("Hasten measurement", color = WarmWhiteAccent)
                }
            }
        }
    }

    if (showConsentDialog) {
        AlertDialog(
            onDismissRequest = { showConsentDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Measure Your Library") },
            text = {
                Text(
                    text = com.voxmachinaaudio.player.data.loudness.LoudnessConsentCopy.DIALOG_BODY,
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showConsentDialog = false
                    onConsentAccept()
                    onToggle(true)
                }) {
                    Text("Measure my library", color = WarmWhiteAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConsentDialog = false }) {
                    Text("Not now", color = DimWhite)
                }
            },
        )
    }
}
