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

package com.voxmachinaaudio.player.network.library

import android.util.Log
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerEnrollmentDao
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerGhostCount
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessSweep
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.content.ContentDirectoryClient
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.discovery.DiscoveredDevice
import com.voxmachinaaudio.player.network.discovery.NetworkDiscoveryManager
import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexClientIdentity
import com.voxmachinaaudio.player.network.plex.PlexIdentityHeaders
import com.voxmachinaaudio.player.network.plex.PlexLibrarySource
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import com.voxmachinaaudio.player.network.VoxNetworkModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * App-scoped coordinator that maps [DiscoveredDevice] instances from
 * [NetworkDiscoveryManager] into [NetworkLibrarySource] instances.
 *
 * **Composition point:**
 * [NetworkSourceCoordinator] is the composition point for network library
 * sources. It lives alongside [LibrarySyncManager] as a peer; neither class touches
 * the other. [MusicRepository] is not modified.
 *
 * **Reconciliation contract:**
 * [discoveryManager.discoveredDevices] is a `StateFlow<List<DiscoveredDevice>>` —
 * it emits full-list replacements on every change, not deltas. [reconcile] diffs
 * the incoming list by [DiscoveredDevice.uuid]:
 * - UUID present in current [networkSources] AND incoming devices with an
 *   unchanged controlUrl: no-op (idempotent).
 * - UUID present in both but controlUrl DIVERGED (renumbered server, same
 *   UDN): cancel + rebuild the source through the same remove+add path, so the
 *   fresh control endpoint takes effect instead of wedging on the dead one.
 * - UUID new in incoming devices: create [NetworkLibrarySource] with a child scope
 *   and register it.
 * - UUID in current [networkSources] but absent from incoming devices: cancel the
 *   source's scope (terminates any in-flight [browseTracks] Flow via structured
 *   cancellation) and remove from list.
 *
 * **Scope hierarchy:**
 * [scope] is the coordinator's own scope (typically app-lifetime). Each
 * [NetworkLibrarySource] receives a child scope derived from [scope] via
 * [SupervisorJob]; cancellation of one source does not cancel siblings.
 *
 * **Lifecycle:**
 * Call [start] once after construction to begin collecting from [discoveryManager].
 * Call [stop] to cancel the collection job and clear all sources (e.g. on process
 * teardown or test cleanup). [start] is idempotent — a second call while running
 * is a no-op.
 *
 * @param discoveryManager Supplies the live [DiscoveredDevice] list.
 * @param contentDirectoryClient Shared [ContentDirectoryBrowser] injected into each source.
 * @param scope Coordinator's own coroutine scope (typically app-scoped / process-lifetime).
 * @param enrollmentDao The enrolled-server store, the second aggregation input. `null` in
 *   every test construction site: [serverRows] then degrades to a
 *   pure reflection of [networkSources] (DLNA-only).
 * @param browseSession The application's own [NetworkBrowseSession], threaded
 *   through so [buildEnrolledLibrarySource] can construct a [SubsonicLibrarySource] that
 *   ACTUALLY acquires transfer work around its page fetches. `null` in every
 *   construction site (test constructions, and any
 *   caller that genuinely has no browse session to hand) — [SubsonicLibrarySource]'s own
 *   `browseSession` param already treats `null` as behaviourally safe.
 * @param onPositiveCredentialRejection Positive-rejection trigger wire threaded down to every
 *   [SubsonicLibrarySource] this coordinator constructs. Production default is a no-op;
 *   [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule] supplies
 *   the real [ServerEnrollmentFacade.handlePositiveCredentialRejection][com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.handlePositiveCredentialRejection]
 *   binding (this class deliberately does not import `network.enrollment` itself — the
 *   facade wiring lives at the Application-scoped edge that already holds a [Context][android.content.Context],
 *   mirroring [EgressPolicy][com.voxmachinaaudio.player.network.util.EgressPolicy]'s
 *   own narrow-port-installed-at-the-edge idiom).
 */
