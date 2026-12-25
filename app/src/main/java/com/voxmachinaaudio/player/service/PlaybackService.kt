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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.data.loudness.describesAudioOf
import com.voxmachinaaudio.player.data.loudness.describesAudioOfSong
import com.voxmachinaaudio.player.data.loudness.rekickBackfillForTempo
import com.voxmachinaaudio.player.VoxMachinaApplication
import com.voxmachinaaudio.player.R
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import androidx.core.app.NotificationCompat
import com.voxmachinaaudio.player.common.MediaSyncState
import com.voxmachinaaudio.player.engine.FidelityPolicyRefusal
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.coordinator.HardwareState
import com.voxmachinaaudio.player.engine.focus.AudioFocusAction
import com.voxmachinaaudio.player.engine.focus.AudioFocusPolicy
import com.voxmachinaaudio.player.engine.focus.FocusDecisionResult
import com.voxmachinaaudio.player.engine.focus.decideFocusAction
import com.voxmachinaaudio.player.engine.output.OutputPathState
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionWorker
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient
import com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore
import com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmTarget
import com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient
import com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore
import com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzTarget
import com.voxmachinaaudio.player.audio.hvc.HvcCapability
import com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp
import com.voxmachinaaudio.player.audio.hvc.HvcResyncDecider
import com.voxmachinaaudio.player.audio.hvc.HvcRgResyncDecider
import com.voxmachinaaudio.player.audio.hvc.DispatchCoalescingPredicate
import com.voxmachinaaudio.player.audio.hvc.HvcStallSuppressor
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeWriter
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.persistence.BoundMaledictionConfigStore
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.service.scheduler.BoundMaledictionDaemon
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.bluetooth.BluetoothCodecStatus
import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.bt.BtRoute
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.refusesSoftwareVolume
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.decodeEndedAtShapeChangeNotice
import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.heretical.HereticalControllerState
import com.voxmachinaaudio.player.network.lifecycle.NetworkPlaybackSessionGuard
import com.voxmachinaaudio.player.heretical.HereticalPipeline
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecShift
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import com.voxmachinaaudio.player.heretical.session.RgComputed
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.common.PlaybackController
import com.voxmachinaaudio.player.common.TransportState
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import kotlinx.coroutines.flow.Flow
import com.voxmachinaaudio.player.data.CacheDirectoryManager
import com.voxmachinaaudio.player.data.ServerFolderStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter

/**
 * Foreground service hosting [PlaybackEngine].
 *
  * Foreground media service: MediaSession, rich notification, audio focus wiring and transport controls.
  * Constructs and wires [ScrobbleOrchestrator] immediately after engine instantiation: the scrobble
  * listener is assigned in [onCreate] and nulled out in [onDestroy].
 *
 * charter.F1: the coordinator owns lifecycle truth — strengthened by service ownership.
 * Charter §I.6: Service is the Android edge; coordinators inside engine are pure Kotlin.
 */
class PlaybackService : Service() {

    companion object {
        private const val TAG = "PlaybackService"

        /**
         * The Heretical display's stored length for [track], in ms; -1 if none. Only a
         * local library row's stored length (its scrobble metadata), never the request's durationMs and never a
         * network track's (its scrobble metadata carries the catalog's length).
         */
        internal fun hereticalStoredDisplayLengthMs(track: com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest?): Long =
            track
                ?.takeUnless { com.voxmachinaaudio.player.engine.queue.PrewarmController.isHttpUri(it.uriString) }
                ?.scrobbleMetadata?.durationMs?.takeIf { it > 0L } ?: -1L
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "vox_machina_playback"
        // Internal (not private): the widget package (same :app module) requires access.
        // WidgetActionReceiver dispatches via these constants.
        // If the widget is ever extracted to a :widget module, internal breaks at compile time.
        internal const val ACTION_PLAY = "com.voxmachinaaudio.player.PLAY"
        internal const val ACTION_PAUSE = "com.voxmachinaaudio.player.PAUSE"
        internal const val ACTION_SKIP_NEXT = "com.voxmachinaaudio.player.SKIP_NEXT"
        internal const val ACTION_SKIP_PREV = "com.voxmachinaaudio.player.SKIP_PREV"
        /** Widget shuffle toggle — reads shadow field from [LesserWitnessController]. */
        internal const val ACTION_TOGGLE_SHUFFLE = "com.voxmachinaaudio.player.TOGGLE_SHUFFLE"
        /** Widget repeat-mode cycle (OFF→ALL→ONE→OFF) — reads shadow field from [LesserWitnessController]. */
        internal const val ACTION_TOGGLE_REPEAT_MODE = "com.voxmachinaaudio.player.TOGGLE_REPEAT_MODE"
        /** Minimum sleep timer duration in minutes (1 minute). */
        const val SLEEP_TIMER_MIN_MINUTES = 1
        /** Maximum sleep timer duration in minutes (absolute 3-digit ceiling). */
        const val SLEEP_TIMER_MAX_MINUTES = 999

        /**
         * String constant for `BluetoothA2dp.ACTION_CODEC_CONFIG_CHANGED`.
         *
         * Defined here as a literal because [BluetoothA2dp.ACTION_CODEC_CONFIG_CHANGED] is
         * declared `@hide` on some compile-SDK configurations, causing an unresolved reference
         * at compile time even though the broadcast fires on-device. Using the string literal
         * directly is the documented workaround (identical to how `BtRouteRepository` handles
         * hidden BT constants via reflection + string literals).
         */
        private const val BT_ACTION_CODEC_CONFIG_CHANGED =
            "android.bluetooth.a2dp.action.CODEC_CONFIG_CHANGED"

        /**
         * Number of consecutive SET_CUR failures (negative return from
         * [com.voxmachinaaudio.player.audio.hvc.HvcVolumeWriter.setVolumeDb]) that trigger
         * per-session HVC issuance suppression. Aligns conservatively with Linux
         * `sound/usb/mixer.c` convention of marking a control inactive after repeated failure.
         *
         * After this many consecutive failures, [hvcSetCurSuppressed] is set to true and
         * a single "suppressing further attempts" log is emitted. Reset on USB attach/detach.
         */
        private const val HVC_SETCUR_SUPPRESSION_THRESHOLD = 3

        /**
         * Pure extraction of the `needsDiscovery` derivation
         * feeding [com.voxmachinaaudio.player.network.lifecycle.NetworkPlaybackSessionGuard.onNetworkPlaybackActiveChanged]
         * from the currently-playing track's `serverId` and the coordinator's
         * [com.voxmachinaaudio.player.network.library.NetworkServerRow] list.
         * `null`/[com.voxmachinaaudio.player.network.library.ServerLane]
         * (`lane == null`) means the row is a DLNA row — SSDP discovery must stay
         * held. A resolved [com.voxmachinaaudio.player.network.library.ServerLane]
         * means an enrolled native-tongue row — native playback needs no
         * multicast lock. FAIL-SAFE to `true` when [serverId] does not resolve
         * to any row in [rows] — never under-hold discovery for an
         * as-yet-unresolved DLNA server.
         *
          * PER-SITE helper: do not unify it with the sibling lookups in `MainActivity`'s
          * `ContentDirectoryBrowse` route and `NetworkSourceCoordinator`'s construction-time parity, and do
          * not generalize it into a shared predicate.
         */
        @VisibleForTesting
        internal fun needsDiscoveryForPlayingServer(
            rows: List<com.voxmachinaaudio.player.network.library.NetworkServerRow>,
            serverId: String?,
        ): Boolean {
            val row = rows.firstOrNull { it.source.serverId == serverId }
            return row == null || row.lane == null
        }

        /**
         * Pure extraction of the `networkPlaybackGuard`
         * collector's flow pipeline, so its REACTIVITY to [serverRowsFlow] can be
         * driven directly in a test instead of only through
         * [needsDiscoveryForPlayingServer]'s pure-function shape (which is blind
         * to whether the caller re-derives on enrollment hydration).
         *
         * All four arms are genuine [Flow]s — [serverRowsFlow] in particular must
         * NEVER be read as a `.value` snapshot inside the `combine` lambda, since
         * the coordinator's `serverRowsJob` is launched by the very
         * `onSessionStart` edge this collector reacts to: at cold start /
         * service-restart resume, `serverRowsFlow`'s first value is
         * `emptyList()`, and only a live re-emission (this arm) — not a stale
         * `.value` read — lets `needsDiscovery` drop out of its fail-safe `true`
         * once the coordinator hydrates the native row.
         *
         * Emits `(active, needsDiscovery)`, `distinctUntilChanged` so redundant
         * re-emissions collapse and only true transitions reach the guard.
         */
        @VisibleForTesting
        internal fun buildNetworkPlaybackDiscoveryFlow(
            serverIdFlow: Flow<String?>,
            sessionActiveFlow: Flow<Boolean>,
            hereticalFlow: Flow<HereticalControllerState>,
            serverRowsFlow: Flow<List<com.voxmachinaaudio.player.network.library.NetworkServerRow>>,
        ): Flow<Pair<Boolean, Boolean>> =
            combine(
                serverIdFlow,
                sessionActiveFlow,
                hereticalFlow,
                serverRowsFlow,
            ) { serverId, usbActive, hereticalState, rows ->
                val active = NetworkPlaybackSessionGuard.isNetworkPlaybackActive(
                    sourceServerId = serverId,
                    usbSessionActive = usbActive,
                    hereticalSessionActive =
                        hereticalState != HereticalControllerState.Idle &&
                            hereticalState != HereticalControllerState.Stopped,
                )
                val needsDiscovery = if (active) {
                    needsDiscoveryForPlayingServer(rows = rows, serverId = serverId)
                } else {
                    false
                }
                active to needsDiscovery
            }.distinctUntilChanged()

        /**
         * How long the Bluetooth route list must hold still before
         * the arrival watcher looks at it (a connecting headset surfaces several times).
         */
        private const val ARRIVAL_DEBOUNCE_MS = 1500L

        /**
         * The arrival diff. The first name in [current] (list order)
         * that is not in [previous], else null. The baseline, a codec re-emit of the same names
         * and a departure therefore all return null; with several new names the first listed wins.
         */
        @VisibleForTesting
        internal fun firstArrival(previous: Set<String>, current: List<String>): String? =
            current.firstOrNull { it !in previous }
    }

    /** C1 hardening: uncaught exceptions in coroutines are logged and surfaced
     *  as engine errors instead of silently killing the process. */
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        VoxLog.e(TAG, "Uncaught coroutine exception", throwable)
        try {
            engine.addError("Internal error: ${throwable.message ?: throwable::class.simpleName}")
        } catch (_: Exception) { /* engine not yet initialized or already torn down */ }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + exceptionHandler)

    // Delegated to SleepTimerController — encapsulates coroutine logic for testability.
    // PlaybackService cannot be constructed standalone on the JVM test runner (lateinit
    // engine would throw on timer fire); the controller accepts a pause callback and can
    // be exercised directly in service-tier unit tests.

    private val sleepTimerController = SleepTimerController(
        scope = serviceScope,
        // Route through requestPause() so the polymorphic activePipeline dispatch reaches the
        // heretical pipeline when it is active (a direct engine.pause() would leave the heretical
        // AudioTrack playing past the timer expiry).
        // requestPause() is non-suspend and safe to call from the timer callback context.
        onPause = { requestPause() },
    )

    /**
     * Current sleep timer state. Source of truth — owned by this service (FGS-lifetime).
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel] exposes a facade that
     * mirrors this flow. Timer survives Activity destruction (back-press, swipe-dismiss,
     * configuration change). Timer does NOT survive process death (rare under
     * FGS_TYPE_MEDIA_PLAYBACK; explicitly out of scope).
     */
    val sleepTimerState: StateFlow<SleepTimerState> = sleepTimerController.state

    /**
     * Test-only hook forwarded to [SleepTimerController.fireHook]. Fires iff the
     * post-`delay()` block is reached — i.e., the timer fired naturally rather than
     * being cancelled. Production value is always null; `internal` makes it reachable
     * from the same-module test source root.
     */
    @VisibleForTesting
    internal var sleepTimerFireHook: (() -> Unit)?
        get() = sleepTimerController.fireHook
        set(value) { sleepTimerController.fireHook = value }

    lateinit var engine: PlaybackEngine
        private set


    private lateinit var scrobbleOrchestrator: ScrobbleOrchestrator

    /**
     * The ONE [com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener]
     * [engine] ever holds ([PlaybackEngine.scrobbleListener] is a single
     * `@Volatile var`, not a list). Wraps [scrobbleOrchestrator] unchanged
     * (byte-identical scrobble behavior) and layers
     * [com.voxmachinaaudio.player.audio.report.PlaySessionReporter]
     * dispatch on top of the same playback-lifecycle hook — see
     * [com.voxmachinaaudio.player.audio.report.PlaySessionDispatchListener]
     * class KDoc.
     */
    private lateinit var playSessionDispatchListener:
        com.voxmachinaaudio.player.audio.report.PlaySessionDispatchListener

    /**
     * Integration point — the
     * enrollment UI (Settings → Servers) needs a live [ScrobbleOrchestrator]
     * to pass into [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll]/
     * `.editCredentials` (both take a non-nullable `orchestrator` param, site
     * 3 of the facade's own KDoc "ALL THREE sites" wiring contract). Settings
     * is Compose UI bound to [PlaybackService] only via
     * [com.voxmachinaaudio.player.service.PlaybackServiceConnection]
     * (same seam [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]
     * uses) — there is no other path from the UI layer to this
     * Service-scoped, `private lateinit var` field. Null only in the brief
     * window before [onCreate] has constructed [scrobbleOrchestrator] (the
     * SAME documented seam [runStartupOrphanSweep][com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.runStartupOrphanSweep]'s
     * own KDoc names for [wireScrobbleTargetsForEnrolled][com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.wireScrobbleTargetsForEnrolled] —
     * the enrollment UI callers apply the identical "orchestrator not yet
     * live" refusal posture rather than assuming a fresh construction order).
     */
    val scrobbleOrchestratorOrNull: ScrobbleOrchestrator?
        get() = if (::scrobbleOrchestrator.isInitialized) scrobbleOrchestrator else null

    /**
     * The live [kotlinx.coroutines.CoroutineScope]
     * this property exposes is threaded into the Jellyfin-shaped
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll]/
      * `.editCredentials` overloads' own `reporterScope` parameter, wiring a
     * [com.voxmachinaaudio.player.audio.report.PlaySessionReporter]
     * registration onto — [scrobbleOrchestratorOrNull]'s Jellyfin-lane twin
     * for the enrollment UI's Service-reach seam (that property's own KDoc
     * "Settings is Compose UI bound to PlaybackService only via
     * PlaybackServiceConnection" applies identically here). Unlike
     * [scrobbleOrchestrator], [serviceScope] is a `val` initialized at
     * field-declaration time (no `lateinit` gate), so this accessor is
     * non-nullable and available the instant the Service object exists.
     */
    val reporterScope: kotlinx.coroutines.CoroutineScope
        get() = serviceScope

    /**
     * @Volatile caches for the persisted scrobble enable flags.
     * Seeded synchronously via runBlocking after stateStore init; kept fresh by
     * DataStore collectors. Provider lambdas passed to LastFmTarget / ListenBrainzTarget
     * read these fields — never DataStore directly — to stay off the UI/audio thread.
     * Defaults false (safe: no rows or NP calls fire before seeds are written).
     */
    @Volatile private var cachedLastFmEnabled: Boolean = false
    @Volatile private var cachedListenBrainzEnabled: Boolean = false

    /**
      * The runtime foreground type (not a static `mediaPlayback|dataSync` bitmask) is
     * computed PER PROMOTION from the live predicates via
     * [ForegroundServiceTypePolicy]: `dataSync` is declared only when network
     * work is actually in play (network-sourced engine session active, or
     * download work at [downloadCoordinator]); pure local playback promotes
     * with `mediaPlayback` alone. The manifest keeps the superset declaration —
     * the runtime narrows within it.
     *
     * [networkPlaybackActiveForFgs] mirrors the single-derivation-point
     * predicate ([NetworkPlaybackSessionGuard.isNetworkPlaybackActive]) already
     * collected for the browse-session hold — written by that same collector,
     * never re-derived here. When it rises after a local-only promotion,
     * [repromoteForegroundTypes] re-promotes at once with the widened type.
     */
    @Volatile private var networkPlaybackActiveForFgs: Boolean = false

    /**
     * Mirror of [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession.discoveryActive]
      * for synchronous reads at the promotion sites. The browse session is app-scoped and
      * independent of playback, and it is specifically SSDP discovery + ContentDirectory
      * browse traffic, not mere session-bookkeeping liveness, that is genuine
      * network-transfer work the dataSync declaration must not omit even while
      * playback is local or idle. Written only by the browse-session collector
     * in onCreate; same one-writer discipline as [networkPlaybackActiveForFgs].
     */
    @Volatile private var browseSessionActiveForFgs: Boolean = false

    /**
     * Mirror of [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession.transferActive]
      * for synchronous reads at the promotion sites: a single-request-scoped native-lane network op
     * (`browseTracks` page fetch / enrollment probe) is in flight,
     * independent of [browseSessionActiveForFgs]. Written only by the
     * transfer-tier collector in onCreate; same one-writer discipline as
     * [browseSessionActiveForFgs]. **LIVE in production** —
     * [NetworkBrowseSession.transferActive] rises whenever an enrolled native
     * server (Subsonic/Jellyfin/Plex) has a `withTransferWork`-wrapped browse
     * request in flight, so this field mirrors that real transfer traffic into
     * `currentForegroundServiceTypes()`.
     */
    @Volatile private var transferWorkActiveForFgs: Boolean = false

    /**
     * Bitmask passed to the most recent successful `startForeground()` call.
     * 0 until first promotion. Read/written on the promotion paths and by
     * [repromoteForegroundTypes] and [onTimeout] (serviceScope collectors + main
     * thread); @Volatile suffices — a stale read can only cause a redundant
     * re-promotion, which is idempotent.
     */
    @Volatile private var lastForegroundTypes: Int = 0

    /**
     * True after the first successful `startForeground()`. The service stays promoted from onCreate
     * to death except in [onTimeout]'s refused-narrowing arm, which clears this flag, calls
     * `stopForeground(STOP_FOREGROUND_REMOVE)` and then `stopSelf()`. Other stops: the onCreate
     * denial and the denial arm of each promotion site.
     */
    @Volatile private var isForegrounded: Boolean = false

    /**
     * Per-promotion type computation. See [ForegroundServiceTypePolicy].
     * Safe before [downloadCoordinator] is constructed (onCreate idle
     * promotion precedes it): an uninitialized coordinator means no download
     * work is in play.
     */
    private fun currentForegroundServiceTypes(): Int {
        return ForegroundServiceTypePolicy.computeTypes(
            networkPlaybackActive = networkPlaybackActiveForFgs,
            downloadWorkActive = isDownloadWorkActive(),
            browseSessionActive = browseSessionActiveForFgs,
            transferWorkActive = transferWorkActiveForFgs,
        )
    }

    /** Download work in flight or pending — the dataSync download predicate. */
    private fun isDownloadWorkActive(): Boolean {
        if (!::downloadCoordinator.isInitialized) return false
        val state = downloadCoordinator.state.value
        return state.activeDownload is DownloadStatus.Active || state.queueDepth > 0
    }

    /** Logs the refusal that made a promotion retry without `dataSync`. */
    private val logDataSyncFallback: (Exception) -> Unit = {
        Log.w(TAG, "dataSync refused — promoting without it", it)
    }

    /**
     * Re-promotion to the desired types, applied at once on every edge of the four
     * work tiers (rising and falling) when they differ from [lastForegroundTypes].
     *
     * Lawful and idiomatic on API 29+ (minSdk 29): `startForeground(id,
     * notification, foregroundServiceType)` may be called again while the
     * service is already foregrounded, and the passed type set REPLACES the
     * running one (`ActivityManagerService` writes
     * `ServiceRecord.foregroundServiceType` on every call; the official FGS
     * types guide documents calling `startForeground()` again with the
     * combined mask as the mechanism for changing types after promotion).
     * Android re-checks every startForeground call; a running foreground
     * service lets the app pass, and on Android 15+ a spent dataSync budget is
     * refused, which [ForegroundServiceTypePolicy.promoteWithDataSyncFallback]
     * absorbs. The notification is rebuilt to match current session state so
     * the re-promotion is display-neutral.
     *
     * A network session or download beginning after a local-only promotion must
     * not run dataSync work under a declaration that omits it, and `dataSync` is
     * dropped when its work ends because Android 15+ bounds the time a service
     * may hold it. A refused `dataSync` mask is retried without it; any further
     * failure keeps the current types and never kills playback.
     */
    private fun repromoteForegroundTypes() {
        if (!isForegrounded) return
        val desired = currentForegroundServiceTypes()
        if (!ForegroundServiceTypePolicy.typesDiffer(lastForegroundTypes, desired)) return
        try {
            val applied = ForegroundServiceTypePolicy.promoteWithDataSyncFallback(desired, logDataSyncFallback) {
                startForeground(NOTIFICATION_ID, buildRepromotionNotification(), it)
            }
            lastForegroundTypes = applied
            Log.i(TAG, "Foreground types set to 0x${Integer.toHexString(applied)}")
        } catch (e: Exception) {
            // Already foregrounded — a type change failure must not kill playback.
            Log.w(TAG, "Foreground type change failed — keeping current types", e)
        }
    }

    /**
     * API 35 callback: the platform's time budget for a foreground type is spent.
     * Re-promotes at once without the timed-out type (the service keeps running
     * as `mediaPlayback`). Only if the platform refuses that re-promotion does
     * the service stop.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        try {
            val narrowed = lastForegroundTypes and fgsType.inv()
            startForeground(NOTIFICATION_ID, buildRepromotionNotification(), narrowed)
            lastForegroundTypes = narrowed
            Log.w(TAG, "Foreground type 0x${Integer.toHexString(fgsType)} timed out — now 0x${Integer.toHexString(narrowed)}")
        } catch (e: Exception) {
            Log.w(TAG, "Foreground type timed out and the narrowed re-promotion failed — stopping self", e)
            // stopSelf() alone does not end a bound service's foreground state, so the platform's
            // timeout would still run; drop the foreground state (and the time-limited type) first.
            // Audio continues until the service is destroyed, without foreground priority.
            isForegrounded = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Rebuilds the notification for a [repromoteForegroundTypes] or [onTimeout] re-promotion
     * so the visible surface is unchanged: media notification when either
     * pipeline arm has an active session (title and artist from the last synced
     * state, as the live notification, so a re-promotion never flips the visible
     * title), idle notification otherwise.
     */
    private fun buildRepromotionNotification(): Notification {
        if (outputOwner == OutputOwner.Heretical && ::hereticalPipeline.isInitialized) {
            val state = hereticalPipeline.hereticalState.value
            if (state == HereticalControllerState.Playing || state == HereticalControllerState.Paused) {
                return buildMediaNotification(
                    playing = state == HereticalControllerState.Playing,
                    title = latestSyncedState?.title ?: hereticalPipeline.mediaSyncState.value.title ?: "Vox Machina",
                    artist = latestSyncedState?.artist,
                    albumArt = lastPublishedArt,
                )
            }
        }
        if (::engine.isInitialized && engine.sessionActive.value) {
            return buildMediaNotification(
                playing = !engine.sessionPaused.value,
                title = latestSyncedState?.title ?: engine.sessionDescription ?: "Vox Machina",
                artist = latestSyncedState?.artist,
                albumArt = lastPublishedArt,
            )
        }
        return buildIdleNotification()
    }

    /**
     * Download coordinator. Instantiated in [onCreate] after [serviceScope] and the
     * DataStore-backed [CacheDirectoryManager] are ready.
     *
     * Bound to [serviceScope]: when the service is destroyed, `serviceScope.cancel()`
     * cancels the coordinator's coroutines naturally. No explicit teardown in [onDestroy]
     * is needed — partial files on disk survive as the resume artifact.
     *
     * Accessible to the ViewModel via the service binder for UI integration.
     */
    lateinit var downloadCoordinator: DownloadCoordinator
        internal set

    private val binder = LocalBinder()


    private lateinit var mediaSessionManager: MediaSessionManager


    private lateinit var lesserWitnessController: com.voxmachinaaudio.player.widget.LesserWitnessController


    private lateinit var audioFocusAdapter: AudioFocusAdapter
    private val audioFocusPolicy = AudioFocusPolicy()

    /**
     * Captured intent: true when we paused a *playing* session for a non-duckable
     * transient focus loss (call) or a permanent focus loss. Set to false by default —
      * the safe default that bounds stale-state blast radius.
     *
     * **Threading invariant:** ALL writes to this field must execute on the MAIN thread.
     * The handler ([handleFocusAction]) and focus callbacks run on main; [engine.onSessionEnded]
     * runs on the IO thread and MUST marshal writes through [setResumeOnFocusGain]. No code
     * may write this field directly — all mutations route through [setResumeOnFocusGain],
     * which is the single choke-point that enforces the invariant.
     *
     * Reset to false at every episode/session boundary:
     * - [requestPause] and [requestPlay]/UI-resume (user took ownership)
     * - Session end ([engine.onSessionEnded] user-initiated) and [abandonFocus]
     * - Trigger B early-return
     *
     * Independent of duck gain-state ([GainController.isDucked] / [PlaybackEngine.isDucked]).
     * A ducked session and a paused-for-focus session are orthogonal states. On GAIN, the
     * handler always unducks first (idempotent), then checks this flag for resume.
     */
    @Volatile
    private var resumeOnFocusGain = false

    /**
     * Single choke-point for all writes to [resumeOnFocusGain].
     *
     * **Threading invariant:** every write to [resumeOnFocusGain] MUST go through this helper.
     * If called from the main thread the write is direct (lowest latency, preserves ordering).
     * If called off the main thread (e.g. from [engine.onSessionEnded] on the IO dispatcher),
     * the write is marshalled onto the main looper via [serviceScope], which is pinned to
     * [Dispatchers.Main]. After this change no write to [resumeOnFocusGain] ever executes
     * off the main thread, so [handleFocusAction]'s read-modify-publish can never interleave
     * with a concurrent writer.
     *
     * @param value the new flag value.
     * @param reason short diagnostic label included in the log line for traceability.
     */
    private fun setResumeOnFocusGain(value: Boolean, reason: String) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            resumeOnFocusGain = value
            Log.d(TAG, "setResumeOnFocusGain($value) [main] reason=$reason")
        } else {
            // Off main thread (e.g. IO — onSessionEnded): marshal to main.
            serviceScope.launch {
                resumeOnFocusGain = value
                Log.d(TAG, "setResumeOnFocusGain($value) [marshalled] reason=$reason")
            }
        }
    }


    /**
     * URI-plus-freshness-token memo for the decoded album art bitmap. Avoids re-decode
     * on every sync tick, while still invalidating when the cache file is rewritten
     * in place. See [loadAlbumArtIfNeeded] and [ArtBitmapMemo]'s KDoc.
     */
    private val albumArtMemo = ArtBitmapMemo()


    /**
     * True when focus was kept alive for recovery after non-user-initiated session death.
     *
     * Written from the IO thread (via [engine.onSessionEnded] which runs on the
     * SessionLifecycleManager IO dispatcher) and read from the main thread. [@Volatile]
     * closes the cross-thread visibility race.
     */
    @Volatile
    private var awaitingFocusRecovery = false


    /**
     * Set when the user presses play during a known-transient gate (USB scan in progress).
     * Consumed by [dispatchOnProfilesReady] on the [profilesPresent] rising edge, or cleared
     * by TTL, detach, sessionActive rising edge, or service destroy.
     * All mutations route through [setVow] — direct writes are forbidden.
     */
    private val pendingPlayIntent = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Generation token for TTL coroutine invalidation. Incremented on every [setVow] call
     * (both set and clear). A TTL coroutine that wakes after an intervening set+clear sequence
     * will find its captured `myGen` stale and suppress the clear.
     */
    private val pendingPlayIntentGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Atomic guard preventing concurrent [tryRecovery]/[tryAutoPlay] invocations.
     * Claimed via `compareAndSet(false, true)` at every set-site (dispatcher step 1b,
     * Trigger A, Trigger B, `requestPlay` recovery branch). Released synchronously on
     * sync-false return; released asynchronously by [engine.onSessionActiveChanged] rising
     * edge on success.
     */
    private val recoveryInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Set to true only at the end of a fully-completed onCreate(). Guards onDestroy()
     *  against dereferencing lateinit fields when the startForeground() catch path fires. */
    private var fullyInitialized = false

    /**
      * Browse-session hold for active network playback. Non-null once the onCreate wiring block has run (null on
     * the misconfigured-Application path where no NetworkApplicationModule
     * exists, and on the FGS-denied early-exit path where onCreate never
     * reached the wiring). See the onCreate block and [NetworkPlaybackSessionGuard]
     * for the departure-detection contract this restores. Released via
     * [NetworkPlaybackSessionGuard.releaseIfHeld] on BOTH onDestroy paths,
     * after `serviceScope.cancel()` so the dead collector cannot re-acquire.
     */
    @Volatile private var networkPlaybackGuard: NetworkPlaybackSessionGuard? = null


    /**
     * Output-ownership state machine (sealed class).
     *
     * Single source of truth for which pipeline currently owns the audio output hardware.
     * Mutated exclusively inside [flipMutex]. The [ReleasingUsb] transient state is the
     * window between "USB tear-down begun" and "Kotlin fd-close confirmed."
     *
     * I-SINGLE-OUTPUT-OWNER: at most one pipeline is in OUTPUT_LIVE at any instant.
     * Both pipelines simultaneously owning is unreachable by construction — [acquireOutput]
     * on the heretical side only runs when owner == [None].
     */
    private sealed class OutputOwner {
        /** No pipeline owns the output — brief silence window between flips. */
        object None : OutputOwner()
        /** USB pipeline owns the output (engine running). */
        object Usb : OutputOwner()
        /** USB tear-down in progress; fd has not yet closed. [None] follows on fd-close. */
        object ReleasingUsb : OutputOwner()
        /** Heretical pipeline owns the output (AudioTrack running). */
        object Heretical : OutputOwner()

        override fun toString(): String = this::class.simpleName ?: "OutputOwner"
    }

    /**
     * Current output-owner state. Updated inside [flipMutex] only.
     *
     * Boot default: [OutputOwner.Usb] — matches the prior behaviour where the USB path
     * was always armed. The [I-COLD-START-NO-SPURIOUS-CLAIM] co-requisite gates USB
     * receiver registration on this value rather than in [onCreate] unconditionally.
     */
    @Volatile private var outputOwner: OutputOwner = OutputOwner.Usb

    // The published view of the Android path's queue: signalled, conflated, null while that path does not own the output.
    private val queueViewSignals = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal lateinit var hereticalQueueView: StateFlow<QueueSnapshot?>
        private set
    // Far above any generation the engine's queue reaches, so a reader keyed on it never takes one queue for the other.
    private val queueViewRevision = java.util.concurrent.atomic.AtomicLong(1L shl 32)
    // What the last build showed, guarded by queueLock: the revision rises only when this changes.
    private var queueViewEntryIds: LongArray? = null
    private var queueViewIndex = 0

    private fun signalQueueView() {
        queueViewSignals.tryEmit(Unit)
    }

    // While a skip is being blended in the queue names a song not yet heard. What was last published; the one publishing
    // coroutine's alone.
    private var queueViewShown: QueueSnapshot? = null

    // The shown view while it is held whole, lagging the queue; null otherwise. Read by acts that name a row by index.
    @Volatile private var queueViewHeld: QueueSnapshot? = null

    /**
     * The view to publish: [built] as it is, except while a skip is pending. Then a view that lists the same entries
     * stays as shown, and another list is shown at once with the heard song still the current one. A list the heard
     * song has left is not shown: the view stays whole until the chosen song is heard.
     */
    private fun heldWhileSkipping(built: QueueSnapshot): QueueSnapshot {
        val shown = queueViewShown
        if (!hereticalPipeline.isSkipPending || shown == null) {
            queueViewHeld = null
            return built.also { queueViewShown = it }
        }
        if (built.sameListAs(shown)) return shown
        val heardEntry = shown.displayOrder.getOrNull(shown.currentDisplayIndex)?.entryId
        val at = built.displayOrder.indexOfFirst { it.entryId == heardEntry }
        if (at < 0) return shown.also { queueViewHeld = it }
        queueViewHeld = null
        return built.copy(
            currentTrack = shown.currentTrack,
            currentIndex = built.displayOrder[at].rawIndex,
            currentDisplayIndex = at,
        ).also { queueViewShown = it }
    }

    // A raw index as the view shows it, in the queue as it is now; null when that row's entry has left the queue.
    private fun queueRawIndex(shownRawIndex: Int): Int? {
        val held = queueViewHeld ?: return shownRawIndex
        val entryId = held.displayOrder.firstOrNull { it.rawIndex == shownRawIndex }?.entryId ?: return null
        return synchronized(engine.queueEventBridge.queueLock) {
            engine.queueEventBridge.queueManager.rawIndexOfEntryId(entryId).takeIf { it >= 0 }
        }
    }

    private fun QueueSnapshot.sameListAs(other: QueueSnapshot): Boolean =
        repeatMode == other.repeatMode && shuffleMode == other.shuffleMode &&
            displayOrder.map { it.entryId } == other.displayOrder.map { it.entryId }

    /**
     * Idempotency guard for [registerUsbReceivers] / [unregisterUsbReceivers].
     *
     * Android throws [IllegalArgumentException] on double-register, and
     * [unregisterUsbReceivers] already swallows double-unregister silently.
     * This flag makes [registerUsbReceivers] equally safe, allowing both methods
     * to be called freely from the flip FSM without tracking call-site order.
     *
     * Armed only when [outputOwner] == [OutputOwner.Usb] — the USB hot-plug receivers
     * must NOT be live during heretical ownership.
     */
    @Volatile private var usbReceiversArmed: Boolean = false

    /**
     * Serializes all [applyFidelityPolicy] invocations so that concurrent VM policy-change
     * events cannot interleave and produce a window where both pipelines hold the output.
     *
     * Also serializes [policyChangeEnabled] writes so the picker grey/un-grey transition
     * is atomic with the flip state.
     */
    private val flipMutex = Mutex()

    /**
     * True while a flip is in progress.
     *
     * Contributed to [policyChangeEnabled] gating:
     * `policyChangeEnabled = !isPrewarmActive && !flipInProgress`.
     * Exposed as a [StateFlow] so [PlaybackViewModel] can combine it with [engine.isPrewarmActive].
     */
    private val _flipInProgress = MutableStateFlow(false)
    val flipInProgress: StateFlow<Boolean> = _flipInProgress.asStateFlow()

    /**
     * Authoritative 6-value selected policy — the only [StateFlow] that ever holds
     * [FidelityPolicy.HERETICAL] or [FidelityPolicy.PENITENT]. The engine's own
     * [engine.fidelityPolicy] stays 4-value (the USB-engine policies).
     *
     * Seeded from DataStore on startup (persist=false). Updated by [applyFidelityPolicy].
     *
     * UI mirrors this via [PlaybackViewModel] (transcribing the [sleepTimerState] pattern).
     */
    private val _selectedPolicy = MutableStateFlow(FidelityPolicy.SOURCE_MATCHING)
    val selectedPolicy: StateFlow<FidelityPolicy> = _selectedPolicy.asStateFlow()

    /**
     * The creed's witness trigger: the startup load of the stored policy and the first witnessed
     * DAC profile decide whether the creed applies (native DSD) or is consumed (none). See
      * [CreedWitnessTrigger]. Its decision AND its apply run under ONE acquisition of [flipMutex] (so an
      * explicit selection cannot be overwritten by a stale snapshot), so it is handed
     * the lock and the LOCKED body of [applyFidelityPolicy]. The listener-facing notice of a consumption is
     * a persisted flag raised in the same store edit as the policy rewrite
      * ([PlaybackStateStore.creedConsumedNotice]), shown by the Activity and cleared after the show, so
      * there is no in-memory channel to lose.
     */
    private val creedWitnessTrigger = CreedWitnessTrigger(
        lock = flipMutex,
        selectedPolicy = { _selectedPolicy.value },
        applyLocked = { policy, persist, consumedCause -> applyFidelityPolicyLocked(policy, persist, consumedCause) },
    )

    /** Heretical pipeline — constructed once in [onCreate], never torn down (cheap). */
    private lateinit var hereticalPipeline: HereticalPipeline

    /**
     * A class-level reference to the
     * SAME `queueManagerAdapter` object constructed and passed as `HereticalPipeline`'s
     * `queueSource` constructor argument in [onCreate]. `queueManagerAdapter` is otherwise
     * a function-local `val` inside [onCreate]'s closure (visible to the `computeRg` lambda
     * defined in that same scope, but NOT to a class-level method) — this field exists so
     * [computeHereticalGain] (a proper class method, not an inline lambda body, for
     * readability) can read [com.voxmachinaaudio.player.heretical.HereticalQueueSource.currentTrackSongId]
     * without either inlining the entire source-aware gain computation into the
     * `computeRg = { ... }` lambda literal, or exposing `queueManagerAdapter` through
      * [HereticalPipeline] itself (which would touch the sealed `heretical/` package, which must stay
      * untouched). Assigned once in [onCreate], same lifecycle as
     * [hereticalPipeline] itself.
     *
      * **Deliberate read-only second alias — not a second source of truth.** This field and [HereticalPipeline]'s own internal
     * `queueSource` constructor parameter point at the EXACT SAME `queueManagerAdapter`
     * object instance — never a separate copy, never independently mutated. Both are
     * assigned from the same local `val` at the same single `onCreate` call site
     * (`hereticalQueueSourceRef = queueManagerAdapter` immediately precedes
     * `hereticalPipeline = HereticalPipeline(..., queueSource = queueManagerAdapter, ...)`),
     * so there is no window where the two could diverge. Reading through this alias is
     * therefore mini-flip-safe (the heretical/covenant output-owner flip never touches
     * either reference — this field, like [hereticalPipeline], is constructed once and
     * held for the service's lifetime, never re-assigned on a flip) and race-free with
     * respect to whatever [HereticalPipeline]/`HereticalQueueWorker` does with the SAME
     * object concurrently — this field only ever performs read-only property access
     * ([com.voxmachinaaudio.player.heretical.HereticalQueueSource.currentTrackSongId]),
     * never a mutation, so it cannot introduce a seam the object's own internal locking
     * (`synchronized(ql)` inside `queueManagerAdapter`'s own property getters) does not
     * already cover.
     */
    private lateinit var hereticalQueueSourceRef: com.voxmachinaaudio.player.heretical.HereticalQueueSource

    /**
     * Active pipeline adapter — the single polymorphic dispatch point.
     *
     * Switched inside [acquireHeretical] and [acquireUsb] at the same point [outputOwner]
     * is set. Default seed is [EnginePlaybackController] (the USB pipeline) aligned with
     * the default [outputOwner] == [OutputOwner.Usb] and [_selectedPolicy] == SOURCE_MATCHING.
     * The seed is replaced in [onCreate] after both pipeline objects are constructed and
     * the persisted policy is applied (via the [applyFidelityPolicy] cold-start call).
     *
      * Transport methods dispatch via `activePipeline.value.<verb>()`. Queue
     * mutation methods (remove/move/append/shuffle/repeat/jump) remain host-forked and are
     * NOT part of the [PlaybackController] interface — they have real semantic divergence
     * between pipelines.
     *
     * I-SINGLE-OUTPUT-OWNER: the pipeline active in this field is always the one currently
     * holding (or about to hold) the audio output hardware — never a stale one.
     */
    /**
     * Long-lived USB pipeline adapter — constructed ONCE in [onCreate] and reused for every
     * [acquireUsb] call.
     *
      * Constructing `EnginePlaybackController(engine, serviceScope)` per re-acquire would start a `stateIn(Eagerly)`
      * coroutine that is never cancelled (one orphaned coroutine per flip), so it is constructed once here and
      * [acquireUsb] simply assigns `_activePipeline.value = enginePlaybackController`.
     *
     * Initialised in [onCreate] after [engine] is constructed, before [_activePipeline] is seeded.
     */
    private lateinit var enginePlaybackController: EnginePlaybackController

    private lateinit var _activePipeline: MutableStateFlow<com.voxmachinaaudio.player.common.PlaybackController>

    /**
     * Public read-only view of [_activePipeline] for [PlaybackViewModel] observe-side collapse.
     *
     * The VM uses `activePipeline.flatMapLatest { it.controllerState }` to derive
     * [_isSessionActive] / [_isPaused], replacing the prior per-flow `selectedPolicy.flatMapLatest`
     * forks.
     *
     * Safe to access after [onCreate]; [_activePipeline] is initialized there.
     */
    val activePipeline: StateFlow<com.voxmachinaaudio.player.common.PlaybackController>
        get() = _activePipeline.asStateFlow()

    /**
     * Heretical pipeline controller state — exposed so [PlaybackViewModel] can derive the
     * picker-settled predicate without a latch (FIX C).
     *
     * Formula: `policyChangeEnabled = !isPrewarmActive && !flipInProgress && (hereticalState != Preparing)`.
     * The miniFlipInProgress latch is retired; [hereticalControllerState] covers both the
     * mini-flip re-open window (Preparing during performHereticalMiniFlip) and cold-start
     * initial play. Latch-stranding on exception paths is eliminated because the predicate is
     * derived live from the FSM rather than set/cleared explicitly.
     *
     * Delegates to [hereticalPipeline.hereticalState] — the same flow already consumed by the
     * foreground-promotion observer and the notification builder.
     */
    // NOTE: hereticalControllerState is declared below (line ~1003) — this KDoc replaces
    // the retired _miniFlipInProgress / miniFlipInProgress pair that was here.

    /**
     * D12: heretical pipeline error events surfaced to the ViewModel as [EngineError] instances.
     *
     * Emitted in [onPipelineEvent] when [HereticalPipelineEvent.SessionError] or
     * [HereticalPipelineEvent.SessionRejected] is received and [outputOwner == Heretical].
     * The VM collects this and appends to [PlaybackViewModel._errors] so heretical errors
     * reach the user-visible error surface. Replayed=0 (hot, no cache needed — errors are
     * transient; a new subscriber sees only future errors).
     *
     * Seal posture: host (service) owns the error translation; [heretical/] stays pure.
     */
    private val _hereticalErrorFlow = MutableSharedFlow<EngineError>(replay = 0, extraBufferCapacity = 8)
    val hereticalErrorFlow: SharedFlow<EngineError> = _hereticalErrorFlow.asSharedFlow()

    /**
     * Signal emitted once every time the engine leaves Heretical ownership
     * (flip-to-USB, session-end teardown). The ViewModel collects this and purges all
     * heretical-origin errors (H-prefixed codes) from [PlaybackViewModel._errors] so no
     * stale H01/H02 banner survives a flip back to USB.
     *
     * Emitted inside [flipHereticalToUsb] under NonCancellable, AFTER [hereticalPipeline.releaseOutput]
     * completes and BEFORE [acquireUsb] arms the USB path — the gap where [outputOwner] is
     * [OutputOwner.None] and emission is already gated off by the [outputOwner] guard in
     * [onPipelineEvent] (step 1 of the fix).
     *
     * Replayed=0 (hot). A new subscriber arriving after the flip already occurred sees no
     * stale clear event — correct, because [_errors] was already cleaned at emit time.
     */
    private val _clearHereticalErrorsFlow = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    /** Observed by [PlaybackViewModel] to purge stale heretical errors on flip-to-USB. */
    val clearHereticalErrorsFlow: SharedFlow<Unit> = _clearHereticalErrorsFlow.asSharedFlow()

    private val hereticalErrorIdCounter = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Download-path fidelity-unverifiable
     * refusals (E16) surfaced to the ViewModel as [EngineError] instances — the
     * download-arm sibling of [hereticalErrorFlow] (same seal posture: the host
     * service owns the error translation; `audio/source/network/` stays pure).
     *
     * Fed by the [DownloadCoordinator.events] collector in [onCreate]. Only the
     * [DownloadFailureReason.MimeUnverifiable] cohort is bridged: every other
     * download failure stays on the dormant archive surface
     * ([DownloadCoordinator.state]/[DownloadCoordinator.events]) until its own UI
     * gate lands. Replay=0 (hot — errors are transient).
     */
    private val _downloadErrorFlow = MutableSharedFlow<EngineError>(replay = 0, extraBufferCapacity = 8)
    val downloadErrorFlow: SharedFlow<EngineError> = _downloadErrorFlow.asSharedFlow()

    /**
     * Id counter for [downloadErrorFlow] errors. Based at 1e9 so download-error ids
     * occupy their own sparse sequence, distinct from heretical error ids
     * ([hereticalErrorIdCounter], monotonic from 0). Coordinator-origin errors do NOT
     * use a small counter: QueueEventBridge / SessionCreationDispatcher mint them with
     * `System.nanoTime()` — quasi-continuous values many orders of magnitude above 1e9
     * on any live device. Collision between that nanoTime stream and this counter's
     * sparse 1e9-based sequence inside the ViewModel's merged `_errors` list (where
     * [EngineError.id] is the Compose key) is therefore practically negligible — but
     * not structurally impossible.
     */
    private val downloadErrorIdCounter = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)

    /**
     * E16 translation + per-server notification damping for the [downloadErrorFlow]
     * bridge — see [DownloadErrorBridge]. Service-scoped: damping state lives and dies
     * with this service instance.
     */
    private val downloadErrorBridge = DownloadErrorBridge(
        nextErrorId = downloadErrorIdCounter::getAndIncrement,
    )

    /**
     * Single merged [Flow]<[PipelineDiagnostics]> exposed to the ViewModel.
     *
     * Implements I-DERIVED-FLIP: `flatMapLatest` off [selectedPolicy] routes to the active
     * pipeline's diagnostics flow. When the policy flips HERETICAL ↔ USB the inner
     * subscriber re-subscribes automatically — no imperative follower mutation required
     * (I-DERIVED-FLIP invariant).
     *
     * - HERETICAL → [HereticalPipeline.diagnosticsFlow] (emits [HereticalDiagnostics])
     * - USB values → [PlaybackEngine.playbackDiagnostics] (emits [PlaybackDiagnostics])
     *
     * Backed by [engine] once bound. Safe to wire as a lazy property because the ViewModel
     * only collects after [bindService] confirms engine init.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val pipelineDiagnosticsFlow: Flow<PipelineDiagnostics>
        get() = selectedPolicy.flatMapLatest { policy ->
            if (policy.isHeretical()) {
                hereticalPipeline.diagnosticsFlow
            } else {
                engine.playbackDiagnostics
            }
        }

    /**
     * Live Bluetooth device list — delegates to [HereticalPipeline.btRouteRepository].
     * Exposed here so the ViewModel and UI can observe qualifying BT devices without
     * holding a direct reference to [hereticalPipeline] (which is service-private).
     *
     * Safe to call at any point after [onCreate]; [hereticalPipeline] is initialised in
     * [onCreate] before any binder call can arrive.
     */
    val btRouteRepository: BtRouteRepository get() = hereticalPipeline.btRouteRepository

    /**
     * Persisted BT route preference — delegates to [HereticalPipeline.btRoutePreferences].
     * Route picker writes here via [BtRoutePreferences.saveSelectedRoute], as does the arrival
     * watcher ([heedArrival]); the heretical session factory reads
     * it at session-creation time.
     */
    val btRoutePreferences: BtRoutePreferences get() = hereticalPipeline.btRoutePreferences

    /**
     * Heretical pipeline controller state — delegates to [HereticalPipeline.controllerState].
     *
     * Exposed so [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel] can fork
     * [_isSessionActive] / [_isPaused] based on [selectedPolicy] (FIX C — observe-side fork).
     * The VM uses [selectedPolicy.flatMapLatest] to select either this flow (HERETICAL) or
     * [engine.sessionActive] / [engine.sessionPaused] (USB values).
     *
     * Guaranteed non-null after [onCreate] — [hereticalPipeline] is initialized there before
     * any binder call can arrive.
     */
    /**
     * Heretical pipeline raw (HereticalControllerState-typed) state, for service-level
     * comparisons that need the concrete enum values.
     *
      * Typed by [HereticalPipeline.hereticalState] (the raw-typed property) since
      * [HereticalPipeline.controllerState] is the [PlaybackController]-interface
      * property typed as [TransportState]. The VM does not read this directly; it uses [activePipeline].
     */
    val hereticalControllerState: StateFlow<HereticalControllerState>
        get() = hereticalPipeline.hereticalState

    /**
     * Heretical pipeline MediaSync state — delegates to [HereticalPipeline.mediaSyncState].
     *
     * Exposed so the VM can source position/duration from the heretical pipeline when
     * [selectedPolicy] == HERETICAL (FIX C — position / duration fork).
     */
    val hereticalMediaSyncState: StateFlow<com.voxmachinaaudio.player.common.MediaSyncState>
        get() = hereticalPipeline.mediaSyncState

    /**
     * Policy-mirror mirror job — mirrors [selectedPolicy] to VM. Managed by
     * [PlaybackViewModel.bindService] using the [sleepTimerState] cancel-prior-job pattern.
     * The job lives in ViewModel scope, not here.
     */


    /**
     * Per-attach STALL suppressor for HVC SET_CUR transfers
     * (I-SUPPRESSOR-PER-ATTACH).
     *
     * Pathological UAC1 FUs may advertise Volume Control in bmaControls but STALL every
     * SET_CUR transfer. [HvcStallSuppressor] tracks consecutive failures; once
     * [HVC_SETCUR_SUPPRESSION_THRESHOLD] is reached, [dispatchHvcSetCur] skips issuance
     * with a one-time log. The [HvcQuirksStore] entry is NOT rewritten — suppression is
     * per-attach only.
     *
     * **Lifecycle:** [HvcStallSuppressor.reset] is invoked on every USB ATTACH broadcast
     * (regardless of whether a DETACH was observed first) and on every DETACH broadcast.
     * Cross-attach state must NOT carry — a USB hub re-enumeration that omits a DETACHED
     * event on some Android+hub combinations would otherwise latch the suppression across
     * the new device's session.
     */
    private val hvcStallSuppressor = HvcStallSuppressor(threshold = HVC_SETCUR_SUPPRESSION_THRESHOLD)

    /**
      * Dispatch-level Mutex serializing all SET_CUR issuances (I-NO-DOUBLE-SETCUR).
      * Three concerns are addressed by guarding the entire
     * [dispatchHvcSetCur] body under this single critical section:
     *
     * 1. Concurrent invocations (slider drag + resync hook + rocker press) cannot
     *    `claimInterface(force=true)` over each other and silently steal claims.
     * 2. PER_CHANNEL / BOTH dispatch issues L and R as adjacent claim/release brackets;
     *    without this Mutex, another dispatch could interleave between them and cause
     *    audible L/R imbalance.
     * 3. The STALL suppressor check + recordOutcome are inside the critical section, so
     *    multiple concurrent failures cannot independently each drive the counter past
     *    the threshold and double-count.
     */
    private val hvcDispatchMutex = kotlinx.coroutines.sync.Mutex()

    private lateinit var stateStore: PlaybackStateStore
    private lateinit var dsdOverrideStore: com.voxmachinaaudio.player.persistence.DsdOverrideStore

    private lateinit var wideOutputTargetStore: com.voxmachinaaudio.player.persistence.WideOutputTargetStore
    @Volatile private var wideOutputTargetsByDevice: Map<Pair<Int, Int>, com.voxmachinaaudio.player.common.WideOutputTarget> = emptyMap()
    private val _wideOutputTargetState = MutableStateFlow<com.voxmachinaaudio.player.common.WideOutputTargetState?>(null)
    val wideOutputTargetState: StateFlow<com.voxmachinaaudio.player.common.WideOutputTargetState?> = _wideOutputTargetState.asStateFlow()
    private lateinit var whetstoneOverrideStore: com.voxmachinaaudio.player.persistence.WhetstoneOverrideStore
    private lateinit var hvcQuirksStore: com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore


    // Live resolved granularity multiple N for the attached HVC DAC. The rocker reads it for
    // its per-press delta (N*resDb); installVolumeRouting() projects the system panel with it.
    // Resolved on HVC attach and by setHvcStepN; the re-install collector re-installs the
    // VolumeProvider when it changes (maxVolume = step count depends on N).
    private val hvcStepNFlow = MutableStateFlow(1)
    /** Read-only view for the Settings ViewModel. */
    val hvcStepN: StateFlow<Int> = hvcStepNFlow.asStateFlow()
    // Cached persisted preference (null = use the DAC default) for the current DAC, so a
    // range change re-resolves without re-hitting DataStore.
    @Volatile private var hvcPersistedStepN: Int? = null
    // Generation counter for resolveHvcStepNForCurrentDevice's async DataStore read. Bumped on every
    // resolve dispatch AND on setHvcStepN, so a straggling read that lands after a DAC hot-swap or a
    // user set is recognised as stale and dropped, preventing a prior DAC's N (or a superseded value)
    // from overwriting the current one. Reuses the tested DispatchCoalescingPredicate trailing-edge decision.
    private val hvcStepResolveGeneration = java.util.concurrent.atomic.AtomicLong(0)


    private lateinit var boundMaledictionConfigStore: BoundMaledictionConfigStore
    private var boundMaledictionDaemon: BoundMaledictionDaemon? = null

    /** USB detach fast-path: immediately schedules daemon tear-down on device detach.
     *  Tear-down is done via [BoundMaledictionDaemon.scheduleTearDown] on
     *  [Dispatchers.IO] inside [goAsync] per the mandated broadcast-receiver pattern
     *  (blocking the receiver thread on AudioFlinger IPC is forbidden). */
    private val daemonDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                val pendingResult = goAsync()
                serviceScope.launch(Dispatchers.IO) {
                    try {
                        boundMaledictionDaemon?.scheduleTearDown(reason = "USB_DETACH_BROADCAST")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    /**
     * Stable VID/PID identity for the per-DAC override flow's
     * `distinctUntilChanged`. Pair<Int, Int> infers as Any in flow chains
     * here, so we use a typed data class instead.
     */
    private data class DeviceKey(val vendorId: Int, val productId: Int)

    // R1 hardening: cached volume level eliminates runBlocking in session callback.
    // Updated on every save; read synchronously from IO thread without blocking.
    @Volatile private var cachedDigitalVolumeLevel: Int = 100

    // @Volatile store-sourced RG mirrors for the computeRg lambda.
    // Seeded synchronously before first session; updated in the stateStore.replayGainEnabled /
    // stateStore.replayGainMode collectors (see onStartCommand init block). Safe to read from
    // any thread — @Volatile gives coherence; the computeRg lambda is a pure function.
    @Volatile private var cachedRgEnabled: Boolean = false
    @Volatile private var cachedRgMode: ReplayGainMode = ReplayGainMode.TRACK

    // The heretical computeRg seam is source-aware. Mirrors the
    // cachedRgEnabled/cachedRgMode pattern above exactly: a store-sourced
    // mirror the (plain, non-suspend) computeRg lambda can read synchronously
    // from any thread. Seeded + kept live by the SAME
    // engine.normalizationSourceFlow collector every USB/covenant surface
    // already reads (no second derivation point).
    @Volatile private var cachedNormalizationSource: com.voxmachinaaudio.player.engine.gain.NormalizationSource =
        com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN

    /**
     * Pre-resolved LOUDNESS measurement cache for the heretical [computeRg] seam
     * `computeRg` (injected into
     * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory])
     * is a plain, non-suspend lambda called from BOTH a session-build (IO
     * dispatcher) context AND [com.voxmachinaaudio.player.heretical.HereticalPipeline.refreshGain]'s
     * hot toggle-flip path (triggered from `serviceScope` — [Dispatchers.Main]
     * per this class's own `serviceScope` construction). A blocking DAO read
     * inside `computeRg` itself would be safe from the former context but
     * would risk blocking the MAIN THREAD from the latter — an ANR hazard
     * that must not be introduced. Instead computeRg keeps a synchronous-only
     * read inside `computeRg`: [cachedHereticalLoudnessSongId] +
     * [cachedHereticalMeasuredLufs] / [cachedHereticalMeasuredTruePeakDbtp] are
     * read as plain volatile fields (never blocking) and passed as
     * [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select]'s
     * `measuredLufs`/`measuredTruePeakDbtp` inputs ALONGSIDE the per-call
     * decoded tag floats — this preserves the cascade's full Measured >
     * TagBootstrap > SafeDuck order even on a cache miss (a `null` cached
     * measurement correctly falls through to tag-bootstrap using THIS call's
     * own tags, rather than caching a pre-baked Selection that would freeze
     * out tag-bootstrap once a "no measurement" result lands).
     * [refreshHereticalLoudnessSelectionIfStale] fires an async
     * (`Dispatchers.IO`) DAO read whenever the cached songId no longer
     * matches the live heretical current-track songId — fire-and-forget,
     * GLOBAL single-flight guarded by [hereticalLoudnessRefreshInFlight] (one
     * in-flight refresh across ALL songIds, not one-per-songId — see that
     * field's own KDoc for why the coarser scope is still correctness-safe,
     * only ever a latency effect). The very first `computeRg` call for a
     * freshly-advanced track therefore falls through to the cascade's own
     * SafeDuck/tag-bootstrap floor (INV-18 — no playback path ever depends on
     * measurement completion) exactly once, self-healing on the NEXT
     * `computeRg` call (which happens frequently — every gain-refresh tick)
     * once the async resolve lands. This mirrors
     * [com.voxmachinaaudio.player.engine.PlaybackEngine.prefetchAndSeedLoudnessGain]'s
     * own "a slow DAO read never blocks; the floor holds until it lands"
     * philosophy on the covenant side.
     */
    @Volatile private var cachedHereticalLoudnessSongId: Long = 0L
    @Volatile private var cachedHereticalMeasuredLufs: Double? = null
    @Volatile private var cachedHereticalMeasuredTruePeakDbtp: Double? = null
    private val hereticalLoudnessRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // hvcWriter: reconstructed from the live UsbDeviceConnection on each SET_CUR dispatch.
    // The connection can become stale after a re-enumeration (Android closes + reopens the
    // connection), so we do NOT cache a HvcVolumeWriter across attach events — we reconstruct
    // via HvcVolumeWriter.from(device, connection) at dispatch time from engine.currentDevice
    // and engine.currentUsbConnection. If either is null, SET_CUR is skipped with a WARN log.
    //
    // chooseSink: helper for Rocker Priority Rule routing (I-ROCKER-PRIORITY). Extracted as a
    // named function so the routing truth table is easy to trace.



    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            engine.permissionReceiver.onReceive(context, intent)
        }
    }

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                // Detach makes any held vow moot — clear it.
                setVow(false, cause = "USB detach")
                // Symmetric clear: if a recovery was in flight when the DAC was yanked,
                // onSessionActiveChanged will never fire (session-build aborted by detach).
                // Release the flag here so subsequent reconnects are not locked out.
                recoveryInFlight.set(false)
                // HVC STALL suppression: reset per-session state on detach so the next
                // attach attempt is clean (fresh enumeration, fresh opportunity).
                hvcStallSuppressor.reset()
                engine.onDeviceDetached()
            }
        }
    }

    private val attachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (device != null) {
                    Log.i(TAG, "USB device attached: ${device.productName}")
                    // I-SUPPRESSOR-PER-ATTACH: reset BEFORE the new device's
                    // first SET_CUR can dispatch. Reset on every attach regardless of detach
                    // history; the detach receiver still resets too. Idempotent on a fresh
                    // suppressor — cheap correctness.
                    hvcStallSuppressor.reset()
                    engine.onDeviceAttached(device, fromBroadcast = true)
                    // The single profilesPresent collector registered in onCreate() is the exclusive
                    // consumer of the scan-complete rising edge. No imperative back-door
                    // allowed here — hard prohibition.

                    // I-REATTACH + I-SAFE-ATTACH.
                    // Dispatch HVC SET_CUR AFTER onDeviceAttached so the scanner result
                    // (hvcCapability, hvcFuId, hvcAcInterfaceNumber) is populated.
                    // The profilesPresent collector fires asynchronously after scan completes;
                    // we defer the first-attach SET_CUR to after scan completion via a
                    // separate collector so the hvcCapability is available.
                    //
                    // The attach broadcast arrives before the scan completes (scan runs on IO inside
                    // UsbConnectionManager.onDeviceAttached), so we must wait for profilesPresent to become true
                    // before issuing SET_CUR, because hvcCapability is only populated at scan completion.
                    // dispatchOnProfilesReady() (existing profilesPresent collector) is the
                    // canonical hook point; the HVC first-attach is added there via the
                    // dispatchHvcFirstAttach() helper, called from dispatchOnProfilesReady().
                    // This comment documents the intent; implementation is in dispatchOnProfilesReady().
                }
            }
        }
    }


    /**
     * Receives `BluetoothA2dp.ACTION_CODEC_CONFIG_CHANGED` when the heretical pipeline
     * is the active output (`outputOwner == Heretical`).
     *
     * BT codec shift updates the Pipeline Card + badge **live**.
     * Implementation: reads [BluetoothCodecStatus] from the intent extras, maps to [BtCodec],
     * and calls [HereticalPipeline.notifyCodecShift]. That re-emits updated [HereticalDiagnostics]
     * **only when a shift was actually recorded** — i.e. on the AudioTrack/BT session path. On the
     * AAudio and native-DSD paths the shift is a no-op (no codec-shift history is tracked there),
     * so the diagnostics are NOT re-emitted — this is what prevents a native-DSD session from
     * reconstructing a "NATIVE DSD · <BT route>" over-claim during a route-steal stop window.
     *
     * Shifts are observability-only — no session teardown.
     *
     * Registered and unregistered by [registerHereticalReceivers] /
     * [unregisterHereticalReceivers], which are called symmetrically by the flip FSM.
     */
    private val codecConfigChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BT_ACTION_CODEC_CONFIG_CHANGED) return
            if (outputOwner != OutputOwner.Heretical) {
                // Guard: only forward when the heretical pipeline is the active owner.
                Log.d(TAG, "codecConfigChangedReceiver: received but owner=$outputOwner — ignoring")
                return
            }

            val codecStatus: BluetoothCodecStatus? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(
                    BluetoothCodecStatus.EXTRA_CODEC_STATUS,
                    BluetoothCodecStatus::class.java,
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothCodecStatus.EXTRA_CODEC_STATUS)
            }

            // Map codec type int to BtCodec enum. Same mapping as BtRouteRepository.mapBluetoothCodecTypeToEnum.
            // Duplicated here (not shared) per complete-segregation discipline — service is the only
            // caller site, and importing from audio.* or bt.* internal helpers would cross a seam.
            val toCodec: BtCodec? = codecStatus?.let { status ->
                try {
                    val config = status.codecConfig ?: return@let BtCodec.UNKNOWN
                    val codecType = config.javaClass.getMethod("getCodecType").invoke(config) as? Int
                    codecType?.let { mapBtCodecType(it) }
                } catch (e: Exception) {
                    Log.w(TAG, "codecConfigChangedReceiver: failed to read codecType — ${e.message}")
                    BtCodec.UNKNOWN
                }
            }

            val shift = HereticalCodecShift(
                timestampMs = System.currentTimeMillis(),
                fromCodec = null, // prior codec not reliably available from the broadcast alone
                toCodec = toCodec,
            )
            Log.i(TAG, "codecConfigChangedReceiver: codec shift → ${toCodec?.displayName ?: "unknown"}")
            hereticalPipeline.notifyCodecShift(shift)
        }
    }

    /**
     * Map a [android.bluetooth.BluetoothCodecConfig] codec-type integer to [BtCodec].
     *
     * Mirrors `BtRouteRepository.mapBluetoothCodecTypeToEnum` — MUST stay byte-for-byte
     * identical to it. Duplicated at the service boundary rather than shared — the service is
     * the only call site for the codec-shift receiver path; sharing would require a public API
     * surface on `bt/` that doesn't belong there (BtRouteRepository is an internal class).
     *
     * Indices are the canonical AOSP `BluetoothCodecConfig.SOURCE_CODEC_TYPE_*` constants:
     * `SBC=0, AAC=1, APTX=2, APTX_HD=3, LDAC=4, LC3=5, OPUS=6`; `MAX=7` is a sentinel and
     * `INVALID=1000000` — both fall to [BtCodec.UNKNOWN]. Vendor codecs (Samsung Scalable,
     * aptX Adaptive) have no standard AOSP constant and are intentionally unmapped (their enum
     * members are kept dormant) — we say UNKNOWN, never guess.
     */
    private fun mapBtCodecType(codecType: Int): BtCodec = when (codecType) {
        0 -> BtCodec.SBC
        1 -> BtCodec.AAC
        2 -> BtCodec.APTX
        3 -> BtCodec.APTX_HD
        4 -> BtCodec.LDAC
        5 -> BtCodec.LC3   // AOSP SOURCE_CODEC_TYPE_LC3 (API 33+)
        6 -> BtCodec.OPUS  // AOSP SOURCE_CODEC_TYPE_OPUS (API 34+)
        else -> BtCodec.UNKNOWN // 7=MAX sentinel, vendor codecs, INVALID → honest unknown
    }

    /**
     * Receives [android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY] while the heretical
     * pipeline owns the output.
     *
     * A BT/wired device disconnect → **PAUSE** the heretical pipeline,
     * select Speaker immediately, close the stale endpoint stream, and remain paused until
     * the listener explicitly starts playback again, or a Bluetooth device arrives under
      * HERETICAL ([arrivalJob] takes the arrival and plays).
     *
     * Registered and unregistered with [registerHereticalReceivers] / [unregisterHereticalReceivers].
     */
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            if (outputOwner != OutputOwner.Heretical) return
            Log.i(TAG, "becomingNoisyReceiver: AUDIO_BECOMING_NOISY → speaker floor, paused, close stale stream")
            hereticalPipeline.armRouteDisconnectToSpeakerPauseBarrier()
            serviceScope.launch {
                hereticalPipeline.pauseForRouteDisconnectToSpeaker()
            }
        }
    }

    private var hereticalReceiversRegistered = false


    /**
     * Runtime-only witness coordinator for SAF root reachability.
     *
     * Constructed in [onCreate] and exposed to [PlaybackViewModel] via the Binder so the
     * ViewModel's [libraryFeed] rewire can read [unreachableRoots]. NOT persisted.
     *
     * One instance, never persisted. This service hosts the BroadcastReceiver.
     */
    internal lateinit var mountWitnessCoordinator: com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator
        private set

    /** Job managing the debounced probe re-fire so rapid hub events coalesce. */
    private var mountWitnessDebounceJob: kotlinx.coroutines.Job? = null
    private var mountWitnessReceiversRegistered = false

    /**
     * Receives ACTION_MEDIA_UNMOUNTED, ACTION_MEDIA_EJECT, and ACTION_MEDIA_MOUNTED.
     *
     * On any event: debounce [MOUNT_EVENT_DEBOUNCE_MS] (hub-bounce suppression),
     * then fire [MountWitnessCoordinator.probeRoots] on all current LibraryRoot grants.
     * A MOUNTED event re-probes so a newly attached drive's root leaves [unreachableRoots]
     * and the library walk and hide filter auto-update.
     *
     * Registered in [registerMountWitnessReceivers] / [unregisterMountWitnessReceivers].
     * Hosted on PlaybackService lifecycle.
     */
    private val mountEventReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            val action = intent.action ?: return
            if (action !in setOf(
                    android.content.Intent.ACTION_MEDIA_UNMOUNTED,
                    android.content.Intent.ACTION_MEDIA_EJECT,
                    android.content.Intent.ACTION_MEDIA_MOUNTED,
                )) return
            Log.d(TAG, "mountEventReceiver: $action — scheduling debounced probe")
            // Cancel any in-flight debounce and restart the timer (hub-bounce suppression).
            mountWitnessDebounceJob?.cancel()
            mountWitnessDebounceJob = serviceScope.launch {
                kotlinx.coroutines.delay(
                    com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator.MOUNT_EVENT_DEBOUNCE_MS
                )
                val roots = try {
                    com.voxmachinaaudio.player.data.db.AppDatabase
                        .getInstance(applicationContext)
                        .libraryRootDao()
                        .all()
                } catch (e: Exception) {
                    Log.w(TAG, "mountEventReceiver: failed to read LibraryRootDao — skipping probe", e)
                    return@launch
                }
                // Pass the currently-playing URI so the probe skips the active handle.
                // currentTrack() read inside the debounce coroutine runs on the serviceScope dispatcher;
                // must be serialised under queueLock against main-thread loadTracks()/mutations and
                // IO-thread advance() calls.
                val playingUri = synchronized(engine.queueEventBridge.queueLock) {
                    engine.queueEventBridge.queueManager.currentTrack()?.uriString
                }
                mountWitnessCoordinator.probeRoots(roots, currentlyPlayingUri = playingUri)
                Log.i(TAG, "mountEventReceiver: probe complete after $action")
            }
        }
    }

    /**
     * Register the mount-witness BroadcastReceiver for ACTION_MEDIA_* events.
     *
     * Idempotent (flag-guarded). Media actions require a non-empty data scheme ("file")
     * so the IntentFilter is configured accordingly. API-33 RECEIVER_NOT_EXPORTED is
     * applied on Tiramisu and above — these are system-broadcast actions so NOT_EXPORTED
     * is still correct (system broadcasts bypass that flag). Mirrors [registerHereticalReceivers].
     */
    private fun registerMountWitnessReceivers() {
        if (mountWitnessReceiversRegistered) return
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(android.content.Intent.ACTION_MEDIA_EJECT)
            addAction(android.content.Intent.ACTION_MEDIA_MOUNTED)
            addDataScheme("file") // Required — media actions without data scheme are never delivered.
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mountEventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(mountEventReceiver, filter)
        }
        mountWitnessReceiversRegistered = true
        Log.d(TAG, "registerMountWitnessReceivers: mount-event receiver armed")
    }

    /**
     * Unregister the mount-witness BroadcastReceiver.
     *
     * Idempotent — exception-swallowing pattern mirrors [unregisterHereticalReceivers].
     * Called in [onDestroy].
     */
    private fun unregisterMountWitnessReceivers() {
        if (!mountWitnessReceiversRegistered) return
        mountWitnessDebounceJob?.cancel()
        mountWitnessDebounceJob = null
        try {
            unregisterReceiver(mountEventReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered — safe to ignore.
        }
        mountWitnessReceiversRegistered = false
        Log.d(TAG, "unregisterMountWitnessReceivers: mount-event receiver disarmed")
    }

    /**
     * The arrival watcher. Armed by [registerHereticalReceivers],
     * cancelled by [unregisterHereticalReceivers].
     */
    private var arrivalJob: Job? = null

    /**
     * What the listener would do by hand on an arrival. Choose the
     * route as the picker does (save it, set the pipeline's cached selection, mini-flip a live
     * session), then press Play as [requestPlay] does once the transport has left Preparing.
     * [requestPlay] requests audio focus, so during a call it does not play.
     *
     * It waits out Preparing first, as the picker (greyed while Preparing) does: a pick made
     * while a session is still loading would be saved but the in-flight session would keep its
     * old route. The route is re-resolved only after that wait, since the list may have moved.
     */
    private suspend fun heedArrival(name: String) {
        hereticalPipeline.hereticalState.first { it != HereticalControllerState.Preparing }
        val route = btRouteRepository.routes.value
            .filter { it.productName == name }
            .let { named -> named.firstOrNull { it.profile == BtProfile.A2DP } ?: named.firstOrNull() }
        if (route == null) {
            Log.i(TAG, "heedArrival: '$name' left the route list before it could be chosen — nothing to do")
            return
        }
        Log.i(TAG, "heedArrival: '${route.productName}' (${route.profile}) arrived under HERETICAL — choosing it")
        btRoutePreferences.saveSelectedRoute(route.productName, route.profile)
        hereticalPipeline.setCachedSelectedRoute(
            HereticalRouteSelection.Bt(route.productName, route.profile),
        )
        if (hereticalPipeline.hasActiveSession) {
            Log.i(TAG, "heedArrival: session live — mini-flip onto '${route.productName}'")
            performHereticalMiniFlip()
        }
        if (hereticalPipeline.hereticalState.value != HereticalControllerState.Playing) {
            hereticalPipeline.hereticalState.first { it != HereticalControllerState.Preparing }
            Log.i(TAG, "heedArrival: transport settled — requestPlay")
            requestPlay()
        }
    }

    /**
     * Register heretical BroadcastReceivers: [codecConfigChangedReceiver] (BT codec shift)
     * and [becomingNoisyReceiver] (BT/wired disconnect → pause), and arm the
     * arrival watcher [arrivalJob].
     *
     * The watcher's baseline is the first settled (debounced [ARRIVAL_DEBOUNCE_MS]) list of
     * product names after arming, taken without action: on a cold start arming runs before the
     * repository's first refresh, so the list read at arming would be empty and an already
     * connected headset would be mistaken for an arrival. Every name
     * that appears in a later settled list is an arrival, and under [FidelityPolicy.HERETICAL]
     * the first listed one is taken and played via [heedArrival].
     *
     * Called by [flipUsbToHeretical] at step (8) after `owner = Heretical` is set.
     * Symmetric with [unregisterHereticalReceivers].
     */
    @OptIn(FlowPreview::class)
    private fun registerHereticalReceivers() {
        if (hereticalReceiversRegistered) return
        val codecFilter = IntentFilter(BT_ACTION_CODEC_CONFIG_CHANGED)
        val noisyFilter = IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(codecConfigChangedReceiver, codecFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(becomingNoisyReceiver, noisyFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(codecConfigChangedReceiver, codecFilter)
            registerReceiver(becomingNoisyReceiver, noisyFilter)
        }
        hereticalReceiversRegistered = true
        var previous: Set<String>? = null
        arrivalJob = serviceScope.launch {
            btRouteRepository.routes
                .map { routes -> routes.map(BtRoute::productName) }
                .debounce(ARRIVAL_DEBOUNCE_MS)
                .collect { names ->
                    val baseline = previous
                    if (baseline == null) {
                        previous = names.toSet()
                        return@collect
                    }
                    val arrived = firstArrival(baseline, names)
                    previous = names.toSet()
                    if (arrived != null && selectedPolicy.value == FidelityPolicy.HERETICAL) {
                        heedArrival(arrived)
                    }
                }
        }
        Log.d(TAG, "registerHereticalReceivers: codec-config-changed + becoming-noisy receivers + arrival watcher armed")
    }

    /**
     * Unregister heretical BroadcastReceivers: [codecConfigChangedReceiver] and
      * [becomingNoisyReceiver], and cancel the arrival watcher [arrivalJob].
     *
     * Called by [flipHereticalToUsb] before `owner = Usb` is set, and defensively in
     * [onDestroy].
     */
    private fun unregisterHereticalReceivers() {
        if (!hereticalReceiversRegistered) return
        arrivalJob?.cancel()
        arrivalJob = null
        try {
            unregisterReceiver(codecConfigChangedReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered — safe to ignore.
        }
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered — safe to ignore.
        }
        hereticalReceiversRegistered = false
        Log.d(TAG, "unregisterHereticalReceivers: codec-config-changed + becoming-noisy receivers + arrival watcher disarmed")
    }


    inner class LocalBinder : Binder() {
        val service: PlaybackService get() = this@PlaybackService
    }

    override fun onBind(intent: Intent): IBinder? {
        // If onCreate() exited early (startForeground denied), engine is uninitialized.
        // Returning null prevents onServiceConnected() from firing with a broken service,
        // avoiding a native crash from a null-dereferenced lateinit in release builds.
        if (!fullyInitialized) return null
        return binder
    }


    override fun onCreate() {
        super.onCreate()

        // Dump prior crash log if it exists (survives process death)
        val crashFile = java.io.File(cacheDir, "crash_log.txt")
        if (crashFile.exists()) {
            Log.e(TAG, "=== PRIOR CRASH LOG ===")
            crashFile.readText().lines().take(80).forEach { Log.e(TAG, it) }
            Log.e(TAG, "=== END CRASH LOG ===")
        }

        createNotificationChannel()

        // Immediately promote to foreground — satisfies Android's 10s window
        // for startForegroundService(). Idle notification shown until session starts.
        // Belt-and-suspenders: if startForeground() is denied (e.g. residual background
        // start path on API 31+), stop self cleanly rather than crash the process.
        // Type computed per promotion: at onCreate no
        // network session or download can be in play yet, so this is always
        // mediaPlayback alone (the narrow idle declaration).
        var idlePromotionTypes = currentForegroundServiceTypes()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val notification = buildIdleNotification()
                idlePromotionTypes = ForegroundServiceTypePolicy.promoteWithDataSyncFallback(
                    idlePromotionTypes, logDataSyncFallback,
                ) { startForeground(NOTIFICATION_ID, notification, it) }
            } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "startForeground denied — stopping self", e)
                stopSelf()
                return
            }
        } else {
            startForeground(
                NOTIFICATION_ID,
                buildIdleNotification(),
                idlePromotionTypes,
            )
        }
        lastForegroundTypes = idlePromotionTypes
        isForegrounded = true

        engine = PlaybackEngine(
            appContext = applicationContext,
            scope = serviceScope,
        )

        // Attach the engine's OWN
        // session-liveness StateFlow to the process-wide witness so a
        // WorkManager-scheduled BackfillWorker (which has no engine
        // reference of its own) can read real session-liveness truth rather
        // than a hardcoded false (see
        // EngineSessionLivenessWitness KDoc for the single-derivation-point
        // argument). Detached symmetrically in onDestroy below.
        com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness.attach(engine.sessionActive)

        // Re-apply the persisted NormalizationSource
        // BEFORE any session can build/call computeLinearGain. Same
        // synchronous-seed pattern as the HVC volume seed below
        // (kotlinx.coroutines.runBlocking on a DataStore .first() read) —
        // GainController.normalizationSource is in-memory only and defaults
        // to REPLAYGAIN on every fresh process; without this seed, a process
        // restart while LOUDNESS was the active selection silently reverts
        // application to REPLAYGAIN while the persisted acquisitionEnabled
        // preference keeps the scanner running (see
        // LoudnessAcquisitionPreferenceStore's fourth-key KDoc for the full
        // cure). A legacy/never-flipped install reads back the SAME
        // REPLAYGAIN default GainController's own field already carries, so
        // this seed is a structural no-op for every listener who has not
        // touched the LN/RG toggles.
        val persistedNormalizationSource = kotlinx.coroutines.runBlocking {
            com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
                .readNormalizationSourceOnce(applicationContext)
        }
        engine.setNormalizationSource(persistedNormalizationSource)

        // Re-apply the persisted RgSink alongside
        // the NormalizationSource seed above, so the (sink, source) PAIR is
        // coherent BEFORE any session builds / the first HVC SET_CUR dispatches.
        // GainController._rgSink is in-memory only and defaults to DIGITAL on
        // every fresh process; without this seed, a process restart while
        // LOUDNESS-on-HARDWARE was the active selection reverts the sink to
        // DIGITAL, orphaning the (still-persisted) LOUDNESS source — the DVC-off
        // listener, whose only route to Loudness Normalization is the HARDWARE
        // sink, loses it entirely (both LN toggles read OFF, no gain applies).
        // The seed lands before engine.refreshDevice() (the only onCreate call
        // that can trigger a first attach / first SET_CUR), so the direct
        // rgSinkFlow.value read in dispatchHvcSetCur observes the seeded value;
        // the rgSinkFlow collector is inert on its first emission by design
        // (prev == null), so it never fires a spurious resync on the seed. A
        // legacy/never-flipped install reads back the SAME DIGITAL default
        // GainController's own field already carries — a structural no-op.
        val persistedRgSink = kotlinx.coroutines.runBlocking {
            com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
                .readRgSinkOnce(applicationContext)
        }
        engine.setRgSink(persistedRgSink)

        // Seed the two Passage slider lengths (whole seconds, clamped on read)
        // before any session builds, beside the normalization seeds above. A never-set install reads 0 and 0
        // ("Seamless"), the engine's own defaults, so this seed is a structural no-op for every listener who has
        // not touched the sliders. The republish inside is inert: no session exists yet.
        // A corrupt or unreadable store defaults each length to 0 ("Seamless") and logs; it never fails onCreate.
        val persistedTransitionSeconds = try {
            kotlinx.coroutines.runBlocking {
                com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
                    .readTransitionSecondsOnce(applicationContext)
            }
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            Log.w(TAG, "Passage transition-seconds seed unreadable - defaulting to 0", t)
            0
        }
        val persistedSkipSeconds = try {
            kotlinx.coroutines.runBlocking {
                com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
                    .readSkipSecondsOnce(applicationContext)
            }
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            Log.w(TAG, "Passage skip-seconds seed unreadable - defaulting to 0", t)
            0
        }
        // Process-start seed: the engine takes both lengths from the store alone (the settings surface owns every later write).
        engine.setPassageSliders(persistedTransitionSeconds, persistedSkipSeconds)

        // Seed the stage's notch before
        // any session builds, from the toggle and the remembered notch the surface stores. The engine receives
        // `enabled ? notch : 0`, so a never-set install (toggle off) reads 0, the engine's own default (I1): a structural
        // no-op. Seeded here, not in the ViewModel, because a widget's play constructs the Service with no UI, and a
        // ViewModel-seeded store would leave that first session at notch 0. A corrupt or unreadable store defaults to off
        // (and logs); it never fails onCreate. The slider setter on the engine reads only its own fields until a DSD
        // session plays, so it is safe this early.
        val persistedTemperedEnabled = try {
            kotlinx.coroutines.runBlocking {
                com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.readEnabledOnce(applicationContext)
            }
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            Log.w(TAG, "Tempered toggle seed unreadable - defaulting to off", t)
            false
        }
        val persistedTemperedNotch = try {
            kotlinx.coroutines.runBlocking {
                com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.readNotchOnce(applicationContext)
            }
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            Log.w(TAG, "Tempered notch seed unreadable - defaulting to ${com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.DEFAULT_NOTCH}", t)
            com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.DEFAULT_NOTCH
        }
        // The seed is gated by the PERSISTED normalization source read above (the engine's source was seeded from it
        // just before; the order is load-bearing: source seed, then this). The session's policy is not known here (`_selectedPolicy` boots as SOURCE_MATCHING),
        // so the Penitent term is not applied at the seed; the heretical lane applies it at its per-create read (`getTemperedNotch`, below).
        engine.setTemperedSlider(
            com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.effectiveNotch(
                persistedTemperedEnabled,
                persistedTemperedNotch,
                com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.gateOpen(persistedNormalizationSource, penitent = false),
            ),
        )

        // Construct and wire ScrobbleOrchestrator.
        // Listener-Field Assigner Invariant: must land AFTER engine instantiation, BEFORE
        // the profilesPresent collector launch that can trigger session creation.
        val scrobbleDao = ScrobbleDatabase.getInstance(applicationContext).scrobbleDao()
        val lastFmTarget = LastFmTarget(
            apiClient = LastFmApiClient(
                apiKey = LastFmApiClient.BUILD_API_KEY,
                apiSecret = LastFmApiClient.BUILD_API_SECRET,
            ),
            sessionKeyProvider = { LastFmKeystore.loadSessionKey(applicationContext) },
            // enabledProvider reads the @Volatile cache field seeded after
            // stateStore init. Default false until the runBlocking seed writes the persisted
            // value — safe because sessions cannot start before engine.refreshDevice() at :3239+.
            enabledProvider = { cachedLastFmEnabled },
        )
        val listenBrainzTarget = ListenBrainzTarget(
            apiClient = ListenBrainzApiClient(),
            tokenProvider = { ListenBrainzKeystore.loadToken(applicationContext) },
            enabledProvider = { cachedListenBrainzEnabled },
        )
        scrobbleOrchestrator = ScrobbleOrchestrator(
            targets = listOf(lastFmTarget, listenBrainzTarget),
            scrobbleDao = scrobbleDao,
            scope = serviceScope,
            enqueueWork = { ScrobbleSubmissionWorker.enqueue(applicationContext) },
        )
        // Re-arm any rows a
        // prior process left pending. The orchestrator above only enqueues
        // the worker on a LIVE scrobble event (playing/threshold-fire) — if
        // the app was killed with rows still queued, nothing re-arms the
        // worker until the next such event, which may be a long time (or
        // never, for a track that never finishes) coming. Unconditional and
        // idempotent: ScrobbleSubmissionWorker.enqueue's own
        // ExistingWorkPolicy.KEEP means a call here that races a genuinely
        // live enqueue never double-schedules, and a fast no-op when the
        // queue is empty costs one WorkManager wake, not a resource leak.
        ScrobbleSubmissionWorker.enqueue(applicationContext)
        // engine.scrobbleListener holds the DECORATOR,
        // not the raw orchestrator — see playSessionDispatchListener's own KDoc.
        // scrobbleOrchestrator itself remains the reference threaded to
        // ServerEnrollmentFacade.ensureWired below (site 3's own contract wants
        // the orchestrator type specifically, not this wrapper).
        playSessionDispatchListener =
            com.voxmachinaaudio.player.audio.report.PlaySessionDispatchListener(scrobbleOrchestrator)
        engine.scrobbleListener = playSessionDispatchListener

        // Cold-start rehydration.
        // ensureWired is idempotent and safe regardless of whether a browse
        // session has EVER started in this process: it completes the sweep
        // itself if this call is the FIRST one to reach ServerEnrollmentFacade
        // (a widget/notification ACTION_PLAY queue-resume can construct this
        // Service without any browse session ever having opened), or merely
        // completes the deferred site-3 scrobble-target wiring if the browse
        // session's own onSessionStart already ran the sweep first — whichever
        // of the two callers is first wins the sweep, the other is a fast
        // no-op. Fire-and-forget on serviceScope — must not block onCreate;
        // zero enrolled servers makes this a fast
        // no-op. Caveat: this fire-and-
        // forget launch is timing-favorable, not structurally ordered ahead
        // of stream auth — the threshold-fire it services is bounded seconds
        // away from any track-open, but the STRUCTURAL guarantor that a
        // stream request carries valid auth is the resolver's own blocking
        // call (see AndroidPlaybackSourceResolver), not this launch's
        // completion order relative to it.
        // reporterScope MUST be passed here — this
        // call site is the ONLY one that ever holds the Service-scoped
        // CoroutineScope a JellyfinPlaySessionReporter registration needs, so
        // omitting it left PlaySessionReporter rehydration permanently
        // deferred after process death (no other ensureWired caller could
        // ever complete it).
        serviceScope.launch {
            com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
                .ensureWired(applicationContext, scrobbleOrchestrator, reporterScope = reporterScope)
        }

        // Hard ordering constraint: register profilesPresent collector as the
        // FIRST launch after engine instantiation, before any init that can trigger scan.
        // StateFlow's replay-current-value contract handles the gap between launch and
        // first collect subscription — this placement is defensive best practice.
        serviceScope.launch {
            engine.profilesPresent
                .filter { it }  // rising edge only — falling edges handled by detach path
                .collect { dispatchOnProfilesReady() }
        }

        // DownloadCoordinator — sequential download queue on service scope.
        // DataStore-backed ServerFolderStore uses the application Context so the
        // DataStore file is co-located with other app DataStores under data/data/.
        val serverFolderStore = ServerFolderStore(applicationContext)
        val cacheDirectoryManager = CacheDirectoryManager(serverFolderStore)
        downloadCoordinator = DownloadCoordinator(
            context = applicationContext,
            scope = serviceScope,
            cacheDirectoryManager = cacheDirectoryManager,
        )

        // Download activity is the second dataSync
        // predicate. isDownloadWorkActive() reads coordinator state directly at
        // each promotion; this collector re-promotes on BOTH edges — a
        // download beginning after a local-only promotion widens the running
        // foreground type at once, and its end narrows it at once.
        serviceScope.launch {
            downloadCoordinator.state
                .map { it.activeDownload is DownloadStatus.Active || it.queueDepth > 0 }
                .distinctUntilChanged()
                .collect { repromoteForegroundTypes() }
        }

        // Bridge fidelity-unverifiable download
        // refusals (E16) onto the VM-visible error surface. See [downloadErrorFlow] KDoc
        // for the cohort scope (MimeUnverifiable ONLY) and the seal posture. Translation +
        // per-server notification damping live in [DownloadErrorBridge]:
        // first MimeUnverifiable failure per server per service
        // lifetime emits the E16 error; later failures from the same server are logged
        // here, not emitted. Damping is UI-notification policy only — every download is
        // still refused.
        serviceScope.launch {
            downloadCoordinator.events.collect { event ->
                val bridged = downloadErrorBridge.bridge(event)
                if (bridged != null) {
                    _downloadErrorFlow.tryEmit(bridged)
                } else if (
                    event is DownloadEvent.Failed &&
                    event.reason is DownloadFailureReason.MimeUnverifiable
                ) {
                    Log.i(
                        TAG,
                        "E16 damped (server already notified this session): " +
                            "'${event.request.request.displayName}' — download still refused",
                    )
                }
            }
        }

        mediaSessionManager = MediaSessionManager(
            context = this,
            onPlay = { requestPlay() },
            onPause = { requestPause() },
            onStop = { requestStopPlayback() },
            onSkipNext = { requestSkipNext() },
            onSkipPrevious = { requestSkipPrevious() },
            onSeekTo = { posMs -> requestSeekTo(posMs) },
        )
        mediaSessionManager.initialize()

        // Construct the widget controller AFTER mediaSessionManager.initialize(): ordering is load-bearing,
        // since LesserWitnessController.onInitialize() calls getSessionToken(), which requires the session.
        lesserWitnessController = com.voxmachinaaudio.player.widget.LesserWitnessController(
            context = applicationContext,
            engine = engine,
            mediaSessionManager = mediaSessionManager,
            prefs = getSharedPreferences("vox_widget", Context.MODE_PRIVATE),
            scope = serviceScope,
        )
        lesserWitnessController.onInitialize()

        // Audio focus — policy-governed ducking
        audioFocusAdapter = AudioFocusAdapter(this) { rawAction ->
            handleFocusAction(rawAction)
        }

        // Service manages its own foreground state based on session activity.
        // Notification content + MediaSession state are handled by reactive sync —
        // this callback only manages foreground promotion/demotion and focus.
        engine.onSessionActiveChanged = sessionActive@{ active ->
            if (active) {
                // FIRST write — releases async-success CAS claim.
                // Must precede startForeground() to fire on the FGS-denied return@sessionActive
                // path (PlaybackService.kt line ~1982 stops self and returns before cleanup).
                recoveryInFlight.set(false)
                // Session active via any path satisfies the vow.
                setVow(false, cause = "sessionActive")
                awaitingFocusRecovery = false
                audioFocusAdapter.requestFocus()
                // Re-apply duck if session was recovered during a duckable transient focus loss.
                // The new GainSource starts at full gain; we must re-duck so playback doesn't
                // blast at 100% while ducked. Guard reads duck gain-state (engine.isDucked),
                // NOT resumeOnFocusGain — a session paused-for-focus must not trigger re-duck
                // here. The two states are orthogonal.
                if (engine.isDucked) {
                    engine.duck() // TRIPWIRE-ALLOWLIST: USB-only recovery re-duck in onSessionActiveChanged; outputOwner == Usb by invariant here
                    Log.i(TAG, "Re-ducked recovered session (duckable transient focus loss active)")
                }
                // Install/remove VolumeProvider at session assembly time.
                // Everything activates together — no split timing.
                //
                // Install gate is `structuralDvcEnabled || hvcPresent`: the cohort
                // (structuralDvcEnabled=false, hvcPresent=true) needs a VolumeProvider so the
                // I-ROCKER-PRIORITY truth-table cell "HVC present, DVC disabled → HARDWARE"
                // is reachable. The lambda's chooseSink() decides the sink;
                // the outer gate decides installation.
                // Negative scope: (false, false) → setPlaybackToLocal.
                // Install is extracted to installVolumeRouting()
                // so the granularity-change collector can re-install (VolumeProvider maxVolume
                // is fixed at construction and depends on N for the HVC-only cohort).
                installVolumeRouting()
                // Resolve the per-DAC granularity N for the freshly-active HVC session; the
                // re-install collector re-installs if it differs from the provisional value.
                if (hvcVolumeSinkActive) {
                    resolveHvcStepNForCurrentDevice()
                }
                // Promote to foreground with initial notification.
                // Read engine's isPaused to avoid false-playing window before first output.
                val title = engine.sessionDescription ?: "Vox Machina"
                val isPlaying = !engine.sessionPaused.value
                // Per-promotion type — mediaPlayback alone
                // for local playback; |dataSync only when network work is in
                // play at this instant. If the network predicate rises AFTER
                // this promotion (the combine collector sees session-active and
                // network-source truth slightly apart), the collector
                // re-promotes with the widened mask.
                var sessionPromotionTypes = currentForegroundServiceTypes()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        val notification = buildMediaNotification(playing = isPlaying, title = title)
                        sessionPromotionTypes = ForegroundServiceTypePolicy.promoteWithDataSyncFallback(
                            sessionPromotionTypes, logDataSyncFallback,
                        ) { startForeground(NOTIFICATION_ID, notification, it) }
                    } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
                        Log.w(TAG, "startForeground denied on session-active promotion — stopping self", e)
                        stopSelf()
                        return@sessionActive
                    }
                } else {
                    startForeground(
                        NOTIFICATION_ID,
                        buildMediaNotification(playing = isPlaying, title = title),
                        sessionPromotionTypes,
                    )
                }
                lastForegroundTypes = sessionPromotionTypes
                isForegrounded = true
                Log.i(TAG, "Foreground started (session active)")
            } else {
                // Focus abandonment is handled by onSessionEnded — NOT here.
                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, buildIdleNotification())
                // Preserve last-known position for lockscreen/notification during recovery.
                // Hardcoding 0 causes seekbar to flash 0:00 during err19/disconnect recovery.
                val lastState = engine.mediaSyncState.value
                mediaSessionManager.updatePlaybackState(
                    playing = false,
                    positionMs = lastState.positionMs,
                    durationMs = lastState.durationMs,
                )
                Log.i(TAG, "Session inactive — notification downgraded to idle")
            }
        }

        // HARDWARE-RG track-boundary trigger
        // (I-HARDWARE-RG-CONVERGE-STEADY-STATE, I-RG-LAMBDA-WIRED-AND-NULLED).
        //
        // PlaybackEngine.seedReplayGain fires this when gainController.rgSink.value ==
        // HARDWARE; we route to the coalesced wrapper so skip-mash / gapless rapid
        // track advance collapses to a single trailing-edge SET_CUR (I-RG-DISPATCH-COALESCED).
        // Lambda nulled in onDestroy alongside the other engine-lambda lifecycles.
        engine.onRgTrackBoundary = {
            serviceScope.launch { dispatchHvcResyncCoalesced("rg-track-boundary") }
        }
        // Loudness-late-seed HVC resync trigger. Fired ONLY by
        // PlaybackEngine.prefetchLoudnessSelectionForDrainSwap's async backstop when a
        // LATE-landing correction actually changes the applied loudness dB while HARDWARE
        // is live — distinct reason string from "rg-track-boundary" so the HVC dispatch
        // log can tell an ordinary boundary resync apart from a late self-heal correction.
        // Lambda nulled in onDestroy alongside the other engine-lambda lifecycles.
        engine.onLoudnessLateSeedCorrection = {
            serviceScope.launch { dispatchHvcResyncCoalesced("loudness-late-seed") }
        }
        // I-HARDWARE-RG-AUDIBLE-BOUNDARY: §TR6(b) HARDWARE-RG audible-boundary callback.
        // Fired from QueueEventBridge.applyBoundaryTransition (pacing thread) at the instant the
        // native reservoir wire-deploys the drain-swap boundary marker — so the HVC FU SET_CUR
        // re-seeds the new track's RG offset exactly when it becomes audible, not at §TR6(a)
        // causal-commit (which is reservoir-depth early).
        //
        // Fired at every track change except the withdrawn
        // arm (a declared limit), after that change's
        // publication of the heard state. It carries no level; the dispatch reads the HEARD
        // level (engine.heardNormalizationGainDbForHvc) inside hvcDispatchMutex, for every reason.
        // It also fires, once each, at a Passage crossfade's edge and at a
        // seek's disposal of a pending edge (through the engine's onPassageEdgeHardwareStep). While an edge is
        // pending the heard level is the outgoing track's held snapshot, so the DAC changes once per crossfade.
        //
        // Guard: only resync if the current sink is still HARDWARE at dispatch time. Sink may
        // have transitioned to DIGITAL between §TR6(a) and §TR6(b) (short skip on sink toggle);
        // the sink-transition collector (below) already dispatched the corrective SET_CUR in that
        // case, so no double-dispatch occurs regardless. The guard avoids a spurious HVC resync
        // when sink is DIGITAL/DISABLED at the moment the boundary fires.
        engine.onHardwareRgBoundary = {
            serviceScope.launch {
                if (engine.rgSinkFlow.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
                    dispatchHvcResyncCoalesced("hardware-rg-boundary")
                }
            }
        }

        // Loudness-selection resolver injection. Closes the engine→data package cycle: PlaybackEngine's
        // two loudness-prefetch methods would otherwise read
        // AppDatabase.getInstance(appContext).loudnessMeasurementDao()
        // directly, an engine-package Room read. This service
        // already owns AppDatabase for every OTHER data-layer touchpoint
        // (Sanctum, Codex, library scan, etc.) — this closure is that SAME
        // ownership extended one seam further: assemble the DAO read +
        // GainSourceCascade.select call here, in the data-adjacent layer,
        // and hand the engine only the RESULT via the injected lambda.
        //
        // Contract (see PlaybackEngine.loudnessSelectionResolver's own KDoc):
        // a successful DAO read (including a null/
        // unmeasured row) always resolves to a real Selection via the
        // cascade's own tag-bootstrap/SafeDuck tiers; a GENUINELY THROWN
        // DAO exception returns `null` from this lambda entirely — the two
        // engine-side call sites treat that identically to "resolver
        // absent," skipping the seed altogether (no seed at all on
        // a caught exception — that method's own KDoc: "indistinguishable,
        // gain-wise, from 'no live caller ran yet'"). Structured-concurrency
        // discipline: a CancellationException from the DAO read propagates
        // naturally (no catch clause swallows it); only ordinary Exceptions
        // are caught and turned into this lambda's own `null` return.
        //
        // Lambda nulled in onDestroy alongside the other engine-lambda
        // lifecycles.
        engine.loudnessSelectionResolver = resolver@{ songId, tags ->
            val stored = try {
                com.voxmachinaaudio.player.data.db.AppDatabase
                    .getInstance(applicationContext)
                    .loudnessMeasurementDao()
                    .findBySongId(songId)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w(
                    "PlaybackService",
                    "loudnessSelectionResolver: DAO read failed for songId=$songId (${e.message}) " +
                        "— no seed will occur this call, mirrors pre-injection no-seed-on-failure behavior",
                    e,
                )
                return@resolver null
            }
            com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
                measuredLufs = stored?.integratedLufs,
                measuredTruePeakDbtp = stored?.truePeakDbtp,
                sessionTags = tags,
            )
        }

        // The tempered row read, injected on the same contract as
        // loudnessSelectionResolver above (the DAO stays in this layer; the engine receives only the row). A row-less
        // track reads as TemperedRowRead(null); a thrown read returns null (logged), and the engine treats the track as
        // unresolved. A CancellationException propagates. Nulled in onDestroy beside loudnessSelectionResolver.
        engine.temperedRowResolver = resolver@{ songId ->
            val stored = try {
                com.voxmachinaaudio.player.data.db.AppDatabase
                    .getInstance(applicationContext)
                    .loudnessMeasurementDao()
                    .findBySongId(songId)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("PlaybackService", "temperedRowResolver: DAO read failed for songId=$songId (${e.message})", e)
                return@resolver null
            }
            com.voxmachinaaudio.player.engine.tempered.TemperedRowRead(
                stored?.let(com.voxmachinaaudio.player.data.loudness.TemperedRow::of),
            )
        }

        // The same grids for many songs at once, for arranging a shuffle by tempo, and who owns the output.
        engine.tempoEndsResolver = { songIds ->
            com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(applicationContext)
                .loudnessMeasurementDao()
                .tempoRows(songIds)
                .mapNotNull { row ->
                    val grid = row.tempoGrid?.takeIf { row.describesAudioOfSong() } ?: return@mapNotNull null
                    row.songId to com.voxmachinaaudio.player.engine.queue.BeatOrder.Ends(
                        grid.head.periodSec,
                        grid.tail.periodSec,
                    )
                }
                .toMap()
        }
        engine.usbOwnsOutput = { outputOwner == OutputOwner.Usb }

        // Tempo-row resolver injection, for the beat-matched crossfade. A failed read is a track without beats.
        engine.tempoGridResolver = resolver@{ songId ->
            try {
                val database = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(applicationContext)
                val row = database.loudnessMeasurementDao().findBySongId(songId) ?: return@resolver null
                val song = database.songDao().findSongById(songId) ?: return@resolver null
                row.tempoGrid.takeIf { row.describesAudioOf(song) }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("PlaybackService", "tempoGridResolver: DAO read failed for songId=$songId (${e.message})", e)
                null
            }
        }

        // HARDWARE-RG sink-transition collector
        // (I-RG-SINK-TRANSITION-CORRECTS-WITH-RATIONALE).
        //
        // Every flow transition where HARDWARE is involved on either side dispatches a
        // corrective SET_CUR. The HARDWARE → DIGITAL and HARDWARE → DISABLED dispatches
        // deliver the bare user setpoint (no RG offset) because DIGITAL-RG re-applies
        // the offset via PCM at GainController.computeLinearGain; leaving the FU at
        // userSetpoint + previousRgOffset would produce audible double-application.
        //
        // Ordering (I-RG-TRANSITION-ORDERING-LIVE-AT-MUTEX): GainController.setRgSink
        // writes _rgSink.value BEFORE any collector observes (StateFlow happens-before
        // semantics); by the time dispatchHvcSetCur reads engine.rgSinkFlow.value inside
        // hvcDispatchMutex.withLock, the post-transition value is in place. The SINK gate stays
        // live, but the offset is the HEARD track's level (a toggle inside a pending window is a
        // declared limit).
        //
        // Collector lifecycle: launched on serviceScope; torn down by serviceScope.cancel()
        // in onDestroy.
        serviceScope.launch {
            var prev: com.voxmachinaaudio.player.engine.gain.RgSink? = null
            engine.rgSinkFlow.collect { sink ->
                val p = prev
                if (p != null && HvcRgResyncDecider.shouldDispatchHvcRgResync(p, sink)) {
                    dispatchHvcResyncCoalesced("rg-sink-toggle")
                }
                prev = sink
            }
        }

        // HVC stale-gain-on-selector-flip handling. Mirrors the rgSinkFlow
        // collector immediately above exactly (same prev-tracking shape) —
        // this is the NormalizationSource sibling: an LN↔RG flip while
        // RgSink.HARDWARE is the live sink must dispatch a corrective SET_CUR,
        // or the Feature Unit holds the PRIOR source's baked-in dB offset
        // indefinitely while the readout already claims the new one. The
        // dispatch reads the HEARD source
        // (engine.heardNormalizationGainDbForHvc): a flip outside a pending
        // window acts at once; one made inside a pending window reaches the DAC
        // at that boundary, up to ~8 s on a network track, and held until resume
        // if paused inside the window (DIGITAL parity). See
        // NormalizationSourceResyncDecider's own KDoc for why this decider is
        // shaped differently from HvcRgResyncDecider (NormalizationSource
        // carries no sink information of its own — the live RgSink is read
        // independently at transition time via engine.rgSinkFlow.value).
        //
        // Collector lifecycle: launched on serviceScope; torn down by
        // serviceScope.cancel() in onDestroy — same as the rgSinkFlow sibling.
        serviceScope.launch {
            var prevSource: com.voxmachinaaudio.player.engine.gain.NormalizationSource? = null
            engine.normalizationSourceFlow.collect { source ->
                // ORDERING CONTRACT (load-bearing; protected by rgResyncGeneration's
                // trailing-edge coalescing, NOT by textual structure): per LOUDNESS-source
                // flip this collector runs, in order — (1) a synchronous
                // dispatchHvcResyncCoalesced("normalization-source-toggle") reading the
                // HEARD level (inside a pending window see the
                // collector's comment above): outside one the new source with its
                // pre-reseed, possibly stale level; (2)
                // requestHereticalGainRefresh(); (3) reseedLoudnessGainForCurrentTrack(),
                // whose change-detected late correction (async at the non-0L resolver
                // tail; synchronous at the 0L unity-reset bail) mints a SECOND dispatchHvcResyncCoalesced
                // ("loudness-late-seed") at a LATER generation. Convergence to the correct FU
                // value rests on that later generation winning the coalescing gate — a future
                // arm added here MUST preserve that the reseed's correction still mints the
                // newest generation, or the FU can settle on the stale early dispatch.
                val p = prevSource
                if (p != null &&
                    com.voxmachinaaudio.player.audio.hvc.NormalizationSourceResyncDecider
                        .shouldDispatchNormalizationSourceResync(p, source, engine.rgSinkFlow.value)
                ) {
                    dispatchHvcResyncCoalesced("normalization-source-toggle")
                }
                prevSource = source
                // Keep the heretical computeRg seam's store-sourced mirror current,
                // same shape as cachedRgEnabled/cachedRgMode above. Push a
                // live refresh into the heretical gain path on every flip
                // (mirrors the RG-enabled/RG-mode collectors' own
                // requestHereticalGainRefresh() call) so a LOUDNESS<->RG
                // toggle takes effect immediately rather than waiting for
                // the next unrelated gain-refresh trigger.
                cachedNormalizationSource = source
                requestHereticalGainRefresh()
                // Reseed the digital loudness
                // scalar immediately on flip-to-LOUDNESS (no-op unless LOUDNESS is now
                // live; see PlaybackEngine.reseedLoudnessGainForCurrentTrack's own KDoc
                // for the INV-3 gate and the INV-IL-9 mid-hop re-check).
                engine.reseedLoudnessGainForCurrentTrack()
            }
        }

        // Session end — governs focus lifecycle for recovery
        engine.onSessionEnded = { userInitiated ->
            if (userInitiated) {
                // User stopped playback — abandon focus, no recovery.
                // Clear captured focus-pause intent: session boundary.
                // abandonFocus() is the paired reset site.
                // Threading: onSessionEnded runs on the IO thread; setResumeOnFocusGain
                // marshals the write onto the main thread. All other work in this lambda
                // (abandonFocus, awaitingFocusRecovery, recoveryInFlight, Trigger A) remains
                // on the caller thread — only the flag write marshals.
                setResumeOnFocusGain(false, "onSessionEnded-user")
                audioFocusAdapter.abandonFocus()
                awaitingFocusRecovery = false
                Log.i(TAG, "User-initiated stop — focus abandoned")
            } else {
                // Non-user-initiated death — keep focus listener alive for recovery
                // Don't abandon focus — we need AUDIOFOCUS_GAIN to trigger recovery

                // Symmetric clear: if recoveryInFlight is still set from a prior attempt whose
                // onSessionActiveChanged will never fire (Coordinator FSM Rejected/Aborted path),
                // release it here so Trigger A's CAS claim below can proceed. This executes on
                // the caller thread, before the Trigger A coroutine body runs — no TOCTOU risk.
                recoveryInFlight.set(false)

                awaitingFocusRecovery = true
                Log.i(TAG, "Session failure — focus kept for recovery")

                // Trigger A: write failure with device still present, no focus loss
                if (engine.hasDacConnected) {
                    serviceScope.launch {
                        delay(500)  // Let USB host controller settle
                        // Existing guards first — gate-not-met, no CAS claim yet
                        if (!awaitingFocusRecovery || !engine.hasRecoveryBookmark) return@launch
                        val autoPlay = stateStore.autoPlayOnConnect.first()
                        if (!autoPlay) {
                            // autoplay-OFF: bookmark preserved for user press. No engine call.
                            // Vow stays held (gate-not-met — autoPlay preference not met,
                            // no CAS-claim made, no engine rejection occurred).
                            Log.i(TAG, "Trigger A: device present, autoplay OFF — bookmark preserved")
                            return@launch
                        }
                        // CAS claim AFTER all gate-not-met guards
                        if (!recoveryInFlight.compareAndSet(false, true)) return@launch
                        awaitingFocusRecovery = false  // pre-clear (one-shot)
                        Log.i(TAG, "Trigger A: device present, autoplay ON — recovering")
                        val recovered = engine.tryRecovery()
                        if (!recovered) {
                            // v7: terminal engine rejection — vow clears uniformly
                            setVow(false, cause = "Trigger A engine-rejected")
                            recoveryInFlight.set(false)  // sync failure release
                        }
                        // success: setVow(false) fires via onSessionActiveChanged rising-edge;
                        // callback also releases recoveryInFlight
                    }
                }
            }
        }

        // Construct HereticalPipeline (construction is cheap).
        // The QueueManager adapter bridges the shared QueueManager to HereticalQueueSource —
        // the heretical pipeline never imports QueueManager directly (segregation law, charter.H1).
        // acquireOutput() is NOT called here — gated by the flip FSM (owner == None).
        val queueManagerAdapter = object : HereticalQueueSource {
            // engine.queueEventBridge is internal (same :app module); queueManager is internal too.
            // This adapter is the only cross-package touch. The heretical pipeline never imports
            // QueueManager — only this service-side adapter does (segregation law, charter.H1).
            //
            // ALL heretical-road QueueManager access is serialised
            // under engine.queueEventBridge.queueLock — the SAME monitor used by the covenant road
            // via dispatchQueueEvent. The lock discipline spans TWO surfaces:
            //   (a) THIS adapter (IO completion thread — HereticalQueueWorker callbacks): every
            //       property getter and advance()/previous() call below is wrapped in synchronized(ql).
            //   (b) PlaybackService call-sites (main thread / serviceScope): requestStartQueuePlayback
            //       (loadTracks), the session-factory lambdas (readRequestIdentity/
            //       getDisplayName), probeActiveDsdWitness, currentSharedQueueSnapshot,
            //       mountEventReceiver, and requestRemoveFromQueueByEntryId (single-block TOCTOU fix).
            // Both surfaces are required — locking only one side does not establish mutual exclusion.
            private val qm get() = engine.queueEventBridge.queueManager
            private val ql get() = engine.queueEventBridge.queueLock
            override val currentTrackUri: String?
                get() = synchronized(ql) { qm.currentTrack()?.uriString }
            override val currentTrackTitle: String?
                get() = synchronized(ql) { qm.currentTrack()?.displayName }
            override val currentTrackArtist: String?
                get() = synchronized(ql) { qm.currentTrack()?.artist }
            override val currentTrackAlbumArtUri: String?
                get() = synchronized(ql) { qm.currentTrack()?.albumArtUri }
            override val currentTrackDurationMs: Long
                // -1L by design: the display's last fallback reads it as unknown, and HereticalQueueWorker's content
                // target is the UNKNOWN_DURATION_FRAMES ceiling whatever this returns. The library length reaches the
                // display alone; a stream's catalog length also reaches the cut test; neither reaches the content target.
                get() = -1L
            // A local library row's stored length, display only.
            override val currentTrackStoredDurationMs: Long
                get() = synchronized(ql) { hereticalStoredDisplayLengthMs(qm.currentTrack()) }
            // Library song ID for cantorsAnchor reducer.
            // The QueueManager's Track carries the library song ID; we expose it here so
            // SanctumWriter.recordHereticalCompletion can populate songId on completion rows.
            //
            // The guard is `!= 0L`,
            // NOT `> 0L`. Every scanned library song's id is a NEGATIVE
            // synthetic value (FilesystemScanPolicy.fnv1aNegative); `0L` is the unset/
            // no-library sentinel (OneFilePlaybackRequest.id default). A `> 0L` guard would
            // null out every valid SAF/library id on the wayward road, dropping its songId
            // from the Sanctum completion row and undercounting wholeTrackCountsSinceUnion,
            // days-since, and per-song wayward attribution. `!= 0L` keeps the negative
            // synthetic id and excludes only the true no-library sentinel — mirroring the
            // covenant-arm SanctumWriter fix exactly.
            override val currentTrackSongId: Long?
                get() = synchronized(ql) { qm.currentTrack()?.id?.takeIf { it != 0L } }
            override fun hasNext(): Boolean = synchronized(ql) { qm.nextTrack() != null }
            override fun advance() {
                // Serialised under queueLock.
                // advance() runs on the IO completion thread; must not race main-thread
                // requestSetShuffleMode / requestSetRepeatMode or the toggle-handler snapshot read.
                synchronized(ql) { qm.advance() }
                signalQueueView()
            }
            override fun previous() {
                // Pass 0L elapsed — always retreat (no 3-second restart threshold).
                // The elapsed-threshold logic is a transport-layer concern owned by
                // the PlaybackService caller (requestSkipPrevious), not the queue model.
                // Serialised under queueLock.
                synchronized(ql) { qm.retreat(elapsedMs = 0L) }
                signalQueueView()
            }
            // ── The running session's join ──
            override val currentEntryId: Long?
                get() = synchronized(ql) { qm.currentEntryId() }
            // Published by the queue at every change; read without queueLock, under the source's own lock.
            override val publishedNextEntryId: Long?
                get() = qm.publishedNextEntryId
            override fun advanceIfNext(from: Long, to: Long): Boolean =
                synchronized(ql) { qm.advanceIfNext(from, to) }.also { signalQueueView() }
        }
        // Class-level reference so
        // computeHereticalGain (a class method) can read currentTrackSongId; see
        // hereticalQueueSourceRef's own KDoc for the full rationale.
        hereticalQueueSourceRef = queueManagerAdapter
        hereticalPipeline = HereticalPipeline(
            appContext = applicationContext,
            scope = serviceScope,
            queueSource = queueManagerAdapter,
            // The request's identity: songId, URI, MIME and DSD witness from ONE observation of the queue's current track. The factory
            // lambdas run on the IO/session-build thread, bypass the locked adapter properties and call queueManager
            // directly, so the read is serialised under queueLock like every other heretical qm read. OneFilePlaybackRequest is immutable, so every field
            // is derived from the one track. The host self-detects DSD (engine is dark under HERETICAL, so its activeDsdStreamInfo is null by
            // construction); the witness is probed from THAT track's URI, outside the lock (see probeActiveDsdWitness(): a tri-state).
            readRequestIdentity = {
                val track = synchronized(engine.queueEventBridge.queueLock) { engine.queueEventBridge.queueManager.currentTrack() }
                hereticalRequestIdentity(track)
            },
            // The next entry of a running session: its id and request from ONE queueLock hold; the identity, which may
            // parse the file, is built later, off the pacing thread.
            readNextTrack = {
                val (entryId, track) = synchronized(engine.queueEventBridge.queueLock) {
                    val qm = engine.queueEventBridge.queueManager
                    val id = qm.trueNextEntryId()
                    id to id?.let(qm::trackOfEntryId)
                }
                if (entryId == null || track == null) null
                else com.voxmachinaaudio.player.heretical.session.HereticalNextTrack(
                    entryId = entryId,
                    uri = track.uriString,
                    displayName = track.displayName,
                    request = { hereticalRequestIdentity(track) },
                )
            },
            getDisplayName = { synchronized(engine.queueEventBridge.queueLock) { engine.queueEventBridge.queueManager.currentTrack()?.displayName } },
            // ── DSP config lambdas (engine → heretical mapping at the service boundary) ──
            // The service imports both engine.dsp.* and heretical.dsp.*; mapping is field-by-field
            // since the types are structurally identical copies. The mapping
            // lives here — not inside heretical/ (which must not import engine.*).
            getEqConfiguration = { mapEngineEqConfig(engine.eqConfiguration) },
            // The convolver pair reads the engine's WANTED room (its one intent): the lane builds from what the
            // listener asked for, not from what the USB lane built.
            getConvolverConfiguration = { mapEngineConvolverConfig(engine.convolverConfiguration) },
            getLoadedConvolverIr = { mapEngineConvolverIr(engine.loadedConvolverIr) },
            getCrossfeedConfiguration = { mapEngineCrossfeedConfig(engine.crossfeedConfiguration) },
            getAuditoryCompConfiguration = { mapEngineAuditoryCompConfig(engine.auditoryCompConfiguration) },
            getResamplerFilterMode = { mapEngineResamplerFilterMode(engine.resamplerFilterModeLive) },
            // RG boundary computation lambda: one computeRg lambda replaces three engine-reading lambdas.
            // Body lives here (PlaybackService, outside the seal) — only plain primitives cross
            // into heretical/. Reads enabled/mode from the @Volatile service-level store mirrors
            // (cachedRgEnabled / cachedRgMode) seeded from the stateStore collectors,
            // severing the lambda's dependency on engine.* state entirely.
            // computeRg is NormalizationSource-aware, delegating to the
            // side-effect-free HereticalGainResolver.resolve core via computeHereticalGain.
            // See that method's and HereticalGainResolver's own KDoc for the full
            // source-dispatch shape and the synchronous-only-read constraint this respects.
            computeRg = { trackGainDb, trackPeak, albumGainDb, albumPeak, isOpus, creditDb, measured ->
                computeHereticalGain(trackGainDb, trackPeak, albumGainDb, albumPeak, isOpus, creditDb, measured)
            },
            // Heretical sanctum telemetry
            sanctumWriter = SanctumWriter.getInstance(applicationContext),
            getPolicy = { selectedPolicy.value },
            // ── The stage's lambdas ──
            // The notch is the engine's own live slider (the BassPrint surface's `enabled AND gate ? notch : 0`, seeded at onCreate); the reader is the per-songId suspend row read, resolved here (outside the seal) through the
            // engine's ONE pure resolver and handed over as heretical-owned primitives.
            // The Penitent term is applied here, per create, where the policy is at hand: Penitent forces ReplayGain, so the gate
            // withholds BassPrint there even when the stored source says LOUDNESS (the engine's field carries the source term, the view model's feed; the seed cannot know the policy).
            getTemperedNotch = {
                if (com.voxmachinaaudio.player.persistence.TemperedPreferenceStore.gateOpen(
                        engine.normalizationSourceFlow.value,
                        penitent = selectedPolicy.value == FidelityPolicy.PENITENT,
                    )
                ) engine.temperedSlider else 0
            },
            readTemperedSnapshot = { songId, notch, policy -> readHereticalTemperedSnapshot(songId, notch, policy) },
            // Every create abandons a startup restore still pending (it is out of time; the card states it).
            // The lane never imports engine.*; the call is handed over here.
            abandonRoomRestore = { engine.abandonRoomRestore() },
            getTransitionSeconds = { engine.transitionSecondsLive },
            getSkipSeconds = { engine.skipSecondsLive },
            readTempoGrid = { songId -> engine.tempoGridResolver?.invoke(songId) },
        )
        hereticalPipeline.onCrossfadeAudible = { signalQueueView() }
        hereticalPipeline.onSkipSettled = { signalQueueView() }
        engine.laneShuffle = object : com.voxmachinaaudio.player.engine.queue.LaneShuffle {
            override val isLive: Boolean
                get() = outputOwner == OutputOwner.Heretical && selectedPolicy.value == FidelityPolicy.HERETICAL
            override val isHandOverOpen: Boolean get() = hereticalPipeline.isHandOverOpen
            override fun onArranged() = signalQueueView()
        }
        // The published view is built off the main and pacing threads: it copies the whole queue under its lock.
        hereticalQueueView = publishQueueView(queueViewSignals, CoroutineScope(serviceScope.coroutineContext + Dispatchers.Default)) {
            if (outputOwner == OutputOwner.Heretical) currentSharedQueueSnapshot()?.let(::heldWhileSkipping) else null
        }

        // Seed activePipeline with the USB adapter (default). This is the correct
        // initial state because outputOwner boots as OutputOwner.Usb and _selectedPolicy boots
        // as SOURCE_MATCHING. The subsequent applyFidelityPolicy(persist=false) call will switch the value
        // to hereticalPipeline if the persisted policy is HERETICAL (via acquireHeretical()),
        // or leave it as EnginePlaybackController for USB values.
        // Construct EnginePlaybackController once; acquireUsb() reuses the field.
        enginePlaybackController = EnginePlaybackController(engine, serviceScope)
        _activePipeline = MutableStateFlow(enginePlaybackController)

        // Wire HereticalPipelineEvent → service-level actions.
        // SessionCompleted / SessionError / SessionRejected trigger MediaSession, notification,
        // and audio-focus updates. Queue advancement for natural track completion is handled
        // internally by HereticalQueueWorker; we handle the cross-cutting service concerns here.
        hereticalPipeline.onPipelineEvent = { event ->
            when (event) {
                is HereticalPipelineEvent.SessionCompleted -> {
                    Log.d(TAG, "onPipelineEvent: SessionCompleted framesWritten=${event.positionFrames}")
                    // The track ended where a decoded frame changed shape; it has
                    // completed and the queue has advanced. The decode-failure notice is raised once into the same
                    // inbox as the engine lane's (it folds repeats by count; a historical report, it stands until
                    // dismissed).
                    if (event.endedAtShapeChange) {
                        engine.addError(decodeEndedAtShapeChangeNotice(System.nanoTime()))
                    }
                    // Natural completion: HereticalQueueWorker already advanced the queue and
                    // started the next track. If the queue is exhausted (no next track started),
                    // update MediaSession to stopped / idle state and demote the notification.
                    serviceScope.launch {
                        val state = hereticalPipeline.mediaSyncState.value
                        if (!state.isPlaying) {
                            mediaSessionManager.updatePlaybackState(
                                playing = false,
                                positionMs = state.positionMs,
                                durationMs = state.durationMs,
                            )
                        }
                    }
                }
                is HereticalPipelineEvent.SessionError -> {
                    Log.e(TAG, "onPipelineEvent: SessionError — ${event.message}")
                    // Surface error via notification downgrade; abandon focus only if no
                    // recovery is expected (heretical always has the speaker as floor).
                    serviceScope.launch {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager.notify(NOTIFICATION_ID, buildIdleNotification())
                    }
                    // Step 1: gate emission — only surface the error while Heretical
                    // owns the output. A late SessionError arriving after a flip-to-USB (race
                    // between pipeline teardown and FSM update) must not leak onto the USB surface.
                    if (outputOwner == OutputOwner.Heretical) {
                        // D12: surface heretical session errors to the VM's _errors flow.
                        val errId = hereticalErrorIdCounter.getAndIncrement()
                        _hereticalErrorFlow.tryEmit(
                            EngineError(
                                id = errId,
                                code = "H01",
                                summary = "Heretical session error [H01]",
                                detail = event.message,
                            )
                        )
                    } else {
                        Log.d(TAG, "onPipelineEvent: SessionError suppressed — owner=$outputOwner (not Heretical)")
                    }
                }
                is HereticalPipelineEvent.SessionRejected -> {
                    Log.w(TAG, "onPipelineEvent: SessionRejected — ${event.reason}")
                    serviceScope.launch {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager.notify(NOTIFICATION_ID, buildIdleNotification())
                    }
                    // Step 1: gate emission — only surface the rejection while Heretical
                    // owns the output. INV-3: no stale H02 may survive a flip back to USB.
                    if (outputOwner == OutputOwner.Heretical) {
                        // D12: surface heretical session rejections to the VM's _errors flow.
                        val errId = hereticalErrorIdCounter.getAndIncrement()
                        _hereticalErrorFlow.tryEmit(
                            EngineError(
                                id = errId,
                                code = "H02",
                                summary = "Heretical session rejected [H02]",
                                detail = event.reason,
                            )
                        )
                    } else {
                        Log.d(TAG, "onPipelineEvent: SessionRejected suppressed — owner=$outputOwner (not Heretical)")
                    }
                }
                is HereticalPipelineEvent.SessionEmpty -> {
                    // Empty heretical queue on a policy flip — a benign
                    // empty state, NOT a rejection. Emit NO EngineError (no spurious H02 banner),
                    // but retain the idle-notification refresh the SessionRejected arm performs so
                    // a stale non-idle notification is still demoted.
                    Log.d(TAG, "onPipelineEvent: SessionEmpty — empty heretical queue, no error surfaced")
                    serviceScope.launch {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager.notify(NOTIFICATION_ID, buildIdleNotification())
                    }
                }
                is HereticalPipelineEvent.SessionCancelled -> {
                    // Explicit stop/skip — expected, no service action needed.
                    Log.d(TAG, "onPipelineEvent: SessionCancelled at frame=${event.positionFrames}")
                }
            }
        }

        // FIX D-1: heretical foreground promotion — observe hereticalPipeline.hereticalState
        // (the HereticalControllerState-typed flow) to promote/demote the foreground service
        // as the heretical session becomes active. Mirrors the engine.onSessionActiveChanged
        // callback (USB path, ~:1925) but driven by the heretical FSM. Only fires when
        // outputOwner == Heretical to prevent USB-path interference.
        //
        // Uses hereticalPipeline.hereticalState (HereticalControllerState-typed) rather
        // than hereticalPipeline.controllerState (TransportState-typed) because this collector
        // needs the concrete enum values for the `isPlaying` sub-predicate below.
        serviceScope.launch {
            var wasPlaying = false
            hereticalPipeline.hereticalState.collect { state ->
                val nowPlaying = state == HereticalControllerState.Playing ||
                    state == HereticalControllerState.Paused
                if (outputOwner != OutputOwner.Heretical) {
                    // Not the active owner — suppress entirely; USB path manages foreground.
                    wasPlaying = false
                    return@collect
                }
                if (nowPlaying && !wasPlaying) {
                    // Session became active — promote to foreground.
                    audioFocusAdapter.requestFocus()
                    val syncState = hereticalPipeline.mediaSyncState.value
                    val title = syncState.title ?: "Vox Machina"
                    val isPlaying = state == HereticalControllerState.Playing
                    // Per-promotion type (see the USB
                    // session-active site for the rising-edge widening note).
                    var hereticalPromotionTypes = currentForegroundServiceTypes()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        try {
                            val notification = buildMediaNotification(playing = isPlaying, title = title)
                            hereticalPromotionTypes = ForegroundServiceTypePolicy.promoteWithDataSyncFallback(
                                hereticalPromotionTypes, logDataSyncFallback,
                            ) { startForeground(NOTIFICATION_ID, notification, it) }
                        } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
                            Log.w(TAG, "FIX D-1: startForeground denied (heretical) — stopping self", e)
                            stopSelf()
                            return@collect
                        }
                    } else {
                        startForeground(
                            NOTIFICATION_ID,
                            buildMediaNotification(playing = isPlaying, title = title),
                            hereticalPromotionTypes,
                        )
                    }
                    lastForegroundTypes = hereticalPromotionTypes
                    isForegrounded = true
                    Log.i(TAG, "FIX D-1: foreground started (heretical session active — state=$state)")
                } else if (!nowPlaying && wasPlaying) {
                    // Session became inactive — demote notification.
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.notify(NOTIFICATION_ID, buildIdleNotification())
                    Log.i(TAG, "FIX D-1: notification demoted (heretical session ended — state=$state)")
                }
                wasPlaying = nowPlaying
            }
        }

        // Lesser Witness heretical variant write path.
        //
        // The controller internally subscribes to engine.playbackDiagnostics (USB path) in
        // attemptInitialize(). Heretical diagnostics are separate: they arrive via the merged
        // pipelineDiagnosticsFlow when selectedPolicy == HERETICAL. We subscribe here (after
        // both lesserWitnessController AND hereticalPipeline are initialized) and dispatch
        // HereticalDiagnostics to the controller's heretical method. PlaybackDiagnostics values
        // from this flow are handled by the controller's own internal subscription — we only
        // call through on the heretical branch to avoid double-processing the engine path.
        serviceScope.launch {
            pipelineDiagnosticsFlow.collect { diag ->
                if (diag is HereticalDiagnostics) {
                    lesserWitnessController.onHereticalDiagnosticsChanged(diag)
                }
                // PlaybackDiagnostics branch: controller's internal engine.playbackDiagnostics
                // subscription handles it. No-op here to avoid duplicate updates.
            }
        }

        // Bounded Malediction Daemon (lifecycle binding at service boundary).
        // ORDERING: constructed HERE — before the cold-start runBlocking { applyFidelityPolicy(...) }
        // below — so that a persisted-HERETICAL cold boot's flipUsbToHeretical() can quiesce the
        // daemon (I-DAEMON-QUIESCED-BEFORE-HERETICAL). The daemon's constructor needs only
        // `this`, `serviceScope`, and engine flows — all available at this point. `stateStore`
        // is NOT required by the daemon; it is initialized immediately below.
        // All three predicates derived here; daemon receives the single conjoined Flow<Boolean>.
        boundMaledictionConfigStore = BoundMaledictionConfigStore(this, serviceScope)

        val usbGranted = engine.coordinatorSnapshot
            .map { it.hardwareState == HardwareState.DEVICE_ATTACHED_PERMITTED }
            .distinctUntilChanged()

        val audiblyPlaying = combine(engine.sessionActive, engine.sessionPaused) { active, paused ->
            active && !paused
        }.distinctUntilChanged()

        val settingsEnabled = boundMaledictionConfigStore.enabled

        val shouldBeBound = combine(usbGranted, audiblyPlaying, settingsEnabled) { u, p, s ->
            u && p && s
        }.distinctUntilChanged()

        boundMaledictionDaemon = BoundMaledictionDaemon(
            context = this,
            shouldBeBound = shouldBeBound,
            scope = serviceScope,
        )

        // Forward daemon state changes to PlaybackDiagnostics (diag.P3 — no parallel observables).
        // charter.§I.6: mapping from service-layer BoundMaledictionDaemon.State to engine-layer
        // DaemonState happens here at the service boundary, not inside PlaybackEngine.
        serviceScope.launch {
            boundMaledictionDaemon!!.stateFlow.collect { state ->
                engine.updateDaemonState(state.toDaemonState())
            }
        }

        // stateStore must be initialized before the DataStore/persistence
        // tier is used by applyFidelityPolicy or any downstream seed.
        stateStore = PlaybackStateStore(this)
        dsdOverrideStore = com.voxmachinaaudio.player.persistence.DsdOverrideStore(this)

        wideOutputTargetStore = com.voxmachinaaudio.player.persistence.WideOutputTargetStore(this)
        // Seed before refreshDevice, including its scan-completion autoplay. The provider reads
        // the actual attached identity synchronously; no pipeline can race an async store load.
        wideOutputTargetsByDevice = kotlinx.coroutines.runBlocking { wideOutputTargetStore.loadAll() }
        engine.setWideOutputTargetProvider {
            val dac = engine.currentDevice
            if (dac == null) com.voxmachinaaudio.player.common.WideOutputTarget.AUTO
            else wideOutputTargetsByDevice[dac.vendorId to dac.productId]
                ?: com.voxmachinaaudio.player.common.WideOutputTarget.AUTO
        }
        whetstoneOverrideStore = com.voxmachinaaudio.player.persistence.WhetstoneOverrideStore(this)
        hvcQuirksStore = com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore(this)

        // Startup load → applyFidelityPolicy(persist=false).
        // applyFidelityPolicy is the sole DataStore writer for the "fidelity_policy" key.
        // persist=false: the value is already correct in DataStore; no write-ahead needed on cold start.
        //
        // I-COLD-START-NO-SPURIOUS-CLAIM: this MUST run synchronously before registerUsbReceivers()
        // so that outputOwner reflects the persisted policy before the USB arming check below.
        // runBlocking is justified: single DataStore read (~1ms), cold-launch path only,
        // matches the established seed pattern used for digital volume, HVC, scrobble flags, etc.
        //
        // A stored MODULATED_DSD creed is NOT applied against the
        // null-profile window - the trigger holds it until the first witnessed DAC profile decides (a
        // native alternate applies it, none consumes it) and Bit Perfect stands in until then.
        kotlinx.coroutines.runBlocking {
            // Before the first session, and before the stored policy is read:
            // a stored WIDE moves to SOURCE_MATCHING once, with its marker in the same edit; then the
            // retired Bellows and Vernier Gauge pins are swept, the notice raised before any key is removed.
            // Both are idempotent and re-run safely at every start.
            stateStore.migrateStoredWideToSourceMatching()
            com.voxmachinaaudio.player.persistence.AnnexPinRetirementSweep.forContext(this@PlaybackService, stateStore).run()
            val policy = stateStore.loadFidelityPolicy()
            creedWitnessTrigger.coldStart(policy)
        }

        // Contained Heresy: seed digital volume level synchronously before first session.
        // Same synchronous-DataStore-seed pattern as Channel Balance and RG. Seeds both
        // cachedDigitalVolumeLevel (for onSessionActiveChanged) and gainController.digitalVolumeDb
        // (via engine) so RenderTruth.PcmRender captures the correct value at build time.
        // Unconditional engine push is safe — GainController.computeLinearGain gates on
        // structuralDvcEnabled (session-captured at build time), not the live flag. With no
        // session yet, the dB value is retained in gainController.digitalVolumeDb but produces
        // unity gain until the first session captures dvcEnabled=true.
        val initialVolumeLevel = kotlinx.coroutines.runBlocking {
            stateStore.digitalVolumeLevel.first()
        }
        cachedDigitalVolumeLevel = initialVolumeLevel
        engine.setDigitalVolumeDb((initialVolumeLevel / 100f) * 60f - 60f)

        // Keep cache synced from DataStore for Settings slider changes.
        serviceScope.launch {
            stateStore.digitalVolumeLevel.collect { level ->
                cachedDigitalVolumeLevel = level
            }
        }

        // Seed HVC volume setpoint from DataStore.
        // Same synchronous-seed pattern as cachedDigitalVolumeLevel. Seeds before any session
        // builds so the first-attach path has a valid starting setpoint.
        val initialHvcVolumeDb = kotlinx.coroutines.runBlocking { stateStore.hvcVolumeDb.first() }
        engine.seedHvcVolumeDb(initialHvcVolumeDb)

        // The SOLE authority reconciling the Android
        // system volume panel with the DAC's live setpoint. Both the physical rocker and the
        // in-app slider mutate hvcVolumeDbFlow; project the new dB onto the step-count panel
        // grid and push it via updateRemoteVolume. Guarded on mediaSessionManager.isRemoteVolumeActive()
        // (the provider field — see INV-12) plus the live HVC-only cohort check, so it no-ops for
        // the DVC / local / no-DAC cohorts. This is the channel that lets an in-app slider change
        // reach the system panel at all.
        serviceScope.launch {
            engine.hvcVolumeDbFlow.collect { db ->
                if (mediaSessionManager.isRemoteVolumeActive() && hvcVolumeSinkActive) {
                    val range = engine.hvcVolumeRange ?: return@collect
                    val idx = com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
                        .panelCurrentVolume(db, range, hvcStepNFlow.value)
                    mediaSessionManager.updateRemoteVolume(idx)
                }
            }
        }

        // Re-install the VolumeProvider when the
        // granularity N changes (maxVolume = step count depends on N; a framework VolumeProvider's
        // max is fixed at construction). hvcStepNFlow is a StateFlow, so it inherently emits only
        // on a distinct value change (operator fusion) — a same-value re-resolve does not churn
        // the provider. Guarded so it fires only for an active HVC-only session.
        serviceScope.launch {
            hvcStepNFlow.collect {
                if (mediaSessionManager.isRemoteVolumeActive() && hvcVolumeSinkActive) {
                    installVolumeRouting()
                }
            }
        }

        // Seed scrobble enable flags
        // synchronously so targets see the correct persisted value before any session fires.
        // The runBlocking pattern mirrors cachedDigitalVolumeLevel above. stateStore is
        // already initialised at this point (line ~2633 above).
        cachedLastFmEnabled = kotlinx.coroutines.runBlocking { stateStore.lastFmEnabled.first() }
        cachedListenBrainzEnabled = kotlinx.coroutines.runBlocking { stateStore.listenBrainzEnabled.first() }

        // Keep scrobble enable caches synced from DataStore as the user toggles.
        serviceScope.launch { stateStore.lastFmEnabled.collect { cachedLastFmEnabled = it } }
        serviceScope.launch { stateStore.listenBrainzEnabled.collect { cachedListenBrainzEnabled = it } }

        // Load persisted last-known output rate synchronously before engine is exposed
        // to binders. runBlocking is justified: single DataStore read (~1ms), cold launch only,
        // must complete before ViewModel.bindService seeds lastKnownOutputRateHz.
        engine.restoreLastKnownOutputRate(
            kotlinx.coroutines.runBlocking { stateStore.loadLastKnownOutputRate() }
        )

        // The four saved DSP settings (EQ, the convolver room, crossfeed, auditory compensation) are
        // settled into the engine HERE, once, so playback started however (the app, the widget, a headset, the car) is built with
        // them, and opening the app later changes nothing in the audio. It sits AFTER the fidelity-policy seed (the idle readouts
        // read the policy) and the output-rate restore (the room's fit rate), and before any session can start (commands wait on
        // fullyInitialized, and the USB receivers register below). One runBlocking, each store read guarded on its own: a throw leaves
        // that setting at the engine default. The room's file is opened again off Main by the startup restore; no session waits for it: the first session of
        // either lane that starts while it is still pending abandons it, and the card states it.
        run {
            val eqStore = com.voxmachinaaudio.player.persistence.EqConfigStore(this)
            val roomStore = com.voxmachinaaudio.player.persistence.ConvolverConfigStore(this)
            val crossfeedStore = com.voxmachinaaudio.player.persistence.CrossfeedConfigStore(this)
            val auditoryCompStore = com.voxmachinaaudio.player.persistence.AuditoryCompConfigStore(this)
            com.voxmachinaaudio.player.engine.dsp.seedSavedDspSettings(
                seed = engine::seedDspSettings,
                readEq = { eqStore.configuration.first() },
                readCrossfeed = { crossfeedStore.configuration.first() },
                readAuditoryComp = { auditoryCompStore.configuration.first() },
                readRoom = { roomStore.configuration.first() },
            )
        }
        startRoomRestore()

        // Sync post-SET_CUR delay override from DataStore → engine
        serviceScope.launch {
            stateStore.postSetCurDelayMs.collect { delayMs ->
                val default = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_POST_SET_CUR_DELAY_MS
                engine.postSetCurDelayOverrideMs = if (delayMs != default) delayMs.toLong() else null
            }
        }

        // Sync reservoir size override from DataStore → engine
        serviceScope.launch {
            stateStore.reservoirSizeMb.collect { sizeMb ->
                engine.reservoirSizeMb = if (sizeMb > 0) sizeMb else null
            }
        }

        // Sync three knobs from DataStore → engine
        serviceScope.launch {
            stateStore.postSetInterfaceDelayMs.collect { delayMs ->
                val default = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS
                engine.postSetInterfaceDelayOverrideMs = if (delayMs != default) delayMs else null
            }
        }
        serviceScope.launch {
            stateStore.setInterfaceRetryCount.collect { count ->
                val default = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT
                engine.setInterfaceRetryCountOverride = if (count != default) count else null
            }
        }
        serviceScope.launch {
            stateStore.forceIfaceReset.collect { enabled ->
                val default = com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_FORCE_IFACE_RESET
                engine.forceIfaceResetOverride = if (enabled != default) enabled else null
            }
        }

        // Contained Heresy: seed digital volume toggle synchronously before first session.
        // Same pattern as lastKnownOutputRate — must be available before session assembly.
        // Living Volume: routed through setDigitalVolumeEnabled so the no-op guard and
        // immediate-rebuild invariants apply uniformly at every write site. On service start
        // the active-session guard in the setter prevents a spurious rebuild from the seed.
        engine.setDigitalVolumeEnabled(kotlinx.coroutines.runBlocking {
            stateStore.digitalVolumeEnabled.first()
        })

        // Contained Heresy: keep digital volume toggle synced from DataStore → engine.
        // Living Volume: DataStore collector writes go through the setter so mid-session
        // toggles trigger immediate-rebuild (RestartCurrentAtPositionMs) with the new DVC
        // state; the no-op guard prevents spurious rebuilds on same-value DataStore emissions.
        serviceScope.launch {
            stateStore.digitalVolumeEnabled.collect { enabled ->
                engine.setDigitalVolumeEnabled(enabled)
                // Toggling DVC flips the live sink
                // (hvcVolumeSinkActive), which changes the VolumeProvider scale (HVC step-count
                // vs DVC percent). Re-install so the system panel follows the sink the rockers now
                // drive. Guard on an installed remote provider (an active session) so this no-ops
                // when nothing is playing.
                refreshVolumeRoutingForLiveSink()
            }
        }

        // A policy change takes effect at the NEXT TRACK, so the
        // EFFECTIVE software volume - and with it the live sink (hvcVolumeSinkActive) - moves when a
        // session built under the new policy is adopted, never when the selection changes mid-track.
        // One collector on the session-start publication (the adopted regime's policy, published by
        // adoptSession AFTER the session and its classification snapshot are installed), shaped like
        // the DVC collector above, so EVERY entrance (the service relay, acquireUsb,
        // flipHereticalToUsb, the ViewModel's direct engine calls) follows the session, not the
        // selection. The key is the adopted policy's software-volume POSTURE, not the policy
        // itself: the routing depends on the policy only through refusesSoftwareVolume(), and a
        // policy-valued key would re-install the VolumeProvider on every sacred-three switch
        // (the scan probe publishes WIDE, the classifier's own probe policy; adoption publishes the listener's
        // policy, Source Matching by default) — I9.
        serviceScope.launch {
            engine.playbackDiagnostics
                .map { it.device?.regimeSelection?.policy?.refusesSoftwareVolume() == true }
                .distinctUntilChanged()
                .collect { refreshVolumeRoutingForLiveSink() }
        }

        // Seed the global MODULATED_DSD target rate synchronously (same
        // pattern as the toggles above) and keep it synced from DataStore -> engine. The setter
        // is divergence-gated and creed-gated, so a write under any other policy is inert.
        engine.setModulatedTargetDsdRate(kotlinx.coroutines.runBlocking {
            stateStore.loadModulatedTargetDsdRate()
        })
        serviceScope.launch {
            stateStore.modulatedTargetDsdRate.collect { rate ->
                engine.setModulatedTargetDsdRate(rate)
            }
        }

        // The first WITNESSED DAC profile (published at scan
        // completion, cleared on detach) decides the stored creed - applied on a native alternate,
        // consumed without one. A null profile decides nothing.
        serviceScope.launch {
            engine.playbackDiagnostics
                .map { it.device?.dacCapabilities?.dsdProfile }
                .distinctUntilChanged()
                .collect { profile -> creedWitnessTrigger.onProfileWitnessed(profile) }
        }

        // Seed Channel Balance synchronously before first session.
        // Same pattern as DVC — must be available before session assembly so the
        // session-captured fields and `quantized` derivation see the correct values.
        engine.setChannelBalanceDb(
            kotlinx.coroutines.runBlocking { stateStore.channelBalanceLeftDb.first() },
            kotlinx.coroutines.runBlocking { stateStore.channelBalanceRightDb.first() },
        )

        // Keep Channel Balance synced from DataStore → engine.
        // Both legs are combined into a single composed flow so a single emission
        // cycle pushes one engine setter call per change. The setter handles
        // engagement-transition stale flag + live gain push.
        serviceScope.launch {
            stateStore.channelBalanceLeftDb
                .combine(stateStore.channelBalanceRightDb) { left, right -> left to right }
                .collect { (left, right) ->
                    engine.setChannelBalanceDb(left, right)
                }
        }

        // Seed RG enabled + mode synchronously before first
        // session, then keep them synced from DataStore → engine. Same seed + collector
        // pattern as Channel Balance and fidelity policy above.
        // Also seed + update the @Volatile service mirrors so the
        // computeRg lambda reads store-sourced state, not engine.* fields.
        val seedRgEnabled = kotlinx.coroutines.runBlocking { stateStore.replayGainEnabled.first() }
        val seedRgMode = kotlinx.coroutines.runBlocking { stateStore.replayGainMode.first() }
        engine.setReplayGainEnabled(seedRgEnabled)
        engine.setReplayGainMode(seedRgMode)
        cachedRgEnabled = seedRgEnabled
        cachedRgMode    = seedRgMode
        serviceScope.launch {
            stateStore.replayGainEnabled.collect { enabled ->
                engine.setReplayGainEnabled(enabled)
                cachedRgEnabled = enabled     // keep mirror current
                // engine.replayGainEnabledLive is updated — push
                // the fresh gain state to the heretical session if it owns the output.
                requestHereticalGainRefresh()
            }
        }
        serviceScope.launch {
            // HARDWARE-RG mode-change
            // resync chained INTO the existing engine-mode collector (NOT a parallel
            // collector — two sibling collectors
            // on the same DataStore flow have no happens-before ordering, so a parallel
            // collector could fire dispatchHvcResyncCoalesced BEFORE engine.replayGainModeLive
            // had been updated, causing the dispatch to read stale replayGainDbForHvc).
            // Chaining inside this body establishes the required happens-before: the
            // engine's replayGainModeLive write completes before the resync queues.
            stateStore.replayGainMode.collect { mode ->
                engine.setReplayGainMode(mode)
                cachedRgMode = mode           // keep mirror current
                // engine.replayGainLinear is updated — push
                // the fresh gain state to the heretical session if it owns the output.
                requestHereticalGainRefresh()
                if (engine.rgSinkFlow.value == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE) {
                    dispatchHvcResyncCoalesced("rg-mode-change")
                }
            }
        }

        serviceScope.launch {
            engine.playbackDiagnostics.map { it.device?.let { dac -> dac.vendorId to dac.productId } }
                .distinctUntilChanged().collect {
                    publishWideOutputTargetForCurrentDevice()
                }
        }

        // DSD transport override is per-DAC, so the
        // service watches both the published DAC identity (PlaybackDiagnostics.device,
        // populated at scan completion) AND the override store, and
        // pushes the entry for the currently-attached DAC's (VID, PID) into the
        // engine. When either signal changes — DAC swap, store write, or first
        // emission — the service re-resolves and pushes through the engine's
        // setter so the no-op guard, structuralConfigStale plumbing, and drain-swap
        // cancellation all run uniformly.
        serviceScope.launch {
            engine.playbackDiagnostics
                .map { diag ->
                    val d = diag.device
                    if (d != null) DeviceKey(d.vendorId, d.productId) else null
                }
                .distinctUntilChanged()
                .collectLatest { key ->
                    if (key == null) {
                        // No DAC attached — reset to default. The next attach
                        // will re-resolve from the store.
                        engine.setDsdTransportOverride(
                            com.voxmachinaaudio.player.audio.device.DsdTransportOverride.DEFAULT
                        )
                        return@collectLatest
                    }
                    dsdOverrideStore.observeOverride(key.vendorId, key.productId).collect { override ->
                        engine.setDsdTransportOverride(override)
                    }
                }
        }

        // Per-DAC Whetstone mode (The Burr = no dither). Mirrors the DSD override observe pattern above.
        // On detach, resets to false (Honed / TPDF — safe default). On attach, resolves stored
        // mode for the DAC. Synchronous live-push via engine.setWhetstoneRawTruncation is
        // handled at Strike time; this flow carries the persisted value across attach cycles.
        serviceScope.launch {
            engine.playbackDiagnostics
                .map { diag ->
                    val d = diag.device
                    if (d != null) DeviceKey(d.vendorId, d.productId) else null
                }
                .distinctUntilChanged()
                .collectLatest { key ->
                    if (key == null) {
                        engine.setWhetstoneRawTruncation(false)
                        return@collectLatest
                    }
                    whetstoneOverrideStore.observe(key.vendorId, key.productId).collect { rawTruncation ->
                        engine.setWhetstoneRawTruncation(rawTruncation)
                    }
                }
        }

        // Resampler filter mode: route
        // through [PlaybackEngine.setResamplerFilterMode] so the dynamic
        // sub-tier of the classification snapshot re-publishes atomically on
        // every change (pipeline card Iron Furnace row stays live).
        // An unknown or corrupt stored name is CONFESSED, not silently replaced: one interpretation
        // (interpretPersistedResamplerMode) serves this read, the collector and the ViewModel; the fallback is logged
        // here once per distinct stored value and published as typed state by the ViewModel.
        val startupMode = kotlinx.coroutines.runBlocking { stateStore.resampleFilterModeResolved.first() }
        startupMode.fallback?.let {
            Log.w(TAG, "Persisted resampler mode '${it.raw}' is not a known mode; running ${it.fallback} in its place")
        }
        engine.setResamplerFilterMode(startupMode.mode)
        serviceScope.launch {
            var confessed: String? = startupMode.fallback?.raw
            stateStore.resampleFilterModeResolved.collect { resolved ->
                val fb = resolved.fallback
                if (fb != null && fb.raw != confessed) {
                    confessed = fb.raw
                    Log.w(TAG, "Persisted resampler mode '${fb.raw}' is not a known mode; running ${fb.fallback} in its place")
                }
                engine.setResamplerFilterMode(resolved.mode)
            }
        }

        // Persist last-known output rate when it changes (session creation)
        serviceScope.launch {
            engine.playbackDiagnostics
                .map { (it.render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.PcmRender)?.outputSampleRateHz }
                .distinctUntilChanged()
                .collect { rate ->
                    if (rate != null) stateStore.saveLastKnownOutputRate(rate)
                }
        }

        // ---- Engine state keys (local VoxMachinaApplication) ----
        // Enrich local crash reports with engine state so DAC-specific issues are actionable.
        // Static tier: updates on session open/close (distinctUntilChanged on identity).
        // Transport errors: updates on lastError change only.
        // Keys are written to engine_state.txt for the local VoxMachinaApplication.
        val engineStateKeys = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun setKey(key: String, value: Any) {
            engineStateKeys[key] = value.toString()
        }
        fun clearKey(key: String) {
            engineStateKeys.remove(key)
        }
        fun flushEngineState() {
            try {
                val sb = StringBuilder()
                engineStateKeys.toSortedMap().forEach { (k, v) -> sb.appendLine("$k = $v") }
                java.io.File(cacheDir, "engine_state.txt").writeText(sb.toString())
            } catch (_: Exception) { /* best-effort, never crash the crash handler */ }
        }

        serviceScope.launch {
            // Static tier — device identity, regime, source, render
            launch {
                engine.playbackDiagnostics
                    .distinctUntilChangedBy { Triple(it.device, it.source, it.render) }
                    .collect { diag ->
                        diag.device?.let { d ->
                            setKey("dac_vendor_id", d.vendorId)
                            setKey("dac_product_id", d.productId)
                            setKey("dac_name", d.deviceName)
                            setKey("dac_sync_type", d.syncType.name)
                            setKey("dac_alt_setting", d.chosenAltSetting)
                            setKey("dac_alt_count", d.altSettingCount)
                            setKey("dac_set_cur_ok", d.setCurSucceeded)
                            setKey("dac_clock_range_ok", d.clockRangeQuerySucceeded)
                            setKey("dac_quirks_registered", d.quirksFromRegistry)
                            setKey("dac_sample_rates", d.discoveredSampleRates.sorted().joinToString(","))
                            d.regimeSelection?.let { r ->
                                setKey("regime_policy", r.policy.name)
                                setKey("regime_selected", r.selected)
                                setKey("regime_payload_format", r.chosenPayloadFormat ?: "none")
                                setKey("regime_bit_resolution", r.chosenBitResolution ?: -1)
                                setKey("regime_candidates", "${r.admittedCandidates}/${r.totalCandidates}")
                                if (r.rejectionReason != null) setKey("regime_rejection", r.rejectionReason) else clearKey("regime_rejection")
                                if (r.principle != null) setKey("regime_principle", r.principle) else clearKey("regime_principle")
                            }
                        } ?: run {
                            val staleKeys = listOf(
                                "dac_vendor_id", "dac_product_id", "dac_sync_type",
                                "dac_alt_setting", "dac_alt_count", "dac_set_cur_ok",
                                "dac_clock_range_ok", "dac_quirks_registered", "dac_sample_rates",
                                "regime_policy", "regime_selected", "regime_payload_format",
                                "regime_bit_resolution", "regime_candidates",
                                "regime_rejection", "regime_principle",
                            )
                            staleKeys.forEach { clearKey(it) }
                            setKey("dac_name", "disconnected")
                        }
                        diag.source?.let { s ->
                            setKey("source_codec", s.codec)
                            setKey("source_sample_rate", s.sampleRateHz)
                            setKey("source_bit_depth", s.bitDepth ?: -1)
                            setKey("source_channels", s.channelCount)
                            setKey("source_decoder", s.decoderPath.name)
                        }
                        diag.render?.let { r ->
                            setKey("render_fidelity", r.fidelity.name)
                            setKey("render_pipeline_domain", r.pipelineDomain.name)
                            if (r is com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.PcmRender) {
                                setKey("render_sample_rate", r.outputSampleRateHz)
                                setKey("render_bit_depth", r.outputBitDepth)
                                setKey("render_payload_format", r.payloadFormat.name)
                                // Legacy `dspActive`
                                // flag retired. Future DiagnosticSurface phase will
                                // expose dspChain composition for telemetry.
                                clearKey("render_dsp_active")
                                if (r.resamplerMode != null) setKey("render_resampler", r.resamplerMode.name) else clearKey("render_resampler")
                            }
                        }
                        flushEngineState()
                    }
            }

            // Transport errors — update only when lastError changes
            launch {
                engine.playbackDiagnostics
                    .distinctUntilChangedBy { it.transport?.lastError }
                    .collect { diag ->
                        diag.transport?.let { t ->
                            setKey("transport_last_error", t.lastError.ifEmpty { "none" })
                            setKey("transport_set_cur_ok", t.setCurSucceeded)
                            setKey("transport_feedback_anomalies", t.feedbackAnomalies)
                            setKey("transport_feedback_errno", t.feedbackLastErrno)
                            flushEngineState()
                        }
                    }
            }

            // Pacing health — update on late chunk count change
            launch {
                engine.playbackDiagnostics
                    .distinctUntilChangedBy { it.pacing?.lateChunkCount }
                    .collect { diag ->
                        diag.pacing?.let { p ->
                            setKey("pacing_late_chunks", p.lateChunkCount)
                            setKey("pacing_peak_drift_ns", p.peakDriftNs)
                            setKey("pacing_set_cur_ok", p.setCurSucceeded)
                            setKey("pacing_set_cur_rc", p.setCurResultCode)
                            flushEngineState()
                        }
                    }
            }
        }

        // Transport requests route through service for focus + MediaSession sync
        engine.onPlayRequested = { requestPlay() }
        engine.onPauseRequested = { requestPause() }

        // ---- Reactive MediaSession + notification sync (I-DERIVED-FLIP) ----
        // flatMapLatest off selectedPolicy so the active pipeline's mediaSyncState is the
        // source of truth. When the policy flips HERETICAL ↔ USB, the inner collector
        // re-subscribes to the newly active pipeline's flow automatically — no imperative
        // follower mutation required (I-DERIVED-FLIP invariant).
        //
        // Single collector with internal diff: notification rebuilds only on metadata/state
        // changes (title, artist, art, isPlaying). Position-only ticks update MediaSession
        // playback state only — no notification rebuild churn.
        @OptIn(ExperimentalCoroutinesApi::class)
        serviceScope.launch {
            var lastTitle: String? = null
            var lastArtist: String? = null
            var lastArtUri: String? = null
            var lastPlaying: Boolean? = null
            var lastDurationMs: Long = -1L

            selectedPolicy.flatMapLatest { policy ->
                // Route to the active pipeline's mediaSyncState.
                // Wayward-family (HERETICAL / PENITENT) → heretical pipeline; USB values → engine.
                if (policy.isHeretical()) {
                    hereticalPipeline.mediaSyncState
                } else {
                    engine.mediaSyncState
                }
            }.collect { state ->
                val metadataChanged = state.title != lastTitle ||
                    state.artist != lastArtist ||
                    state.albumArtUri != lastArtUri ||
                    state.durationMs != lastDurationMs
                val playStateChanged = state.isPlaying != lastPlaying

                if (metadataChanged || playStateChanged) {
                    signalQueueView()
                    syncMediaSessionAndNotification(state)
                    lastTitle = state.title
                    lastArtist = state.artist
                    lastArtUri = state.albumArtUri
                    lastPlaying = state.isPlaying
                    lastDurationMs = state.durationMs
                } else {
                    // Position-only change — update MediaSession playback state only
                    // (notification doesn't show position; MediaSession extrapolates from speed)
                    mediaSessionManager.updatePlaybackState(
                        playing = state.isPlaying,
                        positionMs = state.positionMs,
                        durationMs = state.durationMs,
                    )
                }

                // stopped()-position plumbing. This collector is the SAME already-ticking cadence
                // source that feeds MediaSession/the seekbar's own position truth
                // (state.positionMs) — ride it rather than standing up a second
                // timer. onPositionTick is a cheap, non-blocking call: a no-op when
                // no native-lane track session is active, and self-bounded to each
                // PlaySessionReporter's own ~10s cadence otherwise (see
                // PlaySessionDispatchListener class KDoc "Position truth").
                // trackUri carries the emission's own track identity
                // (state.lastKnownTrackUri) so the listener can refuse a
                // next-track tick racing ahead of the outgoing track's
                // onTrackSessionEnded; see
                // PlaySessionDispatchListener.onPositionTick's KDoc.
                if (::playSessionDispatchListener.isInitialized) {
                    playSessionDispatchListener.onPositionTick(state.positionMs, state.lastKnownTrackUri)
                }
            }
        }

        // I-COLD-START-NO-SPURIOUS-CLAIM: USB receivers armed only when the USB pipeline is the
        // selected output. When boot policy == HERETICAL, outputOwner starts as None (set by
        // applyFidelityPolicy) and the USB path stays dark.
        // Note: applyFidelityPolicy is called synchronously via runBlocking above; outputOwner
        // already reflects the persisted policy by the time we reach this arming check.
        // For cold-start safety we arm receivers here only for the Usb case; flipHereticalToUsb
        // arms them when the policy later flips to a USB value.
        if (outputOwner == OutputOwner.Usb) {
            registerUsbReceivers()
        }

        // Register fast-path USB-detach receiver for the daemon (in addition to the existing
        // detachReceiver that notifies the engine). Both receivers fire on the same action;
        // the daemon receiver schedules AudioTrack tear-down without racing the engine path.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                daemonDetachReceiver,
                IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
                RECEIVER_NOT_EXPORTED,
            )
        } else {
            registerReceiver(
                daemonDetachReceiver,
                IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            )
        }

        // Discover DAC already connected at service start (§I.6 — service owns device lifecycle).
        // BroadcastReceivers only fire on new attach events, not for pre-connected devices.
        engine.refreshDevice()

        // Construct coordinator and arm receiver.
        // Coordinator is constructed here (PlaybackService lifetime) so the BroadcastReceiver
        // has the correct host. The ViewModel reads mountWitnessCoordinator.unreachableRoots
        // via the Binder after bindService() (no startup race — VM waits on onServiceConnected).
        val songDao = com.voxmachinaaudio.player.data.db.AppDatabase
            .getInstance(applicationContext).songDao()
        mountWitnessCoordinator = com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator(
            contentResolver = applicationContext.contentResolver,
            candidateProvider = com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator
                .buildCandidateProvider(songDao),
        )
        registerMountWitnessReceivers()
        // diag.X1: forward unreachable-root count to the engine diagnostic surface.
        // The count is now also rendered in the DiagnosticsTextExporter [LIBRARY] section.
        // Charter §I.6: service is the Android edge; engine receives the primitive count only.
        serviceScope.launch {
            mountWitnessCoordinator.unreachableRoots.collect { roots ->
                engine.updateRootsSkippedUnreachable(roots.size)
            }
        }

        // Browse-session hold during network playback. Server-departure detection
        // (ssdp:byebye / max-age expiry → PlaybackViewModel._serverDepartedEvent)
        // runs inside the SSDP receive loop, which is alive only while a
        // NetworkBrowseSession consumer holds a session. Without this consumer,
        // navigating away from the Streaming surfaces mid-playback released the
        // last UI hold and silently killed departure detection for the PLAYING
        // server. The service — owner of engine-session lifecycle — therefore
        // holds a browse session for exactly the span of network-sourced playback.
        //
        // Granularity: engine.sessionActive is stable across gapless track
        // changes within one engine session (prewarm swaps sources without
        // teardown), so consecutive network tracks cause zero acquire/release
        // churn. A genuine session boundary (stop, failure, format-change
        // rebuild, policy flip) toggles the hold; across a rebuild the browse
        // -session worker coalesces the release/acquire pair when both land
        // before it wakes — residual worst case is one socket cycle, documented
        // as self-healing in NetworkBrowseSession.
        // This collector is launched UNCONDITIONALLY —
        // the same isNetworkPlaybackActive predicate (single derivation point)
        // also feeds the foreground-type computation (dataSync iff network work
        // in play), which must stay truthful even if the browse-session module
        // is absent (guard reference is then simply null).
        val networkModule = (application as? VoxMachinaApplication)?.networkModule
        val browseSession = networkModule?.browseSession
        val guard = browseSession?.let { NetworkPlaybackSessionGuard(it) }
        networkPlaybackGuard = guard
        // The
        // discovery tier re-derives whenever the coordinator's serverRows
        // re-emits, not just when serverId/sessionActive/hereticalState change.
        // At cold start / service-restart resume, serverRows' first value is
        // still emptyList() (its owning job is launched by the very
        // onSessionStart edge this collector reacts to), so the FIRST emission
        // fails safe to needsDiscovery=true. A live serverRows arm — not a
        // `.value` snapshot read inside the lambda — lets the very next
        // hydration re-run the derivation and drop discovery once the playing
        // server's native row resolves. serverRows re-combines on more than
        // enrollment/rescan — an active DLNA discovery window's SSDP
        // `discoveredDevices` ticks also drive re-emissions — so the no-thrash
        // guarantee does NOT rest on emission rarity. It rests on the trailing
        // distinctUntilChanged: a redundant serverRows re-emission that leaves
        // the derived (active, needsDiscovery) pair unchanged is collapsed
        // before it reaches the guard, so this arm causes no lock/discovery
        // thrash in the steady state.
        val serverRowsFlow: Flow<List<com.voxmachinaaudio.player.network.library.NetworkServerRow>> =
            networkModule?.sourceCoordinator?.serverRows
                ?: MutableStateFlow(emptyList())
        serviceScope.launch {
            buildNetworkPlaybackDiscoveryFlow(
                serverIdFlow = engine.playbackDiagnostics
                    .map { it.queue?.currentTrack?.sourceServerId }
                    .distinctUntilChanged(),
                sessionActiveFlow = engine.sessionActive,
                hereticalFlow = hereticalPipeline.hereticalState,
                serverRowsFlow = serverRowsFlow,
            ).collect { (active, needsDiscovery) ->
                networkPlaybackActiveForFgs = active
                guard?.onNetworkPlaybackActiveChanged(active, needsDiscovery)
                // Both edges re-promote at once (no-op when the types already
                // agree or the service is not yet foregrounded).
                repromoteForegroundTypes()
            }
        }
        // Discovery-tier mirror: the browse
        // session's own network work (SSDP discovery loop, ContentDirectory
        // browse) is dataSync-shaped and independent of playback — mirror its
        // live truth for the promotion sites and re-promote on both
        // edges, same shape as the playback collector above. discoveryActive (not
        // sessionActive) is the correct signal here: session liveness alone
        // does not imply SSDP/HTTP transfer traffic is in flight (the
        // live native-lane consumer above — the networkPlaybackGuard
        // collector calling needsDiscoveryForPlayingServer, then
        // guard.onNetworkPlaybackActiveChanged — can hold a session with
        // needsDiscovery=false). Null browse session (misconfigured
        // Application) keeps the mirror false, which is the honest value.
        browseSession?.let { session ->
            serviceScope.launch {
                // StateFlow already conflates equal values — no distinctUntilChanged.
                session.discoveryActive.collect { active ->
                    browseSessionActiveForFgs = active
                    repromoteForegroundTypes()
                }
            }
        }
        // Mirror the transfer tier
        // the same way as the discovery tier above — independent signal, same
        // shape. LIVE in production: the native lanes (Subsonic/Jellyfin/Plex)
        // drive transferActive via withTransferWork whenever an enrolled native
        // server has a browse request in flight, so this collector observes
        // `true` during native browse/probe traffic.
        browseSession?.let { session ->
            serviceScope.launch {
                session.transferActive.collect { active ->
                    transferWorkActiveForFgs = active
                    repromoteForegroundTypes()
                }
            }
        }

        fullyInitialized = true
        Log.i(TAG, "Service created — engine + MediaSession initialized")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Top-level init guard. Every branch of the when
        // below is engine-backed (PLAY/PAUSE/SKIP_NEXT/SKIP_PREV/TOGGLE_SHUFFLE/
        // TOGGLE_REPEAT_MODE — enumerated, no engine-free action exists in this when); a
        // null/unrecognized action already falls through to the same START_NOT_STICKY
        // return with no side effect. So a single guard here is safe for every reachable
        // action, not just a subset. Prefer fullyInitialized over ::engine.isInitialized:
        // fullyInitialized is a plain Boolean (:669), false until the very end of a
        // fully-completed onCreate() (:3361), so it also closes the narrower window where
        // engine has been assigned (:1640) but the rest of onCreate — including
        // queueEventBridge wiring the TOGGLE branches read — has not finished (see the
        // TOGGLE branches' own prior commentary on that half-built window). Reading
        // fullyInitialized cannot itself throw before engine is assigned.
        //
        // FGS-obligation analysis: a bare
        // `return START_NOT_STICKY` here is safe against Android's ~5s startForeground()
        // obligation — it does NOT strand an unmet FGS start:
        //   - Every dispatch path into onStartCommand launches this service via
        //     startForegroundService()/PendingIntent.getForegroundService, which carries
        //     the obligation: widget tap (WidgetActionReceiver.kt:147,
        //     ContextCompat.startForegroundService), notification action
        //     (PlaybackService.kt:5999 buildServiceIntent, PendingIntent.getForegroundService), and the
        //     MainActivity fallback (MainActivity.kt:595, ContextCompat.startForegroundService).
        //   - onCreate() calls startForeground() UNCONDITIONALLY and synchronously, before
        //     any lateinit field is touched (API 31+ at :1620, pre-31 at :1631) — this
        //     discharges the obligation for the current start.
        //   - Android's service lifecycle guarantees onCreate() runs to completion (or its
        //     early-return) before the first onStartCommand() is dispatched for that
        //     instance, so by the time this guard can run the obligation is already
        //     discharged (or the process never got this far — the FGS-denied catch at
        //     :1625-1628 calls stopSelf() and returns from onCreate before onStartCommand
        //     is ever reached).
        // Conclusion: the bare return is safe as-is. A minimal startForeground() + stopSelf()
        // before the guard would be redundant over onCreate's own unconditional call.
        if (!fullyInitialized) {
            Log.w(TAG, "onStartCommand: service not fully initialized, dropping action=${intent?.action}")
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_PLAY -> {
                Log.i(TAG, "Widget tap: ACTION_PLAY (session=${engine.sessionActive.value} bookmark=${engine.hasRecoveryBookmark})")
                requestPlay()
            }
            ACTION_PAUSE -> {
                Log.i(TAG, "Widget tap: ACTION_PAUSE")
                requestPause()
            }
            ACTION_SKIP_NEXT -> {
                Log.i(TAG, "Widget tap: ACTION_SKIP_NEXT")
                requestSkipNext()
            }
            ACTION_SKIP_PREV -> {
                Log.i(TAG, "Widget tap: ACTION_SKIP_PREV")
                requestSkipPrevious()
            }
            // Shuffle/repeat toggle handlers.
            // Next-mode is computed from the live QueueManager snapshot, not the controller
            // shadow. engine.queueEventBridge.queueManager.snapshot() returns the authoritative
            // TrackQueue with .shuffleMode/.repeatMode regardless of which road is active.
            // The fullyInitialized guard above is stricter than a per-branch engine check (it also
            // covers the "engine assigned but onCreate not yet finished" window), so no separate guard is needed here.
            // Dispatches through requestSetShuffleMode / requestSetRepeatMode (the existing
            // fork) so the heretical road is not a silent no-op.
            // Reconciliation is handled inside the heretical branch of those forks; the
            // covenant road reconciles via the normal diagnostics flow.
            ACTION_TOGGLE_SHUFFLE -> {
                // Snapshot read serialised under queueLock so the
                // read of .shuffleMode is not torn against a concurrent IO-thread advance().
                val snap = synchronized(engine.queueEventBridge.queueLock) {
                    engine.queueEventBridge.queueManager.snapshot()
                }
                val next = if (snap.shuffleMode == com.voxmachinaaudio.player.engine.queue.ShuffleMode.OFF) {
                    com.voxmachinaaudio.player.engine.queue.ShuffleMode.ON
                } else {
                    com.voxmachinaaudio.player.engine.queue.ShuffleMode.OFF
                }
                Log.i(TAG, "Widget tap: ACTION_TOGGLE_SHUFFLE ${snap.shuffleMode} -> $next")
                requestSetShuffleMode(next)
            }
            ACTION_TOGGLE_REPEAT_MODE -> {
                // Snapshot read serialised under queueLock so the
                // read of .repeatMode is not torn against a concurrent IO-thread advance().
                val snap = synchronized(engine.queueEventBridge.queueLock) {
                    engine.queueEventBridge.queueManager.snapshot()
                }
                val next = when (snap.repeatMode) {
                    com.voxmachinaaudio.player.engine.queue.RepeatMode.OFF ->
                        com.voxmachinaaudio.player.engine.queue.RepeatMode.ALL
                    com.voxmachinaaudio.player.engine.queue.RepeatMode.ALL ->
                        com.voxmachinaaudio.player.engine.queue.RepeatMode.ONE
                    com.voxmachinaaudio.player.engine.queue.RepeatMode.ONE ->
                        com.voxmachinaaudio.player.engine.queue.RepeatMode.OFF
                }
                Log.i(TAG, "Widget tap: ACTION_TOGGLE_REPEAT_MODE ${snap.repeatMode} -> $next")
                requestSetRepeatMode(next)
            }
        }
        // START_NOT_STICKY: service is Activity-driven. If the process is killed,
        // do not auto-restart from background — the Activity will re-bind on next open.
        // START_STICKY would cause a background restart where startForeground() is denied.
        return START_NOT_STICKY
    }

    // All logic delegated to sleepTimerController; service methods are thin forwards.

    /**
     * Starts or replaces the sleep timer for [minutes] minutes.
     *
     * Coroutine runs in [serviceScope] (FGS-lifetime). Timer survives Activity destruction.
     * `Job.cancel()` from any other path unwinds via `CancellationException` and never
     * reaches the pause line — structural guarantee of **Premature End Must Not Affect Playback**.
     *
     * @throws IllegalArgumentException if [minutes] is outside `[SLEEP_TIMER_MIN_MINUTES, SLEEP_TIMER_MAX_MINUTES]`.
     */
    fun setSleepTimer(minutes: Int) { sleepTimerController.setSleepTimer(minutes) }

    /**
     * Adds [addMinutes] to the remaining time of an active timer. No-op if [SleepTimerState.Idle].
     *
     * @throws IllegalArgumentException if [addMinutes] is not positive.
     */
    fun extendSleepTimer(addMinutes: Int) { sleepTimerController.extendSleepTimer(addMinutes) }

    /**
     * Cancels the running sleep timer without affecting playback.
     * Playback continues — pause is never called outside the coroutine body (invariant).
     */
    fun cancelSleepTimer() { sleepTimerController.cancelSleepTimer() }

    /**
     * Dispatch an HVC SET_CUR for a slider-driven volume change from the Settings ViewModel.
     *
     * Called by [com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel.setHvcVolumeDb]
     * after updating the engine setpoint. Launches on [serviceScope] so the caller (UI layer)
     * is never blocked on USB control transfer latency.
     *
      * Invariant I-SLIDER-ALWAYS-INTERACTIVE.
     *
     * @param db New volume setpoint in dB (already DAC-range-clamped + wRES-snapped by
     *           [com.voxmachinaaudio.player.engine.PlaybackEngine.setHvcVolumeDbConverged]
     *           on the ViewModel side). The
     *           dispatcher's own [com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp.clampAndSnap]
     *           pass remains as defense-in-depth (I-DISPATCHER-CLAMP-IS-DEFENSE-IN-DEPTH)
     *           — it is a no-op for already-converged inputs and a corrective pass for
     *           any future caller that bypasses the engine facade.
     */
    fun dispatchHvcSetCurFromSettings(db: Float) {
        serviceScope.launch {
            val outcome = dispatchHvcGestureCoalesced(db)
            if (outcome.survived) {
                persistHvcVolume(db, outcome.vid, outcome.pid, outcome.bcd)
            }
        }
    }

    /**
     * I-HVC-PERSIST-IDENTITY-SNAPSHOT: identity triple snapshotted at dispatch time.
     *
     * Carried by [dispatchHvcGestureCoalesced] back to the caller so [persistHvcVolume]
     * uses the DAC identity that was live WHEN the SET_CUR was dispatched — not ~250 ms
     * later when the async transfer completes and the device may have changed.
     *
     * Snapshot is taken inside [hvcDispatchMutex] before [dispatchHvcSetCurLocked] so it
     * is coherent with the device snapshot [dispatchHvcSetCurLocked] reads at the same site.
     *
     * Caller contract (I-PERSIST-USER-INTENT): gate persistence on [survived], NEVER on a
     * non-null [vid]/[pid]. [survived] is `true` for the survivor (not coalesced), regardless
     * of whether the wire transfer succeeded ([dispatched]). The identity triple is populated
     * even on a coalesced bail (`survived == false`), where no SET_CUR was attempted —
     * persisting then would write a setpoint for a gesture superseded before the wire
     * (I-COALESCED-GESTURE-NO-PERSIST).
     *
     * [dispatched] is retained as a diagnostic field only. It reflects whether
     * [dispatchHvcSetCurLocked] returned `true` (wire attempt reached the endpoint). It is
     * NOT the persistence gate — a survivor whose wire failed (suppressor latched, null guard)
     * is still user intent and MUST be persisted so the setpoint survives a device reboot.
     */
    private data class HvcGestureOutcome(
        val survived: Boolean,
        val dispatched: Boolean,
        val vid: Int?,
        val pid: Int?,
        val bcd: Int,
    )

    /**
     * Dual-write helper for per-DAC HVC volume persistence.
     *
     * Writes BOTH the legacy global `KEY_HVC_VOLUME_DB` (last-touched-DAC fallback seed,
     * per I-LEGACY-GLOBAL-DUAL-WRITE-BOUNDED) AND the per-identity v2 entry in
     * [HvcQuirksStore] keyed by `(vid, pid, bcdDevice)`. Skips both writes when device
     * identity is unavailable — there's nothing to key on.
     *
     * Callers MUST only invoke this when the gesture survived coalescing (I-PERSIST-USER-INTENT).
     * Both callers — the rocker and Settings-slider gesture paths — gate on
     * [HvcGestureOutcome.survived] from [dispatchHvcGestureCoalesced]: a coalesced gesture
     * (`survived == false`) does not persist (I-COALESCED-GESTURE-NO-PERSIST). A survivor whose
     * wire failed (suppressor latched or null guard; `dispatched == false`) DOES persist, capturing
     * the user's intended setpoint so it survives a device reboot. The engine re-pushes the
     * persisted value on next attach, so the eventual wire value converges.
     *
     * I-HVC-PERSIST-IDENTITY-SNAPSHOT: [vid], [pid], [bcd] are the dispatch-time
     * snapshot taken inside [hvcDispatchMutex] in [dispatchHvcGestureCoalesced]. They must
     * NOT be re-read from engine here — the device may detach in the ~250 ms between the
     * SET_CUR dispatch and this call.
     */
    private suspend fun persistHvcVolume(db: Float, vid: Int?, pid: Int?, bcd: Int) {
        if (vid == null || pid == null) {
            return
        }
        stateStore.saveHvcVolumeDb(db)
        hvcQuirksStore.writeVolumeDb(vid, pid, bcd, db)
    }

    /**
     * True when the rocker routes to the HVC sink — hardware volume present AND live DVC off.
     * This is the SAME live determination [com.voxmachinaaudio.player.audio.hvc.HvcRockerRouter.chooseSink]
     * uses for `HARDWARE`, so the system-panel scale, the write-back collector, `onSetVolumeTo`,
     * and the N-resolve trigger all follow the sink the rockers actually drive — not the
     * session-captured [PlaybackEngine.structuralDvcEnabled], which diverges when DVC is toggled
     * off after session start.
     */
    private val hvcVolumeSinkActive: Boolean
        get() = engine.hvcPresent && !engine.digitalVolumeEffective

    /**
     * Re-derive the volume routing from the sink the CURRENT SESSION's effective volume state
     * selects, after that state changed - a stored-toggle write (the DVC collector) OR a new
     * session adopted under another policy (the collector on the session-start publication:
     * entering or leaving a software-volume-refusing policy takes effect at the next track; a
     * live policy change alone never re-routes the rockers mid-track). The system panel's
     * VolumeProvider scale (HVC step-count vs DVC percent) and the HVC step granularity follow the
     * sink the rockers drive. Guarded on an installed remote provider (an active session) so it
     * no-ops when idle.
     */
    private fun refreshVolumeRoutingForLiveSink() {
        if (mediaSessionManager.isRemoteVolumeActive()) {
            installVolumeRouting()
            if (hvcVolumeSinkActive) resolveHvcStepNForCurrentDevice()
        }
    }

    /**
      * (Re)install MediaSession volume routing for the current cohort. Extracted from `onSessionActiveChanged` so it can be re-invoked when the
     * granularity N changes (a framework [android.media.VolumeProvider]'s maxVolume is fixed
     * at construction, so a new N requires a fresh provider).
     *
     * - HVC sink live ([hvcVolumeSinkActive] — `hvcPresent && !digitalVolumeEffective`, the one
     *   effective derivation: the stored toggle masked by the session's policy posture) →
     *   absolute VolumeProvider on the STEP-COUNT scale: `maxVolume = panelMaxVolume(range, N)`,
     *   `currentVolume` = the DAC's live dB setpoint projected onto that grid. One rocker press =
     *   one panel notch; a system-panel drag ([onSetVolumeTo]) drives the DAC on the same grid.
     *   Percent fallback (50/100) is defensive-only: the range is non-null in steady state —
     *   witnessed live on every attach, or restored from memory on the witness-incomplete
     *   fallback arm (INV-16).
     * - Else DVC/percent (DVC engaged, or HVC present with live DVC on) → 0..100 percent scale.
     * - Neither → `setPlaybackToLocal`.
     *
     * The HVC collectors gate on [MediaSessionManager.isRemoteVolumeActive] (the provider
     * field itself — nulled at every teardown site) plus the live HVC-only cohort check, so
     * no separate Service-side "is routing active" flag can drift out of sync on a software
     * source flip.
     */
    private fun installVolumeRouting() {
        if (engine.structuralDvcEnabled || engine.hvcPresent) {
            // Use the LIVE sink the rocker uses (HvcRockerRouter.chooseSink == HARDWARE), NOT
            // the session-captured structuralDvcEnabled. They diverge when DVC was on at session
            // start and is toggled off to use HVC: the rocker drives HVC but the old gate took the
            // DVC branch — installing a percent-100 provider whose scale the HVC rocker return
            // does not match, gating the write-back collector off, and routing panel drags to dead
            // DVC. THAT was the original nonsensical-panel nit; keying the panel on the live sink
            // is the fix.
            val hvcSink = hvcVolumeSinkActive
            val level: Int
            val maxVol: Int
            if (hvcSink) {
                val range = engine.hvcVolumeRange
                val n = hvcStepNFlow.value
                if (range != null) {
                    level = com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
                        .panelCurrentVolume(engine.hvcVolumeDbValue, range, n)
                    maxVol = com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
                        .panelMaxVolume(range, n)
                } else {
                    level = 50
                    maxVol = 100
                }
            } else {
                // DVC percent scale — DVC engaged, or HVC present but live DVC on (rocker → DVC).
                // R1 hardening: read cached level instead of runBlocking on DataStore. Seed the
                // DVC gain only when structurally engaged (gain doctrine = structural, not live).
                level = cachedDigitalVolumeLevel
                if (engine.structuralDvcEnabled) engine.setDigitalVolumeDb((level / 100f) * 60f - 60f)
                maxVol = 100
            }
            mediaSessionManager.setPlaybackToRemote(
                maxVolume = maxVol,
                currentVolume = level,
                onSetVolumeTo = { volume ->
                    // Invoked when the OS-level absolute volume changes (system panel drag,
                    // Assistant, etc.). Branch on the LIVE sink so a drag drives whatever the
                    // rockers drive.
                    if (hvcVolumeSinkActive) {
                        // HVC sink: the panel value is a step index. Convert to dB on the current
                        // N-grid and drive the DAC so a system-panel drag is not a dead control.
                        // The hvcVolumeDbFlow collector then
                        // reconciles the panel to the snapped value.
                        val range = engine.hvcVolumeRange
                        if (range != null) {
                            val targetDb = com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
                                .stepIndexToDb(volume, range, hvcStepNFlow.value)
                            val newDb = engine.setHvcVolumeDbConverged(targetDb)
                            serviceScope.launch {
                                val outcome = dispatchHvcGestureCoalesced(newDb)
                                if (outcome.survived) {
                                    persistHvcVolume(newDb, outcome.vid, outcome.pid, outcome.bcd)
                                }
                            }
                            Log.i(TAG, "Panel→HVC: volume=$volume newDb=$newDb")
                        }
                    } else {
                        // DVC percent sink. Seed the DVC gain only when structurally engaged.
                        cachedDigitalVolumeLevel = volume
                        if (engine.structuralDvcEnabled) {
                            engine.setDigitalVolumeDb((volume / 100f) * 60f - 60f)
                        }
                        serviceScope.launch { stateStore.saveDigitalVolumeLevel(volume) }
                    }
                },
                // Rocker Priority Rule (I-ROCKER-PRIORITY).
                // Read hvcPresent and dvcEnabled LIVE at invocation — NOT captured at install time.
                onAdjustVolume = { direction ->
                    val sink = com.voxmachinaaudio.player.audio.hvc.HvcRockerRouter.chooseSink(
                        hvcPresent = engine.hvcPresent,
                        dvcEnabled = engine.digitalVolumeEffective,
                    )
                    if (sink == com.voxmachinaaudio.player.audio.hvc.HvcRockerRouter.HvcSink.HARDWARE) {
                        // HVC present AND DVC disabled → route to HVC sink.
                        // Per-press delta = N native steps (N*resDb) at the current granularity
                        // (replacing the fixed 1.2 dB). The 1.2 dB
                        // fallback is defensive-only — range is non-null in steady state
                        // (INV-16). setHvcVolumeDbConverged
                        // owns the live-DAC-range clamp + wRES snap and returns the wire-clamped value.
                        val range = engine.hvcVolumeRange
                        val n = hvcStepNFlow.value
                        val step = if (range != null) {
                            com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity.stepDb(range, n)
                        } else 1.2f
                        val currentDb = engine.hvcVolumeDbValue
                        val newDb = engine.setHvcVolumeDbConverged(currentDb + direction * step)
                        serviceScope.launch {
                            val outcome = dispatchHvcGestureCoalesced(newDb)
                            if (outcome.survived) {
                                persistHvcVolume(newDb, outcome.vid, outcome.pid, outcome.bcd)
                            }
                        }
                        Log.i(TAG, "Rocker→HVC: direction=$direction step=$step newDb=$newDb")
                        // Framework bookkeeping: return the projected panel index. The
                        // hvcVolumeDbFlow collector (sole authority) reconciles the panel;
                        // this return is idempotent with it. DVC-level fallback only when null range.
                        if (range != null) {
                            com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
                                .panelCurrentVolume(newDb, range, n)
                        } else {
                            cachedDigitalVolumeLevel
                        }
                    } else {
                        // DVC sink (all other cases per I-ROCKER-PRIORITY). No SET_CUR fires.
                        val newVol = (cachedDigitalVolumeLevel + direction * 2).coerceIn(0, 100)
                        val volDb = (newVol / 100f) * 60f - 60f
                        engine.setDigitalVolumeDb(volDb)
                        cachedDigitalVolumeLevel = newVol
                        serviceScope.launch { stateStore.saveDigitalVolumeLevel(newVol) }
                        newVol
                    }
                },
            )
            Log.i(TAG, "VolumeProvider installed (structuralDvc=${engine.structuralDvcEnabled}, " +
                "hvcPresent=${engine.hvcPresent}, level=$level, max=$maxVol)")
        } else {
            mediaSessionManager.setPlaybackToLocal(
                android.media.AudioManager.STREAM_MUSIC
            )
        }
    }

    /**
     * Resolve the per-DAC granularity N for the currently-attached HVC DAC from the persisted
     * preference (async DataStore read) and the live range, then publish to [hvcStepNFlow].
     * The re-install collector re-installs the provider if N changed.
     *
     * **Hot-swap / stale-write guard:** the read runs on [Dispatchers.IO] with an
     * unbounded latency (cold DataStore first-open). Between dispatch and the Main-thread write,
     * a DAC hot-swap or a user [setHvcStepN] can occur. A [hvcStepResolveGeneration] token
     * captured at dispatch is compared (via the tested [com.voxmachinaaudio.player.audio.hvc.DispatchCoalescingPredicate])
     * before the write: a superseded resolve is DROPPED, so a slow read for the previous DAC
     * cannot leak its N into the newly-attached DAC (clamped to the wrong `nMax`), nor revert a
     * user's just-committed value.
     */
    private fun resolveHvcStepNForCurrentDevice() {
        val gen = hvcStepResolveGeneration.incrementAndGet()
        val vid = engine.currentDevice?.vendorId
        val pid = engine.currentDevice?.productId
        val bcd = engine.bcdDevice
        serviceScope.launch(Dispatchers.IO) {
            val persisted = if (vid != null && pid != null) {
                hvcQuirksStore.loadStepN(vid, pid, bcd)
            } else {
                null
            }
            withContext(Dispatchers.Main) {
                if (com.voxmachinaaudio.player.audio.hvc.DispatchCoalescingPredicate
                        .shouldDispatchAtGeneration(gen, hvcStepResolveGeneration.get())
                ) {
                    hvcPersistedStepN = persisted
                    hvcStepNFlow.value = com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
                        .resolveN(persisted, engine.hvcVolumeRange)
                }
            }
        }
    }

    /**
     * Set the per-DAC rocker/panel granularity multiple N (Settings slider). Resolves and
     * clamps against the live range, publishes to [hvcStepNFlow] (triggering a provider
     * re-install via the collector), and persists per-DAC. Sole write authority for the
     * granularity preference.
     */
    fun setHvcStepN(n: Int) {
        // Supersede any in-flight resolveHvcStepNForCurrentDevice so a straggling async read
        // cannot revert this user-set value (generation guard).
        hvcStepResolveGeneration.incrementAndGet()
        val resolved = com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity
            .resolveN(n, engine.hvcVolumeRange)
        hvcPersistedStepN = resolved
        hvcStepNFlow.value = resolved
        val vid = engine.currentDevice?.vendorId
        val pid = engine.currentDevice?.productId
        val bcd = engine.bcdDevice
        if (vid != null && pid != null) {
            serviceScope.launch(Dispatchers.IO) { hvcQuirksStore.writeStepN(vid, pid, bcd, resolved) }
        }
    }

    override fun onDestroy() {
        // Detach the session-liveness
        // witness unconditionally, on EVERY onDestroy path (including the
        // early-return below) — attach() ran unconditionally right after
        // `engine = PlaybackEngine(...)` in onCreate, so a partially-
        // initialized service (startForeground denied) still attached a
        // live reference that must not outlive this service instance.
        com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness.detach()

        if (!fullyInitialized) {
            // onCreate() exited early (startForeground denied) — lateinit fields are
            // uninitialized and USB receivers were never registered. serviceScope is a
            // val so cancel it; skip everything else.
            serviceScope.cancel()
            // Browse-session backstop (guard is null on this path unless onCreate
            // reached the network wiring — releaseIfHeld is an idempotent no-op then).
            networkPlaybackGuard?.releaseIfHeld()
            super.onDestroy()
            return
        }
        unregisterUsbReceivers()
        unregisterHereticalReceivers()
        unregisterMountWitnessReceivers()
        try { unregisterReceiver(daemonDetachReceiver) } catch (_: IllegalArgumentException) {}
        boundMaledictionDaemon?.shutdown()
        awaitingFocusRecovery = false
        // Clear any held vow on service destroy (safety net)
        setVow(false, cause = "onDestroy")
        // ORDER LOAD-BEARING — clear recoveryInFlight before nulling onSessionActiveChanged callback.
        // If reversed, a successful in-flight recovery raising sessionActive after the null would
        // never fire its release path.
        recoveryInFlight.set(false)
        engine.onSessionActiveChanged = null
        engine.onSessionEnded = null
        engine.onPlayRequested = null
        engine.onPauseRequested = null
        engine.scrobbleListener = null
        // I-RG-LAMBDA-WIRED-AND-NULLED.
        // Symmetric with the onCreate assigner; engine retains no callbacks into a
        // dying service. Sink-transition + mode-change collectors are launched on
        // serviceScope, which is cancelled at the end of onDestroy (no separate
        // null-out needed for them).
        engine.onRgTrackBoundary = null
        engine.onLoudnessLateSeedCorrection = null
        engine.onHardwareRgBoundary = null
        // Same engine-lambda lifecycle
        // as the three lambdas immediately above.
        engine.loudnessSelectionResolver = null
        engine.tempoGridResolver = null
        engine.tempoEndsResolver = null
        engine.usbOwnsOutput = null
        engine.temperedRowResolver = null
        // Null out heretical pipeline callback before release (the
        // service retains no callbacks into a dying scope after onDestroy).
        hereticalPipeline.onPipelineEvent = null
        hereticalPipeline.release()
        // Clear captured focus-pause intent on service destroy / abandon
        // so no stale flag drives a spurious resume in a future service instance.
        // Paired with the session-end and user-action reset sites.
        setResumeOnFocusGain(false, "onDestroy")
        audioFocusAdapter.abandonFocus()
        // Destroy controller BEFORE mediaSessionManager.release()
        // so the MediaController callback can be unregistered while the session is still valid.
        lesserWitnessController.onDestroy()
        mediaSessionManager.release()
        // Cancel sleep timer BEFORE engine.shutdown() so a
        // racing timer-fire cannot call engine.pause() on a shutting-down engine. The Idle
        // write is a defensive secondary effect — VM-side mirror collectors are cancelled
        // by their own viewModelScope teardown, not by this serviceScope.cancel() below.
        // Idempotent — safe when timer is already Idle.
        cancelSleepTimer()
        engine.shutdown()
        serviceScope.cancel()
        // Browse-session backstop: if the network
        // -playback hold is still live at service death, release it exactly once.
        // ORDER LOAD-BEARING — after serviceScope.cancel(): onDestroy runs on the
        // main thread, the collector is pinned to the same thread, so once the
        // scope is cancelled no late emission can re-acquire behind this release.
        networkPlaybackGuard?.releaseIfHeld()
        Log.i(TAG, "Service destroyed — engine shut down")
        super.onDestroy()
    }


    /**
     * Apply a fidelity policy — the **single decider, sole DataStore writer, sole flip entry**.
     *
     * Serialized under [flipMutex]. The five cases:
     * - Heretical value and owner == Usb → flip to the heretical pipeline (Usb→Heretical order).
     * - Heretical value and owner == Heretical → rebuild the current heretical session so
     *   HERETICAL↔PENITENT takes effect immediately.
     * - USB value (WIDE / SOURCE_MATCHING / BIT_PERFECT / MODULATED_DSD) and owner == Heretical → flip back to USB.
     * - USB value and owner == Usb → relay directly to [engine.setFidelityPolicy]; no ownership change.
     * - USB value and owner == ReleasingUsb → no-op (a flip is already in flight; ignore).
     *
     * The Engine's typed admission is consulted FIRST (I8): a refused
     * policy (today only MODULATED_DSD without an admissible witnessed native DSD alternate) is neither
     * persisted nor published as selected; the typed verdict is the return value. The same
     * verdict can also arise at the relay itself (the alternate vanished between the pre-check
     * and the relay): the selected policy is then re-aligned to the engine's
     * ([realignSelectedPolicyToEngine]) and the refusal returned.
     *
     * @param persist  false for the startup load (value already correct in DataStore).
     * @return `null` when the policy was admitted; the typed [FidelityPolicyRefusal] when the
     *   Engine refused it (at the pre-check nothing changed; at the relay the policy was already
     *   published, and persisted when asked, before [realignSelectedPolicyToEngine] took it back).
     *
     * I-INTENT-WRITE-AHEAD: DataStore is written before any physical change.
     * I-FLIP-RELEASE-NONCANCELLABLE: the USB-release leg runs under [NonCancellable].
     * I-COLD-START-NO-SPURIOUS-CLAIM: startup calls this with persist=false; USB receivers
     *   are armed only when [outputOwner] == [OutputOwner.Usb].
     */
    suspend fun applyFidelityPolicy(policy: FidelityPolicy, persist: Boolean = true): FidelityPolicyRefusal? =
        flipMutex.withLock { (applyFidelityPolicyLocked(policy, persist) as? ApplyOutcome.Refused)?.refusal }

    /**
     * The body of [applyFidelityPolicy], run with [flipMutex] ALREADY HELD (never re-acquired here - the
     * mutex is not reentrant). The only other caller is [CreedWitnessTrigger], which decides and applies
     * under one acquisition. Returns the typed [ApplyOutcome] so a lock-holding caller never infers success
     * from a `null`.
     *
     * @param consumedCause non-null ONLY on the creed's consumption: the durable notice flag, with the
     *   cause the witness saw, is raised in the SAME store edit as the policy rewrite (persist must be true).
     */
    private suspend fun applyFidelityPolicyLocked(
        policy: FidelityPolicy,
        persist: Boolean,
        consumedCause: CreedConsumedCause? = null,
    ): ApplyOutcome {
        // I8: the Engine's typed admission verdict is consulted FIRST -
        // before the write-ahead and before the selected policy is published - so a refused
        // policy is never persisted, never mirrored to the UI as current, and never relayed.
        // This is the creed's ONE production write path (the picker's
        // selection); the persisted or injected creed value still cannot reach a session without a
        // witnessed native DSD alternate, and a stored creed waits for its first witnessed
        // profile ([CreedWitnessTrigger]).
        engine.fidelityPolicyRefusal(policy)?.let { refusal ->
            Log.w(TAG, "applyFidelityPolicy: $policy REFUSED by the Engine ($refusal) - " +
                "selected policy stays ${_selectedPolicy.value}; nothing persisted")
            return ApplyOutcome.Refused(refusal)
        }
        var outcome: ApplyOutcome = ApplyOutcome.Applied
        val previousPolicy = _selectedPolicy.value
        // I-INTENT-WRITE-AHEAD: persist before any physical change.
        if (persist) {
            stateStore.saveFidelityPolicy(policy, creedConsumedNotice = consumedCause)
            // An explicit choice (or the creed's consumption) supersedes a stored creed that was
            // waiting for its first witnessed DAC.
            creedWitnessTrigger.clearPending()
        }
        // A saved change to Wide or Heretical can turn tempo measurement on. Off this thread and outside the flip.
        val crossfades = { p: FidelityPolicy -> p == FidelityPolicy.WIDE || p == FidelityPolicy.HERETICAL }
        if (persist && crossfades(policy) && !crossfades(previousPolicy)) {
            serviceScope.launch(Dispatchers.IO) { rekickBackfillForTempo(applicationContext) }
        }
        _selectedPolicy.value = policy

        when {
            policy.isHeretical() && outputOwner == OutputOwner.Usb -> {
                flipUsbToHeretical()
            }
            policy.isHeretical() && outputOwner == OutputOwner.Heretical -> {
                if (previousPolicy != policy) {
                    Log.i(TAG, "applyFidelityPolicy: heretical policy changed " +
                        "$previousPolicy → $policy; rebuilding current session")
                    hereticalPipeline.rebuildForConfigChange()
                } else {
                    Log.d(TAG, "applyFidelityPolicy: heretical policy unchanged ($policy)")
                }
            }
            !policy.isHeretical() && outputOwner == OutputOwner.Heretical -> {
                flipHereticalToUsb(policy)
            }
            !policy.isHeretical() && outputOwner == OutputOwner.Usb -> {
                // USB pipeline active, simple engine relay — no ownership change. The
                // engine's admission is TYPED: a refusal here is never dropped.
                engine.setFidelityPolicy(policy)?.let { relayRefusal ->
                    realignSelectedPolicyToEngine(policy, relayRefusal)
                    outcome = ApplyOutcome.Refused(relayRefusal)
                }
            }
            // None-state recovery branches.
            // owner == None means an exception stranded a flip after step (6) (owner=None)
            // before step (7) (acquire). Both branches re-acquire the appropriate pipeline
            // from the already-released None state. They do NOT re-run the release leg
            // (USB was already released at step 6) so I-FLIP-RELEASE-NONCANCELLABLE does
            // not apply here — the helpers are cancellable; on failure they leave owner=None
            // and log, never silent-fallback.
            policy.isHeretical() && outputOwner == OutputOwner.None -> {
                // Recovery: re-acquire heretical from stranded None (USB already released).
                acquireHeretical()
            }
            !policy.isHeretical() && outputOwner == OutputOwner.None -> {
                // Recovery: proper USB re-acquire from stranded None (no USB ownership held).
                acquireUsb(policy)
            }
            outputOwner == OutputOwner.ReleasingUsb -> {
                // Flip already in progress — ignore; the in-flight flip will land on the
                // persisted value when it completes.
                Log.w(TAG, "applyFidelityPolicy: flip in progress (ReleasingUsb) — ignoring $policy")
                outcome = ApplyOutcome.Ignored(flipInProgress = true)
            }
            else -> {
                Log.w(TAG, "applyFidelityPolicy: unhandled combination policy=$policy owner=$outputOwner")
                outcome = ApplyOutcome.Ignored(flipInProgress = false)
            }
        }
        return outcome
    }

    /**
     * The creed's target-rate SELECTION door: the picker's dropdown
     * selection, in the `setRgSink` / Annex Strike shape. Three steps, in the house write-ahead order
     * (I-INTENT-WRITE-AHEAD, as [applyFidelityPolicy]: the DataStore is written BEFORE the physical
     * change):
     *  1. [PlaybackStateStore.saveModulatedTargetDsdRate] - the listener's intent, the only writer of the
     *     stored rate (the Engine never writes it; the Engine never lowers a persisted value);
     *  2. [PlaybackEngine.setModulatedTargetDsdRate] - the live stored rate (a no-op on the same value;
      *     under the creed a different rate latches the divergence, so the change lands at the next track);
     *  3. [PlaybackEngine.clearModulatedRateCap] - ALWAYS: selecting a rate, even the one already stored,
     *     is intent to try it again, so the selection event lifts the Engine-held step-down cap (a no-op
     *     when none is set). The DataStore collector re-delivers the same value to step 2, which is
     *     idempotent.
     */
    suspend fun selectModulatedTargetDsdRate(rate: com.voxmachinaaudio.player.audio.dsd.DsdRate) {
        stateStore.saveModulatedTargetDsdRate(rate)
        engine.setModulatedTargetDsdRate(rate)
        engine.clearModulatedRateCap()
    }

    /**
     * Reflect only the currently witnessed attachment; a completed old-model save cannot replace a new DAC's UI.
     * Runs AFTER the cache ([wideOutputTargetsByDevice], the engine's single live source) holds the value; the
     * engine's latch force follows it, and only when the published pair actually changes.
     */
    private fun publishWideOutputTargetForCurrentDevice() {
        val actual = engine.currentDevice
        val witnessed = engine.playbackDiagnostics.value.device
        val key = if (actual != null && witnessed != null && actual.vendorId == witnessed.vendorId &&
            actual.productId == witnessed.productId) actual.vendorId to actual.productId else null
        val target = key?.let { wideOutputTargetsByDevice[it] }
            ?: com.voxmachinaaudio.player.common.WideOutputTarget.AUTO
        val previous = _wideOutputTargetState.value?.target ?: com.voxmachinaaudio.player.common.WideOutputTarget.AUTO
        if (target != previous) engine.setWideOutputTarget(target)
        _wideOutputTargetState.value = key?.let { (vid, pid) ->
            com.voxmachinaaudio.player.common.WideOutputTargetState(vid, pid, target)
        }
    }

    /**
     * Live acceptance decision, taken under [flipMutex] immediately before the plain durable save. A
     * time-of-check gap after it is benign: an edit the lock did not cover is deferred by the structural
     * latch, and lands at the next boundary (which adopts the live pair), never by rebuilding the playing track. Clearing only existing
     * concrete axes is always recovery (the Auto reset); it never adds a concrete value. Source admission
     * remains binding.
     */
    internal fun wideOutputTargetSelectionIsAdmissibleNow(
        expectedDevice: android.hardware.usb.UsbDevice,
        vendorId: Int,
        productId: Int,
        target: com.voxmachinaaudio.player.common.WideOutputTarget,
    ): Boolean = wideSelectionRefusalNow(expectedDevice, vendorId, productId, target) == null

    /** Null when the edit is admitted; [WideSelectionOutcome.LOCKED] for the transient prewarm or adoption lock, else UNAVAILABLE. */
    private fun wideSelectionRefusalNow(
        expectedDevice: android.hardware.usb.UsbDevice,
        vendorId: Int,
        productId: Int,
        target: com.voxmachinaaudio.player.common.WideOutputTarget,
    ): com.voxmachinaaudio.player.common.WideSelectionOutcome? {
        fun admissible(): Boolean {
            val actual = engine.currentDevice ?: return false
            val witnessed = engine.playbackDiagnostics.value.device ?: return false
            if (actual.deviceId != expectedDevice.deviceId || actual.vendorId != vendorId || actual.productId != productId ||
                witnessed.vendorId != vendorId || witnessed.productId != productId ||
                _selectedPolicy.value != FidelityPolicy.WIDE || _flipInProgress.value ||
                hereticalControllerState.value == HereticalControllerState.Preparing) return false
            val saved = wideOutputTargetsByDevice[vendorId to productId]
                ?: com.voxmachinaaudio.player.common.WideOutputTarget.AUTO
            val clearingOnly = target != saved &&
                (target.rateHz == saved.rateHz || target.rateHz == null) &&
                (target.depthBits == saved.depthBits || target.depthBits == null)
            if (clearingOnly) return true
            val profiles = witnessed.dacCapabilities?.descriptorProfiles.orEmpty()
            return com.voxmachinaaudio.player.engine.regime.wideOutputTargetIsAdmissible(target, profiles, witnessed.quirkProfile)
        }
        var admitted = false
        val editable = engine.tryCommitWideOutputTarget { admitted = admissible() }
        return when {
            !editable -> com.voxmachinaaudio.player.common.WideSelectionOutcome.LOCKED
            !admitted -> com.voxmachinaaudio.player.common.WideSelectionOutcome.UNAVAILABLE
            else -> null
        }
    }

    /** Wide's only selection door: validate the live DAC/lock and publish one next-track pair. */
    suspend fun selectWideOutputTarget(
        vendorId: Int,
        productId: Int,
        target: com.voxmachinaaudio.player.common.WideOutputTarget,
    ): com.voxmachinaaudio.player.common.WideSelectionOutcome = kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
        flipMutex.withLock {
            val dac = engine.currentDevice ?: return@withLock com.voxmachinaaudio.player.common.WideSelectionOutcome.UNAVAILABLE
            wideSelectionRefusalNow(dac, vendorId, productId, target)?.let { return@withLock it }
            val key = vendorId to productId
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    // The house order: durable save, then the cache, THEN the
                    // engine's latch force. The accepted old-model preference remains valid if unplugged
                    // AFTER acceptance. A write failure throws before any runtime state is published.
                    wideOutputTargetStore.save(vendorId, productId, target)
                    wideOutputTargetsByDevice = wideOutputTargetsByDevice + (key to target)
                    publishWideOutputTargetForCurrentDevice()
                    com.voxmachinaaudio.player.common.WideSelectionOutcome.SAVED
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    Log.e(TAG, "Wide output choice could not be saved", error)
                    com.voxmachinaaudio.player.common.WideSelectionOutcome.SAVE_FAILED
                }
            }
        }
    }

    /**
     * Re-align [_selectedPolicy] to what the Engine actually holds after it REFUSED [refused]
     * (I8), so the UI never believes a refused policy is current while the
     * engine never took it. The typed [refusal] is logged here; the typed return value of the
     * relaying call is the channel to the caller. Used by [applyFidelityPolicy]'s relay and
     * [acquireUsb], and by the ViewModel's playlist-override restore (a direct engine call whose
     * refusal the service must still mirror).
     */
    fun realignSelectedPolicyToEngine(refused: FidelityPolicy, refusal: FidelityPolicyRefusal) {
        Log.w(TAG, "engine refused $refused ($refusal) - re-aligning the selected policy to the " +
            "engine's ${engine.fidelityPolicy.value}")
        _selectedPolicy.value = engine.fidelityPolicy.value
    }

    /**
     * Acquire the heretical pipeline from [OutputOwner.None].
     *
     * Called by two paths:
     * 1. [flipUsbToHeretical] — after the USB release step (6) sets `owner=None`.
     * 2. [applyFidelityPolicy] None-state recovery branch — re-acquires after an exception
     *    stranded the FSM in [OutputOwner.None] (USB already released at step 6).
     *
     * Must be called under [flipMutex]. Does NOT run a USB-release leg (owner is already None —
     * USB claim already released). On failure: leaves `owner = None` and logs; never
     * silent-fallbacks to another state.
     *
     * Step order: unregisterUsbReceivers → acquireOutput →
     * setPlaybackToLocal → owner=Heretical → registerHereticalReceivers.
     */
    private suspend fun acquireHeretical() {
        Log.i(TAG, "acquireHeretical: begin (owner=None → Heretical)")
        try {
            // Close the USB-broadcast window before opening the AudioTrack.
            unregisterUsbReceivers()
            hereticalPipeline.acquireOutput()
            mediaSessionManager.setPlaybackToLocal(android.media.AudioManager.STREAM_MUSIC)
            outputOwner = OutputOwner.Heretical
            // Switch activePipeline to heretical at the same point outputOwner is set.
            _activePipeline.value = hereticalPipeline
            signalQueueView()
            registerHereticalReceivers()
            Log.i(TAG, "acquireHeretical: complete — owner=Heretical activePipeline=HereticalPipeline")
        } catch (e: Exception) {
            Log.e(TAG, "acquireHeretical: failed — leaving owner=None for retry", e)
            // owner remains None; caller may retry via applyFidelityPolicy.
        }
    }

    /**
     * Acquire the USB pipeline from [OutputOwner.None].
     *
     * Called by two paths:
     * 1. [flipHereticalToUsb] — after heretical output is released and `owner=None`.
     * 2. [applyFidelityPolicy] None-state recovery branch — re-acquires after an exception
     *    stranded the FSM in [OutputOwner.None] (no USB ownership currently held).
     *
     * Must be called under [flipMutex]. Does NOT run a heretical-release leg (owner is already
     * None — heretical claim already released). Step (7) MAY FAIL (device not present,
     * permission denied) → lands in the engine's dead/no-DAC state. On failure: leaves
     * `owner = None` and logs; never silent-fallbacks to Heretical (Charter §VI).
     */
    private suspend fun acquireUsb(policy: FidelityPolicy) {
        Log.i(TAG, "acquireUsb: begin policy=$policy (owner=None → Usb)")
        try {
            registerUsbReceivers()
            // The engine's admission is TYPED. A refusal here (the DAC's
            // native alternate vanished between the pre-check and this relay) must not be swallowed
            // into "UI believes the policy active while the engine never took it": the verdict is
            // logged and the selected policy is re-aligned to what the engine actually holds.
            engine.setFidelityPolicy(policy)?.let { refusal ->
                realignSelectedPolicyToEngine(policy, refusal)
            }
            // Invalidate USB identity before
            // refreshDevice so a software flip-back disarms the onDeviceAttached idempotency
            // guard (UCM:301 `if (currentDevice?.deviceId == device.deviceId) return`).
            // Without this, the guard skips the full attach path, leaving currentConnection
            // null and profilesPresent stuck true — causing a play-halt and no HVC re-push.
            // Null-guard: makes cold-start and None-recovery callers explicit no-ops
            // (currentDevice is already null on those paths).
            if (engine.currentDevice != null) engine.invalidateUsbIdentity()
            engine.refreshDevice()
            mediaSessionManager.setPlaybackToLocal(android.media.AudioManager.STREAM_MUSIC)
            outputOwner = OutputOwner.Usb
            // Switch activePipeline back to the engine adapter at the same point
            // outputOwner is set. _activePipeline was already seeded with EnginePlaybackController
            // in onCreate; this re-assigns it (no-op on cold-start USB path, correct on flip).
            // Reuse the long-lived adapter (no per-flip coroutine leak).
            _activePipeline.value = enginePlaybackController
            Log.i(TAG, "acquireUsb: complete — owner=Usb activePipeline=EnginePlaybackController")
        } catch (e: Exception) {
            Log.e(TAG, "acquireUsb: failed — leaving owner=None; reattach DAC to recover", e)
            // owner remains None; user must reattach the DAC (engine dead/no-DAC state).
        }
    }

    /**
     * Flip — Usb → Heretical.
     *
     * Must be called under [flipMutex]. Steps:
     * (1) write-ahead persisted by caller; (2) owner = ReleasingUsb; (3) engine stop + native
     * release; (4) await Kotlin fd-close; (5) scheduleTearDown + await daemon;
     * (6) owner = None; (7) acquireHeretical() [unregisterUsb → acquireOutput → local →
     * owner=Heretical → registerHeretical]; (8) complete.
     */
    private suspend fun flipUsbToHeretical() {
        Log.i(TAG, "flipUsbToHeretical: begin")
        _flipInProgress.value = true
        try {
            // (2) Enter the releasing-USB transient state.
            outputOwner = OutputOwner.ReleasingUsb

            // (3) + (4) — under NonCancellable: the USB release MUST complete even if the
            // caller coroutine is cancelled mid-flip (I-FLIP-RELEASE-NONCANCELLABLE).
            withContext(NonCancellable) {
                // (3) Engine stop: dispatches StopRequested through the coordinator FSM,
                // which cancels trialJob and triggers native ISO URB halt + alt-0 reset +
                // native dup-close. Also cancels in-flight scan and clears currentConnection.
                val fdCloseJob = engine.prepareUsbHandoff()

                // (4) Await Kotlin fd-close strictly (bounded at 5s).
                // NOT the scan-path's lenient 5s "proceed anyway" — if this times out we
                // proceed because the kernel will reclaim the fd on its own, but we log the
                // anomaly. I-USB-RELEASE-CONFIRMED.
                val fdClosed = withTimeoutOrNull(5_000L) { fdCloseJob.join() } != null
                if (!fdClosed) {
                    Log.w(TAG, "flipUsbToHeretical: fd-close timed out after 5s — proceeding")
                }

                // (5) Schedule daemon tear-down and await quiescence (I-DAEMON-QUIESCED-BEFORE-HERETICAL).
                boundMaledictionDaemon?.let { daemon ->
                    daemon.scheduleTearDown("policy_flip_to_heretical")
                    daemon.awaitDormant(timeoutMs = 3_000L)
                }

                // (6) USB claim is fully released.
                outputOwner = OutputOwner.None
            }

            // (7)+(8) Delegate to acquireHeretical() — owns the unregister-before-acquire
            // order and the owner=Heretical + registerHereticalReceivers() step.
            // On exception inside acquireHeretical(), owner remains None (logged there);
            // flipUsbToHeretical's outer catch is a backstop for anything else.
            acquireHeretical()
        } catch (e: Exception) {
            Log.e(TAG, "flipUsbToHeretical: exception during USB-release leg — owner=$outputOwner", e)
            // If we fail before step (6), owner is ReleasingUsb — leave as None was unreachable.
            // If we fail at step (6) transition itself, owner may be None or ReleasingUsb.
            // acquireHeretical() handles its own exceptions internally.
        } finally {
            _flipInProgress.value = false
        }
    }

    /**
     * Flip — Heretical → Usb.
     *
     * Symmetric with [flipUsbToHeretical]. Step (7) (USB permission+open+scan) MAY FAIL
     * → lands in the engine's existing dead/no-DAC state (detach/reattach to recover).
     * Never a silent fallback to Heretical (Charter §VI).
     */
    private suspend fun flipHereticalToUsb(policy: FidelityPolicy) {
        Log.i(TAG, "flipHereticalToUsb: begin policy=$policy")
        _flipInProgress.value = true
        try {
            // Mirror the Usb→Heretical order symmetrically.
            // (2) Transitional state.
            outputOwner = OutputOwner.None
            signalQueueView()

            // Disarm the codec-shift receiver before releasing heretical output.
            unregisterHereticalReceivers()

            // (3)+(4) Release heretical output under NonCancellable.
            withContext(NonCancellable) {
                hereticalPipeline.releaseOutput()
                // Step 2: clear heretical errors AFTER releaseOutput() and BEFORE
                // acquireUsb() — outputOwner is None here, so the emission gate in onPipelineEvent
                // already blocks new H-errors. The VM observes this signal and purges stale
                // H-prefixed errors from _errors. INV-3: no stale heretical error survives flip-to-USB.
                _clearHereticalErrorsFlow.tryEmit(Unit)
                Log.d(TAG, "flipHereticalToUsb: clearHereticalErrors signal emitted")
            }

            // (7) Delegate to acquireUsb() — owns the register-receivers, engine relay,
            // refreshDevice, setPlaybackToLocal, and owner=Usb steps.
            // I-COLD-START-NO-SPURIOUS-CLAIM: acquireUsb() arms USB receivers only now
            // (owner!=Usb→Usb).
            acquireUsb(policy)
            // After the USB adapter is the active pipeline again, so observers take the queue.
            if (outputOwner == OutputOwner.Usb) engine.queueEventBridge.publishQueueAfterReturn()
        } catch (e: Exception) {
            Log.e(TAG, "flipHereticalToUsb: exception during heretical-release leg — owner=$outputOwner", e)
        } finally {
            _flipInProgress.value = false
        }
    }

    /**
     * Heretical route mini-flip.
     *
     * A route change within the heretical pipeline is a mini-flip: stop the current session,
     * let the BtRouteRepository settle the new selection (it is already live at this point),
     * then start a new session targeting the new route. The whole operation runs under the
     * [flipMutex] to prevent concurrent policy flips during the re-open window.
     *
     * Picker greying is handled by [PlaybackViewModel.hereticalRouteSettled] — derived from
      * [hereticalControllerState] (Preparing = not settled).
     *
     * Called by the route picker when the user selects a different heretical route, and
     * by the arrival watcher when a Bluetooth device arrives under
     * HERETICAL and a session is live.
     * No-op when [outputOwner] != [OutputOwner.Heretical].
     */
    suspend fun performHereticalMiniFlip() {
        if (outputOwner != OutputOwner.Heretical) {
            Log.d(TAG, "performHereticalMiniFlip: owner=$outputOwner — not heretical, ignoring")
            return
        }
        flipMutex.withLock {
            if (outputOwner != OutputOwner.Heretical) return@withLock
            // FIX C: capture playback position and pause state BEFORE stop() nulls the session.
            val seekFrame = hereticalPipeline.currentPlaybackHeadFrames()
            val wasPaused = hereticalPipeline.hereticalState.value == HereticalControllerState.Paused
            Log.d(TAG, "performHereticalMiniFlip: begin — stopping current session at frame=$seekFrame wasPaused=$wasPaused")
            // FIX C: _miniFlipInProgress latch retired. The hereticalControllerState FSM
            // enters Preparing when the new session starts, which the VM derives live
            // via hereticalRouteSettled. No explicit set/clear needed here.
            try {
                // stop() is now suspend; withContext(NonCancellable) ensures
                // the teardown completes even if the outer coroutine is cancelled.
                withContext(NonCancellable) {
                    hereticalPipeline.stop()
                }
                // FIX C: arm pause-on-install before play() enqueues the new session.
                // Must be called AFTER stop() completes (so pauseNextSession isn't consumed
                // by a stale concurrent launchSession), and BEFORE play() so the flag is
                // in place when launchSession runs.
                hereticalPipeline.armPauseAfterNextPlay(wasPaused)
                // Allow BtRouteRepository to reflect the new selection (it updates synchronously
                // when the user-selected route StateFlow is written; no delay needed here).
                // Use the parameterized play() to avoid ambiguity with override suspend fun play().
                // FIX C.1: pass seekFrame (captured before stop) instead of hardcoded 0L,
                // so the listener resumes at the same track position after a route change.
                hereticalPipeline.play(
                    outputSampleRateHz = HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ,
                    seekFramePosition = seekFrame,
                )
                Log.d(TAG, "performHereticalMiniFlip: complete — new session started on updated route at frame=$seekFrame paused=$wasPaused")
            } catch (e: Exception) {
                Log.e(TAG, "performHereticalMiniFlip: exception during re-open — ${e.message}", e)
            }
            // FIX C: no finally { _miniFlipInProgress.value = false } needed — latch retired.
        }
    }

    // ALL ViewModel transport calls route here. Each method branches on [outputOwner]:
    //   Heretical → heretical pipeline (no PlaybackCoordinator / computeIsStartLawful).
    //   Usb (or other) → engine.
    //
    // Calling engine.* directly under HERETICAL would raise E01 ("connect a DAC"), because
    // computeIsStartLawful requires DEVICE_ATTACHED_PERMITTED.

    /**
     * Load [tracks] into the shared [QueueManager] and start playback.
     *
     * Under HERETICAL: populates the shared [QueueManager] via [QueueManager.loadTracks]
     * (the clean queue-population seam — no USB session start, no coordinator touch), then
     * calls [HereticalPipeline.play] to begin the session. The heretical pipeline reads the
     * current track from [HereticalQueueSource], which is backed by the same [QueueManager].
     * [PlaybackCoordinator.computeIsStartLawful] is NEVER reached on this path.
     *
     * Under USB: delegates to [engine.startQueuePlayback], unchanged.
     *
     * Call-site: [PlaybackViewModel.startQueuePlayback] / [PlaybackViewModel.startQueuePlaybackResolved].
     */
    fun requestStartQueuePlayback(
        tracks: List<com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest>,
        startIndex: Int = 0,
        shuffled: Boolean = false,
    ) {
        if (outputOwner == OutputOwner.Heretical) {
            // Populate the shared QueueManager — this is the ONLY queue state mutation under HERETICAL.
            // No prewarm, no coordinator event, no USB session start.
            // loadTracks destructively clears/rebuilds
            // _tracks/_shuffleOrder/_currentIndex/_entryIds; must be serialised under queueLock
            // against the IO-thread adapter advance()/reads. The subsequent serviceScope.launch
            // stays OUTSIDE the lock (it is async and contains no QueueManager access).
            val load = {
                synchronized(engine.queueEventBridge.queueLock) {
                    engine.queueEventBridge.queueManager.loadTracks(tracks, startIndex)
                }
                signalQueueView()
                engine.queueEventBridge.askBeatOrderForLane(shuffled)
            }
            if (engine.skipSecondsLive > 0) {
                skipHeretical(load)
                return
            }
            load()
            Log.d(TAG, "requestStartQueuePlayback[heretical]: queue loaded " +
                "tracks=${tracks.size} startIndex=$startIndex uri=${tracks.getOrNull(startIndex)?.uriString}")
            // Stop current session then play via activePipeline.
            // Capture activePipeline.value once to avoid TOCTOU across the
            // suspend boundary (activePipeline could switch between stop() and play()).
            serviceScope.launch {
                val p = activePipeline.value
                p.stop()
                p.play()
            }
            return
        }
        // USB path — unchanged (engine.startQueuePlayback handles coordinator/prewarm machinery).
        engine.startQueuePlayback(tracks, startIndex, shuffled)
    }

    // Started undispatched: with the pipeline's locks free, the queue moves before the caller returns.
    private fun skipHeretical(move: () -> Unit) {
        serviceScope.launch(start = CoroutineStart.UNDISPATCHED) { hereticalPipeline.skip(move) }
    }

    /**
     * Stop playback and discard the current queue session.
     *
     * Under HERETICAL: stops the heretical pipeline session.
     * Under USB: delegates to [engine.stopPlayback].
     */
    fun requestStopPlayback() {
        // Guard the request* common sink (same rationale
        // as requestPlay above — MediaSession onStop :1899 bypasses onStartCommand).
        if (!fullyInitialized) {
            Log.w(TAG, "requestStopPlayback: service not fully initialized, ignoring")
            return
        }
        // Polymorphic dispatch — collapses the heretical/USB fork.
        // stop() is suspend; launch on serviceScope.
        serviceScope.launch {
            activePipeline.value.stop()
            Log.d(TAG, "requestStopPlayback: stop dispatched (polymorphic, owner=$outputOwner)")
        }
    }

    /**
     * Insert [tracks] after the currently playing position ("play next").
     *
     * Under HERETICAL: inserts tracks into the shared [QueueManager] via
     * [QueueManager.insertAfterCurrent]. No session teardown — the heretical
     * pipeline reads the updated queue on next natural advancement.
     * Under USB: delegates to [engine.playNext].
     */
    fun requestPlayNext(
        tracks: List<com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest>,
    ) {
        if (outputOwner == OutputOwner.Heretical) {
            // Serialise under queueLock — same race class as
            // requestSetShuffleMode/setRepeatMode; leaving mutations unlocked is a half-measure.
            synchronized(engine.queueEventBridge.queueLock) {
                engine.queueEventBridge.queueManager.insertAfterCurrent(tracks)
            }
            signalQueueView()
            Log.d(TAG, "requestPlayNext[heretical]: inserted ${tracks.size} tracks after current")
            return
        }
        engine.playNext(tracks)
    }

    /**
     * D-Queue-mut: Remove a track by raw queue index.
     *
     * Under HERETICAL: mutates the shared [QueueManager] directly. If the removed entry is the
     * currently-playing track, stops the heretical pipeline and starts the new current track
     * (or stops entirely if the queue is now empty). Under USB: delegates to [engine.removeFromQueue].
     *
     * Seal: host mutates shared QueueManager; heretical pipeline receives play/stop commands
     * only via its own surface. No heretical type enters engine/ or vice versa.
     */
    fun requestRemoveFromQueue(rawIndex: Int) {
        if (outputOwner == OutputOwner.Heretical) {
            val index = queueRawIndex(rawIndex) ?: return
            val qm = engine.queueEventBridge.queueManager
            // Snapshot + removal in ONE block so the wasCurrentIndex
            // read and the removeTrack mutation are atomic together.
            val (wasCurrentIndex, newCurrentTrack) = synchronized(engine.queueEventBridge.queueLock) {
                val was = qm.snapshot().currentIndex
                qm.removeTrack(index)
                was to qm.currentTrack()
            }
            signalQueueView()
            Log.d(TAG, "requestRemoveFromQueue[heretical]: removed rawIndex=$rawIndex wasCurrentIndex=$wasCurrentIndex")
            if (index == wasCurrentIndex) {
                // Removed the playing track — restart on the new current (or stop if queue empty).
                // stop() is suspend — launch on serviceScope.
                // Transport primitives go through activePipeline.value for
                // consistency; queue mutation (above) stays host-forked.
                serviceScope.launch {
                    val p = activePipeline.value
                    p.stop()
                    if (newCurrentTrack != null) {
                        p.play()
                        Log.d(TAG, "requestRemoveFromQueue[heretical]: restarted on new current track")
                    } else {
                        Log.d(TAG, "requestRemoveFromQueue[heretical]: queue empty after removal — stopped")
                    }
                }
            }
            return
        }
        engine.removeFromQueue(rawIndex)
    }

    /**
     * D-Queue-mut: Remove a track by stable entry id (identity-targeted).
     *
     * Under HERETICAL: resolves raw index via [QueueManager.rawIndexOfEntryId], then delegates
     * to [requestRemoveFromQueue]. Under USB: delegates to [engine.removeFromQueueByEntryId].
     */
    fun requestRemoveFromQueueByEntryId(entryId: Long) {
        if (outputOwner == OutputOwner.Heretical) {
            val qm = engine.queueEventBridge.queueManager
            // The entryId→rawIndex resolve AND
            // removeTrack AND wasCurrentIndex/newCurrentTrack capture are performed inside ONE
            // synchronized(queueLock) block. A two-lock pattern (resolve under lock,
            // release, delegate to requestRemoveFromQueue which re-locks) leaves a window where a
            // concurrent add/remove could shift the index between the two lock acquisitions and
            // cause the wrong track to be removed. The coroutine launch is OUTSIDE the lock
            // (async, no QueueManager access).
            val rawIndex: Int
            val wasCurrentIndex: Int
            val newCurrentTrack: com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest?
            if (engine.skipSecondsLive > 0 &&
                synchronized(engine.queueEventBridge.queueLock) { qm.currentEntryId() } == entryId
            ) {
                skipHeretical {
                    synchronized(engine.queueEventBridge.queueLock) {
                        val at = qm.rawIndexOfEntryId(entryId)
                        if (at >= 0) qm.removeTrack(at)
                    }
                    signalQueueView()
                }
                return
            }
            synchronized(engine.queueEventBridge.queueLock) {
                rawIndex = qm.rawIndexOfEntryId(entryId)
                if (rawIndex < 0) {
                    Log.w(TAG, "requestRemoveFromQueueByEntryId[heretical]: entryId=$entryId not found — no-op")
                    return
                }
                wasCurrentIndex = qm.snapshot().currentIndex
                qm.removeTrack(rawIndex)
                newCurrentTrack = qm.currentTrack()
            }
            signalQueueView()
            Log.d(TAG, "requestRemoveFromQueueByEntryId[heretical]: removed entryId=$entryId rawIndex=$rawIndex wasCurrentIndex=$wasCurrentIndex")
            if (rawIndex == wasCurrentIndex) {
                serviceScope.launch {
                    val p = activePipeline.value
                    p.stop()
                    if (newCurrentTrack != null) {
                        p.play()
                        Log.d(TAG, "requestRemoveFromQueueByEntryId[heretical]: restarted on new current track")
                    } else {
                        Log.d(TAG, "requestRemoveFromQueueByEntryId[heretical]: queue empty after removal — stopped")
                    }
                }
            }
            return
        }
        engine.removeFromQueueByEntryId(entryId)
    }

    /**
     * D-Queue-mut: Move a track by display indices.
     *
     * Under HERETICAL: mutates the shared [QueueManager] directly via [QueueManager.moveDisplayEntry].
     * Does NOT restart the heretical session (the playing track's position in the queue is unchanged
     * unless it was the moved track, which is an edge case tolerated by the spec). Under USB: delegates
     * to [engine.moveQueueEntry].
     */
    fun requestMoveQueueEntry(fromDisplay: Int, toDisplay: Int) {
        if (outputOwner == OutputOwner.Heretical) {
            // While the shown list is held whole a drag does nothing: its moves would act on a list that does not change.
            if (queueViewHeld != null) return
            // Serialise under queueLock — same race class as sibling mutations.
            synchronized(engine.queueEventBridge.queueLock) {
                engine.queueEventBridge.queueManager.moveDisplayEntry(fromDisplay, toDisplay)
            }
            signalQueueView()
            Log.d(TAG, "requestMoveQueueEntry[heretical]: from=$fromDisplay to=$toDisplay")
            return
        }
        engine.moveQueueEntry(fromDisplay, toDisplay)
    }

    /**
     * Append [tracks] to the end of the current queue.
     *
     * Under HERETICAL: mutates the shared [QueueManager] directly via [QueueManager.appendTracks].
     * No session teardown — the heretical pipeline reads the updated queue on next natural advancement.
     * Under USB: delegates to [engine.appendToQueue] which routes through [QueueEventBridge]
     * (guarded by queueMode).
     *
     * Forked so HERETICAL does not silently drop due to queueMode == false.
     */
    fun requestAppendToQueue(
        tracks: List<com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest>,
    ) {
        if (outputOwner == OutputOwner.Heretical) {
            // Serialise under queueLock — same race class as sibling mutations.
            synchronized(engine.queueEventBridge.queueLock) {
                val qm = engine.queueEventBridge.queueManager
                for (track in tracks) qm.addTrack(track)
            }
            signalQueueView()
            Log.d(TAG, "requestAppendToQueue[heretical]: appended ${tracks.size} tracks")
            return
        }
        engine.appendToQueue(tracks)
    }

    /**
     * Jump to a specific track by raw queue index.
     *
     * Under HERETICAL: sets the [QueueManager] current index via [QueueManager.jumpTo], then
     * stops the active session and starts the new current track. If the queue is empty after
     * the jump (guard), no session is started.
     * Under USB: delegates to [engine.jumpToQueueIndex] which routes through [QueueEventBridge].
     *
     * Forked so HERETICAL does not silently drop due to queueMode == false.
     */
    fun requestJumpToQueueIndex(rawIndex: Int) {
        if (outputOwner == OutputOwner.Heretical) {
            val index = queueRawIndex(rawIndex) ?: return
            if (engine.skipSecondsLive > 0) {
                skipHeretical {
                    synchronized(engine.queueEventBridge.queueLock) {
                        engine.queueEventBridge.queueManager.jumpTo(index)
                    }
                    signalQueueView()
                }
                return
            }
            // jumpTo + currentTrack read in ONE block so the post-jump
            // current-track check is consistent with the index that was just set.
            val (currentUri, newCurrentTrack) = synchronized(engine.queueEventBridge.queueLock) {
                val qm = engine.queueEventBridge.queueManager
                qm.jumpTo(index)
                qm.currentTrack()?.uriString to qm.currentTrack()
            }
            signalQueueView()
            Log.d(TAG, "requestJumpToQueueIndex[heretical]: jumped to rawIndex=$rawIndex currentUri=$currentUri")
            // stop() is suspend — launch on serviceScope so teardown is
            // awaited before play() opens a new session.
            // Transport primitives go through activePipeline.value for consistency.
            serviceScope.launch {
                val p = activePipeline.value
                p.stop()
                if (newCurrentTrack != null) {
                    p.play()
                    Log.d(TAG, "requestJumpToQueueIndex[heretical]: play dispatched on new index")
                } else {
                    Log.w(TAG, "requestJumpToQueueIndex[heretical]: queue empty after jump — stopped")
                }
            }
            return
        }
        engine.jumpToQueueIndex(rawIndex)
    }

    /**
     * Set the shuffle mode.
     *
     * Under HERETICAL: sets the mode directly on the shared [QueueManager] via
     * [QueueManager.setShuffleMode]. The heretical pipeline reads the updated queue
     * state on the next natural track advancement.
     * Under USB: delegates to [engine.setShuffleMode] which routes through [QueueEventBridge].
     *
     * Forked so HERETICAL does not silently drop due to queueMode == false.
     */
    fun requestSetShuffleMode(mode: com.voxmachinaaudio.player.engine.queue.ShuffleMode) {
        if (outputOwner == OutputOwner.Heretical) {
            // Mutation + snapshot in ONE synchronized block so no
            // IO-thread advance() can interleave between setShuffleMode and snapshot().
            // queueLock is the SAME monitor used by dispatchQueueEvent on the covenant road.
            val snap = synchronized(engine.queueEventBridge.queueLock) {
                engine.queueEventBridge.queueManager.setShuffleMode(mode)
                engine.queueEventBridge.queueManager.snapshot()
            }
            Log.d(TAG, "requestSetShuffleMode[heretical]: mode=$mode")
            signalQueueView()
            if (mode == com.voxmachinaaudio.player.engine.queue.ShuffleMode.ON) engine.queueEventBridge.askBeatOrderForLane()
            // A.2 — reconcile widget icons on the heretical road. The covenant path reconciles
            // via coordinator → playbackDiagnostics → onDiagnosticsChanged (the shuffle/repeat
            // write block inside onDiagnosticsChanged). The heretical fork bypasses that flow, so
            // we reconcile here from the live post-mutation snapshot to keep shuffle/repeat icons
            // truthful. Writes ONLY PREF_KEY_SHUFFLE_ORDINAL/PREF_KEY_REPEAT_ORDINAL — never
            // PREF_KEY_IS_HERETICAL or title/artist (INV-A2).
            com.voxmachinaaudio.player.widget.LesserWitnessController.instance
                ?.reconcileQueueModes(snap.shuffleMode, snap.repeatMode)
            return
        }
        engine.setShuffleMode(mode)
    }

    /**
     * Set the repeat mode.
     *
     * Under HERETICAL: sets the mode directly on the shared [QueueManager] via
     * [QueueManager.setRepeatMode]. The heretical pipeline reads the updated queue
     * state on the next natural track advancement.
     * Under USB: delegates to [engine.setRepeatMode] which routes through [QueueEventBridge].
     *
     * Forked so HERETICAL does not silently drop due to queueMode == false.
     */
    fun requestSetRepeatMode(mode: com.voxmachinaaudio.player.engine.queue.RepeatMode) {
        if (outputOwner == OutputOwner.Heretical) {
            // Mutation + snapshot in ONE synchronized block so no
            // IO-thread advance() can interleave between setRepeatMode and snapshot().
            // queueLock is the SAME monitor used by dispatchQueueEvent on the covenant road.
            val snap = synchronized(engine.queueEventBridge.queueLock) {
                engine.queueEventBridge.queueManager.setRepeatMode(mode)
                engine.queueEventBridge.queueManager.snapshot()
            }
            Log.d(TAG, "requestSetRepeatMode[heretical]: mode=$mode")
            signalQueueView()
            // A.2 — reconcile widget icons on the heretical road (same rationale as
            // requestSetShuffleMode above — see that method's comment). Reads the live
            // post-mutation snapshot so both ordinals are always consistent.
            com.voxmachinaaudio.player.widget.LesserWitnessController.instance
                ?.reconcileQueueModes(snap.shuffleMode, snap.repeatMode)
            return
        }
        engine.setRepeatMode(mode)
    }

    /**
     * Synthesize a [QueueSnapshot] from the shared [QueueManager] for HERETICAL display.
     *
     * Read through [hereticalQueueView], which builds it on each signal; the engine's own queue is the source under USB.
     *
     * [transitionPolicy] names CROSSFADE while the play head lies in a mix and the hard cut otherwise. The other
     * coordinator fields ([prewarmState], [transitionFeasibility], [lastCommitPath], [transitionActivity]) are set to
     * inert sentinel values: the heretical pipeline has no prewarm coordinator (its session runs songs into each other
     * itself). [currentGeneration] is a revision that rises when the entries or the current index change. [displayOrder] is populated so the queue
     * browser sees the correct ordered list.
     *
     * Returns null if [engine] has not been initialized (pre-[onCreate] defensive guard).
     */
    fun currentSharedQueueSnapshot(): QueueSnapshot? {
        if (!::engine.isInitialized) return null
        val qm = engine.queueEventBridge.queueManager
        // All five qm calls (snapshot/displayOrderSnapshot/
        // currentTrack/nextTrack/previousTrack) are wrapped in ONE synchronized block so the
        // composed snapshot is internally consistent — no torn read across the five calls.
        // This is called off the main thread, on each queue-view signal; the lock hold
        // is a brief in-memory snapshot copy with no IO, no suspension, and no nested lock
        // acquisition, so there is no ANR risk.
        return synchronized(engine.queueEventBridge.queueLock) {
            val snap = qm.snapshot()
            val (displayEntries, currentDisplayIdx) = qm.displayOrderSnapshot()
            val entryIds = LongArray(displayEntries.size) { displayEntries[it].entryId }
            // A renewal of the same queue keeps its revision: the Now Playing pager recentres on a new one.
            if (currentDisplayIdx != queueViewIndex || !entryIds.contentEquals(queueViewEntryIds)) {
                queueViewEntryIds = entryIds
                queueViewIndex = currentDisplayIdx
                queueViewRevision.incrementAndGet()
            }
            QueueSnapshot(
                currentIndex = snap.currentIndex,
                queueSize = snap.tracks.size,
                currentTrack = qm.currentTrack(),
                nextTrack = qm.nextTrack(),
                previousTrack = qm.previousTrack(),
                repeatMode = snap.repeatMode,
                shuffleMode = snap.shuffleMode,
                transitionPolicy = if (::hereticalPipeline.isInitialized && hereticalPipeline.isCrossfadeAudible) {
                    TransitionPolicy.CROSSFADE
                } else {
                    TransitionPolicy.PREWARMED_HARD_CUT
                },
                prewarmState = "Idle",
                transitionFeasibility = null,
                lastCommitPath = null,
                currentGeneration = queueViewRevision.get(),
                transitionActivity = TransitionActivityState.INACTIVE,
                displayOrder = displayEntries,
                currentDisplayIndex = currentDisplayIdx,
            )
        }
    }


    /**
     * Focus-aware play request. All user-initiated play actions (UI, notification,
     * MediaSession, Bluetooth) route here to re-request audio focus before
     * resuming or recovering. So does the arrival watcher: under HERETICAL, [heedArrival]
      * presses Play on the listener's behalf once it has chosen the arrived route, and it passes through the same focus request and the same barrier guard.
     *
     * Public so [PlaybackViewModel] can route play() through the service fork
     * instead of calling engine directly.
     */
    fun requestPlay() {
        // Guard the request* common sink. This method is
        // reachable both from onStartCommand (already guarded, :3400) and directly from
        // MediaSession transport callbacks (hardware keys / AVRCP / Android Auto,
        // MediaSessionManager onPlay wiring :1897), which bypass onStartCommand entirely.
        // A not-yet-initialized service has nothing to play; bare no-op return is safe.
        if (!fullyInitialized) {
            Log.w(TAG, "requestPlay: service not fully initialized, ignoring")
            return
        }
        // Branch on output owner for heretical pipeline path.
        // The heretical pipeline manages its own session lifecycle (AudioTrack-based);
        // the USB engine's held-vow / recovery / scan machinery does not apply.
        if (outputOwner == OutputOwner.Heretical) {
            val granted = audioFocusAdapter.requestFocus()
            if (!granted) {
                Log.w(TAG, "requestPlay[heretical]: audio focus denied")
                return
            }
            // User took ownership of the transport — clear captured focus-pause intent so a
            // later AUDIOFOCUS_GAIN does not auto-resume.
            // The arrival watcher's call clears it too: the arrival
            // is the listener's Play pressed for them, so it takes the transport the same way.
            setResumeOnFocusGain(false, "requestPlay-heretical")
            // Dispatch polymorphically. The heretical pipeline's play() dispatches to
            // play() or is a no-op if already Playing/Preparing (FSM guard in HereticalPipeline.play).
            // The resume-if-paused branch is handled by resume() which the host dispatches
            // based on the current TransportState.
            // Capture activePipeline.value once to avoid double-snapshot TOCTOU.
            // Barrier guard: swallow ALL heretical play calls while the
            // route-disconnect close coroutine is in flight. This is deliberately broader than a
            // resume-only suppression: it must block fresh play() calls as well, because a fresh
            // play() arriving here while the barrier is pending would still try to start a new
            // session against a stale or not-yet-cleared route. The inline flat guard is correct
            // precisely because it intercepts any play — not just resumes — preventing a fresh
            // play() from racing closeActiveSessionAndMarkPaused(). The user can press Play again
            // once the barrier settles (sub-tick, exception-safe finally clears it).
            if (hereticalPipeline.isRouteDisconnectBarrierPending) {
                Log.d(TAG, "requestPlay[heretical]: route-disconnect barrier in flight — ignoring play")
                return
            }
            val p = activePipeline.value
            val currentTransportState = p.controllerState.value
            if (currentTransportState == TransportState.Paused && hereticalPipeline.hasActiveSession) {
                p.resume()
                Log.d(TAG, "requestPlay[heretical]: resumed from Paused (polymorphic)")
            } else if (currentTransportState != TransportState.Playing &&
                       currentTransportState != TransportState.Preparing) {
                serviceScope.launch { p.play() }
                Log.d(TAG, "requestPlay[heretical]: play() dispatched (polymorphic, state=$currentTransportState)")
            } else {
                Log.d(TAG, "requestPlay[heretical]: already $currentTransportState — no-op (polymorphic)")
            }
            return
        }


        // Flip-window guard. The flip-out leg writes a recovery
        // bookmark (prepareUsbHandoff) that the flip-back reattach consumes; during the transient
        // ReleasingUsb / None states the Lesser Witness widget mirrors hasRecoveryBookmark and may
        // render a play button. A tap in that window must NOT reach the recovery arm below and
        // null the flip bookmark via tryRecovery → setRecoveryBookmark(null), or the flip-back
        // would cold-start the queue at index 0. Only the live USB owner may drive this path;
        // the cold-start default is Usb (:714), so genuine cold-boot recovery is unaffected.
        if (outputOwner != OutputOwner.Usb) {
            Log.d(TAG, "requestPlay[usb]: output mid-flip (owner=$outputOwner) — ignoring play; the flip reattach resumes")
            return
        }

        // Debounce: if a vow is already held and the transient gate still applies
        // (device known, scan in progress), short-circuit without re-requesting focus or
        // re-logging. One press = one focus request = one log line. N presses = same.
        if (pendingPlayIntent.get() && engine.currentDevice != null && !engine.hasDacConnected) {
            Log.d(TAG, "Kept Vow: debounce — vow already held, scan still in progress")
            return
        }

        val granted = audioFocusAdapter.requestFocus()
        if (!granted) {
            engine.addError("Audio focus denied")
            Log.w(TAG, "requestPlay: audio focus denied")
            return
        }

        // User took ownership of the transport — clear captured focus-pause intent so a
        // later AUDIOFOCUS_GAIN does not auto-resume.
        setResumeOnFocusGain(false, "requestPlay-usb")

        if (engine.sessionActive.value) {
            // Session alive but paused — resume. Explicit user action clears any stale duck.
            engine.unduck() // TRIPWIRE-ALLOWLIST: requestPlay USB arm; after outputOwner==Heretical early-return, engine.sessionActive implies USB
            engine.resume() // TRIPWIRE-ALLOWLIST: requestPlay USB arm — same guard
            // I-SESSION-RESUME-RESYNC.
            // Re-push remembered HVC level after pause/resume. USB autosuspend may have silently
            // reset the FU while we were paused. Plain SET_CUR, no mute bracket.
            // Fires asynchronously so it does not block the resume call on the binder thread.
            serviceScope.launch { dispatchHvcResyncBody("session-resume") }
        } else if (engine.hasRecoveryBookmark) {
            // Session dead with bookmark — recover
            // CAS claim at commit — prevents double-tryRecovery if dispatcher
            // is concurrently mid-recovery. On CAS loss, drop as redundant (in-flight path
            // is the authoritative attempt; if it fails the next press lands in clean state).
            if (!recoveryInFlight.compareAndSet(false, true)) {
                // Another path is mid-recovery. Drop this press — see v8 comment in spec.
                return
            }
            awaitingFocusRecovery = false  // pre-clear (existing behavior)
            val recovered = engine.tryRecovery()
            if (!recovered) {
                // Terminal engine rejection — clear vow uniformly
                setVow(false, cause = "requestPlay engine-rejected")
                recoveryInFlight.set(false)
                // Duck gain-state survives across recovery attempts; unduck unconditionally
                // to ensure no residual -12dB duck survives terminal rejection.
                engine.unduck() // TRIPWIRE-ALLOWLIST: requestPlay USB recovery arm (engine.hasRecoveryBookmark branch); USB-only
            } else if (engine.isDucked) {
                engine.unduck() // TRIPWIRE-ALLOWLIST: requestPlay USB recovery arm (success path); USB-only
                // recoveryInFlight cleared by callback on success
            }
        } else if (engine.currentDevice != null && !engine.hasDacConnected) {
            // Transient gate — device known, scan in progress.
            // Set the held-vow flag so the dispatcher fires when profiles arrive.
            setVow(true)
            Log.i(TAG, "Kept Vow: press held — scan in progress (device=${engine.currentDevice?.productName})")
        } else {
            // No session, no bookmark, no transient gate — nothing to play
            Log.i(TAG, "requestPlay: no session or bookmark to recover")
        }
    }


    /**
     * Pause from any entry point (UI, notification, MediaSession, ViewModel).
     *
     * Public so [PlaybackViewModel] can route pause() through the service fork
     * instead of calling engine directly.
     */
    fun requestPause() {
        // Guard the request* common sink (same rationale
        // as requestPlay above — MediaSession onPause :1898 bypasses onStartCommand).
        if (!fullyInitialized) {
            Log.w(TAG, "requestPause: service not fully initialized, ignoring")
            return
        }
        // Polymorphic dispatch — collapses the heretical/USB fork.
        activePipeline.value.pause()
        Log.d(TAG, "requestPause: pause dispatched (polymorphic, owner=$outputOwner)")
        // User took ownership of the transport — clear the captured focus-pause intent so a
        // later AUDIOFOCUS_GAIN does not auto-resume.
        setResumeOnFocusGain(false, "requestPause")
        // Duck gain-state survives a user pause: if we were ducked when the user paused,
        // onFocusRegained will unduck unconditionally (idempotent) before deciding on resume.
        // duck()/unduck() live in GainController; resumeOnFocusGain is orthogonal to that state.
    }

    /**
     * Skip to the next track from any entry point.
     *
     * Under HERETICAL: stops the active session, advances the shared [QueueManager],
     * and starts the new current track. [PlaybackCoordinator] is never reached.
     * Under USB: delegates to [engine.skipNext].
     *
      * Public so [PlaybackViewModel] can route skipNext() through the service fork.
     */
    fun requestSkipNext() {
        // Guard the request* common sink (same rationale
        // as requestPlay above — MediaSession onSkipNext :1900 bypasses onStartCommand).
        if (!fullyInitialized) {
            Log.w(TAG, "requestSkipNext: service not fully initialized, ignoring")
            return
        }
        // Polymorphic dispatch — collapses the heretical/USB fork.
        // next() is suspend; launch on serviceScope.
        // Heretical: stop + queueSource.advance() + play() (all within HereticalPipeline.next()).
        // Engine: engine.skipNext() (non-suspend; wrapped in suspend no-op).
        serviceScope.launch {
            activePipeline.value.next()
            Log.d(TAG, "requestSkipNext: next dispatched (polymorphic, owner=$outputOwner)")
        }
    }

    /**
     * Skip to the previous track from any entry point.
     *
     * Under HERETICAL: stops the active session, retreats the shared [QueueManager],
     * and starts the new current track. [PlaybackCoordinator] is never reached.
     * Under USB: delegates to [engine.skipPrevious].
     *
      * Public so [PlaybackViewModel] can route skipPrevious() through the service fork.
     */
    fun requestSkipPrevious() {
        // Guard the request* common sink (same rationale
        // as requestPlay above — MediaSession onSkipPrevious :1901 bypasses onStartCommand).
        if (!fullyInitialized) {
            Log.w(TAG, "requestSkipPrevious: service not fully initialized, ignoring")
            return
        }
        // Polymorphic dispatch — collapses the heretical/USB fork.
        // previous() is suspend; launch on serviceScope.
        serviceScope.launch {
            activePipeline.value.previous()
            Log.d(TAG, "requestSkipPrevious: previous dispatched (polymorphic, owner=$outputOwner)")
        }
    }

    /**
     * Seek to [framePosition] in the active session (frame-precise).
     *
     * Under HERETICAL: forwards to [HereticalPipeline.seekTo], which seeks by
     * stopping and restarting the session; the USB engine takes no part in the seek.
     * Under USB: delegates to [engine.seekTo].
     *
      * Public so [PlaybackViewModel] can route seekTo() through the service fork.
     *
     * @param framePosition Frame offset from track start at the output sample rate.
     */
    fun requestSeekToFrame(framePosition: Long) {
        // Polymorphic dispatch — collapses the heretical/USB fork.
        // seekTo() is suspend; launch on serviceScope.
        serviceScope.launch {
            activePipeline.value.seekTo(framePosition)
            Log.d(TAG, "requestSeekToFrame: seekTo(frame=$framePosition) dispatched (polymorphic, owner=$outputOwner)")
        }
    }

    /**
     * Seek from any entry point (MediaSession / notification / seekToMs). Converts ms → frames
     * at the Android edge (§I.6). Under HERETICAL, uses the ACTUAL probed session sample rate
     * from [HereticalPipeline.currentSessionSampleRateHz]. Delegates to
     * [HereticalPipeline.seekTo] under HERETICAL, [engine.seekTo] under USB.
     *
     * Elevated from private to package-visible so [PlaybackViewModel.seekToMs] can route
     * through this fork without duplicating the ms→frame conversion.
     *
     * @param posMs Seek target in milliseconds from track start.
     */
    fun requestSeekTo(posMs: Long) {
        // Guard the request* common sink (same rationale
        // as requestPlay above — MediaSession onSeekTo :1902 bypasses onStartCommand).
        if (!fullyInitialized) {
            Log.w(TAG, "requestSeekTo: service not fully initialized, ignoring")
            return
        }
        // Polymorphic dispatch — collapses the heretical/USB fork.
        // ms → frame conversion uses activePipeline.value.currentSessionSampleRateHz
        // which is correctly implemented on both adapters (HereticalPipeline → probed rate;
        // EnginePlaybackController → engine.currentSampleRateHz).
        val sampleRate = activePipeline.value.currentSessionSampleRateHz
            ?: if (outputOwner == OutputOwner.Heretical) HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ
               else return  // USB: no session → seek is a no-op (preserves prior USB arm guard)
        val framePosition = posMs * sampleRate / 1000L
        serviceScope.launch {
            activePipeline.value.seekTo(framePosition)
            Log.d(TAG, "requestSeekTo: posMs=$posMs sampleRate=$sampleRate → frame=$framePosition (polymorphic, owner=$outputOwner)")
        }
    }

    /**
     * Rebuild the heretical session at the current position to apply a DSP processor
     * config change (EQ / crossfeed / auditory-comp / convolver).
     *
     * Called by [PlaybackViewModel] (via the debounced [notifyHereticalDspConfigChanged]
     * path) when outputOwner == Heretical and any built-once DSP processor config changes
     * mid-track. No-op when [outputOwner] != [OutputOwner.Heretical].
     *
     * The call is forwarded to [HereticalPipeline.rebuildForConfigChange] which serializes
     * via [HereticalLifecycleManager.sessionMutex] — the same lock used by seekTo/stop/skip.
     * No deadlock with [skipMutex] (see [HereticalPipeline.rebuildForConfigChange] KDoc).
     */
    fun requestHereticalRebuildForDspChange() {
        if (outputOwner != OutputOwner.Heretical) {
            Log.d(TAG, "requestHereticalRebuildForDspChange: owner=$outputOwner — no-op")
            return
        }
        serviceScope.launch {
            Log.d(TAG, "requestHereticalRebuildForDspChange: rebuilding session for DSP config change")
            hereticalPipeline.rebuildForConfigChange()
        }
    }

    /**
     * Push the current gain state to the active heretical session.
     *
     * Called by [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel] when any
     * gain-control setter fires (digital volume level, channel balance, ReplayGain enable/mode)
     * and [outputOwner == Heretical]. Forwards to [HereticalPipeline.refreshGain], which builds
     * a fresh [com.voxmachinaaudio.player.heretical.session.GainState] from the live gain
     * lambdas and delivers it to [HereticalLifecycleManager.refreshGain].
     *
     * **On the float-arm / inactive-RG path:** the gain push is a lock-free
     * [java.util.concurrent.atomic.AtomicReference] swap and does NOT trigger a session rebuild.
     *
     * **On the passthrough→float upgrade path :** when the
     * active session is a PENITENT integer-passthrough session (`PenitentGranted`, `transformation
     * == null`) AND ReplayGain is active (`freshRg.active == true`), [HereticalPipeline.refreshGain]
     * suppresses the lock-free push and instead launches a debounced (~250 ms) session rebuild
     * internally via its service scope — the only arm where a gain stage is wired. On this path
     * the call IS indirectly a session rebuild trigger.
     *
     * **On the float→passthrough restore path :** symmetrically, when the
     * active session is on the float arm SOLELY because ReplayGain blocked passthrough at COMMIT
     * (`liveSnap.passthroughBlockedByGainOnly == true`) AND RG is now inactive
     * (`freshRg.active == false`), [HereticalPipeline.refreshGain] launches a debounced
     * restore-rebuild that re-runs SELECTING + COMMIT with RG inactive, confirms passthrough, and
     * returns the session to the integer-passthrough arm — reinstating the passthrough badge (no
     * resample/repack/DSP — conform disclosed separately). The rebuild is suppressed when the
     * float arm is required for structural reasons (resampling,
     * DSP, mono, format mismatch) regardless of RG state.
     *
     * Both paths share the same debounced rebuild infrastructure inside
     * [HereticalPipeline.refreshGain] — a single 250 ms settle window collapses rapid on/off
     * toggles to the last stable state.
     *
     * Non-suspend. No-op when [outputOwner] != [OutputOwner.Heretical].
     */
    fun requestHereticalGainRefresh() {
        if (outputOwner != OutputOwner.Heretical) {
            Log.d(TAG, "requestHereticalGainRefresh: owner=$outputOwner — no-op")
            return
        }
        hereticalPipeline.refreshGain() // See KDoc — may trigger rebuild on passthrough+RG-active path
    }

    /**
      * NormalizationSource-aware heretical gain computation. The result follows
      * [cachedNormalizationSource] (a selector-blind `computeRg` that read only `cachedRgEnabled`/`cachedRgMode` + the track's
      * decoded tag floats would keep applying ReplayGain under LOUDNESS, or nothing at all).
     *
     * **Thin wrapper over [com.voxmachinaaudio.player.data.loudness.HereticalGainResolver.resolve]**
     * (see that object's KDoc for the full dispatch
     * rationale and why the decision logic is extracted as a side-effect-free,
     * independently-testable core rather than inlined here: `PlaybackService` cannot be
     * constructed in a plain-JVM unit test, per
     * [com.voxmachinaaudio.player.service.PlaybackServiceRgLambdaWiringTest]'s own
     * documented infeasibility). This method's only remaining responsibility is
     * supplying LIVE state to that side-effect-free function: resolving
     * [hereticalQueueSourceRef]'s current-track songId, triggering
     * [refreshHereticalLoudnessSelectionIfStale] (the one side effect this seam
     * performs — an async cache-warm, never inline I/O), and reading the `@Volatile`
     * mirrors.
     *
     * A stale/cold cache or a `null` songId (no library-backed track — e.g. a SAF/
     * file-picker source with no MediaStore row) both resolve to `measuredLufs = null` —
     * [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select] itself then
     * falls through to tag-bootstrap/SafeDuck using this call's own decoded tag floats,
     * never a silent unity default masquerading as "measured."
     *
      * **PENITENT leveling breach — INV-10.** LOUDNESS is EXCLUDED from the PENITENT policy: the
      * LOUDNESS selector applies to the non-PENITENT roads only.
     * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.createForPenitent]'s
     * `commitRg = computeRg(...)` call feeds `commitRg.active` directly into the two-phase
     * commit's passthrough-vs-transform decision; an untagged/unmeasured track under
     * [NormalizationSource.LOUDNESS] always resolves to a nonzero SafeDuck gain (the
     * cascade's guaranteed floor — see [com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.SafeDuck]),
     * which would make `active` unconditionally true and permanently disconfirm integer
     * passthrough on a policy the selector does not cover. This method reads
     * [selectedPolicy] (the SAME cached [FidelityPolicy] `StateFlow` already wired to
     * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory]'s own
     * `getPolicy` lambda — no new derivation) and, under PENITENT, overrides the
     * normalization source passed to [com.voxmachinaaudio.player.data.loudness.HereticalGainResolver.resolve]
     * to [NormalizationSource.REPLAYGAIN] regardless of [cachedNormalizationSource] —
      * reproducing PENITENT's RG-only behavior exactly
      * (`cachedRgEnabled`/`cachedRgMode` gate active/inactive). `heretical/` itself is
      * untouched — only this call site's own argument selection changes.
     */
    private fun computeHereticalGain(
        trackGainDb: Float,
        trackPeak: Float,
        albumGainDb: Float,
        albumPeak: Float,
        isOpus: Boolean,
        creditDb: Float = 0f,
        snapshotMeasured: com.voxmachinaaudio.player.heretical.session.HereticalMeasuredLoudness? = null,
    ): RgComputed {
        // INV-10: LOUDNESS
        // is EXCLUDED from the PENITENT policy. Under PENITENT, `HereticalSessionFactory
        // .createForPenitent`'s own `commitRg = computeRg(...)` call feeds
        // `commitRg.active` into the passthrough-vs-transform decision — an unconditional
        // SafeDuck floor from the LOUDNESS arm (an unmeasured/untagged track under
        // NormalizationSource.LOUDNESS always resolves to a nonzero gain; see
        // HereticalGainResolver.resolve's LOUDNESS branch) would permanently disconfirm
        // integer passthrough on a policy the LOUDNESS selector does not cover.
        // Forcing REPLAYGAIN here — never NONE, never LOUDNESS — reproduces PENITENT's own
        // RG-only behavior exactly: cachedRgEnabled/cachedRgMode gate RG
        // active/inactive, with zero dependency on the LOUDNESS selector Penitent was never
        // wired to respect. Reads the SAME cached policy StateFlow already wired to
        // HereticalSessionFactory's own getPolicy lambda (selectedPolicy) — no new
        // derivation. heretical/ package itself is untouched; only this call-site's
        // OWN normalizationSource argument selection changes.
        val effectiveNormalizationSource = if (selectedPolicy.value == FidelityPolicy.PENITENT) {
            com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN
        } else {
            cachedNormalizationSource
        }

        // A stamp that names its track ([snapshotMeasured]: a session whose row was read, and every next song of a running session) keys the loudness by that
        // track, never by the live queue pointer, which names another song while a skip is in flight or a next song is being written. A null songId
        // there is a track with no library row. Without one the live pointer is read.
        val songId = if (snapshotMeasured != null) snapshotMeasured.songId else hereticalQueueSourceRef.currentTrackSongId
        if (songId != null && effectiveNormalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS) {
            refreshHereticalLoudnessSelectionIfStale(songId)
        }

        // Measured value only applies if the cache is keyed to THIS songId — a stale
        // cache (still resolving a prior track, or no library songId at all) reads as
        // "no measurement," never a stale prior track's value.
        val cacheIsCurrent = songId != null && cachedHereticalLoudnessSongId == songId
        // A session whose row was read carries that row's loudness, with or without a credit
        // ([snapshotMeasured]); it is the want's input only until the cache is current for the track, so a late measurement still moves the want (T5) and a
        // refresh that lands before the cache never drops a Measured want to the tag floor. Without a row it is null and the cache alone serves.
        val measuredLufs = if (cacheIsCurrent) cachedHereticalMeasuredLufs else snapshotMeasured?.lufs
        val measuredTruePeakDbtp = if (cacheIsCurrent) cachedHereticalMeasuredTruePeakDbtp else snapshotMeasured?.truePeakDbtp

        return com.voxmachinaaudio.player.data.loudness.HereticalGainResolver.resolve(
            normalizationSource = effectiveNormalizationSource,
            trackGainDb = trackGainDb,
            trackPeak = trackPeak,
            albumGainDb = albumGainDb,
            albumPeak = albumPeak,
            isOpus = isOpus,
            rgEnabled = cachedRgEnabled,
            rgMode = cachedRgMode,
            measuredLufs = measuredLufs,
            measuredTruePeakDbtp = measuredTruePeakDbtp,
            // Under PENITENT the source is forced to REPLAYGAIN above, where a credit has no arm.
            creditDb = creditDb,
        )
    }

    /**
     * The stage's row read for ONE heretical `create`, resolved here (outside the seal) through the
     * engine's one pure resolver and handed over as heretical-owned primitives ([com.voxmachinaaudio.player.heretical.session.HereticalTemperedSnapshot]).
     * A suspend read per [songId] on `Dispatchers.IO` (it never goes through [refreshHereticalLoudnessSelectionIfStale]'s global single-flight, which drops a second
     * songId), so a rapid skip with another read in flight still reads for B. The factory bounds it with its named timeout and calls it at any slider notch,
     * never with no songId. The Tempered bit is `resolve(row, notch, policy, tiers, null)`: no rate; [com.voxmachinaaudio.player.heretical.session.HereticalTemperedSnapshot.resolveAt]
     * resolves again at the chain's true source rate, the same row and notch, and is the only resolution that feeds the credit.
     */
    private suspend fun readHereticalTemperedSnapshot(
        songId: Long,
        notch: Int,
        policy: FidelityPolicy,
    ): com.voxmachinaaudio.player.heretical.session.HereticalTemperedSnapshot? {
        // A thrown read returns null, as the engine's `temperedRowResolver` does (a row-less track is a snapshot; a failed read is not one): the factory holds a
        // snapshot for the song's later creates, so a failure must never be shaped like "not measured" and held.
        var readFailed = false
        val entity = kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                com.voxmachinaaudio.player.data.db.AppDatabase
                    .getInstance(applicationContext)
                    .loudnessMeasurementDao()
                    .findBySongId(songId)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "readHereticalTemperedSnapshot: DAO read failed for songId=$songId (${e.message})", e)
                readFailed = true
                null
            }
        }
        if (readFailed) return null
        val row = entity?.let { com.voxmachinaaudio.player.data.loudness.TemperedRow.of(it) }
        val tiers = com.voxmachinaaudio.player.engine.tempered.TemperedPublisher.TIERS
        val bit = com.voxmachinaaudio.player.data.loudness.TemperedResolution.resolve(row, notch, policy, tiers, null)
        val tempered = bit is com.voxmachinaaudio.player.data.loudness.TemperedResolution.Tempered
        return com.voxmachinaaudio.player.heretical.session.HereticalTemperedSnapshot(
            tempered = tempered,
            identityReason = (bit as? com.voxmachinaaudio.player.data.loudness.TemperedResolution.Identity)?.reason?.name,
            measured = entity?.let { com.voxmachinaaudio.player.heretical.session.HereticalMeasuredLoudness(it.integratedLufs, it.truePeakDbtp, songId) },
            resolveAt = { sessionRateHz ->
                val resolved = com.voxmachinaaudio.player.data.loudness.TemperedResolution.resolve(row, notch, policy, tiers, sessionRateHz)
                    as? com.voxmachinaaudio.player.data.loudness.TemperedResolution.Tempered
                resolved?.let {
                    com.voxmachinaaudio.player.heretical.session.HereticalTemperedLevel(
                        resolution = com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution(
                            shelfGain = it.shelfGain,
                            headroomLinear = it.headroomLinear,
                            sigma = it.sigma,
                            shapingGain = it.shapingGain,
                            synthesisCornerHz = it.synthesisCornerHz,
                            upperGain = it.upperGain,
                        ),
                        creditDb = com.voxmachinaaudio.player.engine.tempered.temperedCreditDb(it),
                        netLevelDb = it.netLevelDb,
                        liftDb = it.liftDb,
                        reachesTarget = it.reachesTarget,
                        upperLiftDb = com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(it.upperGain),
                    )
                }
            },
        )
    }

    /**
     * Async single-flight refresh for [cachedHereticalMeasuredLufs] /
     * [cachedHereticalMeasuredTruePeakDbtp]. Fires a
     * [Dispatchers.IO] DAO read when [songId] does not match
     * [cachedHereticalLoudnessSongId] (a track advance under LOUDNESS). Fire-and-forget:
     * [computeHereticalGain]'s caller never awaits this — the current call falls through to
     * the tag-bootstrap/SafeDuck floor (INV-18) and self-heals on the NEXT `computeRg`
     * invocation once this lands, mirroring
     * [com.voxmachinaaudio.player.engine.PlaybackEngine.prefetchAndSeedLoudnessGain]'s own
     * "a slow DAO read never blocks; the floor holds" posture.
     *
     * [hereticalLoudnessRefreshInFlight] is a GLOBAL (not per-songId) single-flight guard —
     * only ONE refresh may be in flight at a time across ALL songIds, not one-per-songId.
     * A rapid burst of `computeRg` calls for the SAME songId — e.g. several gain-refresh
     * ticks in quick succession — is the guard's intended target (must not pile up
     * duplicate DAO reads for one track). The consequence of the coarser global scope: if a
     * refresh for a DIFFERENT track is already in flight when this call arrives for THIS
     * songId, this call is silently dropped (no refresh queued, no retry scheduled) — but
     * this is never a correctness gap, only a latency one: [computeHereticalGain]'s own
     * `cacheIsCurrent` check (guarding [cachedHereticalMeasuredLufs]/[cachedHereticalMeasuredTruePeakDbtp]
     * against [cachedHereticalLoudnessSongId]) already prevents ANY wrong-track value from
     * ever applying — a dropped refresh simply means this track's tag-bootstrap/SafeDuck
     * floor holds one gain-refresh tick longer than it otherwise would, self-healing on the
     * NEXT `computeRg` call (which re-attempts this same stale check).
     */
    private fun refreshHereticalLoudnessSelectionIfStale(songId: Long) {
        if (cachedHereticalLoudnessSongId == songId) return
        if (!hereticalLoudnessRefreshInFlight.compareAndSet(false, true)) return
        serviceScope.launch(Dispatchers.IO) {
            try {
                val stored = try {
                    com.voxmachinaaudio.player.data.db.AppDatabase
                        .getInstance(applicationContext)
                        .loudnessMeasurementDao()
                        .findBySongId(songId)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w(TAG, "refreshHereticalLoudnessSelectionIfStale: DAO read failed for songId=$songId (${e.message})", e)
                    return@launch
                }
                cachedHereticalMeasuredLufs = stored?.integratedLufs
                cachedHereticalMeasuredTruePeakDbtp = stored?.truePeakDbtp
                cachedHereticalLoudnessSongId = songId
                // A landed refresh may change what the NEXT computeRg call should apply —
                // push it live immediately rather than waiting for an unrelated trigger.
                requestHereticalGainRefresh()
            } finally {
                hereticalLoudnessRefreshInFlight.set(false)
            }
        }
    }

    /**
     * FIX A: hot-swap the heretical resampler filter mode without a session rebuild.
     *
     * Accepts the engine-side [com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode]
     * (the ViewModel's native type) and maps it to the heretical copy via
     * [mapEngineResamplerFilterMode] before forwarding to [HereticalPipeline.commitResamplerFilterMode].
     *
     * The pipeline offers the new mode to the active
     * [com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource]
     * via an [java.util.concurrent.atomic.AtomicReference]. The pacing thread drains the offer
     * at the top of the next [readInterleaved] call and rebuilds the native resampler in-place.
     *
     * This is a live control path — no session stop/start, no position loss, no audible gap
     * beyond the one-chunk latency (~85 ms at 4096 frames / 48 kHz) before the drain runs.
     *
     * No-op when [outputOwner] != [OutputOwner.Heretical] or no session is active.
     */
    fun commitHereticalResamplerFilterMode(
        mode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
    ): com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason? {
        if (outputOwner != OutputOwner.Heretical) {
            Log.d(TAG, "commitHereticalResamplerFilterMode: owner=$outputOwner — no-op")
            return null
        }
        // Returns the typed refusal (memory ceiling) when the offer was refused and the current mode kept.
        return hereticalPipeline.commitResamplerFilterMode(mapEngineResamplerFilterMode(mode))
    }

    /** True while an accepted heretical filter-mode offer has not yet drained. */
    fun hereticalResamplerOfferPending(): Boolean =
        outputOwner == OutputOwner.Heretical && hereticalPipeline.resamplerOfferPending()

    /** The heretical lane's last resampler-mode refusal record (see [HereticalPipeline.resamplerRefusal]). */
    fun hereticalResamplerRefusal(): com.voxmachinaaudio.player.common.ResamplerRefusalRecord? =
        hereticalPipeline.resamplerRefusal.value

    /** The heretical lane's clip counts (G-CLIP), or null when that lane does not own the output. */
    fun hereticalClipCounts(): com.voxmachinaaudio.player.common.SessionClipCounts? =
        if (outputOwner == OutputOwner.Heretical) hereticalPipeline.clipCounts() else null

    /**
     * The filter mode that RUNS on the heretical lane, engine-typed, or null when no heretical session holds a
     * resampler. The ViewModel re-aligns the selected mode to this after a refused offer.
     */
    fun hereticalRunningResamplerFilterMode(): com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode? {
        if (outputOwner != OutputOwner.Heretical) return null
        return hereticalPipeline.runningResamplerFilterMode()?.let(::mapHereticalResamplerFilterMode)
    }


    private fun handleFocusAction(rawAction: AudioFocusAction) {
        // Trigger B: AUDIOFOCUS_GAIN while awaiting session-failure recovery.
        // awaitingFocusRecovery is armed ONLY on non-user-initiated session death
        // (engine.onSessionEnded userInitiated=false, line ~2217) — NOT on focus loss.
        // So permanent-loss GAIN flows through the normal resumeOnFocusGain path below.
        if (rawAction == AudioFocusAction.PLAY && awaitingFocusRecovery) {
            Log.i(TAG, "Trigger B: AUDIOFOCUS_GAIN with recovery bookmark — attempting recovery")
            if (!engine.hasRecoveryBookmark) {
                // Bookmark was already consumed (e.g., by Trigger A) — clean up
                awaitingFocusRecovery = false
                // Reset resumeOnFocusGain before Trigger B exits, so a
                // subsequent requestFocus-induced GAIN does not double-resume.
                setResumeOnFocusGain(false, "triggerB-no-bookmark-sync")
                audioFocusAdapter.abandonFocus()
                return
            }
            serviceScope.launch {
                // Tracks whether this coroutine successfully claimed the CAS.
                // The catch block must only release recoveryInFlight if WE claimed it.
                // Three throw cases:
                //   (a) pre-CAS throw (e.g. CancellationException in stateStore.autoPlayOnConnect.first()):
                //       casClaimed == false → no release; we never owned the flag.
                //   (b) post-CAS throw before tryRecovery returns: casClaimed == true → release (we own it).
                //   (c) throw inside tryRecovery: casClaimed == true → release (we own it).
                var casClaimed = false
                try {
                    val autoPlay = stateStore.autoPlayOnConnect.first()
                    if (!autoPlay) {
                        Log.i(TAG, "Trigger B: AUDIOFOCUS_GAIN, autoplay OFF — bookmark preserved")
                        // Reset resumeOnFocusGain on the autoPlay==false
                        // early-return so stale intent cannot drive a spurious resume on a later
                        // requestFocus-induced GAIN. Every other Trigger B exit resets this flag.
                        setResumeOnFocusGain(false, "triggerB-autoplay-off")
                        return@launch  // gate-not-met — no CAS claim, vow stays held
                    }
                    // Existing bookmark-already-consumed guard
                    if (!engine.hasRecoveryBookmark) {
                        awaitingFocusRecovery = false
                        // Reset before Trigger B coroutine exits early
                        setResumeOnFocusGain(false, "triggerB-no-bookmark-async")
                        audioFocusAdapter.abandonFocus()
                        return@launch
                    }
                    // CAS claim AT COMMIT — after all pre-call gate-not-met guards
                    if (!recoveryInFlight.compareAndSet(false, true)) return@launch
                    casClaimed = true  // we own recoveryInFlight from this point forward
                    awaitingFocusRecovery = false  // pre-clear (one-shot, mirrors original)
                    Log.i(TAG, "Trigger B: AUDIOFOCUS_GAIN, autoplay ON — recovering")
                    val recovered = engine.tryRecovery()
                    if (recovered) {
                        // Trigger B = AUDIOFOCUS_GAIN: focus is back. Unduck if currently ducked
                        // so onSessionActiveChanged doesn't find duck gain-state and re-duck a
                        // session that no longer needs to be ducked (no further GAIN will arrive).
                        if (engine.isDucked) {
                            engine.unduck() // TRIPWIRE-ALLOWLIST: Trigger B USB recovery; awaitingFocusRecovery implies USB pipeline
                        }
                        // Clear resumeOnFocusGain before Trigger B returns
                        // so a subsequent requestFocus-induced GAIN does not double-resume.
                        setResumeOnFocusGain(false, "triggerB-recovered")
                        // recoveryInFlight + vow cleared by onSessionActiveChanged rising edge
                        // casClaimed = false → delegating to callback; coroutine no longer owns the flag
                        casClaimed = false
                    } else {
                        // v7: terminal engine rejection — clear vow uniformly (symmetric)
                        setVow(false, cause = "Trigger B engine-rejected")
                        recoveryInFlight.set(false)
                        casClaimed = false  // released — suppress duplicate release in catch
                        setResumeOnFocusGain(false, "triggerB-engine-rejected")
                        audioFocusAdapter.abandonFocus()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Trigger B recovery failed", e)
                    // Release only if this coroutine owns the CAS claim (casClaimed == true).
                    // A pre-CAS throw (e.g. CancellationException from stateStore.autoPlayOnConnect.first())
                    // leaves casClaimed == false — we must NOT zero the flag, as we never set it and
                    // doing so would clobber a concurrent winner's legitimate claim.
                    if (casClaimed) {
                        recoveryInFlight.set(false)
                    }
                    awaitingFocusRecovery = false
                    setResumeOnFocusGain(false, "triggerB-exception")
                    audioFocusAdapter.abandonFocus()
                }
            }
            return
        }

        // ---- Main focus dispatch ----
        //
        // GATE PLACEMENT (critical invariant):
        //   - PAUSE_FOR_CALL (non-duckable transient) and PAUSE (permanent) are OWNER-AGNOSTIC.
        //     They must NOT be inside any outputOwner == Usb gate. On the wayward path, Android
        //     does NOT auto-pause for LOSS_TRANSIENT; our handler must issue the pause explicitly.
        //   - Only the duckable-transient policy/DVC lookup (DUCK action below) is gated on Usb.
        //
        // Fidelity-critical invariant: duckGainDb is added unconditionally in
        // computeLinearGain (not gated by dvcActive). Routing DUCK under BIT_PERFECT+no-DVC,
        // or under the creed MODULATED_DSD (refusesSoftwareVolume(), whatever the DVC state),
        // puts −12 dB on the bitstream and breaks the posture. The IGNORE path is the load-
        // bearing guard. NEVER call p.duck() under BIT_PERFECT+no-DVC or MODULATED_DSD.
        //
        // Route all focus transport verbs through activePipeline so both USB and
        // HERETICAL pipelines receive the correct action. HereticalPipeline.duck()/unduck()
        // are no-ops (Android auto-ducks USAGE_MEDIA AudioTrack); HereticalPipeline.resume()/
        // pause() reach queueWorker.
        val p = activePipeline.value

        // Transport-state snapshot is taken BEFORE any dispatch (race-free).
        // controllerState is a StateFlow; reading .value on the main thread before
        // any side-effecting dispatch is coherent and avoids async-propagation races.
        //
        // Preparing window: treat Preparing as "intent to play" for resume-arming.
        // A focus-pause arriving while a track is mid-prepare (auto-advancing or initial load)
        // would read Preparing, causing wasPlaying=false and dropping the resume intent — the
        // focus-induced pause would then not resume after the call ends. Preparing is unambiguous
        // intent to play (the session is constructing; first audio has not yet been written;
        // no user action could have produced Preparing without play intent). Paused, Idle, and
        // Stopped are NOT treated as intent to play, matching D2 invariant.
        val wasPlaying = p.controllerState.value.let {
            it == TransportState.Playing || it == TransportState.Preparing
        }
        val isUsb = outputOwner == OutputOwner.Usb

        val decision: FocusDecisionResult = decideFocusAction(
            rawAction = rawAction,
            isUsbOwner = isUsb,
            policy = engine.currentFidelityPolicy(),
            digitalVolumeActive = engine.structuralDvcEnabled,
            wasPlaying = wasPlaying,
            currentResumeFlag = resumeOnFocusGain,
            focusPolicy = audioFocusPolicy,
        )

        // ---- Execute side effects in canonical order ----
        //
        // GATE PLACEMENT (critical invariant):
        //   - PAUSE_FOR_CALL (non-duckable transient) and PAUSE (permanent) are OWNER-AGNOSTIC.
        //     They must NOT be inside any outputOwner == Usb gate. On the wayward path, Android
        //     does NOT auto-pause for LOSS_TRANSIENT; our handler must issue the pause explicitly.
        //   - Only the duckable-transient policy/DVC lookup (DUCK action below) is gated on Usb.
        //     decideFocusAction enforces this: shouldDuck is only true when isUsbOwner AND the
        //     policy/DVC gate passes.
        //
        // Fidelity-critical invariant: duckGainDb applied unconditionally in
        // computeLinearGain. decideFocusAction sets shouldDuck=false under BIT_PERFECT+no-DVC
        // and under the creed MODULATED_DSD, which refuses software volume whatever the DVC
        // state (onFocusLostTransient returns IGNORE for both). NEVER call p.duck() under
        // BIT_PERFECT+no-DVC or MODULATED_DSD.
        //
        // Route all focus transport verbs through activePipeline so both USB and
        // HERETICAL pipelines receive the correct action. HereticalPipeline.duck()/unduck()
        // are no-ops (Android auto-ducks USAGE_MEDIA AudioTrack); HereticalPipeline.resume()/
        // pause() reach queueWorker.

        if (decision.shouldUnduck) {
            // unduck is always before pause (a prior duck must not survive a pause).
            // On GAIN: unduck is idempotent and does NOT trigger HVC resync.
            p.unduck()
        }
        if (decision.shouldPause) {
            p.pause()
            if (decision.nextResumeFlag) {
                Log.i(TAG, "$rawAction: session was playing — resumeOnFocusGain=true")
            } else {
                Log.i(TAG, "$rawAction: session already paused — no resume flag (D2)")
            }
            if (rawAction == AudioFocusAction.PAUSE) {
                // NOTE: focus is intentionally NOT abandoned here. The adapter keeps
                // the focus request alive; we rely on AUDIOFOCUS_GAIN to trigger resume.
                Log.i(TAG, "PAUSE (permanent): focus retained (§VI)")
            }
        }
        if (decision.shouldDuck) {
            p.duck()
            Log.i(TAG, "DUCK: duckable transient — native gain ducked (isUsb=$isUsb)")
        } else if (rawAction == AudioFocusAction.DUCK && !isUsb) {
            Log.d(TAG, "DUCK: duckable transient on wayward path — framework auto-ducks, no-op")
        } else if (rawAction == AudioFocusAction.DUCK && isUsb) {
            // isUsb but shouldDuck=false → IGNORE from onFocusLostTransient (the policy declines
            // the duck: BIT_PERFECT with no DVC, or a software-volume-refusing policy).
            Log.i(TAG, "IGNORE: duckable transient — the active policy declines the duck, signal sacred")
        }
        if (decision.shouldResume) {
            p.resume()
            // Call-end→resume fires HVC resync. A long focus-loss episode
            // (call, permanent loss) can let the USB bus autosuspend and NVM-reset the FU.
            // Under HERETICAL dispatchHvcResyncBody is a no-op (HVC is USB-only) — safe.
            Log.i(TAG, "GAIN: resumed (resumeOnFocusGain was true)")
        } else if (rawAction == AudioFocusAction.PLAY) {
            Log.i(TAG, "GAIN: no resume flag — session stays paused (IGNORE or user-paused)")
        }
        if (decision.fireHvcResync) {
            // Fires async on serviceScope so we do not block focus dispatch.
            serviceScope.launch { dispatchHvcResyncBody("focus-regain") }
        }

        // Write the new flag value after all side effects.
        setResumeOnFocusGain(decision.nextResumeFlag, "handleFocusAction-$rawAction")
    }


    // Bookkeeping for the async art patch. Main-thread confined: written only from
    // serviceScope (Dispatchers.Main) — the media-sync collector and the patch
    // launch both run there, so no synchronization is needed.
    private var artFetchJob: Job? = null
    private var artFetchUriInFlight: String? = null
    private var latestSyncedState: MediaSyncState? = null

    /** The art bitmap the last [publishMetadataAndNotification] shipped; a re-promotion reuses it. */
    private var lastPublishedArt: Bitmap? = null

    /**
     * The in-flight OkHttp [okhttp3.Call] behind [artFetchJob]'s
     * [fetchArtBytesOverHttp], retained so the supersede path can cancel the
     * REAL socket work. `Job.cancel()`
     * alone never interrupts the blocking `call.execute()` — rapid skips
     * against a dead art host stacked up to five live calls on the SHARED
     * description client (`maxRequestsPerHost = 5`), queuing real audio GETs
     * behind zombie art fetches. Mirrors the house `NetworkDownloadStream`
     * cancel-only teardown: `Call.cancel()` is thread-safe and unblocks the
     * executing thread immediately. `@Volatile`: written on the IO dispatcher
     * (set before execute, cleared in its `finally`), cancelled from the
     * Main-confined supersede path.
     */
    @Volatile private var artFetchCall: okhttp3.Call? = null

    /**
      * The art-auth-bearing client the notification /
      * MediaSession art fetch rides. The bare
      * [com.voxmachinaaudio.player.network.VoxNetworkModule.descriptionClient]
      * carries the guarded/redacting/SSRF stack but NOT
      * [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor], so
      * cover-art fetched for an ENROLLED (credentialed) server would go out
      * unauthenticated and the server would answer 401/absent-art, silently
      * blanking notification art for those servers. This client is built from
     * the SHARED [com.voxmachinaaudio.player.network.VoxNetworkModule.buildArtAuthenticatedClient]
     * factory — the single
     * definition of the guarded `descriptionClient` ancestry (so
     * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
     * still fires per hop) plus the registry-backed
     * [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor]
     * resolver, called identically by the in-app Coil loader
     * ([com.voxmachinaaudio.player.VoxMachinaApplication.newImageLoader]), so the two
     * art paths carry auth identically by construction rather than by duplicated
     * wiring. Built once (lazy), never per-fetch. Zero enrolled credentialed
     * servers ⇒ the resolver returns null for every authority and this client
     * is behaviourally identical to `descriptionClient` (NT-I5).
     */
    private val artAuthClient: okhttp3.OkHttpClient by lazy {
        com.voxmachinaaudio.player.network.VoxNetworkModule.buildArtAuthenticatedClient(this)
    }

    /**
     * Single sync point for all MediaSession and notification updates.
     * Called reactively from [PlaybackEngine.mediaSyncState] collection.
     *
      * **Metadata never waits for art ([MediaSyncArtSequencer] owns the rule).** Title/artist/duration reach the
     * MediaSession the moment a state emission arrives. Art already memoized
     * (or absent) ships in the same update (the single-update shape),
     * so the local path (millisecond decodes, memo hits on every later tick)
     * costs at most one extra update on a track's FIRST emission. Art not yet
     * memoized is fetched off this collector — an HTTP art URL that stalls for
     * the description client's full timeout window (~10 s) cannot hold
     * title/artist off the lockscreen, nor queue later emissions behind it
     * (this collector is a single serial consumer) — and patched in via exactly
     * one follow-up metadata+notification update when the bitmap lands,
     * suppressed if the track has moved on meanwhile ([MediaSyncArtSequencer.shouldApplyPatch]).
     * The patch never re-issues playback state — position belongs to the live
     * tick stream, and a stale re-issue would bounce the lockscreen seek bar.
     *
     * Album art: URI→Bitmap decoded on IO dispatcher, memoized by URI string +
     * freshness token ([ArtBitmapMemo]). Bitmap scaled to 512×512 max for
     * notification/lockscreen (§I.6 — Android edge).
     */
    private suspend fun syncMediaSessionAndNotification(state: MediaSyncState) {
        latestSyncedState = state
        val artUri = state.albumArtUri
        val memoized = peekMemoizedArt(artUri)

        when (MediaSyncArtSequencer.plan(artUri, memoized != null, artFetchUriInFlight)) {
            MediaSyncArtSequencer.Plan.SINGLE_UPDATE -> {
                // artUri == null still routes through loadAlbumArtIfNeeded for its
                // memo-clear side effect (null-decode retry law) and returns
                // null without I/O beyond the memo clear; a memo hit is the decoded
                // bitmap with no fetch.
                val artBitmap = if (artUri == null) loadAlbumArtIfNeeded(null) else memoized
                publishMetadataAndNotification(state, artBitmap)
            }
            MediaSyncArtSequencer.Plan.METADATA_FIRST_JOIN_PENDING -> {
                // A fetch for this SAME uri is already in flight; its landing
                // patch covers this emission too — never double-fetch.
                publishMetadataAndNotification(state, artBitmap = null)
            }
            MediaSyncArtSequencer.Plan.METADATA_FIRST_START_FETCH -> {
                publishMetadataAndNotification(state, artBitmap = null)
                val fetchUri = artUri
                    ?: return // structurally unreachable: plan() maps null artUri to SINGLE_UPDATE
                // A fetch for a DIFFERENT uri may still be in flight — the track
                // moved on; supersede it (its patch would be suppressed anyway).
                // Cancel BOTH the coroutine job AND the retained OkHttp Call:
                // Job.cancel() never interrupts a blocking execute(), so without
                // the Call cancel the superseded fetch kept its slot on the
                // shared dispatcher until the host timed out.
                artFetchJob?.cancel()
                artFetchCall?.cancel()
                artFetchUriInFlight = fetchUri
                artFetchJob = serviceScope.launch {
                    try {
                        val bitmap = loadAlbumArtIfNeeded(fetchUri)
                        val current = latestSyncedState
                        if (current != null &&
                            MediaSyncArtSequencer.shouldApplyPatch(fetchUri, current.albumArtUri, bitmap != null)
                        ) {
                            // The one extra update per track: art patched onto the
                            // CURRENT state (play/pause may have flipped during the
                            // fetch — captured `state` could show a stale icon).
                            publishMetadataAndNotification(current, bitmap)
                        }
                    } finally {
                        if (artFetchUriInFlight == fetchUri) artFetchUriInFlight = null
                    }
                }
            }
        }

        // Update MediaSession playback state (playing, position) — once per sync
        // pass; deliberately NOT part of the art patch (KDoc above).
        mediaSessionManager.updatePlaybackState(
            playing = state.isPlaying,
            positionMs = state.positionMs,
            durationMs = state.durationMs,
        )
    }

    /**
     * Cheap memo probe for [syncMediaSessionAndNotification]'s sequencing
     * decision: the freshness-token stat plus the [ArtBitmapMemo] lookup —
     * filesystem I/O at most (one `lastModified()` stat), never a decode and
     * never an HTTP fetch. Runs on IO for the same reason
     * [loadAlbumArtIfNeeded]'s own token stat does (the caller is on Main).
     */
    private suspend fun peekMemoizedArt(artUri: String?): Bitmap? {
        if (artUri == null) return null
        return withContext(Dispatchers.IO) {
            albumArtMemo.get(artUri, ArtBitmapMemo.freshnessToken(java.io.File(cacheDir, "art"), artUri))
        }
    }

    /**
     * The metadata + notification half of one sync pass — art-bearing, shared
     * verbatim by the immediate publish and the art patch so both surfaces
     * always carry the same fields. Playback state (position) is NOT published
     * here — see [syncMediaSessionAndNotification]'s KDoc.
     */
    private fun publishMetadataAndNotification(state: MediaSyncState, artBitmap: Bitmap?) {
        lastPublishedArt = artBitmap
        // Update MediaSession metadata (title, artist, art, duration)
        mediaSessionManager.updateMetadata(
            title = state.title,
            artist = state.artist,
            albumArt = artBitmap,
            durationMs = state.durationMs,
        )

        // Update notification (only if session is active — idle notification is separate).
        // FIX D-2: under HERETICAL the engine session is never active; gate on outputOwner
        // so the notification rebuilds with heretical metadata when the heretical session
        // is live (outputOwner == Heretical and controllerState is Playing/Paused).
        // Use hereticalPipeline.hereticalState (HereticalControllerState-typed) since
        // controllerState is now the PlaybackController interface property typed as TransportState.
        val hereticalActive = outputOwner == OutputOwner.Heretical &&
            (hereticalPipeline.hereticalState.value == HereticalControllerState.Playing ||
             hereticalPipeline.hereticalState.value == HereticalControllerState.Paused)
        // Widget liveness rides the SAME both-roads predicate as the notification gate.
        // Owned here (not in any road-specific writer) for hermeticity: a bare Boolean crosses
        // the widget boundary; the widget never sees HereticalDiagnosticsSnapshot or HereticalPosture.
        val sessionLive = engine.sessionActive.value || hereticalActive
        lesserWitnessController.onLivenessChanged(sessionLive)
        if (sessionLive) {
            val title = state.title ?: "Vox Machina"
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(
                NOTIFICATION_ID,
                buildMediaNotification(
                    playing = state.isPlaying,
                    title = title,
                    artist = state.artist,
                    albumArt = artBitmap,
                ),
            )
        }
    }

    /**
     * Load album art bitmap, cached by URI/path string.
     * Handles content:// URIs, bare file paths (cache directory art), and http(s)://
     * URLs (network art — fetched exactly once per load via [fetchArtBytesOverHttp];
     * both decode passes share the single buffered byte array).
     * Decoded on IO dispatcher to avoid blocking main thread.
     * Scaled to 512×512 max — sufficient for lockscreen/notification.
     *
     * The memo key is the URI string PLUS a local
     * art-file freshness token ([ArtBitmapMemo.freshnessToken]) so an art-cache heal that
     * rewrites `cacheDir/art/{id}.jpg` in place (same path, new mtime) invalidates the
     * cache and forces a re-decode on the next tick this function runs. content:// URIs
      * (MediaStore-only rows) have no local mtime to read and key on the URI string only,
      * since the art file-restore heal only ever touches the local `cacheDir/art` cache file.
     *
     * The freshness-token stat (`File.lastModified()`) is filesystem I/O, so — like the
     * decode below it — it runs entirely inside the `Dispatchers.IO` block. The caller
     * ([syncMediaSessionAndNotification]) runs on `serviceScope` (`Dispatchers.Main`);
     * a stat computed before entering the IO block would be main-thread disk I/O on
     * every metadata/play-state tick, which this function's own KDoc ("Decoded on IO
     * dispatcher to avoid blocking main thread") forbids.
     */
    private suspend fun loadAlbumArtIfNeeded(artUri: String?): Bitmap? {
        if (artUri == null) {
            albumArtMemo.clear()
            return null
        }

        return withContext(Dispatchers.IO) {
            val freshnessToken = ArtBitmapMemo.freshnessToken(java.io.File(cacheDir, "art"), artUri)
            val memoHit = albumArtMemo.get(artUri, freshnessToken)
            if (memoHit != null) return@withContext memoHit

            val bitmap = try {
                val isFilePath = artUri.startsWith("/")
                val isHttp = artUri.startsWith("http://") || artUri.startsWith("https://")

                // HTTP art: fetch the body bytes exactly ONCE ([fetchArtBytesOverHttp]),
                // then wrap the same ByteArray in a fresh ByteArrayInputStream per decode
                // pass — one GET total for the two-pass decode. File/content art keeps
                // its cheap per-pass local reopen via [openArtStream].
                val httpArtBytes: ByteArray? = if (isHttp) fetchArtBytesOverHttp(artUri) else null
                fun openDecodeStream(): java.io.InputStream? = if (isHttp) {
                    httpArtBytes?.let { java.io.ByteArrayInputStream(it) }
                } else {
                    openArtStream(artUri, isFilePath)
                }

                val boundsOptions = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                openDecodeStream()?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, boundsOptions)
                }

                // Calculate sample size for 512×512 max
                val maxDim = maxOf(boundsOptions.outWidth, boundsOptions.outHeight)
                val sampleSize = if (maxDim > 512) maxDim / 512 else 1

                val decodeOptions = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                }
                openDecodeStream()?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOptions)
                }
            } catch (e: Exception) {
                // Cancellation is cooperative-coroutine machinery, not an art
                // failure — swallowing it here would break structured
                // cancellation of the enclosing scope. Rethrow, log the rest.
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                Log.w(TAG, "Album art load failed: $artUri", e)
                null
            }

            // Cache the URI only when the bitmap was successfully decoded. A null decode
            // (stream opened but BitmapFactory returned null — corrupt file, unsupported
            // format, or transient I/O) must NOT be cached: caching the URI against a null
            // bitmap would permanently suppress retries on the next state update, so art
            // would never recover. Leave the memo unchanged on null so the next call
            // retries. Only advance the cache on a non-null result.
            if (bitmap != null) {
                albumArtMemo.store(artUri, freshnessToken, bitmap)
            }
            bitmap
        }
    }

    /**
     * Open an input stream for LOCAL album art — file path or content URI.
     *
     * **Two branches:**
     * 1. **File path** (`isFilePath == true`): direct [java.io.File] open.
     * 2. **Content URI**: existing [android.content.ContentResolver] path.
     *
     * Each call opens a fresh stream, so [loadAlbumArtIfNeeded] simply re-invokes
     * this per decode pass — local reopen is cheap. HTTP(S) art does NOT route
     * through here: [loadAlbumArtIfNeeded] fetches the bytes once via
     * [fetchArtBytesOverHttp] and wraps the shared array per pass (a second call
     * here would have meant a second GET over the wire).
     *
     * Returns `null` on any failure (file missing, malformed URI). The caller's
     * `try/catch` in [loadAlbumArtIfNeeded] handles diagnostic logging.
     */
    private fun openArtStream(artUri: String, isFilePath: Boolean): java.io.InputStream? {
        return when {
            isFilePath -> {
                val file = java.io.File(artUri)
                if (file.exists()) file.inputStream() else null
            }
            else -> contentResolver.openInputStream(Uri.parse(artUri))
        }
    }

    /**
     * Fetch album art bytes via OkHttp, gated by the SSRF LAN-routability check.
     *
     * Issues exactly ONE GET and returns the full response body as a [ByteArray]
     * (the OkHttp [okhttp3.Response] is closed before returning). Returns `null`
     * if the URL is not LAN-routable, the request fails, or the response is non-2xx.
     *
     * Buffers the full body in memory because [loadAlbumArtIfNeeded] performs two
     * decode passes (bounds-only + sample-sized): the caller wraps this single
     * array in a fresh [java.io.ByteArrayInputStream] per pass, so the two-pass
     * decode costs one fetch over the wire. The buffering is bounded (R-1): the
     * body is read via [com.voxmachinaaudio.player.network.BoundedBody] with
     * the art ceiling — a body exceeding it is refused (absent-art null path),
     * never buffered whole on a server's say-so.
     */
    private fun fetchArtBytesOverHttp(artUri: String): ByteArray? {
        // WL-10: SSRF guard on originating art URL (defense-in-depth).
        // Primary protection is the SsrfGuardInterceptor network interceptor on
        // artAuthClient (built from the shared factory off descriptionClient
        // ancestry — inherited from httpClient — so SsrfGuardInterceptor
        // still fires per hop and covers redirect targets; see the fetch call
        // site below). This inline check is defense-in-depth.
        if (!com.voxmachinaaudio.player.network.util.EgressPolicy.isAdmitted(artUri)) {
            Log.w(TAG, "Album art URL refused (neither private-space nor enrolled): $artUri")
            return null
        }
        return try {
            // Identity encoding on every wire-axis HTTP path.
            val request = okhttp3.Request.Builder()
                .url(artUri)
                .header("Accept-Encoding", "identity")
                .build()
            // Fetch through [artAuthClient] (guarded
            // descriptionClient ancestry + NetworkArtAuthInterceptor), not the
            // bare descriptionClient — enrolled-server cover art must carry
            // auth exactly as the in-app Coil art path does.
            val call = artAuthClient
                .newCall(request)
            // Retain BEFORE execute so the supersede path can cancel the real
            // socket work mid-flight (see [artFetchCall]'s KDoc — Job.cancel()
            // alone never interrupts the blocking execute below).
            artFetchCall = call
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.w(TAG, "Album art HTTP ${response.code}: $artUri")
                        return null
                    }
                    // R-1: bounded read — a breach throws the typed ceiling
                    // IOException, which the enclosing catch maps to the existing
                    // absent-art null path.
                    response.body?.let {
                        com.voxmachinaaudio.player.network.BoundedBody.readBytes(
                            it,
                            com.voxmachinaaudio.player.network.BoundedBody.ART_BODY_CEILING_BYTES,
                        )
                    }
                }
            } finally {
                // Identity-guarded clear: a NEWER fetch may already have
                // retained ITS call by the time this superseded one unwinds.
                if (artFetchCall === call) artFetchCall = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Album art fetch failed: $artUri", e)
            null
        }
    }


    private fun buildMediaNotification(
        playing: Boolean,
        title: String,
        artist: String? = null,
        albumArt: Bitmap? = null,
    ): Notification {
        val outputLabel = if (outputOwner == OutputOwner.Heretical) {
            // Name the witnessed heretical route via the canonical label
            // (the same string the widget badge renders), never the engine's stale "Idle".
            hereticalNotificationLabel(hereticalPipeline.currentOutputRoute)
        } else {
            // Engine path — unchanged.
            when (engine.playbackDiagnostics.value.outputPath) {
                OutputPathState.USB_DAC -> "USB DAC"
                OutputPathState.IDLE -> "Idle"
                else -> "Audio"
            }
        }
        val contentText = if (playing) {
            if (artist != null) "$artist · $outputLabel" else "Playing · $outputLabel"
        } else {
            "Paused"
        }

        val playAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_play, "Play",
            buildServiceIntent(ACTION_PLAY),
        ).build()

        val pauseAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_pause, "Pause",
            buildServiceIntent(ACTION_PAUSE),
        ).build()

        val skipAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_next, "Next",
            buildServiceIntent(ACTION_SKIP_NEXT),
        ).build()

        val previousAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_previous, "Previous",
            buildServiceIntent(ACTION_SKIP_PREV),
        ).build()

        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.voxmachinaaudio.player.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(contentIntent)
            .setSmallIcon(R.drawable.ic_notification)
            .apply { if (albumArt != null) setLargeIcon(albumArt) }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(previousAction)
            .addAction(if (playing) pauseAction else playAction)
            .addAction(skipAction)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSessionManager.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun buildServiceIntent(action: String): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).apply {
            this.action = action
        }
        // getForegroundService() grants the foreground-start exemption when this
        // PendingIntent fires (e.g. notification action tap after process death),
        // preventing ForegroundServiceStartNotAllowedException on API 31+.
        return PendingIntent.getForegroundService(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildIdleNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.voxmachinaaudio.player.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Vox Machina")
            .setContentText("Ready")
            .setContentIntent(contentIntent)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(false)
            .setSilent(true)
            .build()
    }

    private fun createNotificationChannel() {
        // Importance LOW: visible in shade, no sound, no vibration, no heads-up popup.
        // IMPORTANCE_DEFAULT would opt into the channel-default
        // notification sound, which SystemUI then routes through AudioFlinger as a
        // STREAM_NOTIFICATION stream. On USB headsets (witnessed on ATH-M50xSTS-USB)
        // the AudioFlinger USB HAL claim that sound triggered reset the kernel-side
        // ISO endpoint state mid-stream, producing a phantom-completion skip on
        // every first-track-after-attach. Foreground media-playback notifications
        // are a transport surface, not a user alert; LOW is the lawful importance.
        val channel = NotificationChannel(
            CHANNEL_ID,
            "USB Audio Playback",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Active USB audio streaming session"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }


    /**
     * Sole mutator of the held-vow lifecycle. Routes [pendingPlayIntent] write,
     * [engine.setVowHeld] paired write, generation bump, and TTL launch through a
     * single function so every call site is structurally correct. Direct writes to
     * [pendingPlayIntent] outside this function are forbidden.
     *
     * On `held = true`: CAS prevents two concurrent callers from both launching TTL
     * coroutines. Only the first caller wins; the second logs at DEBUG and returns.
     * On `held = false`: generation is bumped before the flag is cleared, invalidating
     * any in-flight TTL coroutine from a prior vow.
     */
    private fun setVow(held: Boolean, cause: String? = null) {
        if (held) {
            // Internal CAS: prevents two concurrent setVow(true) callers (who both passed
            // the debounce check) from each launching a TTL coroutine.
            if (!pendingPlayIntent.compareAndSet(false, true)) {
                Log.d(TAG, "Kept Vow: setVow(true) lost CAS — vow already held")
                return
            }
            val myGen = pendingPlayIntentGeneration.incrementAndGet()
            engine.setVowHeld(true)
            Log.i(TAG, "Kept Vow: press held — awaiting scan complete (hasBookmark=${engine.hasRecoveryBookmark})")
            // TTL: bounded at 8s. Captured myGen at launch site — never inside the coroutine
            // after delay (would race the next set's increment). Launches only on unset→set.
            serviceScope.launch {
                delay(8_000)
                if (pendingPlayIntentGeneration.get() == myGen && pendingPlayIntent.get()) {
                    setVow(false, cause = "TTL")
                }
            }
        } else {
            // Clear path: bump generation FIRST to invalidate any in-flight TTL coroutine,
            // then clear flag, then notify engine. Order is load-bearing.
            pendingPlayIntentGeneration.incrementAndGet()
            pendingPlayIntent.set(false)
            engine.setVowHeld(false)
            if (cause != null) Log.i(TAG, "Kept Vow: cleared (cause=$cause)")
        }
    }

    /**
     * Unified dispatcher for the [profilesPresent] rising edge. Single, idempotent entry
     * point — both Trigger C (recovery) and held-vow consumption route through here.
     *
     * Priority ladder (each step short-circuits if it acts):
     * - Step 1a: session already live → no-op.
     * - Step 1b: atomic CAS claim of [recoveryInFlight] → if already claimed, another path
     *   is mid-recovery; return without invoking engine.
     * - Step 2: bookmark present AND (autoplay OR vow) → [engine.tryRecovery].
     * - Step 3: bookmark present, autoplay OFF, no vow → preserve bookmark (Trigger C).
     * - Step 4: vow OR autoplay, no bookmark → [engine.tryAutoPlay].
     * - Step 5: nothing to do → release claim.
     */
    private suspend fun dispatchOnProfilesReady() {
        // Per-identity HVC volume seed.
        // Structurally ordered: scan has completed (we're inside the profilesPresent
        // rising-edge collector), so engine.bcdDevice is populated from
        // currentScannerResult.bcdDevice. The seed suspends until DataStore returns,
        // and dispatchHvcFirstAttach below cannot fire before the suspend resumes
        // (I-SCAN-COMPLETES-BEFORE-SEED). Resolver returns the legacy global on the
        // null-volume / no-entry paths (I-FIRST-TIME-SEED-FROM-GLOBAL).
        val seedVid = engine.currentDevice?.vendorId
        val seedPid = engine.currentDevice?.productId
        val seedBcd = engine.bcdDevice
        if (seedVid != null && seedPid != null) {
            val entry = hvcQuirksStore.loadCapability(seedVid, seedPid, seedBcd)
            val fallback = stateStore.hvcVolumeDb.first()
            val seedDb = com.voxmachinaaudio.player.audio.hvc.HvcPersistedVolumeResolver
                .resolvePersistedHvcDb(entry, fallback)
            engine.seedHvcVolumeDb(seedDb)
            Log.i(TAG, "dispatchOnProfilesReady: per-identity seed " +
                "vid=0x${seedVid.toString(16)} pid=0x${seedPid.toString(16)} " +
                "bcdDevice=0x${seedBcd.toString(16)} seedDb=$seedDb " +
                "(entry.volumeDb=${entry?.volumeDb} fallback=$fallback)")
        }

        // I-SAFE-ATTACH / I-REATTACH.
        // After scan completes (profilesPresent rising edge), issue HVC first-attach SET_CUR
        // if the classification produced a usable HvcCapability.
        // This fires unconditionally regardless of session state — the scan result is fresh.
        dispatchHvcFirstAttach()

        // Step 1a — session live, nothing to do
        if (engine.sessionActive.value) {
            Log.i(TAG, "dispatchOnProfilesReady: no-op (session live)")
            return
        }
        // Step 1b — atomic claim; if already set, another path won
        if (!recoveryInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "dispatchOnProfilesReady: no-op (recovery in flight)")
            return
        }
        // From here on, recoveryInFlight == true and we OWN it; we MUST release it on every
        // exit EXCEPT the success branches of steps 2 and 4 (onSessionActiveChanged owns it).

        val hasBookmark = engine.hasRecoveryBookmark
        val vow = pendingPlayIntent.get()
        val autoPlay = stateStore.autoPlayOnConnect.first()

        if (hasBookmark && (autoPlay || vow)) {
            awaitingFocusRecovery = false  // pre-clear (one-shot, mirrors PlaybackService.kt:4868)
            audioFocusAdapter.requestFocus()
            Log.i(TAG, "dispatchOnProfilesReady: tryRecovery (bookmark)")
            val recovered = engine.tryRecovery()
            if (recovered) {
                setVow(false, cause = "dispatcher step 2 success")
                // recoveryInFlight: NOT cleared here — onSessionActiveChanged rising edge owns it
                if (engine.isDucked) {
                    engine.unduck() // TRIPWIRE-ALLOWLIST: dispatchOnProfilesReady USB recovery; USB recovery path implies USB pipeline
                }
            } else {
                setVow(false, cause = "dispatcher step 2 engine-rejected")
                recoveryInFlight.set(false)
            }
            return
        }
        if (hasBookmark) {
            // Step 3 — autoplay-OFF + bookmark + no vow: PRESERVE bookmark (Trigger C)
            Log.i(TAG, "dispatchOnProfilesReady: no-op (bookmark preserved, no consumer)")
            recoveryInFlight.set(false)  // release claim — no engine call made
            return
        }
        if (vow || autoPlay) {
            // Step 4 — no bookmark, but vow or autoplay → tryAutoPlay
            awaitingFocusRecovery = false  // pre-clear (one-shot)
            audioFocusAdapter.requestFocus()
            Log.i(TAG, "dispatchOnProfilesReady: tryAutoPlay (held vow | autoplay)")
            val started = engine.tryAutoPlay()
            if (started) {
                setVow(false, cause = "dispatcher step 4 success")
                // recoveryInFlight: NOT cleared here — onSessionActiveChanged owns it
            } else {
                setVow(false, cause = "dispatcher step 4 engine-rejected")
                recoveryInFlight.set(false)
            }
            return
        }
        Log.i(TAG, "dispatchOnProfilesReady: no-op (nothing to do)")
        recoveryInFlight.set(false)
    }

    // All three helpers share the same structure:
    //   1. Check hvcCapability (I-SAFE-ATTACH: no SET_CUR to HVC_DEGENERATE / HVC_ABSENT).
    //   2. Obtain current connection (null → skip, log WARN).
    //   3. Construct HvcVolumeWriter.from(device, connection).
    //   4. Determine the target dB (remembered level ± RG offset for HARDWARE RG).
    //   5. Issue SET_CUR via writer.issueVolumeBlocking(...) — the whole dispatch body runs
    //      inside withContext(engine.acDispatcher).
    //
    // Note on fuId / acInterfaceNumber: ScannerResult carries both fields.
    // DescriptorScanner populates them from the live witness (HvcClassifier.resolvedFuId) on
    // every attach, or from the remembered HvcQuirkEntry.fuId on the witness-incomplete
    // fallback arm. Null at dispatch time corresponds to non-usable
    // capability or a legacy bare-name memory entry (written before those fields existed) —
    // both are handled by the null-skip guard in dispatchHvcSetCur, which logs WARN and
    // returns without issuing SET_CUR.

    /**
     * Issue HVC first-attach or reattach SET_CUR (I-SAFE-ATTACH / I-REATTACH).
     *
     * Called from [dispatchOnProfilesReady] after scan completes on the profilesPresent rising edge.
     * Guards: capability must be usable (I-SAFE-ATTACH). For reattach, uses the remembered level.
     * For first-attach (no remembered level beyond the -20 dB default), uses the seeded default.
     * Plain SET_CUR only — no mute bracket (I-SAFE-ATTACH invariant).
     */
    private suspend fun dispatchHvcFirstAttach() {
        val capability = engine.currentScannerResultHvcCapability() ?: return
        if (!capability.isUsable) {
            Log.i(TAG, "dispatchHvcFirstAttach: HVC not usable ($capability) — skipping SET_CUR")
            return
        }
        val targetDb = engine.hvcVolumeDbValue
        Log.i(TAG, "dispatchHvcFirstAttach: capability=$capability targetDb=$targetDb")
        // Boolean return intentionally discarded — first-attach pushes the
        // already-persisted setpoint; there's nothing to persist on success.
        // I-PERSIST-USER-INTENT applies only to rocker/slider write paths.
        dispatchHvcSetCur(targetDb)
    }

    /**
     * Uncoalesced resync body — acquires [hvcDispatchMutex] via [dispatchHvcSetCur].
     *
     * Called by user-direct resync-trigger events (session-resume, focus-regain) that
     * bypass coalescing — each resync-trigger must reach the wire, no trailing-edge
     * bail. ("Resync-trigger events" here are distinct from "volume-setpoint gestures"
     * — rocker taps and slider moves — which route through [dispatchHvcGestureCoalesced]
     * and DO apply trailing-edge coalescing.)
     * First-attach uses [dispatchHvcSetCur] directly (no resync semantics; just
     * the initial wire-push of the seeded setpoint). Coalesced RG-origin paths
     * (track-boundary, sink-transition, mode-change) go through
     * [dispatchHvcResyncCoalesced], which acquires the mutex itself for the
     * gen-bail check and dispatches via [dispatchHvcResyncBodyLocked] to avoid
     * re-entrant Mutex acquisition (kotlinx.coroutines Mutex is NOT re-entrant).
     */
    private suspend fun dispatchHvcResyncBody(reason: String) {
        val capability = engine.currentScannerResultHvcCapability()
        val fuId = engine.hvcFuId
        val acInterfaceNumber = engine.hvcAcInterfaceNumber
        if (!HvcResyncDecider.shouldResync(capability, fuId, acInterfaceNumber)) {
            Log.d(TAG, "dispatchHvcResyncBody($reason): shouldResync=false " +
                "(capability=$capability fuId=$fuId acIface=$acInterfaceNumber) — skipping")
            return
        }
        val targetDb = engine.hvcVolumeDbValue
        Log.i(TAG, "dispatchHvcResyncBody($reason): capability=$capability targetDb=$targetDb")
        // Boolean return intentionally discarded — resync re-pushes the
        // already-persisted setpoint; there's nothing to persist on success.
        // I-PERSIST-USER-INTENT applies only to rocker/slider write paths.
        dispatchHvcSetCur(targetDb)
    }

    /**
     * Resync body variant that assumes caller holds [hvcDispatchMutex]. Used by
     * [dispatchHvcResyncCoalesced] after the generation-bail check inside the mutex.
     * Delegates to [dispatchHvcSetCurLocked] (NOT [dispatchHvcSetCur]) — the public
     * wrapper would re-acquire the non-re-entrant Mutex and deadlock.
     */
    private suspend fun dispatchHvcResyncBodyLocked(reason: String) {
        val capability = engine.currentScannerResultHvcCapability()
        val fuId = engine.hvcFuId
        val acInterfaceNumber = engine.hvcAcInterfaceNumber
        if (!HvcResyncDecider.shouldResync(capability, fuId, acInterfaceNumber)) {
            Log.d(TAG, "dispatchHvcResyncBodyLocked($reason): shouldResync=false " +
                "(capability=$capability fuId=$fuId acIface=$acInterfaceNumber) — skipping")
            return
        }
        val targetDb = engine.hvcVolumeDbValue
        Log.i(TAG, "dispatchHvcResyncBodyLocked($reason): capability=$capability targetDb=$targetDb")
        dispatchHvcSetCurLocked(targetDb)
    }

    /**
     * Generation counter for RG-origin coalesced resync dispatches
     * (I-RG-DISPATCH-COALESCED).
     *
     * Incremented ONLY on entry to [dispatchHvcResyncCoalesced]. A queued RG-origin
     * dispatch checks its captured generation against the live counter at mutex
     * acquire time; if a later RG-origin request has bumped the counter, the queued
     * dispatch bails (trailing-edge wins).
     *
     * **User-direct dispatches do NOT increment this counter.** Resync-trigger events
     * (focus-regain, session-resume, first-attach) suppress queued RG dispatches only
     * via mutex serialization — the resync-trigger acquires the mutex first; the RG
      * dispatch then runs against the values current at its own read (the setpoint live, the
      * normalization level the heard one).
     *
      * **Volume-setpoint gestures (rocker, slider) are distinct.** Rocker and Settings-slider dispatches consult their own
     * independent generation counter ([hvcGestureGeneration]) via
     * [dispatchHvcGestureCoalesced] — they do NOT bypass coalescing and they do NOT
     * touch this counter. The two generation counters are disjoint; neither coalesces
     * the other (I-GESTURE-RG-COALESCING-DISJOINT). Cross-origin serialization
     * remains the shared [hvcDispatchMutex], unchanged.
     *
     * Atomic because RG-origin dispatches arrive from multiple coroutine contexts
     * (engine track-boundary lambda on Main/IO/Pacing, service-side sink-transition
     * collector on serviceScope).
     */
    private val rgResyncGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Coalesced wrapper for RG-origin HVC resync dispatches (track-boundary,
     * sink-transition, mode-change).
     *
     * Under skip-mash or gapless rapid track advance, multiple RG-origin requests
     * arrive faster than the wire SET_CUR can complete. Each acquires the live
     * generation; the request whose captured gen still equals the counter's live
     * value at mutex acquire time is the trailing-edge survivor and dispatches
     * the body; earlier requests bail. The bail predicate is monotonic, so
     * coroutine-launch acquisition order does not affect correctness.
     *
     * Non-RG dispatches (resync-trigger events: focus-regain, session-resume, first-attach)
     * bypass coalescing — they call [dispatchHvcResyncBody] (or [dispatchHvcSetCur]
     * directly) without consulting this counter. Volume-setpoint gestures (rocker, slider)
     * apply their own trailing-edge coalescing via [dispatchHvcGestureCoalesced] and
     * [hvcGestureGeneration] — a disjoint counter that does not interact with this one
     * (I-GESTURE-RG-COALESCING-DISJOINT).
     */
    private suspend fun dispatchHvcResyncCoalesced(reason: String) {
        val gen = rgResyncGeneration.incrementAndGet()
        hvcDispatchMutex.withLock {
            val current = rgResyncGeneration.get()
            if (!DispatchCoalescingPredicate.shouldDispatchAtGeneration(gen, current)) {
                Log.d(TAG, "dispatchHvcResyncCoalesced($reason): superseded " +
                    "(gen=$gen current=$current) — skipping")
                return@withLock
            }
            dispatchHvcResyncBodyLocked(reason)
        }
    }

    /**
     * Generation counter for user-gesture HVC dispatch coalescing
     * (I-GESTURE-FINAL-REACHES-WIRE).
     *
     * Incremented on every entry to [dispatchHvcGestureCoalesced] (i.e., on every
     * rocker tap and Settings-slider value change). A queued gesture checks its
     * captured generation against the live counter at mutex-acquire time; if a
     * newer gesture has bumped the counter while a transfer was in flight, the
     * queued gesture bails (trailing-edge wins — the listener's FINAL setpoint
     * reaches the wire; intermediates are shed).
     *
     * **Independent of [rgResyncGeneration].** The two counters are disjoint;
     * a gesture never coalesces an RG-resync and vice versa
     * (I-GESTURE-RG-COALESCING-DISJOINT). Cross-origin serialization remains
     * the shared [hvcDispatchMutex], unchanged.
     *
     * Atomic because gesture dispatches may arrive from serviceScope coroutines
     * launched by the MediaSession rocker hook and the Settings ViewModel.
     */
    private val hvcGestureGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Trailing-edge coalesced wrapper for user-gesture HVC SET_CUR dispatches
     * (rocker tap and Settings-slider value change).
     *
     * On slow-control-endpoint DACs (chi-fi / XMOS-bridge cohort, where a SET_CUR
     * takes long enough to queue behind the next), rapid rocker-mashing backlogs the wire: the DAC grinds through every
     * intermediate setpoint, the audible level trails the taps, and the listener
     * overshoots while hunting. This wrapper collapses those queued dispatches to a
     * single trailing dispatch carrying the listener's latest intent.
     *
     * **Mechanism:** every gesture entry bumps [hvcGestureGeneration] and captures
     * the new value. Gestures then serialize on [hvcDispatchMutex]; the gesture
     * whose captured generation still equals the counter's live value at mutex-acquire
     * time is the trailing-edge survivor and invokes [dispatchHvcSetCurLocked] — all
     * earlier gestures bail. The bail predicate is monotonic, so coroutine-launch
     * acquisition order does not affect correctness.
     *
     * **Deliberate tap-listen-tap is never coalesced.** If a gesture's transfer
     * completes before the next gesture arrives, its generation is still current
     * at mutex-acquire → it is the survivor → it reaches the wire
     * (I-DELIBERATE-TAP-PRESERVED). Coalescing occurs only when gestures arrive
     * faster than the DAC can service them.
     *
     * **Persist gate (I-PERSIST-USER-INTENT).** [HvcGestureOutcome.survived] is `true` for the
     * survivor path (not coalesced) and `false` when coalesced. Callers gate [persistHvcVolume]
     * on [HvcGestureOutcome.survived]; a coalesced bail (`survived == false`) does not update
     * the persisted setpoint (I-COALESCED-GESTURE-NO-PERSIST). A survivor whose wire failed
     * ([dispatched] == `false` — suppressor latched or null guard) still carries
     * `survived == true` and IS persisted, capturing the user's intended setpoint even when the
     * DAC could not service the transfer. [HvcGestureOutcome.dispatched] is a diagnostic field
     * only; it is NOT the persistence gate.
     *
     * **Disjoint from RG-resync coalescing.** Uses [hvcGestureGeneration], which is
     * independent of [rgResyncGeneration]; neither coalesces the other
     * (I-GESTURE-RG-COALESCING-DISJOINT).
     *
     * @param db Listener-side setpoint in dB (already DAC-range-clamped + wRES-snapped
     *           by the engine facade before the call site).
     * @return [HvcGestureOutcome] carrying [HvcGestureOutcome.survived] (the persistence gate:
     *         `true` = survivor, `false` = coalesced), [HvcGestureOutcome.dispatched] (diagnostic:
     *         whether the wire transfer was attempted), and the dispatch-time DAC identity snapshot
     *         (I-HVC-PERSIST-IDENTITY-SNAPSHOT). The identity snapshot is populated in all
     *         branches; callers must not persist when `survived == false`
     *         (I-COALESCED-GESTURE-NO-PERSIST).
     */
    private suspend fun dispatchHvcGestureCoalesced(db: Float): HvcGestureOutcome {
        val gen = hvcGestureGeneration.incrementAndGet()
        return hvcDispatchMutex.withLock {
            // I-HVC-PERSIST-IDENTITY-SNAPSHOT: snapshot DAC identity inside mutex,
            // BEFORE dispatchHvcSetCurLocked (which also reads currentDevice at its entry).
            // This single-read snapshot is coherent with the device state used for the wire
            // transfer; the ~250 ms SET_CUR delay cannot cause a mid-detach identity skew
            // because the snapshot is captured here, not in persistHvcVolume after the delay.
            val vid = engine.currentDevice?.vendorId
            val pid = engine.currentDevice?.productId
            val bcd = engine.bcdDevice
            val current = hvcGestureGeneration.get()
            if (!DispatchCoalescingPredicate.shouldDispatchAtGeneration(gen, current)) {
                // Coalesced: a newer gesture superseded this one while a transfer was
                // in flight. survived=false so the caller's persist gate is skipped
                // (I-COALESCED-GESTURE-NO-PERSIST) — the survivor will persist its own intent.
                Log.d(TAG, "dispatchHvcGestureCoalesced: superseded " +
                    "(gen=$gen current=$current db=$db) — skipping")
                return@withLock HvcGestureOutcome(survived = false, dispatched = false, vid = vid, pid = pid, bcd = bcd)
            }
            // Survivor: not coalesced. survived=true regardless of whether the wire transfer
            // succeeds — user intent must be persisted even when the STALL-suppressor is latched
            // or a null guard fires (I-PERSIST-USER-INTENT).
            val dispatched = dispatchHvcSetCurLocked(db)
            HvcGestureOutcome(survived = true, dispatched = dispatched, vid = vid, pid = pid, bcd = bcd)
        }
    }

    /**
     * Core SET_CUR issuance for HVC Feature Unit Volume Control.
     *
     * Constructs an [HvcVolumeWriter] from the live USB connection and issues SET_CUR per
     * the resolved capability topology:
     * - `HVC_CAPABLE_MASTER`  → master channel (0x00) only.
     * - `HVC_CAPABLE_PER_CHANNEL` → per-channel (0x01 left, 0x02 right) only; balance offsets
     *   applied additively.
     * - `HVC_CAPABLE_BOTH` → per-channel (0x01 + 0x02) ONLY, with balance applied. The master
     *   channel is deliberately NOT written: per-channel can carry both level and balance,
     *   while master can only carry symmetric level; writing both would leave the effective
     *   output undefined by the DAC's mixing policy. Per-channel-only is the unambiguous path
     *   that subsumes master here.
     *
     * **Serialization (I-NO-DOUBLE-SETCUR):** the entire body is wrapped in
     * [hvcDispatchMutex]. Concurrent invocations from the rocker hook, Settings slider,
     * resync hooks, and balance-slider drag therefore queue rather than racing on
     * `claimInterface(force=true)`. The L+R bracket in PER_CHANNEL / BOTH topologies is
     * thereby one critical section; no other SET_CUR can interleave between L and R.
     *
     * **Range clamp + grid snap (I-SAFE-ATTACH):** the effective dB is
     * clamped to the DAC's `[wMIN, wMAX]` and snapped to the `wRES` grid via
     * [HvcRangeClamp.clampAndSnap] before encoding to Q7.8. When the range is
     * unavailable (witness-incomplete attach with no remembered range — defensive-only
     * INV-16), falls back to the doctrinal `(-60f, 0f)` envelope.
     *
     * **STALL suppression (I-SUPPRESSOR-PER-ATTACH):** [hvcStallSuppressor] tracks
     * consecutive failures per attach. Once threshold is reached, dispatch short-circuits
     * with a one-time log. Reset on every USB attach + detach.
     *
     * **Hardware-RG offset:** when [PlaybackEngine.rgSinkFlow] is `HARDWARE`, the
     * ReplayGain dB offset is added to [db] before clamping; this realises ReplayGain via
     * the hardware FU instead of the DVC PCM path.
     *
     * **Null-guards:** when device / connection / fuId / acInterfaceNumber / capability are
     * null (non-usable capability or a legacy bare-name memory entry on the
     * witness-incomplete fallback arm), logs WARN and skips — safe behavior; the Mutex
     * still releases via the inline-withLock try/finally.
     *
     * @param db Listener-side setpoint in dB. RG offset is added; result is then clamped and
     *           grid-snapped per the DAC's declared range before transmission.
     * @return `true` iff the wire control transfer was actually attempted (mutex acquired,
     *         all null-guards passed, suppressor not latched, capability usable). Returns
     *         `false` on STALL-suppression / null device / null fuId / null acInterface /
     *         null-or-unusable capability. No current caller of THIS function gates
     *         persistence on its return — first-attach and resync-trigger callers discard it
     *         (see their call-site comments). The rocker and Settings-slider gate persistence
     *         via [dispatchHvcGestureCoalesced]'s [HvcGestureOutcome.survived] field
     *         (I-PERSIST-USER-INTENT); the diagnostic
     *         [HvcGestureOutcome.dispatched] field propagates this return.
     */
    private suspend fun dispatchHvcSetCur(db: Float): Boolean = hvcDispatchMutex.withLock {
        dispatchHvcSetCurLocked(db)
    }

    /**
     * Internal: SET_CUR body that assumes [hvcDispatchMutex] is already held by the
      * caller. Extracted from [dispatchHvcSetCur] for the coalesced-resync path, where [dispatchHvcResyncCoalesced] acquires the mutex
     * for the gen-bail decision and must invoke the body without re-acquiring (the
     * coroutines Mutex is NOT re-entrant — re-acquiring would deadlock).
     *
     * All callers MUST hold [hvcDispatchMutex] for the entire duration of this call.
     * Current callers: [dispatchHvcSetCur] (the uncoalesced public wrapper),
     * [dispatchHvcResyncBodyLocked] (the RG-coalesced-path body), and
      * [dispatchHvcGestureCoalesced] (the gesture-coalesced wrapper). Each acquires [hvcDispatchMutex] before entering.
     *
     * **AC-thread confinement (INV-C).** The entire
     * body below runs inside `withContext(engine.acDispatcher)` — one indivisible task
     * on [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager]'s AC-control
     * thread, with no interior suspension, so nothing (including a session-config claim)
     * can interleave between the L and R `SET_CUR` writes or split the STALL-counter
     * update from the transfer it accounts for. [hvcDispatchMutex] (held by every
     * caller) and this AC-thread confinement now divide the labor: the mutex still
     * coalesces/queues concurrent HVC-origin dispatches against each other; the AC
     * thread is what makes this body's claim exclusive against the session-config
     * family too (INV-A/B). Holding the coroutine [hvcDispatchMutex] across the
     * `withContext` hop is safe — coroutine-Mutex ownership is coroutine-scoped, not
     * thread-owned (INV-D).
     */
    private suspend fun dispatchHvcSetCurLocked(db: Float): Boolean =
        withContext(engine.acDispatcher) {
        // Entire dispatch body serialized — no concurrent claim/release
        // interleave, PER_CHANNEL L/R is one critical section, STALL counter cannot be
        // double-incremented by races.
        //
        // STALL suppression: if a pathological UAC1 FU has repeatedly STALLed SET_CUR
        // this session, skip issuance after the threshold is reached.
        val device = engine.currentDevice
        val connection = engine.currentUsbConnection
        val fuId = engine.hvcFuId
        val acInterfaceNumber = engine.hvcAcInterfaceNumber
        val capability = engine.currentScannerResultHvcCapability()
        val suppressorLatched = hvcStallSuppressor.isSuppressed

        if (!com.voxmachinaaudio.player.audio.hvc.HvcDispatchPrecondition.canAttemptWire(
                suppressorLatched = suppressorLatched,
                deviceNonNull = device != null,
                connectionNonNull = connection != null,
                fuId = fuId,
                acInterfaceNumber = acInterfaceNumber,
                capability = capability,
            )
        ) {
            when {
                suppressorLatched ->
                    Log.d(TAG, "dispatchHvcSetCur: suppressed (pathological FU STALL this session) — skipping")
                device == null || connection == null ->
                    Log.w(TAG, "dispatchHvcSetCur: device or connection null — skipping SET_CUR")
                fuId == null || acInterfaceNumber == null ->
                    Log.w(TAG, "dispatchHvcSetCur: fuId or acInterfaceNumber null " +
                        "(non-usable capability or legacy cache entry) — SET_CUR skipped.")
                else ->
                    Log.w(TAG, "dispatchHvcSetCur: capability null or unusable ($capability) — skipping")
            }
            return@withContext false
        }
        // Smart-casts: predicate guarantees these are non-null past this point.
        device!!; connection!!; fuId!!; acInterfaceNumber!!; capability!!

        // I-SAFE-ATTACH: snap to the DAC's actual range + wRES grid.
        // Falls back to the doctrinal (-60f, 0f) clamp when no range is in flight —
        // defensive-only: witness-incomplete attach with no remembered range (INV-16).
        // Read once, before the offset, so the offset and the clamp below see the same range.
        val range = engine.hvcVolumeRange
        // Add HARDWARE-normalization offset when rgSink is HARDWARE (the sink gate is read live).
        // Amending I-HARDWARE-RG-AUDIBLE-BOUNDARY: for EVERY dispatch reason
        // (track change, rocker, slider, toggle, attach, resume, late correction) the offset is the HEARD track's
        // level, read here inside the mutex at this dispatch's own setpoint and range. Inside a pending window
        // (commit to audible boundary) it is the outgoing track's level, never the committed one's; outside a
        // window it equals the live level. The guarantee is which track's level is sent, not when.
        val hardwareNormalization = engine.rgSinkFlow.value == RgSink.HARDWARE
        val rgOffsetDb = if (hardwareNormalization) {
            engine.heardNormalizationGainDbForHvc(db, range)
        } else {
            0f
        }
        // Under HARDWARE normalization the Feature Unit is bounded here, at this dispatch's own
        // setpoint, whatever offset was read:
        // normalization never lifts the unit above min(range.maxDb, max(0 dB, setpoint)), a positive setpoint of the listener's
        // own is never raised by it, and the snap at the ceiling rounds DOWN. A null range keeps the unchanged fallback clamp.
        // Only a non-zero offset is bounded and floor-snapped: with none the dispatch uses the nearest snap.
        // The ceiling is applied twice on purpose: to the offset here, and again to the per-channel balance sums below.
        val boundNormalization = hardwareNormalization && rgOffsetDb != 0f
        val normalizationCeilingDb = if (boundNormalization) HvcRangeClamp.normalizationCeilingDb(db, range) else null
        val boundedOffsetDb = if (boundNormalization) HvcRangeClamp.boundedNormalizationDb(rgOffsetDb, db, range) else rgOffsetDb
        val effectiveDb = HvcRangeClamp.clampAndSnap(db + boundedOffsetDb, range, normalizationCeilingDb)

        // I-V5-DIAGNOSTIC-COMPLETENESS:
        // logFn emits to both Logcat and engine.hvcSetCurLogFlow (ring buffer) per
        // charter.E4 dual-emission. The ring buffer is consumed by DiagnosticsTextExporter
        // via hvcSetCurLogFlow.value snapshot: the buildDiagnosticsText wrapper in
        // MainActivity reads the snapshot at export time and forwards it to
        // DiagnosticsTextExporter.build as the hvcSetCurLog parameter ([HVC_SET_CUR] section).
        val writer = HvcVolumeWriter.from(
            device = device,
            connection = connection,
            logFn = { line ->
                Log.i(TAG, "[HvcVolumeWriter] $line")
                engine.appendHvcSetCurLog(line)
            },
        )

        // Read live balance offsets from the engine's GainController StateFlows.
        // These are 0 dB by default (no attenuation); non-zero only when the per-channel
        // balance sliders have been moved on a topology that supports per-channel control.
        val balanceLeftDb = engine.hvcBalanceLeftDbFlow.value
        val balanceRightDb = engine.hvcBalanceRightDbFlow.value

        // Issue SET_CUR to the appropriate channel(s) per capability topology.
        // Collect whether any transfer in this call succeeded, for the STALL counter.
        //
        // Per-channel balance application:
        //   HVC_CAPABLE_MASTER  — master control only; balance not applicable.
        //                         Sends symmetric effectiveDb to channel 0x00.
        //   HVC_CAPABLE_PER_CHANNEL — no master; per-channel only.
        //                         Applies L/R balance offsets additively to effectiveDb.
        //   HVC_CAPABLE_BOTH    — both master and per-channel available.
        //                         Design choice:
        //                         send per-channel ONLY (channels 0x01 + 0x02) with balance applied.
        //                         Rationale: per-channel can carry both level and balance; master can
        //                         only carry symmetric level. Sending to both simultaneously would
        //                         leave the effective output undefined by the DAC's mixing policy.
        //                         Per-channel-only is the unambiguous path that subsumes master.
        val anySucceeded: Boolean = when (capability) {
            HvcCapability.HVC_CAPABLE_MASTER -> {
                // Master-only: balance not applicable. Symmetric effectiveDb to master channel.
                writer.issueVolumeBlocking(
                    channelSelector = 0x00,
                    db = effectiveDb,
                    fuId = fuId,
                    acInterfaceNumber = acInterfaceNumber,
                )
            }
            HvcCapability.HVC_CAPABLE_PER_CHANNEL -> {
                // Per-channel only: apply balance offsets additively. Both channels carry level;
                // balance shifts relative attenuation between them.
                // Per-channel L/R independently clamped + snapped to grid.
                val leftDb = HvcRangeClamp.clampAndSnap(effectiveDb + balanceLeftDb, range, normalizationCeilingDb)
                val rightDb = HvcRangeClamp.clampAndSnap(effectiveDb + balanceRightDb, range, normalizationCeilingDb)
                val okL = writer.issueVolumeBlocking(
                    channelSelector = 0x01,  // left
                    db = leftDb,
                    fuId = fuId,
                    acInterfaceNumber = acInterfaceNumber,
                )
                val okR = writer.issueVolumeBlocking(
                    channelSelector = 0x02,  // right
                    db = rightDb,
                    fuId = fuId,
                    acInterfaceNumber = acInterfaceNumber,
                )
                // Detect a permanently dead single channel.
                val deadSignal = hvcStallSuppressor.recordPerChannelOutcome(okL, okR)
                if (deadSignal != null) {
                    Log.w(TAG, "dispatchHvcSetCur: dead channel detected — $deadSignal " +
                        "(one channel consistently STALLing while sibling succeeds; " +
                        "session suppressor not activated)")
                }
                okL || okR
            }
            HvcCapability.HVC_CAPABLE_BOTH -> {
                // Both available: send per-channel only (0x01 + 0x02) with balance applied.
                // Per-channel subsumes master — this is the only SET_CUR issued.
                // See comment block above for the design-choice rationale.
                // Per-channel L/R independently clamped + snapped to grid.
                val leftDb = HvcRangeClamp.clampAndSnap(effectiveDb + balanceLeftDb, range, normalizationCeilingDb)
                val rightDb = HvcRangeClamp.clampAndSnap(effectiveDb + balanceRightDb, range, normalizationCeilingDb)
                val okL = writer.issueVolumeBlocking(
                    channelSelector = 0x01,  // left
                    db = leftDb,
                    fuId = fuId,
                    acInterfaceNumber = acInterfaceNumber,
                )
                val okR = writer.issueVolumeBlocking(
                    channelSelector = 0x02,  // right
                    db = rightDb,
                    fuId = fuId,
                    acInterfaceNumber = acInterfaceNumber,
                )
                // Detect a permanently dead single channel.
                val deadSignal = hvcStallSuppressor.recordPerChannelOutcome(okL, okR)
                if (deadSignal != null) {
                    Log.w(TAG, "dispatchHvcSetCur: dead channel detected — $deadSignal " +
                        "(one channel consistently STALLing while sibling succeeds; " +
                        "session suppressor not activated)")
                }
                okL || okR
            }
            HvcCapability.HVC_DEGENERATE,
            HvcCapability.HVC_ABSENT -> {
                // Should never reach here due to capability.isUsable guard above.
                Log.w(TAG, "dispatchHvcSetCur: unexpected degenerate/absent path")
                true  // not a STALL — don't count against threshold
            }
        }

        // Update the per-session STALL counter via the suppressor.
        val wasSuppressionTriggered = !hvcStallSuppressor.isSuppressed
        hvcStallSuppressor.recordOutcome(anySucceeded)
        if (wasSuppressionTriggered && hvcStallSuppressor.isSuppressed) {
            Log.w(TAG, "dispatchHvcSetCur: HVC SET_CUR repeatedly failing; " +
                "suppressing further attempts this session. " +
                "Listener may route volume via DVC as fallback.")
        }
        // Reached the wire-attempt boundary (all guards passed, capability dispatched).
        // This return propagates to HvcGestureOutcome.dispatched (diagnostic only). Persistence
        // is gated on HvcGestureOutcome.survived (I-PERSIST-USER-INTENT), not on this value.
        true
    }


    /**
     * Opens the saved room's file again, off Main, after the cold seed. The engine arms the restore only when the seeded intent names
     * a file and holds no IR ([PlaybackEngine.armRoomRestore]); no session waits for it: the first session of either lane that
     * starts while it is still pending abandons it ([PlaybackEngine.abandonRoomRestore]); a read that finishes after that installs nothing. The
     * file is opened through the content resolver, whose access Android already granted: the open attempt is the access check. The IR is fitted to the
     * output rate in force, the last known rate, or 48 kHz.
     */
    private fun startRoomRestore() {
        if (!engine.armRoomRestore()) return
        serviceScope.launch(Dispatchers.IO) {
            com.voxmachinaaudio.player.engine.dsp.runStartupRoomRestore(
                dsp = engine.dspChainManager,
                loader = com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.create(),
                open = { uriString -> contentResolver.openInputStream(Uri.parse(uriString)) },
                fitRateHz = { engine.currentSampleRateHz ?: engine.lastKnownOutputRateHz.takeIf { it > 0 } ?: 48000 },
            )
        }
    }


    private fun registerUsbReceivers() {
        if (usbReceiversArmed) return   // Idempotency guard — already registered
        val permFilter = engine.permissionIntentFilter()
        val detachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        val attachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(permissionReceiver, permFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(detachReceiver, detachFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(attachReceiver, attachFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(permissionReceiver, permFilter)
            registerReceiver(detachReceiver, detachFilter)
            registerReceiver(attachReceiver, attachFilter)
        }
        usbReceiversArmed = true
    }

    private fun unregisterUsbReceivers() {
        if (!usbReceiversArmed) return   // Idempotency guard — already unregistered
        try { unregisterReceiver(permissionReceiver) } catch (_: IllegalArgumentException) {}
        try { unregisterReceiver(detachReceiver) } catch (_: IllegalArgumentException) {}
        try { unregisterReceiver(attachReceiver) } catch (_: IllegalArgumentException) {}
        usbReceiversArmed = false
    }

    // DSD host probe (instance-scoped; calls the file-scope mapEngineDsdToHeretical)
    // Under HERETICAL the engine is dark (engine.activeDsdStreamInfo is session-coupled → null),
    // so the host self-detects DSD from the current track's container header. The answer is
    // TRI-STATE (HereticalDsdWitness): Present (a recognised container), Absent (not DSD, or a
    // transient parse failure), or ContainerRefused (the in-house parser recognised DSD magic and
    // refused the structure - reported only through the opt-in
    // rethrowStructuralReject, mirroring the USB lane's typed door). All three outcomes are
    // memoized per URI, so a D5 rebuild / seek-restart does not re-parse and the two readers
    // (native fork, buildAudioSource) see one answer per URI; the slot is a single immutable
    // pair, replaced whole.
    // heretical/ imports nothing new (INV-4).
    /**
     * One immutable (uri, witness) pair, replaced in a single write so a reader never pairs a
     * new URI with the previous track's witness.
     */
    private class DsdProbeCache(val uri: String, val witness: com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness)
    @Volatile
    private var dsdProbeCache: DsdProbeCache? = null

    private fun hereticalRequestIdentity(
        track: com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest?,
    ) = com.voxmachinaaudio.player.heretical.session.RequestIdentity(
        songId = track?.id?.takeIf { it != 0L },
        uri = track?.uriString,
        mime = track?.mimeType,
        dsdWitness = probeActiveDsdWitness(track),
        catalogDurationMs = (track?.scrobbleMetadata?.durationMs ?: track?.durationMs) ?: -1L,
    )

    // [observed] is the track the caller read once under queueLock (the request identity's single observation); the header parse runs on it, outside the lock.
    private fun probeActiveDsdWitness(
        observed: com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest?,
    ): com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness {
        val track = observed ?: return com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness.Absent
        val uri = track.uriString
        val cached = dsdProbeCache
        if (cached != null && cached.uri == uri) return cached.witness
        val witness: com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness = try {
            val engineDsd = com.voxmachinaaudio.player.audio.dsd.parseDsdHeader(
                uriString = uri,
                displayName = track.displayName ?: "",
                openStream = { u ->
                    applicationContext.contentResolver.openInputStream(android.net.Uri.parse(u))
                },
                rethrowStructuralReject = true,
            )
            if (engineDsd != null) {
                com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness.Present(
                    mapEngineDsdToHeretical(engineDsd),
                )
            } else {
                com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness.Absent
            }
        } catch (e: com.voxmachinaaudio.player.audio.dsd.DsdStructuralRejectException) {
            Log.w(TAG, "probeActiveDsdWitness: DSD container structurally refused for $uri: ${e.message}")
            com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness.ContainerRefused(
                e.message ?: "malformed DSD container",
            )
        } catch (e: Exception) {
            Log.w(TAG, "probeActiveDsdWitness: DSD header probe failed for $uri", e)
            com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness.Absent
        }
        dsdProbeCache = DsdProbeCache(uri, witness)
        if (witness is com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness.Present) {
            val mapped = witness.info
            Log.d(
                TAG,
                "probeActiveDsdWitness: DSD detected — ${mapped.dsdRate} " +
                    "${mapped.channelCount}ch ${mapped.compressionType.trim()}",
            )
        }
        return witness
    }
}


/**
 * Maps the service-layer [BoundMaledictionDaemon.State] to the engine-layer
 * [com.voxmachinaaudio.player.audio.diagnostics.DaemonState].
 *
 * This mapping lives at the service boundary so [PlaybackEngine] never imports
 * from `service.scheduler` — preserving `charter.§I.6` ("Android belongs at the
 * edge — core logic is plain Kotlin").
 */
private fun BoundMaledictionDaemon.State.toDaemonState(): com.voxmachinaaudio.player.audio.diagnostics.DaemonState =
    when (this) {
        BoundMaledictionDaemon.State.BOUND -> com.voxmachinaaudio.player.audio.diagnostics.DaemonState.BOUND
        BoundMaledictionDaemon.State.DORMANT -> com.voxmachinaaudio.player.audio.diagnostics.DaemonState.DORMANT
    }

// ---- DSD host mapper: audio.dsd.* → heretical.dsd.* (pure, file-scope) ----
// The probe that calls this (PlaybackService.probeActiveDsdWitness) needs instance state
// (engine, contentResolver) and lives inside the class; this mapper is pure and sits with the
// other engine→heretical mappers at file scope.

private fun mapEngineDsdToHeretical(
    src: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo,
): com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo =
    com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo(
        sampleRateHz = src.sampleRateHz,
        channelCount = src.channelCount,
        sampleCountPerChannel = src.sampleCountPerChannel,
        dsdRate = src.dsdRate?.let { r ->
            com.voxmachinaaudio.player.heretical.dsd.DsdRate.entries
                .firstOrNull { it.name == r.name }
        },
        durationMs = src.durationMs,
        blockSizePerChannel = src.blockSizePerChannel,
        dataOffset = src.dataOffset,
        dataSize = src.dataSize,
        interleaveMode = when (src.interleaveMode) {
            com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BLOCK_PER_CHANNEL ->
                com.voxmachinaaudio.player.heretical.dsd.DsdInterleaveMode.BLOCK_PER_CHANNEL
            com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BYTE_INTERLEAVED ->
                com.voxmachinaaudio.player.heretical.dsd.DsdInterleaveMode.BYTE_INTERLEAVED
        },
        bitOrder = when (src.bitOrder) {
            com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.MSB_FIRST ->
                com.voxmachinaaudio.player.heretical.dsd.DsdBitOrder.MSB_FIRST
            com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST ->
                com.voxmachinaaudio.player.heretical.dsd.DsdBitOrder.LSB_FIRST
        },
        compressionType = src.compressionType,
        // THE C1 BOUNDARY CROSSING:
        // maps the audio-side resolved DSDIFF channel order to its
        // heretical-side mirror type. PlaybackService is the only file legitimately
        // importing both audio.transform.* and heretical.transform.* (§I.6 service
        // boundary) — mirrors the interleaveMode/bitOrder mapping pattern immediately
        // above. The heretical reorder wrapper consumes this
        // mapped value at the heretical decimator-construction site.
        declaredChannelOrder = when (val resolution = src.declaredChannelOrder) {
            null -> null
            is com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution.Resolved ->
                com.voxmachinaaudio.player.heretical.transform.DsdiffChannelOrderResolution.Resolved(
                    layout = com.voxmachinaaudio.player.heretical.transform.ChannelLayout.entries
                        .first { it.name == resolution.layout.name },
                    permutation = resolution.permutation,
                )
            is com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution.Refused ->
                com.voxmachinaaudio.player.heretical.transform.DsdiffChannelOrderResolution.Refused(
                    cause = com.voxmachinaaudio.player.heretical.transform.DsdiffChannelOrderCause.entries
                        .first { it.name == resolution.cause.name },
                )
        },
    )

// ---- DSP config mappers: engine.dsp.* → heretical.dsp.* (§I.6 service boundary) ----
//
// These mapping functions translate engine-side DSP configuration types to their
// heretical-package mirrors. They live at the service boundary (not inside heretical/)
// heretical must never import engine.dsp.* types (charter.H1), so the mapping
// belongs to the only entity that legitimately imports both: PlaybackService.
//
// The types are structurally identical copies; the
// mapping is field-by-field. FQNs are used throughout to avoid name collisions between
// the two parallel type hierarchies.

/**
 * Map [engine.dsp.EqConfiguration] → [heretical.dsp.EqConfiguration].
 * Null-safe: returns null when the source is null.
 */
private fun mapEngineEqConfig(
    src: com.voxmachinaaudio.player.engine.dsp.EqConfiguration?,
): com.voxmachinaaudio.player.heretical.dsp.EqConfiguration? {
    src ?: return null
    return com.voxmachinaaudio.player.heretical.dsp.EqConfiguration(
        mode = when (src.mode) {
            com.voxmachinaaudio.player.engine.dsp.EqMode.GRAPHIC ->
                com.voxmachinaaudio.player.heretical.dsp.EqMode.GRAPHIC
            com.voxmachinaaudio.player.engine.dsp.EqMode.PARAMETRIC ->
                com.voxmachinaaudio.player.heretical.dsp.EqMode.PARAMETRIC
        },
        bands = src.bands.map { b ->
            com.voxmachinaaudio.player.heretical.dsp.BiquadBand(
                frequency = b.frequency,
                gainDb = b.gainDb,
                q = b.q,
                type = when (b.type) {
                    com.voxmachinaaudio.player.engine.dsp.FilterType.PEAK ->
                        com.voxmachinaaudio.player.heretical.dsp.FilterType.PEAK
                    com.voxmachinaaudio.player.engine.dsp.FilterType.LOW_SHELF ->
                        com.voxmachinaaudio.player.heretical.dsp.FilterType.LOW_SHELF
                    com.voxmachinaaudio.player.engine.dsp.FilterType.HIGH_SHELF ->
                        com.voxmachinaaudio.player.heretical.dsp.FilterType.HIGH_SHELF
                    com.voxmachinaaudio.player.engine.dsp.FilterType.HIGH_PASS ->
                        com.voxmachinaaudio.player.heretical.dsp.FilterType.HIGH_PASS
                    com.voxmachinaaudio.player.engine.dsp.FilterType.LOW_PASS ->
                        com.voxmachinaaudio.player.heretical.dsp.FilterType.LOW_PASS
                },
                enabled = b.enabled,
            )
        },
        enabled = src.enabled,
        preampDb = src.preampDb,
        userHeadroomDb = src.userHeadroomDb,
    )
}

/**
 * Map [engine.dsp.ConvolverConfiguration] → [heretical.dsp.ConvolverConfiguration].
 */
private fun mapEngineConvolverConfig(
    src: com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration?,
): com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration? {
    src ?: return null
    return com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration(
        enabled = src.enabled,
        activeIrUri = src.activeIrUri,
        activeIrDisplayName = src.activeIrDisplayName,
    )
}

/**
 * Map [engine.dsp.ConvolverIr] → [heretical.dsp.ConvolverIr].
 *
 * FloatArrays are passed by reference — the arrays are read-only from the processor
 * side (convolverJni only reads them during construction, never writes back).
 * The heretical DSP runs on a separate IO thread from the engine pacing thread, so
 * no concurrent write hazard exists for the IR data.
 */
private fun mapEngineConvolverIr(
    src: com.voxmachinaaudio.player.engine.dsp.ConvolverIr?,
): com.voxmachinaaudio.player.heretical.dsp.ConvolverIr? {
    src ?: return null
    return com.voxmachinaaudio.player.heretical.dsp.ConvolverIr(
        samples = src.samples,
        taps = src.taps,
        channels = src.channels,
        originalRateHz = src.originalRateHz,
        finalRateHz = src.finalRateHz,
        peakGainDb = src.peakGainDb,
        displayName = src.displayName,
        sourceUri = src.sourceUri,
        rawSamples = src.rawSamples,
        spectrumDb = src.spectrumDb,
    )
}

/**
 * Map [engine.dsp.CrossfeedConfiguration] → [heretical.dsp.CrossfeedConfiguration].
 */
private fun mapEngineCrossfeedConfig(
    src: com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration?,
): com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration? {
    src ?: return null
    return com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration(
        enabled = src.enabled,
        preset = when (src.preset) {
            com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset.LOW ->
                com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset.LOW
            com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset.MEDIUM ->
                com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset.MEDIUM
            com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset.HIGH ->
                com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset.HIGH
            com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset.CUSTOM ->
                com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset.CUSTOM
        },
        custom = com.voxmachinaaudio.player.heretical.dsp.CrossfeedVoicing.of(
            src.custom.cutHz,
            src.custom.levelTenthsDb,
        ),
    )
}

/**
 * Map [engine.dsp.AuditoryCompConfiguration] → [heretical.dsp.AuditoryCompConfiguration].
 */
private fun mapEngineAuditoryCompConfig(
    src: com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration?,
): com.voxmachinaaudio.player.heretical.dsp.AuditoryCompConfiguration? {
    src ?: return null
    return com.voxmachinaaudio.player.heretical.dsp.AuditoryCompConfiguration(
        enabled = src.enabled,
        referenceLevelDb = src.referenceLevelDb,
    )
}

/**
 * Map [audio.transform.ResamplerFilterMode] → [heretical.transform.ResamplerFilterMode].
 *
  * The enum values and their ordinal semantics are identical (both are MIRROR copies).
  * An explicit when-expression is used instead of ordinal
 * mapping to fail loudly if the two copies diverge.
 */
internal fun mapEngineResamplerFilterMode(
    src: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
): com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode =
    when (src) {
        com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL ->
            com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.MATHEMATICAL
        com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.BRICKWALL ->
            com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.BRICKWALL
        com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.APODIZING ->
            com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.APODIZING
        com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MINIMUM_PHASE ->
            com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.MINIMUM_PHASE
    }

/** The reverse of [mapEngineResamplerFilterMode]: an explicit when, so a divergence of the two copies fails loudly. */
internal fun mapHereticalResamplerFilterMode(
    src: com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode,
): com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
    when (src) {
        com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.MATHEMATICAL ->
            com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL
        com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.BRICKWALL ->
            com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.BRICKWALL
        com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.APODIZING ->
            com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.APODIZING
        com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.MINIMUM_PHASE ->
            com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MINIMUM_PHASE
    }

