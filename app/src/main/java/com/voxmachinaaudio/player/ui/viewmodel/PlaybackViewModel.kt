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

package com.voxmachinaaudio.player.ui.viewmodel

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkServerRow
import com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.toPlaybackRequest
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.ArtistSummary
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.MusicRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.dedup.CleanupPreview
import com.voxmachinaaudio.player.data.dedup.CleanupPreviewComposer
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.data.enrichment.writeback.SafChildLister
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort
import com.voxmachinaaudio.player.data.m3u.M3uEdges
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer
import com.voxmachinaaudio.player.data.effectiveAlbumArtist
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.coordinator.HardwareState
import com.voxmachinaaudio.player.engine.coordinator.ProfileState
import com.voxmachinaaudio.player.engine.dsp.BlockedReason
import com.voxmachinaaudio.player.engine.dsp.ApplyResult
import com.voxmachinaaudio.player.engine.dsp.DspApplyDecisions
import com.voxmachinaaudio.player.engine.dsp.DspApplyOrchestrator
import com.voxmachinaaudio.player.engine.dsp.DspApplySessionConditions
import com.voxmachinaaudio.player.engine.dsp.DspApplyStage
import com.voxmachinaaudio.player.engine.output.OutputPathState
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.ui.diagnostics.sessionPolicyOf
import com.voxmachinaaudio.player.common.isModulatedDsd
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import com.voxmachinaaudio.player.ui.screens.PlaylistSortMode
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.voxmachinaaudio.player.data.FacetQueryHelper
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.ShelfOrderResult
import com.voxmachinaaudio.player.data.rooted.RootedPickerModel
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import com.voxmachinaaudio.player.data.rooted.RootedScrollStore
import com.voxmachinaaudio.player.data.rooted.RootedScrollViews
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import com.voxmachinaaudio.player.service.PlaybackService
import com.voxmachinaaudio.player.service.diagnosticsWithLaneQueue
import com.voxmachinaaudio.player.service.SleepTimerState
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.common.TransportState
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.heretical.HereticalControllerState
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.ui.screens.TracksUiModel
import com.voxmachinaaudio.player.ui.screens.dsp.ResamplerChartData
import com.voxmachinaaudio.player.ui.screens.dsp.ResamplerChartKey
import com.voxmachinaaudio.player.ui.screens.dsp.buildResamplerChartData
import com.voxmachinaaudio.player.ui.screens.buildLibraryItems
import com.voxmachinaaudio.player.ui.screens.buildLetterIndexMap
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.saf.RootKey
import com.voxmachinaaudio.player.data.saf.SafConstants

/** How long an edit waits to SEE itself in the rule list before it is reported anyway. */
internal const val ROOTED_VISIBILITY_WAIT_MS = 2_000L

/**
 * Production ViewModel for UI screens. Binds to [PlaybackEngine] via service.
 *
 * Diagnostic tier split:
 * - [staticDiagnostics]: source, render, device — recomposes on session open, and the structural
 *   channel also re-emits on a DSP hot-swap (the classification snapshot is republished)
 * - [positionFrames]: dedicated 100ms flow — slider and position labels
 *
 * Library state: reactive [songs] derived from [MusicRepository], [sortMode], [searchQuery].
 * No re-query on sort/search change — only ContentObserver triggers re-query.
 *
 * isPaused (SessionState not in diagnostic surface — charter.§I.1 forbids approximation).
 */
class PlaybackViewModel : ViewModel() {

    private var engine: PlaybackEngine? = null
    private var playbackService: PlaybackService? = null
    private var musicRepository: MusicRepository? = null
    private var librarySyncManager: com.voxmachinaaudio.player.data.LibrarySyncManager? = null

    /**
     * Sanctum UI-event delegate seams. The ViewModel exposes
     * [notifyIntegrityPanelOpened] and [notifyCodexEntryViewed] as thin
     * delegates routing UI-gesture events to
     * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordUiGesture];
     * the UI layer does not depend on any Sanctum writer class directly,
     * and the Verifiable Chain / Codex Machina laurel counters increment
     * via these calls.
     */

    /**
     * Held for the 3-arg [onLibraryRootGranted] overload so the grant-write runs on viewModelScope
     * (survives dialog dismissal). [LibrarySyncManager.reconcileGrants] re-acquires
     * via [AppDatabase.getInstance(ctx)] — both reach the same Room singleton.
     * The dual acquisition path is deliberate; do NOT unify.
     * LSM's path avoids ViewModel coupling for testability.
     */
    private var libraryRootDao: com.voxmachinaaudio.player.data.db.LibraryRootDao? = null

    /**
     * Held for [chartaProvenance] — the Charta-scoped per-track pressing-provenance
     * read. Assigned alongside the other DAO handles
     * in [bindService]. Charta-only: no other consumer should read through this field.
     */
    private var songDao: SongDao? = null

    /**
     * Held for two read paths: (1)
     * [triggerAssay]'s harvest wiring — the assay's
     * completed measurement is written through to the loudness store via
     * [com.voxmachinaaudio.player.data.loudness.scan.AssayHarvest.harvest];
     * (2) [measuredSourceProvenance]'s Charta witness read.
     * Assigned alongside [songDao] in [bindService].
     */
    private var loudnessMeasurementDaoForHarvest: com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao? = null

    /**
     * Test-seam abstraction around [android.os.storage.StorageManager.getStorageVolumes].
     * Set during [bindService] alongside other manually-injected dependencies.
     *
     * Consumed by [onLibraryRootGranted] for grant-time UUID resolution. Null until
     * [bindService] fires; UUID resolution is skipped gracefully when null (no crash, volumeUuid
     * stays null for that grant).
     */
    @VisibleForTesting
    internal var storageVolumeProvider: com.voxmachinaaudio.player.data.saf.StorageVolumeProvider? = null

    /**
     * IO dispatcher for [onLibraryRootGranted]'s DAO-write coroutine. Defaults to
     * [Dispatchers.IO] in production; tests override via [bindLibraryRootDepsForTest]
     * to supply a [kotlinx.coroutines.test.TestCoroutineDispatcher]-compatible
     * dispatcher, ensuring the coroutine body runs on the test scheduler and
     * [kotlinx.coroutines.test.advanceUntilIdle] drains it deterministically.
     *
     * Without this override, `viewModelScope.launch(Dispatchers.IO)` escapes the
     * test scheduler — the real IO thread pool may execute across test boundaries,
     * causing non-deterministic pass/fail depending on test ordering.
     */
    @VisibleForTesting
    internal var grantIoDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    // Static diagnostic tier — recomposes on session open only

    data class StaticDiagnostics(
        val source: SourceMetadata? = null,
        val render: RenderTruth? = null,
        val outputPath: OutputPathState? = null,
        val device: com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics? = null,
        val resamplerConfig: com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration? = null,
        val eq: com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics? = null,
        /** Live EQ session state — updates mid-session on EQ toggle. */
        val eqStatus: com.voxmachinaaudio.player.audio.diagnostics.EqStatus =
            com.voxmachinaaudio.player.audio.diagnostics.EqStatus.ABSENT,
        /**
         * Network transcode-witness verdict. Set once at session open from
         * `PlaybackDiagnostics.workflow.networkDescriptor.transcodingVerdict` and unchanged for
         * the life of the session (mirrors [source]/[render] — cleared to null alongside them at
         * transition, per [OneFilePlaybackOrchestrator.preparedNetworkDescriptor]). Null for
         * local-file sessions — that nullity IS the network-vs-local visibility gate for the
         * SOURCE → DECODE peek row in [com.voxmachinaaudio.player.ui.components.RenderPipelineCard].
         */
        val networkTranscodingVerdict: com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict? = null,
        /**
         * Track identity anchor for [distinctUntilChanged] discrimination.
         *
         * Two consecutive tracks with identical source format (codec/rate/bitDepth —
         * common within a single-format album) produce structurally equal
         * [source] and [render] fields. Without this field, [distinctUntilChanged]
         * would suppress the second emission, leaving the pipeline card with stale
         * or null source data (card hides per `source == null && render == null` guard).
         *
         * Populated from `PlaybackDiagnostics.queue?.currentTrack?.uriString`.
         * Null before the first queue snapshot arrives (pre-session window).
         */
        val trackUri: String? = null,
        /**
         * The engine's classification snapshot's structural truth (`PlaybackEngine.classificationInputFlow`), the channel
         * [sessionPolicy] reads the build's own policy from. Null when no snapshot exists (a DSD session, or none playing).
         * Held raw and keyed to [render] at read time by [sessionPolicyOf], so a snapshot left by a previous session
         * can never name this one.
         */
        val structural: com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth? = null,
    ) {
        /**
         * The policy the PLAYING session was built under (the session lock base): null with no
         * render. The ONE derivation every lockout host, the creed discriminator and the Annex's reel read. Derived on each
         * read, never latched.
         */
        val sessionPolicy: FidelityPolicy?
            get() = sessionPolicyOf(render, device, structural)

        /**
         * True while the SESSION's policy is the `MODULATED_DSD` creed:
         * the session lock base ([sessionPolicy]), narrowed to the creed.
         * The ONE derivation of the lockouts' voice - [processorLockedByCreed] and [deriveSessionConditions]
         * both read it. A COPY discriminator only; the lockouts themselves read `refusesProcessorChain`.
         */
        val sessionLockedByCreed: Boolean
            get() = sessionPolicy?.isModulatedDsd() == true
    }

    private val _staticDiagnostics = MutableStateFlow(StaticDiagnostics())
    val staticDiagnostics: StateFlow<StaticDiagnostics> = _staticDiagnostics.asStateFlow()

    /**
     * True while the SESSION's policy is the `MODULATED_DSD` creed:
     * the same session-static lock base as the lockout hosts' `isBitPerfect`
     * ([StaticDiagnostics.sessionPolicy]), narrowed to the creed. A COPY discriminator only -
     * the lockouts themselves read `refusesProcessorChain`; this selects the words they speak (the
     * creed's, never Bit Perfect's). Distinct-until-changed, so collecting it at the composition root
     * recomposes only when the lock holder flips, not on every track change.
     */
    val processorLockedByCreed: StateFlow<Boolean> = _staticDiagnostics
        .map { it.sessionLockedByCreed }
        .distinctUntilChanged()
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, false)

    /**
     * Mirrors [LibrarySyncManager.syncCompletedAtLeastOnce]. Emits false until
     * the first library sync completes, then stays true. Consumed by
     * LibraryScreen to gate its empty-state body text.
     */
    private val _libraryScanCompleted = MutableStateFlow(false)
    val libraryScanCompleted: StateFlow<Boolean> = _libraryScanCompleted.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _deviceName = MutableStateFlow<String?>(null)
    val deviceName: StateFlow<String?> = _deviceName.asStateFlow()

    private val _dacReadyEvent = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val dacReadyEvent: SharedFlow<Unit> = _dacReadyEvent.asSharedFlow()

    /**
     * Non-null while the toast that explains the
     * creed's consumption (the stored policy was rewritten to Bit Perfect because the witnessed DAC could not
     * carry it) is still owed; the value is the CAUSE the witness saw at the consume instant. A mirror of the
     * PERSISTED notice ([PlaybackStateStore.creedConsumedNotice]) - the notice is as durable as the rewrite it
     * explains, so it survives ViewModel, Activity and process death. The Activity shows the sentence for this cause at RESUMED and then calls
     * [acknowledgeCreedConsumedNotice].
     */
    private val _creedConsumedNotice = MutableStateFlow<com.voxmachinaaudio.player.common.CreedConsumedCause?>(null)
    val creedConsumedNotice: StateFlow<com.voxmachinaaudio.player.common.CreedConsumedCause?> = _creedConsumedNotice.asStateFlow()

    /**
     * The cause just acknowledged, until the store reports a different head cause or none (masks a stale report of
     * it in between). A cause, not a flag: the notice is a SET of causes, and the next cause owed must still show.
     */
    private var creedConsumedNoticeAcknowledged: com.voxmachinaaudio.player.common.CreedConsumedCause? = null

    // Populated by bindNetworkCoordinator; empty until the coordinator delivers
    // its first reconciled list. Lives in viewModelScope so the collector is
    // cancelled on VM teardown; the Application-scoped coordinator keeps producing
    // and the next VM recreation re-subscribes via bindNetworkCoordinator.

    /**
     * Tracks the active collector launched by [bindNetworkCoordinator] so re-binds
     * cancel the prior collector before launching a new one (idempotence guard —
     * prevents coroutine accumulation under recomposition).
     */
    @Volatile private var networkBindJob: Job? = null

    // Held as the protocol-agnostic LibrarySource
    // seam (serverId/friendlyName/browseTracks) — this ViewModel and its UI
    // consumers never touch NetworkLibrarySource's DLNA-specific controlUrl/
    // scope, so they hold the interface, not the concrete class. The producer
    // (NetworkSourceCoordinator) still emits concrete NetworkLibrarySource
    // instances; List<NetworkLibrarySource> assigns into List<LibrarySource>
    // covariantly — a PURE type-surface narrowing, zero behaviour change.
    private val _networkSources = MutableStateFlow<List<LibrarySource>>(emptyList())

    /**
     * Live list of [LibrarySource] instances for currently-discovered servers
     * (UPnP today; any other protocol populates the same list via
     * the same interface). Empty until [bindNetworkCoordinator] is called.
     *
     * **Update scope:** discovery
     * events flow only while a `NetworkBrowseSession` is held — by a UI consumer
     * (Streaming sub-tab / ContentDirectoryBrowse route) or by `PlaybackService`'s
     * network-playback hold (active whenever a network-sourced engine session is live).
     * Outside those spans the list holds the coordinator's last-known state; servers
     * that depart while no session is held are removed on the next session start via
     * the discovery manager's wall-clock deadline prune, not live.
     */
    val networkSources: StateFlow<List<LibrarySource>> = _networkSources.asStateFlow()

    // The row-level aggregation view, carrying
    // the tri-state availability axis + dual-mouth disambiguation signal the
    // Streaming sub-tab's functional-floor rendering needs. [_networkSources] above
    // stays the plain LibrarySource projection ([NetworkServerRow.source]) so every
    // existing consumer (tap-routing, departure detection) is untouched — this is a
    // purely additive surface.
    private val _networkServerRows = MutableStateFlow<List<NetworkServerRow>>(emptyList())

    /** Live [NetworkServerRow] list — DLNA-discovered + enrolled native-tongue
     *  servers, reconciled by [NetworkSourceCoordinator.serverRows]. Empty until
     *  [bindNetworkCoordinator] is called (same lifecycle as [networkSources]). */
    val networkServerRows: StateFlow<List<NetworkServerRow>> = _networkServerRows.asStateFlow()

    // Transcoded network streams are refused absolutely at stream-open with a typed
    // ProbeFailureReason.TranscodingRejected; the tap path always proceeds to playback
    // (there is no pending Wide-tier opt-in state).


    /**
     * The server UUID currently being browsed in the Streaming sub-tab, or `null` when
     * the user is at the server-selection root.
     *
     * Survives tab switches because it lives in the ViewModel rather than as local
     * Compose state. Cleared when the browsed server departs (SSDP byebye / expiry) via
     * the [_networkSources] collector in [bindNetworkCoordinator].
     */
    private val _currentNetworkServerId = MutableStateFlow<String?>(null)
    val currentNetworkServerId: StateFlow<String?> = _currentNetworkServerId.asStateFlow()

    /**
     * Ordered breadcrumb stack of the container hierarchy being browsed.
     *
     * Holds CHILDREN ONLY — the root container is never pushed here (see
     * [pushNetworkContainer], the sole appender, called only when the user drills
     * into a container from `ContentDirectoryBrowseScreen`'s `ContainerRow`, never
     * at the root itself). So index 0 here is the FIRST DRILLED CHILD, not the
     * root. `ContentDirectoryBrowseScreen` prepends its own local-only synthetic
     * root ahead of this stack when seeding its composition-local breadcrumb
     * ([buildBreadcrumbSeed][com.voxmachinaaudio.player.ui.screens.buildBreadcrumbSeed]), so the
     * FULL displayed trail is `[root] + this list`, not this list alone. Empty
     * when at the server-selection root (i.e. when [currentNetworkServerId] is
     * `null`) or when the user has drilled no deeper than the server's own root
     * container.
     */
    private val _currentNetworkContainerStack = MutableStateFlow<List<NetworkContainerCrumb>>(emptyList())
    val currentNetworkContainerStack: StateFlow<List<NetworkContainerCrumb>> =
        _currentNetworkContainerStack.asStateFlow()

    /**
     * Push a container onto the navigation stack.
     *
     * @param serverId The server UUID owning this container.
     * @param containerId The ContentDirectory container ID being drilled into.
     * @param displayName Human-readable label for breadcrumb display.
     */
    fun pushNetworkContainer(serverId: String, containerId: String, displayName: String) {
        _currentNetworkServerId.value = serverId
        _currentNetworkContainerStack.value =
            _currentNetworkContainerStack.value + NetworkContainerCrumb(containerId, displayName)
    }

    /**
     * Pop the top container from the navigation stack.
     *
     * If the stack becomes empty after the pop, [currentNetworkServerId] remains set —
     * the user is at the server root, not the server-selection list. Call [clearNetworkNavigation]
     * to return to the server-selection root.
     */
    fun popNetworkContainer() {
        val stack = _currentNetworkContainerStack.value
        if (stack.isNotEmpty()) {
            _currentNetworkContainerStack.value = stack.dropLast(1)
        }
    }

    /**
     * Clear all network navigation state, returning to the server-selection root.
     *
     * Called when the user back-navigates past the root container, or when the browsed
     * server departs the network.
     */
    fun clearNetworkNavigation() {
        _currentNetworkServerId.value = null
        _currentNetworkContainerStack.value = emptyList()
        _heldNetworkView.value = null
    }

    /**
     * The view the current server browse opened under, held beside
     * [currentNetworkContainerStack] so a restore after a tab switch rebuilds
     * its breadcrumb under the same root. `null` before a browse has resolved
     * its view, and again after [clearNetworkNavigation].
     */
    private val _heldNetworkView = MutableStateFlow<LibraryViewMode?>(null)
    val heldNetworkView: StateFlow<LibraryViewMode?> = _heldNetworkView.asStateFlow()

    /**
     * Record the view the current browse resolved on entry. The held children belong to the
     * view they were held under, so holding a different view than the one already held
     * (the held one is no longer live) drops them; the standing choice is not rewritten.
     */
    fun holdNetworkView(mode: LibraryViewMode) {
        val held = _heldNetworkView.value
        if (held != null && held != mode) _currentNetworkContainerStack.value = emptyList()
        _heldNetworkView.value = mode
    }

    /**
     * The user picked [mode] in the current server browse: persist it as the
     * standing choice, hold it, and drop the held children (they belong to the
     * previous view's root).
     */
    fun chooseNetworkView(mode: LibraryViewMode) {
        setNetworkBrowseViewMode(mode)
        _heldNetworkView.value = mode
        _currentNetworkContainerStack.value = emptyList()
    }

    /**
     * The one app-wide view a server browse opens on, persisted beside the
     * local [libraryViewMode]. Defaults to [LibraryViewMode.ALBUMS].
     */
    private val _networkBrowseViewMode = MutableStateFlow(LibraryViewMode.ALBUMS)
    val networkBrowseViewMode: StateFlow<LibraryViewMode> = _networkBrowseViewMode.asStateFlow()

    private val _networkBrowseViewModeRestored = MutableStateFlow(false)

    /**
     * True once the persisted [networkBrowseViewMode] has been read into this ViewModel. A
     * server browse is composed only after that, so a browse restored after process death
     * never resolves its view from the default instead of the saved choice.
     */
    val networkBrowseViewModeRestored: StateFlow<Boolean> = _networkBrowseViewModeRestored.asStateFlow()

    /** Set the standing network-browse view; the store write follows the flow. */
    fun setNetworkBrowseViewMode(mode: LibraryViewMode) {
        _networkBrowseViewMode.value = mode
    }

    /**
     * The user's standing network-browse sort preference.
     *
     * VM-hoisted the IDENTICAL way [currentNetworkContainerStack] is
     * hoisted, for the identical reason: [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseScreen]
     * is disposed when a track tap navigates to Now Playing (the sibling
     * [androidx.compose.runtime.DisposableEffect]/`onDispose` at this
     * ViewModel's `ContentDirectoryBrowse` NavHost composable proves the
     * disposal), so a bare composition-scoped `remember` is silently lost
     * on the screen's highest-traffic path. This value is a session-global
     * standing preference — like local's `folderSortMode` — and is never
     * reset per-container; the screen's own `effectiveSort` derivation
     * remains the per-container honesty gate.
     */
    private val _currentNetworkBrowseSortMode = MutableStateFlow(BrowseSort.ServerDefault)
    val currentNetworkBrowseSortMode: StateFlow<BrowseSort> = _currentNetworkBrowseSortMode.asStateFlow()

    /**
     * Set the standing network-browse sort preference. Called from the
     * sort dropdown's `onClick` in [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseScreen]
     * — see [currentNetworkBrowseSortMode] KDoc.
     */
    fun setNetworkBrowseSortMode(mode: BrowseSort) {
        _currentNetworkBrowseSortMode.value = mode
    }

    private val _currentNetworkFolderSortMode = MutableStateFlow(BrowseSort.TITLE)

    /**
     * The sort the listener last chose in a network folder listing, held apart from
     * [currentNetworkBrowseSortMode] as local's folder sort is held apart from its library sort.
     * Title until chosen, kept for the session.
     */
    val currentNetworkFolderSortMode: StateFlow<BrowseSort> = _currentNetworkFolderSortMode.asStateFlow()

    /** Sets [currentNetworkFolderSortMode]. */
    fun setNetworkFolderSortMode(mode: BrowseSort) {
        _currentNetworkFolderSortMode.value = mode
    }

    /**
     * The playlist sort chip the listener last tapped on any playlist's page, or null while they have never
     * chosen one. Held here, on the activity-scoped view-model, so every playlist page
     * and every visit reads the same value. Seeded once by [seedPlaylistSortMode] from the activity root; an
     * unseeded view-model holds null, so pages open on their own default.
     */
    private val _playlistSortMode = MutableStateFlow<PlaylistSortMode?>(null)
    val playlistSortMode: StateFlow<PlaylistSortMode?> = _playlistSortMode.asStateFlow()
    private var playlistSortStore: com.voxmachinaaudio.player.persistence.PlaybackStateStore? = null

    /**
     * Reads the stored chip once, synchronously (an unknown name is "never chosen"), and keeps [store] for
     * [setPlaylistSortMode]'s writes. A second call changes nothing, so it can never overwrite a tap.
     */
    fun seedPlaylistSortMode(store: com.voxmachinaaudio.player.persistence.PlaybackStateStore) {
        if (playlistSortStore != null) return
        playlistSortStore = store
        _playlistSortMode.value = com.voxmachinaaudio.player.ui.screens.parsePlaylistSortMode(
            kotlinx.coroutines.runBlocking { store.playlistDetailSortMode.first() },
        )
    }

    /**
     * Remember the chip the listener tapped: the holder changes at once, and the write is launched in this
     * view-model's scope so it is not lost when the page leaves. A tap equal to the held value returns without
     * touching the holder or writing. Called only from the playlist pages' chip taps.
     */
    fun setPlaylistSortMode(mode: PlaylistSortMode) {
        if (_playlistSortMode.value == mode) return
        _playlistSortMode.value = mode
        val store = playlistSortStore ?: return
        viewModelScope.launch { store.setPlaylistDetailSortMode(mode.name) }
    }

    /** Last-known output rate. Seeded from engine at bind, kept current by diagnostics. */
    private val _lastKnownOutputRateHz = MutableStateFlow(48000)
    val lastKnownOutputRateHz: StateFlow<Int> = _lastKnownOutputRateHz.asStateFlow()

    // Position — 100ms always, never throttled

    private val _positionFrames = MutableStateFlow(0L)
    val positionFrames: StateFlow<Long> = _positionFrames.asStateFlow()

    private val _targetFrames = MutableStateFlow(0L)
    val targetFrames: StateFlow<Long> = _targetFrames.asStateFlow()

    /** Position in milliseconds — rate-independent. Derived from output-domain frames. */
    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    /** Duration in milliseconds — rate-independent. Derived from output-domain frames. */
    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    /** Seek disabled for DSD sessions (DoP, DSD Native, sovereign decimator). */
    private val _seekEnabled = MutableStateFlow(true)
    val seekEnabled: StateFlow<Boolean> = _seekEnabled.asStateFlow()


    private val _queueSnapshot = MutableStateFlow<QueueSnapshot?>(null)
    val queueSnapshot: StateFlow<QueueSnapshot?> = _queueSnapshot.asStateFlow()

    /** Current playing URI — derived from queue snapshot, emits only on track change.
     *  All library-layer routes (Library, Playlist detail, Artist detail, Album detail)
     *  observe this instead of the full queueSnapshot to avoid recomposition churn
     *  from high-frequency snapshot updates during playback. */
    val currentPlayingUri: StateFlow<String?> = _queueSnapshot
        .map { it?.currentTrack?.uriString }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** UI-level queue scope label. Present when playing from a group context
     *  (folder, artist, album, playlist). Null for ungrouped full-library playback.
     *  Purely presentational — engine never sees this. */
    private val _queueScopeLabel = MutableStateFlow<String?>(null)
    val queueScopeLabel: StateFlow<String?> = _queueScopeLabel.asStateFlow()


    private val _isSessionActive = MutableStateFlow(false)
    /** True when a session exists (playing or paused). charter.§I.1: named for truth. */
    val isSessionActive: StateFlow<Boolean> = _isSessionActive.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()


    /**
     * Reflects whether the engine is currently holding a play vow — i.e., the user pressed
     * play during a known-transient gate (USB profile scan incomplete) and the engine is
     * awaiting scan completion to discharge the press. Collected from [PlaybackEngine.vowHeld]
     * in [bindService] and republished with the prevailing [SharingStarted.WhileSubscribed]
     * pattern.
     *
     * Drives the [com.voxmachinaaudio.player.ui.screens.HeldVowGlow] composable on the
     * now-playing screen's play button. Clears within TTL (8s) if not discharged.
     */
    private val _vowHeld = MutableStateFlow(false)
    val vowHeld: StateFlow<Boolean> = _vowHeld
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // Engine error surface (charter.§I.1: truth — engine errors must reach the UI)

    private val _errors = MutableStateFlow<List<com.voxmachinaaudio.player.engine.EngineError>>(emptyList())
    /** Queued error/notification messages. Newest first. Individually dismissible by id. */
    val errors: StateFlow<List<com.voxmachinaaudio.player.engine.EngineError>> = _errors.asStateFlow()

    /**
     * Dismiss an error by unique id.
     *
     * Forked dismiss path. For engine-origin errors the existing
     * [engine?.dismissError(id)] path applies (coordinator removes the error; the
     * diagnostics collector replaces [_errors] with the updated list on the next emission).
     * For heretical-origin errors (H-prefix codes appended directly to [_errors] by the
     * hereticalErrorFlow collector), the engine has no record — they must be removed from
     * [_errors] here directly. A dismissed heretical error must not re-appear on
     * screen re-entry (StateFlow latches; filterNot ensures it is gone from the snapshot).
     */
    fun dismissError(id: Long) {
        engine?.dismissError(id)
        // Remove heretical-origin errors (H-prefix) directly from _errors — the engine
        // coordinator never recorded them, so engine.dismissError() is a no-op for them.
        _errors.update { current -> current.filterNot { e -> e.id == id } }
    }

    /**
     * Single-latest typed engine error. Derived from the coordinator errors collector
     * in [bindEngine] (newest first). Non-null when the most recent coordinator error
     * carries a typed reason or any other engine error; null when the error queue is empty.
     *
     * Consumers render the typed copy via
     * [com.voxmachinaaudio.player.engine.workflow.userVisibleCopy] on
     * [EngineError.typedReason] for network probe errors, or fall back to [EngineError.summary]
     * for non-typed errors.
     *
     * Note: heretical-origin errors appended by the
     * hereticalErrorFlow collector do NOT update this flow — it tracks the engine
     * coordinator error surface only.
     */
    private val _engineError = MutableStateFlow<EngineError?>(null)
    val engineError: StateFlow<EngineError?> = _engineError.asStateFlow()

    /**
     * UUID of the server currently playing in the active engine session.
     *
     * Derived from the active session's [OneFilePlaybackRequest.sourceServerId] via
     * [playbackDiagnostics]. Null when no session is active or the track is from local
     * storage (sourceServerId is null for local tracks).
     *
     * Distinct from [currentNetworkServerId] (browse-navigation server). This distinction
     * lets [_serverDepartedEvent] fire only when the **playing** server
     * departs — not when only the **browsed** server departs.
     */
    private val _activeSessionServerId = MutableStateFlow<String?>(null)
    val activeSessionServerId: StateFlow<String?> = _activeSessionServerId.asStateFlow()

    /**
     * Server friendly-name departure event for the **playing** server.
     *
     * Emits the [LibrarySource.friendlyName] of the active playback server when
     * that server is no longer present in [NetworkSourceCoordinator.networkSources].
     * CONSUMPTION: the flow currently
     * goes unconsumed on NowPlayingScreen (see its recording comment there);
     * departure surfaces through the standard error-bubble pipeline instead.
     *
     * **Detection scope:** byebye/expiry events reach the
     * coordinator only while the SSDP receive loop is alive — i.e. while some
     * `NetworkBrowseSession` consumer holds a session. During network playback that
     * is guaranteed: `PlaybackService` holds a browse session for the span of any
     * network-sourced engine session (see `NetworkPlaybackSessionGuard`), so this
     * event CAN fire while playing regardless of which screen is visible. When
     * nothing is playing and no Streaming UI surface is open, no loop runs and no
     * departure is observed live (nothing is playing, so there is no playing-server
     * departure to report). Additionally this ViewModel's collector lives in
     * `viewModelScope` — an emission during the brief window of VM recreation is
     * dropped with the collector.
     *
     * replay = 0: event is consumed once and not re-emitted to late subscribers.
     */
    private val _serverDepartedEvent = MutableSharedFlow<String>(replay = 0)
    val serverDepartedEvent: SharedFlow<String> = _serverDepartedEvent.asSharedFlow()

    // Fidelity policy (inter-session, Law I.2 + T4)

    private val _fidelityPolicy = MutableStateFlow(FidelityPolicy.SOURCE_MATCHING)
    val fidelityPolicy: StateFlow<FidelityPolicy> = _fidelityPolicy.asStateFlow()

    /**
     * Single merged PipelineDiagnostics flow for UI pipeline-type branching.
     * Routes to [HereticalDiagnostics] when HERETICAL, [PlaybackDiagnostics]
     * otherwise. Sentinel initial value is an empty [PlaybackDiagnostics]; real value arrives
     * on first collect from [bindService]. Exhaustiveness enforced by
     * [PipelineDiagnosticsExhaustivenessTest].
     */
    private val _pipelineDiagnostics = MutableStateFlow<PipelineDiagnostics>(
        PlaybackDiagnostics()
    )
    /** Single merged flow for UI pipeline-type branching. */
    val pipelineDiagnosticsFlow: StateFlow<PipelineDiagnostics> =
        _pipelineDiagnostics.asStateFlow()


    /**
     * True while a session start attempt is in flight and the session has not yet
     * gone active — the tap→sound window.
     *
     * Derived, never independently latched (no parallel state machine, `diag.P3`):
     *   [PlaybackDiagnostics.sessionStartPhase] == STARTING (published
     *   tap-synchronously at `QueueEventBridge.executeQueueStartTrack` dispatch)
     *   AND NOT [isSessionActive] (TransportState Playing/Paused).
     *
     * The engine resolves STARTING on session assembly, on every
     * `QueueEvent.SessionTerminated`, and on stop — so this flow cannot latch
     * true across a failed or abandoned start.
     *
     * Drives the transport surface's starting affordance (the play button keeps
     * PlayArrow but glows) and the skip-affordance dim on
     * the now-playing screen. Under HERETICAL the merged flow emits
     * [HereticalDiagnostics] → the cast yields null → false (heretical starts are
     * mixer-mediated and near-instant; no affordance needed).
     */
    val isSessionStarting: StateFlow<Boolean> = combine(
        _pipelineDiagnostics, _isSessionActive,
    ) { diag, active ->
        (diag as? PlaybackDiagnostics)?.sessionStartPhase ==
            com.voxmachinaaudio.player.audio.diagnostics.SessionStartPhase.STARTING &&
            !active
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * True while the active session's producer is starved mid-play — zero frames
     * from the decode ring, position frozen, silence (or reservoir tail) on the
     * wire. The mid-stream stall window a network hiccup opens.
     *
     * Derived, never independently latched (no parallel state machine, `diag.P3`):
     *   [PlaybackDiagnostics.streamStallPhase] == STALLED, published from the
     *   pacing loop's starvation edge (`PacedStreamingSession.onStreamStallChanged`
     *   → `EngineDiagnosticsPublisher.markStreamStalled`/`clearStreamStalled`).
     *
     * The engine clears STALLED on every recovery, every starvation-debt reset
     * (seek / pause-resume / drain-swap), Phase-1 emission exit, session
     * teardown, and unconditionally in the session's terminal `finally` — this
     * flow cannot latch true past the session that reported it. No
     * [isSessionActive] gate: a stall is by definition mid-session, and the
     * teardown clears make the gate redundant.
     *
     * Drives the transport surface's fourth glow driver
     * (`vowHeld || sessionStarting || seekSettling || streamStalled`) for
     * causally-disjoint working states. No spinner,
     * no text. Under HERETICAL the merged flow emits `HereticalDiagnostics` →
     * the cast yields null → false (heretical sessions have no paced ring).
     */
    val isStreamStalled: StateFlow<Boolean> = _pipelineDiagnostics.map { diag ->
        (diag as? PlaybackDiagnostics)?.streamStallPhase ==
            com.voxmachinaaudio.player.audio.diagnostics.StreamStallPhase.STALLED
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * True while the active network stream has been discovered NOT to honor HTTP
     * Range requests (server answered a ranged GET with 200) — the regime in which
     * a seek cannot be served by re-positioning and the position readout may freeze
     * while the stream re-covers ground.
     *
     * Mirror of [PlaybackDiagnostics.workflow]`.networkRangeUnsupportedLive`
     * (`OneFilePlaybackSnapshot` — re-captured live on every workflow
     * snapshot publish). False for local sessions and network sessions whose
     * server honors Range (the field is null in both of those cases).
     *
     * UI half of range-unsupported seek handling: the now-playing
     * screen uses this to hold the starting-glow grammar over the transport while
     * a seek settles on such a stream (the mechanical skip-read/refuse fix lives in
     * StreamHandleBridge).
     */
    val networkRangeUnsupported: StateFlow<Boolean> = _pipelineDiagnostics
        .map { diag ->
            (diag as? PlaybackDiagnostics)?.workflow?.networkRangeUnsupportedLive == true
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** User's chosen policy before a bit-perfect override. Null when no override active. */
    private var _policyBeforeBitPerfectOverride: FidelityPolicy? = null

    private val _policyChangeEnabled = MutableStateFlow(true)
    /**
     * False when any of three transit locks is active — prevents fidelity policy changes
     * from invalidating a pipeline that is already being built or transitioning. Law T4.
     *
     * Formula: `!isPrewarmActive && !flipInProgress && (hereticalState != Preparing)`
     *
     * - **prewarm**: the next-track USB pipeline is being pre-built ([PlaybackEngine.isPrewarmActive],
     *   prewarm-only under every policy: the window ends when the swap is consumed, so an armed swap
     *   and a pending boundary are not locked). The Wide output picker follows this same lock; an edit
     *   outside it is deferred by the structural latch to the next boundary (which adopts the live pair).
     * - **bigFlip**: a USB↔Heretical route flip is in progress ([PlaybackService.flipInProgress]).
     * - **heretical Preparing**: the heretical session is being constructed
     *   ([HereticalControllerState.Preparing] — the window from `play()` invocation until
     *   the pacing loop's first write). Derived live from [PlaybackService.hereticalControllerState].
     *
     * When [playbackService] is null (service not yet bound — unreachable in the shipped bind
     * sequence, since engine init runs inside `bindService`), falls back to prewarm-only gating.
     */
    val policyChangeEnabled: StateFlow<Boolean> = _policyChangeEnabled.asStateFlow()

    private val _queueReorderEnabled = MutableStateFlow(true)
    /**
     * False during the prewarm window ([PlaybackEngine.isPrewarmActive] == true).
     *
     * Prevents a queue reorder from occurring while the next-track pipeline is being
     * built, which would leave a stale prewarm playing the wrong track. Mirrors [policyChangeEnabled] exactly — same source ([isPrewarmActive]),
     * same inversion, same UI-disable pattern.
     *
     * The model ([QueueManager.moveDisplayEntry]) and coordinator handler carry NO
     * prewarm guard — the gate is UI-only.
     */
    val queueReorderEnabled: StateFlow<Boolean> = _queueReorderEnabled.asStateFlow()

    /**
     * False while session adoption is mid-flight — gates all DSP mutation controls
     * (EQ, Convolver, Crossfeed, Resampler, AuditoryComp toggles + Apply buttons).
     *
     * `arch.DSP.1` — DSP config binds at session-construction; stages may only apply
     * mutations via their declared live-apply path, and during construction there is no
     * coherent session for a hot-swap to land on — so the gate DEFERS (DROPs) mutations,
     * it does not forbid them categorically. DSP hot-swaps are themselves lawful
     * (`arch.DSP.2`; e.g. Convolver mid-session IR hot-swap); they simply have no valid
     * target during the adoption window.
     * `diag.T1(b)` — DSP configuration (EQ, Convolver, Resampler, Crossfeed) is dynamic
     * state governed by this clause; it is NOT §I.2 policy.
     *
     * Driven by [PlaybackEngine.sessionAdopting] — a genuine raise/clear SPAN for the
     * [setActiveSession]→[adoptSessionProcessors] window. No pre-existing live predicate
     * covers this window ([isPrewarmActive] is already false before [executeCreateSession]
     * runs), so the dedicated signal is not a latch-and-fence regression against
     * derive-from-live-truth doctrine.
     *
     * The grey lasts exactly as long as session adoption is in flight — typically ~2 s on
     * a track change with an already-open USB DAC, longer on a cold-start that renegotiates
     * the DAC descriptor. No timer drives this: the signal is raised at the top of the
     * session-creation IO try-body (before [setActiveSession]) and cleared in the
     * enclosing `finally` block (after [adoptSessionProcessors] fully returns), so it
     * cannot remain stuck regardless of success or abort — any exception or early-exit also
     * reaches the `finally`.
     */
    private val _dspMutationEnabled = MutableStateFlow(true)
    val dspMutationEnabled: StateFlow<Boolean> = _dspMutationEnabled.asStateFlow()


    private val _autoPlayOnConnect = MutableStateFlow(false)
    val autoPlayOnConnect: StateFlow<Boolean> = _autoPlayOnConnect.asStateFlow()

    private val _keepScreenOn = MutableStateFlow(false)
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn.asStateFlow()

    // The live thread on the player's seekbar (Settings > Display), on by default (the store's fallback when nothing is
    // stored). This seed is the value before the store has loaded and stays off, so a listener who switched it off never
    // sees the band flash on at launch.
    private val _playerVisualizer = MutableStateFlow(false)
    val playerVisualizer: StateFlow<Boolean> = _playerVisualizer.asStateFlow()


    private val _digitalVolumeEnabled = MutableStateFlow(false)
    val digitalVolumeEnabled: StateFlow<Boolean> = _digitalVolumeEnabled.asStateFlow()

    private val _digitalVolumeLevel = MutableStateFlow(66)
    val digitalVolumeLevel: StateFlow<Int> = _digitalVolumeLevel.asStateFlow()

    // ReplayGain policy: two independent StateFlows — on/off and mode. Mode persists across
    // disable/re-enable cycles. Setters follow the setDigitalVolumeEnabled
    // shape: pure viewModelScope.launch { stateStore?.setX(it) }, no engine
    // calls.

    private val _replayGainEnabled = MutableStateFlow(false)
    val replayGainEnabled: StateFlow<Boolean> = _replayGainEnabled.asStateFlow()

    private val _replayGainMode = MutableStateFlow(ReplayGainMode.TRACK)
    val replayGainMode: StateFlow<ReplayGainMode> = _replayGainMode.asStateFlow()

    // Channel balance: per-channel attenuation in dB. Range: -24.0 to 0.0. Filed under the
    // existing DVC contained heresy: when either trim is engaged
    // (|value| > 0.05 dB), the badge becomes LP_ATT.

    private val _channelBalanceLeftDb = MutableStateFlow(0f)
    val channelBalanceLeftDb: StateFlow<Float> = _channelBalanceLeftDb.asStateFlow()

    private val _channelBalanceRightDb = MutableStateFlow(0f)
    val channelBalanceRightDb: StateFlow<Float> = _channelBalanceRightDb.asStateFlow()


    private val _bpStreakCurrent = MutableStateFlow(0)

    /**
     * Current BP-completion streak that drives the Kindled Cog color
     * interpolation on NowPlaying's TransportControls.
     *
     * Live source: [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.bpStreakCurrentFlow].
     * A [bindService]-scoped collector forwards values into [_bpStreakCurrent]
     * so the ViewModel-side StateFlow continues to be the consumer-facing
     * publisher; the writer's flow is the canonical truth.
     */
    val bpStreakCurrent: StateFlow<Int> = _bpStreakCurrent.asStateFlow()


    /**
     * Called from the pipeline-open sites in NowPlayingScreen.kt — each routes through
     * `openOverlay(Overlay.PIPELINE)`, so
     * the Verifiable Chain laurel counter increments when the listener opens the
     * INTEGRITY pipeline panel. Forwards to
     * `sanctumWriter.recordUiGesture("integrity_open")` for the Sanctum
     * `axis='ui_gesture'` event row.
     */
    fun notifyIntegrityPanelOpened() {
        sanctumWriter?.recordUiGesture("integrity_open")
    }

    /**
     * Called from CodexScreen.kt when the listener expands a collapsible Codex entry
     * (tap on a [CodexEntryCollapsible] header) so the Codex Machina laurel
     * counter increments. Forwards to
     * `sanctumWriter.recordUiGesture("codex_view")` for the Sanctum
     * `axis='ui_gesture'` event row.
     */
    fun notifyCodexEntryViewed(@Suppress("UNUSED_PARAMETER") entryId: String = "") {
        // entryId is currently informational only — the DAO query
        // (countUiGesture('codex_view')) increments on any expansion;
        // per-entry attribution is not part of any laurel today.
        sanctumWriter?.recordUiGesture("codex_view")
    }

    /** Transport is RESERVOIR strategy. EQ apply only useful on RESERVOIR sessions.
     *  Declared here (before the orchestrator section) because the orchestrator's
     *  derived sessionConditionsFlow references it. */
    private val _isReservoirStrategy = MutableStateFlow(false)
    val isReservoirStrategy: StateFlow<Boolean> = _isReservoirStrategy.asStateFlow()

    // DSP Apply Orchestrator: single source of truth for the user-driven seek-flush mechanic across
    // every DSP stage with an "Apply Now" affordance. Owns dirty state per
    // stage, the 30s visibility timer per stage, and the seek-target math
    // (via ApplyNowSeekMath).
    //
    // Lambda captures playbackService and engine fields by reference, so the seekHandler
    // sees the live service/engine after bind() runs. Until bind, calls no-op.
    // Route through the service fork so HERETICAL seek-via-restart fires correctly.
    // USB arm: engine?.seekTo(target) unchanged.
    private val dspApplyOrchestrator: DspApplyOrchestrator = DspApplyOrchestrator(
        scope = viewModelScope,
        seekHandler = { target ->
            playbackService?.requestSeekToFrame(target) ?: engine?.seekTo(target)
        },
    )

    /**
     * Shared session-conditions snapshot for the orchestrator's blocked-reason
     * computations. Single source of truth — used by both the EQ apply path
     * and the Resampler apply path, plus the derived button-state flows below.
     *
     * Combines staticDiagnostics (for sessionActive, isBitPerfect via the session policy witness,
     * and isDsdTransport) and isReservoirStrategy.
     * isBitPerfect is session-static — derived from the policy the playing session was built under
     * ([StaticDiagnostics.sessionPolicy]), not the live policy preference. The render != null
     * guard prevents stale-BP gating in the no-session window after a BP session ends.
     */
    private val sessionConditionsFlow: StateFlow<DspApplySessionConditions> = combine(
        _staticDiagnostics,
        _isReservoirStrategy,
        _isSessionActive,
        _fidelityPolicy,
    ) { staticDiag, isReservoir, hereticalActive, policy ->
        // Fork on policy so HERETICAL session-active is derived from the
        // already-forked _isSessionActive (off controllerState) rather than staticDiag.render,
        // which is always null under HERETICAL (no USB session → no RenderTruth).
        //
        // On USB, isBitPerfect still derives from
        // staticDiag.sessionPolicy (session-static, the build's policy); _fidelityPolicy is
        // only used to select the HERETICAL branch, not to derive isBitPerfect under USB.
        // The session-static invariant is unchanged for USB (IronSealSessionStaticIsBitPerfectTest).
        //
        // Under HERETICAL: sessionActive = hereticalActive; isReservoirStrategy = false
        // (no prewarm/reservoir); isBitPerfect = false (heretical path never produces BP);
        // isDsdTransport = false (DSD→PCM is heretical; Apply-Now triggers seek-restart).
        if (policy.isHeretical()) {
            DspApplySessionConditions(
                sessionActive = hereticalActive,
                isReservoirStrategy = false,
                isBitPerfect = false,
                isDsdTransport = false,
            )
        } else {
            // USB path — unchanged; session-static invariant preserved.
            deriveSessionConditions(staticDiag, isReservoir)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DspApplySessionConditions(
            sessionActive = false,
            isReservoirStrategy = false,
            isBitPerfect = false,
            isDsdTransport = false,
        ),
    )

    // ViewModel projection of ClassificationInputSnapshot.dynamic into row state
    // for the RenderPipelineCard. Composables MUST NOT read engine internals directly — the
    // ViewModel projects the source ([PlaybackEngine.classificationInputFlow]) into data classes
    // the card consumes.
    //
    // Two projections here:
    //   - [convolverRowUiState] — convolver CONVOLUTION row.
    //   - [pipelineCardRowsState] — live dynamic fields for DVC / Channel Balance
    //     / RESAMPLE filter mode rows.
    //
    // Both are fed by [bind] collecting [PlaybackEngine.classificationInputFlow]
    // and splitting the snapshot into the two row states. DSD paths emit a null
    // ClassificationInputSnapshot, in which case both rows fall back to defaults
    // (convolver off, zero gains, null filter mode).

    private val _convolverRowUiState = MutableStateFlow(ConvolverRowUiState.OFF)
    /** Convolver CONVOLUTION row state for RenderPipelineCard.
     *  Projected from `activeClassificationInput.dynamic.convolver` + structural
     *  IR metadata whenever the engine publishes a new snapshot. */
    val convolverRowUiState: StateFlow<ConvolverRowUiState> =
        _convolverRowUiState.asStateFlow()

    private val _pipelineCardRowsState = MutableStateFlow(PipelineCardRowsState.EMPTY)
    /**
     * Dynamic row state for RenderPipelineCard (DVC dB,
     * channel balance L/R, Iron Furnace filter mode). Projected from
     * `activeClassificationInput.dynamic`.
     */
    val pipelineCardRowsState: StateFlow<PipelineCardRowsState> =
        _pipelineCardRowsState.asStateFlow()

    /** Sealed Witness: pipeline integrity digest from periodic pacing tier.
     *  Null for non-bit-perfect sessions. */
    private val _integrityDigest = MutableStateFlow<com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest?>(null)
    val integrityDigest: StateFlow<com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest?> =
        _integrityDigest.asStateFlow()

    /**
     * Resampler "in chain" predicate: RESAMPLER_IRON_FURNACE is a member of the live dspChain.
     *
     * Derived from [PlaybackEngine.classificationInputFlow] (live dspChain membership)
     * rather than from [StaticDiagnostics.resamplerConfig], so it follows the same source as the
     * chain itself, which is rebuilt on every resampler reconfiguration.
     *
     * Populated by the classificationInputFlow collector in [bindService], consistent with
     * all other live dspChain-derived predicates (headroomApplierActive, crossfeedActive, etc.).
     */
    private val _resamplerInChain = MutableStateFlow(false)
    private val resamplerInChain: StateFlow<Boolean> = _resamplerInChain.asStateFlow()

    /**
     * Resampler Apply Now button state, derived from the orchestrator + the
     * session conditions + the in-chain predicate. MainActivity collects this
     * flow and renders the button accordingly — no inline truth table.
     *
     * Combines four flows: dirty, visibility-timed-out, session conditions,
     * inChain. Any change to any of them recomputes the button state.
     */
    val resamplerButtonState: StateFlow<DspApplyDecisions.ButtonState> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.RESAMPLER),
        dspApplyOrchestrator.visibilityTimedOutFlow(DspApplyStage.RESAMPLER),
        sessionConditionsFlow,
        resamplerInChain,
    ) { _, _, session, inChain ->
        dspApplyOrchestrator.buttonState(
            stage = DspApplyStage.RESAMPLER,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DspApplyDecisions.ButtonState.HIDDEN,
    )

    /**
     * Resampler current blocked reason, or null if the apply path is unblocked.
     * Used by MainActivity to render the grey-state reason text. Derived from
     * the same inputs as [resamplerButtonState] but without the visibility
     * timeout (timeout affects rendering, not the blocked-reason itself).
     */
    val resamplerBlockedReason: StateFlow<String?> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.RESAMPLER),
        sessionConditionsFlow,
        resamplerInChain,
    ) { _, session, inChain ->
        dspApplyOrchestrator.blockedReasonText(
            stage = DspApplyStage.RESAMPLER,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )


    /** EQ config changed since last apply. Controls "Apply EQ" button visibility.
     *  Backed by [dspApplyOrchestrator]'s EQ stage. */
    val eqDirty: StateFlow<Boolean> = dspApplyOrchestrator.dirtyFlow(DspApplyStage.EQ)

    /** EQ visibility timeout fired (auto-dismiss after 30s of inactivity). */
    val eqVisibilityTimedOut: StateFlow<Boolean> =
        dspApplyOrchestrator.visibilityTimedOutFlow(DspApplyStage.EQ)

    /**
     * Resampler filter mode changed since last apply. Controls "Apply Now" button.
     * Backed by [dspApplyOrchestrator]'s RESAMPLER stage.
     */
    val resamplerDirty: StateFlow<Boolean> =
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.RESAMPLER)

    /**
     * Resampler visibility timeout fired (auto-dismiss after 30s of inactivity).
     * The orchestrator extends the EQ 30s timer to all stages (stale-affordance protection).
     */
    val resamplerVisibilityTimedOut: StateFlow<Boolean> =
        dspApplyOrchestrator.visibilityTimedOutFlow(DspApplyStage.RESAMPLER)

    // Precomputed resampler chart data (survives navigation)

    /**
     * The resampler charts' data, keyed by (mode, the SESSION's source and target rate, channels): the built
     * stages' response and the plotted stage's taps ([ResamplerChartData]). Only the current conversion's keys are
     * held; a new conversion replaces them.
     */
    private val _resamplerChartCache = MutableStateFlow<Map<ResamplerChartKey, ResamplerChartData>>(emptyMap())
    val resamplerChartCache: StateFlow<Map<ResamplerChartKey, ResamplerChartData>> =
        _resamplerChartCache.asStateFlow()

    /** The conversions whose charts are being computed now (one load per conversion at a time). */
    private val resamplerChartsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<Triple<Int, Int, Int>>()

    /**
     * Compute all four modes' charts at the session's conversion, off the main thread, once per (mode, ratio,
     * channels); cached in the ViewModel. No conversion (rates absent or equal) computes nothing: there is no
     * built resampler to plot.
     */
    fun ensureResamplerChartsLoaded(sourceRateHz: Int, targetRateHz: Int, channels: Int) {
        if (sourceRateHz <= 0 || targetRateHz <= 0 || sourceRateHz == targetRateHz) return
        val keys = com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.entries.map {
            ResamplerChartKey(it, sourceRateHz, targetRateHz, channels)
        }
        val have = _resamplerChartCache.value
        if (keys.all { it in have }) return
        val flightKey = Triple(sourceRateHz, targetRateHz, channels)
        if (!resamplerChartsInFlight.add(flightKey)) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            try {
                val result = HashMap<ResamplerChartKey, ResamplerChartData>()
                for (key in keys) {
                    buildResamplerChartData(key)?.let { result[key] = it }
                }
                _resamplerChartCache.value = result
            } catch (_: Exception) { /* native not available - charts stay empty */
            } catch (_: LinkageError) { /* native not available - charts stay empty */
            } finally {
                resamplerChartsInFlight.remove(flightKey)
            }
        }
    }

    // DSD transport preference is per-DAC: `DsdTransportOverride`
    // stored in `DsdOverrideStore` and consumed via the engine's
    // `dsdTransportOverrideLive` field. The Advanced Diagnostics → Rites of the
    // Forge subsection is the home for this knob.

    /** The listener's chosen mode: the stored preference, updated eagerly on selection. */
    private val _resampleFilterMode = MutableStateFlow("MATHEMATICAL")
    private val _resampleFilterModeShown = MutableStateFlow("MATHEMATICAL")

    /**
     * The mode the picker SHOWS: the chosen mode, except WHILE it diverges from the mode that runs (a refusal for the
     * current rate pair, or a fall-back to MATHEMATICAL for it), when it is the mode that RUNS. Derived on every
     * change of the running mode, the preference or the refusal record (and on a 500 ms tick), never latched: the next
     * pair that admits the preference ends the divergence by itself. See [resamplerModeDivergence].
     */
    val resampleFilterMode: StateFlow<String> = _resampleFilterModeShown.asStateFlow()

    /**
     * The divergence between what the listener chose and what runs, as DATA: the mode that runs, the mode that was
     * refused, the typed reason, and the (source, target) rate pair it was refused for (null when no record names it).
     * Null when none. The surface that renders it ("kept X") owns the words.
     */
    data class ResamplerModeDivergence(
        val runningMode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
        val refusedMode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
        val reason: com.voxmachinaaudio.player.engine.policy.AdmissionReason,
        val refusedForPair: Pair<Int, Int>? = null,
    )

    /** Monotonic ms of the last accepted filter-mode tap; null before the first. The window is DERIVED from it on the tick, never latched on a callback. */
    private var lastResamplerChangeAtMs: Long? = null
    private val _resamplerChangeWindowOpen = MutableStateFlow(true)

    /**
     * False for at least 1 s after a filter-mode change (the chips reopen on the next 500 ms tick); also false while policy changes are locked. The
     * filter-mode chips grey on it and [setResampleFilterMode] ignores a change meanwhile: one resampler change per second, none overtaking another.
     */
    val resamplerModeChangeEnabled: StateFlow<Boolean> =
        kotlinx.coroutines.flow.combine(_resamplerChangeWindowOpen, _policyChangeEnabled) { open, policy -> open && policy }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, true)

    private val _resamplerModeDivergence = MutableStateFlow<ResamplerModeDivergence?>(null)
    val resamplerModeDivergence: StateFlow<ResamplerModeDivergence?> = _resamplerModeDivergence.asStateFlow()

    /**
     * The persisted mode name was unknown or corrupt and another mode was run in its place: the raw
     * value and the substitute. Null when the stored value was a known mode (or absent). A StateFlow, so it is
     * published once per distinct stored value; the words are the surface's.
     */
    private val _persistedModeFallback =
        MutableStateFlow<Pair<String, com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode>?>(null)
    val persistedModeFallback: StateFlow<Pair<String, com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode>?> =
        _persistedModeFallback.asStateFlow()

    /**
     * The heretical lane's clip counts, projected from the pipeline's per-session ledger on a 500 ms poll while
     * the heretical policy holds the output; null otherwise. The heretical card's CLIPPING stage reads this.
     */
    private val _hereticalClipCounts = MutableStateFlow<com.voxmachinaaudio.player.common.SessionClipCounts?>(null)
    val hereticalClipCounts: StateFlow<com.voxmachinaaudio.player.common.SessionClipCounts?> =
        _hereticalClipCounts.asStateFlow()

    /**
     * Re-derive the divergence from LIVE state: the lane's running mode against the chosen one, with the lane's last
     * refusal record for the pair. Engine lane: a running mode that differs is a divergence only when a record names
     * the chosen mode and no Apply Now is pending (a pending apply is a choice not yet made, not a refusal). Heretical
     * lane: offers apply live, so a differing running mode IS a divergence (its reason is the record's, else the memory
     * ceiling, the only ground a fall-back has). Called on every selection, apply and store echo, and on the tick.
     */
    private fun recomputeResamplerDivergence() {
        // First, before any call that can throw: the dwell is re-derived on every pass, so it can never strand closed.
        val dwelling = lastResamplerChangeAtMs?.let { System.nanoTime() / 1_000_000L - it < RESAMPLER_CHANGE_DWELL_MS } == true
        _resamplerChangeWindowOpen.value = !dwelling
        val chosen = parseResamplerFilterMode(_resampleFilterMode.value)
        val heretical = _fidelityPolicy.value.isHeretical()
        // An accepted offer that has not drained yet is a CHOICE in flight, not a divergence: the running mode is still the
        // old one until the pacing thread drains it (the next read; never, in this song, once its effects ring out), so nothing is declared meanwhile.
        val offerPending = if (heretical) playbackService?.hereticalResamplerOfferPending() == true else engine?.resamplerOfferPending() == true
        val running = if (heretical) playbackService?.hereticalRunningResamplerFilterMode() else engine?.runningResamplerFilterMode()
        val record = if (heretical) playbackService?.hereticalResamplerRefusal() else engine?.resamplerRefusal?.value
        val recordNamesChosen = record != null && record.refusedModeName == chosen.name
        val diverges = !offerPending && running != null && running != chosen &&
            (if (heretical) true else recordNamesChosen && !resamplerDirty.value)
        _resamplerModeDivergence.value = if (!diverges || running == null) {
            null
        } else {
            val reason = if (recordNamesChosen && record?.kind == com.voxmachinaaudio.player.common.ResamplerRefusalKind.BUILD_FAILED)
                com.voxmachinaaudio.player.engine.policy.AdmissionReason.RESAMPLER_BUILD_FAILED
            else com.voxmachinaaudio.player.engine.policy.AdmissionReason.RESAMPLER_MEMORY_CEILING
            ResamplerModeDivergence(
                running, chosen, reason,
                if (recordNamesChosen && record != null) record.sourceRateHz to record.targetRateHz else null,
            )
        }
        _resampleFilterModeShown.value = _resamplerModeDivergence.value?.runningMode?.name ?: _resampleFilterMode.value
    }


    private val _ambientStyle = MutableStateFlow(com.voxmachinaaudio.player.ui.components.AmbientStyle.AURORA)
    val ambientStyle: StateFlow<com.voxmachinaaudio.player.ui.components.AmbientStyle> = _ambientStyle.asStateFlow()


    // The LUMINOUS mode's own background: the displayed style while LUMINOUS is shown. Seeded once (below,
    // in the store collector) with Chromatic Drift outright, whatever the listener's own style; persisted under its own key. A
    // pick writes ONLY this slot ([setLuminousAmbientStyle]) and never [setAmbientStyle], so the normal style, the
    // Singularity resets and the NowPlaying write-through reconciler never see it.
    private val _luminousAmbientStyle = MutableStateFlow(com.voxmachinaaudio.player.ui.components.AmbientStyle.BLUR)
    val luminousAmbientStyle: StateFlow<com.voxmachinaaudio.player.ui.components.AmbientStyle> =
        _luminousAmbientStyle.asStateFlow()

    // The LUMINOUS stage's renderer: the Emblem until the listener chooses the Filament and Cog in the
    // picker's variant section. Remembered in a slot of its own, beside the background slot; it never touches the normal
    // ambient style or that slot.
    private val _luminousVariant = MutableStateFlow(com.voxmachinaaudio.player.ui.components.LuminousVariant.DEFAULT)
    val luminousVariant: StateFlow<com.voxmachinaaudio.player.ui.components.LuminousVariant> = _luminousVariant.asStateFlow()

    /**
     * The Luminous ring's reader facade (it lives outside `ui/`, reached through here). Lazy,
     * so a process that never shows LUMINOUS or the Player Visualizer allocates no copy-out buffer. One reader, polled by
     * one surface at a time (the stage in LUMINOUS; outside LUMINOUS and the embedded pane, the Player Visualizer, only
     * when its toggle is on), once per frame.
     */
    internal val luminousReader: com.voxmachinaaudio.player.audio.luminous.LuminousRingReader by lazy {
        com.voxmachinaaudio.player.audio.luminous.LuminousRingReader()
    }


    // The player level is a three-level state (not a collapse Boolean). The level is remembered
    // across tab changes (the VM's life), never across a relaunch. [setPlayerLevel] is its SOLE writer.
    private val _playerLevel = MutableStateFlow(PlayerLevel.NORMAL)
    val playerLevel: StateFlow<PlayerLevel> = _playerLevel.asStateFlow()

    // Derived `level >= COLLAPSED`, kept as its own flow so every Boolean reader (VoxBottomBar's hide, the collapse
    // zone, the verse) keeps working unchanged and a read straight after a write sees the new value.
    private val _isPlayerCollapsed = MutableStateFlow(false)
    val isPlayerCollapsed: StateFlow<Boolean> = _isPlayerCollapsed.asStateFlow()

    fun setPlayerLevel(level: PlayerLevel) {
        _playerLevel.value = level
        _isPlayerCollapsed.value = level >= PlayerLevel.COLLAPSED
    }

    /**
     * The header and tablet-corner chevrons' step (NORMAL <-> COLLAPSED), read from the VM's own current level, so a
     * stale composition read can never write NORMAL from LUMINOUS (it holds there). [setPlayerLevel] stays the sole
     * writer: this only calls it.
     */
    fun stepChevron() {
        setPlayerLevel(_playerLevel.value.chevronStep())
    }

    // Verse sub-state: the listener's two verse choices live here, not in a leaf `remember`, so they survive
    // rotation and recreation (the VM outlives the Activity).

    private val _isVerseShown = MutableStateFlow(false)

    /**
     * `isVerseShown`: STICKY across tracks, overlay round trips
     * AND controls restores; cleared by nothing but the process (the VM's life). Restoring the controls hides
     * the band with the zone and leaves this choice alone, so the next collapse shows the verse
     * again without a tap. [toggleVerseShown] is the single writer.
     */
    val isVerseShown: StateFlow<Boolean> = _isVerseShown.asStateFlow()

    private val _lyricAltTrackKey = MutableStateFlow<String?>(null)

    /**
     * `lyricAltShown`, stored WITH the track it was set for: the alternate source is shown
     * iff this equals the displayed track's key, so a stale choice can never apply to another
     * track even for the frame before [retainLyricAltFor] clears it. One value, no per-folder
     * memory, no map.
     */
    val lyricAltTrackKey: StateFlow<String?> = _lyricAltTrackKey.asStateFlow()

    private val _lyricRecord = MutableStateFlow<com.voxmachinaaudio.player.ui.verse.VerseAnswer?>(null)

    /**
     * The verse's single-entry carrier record: the last
     * finished lyric read, `(trackKey, read-or-null)`, Present or Absent only (an Undetermined state is never
     * stored). Held here so a re-collapse on the same track, a navigation away and back, and a recreated
     * Activity all find the answer and show the control at once. Inert: nothing runs on its behalf, it is
     * not cleared by the controls coming back, and it holds at most one track's lines.
     */
    internal val lyricRecord: StateFlow<com.voxmachinaaudio.player.ui.verse.VerseAnswer?> = _lyricRecord.asStateFlow()

    /** Replaces the single entry (the feed guards the call by the displayed key). */
    internal fun recordLyricAnswer(answer: com.voxmachinaaudio.player.ui.verse.VerseAnswer) {
        _lyricRecord.value = answer
    }

    fun toggleVerseShown() { _isVerseShown.value = !_isVerseShown.value }

    /** Flips the source swap for the displayed track [trackKey] (on for it, or off if already on for it). */
    fun toggleLyricAlt(trackKey: String) {
        _lyricAltTrackKey.value = if (_lyricAltTrackKey.value == trackKey) null else trackKey
    }

    /** The displayed track is now [trackKey]: a swap choice made for any other track is cleared (cleared on every track change; A to B to A does not resurrect it). */
    fun retainLyricAltFor(trackKey: String?) {
        if (_lyricAltTrackKey.value != trackKey) _lyricAltTrackKey.value = null
    }

    @Volatile
    private var lyricReaderOverride: (suspend (Long) -> com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer)? = null

    /**
     * The verse's carrier read for the library row [songId]: a thin suspend delegate to [LibrarySyncManager.readLyricCandidatesForSong],
     * in the call shape of [chartaProvenance]. A streamed track (id 0L) has no library row and
     * no local file: a SETTLED empty answer without a read (no network I/O).
     * An unbound manager ([bindService] not yet run) is an UNSETTLED empty answer, never a confirmed
     * absence: the caller must not cache it. The facade owns its own fail-closed nets
     * and its settled flag; only cancellation propagates.
     */
    suspend fun readLyrics(songId: Long): com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer {
        if (!chartaLibraryCarrierEligible(songId)) return com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer(null, settled = true)
        lyricReaderOverride?.let { return it(songId) }
        return librarySyncManager?.readLyricCandidatesForSong(songId)
            ?: com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer(null, settled = false)
    }

    // Monotonic-since-composition millisecond counter driving the Lissajous Drift Matrix
    // of the SINGULARITY ambient entry. Hosted on the ViewModel so the drift `t` value
    // survives configuration change (rotation), foldable hinge, and track change —
    // resetting only on style-change-TOWARD-SINGULARITY (each fresh activation). The
    // composable pushes Choreographer-driven ticks via [setSingularityTimeMs]; the same flow is read
    // back via collectAsState in the SingularityAmbient composable to drive the per-frame
    // TextureView transform.
    //
    // Default value 0L means drift is at its initial (origin-crossing-suppressed) phase
    // φ=π/√3; the very first Choreographer frame will replace this with a small non-zero
    // elapsed-ms value. Reset to 0L on style-change-TOWARD-SINGULARITY (see
    // [setAmbientStyle]); preserved across config change, track change, and intervening
    // non-SINGULARITY ambient spans. Does NOT survive process kill — the StateFlow is
    // in-memory only; process restart restores the persisted style at :5678 but the
    // time anchor begins fresh at 0L. VM-hosting is
    // required for cinematic continuity across track change (the Glass Vigil sibling deviates
    // because its single-axis sin path passes through 0 at t=0 — see
    // `AmbientStyleGlassVigil.kt:79`; Vesper Smoke keeps its pan time locally and starts at a
    // random time on each entry).
    private val _singularityTimeMs = MutableStateFlow(0L)
    val singularityTimeMs: StateFlow<Long> = _singularityTimeMs.asStateFlow()

    fun setSingularityTimeMs(ms: Long) { _singularityTimeMs.value = ms }

    // Per-activation dice-roll outcome for the Silent Transit easter egg. Paired with
    // [_singularityTimeMs] above — same lifecycle (survives config change + track
    // change; resets on style-change-TOWARD-SINGULARITY, i.e. on each fresh activation).
    // Initialized to NotRolled; the composable rolls once on first non-zero tick and
    // pushes the outcome via [setSingularityTransitState]. [setAmbientStyle] resets
    // both flows (time → 0, transit → NotRolled) on style-change-toward so the
    // composable enters with fresh state. The composable detects the t=0 transition
    // and re-rolls if state is NotRolled.
    private val _singularityTransitState =
        MutableStateFlow<com.voxmachinaaudio.player.ui.components.SingularityTransitState>(
            com.voxmachinaaudio.player.ui.components.SingularityTransitState.NotRolled
        )
    val singularityTransitState: StateFlow<com.voxmachinaaudio.player.ui.components.SingularityTransitState> =
        _singularityTransitState.asStateFlow()

    fun setSingularityTransitState(state: com.voxmachinaaudio.player.ui.components.SingularityTransitState) {
        _singularityTransitState.value = state
    }


    private val _eqConfiguration = MutableStateFlow(
        com.voxmachinaaudio.player.engine.dsp.EqConfiguration(
            mode = com.voxmachinaaudio.player.engine.dsp.EqMode.GRAPHIC,
            bands = emptyList(),
            enabled = false,
        )
    )
    val eqConfiguration: StateFlow<com.voxmachinaaudio.player.engine.dsp.EqConfiguration> =
        _eqConfiguration.asStateFlow()

    /**
     * Hoisted AutoEQ-locked profile.
     *
     * It lives here, not as `EqScreen`-local `remember` state, because it must be reachable from
     * [com.voxmachinaaudio.player.ui.screens.studio.TuningStudioShell]
     * (a sibling overlay mounted directly from `MainActivity`, outside EqScreen's
     * composition subtree). `EqScreen` remains the SOLE writer — every AutoEQ
     * search/import/preset-load/reset-flat/mode-switch mutation still happens there —
     * this StateFlow is a one-way mirror `EqScreen` pushes to via [setAutoEqProfile]
     * after each local mutation, so the Studio can read the SAME lock without owning
     * or writing it.
     */
    private val _autoEqProfile =
        MutableStateFlow<com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex.Entry?>(null)
    val autoEqProfile: StateFlow<com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex.Entry?> =
        _autoEqProfile.asStateFlow()

    /** Mirror-write target for [EqScreen][com.voxmachinaaudio.player.ui.screens.EqScreen]'s
     *  local AutoEQ-locked state — see [autoEqProfile] KDoc. */
    fun setAutoEqProfile(entry: com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex.Entry?) {
        _autoEqProfile.value = entry
    }

    private var eqConfigStore: com.voxmachinaaudio.player.persistence.EqConfigStore? = null
    private var eqPresetStore: com.voxmachinaaudio.player.persistence.EqPresetStore? = null

    val eqPresets: StateFlow<List<com.voxmachinaaudio.player.persistence.EqPresetStore.EqPreset>>
        get() = _eqPresets
    private val _eqPresets = MutableStateFlow<List<com.voxmachinaaudio.player.persistence.EqPresetStore.EqPreset>>(emptyList())


    /**
     * The ViewModel's MIRROR of the engine's wanted room configuration ([PlaybackEngine.roomIntentFlow]).
     * It has ONE writer: the intent collector [bindRoomIntent] launches, on `Dispatchers.Main`. No act writes it: an act
     * calls the engine's delta act, and the switch's drawn state follows the engine's intent through this mirror. It holds
     * the default until the engine's seed or first act publishes. On a REBIND to a new engine it holds the PREVIOUS engine's
     * value until the new engine's seed publishes through the collector (the new engine's own intent replaces it then).
     */
    private val _convolverConfiguration = MutableStateFlow(
        com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration()
    )
    val convolverConfiguration: StateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration> =
        _convolverConfiguration.asStateFlow()

    /**
     * The ViewModel's mirror of [PlaybackEngine.roomIrFlow]: the IR of the room that plays, else the loaded IR at its last fit
     * (the DSP screen's box, chart and badges). Its ONE writer is [launchRoomIrCollector]; the ViewModel holds no IR of its
     * own. It does not mean "an IR is wanted": a cleared IR with a room still fading leaves it non-null (use the engine's
     * `loadedConvolverIr`, the wanted IR, for that).
     */
    private val _loadedConvolverIr =
        MutableStateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverIr?>(null)
    val loadedConvolverIr: StateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverIr?> =
        _loadedConvolverIr.asStateFlow()

    /**
     * The picker's own most recent load failure. Cleared when a new load starts
     * ([loadConvolverIr], on entry) and by [clearConvolverIr]; a load that is no longer
     * the newest request never writes it ([publishIfCurrentLoad]).
     */
    private val _convolverLoadError =
        MutableStateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure?>(null)

    /** The bound engine's startup-restore failure flow, swapped per engine by [bindRoomIntent] (the [roomIrMirrorJob] per-engine pattern). */
    private val roomRestoreFailureSource =
        MutableStateFlow<Flow<com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure?>>(flowOf(null))

    /**
     * The room's one sentence for the card, surfaced to the UI for the "load failed" inline message. Derived live, never latched:
     * the picker's own failure, else the bound engine's startup-restore failure ([PlaybackEngine.roomRestoreFailure]). A pick's start
     * clears both ([loadConvolverIr], [clearConvolverIr]).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val convolverLoadError: StateFlow<com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure?> =
        combine(_convolverLoadError, roomRestoreFailureSource.flatMapLatest { it }) { pick, restore -> pick ?: restore }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * The newest convolver load request's generation, bumped by [loadConvolverIr] and by [clearConvolverIr], on Main only.
     * A load publishes only while its own generation is still this value ([publishIfCurrentLoad]).
     */
    private var convolverLoadGeneration: Long = 0L

    private var convolverConfigStore: com.voxmachinaaudio.player.persistence.ConvolverConfigStore? = null

    /**
     * The engine instance the room's acts, mirror and write-behind are bound to (set by [bindRoomIntentTo], once per engine
     * instance, on bind and on a rebind to a new service). The acts read the ENGINE's intent through it, never the mirror.
     */
    private var roomEngine: PlaybackEngine? = null

    /** The engine-intent mirror collector and the write-behind collector: each cancelled and relaunched on a rebind ([sleepTimerMirrorJob] shape). */
    private var roomIntentMirrorJob: Job? = null
    /** The room's IR mirror collector ([launchRoomIrCollector]), per engine: cancelled and relaunched by [bindRoomIntent]. */
    private var roomIrMirrorJob: Job? = null
    private var roomPersistJob: Job? = null
    private var convolverIrLoader: com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader? = null
    /**
     * Captured Application context — set once at [bindService]. Consumers:
     *  - ContentResolver access for convolver IR loading.
     *  - Loudness backup/restore/export:
     *    [exportLoudnessArchive]/[commitLoudnessRestore]/
     *    [exportLoudnessMeasurementsCsv] reach [com.voxmachinaaudio.player.data.db.AppDatabase.getInstance]
     *    through this same field rather than threading a fresh `Context`
     *    parameter through each of those suspend functions — the same
     *    `AppDatabase.getInstance(applicationContext)` ad-hoc access pattern
     *    every other DB-touching route in `MainActivity.kt` already uses.
     */
    private var appContext: Context? = null


    private val _crossfeedConfiguration = MutableStateFlow(
        com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration(
            custom = com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset.DEFAULT_CUSTOM,
        )
    )
    val crossfeedConfiguration: StateFlow<com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration> =
        _crossfeedConfiguration.asStateFlow()

    private var crossfeedConfigStore: com.voxmachinaaudio.player.persistence.CrossfeedConfigStore? = null


    private val _auditoryCompConfiguration = MutableStateFlow(
        com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration()
    )
    val auditoryCompConfiguration: StateFlow<com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration> =
        _auditoryCompConfiguration.asStateFlow()

    private var auditoryCompConfigStore: com.voxmachinaaudio.player.persistence.AuditoryCompConfigStore? = null

    // Convolver DSP Apply Orchestrator wiring: declared AFTER _convolverConfiguration / _loadedConvolverIr so the
    // derived `combine` expressions reference initialized fields. Class
    // initializers run in source order; these flows would NPE at construction
    // time if placed in the orchestrator section above.

    /**
     * Convolver "in chain" predicate — passed to [DspApplyOrchestrator] for
     * the [BlockedReason.STAGE_NOT_IN_CHAIN] check.
     *
     * **Currently unused for Apply Now gating.** The convolver stage policy
     * intentionally omits [BlockedReason.STAGE_NOT_IN_CHAIN] from its
     * `enforcedReasons` (charter.D5; symmetry with EQ): Apply Now
     * is a reservoir-drain mechanic meaningful on BOTH enable and disable
     * transitions, so the stage-in-chain predicate is never consulted. The
     * flow is retained rather than deleted in case enforcement of
     * STAGE_NOT_IN_CHAIN is reintroduced (e.g. scoped to "IR never loaded in this
     * session"), at which point the predicate logic will need revision to
     * account for hot-creates ([StructuralTruth.convolverActive] is baked at
     * session assembly and does not reflect mid-session hot-creates).
     *
     * **Why STAGE_NOT_IN_CHAIN is not enforced:** when the convolver is hot-created
     * mid-session (IR loaded after playback started), `pcmRender.convolverActive`
     * is republished live at the hot-swap commit (it does not stay false), though a session's static
     * [StructuralTruth.convolverActive] is baked at assembly. On disable, both `renderStatesConvolver`
     * and `liveWantsConvolver` are false → `convolverInChain = false` →
     * STAGE_NOT_IN_CHAIN would block Apply Now even though the reservoir holds
     * ~30 s of convolved audio. The only correct fix is to not enforce the
     * reason for the convolver stage.
     */
    private val convolverInChain: StateFlow<Boolean> = combine(
        _convolverConfiguration,  // recompute triggers only (the mirror and the box IR); the wanted room is read from the engine's own intent below
        _loadedConvolverIr,
        _staticDiagnostics,
    ) { _, _, staticDiag ->
        val pcmRender = staticDiag.render as? RenderTruth.PcmRender ?: return@combine false
        val renderStatesConvolver = pcmRender.convolverActive
        val liveWantsConvolver = roomEngine?.convolverConfiguration?.enabled == true && roomEngine?.loadedConvolverIr != null
        renderStatesConvolver || liveWantsConvolver
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Convolver Apply Now button state. Derived from the orchestrator's
     * dirty flag, the visibility timer, the session conditions, and the
     * convolver in-chain predicate. MainActivity collects this to render the
     * overlay, exactly mirroring the Resampler pattern.
     */
    val convolverButtonState: StateFlow<DspApplyDecisions.ButtonState> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.CONVOLVER),
        dspApplyOrchestrator.visibilityTimedOutFlow(DspApplyStage.CONVOLVER),
        sessionConditionsFlow,
        convolverInChain,
    ) { _, _, session, inChain ->
        dspApplyOrchestrator.buttonState(
            stage = DspApplyStage.CONVOLVER,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DspApplyDecisions.ButtonState.HIDDEN,
    )

    /**
     * Convolver blocked reason display text for the grey-with-reason rendering
     * path. Resolved via [DspApplyOrchestrator.blockedReasonText] so the
     * stage-specific display override for [BlockedReason.STAGE_NOT_IN_CHAIN]
     * ("No convolver in audio chain") is applied automatically. Mirrors
     * [resamplerBlockedReason] shape exactly — only the stage differs.
     */
    val convolverBlockedReason: StateFlow<String?> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.CONVOLVER),
        sessionConditionsFlow,
        convolverInChain,
    ) { _, session, inChain ->
        dspApplyOrchestrator.blockedReasonText(
            stage = DspApplyStage.CONVOLVER,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )


    /**
     * Crossfeed "in chain" predicate — mirrors [convolverInChain] pattern with
     * an additional dirty-flag signal.
     *
     * Three-way OR:
     * - [RenderTruth.PcmRender.crossfeedActive]: session was BUILT with crossfeed
     *   (static, not updated by [recomputeLiveFidelity])
     * - `config.enabled`: live config wants crossfeed (user just enabled it)
     * - `isDirty`: orchestrator dirty flag is set (user made a change that hasn't
     *   been applied yet — covers the hot-enable-then-disable case where both
     *   sessionHad and liveWants are false but reservoir may still contain
     *   crossfed audio that needs flushing via Apply Now)
     */
    private val crossfeedInChain: StateFlow<Boolean> = combine(
        _crossfeedConfiguration,
        _staticDiagnostics,
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.CROSSFEED),
    ) { config, staticDiag, isDirty ->
        val pcmRender = staticDiag.render as? RenderTruth.PcmRender ?: return@combine false
        val sessionHadCrossfeed = pcmRender.crossfeedActive
        val liveWantsCrossfeed = config.enabled
        sessionHadCrossfeed || liveWantsCrossfeed || isDirty
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Crossfeed Apply Now button state. Derived from the orchestrator's
     * dirty flag, the visibility timer, the session conditions, and the
     * crossfeed in-chain predicate. Mirrors [convolverButtonState] shape exactly,
     * except the display mode: crossfeed hides when blocked, convolver greys with a reason.
     */
    val crossfeedButtonState: StateFlow<DspApplyDecisions.ButtonState> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.CROSSFEED),
        dspApplyOrchestrator.visibilityTimedOutFlow(DspApplyStage.CROSSFEED),
        sessionConditionsFlow,
        crossfeedInChain,
    ) { _, _, session, inChain ->
        dspApplyOrchestrator.buttonState(
            stage = DspApplyStage.CROSSFEED,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DspApplyDecisions.ButtonState.HIDDEN,
    )

    /**
     * Crossfeed blocked reason display text. The crossfeed stage is hide-when-blocked,
     * so the screen never shows it (the button is hidden instead); the flow keeps the
     * shape of [convolverBlockedReason] — only the stage differs.
     */
    val crossfeedBlockedReason: StateFlow<String?> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.CROSSFEED),
        sessionConditionsFlow,
        crossfeedInChain,
    ) { _, session, inChain ->
        dspApplyOrchestrator.blockedReasonText(
            stage = DspApplyStage.CROSSFEED,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )


    /**
     * Auditory compensation "in chain" predicate — mirrors [crossfeedInChain] pattern.
     *
     * Three-way OR:
     * - [RenderTruth.PcmRender.auditoryCompActive]: session was BUILT with auditory comp
     *   (static, not updated by [recomputeLiveFidelity])
     * - `config.enabled`: live config wants auditory comp (user just enabled it)
     * - `isDirty`: orchestrator dirty flag is set (user made a change that hasn't
     *   been applied yet — covers the hot-enable-then-disable case where both
     *   sessionHad and liveWants are false but reservoir may still contain
     *   compensated audio that needs flushing via Apply Now)
     */
    private val auditoryCompInChain: StateFlow<Boolean> = combine(
        _auditoryCompConfiguration,
        _staticDiagnostics,
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.AUDITORY_COMP),
    ) { config, staticDiag, isDirty ->
        val pcmRender = staticDiag.render as? RenderTruth.PcmRender ?: return@combine false
        val sessionHadAuditoryComp = pcmRender.auditoryCompActive
        val liveWantsAuditoryComp = config.enabled
        sessionHadAuditoryComp || liveWantsAuditoryComp || isDirty
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Auditory compensation Apply Now button state. Derived from the orchestrator's
     * dirty flag, the visibility timer, the session conditions, and the
     * auditory comp in-chain predicate. Mirrors [crossfeedButtonState] shape exactly.
     */
    val auditoryCompButtonState: StateFlow<DspApplyDecisions.ButtonState> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.AUDITORY_COMP),
        dspApplyOrchestrator.visibilityTimedOutFlow(DspApplyStage.AUDITORY_COMP),
        sessionConditionsFlow,
        auditoryCompInChain,
    ) { _, _, session, inChain ->
        dspApplyOrchestrator.buttonState(
            stage = DspApplyStage.AUDITORY_COMP,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DspApplyDecisions.ButtonState.HIDDEN,
    )

    /**
     * Auditory compensation blocked reason display text for the grey-with-reason rendering
     * path. Mirrors [crossfeedBlockedReason] shape exactly — only the stage differs.
     */
    val auditoryCompBlockedReason: StateFlow<String?> = combine(
        dspApplyOrchestrator.dirtyFlow(DspApplyStage.AUDITORY_COMP),
        sessionConditionsFlow,
        auditoryCompInChain,
    ) { _, session, inChain ->
        dspApplyOrchestrator.blockedReasonText(
            stage = DspApplyStage.AUDITORY_COMP,
            session = session,
            inChain = inChain,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )


    private val _hasDacConnected = MutableStateFlow(false)
    val hasDacConnectedFlow: StateFlow<Boolean> = _hasDacConnected.asStateFlow()

    private var bitPerfectScanner: com.voxmachinaaudio.player.data.BitPerfectScanner? = null
    private var playlistRepository: com.voxmachinaaudio.player.data.PlaylistRepository? = null

    private val _bitPerfectTracks = MutableStateFlow<List<Song>>(emptyList())
    val bitPerfectTracks: StateFlow<List<Song>> = _bitPerfectTracks.asStateFlow()

    private val _bitPerfectScanProgress = MutableStateFlow<com.voxmachinaaudio.player.data.BitPerfectScanner.ScanProgress?>(null)
    val bitPerfectScanProgress: StateFlow<com.voxmachinaaudio.player.data.BitPerfectScanner.ScanProgress?> = _bitPerfectScanProgress.asStateFlow()

    private val _manualPlaylists = MutableStateFlow<List<com.voxmachinaaudio.player.data.PlaylistRepository.Playlist>>(emptyList())
    val manualPlaylists: StateFlow<List<com.voxmachinaaudio.player.data.PlaylistRepository.Playlist>> = _manualPlaylists.asStateFlow()

    private val _manualPlaylistsLoaded = MutableStateFlow(false)

    /**
     * True from the repository playlists collector's FIRST emission onward, and never before.
     * [manualPlaylists] starts as an empty seed, indistinguishable from "the listener has no
     * playlists" until the repository speaks; the export selection mode
     * prunes unknown ids and exits on an empty list only once this is true, so a
     * selection restored after process death is not wiped by the seed. The list and the flag are set in
     * one collector step, the list first.
     */
    val manualPlaylistsLoaded: StateFlow<Boolean> = _manualPlaylistsLoaded.asStateFlow()

    /**
     * Mirrors the repository's playlists into [manualPlaylists] and flips [manualPlaylistsLoaded] on
     * the FIRST emission.
     */
    private fun observeManualPlaylists(plRepo: com.voxmachinaaudio.player.data.PlaylistRepository) {
        viewModelScope.launch {
            plRepo.playlists.collect {
                _manualPlaylists.value = it
                _manualPlaylistsLoaded.value = true
            }
        }
    }

    private val transferMachine = TransferStateMachine()

    /**
     * The playlist transfer's state: `Idle`, `Working(done, total)`,
     * or `Done(summary)` until [dismissTransferSummary]. Owned here so a rotation, navigation or
     * tab switch mid-write loses neither the work nor its summary.
     */
    val transferState: StateFlow<TransferState> = transferMachine.state


    private val _allSongs = MutableStateFlow<List<Song>>(emptyList())

    private val _librarySongsLoaded = MutableStateFlow(false)

    /**
     * True from the library collector's FIRST write of [allSongsUnfiltered] onward, and never
     * before; one-way, never reset. The twin of [manualPlaylistsLoaded]: [allSongsUnfiltered]
     * starts as an empty seed, indistinguishable from "the library holds no songs" until the table
     * has been read, so a surface that resolves playlist entries against it (the playlist detail
     * page after a process-death restore, the Playlists tab's ghost triangle and empty-library
     * line) must withhold its verdict until this is true, or every entry reads as unavailable
     * beside a destructive action. The list and the flag are set in one collector step, the list
     * first.
     *
     * This is a table-read signal, NOT [libraryScanCompleted], which is a scan signal and must not
     * be used for this purpose: it would hold those surfaces pending for the whole scan. After the
     * flag is true the predicates are unchanged: a song truly absent from the table is unavailable
     * the moment the library has been read.
     *
     * **Not sufficient for a verdict:** it stays true across a full rescan, so a surface that decides a
     * song is unavailable must read [librarySongsReady] instead.
     */
    val librarySongsLoaded: StateFlow<Boolean> = _librarySongsLoaded.asStateFlow()

    private val _librarySongsReady = MutableStateFlow(false)

    /**
     * [librarySongsLoaded] made fit for a verdict: true only while [allSongsUnfiltered] holds a read of
     * the table that can be trusted to say a song is gone. False before the first read, and from the
     * first list that arrives INSIDE a full-rescan rebuild window until a read
     * made after the window has arrived. It is NOT false for the whole window: between the wipe and that
     * first in-window list it is still true over the PRE-wipe list, which is true data (the complete
     * library as it stood), and a window that yields no list at all never touches it. Whoever must
     * refuse for the whole window (the transfers) reads the window flag as well
     * ([libraryReadyForTransfer]). [librarySongsLoaded] is one-way and stays true across a rescan; this
     * is the flag the playlist surfaces read.
     *
     * **The hazard it closes.** [LibrarySyncManager.fullRescan] empties the songs table and refills it
     * in two bursts (MediaStore, then SAF), so between them the table, and then [allSongsUnfiltered],
     * is empty or MediaStore-only, and every not-yet-reinserted song would read as unavailable. The
     * flag must never be true while [allSongsUnfiltered] holds a list from inside that window, in
     * EITHER order of events: the table's last change may reach the collector before the window ends
     * (then no further emission comes) or after it (then a stale partial list may still be queued).
     *
     * **How, in both orders.** Every list the collector receives is stamped, at the moment it is
     * published, against the sync manager's window flag AND its monotone window epoch (a flag can rise
     * and fall unobserved; an epoch cannot). A list is suspect if the window is open or any window has
     * opened since the last trusted read. A suspect list is still published (browse surfaces show the
     * table as it is) but this flag is dropped BEFORE the list is written, and a watcher waits for the
     * window to end and then RE-SUBSCRIBES the table query: the old subscription is cancelled on the
     * main thread, so it can never write again, and the new one's first value is a query begun after the
     * window ended, so it reflects the table's last change. That first value is trusted: the list is
     * written first and this flag raised second. No emission is waited for that might never come, and
     * none is trusted that might be stale. The window flag is read synchronously at publish time, not
     * through a mirror, so there is no hop for the data to win.
     */
    val librarySongsReady: StateFlow<Boolean> = _librarySongsReady.asStateFlow()

    /**
     * The table has been read once this process AND [librarySongsReady] is false: a rebuild window is
     * holding the verdict back over a library that was already known. One derived flag, the cue the
     * playlist detail page shows (the Library tab's cogitating sigil) while its body is withheld for a
     * rebuild. False at a cold restore (nothing read yet), and false when the page is
     * pending only for the playlists store.
     */
    val libraryRebuildPending: StateFlow<Boolean> =
        combine(_librarySongsLoaded, _librarySongsReady) { loaded, ready -> loaded && !ready }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The library collector's job; replaced, never added to, so there is one writer of [_allSongs]. */
    private var libraryCollectorJob: Job? = null

    /** The window flag and epoch the collector was given; the transfers read them to refuse inside a window. */
    private var libraryRebuildingRef: StateFlow<Boolean>? = null
    private var libraryEpochRef: (() -> Long)? = null

    /** Waits for a rebuild window to end, then re-subscribes the collector. At most one. */
    private var rebuildFallWatch: Job? = null

    /** The window epoch as of the last re-subscription: lists published since are trusted unless a window opened. */
    private var libraryTrustedEpoch: Long = 0L

    /**
     * Starts (or restarts) THE collector that publishes the library: every value of [source] becomes
     * [_allSongs] / [_librarySongsLoaded] / [_filteredSongs] and settles [librarySongsReady] as described
     * there. [source] is a factory so that a restart is a fresh subscription (a fresh table query);
     * [rebuilding] and [epoch] are the sync manager's window flag and epoch. The one place the library
     * lists are written from the table; production passes the combine of `availableSongs()` with the
     * unreachable roots, so there is a single mapping.
     */
    internal fun startLibraryCollector(
        source: () -> Flow<Pair<List<Song>, List<Song>>>,
        rebuilding: StateFlow<Boolean>,
        epoch: () -> Long,
    ) {
        libraryRebuildingRef = rebuilding
        libraryEpochRef = epoch
        libraryCollectorJob?.cancel()
        libraryCollectorJob = viewModelScope.launch {
            source().collect { (allMapped, filtered) ->
                val suspect = rebuilding.value || epoch() != libraryTrustedEpoch
                if (suspect) _librarySongsReady.value = false // dropped BEFORE the list: gate first, list second
                _allSongs.value = allMapped      // Unfiltered, immune to hide filter.
                _librarySongsLoaded.value = true // Table read: the list first, the flag second.
                _filteredSongs.value = filtered  // Unreachable-root-filtered feed.
                _unreachableSongIds.value = unreachableIdsOf(allMapped, filtered)
                if (!suspect) _librarySongsReady.value = true // raised AFTER the list, only for a trusted one
                if (suspect) armRebuildFallWatch(source, rebuilding, epoch)
            }
        }
    }

    /**
     * True when the library can vouch for a read of the table right now: [librarySongsReady] and no
     * rebuild window open. The transfers (export, import) read the table directly, so they refuse unless
     * this holds, at launch AND again at the read ([gatedLibraryRows]).
     */
    internal fun libraryReadyForTransfer(): Boolean =
        _librarySongsReady.value && libraryRebuildingRef?.value != true

    /**
     * The transfers' library-row loader: null (typed NOT_READY) when the library is not ready at the
     * moment of the read, and also when a window opened while the rows were being read (the epoch moved,
     * or the flag is up at the end), so rows read from a table wiped under the read are never used.
     */
    private fun gatedLibraryRows(
        dao: SongDao,
    ): suspend () -> List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow>? = {
        val epochBefore = libraryEpochRef?.invoke()
        if (!libraryReadyForTransfer()) null
        else dao.loudnessAnchorScanRows().takeIf {
            libraryEpochRef?.invoke() == epochBefore && libraryRebuildingRef?.value != true
        }
    }

    private fun armRebuildFallWatch(
        source: () -> Flow<Pair<List<Song>, List<Song>>>,
        rebuilding: StateFlow<Boolean>,
        epoch: () -> Long,
    ) {
        if (rebuildFallWatch?.isActive == true) return
        rebuildFallWatch = viewModelScope.launch {
            rebuilding.first { !it } // state-based, not edge-based: returns at once if the window already ended
            libraryTrustedEpoch = epoch()
            startLibraryCollector(source, rebuilding, epoch)
        }
    }

    /**
     * Unfiltered **physical** song list — for playlist song resolution (immune to
     * search query AND to the logical-view toggle). Playlist-entry resolution,
     * M3U import, and `Playlist.songIds` lookups MUST consume this feed and not
     * the toggle-aware [libraryFeed]; the logical view must not reach playlist
     * persistence paths.
     *
     * **Unreachable-root immunity (third axis):** this flow is also
     * immune to the unreachable-root hide filter. A song from a disconnected drive must
     * remain here so that playlist entries referencing it persist and skip-card on
     * playback (an authored reference should persist even when the drive
     * is absent). The hide filter applies ONLY to [libraryFeed] (browse/shuffle/queue-build),
     * never to this flow.
     *
     * Three immunity axes:
     *  1. Search query — unaffected by the library search text.
     *  2. Logical-view toggle — always physical; toggle applies only to [libraryFeed].
     *  3. Unreachable-root filter — disconnected-drive rows remain here.
     *
     * Semantics are physical; existing callsites that resolve playlist songIds remain on this flow.
     */
    val allSongsUnfiltered: StateFlow<List<Song>> = _allSongs.asStateFlow()


    private var rootedScrollStore: RootedScrollStore? = null

    /** The rule store collector's job; replaced, never added to, so there is one writer of [_rootedScrollRules]. */
    private var rootedScrollObserverJob: Job? = null

    private val _rootedScrollRules = MutableStateFlow<List<RootedScroll>?>(null)

    /**
     * The scrolls' stored rules, read live from their own store: `null` until the store has been read once
     * (the unread seed, indistinguishable from "the listener has no scrolls" if it were an empty list), then
     * the readable rules in stored order. ONE value, so "read yet?" and "what was read" cannot disagree.
     * Collected from the moment the store is bound ([bindRootedScrollStore]), subscribers or not. A store
     * that cannot be read (a flow that throws, or a stored value that is not a JSON array) leaves it where
     * it was: `null` at start, so the scrolls stay [RootedScrolls.Loading]. The edit methods return once
     * their edit is visible here, so a caller may look up the id it was handed; a write the list never shows
     * is still returned once the [ROOTED_VISIBILITY_WAIT_MS] (2 s) bound has passed ([rootedEdit]).
     */
    val rootedScrollRules: StateFlow<List<RootedScroll>?> = _rootedScrollRules.asStateFlow()

    /**
     * True from the rule store's FIRST read onward, and never before: [rootedScrollRules] is not null. The
     * twin of [manualPlaylistsLoaded] for the scrolls' own store. Derived from the list, not set beside it,
     * so it cannot disagree with it.
     */
    val rootedScrollsLoaded: StateFlow<Boolean> = _rootedScrollRules
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * The ids of the physical library rows the unreachable-root hide filter hides from the browse feed
     * ([allSongsUnfiltered] keeps them). Written by [startLibraryCollector] from the one assembled list's two mappings,
     * after [_filteredSongs]; empty on the fast path (no unreachable root). Private: its one reader is the
     * [rootedScrolls] transform, which folds it into each view (`RootedScrollView.unavailable`, the per-member
     * marker a folder playlist's card roll-up and detail list read), so the marker travels with the views it
     * annotates. Declared before [rootedScrolls], which reads it as it starts.
     */
    private val _unreachableSongIds = MutableStateFlow<Set<Long>>(emptySet())

    /**
     * The Rooted Scrolls, derived live: the rule list, the PHYSICAL
     * library [allSongsUnfiltered] (NEVER [libraryFeed]: a scroll's members are physical files, and a
     * member on an unreachable root is listed) and the scan state, through
     * [RootedScrollViews.derive], which also carries each view's unavailable members (the ones in
     * [_unreachableSongIds], read in this same pass). `settled` is `trusted && libraryScanCompleted && !isScanning`
     * (`trusted` is the library list's trust, read AFTER the list), through [RootedPickerModel.settled], the one producer. Computed on
     * [Dispatchers.Default]. [SharingStarted.Eagerly], so a resubscriber never meets a stale first frame
     * (seamlessness before efficiency); [stateIn] already publishes only a changed value.
     *
     * [RootedScrolls.Loading] only until BOTH the rule store ([rootedScrollRules] not null) and the library
     * collector ([librarySongsLoaded], one-way: set once by the collector's first list) have spoken once;
     * after that it is always [RootedScrolls.Ready], so a card never vanishes. Whether the library's list may
     * be TRUSTED is [librarySongsReady] (never [librarySongsLoaded], which stays true across a rescan): while
     * it is false (a full rescan's rebuild window) the views are derived over NO list, so every scroll reads
     * PENDING with no members (its name known, its count withheld, never NO_TRACKS), and it rises with
     * the first trusted read after the window. A rescan thus reads Members, Pending, Members.
     *
     * **Why the transform reads the library's state itself.** The four inputs are only TRIGGERS: each change
     * of the rule list, the library list, the library flags or the scan flags re-runs the transform, which
     * ignores the values the triggers carried for the library and reads `.value`s in a fixed order. The
     * values a `combine` on [Dispatchers.Default] hands over can be paired in any order across threads (a
     * stale in-window list with a fresh `ready`, then a NoTracks frame once the scan has fallen). The
     * library collector writes in one order and this reads in the opposite one: it drops `ready` BEFORE it
     * writes an in-window list, and writes a trusted list BEFORE it raises `ready` (`startLibraryCollector`);
     * so reading `ready` FIRST and the list AFTER means a `ready` read as true is followed by a list at least
     * as new as the trusted one. `ready` is read once more after the list: a window that opened between the
     * two reads makes the list suspect, and the pass reads as untrusted. That leaves no PRACTICAL interleaving
     * that pairs a trusted `ready` with an in-window list, though not none: one ABA remains, a pass stalled
     * between its two `ready` reads across a WHOLE rescan window (the drop, the in-window list, the close and
     * the next trusted raise), and even its frame is replaced by the pass the trusted list's own write
     * triggers. The scan flags are read last, and only matter once the list is trusted. A pass that reads a
     * moment-old state is followed by the pass its own trigger causes.
     */
    val rootedScrolls: StateFlow<RootedScrolls> = combine(
        _rootedScrollRules,
        allSongsUnfiltered,
        combine(_librarySongsLoaded, _librarySongsReady) { loaded, ready -> loaded to ready },
        combine(_libraryScanCompleted, _isScanning) { scanCompleted, scanning -> scanCompleted to scanning },
        _unreachableSongIds,
    ) { rules, _, _, _, _ ->
        val ready = _librarySongsReady.value // trust FIRST ...
        val loaded = _librarySongsLoaded.value
        val songs = allSongsUnfiltered.value // ... the list AFTER ...
        val trusted = ready && _librarySongsReady.value // ... and trust again: a window opened in between voids the list
        val settled = RootedPickerModel.settled(trusted, _libraryScanCompleted.value, _isScanning.value)
        val unreachable = _unreachableSongIds.value // the marker, read in the same pass as the list it annotates
        when {
            rules == null || !loaded -> RootedScrolls.Loading
            !trusted -> RootedScrolls.Ready(RootedScrollViews.derive(rules, emptyList(), settled = false), overSettledLibrary = false)
            else -> RootedScrolls.Ready(RootedScrollViews.derive(rules, songs, settled, unreachable), overSettledLibrary = settled)
        }
    }.flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.Eagerly, RootedScrolls.Loading)

    /**
     * Binds the rule store and starts the one collector of it. The ONE place the store is assigned, called
     * by [bindService] (a production [RootedScrollStore]) and by [bindRootedScrollStoreForTest].
     */
    private fun bindRootedScrollStore(store: RootedScrollStore) {
        rootedScrollStore = store
        observeRootedScrolls(store)
    }

    /**
     * Mirrors the rule store into [rootedScrollRules]. A store that cannot be read leaves the list as it
     * was (null at start, so [rootedScrolls] stays [RootedScrolls.Loading]) and never publishes an empty
     * list: a flow that throws is logged and the collection ends, and a stored value that is not a JSON
     * array arrives as a null emission, which is logged and skipped. An unreadable store is never read as
     * "no scrolls": either path raises [rootedScrollsUnreadable], and a good emission writes the list first
     * and clears the flag second.
     */
    private fun observeRootedScrolls(store: RootedScrollStore) {
        rootedScrollObserverJob?.cancel()
        rootedScrollObserverJob = viewModelScope.launch {
            store.scrolls
                .catch {
                    android.util.Log.e("PlaybackViewModel", "Rooted scroll store unreadable: ${it.message}")
                    _rootedScrollsUnreadable.value = true
                }
                .collect {
                    if (it == null) {
                        android.util.Log.e("PlaybackViewModel", "Rooted scroll store holds no readable array; left unread")
                        _rootedScrollsUnreadable.value = true
                    } else {
                        _rootedScrollRules.value = it // the list first, the flag second: a good read clears the posture
                        _rootedScrollsUnreadable.value = false
                    }
                }
        }
    }

    private val _rootedScrollsUnreadable = MutableStateFlow(false)

    /**
     * True while the rule store cannot be read: its flow
     * threw, or it emitted a stored value that is not a JSON array. Set in [observeRootedScrolls]' `catch` and
     * null branches; cleared by the next good emission. A flow that threw has ended, so the flag then holds for
     * the session. DERIVED from the collector's own outcome, never a timer: without it a permanently unreadable
     * store (rules null for ever) cannot be told from a slow one, and the Playlists tab would read as if the
     * listener had no folder playlists (a silent fallback, `charter.md` §VI.1). It drives the unreadable line,
     * the dimmed From Folder, the suppressed empty text, the export gate and a restored detail's notice.
     */
    val rootedScrollsUnreadable: StateFlow<Boolean> = _rootedScrollsUnreadable.asStateFlow()

    /**
     * Creates a Rooted Scroll over [folder] (a `FolderNode.path`). Answers the store's typed result:
     * [RootedScrollResult.Created] carries the new rule, whose id the caller navigates by, and is returned
     * once that rule is visible in [rootedScrollRules], or once the [ROOTED_VISIBILITY_WAIT_MS] (2 s) bound
     * has passed if the list never shows it ([rootedEdit]);
     * [RootedScrollResult.InvalidName] for a blank name; [RootedScrollResult.NameTaken] when another scroll
     * holds it; [RootedScrollResult.StoreFailed] when the store is not bound (the service is not up yet) or
     * could not write. Never silent.
     */
    suspend fun createRootedScroll(name: String, folder: String, includeSubfolders: Boolean): RootedScrollResult =
        rootedEdit { create(name, folder, includeSubfolders) }

    /** Renames the scroll [id]; the store's typed result, returned once the new name is visible in [rootedScrollRules] (or after the 2 s [ROOTED_VISIBILITY_WAIT_MS] bound, [rootedEdit]). */
    suspend fun renameRootedScroll(id: String, newName: String): RootedScrollResult =
        rootedEdit { rename(id, newName) }

    /** Sets whether the scroll [id] includes its folder's subfolders; the store's typed result, returned once visible (or after the 2 s [ROOTED_VISIBILITY_WAIT_MS] bound, [rootedEdit]). */
    suspend fun setRootedScrollIncludeSubfolders(id: String, includeSubfolders: Boolean): RootedScrollResult =
        rootedEdit { setIncludeSubfolders(id, includeSubfolders) }

    /**
     * Stores the listener's order for the scroll [id]: [visibleKeys] are the path
     * keys ([com.voxmachinaaudio.player.data.rooted.RootedScrollOrder.keyOf]) of the members as the listener
     * left them. The merge with the keys they did not see is built inside the store's one edit. The store's typed
     * result, returned once the new order is visible in [rootedScrollRules] (or after the 2 s
     * [ROOTED_VISIBILITY_WAIT_MS] bound, [rootedEdit]). Awaited and typed: never silent.
     */
    suspend fun reorderRootedScroll(id: String, visibleKeys: List<String>): RootedScrollResult =
        rootedEdit { setOrder(id, visibleKeys) }

    /** Deletes the rule [id] and nothing else (no file is touched); the store's typed result, returned once it has left [rootedScrollRules] (or after the 2 s [ROOTED_VISIBILITY_WAIT_MS] bound, [rootedEdit]). */
    suspend fun deleteRootedScroll(id: String): RootedScrollResult =
        rootedEdit { delete(id) }

    /**
     * Stores the listener's order of the folder playlists' cards: [orderedIds] are
     * rule ids as the group was left. One store edit, run in [viewModelScope] and awaited, so a caller cancelled
     * mid-write (the list leaving composition) cannot orphan a write that lands. The store's typed answer, never
     * silent: an unbound store (the service is not up yet) is [ShelfOrderResult.Failed]. Not awaited for visibility,
     * unlike [rootedEdit]: the Playlists tab holds its own pending-order window until [rootedScrollRules] shows the
     * order (`ShelfOrderSettle`), so nothing here waits on the list.
     */
    suspend fun reorderRootedPlaylists(orderedIds: List<String>): ShelfOrderResult {
        val store = rootedScrollStore ?: return ShelfOrderResult.Failed
        return viewModelScope.async { store.reorder(orderedIds) }.await()
    }

    /**
     * Runs one store edit in [viewModelScope] and awaits it, so a caller cancelled mid-write (a dialog's
     * scope leaving composition on rotation) cannot orphan a write that lands: the result is still
     * produced here, only the waiting stops. A write that landed ([RootedScrollResult.Written]) is not
     * reported until the list in [rootedScrollRules] shows it ([RootedScrollResult.Written.shownIn]), so the
     * caller never holds an id the list does not yet know; if the collector never shows it (an unreadable
     * store, a repeated id), the wait ends after [ROOTED_VISIBILITY_WAIT_MS] and the result is returned all
     * the same, because the write did land. An unbound store (captured as a local: the field is a
     * `var`) is [RootedScrollResult.StoreFailed], never silence.
     */
    private suspend fun rootedEdit(edit: suspend RootedScrollStore.() -> RootedScrollResult): RootedScrollResult {
        val store = rootedScrollStore ?: return RootedScrollResult.StoreFailed
        return viewModelScope.async {
            val result = store.edit()
            if (result is RootedScrollResult.Written) {
                val shown = withTimeoutOrNull(ROOTED_VISIBILITY_WAIT_MS) {
                    rootedScrollRules.first { rules -> rules != null && result.shownIn(rules) }
                }
                if (shown == null) android.util.Log.w("PlaybackViewModel", "Rooted scroll edit landed but was not seen in the rule list")
            }
            result
        }.await()
    }

    /**
     * Internal available-songs feed, derived from [SongDao.availableSongsPage] (the root-keyed
     * projection) with the unreachable-root hide filter applied in the ViewModel. Feeds
     * [libraryFeed] instead of [_allSongs].
     *
     * **Altitude choice:**
     * [_allSongs] and [allSongsUnfiltered] remain immune to the hide filter (it is NEVER
     * applied to them) and are sourced from the same single read: both feeds are driven from ONE
     * assembled [SongDao.availableSongsPage] list (two parallel full-table reads would double
     * the read cost on the hot path): one `combine`
     * (availableSongs × [unreachableRoots]) sets [_allSongs] from the UNFILTERED row mapping
     * and [_filteredSongs] from the hide-filtered mapping, atomically, per emission. This is
     * sound because [SongDao.RootKeyedRow.toSong] is field-for-field identical to
     * [SongDao.SongListRow.toSong] (proven by `ToSongParityTest`), so [_allSongs] is
     * byte-for-byte what `allSongs()` produced.
     *
     * Why filtering happens in Kotlin, not SQL:
     * The unreachable-roots set is runtime-only (not persisted, not a DB column).
     * SQL cannot join against an in-memory set; filtering must happen in Kotlin. The VM
     * layer is the correct boundary: it owns [unreachableRoots] via the coordinator and
     * is the natural chokepoint before [libraryFeed] is assembled.
     *
     * Why [_allSongs] still receives the UNFILTERED mapping (never the filtered one):
     * [_allSongs] backs [allSongsUnfiltered] which must be immune to the hide filter.
     * The combine assigns the pre-filter `allMapped` list to [_allSongs] unconditionally.
     */
    private val _filteredSongs = MutableStateFlow<List<Song>>(emptyList())

    /**
     * Mount witness coordinator — injected via Binder after [bindService] so the
     * [libraryFeed] rewire can read [unreachableRoots]. Null until service is bound.
     * @see bindService
     */
    private var mountWitnessCoordinator: com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator? = null

    /**
     * Combined discriminator for the Cantor Obscura auto-dismiss logic.
     * Emits a [Pair] of `(albumId, artistName)` derived
     * from the currently-playing track joined against [allSongsUnfiltered].
     *
     * - `.first` — `Long?` albumId. Null when
     *   no track is playing or the track is not found in the library snapshot.
     * - `.second` — `String?` artist string. Null when no track is playing. Trimmed at the
     *   consumer ([NowPlayingScreen] LaunchedEffect) to match artist equality.
     *
     * Declared after [_allSongs] so both upstream flows are initialised before this combine
     * references them — Kotlin class field init order is declaration order.
     *
     * Cost note: combine fires on every `_allSongs` emission (LibrarySync rescan replaces
     * wholesale). `distinctUntilChanged` filters at output; the O(n) `firstOrNull` walk runs
     * every emission but is bounded by rescan frequency. Using `SharingStarted.Eagerly` for
     * consistency with the rest of [PlaybackViewModel]'s reactive state pattern.
     * `distinctUntilChanged()` bounds emission cost; the cold-start cost of one extra
     * `combine` is negligible against the simplicity of always-warm semantics.
     */
    val currentPlayingAlbumAndArtist: StateFlow<Pair<Long?, String?>> = combine(
        _queueSnapshot,
        _allSongs,
    ) { snapshot, songs ->
        val currentTrackId = snapshot?.currentTrack?.id ?: return@combine Pair(null, null)
        val song = songs.firstOrNull { it.id == currentTrackId }
        Pair(song?.albumId, song?.artist)
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, Pair(null, null))

    /**
     * Currently-playing [Song] resolved from the queue snapshot, or null when no track
     * is loaded. Diagnostic-render-seam exposure only.
     *
     * Consumed at the UI render seam by Pipeline
     * Peek + Advanced Diagnostics for the non-DSD envelope hydration path:
     *
     *   val envelope = source.envelope
     *       ?: song?.let { Oracle.envelopeFromContainerFormat(it.containerFormat, it.compressionType) }
     *
     * Asymmetric carrier: `SourceMetadata.envelope` is populated
     * for DSD rows only via session-time parser stamping; non-DSD rows leave that field
     * null and derive envelope from `Song.containerFormat` (scan-time persisted) at
     * render time. The two chains converge here, never in the runtime factory layer.
     *
     * **Discipline pin:** this exposure exists
     * solely for the diagnostic render seam. Engine consumption is prohibited — the
     * audio pipeline is untouched.
     *
     * Same `combine(_queueSnapshot, _allSongs)` shape as
     * [currentPlayingAlbumAndArtist]; same distinctUntilChanged + Eagerly stateIn
     * sharing posture.
     */
    val currentSong: StateFlow<Song?> = combine(
        _queueSnapshot,
        _allSongs,
    ) { snapshot, songs ->
        val currentTrackId = snapshot?.currentTrack?.id ?: return@combine null
        songs.firstOrNull { it.id == currentTrackId }
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Charta-scoped per-track pressing-provenance read.
     *
     * Thin suspend delegate to [readChartaProvenance] (the network-sentinel guard, then [SongDao.chartaProvenance])
     * over this view model's [songDao] — the Charta's read (the share card makes the same read once,
     * through the same helper, over its own owner's DAO provider, ShareWitnessCraft).
     * Callers: a `produceState` inside
     * the Charta composable, keyed off the same `queueSnapshot?.currentTrack?.id` that
     * drives `chartaSong` (carrier-atomicity contract) — NOT a VM `StateFlow`.
     * Returns null when [songDao] is not yet bound or the track/row is absent (honest
     * absence; no rows render).
     *
     * **Note:** sharing a key with `chartaSong` does NOT mean
     * provenance and title/artist advance in the same recomposition — `chartaSong` is
     * derived synchronously (already-in-memory lookup) while this is an async DB read
     * that lands one or more dispatcher hops later, so the `produceState` carrier can
     * retain the previous track's value for one or more frames after a rapid
     * track-skip. The stale-track guarantee is delivered by a SYNCHRONOUS id-guard at
     * render time in `ChartaTagColumn` (`NowPlayingScreen.kt`), which compares the
     * carrier's `id` against the currently-displayed song's id and prunes all four
     * rows to honest-absence on a mismatch — not by co-advancement of this carrier.
     */
    suspend fun chartaProvenance(id: Long): com.voxmachinaaudio.player.data.db.ChartaProvenance? {
        // The network-sentinel guard lives in readChartaProvenance.
        val dao = songDao ?: return null
        return readChartaProvenance(dao, id)
    }

    /**
     * Charta-scoped per-track back-cover read.
     *
     * Thin suspend delegate to [SongDao.versoCarrier][com.voxmachinaaudio.player.data.db.SongDao.versoCarrier]
     * — same call shape as [chartaProvenance] (one DAO read, called from a
     * `produceState` keyed off the same `queueSnapshot?.currentTrack?.id` that drives
     * `chartaSong`/`chartaProvenance`). Returns null when [songDao] is not yet bound or
     * the track/row is absent (honest absence, no node renders). Reads the
     * scan-resolved file-path cache column only, never the network.
     */
    suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? {
        // Same network-sentinel guard as
        // chartaProvenance above (streamed tracks have no library row).
        if (!chartaLibraryCarrierEligible(id)) return null
        return songDao?.versoCarrier(id)
    }

    /**
     * Charta-scoped ALBUM-level pressing-provenance read.
     * Thin suspend delegate over [SongDao.albumChartaProvenance] +
     * [com.voxmachinaaudio.player.ui.screens.assembleAlbumChartaProvenance] — mirrors
     * [chartaProvenance]'s call shape (Charta-only, one DAO read, called from a
     * `produceState` keyed on the album's id).
     *
     * Excludes `albumId == 0L` (Samsung OEM corrupt rows) by returning `null` WITHOUT
     * querying the DAO — mirrors [com.voxmachinaaudio.player.ui.components.CantorObscuraPanel]'s
     * `albumLookup` guard. Negative synthetic ids (filesystem songs) are admitted and
     * passed through to the DAO unchanged.
     *
     * **This function owns only the guard + bind-check + DAO call**
     * — the six-field fan-out (which DAO column maps to which carrier field, reduced via
     * `unanimousOrNull`) is extracted to the pure
     * [com.voxmachinaaudio.player.ui.screens.assembleAlbumChartaProvenance], unit-tested
     * in `AlbumChartaAssemblyTest` for the field-swap guard (all six DAO columns map onto
     * the CORRECT carrier field) without needing a `ViewModel` or coroutine scope.
     *
     * Returns `null` when [songDao] is not yet bound; otherwise always returns a carrier
     * (never null on a merely-untagged album — individual fields are null instead, and
     * [com.voxmachinaaudio.player.ui.screens.AlbumChartaRows] renders no row for those).
     */
    internal suspend fun albumChartaProvenance(
        albumId: Long,
    ): com.voxmachinaaudio.player.ui.screens.AlbumChartaProvenance? {
        if (albumId == 0L) return null
        val rows = songDao?.albumChartaProvenance(albumId) ?: return null
        return com.voxmachinaaudio.player.ui.screens.assembleAlbumChartaProvenance(rows)
    }

    /**
     * Charta-scoped measured-source provenance read.
     *
     * **Same call shape as [chartaProvenance]** (thin suspend delegate, one
     * DAO read, called from a `produceState` keyed off the same
     * `queueSnapshot?.currentTrack?.id` carrier, id-guarded at render time in
     * the Charta composable), so it inherits the Charta's existing async-carrier discipline rather than inventing a second one.
     *
     * **No re-derivation of engine internals (diagnostic surface charter
     * C1/C2 — "consumers observe, never reclassify").** [hasStoredMeasurement]
     * is a direct [LoudnessMeasurementDao.findBySongId] presence check — the
     * SAME table [com.voxmachinaaudio.player.engine.PlaybackEngine.prefetchAndSeedLoudnessGain]
     * itself reads at session-build time (no re-derivation, a parallel read
     * of the identical row). [boostRefused] is computed by calling
     * [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select]
     * — the SAME side-effect-free function the engine calls to seed
     * the gain — with `sessionTags = null` (the tag-bootstrap tier's
     * session-probed tags live only in engine-private state and are not
     * re-derivable here without risking staleness; the Charta reports
     * [boostRefused] ONLY for the tier-1 Measured case, where the stored
     * `integratedLufs`/`truePeakDbtp` are the complete, fresh inputs the
     * SAME oracle the engine calls would use). This is calling the oracle a
     * second time with the same inputs, not reclassifying a different
     * result — the identical discipline [AssayRowFormat]/[AssayDialogCopy]
     * already apply to a completed [com.voxmachinaaudio.player.audio.assay.AssayResult].
     *
     * @param id The currently-displayed track's songId.
     * @param normalizationSource The engine's live
     *   [com.voxmachinaaudio.player.engine.gain.NormalizationSource]
     *   selection — the caller reads this from
     *   [com.voxmachinaaudio.player.engine.PlaybackEngine.normalizationSourceFlow]
     *   (a real `StateFlow`, not re-derived here).
     * @return null when [songDao]/the loudness DAO is not yet bound, or the
     *   track id is invalid — plain absence, no rows render (mirrors
     *   [chartaProvenance]'s own null contract).
     */
    suspend fun measuredSourceProvenance(
        id: Long,
        normalizationSource: com.voxmachinaaudio.player.engine.gain.NormalizationSource,
    ): com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance? {
        if (id <= 0L) return null
        val loudnessDao = loudnessMeasurementDaoForHarvest ?: return null
        val stored = try {
            loudnessDao.findBySongId(id)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            return null
        }
        // Display-time DSD-cohort derivation (no schema
        // column) via the SAME single derivation point SongEntity.toSong()
        // already uses (mimeType/compressionType against the DSD MIME/4CC
        // sets), not a hand-rolled second predicate.
        val isDsd = songDao?.findSongById(id)?.toSong()?.isDsd ?: false
        val selection = com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
            measuredLufs = stored?.integratedLufs,
            measuredTruePeakDbtp = stored?.truePeakDbtp,
            sessionTags = null,
        )
        // The disclosure is rebased on the display mirror of the native law, display-only. A boost the
        // track's peak held (or could not bound) is DIGITAL's; on HARDWARE the file's peak bounds nothing and the unit's own bound applies, read here at the setpoint and range in hand.
        val boostLimit = (selection as? com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.Measured)
            ?.let {
                com.voxmachinaaudio.player.engine.gain.appliedNormalization(
                    sink = _rgSink.value,
                    wantDb = it.wantDb,
                    creditDb = 0f,
                    ceilingDb = it.ceilingDb,
                    peakValid = it.peakValid,
                    // HARDWARE: the unit's bound at the setpoint and range in hand when the row is read (read at the keys' changes).
                    volumeDb = if (_rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) engine?.hvcVolumeDbValue ?: 0f else 0f,
                    range = if (_rgSink.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) engine?.hvcVolumeRange else null,
                    // DIGITAL: the native min against the live user lever pair (no duck), so the disclosure matches what the stage applies.
                    leverMaxLinear = _digitalLeverMax.value,
                ).limit
            } ?: com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE
        val boostRefused = boostLimit == com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NO_PEAK ||
            boostLimit == com.voxmachinaaudio.player.engine.gain.NormalizationLimit.PEAK_CEILING
        return com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance(
            normalizationSource = normalizationSource,
            hasStoredMeasurement = stored != null,
            isDsd = isDsd,
            provenance = stored?.provenance,
            boostRefused = boostRefused,
            boostLimit = boostLimit,
            // Raw stored LUFS, same `stored` read
            // this builder already holds — never derived from the clamped/applied
            // gain.
            integratedLufs = stored?.integratedLufs,
        )
    }

    /**
     * The current track's persisted, offline true-peak measurement.
     * Same DAO field this
     * ViewModel's own [measuredSourceProvenance] already reads at
     * `PlaybackViewModel.kt:2424` (`stored?.truePeakDbtp`) — a thin sibling
     * read, not a second derivation path, because [measuredSourceProvenance]'s
     * own return shape ([com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance])
     * does not carry the dBTP field (LUFS-only, per that class's own KDoc).
     *
     * Null when [songDao]/the loudness DAO is not yet bound, the id is
     * invalid, or the track has no stored measurement / no true-peak column
     * value yet (offline assay hasn't run) — plain absence, never a
     * fabricated value.
     *
     * @param id The currently-displayed track's songId — caller reads this
     *   from [currentSong] the same way [measuredSourceProvenance]'s callers
     *   already do (`produceState(key1 = currentSong?.id) { ... }`).
     */
    suspend fun sourceTruePeakDbtp(id: Long): Double? {
        if (id <= 0L) return null
        val loudnessDao = loudnessMeasurementDaoForHarvest ?: return null
        return try {
            loudnessDao.findBySongId(id)?.truePeakDbtp
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            null
        }
    }

    // Source assay: in-memory, track-scoped cache of the forensic source assay. Trigger =
    // Charta summon (auto-fire); lifetime =
    // track, not surface: dismiss lets the decode continue to completion and
    // cache; track change cancels the in-flight decode as stale.
    //
    // Nothing persisted — no Room schema, no DAO.
    // Cache lives here (PlaybackViewModel, config-survivable) rather than in
    // Compose `remember` — rotation must not
    // discard an in-flight or completed assay.
    //
    // The Share job is a SECOND, independent decode
    // of its own, owned by the process-lived ShareWitnessCraft, not by this view model: it calls
    // the same result-returning core ([com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore])
    // on its own coroutine, through the same process gate ([assayDecodeGate] is
    // AssayDecodeGate.shared), and never reads or writes this slot, [_assayResult] or
    // [_assayProgress]. A track change does not cancel it; it finishes on the song the card was
    // struck for. (The Charta's lifetime rules above are for the Charta's decode only.)

    private val _assayResult = MutableStateFlow<com.voxmachinaaudio.player.audio.assay.AssayResult?>(null)

    /**
     * Current track's [com.voxmachinaaudio.player.audio.assay.AssayResult],
     * or null when no assay has been triggered yet / the cache was cleared on
     * track change. [com.voxmachinaaudio.player.audio.assay.AssayResult.sealed]
     * distinguishes "decode complete" from a stale/no-op read. Renderers
     * must gate on `sealed`, not merely non-null (no interim
     * data leak).
     */
    val assayResult: StateFlow<com.voxmachinaaudio.player.audio.assay.AssayResult?> =
        _assayResult.asStateFlow()

    /**
     * Live decode-progress fraction
     * for the loading affordance, `[0.0, 0.99]` while a decode is in flight,
     * or null (no bar — indeterminate cog only) when no decode has emitted a
     * valid fraction yet, on a cache hit, or on track change.
     *
     * **Separate `StateFlow`, not folded into [AssayGeneration]'s CAS object**:
     * this
     * is high-frequency (~180-235 emissions over a 15-20s decode)
     * fire-and-forget UI state with no publish-race semantics of its own; a
     * `compareAndSet` + allocation per slice would pollute the carefully-
     * reasoned single-flight/generation primitive above for no benefit.
     *
     * **Belt (to the driver's `isSuperseded` suspenders).** The write
     * lambda passed to [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s
     * `onProgress` in [triggerAssay] re-checks the emitting generation against
     * [currentAssayGeneration] before writing here — mirroring the
     * `_assayResult` publish gen-guard just below. This closes the TOCTOU
     * window between the driver's own `isSuperseded()` check and its
     * `onProgress` call to at most one sub-100ms stale-fraction flash
     * (an accepted margin).
     */
    private val _assayProgress = MutableStateFlow<Float?>(null)

    /** Public read side of [_assayProgress] — see that field's KDoc. */
    val assayProgress: StateFlow<Float?> = _assayProgress.asStateFlow()

    /**
     * One in-flight (or most-recently-completed) assay decode attempt.
     *
     * **Single-flight cap + guard-field synchronization.**
     * Bundles the song identity, driver, and thread that were
     * three independent plain `var`s (`assaySongId`/`assayDriver`/
     * `assayThread`) read across threads (main + assay background) with no
     * happens-before relationship — the cache-poisoning guard in
     * [triggerAssay]'s decode-completion callback (`assayDriver === driver`)
     * relied on a plain-var read racing a plain-var write. Folding all three
     * into one object behind an [java.util.concurrent.atomic.AtomicReference]
     * gives every read/write of "the current generation" a single atomic,
     * publish-safe operation — no partial-update window where e.g.
     * `assaySongId` has advanced but `assayDriver` has not.
     *
     * `generation` is a strictly-increasing counter — the completion
     * callback's identity check compares generation numbers (via
     * [AtomicReference.compareAndSet]) rather than driver reference equality,
     * so only the *latest* generation's result is ever published, and a
     * same-tick double-fire of [triggerAssay] / the `currentSong` collector
     * cannot let a stale generation's completion win a race against a
     * freshly-started one (the dropped-decode race).
     */
    private class AssayGeneration(
        val generation: Long,
        val songId: Long?,
        val driver: com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver?,
        val thread: Thread?,
    ) {
        companion object {
            val EMPTY = AssayGeneration(generation = 0L, songId = null, driver = null, thread = null)
        }
    }

    /** Monotonic generation counter — every [triggerAssay] call and every
     *  track-change cancellation advances this, so stale in-flight decodes
     *  can always be identified by generation-number mismatch. */
    private val assayGenerationCounter = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * The current (single-flight) assay generation. All reads/writes of the
     * song identity + driver + thread triple go through this one atomic —
     * see [AssayGeneration] KDoc for why they are one atomic rather than three plain vars.
     */
    private val currentAssayGeneration =
        java.util.concurrent.atomic.AtomicReference(AssayGeneration.EMPTY)

    /**
     * Concurrent-decode resource cap.
     *
     * The generation machinery above bounds which generation's *result* is
     * ever published (cache-poisoning closed) — it does NOT by itself bound
     * how many decode *threads* can be transiently alive, each holding an
     * open FD + native decoder handle, under rapid dismiss/skip/re-summon
     * faster than the ~80ms slice + up to 500ms `stopAndJoin` teardown
     * window. Every [AssayDecodeDriver] this ViewModel constructs is handed
     * the one process-wide gate,
     * [com.voxmachinaaudio.player.audio.assay.AssayDecodeGate.shared]
     * which the Share card's decode
     * also passes, so the single-permit resource bound holds across
     * generations, across view models and across the Share craft that
     * outlives them. See [AssayDecodeGate] KDoc for the full mechanism.
     */
    private val assayDecodeGate = com.voxmachinaaudio.player.audio.assay.AssayDecodeGate.shared

    companion object {
        /**
         * The scope of a DSP store write that follows an engine push already made. It has the same shape as `viewModelScope`
         * (`SupervisorJob` + `Main.immediate`, so a write starts and orders as it did there) but is never cancelled, so a save
         * outlives the ViewModel: one cleared inside a write's debounce window cannot leave the store behind the engine.
         * It is created on first use, so loading the class touches no dispatcher.
         */
        private val dspSaveScope by lazy {
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate,
            )
        }

        /**
         * The pending debounced [eqConfigStore] save of [updateEqConfiguration]: cancelled and relaunched by every
         * `immediate=false` (drag-stream) call, which saves after a 275 ms settle window (the window of
         * [notifyHereticalDspConfigChanged]); an `immediate=true` commit cancels it and saves at once, so a committed config
         * is never lost to a debounce that never fires. It lives here, beside [dspSaveScope], as ONE job shared by every
         * ViewModel: a save outlives its ViewModel, so a newer save from any ViewModel must be able to cancel it, and only the
         * newest value lands. Read and written on Main.immediate only, so it needs no `@Volatile`. It is never cancelled on clear.
         */
        private var eqConfigSaveDebounceJob: Job? = null

        /** One resampler filter-mode change per second ([resamplerModeChangeEnabled]). */
        private const val RESAMPLER_CHANGE_DWELL_MS = 1_000L

        /** Bounded [Thread.join] wait in [cancelAssayAsync] — see that
         *  function's KDoc for why this is defensive-only, not the expected
         *  path. */
        private const val ASSAY_CANCEL_JOIN_TIMEOUT_MS = 1_500L

        /** Coverage-witness poll cadence — see [loudnessCoverageSnapshot]
         *  KDoc. A background-awareness surface, not a live meter; a coarse
         *  cadence costs nothing the listener would notice and keeps the
         *  three-count poll cheap over a library-scale table. */
        private const val LOUDNESS_COVERAGE_POLL_MS =
            com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.COVERAGE_POLL_INTERVAL_MS

        /** Bound on the coverage poll's WorkManager read; well inside one poll interval. The figure is
         *  shared with the re-kick's running-read. */
        private const val BACKFILL_RUNNING_READ_TIMEOUT_MS =
            com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.RUN_STATE_READ_TIMEOUT_MS

        /** Poll cadence of
         *  [acoustIdEnrichmentProgressStatus]/[discogsEnrichmentProgressStatus].
         *  Shares [LOUDNESS_COVERAGE_POLL_MS]'s own cost class
         *  (a handful of indexed COUNTs plus one non-sargable COUNT per source
         *  per tick, an accepted cost) but NOT its cadence: the two loops
         *  own their own subscriber gate (see the block header comment
         *  above the AcoustID/Discogs poll loops) — both SUSPEND on
         *  `subscriptionCount.first { it > 0 }` and pay this tick's cost only
         *  while the AcoustID/Discogs settings screen is actually on-screen and
         *  collecting. That bounded window is what makes 3s affordable here:
         *  the non-sargable COUNT is not a steady-state always-on cost, unlike
         *  [LOUDNESS_COVERAGE_POLL_MS]'s own unconditional per-tick poll, so
         *  this cadence can track the review screen's reactive feel without
         *  the always-on tradeoff [LOUDNESS_COVERAGE_POLL_MS]'s coarser 10s
         *  is bought against. */
        private const val ENRICHMENT_PROGRESS_POLL_MS = 3_000L
    }

    /**
     * Summon entry point — call when the Pressing Sheet overlay opens
     * (auto-fire on every summon).
     * Cache-hit on re-summon of the same track (no-op if the current
     * generation's song identity already matches and a decode is in flight
     * or has sealed).
     *
     * No-ops silently if no track is playing or [appContext] is not yet
     * available — the assay is best-effort diagnostic content, never a hard
     * dependency of the Charta's bibliographic "papers" section.
     *
     * Called from the Compose/main thread (the Charta summon gesture site).
     * The stale-decode cancel this may trigger is dispatched onto
     * [Dispatchers.Default] — see [cancelAssayAsync] — so this function
     * itself never blocks the caller.
     *
     * **Single-flight result-publish:** only the latest generation's
     * *result* is ever published to [_assayResult]. [triggerAssay] and
     * [observeAssayTrackChange]'s `currentSong` collector both advance
     * [assayGenerationCounter] before starting/cancelling — a same-tick
     * double-fire (both observing a track change in the same dispatch)
     * cannot let one cancel the generation the other just started, because
     * whichever call wins the atomic swap owns the live generation and the
     * loser's cancel targets a generation number that is already stale (a
     * no-op against the winner's fresh driver).
     *
     * **One active decode at a time (a resource bound,
     * not a result-only bound):** the
     * generation counter above bounds *results*, not
     * *resources*. A separate [assayDecodeGate] bounds the actual FD /
     * native-decoder-handle footprint to at most one live holder at a time
     * — a driver whose generation is superseded before it wins the gate
     * bails without ever opening anything. Decode-thread *spawning* is
     * still one-per-[triggerAssay] call (cheap, stack-only until the gate is
     * won); it is the resource-holding section inside
     * [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.run]
     * that is capped. See [assayDecodeGate]'s KDoc and
     * [com.voxmachinaaudio.player.audio.assay.AssayDecodeGate]'s KDoc
     * for the full mechanism.
     */
    fun triggerAssay() {
        val song = currentSong.value ?: return
        // The deliberate network wall. A network
        // track carries the sentinel id 0L and no local file; the assay decodes
        // the WHOLE source, which over a stream means pulling the entire file
        // across the connection — so the measurement is not performed (the
        // Charta states this absence in one line; see NETWORK_ASSAY_ABSENCE_LINE
        // in NowPlayingScreen.kt). Today [currentSong] is structurally null for
        // network tracks (library-snapshot derivation), so this guard is a
        // belt to that suspenders — an explicit, unit-pinned wall
        // (AssayNetworkWallTest) rather than an accident of derivation shape.
        if (!assayEligibleForCharta(song.id)) return
        val ctx = appContext ?: return

        val existing = currentAssayGeneration.get()
        if (existing.songId == song.id && (existing.driver != null || _assayResult.value?.sealed == true)) {
            // Cache-hit — decode in flight or already sealed for this track.
            // On a sealed cache-hit the cached AssayResult renders straight to rows, so a
            // stale progress fraction left over from the original decode must
            // not survive to flash under the (now bypassed) loading branch.
            // A driver still in flight is left alone — its own emissions
            // continue to publish normally.
            if (_assayResult.value?.sealed == true) {
                _assayProgress.value = null
            }
            return
        }

        // New track (or first summon this track) — cancel any stale prior
        // decode before starting the new one. Track-change cancellation is
        // also handled by the currentSong collector below; this covers the
        // same-call-site race where triggerAssay() itself observes the song
        // change before the collector does. Fire-and-continue: the new
        // driver below is independent of the old one's teardown completing
        // first — per-instance HandleRegistry isolation
        // means the old and new native decoder instances do not collide
        // even while both are momentarily alive; the assayDecodeGate single
        // permit (not this cancel call) is what actually bounds the two to
        // never both hold an FD/handle concurrently.
        cancelAssayAsync()

        _assayResult.value = null
        // Reset ordering.
        // Mirrors _assayResult's reset immediately above:
        // set BEFORE thread.start(), in source order, so this generation's
        // decode thread cannot race its own reset — the happens-before is
        // established here, not left to chance.
        _assayProgress.value = null

        val nextGen = assayGenerationCounter.incrementAndGet()
        val driver = com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver(
            context = ctx,
            song = song,
            gate = assayDecodeGate,
            // Checked at the gate (post-permit-acquisition, pre-openPipeline)
            // inside AssayDecodeDriver.run() — a generation superseded while
            // parked waiting for the single permit bails without opening an
            // FD. Cheap-and-safe to read from the decode thread: a plain
            // AtomicReference.get(), no lock.
            isSuperseded = { currentAssayGeneration.get().generation != nextGen },
            // Belt (to the driver's own isSuperseded suspenders): only
            // write _assayProgress if the emitting generation is still the
            // one of record at write-time. This is a second, independent
            // check from the driver's pre-emission isSuperseded() gate —
            // together they bound cross-generation bleed to at most one
            // sub-100ms stale flash (an accepted margin).
            // Mirrors the _assayResult publish gen-guard below.
            onProgress = { fraction ->
                if (currentAssayGeneration.get().generation == nextGen) {
                    _assayProgress.value = fraction
                }
            },
        )

        // Live wiring.
        // Consent-gated: assayStarted/assayFinished
        // only fire when acquisition is enabled — an assay that fires
        // regardless of consent would still be harmless in ISOLATION
        // (assayInFlight merely pauses speculative work that, absent
        // consent, is not running anyway), but gating here keeps the
        // broker's assay-slot machinery entirely quiescent for a listener
        // who has never opted in, matching the principle that nothing runs unbidden
        // in spirit even for this read-mostly bookkeeping call.
        val acquisitionIsEnabled = _acquisitionEnabled.value
        val assayToken = if (acquisitionIsEnabled) {
            com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared.assayStarted(song.id)
        } else {
            null
        }

        val thread = Thread({
            runAssayDecodeAndHarvest(
                decode = assayDecodeForTest?.invoke(song, assayDecodeGate) ?: driver::run,
                assayToken = assayToken,
                nextGen = nextGen,
                songId = song.id,
                acquisitionIsEnabled = acquisitionIsEnabled,
            )
        }, "assay-decode-${song.id}")

        val newGeneration = AssayGeneration(
            generation = nextGen,
            songId = song.id,
            driver = driver,
            thread = thread,
        )
        currentAssayGeneration.set(newGeneration)
        thread.start()
    }

    /**
     * The assay decode thread's body — extracted from [triggerAssay]'s
     * `Thread {}` lambda so the try/finally shape (now in
     * [com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore]) is directly exercisable by a test without spinning
     * up a real background [Thread] (a test can call this on the calling thread
     * with a fake/throwing [driver]). This
     * is the Charta's wrapper: the core (top-level
     * [com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore],
     * the one decode path the Share decode also calls) runs the decode, then this
     * publishes by generation, then harvests.
     *
     * **Slot-leak guard.** Calling
     * [LoudnessDecodeBroker.assayFinished] as the FIRST statement after
     * `driver.run()` returned — an uncaught throw from [AssayDecodeDriver.run]'s
     * own unguarded tail would skip it, leaving
     * [assayToken]'s slot held forever. [ScanGovernor.decide] halts ALL
     * speculative acquisition while [LoudnessDecodeBroker.assayInFlight] is
     * true — a single uncaught assay-decode exception would silently
     * stop the ENTIRE scanner/backfill pipeline. The broker holds a SET of
     * live (song, attempt) entries, and that set heals ONLY through
     * [LoudnessDecodeBroker.assayFinished] (a later summon does not clear an
     * earlier attempt). The `try`/`finally` in
     * [com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore] makes
     * [assayFinished] fire on every exit path — normal return, or ANY thrown
     * exception — so the entry is never left held.
     *
     * @param decode The decode call — production passes `driver::run`
     *   ([com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.run]);
     *   a test passes a fake/throwing lambda directly, with no [Thread] and
     *   no real [AssayDecodeDriver] construction required (that class is
     *   `internal` and needs a real `Context`/`Song` to construct — the
     *   lambda seam avoids needing either just to exercise this function's
     *   OWN try/finally shape).
     * @param assayToken The broker claim token from [triggerAssay]'s
     *   consent-gated `assayStarted` call, or null if acquisition was
     *   disabled at summon time (no broker interaction at all in that case).
     * @param nextGen This decode's generation number — a result is only
     *   published if [currentAssayGeneration] still names this generation
     *   at completion time (cancelled/superseded decodes never publish).
     * @param songId The summoned track's id — used for the harvest's
     *   [SongDao.findSongById] re-read and for [AssayHarvest.harvest]'s own
     *   anchor stamp.
     * @param acquisitionIsEnabled Snapshot of the consent gate at summon
     *   time — gates the harvest write identically to how it gated the
     *   `assayStarted` call (KDoc there).
     *
     * **Propagates, never swallows.** `try`/`finally` with no `catch` — an
     * exceptional [decode] still re-throws after [assayToken]'s slot is
     * released; this function only guarantees the BROKER never leaks, it
     * does not hide the underlying failure from whatever (if anything)
     * observes the decode thread's uncaught-exception handler.
     *
     * `internal` (test seam) — [PlaybackViewModelAssayLoudnessBrokerWiringTest]
     * calls this directly with a throwing lambda to exercise the
     * exception-injection case without a real background [Thread].
     */
    internal fun runAssayDecodeAndHarvest(
        decode: () -> com.voxmachinaaudio.player.audio.assay.AssayResult?,
        assayToken: com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.AssayToken?,
        nextGen: Long,
        songId: Long,
        acquisitionIsEnabled: Boolean,
    ) {
        val result = com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore(decode, assayToken)

        // Only publish if this generation is still the one of record —
        // compareAndSet against the exact generation object this thread
        // was started with, so a cancelled/superseded decode's result
        // (null, or a late-finishing sealed result racing a cancel)
        // can never land in the cache even under concurrent completion.
        if (result != null) {
            val liveGen = currentAssayGeneration.get()
            if (liveGen.generation == nextGen) {
                _assayResult.value = result
            }

            // Base order: publish, THEN harvest.
            if (acquisitionIsEnabled) harvestAssayResult(result, songId)
        }
    }

    /**
     * One-way harvest: assay -> store ("completion-conditional... a completed result is harvested into
     * the store"). The caller gates it on consent ([acquisitionIsEnabled] as snapshotted at the decode's
     * start, identically to its `assayStarted`). Keyed by [songId] (re-read through [SongDao.findSongById]),
     * never the playing song. Fire-and-forget on the Charta's decode thread, matching the house "harvest is
     * opportunistic, never load-bearing for playback" doctrine. The Charta's harvest, with this view model's DAOs,
     * through the one re-read-and-harvest helper
     * ([com.voxmachinaaudio.player.data.loudness.scan.harvestAssayForSong]) the Share decode also calls with its
     * owner's own DAO provider (ShareWitnessCraft).
     */
    internal fun harvestAssayResult(
        result: com.voxmachinaaudio.player.audio.assay.AssayResult,
        songId: Long,
    ) {
        val dao = songDao
        val loudnessDao = loudnessMeasurementDaoForHarvest
        if (dao != null && loudnessDao != null) {
            kotlinx.coroutines.runBlocking {
                com.voxmachinaaudio.player.data.loudness.scan.harvestAssayForSong(dao, loudnessDao, songId, result)
            }
        }
    }

    /**
     * Signal cancellation to the in-flight assay decode (if any) and clear
     * the current generation immediately, **without** blocking for the
     * background thread to actually exit. Safe to call from the main
     * thread. Does NOT clear [_assayResult].
     *
     * This is the non-blocking half of cancellation — see
     * [cancelAssayAsync] for the version that also awaits full quiescence
     * (off-main-thread) before completing, which is what the
     * no-teardown/init-race guarantee actually requires.
     */
    private fun signalAssayCancel(): Thread? {
        val generation = currentAssayGeneration.getAndSet(AssayGeneration.EMPTY)
        generation.driver?.cancel()
        return generation.thread
    }

    /**
     * Cancel the in-flight assay decode and await full quiescence — **off
     * the calling thread**. Launches a [Dispatchers.IO] coroutine that
     * blocks on [Thread.join] there, never on the caller's thread (which in
     * practice is always the main thread: both call sites —
     * [triggerAssay]'s stale-decode cleanup and [observeAssayTrackChange]'s
     * `currentSong` collector — run on `viewModelScope`'s default Main
     * dispatcher).
     *
     * **Dispatchers.IO, not Dispatchers.Default.**
     * [Dispatchers.Default] is sized to the CPU core count (as few as 2 on a
     * low-end device) and is shared with genuine CPU-bound coroutine work
     * elsewhere in the engine; a blocking [Thread.join] parked there can
     * head-of-line-block unrelated `Default`-dispatched work on a 2-core
     * part. [Dispatchers.IO] is sized for blocking operations and is the
     * correct dispatcher for a bounded blocking join.
     *
     * **No teardown/init race.** [AssayDecodeDriver.cancel] only flips
     * a flag the decode loop observes at its next throttle-slice boundary;
     * the loop's own [AssayDecodeDriver] then calls
     * `BufferedSourcePipeline.Pipeline.stopAndJoin` internally before
     * `AssayDecodeDriver.run` returns — neither is synchronous with the
     * `cancel()` call itself. The [Thread.join] here (bounded — see
     * [ASSAY_CANCEL_JOIN_TIMEOUT_MS]) closes that gap: once the launched
     * coroutine completes, the assay's native decoder handle is guaranteed
     * closed.
     *
     * This function does NOT block the caller — it is fire-and-forget from
     * the main thread's perspective. That is safe for the actual
     * requirement (no race between the *assay's own* native teardown and
     * the *next track's* native init) because those are two independent
     * decoder instances (per-instance `HandleRegistry`, no
     * shared native state); the assay's old decode quiescing a few
     * milliseconds after the next track's session creation begins cannot
     * corrupt the next track's session. What is forbidden is a *shared*
     * teardown/init race, which does not exist here by construction.
     *
     * The join timeout is a defensive bound only: [AssayDecodeDriver]'s own
     * throttle slice is short (~80ms read window plus a yield) and
     * [BufferedSourcePipeline.Pipeline.stopAndJoin] has its own 500ms
     * internal bound, so in practice this resolves well under the timeout.
     */
    private fun cancelAssayAsync() {
        val thread = signalAssayCancel() ?: return
        if (!thread.isAlive) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                thread.join(ASSAY_CANCEL_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /**
     * Track-change cancellation. Observes [currentSong] and cancels
     * any in-flight assay decode plus clears the cache the moment the
     * playing track changes — a stale seal must never survive into the next
     * track's cache slot.
     *
     * Reads only the Charta's slot ([currentAssayGeneration]): it neither cancels nor
     * needs a flag for a Share job, which runs on its
     * own coroutine and finishes on the song it was struck for.
     *
     * Distinct from [cancelAssayAsync] (which only stops the driver): this
     * also clears [_assayResult] so [triggerAssay] on the new track is
     * treated as a fresh summon, not a cache-hit against the old track's
     * identity. [cancelAssayAsync] → [signalAssayCancel] already resets the
     * generation to [AssayGeneration.EMPTY] (songId == null), so a bare
     * comparison against the live generation's `songId` is sufficient here.
     *
     * Also clears [_assayProgress]
     * alongside [_assayResult]. [cancelAssayAsync] → [signalAssayCancel] has
     * already advanced the live generation to [AssayGeneration.EMPTY] by the
     * time this line runs, so any in-flight decode's `onProgress` gen-check
     * in [triggerAssay] will already fail against the new (empty) generation
     * — this clear is the belt that removes the *already-published* stale
     * fraction from the surface immediately, rather than leaving it to hang
     * until the next [triggerAssay] call resets it.
     */
    private fun observeAssayTrackChange() {
        viewModelScope.launch {
            currentSong.collect { song ->
                if (song?.id != currentAssayGeneration.get().songId) {
                    cancelAssayAsync()
                    _assayResult.value = null
                    _assayProgress.value = null
                }
            }
        }
    }

    // Share exports one crafted PNG of what is playing. The craft is owned by the
    // process-lived [com.voxmachinaaudio.player.share.ShareWitnessCraft]: its one state (idle, crafting, pending,
    // rendering), the pending slot and its take, the hand-back, the finish, the write, the toasts and the haptic. This
    // class is a facade: at the tap it reads every input as a value and hands them over, and the job holds no reference to
    // this view model after the tap, so a view model cleared mid-craft (an Activity finished while playback
    // continues) does not end it; the card is saved, with its toast, when an Activity is next resumed. MainActivity,
    // resumed, takes the pending render through [takeShareRender], captures the card with its own window, and hands it
    // back through [completeShareRender]. A capture the Activity stops is re-pended for the next resumed Activity; only
    // process death ends a craft with nothing written.

    /** The craft state (the owner's, process-wide); Share is greyed in place while it is anything but idle. */
    internal val shareCraft: StateFlow<com.voxmachinaaudio.player.share.ShareCraft> =
        com.voxmachinaaudio.player.share.ShareWitnessCraft.state

    /**
     * Whether the Share entry is live: no craft running (in any view model: the owner's state) AND the screen's
     * Pipeline Card can be shown whole ([shareCardWhole]). Greyed in place otherwise, never hidden.
     */
    internal val shareAvailable: StateFlow<Boolean> = combine(
        _staticDiagnostics,
        _pipelineDiagnostics,
        com.voxmachinaaudio.player.share.ShareWitnessCraft.state,
    ) { static, diag, craft ->
        craft is com.voxmachinaaudio.player.share.ShareCraft.Idle &&
            shareCardWhole(static.source, static.device, diag)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * The Share tap. Re-checks the predicate from live state (the one read, [shareCardWhole]; never the composed enabled
     * flag), freezes the snapshot from the same flows the screen's card reads, and reads at the tap, as values, every
     * other input the craft needs: the loudness consent, the application context, and the Charta-slot reuse (the
     * screen's sealed Assay when the Charta's slot holds the tapped song). It then hands them to the owner, which reads
     * the stamp at its entry (the tap's instant), swaps idle -> crafting, shows the "crafting" toast and crafts in
     * the background ([com.voxmachinaaudio.player.share.ShareWitnessCraft.start]). Nothing of this view model
     * reaches the job.
     */
    internal fun startShareWitness() {
        // One read of the live state, tested and then frozen: the snapshot below is the very state the
        // predicate passed, so a snapshot of a blank card is unreachable (the craft-state half of the
        // predicate is the owner's atomic idle -> crafting swap).
        val static = _staticDiagnostics.value
        val diag = _pipelineDiagnostics.value
        if (!shareCardWhole(static.source, static.device, diag)) return
        val ctx = appContext ?: return
        val track = _queueSnapshot.value?.currentTrack
        val song = currentSong.value
        // Identity: a library track binds title, artist, album and art to the snapshot's song; only a
        // network track (no library row) reads the queue's current track.
        val base = com.voxmachinaaudio.player.share.ShareWitnessSnapshot(
            diag = diag,
            source = static.source,
            render = static.render,
            device = static.device,
            resamplerConfig = static.resamplerConfig,
            eq = static.eq,
            networkTranscodingVerdict = static.networkTranscodingVerdict,
            clipCounts = _hereticalClipCounts.value,
            convolverRowUiState = _convolverRowUiState.value,
            pipelineCardRowsState = _pipelineCardRowsState.value,
            integrity = _integrityDigest.value,
            song = song,
            title = song?.title ?: track?.displayName.orEmpty(),
            artist = song?.artist ?: track?.artist.orEmpty(),
            album = song?.album ?: track?.album.orEmpty(),
            // Filled in by the owner's craft: the provenance read, the cover load and the barcode prerender.
            provenance = null,
            cover = null,
            barcodeBitmap = null,
            barcodeDigits = null,
        )
        val artUri = if (song != null) song.albumArtUri else track?.albumArtUri
        // The Charta-slot reuse, checked here at the tap: the screen's result is
        // taken only when it is sealed and the Charta's slot holds this very song.
        val published = _assayResult.value
        val reusedAssay = published?.takeIf {
            song != null && it.sealed && currentAssayGeneration.get().songId == song.id
        }
        com.voxmachinaaudio.player.share.ShareWitnessCraft.start(
            appContext = ctx,
            base = base,
            artUri = artUri,
            reusedAssay = reusedAssay,
            acquisitionEnabled = _acquisitionEnabled.value,
        )
    }

    // Test seams of the Assay and the share facade; production never sets them

    /**
     * Replaces the decode of the Charta's [triggerAssay] thread, at the very place `driver.run()` is called. It is handed
     * the song and the process gate ([com.voxmachinaaudio.player.audio.assay.AssayDecodeGate.shared], this view
     * model's [assayDecodeGate]), so a fake can acquire the same single permit. The Share decode has its own seam on its
     * owner ([com.voxmachinaaudio.player.share.ShareWitnessCraft.shareDecodeForTest]), handed the same gate.
     */
    @VisibleForTesting
    internal var assayDecodeForTest: ((
        song: Song,
        gate: com.voxmachinaaudio.player.audio.assay.AssayDecodeGate,
    ) -> (() -> com.voxmachinaaudio.player.audio.assay.AssayResult?))? = null

    /** Seats the static tier that shareCardWhole reads (source, device, render ...). */
    @VisibleForTesting
    internal fun seedStaticDiagnosticsForTest(diagnostics: StaticDiagnostics) {
        _staticDiagnostics.value = diagnostics
    }

    /** Seats the merged pipeline diagnostics (a PlaybackDiagnostics or HereticalDiagnostics, with or without a session). */
    @VisibleForTesting
    internal fun seedPipelineDiagnosticsForTest(diagnostics: PipelineDiagnostics) {
        _pipelineDiagnostics.value = diagnostics
    }

    /** Sets the loudness-acquisition consent gate that the assay's broker claim and harvest read. */
    @VisibleForTesting
    internal fun setAcquisitionEnabledForTest(enabled: Boolean) {
        _acquisitionEnabled.value = enabled
    }

    /** Binds the application context the share tap and the assay read (production binds it in bindService). */
    @VisibleForTesting
    internal fun bindAppContextForTest(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * The resumed Activity's take of the pending render, forwarded to the owner
     * ([com.voxmachinaaudio.player.share.ShareWitnessCraft.take]): one compare-and-set, pending -> rendering (Share
     * stays greyed). Null when nothing is pending or another take won, so a render is never taken twice at once.
     */
    internal fun takeShareRender(): com.voxmachinaaudio.player.share.ShareRenderRequest? =
        com.voxmachinaaudio.player.share.ShareWitnessCraft.take()

    /**
     * The Activity's hand-back of a taken render, forwarded to the owner
     * ([com.voxmachinaaudio.player.share.ShareWitnessCraft.complete]): the captured [card], or the throwable that
     * stopped the capture, and the snapshot's [cover]. A capture the Activity stopped (its cancellation) is re-pended,
     * the same request, for the next resumed Activity; any other failed capture ends the craft with the failure toast. A
     * captured card is finished (the backdrop laid under it off the main thread), written to the Gallery and toasted
     * "saved" by the owner, in its own never-cancelled scope: a pause, the Activity's end or this view model's clear no
     * longer reach it. The card's owner on every path is the owner's finish; the cover stays Coil's.
     */
    internal fun completeShareRender(card: Result<android.graphics.Bitmap>, cover: android.graphics.Bitmap?) {
        com.voxmachinaaudio.player.share.ShareWitnessCraft.complete(card, cover)
    }


    private var logicalViewPreferenceStore: com.voxmachinaaudio.player.persistence.LogicalViewPreferenceStore? = null
    private var canonicalPreferenceStore: com.voxmachinaaudio.player.data.preferences.CanonicalPreferenceStore? = null
    private var artistPrefacePreferenceStore: com.voxmachinaaudio.player.data.preferences.ArtistPrefacePreferenceStore? = null


    /** Acquisition + full-speed + consent persistence. Constructed in
     *  [bindService]; see that call site for the consent-gated
     *  loudness-acquisition-controller start/stop wiring. */
    private var loudnessAcquisitionPreferenceStore: com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore? = null


    /** One-shot "has the concealed-interactions disclosure dialog been shown"
     *  persistence. Constructed exactly ONCE below
     *  (mirroring [loudnessAcquisitionPreferenceStore]'s own construction
     *  site) — NEVER `remember`'d per-composable, since two `NowPlayingScreen`
     *  mount sites share this one `PlaybackViewModel`. */
    private var quietSurfacePreferenceStore: com.voxmachinaaudio.player.persistence.QuietSurfacePreferenceStore? = null

    private val _quietSurfaceSeen = MutableStateFlow(false)

    /** Live mirror of [quietSurfacePreferenceStore]'s `seen` flag. */
    val quietSurfaceSeen: StateFlow<Boolean> = _quietSurfaceSeen.asStateFlow()

    private val _quietSurfaceSeenHydrated = MutableStateFlow(false)

    /**
     * Live mirror of [quietSurfacePreferenceStore]'s `seenHydrated` flag.
     * Flips `true` once the async
     * DataStore disk read has landed at least once; the trigger effect
     * MUST NOT consult [quietSurfaceSeen] until this is `true`, or a
     * returning listener's persisted `seen == true` can read as stale
     * `false` before the read resolves (cold-launch widget-deep-link race —
     * see [com.voxmachinaaudio.player.persistence.QuietSurfacePreferenceStore.seenHydrated]
     * KDoc for the full mechanism).
     */
    val quietSurfaceSeenHydrated: StateFlow<Boolean> = _quietSurfaceSeenHydrated.asStateFlow()

    private val _quietSurfaceShownThisProcess = MutableStateFlow(false)

    /**
     * Synchronous in-memory show-time latch — the
     * WITHIN-process one-shot guard, distinct from [quietSurfaceSeen] (the
     * CROSS-launch persisted guard). Flips true at [markQuietSurfaceShownThisProcess]
     * — called at the instant the dialog is scheduled to display, BEFORE
     * [markQuietSurfaceSeen]'s async DataStore write is issued. Survives
     * Activity recreation (config-change or process-restore — `AndroidManifest.xml`
     * declares `configChanges="orientation|screenSize|..."`, so pure device
     * rotation alone does NOT recreate this Activity in this app; the guard
     * still defends any OTHER Activity-recreation axis) because it lives on
     * this ViewModel, not in Activity-scoped Compose state — this is exactly
     * what closes the double-fire race: a dismiss → recreate-during-in-flight-write
     * window would otherwise observe a stale `quietSurfaceSeen == false` and
     * re-arm the trigger effect. `viewModel()`-scoped survival across Activity
     * recreation (same instance) is the load-bearing property here; a fresh
     * process launch constructs a fresh `PlaybackViewModel` and this flag
     * correctly resets to `false`, exactly matching "within-process" scope
     * (class KDoc header). Never reset within a live process — no revoke path,
     * mirroring [quietSurfacePreferenceStore]'s own no-reset posture.
     */
    val quietSurfaceShownThisProcess: StateFlow<Boolean> = _quietSurfaceShownThisProcess.asStateFlow()

    /**
     * Show-time latch write.
     * **Synchronous** — a plain `StateFlow.value` write, NOT a
     * `viewModelScope.launch`, because the guard it defends must be visible
     * to the very next composition/recomposition with no dispatch gap (a
     * suspended write could itself race an Activity recreation the same way
     * the async DataStore write does — the whole point of this latch is to have no
     * such gap). Idempotent — setting `true` when already `true` is a no-op.
     */
    fun markQuietSurfaceShownThisProcess() {
        _quietSurfaceShownThisProcess.value = true
    }

    // The LN activation controller + its two coroutines (the acquisitionEnabled collector and the
    // coverage poll) are constructed once in [launchLoudnessAcquisition], which [bindService] calls BELOW the
    // `if (engine != null) return` one-shot guard — the same one-shot region
    // as canonicalPreferenceStore / lnPrefStore / quietSurfaceStore /
    // convolverStore / observeAssayTrackChange. They run exactly once per
    // ViewModel lifetime, so — unlike the reseat mirrors ABOVE the guard
    // (sleepTimerMirrorJob et al.) — they hold no Job handle and need no
    // cancel-prior discipline: a rebind is turned away at the engine guard
    // and never re-enters this code. The controller's [start]/[stop] are driven SOLELY
    // by the [acquisitionEnabled] collector, consent-gated.

    private val _acquisitionEnabled = MutableStateFlow(false)

    /** Library Management acquisition-enable state — mirrors
     *  [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore.acquisitionEnabled].
     *  Default OFF (opt-in). */
    val acquisitionEnabled: StateFlow<Boolean> = _acquisitionEnabled.asStateFlow()

    private val _fullSpeedEnabled = MutableStateFlow(false)

    /** Full-speed toggle state — mirrors
     *  [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore.fullSpeedEnabled]. */
    val fullSpeedEnabled: StateFlow<Boolean> = _fullSpeedEnabled.asStateFlow()

    private val _lnConsentAcknowledged = MutableStateFlow(false)

    /** One-time consent-dialog gate state. */
    val lnConsentAcknowledged: StateFlow<Boolean> = _lnConsentAcknowledged.asStateFlow()

    private val _loudnessCoverageSnapshot = MutableStateFlow<com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness.Snapshot?>(null)

    /**
     * Library-wide progress witness — refreshed on
     * [LOUDNESS_COVERAGE_POLL_MS] cadence in [bindService] (no reactive
     * `Flow` query exists for these three counts; a lightweight poll is the
     * simplest correct mechanism at this tuning tolerance —
     * the progress bar is a background-awareness surface, not a live meter).
     * Always polled, regardless of the acquisition toggle — this is a
     * library-truth witness, not an acquisition-state witness (see the
     * poll-loop comment in [launchLoudnessAcquisition]). Null until the
     * first poll completes, at most one [LOUDNESS_COVERAGE_POLL_MS] tick
     * after app start.
     */
    val loudnessCoverageSnapshot: StateFlow<com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness.Snapshot?> =
        _loudnessCoverageSnapshot.asStateFlow()

    private val _loudnessAcquisitionStatus = MutableStateFlow<com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus?>(null)

    /**
     * The read-only thermal/state witness.
     * Listener-vocabulary translation of the governor's REAL live verdict
     * (never "governor," "thermal ceiling," "assay," "worker" — see
     * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus]
     * KDoc). Null when acquisition is disabled (no controller running to
     * ask) or before the first poll — the Library Management surface hides
     * the whole status line in that case (null-hidden).
     */
    val loudnessAcquisitionStatus: StateFlow<com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus?> =
        _loudnessAcquisitionStatus.asStateFlow()

    private val _loudnessBackfillRunning = MutableStateFlow(false)

    /**
     * Whether the Backfill work is RUNNING in WorkManager, polled with
     * [loudnessAcquisitionStatus] in the same producer tick and never latched. The Benediction's tab shows its cog only
     * while this holds; it is false while acquisition is disabled.
     */
    val loudnessBackfillRunning: StateFlow<Boolean> = _loudnessBackfillRunning.asStateFlow()

    private val _acoustIdEnrichmentProgressStatus =
        MutableStateFlow<com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus?>(null)

    /**
     * The AcoustID surface's own read-only progress witness. Refreshed on
     * [ENRICHMENT_PROGRESS_POLL_MS] cadence in [bindService] — same
     * "poll, not a reactive Flow" posture [loudnessAcquisitionStatus]'s own
     * KDoc documents (X/Y here is TWO tables joined behind a `withTransaction`,
     * not a single Room `Flow` query).
     *
     * **Null when no acquisition is running** — neither the local
     * fingerprint toggle NOR the network egress consent is on (mirrors
     * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController]'s
     * own "either toggle alone is enough to want the loop alive" OR-gate
     * — the loop itself is running under
     * that SAME OR, so "acquisition running" and "this StateFlow non-null"
     * agree by construction).
     *
     * **The toggle-off null collapse is
     * BOUNDED BY THE POLL CADENCE, not instant.** Unlike
     * [loudnessAcquisitionStatus], which has a genuine reactive
     * `lnPrefStore.acquisitionEnabled.collect { ... }` call site that writes
     * `null` the instant the toggle write lands, there is no toggle
     * `collect{}` on this StateFlow at all — the poll loop re-reads both
     * toggles once per iteration and only THEN decides null-vs-live. The
     * true bound is the loop's OWN current cadence: normally
     * ≤[ENRICHMENT_PROGRESS_POLL_MS], but up to **6×** that
     * ([ENRICHMENT_PROGRESS_POLL_MS] `* 6`) if the pipeline had already
     * reached [com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus.AllProcessed]'s
     * own widened post-completion cadence when the toggle flipped off.
     *
     * **Subscriber-gated
     * (`WhileSubscribed`-equivalent).** Per-tick, the poll first checks
     * `_acoustIdEnrichmentProgressStatus.subscriptionCount.value` — while
     * nobody is collecting this StateFlow (the AcoustID settings screen is
     * not the front-most composition), the loop SUSPENDS on
     * `subscriptionCount.first { it > 0 }` (a genuine suspend, ZERO periodic
     * wakeups while idle) and skips the DB/governor/rate-limiter reads
     * entirely until a subscriber attaches, so a listener simply playing
     * music (consent on, this screen closed) does not pay the non-sargable
     * eligible-not-enrolled `COUNT` on a background cadence forever — nor
     * any wakeup cost of its own while idle. Resuming a subscription
     * repopulates this StateFlow on the SAME frame the collector attaches
     * (no populate latency). See [launchEnrichmentProgressPolls]'s own poll-loop comment for the full
     * rationale and the "equivalent subscriber-count gate" design call this
     * makes over a `stateIn(..., SharingStarted.WhileSubscribed(...))`
     * restructure.
     */
    val acoustIdEnrichmentProgressStatus: StateFlow<com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus?> =
        _acoustIdEnrichmentProgressStatus.asStateFlow()

    private val _discogsEnrichmentProgressStatus =
        MutableStateFlow<com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus?>(null)

    /** Discogs-leg twin of [acoustIdEnrichmentProgressStatus] — same poll
     *  cadence, same null-when-not-running contract, same
     *  subscriber-gating and the SAME corrected "bounded by cadence, not
     *  instant" toggle-off latency (see that property's own KDoc — this one
     *  mirrors it verbatim, substituting the single
     *  [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.discogsEgressConsentEnabled]
     *  toggle for the AcoustID leg's pair — the Discogs leg has no separate
     *  local-compute toggle — no audio decode of any kind on this
     *  leg — so it can never reach
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus.MissingPrerequisite]). */
    val discogsEnrichmentProgressStatus: StateFlow<com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus?> =
        _discogsEnrichmentProgressStatus.asStateFlow()

    private val _normalizationSource = MutableStateFlow(com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN)

    /**
     * The engine's live [com.voxmachinaaudio.player.engine.gain.NormalizationSource]
     * selection, mirrored from [com.voxmachinaaudio.player.engine.PlaybackEngine.normalizationSourceFlow]
     * in [bindService]. Feeds the Pressing Sheet's measured-source
     * provenance row — [NowPlayingScreen]
     * has no other engine-state access path for this selector
     * ([SettingsViewModel] owns the WRITE side via
     * [com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip];
     * this is a read-only mirror for the playback-surface consumer).
     */
    val normalizationSource: StateFlow<com.voxmachinaaudio.player.engine.gain.NormalizationSource> =
        _normalizationSource.asStateFlow()

    private val _rgSink = MutableStateFlow(com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL)

    /**
     * The engine's live [com.voxmachinaaudio.player.engine.gain.RgSink], mirrored from
     * [com.voxmachinaaudio.player.engine.PlaybackEngine.rgSinkFlow] in [bindService] beside [normalizationSource]. Read-only
     * for the playback surface: the Charta's boost disclosure and BassPrint's give-back note are
     * sink-dependent ([SettingsViewModel] owns the write side).
     */
    val rgSink: StateFlow<com.voxmachinaaudio.player.engine.gain.RgSink> = _rgSink.asStateFlow()

    private val _digitalLeverMax = MutableStateFlow(1.0f)

    /** The engine's USER lever max (DVC x balance), mirrored from [com.voxmachinaaudio.player.engine.PlaybackEngine.digitalLeverMaxFlow]: the DIGITAL boost disclosure keys on it. */
    val digitalLeverMax: StateFlow<Float> = _digitalLeverMax.asStateFlow()

    /**
     * Kill-switch / Library Management toggle write path. Persists the
     * new state; the acquisitionEnabled collector wired in [bindService]
     * reacts by starting/stopping the loudness acquisition controller — this
     * function itself does not touch the controller directly. The collector
     * is the ONLY start/stop call site, and the controller is constructed
     * exactly once per ViewModel lifetime (one-shot, below the
     * `if (engine != null) return` guard in [bindService]), so there is no
     * rebind path that could stand up a second controller.
     */
    fun setAcquisitionEnabled(enabled: Boolean) {
        viewModelScope.launch { loudnessAcquisitionPreferenceStore?.setAcquisitionEnabled(enabled) }
    }

    /** Full-speed toggle write path. */
    fun setFullSpeedEnabled(enabled: Boolean) {
        viewModelScope.launch { loudnessAcquisitionPreferenceStore?.setFullSpeedEnabled(enabled) }
    }

    /**
     * Write path. Persists that the disclosure
     * dialog has been shown and dismissed (idempotent, one-way — see
     * [com.voxmachinaaudio.player.persistence.QuietSurfacePreferenceStore.markSeen]
     * KDoc). Fired on EVERY dialog-exit path.
     */
    fun markQuietSurfaceSeen() {
        viewModelScope.launch { quietSurfacePreferenceStore?.markSeen() }
    }

    // Loudness backup / restore / export orchestration. No SAF awareness here — same
    // house convention as com.voxmachinaaudio.player.share.SanctumArchiveIo
    // and its ViewModel call sites (exportArchive/previewArchive on
    // SanctumViewModel): this ViewModel hands the screen plain ByteArray/String
    // payloads; the screen's own SAF launchers (CreateDocument/OpenDocument)
    // do the actual document I/O, mirroring SanctumScreen.kt's
    // preserveLauncher/restoreLauncher and EqScreen.kt's exportLauncher shape.
    //
    // Reuses [appContext] (captured at bindService time for ContentResolver
    // access elsewhere in this class) to reach the shared AppDatabase
    // singleton — the same AppDatabase.getInstance(applicationContext) call
    // every other ad-hoc DB access site in this codebase uses (e.g.
    // MainActivity's Sanctum/Codex/Heretika routes). Returns null when the
    // service has not yet bound (appContext still null) — callers treat null
    // as "not ready yet," never crash.

    /**
     * Backup — collect + GZIP-compress the loudness store into
     * exportable bytes. See [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.collectAndCompress]
     * for the format (versioned header, deterministic ordering, no songId —
     * the never-mirror law).
     *
     * **`Dispatchers.IO`.** Library-wide DB
     * collection + GZIP compression at a 30k-track design
     * target is real CPU/IO work, so this `suspend fun` runs off
     * the caller's dispatcher (`viewModelScope` = Main) — see
     * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.exportArchive]'s
     * identical `withContext(Dispatchers.IO)` wrap for the sibling Sanctum
     * archive, the house precedent this mirrors.
     */
    suspend fun exportLoudnessArchive(): ByteArray? = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val ctx = appContext ?: return@withContext null
        val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx)
        com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.collectAndCompress(
            db = db,
            issuedSec = System.currentTimeMillis() / 1000L,
        )
    }

    /**
     * Restore, step 1 — decompress + parse WITHOUT touching the
     * database (atomicity: preview before commit). See
     * [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.preview].
     *
     * **`suspend` + `Dispatchers.IO`.**
     * Decompression + parse of a library-scale archive is real CPU work;
     * so this is a `suspend` function
     * wrapped in
     * `withContext(Dispatchers.IO)`, mirroring
     * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.previewArchive]'s
     * identical shape for the sibling Sanctum archive.
     */
    suspend fun previewLoudnessArchive(
        fileBytes: ByteArray,
    ): com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.ImportPreview =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.preview(fileBytes)
        }

    /**
     * Restore, step 2 — run the mass anchor-cascade commit. See
     * [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.commitRestore]
     * for the algorithm (real anchor cascade, live-row precedence, gap-fill only,
     * K-row chunked transactions per that function's own KDoc). Returns null
     * when the service has not yet bound.
     *
     * **`Dispatchers.IO`.** Same rationale as
     * [exportLoudnessArchive] — mass anchor-cascade commit at 30k-track scale
     * must not run on the caller's dispatcher (Main); mirrors
     * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.commitArchiveRestore]'s
     * identical wrap.
     */
    suspend fun commitLoudnessRestore(
        archive: com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchive,
    ): com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.RestoreResult? = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val ctx = appContext ?: return@withContext null
        val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx)
        com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo.commitRestore(db, archive)
    }

    /**
     * Export for external tagging — collect + render the path-keyed
     * Mp3tag-import CSV. See
     * [com.voxmachinaaudio.player.data.loudness.backup.LoudnessMeasurementExporter].
     *
     * **`Dispatchers.IO`.** Same rationale as
     * the other three delegates above — library-wide row collection + CSV
     * rendering at 30k-track scale must not run on the caller's dispatcher
     * (Main).
     */
    suspend fun exportLoudnessMeasurementsCsv(): String? = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val ctx = appContext ?: return@withContext null
        val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx)
        val rows = com.voxmachinaaudio.player.data.loudness.backup.LoudnessMeasurementExporter.collectRows(db)
        com.voxmachinaaudio.player.data.loudness.backup.LoudnessMeasurementExporter.renderCsv(rows)
    }

    /**
     * Consent dialog Accept action — atomically records consent AND
     * enables acquisition (the dialog's own spec: "Accept -> acquisition
     * enabled + LN active immediately"). Does NOT itself flip
     * [com.voxmachinaaudio.player.engine.gain.NormalizationSource] — the
     * caller (the Settings toggle handler) is responsible for calling
     * [setNormalizationSource] with `LOUDNESS` as part of the SAME user
     * gesture, mirroring how the existing RG toggle already composes a
     * sink-selection call with its own state write.
     */
    fun acceptLoudnessConsent() {
        viewModelScope.launch { loudnessAcquisitionPreferenceStore?.acceptConsentAndEnableAcquisition() }
    }

    private val _logicalViewUserSet = MutableStateFlow(false)
    private val _logicalViewUserChoice = MutableStateFlow(false)
    private val _logicalViewMembershipCount = MutableStateFlow(0)
    private val _logicalMemberships = MutableStateFlow<List<com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity>>(emptyList())
    private val _logicalOverrides = MutableStateFlow<List<com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity>>(emptyList())

    /**
     * Reactive Canonical Preference state — fourth source of [libraryFeed]'s
     * combine(). Default
     * [com.voxmachinaaudio.player.data.preferences.CanonicalPreference.HighestBitDepth]
     * via DataStore cold-start `onStart` semantics.
     */
    private val _canonicalPreference = MutableStateFlow(
        com.voxmachinaaudio.player.data.preferences.CanonicalPreference.HighestBitDepth
    )
    val canonicalPreference: StateFlow<com.voxmachinaaudio.player.data.preferences.CanonicalPreference> =
        _canonicalPreference.asStateFlow()

    // Two-phase MutableStateFlow pattern: property-level MutableStateFlow
    // avoids NPE from referencing artistPrefacePreferenceStore at property-init time (store
    // is constructed in init; properties evaluate BEFORE init runs). Mirrors _canonicalPreference.
    private val _stripArticleOnArtistSort = MutableStateFlow(false)

    /**
     * Reactive strip-article-on-artist-sort preference. `false` until the DataStore emits
     * its first value (cold-start default OFF). Populated in `init` from
     * [artistPrefacePreferenceStore].
     */
    val stripArticleOnArtistSort: StateFlow<Boolean> = _stripArticleOnArtistSort.asStateFlow()

    /**
     * Force-recompute sentinel for [manageDuplicatesGroups]. Bumped inside
     * the `try` block of [scanForDuplicates] after [MusicRepository.runDedupSerialized]
     * returns successfully (never in `finally` — that would tick the combine
     * on cancellation with potentially partial membership state). The value
     * is read-only in the combine lambda; its only purpose is to make the
     * combine recompute when a Scan completes. Declared adjacent to the other
     * combine sources for locality.
     */
    private val _scanGeneration = MutableStateFlow(0L)

    /**
     * Launches the four error-surface collector coroutines on [viewModelScope]
     * (charter.§I.1: errors must reach the UI, not be silenced).
     *
     * Extracted verbatim from [bindService]
     * so the LIVE collector wiring — not just the pure [mergeCoordinatorErrors]
     * function — is exercisable from JVM tests with injected flows. Production
     * behavior is unchanged: [bindService] calls this exactly once per bound service
     * with the real engine/service sources. Test entry:
     * `PlaybackViewModelErrorSurfaceWiringTest`.
     *
     * Collector contract:
     * - **Coordinator collector** MERGES via [mergeCoordinatorErrors] instead of
     *   overwriting [_errors] wholesale. It owns only the coordinator-origin subset;
     *   bridge-origin entries (download E16 — downloadFailureReason != null — and
     *   heretical H-prefix codes) appended by the collectors below are preserved
     *   across every diagnostics emission.
     * - **Heretical collector:** under HERETICAL, engine coordinator errors are
     *   absent; heretical session errors are surfaced via service.hereticalErrorFlow
     *   and appended here so they reach the user-visible error surface. Fork posture:
     *   host (VM) consumes service flow; heretical/ stays pure.
     * - **Download collector:** download-path
     *   fidelity-unverifiable errors (E16) appended — mirrors the heretical pattern
     *   (service owns translation; VM appends). NowPlayingScreen routes any error
     *   carrying DownloadFailureReason.MimeUnverifiable to the canonical
     *   MimeUnverifiableDialog instead of the bubble pipeline. INVARIANT: because the
     *   coordinator collector merges rather than overwrites, entries appended here
     *   SURVIVE subsequent coordinator diagnostics emissions — removed only by
     *   explicit dismissal ([dismissError]).
     * - **Clear collector:** on the service's clear signal
     *   (emitted on every flip-to-USB), purge all heretical-origin errors (H-prefix)
     *   from [_errors] — the "no stale heretical error survives a flip back to
     *   USB" enforcement. Because the coordinator collector MERGES, this explicit
     *   clear is the SOLE removal path for heretical errors on flip-to-USB (besides
     *   per-id dismissal); it is unconditional and remains correct in the transient
     *   window before the first USB diagnostics emission arrives.
     */
    internal fun launchErrorSurfaceCollectors(
        diagnostics: Flow<com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics>,
        downloadErrors: Flow<EngineError>,
        hereticalErrors: Flow<EngineError>,
        clearHereticalErrors: Flow<Unit>,
    ) {
        viewModelScope.launch {
            diagnostics
                .map { it.coordinator?.errors ?: emptyList() }
                .distinctUntilChanged()
                .collect { errors ->
                    _errors.update { current -> mergeCoordinatorErrors(current, errors) }
                    // Expose single-latest typed error
                    // (coordinator surface only).
                    _engineError.value = errors.firstOrNull()
                }
        }
        viewModelScope.launch {
            hereticalErrors.collect { hereticalError ->
                _errors.update { current ->
                    // Append heretical error; deduplicate by id (idempotent if replayed).
                    if (current.any { it.id == hereticalError.id }) current
                    else current + hereticalError
                }
            }
        }
        viewModelScope.launch {
            downloadErrors.collect { downloadError ->
                _errors.update { current ->
                    if (current.any { it.id == downloadError.id }) current
                    else current + downloadError
                }
            }
        }
        viewModelScope.launch {
            clearHereticalErrors.collect {
                _errors.update { current ->
                    current.filterNot { e -> e.code.startsWith("H") }
                }
            }
        }
    }

    /**
     * Static-tier diagnostics collector — extracted verbatim from [bindService] so a
     * JVM wiring test can drive it with an injected [diagnostics] flow (the codebase's
     * established `launchErrorSurfaceCollectors` posture; see
     * [PlaybackViewModelErrorSurfaceWiringTest]). Only updates [staticDiagnostics] when
     * source/render/outputPath change, the track changes, or the classification snapshot's
     * structural truth changes ([structural], the channel [StaticDiagnostics.sessionPolicy] reads
     * the build's own policy from; it re-emits on a DSP hot-swap too).
     *
     * `trackUri` anchors [distinctUntilChanged] so two consecutive tracks with identical
     * source format (same codec/rate/bitDepth, common in single-format albums) still produce
     * distinct emissions. Without it the pipeline card would hide on the second track because
     * source/render are equal and [distinctUntilChanged] would suppress the emit.
     *
     * **What the wiring test guards.**
     * [com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivation]'s
     * own unit suite proves the pure identity-gate LOGIC; nothing else proves this projection
     * SOURCES that gate's two track-uri arguments from the correct
     * [com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics] fields
     * (`workflow.request.uriString` and `queue.currentTrack.uriString`). A revert that dropped
     * the gate — or mis-sourced either argument — would pass every pure test yet reintroduce
     * the torn-publish false-"Verified" the gate exists to prevent.
     */
    internal fun launchStaticDiagnosticsCollector(
        diagnostics: Flow<com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics>,
        // REQUIRED, never defaulted: the session policy witness reads the build's policy through this channel, and a
        // caller that omitted it would silently reopen the probe-stamp seam.
        structural: Flow<com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth?>,
    ) {
        viewModelScope.launch {
            diagnostics
                .combine(structural) { d, st -> d to st }
                .map { (it, snapshotStructural) ->
                    val currentTrackUri = it.queue?.currentTrack?.uriString
                    // Trust the network transcode verdict ONLY when
                    // the workflow snapshot that carries it is FOR the current track. `workflow` is
                    // not cleared at a track transition (only source/render are), so a stale prior-
                    // track verdict can otherwise ride a torn publish onto a new (possibly local)
                    // track and paint a false "Verified". See TranscodeRowDerivation.verdictForCurrentTrack.
                    val currentTrackVerdict = com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivation
                        .verdictForCurrentTrack(
                            workflowTrackUri = it.workflow?.request?.uriString,
                            currentTrackUri = currentTrackUri,
                            verdict = it.workflow?.networkDescriptor?.transcodingVerdict,
                        )
                    StaticDiagnostics(it.source, it.render, it.outputPath, it.device, it.resamplerConfig, it.eq, it.eqStatus, currentTrackVerdict, currentTrackUri, snapshotStructural)
                }
                .distinctUntilChanged()
                .collect {
                    _staticDiagnostics.value = it
                    // Keep lastKnownOutputRateHz current during playback
                    when (val render = it.render) {
                        is RenderTruth.PcmRender -> _lastKnownOutputRateHz.value = render.outputSampleRateHz
                        is RenderTruth.DsdRender -> _lastKnownOutputRateHz.value = render.outputSampleRateHz
                        // A modulated session's output rate is its wire's (the packed native rate).
                        is RenderTruth.ModulatedDsdRender -> _lastKnownOutputRateHz.value = render.wire.outputSampleRateHz
                        else -> {}
                    }
                    // DSD seek enabled for all domains (stream-reopen seek via DsdByteSource).
                    _seekEnabled.value = true
                }
        }
    }

    // Internal injection points for JVM unit tests that cannot call bindService().
    // Not part of the production API surface.

    /** Exposes [_scanGeneration] for test assertions on sentinel-to-combine link. */
    internal val scanGenerationForTest: kotlinx.coroutines.flow.StateFlow<Long> =
        _scanGeneration.asStateFlow()

    /**
     * Test seam (in the manner of [bindSongDaoForTest]): installs
     * the lyric reader [readLyrics] calls after its network wall, so instrumented rows can drive
     * the REAL feed and the REAL ViewModel without a bound [LibrarySyncManager]. Production never
     * calls it. `null` removes the override.
     */
    @VisibleForTesting
    internal fun bindLyricReaderForTest(reader: (suspend (Long) -> com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer)?) {
        lyricReaderOverride = reader
    }

    /**
     * Test seam (in the manner of [seedSongsForTest]): publishes
     * [snapshot] as the queue snapshot, so a test can put a track on the real screen. Production
     * writers are the two documented at the observe-side collapse; this is neither.
     */
    @VisibleForTesting
    internal fun seedQueueSnapshotForTest(snapshot: QueueSnapshot?) {
        _queueSnapshot.value = snapshot
    }

    /**
     * Test seam: publishes the engine position and track length the
     * seek bar and the verse read, so an instrumented row can move the song's clock on the REAL
     * screen. Production writers are the coordinator state collector and the USB coherence gate.
     */
    @VisibleForTesting
    internal fun seedPositionForTest(positionMs: Long, durationMs: Long) {
        _durationMs.value = durationMs
        _positionMs.value = positionMs
    }

    /**
     * Seeds [_allSongs] directly for tests that cannot trigger a full library sync, and flips
     * [librarySongsLoaded] after it and raises [librarySongsReady], as the library collector does
     * for a trusted list.
     */
    internal fun seedSongsForTest(songs: List<Song>) {
        _allSongs.value = songs
        _librarySongsLoaded.value = true
        _librarySongsReady.value = true
    }

    /**
     * Binds a [RootedScrollStore] for JVM unit tests without a bound [PlaybackEngine] and starts the rule
     * collector exactly as [bindService] does (in the manner of
     * [bindSongDaoForTest]). Production binds in [bindService].
     */
    internal fun bindRootedScrollStoreForTest(store: RootedScrollStore) {
        bindRootedScrollStore(store)
    }

    /**
     * Sets the scan flags [rootedScrolls] reads (`libraryScanCompleted`, `isScanning`) directly, for tests
     * that cannot run a sync (the [seedSongsForTest] idiom). Production
     * writers are the sync manager's two mirrors in [bindService].
     */
    internal fun seedScanStateForTest(scanCompleted: Boolean, isScanning: Boolean) {
        _libraryScanCompleted.value = scanCompleted
        _isScanning.value = isScanning
    }

    /**
     * Binds a [MusicRepository] for JVM unit tests without a bound [PlaybackEngine].
     * Production code always binds via [bindService].
     */
    internal fun bindMusicRepositoryForTest(repo: MusicRepository) {
        musicRepository = repo
    }

    /**
     * Binds a [SongDao] for JVM unit tests exercising [albumChartaProvenance] (or
     * [chartaProvenance]) without a bound [PlaybackEngine]. Production code always binds
     * via [bindService]. Mirrors [bindMusicRepositoryForTest]'s test-seam shape.
     *
     * The
     * `albumId == 0L` exclusion boundary test needs to inject a spy/counting
     * [SongDao] to prove the zero-guard short-circuits BEFORE the DAO is ever called.
     */
    internal fun bindSongDaoForTest(dao: SongDao) {
        songDao = dao
    }

    /**
     * Binds a [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao] for JVM
     * unit tests exercising [sourceTruePeakDbtp] (or [measuredSourceProvenance]) without a
     * bound [PlaybackEngine]. Production code always binds via [bindService]
     * (its own `loudnessMeasurementDaoForHarvest = db.loudnessMeasurementDao()` line).
     * Mirrors [bindSongDaoForTest]'s test-seam shape.
     *
     * Lets a test exercise [sourceTruePeakDbtp]'s
     * null branches (id<=0, DAO unbound, no-row, exception) at the DAO-glue layer,
     * without standing up a real Room database.
     */
    internal fun bindLoudnessMeasurementDaoForTest(
        dao: com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao,
    ) {
        loudnessMeasurementDaoForHarvest = dao
    }

    /**
     * Binds a [com.voxmachinaaudio.player.data.db.LibraryRootDao] and a
     * [com.voxmachinaaudio.player.data.saf.StorageVolumeProvider] for JVM unit
     * tests exercising [onLibraryRootGranted] without a bound [PlaybackEngine].
     * Production code always wires these via [bindService].
     *
     * [ioDispatcher] overrides [grantIoDispatcher] so the DAO-write coroutine runs
     * on the test scheduler rather than the real [Dispatchers.IO] thread pool.
     * Without this override [kotlinx.coroutines.test.advanceUntilIdle] cannot drain
     * the coroutine body deterministically — real IO threads execute across test
     * boundaries causing non-deterministic pass/fail depending on test ordering.
     * Pass [kotlinx.coroutines.test.UnconfinedTestDispatcher] (the same instance
     * used for [kotlinx.coroutines.test.Dispatchers.setMain]) to get fully
     * synchronous execution inside [kotlinx.coroutines.test.runTest].
     */
    internal fun bindLibraryRootDepsForTest(
        dao: com.voxmachinaaudio.player.data.db.LibraryRootDao,
        volumeProvider: com.voxmachinaaudio.player.data.saf.StorageVolumeProvider,
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    ) {
        libraryRootDao = dao
        storageVolumeProvider = volumeProvider
        grantIoDispatcher = ioDispatcher
    }

    /**
     * Test-only direct access to [launchRecoveredSync].
     * [launchRecoveredSync] is `private` because every
     * ONE of its 9 production call sites lives inside this same class (see
     * its own KDoc for the full enumeration); this seam lets a JVM test
     * drive its ordering CONTRACT directly (recovery-before-block, and
     * block-always-runs-even-on-a-null-context) without needing to stand up
     * the whole [librarySyncManager]/SAF wiring every real call site sits
     * behind — mirrors [bindLibraryRootDepsForTest]'s own "test the seam
     * directly" idiom.
     */
    internal fun launchRecoveredSyncForTest(context: Context?, block: suspend () -> Unit) =
        launchRecoveredSync(context, block)

    /**
     * Bumps [_scanGeneration] from a test without going through [scanForDuplicates].
     * Validates the sentinel-to-combine link in isolation from the entrypoint.
     */
    internal fun bumpScanGenerationForTest() {
        _scanGeneration.value = _scanGeneration.value + 1
    }

    /**
     * When non-null, [scanForDuplicates] calls this instead of
     * [MusicRepository.runDedupSerialized]. Allows tests to inject
     * a suspending stub (e.g. `delay(Long.MAX_VALUE)`) for cancellation
     * verification without requiring a real Room DAO.
     *
     * **WARNING:** if a test calls [scanForDuplicates] and forgets to set
     * this stub, the real `runDedupSerialized` runs against a (likely null)
     * DAO and will NPE or hit the repo's own null-DAO early exit. Tests that
     * don't bind a real repository should always set this to a no-op stub.
     */
    internal var runDedupStubForTest: (suspend () -> Unit)? = null

    /**
     * When non-null, [scanForDuplicates] uses this dispatcher for its
     * `withContext` block instead of [Dispatchers.IO]. Allows JVM unit tests
     * to substitute [UnconfinedTestDispatcher] so virtual-time control covers
     * the entire scan body, making `advanceUntilIdle()` reliable.
     *
     * **WARNING:** if a test calls [scanForDuplicates] and forgets to set
     * this dispatcher, the body runs on the real [Dispatchers.IO] thread pool
     * and `advanceUntilIdle()` cannot drain it — the scan will appear to
     * hang forever in tests, or worse, complete non-deterministically after
     * the test asserts. Always set when invoking [scanForDuplicates] from a
     * `runTest` block.
     */
    internal var ioDispatcherForTest: kotlinx.coroutines.CoroutineDispatcher? = null

    /**
     * Cancels all child coroutines of [viewModelScope] without clearing the
     * scope itself. Used by JVM unit tests to cancel an in-flight [scanForDuplicates]
     * job without tearing down the ViewModel. Production code does not call this;
     * [ViewModel.onCleared] handles scope cancellation at lifecycle end.
     */
    internal fun cancelScopeChildrenForTest() {
        val job = viewModelScope.coroutineContext[Job]
        job?.cancelChildren()
    }

    /**
     * Persist a new [CanonicalPreference]. The
     * Manage Duplicates VoxChip row tap surfaces here.
     */
    fun setCanonicalPreference(
        preference: com.voxmachinaaudio.player.data.preferences.CanonicalPreference,
    ) {
        viewModelScope.launch { canonicalPreferenceStore?.setPreference(preference) }
    }

    /** Persist a new strip-article-on-artist-sort preference value. */
    fun setStripArticleOnArtistSort(value: Boolean) {
        viewModelScope.launch { artistPrefacePreferenceStore?.setStripArticle(value) }
    }

    /**
     * Effective logical-view toggle. Combines the user's persisted choice
     * (when set) with the live `song_logical_membership` count predicate
     * (when never set): explicit choice wins; otherwise default ON when any
     * membership row exists.
     */
    val logicalViewEnabled: StateFlow<Boolean> = combine(
        _logicalViewUserSet, _logicalViewUserChoice, _logicalViewMembershipCount,
    ) { set, choice, count ->
        com.voxmachinaaudio.player.persistence.LogicalViewPreferenceStore
            .resolveEffective(set, choice, count > 0)
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * **Library-derived feed.** Toggle-aware: returns
     * [allSongsUnfiltered] verbatim when the logical view is OFF, or the
     * deduplicated canonical-copy projection when ON. Consumed by every
     * Library-derived StateFlow / synchronous read in this ViewModel:
     * `songs`, `artists`, `albums`, `folderTree`, `albumsByArtist`,
     * `tracksByAlbum`. The bit-perfect scanner is **explicitly excluded**
     * (physical-only — operates on physical-file BP
     * eligibility properties, not on logical groupings).
     */
    // libraryFeed uses _filteredSongs (the unreachable-root-filtered feed) instead of _allSongs.
    // Both _filteredSongs and _allSongs are driven from ONE assembled list (the paged availableSongs() read);
    // _allSongs receives the UNFILTERED mapping (immune to the hide filter), _filteredSongs the filtered one.
    // _filteredSongs is populated in bindService() from songDao.availableSongs() with VM-layer
    // filtering against mountWitnessCoordinator.unreachableRoots.
    val libraryFeed: StateFlow<List<Song>> = combine(
        _filteredSongs, logicalViewEnabled, _logicalMemberships, _logicalOverrides, _canonicalPreference,
    ) { args ->
        @Suppress("UNCHECKED_CAST")
        val all = args[0] as List<Song>
        val enabled = args[1] as Boolean
        @Suppress("UNCHECKED_CAST")
        val memberships = args[2] as List<com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity>
        @Suppress("UNCHECKED_CAST")
        val overrides = args[3] as List<com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity>
        val preference = args[4] as com.voxmachinaaudio.player.data.preferences.CanonicalPreference
        val repo = musicRepository
        if (!enabled || repo == null) all
        else repo.applyCanonicalCopyPolicy(all, memberships, overrides, preference)
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * True when the Library overflow toggle should be shown — i.e., at least
     * one logical group exists. The doctrine is: a library with no detected
     * duplicates has no physical/logical distinction to govern, so the
     * toggle is hidden until the first dedup pass writes memberships.
     *
     * @see anyMembershipsExist — co-extensional predicate today
     * (`_logicalViewMembershipCount > 0`) but with a distinct semantic
     * contract (Manage Duplicates Scan-history signal vs. Library overflow
     * affordance visibility).
     * Predicate co-extension without semantic match
     * is a drift vector — kept as separate StateFlows for clarity.
     */
    val showLogicalViewToggle: StateFlow<Boolean> = _logicalViewMembershipCount.map { it > 0 }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * True iff at least one `song_logical_membership` row exists — i.e., the
     * dedup engine has materialized memberships for this install at least once.
     *
     * Semantically: "has Scan ever run successfully against the current
     * library snapshot." The Manage Duplicates surface uses this as the
     * display-gate and enable-gate signal so pre-Scan in-memory projector
     * output (from `_allSongs` fingerprint groupBy) is suppressed until the
     * user has explicitly materialized memberships.
     *
     * Distinct from [showLogicalViewToggle] which gates Library overflow
     * affordance visibility — same predicate today (`_logicalViewMembershipCount > 0`),
     * distinct contracts. Predicate co-extension
     * without semantic match is a drift vector.
     */
    val anyMembershipsExist: StateFlow<Boolean> = _logicalViewMembershipCount.map { it > 0 }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Set the logical-view toggle. Persists explicit user choice. */
    fun setLogicalViewEnabled(enabled: Boolean) {
        viewModelScope.launch { logicalViewPreferenceStore?.setEnabled(enabled) }
    }


    /**
     * Run Dedup state — `null` when idle, `Running(current, total)` while
     * the grouping pass is in progress. The Run Dedup button surfaces a
     * determinate progress indicator from this state (observable progress for libraries >10k songs).
     */
    sealed interface RunDedupState {
        data object Idle : RunDedupState
        data class Running(val current: Int, val total: Int) : RunDedupState
    }

    private val _runDedupState = MutableStateFlow<RunDedupState>(RunDedupState.Idle)
    val runDedupState: StateFlow<RunDedupState> = _runDedupState.asStateFlow()

    /**
     * Reactive count of `song_split_override` rows that are not yet
     * reflected in `song_logical_membership` (i.e., singletonized).
     * Drives the Manage Duplicates pending-splits hint.
     */
    private val _pendingSplitsCount = MutableStateFlow(0)
    val pendingSplitsCount: StateFlow<Int> = _pendingSplitsCount.asStateFlow()

    private val _splitOverrides = MutableStateFlow<List<com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity>>(emptyList())
    val splitOverrides: StateFlow<List<com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity>> =
        _splitOverrides.asStateFlow()

    /**
     * UI model for one logical group on the Manage Duplicates screen —
     * canonical first, then non-canonical members. Per-group actions
     * (Override, Split) are dispatched per member songId.
     */
    data class LogicalGroupRow(
        val fingerprint: String,
        val canonicalSongId: Long,
        val members: List<Song>,
        /** SongIds within [members] whose `song_split_override` row is set
         *  — i.e. members the user has marked as split. They are projected
         *  back into their fingerprint group at view time so the Listener
         *  has a [Rejoin] affordance to undo an accidental Split tap. */
        val splitMemberIds: Set<Long> = emptySet(),
        /** True iff [canonicalSongId] was explicitly pinned by the user
         *  (a `user_dedup_overrides` row exists for the fingerprint and
         *  points at a non-split member). Drives the [CANONICAL] marker
         *  visibility independently of the dedup-view toggle: a freshly-
         *  tapped Prefer must show its marker even before Run Dedup. */
        val isCanonicalExplicit: Boolean = false,
    )

    /**
     * All logical groups whose membership count is greater than 1 — i.e.,
     * the groups the Manage Duplicates screen renders. Ordered by group
     * id ascending (stable for tests).
     *
     * Combines `_allSongs` × `_logicalOverrides` × `_splitOverrides` ×
     * `_canonicalPreference` × `_scanGeneration` so the canonical
     * assignment matches the Library view at all times. `_scanGeneration`
     * is a force-recompute sentinel — not a data source. Its value is
     * ignored in the lambda (named `_`); its only role is to cause the
     * combine to re-run when [scanForDuplicates] completes successfully.
     */
    val manageDuplicatesGroups: StateFlow<List<LogicalGroupRow>> = combine(
        _allSongs, _logicalOverrides, _splitOverrides, _canonicalPreference, _scanGeneration,
    ) { songs, overrides, splits, preference, _ ->
        val comparator = musicRepository?.canonicalComparator(preference)
            ?: compareBy<Song> { it.id }
        projectLogicalGroups(
            songs = songs,
            overrides = overrides,
            splits = splits,
            comparator = comparator,
            fingerprintFn = ::fingerprintFromSong,
        )
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * UI Override-canonical action — writes `user_dedup_overrides` for
     * the group's fingerprint with the chosen [canonicalSongId].
     * Serialized via the Repository Mutex. **Instant** — the live
     * canonical-copy policy projection picks up the override on the
     * next reactive emission, so the [CANONICAL] tag moves immediately
     * (no Run Dedup gating).
     *
     * No toast: the instant visual change
     * (the [CANONICAL] tag moves) is the feedback.
     */
    fun overrideCanonical(fingerprint: String, canonicalSongId: Long) {
        val repo = musicRepository ?: return
        viewModelScope.launch(Dispatchers.IO) {
            repo.writeUserDedupOverrideSerialized(fingerprint, canonicalSongId)
        }
    }

    /**
     * UI Split-member action — writes `song_split_override(songId)`
     * AND immediately rebuilds memberships inside the same Mutex
     * critical section. **Instant** — the Listener sees the song
     * extracted into its own singleton group as soon as the tap
     * completes (no Run Dedup gating). The split-override row remains
     * as standing "always isolate" intent for future rebuilds.
     */
    fun splitMember(songId: Long) {
        val repo = musicRepository ?: return
        viewModelScope.launch(Dispatchers.IO) {
            repo.writeSplitOverrideSerialized(songId)
        }
    }

    /**
     * UI Rejoin action — undoes a Split for one songId. Deletes the
     * `song_split_override` row and rebuilds memberships so the song
     * falls back into its fingerprint bucket. The inverse of
     * [splitMember]; instant under the same Mutex contract.
     */
    fun unsplitMember(songId: Long) {
        val repo = musicRepository ?: return
        viewModelScope.launch(Dispatchers.IO) {
            repo.clearSplitOverrideSerialized(songId)
        }
    }

    /**
     * Manage Duplicates "Scan" action — rebuilds memberships from the
     * current library snapshot and forces the dedup-view toggle OFF so
     * Scan only POPULATES the duplicate-group list. Nothing is declared
     * canonical in the Library view yet; the Listener reviews the groups,
     * applies Prefer / Split decisions, then taps Run Deduplication to
     * commit.
     *
     * Progress is emitted via [runDedupState] from the DAO's per-song
     * bucketing-loop callback (real determinate progress, not a 0→100
     * bump).
     *
     * On successful completion, [_scanGeneration] is bumped inside the
     * `try` block (before `finally`) — this is the reactive side-effect
     * that causes [manageDuplicatesGroups] to recompute and surface the
     * populated projection. Cancellation does NOT bump [_scanGeneration]
     * (try-block placement guarantee) so no partial-membership projection
     * is emitted on coroutine cancellation.
     */
    fun scanForDuplicates() {
        val repo = musicRepository ?: return
        viewModelScope.launch {
            // Toggle OFF — Library shows physical files while the user reviews
            // candidate dedup groups in Manage Duplicates.
            logicalViewPreferenceStore?.setEnabled(false)
            kotlinx.coroutines.withContext(ioDispatcherForTest ?: Dispatchers.IO) {
                val total = _allSongs.value.size.coerceAtLeast(1)
                _runDedupState.value = RunDedupState.Running(current = 0, total = total)
                try {
                    val stub = runDedupStubForTest
                    if (stub != null) {
                        stub()
                    } else {
                        repo.runDedupSerialized { current, t ->
                            _runDedupState.value = RunDedupState.Running(current = current, total = t.coerceAtLeast(1))
                        }
                    }
                    // Bump sentinel AFTER successful runDedupSerialized return, BEFORE
                    // finally resets _runDedupState. Bumping in
                    // finally would tick the combine on cancellation with partial memberships.
                    _scanGeneration.value = _scanGeneration.value + 1
                } finally {
                    _runDedupState.value = RunDedupState.Idle
                }
            }
        }
    }

    /**
     * Manage Duplicates "Run Deduplication" action — declares what is
     * canonical by activating the dedup view (logical-view toggle = ON)
     * so Library hides duplicates per the canonical-copy policy. Until
     * this is tapped (or a Prefer is applied), no song is canonical from
     * the Listener's perspective.
     *
     * Does NOT scan or rebuild — Scan's responsibility.
     */
    fun applyDeduplication() {
        viewModelScope.launch { logicalViewPreferenceStore?.setEnabled(true) }
    }

    /**
     * UI "Reset Groupings" action — sledgehammer. Flips the dedup-view
     * toggle OFF and clears every user-applied dedup marker (canonical
     * declarations + split overrides), then rebuilds memberships so
     * split-isolated singletons fold back into their fingerprint
     * groups. The Library returns to its default state: every physical
     * file visible, no canonicals pinned, no splits applied.
     *
     * Confirmation-gated at the UI layer. The per-row Rejoin / Prefer
     * affordances on the Manage Duplicates screen handle one-off
     * mistakes; this method exists for the "start fresh" intent.
     */
    fun resetGroupings() {
        val repo = musicRepository ?: return
        viewModelScope.launch {
            logicalViewPreferenceStore?.setEnabled(false)
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                repo.clearAllUserDedupMarkersSerialized()
            }
        }
    }

    /** Domain-side adapter that delegates to `dedup.fingerprintOf` (single source of truth). */
    private fun fingerprintFromSong(song: Song): String =
        com.voxmachinaaudio.player.data.dedup.fingerprintOf(
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
        )

    val sortMode = MutableStateFlow(SortMode.TITLE)

    /**
     * Read-time string migration for persisted [SortMode] names. Legacy persisted `DATE_ADDED`
     * values are mapped to `RECENT` at the [SortMode.valueOf] call site below
     * so existing user preferences survive the rename without a settings migration.
     */
    private fun migrateLegacySortName(raw: String): String =
        if (raw == "DATE_ADDED") "RECENT" else raw

    /**
     * Sort mode for the folder browser — independent of [sortMode] (Tracks tab sort).
     * Decoupled so FILENAME (folder-browser-only) cannot leak into the Tracks tab.
     */
    val folderSortMode = MutableStateFlow(SortMode.TITLE)

    val searchQuery = MutableStateFlow("")
    val libraryViewMode = MutableStateFlow(LibraryViewMode.TRACKS)

    /**
     * Tracks-tab filter state — `FilterState.isEmpty()` = no narrowing (identity).
     *
     * Scoped to the Tracks tab: consumed only by the [songs] combine below, not by sibling
     * tabs (Artists / Albums / Folders) or any queue-building path. Cold-start resets to
     * empty (filter is ephemeral utility, not session-build policy per charter §I.2 carve-out).
     */
    val filterState = MutableStateFlow(FilterState())

    /**
     * Dialog draft state — null when the filter dialog is closed; non-null (a stable snapshot
     * of [filterState] captured at dialog-open time) when the dialog is open.
     *
     * The non-null value is the stable snapshot passed to `SectionedSieveDialog` as its `draft`
     * parameter. Background recompositions while the dialog is open do NOT change this value —
     * the snapshot is held until [closeFilterDialog] or [applyFilter] is called. This is the
     * stabilization mechanism: `SectionedSieveDialog`'s `remember(draft)` re-key
     * fires only at dialog-open and dialog-close, not on unrelated `filterState` mutations.
     */
    private val _dialogDraftState = MutableStateFlow<FilterState?>(null)
    val dialogDraftState: StateFlow<FilterState?> = _dialogDraftState.asStateFlow()

    /**
     * Open the filter dialog. Captures the current [filterState] as a stable snapshot into
     * [_dialogDraftState]. The snapshot is the `draft` passed to `SectionedSieveDialog`.
     */
    fun openFilterDialog() {
        _dialogDraftState.value = filterState.value
    }

    /**
     * Close the filter dialog without applying. Discards the in-flight dialog draft.
     * [filterState] is untouched — dismiss-without-Apply is idempotent on committed state.
     */
    fun closeFilterDialog() {
        _dialogDraftState.value = null
    }

    /**
     * Commit the dialog draft to [filterState] and close the dialog.
     * Called by `SectionedSieveDialog`'s `onApply` callback.
     */
    fun applyFilter(state: FilterState) {
        // Clear-before-commit ordering: dismiss the dialog (null draft) BEFORE narrowing
        // `songs` via filterState mutation. On the current single-threaded main-thread
        // StateFlow model, both writes resolve in the same Compose snapshot frame, but the
        // defensive ordering prevents a hypothetical interframe state where the narrowed
        // list could render alongside an open dialog if these fields were ever migrated to
        // cross-thread writes.
        _dialogDraftState.value = null
        filterState.value = state
    }

    /**
     * Live facet-count helper for the sieve dialog.
     *
     * Consumes [libraryFeed] as the base set and [_dialogDraftState] (non-null only while the
     * dialog is open) as the draft filter state. Emits debounced [FacetCounts] for the dialog's
     * tickbox count labels.
     */
    val facetQueryHelper = FacetQueryHelper(
        baseSet = libraryFeed,
        draftFilterState = _dialogDraftState.filterNotNull(),
    )

    /**
     * Computed song list: libraryFeed → filter → search → sort (article-aware on Artist axis
     * when enabled). No re-query on filter/sort/search change or article-strip preference change.
     * Reads `libraryFeed`, the toggle-aware
     * Library-derived surface.
     *
     * Filter is applied first (Tracks-tab scope), then search, then sort per
     * Source-of-truth alignment doctrine.
     */
    val songs: StateFlow<List<Song>> = combine(
        libraryFeed, sortMode, searchQuery, filterState, _stripArticleOnArtistSort,
    ) { all, sort, query, filter, strip ->
        val repo = musicRepository ?: return@combine all
        val filtered = repo.applyFilter(all, filter)
        val searched = repo.search(filtered, query)
        repo.sorted(searched, sort, strip)
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Pre-built Tracks tab UI model. All heavy transforms (grouping, indexing, folder-sort)
     * run on [Dispatchers.Default] via [flowOn] — never on the UI thread.
     * Recomputed on song-list, sort-mode, OR article-strip preference change.
     */
    val tracksUiModel: StateFlow<TracksUiModel> = combine(
        songs, sortMode, _stripArticleOnArtistSort,
    ) { songList, sort, strip ->
        val effectiveSort = sort
        val sorted = if (effectiveSort == SortMode.FOLDER) {
            val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
                strength = java.text.Collator.SECONDARY
            }
            songList.sortedWith(
                compareBy<Song, String>(collator) { it.folderPath }.thenBy(collator) { it.title }
            )
        } else {
            songList
        }
        val items = buildLibraryItems(sorted, effectiveSort)
        val letterIndex = buildLetterIndexMap(items, effectiveSort, strip)
        TracksUiModel(items, letterIndex, sorted)
    }.flowOn(Dispatchers.Default)
    .distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TracksUiModel.EMPTY)

    /**
     * All artists derived from the toggle-aware library feed. Recomputed on
     * library change OR toggle change OR article-strip preference change.
     */
    val artists: StateFlow<List<ArtistSummary>> = combine(libraryFeed, _stripArticleOnArtistSort) { all, strip ->
        musicRepository?.artists(all, strip) ?: emptyList()
    }
    .distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * All album-artists derived from the toggle-aware library feed. Recomputed on
     * library change OR toggle change OR article-strip preference change. Mirrors
     * [artists] exactly, save for the repository call.
     */
    val albumArtists: StateFlow<List<ArtistSummary>> = combine(libraryFeed, _stripArticleOnArtistSort) { all, strip ->
        musicRepository?.albumArtists(all, strip) ?: emptyList()
    }
    .distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * All albums derived from the toggle-aware library feed. Recomputed on
     * library change OR toggle change.
     */
    val albums: StateFlow<List<AlbumSummary>> = libraryFeed.map { all ->
        musicRepository?.albums(all, artistSelector = { it.effectiveAlbumArtist() }) ?: emptyList()
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())


    /**
     * Folder tree derived from [_allSongs] (always physical).
     * The folder browser is a filesystem-mirror view: the user
     * is explicitly asking "show me what's on disk by folder." Hiding
     * physical files within their own folders just because the dedup
     * toggle is ON would be user-hostile and contradict the browser's
     * purpose. If `/Music/MyAlbum/` contains two rips of "Track 1", both
     * appear in that folder regardless of toggle / canonical preference /
     * memberships / overrides.
     *
     * Recomputes only when [_allSongs] changes — never from [songs]
     * (which mutates on search/sort and must not affect folder structure
     * or invalidate nav stack paths) and never from [libraryFeed]
     * (toggle-aware; deliberately bypassed here per the exemption).
     *
     * The folder explorer is exempt from dedup by design.
     */
    val folderTree: StateFlow<List<FolderNode>> = _allSongs.map { all ->
        com.voxmachinaaudio.player.data.FolderTreeBuilder.build(all)
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * [folderTree] as the Rooted Scroll's surfaces read it: NULL until the tree has SPOKEN. The
     * [folderTree] seed is an empty list, indistinguishable from the tree of an empty library, so a surface
     * that reads "empty" from it (From Folder's reason line, the picker's "the Archives hold no tracks", the
     * NoTracks pointer) could say a false thing at a cold start. This is null while the library collector
     * has not delivered its first list ([_librarySongsLoaded] false), and while the songs are in but the tree
     * built from them has not caught up (an empty tree over a non-empty list). It is a view OVER [folderTree],
     * which is untouched, so the Library's consumers read exactly what they read before.
     */
    val rootedFolderTree: StateFlow<List<FolderNode>?> = combine(folderTree, _librarySongsLoaded, _allSongs) { tree, loaded, all ->
        com.voxmachinaaudio.player.data.rooted.RootedPickerModel.spokenTree(tree, loaded, all.size)
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * Navigation stack for the folder browser. Each entry is an absolute folder path.
     * Empty list = at root (showing volume entries). ViewModel-owned — survives tab
     * switches and configuration changes. Never held in composable state.
     */
    private val _folderNavStack = MutableStateFlow<List<String>>(emptyList())
    val folderNavStack: StateFlow<List<String>> = _folderNavStack.asStateFlow()

    /**
     * The currently displayed folder node, derived from [folderTree] + [folderNavStack].
     * Null = at root.
     *
     * Pure transform — no side effects. Stack pruning on library rescan is handled
     * separately by a [viewModelScope] coroutine launched in [bindService].
     */
    val currentFolderNode: StateFlow<FolderNode?> = combine(folderTree, _folderNavStack) { tree, stack ->
        if (stack.isEmpty()) return@combine null
        var nodes: List<FolderNode> = tree
        var current: FolderNode? = null
        for (path in stack) {
            val next = nodes.find { it.path == path } ?: return@combine current
            current = next
            nodes = next.subfolders
        }
        current
    }.distinctUntilChanged()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Push [path] onto the folder navigation stack (navigate into a subfolder). */
    fun navigateIntoFolder(path: String) {
        _folderNavStack.update { it + path }
    }

    /** Pop the top entry from the folder navigation stack (navigate up one level). */
    fun navigateFolderUp() {
        _folderNavStack.update { if (it.isEmpty()) it else it.dropLast(1) }
    }

    /** Reset the folder navigation stack to root (breadcrumb root tap). */
    fun navigateFolderToRoot() {
        _folderNavStack.value = emptyList()
    }

    /**
     * Truncate the folder navigation stack so [path] is the new top entry.
     * Used when tapping a mid-path breadcrumb segment.
     * Given stack [A, B, C] and path=B → result is [A, B].
     */
    fun navigateFolderTo(path: String) {
        _folderNavStack.update { stack ->
            val idx = stack.indexOf(path)
            if (idx < 0) stack else stack.take(idx + 1)
        }
    }

    /**
     * Albums for a specific artist.
     * Reads `libraryFeed` (toggle-aware), not `_allSongs` (always physical).
     */
    fun albumsByArtist(artist: String): List<AlbumSummary> =
        musicRepository?.albumsByArtist(libraryFeed.value, artist) ?: emptyList()

    /**
     * Albums for a specific album-artist. Mirrors [albumsByArtist].
     */
    fun albumsByAlbumArtist(artist: String): List<AlbumSummary> =
        musicRepository?.albumsByAlbumArtist(libraryFeed.value, artist) ?: emptyList()

    /**
     * Tracks for a specific album in disc/track order.
     * Reads `libraryFeed` (toggle-aware), not `_allSongs`.
     */
    fun tracksByAlbum(albumId: Long): List<Song> =
        musicRepository?.tracksByAlbum(libraryFeed.value, albumId) ?: emptyList()

    /** Find album summary by ID. */
    fun albumById(albumId: Long): AlbumSummary? =
        albums.value.find { it.albumId == albumId }


    private var stateStore: com.voxmachinaaudio.player.persistence.PlaybackStateStore? = null

    /**
     * Reference to the process-singleton [com.voxmachinaaudio.player.data.sanctum.SanctumWriter].
     * Populated in [bindService]; the singleton itself outlives the ViewModel.
     * Captured here so [notifyIntegrityPanelOpened] / [notifyCodexEntryViewed]
     * can route gesture rows without re-resolving the singleton through a
     * Context they do not hold.
     */
    private var sanctumWriter: com.voxmachinaaudio.player.data.sanctum.SanctumWriter? = null

    /**
     * Job handle for the sleep-timer mirror collector launched in [bindService].
     * Cancelled and re-launched on rebind to a different service instance:
     * under `onServiceDisconnected` →
     * `onServiceConnected` cycle with a surviving ViewModel (e.g. Samsung swipe-from-Recents
     * warm-restart), a one-shot guard `if (engine != null) return` would silently shortcircuit the
     * mirror collector, leaking observation onto a dead service's StateFlow. Identity-check
     * + cancel-prior + relaunch is the correct shape for the mirror, kept distinct from the
     * one-shot engine-init guard.
     */
    private var sleepTimerMirrorJob: Job? = null

    /**
     * Mirrors [PlaybackService.selectedPolicy] to
     * [_fidelityPolicy]. Transcribes the [sleepTimerMirrorJob] cancel-prior-job pattern.
     * The service's [selectedPolicy] is the 4-value authoritative flow (may hold HERETICAL);
     * the engine's own [fidelityPolicy] is 3-value and is not mirrored here.
     */
    private var selectedPolicyMirrorJob: Job? = null

    /**
     * Mirrors [PlaybackService.pipelineDiagnosticsFlow] to
     * [_pipelineDiagnostics]. Transcribes the [sleepTimerMirrorJob] cancel-prior-job pattern.
     * The service-level flow routes to [HereticalDiagnostics] or [PlaybackDiagnostics]
     * depending on current [FidelityPolicy] (derived flip).
     */
    private var pipelineDiagMirrorJob: Job? = null

    /**
     * Job handle for the [PlaybackService.hereticalControllerState] → [_hereticalRouteSettled]
     * mirror collector launched in [bindService]. Transcribes the [sleepTimerMirrorJob]
     * cancel-prior-job pattern: on a warm-restart reseat (new service object, same surviving
     * ViewModel) the reseat block re-runs, so without a cancel-prior guard this collector
     * would orphan onto the dead service's StateFlow — the same leak the sleep-timer
     * mirror guards against, here for the heretical reseat collectors.
     */
    private var hereticalRouteSettledMirrorJob: Job? = null

    /**
     * Job handle for the [BtRoutePreferences.selectedRouteSelection] → [_hereticalRouteSelection]
     * mirror collector launched in [bindService]. Transcribes the [sleepTimerMirrorJob]
     * cancel-prior-job pattern (see [hereticalRouteSettledMirrorJob]).
     */
    private var hereticalRouteSelectionMirrorJob: Job? = null

    /**
     * Job handle for the heretical pipeline-card row collector
     * ([PlaybackService.pipelineDiagnosticsFlow] → [_pipelineCardRowsState] / [_resamplerInChain])
     * launched in [bindService]. Transcribes the [sleepTimerMirrorJob] cancel-prior-job pattern
     * (see [hereticalRouteSettledMirrorJob]).
     */
    private var hereticalRowsMirrorJob: Job? = null

    /**
     * Debounce job for [notifyHereticalDspConfigChanged]. Cancelled and relaunched
     * on every DSP processor config mutation under HERETICAL. Fires
     * [PlaybackService.requestHereticalRebuildForDspChange] after a 275 ms settle window,
     * so a rapid slider drag produces ONE rebuild on release rather than one per frame.
     */
    private var hereticalDspRebuildDebounceJob: Job? = null

    private var laneAwareDiagnostics: StateFlow<com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics>? = null

    /** [eng]'s diagnostics with the queue of whichever path owns the output, once [bindService] has run. */
    internal fun shownDiagnostics(eng: PlaybackEngine): StateFlow<com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics> =
        laneAwareDiagnostics ?: eng.playbackDiagnostics

    fun bindService(service: PlaybackService, context: Context) {
        // Identity check, not null check — same service object → genuinely idempotent no-op.
        // Different service object (rare warm-restart path) → reseat the mirror.
        if (playbackService === service) return

        reseatServiceMirrors(service)

        // The queue the diagnostics and the scan read: the Android path's published one while it owns the output, else the engine's.
        laneAwareDiagnostics = combine(
            service.engine.playbackDiagnostics,
            service.hereticalQueueView,
            ::diagnosticsWithLaneQueue,
        ).stateIn(viewModelScope, SharingStarted.Eagerly, service.engine.playbackDiagnostics.value)

        // Engine init remains one-shot — protected by its own narrower guard. A rebind to a new service still seats the room's
        // intent for the NEW engine instance (its own seed, mirror and write-behind), above that guard, as the mirrors in [reseatServiceMirrors].
        if (engine != null) {
            bindRoomIntentTo(service.engine)
            return
        }
        val eng = service.engine
        engine = eng

        // Seed last-known rate from engine's persisted truth (covers cold launch)
        _lastKnownOutputRateHz.value = eng.lastKnownOutputRateHz

        // Initialize library cache (Room + diff sync, Android-edge, Charter §I.6)
        val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(context)
        val upgradeStateStore = com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore(context.applicationContext)
        val runtimeStore = com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore(context.applicationContext)
        // Wire coordinator from service to LSM and VM.
        val coordinator = service.mountWitnessCoordinator
        mountWitnessCoordinator = coordinator
        val syncMgr = com.voxmachinaaudio.player.data.LibrarySyncManager(
            context, db.songDao(), upgradeStateStore = upgradeStateStore,
            librarySyncRuntimeStore = runtimeStore,
            mountWitnessCoordinator = coordinator,
            // THE production sync
            // instance that actually prunes (sync()/fullRescan()/the
            // ContentObserver path all converge here). MUST be the shared
            // singleton — see WriteBackLock.shared's own KDoc.
            writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock.shared,
        )
        librarySyncManager = syncMgr
        libraryRootDao = db.libraryRootDao()
        // StorageVolumeProvider wired for grant-time
        // UUID resolution. Production wrapper; tests may override via the @VisibleForTesting field.
        storageVolumeProvider = com.voxmachinaaudio.player.data.saf.AndroidStorageVolumeProvider(context.applicationContext)
        val logicalDao = db.logicalSongDao()
        val repo = MusicRepository(syncMgr, logicalDao)
        musicRepository = repo

        // Sanctum-writer binding. The
        // writer is a process singleton (idempotent bindService via
        // AtomicBoolean.CAS) so calling this on subsequent ViewModel
        // reconstructions is safe.
        val writer = com.voxmachinaaudio.player.data.sanctum.SanctumWriter.getInstance(context)
        sanctumWriter = writer
        // Direct call — bindService is non-suspend:
        // it launches its seed-then-collectors on the writer's own
        // process-lifetime scope so viewModelScope cancellation cannot
        // leave the writer permanently bound-but-dead between the CAS and
        // the collector launches.
        writer.bindEngine(eng)

        // Library scan tail → three library_scan_* event rows. Total uses
        // countAll(); the two ratios are basis points (parts per 10_000)
        // so the existing LOSSLESS_CATALOG / DSD_RICH_CATALOG threshold
        // constants (also in basis points) can be compared directly.
        val songDaoRef = db.songDao()
        songDao = songDaoRef
        // Held for triggerAssay's
        // harvest wiring (see loudnessMeasurementDaoForHarvest KDoc).
        loudnessMeasurementDaoForHarvest = db.loudnessMeasurementDao()
        syncMgr.setSanctumHook {
            val total = songDaoRef.countAll()
            val lossless = songDaoRef.countLossless()
            val dsd = songDaoRef.countDsd()
            val losslessBp = if (total > 0L) ((lossless * 10_000L) / total).toInt() else 0
            val dsdBp = if (total > 0L) ((dsd * 10_000L) / total).toInt() else 0
            writer.recordLibraryScan(total, losslessBp, dsdBp)
        }

        startScanReconcilers(db, logicalDao, songDaoRef, syncMgr)

        // BP-streak forwarder — collect the writer's published flow into
        // the ViewModel's [_bpStreakCurrent] so NowPlaying's existing
        // collector (TransportControls Kindled Cog) sees the live value
        // without rewiring its consumption seam.
        viewModelScope.launch {
            writer.bpStreakCurrentFlow.collect { _bpStreakCurrent.value = it }
        }

        // Logical-view toggle preference store + live DAO collectors.
        val logicalPrefStore = com.voxmachinaaudio.player.persistence.LogicalViewPreferenceStore(context, viewModelScope)
        logicalViewPreferenceStore = logicalPrefStore
        viewModelScope.launch { logicalPrefStore.userSet.collect { _logicalViewUserSet.value = it } }
        viewModelScope.launch { logicalPrefStore.userChoice.collect { _logicalViewUserChoice.value = it } }
        viewModelScope.launch { logicalDao.membershipCountFlow().collect { _logicalViewMembershipCount.value = it } }
        viewModelScope.launch { logicalDao.allMembershipsFlow().collect { _logicalMemberships.value = it } }
        viewModelScope.launch { logicalDao.allUserDedupOverridesFlow().collect { _logicalOverrides.value = it } }
        viewModelScope.launch { logicalDao.pendingSplitsCountFlow().collect { _pendingSplitsCount.value = it } }
        viewModelScope.launch { logicalDao.allSplitOverridesFlow().collect { _splitOverrides.value = it } }

        // Canonical Preference store + reactive flow.
        val canonPrefStore = com.voxmachinaaudio.player.data.preferences.CanonicalPreferenceStore(context.applicationContext)
        canonicalPreferenceStore = canonPrefStore
        viewModelScope.launch { canonPrefStore.preference.collect { _canonicalPreference.value = it } }

        // Loudness Normalization
        // activation wiring. Consent-gated — the controller's
        // start()/stop() are driven SOLELY by the acquisitionEnabled
        // collector in [launchLoudnessAcquisition] (never called from anywhere else). This whole
        // block sits BELOW the `if (engine != null) return` one-shot guard
        // above, so it runs exactly ONCE per ViewModel lifetime — `engine` is
        // written only after that guard and nulled only in onCleared, and a
        // warm-restart rebind (new PlaybackService) passes the
        // `playbackService === service` identity check but is turned away at
        // the engine guard before reaching here. There is therefore no
        // rebind path that re-constructs the controller within one VM
        // lifetime (contrast the mirrors in [reseatServiceMirrors], called ABOVE the guard, which
        // genuinely do re-run and legitimately carry cancel-prior). It is a
        // plain one-shot construction, exactly like its siblings below.
        val lnPrefStore = com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore(context, viewModelScope)
        loudnessAcquisitionPreferenceStore = lnPrefStore
        viewModelScope.launch { lnPrefStore.fullSpeedEnabled.collect { _fullSpeedEnabled.value = it } }
        viewModelScope.launch { lnPrefStore.consentAcknowledged.collect { _lnConsentAcknowledged.value = it } }

        // One-shot disclosure-dialog persistence + ViewModel plumbing ONLY. Constructed once,
        // mirroring lnPrefStore immediately above. The trigger effect + dialog
        // + in-memory latch are not constructed here.
        val quietSurfaceStore = com.voxmachinaaudio.player.persistence.QuietSurfacePreferenceStore(context, viewModelScope)
        quietSurfacePreferenceStore = quietSurfaceStore
        viewModelScope.launch { quietSurfaceStore.seen.collect { _quietSurfaceSeen.value = it } }
        viewModelScope.launch { quietSurfaceStore.seenHydrated.collect { _quietSurfaceSeenHydrated.value = it } }

        // The Pressing Sheet witness read path — mirror the engine's live
        // NormalizationSource selector for NowPlayingScreen's consumption.
        viewModelScope.launch { eng.normalizationSourceFlow.collect { _normalizationSource.value = it } }
        viewModelScope.launch { eng.rgSinkFlow.collect { _rgSink.value = it } }
        viewModelScope.launch { eng.digitalLeverMaxFlow.collect { _digitalLeverMax.value = it } }

        bindBenediction(context, eng, db)

        launchLoudnessAcquisition(context, eng, db, songDaoRef, lnPrefStore)

        launchEnrichmentProgressPolls(context, eng)

        // Artist-preface preference store + reactive flow.
        // Two-phase pattern: store constructed here (NOT at property-init time — properties
        // evaluate before init runs). Mirror of canonPrefStore pattern above.
        val artistPrefStore = com.voxmachinaaudio.player.data.preferences.ArtistPrefacePreferenceStore(context.applicationContext)
        artistPrefacePreferenceStore = artistPrefStore
        viewModelScope.launch { artistPrefStore.stripArticle.collect { _stripArticleOnArtistSort.value = it } }

        bindLibrarySync(context, syncMgr)

        // Initialize state store for settings persistence
        val store = com.voxmachinaaudio.player.persistence.PlaybackStateStore(context)
        stateStore = store

        observeStoredSettings(store)
        observeEngineDiagnostics(eng)
        observeResamplerAndDisplaySettings(store)

        // Initialize EQ persistence
        val eqStore = com.voxmachinaaudio.player.persistence.EqConfigStore(context)
        eqConfigStore = eqStore
        val presetStore = com.voxmachinaaudio.player.persistence.EqPresetStore(context)
        eqPresetStore = presetStore

        // Mirror the saved EQ configuration from DataStore. The engine was seeded with it when the service started
        // and every writer pushes the engine itself, so nothing is pushed here: an equal-config push would
        // rebuild processors or flip an EQ stage under a playing song.
        viewModelScope.launch {
            eqStore.configuration.collect { config -> _eqConfiguration.value = config }
        }
        // The idle EQ readout is refreshed once at bind, as the bind-time EQ push refreshed it before the service seeded the engine
        // (a diagnostics publish only, no audio effect).
        eng.republishEqDiagnostics()
        // Collect user presets
        viewModelScope.launch {
            presetStore.presets.collect { _eqPresets.value = it }
        }


        appContext = context.applicationContext

        // One-shot wiring of the assay
        // track-change cancellation collector — guarded by the enclosing
        // `if (engine != null) return` one-shot block above, so this never
        // double-launches across rebind.
        observeAssayTrackChange()

        val convolverStore = com.voxmachinaaudio.player.persistence.ConvolverConfigStore(context)
        convolverConfigStore = convolverStore
        convolverIrLoader = com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.create()

        // The room's desired state is the ENGINE's. The service seeded it from the store when it started, and
        // opened the saved file again (the startup restore); the ViewModel only mirrors the engine's intent,
        // its IR and its restore failure, and the store follows the intent write-behind. There is no store-to-engine echo. The IR
        // sample buffer is NOT persisted (only the URI): a file that cannot be opened is stated on the card, and the stored URI and
        // name are kept.
        bindRoomIntentTo(eng)


        val crossfeedStore = com.voxmachinaaudio.player.persistence.CrossfeedConfigStore(context)
        crossfeedConfigStore = crossfeedStore

        // Mirror only: the engine was seeded when the service started, and every writer pushes the engine itself (see the EQ mirror above).
        viewModelScope.launch {
            crossfeedStore.configuration.collect { config -> _crossfeedConfiguration.value = config }
        }


        val auditoryCompStore = com.voxmachinaaudio.player.persistence.AuditoryCompConfigStore(context)
        auditoryCompConfigStore = auditoryCompStore

        // Mirror only: the engine was seeded when the service started, and every writer pushes the engine itself (see the EQ mirror above).
        viewModelScope.launch {
            auditoryCompStore.configuration.collect { config -> _auditoryCompConfiguration.value = config }
        }

        // Initialize playlist infrastructure
        val scanner = com.voxmachinaaudio.player.data.BitPerfectScanner(context, eng)
        bitPerfectScanner = scanner
        val plRepo = com.voxmachinaaudio.player.data.PlaylistRepository(context)
        playlistRepository = plRepo

        // Forward bit-perfect scanner results to stable backing flows
        viewModelScope.launch {
            scanner.results.collect { _bitPerfectTracks.value = it }
        }
        viewModelScope.launch {
            scanner.scanProgress.collect { _bitPerfectScanProgress.value = it }
        }

        // Collect manual playlists from DataStore
        observeManualPlaylists(plRepo)

        // Collect the Rooted Scroll rules from their own DataStore
        bindRootedScrollStore(RootedScrollStore(context))

        // Track DAC connection state reactively — clears bit-perfect list on disconnect.
        // Derived from coordinator hardwareState, NOT session-scoped device diagnostics.
        // Coordinator state persists across session resets (Law D1).
        viewModelScope.launch {
            eng.playbackDiagnostics
                .map { it.coordinator?.hardwareState }
                .distinctUntilChanged()
                .collect { hwState ->
                    val connected = hwState != null &&
                        hwState != HardwareState.NO_DEVICE
                    _hasDacConnected.value = connected
                    if (!connected) scanner.clear()
                }
        }

        bindLibraryFeed(db, coordinator, syncMgr)

        observeControlLocks(eng)

        // Engine error surface (charter.§I.1: errors must reach the UI, not be silenced).
        // The four error-surface collectors (coordinator merge, heretical append,
        // download append, heretical clear-on-flip) live in
        // [launchErrorSurfaceCollectors] so their LIVE wiring is exercisable from JVM
        // tests with injected flows.
        launchErrorSurfaceCollectors(
            diagnostics = eng.playbackDiagnostics,
            downloadErrors = service.downloadErrorFlow,
            hereticalErrors = service.hereticalErrorFlow,
            clearHereticalErrors = service.clearHereticalErrorsFlow,
        )

        // Active session server-id for server-departure cross-reference.
        viewModelScope.launch {
            eng.playbackDiagnostics
                .map { it.queue?.currentTrack?.sourceServerId }
                .distinctUntilChanged()
                .collect { serverId -> _activeSessionServerId.value = serverId }
        }
        // Static tier. Extracted to launchStaticDiagnosticsCollector so a JVM wiring
        // test can inject a torn PlaybackDiagnostics and prove the identity gate holds at
        // the boundary (mirrors launchErrorSurfaceCollectors / its wiring-proof test).
        launchStaticDiagnosticsCollector(
            diagnostics = eng.playbackDiagnostics,
            // The session policy witness reads the build's policy from the classification snapshot.
            structural = eng.classificationInputFlow.map { it?.structural }.distinctUntilChanged(),
        )

        observeDeviceState(eng)

        observeTransport(service, eng)
    }

    private fun reseatServiceMirrors(service: PlaybackService) {
        // (Re)seat service reference + sleep-timer mirror — ALWAYS, even if engine init was
        // already done. Cancel prior mirror collector so it doesn't leak onto a dead service.
        playbackService = service
        _sleepTimerState.value = service.sleepTimerState.value
        sleepTimerMirrorJob?.cancel()
        sleepTimerMirrorJob = viewModelScope.launch {
            service.sleepTimerState.collect { _sleepTimerState.value = it }
        }
        // Reseat selectedPolicy mirror.
        // Transcribes the sleepTimerMirrorJob cancel-prior-job pattern exactly.
        _fidelityPolicy.value = service.selectedPolicy.value
        selectedPolicyMirrorJob?.cancel()
        selectedPolicyMirrorJob = viewModelScope.launch {
            service.selectedPolicy.collect { policy ->
                _fidelityPolicy.value = policy
                // Under HERETICAL, seek is always enabled (seek-via-restart is wired).
                // The engine's staticDiagnostics collector sets _seekEnabled=true on USB;
                // mirror that for HERETICAL so the seek bar is never stale-false on cold boot.
                if (policy.isHeretical()) {
                    _seekEnabled.value = true
                }
            }
        }

        // Derive, don't latch: seed and mirror hereticalControllerState → hereticalRouteSettled.
        // Maps Preparing→false, all other states→true. Launched inside [reseatServiceMirrors], which bindService calls, so the
        // stateIn-equivalent coroutine is properly scoped to viewModelScope and the
        // _hereticalRouteSettled backing field is shared (not re-created per-access).
        _hereticalRouteSettled.value =
            service.hereticalControllerState.value != HereticalControllerState.Preparing
        hereticalRouteSettledMirrorJob?.cancel()
        hereticalRouteSettledMirrorJob = viewModelScope.launch {
            service.hereticalControllerState.map { it != HereticalControllerState.Preparing }
                .collect { settled -> _hereticalRouteSettled.value = settled }
        }

        // Heretical route SELECTION mirror — sibling to the settled collector above. Held as a single hot
        // StateFlow (_hereticalRouteSelection) so the Settings output-device picker subscribes once via
        // collectAsState. A cold DataStore flow rebuilt on every call would resubscribe on each
        // recomposition, snapping the highlight back to BuiltInSpeaker and strobing the picker on every
        // route tap / mini-flip.
        // No synchronous seed — selectedRouteSelection() is a cold flow with no .value; the
        // collector populates _hereticalRouteSelection on first emission (one async hop on
        // bind, not a per-recomposition reset).
        hereticalRouteSelectionMirrorJob?.cancel()
        hereticalRouteSelectionMirrorJob = viewModelScope.launch {
            service.btRoutePreferences.selectedRouteSelection()
                .collect { selection -> _hereticalRouteSelection.value = selection }
        }

        // Pipeline diagnostics mirror — single merged flow.
        // Service-level flatMapLatest routes to Heretical or Playback
        // diagnostics depending on active policy; UI consumers branch on concrete type.
        // No synchronous seed — pipelineDiagnosticsFlow is a cold Flow (not StateFlow);
        // _pipelineDiagnostics holds PlaybackDiagnostics() as safe sentinel until first emit.
        pipelineDiagMirrorJob?.cancel()
        pipelineDiagMirrorJob = viewModelScope.launch {
            // The first snapshot of a NEW heretical session, told apart by the birth stamp the install carries (the copy
            // of USB's `!wasReservoir && isReservoir` edge, one local as USB's). A re-emit carries the stamp unchanged, so the 275 ms settle after a release never fires it.
            var lastSessionStamp = 0L
            service.pipelineDiagnosticsFlow.collect { diag ->
                _pipelineDiagnostics.value = diag
                val born = (diag as? com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics)?.snapshot
                if (born != null && born.sessionStartTs != 0L && born.sessionStartTs != lastSessionStamp) {
                    lastSessionStamp = born.sessionStartTs
                    // A release made while this session was being created, after its create read the notch, was taken by a rebuild that found no session. USB's idiom: the
                    // stage is re-marked dirty ONLY if the notch the session was built at is not the live notch (the value the create reads: `engine.temperedSlider`), both
                    // read now, no held state; a source with no library row is exempt (the readout masks it and the rebuild arm skips it). Other stages are not cleaned here.
                    // The lane builds at 0 on Penitent whatever the field holds (its per-create read applies the Penitent term), so the compare reads the
                    // same term; without it a Penitent session (built 0) against a field still holding the stored notch would re-mark the stage dirty at every birth.
                    val liveNotch = engine?.temperedSlider?.let { if (service.selectedPolicy.value == FidelityPolicy.PENITENT) 0 else it }
                    if (liveNotch != null && born.temperedDryReason != "NO_LIBRARY_TRACK" && born.temperedBuiltNotch != liveNotch) {
                        dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)
                    }
                }
                // The engine's own retry collector reads `eng.playbackDiagnostics` and is gated on `pacing != null`, which the heretical lane
                // (engine dark) never publishes, so an undispatched heretical release would never retry. The same retry rides the heretical snapshot stream: a dirty
                // TEMPERED flag and a heretical snapshot in hand (the USB idiom's `dirty && hasPacing`).
                if (shouldRetryTemperedApply(
                        dirty = dspApplyOrchestrator.isDirty(DspApplyStage.TEMPERED),
                        hasPacing = diag is com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics,
                    )
                ) {
                    applyTemperedNow()
                }
            }
        }

        // Heretical pipeline-card DSP row collector.
        // Under HERETICAL the classificationInputFlow is null → it would write EMPTY
        // (guarded above). Instead, populate a clean heretical-appropriate row set from
        // pipelineDiagnosticsFlow when a HereticalDiagnostics is emitted.
        // Rows: no USB-only fields (integrity, reservoir, DVC, balance); show DSP chain
        // state from the DiagnosticsSnapshot constructed at session-build time.
        // The fork lives at the host (service → VM); heretical/ is not touched.
        hereticalRowsMirrorJob?.cancel()
        hereticalRowsMirrorJob = viewModelScope.launch {
            service.pipelineDiagnosticsFlow.collect { diag ->
                if (diag is com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics) {
                    val snap = diag.snapshot
                    // Populate heretical pipeline-card rows.
                    // No DVC (system volume under HERETICAL), no channel balance (USB-only),
                    // no integrity/reservoir (USB-only). DSP chain membership is as built at
                    // session time (not live-tracked; hot-swap takes effect on next restart).
                    // resamplerFilterMode: sourced from DataStore (_resampleFilterMode), already
                    // updated by the store collector above — use its current value.
                    // eqMasterEnabled is sourced from the ACTUAL EQ config the host
                    // fed to the heretical chain (via the getEqConfiguration lambda at the service
                    // boundary), not from snap.dspConstructionWarnings.isEmpty(), which would
                    // fabricate "EQ active" from "DSP built cleanly" (breaking the disclosure
                    // oath: claiming a bit we cannot witness). The live _eqConfiguration.value.enabled
                    // is the canonical truth: it is what PlaybackService.getEqConfiguration() reads
                    // and passes to HereticalSessionFactory.

                    // Under HERETICAL, _resamplerInChain is derived from the
                    // heretical diagnostics snapshot (the Iron Furnace always runs; it is "in chain"
                    // when source rate != output rate, i.e. resamplerFilterMode is non-null in the
                    // snapshot). The engine's dspChain is null under HERETICAL so the
                    // classificationInputFlow path above always writes false — fix that here.
                    _resamplerInChain.value =
                        snap.resamplerFilterMode != null ||
                        snap.sourceSampleRateHz != snap.sampleRateHz

                    _pipelineCardRowsState.value = PipelineCardRowsState(
                        digitalVolumeDb = 0f,           // system volume, not DVC
                        channelBalanceLeftDb = 0f,       // balance not exposed under HERETICAL
                        channelBalanceRightDb = 0f,
                        resamplerFilterMode = snap.resamplerFilterMode?.name,  // the mode that RUNS (null when not resampling)
                        eqMasterEnabled = _eqConfiguration.value.enabled,  // Honest disclosure from live EQ config
                        eqPreampDb = 0f,
                        eqUserHeadroomDb = 0f,
                        headroomApplierActive = false,   // heretical applies NO headroom; always false
                        crossfeedActive = false,         // static at session-build; not dynamically tracked in diagnostics
                        crossfeedPresetLabel = null,
                        auditoryCompActive = false,
                        auditoryCompReferenceLevelDb = null,
                        dspStageProcessingRateHz = snap.sampleRateHz,
                        // The heretical-route card stage reads its own source-aware fields directly off the heretical
                        // diagnostics snapshot (RenderPipelineCard's heretical branch), not off
                        // PipelineCardRowsState — this DIGITAL-projection state class stays null for HERETICAL.
                        normalizationDb = null,
                        normalizationSource = null,
                    )
                }
            }
        }
    }

    private fun startScanReconcilers(db: com.voxmachinaaudio.player.data.db.AppDatabase, logicalDao: com.voxmachinaaudio.player.data.db.LogicalSongDao, songDaoRef: com.voxmachinaaudio.player.data.db.SongDao, syncMgr: com.voxmachinaaudio.player.data.LibrarySyncManager) {
        // SanctumReconciler. Scan-driven
        // loss-detection substrate. Observes syncMgr.scanGeneration (with
        // .drop(1)) and maintains sanctum_reconciler_memo state. Runs on its
        // own Dispatchers.IO scope — NOT on sanctumWriterScope (different
        // cadence and thread-pin contract).
        com.voxmachinaaudio.player.data.sanctum.SanctumReconciler(
            scanGeneration = syncMgr.scanGeneration,
            songWitnessDao = db.sanctumSongWitnessDao(),
            reconcilerMemoDao = db.sanctumReconcilerMemoDao(),
            logicalSongDao = logicalDao,
            // The graduation branch. The
            // ledger insert + memo clear run atomically via db.withTransaction
            // (same precedent as SanctumArchiveIo.commitRestore) so a crash
            // between them cannot re-graduate one continuous absence as two rows.
            // "Held since" resolves from the event spine's stable-anchor stamp;
            // null (Open Hand) when the fingerprint was never stamped.
            lossLedgerDao = db.sanctumLossLedgerDao(),
            graduationTransaction = { block -> db.withTransaction { block() } },
            firstHeldTsResolver = { fp -> db.sanctumEventDao().firstHeldTsForFingerprint(fp) },
        ).start()

        // LoudnessAnchorReconciler.
        // Post-rescan
        // self-heal: observes the SAME syncMgr.scanGeneration completion
        // signal (with .drop(1), identical subscription discipline to the
        // SanctumReconciler immediately above,
        // same problem class). Runs regardless of the LOUDNESS acquisition
        // consent toggle (see that class's own KDoc:
        // this is store-maintenance over already-decoded measurements, not
        // new acquisition work). Own Dispatchers.IO scope, same reasoning as
        // the sibling reconciler.
        com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler(
            scanGeneration = syncMgr.scanGeneration,
            songDao = songDaoRef,
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
        ).start()

        // EnrichmentAnchorReconciler. Same
        // scanGeneration.drop(1) completion signal + same
        // maintenance-not-acquisition posture as the two reconcilers above.
        // Keeps enrichment history (backup blob + revert) alive across
        // songId re-key. Aged eviction (5 days), never immediate delete.
        com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler(
            scanGeneration = syncMgr.scanGeneration,
            songDao = songDaoRef,
            enrichmentDao = db.enrichmentDao(),
        ).start()
    }

    private fun bindBenediction(context: Context, eng: PlaybackEngine, db: com.voxmachinaaudio.player.data.db.AppDatabase) {
        // One-shot, below the engine guard.
        //  - The store and the mirror seed: the engine already holds the stored setting (PlaybackService.onCreate); the mirror
        //    is filled from the one-shot readers, and a commit that lands before the seed wins (PassageSliderMirror's rule).
        //    A failed read seeds from the engine's live value (which the Service seeded), so the mirror never contradicts
        //    what the engine holds.
        temperedPreferenceStore = com.voxmachinaaudio.player.persistence.TemperedPreferenceStore(context.applicationContext)
        // The gate's two inputs are read SYNCHRONOUSLY here, before the seed coroutine launches, from the source and the
        // policy the engine and the service already hold, so the mirror never feeds a default gate (opening the app over a playing session cannot cross 0 and back).
        // The mirror's gate is the SOURCE term (the engine's one field); the Penitent term is the heretical lane's per-create read (`PlaybackService`'s
        // `getTemperedNotch`), so a policy flip never re-feeds the field.
        temperedMirror.commitGate(
            com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.gateOpen(eng.normalizationSourceFlow.value, penitent = false),
        )
        _benedictionGate.value = benedictionGateOf(eng.normalizationSourceFlow.value, _fidelityPolicy.value == FidelityPolicy.PENITENT)
        viewModelScope.launch {
            val storedEnabled = try {
                com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.readEnabledOnce(context.applicationContext)
            } catch (t: Throwable) {
                if (t is VirtualMachineError || t is kotlinx.coroutines.CancellationException) throw t
                eng.temperedSlider > 0
            }
            val storedNotch = try {
                com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.readNotchOnce(context.applicationContext)
            } catch (t: Throwable) {
                if (t is VirtualMachineError || t is kotlinx.coroutines.CancellationException) throw t
                eng.temperedSlider.takeIf { it > 0 } ?: com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.DEFAULT_NOTCH
            }
            temperedMirror.seed(storedEnabled, storedNotch)
        }
        // The surface's gate state, derived from the source in force and the policy (the ONE predicate); bound here, alive whether or not
        // the BassPrint screen is open. Seeded synchronously above.
        viewModelScope.launch {
            combine(eng.normalizationSourceFlow, _fidelityPolicy) { source, policy -> benedictionGateOf(source, policy == FidelityPolicy.PENITENT) }
                .distinctUntilChanged()
                .collect { _benedictionGate.value = it }
        }
        // The RE-FEED when the gate opens or closes (the source changes). Alive whether or not the BassPrint screen is
        // open (the writers of the source are in the UI, so this is alive for every runtime change). The change goes through the mirror, so it reaches the engine through
        // [setTemperedSlider] (which withdraws a staged DSD successor on a crossing of 0) and marks the stage dirty ONLY if the engine's field changed; then it
        // applies exactly as a slider release does ([applyTemperedNow]: PCM rewind with the fade, DSD regime rebuild, heretical gapped rebuild). A change that lands
        // before the seed is held by the mirror. With the toggle off the field does not change, so nothing rebuilds. On the Penitent path the session already built
        // at 0 (the lane's per-create read), so the change is cleaned and not applied: no redundant gapped rebuild.
        viewModelScope.launch {
            eng.normalizationSourceFlow
                .map { com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.gateOpen(it, penitent = false) }
                .distinctUntilChanged()
                .collect { open ->
                    if (temperedMirror.commitGate(open)) {
                        if (_fidelityPolicy.value == FidelityPolicy.PENITENT) {
                            dspApplyOrchestrator.markClean(DspApplyStage.TEMPERED)
                        } else {
                            applyTemperedNow()
                        }
                    }
                }
        }
        // The live give-back state, one-shot below the guard.
        viewModelScope.launch {
            combine(
                eng.normalizationSourceFlow,
                eng.rgSinkFlow,
                // The structural volume gate is a plain engine read: sampled on the diagnostics tick, never latched.
                eng.playbackDiagnostics.map { eng.structuralDvcEnabled }.distinctUntilChanged(),
                // A usable hardware volume control (HVC present with a range), sampled on the tick the same way.
                eng.playbackDiagnostics.map { eng.hvcPresent && eng.hvcVolumeRange != null }.distinctUntilChanged(),
                // The heretical arm reads the policy (the sink and DVC terms do not apply there; Penitent is never returned).
                _fidelityPolicy,
            ) { source, sink, dvc, hvc, policy ->
                benedictionGiveBackCanFlow(source, sink, dvc, hvc, heretical = policy.isHeretical(), penitent = policy == FidelityPolicy.PENITENT)
            }
                .collect { _benedictionGiveBackCanFlow.value = it }
        }
        //  - Retry on its own: a release the session could not take (no pacing snapshot yet, or a blocked apply) leaves the
        //    stage's dirty flag set in the orchestrator, which is the only state. It is re-attempted from the diagnostics
        //    collector in [observeEngineDiagnostics], in step with the first-snapshot clean-up, so the two can never race (see there). An apply
        //    that lands marks the stage clean, which ends the retry.
        //  - The heard-track line and the "applying" signal, derived per tick (never latched). The demotion clause reads
        //    the publisher's held row at the REMEMBERED notch, so it shows with the toggle off too; the read takes the
        //    publisher's leaf lock briefly, off the main thread and never on the pacing thread.
        viewModelScope.launch {
            combine(
                eng.playbackDiagnostics
                    // The session's decided regime notch is a plain engine read, sampled on the tick so its change re-derives the readout.
                    .map { d -> d.pacing?.let { BenedictionPacingSample(it.temperedDisplay, it.temperedSourceIsDsd, it.loudnessReturnedDb ?: 0f, eng.sessionTemperedRegimeNotch) } }
                    .distinctUntilChanged(),
                temperedMirror.enabled,
                temperedMirror.notch,
                sessionConditionsFlow,
                // The policy, paired with the heretical session's own stage truth (from its diagnostics snapshot,
                // never the USB publisher's display), so the heretical line states the stage the listener's chain holds and the level its own gain applied.
                // The source in force joins the policy, so the gate is its own input of the readout.
                combine(
                    _fidelityPolicy,
                    _pipelineDiagnostics.map { diag -> hereticalStageTruthOf(diag) }.distinctUntilChanged(),
                    eng.normalizationSourceFlow,
                ) { p, t, src -> Triple(p, t, src) },
            ) { pacing, enabled, notch, session, policyStageSource ->
                val (policy, hereticalStage, source) = policyStageSource
                val gate = benedictionGateOf(source, policy == FidelityPolicy.PENITENT)
                // The song of the DISPLAYED resolution (it carries its own id), never the publisher's current one: in the
                // drain window the two can differ, and A's display must not be paired with B's row.
                val heardSongId = pacing?.display?.songId?.takeIf { it != 0L }
                val heretical = policy.isHeretical()
                // The remembered notch is read deliberately (with the toggle off too), but never while the gate is closed: nothing converts while BassPrint is withheld.
                val demotes = !heretical && gate == BenedictionGate.OPEN && session.isDsdTransport && !session.isBitPerfect &&
                    heardSongId?.let { songId ->
                        eng.temperedPublisher.resolvableHeld(songId, policy, notch)
                    } == true
                heardSongId to BenedictionReadoutInputs(
                    enabled = enabled,
                    display = pacing?.display,
                    liveNotch = com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.effectiveNotch(enabled, notch, gate == BenedictionGate.OPEN),
                    sourceIsDsd = pacing?.sourceIsDsd == true,
                    policyRefuses = session.isBitPerfect,
                    heretical = heretical,
                    demotesAtRememberedNotch = demotes,
                    returnedDb = pacing?.returnedDb ?: 0f,
                    hereticalStage = if (heretical) hereticalStage else null,
                    gate = gate,
                    sessionRegimeNotch = pacing?.sessionRegimeNotch,
                )
            }
                // A track the resolver reads as "not measured" may still HAVE a row whose low-band scalars are absent
                // (`lacksLowBandScalars`, the one definition the backfill lane and the resolver share). Unparked, a re-measure
                // is pending: the awaits-renewal line. Retry-parked, none will come: the could-not-be-measured line. A row
                // that is complete, or absent altogether, shows the plain not-measured line. The resolver is untouched; read
                // only for that reason, once per distinct shown state.
                // For a NOT_MEASURED display the playing track's row is OBSERVED (Room's invalidation on `loudness_measurements`,
                // `observeBySongId`), so a re-measure that lands while the track plays re-derives the facts at once instead of waiting for an unrelated
                // change; a row that is now complete (neither stale nor parked) is the "has now been measured" line. Any other display derives once.
                // Two known limits: the heretical lane is unchanged, and a PARKED-flag change alone (the scan-failure table, not observed here) does not re-trigger; only a write to the row does.
                .flatMapLatest { (songId, inputs) ->
                    val reason = (inputs.display?.resolution as? com.voxmachinaaudio.player.data.loudness.TemperedResolution.Identity)?.reason
                    val derive: suspend (com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity?) -> BenedictionReadout = { row ->
                        // The same read tells a PARKED row (scalars absent, retry-parked: it will never be renewed) from a stale one.
                        var staleRow = false
                        var parkedRow = false
                        var completeRow = false
                        try {
                            if (row != null && row.lacksLowBandScalars()) {
                                val parked = db.loudnessScanFailureDao().findBySongId(songId!!)?.parked == true
                                parkedRow = parked
                                staleRow = !parked
                            } else if (row != null) {
                                completeRow = true
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // A failed read leaves all false: the plain not-measured line.
                            staleRow = false
                            parkedRow = false
                            completeRow = false
                        }
                        deriveBenedictionReadout(
                            inputs.copy(heardTrackHasStaleRow = staleRow, heardTrackLowBandParked = parkedRow, heardTrackNowMeasured = completeRow),
                        )
                    }
                    if (reason == com.voxmachinaaudio.player.data.loudness.IdentityReason.NOT_MEASURED && songId != null) {
                        db.loudnessMeasurementDao().observeBySongId(songId)
                            .map { row -> derive(row) }
                            .catch { e ->
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                emit(deriveBenedictionReadout(inputs))
                            }
                    } else {
                        flowOf(deriveBenedictionReadout(inputs))
                    }
                }
                .flowOn(Dispatchers.Default)
                .collect { _benedictionReadout.value = it }
        }
    }

    private fun launchLoudnessAcquisition(context: Context, eng: PlaybackEngine, db: com.voxmachinaaudio.player.data.db.AppDatabase, songDaoRef: com.voxmachinaaudio.player.data.db.SongDao, lnPrefStore: com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore) {
        // Consent-gated activation controller (thermal listener + scanner +
        // backfill scheduling). One-shot: constructed below the engine guard,
        // so there is no prior instance to stop — a plain local, exactly like
        // the sibling one-shot collectors in [bindService] and [bindBenediction]. A rebind never re-runs this block: the engine guard turns it away first.
        val lnController = com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionController(
            appContext = context.applicationContext,
            diagnostics = shownDiagnostics(eng),
            engineSessionActive = eng.sessionActive,
            scope = viewModelScope,
            fullSpeedEnabled = lnPrefStore.fullSpeedEnabled,
        )
        viewModelScope.launch {
            lnPrefStore.acquisitionEnabled.collect { enabled ->
                _acquisitionEnabled.value = enabled
                if (enabled) {
                    lnController.start()
                } else {
                    lnController.stop()
                    // Reflect the disable instantly; the 10s poll cadence
                    // (below) would otherwise leave "Measuring" lingering up
                    // to 10s after the toggle flips.
                    _loudnessAcquisitionStatus.value = null
                    _loudnessBackfillRunning.value = false
                }
            }
        }

        // Coverage-witness poll (see loudnessCoverageSnapshot KDoc for
        // why a poll, not a reactive Flow, is the right mechanism here).
        // Same cadence also derives the listener-vocabulary
        // status witness — null-hidden while acquisition is
        // disabled (no controller running to ask).
        //
        // One-shot, like the controller above: below the engine guard, so it
        // runs once per VM lifetime and a bare `viewModelScope.launch` is
        // correct — a rebind is turned away at the guard and never re-enters
        // this block, so no duplicate poll loop can accumulate.
        // The coverage snapshot is a library-truth witness
        // independent of the acquisition toggle — up to nine COUNT queries per
        // tick (the three coverage counts, the four stale lanes, the ready count and the low-band-parked count), indexed joins, trivial cost — and runs on every tick regardless of
        // [_acquisitionEnabled]. Gating it would make the paused surface display
        // a stale/absent bar and a false "measuring" line forever
        // Only the acquisition STATUS
        // witness stays null-hidden while acquisition is disabled — there
        // is no controller running to ask.
        viewModelScope.launch {
            // The BACKFILL governor's inputs, built where the poll runs, so the ONE
            // status below can speak for the re-measure work with the verdict the worker itself consults.
            val backfillGovernorShell = com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs(context.applicationContext)
            while (true) {
                // One cycle is guarded, so a throw in one poll (a DAO read, the WorkManager read)
                // is logged and the loop continues; CancellationException rethrows.
                runGuardedPollCycle("LoudnessCoveragePoll") {
                    val total = songDaoRef.countAll()
                    val measured = db.loudnessMeasurementDao().count()
                    val unreadable = db.loudnessScanFailureDao().countParked()
                    // The stale lanes' COUNT twins (the worker's own predicates), so a library with only re-measure
                    // work left does not read "all measured" and the status block does not fall silent.
                    val staleLowBand = songDaoRef.countLowBandUnmeasured()
                    val lowBandReady = songDaoRef.countLowBandReady()
                    val lowBandParked = db.loudnessScanFailureDao().countLowBandParked()
                    val staleTruePeak = songDaoRef.countStaleTruePeak(
                        com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS,
                    )
                    val staleDsdDecimator = songDaoRef.countStaleDsdDecimator(
                        com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS,
                        com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES,
                        com.voxmachinaaudio.player.data.db.SongEntity.DSD_COMPRESSION_TYPES,
                    )
                    // The tempo lane's COUNT, only while tempo is wanted (the worker's own condition).
                    val staleTempo = if (com.voxmachinaaudio.player.data.loudness.isTempoMeasurementWanted(context.applicationContext)) {
                        songDaoRef.countTempoUnmeasured()
                    } else {
                        0
                    }
                    // The local Snapshot is built BEFORE
                    // the status assignment so `isFullyCovered` is same-tick-fresh with the
                    // status it gates.
                    val snapshot = com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness.Snapshot(
                        totalTracks = total,
                        measuredTracks = measured,
                        unreadableTracks = unreadable,
                        staleLowBandTracks = staleLowBand,
                        staleTruePeakTracks = staleTruePeak,
                        staleDsdDecimatorTracks = staleDsdDecimator,
                        lowBandReadyTracks = lowBandReady,
                        lowBandParkedTracks = lowBandParked,
                        staleTempoTracks = staleTempo,
                    )
                    _loudnessCoverageSnapshot.value = snapshot
                    // The acquisition status drives the
                    // "Measuring…" sigil / PAUSED_* labels, which are TRANSIENT governor
                    // reasons owed ONLY while measurable work is pending. Gate on
                    // `hasMeasurableWorkRemaining` (NOT bare `!isFullyCovered`, which is also
                    // true for an EMPTY library where nothing is owed): the
                    // block falls silent both at a true 100% AND for a zero-measurable library.
                    // The snapshot-driven bar + counts and the `!acquisitionEnabled`
                    // disabled-state disclosure are separate producers and remain.
                    //
                    // This is the ONE status, computed once, read by Loudness Management and by the
                    // Benediction's tab. It is the queue scan's verdict while a scan decode is
                    // active or recent; otherwise it is Backfill's reading: the BACKFILL governor's verdict, read with whether the Backfill work
                    // is RUNNING in WorkManager ([LoudnessAcquisitionStatus.forBackfill]); the same run state is published for
                    // the tab's cog, which shows only while that work runs.
                    // The WorkManager read is bounded: a read that never returns reads as "not running".
                    val backfillRunning = readBoundedOrFalse(BACKFILL_RUNNING_READ_TIMEOUT_MS) {
                        com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer
                            .isBackfillRunning(context.applicationContext)
                    }
                    _loudnessBackfillRunning.value = _acquisitionEnabled.value && backfillRunning
                    _loudnessAcquisitionStatus.value = chooseSharedLoudnessStatus(
                        snapshot = snapshot,
                        acquisitionEnabled = _acquisitionEnabled.value,
                        queueStatus = lnController.currentStatus(),
                        backfillVerdict = com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.decide(
                            com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass.BACKFILL,
                            backfillGovernorShell.snapshot(
                                sessionActive = eng.sessionActive.value,
                                assayInFlight = com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared.assayInFlight,
                            ),
                            fullSpeed = _fullSpeedEnabled.value,
                        ),
                        backfillRunning = backfillRunning,
                        scanActiveRecently = com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared.scanActiveRecently,
                    )
                }
                kotlinx.coroutines.delay(LOUDNESS_COVERAGE_POLL_MS)
            }
        }
    }

    private fun launchEnrichmentProgressPolls(context: Context, eng: PlaybackEngine) {
        // The AcoustID/Discogs per-source progress witness polls. Two independent
        // viewModelScope loops (never one mega-loop) — one per source, since
        // EITHER can be enabled independently of the other (Discogs egress
        // consent and AcoustID's two toggles are stored, and consulted,
        // independently — [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore]'s
        // own class KDoc).
        //
        // Observability-only: every read below is a `suspend fun`
        // DAO read, a pure [ScanGovernor.decide] call against a FRESH
        // [AndroidScanGovernorInputs] snapshot, or a rate-limiter/connectivity
        // ACCESSOR — none of these mutate enrichment state, admit work, or
        // touch [ScanGovernor]'s admission ladder in any way a real worker
        // loop does not already touch independently. This poll can never
        // change what the scanners do; it only ever reports what they are
        // already doing.
        //
        // SUBSCRIBER-GATED. Both loops check `subscriptionCount.value` FIRST,
        // before any DB/governor/rate-limiter read: while the AcoustID/
        // Discogs settings screen (the only collector of these StateFlows —
        // MainActivity.kt's own `collectAsStateWithLifecycle` call sites) is
        // not on-screen, the loop SUSPENDS on
        // `subscriptionCount.first { it > 0 }` — a `StateFlow<Int>`'s own
        // `first { predicate }` registers a collector on `subscriptionCount`
        // itself and resumes the instant a new subscriber appears, with ZERO
        // wakeups while genuinely idle (no periodic re-check delay at all)
        // — rather than the full non-sargable eligible-not-enrolled COUNT on
        // [ENRICHMENT_PROGRESS_POLL_MS]. A `MutableStateFlow`'s own
        // `subscriptionCount` is an equivalent subscriber-count gate to
        // restructuring into `flow { ... }.stateIn(...,
        // SharingStarted.WhileSubscribed(...), ...)` — chosen over that
        // restructure because [db]/[appContext]/[eng] are all local to this
        // `run { }` block (constructed from the parameters `bindService` hands this function),
        // and `stateIn` would need to be called EAGERLY at property-init
        // time, well before `context`/`eng` exist (`context` is a
        // `bindService(service, context)` PARAMETER, not a class field); the
        // existing `MutableStateFlow`-backed property shape needs no such
        // restructuring. See [acoustIdEnrichmentProgressStatus]'s
        // own KDoc for what this trades: while unsubscribed, the
        // last-computed value is left STALE (never reset to `null`) rather
        // than actively cleared — nobody is rendering it, and the next
        // subscribe re-populates it IMMEDIATELY (the suspend resumes on the
        // same recomposition frame that attaches the collector, no polling
        // latency of any kind).
        run {
            val appContext = context.applicationContext
            val governorShell = com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs(appContext)
            val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(appContext)
            fun freshGovernorInputs(): com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.ScanGovernorInputs =
                governorShell.snapshot(
                    sessionActive = eng.sessionActive.value,
                    assayInFlight = com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared.assayInFlight,
                )

            // AcoustID leg — null unless EITHER the local
            // fingerprint-compute toggle OR the network-egress consent is on,
            // mirroring EnrichmentAcquisitionController's own OR-gated
            // start/stop posture (the driving scanner loop runs under the
            // identical OR, so "acquisition running" here agrees with
            // whether that loop is actually alive).
            viewModelScope.launch {
                val pendingEnrichmentDao = db.pendingEnrichmentDao()
                val fingerprintCandidateDao = db.fingerprintCandidateDao()
                while (true) {
                    // Subscriber gate —
                    // SUSPENDS (zero wakeups) rather than polls; see this
                    // block's own header comment above.
                    if (_acoustIdEnrichmentProgressStatus.subscriptionCount.value <= 0) {
                        _acoustIdEnrichmentProgressStatus.subscriptionCount.first { it > 0 }
                    }
                    val enrichmentEnabled = com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                        .readEnrichmentEnabledOnce(appContext)
                    val egressConsentEnabled = com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                        .readEgressConsentEnabledOnce(appContext)
                    if (!enrichmentEnabled && !egressConsentEnabled) {
                        _acoustIdEnrichmentProgressStatus.value = null
                        kotlinx.coroutines.delay(ENRICHMENT_PROGRESS_POLL_MS)
                        continue
                    }
                    val snapshot = com.voxmachinaaudio.player.data.enrichment.AcoustIdEnrichmentCoverageWitness.read(
                        db = db,
                        pendingEnrichmentDao = pendingEnrichmentDao,
                        fingerprintCandidateDao = fingerprintCandidateDao,
                    )
                    // The fingerprinting front
                    // has ITS OWN ScanGovernor.decide verdict
                    // (ScanWorkClass.ENRICHMENT_FINGERPRINT), independently
                    // halt-able from ENRICHMENT_FETCH's verdict (a
                    // BATTERY_SAVER/LOW_BATTERY halt applies to
                    // ENRICHMENT_FINGERPRINT but is EXEMPTED for
                    // ENRICHMENT_FETCH — ScanGovernor.decide's own KDoc,
                    // "carve-out... scoped to
                    // ENRICHMENT_FETCH alone"). BOTH verdicts are consulted
                    // here — checking only the fetch verdict would silently
                    // hide exactly this halt class, reproducing the bug this
                    // change exists to cure at the fingerprinting-front
                    // layer.
                    val inputs = freshGovernorInputs()
                    val fingerprintVerdict = com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.decide(
                        com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass.ENRICHMENT_FINGERPRINT,
                        inputs,
                    )
                    val fetchVerdict = com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.decide(
                        com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass.ENRICHMENT_FETCH,
                        inputs,
                    )
                    val haltReason =
                        (fingerprintVerdict as? com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.Verdict.Halt)?.reason
                            ?: (fetchVerdict as? com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.Verdict.Halt)?.reason
                    val isOnline = com.voxmachinaaudio.player.data.enrichment.EnrichmentConnectivityWitness.isNetworkAvailable(appContext)
                    _acoustIdEnrichmentProgressStatus.value = com.voxmachinaaudio.player.data.enrichment.EnrichmentAcquisitionStatus.deriveLive(
                        snapshot = snapshot,
                        haltReason = haltReason,
                        isOnline = isOnline,
                        // The two-toggle disagreement
                        // derivation. Both booleans were ALREADY read above
                        // for this tick's own null-gate; forwarded here
                        // rather than re-read, so `deriveLive` performs no
                        // NEW preference I/O of its own (that function's own
                        // KDoc).
                        fingerprintComputeEnabled = enrichmentEnabled,
                        egressConsentEnabled = egressConsentEnabled,
                    )
                    // Poll-stop — once the pipeline is honestly
                    // complete, the non-sargable eligible-not-enrolled COUNT is
                    // not worth re-paying on every ordinary tick. Rather than a
                    // hard stop (which would violate "derived, never latched" —
                    // a later library rescan can always re-grow Y), this widens
                    // the delay for THIS tick only to a coarser cadence; the next
                    // iteration re-checks at that coarser cadence and returns to
                    // the ordinary cadence the moment `isComplete` no longer
                    // holds.
                    //
                    // The ×6 widening is retained at the 3s base (→ 18s
                    // post-complete) rather than grown further — 18s is still
                    // coarse enough to keep the completed-state re-poll cheap
                    // (the whole point of the widen), and this widened branch
                    // is ALSO subscriber-gated, so it only ever costs anything
                    // while the settings screen is open and already Complete.
                    kotlinx.coroutines.delay(
                        if (snapshot.isComplete) ENRICHMENT_PROGRESS_POLL_MS * 6 else ENRICHMENT_PROGRESS_POLL_MS,
                    )
                }
            }

            // Discogs leg — null unless the Discogs egress consent
            // is on (no separate local-compute toggle on this leg).
            viewModelScope.launch {
                val pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao()
                val discogsAdmissionCandidateDao = db.discogsAdmissionCandidateDao()
                while (true) {
                    // Subscriber gate —
                    // SUSPENDS (zero wakeups) rather than polls; see this
                    // block's own header comment above.
                    if (_discogsEnrichmentProgressStatus.subscriptionCount.value <= 0) {
                        _discogsEnrichmentProgressStatus.subscriptionCount.first { it > 0 }
                    }
                    val discogsEgressConsentEnabled = com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                        .readDiscogsEgressConsentEnabledOnce(appContext)
                    if (!discogsEgressConsentEnabled) {
                        _discogsEnrichmentProgressStatus.value = null
                        kotlinx.coroutines.delay(ENRICHMENT_PROGRESS_POLL_MS)
                        continue
                    }
                    val snapshot = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsEnrichmentCoverageWitness.read(
                        db = db,
                        pendingDiscogsEnrichmentDao = pendingDiscogsEnrichmentDao,
                        discogsAdmissionCandidateDao = discogsAdmissionCandidateDao,
                    )
                    // Single work-class on this leg (no fingerprinting front) —
                    // ENRICHMENT_FETCH's own verdict is the whole story.
                    val fetchVerdict = com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.decide(
                        com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass.ENRICHMENT_FETCH,
                        freshGovernorInputs(),
                    )
                    val haltReason =
                        (fetchVerdict as? com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.Verdict.Halt)?.reason
                    val isOnline = com.voxmachinaaudio.player.data.enrichment.EnrichmentConnectivityWitness.isNetworkAvailable(appContext)
                    _discogsEnrichmentProgressStatus.value = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAcquisitionStatus.deriveLive(
                        snapshot = snapshot,
                        haltReason = haltReason,
                        isOnline = isOnline,
                    )
                    kotlinx.coroutines.delay(
                        if (snapshot.isComplete) ENRICHMENT_PROGRESS_POLL_MS * 6 else ENRICHMENT_PROGRESS_POLL_MS,
                    )
                }
            }
        }
    }

    private fun bindLibrarySync(context: Context, syncMgr: com.voxmachinaaudio.player.data.LibrarySyncManager) {
        // Forward the scan-completed signal from the sync manager to the UI layer.
        viewModelScope.launch {
            syncMgr.syncCompletedAtLeastOnce.collect { _libraryScanCompleted.value = it }
        }

        // Prune folder nav stack when a library rescan removes a previously-valid folder.
        // Truncates the stack to the deepest entry whose path still exists in the new tree.
        viewModelScope.launch {
            folderTree.collect { tree ->
                val stack = _folderNavStack.value
                if (stack.isEmpty()) return@collect
                val validStack = mutableListOf<String>()
                var nodes = tree
                for (path in stack) {
                    val node = nodes.find { it.path == path } ?: break
                    validStack.add(path)
                    nodes = node.subfolders
                }
                if (validStack.size < stack.size) {
                    _folderNavStack.value = validStack
                }
            }
        }

        // Forward the scan-in-progress signal from the sync manager to the UI layer.
        // MUST be launched BEFORE any syncMgr.sync()/syncAndResolveArt() coroutine —
        // otherwise on fast devices a small-library scan can complete before the
        // collector subscribes and the StateFlow replay only delivers the current
        // (false) value, missing the true→false transition entirely.
        syncMgr.isScanning.onEach { _isScanning.value = it }.launchIn(viewModelScope)

        // Surface re-grant toasts for stale USB grants.
        // Collects RegrantToastEvent from sync-time volume reconciliation (reconcileVolumeUuids).
        // Prose constants live in GrantedTreeStrings per SNACKBAR_PERMISSION_FAILED precedent.
        //
        // RegrantToastEvent carries no reason: every event uses the same text, one format call.
        //
        // Ordering invariant:
        // MUST be launched BEFORE the Dispatchers.IO sync launch below. `viewModelScope`
        // defaults to Dispatchers.Main.immediate, so this `launch` runs its body — including
        // `collect`'s subscription to syncMgr.regrantToastEvents — SYNCHRONOUSLY, in-line, up
        // to the first suspension point, before control returns to this call site. That is
        // the actual protection against a re-grant toast being missed: by the time the
        // Dispatchers.IO sync coroutine below can emit anything, this collector is already
        // subscribed. A future change that adds an explicit dispatcher here (e.g.
        // Dispatchers.IO or Dispatchers.Default) would silently break that guarantee and
        // reintroduce a real race window for toast delivery (see LibrarySyncManager's
        // regrantToastLatchedKeys KDoc for the full account of what does and does not
        // protect emission today).
        // The application context outlives the Activity (this collector must), but the
        // Activity's font-scale override never touches it — so it is wrapped by the same
        // override (`FontScalePin.pinned`). On API 29 the toast inflates from
        // this context and holds 1.0; from API 30 the system draws text toasts itself.
        val appCtx = com.voxmachinaaudio.player.FontScalePin.pinned(context.applicationContext)
        viewModelScope.launch {
            syncMgr.regrantToastEvents.collect { event ->
                val msg = com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings.TOAST_REGRANT_PERMISSION_DENIED
                    .format(event.displayName)
                android.widget.Toast.makeText(appCtx, msg, android.widget.Toast.LENGTH_LONG).show()
            }
        }

        // Sync library: emit cache → diff MediaStore → background art extraction
        //
        // The durable
        // in-flight-swap marker recovery pass MUST complete before the
        // FIRST prune-capable sync ever runs — a crash-orphaned temp from a
        // PRIOR process run must never be mistaken for a genuinely-deleted
        // file by this sync's own prune. Routed through [launchRecoveredSync]
        // (see that method's own KDoc for the full
        // "why every prune-capable launch site, not just this pair" account
        // and the complete call-site enumeration) rather than an inline
        // `SwapMarkerRecoveryGate.ensureRecovered` + launch here directly.
        launchRecoveredSync(context) { syncMgr.syncAndResolveArt() }

        // Re-sync on MediaStore changes (ContentObserver)
        syncMgr.registerObserver {
            launchRecoveredSync(context) { syncMgr.syncAndResolveArt() }
        }
    }

    private fun observeStoredSettings(store: com.voxmachinaaudio.player.persistence.PlaybackStateStore) {
        // Collect settings toggles from DataStore
        viewModelScope.launch {
            store.autoPlayOnConnect.collect { _autoPlayOnConnect.value = it }
        }
        // Mirror the persisted creed-consumed notice flag.
        viewModelScope.launch {
            store.creedConsumedNotice.collect { stored ->
                val next = com.voxmachinaaudio.player.common.mirrorOnStoreEmit(
                    com.voxmachinaaudio.player.common.CreedNoticeMirror(_creedConsumedNotice.value, creedConsumedNoticeAcknowledged), stored,
                )
                creedConsumedNoticeAcknowledged = next.acknowledged
                _creedConsumedNotice.value = next.head
            }
        }
        viewModelScope.launch {
            store.keepScreenOn.collect { _keepScreenOn.value = it }
        }
        viewModelScope.launch {
            store.playerVisualizer.collect { _playerVisualizer.value = it }
        }
        viewModelScope.launch {
            store.digitalVolumeEnabled.collect { _digitalVolumeEnabled.value = it }
        }
        viewModelScope.launch {
            store.digitalVolumeLevel.collect { _digitalVolumeLevel.value = it }
        }
        // ReplayGain policy → ViewModel state.
        viewModelScope.launch {
            store.replayGainEnabled.collect { _replayGainEnabled.value = it }
        }
        viewModelScope.launch {
            store.replayGainMode.collect { _replayGainMode.value = it }
        }
        // Channel Balance — DataStore → ViewModel state.
        // Settings-screen sliders read from DataStore (this feed);
        // the pipeline card reads the LIVE dynamic values via [pipelineCardRowsState]
        // sourced from [PlaybackEngine.classificationInputFlow].
        viewModelScope.launch {
            store.channelBalanceLeftDb.collect { _channelBalanceLeftDb.value = it }
        }
        viewModelScope.launch {
            store.channelBalanceRightDb.collect { _channelBalanceRightDb.value = it }
        }
    }

    private fun observeEngineDiagnostics(eng: PlaybackEngine) {
        // Project the engine's ClassificationInputSnapshot
        // into the pipeline card row states. Single collector; splits the
        // snapshot into the two row flows so RenderPipelineCard never touches
        // engine internals.
        viewModelScope.launch {
            eng.classificationInputFlow.collect { snap ->
                if (snap == null) {
                    _convolverRowUiState.value = ConvolverRowUiState.OFF
                    // Under HERETICAL the classificationInputFlow is null (no USB session).
                    // Do NOT write EMPTY — the heretical pipeline card rows are populated by the
                    // pipelineDiagnosticsFlow collector below. Writing EMPTY here would blank the
                    // card immediately after the heretical pipeline emits its first diagnostics.
                    if (!_fidelityPolicy.value.isHeretical()) { // Covers HERETICAL + PENITENT
                        _pipelineCardRowsState.value = PipelineCardRowsState.EMPTY
                    }
                    // Clear resamplerInChain when session ends (no active chain).
                    _resamplerInChain.value = false
                } else {
                    val dyn = snap.dynamic
                    _convolverRowUiState.value = projectConvolverRow(snap)
                    // Live RESAMPLER_IRON_FURNACE chain membership, updated by
                    // recomputeLiveFidelity after every T14 commit and EQ/Conv hot-swap.
                    _resamplerInChain.value = com.voxmachinaaudio.player.audio.diagnostics.DspStage.RESAMPLER_IRON_FURNACE in snap.structural.dspChain
                    _pipelineCardRowsState.value = PipelineCardRowsState(
                        digitalVolumeDb = dyn.dvc.gainDb,
                        channelBalanceLeftDb = dyn.channelBalance.leftDb,
                        channelBalanceRightDb = dyn.channelBalance.rightDb,
                        resamplerFilterMode = dyn.ironFurnace.filterMode.name,
                        // EQ row unified from classificationInputFlow
                        // (no stale-gate window between staticDiag and
                        // the other classificationInputFlow-sourced rows).
                        eqMasterEnabled = dyn.eq.masterEnabled,
                        eqPreampDb = dyn.eq.preampDb,
                        eqUserHeadroomDb = dyn.eq.userHeadroomDb,
                        // Live HEADROOM_APPLIER chain
                        // membership, updated symmetrically with EQ by recomputeLiveFidelity.
                        headroomApplierActive = com.voxmachinaaudio.player.audio.diagnostics.DspStage.HEADROOM_APPLIER in snap.structural.dspChain,
                        // Live CROSSFEED chain membership + preset label.
                        crossfeedActive = com.voxmachinaaudio.player.audio.diagnostics.DspStage.CROSSFEED in snap.structural.dspChain,
                        crossfeedPresetLabel = snap.structural.crossfeedPreset?.let { preset ->
                            snap.structural.crossfeedVoicing?.let { voicing ->
                                com.voxmachinaaudio.player.engine.dsp.crossfeedLabel(preset, voicing)
                            }
                        },
                        // Live TEMPERED chain membership.
                        temperedActive = com.voxmachinaaudio.player.audio.diagnostics.DspStage.TEMPERED in snap.structural.dspChain,
                        // Live AUDITORY_COMPENSATION chain membership + reference level.
                        auditoryCompActive = com.voxmachinaaudio.player.audio.diagnostics.DspStage.AUDITORY_COMPENSATION in snap.structural.dspChain,
                        auditoryCompReferenceLevelDb = snap.structural.auditoryCompReferenceLevelDb,
                        // DSP stage processing rate from
                        // StructuralTruth.dspStageProcessingRateHz (= outputSampleRateHz, the
                        // post-resampler spec rate). Post-resampler processors run at the spec rate;
                        // FrequencyResponseCurve uses this so its biquad math matches what
                        // the DSP processors actually compute.
                        dspStageProcessingRateHz = snap.structural.dspStageProcessingRateHz,
                    )
                }
            }
        }
        // Reservoir strategy for EQ apply gating.
        viewModelScope.launch {
            eng.playbackDiagnostics.collect { diag ->
                val wasReservoir = _isReservoirStrategy.value
                _isReservoirStrategy.value = diag.pacing?.isReservoirStrategy ?: false
                // Clear all DSP-apply dirty flags on session change (new pacing
                // snapshot with different session).
                // Both EQ and RESAMPLER dirty are owned by the orchestrator.
                if (!wasReservoir && _isReservoirStrategy.value) {
                    dspApplyOrchestrator.markAllClean()
                    // The clean-up above also dropped a release made in the build window, after
                    // the session resolved its stage but before this first snapshot. A new session inherits the slider it
                    // was built at, so the stage is re-marked dirty ONLY if a notch it was built at is not the engine's live
                    // notch: the notch a DSD payload's regime was decided at (captured at assembly, never restamped; null for
                    // a PCM payload), or the notch stamped on the shown resolution. Either one differing is a lost release.
                    val stamped = diag.pacing?.temperedDisplay?.notch
                    val decided = eng.sessionTemperedRegimeNotch
                    val live = eng.temperedSlider
                    if ((decided != null && decided != live) || (stamped != null && stamped != live)) {
                        dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)
                    }
                }
                // Retry on its own, in the same collector and AFTER the clean-up, so a dirty flag left from before the
                // session (already cleaned above) never fires a redundant regime rebuild. A release the session could not
                // take is re-attempted on each snapshot until it lands.
                if (shouldRetryTemperedApply(
                        dirty = dspApplyOrchestrator.isDirty(DspApplyStage.TEMPERED),
                        hasPacing = diag.pacing != null,
                    )
                ) {
                    applyTemperedNow()
                }
            }
        }
        // Sealed Witness: project integrity digest from pacing tier.
        viewModelScope.launch {
            eng.playbackDiagnostics.collect { diag ->
                _integrityDigest.value = diag.pacing?.integrity
            }
        }
        // Project RG gain dB into pipeline card rows state.
        // Separate collector so it doesn't interfere with the classificationInputFlow collector
        // (which owns the other row fields). Uses .update {} to merge without clobbering other fields.
        viewModelScope.launch {
            eng.playbackDiagnostics.collect { diag ->
                _pipelineCardRowsState.update {
                    it.copy(
                        normalizationDb = diag.pacing?.normalizationDb,
                        normalizationSource = diag.pacing?.normalizationSource,
                        // The BassPrint row's text, re-derived on every tick (never latched).
                        temperedBassText = benedictionCardRowText(diag.pacing?.temperedDisplay, diag.pacing?.loudnessReturnedDb ?: 0f),
                    )
                }
            }
        }
    }

    private fun observeResamplerAndDisplaySettings(store: com.voxmachinaaudio.player.persistence.PlaybackStateStore) {
        viewModelScope.launch {
            // The stored preference echoes back; the picker is DERIVED from it and the running mode.
            store.resampleFilterMode.collect { raw ->
                _resampleFilterMode.value = raw
                recomputeResamplerDivergence()
            }
        }
        viewModelScope.launch {
            while (true) {  // delay() is cancellable: ends with viewModelScope
                _hereticalClipCounts.value =
                    if (_fidelityPolicy.value.isHeretical()) playbackService?.hereticalClipCounts() else null
                recomputeResamplerDivergence()
                kotlinx.coroutines.delay(500)
            }
        }
        viewModelScope.launch {
            store.resampleFilterModeResolved.collect { r -> _persistedModeFallback.value = r.fallback?.let { it.raw to it.fallback } }
        }
        viewModelScope.launch {
            store.ambientStyle.collect { name ->
                try { _ambientStyle.value = com.voxmachinaaudio.player.ui.components.AmbientStyle.valueOf(name) }
                catch (_: IllegalArgumentException) {}
            }
        }
        // Luminous Immersion renderer slot: restore the pick; none stored is the Emblem.
        viewModelScope.launch {
            _luminousVariant.value = com.voxmachinaaudio.player.ui.components.LuminousVariant.parse(store.luminousVariant.first())
        }
        // Luminous Immersion background slot: restore it, or seed it ONCE and persist the seed under its own key.
        // The seed is Chromatic Drift for every listener, whatever their ambient style,
        // and a stored name that is not admitted is reseeded to it. Only an admitted name is ever accepted.
        viewModelScope.launch {
            val admitted = { s: com.voxmachinaaudio.player.ui.components.AmbientStyle? ->
                s?.takeIf { com.voxmachinaaudio.player.ui.screens.isLuminousBackdrop(it) }
            }
            val parse = { name: String? ->
                name?.let { n -> try { com.voxmachinaaudio.player.ui.components.AmbientStyle.valueOf(n) } catch (_: IllegalArgumentException) { null } }
            }
            val stored = admitted(parse(store.luminousAmbientStyle.first()))
            if (stored != null) {
                _luminousAmbientStyle.value = stored
            } else {
                val seed = com.voxmachinaaudio.player.ui.components.AmbientStyle.CHROMATIC_DRIFT
                _luminousAmbientStyle.value = seed
                store.setLuminousAmbientStyle(seed.name)
            }
        }
        // Restore persisted library sort mode, then persist future changes
        viewModelScope.launch {
            val persisted = store.librarySortMode.first()
            try { sortMode.value = SortMode.valueOf(migrateLegacySortName(persisted)) } catch (_: IllegalArgumentException) {}
            sortMode.collect { store.setLibrarySortMode(it.name) }
        }
        // Restore persisted library view mode, then persist future changes
        viewModelScope.launch {
            val persisted = store.libraryViewMode.first()
            try { libraryViewMode.value = LibraryViewMode.valueOf(persisted) } catch (_: IllegalArgumentException) {}
            libraryViewMode.collect { store.setLibraryViewMode(it.name) }
        }
        // Restore the persisted network browse view, then persist future changes
        viewModelScope.launch {
            val persisted = store.networkBrowseViewMode.first()
            try { _networkBrowseViewMode.value = LibraryViewMode.valueOf(persisted) } catch (_: IllegalArgumentException) {}
            _networkBrowseViewModeRestored.value = true
            _networkBrowseViewMode.collect { store.setNetworkBrowseViewMode(it.name) }
        }
    }

    private fun bindLibraryFeed(db: com.voxmachinaaudio.player.data.db.AppDatabase, coordinator: com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator, syncMgr: com.voxmachinaaudio.player.data.LibrarySyncManager) {
        // Single-read library collapse.
        //
        // ONE assembled list (availableSongs(): bounded pages, re-read on a songs change) drives
        // BOTH _allSongs and _filteredSongs.
        // ToSongParityTest proves RootKeyedRow.toSong() == SongListRow.toSong() for every
        // field on Song; the separate repo.allSongs() cursor (SongListRow, 25-col) is
        // therefore redundant and is removed here.
        //
        // _allSongs.value receives the UNFILTERED RootKeyedRow.toSong() mapping on every
        // emission — keeping allSongsUnfiltered immune to the hide filter.
        // _filteredSongs.value receives the same rows with the unreachable-root hide filter
        // applied, then mapped to Song — feeding libraryFeed (browse/shuffle/queue-build).
        //
        // Both _allSongs and _filteredSongs update together from one emission; this is
        // more consistent than independent updates (which could briefly show
        // _allSongs and _filteredSongs at different library generations). No consumer of
        // _allSongs or allSongsUnfiltered depends on the two flows updating independently
        // (allSongsUnfiltered is consumed for playlist resolution, queue-build identity
        // checks, and currentSong / currentPlayingAlbumAndArtist derives — all tolerate
        // atomic co-update with _filteredSongs).
        //
        // Dispatch: hierarchical authorities → treeAuthority + parentDocId prefix;
        //   opaque authorities (Samsung MyFiles etc.) → treeAuthority only.
        // Null treeAuthority/parentDocId → row stays visible (MediaStore-SD gap,
        //   known gap; see the AOSP primary+SD guard below).
        // _allSongs receives unfiltered mapping — the hide filter is ONLY applied to
        //   _filteredSongs. _allSongs / allSongsUnfiltered are immune to the hide filter.
        //
        // AOSP primary+SD guard: com.android.externalstorage.documents
        // is in HIERARCHICAL_DOCID_AUTHORITIES. The prefix dispatch means an SD root's
        // rows (parentDocId starts with "$sdRootDocId/") are hidden while primary storage
        // rows (parentDocId starts with "primary:") are NOT hidden — even though both
        // share the same authority. Authority-only hide is NOT applied to hierarchical
        // providers.
        val songDaoForFilter = db.songDao()
        val coordinatorRef = coordinator
        // The collector is startLibraryCollector (one writer, restartable after a
        // full-rescan rebuild window); the factory below is the one mapping, run afresh on every restart.
        startLibraryCollector(
            source = {
                kotlinx.coroutines.flow.combine(
                    songDaoForFilter.availableSongs(),
                    coordinatorRef.unreachableRoots,
                ) { rows, unreachableRoots ->
                    val allMapped = rows.map { it.toSong() }
                    val filtered = if (unreachableRoots.isEmpty()) {
                        // Fast path: no unreachable roots — all rows visible (fail-open).
                        allMapped
                    } else {
                        rows.filter { row ->
                            isRowAvailable(row, unreachableRoots)
                        }.map { it.toSong() }
                    }
                    Pair(allMapped, filtered)
                }
            },
            rebuilding = syncMgr.tableRebuilding,
            epoch = { syncMgr.tableRebuildEpoch },
        )
    }

    private fun observeControlLocks(eng: PlaybackEngine) {
        // Fidelity policy mirror lives in [reseatServiceMirrors] (selectedPolicyMirrorJob) —
        // service.selectedPolicy is the 4-value authoritative source.
        // The engine's 3-value fidelityPolicy is not mirrored here.

        // Prewarm lock + flip lock + heretical-preparing lock — disable policy changes during
        // prewarm OR big USB↔Heretical flip OR heretical session Preparing state (Law T4).
        // Formula (3-way): !isPrewarmActive && !flipInProgress && (hereticalState != Preparing).
        // The Preparing state is derived live from
        // hereticalControllerState so there is no latch to strand on exception paths.
        // Co-requisite (no spurious claim at cold start): policyChangeEnabled = !isPrewarmActive && !flipInProgress && (hereticalState != Preparing).
        viewModelScope.launch {
            val serviceRef = playbackService
            if (serviceRef != null) {
                combine(
                    eng.isPrewarmActive,
                    serviceRef.flipInProgress,
                    serviceRef.hereticalControllerState.map { it == HereticalControllerState.Preparing },
                ) { prewarm, flipping, preparing ->
                    !prewarm && !flipping && !preparing
                }.collect { enabled -> _policyChangeEnabled.value = enabled }
            } else {
                // Service not yet bound — unreachable in the shipped bind sequence (engine init
                // runs inside bindService, so playbackService is non-null before this coroutine
                // launches). Fall back to prewarm-only gating. The `preparing` and `flipInProgress`
                // terms are omitted because they require a non-null serviceRef; their absence is
                // safe here because the flip/prepare paths are only reachable after service bind.
                // No assert needed: the live combine block above is the guaranteed path.
                eng.isPrewarmActive.collect { active -> _policyChangeEnabled.value = !active }
            }
        }
        // Prewarm lock — disable queue reorder during prewarm window
        // Fork on policy. Under HERETICAL there is no prewarm concept;
        // reorder is enabled whenever a heretical session is active (or even idle — no prewarm
        // gate exists). The selectedPolicy flatMapLatest ensures the inner collector switches
        // to the correct source on flip.
        val serviceRef = playbackService
        if (serviceRef != null) {
            @OptIn(ExperimentalCoroutinesApi::class)
            viewModelScope.launch {
                serviceRef.selectedPolicy.flatMapLatest { policy ->
                    if (policy.isHeretical()) {
                        // Under HERETICAL/PENITENT: reorder always enabled (no prewarm).
                        kotlinx.coroutines.flow.flowOf(true)
                    } else {
                        eng.isPrewarmActive.map { active -> !active }
                    }
                }.collect { enabled -> _queueReorderEnabled.value = enabled }
            }
        } else {
            viewModelScope.launch {
                eng.isPrewarmActive.collect { active -> _queueReorderEnabled.value = !active }
            }
        }
        // Adoption gate — disable DSP mutation controls during session adoption window
        // (I-ADOPTION-GATED, arch.DSP.1 / diag.T1(b)). Mirrors the isPrewarmActive
        // pattern exactly. The signal is a genuine raise/clear span — see
        // [PlaybackEngine.sessionAdopting] KDoc for why isPrewarmActive cannot be reused.
        viewModelScope.launch {
            eng.sessionAdopting.collect { adopting -> _dspMutationEnabled.value = !adopting }
        }
    }

    private fun observeDeviceState(eng: PlaybackEngine) {
        // Device name — reactive to attach/detach, independent of session lifecycle
        viewModelScope.launch {
            eng.connectedDeviceName.collect { _deviceName.value = it }
        }

        // Forward held-vow state from engine to UI
        viewModelScope.launch {
            eng.vowHeld.collect { _vowHeld.value = it }
        }

        // One-shot when the conduit becomes genuinely
        // playable (scanned AND has profiles AND spec resolved). Edge-guarded against
        // StateFlow replay-to-new-collector by seeding wasReady from .value BEFORE collect.
        // 3-term predicate (profileCount>0 is the honesty conjunct);
        // deliberately ignores sessionState so it does NOT re-fire per track.
        viewModelScope.launch {
            fun CoordinatorSnapshot.isReady() =
                profileState == ProfileState.SCANNED && profileCount > 0 && specSummary != null
            var wasReady = eng.coordinatorSnapshot.value.isReady()
            eng.coordinatorSnapshot.collect { snap ->
                val ready = snap.isReady()
                if (ready && !wasReady) _dacReadyEvent.tryEmit(Unit)
                wasReady = ready
            }
        }
    }

    private fun observeTransport(service: PlaybackService, eng: PlaybackEngine) {
        // Position: framesEmitted at engine's emission cadence.
        // When pacing is null (session dead, recovery in flight), HOLD the
        // last known position — do not drop to 0. Prevents seekbar flicker
        // during the recovery gap (err19, disconnect/reconnect, phone call).
        // Frames are in OUTPUT domain (spec.sampleRateHz). Derived positionMs
        // uses the output rate for rate-independent time display.
        // Unified queue + position + duration collector (generation canon).
        //
        // Context: PlaybackDiagnostics publishes queue and pacing as separate fields
        // of the same StateFlow, updated by independent producers (coordinator for
        // queue, SLM for pacing). On T14 mid-track skip, queue advances ~10ms before
        // the pacing handshake zeros the session's state. Between these emissions,
        // UI can observe (new queue, stale pacing) — the flash.
        //
        // An edge-triggered URI-change reset closes only the first stale emission, and
        // leaves a residual race: a later non-queue-carrying emission (same uri) with
        // still-stale pacing would bypass the reset.
        //
        // So the coherence check is level-triggered, via a generation token. Bridge writes
        // session.currentTrackGeneration at every track-commit site; pacing snapshots
        // capture it; SLM propagates to PacingDiagnostics.trackGeneration. The UI
        // verifies `pacing.trackGeneration == queue.currentGeneration` on EVERY
        // emission. Coherent → trust; mismatch → pacing is stale, coerce position
        // to 0 and hold duration. Works for T14, drain-swap, cold-start uniformly.
        viewModelScope.launch {
            eng.playbackDiagnostics.collect { diag ->
                val currentQueue = diag.queue

                // 1. Queue snapshot — publish every emission; StateFlow dedupes equal values.
                // Guard: under HERETICAL, _queueSnapshot is owned by the synthesized-QueueManager
                // collector below. The engine emits null for diag.queue
                // under HERETICAL (no USB session → no QueueCommand.PublishSnapshot), so writing
                // it here would blank the carousel immediately after the HERETICAL branch sets it.
                //
                // The guard MUST be the flip-atomic predicate
                // `activePipeline !is HereticalPipeline`, NOT `_fidelityPolicy.value != HERETICAL`.
                // _fidelityPolicy is a separate StateFlow updated asynchronously by
                // selectedPolicyMirrorJob; _activePipeline flips synchronously inside the FSM's
                // flip mutex. Reading the lagging mirror would open a one-hop window where
                // activePipeline == HereticalPipeline (heretical writer live) yet
                // _fidelityPolicy.value != HERETICAL (this USB writer ALSO live) — a stray
                // engine emission in that window could write null and blank the carousel.
                // Both writers switch on the SAME edge (the pipeline identity), so they are
                // mutually exclusive at every instant: genuinely one writer, not two with a race.
                if (service.activePipeline.value !is
                        com.voxmachinaaudio.player.heretical.HereticalPipeline) {
                    _queueSnapshot.value = currentQueue
                }

                val rate = when (val render = diag.render) {
                    is RenderTruth.PcmRender -> render.outputSampleRateHz
                    is RenderTruth.DsdRender -> render.outputSampleRateHz
                    is RenderTruth.ModulatedDsdRender -> render.wire.outputSampleRateHz
                    else -> _lastKnownOutputRateHz.value
                }
                val target = diag.pacing?.trackDurationFrames  // §PS7
                val deployed = diag.pacing?.trackDeployedFrames

                // 2. Coherence check — the pacing values are from the same track
                //    epoch as the queue snapshot IFF their generation tokens match.
                val queueGen = currentQueue?.currentGeneration
                val pacingGen = diag.pacing?.trackGeneration
                val coherent = queueGen != null && pacingGen != null && pacingGen == queueGen

                if (!coherent) {
                    // 3. Stale pair — pacing lags queue (typical mid-T14 window).
                    //    Coerce position to 0; hold duration (stale target would lie).
                    _positionFrames.value = 0L
                    _positionMs.value = 0L
                } else {
                    // 4. Coherent — trust pacing.
                    if (deployed != null) {
                        _positionFrames.value = deployed
                        _positionMs.value = deployed * 1000L / rate
                    }
                    // §PS7: guard > 0 — during drain-swap commit window,
                    // currentTrackDurationFrames may briefly be 0 before the
                    // commit callback sets it. Hold previous duration.
                    if (target != null && target > 0) {
                        _targetFrames.value = target
                        _durationMs.value = target * 1000L / rate
                    }
                }
            }
        }

        // charter.§I.1: named isSessionActive, not isPlaying.
        //
        // Single switched flows off service.activePipeline, not per-flow `selectedPolicy.flatMapLatest` forks.
        // When the pipeline switches
        // (FSM sets _activePipeline.value), the inner collector re-subscribes automatically
        // Both pipelines expose TransportState via PlaybackController.controllerState.
        //
        // TransportState → isSessionActive: Playing or Paused → true; else false.
        // TransportState → isPaused: Paused → true; else false.
        //
        // USB: semantically equivalent in steady state, NOT byte-identical in the session-start
        // transient. The prior USB arm sourced isPaused directly from engine.sessionPaused (an
        // independent flow), so during session assembly — where SLM sets _sessionPaused=true
        // BEFORE _sessionActive=true — it briefly reported isPaused=true on a not-yet-active
        // session. EnginePlaybackController.controllerState combines both booleans, mapping
        // (active=false, paused=*) → Idle → isPaused=false. This is an IMPROVEMENT (a session
        // that has not begun streaming is not "paused"), but it is a changed emission sequence,
        // not the prior byte-for-byte transient. Steady-state (active=true) mapping is exact.
        @OptIn(ExperimentalCoroutinesApi::class)
        viewModelScope.launch {
            service.activePipeline.flatMapLatest { pipeline ->
                pipeline.controllerState.map { state ->
                    state == TransportState.Playing || state == TransportState.Paused
                }
            }.collect { _isSessionActive.value = it }
        }
        @OptIn(ExperimentalCoroutinesApi::class)
        viewModelScope.launch {
            service.activePipeline.flatMapLatest { pipeline ->
                pipeline.controllerState.map { state ->
                    state == TransportState.Paused
                }
            }.collect { _isPaused.value = it }
        }

        // Position/duration switch on activePipeline rather than a `selectedPolicy.flatMapLatest` fork.
        // Under HERETICAL: activePipeline is HereticalPipeline → mediaSyncState emits position/duration.
        // Under USB: activePipeline is EnginePlaybackController → mediaSyncState is engine.mediaSyncState.
        //   However engine.mediaSyncState may not carry precise pacing position under USB (the engine
        //   pacing collector via playbackDiagnostics is the authoritative USB position source).
        //   The engine path returns emptyFlow() here so the engine
        //   pacing collector remains the sole USB position source.
        //
        // The engine adapter's mediaSyncState IS engine.mediaSyncState, but we
        // still emit emptyFlow() for USB so that USB position
        // is sourced exclusively from playbackDiagnostics (avoiding double-write from both paths).
        @OptIn(ExperimentalCoroutinesApi::class)
        viewModelScope.launch {
            // Decide off pipeline TYPE, not _fidelityPolicy snapshot.
            // Reading _fidelityPolicy.value (a separate StateFlow) inside the lambda would create
            // a TOCTOU window where activePipeline could switch before _fidelityPolicy
            // caught up, causing stale/wrong emissions during the flip. Switching on
            // `pipeline is HereticalPipeline` is atomic with the activePipeline switch —
            // both the outer source and the guard change in the same emission.
            service.activePipeline.flatMapLatest { pipeline ->
                if (pipeline is com.voxmachinaaudio.player.heretical.HereticalPipeline) {
                    pipeline.mediaSyncState
                } else {
                    // USB: engine pacing collector (playbackDiagnostics) owns position. No-emit here.
                    kotlinx.coroutines.flow.emptyFlow()
                }
            }.collect { state ->
                // Under HERETICAL: update position and duration from mediaSyncState.
                if (state.positionMs >= 0L) {
                    _positionMs.value = state.positionMs
                    val rate = _lastKnownOutputRateHz.value
                    if (rate > 0) _positionFrames.value = state.positionMs * rate / 1000L
                }
                if (state.durationMs > 0L) {
                    _durationMs.value = state.durationMs
                    val rate = _lastKnownOutputRateHz.value
                    if (rate > 0) _targetFrames.value = state.durationMs * rate / 1000L
                }
            }
        }

        // Two writers to _queueSnapshot exist (engine diagnostics collector above, this
        // heretical collector). They are mutually exclusive on a SINGLE edge:
        //   - Engine collector (above): writes only when activePipeline !is HereticalPipeline.
        //   - This collector: subscribes to the service's published heretical queue view (live only when
        //     activePipeline IS HereticalPipeline) and writes it.
        //   Both guards are the flip-atomic pipeline identity, so exactly one writer is live
        //   at any instant.
        //   Under USB: emptyFlow() here — engine diagnostics collector is the sole source.
        //   USB behaviour byte-identical.
        //
        // When activePipeline switches, the inner subscriber re-subscribes
        // automatically; the previous emission is cancelled before the new pipeline emits.
        //
        // Same type-based switch as the position/duration collector above.
        @OptIn(ExperimentalCoroutinesApi::class)
        viewModelScope.launch {
            service.activePipeline.flatMapLatest { pipeline ->
                if (pipeline is com.voxmachinaaudio.player.heretical.HereticalPipeline) {
                    service.hereticalQueueView
                } else {
                    // USB: engine playbackDiagnostics collector owns _queueSnapshot.
                    kotlinx.coroutines.flow.emptyFlow()
                }
            }.collect { view ->
                // Null only while the path is changing hands; the last queue shown stands.
                if (view != null) _queueSnapshot.value = view
            }
        }

        // hasCoherenceGateZero mirror: mirrors service.activePipeline identity — the SAME flip-atomic source the position
        // collector above switches on — into _hasCoherenceGateZero, so ElegantSlider's seek-
        // anchor release clause can gate its USB-only `progress < 0.005f` escape term without
        // reading a lagging mirror (pipelineDiag/selectedPolicy) or a diagnostics surface.
        // Seeded synchronously (not just via the collector) so the value is correct before
        // the first emission lands.
        _hasCoherenceGateZero.value = service.activePipeline.value !is
            com.voxmachinaaudio.player.heretical.HereticalPipeline
        viewModelScope.launch {
            service.activePipeline.map { pipeline ->
                pipeline !is com.voxmachinaaudio.player.heretical.HereticalPipeline
            }.collect { _hasCoherenceGateZero.value = it }
        }
    }


    fun populateBitPerfect() {
        viewModelScope.launch {
            bitPerfectScanner?.scan(_allSongs.value)
        }
    }

    fun clearBitPerfect() {
        bitPerfectScanner?.clear()
    }

    fun createPlaylist(name: String) {
        viewModelScope.launch { playlistRepository?.createPlaylist(name) }
    }

    fun deletePlaylist(id: String) {
        viewModelScope.launch { playlistRepository?.deletePlaylist(id) }
    }

    /**
     * Stores the listener's order of the manual playlists' cards: [orderedIds] are
     * playlist ids as the group was left. One repository edit, run in [viewModelScope] and awaited, as
     * [reorderRootedPlaylists]; the repository's typed answer, and an unbound repository is [ShelfOrderResult.Failed].
     */
    suspend fun reorderManualPlaylists(orderedIds: List<String>): ShelfOrderResult {
        val repo = playlistRepository ?: return ShelfOrderResult.Failed
        return viewModelScope.async { repo.reorderPlaylists(orderedIds) }.await()
    }

    /**
     * @deprecated Use [addSongsToPlaylistWithDedupePrompt] instead.
     * Direct callers bypass the add-time dedupe prompt
     * and silently land duplicates into the playlist, which `library.L1`
     * forbids without explicit user consent.
     *
     * Retained ONLY for `importPlaylist`-adjacent code paths and as the
     * back-end the new gated function calls when the user picks
     * [DedupePromptDecision.AddAllAnyway].
     */
    fun addSongsToPlaylist(playlistId: String, songIds: List<Long>) {
        viewModelScope.launch { playlistRepository?.addSongs(playlistId, songIds) }
    }

    /**
     * @deprecated Use [createPlaylistAndAddSongsWithDedupePrompt] instead —
     * a brand-new playlist can still be born with duplicates if the source
     * selection contains multiple members of the same logical group
     * (intra-batch overlap fires the prompt regardless
     * of target playlist emptiness).
     */
    fun createPlaylistAndAddSongs(name: String, songIds: List<Long>) {
        viewModelScope.launch {
            playlistRepository?.createPlaylist(name)
            // After create, find the new playlist by name to get its ID.
            // Safe: createPlaylist rejects duplicates, so name is unique at this point.
            val created = playlistRepository?.playlists?.first()?.find { it.name == name }
            if (created != null) {
                playlistRepository?.addSongs(created.id, songIds)
            }
        }
    }


    /**
     * Three-action user decision surfaced by the add-time dedup prompt
     * dialog. Default is [Cancel]
     * — no silent skip.
     */
    enum class DedupePromptDecision { SkipDuplicates, AddAllAnyway, Cancel }

    /**
     * Origin of an overlap, surfaced to the prompt UI for copy selection.
     *
     *  - [IntraBatch]: two songs in the candidate batch share a logical
     *    group with each other (the user selected duplicates).
     *  - [ExistingEntry]: a candidate songId shares a logical group with a
     *    song already persisted in the target playlist.
     *
     * Both can fire on the same prompt — the dialog shows the union.
     */
    enum class DedupOverlapKind { IntraBatch, ExistingEntry }

    /**
     * Payload surfaced to the add-time prompt dialog so the UI can render
     * the duplicate set and the appropriate prompt copy.
     *
     * @param playlistName  Name of the target playlist (for the
     *                      [ExistingEntry] copy template). Empty when the
     *                      target is a not-yet-created playlist.
     * @param duplicateIds  Songs in [songIds] that the resolver flagged as
     *                      sharing a logical group either with another
     *                      candidate or with an already-persisted entry.
     *                      The "Skip Duplicates" action will keep ONE
     *                      canonical per logical group from this set and
     *                      drop the rest.
     * @param uniqueIds     The songIds from the original batch that are
     *                      NOT in [duplicateIds] — always-add set.
     * @param overlapKinds  Origins of the overlap (intra-batch and/or
     *                      existing-entry).
     */
    data class DedupePromptPayload(
        val playlistName: String,
        val duplicateIds: List<Long>,
        val uniqueIds: List<Long>,
        val overlapKinds: Set<DedupOverlapKind>,
    )

    /**
     * Add-time dedup prompt — covers BOTH existing-entry overlap AND intra-
     * batch overlap.
     *
     * Behavior:
     *  - Resolves logical-group membership for every candidate songId AND
     *    every already-persisted resolved-entry songId in the target
     *    playlist.
     *  - **Existing-entry overlap (a):** any candidate sharing a logical
     *    group with any persisted entry.
     *  - **Intra-batch overlap (b):** any two candidates sharing a logical
     *    group with each other.
     *  - If neither fires → calls [PlaylistRepository.addSongs] directly,
     *    no prompt.
     *  - If either fires → invokes [onPromptRequired] with a
     *    [DedupePromptPayload]. The UI surfaces the dialog; the dialog's
     *    [DedupePromptDecision] is fed back via [onDecision]:
     *     - [DedupePromptDecision.SkipDuplicates]: persist `uniqueIds`
     *       PLUS one canonical per duplicate logical-group (chosen by the
     *       same canonical-copy comparator as Library view).
     *     - [DedupePromptDecision.AddAllAnyway]: persist all original
     *       songIds verbatim (the user has explicitly consented per
     *       `library.L1` (a)).
     *     - [DedupePromptDecision.Cancel]: no-op.
     */
    fun addSongsToPlaylistWithDedupePrompt(
        playlistId: String,
        songIds: List<Long>,
        onPromptRequired: (DedupePromptPayload, onDecision: (DedupePromptDecision) -> Unit) -> Unit,
    ) {
        if (songIds.isEmpty()) return
        viewModelScope.launch {
            val repo = playlistRepository ?: return@launch
            val targetPlaylist = repo.playlists.first().find { it.id == playlistId }
            val existingResolvedIds: Set<Long> =
                targetPlaylist?.entries
                    ?.filterIsInstance<com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry.Resolved>()
                    ?.map { it.songId }?.toSet() ?: emptySet()
            val payload = computeDedupePayload(
                playlistName = targetPlaylist?.name ?: "",
                songIds = songIds,
                existingResolvedIds = existingResolvedIds,
            )
            if (payload == null) {
                // No overlap — proceed silently.
                repo.addSongs(playlistId, songIds)
                return@launch
            }
            // Surface prompt; the UI decides.
            onPromptRequired(payload) { decision ->
                viewModelScope.launch {
                    // Cancel: no-op.
                    idsFor(decision, payload, songIds, existingResolvedIds)?.let { repo.addSongs(playlistId, it) }
                }
            }
        }
    }

    /**
     * Companion to [addSongsToPlaylistWithDedupePrompt] for the
     * "Create-and-add" flow. The intra-batch check still applies even when
     * the target playlist does not yet exist.
     */
    fun createPlaylistAndAddSongsWithDedupePrompt(
        name: String,
        songIds: List<Long>,
        onPromptRequired: (DedupePromptPayload, onDecision: (DedupePromptDecision) -> Unit) -> Unit,
    ) {
        if (songIds.isEmpty()) return
        viewModelScope.launch {
            val repo = playlistRepository ?: return@launch
            // Empty existing-resolved set — only intra-batch overlap can fire here.
            val payload = computeDedupePayload(
                playlistName = name,
                songIds = songIds,
                existingResolvedIds = emptySet(),
            )
            if (payload == null) {
                // No overlap → create + add as a unit, no prompt fires.
                repo.createPlaylist(name)
                val created = repo.playlists.first().find { it.name == name } ?: return@launch
                repo.addSongs(created.id, songIds)
                return@launch
            }
            // Overlap → defer playlist creation until the user commits to an
            // add. Creating-then-cancel would leave an empty user-authored
            // playlist behind — a `library.L1` violation (engine-authored
            // playlist state from a user-cancelled action).
            onPromptRequired(payload) { decision ->
                viewModelScope.launch {
                    if (decision == DedupePromptDecision.Cancel) return@launch
                    repo.createPlaylist(name)
                    val created = repo.playlists.first().find { it.name == name } ?: return@launch
                    // New empty playlist: existingResolvedIds is empty by construction, so Skip collapses to
                    // the intra-batch canonical-per-group case.
                    idsFor(decision, payload, songIds, emptySet())?.let { repo.addSongs(created.id, it) }
                }
            }
        }
    }

    /**
     * Keep a copy as a playlist: freezes the members [memberIds] of a
     * Rooted Scroll into a NEW manual playlist named [name], through `PlaylistRepository.importPlaylist`
     * alone, after the dedupe prompt when logical duplicates are present (`library.L1` (a)). With no overlap
     * the write goes straight to `importPlaylist`; with overlap [onPromptRequired] is handed the payload and a
     * decision callback (Cancel writes nothing and reports nothing). [onResult] receives the RETURNED
     * playlist (its id and the name it finally carries: `importPlaylist` may add " (2)"), or null when the
     * repository is unbound or the write failed: never silence.
     */
    fun keepRootedScroll(
        name: String,
        memberIds: List<Long>,
        onPromptRequired: (DedupePromptPayload, onDecision: (DedupePromptDecision) -> Unit) -> Unit,
        onResult: (com.voxmachinaaudio.player.data.PlaylistRepository.Playlist?) -> Unit,
    ) {
        val repo = playlistRepository
        if (repo == null || memberIds.isEmpty()) {
            onResult(null)
            return
        }
        fun write(ids: List<Long>) {
            viewModelScope.launch {
                val written = try {
                    repo.importPlaylist(
                        name,
                        ids.map { com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry.Resolved(it) },
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.e("PlaybackViewModel", "Keep as a playlist failed: ${e.message}")
                    null
                }
                onResult(written)
            }
        }
        val payload = computeDedupePayload(playlistName = "", songIds = memberIds, existingResolvedIds = emptySet())
        if (payload == null) {
            write(memberIds)
            return
        }
        onPromptRequired(payload) { decision ->
            idsFor(decision, payload, memberIds, emptySet())?.let { write(it) } // Cancel writes nothing
        }
    }

    /**
     * THE one rule that turns a [DedupePromptDecision] into the ids to write, for the three flows that ask
     * the prompt ([addSongsToPlaylistWithDedupePrompt], [createPlaylistAndAddSongsWithDedupePrompt],
     * [keepRootedScroll]): [DedupePromptDecision.AddAllAnyway] sends [ids] verbatim;
     * [DedupePromptDecision.SkipDuplicates] sends the unique ids plus one canonical per duplicate group
     * ([skipDupesCanonicals], against [existingResolvedIds]) back in dispatch order ([inDispatchOrder]);
     * [DedupePromptDecision.Cancel] sends null (write nothing). Pure over current state, like
     * [computeDedupePayload].
     */
    @VisibleForTesting
    internal fun idsFor(
        decision: DedupePromptDecision,
        payload: DedupePromptPayload,
        ids: List<Long>,
        existingResolvedIds: Set<Long>,
    ): List<Long>? = when (decision) {
        DedupePromptDecision.AddAllAnyway -> ids
        DedupePromptDecision.SkipDuplicates ->
            inDispatchOrder(payload.uniqueIds + skipDupesCanonicals(payload.duplicateIds, existingResolvedIds), ids)
        DedupePromptDecision.Cancel -> null
    }

    /**
     * Pure overlap detection. Returns null when there is no overlap;
     * otherwise returns the prompt payload split into (duplicate × unique)
     * with origin tags.
     *
     * Visible-internal so the test fixture can exercise the detection
     * without spinning a full ViewModel.
     */
    internal fun computeDedupePayload(
        playlistName: String,
        songIds: List<Long>,
        existingResolvedIds: Set<Long>,
    ): DedupePromptPayload? {
        val raw = com.voxmachinaaudio.player.data.dedup.DedupePromptDetector.detect(
            playlistName = playlistName,
            songIds = songIds,
            existingResolvedIds = existingResolvedIds,
            memberships = _logicalMemberships.value,
        ) ?: return null
        return DedupePromptPayload(
            playlistName = raw.playlistName,
            duplicateIds = raw.duplicateIds,
            uniqueIds = raw.uniqueIds,
            overlapKinds = raw.overlapKinds.mapTo(HashSet()) { kind ->
                when (kind) {
                    com.voxmachinaaudio.player.data.dedup.DedupePromptDetector.OverlapKind.IntraBatch ->
                        DedupOverlapKind.IntraBatch
                    com.voxmachinaaudio.player.data.dedup.DedupePromptDetector.OverlapKind.ExistingEntry ->
                        DedupOverlapKind.ExistingEntry
                }
            },
        )
    }

    /**
     * Pick canonicals to keep for the [DedupePromptDecision.SkipDuplicates]
     * branch. Delegates to the pure
     * [com.voxmachinaaudio.player.data.dedup.SkipDuplicatesPicker.pickCanonicalsToKeep]
     * helper so the algorithm is JVM-unit-testable in isolation. See the
     * helper's KDoc for semantics — including the
     * existing-group-dropped-entirely invariant.
     */
    private fun skipDupesCanonicals(
        duplicateIds: List<Long>,
        existingResolvedIds: Set<Long>,
    ): List<Long> {
        if (duplicateIds.isEmpty()) return emptyList()
        val repo = musicRepository ?: return duplicateIds // fail-safe: don't lose songs
        return com.voxmachinaaudio.player.data.dedup.SkipDuplicatesPicker.pickCanonicalsToKeep(
            duplicateIds = duplicateIds,
            existingResolvedIds = existingResolvedIds,
            memberships = _logicalMemberships.value,
            songsById = _allSongs.value.associateBy { it.id },
            comparator = repo.canonicalComparator(_canonicalPreference.value),
        )
    }

    /**
     * Reorders the Skip-Duplicates keep-set (unique ids
     * plus chosen canonicals — same membership, `uniqueIds + skipDupesCanonicals(..)`)
     * back into dispatch order: the order the caller's [songIds] arrived in, by each kept id's
     * *first* appearance.
     *
     * A plain `uniqueIds + canonicals` concatenation would append kept canonicals after all
     * uniques, scrambling a 10-track album with track 5 already present into
     * `1,2,3,4,6,7,8,9,10,5`. [SkipDuplicatesPicker.pickCanonicalsToKeep] chooses a canonical by
     * a *quality* comparator, not first-appearance, so a plain `songIds.filter { it in keepSet }`
     * would be membership-unsafe on a repeated-id batch (could drop/duplicate). A stable sort by
     * first-appearance index preserves [keep]'s exact multiplicity — only order changes.
     */
    @VisibleForTesting
    internal fun inDispatchOrder(keep: List<Long>, songIds: List<Long>): List<Long> {
        val firstIndex = HashMap<Long, Int>(songIds.size)
        songIds.forEachIndexed { i, id -> firstIndex.putIfAbsent(id, i) }
        return keep.sortedBy { firstIndex[it] ?: Int.MAX_VALUE }
    }


    /**
     * Preview entry for one logical group of duplicates within a playlist.
     * Surfaced to the per-playlist cleanup dialog so the user sees exactly
     * what will be removed before tapping Apply.
     *
     * @param canonicalSongId  songId that will be KEPT (one per group).
     * @param removeIds        non-canonical resolved entries that will be
     *                         removed when the user taps Apply.
     */
    data class CleanupPreviewEntry(
        val logicalSongId: Long,
        val canonicalSongId: Long,
        val removeIds: List<Long>,
    )

    /**
     * Compute the per-playlist Clean Up Duplicates preview: the cross-copy logical groups (two or
     * more distinct resolved songIds of one logical song) and the same-song repeats (one songId
     * present more than once). Composition lives in
     * [com.voxmachinaaudio.player.data.dedup.CleanupPreviewComposer]; this reads current state
     * and hands it over. An empty [CleanupPreview] is a value; an unknown playlist yields one. Returns
     * `null` when reading the store fails (logged): the caller closes the dialog and never reports
     * "no duplicates" on a failed read. Cancellation is rethrown.
     *
     * **Canonical scope:** the group `canonical` is
     * **playlist-scoped** — selected from the songIds actually present in the target playlist. It may
     * diverge from the library-scoped canonical when `user_dedup_overrides[fp(group)]` points at a
     * songId never added to this playlist. This is doctrinally correct under `library.L1`: the
     * engine cannot add the library canonical to the playlist without explicit user consent.
     */
    suspend fun computeCleanupPreview(playlistId: String): CleanupPreview? {
        val empty = CleanupPreview(groups = emptyList(), repeats = emptyList(), removedEntryCount = 0)
        val repo = playlistRepository ?: return empty
        return try {
            val playlist = repo.playlists.first().find { it.id == playlistId } ?: return empty
            CleanupPreviewComposer.compose(
                entries = playlist.entries,
                memberships = _logicalMemberships.value,
                songsById = _allSongs.value.associateBy { it.id },
                overrides = _logicalOverrides.value,
                comparator = musicRepository?.canonicalComparator(_canonicalPreference.value),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("PlaybackViewModel", "Clean Up Duplicates preview failed: ${e.message}")
            null
        }
    }

    /**
     * Apply a previously-previewed cleanup to [playlistId] with exactly one repository write
     * ([com.voxmachinaaudio.player.data.PlaylistRepository.cullDuplicates]): every group
     * non-canonical songId is dropped, and every repeated songId keeps its first copy. Ghosts are
     * untouched. Nothing is shown on any outcome (the dialog is already closed); a failed write is
     * logged by the repository and never escapes. Both lists empty means no call.
     *
     * Lawful under `library.L1` (a) — preview-then-Apply flow with explicit user consent.
     *
     * **Preview-vs-state staleness:** the preview is a snapshot taken when the dialog opens, and Apply
     * replays its songIds. This is safe because `CleanupDuplicatesDialog` is a modal Material3
     * `AlertDialog` that blocks every in-app mutation of the playlist, `importPlaylist` only ever
     * creates a new playlist, and Vox has no cross-device or background playlist writer. If any of
     * those premises changes, Apply must re-compute the preview or reject divergence.
     */
    fun applyCleanupDuplicates(playlistId: String, preview: CleanupPreview) {
        val repo = playlistRepository ?: return
        val dropSongIds = preview.dropSongIds
        val collapseSongIds = preview.collapseSongIds
        if (dropSongIds.isEmpty() && collapseSongIds.isEmpty()) return
        viewModelScope.launch {
            repo.cullDuplicates(playlistId, dropSongIds, collapseSongIds)
        }
    }

    fun removeSongFromPlaylist(playlistId: String, songId: Long) {
        viewModelScope.launch { playlistRepository?.removeSong(playlistId, songId) }
    }

    /**
     * Occurrence-scoped swipe-remove. Removes the single
     * resolved-track entry at [resolvedIdx], NOT all occurrences of its songId (contrast
     * [removeSongFromPlaylist]/[PlaylistRepository.removeSong]). So swiping one visible
     * duplicate row removes just that row. A negative index (unresolvable row) is a no-op.
     */
    fun removeResolvedFromPlaylist(playlistId: String, resolvedIdx: Int, expectedSongId: Long) {
        if (resolvedIdx < 0) return
        viewModelScope.launch { playlistRepository?.removeResolvedAtomic(playlistId, resolvedIdx, expectedSongId) }
    }

    /**
     * Bulk-remove path from
     * `PlaylistSelectionHeader`. songId-scoped per [PlaylistRepository.removeSongs]
     * KDoc; same songId position-duplicates are removed together.
     */
    fun removeSongsFromPlaylist(playlistId: String, songIds: List<Long>) {
        if (songIds.isEmpty()) return
        viewModelScope.launch { playlistRepository?.removeSongs(playlistId, songIds) }
    }

    /**
     * Drag-to-reorder commit path. [fromResolvedIdx]
     * and [toResolvedIdx] are indices into the resolved-track sublist (counting only
     * `PlaylistEntry.Resolved`, not Ghosts). The translation from LazyColumn-item
     * index to resolved-track index lives at the UI layer (`trackIndexFromListItemIndex`);
     * this VM method assumes its inputs are already in resolved-list space.
     *
     * Routes through
     * [PlaylistRepository.moveResolvedAtomic] which collapses read+compute+write
     * into a single DataStore `edit` block. A split-touch pattern
     * (`playlists.first()` outside the edit block, then `reorderEntries` inside)
     * would produce a read-modify-write race on rapid sequential calls (fast drag of
     * a track many positions): concurrently-launched coroutines all collected the
     * same stale Flow snapshot before any wrote, each computed a move against
     * that stale baseline, the writes serialized through the mutex but every
     * computation was against the wrong state, and the final persisted order
     * jumbled the intermediate tracks. The atomic variant eliminates the race
     * by mutex-holding the read alongside the write.
     */
    fun moveTrackInPlaylist(playlistId: String, fromResolvedIdx: Int, toResolvedIdx: Int) {
        if (fromResolvedIdx == toResolvedIdx) return
        val repo = playlistRepository ?: return
        viewModelScope.launch {
            repo.moveResolvedAtomic(playlistId, fromResolvedIdx, toResolvedIdx)
        }
    }

    fun renamePlaylist(playlistId: String, newName: String) {
        viewModelScope.launch { playlistRepository?.renamePlaylist(playlistId, newName) }
    }

    fun removeAllGhosts(playlistId: String, deletedSongIds: Set<Long> = emptySet()) {
        viewModelScope.launch { playlistRepository?.removeAllGhosts(playlistId, deletedSongIds) }
    }

    /**
     * Removes the one Ghost at [index] of the playlist's FULL entry list, only while it is still
     * equal to [expected] — the STORED Ghost with its raw nullable fields, never one rebuilt from a
     * display projection. Fire-and-forget like its siblings,
     * but the refusal is carried back: a stale index or a changed entry refuses at the repository,
     * which writes nothing, and an unbound repository removes nothing either. In both cases
     * [onRefused] is invoked once, on the main thread (`viewModelScope`'s dispatcher), so the swiped
     * row that already collapsed is restored instead of reporting a removal that did not happen.
     * It is never invoked when the Ghost was removed.
     */
    fun removeGhostAt(
        playlistId: String,
        index: Int,
        expected: com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry.Ghost,
        onRefused: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val removed = playlistRepository?.removeGhostAt(playlistId, index, expected) ?: false
            if (!removed) onRefused()
        }
    }


    /**
     * The export gate: the manual playlists have been
     * read, the scrolls have been read OR the scroll store is declared unreadable, and the library can be
     * vouched for. Shared by [exportPlaylists] and the Playlists tab's prune.
     */
    fun exportGateOpen(): Boolean = RootedExport.gateOpen(
        manualLoaded = _manualPlaylistsLoaded.value,
        rootedLoaded = rootedScrollsLoaded.value,
        rootedUnreadable = _rootedScrollsUnreadable.value,
        librarySongsReady = _librarySongsReady.value,
    )

    /** What an export may write right now: [RootedExport.exportable] over this view model's own state. */
    private fun exportablePlaylists(): List<com.voxmachinaaudio.player.data.PlaylistRepository.Playlist> =
        RootedExport.exportable(_manualPlaylists.value, rootedScrolls.value, _rootedScrollsUnreadable.value)

    /**
     * Exports the playlists [ids] (manual, and folder playlists that have members) as `.m3u8` files into the folder the listener picked
     * ([treeUri], an `OpenDocumentTree` result). Single-flight is claimed HERE, synchronously on the
     * calling thread, before the launch: a call while a transfer is Working or an
     * undismissed summary is pending is refused and changes nothing. The run happens on
     * `Dispatchers.IO`; progress feeds [transferState]; the result — or the typed reason
     * there is none — lands in [transferState] as `Done`.
     *
     * **The facade takes the TREE uri** and performs the edge conversion
     * ([M3uEdges.parentDocumentUriFor], the folder's display-name query, [M3uEdges.m3u8Mime])
     * inside its IO job: the folder-name query is blocking provider I/O and must not run on the
     * main thread. The name is queried on the converted parent document URI — a bare tree URI is
     * not a document URI a provider answers a query on.
     *
     * The export input is [exportablePlaylists] filtered by [ids],
     * in list order: the manual playlists, then the folder playlists in Members at the moment of writing. M in "N of M" is
     * the count of [ids] still present at launch; the summary carries how many were not.
     * `NOT_READY` (a typed `Done`, never silence): the service is not bound (`appContext`,
     * `songDao` or `playlistRepository` still null), [exportGateOpen] is false (the manual playlists or the folder playlists unread, before
     * the repository has spoken every id would read as vanished), or the library is not ready
     * ([libraryReadyForTransfer]: a full rescan's rebuild window is open, so the table the export
     * resolves tracks against is empty or partial and would write real tracks as removed). The library
     * check is made at launch and again, through [gatedLibraryRows], at the moment the rows are read.
     */
    fun exportPlaylists(treeUri: android.net.Uri, ids: List<String>) {
        val ctx = appContext
        val dao = songDao
        val repo = playlistRepository
        if (ctx == null || dao == null || repo == null || !exportGateOpen() || !libraryReadyForTransfer()) {
            transferMachine.tryReport(
                TransferSummary.Export(PlaylistTransfer.ExportOutcome.Refused(PlaylistTransfer.ExportRefusal.NOT_READY), vanished = 0),
            )
            return
        }
        val requested = ids.distinct()
        val wanted = requested.toHashSet()
        // The export input at WRITE time: the manual playlists plus every scroll in Members NOW, so a
        // selected scroll that has left Members (a rescan, an emptied folder) is not found here and counts
        // as vanished, never written as an empty file.
        val playlists = exportablePlaylists().filter { it.id in wanted }
        val vanished = requested.size - playlists.size
        launchTransfer(TransferKind.EXPORT, playlists.size) {
            val resolver = ctx.contentResolver
            val parent = M3uEdges.parentDocumentUriFor(treeUri)
            val folderName = parent?.let { M3uEdges.queryDisplayName(resolver, it) }
            val outcome = PlaylistTransfer(gatedLibraryRows(dao)).export(
                documents = SafDocumentWritePort(resolver),
                listChildren = { folder -> SafChildLister.list(resolver, folder) },
                parentDocumentUri = parent,
                folderName = folderName,
                playlists = playlists,
                mime = M3uEdges.m3u8Mime(),
                onProgress = { done, total -> transferMachine.progress(done, total) },
            )
            TransferSummary.Export(outcome, vanished)
        }
    }

    /**
     * Imports each of [uris] (an `OpenMultipleDocuments` result) as a NEW playlist, one file at a
     * time; one failure never aborts the others. Same single-flight, IO dispatch, progress and
     * `Done` contract as [exportPlaylists]. An empty [uris] is a silent no-op (a cancelled picker).
     * The write is `PlaylistRepository.importPlaylist` alone (`library.L1`), captured as a local
     * because the field is a `var`; each file reads through its own
     * [M3uEdges.ContentResolverImportSource]. Not ready: every file reports
     * `ImportFailure.NOT_READY` under a typed `Done`; "not ready" includes a library that is not ready
     * ([libraryReadyForTransfer]: inside a full rescan's rebuild window the table the import resolves
     * entries against is empty or partial, and the playlist would be persisted with false Ghosts). The
     * check is made at launch and again, through [gatedLibraryRows], at the moment the rows are read.
     */
    fun importPlaylists(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        val ctx = appContext
        val dao = songDao
        val repo = playlistRepository
        if (ctx == null || dao == null || repo == null || !libraryReadyForTransfer()) {
            transferMachine.tryReport(
                TransferSummary.Import(uris.map { PlaylistTransfer.ImportOutcome.Failed(null, PlaylistTransfer.ImportFailure.NOT_READY) }),
            )
            return
        }
        launchTransfer(TransferKind.IMPORT, uris.size) {
            val resolver = ctx.contentResolver
            val outcomes = PlaylistTransfer(gatedLibraryRows(dao)).import(
                sources = uris.map { M3uEdges.ContentResolverImportSource(resolver, it) },
                createPlaylist = { name, entries -> repo.importPlaylist(name, entries) },
                onProgress = { done, total -> transferMachine.progress(done, total) },
            )
            TransferSummary.Import(outcomes)
        }
    }

    /**
     * The system picker could not be opened (`ActivityNotFoundException`): publishes a `Done`
     * [TransferSummary.PickerUnavailable] for [kind] — only from `Idle`; from `Working` or `Done`
     * it changes nothing.
     */
    fun reportPickerUnavailable(kind: TransferKind) {
        transferMachine.tryReport(TransferSummary.PickerUnavailable(kind))
    }

    /** The listener has read the summary: `Done` -> `Idle`. Ignored from any other state. */
    fun dismissTransferSummary() {
        transferMachine.dismiss()
    }

    /**
     * Claims single-flight for a run of [total] items and launches [run] on `Dispatchers.IO`.
     * Refused (nothing launched, state unchanged) unless the machine is `Idle`. The run never leaves
     * [transferState] `Working`: its summary lands as `Done`; a cancellation
     * resets to `Idle` and rethrows; any other Throwable — including an `Error`, a throw from the
     * progress callback or from the caller's own code — lands as
     * [TransferSummary.StoppedUnexpectedly], carrying how many items had finished.
     * (The reset is in the cancellation arm, not a `finally`: after `Done` is published a `finally`
     * could clobber the NEXT run's `Working`.)
     */
    private fun launchTransfer(kind: TransferKind, total: Int, run: suspend () -> TransferSummary) {
        if (!transferMachine.tryStart(total)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                transferMachine.finish(run())
            } catch (e: kotlinx.coroutines.CancellationException) {
                transferMachine.abandon()
                throw e
            } catch (t: Throwable) {
                val working = transferMachine.state.value as? TransferState.Working
                transferMachine.finish(
                    TransferSummary.StoppedUnexpectedly(kind, working?.done ?: 0, working?.total ?: total),
                )
            }
        }
    }

    /**
     * Dispatch funnel — Bit-Perfect override variant. The non-suspend public
     * wrapper launches a [viewModelScope] coroutine; the resolved body retains
     * the BIT_PERFECT policy override + saved-policy snapshot (restored on the
     * paired [startQueuePlaybackResolved] entry) and dispatches the caller's
     * track list verbatim. Dead URIs surface as engine error cards via the
     * standard `_errors` pipeline.
     */
    fun startBitPerfectPlayback(
        tracks: List<com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest>,
        startIndex: Int = 0,
    ) {
        cancelPendingNetworkTap()
        viewModelScope.launch { startBitPerfectPlaybackResolved(tracks, startIndex) }
    }

    /** Internal — invoked from the public wrapper's [viewModelScope.launch]. */
    private suspend fun startBitPerfectPlaybackResolved(
        tracks: List<com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest>,
        startIndex: Int,
    ) {
        // Save user's current policy before overriding — restored by startQueuePlayback().
        _policyBeforeBitPerfectOverride = _fidelityPolicy.value
        engine?.setFidelityPolicy(FidelityPolicy.BIT_PERFECT)
        engine?.startQueuePlayback(tracks, startIndex)
    }

    // hasDacConnected is now reactive via hasDacConnectedFlow


    // Play/pause route through the service's forked surface
    // (requestPlay / requestPause) so the HERETICAL path never reaches engine.requestPlay /
    // engine.requestPause, which chain into PlaybackCoordinator.computeIsStartLawful and
    // require DEVICE_ATTACHED_PERMITTED. The service already owns the outputOwner branch.
    fun play() { cancelPendingNetworkTap(); playbackService?.requestPlay() ?: engine?.requestPlay() }
    fun pause() { cancelPendingNetworkTap(); playbackService?.requestPause() ?: engine?.requestPause() }
    fun togglePlayPause() {
        if (_isSessionActive.value && !_isPaused.value) pause() else play()
    }

    // Sleep timer facade. Source of truth: PlaybackService (FGS-lifetime). This ViewModel exposes a facade
    // that forwards calls and mirrors the service's StateFlow via a viewModelScope collector.
    // Timer survives Activity destruction (back-press, swipe-dismiss from Recents,
    // configuration change) and tab navigation. Timer does NOT survive process death
    // (rare under FGS_TYPE_MEDIA_PLAYBACK; explicitly out of scope).

    private val _sleepTimerState = MutableStateFlow<SleepTimerState>(SleepTimerState.Idle)

    /**
     * Current sleep timer state mirrored from [PlaybackService.sleepTimerState].
     * Collect in UI to drive countdown display and menu label.
     *
     * Source of truth is [PlaybackService]; this property is the facade mirror.
     * Timer survives Activity destruction and tab navigation; does NOT survive process death.
     * See [SleepTimerState] KDoc for the full lifecycle + clock-skew contract.
     */
    val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()

    /** Forwards to [PlaybackService.setSleepTimer]. No-op if service not yet bound. */
    fun setSleepTimer(minutes: Int) { playbackService?.setSleepTimer(minutes) }

    /** Forwards to [PlaybackService.extendSleepTimer]. No-op if service not yet bound. */
    fun extendSleepTimer(addMinutes: Int) { playbackService?.extendSleepTimer(addMinutes) }

    /** Forwards to [PlaybackService.cancelSleepTimer]. No-op if service not yet bound. */
    fun cancelSleepTimer() { playbackService?.cancelSleepTimer() }


    /**
     * Live list of qualifying Bluetooth audio output devices.
     * Delegates to [PlaybackService.btRouteRepository.routes].
     * Null when the service is not yet bound.
     */
    val hereticalBtRoutes: StateFlow<List<com.voxmachinaaudio.player.bt.BtRoute>>?
        get() = playbackService?.btRouteRepository?.routes

    /**
     * Live list of USB audio output devices available via the Android shared mixer.
     *
     * Delegates to [PlaybackService.btRouteRepository.usbRoutes]. Null when the service is not
     * yet bound. Driven by the same [AudioDeviceCallback] as [hereticalBtRoutes].
     */
    val hereticalUsbRoutes: StateFlow<List<com.voxmachinaaudio.player.heretical.route.HereticalUsbRoute>>?
        get() = playbackService?.btRouteRepository?.usbRoutes

    /**
     * True when at least one analog wired headphone output is currently connected.
     *
     * Delegates to [PlaybackService.btRouteRepository.wiredConnected]. Null when the service is
     * not yet bound. Driven by the same [AudioDeviceCallback] as [hereticalBtRoutes] and
     * [hereticalUsbRoutes] — all three flows update atomically on device connect/disconnect.
     *
     * Used by the picker UI to gate the wired row: visible only when wired is connected.
     */
    val wiredConnected: StateFlow<Boolean>?
        get() = playbackService?.btRouteRepository?.wiredConnected

    /**
     * Backing field for [hereticalRouteSelection]. Seeded to BuiltInSpeaker; fed by a collector in
     * [bindService] reading `btRoutePreferences.selectedRouteSelection()`.
     * Derive-don't-rebuild, mirroring [_hereticalRouteSettled].
     */
    private val _hereticalRouteSelection =
        MutableStateFlow<com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection>(
            com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection.BuiltInSpeaker,
        )

    /**
     * Hot [StateFlow] of the current [HereticalRouteSelection].
     *
     * - [HereticalRouteSelection.BuiltInSpeaker] when the user explicitly chose Speaker.
     * - [HereticalRouteSelection.WiredHeadset] when the user explicitly chose the wired analog out.
     * - [HereticalRouteSelection.UsbShared] when the user chose a USB DAC via the shared mixer.
     * - [HereticalRouteSelection.Bt] when a BT device was chosen by the listener or, under
     *   HERETICAL, by the arrival watcher.
     * Cold-start also resolves to [HereticalRouteSelection.BuiltInSpeaker].
     *
     * Preferred accessor — use this in preference to the deprecated
     * [hereticalSelectedRouteFlow] which cannot represent non-BT selections.
     *
     * A single stable instance, NOT a cold flow
     * rebuilt per call. The Settings output-device picker collects this via collectAsState;
     * a function-returned cold flow would resubscribe each recomposition and strobe the
     * selection highlight back to BuiltInSpeaker on every route tap / mini-flip.
     */
    val hereticalRouteSelection: kotlinx.coroutines.flow.StateFlow<com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection> =
        _hereticalRouteSelection.asStateFlow()

    /** @deprecated Use [hereticalRouteSelection]. Returns null for every non-BT selection. */
    @Deprecated("Use the hereticalRouteSelection StateFlow which surfaces the full route selection.")
    fun hereticalSelectedRouteFlow(): kotlinx.coroutines.flow.Flow<Pair<String, com.voxmachinaaudio.player.bt.BtProfile>?> =
        playbackService?.btRoutePreferences?.selectedRoute()
            ?: kotlinx.coroutines.flow.flowOf(null)

    /**
     * Selects "Speaker (phone)" as the heretical output route.
     *
     * Persists [HereticalRouteSelection.BuiltInSpeaker] via [BtRoutePreferences.saveBuiltInSpeaker].
     * The factory then SHORT-CIRCUITS BT resolution and pins TYPE_BUILTIN_SPEAKER regardless of
     * whether a BT device is currently connected. Triggers a mini-flip if heretical is active.
     *
     * This is not a [BtRoutePreferences.clearSelectedRoute] call,
     * which would emit null and allow implicit BT resolution instead of the phone speaker.
     */
    fun selectHereticalSpeaker() {
        viewModelScope.launch {
            playbackService?.btRoutePreferences?.saveBuiltInSpeaker()
            playbackService?.performHereticalMiniFlip()
        }
    }

    /** Saves the user's BT route selection and triggers a mini-flip if heretical is active. */
    fun selectHereticalRoute(productName: String, profile: com.voxmachinaaudio.player.bt.BtProfile) {
        viewModelScope.launch {
            playbackService?.btRoutePreferences?.saveSelectedRoute(productName, profile)
            playbackService?.performHereticalMiniFlip()
        }
    }

    /**
     * Saves the user's USB shared-mixer route selection and triggers a mini-flip if heretical
     * is active.
     *
     * Persists [HereticalRouteSelection.UsbShared] via [BtRoutePreferences.saveUsbSharedRoute].
     * The factory then pins the USB [AudioDeviceInfo] as the AudioTrack preferred device so
     * the shared-mixer routes through that DAC. Triggers the same [performHereticalMiniFlip]
     * path as BT selection, so resume-at-position and pause-preservation apply.
     *
     * [deviceId] is session-volatile and stored as a best-effort hint; the factory performs a
     * productName-based fallback scan if the id is stale on the next session open.
     */
    fun selectHereticalUsbRoute(productName: String, deviceId: Int) {
        viewModelScope.launch {
            playbackService?.btRoutePreferences?.saveUsbSharedRoute(productName, deviceId)
            playbackService?.performHereticalMiniFlip()
        }
    }

    /**
     * Saves [HereticalRouteSelection.WiredHeadset] as the heretical output route and triggers a
     * mini-flip if heretical or penitent is active.
     *
     * Persists via [BtRoutePreferences.saveWiredRoute]; the factory then resolves the live
     * [AudioDeviceInfo] for TYPE_WIRED_HEADPHONES / TYPE_WIRED_HEADSET and pins it.
     *
     * Mirrors [selectHereticalSpeaker] and [selectHereticalUsbRoute] exactly:
     * `saveWiredRoute()` (DataStore) → `performHereticalMiniFlip()` (heretical restart).
     * Terminates at those two calls — no reference to covenant playback, USB-iso transport,
     * [RenderFidelity], or [RenderTruth] (hermeticity).
     */
    fun selectHereticalWiredRoute() {
        viewModelScope.launch {
            playbackService?.btRoutePreferences?.saveWiredRoute()
            playbackService?.performHereticalMiniFlip()
        }
    }

    /**
     * Derive-don't-latch: backing mutable flow for [hereticalRouteSettled].
     *
     * Seeded to true (enabled) at construction — correct default before service binding and
     * after unbind. Updated by a collector in [bindService] that maps
     * [PlaybackService.hereticalControllerState] → `it != Preparing`.
     */
    private val _hereticalRouteSettled = MutableStateFlow(true)

    /**
     * Derive-don't-latch: true when the heretical route picker is settled and
     * enabled for interaction — false during [HereticalControllerState.Preparing] (cold-start
     * initial session OR mid-session mini-flip re-open).
     *
     * Derived, not a latched flag: a latch would copy
     * `(hereticalState == Preparing)` but would require explicit set/clear writes in
     * [performHereticalMiniFlip] and be susceptible to latch-stranding on exception
     * paths. The derived flow is stuck-proof by construction because the FSM is guaranteed to
     * exits [Preparing] after a bounded stop.
     *
     * Derived via a [bindService]-scoped collector: `hereticalControllerState.map { it != Preparing }`.
     * Default true (enabled) before service is bound — unbound state has no restriction.
     *
     * Note: the picker greying also activates during cold-start initial play (the session
     * goes Idle → Preparing → Playing); this is correct because the
     * picker was already non-interactive while Preparing, just not visually indicated.
     */
    val hereticalRouteSettled: StateFlow<Boolean> = _hereticalRouteSettled.asStateFlow()

    /**
     * Backing mutable flow for [hasCoherenceGateZero].
     *
     * Seeded to `true` (USB-equivalent) at construction — correct default before service
     * binding and after unbind, matching [ElegantSlider]'s own `hasCoherenceGateZero = true`
     * default. Updated by a collector in [bindService] that mirrors
     * [PlaybackService.activePipeline] identity: `it !is HereticalPipeline`.
     */
    private val _hasCoherenceGateZero = MutableStateFlow(true)

    /**
     * True when the active pipeline zeroes `_positionMs`
     * via the USB generation-coherence gate's §TR6(b) sustained-zero mechanism; false on
     * the Heretical/Penitent road, which has no such gate and instead emits a *transient*
     * seek-restart teardown zero.
     *
     * Consumed by [ElegantSlider]'s seek-anchor release clause to gate the
     * `progress < 0.005f` escape term to the path that actually justifies it (USB) —
     * suppressing it on Heretical/Penitent so the anchor holds through the seek-via-restart
     * teardown's spurious zero instead of releasing one frame early.
     *
     * Sourced from [PlaybackService.activePipeline] — the SAME flip-atomic identity signal
     * the heretical position collector switches on (see the `activePipeline.flatMapLatest`
     * collector above) — not from `pipelineDiag`/`selectedPolicy`, which lag `activePipeline`
     * by one hop during a fidelity-policy flip. Reading the same source as
     * the position writer means the gate can never disagree with the signal it is gating.
     */
    val hasCoherenceGateZero: StateFlow<Boolean> = _hasCoherenceGateZero.asStateFlow()

    /**
     * The Activity has SHOWN the creed-consumed toast - clear the
     * persisted flag (after the show, never before: a death between show and clear repeats the toast, it
     * cannot lose it). The local mirror drops at once and ignores a stale `true` from the store until the
     * store reports the flag cleared, so a re-collection at the next RESUMED never shows it twice. The clear
     * is NonCancellable: a ViewModel cleared mid-write must still finish it.
     *
     * [shown] is the cause the surface displayed, always passed (both callers name it). The mirror drops only when it
     * IS the head ([com.voxmachinaaudio.player.common.mirrorAfterAcknowledge]); a cause that is not the head is
     * cleared in the store alone, so the head stays owed.
     */
    fun acknowledgeCreedConsumedNotice(shown: com.voxmachinaaudio.player.common.CreedConsumedCause) {
        val next = com.voxmachinaaudio.player.common.mirrorAfterAcknowledge(
            com.voxmachinaaudio.player.common.CreedNoticeMirror(_creedConsumedNotice.value, creedConsumedNoticeAcknowledged), shown,
        )
        creedConsumedNoticeAcknowledged = next.acknowledged
        _creedConsumedNotice.value = next.head
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                // Only the cause that was shown is cleared; another cause of the set stays owed.
                stateStore?.acknowledgeCreedConsumedNotice(shown)
            }
        }
    }

    /** The pins the pending pins-retired notice records, read once by the dialog that shows it. */
    suspend fun pinsRetiredNoticePins(): Set<String> = stateStore?.pinsRetiredNoticePins() ?: emptySet()

    fun setAutoPlayOnConnect(enabled: Boolean) {
        viewModelScope.launch { stateStore?.setAutoPlayOnConnect(enabled) }
    }
    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch { stateStore?.setKeepScreenOn(enabled) }
    }
    fun setPlayerVisualizer(enabled: Boolean) {
        viewModelScope.launch { stateStore?.setPlayerVisualizer(enabled) }
    }
    fun setDigitalVolumeEnabled(enabled: Boolean) {
        viewModelScope.launch { stateStore?.setDigitalVolumeEnabled(enabled) }
    }

    fun setDigitalVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, 100)
        _digitalVolumeLevel.value = clamped
        val db = (clamped / 100f) * 60f - 60f
        engine?.setDigitalVolumeDb(db)
        // No heretical gain refresh: DVC is not applied on the heretical path.
        // Heretical gain stage is RG-only; DVC is handled by the OS (hardware volume). No refresh.
        viewModelScope.launch { stateStore?.saveDigitalVolumeLevel(clamped) }
    }

    /** Persist ReplayGain enabled state. No engine call. */
    fun setReplayGainEnabled(enabled: Boolean) {
        viewModelScope.launch { stateStore?.setReplayGainEnabled(enabled) }
    }

    /** Persist ReplayGain mode. No engine call. */
    fun setReplayGainMode(mode: ReplayGainMode) {
        viewModelScope.launch { stateStore?.setReplayGainMode(mode) }
    }

    /**
     * Channel Balance: set per-channel attenuation in dB.
     * Both values are coerced to [-24.0, 0.0]. Persists to DataStore and pushes
     * the new gains to the engine immediately (the engine's setter recomposes
     * the compound gain and calls updateNativeGain). Eager UI update mirrors the
     * resampler mode pattern — no DataStore echo lag.
     */
    fun setChannelBalanceDb(leftDb: Float, rightDb: Float) {
        val clampedLeft = leftDb.coerceIn(-24f, 0f)
        val clampedRight = rightDb.coerceIn(-24f, 0f)
        // Eager UI update — flows are also fed by the live engine collector,
        // but writing here too keeps the slider responsive even before the
        // engine round-trip completes.
        _channelBalanceLeftDb.value = clampedLeft
        _channelBalanceRightDb.value = clampedRight
        engine?.setChannelBalanceDb(clampedLeft, clampedRight)
        // No heretical gain refresh: channel balance is not applied on
        // heretical path. Heretical gain stage is RG-only; balance is an OS-level control.
        viewModelScope.launch { stateStore?.setChannelBalance(clampedLeft, clampedRight) }
    }
    fun setResampleFilterMode(mode: String) {
        // One resampler change per second, none overtaking another: ignored while the window is shut (the chips are greyed on the same flow).
        if (!_resamplerChangeWindowOpen.value || !_policyChangeEnabled.value) return
        lastResamplerChangeAtMs = System.nanoTime() / 1_000_000L
        _resamplerChangeWindowOpen.value = false  // synchronously, before the offer is made
        _resampleFilterMode.value = mode  // eager — no DataStore echo lag
        viewModelScope.launch { stateStore?.setResampleFilterMode(mode) }
        if (_fidelityPolicy.value.isHeretical()) {
            // The heretical resampler supports live filter-mode hot-swap via
            // HotSwappableResamplerSource.offerFilterMode — no session rebuild, no position
            // loss, no dirty/apply state.
            // offerFilterMode is safe by design.
            val engineMode = parseResamplerFilterMode(mode)
            // A refused offer is recorded by the pipeline (and a late refusal at the drain too); the divergence is derived.
            playbackService?.commitHereticalResamplerFilterMode(engineMode)
            // Do NOT mark the orchestrator dirty — hot-swap is instantaneous; no Apply Now needed.
        } else {
            // ENGINE path: dirty state owned by the orchestrator; Apply Now controls the flush.
            dspApplyOrchestrator.markDirty(DspApplyStage.RESAMPLER)
        }
        recomputeResamplerDivergence()
    }

    /**
     * Iron Furnace: flush reservoir with new resampler mode via 500ms
     * backward seek. Routes through the
     * orchestrator's applyNow path. The orchestrator computes the seek target
     * via [com.voxmachinaaudio.player.engine.dsp.ApplyNowSeekMath], invokes
     * the seek handler (which calls [PlaybackEngine.seekTo]), and clears the
     * dirty flag on success.
     *
     * Behavior: same
     * 500ms rewind, same RESERVOIR-only gate, same trackDeployedFrames anchor,
     * same 5-row blocked-reason inventory.
     */
    fun applyResamplerNow() {
        // Under HERETICAL, Apply Now = seek-restart at the current position
        // (same as EQ Apply Now — the heretical DSP chain is built at session-create time).
        if (_fidelityPolicy.value.isHeretical()) {
            val svc = playbackService ?: return
            val posMs = _positionMs.value
            svc.requestSeekTo(posMs)
            // No explicit dirty-mark needed under HERETICAL/PENITENT (no orchestrator
            // dirty state managed for heretical resampler apply path today).
            return
        }
        val eng = engine ?: return
        // The ceiling is deterministic per (pair, mode): ask BEFORE the rewind. A refusal is recorded and nothing moves
        // (no 0.6 s rewind for an offer that cannot be taken); the picker then shows what runs, derived.
        if (eng.probeResamplerOffer(parseResamplerFilterMode(_resampleFilterMode.value)) != null) {
            dspApplyOrchestrator.markClean(DspApplyStage.RESAMPLER)
            recomputeResamplerDivergence()
            return
        }
        val pacing = eng.playbackDiagnostics.value.pacing ?: return
        val outputRate = eng.currentSampleRateHz ?: return
        // Read from live resamplerInChain (dspChain membership), the same source as the other
        // live dspChain-derived predicates, rather than staticDiagnostics.resamplerConfig.
        val inChain = resamplerInChain.value
        val result = dspApplyOrchestrator.applyNow(
            stage = DspApplyStage.RESAMPLER,
            session = sessionConditionsFlow.value,
            inChain = inChain,
            currentTrackOutputFrames = pacing.trackDeployedFrames,
            outputSampleRateHz = outputRate,
            // The rewind covers the NEW kernel's tail (group delay + block latency from its description) on top of the
            // reservoir term; null (no description) leaves the stage's constant.
            rewindMsOverride = eng.resamplerApplyTailMs(parseResamplerFilterMode(_resampleFilterMode.value))
                ?.let { tail -> dspApplyOrchestrator.rewindMsFor(DspApplyStage.RESAMPLER, tail) },
        )
        // Commit filter-mode change after seek is queued (Apply Now success path only).
        if (result == ApplyResult.Success) {
            // A late refusal (the pair changed since the probe) is recorded by the engine; the divergence is derived.
            eng.commitResamplerFilterMode()
            recomputeResamplerDivergence()
        }
    }
    fun setAmbientStyle(style: com.voxmachinaaudio.player.ui.components.AmbientStyle) {
        // Singularity ambient reset: clear the Lissajous time anchor and the
        // Silent Transit dice-roll outcome on style-change-TOWARD-SINGULARITY so the
        // composable enters with fresh state. The reset fires on the toward branch, not the
        // style-change-AWAY branch, to close a sub-frame race — between
        // the VM write of 0L and the
        // composable's DisposableEffect.onDispose, an in-flight Choreographer
        // FrameCallback could stomp the 0L with a large stale elapsedMs, leaving
        // _singularityTimeMs non-zero at the next activation. Reset-on-toward closes
        // the window entirely: by the time the FrameCallback re-registers, the VM
        // is already zeroed and the composable's freshly-anchored startNs reads it
        // cleanly.
        //
        // Ordering matters: zero the time anchor BEFORE flipping transit state.
        // The composable's LaunchedEffect keys on (tMillis > 0L, transitState is
        // NotRolled). If the order were reversed, the effect would briefly observe
        // (true, true) against the stale tMillis and fire a roll at an old time
        // value — Scheduled(startMs = stale + random) would render mid-progress or
        // outside its window entirely.
        // Same-style guard: a deliberate or accidental re-tap of the already-active
        // style is a no-op for time state. Without this guard, reset-on-toward would
        // zero a live `tMillis` mid-session — the FrameCallback (whose `startNs` is
        // anchored against the old tMillis) would then deliver a large `elapsedMs`
        // within one frame and the LaunchedEffect would observe (true, NotRolled)
        // against a stale t, firing `Scheduled(startMs = stale + random)` to the
        // transit renderer. Reset-on-away semantics would be structurally immune to
        // this (the away branch never matched on same-style); we preserve that
        // immunity here with an explicit equality check.
        val isFreshActivation =
            style == com.voxmachinaaudio.player.ui.components.AmbientStyle.SINGULARITY &&
                _ambientStyle.value != com.voxmachinaaudio.player.ui.components.AmbientStyle.SINGULARITY
        if (isFreshActivation) {
            _singularityTimeMs.value = 0L
            _singularityTransitState.value =
                com.voxmachinaaudio.player.ui.components.SingularityTransitState.NotRolled
        }
        viewModelScope.launch { stateStore?.setAmbientStyle(style.name) }
    }
    /**
     * A pick in the LUMINOUS picker: writes the mode's own slot only. Never calls [setAmbientStyle]; a name that
     * is outside the immersion admission set is refused (`isLuminousBackdrop`; the persisted value is only ever one of it).
     */
    fun setLuminousAmbientStyle(style: com.voxmachinaaudio.player.ui.components.AmbientStyle) {
        if (!com.voxmachinaaudio.player.ui.screens.isLuminousBackdrop(style)) return
        _luminousAmbientStyle.value = style
        viewModelScope.launch { stateStore?.setLuminousAmbientStyle(style.name) }
    }
    /** A pick in the LUMINOUS picker's variant section: remembered in the mode's own slot, and nothing else. */
    fun setLuminousVariant(variant: com.voxmachinaaudio.player.ui.components.LuminousVariant) {
        _luminousVariant.value = variant
        viewModelScope.launch { stateStore?.setLuminousVariant(variant.name) }
    }
    // Skip/seek route through the service's forked surface so
    // the HERETICAL path advances/retreats the shared QueueManager and restarts the heretical
    // session — never touching PlaybackCoordinator. Fall back to engine-direct only when the
    // service is not yet bound (startup window before bindService completes).
    fun skipNext() {
        cancelPendingNetworkTap()
        playbackService?.requestSkipNext() ?: engine?.skipNext()
    }
    fun skipPrevious() {
        cancelPendingNetworkTap()
        playbackService?.requestSkipPrevious() ?: engine?.skipPrevious()
    }

    fun seekTo(framePosition: Long) {
        playbackService?.requestSeekToFrame(framePosition) ?: engine?.seekTo(framePosition)
    }
    fun seekToMs(positionMs: Long) {
        val svc = playbackService
        if (svc != null) {
            // Route through service fork so HERETICAL uses the real heretical
            // session sample rate (PlaybackService.requestSeekTo reads currentSessionSampleRateHz)
            // rather than the USB engine's currentSampleRateHz which is null under HERETICAL.
            svc.requestSeekTo(positionMs)
            return
        }
        // Service not yet bound — USB-only fallback (startup window).
        val sampleRate = engine?.currentSampleRateHz ?: return  // No session — seek is a no-op
        seekTo(positionMs * sampleRate / 1000)
    }

    /** Set the queue scope label before starting playback. Purely presentational.
     *  Null clears the label (ungrouped playback). */
    fun setQueueScope(label: String?) { _queueScopeLabel.value = label }

    /**
     * Dispatch funnel — non-Bit-Perfect entry. Restores any prior fidelity
     * policy snapshotted by [startBitPerfectPlaybackResolved] then dispatches
     * the caller's track list verbatim. Dead URIs surface as engine error
     * cards via the standard `_errors` pipeline.
     */
    fun startQueuePlayback(tracks: List<OneFilePlaybackRequest>, startIndex: Int = 0, shuffled: Boolean = false) {
        cancelPendingNetworkTap()
        viewModelScope.launch { startQueuePlaybackResolved(tracks, startIndex, shuffled) }
    }

    /** Internal — invoked from the public wrapper's [viewModelScope.launch]. */
    private suspend fun startQueuePlaybackResolved(
        tracks: List<OneFilePlaybackRequest>,
        startIndex: Int,
        shuffled: Boolean = false,
    ) {
        val saved = _policyBeforeBitPerfectOverride
        if (saved != null) {
            // The round trip creed -> BIT_PERFECT -> creed restores the
            // creed through the engine's typed admission. A refusal (the native alternate is no
            // longer witnessed) is never swallowed and never re-run (the service's admission would
            // refuse it again): the service is asked to re-align the selected policy to the policy
            // the engine truthfully holds, and the typed refusal is logged. The user's persisted
            // selection is untouched.
            engine?.setFidelityPolicy(saved)?.let { refusal ->
                android.util.Log.w(
                    "PlaybackViewModel",
                    "Playlist-override restore: engine refused $saved ($refusal) - " +
                        "re-aligning the selected policy to the engine's",
                )
                playbackService?.realignSelectedPolicyToEngine(saved, refusal)
            }
            _policyBeforeBitPerfectOverride = null
        }
        // Route through the service's forked surface so that
        // HERETICAL populates the shared QueueManager and starts the heretical session without
        // reaching engine.startQueuePlayback → PlaybackCoordinator.computeIsStartLawful (E01 wall).
        // Fall back to engine-direct only when the service is not yet bound.
        val svc = playbackService
        if (svc != null) {
            svc.requestStartQueuePlayback(tracks, startIndex, shuffled)
        } else {
            engine?.startQueuePlayback(tracks, startIndex, shuffled = shuffled)
        }
    }

    fun stopPlayback() {
        cancelPendingNetworkTap()
        // Route through service so HERETICAL stops the heretical
        // pipeline rather than calling engine.stopPlayback (which is USB-only).
        playbackService?.requestStopPlayback() ?: engine?.stopPlayback()
    }

    /**
     * Change fidelity policy.
     *
     * Forwards to [PlaybackService.applyFidelityPolicy]
     * — the single decider, sole DataStore writer, sole flip entry. No direct
     * engine write and direct stateStore save (both are owned by the service fork).
     *
     * The two Bit-Perfect-playlist callers ([startBitPerfectPlaybackResolved] +
     * [startQueuePlaybackResolved]) are NOT rerouted — they are USB-gated (the BP playlist is
     * only enterable with the USB pipeline live), never carry HERETICAL, and must stay
     * non-persisting so a transient override never overwrites the user's real selection.
     */
    fun setFidelityPolicy(policy: FidelityPolicy) {
        viewModelScope.launch {
            playbackService?.applyFidelityPolicy(policy)
        }
    }

    /**
     * Append tracks to end of current queue. Caller's list dispatched
     * verbatim; dead URIs surface as engine error cards via the standard
     * `_errors` pipeline.
     */
    fun appendToQueue(tracks: List<OneFilePlaybackRequest>) {
        // Route through service fork so HERETICAL does not silently drop
        // (engine.appendToQueue guards on queueMode == true, which is false under HERETICAL).
        playbackService?.requestAppendToQueue(tracks) ?: engine?.appendToQueue(tracks)
    }

    /**
     * Insert tracks after currently playing track. Caller's list dispatched
     * verbatim; dead URIs surface as engine error cards via the standard
     * `_errors` pipeline.
     */
    fun playNext(tracks: List<OneFilePlaybackRequest>) {
        // Route through service so HERETICAL inserts into the
        // shared QueueManager without reaching engine.playNext → QueueEventBridge (USB-only).
        playbackService?.requestPlayNext(tracks) ?: engine?.playNext(tracks)
    }

    /**
     * Jump to a specific track by raw queue index. Queue browser UI.
     *
     * Route through service fork so HERETICAL stops the current session and
     * starts the new current track. engine.jumpToQueueIndex routes through QueueEventBridge
     * which guards on queueMode == true (false under HERETICAL) — silent drop without the fork.
     */
    fun jumpToQueueIndex(rawIndex: Int) {
        cancelPendingNetworkTap()
        playbackService?.requestJumpToQueueIndex(rawIndex) ?: engine?.jumpToQueueIndex(rawIndex)
    }

    /**
     * Remove a track by raw queue index. Queue browser UI.
     *
     * D-Queue-mut: routed through service fork.
     * HERETICAL → [PlaybackService.requestRemoveFromQueue] (shared QueueManager, restart if current).
     * USB → [PlaybackEngine.removeFromQueue] (unchanged).
     */
    fun removeFromQueue(rawIndex: Int) {
        playbackService?.requestRemoveFromQueue(rawIndex) ?: engine?.removeFromQueue(rawIndex)
    }

    /**
     * Remove a track by stable entry id (identity-targeted). Queue rail swipe-delete.
     *
     * Routed through service fork.
     */
    fun removeFromQueueByEntryId(entryId: Long) {
        playbackService?.requestRemoveFromQueueByEntryId(entryId)
            ?: engine?.removeFromQueueByEntryId(entryId)
    }

    /**
     * Move a track by display indices in the queue rail.
     *
     * Routed through service fork.
     * Only dispatched when [queueReorderEnabled] is true (UI gate). The engine
     * path carries no prewarm guard — the gate is UI-only.
     */
    fun moveQueueItem(fromDisplay: Int, toDisplay: Int) {
        playbackService?.requestMoveQueueEntry(fromDisplay, toDisplay)
            ?: engine?.moveQueueEntry(fromDisplay, toDisplay)
    }

    fun toggleShuffle() {
        val current = _queueSnapshot.value?.shuffleMode
        val next = if (current == ShuffleMode.ON) ShuffleMode.OFF else ShuffleMode.ON
        // Route through service fork so HERETICAL does not silently drop
        // (engine.setShuffleMode routes through QueueEventBridge which guards on queueMode == true,
        // which is false under HERETICAL — the call is a no-op without this fork).
        playbackService?.requestSetShuffleMode(next) ?: engine?.setShuffleMode(next)
    }

    fun cycleRepeatMode() {
        val current = _queueSnapshot.value?.repeatMode ?: RepeatMode.OFF
        val next = when (current) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        // Route through service fork (same queueMode guard as shuffle above).
        playbackService?.requestSetRepeatMode(next) ?: engine?.setRepeatMode(next)
    }


    /**
     * Push a new EQ configuration to the engine.
     *
     * @param immediate When true, the engine flushes any
     *  pending 50 ms debounce batch and applies synchronously. Slider-release path
     *  passes true; drag-stream / mid-edit calls pass false (the default) so the engine
     *  coalesces successive configures.
     * @param deferMarkDirty markDirty-defer fork.
     *  When true, this call skips the `dspApplyOrchestrator.markDirty(EQ)`
     *  assertion below — the eager push to the engine/DataStore still happens
     *  unconditionally (an in-progress paint stroke must keep the audible signal live),
     *  but the Apply-Now visibility timer is NOT reset on every mid-stroke sample.
     *  Default `false` preserves the existing behavior for every existing call site
     *  (`EqScreen`'s `emitConfig`/`emitConfigImmediate`, `TuningStudioShell`'s
     *  structural mutations) — this is the SAME `updateEqConfiguration` those callers
     *  already use, threaded with a suppression flag rather than a hand-duplicated
     *  second push path. The paint
     *  gesture owner's stroke-end/cancel path calls back through here with
     *  `deferMarkDirty = false` (mirroring `emitConfigImmediate()`) to assert the
     *  deferred `markDirty` exactly once per stroke.
     */
    fun updateEqConfiguration(
        config: com.voxmachinaaudio.player.engine.dsp.EqConfiguration,
        immediate: Boolean = false,
        deferMarkDirty: Boolean = false,
    ) {
        // Eager push — engine gets latest config synchronously. The store collectors only mirror
        // what the engine already holds, and the save below only persists it; neither feeds the engine back, which
        // removes the ordering race with applyEqNow().
        _eqConfiguration.value = config
        engine?.updateEqConfiguration(config, immediate)
        notifyHereticalDspConfigChanged() // Rebuild heretical session on EQ change
        // Dirty state owned by the orchestrator.
        // Suppressed while a paint stroke is in flight (deferMarkDirty=true) —
        // see the @param KDoc above.
        if (!deferMarkDirty) {
            dspApplyOrchestrator.markDirty(DspApplyStage.EQ)
        }
        // Saved on a debounce: `immediate=true` (the commit path — emitConfigImmediate, stroke-end,
        // structural mutations) cancels any pending debounce and saves NOW; `immediate=false`
        // (mid-stroke drag stream) debounces to a single trailing-edge save per settle window, so a
        // paint gesture never launches a full JSON-serialize + DataStore disk write on every frame
        // (uncancelled, that would backlog the dispatcher over a dwell). The engine push and
        // heretical rebuild above are already debounced (notifyHereticalDspConfigChanged); this save
        // matches that pattern. No committed config is ever lost — the immediate=true commit always
        // flushes. Both saves run on [dspSaveScope], not viewModelScope: the engine already holds
        // [config], so a ViewModel cleared inside the debounce window must still write it, or the
        // store (what the screen shows and the next start seeds) stays behind.
        val store = eqConfigStore
        eqConfigSaveDebounceJob?.cancel()
        if (immediate) {
            eqConfigSaveDebounceJob = null
            dspSaveScope.launch { store?.save(config) }
        } else {
            eqConfigSaveDebounceJob = dspSaveScope.launch {
                delay(275L)
                store?.save(config)
            }
        }
    }

    /**
     * Mid-stroke EQ preview (Tuning Studio paint). Pushes [config] to the audio
     * engine — coalesced, as the drag-stream path already was — WITHOUT touching
     * [_eqConfiguration] (whose StateFlow drives a full Studio-shell recomposition
     * per observer), DataStore, or the Apply-Now markDirty machinery. The Studio
     * renders the in-progress stroke from its own local render override, so the
     * config StateFlow does not need every raw motion sample; publishing them was
     * the dominant residual per-frame cost (full StudioSurfaceContent + palette
     * recomposition per paint frame). The stroke's final config is committed once
     * at pointer-up via [updateEqConfiguration] (immediate = true), which restores
     * StateFlow + save + markDirty in one shot.
     */
    fun previewEqConfiguration(config: com.voxmachinaaudio.player.engine.dsp.EqConfiguration) {
        engine?.updateEqConfiguration(config, immediate = false)
        notifyHereticalDspConfigChanged() // Rebuild heretical session on EQ change; reads
        // playbackService/_fidelityPolicy only — does not depend on _eqConfiguration, so it
        // stays correct without the StateFlow write.
    }

    /**
     * Three-case dispatch.
     *
     * EQ Apply Now branches on session transport class. Routes the user's
     * "make it audible now" request through whichever mechanism actually
     * carries the EQ into the ear:
     *
     * 1. **Bit-Perfect (`isBitPerfect=true`)** — unreachable in practice, via
     *    TWO independent UI lockout paths:
     *    `EqScreen.showApply` gates
     *    on `!isBitPerfect` (this screen's own Apply overlay never renders
     *    under BP), AND
     *    [com.voxmachinaaudio.player.ui.screens.studio.TuningStudioShell]'s
     *    Apply Now button — the Tuning Studio's independent gilded terminal
     *    action, reachable under BP via the inline curve strip tap — routes
     *    its own tap through
     *    [com.voxmachinaaudio.player.ui.screens.studio.resolveStudioApplyTapOutcome]
     *    to the SAME "Alteration Forbidden" dialog pattern instead of calling
     *    this function at all when `isBitPerfect` is true. Both master
     *    toggles are UI-locked under BP via the Alteration Forbidden dialog
     *    If somehow invoked (either surface bypassed), the DSD
     *    branch's `!isBitPerfect` guard falls through to the orchestrator
     *    path, which returns `Blocked(NON_RESERVOIR_TRANSPORT)` via
     *    `DefaultStagePolicies[EQ]`. Defense-in-depth: this path cannot
     *    dispatch a rebuild under BP.
     *
     * 2. **DSD transport, non-BP (`isDsdTransport && !isBitPerfect`)** —
     *    100 ms reservoir-rewind cannot make EQ audible: the reservoir
     *    holds DSD samples and re-drains through the same DSD byte source.
     *    Branches to `engine.requestRegimeRebuild`, which dispatches
     *    `QueueEvent.RestartCurrentAtPositionMs` → full session re-acquisition
     *    through `SessionCreationDispatcher.maybeOverrideDsdSpecForDsp`
     *    → live `eqConfiguration?.enabled` read → DSD→PCM spec coercion.
     *    EQ filters then reach the audible signal. Per "mere instantiation
     *    = DSP" doctrine, the rebuild fires
     *    regardless of `eqConfiguration.isFlat()` — master-on alone is the
     *    contamination-introducing declaration. The dirty flag is cleared
     *    via `markClean(EQ)` after dispatch.
     *
     * 3. **Non-DSD reservoir (`!isDsdTransport`)** — pre-existing
     *    orchestrator-driven flush. The orchestrator computes the seek
     *    target via [com.voxmachinaaudio.player.engine.dsp.ApplyNowSeekMath],
     *    invokes the seek handler (which calls [PlaybackEngine.seekTo]),
     *    and clears the dirty flag on success. Same 100 ms rewind, same
     *    RESERVOIR-only gate, same `trackDeployedFrames` anchor.
     */
    fun applyEqNow() {
        // Under HERETICAL, Apply Now = seek-restart at the current position.
        // The heretical DSP chain is built at session-create, so applying updated config
        // requires re-creating the session from the current frame. Mark dirty state clean
        // after dispatching so the button resets. The seek-restart itself re-reads the live
        // DSP configuration from the service lambda closures.
        if (_fidelityPolicy.value.isHeretical()) {
            val eqDirty = dspApplyOrchestrator.isDirty(DspApplyStage.EQ)
            if (!eqDirty) return
            val svc = playbackService ?: return
            val posMs = _positionMs.value
            // Apply Now already rebuilds via seek-restart, which
            // re-reads the live DSP config. Cancel any pending debounce rebuild so the explicit
            // apply does not fire a redundant second rebuild (and second audible gap).
            hereticalDspRebuildDebounceJob?.cancel()
            svc.requestSeekTo(posMs)
            dspApplyOrchestrator.markClean(DspApplyStage.EQ)
            return
        }
        val eng = engine ?: return
        val session = sessionConditionsFlow.value
        val eqDirty = dspApplyOrchestrator.isDirty(DspApplyStage.EQ)
        // Live-config wantsContamination axis.
        // Mirrors `eqNeedsFloat` at
        // SessionCreationDispatcher.kt:2200 — the same predicate the rebuild's
        // downstream re-evaluation will consult. Under toggle-back-off
        // (`master ON → markDirty → master OFF → markDirty`), `eqDirty=true`
        // but `eqMasterEnabled=false`; the route resolves to
        // NO_CONTAMINATION_NOOP and the ~500ms rewind is skipped.
        val eqMasterEnabled = _eqConfiguration.value.enabled

        // Route decision delegated to the pure helper so test harness and
        // production share a single source of truth. Dirty
        // state is part of the routing input so the path-level test can
        // catch shared-button spurious-fire regressions (see
        // EqScreen.kt:802-805 click handler which
        // fires onApplyEq + onApplyAuditoryComp jointly regardless of which
        // stage is dirty).
        when (chooseApplyEqRoute(session, eqDirty, eqMasterEnabled)) {
            ApplyEqRoute.NOT_DIRTY_NOOP -> {
                // No pending EQ change. Spurious-fire defense against
                // EqScreen's shared bottom button: when only auditoryCompDirty
                // is true, the shared click handler still calls onApplyEq.
                // Returning here mirrors the orchestrator path's NotDirty
                // short-circuit at DspApplyOrchestrator.kt:261 — prevents a
                // cold DSD→PCM rebuild from being dispatched for a stage
                // that has nothing to apply.
                return
            }
            ApplyEqRoute.NO_CONTAMINATION_NOOP -> {
                // Toggle-back-off case: dirty but
                // live config declares `enabled=false`. The rebuild would
                // re-evaluate the same `enabled=false` and produce no regime
                // change — skip the rewind, clear the stale dirty marker.
                dspApplyOrchestrator.markClean(DspApplyStage.EQ)
                return
            }
            ApplyEqRoute.DSD_REGIME_REBUILD -> {
                // Per "mere instantiation = DSP" doctrine: master-on alone forfeits
                // BP-equivalent wire transport regardless of band content. No isFlat()
                // short-circuit — that would create a DSD-only carve-out inconsistent
                // with eqNeedsFloat semantics at SessionCreationDispatcher.kt:2200.
                // BP defense-in-depth: route enum's predicate is `!isBitPerfect`,
                // so this arm is unreachable under BP — falls into ORCHESTRATOR_APPLY,
                // which then returns Blocked(NON_RESERVOIR_TRANSPORT) per existing policy.
                eng.requestRegimeRebuild(reason = "EQ apply on DSD transport")
                dspApplyOrchestrator.markClean(DspApplyStage.EQ)
            }
            ApplyEqRoute.ORCHESTRATOR_APPLY -> {
                // Pre-existing orchestrator path (non-DSD reservoir flush; or BP fall-through).
                // Orchestrator's applyNow handles dirty/not-dirty internally, but the
                // route helper has already ensured eqDirty=true to reach this arm.
                val pacing = eng.playbackDiagnostics.value.pacing ?: return
                val outputRate = eng.currentSampleRateHz ?: return
                val inChain = computeApplyEqInChain(session)
                dspApplyOrchestrator.applyNow(
                    stage = DspApplyStage.EQ,
                    session = session,
                    inChain = inChain,
                    currentTrackOutputFrames = pacing.trackDeployedFrames,
                    outputSampleRateHz = outputRate,
                )
            }
        }
    }

    fun saveEqPreset(name: String) {
        val config = _eqConfiguration.value
        viewModelScope.launch {
            eqPresetStore?.save(name, config.mode, config.bands)
        }
    }

    fun deleteEqPreset(name: String, mode: com.voxmachinaaudio.player.engine.dsp.EqMode) {
        viewModelScope.launch {
            eqPresetStore?.delete(name, mode)
        }
    }

    fun renameEqPreset(oldName: String, newName: String, mode: com.voxmachinaaudio.player.engine.dsp.EqMode) {
        viewModelScope.launch {
            eqPresetStore?.rename(oldName, newName, mode)
        }
    }


    /**
     * Toggle the convolver master enable: one call to the engine's [PlaybackEngine.setRoomEnabled] delta act, which writes the
     * engine's intent and reconciles the processor on the active session (an act during session adoption is reconciled when
     * adoption ends, never lost). The early return reads the ENGINE's intent, never the mirror. The engine was seeded when
     * the service started, so the act can never precede it. Persistence is the write-behind collector's ([bindRoomIntent]), not this act's. The orchestrator dirty
     * flag fires so the user can tap Apply Now to drain the reservoir of pre-toggle content (otherwise the new state is
     * audible only after the reservoir flushes, up to ~30 s later).
     */
    fun setConvolverEnabled(enabled: Boolean) {
        val eng = roomEngine ?: return
        viewModelScope.launch {
            if ((eng.convolverConfiguration?.enabled ?: false) == enabled) return@launch
            eng.setRoomEnabled(enabled)
            notifyHereticalDspConfigChanged() // Rebuild heretical session on convolver toggle
            dspApplyOrchestrator.markDirty(DspApplyStage.CONVOLVER)
        }
    }

    /**
     * Apply Now for the convolver stage.
     *
     * Routes via the pure helper [chooseApplyConvolverRoute] over the uniform
     * 4-state [ApplyConvolverRoute] enum:
     *
     * 1. **NOT_DIRTY_NOOP** — dirty flag false. No work to apply; mirrors
     *    orchestrator's `NotDirty` short-circuit at
     *    [DspApplyOrchestrator.kt:261].
     * 2. **NO_CONTAMINATION_NOOP** — dirty under DSD non-BP but live config
     *    does NOT declare contamination (`!(masterEnabled && irLoaded)`).
     *    Rebuild would re-evaluate the same predicate at
     *    [SessionCreationDispatcher.kt:2197] and produce no regime change;
     *    skip the ~500ms rewind, clear the stale dirty marker honestly.
     *    The union predicate folds master-off and
     *    IR-not-loaded into the same arm.
     * 3. **DSD_REGIME_REBUILD** — dirty under DSD non-BP with live config
     *    declaring contamination. Dispatches
     *    `engine.requestRegimeRebuild` which routes through
     *    `SessionCreationDispatcher.maybeOverrideDsdSpecForDsp` →
     *    `convolverNeedsFloat` live re-read → DSD→PCM coercion. Convolver
     *    then reaches the audible signal.
     * 4. **ORCHESTRATOR_APPLY** — non-DSD reservoir or BP fall-through. Pre-
     *    existing 500 ms reservoir-flush via [dspApplyOrchestrator.applyNow].
     *
     * **Live-config wantsContamination axis:** the predicate
     * `masterEnabled && irLoaded` consumes the engine's own wanted `convolverConfiguration?.enabled`
     * + its own `loadedConvolverIr != null` directly, NOT `convolverInChain.value`.
     * The session-truth `convolverInChain` flow is DSD-render-blind via
     * [PlaybackViewModel.kt:1570] (`staticDiag.render as? PcmRender ?: return@combine false`);
     * using it as a DSD-branch gate would defeat the purpose of this check. The
     * orchestrator path STILL uses `convolverInChain.value` for `inChain` —
     * only the DSD branch consumes live config.
     */
    fun applyConvolverNow() {
        val eng = engine ?: return
        val session = sessionConditionsFlow.value
        val convolverDirty = dspApplyOrchestrator.isDirty(DspApplyStage.CONVOLVER)
        // The room is read through the engine the room is bound to (roomEngine), as the acts do, not the one-shot [engine].
        val roomEng = roomEngine
        val masterEnabled = roomEng?.convolverConfiguration?.enabled == true
        val irLoaded = roomEng?.loadedConvolverIr != null
        when (chooseApplyConvolverRoute(session, convolverDirty, masterEnabled, irLoaded)) {
            ApplyConvolverRoute.NOT_DIRTY_NOOP -> return
            ApplyConvolverRoute.NO_CONTAMINATION_NOOP -> {
                dspApplyOrchestrator.markClean(DspApplyStage.CONVOLVER)
                return
            }
            ApplyConvolverRoute.DSD_REGIME_REBUILD -> {
                eng.requestRegimeRebuild(reason = "Convolver apply on DSD transport")
                dspApplyOrchestrator.markClean(DspApplyStage.CONVOLVER)
            }
            ApplyConvolverRoute.ORCHESTRATOR_APPLY -> {
                val pacing = eng.playbackDiagnostics.value.pacing ?: return
                val outputRate = eng.currentSampleRateHz ?: return
                val inChain = convolverInChain.value
                dspApplyOrchestrator.applyNow(
                    stage = DspApplyStage.CONVOLVER,
                    session = session,
                    inChain = inChain,
                    currentTrackOutputFrames = pacing.trackDeployedFrames,
                    outputSampleRateHz = outputRate,
                )
            }
        }
    }

    /**
     * Seat the room's intent for [eng], an engine instance: records it as the engine the acts address, then [bindRoomIntent]
     * with the engine's own flows, its seed and the store. Called once per engine instance, on first bind and on a rebind.
     * Precondition: it does nothing, including no IR mirror, when `convolverConfigStore` is unset; that is never the case in production, because the store is set before the first bind.
     */
    private fun bindRoomIntentTo(eng: PlaybackEngine) {
        val store = convolverConfigStore ?: return
        roomEngine = eng
        bindRoomIntent(
            intentFlow = eng.roomIntentFlow,
            seededFromStore = eng.roomSeedFromStore,
            save = { store.save(it) },
            roomIrFlow = eng.roomIrFlow,
            restoreFailureFlow = eng.roomRestoreFailure,
        )
    }

    /**
     * The room's per-engine wiring, exercisable from JVM tests with injected
     * lambdas and flows. Run once per engine instance, in the bind path; it cancels and relaunches its jobs (the
     * [sleepTimerMirrorJob] shape). The ENGINE owns the room: the service seeded it from the store when it started and opened the
     * saved file again (the startup restore); this wiring only mirrors it and follows it write-behind, and never pushes to it.
     *
     * 1. IR MIRROR: when [roomIrFlow] is given (the engine's own, [PlaybackEngine.roomIrFlow]), [launchRoomIrCollector] mirrors it into
     *    [_loadedConvolverIr]; a rebind cancels the old engine's collector and relaunches it on the new engine's flow.
     * 2. INTENT MIRROR: a collector on [intentFlow], on `Dispatchers.Main` (never `Main.immediate`: the flow is published under an
     *    engine lock), is the ONLY writer of [_convolverConfiguration]. A null (no intent yet) is not mirrored.
     * 3. RESTORE FAILURE: when [restoreFailureFlow] is given (the engine's, [PlaybackEngine.roomRestoreFailure]), it becomes
     *    [roomRestoreFailureSource], the flow [convolverLoadError] derives the card's sentence from (a pick's own failure first), so a
     *    failure recorded while no app was open shows when it opens and a rebind reads the new engine's record.
     * 4. WRITE-BEHIND: one
     *    collector on [intentFlow] saves each change that differs from the last value known to be in the store (initially
     *    [seededFromStore] on the first bind; null on a rebind, whose first emission is written), with its own catch and log, and rethrows [kotlinx.coroutines.CancellationException]. A failed save is
     *    retried by the next change. When [seededFromStore] is null (the service's store read failed) the engine's initial emission, its
     *    unseeded default, is skipped and every later emission is written, so a pick persists and the default never overwrites the unread store.
     */
    internal fun bindRoomIntent(
        intentFlow: kotlinx.coroutines.flow.Flow<com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration?>,
        seededFromStore: com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration?,
        save: suspend (com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration) -> Unit,
        roomIrFlow: Flow<com.voxmachinaaudio.player.engine.dsp.ConvolverIr?>? = null,
        restoreFailureFlow: Flow<com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure?>? = null,
    ) {
        // A rebind: an earlier bind already started a write-behind. Read before the cancel below.
        val rebind = roomPersistJob != null
        roomIntentMirrorJob?.cancel()
        roomIrMirrorJob?.cancel()
        roomPersistJob?.cancel()
        roomIntentMirrorJob = viewModelScope.launch(Dispatchers.Main) {
            intentFlow.collect { config -> if (config != null) _convolverConfiguration.value = config }
        }
        // The room's IR for the DSP screen's box, chart and badges (the engine's flow is its only source), per engine.
        roomIrMirrorJob = roomIrFlow?.let { launchRoomIrCollector(it) }
        // The card derives its restore sentence from THIS engine's record (a rebind swaps the source).
        roomRestoreFailureSource.value = restoreFailureFlow ?: flowOf(null)
        roomPersistJob = viewModelScope.launch(Dispatchers.Main) {
            // A rebind starts with nothing known to be in the store (an earlier save may have failed), so its first emission is written.
            // An engine whose store read failed ([seededFromStore] null) has only its unseeded default as the initial emission: that is
            // skipped, and every later emission (a pick, a toggle) is written, so the default is never written over the unread store.
            var lastKnownInStore: com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration? = if (rebind) null else seededFromStore
            var skipInitial = seededFromStore == null
            intentFlow.collect { config ->
                if (skipInitial) {
                    skipInitial = false
                    return@collect
                }
                if (config == null || config == lastKnownInStore) return@collect
                try {
                    save(config)
                    lastKnownInStore = config
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    android.util.Log.w("PlaybackViewModel", "Room write-behind: the save failed; the next change retries", t)
                }
            }
        }
    }

    /**
     * Mirror [roomIrFlow] (the engine's, [PlaybackEngine.roomIrFlow]) into [_loadedConvolverIr], its ONE writer. A StateFlow
     * delivers its current value first, so a ViewModel bound after an IR is held is seeded with it. Launched on
     * [kotlinx.coroutines.Dispatchers.Main], not `Main.immediate`. Unlike the `sessionAdopting` collector, which runs on
     * viewModelScope's `Main.immediate` because none of its writers is on Main, this flow's writers can be on Main under
     * an engine lock, so it posts on `Dispatchers.Main` and never runs inline under that lock. Extracted so the live wiring is exercisable
     * from JVM tests with an injected flow, as [launchErrorSurfaceCollectors] is. Returns the collector's job: [bindRoomIntent] holds it per
     * engine and cancels it on a rebind, so the card mirrors the bound engine's flow only.
     */
    internal fun launchRoomIrCollector(
        roomIrFlow: Flow<com.voxmachinaaudio.player.engine.dsp.ConvolverIr?>,
    ): Job {
        return viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            roomIrFlow.collect { ir -> _loadedConvolverIr.value = ir }
        }
    }

    /**
     * Load an impulse response from a SAF URI. Reads the file bytes via
     * ContentResolver, decodes via [com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader],
     * and on success hands the loaded IR, its URI and its name to the engine in one act (the store follows write-behind).
     *
     * The IR is fitted to the current session output rate at load time, and re-fitted per session
     * if the session rate later changes (Iron Gift re-resamples from the
     * retained raw WAV samples automatically — no user action required).
     *
     * On entry it bumps the load generation and clears the previous load's sentence. A load superseded by a newer
     * load or a clear publishes nothing: no sentence, no IR, no save.
     *
     * The room kept is cut at the ceiling for that rate, min(131,072, floor(65,536 x 768,000 / rate)) taps
     * ([com.voxmachinaaudio.player.engine.dsp.ceiling]); the cut is stated, never silent. The loader's refusal of a
     * file stays at 262,144 frames per channel, and the byte cap is 16 MiB.
     *
     * The read, decode and publish are [runConvolverIrLoad]; the read and decode are the shared [com.voxmachinaaudio.player.engine.dsp.readAndDecode] the service's startup restore also runs.
     *
     * Errors are surfaced via [convolverLoadError] flow for the UI to render.
     */
    fun loadConvolverIr(uri: android.net.Uri, displayName: String) {
        val ctx = appContext ?: return
        val loader = convolverIrLoader ?: return
        val eng = roomEngine ?: return
        // This request is now the newest, and the last load's sentence is not this load's: bumped and cleared on Main, before the launch.
        val gen = ++convolverLoadGeneration
        _convolverLoadError.value = null
        eng.clearRoomRestoreFailure() // the pick owns the card; the restore's record is cleared, its pending flag is not
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runConvolverIrLoad(eng, loader, uri, displayName, gen, open = ctx.contentResolver::openInputStream)
        }
    }

    /**
     * The picker's load body: the shared [com.voxmachinaaudio.player.engine.dsp.readAndDecode] (read the document through [open],
     * capped at 16 MiB, then decode it), then the publish through [publishIfCurrentLoad] for [gen]. [eng] is passed explicitly, never
     * re-read from [roomEngine]. Every failure is the picker's own sentence (an open that answers null, or a throw while opening or
     * reading, is `FailureReason.UNREADABLE`), and a success marks the Apply Now overlay dirty.
     * [kotlinx.coroutines.CancellationException] is always rethrown.
     */
    private suspend fun runConvolverIrLoad(
        eng: PlaybackEngine,
        loader: com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader,
        uri: android.net.Uri,
        displayName: String,
        gen: Long,
        open: (android.net.Uri) -> java.io.InputStream?,
    ) {
        val targetRateHz = eng.currentSampleRateHz
            ?: lastKnownOutputRateHz.value
            ?: 48000
        try {
            val result = com.voxmachinaaudio.player.engine.dsp.readAndDecode(
                open = { open(android.net.Uri.parse(it)) },
                loader = loader,
                uri = uri.toString(),
                name = displayName,
                targetRateHz = targetRateHz,
                restore = false,
                storedName = null,
            )
            publishIfCurrentLoad(gen) {
                when (result) {
                    is com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Success -> {
                        // ONE engine call: the IR, its URI and its name are written together as the engine's intent, and the
                        // processor is reconciled. Nothing here persists: the store follows the intent write-behind
                        // ([bindRoomIntent]), so a save failure can never state a load failure.
                        eng.loadRoom(result.ir, displayName, uri.toString())
                        notifyHereticalDspConfigChanged() // Rebuild heretical session on IR load
                        // Mark the orchestrator dirty so the Apply Now overlay
                        // appears on the DSP screen. The engine has already
                        // hot-swapped the processor; the seek-flush drains the
                        // reservoir of pre-swap audio.
                        dspApplyOrchestrator.markDirty(DspApplyStage.CONVOLVER)
                    }
                    is com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure -> {
                        _convolverLoadError.value = result
                    }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            publishIfCurrentLoad(gen) {
                _convolverLoadError.value = com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure(
                    com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.FailureReason.UNREADABLE,
                    "I/O exception: ${t.message}",
                )
            }
        }
    }

    /**
     * The gate of a load's publishes, bound to [convolverLoadGeneration]: runs [publish] on Main only while [gen] is still
     * the newest request, and answers whether it ran. See [publishIfCurrentConvolverLoad].
     */
    private suspend fun publishIfCurrentLoad(gen: Long, publish: suspend () -> Unit): Boolean =
        publishIfCurrentConvolverLoad(gen, { convolverLoadGeneration }, publish)

    /**
     * Drop the wanted room: one call to the engine's [PlaybackEngine.clearRoom] delta act, which clears the IR, its URI and
     * its display name together and fades the active processor to dry and retires it (no-op if none); until it retires, the
     * box states the fading room, as the card does. The store follows write-behind ([bindRoomIntent]). The orchestrator dirty flag fires so the user can tap Apply Now to drain the reservoir
     * of post-convolution audio (otherwise the reservoir keeps playing
     * convolved samples for ~30 s after clearing the IR).
     */
    fun clearConvolverIr() {
        convolverLoadGeneration++  // a clear outranks a load in flight: that load is no longer the newest request
        _convolverLoadError.value = null
        val eng = roomEngine ?: return
        eng.clearRoomRestoreFailure() // the card's restore sentence goes now, as the pick's does; clearRoom below ends the restore
        viewModelScope.launch {
            eng.clearRoom()
            notifyHereticalDspConfigChanged() // Rebuild heretical session on IR clear
            dspApplyOrchestrator.markDirty(DspApplyStage.CONVOLVER)
        }
    }


    /**
     * Binds the Application-scoped [NetworkSourceCoordinator] to this ViewModel.
     *
     * Called from [MainActivity] at the same wiring point as [bindEngine].
     * The coordinator is Application-scoped and survives VM recreation; this
     * collector is scoped to [viewModelScope] and is cancelled on VM teardown.
     * The next VM recreation re-invokes [bindNetworkCoordinator] and a new
     * collector re-subscribes.
     *
     * Idempotent — re-binding cancels the prior collector ([networkBindJob]) and
     * starts a fresh one against the new coordinator. At the coordinator level the
     * call is also idempotent: if the coordinator is already started, the new
     * collector simply mirrors its live [networkSources] state.
     *
     * @param coordinator Application-scoped coordinator. Lifetime outlives this VM.
     */
    fun bindNetworkCoordinator(coordinator: NetworkSourceCoordinator) {
        networkBindJob?.cancel()
        networkBindJob = viewModelScope.launch {
            // Collects the two-lifetime aggregation
            // ([NetworkSourceCoordinator.serverRows]) rather than the DLNA-only
            // [NetworkSourceCoordinator.networkSources] — this is the seam where an
            // enrolled Subsonic entry's [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]
            // enters [_networkSources] (routing seam:
            // the coordinator/session layer picks the LibrarySource implementation —
            // [NetworkSourceCoordinator.buildEnrolledLibrarySource] does the picking;
            // this collector and everything downstream of [_networkSources] stays
            // LibrarySource-typed, unchanged). With zero enrollments,
            // [NetworkSourceCoordinator.serverRows] carries exactly [networkSources]'s
            // DLNA rows one-to-one — the output equals the DLNA list.
            coordinator.serverRows.collect { rows ->
                _networkServerRows.value = rows
                val sources = rows.map { it.source }

                // Snapshot prior source list BEFORE updating state — needed for friendly-name
                // lookup on the playback-server departure path. The prior list
                // still contains the departing server's friendly name.
                val priorSources = _networkSources.value

                _networkSources.value = sources

                // Browse-server departure.
                // If the server currently being browsed in the Streaming sub-tab departs
                // (SSDP byebye / expiry), clear navigation so the UI returns to the
                // server-selection root rather than leaving the user stranded in a
                // dead container hierarchy.
                val browsedId = _currentNetworkServerId.value
                if (browsedId != null && sources.none { it.serverId == browsedId }) {
                    clearNetworkNavigation()
                }

                // Playback-server departure: if the actively-playing server departs, emit its friendly name so the UI
                // surface (DismissibleErrorBubble overlay) can surface a transient
                // "Lost connection to {name}" notice. Uses _activeSessionServerId (not the
                // browse-server id) to correctly distinguish browse-server departure from
                // playback-server departure.
                val playingId = _activeSessionServerId.value
                if (playingId != null && sources.none { it.serverId == playingId }) {
                    val friendlyName = priorSources
                        .firstOrNull { it.serverId == playingId }
                        ?.friendlyName
                        ?: playingId
                    _serverDepartedEvent.emit(friendlyName)
                }
            }
        }
    }

    /** The tap still being mapped (see [onNetworkTrackTap]); at most one is ever pending. */
    private var networkTapJob: kotlinx.coroutines.Job? = null

    /** Ends a network tap still being mapped, so it can never start playback after a later start. */
    private fun cancelPendingNetworkTap() {
        networkTapJob?.cancel()
        networkTapJob = null
    }

    /**
     * Handles a tap on a network track row.
     *
     * Enqueues the full [allTracks] container list so that tapping a network track
     * mirrors local library behaviour (tapping a track in an album/folder enqueues the
     * whole album with the tapped track as the start position).
     *
     * The tap always proceeds to playback. Transcoded-content refusal happens at
     * stream-open in [AndroidPlaybackSourceResolver.openNetworkPipeline] with a typed
     * [ProbeFailureReason.TranscodingRejected] surfaced through the E15 error path
     * (there is no per-server Wide-tier opt-in dialog:
     * refusal is absolute).
     *
     * A failing session build surfaces at the engine layer with an honest
     * error. No fake placeholder UI.
     *
     * Called from a tap on the main thread: the list is copied here (it can be a live view of
     * a listing still paging), then mapped and searched off the main thread (it can be
     * large). Only the latest tap starts: an earlier tap still mapping is cancelled first, and
     * every other start or transport entry in this ViewModel cancels it too, so a slower
     * mapping can never start last.
     *
     * @param track The tapped [NetworkTrack] (names the server the queue is built for).
     * @param allTracks All tracks in the current container. Production callers MUST pass the
     *   full container track list; this parameter is required and has no default.
     * @param startIndex The tapped entry's position in [allTracks]. A list can hold equal tracks (a
     *   playlist that repeats a song), so the position, not a search by equality, picks the start.
     * @param scopeLabel The Now Playing scope label for the queue, or null for no label. It is set just
     *   before the start is requested, so a tap that was cancelled never changes the label.
     * @param onStarted Called on the main dispatcher once the queue start has been requested;
     *   never called for a tap that was cancelled.
     */
    fun onNetworkTrackTap(
        track: NetworkTrack,
        allTracks: List<NetworkTrack>,
        startIndex: Int,
        scopeLabel: String?,
        onStarted: () -> Unit = {},
    ) {
        val source = _networkSources.value.firstOrNull { it.serverId == track.serverId }
        val snapshot = ArrayList(allTracks)
        cancelPendingNetworkTap()
        networkTapJob = viewModelScope.launch {
            val requests = withContext(kotlinx.coroutines.Dispatchers.Default) {
                snapshot.map { t ->
                    if (source != null) t.toPlaybackRequest(source) else t.toPlaybackRequest(t.serverId)
                }
            }
            setQueueScope(scopeLabel)
            startQueuePlaybackResolved(requests, startIndex.coerceAtLeast(0))
            onStarted()
        }
    }


    /**
     * Toggle crossfeed master enable. The engine hot-swaps the processor
     * on the active session; the orchestrator dirty flag fires so the user
     * can tap Apply Now to drain the reservoir of pre-toggle content.
     */
    fun setCrossfeedEnabled(enabled: Boolean) {
        val current = _crossfeedConfiguration.value
        if (current.enabled == enabled) return
        val updated = current.copy(enabled = enabled)
        _crossfeedConfiguration.value = updated
        engine?.updateCrossfeedConfiguration(updated)
        notifyHereticalDspConfigChanged() // Rebuild heretical session on crossfeed toggle
        dspApplyOrchestrator.markDirty(DspApplyStage.CROSSFEED)
        dspSaveScope.launch { crossfeedConfigStore?.save(updated) } // the engine already holds it; outlives the ViewModel
    }

    /**
     * Change the crossfeed preset (LOW / MEDIUM / HIGH / CUSTOM). The engine builds a new
     * crossfeed processor for the new preset; the orchestrator dirty flag fires for Apply Now.
     */
    fun setCrossfeedPreset(preset: com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset) {
        val current = _crossfeedConfiguration.value
        if (current.preset == preset) return
        val updated = current.copy(preset = preset)
        _crossfeedConfiguration.value = updated
        engine?.updateCrossfeedConfiguration(updated)
        notifyHereticalDspConfigChanged() // Rebuild heretical session on crossfeed preset change
        dspApplyOrchestrator.markDirty(DspApplyStage.CROSSFEED)
        dspSaveScope.launch { crossfeedConfigStore?.save(updated) } // the engine already holds it; outlives the ViewModel
    }

    /**
     * Change the custom crossfeed voicing (cut frequency and level). It is run only
     * while the preset is CUSTOM; the engine and the orchestrator dirty flag are
     * handled as for the preset. The engine lane's running filter changes at once and
     * the non-USB lane rebuilds shortly after; Apply Now drains the audio already buffered.
     */
    fun setCrossfeedCustomVoicing(voicing: com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing) {
        val current = _crossfeedConfiguration.value
        if (current.custom == voicing) return
        val updated = current.copy(custom = voicing)
        _crossfeedConfiguration.value = updated
        engine?.updateCrossfeedConfiguration(updated)
        notifyHereticalDspConfigChanged() // Rebuild heretical session on crossfeed voicing change
        dspApplyOrchestrator.markDirty(DspApplyStage.CROSSFEED)
        dspSaveScope.launch { crossfeedConfigStore?.save(updated) } // the engine already holds it; outlives the ViewModel
    }

    /**
     * Apply Now for the crossfeed stage.
     *
     * Routes via the pure helper [chooseApplyCrossfeedRoute] over the uniform
     * 4-state [ApplyCrossfeedRoute] enum (NOT_DIRTY_NOOP / NO_CONTAMINATION_NOOP /
     * DSD_REGIME_REBUILD / ORCHESTRATOR_APPLY). Mirrors [applyConvolverNow]
     * with a 3-input predicate — `wantsContamination = masterEnabled` (no IR
     * prerequisite).
     *
     * **Live-config wantsContamination axis:** reads
     * `_crossfeedConfiguration.value.enabled` directly, NOT `crossfeedInChain.value`
     * (which is DSD-render-blind). Orchestrator path still uses
     * `crossfeedInChain.value` for `inChain` under PCM; only the DSD branch
     * consumes live config.
     */
    fun applyCrossfeedNow() {
        val eng = engine ?: return
        val session = sessionConditionsFlow.value
        val crossfeedDirty = dspApplyOrchestrator.isDirty(DspApplyStage.CROSSFEED)
        val masterEnabled = _crossfeedConfiguration.value.enabled
        when (chooseApplyCrossfeedRoute(session, crossfeedDirty, masterEnabled)) {
            ApplyCrossfeedRoute.NOT_DIRTY_NOOP -> return
            ApplyCrossfeedRoute.NO_CONTAMINATION_NOOP -> {
                dspApplyOrchestrator.markClean(DspApplyStage.CROSSFEED)
                return
            }
            ApplyCrossfeedRoute.DSD_REGIME_REBUILD -> {
                eng.requestRegimeRebuild(reason = "Crossfeed apply on DSD transport")
                dspApplyOrchestrator.markClean(DspApplyStage.CROSSFEED)
            }
            ApplyCrossfeedRoute.ORCHESTRATOR_APPLY -> {
                val pacing = eng.playbackDiagnostics.value.pacing ?: return
                val outputRate = eng.currentSampleRateHz ?: return
                val inChain = crossfeedInChain.value
                dspApplyOrchestrator.applyNow(
                    stage = DspApplyStage.CROSSFEED,
                    session = session,
                    inChain = inChain,
                    currentTrackOutputFrames = pacing.trackDeployedFrames,
                    outputSampleRateHz = outputRate,
                )
            }
        }
    }


    /**
     * Toggle auditory compensation master enable. The engine hot-swaps the processor
     * on the active session; the orchestrator dirty flag fires so the user
     * can tap Apply Now to drain the reservoir of pre-toggle content.
     */
    fun setAuditoryCompEnabled(enabled: Boolean) {
        val current = _auditoryCompConfiguration.value
        if (current.enabled == enabled) return
        val updated = current.copy(enabled = enabled)
        _auditoryCompConfiguration.value = updated
        engine?.updateAuditoryCompConfiguration(updated)
        notifyHereticalDspConfigChanged() // Rebuild heretical session on auditory-comp toggle
        dspApplyOrchestrator.markDirty(DspApplyStage.AUDITORY_COMP)
        dspSaveScope.launch { auditoryCompConfigStore?.save(updated) } // the engine already holds it; outlives the ViewModel
    }

    /**
     * Change the auditory compensation reference listening level in dB SPL.
     * The engine hot-swaps the shelving coefficients; the orchestrator dirty
     * flag fires for Apply Now.
     */
    fun setAuditoryCompReferenceLevel(referenceLevelDb: Float) {
        val current = _auditoryCompConfiguration.value
        if (current.referenceLevelDb == referenceLevelDb) return
        val updated = current.copy(referenceLevelDb = referenceLevelDb)
        _auditoryCompConfiguration.value = updated
        engine?.updateAuditoryCompConfiguration(updated)
        notifyHereticalDspConfigChanged() // Rebuild heretical session on auditory-comp level change
        dspApplyOrchestrator.markDirty(DspApplyStage.AUDITORY_COMP)
        dspSaveScope.launch { auditoryCompConfigStore?.save(updated) } // the engine already holds it; outlives the ViewModel
    }


    /**
     * Release the tempered slider at [notch] (an `Int`, 0 … `TemperedConstants.NOTCHES`). The engine holds the
     * value; the publication re-resolves at the next join or reset site, and the stage goes dirty so
     * [applyTemperedNow] makes it heard. Rapid releases: the last writer wins (the engine holds one value). The
     * BassPrint surface feeds it through [temperedMirror].
     */
    fun setTemperedSlider(notch: Int) {
        val eng = engine ?: return
        if (eng.temperedSlider == notch.coerceIn(0, com.voxmachinaaudio.player.audio.tempered.TemperedConstants.NOTCHES)) return
        eng.setTemperedSlider(notch)
        dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)
    }

    /**
     * Apply Now for the tempered stage, routed by [chooseApplyTemperedRoute]: a DSD source rebuilds its regime (the
     * demotion is re-decided, LB3); a PCM session rewinds 100 ms, a mid-track reset site with the 10 ms fade. A paused
     * session stays paused (the rewind and the rebuild both keep the pause).
     */
    fun applyTemperedNow() {
        val eng = engine ?: return
        val session = sessionConditionsFlow.value
        val route = chooseApplyTemperedRoute(
            session = session,
            dirty = dspApplyOrchestrator.isDirty(DspApplyStage.TEMPERED),
            sourceIsDsd = eng.activeSourceIsDsd,
            heretical = _fidelityPolicy.value.isHeretical(),
        )
        when (route) {
            ApplyTemperedRoute.NOT_DIRTY_NOOP -> return
            ApplyTemperedRoute.NO_STAGE_NOOP -> dspApplyOrchestrator.markClean(DspApplyStage.TEMPERED)
            ApplyTemperedRoute.HERETICAL_REBUILD -> {
                // The heretical lane's stage is built at create, so a release is a settled rebuild at the
                // position (275 ms after the last release; the pause is kept; "rebuilding at position" is shown for the gap), as the heretical EQ's is.
                // `refreshGain`'s passthrough→float rebuild is not used. The gap is accepted as the heretical EQ's own.
                // The stage is cleaned only when the rebuild was DISPATCHED; a release the service could not take stays dirty and the diagnostics
                // collector's retry (the USB lane's idiom) re-attempts it, so the "Taking effect" label is never left claiming a rebuild that was never sent. A session
                // whose dry reason is NO_LIBRARY_TRACK (a source with no library row, independent of the notch) is not rebuilt: a gapped rebuild there would change nothing
                // (the readout's applying signal is masked for it, [deriveBenedictionReadout]); every other session rebuilds.
                val dryReason = hereticalStageTruthOf(_pipelineDiagnostics.value)?.dryReason
                if (dryReason == "NO_LIBRARY_TRACK" || notifyHereticalDspConfigChanged()) {
                    dspApplyOrchestrator.markClean(DspApplyStage.TEMPERED)
                }
            }
            ApplyTemperedRoute.DSD_REGIME_REBUILD -> {
                // The restart's position is real only once a frame has flowed (a just-restarted session reads 0 until
                // its seek lands). Until then the stage stays dirty and the retry collector applies it on a later snapshot.
                val pacing = eng.playbackDiagnostics.value.pacing
                if (pacing == null || pacing.firstFrameArrivalMs == null) return
                // Clean BEFORE the restart: the restart runs inline, and a retry collector resumed inside it (a diagnostics
                // publish during the stop) then finds the stage clean and sends no second restart. A restart that could not
                // be dispatched (no session spec) re-marks the stage dirty, so the retry collectors re-attempt it. A release
                // made during the rebuild is re-marked by the check on the new session's first snapshot.
                dspApplyOrchestrator.markClean(DspApplyStage.TEMPERED)
                if (!eng.requestRegimeRebuild(reason = "Tempered stage apply on a DSD source")) {
                    dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)
                }
            }
            ApplyTemperedRoute.ORCHESTRATOR_APPLY -> {
                val pacing = eng.playbackDiagnostics.value.pacing ?: return
                val outputRate = eng.currentSampleRateHz ?: return
                dspApplyOrchestrator.applyNow(
                    stage = DspApplyStage.TEMPERED,
                    session = session,
                    inChain = true,
                    currentTrackOutputFrames = pacing.trackDeployedFrames,
                    outputSampleRateHz = outputRate,
                )
            }
        }
    }


    /** Persists the toggle and the remembered notch; constructed in [bindBenediction]. */
    private var temperedPreferenceStore: com.voxmachinaaudio.player.persistence.TemperedPreferenceStore? = null

    /**
     * The pure mirror of the toggle and the notch (see [TemperedSliderMirror]): the surface's source of truth and the
     * engine's feed, which is [setTemperedSlider] of `enabled AND gate-open ? notch : 0` (the gate is the source term; see
     * [TemperedSliderMirror]). It holds the feed until the persisted pair is seeded, so no commit can erase the sibling.
     * The failed-read fallbacks of the seed (`eng.temperedSlider > 0`, `takeIf { it > 0 }`) read the engine's field, which is 0 while the gate is closed: on an
     * unreadable store under a closed gate the mirror seeds the toggle off for the session (the store is untouched).
     */
    private val temperedMirror = TemperedSliderMirror { effective -> setTemperedSlider(effective) }

    /** The Benediction's toggle (false = off). */
    val temperedEnabled: StateFlow<Boolean> = temperedMirror.enabled

    /** The Benediction's remembered notch, 1 … 10; it survives the toggle. */
    val temperedNotch: StateFlow<Int> = temperedMirror.notch


    /**
     * The gate's state for the surface and the readout ([benedictionGateOf]: the source in force and the path; the ONE predicate,
     * [com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.gateOpen]). Seeded synchronously at bind; NOT_LOUDNESS (the source's default state) until then.
     */
    private val _benedictionGate = MutableStateFlow(BenedictionGate.NOT_LOUDNESS)
    internal val benedictionGate: StateFlow<BenedictionGate> = _benedictionGate.asStateFlow()

    /**
     * Whether BassPrint's level cost can be returned right now: the loudness source is live and a sink carries it
     * ([benedictionGiveBackCanFlow], derived from the engine's live selectors, never latched). True until the selectors are
     * first read, so no note shows before they are known.
     */
    private val _benedictionGiveBackCanFlow = MutableStateFlow(true)
    val benedictionGiveBackCanFlow: StateFlow<Boolean> = _benedictionGiveBackCanFlow.asStateFlow()

    private val _benedictionReadout = MutableStateFlow(BenedictionReadout.EMPTY)

    /**
     * The heard-track line and the "applying" signal, re-derived on every tick from the displayed
     * resolution and its stamped notch, the live toggle and the session; nothing in it is latched.
     */
    internal val benedictionReadout: StateFlow<BenedictionReadout> = _benedictionReadout.asStateFlow()

    /**
     * The toggle's flip: commit it (mirror, then the store) and apply it at once through [applyTemperedNow] ("No
     * button"). Off hands the engine notch 0; the remembered notch is untouched.
     */
    fun setTemperedEnabled(enabled: Boolean) {
        temperedMirror.commitEnabled(enabled)
        viewModelScope.launch { temperedPreferenceStore?.setEnabled(enabled) }
        applyTemperedNow()
    }

    /** The slider's release at [notch] (clamped to 1 … 10): commit it (mirror, then the store) and apply it at once. */
    fun setTemperedNotch(notch: Int) {
        val clamped = temperedMirror.commitNotch(notch)
        viewModelScope.launch { temperedPreferenceStore?.setNotch(clamped) }
        applyTemperedNow()
    }

    /**
     * Apply Now for the auditory compensation stage.
     *
     * Routes via the pure helper [chooseApplyAuditoryCompRoute] over the
     * uniform 4-state [ApplyAuditoryCompRoute] enum. Mirrors [applyCrossfeedNow].
     *
     * **Shared-button seam:** EqScreen's shared bottom button fires
     * both `onApplyEq` + `onApplyAuditoryComp`. The NOT_DIRTY_NOOP arm mirrors
     * EQ's — when only `eqDirty=true` and `!auditoryCompDirty`, this branch
     * returns without dispatching a duplicate rebuild.
     *
     * **Live-config wantsContamination axis:** reads
     * `_auditoryCompConfiguration.value.enabled` directly. Orchestrator path
     * still uses `auditoryCompInChain.value` for `inChain` under PCM.
     */
    fun applyAuditoryCompNow() {
        val eng = engine ?: return
        val session = sessionConditionsFlow.value
        val auditoryCompDirty = dspApplyOrchestrator.isDirty(DspApplyStage.AUDITORY_COMP)
        val masterEnabled = _auditoryCompConfiguration.value.enabled
        when (chooseApplyAuditoryCompRoute(session, auditoryCompDirty, masterEnabled)) {
            ApplyAuditoryCompRoute.NOT_DIRTY_NOOP -> return
            ApplyAuditoryCompRoute.NO_CONTAMINATION_NOOP -> {
                dspApplyOrchestrator.markClean(DspApplyStage.AUDITORY_COMP)
                return
            }
            ApplyAuditoryCompRoute.DSD_REGIME_REBUILD -> {
                eng.requestRegimeRebuild(reason = "Auditory comp apply on DSD transport")
                dspApplyOrchestrator.markClean(DspApplyStage.AUDITORY_COMP)
            }
            ApplyAuditoryCompRoute.ORCHESTRATOR_APPLY -> {
                val pacing = eng.playbackDiagnostics.value.pacing ?: return
                val outputRate = eng.currentSampleRateHz ?: return
                val inChain = auditoryCompInChain.value
                dspApplyOrchestrator.applyNow(
                    stage = DspApplyStage.AUDITORY_COMP,
                    session = session,
                    inChain = inChain,
                    currentTrackOutputFrames = pacing.trackDeployedFrames,
                    outputSampleRateHz = outputRate,
                )
            }
        }
    }


    /**
     * Notify the heretical pipeline that a DSP *processor* config has changed and a session
     * rebuild is needed to make it audible.
     *
     * ## What this covers
     *
     * EQ, crossfeed, auditory-comp, convolver (including loaded-IR changes). These are
     * built-once at session-create time in [HereticalSessionFactory]; a mid-track toggle
     * has no effect without a restart. This method triggers that restart.
     *
     * ## What this does NOT cover
     *
     * Gain parameters (ReplayGain, digital volume, channel balance) are applied live via
     * [HereticalGainStage]'s [AtomicReference] and do NOT require a rebuild. Do NOT call
     * this method for gain-only changes.
     *
     * ## Debounce
     *
     * A 275 ms idle debounce is applied before the rebuild fires (via
     * [PlaybackService.requestHereticalRebuildForDspChange]). A rapid slider drag
     * (e.g. EQ band, auditory-comp level) therefore produces ONE rebuild on slider
     * release rather than one per change event. A brief audible gap per settled change
     * is acceptable on the heretical route — seamless hot-swap is NOT required here.
     *
     * ## Guard
     *
     * No-op when [_fidelityPolicy] is not in the heretical family (HERETICAL or PENITENT).
     * The service-side [PlaybackService.requestHereticalRebuildForDspChange] carries its own
     * [outputOwner] guard as a belt-and-suspenders defense.
     *
     * Returns whether the settled rebuild was DISPATCHED (the debounce armed): false for a policy outside the heretical family or with the service not yet bound
     * The tempered stage's Apply Now keeps its dirty flag on false, so its retry collector re-attempts it; every other caller ignores the value.
     */
    private fun notifyHereticalDspConfigChanged(): Boolean {
        if (!_fidelityPolicy.value.isHeretical()) return false // Covers heretical family
        val svc = playbackService ?: return false
        hereticalDspRebuildDebounceJob?.cancel()
        hereticalDspRebuildDebounceJob = viewModelScope.launch {
            delay(275L) // Settle window — rapid slider drag → one rebuild on release
            svc.requestHereticalRebuildForDspChange()
        }
        return true
    }


    /**
     * Single gated entry point for every prune-capable library sync launch in
     * this class: the durable in-flight-swap marker recovery pass MUST complete
     * before the FIRST prune-capable sync ever runs.
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.sync]'s
     * `deleteFilesystemByIds` and
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.fullRescan]'s
     * `deleteAll` both prune — a crash-orphaned temp from a PRIOR process run
     * reached by ANY of them, ungated, risks permanent loss. Every prune-capable
     * launch is routed through this ONE helper: [bindLibrarySync]'s two
     * `syncAndResolveArt()` launches, [rescanLibrary], [refreshLibrary], the
     * 3-arg [onLibraryRootGranted] novel-grant escalation,
     * [triggerRescanWithPermissionGate], and [onPermissionGateResolved] (both of
     * its own two launch sites). [LibrarySyncManager] itself remains deliberately
     * untouched — the barrier lives entirely at this caller boundary, exactly per
     * [SwapMarkerRecoveryGate]'s own "Seam choice" note.
     *
     * [SwapMarkerRecoveryGate.ensureRecovered] is memoized process-wide (the
     * real recovery pass runs exactly once) — awaiting it here on every call
     * is a free no-op once the first caller across the whole process has
     * already completed it, so gating every site costs nothing once warm.
     *
     * **Every prune-capable sync launch in this class MUST route through
     * this helper — never a direct `viewModelScope.launch(Dispatchers.IO) {
     * ...sync()/fullRescan()... }` anywhere else in [PlaybackViewModel].**
     *
     * [context] is nullable to cover the (practically unreachable, but not
     * provably impossible) case of a caller firing before [bindService] has
     * ever run and captured [appContext] — [rescanLibrary] and the 3-/0-arg
     * [onLibraryRootGranted] overloads take no `Context` parameter of their
     * own and fall back to that field. **`block` is always launched and run
     * regardless** — several callers (e.g. [rescanLibrary]) carry their own
     * `try/finally` inside `block` that clears [_rescanInFlight] on
     * completion; silently short-circuiting before ever launching on a null
     * `context` would strand that flag `true` forever, permanently disabling
     * the Refresh/Rescan UI over a hazard this narrow. On a null `context`
     * this instead logs loudly and proceeds WITHOUT the [SwapMarkerRecoveryGate]
     * await — never worse than an unconditionally ungated launch — rather than
     * trade a vanishingly-rare startup race for a guaranteed, permanent UI defect.
     *
     * **Why that ungated fallback is nonetheless inert-BY-DESIGN, not merely
     * by coincidence.** [appContext] is
     * captured in [bindService] in the SAME synchronous assignment block that
     * assigns [librarySyncManager]; so on any path where [appContext] is still
     * null, [librarySyncManager] is ALSO still null and every prune-capable
     * `block` here — each of which reaches the destructive op via
     * `librarySyncManager?.…` — short-circuits to a no-op. The null-context
     * branch can therefore never actually run a prune while skipping recovery.
     * **This co-assignment is a load-bearing invariant: a future refactor that
     * captures [appContext] earlier than [librarySyncManager] MUST also gate
     * this branch, or it reopens the exact race this barrier closes.**
     */
    private fun launchRecoveredSync(context: Context?, block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (context != null) {
                com.voxmachinaaudio.player.data.enrichment.writeback.SwapMarkerRecoveryGate.ensureRecovered(context)
            } else {
                android.util.Log.e(
                    "PlaybackViewModel",
                    "launchRecoveredSync: no Context available yet (called before bindService captured " +
                        "appContext) -- proceeding WITHOUT the SwapMarkerRecoveryGate await for this one " +
                        "call; block()'s own try/finally must still run",
                )
            }
            block()
        }
    }

    fun rescanLibrary() {
        // This entry point participates in the single-flight in-flight flag: an ungated
        // `fullRescan()` launch here would let the enablement-state UI lie about in-flight
        // state when the post-permission-grant back-path (MainActivity:1265, :1289)
        // fired while a Refresh tap concurrently passed its own CAS. Routing through
        // the flag is observable to the UI only — user behavior unchanged because
        // the flag is `false` at every entry to this function (reset at :8546
        // before the user leaves for system Settings).
        if (!_rescanInFlight.compareAndSet(false, true)) return
        launchRecoveredSync(appContext) {
            try {
                librarySyncManager?.fullRescan()
            } finally {
                _rescanInFlight.value = false
            }
        }
    }

    // Action-time permission gate: it gates user-initiated rescan (`fullRescan()`)
    // and remains load-bearing for that flow.

    /**
     * Enumerates the permissions required by the user-initiated rescan flow, scoped
     * to API level. Used as items in [PermissionGateState] and the cascade iteration
     * order.
     */
    enum class RequiredPermission {
        /** READ_EXTERNAL_STORAGE — required on API ≤ 32. */
        READ_EXTERNAL_STORAGE,
        /** READ_MEDIA_AUDIO — required on API ≥ 33. */
        READ_MEDIA_AUDIO,
    }

    /**
     * Result returned by [triggerRescanWithPermissionGate].
     */
    sealed class RescanResult {
        /** Gate passed, fullRescan() launched. */
        object Started : RescanResult()
        /** Gate is already in-flight (double-tap guard). */
        object AlreadyInFlight : RescanResult()
        /** User declined at least one required permission; library unchanged. */
        data class RefusedPermissionsMissing(val missing: Set<RequiredPermission>) : RescanResult()
    }

    /**
     * UI state for the permission gate dialog. Consumed by [StoragePermissionGateDialog].
     */
    sealed class PermissionGateState {
        /** No gate dialog visible. */
        object Idle : PermissionGateState()
        /** Primary gate dialog: user must grant one or more permissions. */
        data class NeedsPermissions(val missing: Set<RequiredPermission>) : PermissionGateState()
        /** Second-state dismiss dialog: grant cascade completed but some are still missing. */
        data class StillMissing(val missing: Set<RequiredPermission>) : PermissionGateState()
    }

    /**
     * In-flight guard for double-tap on rescan entry points (Library "Perform the Rite",
     * Settings "Rescan Library", Settings "Refresh Library", and the post-permission-grant
     * back-path via [rescanLibrary]).
     *
     * Backed by [MutableStateFlow] (rather than `AtomicBoolean`) to expose in-flight state
     * to Compose collectors via the public [rescanInFlight] projection — required by
     * the enablement-state UI ([isRefreshEnabled], [isRescanEnabled]).
     * CAS semantics preserved on `MutableStateFlow.compareAndSet`.
     */
    private val _rescanInFlight = MutableStateFlow(false)
    val rescanInFlight: StateFlow<Boolean> = _rescanInFlight.asStateFlow()

    private val _permissionGateState = MutableStateFlow<PermissionGateState>(PermissionGateState.Idle)
    /** Observed by [StoragePermissionGateDialog] Composable to drive dialog visibility. */
    val permissionGateState: StateFlow<PermissionGateState> = _permissionGateState.asStateFlow()

    /**
     * Called by the two user-initiated rescan entry points (Library "Perform the Rite" and
     * Settings "Rescan Library"). Evaluates required permissions at call time; if any are
     * missing, drives [permissionGateState] to show the gate dialog and suspends until the
     * user resolves it via [onPermissionGateResolved]. If all permissions are held, launches
     * fullRescan() immediately.
     *
     * Single-flight: double-taps return [RescanResult.AlreadyInFlight] immediately.
     *
     * The cascade is driven from the UI layer (MainActivity) via [permissionGateState] —
     * the ViewModel drives state, the Activity drives permission prompts, and reports
     * back via [onPermissionGateResolved].
     */
    fun triggerRescanWithPermissionGate(context: android.content.Context): RescanResult {
        if (!_rescanInFlight.compareAndSet(false, true)) {
            return RescanResult.AlreadyInFlight
        }
        val missing = computeMissingPermissions(context)
        return if (missing.isEmpty()) {
            launchRecoveredSync(context) {
                try {
                    librarySyncManager?.fullRescan()
                } finally {
                    _rescanInFlight.value = false
                }
            }
            RescanResult.Started
        } else {
            _permissionGateState.value = PermissionGateState.NeedsPermissions(missing)
            RescanResult.Started  // dialog shown; gate in-flight until resolved
        }
    }

    /**
     * Called by MainActivity when the permission cascade completes (all grants resolved
     * or user cancelled). Re-evaluates permissions; if all granted, launches fullRescan();
     * if any still missing, transitions to [PermissionGateState.StillMissing].
     *
     * **Flag ownership:**
     * each `fullRescan()` launch carries its own `try/finally` that clears
     * `_rescanInFlight` on completion. This makes the in-flight flag truthful for
     * the duration of the rescan — `isRefreshEnabled` / `isRescanEnabled` stay
     * `false` until the launched work actually finishes. Clearing
     * the flag in this function's outer `finally` immediately on entry to
     * `Idle` would re-enable the enablement UI while `fullRescan()` was still
     * running:
     * Refresh and Rescan would re-light mid-scan, allowing a second
     * caller to CAS-acquire the flag and queue a redundant scan behind LSM mutex.
     * The `StillMissing` branch keeps the flag held (gate dialog still open;
     * `dismissPermissionGate()` clears it).
     */
    fun onPermissionGateResolved(context: android.content.Context, userGrantedAll: Boolean) {
        if (!userGrantedAll) {
            val stillMissing = computeMissingPermissions(context)
            if (stillMissing.isEmpty()) {
                // User said "cancel" but permissions were already granted somehow — proceed.
                _permissionGateState.value = PermissionGateState.Idle
                launchRecoveredSync(context) {
                    try {
                        librarySyncManager?.fullRescan()
                    } finally {
                        _rescanInFlight.value = false
                    }
                }
            } else {
                _permissionGateState.value = PermissionGateState.StillMissing(stillMissing)
                // flag stays true; dismissPermissionGate() / cancelPermissionGate() will clear it.
            }
            return
        }
        val stillMissing = computeMissingPermissions(context)
        if (stillMissing.isEmpty()) {
            _permissionGateState.value = PermissionGateState.Idle
            launchRecoveredSync(context) {
                try {
                    librarySyncManager?.fullRescan()
                } finally {
                    _rescanInFlight.value = false
                }
            }
        } else {
            _permissionGateState.value = PermissionGateState.StillMissing(stillMissing)
            // flag stays true; dismissPermissionGate() will clear it.
        }
    }

    /** Called when the second-state "still missing" dialog is dismissed by the user. */
    fun dismissPermissionGate() {
        _permissionGateState.value = PermissionGateState.Idle
        _rescanInFlight.value = false
    }

    /** Called when the primary gate dialog is cancelled without attempting grants. */
    fun cancelPermissionGate() {
        _permissionGateState.value = PermissionGateState.Idle
        _rescanInFlight.value = false
    }

    /**
     * Compute the set of permissions required for the user-initiated rescan flow but
     * not yet granted. Evaluated freshly at each call — reads OS state directly.
     *
     * The cascade lists only
     * runtime permissions (RES on API ≤ 32, RMA on API ≥ 33).
     */
    fun computeMissingPermissions(context: android.content.Context): Set<RequiredPermission> {
        val missing = linkedSetOf<RequiredPermission>()
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            // API ≤ 32: need READ_EXTERNAL_STORAGE (runtime permission)
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.READ_EXTERNAL_STORAGE
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                missing += RequiredPermission.READ_EXTERNAL_STORAGE
            }
        } else {
            // API ≥ 33: need READ_MEDIA_AUDIO (runtime).
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.READ_MEDIA_AUDIO
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                missing += RequiredPermission.READ_MEDIA_AUDIO
            }
        }
        return missing
    }

    // Soft-rescan ("Refresh Library")

    /**
     * Backing flow for the API-aware permission state observed by the Refresh enablement
     * UI. Updated by [refreshPermissionState] (called by MainActivity on `ON_RESUME` and
     * after every permission-gate resolution). Defaults to `false`; first `ON_RESUME`
     * after ViewModel construction flips it to truth.
     */
    private val _hasRequiredPermissions = MutableStateFlow(false)

    /**
     * Recompute the required-permission state. Called by MainActivity on `ON_RESUME`
     * (catches permissions revoked via system Settings outside the gate flow) and
     * after permission-gate resolutions.
     */
    fun refreshPermissionState(context: Context) {
        _hasRequiredPermissions.value = computeMissingPermissions(context).isEmpty()
    }

    /**
     * Refresh enablement: true iff required runtime permissions are held AND no rescan
     * (Refresh or Rescan) is currently in flight. Drives the Settings "Refresh Library"
     * row's clickable + visual state. Disabled-when-prerequisites-unmet is doctrinal —
     * Refresh is the "do the normal thing" affordance and never prompts for permission.
     */
    val isRefreshEnabled: StateFlow<Boolean> = combine(
        rescanInFlight,
        _hasRequiredPermissions,
    ) { inFlight, perms -> perms && !inFlight }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * Rescan enablement: true iff no rescan/refresh is currently in flight. Permission
     * state is intentionally NOT part of this gate — Rescan remains the "fix at all
     * costs" hammer and routes through [triggerRescanWithPermissionGate]'s prompt flow
     * when permissions are missing.
     */
    val isRescanEnabled: StateFlow<Boolean> = rescanInFlight
        .map { !it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    /**
     * Soft-rescan entry point ("Refresh Library"). Calls [librarySyncManager]'s
     * incremental [com.voxmachinaaudio.player.data.LibrarySyncManager.sync] —
     * NOT [com.voxmachinaaudio.player.data.LibrarySyncManager.fullRescan].
     *
     * **Deferred-art semantics (intentional)**: `sync()` indexes new tracks but does
     * NOT call `syncAndResolveArt()`. Album art for newly-arrived tracks remains
     * unresolved until the next observer-driven or boot-time `syncAndResolveArt()`
     * cycle. Folding art-resolution in would extend the in-flight scan window and
     * defeat the "lighter than Rescan" affordance the ladder declares. Future
     * maintainers MUST NOT "fix" this by upgrading the call.
     *
     * Defence-in-depth guards: re-checks permissions and CAS-acquires the in-flight
     * flag. The UI should not have offered the tap if either precondition was unmet,
     * but a state-flow lag window is possible.
     */
    fun refreshLibrary(context: Context) {
        if (computeMissingPermissions(context).isNotEmpty()) return
        if (!_rescanInFlight.compareAndSet(false, true)) return
        launchRecoveredSync(context) {
            try {
                librarySyncManager?.sync()
            } finally {
                _rescanInFlight.value = false
            }
        }
    }

    // Per-tree SAF observer lifecycle hooks the LibraryRoots UI calls into.
    // No-op if the manager has not been attached yet.

    /**
     * Persists a newly-granted SAF root and then escalates LOCALLY to
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.fullRescan] on the
     * novel-grant path.
     *
     * Runs the [com.voxmachinaaudio.player.data.db.LibraryRootDao.add] write on
     * [viewModelScope] (IO dispatcher) so it survives dialog dismissal mid-flight —
     * a [androidx.compose.runtime.rememberCoroutineScope]-hosted write would be
     * cancelled if the user navigates away between the OS grant callback and the
     * coroutine resumption.
     *
     * Duplicate short-circuit:
     * the escalation is inlined here rather
     * than chaining to the parameterless overload, so the duplicate-add path
     * (`add()` returns -1L from `OnConflictStrategy.IGNORE`) full-short-circuits
     * with no observer refresh and no sync. Novel-grant path runs
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.refreshSafObservers]
     * + [com.voxmachinaaudio.player.data.LibrarySyncManager.fullRescan] under
     * the cross-leg scope predicate.
     *
     * DAO write runs on viewModelScope (survives
     * dialog dismissal mid-flight); launcher choreography deduplicated.
     */
    fun onLibraryRootGranted(uri: String, displayName: String, authority: String) {
        viewModelScope.launch(grantIoDispatcher) {
            // Resolve volumeUuid before DAO write.
            // UUID resolution is internal to this method; the 3-arg signature is unchanged.
            //
            // Step 1+2: extract the rootDocId's leading segment via
            // pure-string parsing in SafTreeUriParsing, not
            // DocumentsContract.getTreeDocumentId(Uri.parse(uri)) wrapped in runCatching:
            // both calls are unmocked Android framework statics in JVM unit tests and would silently
            // degrade every UUID-resolution test path to null. The pure helper gives
            // JVM-test parity with production behaviour.
            val extractedSegment = com.voxmachinaaudio.player.data.saf
                .SafTreeUriParsing.extractVolumeSegment(uri)

            // Step 3: look up the mounted StorageVolume by UUID. Non-UUID segment shapes
            // (e.g. "primary", "root") never match any StorageVolume.uuid → null result
            // is correct per UUID-null-first-class discipline.
            val resolvedUuid: String? = if (extractedSegment != null) {
                storageVolumeProvider?.getStorageVolumes()
                    ?.firstOrNull { it.uuid == extractedSegment }
                    ?.uuid
            } else null

            // Aggressive duplicate short-circuit.
            // The novelty-decision lives where
            // the novelty-signal exists (add() return value under OnConflictStrategy.IGNORE
            // returns -1L on a duplicate). Novel grant → refresh observers + fullRescan;
            // duplicate add → monotone back-fill path.
            val dao = libraryRootDao
            // Step 4a: new-grant path — construct LibraryRootEntity with resolved UUID.
            val addResult = dao?.add(
                com.voxmachinaaudio.player.data.db.LibraryRootEntity(
                    treeUri = uri,
                    displayName = displayName,
                    authority = authority,
                    grantedAt = System.currentTimeMillis(),
                    volumeUuid = resolvedUuid,
                ),
            ) ?: -1L
            if (addResult > 0L) {
                // Novel grant: observers + full rescan.
                librarySyncManager?.refreshSafObservers()
                launchRecoveredSync(appContext) { librarySyncManager?.fullRescan() }
            } else {
                // Step 4b: existing-row path — back-fill UUID under monotone discipline.
                // Only write if resolvedUuid is non-null (null → transient failure; leave
                // any existing UUID intact). UUID_A→UUID_B case: grant-time writes only;
                // re-grant overwrite conflicts are a sync-time concern.
                // At grant-time the simplest monotone-safe behaviour is: only update when
                // the resolved UUID is non-null (avoids null-overwrite of a prior value).
                if (resolvedUuid != null) {
                    dao?.updateVolumeUuid(uri, resolvedUuid)
                }
            }
        }
    }

    /**
     * Fires a bulk-additive [com.voxmachinaaudio.player.data.LibrarySyncManager.syncAndResolveArt]
     * after registering SAF observers for all currently-persisted roots.
     *
     * **Additive, not destructive.** Granting a new tree must not wipe the art
     * cache or rows from previously-granted trees. `syncAndResolveArt` runs the
     * three-way diff against existing state and folds in only the new tree's audio.
     * `fullRescan` would re-extract every track in every tree and re-decode every
     * art file — correct for a forced rebuild, but destructive for an additive event.
     *
     * The parameterless overload does NOT receive `(uri, displayName, authority)` —
     * the 3-arg overload [onLibraryRootGranted(String, String, String)] is the
     * entry point for DAO writes from UI grant callbacks.
     *
     * The 3-arg overload no
     * longer chains to this overload. The novel-grant path inlines its escalation
     * (refresh observers + `fullRescan`) directly under the `add() > 0L` gate, and
     * duplicate-add short-circuits entirely with no chain. This overload remains
     * the steady-state observer-driven entry point for callers other than the
     * grant-add path (additive sync, NOT fullRescan).
     *
     * Grant-add owns its own tail; this overload serves observer-driven syncs only.
     */
    fun onLibraryRootGranted() {
        librarySyncManager?.refreshSafObservers()
        // The grant-add path no
        // longer chains here. This overload remains the steady-state observer-driven
        // entry point — refresh SAF observers + additive sync (NOT fullRescan).
        // Additive sync is correct for the steady-state path: callers re-entering
        // here after an observer fire do not want the destructive art-cache wipe
        // of fullRescan.
        //
        // Currently UNWIRED in production (no MainActivity call site)
        // — gated anyway via [launchRecoveredSync] so a
        // future caller cannot silently reopen the ordering gap this class's
        // sibling call sites are closed for.
        launchRecoveredSync(appContext) { librarySyncManager?.syncAndResolveArt() }
    }

    /**
     * Dispatches the per-tree revoke choreography on [viewModelScope] so it survives
     * Activity destruction.
     *
     * The choreography (observer unregister → DAO remove → persistable-permission
     * release → cascade-delete songs + dir-cache rows) lives entirely in
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.revokeLibraryRoot].
     * Running on a Composable's `rememberCoroutineScope` was dangerous: navigation
     * away cancels that scope, which would release the persistable permission but
     * leave FS rows under the revoked tree as orphans in the database.
     *
     * Revoke is per-tree cascade choreography on [viewModelScope]
     * (survives Activity destruction); grant fires bulk-additive sync via
     * [onLibraryRootGranted] (preserves other trees' state).
     */
    fun onLibraryRootRevoked(treeUri: String) {
        // Revoke choreography lives in LibrarySyncManager.revokeLibraryRoot
        // so it runs on viewModelScope (survives Activity destruction) instead of
        // the Composable's rememberCoroutineScope (cancelled on navigation away).
        // Composable scope cancellation mid-revoke would release the persistable
        // permission but leave FS rows under the revoked tree as orphans.
        viewModelScope.launch(Dispatchers.IO) {
            librarySyncManager?.revokeLibraryRoot(treeUri)
        }
    }


    override fun onCleared() {
        super.onCleared()
        // Lifetime discipline.
        // Signal-only (not the awaited cancelAssayAsync path): viewModelScope
        // is being torn down concurrently with this call, so a coroutine
        // launched here has no reliability guarantee of running to
        // completion. That is acceptable here specifically — unlike a
        // track-change cancel, ViewModel teardown has no "next track"
        // session-init racing the assay's native teardown; the assay
        // thread's own AssayDecodeDriver.run() still quiesces its pipeline
        // via stopAndJoin() internally once it observes the cancel flag,
        // it simply may do so slightly after this function returns.
        signalAssayCancel()
        librarySyncManager?.unregisterObserver()
        engine = null
        musicRepository = null
        librarySyncManager = null
        libraryRootDao = null
        playbackService = null
        songDao = null
        // The bindService mirror collectors cancel automatically via viewModelScope teardown.
        // Null out ALL of their Job references for cleanliness and uniform treatment (no
        // functional effect — cancellation already propagates through scope teardown).
        sleepTimerMirrorJob = null
        roomIntentMirrorJob = null
        roomIrMirrorJob = null
        roomPersistJob = null
        roomEngine = null
        selectedPolicyMirrorJob = null
        pipelineDiagMirrorJob = null
        hereticalRouteSettledMirrorJob = null
        hereticalRouteSelectionMirrorJob = null
        hereticalRowsMirrorJob = null
    }
}

/**
 * Pure helper: compute the `inChain` argument for EQ's `applyNow` call.
 *
 * charter.D5 symmetry: Apply Now must surface on BOTH
 * EQ enable AND disable transitions, because the reservoir holds
 * stale-relative-to-intent audio in either direction (filtered when disabled,
 * unfiltered when enabled). The predicate asks "can a flush have an audible
 * effect in this session type?" — not "is EQ currently in the pipeline?" —
 * the two are orthogonal under charter.D5.
 *
 * BIT_PERFECT is the hard exclusion: EQ is UI-gated off under BP via the
 * Alteration Forbidden dialog, so the reservoir never holds EQ'd audio under
 * BP and a flush would be a no-op.
 *
 * Extracted as a top-level internal function to allow unit testing of the
 * predicate without a full [PlaybackViewModel] harness
 * (`viewModelScope` initialization prevents JVM construction via
 * `Unsafe.allocateInstance` — see [com.voxmachinaaudio.player.engine.dsp.EqDisableApplyNowRegressionTest]
 * Case E).
 */
internal fun computeApplyEqInChain(session: DspApplySessionConditions): Boolean =
    !session.isBitPerfect

/**
 * The assay's network wall.
 *
 * A song id of `0L` is the network-track sentinel (every
 * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest] built by
 * `NetworkExtensions.toPlaybackRequest` carries it): the track has no local file,
 * and the assay's whole-file decode would mean pulling the entire file over the
 * connection — so [PlaybackViewModel.triggerAssay] deliberately does not fire for
 * it, and the Charta states that one absence in a line
 * (`NETWORK_ASSAY_ABSENCE_LINE`, NowPlayingScreen.kt) instead of composing a
 * loading sigil that would spin forever.
 *
 * Library ids — positive Room ids AND negative synthetic filesystem ids — are
 * eligible; both are local files the assay can decode.
 *
 * Extracted as a top-level internal predicate (same posture as
 * [computeApplyEqInChain] above) so the wall is unit-pinned in
 * `AssayNetworkWallTest` without a full [PlaybackViewModel] harness.
 */
internal fun assayEligibleForCharta(songId: Long): Boolean = songId != 0L

/**
 * Whether the screen's Pipeline Card can be shown whole, which is when the Share
 * entry is live (greyed in place otherwise, never hidden). The card mirrors the screen, so no card is struck
 * while the screen's is blank: USB, [source] null (the cold-start clear and the T14 source-only clear) or
 * [device] null (the screen dismisses its card on a detached DAC); Heretical, no session installed (the
 * pipeline's sentinel snapshot, told apart by its plain `hasSession` marker). Any other diagnostics type is inert.
 */
internal fun shareCardWhole(
    source: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata?,
    device: com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics?,
    diag: com.voxmachinaaudio.player.common.PipelineDiagnostics,
): Boolean = when (diag) {
    is com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics -> diag.hasSession
    is com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics -> source != null && device != null
    else -> false
}

/**
 * Network-sentinel guard for
 * [PlaybackViewModel.chartaProvenance]/[PlaybackViewModel.versoCarrier].
 * Same network-sentinel discriminator as
 * [assayEligibleForCharta], named for its own site: a streamed track (id 0L) has no
 * library row, so the library-carrier DAO reads (provenance / verso) are
 * structurally empty and must return honest absence WITHOUT a per-summon query.
 * Negative synthetic filesystem ids remain eligible — they are real library rows.
 * Kept as a distinct predicate (not folded into [assayEligibleForCharta]) because
 * the two walls answer different questions — "may the assay decode fire?" vs "does
 * a library row exist to read?" — that happen to share a discriminator today;
 * pinned in `AssayNetworkWallTest` alongside its sibling.
 */
internal fun chartaLibraryCarrierEligible(songId: Long): Boolean = songId != 0L

/**
 * The one per-track Charta provenance read, shared by the Charta ([PlaybackViewModel.chartaProvenance], over the view
 * model's DAO) and the share card (ShareWitnessCraft, over its owner's DAO provider).
 * Network sentinel: a streamed track (id 0L) has no library row, so the DAO read is structurally empty; the
 * absence (null) is returned without the pointless per-summon query ([chartaLibraryCarrierEligible]). Negative
 * synthetic ids (filesystem songs) pass through unchanged, mirroring albumChartaProvenance's own 0L-only guard.
 */
internal suspend fun readChartaProvenance(
    songDao: com.voxmachinaaudio.player.data.db.SongDao,
    id: Long,
): com.voxmachinaaudio.player.data.db.ChartaProvenance? {
    if (!chartaLibraryCarrierEligible(id)) return null
    return songDao.chartaProvenance(id)
}

/**
 * Pure routing decision for [PlaybackViewModel.applyEqNow].
 *
 * **Single source of truth.** `applyEqNow` calls this helper and `when`-dispatches
 * on the returned [ApplyEqRoute]. Any change
 * to the routing predicate happens here; the production code automatically picks
 * it up via the `when` branch.
 *
 * Extracted as a top-level internal function so the route decision can be
 * exercised by unit tests without a full [PlaybackViewModel] harness
 * (`viewModelScope` initialization blocks JVM construction via
 * `Unsafe.allocateInstance` — see
 * [com.voxmachinaaudio.player.engine.dsp.EqDisableApplyNowRegressionTest]
 * Case E for the established precedent).
 */
internal enum class ApplyEqRoute {
    /**
     * `eqDirty=false` — no-op. EqScreen's shared bottom button fires both
     * `onApplyEq` and `onApplyAuditoryComp` whenever `eqDirty || auditoryCompDirty`,
     * so this route catches the auditory-comp-only-dirty case and prevents a
     * spurious DSD cold rebuild for an EQ that has nothing to apply. Mirrors
     * `DspApplyOrchestrator.applyNow`'s `NotDirty` short-circuit at
     * [DspApplyOrchestrator.kt:261].
     */
    NOT_DIRTY_NOOP,
    /**
     * `eqDirty && isDsdTransport && !isBitPerfect && !eqMasterEnabled` —
     * toggle-back-off case. User
     * toggled EQ master ON then OFF before pressing Apply; `eqDirty=true`
     * but live config declares no contamination. Mirrors the
     * `xxxNeedsFloat` predicate at SessionCreationDispatcher.kt:2200 — if
     * the rebuild would re-evaluate `enabled=false` (no regime change),
     * skip the ~500ms rewind. `markClean` honestly clears the stale dirty
     * marker.
     */
    NO_CONTAMINATION_NOOP,
    /** `eqDirty && isDsdTransport && !isBitPerfect && eqMasterEnabled` — dispatch `requestRegimeRebuild` + `markClean`. */
    DSD_REGIME_REBUILD,
    /** `eqDirty` AND non-DSD (or BP-DSD fall-through) — pre-existing orchestrator `applyNow` flush. */
    ORCHESTRATOR_APPLY,
}

internal fun chooseApplyEqRoute(
    session: DspApplySessionConditions,
    eqDirty: Boolean,
    eqMasterEnabled: Boolean,
): ApplyEqRoute = when {
    !eqDirty -> ApplyEqRoute.NOT_DIRTY_NOOP
    session.isDsdTransport && !session.isBitPerfect && !eqMasterEnabled ->
        ApplyEqRoute.NO_CONTAMINATION_NOOP
    session.isDsdTransport && !session.isBitPerfect && eqMasterEnabled ->
        ApplyEqRoute.DSD_REGIME_REBUILD
    else -> ApplyEqRoute.ORCHESTRATOR_APPLY
}

/**
 * Pure routing decision for
 * [PlaybackViewModel.applyConvolverNow]. Mirrors [chooseApplyEqRoute] shape;
 * Convolver's `wantsContamination` is a two-input union predicate
 * (`masterEnabled && irLoaded`) — when either is false the route collapses
 * to the shared [NO_CONTAMINATION_NOOP] arm.
 *
 * The predicate input axis is **live config**, NOT session-truth
 * `convolverInChain` (which is DSD-render-blind via PlaybackViewModel.kt:1570
 * `staticDiag.render as? PcmRender ?: return@combine false`). Live config
 * mirrors `convolverNeedsFloat` at SessionCreationDispatcher.kt:2197 — the
 * same predicate the rebuild's downstream re-evaluation will consult.
 */
internal enum class ApplyConvolverRoute {
    NOT_DIRTY_NOOP,
    NO_CONTAMINATION_NOOP,
    DSD_REGIME_REBUILD,
    ORCHESTRATOR_APPLY,
}

internal fun chooseApplyConvolverRoute(
    session: DspApplySessionConditions,
    dirty: Boolean,
    masterEnabled: Boolean,
    irLoaded: Boolean,
): ApplyConvolverRoute {
    val wantsContamination = masterEnabled && irLoaded
    return when {
        !dirty -> ApplyConvolverRoute.NOT_DIRTY_NOOP
        session.isDsdTransport && !session.isBitPerfect && !wantsContamination ->
            ApplyConvolverRoute.NO_CONTAMINATION_NOOP
        session.isDsdTransport && !session.isBitPerfect && wantsContamination ->
            ApplyConvolverRoute.DSD_REGIME_REBUILD
        else -> ApplyConvolverRoute.ORCHESTRATOR_APPLY
    }
}

/**
 * Pure routing decision for
 * [PlaybackViewModel.applyCrossfeedNow]. Mirrors [chooseApplyEqRoute].
 * `wantsContamination = masterEnabled` (no IR prerequisite); the live config
 * read mirrors `crossfeedNeedsFloat` at SessionCreationDispatcher.kt:2202.
 */
internal enum class ApplyCrossfeedRoute {
    NOT_DIRTY_NOOP,
    NO_CONTAMINATION_NOOP,
    DSD_REGIME_REBUILD,
    ORCHESTRATOR_APPLY,
}

internal fun chooseApplyCrossfeedRoute(
    session: DspApplySessionConditions,
    dirty: Boolean,
    masterEnabled: Boolean,
): ApplyCrossfeedRoute = when {
    !dirty -> ApplyCrossfeedRoute.NOT_DIRTY_NOOP
    session.isDsdTransport && !session.isBitPerfect && !masterEnabled ->
        ApplyCrossfeedRoute.NO_CONTAMINATION_NOOP
    session.isDsdTransport && !session.isBitPerfect && masterEnabled ->
        ApplyCrossfeedRoute.DSD_REGIME_REBUILD
    else -> ApplyCrossfeedRoute.ORCHESTRATOR_APPLY
}

/**
 * Pure routing decision for
 * [PlaybackViewModel.applyAuditoryCompNow]. Mirrors [chooseApplyCrossfeedRoute].
 * `wantsContamination = masterEnabled`; live config read mirrors
 * `auditoryCompNeedsFloat` at SessionCreationDispatcher.kt:2204.
 */
internal enum class ApplyAuditoryCompRoute {
    NOT_DIRTY_NOOP,
    NO_CONTAMINATION_NOOP,
    DSD_REGIME_REBUILD,
    ORCHESTRATOR_APPLY,
}

/**
 * The ONE shared loudness status, as a pure choice. Null when acquisition is
 * disabled or no measurable work remains; the BACKFILL governor's verdict read with the run state
 * ([com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus.forBackfill]) when only stale re-measure
 * work remains; otherwise the queue scan's status ([queueStatus]).
 *
 * An Admitted queue verdict (status MEASURING) is replaced by the same
 * Backfill reading when no scan claim has been active recently ([scanActiveRecently] false): "Measuring" is shown only
 * while a scan is held or was just active. A queue Halt keeps its own reason. The default (true) leaves a caller that
 * does not pass it on the default behaviour.
 */
internal fun chooseSharedLoudnessStatus(
    snapshot: com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness.Snapshot,
    acquisitionEnabled: Boolean,
    queueStatus: com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus,
    backfillVerdict: com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.Verdict,
    backfillRunning: Boolean,
    scanActiveRecently: Boolean = true,
): com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus? = when {
    !acquisitionEnabled || !snapshot.hasMeasurableWorkRemaining -> null
    snapshot.onlyStaleWorkRemains ||
        (!scanActiveRecently && queueStatus == com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus.MEASURING) ->
        com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus.forBackfill(backfillVerdict, backfillRunning)
    else -> queueStatus
}

/**
 * Retry on its own: whether the retry collector should call
 * [PlaybackViewModel.applyTemperedNow] now: the TEMPERED stage is dirty and a pacing snapshot exists. The retry runs once per
 * diagnostics snapshot, inside the existing reservoir-strategy collector and after its first-snapshot clean-up (there is no
 * separate retry collector); the route decision itself stays in [chooseApplyTemperedRoute].
 */
internal fun shouldRetryTemperedApply(dirty: Boolean, hasPacing: Boolean): Boolean = dirty && hasPacing

/** The tempered stage's Apply Now routes. */
internal enum class ApplyTemperedRoute {
    NOT_DIRTY_NOOP,
    /** No stage can run: the session's policy refuses the chain. */
    NO_STAGE_NOOP,
    /** The heretical lane: a settled rebuild at the position through `notifyHereticalDspConfigChanged`, as the heretical EQ's; the stage is built at `create`. */
    HERETICAL_REBUILD,
    DSD_REGIME_REBUILD,
    ORCHESTRATOR_APPLY,
}

/**
 * A DSD source (native, DoP or decimated) applies through DSD_REGIME_REBUILD, which
 * re-decides its demotion; a PCM session through the orchestrator's rewind; a refusing policy has no stage to apply; the
 * heretical lane takes a settled rebuild through `notifyHereticalDspConfigChanged`, its stage being built at
 * `create` (the gap of a release is the heretical EQ's own).
 */
internal fun chooseApplyTemperedRoute(
    session: DspApplySessionConditions,
    dirty: Boolean,
    sourceIsDsd: Boolean,
    heretical: Boolean,
): ApplyTemperedRoute = when {
    !dirty -> ApplyTemperedRoute.NOT_DIRTY_NOOP
    heretical -> ApplyTemperedRoute.HERETICAL_REBUILD
    session.isBitPerfect -> ApplyTemperedRoute.NO_STAGE_NOOP
    session.sessionActive && (session.isDsdTransport || sourceIsDsd) -> ApplyTemperedRoute.DSD_REGIME_REBUILD
    else -> ApplyTemperedRoute.ORCHESTRATOR_APPLY
}

internal fun chooseApplyAuditoryCompRoute(
    session: DspApplySessionConditions,
    dirty: Boolean,
    masterEnabled: Boolean,
): ApplyAuditoryCompRoute = when {
    !dirty -> ApplyAuditoryCompRoute.NOT_DIRTY_NOOP
    session.isDsdTransport && !session.isBitPerfect && !masterEnabled ->
        ApplyAuditoryCompRoute.NO_CONTAMINATION_NOOP
    session.isDsdTransport && !session.isBitPerfect && masterEnabled ->
        ApplyAuditoryCompRoute.DSD_REGIME_REBUILD
    else -> ApplyAuditoryCompRoute.ORCHESTRATOR_APPLY
}

/**
 * RenderPipelineCard CONVOLUTION row projection.
 *
 * Holds the exact set of per-row fields the pipeline card's CONVOLUTION stage
 * consumes. Projected by [PlaybackViewModel.convolverRowUiState] from the
 * engine's `ClassificationInputSnapshot.dynamic.convolver` plus structural IR
 * metadata. The card receives this instead of reaching into RenderTruth for
 * the same fields, so composables never read engine internals.
 *
 * @property masterEnabled Convolver master enable — gates row visibility.
 * @property irName Loaded IR display name (may be null if no IR).
 * @property irTaps Active per-channel IR length.
 * @property irPartitions Number of frequency-domain partitions.
 * @property irPeakGainDb The IR kernel's peak gain in dB (max|H| of its frequency response).
 * @property irPeakGainHz The frequency of that peak in Hz (the louder channel's on a stereo kernel); null when silent or unmeasured.
 * @property loadedIrSourceRateHz Source WAV sample rate of the loaded IR
 *   before the Iron Furnace resample pass. Null when no convolver is active.
 * @property activeIrSampleRateHz Session sample rate the IR is currently
 *   resampled to. Null when no convolver is active. When this differs from
 *   [loadedIrSourceRateHz], the pipeline card annotates the CONVOLUTION row
 *   with both values so the user can see the re-resample that occurred.
 * @property irFileFrames The IR file's own per-channel frame count (before resample and cap). With the two rates and
 *   [irTaps] the card derives, at render, whether the kept room is shorter than its file; never latched.
 * @property roomBuildFailure The room is wanted but its build failed and none is built; the card states it. Derived live, never latched.
 */
data class ConvolverRowUiState(
    val masterEnabled: Boolean,
    val irName: String?,
    val irTaps: Int?,
    val irPartitions: Int?,
    val irPeakGainDb: Float?,
    val loadedIrSourceRateHz: Int? = null,
    val activeIrSampleRateHz: Int? = null,
    val irFileFrames: Int? = null,
    val roomBuildFailure: com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure? = null,
    val irPeakGainHz: Float? = null,
) {
    companion object {
        /** Default state when no session / no classification input (DSD paths). */
        val OFF = ConvolverRowUiState(
            masterEnabled = false,
            irName = null,
            irTaps = null,
            irPartitions = null,
            irPeakGainDb = null,
            loadedIrSourceRateHz = null,
            activeIrSampleRateHz = null,
        )
    }
}

/**
 * Pure projector for [PlaybackViewModel.sessionConditionsFlow].
 *
 * Extracted from the combine lambda so the session-static isBitPerfect derivation
 * is directly unit-testable. The combine body calls this function; tests call it too.
 * Any accidental re-introduction of [PlaybackViewModel._fidelityPolicy] into the
 * combine inputs would cause [IronSealSessionStaticIsBitPerfectTest.deriveSessionConditions]
 * tests to diverge from the production wiring — a compile-time coupling guarantee.
 *
 * **Session-static invariant:** `isBitPerfect` is derived from
 * [PlaybackViewModel.StaticDiagnostics.sessionPolicy] (session-static, the policy the playing session was built under)
 * and never from the live fidelity preference StateFlow. The render-null guard
 * prevents stale-BP gating in the no-session window after a BP session ends.
 *
 * charter.§I.2 (Policy precedes runtime) — compliance.
 */
internal fun deriveSessionConditions(
    staticDiag: PlaybackViewModel.StaticDiagnostics,
    isReservoir: Boolean,
): DspApplySessionConditions = DspApplySessionConditions(
    sessionActive = staticDiag.render != null,
    isReservoirStrategy = isReservoir,
    // The lock base: BIT_PERFECT or the creed (refusesProcessorChain). The field name is
    // historical - it answers "is the processor chain locked for this session", not "is this
    // session bit-perfect"; the badge and the proof are decided by name elsewhere
    // (`RenderFidelityComputer`). Null policy (no session) is never locked.
    // The copy this lockout drives names the policy that holds it: `lockedByCreed` selects the
    // DSD Modulated voice (the Apply Now reason; the dialogs and the EQ badge take it from
    // `ProcessorLockVoice` at the lockout hosts) - Bit Perfect's words are never spoken for the creed.
    isBitPerfect = staticDiag.sessionPolicy?.refusesProcessorChain() == true,
    lockedByCreed = staticDiag.sessionLockedByCreed,
    // A modulated wire IS a DSD transport (Apply-Now routing is a transport fact); it is never
    // a bit-perfect one - the lock base above answers that by the policy, not by this flag.
    isDsdTransport = staticDiag.render is RenderTruth.DsdRender ||
        staticDiag.render is RenderTruth.ModulatedDsdRender,
)

/**
 * Pure projector from a
 * [com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot]
 * into [ConvolverRowUiState].
 *
 * **Dynamic-first precedence.** StructuralTruth carries convolver metadata
 * that is captured at session-assembly time and never rewritten mid-session;
 * DynamicTruthSnapshot.convolver is rebuilt by
 * `PlaybackEngine.recomputeLiveFidelity` on every EQ/Convolver hot-swap.
 * For an IR swap mid-session, dynamic is fresh and structural is stale —
 * so each IR field prefers dynamic, falling back to structural only when
 * dynamic is null.
 *
 * Extracted to a top-level pure function so the precedence rule is
 * unit-testable without spinning up a full ViewModel or engine fixture.
 */
internal fun projectConvolverRow(
    snap: com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot,
): ConvolverRowUiState {
    val dyn = snap.dynamic.convolver
    val struct = snap.structural
    return ConvolverRowUiState(
        masterEnabled = dyn.masterEnabled,
        irName = dyn.loadedIrName ?: struct.convolverIrName,
        irTaps = dyn.activeIrTaps ?: struct.convolverIrTaps,
        irPartitions = dyn.activeIrPartitions ?: struct.convolverIrPartitions,
        // The peak's dB and Hz are one measurement: both from the live state, or both from the structural, never a mix.
        irPeakGainDb = if (dyn.activeIrPeakGainDb != null) dyn.activeIrPeakGainDb else struct.convolverIrPeakGainDb,
        loadedIrSourceRateHz = dyn.loadedIrSourceSampleRateHz,
        activeIrSampleRateHz = dyn.activeIrSampleRateHz,
        irFileFrames = dyn.activeIrFileFrames ?: struct.convolverIrFileFrames,
        roomBuildFailure = dyn.roomBuildFailure,
        irPeakGainHz = if (dyn.activeIrPeakGainDb != null) dyn.activeIrPeakGainHz else struct.convolverIrPeakGainHz,
    )
}

/**
 * RenderPipelineCard live dynamic row state.
 *
 * Carries the live values RenderPipelineCard reads:
 * live DVC dB, live channel balance
 * L/R, live resampler filter mode). Projected by
 * [PlaybackViewModel.pipelineCardRowsState] from
 * `ClassificationInputSnapshot.dynamic`. Replaces the parameter-threading
 * path with a single observable source of truth.
 *
 * EQ dynamic fields are included so the EQ row visibility gate is driven
 * from the same classificationInputFlow projection as the other rows, closing
 * the stale-gate window where the card briefly showed an EQ row while other
 * rows reflected fresh state from a different flow.
 *
 * @property digitalVolumeDb Live DVC gain dB, from DynamicTruthSnapshot.dvc.
 * @property channelBalanceLeftDb Live left channel attenuation dB.
 * @property channelBalanceRightDb Live right channel attenuation dB.
 * @property resamplerFilterMode Live Iron Furnace filter mode name (for
 *   RESAMPLE row). Null only when no classification input exists.
 * @property eqMasterEnabled Live EQ master-enable gate. Controls EQ row
 *   visibility; sourced from DynamicTruthSnapshot.eq.masterEnabled.
 * @property eqPreampDb Live EQ preamp dB, from DynamicTruthSnapshot.eq.
 * @property eqUserHeadroomDb Live EQ user headroom dB, from DynamicTruthSnapshot.eq.
 */
data class PipelineCardRowsState(
    val digitalVolumeDb: Float,
    val channelBalanceLeftDb: Float,
    val channelBalanceRightDb: Float,
    val resamplerFilterMode: String?,
    // EQ dynamic fields unified from classificationInputFlow.
    val eqMasterEnabled: Boolean = false,
    val eqPreampDb: Float = 0f,
    val eqUserHeadroomDb: Float = 0f,
    // Live HEADROOM_APPLIER presence in dspChain.
    // Sourced from ClassificationInputSnapshot.structural.dspChain so it tracks
    // the EQ hot-swap transitions managed by recomputeLiveFidelity. Used by
    // RenderPipelineCard's HEADROOM row visibility guard (replaces static
    // pcmRender.headroomDb check, which does not track live state).
    val headroomApplierActive: Boolean = false,
    // Live CROSSFEED presence in dspChain.
    // Sourced from ClassificationInputSnapshot.structural.dspChain so it tracks
    // crossfeed hot-swap transitions. Used by RenderPipelineCard's CROSSFEED
    // row visibility guard.
    val crossfeedActive: Boolean = false,
    // Label for the active crossfeed choice: a preset's name ("Natural", "Subtle",
    // "Strong") or "Custom, 500 Hz, 3.0 dB". Built by crossfeedLabel from
    // StructuralTruth.crossfeedPreset and crossfeedVoicing. Null when crossfeed is inactive.
    val crossfeedPresetLabel: String? = null,
    // Live AUDITORY_COMPENSATION presence in dspChain.
    // Sourced from ClassificationInputSnapshot.structural.dspChain so it tracks
    // auditory comp hot-swap transitions. Used by RenderPipelineCard's AUDITORY COMP
    // row visibility guard.
    val auditoryCompActive: Boolean = false,
    // Reference level in dB SPL for the active auditory compensation. Sourced from
    // StructuralTruth.auditoryCompReferenceLevelDb. Null when auditory comp is inactive.
    val auditoryCompReferenceLevelDb: Float? = null,
    // The rate at which post-resampler DSP stages
    // (EQ, Crossfeed, AuditoryComp, Convolver) process audio. Equals
    // StructuralTruth.dspStageProcessingRateHz (= outputSampleRateHz, the spec rate).
    // FrequencyResponseCurve consumes this so its biquad math matches the actual
    // processing rate. Default 48000 is a safe fallback when no session is active.
    val dspStageProcessingRateHz: Int = 48000,
    // Source-aware DIGITAL normalization gain in dB, selected by
    // normalizationSource. Null when no source is active on DIGITAL. Sourced from
    // PacingDiagnostics.normalizationDb. PacingDiagnostics.replayGainDb (the RG-only
    // diagnostics-screen field) is a separate field, read directly by AdvancedDiagnosticsScreen.
    val normalizationDb: Float? = null,
    // The NormalizationSource active when normalizationDb was
    // captured (null exactly when normalizationDb is null). Lets RenderPipelineCard pick
    // the stage title ("REPLAY GAIN" vs "LOUDNESS") without re-deriving source state.
    // Sourced from PacingDiagnostics.normalizationSource.
    val normalizationSource: com.voxmachinaaudio.player.engine.gain.NormalizationSource? = null,
    // Live TEMPERED presence in dspChain, projected as CROSSFEED's is, and the
    // one Pipeline Card row's text (the lift and its level cost), derived per tick from the displayed resolution and
    // sourced from PacingDiagnostics.temperedDisplay. The row shows only while the stage is in the chain AND the text is
    // non-null (the displayed resolution is a running stage).
    val temperedActive: Boolean = false,
    val temperedBassText: String? = null,
) {
    companion object {
        val EMPTY = PipelineCardRowsState(
            digitalVolumeDb = 0f,
            channelBalanceLeftDb = 0f,
            channelBalanceRightDb = 0f,
            resamplerFilterMode = null,
            eqMasterEnabled = false,
            eqPreampDb = 0f,
            eqUserHeadroomDb = 0f,
            headroomApplierActive = false,
            crossfeedActive = false,
            crossfeedPresetLabel = null,
            auditoryCompActive = false,
            auditoryCompReferenceLevelDb = null,
            dspStageProcessingRateHz = 48000,
            normalizationDb = null,
            normalizationSource = null,
        )
    }
}

/**
 * Parse a persisted resampler filter mode name into the engine-side
 * [com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode].
 *
 * Returns [com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL]
 * on any unknown or malformed name — the safe default that avoids silent wrong-filter
 * behaviour.
 *
 * Extracted from [PlaybackViewModel.setResampleFilterMode] to enable unit testing of the
 * parse-with-fallback contract without bringing up a ViewModel under test.
 */
internal fun parseResamplerFilterMode(
    name: String,
): com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
    com.voxmachinaaudio.player.persistence.interpretPersistedResamplerMode(name).mode

/**
 * Row availability predicate.
 *
 * Returns true if [row] is available (should appear in [libraryFeed]), false if it belongs
 * to an unreachable root and should be hidden.
 *
 * **Dispatch (provider-class authority):**
 *  - Hierarchical (HIERARCHICAL_DOCID_AUTHORITIES, e.g. `com.android.externalstorage.documents`):
 *    row is hidden only if its [RootKeyedRow.parentDocId] starts with "$rootDocId/" or equals
 *    rootDocId (the same prefix predicate as the revoke cascade). This correctly scopes to ONLY
 *    the unreachable root's subtree even when a healthy sibling shares the authority —
 *    specifically, AOSP primary+SD over-hide guard: primary rows are NOT hidden when only SD
 *    is unreachable (HideFilterDispatchTest subcase).
 *  - Opaque (all other authorities, e.g. Samsung MyFiles): row is hidden if its
 *    [RootKeyedRow.treeAuthority] matches ANY unreachable root's authority. Sibling-root
 *    over-hide is accepted as the conservative semantic (the only scoping opaque
 *    providers permit is authority-granularity).
 *
 * **Fail-open (MediaStore origin):** rows are MediaStore-origin iff
 * [RootKeyedRow.sourceType] == [SongEntity.SOURCE_MEDIASTORE] — this, NOT coordinate
 * nullness, is the canonical origin signal. Coordinate-nullness is not a reliable proxy:
 * scan-time SAF write-addressing coordinates (for enrichment write-back) are populated on MediaStore rows too, so
 * a MediaStore row can carry non-null [RootKeyedRow.treeAuthority] / [RootKeyedRow.parentDocId]
 * and must STILL fail open here.
 * MediaStore-origin rows stay VISIBLE regardless of coordinates (MediaStore-SD known gap;
 * Android self-cleans them only on Doze).
 *
 * Null-coordinate rows remain a SECONDARY fail-open safety net below (a filesystem-origin
 * row transiently lacking coordinates — e.g. revoke-before-resync — must not be blind-hidden).
 *
 * Extracted from [PlaybackViewModel] as a package-level function for testability
 * ([HideFilterDispatchTest] exercises it directly).
 */
internal fun isRowAvailable(
    row: SongDao.RootKeyedRow,
    unreachableRoots: Set<RootKey>,
): Boolean {
    if (unreachableRoots.isEmpty()) return true
    // Canonical origin signal: MediaStore rows fail open regardless of coordinates.
    if (row.sourceType == SongEntity.SOURCE_MEDIASTORE) return true
    val auth = row.treeAuthority ?: return true // secondary safety: null treeAuthority → visible
    val parentDocId = row.parentDocId ?: return true // secondary safety: null parentDocId → visible

    val isHierarchical = auth in SafConstants.HIERARCHICAL_DOCID_AUTHORITIES
    return if (isHierarchical) {
        // Hierarchical dispatch: hide only if parentDocId is under an unreachable root's subtree.
        // LR5: same prefix predicate as revoke cascade (deleteByTreeAndPrefix shape).
        // AOSP primary+SD guard: each root on the authority has its own rootDocId prefix;
        // a different root's prefix doesn't match → only the unreachable root's rows are hidden.
        val matchesUnreachable = unreachableRoots.any { root ->
            root.treeAuthority == auth &&
                (parentDocId == root.rootDocId || parentDocId.startsWith("${root.rootDocId}/"))
        }
        !matchesUnreachable
    } else {
        // Opaque dispatch: hide if the authority matches any unreachable root.
        // Sibling-root over-hide tradeoff accepted — opaque docIds have no hierarchical structure.
        val authorityUnreachable = unreachableRoots.any { root -> root.treeAuthority == auth }
        !authorityUnreachable
    }
}

/**
 * The ids in [all] that are absent from [filtered]: the rows the unreachable-root hide filter removed from
 * the browse feed (LR6). Empty, with no set built, when nothing was hidden. Written by
 * [PlaybackViewModel.startLibraryCollector] from the one assembled list's two mappings, beside the other library
 * helpers ([isRowAvailable] is the filter itself); read, per scroll, by [RootedScrollViews.derive].
 */
internal fun unreachableIdsOf(all: List<Song>, filtered: List<Song>): Set<Long> {
    if (filtered.size == all.size) return emptySet()
    val kept = filtered.mapTo(HashSet(filtered.size)) { it.id }
    return all.asSequence().map { it.id }.filterNot { it in kept }.toHashSet()
}

/**
 * Merges a fresh coordinator-errors emission into the current merged error list without
 * clobbering bridge-origin entries (a wholesale
 * `_errors.value = errors` overwrite would silently drop entries appended by the
 * download bridge and, under shifted preconditions, the heretical bridge).
 *
 * Origin discrimination inside the merged `_errors` list:
 * - **Download-bridge-origin** — [EngineError.downloadFailureReason] != null (the E16
 *   cohort appended by the `downloadErrorFlow` collector). PRESERVED.
 * - **Heretical-origin** — H-prefixed [EngineError.code] (appended by the
 *   `hereticalErrorFlow` collector; the engine coordinator never records them). PRESERVED.
 *   Their removal paths remain per-id dismissal and the flip-to-USB clear.
 * - **Coordinator-origin** — everything else; owned by the engine coordinator error
 *   surface and REPLACED wholesale by [coordinatorErrors] (no duplication: any prior
 *   coordinator entry absent from the new emission was dismissed/cleared at the engine).
 *
 * Ordering is stable: coordinator errors first, in their emitted order (newest-first per
 * the coordinator surface contract), then preserved bridge-origin entries in their
 * existing relative order — matching the visual behavior of the append-after bridge
 * collectors.
 *
 * Extracted from [PlaybackViewModel] as a package-level function for testability
 * ([PlaybackViewModelMergeCoordinatorErrorsTest] exercises it directly; precedent:
 * [isRowAvailable]).
 */
internal fun mergeCoordinatorErrors(
    current: List<com.voxmachinaaudio.player.engine.EngineError>,
    coordinatorErrors: List<com.voxmachinaaudio.player.engine.EngineError>,
): List<com.voxmachinaaudio.player.engine.EngineError> {
    val preservedBridgeOrigin = current.filter { e ->
        e.downloadFailureReason != null || e.code.startsWith("H")
    }
    return coordinatorErrors + preservedBridgeOrigin
}

/**
 * Runs one poll [cycle]; a throw is logged and swallowed so the caller's loop continues.
 * [kotlinx.coroutines.CancellationException] always rethrows.
 */
internal suspend fun runGuardedPollCycle(tag: String, cycle: suspend () -> Unit) {
    try {
        cycle()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.e(tag, "Poll cycle failed: ${e.message}", e)
    }
}

/** Runs [read] bounded by [timeoutMs]; a read that does not return in time reads as `false`. */
internal suspend fun readBoundedOrFalse(timeoutMs: Long, read: suspend () -> Boolean): Boolean =
    kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { read() } ?: false

/**
 * The one gate of a convolver load's publishes, pure of the ViewModel so it is testable on its own. In one hop to
 * `Dispatchers.Main.immediate` it checks that [requested] is still [current] (the newest request's generation) and only then
 * runs [publish]; it answers whether [publish] ran. [PlaybackViewModel.loadConvolverIr] and
 * [PlaybackViewModel.clearConvolverIr] bump the counter on Main, so the bump and this check-and-publish are on one thread: a
 * stale load, or a load landing after a clear, publishes nothing, with no margin. Every publish of a load (each error write,
 * the catch arm, and the whole success arm) goes through here. A cancelled caller is cancelled at the hop, not published.
 */
internal suspend fun publishIfCurrentConvolverLoad(
    requested: Long,
    current: () -> Long,
    publish: suspend () -> Unit,
): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
    if (requested != current()) {
        false
    } else {
        publish()
        true
    }
}

/** The BassPrint readout's per-tick sample of the pacing snapshot, with the session's decided regime notch read beside it. */
private data class BenedictionPacingSample(
    val display: com.voxmachinaaudio.player.data.loudness.TemperedDisplay?,
    val sourceIsDsd: Boolean,
    val returnedDb: Float,
    val sessionRegimeNotch: Int?,
)
