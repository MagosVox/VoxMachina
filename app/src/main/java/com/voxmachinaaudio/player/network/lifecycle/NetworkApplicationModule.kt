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

package com.voxmachinaaudio.player.network.lifecycle

import android.content.Context
import android.net.wifi.WifiManager
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.discovery.NetworkDiscoveryManager
import com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
import com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator
import com.voxmachinaaudio.player.network.stream.StreamDiagnosticsPublisher
import com.voxmachinaaudio.player.network.stream.StreamHandleBridge
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Application-scoped container for Sovereign Network runtime singletons.
 *
 * Owns the lifetime of network components that must survive configuration
 * changes and Activity recreation. Instantiated once by the Application
 * class ([com.voxmachinaaudio.player.VoxMachinaApplication]) and referenced — not
 * re-created — by any Activity or ViewModel that needs access.
 *
 * **Registration contract:** future network components (streaming,
 * migration, cache) register their Application-scoped singletons here,
 * not directly on [com.voxmachinaaudio.player.VoxMachinaApplication].
 * [com.voxmachinaaudio.player.VoxMachinaApplication] holds one reference to this module.
 *
 * **Coordinator pattern contract**:
 * - Each coordinator exposes a `StateFlow` surface.
 * - Component `start()` methods are idempotent — duplicate calls are no-ops.
 * - [stop] is cancellable and releases all resources.
 *
 * **Discovery lifecycle (session-scope):** the module no
 * longer exposes an app-scope `start()`. Discovery (SSDP receive loop + WiFi
 * multicast lock) is owned by [browseSession] and runs only while at least one
 * UI consumer holds a session. Module CONSTRUCTION opens no sockets in any
 * environment.
 *
 * Uses [Dispatchers.IO] for [appScope]: network I/O dominates; IO dispatcher is correct.
 *
 * @param applicationContext Application context. Must be the application context, not an
 *   Activity context, to avoid leaking Activity lifecycle.
 */
