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

import android.content.pm.PackageManager
import android.view.HapticFeedbackConstants
import android.widget.Toast
import kotlin.math.roundToInt
import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.text.font.FontFamily
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.IdentityKey
import com.voxmachinaaudio.player.ui.components.BpPlaylistBullet
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.voxmachinaaudio.player.R
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.scrobble.ScrobblingSettingsState
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.BadgeHeretical
import com.voxmachinaaudio.player.ui.layout.TwoPaneHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection // V.6-sweep-fix FIX 1; relocated G-B
import com.voxmachinaaudio.player.heretical.route.HereticalUsbRoute // relocated G-B
import com.voxmachinaaudio.player.ui.screens.settings.SettingsAboutSection
import com.voxmachinaaudio.player.ui.screens.settings.SettingsAdvancedToolsSection
import com.voxmachinaaudio.player.ui.screens.settings.SettingsDisplaySection
import com.voxmachinaaudio.player.ui.screens.settings.SettingsLibrarySection
import com.voxmachinaaudio.player.ui.screens.settings.SettingsOutputSection
import com.voxmachinaaudio.player.ui.screens.settings.ModulatedRateInputs
import com.voxmachinaaudio.player.ui.screens.settings.WideTargetInputs
import com.voxmachinaaudio.player.ui.screens.settings.SettingsPlaybackSection
import com.voxmachinaaudio.player.ui.screens.settings.SettingsScrobblingSection

/**
 * Settings screen — policy selectors, toggles, device info.
 */
