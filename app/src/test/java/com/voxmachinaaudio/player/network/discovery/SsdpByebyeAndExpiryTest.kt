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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for ssdp:byebye removal and cache-control max-age expiry (A3 / WL-3).
 *
 * **Invariant WL-3:** `_discoveredDevices` removes departed servers via ssdp:byebye
 * and via cache-control max-age expiry. The list is bounded by live LAN state,
 * not session lifetime.
 *
 * Uses [StandardTestDispatcher] + `advanceTimeBy` for virtual-time control of
 * both the scan-window delay and the per-device expiry timers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SsdpByebyeAndExpiryTest {

    // ---------------------------------------------------------------------------
    // Test doubles
    // ---------------------------------------------------------------------------

    private class FakeSsdpClient : SsdpClient() {
        val eventFlow = MutableSharedFlow<SsdpEvent>(extraBufferCapacity = 32)
        override val responses: Flow<SsdpEvent> = eventFlow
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

    private fun departedEvent(usn: String) = SsdpEvent.Departed(usn = usn)

    /** Builds a manager on [StandardTestDispatcher] driven by the [TestScope] scheduler. */
    private fun TestScope.buildManager(
        ssdpClient: FakeSsdpClient,
        devices: Map<String, DiscoveredDevice?>,
        fakeTime: () -> Long = { 0L },
    ): NetworkDiscoveryManager {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        return NetworkDiscoveryManager.createForTest(
            scope = scope,
            ssdpClient = ssdpClient,
            fetcher = FakeDeviceDescriptionFetcher(devices),
            lockProvider = NoOpMulticastLockProvider(),
            now = fakeTime,
            // H6 (P2-B): scan-window deadline bound to the test scheduler so
            // advanceUntilIdle/advanceTimeBy can drive the window to closure.
            timeSource = SchedulerTimeSource(testScheduler),
        )
    }

    // ---------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------

    @Test
    fun `discovered event adds device to discoveredDevices`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url))
        advanceUntilIdle()

        assertEquals("Discovered event must add device", 1, manager.discoveredDevices.value.size)
        assertEquals("dev-001", manager.discoveredDevices.value[0].uuid)
    }

    @Test
    fun `byebye event for known device removes it from discoveredDevices`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        // First: discover the device
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url))
        advanceUntilIdle()
        assertEquals("Setup: device must be present before byebye", 1, manager.discoveredDevices.value.size)

        // Then: byebye
        ssdp.eventFlow.emit(departedEvent("dev-001"))
        advanceUntilIdle()

        assertTrue(
            "ssdp:byebye must remove the device",
            manager.discoveredDevices.value.isEmpty(),
        )
    }

    @Test
    fun `byebye event with usn uuid-prefix form removes device by uuid`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url))
        advanceUntilIdle()
        assertEquals(1, manager.discoveredDevices.value.size)

        // Byebye USN in "uuid:X" form (as sent by many servers)
        ssdp.eventFlow.emit(departedEvent("uuid:dev-001"))
        advanceUntilIdle()

        assertTrue(
            "byebye with uuid: prefix must remove device by UUID",
            manager.discoveredDevices.value.isEmpty(),
        )
    }

    @Test
    fun `byebye for unknown device is a no-op`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url))
        advanceUntilIdle()
        assertEquals(1, manager.discoveredDevices.value.size)

        // Byebye for a different, never-discovered device
        ssdp.eventFlow.emit(departedEvent("uuid:completely-unknown"))
        advanceUntilIdle()

        assertEquals(
            "Byebye for unknown device must not affect existing devices",
            1,
            manager.discoveredDevices.value.size,
        )
    }

    @Test
    fun `device with max-age=10 is removed after expiry delay`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        // Discover with max-age=10 seconds; use runCurrent() to process the event without
        // advancing virtual time past the 10s expiry.
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 10))
        runCurrent()
        assertEquals("Device must be present after discovery", 1, manager.discoveredDevices.value.size)

        // Advance 11 seconds — past the 10s max-age; expiry timer fires.
        advanceTimeBy(11_000L)
        runCurrent()

        assertTrue(
            "Device must be removed after max-age expiry",
            manager.discoveredDevices.value.isEmpty(),
        )
    }

    @Test
    fun `device is NOT removed before max-age expires`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 10))
        runCurrent()
        assertEquals(1, manager.discoveredDevices.value.size)

        // Advance 9 seconds — just before expiry; expiry timer does NOT fire.
        advanceTimeBy(9_000L)
        runCurrent()

        assertEquals(
            "Device must still be present before max-age expires",
            1,
            manager.discoveredDevices.value.size,
        )
    }

    @Test
    fun `re-announce of existing device resets expiry timer`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        // Initial discovery with max-age=10 (runCurrent: process without advancing time)
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 10))
        runCurrent()
        assertEquals(1, manager.discoveredDevices.value.size)

        // Advance 8 seconds — not yet expired (expiry at t=10s)
        advanceTimeBy(8_000L)
        runCurrent()
        assertEquals("Device must still be present at t=8s", 1, manager.discoveredDevices.value.size)

        // Re-announce at t=8s with a fresh max-age=10 → expiry reset to t=18s from now.
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 10))
        runCurrent()
        assertEquals("Device must still be present after re-announce", 1, manager.discoveredDevices.value.size)

        // Advance 3 more seconds (total t=11s virtual). The OLD timer expired at t=10s but
        // was cancelled by the re-announce. The NEW timer fires at t=8+10=18s.
        advanceTimeBy(3_000L)
        runCurrent()

        assertEquals(
            "Device must not be removed at t=11s — expiry was reset to t=18s by re-announce",
            1,
            manager.discoveredDevices.value.size,
        )
    }

    @Test
    fun `byebye cancels pending expiry timer`() = runTest {
        val url = "http://192.168.1.10/desc.xml"
        val device = makeDevice("dev-001", url)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(ssdp, mapOf(url to device))

        manager.start()
        runCurrent()

        // Discover with max-age=10 (runCurrent: process without advancing time)
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url, maxAgeSeconds = 10))
        runCurrent()
        assertEquals(1, manager.discoveredDevices.value.size)

        // Advance 5s then byebye — device removed immediately by byebye.
        advanceTimeBy(5_000L)
        ssdp.eventFlow.emit(departedEvent("uuid:dev-001"))
        runCurrent()
        assertTrue("Device must be removed by byebye at t=5s", manager.discoveredDevices.value.isEmpty())

        // Advance past original expiry (t=11s) — list must remain empty (expiry was cancelled).
        advanceTimeBy(6_000L)
        runCurrent()

        assertTrue(
            "Device list must remain empty after byebye — expiry timer must have been cancelled",
            manager.discoveredDevices.value.isEmpty(),
        )
    }

    @Test
    fun `two devices with different max-age expire independently`() = runTest {
        val url1 = "http://192.168.1.10/desc.xml"
        val url2 = "http://192.168.1.20/desc.xml"
        val device1 = makeDevice("dev-001", url1)
        val device2 = makeDevice("dev-002", url2)
        val ssdp = FakeSsdpClient()
        val manager = buildManager(
            ssdp,
            mapOf(url1 to device1, url2 to device2),
        )

        manager.start()
        runCurrent()

        // Discover both devices (runCurrent: process without advancing time)
        // Device 1: max-age=10, Device 2: max-age=20
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-001", url1, maxAgeSeconds = 10))
        runCurrent()
        ssdp.eventFlow.emit(discoveredEvent("uuid:dev-002", url2, maxAgeSeconds = 20))
        runCurrent()
        assertEquals(2, manager.discoveredDevices.value.size)

        // Advance 11s — Device 1 expires (at t=10s), Device 2 still alive.
        advanceTimeBy(11_000L)
        runCurrent()

        assertEquals("After 11s, only device 2 must remain", 1, manager.discoveredDevices.value.size)
        assertEquals("dev-002", manager.discoveredDevices.value[0].uuid)

        // Advance 10 more seconds (total t=21s) — Device 2 expires (at t=20s).
        advanceTimeBy(10_000L)
        runCurrent()

        assertTrue(
            "After 21s, device 2 must also be removed",
            manager.discoveredDevices.value.isEmpty(),
        )
    }
}
