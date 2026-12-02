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
import kotlinx.coroutines.delay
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Risen Wire robustness wave — R-5: description-fetch dedup, short-TTL outcome
 * cache, and the non-blocking collector.
 *
 * Before this wave [NetworkDiscoveryManager] fetched sequentially inside the
 * SSDP collector with no dedup: an 18-datagram ssdp:alive burst against a dead
 * LOCATION head-of-line-blocked byebye processing for up to 90s (5s timeout
 * per datagram).
 *
 * **Invariants under test:**
 * 1. A same-LOCATION burst launches exactly ONE fetch (in-flight dedup).
 * 2. A failed LOCATION is cached-skipped within the TTL and re-fetched after it.
 * 3. A byebye is processed while a fetch is still in flight (collector never
 *    parks on a fetch).
 * 4. A success-cached LOCATION whose device departed (byebye) is re-fetched —
 *    a restarted server is not invisible for the TTL tail.
 * 5. A success-cached re-announce refreshes the expiry timer WITHOUT a refetch.
 *
 * TTL stamps live in the manager's [kotlin.time.TimeSource] domain, so
 * [SchedulerTimeSource] makes them advance with virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkDiscoveryFetchDedupTest {

    // ---------------------------------------------------------------------------
    // Test doubles
    // ---------------------------------------------------------------------------

    private class FakeSsdpClient : SsdpClient() {
        val eventFlow = MutableSharedFlow<SsdpEvent>(extraBufferCapacity = 64)
        override val responses: Flow<SsdpEvent> = eventFlow
        override suspend fun sendMSearchNow() = Unit
        override fun close() = Unit
    }

    /**
     * Counting fetcher: resolves per [devicesByLocation]; locations listed in
     * [slowLocations] suspend for [slowDelayMs] of virtual time before resolving.
     */
    private class CountingFetcher(
        private val devicesByLocation: Map<String, DiscoveredDevice?>,
        private val slowLocations: Set<String> = emptySet(),
        private val slowDelayMs: Long = 10_000L,
    ) : DeviceDescriptionFetcher(
        httpClient = okhttp3.OkHttpClient(),
    ) {
        val fetchCount = AtomicInteger(0)
        override suspend fun fetch(usn: String, location: String): DiscoveredDevice? {
            fetchCount.incrementAndGet()
            if (location in slowLocations) delay(slowDelayMs)
            return devicesByLocation[location]
        }
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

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

    private fun TestScope.buildManager(
        ssdpClient: FakeSsdpClient,
        fetcher: CountingFetcher,
    ): NetworkDiscoveryManager {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        return NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdpClient,
            fetcher = fetcher,
            lockProvider = NoOpMulticastLockProvider(),
            timeSource = SchedulerTimeSource(testScheduler),
        )
    }

    // ---------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------

    @Test
    fun `same-LOCATION burst launches exactly one fetch`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val ssdp = FakeSsdpClient()
        val fetcher = CountingFetcher(
            devicesByLocation = mapOf(url to makeDevice("dev-001", url)),
            slowLocations = setOf(url),
            slowDelayMs = 1_000L,
        )
        val manager = buildManager(ssdp, fetcher)

        manager.start()
        runCurrent()

        // An alive burst: the same LOCATION three times while the first fetch
        // is still in flight.
        repeat(3) { ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url)) }
        runCurrent()

        assertEquals("burst must collapse to one in-flight fetch", 1, fetcher.fetchCount.get())

        advanceUntilIdle()
        assertEquals(1, fetcher.fetchCount.get())
        assertEquals(1, manager.discoveredDevices.value.size)
    }

    @Test
    fun `failed LOCATION is cached-skipped within the TTL and re-fetched after it`() = runTest {
        val deadUrl = "http://192.168.1.66/desc.xml"
        val ssdp = FakeSsdpClient()
        val fetcher = CountingFetcher(devicesByLocation = mapOf(deadUrl to null))
        val manager = buildManager(ssdp, fetcher)

        manager.start()
        runCurrent()

        ssdp.eventFlow.emit(discoveredEvent("uuid:dead-001", deadUrl))
        advanceUntilIdle()
        assertEquals(1, fetcher.fetchCount.get())

        // Second alive inside the TTL: skipped on the failure cache.
        ssdp.eventFlow.emit(discoveredEvent("uuid:dead-001", deadUrl))
        advanceUntilIdle()
        assertEquals("failure-cached LOCATION must not refetch inside TTL", 1, fetcher.fetchCount.get())

        // Past the TTL the LOCATION gets a fresh chance.
        advanceTimeBy(NetworkDiscoveryManager.DESCRIPTION_FETCH_CACHE_TTL_MS + 1_000L)
        ssdp.eventFlow.emit(discoveredEvent("uuid:dead-001", deadUrl))
        advanceUntilIdle()
        assertEquals("TTL expiry must re-admit the fetch", 2, fetcher.fetchCount.get())
    }

    @Test
    fun `byebye is processed while a fetch is still in flight -- collector never parks`() = runTest {
        val fastUrl = "http://192.168.1.10/desc.xml"
        val slowUrl = "http://192.168.1.20/desc.xml"
        val ssdp = FakeSsdpClient()
        val fetcher = CountingFetcher(
            devicesByLocation = mapOf(
                fastUrl to makeDevice("dev-fast", fastUrl),
                slowUrl to makeDevice("dev-slow", slowUrl),
            ),
            slowLocations = setOf(slowUrl),
            slowDelayMs = 10_000L,
        )
        val manager = buildManager(ssdp, fetcher)

        manager.start()
        runCurrent()

        // Fast device lands.
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-fast", fastUrl))
        runCurrent()
        assertEquals(1, manager.discoveredDevices.value.size)

        // Slow fetch begins (10s of virtual time) — then a byebye for the fast
        // device arrives. Before R-5 the collector was parked inside the slow
        // fetch and the byebye waited the whole timeout out.
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-slow", slowUrl))
        runCurrent()
        ssdp.eventFlow.emit(SsdpEvent.Departed(usn = "uuid:dev-fast"))
        runCurrent()

        assertTrue(
            "byebye must be processed while the slow fetch is in flight",
            manager.discoveredDevices.value.none { it.uuid == "dev-fast" },
        )

        // The slow fetch still completes and merges.
        advanceUntilIdle()
        assertEquals(1, manager.discoveredDevices.value.size)
        assertEquals("dev-slow", manager.discoveredDevices.value[0].uuid)
    }

    @Test
    fun `success-cached LOCATION whose device departed is re-fetched -- restart not invisible`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val ssdp = FakeSsdpClient()
        val fetcher = CountingFetcher(devicesByLocation = mapOf(url to makeDevice("dev-001", url)))
        val manager = buildManager(ssdp, fetcher)

        manager.start()
        runCurrent()

        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url))
        advanceUntilIdle()
        assertEquals(1, manager.discoveredDevices.value.size)
        assertEquals(1, fetcher.fetchCount.get())

        // Server restarts: byebye, then alive again inside the TTL.
        ssdp.eventFlow.emit(SsdpEvent.Departed(usn = "uuid:dev-001"))
        advanceUntilIdle()
        assertTrue(manager.discoveredDevices.value.isEmpty())

        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url))
        advanceUntilIdle()

        assertEquals("departed device must be re-fetched, not TTL-shadowed", 2, fetcher.fetchCount.get())
        assertEquals(1, manager.discoveredDevices.value.size)
    }

    @Test
    fun `success-cached re-announce refreshes the expiry timer without a refetch`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val ssdp = FakeSsdpClient()
        val fetcher = CountingFetcher(devicesByLocation = mapOf(url to makeDevice("dev-001", url)))
        val manager = buildManager(ssdp, fetcher)

        manager.start()
        runCurrent()

        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 10))
        runCurrent()
        assertEquals(1, manager.discoveredDevices.value.size)
        assertEquals(1, fetcher.fetchCount.get())

        // Re-announce at t=8s: cache hit — deadline/timer refresh, NO refetch.
        advanceTimeBy(8_000L)
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 10))
        runCurrent()
        assertEquals("re-announce inside TTL must not refetch", 1, fetcher.fetchCount.get())

        // t=11s: the ORIGINAL timer would have fired at t=10s; the refreshed
        // timer fires at t=18s — the device must still be present.
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(
            "expiry timer must have been reset by the cached re-announce",
            1,
            manager.discoveredDevices.value.size,
        )

        // And the refreshed timer still fires: past t=18s the device expires.
        advanceTimeBy(8_000L)
        runCurrent()
        assertTrue(
            "refreshed max-age timer must still fire",
            manager.discoveredDevices.value.isEmpty(),
        )
    }

    @Test
    fun `no in-flight claim survives a session -- teardown clears the dedup set and stamps`() = runTest {
        // Robustness-wave Veritas cure pin (Logis P0): a fetch child cancelled by
        // teardown BEFORE its body dispatches never runs its own finally, so its
        // LOCATION claim would leak forever -- the teardown finally now clears
        // the dedup set (and TTL stamps) wholesale. Pinned as the superset law:
        // after stop+start, the same LOCATION MUST launch a fresh fetch, no
        // matter where in its lifecycle the prior session's fetch died.
        val url = "http://192.168.1.77/desc.xml"
        val ssdp = FakeSsdpClient()
        val fetcher = CountingFetcher(
            devicesByLocation = mapOf(url to makeDevice("dev-077", url)),
            slowLocations = setOf(url),
            slowDelayMs = 60_000L, // far beyond the session's life -- never completes
        )
        val manager = buildManager(ssdp, fetcher)

        manager.start()
        runCurrent()
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-077", url))
        runCurrent()
        assertEquals("first session launched the fetch", 1, fetcher.fetchCount.get())

        // Teardown mid-fetch: the child dies with the loop; the NonCancellable
        // teardown finally must clear its claim regardless.
        manager.stopAndJoin()

        manager.start()
        runCurrent()
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-077", url))
        runCurrent()
        assertEquals(
            "the next session must re-admit the LOCATION -- a leaked claim would skip this fetch forever",
            2,
            fetcher.fetchCount.get(),
        )
        manager.stopAndJoin()
    }
}