@Composable
internal fun SettingsScreen(
    currentPolicy: FidelityPolicy,
    onPolicyChanged: (FidelityPolicy) -> Unit,
    keepScreenOn: Boolean,
    onKeepScreenOnChanged: ((Boolean) -> Unit)?,
    playerVisualizer: Boolean = false,
    onPlayerVisualizerChanged: ((Boolean) -> Unit)? = null,
    /**
     * Carries `deviceName`, `vendorId`, and `productId` together so the glyph
     * visibility predicate and IdentityKey derivation operate on a single coherent object.
     */
    device: DeviceDiagnostics? = null,
    /**
     * Set of identity keys already witnessed by this listener.
     * `null` = loading sentinel (DataStore not yet emitted); glyph is hidden while null
     * to prevent cold-start flicker.
     */
    witnessedModels: Set<String>? = null,
    /**
     * Invoked when the listener taps the glyph and confirms
     * "Attest" in the dialog. Receives the current [DeviceDiagnostics] object.
     */
    onWitnessTap: (DeviceDiagnostics) -> Unit = {},
    /**
     * Monotonically incrementing counter driven by
     * [WitnessViewModel.flourishEvents]. Each increment triggers one flourish
     * animation anchored at the currently-tracked glyph center.
     *
     * 0 = no flourish pending. Callers increment by 1 on each ViewModel event.
     * The LaunchedEffect inside the composable fires whenever this value changes
     * and is non-zero — satisfying the process-death durability contract (flourish
     * fires AFTER WorkManager enqueue confirms, not on raw tap).
     *
     * Default 0 for @Preview and stub callers.
     */
    flourishTrigger: Int = 0,
    isBatteryOptimized: Boolean = true,
    onRequestBatteryExemption: (() -> Unit)? = null,
    onAdvancedDiagnosticsTap: () -> Unit,
    /** Navigates to [com.voxmachinaaudio.player.ui.navigation.Screen.ArtificersAnnex]. */
    onArtificersAnnexTap: () -> Unit,
    onCodexTap: () -> Unit = {},
    /**
     * Tap handler for the "Codex Heretika" entry in the ABOUT section.
     *
     * Always visible — no gating on the entry itself. The dais content is gated inside
     * [HeretikaScreen] by [HeretikaGates].
     */
    onHeretikaTap: () -> Unit = {},
    onLegalTap: () -> Unit = {},
    onLibraryManagementTap: () -> Unit = {},
    // Opens the Text Contrast subpage from the
    // DISPLAY section. Default {} keeps preview/legacy callers compiling.
    onTextContrastTap: () -> Unit = {},
    onForgeConnectTap: () -> Unit = {},
    onRescanLibrary: (() -> Unit)? = null,
    /**
     * Settings "Refresh Library" (soft rescan).
     * Calls [com.voxmachinaaudio.player.data.LibrarySyncManager.sync] via
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.refreshLibrary].
     * Null hides the row.
     */
    onRefreshLibrary: (() -> Unit)? = null,
    /**
     * Refresh row enablement state. `false` greys
     * out the row (no click handler, dimmed text) when permissions missing or a
     * rescan/refresh is in flight.
     */
    isRefreshEnabled: Boolean = true,
    /**
     * Rescan row enablement state. `false` greys
     * out the row when a rescan/refresh is in flight. Permission-missing case is
     * NOT part of this gate (Rescan still tappable; routes through prompt).
     */
    isRescanEnabled: Boolean = true,
    autoPlayOnConnect: Boolean = false,
    onAutoPlayChanged: ((Boolean) -> Unit)? = null,
    digitalVolumeEnabled: Boolean = false,
    onDigitalVolumeEnabledChanged: ((Boolean) -> Unit)? = null,
    /**
     * Living Volume — current track position in ms. Used for end-of-track greyout (Invariant 12a).
     *
     * Passed as a [StateFlow] and collected INSIDE [DvcSection]
     * so position ticks do not recompose the entire [SettingsScreen] monolith. Default seeds a
     * stable cold-start StateFlow for previews/tests (mirrors [hereticalRouteSelectionFlow] posture).
     */
    positionMs: StateFlow<Long> = MutableStateFlow(0L),
    /**
     * Living Volume — current track duration in ms as emitted by [PlaybackViewModel.durationMs].
     * A value of `0L` means unknown (no session / DSD native — treated identically to null
     * by [DvcSection], which applies `takeIf { it > 0L }` at the collection site to preserve
     * the existing `> 0L` sentinel behaviour).
     *
     * [StateFlow] param collected inside [DvcSection].
     */
    durationMs: StateFlow<Long> = MutableStateFlow(0L),
    /**
     * Living Volume — true when an active playback session exists. Gates Invariant 12a tail-greyout
     * so it only applies during active sessions; when no session is active the switch must remain
     * enabled.
     *
     * [StateFlow] param collected inside [DvcSection].
     */
    isSessionActive: StateFlow<Boolean> = MutableStateFlow(false),
    /**
     * True when the active pipeline is the USB one (`PlaybackViewModel.hasCoherenceGateZero`, i.e.
     * `activePipeline !is HereticalPipeline`). The one lock base, read by both the FIDELITY PATHS heading and the
     * DVC switch, honours the session witness ([sessionPolicy]) only then: off a USB pipeline (a Heretical/Penitent
     * session) the live selection stands in.
     */
    usbPipelineActive: Boolean = true,
    /**
     * The policy the PLAYING session was built under (`StaticDiagnostics.sessionPolicy`, the witness; null with no render).
     * Feeds the one lock base below. Null (the default) lets the live selection stand in.
     */
    sessionPolicy: FidelityPolicy?,
    digitalVolumeLevel: Int = 66,
    onDigitalVolumeLevelChanged: ((Int) -> Unit)? = null,
    replayGainEnabled: Boolean = false,
    onReplayGainEnabledChanged: ((Boolean) -> Unit)? = null,
    replayGainMode: com.voxmachinaaudio.player.audio.ReplayGainMode = com.voxmachinaaudio.player.audio.ReplayGainMode.TRACK,
    onReplayGainModeChanged: ((com.voxmachinaaudio.player.audio.ReplayGainMode) -> Unit)? = null,
    /** Channel Balance: per-channel attenuation in dB. */
    channelBalanceLeftDb: Float = 0f,
    channelBalanceRightDb: Float = 0f,
    onChannelBalanceChanged: ((leftDb: Float, rightDb: Float) -> Unit)? = null,
    policyChangeEnabled: Boolean = true,
    scrobblingState: ScrobblingSettingsState = ScrobblingSettingsState(),
    onLastFmConnectClick: () -> Unit = {},
    onLastFmSignOut: () -> Unit = {},
    onLastFmToggle: (Boolean) -> Unit = {},
    onListenBrainzValidate: (String) -> Unit = {},
    onListenBrainzSignOut: () -> Unit = {},
    onListenBrainzToggle: (Boolean) -> Unit = {},
    lastFmError: String? = null,
    listenBrainzError: String? = null,
    // Servers settings section.
    servers: List<com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity> = emptyList(),
    onAddServer: suspend (
        baseUrl: String,
        username: String,
        password: String,
        authSchemeOverride: com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme?,
        friendlyName: String,
        // The operator's
        // explicit first-contact accept, `null` on every ordinary call.
        confirmedSpkiSha256: String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { _, _, _, _, _, _ -> null },
    onEditServerCredentials: suspend (
        serverId: String,
        username: String,
        password: String,
        authSchemeOverride: com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme?,
        confirmedSpkiSha256: String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { _, _, _, _, _ -> null },
    onUnenrollServer: (serverId: String) -> Unit = {},
    /** Edit-dialog defaults
     *  loader; see [com.voxmachinaaudio.player.ui.screens.ServersSectionSettings]'s
     *  own param KDoc. */
    onLoadEditServerDefaults: suspend (
        serverId: String,
    ) -> Pair<String, com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme?> =
        { _ -> "" to null },
    // Jellyfin lane. See
    // ServersSectionSettings' own param KDoc for each of these.
    onAddServerJellyfin: suspend (
        baseUrl: String,
        credentials: com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.JellyfinEnrollCredentials,
        friendlyName: String,
        confirmedSpkiSha256: String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { _, _, _, _ -> null },
    onEditServerCredentialsJellyfin: suspend (
        serverId: String,
        credentials: com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.JellyfinEnrollCredentials,
        confirmedSpkiSha256: String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { _, _, _ -> null },
    onQuickConnectInitiate: suspend (
        baseUrl: String,
    ) -> com.voxmachinaaudio.player.network.jellyfin.JellyfinQuickConnectInitiation? =
        { _ -> null },
    onQuickConnectPoll: suspend (
        baseUrl: String,
        secret: String,
    ) -> com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome =
        { _, _ -> com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome.Failed },
    onLoadEditServerDefaultsJellyfin: suspend (serverId: String) -> JellyfinEditDefaults =
        { _ -> JellyfinEditDefaults("", quickConnectOriginated = false) },
    // Plex lane. See
    // SettingsServersSection's own param KDoc for each of these.
    onAddServerPlex: suspend (
        baseUrl: String,
        credentials: com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.PlexEnrollCredentials,
        friendlyName: String,
        fallbackAddresses: List<String>,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { _, _, _, _ -> null },
    onEditCredentialsPlex: suspend (
        serverId: String,
        credentials: com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.PlexEnrollCredentials,
        fallbackAddresses: List<String>,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { _, _, _ -> null },
    onPlexPinInitiate: suspend () -> PlexPinInitiation? = { null },
    onPlexPinAwaitApproval: suspend (initiation: PlexPinInitiation) -> String? = { _ -> null },
    onPlexDiscoverGdm: suspend () -> com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome<PlexAddressCandidate> =
        { com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.NoneAnswered },
    /** Jellyfin lane twin of [onPlexDiscoverGdm]. See
     *  [com.voxmachinaaudio.player.ui.screens.settings.SettingsServersSection]'s
     *  own param KDoc. Same stub-default posture as [onPlexDiscoverGdm]. */
    onJellyfinDiscover: suspend () -> com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome<com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryHint> =
        { com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.NoneAnswered },
    onPlexResourcesLookup: suspend (token: String) -> List<PlexAddressCandidate> = { _ -> emptyList() },
    // See SettingsServersSection's
    // own param KDoc.
    onReConfirmPin: suspend (
        serverId: String,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ReConfirmOutcome =
        { _ -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ReConfirmOutcome.OpsFailure },
    onConfirmReConfirmedPin: suspend (serverId: String, spkiSha256: String) -> Unit = { _, _ -> },
    trustChangedServerIds: Set<String> = emptySet(),
    /**
     * Invoked on subsequent silent entries (sanctumUnlocked == true, single tap).
     * Navigates to Sanctum without Veil-welding or welcome dialog.
     */
    onSanctumNavigate: (() -> Unit)? = null,
    /**
     * Invoked at tap-10 success. Carries a [androidx.compose.ui.graphics.ImageBitmap]
     * snapshot of the host view captured the instant before tap-10 fired; the
     * parent uses this as the Veil-Welding facade so the listener sees a frozen
     * Settings page that then splits along the seam. Null facade falls back to
     * MatteBlack panels (e.g. if the View.draw capture failed).
     *
     * Parent responsibility: start the Veil-welding overlay, navigate to Sanctum
     * with `showWelcome=true` so it composes behind the overlay, and clear the
     * facade when the overlay completes.
     *
     * Null callback disables the welcome-path navigation (valid in tests).
     */
    onSanctumNavigateWelcome: ((capturedFacade: androidx.compose.ui.graphics.ImageBitmap?) -> Unit)? = null,
    /**
     * True when the Sanctum has already been unlocked via the 10-tap rite.
     * When true, a single tap on the logo navigates silently to the Sanctum
     * (no fade-pills, no haptic ceremony). When false, each tap increments
     * the counter toward the 10-tap threshold.
     */
    sanctumUnlocked: Boolean = false,
    /**
     * Called at tap 10 with PackageInfo.firstInstallTime so [SanctumWriter]
     * can land the ten-taps gesture row on the `sanctum_events` spine
     * (axis='ui_gesture' value='ten_taps' for Adept of the Ten Taps).
     *
     * The Faithful of the First Watch laurel is evaluated independently at
     * laurel-compute time from `PackageManager.firstInstallTime` (see
     * `SanctumLaurelReducers.kt:214` — the `snapshot.oneShotFirstWatchAtTs`
     * branch); no `sanctum_events` row is written for it at this seam, and
     * the `installTimeMs` argument is currently unused (carried for symmetry
     * with the ten-taps timestamp on the spine).
     */
    onSanctumFirstUnlock: ((installTimeMs: Long) -> Unit)? = null,
    // ---- Hardware Volume Control ----
    /**
     * True when the attached DAC exposes a usable HVC Feature Unit.
     * When false, the HVC section is NOT rendered (no collapsed shell, no header).
     * When true, renders collapsed by default (mirrors DVC section posture).
     * I-HVC-SECTION-CONDITIONAL.
     */
    hvcPresent: Boolean = false,
    /**
     * DAC-reported HVC volume range. When non-null, the HVC slider valueRange is
     * [usableMinDb]..[maxDb]; when null the slider falls back to -60..0 dB
     * (I-NULL-RANGE-CONSERVATIVE).
     */
    hvcVolumeRange: com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange? = null,
    /** Current HVC volume setpoint in dB. Drives the HVC slider. */
    hvcVolumeDb: Float = -20.0f,
    /**
     * Called when the HVC slider is dragged. Writes through [GainControllerSettingsFacade]
     * via SettingsViewModel. Null renders a non-interactive slider.
     * I-SLIDER-ALWAYS-INTERACTIVE: slider is always enabled regardless of DVC state.
     */
    onHvcVolumeDbChanged: ((Float) -> Unit)? = null,
    /**
     * Current per-DAC rocker/panel step granularity multiple N.
     * Drives the "Rocker step size" slider in the HVC section.
     */
    hvcStepN: Int = 1,
    /**
     * Called when the granularity slider commits a new N. Delegates to
     * [SettingsViewModel.setHvcStepN]. Null hides the granularity control.
     */
    onHvcStepNChanged: ((Int) -> Unit)? = null,
    /**
     * Current ReplayGain sink. Shared by DVC-section toggle (DIGITAL) and HVC-section
     * toggle (HARDWARE). Both toggles read this value — sibling-flip is by observation.
     * I-RG-SIBLING-FLIP.
     */
    rgSink: com.voxmachinaaudio.player.engine.gain.RgSink =
        com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL,
    /**
     * Called when either RG toggle is tapped. Writes through [GainControllerSettingsFacade]
     * via SettingsViewModel. Null disables both RG toggles.
     * Single mutator for I-RG-SIBLING-FLIP.
     */
    onRgSinkChanged: ((com.voxmachinaaudio.player.engine.gain.RgSink) -> Unit)? = null,
    /**
     * Current [com.voxmachinaaudio.player.engine.gain.NormalizationSource]
     * selection. Drives the LN toggle's displayed state AND
     * the ReplayGain sections' own read of "is RG the active source."
     */
    normalizationSource: com.voxmachinaaudio.player.engine.gain.NormalizationSource =
        com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN,
    /** Called when the LN toggle is tapped (post-consent, or the consent
     *  dialog's Accept action) — forwards the requested [com.voxmachinaaudio.player.engine.gain.RgSink]
     *  (sink-aware, mirrors [onRgSinkChanged]).
     *  Null hides the LN section entirely. DVC/HVC-only — the Heretical LN
     *  subsection does NOT call this; see [onLoudnessNormalizationHereticalToggle]
     *  (the Heretical route has no sink axis and must never
     *  write [com.voxmachinaaudio.player.engine.gain.RgSink] through this
     *  shared callback). */
    onLoudnessNormalizationToggle: ((com.voxmachinaaudio.player.engine.gain.RgSink) -> Unit)? = null,
    /** Called when the Heretical LN toggle is tapped — plain `Boolean`, NO
     *  [com.voxmachinaaudio.player.engine.gain.RgSink] parameter. The Heretical gain path is
     *  `rgSink`-blind (`HereticalGainResolver` never reads it); routing this
     *  gesture through the shared [onLoudnessNormalizationToggle] callback
     *  would write the global `rgSink` selector and clobber an independently
     *  active RG-on-HARDWARE selection on unrelated policies — a cross-transport
     *  leak. Mirrors [onReplayGainEnabledChanged]'s Heretical wiring exactly
     *  (`MainActivity.kt`'s `onReplayGainEnabledChanged`): the caller applies
     *  only the resulting `normalizationSource`, never a sink. Null hides the
     *  Heretical LN subsection entirely. */
    onLoudnessNormalizationHereticalToggle: ((Boolean) -> Unit)? = null,
    /** §6.7 one-time consent-dialog gate. */
    lnConsentAcknowledged: Boolean = false,
    /** §6.7 consent dialog Accept action — persists consent + enables
     *  acquisition in one atomic write. */
    onLnConsentAccept: (() -> Unit)? = null,
    /** §9.1 acquisition-enabled state — feeds the coverage witness text. */
    lnAcquisitionEnabled: Boolean = false,
    /** §6.7/§9.2 measured-coverage percentage (0-100), or null if unknown. */
    lnMeasuredCoveragePercent: Int? = null,
    /** §6.7 "invited full-speed scan" one-tap entry — null hides the CTA. */
    onLnInviteFullSpeedScan: (() -> Unit)? = null,
    /**
     * HVC balance: left-channel per-channel attenuation in dB (0 to -24).
     * Only surfaced when [hvcPresent] and [hvcCapabilitySupportsHardwareBalance].
     */
    hvcBalanceLeftDb: Float = 0f,
    /**
     * HVC balance: right-channel per-channel attenuation in dB (0 to -24).
     * Only surfaced when [hvcPresent] and [hvcCapabilitySupportsHardwareBalance].
     */
    hvcBalanceRightDb: Float = 0f,
    /**
     * Called when HVC balance sliders are dragged. Null hides balance sliders entirely.
     * Only rendered when per-channel topology supports hardware balance.
     */
    onHvcBalanceChanged: ((leftDb: Float, rightDb: Float) -> Unit)? = null,
    /**
     * True when the HVC Feature Unit supports per-channel volume control (topology supports
     * hardware balance). When false, balance sliders are not rendered in the HVC section.
     * Per §Per-DAC Cleanliness Matrix: per-channel topology = HVC_CAPABLE_PER_CHANNEL or
     * HVC_CAPABLE_BOTH.
     */
    hvcCapabilitySupportsHardwareBalance: Boolean = false,
    // ---- Heretical route picker ----
    /**
     * Live list of qualifying Bluetooth audio output devices.
     * Rendered as a radio-picker under the HERETICAL PolicyOption.
     * The picker is always shown under HERETICAL (Speaker row is always first);
     * an empty list renders only the Speaker entry.
     *
     * [StateFlow] param (nullable outer — null when the
     * ViewModel source [PlaybackViewModel.hereticalBtRoutes] is not yet wired); collected
     * INSIDE [OutputDevicePicker], joining the existing collection block.
     * The `?: emptyList()` default migrates into the consumer-local collection.
     */
    hereticalRoutes: StateFlow<List<com.voxmachinaaudio.player.bt.BtRoute>>? = null,
    /**
     * Current route selection. Drives the picker highlight:
     * - [HereticalRouteSelection.BuiltInSpeaker] → Speaker row highlighted.
     * - [HereticalRouteSelection.Bt] → matching BT row highlighted.
     * - [HereticalRouteSelection.UsbShared] → matching USB row highlighted.
     * - [HereticalRouteSelection.WiredHeadset] → Wired Headset row highlighted.
     * Missing/cold-start state is [HereticalRouteSelection.BuiltInSpeaker]; a connected device
     * is selected only by an explicit user tap, or, under HERETICAL, by the service on its
     * arrival.
     */
    // A StateFlow, NOT a resolved value. Collecting the
    // selection at the screen top and threading the value through this (non-skippable)
    // composable recomposed the ENTIRE screen on every route tap — the whole-screen flash,
    // present even when idle. The StateFlow is collected locally in [OutputDevicePicker], so a
    // tap recomposes only the picker subtree. Default kept so previews/tests may omit it.
    hereticalRouteSelectionFlow: StateFlow<HereticalRouteSelection> = MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
    /**
     * Called when the user taps a BT route row. Triggers [PlaybackViewModel.selectHereticalRoute]
     * which saves the preference and performs a mini-flip if heretical is active.
     */
    onHereticalRouteSelected: ((productName: String, profile: com.voxmachinaaudio.player.bt.BtProfile) -> Unit)? = null,
    /**
     * Called when the user taps the "Speaker (phone)" row. Persists the concrete
     * [HereticalRouteSelection.BuiltInSpeaker] route and triggers a mini-flip if heretical
     * is active. // V.6-field-fix A2
     */
    onHereticalSpeakerSelected: (() -> Unit)? = null, // V.6-field-fix A2
    /**
     * Live list of USB audio output devices available via the Android shared mixer.
     * Rendered as selectable rows after the BT rows in the HERETICAL output picker.
     * An empty list renders no USB rows (no USB DAC connected). Admission:
     * [AudioDeviceInfo.TYPE_USB_DEVICE] and [AudioDeviceInfo.TYPE_USB_HEADSET].
     *
     * [StateFlow] param (nullable outer — null when the
     * ViewModel source is not yet wired, matching [PlaybackViewModel.hereticalUsbRoutes]
     * nullability); collected INSIDE [OutputDevicePicker], joining the existing
     * collection block. The `?: emptyList()` null-coalescing default (applied when the outer
     * StateFlow reference is null) migrates into the consumer-local collection.
     */
    hereticalUsbRoutes: StateFlow<List<HereticalUsbRoute>>? = null,
    /**
     * Called when the user taps a USB route row. Triggers
     * [PlaybackViewModel.selectHereticalUsbRoute] which saves the preference and performs
     * a mini-flip if heretical is active.
     */
    onHereticalUsbSelected: ((productName: String, deviceId: Int) -> Unit)? = null,
    /**
     * True when at least one analog wired headphone output (TYPE_WIRED_HEADPHONES /
     * TYPE_WIRED_HEADSET) is currently connected. The wired picker row is rendered only when
     * this is true — it disappears when the jack is unplugged.
     *
     * Delegates to [BtRouteRepository.wiredConnected]; driven by the same [AudioDeviceCallback]
     * as [hereticalRoutes] and [hereticalUsbRoutes].
     *
     * [StateFlow] param (nullable outer — null when the
     * ViewModel source is not yet wired, matching [PlaybackViewModel.wiredConnected]
     * nullability); collected INSIDE [OutputDevicePicker], joining the existing
     * collection block. The `?: false` null-coalescing default (applied when the outer
     * StateFlow reference is null) migrates into the consumer-local collection.
     */
    wiredConnected: StateFlow<Boolean>? = null,
    /**
     * Called when the user taps the "Wired Headphones" row. Triggers
     * [PlaybackViewModel.selectHereticalWiredRoute] which persists the wired sentinel and
     * performs a mini-flip if heretical or penitent is active.
     *
     * Null disables the row tap (greyed row, no selection possible).
     * Non-null enables the tap and triggers route selection.
     */
    onHereticalWiredSelected: (() -> Unit)? = null,
    /**
     * FIX C: true when the heretical route picker is settled (hereticalState != Preparing).
     * Greys the picker rows while false (during mini-flip re-open or cold-start initial play).
     * Replaces the retired miniFlipInProgress latch — sense is inverted: settled=true means
     * enabled, settled=false means greys (was: miniFlipInProgress=true means grey).
     */
    // StateFlow, collected in [OutputDevicePicker] (see
    // [hereticalRouteSelectionFlow]). Confines the mini-flip settle-bounce recomposition to
    // the picker rather than the whole screen.
    hereticalRouteSettledFlow: StateFlow<Boolean> = MutableStateFlow(true),
    /**
     * The MODULATED_DSD creed's published inputs (stored rate, the
     * Engine-held cap, the witnessed DAC profile), collected locally at the picker like the heretical
     * route flows above; null = no Engine bound (the creed's row greys).
     */
    modulatedInputs: StateFlow<ModulatedRateInputs>? = null,
    /** The creed's rate SELECTION door (the dropdown); null disables the dropdown. */
    onModulatedRateSelected: ((com.voxmachinaaudio.player.audio.dsd.DsdRate) -> Unit)? = null,
    wideTargetInputs: StateFlow<WideTargetInputs>? = null,
    onWideTargetSelected: ((com.voxmachinaaudio.player.common.WideOutputTargetState) -> Unit)? = null,
    /** The stored crossfade lengths (whole seconds; 0 = Seamless) and their commit doors. */
    transitionSeconds: Int = 0,
    skipSeconds: Int = 0,
    onTransitionSecondsChange: (Int) -> Unit = {},
    onSkipSecondsChange: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showRescanConfirmation by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    val voxDims = LocalVoxDimensions.current
    // The one lock base: the policy the playing session was built under (the witness, [sessionPolicy]) while the USB
    // pipeline is active, else null (the live selection stands in). Read by the FIDELITY PATHS heading and by the DVC
    // switch's lockout. It is null with no render (the cold build), where the live selection stands in too.
    val lockSessionPolicy = sessionPolicy.takeIf { usbPipelineActive }

    Box(modifier = modifier.fillMaxSize()) {
    if (voxDims.orientation == VoxOrientation.Landscape) {
        // ---- Landscape two-pane split ----
        // Thematic split: LEFT = fidelity chain
        // (FIDELITY PATHS + OUTPUT + Advanced Diagnostics/Artificer's Annex — the
        // transport-tuning + runtime-truth tools group with the fidelity
        // chain, matching portrait's Output→AdvancedTools adjacency); RIGHT =
        // ancillary (LIBRARY, DISPLAY, SCROBBLING, ABOUT — ABOUT terminates
        // the nave on its emblem/version footer). Each pane scrolls
        // independently. The battery advisory is the only content that
        // precedes every section in portrait and belongs to neither
        // thematic pane — it spans full width above both panes here,
        // mirroring the DSP host-chrome-above-the-branch idiom
        // (`DspScreen`'s header/pill row sit above its per-sub-tab pane
        // branches; Settings has no such shared chrome of its own, so the
        // battery banner is the closest analog and takes its place).
        Column(modifier = Modifier.fillMaxSize()) {
            // Parity constraint: no bottom inset here — the banner's own
            // internal 16.dp bottom padding is the only gap to the panes below, matching
            // portrait's banner-to-first-section spacing exactly (a `vertical` padding would
            // stack spacerMd on top of that internal padding and double the gap).
            BatteryAdvisoryBanner(
                isBatteryOptimized = isBatteryOptimized,
                onRequestBatteryExemption = onRequestBatteryExemption,
                modifier = Modifier.padding(start = voxDims.horizontalPadding, end = voxDims.horizontalPadding, top = voxDims.spacerMd),
            )
            TwoPaneHost(
                spec = TwoPaneSpecs.Settings,
                modifier = Modifier.weight(1f),
                left = {
                    val paneDims = LocalVoxDimensions.current
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = paneDims.horizontalPadding, vertical = paneDims.spacerMd),
                    ) {
                        SettingsPlaybackSection(
                            currentPolicy = currentPolicy,
                            onPolicyChanged = onPolicyChanged,
                            policyChangeEnabled = policyChangeEnabled,
                            hereticalRoutes = hereticalRoutes,
                            hereticalUsbRoutes = hereticalUsbRoutes,
                            hereticalRouteSelectionFlow = hereticalRouteSelectionFlow,
                            onHereticalRouteSelected = onHereticalRouteSelected,
                            onHereticalSpeakerSelected = onHereticalSpeakerSelected,
                            onHereticalUsbSelected = onHereticalUsbSelected,
                            wiredConnected = wiredConnected,
                            onHereticalWiredSelected = onHereticalWiredSelected,
                            hereticalRouteSettledFlow = hereticalRouteSettledFlow,
                            replayGainEnabled = replayGainEnabled,
                            onReplayGainEnabledChanged = onReplayGainEnabledChanged,
                            replayGainMode = replayGainMode,
                            onReplayGainModeChanged = onReplayGainModeChanged,
                            normalizationSource = normalizationSource,
                            onLoudnessNormalizationHereticalToggle = onLoudnessNormalizationHereticalToggle,
                            lnConsentAcknowledged = lnConsentAcknowledged,
                            onLnConsentAccept = onLnConsentAccept,
                            lnAcquisitionEnabled = lnAcquisitionEnabled,
                            lnMeasuredCoveragePercent = lnMeasuredCoveragePercent,
                            onLnInviteFullSpeedScan = onLnInviteFullSpeedScan,
                            modulatedInputs = modulatedInputs,
                            onModulatedRateSelected = onModulatedRateSelected,
                            wideTargetInputs = wideTargetInputs,
                            onWideTargetSelected = onWideTargetSelected,
                            transitionSeconds = transitionSeconds,
                            skipSeconds = skipSeconds,
                            onTransitionSecondsChange = onTransitionSecondsChange,
                            onSkipSecondsChange = onSkipSecondsChange,
                            isSessionActive = isSessionActive,
                            sessionPolicy = lockSessionPolicy,
                        )

                        SettingsOutputSection(
                            sessionPolicy = lockSessionPolicy,
                            currentPolicy = currentPolicy,
                            device = device,
                            witnessedModels = witnessedModels,
                            onWitnessTap = onWitnessTap,
                            flourishTrigger = flourishTrigger,
                            autoPlayOnConnect = autoPlayOnConnect,
                            onAutoPlayChanged = onAutoPlayChanged,
                            hvcPresent = hvcPresent,
                            hvcVolumeRange = hvcVolumeRange,
                            hvcVolumeDb = hvcVolumeDb,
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
                            hvcCapabilitySupportsHardwareBalance = hvcCapabilitySupportsHardwareBalance,
                            normalizationSource = normalizationSource,
                            onLoudnessNormalizationToggle = onLoudnessNormalizationToggle,
                            lnConsentAcknowledged = lnConsentAcknowledged,
                            onLnConsentAccept = onLnConsentAccept,
                            lnAcquisitionEnabled = lnAcquisitionEnabled,
                            lnMeasuredCoveragePercent = lnMeasuredCoveragePercent,
                            onLnInviteFullSpeedScan = onLnInviteFullSpeedScan,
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
                        )

                        // Advanced Tools group with the fidelity chain,
                        // directly under Output (matches portrait).
                        SettingsAdvancedToolsSection(
                            onAdvancedDiagnosticsTap = onAdvancedDiagnosticsTap,
                            onArtificersAnnexTap = onArtificersAnnexTap,
                        )
                    }
                },
                right = {
                    val paneDims = LocalVoxDimensions.current
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = paneDims.horizontalPadding, vertical = paneDims.spacerMd),
                    ) {
                        SettingsLibrarySection(
                            onRefreshLibrary = onRefreshLibrary,
                            isRefreshEnabled = isRefreshEnabled,
                            rescanRowVisible = onRescanLibrary != null,
                            onRescanRowTap = { showRescanConfirmation = true },
                            isRescanEnabled = isRescanEnabled,
                            onLibraryManagementTap = onLibraryManagementTap,
                        )

                        SettingsDisplaySection(
                            keepScreenOn = keepScreenOn,
                            onKeepScreenOnChanged = onKeepScreenOnChanged,
                            playerVisualizer = playerVisualizer,
                            onPlayerVisualizerChanged = onPlayerVisualizerChanged,
                            onTextContrastTap = onTextContrastTap,
                        )

                        SettingsScrobblingSection(
                            scrobblingState = scrobblingState,
                            onLastFmConnectClick = onLastFmConnectClick,
                            onLastFmSignOut = onLastFmSignOut,
                            onLastFmToggle = onLastFmToggle,
                            onListenBrainzValidate = onListenBrainzValidate,
                            onListenBrainzSignOut = onListenBrainzSignOut,
                            onListenBrainzToggle = onListenBrainzToggle,
                            lastFmError = lastFmError,
                            listenBrainzError = listenBrainzError,
                        )

                        com.voxmachinaaudio.player.ui.screens.settings.SettingsServersSection(
                            servers = servers,
                            onAddServer = onAddServer,
                            onEditCredentials = onEditServerCredentials,
                            onAddServerJellyfin = onAddServerJellyfin,
                            onEditCredentialsJellyfin = onEditServerCredentialsJellyfin,
                            onQuickConnectInitiate = onQuickConnectInitiate,
                            onQuickConnectPoll = onQuickConnectPoll,
                            onUnenroll = onUnenrollServer,
                            onLoadEditDefaults = onLoadEditServerDefaults,
                            onLoadEditDefaultsJellyfin = onLoadEditServerDefaultsJellyfin,
                            onAddServerPlex = onAddServerPlex,
                            onEditCredentialsPlex = onEditCredentialsPlex,
                            onPlexPinInitiate = onPlexPinInitiate,
                            onPlexPinAwaitApproval = onPlexPinAwaitApproval,
                            onPlexDiscoverGdm = onPlexDiscoverGdm,
                            onJellyfinDiscover = onJellyfinDiscover,
                            onPlexResourcesLookup = onPlexResourcesLookup,
                            onReConfirmPin = onReConfirmPin,
                            onConfirmReConfirmedPin = onConfirmReConfirmedPin,
                            trustChangedServerIds = trustChangedServerIds,
                        )

                        SettingsAboutSection(
                            onCodexTap = onCodexTap,
                            onHeretikaTap = onHeretikaTap,
                            onLegalTap = onLegalTap,
                            onForgeConnectTap = onForgeConnectTap,
                            sanctumUnlocked = sanctumUnlocked,
                            onSanctumNavigate = onSanctumNavigate,
                            onSanctumNavigateWelcome = onSanctumNavigateWelcome,
                            onSanctumFirstUnlock = onSanctumFirstUnlock,
                        )
                    }
                },
            )
        }
    } else {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd),
    ) {
        BatteryAdvisoryBanner(
            isBatteryOptimized = isBatteryOptimized,
            onRequestBatteryExemption = onRequestBatteryExemption,
        )

        SettingsPlaybackSection(
            currentPolicy = currentPolicy,
            onPolicyChanged = onPolicyChanged,
            policyChangeEnabled = policyChangeEnabled,
            hereticalRoutes = hereticalRoutes,
            hereticalUsbRoutes = hereticalUsbRoutes,
            hereticalRouteSelectionFlow = hereticalRouteSelectionFlow,
            onHereticalRouteSelected = onHereticalRouteSelected,
            onHereticalSpeakerSelected = onHereticalSpeakerSelected,
            onHereticalUsbSelected = onHereticalUsbSelected,
            wiredConnected = wiredConnected,
            onHereticalWiredSelected = onHereticalWiredSelected,
            hereticalRouteSettledFlow = hereticalRouteSettledFlow,
            replayGainEnabled = replayGainEnabled,
            onReplayGainEnabledChanged = onReplayGainEnabledChanged,
            replayGainMode = replayGainMode,
            onReplayGainModeChanged = onReplayGainModeChanged,
            normalizationSource = normalizationSource,
            onLoudnessNormalizationHereticalToggle = onLoudnessNormalizationHereticalToggle,
            lnConsentAcknowledged = lnConsentAcknowledged,
            onLnConsentAccept = onLnConsentAccept,
            lnAcquisitionEnabled = lnAcquisitionEnabled,
            lnMeasuredCoveragePercent = lnMeasuredCoveragePercent,
            onLnInviteFullSpeedScan = onLnInviteFullSpeedScan,
            modulatedInputs = modulatedInputs,
            onModulatedRateSelected = onModulatedRateSelected,
            wideTargetInputs = wideTargetInputs,
            onWideTargetSelected = onWideTargetSelected,
            transitionSeconds = transitionSeconds,
            skipSeconds = skipSeconds,
            onTransitionSecondsChange = onTransitionSecondsChange,
            onSkipSecondsChange = onSkipSecondsChange,
            isSessionActive = isSessionActive,
            sessionPolicy = lockSessionPolicy,
        )

        SettingsOutputSection(
            sessionPolicy = lockSessionPolicy,
            currentPolicy = currentPolicy,
            device = device,
            witnessedModels = witnessedModels,
            onWitnessTap = onWitnessTap,
            flourishTrigger = flourishTrigger,
            autoPlayOnConnect = autoPlayOnConnect,
            onAutoPlayChanged = onAutoPlayChanged,
            hvcPresent = hvcPresent,
            hvcVolumeRange = hvcVolumeRange,
            hvcVolumeDb = hvcVolumeDb,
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
            hvcCapabilitySupportsHardwareBalance = hvcCapabilitySupportsHardwareBalance,
            normalizationSource = normalizationSource,
            onLoudnessNormalizationToggle = onLoudnessNormalizationToggle,
            lnConsentAcknowledged = lnConsentAcknowledged,
            onLnConsentAccept = onLnConsentAccept,
            lnAcquisitionEnabled = lnAcquisitionEnabled,
            lnMeasuredCoveragePercent = lnMeasuredCoveragePercent,
            onLnInviteFullSpeedScan = onLnInviteFullSpeedScan,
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
        )

        SettingsAdvancedToolsSection(
            onAdvancedDiagnosticsTap = onAdvancedDiagnosticsTap,
            onArtificersAnnexTap = onArtificersAnnexTap,
        )

        SettingsLibrarySection(
            onRefreshLibrary = onRefreshLibrary,
            isRefreshEnabled = isRefreshEnabled,
            rescanRowVisible = onRescanLibrary != null,
            onRescanRowTap = { showRescanConfirmation = true },
            isRescanEnabled = isRescanEnabled,
            onLibraryManagementTap = onLibraryManagementTap,
        )

        SettingsDisplaySection(
            keepScreenOn = keepScreenOn,
            onKeepScreenOnChanged = onKeepScreenOnChanged,
            playerVisualizer = playerVisualizer,
            onPlayerVisualizerChanged = onPlayerVisualizerChanged,
            onTextContrastTap = onTextContrastTap,
        )

        SettingsScrobblingSection(
            scrobblingState = scrobblingState,
            onLastFmConnectClick = onLastFmConnectClick,
            onLastFmSignOut = onLastFmSignOut,
            onLastFmToggle = onLastFmToggle,
            onListenBrainzValidate = onListenBrainzValidate,
            onListenBrainzSignOut = onListenBrainzSignOut,
            onListenBrainzToggle = onListenBrainzToggle,
            lastFmError = lastFmError,
            listenBrainzError = listenBrainzError,
        )

        com.voxmachinaaudio.player.ui.screens.settings.SettingsServersSection(
            servers = servers,
            onAddServer = onAddServer,
            onEditCredentials = onEditServerCredentials,
            onAddServerJellyfin = onAddServerJellyfin,
            onEditCredentialsJellyfin = onEditServerCredentialsJellyfin,
            onQuickConnectInitiate = onQuickConnectInitiate,
            onQuickConnectPoll = onQuickConnectPoll,
            onUnenroll = onUnenrollServer,
            onLoadEditDefaults = onLoadEditServerDefaults,
            onLoadEditDefaultsJellyfin = onLoadEditServerDefaultsJellyfin,
            onAddServerPlex = onAddServerPlex,
            onEditCredentialsPlex = onEditCredentialsPlex,
            onPlexPinInitiate = onPlexPinInitiate,
            onPlexPinAwaitApproval = onPlexPinAwaitApproval,
            onPlexDiscoverGdm = onPlexDiscoverGdm,
            onJellyfinDiscover = onJellyfinDiscover,
            onPlexResourcesLookup = onPlexResourcesLookup,
            onReConfirmPin = onReConfirmPin,
            onConfirmReConfirmedPin = onConfirmReConfirmedPin,
            trustChangedServerIds = trustChangedServerIds,
        )

        SettingsAboutSection(
            onCodexTap = onCodexTap,
            onHeretikaTap = onHeretikaTap,
            onLegalTap = onLegalTap,
            onForgeConnectTap = onForgeConnectTap,
            sanctumUnlocked = sanctumUnlocked,
            onSanctumNavigate = onSanctumNavigate,
            onSanctumNavigateWelcome = onSanctumNavigateWelcome,
            onSanctumFirstUnlock = onSanctumFirstUnlock,
        )

    } // end Column
    } // end portrait/landscape if-else

    } // end outer Box

    // Rescan confirmation dialog — outside the Box; dialogs float above all layers.
    if (showRescanConfirmation) {
        AlertDialog(
            onDismissRequest = { showRescanConfirmation = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Rescan Library") },
            text = {
                Text(
                    "Reconsecrate the archives and re-extract all sacred imagery. Continue?",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                // Dismiss-before-invoke ordering (dialog mutual-exclusion discipline):
                // the confirmation dialog MUST be dismissed (showRescanConfirmation = false)
                // BEFORE onRescanLibrary is invoked. Reverse order would render the
                // permission gate dialog while the confirmation is still visible — overlap
                // forbidden by the single-dialog-visible invariant.
                TextButton(onClick = {
                    showRescanConfirmation = false
                    onRescanLibrary?.invoke()
                }) {
                    Text("Rescan", color = WarmWhiteAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRescanConfirmation = false }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }
}

/**
 * ---- BATTERY ADVISORY ----
 * Glowing tappable banner — disappears once the app is exempted.
 *
 * Extracted verbatim (zero rendering change) so
 * both the portrait single-column body and the landscape two-pane body
 * (neither of which "owns" this banner thematically — it is not part of
 * either the fidelity chain or the ancillary group) can render the identical
 * banner from one call site apiece.
 */
@Composable
private fun BatteryAdvisoryBanner(
    isBatteryOptimized: Boolean,
    onRequestBatteryExemption: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (isBatteryOptimized && onRequestBatteryExemption != null) {
        val glowTransition = rememberInfiniteTransition(label = "batteryGlow")
        val glowAlpha by glowTransition.animateFloat(
            initialValue = 0.3f,
            targetValue = 0.8f,
            animationSpec = infiniteRepeatable(
                animation = tween(2000, easing = EaseInOutCubic),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "batteryGlowAlpha",
        )

        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp)
                .border(
                    width = 1.dp,
                    color = WarmWhiteAccent.copy(alpha = glowAlpha),
                    shape = RoundedCornerShape(8.dp),
                )
                .clickable(onClick = onRequestBatteryExemption)
                // padding(horizontal = 16.dp): interior content padding within the advisory
                // card. Callers already carry their own outer horizontal inset. Not screen-edge structural.
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Column {
                Text(
                    "Battery optimization active",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp,
                    ),
                    color = WarmWhiteAccent.copy(alpha = glowAlpha.coerceAtLeast(0.6f)),
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    "The Engine may be silenced by the system. Tap to grant exemption.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
        }
    }
}

