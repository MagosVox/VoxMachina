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

package com.voxmachinaaudio.player.network.discovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the cross-session wall-clock deadline prune — Risen Wire Gate 4
 * cure pass (Noosphericus + Ergonomicus P1: ghost-server bound).
 *
 * The retained device list deliberately survives between browse sessions (no
 * empty flash on the Streaming sub-tab). These tests pin the bound on that
 * retention:
 * - Every merged device is stamped with a wall-clock deadline
 *   (`merge time + max-age`, or the documented
 *   [NetworkDiscoveryManager.DEADLINE_DEFAULT_MAX_AGE_S] when CACHE-CONTROL is
 *   absent).
 * - A device whose deadline elapsed while no session ran is pruned on session
 *   restart; a device within deadline is retained.
 * - The prune also runs at scan-window close.
 *
 * House idiom: fake SSDP client + fetcher, [SchedulerTimeSource] for the scan
 * window, injected `wallNow` moved independently of virtual time (sibling of
 * [SsdpByebyeAndExpiryTest], which covers the IN-SESSION timers this suite
 * leaves untouched).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkDiscoveryDeadlinePruneTest {

    private class FakeSsdpClient : SsdpClient() {
        val eventFlow = MutableSharedFlow<SsdpEvent>(extraBufferCapacity = 32)
        override val responses: Flow<SsdpEvent> = eventFlow
        // A no-op send is a send that succeeded: this double claims a live socket,
        // so a rescan is admitted rather than dropped as a session-start tap.
        override val hasLiveSocket: Boolean get() = true
        override suspend fun sendMSearchNow() = Unit
        override fun close() = Unit
    }

    private class FakeDeviceDescriptionFetcher(
        private val devicesByLocation: Map<String, DiscoveredDevice?>,
    ) : DeviceDescriptionFetcher(
        httpClient = okhttp3.OkHttpClient(),
        domParser = com.voxmachinaaudio.player.network.xml.DomXmlParser(),
    ) {
        override suspend fun fetch(usn: String, location: String): DiscoveredDevice? =
            devicesByLocation[location]
    }

    private fun makeDevice(uuid: String, location: String) = DiscoveredDevice(
        uuid = uuid,
        location = location,
        friendlyName = "Test Device $uuid",
        manufacturer = null,
        controlUrl = "http://nas.local/cd/control",
    )

    private fun discoveredEvent(usn: String, location: String, maxAgeSeconds: Int? = null) =
        SsdpEvent.Discovered(
            response = SsdpResponse(
                usn = usn,
                location = location,
                st = "urn:schemas-upnp-org:device:MediaServer:1",
                maxAgeSeconds = maxAgeSeconds,
            ),
        )

    private class Fixture(
        val scope: CoroutineScope,
        val ssdp: FakeSsdpClient,
        val manager: NetworkDiscoveryManager,
    ) {
        var wallMs: Long = 0L
    }

    private fun TestScope.makeFixture(
        devices: Map<String, DiscoveredDevice?>,
        startWallMs: Long = 1_000_000L,
    ): Fixture {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val ssdp = FakeSsdpClient()
        lateinit var fixture: Fixture
        val manager = NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdp,
            fetcher = FakeDeviceDescriptionFetcher(devices),
            now = { 0L },
            timeSource = SchedulerTimeSource(testScheduler),
            wallNow = { fixture.wallMs },
        )
        fixture = Fixture(scope, ssdp, manager)
        fixture.wallMs = startWallMs
        return fixture
    }

    // ---------------------------------------------------------------------------
    // Session-restart prune
    // ---------------------------------------------------------------------------

    @Test
    fun `device whose deadline elapsed between sessions is pruned on session restart`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))

        // Session 1: discover with max-age=100 s → deadline = 1_000_000 + 100_000.
        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()
        assertEquals(1, f.manager.discoveredDevices.value.size)

        // Session ends; the retained list survives the stop (no empty flash).
        f.manager.stopAndJoin()
        advanceUntilIdle()
        assertEquals(
            "Retained-list UX: device survives session stop",
            1,
            f.manager.discoveredDevices.value.size,
        )

        // Wall clock passes the advertisement deadline while no session runs.
        f.wallMs = 1_000_000L + 100_000L + 1L
        f.manager.start()
        runCurrent()

        assertTrue(
            "Past-deadline device must be pruned on session restart",
            f.manager.discoveredDevices.value.isEmpty(),
        )
        f.scope.cancel()
    }

    @Test
    fun `device within its deadline is retained on session restart`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))

        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()
        assertEquals(1, f.manager.discoveredDevices.value.size)

        f.manager.stopAndJoin()
        advanceUntilIdle()

        // Restart with the deadline still in the future — retained (no empty flash).
        f.wallMs = 1_000_000L + 50_000L
        f.manager.start()
        runCurrent()

        assertEquals(
            "Within-deadline device must be retained on session restart",
            1,
            f.manager.discoveredDevices.value.size,
        )
        assertEquals("dev-001", f.manager.discoveredDevices.value[0].uuid)
        f.scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Header-less default
    // ---------------------------------------------------------------------------

    @Test
    fun `device without CACHE-CONTROL is stamped with the documented 1800s default deadline`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))

        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = null))
        runCurrent()

        val device = f.manager.discoveredDevices.value.single()
        assertEquals(
            "Header-less device must carry merge-time + DEADLINE_DEFAULT_MAX_AGE_S",
            1_000_000L + NetworkDiscoveryManager.DEADLINE_DEFAULT_MAX_AGE_S * 1000L,
            device.expiresAtEpochMs,
        )
        f.scope.cancel()
    }

    @Test
    fun `header-less device is retained within and pruned past the default deadline`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))
        val defaultMs = NetworkDiscoveryManager.DEADLINE_DEFAULT_MAX_AGE_S * 1000L

        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = null))
        runCurrent()
        assertEquals(1, f.manager.discoveredDevices.value.size)

        // Restart just BEFORE the default deadline: retained.
        f.manager.stopAndJoin()
        advanceUntilIdle()
        f.wallMs = 1_000_000L + defaultMs - 1L
        f.manager.start()
        runCurrent()
        assertEquals(
            "Header-less device inside the default deadline must be retained",
            1,
            f.manager.discoveredDevices.value.size,
        )

        // Restart AT the default deadline: pruned.
        f.manager.stopAndJoin()
        advanceUntilIdle()
        f.wallMs = 1_000_000L + defaultMs
        f.manager.start()
        runCurrent()
        assertTrue(
            "Header-less device past the default deadline must be pruned",
            f.manager.discoveredDevices.value.isEmpty(),
        )
        f.scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Scan-window-close prune
    // ---------------------------------------------------------------------------

    @Test
    fun `scan-window close prunes a device whose deadline passed mid-session`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))

        // Header-less device: NO in-session expiry timer exists for it (timers
        // require an explicit max-age), so only the deadline prune can remove it.
        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = null))
        runCurrent()
        assertEquals(1, f.manager.discoveredDevices.value.size)

        // Wall clock jumps past the default deadline mid-session, then a rescan
        // window runs to closure — the close-site prune must drop the ghost.
        f.wallMs = 1_000_000L + NetworkDiscoveryManager.DEADLINE_DEFAULT_MAX_AGE_S * 1000L + 1L
        f.manager.rescan()
        runCurrent()
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + NetworkDiscoveryManager.SCAN_WINDOW_POLL_MS)
        runCurrent()

        assertTrue(
            "Scan-window close must prune past-deadline devices",
            f.manager.discoveredDevices.value.isEmpty(),
        )
        assertTrue(f.manager.scanStatus.value is ScanStatus.Idle)
        f.scope.cancel()
    }

    @Test
    fun `re-announce refreshes the deadline - refreshed device survives a restart the stale stamp would not`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))

        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()

        // Re-announce later: merge replaces the record, restamping the deadline.
        f.wallMs = 1_080_000L
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()
        assertEquals(
            "Re-announce must refresh the wall-clock deadline",
            1_080_000L + 100_000L,
            f.manager.discoveredDevices.value.single().expiresAtEpochMs,
        )

        // Restart past the ORIGINAL deadline (1_100_000) but inside the refreshed
        // one (1_180_000): the device must survive.
        f.manager.stopAndJoin()
        advanceUntilIdle()
        f.wallMs = 1_150_000L
        f.manager.start()
        runCurrent()
        assertEquals(
            "Refreshed deadline must govern — device retained past the stale stamp",
            1,
            f.manager.discoveredDevices.value.size,
        )
        f.scope.cancel()
    }

    // ---------------------------------------------------------------------------
    // Mutex serialisation — prune vs. merge landing order (Noosphericus P1 cure)
    // ---------------------------------------------------------------------------
    //
    // The receive-loop collector (merge/remove) and the scan-window sibling
    // (prune) are concurrent coroutines; every read-modify-write of the device
    // list is serialised under `devicesMutex`. A true multithreaded stress test
    // is deliberately NOT attempted (flake risk); instead the two landing orders
    // for a prune racing a deadline-refreshing merge are driven EXPLICITLY, and
    // the mutex's structural guarantee covers the interleavings a single-threaded
    // test scheduler cannot exhibit. In BOTH orders the refreshed live server
    // must survive, and a pruned ghost must never be resurrected.

    @Test
    fun `merge lands before window-close prune - refreshed device survives`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))

        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()

        // Wall clock passes the original deadline (1_100_000); the server then
        // re-announces BEFORE the open scan window closes — merge lands first,
        // restamping the deadline to 1_100_001 + 100_000.
        f.wallMs = 1_100_001L
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()

        // Window closes → prune runs against the REFRESHED record.
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + NetworkDiscoveryManager.SCAN_WINDOW_POLL_MS)
        runCurrent()

        assertEquals(
            "Merge-then-prune order: refreshed live device must survive the prune",
            1,
            f.manager.discoveredDevices.value.size,
        )
        assertEquals(
            "Surviving record must carry the refreshed deadline, not the stale stamp",
            1_100_001L + 100_000L,
            f.manager.discoveredDevices.value.single().expiresAtEpochMs,
        )
        f.scope.cancel()
    }

    @Test
    fun `window-close prune lands before merge - re-announcing device is readmitted fresh`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val f = makeFixture(mapOf(url to makeDevice("dev-001", url)))

        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()

        // Wall clock passes the deadline; the window closes FIRST — prune drops
        // the stale record before the re-announce arrives.
        f.wallMs = 1_100_001L
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + NetworkDiscoveryManager.SCAN_WINDOW_POLL_MS)
        runCurrent()
        assertTrue(
            "Prune-then-merge order: stale record dropped at window close",
            f.manager.discoveredDevices.value.isEmpty(),
        )

        // The live server's re-announce lands after the prune — merge re-admits
        // it with a fresh deadline. The live device is never lost.
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 100))
        runCurrent()
        assertEquals(
            "Prune-then-merge order: re-announcing live device must be readmitted",
            1,
            f.manager.discoveredDevices.value.size,
        )
        assertEquals(
            "Readmitted record must carry the fresh deadline",
            1_100_001L + 100_000L,
            f.manager.discoveredDevices.value.single().expiresAtEpochMs,
        )
        f.scope.cancel()
    }

    @Test
    fun `merge after prune must not resurrect a pruned ghost`() = runTest {
        val urlA = "http://192.168.1.10/desc.xml"
        val urlB = "http://192.168.1.20/desc.xml"
        val f = makeFixture(
            mapOf(
                urlA to makeDevice("dev-ghost", urlA),
                urlB to makeDevice("dev-live", urlB),
            ),
        )

        // Ghost merges header-less (default deadline; no in-session timer).
        f.manager.start()
        runCurrent()
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-ghost", urlA, maxAgeSeconds = null))
        runCurrent()
        assertEquals(1, f.manager.discoveredDevices.value.size)

        // Wall clock passes the default deadline; window close prunes the ghost.
        f.wallMs = 1_000_000L + NetworkDiscoveryManager.DEADLINE_DEFAULT_MAX_AGE_S * 1000L + 1L
        advanceTimeBy(NetworkDiscoveryManager.SCAN_WINDOW_MS + NetworkDiscoveryManager.SCAN_WINDOW_POLL_MS)
        runCurrent()
        assertTrue(f.manager.discoveredDevices.value.isEmpty())

        // A DIFFERENT live server merges after the prune. Under the mutex the
        // merge reads the post-prune list — the ghost must stay dead.
        f.ssdp.eventFlow.emit(discoveredEvent("uuid:dev-live", urlB, maxAgeSeconds = 100))
        runCurrent()
        assertEquals(
            "Post-prune merge must not resurrect the pruned ghost",
            listOf("dev-live"),
            f.manager.discoveredDevices.value.map { it.uuid },
        )
        f.scope.cancel()
    }
}
