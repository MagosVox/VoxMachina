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

import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerEnrollmentDao
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerGhostCount
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessSweep
import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.content.ContentDirectoryClient
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.discovery.DeviceDescriptionFetcher
import com.voxmachinaaudio.player.network.discovery.DiscoveredDevice
import com.voxmachinaaudio.player.network.discovery.NetworkDiscoveryManager
import com.voxmachinaaudio.player.network.discovery.NoOpMulticastLockProvider
import com.voxmachinaaudio.player.network.discovery.SsdpClient
import com.voxmachinaaudio.player.network.discovery.SsdpEvent
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [NetworkSourceCoordinator].
 *
 * Gate 2 mandatory paths per Amendment AD:
 * - registers new NetworkLibrarySource on DiscoveredDevice add
 * - unregisters NetworkLibrarySource on DiscoveredDevice remove
 * - does not duplicate source on re-announced UUID
 * - cancels in-flight browseTracks flow when source removed mid-pagination
 *
 * [NetworkSourceCoordinator.reconcile] is exercised directly for deterministic
 * control — the [NetworkDiscoveryManager] instance is created via [createForTest]
 * with a [NeverEmitSsdpClient] to avoid multicast socket usage in tests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkSourceCoordinatorTest {

    // -------------------------------------------------------------------------
    // Test doubles
    // -------------------------------------------------------------------------

    /** SSDP client that never emits — avoids multicast socket usage in tests. */
    private class NeverEmitSsdpClient : SsdpClient() {
        private val _responses = MutableSharedFlow<SsdpEvent>()
        override val responses: Flow<SsdpEvent> = _responses
        override fun close() = Unit
    }

    /**
     * DeviceDescriptionFetcher that never makes HTTP calls — safe to construct in
     * unit tests without triggering [VoxNetworkModule] lazy initialization.
     */
    private class NoOpFetcher : DeviceDescriptionFetcher(
        httpClient = OkHttpClient(),
    ) {
        override suspend fun fetch(usn: String, location: String): DiscoveredDevice? = null
    }

    /**
     * [ContentDirectoryBrowser] whose browse suspends indefinitely to simulate
     * an in-flight pagination call. Cancelled when the source scope is cancelled.
     */
    private class BlockingContentDirectoryBrowser : ContentDirectoryBrowser {
        val browseCallCount = AtomicInteger(0)

        override suspend fun browse(
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ): BrowseOutcome {
            browseCallCount.incrementAndGet()
            kotlinx.coroutines.suspendCancellableCoroutine<Nothing> { }
        }
    }

    /**
     * Minimal in-memory [ServerEnrollmentDao] fake for R-G1-3 aggregation coverage
     * (Native Tongues G1 Gate C). [observeAll]/[all] are the only two methods
     * [NetworkSourceCoordinator] calls; the rest are unused by the coordinator and
     * throw if ever hit, so a future accidental call surfaces loudly.
     */
    private class FakeServerEnrollmentDao : ServerEnrollmentDao {
        private val _rows = MutableStateFlow<List<ServerEnrollmentEntity>>(emptyList())

        fun setRows(rows: List<ServerEnrollmentEntity>) {
            _rows.value = rows
        }

        override fun observeAll(): Flow<List<ServerEnrollmentEntity>> = _rows

        override suspend fun all(): List<ServerEnrollmentEntity> = _rows.value

        override suspend fun byServerId(serverId: String): ServerEnrollmentEntity? =
            _rows.value.firstOrNull { it.serverId == serverId }

        override suspend fun enroll(entity: ServerEnrollmentEntity) {
            throw UnsupportedOperationException("not used by NetworkSourceCoordinator")
        }

        override suspend fun updateHostAuthority(serverId: String, hostAuthority: String) {
            throw UnsupportedOperationException("not used by NetworkSourceCoordinator")
        }

        override suspend fun unenroll(serverId: String) {
            throw UnsupportedOperationException("not used by NetworkSourceCoordinator")
        }

        override suspend fun setNeedsCredentials(serverId: String, value: Boolean) {
            throw UnsupportedOperationException("not used by NetworkSourceCoordinator")
        }

        override suspend fun setCredentialRejected(serverId: String, value: Boolean) {
            throw UnsupportedOperationException("not used by NetworkSourceCoordinator")
        }

        override fun byHostAuthorityAndLaneBlocking(
            hostAuthority: String,
            lane: ServerLane,
        ): List<ServerEnrollmentEntity> =
            _rows.value.filter { it.hostAuthority == hostAuthority && it.lane == lane }

        override fun isEnrolledHostAuthorityBlocking(hostAuthority: String): Boolean =
            _rows.value.any { it.hostAuthority == hostAuthority }

        override fun existsAnyEnrolledForLaneBlocking(lane: ServerLane): Boolean =
            throw UnsupportedOperationException("not used by NetworkSourceCoordinator")
    }

    /**
     * Rite of the Steadied Tongue — anti-78/s regression pin. [FakeNetworkTrackWitnessDao.observeGhostCounts]
     * returns a one-shot `flowOf(...)` snapshot, not a reactive source, so it
     * cannot simulate the real defect's [NetworkTrackWitnessDao.observeGhostCounts]
     * Room `InvalidationTracker` re-emission burst. This double delegates
     * every other [NetworkTrackWitnessDao] method to a real [FakeNetworkTrackWitnessDao]
     * and substitutes a caller-controlled [MutableStateFlow] for [observeGhostCounts]
     * — driving it through N distinct values reproduces the "table write fires
     * on every stamp, ghostCounts flow re-emits" half of the loop chain
     * without needing real Room/Robolectric.
     */
    private class BurstyGhostCountsWitnessDao(
        private val delegate: FakeNetworkTrackWitnessDao = FakeNetworkTrackWitnessDao(),
    ) : NetworkTrackWitnessDao by delegate {
        val ghostCounts = MutableStateFlow<List<ServerGhostCount>>(emptyList())
        override fun observeGhostCounts(): Flow<List<ServerGhostCount>> = ghostCounts
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun makeDevice(
        uuid: String = "uuid-server-1",
        controlUrl: String = "http://192.168.1.1/ContentDirectory/control",
        friendlyName: String = "Test Server ($uuid)",
    ): DiscoveredDevice = DiscoveredDevice(
        uuid = uuid,
        location = "http://192.168.1.1/description.xml",
        friendlyName = friendlyName,
        manufacturer = null,
        controlUrl = controlUrl,
    )

    private fun makeEnrollment(
        serverId: String = "server-1",
        hostAuthority: String = "https://nas.example.com:4040",
        friendlyName: String = "Enrolled Server ($serverId)",
        lane: ServerLane = ServerLane.SUBSONIC,
    ): ServerEnrollmentEntity = ServerEnrollmentEntity(
        serverId = serverId,
        lane = lane,
        hostAuthority = hostAuthority,
        friendlyName = friendlyName,
        createdAt = 0L,
    )

    private fun makeCoordinator(
        scope: CoroutineScope,
        client: ContentDirectoryBrowser = BlockingContentDirectoryBrowser(),
        enrollmentDao: ServerEnrollmentDao? = null,
        probeSubsonicReachable: (suspend (ServerEnrollmentEntity, SubsonicCredentialProvider) -> Boolean)? = null,
        probeJellyfinReachable: (suspend (ServerEnrollmentEntity) -> Boolean)? = null,
        // Native Tongues G4 Gate C — [probeSubsonicReachable]/[probeJellyfinReachable]'s
        // own Plex-lane twin override, same "omit falls through to the
        // constructor's real production default" discipline.
        probePlexReachable: (suspend (ServerEnrollmentEntity) -> Boolean)? = null,
        // Gate C Veritas W-C3 — threaded through so a test can construct the
        // coordinator with a REAL (non-null) witness DAO and prove the two
        // production sweep trigger wires (maybeSweepOnReconnect's probe edge,
        // ServerReattachmentSignal's collector) actually fire, exercising the
        // real NetworkSourceCoordinator subscription code rather than a
        // reimplementation of it.
        witnessDao: com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao? = null,
    ): NetworkSourceCoordinator {
        val mgr = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = NeverEmitSsdpClient(),
            fetcher = NoOpFetcher(),
            lockProvider = NoOpMulticastLockProvider(),
        )
        // Both probe params are omitted (rather than passed explicitly as
        // null) when the caller supplies no override, so a test that wants
        // to exercise NetworkSourceCoordinator's own REAL production default
        // (real SubsonicApiClient/JellyfinApiClient construction path) still
        // can — passing an explicit null would override the constructor's
        // own default value instead of falling through to it.
        return when {
            probePlexReachable != null && probeSubsonicReachable != null && probeJellyfinReachable != null -> NetworkSourceCoordinator(
                discoveryManager = mgr,
                contentDirectoryClient = client,
                scope = scope,
                enrollmentDao = enrollmentDao,
                probeSubsonicReachable = probeSubsonicReachable,
                probeJellyfinReachable = probeJellyfinReachable,
                probePlexReachable = probePlexReachable,
                witnessDao = witnessDao,
            )
            probePlexReachable != null -> NetworkSourceCoordinator(
                discoveryManager = mgr,
                contentDirectoryClient = client,
                scope = scope,
                enrollmentDao = enrollmentDao,
                probePlexReachable = probePlexReachable,
                witnessDao = witnessDao,
            )
            probeSubsonicReachable != null && probeJellyfinReachable != null -> NetworkSourceCoordinator(
                discoveryManager = mgr,
                contentDirectoryClient = client,
                scope = scope,
                enrollmentDao = enrollmentDao,
                probeSubsonicReachable = probeSubsonicReachable,
                probeJellyfinReachable = probeJellyfinReachable,
                witnessDao = witnessDao,
            )
            probeSubsonicReachable != null -> NetworkSourceCoordinator(
                discoveryManager = mgr,
                contentDirectoryClient = client,
                scope = scope,
                enrollmentDao = enrollmentDao,
                probeSubsonicReachable = probeSubsonicReachable,
                witnessDao = witnessDao,
            )
            probeJellyfinReachable != null -> NetworkSourceCoordinator(
                discoveryManager = mgr,
                contentDirectoryClient = client,
                scope = scope,
                enrollmentDao = enrollmentDao,
                probeJellyfinReachable = probeJellyfinReachable,
                witnessDao = witnessDao,
            )
            else -> NetworkSourceCoordinator(
                discoveryManager = mgr,
                contentDirectoryClient = client,
                scope = scope,
                enrollmentDao = enrollmentDao,
                witnessDao = witnessDao,
            )
        }
    }

    // Native Tongues G1 — CredentialProviderRegistry is a process-wide singleton
    // (house lesson: every touching test resets it in @Before, or a leaked
    // registration from another test class bleeds into this one under whole-suite
    // runs — memory/MEMORY.md "process-wide object singletons demand
    // resetForTest()").
    @Before
    fun resetCredentialRegistry() {
        CredentialProviderRegistry.resetForTest()
        // Gate C Veritas W-C2/W-C3 — both process-wide singletons a
        // witness-DAO-carrying coordinator test can now touch.
        NetworkTrackWitnessSweep.resetForTest()
        ServerReattachmentSignal.resetForTest()
    }

    @After
    fun clearCredentialRegistry() {
        CredentialProviderRegistry.resetForTest()
        NetworkTrackWitnessSweep.resetForTest()
        ServerReattachmentSignal.resetForTest()
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `registers new NetworkLibrarySource on DiscoveredDevice add`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val coordinator = makeCoordinator(scope)

        assertEquals(0, coordinator.networkSources.value.size)

        coordinator.reconcile(listOf(makeDevice("uuid-1"), makeDevice("uuid-2")))

        val sources = coordinator.networkSources.value
        assertEquals(2, sources.size)
        assertTrue(sources.any { it.serverId == "uuid-1" })
        assertTrue(sources.any { it.serverId == "uuid-2" })

        scope.cancel()
    }

    @Test
    fun `unregisters NetworkLibrarySource on DiscoveredDevice remove`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val coordinator = makeCoordinator(scope)

        coordinator.reconcile(listOf(makeDevice("uuid-1"), makeDevice("uuid-2")))
        assertEquals(2, coordinator.networkSources.value.size)

        // Remove uuid-2 by sending a list with only uuid-1.
        coordinator.reconcile(listOf(makeDevice("uuid-1")))

        val sources = coordinator.networkSources.value
        assertEquals(1, sources.size)
        assertEquals("uuid-1", sources[0].serverId)

        scope.cancel()
    }

    @Test
    fun `does not duplicate source on re-announced UUID`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val coordinator = makeCoordinator(scope)

        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        assertEquals(1, coordinator.networkSources.value.size)

        // Re-announce the same UUID — StateFlow re-emission with identical device.
        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        assertEquals(
            "re-announced UUID must not create a duplicate",
            1,
            coordinator.networkSources.value.size,
        )

        // And again — idempotent on repeated re-announcements.
        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        assertEquals(1, coordinator.networkSources.value.size)

        scope.cancel()
    }

    @Test
    fun `renumbered server -- same UUID new controlUrl -- rebuilds the source through remove+add`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        // R-4: a server restart on a new port keeps the UDN but moves the
        // control endpoint. Without the rebuild, the retained source keeps its
        // dead controlUrl forever (deadline refreshes keep prune from firing).
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val coordinator = makeCoordinator(scope)

        coordinator.reconcile(
            listOf(makeDevice("uuid-1", controlUrl = "http://192.168.1.1:8200/cd/control")),
        )
        val original = coordinator.networkSources.value.single()
        assertTrue(original.scope.isActive)

        coordinator.reconcile(
            listOf(makeDevice("uuid-1", controlUrl = "http://192.168.1.1:8895/cd/control")),
        )

        val rebuilt = coordinator.networkSources.value.single()
        assertEquals("identity stays UUID-keyed", "uuid-1", rebuilt.serverId)
        assertTrue("diverged source must be a fresh instance", rebuilt !== original)
        assertEquals("http://192.168.1.1:8895/cd/control", rebuilt.controlUrl)
        assertFalse(
            "old source's scope must be cancelled (in-flight pagination terminated)",
            original.scope.isActive,
        )

        scope.cancel()
    }

    @Test
    fun `unchanged controlUrl on re-announce leaves the source untouched -- no churn`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val coordinator = makeCoordinator(scope)

        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        val original = coordinator.networkSources.value.single()

        coordinator.reconcile(listOf(makeDevice("uuid-1")))

        assertTrue(
            "unchanged device must keep the SAME source instance (R-4 no-churn)",
            coordinator.networkSources.value.single() === original,
        )
        assertTrue(original.scope.isActive)

        scope.cancel()
    }

    @Test
    fun `cancels in-flight browseTracks flow when source removed mid-pagination`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val blockingClient = BlockingContentDirectoryBrowser()
        val coordinator = makeCoordinator(scope, client = blockingClient)

        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        val source = coordinator.networkSources.value.first()
        assertTrue("source scope must be active before removal", source.scope.isActive)

        // Start an in-flight browseTracks call on the source's scope.
        val browseJob = source.scope.launch {
            source.browseTracks(containerId = "0").collect {
                // Never reaches here — browse suspends indefinitely.
            }
        }
        advanceUntilIdle()

        // Verify browse was started.
        assertEquals(1, blockingClient.browseCallCount.get())

        // Remove the server — reconcile must cancel the source's scope.
        coordinator.reconcile(emptyList())
        advanceUntilIdle()

        assertEquals(0, coordinator.networkSources.value.size)
        assertFalse(
            "source scope must be cancelled after removal",
            source.scope.isActive,
        )
        assertFalse(
            "in-flight browse job must be cancelled via structured cancellation",
            browseJob.isActive,
        )

        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Native Tongues G1 Gate C — serverRows aggregation (R-G1-3)
    // -------------------------------------------------------------------------

    private fun credentialFor(serverId: String, hostAuthority: String) = SubsonicCredentialProvider(
        username = "user",
        secret = "pw",
        scheme = SubsonicAuthScheme.TokenSalt,
        hostAuthority = hostAuthority,
    ).also { CredentialProviderRegistry.register(serverId, it) }

    @Test
    fun `serverRows -- enrolled-only -- one SubsonicLibrarySource row, ENROLLED_REACHABLE by default`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals(1, rows.size)
        assertEquals("sub-1", rows[0].source.serverId)
        assertTrue(rows[0].source is SubsonicLibrarySource)
        assertEquals(ServerAvailability.ENROLLED_REACHABLE, rows[0].availability)
        assertEquals(ServerLane.SUBSONIC, rows[0].lane)
        assertFalse(rows[0].dualMouthAmbiguous)

        scope.cancel()
    }

    @Test
    fun `serverRows -- discovered-only -- rows carry DISCOVERED_UNENROLLED and null lane`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals(1, rows.size)
        assertEquals("uuid-1", rows[0].source.serverId)
        assertTrue(rows[0].source is NetworkLibrarySource)
        assertEquals(ServerAvailability.DISCOVERED_UNENROLLED, rows[0].availability)
        assertNull(rows[0].lane)
        assertFalse(rows[0].dualMouthAmbiguous)

        scope.cancel()
    }

    @Test
    fun `serverRows -- both DLNA and enrolled present -- both rows surface`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", friendlyName = "Sub Box")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1", friendlyName = "Dlna Box")))
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals(2, rows.size)
        assertTrue(rows.any { it.source.serverId == "uuid-1" && it.availability == ServerAvailability.DISCOVERED_UNENROLLED })
        assertTrue(rows.any { it.source.serverId == "sub-1" && it.availability == ServerAvailability.ENROLLED_REACHABLE })

        scope.cancel()
    }

    // Walked Seam G2 Cure 5 (Noosphericus N-2): pins the parity invariant BOTH
    // discovery-acquirer needsDiscovery checks (PlaybackService's playing-track
    // lookup, MainActivity's ContentDirectoryBrowse route's resolvedSource
    // `is NetworkLibrarySource` check) independently depend on — that they
    // agree at all — without unifying the two lookups into a shared predicate
    // (Reductor ruled the three lookups are correct as-is; this test ENFORCES
    // the parity, it does not refactor toward it).
    @Test
    fun `INVARIANT -- NetworkServerRow lane is null iff and only iff source is a NetworkLibrarySource`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(
            listOf(
                makeEnrollment(serverId = "sub-1", friendlyName = "Sub Box", lane = ServerLane.SUBSONIC),
                makeEnrollment(serverId = "jf-1", friendlyName = "JF Box", lane = ServerLane.JELLYFIN),
            ),
        )
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1", friendlyName = "Dlna Box")))
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals("Expected one DLNA row and two enrolled rows", 3, rows.size)
        for (row in rows) {
            assertEquals(
                "NetworkServerRow.lane == null must hold iff source IS a NetworkLibrarySource (DLNA) " +
                    "(row for serverId=${row.source.serverId}, lane=${row.lane}, " +
                    "sourceType=${row.source::class.simpleName})",
                row.lane == null,
                row.source is NetworkLibrarySource,
            )
        }

        scope.cancel()
    }

    @Test
    fun `serverRows -- dual-mouth same friendlyName -- both rows flagged dualMouthAmbiguous`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", friendlyName = "Shared Name")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1", friendlyName = "Shared Name")))
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.dualMouthAmbiguous })

        scope.cancel()
    }

    @Test
    fun `serverRows -- distinct friendlyNames -- neither row flagged dualMouthAmbiguous`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", friendlyName = "Sub Box")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1", friendlyName = "Dlna Box")))
        advanceUntilIdle()

        assertTrue(coordinator.serverRows.value.none { it.dualMouthAmbiguous })

        scope.cancel()
    }

    @Test
    fun `serverRows -- Plex+DLNA toggle server (same friendlyName) -- both rows flagged dualMouthAmbiguous, labeled (R-NT-1, Native Tongues G4 Gate C)`() =
        runTest(UnconfinedTestDispatcher()) {
            // R-NT-1 "Plex+DLNA toggle server = two entries, labeled" -- a
            // physical box some listeners run with BOTH Plex's DLNA server
            // AND native Plex enabled surfaces as two DISTINCT rows here
            // (buildServerRows never merges origins), each independently
            // labeled -- the DLNA row via its own row shape, the Plex row via
            // ServerLane.PLEX riding NetworkServerRow.lane (StreamingLibraryContent.kt's
            // dualMouthAmbiguous-gated lane-tag render, lane-agnostic, no new
            // per-lane UI code needed). This mirrors the Subsonic sibling test
            // above verbatim, proving the SAME generic mechanism -- built once
            // at G1 -- covers the Plex lane with zero new code.
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao()
            dao.setRows(listOf(makeEnrollment(serverId = "plex-1", friendlyName = "Shared Name", lane = ServerLane.PLEX)))
            val coordinator = makeCoordinator(scope, enrollmentDao = dao)

            coordinator.start()
            coordinator.reconcile(listOf(makeDevice("uuid-1", friendlyName = "Shared Name")))
            advanceUntilIdle()

            val rows = coordinator.serverRows.value
            assertEquals(2, rows.size)
            assertTrue(rows.all { it.dualMouthAmbiguous })
            assertEquals(ServerLane.PLEX, rows.single { it.source.serverId == "plex-1" }.lane)

            scope.cancel()
        }

    @Test
    fun `NT-I4 -- enrolled row survives a scan-window prune that removes every DLNA device`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        advanceUntilIdle()
        assertEquals(2, coordinator.serverRows.value.size)

        // Simulate a scan-window prune: the DLNA device departs (reconcile with an
        // empty device list, exactly what a deadline-expiry sweep does).
        coordinator.reconcile(emptyList())
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals(
            "the DLNA row is pruned but the enrolled row is NEVER touched by scan-window pruning",
            1,
            rows.size,
        )
        assertEquals("sub-1", rows[0].source.serverId)

        scope.cancel()
    }

    @Test
    fun `NT-I5 -- zero enrollments -- serverRows is a pure wrap of networkSources, same instances and order`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao() // no rows set — zero enrollments
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1"), makeDevice("uuid-2")))
        advanceUntilIdle()

        val dlnaSources = coordinator.networkSources.value
        val rows = coordinator.serverRows.value
        assertEquals(dlnaSources.size, rows.size)
        rows.forEachIndexed { index, row ->
            assertTrue(
                "row $index must wrap the SAME NetworkLibrarySource instance, not a copy",
                row.source === dlnaSources[index],
            )
            assertEquals(ServerAvailability.DISCOVERED_UNENROLLED, row.availability)
        }

        scope.cancel()
    }

    @Test
    fun `NT-I5 -- null enrollmentDao (pre-Native-Tongues construction) -- serverRows degrades to DLNA-only`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val coordinator = makeCoordinator(scope) // enrollmentDao defaults null

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals(1, rows.size)
        assertEquals(ServerAvailability.DISCOVERED_UNENROLLED, rows[0].availability)

        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Native Tongues G1 Gate C — liveness probe (R-G1-3 "Liveness producer")
    // -------------------------------------------------------------------------

    @Test
    fun `probeLiveness -- failed probe flips ENROLLED_UNREACHABLE, row stays present (never unenrolls)`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas.example.com")))
        credentialFor("sub-1", "https://nas.example.com")
        val coordinator = makeCoordinator(
            scope,
            enrollmentDao = dao,
            probeSubsonicReachable = { _, _ -> throw java.io.IOException("simulated network failure") },
        )

        coordinator.start() // triggers probeLiveness() once (visibility edge)
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        assertEquals(1, rows.size)
        assertEquals(
            "row must remain present after a failed probe — NT-I4",
            "sub-1",
            rows[0].source.serverId,
        )
        assertEquals(ServerAvailability.ENROLLED_UNREACHABLE, rows[0].availability)

        scope.cancel()
    }

    @Test
    fun `probeLiveness -- successful probe keeps ENROLLED_REACHABLE`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas.example.com")))
        credentialFor("sub-1", "https://nas.example.com")
        val coordinator = makeCoordinator(
            scope,
            enrollmentDao = dao,
            probeSubsonicReachable = { _, _ -> true },
        )

        coordinator.start()
        advanceUntilIdle()

        assertEquals(ServerAvailability.ENROLLED_REACHABLE, coordinator.serverRows.value.single().availability)

        scope.cancel()
    }

    @Test
    fun `probeLiveness -- recovery -- a later successful probe flips ENROLLED_UNREACHABLE back to ENROLLED_REACHABLE`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas.example.com")))
        credentialFor("sub-1", "https://nas.example.com")
        var reachable = false
        val coordinator = makeCoordinator(
            scope,
            enrollmentDao = dao,
            probeSubsonicReachable = { _, _ -> reachable },
        )

        coordinator.start()
        advanceUntilIdle()
        assertEquals(ServerAvailability.ENROLLED_UNREACHABLE, coordinator.serverRows.value.single().availability)

        // Manual-refresh trigger (b) — MainActivity's onRescan wiring calls this.
        reachable = true
        coordinator.probeLiveness()
        advanceUntilIdle()

        assertEquals(ServerAvailability.ENROLLED_REACHABLE, coordinator.serverRows.value.single().availability)

        scope.cancel()
    }

    @Test
    fun `probeLiveness -- no credential registered -- probe skipped, availability stays at its optimistic default`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1")))
        // Deliberately no CredentialProviderRegistry.register call — simulates a row
        // enrolled before the credential-entry facade has wired a provider (C-1's
        // concurrent surface).
        var probeCalled = false
        val coordinator = makeCoordinator(
            scope,
            enrollmentDao = dao,
            probeSubsonicReachable = { _, _ -> probeCalled = true; true },
        )

        coordinator.start()
        advanceUntilIdle()

        assertFalse("the probe function must never run without a registered credential", probeCalled)
        assertEquals(ServerAvailability.ENROLLED_REACHABLE, coordinator.serverRows.value.single().availability)

        scope.cancel()
    }

    @Test
    fun `probeLiveness -- PLEX enrolled rows ARE probed and surfaced (Native Tongues G4 Gate C)`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "plex-1", lane = ServerLane.PLEX)))
        var subsonicProbeCalled = false
        var jellyfinProbeCalled = false
        var plexProbeCalled = false
        val coordinator = makeCoordinator(
            scope,
            enrollmentDao = dao,
            probeSubsonicReachable = { _, _ -> subsonicProbeCalled = true; true },
            probeJellyfinReachable = { _ -> jellyfinProbeCalled = true; true },
            probePlexReachable = { _ -> plexProbeCalled = true; true },
        )

        coordinator.start()
        advanceUntilIdle()

        assertFalse(subsonicProbeCalled)
        assertFalse(jellyfinProbeCalled)
        assertTrue("PLEX rows now have a built PlexLibrarySource (Gate C) -- they must be probed", plexProbeCalled)
        assertEquals(
            "PLEX rows now surface in serverRows exactly like the other two built lanes",
            1,
            coordinator.serverRows.value.size,
        )

        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Native Tongues G2 Gate C — Jellyfin lane rows
    // -------------------------------------------------------------------------

    @Test
    fun `routing -- enrolled JELLYFIN row's source is a JellyfinLibrarySource built from the stored hostAuthority`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(
            listOf(
                makeEnrollment(
                    serverId = "jf-1",
                    hostAuthority = "https://jellyfin.example.com:8096",
                    lane = ServerLane.JELLYFIN,
                ),
            ),
        )
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()

        val row = coordinator.serverRows.value.single()
        assertTrue(row.source is JellyfinLibrarySource)
        assertEquals("jf-1", row.source.serverId)
        assertEquals(ServerLane.JELLYFIN, row.lane)

        scope.cancel()
    }

    @Test
    fun `serverRows -- Subsonic and Jellyfin enrolled together -- both surface with their own concrete LibrarySource type`() =
        runTest(UnconfinedTestDispatcher()) {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao()
            dao.setRows(
                listOf(
                    makeEnrollment(serverId = "sub-1", lane = ServerLane.SUBSONIC),
                    makeEnrollment(serverId = "jf-1", lane = ServerLane.JELLYFIN),
                ),
            )
            val coordinator = makeCoordinator(scope, enrollmentDao = dao)

            coordinator.start()
            advanceUntilIdle()

            val rows = coordinator.serverRows.value
            assertEquals(2, rows.size)
            assertTrue(rows.single { it.source.serverId == "sub-1" }.source is SubsonicLibrarySource)
            assertTrue(rows.single { it.source.serverId == "jf-1" }.source is JellyfinLibrarySource)

            scope.cancel()
        }

    @Test
    fun `probeLiveness -- JELLYFIN row -- failed probe flips ENROLLED_UNREACHABLE, row stays present (never unenrolls)`() =
        runTest(UnconfinedTestDispatcher()) {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao()
            dao.setRows(listOf(makeEnrollment(serverId = "jf-1", lane = ServerLane.JELLYFIN)))
            val coordinator = makeCoordinator(
                scope,
                enrollmentDao = dao,
                probeJellyfinReachable = { _ -> throw java.io.IOException("simulated network failure") },
            )

            coordinator.start()
            advanceUntilIdle()

            val rows = coordinator.serverRows.value
            assertEquals(1, rows.size)
            assertEquals("jf-1", rows[0].source.serverId)
            assertEquals(ServerAvailability.ENROLLED_UNREACHABLE, rows[0].availability)

            scope.cancel()
        }

    @Test
    fun `probeLiveness -- JELLYFIN row -- successful probe keeps ENROLLED_REACHABLE`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "jf-1", lane = ServerLane.JELLYFIN)))
        val coordinator = makeCoordinator(
            scope,
            enrollmentDao = dao,
            probeJellyfinReachable = { _ -> true },
        )

        coordinator.start()
        advanceUntilIdle()

        assertEquals(ServerAvailability.ENROLLED_REACHABLE, coordinator.serverRows.value.single().availability)

        scope.cancel()
    }

    @Test
    fun `probeLiveness -- JELLYFIN row -- NO CredentialProviderRegistry entry required (unauthenticated probe)`() =
        runTest(UnconfinedTestDispatcher()) {
            // Deliberately no CredentialProviderRegistry.register call for jf-1 at
            // all -- unlike Subsonic, the Jellyfin liveness probe is NOT gated on a
            // registered credential (probeJellyfinReachable KDoc).
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao()
            dao.setRows(listOf(makeEnrollment(serverId = "jf-1", lane = ServerLane.JELLYFIN)))
            var probeCalled = false
            val coordinator = makeCoordinator(
                scope,
                enrollmentDao = dao,
                probeJellyfinReachable = { _ -> probeCalled = true; true },
            )

            coordinator.start()
            advanceUntilIdle()

            assertTrue("the Jellyfin probe must run even with zero registered credentials", probeCalled)
            assertEquals(ServerAvailability.ENROLLED_REACHABLE, coordinator.serverRows.value.single().availability)

            scope.cancel()
        }

    @Test
    fun `probeLiveness -- recovery -- a later successful JELLYFIN probe flips ENROLLED_UNREACHABLE back to ENROLLED_REACHABLE`() =
        runTest(UnconfinedTestDispatcher()) {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao()
            dao.setRows(listOf(makeEnrollment(serverId = "jf-1", lane = ServerLane.JELLYFIN)))
            var reachable = false
            val coordinator = makeCoordinator(
                scope,
                enrollmentDao = dao,
                probeJellyfinReachable = { _ -> reachable },
            )

            coordinator.start()
            advanceUntilIdle()
            assertEquals(ServerAvailability.ENROLLED_UNREACHABLE, coordinator.serverRows.value.single().availability)

            reachable = true
            coordinator.probeLiveness()
            advanceUntilIdle()

            assertEquals(ServerAvailability.ENROLLED_REACHABLE, coordinator.serverRows.value.single().availability)

            scope.cancel()
        }

    @Test
    fun `NT-I5 -- zero Jellyfin enrollments -- serverRows and networkSources unaffected, DLNA-only behavior preserved`() =
        runTest(UnconfinedTestDispatcher()) {
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao() // no rows at all
            val coordinator = makeCoordinator(scope, enrollmentDao = dao)

            coordinator.start()
            coordinator.reconcile(listOf(makeDevice("uuid-1")))
            advanceUntilIdle()

            val rows = coordinator.serverRows.value
            assertEquals(1, rows.size)
            assertTrue(rows[0].source is NetworkLibrarySource)
            assertEquals(ServerAvailability.DISCOVERED_UNENROLLED, rows[0].availability)

            scope.cancel()
        }

    @Test
    fun `NT-I5 -- zero Plex enrollments -- serverRows and networkSources unaffected, DLNA-only behavior preserved (Gate C GT-7)`() =
        runTest(UnconfinedTestDispatcher()) {
            // Mirrors the Jellyfin sibling above exactly (Native Tongues G4
            // Gate C deliverable 6, "The Honest Door" stays shut at zero Plex
            // enrollments) -- an empty enrollment DAO means buildEnrolledLibrarySource's
            // ServerLane.PLEX branch and probeLiveness's ServerLane.PLEX branch
            // are BOTH structurally unreachable (no row to dispatch on), so the
            // only source coordinate() ever surfaces is the DLNA device this
            // test hands to reconcile() -- proving the whole Plex lane is inert
            // machinery, not merely untested machinery.
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao() // no rows at all
            var plexProbeCalled = false
            val coordinator = makeCoordinator(
                scope,
                enrollmentDao = dao,
                probePlexReachable = { _ -> plexProbeCalled = true; true },
            )

            coordinator.start()
            coordinator.reconcile(listOf(makeDevice("uuid-1")))
            advanceUntilIdle()

            val rows = coordinator.serverRows.value
            assertEquals(1, rows.size)
            assertTrue(rows[0].source is NetworkLibrarySource)
            assertEquals(ServerAvailability.DISCOVERED_UNENROLLED, rows[0].availability)
            assertFalse("zero Plex rows -- probePlexReachable must never be invoked", plexProbeCalled)

            scope.cancel()
        }

    @Test
    fun `probeLiveness -- production default (no override) -- start() does not throw with a real PlexApiClient construction path`() =
        runTest(UnconfinedTestDispatcher()) {
            // Sibling of the Jellyfin production-default test below -- exercises
            // the PRODUCTION probePlexReachable default (unauthenticated GET
            // /identity) against a non-routable host; probeOnePlex's own
            // try/catch maps the failure to ENROLLED_UNREACHABLE without
            // throwing out of start().
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao()
            dao.setRows(
                listOf(
                    makeEnrollment(
                        serverId = "plex-1",
                        hostAuthority = "https://plex.invalid.example",
                        lane = ServerLane.PLEX,
                    ),
                ),
            )
            val coordinator = makeCoordinator(scope, enrollmentDao = dao)

            coordinator.start()
            advanceUntilIdle()

            // Must not throw -- the row surfaces with SOME availability verdict.
            assertEquals(1, coordinator.serverRows.value.size)

            scope.cancel()
        }

    @Test
    fun `probeLiveness -- production default (no override) -- start() does not throw with a real JellyfinApiClient construction path`() =
        runTest(UnconfinedTestDispatcher()) {
            // Exercises the PRODUCTION probeJellyfinReachable default. Unlike the
            // Subsonic sibling test, this probe issues a REAL (unauthenticated)
            // getSystemInfoPublic call against whatever host the enrollment row
            // names -- a non-routable/nonexistent host, so the call fails fast
            // with a network error rather than hanging, and probeOneJellyfin's own
            // try/catch maps that to ENROLLED_UNREACHABLE without throwing out of
            // start().
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val dao = FakeServerEnrollmentDao()
            dao.setRows(
                listOf(
                    makeEnrollment(
                        serverId = "jf-1",
                        hostAuthority = "https://jellyfin.invalid.example",
                        lane = ServerLane.JELLYFIN,
                    ),
                ),
            )
            val coordinator = makeCoordinator(scope, enrollmentDao = dao)

            coordinator.start()
            advanceUntilIdle()

            // Must not throw -- the row surfaces with SOME availability verdict.
            assertEquals(1, coordinator.serverRows.value.size)

            scope.cancel()
        }

    @Test
    fun `probeLiveness -- production default (no override) -- start() does not throw with a real SubsonicApiClient construction path`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        // Exercises the PRODUCTION probeSubsonicReachable default (no test override) —
        // the credential-absent branch returns before any real network I/O, so this
        // proves the default wiring is reachable/typed without requiring a live server.
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()

        // No credential registered — probeOne returns before touching the real
        // SubsonicApiClient/ping call, so availability stays optimistic-default.
        assertEquals(ServerAvailability.ENROLLED_REACHABLE, coordinator.serverRows.value.single().availability)

        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Native Tongues G1 Gate C — routing seam (Task 4: enrolled -> SubsonicLibrarySource)
    // -------------------------------------------------------------------------

    @Test
    fun `routing -- enrolled row's source is a SubsonicLibrarySource built from the stored hostAuthority`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas.example.com:4040")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()

        val row = coordinator.serverRows.value.single()
        assertTrue(row.source is SubsonicLibrarySource)
        assertEquals("sub-1", row.source.serverId)

        scope.cancel()
    }

    @Test
    fun `routing -- discovered row's source is a NetworkLibrarySource -- both share the LibrarySource type`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        coordinator.reconcile(listOf(makeDevice("uuid-1")))
        advanceUntilIdle()

        val rows = coordinator.serverRows.value
        val dlnaRow = rows.single { it.source.serverId == "uuid-1" }
        val subsonicRow = rows.single { it.source.serverId == "sub-1" }
        // Both selectable by a downstream consumer typed ONLY against LibrarySource —
        // no concrete-type branching required at the routing call site (campaign doc
        // §"Gate C": "downstream browse code stays LibrarySource-typed").
        val routed: List<LibrarySource> = listOf(dlnaRow.source, subsonicRow.source)
        assertTrue(routed[0] is NetworkLibrarySource)
        assertTrue(routed[1] is SubsonicLibrarySource)

        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Rite of the Steadied Tongue — Shape 1 enrolled-source memoization
    // (ST-I1/ST-I2/ST-I6) — cures the getAlbum.view runaway loop
    // (memory/known-issues/defect_subsonic_album_detail_getalbum_runaway_loop.md).
    // -------------------------------------------------------------------------

    @Test
    fun `ST-I1 -- same LibrarySource instance returned across N repeated emissions with an unchanged entity list`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()
        val first = coordinator.serverRows.value.single().source

        // Force N additional serverRows combine() emissions via unrelated DLNA
        // churn — the enrolled entity list itself never changes across them.
        repeat(5) { i ->
            coordinator.reconcile(listOf(makeDevice("uuid-$i")))
            advanceUntilIdle()
        }

        val enrolledRowsAfter = coordinator.serverRows.value.filter { it.lane != null }
        assertEquals(1, enrolledRowsAfter.size)
        assertTrue(
            "an unchanged enrollment entity must never be rebuilt across repeated combine() emissions",
            enrolledRowsAfter.single().source === first,
        )

        scope.cancel()
    }

    @Test
    fun `ST-I1 -- a new instance is built on hostAuthority divergence`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas-a.example.com")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()
        val first = coordinator.serverRows.value.single().source

        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas-b.example.com")))
        advanceUntilIdle()

        val rebuilt = coordinator.serverRows.value.single().source
        assertTrue("hostAuthority divergence must rebuild the LibrarySource", rebuilt !== first)

        scope.cancel()
    }

    @Test
    fun `ST-I1 -- a new instance is built on lane divergence`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", lane = ServerLane.SUBSONIC)))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()
        val first = coordinator.serverRows.value.single().source
        assertTrue(first is SubsonicLibrarySource)

        // Same serverId, lane diverges -- an artificial re-lane a real server
        // would never legitimately do, but it exercises the divergence key's
        // lane component (see makeEnrolledLibrarySource -- ServerLane is one
        // of the exact four fields the memoization key covers).
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", lane = ServerLane.JELLYFIN)))
        advanceUntilIdle()

        val rebuilt = coordinator.serverRows.value.single().source
        assertTrue("lane divergence must rebuild the LibrarySource", rebuilt !== first)
        assertTrue(rebuilt is JellyfinLibrarySource)

        scope.cancel()
    }

    @Test
    fun `ST-I1 -- a new instance is built on friendlyName divergence`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", friendlyName = "Old Name")))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()
        val first = coordinator.serverRows.value.single().source

        dao.setRows(listOf(makeEnrollment(serverId = "sub-1", friendlyName = "New Name")))
        advanceUntilIdle()

        val rebuilt = coordinator.serverRows.value.single().source
        assertTrue("friendlyName divergence must rebuild the LibrarySource", rebuilt !== first)

        scope.cancel()
    }

    @Test
    fun `ST-I1 -- eviction -- a serverId leaving the enrolled list and rejoining is rebuilt, not resurrected from a stale cache entry`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        val entity = makeEnrollment(serverId = "sub-1")
        dao.setRows(listOf(entity))
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()
        val first = coordinator.serverRows.value.single().source

        // The server departs the enrolled list entirely (unenroll).
        dao.setRows(emptyList())
        advanceUntilIdle()
        assertTrue(coordinator.serverRows.value.none { it.lane != null })

        // The identical entity re-enrolls -- the cache entry for "sub-1" was
        // evicted on departure, so this must be a FRESH construction, never a
        // resurrected stale instance from before the departure.
        dao.setRows(listOf(entity))
        advanceUntilIdle()

        val rebuilt = coordinator.serverRows.value.single().source
        assertTrue("a re-enrolled serverId must rebuild after its cache entry was evicted on departure", rebuilt !== first)

        scope.cancel()
    }

    @Test
    fun `ST-I2 -- an enrollment re-emission that leaves hostAuthority unchanged (a credential-edit analog) keeps the same cached instance`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        val entity = makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas.example.com")
        dao.setRows(listOf(entity))
        credentialFor("sub-1", "https://nas.example.com")
        val coordinator = makeCoordinator(scope, enrollmentDao = dao)

        coordinator.start()
        advanceUntilIdle()
        val first = coordinator.serverRows.value.single().source

        // A credential-entry facade edit (e.g. a re-authenticated password)
        // never touches hostAuthority/lane/friendlyName/serverId -- it lives
        // entirely in CredentialProviderRegistry, resolved live per browse,
        // never captured into the memoization key. Re-registering the
        // credential and re-emitting the SAME entity row must not rebuild.
        CredentialProviderRegistry.register("sub-1", credentialFor("sub-1", "https://nas.example.com"))
        dao.setRows(listOf(entity.copy()))
        advanceUntilIdle()

        val afterEdit = coordinator.serverRows.value.single().source
        assertTrue(
            "a credential edit that leaves hostAuthority unchanged must not rebuild the cached LibrarySource",
            afterEdit === first,
        )

        scope.cancel()
    }

    @Test
    fun `Anti-78-per-s pin -- a burst of ghostCountsFlow emissions with an unchanged entity list yields exactly one construction per serverId`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val dao = FakeServerEnrollmentDao()
        dao.setRows(listOf(makeEnrollment(serverId = "sub-1")))
        val burstyWitnessDao = BurstyGhostCountsWitnessDao()
        val coordinator = makeCoordinator(scope, enrollmentDao = dao, witnessDao = burstyWitnessDao)

        coordinator.start()
        advanceUntilIdle()
        val first = coordinator.serverRows.value.single().source

        // Reproduces the defect's own storm shape: witness table writes
        // (touchExisting, unconditional pre-Shape-2) fire Room's table-level
        // InvalidationTracker on EVERY browse, re-emitting observeGhostCounts
        // regardless of whether the ghost count itself actually changed. 50
        // distinct emissions stands in for the live-measured ~78 req/s burst
        // (bounded only by dispatch/SQLite latency, not network RTT --
        // defect doc §"ROOT CAUSE").
        repeat(50) { i ->
            burstyWitnessDao.ghostCounts.value = listOf(ServerGhostCount("sub-1", i))
            advanceUntilIdle()
        }

        val afterBurst = coordinator.serverRows.value.single().source
        assertTrue(
            "50 ghostCountsFlow emissions against an unchanged entity list must yield exactly ONE construction " +
                "(the same instance throughout) -- this is the anti-78/s pin",
            afterBurst === first,
        )

        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Gate C Veritas W-C3 — both production sweep trigger wires proven live
    // against the REAL NetworkSourceCoordinator subscription code (not a
    // reimplementation) — Rite of the Abiding Name §4 Gate C Legs 3/5.
    // -------------------------------------------------------------------------

    @Test
    fun `W-C3 -- trigger (a) -- an UNREACHABLE to REACHABLE probe edge fires the real maybeSweepOnReconnect wire`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val enrollDao = FakeServerEnrollmentDao()
        enrollDao.setRows(listOf(makeEnrollment(serverId = "sub-1", hostAuthority = "https://nas.example.com")))
        credentialFor("sub-1", "https://nas.example.com")
        val witnessDao = FakeNetworkTrackWitnessDao()
        witnessDao.upsertWitness(
            serverId = "sub-1",
            lane = ServerLane.SUBSONIC,
            nativeId = "native-1",
            artist = "Artist",
            album = "Album",
            title = "Title",
            trackNumber = 1,
            durationSec = 200,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 0L,
        )
        val rowId = witnessDao.byServerAndNativeId("sub-1", "native-1")!!.rowId
        // Clock it as orphaned, already aged well past the sweep's own grace
        // window (NetworkTrackWitnessSweep.GRACE_WINDOW_MS = 5 days) — this
        // wire's own coordinator-owned NetworkTrackWitnessSweep instance uses
        // the real wall-clock nowMs, so backdating the clock is the only
        // portable way to prove "aged" without a fake clock seam this far
        // from the sweep's own constructor.
        witnessDao.setOrphanedSinceIfUnset(rowId, 1L)
        var reachable = false
        val coordinator = makeCoordinator(
            scope,
            enrollmentDao = enrollDao,
            probeSubsonicReachable = { _, _ -> reachable },
            witnessDao = witnessDao,
        )

        coordinator.start() // first probe: unreachable (reachable=false)
        advanceUntilIdle()
        assertFalse("row must not be ghosted yet -- no reconnect edge has fired", witnessDao.byRowId(rowId)!!.ghost)

        reachable = true
        coordinator.probeLiveness() // manual-refresh trigger -- the UNREACHABLE->REACHABLE edge
        advanceUntilIdle()

        assertTrue(
            "the real maybeSweepOnReconnect wire must have fired sweepAgedOrphans on the reconnect edge",
            witnessDao.byRowId(rowId)!!.ghost,
        )

        scope.cancel()
    }

    @Test
    fun `W-C3 -- trigger (b) -- a ServerReattachmentSignal emission while start() is active fires sweepAgedOrphans`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val enrollDao = FakeServerEnrollmentDao() // empty -- this trigger needs no enrolled row at all
        val witnessDao = FakeNetworkTrackWitnessDao()
        witnessDao.upsertWitness(
            serverId = "reattached-server",
            lane = ServerLane.SUBSONIC,
            nativeId = "native-1",
            artist = "Artist",
            album = "Album",
            title = "Title",
            trackNumber = 1,
            durationSec = 200,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 0L,
        )
        val rowId = witnessDao.byServerAndNativeId("reattached-server", "native-1")!!.rowId
        witnessDao.setOrphanedSinceIfUnset(rowId, 1L) // clocked, aged well past grace
        val coordinator = makeCoordinator(scope, enrollmentDao = enrollDao, witnessDao = witnessDao)

        coordinator.start() // subscribes to ServerReattachmentSignal.reattached
        advanceUntilIdle()
        assertFalse(witnessDao.byRowId(rowId)!!.ghost)

        // The REAL production emission site -- ServerEnrollmentFacade's own
        // D4 attemptReattachment calls this after a corroborated reattach.
        // Firing it directly here exercises the coordinator's REAL collector,
        // not a reimplementation of what it does.
        ServerReattachmentSignal.markReattached("reattached-server")
        advanceUntilIdle()

        assertTrue(
            "the real ServerReattachmentSignal collector must have fired sweepAgedOrphans for the reattached serverId",
            witnessDao.byRowId(rowId)!!.ghost,
        )

        scope.cancel()
    }
}