public class NetworkApplicationModule(
    private val applicationContext: Context,
) {

    init {
        // This is the single wiring home for EgressPolicy's a2 oracle. It installs a query oracle, never the DAO type
        // itself (EgressPolicy's port is a narrow
        // `(String) -> Boolean` function, not a data.db type; see
        // EgressPolicy's "Narrow port" KDoc) — resolved to a live
        // ServerEnrollmentDao lookup INSIDE the lambda body, per call. This
        // module's own construction runs from VoxMachinaApplication.onCreate under the
        // main-process guard, strictly before any of the seven a2-checking
        // call sites can fire (all seven ARE network use, so this module —
        // and therefore this install — necessarily precedes them). The
        // lambda body, not this init block, calls AppDatabase.getInstance —
        // module construction itself does not touch AppDatabase, preserving
        // the lazy-dao-acquisition cure EgressPolicy's KDoc documents (no
        // eager singleton construction at Application.onCreate time, the fix
        // for the Robolectric collision with tests that manage their own
        // AppDatabase lifecycle).
        EgressPolicy.install { authority ->
            AppDatabase.getInstance(applicationContext).serverEnrollmentDao()
                .isEnrolledHostAuthorityBlocking(authority)
        }
        // The a3 LANE-EXISTENCE oracle, installed from the SAME init block as the a2
        // oracle immediately above (EgressPolicy.installPlexLaneOracle's own
        // KDoc: "mirrors install's wiring seam exactly"). Zero Plex rows
        // enrolled today (there is no enroll UI) means this lambda
        // always answers false, so a3 stays inert and the wall is byte-
        // identical to what it was without the oracle.
        EgressPolicy.installPlexLaneOracle {
            AppDatabase.getInstance(applicationContext).serverEnrollmentDao()
                .existsAnyEnrolledForLaneBlocking(ServerLane.PLEX)
        }
    }

    /**
     * Application-lifetime coroutine scope for all network singletons.
     *
     * [SupervisorJob] ensures that a child coroutine failure (e.g., a single source's
     * browse coroutine) does not cancel the scope or sibling coroutines.
     * [Dispatchers.IO] is appropriate for the network work mix (SSDP, HTTP description
     * fetch, SOAP, future HTTP streaming).
     *
     * This scope is never cancelled during the application lifetime. It is the correct
     * owner for Application-scoped network coroutines that must survive VM recreation.
     */
    public val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Application-scoped [NetworkDiscoveryManager].
     *
     * Performs SSDP multicast discovery for UPnP MediaServers on the local network.
     * Requires [WifiManager] for multicast lock acquisition on Android.
     */
    public val discoveryManager: NetworkDiscoveryManager = NetworkDiscoveryManager.create(
        scope = appScope,
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager,
    )

    /**
     * Application-scoped [NetworkSourceCoordinator].
     *
     * Maps [com.voxmachinaaudio.player.network.discovery.DiscoveredDevice] instances
     * from [discoveryManager] into [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]
     * instances. Exposed to [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel] via
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindNetworkCoordinator].
     *
     * **Lazy.** Declared `by lazy` so wiring [ServerEnrollmentDao] via `AppDatabase.getInstance`
     * (the coordinator's second aggregation input) does not force `AppDatabase`
     * construction at [NetworkApplicationModule] construction time — preserves the
     * same lazy-DAO-acquisition discipline this module's own `init` block already
     * documents for [com.voxmachinaaudio.player.network.util.EgressPolicy]'s
     * install (no eager singleton construction at `Application.onCreate`, avoiding
     * the Robolectric collision that fix exists for). First real access is
     * [browseSession]'s `onSessionStart` closure and [MainActivity]'s `bindEngine`-
     * adjacent wiring — both already well after `Application.onCreate` completes.
     */
    public val sourceCoordinator: NetworkSourceCoordinator by lazy {
        NetworkSourceCoordinator.create(
            discoveryManager = discoveryManager,
            scope = appScope,
            enrollmentDao = AppDatabase.getInstance(applicationContext).serverEnrollmentDao(),
            // This module owns both browseSession
            // and sourceCoordinator, so handing the former to the latter here
            // does not invert ownership (browseSession's own onSessionStart still
            // wraps sourceCoordinator.start(), not the other way around).
            browseSession = browseSession,
            // The facade wiring lives at this
            // Application-scoped edge (which already holds applicationContext),
            // not inside network.library — see NetworkSourceCoordinator's own
            // "@param onPositiveCredentialRejection" KDoc.
            onPositiveCredentialRejection = { serverId ->
                ServerEnrollmentFacade.handlePositiveCredentialRejection(applicationContext, serverId)
            },
            // See
            // NetworkSourceCoordinator's own "@param onTrustChanged" KDoc.
            onTrustChanged = { serverId ->
                com.voxmachinaaudio.player.network.trust.TrustChangedRegistry.markTrustChanged(serverId)
            },
            // Live wiring site: every enrolled-server browse page
            // (both lanes) stamps the three-witness store. Threaded from the
            // SAME AppDatabase.getInstance(applicationContext) instance
            // sourceCoordinator's own enrollmentDao param already resolves
            // from, at the identical lazy-first-access point (this whole
            // `by lazy` block's own KDoc "Lazy
            // " paragraph) — no new AppDatabase-construction-order
            // hazard introduced. This wire touches only the NEW witness
            // table; DLNA rows never construct a SubsonicLibrarySource/
            // JellyfinLibrarySource at all, and both native lanes' own
            // browse-page RETURN VALUE is unchanged by stamping (a side
            // effect only) — see NetworkTrackWitnessDao.upsertWitness's own
            // exception-isolation (NetworkTrackWitnessStamp) for why a
            // witness-store failure can never surface as a browse failure.
            witnessDao = AppDatabase.getInstance(applicationContext).networkTrackWitnessDao(),
            // Live wiring site. From this
            // construction on, a witnessed downloads-disabled verdict for
            // an enrolled Subsonic server persists and is read back at the
            // next album fetch. SAME AppDatabase.getInstance(applicationContext)
            // instance as witnessDao/enrollmentDao above (no new
            // construction-order hazard).
            dossierDao = AppDatabase.getInstance(applicationContext).serverEndpointDossierDao(),
        )
    }

    // No Application-scoped Wide-tier opt-in store exists: transcoded network streams
    // are refused absolutely at stream-open.

    /**
     * Application-scoped [StreamHandleRegistry].
     *
     * Maps opaque numeric handles to [com.voxmachinaaudio.player.network.stream.NetworkInputStream]
     * instances. Used by the FFmpeg AVIO bridge ([com.voxmachinaaudio.player.network.stream.StreamHandleBridge])
     * to resolve stream objects from native callbacks without holding JNI global refs.
     *
     * Lazy initialisation: the registry is created on first access and immediately injected
     * into [StreamHandleBridge] so the bridge is ready before any AVIO callbacks arrive.
     * Registration of a stream ([HttpPcmStreamSource.open]) always precedes native AVIO callbacks.
     *
     * Lives on [NetworkApplicationModule] (application-scoped).
     */
    internal val streamHandleRegistry: StreamHandleRegistry by lazy {
        StreamHandleRegistry().also { reg ->
            StreamHandleBridge.setRegistry(reg)
        }
    }

    /**
     * Application-scoped [StreamDiagnosticsPublisher].
     *
     * Emits [com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent] instances
     * from two emitter sites:
     * - [com.voxmachinaaudio.player.network.stream.NetworkInputStream.seek] — emits
     *   [com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent.SeekRangeRequest]
     *   and (on first 200-to-Range transition)
     *   [com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent.SeekUnsupported].
     * - [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline] —
     *   emits [com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent.TranscodingDetected]
     *   or [com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent.TranscodingUnverifiable]
     *   when the transcoding comparator returns a non-Clean verdict, or
     *   [com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent.NumericAttestationContradiction]
     *   when a lone numeric catalog attestation contradicts decode truth and is admitted.
     *
     * Lazy initialisation: created on first access. A single instance lives for the
     * application's lifetime. No production code collects [StreamDiagnosticsPublisher.events]
     * today; the `SourceMigrationOrchestrator` this KDoc once named as primary consumer was
     * never built.
     *
     * App-scoped on [NetworkApplicationModule]; single [SharedFlow] across all
     * network sessions for the app's lifetime. Constructor uses explicit
     * `onBufferOverflow = BufferOverflow.DROP_OLDEST`.
     */
    internal val streamDiagnosticsPublisher: StreamDiagnosticsPublisher by lazy {
        StreamDiagnosticsPublisher()
    }

    /**
     * Session controller owning the discovery lifecycle, two-tier: the generic session tier is separate
     * from the SSDP discovery sub-tier.
     *
     * Native-lane
     * consumers (`PlaybackService`'s network playback collector and
     * `MainActivity`'s `ContentDirectoryBrowse` route, per the discovery
     * sub-tier note below) pass an EXPLICIT `needsDiscovery = false`, holding
     * the session tier alone and leaving the discovery tier untouched — the
     * two tiers rise and fall together ONLY for a DLNA-lane hold, not
     * universally. One internal ordering caveat: this
     * two-tier wiring makes [sourceCoordinator].start() precede
     * [discoveryManager].start() on the session-tier 0→1 edge (it now runs
     * from [onSessionStart], strictly before [onDiscoveryStart] fires).
     * The end state a
     * DLNA-lane consumer observes (both components running once a
     * discovery-needing consumer holds a session) is unchanged; only the
     * internal sequencing within that single acquire is different.
     *
     * On session-tier start the worker:
     * - starts [sourceCoordinator] (idempotent; a passive [discoveryManager]
     *   StateFlow collector with no sockets of its own — deliberately NOT stopped
     *   on session end, so the discovered-source list survives between sessions), and
     * - touches [streamHandleRegistry] to force lazy initialisation and inject the
     *   registry into StreamHandleBridge before any HttpPcmStreamSource.open() —
     *   belt-and-braces: the playback path
     *   ([com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver])
     *   also reaches the registry through this module's lazy accessor, so an
     *   ACTIVE network playback stream never depends on discovery running, and
     * - runs [ServerEnrollmentFacade.ensureWired]
     *   BEFORE [sourceCoordinator] starts — [ensureWired]
     *   itself is the single idempotent EXACTLY-ONCE-per-process guard;
     *   session-tier start, NOT [NetworkApplicationModule]'s own constructor,
     *   is this sweep's wiring home. [com.voxmachinaaudio.player.network.util.EgressPolicy]'s
     *   own KDoc names the exact hazard this dodges: eagerly touching
     *   [AppDatabase.getInstance] at Application-construction time collides
     *   with Robolectric test classes that manage [AppDatabase]'s lifecycle
     *   around their own `@Before`/`@After` (`AppDatabase.resetForTest`'s own
     *   "Illegal connection pointer" account) — every test that merely
     *   constructs the real [com.voxmachinaaudio.player.VoxMachinaApplication]
     *   Application would otherwise race this sweep's background Room open
     *   against an unrelated test's teardown. A UI consumer acquiring a
     *   browse session is a genuine "the user opened network browsing" (or,
     *   in production, "app start" in the ordinary sense — DLNA's own
     *   session-tier already runs on first browse-surface visibility) signal
     *   that no unrelated Robolectric test path reaches incidentally.
     *
     * On the discovery sub-tier's start/stop, [discoveryManager] itself
     * acquires/releases the WiFi multicast lock and starts/stops the SSDP
     * receive loop — NOT bundled into session-tier start/stop. **This is LIVE
     * in production**: `PlaybackService`'s network
     * playback collector and `MainActivity`'s `ContentDirectoryBrowse` route
     * both call `acquire(needsDiscovery = false)` for a native-lane
     * (Subsonic/Jellyfin/Plex) server, holding the session tier without ever
     * touching SSDP or the multicast lock.
     */
    public val browseSession: NetworkBrowseSession by lazy {
        NetworkBrowseSession(
            scope = appScope,
            onSessionStart = {
                // Ordered BEFORE sourceCoordinator.start()/probeLiveness()
                // so the first liveness probe finds providers already registered
                // (avoids a probe race).
                ServerEnrollmentFacade.ensureWired(applicationContext)
                sourceCoordinator.start()
                @Suppress("UNUSED_EXPRESSION")
                streamHandleRegistry
            },
            onSessionStop = {
                // No teardown at this tier today — sourceCoordinator is
                // deliberately not stopped here (see class KDoc above).
            },
            onDiscoveryStart = {
                discoveryManager.start()
            },
            onDiscoveryStop = {
                discoveryManager.stopAndJoin()
            },
            // Consult-not-latch
            // wiring: the worker reads the manager's own truth on every wake,
            // never a locally latched memory of whether onDiscoveryStart last
            // succeeded.
            isDiscoveryRunning = { discoveryManager.isRunning },
        )
    }

    /**
     * Stops all managed network components. [sourceCoordinator] is stopped first to
     * prevent observation of device-list changes during teardown. [discoveryManager]
     * is scope-managed (its coroutine is cancelled when [appScope] is cancelled); this
     * method cancels [sourceCoordinator]'s collection job and clears its source list.
     *
     * Called on process teardown (if applicable). In practice the Android process
     * is killed at Application death; this method exists for test cleanup and
     * future graceful-shutdown paths.
     */
    public fun stop() {
        sourceCoordinator.stop()
        // discoveryManager teardown is session-driven:
        // NetworkBrowseSession calls stopAndJoin() on last-consumer release. As a
        // final backstop, its coroutines are children of appScope and are cancelled
        // when appScope is cancelled, tearing down via the try/finally contract.
    }
}
