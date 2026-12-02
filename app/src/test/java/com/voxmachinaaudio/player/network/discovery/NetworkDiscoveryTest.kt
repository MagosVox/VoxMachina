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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * Unit tests for the Gate 0 SSDP discovery layer.
 *
 * Covers Amendment K mandatory paths:
 * 1. UUID deduplication (Amendment C)
 * 2. Post-fetch-only emission — fetch failure → no emission (Amendment A)
 * 3. No-ContentDirectory-service discard (Amendment H)
 * 4. URL absoluteness rejection (Amendment E)
 * 5. Malformed-XML fixtures — truncated block, missing UDN (Amendment K)
 * 6. USN variant correlation — NOTIFY and M-SEARCH forms map to one entry (Amendment B/C)
 *
 * [DeviceDescriptionFetcher] is tested via [MockWebServer] (OkHttp 5.x).
 * [NetworkDiscoveryManager] is tested with [FakeSsdpClient] (drives responses
 * from a [MutableSharedFlow]) and [NoOpMulticastLockProvider].
 * Manager tests use [kotlinx.coroutines.test.TestScope.backgroundScope] so the
 * indefinitely-collecting SSDP coroutine doesn't block the test completion check.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkDiscoveryTest {

    private lateinit var server: MockWebServer
    private lateinit var httpClient: OkHttpClient
    private lateinit var fetcher: DeviceDescriptionFetcher

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        httpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        // Use UnconfinedTestDispatcher as the ioDispatcher so blocking OkHttp
        // calls run eagerly inside the test dispatcher rather than on a real IO thread.
        fetcher = DeviceDescriptionFetcher(httpClient, ioDispatcher = UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---------------------------------------------------------------------------
    // DeviceDescriptionFetcher — direct unit tests (runTest for suspend fun fetch)
    // ---------------------------------------------------------------------------

    @Test
    fun `fetcher returns device on valid description with ContentDirectory service`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(validDescriptionXml(controlUrl = "/cd/control")))

        val device = fetcher.fetch(usn = "uuid:test-001", location = url)

        assertNotNull(device)
        assertEquals("test-001", device!!.uuid)
        assertEquals("Test NAS", device.friendlyName)
        assertEquals("ACME Corp", device.manufacturer)
        assertTrue("controlUrl must be absolute HTTP(S)", device.controlUrl.startsWith("http"))
    }

    @Test
    fun `fetcher discards device when ContentDirectory service is absent`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlNoContentDirectory()))

        val device = fetcher.fetch(usn = "uuid:no-cd-001", location = url)

        assertNull("Device without ContentDirectory:1 must be discarded", device)
    }

    // ---------------------------------------------------------------------------
    // Rite of the Witnessed Search (CDS-version P1) — any ContentDirectory version ≥ 1
    // ---------------------------------------------------------------------------

    @Test
    fun `Witnessed Search -- a server advertising ContentDirectory 4 is admitted with its control URL`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(
            MockResponse().setBody(
                validDescriptionXml(
                    controlUrl = "/cd4/control",
                    serviceType = "urn:schemas-upnp-org:service:ContentDirectory:4",
                ),
            ),
        )

        val device = fetcher.fetch(usn = "uuid:cds4-001", location = url)

        assertNotNull("a ContentDirectory:4 server must not be discarded as absent", device)
        assertTrue(device!!.controlUrl.endsWith("/cd4/control"))
    }

    @Test
    fun `Witnessed Search -- a look-alike or zero-version service type is still discarded`() = runTest {
        for (bad in listOf(
            "urn:schemas-upnp-org:service:ContentDirectory2:1",
            "urn:schemas-upnp-org:service:ContentDirectory:0",
            "urn:schemas-upnp-org:service:ContentDirectory:x",
            "urn:schemas-upnp-org:service:ContentDirectory:1:extra",
        )) {
            val url = server.url("/desc.xml").toString()
            server.enqueue(MockResponse().setBody(validDescriptionXml(controlUrl = "/cd/control", serviceType = bad)))
            assertNull("'$bad' must not be recognised as a ContentDirectory service", fetcher.fetch(usn = "uuid:bad", location = url))
        }
    }

    @Test
    fun `Witnessed Search -- the recogniser names the version and rejects everything else`() {
        assertEquals(1, DeviceDescriptionFetcher.contentDirectoryVersion("urn:schemas-upnp-org:service:ContentDirectory:1"))
        assertEquals(3, DeviceDescriptionFetcher.contentDirectoryVersion("  urn:schemas-upnp-org:service:ContentDirectory:3 "))
        assertNull(DeviceDescriptionFetcher.contentDirectoryVersion("urn:schemas-upnp-org:service:ContentDirectory:0"))
        assertNull(DeviceDescriptionFetcher.contentDirectoryVersion("urn:schemas-upnp-org:service:AVTransport:1"))
        assertNull(DeviceDescriptionFetcher.contentDirectoryVersion("urn:schemas-upnp-org:service:ContentDirectory"))
    }

    @Test
    fun `fetcher discards device on HTTP non-2xx response`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setResponseCode(503))

        val device = fetcher.fetch(usn = "uuid:fail-001", location = url)

        assertNull("Device with HTTP 503 must be discarded", device)
    }

    @Test
    fun `fetcher discards device when LOCATION is not absolute HTTP URL`() = runTest {
        // Relative LOCATION — no HTTP request must be attempted
        val device = fetcher.fetch(usn = "uuid:rel-001", location = "/relative/path")

        assertNull("Device with relative LOCATION must be discarded immediately", device)
        assertEquals("No HTTP request must be made for relative LOCATION", 0, server.requestCount)
    }

    @Test
    fun `fetcher discards device on truncated XML`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody("<root><device><UDN>uuid:trunc"))

        val device = fetcher.fetch(usn = "uuid:trunc-001", location = url)

        assertNull("Device with truncated XML must be discarded, no NPE", device)
    }

    @Test
    fun `fetcher discards device when UDN is missing`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlMissingUdn()))

        val device = fetcher.fetch(usn = "uuid:no-udn-001", location = url)

        assertNull("Device with missing UDN must be discarded", device)
    }

    @Test
    fun `fetcher discards device when friendlyName is absent`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlMissingFriendlyName()))

        val device = fetcher.fetch(usn = "uuid:no-name-001", location = url)

        assertNull("Device with missing friendlyName must be discarded", device)
    }

    @Test
    fun `fetcher accepts null manufacturer when element is absent`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(validDescriptionXmlNoManufacturer(controlUrl = "/cd/control")))

        val device = fetcher.fetch(usn = "uuid:no-mfr-001", location = url)

        assertNotNull(device)
        assertNull("manufacturer must be null when element is absent", device!!.manufacturer)
    }

    @Test
    fun `fetcher resolves relative controlURL against LOCATION base`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(validDescriptionXml(controlUrl = "/ContentDirectory/control")))

        val device = fetcher.fetch(usn = "uuid:rel-ctrl-001", location = url)

        assertNotNull(device)
        val ctrl = device!!.controlUrl
        assertTrue(
            "controlUrl must be absolute after resolution but was: $ctrl",
            ctrl.startsWith("http://") || ctrl.startsWith("https://"),
        )
    }

    @Test
    fun `fetcher discards device when controlURL is ftp scheme`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(descriptionXmlFtpControlUrl()))

        val device = fetcher.fetch(usn = "uuid:bad-ctrl-001", location = url)

        // ftp:// is not http or https — device must be discarded or controlUrl must be http/https
        if (device != null) {
            val ctrl = device.controlUrl
            assertTrue(
                "If device is emitted, controlUrl must be http/https but was: $ctrl",
                ctrl.startsWith("http://") || ctrl.startsWith("https://"),
            )
        }
        // null is also a valid outcome (discarded for non-HTTP controlURL)
    }

    @Test
    fun `fetcher discards device when response body is empty`() = runTest {
        val url = server.url("/desc.xml").toString()
        server.enqueue(MockResponse().setBody(""))

        val device = fetcher.fetch(usn = "uuid:empty-001", location = url)

        assertNull("Empty response body must result in discard", device)
    }

    // ---------------------------------------------------------------------------
    // SsdpClient — constant verification (pure, no suspend needed)
    // ---------------------------------------------------------------------------

    @Test
    fun `SsdpClient constants match SSDP spec`() {
        assertEquals("239.255.255.250", SsdpClient.MULTICAST_GROUP)
        assertEquals(1900, SsdpClient.SSDP_PORT)
        assertEquals(3, SsdpClient.MX_SECONDS)
        assertEquals("urn:schemas-upnp-org:device:MediaServer:1", SsdpClient.MEDIA_SERVER_ST)
    }

    // ---------------------------------------------------------------------------
    // DeviceDescriptionFetcher — URL scheme rejection (via fetch(), not helper)
    // isAbsoluteHttpUrl is private; coverage is through the fetch() call path.
    // ---------------------------------------------------------------------------

    @Test
    fun `fetch discards immediately for ftp scheme LOCATION — no HTTP request made`() = runTest {
        val device = fetcher.fetch(usn = "uuid:ftp-001", location = "ftp://nas.local/desc.xml")

        assertNull("ftp:// LOCATION must be discarded", device)
        assertEquals("No HTTP request must be made for ftp:// LOCATION", 0, server.requestCount)
    }

    @Test
    fun `fetch discards immediately for empty LOCATION — no HTTP request made`() = runTest {
        val device = fetcher.fetch(usn = "uuid:empty-loc-001", location = "")

        assertNull("Empty LOCATION must be discarded", device)
        assertEquals("No HTTP request must be made for empty LOCATION", 0, server.requestCount)
    }

    // ---------------------------------------------------------------------------
    // DeviceDescriptionFetcher — XXE hardening (FIX 2)
    // ---------------------------------------------------------------------------

    @Test
    fun `fetcher does not resolve XXE entity — file entity returns empty, device discarded`() = runTest {
        val url = server.url("/desc.xml").toString()
        // XML with a classic XXE entity referencing the local filesystem.
        // The parser must NOT attempt filesystem access; it must either ignore the
        // entity (return empty string) or reject the document — in either case the
        // device is discarded (UDN or friendlyName expansion would yield blank).
        val xxeXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!DOCTYPE root [
              <!ENTITY xxe SYSTEM "file:///etc/passwd">
            ]>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <UDN>&xxe;</UDN>
                <friendlyName>&xxe;</friendlyName>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                    <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                    <controlURL>/cd/control</controlURL>
                    <eventSubURL>/cd/event</eventSubURL>
                    <SCPDURL>/cd/scpd.xml</SCPDURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        server.enqueue(MockResponse().setBody(xxeXml))

        val device = fetcher.fetch(usn = "uuid:xxe-001", location = url)

        // Device must be discarded — entity expansion is blocked, so UDN/friendlyName
        // resolve to blank/empty, which triggers the missing-field discard path.
        assertNull("XXE entity must not be resolved; device with blank UDN/friendlyName must be discarded", device)
    }

    // ---------------------------------------------------------------------------
    // DeviceDescriptionFetcher — SSRF LAN validation (FIX 3)
    // ---------------------------------------------------------------------------

    @Test
    fun `fetcher discards device when LOCATION resolves outside LAN — link-local metadata endpoint`() = runTest {
        // 169.254.169.254 is the cloud metadata endpoint on AWS/GCP/Azure.
        // No HTTP request must be attempted.
        val device = fetcher.fetch(
            usn = "uuid:ssrf-001",
            location = "http://169.254.169.254/foo.xml",
        )

        assertNull("Cloud metadata LOCATION must be discarded before HTTP GET", device)
        // MockWebServer receives zero requests — the guard fires before fetchXml.
        assertEquals("No HTTP request must be made to cloud metadata endpoint", 0, server.requestCount)
    }

    // ---------------------------------------------------------------------------
    // NetworkDiscoveryManager — start() idempotency (FIX 1)
    // ---------------------------------------------------------------------------

    @Test
    fun `start() is idempotent — calling twice does not launch a second collection loop`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url = "http://192.168.1.10:8200/desc.xml"
            val device = makeDevice(uuid = "idem-001", location = url)

            val manager = buildManager(responseFlow, fakeDevices = mapOf(url to device))

            // Call start() twice — second call must be a no-op.
            manager.start()
            manager.start()

            responseFlow.emit(SsdpResponse(usn = "uuid:idem-001", location = url, st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            // Exactly one device (not two) because only one collection loop is running.
            assertEquals(
                "start() called twice must not duplicate discovered devices",
                1,
                manager.discoveredDevices.value.size,
            )
        }

    // ---------------------------------------------------------------------------
    // Wi-Fi interface re-resolution / SsdpClient rebuild (Walked Seam G2 — P1-14)
    // ---------------------------------------------------------------------------

    @Test
    fun `SsdpClient is rebuilt only when the resolved Wi-Fi interface changes`() = runTest {
        // A reliably-present non-loopback... actually the loopback interface is
        // the only interface guaranteed present in a JVM test env; it is a fine
        // stand-in for "some interface" for the change/no-change decision, which
        // compares by interface NAME. Skip if even loopback is unavailable.
        val loopback = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress())
        assumeNotNull(loopback)

        val builtInterfaces = mutableListOf<NetworkInterface?>()
        var resolved: NetworkInterface? = loopback
        val resolver = object : WifiInterfaceResolver {
            override fun resolveWifiInterface(): NetworkInterface? = resolved
        }
        val factory: (NetworkInterface?) -> SsdpClient = { ifc ->
            builtInterfaces.add(ifc)
            FakeSsdpClient(MutableSharedFlow()) // idle client — never emits
        }
        val manager = NetworkDiscoveryManager.createForTest(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob()),
            ssdpClient = FakeSsdpClient(MutableSharedFlow()), // initial, bound to null
            fetcher = fetcher,
            timeSource = SchedulerTimeSource(testScheduler),
            wifiInterfaceResolver = resolver,
            ssdpClientFactory = factory,
            initialWifiInterface = null,
        )

        // Start 1: bound=null, resolved=loopback → CHANGE → rebuild with loopback.
        manager.start()
        advanceUntilIdle()
        assertEquals("First start with a fresh interface must rebuild once", 1, builtInterfaces.size)
        assertEquals(loopback, builtInterfaces[0])
        manager.stopAndJoin()
        advanceUntilIdle()

        // Start 2: bound=loopback, resolved=loopback → NO change → NO rebuild.
        manager.start()
        advanceUntilIdle()
        assertEquals("Restart on the same interface must NOT rebuild", 1, builtInterfaces.size)
        manager.stopAndJoin()
        advanceUntilIdle()

        // Start 3: bound=loopback, resolved=null → CHANGE → rebuild with null.
        resolved = null
        manager.start()
        advanceUntilIdle()
        assertEquals("Interface change to kernel-default must rebuild", 2, builtInterfaces.size)
        assertNull("Rebuild must bind the freshly-resolved (null) interface", builtInterfaces[1])
        manager.stopAndJoin()
        advanceUntilIdle()
    }

    // Walked Seam G2 Cure 1: a same-name/different-ifIndex re-enumeration (radio
    // reset on a fast BSSID roam) must also trigger a rebuild — name alone
    // misses it. NetworkInterface is `final` and the JVM test env only
    // guarantees loopback (fixed OS-assigned index) is present, so this is
    // exercised against the internal WifiInterfaceIdentity descriptor directly,
    // per the production comparison in maybeRebuildSsdpClientForInterface().
    @Test
    fun `interfaceIdentityChanged is true for same name but different ifIndex`() {
        val bound = WifiInterfaceIdentity(name = "wlan0", index = 3)
        val fresh = WifiInterfaceIdentity(name = "wlan0", index = 7)
        assertTrue(
            "Same name, different ifIndex must be reported as a change",
            interfaceIdentityChanged(fresh, bound),
        )
    }

    @Test
    fun `interfaceIdentityChanged is false for identical name and ifIndex`() {
        val bound = WifiInterfaceIdentity(name = "wlan0", index = 3)
        val fresh = WifiInterfaceIdentity(name = "wlan0", index = 3)
        assertEquals(
            "Identical name and ifIndex must NOT be reported as a change",
            false,
            interfaceIdentityChanged(fresh, bound),
        )
    }

    // ---------------------------------------------------------------------------
    // Integration test — real DeviceDescriptionFetcher + MockWebServer (FIX 4)
    // ---------------------------------------------------------------------------

    @Test
    fun `manager emits DiscoveredDevice when real fetcher fetches real mock server description`() =
        runTest {
            // MockWebServer binds to 127.0.0.1 — passes the LAN check (loopback).
            val descUrl = server.url("/desc.xml").toString()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(validDescriptionXml(controlUrl = "/cd/control", udn = "integration-001")),
            )

            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)

            // Wire real fetcher (backed by the MockWebServer OkHttpClient) with a fake SSDP source.
            val fakeSsdp = FakeSsdpClient(responseFlow)
            val manager = NetworkDiscoveryManager.createForTest(
                scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob()),
                ssdpClient = fakeSsdp,
                fetcher = fetcher, // real DeviceDescriptionFetcher pointing at MockWebServer
                timeSource = SchedulerTimeSource(testScheduler), // H6 — see buildManager note
            )

            manager.start()
            responseFlow.emit(
                SsdpResponse(
                    usn = "uuid:integration-001::urn:schemas-upnp-org:device:MediaServer:1",
                    location = descUrl,
                    st = MEDIA_SERVER_ST,
                ),
            )
            advanceUntilIdle()

            val devices = manager.discoveredDevices.value
            assertEquals("Integration: exactly one device must be discovered", 1, devices.size)
            assertEquals("integration-001", devices[0].uuid)
            assertEquals("Test NAS", devices[0].friendlyName)
            assertEquals("ACME Corp", devices[0].manufacturer)
            assertTrue(
                "controlUrl must be absolute HTTP after real fetch",
                devices[0].controlUrl.startsWith("http"),
            )
            assertEquals("Real fetcher must have made exactly one HTTP request", 1, server.requestCount)
        }

    // ---------------------------------------------------------------------------
    // NetworkDiscoveryManager — orchestration tests (use FakeDeviceDescriptionFetcher)
    // ---------------------------------------------------------------------------

    @Test
    fun `uuid deduplication — second SSDP response for same UUID replaces, not appends`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url1 = "http://nas.local:8200/desc1.xml"
            val url2 = "http://nas.local:8200/desc2.xml"
            val deviceV1 = makeDevice(uuid = "test-001", location = url1)
            val deviceV2 = makeDevice(uuid = "test-001", location = url2)

            val manager = buildManager(
                responseFlow,
                fakeDevices = mapOf(url1 to deviceV1, url2 to deviceV2),
            )
            manager.start()

            // First announce
            responseFlow.emit(SsdpResponse(usn = "uuid:test-001", location = url1, st = MEDIA_SERVER_ST))
            advanceUntilIdle()
            assertEquals(1, manager.discoveredDevices.value.size)

            // Second announce — same UUID, different location
            responseFlow.emit(SsdpResponse(usn = "uuid:test-001", location = url2, st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            val devices = manager.discoveredDevices.value
            assertEquals("Re-announce must not append — dedup by UUID", 1, devices.size)
            assertEquals("test-001", devices[0].uuid)
        }

    @Test
    fun `post-fetch-only emission — description fetch failure means no device emitted`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url = "http://nas.local:8200/desc.xml"
            // fakeDevices returns null for this URL → fetch "fails"

            val manager = buildManager(responseFlow, fakeDevices = mapOf(url to null))
            manager.start()

            responseFlow.emit(SsdpResponse(usn = "uuid:fail-001", location = url, st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            assertTrue(
                "No device must be emitted when description fetch fails",
                manager.discoveredDevices.value.isEmpty(),
            )
        }

    @Test
    fun `no-ContentDirectory-service discard — fetch returns null for no-CD device`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url = "http://nas.local:8200/desc-nocd.xml"
            // FakeFetcher returns null (simulating the fetcher discarding the device)

            val manager = buildManager(responseFlow, fakeDevices = mapOf(url to null))
            manager.start()

            responseFlow.emit(SsdpResponse(usn = "uuid:nocd-001", location = url, st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            assertTrue(
                "Device without ContentDirectory:1 service must not be emitted",
                manager.discoveredDevices.value.isEmpty(),
            )
        }

    @Test
    fun `URL absoluteness rejection — relative LOCATION discarded by fetcher`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            // FakeFetcher returns null for relative URL keys (none registered)

            val manager = buildManager(responseFlow, fakeDevices = emptyMap())
            manager.start()

            responseFlow.emit(SsdpResponse(usn = "uuid:rel-001", location = "/relative/path", st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            assertTrue(
                "Device with relative LOCATION must be discarded",
                manager.discoveredDevices.value.isEmpty(),
            )
        }

    @Test
    fun `malformed XML fixture — fetch returns null for malformed XML`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url = "http://nas.local:8200/trunc.xml"
            // FakeFetcher returns null (simulating parse failure)

            val manager = buildManager(responseFlow, fakeDevices = mapOf(url to null))
            manager.start()

            responseFlow.emit(SsdpResponse(usn = "uuid:trunc-001", location = url, st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            assertTrue(
                "Device with malformed XML must be discarded",
                manager.discoveredDevices.value.isEmpty(),
            )
        }

    @Test
    fun `malformed XML fixture — missing UDN returns null from fetcher`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url = "http://nas.local:8200/noudn.xml"

            val manager = buildManager(responseFlow, fakeDevices = mapOf(url to null))
            manager.start()

            responseFlow.emit(SsdpResponse(usn = "uuid:noudn-001", location = url, st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            assertTrue(
                "Device with missing UDN must be discarded",
                manager.discoveredDevices.value.isEmpty(),
            )
        }

    @Test
    fun `USN variant correlation — NOTIFY uuid-X and M-SEARCH uuid-X-urn produce single entry`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url1 = "http://nas.local:8200/desc1.xml"
            val url2 = "http://nas.local:8200/desc2.xml"
            val deviceV1 = makeDevice(uuid = "test-001", location = url1)
            val deviceV2 = makeDevice(uuid = "test-001", location = url2)

            val manager = buildManager(
                responseFlow,
                fakeDevices = mapOf(url1 to deviceV1, url2 to deviceV2),
            )
            manager.start()

            // NOTIFY form: bare UUID USN
            responseFlow.emit(SsdpResponse(usn = "uuid:test-001", location = url1, st = "upnp:rootdevice"))
            advanceUntilIdle()

            // M-SEARCH response form: UUID + service type
            responseFlow.emit(
                SsdpResponse(
                    usn = "uuid:test-001::urn:schemas-upnp-org:device:MediaServer:1",
                    location = url2,
                    st = MEDIA_SERVER_ST,
                ),
            )
            advanceUntilIdle()

            val devices = manager.discoveredDevices.value
            assertEquals(
                "NOTIFY and M-SEARCH forms for the same UDN must produce a single entry",
                1,
                devices.size,
            )
            assertEquals("test-001", devices[0].uuid)
        }

    @Test
    fun `multiple distinct UDNs are all added to the discovered list`() =
        runTest {
            val responseFlow = MutableSharedFlow<SsdpResponse>(extraBufferCapacity = 8)
            val url1 = "http://nas.local:8200/desc1.xml"
            val url2 = "http://nas.local:8201/desc2.xml"
            val deviceA = makeDevice(uuid = "aaa-001", location = url1, friendlyName = "NAS A")
            val deviceB = makeDevice(uuid = "bbb-002", location = url2, friendlyName = "NAS B")

            val manager = buildManager(
                responseFlow,
                fakeDevices = mapOf(url1 to deviceA, url2 to deviceB),
            )
            manager.start()

            responseFlow.emit(SsdpResponse(usn = "uuid:aaa-001", location = url1, st = MEDIA_SERVER_ST))
            advanceUntilIdle()
            responseFlow.emit(SsdpResponse(usn = "uuid:bbb-002", location = url2, st = MEDIA_SERVER_ST))
            advanceUntilIdle()

            assertEquals(2, manager.discoveredDevices.value.size)
        }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    // Extension on TestScope. The manager's SSDP collection loop runs on an
    // UnconfinedTestDispatcher so that coroutines execute eagerly (inline) without
    // needing explicit advanceUntilIdle() calls between emit() and state assertion.
    // The scope is wrapped with SupervisorJob so test failures in child coroutines
    // don't propagate up unexpectedly.
    private fun kotlinx.coroutines.test.TestScope.buildManager(
        responseFlow: MutableSharedFlow<SsdpResponse>,
        fakeDevices: Map<String, DiscoveredDevice?> = emptyMap(),
    ): NetworkDiscoveryManager = NetworkDiscoveryManager(
        scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob()),
        lockProvider = NoOpMulticastLockProvider(),
        ssdpClient = FakeSsdpClient(responseFlow),
        fetcher = FakeDeviceDescriptionFetcher(fakeDevices),
        // H6 (P2-B): scan-window deadline bound to the shared test scheduler so
        // advanceUntilIdle can drive the window's poll loop to closure.
        timeSource = SchedulerTimeSource(testScheduler),
    )

    // ---------------------------------------------------------------------------
    // XML fixtures
    // ---------------------------------------------------------------------------

    private fun validDescriptionXml(
        controlUrl: String,
        udn: String = "test-001",
        friendlyName: String = "Test NAS",
        manufacturer: String = "ACME Corp",
        serviceType: String = "urn:schemas-upnp-org:service:ContentDirectory:1",
    ) = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <UDN>uuid:$udn</UDN>
            <friendlyName>$friendlyName</friendlyName>
            <manufacturer>$manufacturer</manufacturer>
            <modelName>NAS v1</modelName>
            <serviceList>
              <service>
                <serviceType>$serviceType</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>$controlUrl</controlURL>
                <eventSubURL>/cd/event</eventSubURL>
                <SCPDURL>/cd/scpd.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private fun validDescriptionXmlNoManufacturer(controlUrl: String) = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <UDN>uuid:no-mfr-001</UDN>
            <friendlyName>No Manufacturer NAS</friendlyName>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>$controlUrl</controlURL>
                <eventSubURL>/cd/event</eventSubURL>
                <SCPDURL>/cd/scpd.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private fun descriptionXmlNoContentDirectory() = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <UDN>uuid:no-cd-001</UDN>
            <friendlyName>No CD Device</friendlyName>
            <manufacturer>Generic</manufacturer>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                <controlURL>/avt/control</controlURL>
                <eventSubURL>/avt/event</eventSubURL>
                <SCPDURL>/avt/scpd.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private fun descriptionXmlMissingUdn() = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <friendlyName>No UDN Device</friendlyName>
            <manufacturer>Generic</manufacturer>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>/cd/control</controlURL>
                <eventSubURL>/cd/event</eventSubURL>
                <SCPDURL>/cd/scpd.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private fun descriptionXmlMissingFriendlyName() = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <UDN>uuid:no-name-001</UDN>
            <manufacturer>Generic</manufacturer>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>/cd/control</controlURL>
                <eventSubURL>/cd/event</eventSubURL>
                <SCPDURL>/cd/scpd.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private fun descriptionXmlFtpControlUrl() = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <UDN>uuid:bad-ctrl-001</UDN>
            <friendlyName>Bad Control URL Device</friendlyName>
            <manufacturer>Generic</manufacturer>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>ftp://bad-scheme/control</controlURL>
                <eventSubURL>/cd/event</eventSubURL>
                <SCPDURL>/cd/scpd.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private fun makeDevice(
        uuid: String,
        location: String,
        friendlyName: String = "Test NAS",
        manufacturer: String? = "ACME Corp",
        controlUrl: String = "http://nas.local:8200/cd/control",
    ) = DiscoveredDevice(
        uuid = uuid,
        location = location,
        friendlyName = friendlyName,
        manufacturer = manufacturer,
        controlUrl = controlUrl,
    )

    private companion object {
        private const val MEDIA_SERVER_ST = "urn:schemas-upnp-org:device:MediaServer:1"
    }
}

// ---------------------------------------------------------------------------
// Test doubles
// ---------------------------------------------------------------------------

/**
 * Fake [SsdpClient] whose [responses] flow is driven by an external
 * [MutableSharedFlow]. Allows tests to inject SSDP events without
 * opening a real multicast socket.
 *
 * Accepts a [MutableSharedFlow] of [SsdpResponse] for test ergonomics —
 * each emitted response is automatically wrapped in [SsdpEvent.Discovered].
 */
private class FakeSsdpClient(
    private val flow: MutableSharedFlow<SsdpResponse>,
) : SsdpClient() {
    override val responses: Flow<SsdpEvent> = flow.map { r -> SsdpEvent.Discovered(r) }
    override fun close() = Unit
}

/**
 * Fake [DeviceDescriptionFetcher] for manager orchestration tests. Returns a
 * pre-configured [DiscoveredDevice] (or null) based on the requested location
 * URL. Fully synchronous — no OkHttp, no thread-pool, no advanceUntilIdle races.
 *
 * @param devicesByLocation Map from LOCATION URL → device to return (null = fetch failure).
 */
private class FakeDeviceDescriptionFetcher(
    private val devicesByLocation: Map<String, DiscoveredDevice?>,
) : DeviceDescriptionFetcher() {
    override suspend fun fetch(usn: String, location: String): DiscoveredDevice? =
        devicesByLocation[location]
}
