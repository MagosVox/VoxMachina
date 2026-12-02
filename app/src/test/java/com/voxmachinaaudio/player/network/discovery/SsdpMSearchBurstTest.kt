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

import com.voxmachinaaudio.player.network.mainSourceFile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * Risen Wire robustness wave — R-6: M-SEARCH burst repetition.
 *
 * UDA 1.1 §1.3.2 recommends sending the search request more than once — WiFi
 * multicast is lossy and a single dropped datagram silently costs the whole
 * scan window. [SsdpClient.sendMSearch] sends [SsdpClient.MSEARCH_REPEAT_COUNT]
 * identical copies spaced [SsdpClient.MSEARCH_REPEAT_SPACING_MS] apart;
 * duplicate responses are collapsed downstream (per-LOCATION fetch dedup +
 * UUID-keyed device merge in NetworkDiscoveryManager).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SsdpMSearchBurstTest {

    /**
     * Socket double that counts sends without touching the network.
     * [failCopies] names which copies (0-based) throw — Witnessed Search tests.
     */
    private class CountingMulticastSocket(
        private val failCopies: Set<Int> = emptySet(),
    ) : MulticastSocket(0) {
        val sent = AtomicInteger(0)
        val attempts = AtomicInteger(0)
        val payloads = mutableListOf<ByteArray>()
        override fun send(p: DatagramPacket) {
            val i = attempts.getAndIncrement()
            if (i in failCopies) throw java.net.SocketException("Socket closed (copy $i)")
            sent.incrementAndGet()
            payloads.add(p.data.copyOfRange(p.offset, p.offset + p.length))
        }
    }

    // ---------------------------------------------------------------------------
    // Rite of the Witnessed Search (SW-P1-5) — a burst that sent nothing throws
    // ---------------------------------------------------------------------------

    @Test
    fun `Witnessed Search -- when every copy fails to send the burst throws the socket failure`() = runTest {
        val sock = CountingMulticastSocket(failCopies = setOf(0, 1, 2))
        try {
            val client = SsdpClient()
            val thrown = runCatching {
                client.sendMSearch(sock, InetAddress.getByName(SsdpClient.MULTICAST_GROUP))
            }.exceptionOrNull()
            assertTrue("a burst with zero copies sent must throw", thrown is java.net.SocketException)
            assertEquals("every copy is still attempted", SsdpClient.MSEARCH_REPEAT_COUNT, sock.attempts.get())
            assertEquals(0, sock.sent.get())
        } finally {
            sock.close()
        }
    }

    @Test
    fun `Witnessed Search -- one lost copy of three is a sent search, not a failure`() = runTest {
        val sock = CountingMulticastSocket(failCopies = setOf(1))
        try {
            val client = SsdpClient()
            client.sendMSearch(sock, InetAddress.getByName(SsdpClient.MULTICAST_GROUP))
            assertEquals(SsdpClient.MSEARCH_REPEAT_COUNT, sock.attempts.get())
            assertEquals(SsdpClient.MSEARCH_REPEAT_COUNT - 1, sock.sent.get())
        } finally {
            sock.close()
        }
    }

    @Test
    fun `Witnessed Search -- sendMSearchNow with no live socket throws instead of returning silently`() = runTest {
        val client = SsdpClient()
        val thrown = runCatching { client.sendMSearchNow() }.exceptionOrNull()
        assertTrue("no live socket must be reported, not swallowed", thrown is IllegalStateException)
    }

    @Test
    fun `sendMSearch transmits exactly MSEARCH_REPEAT_COUNT identical copies`() = runTest {
        val sock = CountingMulticastSocket()
        try {
            val client = SsdpClient()
            client.sendMSearch(sock, InetAddress.getByName(SsdpClient.MULTICAST_GROUP))

            assertEquals(SsdpClient.MSEARCH_REPEAT_COUNT, sock.sent.get())
            val first = sock.payloads.first()
            assertTrue(
                "every burst copy must be byte-identical",
                sock.payloads.all { it.contentEquals(first) },
            )
        } finally {
            sock.close()
        }
    }

    // ---------------------------------------------------------------------------
    // Rite of the Cleared Dockets, G1, D-WS-8(i) — a mid-burst cancellation
    // must never be logged as "failed"
    // ---------------------------------------------------------------------------

    /** Reflection injector for [SsdpClient]'s private `socket` field — the only
     *  production path that populates it is collecting [SsdpClient.responses],
     *  which this test does not want to stand up just to reach
     *  [SsdpClient.sendMSearchNow]'s live-socket branch. */
    private fun SsdpClient.injectSocket(sock: MulticastSocket) {
        val field = SsdpClient::class.java.getDeclaredField("socket")
        field.isAccessible = true
        field.set(this, sock)
    }

    /**
     * TA1 (what tested): Launches a coroutine calling [SsdpClient.sendMSearchNow]
     *   against a socket double, lets it reach its first inter-copy `delay()`
     *   suspension, cancels it, and asserts `job.isCancelled` is `true`. Rite
     *   of the Cleared Dockets, G1, F2 (Logis P2) — renamed from an earlier
     *   revision's "job ends... propagates" wording to match what this test
     *   actually asserts (`job.isCancelled`): a `launch`ed job's own
     *   cancellation is observed at the join, not by the test catching a
     *   rethrown exception itself.
     *
     * TA2 (user-observable): A listener cancelling an SSDP scan mid-burst
     *   (dismissing the discovery UI, navigating away) sees the search
     *   actually stop — never a phantom "scan failed" log entry or status
     *   that would misreport ordinary teardown as a real search failure.
     *
     * TA3 (semantics): Preserves D-WS-8(i) — a mid-burst cancellation is
     *   ordinary structured-concurrency teardown, never logged as "failed".
     *   This test's own assertion cannot directly inspect `Log.w` output (the
     *   module's `unitTests.isReturnDefaultValues = true` stub makes it a
     *   silent no-op with no Robolectric shadow attached here); the sibling
     *   source-shape pin below is what actually locks the catch-order
     *   guarantee that keeps a cancellation out of the failure log path.
     */
    @Test
    fun `sendMSearchNow's job ends cancelled, not failed, after a mid-burst cancellation`() = runTest {
        val client = SsdpClient()
        client.injectSocket(CountingMulticastSocket())
        val job = launch {
            // Real cancellation must land while sendMSearch's own delay()
            // between copies is suspended — mirrors
            // JellyfinDiscoveryProbeTest's own "cancelling the caller during
            // the window" idiom (the production trigger, per D-WS-8(i)'s own
            // KDoc: cancellation during the burst's inter-copy delay, never
            // inside the per-copy runCatching { sock.send(...) } block).
            client.sendMSearchNow()
        }
        runCurrent() // let the coroutine reach its first delay() suspension
        job.cancel()
        job.join()
        assertTrue("cancelling mid-burst must actually cancel the job", job.isCancelled)
    }

    /**
     * TA1 (what tested): Source-shape pin (mirrors the house idiom
     *   `LevelVoiceSourceGrepTest` already uses for behaviour that cannot be
     *   observed via Log assertions without a static-mocking dependency this
     *   module does not carry) — reads `SsdpClient.kt`'s own text and asserts
     *   the `catch (e: kotlin.coroutines.cancellation.CancellationException)`
     *   arm inside [SsdpClient.sendMSearchNow] appears textually BEFORE its
     *   `catch (e: Exception)` arm.
     *
     * TA2 (user-observable): A listener cancelling an SSDP scan mid-burst
     *   never sees that cancellation misreported as a scan failure — Kotlin's
     *   catch-order-matters semantics mean a CancellationException reaching
     *   the generic arm first would be logged as "failed", which D-WS-8(i)
     *   exists to prevent.
     *
     * TA3 (semantics): Preserves D-WS-8(i) — the CancellationException catch
     *   must precede the generic Exception catch textually, the only way
     *   Kotlin's catch-order actually enforces "never logged as failed".
     */
    @Test
    fun `sendMSearchNow's CancellationException catch precedes its generic Exception catch in source`() {
        val file = mainSourceFile("com/voxmachinaaudio/player/network/discovery/SsdpClient.kt")
        assertTrue("SsdpClient.kt not found -- pin's home file moved", file.exists())
        val src = file.readText()

        val fnIndex = src.indexOf("fun sendMSearchNow()")
        assertTrue("sendMSearchNow signature not found -- pin's anchor moved", fnIndex >= 0)
        val cancellationCatchIndex = src.indexOf("catch (e: kotlin.coroutines.cancellation.CancellationException)", fnIndex)
        val genericCatchIndex = src.indexOf("catch (e: Exception)", fnIndex)
        assertTrue("CancellationException catch not found within sendMSearchNow", cancellationCatchIndex >= 0)
        assertTrue("generic Exception catch not found within sendMSearchNow", genericCatchIndex >= 0)
        assertTrue(
            "the CancellationException catch must precede the generic Exception catch",
            cancellationCatchIndex < genericCatchIndex,
        )
    }

    @Test
    fun `burst constants are pinned inside the scan window budget`() {
        // 3 copies spaced 300ms = 600ms of burst, well inside the 8s window.
        assertEquals(3, SsdpClient.MSEARCH_REPEAT_COUNT)
        assertEquals(300L, SsdpClient.MSEARCH_REPEAT_SPACING_MS)
        assertTrue(
            (SsdpClient.MSEARCH_REPEAT_COUNT - 1) * SsdpClient.MSEARCH_REPEAT_SPACING_MS <
                NetworkDiscoveryManager.SCAN_WINDOW_MS,
        )
    }

    // ---------------------------------------------------------------------------
    // Rite of the Cleared Dockets, G1 CODA, C3 — SsdpClient.responses' own
    // socket-setup-outside-try leak, sibling of GdmClient.discover()'s F4 cure.
    // [SsdpClient.responses] is a cold Flow builder that constructs its OWN
    // MulticastSocket internally (no injection seam) and binds a real fixed
    // port + joins a real multicast group — exercising a real join failure
    // live would require yanking the emulator's WiFi mid-test, which this
    // JVM suite cannot do. A source-shape pin is the same house idiom
    // GdmClientTest's own "discover's socket setup runs inside the try" test
    // uses for the identical shape on GdmClient.discover() — disclosed here
    // rather than a live socket-failure exercise (Fabricator brief C3).
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): Source-shape pin — reads `SsdpClient.kt`'s own text
     *   and asserts textual ordering inside the `responses` flow builder:
     *   `MulticastSocket(null)` construction precedes the `try`;
     *   `sock.bind(`/`sock.joinGroup(` appear between the `try` and its
     *   `finally`; `sock.leaveGroup(`/`sock.close()` appear inside the
     *   `finally`.
     *
     * TA2 (user-observable): If an SSDP scan's socket setup fails to bind or
     *   join its multicast group (a realistic `ENODEV` when WiFi drops mid-
     *   setup), the OS socket handle is still released — no leaked file
     *   descriptor accumulating across repeated failed scans, which would
     *   eventually exhaust the app's socket quota and break unrelated
     *   network features on the same device.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1 CODA,
     *   C3 cure — mirrors GdmClient.discover()'s own F4 shape EXACTLY: every
     *   setup step that can throw (`reuseAddress`, `bind`, `timeToLive`,
     *   `soTimeout`, `joinGroup`, `setNetworkInterface`) runs inside
     *   `try`/`finally`, so a throw there still reaches `leaveGroup`/`close`
     *   rather than leaking the socket. Before C3, this class ran the whole
     *   setup block in a `.apply { }` OUTSIDE the try — the identical defect
     *   shape the G1 rite cured in `GdmClient` at F4, undocketed here until
     *   the post-seal Errant's Attack 5 P2 ("truing one pin obliges all
     *   siblings" not applied).
     */
    @Test
    fun `responses' socket setup runs inside the try, not before it -- a setup throw cannot leak the socket`() {
        val file = mainSourceFile("com/voxmachinaaudio/player/network/discovery/SsdpClient.kt")
        assertTrue("SsdpClient.kt not found -- pin's home file moved", file.exists())
        val src = file.readText()

        val fnIndex = src.indexOf("val responses: Flow<SsdpEvent> = flow {")
        assertTrue("responses flow builder not found -- pin's anchor moved", fnIndex >= 0)
        val constructIndex = src.indexOf("val sock = MulticastSocket(null)", fnIndex)
        val tryIndex = src.indexOf("try {", fnIndex)
        val bindIndex = src.indexOf("sock.bind(", fnIndex)
        val joinIndex = src.indexOf("sock.joinGroup(", fnIndex)
        val finallyIndex = src.indexOf("} finally {", fnIndex)
        val leaveGroupIndex = src.indexOf("sock.leaveGroup(", fnIndex)
        val closeIndex = src.indexOf("sock.close()", fnIndex)

        assertTrue("MulticastSocket construction not found", constructIndex >= 0)
        assertTrue("try block start not found", tryIndex >= 0)
        assertTrue("sock.bind( not found", bindIndex >= 0)
        assertTrue("sock.joinGroup( not found", joinIndex >= 0)
        assertTrue("finally block not found", finallyIndex >= 0)
        assertTrue("sock.leaveGroup( not found", leaveGroupIndex >= 0)
        assertTrue("sock.close() not found", closeIndex >= 0)

        // Construction precedes the try (nothing to close if construction
        // itself throws); every setup step that CAN throw (bind, joinGroup)
        // is textually between the try and its finally -- so a throw there
        // still reaches the finally's leaveGroup/close, not leaked past it.
        assertTrue("socket construction must precede the try block", constructIndex < tryIndex)
        assertTrue("bind must be inside the try (after try, before finally)", bindIndex in tryIndex..finallyIndex)
        assertTrue("joinGroup must be inside the try (after try, before finally)", joinIndex in tryIndex..finallyIndex)
        assertTrue("leaveGroup must be inside the finally", leaveGroupIndex > finallyIndex)
        assertTrue("close must be inside the finally", closeIndex > finallyIndex)
    }
}