public class NetworkSourceCoordinator internal constructor(
    private val discoveryManager: NetworkDiscoveryManager,
    private val contentDirectoryClient: ContentDirectoryBrowser,
    private val scope: CoroutineScope,
    private val enrollmentDao: ServerEnrollmentDao? = null,
    private val browseSession: NetworkBrowseSession? = null,
    private val onPositiveCredentialRejection: suspend (String) -> Unit = {},
    /**
     * Rung 4 trigger wire, threaded straight
     * through to every [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]/
     * [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]
     * this coordinator constructs, mirroring [onPositiveCredentialRejection]'s
     * own construction-order rationale. Production default is a no-op;
     * [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]
     * supplies the real [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry.markTrustChanged]
     * binding.
     */
    private val onTrustChanged: suspend (String) -> Unit = {},
    /**
     * Threaded straight through to
     * every [SubsonicLibrarySource]/[JellyfinLibrarySource] this coordinator
     * constructs, mirroring [browseSession]'s own construction-order
     * discipline. Nullable with a null default.
     */
    private val witnessDao: NetworkTrackWitnessDao? = null,
    /**
     * Threaded straight
     * through to every [SubsonicLibrarySource] this coordinator constructs
     * ONLY (Subsonic-lane-only mechanism: Jellyfin/Plex construction
     * is untouched). Nullable with a null default, mirroring [witnessDao]'s
     * own construction-order discipline (`null` reproduces
     * the behavior without it byte-identically).
     */
    private val dossierDao: ServerEndpointDossierDao? = null,
    /**
     * Injectable liveness-probe function — test seam only. Production default performs
     * the real `ping.view` call ([probeLiveness] KDoc). Overridden in
     * `NetworkSourceCoordinatorTest` to exercise availability state transitions/probe
     * trigger discipline without real network I/O — mirrors this file's own
     * `NoOpFetcher`/`NeverEmitSsdpClient` test-double idiom (constructor-injected fake,
     * not a subclass override, since [SubsonicApiClient] is not `open`).
     */
    private val probeSubsonicReachable: suspend (ServerEnrollmentEntity, SubsonicCredentialProvider) -> Boolean =
        { entity, credential ->
            SubsonicApiClient(entity.hostAuthority, VoxNetworkModule.httpClient).ping(credential)
            true
        },
    /**
     * Injectable Jellyfin liveness-probe function — test seam only, mirrors
     * [probeSubsonicReachable]'s own shape. Production default calls
     * `/System/Info/Public` ([JellyfinApiClient.getSystemInfoPublic]) — the
     * SAME unauthenticated endpoint the Quick
     * Connect capability probe and the pre-enroll confirm round-trip
     * already use as the "server answers" liveness analog
     * (a failed probe never unenrolls). Unlike
     * [probeSubsonicReachable], this probe needs NO [CredentialProviderRegistry]
     * lookup at all — the endpoint is unauthenticated by design, so a
     * Jellyfin row's liveness is never gated on whether a
     * [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider]
     * has been wired for it yet (a stronger position than Subsonic's own
     * credential-absence skip, not a weaker one).
     *
     * [LIVENESS_PROBE_IDENTITY] is a fixed placeholder, deliberately NOT the
     * real per-install [JellyfinDeviceIdentity] (`Build.MODEL` +
     * [com.voxmachinaaudio.player.data.preferences.DeviceIdStore.deviceId] +
     * `BuildConfig.VERSION_NAME`) — this coordinator holds no [android.content.Context]
     * to source those from, and `/System/Info/Public`'s own contract (see
     * [JellyfinApiClient.getSystemInfoPublic] KDoc: "UNAUTHENTICATED, callable
     * pre-enroll") never inspects the `Authorization` header's identity
     * fields for a request it answers unconditionally. The REAL identity,
     * used on every authenticated call this lane makes post-enrollment, is
     * built at the enrollment/credential-provider construction site,
     * never here.
     */
    private val probeJellyfinReachable: suspend (ServerEnrollmentEntity) -> Boolean =
        { entity ->
            JellyfinApiClient(entity.hostAuthority, VoxNetworkModule.httpClient)
                .getSystemInfoPublic(LIVENESS_PROBE_IDENTITY)
            true
        },
    /**
     * Injectable Plex liveness-probe function — test seam only, mirrors
     * [probeJellyfinReachable]'s own shape and rationale. Production default
     * calls `GET /identity` ([PlexApiClient.getIdentity]), the unauthenticated
     * PMS liveness probe; it
     * never unenrolls on failure, availability
     * only. [LIVENESS_PROBE_PLEX_IDENTITY] is the same kind of fixed,
     * non-persisted placeholder [LIVENESS_PROBE_IDENTITY] is — this
     * coordinator holds no [android.content.Context] to source a real
     * per-install [PlexClientIdentity] from, and `/identity` is
     * unauthenticated by design (never inspects the caller's own identity
     * headers).
     */
    private val probePlexReachable: suspend (ServerEnrollmentEntity) -> Boolean =
        { entity ->
            PlexApiClient(entity.hostAuthority, VoxNetworkModule.httpClient)
                .getIdentity(PlexIdentityHeaders.build(LIVENESS_PROBE_PLEX_IDENTITY))
            true
        },
) {

    /** `null` iff [witnessDao] is
     * `null`. */
    private val witnessSweep: NetworkTrackWitnessSweep? = witnessDao?.let { NetworkTrackWitnessSweep(it) }

    private val _networkSources = MutableStateFlow<List<NetworkLibrarySource>>(emptyList())

    /** Live list of [NetworkLibrarySource] instances for all currently-discovered
     * DLNA/UPnP servers, DLNA-only. Native-lane
     *  consumers ([PlaybackViewModel][com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel],
     *  the browse surface) read [serverRows] instead — see that property's KDoc. */
    public val networkSources: StateFlow<List<NetworkLibrarySource>> = _networkSources.asStateFlow()

    /**
     * Two-lifetime aggregation output: `combine()` of [networkSources] (the
     * SSDP discovery flow) with [ServerEnrollmentDao.observeAll] (the enrolled-server
     * store), reconciled by stable serverId into one [LibrarySource]-typed, tri-state-
     * availability-tagged list. See [NetworkServerRow] for the row shape and
     * [ServerAvailability] for the axis.
     *
     * **Enrolled rows** are sourced from [ServerEnrollmentDao.observeAll] alone —
     * never intersected against [networkSources]/the SSDP scan window — so an enrolled
     * server absent from every recent scan (or never SSDP-visible at all, the normal
     * case for a WAN-routed Subsonic box) still renders, never silently pruned.
     *
     * **Zero enrolled rows.** This list is then exactly [networkSources]'s DLNA
     * rows, each wrapped unchanged in a [NetworkServerRow] carrying
     * [ServerAvailability.DISCOVERED_UNENROLLED] — same [NetworkLibrarySource]
     * instances, same order, same identity-comparisons downstream consumers already
     * make by `serverId`. [ServerEnrollmentDaoTest]-adjacent coverage: see
     * `NetworkSourceCoordinatorTest` for the pin.
     *
     * Populated once [start] has begun collecting (mirrors [networkSources]'s own
     * session-gated lifecycle — see [NetworkBrowseSession][com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession]).
     */
    public val serverRows: StateFlow<List<NetworkServerRow>> get() = _serverRows.asStateFlow()
    private val _serverRows = MutableStateFlow<List<NetworkServerRow>>(emptyList())

    /**
     * Liveness overrides keyed by enrolled serverId — `true`/`false` from the most
     * recent [probeLiveness] result for that server; absent key = no probe has
     * completed yet (read as [ServerAvailability.ENROLLED_REACHABLE], the optimistic
     * default — see [probeLiveness] KDoc).
     */
    private val _livenessOverrides = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /**
     * Live count of discovered network sources. Derived from [networkSources].
     * Used by Advanced Diagnostics SSDP row.
     */
    public val networkSourceCountFlow: StateFlow<Int> get() = _networkSourceCount
    private val _networkSourceCount = MutableStateFlow(0)

    @Volatile private var collectionJob: Job? = null
    @Volatile private var serverRowsJob: Job? = null
    @Volatile private var reattachmentJob: Job? = null

    /**
     * Enrolled-`LibrarySource`
     * memoization by `serverId`, adapting [reconcile]'s own stable-anchor
     * discipline (see that method's KDoc) into the enrolled-lane construction
     * path, which would otherwise have [buildEnrolledLibrarySource] rebuild
     * unconditionally on every [serverRowsJob] `combine()` emission.
     *
     * **Divergence key = `(serverId, lane, hostAuthority, friendlyName)`** —
     * the exact [ServerEnrollmentEntity] fields [buildEnrolledLibrarySource]
     * reads (verified at source: `entity.lane`, `entity.hostAuthority`,
     * `entity.serverId`, `entity.friendlyName`, nothing else). Credentials are
     * deliberately NOT in the key — every lane resolves its
     * [CredentialProviderRegistry] lookup live, per collection, never at
     * construction (see [buildEnrolledLibrarySource]'s own KDoc), so a
     * credential edit that leaves `hostAuthority` unchanged needs no cache
     * invalidation.
     *
     * **Concurrency.** Consulted and mutated from inside [buildServerRows],
     * itself called ONLY from the `combine()` collector body running on
     * [serverRowsJob] — a single sequential coroutine, mirroring how
     * [reconcile] itself mutates [_networkSources] without a dedicated lock.
     * [stop] is the one other mutation site (`enrolledSourceCache.clear()`),
     * but it cancels [serverRowsJob] first, so that mutation never overlaps
     * [buildServerRows]'s — no lock is needed because the two writers are
     * never concurrent, not because either runs alone forever.
     */
    private val enrolledSourceCache = mutableMapOf<String, CachedEnrolledSource>()

    /** [enrolledSourceCache] entry — the divergence key alongside the
     *  memoized [LibrarySource] instance it was built from. */
    private data class CachedEnrolledSource(
        val lane: ServerLane,
        val hostAuthority: String,
        val friendlyName: String,
        val source: LibrarySource,
        /** The source's own background-work job, a child of [scope]; cancelled when the entry goes. */
        val sourceJob: Job,
    )

    /**
     * Begins collecting from [NetworkDiscoveryManager.discoveredDevices] and
     * reconciling [networkSources] on each emission, and begins the [serverRows]
     * aggregation (combining [networkSources] with
     * [ServerEnrollmentDao.observeAll]). Idempotent — safe to call multiple times;
     * only one pair of collection jobs is ever active.
     *
     * **Liveness probe trigger (a): "browse surface becomes visible".**
     * [start] is invoked from
     * [NetworkBrowseSession][com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession]'s
     * `onSessionStart` — the session tier's 0→1 consumer edge, i.e. exactly the
     * moment a UI consumer (Streaming sub-tab, ContentDirectoryBrowse route) begins
     * holding a browse session. [probeLiveness] is fired here, once per edge — never
     * on a timer, never per-emission of [serverRows] itself (no background polling).
     */
    public fun start() {
        if (collectionJob?.isActive != true) {
            collectionJob = scope.launch {
                discoveryManager.discoveredDevices.collect { devices ->
                    reconcile(devices)
                }
            }
        }
        if (serverRowsJob?.isActive != true) {
            serverRowsJob = scope.launch {
                val enrolledFlow = enrollmentDao?.observeAll() ?: flowOf(emptyList<ServerEnrollmentEntity>())
                // ghostCount's own reactive input. Absent when
                // witnessDao is null; every row then defaults to its
                // ghostCount = 0 default.
                val ghostCountsFlow = witnessDao?.observeGhostCounts() ?: flowOf(emptyList<ServerGhostCount>())
                combine(
                    _networkSources,
                    enrolledFlow,
                    _livenessOverrides,
                    ghostCountsFlow,
                ) { dlna, enrolled, liveness, ghostCounts ->
                    buildServerRows(dlna, enrolled, liveness, ghostCounts.associate { it.serverId to it.count })
                }
                    .collect { _serverRows.value = it }
            }
        }
        probeLiveness()
        // ServerId-change forced
        // re-resolution. See ServerReattachmentSignal's own class KDoc.
        // Own job field (not folded into collectionJob/serverRowsJob) so a
        // repeated start() call does not double-subscribe.
        val sweep = witnessSweep
        if (sweep != null && reattachmentJob?.isActive != true) {
            reattachmentJob = scope.launch {
                ServerReattachmentSignal.reattached.collect { newServerId ->
                    sweep.sweepAgedOrphans(newServerId)
                }
            }
        }
    }

    /**
     * Cancels the collection jobs and clears all registered sources. Each DLNA
     * source's scope is cancelled, terminating any in-flight
     * [NetworkLibrarySource.browseTracks] flows via structured coroutine
     * cancellation. [serverRows] is cleared too — it is purely derived from
     * [networkSources]/[ServerEnrollmentDao.observeAll], neither of which this
     * class owns past its own collection job.
     */
    public fun stop() {
        collectionJob?.cancel()
        collectionJob = null
        serverRowsJob?.cancel()
        serverRowsJob = null
        reattachmentJob?.cancel()
        reattachmentJob = null
        val current = _networkSources.value
        current.forEach { it.scope.cancel() }
        _networkSources.value = emptyList()
        _serverRows.value = emptyList()
        enrolledSourceCache.values.forEach { it.sourceJob.cancel() }
        enrolledSourceCache.clear()
    }

    /**
     * Reconciles the two-lifetime aggregation: [dlna] rows carry
     * [ServerAvailability.DISCOVERED_UNENROLLED] unconditionally (SSDP presence in
     * [networkSources] IS the DLNA lane's only liveness signal: this branch
     * is a pure wrap when [enrolled] is empty). [enrolled] rows are built into a
     * [LibrarySource] via [buildEnrolledLibrarySource] and tagged
     * [ServerAvailability.ENROLLED_REACHABLE]/[ServerAvailability.ENROLLED_UNREACHABLE]
     * from [liveness] ([enrolled] is never intersected against [dlna] or any
     * scan window; a row absent from [liveness] entirely — no probe has completed —
     * defaults optimistic-reachable, never unreachable-by-absence).
     *
     * **Dual-mouth disambiguation (functional floor).**
     * A row is [NetworkServerRow.dualMouthAmbiguous] when its `friendlyName` is also
     * carried by a row of the OTHER origin (a DLNA-discovered name colliding with an
     * enrolled name): simple exact-string collision, no coalescence heuristic
     * (this is presence-of-ambiguity detection, not identity merging).
     */
    private fun buildServerRows(
        dlna: List<NetworkLibrarySource>,
        enrolled: List<ServerEnrollmentEntity>,
        liveness: Map<String, Boolean>,
        ghostCounts: Map<String, Int> = emptyMap(),
    ): List<NetworkServerRow> {
        val dlnaNames = dlna.map { it.friendlyName }.toSet()
        val enrolledNames = enrolled.map { it.friendlyName }.toSet()
        val ambiguousNames = dlnaNames intersect enrolledNames

        val dlnaRows = dlna.map { source ->
            NetworkServerRow(
                source = source,
                availability = ServerAvailability.DISCOVERED_UNENROLLED,
                lane = null,
                dualMouthAmbiguous = source.friendlyName in ambiguousNames,
            )
        }
        // Evict cache entries for any
        // serverId no longer in the enrolled list (mirrors reconcile()'s own
        // departure handling).
        val enrolledIds = enrolled.map { it.serverId }.toSet()
        enrolledSourceCache.entries.filter { it.key !in enrolledIds }.forEach { gone ->
            gone.value.sourceJob.cancel()
            enrolledSourceCache.remove(gone.key)
        }
        val enrolledRows = enrolled.mapNotNull { entity ->
            val source = memoizedEnrolledLibrarySource(entity) ?: return@mapNotNull null
            val availability = if (liveness[entity.serverId] == false) {
                ServerAvailability.ENROLLED_UNREACHABLE
            } else {
                ServerAvailability.ENROLLED_REACHABLE
            }
            NetworkServerRow(
                source = source,
                availability = availability,
                lane = entity.lane,
                dualMouthAmbiguous = entity.friendlyName in ambiguousNames,
                ghostCount = ghostCounts[entity.serverId] ?: 0,
            )
        }
        return dlnaRows + enrolledRows
    }

    /**
     * The memoized front door to
     * [buildEnrolledLibrarySource]. Returns the cached instance untouched on
     * an unchanged divergence key (`serverId`, [ServerEnrollmentEntity.lane],
     * [ServerEnrollmentEntity.hostAuthority], [ServerEnrollmentEntity.friendlyName]);
     * rebuilds and re-caches only on divergence — see [enrolledSourceCache]'s
     * own KDoc for the full rationale. Without memoization,
     * `buildServerRows`'s `enrolled.mapNotNull { }` would call
     * [buildEnrolledLibrarySource] directly, constructing a brand-new
     * [LibrarySource] (and API client) on EVERY [serverRowsJob] `combine()`
     * emission even when [entity] was byte-identical to the previous one —
     * the load-bearing defect in the `getAlbum.view` runaway loop.
     */
    private fun memoizedEnrolledLibrarySource(entity: ServerEnrollmentEntity): LibrarySource? {
        val cached = enrolledSourceCache[entity.serverId]
        if (cached != null &&
            cached.lane == entity.lane &&
            cached.hostAuthority == entity.hostAuthority &&
            cached.friendlyName == entity.friendlyName
        ) {
            return cached.source
        }
        // A rebuilt source replaces the old one: the old one's background work ends with it.
        cached?.sourceJob?.cancel()
        val sourceJob = SupervisorJob(scope.coroutineContext[Job])
        val source = buildEnrolledLibrarySource(entity, CoroutineScope(scope.coroutineContext + sourceJob))
        if (source == null) {
            sourceJob.cancel()
            return null
        }
        enrolledSourceCache[entity.serverId] = CachedEnrolledSource(
            lane = entity.lane,
            hostAuthority = entity.hostAuthority,
            friendlyName = entity.friendlyName,
            source = source,
            sourceJob = sourceJob,
        )
        return source
    }

    /**
     * Builds the [LibrarySource] for one enrolled row: the coordinator/session layer picks the
     * LibrarySource implementation. [ServerLane.SUBSONIC] ([SubsonicLibrarySource]),
     * [ServerLane.JELLYFIN] ([JellyfinLibrarySource], whose sole construction site is
     * this method) and [ServerLane.PLEX] ([PlexLibrarySource]) all have built
     * [LibrarySource] implementations.
     * No lane returns `null` here; every enrolled row of
     * every lane this coordinator knows about surfaces with real browse
     * capability.
     *
     * **Transfer work.** [browseSession] (this coordinator's
     * own constructor param, threaded down from [NetworkApplicationModule][com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule] —
     * see this class's own KDoc "@param browseSession") is now passed straight through
     * to [SubsonicLibrarySource]'s/[JellyfinLibrarySource]'s constructor. [NetworkApplicationModule] owns BOTH
     * `browseSession` and `sourceCoordinator` and constructs the latter with a
     * reference to the former, so no ownership inversion results — this coordinator
     * still never constructs or manages [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession]
     * itself, it only forwards the one it was given. `null` in every test construction
     * site remains behaviourally safe per [SubsonicLibrarySource]'s/[JellyfinLibrarySource]'s
     * own KDoc.
     *
     * **[JellyfinLibrarySource] construction — same discipline as the Subsonic
     * branch.** [JellyfinApiClient] is built on [VoxNetworkModule.httpClient] (
     * the guarded client) from [ServerEnrollmentEntity.hostAuthority] alone;
     * [JellyfinLibrarySource] resolves its own [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider]
     * fresh, per collection, via [CredentialProviderRegistry] — this class never
     * holds or constructs a credential provider reference itself (mirrors the
     * Subsonic branch's own "coordinator never touches credential material"
     * posture).
     */
    private fun buildEnrolledLibrarySource(entity: ServerEnrollmentEntity, sourceScope: CoroutineScope): LibrarySource? =
        when (entity.lane) {
            ServerLane.SUBSONIC -> SubsonicLibrarySource(
                client = SubsonicApiClient(entity.hostAuthority, VoxNetworkModule.httpClient),
                serverId = entity.serverId,
                friendlyName = entity.friendlyName,
                browseSession = browseSession,
                onPositiveCredentialRejection = onPositiveCredentialRejection,
                onTrustChanged = onTrustChanged,
                witnessDao = witnessDao,
                dossierDao = dossierDao,
                probeScope = sourceScope,
            )
            ServerLane.JELLYFIN -> JellyfinLibrarySource(
                client = JellyfinApiClient(entity.hostAuthority, VoxNetworkModule.httpClient),
                serverId = entity.serverId,
                friendlyName = entity.friendlyName,
                browseSession = browseSession,
                onPositiveCredentialRejection = onPositiveCredentialRejection,
                onTrustChanged = onTrustChanged,
                witnessDao = witnessDao,
            )
            // Same discipline as the Subsonic/
            // Jellyfin branches: PlexApiClient built on VoxNetworkModule.httpClient
            // (the guarded client) from ServerEnrollmentEntity.hostAuthority
            // alone; PlexLibrarySource resolves its own PlexCredentialProvider
            // fresh, per collection, via CredentialProviderRegistry.
            ServerLane.PLEX -> PlexLibrarySource(
                client = PlexApiClient(entity.hostAuthority, VoxNetworkModule.httpClient),
                serverId = entity.serverId,
                friendlyName = entity.friendlyName,
                browseSession = browseSession,
                onPositiveCredentialRejection = onPositiveCredentialRejection,
                witnessDao = witnessDao,
                dossierDao = dossierDao,
                probeScope = sourceScope,
            )
        }

    /**
     * On-demand liveness probe: `ping.view` through
     * [SubsonicApiClient], fired ONLY from [start] (browse-surface-becomes-visible,
     * the session tier's 0→1 edge) and from the public manual-refresh entry point
     * ([MainActivity][com.voxmachinaaudio.player.MainActivity]'s `onRescan`
     * wiring calls this alongside `discoveryManager.rescan()`) — **never** on a
     * timer, never per-[serverRows]-emission. One-shot [ServerEnrollmentDao.all]
     * snapshot (not the reactive [ServerEnrollmentDao.observeAll] [serverRows]
     * itself already collects) — this method's own KDoc on that DAO names it for
     * exactly this "non-reactive caller" role.
     *
     * **Deliberately does NOT acquire transfer work.** The transfer-tier sites are
     * `SubsonicLibrarySource.browseTracks` page fetches and enrollment-time probes
     * (auth ladder, search3 probe); this liveness ping is a DIFFERENT probe,
     * so it rides the browse-session tier instead: probes
     * run under the existing browse-session tier, with no separate FGS declaration.
     * Calling [start] already establishes that the caller holds a session — this
     * method itself performs no `acquire`/`acquireTransfer` of any kind.
     *
     * **Credential absence — defensive, not an error.** A server
     * enrolled before the credential-entry facade has wired
     * a [SubsonicCredentialProvider] into [CredentialProviderRegistry] is skipped
     * silently — its [ServerAvailability] is left exactly as [_livenessOverrides]
     * already has it (defaults to [ServerAvailability.ENROLLED_REACHABLE], the
     * optimistic default; never flipped to unreachable on a MISSING credential,
     * only on a PROVEN failed probe).
     *
     * Fire-and-forget: launches one child coroutine per enrolled Subsonic/
     * Jellyfin/Plex server in [scope] (application-scoped, [SupervisorJob]-
     * rooted — one server's probe failure/exception cannot cancel a
     * sibling's).
     */
    public fun probeLiveness() {
        val dao = enrollmentDao ?: return
        scope.launch {
            dao.all().forEach { entity ->
                when (entity.lane) {
                    ServerLane.SUBSONIC -> launch { probeOneSubsonic(entity) }
                    ServerLane.JELLYFIN -> launch { probeOneJellyfin(entity) }
                    ServerLane.PLEX -> launch { probeOnePlex(entity) }
                }
            }
        }
    }

    private suspend fun probeOneSubsonic(entity: ServerEnrollmentEntity) {
        val credential = CredentialProviderRegistry.lookup(entity.serverId) as? SubsonicCredentialProvider
            ?: return
        val wasUnreachable = _livenessOverrides.value[entity.serverId] == false
        val reachable = try {
            probeSubsonicReachable(entity, credential)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "probeLiveness: Subsonic ping failed for server=${entity.serverId}")
            false
        }
        _livenessOverrides.update { it + (entity.serverId to reachable) }
        maybeSweepOnReconnect(entity.serverId, wasUnreachable, reachable)
    }

    /**
     * Reconnect-edge sweep trigger; see
     * [NetworkTrackWitnessSweep]'s own class KDoc. Fires
     * [NetworkTrackWitnessSweep.sweepAgedOrphans] ONLY on the
     * UNREACHABLE→REACHABLE edge (never on every probe — a server that was
     * already reachable, or stays unreachable, has nothing new to sweep) and
     * only when a witness store is actually wired ([witnessSweep] null in
     * a construction that wires none). Fire-and-forget on [scope]
     * — a probe caller (this function, [probeLiveness]'s own child-coroutine
     * fan-out) never blocks on the sweep's own Room I/O.
     *
     * **Cold-start edge-miss (a known limitation, not a
     * defect).** [_livenessOverrides] is an in-memory map that resets to
     * empty on every process start — a server that was UNREACHABLE at the
     * moment of the previous process's teardown is, from this fresh
     * process's perspective, simply "no probe result yet" (absent key), not
     * "known unreachable." The FIRST post-restart probe for that server
     * therefore reads `wasUnreachable = false` regardless of the server's
     * actual prior state, so a genuinely-still-down-then-recovered server
     * observed reachable on this first probe does NOT fire the reconnect-edge
     * sweep — there was no in-memory "was unreachable" fact for this process
     * to have observed the transition FROM. This self-heals structurally,
     * never requiring a dedicated fix: [markObservedAbsent][com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessSweep.markObservedAbsent]
     * (trigger 1) still clocks/ghosts any row a live scrobble/browse call
     * observes absent regardless of this edge, and the very NEXT flap
     * (reachable → unreachable → reachable again, all within THIS process's
     * lifetime) fires the sweep normally once an in-memory prior state
     * actually exists to compare against.
     */
    private fun maybeSweepOnReconnect(serverId: String, wasUnreachable: Boolean, nowReachable: Boolean) {
        val sweep = witnessSweep ?: return
        if (wasUnreachable && nowReachable) {
            scope.launch { sweep.sweepAgedOrphans(serverId) }
        }
    }

    /**
     * [ServerLane.JELLYFIN] sibling of [probeOneSubsonic] — no credential-registry
     * gate (see [probeJellyfinReachable] KDoc: `/System/Info/Public` is
     * unauthenticated). A thrown failure of ANY kind (network error, malformed
     * envelope, timeout) flips the row [ServerAvailability.ENROLLED_UNREACHABLE] —
     * never unenrolls, exactly as the Subsonic branch.
     */
    private suspend fun probeOneJellyfin(entity: ServerEnrollmentEntity) {
        val wasUnreachable = _livenessOverrides.value[entity.serverId] == false
        val reachable = try {
            probeJellyfinReachable(entity)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "probeLiveness: Jellyfin /System/Info/Public failed for server=${entity.serverId}")
            false
        }
        _livenessOverrides.update { it + (entity.serverId to reachable) }
        maybeSweepOnReconnect(entity.serverId, wasUnreachable, reachable)
    }

    /**
     * [ServerLane.PLEX] sibling of [probeOneSubsonic]/[probeOneJellyfin] —
     * No credential-registry gate (see
     * [probePlexReachable] KDoc: `/identity` is unauthenticated). A thrown
     * failure of ANY kind flips the row [ServerAvailability.ENROLLED_UNREACHABLE] —
     * never unenrolls, exactly as both sibling branches.
     */
    private suspend fun probeOnePlex(entity: ServerEnrollmentEntity) {
        val wasUnreachable = _livenessOverrides.value[entity.serverId] == false
        val reachable = try {
            probePlexReachable(entity)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "probeLiveness: Plex /identity failed for server=${entity.serverId}")
            false
        }
        _livenessOverrides.update { it + (entity.serverId to reachable) }
        maybeSweepOnReconnect(entity.serverId, wasUnreachable, reachable)
    }

    /**
     * Diffs [devices] against the current [networkSources] list and applies the
     * minimal set of add/remove operations. Called on every [StateFlow] emission
     * from [NetworkDiscoveryManager.discoveredDevices].
     *
     * This function is internal for testing; production callers go through [start].
     */
    internal fun reconcile(devices: List<DiscoveredDevice>) {
        val current = _networkSources.value.toMutableList()
        val devicesByUuid = devices.associateBy { it.uuid }

        // Remove sources whose server is no longer present — OR whose control
        // endpoint diverged: a renumbered server (same UDN, new LOCATION
        // via mergeDevice) would otherwise keep its dead controlUrl forever,
        // because deadline refreshes keep the prune from ever firing. A diverged
        // source is cancelled here and rebuilt by the add loop below (its UUID
        // is no longer among the retained ids) — the same remove+add path as a
        // departure, identity stays UUID-keyed.
        val toRemove = current.filter { source ->
            val device = devicesByUuid[source.serverId]
            device == null || device.controlUrl != source.controlUrl
        }
        toRemove.forEach { source ->
            source.scope.cancel()
            current.remove(source)
        }

        val existingIds = current.map { it.serverId }.toSet()
        devices
            .filter { it.uuid !in existingIds }
            .forEach { device ->
                val sourceScope = CoroutineScope(scope.coroutineContext + SupervisorJob())
                val source = NetworkLibrarySource(
                    serverId = device.uuid,
                    friendlyName = device.friendlyName,
                    controlUrl = device.controlUrl,
                    contentDirectoryClient = contentDirectoryClient,
                    scope = sourceScope,
                )
                current.add(source)
            }

        val updated = current.toList()
        _networkSources.value = updated
        _networkSourceCount.value = updated.size
    }

    public companion object {

        private const val TAG = "NetworkSourceCoordinator"

        /** See [probeJellyfinReachable] KDoc — a fixed, non-persisted placeholder
         *  identity used ONLY for the unauthenticated `/System/Info/Public`
         *  liveness ping; never the real per-install identity. */
        private val LIVENESS_PROBE_IDENTITY = JellyfinDeviceIdentity(
            deviceModel = "VoxMachina",
            deviceId = "liveness-probe",
            versionName = "liveness-probe",
        )

        /** See [probePlexReachable] KDoc — [LIVENESS_PROBE_IDENTITY]'s own
         *  Plex-lane twin. */
        private val LIVENESS_PROBE_PLEX_IDENTITY = PlexClientIdentity(
            clientIdentifier = "liveness-probe",
            deviceName = "VoxMachina",
            platformVersion = "liveness-probe",
            versionName = "liveness-probe",
        )

        /**
         * Production factory for [NetworkSourceCoordinator].
         *
         * Constructs the coordinator using the same [scope] that owns the
         * [discoveryManager] — this guarantees the coordinator is torn down when
         * the parent scope is cancelled (typically `viewModelScope` or application
         * process lifetime, matching [NetworkDiscoveryManager.create] wiring).
         *
         * @param discoveryManager Already-constructed discovery manager.
         * @param scope The scope in which the coordinator's collection job runs.
         *   Must outlive all [NetworkLibrarySource] pagination operations.
         * @param enrollmentDao The enrolled-server
         *   store feeding [serverRows]. `null` retains DLNA-only behaviour.
         * @param browseSession See class KDoc "@param browseSession".
         * @param onPositiveCredentialRejection See class KDoc "@param onPositiveCredentialRejection".
         * @param witnessDao See the primary constructor's own KDoc. `null` retains
         *   the behaviour without it.
         * @param dossierDao See the primary
         *   constructor's own KDoc. `null` retains the behaviour without it.
         */
        public fun create(
            discoveryManager: NetworkDiscoveryManager,
            scope: CoroutineScope,
            enrollmentDao: ServerEnrollmentDao? = null,
            browseSession: NetworkBrowseSession? = null,
            onPositiveCredentialRejection: suspend (String) -> Unit = {},
            /** See the primary constructor's own KDoc. */
            onTrustChanged: suspend (String) -> Unit = {},
            witnessDao: NetworkTrackWitnessDao? = null,
            dossierDao: ServerEndpointDossierDao? = null,
        ): NetworkSourceCoordinator = NetworkSourceCoordinator(
            discoveryManager = discoveryManager,
            contentDirectoryClient = ContentDirectoryClient(),
            scope = scope,
            browseSession = browseSession,
            onPositiveCredentialRejection = onPositiveCredentialRejection,
            onTrustChanged = onTrustChanged,
            enrollmentDao = enrollmentDao,
            witnessDao = witnessDao,
            dossierDao = dossierDao,
        )
    }
}
