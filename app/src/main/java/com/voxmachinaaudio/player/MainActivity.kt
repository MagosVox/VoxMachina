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

package com.voxmachinaaudio.player

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
import android.os.Build
import com.voxmachinaaudio.player.BuildConfig
import android.os.Bundle
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.activity.ComponentActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.voxmachinaaudio.player.data.effectiveAlbumArtist
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.matchesArtist
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.engine.dsp.DspApplyDecisions
import com.voxmachinaaudio.player.integrity.ThresholdVerdict
import com.voxmachinaaudio.player.persistence.SilentPetitionStore
import com.voxmachinaaudio.player.petition.SilentPetition
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.service.PlaybackService
import com.voxmachinaaudio.player.service.PlaybackServiceConnection
import com.voxmachinaaudio.player.ui.navigation.NavTab
import com.voxmachinaaudio.player.ui.navigation.Screen
import com.voxmachinaaudio.player.ui.navigation.ShellOverlay
import com.voxmachinaaudio.player.ui.screens.AdvancedDiagnosticsScreen
import com.voxmachinaaudio.player.ui.screens.ArtificersAnnexScreen
import com.voxmachinaaudio.player.audio.diagnostics.declaredFiguresText
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.ui.navigation.TabRouteHandoff
import com.voxmachinaaudio.player.ui.screens.DSP_TAB_BENEDICTION
import com.voxmachinaaudio.player.ui.screens.DspScreen
import com.voxmachinaaudio.player.ui.screens.EqScreen
import com.voxmachinaaudio.player.ui.screens.dsp.ResamplerSubSection
import com.voxmachinaaudio.player.ui.screens.LegalScreen
import com.voxmachinaaudio.player.ui.screens.LibraryManagementScreen
import com.voxmachinaaudio.player.ui.screens.TextContrastScreen
import com.voxmachinaaudio.player.ui.screens.LoudnessManagementScreen
import com.voxmachinaaudio.player.ui.screens.LibraryScreen
import com.voxmachinaaudio.player.ui.screens.LibraryRootsScreen
import com.voxmachinaaudio.player.ui.screens.TracksUiModel
import com.voxmachinaaudio.player.ui.screens.NowPlayingScreen
import com.voxmachinaaudio.player.ui.verse.VerseHarnessFrame
import com.voxmachinaaudio.player.ui.screens.GhostRemoval
import com.voxmachinaaudio.player.ui.screens.derivePlaylistDetail
import com.voxmachinaaudio.player.ui.screens.ghostRemovalOf
import com.voxmachinaaudio.player.ui.screens.PlaylistDetailScreen
import com.voxmachinaaudio.player.ui.screens.PlaylistListScreen
import com.voxmachinaaudio.player.ui.screens.DetailOverflowItem
import com.voxmachinaaudio.player.ui.screens.GhostDisplayInfo
import com.voxmachinaaudio.player.ui.screens.RootedCreateDialog
import com.voxmachinaaudio.player.ui.screens.RootedFlowState
import com.voxmachinaaudio.player.ui.screens.RootedFolderPickerScreen
import com.voxmachinaaudio.player.ui.screens.rememberRootedFlowState
import com.voxmachinaaudio.player.data.rooted.RootedDisplayPath
import com.voxmachinaaudio.player.data.rooted.RootedDisplayState
import com.voxmachinaaudio.player.data.rooted.PendingOrder
import com.voxmachinaaudio.player.data.rooted.RootedOrderSettle
import com.voxmachinaaudio.player.ui.viewmodel.RootedExport
import com.voxmachinaaudio.player.data.rooted.RootedPickerModel
import com.voxmachinaaudio.player.data.rooted.RootedRoute
import com.voxmachinaaudio.player.data.rooted.RootedRouteResolution
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import com.voxmachinaaudio.player.data.rooted.RootedScrollViews
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts
import com.voxmachinaaudio.player.data.FacetCounts
import com.voxmachinaaudio.player.data.enrichment.review.withCandidateSelection
import com.voxmachinaaudio.player.data.enrichment.discogs.withCandidateSelection as discogsWithCandidateSelection
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.swallowPresses
import com.voxmachinaaudio.player.ui.components.StoragePermissionGateDialog
import com.voxmachinaaudio.player.ui.components.TransferSummaryDialog
import com.voxmachinaaudio.player.ui.screens.AlbumDetailScreen
import com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseRoute
import com.voxmachinaaudio.player.network.discovery.ScanStatus
import com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator
import com.voxmachinaaudio.player.ui.screens.ArtistDetailScreen
import com.voxmachinaaudio.player.ui.screens.CodexScreen
import com.voxmachinaaudio.player.ui.screens.ForgeConnectScreen
import com.voxmachinaaudio.player.ui.screens.LicensesScreen
import com.voxmachinaaudio.player.ui.screens.PermissionsScreen
import com.voxmachinaaudio.player.ui.screens.PrivacyPolicyScreen
import com.voxmachinaaudio.player.ui.screens.SettingsScreen
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.textContrastColorsFor
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.ui.viewmodel.ExportSelection
import com.voxmachinaaudio.player.ui.viewmodel.ImportSummaryModel
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import com.voxmachinaaudio.player.ui.viewmodel.TransferKind
import com.voxmachinaaudio.player.ui.viewmodel.TransferState
import com.voxmachinaaudio.player.ui.viewmodel.TransferSummary
import com.voxmachinaaudio.player.ui.viewmodel.TransferSummaryTexts
import com.voxmachinaaudio.player.engine.coordinator.ProfileState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars

/**
 * The shell's two composition keys, named so a test can pin them.
 * Law: a composition key above saveable state must hash by value, never by identity — every
 * `rememberSaveable` beneath files under the compound key hash, which must be the same in the
 * process that saved it and the process that restores it.
 */
internal fun shellOverlayContentKey(overlay: ShellOverlay): String = overlay::class.java.name

/** See [shellOverlayContentKey]. `Enum.hashCode()` is identity; [NavTab.name] hashes by value. */
internal fun tabStateKey(tab: NavTab): String = tab.name

/**
 * Main activity — NavHost + bottom navigation bar.
 *
 * Service owns the engine. Both ViewModels bind on engine availability.
 * BroadcastReceivers (permission, detach) live in the service.
 *
 * Path T per-tab NavController architecture.
 * NowPlaying / Dsp live as shellOverlay state branches; Library / Settings / Playlists
 * each own a per-tab NavController.
 */
class MainActivity : ComponentActivity() {

    private var playbackViewModel: PlaybackViewModel? = null

    // The Last.fm OAuth callback (`LastFmAuthHelper.LASTFM_CALLBACK_URI`, from
    // BuildConfig), parsed once; both callback guards below match its scheme and host.
    private val lastFmCallback: Uri by lazy {
        Uri.parse(com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmAuthHelper.LASTFM_CALLBACK_URI)
    }

    // Bridge field
    // between the Veil-Welding `DisposableEffect` (Compose-side, keyed on
    // `veilWeldingActive`) and `applyOrientationGate` (an Activity method, so it
    // cannot read Compose state directly). Both writers run exclusively on the UI
    // (main) thread — the DisposableEffect body, its onDispose, and
    // onConfigurationChanged/onCreate are all main-thread callbacks — so a plain
    // `var` is correct; no `@Volatile`/synchronization needed. See the pin's
    // "CAREFUL" comment block at the DisposableEffect(veilWeldingActive) site for
    // the full hazard this guards against. `internal` + `@VisibleForTesting` so
    // `MainActivityOrientationGateRobolectricTest` can drive the guard directly
    // without running a full 10.15s
    // Veil-Welding ceremony; production call sites still treat it as pin-owned
    // state, only written by the DisposableEffect(veilWeldingActive) pin/release
    // pair.
    @VisibleForTesting
    internal var weldOrientationPinActive = false

    // bridge
    // field between the Studio's `DisposableEffect(studioOpen)` (Compose-side)
    // and `applyOrientationGate` (an Activity method, cannot read Compose state
    // directly). Same main-thread-only justification as [weldOrientationPinActive]
    // — a plain `var` is correct, no synchronization needed. Kept as a DISTINCT
    // field rather than reusing `weldOrientationPinActive`: the Studio pin is
    // long-lived and re-entrant (armed/released every open/close across a
    // session), unlike Veil-Welding's once-per-install 10.15s ceremony — sharing
    // one guard field between the two would let either ceremony release the
    // other's pin out from under it. `internal` + `@VisibleForTesting` mirrors
    // the Veil-Welding field for the same Robolectric-drivability reason.
    @VisibleForTesting
    internal var studioOrientationPinActive = false

    // SettingsViewModel for HVC section state.
    private var settingsViewModel: com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel? = null

    /**
     * Compose-observable mirror of [PlaybackServiceConnection.service]. Used to key
     * Compose `LaunchedEffect` blocks that need to react when the service binds
     * (e.g., subscribing to engine flows). The raw `serviceConnection.service` is a
     * plain `var` and is NOT observable by Compose — a `LaunchedEffect(Unit)` that
     * reaches through `serviceConnection.service?.engine?.someFlow?.collect { ... }`
     * silently does nothing if the service hasn't bound by first composition.
     *
     * Set in the [PlaybackServiceConnection] onServiceAvailable callback (below).
     * Cleared in [onDestroy].
     */
    internal var boundService by androidx.compose.runtime.mutableStateOf<PlaybackService?>(null)

    private val serviceConnection = PlaybackServiceConnection { service ->
        boundService = service
        playbackViewModel?.bindService(service, this@MainActivity)
        // bind the Application-scoped network
        // coordinator alongside the engine bind so both surfaces arrive together.
        networkSourceCoordinator?.let { coordinator ->
            playbackViewModel?.bindNetworkCoordinator(coordinator)
        }
        // Bind SettingsViewModel once service is available.
        settingsViewModel?.let { svm ->
            val store = com.voxmachinaaudio.player.persistence.PlaybackStateStore(applicationContext)
            svm.bindService(service, store)
        }
    }

    // ---- Last.fm auth state ----
    // Activity-level Compose state for Last.fm auth so onNewIntent can update it
    // without DI infrastructure. These three fields are hoisted out of SettingsRoute
    // so the callback path can write them directly; SettingsRoute reads them via
    // the Activity reference captured in its enclosing setContent lambda.
    internal var lastFmAuthenticated by androidx.compose.runtime.mutableStateOf(false)
    internal var lastFmUsername by androidx.compose.runtime.mutableStateOf<String?>(null)
    internal var lastFmError by androidx.compose.runtime.mutableStateOf<String?>(null)

    /**
     * Reference to the Application-scoped [NetworkSourceCoordinator].
     * Retrieved from [VoxMachinaApplication] (the Application subclass) once at activity create.
     * Bound to each ViewModel instance via [PlaybackViewModel.bindNetworkCoordinator]
     */
    private var networkSourceCoordinator: NetworkSourceCoordinator? = null

    // ---- widget-origin navigation bridge ----
    // Bridge for widget-origin navigation Intents (art tap → NowPlaying, empty play → Library).
    // Compose-side LaunchedEffect consumes the signal and clears it after applying.
    // shellOverlay/currentTab are Compose-local rememberSaveable
    // declarations — direct write from Activity not possible. MutableStateFlow bridge is the solution.
    private val widgetDestSignal = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /**
     * Deferred service action signal — populated when WidgetActionReceiver routes through
     * MainActivity because the platform refused a direct FGS start (API 31+ dead-service
     * fallback). The activity, once foreground, re-dispatches the originally-requested
     * service action so the user's tap is honored end-to-end.
     */
    private val deferredServiceActionSignal = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    private fun captureWidgetDest(intent: Intent?) {
        intent?.getStringExtra("vox.widget.dest")?.let { widgetDestSignal.value = it }
        intent?.getStringExtra(com.voxmachinaaudio.player.widget.WidgetActionReceiver.EXTRA_DEFERRED_SERVICE_ACTION)?.let {
            deferredServiceActionSignal.value = it
        }
    }

    /**
     * The font-scale pin (Geometric Canon, `registry.L8`): "Font size stays the way it
     * is." The Activity's own `Configuration` is overridden with `fontScale = 1f` before any
     * resource is read, so `resources.configuration.fontScale` — and with it every window
     * this Activity opens — reports 1.0 whatever the OS "Font size" setting. Compose derives
     * each window's `LocalDensity` from that window's context (`AndroidComposeView` →
     * `Density(context)`), and a Compose `Dialog` or `Popup` is its OWN window on its own
     * `AndroidComposeView`: a `CompositionLocalProvider` at the theme root stops at the
     * window boundary (device-witnessed: the EQ numpad's Dialog scaled at OS 2.0
     * beneath a theme-root pin). The context is the one root every window
     * shares, so the pin lives here. Only `fontScale` is set: an otherwise-unset
     * `Configuration` inherits every other field from the base and keeps following its
     * changes (rotation, size, posture), and `fontScale` is not in the manifest's
     * `configChanges`, so an OS font-size change recreates the Activity and this override is
     * applied afresh. The override is defined once, in [FontScalePin], which also wraps the
     * application context at the two toast sites that outlive the Activity. Pinned on-device
     * by `EngineFontScalePinComposeTest`; source-pinned by `FontScalePinSourceTest`.
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        applyOverrideConfiguration(FontScalePin.overrideConfiguration())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        // capture widget-origin dest early (before setContent).
        captureWidgetDest(intent)

        // Hold splash for the full animation duration (800ms)
        val splashStart = android.os.SystemClock.uptimeMillis()
        splashScreen.setKeepOnScreenCondition {
            android.os.SystemClock.uptimeMillis() - splashStart < 800
        }

        // Smooth fade-out from splash to app content
        splashScreen.setOnExitAnimationListener { splashView ->
            splashView.view.animate()
                .alpha(0f)
                .setDuration(500)
                .setInterpolator(AccelerateDecelerateInterpolator())
                .withEndAction { splashView.remove() }
                .start()
        }

        serviceConnection.bind(this)

        // SNC: retrieve the Application-scoped coordinator (lifetime outlives this Activity).
        networkSourceCoordinator = (application as? VoxMachinaApplication)?.networkModule?.sourceCoordinator

        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
        enableEdgeToEdge()

        // F1 orientation gate, cold-start invocation.
        // onConfigurationChanged (below) handles the posture path for the rest
        // of this Activity's lifetime.
        applyOrientationGate(resources.configuration)

        // Augury scheduler wiring.
        // Layer 1 (daily): scheduleDaily registers the 5am periodic worker under
        // ExistingPeriodicWorkPolicy.UPDATE; repeated calls across config changes / cold
        // launches update the existing registration in place. Layer 2 (chunk boundaries): scheduleNextChunkBoundary
        // anchors the self-chained chunk-boundary worker under ExistingWorkPolicy.REPLACE
        // so a fresh next-boundary delay is computed on every cold launch. Once anchored,
        // the worker self-chains its next enqueue from inside doWork.
        //
        // Both calls live BEFORE the OAuth callback handler so they cannot be delayed by
        // any callback processing; they have no side effects on the activity lifecycle
        // and are cheap when already scheduled (UPDATE and REPLACE each write one registration).
        com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager
            .RediscoverySchedulerInitializer.scheduleDaily(applicationContext)
        com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager
            .RediscoverySchedulerInitializer.scheduleNextChunkBoundary(applicationContext)

        // Cold-start OAuth callback: if the process was killed during the browser
        // step, Android restores the activity via onCreate (not onNewIntent). Inspect
        // getIntent() with the same scheme+host guard so a pending token is not stranded.
        intent?.data?.let { data ->
            if (data.scheme == lastFmCallback.scheme && data.host == lastFmCallback.host) {
                lifecycleScope.launch { handleLastFmCallback() }
            }
        }

        // Cold-start-only consultation of
        // Google Play Integrity (read-and-discard per R7). `savedInstanceState == null`
        // gates configuration-change recreations (rotation, font scale, locale,
        // keyboard attach) so they do NOT re-fire the consultation. `applicationContext`
        // (not `this@MainActivity`) is passed so the Play Services Task chain cannot
        // hold an Activity-context reference past Activity destruction.
        if (savedInstanceState == null) {
            ThresholdVerdict.consult(applicationContext)

            // One-shot startup dedup of
            // previously race-written duplicate axis rows. Cold-start only —
            // configuration-change recreations do NOT re-fire. Idempotent
            // and gated on a versioned SharedPreferences flag inside
            // SanctumWriter.runStartupMaintenance.
            val sanctumPrefs = getSharedPreferences(
                "sanctum_maintenance",
                MODE_PRIVATE,
            )
            com.voxmachinaaudio.player.data.sanctum.SanctumWriter
                .getInstance(applicationContext)
                .runStartupMaintenance(sanctumPrefs)
        }

        // The Engine's whole part is this one line; the
        // evaluation, the latch and the launch live in petition/SilentPetition.kt. Installed
        // on EVERY onCreate (each Activity instance needs its own RESUMED collector); the
        // once-only guard is the process-static latch + the persisted flag, not this site.
        SilentPetition.install(
            activity = this,
            dao = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(applicationContext).sanctumEventDao(),
            store = SilentPetitionStore(applicationContext),
        )

        setContent {
            VoxMachinaSecundusTheme {
                val config = LocalConfiguration.current
                // Orientation
                // MUST come from the OS-authoritative Configuration.orientation field, never
                // from a width>height heuristic — see VoxDimensions.from's orientation KDoc.
                //
                // Landscape is
                // reported ONLY when BOTH `config.smallestScreenWidthDp >= 600` AND
                // `config.orientation == Configuration.ORIENTATION_LANDSCAPE` hold. This
                // structurally enforces the "phones never construct Landscape" doctrine at
                // the consuming seam itself, closing the transient cold-start frame where a
                // landscape-held phone could compose once before the just-set
                // requestedOrientation lands.
                val voxOrientation = voxOrientationFor(
                    smallestScreenWidthDp = config.smallestScreenWidthDp,
                    orientation = config.orientation,
                )
                val voxDims = VoxDimensions.from(config.screenWidthDp, config.screenHeightDp, voxOrientation)
                // The Text Contrast composition local
                // Sourced via the codebase's DataStore→Compose
                // load-path precedent (`collectAsStateWithLifecycle`, mirrored from
                // the ArtificersAnnex `forgeDelay`/`forgeReservoir`/
                // `forgePostSetIfaceDelay`/`forgeSetIfaceRetry`/`forgeForceIfaceReset`
                // collectAsStateWithLifecycle reads in this same file),
                // NOT the synchronous LocalConfiguration shape LocalVoxDimensions/
                // LocalReduceMotion use — the persisted level lives in DataStore,
                // not a sync OS read. The Text Contrast subpage commits through
                // this same store instance (reused by the NavHost destination below),
                // so read and write share one DataStore-backed source of truth.
                val textContrastStore = remember {
                    com.voxmachinaaudio.player.persistence.PlaybackStateStore(this@MainActivity)
                }
                // First-frame hydration:
                // seed the initial value synchronously so a cold launch with a
                // persisted level > 0 does NOT render Standard for one frame then
                // flash to the lifted level — the worst regression for the very
                // cohort it serves. runBlocking is justified: a single
                // DataStore read (~1ms), cold-launch path only, cached by remember —
                // the established seed idiom from PlaybackService.onCreate (digital
                // volume / fidelity policy). The 800ms splash also masks the async
                // settle, but seeding removes the dependency on splash timing.
                // collectAsStateWithLifecycle then takes over live updates from the
                // same Flow (slider commits) with this seed as its initial value.
                val seededTextContrastLevel = remember {
                    kotlinx.coroutines.runBlocking { textContrastStore.textContrastLevel.first() }
                }
                val textContrastLevel by textContrastStore.textContrastLevel
                    .collectAsStateWithLifecycle(initialValue = seededTextContrastLevel)
                // which policy's VOICE the processor lockouts speak in. The
                // activity-scoped PlaybackViewModel (the same instance `playbackVm` resolves to below) holds
                // the distinct-until-changed Boolean, so this root recomposes only when the holder flips.
                val lockVoiceVm: PlaybackViewModel = viewModel()
                val lockedByCreed by lockVoiceVm.processorLockedByCreed.collectAsStateWithLifecycle()
                CompositionLocalProvider(
                    LocalVoxDimensions provides voxDims,
                    LocalTextContrastColors provides textContrastColorsFor(textContrastLevel),
                    com.voxmachinaaudio.player.ui.components.LocalLockedByCreed provides lockedByCreed,
                ) {
                // ── Path T per-tab NavControllers ──
                // Each tab owns its own NavController and back stack. NowPlaying/Dsp are
                // shell overlays (ShellOverlay state), not NavController destinations.
                // Positional keys are NOT stable under insertion; explicit string keys prevent silent SavedStateRegistry slot drift.
                val libraryNavController = key("library_nav") { rememberNavController() }
                val settingsNavController = key("settings_nav") { rememberNavController() }
                val playlistsNavController = key("playlists_nav") { rememberNavController() }

                var currentTab by rememberSaveable { androidx.compose.runtime.mutableStateOf(NavTab.Library) }
                var shellOverlay by rememberSaveable { androidx.compose.runtime.mutableStateOf<ShellOverlay>(ShellOverlay.None) }
                // The DSP pill index lives HERE, beside
                // `shellOverlay`, so it survives the overlay's disposal and Back from the Loudness Measurement link returns to
                // DSP on the BassPrint pill. `dspReturn` is a three-step marker, never more: 0 none, 1 the link was tapped
                // (Loudness Measurement not yet shown), 2 Loudness Measurement is shown on the link's behalf. The destination
                // `TabRouteHandoff` (called below) turns a pop back to the Settings root, while armed, into the DSP overlay.
                var dspTab by rememberSaveable { mutableIntStateOf(0) }
                // Back from the player returns to DSP
                // when DSP held the shell slot as the player opened. Read only while the player shows; rewritten on every
                // entry (in `onShellTap`), so no disarm is needed. Saveable, as `shellOverlay` is.
                var playerOverDsp by rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
                val dspReturnState = rememberSaveable { mutableIntStateOf(0) }
                var dspReturn by dspReturnState
                // A cross-tab navigation waiting for its tab's NavHost (see `goToTabRoute`): the destination tab and route,
                // set together and cleared together. Saveable, so a recreation mid-handoff still completes or drops it.
                val pendingTabState = rememberSaveable { androidx.compose.runtime.mutableStateOf<NavTab?>(null) }
                val pendingRouteState = rememberSaveable { androidx.compose.runtime.mutableStateOf<String?>(null) }
                var pendingTab by pendingTabState
                var pendingRoute by pendingRouteState

                // ── onShellTap — handles NowPlaying/Dsp bottom-nav slots, the widget "now_playing" open and every song tap (onShowNowPlaying); the ONE door into the player ──
                // Declared here, above the widget consumer below, so its "now_playing" open can call it.
                fun onShellTap(overlay: ShellOverlay) {
                    if (overlay == ShellOverlay.NowPlaying && shellOverlay != ShellOverlay.NowPlaying) {
                        playerOverDsp = shellOverlay == ShellOverlay.Dsp
                    }
                    shellOverlay = overlay
                }

                // widget-origin navigation consumer.
                // Reads the MutableStateFlow signal set by captureWidgetDest() in onCreate/onNewIntent.
                // Consumed-and-cleared so the destination routes exactly once per Intent delivery.
                val widgetDest by widgetDestSignal.collectAsStateWithLifecycle()
                LaunchedEffect(widgetDest) {
                    when (widgetDest) {
                        "now_playing" -> {
                            onShellTap(ShellOverlay.NowPlaying)
                            widgetDestSignal.value = null
                        }
                        "library" -> {
                            currentTab = NavTab.Library
                            shellOverlay = ShellOverlay.None
                            widgetDestSignal.value = null
                        }
                        null -> Unit
                    }
                }

                // deferred service action consumer.
                // When the widget tap arrived via the FGS-fallback path (service was dead, platform
                // refused direct startForegroundService from the widget broadcast), the receiver
                // routed through this activity with the originally-mapped service action carried as
                // EXTRA_DEFERRED_SERVICE_ACTION. Now that the activity is foreground, FGS start is
                // permitted unconditionally — dispatch the service action so the user's tap completes.
                val deferredServiceAction by deferredServiceActionSignal.collectAsStateWithLifecycle()
                LaunchedEffect(deferredServiceAction) {
                    val action = deferredServiceAction ?: return@LaunchedEffect
                    val serviceIntent = Intent(
                        this@MainActivity,
                        com.voxmachinaaudio.player.service.PlaybackService::class.java,
                    ).apply { this.action = action }
                    try {
                        androidx.core.content.ContextCompat.startForegroundService(this@MainActivity, serviceIntent)
                    } catch (e: Exception) {
                        android.util.Log.w("MainActivity", "Deferred service action dispatch failed: $action", e)
                    }
                    deferredServiceActionSignal.value = null
                }

                val saveableStateHolder = rememberSaveableStateHolder()

                // Helper: resolve the NavController for a given tab.
                fun navControllerFor(tab: NavTab): androidx.navigation.NavController = when (tab) {
                    NavTab.Library -> libraryNavController
                    NavTab.Settings -> settingsNavController
                    NavTab.Playlists -> playlistsNavController
                }

                // Helper: resolve the root route (NavHost startDestination leaf) for a given tab.
                // Returns the LEAF route, not any graph route. popBackStack(rootRouteFor(tab))
                // targets the NavHost startDestination directly.
                fun rootRouteFor(tab: NavTab): String = when (tab) {
                    NavTab.Library -> Screen.Library.route
                    NavTab.Settings -> Screen.Settings.route
                    NavTab.Playlists -> Screen.Playlists.route
                }

                // ── onTabTap — handles N1 + N2 (Case A never pops, preserving tab depth) ──
                fun onTabTap(tab: NavTab) {
                    // Case A: overlay is active — dismissing overlay IS the action; do not pop.
                    // If user tapped a different tab than the underlying tab, also switch — but
                    // preserve that tab's depth (no pop). N1 depends on this invariant.
                    if (shellOverlay != ShellOverlay.None) {
                        shellOverlay = ShellOverlay.None
                        if (currentTab != tab) currentTab = tab
                        return
                    }
                    // Case B: no overlay — normal tab semantics.
                    if (currentTab == tab) {
                        // N2: double-tap on already-active tab → pop tab to its root. The BassPrint return is disarmed
                        // first: this is the user's same-tab pop, not a Back from Loudness Measurement, and must not reopen DSP.
                        dspReturn = 0
                        navControllerFor(tab).popBackStack(rootRouteFor(tab), inclusive = false)
                    } else {
                        currentTab = tab
                    }
                }

                // ── goToTabRoute — cross-tab navigate-to-specific-destination (Cantor Obscura; the BassPrint link) ──
                // Clears the destination tab to root before pushing. It only SELECTS the tab and records the wish: a tab's
                // NavHost composes only while that tab is current with no overlay, so a controller that was never shown
                // this process (or was recreated under an overlay) has no graph yet, and navigating it throws. The pop and
                // the navigate are done by the handoff effect below, once the tab's NavHost has set its graph.
                fun goToTabRoute(tab: NavTab, route: String) {
                    shellOverlay = ShellOverlay.None
                    currentTab = tab
                    pendingTab = tab
                    pendingRoute = route
                }

                // The pending-route handoff, the BassPrint return leg and its disarm: one extracted composable (see its KDoc),
                // so a test hosts the code this Activity runs.
                TabRouteHandoff(
                    currentTab = currentTab,
                    shellOverlay = shellOverlay,
                    pendingTab = pendingTabState,
                    pendingRoute = pendingRouteState,
                    dspReturn = dspReturnState,
                    controllerFor = { navControllerFor(it) },
                    rootRouteFor = { rootRouteFor(it) },
                    loudnessRoute = Screen.LoudnessManagement.route,
                    onReturnToDsp = { shellOverlay = ShellOverlay.Dsp },
                )
                // The BassPrint note's and dialog's link lands on the Settings root with the return
                // armed at 1 (no Loudness Measurement screen follows). Back, with nothing deeper in the Settings stack, reopens DSP on
                // the BassPrint pill; any deeper navigation or tab change disarms it (`TabRouteHandoff`).
                BackHandler(enabled = dspReturn == 1 && currentTab == NavTab.Settings && shellOverlay == ShellOverlay.None) {
                    dspReturn = 0
                    shellOverlay = ShellOverlay.Dsp
                }

                val playbackVm: PlaybackViewModel = viewModel()
                playbackViewModel = playbackVm
                // The share card is rendered HERE, never by the player screen (which may
                // have left composition), whenever this Activity is resumed (the capture needs a live, drawing window).
                // The craft owner's single pending slot (process-lived since Amendment B, reached through the view
                // model's forwards), taken with one compare-and-set, keeps a render to one at a time.
                LaunchedEffect(playbackVm) {
                    this@MainActivity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        renderPendingShareCards(playbackVm)
                    }
                }
                // Read the remembered playlist chip once, before any detail page can compose; the application
                // context keeps the view-model free of the Activity.
                remember(playbackVm) {
                    playbackVm.seedPlaylistSortMode(
                        com.voxmachinaaudio.player.persistence.PlaybackStateStore(applicationContext),
                    )
                }

                // bind the Application-scoped
                // network coordinator on the creation path too — network browse must
                // not wait for the playback service bind, and VM recreation re-invokes
                // this idempotently (bindNetworkCoordinator cancels the prior collector).
                networkSourceCoordinator?.let { coordinator ->
                    playbackVm.bindNetworkCoordinator(coordinator)
                }

                // SettingsViewModel (HVC section + cross-toggle).
                val settingsVm: com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel = viewModel()
                settingsViewModel = settingsVm

                // activity-scoped WitnessViewModel.
                // Mirrors playbackVm precedent: instantiated at setContent {} level so
                // viewModelScope survives Settings screen dismissal (NavGraph scope would
                // cancel on Settings dismiss, aborting in-flight DataStore writes).
                // WitnessViewModel takes WorkManager via constructor injection for
                // testability; the custom factory wires the production instance.
                val witnessVm: com.voxmachinaaudio.player.ui.viewmodel.WitnessViewModel = viewModel(
                    factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                            com.voxmachinaaudio.player.ui.viewmodel.WitnessViewModel(
                                application = application,
                                workManager = androidx.work.WorkManager.getInstance(applicationContext),
                            ) as T
                    }
                )

                // ── Enrichment wiring ──────────────
                // Enrichment feature DI + cross-tab handler.
                //
                // Constructed at THIS activity-scoped level (mirrors witnessVm
                // immediately above) so viewModelScope, and the rowStates/
                // fieldAcceptState it carries, survive Settings-tab
                // navigation between MetadataArtwork/ReviewQueue/Detail/
                // RecentUpdates — a NavGraph-scoped ViewModel would reset that
                // state on every back-navigation between those screens.
                val enrichmentContext = applicationContext
                val enrichmentPreferenceStore = remember {
                    com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore(
                        enrichmentContext,
                        this@MainActivity.lifecycleScope,
                    )
                }
                // Startup ensure-scheduled
                // — covers a listener who had egress consent ON
                // BEFORE the periodic schedule existed, or across a process
                // restart/app update where the schedule never got registered.
                // ExistingPeriodicWorkPolicy.UPDATE inside schedulePeriodic updates an
                // existing registration in place, so
                // firing it on every cold start is safe. Deliberately does NOT
                // schedule when consent is OFF — default-DENY holds; the
                // one-shot read below runs off the main thread inside a
                // LaunchedEffect, best-effort, matching this store's own one-shot
                // reader shape (EnrichmentPreferenceStore.readEgressConsentEnabledOnce).
                LaunchedEffect(Unit) {
                    if (com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                            .readEgressConsentEnabledOnce(enrichmentContext)
                    ) {
                        com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker
                            .schedulePeriodic(enrichmentContext)
                        // Startup ensure-running,
                        // mirroring the periodic-schedule ensure-registered check
                        // immediately above. Idempotent.
                        com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController
                            .start(enrichmentContext)
                    }
                }
                // The
                // one-time, idempotent startup backlog sweep.
                // Deliberately UNGATED (no egress-consent or local-compute toggle check, unlike the two
                // schedule-ensure effects on either side of it) — the sweep is safe
                // regardless of whether enrichment/egress consent is currently ON
                // (PendingEnrichmentDao.sweepStrandedFingerprintRows's own KDoc: a
                // FINGERPRINT row carries no durable outcome, so deleting it loses
                // nothing even if the listener never re-enables enrichment; the swept
                // song simply re-admits via fingerprintCandidates() whenever fetching
                // next resumes). Placed BEFORE the fingerprint-worker ensure-scheduled
                // effect immediately below, though
                // startup ordering is belt-and-suspenders, not
                // load-bearing — no live decode ever creates a FINGERPRINT
                // row, so a surviving one is always a legacy strand with no in-flight
                // decoder behind it, safe to sweep independent of ordering. Runs off
                // the main thread (a DB write) via Dispatchers.IO — mirrors the
                // "one-shot read below runs off the main thread" idiom the
                // egress-consent effect above documents for its own DataStore read.
                LaunchedEffect(Unit) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(enrichmentContext)
                            .pendingEnrichmentDao()
                            .sweepStrandedFingerprintRows()
                    }
                }
                // Startup ensure-scheduled (
                // ScanWorkClass.ENRICHMENT_FINGERPRINT) — the SAME "covers a listener
                // who had the toggle ON before the schedule existed, or across a
                // process restart" rationale as the egress-consent ensure-scheduled
                // check immediately above, gated on the local-compute toggle (readEnrichmentEnabledOnce)
                // rather than the egress-consent toggle — a distinct toggle, a distinct schedule.
                // ExistingPeriodicWorkPolicy.UPDATE updates an existing registration in place.
                LaunchedEffect(Unit) {
                    if (com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                            .readEnrichmentEnabledOnce(enrichmentContext)
                    ) {
                        com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker
                            .schedulePeriodic(enrichmentContext)
                        // Startup ensure-running,
                        // same idempotent call the egress-consent branch above
                        // also makes.
                        com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController
                            .start(enrichmentContext)
                    }
                }
                // A THIRD startup ensure-scheduled block, alongside the two
                // above (egress-consent / fingerprint-toggle). ContributionWorker
                // has NO persistent scanner loop (ContributionPass is a single
                // bounded pass), so — unlike the EnrichmentAcquisitionController
                // .start() calls the two blocks above also make — this ONLY
                // re-arms the periodic dead-process backstop
                // (ContributionWorker.schedulePeriodic's own KDoc). Gated
                // strictly on the submission-consent flag (default-DENY
                // parity); NO enqueue of a fresh batch on startup — only the
                // already-attested-row drain resumes. The gate + re-arm
                // sequence itself lives in ContributionWorker.rearmPeriodicIfConsented
                // (that function's own KDoc), factored out for direct unit
                // testability.
                LaunchedEffect(Unit) {
                    com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker.rearmPeriodicIfConsented(
                        submissionConsentEnabled = {
                            com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                                .readSubmissionConsentEnabledOnce(enrichmentContext)
                        },
                        schedulePeriodic = {
                            com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker
                                .schedulePeriodic(enrichmentContext)
                        },
                    )
                }
                // Startup ensure-scheduled for the Discogs periodic dead-process
                // backstop, gated on the Discogs egress-consent flag (the same flag
                // the Discogs consent toggle writes). The live Discogs loop is started
                // separately by EnrichmentForegroundResumeKick. Nothing is scheduled
                // when consent is off.
                LaunchedEffect(Unit) {
                    if (com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                            .readDiscogsEgressConsentEnabledOnce(enrichmentContext)
                    ) {
                        com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchWorker
                            .schedulePeriodic(enrichmentContext)
                    }
                }
                val enrichmentReviewVm: com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel = viewModel(
                    factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                            val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(enrichmentContext)
                            // TagWorkerClientAdapter/SafDocumentWritePort/AudioPayloadWitness.Real/
                            // LibraryReReadPort.Real/EnrichmentApplyEncoder.Real — all now REAL
                            // (see EnrichmentReviewViewModel's own class KDoc "Fail-closed pipeline"
                            // section); construction here is this wave's own scope, per that class's
                            // "Integration note (NOT wired here)" carry.
                            val tagWorkerClient = com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient(enrichmentContext)
                            // Dedicated LibrarySyncManager instance for the write-back re-read seam
                            // only — mirrors PlaybackViewModel.bindService's own construction
                            // shape, minus the service-bound mountWitnessCoordinator/runtimeStore
                            // (both optional/null-safe; reReadSingleDocument does not need them —
                            // that method constructs its own SafFilesystemScanner when unset, per its
                            // own KDoc). Deliberately NOT playbackVm.librarySyncManager — that field is
                            // nullable pre-service-bind, and this factory must construct a working VM
                            // even before the service connects.
                            val librarySyncManagerForReRead = com.voxmachinaaudio.player.data.LibrarySyncManager(
                                enrichmentContext,
                                db.songDao(),
                                upgradeStateStore = com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore(enrichmentContext),
                            )
                            val writeBackOrchestrator = com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator(
                                tagWorkerPort = com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerClientAdapter(tagWorkerClient),
                                enrichmentDao = db.enrichmentDao(),
                                loudnessMeasurementDao = db.loudnessMeasurementDao(),
                                documentWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort(enrichmentContext.contentResolver),
                                audioPayloadWitness = com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness.Real(enrichmentContext.contentResolver),
                                libraryReReadPort = com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort.Real(librarySyncManagerForReRead),
                                // MUST be the process-wide
                                // WriteBackLock.shared singleton, not a fresh caller-local instance
                                // (a fresh instance is invisible to LibrarySyncManager's own prune
                                // guard — see that class's own writeBackLock KDoc and
                                // WriteBackLock.shared's own KDoc for the full account).
                                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock.shared,
                                // Durable in-flight-swap marker ledger — see
                                // PendingSwapStore's own class KDoc + TagWriteBackOrchestrator's
                                // step-6 wiring for the full record/clear lifecycle. The SAME
                                // underlying DataStore file SwapMarkerRecoveryGate's own
                                // self-constructed PendingSwapStore reads at startup (DataStore's
                                // preferencesDataStore delegate is a process-wide single-instance-
                                // per-file-name cache, so two independently-constructed instances
                                // pointed at the same Context safely converge).
                                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(enrichmentContext),
                                // Data-safety hardening ("rebind
                                // sibling-collision surfacing") — the real, durable ledger; see
                                // StrandedRebindStore's own class KDoc for the "DataStore, not
                                // Room" rationale.
                                strandedRebindStore = com.voxmachinaaudio.player.data.enrichment.writeback.StrandedRebindStore(enrichmentContext),
                                // [U6] enrichment-generation staleness marker.
                                // Real wiring so the marker this
                                // gate's Discogs re-query staleness check reads actually
                                // fires in production, not just in a construction-site test
                                // fake — see TagWriteBackOrchestrator's own
                                // songEnrichmentGenerationDao KDoc.
                                songEnrichmentGenerationDao = db.songEnrichmentGenerationDao(),
                                // Post-write art re-bake,
                                // relocated to the orchestrator tail (the prior
                                // VM-level hook covered only the
                                // accept path, leaving revertOrchestrator/fieldRevertOrchestrator
                                // below — both constructed over THIS SAME writeBackOrchestrator
                                // instance — re-armed-but-unbaked on revert). The SAME dedicated
                                // `librarySyncManagerForReRead` instance `libraryReReadPort` above
                                // already wraps — never a second, independently-constructed
                                // LibrarySyncManager within this factory.
                                artResolvePort = com.voxmachinaaudio.player.data.enrichment.writeback.ArtResolvePort.Real(librarySyncManagerForReRead),
                            )
                            return com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel(
                                repository = com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository(
                                    db.pendingEnrichmentDao(),
                                    db.reviewProjectionDao(),
                                ),
                                enrichmentDao = db.enrichmentDao(),
                                songDao = db.songDao(),
                                writeBackOrchestrator = writeBackOrchestrator,
                                revertOrchestrator = com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator(
                                    db.enrichmentDao(),
                                    db.songDao(),
                                    writeBackOrchestrator,
                                ),
                                fieldRevertOrchestrator = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator(
                                    db.enrichmentDao(),
                                    db.songDao(),
                                    writeBackOrchestrator,
                                ),
                                applyEncoder = com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder.Real,
                                // AW-N3 art-write arc — real production wiring.
                                // ArtCarrierDetector reuses the SAME tagWorkerClient/
                                // SafDocumentWritePort primitives the tag-write leg
                                // above already uses (no new native/IPC surface).
                                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(
                                    documentWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort(enrichmentContext.contentResolver),
                                    tagWorkerPort = com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerClientAdapter(tagWorkerClient),
                                ),
                                // Connection-pool consistency: the
                                // process-wide shared instance, matching every other
                                // CoverArtArchiveClient call site (rate-limiting is a
                                // process-wide object either way; this is consistency only).
                                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient.shared,
                                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                                    documentWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort(enrichmentContext.contentResolver),
                                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock.shared,
                                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(enrichmentContext),
                                ),
                                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocatorImpl(
                                    context = enrichmentContext,
                                    folderArtFinder = com.voxmachinaaudio.player.data.FolderArtFinder(enrichmentContext),
                                ),
                                // `librarySyncManagerForReRead::resolveTreeUriFor`
                                // (widened private→internal on LibrarySyncManager for this reuse; body
                                // unchanged) is now wired as the resolver's coordinate-fallback leg, so
                                // MediaStore-origin rows (coords, no document-shaped `uri`) resolve
                                // a parent too, not just the SAF-origin cohort.
                                parentDocumentUriFor = com.voxmachinaaudio.player.data.enrichment.writeback.SongDaoParentDocumentUriResolver(
                                    db.songDao(),
                                    librarySyncManagerForReRead::resolveTreeUriFor,
                                )::resolve,
                                // B4 activation gate — the SAME EnrichmentPreferenceStore
                                // instance MetadataArtworkRoute reads/writes below; never a second,
                                // independently-constructed DataStore reader.
                                activation = enrichmentPreferenceStore.egressConsentEnabled,
                                // Data-safety hardening ("do not swap a
                                // file that is currently being played") — playbackVm.currentSong is
                                // THIS activity's own already-constructed, activity-scoped playback
                                // state (see playbackVm's own construction immediately above this
                                // factory); a POINT-IN-TIME `.value` read at dispatch time, never a
                                // collected stream, mirrors this ViewModel's own `clock` shape.
                                activePlaybackSongId = { playbackVm.currentSong.value?.id },
                            ) as T
                        }
                    },
                )

                // ── Discogs apply/review ──
                // Activity-scoped for the same reason enrichmentReviewVm is
                // (immediately above): viewModelScope + its in-memory rowStates
                // must survive Settings-tab navigation between DiscogsSettings
                // and the Discogs review queue. This ViewModel's
                // own writeBackOrchestrator is a SEPARATE Kotlin instance from
                // enrichmentReviewVm's, but both share the SAME underlying
                // `enrichment_records` table (the SAME AppDatabase) and the
                // SAME process-wide WriteBackLock.shared — the invariant is a
                // shared ROW/table, not a shared object identity (mirrors how
                // acoustIdSubmissionVm above is its own instance sharing the
                // SAME `db` without sharing enrichmentReviewVm's objects).
                val discogsReviewVm: com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel = viewModel(
                    factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                            val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(enrichmentContext)
                            val tagWorkerClient = com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient(enrichmentContext)
                            val librarySyncManagerForReRead = com.voxmachinaaudio.player.data.LibrarySyncManager(
                                enrichmentContext,
                                db.songDao(),
                                upgradeStateStore = com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore(enrichmentContext),
                            )
                            val writeBackOrchestrator = com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator(
                                tagWorkerPort = com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerClientAdapter(tagWorkerClient),
                                enrichmentDao = db.enrichmentDao(),
                                loudnessMeasurementDao = db.loudnessMeasurementDao(),
                                documentWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort(enrichmentContext.contentResolver),
                                audioPayloadWitness = com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness.Real(enrichmentContext.contentResolver),
                                libraryReReadPort = com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort.Real(librarySyncManagerForReRead),
                                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock.shared,
                                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(enrichmentContext),
                                strandedRebindStore = com.voxmachinaaudio.player.data.enrichment.writeback.StrandedRebindStore(enrichmentContext),
                                songEnrichmentGenerationDao = db.songEnrichmentGenerationDao(),
                                // Post-write art re-bake,
                                // relocated to the orchestrator tail. This
                                // factory's own `librarySyncManagerForReRead` — never a second,
                                // independently-constructed LibrarySyncManager within this factory.
                                artResolvePort = com.voxmachinaaudio.player.data.enrichment.writeback.ArtResolvePort.Real(librarySyncManagerForReRead),
                            )
                            return com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel(
                                repository = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository(
                                    db.pendingDiscogsEnrichmentDao(),
                                    db.reviewProjectionDao(),
                                ),
                                enrichmentDao = db.enrichmentDao(),
                                songDao = db.songDao(),
                                discogsCandidateDao = db.discogsCandidateDao(),
                                writeBackOrchestrator = writeBackOrchestrator,
                                applyEncoder = com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder.Real,
                                parentDocumentUriFor = com.voxmachinaaudio.player.data.enrichment.writeback.SongDaoParentDocumentUriResolver(
                                    db.songDao(),
                                    librarySyncManagerForReRead::resolveTreeUriFor,
                                )::resolve,
                                // Sibling-parity completion: same provider as the AcoustID
                                // factory immediately above (playbackVm is already in scope
                                // here, activity-scoped for the same reason both review VMs are).
                                activePlaybackSongId = { playbackVm.currentSong.value?.id },
                            ) as T
                        }
                    },
                )

                // ── activation ──────────
                // Activity-scoped for the same reason enrichmentReviewVm is
                // (immediately above): viewModelScope + its in-memory
                // selection/submit state must survive Settings-tab
                // navigation between MetadataArtwork and AcoustIdSubmission.
                // This is the FIRST production construction site of
                // AcoustIdSubmissionClient and the FIRST production caller of
                // PendingEnrichmentDao.submittableFingerprintCandidates:
                // dormancy ends here, at activation.
                val acoustIdSubmissionVm: com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel = viewModel(
                    factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                            val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(enrichmentContext)
                            return com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel(
                                repository = com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionRepository(
                                    dao = db.pendingEnrichmentDao(),
                                ),
                                loadKey = { com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdKeystore.load(enrichmentContext) },
                                storeKey = { key -> com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdKeystore.store(enrichmentContext, key) },
                                clearKey = { com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdKeystore.delete(enrichmentContext) },
                                // Boundary-level
                                // consent backstop, mirroring
                                // EnrichmentFetchWorker.doWork's own
                                // readEgressConsentEnabledOnce re-check for
                                // the sibling egress-consent flag.
                                submissionConsentEnabled = {
                                    com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce(enrichmentContext)
                                },
                                // "Contribute ENQUEUES only". The
                                // Context-free lambda seam production caller.
                                enqueueContribution = {
                                    com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker.enqueueOnce(enrichmentContext)
                                },
                            ) as T
                        }
                    },
                )

                // Re-bind on config change if service already connected
                serviceConnection.service?.let { service ->
                    // Mirror to the Compose-observable field so LaunchedEffect(boundService)
                    // collectors re-attach post-rotation (the constructor lambda above only
                    // fires on first bind, not on Activity re-create with already-bound service).
                    boundService = service
                    playbackVm.bindService(service, this@MainActivity)
                    // SettingsViewModel re-bind on config change.
                    val store = com.voxmachinaaudio.player.persistence.PlaybackStateStore(applicationContext)
                    settingsVm.bindService(service, store)
                    settingsVm.setHvcPresent(
                        present = service.engine.hvcPresent,
                        supportsBalance = service.engine.currentScannerResultHvcCapability()
                            ?.supportsHardwareBalance ?: false,
                    )
                }

                // Keep screen on — observes DataStore preference
                val keepScreenOnValue by playbackVm.keepScreenOn.collectAsStateWithLifecycle()
                val isPlaying by playbackVm.isSessionActive.collectAsStateWithLifecycle()
                val isPaused by playbackVm.isPaused.collectAsStateWithLifecycle()
                // The screen also stays awake while LUMINOUS is shown on the
                // Now Playing overlay and playing, and sleeps as normal when paused. `luminousOnNowPlaying` needs the
                // overlay SHOWN: the level is remembered across tab changes, so the level alone is not enough.
                val playerLevel by playbackVm.playerLevel.collectAsStateWithLifecycle()
                val luminousOnNowPlaying =
                    playerLevel == com.voxmachinaaudio.player.ui.viewmodel.PlayerLevel.LUMINOUS &&
                        shellOverlay == ShellOverlay.NowPlaying
                LaunchedEffect(keepScreenOnValue, luminousOnNowPlaying, isPlaying, isPaused) {
                    if ((keepScreenOnValue || luminousOnNowPlaying) && isPlaying && !isPaused) {
                        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                // surface a one-shot toast when the
                // DAC conduit becomes genuinely playable. RESUMED-scoped so it fires
                // only while Vox is foreground AND focused; backgrounded events are
                // dropped (replay=0 + lifecycle-cancellation).
                LaunchedEffect(Unit) {
                    this@MainActivity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        playbackVm.dacReadyEvent.collect {
                            android.widget.Toast.makeText(
                                this@MainActivity,
                                "Communion achieved; the Engine awaits.",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }

                // The ONE toast that
                // carries the truth when the stored MODULATED_DSD creed was consumed because the witnessed
                // DAC could not carry it. The notice is a PERSISTED flag (raised in the same
                // store edit as the policy rewrite), so it is as durable as the rewrite it explains - it
                // survives process, Activity and ViewModel death and is delivered at the next RESUMED
                // window. The flag is cleared only AFTER the toast has been shown (a death in between
                // repeats the toast; it cannot lose it). Coda C1: the sentence follows the CAUSE the witness
                // saw at the consume instant, persisted in the same edit; it is never read from live
                // diagnostics (a detach or another DAC in between would name a cause nobody saw).
                LaunchedEffect(Unit) {
                    this@MainActivity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        playbackVm.creedConsumedNotice.collect { cause ->
                            // PINS_RETIRED (the Annex pins removed) is not a Toast: it is a dismiss-only dialog
                            // (PinsRetiredNoticeHost, beside the Quiet Surface host), acknowledged only on dismissal.
                            // Skipped here and left unacknowledged, it stays owed - never lost. A legacy cause sorts
                            // first, so the Toast and the dialog never compete for one cause.
                            if (cause != null && cause != com.voxmachinaaudio.player.common.CreedConsumedCause.PINS_RETIRED) {
                                android.widget.Toast.makeText(
                                    this@MainActivity,
                                    com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy.creedConsumedToast(cause),
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                playbackVm.acknowledgeCreedConsumedNotice(cause)
                            }
                        }
                    }
                }

                // ── trigger host ──
                //
                // Single stable host, ABOVE both `NowPlayingScreen` mount sites
                // (the embedded two-pane right pane at the Library-tab Crossfade
                // branch below, and the `ShellOverlay.NowPlaying` full-screen branch)
                // — not duplicated per site, per COND-2's "single-fire across the
                // two-pane / ShellOverlay split" requirement. Both sites share this
                // one `playbackVm`, so the derived booleans below see the true union
                // of "is the player on screen" across either mount shape. The
                // trigger/guard/dialog logic itself lives in
                // [com.voxmachinaaudio.player.ui.screens.QuietSurfaceTriggerHost]
                // — extracted so an instrumented test can drive it directly with
                // fully-controlled booleans (`PlaybackViewModel` has no fake-
                // `bindService` seam; see that composable's own KDoc).
                //
                // `libraryEmbeddedPlayerVisible` is written by a `DisposableEffect`
                // living INSIDE the two-pane right-pane `NowPlayingScreen` call site
                // itself (see that call site's own comment) — this is the single
                // source of truth for "the embedded player is actually composed
                // on-screen right now," rather than a second, drift-prone
                // recomputation of `decideTwoPane`'s own width-bucketing logic at
                // this outer scope.
                var libraryEmbeddedPlayerVisible by remember { mutableStateOf(false) }

                // `isPlaying` above (line ~1089) is actually `playbackVm.isSessionActive`
                // (Playing OR Paused — charter.§I.1 naming truth:
                // the concealed surfaces respond whenever a track is LOADED, not only
                // while audibly playing). Reused here rather than re-collecting a
                // second StateFlow subscription for the identical value.
                val quietSurfacePlayerOnScreen = shellOverlay == ShellOverlay.NowPlaying ||
                    (currentTab == NavTab.Library && shellOverlay == ShellOverlay.None && libraryEmbeddedPlayerVisible)
                val quietSurfaceSeen by playbackVm.quietSurfaceSeen.collectAsStateWithLifecycle()
                val quietSurfaceSeenHydrated by playbackVm.quietSurfaceSeenHydrated.collectAsStateWithLifecycle()
                val quietSurfaceShownThisProcess by playbackVm.quietSurfaceShownThisProcess.collectAsStateWithLifecycle()

                // Permission state
                var hasMediaPermission by remember {
                    mutableStateOf(checkMediaPermission())
                }
                // Track whether we've already tried the system dialog this launch
                var permissionRequested by remember { mutableStateOf(false) }
                // Set true when the user taps "Perform the Rite" without permission yet.
                // Cleared and honored when permission is granted via the launcher callback
                // or when ON_RESUME detects the user returned from app Settings with permission.
                var pendingRescanAfterGrant by remember { mutableStateOf(false) }
                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { granted ->
                    hasMediaPermission = granted
                    permissionRequested = true
                    if (granted && pendingRescanAfterGrant) {
                        pendingRescanAfterGrant = false
                        playbackVm.rescanLibrary()
                    }
                }

                // Request permission on first composition if not granted
                LaunchedEffect(Unit) {
                    if (!hasMediaPermission) {
                        permissionLauncher.launch(mediaPermission())
                    }
                }

                // If system dialog was silently suppressed (permanently denied),
                // the Grant Permission button opens app settings instead.
                val openAppSettings = {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    })
                }
                // Re-check permission on resume (user may have granted in Settings)
                val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
                    val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                        if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                            val wasGranted = hasMediaPermission
                            hasMediaPermission = checkMediaPermission()
                            // User returned from app Settings with permission granted
                            // after requesting a rescan. Fire the deferred rescan.
                            if (!wasGranted && hasMediaPermission && pendingRescanAfterGrant) {
                                pendingRescanAfterGrant = false
                                playbackVm.rescanLibrary()
                            }
                            // keep the ViewModel-side
                            // permission projection truthful on every resume — catches
                            // perms revoked via system Settings outside any gate flow.
                            playbackVm.refreshPermissionState(this@MainActivity)
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                val requestOrOpenSettings: () -> Unit = {
                    if (shouldShowRequestPermissionRationale(mediaPermission())) {
                        // User denied once but didn't check "don't ask again"
                        permissionLauncher.launch(mediaPermission())
                    } else if (permissionRequested || checkMediaPermission().not()) {
                        // Permanently denied or system won't show dialog — go to Settings
                        openAppSettings()
                    } else {
                        permissionLauncher.launch(mediaPermission())
                    }
                }

                // ---- Coercion permission gate state ----
                val permissionGateState by playbackVm.permissionGateState.collectAsStateWithLifecycle()

                // Launcher for runtime permission requests triggered by the gate cascade.
                // After grant/deny, re-evaluates via onPermissionGateResolved.
                // MES Settings-redirect retired; the cascade is now purely
                // runtime-permission driven.
                val gateRuntimePermLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { granted ->
                    playbackVm.onPermissionGateResolved(this@MainActivity, granted)
                    // keep
                    // _hasRequiredPermissions truthful immediately after a gate-dialog
                    // grant. Without this, isRefreshEnabled would stay false until the
                    // next ON_RESUME, greying out Refresh even though perms were just
                    // granted.
                    playbackVm.refreshPermissionState(this@MainActivity)
                }

                // Callback invoked when user taps "Grant Required Permissions" in the dialog.
                val onGateGrantPermissions: () -> Unit = {
                    val ctx = this@MainActivity
                    val missing = playbackVm.computeMissingPermissions(ctx)
                    val runtimePerm = missing.firstOrNull()
                    if (runtimePerm != null) {
                        val androidPerm = when (runtimePerm) {
                            com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.RequiredPermission.READ_EXTERNAL_STORAGE ->
                                android.Manifest.permission.READ_EXTERNAL_STORAGE
                            com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO ->
                                android.Manifest.permission.READ_MEDIA_AUDIO
                        }
                        gateRuntimePermLauncher.launch(androidPerm)
                    } else {
                        // No missing permissions — re-evaluate (defensive).
                        playbackVm.onPermissionGateResolved(ctx, true)
                        // mirror
                        // the gateRuntimePermLauncher path — keep _hasRequiredPermissions
                        // truthful after every gate resolution, including this defensive
                        // already-granted fallthrough.
                        playbackVm.refreshPermissionState(ctx)
                    }
                }

                // Unified "grant + rescan" callback for LibraryScreen's empty state.
                // When media permission is already granted, routes through the runtime-permission
                // gate. When media permission
                // is not granted, defers the rescan until the grant completes (via the
                // permissionLauncher callback or ON_RESUME observer above). The two system-driven
                // call sites continue calling rescanLibrary() directly — NOT through the gate.
                val onGrantAndRescan: () -> Unit = {
                    if (hasMediaPermission) {
                        playbackVm.triggerRescanWithPermissionGate(this@MainActivity)
                    } else {
                        pendingRescanAfterGrant = true
                        requestOrOpenSettings()
                    }
                }

                // Permission dialog — shown when permissionGateState is non-Idle.
                StoragePermissionGateDialog(
                    state = permissionGateState,
                    onGrantPermissions = onGateGrantPermissions,
                    onCancel = {
                        playbackVm.cancelPermissionGate()
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "The rite is barred. The library is unchanged.",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    },
                    onDismissStillMissing = {
                        playbackVm.dismissPermissionGate()
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "The rite is barred. The library is unchanged.",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    },
                )

                // ── HVC-absent attach-contextual dialog ──
                //
                // Fires on every attach of an HVC-absent DAC.
                // NO persistence-gated suppression; NO session-only `remember` that
                // prevents refiring (the old `volumeNoticeDismissed` dead-state is gone).
                //
                // Fire condition: hvcAbsentDialogVisible is set to true whenever a USB attach
                // event resolves to !hvcPresent. Dismissed by the user; immediately eligible
                // to re-fire on the next HVC-absent attach.
                //
                // "HVC-absent" definition: hvcPresent == false on the SettingsViewModel,
                // which reads from engine.hvcPresent (HVC_ABSENT or HVC_DEGENERATE both
                // resolve to false here via HvcCapability.isUsable).
                //
                // The dacReadyEvent SharedFlow is the canonical USB-attach-resolved signal
                // (fires when scanning completes after USB attach + permission grant).
                val hvcPresentState by settingsVm.hvcPresent.collectAsStateWithLifecycle()
                var hvcAbsentDialogVisible by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    playbackVm.dacReadyEvent.collect {
                        // On every USB attach (signalled by dacReadyEvent
                        // which fires when scan completes after attach + permission grant), update
                        // hvcPresent from the engine live truth and check the dialog fire predicate.
                        //
                        // setHvcPresent reads engine.hvcPresent (live computed from currentScannerResult)
                        // which is authoritative at dacReadyEvent time (scan has completed).
                        val service = serviceConnection.service
                        if (service != null) {
                            val hvcNow = service.engine.hvcPresent
                            settingsVm.setHvcPresent(
                                present = hvcNow,
                                supportsBalance = service.engine
                                    .currentScannerResultHvcCapability()
                                    ?.supportsHardwareBalance ?: false,
                            )
                            // Fire dialog when HVC is absent.
                            if (!hvcNow) {
                                hvcAbsentDialogVisible = true
                            }
                        }
                    }
                }
                // Clear hvcPresent on DAC detach so the HVC section in Settings collapses
                // when the HVC-capable DAC is removed. The dacReadyEvent fires only on
                // attach; observing coordinatorSnapshot catches the detach (profile
                // transitions to NOT_SCANNED when USB device is removed).
                //
                // Keyed on [boundService] (Compose-observable) instead of `Unit` so the
                // collect actually attaches once the service binds. The prior
                // `LaunchedEffect(Unit)` fired at first composition while
                // `serviceConnection.service` was still null — the safe-call chain
                // returned null and the collect was never set up, leaving the HVC
                // section visible across DAC detach (surfaced
                // as a field bug).
                LaunchedEffect(boundService) {
                    boundService?.engine?.coordinatorSnapshot?.collect { snap ->
                        if (snap.profileState != ProfileState.SCANNED) {
                            settingsVm.setHvcPresent(present = false)
                        }
                    }
                }
                if (hvcAbsentDialogVisible) {
                    com.voxmachinaaudio.player.ui.dialogs.HvcAbsentDialog(
                        onDismiss = { hvcAbsentDialogVisible = false },
                        onEnableDvc = {
                            hvcAbsentDialogVisible = false
                            playbackVm.setDigitalVolumeEnabled(true)
                        },
                    )
                }

                // ── Veil-Welding overlay state ──
                // Hoisted above the Scaffold so the weld animation outlives navigation
                // away from Settings (the screen that triggered it). At tap-10, Settings
                // captures a snapshot of its host view and hands it up via the welcome
                // callback; we store it as `veilWeldingFacade` so VeilWelding can render
                // a frozen Settings facade through phases 1–2 and split it apart in
                // phase 3 to reveal the freshly-composed Sanctum behind.
                var veilWeldingActive by remember { mutableStateOf(false) }
                var veilWeldingFacade by remember {
                    mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
                }

                // ── Tuning Studio shell state ──
                // Hoisted at the same scope as `veilWeldingActive` above, mirroring its
                // pattern: a bare boolean drives a fullscreen overlay rendered outside the
                // Scaffold/ShellOverlay tab content, so the Studio survives whatever tab
                // was showing underneath it. `studioOpen` is distinct from `shellOverlay`
                // (the tab-level NowPlaying/Dsp branch state) — the Studio is a modal
                // full-attention surface entered from WITHIN the Dsp tab's EQ content, not
                // a tab-shell destination itself.
                var studioOpen by remember { mutableStateOf(false) }

                // H1 (Sanctum Anamnesium hazard): pin `requestedOrientation` to the CURRENT
                // orientation for the duration of the 10.15s Veil-Welding ceremony
                // (once-per-install; `veilWeldingActive` set at tap-10 alongside the
                // facade capture). The facade bitmap captured at tap-10 is a fixed
                // pixel-dimension snapshot of that orientation's window; the manifest's
                // `configChanges` set makes mid-ceremony rotation possible
                // (no recreation — the overlay survives, the window re-measures,
                // but the frozen facade does not), so an idle rotation mid-weld would
                // uncover strips of the pre-composed Sanctum through the stale facade
                // BEFORE the seal draws — an irreversible ruin of a once-per-install
                // rite. `resources.configuration` (NOT `LocalConfiguration.current`)
                // is read directly, matching `applyOrientationGate`'s own read and
                // avoiding a new site on the F4b `LocalConfiguration` frame-gate
                // allowlist. NOTE: the pin set here is NOT self-sufficient against a
                // mid-ceremony posture change — see the `weldOrientationPinActive`
                // guard discussed below (interaction path 2), which is what actually
                // stops `applyOrientationGate` from overwriting it.
                //
                // CAREFUL — integration with the F1 orientation gate: `applyOrientationGate`
                // (called from `onCreate`/`onConfigurationChanged`) is the sole other writer
                // of `requestedOrientation` (the sw<600 portrait re-lock / sw600+ unlock).
                // This is a SHARED-WRITER hazard with TWO distinct interaction paths, both
                // closed by the `weldOrientationPinActive` guard field:
                //   (1) Release path — releasing to a hardcoded constant here would fight
                //       the gate — e.g. releasing to UNSPECIFIED on a folded sw600+ device
                //       (portrait-locked by the gate) would wrongly unlock rotation. So
                //       release does NOT set a constant: it re-invokes the gate's OWN
                //       evaluation (`applyOrientationGate(resources.configuration)`) against
                //       the CURRENT configuration, so whatever the gate would presently
                //       decide (posture-appropriate) is what actually lands. The guard is
                //       lowered BEFORE this re-invocation so the gate's own evaluation is
                //       not swallowed by the guard it would otherwise still be under.
                //   (2) Mid-ceremony re-entrancy
                //       — the manifest's `configChanges` set means a fold/unfold DURING the
                //       10.15s weld fires `onConfigurationChanged` -> `applyOrientationGate`
                //       WITHOUT recreation, computing a posture-appropriate orientation for
                //       the NEW posture and overwriting this pin mid-ceremony — while the
                //       frozen facade bitmap is still a fixed-dimension snapshot of the OLD
                //       posture's window. `applyOrientationGate` guards its own top with
                //       `if (weldOrientationPinActive) return`, so the gate no-ops for the
                //       ceremony's full duration; the pin's own release (above) re-invokes
                //       the gate with the guard already lowered, so no evaluation is lost —
                //       only deferred until the ceremony ends.
                // `onDispose` must key on whether THIS instance pinned, not on a fresh read
                // of `veilWeldingActive` — a dispose-time state read sees the POST-transition
                // value. On the true→false transition (weld completes) that would read false
                // and skip `applyOrientationGate`, leaking the pin permanently (orientation
                // locked until process death) after a once-per-install ceremony.
                // `weldOrientationPinActive` may already be `true` on
                // entry here — the tap-10 `onTriggerVeilWelding` handler pre-arms it
                // synchronously (same block that sets `veilWeldingActive = true`), closing
                // the sub-frame gap before this effect gets its first run. The set below is
                // then a redundant, idempotent re-affirmation, not the sole arm point — but
                // this effect's `onDispose` remains the SOLE releaser of the guard.
                DisposableEffect(veilWeldingActive) {
                    val pinnedByThisInstance = veilWeldingActive
                    if (pinnedByThisInstance) {
                        // Guard set BEFORE the write so a mid-ceremony onConfigurationChanged
                        // (arriving any time after this line) finds the guard already up and
                        // `applyOrientationGate` no-ops instead of stomping the pin below.
                        weldOrientationPinActive = true
                        requestedOrientation = when (resources.configuration.orientation) {
                            Configuration.ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        }
                    }
                    onDispose {
                        if (pinnedByThisInstance) {
                            // Guard lowered BEFORE re-invoking the gate — otherwise the gate's
                            // own release-path evaluation would be swallowed by the guard it
                            // just set, permanently leaking the pin (see CAREFUL block above).
                            weldOrientationPinActive = false
                            applyOrientationGate(resources.configuration)
                        }
                    }
                }

                // orientation
                // pin for the Studio's fullscreen shell, mirroring the Veil-Welding
                // DisposableEffect immediately above. Two structural differences from that
                // ceremony, both deliberate:
                //   (1) Veil-Welding pins whatever orientation is CURRENTLY on screen; the
                //       Studio instead FORCES a new orientation (landscape) on a phone. That
                //       force-write happens at the entry trigger itself (the `onOpenTuningStudio`
                //       lambda passed to `DspRoute` below, at the `ShellOverlay.Dsp` branch) —
                //       synchronously, mirroring `onTriggerVeilWelding`'s pre-arm
                //       — so this effect does not need to
                //       (and does not) write `requestedOrientation` itself; its entry branch
                //       below is only an idempotent guard re-affirmation.
                //   (2) The Studio pin is long-lived and RE-ENTRANT — opened/closed repeatedly
                //       across a session — unlike Veil-Welding's once-per-install 10.15s
                //       ceremony. Each open/close cycle is simply a fresh key transition of
                //       this same `DisposableEffect(studioOpen)`, so repeated visits pin/release
                //       cleanly with no residual state between visits.
                // Fold-during-session case: while `studioOpen` is true,
                // `studioOrientationPinActive` stays up for the FULL session, so any
                // `onConfigurationChanged` arriving mid-session (fold/unfold, multi-window
                // resize, etc.) hits `applyOrientationGate`'s guard clause and no-ops —
                // identical no-op shape to the Veil-Welding mid-ceremony case above. The
                // forced orientation survives until the Studio is explicitly closed.
                DisposableEffect(studioOpen) {
                    val pinnedByThisInstance = studioOpen
                    if (pinnedByThisInstance) {
                        // Idempotent re-affirmation — the entry trigger already armed this
                        // synchronously before `studioOpen` flipped true (see above). This
                        // effect's entry branch exists for symmetry with Veil-Welding and as
                        // a defensive re-affirmation, not the sole arm point.
                        studioOrientationPinActive = true
                    }
                    onDispose {
                        if (pinnedByThisInstance) {
                            // Guard lowered BEFORE re-invoking the gate — same ordering
                            // reason as the Veil-Welding release above: otherwise the gate's
                            // own evaluation would be swallowed by the guard it just set,
                            // permanently leaking the pin. Re-invoked against CURRENT
                            // configuration — never a hardcoded orientation constant — so a
                            // phone lands back in portrait (sw<600 branch of
                            // `orientationForSmallestWidth`) and a folded sw600+ device lands
                            // wherever the gate itself would presently decide.
                            studioOrientationPinActive = false
                            applyOrientationGate(resources.configuration)
                        }
                    }
                }

                // In LUMINOUS on the Now Playing overlay the
                // bar goes inert (`VoxBottomBar`: no pointer node, no items, the same height; on an entry the live bar
                // first fades out over its 300 ms, swallowing presses, and the spacer stands once it is gone) and the Now
                // Playing child of the shell crossfade reaches under it (its sibling keeps `innerPadding.bottom`), so the stage and the
                // descended controls lie WITHIN their parents' bounds. On a CHEVRON exit the reach is HELD for the 300 ms
                // fade-out (a mirror of the screen's own `luminousProgress` curve, started by the same level change), so the
                // stage never changes height while it is still visible; on a player close (the level is kept)
                // it drops on the first frame. It is derived, so the 300 ms does not
                // recompose this scope. The ONE bar-height value is `innerPadding.bottom` (the Scaffold's own
                // measurement of the bar slot), handed to the screen as `bottomReach`; the screen subtracts it from its
                // solve, so the art keeps its size and place.
                // R68 F10: this ONE tween is the screen's own `luminousProgress` too (handed to it as `luminousProgressSource`), so
                // the reach and the descent it feeds end on the same frame and the controls never hop at the exit's last frame.
                val luminousReachProgressState = animateFloatAsState(
                    targetValue = if (luminousOnNowPlaying) 1f else 0f,
                    animationSpec = tween(300, easing = EaseInOutCubic),
                    label = "luminousReach",
                )
                val luminousReachProgress by luminousReachProgressState
                val luminousReaching by remember(luminousOnNowPlaying, shellOverlay) {
                    androidx.compose.runtime.derivedStateOf {
                        shellOverlay == ShellOverlay.NowPlaying && (luminousOnNowPlaying || luminousReachProgress > 0f)
                    }
                }
                Box(modifier = Modifier.fillMaxSize()) {
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    bottomBar = {
                        // EQ active = engine truth (processor running), not UI intent
                        val staticDiag by playbackVm.staticDiagnostics.collectAsStateWithLifecycle()
                        val isEqActive = staticDiag.eq != null
                        val isPlayerCollapsed by playbackVm.isPlayerCollapsed.collectAsStateWithLifecycle()
                        VoxBottomBar(
                            currentTab = currentTab,
                            shellOverlay = shellOverlay,
                            isPlayerCollapsed = isPlayerCollapsed,
                            isEqActive = isEqActive,
                            onTabTap = { tab -> onTabTap(tab) },
                            onShellTap = { overlay -> onShellTap(overlay) },
                            inert = luminousOnNowPlaying,
                        )
                    },
                    containerColor = MatteBlack,
                ) { innerPadding ->
                    // Top and sides are the Scaffold's own here; the bottom is applied per crossfade child below,
                    // so the Now Playing child reaches the screen's bottom (under the inert
                    // bar) while LUMINOUS reaches and its sibling keeps `innerPadding.bottom` exactly as before.
                    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
                    val contentPadding = androidx.compose.foundation.layout.PaddingValues.Absolute(
                        left = innerPadding.calculateLeftPadding(layoutDirection),
                        top = innerPadding.calculateTopPadding(),
                        right = innerPadding.calculateRightPadding(layoutDirection),
                        bottom = 0.dp,
                    )
                    Box(Modifier.padding(contentPadding)) {
                        // Declare shellTransition FIRST so the BackHandlers
                        // below can reference it without forward-reference compile error.
                        val shellTransition = updateTransition(targetState = shellOverlay, label = "shellOverlay")

                        // Outer overlay-dismiss handler (closes the overlay, or hands the slot back to DSP for a player opened over DSP): enabled when overlay non-None AND transition idle
                        // (proxy for idle; `MutableTransitionState.isIdle` is not accessible on `Transition<T>` returned by `updateTransition`).
                        BackHandler(enabled = shellOverlay != ShellOverlay.None && shellTransition.currentState == shellTransition.targetState) {
                            // Back from the player returns to DSP when DSP held
                            // the shell slot as the player opened (`playerOverDsp`); every other close returns to the tab.
                            shellOverlay = if (shellOverlay == ShellOverlay.NowPlaying && playerOverDsp) ShellOverlay.Dsp else ShellOverlay.None
                        }
                        // Swallow-handler: intercepts back during transition so inner tab handlers
                        // do not fire on stale state.
                        BackHandler(enabled = shellTransition.currentState != shellTransition.targetState) { /* swallow */ }

                        shellTransition.AnimatedContent(
                            transitionSpec = {
                                fadeIn(tween(300, easing = EaseInOutCubic)) togetherWith
                                    fadeOut(tween(300, easing = EaseInOutCubic))
                            },
                            // The law in shellOverlayContentKey's KDoc:
                            // `KClass.hashCode()` is the Java Class identity hash, so the key is the class NAME.
                            contentKey = { shellOverlayContentKey(it) },
                        ) { overlay ->
                            // The bottom padding is each child's own.
                            // Keyed on `luminousReaching`, which drops on the first frame of a player close, so the
                            // leaving player regains its padding exactly as before; an entry from a tab leaves the
                            // outgoing tab's padding untouched (no re-layout under the fading bar). `fillMaxSize` keeps
                            // the default SizeTransform from animating the container.
                            // While the player is leaving, a
                            // transparent cover composed over it takes every press, so nothing in the player (including
                            // observers that ignore consumption, e.g. the verse band) is on the hit path. Keyed on the
                            // TARGET (never `currentState`, which would also cover the incoming player), so a reversal
                            // removes it in the same composition. The cover follows the content, so a reversal keeps the
                            // player's state.
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .padding(
                                        bottom = if (overlay == ShellOverlay.NowPlaying && luminousReaching) {
                                            0.dp
                                        } else {
                                            innerPadding.calculateBottomPadding()
                                        },
                                    ),
                            ) {
                            when (overlay) {
                                ShellOverlay.None -> Crossfade(
                                    // 300ms tween / EaseInOutCubic matches Vox
                                    // canon timing. Both composables overlap during 300ms — same cost
                                    // as today's NavController default fade.
                                    // SaveableStateProvider
                                    // must be INSIDE the Crossfade lambda keyed by the per-branch tab.
                                    // Outer-keyed wrapping causes the outgoing tab's rememberSaveable
                                    // slots to register under the new tab's bucket during the 300ms fade,
                                    // corrupting multi-select state on rotation-during-transition.
                                    targetState = currentTab,
                                    animationSpec = tween(300, easing = EaseInOutCubic),
                                    label = "currentTab",
                                ) { tab ->
                                    // The law in shellOverlayContentKey's KDoc:
                                    // SaveableStateProvider wraps ReusableContent, which folds an enum by
                                    // identity hashCode() (unlike key()), so the key is the tab's NAME.
                                    saveableStateHolder.SaveableStateProvider(tabStateKey(tab)) {
                                        when (tab) {
                                            NavTab.Library -> {
                                                // orientation-gated two-pane, same
                                                // idiom as the `NavTab.Playlists` branch above: portrait
                                                // (and narrow-landscape multi-window collapse) render
                                                // LibraryNarrowNav completely unchanged (byte-identical
                                                // — it IS the earlier NavHost, only moved into its own
                                                // function so it can be called from both branches without
                                                // duplicating the Library/ArtistDetail/AlbumDetail wiring).
                                                val libraryVoxDims = LocalVoxDimensions.current
                                                if (libraryVoxDims.orientation != VoxOrientation.Landscape) {
                                                    LibraryNarrowNav(
                                                        playbackVm = playbackVm,
                                                        libraryNavController = libraryNavController,
                                                        hasMediaPermission = hasMediaPermission,
                                                        onGrantAndRescan = onGrantAndRescan,
                                                        onShowNowPlaying = { onShellTap(ShellOverlay.NowPlaying) },
                                                    )
                                                } else {
                                                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                                        val windowWidthDp = maxWidth.value.toInt()
                                                        val paneDecision = remember(windowWidthDp) {
                                                            com.voxmachinaaudio.player.ui.layout.decideTwoPane(
                                                                windowWidthDp,
                                                                com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.Library,
                                                            )
                                                        }
                                                        val isTwoPane = paneDecision is com.voxmachinaaudio.player.ui.layout.TwoPaneDecision.TwoPane

                                                        if (isTwoPane) {
                                                            // Right pane (S1 LOCKED): the REAL NowPlayingScreen,
                                                            // reused as-is via the shared playbackVm singleton in
                                                            // `embedded` mode — persistent, never a selection
                                                            // target (R1). Cross-tab library-icon navigation
                                                            // (Cantor Obscura ALBUM/ARTIST modes) reuses the exact
                                                            // same `goToTabRoute(NavTab.Library, ...)` wiring as the
                                                            // ShellOverlay.NowPlaying instance below — it already
                                                            // targets libraryNavController regardless of caller
                                                            // context, so no new plumbing is needed: it pops the
                                                            // LEFT pane's nav stack to root and pushes the detail
                                                            // destination there (the right pane never
                                                            // captures the left pane's nav).
                                                            val libraryPaneManualPlaylists by playbackVm.manualPlaylists.collectAsStateWithLifecycle()
                                                            var libraryPaneSongsToAdd by remember { mutableStateOf<List<Song>?>(null) }
                                                            com.voxmachinaaudio.player.ui.layout.TwoPaneHost(
                                                                spec = com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.Library,
                                                                orientation = libraryVoxDims.orientation,
                                                                left = {
                                                                    LibraryNarrowNav(
                                                                        playbackVm = playbackVm,
                                                                        libraryNavController = libraryNavController,
                                                                        hasMediaPermission = hasMediaPermission,
                                                                        onGrantAndRescan = onGrantAndRescan,
                                                                        // No-op: the REAL
                                                                        // NowPlayingScreen is already composed live in the
                                                                        // right pane (see `right =` below) — navigating to
                                                                        // the ShellOverlay.NowPlaying overlay here would
                                                                        // stack a second full-screen player over this
                                                                        // two-pane arrangement. Playback itself starts
                                                                        // independently of this lambda (see onSongTap /
                                                                        // album play-affordances), so this is UI-navigation-
                                                                        // only and does not affect playback.
                                                                        // This same no-op also governs
                                                                        // the NETWORK `onNetworkTrackTap` path, not
                                                                        // only local `onSongTap` — both are threaded
                                                                        // through this identical `onShowNowPlaying`
                                                                        // closure, so a network track tapped here
                                                                        // likewise starts playback without stacking
                                                                        // a redundant overlay.
                                                                        onShowNowPlaying = {},
                                                                    )
                                                                },
                                                                right = {
                                                                    // single source of
                                                                    // truth for "the embedded two-pane player is actually
                                                                    // composed on-screen right now," feeding the top-level
                                                                    // `libraryEmbeddedPlayerVisible` the trigger effect
                                                                    // reads (see that effect's own comment). A
                                                                    // DisposableEffect here — rather than recomputing
                                                                    // `decideTwoPane`'s width-bucketing a second time at
                                                                    // the outer scope — cannot drift from the actual
                                                                    // composition state of this exact call site.
                                                                    DisposableEffect(Unit) {
                                                                        libraryEmbeddedPlayerVisible = true
                                                                        onDispose { libraryEmbeddedPlayerVisible = false }
                                                                    }
                                                                    NowPlayingScreen(
                                                                        viewModel = playbackVm,
                                                                        embedded = true,
                                                                        onNavigateToAlbum = { albumId ->
                                                                            goToTabRoute(NavTab.Library, "album_detail/$albumId")
                                                                        },
                                                                        onNavigateToArtist = { artistName ->
                                                                            goToTabRoute(NavTab.Library, "artist_detail/${android.net.Uri.encode(artistName)}")
                                                                        },
                                                                        onAddCurrentSongToPlaylist = { song ->
                                                                            libraryPaneSongsToAdd = listOf(song)
                                                                        },
                                                                    )
                                                                },
                                                            )
                                                            AddToPlaylistPickerWithPrompt(
                                                                showFor = libraryPaneSongsToAdd,
                                                                playlists = libraryPaneManualPlaylists,
                                                                viewModel = playbackVm,
                                                                onDismiss = { libraryPaneSongsToAdd = null },
                                                            )
                                                        } else {
                                                            // Narrow-landscape multi-window collapse —
                                                            // same nav behavior as portrait.
                                                            LibraryNarrowNav(
                                                                playbackVm = playbackVm,
                                                                libraryNavController = libraryNavController,
                                                                hasMediaPermission = hasMediaPermission,
                                                                onGrantAndRescan = onGrantAndRescan,
                                                                onShowNowPlaying = { onShellTap(ShellOverlay.NowPlaying) },
                                                            )
                                                        }
                                                    }
                                                }
                                            } // end NavTab.Library
                                            NavTab.Settings -> NavHost(
                                                navController = settingsNavController,
                                                startDestination = Screen.Settings.route,
                                            ) {
                                                composable(Screen.Settings.route) {
                                                    SettingsRoute(
                                                        viewModel = playbackVm,
                                                        witnessVm = witnessVm,
                                                        settingsVm = settingsVm,
                                                        navController = settingsNavController,
                                                        onTriggerVeilWelding = { facade ->
                                                            veilWeldingFacade = facade
                                                            veilWeldingActive = true
                                                            // Pre-arm race: the guard field is
                                                            // written HERE, synchronously, rather than left to arrive
                                                            // only when the DisposableEffect(veilWeldingActive) below
                                                            // runs on Compose's next effect pass. In that sub-frame gap
                                                            // an onConfigurationChanged -> applyOrientationGate could
                                                            // fire unguarded. This is a plain Activity field write with
                                                            // no Compose scheduling dependency, so it closes the gap
                                                            // immediately; the DisposableEffect's own set below is now
                                                            // a redundant (idempotent) re-affirmation, not the sole
                                                            // arm point — it remains the SOLE release path.
                                                            weldOrientationPinActive = true
                                                        },
                                                    )
                                                }
                                                composable(Screen.Legal.route) {
                                                    LegalRoute(settingsNavController)
                                                }
                                                composable(Screen.LibraryManagement.route) {
                                                    LibraryManagementRoute(playbackVm, settingsNavController)
                                                }
                                                // House pattern
                                                // (Route-local store + collect, see
                                                // TextContrastRoute KDoc) — same underlying
                                                // DataStore source as the root provider.
                                                composable(Screen.TextContrast.route) {
                                                    TextContrastRoute(navController = settingsNavController)
                                                }
                                                composable(Screen.LoudnessManagement.route) {
                                                    LoudnessManagementRoute(playbackVm, settingsNavController)
                                                }
                                                composable(Screen.Licenses.route) {
                                                    LicensesScreen(
                                                        onBack = { if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.Licenses.route) settingsNavController.popBackStack() },
                                                    )
                                                }
                                                composable(Screen.PrivacyPolicy.route) {
                                                    PrivacyPolicyScreen(
                                                        onBack = { if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.PrivacyPolicy.route) settingsNavController.popBackStack() },
                                                    )
                                                }
                                                composable(Screen.Permissions.route) {
                                                    PermissionsScreen(
                                                        onBack = { if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.Permissions.route) settingsNavController.popBackStack() },
                                                    )
                                                }
                                                composable(Screen.Codex.route) {
                                                    val codexContext = androidx.compose.ui.platform.LocalContext.current
                                                    val codexSanctumStore = remember {
                                                        com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.from(codexContext)
                                                    }
                                                    // codexSanctumUnlocked was previously collected here individually;
                                                    // it is now threaded as codexSanctumStore.sanctumUnlocked into
                                                    // codexGatesFlow below.
                                                    // source the "first Augury ever
                                                    // conferred" gate from the carried sanctum_events row
                                                    // (axis='augury_unlock') rather than the install-bound
                                                    // RediscoveryPreferenceStore.auguryUnlockAnnounced preference.
                                                    // The row travels in the .vox-annal archive; the preference does
                                                    // not. Both precise (value=slug) and approximate (value='approximate')
                                                    // rows satisfy the axis-only EXISTS predicate. The DAO instance is
                                                    // remembered to avoid Flow re-subscription on every recomposition
                                                    // The Heretika announcer below takes
                                                    // codexSanctumStore (a SanctumPreferenceStore), not Rediscovery.
                                                    val codexDb = remember { com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(codexContext.applicationContext) }
                                                    val codexDao = remember(codexDb) { codexDb.sanctumEventDao() }
                                                    // fourth reveal-gate source — the loss
                                                    // ledger's own whole-table EXISTS sentinel. Remembered alongside the other
                                                    // DAO accessors above (same avoid-resubscription rationale).
                                                    val codexLossLedgerDao = remember(codexDb) { codexDb.sanctumLossLedgerDao() }
                                                    // Consolidate sanctum, augury, reliquarium, and loss-ledger unlock flows into a
                                                    // single CodexGates snapshot via codexGatesFlow combiner. The sanctumUnlocked
                                                    // source is codexSanctumStore.sanctumUnlocked (a SanctumPreferenceStore
                                                    // Flow<Boolean>); threaded directly as the Flow (not collected individually) so
                                                    // the combiner can de-duplicate structurally.
                                                    val codexGates by remember(codexSanctumStore, codexDao, codexLossLedgerDao) {
                                                        com.voxmachinaaudio.player.data.sanctum.codexGatesFlow(
                                                            sanctumUnlockedFlow = codexSanctumStore.sanctumUnlocked,
                                                            firstAuguryFiredFlow = codexDao.auguryUnlockedFlow(),
                                                            reliquariumUnlockedFlow = codexDao.reliquariumUnlockedFlow(),
                                                            firstLossGraduatedFlow = codexLossLedgerDao.firstLossGraduatedFlow(),
                                                        )
                                                    }.collectAsStateWithLifecycle(
                                                        initialValue = com.voxmachinaaudio.player.data.sanctum.CodexGates(
                                                            sanctumUnlocked = false,
                                                            firstAuguryFired = false,
                                                            reliquariumUnlocked = false,
                                                            firstLossGraduated = false,
                                                        ),
                                                    )
                                                    // reactive read of every graduated loss,
                                                    // mapped to the UI-layer MementoLoss model (screen layer stays free of the
                                                    // Room entity import). Threaded into CodexScreen as data, not a gate.
                                                    val mementoLosses by remember(codexLossLedgerDao) {
                                                        codexLossLedgerDao.observeAll()
                                                    }.collectAsStateWithLifecycle(initialValue = emptyList())
                                                    val mementoLossUiRows = remember(mementoLosses) {
                                                        mementoLosses.map {
                                                            com.voxmachinaaudio.player.ui.screens.MementoLoss(
                                                                title = it.title,
                                                                artist = it.artist,
                                                                firstHeldTs = it.firstHeldTs,
                                                                detectedTs = it.detectedTs,
                                                            )
                                                        }
                                                    }
                                                    // Heretika
                                                    // Frontispiece summons announcer. Single instance per Codex
                                                    // composable lifecycle (screen-scoped via `remember`); preference
                                                    // guard at `heretikaSummonsAnnounced` makes re-creation across
                                                    // navigation harmless — each new announcer reads the persisted
                                                    // guard and no-ops if already announced. Both writer-fire
                                                    // (onXxviiRead below) and UI-collect (CodexScreen LaunchedEffect)
                                                    // are within this single composable scope; same instance reached
                                                    // by both. Matches Vox's `remember`-DI pattern used above for
                                                    // codexSanctumStore / codexDb / codexDao.
                                                    val heretikaAnnouncer = remember {
                                                        com.voxmachinaaudio.player.data.heretika.threshold
                                                            .HeretikaFrontispieceUnlockAnnouncer(codexSanctumStore)
                                                    }
                                                    val codexScope = androidx.compose.runtime.rememberCoroutineScope()
                                                    CodexScreen(
                                                        onBack = { if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.Codex.route) settingsNavController.popBackStack() },
                                                        // Notify SanctumWriter on Codex entry expand — the
                                                        // axis='ui_gesture' value='codex_view' row drives the
                                                        // Codex Machina listener-laurel count.
                                                        onEntryViewed = { playbackVm.notifyCodexEntryViewed() },
                                                        // All four Codex gate signals
                                                        // flow through the CodexGates combiner (sanctumUnlocked, firstAuguryFired,
                                                        // reliquariumUnlocked, firstLossGraduated). sanctumUnlocked is sourced from
                                                        // codexGates (same underlying Flow as codexSanctumStore.sanctumUnlocked);
                                                        // it gates XXXIV (Sanctum) directly and is conjoined into XXXV and XXXVII.
                                                        sanctumUnlocked = codexGates.sanctumUnlocked,
                                                        // drives XXXV's gate
                                                        // (composed with sanctumUnlocked inside CodexScreen).
                                                        firstAuguryFired = codexGates.firstAuguryFired,
                                                        // drives XXXVI's gate.
                                                        reliquariumUnlocked = codexGates.reliquariumUnlocked,
                                                        // drives XXXVII's gate (conjoined with
                                                        // sanctumUnlocked inside CodexScreen as mementoMoriUnlocked).
                                                        firstLossGraduated = codexGates.firstLossGraduated,
                                                        // The graduated-loss rows for XXXVII's
                                                        // unlocked body scroll.
                                                        mementoLosses = mementoLossUiRows,
                                                        // 3-second viewport-dwell
                                                        // sentinel on XXXIV's unlocked body.
                                                        // recordCodexXxviiRead is now suspend Boolean (returns true ⇔
                                                        // row newly inserted); on true-branch, fire the announcer's
                                                        // checkAndAnnounce which guards on the persisted
                                                        // heretikaSummonsAnnounced preference and emits the toast +
                                                        // haptic signal at most once per device install.
                                                        onXxviiRead = {
                                                            codexScope.launch {
                                                                val newlyInserted = com.voxmachinaaudio.player.data.sanctum.SanctumWriter
                                                                    .getInstance(codexContext.applicationContext)
                                                                    .recordCodexXxviiRead()
                                                                if (newlyInserted) {
                                                                    heretikaAnnouncer.checkAndAnnounce()
                                                                }
                                                            }
                                                        },
                                                        // SharedFlow<Unit> emitted by the announcer
                                                        // at the false→true transition of the preference guard.
                                                        // CodexScreen's LaunchedEffect consumes this to deliver the
                                                        // narrated-modality summons (toast + 1s rolling rumble).
                                                        frontispieceUnlockFlow = heretikaAnnouncer.announcementSignal,
                                                    )
                                                }
                                                // ── Codex Heretika ───────────────────────────────────────────────────
                                                // Content is gated inside HeretikaScreen by HeretikaGates; the
                                                // navigation destination is always reachable (entry in Settings ABOUT
                                                // is always visible per §The Gating Ladder).
                                                composable(Screen.Heretika.route) {
                                                    val heretikaContext = androidx.compose.ui.platform.LocalContext.current
                                                    val heretikaDb = remember {
                                                        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(heretikaContext.applicationContext)
                                                    }
                                                    val heretikaStore = remember {
                                                        com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.from(heretikaContext)
                                                    }
                                                    // remember the source flows so the Heretika gate subscription is not
                                                    // torn down + re-created on every recomposition (
                                                    // un-remembered DAO calls minted new Flow instances each recompose →
                                                    // produceState re-subscribe churn; value never flashed but the churn is waste).
                                                    val heretikaDao = remember(heretikaDb) { heretikaDb.sanctumEventDao() }
                                                    val sanctumUnlockedFlow = remember(heretikaStore) { heretikaStore.sanctumUnlocked }
                                                    val xxviiReadFlow = remember(heretikaDao) { heretikaDao.codexXxviiReadFlow() }
                                                    val hereticalCompletionsFlow = remember(heretikaDao) { heretikaDao.hereticalCompletionsCount() }
                                                    com.voxmachinaaudio.player.ui.screens.HeretikaScreen(
                                                        onBack = {
                                                            if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.Heretika.route) {
                                                                settingsNavController.popBackStack()
                                                            }
                                                        },
                                                        sanctumUnlockedFlow = sanctumUnlockedFlow,
                                                        xxviiReadFlow = xxviiReadFlow,
                                                        hereticalCompletionsFlow = hereticalCompletionsFlow,
                                                    )
                                                }
                                                composable(Screen.ForgeConnect.route) {
                                                    ForgeConnectScreen(
                                                        onBack = { if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.ForgeConnect.route) settingsNavController.popBackStack() },
                                                    )
                                                }
                                                composable(Screen.ManageDuplicates.route) {
                                                    ManageDuplicatesRoute(
                                                        viewModel = playbackVm,
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                // ── Enrichment wiring ──────────
                                                // Nav-splice: hub -> queue -> detail, + Recent Updates.
                                                composable(Screen.MetadataArtwork.route) {
                                                    MetadataArtworkRoute(
                                                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(Screen.AcoustIdSettings.route) {
                                                    AcoustIdSettingsRoute(
                                                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                                                        playbackVm = playbackVm,
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(Screen.DiscogsSettings.route) {
                                                    DiscogsSettingsRoute(
                                                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                                                        playbackVm = playbackVm,
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(Screen.DiscogsReviewQueue.route) {
                                                    DiscogsReviewPaneHost(
                                                        vm = discogsReviewVm,
                                                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                // Full-parity build — Discogs' own master→detail drill-in,
                                                // mirroring the AcoustID ReviewQueueDetail composable() entry
                                                // below verbatim.
                                                composable(
                                                    route = Screen.DiscogsReviewDetail.route,
                                                    arguments = listOf(
                                                        androidx.navigation.navArgument(Screen.DiscogsReviewDetail.ARG_SONG_ID) {
                                                            type = androidx.navigation.NavType.LongType
                                                        },
                                                    ),
                                                ) { backStackEntry ->
                                                    val songId = backStackEntry.arguments?.getLong(Screen.DiscogsReviewDetail.ARG_SONG_ID) ?: 0L
                                                    DiscogsReviewDetailRoute(
                                                        vm = discogsReviewVm,
                                                        songId = songId,
                                                        navController = settingsNavController,
                                                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                                                    )
                                                }
                                                composable(Screen.DiscogsFolderScope.route) {
                                                    DiscogsFolderScopeRoute(
                                                        playbackVm = playbackVm,
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(Screen.AcoustIdSubmission.route) {
                                                    AcoustIdSubmissionRoute(
                                                        vm = acoustIdSubmissionVm,
                                                        navController = settingsNavController,
                                                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                                                    )
                                                }
                                                composable(Screen.FingerprintScope.route) {
                                                    FingerprintScopeRoute(
                                                        playbackVm = playbackVm,
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(Screen.ReviewQueue.route) {
                                                    ReviewQueuePaneHost(
                                                        vm = enrichmentReviewVm,
                                                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                                                        songDao = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(applicationContext).songDao(),
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(
                                                    route = Screen.ReviewQueueDetail.route,
                                                    arguments = listOf(
                                                        androidx.navigation.navArgument(Screen.ReviewQueueDetail.ARG_SONG_ID) {
                                                            type = androidx.navigation.NavType.LongType
                                                        },
                                                    ),
                                                ) { backStackEntry ->
                                                    val songId = backStackEntry.arguments?.getLong(Screen.ReviewQueueDetail.ARG_SONG_ID) ?: 0L
                                                    ReviewQueueDetailRoute(
                                                        vm = enrichmentReviewVm,
                                                        songId = songId,
                                                        songDao = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(applicationContext).songDao(),
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(Screen.RecentUpdates.route) {
                                                    RecentUpdatesRoute(
                                                        vm = enrichmentReviewVm,
                                                        songDao = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(applicationContext).songDao(),
                                                        navController = settingsNavController,
                                                    )
                                                }
                                                composable(Screen.LibraryRoots.route) {
                                                    LibraryRootsScreen(
                                                        onBack = { settingsNavController.popBackStack() },
                                                        onGrantedTree = { uri, displayName, authority -> playbackVm.onLibraryRootGranted(uri, displayName, authority) },
                                                        onRevokeTree = { uri -> playbackVm.onLibraryRootRevoked(uri) },
                                                    )
                                                }
                                                // ── Sanctum Anamnesium ───────────────────────────────────────────────
                                                // Entry point for the 10-tap unlock.
                                                // Optional `showWelcome` nav arg — when true,
                                                // the welcome AlertDialog fades in after the Sanctum composes.
                                                // Silent re-entry navigates to ROUTE_SILENT (no arg).
                                                composable(
                                                    route = Screen.Sanctum.route,
                                                    arguments = listOf(
                                                        androidx.navigation.navArgument(Screen.Sanctum.ARG_SHOW_WELCOME) {
                                                            type = androidx.navigation.NavType.BoolType
                                                            defaultValue = false
                                                        }
                                                    ),
                                                ) { backStackEntry ->
                                                    val showWelcome = backStackEntry.arguments
                                                        ?.getBoolean(Screen.Sanctum.ARG_SHOW_WELCOME) ?: false

                                                    // ── Gate signal plumbing ──
                                                    // SanctumScreen requires four gate signals for the page-7 Threshold
                                                    // Page. sanctumUnlocked, firstAuguryFired, dots bitmap.
                                                    // reliquariumUnlocked (EXISTS one_shot sentinel) + onSealJoined.
                                                    // NOTE: the CodexGates combiner consolidates only the CODEX block's
                                                    // gate flows (above). This SanctumScreen block is deliberately NOT
                                                    // folded in — it needs reliquariumUnlocked as a separate named value
                                                    // for ChapterThresholdPage, plus the onSealJoined write callback, which
                                                    // have no place in a read-only CodexGates snapshot.
                                                    val sanctumCtx = androidx.compose.ui.platform.LocalContext.current
                                                    val sanctumStore = remember {
                                                        com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.from(sanctumCtx)
                                                    }
                                                    val sanctumUnlockedForPage7 by sanctumStore.sanctumUnlocked
                                                        .collectAsStateWithLifecycle(initialValue = false)
                                                    val sanctumDb = remember {
                                                        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(sanctumCtx.applicationContext)
                                                    }
                                                    val sanctumDao = remember(sanctumDb) { sanctumDb.sanctumEventDao() }
                                                    val auguryFlowForPage7 = remember(sanctumDao) { sanctumDao.auguryUnlockedFlow() }
                                                    val firstAuguryFiredForPage7 by auguryFlowForPage7.collectAsStateWithLifecycle(initialValue = false)
                                                    // §SF1-carried reliquarium unlock sentinel — sourced from
                                                    // sanctum_events (carried table) via reliquariumUnlockedFlow.
                                                    val reliquariumUnlockedFlow = remember(sanctumDao) { sanctumDao.reliquariumUnlockedFlow() }
                                                    val reliquariumUnlocked by reliquariumUnlockedFlow.collectAsStateWithLifecycle(initialValue = false)
                                                    // ReliquariumPreferenceStore: dot-discovery bitmap for page VII.
                                                    val reliquariumStore = remember {
                                                        com.voxmachinaaudio.player.data.reliquarium.ReliquariumPreferenceStore.from(sanctumCtx)
                                                    }
                                                    val reliquariumDotsFound by reliquariumStore.reliquariumDotsFoundBitmap
                                                        .collectAsStateWithLifecycle(initialValue = 0)
                                                    // SanctumWriter singleton — drives the join-completion unlock sentinel write.
                                                    val sanctumWriter = remember {
                                                        com.voxmachinaaudio.player.data.sanctum.SanctumWriter.getInstance(sanctumCtx.applicationContext)
                                                    }

                                                    com.voxmachinaaudio.player.ui.screens.SanctumScreen(
                                                        onBack = {
                                                            if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.Sanctum.route) {
                                                                settingsNavController.popBackStack()
                                                            }
                                                        },
                                                        showWelcomeDialog = showWelcome,
                                                        // Suppress the welcome AlertDialog while the Veil-Welding
                                                        // overlay is still splitting — otherwise it floats above
                                                        // the parting facade halves in its own platform Window.
                                                        weldActive = veilWeldingActive,
                                                        // previewMode left at default `false`. 
                                                        // the BuildConfig.DEBUG-gated fake-data render created a
                                                        // doctrinal mismatch — debug listeners saw FakeSanctumData
                                                        // on screen but Unfurl / Preserve sealed against REAL
                                                        // (often empty) DAO state. "What you see is not what you
                                                        // sign" was a footgun. FakeSanctumData itself is kept in
                                                        // source as cold-storage for ad-hoc layout review — flip
                                                        // this to `true` manually in a one-off branch if needed.
                                                        //
                                                        sanctumUnlocked = sanctumUnlockedForPage7,
                                                        firstAuguryFired = firstAuguryFiredForPage7,
                                                        reliquariumDotsFoundBitmap = reliquariumDotsFound,
                                                        // Suspend lambda — invoked via scope.launch {} inside ChapterThresholdPage.
                                                        onDotFound = { bitIndex ->
                                                            reliquariumStore.setDotFound(bitIndex)
                                                        },
                                                        // §SF1-carried unlock sentinel.
                                                        reliquariumUnlocked = reliquariumUnlocked,
                                                        // Tap-join-complete callback — writes the one-shot sentinel via
                                                        // SanctumWriter (idempotent; TOCTOU-safe via db.withTransaction).
                                                        // The DB sentinel retains the name `reliquarium_traced` for
                                                        // schema stability.
                                                        onSealJoined = {
                                                            sanctumWriter.recordReliquariumTraced()
                                                        },
                                                        // DEBUG-only re-arm affordance — deletes the reliquarium sentinel so the
                                                        // join puzzle and glow can be retested without a fresh install.
                                                        // The BuildConfig.DEBUG guard in ChapterThresholdPage ensures the
                                                        // long-press that calls this is never composed in a release build —
                                                        // this lambda is wired but structurally unreachable in release.
                                                        // debug re-arm affordance.
                                                        onDebugRearm = {
                                                            sanctumWriter.debugRearmReliquarium()
                                                        },
                                                    )
                                                }
                                                composable(Screen.AdvancedDiagnostics.route) {
                                                    serviceConnection.service?.engine?.let { eng ->
                                                        // This screen
                                                        // holds playbackVm (unlike AdvancedDiagnosticsScreen itself),
                                                        // so the suspend measuredSourceProvenance(id, source) call is
                                                        // hosted here and threaded down as a pure-input param —
                                                        // mirrors the loudnessCoverageSnapshot precedent below.
                                                        val currentSongForLufs by playbackVm.currentSong.collectAsStateWithLifecycle()
                                                        val normSourceForLufs by playbackVm.normalizationSource.collectAsStateWithLifecycle()
                                                        val rgSinkForLufs by playbackVm.rgSink.collectAsStateWithLifecycle()
                                                        val leverMaxForLufs by playbackVm.digitalLeverMax.collectAsStateWithLifecycle()
                                                        val measuredSourceProvenanceForLufs by androidx.compose.runtime.produceState<com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance?>(
                                                            initialValue = null,
                                                            currentSongForLufs?.id,
                                                            normSourceForLufs,
                                                            rgSinkForLufs,
                                                            leverMaxForLufs,
                                                        ) {
                                                            value = currentSongForLufs?.id?.let {
                                                                playbackVm.measuredSourceProvenance(it, normSourceForLufs)
                                                            }
                                                        }
                                                        AdvancedDiagnosticsScreen(
                                                            diagnosticsFlow = eng.playbackDiagnostics,
                                                            // The build's own policy for the "Session policy" line (the witness).
                                                            sessionStructural = playbackVm.staticDiagnostics.collectAsStateWithLifecycle().value.structural,
                                                            // Merged pipeline-diag flow for heretical sections.
                                                            pipelineDiagFlow = playbackVm.pipelineDiagnosticsFlow,
                                                            hereticalActive = playbackVm.fidelityPolicy.collectAsStateWithLifecycle().value.isHeretical(),
                                                            hereticalClipCounts = playbackVm.hereticalClipCounts.collectAsStateWithLifecycle().value,
                                                            // Non-DSD envelope
                                                            // hydration source for the two-path Elvis derivation in
                                                            // the SOURCE / RENDER section (§Mixed Provenance).
                                                            currentSongFlow = playbackVm.currentSong,
                                                            onBack = { if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.AdvancedDiagnostics.route) settingsNavController.popBackStack() },
                                                            onExport = {
                                                                val diag = eng.playbackDiagnostics.value
                                                                val diagText = buildDiagnosticsText(
                                                                    diag,
                                                                    eng.postSetCurDelayOverrideMs,
                                                                    eng.hvcSetCurLogFlow.value,
                                                                    eng.postSetInterfaceDelayOverrideMs,
                                                                    useLiveClipCounts = playbackVm.fidelityPolicy.value.isHeretical(),
                                                                    liveClipCounts = playbackVm.hereticalClipCounts.value,
                                                                    hereticalTemperedStage = if (playbackVm.fidelityPolicy.value.isHeretical()) {
                                                                        com.voxmachinaaudio.player.ui.viewmodel.hereticalStageExportSummary(
                                                                            com.voxmachinaaudio.player.ui.viewmodel.hereticalStageTruthOf(playbackVm.pipelineDiagnosticsFlow.value),
                                                                        )
                                                                    } else null,
                                                                )
                                                                val crashLog = readCrashLog(this@MainActivity)
                                                                val text = if (crashLog != null) {
                                                                    diagText + "\n\n[CRASH LOG]\n" + crashLog
                                                                } else {
                                                                    diagText + "\n\n[CRASH LOG]\nNo crash data captured."
                                                                }
                                                                val intent = Intent(Intent.ACTION_SEND).apply {
                                                                    type = "text/plain"
                                                                    putExtra(Intent.EXTRA_SUBJECT, "Vox Machina Diagnostics")
                                                                    putExtra(Intent.EXTRA_TEXT, text)
                                                                }
                                                                startActivity(Intent.createChooser(intent, "Export Diagnostics"))
                                                            },
                                                            loudnessCoverageSnapshot = playbackVm.loudnessCoverageSnapshot.collectAsStateWithLifecycle().value,
                                                            loudnessAcquisitionEnabled = playbackVm.acquisitionEnabled.collectAsStateWithLifecycle().value,
                                                            measuredSourceProvenance = measuredSourceProvenanceForLufs,
                                                            // SNC: SSDP discovery status row — visible only when the
                                                            // network module is configured (params non-null).
                                                            // This section is an OBSERVER, not a
                                                            // session consumer — it reads scanStatus/count StateFlows
                                                            // passively and must NOT acquire a NetworkBrowseSession
                                                            // (opening diagnostics must never start discovery).
                                                            ssdpScanStatus = (application as? VoxMachinaApplication)
                                                                ?.networkModule?.discoveryManager?.scanStatus,
                                                            ssdpSourceCount = (application as? VoxMachinaApplication)
                                                                ?.networkModule?.sourceCoordinator?.networkSourceCountFlow,
                                                        )
                                                    }
                                                }
                                                // State sourced from the same stores as AdvancedDiagnostics.
                                                composable(Screen.ArtificersAnnex.route) {
                                                    serviceConnection.service?.engine?.let { eng ->
                                                        val forgeStore = remember { com.voxmachinaaudio.player.persistence.PlaybackStateStore(this@MainActivity) }
                                                        val dsdOverrideStore = remember { com.voxmachinaaudio.player.persistence.DsdOverrideStore(this@MainActivity) }

                                                        val whetstoneOverrideStore = remember { com.voxmachinaaudio.player.persistence.WhetstoneOverrideStore(this@MainActivity) }
                                                        val daemonConfigStore = remember { com.voxmachinaaudio.player.persistence.BoundMaledictionConfigStore(this@MainActivity, this@MainActivity.lifecycleScope) }
                                                        val forgeScope = rememberCoroutineScope()
                                                        val forgeDelay by forgeStore.postSetCurDelayMs
                                                            .collectAsStateWithLifecycle(initialValue = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_POST_SET_CUR_DELAY_MS)
                                                        val forgeReservoir by forgeStore.reservoirSizeMb
                                                            .collectAsStateWithLifecycle(initialValue = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_RESERVOIR_SIZE_MB)
                                                        val forgePostSetIfaceDelay by forgeStore.postSetInterfaceDelayMs
                                                            .collectAsStateWithLifecycle(initialValue = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS)
                                                        val forgeSetIfaceRetry by forgeStore.setInterfaceRetryCount
                                                            .collectAsStateWithLifecycle(initialValue = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT)
                                                        val forgeForceIfaceReset by forgeStore.forceIfaceReset
                                                            .collectAsStateWithLifecycle(initialValue = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_FORCE_IFACE_RESET)
                                                        val daemonEnabled by daemonConfigStore.enabled.collectAsStateWithLifecycle()
                                                        val diagnosticsState = eng.playbackDiagnostics.collectAsStateWithLifecycle()
                                                        val deviceVid = diagnosticsState.value.device?.vendorId
                                                        val devicePid = diagnosticsState.value.device?.productId
                                                        val dsdOverrideState = if (deviceVid != null && devicePid != null) {
                                                            dsdOverrideStore.observeOverride(deviceVid, devicePid)
                                                                .collectAsStateWithLifecycle(initialValue = com.voxmachinaaudio.player.audio.device.DsdTransportOverride.DEFAULT)
                                                        } else {
                                                            remember { mutableStateOf(com.voxmachinaaudio.player.audio.device.DsdTransportOverride.DEFAULT) }
                                                        }

                                                        // Whetstone mode (The Burr = no dither) — per-DAC, false (Honed) when no DAC.
                                                        val whetstoneRawTruncation: Boolean = if (deviceVid != null && devicePid != null) {
                                                            whetstoneOverrideStore.observe(deviceVid, devicePid)
                                                                .collectAsStateWithLifecycle(initialValue = false).value
                                                        } else false
                                                        // The Movement: playback state from the shared PlaybackViewModel.
                                                        // Zero coupling to NowPlayingScreen — same VM, different observer.
                                                        // collectAsStateWithLifecycle matches NowPlayingScreen convention:
                                                        // suspends collection when the lifecycle drops below STARTED.
                                                        val annexIsSessionActive by playbackVm.isSessionActive.collectAsStateWithLifecycle()
                                                        val annexIsPaused by playbackVm.isPaused.collectAsStateWithLifecycle()
                                                        val annexPositionMs by playbackVm.positionMs.collectAsStateWithLifecycle()
                                                        val annexDurationMs by playbackVm.durationMs.collectAsStateWithLifecycle()
                                                        val annexWideInputs by settingsVm.wideTargetInputs.collectAsStateWithLifecycle()
                                                        // The build's own policy for the Annex's witnesses (the reel): the classification snapshot, via the one channel.
                                                        val annexStructural = playbackVm.staticDiagnostics.collectAsStateWithLifecycle().value.structural
                                                        ArtificersAnnexScreen(
                                                            diagnosticsFlow = eng.playbackDiagnostics,
                                                            onBack = { if (settingsNavController.currentBackStackEntry?.destination?.route == Screen.ArtificersAnnex.route) settingsNavController.popBackStack() },
                                                            isPlaying = annexIsSessionActive && !annexIsPaused,
                                                            positionMs = annexPositionMs,
                                                            durationMs = annexDurationMs,
                                                            onPlayPause = { playbackVm.togglePlayPause() },
                                                            postSetCurDelayMs = forgeDelay,
                                                            onPostSetCurDelayChanged = { newDelay ->
                                                                forgeScope.launch { forgeStore.setPostSetCurDelayMs(newDelay) }
                                                            },
                                                            reservoirSizeMb = forgeReservoir,
                                                            onReservoirSizeChanged = { sizeMb ->
                                                                forgeScope.launch { forgeStore.setReservoirSizeMb(sizeMb) }
                                                            },
                                                            postSetInterfaceDelayMs = forgePostSetIfaceDelay,
                                                            onPostSetInterfaceDelayChanged = { newDelay ->
                                                                forgeScope.launch { forgeStore.setPostSetInterfaceDelayMs(newDelay) }
                                                            },
                                                            setInterfaceRetryCount = forgeSetIfaceRetry,
                                                            onSetInterfaceRetryCountChanged = { newCount ->
                                                                forgeScope.launch { forgeStore.setSetInterfaceRetryCount(newCount) }
                                                            },
                                                            forceIfaceReset = forgeForceIfaceReset,
                                                            onForceIfaceResetChanged = { enabled ->
                                                                forgeScope.launch { forgeStore.setForceIfaceReset(enabled) }
                                                            },
                                                            dsdOverride = dsdOverrideState.value,
                                                            onDsdOverrideChanged = { newOverride ->
                                                                if (deviceVid != null && devicePid != null) {
                                                                    forgeScope.launch {
                                                                        dsdOverrideStore.saveOverride(deviceVid, devicePid, newOverride)
                                                                    }
                                                                }
                                                            },
                                                            daemonEnabled = daemonEnabled,
                                                            onDaemonEnabledChanged = { enabled ->
                                                                forgeScope.launch { daemonConfigStore.setEnabled(enabled) }
                                                            },
                                                            whetstoneRawTruncation = whetstoneRawTruncation,
                                                            // ── Strike — the Whetstone ──
                                                            // Synchronous live-push BEFORE rebuild (no stale-snapshot
                                                            // race on the dominant classify path).
                                                            onAnnexStrike = { rawTruncation ->
                                                                // 1. Whetstone live-push (synchronous).
                                                                eng.setWhetstoneRawTruncation(rawTruncation)
                                                                // 2. Persist to the per-DAC store (async).
                                                                if (deviceVid != null && devicePid != null) {
                                                                    forgeScope.launch {
                                                                        whetstoneOverrideStore.save(deviceVid, devicePid, rawTruncation)
                                                                    }
                                                                }
                                                                // 3. Regime rebuild (rides the Patient-Teardown path).
                                                                val whetstoneLabel = if (rawTruncation) "Burr" else "Honed"
                                                                eng.requestRegimeRebuild("Annex Strike → $whetstoneLabel")
                                                            },
                                                            // ── The Wide output choice: the depth the Whetstone's Burr acts on under Wide ──
                                                            wideTarget = annexWideInputs.takeIf { it.ready }?.stored?.target,
                                                            wideRefusedRatesHz = annexWideInputs.refusedRatesHz,
                                                            sessionStructural = annexStructural,
                                                        )
                                                    }
                                                }
                                            } // end settingsNavController NavHost
                                            NavTab.Playlists -> {
                                                // orientation-gated two-pane. Portrait
                                                // (and narrow-landscape, e.g. a small multi-window split on a
                                                // landscape tablet) render PlaylistsNarrowNav completely
                                                // unchanged (byte-identical — it IS the earlier NavHost,
                                                // only moved into its own function so it can be called from both
                                                // branches without duplicating ~150 lines of Augury wiring).
                                                //
                                                // `LocalVoxDimensions.current.orientation` is the
                                                // orientation-reachability deliverable:
                                                // VoxDimensions now stores its own VoxOrientation, so this branch
                                                // doesn't need a second CompositionLocal or a fresh
                                                // LocalConfiguration read (that would be the F4b anti-pattern).
                                                val playlistsVoxDims = LocalVoxDimensions.current
                                                var playlistPaneSelectionKey by rememberSaveable {
                                                    androidx.compose.runtime.mutableStateOf<String?>(null)
                                                }
                                                // The export selection mode and its selection are ONE
                                                // saveable value, hoisted beside the pane selection so both hosts (two-pane and single-pane) share
                                                // it and it survives rotation, process death, the narrow <-> two-pane switch and the system
                                                // picker. null = mode off; a list, even an empty one, = mode on. ALWAYS replaced, never mutated
                                                // in place (ExportSelection returns a new list), or recomposition would miss the toggle.
                                                var exportSelection by rememberSaveable {
                                                    androidx.compose.runtime.mutableStateOf<ArrayList<String>?>(null)
                                                }
                                                // The folder picker and the create dialog are a
                                                // host-hoisted LAYER, not a navigation destination (a two-pane host has no NavHost to put
                                                // one in). Its five saved fields (open flag, drill path, chosen folder, the switch, the typed name) sit beside the export selection, shared by both hosts, so
                                                // the picker survives rotation, the narrow <-> two-pane switch, a tab swap and process death.
                                                val rootedFlow = rememberRootedFlowState()

                                                if (playlistsVoxDims.orientation != VoxOrientation.Landscape) {
                                                    // Portrait: zero measurement, zero wrapper — the exact
                                                    // earlier composable tree. Rendering is unchanged
                                                    // onRecordSelection is a write-on-tap side
                                                    // effect only — see PlaylistsNarrowNav's KDoc.
                                                    PlaylistsNarrowNav(
                                                        playbackVm = playbackVm,
                                                        playlistsNavController = playlistsNavController,
                                                        onTabTap = { tab -> onTabTap(tab) },
                                                        onShowNowPlaying = { onShellTap(ShellOverlay.NowPlaying) },
                                                        onRecordSelection = { key -> playlistPaneSelectionKey = key },
                                                        exportSelection = exportSelection,
                                                        onExportSelectionChange = { exportSelection = it },
                                                        rootedFlow = rootedFlow,
                                                    )
                                                } else {
                                                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                                        val windowWidthDp = maxWidth.value.toInt()
                                                        val paneDecision = remember(windowWidthDp) {
                                                            com.voxmachinaaudio.player.ui.layout.decideTwoPane(
                                                                windowWidthDp,
                                                                com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.Playlists,
                                                            )
                                                        }
                                                        val isTwoPane = paneDecision is com.voxmachinaaudio.player.ui.layout.TwoPaneDecision.TwoPane

                                                        // Rotation/resize mapping (documented one-directional
                                                        // by design): the first frame a
                                                        // NavHost-driven single pane (portrait, OR a narrow-landscape
                                                        // multi-window collapse) transitions into two-pane, adopt
                                                        // whatever detail the back stack was sitting on as the pane
                                                        // selection, then pop the stack back to the list root so the
                                                        // left pane's own NavHost renders the list — selection now
                                                        // drives the right pane, not a pushed destination. The
                                                        // reverse transition (two-pane -> portrait/narrow) intentionally
                                                        // always resolves to the list: simplest-correct,
                                                        // and nothing is unreachable — the list still reaches
                                                        // every detail in one tap.
                                                        //
                                                        // This
                                                        // effect remains for the LIVE transition (a back-stack pop
                                                        // mid-composition, still on the nav-pushed destination this
                                                        // frame) — it is NOT the persistence mechanism. Persistence
                                                        // across process death / rotation now comes from write-on-tap
                                                        // (every PlaylistsRoute tap site writes
                                                        // playlistPaneSelectionKey directly, in both modes — see
                                                        // PlaylistsRoute's onRecordSelection), so a saved selection
                                                        // survives even when this effect never runs (e.g. app started
                                                        // directly into two-pane after a rotation, with no live
                                                        // single-pane->two-pane transition to observe).
                                                        //
                                                        // The route->selection mapping itself is the pure, JVM-testable
                                                        // adoptPaneSelection (see its KDoc, above PlaylistsNarrowNav).
                                                        LaunchedEffect(isTwoPane) {
                                                            if (!isTwoPane) return@LaunchedEffect
                                                            val entry = playlistsNavController.currentBackStackEntry
                                                            val route = entry?.destination?.route
                                                            val adopted = adoptPaneSelection(
                                                                route = route,
                                                                id = entry?.arguments?.getString("id"),
                                                                slug = entry?.arguments?.getString(
                                                                    com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_SLUG,
                                                                ),
                                                                dayKey = entry?.arguments?.getString(
                                                                    com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_DAY_KEY,
                                                                ),
                                                                title = entry?.arguments?.getString(
                                                                    com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_TITLE,
                                                                ),
                                                            )
                                                            if (adopted != null) {
                                                                playlistPaneSelectionKey = adopted.encode()
                                                            }
                                                            if (route == Screen.PlaylistDetail.route ||
                                                                route == Screen.RootedDetail.route ||
                                                                route == com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.route
                                                            ) {
                                                                playlistsNavController.popBackStack(Screen.Playlists.route, inclusive = false)
                                                            }
                                                        }

                                                        if (isTwoPane) {
                                                            val paneSelection = remember(playlistPaneSelectionKey) {
                                                                PlaylistPaneSelection.decode(playlistPaneSelectionKey)
                                                            }
                                                            com.voxmachinaaudio.player.ui.layout.TwoPaneHost(
                                                                spec = com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.Playlists,
                                                                orientation = playlistsVoxDims.orientation,
                                                                left = {
                                                                    PlaylistsRoute(
                                                                        viewModel = playbackVm,
                                                                        navController = playlistsNavController,
                                                                        onSelectBitPerfect = {
                                                                            playlistPaneSelectionKey = PlaylistPaneSelection.BitPerfect.encode()
                                                                        },
                                                                        onSelectManual = { playlistId ->
                                                                            playlistPaneSelectionKey = PlaylistPaneSelection.Manual(playlistId).encode()
                                                                        },
                                                                        onSelectRooted = { scrollId ->
                                                                            playlistPaneSelectionKey = PlaylistPaneSelection.Rooted(scrollId).encode()
                                                                        },
                                                                        onSelectAugury = { card ->
                                                                            playlistPaneSelectionKey =
                                                                                PlaylistPaneSelection.Augury(card.slug, card.dayKey, card.title).encode()
                                                                        },
                                                                        exportSelection = exportSelection,
                                                                        onExportSelectionChange = { exportSelection = it },
                                                                        rootedFlow = rootedFlow,
                                                                    )
                                                                },
                                                                right = {
                                                                    PlaylistPaneDetailRoute(
                                                                        playbackVm = playbackVm,
                                                                        selection = paneSelection,
                                                                        playlistsNavController = playlistsNavController,
                                                                        onTabTap = { tab -> onTabTap(tab) },
                                                                        onShowNowPlaying = { onShellTap(ShellOverlay.NowPlaying) },
                                                                        rootedFlow = rootedFlow,
                                                                        // A kept copy replaces the folder playlist in the pane; a missing one falls to DEFAULT.
                                                                        onSelectManual = { id ->
                                                                            playlistPaneSelectionKey = PlaylistPaneSelection.Manual(id).encode()
                                                                        },
                                                                        onSelectDefault = {
                                                                            playlistPaneSelectionKey = PlaylistPaneSelection.DEFAULT.encode()
                                                                        },
                                                                    )
                                                                },
                                                            )
                                                        } else {
                                                            // Narrow-landscape multi-window collapse — same
                                                            // nav-push behavior as portrait, incl. write-on-tap.
                                                            PlaylistsNarrowNav(
                                                                playbackVm = playbackVm,
                                                                playlistsNavController = playlistsNavController,
                                                                onTabTap = { tab -> onTabTap(tab) },
                                                                onShowNowPlaying = { onShellTap(ShellOverlay.NowPlaying) },
                                                                onRecordSelection = { key -> playlistPaneSelectionKey = key },
                                                                exportSelection = exportSelection,
                                                                onExportSelectionChange = { exportSelection = it },
                                                                rootedFlow = rootedFlow,
                                                            )
                                                        }
                                                    }
                                                }
                                            } // end NavTab.Playlists
                                        }
                                    } // end SaveableStateProvider
                                } // end Crossfade
                                ShellOverlay.NowPlaying -> {
                                    // Site 1 — true cross-tab navigate to specific Library destination. Clear-first via goToTabRoute. Library's prior depth is intentionally dropped.
                                    // fourth host
                                    // of the AddToPlaylistPickerWithPrompt pattern, mirroring
                                    // the Artist Route host shape (manualPlaylists collect +
                                    // songsToAddToPlaylist state + AddToPlaylistPickerWithPrompt
                                    // mount; see ArtistDetailRoute for the precedent).
                                    val manualPlaylists by playbackVm.manualPlaylists.collectAsStateWithLifecycle()
                                    var songsToAddToPlaylist by remember { mutableStateOf<List<Song>?>(null) }
                                    // S: the debug-only preview harness
                                    // frames the standalone screen and supplies its fixture feed. With the
                                    // harness gate false (always, in release) the frame just calls its
                                    // content with a null feed. The embedded pane never gets one.
                                    VerseHarnessFrame { verseFeed ->
                                    NowPlayingScreen(
                                        viewModel = playbackVm,
                                        verse = verseFeed,
                                        // The bar's footprint the content now reaches under (the Scaffold's own
                                        // measurement, `innerPadding.bottom`); 0 everywhere but LUMINOUS (and a chevron
                                        // exit's fade-out; on a player close it is 0 from the first frame).
                                        bottomReach = if (luminousReaching) innerPadding.calculateBottomPadding() else 0.dp,
                                        luminousProgressSource = luminousReachProgressState,
                                        onNavigateToAlbum = { albumId ->
                                            // Cantor Obscura library-icon navigation — ALBUM mode:
                                            // opens the album detail page for the album currently
                                            // displayed in the obscura. `goToTabRoute` clears Library
                                            // to root first, then pushes the specific destination.
                                            // Uri-encoding rationale: album_detail uses a
                                            // numeric ID path segment — no encoding concern here.
                                            goToTabRoute(NavTab.Library, "album_detail/$albumId")
                                        },
                                        onNavigateToArtist = { artistName ->
                                            // Cantor Obscura library-icon navigation — ARTIST mode.
                                            // `android.net.Uri.encode` is the path-segment-correct encoder;
                                            // Nav-Compose decodes path segments via `Uri.decode` (percent-only),
                                            // so the form-encoder `URLEncoder.encode` is WRONG here — it
                                            // emits space→'+' and '+'→'%2B', and the percent-only decoder
                                            // leaves the literal '+' chars in place, after which any further
                                            // form-decode collapses them all to spaces ("Love Live Life+One"
                                            // → "Love Live Life One"). Original Invariant 6 cohort (AC/DC,
                                            // Sunn O))), Godspeed You! Black Emperor) remains correctly
                                            // handled — both encoders percent-encode '/'. Path-segment vs
                                            // query-param decoder asymmetry:
                                            // path segment → `Uri.encode` (percent-only);
                                            // query parameter → `URLEncoder.encode` OR `Uri.encode` (both
                                            // round-trip via Nav's `Uri.getQueryParameter` form-decode).
                                            // Mirror of the canonical caller at LibraryScreen onArtistTap.
                                            goToTabRoute(NavTab.Library, "artist_detail/${android.net.Uri.encode(artistName)}")
                                        },
                                        onAddCurrentSongToPlaylist = { song ->
                                            songsToAddToPlaylist = listOf(song)
                                        },
                                    )
                                    } // close VerseHarnessFrame

                                    AddToPlaylistPickerWithPrompt(
                                        showFor = songsToAddToPlaylist,
                                        playlists = manualPlaylists,
                                        viewModel = playbackVm,
                                        onDismiss = { songsToAddToPlaylist = null },
                                    )
                                }
                                ShellOverlay.Dsp -> DspRoute(
                                    viewModel = playbackVm,
                                    // The soft gate's link. Cross-tab navigate
                                    // to Loudness Measurement through `goToTabRoute`, with the return armed: `dspReturn` goes
                                    // to 1 here and to 2 when Loudness Measurement is reached, and Back to the Settings root
                                    // while armed reopens DSP on the BassPrint pill (`TabRouteHandoff`'s destination listener).
                                    onOpenLoudnessManagement = {
                                        dspTab = DSP_TAB_BENEDICTION
                                        dspReturn = 1
                                        goToTabRoute(NavTab.Settings, Screen.LoudnessManagement.route)
                                    },
                                    // The gated line's way out and the leftover note's tap-through (the give-back dialog and its "Turn on" are gone).
                                    // Opens the Settings root, where the normalization toggles (and their consent flow) live, and arms the BassPrint return (`dspReturn` = 1):
                                    // Back from the Settings root reopens DSP on the BassPrint pill (the BackHandler beside `TabRouteHandoff`).
                                    onOpenNormalizationSettings = {
                                        dspTab = DSP_TAB_BENEDICTION
                                        dspReturn = 1
                                        goToTabRoute(NavTab.Settings, Screen.Settings.route)
                                    },
                                    selectedTab = dspTab,
                                    onTabSelected = { dspTab = it },
                                    onOpenTuningStudio = {
                                        // Tuning Studio —
                                        // arm the guard SYNCHRONOUSLY here, at the
                                        // entry trigger, mirroring `onTriggerVeilWelding`'s pre-arm
                                        // (the comment above) —
                                        // this closes the sub-frame gap before
                                        // `DisposableEffect(studioOpen)` gets its first run. A plain
                                        // Activity field write has no Compose scheduling dependency,
                                        // so it takes effect immediately.
                                        studioOrientationPinActive = true
                                        // Phone-only force-rotate (Amendment III narrow exception) —
                                        // tablets (sw>=600dp) are already landscape-capable via the
                                        // standing F1 gate and need no override; the shell below just
                                        // presents fullscreen on whatever orientation they're already in.
                                        if (resources.configuration.smallestScreenWidthDp < 600) {
                                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                                        }
                                        studioOpen = true
                                    },
                                )
                            }
                            if (overlay == ShellOverlay.NowPlaying && shellTransition.targetState != ShellOverlay.NowPlaying) {
                                // VP-1: the leaving player's cover, a sibling over it that takes every press.
                                Box(Modifier.matchParentSize().swallowPresses())
                            }
                            } // per-child wrapper
                        }
                    }
                }

                if (veilWeldingActive) {
                    com.voxmachinaaudio.player.ui.screens.sanctum.VeilWelding(
                        capturedFacade = veilWeldingFacade,
                        modifier = Modifier.fillMaxSize(),
                        onComplete = {
                            veilWeldingActive = false
                            veilWeldingFacade = null
                        },
                    )
                }

                if (studioOpen) {
                    // Tuning Studio — fullscreen/modal/takeover shell. Rendered
                    // OUTSIDE the ShellOverlay AnimatedContent/tab tree (same layering
                    // approach as VeilWelding above) so it survives independent of
                    // `shellOverlay`/`currentTab` and paints over everything, including the
                    // bottom nav bar. `studioOpen = false` here is the ONLY writer that
                    // triggers `DisposableEffect(studioOpen)`'s release path (guard lowered +
                    // `applyOrientationGate` re-invoked against current config) — see that
                    // effect above for why no orientation constant is hardcoded at release.
                    //
                    // The Studio reads/writes the SAME PlaybackViewModel-level
                    // EqConfiguration StateFlow / updateEqConfiguration / applyEqNow that
                    // EqContent (below, `DspRoute` -> `EqContent`) wires into EqScreen — no
                    // second `bands` writer, no second Apply path. Sample-rate
                    // derivation is a verbatim mirror of EqContent's own `sessionSampleRate`
                    // (staticDiag.render != null -> pipelineCardRowsState.dspStageProcessingRateHz,
                    // else lastKnownOutputRateHz) — same reuse-at-the-boundary, not a second
                    // rate-derivation path.
                    val studioEqConfig by playbackVm.eqConfiguration.collectAsStateWithLifecycle()
                    val studioDspMutationEnabled by playbackVm.dspMutationEnabled.collectAsStateWithLifecycle()
                    val studioStaticDiag by playbackVm.staticDiagnostics.collectAsStateWithLifecycle()
                    val studioPipelineCardRowsState by playbackVm.pipelineCardRowsState.collectAsStateWithLifecycle()
                    val studioLastKnownRate by playbackVm.lastKnownOutputRateHz.collectAsStateWithLifecycle()
                    val studioSampleRateHz = if (studioStaticDiag.render != null) {
                        studioPipelineCardRowsState.dspStageProcessingRateHz
                    } else {
                        studioLastKnownRate
                    }
                    // Fix 3 — the Studio has no reachability into EqScreen's
                    // local AutoEQ-lock state; read the ViewModel-level mirror instead
                    // (see PlaybackViewModel.autoEqProfile KDoc).
                    val studioAutoEqProfile by playbackVm.autoEqProfile.collectAsStateWithLifecycle()
                    // Fix 2 — presets threaded through so the Studio's mode-switch/
                    // band-count confirm dialogs can reuse the shipped isDirty(...) check.
                    val studioPresets by playbackVm.eqPresets.collectAsStateWithLifecycle()
                    // SAME orientation-invariant predicate as
                    // the force-rotate decision above (`onOpenTuningStudio`), NOT
                    // voxDims.screenClass (which is derived from the POST-ROTATION
                    // landscape width and misroutes every forced-landscape phone to the
                    // tablet-portrait modal shell).
                    val studioIsPhoneFormFactor = resources.configuration.smallestScreenWidthDp < 600
                    // Honesty readout:
                    // the SAME `produceState(key1 = currentSong?.id)` idiom
                    // `AdvancedDiagnosticsScreen`'s `measuredSourceProvenance` read
                    // already uses (`MainActivity.kt:2238-2240`), reading the sibling
                    // `sourceTruePeakDbtp` suspend fn instead (dBTP, not LUFS — see
                    // that fn's own KDoc for why `measuredSourceProvenance`'s return
                    // shape doesn't carry the field this readout needs). Null when
                    // the current track is unassayed — never fabricated.
                    val studioCurrentSong by playbackVm.currentSong.collectAsStateWithLifecycle()
                    val studioDaoTruePeakDbtp by androidx.compose.runtime.produceState<Double?>(
                        initialValue = null,
                        key1 = studioCurrentSong?.id,
                    ) {
                        value = studioCurrentSong?.id?.let { playbackVm.sourceTruePeakDbtp(it) }
                    }
                    // Prefer the EXISTING live in-memory
                    // assay for the current track over the offline `LoudnessMeasurementDao`
                    // harvest, so the readout isn't null merely because the Charta assay
                    // hasn't been persisted yet. `assayResult` is track-scoped by
                    // construction (`observeAssayTrackChange` nulls it on track change,
                    // `AssayResult` carries no `songId` to gate on independently — see
                    // `AssayResult.kt` KDoc), so a non-null value here is already for
                    // `studioCurrentSong`. Gated on `sealed` (decode-complete —
                    // EI2, no interim data leak); `truePeakDbtp` is Tier-2 and
                    // null for DSD sources regardless, which correctly falls through to
                    // the DAO (also null) → "—". NEVER triggers `triggerAssay()` or any
                    // decode here — read-only preference between two existing sources.
                    val studioAssayResult by playbackVm.assayResult.collectAsStateWithLifecycle()
                    val studioSourceTruePeakDbtp: Double? =
                        studioAssayResult
                            ?.takeIf { it.sealed }
                            ?.truePeakDbtp
                            ?: studioDaoTruePeakDbtp
                    // Same shipped diagnostic field `AdvancedDiagnosticsScreen.kt:683`
                    // reads (`diag.eq.peakGainDb`); 0f when `eq` is null (EQ not
                    // instantiated — no active gain to estimate against).
                    val studioEqPeakGainDb = studioStaticDiag.eq?.peakGainDb ?: 0f
                    // Alteration Forbidden parity:
                    // the EXACT SAME derivation the EQ screen's own isBitPerfect param
                    // uses at every other call site in this file (the session lock base,
                    // `StaticDiagnostics.sessionPolicy`) — no second BP-derivation path.
                    // The lock base also holds under the MODULATED_DSD creed
                    // (processor chain refused) - refusesProcessorChain, the one posture predicate. The
                    // WORDS the lockout drives follow the holder (LocalLockedByCreed, provided at the root).
                    val studioIsBitPerfect = studioStaticDiag.sessionPolicy?.refusesProcessorChain() == true
                    com.voxmachinaaudio.player.ui.screens.studio.TuningStudioShell(
                        config = studioEqConfig,
                        onConfigChanged = { config, immediate -> playbackVm.updateEqConfiguration(config, immediate) },
                        sampleRateHz = studioSampleRateHz,
                        dspMutationEnabled = studioDspMutationEnabled,
                        isAutoEqLocked = studioAutoEqProfile != null,
                        presets = studioPresets,
                        isPhoneFormFactor = studioIsPhoneFormFactor,
                        isBitPerfect = studioIsBitPerfect,
                        onApplyEq = { playbackVm.applyEqNow() },
                        // Paint-loop responsiveness. Mid-stroke pushes
                        // now go through `previewEqConfiguration` — engine-only, coalesced,
                        // as before — WITHOUT writing `_eqConfiguration` (that StateFlow
                        // drives THIS composable's `config` param, so every raw motion
                        // sample would recompose the entire Studio shell + palette). The
                        // Studio renders the in-progress stroke from its own local
                        // `liveBands` override (StudioPaintCanvas); config only needs the
                        // committed value, which arrives once at stroke-end below.
                        onPaintConfigChanged = { config -> playbackVm.previewEqConfiguration(config) },
                        onPaintStrokeEnd = { config ->
                            playbackVm.updateEqConfiguration(config, immediate = true, deferMarkDirty = false)
                        },
                        sourceTruePeakDbtp = studioSourceTruePeakDbtp,
                        eqPeakGainDb = studioEqPeakGainDb,
                        modifier = Modifier.fillMaxSize(),
                        onClose = { studioOpen = false },
                    )
                }

                // Trigger + dialog mount. Rendered at
                // this same outer-scope sibling level as `veilWeldingActive`/
                // `studioOpen` above — OUTSIDE the ShellOverlay/tab tree, so it
                // paints identically regardless of which of the two mount sites
                // `quietSurfacePlayerOnScreen` (above, near the achieved-communion
                // toast) derived "on screen" from.
                com.voxmachinaaudio.player.ui.screens.QuietSurfaceTriggerHost(
                    playerOnScreen = quietSurfacePlayerOnScreen,
                    sessionActive = isPlaying,
                    seen = quietSurfaceSeen,
                    seenHydrated = quietSurfaceSeenHydrated,
                    shownThisProcess = quietSurfaceShownThisProcess,
                    onShowLatch = playbackVm::markQuietSurfaceShownThisProcess,
                    onDismiss = playbackVm::markQuietSurfaceSeen,
                )
                // The pins-retired notice, a dismiss-only dialog shown while
                // PINS_RETIRED heads the persisted notice set and acknowledged ONLY on dismissal.
                val noticeHead by playbackVm.creedConsumedNotice.collectAsStateWithLifecycle()
                com.voxmachinaaudio.player.ui.dialogs.PinsRetiredNoticeHost(
                    head = noticeHead,
                    readPins = playbackVm::pinsRetiredNoticePins,
                    onAcknowledge = {
                        playbackVm.acknowledgeCreedConsumedNotice(com.voxmachinaaudio.player.common.CreedConsumedCause.PINS_RETIRED)
                    },
                )
                } // end Box
                } // CompositionLocalProvider
            }
        }
    }

    override fun onDestroy() {
        serviceConnection.unbind(this)
        boundService = null
        super.onDestroy()
    }

    /**
     * Handles the Last.fm OAuth deep-link callback — shared between the cold-start
     * (`onCreate`) and warm-start (`onNewIntent`) paths.
     *
     * **Cold-start (A14):** Android kills the process during the browser step.
     * On browser-return, Android delivers a fresh `onCreate` with the callback intent
     * via `getIntent()`. `onNewIntent` is NOT called. This helper is invoked from both
     * sites so the pending token in keystore is never stranded.
     *
     * **Warm-start:** MainActivity is `singleTask`; an incoming URI matching this
     * Last.fm callback (`LastFmAuthHelper.LASTFM_CALLBACK_URI`) foregrounds the
     * existing instance via `onNewIntent`. This helper handles that path identically.
     *
     */
    private suspend fun handleLastFmCallback() {
        val pendingToken =
            com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
                .loadPendingRequestToken(applicationContext)
        if (pendingToken == null) {
            android.util.Log.w(
                "VoxScrobble",
                "Last.fm callback: no pending request token — short-circuit no-op.",
            )
            com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
                .clearPendingRequestToken(applicationContext)
            return
        }
        try {
            val apiClient = com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient(
                com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient.BUILD_API_KEY,
                com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient.BUILD_API_SECRET,
            )
            val authHelper = com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmAuthHelper(apiClient)
            val session = authHelper.completeAuth(pendingToken)
            com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore.storeSessionKey(
                applicationContext, session.sessionKey,
            )
            com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore.storeUsername(
                applicationContext, session.username,
            )
            com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
                .clearPendingRequestToken(applicationContext)
            lastFmAuthenticated = true
            lastFmUsername = session.username
            lastFmError = null
            val stateStore = com.voxmachinaaudio.player.persistence.PlaybackStateStore(applicationContext)
            stateStore.setLastFmEnabled(true)
            android.util.Log.i(
                "VoxScrobble",
                "Last.fm auth completed: username=${session.username} — session key stored, enabled.",
            )
        } catch (e: Exception) {
            // Granular user-facing messages keyed to Last.fm error codes.
            // Per https://www.last.fm/api/errorcodes only code 14 is documented for the
            // auth.getSession round-trip; code 4 covers generic auth failures. Code 15
            // ("not available for streaming") is content-flow, NOT auth-flow — removed.
            val code = (e as? com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiException)?.code
            android.util.Log.w(
                "VoxScrobble",
                "Last.fm auth failed: code=$code message=${e.message}",
            )
            lastFmError = when {
                e is com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiException && e.code == 4 ->
                    "Last.fm authorization failed — please approve on the Last.fm site and try again."
                e is com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiException && e.code == 14 ->
                    "Last.fm token not authorized or already used — please try connecting again."
                else -> "Last.fm connection failed: ${e.message}"
            }
            com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
                .clearPendingRequestToken(applicationContext)
        }
    }

    /**
     * Handles the Last.fm OAuth deep-link callback on warm-start (process already alive).
     *
     * MainActivity is `singleTask`, so an incoming URI matching the Last.fm callback
     * (`LastFmAuthHelper.LASTFM_CALLBACK_URI`) foregrounds the existing instance and calls
     * this method. Cold-start (process-kill
     * during browser step) is handled in `onCreate` via the same [handleLastFmCallback] helper.
     *
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // capture widget dest BEFORE OAuth guard.
        // Widget-origin Intents carry "vox.widget.dest" extra, not a data URI,
        // so the OAuth guard below would drop them silently without this call.
        captureWidgetDest(intent)
        val data = intent.data ?: return
        if (data.scheme == lastFmCallback.scheme && data.host == lastFmCallback.host) {
            lifecycleScope.launch { handleLastFmCallback() }
        }
    }

    /**
     * The capture half of the share craft. The craft's process-lived owner
     * (`ShareWitnessCraft`, Amendment B; reached through the view model's forwards) posts a pending render when the
     * snapshot, the Assay and the prerendered bitmaps are in hand; this takes it with one compare-and-set (a take
     * already made yields nothing), captures the card with this Activity's window, and hands the captured card bitmap
     * and the snapshot's cover, or the throwable that stopped the capture, back in one non-suspending call: the owner
     * finishes the card (the backdrop laid under it, off the main thread), writes the file on the application
     * context, fires the toast and returns to idle. Runs only while RESUMED (the caller's `repeatOnLifecycle`); a pause
     * or destruction mid-capture arrives as a cancellation, and the owner re-pends the same request for the next
     * resumed Activity (no toast); once captured, the card is the owner's and no longer reaches this collect, nor does
     * this Activity's end or its view model's clear. (Orientation changes are handled by the manifest's
     * `configChanges`, so a rotation does not recreate this Activity.)
     */
    private suspend fun renderPendingShareCards(vm: PlaybackViewModel) {
        vm.shareCraft.collect { craft ->
            if (craft is com.voxmachinaaudio.player.share.ShareCraft.Pending) {
                val request = vm.takeShareRender() ?: return@collect
                val card = try {
                    com.voxmachinaaudio.player.share.ShareWitnessRenderer.captureCard(this, request)
                } catch (t: Throwable) {
                    vm.completeShareRender(Result.failure(t), null)
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    return@collect
                }
                vm.completeShareRender(Result.success(card), request.snapshot.cover)
            }
        }
    }

    /**
     * Manual-return fallback for the Last.fm OAuth flow.
     *
     * Last.fm's `cb=` redirect parameter only fires if the callback URL is registered
     * with the API key on Last.fm's developer page. Without that registration (the
     * common case for a fresh API key), the user authorizes on Last.fm's site and is
     * shown a "You have authorized..." page — Last.fm does NOT redirect back to our
     * custom scheme, so [onNewIntent] never fires. The user manually returns to the
     * app, and without a recovery path their pending request token would sit stranded
     * in the keystore forever (the double-tap guard in `onLastFmConnectClick` then
     * blocks any retry).
     *
     * This [onResume] override is the bulletproof fallback: whenever the activity
     * returns to the foreground AND a pending request token exists, attempt
     * [handleLastFmCallback]. The helper is idempotent — if [onNewIntent] already
     * consumed the pending (the redirect did fire), this short-circuits in the
     * `pendingToken == null` branch.
     *
     * Behavioral matrix:
     * - Last.fm redirects (cb URL registered): `onNewIntent` fires first, completes
     *   auth, clears pending. This `onResume` poll sees no pending, no-op.
     * - Last.fm does NOT redirect (cb URL not registered, the common case for a fresh
     *   API key): user manually returns, `onResume` sees pending, calls `completeAuth`,
     *   succeeds (Last.fm marks the token authorized server-side at click time, per the
     *   documented desktop-auth flow), session stored, UI flips to authenticated state.
     * - User returned without approving: `completeAuth` throws Last.fm error 14, the
     *   error message is set, pending cleared, the user can re-tap Connect.
     *
     */
    override fun onResume() {
        super.onResume()
        val hasPending = com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
            .loadPendingRequestToken(applicationContext) != null
        if (hasPending) {
            android.util.Log.i(
                "VoxScrobble",
                "onResume: pending Last.fm token present — attempting completeAuth (manual-return fallback).",
            )
            lifecycleScope.launch { handleLastFmCallback() }
        }

        // Augury cold-launch catch-up.
        // Clock-anchor established ONCE at coroutine entry; both
        // values propagated atomically to the handler. Daily catch-up handles the missed-
        // 5am case (WorkManager deferred by Doze or device offline); chunk catch-up
        // handles the missed-chunk-boundary case (worker deferred or app freshly opened
        // mid-chunk on a device that has never materialized this chunk for today).
        // Idempotent: KEEP policy guards against double-enqueue on rapid onResume cycles.
        lifecycleScope.launch {
            val today = java.time.LocalDate.now(java.time.ZoneId.systemDefault())
            val nowMs = System.currentTimeMillis()
            com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager
                .RediscoveryColdLaunchHandler.checkAndPrecomputeIfMissed(
                    applicationContext, today,
                )
            com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager
                .RediscoveryColdLaunchHandler.checkAndCatchUpMissedChunk(
                    applicationContext, today, nowMs,
                )
            com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager
                .RediscoveryColdLaunchHandler.maybeRunPruneOnce(applicationContext)

            // install-time augury timestamp repair. Runs at most once per
            // device, gated by RediscoveryPreferenceStore.auguryFixupCompleted. Mirrors the
            // maybeRunPruneOnce pattern above. Writes an approximate sanctum_events row for
            // devices where augury was already unlocked before the augury fixup shipped.
            val qfPrefStore = com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager
                .RediscoveryPreferenceStore.from(applicationContext)
            val qfDb = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(applicationContext)
            val qfAnnouncer = com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryUnlockAnnouncer(
                preferenceStore = qfPrefStore,
                sanctumEventDao = qfDb.sanctumEventDao(),
            )
            qfAnnouncer.maybeRunInstallFixup()
        }
    }

    private fun checkMediaPermission(): Boolean {
        val permission = mediaPermission()
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun mediaPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    /**
     * F1 orientation gate.
     *
     * Re-evaluates the requested orientation against current device posture.
     * Called once from [onCreate] (cold path) AND from [onConfigurationChanged]
     * (posture path) — under the manifest's `configChanges` set, fold/unfold on
     * a tablet-class device fires `onConfigurationChanged` WITHOUT recreation,
     * so an onCreate-only lock would go stale on foldables in both directions
     *
     * Guarded by [weldOrientationPinActive] — the Veil-Welding ceremony pins
     * `requestedOrientation` for its 10.15s once-per-install duration against a
     * frozen facade bitmap; a mid-weld posture change (possible under the manifest's
     * `configChanges` set, which fires `onConfigurationChanged` WITHOUT
     * recreation) must not let this gate stomp that pin with a posture-appropriate
     * orientation computed for the NEW posture while the OLD posture's facade is
     * still on screen. The pin's own release re-invokes this gate with the guard
     * already lowered (see the `DisposableEffect(veilWeldingActive)` onDispose),
     * so no evaluation is lost — only deferred until the ceremony ends.
     *
     * Also guarded by [studioOrientationPinActive] — the SAME hazard, second
     * consumer. The Studio force-rotates a phone to landscape for the duration
     * of its (long-lived, re-entrant) session; without this second guard clause
     * a fold/unfold or any other config-changed event arriving mid-session would
     * let this gate stomp the forced landscape pin with the standing sw<600
     * portrait re-lock. A guard field alone (without this predicate edit) is
     * insufficient — the field must actually be read here. The Studio's own
     * release re-invokes this gate with its guard already lowered (see
     * `DisposableEffect(studioOpen)` onDispose at the `ShellOverlay.Dsp` call
     * site), identically to the Veil-Welding release above.
     */
    private fun applyOrientationGate(config: Configuration) {
        if (weldOrientationPinActive || studioOrientationPinActive) return
        requestedOrientation = orientationForSmallestWidth(
            smallestScreenWidthDp = config.smallestScreenWidthDp,
            landscapeUnlocked = LANDSCAPE_UNLOCKED,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationGate(newConfig)
    }

    companion object {
        /**
         * Landscape unlock: sw600dp+ devices in ALL build types receive rotation.
         * Phones remain portrait-locked permanently: [orientationForSmallestWidth] still
         * requires `smallestScreenWidthDp >= 600` regardless of this flag.
         */
        internal const val LANDSCAPE_UNLOCKED: Boolean = true

        /**
         * Pure orientation-gate predicate, Activity-free so
         * it is directly unit-testable without a live
         * Activity or Robolectric.
         *
         * Portrait is REQUIRED when the device is below the sw600dp tablet
         * threshold, OR when the landscape unlock flag is off. Otherwise the
         * orientation is left UNSPECIFIED so the OS follows physical posture.
         */
        internal fun orientationForSmallestWidth(
            smallestScreenWidthDp: Int,
            landscapeUnlocked: Boolean,
        ): Int =
            if (smallestScreenWidthDp < 600 || !landscapeUnlocked) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }

        /**
         * The
         * `setContent` root's [VoxOrientation] derivation, extracted as a pure
         * Activity-free predicate so it is directly unit-testable.
         *
         * Landscape is reported ONLY when BOTH `smallestScreenWidthDp >= 600`
         * AND `orientation == Configuration.ORIENTATION_LANDSCAPE` hold. This
         * structurally enforces the "phones never construct Landscape"
         * doctrine at the consuming seam itself, closing the transient
         * cold-start frame where a landscape-held phone could compose once
         * before the just-set `requestedOrientation` lands. Orientation MUST
         * come from the OS-authoritative `Configuration.orientation` field,
         * never from a width>height heuristic — see VoxDimensions.from's
         * orientation KDoc.
         */
        internal fun voxOrientationFor(
            smallestScreenWidthDp: Int,
            orientation: Int,
        ): VoxOrientation =
            if (smallestScreenWidthDp >= 600 && orientation == Configuration.ORIENTATION_LANDSCAPE) {
                VoxOrientation.Landscape
            } else {
                VoxOrientation.Portrait
            }
    }
}


@Composable
private fun LibraryRoute(
    viewModel: PlaybackViewModel,
    navController: NavController,
    hasMediaPermission: Boolean = true,
    onGrantAndRescan: (() -> Unit)? = null,
    onShowNowPlaying: () -> Unit = {},
) {
    val songs by viewModel.songs.collectAsStateWithLifecycle()
    val sortMode by viewModel.sortMode.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val currentPlayingUri by viewModel.currentPlayingUri.collectAsStateWithLifecycle()
    val manualPlaylists by viewModel.manualPlaylists.collectAsStateWithLifecycle()
    val viewMode by viewModel.libraryViewMode.collectAsStateWithLifecycle()
    val artists by viewModel.artists.collectAsStateWithLifecycle()
    val albumArtists by viewModel.albumArtists.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()
    val folderTree by viewModel.folderTree.collectAsStateWithLifecycle()
    val folderNavStack by viewModel.folderNavStack.collectAsStateWithLifecycle()
    val currentFolderNode by viewModel.currentFolderNode.collectAsStateWithLifecycle()
    val folderSortMode by viewModel.folderSortMode.collectAsStateWithLifecycle()
    val libraryScanCompleted by viewModel.libraryScanCompleted.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val tracksUiModel by viewModel.tracksUiModel.collectAsStateWithLifecycle()
    // Logical-view toggle.
    val logicalViewEnabled by viewModel.logicalViewEnabled.collectAsStateWithLifecycle()
    val showLogicalViewToggle by viewModel.showLogicalViewToggle.collectAsStateWithLifecycle()
    val stripArticleOnArtistSort by viewModel.stripArticleOnArtistSort.collectAsStateWithLifecycle()
    // Toggle-aware full library feed for sibling-tab
    // Play All actions (Artists, Albums). Distinct from `songs` (Tracks-tab post-funnel list).
    // UX-consistency: Play All on an artist yields the complete artist catalogue regardless of
    // any Tracks-tab filter. Naming follows existing convention at line 7923.
    val libraryFeedSongs by viewModel.libraryFeed.collectAsStateWithLifecycle()
    // Filter state + dialog state.
    val filterState by viewModel.filterState.collectAsStateWithLifecycle()
    // dialogDraft: stable snapshot captured at dialog-open. Non-null only while the filter
    // dialog is open. Passed as `draft` to SectionedSieveDialog — Known Risk #6 closure.
    val dialogDraft by viewModel.dialogDraftState.collectAsStateWithLifecycle()
    // Live facet counts from FacetQueryHelper — null while dialog is closed.
    val facetCounts by viewModel.facetQueryHelper.counts
        .collectAsStateWithLifecycle(initialValue = null)

    // Playlist picker state
    var songsToAddToPlaylist by remember { mutableStateOf<List<Song>?>(null) }

    // Collect LibraryRoot grants for modal onboarding.
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val libraryRootDao = remember(ctx) {
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx).libraryRootDao()
    }
    // Tri-state collect so the initial frame doesn't flash the dialog
    // on tab switches. null = DAO has not yet emitted; only an emitted-then-empty
    // list flips the gate true.
    val libraryRoots by libraryRootDao.observeAll().collectAsStateWithLifecycle(initialValue = null)
    val requiresGrant = libraryRoots?.isEmpty() == true

    // network
    // sources + SSDP scan status for the Streaming sub-tab. The Application-scoped
    // module is acquired via the application context (LibraryRoute has
    // three call sites, so local acquisition avoids threading a networkModule
    // parameter through all three — same instance, same lifetime).
    val networkModule = remember(ctx) { (ctx.applicationContext as? VoxMachinaApplication)?.networkModule }
    // The row-level aggregation — carries the
    // tri-state availability axis + dual-mouth tag the Streaming sub-tab's
    // functional-floor rendering needs (StreamingLibraryContent's own KDoc).
    val networkSources by viewModel.networkServerRows.collectAsStateWithLifecycle()
    val scanStatus by (networkModule?.discoveryManager?.scanStatus
        ?: remember { kotlinx.coroutines.flow.MutableStateFlow<ScanStatus>(ScanStatus.Idle(null)) })
        .collectAsStateWithLifecycle()

    LibraryScreen(
        songs = songs,
        libraryFeedSongs = libraryFeedSongs,
        currentPlayingUri = currentPlayingUri,
        sortMode = sortMode,
        onSortModeChanged = { viewModel.sortMode.value = it },
        searchQuery = searchQuery,
        onSearchQueryChanged = { viewModel.searchQuery.value = it },
        hasMediaPermission = hasMediaPermission,
        libraryScanCompleted = libraryScanCompleted,
        isScanning = isScanning,
        onGrantAndRescan = onGrantAndRescan,
        viewMode = viewMode,
        onViewModeChanged = { viewModel.libraryViewMode.value = it },
        artists = artists,
        albumArtists = albumArtists,
        albums = albums,
        onArtistTap = { artistName ->
            // Canonical artist-name path-segment encode site. `android.net.Uri.encode` is
            // path-segment-correct (percent-only); paired symmetrically with Nav-Compose's
            // internal `Uri.decode`. Do NOT use `URLEncoder.encode` here — see the rationale
            // block at the Cantor Obscura onNavigateToArtist site.
            navController.navigate("artist_detail/${android.net.Uri.encode(artistName)}") {
                launchSingleTop = true
            }
        },
        onAlbumArtistTap = { artistName ->
            // Same path-segment encode as
            // onArtistTap above, with the literal `?facet=albumArtist` query suffix so
            // ArtistDetailRoute resolves the drill-in against Song.effectiveAlbumArtist
            // rather than raw Song.artist.
            navController.navigate("artist_detail/${android.net.Uri.encode(artistName)}?facet=albumArtist") {
                launchSingleTop = true
            }
        },
        onAlbumTap = { albumId ->
            navController.navigate("album_detail/$albumId") {
                launchSingleTop = true
            }
        },
        tracksUiModel = tracksUiModel,
        folderTree = folderTree,
        folderNavStack = folderNavStack,
        currentFolderNode = currentFolderNode,
        onNavigateIntoFolder = { path -> viewModel.navigateIntoFolder(path) },
        onNavigateFolderUp = { viewModel.navigateFolderUp() },
        onNavigateFolderToRoot = { viewModel.navigateFolderToRoot() },
        onNavigateFolderTo = { path -> viewModel.navigateFolderTo(path) },
        onPlayFolder = { tracks ->
            val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
                strength = java.text.Collator.SECONDARY
            }
            val sorted = tracks.sortedWith(compareBy(collator) { it.fileName })
            val requests = sorted.map { it.toPlaybackRequest() }
            if (requests.isNotEmpty()) {
                viewModel.setQueueScope(currentFolderNode?.name)
                viewModel.startQueuePlayback(requests)
            }
        },
        onShuffleFolder = { tracks ->
            val requests = tracks.shuffled().map { it.toPlaybackRequest() }
            if (requests.isNotEmpty()) {
                viewModel.setQueueScope(currentFolderNode?.name)
                viewModel.startQueuePlayback(requests)
            }
        },
        folderSortMode = folderSortMode,
        onFolderSortModeChanged = { viewModel.folderSortMode.value = it },
        logicalViewEnabled = logicalViewEnabled,
        onLogicalViewToggle = { viewModel.setLogicalViewEnabled(it) },
        showLogicalViewToggle = showLogicalViewToggle,
        onSongTap = { song, allSongs ->
            // Full contextual queue — scope is the entire sorted library view.
            // Playback starts at the tapped song; shuffle covers all tracks.
            val startIndex = allSongs.indexOf(song).coerceAtLeast(0)
            val tracks = allSongs.map { it.toPlaybackRequest() }
            val effectiveSortMode = if (viewMode == LibraryViewMode.FOLDERS) SortMode.FOLDER else sortMode
            viewModel.setQueueScope(libraryScopeLabel(song, effectiveSortMode))
            viewModel.startQueuePlayback(tracks, startIndex)
            onShowNowPlaying()
        },
        onSongLongPress = { /* Selection mode handled locally in LibraryScreen */ },
        onPlaySelected = { selected ->
            val tracks = selected.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(null) // Selection is explicit — no group scope
                viewModel.startQueuePlayback(tracks)
            }
        },
        onPlayNext = { selected ->
            val tracks = selected.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) viewModel.playNext(tracks)
        },
        onAppendToQueue = { selected ->
            val tracks = selected.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) viewModel.appendToQueue(tracks)
        },
        onAddToPlaylist = { selected ->
            songsToAddToPlaylist = selected
        },
        onPlayAll = {
            val tracks = songs.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(null) // Full library — no scope
                viewModel.startQueuePlayback(tracks)
            }
        },
        onShuffleAll = {
            val tracks = songs.shuffled().map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(null) // Full library — no scope
                viewModel.startQueuePlayback(tracks)
            }
        },
        // Filter pill + dialog wire-up.
        filterState = filterState,
        onFilterPillTap = { viewModel.openFilterDialog() },
        dialogDraft = dialogDraft,
        onFilterDialogApply = { newState -> viewModel.applyFilter(newState) },
        onFilterDialogDismiss = { viewModel.closeFilterDialog() },
        onClearAllFilters = { viewModel.applyFilter(FilterState()) },
        facetCounts = facetCounts,
        requiresGrant = requiresGrant,
        onLibraryRootGranted = { uri, displayName, authority -> viewModel.onLibraryRootGranted(uri, displayName, authority) },
        stripArticleOnArtistSort = stripArticleOnArtistSort,
        // network sources flow into the
        // Streaming sub-tab via LibraryScreen's internal subTab state (PrimaryTabRow).
        networkSources = networkSources,
        onNetworkSourceTap = { source ->
            // Clear any stale navigation from a previous server browse session before
            // entering this server. pushNetworkContainer will record the new serverId
            // when the user first drills into a container.
            viewModel.clearNetworkNavigation()
            navController.navigate(
                "content_directory_browse/${source.serverId}/0",
            ) {
                launchSingleTop = true
            }
        },
        scanStatus = scanStatus,
        onRescan = {
            // A tap
            // after a discovery attempt has already died (a multicast-lock
            // failure, e.g. a VPN lockdown)
            // must resume the loop rather than fall through to rescan()'s
            // stricter live-socket guard, which drops a tap with no loop
            // running silently. Consult the manager's own truth, never a
            // latched assumption — see NetworkDiscoveryManager.isRunning.
            val module = networkModule
            if (module != null) {
                if (!module.discoveryManager.isRunning) {
                    module.browseSession.wake()
                } else {
                    module.discoveryManager.rescan()
                }
            }
            // "Liveness producer" trigger (b) —
            // manual refresh). The Scan button is the sole manual-refresh affordance
            // this surface has; the liveness probe rides alongside the existing SSDP
            // rescan rather than gaining its own control. Fires on BOTH branches
            // above — the probe rides every manual
            // refresh regardless of which path the tap took.
            networkModule?.sourceCoordinator?.probeLiveness()
        },
        // LibraryScreen acquires/releases this session for
        // the span the Streaming sub-tab is selected (sub-tab state is internal
        // to LibraryScreen; the session handle is threaded, the lifecycle
        // ownership stays with the composition that knows the sub-tab).
        browseSession = networkModule?.browseSession,
    )

    // Playlist picker dialog (dedup-aware).
    AddToPlaylistPickerWithPrompt(
        showFor = songsToAddToPlaylist,
        playlists = manualPlaylists,
        viewModel = viewModel,
        onDismiss = { songsToAddToPlaylist = null },
    )
}

@Composable
private fun SettingsRoute(
    viewModel: PlaybackViewModel,
    witnessVm: com.voxmachinaaudio.player.ui.viewmodel.WitnessViewModel,
    settingsVm: com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel,
    navController: NavController,
    onTriggerVeilWelding: (androidx.compose.ui.graphics.ImageBitmap?) -> Unit = {},
) {
    val fidelityPolicy by viewModel.fidelityPolicy.collectAsStateWithLifecycle()
    val policyChangeEnabled by viewModel.policyChangeEnabled.collectAsStateWithLifecycle()
    // device travels as DeviceDiagnostics? from staticDiagnostics.
    // deviceName retained for other consumers; Settings now takes device object directly.
    val staticDiag by viewModel.staticDiagnostics.collectAsStateWithLifecycle()
    val keepScreenOn by viewModel.keepScreenOn.collectAsStateWithLifecycle()
    val playerVisualizer by viewModel.playerVisualizer.collectAsStateWithLifecycle()
    val autoPlayOnConnect by viewModel.autoPlayOnConnect.collectAsStateWithLifecycle()

    // Battery optimization state — re-check on each composition (cheap query)
    val context = androidx.compose.ui.platform.LocalContext.current
    val powerManager = remember { context.getSystemService(android.os.PowerManager::class.java) }
    // Use key to re-check after returning from system settings
    var batteryCheckKey by remember { mutableStateOf(0) }
    val isBatteryOptimized = remember(batteryCheckKey) {
        !powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    // ---- Scrobbling Settings ----
    val coroutineScope = rememberCoroutineScope()
    val stateStore = remember { com.voxmachinaaudio.player.persistence.PlaybackStateStore(context) }

    val lastFmEnabled by stateStore.lastFmEnabled.collectAsStateWithLifecycle(initialValue = false)
    val listenBrainzEnabled by stateStore.listenBrainzEnabled.collectAsStateWithLifecycle(initialValue = false)

    // Auth state loaded from encrypted keystores on first composition.
    // lastFmAuthenticated / lastFmUsername / lastFmError are hoisted to Activity-level
    // MutableState fields so onNewIntent (deep-link callback) can update them directly.
    val activity = context as MainActivity
    var lbUsername by remember { mutableStateOf<String?>(null) }
    var lbAuthenticated by remember { mutableStateOf(false) }
    var lbError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        activity.lastFmUsername = com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore.loadUsername(context)
        activity.lastFmAuthenticated = com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore.loadSessionKey(context) != null
        lbUsername = com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore.loadUsername(context)
        lbAuthenticated = com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore.loadToken(context) != null
    }

    val scrobblingState = com.voxmachinaaudio.player.audio.scrobble.ScrobblingSettingsState(
        lastFm = com.voxmachinaaudio.player.audio.scrobble.ServiceAuthState(
            enabled = lastFmEnabled,
            authenticated = activity.lastFmAuthenticated,
            username = activity.lastFmUsername,
        ),
        listenBrainz = com.voxmachinaaudio.player.audio.scrobble.ServiceAuthState(
            enabled = listenBrainzEnabled,
            authenticated = lbAuthenticated,
            username = lbUsername,
        ),
    )

    // ---- Servers settings section ----
    // enrolledServers: reactive Room flow (ServerEnrollmentDao.observeAll(), oldest-first) —
    // no separate ViewModel; matches the house pattern above (Last.fm/ListenBrainz state
    // is also collected inline in this Route composable, not hoisted to a ViewModel).
    val serverEnrollmentDao = remember {
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context).serverEnrollmentDao()
    }
    val enrolledServers by serverEnrollmentDao.observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyList())

    // orchestrator reach: ServerEnrollmentFacade.enroll/editCredentials both require a live
    // ScrobbleOrchestrator (site 3 of the facade's own "ALL THREE sites" wiring contract) —
    // ScrobbleOrchestrator is Service-scoped (constructed in PlaybackService.onCreate), not
    // reachable from any ViewModel/Application-scoped singleton. `activity.boundService` (the
    // same PlaybackServiceConnection-backed mutable state used above) is the ONLY path from
    // this Compose UI to a live Service instance; PlaybackService.scrobbleOrchestratorOrNull
    // (added this gate) is the narrow accessor. Null only in the brief pre-bind window —
    // handled as a typed "engine still starting" refusal by the section itself (returns null
    // from these callbacks; ServersSectionSettings renders the authored copy), never a crash.
    val onAddServer: suspend (
        String, String, String,
        com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme?, String, String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { baseUrl, username, password, scheme, friendlyName, confirmedSpkiSha256 ->
            val orchestrator = activity.boundService?.scrobbleOrchestratorOrNull
            if (orchestrator == null) {
                null
            } else {
                com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll(
                    context = context,
                    baseUrl = baseUrl,
                    username = username,
                    password = password,
                    authSchemeOverride = scheme,
                    friendlyName = friendlyName,
                    orchestrator = orchestrator,
                    confirmedSpkiSha256 = confirmedSpkiSha256,
                )
            }
        }
    val onEditServerCredentials: suspend (
        String, String, String,
        com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme?, String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { serverId, username, password, scheme, confirmedSpkiSha256 ->
            val orchestrator = activity.boundService?.scrobbleOrchestratorOrNull
            if (orchestrator == null) {
                null
            } else {
                com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.editCredentials(
                    context = context,
                    serverId = serverId,
                    username = username,
                    password = password,
                    authSchemeOverride = scheme,
                    orchestrator = orchestrator,
                    confirmedSpkiSha256 = confirmedSpkiSha256,
                )
            }
        }
    // Cure Clave W-2 — Edit-dialog defaults
    // loader, threaded straight to ServerEnrollmentFacade.editDefaultsFor
    // (context-only read, no ScrobbleOrchestrator dependency — unlike
    // onAddServer/onEditServerCredentials above, this never needs the
    // pre-Service-bind "engine still starting" refusal).
    val onLoadEditServerDefaults: suspend (
        String,
    ) -> Pair<String, com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme?> =
        { serverId ->
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.editDefaultsFor(
                context = context,
                serverId = serverId,
            )
        }
    // One unconditional facade call: ServerEnrollmentFacade.unenroll's `orchestrator` param is
    // nullable, so the facade itself owns the "what is skipped when
    // orchestrator is null" discipline (its own KDoc), and this Compose call
    // site does not hand-roll a second unenroll path.
    val onUnenrollServer: (String) -> Unit = { serverId ->
        coroutineScope.launch {
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.unenroll(
                context = context,
                serverId = serverId,
                orchestrator = activity.boundService?.scrobbleOrchestratorOrNull,
            )
        }
    }

    // ---- Jellyfin lane ----
    // The Jellyfin-shaped enroll/editCredentials overloads require a live
    // reporterScope (PlaybackService.reporterScope — the Jellyfin-lane twin
    // of scrobbleOrchestratorOrNull's Service-reach seam above); "engine
    // still starting" refuses identically to onAddServer/onEditServerCredentials
    // when the Service isn't bound yet. The earlier separate
    // enrollJellyfin/editCredentialsJellyfin public methods into the SAME
    // enroll/editCredentials names onAddServer/onEditServerCredentials above
    // call — the lane now decides via Kotlin overload resolution on each
    // call's own parameter shape (W-A1), never a separate method name or a
    // wrapper request type.
    val onAddServerJellyfin: suspend (
        String,
        com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.JellyfinEnrollCredentials,
        String,
        String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { baseUrl, credentials, friendlyName, confirmedSpkiSha256 ->
            val svc = activity.boundService
            if (svc == null) {
                null
            } else {
                com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll(
                    context = context,
                    baseUrl = baseUrl,
                    friendlyName = friendlyName,
                    credentials = credentials,
                    reporterScope = svc.reporterScope,
                    confirmedSpkiSha256 = confirmedSpkiSha256,
                )
            }
        }
    val onEditServerCredentialsJellyfin: suspend (
        String,
        com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.JellyfinEnrollCredentials,
        String?,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { serverId, credentials, confirmedSpkiSha256 ->
            val svc = activity.boundService
            if (svc == null) {
                null
            } else {
                com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.editCredentials(
                    context = context,
                    serverId = serverId,
                    credentials = credentials,
                    reporterScope = svc.reporterScope,
                    confirmedSpkiSha256 = confirmedSpkiSha256,
                )
            }
        }
    // The settings-only
    // re-confirm round trip; context-only reads/writes, no ScrobbleOrchestrator/
    // reporterScope dependency (mirrors onLoadEditServerDefaults' own posture).
    val onReConfirmPin: suspend (
        String,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ReConfirmOutcome =
        { serverId ->
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.reConfirmPin(context, serverId)
        }
    val onConfirmReConfirmedPin: suspend (String, String) -> Unit =
        { serverId, spkiSha256 ->
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.confirmReConfirmedPin(context, serverId, spkiSha256)
        }
    val trustChangedServerIds by com.voxmachinaaudio.player.network.trust.TrustChangedRegistry.flagged
        .collectAsStateWithLifecycle()
    // Edit-dialog defaults for the Jellyfin lane (ServersSectionSettings'
    // own onLoadEditDefaultsJellyfin contract) — reads only the stored
    // credential's username half AND shape via the facade's own public
    // CredentialStorePort, exactly as ServerEnrollmentFacade.editDefaultsFor
    // does for Subsonic (NT-I2: the password/token half never round-trips to
    // this accessor's return value). The credential
    // SHAPE is threaded too — TokenWithUsername is minted ONLY by the Quick
    // Connect enroll path on this lane (facade credentialToStoreFor), so it
    // maps to quickConnectOriginated = true and the Edit dialog opens in
    // Quick Connect mode instead of a blank Password form.
    val onLoadEditServerDefaultsJellyfin: suspend (
        String,
    ) -> com.voxmachinaaudio.player.ui.screens.JellyfinEditDefaults = { serverId ->
        when (
            val credential = com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.RealCredentialStore
                .load(context, serverId)
        ) {
            is com.voxmachinaaudio.player.network.credential.NetworkCredential.UsernamePassword ->
                com.voxmachinaaudio.player.ui.screens.JellyfinEditDefaults(
                    username = credential.username,
                    quickConnectOriginated = false,
                )
            is com.voxmachinaaudio.player.network.credential.NetworkCredential.TokenWithUsername ->
                com.voxmachinaaudio.player.ui.screens.JellyfinEditDefaults(
                    username = credential.username,
                    quickConnectOriginated = true,
                )
            else ->
                com.voxmachinaaudio.player.ui.screens.JellyfinEditDefaults(
                    username = "",
                    quickConnectOriginated = false,
                )
        }
    }
    // Quick Connect — pre-enroll probes, lane-agnostic egress
    // window (the same lawful enrollment-window exception ServerEnrollmentFacade.enroll's
    // own comment documents), constructed directly against the typed
    // baseUrl since no serverId/enrollment row exists yet at this point.
    // jellyfinDeviceIdentity mirrors ServerEnrollmentFacade's own PRIVATE
    // helper of the identical name/shape verbatim (Build.MODEL + DeviceIdStore
    // mint-once + BuildConfig.VERSION_NAME) — reuse of the same three public
    // primitives that helper composes, not a second mechanism; this UI-layer
    // pre-enroll probe path has no facade entry point of its own to call
    // through (Quick Connect Initiate/poll are deliberately caller-driven,
    // per JellyfinAuthNegotiator's own class KDoc).
    suspend fun jellyfinDeviceIdentity(): com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity =
        com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity(
            deviceModel = android.os.Build.MODEL ?: "unknown",
            deviceId = com.voxmachinaaudio.player.data.preferences.DeviceIdStore(context).deviceId(),
            versionName = com.voxmachinaaudio.player.BuildConfig.VERSION_NAME,
        )
    val onQuickConnectInitiate: suspend (String) -> com.voxmachinaaudio.player.network.jellyfin.JellyfinQuickConnectInitiation? =
        { baseUrl ->
            runCatching {
                val hostAuthority = com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf(java.net.URL(baseUrl))
                com.voxmachinaaudio.player.network.util.EgressPolicy.withProvisionalEnrollmentAdmission(hostAuthority) {
                    val client = com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient(hostAuthority)
                    val identity = jellyfinDeviceIdentity()
                    com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.initiateQuickConnect(client, identity)
                }
            }.getOrNull()
        }
    val onQuickConnectPoll: suspend (
        String,
        String,
    ) -> com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome =
        { baseUrl, secret ->
            runCatching {
                val hostAuthority = com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf(java.net.URL(baseUrl))
                com.voxmachinaaudio.player.network.util.EgressPolicy.withProvisionalEnrollmentAdmission(hostAuthority) {
                    val client = com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient(hostAuthority)
                    val identity = jellyfinDeviceIdentity()
                    com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.pollQuickConnectOnce(client, identity, secret)
                }
            }.getOrDefault(com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome.Failed)
        }

    // ---- Plex lane -------
    // Mirrors the Jellyfin block immediately above: enroll/editCredentials
    // require a live reporterScope (the Plex timeline reporter's own Service
    // reach, wireLiveSitesPlex's own KDoc); "engine still starting" refuses
    // identically. Every clients.plex.tv/plex.tv call in this block —
    // createPin, the poll, /resources, and the facade's own /identity
    // confirm inside enroll/editCredentials — runs inside
    // ServerEnrollmentFacade.withPlexProvisionalAdmission (BOTH plex.tv-family authorities,
    // refcounted so the two
    // separate calls below cover the same window a single spanning block
    // would — see EgressPolicy.withProvisionalEnrollmentAdmission's own KDoc
    // for why the map-refcounted mechanism makes the split lawful; that
    // function, not withPlexProvisionalAdmission's own KDoc, is the actual
    // refcount owner).
    val onAddServerPlex: suspend (
        String,
        com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.PlexEnrollCredentials,
        String,
        List<String>,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { baseUrl, credentials, friendlyName, fallbackAddresses ->
            val svc = activity.boundService
            if (svc == null) {
                null
            } else {
                com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.withPlexProvisionalAdmission {
                    com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll(
                        context = context,
                        hostAuthority = baseUrl,
                        friendlyName = friendlyName,
                        credentials = credentials,
                        reporterScope = svc.reporterScope,
                        fallbackAddresses = fallbackAddresses,
                    )
                }
            }
        }
    val onEditCredentialsPlex: suspend (
        String,
        com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.PlexEnrollCredentials,
        List<String>,
    ) -> com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome? =
        { serverId, credentials, fallbackAddresses ->
            val svc = activity.boundService
            if (svc == null) {
                null
            } else {
                com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.withPlexProvisionalAdmission {
                    com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.editCredentials(
                        context = context,
                        serverId = serverId,
                        credentials = credentials,
                        reporterScope = svc.reporterScope,
                        fallbackAddresses = fallbackAddresses,
                    )
                }
            }
        }
    // clientIdentifier REUSES DeviceIdStore (PlexClientIdentity's own KDoc:
    // "REUSE, never a second mint-once mechanism") — the same install-stable
    // ID Jellyfin's own jellyfinDeviceIdentity() above reads.
    suspend fun plexClientIdentity(): com.voxmachinaaudio.player.network.plex.PlexClientIdentity =
        com.voxmachinaaudio.player.network.plex.PlexClientIdentity(
            clientIdentifier = com.voxmachinaaudio.player.data.preferences.DeviceIdStore(context).deviceId(),
            deviceName = android.os.Build.MODEL ?: "unknown",
            platformVersion = android.os.Build.VERSION.RELEASE ?: "unknown",
            versionName = com.voxmachinaaudio.player.BuildConfig.VERSION_NAME,
        )
    // This boundary does not wrap the call in `runCatching { … }.getOrNull()`, which
    // CATCHES CancellationException (a Throwable) and returns null, so a
    // mid-initiate cancellation would never reach beginPlexPin's own
    // `catch(CancellationException){throw e}` arm (ServersSectionSettings.kt).
    // A cancellation propagates OUT of this boundary uncaught, keeping the
    // composable arm reachable and load-bearing; every OTHER failure
    // collapses to null.
    val onPlexPinInitiate: suspend () -> com.voxmachinaaudio.player.ui.screens.PlexPinInitiation? = {
        try {
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.withPlexProvisionalAdmission {
                val identity = plexClientIdentity()
                val keyPair = com.voxmachinaaudio.player.network.plex.PlexEd25519.generate()
                val pin = com.voxmachinaaudio.player.network.plex.PlexAccountApiClient().createPin(identity, keyPair)
                com.voxmachinaaudio.player.ui.screens.PlexPinInitiation(code = pin.code, pinId = pin.id, keyPair = keyPair)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
    val onPlexPinAwaitApproval: suspend (
        com.voxmachinaaudio.player.ui.screens.PlexPinInitiation,
    ) -> String? = { initiation ->
        // PlexPinFlow.PlexPinNetworkFaultException must survive this
        // boundary uncaught so the composable can classify it distinctly from
        // a genuine "nobody approved it in time" (`null`) outcome; every OTHER
        // failure still collapses to `null` (the composable's own existing
        // ApprovalExpired framing), same as before this cure.
        try {
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.withPlexProvisionalAdmission {
                val identity = plexClientIdentity()
                val accountClient = com.voxmachinaaudio.player.network.plex.PlexAccountApiClient()
                com.voxmachinaaudio.player.network.plex.PlexPinFlow.pollUntilApprovedOrTimeout(
                    timeoutMs = 5 * 60_000L,
                    signFreshAssertion = {
                        val nonce = accountClient.fetchAuthNonce(identity)
                        com.voxmachinaaudio.player.network.plex.PlexDeviceAssertionJwt.build(
                            keyPair = initiation.keyPair,
                            clientIdentifier = identity.clientIdentifier,
                            nonce = nonce,
                            nowEpochSec = System.currentTimeMillis() / 1000L,
                        )
                    },
                    pollOnce = { deviceJwt -> accountClient.pollPinOnce(identity, initiation.pinId, deviceJwt).authToken },
                )
            }
        } catch (e: com.voxmachinaaudio.player.network.plex.PlexPinFlow.PlexPinNetworkFaultException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Same as onPlexPinInitiate above: CancellationException is rethrown here.
            // A bare `catch(Exception){null}` would swallow it (it IS an
            // Exception) before the composable's own poll-phase
            // `catch(CancellationException){throw e}` arm could see it.
            throw e
        } catch (e: Exception) {
            null
        }
    }
    // GT-6 — GDM is a plain LAN multicast probe, no account/egress-window
    // involvement (the same posture JellyfinDiscoveryProbe's own production
    // caller above has).
    // GdmClient is bound to
    // the resolved WiFi-class interface at construction — same resolver
    // shape SsdpClient/JellyfinDiscoveryProbe use (a fresh
    // DefaultWifiInterfaceResolver() consulted at the call site; degrades
    // null-safely to the kernel-default path when no interface resolves) —
    // and its [discover] throw (throws iff zero copies sent)
    // is converted into a typed DiscoveryPrefillOutcome rather than swallowed
    // into an indistinguishable empty list.
    // The WiFi-class interface resolution (and the
    // whole discover() round trip) now runs under Dispatchers.IO, matching
    // JellyfinDiscoveryProbe.probe()'s own placement one call site above:
    // resolveWifiInterface() enumerates NetworkInterfaces (real I/O), and this
    // lambda is invoked from a Composable's LaunchedEffect on the Main
    // dispatcher — it must not run that enumeration there.
    // A CancellationException reaching this lambda
    // (the caller's coroutine scope torn down mid-probe) is ordinary
    // structured-concurrency teardown, not a search failure; rethrown ahead
    // of the generic catch below so it is never converted into a
    // CouldNotSearch outcome the caller would render.
    // No process-wide single-flight mutex wraps the WiFi-interface resolver call
    // (resolveWifiInterface()), the GdmClient construction, or the
    // discover() call below: GdmClient.discover() binds an
    // ephemeral source port (its own class KDoc), so two overlapping calls
    // here — a rapid lane-switch successor stacking behind a predecessor —
    // do not contend for a port and need no serialisation.
    val onPlexDiscoverGdm: suspend () -> com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome<com.voxmachinaaudio.player.ui.screens.PlexAddressCandidate> = {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val servers = com.voxmachinaaudio.player.network.plex.GdmClient(
                    wifiInterface = com.voxmachinaaudio.player.network.discovery.DefaultWifiInterfaceResolver().resolveWifiInterface(),
                ).discover()
                val candidates = servers.mapNotNull { server ->
                    val port = server.port ?: return@mapNotNull null
                    com.voxmachinaaudio.player.ui.screens.PlexAddressCandidate(
                        label = server.name ?: server.address.hostAddress ?: "Plex Media Server",
                        address = "http://${server.address.hostAddress}:$port",
                        source = com.voxmachinaaudio.player.ui.screens.PlexAddressCandidateSource.GDM,
                    )
                }
                if (candidates.isEmpty()) {
                    com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.NoneAnswered
                } else {
                    com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.Found(candidates)
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.CouldNotSearch(e.message)
            }
        }
    }
    // The Jellyfin lane's own discovery
    // callback, threaded beside onPlexDiscoverGdm exactly the same way; its
    // production body IS JellyfinDiscoveryProbe.probe() (already never-throws
    // and already IO-dispatched internally, per that class's own KDoc — no
    // extra try/catch or withContext wrapper needed here, unlike GdmClient's
    // own throwing contract above).
    val onJellyfinDiscover: suspend () -> com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome<com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryHint> = {
        com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe.probe()
    }
    // GT-6-bis — queried once a PIN/token has authenticated; the caller
    // (ServersSectionSettings' own beginPlexPin) never calls this before an
    // approved token exists.
    val onPlexResourcesLookup: suspend (String) -> List<com.voxmachinaaudio.player.ui.screens.PlexAddressCandidate> = { token ->
        runCatching {
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.withPlexProvisionalAdmission {
                val identity = plexClientIdentity()
                com.voxmachinaaudio.player.network.plex.PlexAccountApiClient().getResources(identity, token).flatMap { resource ->
                    resource.connections.flatMap { connection ->
                        val uriCandidate = com.voxmachinaaudio.player.ui.screens.PlexAddressCandidate(
                            label = resource.name + if (connection.local) " (local)" else "",
                            address = connection.uri,
                            source = com.voxmachinaaudio.player.ui.screens.PlexAddressCandidateSource.ACCOUNT,
                        )
                        // `connection.uri` is often a
                        // plex.direct-hostname-shaped TLS URI even for a LOCAL
                        // connection (PlexConnection's own KDoc: uri and
                        // address are DISTINCT fields), so it alone can never
                        // serve the ladder's raw-IP fallback rung. Emit a
                        // SECOND, raw-IP-literal-shaped candidate from the
                        // bare `address`+`port` for local connections only --
                        // this is the only candidate shape
                        // confirmPlexIdentityWithLadder's own filter (RAW_IP_LITERAL
                        // + private-space) can ever act on; a non-local or
                        // already-raw-IP `uri` yields a harmless near-duplicate
                        // the ladder's own filter still validates independently.
                        if (connection.local) {
                            listOf(
                                uriCandidate,
                                com.voxmachinaaudio.player.ui.screens.PlexAddressCandidate(
                                    label = resource.name + " (local address)",
                                    address = "http://${connection.address}:${connection.port}",
                                    source = com.voxmachinaaudio.player.ui.screens.PlexAddressCandidateSource.ACCOUNT,
                                ),
                            )
                        } else {
                            listOf(uriCandidate)
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    // collect witness state from WitnessViewModel.
    val witnessedModels by witnessVm.witnessedModels.collectAsStateWithLifecycle()
    // flourishTrigger: increments each time WitnessViewModel.flourishEvents emits.
    // SettingsScreen's LaunchedEffect(flourishTrigger) fires the bloom animation.
    var flourishTrigger by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        witnessVm.flourishEvents.collect {
            flourishTrigger++
        }
    }

    SettingsScreen(
        currentPolicy = fidelityPolicy,
        onPolicyChanged = { viewModel.setFidelityPolicy(it) },
        keepScreenOn = keepScreenOn,
        onKeepScreenOnChanged = { viewModel.setKeepScreenOn(it) },
        playerVisualizer = playerVisualizer,
        onPlayerVisualizerChanged = { viewModel.setPlayerVisualizer(it) },
        // device object, live witnessedModels, and real commit callback.
        device = staticDiag.device,
        // The one lock base: the policy the playing session was built under, not the published stamp.
        sessionPolicy = staticDiag.sessionPolicy,
        witnessedModels = witnessedModels,
        onWitnessTap = { dev -> witnessVm.commitWitness(dev) },
        flourishTrigger = flourishTrigger,
        isBatteryOptimized = isBatteryOptimized,
        onRequestBatteryExemption = {
            val intent = android.content.Intent(
                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:${context.packageName}"),
            )
            context.startActivity(intent)
            // Re-check status when user returns
            batteryCheckKey++
        },
        // Settings "Rescan Library" routes through
        // the action-time permission gate. The existing "Reconsecrate the archives"
        // confirmation dialog in SettingsScreen dismisses BEFORE invoking this callback
        // (dismiss-before-invoke ordering enforced in SettingsScreen.kt confirm button),
        // ensuring the gate dialog never overlaps the confirmation dialog.
        onRescanLibrary = { viewModel.triggerRescanWithPermissionGate(context) },
        // Settings "Refresh Library" — soft incremental
        // rescan calling LibrarySyncManager.sync(). Never enters the permission gate;
        // greyed out via isRefreshEnabled when prerequisites are unmet.
        onRefreshLibrary = { viewModel.refreshLibrary(context) },
        isRefreshEnabled = viewModel.isRefreshEnabled.collectAsStateWithLifecycle().value,
        isRescanEnabled = viewModel.isRescanEnabled.collectAsStateWithLifecycle().value,
        autoPlayOnConnect = autoPlayOnConnect,
        onAutoPlayChanged = { viewModel.setAutoPlayOnConnect(it) },
        digitalVolumeEnabled = viewModel.digitalVolumeEnabled.collectAsStateWithLifecycle().value,
        onDigitalVolumeEnabledChanged = { viewModel.setDigitalVolumeEnabled(it) },
        // Living Volume — position/duration/active-session signals for end-of-track greyout
        // (Invariant 12a). Passed as raw StateFlows and
        // collected INSIDE DvcSection so per-tick recomposition is confined to that subtree
        // rather than recomposing the entire SettingsScreen monolith on every position tick.
        // The route-list flows (hereticalUsbRoutes / wiredConnected) below are similarly
        // collected inside OutputDevicePicker, for the route-selection + settled signals.
        positionMs = viewModel.positionMs,
        durationMs = viewModel.durationMs,
        isSessionActive = viewModel.isSessionActive,
        usbPipelineActive = viewModel.hasCoherenceGateZero.collectAsStateWithLifecycle().value,
        digitalVolumeLevel = viewModel.digitalVolumeLevel.collectAsStateWithLifecycle().value,
        onDigitalVolumeLevelChanged = { viewModel.setDigitalVolumeLevel(it) },
        // ReplayGain settings.
        replayGainEnabled = viewModel.replayGainEnabled.collectAsStateWithLifecycle().value,
        // This callback's ONLY live
        // production consumer is the Heretical-placement RG toggle (SettingsScreen's DVC
        // legacy fallback branch is dead: onRgSinkChanged is always non-null from this
        // call site). The heretical path has no RgSink concept (it rides the raw
        // replayGainEnabled flag directly), but §8's mutual-exclusion law still applies —
        // turning this toggle ON must unconditionally claim normalizationSource =
        // REPLAYGAIN (the listener's explicit gesture wins, same law
        // NormalizationSiblingFlip.decideReplayGainToggle already enforces for the
        // DVC/HVC sink-based toggles), or the toggle would visibly do nothing once its
        // display composes normalizationSource == REPLAYGAIN (SettingsScreen's now-composed
        // Heretical RG `enabled` read) while LOUDNESS was still the active source.
        // NormalizationSiblingFlip.decideReplayGainToggle is reused for the
        // normalizationSource half of the decision only (RgSink.DIGITAL is a placeholder —
        // the heretical arm never writes rgSink, so decision.rgSink is deliberately
        // discarded here, never applied).
        onReplayGainEnabledChanged = { enabled ->
            viewModel.setReplayGainEnabled(enabled)
            val decision = com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideReplayGainToggle(
                requestedSink = if (enabled) {
                    com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL
                } else {
                    com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED
                },
                currentSource = settingsVm.normalizationSource.value,
            )
            decision.normalizationSource?.let { settingsVm.setNormalizationSource(it) }
        },
        replayGainMode = viewModel.replayGainMode.collectAsStateWithLifecycle().value,
        onReplayGainModeChanged = { viewModel.setReplayGainMode(it) },
        // Channel Balance: per-channel attenuation sliders.
        channelBalanceLeftDb = viewModel.channelBalanceLeftDb.collectAsStateWithLifecycle().value,
        channelBalanceRightDb = viewModel.channelBalanceRightDb.collectAsStateWithLifecycle().value,
        onChannelBalanceChanged = { left, right -> viewModel.setChannelBalanceDb(left, right) },
        // Hardware Volume Control section.
        // DAC-adaptive slider range from SettingsViewModel (collected from
        // PlaybackEngine.hvcVolumeRangeFlow / UsbConnectionManager._hvcVolumeRange).
        hvcPresent = settingsVm.hvcPresent.collectAsStateWithLifecycle().value,
        hvcVolumeRange = settingsVm.hvcVolumeRange.collectAsStateWithLifecycle().value,
        hvcVolumeDb = settingsVm.hvcVolumeDb.collectAsStateWithLifecycle().value,
        onHvcVolumeDbChanged = { db -> settingsVm.setHvcVolumeDb(db) },
        // per-DAC rocker/panel step granularity.
        hvcStepN = settingsVm.hvcStepN.collectAsStateWithLifecycle().value,
        onHvcStepNChanged = { n -> settingsVm.setHvcStepN(n) },
        rgSink = settingsVm.rgSink.collectAsStateWithLifecycle().value,
        onRgSinkChanged = { sink -> settingsVm.setReplayGainToggle(sink) },
        // Activation surface.
        // sink-aware (mirrors onRgSinkChanged
        // above: the requested RgSink forwards straight through).
        normalizationSource = settingsVm.normalizationSource.collectAsStateWithLifecycle().value,
        onLoudnessNormalizationToggle = { sink -> settingsVm.setLoudnessNormalizationToggle(sink) },
        // Dedicated Heretical LN
        // callback, mirroring onReplayGainEnabledChanged (:4030-4040) EXACTLY.
        // The Heretical LN gesture claims normalizationSource only; decision.rgSink
        // is deliberately DISCARDED (never applied via settingsVm.setRgSink) — the
        // Heretical gain path is rgSink-blind, so writing the global rgSink selector
        // from this gesture would be a pure cross-transport leak, clobbering an
        // independently-active RG-on-HARDWARE selection on an unrelated policy.
        onLoudnessNormalizationHereticalToggle = { enabled ->
            val decision = com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideLoudnessToggle(
                requestedSink = if (enabled) {
                    com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL
                } else {
                    com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED
                },
                currentSource = settingsVm.normalizationSource.value,
            )
            decision.normalizationSource?.let { settingsVm.setNormalizationSource(it) }
        },
        lnConsentAcknowledged = viewModel.lnConsentAcknowledged.collectAsStateWithLifecycle().value,
        onLnConsentAccept = { viewModel.acceptLoudnessConsent() },
        lnAcquisitionEnabled = viewModel.acquisitionEnabled.collectAsStateWithLifecycle().value,
        lnMeasuredCoveragePercent = viewModel.loudnessCoverageSnapshot.collectAsStateWithLifecycle().value?.coveragePercent,
        onLnInviteFullSpeedScan = {
            navController.navigate(Screen.LibraryManagement.route) {
                launchSingleTop = true
            }
        },
        // Per-channel HVC balance sliders.
        // Rendered when hvcCapabilitySupportsHardwareBalance is true (HVC_CAPABLE_PER_CHANNEL
        // or HVC_CAPABLE_BOTH topology). Both sliders surface enabled at 0 dB default.
        hvcBalanceLeftDb = settingsVm.hvcBalanceLeftDb.collectAsStateWithLifecycle().value,
        hvcBalanceRightDb = settingsVm.hvcBalanceRightDb.collectAsStateWithLifecycle().value,
        onHvcBalanceChanged = { leftDb, rightDb ->
            settingsVm.setHvcBalanceLeftDb(leftDb)
            settingsVm.setHvcBalanceRightDb(rightDb)
        },
        hvcCapabilitySupportsHardwareBalance = settingsVm.hvcCapabilitySupportsBalance.collectAsStateWithLifecycle().value,
        policyChangeEnabled = policyChangeEnabled,
        onAdvancedDiagnosticsTap = {
            navController.navigate(Screen.AdvancedDiagnostics.route) {
                launchSingleTop = true
            }
        },
        onArtificersAnnexTap = {
            navController.navigate(Screen.ArtificersAnnex.route) {
                launchSingleTop = true
            }
        },
        onCodexTap = {
            navController.navigate(Screen.Codex.route) {
                launchSingleTop = true
            }
        },
        // Heretika dais always reachable; content gated inside.
        onHeretikaTap = {
            navController.navigate(Screen.Heretika.route) {
                launchSingleTop = true
            }
        },
        onLegalTap = {
            navController.navigate(Screen.Legal.route) {
                launchSingleTop = true
            }
        },
        onLibraryManagementTap = {
            navController.navigate(Screen.LibraryManagement.route) {
                launchSingleTop = true
            }
        },
        // Settings → DISPLAY → Text Contrast ›.
        onTextContrastTap = {
            navController.navigate(Screen.TextContrast.route) {
                launchSingleTop = true
            }
        },
        onForgeConnectTap = {
            navController.navigate(Screen.ForgeConnect.route) {
                launchSingleTop = true
            }
        },
        scrobblingState = scrobblingState,
        onLastFmConnectClick = {
            activity.lastFmError = null
            coroutineScope.launch {
                // Double-tap guard: if a pending token already exists, OAuth is
                // already in flight. A second tap would overwrite the keystore with a new
                // token while the browser is authorizing the first, causing Last.fm error 14
                // on callback. No-op silently; the pending token is cleared on completion.
                if (com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
                        .loadPendingRequestToken(context) != null
                ) {
                    return@launch
                }
                try {
                    val apiClient = com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient(
                        com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient.BUILD_API_KEY,
                        com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient.BUILD_API_SECRET,
                    )
                    val authHelper = com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmAuthHelper(apiClient)
                    val token = authHelper.fetchRequestToken()
                    // Last.fm auth:
                    // Persist the request token before launching the browser so the callback
                    // can retrieve it on both warm-start (onNewIntent) and cold-start (onCreate)
                    // paths — including process-kill during the browser step (A14).
                    com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore.storePendingRequestToken(context, token)
                    val url = authHelper.buildAuthUrl(token)
                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                } catch (e: Exception) {
                    activity.lastFmError = "Connection failed — API key not configured."
                }
            }
        },
        onLastFmSignOut = {
            com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore.deleteAll(context)
            activity.lastFmAuthenticated = false
            activity.lastFmUsername = null
            activity.lastFmError = null  // Symmetric with onLastFmConnectClick error clear
            coroutineScope.launch { stateStore.setLastFmEnabled(false) }
        },
        onLastFmToggle = { enabled ->
            coroutineScope.launch { stateStore.setLastFmEnabled(enabled) }
        },
        onListenBrainzValidate = { token ->
            lbError = null
            coroutineScope.launch {
                val apiClient = com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient()
                val helper = com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzAuthHelper(apiClient)
                when (val outcome = helper.validateAndGetUsername(token)) {
                    is com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ValidationOutcome.Valid -> {
                        com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore.storeToken(context, token)
                        com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore.storeUsername(context, outcome.username)
                        lbUsername = outcome.username
                        lbAuthenticated = true
                        stateStore.setListenBrainzEnabled(true)
                    }
                    is com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ValidationOutcome.Invalid -> {
                        lbError = outcome.message
                    }
                    is com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ValidationOutcome.Error -> {
                        lbError = outcome.exception.message ?: "Validation failed"
                    }
                }
            }
        },
        onListenBrainzSignOut = {
            com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore.deleteAll(context)
            lbAuthenticated = false
            lbUsername = null
            coroutineScope.launch { stateStore.setListenBrainzEnabled(false) }
        },
        onListenBrainzToggle = { enabled ->
            coroutineScope.launch { stateStore.setListenBrainzEnabled(enabled) }
        },
        lastFmError = activity.lastFmError,
        listenBrainzError = lbError,
        servers = enrolledServers,
        onAddServer = onAddServer,
        onEditServerCredentials = onEditServerCredentials,
        onAddServerJellyfin = onAddServerJellyfin,
        onEditServerCredentialsJellyfin = onEditServerCredentialsJellyfin,
        onQuickConnectInitiate = onQuickConnectInitiate,
        onQuickConnectPoll = onQuickConnectPoll,
        onUnenrollServer = onUnenrollServer,
        onLoadEditServerDefaults = onLoadEditServerDefaults,
        onLoadEditServerDefaultsJellyfin = onLoadEditServerDefaultsJellyfin,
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
        // ── Sanctum Anamnesium unlock wiring ──────────────────
        // sanctumUnlocked: reads from SanctumPreferenceStore; Flow<Boolean>
        // collected as State so the logo switches to single-tap silent mode
        // immediately after the 10-tap rite completes without recomposition lag.
        sanctumUnlocked = run {
            val sanctumStore = remember {
                com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.from(context)
            }
            sanctumStore.sanctumUnlocked.collectAsStateWithLifecycle(initialValue = false).value
        },
        // Silent re-entry (sanctumUnlocked == true, single tap): no Veil-welding,
        // no dialog. Navigate to bare route (no showWelcome arg → defaults false).
        onSanctumNavigate = {
            navController.navigate(Screen.Sanctum.ROUTE_SILENT) {
                launchSingleTop = true
            }
        },
        // Welcome path (tap-10 success): SettingsScreen has just snapshotted its
        // host view into `capturedFacade` (a frozen image of the current Settings
        // page). Hand it to the parent so VeilWelding renders it through phases
        // 1–2 (line draws over the frozen page, page stays visible), then navigate
        // to the Sanctum so it composes BEHIND the facade. In phase 3 the facade
        // splits along the seam — the listener sees the Settings page itself part
        // to reveal Sanctum beneath.
        // Fires exactly once per install lifetime (sanctum_unlocked false→true).
        onSanctumNavigateWelcome = { capturedFacade ->
            onTriggerVeilWelding(capturedFacade)
            navController.navigate(Screen.Sanctum.ROUTE_WELCOME) {
                launchSingleTop = true
            }
        },
        // One-shot grants: Adept of the Ten Taps + Faithful of the
        // First Watch (if install date qualifies). Writes DataStore unlock sentinel.
        onSanctumFirstUnlock = { _ ->
            val sanctumStore =
                com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.from(context)
            coroutineScope.launch {
                sanctumStore.setSanctumUnlocked(true)
                // Ten-taps gesture row. The gesture row's startTs is the
                // tap moment; the first_watch laurel reads
                // PackageInfo.firstInstallTime directly at eval time so
                // the lambda's installTimeMs parameter is informational
                // only and intentionally unused here.
                com.voxmachinaaudio.player.data.sanctum.SanctumWriter
                    .getInstance(context)
                    .recordUiGesture("ten_taps")
            }
        },
        // Heretical route picker plumbing: Speaker row and USB shared-mixer rows.
        // hereticalRoutes is now a raw StateFlow passed down
        // and collected inside OutputDevicePicker, completing the route-list flow cure.
        hereticalRoutes = viewModel.hereticalBtRoutes,
        // Pass the StateFlow straight down — the picker
        // collects it locally. Reading .value here would recompose the non-skippable
        // SettingsScreen on every tap (the whole-screen flash, present even when idle).
        // hereticalUsbRoutes and wiredConnected are now also
        // passed as raw StateFlows (nullable, matching the ViewModel source nullability) and
        // collected INSIDE OutputDevicePicker, joining the existing Steady-Picker collection
        // block there. The ?: emptyList() / ?: false null-coalescing defaults migrate into the
        // consumer-local collection (Invariant I: behavior unchanged).
        hereticalRouteSelectionFlow = viewModel.hereticalRouteSelection,
        onHereticalRouteSelected = { productName, profile ->
            viewModel.selectHereticalRoute(productName, profile)
        },
        onHereticalSpeakerSelected = { viewModel.selectHereticalSpeaker() },
        hereticalUsbRoutes = viewModel.hereticalUsbRoutes,
        onHereticalUsbSelected = { productName, deviceId ->
            viewModel.selectHereticalUsbRoute(productName, deviceId)
        },
        // Wired headphone row gating and selection callback.
        wiredConnected = viewModel.wiredConnected, // Raw StateFlow
        onHereticalWiredSelected = { viewModel.selectHereticalWiredRoute() },
        // Reads the derived hereticalRouteSettled.
        // Pass the StateFlow down; the picker collects it locally,
        // confining the settle-bounce recomposition to the picker rather than the whole screen.
        hereticalRouteSettledFlow = viewModel.hereticalRouteSettled,
        // The creed's published inputs and its rate SELECTION door
        // (SettingsViewModel -> PlaybackService.selectModulatedTargetDsdRate).
        modulatedInputs = settingsVm.modulatedRateInputs,
        onModulatedRateSelected = { rate -> settingsVm.selectModulatedTargetDsdRate(rate) },
        wideTargetInputs = settingsVm.wideTargetInputs,
        onWideTargetSelected = { selection -> settingsVm.selectWideOutputTarget(selection) },
        // The crossfade lengths, from the VM mirrors; commits go through the VM.
        transitionSeconds = settingsVm.transitionSeconds.collectAsStateWithLifecycle().value,
        skipSeconds = settingsVm.skipSeconds.collectAsStateWithLifecycle().value,
        onTransitionSecondsChange = { seconds -> settingsVm.setTransitionSeconds(seconds) },
        onSkipSecondsChange = { seconds -> settingsVm.setSkipSeconds(seconds) },
    )
}

// ---- Legal Route ----

@Composable
private fun LegalRoute(navController: NavController) {
    LegalScreen(
        onLicensesTap = {
            navController.navigate(Screen.Licenses.route) {
                launchSingleTop = true
            }
        },
        onBack = { navController.popBackStack() },
    )
}

// ---- Library Management Route ----

// ---- Text Contrast Route ----
//
// House pattern (mirrors SettingsRoute, MainActivity.kt ~:3452/:3435): a
// Route-local `remember { PlaybackStateStore(context) }` + a fresh
// `collectAsStateWithLifecycle` read, rather than threading the store/level
// down from the setContent root. `PlaybackStateStore` wraps a process-wide
// DataStore singleton, so this Route-local instance and the app-wide root
// provider read/write the SAME underlying `text_contrast_level` key — a
// commit here relights every converted read-text site (and the exemplar)
// live via the root's own collector. No ViewModel needed.
@Composable
private fun TextContrastRoute(navController: NavController) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember { com.voxmachinaaudio.player.persistence.PlaybackStateStore(context) }
    // FIXUP first-frame seed (mirrors the root provider's own seed idiom,
    // MainActivity.kt ~:509-513): without it, this Route-local collector
    // defaults to 0 for one frame before hydrating from DataStore, so the
    // subpage slider renders at Standard then snaps to the persisted level —
    // the same flash the root provider was seeded to avoid, now visible on
    // the very screen that sets the level. runBlocking is justified per the
    // same reasoning as the root seed: a single cached DataStore read on the
    // route's cold-enter path, not a per-frame cost.
    val seededLevel = remember { kotlinx.coroutines.runBlocking { store.textContrastLevel.first() } }
    val level by store.textContrastLevel.collectAsStateWithLifecycle(initialValue = seededLevel)
    val scope = rememberCoroutineScope()
    TextContrastScreen(
        level = level,
        onLevelChange = { newLevel -> scope.launch { store.setTextContrastLevel(newLevel) } },
        onBack = { navController.popBackStack() },
    )
}

@Composable
private fun LibraryManagementRoute(
    viewModel: PlaybackViewModel,
    navController: NavController,
) {
    val stripArticleOnArtistSort by viewModel.stripArticleOnArtistSort.collectAsStateWithLifecycle()

    LibraryManagementScreen(
        stripArticleOnArtistSort = stripArticleOnArtistSort,
        onStripArticleOnArtistSortChanged = viewModel::setStripArticleOnArtistSort,
        onLibraryRootsTap = {
            navController.navigate(Screen.LibraryRoots.route) {
                launchSingleTop = true
            }
        },
        onManageDuplicatesTap = {
            navController.navigate(Screen.ManageDuplicates.route) {
                launchSingleTop = true
            }
        },
        onMetadataArtworkTap = {
            navController.navigate(Screen.MetadataArtwork.route) {
                launchSingleTop = true
            }
        },
        // The loudness
        // subpage tap-out, seated below Metadata & Artwork.
        onLoudnessManagementTap = {
            navController.navigate(Screen.LoudnessManagement.route) {
                launchSingleTop = true
            }
        },
        onBack = { navController.popBackStack() },
    )
}

// ---- Loudness Measurement Route ----
//
// The entire §9 acquisition/coverage/
// full-speed cluster plus the backup/restore/
// export ceremony, relocated here verbatim from LibraryManagementRoute so
// Library Management is once again a lean nav page. All SAF launcher + dialog
// state lives at this Route layer (LoudnessManagementScreen stays a dumb
// parameter-driven composable), mirroring the sibling MetadataArtworkRoute.

@Composable
private fun LoudnessManagementRoute(
    viewModel: PlaybackViewModel,
    navController: NavController,
) {
    // ── Carried measure ─────────
    //
    // SAF ceremony lives at the Route layer (LoudnessManagementScreen stays a
    // dumb parameter-driven composable, same split SanctumScreen.kt/
    // EqScreen.kt keep between their own screen bodies and this pattern —
    // except here the screen has no ViewModel of its own, so the launchers
    // live here instead of in the screen composable).
    //
    // Three launchers:
    //   - backupLauncher: CreateDocument("application/gzip") — mirrors
    //     SanctumScreen.kt's preserveLauncher shape exactly.
    //   - restoreLauncher: OpenDocument() — mirrors SanctumScreen.kt's
    //     restoreLauncher shape (preview-before-commit).
    //   - csvExportLauncher: CreateDocument("text/csv") — mirrors
    //     EqScreen.kt's exportLauncher shape (single-shot write + toast).
    val g6Context = androidx.compose.ui.platform.LocalContext.current
    val g6Scope = rememberCoroutineScope()

    var backupInFlight by remember { mutableStateOf(false) }
    var pendingBackupBytes by remember { mutableStateOf<ByteArray?>(null) }
    var restoreInFlight by remember { mutableStateOf(false) }
    var pendingRestoreArchive by remember {
        mutableStateOf<com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchive?>(null)
    }
    var showBackupExplainerDialog by remember { mutableStateOf(false) }
    var restoreResultMessage by remember { mutableStateOf<String?>(null) }

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/gzip"),
    ) { uri ->
        val bytes = pendingBackupBytes
        pendingBackupBytes = null
        if (uri == null || bytes == null) {
            backupInFlight = false
            return@rememberLauncherForActivityResult
        }
        g6Scope.launch {
            try {
                g6Context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw java.io.IOException("openOutputStream returned null for $uri")
                android.widget.Toast.makeText(
                    g6Context,
                    "Measurements backed up.",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.e("LoudnessArchive", "Backup write failed", t)
                android.widget.Toast.makeText(
                    g6Context,
                    "Backup failed. Check that you have space and access, then try again.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } finally {
                backupInFlight = false
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) {
            restoreInFlight = false
            return@rememberLauncherForActivityResult
        }
        g6Scope.launch {
            try {
                val bytes = g6Context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw java.io.IOException("openInputStream returned null for $uri")
                when (val preview = viewModel.previewLoudnessArchive(bytes)) {
                    is com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.ImportPreview.Ok ->
                        pendingRestoreArchive = preview.archive
                    is com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.ImportPreview.Malformed ->
                        android.widget.Toast.makeText(
                            g6Context,
                            "This file isn't a measurement backup the Engine recognizes.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    is com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.ImportPreview.FormatTooNew ->
                        android.widget.Toast.makeText(
                            g6Context,
                            "This backup was made by a newer version of the Engine. Update and try again.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    is com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.ImportPreview.FormatTooOld ->
                        android.widget.Toast.makeText(
                            g6Context,
                            "This backup is from an unsupported older version and can't be restored.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.e("LoudnessArchive", "Restore preview failed", t)
                android.widget.Toast.makeText(
                    g6Context,
                    "Could not read that file. Try picking it again, or choose a different file.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } finally {
                restoreInFlight = false
            }
        }
    }

    val csvExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        g6Scope.launch {
            try {
                val csv = viewModel.exportLoudnessMeasurementsCsv()
                    ?: throw IllegalStateException("service not yet connected")
                val out = g6Context.contentResolver.openOutputStream(uri)
                    ?: throw java.io.IOException("openOutputStream returned null for $uri")
                out.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                android.widget.Toast.makeText(
                    g6Context,
                    "Measurements exported.",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.e("LoudnessExport", "CSV export failed", t)
                android.widget.Toast.makeText(
                    g6Context,
                    "Export failed. Check that you have space and access, then try again.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    // ── Backup explainer — parallels SanctumScreen.kt's "Preserve the
    // Annals" dialog. Copy states plainly what the file contains:
    // the measured loudness values AND the track
    // titles/artists/audio details used to match them back to the library —
    // no overclaim of privacy in either direction, and no listening history
    // or play statistics (that IS true and worth saying, since a listener
    // familiar with the Sanctum's own sealed-archive ceremony might
    // otherwise wonder). Dialog-height + scroll wrapper
    // mirrors SanctumScreen.kt's own canonical pattern
    // (CleanupDuplicatesDialog.kt:56) for a body this long.
    if (showBackupExplainerDialog) {
        AlertDialog(
            onDismissRequest = { showBackupExplainerDialog = false },
            containerColor = com.voxmachinaaudio.player.ui.theme.MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Back Up Measurements") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        "Saves the loudness values the Engine has measured for your library to a file you keep — on cloud storage, a computer, or removable media of your choosing.\n\nThe file contains your measured loudness values along with the track titles, artists, and audio details used to match them back to your library. No play history and no listening statistics are included.\n\nThe file can be used to restore your measurements onto this device or another one, so a rescan starts from where you left off instead of from zero.",
                        color = com.voxmachinaaudio.player.ui.theme.SoftWhite,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !backupInFlight,
                    onClick = {
                        backupInFlight = true
                        showBackupExplainerDialog = false
                        g6Scope.launch {
                            try {
                                val bytes = viewModel.exportLoudnessArchive()
                                    ?: throw IllegalStateException("service not yet connected")
                                pendingBackupBytes = bytes
                                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                                    .format(java.util.Date())
                                backupLauncher.launch("vox-loudness-$stamp.gz")
                            } catch (t: Throwable) {
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                android.util.Log.e("LoudnessArchive", "Collect+compress failed", t)
                                android.widget.Toast.makeText(
                                    g6Context,
                                    "Backup failed. Check that you have space and access, then try again.",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                backupInFlight = false
                            }
                        }
                    },
                ) {
                    Text(
                        text = if (backupInFlight) "Saving..." else "Save Backup",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !backupInFlight,
                    onClick = { showBackupExplainerDialog = false },
                ) {
                    Text(
                        text = "Not yet",
                        color = com.voxmachinaaudio.player.ui.theme.DimWhite,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    // ── Restore consent — appears after the file previews successfully.
    // Lighter than the Sanctum restore dialog: The restore never overwrites the
    // device's own measurements ("restore fills
    // gaps only"), so there is no destructive-overwrite warning to give.
    val pendingArchive = pendingRestoreArchive
    if (pendingArchive != null) {
        var commitInFlight by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!commitInFlight) pendingRestoreArchive = null },
            containerColor = com.voxmachinaaudio.player.ui.theme.MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Restore Measurements?") },
            text = {
                Text(
                    "This file carries ${pendingArchive.rowCount} measured tracks. The Engine will match them against your library and fill in any that aren't already measured — it will never replace a value your device has measured itself.",
                    color = com.voxmachinaaudio.player.ui.theme.SoftWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !commitInFlight,
                    onClick = {
                        commitInFlight = true
                        g6Scope.launch {
                            try {
                                val result = viewModel.commitLoudnessRestore(pendingArchive)
                                    ?: throw IllegalStateException("service not yet connected")
                                pendingRestoreArchive = null
                                restoreResultMessage =
                                    "${result.matched} filled in · ${result.skippedAmbiguous} couldn't be matched " +
                                        "with confidence · ${result.matchedButSkippedAlreadyMeasured} already measured on this device"
                            } catch (t: Throwable) {
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                android.util.Log.e("LoudnessArchive", "Restore commit failed", t)
                                android.widget.Toast.makeText(
                                    g6Context,
                                    "Restore stopped partway. Tracks already restored are kept — try again to continue.",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                pendingRestoreArchive = null
                            } finally {
                                commitInFlight = false
                            }
                        }
                    },
                ) {
                    Text(
                        text = if (commitInFlight) "Restoring..." else "Restore",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !commitInFlight,
                    onClick = { pendingRestoreArchive = null },
                ) {
                    Text(
                        text = "Not yet",
                        color = com.voxmachinaaudio.player.ui.theme.DimWhite,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    // ── Restore-result disclosure — a plain listener-language count report
    // ("report counts to the listener"), shown once the
    // commit completes.
    val resultMessage = restoreResultMessage
    if (resultMessage != null) {
        AlertDialog(
            onDismissRequest = { restoreResultMessage = null },
            containerColor = com.voxmachinaaudio.player.ui.theme.MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Restore Complete") },
            text = {
                Text(
                    resultMessage,
                    color = com.voxmachinaaudio.player.ui.theme.SoftWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { restoreResultMessage = null }) {
                    Text(
                        text = "Done",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    LoudnessManagementScreen(
        onBack = { navController.popBackStack() },
        acquisitionEnabled = viewModel.acquisitionEnabled.collectAsStateWithLifecycle().value,
        onAcquisitionEnabledChanged = { enabled -> viewModel.setAcquisitionEnabled(enabled) },
        // SAME consent flag + accept
        // action the Settings LN path already wires (viewModel.lnConsentAcknowledged /
        // viewModel.acceptLoudnessConsent at this file's SettingsScreen call site) —
        // one consent state, two enable surfaces, never a second derivation.
        consentAcknowledged = viewModel.lnConsentAcknowledged.collectAsStateWithLifecycle().value,
        onConsentAccept = { viewModel.acceptLoudnessConsent() },
        coverageSnapshot = viewModel.loudnessCoverageSnapshot.collectAsStateWithLifecycle().value,
        acquisitionStatus = viewModel.loudnessAcquisitionStatus.collectAsStateWithLifecycle().value,
        fullSpeedEnabled = viewModel.fullSpeedEnabled.collectAsStateWithLifecycle().value,
        onFullSpeedEnabledChanged = { enabled -> viewModel.setFullSpeedEnabled(enabled) },
        onBackupTap = { showBackupExplainerDialog = true },
        onRestoreTap = {
            restoreInFlight = true
            restoreLauncher.launch(arrayOf("*/*"))
        },
        onExportMeasurementsTap = {
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                .format(java.util.Date())
            csvExportLauncher.launch("vox-loudness-$stamp.csv")
        },
    )
}

// ---- Enrichment routes ----

/**
 * The
 * [com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen]
 * hub's own Route.
 * Otherwise nav-only — no worker scheduling, no SAF ceremony of its
 * own; that's ALL AcoustID-specific and lives in [AcoustIdSettingsRoute] or
 * Discogs-specific and lives in [DiscogsSettingsRoute].
 *
 * **Reads the SAME [enrichmentPreferenceStore] instance
 * every other enrichment Route reads, live, purely to surface each
 * source row's own On/Off state** (`MetadataArtworkScreen`'s own class
 * KDoc) — never writes it; the toggle itself still lives one hop deeper, on
 * each source's own settings screen.
 */
@Composable
private fun MetadataArtworkRoute(
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
    navController: NavController,
) {
    val acoustIdEgressConsentEnabled by enrichmentPreferenceStore.egressConsentEnabled.collectAsStateWithLifecycle()
    val discogsEgressConsentEnabled by enrichmentPreferenceStore.discogsEgressConsentEnabled.collectAsStateWithLifecycle()
    com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen(
        onAcoustIdTap = {
            navController.navigate(Screen.AcoustIdSettings.route) { launchSingleTop = true }
        },
        onDiscogsTap = {
            navController.navigate(Screen.DiscogsSettings.route) { launchSingleTop = true }
        },
        onRecentUpdatesTap = {
            navController.navigate(Screen.RecentUpdates.route) { launchSingleTop = true }
        },
        onBack = { navController.popBackStack() },
        acoustIdEgressConsentEnabled = acoustIdEgressConsentEnabled,
        discogsEgressConsentEnabled = discogsEgressConsentEnabled,
    )
}

/**
 * Consent hub.
 * Reads/writes
 * [enrichmentPreferenceStore] directly (the egress-consent and local-compute flags); every
 * other enrichment write path reads the SAME store instance
 * (constructed once, activity-scoped — see `enrichmentPreferenceStore`'s own
 * construction-site comment in `setContent {}`).
 *
 * **Relocated verbatim — this is the
 * earlier `MetadataArtworkRoute` body**, now reached one hop below the hub
 * ([MetadataArtworkRoute] above) via [Screen.AcoustIdSettings], rendering
 * [com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSettingsScreen]
 * (the earlier `MetadataArtworkScreen` body, itself relocated verbatim —
 * that screen's own class KDoc). No logic here changed — only the
 * destination screen composable it calls at the bottom was renamed.
 */
@Composable
private fun AcoustIdSettingsRoute(
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
    playbackVm: com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel,
    navController: NavController,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val egressConsentEnabled by enrichmentPreferenceStore.egressConsentEnabled.collectAsStateWithLifecycle()
    val enrichmentEnabled by enrichmentPreferenceStore.enrichmentEnabled.collectAsStateWithLifecycle()
    val submissionConsentEnabled by enrichmentPreferenceStore.submissionConsentEnabled.collectAsStateWithLifecycle()

    // Entry-row live subtext. Sources
    // [PlaybackViewModel.folderTree] — built from the UNFILTERED [_allSongs]
    // feed (the folder browser's own physical/unfiltered exemption, per that
    // property's class KDoc), NOT [playbackVm.songs] (the Tracks-tab
    // filtered/searched/sorted view). The "every in-library folder" rule
    // must hold regardless of any active Tracks-tab search/filter; the SAME
    // tree the picker below now sources, and the SAME exclusion DAO wired
    // into the SQL candidate filter — this count is therefore never a second
    // derivation of scope, only a summary of it.
    val scopeTree by playbackVm.folderTree.collectAsStateWithLifecycle()
    val excludedFolderDao = remember(context) {
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context).excludedFingerprintFolderDao()
    }
    val exclusions by excludedFolderDao.allFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val scopeSummary = remember(scopeTree, exclusions) {
        com.voxmachinaaudio.player.data.FolderScopeFold.scopeSummary(
            scopeTree,
            exclusions.map { it.folderPath }.toSet(),
        )
    }

    // The AcoustID leg's
    // own live progress status; the null-when-not-running poll
    // (PlaybackViewModel.acoustIdEnrichmentProgressStatus).
    val acoustIdProgressStatus by playbackVm.acoustIdEnrichmentProgressStatus.collectAsStateWithLifecycle()

    com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSettingsScreen(
        egressConsentEnabled = egressConsentEnabled,
        onEgressConsentChanged = { enabled ->
            scope.launch { enrichmentPreferenceStore.setEgressConsentEnabled(enabled) }
            // Scheduler-activation trigger — mirrors
            // LoudnessAcquisitionController's own flip-triggers-(re)schedule
            // idiom. Enabling admits ScanWorkClass.ENRICHMENT_FETCH's egress-consent
            // gate and kicks one pass immediately (WorkManager's own
            // enqueueUniqueWork/KEEP idiom, EnrichmentFetchWorker.enqueue's
            // own KDoc); disabling cancels any queued/retrying pass so
            // dormant-code=zero-egress holds promptly rather than waiting for
            // that pass's own next egress-consent re-check.
            // "Wires the
            // enqueue/periodic-schedule... mirror LoudnessAcquisitionController/
            // BackfillWorkerInitializer") — the one-time enqueue above drains
            // only the queue as it stood at THIS tap; the periodic schedule
            // is what picks up songs a LATER background scan fingerprints.
            // periodic schedule lives ONLY while consent is granted —
            // scheduled on enable, cancelled on disable, symmetric with the
            // one-time request immediately above.
            if (enabled) {
                com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.enqueue(context)
                com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.schedulePeriodic(context)
                // Ensure the persistent
                // EnrichmentScanner poll loop is running. Idempotent (a no-op
                // if the fingerprint toggle already started it); either
                // toggle alone is enough to want the loop alive
                // (EnrichmentAcquisitionController's own class KDoc).
                com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.start(context)
                // The one-time legacy-FAILED reset (LegacyEnrichmentFailureReset) and the recurring re-admit action (EnrichmentReadmission) are both retired: an operational failure never
                // produces a terminal row for any re-admit mechanism to act
                // on any more. No trigger needed HERE.
            } else {
                // cancelAll also clears
                // any live self-rechain continuation (rotating slots A/B),
                // which the pre-redesign cancelUniqueWork(WORK_NAME) +
                // cancelPeriodic pair alone would have left running.
                com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.cancelAll(context)
                // The loop's OWN fetch half
                // rides through the egress-consent check reading false regardless; only stop the
                // whole controller once BOTH toggles are off (the fingerprint
                // half may still legitimately need it running).
                if (!enrichmentEnabled) {
                    com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.stop()
                }
            }
        },
        enrichmentEnabled = enrichmentEnabled,
        onEnrichmentEnabledChanged = { enabled ->
            scope.launch { enrichmentPreferenceStore.setEnrichmentEnabled(enabled) }
            // (ScanWorkClass.ENRICHMENT_FINGERPRINT)
            // The local-compute toggle is the gate here, NOT the egress-consent toggle (the
            // onEgressConsentChanged branch above) — a distinct toggle, a distinct
            // WorkManager schedule. Mirrors onEgressConsentChanged's own
            // enable/disable schedule+kick / cancel shape.
            if (enabled) {
                com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker.schedulePeriodic(context)
                com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker.kickNow(context)
                // Same idempotent ensure-running
                // call as the egress-consent branch above; either toggle alone
                // starts the loop.
                com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.start(context)
            } else {
                // cancelAll also clears
                // any live self-rechain continuation (rotating slots A/B).
                com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker.cancelAll(context)
                if (!egressConsentEnabled) {
                    com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.stop()
                }
            }
        },
        fingerprintScopeInFolders = scopeSummary.inScopeFolders,
        fingerprintScopeTotalFolders = scopeSummary.totalFolders,
        onFingerprintScopeTap = {
            navController.navigate(Screen.FingerprintScope.route) { launchSingleTop = true }
        },
        onReviewQueueTap = {
            navController.navigate(Screen.ReviewQueue.route) { launchSingleTop = true }
        },
        // "Recent Updates" moved to the hub (
        // source-agnostic, [MetadataArtworkRoute]'s own class KDoc).
        submissionConsentEnabled = submissionConsentEnabled,
        onSubmissionConsentChanged = { enabled ->
            scope.launch { enrichmentPreferenceStore.setSubmissionConsentEnabled(enabled) }
            // The periodic dead-process backstop
            // (ContributionWorker.schedulePeriodic's own KDoc) was built but
            // never wired to any production trigger, leaving it unreachable
            // dead code. This mirrors onEgressConsentChanged's own
            // EnrichmentFetchWorker.schedulePeriodic/cancelAll wiring
            // immediately above — the submission-consent toggle is THIS
            // feature's own "feature re-enable"/"feature off" moment.
            if (enabled) {
                com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker.schedulePeriodic(context)
            } else {
                com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker.cancelAll(context)
            }
        },
        onContributeTap = {
            navController.navigate(Screen.AcoustIdSubmission.route) { launchSingleTop = true }
        },
        // fires
        // ONLY once AcoustIdSettingsScreen's own confirm dialog is accepted.
        // The reset use-case owns the DB transaction + worker reschedule
        // (EnrichmentIdentificationRestart's own class KDoc); this Route
        // just dispatches it into the screen's own rememberCoroutineScope,
        // the same scope every other write callback on this Route already
        // uses.
        onRestartIdentification = {
            scope.launch {
                com.voxmachinaaudio.player.data.enrichment.EnrichmentIdentificationRestart.restart(context)
            }
        },
        // The confirm dialog's own
        // scope-count read, dispatched fresh at pill-tap time by the footer
        // itself (RestartIdentificationFooter's own KDoc), never eagerly on
        // composition. Same AppDatabase singleton every other write on this
        // Route already resolves.
        onRequestRestartScopeCount = {
            com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context)
                .pendingEnrichmentDao()
                .countEligibleForRestart()
        },
        progressStatus = acoustIdProgressStatus,
        onBack = { navController.popBackStack() },
    )
}

/**
 * The Discogs spoke's own Route.
 * Mirrors [AcoustIdSettingsRoute]'s own "read/write
 * [enrichmentPreferenceStore] directly, schedule/cancel the worker on
 * flip" shape — the SAME store instance, a DIFFERENT flag
 * ([com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.discogsEgressConsentEnabled],
 * never bundled with [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.egressConsentEnabled]).
 *
 * **Activation wiring — the INERT pipeline becomes user-activatable HERE.**
 * The primary Discogs driver is
 * now the persistent [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner]
 * poll loop (mirroring the AcoustID leg). On the flip to `true` this branch
 * fires `DiscogsFetchWorker.schedulePeriodic` (the dead-process backstop) +
 * `DiscogsAcquisitionController.start` (the live loop); the historical
 * one-time `DiscogsFetchWorker.enqueue(KEEP)` is RETIRED here, superseded by
 * the loop's own immediate drive. On the flip to `false`, `.cancelAll` +
 * `DiscogsAcquisitionController.stop` fire. Default-DENY holds: nothing
 * schedules, nothing egresses, `pending_discogs_enrichment` stays empty until
 * THIS toggle is explicitly turned on (the loop re-reads consent every
 * iteration regardless).
 */
@Composable
private fun DiscogsSettingsRoute(
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
    playbackVm: com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel,
    navController: NavController,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val discogsEgressConsentEnabled by enrichmentPreferenceStore.discogsEgressConsentEnabled.collectAsStateWithLifecycle()

    // The live
    // "N of M folders" entry-row subtext. Mirrors AcoustIdSettingsRoute's
    // own scopeSummary derivation exactly (same UNFILTERED folderTree, same
    // FolderScopeFold.scopeSummary), against the SEPARATE
    // excludedDiscogsFolderDao/`excluded_discogs_folders` set.
    val scopeTree by playbackVm.folderTree.collectAsStateWithLifecycle()
    val excludedDiscogsFolderDao = remember(context) {
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context).excludedDiscogsFolderDao()
    }
    val discogsExclusions by excludedDiscogsFolderDao.allFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val discogsScopeSummary = remember(scopeTree, discogsExclusions) {
        com.voxmachinaaudio.player.data.FolderScopeFold.scopeSummary(
            scopeTree,
            discogsExclusions.map { it.folderPath }.toSet(),
        )
    }

    // mirrors
    // AcoustIdSettingsRoute's own acoustIdProgressStatus wiring exactly.
    val discogsProgressStatus by playbackVm.discogsEnrichmentProgressStatus.collectAsStateWithLifecycle()

    com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsSettingsScreen(
        discogsEgressConsentEnabled = discogsEgressConsentEnabled,
        onDiscogsEgressConsentChanged = { enabled ->
            scope.launch { enrichmentPreferenceStore.setDiscogsEgressConsentEnabled(enabled) }
            if (enabled) {
                // The persistent
                // DiscogsScanner poll loop is now the PRIMARY Discogs driver
                // (mirrors AcoustID's EnrichmentAcquisitionController). The
                // one-time DiscogsFetchWorker.enqueue(KEEP) is superseded by
                // the loop's own immediate drive, and is retired here; only
                // schedulePeriodic remains, as the dead-process backstop that
                // wakes work while the app process is not alive to run the
                // loop. Single-flight guards the loop-vs-periodic race.
                com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchWorker.schedulePeriodic(context)
                com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController.start(context)
            } else {
                com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchWorker.cancelAll(context)
                // Only ONE toggle governs the Discogs loop (no sibling flag
                // keeping it alive, unlike AcoustID's two) — stop unconditionally.
                com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController.stop()
            }
        },
        folderScopeInFolders = discogsScopeSummary.inScopeFolders,
        folderScopeTotalFolders = discogsScopeSummary.totalFolders,
        onFolderScopeTap = {
            navController.navigate(Screen.DiscogsFolderScope.route) { launchSingleTop = true }
        },
        onReviewQueueTap = {
            navController.navigate(Screen.DiscogsReviewQueue.route) { launchSingleTop = true }
        },
        // mirrors
        // AcoustIdSettingsRoute's own onRestartIdentification wiring exactly.
        onRestartIdentification = {
            scope.launch {
                com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsIdentificationRestart.restart(context)
            }
        },
        // Mirrors AcoustIdSettingsRoute's
        // own onRequestRestartScopeCount wiring exactly.
        onRequestRestartScopeCount = {
            com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context)
                .pendingDiscogsEnrichmentDao()
                .countEligibleForRestart()
        },
        progressStatus = discogsProgressStatus,
        onBack = { navController.popBackStack() },
    )
}

/**
 * **R-TWOPANE — the Discogs review queue↔detail master/detail host.**
 *
 * Mirrors [ReviewQueuePaneHost] EXACTLY (reusing
 * [decideTwoPane]/[com.voxmachinaaudio.player.ui.layout.TwoPaneHost],
 * ADAPTABLE reuse of the shape) — [TwoPaneSpecs.DiscogsReview][com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.DiscogsReview]
 * instead of `EnrichmentReview`, [DiscogsReviewQueueScreen]/
 * [DiscogsVerdictDetailScreen] instead of their AcoustID siblings. Selection
 * lives in [DiscogsReviewViewModel.selectedSongId] (same rotation-adopt
 * rationale as that field's AcoustID twin).
 */
@Composable
private fun DiscogsReviewPaneHost(
    vm: com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel,
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
    navController: NavController,
) {
    val selectedSongId by vm.selectedSongId.collectAsStateWithLifecycle()
    // ("consent gate on the
    // Discogs image egress") — collected HERE (not re-collected separately
    // inside the right-pane branch) so both the placeholder's own
    // resolving-state read and the detail content's own thread-through
    // share one live value.
    val discogsEgressConsentEnabled by enrichmentPreferenceStore.discogsEgressConsentEnabled.collectAsStateWithLifecycle()
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val windowWidthDp = maxWidth.value.toInt()
        val decision = remember(windowWidthDp) {
            com.voxmachinaaudio.player.ui.layout.decideTwoPane(
                windowWidthDp,
                com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.DiscogsReview,
            )
        }
        if (decision is com.voxmachinaaudio.player.ui.layout.TwoPaneDecision.TwoPane) {
            com.voxmachinaaudio.player.ui.layout.TwoPaneHost(
                spec = com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.DiscogsReview,
                left = {
                    DiscogsReviewQueueContent(
                        vm = vm,
                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                        onOpenDetail = { songId -> vm.selectSong(songId) },
                        onBack = { navController.popBackStack() },
                        selectedSongId = selectedSongId,
                    )
                },
                right = {
                    val sel = selectedSongId
                    if (sel == null) {
                        DiscogsReviewDetailPlaceholder(vm = vm)
                    } else {
                        DiscogsReviewDetailContent(
                            vm = vm,
                            songId = sel,
                            showBack = false,
                            onBack = {},
                            // A selection whose row leaves the
                            // live queue collapses the right pane to the
                            // placeholder, never a ghost detail.
                            onVanished = { vm.selectSong(null) },
                            discogsEgressConsentEnabled = discogsEgressConsentEnabled,
                        )
                    }
                },
            )
        } else {
            DiscogsReviewQueueContent(
                vm = vm,
                enrichmentPreferenceStore = enrichmentPreferenceStore,
                // Narrow push-nav — write the selection through too, so a
                // rotation to a wide window adopts this song rather than
                // dropping it.
                onOpenDetail = { songId ->
                    vm.selectSong(songId)
                    navController.navigate(Screen.DiscogsReviewDetail.route(songId)) { launchSingleTop = true }
                },
                onBack = { navController.popBackStack() },
                // Row highlight is a TWO-PANE-only affordance — single-pane
                // passes null.
                selectedSongId = null,
            )
        }
    }
}

@Composable
private fun DiscogsReviewQueueContent(
    vm: com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel,
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
    onOpenDetail: (Long) -> Unit,
    onBack: () -> Unit,
    selectedSongId: Long? = null,
) {
    // Full-parity build — sortedQueueRows, not the raw unsorted queueRows
    // (mirrors ReviewQueueDetailContent's own R7-E "sortedQueueRows, not
    // raw" fix).
    val rows by vm.sortedQueueRows.collectAsStateWithLifecycle()
    val rowStates by vm.rowStates.collectAsStateWithLifecycle()
    val sortMode by vm.sortMode.collectAsStateWithLifecycle()
    val selectedCandidateRank by vm.selectedCandidateRank.collectAsStateWithLifecycle()
    // ("fill-all silent partial
    // sweep") — the scope status line.
    val fillAllSummary by vm.fillAllSummary.collectAsStateWithLifecycle()
    // The live consent value, threaded to the screen's
    // own empty-state so "consent OFF" and "genuinely caught up" read
    // differently, mirroring the AcoustID sibling's own wiring.
    val discogsEgressConsentEnabled by enrichmentPreferenceStore.discogsEgressConsentEnabled.collectAsStateWithLifecycle()
    // The confidence-tier
    // filter's live selection.
    val selectedConfidenceTier by vm.selectedConfidenceTier.collectAsStateWithLifecycle()
    // The pinned row's own
    // live mode selection.
    val applyMode by vm.applyMode.collectAsStateWithLifecycle()
    com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewQueueScreen(
        rows = rows,
        rowStates = rowStates,
        onOpenDetail = onOpenDetail,
        // The queue-row "Fill in"
        // quick-accept dispatches FILL-ONLY (honorToggles = false), so a
        // CONFLICT overwrite the listener toggled ON in the detail screen can
        // never ride this bare "Fill in" tap into a silent overwrite. The
        // detail screen's own Accept (ReviewDetailContent below) keeps the
        // default honorToggles = true, the explicit per-field consent path.
        onAccept = { songId -> vm.accept(songId, honorToggles = false) },
        onBack = onBack,
        discogsEgressConsentEnabled = discogsEgressConsentEnabled,
        sortMode = sortMode,
        onSortModeChange = { mode -> vm.setSortMode(mode) },
        selectedCandidateRank = selectedCandidateRank,
        // Review-queue parity/polish — "Fill all shown" scoped to the
        // selected tier, mirroring EnrichmentReviewQueueScreen's own
        // tier-scoped bulk-accept trigger.
        // This closure now only fires from the Screen's own
        // manifest-dialog Apply button (the Screen gates the trigger itself
        // on selectedConfidenceTier != null and confirms via
        // EnrichmentManifestDialog before ever calling this), not from a
        // bare unscoped tap.
        //
        // This closure captures
        // `applyMode` LIVE via the `collectAsStateWithLifecycle()` `by`
        // delegate above (:5196), so every recomposition reads whatever
        // mode is pinned at THAT moment; it is not a one-time snapshot
        // frozen at composition. This is implicit-capture wiring — a future
        // refactor that hoists `applyMode` into a `remember { }` (or any
        // other non-recomposition-tracked holder) here would silently
        // reintroduce staleness (a switched mode never reaching this
        // closure's own dispatch).
        onFillAll = { vm.fillAll(selectedConfidenceTier, applyMode) },
        fillAllSummary = fillAllSummary,
        onDismissFillAllSummary = { vm.dismissFillAllSummary() },
        selectedSongId = selectedSongId,
        selectedConfidenceTier = selectedConfidenceTier,
        onSelectConfidenceTier = { tier -> vm.setSelectedConfidenceTier(tier) },
        applyMode = applyMode,
        onApplyModeChange = { mode -> vm.setApplyMode(mode) },
    )
}

/** Part A — the two-pane right-pane placeholder, mirrors [ReviewDetailPlaceholder]'s
 *  own three-way split. Was a
 *  two-way split (selectable / else "No Discogs matches yet.") that
 *  false-zeroed while the LEFT pane still had genuinely-resolving rows;
 *  now selectable / resolving / genuinely-none, matching the AcoustID
 *  sibling exactly, copy routed through [DiscogsReviewCopy] (were inline
 *  literals). */
@Composable
private fun DiscogsReviewDetailPlaceholder(
    vm: com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel,
) {
    val voxDims = com.voxmachinaaudio.player.ui.util.LocalVoxDimensions.current
    val rows by vm.sortedQueueRows.collectAsStateWithLifecycle()
    val hasSelectableRows = rows.any { it is com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow.Ready }
    val hasResolvingRows = rows.any { it is com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow.Resolving }
    Box(
        modifier = Modifier.fillMaxSize().background(com.voxmachinaaudio.player.ui.theme.MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            when {
                hasSelectableRows -> com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.SELECT_SONG_PLACEHOLDER
                // Songs in flight but none ready yet — say so, don't read as idle.
                hasResolvingRows -> com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.RIGHT_PANE_RESOLVING
                else -> com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.RIGHT_PANE_NO_QUEUE
            },
            style = MaterialTheme.typography.bodyMedium,
            color = com.voxmachinaaudio.player.ui.theme.DimWhite,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(horizontal = voxDims.horizontalPadding),
        )
    }
}

/**
 * Full parity with
 * AcoustID:[DiscogsVerdictDetailScreen][com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsVerdictDetailScreen]'s
 * own Route. **R-TWOPANE (Part A)** — mirrors [ReviewQueueDetailRoute]'s own
 * rotation-adopt shape (previously single-pane-only, disclosed scope cut,
 * now BUILT): re-checks the window width via its own [BoxWithConstraints],
 * and on a two-pane-qualifying width, ADOPTS this song as the shared VM
 * selection and pops back to the queue host (which renders it in the right
 * pane) instead of showing the pushed single-pane detail redundantly beside
 * itself.
 */
@Composable
private fun DiscogsReviewDetailRoute(
    vm: com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel,
    songId: Long,
    navController: NavController,
    // ("consent gate on the
    // Discogs image egress") — this Route previously had no way to read the
    // live consent value at all; needed so the single-pane push-nav
    // destination can thread it down to the edition picker's own thumbnail
    // gate, same as the two-pane host already does.
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
) {
    val discogsEgressConsentEnabled by enrichmentPreferenceStore.discogsEgressConsentEnabled.collectAsStateWithLifecycle()
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val windowWidthDp = maxWidth.value.toInt()
        val decision = remember(windowWidthDp) {
            com.voxmachinaaudio.player.ui.layout.decideTwoPane(
                windowWidthDp,
                com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.DiscogsReview,
            )
        }
        if (decision is com.voxmachinaaudio.player.ui.layout.TwoPaneDecision.TwoPane) {
            LaunchedEffect(Unit) {
                vm.selectSong(songId)
                navController.popBackStack(Screen.DiscogsReviewQueue.route, inclusive = false)
            }
        } else {
            DiscogsReviewDetailContent(
                vm = vm,
                songId = songId,
                showBack = true,
                onBack = { navController.popBackStack() },
                onVanished = { navController.popBackStack() },
                discogsEgressConsentEnabled = discogsEgressConsentEnabled,
            )
        }
    }
}

/** Shared verdict-detail body — the single-pane nav destination
 *  ([DiscogsReviewDetailRoute]) and the two-pane right pane
 *  ([DiscogsReviewPaneHost]) both render this. Mirrors [ReviewQueueDetailContent]'s
 *  own shape. */
@Composable
private fun DiscogsReviewDetailContent(
    vm: com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel,
    songId: Long,
    showBack: Boolean,
    onBack: () -> Unit,
    onVanished: () -> Unit,
    // No default; both
    // callers (DiscogsReviewDetailRoute, DiscogsReviewPaneHost) must supply
    // the live value explicitly.
    discogsEgressConsentEnabled: Boolean,
) {
    val rows by vm.sortedQueueRows.collectAsStateWithLifecycle()
    val candidate = rows
        .filterIsInstance<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow.Ready>()
        .map { it.candidate }
        .find { it.songId == songId }

    if (candidate == null) {
        LaunchedEffect(songId) { onVanished() }
        return
    }

    val selectedCandidateRankMap by vm.selectedCandidateRank.collectAsStateWithLifecycle()
    val selectedCandidateRank = selectedCandidateRankMap[songId]

    // Full-parity build — mirrors ReviewQueueDetailContent's own "seeded
    // DEFAULT toggle map sourced from the EFFECTIVE (picked) candidate"
    // fix — never a stale rank-0 default once a listener has picked a
    // release.
    //
    // This does not hand-duplicate
    // vm.fieldAcceptStateFor's own (defaults + touched) logic locally.
    // `fieldAcceptStateMap` is collected here (its read inside
    // `remember`'s key list is what makes THIS composable recompose when a
    // toggle flips the ViewModel's backing map — `fieldAcceptStateFor`
    // itself reads `_fieldAcceptState.value` directly, not this `by`
    // delegate, so Compose has no other subscription point to key off of),
    // but the ACTUAL derivation is the single shared function now, never a
    // second hand-rolled copy of its own logic.
    val fieldAcceptStateMap by vm.fieldAcceptState.collectAsStateWithLifecycle()
    val effectiveCandidate = candidate.discogsWithCandidateSelection(selectedCandidateRank)
    val fieldAcceptState = remember(fieldAcceptStateMap, effectiveCandidate) {
        vm.fieldAcceptStateFor(effectiveCandidate)
    }

    val rowStates by vm.rowStates.collectAsStateWithLifecycle()

    com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsVerdictDetailScreen(
        candidate = candidate,
        fieldAcceptState = fieldAcceptState,
        writeState = rowStates[songId] ?: com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState.Idle,
        onToggleField = { field -> vm.toggleField(candidate, field, selectedCandidateRank) },
        onAccept = { vm.accept(songId) },
        onKeepAsIs = { vm.keepAsIs(candidate, selectedCandidateRank) },
        // The shared header's own
        // "Select all" wired to DiscogsReviewViewModel.selectAll, the exact
        // inverse of onKeepAsIs immediately above (same effective-candidate
        // key-off, same selectedCandidateRank).
        onSelectAll = { vm.selectAll(candidate, selectedCandidateRank) },
        // "Clear all" wired to
        // DiscogsReviewViewModel.clearAll, NOT onKeepAsIs (that call marks
        // the queue-leave stamp on the AcoustID leg's own vm; on THIS leg it
        // was already local-only, but the header control must read the SAME
        // semantics on both legs).
        onClearAll = { vm.clearAll(candidate, selectedCandidateRank) },
        // Full-parity build — there is no separate `retry` method on
        // DiscogsReviewViewModel (that ViewModel's own class KDoc: the
        // leaner single accept(songId) entry point re-derives everything
        // live at dispatch, so "retry" is simply re-dispatching the same
        // call, not a distinct code path AcoustID's own `retry(candidate)`
        // needs).
        onRetry = { vm.accept(songId) },
        onBack = onBack,
        showBack = showBack,
        selectedCandidateRank = selectedCandidateRank,
        onSelectCandidate = { rank -> vm.setSelectedCandidate(songId, rank) },
        discogsEgressConsentEnabled = discogsEgressConsentEnabled,
        // "Confirm
        // before reset": true iff the listener has TOUCHED a field choice
        // for this song (the raw _fieldAcceptState carries an entry, distinct
        // from the resolved defaults `fieldAcceptState` above). Drives the
        // repick-reset confirmation in the detail screen.
        hasTouchedFieldChoices = fieldAcceptStateMap.containsKey(songId),
    )
}

/**
 * The Discogs
 * folder-scope picker's own Route. Mirrors [FingerprintScopeRoute] verbatim
 * — same diff-and-apply-minimal-writes shape,
 * against [com.voxmachinaaudio.player.data.db.ExcludedDiscogsFolderDao]/
 * `excluded_discogs_folders` instead of the fingerprint sibling's own table.
 * Renders the SAME [com.voxmachinaaudio.player.ui.screens.enrichment.FingerprintScopeScreen]
 * composable, supplying [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy]'s
 * own copy parameters (that composable's own class KDoc "Reused verbatim
 * for the Discogs folder-scope" section).
 */
@Composable
private fun DiscogsFolderScopeRoute(
    playbackVm: com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel,
    navController: NavController,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val excludedDiscogsFolderDao = remember(context) {
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context).excludedDiscogsFolderDao()
    }
    val exclusionRows by excludedDiscogsFolderDao.allFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val exclusions = remember(exclusionRows) { exclusionRows.map { it.folderPath }.toSet() }
    val tree by playbackVm.folderTree.collectAsStateWithLifecycle()

    fun applyExclusions(newExclusions: Set<String>) {
        scope.launch {
            // The diff-write + toRemove-
            // gated driver wake live in the DiscogsFolderRescope use case (one
            // tested owner). A re-inclusion (toRemove) wakes the
            // Discogs loop so newly in-scope songs are admitted+fetched WITHOUT
            // a consent toggle — the field defect this prevents.
            com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFolderRescope.apply(
                dao = excludedDiscogsFolderDao,
                currentExclusions = exclusions,
                newExclusions = newExclusions,
            ) {
                com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController.startAndNudge(context)
                // Same-shaped confirmation the
                // Restart action gives, fired on the same toRemove re-inclusion
                // gate so the listener sees the background lookup start.
                android.widget.Toast.makeText(
                    context,
                    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.RESCOPE_REINCLUDE_CONFIRMED_TOAST,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    com.voxmachinaaudio.player.ui.screens.enrichment.FingerprintScopeScreen(
        tree = tree,
        exclusions = exclusions,
        onToggleFolder = { path, checked ->
            applyExclusions(
                com.voxmachinaaudio.player.data.FolderScopeFold.toggleFolderExclusion(
                    tree, exclusions, path, checked,
                ),
            )
        },
        onSelectAllInFolder = { path ->
            applyExclusions(
                com.voxmachinaaudio.player.data.FolderScopeFold.toggleFolderExclusion(
                    tree, exclusions, path, checked = true,
                ),
            )
        },
        onSelectNoneInFolder = { path ->
            applyExclusions(
                com.voxmachinaaudio.player.data.FolderScopeFold.toggleFolderExclusion(
                    tree, exclusions, path, checked = false,
                ),
            )
        },
        onBack = { navController.popBackStack() },
        screenTitle = com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.FOLDER_SCOPE_SCREEN_TITLE,
        summaryLine = com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy::folderScopeSummaryLine,
        blocklistDisclosure = com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.FOLDER_SCOPE_BLOCKLIST_DISCLOSURE,
        reincludeSweepbackDisclosure = com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.FOLDER_SCOPE_REINCLUDE_SWEEPBACK_DISCLOSURE,
        opaqueSubtitle = com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.FOLDER_SCOPE_OPAQUE_SUBTITLE,
    )
}

/**
 * The "Contribute to AcoustID"
 * screen's Route. Mirrors [AcoustIdSettingsRoute]'s own "collect the
 * ViewModel's StateFlow, wire callbacks straight through" shape — no local
 * state of its own beyond what [AcoustIdSubmissionViewModel] already owns
 * (selection/submit survive Settings-tab back-navigation the same way
 * [enrichmentReviewVm]'s state does, per that ViewModel's own activity-scoped
 * construction-site comment).
 */
@Composable
private fun AcoustIdSubmissionRoute(
    vm: com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel,
    navController: NavController,
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
) {
    val uiState by vm.uiState.collectAsStateWithLifecycle()
    // The two-tab surface's own live
    // sources. Both are WhileSubscribed StateFlows (vm's own class KDoc);
    // collecting them HERE (the Route, always composed while this screen is
    // reachable) is what keeps their upstream Room Flow actually running.
    val unsubmittedCandidates by vm.unsubmittedCandidates.collectAsStateWithLifecycle()
    val submittedRows by vm.submittedRows.collectAsStateWithLifecycle()
    val selectedTab by vm.selectedTab.collectAsStateWithLifecycle()
    // The SAME two upstream toggles
    // MetadataArtworkRoute already collects (local compute, egress consent
    // network egress); this screen's own empty-candidate-list state needs
    // to know whether they're BOTH on to distinguish "nothing to send yet
    // because the feature is off" from "all caught up".
    val egressConsentEnabled by enrichmentPreferenceStore.egressConsentEnabled.collectAsStateWithLifecycle()
    val enrichmentEnabled by enrichmentPreferenceStore.enrichmentEnabled.collectAsStateWithLifecycle()
    com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionScreen(
        userKeyPresent = uiState.userKeyPresent,
        // vm.saveKey/removeKey/submit return a Job (test-await idiom, see
        // AcoustIdSubmissionViewModel's own class KDoc) — wrapped in a
        // block lambda here so this Route matches the screen's Unit-
        // returning callback signatures without a bare callable-reference
        // return-type mismatch.
        onSaveKey = { key -> vm.saveKey(key) },
        onRemoveKey = { vm.removeKey() },
        candidates = unsubmittedCandidates,
        selectedSongIds = uiState.selectedSongIds,
        onToggleSelected = vm::setSelected,
        onSelectAll = vm::selectAll,
        onSelectNone = vm::selectNone,
        submitState = uiState.submitState,
        // The attestation dialog inside AcoustIdSubmissionScreen
        // is the sole caller of this lambda; vm.submit() itself resolves the
        // User key via its own injected loadKey seam, so this Route
        // never touches the raw key.
        onConfirmSubmit = { vm.submit() },
        onDismissSubmitResult = vm::dismissSubmitResult,
        onBack = { navController.popBackStack() },
        upstreamTogglesOn = egressConsentEnabled && enrichmentEnabled,
        selectedTab = selectedTab,
        onSelectTab = vm::selectTab,
        submittedRows = submittedRows,
    )
}

/**
 * Reads [PlaybackViewModel.folderTree]
 * (built from the UNFILTERED [PlaybackViewModel] `_allSongs` feed — the
 * folder browser's own physical/unfiltered exemption — NOT
 * [PlaybackViewModel.songs], the Tracks-tab filtered/searched/sorted view;
 * The "every in-library folder" rule must hold regardless of any active
 * search/filter) and [ExcludedFingerprintFolderDao] the entry-row subtext at
 * [MetadataArtworkRoute] sources — one live tree, one live exclusion set, no
 * second derivation. Writes route through
 * [FolderScopeFold.toggleFolderExclusion]'s pure diff: this Route function
 * is the ONLY place that turns that diff into actual
 * [ExcludedFingerprintFolderDao.exclude]/[ExcludedFingerprintFolderDao.include]
 * calls — [FolderScopeFold] itself never touches Room (kept pure/testable per
 * its own class KDoc).
 */
@Composable
private fun FingerprintScopeRoute(
    playbackVm: com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel,
    navController: NavController,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val excludedFolderDao = remember(context) {
        com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context).excludedFingerprintFolderDao()
    }
    val exclusionRows by excludedFolderDao.allFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val exclusions = remember(exclusionRows) { exclusionRows.map { it.folderPath }.toSet() }
    val tree by playbackVm.folderTree.collectAsStateWithLifecycle()

    /**
     * Diffs [newExclusions] against the live [exclusions] set and issues the
     * minimal [ExcludedFingerprintFolderDao] writes to reach it — never a
     * blanket includeAll()+re-insert-everything, so an unrelated exclusion
     * row untouched by this one tap is never round-tripped through a
     * delete+reinsert for no reason.
     */
    fun applyExclusions(newExclusions: Set<String>) {
        scope.launch {
            // mirrors DiscogsFolderRescope
            // A re-inclusion (toRemove) wakes the AcoustID loop
            // promptly; latency-tightening only here, since the loop
            // already self-heals within ≤5 s on its own poll tick.
            com.voxmachinaaudio.player.data.enrichment.FingerprintFolderRescope.apply(
                dao = excludedFolderDao,
                currentExclusions = exclusions,
                newExclusions = newExclusions,
            ) {
                com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.startAndNudge(context)
                // Mirrors the Discogs leg's
                // re-inclusion confirmation (same toRemove gate).
                android.widget.Toast.makeText(
                    context,
                    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.RESCOPE_REINCLUDE_CONFIRMED_TOAST,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    com.voxmachinaaudio.player.ui.screens.enrichment.FingerprintScopeScreen(
        tree = tree,
        exclusions = exclusions,
        onToggleFolder = { path, checked ->
            applyExclusions(
                com.voxmachinaaudio.player.data.FolderScopeFold.toggleFolderExclusion(
                    tree, exclusions, path, checked,
                ),
            )
        },
        onSelectAllInFolder = { path ->
            applyExclusions(
                com.voxmachinaaudio.player.data.FolderScopeFold.toggleFolderExclusion(
                    tree, exclusions, path, checked = true,
                ),
            )
        },
        onSelectNoneInFolder = { path ->
            applyExclusions(
                com.voxmachinaaudio.player.data.FolderScopeFold.toggleFolderExclusion(
                    tree, exclusions, path, checked = false,
                ),
            )
        },
        onBack = { navController.popBackStack() },
    )
}

/**
 * tablet-landscape master/detail host for the review
 * queue↔detail pair. On a two-pane-qualifying width: left = queue, right = the
 * selected song's detail (or the placeholder). On narrow/portrait (
 * collapse): the prior push-nav — `onOpenDetail` navigates to
 * [Screen.ReviewQueueDetail] AND writes the selection through, so a later
 * rotation to a wide window can ADOPT it (see [ReviewQueueDetailRoute]'s
 * width-adopt bounce) rather than dropping it.
 *
 * **Selection lives in [EnrichmentReviewViewModel.selectedSongId], not a
 * `rememberSaveable` local.** The pane host is only composed at the
 * [Screen.ReviewQueue] destination; a local could not be read by the sibling
 * [Screen.ReviewQueueDetail] destination on the narrow→wide transition. Hoisting
 * to the Activity-scoped VM (which survives both navigation and the rotation
 * config-change) is what closes the rotation gap.
 */
@Composable
private fun ReviewQueuePaneHost(
    vm: com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel,
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
    songDao: com.voxmachinaaudio.player.data.db.SongDao,
    navController: NavController,
) {
    val selectedSongId by vm.selectedSongId.collectAsStateWithLifecycle()
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val windowWidthDp = maxWidth.value.toInt()
        val decision = remember(windowWidthDp) {
            com.voxmachinaaudio.player.ui.layout.decideTwoPane(
                windowWidthDp,
                com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.EnrichmentReview,
            )
        }
        if (decision is com.voxmachinaaudio.player.ui.layout.TwoPaneDecision.TwoPane) {
            com.voxmachinaaudio.player.ui.layout.TwoPaneHost(
                spec = com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.EnrichmentReview,
                left = {
                    ReviewQueueContent(
                        vm = vm,
                        enrichmentPreferenceStore = enrichmentPreferenceStore,
                        onOpenDetail = { songId -> vm.selectSong(songId) },
                        onBack = { navController.popBackStack() },
                        selectedSongId = selectedSongId,
                    )
                },
                right = {
                    val sel = selectedSongId
                    if (sel == null) {
                        ReviewDetailPlaceholder(vm = vm)
                    } else {
                        ReviewQueueDetailContent(
                            vm = vm,
                            songId = sel,
                            songDao = songDao,
                            showBack = false,
                            onBack = {},
                            // A selection whose row leaves the live queue
                            // (revert / rescan / deletion) collapses the right pane
                            // to the placeholder, never a ghost detail. NOTE: accept
                            // does NOT remove the row (no deleteBySongId caller
                            // exists), so an accepted song's detail stays showing
                            // "Applied" here, consistent with the single-pane flow —
                            // this path fires only on an actual removal.
                            onVanished = { vm.selectSong(null) },
                        )
                    }
                },
            )
        } else {
            ReviewQueueContent(
                vm = vm,
                enrichmentPreferenceStore = enrichmentPreferenceStore,
                // Narrow push-nav — write the selection through too (Playlists
                // shape) so a rotation to a wide window adopts this song rather
                // than dropping it.
                onOpenDetail = { songId ->
                    vm.selectSong(songId)
                    navController.navigate(Screen.ReviewQueueDetail.route(songId)) { launchSingleTop = true }
                },
                onBack = { navController.popBackStack() },
                // Row highlight is a TWO-PANE-only affordance (it correlates the
                // list row with the adjacent detail pane). In single-pane there
                // is no detail pane, so pass null — the VM selection still exists
                // for rotation-adopt, it just doesn't tint a lone list.
                selectedSongId = null,
            )
        }
    }
}

@Composable
private fun ReviewQueueContent(
    vm: com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel,
    enrichmentPreferenceStore: com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore,
    onOpenDetail: (Long) -> Unit,
    onBack: () -> Unit,
    selectedSongId: Long? = null,
) {
    // sortedQueueRows, not the raw unsorted queueRows.
    val rows by vm.sortedQueueRows.collectAsStateWithLifecycle()
    val rowStates by vm.rowStates.collectAsStateWithLifecycle()
    val sortMode by vm.sortMode.collectAsStateWithLifecycle()
    val selectedCandidateRank by vm.selectedCandidateRank.collectAsStateWithLifecycle()
    // The local-compute toggle, live, so the
    // empty-queue state can tell "genuinely caught up" apart from "never
    // populated because fingerprint-compute is off" (EnrichmentReviewQueueScreen's
    // own `fingerprintComputeEnabled` KDoc).
    val fingerprintComputeEnabled by enrichmentPreferenceStore.enrichmentEnabled.collectAsStateWithLifecycle()

    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen(
        rows = rows,
        rowStates = rowStates,
        onOpenDetail = onOpenDetail,
        // R7-E — the picker's own live pick threads into the quick-accept
        // dispatch, mirroring the detail screen's own accept call site.
        onSingleVerdictAccept = { candidate -> vm.singleVerdictAccept(candidate, selectedCandidateRank[candidate.songId]) },
        onAcceptTier = { tier -> vm.acceptTier(tier) },
        onBack = onBack,
        fingerprintComputeEnabled = fingerprintComputeEnabled,
        selectedSongId = selectedSongId,
        sortMode = sortMode,
        onSortModeChange = { mode -> vm.setSortMode(mode) },
        selectedCandidateRank = selectedCandidateRank,
        // AW-N3 merge-readiness remediation — live per-song ART
        // toggle state for the bulk manifest's "replaces existing info" list
        // (EnrichmentReviewQueueScreen's own fieldAcceptStateFor param KDoc).
        fieldAcceptStateFor = { candidate -> vm.fieldAcceptStateFor(candidate) },
    )
}

/** The two-pane right-pane placeholder. Context-aware
 *  When the queue has selectable songs it prompts the listener to
 *  pick one; when it does NOT (all caught up / lookup or compute off) it says so
 *  neutrally instead of telling them to "select from the list" that isn't there.
 *  The LEFT pane still carries the actionable "why." */
@Composable
private fun ReviewDetailPlaceholder(
    vm: com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel,
) {
    val voxDims = com.voxmachinaaudio.player.ui.util.LocalVoxDimensions.current
    val rows by vm.sortedQueueRows.collectAsStateWithLifecycle()
    val hasSelectableRows =
        rows.any { it is com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready }
    val hasResolvingRows =
        rows.any { it is com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Resolving }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(com.voxmachinaaudio.player.ui.theme.MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            when {
                hasSelectableRows ->
                    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.SELECT_SONG_PLACEHOLDER
                // Songs in flight but none ready yet — say so, don't read as idle.
                hasResolvingRows ->
                    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.RIGHT_PANE_RESOLVING
                else ->
                    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.RIGHT_PANE_NO_QUEUE
            },
            style = MaterialTheme.typography.bodyMedium,
            color = com.voxmachinaaudio.player.ui.theme.DimWhite,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(horizontal = voxDims.horizontalPadding),
        )
    }
}

@Composable
private fun ReviewQueueDetailRoute(
    vm: com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel,
    songId: Long,
    songDao: com.voxmachinaaudio.player.data.db.SongDao,
    navController: NavController,
) {
    // Rotation-adopt: this
    // pushed detail is a SEPARATE nav destination, so it — not the queue host —
    // is what's composed after a portrait→landscape rotation. If the window now
    // qualifies for two-pane, adopt this song as the shared VM selection and pop
    // back to the queue host, which renders it in the right pane. Otherwise the
    // ordinary single-pane detail, whose back / vanished-row both pop the stack.
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val windowWidthDp = maxWidth.value.toInt()
        val decision = remember(windowWidthDp) {
            com.voxmachinaaudio.player.ui.layout.decideTwoPane(
                windowWidthDp,
                com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs.EnrichmentReview,
            )
        }
        if (decision is com.voxmachinaaudio.player.ui.layout.TwoPaneDecision.TwoPane) {
            LaunchedEffect(Unit) {
                vm.selectSong(songId)
                navController.popBackStack(Screen.ReviewQueue.route, inclusive = false)
            }
        } else {
            ReviewQueueDetailContent(
                vm = vm,
                songId = songId,
                songDao = songDao,
                showBack = true,
                onBack = { navController.popBackStack() },
                onVanished = { navController.popBackStack() },
            )
        }
    }
}

/**
 * Shared verdict-detail body — the single-pane nav destination
 * ([ReviewQueueDetailRoute]) and the two-pane right pane
 * ([ReviewQueuePaneHost]) both render this. [onVanished] fires when the song
 * has left the live queue (revert/rescan/deletion, or a race ahead of
 * navigation): the nav case pops, the two-pane case clears the selection — the
 * "live song table is truth" posture (EnrichmentReviewRepository), never a
 * stale or blank detail. Accept does NOT trigger this — an accepted
 * row stays in the queue showing "Applied" (no `deleteBySongId` caller exists;
 * queue-hygiene of accepted rows is a pre-existing carry).
 * [showBack] is forwarded to the screen's own header-back suppression (false in
 * two-pane, where the list is adjacent).
 */
@Composable
private fun ReviewQueueDetailContent(
    vm: com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel,
    songId: Long,
    songDao: com.voxmachinaaudio.player.data.db.SongDao,
    showBack: Boolean,
    onBack: () -> Unit,
    onVanished: () -> Unit,
) {
    // sortedQueueRows, not the raw unsorted queueRows.
    val rows by vm.sortedQueueRows.collectAsStateWithLifecycle()
    val candidate = rows
        .filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>()
        .map { it.candidate }
        .find { it.songId == songId }

    if (candidate == null) {
        LaunchedEffect(songId) { onVanished() }
        return
    }

    val selectedCandidateRankMap by vm.selectedCandidateRank.collectAsStateWithLifecycle()
    val selectedCandidateRank = selectedCandidateRankMap[songId]

    // The seeded DEFAULT toggle map is now sourced
    // from the EFFECTIVE (picked) candidate, mirroring the detail screen's
    // own effectiveCandidate derivation (EnrichmentVerdictDetailScreen.kt)
    // and the ViewModel's own acceptToggledFields/singleVerdictAccept fix —
    // never the raw rank-0 candidate a stale default could silently diverge
    // from once a listener has picked an edition.
    val fieldAcceptStateMap by vm.fieldAcceptState.collectAsStateWithLifecycle()
    val effectiveCandidate = candidate.withCandidateSelection(selectedCandidateRank)
    val defaults = com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.defaultFieldAcceptState(effectiveCandidate)
    val touched = fieldAcceptStateMap[songId]
    val fieldAcceptState = if (touched == null) defaults else defaults + touched

    val rowStates by vm.rowStates.collectAsStateWithLifecycle()

    // R7-E — the song's OWN existing embedded art, read fresh per
    // songId (produceState re-runs the suspend block whenever the key
    // changes — a re-derivation, not a live Flow, matching SongDao.findSongById's
    // own one-shot suspend shape; `null` while loading or absent, same
    // fallback [BeforeAfterArtRow][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentVerdictDetailScreen]
    // already renders as the [VinylGroovePlaceholder] "before" tile).
    val existingAlbumArtUri by androidx.compose.runtime.produceState<String?>(initialValue = null, songId) {
        value = songDao.findSongById(songId)?.albumArtUri
    }

    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentVerdictDetailScreen(
        candidate = candidate,
        fieldAcceptState = fieldAcceptState,
        writeState = rowStates[songId] ?: com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState.Idle,
        onToggleField = { field -> vm.toggleField(candidate, field, selectedCandidateRank) },
        onAcceptToggled = { vm.acceptToggledFields(candidate, selectedRank = selectedCandidateRank) },
        onKeepAsIs = { vm.keepAsIs(candidate, selectedCandidateRank) },
        // The shared header's own
        // "Select all" wired to EnrichmentReviewViewModel.selectAll, the
        // exact inverse of onKeepAsIs immediately above.
        onSelectAll = { vm.selectAll(candidate, selectedCandidateRank) },
        // "Clear all" wired to
        // EnrichmentReviewViewModel.clearAll, NOT onKeepAsIs. onKeepAsIs
        // stamps reviewedAtMs and drops the song from the review queue
        // (EnrichmentReviewRepository.markReviewed's own contract); the
        // header's local checkbox-reset control must NOT silently evict the
        // row from the queue.
        onClearAll = { vm.clearAll(candidate, selectedCandidateRank) },
        onRetry = { vm.retry(candidate) },
        onBack = onBack,
        showBack = showBack,
        selectedCandidateRank = selectedCandidateRank,
        onSelectCandidate = { rank -> vm.setSelectedCandidate(songId, rank) },
        existingAlbumArtUri = existingAlbumArtUri,
    )
}

@Composable
private fun RecentUpdatesRoute(
    vm: com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel,
    songDao: com.voxmachinaaudio.player.data.db.SongDao,
    navController: NavController,
) {
    val history by vm.appliedHistory.collectAsStateWithLifecycle()
    val rowStates by vm.rowStates.collectAsStateWithLifecycle()
    // The SAME live full-song Flow EnrichmentReviewRepository
    // already combines against (no new song-side query invented).
    val songs by songDao.allSongsForRediscovery().collectAsStateWithLifecycle(initialValue = emptyList())
    val songsById = remember(songs) { songs.associateBy { it.id } }

    com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentRecentUpdatesScreen(
        history = history,
        rowStates = rowStates,
        songDisplayFor = { songId -> songsById[songId]?.let { it.title to it.artist } },
        onRevertWholeSong = { songId -> vm.revertWholeSong(songId) },
        onRevertField = { songId, field -> vm.revertFields(songId, setOf(field)) },
        onBack = { navController.popBackStack() },
    )
}

// ---- Manage Duplicates Route ----

@Composable
private fun ManageDuplicatesRoute(
    viewModel: PlaybackViewModel,
    navController: NavController,
) {
    val canonicalPreference by viewModel.canonicalPreference.collectAsStateWithLifecycle()
    val dedupState by viewModel.runDedupState.collectAsStateWithLifecycle()
    val deduplicationActive by viewModel.logicalViewEnabled.collectAsStateWithLifecycle()
    val groups by viewModel.manageDuplicatesGroups.collectAsStateWithLifecycle()
    val anyMembershipsExist by viewModel.anyMembershipsExist.collectAsStateWithLifecycle()

    com.voxmachinaaudio.player.ui.screens.ManageDuplicatesScreen(
        canonicalPreference = canonicalPreference,
        onCanonicalPreferenceChange = { viewModel.setCanonicalPreference(it) },
        dedupState = dedupState,
        deduplicationActive = deduplicationActive,
        onScan = { viewModel.scanForDuplicates() },
        onRunDeduplication = { viewModel.applyDeduplication() },
        onResetGroupings = { viewModel.resetGroupings() },
        groups = groups,
        anyMembershipsExist = anyMembershipsExist,
        onOverride = { fingerprint, songId -> viewModel.overrideCanonical(fingerprint, songId) },
        onSplit = { songId -> viewModel.splitMember(songId) },
        onUnsplit = { songId -> viewModel.unsplitMember(songId) },
        onBack = {
            if (navController.currentBackStackEntry?.destination?.route == Screen.ManageDuplicates.route) {
                navController.popBackStack()
            }
        },
    )
}


@Composable
private fun DspRoute(
    viewModel: PlaybackViewModel,
    onOpenTuningStudio: () -> Unit,
    onOpenLoudnessManagement: () -> Unit,
    onOpenNormalizationSettings: () -> Unit,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
) {
    DspScreen(
        selectedTab = selectedTab,
        onTabSelected = onTabSelected,
        eqContent = { EqContent(viewModel = viewModel, onOpenTuningStudio = onOpenTuningStudio) },
        benedictionContent = {
            BenedictionContent(
                viewModel = viewModel,
                onOpenLoudnessManagement = onOpenLoudnessManagement,
                onOpenNormalizationSettings = onOpenNormalizationSettings,
            )
        },
        crossfeedContent = { CrossfeedContent(viewModel = viewModel) },
        resamplerContent = { ResamplerContent(viewModel = viewModel) },
        convolverContent = { ConvolverContent(viewModel = viewModel) },
    )
}

/**
 * The BassPrint pill's page. The ViewModel owns the toggle, the notch, the readout and the
 * ONE loudness-coverage status; this collects them. No Apply Now wiring: a flip and a release apply themselves.
 */
@Composable
private fun BenedictionContent(
    viewModel: PlaybackViewModel,
    onOpenLoudnessManagement: () -> Unit,
    onOpenNormalizationSettings: () -> Unit,
) {
    val enabled by viewModel.temperedEnabled.collectAsStateWithLifecycle()
    val notch by viewModel.temperedNotch.collectAsStateWithLifecycle()
    val readout by viewModel.benedictionReadout.collectAsStateWithLifecycle()
    val staticDiag by viewModel.staticDiagnostics.collectAsStateWithLifecycle()
    val dspMutationEnabled by viewModel.dspMutationEnabled.collectAsStateWithLifecycle()
    val coverage by viewModel.loudnessCoverageSnapshot.collectAsStateWithLifecycle()
    val acquisitionStatus by viewModel.loudnessAcquisitionStatus.collectAsStateWithLifecycle()
    val backfillRunning by viewModel.loudnessBackfillRunning.collectAsStateWithLifecycle()
    val measurementEnabled by viewModel.acquisitionEnabled.collectAsStateWithLifecycle()
    val consentAcknowledged by viewModel.lnConsentAcknowledged.collectAsStateWithLifecycle()
    val giveBackCanFlow by viewModel.benedictionGiveBackCanFlow.collectAsStateWithLifecycle()
    val gate by viewModel.benedictionGate.collectAsStateWithLifecycle()

    com.voxmachinaaudio.player.ui.screens.dsp.BenedictionSubSection(
        enabled = enabled,
        notch = notch,
        // The lockout's words follow the policy that holds it (LocalLockedByCreed, provided at the root).
        isBitPerfect = staticDiag.sessionPolicy?.refusesProcessorChain() == true,
        readout = readout,
        coverage = coverage,
        consentAcknowledged = consentAcknowledged,
        measurementEnabled = measurementEnabled,
        acquisitionStatus = acquisitionStatus,
        backfillRunning = backfillRunning,
        onSetEnabled = { viewModel.setTemperedEnabled(it) },
        onSetNotch = { viewModel.setTemperedNotch(it) },
        onOpenLoudnessManagement = onOpenLoudnessManagement,
        giveBackCanFlow = giveBackCanFlow,
        onOpenNormalizationSettings = onOpenNormalizationSettings,
        dspMutationEnabled = dspMutationEnabled,
        gate = gate,
    )
}

@Composable
private fun CrossfeedContent(viewModel: PlaybackViewModel) {
    val configuration by viewModel.crossfeedConfiguration.collectAsStateWithLifecycle()
    val staticDiag by viewModel.staticDiagnostics.collectAsStateWithLifecycle()
    val crossfeedButtonState by viewModel.crossfeedButtonState.collectAsStateWithLifecycle()
    val crossfeedBlockedReason by viewModel.crossfeedBlockedReason.collectAsStateWithLifecycle()
    val dspMutationEnabled by viewModel.dspMutationEnabled.collectAsStateWithLifecycle()
    val canApply = crossfeedButtonState == DspApplyDecisions.ButtonState.VISIBLE_ENABLED
    val applyBlockedReason =
        if (crossfeedButtonState == DspApplyDecisions.ButtonState.VISIBLE_DISABLED_WITH_REASON) {
            crossfeedBlockedReason
        } else {
            null
        }

    com.voxmachinaaudio.player.ui.screens.dsp.CrossfeedSubSection(
        configuration = configuration,
        // The lockout's words follow the policy that holds it (LocalLockedByCreed, provided at the root).
        isBitPerfect = staticDiag.sessionPolicy?.refusesProcessorChain() == true,
        canApply = canApply,
        applyBlockedReason = applyBlockedReason,
        onApplyNow = { viewModel.applyCrossfeedNow() },
        onSetEnabled = { viewModel.setCrossfeedEnabled(it) },
        onSetPreset = { viewModel.setCrossfeedPreset(it) },
        dspMutationEnabled = dspMutationEnabled,
    )
}

@Composable
private fun ConvolverContent(viewModel: PlaybackViewModel) {
    val configuration by viewModel.convolverConfiguration.collectAsStateWithLifecycle()
    val loadedIr by viewModel.loadedConvolverIr.collectAsStateWithLifecycle()
    val loadError by viewModel.convolverLoadError.collectAsStateWithLifecycle()
    val staticDiag by viewModel.staticDiagnostics.collectAsStateWithLifecycle()
    val dspMutationEnabled by viewModel.dspMutationEnabled.collectAsStateWithLifecycle()

    // Apply Now wiring via DspApplyOrchestrator.
    // Same pattern as ResamplerContent — the ViewModel exposes derived
    // StateFlows for button state and blocked reason; this Composable just
    // collects them and gates the overlay visibility.
    val convolverButtonState by viewModel.convolverButtonState.collectAsStateWithLifecycle()
    val convolverBlockedReason by viewModel.convolverBlockedReason.collectAsStateWithLifecycle()
    val canApply = convolverButtonState == DspApplyDecisions.ButtonState.VISIBLE_ENABLED
    val applyBlockedReason =
        if (convolverButtonState == DspApplyDecisions.ButtonState.VISIBLE_DISABLED_WITH_REASON) {
            convolverBlockedReason
        } else {
            null
        }

    com.voxmachinaaudio.player.ui.screens.dsp.ConvolverSubSection(
        configuration = configuration,
        // The lockout's words follow the policy that holds it (LocalLockedByCreed, provided at the root).
        isBitPerfect = staticDiag.sessionPolicy?.refusesProcessorChain() == true,
        loadedIr = loadedIr,
        loadError = loadError,
        canApply = canApply,
        applyBlockedReason = applyBlockedReason,
        onApplyNow = { viewModel.applyConvolverNow() },
        onLoadIr = { uri, displayName -> viewModel.loadConvolverIr(uri, displayName) },
        onClearIr = { viewModel.clearConvolverIr() },
        onSetEnabled = { viewModel.setConvolverEnabled(it) },
        dspMutationEnabled = dspMutationEnabled,
    )
}

@Composable
private fun ResamplerContent(viewModel: PlaybackViewModel) {
    val staticDiag by viewModel.staticDiagnostics.collectAsStateWithLifecycle()
    val dspMutationEnabled by viewModel.dspMutationEnabled.collectAsStateWithLifecycle()
    val modeChangeEnabled by viewModel.resamplerModeChangeEnabled.collectAsStateWithLifecycle()
    val currentModeStr by viewModel.resampleFilterMode.collectAsStateWithLifecycle()
    val currentMode = ResamplerFilterMode.entries.firstOrNull { it.name == currentModeStr }
        ?: ResamplerFilterMode.MATHEMATICAL
    val lastKnownRate by viewModel.lastKnownOutputRateHz.collectAsStateWithLifecycle()
    val resamplerConfig = staticDiag.resamplerConfig
    // FIX 2 (BUG 2): use the forked isSessionActive flow (off controllerState under HERETICAL)
    // rather than staticDiag.render != null, which is always null under HERETICAL.
    val isSessionActive by viewModel.isSessionActive.collectAsStateWithLifecycle()
    val fidelityPolicy by viewModel.fidelityPolicy.collectAsStateWithLifecycle()
    val pipelineDiag by viewModel.pipelineDiagnosticsFlow.collectAsStateWithLifecycle()
    // Fork isResampling for HERETICAL — the Iron Furnace always runs;
    // "resampling" means source rate != output rate (resamplerFilterMode non-null in snap).
    // Under USB paths, use the existing resamplerConfig predicate (unchanged).
    val hereticalSnap = (pipelineDiag as?
        com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics)?.snapshot
    val isResampling = if (fidelityPolicy.isHeretical()) {
        hereticalSnap?.resamplerFilterMode != null ||
            (hereticalSnap != null &&
                hereticalSnap.sourceSampleRateHz != hereticalSnap.sampleRateHz)
    } else {
        resamplerConfig != null
    }

    // Compute display sample rate for chart axis.
    // Under HERETICAL, use the heretical output rate when available; fall back to lastKnownRate.
    val hereticalOutputRateHz = hereticalSnap?.sampleRateHz
    val displaySampleRateHz = resamplerConfig?.targetRateHz
        ?: hereticalOutputRateHz
        ?: lastKnownRate


    // Apply Now gating: the inline
    // canApply boolean and the 6-row blocked-reason `when` block that used
    // to live here are gone. The orchestrator owns the decision logic; the
    // ViewModel exposes derived StateFlows; this Composable just collects them.
    //
    // applyBlockedReason is gated on the button state being VISIBLE_DISABLED_WITH_REASON
    // — this is what makes the 30s visibility timeout actually hide the
    // overlay at render time. When the timer fires, the orchestrator returns
    // HIDDEN regardless of whether a real blocker is present, and gating
    // applyBlockedReason on the explicit grey-with-reason state ensures the
    // ResamplerSubSection's `visible = canApply || applyBlockedReason != null`
    // predicate evaluates to false. Without this gate, a stale grey button
    // could remain visible after timeout (the bug fixed at the same time).
    val resamplerButtonState by viewModel.resamplerButtonState.collectAsStateWithLifecycle()
    val resamplerBlockedReason by viewModel.resamplerBlockedReason.collectAsStateWithLifecycle()
    val canApply = resamplerButtonState == DspApplyDecisions.ButtonState.VISIBLE_ENABLED
    val applyBlockedReason =
        if (resamplerButtonState == DspApplyDecisions.ButtonState.VISIBLE_DISABLED_WITH_REASON) {
            resamplerBlockedReason
        } else {
            null
        }

    // Under HERETICAL, derive source/target rates from heretical snapshot.
    val sourceRateHz = if (fidelityPolicy.isHeretical()) {
        hereticalSnap?.sourceSampleRateHz?.takeIf { it != hereticalSnap.sampleRateHz }
    } else {
        resamplerConfig?.sourceRateHz
    }
    val targetRateHz = if (fidelityPolicy.isHeretical()) {
        hereticalSnap?.sampleRateHz?.takeIf { isResampling }
    } else {
        resamplerConfig?.targetRateHz
    }

    // The charts plot the BUILT stages at the SESSION's conversion: computed once per
    // (mode, ratio, channels) off the main thread, cached in the ViewModel, surviving navigation. No conversion,
    // no chart. The key carries two channels, the common case: the resampler's wrapper sits BEFORE the channel conform, so a
    // multichannel source resamples at its own count and is described here at two (a known limit); the taps are designed
    // handle-less and do not depend on the channel count.
    val chartChannels = 2
    LaunchedEffect(sourceRateHz, targetRateHz) {
        if (sourceRateHz != null && targetRateHz != null) {
            viewModel.ensureResamplerChartsLoaded(sourceRateHz, targetRateHz, chartChannels)
        }
    }
    val allModeData by viewModel.resamplerChartCache.collectAsStateWithLifecycle()
    val chartData = if (sourceRateHz != null && targetRateHz != null) {
        allModeData[
            com.voxmachinaaudio.player.ui.screens.dsp.ResamplerChartKey(
                currentMode, sourceRateHz, targetRateHz, chartChannels,
            ),
        ]
    } else {
        null
    }
    val coefficients = chartData?.coefficients
    val frequencyResponseDb = chartData?.frequencyResponseDb
    val runningMode = resamplerConfig?.filterMode
        ?.let { name -> ResamplerFilterMode.entries.firstOrNull { it.name == name } }
        ?.takeIf { it != currentMode }

    // The two confessions: a refused change kept the running mode; an unknown stored mode
    // fell back. The ViewModel publishes the data; the words are com.voxmachinaaudio.player.audio.diagnostics' copy.
    val modeDivergence by viewModel.resamplerModeDivergence.collectAsStateWithLifecycle()
    val persistedFallback by viewModel.persistedModeFallback.collectAsStateWithLifecycle()
    val keptLine = modeDivergence?.let {
        com.voxmachinaaudio.player.audio.diagnostics.keptModeLine(
            running = it.runningMode.name, chosen = it.refusedMode.name, reason = com.voxmachinaaudio.player.audio.diagnostics.refusalReasonWords(it.reason),
        )
    }
    val persistedFallbackLine = persistedFallback?.let { (raw, fallback) ->
        com.voxmachinaaudio.player.audio.diagnostics.persistedModeFallbackLine(raw, fallback.name)
    }

    ResamplerSubSection(
        keptLine = keptLine,
        persistedFallbackLine = persistedFallbackLine,
        declaredFiguresLine = if (fidelityPolicy.isHeretical()) hereticalSnap?.measuredFigures?.pickerText else resamplerConfig?.declaredFiguresText(),
        runningMode = runningMode,
        impulseSampleRateHz = chartData?.coefficientsRateHz ?: 0,
        impulseLabel = chartData?.coefficientsLabel,
        chartCaption = if (chartData != null) {
            com.voxmachinaaudio.player.ui.screens.dsp.resamplerChartCaption(sourceRateHz, targetRateHz)
        } else if (sourceRateHz != null && targetRateHz != null) {
            "The stages built for this conversion are not plotted."
        } else {
            "The charts plot the stages built for a conversion; none is running."
        },
        currentMode = currentMode,
        // The lockout's words follow the policy that holds it (LocalLockedByCreed, provided at the root).
        isBitPerfect = staticDiag.sessionPolicy?.refusesProcessorChain() == true,
        onModeSelected = { viewModel.setResampleFilterMode(it.name) },
        coefficients = coefficients,
        frequencyResponseDb = frequencyResponseDb,
        isResampling = isResampling,
        sourceRateHz = sourceRateHz,
        targetRateHz = targetRateHz,
        displaySampleRateHz = displaySampleRateHz,
        isSessionActive = isSessionActive,
        canApply = canApply,
        applyBlockedReason = applyBlockedReason,
        onApplyNow = { viewModel.applyResamplerNow() },
        dspMutationEnabled = dspMutationEnabled,
        modeChangeEnabled = modeChangeEnabled,
    )
}

@Composable
private fun EqContent(viewModel: PlaybackViewModel, onOpenTuningStudio: () -> Unit) {
    val eqConfig by viewModel.eqConfiguration.collectAsStateWithLifecycle()
    val presets by viewModel.eqPresets.collectAsStateWithLifecycle()
    val staticDiag by viewModel.staticDiagnostics.collectAsStateWithLifecycle()
    val dspMutationEnabled by viewModel.dspMutationEnabled.collectAsStateWithLifecycle()
    val pipelineCardRowsState by viewModel.pipelineCardRowsState.collectAsStateWithLifecycle()
    // Use dspStageProcessingRateHz from PipelineCardRowsState
    // (sourced from StructuralTruth.dspStageProcessingRateHz = outputSampleRateHz —
    // the post-resampler spec rate where DSP stages actually operate). This gives
    // FrequencyResponseCurve the correct rate for biquad math. Falls back to
    // lastKnownRate when no session is active (pipelineCardRowsState holds default
    // 48000 but lastKnownRate is more consistent with the pre-existing UI contract).
    val lastKnownRate by viewModel.lastKnownOutputRateHz.collectAsStateWithLifecycle()
    val sessionSampleRate = if (staticDiag.render != null) {
        pipelineCardRowsState.dspStageProcessingRateHz
    } else {
        lastKnownRate
    }
    // The lockout's words follow the policy that holds it (LocalLockedByCreed, provided at the root).
    val isBitPerfect = staticDiag.sessionPolicy?.refusesProcessorChain() == true
    val auditoryCompConfiguration by viewModel.auditoryCompConfiguration.collectAsStateWithLifecycle()

    // Show popup once on navigate to EQ under BIT_PERFECT
    var shownNavigatePopup by remember { mutableStateOf(false) }
    val showPopup = isBitPerfect && !shownNavigatePopup
    LaunchedEffect(isBitPerfect) {
        if (isBitPerfect) shownNavigatePopup = false // reset on policy change
    }

    EqScreen(
        config = eqConfig,
        isBitPerfect = isBitPerfect,
        presets = presets,
        onConfigChanged = { config, immediate -> viewModel.updateEqConfiguration(config, immediate) },
        onSavePreset = { viewModel.saveEqPreset(it) },
        onDeletePreset = { name, mode -> viewModel.deleteEqPreset(name, mode) },
        onRenamePreset = { old, new, mode -> viewModel.renameEqPreset(old, new, mode) },
        showBitPerfectPopup = showPopup,
        onBitPerfectPopupDismissed = { shownNavigatePopup = true },
        sampleRateHz = sessionSampleRate,
        // Tempered Ear: EQ apply button gating + dispatch
        eqDirty = viewModel.eqDirty.collectAsStateWithLifecycle().value,
        isReservoirStrategy = viewModel.isReservoirStrategy.collectAsStateWithLifecycle().value,
        // FIX 2 (BUG 2): use the forked isSessionActive flow (off controllerState under
        // HERETICAL) rather than staticDiag.render != null (always null under HERETICAL).
        isSessionActive = viewModel.isSessionActive.collectAsStateWithLifecycle().value,
        // Visibility timeout flows from the
        // orchestrator's per-stage timer instead of EqScreen's local Composable state.
        eqVisibilityTimedOut = viewModel.eqVisibilityTimedOut.collectAsStateWithLifecycle().value,
        onApplyEq = { viewModel.applyEqNow() },
        // Auditory Compensation
        auditoryCompEnabled = auditoryCompConfiguration.enabled,
        auditoryCompReferenceLevelDb = auditoryCompConfiguration.referenceLevelDb,
        onAuditoryCompEnabledChanged = { viewModel.setAuditoryCompEnabled(it) },
        onAuditoryCompReferenceLevelChanged = { viewModel.setAuditoryCompReferenceLevel(it) },
        auditoryCompDirty = viewModel.auditoryCompButtonState.collectAsStateWithLifecycle().value != com.voxmachinaaudio.player.engine.dsp.DspApplyDecisions.ButtonState.HIDDEN,
        onApplyAuditoryComp = { viewModel.applyAuditoryCompNow() },
        dspMutationEnabled = dspMutationEnabled,
        onOpenTuningStudio = onOpenTuningStudio,
        // Mirror this composable's
        // local AutoEQ-locked state out to the ViewModel so the Studio
        // overlay (mounted outside this subtree) can read the same lock.
        sharedAutoEqProfile = viewModel.autoEqProfile.collectAsStateWithLifecycle().value,
        onAutoEqProfileChanged = { viewModel.setAutoEqProfile(it) },
    )
}

// ---- Playlists two-pane ----

/**
 * Right-pane selection for two-pane Playlists ("SMART entries
 * select into the right pane too" covers both the BitPerfect card and Augury
 * shelf rows, which resolve to two DIFFERENT detail composables
 * ([PlaylistDetailScreen] vs [com.voxmachinaaudio.player.ui.augury.components.AuguryDetailScreen]).
 *
 * Encoded as a single `String` key ([encode]/[decode]) so the host-level
 * selection state is a plain `rememberSaveable<String?>` — no custom
 * `Saver` needed, and it round-trips rotation/process-death the
 * same way every other `rememberSaveable` primitive in this file does.
 *
 * [decode] of a `null` raw key (no saved selection) resolves to
 * [BitPerfect] — this alone satisfies the S3 ledger's "auto-select the
 * first playlist on open" rule (BitPerfect is the SMART section's topmost,
 * always-present entry; no separate LaunchedEffect is needed to write an
 * initial value, and the producer-attestation ordering — auto-select only
 * when no saved selection exists — falls out of the decode default itself).
 *
 * `internal` (not `private`) so [encode]/[decode] — the pure, Compose-free
 * core of this mechanism — is directly unit-testable, matching the existing
 * `internal fun voxOrientationFor` precedent in this same file.
 */
internal sealed class PlaylistPaneSelection {
    data object BitPerfect : PlaylistPaneSelection()
    data class Manual(val playlistId: String) : PlaylistPaneSelection()

    /** A folder playlist, by its rule's id; key `r:<id>`. An older build reads `r:` as DEFAULT. */
    data class Rooted(val scrollId: String) : PlaylistPaneSelection()
    data class Augury(val slug: String, val dayKey: String, val title: String?) : PlaylistPaneSelection()

    fun encode(): String = when (this) {
        BitPerfect -> "bp"
        is Manual -> "m:$playlistId"
        is Rooted -> "r:$scrollId"
        is Augury -> "a:$slug$UNIT_SEP$dayKey$UNIT_SEP${title ?: ""}"
    }

    companion object {
        // NOTE(regression, sealed-class companion class-load hazard): DEFAULT
        // must NOT be an eagerly-initialized `val` referencing the sibling
        // `BitPerfect` data object (e.g. `val DEFAULT: PlaylistPaneSelection =
        // BitPerfect`). Under some full-suite class-loading orders the JVM
        // resolves the companion's static initializer before the outer sealed
        // class's `BitPerfect` object instance is fully constructed, so the
        // eager reference reads back JVM `null` -- reproducible only in
        // full-suite runs, never in isolation. A `get()` accessor resolves the
        // sibling lazily at call time instead, which is always safe.
        /** Default when no saved selection exists -- see class KDoc. */
        val DEFAULT: PlaylistPaneSelection get() = BitPerfect

        /**
         * Field delimiter for the [Augury] encoding -- the ASCII unit-separator
         * control character (0x1F), which no slug, dayKey, or human-authored
         * title will ever contain.
         */
        private const val UNIT_SEP = "\u001F"

        fun decode(raw: String?): PlaylistPaneSelection = when {
            raw == null -> DEFAULT
            raw == "bp" -> BitPerfect
            raw.startsWith("m:") -> Manual(raw.removePrefix("m:"))
            raw.startsWith("r:") -> Rooted(raw.removePrefix("r:"))
            raw.startsWith("a:") -> {
                val parts = raw.removePrefix("a:").split(UNIT_SEP)
                Augury(
                    slug = parts.getOrElse(0) { "" },
                    dayKey = parts.getOrElse(1) { "" },
                    title = parts.getOrElse(2) { "" }.ifEmpty { null },
                )
            }
            else -> DEFAULT
        }
    }
}

/**
 * Pure nav-entry -> [PlaylistPaneSelection] mapping used by the
 * rotation/resize adoption [LaunchedEffect] (`NavTab.Playlists` two-pane
 * branch, below). Extracted so the mapping itself is JVM-unit-testable
 * without any Android/Compose Navigation classes on the test classpath —
 * callers pass primitives read out of the `NavBackStackEntry` (`route`,
 * plus the individual nav-args already resolved to `String?`) rather than
 * a `Bundle`/`NavBackStackEntry` directly.
 *
 * Returns `null` when the route isn't one of the two detail destinations,
 * or when a required arg is missing — in both cases the caller leaves
 * `playlistPaneSelectionKey` untouched.
 */
internal fun adoptPaneSelection(
    route: String?,
    id: String?,
    slug: String?,
    dayKey: String?,
    title: String?,
): PlaylistPaneSelection? = when (route) {
    Screen.PlaylistDetail.route -> id?.let {
        if (it == "bit_perfect") PlaylistPaneSelection.BitPerfect else PlaylistPaneSelection.Manual(it)
    }
    Screen.RootedDetail.route -> id?.let { PlaylistPaneSelection.Rooted(it) }
    com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.route -> {
        if (slug != null && dayKey != null) PlaylistPaneSelection.Augury(slug, dayKey, title) else null
    }
    else -> null
}

/**
 * The original Playlists NavHost, unmodified — extracted into its own
 * function ONLY so it can be called from both the portrait branch and the
 * narrow-landscape multi-window collapse branch without
 * duplicating the Augury-detail wiring. This is a pure code-motion refactor:
 * the composable tree it emits is identical to the original inline
 * `NavTab.Playlists ->` branch.
 *
 * @param onRecordSelection Write-on-tap:
 *   always-present hook, called with the encoded
 *   [PlaylistPaneSelection] on every list tap — BitPerfect, manual, and
 *   Augury alike — regardless of pane mode. Defaults to a no-op so callers
 *   that don't care (there are none left; both [PlaylistsNarrowNav] call
 *   sites now thread the host's `playlistPaneSelectionKey` writer through)
 *   still compile. This keeps the `rememberSaveable` selection key current
 *   even in narrow/portrait mode, where taps navigate rather than select
 *   into a right pane — so process-death + rotation-to-landscape restores
 *   the last-tapped detail instead of silently dropping it (closes the
 *   counterexample). Portrait rendering itself is unchanged
 *   the tap still navigates; this is purely an additional,
 *   navigation-independent write.
 */
/**
 * Pure `needsDiscovery` derivation for the ContentDirectory browse route's
 * discovery-session acquisition — extracted
 * from the `DisposableEffect` in [LibraryNarrowNav]'s
 * `Screen.ContentDirectoryBrowse.route` composable so it is JVM-unit-testable
 * without Compose runtime on the test classpath. FAIL-SAFE to `true` — never
 * under-hold discovery for an as-yet-unresolved DLNA server — when
 * [resolvedSource] is `null` (unresolved) OR is a
 * [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]
 * (DLNA); `false` only for a resolved non-network (native-tongue) source.
 */
internal fun needsDiscoveryForBrowseSource(
    resolvedSource: com.voxmachinaaudio.player.network.library.LibrarySource?,
): Boolean = resolvedSource == null ||
    resolvedSource is com.voxmachinaaudio.player.network.library.NetworkLibrarySource

/**
 * The original Library NavHost, unmodified — extracted into its own function
 * ONLY so it can be called from both the portrait branch and the two-pane
 * left pane / narrow-landscape multi-window collapse branch without
 * duplicating the Library/ArtistDetail/AlbumDetail wiring. This is a pure
 * code-motion refactor: the composable tree it emits is identical to the
 * original inline `NavTab.Library ->` branch.
 *
 * Mirrors [PlaylistsNarrowNav]'s extraction shape.
 */
@Composable
private fun LibraryNarrowNav(
    playbackVm: PlaybackViewModel,
    libraryNavController: androidx.navigation.NavHostController,
    hasMediaPermission: Boolean,
    onGrantAndRescan: (() -> Unit)?,
    onShowNowPlaying: () -> Unit,
) {
    NavHost(
        navController = libraryNavController,
        startDestination = Screen.Library.route,
    ) {
        composable(Screen.Library.route) {
            LibraryRoute(
                viewModel = playbackVm,
                navController = libraryNavController,
                hasMediaPermission = hasMediaPermission,
                onGrantAndRescan = onGrantAndRescan,
                onShowNowPlaying = onShowNowPlaying,
            )
        }
        composable(
            route = Screen.ArtistDetail.route,
            arguments = listOf(
                androidx.navigation.navArgument(Screen.ArtistDetail.ARG_FACET) {
                    type = androidx.navigation.NavType.StringType
                    nullable = true
                    defaultValue = "artist"
                },
            ),
        ) { backStackEntry ->
            // Nav-Compose has already `Uri.decode`-d the path segment on the
            // way out of the back-stack; no manual decode here. Adding
            // a `URLDecoder.decode`
            // call would be a regression — it double-decodes and collapses
            // literal '+' chars to spaces ("Love Live Life+One" → "Love Live
            // Life One"). Encode site uses `android.net.Uri.encode`; this
            // symmetric decode (Nav-internal) closes the round-trip.
            val artistName = backStackEntry.arguments?.getString("artistName") ?: return@composable
            // optional facet query
            // arg selects raw-artist vs album-artist drill-in predicate.
            val facet = backStackEntry.arguments?.getString(Screen.ArtistDetail.ARG_FACET) ?: "artist"
            ArtistDetailRoute(
                viewModel = playbackVm,
                artistName = artistName,
                facet = facet,
                navController = libraryNavController,
                onShowNowPlaying = onShowNowPlaying,
            )
        }
        composable(Screen.AlbumDetail.route) { backStackEntry ->
            val albumId = backStackEntry.arguments?.getString("albumId")?.toLongOrNull() ?: return@composable
            AlbumDetailRoute(
                viewModel = playbackVm,
                albumId = albumId,
                navController = libraryNavController,
                onShowNowPlaying = onShowNowPlaying,
            )
        }
        // ContentDirectory browse — NOT in bottomNavItems;
        // navigated INTO from the Library Streaming sub-tab (LibraryRoute's
        // onNetworkSourceTap). Registered HERE — the single Library NavHost
        // registration point (portrait, two-pane left
        // pane, and narrow-landscape collapse all compose LibraryNarrowNav, so
        // one registration serves all three postures). Library tab highlight is
        // state-based under Path T (VoxBottomBar keys on currentTab, not route
        // prefixes), so no highlight-guard edit is needed; the earlier route-prefix
        // guard is structurally satisfied.
        composable(Screen.ContentDirectoryBrowse.route) { backStackEntry ->
            val serverId = backStackEntry.arguments?.getString("serverId") ?: return@composable
            val containerId = backStackEntry.arguments?.getString("containerId") ?: return@composable
            val networkSources by playbackVm.networkSources.collectAsStateWithLifecycle()
            val containerStack by playbackVm.currentNetworkContainerStack.collectAsStateWithLifecycle()
            // sortMode is VM-hoisted the identical way containerStack is —
            // the DisposableEffect just below proves this composable is
            // disposed on a track tap (onNetworkTrackTap -> onShowNowPlaying),
            // so a bare composition-scoped remember would silently reset to
            // ServerDefault on the screen's highest-traffic path.
            val networkSortMode by playbackVm.currentNetworkBrowseSortMode.collectAsStateWithLifecycle()
            // The same live now-playing URI the
            // local LibraryScreen compares song.uri against, threaded to the network
            // browse row so its playing-indicator parity (3dp accent border + accent
            // title color) derives from the SAME source of truth, not a re-derivation.
            val currentPlayingUri by playbackVm.currentPlayingUri.collectAsStateWithLifecycle()
            val context = androidx.compose.ui.platform.LocalContext.current
            // The browse route is a
            // discovery-session consumer — hold a NetworkBrowseSession for the
            // span this route is composed, so byebye/expiry/re-announce tracking
            // stays live while the user browses a server. Refcounted with the
            // Streaming sub-tab's own acquisition (LibraryScreen): the handoff
            // between the two consumers never tears the shared receive loop down.
            val browseSessionModule = androidx.compose.runtime.remember(context) {
                (context.applicationContext as? VoxMachinaApplication)?.networkModule
            }
            // This route browses ONE server, so its
            // discovery need is that server's lane — a DLNA server
            // (NetworkLibrarySource) needs the SSDP loop live for byebye/expiry
            // tracking; a native server (Subsonic/Jellyfin/Plex) has no SSDP
            // presence and needs the session tier alone, never the multicast
            // lock. FAIL-SAFE to `true` when the source is not yet resolvable
            // (null) — never under-hold discovery for an as-yet-unresolved DLNA
            // server; at worst a native server briefly over-holds discovery for
            // one route visit, which is byte-identical to today. needsDiscovery
            // is captured ONCE and the SAME value releases in onDispose;
            // the DisposableEffect is keyed on the module, not networkSources,
            // so a later row-set change never desynchronises acquire/release.
            androidx.compose.runtime.DisposableEffect(browseSessionModule) {
                val session = browseSessionModule?.browseSession
                val resolvedSource = networkSources.firstOrNull { it.serverId == serverId }
                // Fail-safe: null (unresolved) ⇒ true; DLNA ⇒ true; native ⇒ false.
                val needsDiscovery = needsDiscoveryForBrowseSource(resolvedSource)
                session?.acquire(needsDiscovery = needsDiscovery)
                onDispose { session?.release(needsDiscovery = needsDiscovery) }
            }
            ContentDirectoryBrowseRoute(
                networkSources = networkSources,
                serverId = serverId,
                containerId = containerId,
                onBack = {
                    if (libraryNavController.currentBackStackEntry?.destination?.route ==
                        Screen.ContentDirectoryBrowse.route
                    ) libraryNavController.popBackStack()
                },
                onNetworkTrackTap = { track, allTracks ->
                    // Network
                    // tap now advances to Now Playing to match the local canon
                    // (play, then navigate). Transcoded streams are still
                    // refused at stream-open with a typed reason.
                    playbackVm.onNetworkTrackTap(track, allTracks)
                    onShowNowPlaying()
                },
                initialContainerStack = containerStack,
                onPushContainer = { cid, name ->
                    playbackVm.pushNetworkContainer(serverId, cid, name)
                },
                onPopContainer = {
                    playbackVm.popNetworkContainer()
                },
                onClearNavigation = {
                    playbackVm.clearNetworkNavigation()
                },
                currentPlayingUri = currentPlayingUri,
                initialSortMode = networkSortMode,
                onSortModeChange = { playbackVm.setNetworkBrowseSortMode(it) },
            )
        }
    } // end libraryNavController NavHost
}

@Composable
private fun PlaylistsNarrowNav(
    playbackVm: PlaybackViewModel,
    playlistsNavController: androidx.navigation.NavHostController,
    onTabTap: (NavTab) -> Unit,
    onShowNowPlaying: () -> Unit,
    onRecordSelection: (String) -> Unit = {},
    // The host's saveable export selection and its writer. Required
    // (no default) so a host that forgets to thread them fails to compile rather than silently loses the mode.
    exportSelection: ArrayList<String>?,
    onExportSelectionChange: (ArrayList<String>?) -> Unit,
    // The host's folder-picker state (required, for the same reason).
    rootedFlow: RootedFlowState,
) {
    NavHost(
        navController = playlistsNavController,
        startDestination = Screen.Playlists.route,
    ) {
        composable(Screen.Playlists.route) {
            // Site 3 — intra-tab navigate on playlistsNavController. AuguryDetail is
            // registered in Playlists NavHost only (Library has no Augury entry points).
            PlaylistsRoute(
                viewModel = playbackVm,
                navController = playlistsNavController,
                onRecordSelection = onRecordSelection,
                exportSelection = exportSelection,
                onExportSelectionChange = onExportSelectionChange,
                rootedFlow = rootedFlow,
            )
        }
        composable(Screen.PlaylistDetail.route) { backStackEntry ->
            val id = backStackEntry.arguments?.getString("id") ?: return@composable
            PlaylistDetailRoute(
                viewModel = playbackVm,
                playlistId = id,
                navController = playlistsNavController,
                onTabTap = onTabTap,
                onShowNowPlaying = onShowNowPlaying,
            )
        }
        // A folder playlist's detail. Its missing-rule fallback and its Back both
        // pop to the list; a Kept copy replaces it with the new manual playlist's detail (popUpTo inclusive).
        composable(Screen.RootedDetail.route) { backStackEntry ->
            val id = backStackEntry.arguments?.getString("id") ?: return@composable
            val leaveRooted = {
                if (playlistsNavController.currentBackStackEntry?.destination?.route == Screen.RootedDetail.route) {
                    playlistsNavController.popBackStack()
                }
            }
            RootedDetailRoute(
                viewModel = playbackVm,
                scrollId = id,
                rootedFlow = rootedFlow,
                onBack = { leaveRooted() },
                onMissing = { leaveRooted() },
                onOpenKept = { newId ->
                    onRecordSelection(PlaylistPaneSelection.Manual(newId).encode())
                    playlistsNavController.navigate("playlist_detail/$newId") {
                        popUpTo(Screen.RootedDetail.route) { inclusive = true }
                    }
                },
                onShowNowPlaying = onShowNowPlaying,
            )
        }
        // AuguryDetail lives in the Playlists tree because the Augury shelf is
        // rendered inside PlaylistListScreen. Library has no Augury entry points;
        // do not duplicate this registration to libraryNavController.
        composable(
            route = com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.route,
            arguments = listOf(
                androidx.navigation.navArgument(com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_SLUG) {
                    type = androidx.navigation.NavType.StringType
                },
                androidx.navigation.navArgument(com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_DAY_KEY) {
                    type = androidx.navigation.NavType.StringType
                },
                androidx.navigation.navArgument(com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_TITLE) {
                    type = androidx.navigation.NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val slug = backStackEntry.arguments?.getString(
                com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_SLUG
            ) ?: return@composable
            val dayKey = backStackEntry.arguments?.getString(
                com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_DAY_KEY
            ) ?: return@composable
            // Resolved title threaded from the shelf VM via the optional title
            // nav-arg. Falls back to slug-formatted when nav-arg absent (back-stack
            // deep-link with no title arg). See AuguryDetailPaneRoute for the same
            // fallback, shared verbatim.
            val passedTitle = backStackEntry.arguments?.getString(
                com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.ARG_TITLE
            )
            AuguryDetailPaneRoute(
                slug = slug,
                dayKey = dayKey,
                title = passedTitle,
                playbackVm = playbackVm,
                playlistsNavController = playlistsNavController,
                onShowNowPlaying = onShowNowPlaying,
                suppressBack = false,
            )
        }
    } // end playlistsNavController NavHost
}

/**
 * Right-pane detail dispatch for two-pane Playlists — routes a
 * [PlaylistPaneSelection] to the correct REAL detail composable
 * ([PlaylistDetailScreen] via [PlaylistDetailRoute], or
 * [com.voxmachinaaudio.player.ui.augury.components.AuguryDetailScreen]
 * via [AuguryDetailPaneRoute]), both with `suppressBack` set so the detail's
 * back affordance is suppressed/no-op in two-pane (the list is always
 * visible beside it).
 */
@Composable
private fun PlaylistPaneDetailRoute(
    playbackVm: PlaybackViewModel,
    selection: PlaylistPaneSelection,
    playlistsNavController: androidx.navigation.NavHostController,
    onTabTap: (NavTab) -> Unit,
    onShowNowPlaying: () -> Unit,
    rootedFlow: RootedFlowState,
    onSelectManual: (String) -> Unit,
    onSelectDefault: () -> Unit,
) {
    when (selection) {
        is PlaylistPaneSelection.BitPerfect -> PlaylistDetailRoute(
            viewModel = playbackVm,
            playlistId = "bit_perfect",
            navController = playlistsNavController,
            onTabTap = onTabTap,
            onShowNowPlaying = onShowNowPlaying,
            suppressBack = true,
        )
        is PlaylistPaneSelection.Manual -> PlaylistDetailRoute(
            viewModel = playbackVm,
            playlistId = selection.playlistId,
            navController = playlistsNavController,
            onTabTap = onTabTap,
            onShowNowPlaying = onShowNowPlaying,
            suppressBack = true,
        )
        is PlaylistPaneSelection.Rooted -> RootedDetailRoute(
            viewModel = playbackVm,
            scrollId = selection.scrollId,
            rootedFlow = rootedFlow,
            // The list is always beside the pane: no Back. A missing rule falls to DEFAULT; a Kept copy takes the pane.
            onBack = null,
            onMissing = onSelectDefault,
            onOpenKept = onSelectManual,
            onShowNowPlaying = onShowNowPlaying,
        )
        is PlaylistPaneSelection.Augury -> AuguryDetailPaneRoute(
            slug = selection.slug,
            dayKey = selection.dayKey,
            title = selection.title,
            playbackVm = playbackVm,
            playlistsNavController = playlistsNavController,
            onShowNowPlaying = onShowNowPlaying,
            suppressBack = true,
        )
    }
}

/**
 * [com.voxmachinaaudio.player.ui.augury.components.AuguryDetailScreen] wiring,
 * extracted from the earlier inline NavHost `composable(AuguryDetail.route)`
 * body so it can be driven by either a [androidx.navigation.NavBackStackEntry]
 * (narrow — [PlaylistsNarrowNav]) or a [PlaylistPaneSelection.Augury] (two-pane
 * right pane — [PlaylistPaneDetailRoute]). Behavior is otherwise unchanged;
 * `onPlay`/`onShuffle` route through [onShowNowPlaying] rather than a captured
 * `shellOverlay` setter (same indirection [PlaylistDetailRoute] already uses).
 *
 * @param suppressBack When true, [onBack] is a no-op — AuguryDetailScreen's
 *   `onBack` parameter is non-nullable (unlike [PlaylistDetailScreen]'s), so
 *   suppression here is a no-op lambda rather than an omitted back icon.
 */
@Composable
private fun AuguryDetailPaneRoute(
    slug: String,
    dayKey: String,
    title: String?,
    playbackVm: PlaybackViewModel,
    playlistsNavController: androidx.navigation.NavHostController,
    onShowNowPlaying: () -> Unit,
    suppressBack: Boolean = false,
) {
    // NavController already decodes
    // path/query args once on the way out of the back-stack; trust the single
    // decode pass per Compose NavController convention (see PlaylistsNarrowNav).
    val stubTitle = title ?: slug.split("_")
        .joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
    val stubCardState = com.voxmachinaaudio.player.ui.augury.AuguryCardRenderState(
        slug = slug,
        dayKey = dayKey,
        firstRenderDayKey = null,
        title = stubTitle,
        subtitle = "",
        explanation = "",
        closingLine = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
        trackCount = 0,
        songIds = emptyList(),
        continuousAffordance = false,
        isStale = false,
        wagerModeBySongId = null,
    )

    val detailContext = androidx.compose.ui.platform.LocalContext.current
    val detailVm = remember(slug, dayKey) {
        val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(detailContext.applicationContext)
        val matReader = com.voxmachinaaudio.player.data.rediscovery.schedule.RediscoveryMaterializationReader(db.rediscoveryDao())
        com.voxmachinaaudio.player.ui.augury.AuguryDetailViewModel(
            songDao = db.songDao(),
            materializationReader = matReader,
        )
    }

    // Wire Save-as-manual to PlaylistRepository, mirroring the SMART tab
    // card-level save at onAugurySaveAsManual. The forked title is
    // pre-computed by AuguryDetailViewModel and delivered via onSaveAsManual.
    // SongIds come from the collected detailState.
    val detailSaveRepository = remember(detailContext) {
        com.voxmachinaaudio.player.data.PlaylistRepository(detailContext.applicationContext)
    }
    val detailCoroutineScope = androidx.compose.runtime.rememberCoroutineScope()
    val detailStateForSave by detailVm.detailState.collectAsStateWithLifecycle()

    com.voxmachinaaudio.player.ui.augury.components.AuguryDetailScreen(
        cardState = stubCardState,
        viewModel = detailVm,
        onBack = if (suppressBack) {
            {}
        } else {
            {
                if (playlistsNavController.currentBackStackEntry?.destination?.route ==
                    com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.route
                ) playlistsNavController.popBackStack()
            }
        },
        onPlay = { songIds ->
            val tracks = songIds.mapNotNull { id ->
                playbackVm.allSongsUnfiltered.value.find { it.id == id }
            }.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                playbackVm.setQueueScope(slug)
                playbackVm.startQueuePlayback(tracks)
                onShowNowPlaying()
            }
        },
        onShuffle = { songIds ->
            val tracks = songIds.mapNotNull { id ->
                playbackVm.allSongsUnfiltered.value.find { it.id == id }
            }.shuffled().map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                playbackVm.setQueueScope(slug)
                playbackVm.startQueuePlayback(tracks)
                onShowNowPlaying()
            }
        },
        onSaveAsManual = { forkedTitle ->
            // Wire to PlaylistRepository, mirroring onAugurySaveAsManual.
            // forkedTitle is pre-computed by AuguryDetailViewModel as
            // "{title} · {dayKey}". SongIds come from the detailState snapshot
            // at click time.
            val currentDetailState = detailStateForSave
            val songIdsForSave = (currentDetailState as? com.voxmachinaaudio.player.ui.augury.AuguryDetailState.Ready)?.songIds
            if (!songIdsForSave.isNullOrEmpty()) {
                detailCoroutineScope.launch {
                    // forkedTitle is already the combined "{title} · {dayKey}".
                    // Use PlaylistRepository directly to avoid re-stamping the date.
                    val current = detailSaveRepository.playlists.first()
                    if (current.any { playlist -> playlist.name == forkedTitle }) {
                        // Same-day double-fork — no-op gracefully.
                        return@launch
                    }
                    detailSaveRepository.createPlaylist(forkedTitle)
                    val created = detailSaveRepository.playlists.first()
                        .firstOrNull { playlist -> playlist.name == forkedTitle }
                        ?: return@launch // defensive
                    detailSaveRepository.addSongs(created.id, songIdsForSave)
                    android.widget.Toast.makeText(
                        detailContext,
                        "Saved as \"$forkedTitle\"",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
}


@Composable
private fun PlaylistsRoute(
    viewModel: PlaybackViewModel,
    navController: NavController,
    // Two-pane selection overrides. Default null
    // preserves the earlier nav-push behavior byte-for-byte; when
    // provided (two-pane mode) the tap sites below select into the right pane
    // instead of navigating. `onSelectManual` takes the playlist ID directly
    // (not the Playlist object) so the M3U import result path can select the
    // freshly-created playlist without racing `manualPlaylists`' collectAsState
    // snapshot for the just-created entry.
    onSelectBitPerfect: (() -> Unit)? = null,
    onSelectManual: ((String) -> Unit)? = null,
    onSelectRooted: ((String) -> Unit)? = null,
    onSelectAugury: ((com.voxmachinaaudio.player.ui.augury.AuguryCardRenderState) -> Unit)? = null,
    // Write-on-tap:
    // always-present, called with the encoded PlaylistPaneSelection on every
    // list tap in narrow mode (when the corresponding onSelect* above is
    // null) so the two-pane host's rememberSaveable selection key stays
    // current even though narrow mode navigates instead of selecting. See
    // PlaylistsNarrowNav's KDoc for the full rationale.
    onRecordSelection: (String) -> Unit = {},
    // The host's export selection mode (null = off) and its
    // writer. The route replaces the list on every change, never mutates it.
    exportSelection: ArrayList<String>?,
    onExportSelectionChange: (ArrayList<String>?) -> Unit,
    // The host's folder-picker layer (open flag, drill path, chosen folder, the switch,
    // the typed name: five saved fields; the carried rule and the one-shot open are in-memory only).
    rootedFlow: RootedFlowState,
) {
    val bitPerfectTracks by viewModel.bitPerfectTracks.collectAsStateWithLifecycle()
    val scanProgress by viewModel.bitPerfectScanProgress.collectAsStateWithLifecycle()
    val manualPlaylists by viewModel.manualPlaylists.collectAsStateWithLifecycle()
    val transferState by viewModel.transferState.collectAsStateWithLifecycle()
    val manualLoaded by viewModel.manualPlaylistsLoaded.collectAsStateWithLifecycle()
    val songsLoaded by viewModel.librarySongsReady.collectAsStateWithLifecycle()
    val allSongs by viewModel.allSongsUnfiltered.collectAsStateWithLifecycle()
    val songMap = remember(allSongs) { allSongs.associateBy { it.id } }
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    val hasDac by viewModel.hasDacConnectedFlow.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current

    // ---- Folder playlists ----
    // Collected here and in the detail route only: the surfaces that show them, nowhere in the host. The cards
    // are driven from the RULES (a name and its folder show at once), the views looked up by id; the scan flags
    // decide whether the library may be read as settled truth.
    val rootedRules by viewModel.rootedScrollRules.collectAsStateWithLifecycle()
    val rootedScrolls by viewModel.rootedScrolls.collectAsStateWithLifecycle()
    val rootedLoaded by viewModel.rootedScrollsLoaded.collectAsStateWithLifecycle()
    val rootedUnreadable by viewModel.rootedScrollsUnreadable.collectAsStateWithLifecycle()
    // NULL until the folder tree has spoken (the plain folderTree's empty seed reads as an empty library).
    val rootedTree by viewModel.rootedFolderTree.collectAsStateWithLifecycle()
    val scanCompleted by viewModel.libraryScanCompleted.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val rebuildPending by viewModel.libraryRebuildPending.collectAsStateWithLifecycle()
    val librarySettled = RootedPickerModel.settled(songsLoaded, scanCompleted, isScanning)
    val fromFolderGate = RootedPickerModel.fromFolderGate(
        librarySongsReady = songsLoaded,
        settled = librarySettled,
        treeEmpty = rootedTree?.isEmpty(),
        rootedLoaded = rootedLoaded,
        rootedUnreadable = rootedUnreadable,
    )
    // THE one removable-volume count: the tree and EVERY rule. The picker, the dialog and the list cards read it
    // from here, so a volume label never reads two ways; the detail route computes it by the same function.
    val removableCount = remember(rootedTree, rootedRules) {
        RootedDisplayPath.removableCountOf(rootedTree.orEmpty(), rootedRules.orEmpty())
    }

    // ---- Augury shelf ViewModel setup ----
    val auguryShelfVm = remember {
        val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context.applicationContext)
        val prefStore = com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryPreferenceStore.from(context.applicationContext)
        val thresholdGate = com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryThresholdGate(db.sanctumEventDao())
        val announcer = com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryUnlockAnnouncer(
            preferenceStore = prefStore,
            sanctumEventDao = db.sanctumEventDao(),
        )
        val matReader = com.voxmachinaaudio.player.data.rediscovery.schedule.RediscoveryMaterializationReader(db.rediscoveryDao())
        val vibeCatalog = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog.all
        val vibeMatcher = com.voxmachinaaudio.player.data.rediscovery.vibe.VibeMatcher(vibeCatalog)
        com.voxmachinaaudio.player.ui.augury.AuguryShelfViewModel(
            thresholdGate = thresholdGate,
            announcer = announcer,
            materializationReader = matReader,
            songDao = db.songDao(),
            prefStore = prefStore,
        )
    }

    val auguryShelfState by auguryShelfVm.shelfState.collectAsStateWithLifecycle()
    val auguryDisclosureExpanded by auguryShelfVm.disclosureExpanded.collectAsStateWithLifecycle()

    // Unlock toast — one-shot per device (no haptic)
    LaunchedEffect(Unit) {
        auguryShelfVm.announcementSignal.collect {
            android.widget.Toast.makeText(
                context,
                com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.Ceremonial.UNLOCK_TOAST,
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val coroutineScope = rememberCoroutineScope()

    // ---- Playlist transfer ----
    // The transfer itself lives in the ViewModel (transferState); this route holds only the pickers,
    // the selection plumbing, and the shared summary dialog, so a rotation, a navigation or a tab
    // switch mid-write loses neither the work nor its summary.
    val working = transferState is TransferState.Working
    // What an export may write: the manual playlists and every folder
    // playlist that has members. The SAME list the list screen offers for selection and the ViewModel writes from.
    val exportableIds = remember(manualPlaylists, rootedScrolls, rootedUnreadable) {
        RootedExport.exportable(manualPlaylists, rootedScrolls, rootedUnreadable).map { it.id }
    }
    // The PRUNE gate: the export gate AND the folder playlists' views derived over a
    // trusted, settled library (or the store declared unreadable). The EXPORT gate itself is the ViewModel's.
    val pruneGateOpen = RootedExport.pruneGateOpen(manualLoaded, rootedLoaded, rootedUnreadable, songsLoaded, rootedScrolls)

    // I10: once the lists have loaded, the selection holds only ids of exportable playlists, and the mode exits
    // on its own when none remain. Before the load (the manual playlists, the folder playlists or their declared
    // unreadability, the library, and the folder playlists' views being current, FG-2) a restored selection is
    // held untouched (the lists are still the empty seeds, and a restored folder-playlist id would be pruned to
    // nothing); while a transfer is Working nothing changes.
    LaunchedEffect(exportableIds, pruneGateOpen, working, exportSelection) {
        val pruned = ExportSelection.prune(exportSelection, exportableIds, pruneGateOpen, working)
        if (pruned !== exportSelection) onExportSelectionChange(pruned)
    }

    // Back is captured ONLY in export mode (§5.4.2): while a
    // transfer is Working in that mode it is a no-op (the mode can neither exit nor change while
    // bytes are written); otherwise it exits the mode. An import running with the mode off does not
    // capture Back — its summary waits in the ViewModel (§5.6). Composed in the list pane, so in
    // two-pane the detail pane's own song-selection handler, composed later, wins first (declared
    // order).
    BackHandler(enabled = exportSelection != null) {
        if (!working) onExportSelectionChange(ExportSelection.cancel(exportSelection, working = false))
    }

    // A picker that is not installed is a typed summary, never silence (S16).
    fun launchPicker(kind: TransferKind, launch: () -> Unit) {
        try {
            launch()
        } catch (_: android.content.ActivityNotFoundException) {
            viewModel.reportPickerUnavailable(kind)
        }
    }

    // Export: the folder. A cancelled picker (null) leaves the mode and the selection untouched.
    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { tree ->
        val chosen = exportSelection.orEmpty()
        if (tree == null || chosen.isEmpty()) {
            onExportSelectionChange(ExportSelection.pickerCancelled(exportSelection))
        } else {
            viewModel.exportPlaylists(tree, chosen)
        }
    }

    // Import: any number of files at once; an empty result (a cancelled picker) is a silent no-op.
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        viewModel.importPlaylists(uris)
    }

    // The folder picker is a LAYER over the list: in the single-pane NavHost it
    // replaces the Playlists screen, in the two-pane host this left pane only (the right pane keeps its detail).
    if (rootedFlow.pickerOpen) {
        RootedFolderPickerScreen(
            tree = rootedTree.orEmpty(),
            // An unspoken tree is not an empty library: the picker reads PENDING until it has spoken.
            librarySongsReady = songsLoaded && rootedTree != null,
            settled = librarySettled,
            rebuildPending = rebuildPending,
            removableCount = removableCount,
            navStack = rootedFlow.navStack,
            onNavStackChange = rootedFlow::updateNavStack,
            onChoose = rootedFlow::choose,
            onBack = rootedFlow::closePicker,
        )
    } else PlaylistListScreen(
        hasDac = hasDac,
        deviceName = deviceName,
        bitPerfectTracks = bitPerfectTracks,
        scanProgress = scanProgress,
        manualPlaylists = manualPlaylists,
        allSongs = allSongs,
        // Until each seed has been read the list states nothing it cannot
        // know (no ghost triangle, no "archives are empty", no "No rites", no "0 tracks").
        songsLoaded = songsLoaded,
        playlistsLoaded = manualLoaded,
        onPopulateBitPerfect = { viewModel.populateBitPerfect() },
        onClearBitPerfect = { viewModel.clearBitPerfect() },
        onBitPerfectTap = {
            if (onSelectBitPerfect != null) {
                onSelectBitPerfect()
            } else {
                // Write-on-tap: record the selection alongside the
                // navigate, so rotation-to-landscape / process-death restores
                // this as the last-viewed detail instead of defaulting.
                onRecordSelection(PlaylistPaneSelection.BitPerfect.encode())
                navController.navigate("playlist_detail/bit_perfect") { launchSingleTop = true }
            }
        },
        onManualPlaylistTap = { playlist ->
            if (onSelectManual != null) {
                onSelectManual(playlist.id)
            } else {
                onRecordSelection(PlaylistPaneSelection.Manual(playlist.id).encode())
                navController.navigate("playlist_detail/${playlist.id}") { launchSingleTop = true }
            }
        },
        onPlayPlaylist = { playlist ->
            val songs = playlist.songIds.mapNotNull { songMap[it] }
            val tracks = songs.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(playlist.name)
                viewModel.startQueuePlayback(tracks)
            }
        },
        onShufflePlaylist = { playlist ->
            val songs = playlist.songIds.mapNotNull { songMap[it] }
            val tracks = songs.shuffled().map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(playlist.name)
                viewModel.startQueuePlayback(tracks)
            }
        },
        onDeletePlaylist = { viewModel.deletePlaylist(it.id) },
        onCreatePlaylist = { viewModel.createPlaylist(it) },
        onFromFolder = { rootedFlow.openPicker() },
        fromFolderGate = fromFolderGate,
        rootedRules = rootedRules.orEmpty(),
        rootedScrolls = rootedScrolls,
        rootedLoaded = rootedLoaded,
        rootedUnreadable = rootedUnreadable,
        folderTree = rootedTree,
        removableCount = removableCount,
        onRootedTap = { rule ->
            if (onSelectRooted != null) {
                onSelectRooted(rule.id)
            } else {
                onRecordSelection(PlaylistPaneSelection.Rooted(rule.id).encode())
                navController.navigate("rooted_detail/${rule.id}") { launchSingleTop = true }
            }
        },
        onPlayRooted = { view ->
            val tracks = RootedScrollViews.playOrder(view).map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(view.rule.name)
                viewModel.startQueuePlayback(tracks)
            }
        },
        onShuffleRooted = { view ->
            val tracks = RootedScrollViews.playOrder(view).shuffled().map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(view.rule.name)
                viewModel.startQueuePlayback(tracks)
            }
        },
        // Deleting a folder playlist removes its rule alone; no file is touched. A rule already gone is as good as
        // deleted; a store that would not write is told, and the card that remains is the visible truth.
        onDeleteRooted = { rule ->
            coroutineScope.launch {
                val told = RootedScrollTexts.refusalOf(viewModel.deleteRootedScroll(rule.id))
                if (told != null) android.widget.Toast.makeText(context, told, android.widget.Toast.LENGTH_SHORT).show()
            }
        },
        // The order of the cards: one typed write per settled drag, awaited by the
        // list, which holds the settled order until the store shows it. A store that did not take it is told, never
        // swallowed; the group has already gone back to the stored order.
        onReorderManual = { viewModel.reorderManualPlaylists(it) },
        onReorderRooted = { viewModel.reorderRootedPlaylists(it) },
        onShelfOrderFailed = {
            android.widget.Toast.makeText(context, RootedScrollTexts.SHELF_ORDER_NOT_SAVED, android.widget.Toast.LENGTH_SHORT).show()
        },
        onImport = {
            launchPicker(TransferKind.IMPORT) {
                importLauncher.launch(arrayOf(
                    "audio/x-mpegurl", "audio/mpegurl",
                    "application/vnd.apple.mpegurl", "*/*",
                ))
            }
        },
        onExport = { onExportSelectionChange(ExportSelection.enter(exportSelection, working)) },
        exportSelection = exportSelection,
        transfer = transferState,
        onToggleExportSelection = { id ->
            onExportSelectionChange(ExportSelection.toggle(exportSelection, id, working))
        },
        onExportSelectAll = {
            onExportSelectionChange(ExportSelection.selectAll(exportSelection, exportableIds, working))
        },
        onExportDeselectAll = {
            onExportSelectionChange(ExportSelection.deselectAll(exportSelection, working))
        },
        onExportConfirm = { launchPicker(TransferKind.EXPORT) { folderLauncher.launch(null) } },
        onExportCancel = { onExportSelectionChange(ExportSelection.cancel(exportSelection, working)) },
        auguryShelfState = auguryShelfState,
        // Pass nullable directly — structural Pattern A: the disclosure
        // card itself gates AnimatedVisibility composition on non-null. Coercing to false
        // here would re-introduce the cold-launch flash-open the Pattern was designed to eliminate.
        disclosureExpanded = auguryDisclosureExpanded,
        onAuguryDisclosureToggle = {
            coroutineScope.launch { auguryShelfVm.toggleDisclosure() }
        },
        onAuguryCardTap = { card ->
            if (onSelectAugury != null) {
                onSelectAugury(card)
            } else {
                onRecordSelection(PlaylistPaneSelection.Augury(card.slug, card.dayKey, card.title).encode())
                navController.navigate(
                    com.voxmachinaaudio.player.ui.navigation.Screen.AuguryDetail.route(
                        card.slug, card.dayKey, card.title,
                    )
                ) { launchSingleTop = true }
            }
        },
        onAuguryPlay = { card ->
            val tracks = card.songIds.mapNotNull { id -> songMap[id] }
                .map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(card.title)
                viewModel.startQueuePlayback(tracks)
            }
        },
        onAuguryShuffle = { card ->
            val tracks = card.songIds.mapNotNull { id -> songMap[id] }
                .shuffled()
                .map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(card.title)
                viewModel.startQueuePlayback(tracks)
            }
        },
    )

    // "New Playlist From Folder": the shared create-dialog shell over the picker, open while a folder is chosen.
    // The dialog only RENDERS the hoisted RootedFlowState (name, switch, wait); the create itself runs in the flow's
    // own scope, above the portrait/landscape host swap. Created closes the picker and dialog and raises the
    // flow's one-shot pendingOpen, which the host that is composed NOW consumes just below.
    rootedFlow.chosenFolder?.let { folder ->
        RootedCreateDialog(
            folder = folder,
            tree = rootedTree.orEmpty(),
            // An unspoken tree counts nothing: the live count stays blank, no "0" and no warning (I4).
            settled = librarySettled && rootedTree != null,
            existingNames = remember(rootedRules) { rootedRules.orEmpty().map { it.name }.toSet() },
            removableCount = removableCount,
            flow = rootedFlow,
            onCreate = { name, chosen, include -> viewModel.createRootedScroll(name, chosen, include) },
        )
    }
    // The playlist a create just made opens in whichever Playlists host is composed when it completes (narrow:
    // navigate and record the selection; two-pane: select it into the right pane), by THIS host's navigator.
    rootedFlow.pendingOpen?.let { pending ->
        LaunchedEffect(pending) {
            val opened = rootedFlow.consumePendingOpen() ?: return@LaunchedEffect
            if (onSelectRooted != null) {
                onSelectRooted(opened.id)
            } else {
                onRecordSelection(PlaylistPaneSelection.Rooted(opened.id).encode())
                navController.navigate("rooted_detail/${opened.id}") { launchSingleTop = true }
            }
        }
    }

    // The one summary dialog (§5.6), rendered here so it appears in whichever host the route is in
    // (two-pane left pane, or the single-pane NavHost's list destination).
    (transferState as? TransferState.Done)?.let { done ->
        val summary = done.summary
        TransferSummaryDialog(
            text = remember(summary) { TransferSummaryTexts.of(summary) },
            onConfirm = {
                // Capture first: dismissal resets the ViewModel to Idle.
                val createdId = (summary as? TransferSummary.Import)?.let { ImportSummaryModel.of(it).navigateToPlaylistId }
                viewModel.dismissTransferSummary()
                // All written: the mode exits. Any failed: it stays with exactly the failed ones selected.
                onExportSelectionChange(ExportSelection.afterSummaryDismissed(exportSelection, summary, working = false))
                // Exactly one playlist created: open it by the id the write returned (D9), only now that
                // the summary has been read (§5.5.5). Several created: stay on the list.
                createdId?.let { id ->
                    if (onSelectManual != null) {
                        // Two-pane: select the new playlist into the right pane instead of pushing a
                        // nav destination — by id, so no race against manualPlaylists' collectAsState.
                        onSelectManual(id)
                    } else {
                        // Single-pane: navigate AND record the selection, as every other tap site does
                        // (write-on-tap), closing the gap the old import path left — a rotation to
                        // landscape or process death now restores this playlist as the last viewed.
                        onRecordSelection(PlaylistPaneSelection.Manual(id).encode())
                        navController.navigate("playlist_detail/$id") { launchSingleTop = true }
                    }
                }
            },
        )
    }
}

/**
 * A folder playlist's detail page: the shared [PlaylistDetailScreen]
 * with no removal, no cleanup and no "Add from Library", with its rule line under the title, the five sort chips as
 * a manual playlist has them (it opens on the chip the listener last tapped; before any tap, on MANUAL, the
 * listener's order; Play All plays the order the page shows, under every chip), a drag handle under MANUAL, Rename,
 * Include subfolders and Keep a copy in the overflow menu, and its Pending and NoTracks postures.
 *
 * **The listener's order.** A settled drag arrives once, at the settle edge, as the final song-id order
 * ([PlaylistDetailScreen]'s `onOrderSettled`). From that call the page's `entryOrder`, Shuffle and Keep read the
 * [PendingOrder] (so the rows are never pulled back to the stale order, I16). The window is the pure reducer in
 * [RootedOrderSettle] (`settle`, `answered`, `viewTicked`); this route holds its state and does the glue only.
 * Once the store answers `Updated` the window stays until the derived view's rule carries the written order,
 * the view leaves the track list, or the playlist is gone (F13: there is no clock); a typed failure clears it
 * at once. The handles are inert and dimmed while a write is pending AND whenever a settle would be refused
 * (`reorderBusy`, I15, F12). The settle write is guarded AT SETTLE TIME, reading the live view, never this
 * composition's.
 *
 * It resolves its rule by id through [RootedRouteResolution]: the list's rule, else the one a `Created` carried here
 * ([RootedFlowState.justCreated]), else (only once the store is read, readably) a missing rule, which leaves the
 * page through [onMissing] (narrow: pop; two-pane: DEFAULT). A rule with no view yet is Pending, never a fallback.
 * [onBack] is null in the two-pane host. A Kept copy replaces this page through [onOpenKept].
 */
@Composable
private fun RootedDetailRoute(
    viewModel: PlaybackViewModel,
    scrollId: String,
    rootedFlow: RootedFlowState,
    onBack: (() -> Unit)?,
    onMissing: () -> Unit,
    onOpenKept: (String) -> Unit,
    onShowNowPlaying: () -> Unit = {},
) {
    val rules by viewModel.rootedScrollRules.collectAsStateWithLifecycle()
    val loaded by viewModel.rootedScrollsLoaded.collectAsStateWithLifecycle()
    val unreadable by viewModel.rootedScrollsUnreadable.collectAsStateWithLifecycle()
    val scrolls by viewModel.rootedScrolls.collectAsStateWithLifecycle()
    val rootedTree by viewModel.rootedFolderTree.collectAsStateWithLifecycle()
    val currentPlayingUri by viewModel.currentPlayingUri.collectAsStateWithLifecycle()
    val rebuildPending by viewModel.libraryRebuildPending.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val rememberedSortMode by viewModel.playlistSortMode.collectAsStateWithLifecycle()
    val justCreated = rootedFlow.justCreated
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    // The settled order this page holds from the settle edge until the view shows it (RootedOrderSettle's window).
    var pendingOrder by remember(scrollId) { mutableStateOf<PendingOrder?>(null) }

    // The carried rule has done its work once the list shows it.
    LaunchedEffect(rules, scrollId, justCreated) {
        if (justCreated?.id == scrollId && rules?.any { it.id == scrollId } == true) rootedFlow.clearJustCreated()
    }
    val resolution = RootedRouteResolution.resolve(scrollId, rules, loaded, unreadable, justCreated, scrolls)
    if (resolution is RootedRoute.Missing) {
        LaunchedEffect(resolution) {
            pendingOrder = RootedOrderSettle.viewTicked(pendingOrder, view = null, gone = true)
            onMissing()
        }
        return
    }
    val view = (resolution as? RootedRoute.Shown)?.view
    // The rule is the LIST's (by id), so the title, the rule line and the switch never lag a derive pass behind an
    // edit; the carried rule and the view's own are only the fallbacks for the few frames before the list shows it.
    val rule = rules?.firstOrNull { it.id == scrollId } ?: (resolution as? RootedRoute.Waiting)?.rule ?: view?.rule
    val state = RootedScrollViews.displayState(view)
    val members = view?.members.orEmpty()
    // The same function, and ALL the rules, as the list: the card and this page name a volume the same way.
    val removableCount = remember(rootedTree, rules) { RootedDisplayPath.removableCountOf(rootedTree.orEmpty(), rules.orEmpty()) }
    val memberById = remember(view) { members.associateBy { it.id } }
    // The ONE authored order (I6): the MANUAL order (the folder order merged with the listener's stored one) is the
    // order Shuffle, the cards, export and Keep read, through the same function. From the settle edge the pending
    // order stands in for it (I6, I16). Play All plays the order the page shows, not this one.
    val pending = pendingOrder
    val playOrder = remember(view, pending?.ids) {
        val derived = view?.let(RootedScrollViews::playOrder).orEmpty()
        if (pending == null) derived else RootedOrderSettle.pendingPlayOrder(derived, pending.ids)
    }
    val entryOrder = remember(playOrder) { RootedScrollViews.orderIds(playOrder) }
    val folderOrderIds = remember(view) { view?.folderOrder?.let(RootedScrollViews::orderIds) }
    // The window closes when the derived view carries the written order or leaves the track list: no clock.
    LaunchedEffect(pending, view?.rule?.order, state) {
        pendingOrder = RootedOrderSettle.viewTicked(pendingOrder, view, gone = false)
    }
    // The view carries its own unavailable members (derived in the same pass as its list), so the page never
    // intersects a second flow with them.
    val unavailableMembers = remember(view) {
        view?.unavailable.orEmpty().map {
            GhostDisplayInfo(
                originalPath = "",
                displayTitle = it.title,
                displayArtist = it.artist.takeUnless { artist -> artist == "<unknown>" },
            )
        }
    }

    fun toast(text: String) = android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    var editing by remember(scrollId) { mutableStateOf(false) }
    var keeping by remember(scrollId) { mutableStateOf(false) }
    var keepPrompt by remember(scrollId) {
        mutableStateOf<Pair<PlaybackViewModel.DedupePromptPayload, (PlaybackViewModel.DedupePromptDecision) -> Unit>?>(null)
    }

    // A rule edit's typed result: Updated says nothing (the rule line, the count and the list are the feedback);
    // StoreFailed is told; NotFound means the playlist is gone, so the page falls back.
    fun settleEdit(result: RootedScrollResult) {
        RootedScrollTexts.refusalOf(result)?.let(::toast)
        if (result == RootedScrollResult.NotFound) onMissing()
    }

    // The settle edge of a drag: one call per drag, with the page's final song-id order. Guarded NOW, on
    // the live view (never this composition's): not in Members, not over a trusted and settled library, or an
    // unreadable store, writes nothing, and the rows reconcile back to the stored order. That refusal is told:
    // the handles were live when the drag began, so the guard changed under it. A playlist gone
    // during the drag is not refused: the route's missing branch falls back, and that is the telling.
    fun settleOrder(settledIds: List<Long>) {
        val step = RootedOrderSettle.settle(
            pendingOrder, settledIds, viewModel.rootedScrolls.value, scrollId, viewModel.rootedScrollsUnreadable.value,
        )
        val keys = step.keys ?: run {
            if (step.refused) toast(RootedScrollTexts.ORDER_NOT_SAVED)
            return
        }
        pendingOrder = step.window // synchronous: no frame shows the old order between the settle and the pending one
        scope.launch {
            val answer = RootedOrderSettle.answered(pendingOrder, viewModel.reorderRootedScroll(scrollId, keys))
            pendingOrder = answer.window // a typed failure clears it: the rows reconcile to the stored order, and it is told
            answer.told?.let(::settleEdit)
        }
    }

    fun toggleSubfolders(on: Boolean) {
        val id = rule?.id ?: return
        editing = true
        scope.launch {
            val result = viewModel.setRootedScrollIncludeSubfolders(id, on)
            editing = false
            settleEdit(result)
        }
    }

    // Keep's answer arrives later: the page that asked must still be the current one, or the copy is told (Toast)
    // but the listener is not taken to it from some other page.
    val currentScrollId by rememberUpdatedState(scrollId)
    var composed by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { composed = false } }

    fun keepCopy() {
        if (view == null) return
        // The copy is named from the rule the title shows (the list's, E8); its members are the MANUAL order Shuffle
        // and the cards read (the pending order included, I6).
        val named = rule ?: return
        val askedId = scrollId
        keeping = true
        viewModel.keepRootedScroll(
            name = named.name,
            memberIds = playOrder.map { it.id },
            onPromptRequired = { payload, onDecision ->
                keepPrompt = payload to { decision ->
                    if (decision == PlaybackViewModel.DedupePromptDecision.Cancel) keeping = false
                    onDecision(decision)
                }
            },
            onResult = { written ->
                keeping = false
                if (written == null) {
                    toast(RootedScrollTexts.KEEP_FAILED)
                } else {
                    // The result names the playlist the repository RETURNED (it may have added " (2)") and the count written.
                    android.widget.Toast.makeText(
                        context,
                        RootedScrollTexts.keepResult(written.songIds.size, written.name),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    if (RootedRouteResolution.keptMayOpen(askedId, currentScrollId, composed)) onOpenKept(written.id)
                }
            },
        )
    }

    // State and variant come from ONE derivation: the rule the VIEW was derived from, not the list's (which the
    // title, the rule line and the switch read, per E8) when an edit has landed a derive pass ahead of the view.
    val variant = if (view != null && state == RootedDisplayState.NO_TRACKS) {
        RootedPickerModel.noTracksVariant(view.rule, rootedTree)
    } else {
        null
    }
    val leaf = rule?.let { RootedDisplayPath.leafName(it.folder, removableCount) }.orEmpty()

    PlaylistDetailScreen(
        playlistName = rule?.name.orEmpty(),
        songs = members,
        currentPlayingUri = currentPlayingUri,
        isBitPerfect = false,
        deviceInfo = rule?.let { RootedScrollTexts.ruleLineOf(it, removableCount) },
        deviceInfoMarquee = true,
        entryOrder = entryOrder,
        folderOrder = folderOrderIds,
        initialSortMode = rememberedSortMode,
        onSortChosen = viewModel::setPlaylistSortMode,
        onOrderSettled = ::settleOrder,
        reorderBusy = RootedOrderSettle.reorderBusy(pending, scrolls, scrollId, unreadable),
        onRemoveTrackAt = null,
        onRemoveGhost = null,
        onRemoveAllGhosts = null,
        onShowCleanupPreview = null,
        onNavigateToLibrary = null,
        onRemoveSongs = null,
        onPlaySelected = { selectedIds ->
            val tracks = selectedIds.mapNotNull { memberById[it] }.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty() && rule != null) {
                viewModel.setQueueScope(rule.name)
                viewModel.startQueuePlayback(tracks)
            }
        },
        onPlayNextSelected = { selectedIds ->
            val tracks = selectedIds.mapNotNull { memberById[it] }.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) viewModel.playNext(tracks)
        },
        onAppendSelectedToQueue = { selectedIds ->
            val tracks = selectedIds.mapNotNull { memberById[it] }.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) viewModel.appendToQueue(tracks)
        },
        onSongTap = { song, playlistSongs ->
            val startIndex = playlistSongs.indexOf(song).coerceAtLeast(0)
            viewModel.setQueueScope(rule?.name.orEmpty())
            viewModel.startQueuePlayback(playlistSongs.map { it.toPlaybackRequest() }, startIndex)
            onShowNowPlaying()
        },
        onPlayAll = { playlistSongs ->
            val tracks = playlistSongs.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(rule?.name.orEmpty())
                viewModel.startQueuePlayback(tracks)
            }
        },
        onShuffleAll = {
            val tracks = playOrder.shuffled().map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(rule?.name.orEmpty())
                viewModel.startQueuePlayback(tracks)
            }
        },
        onBack = onBack,
        existingPlaylistNames = remember(rules, scrollId) {
            rules.orEmpty().filter { it.id != scrollId }.map { it.name }.toSet()
        },
        renameDuplicateText = RootedScrollTexts.NAME_TAKEN,
        onRenameAwaited = rule?.let { named ->
            val awaited: suspend (String) -> String? = { newName ->
                val result = viewModel.renameRootedScroll(named.id, newName)
                if (result == RootedScrollResult.NotFound) {
                    // NotFound is told, finishes the dialog and leaves the page (no inline refusal).
                    settleEdit(result)
                    null
                } else {
                    // Updated finishes the dialog; a refusal reads inline.
                    RootedScrollTexts.refusalOf(result)
                }
            }
            awaited
        },
        overflowItems = rule?.let { shown ->
            listOf(
                DetailOverflowItem(
                    label = RootedScrollTexts.INCLUDE_SUBFOLDERS,
                    onClick = { toggleSubfolders(!shown.includeSubfolders) },
                    enabled = !editing,
                    checked = shown.includeSubfolders,
                ),
                DetailOverflowItem(
                    label = RootedScrollTexts.KEEP_LABEL,
                    onClick = { keepCopy() },
                    enabled = state == RootedDisplayState.MEMBERS && !keeping && keepPrompt == null,
                ),
            )
        }.orEmpty(),
        emptyText = when (variant) {
            RootedPickerModel.NoTracksVariant.ABSENT ->
                RootedScrollTexts.noTracksAbsent(leaf) + "\n\n" + RootedScrollTexts.NO_TRACKS_MOVED_HINT
            RootedPickerModel.NoTracksVariant.DIRECT -> RootedScrollTexts.noTracksDirect(leaf)
            null -> null
        },
        emptyActionLabel = if (variant == RootedPickerModel.NoTracksVariant.DIRECT) RootedScrollTexts.INCLUDE_SUBFOLDERS else null,
        onEmptyAction = if (variant == RootedPickerModel.NoTracksVariant.DIRECT && !editing) {
            { toggleSubfolders(true) }
        } else {
            null
        },
        statusNotice = if (unreadable && view == null) RootedScrollTexts.STORE_UNREADABLE else null,
        unavailableMembers = unavailableMembers,
        pending = state == RootedDisplayState.PENDING,
        // The Library's cogitating sigil while a scan runs or a rebuild window is open (the same two causes the
        // list's cards wait on); a cold restore and a rule-store wait show nothing.
        rebuildPending = rebuildPending || isScanning,
    )

    // Keep: the dedupe prompt when the members hold logical duplicates (default Cancel, a decision before any write).
    keepPrompt?.let { (payload, onDecision) ->
        com.voxmachinaaudio.player.ui.components.DedupePromptDialog(
            payload = payload,
            onDecision = { decision ->
                keepPrompt = null
                onDecision(decision)
            },
        )
    }
}

@Composable
private fun PlaylistDetailRoute(
    viewModel: PlaybackViewModel,
    playlistId: String,
    navController: NavController,
    onTabTap: (NavTab) -> Unit = {},
    onShowNowPlaying: () -> Unit = {},
    // When true, [PlaylistDetailScreen]'s onBack is
    // omitted entirely (null), suppressing the back affordance in two-pane
    // (the list is always visible beside it). Default false preserves the
    // earlier behavior byte-for-byte.
    suppressBack: Boolean = false,
) {
    val allSongs by viewModel.allSongsUnfiltered.collectAsStateWithLifecycle()
    val rawSongMap = remember(allSongs) { allSongs.associateBy { it.id } }
    val bitPerfectTracks by viewModel.bitPerfectTracks.collectAsStateWithLifecycle()
    val manualPlaylists by viewModel.manualPlaylists.collectAsStateWithLifecycle()
    val manualLoaded by viewModel.manualPlaylistsLoaded.collectAsStateWithLifecycle()
    val songsLoaded by viewModel.librarySongsReady.collectAsStateWithLifecycle()
    // The page's pending is for a library rebuild (the cog) only when the table was read
    // once and the verdict flag is down; a cold restore and a playlists-store wait show no cue.
    val rebuildPending by viewModel.libraryRebuildPending.collectAsStateWithLifecycle()
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    val currentPlayingUri by viewModel.currentPlayingUri.collectAsStateWithLifecycle()
    val rememberedSortMode by viewModel.playlistSortMode.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current

    val isBitPerfect = playlistId == "bit_perfect"
    val playlist = if (!isBitPerfect) manualPlaylists.find { it.id == playlistId } else null
    val playlistName = playlist?.name ?: if (isBitPerfect) "BIT-PERFECT CAPABLE" else ""

    // Preview-then-Apply state for the
    // per-playlist Clean Up Duplicates dropdown action.
    var showCleanupPreview by remember(playlistId) { mutableStateOf(false) }

    // Automatic ghost detection: Resolved entries with missing songIds become display ghosts.
    // The Ghost rows are built by the pure ghostDisplayInfos (PlaylistGhostRows.kt): each explicit
    // Ghost carries its position in the FULL entry list and the STORED Ghost itself (S5), and a blank
    // computed display falls back to a neutral line, never blank and never "Deleted track" (S11).
    //
    // After a process-death restore this route can compose before the playlist
    // store and the library table have been read, when allSongsUnfiltered is still its empty seed and
    // every entry would read as unavailable, beside a "Remove all unavailable" that would delete every
    // track. derivePlaylistDetail withholds the whole verdict (songs, Ghost rows, deleted ids) until
    // BOTH manualPlaylistsLoaded and librarySongsReady (a table-read signal, not libraryScanCompleted,
    // which would hold the page for the whole scan); the BIT-PERFECT list is exempt. Afterwards the
    // predicates are unchanged: a song truly absent from the library is unavailable at once.
    //
    // The library flag read here is librarySongsReady, which is dropped by the
    // first list that arrives inside a full rescan's rebuild window (the table emptied, then refilled in
    // two bursts) and raised again only by a read made after the window, not the one-way
    // librarySongsLoaded; so the same withholding covers a rescan with the page open.
    val derived = remember(isBitPerfect, bitPerfectTracks, playlist, rawSongMap, manualLoaded, songsLoaded) {
        derivePlaylistDetail(
            isBitPerfect = isBitPerfect,
            bitPerfectTracks = bitPerfectTracks,
            playlist = playlist,
            songMap = rawSongMap,
            manualLoaded = manualLoaded,
            songsLoaded = songsLoaded,
        )
    }
    val resolvedSongs = derived.resolvedSongs
    val ghostEntries = derived.ghostEntries
    // Deleted song IDs for removeAllGhosts (auto-detected ghosts): empty while pending.
    val deletedSongIds = derived.deletedSongIds
    val pending = derived.pending
    // Every song lookup below that this route performs (the bulk play / play-next / append paths, and the
    // cleanup dialog's songsById) reads this map, so none of them can act on the seed while the page is
    // pending. The duplicate-cleanup PREVIEW is not among them: viewModel.computeCleanupPreview reads the
    // ViewModel's own _allSongs, so it is withheld at its entry and its computation instead (the
    // onShowCleanupPreview gate and the effect keyed on `pending` below).
    val songMap = if (pending) emptyMap() else rawSongMap

    // listener's authored
    // insertion order, Resolved entries only — drives the MANUAL sort
    // branch + the drag-handle affordance. Null for bit-perfect
    // (read-only, no authored order); chip-row filter in PlaylistDetailScreen
    // hides MANUAL when entryOrder is null.
    //
    // `remember(playlist)` mirrors the deletedSongIds caching pattern just
    // above (registry.L8 / clean-recomposition discipline) — avoids
    // re-allocating List<Long> on every art-tick / currentPlayingUri
    // recomposition.
    val entryOrder: List<Long>? = remember(playlist, isBitPerfect) {
        if (isBitPerfect || playlist == null) {
            null
        } else {
            playlist.entries.filterIsInstance<PlaylistRepository.PlaylistEntry.Resolved>()
                .map { it.songId }
        }
    }

    PlaylistDetailScreen(
        playlistName = playlistName,
        songs = resolvedSongs,
        ghostEntries = ghostEntries,
        currentPlayingUri = currentPlayingUri,
        isBitPerfect = isBitPerfect,
        deviceInfo = if (isBitPerfect) deviceName else null,
        entryOrder = entryOrder,
        initialSortMode = rememberedSortMode,
        onSortChosen = viewModel::setPlaylistSortMode,
        // drag-to-reorder commit. Null on
        // bit-perfect (read-only) and on the (transient) null-playlist
        // state; non-null routes through VM.moveTrackInPlaylist which
        // delegates to PlaylistRepository.moveResolvedAtomic — the
        // canonical reorder write path for resolved-index moves (post-arc
        // Supersedes the earliersplit-touch read+compute+
        // write through reorderEntries that produced a fast-drag
        // read-modify-write race). Invariant 6 (single repo-side write
        // path per reorder operation) is preserved by moveResolvedAtomic;
        // reorderEntries remains as a residual batch full-list-replace
        // path with no current callers.
        onMoveTrack = if (!isBitPerfect && playlist != null) {
            { fromResolvedIdx, toResolvedIdx ->
                viewModel.moveTrackInPlaylist(playlist.id, fromResolvedIdx, toResolvedIdx)
            }
        } else null,
        // multi-select bulk actions. All four
        // callbacks receive selectedIds: List<Long>. MainActivity owns the
        // Song → OneFilePlaybackRequest conversion seam (mirrors onSongTap /
        // onPlayAll wiring at :7803-7822). Remove path wired only for manual
        // playlists; bit-perfect passes onRemoveSongs = null so the Remove
        // TextButton is conditionally absent in PlaylistSelectionHeader.
        onPlaySelected = { selectedIds ->
            val tracks = selectedIds.mapNotNull { songMap[it] }.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                val scopeName = if (isBitPerfect) "Bit-Perfect" else playlistName
                viewModel.setQueueScope(scopeName)
                if (isBitPerfect) viewModel.startBitPerfectPlayback(tracks)
                else viewModel.startQueuePlayback(tracks)
            }
        },
        onPlayNextSelected = { selectedIds ->
            val tracks = selectedIds.mapNotNull { songMap[it] }.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) viewModel.playNext(tracks)
        },
        onAppendSelectedToQueue = { selectedIds ->
            val tracks = selectedIds.mapNotNull { songMap[it] }.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) viewModel.appendToQueue(tracks)
        },
        onRemoveSongs = if (!isBitPerfect && playlist != null) {
            { selectedIds ->
                viewModel.removeSongsFromPlaylist(playlist.id, selectedIds)
            }
        } else null,
        onSongTap = { song, playlistSongs ->
            val scopeName = if (isBitPerfect) "Bit-Perfect" else playlistName
            val startIndex = playlistSongs.indexOf(song).coerceAtLeast(0)
            val tracks = playlistSongs.map { it.toPlaybackRequest() }
            viewModel.setQueueScope(scopeName)
            if (isBitPerfect) {
                viewModel.startBitPerfectPlayback(tracks, startIndex)
            } else {
                viewModel.startQueuePlayback(tracks, startIndex)
            }
            onShowNowPlaying()
        },
        onPlayAll = { playlistSongs ->
            val scopeName = if (isBitPerfect) "Bit-Perfect" else playlistName
            val tracks = playlistSongs.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(scopeName)
                if (isBitPerfect) viewModel.startBitPerfectPlayback(tracks)
                else viewModel.startQueuePlayback(tracks)
            }
        },
        onShuffleAll = {
            val scopeName = if (isBitPerfect) "Bit-Perfect" else playlistName
            val tracks = resolvedSongs.shuffled().map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(scopeName)
                if (isBitPerfect) viewModel.startBitPerfectPlayback(tracks)
                else viewModel.startQueuePlayback(tracks)
            }
        },
        onRemoveTrackAt = if (!isBitPerfect && playlist != null) { resolvedIdx, songId ->
            viewModel.removeResolvedFromPlaylist(playlist.id, resolvedIdx, songId)
        } else null,
        onRemoveGhost = if (!isBitPerfect && playlist != null && !pending) { ghost, onRefused ->
            when (val removal = ghostRemovalOf(ghost)) {
                // Auto-detected ghost: underlying entry is Resolved, remove by songId
                is GhostRemoval.BySongId -> viewModel.removeSongFromPlaylist(playlist.id, removal.songId)
                // Explicit ghost: compare-and-remove at its FULL-list position, against the STORED
                // Ghost — several imported Ghosts can share an empty path, so a by-path removal could
                // delete a different row than the one swiped (S5). A refused removal restores the row.
                is GhostRemoval.AtIndex -> viewModel.removeGhostAt(playlist.id, removal.index, removal.stored, onRefused)
                // The row addresses nothing, so nothing was removed: restore it, never a silent collapse.
                GhostRemoval.None -> onRefused()
            }
        } else null,
        onRemoveAllGhosts = if (!isBitPerfect && playlist != null && !pending && ghostEntries.isNotEmpty()) {
            { viewModel.removeAllGhosts(playlist.id, deletedSongIds) }
        } else null,
        // Site 2 — onTabTap(Library): bottom-nav-button semantic. Library's prior depth
        // preserved (this is NOT a navigate; it's a tab swap).
        onNavigateToLibrary = if (!isBitPerfect) {
            { onTabTap(NavTab.Library) }
        } else null,
        onBack = if (suppressBack) {
            null
        } else {
            { if (navController.currentBackStackEntry?.destination?.route == Screen.PlaylistDetail.route) navController.popBackStack() }
        },
        onRename = if (!isBitPerfect && playlist != null) { newName ->
            viewModel.renamePlaylist(playlist.id, newName)
        } else null,
        onShowCleanupPreview = if (!isBitPerfect && playlist != null && !pending) {
            { showCleanupPreview = true }
        } else null,
        existingPlaylistNames = remember(manualPlaylists) { manualPlaylists.map { it.name }.toSet() },
        pending = pending,
        rebuildPending = rebuildPending,
    )

    // Clean Up Duplicates preview-then-Apply.
    // The preview picks each group's canonical copy from the ViewModel's library
    // list, which is the empty seed until the table is read. It is therefore never opened while pending
    // (the gate above), and the computation is keyed on `pending` and runs only once the page is ready,
    // so a stale preview computed on the seed can neither be shown nor survive the flip.
    if (showCleanupPreview && playlist != null && !pending) {
        var preview by remember { mutableStateOf<com.voxmachinaaudio.player.data.dedup.CleanupPreview?>(null) }
        LaunchedEffect(playlist.id, pending) {
            if (!pending) preview = viewModel.computeCleanupPreview(playlist.id)
            if (!pending && preview == null) showCleanupPreview = false
        }
        preview?.let { p ->
            com.voxmachinaaudio.player.ui.components.CleanupDuplicatesDialog(
                preview = p,
                songsById = songMap,
                onApply = {
                    viewModel.applyCleanupDuplicates(playlist.id, p)
                    showCleanupPreview = false
                },
                onCancel = { showCleanupPreview = false },
            )
        }
    }
}

@Composable
private fun ArtistDetailRoute(
    viewModel: PlaybackViewModel,
    artistName: String,
    /**
     * Facet-parameterized drill-in.
     * `"artist"` (default) resolves against raw [Song.artist]; `"albumArtist"`
     * resolves against [Song.effectiveAlbumArtist]. Queue scope and header carry
     * [artistName] unchanged regardless of facet.
     */
    facet: String = "artist",
    navController: NavController,
    onShowNowPlaying: () -> Unit = {},
) {
    // Artist detail track list is a
    // Library-derived surface — migrated to libraryFeed (toggle-aware) so
    // duplicates do not appear when the logical view is ON. PlaylistsRoute
    // and PlaylistDetailRoute remain on allSongsUnfiltered because they
    // resolve playlist.songIds (user-authored references — physical-only).
    //
    // Live re-projection: both the album list AND
    // the track list re-key on libraryFeedSongs so logical-toggle changes,
    // canonical preference changes, membership updates, and override writes
    // refresh the screen without requiring navigation. Earlier
    // `remember(artistName)` for `albums` cached the projection at first
    // composition.
    val libraryFeedSongs by viewModel.libraryFeed.collectAsStateWithLifecycle()
    val isAlbumArtistFacet = facet == "albumArtist"
    val albums = remember(libraryFeedSongs, artistName, isAlbumArtistFacet) {
        if (isAlbumArtistFacet) viewModel.albumsByAlbumArtist(artistName)
        else viewModel.albumsByArtist(artistName)
    }
    val artistSongs = remember(libraryFeedSongs, artistName, isAlbumArtistFacet) {
        if (isAlbumArtistFacet) {
            libraryFeedSongs.filter { matchesArtist(it.effectiveAlbumArtist(), artistName) }
        } else {
            libraryFeedSongs.filter { matchesArtist(it.artist, artistName) }
        }
    }
    val currentPlayingUri by viewModel.currentPlayingUri.collectAsStateWithLifecycle()
    val manualPlaylists by viewModel.manualPlaylists.collectAsStateWithLifecycle()
    var songsToAddToPlaylist by remember { mutableStateOf<List<Song>?>(null) }

    ArtistDetailScreen(
        artistName = artistName,
        albums = albums,
        tracks = artistSongs,
        currentPlayingUri = currentPlayingUri,
        onAlbumTap = { albumId ->
            navController.navigate("album_detail/$albumId") {
                launchSingleTop = true
            }
        },
        onTrackTap = { song, scope ->
            val startIndex = scope.indexOf(song).coerceAtLeast(0)
            val requests = scope.map { it.toPlaybackRequest() }
            viewModel.setQueueScope(artistName)
            viewModel.startQueuePlayback(requests, startIndex)
            onShowNowPlaying()
        },
        onPlayAll = {
            val tracks = artistSongs.map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(artistName)
                viewModel.startQueuePlayback(tracks)
            }
        },
        onShuffleAll = {
            val tracks = artistSongs.shuffled().map { it.toPlaybackRequest() }
            if (tracks.isNotEmpty()) {
                viewModel.setQueueScope(artistName)
                viewModel.startQueuePlayback(tracks)
            }
        },
        onPlayNext = { songs ->
            viewModel.playNext(songs.map { it.toPlaybackRequest() })
        },
        onAppendToQueue = { songs ->
            viewModel.appendToQueue(songs.map { it.toPlaybackRequest() })
        },
        onAddToPlaylist = { songs ->
            songsToAddToPlaylist = songs
        },
        onBack = { if (navController.currentBackStackEntry?.destination?.route == Screen.ArtistDetail.route) navController.popBackStack() },
    )

    AddToPlaylistPickerWithPrompt(
        showFor = songsToAddToPlaylist,
        playlists = manualPlaylists,
        viewModel = viewModel,
        onDismiss = { songsToAddToPlaylist = null },
    )
}

/**
 * Resolve the effective album id for [AlbumDetailRoute] across a mid-flight album re-split. Pure — no Compose/Android dependency.
 *
 * - If [routeAlbumId] still names an album in [albumIds], returns it unchanged (steady state).
 * - Otherwise the id was retired by a `recomputeAlbumIdentities` re-split; follow the first
 *   remembered song ([lastKnownSongIds]) to its current `albumId` in [songAlbumIdById] and,
 *   if that successor album exists in [albumIds], return it (re-anchor by song-identity).
 * - If no successor resolves yet, return [routeAlbumId] unchanged (the caller renders whatever
 *   the id resolves to this frame — possibly a transient null, then re-anchors next emission).
 *
 * @param routeAlbumId the nav-arg album id the route was opened with.
 * @param albumIds the set of album ids currently present in the live `albums` projection.
 * @param lastKnownSongIds song-id set of the last successfully-resolved album (identity-stable).
 * @param songAlbumIdById lookup from song-id to its CURRENT `albumId` in the live library feed.
 */
internal fun resolveEffectiveAlbumId(
    routeAlbumId: Long,
    albumIds: Set<Long>,
    lastKnownSongIds: List<Long>,
    songAlbumIdById: (Long) -> Long?,
): Long {
    if (routeAlbumId in albumIds) return routeAlbumId
    val anchorSongId = lastKnownSongIds.firstOrNull() ?: return routeAlbumId
    val successor = songAlbumIdById(anchorSongId)
    return if (successor != null && successor in albumIds) successor else routeAlbumId
}

@Composable
private fun AlbumDetailRoute(
    viewModel: PlaybackViewModel,
    albumId: Long,
    navController: NavController,
    onShowNowPlaying: () -> Unit = {},
) {
    // Live re-projection: collect the toggle-aware library feed AND the
    // derived albums StateFlow so logical-toggle changes, canonical
    // preference changes, membership updates, and override writes all
    // refresh the screen without requiring navigation away and back.
    // (earlier `remember(albumId)` keys cached the
    // snapshot at first composition and never re-projected, so users saw
    // stale duplicate / pre-override tracks until they navigated out.)
    // The `remember` keys include the collected flow values so the derivation
    // recomputes on every feed emission. Repo-side sort logic
    // (Collator-aware) is preserved by delegating to the same ViewModel
    // helpers — they read `libraryFeed.value` which matches the value
    // that just triggered the recomposition.
    val libraryFeedSongs by viewModel.libraryFeed.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()

    // Re-anchor across a mid-flight album re-split.
    // A background `syncFilesystem`→`recomputeAlbumIdentities` sweep can SPLIT this
    // route's [albumId] into two successor albums, retiring the exact id the nav-arg holds.
    // The prior `albums.find { it.albumId == albumId } ?: return` painted a BLANK SCREEN
    // under the listener's thumb (I6 violation). Instead we re-anchor: the tracks that WERE
    // under [albumId] are the same [Song] rows (song-id is stable across a re-split; only
    // `albumId` widens), so we follow them by song-identity to their successor album.
    //
    // [lastKnownSongIds] retains the song-id set of the last successfully-resolved album, so
    // when the route id vanishes we can locate the album that now contains those songs. This
    // uses only live `albums`/`libraryFeed` state — no successor-mapping contract, no
    // ViewModel change (re-resolve, not re-architect).
    var lastKnownSongIds by remember { mutableStateOf<List<Long>>(emptyList()) }
    val effectiveAlbumId = remember(albumId, albums, libraryFeedSongs, lastKnownSongIds) {
        resolveEffectiveAlbumId(
            routeAlbumId = albumId,
            albumIds = albums.mapTo(HashSet()) { it.albumId },
            lastKnownSongIds = lastKnownSongIds,
            songAlbumIdById = { sid -> libraryFeedSongs.firstOrNull { it.id == sid }?.albumId },
        )
    }
    val album = remember(effectiveAlbumId, albums) {
        albums.find { it.albumId == effectiveAlbumId }
    } ?: return
    val tracks = remember(effectiveAlbumId, libraryFeedSongs) {
        viewModel.tracksByAlbum(effectiveAlbumId)
    }
    // Record the resolved song-id set so a subsequent re-split can follow it (Seam C).
    LaunchedEffect(tracks) {
        if (tracks.isNotEmpty()) lastKnownSongIds = tracks.map { it.id }
    }
    val currentPlayingUri by viewModel.currentPlayingUri.collectAsStateWithLifecycle()
    val manualPlaylists by viewModel.manualPlaylists.collectAsStateWithLifecycle()
    var songsToAddToPlaylist by remember { mutableStateOf<List<Song>?>(null) }

    AlbumDetailScreen(
        album = album,
        tracks = tracks,
        currentPlayingUri = currentPlayingUri,
        // `sectionScopeLabel`
        // is the section's own `formatFidelityValue` string on a split album, `null` on Flat
        // (single implicit section) — falls back to `album.albumName` exactly as before.
        // `sectionTracks` is that section's own list; on Flat it equals the full `tracks` list.
        onTrackTap = { song, sectionTracks, sectionScopeLabel ->
            val startIndex = sectionTracks.indexOf(song).coerceAtLeast(0)
            val requestTracks = sectionTracks.map { it.toPlaybackRequest() }
            viewModel.setQueueScope(sectionScopeLabel ?: album.albumName)
            viewModel.startQueuePlayback(requestTracks, startIndex)
            onShowNowPlaying()
        },
        onPlayAll = {
            val requestTracks = tracks.map { it.toPlaybackRequest() }
            if (requestTracks.isNotEmpty()) {
                viewModel.setQueueScope(album.albumName)
                viewModel.startQueuePlayback(requestTracks)
            }
        },
        onShuffleAll = {
            val requestTracks = tracks.shuffled().map { it.toPlaybackRequest() }
            if (requestTracks.isNotEmpty()) {
                viewModel.setQueueScope(album.albumName)
                viewModel.startQueuePlayback(requestTracks)
            }
        },
        // Per-section play/shuffle, wired only for a split
        // album (album-level Play All / Shuffle All is suppressed there —
        // see [showAlbumLevelActions]). Follows the exact onPlayAll/onShuffleAll shape, scoped
        // to the section's own track list and labeled with the section's own scope label.
        onPlaySection = { sectionTracks, sectionLabel ->
            val requestTracks = sectionTracks.map { it.toPlaybackRequest() }
            if (requestTracks.isNotEmpty()) {
                viewModel.setQueueScope(sectionLabel)
                viewModel.startQueuePlayback(requestTracks)
            }
        },
        onShuffleSection = { sectionTracks, sectionLabel ->
            val requestTracks = sectionTracks.shuffled().map { it.toPlaybackRequest() }
            if (requestTracks.isNotEmpty()) {
                viewModel.setQueueScope(sectionLabel)
                viewModel.startQueuePlayback(requestTracks)
            }
        },
        onPlayNext = { songs ->
            viewModel.playNext(songs.map { it.toPlaybackRequest() })
        },
        onAppendToQueue = { songs ->
            viewModel.appendToQueue(songs.map { it.toPlaybackRequest() })
        },
        onAddToPlaylist = { songs ->
            songsToAddToPlaylist = songs
        },
        // Album-level pressing-provenance read for the
        // hero-tile Charta reveal; keyed on album.albumId inside the screen's produceState.
        albumChartaProvenanceProvider = { albumId -> viewModel.albumChartaProvenance(albumId) },
        onBack = { if (navController.currentBackStackEntry?.destination?.route == Screen.AlbumDetail.route) navController.popBackStack() },
    )

    AddToPlaylistPickerWithPrompt(
        showFor = songsToAddToPlaylist,
        playlists = manualPlaylists,
        viewModel = viewModel,
        onDismiss = { songsToAddToPlaylist = null },
    )
}


/**
 * Bottom navigation bar — Path T.
 *
 * Selected-state and click semantics are driven entirely by [currentTab] and [shellOverlay]
 * state, not by NavController hierarchy. The earlier hierarchy check
 * is superseded; the state-based check is the single source of truth.
 *
 * N7: [hideForCollapse] now keys on [shellOverlay] == [ShellOverlay.NowPlaying] (not
 * `currentRoute == Screen.NowPlaying.route`) — NowPlaying is not a NavController
 * destination under Path T. Without this rewire the immersive-collapse fade silently breaks.
 *
 * Internal only so the JVM Compose test can drive it.
 */
@Composable
internal fun VoxBottomBar(
    currentTab: NavTab,
    shellOverlay: ShellOverlay,
    isPlayerCollapsed: Boolean = false,
    isEqActive: Boolean = false,
    onTabTap: (NavTab) -> Unit = {},
    onShellTap: (ShellOverlay) -> Unit = {},
    inert: Boolean = false,
) {
    // N7: rewired from currentRoute == Screen.NowPlaying.route to shellOverlay check.
    val hideForCollapse = isPlayerCollapsed && shellOverlay == ShellOverlay.NowPlaying
    val barAlpha by animateFloatAsState(
        targetValue = if (hideForCollapse) 0f else 1f,
        animationSpec = tween(300, easing = EaseInOutCubic),
        label = "navBarAlpha",
    )

    // In LUMINOUS the bar is invisible (alpha 0) and must not hold the screen's bottom: it composes NO
    // pointer node and NO item over its footprint, only an empty spacer of the SAME height, so the Scaffold's
    // `innerPadding.bottom` (the one bar-height value) does not change and nothing re-solves. COLLAPSED keeps its
    // swallow below, exactly as before. The body (the bar's height without the navigation inset) is cached from the
    // live bar's own size, and the inset is read live (never consumed: a read), so a rotation or a change of navigation
    // mode in LUMINOUS keeps the spacer exact. If LUMINOUS is entered before the bar was ever measured, the live bar
    // (swallowing, as in COLLAPSED) stands until its first measurement, and the spacer replaces it.
    // The spacer also waits for the bar's own fade. Entering LUMINOUS
    // from another surface, `hideForCollapse` is already true and `barAlpha` runs 1 to 0 over the 300 ms crossfade; until
    // it reaches 0 the live bar is drawn, fading and swallowing through its `hideForCollapse` node (COLLAPSED parity),
    // then the spacer replaces it. `barFaded` is derived, so the 300 ms does not recompose this scope (`barAlpha` is
    // otherwise read only in the graphics layer). Leaving the player, `inert` drops on the first frame: nothing waits.
    val density = LocalDensity.current
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    var barBodyPx by remember { mutableIntStateOf(0) }
    val barFaded by remember { androidx.compose.runtime.derivedStateOf { barAlpha == 0f } }
    if (inert && barBodyPx > 0 && barFaded) {
        Spacer(Modifier.fillMaxWidth().height(with(density) { (barBodyPx + navBottomPx).toDp() }))
        return
    }

    Box(
        modifier = Modifier
            .onSizeChanged { barBodyPx = (it.height - navBottomPx).coerceAtLeast(0) }
            .graphicsLayer { alpha = barAlpha }
            .then(
                if (hideForCollapse) Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(pass = PointerEventPass.Initial)
                            .changes.forEach { it.consume() }
                    }
                } else Modifier
            )
    ) {
    Column(modifier = Modifier.background(MatteBlack)) {
        // Golden horizon line at top of nav bar
        Box(modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(
                androidx.compose.ui.graphics.Brush.horizontalGradient(
                    listOf(
                        WarmWhiteAccent.copy(alpha = 0f),
                        WarmWhiteAccent.copy(alpha = 0.15f),
                        WarmWhiteAccent.copy(alpha = 0f),
                    )
                )
            ))
    NavigationBar(
        containerColor = MatteBlack,
        tonalElevation = 0.dp,
    ) {
        Screen.bottomNavItems.forEach { screen ->
            // State-based selected check (Path T). Hierarchy check superseded.
            // Tab items selected when currentTab matches AND no overlay is showing.
            // Shell items (NowPlaying, Dsp) selected when shellOverlay matches.
            val selected = when (screen) {
                Screen.Library -> currentTab == NavTab.Library && shellOverlay == ShellOverlay.None
                Screen.Settings -> currentTab == NavTab.Settings && shellOverlay == ShellOverlay.None
                Screen.Playlists -> currentTab == NavTab.Playlists && shellOverlay == ShellOverlay.None
                Screen.NowPlaying -> shellOverlay == ShellOverlay.NowPlaying
                Screen.Dsp -> shellOverlay == ShellOverlay.Dsp
                else -> false
            }
            // EQ tab shows golden tint when EQ is active (DSP processing)
            val isEqTab = screen == Screen.Dsp
            val eqGlow = isEqTab && isEqActive
            NavigationBarItem(
                icon = {
                    Box(contentAlignment = Alignment.TopCenter) {
                        val icon = if (screen == Screen.NowPlaying) {
                            ImageVector.vectorResource(R.drawable.ic_player_emblem)
                        } else screen.icon
                        Icon(icon, contentDescription = screen.label)
                        // Golden dot when EQ is actively processing
                        if (eqGlow) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 0.dp)
                                    .height(4.dp)
                                    .width(4.dp)
                                    .background(WarmWhiteAccent, androidx.compose.foundation.shape.CircleShape),
                            )
                        }
                    }
                },
                label = { Text(screen.label, style = MaterialTheme.typography.labelSmall) },
                selected = selected,
                onClick = {
                    if (!screen.enabled) return@NavigationBarItem
                    // Path T: dispatch to onTabTap / onShellTap state machines.
                    // The cascade (selected && currentRoute != screen.route / else if (selected) / else navigate)
                    // is replaced; N2 double-tap-to-root semantics live in onTabTap Case B.
                    when (screen) {
                        Screen.Library -> onTabTap(NavTab.Library)
                        Screen.Settings -> onTabTap(NavTab.Settings)
                        Screen.Playlists -> onTabTap(NavTab.Playlists)
                        Screen.NowPlaying -> onShellTap(ShellOverlay.NowPlaying)
                        Screen.Dsp -> onShellTap(ShellOverlay.Dsp)
                        else -> { /* non-bottom-nav screen — no-op */ }
                    }
                },
                enabled = screen.enabled,
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = WarmWhiteAccent,
                    selectedTextColor = WarmWhiteAccent,
                    unselectedIconColor = if (eqGlow) WarmWhiteAccent.copy(alpha = 0.7f) else DimWhite,
                    unselectedTextColor = if (eqGlow) WarmWhiteAccent.copy(alpha = 0.7f) else DimWhite,
                    indicatorColor = if (eqGlow && selected) WarmWhiteAccent.copy(alpha = 0.25f)
                        else WarmWhiteAccent.copy(alpha = 0.20f),
                ),
            )
        }
    }
    } // Column wrapping golden border + NavigationBar
    } // Box wrapping collapse fade
}


/**
 * Thin wrapper around [com.voxmachinaaudio.player.audio.diagnostics.DiagnosticsTextExporter].
 *
 * Constructs the exporter with live `BuildConfig` + `android.os.Build` values
 * and the system clock, then delegates to [DiagnosticsTextExporter.build].
 *
 * Crash-log suffix is concatenated by the [onExport] callback at the call site,
 * outside the exporter's scope.
 *
 * @param hvcSetCurLog snapshot of the HVC SET_CUR ring buffer from
 *   `PlaybackEngine.hvcSetCurLogFlow.value`. Forwarded to the [HVC_SET_CUR] section
 *   of the export per I-V5-DIAGNOSTIC-COMPLETENESS.
 * @param postSetInterfaceDelayOverrideMs the Interface Stilling override from
 *   `PlaybackEngine.postSetInterfaceDelayOverrideMs` (null = default); the export
 *   names it as the live override at export time in `[DEVICE]` (the dwell a session
 *   used is in `[TRANSPORT CONFIG]`).
 *
 */
internal fun buildDiagnosticsText(
    diag: com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics,
    postSetCurDelayOverrideMs: Long? = null,
    hvcSetCurLog: List<String> = emptyList(),
    postSetInterfaceDelayOverrideMs: Int? = null,
    useLiveClipCounts: Boolean = false,
    liveClipCounts: com.voxmachinaaudio.player.common.SessionClipCounts? = null,
    hereticalTemperedStage: String? = null,
): String {
    // android.os.Build.VERSION.RELEASE / BRAND / MODEL are platform statics
    // that return null when the Android framework is not loaded (e.g. JVM
    // unit tests calling this internal wrapper directly). Defensive coerce
    // to "(unknown)" so the wrapper produces a valid environment in both
    // production (real device values) and unit-test contexts. BuildConfig
    // statics are guaranteed non-null at compile time.
    val env = com.voxmachinaaudio.player.audio.diagnostics.ExportEnvironment(
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE,
        buildType = BuildConfig.BUILD_TYPE,
        androidRelease = android.os.Build.VERSION.RELEASE ?: "(unknown)",
        androidSdkInt = android.os.Build.VERSION.SDK_INT,
        brand = android.os.Build.BRAND ?: "(unknown)",
        model = android.os.Build.MODEL ?: "(unknown)",
    )
    return com.voxmachinaaudio.player.audio.diagnostics.DiagnosticsTextExporter(env)
        .build(diag, postSetCurDelayOverrideMs, hvcSetCurLog, postSetInterfaceDelayOverrideMs, useLiveClipCounts, liveClipCounts, hereticalTemperedStage)
}

/**
 * Read the crash log from cache, if it exists.
 * Returns null if no crash log is available.
 */
private fun readCrashLog(context: android.content.Context): String? {
    return try {
        val crashFile = java.io.File(context.cacheDir, "crash_log.txt")
        if (crashFile.exists() && crashFile.length() > 0) crashFile.readText() else null
    } catch (_: Exception) { null }
}

// ---- Add-to-Playlist with dedup prompt ----

/**
 * Wraps [PlaylistPickerDialog] + [DedupePromptDialog] into a single
 * dispatch surface. Every "Add to Playlist" callsite in [MainActivity]
 * routes through this composable so add-time dedup is enforced
 * uniformly per `library.L1`.
 *
 * Lifecycle:
 *  1. Caller toggles [showFor] non-null with the selected songs.
 *  2. PlaylistPickerDialog presents existing playlists + "create new".
 *  3. On selection, the ViewModel computes overlap; if no overlap, the
 *     songs are persisted directly. Otherwise the prompt fires and the
 *     user picks Skip Duplicates / Add All Anyway / Cancel.
 *  4. Picker is dismissed via [onDismiss] in both branches — but the
 *     wrapper itself stays mounted in the composition tree until any
 *     queued prompt has been decided. The early-return guard is
 *     `showFor == null && prompt == null` — once the async overlap
 *     check sets `prompt`, the composable continues rendering the
 *     [DedupePromptDialog] even after `showFor` has been cleared.
 *     This relies on Compose's `remember`-slot semantics: the parent
 *     unconditionally calls this composable on every recomposition,
 *     so the `mutableStateOf(prompt)` slot survives the early-return
 *     and the async write hits live state.
 *
 * Picker lifecycle hardened.
 */
@Composable
private fun AddToPlaylistPickerWithPrompt(
    showFor: List<Song>?,
    playlists: List<PlaylistRepository.Playlist>,
    viewModel: PlaybackViewModel,
    onDismiss: () -> Unit,
) {
    // Lifecycle invariant: the wrapper must stay
    // mounted until either no prompt is needed OR the user has decided on
    // a queued prompt. Earlier early-return on `showFor == null` torched
    // the wrapper as soon as the parent cleared `songsToAddToPlaylist` in
    // its `onDismiss` callback — which both selection branches invoke
    // synchronously after firing the async `addSongsToPlaylistWithDedupePrompt`.
    // Result: the dedup prompt was effectively unreachable for any add
    // that overlapped existing entries (existing-add stalled silently;
    // create-and-add could ship an empty playlist with no decision shown).
    var prompt by remember {
        mutableStateOf<Pair<PlaybackViewModel.DedupePromptPayload, (PlaybackViewModel.DedupePromptDecision) -> Unit>?>(null)
    }
    if (showFor == null && prompt == null) return
    if (showFor != null) {
        PlaylistPickerDialog(
            playlists = playlists,
            onPlaylistSelected = { playlistId ->
                viewModel.addSongsToPlaylistWithDedupePrompt(
                    playlistId = playlistId,
                    songIds = showFor.map { it.id },
                    onPromptRequired = { payload, onDecision -> prompt = payload to onDecision },
                )
                onDismiss()
            },
            onCreateAndSelect = { newName ->
                viewModel.createPlaylistAndAddSongsWithDedupePrompt(
                    name = newName,
                    songIds = showFor.map { it.id },
                    onPromptRequired = { payload, onDecision -> prompt = payload to onDecision },
                )
                onDismiss()
            },
            onDismiss = onDismiss,
        )
    }

    prompt?.let { (payload, onDecision) ->
        com.voxmachinaaudio.player.ui.components.DedupePromptDialog(
            payload = payload,
            onDecision = { decision ->
                prompt = null
                onDecision(decision)
            },
        )
    }
}


@Composable
private fun PlaylistPickerDialog(
    playlists: List<PlaylistRepository.Playlist>,
    onPlaylistSelected: (String) -> Unit,
    onCreateAndSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var creatingNew by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = {
            VoxDialogTitle(if (creatingNew) "New Playlist" else "Add to Playlist")
        },
        text = {
            if (creatingNew) {
                TextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = {
                        Text("Playlist name", color = LocalTextContrastColors.current.tertiary)
                    },
                    singleLine = true,
                    colors = TextFieldDefaults.colors(
                        focusedTextColor = SoftWhite,
                        unfocusedTextColor = SoftWhite,
                        cursorColor = WarmWhiteAccent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = WarmWhiteAccent,
                        unfocusedIndicatorColor = DimWhite.copy(alpha = 0.3f),
                    ),
                )
            } else {
                Column {
                    playlists.forEach { playlist ->
                        Text(
                            text = playlist.name,
                            color = SoftWhite,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPlaylistSelected(playlist.id) }
                                .padding(vertical = 12.dp, horizontal = 8.dp),
                        )
                    }
                    Text(
                        text = "+ New Playlist",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { creatingNew = true }
                            .padding(vertical = 12.dp, horizontal = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            if (creatingNew) {
                TextButton(
                    onClick = { if (newName.isNotBlank()) onCreateAndSelect(newName.trim()) },
                    enabled = newName.isNotBlank(),
                ) {
                    Text(
                        "Create & Add",
                        color = if (newName.isNotBlank()) WarmWhiteAccent else DimWhite,
                    )
                }
            }
        },
        dismissButton = {
            if (creatingNew) {
                TextButton(onClick = { creatingNew = false; newName = "" }) {
                    Text("Back", color = DimWhite)
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = DimWhite)
                }
            }
        },
    )
}


private fun Song.toPlaybackRequest() = OneFilePlaybackRequest(
    id = id,
    uriString = uri,
    displayName = title,
    artist = artist,
    album = album,
    albumArtUri = albumArtUri,
    mimeType = mimeType,
    scrobbleMetadata = ScrobbleMetadata.fromSong(this),
)

/**
 * Derive the queue scope label from the library sort mode.
 * Grouped sorts (Artist/Album/AlbumArtist/Folder) produce a scope label matching the group.
 * Flat sorts (Title/Date Added) return null — no scope to declare.
 */
private fun libraryScopeLabel(song: Song, sortMode: com.voxmachinaaudio.player.data.SortMode): String? {
    return when (sortMode) {
        com.voxmachinaaudio.player.data.SortMode.ARTIST ->
            if (song.artist == "<unknown>") null else song.artist
        com.voxmachinaaudio.player.data.SortMode.ALBUM ->
            if (song.album == "<unknown>") null else song.album
        com.voxmachinaaudio.player.data.SortMode.ALBUM_ARTIST ->
            song.effectiveAlbumArtist()
        com.voxmachinaaudio.player.data.SortMode.FOLDER ->
            // saf:-prefixed paths are opaque-authority synthetic roots — use the
            // FolderTreeBuilder convention rather than slicing a meaningless tail.
            if (song.folderPath.startsWith("saf:")) "Other Sources"
            else song.folderPath.substringAfterLast('/').ifEmpty { null }
        else -> null
    }
}
