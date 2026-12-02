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

package com.voxmachinaaudio.player.network.jellyfin

import com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome
import com.voxmachinaaudio.player.network.mainSourceFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Native Tongues G2 Gate C wave 1 — [JellyfinDiscoveryProbe]. Pure-JVM
 * loopback-socket harness, no Robolectric: a "fake server" [DatagramSocket]
 * bound to an ephemeral port stands in for a Jellyfin server on UDP 7359,
 * with [JellyfinDiscoveryProbe.probe] pointed at it via the injectable
 * `target` parameter (production always defaults to
 * [JellyfinDiscoveryProbe.DEFAULT_TARGET]; `255.255.255.255` is not
 * reachable/bindable from a test JVM).
 */
class JellyfinDiscoveryProbeTest {

    /** A loopback-bound receiver standing in for the Jellyfin server. */
    private fun fakeServer(): DatagramSocket =
        DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }

    private fun DatagramSocket.asTarget(): InetSocketAddress =
        InetSocketAddress(InetAddress.getLoopbackAddress(), localPort)

    /** Unwraps a [DiscoveryPrefillOutcome.Found]'s candidates, or fails the
     *  test with the outcome's actual (non-Found) shape. */
    private fun DiscoveryPrefillOutcome<JellyfinDiscoveryHint>.foundHints(): List<JellyfinDiscoveryHint> {
        val found = this as? DiscoveryPrefillOutcome.Found
            ?: throw AssertionError("expected Found, got $this")
        return found.candidates
    }

    // -------------------------------------------------------------------
    // Probe payload
    // -------------------------------------------------------------------

    @Test
    fun `PROBE_PAYLOAD matches the AutoDiscoveryHost Contains literal exactly`() {
        // AutoDiscoveryHost.cs: text.Contains("who is JellyfinServer?", OrdinalIgnoreCase).
        // Casing is server-side irrelevant but spacing/punctuation must be exact.
        assertEquals("who is JellyfinServer?", JellyfinDiscoveryProbe.PROBE_PAYLOAD)
    }

    // -------------------------------------------------------------------
    // Staggered sends
    // -------------------------------------------------------------------

    @Test
    fun `probe sends exactly SEND_COUNT byte-identical copies of the payload`() = runBlocking {
        val server = fakeServer()
        val received = CopyOnWriteArrayList<ByteArray>()
        val receiverJob = launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            repeat(JellyfinDiscoveryProbe.SEND_COUNT) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    server.receive(packet)
                    received.add(packet.data.copyOfRange(packet.offset, packet.offset + packet.length))
                } catch (e: SocketTimeoutException) {
                    // Window elapsed before all copies arrived — caught by the size assertion below.
                }
            }
        }

        JellyfinDiscoveryProbe.probe(windowMs = 2_000, target = server.asTarget())
        receiverJob.join()
        server.close()

        assertEquals(JellyfinDiscoveryProbe.SEND_COUNT, received.size)
        val expected = JellyfinDiscoveryProbe.PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
        received.forEach { assertArrayEquals(expected, it) }
    }

    @Test
    fun `probe staggers sends roughly SEND_SPACING_MS apart`() = runBlocking {
        val server = fakeServer()
        val arrivalNanos = CopyOnWriteArrayList<Long>()
        val receiverJob = launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            repeat(JellyfinDiscoveryProbe.SEND_COUNT) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    server.receive(packet)
                    arrivalNanos.add(System.nanoTime())
                } catch (e: SocketTimeoutException) {
                    // Handled by size assertions below.
                }
            }
        }

        JellyfinDiscoveryProbe.probe(windowMs = 2_000, target = server.asTarget())
        receiverJob.join()
        server.close()

        assertEquals(JellyfinDiscoveryProbe.SEND_COUNT, arrivalNanos.size)
        val gapsMs = arrivalNanos.zipWithNext { a, b -> (b - a) / 1_000_000L }
        // Generous tolerance for CI scheduling jitter — the point under test is
        // that sends are staggered across the window (not a single burst at t=0),
        // not exact millisecond precision.
        gapsMs.forEach { gap ->
            assertTrue(
                "expected each gap near ${JellyfinDiscoveryProbe.SEND_SPACING_MS}ms, got ${gap}ms",
                gap in 100..2_000,
            )
        }
    }

    // -------------------------------------------------------------------
    // Reply parsing
    // -------------------------------------------------------------------

    /**
     * TA1 (what tested): Sends a well-formed JSON reply from a fake server;
     *   asserts the returned [DiscoveryPrefillOutcome] is [DiscoveryPrefillOutcome.Found]
     *   (Rite of the Cleared Dockets, G1, call 3 — `outcome.foundHints()`
     *   unwraps it, failing loudly on any other outcome shape) carrying one
     *   hint with the reply's `Address`/`Name`/`Id` fields.
     *
     * TA2 (user-observable): A Jellyfin server answering the LAN probe
     *   appears as a selectable prefill chip in the enroll dialog with its
     *   own name shown, not just a bare address.
     *
     * TA3 (semantics): Preserves §2.3(f) — a discovery hint prefills the
     *   address field only; unchanged by the G1 typed-outcome migration.
     */
    @Test
    fun `probe parses a golden reply including lenient unknown fields`() = runBlocking {
        val server = fakeServer()
        val replyJson = """
            {"Address":"http://192.168.1.50:8096","Id":"abc123","Name":"MyServer","EndpointAddress":"192.168.1.50"}
        """.trimIndent()
        val respondJob = launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            val packet = DatagramPacket(buf, buf.size)
            try {
                server.receive(packet)
                val replyBytes = replyJson.toByteArray(Charsets.UTF_8)
                server.send(DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port))
            } catch (e: SocketTimeoutException) {
                // No probe arrived — handled by the assertion failing below.
            }
        }

        val outcome = JellyfinDiscoveryProbe.probe(windowMs = 2_000, target = server.asTarget())
        respondJob.join()
        server.close()

        val hints = outcome.foundHints()
        assertEquals(1, hints.size)
        val hint = hints.single()
        assertEquals("http://192.168.1.50:8096", hint.address)
        assertEquals("MyServer", hint.name)
        assertEquals("abc123", hint.id)
    }

    /**
     * TA1 (what tested): Sends a reply JSON carrying only `Address`; asserts
     *   the outcome is [DiscoveryPrefillOutcome.Found] with one hint whose
     *   `name`/`id` are `null`.
     *
     * TA2 (user-observable): A Jellyfin server whose reply omits optional
     *   fields still appears as a usable prefill chip (address only), rather
     *   than being dropped from the discovery list entirely.
     *
     * TA3 (semantics): Preserves [JellyfinDiscoveryHint]'s own KDoc —
     *   `address` is the sole mandatory field; a hint with no address is
     *   useless and dropped, but a hint missing only advisory fields is not.
     */
    @Test
    fun `probe tolerates a reply missing optional fields`() = runBlocking {
        val server = fakeServer()
        val replyJson = """{"Address":"http://192.168.1.51:8096"}"""
        val respondJob = launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            val packet = DatagramPacket(buf, buf.size)
            try {
                server.receive(packet)
                val replyBytes = replyJson.toByteArray(Charsets.UTF_8)
                server.send(DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port))
            } catch (e: SocketTimeoutException) {
                // Handled below.
            }
        }

        val outcome = JellyfinDiscoveryProbe.probe(windowMs = 2_000, target = server.asTarget())
        respondJob.join()
        server.close()

        val hints = outcome.foundHints()
        assertEquals(1, hints.size)
        val hint = hints.single()
        assertEquals("http://192.168.1.51:8096", hint.address)
        assertEquals(null, hint.name)
        assertEquals(null, hint.id)
    }

    // -------------------------------------------------------------------
    // Malformed reply / dedup
    // -------------------------------------------------------------------

    /**
     * TA1 (what tested): First probe copy answered with garbage JSON, the
     *   rest with a valid reply; asserts the outcome is [DiscoveryPrefillOutcome.Found]
     *   with exactly one hint (the valid one).
     *
     * TA2 (user-observable): One malformed/corrupted reply on the LAN never
     *   prevents a listener from seeing every OTHER server that answered
     *   correctly in the same search window.
     *
     * TA3 (semantics): Preserves [JellyfinDiscoveryProbe.probe]'s own
     *   "malformed reply is skipped; it never aborts the receive loop"
     *   contract (see [JellyfinDiscoveryProbe]'s private `parseReply` KDoc).
     */
    @Test
    fun `malformed reply is skipped without aborting the window`() = runBlocking {
        val server = fakeServer()
        val validJson = """{"Address":"http://192.168.1.52:8096","Name":"Valid"}"""
        val respondJob = launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            // Reply to every probe copy received: first with garbage, rest with a
            // valid reply — proves one malformed datagram never kills the loop.
            repeat(JellyfinDiscoveryProbe.SEND_COUNT) { i ->
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    server.receive(packet)
                    val body = if (i == 0) "{not valid json" else validJson
                    val replyBytes = body.toByteArray(Charsets.UTF_8)
                    server.send(DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port))
                } catch (e: SocketTimeoutException) {
                    // Handled below.
                }
            }
        }

        val outcome = JellyfinDiscoveryProbe.probe(windowMs = 2_000, target = server.asTarget())
        respondJob.join()
        server.close()

        val hints = outcome.foundHints()
        assertEquals(1, hints.size)
        assertEquals("http://192.168.1.52:8096", hints.single().address)
    }

    /**
     * TA1 (what tested): All three staggered probe copies answered from the
     *   same address; asserts the outcome's [DiscoveryPrefillOutcome.Found]
     *   candidates collapse to exactly one hint.
     *
     * TA2 (user-observable): A single Jellyfin server that answers more than
     *   one of the probe's repeated copies appears exactly ONCE in the
     *   listener's discovery list, never duplicated.
     *
     * TA3 (semantics): Preserves [JellyfinDiscoveryProbe.probe]'s own
     *   "Dedup by address... first reply for a given address wins" contract.
     */
    @Test
    fun `duplicate replies for the same address are deduplicated`() = runBlocking {
        val server = fakeServer()
        val replyJson = """{"Address":"http://192.168.1.53:8096","Name":"Dup"}"""
        val respondJob = launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            repeat(JellyfinDiscoveryProbe.SEND_COUNT) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    server.receive(packet)
                    val replyBytes = replyJson.toByteArray(Charsets.UTF_8)
                    server.send(DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port))
                } catch (e: SocketTimeoutException) {
                    // Handled below.
                }
            }
        }

        val outcome = JellyfinDiscoveryProbe.probe(windowMs = 2_000, target = server.asTarget())
        respondJob.join()
        server.close()

        // Three staggered sends each answered — the probe collapses all three
        // replies (same Address field) down to one hint.
        assertEquals(1, outcome.foundHints().size)
    }

    // -------------------------------------------------------------------
    // Broadcast interface pin (W-C1a Noosphericus P2-8)
    // -------------------------------------------------------------------

    @Test
    fun `isLimitedBroadcast recognises only 255_255_255_255`() {
        assertTrue(JellyfinDiscoveryProbe.isLimitedBroadcast(JellyfinDiscoveryProbe.DEFAULT_TARGET))
        assertTrue(
            !JellyfinDiscoveryProbe.isLimitedBroadcast(
                InetSocketAddress(InetAddress.getLoopbackAddress(), 7359),
            ),
        )
        assertTrue(
            !JellyfinDiscoveryProbe.isLimitedBroadcast(
                InetSocketAddress.createUnresolved("example.invalid", 7359),
            ),
        )
    }

    @Test
    fun `localBindAddressFor never pins for a non-broadcast target and degrades to wildcard on a null resolver`() {
        val loopbackTarget = InetSocketAddress(InetAddress.getLoopbackAddress(), 7359)
        val countingResolver = object : com.voxmachinaaudio.player.network.discovery.WifiInterfaceResolver {
            var calls = 0
            override fun resolveWifiInterface(): java.net.NetworkInterface? {
                calls++
                return null
            }
        }

        // Unicast/loopback target: routing is destination-driven — the
        // resolver must not even be consulted (class KDoc "Interface pin").
        val forLoopback = JellyfinDiscoveryProbe.localBindAddressFor(loopbackTarget, countingResolver)
        assertTrue(forLoopback.address.isAnyLocalAddress)
        assertEquals(0, countingResolver.calls)

        // Broadcast target + no resolvable interface: graceful wildcard degrade.
        val forBroadcast = JellyfinDiscoveryProbe.localBindAddressFor(
            JellyfinDiscoveryProbe.DEFAULT_TARGET,
            countingResolver,
        )
        assertTrue(forBroadcast.address.isAnyLocalAddress)
        assertEquals(1, countingResolver.calls)
    }

    @Test
    fun `localBindAddressFor degrades to wildcard when the resolved interface carries no site-local IPv4`() {
        // The loopback interface is a real NetworkInterface with no
        // site-local IPv4 — stands in for a resolver hit that cannot
        // actually supply a bindable LAN address.
        val loopbackIface = java.net.NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress())
        val resolver = object : com.voxmachinaaudio.player.network.discovery.WifiInterfaceResolver {
            override fun resolveWifiInterface(): java.net.NetworkInterface? = loopbackIface
        }

        val bind = JellyfinDiscoveryProbe.localBindAddressFor(JellyfinDiscoveryProbe.DEFAULT_TARGET, resolver)
        assertTrue(bind.address.isAnyLocalAddress)
    }

    // -------------------------------------------------------------------
    // Failure / bounded-window discipline
    // -------------------------------------------------------------------

    /**
     * TA1 (what tested): Calls [JellyfinDiscoveryProbe.probe] with an
     *   unresolvable target (every send fails); asserts the outcome is
     *   [DiscoveryPrefillOutcome.CouldNotSearch], never a thrown exception.
     *
     * TA2 (user-observable): A device that cannot even get a Jellyfin search
     *   onto the wire (no route, DNS/interface resolution failure) tells the
     *   listener "the search could not reach your network from this device",
     *   distinctly from an ordinary "nothing answered" — the enroll dialog
     *   never crashes or shows a blank/frozen search area either way.
     *
     * TA3 (semantics): Preserves [JellyfinDiscoveryProbe]'s own class KDoc
     *   "Never gates enrollment" never-throws contract, and the Rite of the
     *   Cleared Dockets, G1, call 3 typed-outcome distinction between
     *   [DiscoveryPrefillOutcome.CouldNotSearch] and [DiscoveryPrefillOutcome.NoneAnswered].
     */
    @Test
    fun `probe never throws when the target is unresolvable -- reported as CouldNotSearch, not an exception`() = runBlocking {
        val target = InetSocketAddress.createUnresolved("invalid.jellyfin.discovery.test.invalid", 7359)

        // Rite of the Cleared Dockets, G1, call 3 — every send against an
        // unresolvable target fails, so the search never left the device:
        // CouldNotSearch, not the pre-existing (now indistinguishable from
        // NoneAnswered) empty list.
        val outcome = JellyfinDiscoveryProbe.probe(windowMs = 500, target = target)

        assertTrue("expected CouldNotSearch, got $outcome", outcome is DiscoveryPrefillOutcome.CouldNotSearch)
    }

    /**
     * TA1 (what tested): Calls [JellyfinDiscoveryProbe.probe] against a bound,
     *   reachable server that never replies; asserts the outcome equals
     *   [DiscoveryPrefillOutcome.NoneAnswered] exactly.
     *
     * TA2 (user-observable): An ordinary, unremarkable "no Jellyfin server on
     *   this network answered" search shows the lane's existing "nothing has
     *   answered, enter the server's address directly" copy — never the distinct
     *   "could not reach your network" local-fault line, which would
     *   incorrectly point a listener at their own device instead of their
     *   server being offline/unreachable.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, call 3
     *   typed-outcome distinction — [DiscoveryPrefillOutcome.NoneAnswered]
     *   means the search left the device (the kernel accepted at least one copy);
     *   [DiscoveryPrefillOutcome.CouldNotSearch] means it never left the
     *   device. The two are never conflated.
     */
    @Test
    fun `probe reports NoneAnswered when the search reached the wire but no reply arrives within the window`() = runBlocking {
        val server = fakeServer() // bound and reachable, never replies

        val outcome = JellyfinDiscoveryProbe.probe(windowMs = 600, target = server.asTarget())
        server.close()

        assertEquals(DiscoveryPrefillOutcome.NoneAnswered, outcome)
    }

    @Test
    fun `probe terminates at the bounded window, not early and not indefinitely`() = runBlocking {
        val server = fakeServer() // never replies
        val startNanos = System.nanoTime()

        JellyfinDiscoveryProbe.probe(windowMs = 600, target = server.asTarget())

        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        server.close()

        assertTrue("expected elapsed >= window (600ms), got ${elapsedMs}ms", elapsedMs >= 600)
        // Generous ceiling — bounded means "does not hang," not millisecond-exact.
        assertTrue("expected elapsed to stay bounded, got ${elapsedMs}ms", elapsedMs < 3_000)
    }

    // -------------------------------------------------------------------
    // Cancellation teardown
    // -------------------------------------------------------------------

    @Test
    fun `cancelling the caller during the window tears down promptly`() = runBlocking {
        val server = fakeServer()

        withTimeout(3_000) {
            val job = launch { JellyfinDiscoveryProbe.probe(windowMs = 10_000, target = server.asTarget()) }
            kotlinx.coroutines.delay(150)
            job.cancel()
            job.join()
        }

        server.close()
        // Reaching here without withTimeout firing proves the NonCancellable
        // socket-close teardown completed instead of the probe riding out the
        // full 10s window or hanging forever on a closed-but-unclosed socket.
    }

    /**
     * TA1 (what tested): Launches [JellyfinDiscoveryProbe.probe] with a 10s
     *   window, delays 1200ms (past `SEND_COUNT`'s ~800ms send phase, landing
     *   inside the receive loop), then cancels the job; asserts the job ends
     *   cancelled and total elapsed time stays well under the 10s window.
     *
     * TA2 (user-observable): A listener backgrounding or dismissing the enroll
     *   dialog mid-search sees the discovery UI tear down promptly (socket
     *   closed, coroutine ended) rather than the app appearing to hang or
     *   silently keep searching in the background for up to the full window.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, H3
     *   (Noosphericus P2) `coroutineContext.isActive` guard on the receive
     *   loop — without it, a cancellation raised between two blocking
     *   `receive()` calls is observed only once the wall-clock deadline
     *   elapses, not promptly, mirroring
     *   [com.voxmachinaaudio.player.network.plex.GdmClient.collectReplies]'s
     *   own liveness-guard idiom.
     */
    @Test
    fun `cancelling during the receive phase tears down promptly, well before the window elapses`() = runBlocking {
        val server = fakeServer()
        val startNanos = System.nanoTime()

        val job = launch { JellyfinDiscoveryProbe.probe(windowMs = 10_000, target = server.asTarget()) }
        // All SEND_COUNT sends complete by roughly (SEND_COUNT-1)*SEND_SPACING_MS
        // (~800ms) -- delaying past that lands the cancellation squarely inside
        // the receive loop, not the send phase.
        kotlinx.coroutines.delay(1_200)
        job.cancel()
        job.join()

        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        server.close()

        assertTrue("cancelling in the receive phase must actually cancel the job", job.isCancelled)
        assertTrue(
            "H3 -- a receive-phase cancellation must complete well before the 10s window elapses, took ${elapsedMs}ms",
            elapsedMs < 3_000,
        )
    }

    /**
     * TA1 (what tested): Launches [JellyfinDiscoveryProbe.probe] against an
     *   unanswering server, cancels it 150ms in, and asserts the job ends
     *   cancelled with its body never falling through to a normal completion
     *   (no [DiscoveryPrefillOutcome] value produced and discarded).
     *
     * TA2 (user-observable): Dismissing the enroll dialog mid-search never
     *   races a late "search finished" state update into a composable whose
     *   scope has already been torn down — no crash, no stale UI write.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, F2 cure
     *   — a mid-probe [kotlin.coroutines.cancellation.CancellationException]
     *   must propagate, never be caught and converted into a
     *   [DiscoveryPrefillOutcome] the caller would render as a real result.
     */
    @Test
    fun `cancelling mid-probe propagates CancellationException, not a CouldNotSearch outcome`() = runBlocking {
        val server = fakeServer()
        var completedNormally = false

        val job = launch {
            JellyfinDiscoveryProbe.probe(windowMs = 10_000, target = server.asTarget())
            completedNormally = true
        }
        kotlinx.coroutines.delay(150)
        job.cancel()
        job.join()

        server.close()
        // Rite of the Cleared Dockets, G1, F2 — a mid-probe cancellation must
        // actually cancel the job (never silently complete with some
        // DiscoveryPrefillOutcome the caller would render as a real result).
        assertTrue("cancelling mid-probe must actually cancel the job", job.isCancelled)
        assertTrue("a cancelled probe must never fall through to a normal completion", !completedNormally)
    }

    // -------------------------------------------------------------------
    // Source-shape pins (mirror SsdpMSearchBurstTest's own idiom for
    // behaviour that cannot be observed via Log assertions without a
    // static-mocking dependency this module does not carry)
    // -------------------------------------------------------------------

    private fun probeSourceFile(): String {
        val file = mainSourceFile("com/voxmachinaaudio/player/network/jellyfin/JellyfinDiscoveryProbe.kt")
        assertTrue("JellyfinDiscoveryProbe.kt not found -- pin's home file moved", file.exists())
        return file.readText()
    }

    /**
     * TA1 (what tested): Source-shape pin — reads `JellyfinDiscoveryProbe.kt`'s
     *   own text and asserts, within [JellyfinDiscoveryProbe.probe]'s body,
     *   the `catch (e: kotlin.coroutines.cancellation.CancellationException)`
     *   arm appears textually BEFORE the generic `catch (e: Exception)` arm
     *   that follows it.
     *
     * TA2 (user-observable): A listener cancelling a Jellyfin search (dialog
     *   dismissal, lane switch) mid-setup/send never sees that cancellation
     *   logged and misreported as "the search could not reach your network" —
     *   Kotlin catch-order means a CancellationException reaching the generic
     *   arm first would be swallowed and relabeled a local fault.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, F2 cure
     *   — mirrors [com.voxmachinaaudio.player.network.discovery.SsdpClient.sendMSearchNow]'s
     *   own D-WS-8(i) catch-order discipline.
     */
    @Test
    fun `probe's setup-send CancellationException catch precedes its own generic Exception catch in source`() {
        val src = probeSourceFile()
        val fnIndex = src.indexOf("internal suspend fun probe(")
        assertTrue("probe signature not found -- pin's anchor moved", fnIndex >= 0)
        val cancellationCatchIndex = src.indexOf("catch (e: kotlin.coroutines.cancellation.CancellationException)", fnIndex)
        assertTrue("CancellationException catch not found within probe", cancellationCatchIndex >= 0)
        // The FIRST "catch (e: Exception)" in the function is the unrelated
        // inner bind-fallback catch (interface-pin bind failure degrading to
        // the wildcard bind) -- search for the generic catch that follows the
        // CancellationException catch specifically, which is the one this pin
        // actually cares about (D-WS-8(i) parity: it must be textually AFTER
        // the CancellationException arm, not before it).
        val genericCatchIndex = src.indexOf("catch (e: Exception)", cancellationCatchIndex)
        assertTrue("generic Exception catch not found after the CancellationException catch", genericCatchIndex >= 0)
        assertTrue(
            "the CancellationException catch must precede its own generic Exception catch",
            cancellationCatchIndex < genericCatchIndex,
        )
    }

    /**
     * TA1 (what tested): Source-shape pin — locates the F3 post-send catch's
     *   log line in `JellyfinDiscoveryProbe.kt`'s own text and asserts the
     *   substring `"CouldNotSearch"` never appears inside that catch block's
     *   own braces (bounded up to the `if (hints.isEmpty())` branch below it).
     *
     * TA2 (user-observable): A Jellyfin search whose send phase already
     *   reached the wire, but then hits an unexpected receive-phase failure,
     *   is answered from whatever hints were already collected (an ordinary
     *   "nothing/something answered" outcome) — never mislabeled "the search
     *   could not reach your network", which would misdirect a listener whose
     *   search actually succeeded in leaving the device.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, F3 cure
     *   — [DiscoveryPrefillOutcome.CouldNotSearch] is produced ONLY for a
     *   setup/send failure, never a post-send one.
     */
    @Test
    fun `F3 -- the post-send receive-phase catch never returns CouldNotSearch`() {
        // Structural proof that a failure AFTER `sent > 0` is answered from
        // hints collected so far, never mislabeled CouldNotSearch -- the exact
        // shape a real injected post-send exception cannot exercise here
        // without a socket seam this class does not expose (production
        // constructs its own DatagramSocket internally).
        val src = probeSourceFile()
        val postSendMarker = "post-send failure, answering from hints collected so far"
        val postSendCatchIndex = src.indexOf(postSendMarker)
        assertTrue("F3 post-send catch log line not found -- pin's anchor moved", postSendCatchIndex >= 0)

        // The block bounded by this catch's own braces must not itself
        // construct a CouldNotSearch outcome -- only log and fall through to
        // the hints-derived NoneAnswered/Found branch below it.
        val blockEnd = src.indexOf("if (hints.isEmpty())", postSendCatchIndex)
        assertTrue("hints-derived result branch not found after the F3 catch", blockEnd >= 0)
        val catchBlock = src.substring(postSendCatchIndex, blockEnd)
        assertTrue(
            "the post-send catch must never construct CouldNotSearch -- it must fall through to the hints-derived result",
            !catchBlock.contains("CouldNotSearch"),
        )
    }

    /**
     * TA1 (what tested): Source-shape pin — locates the receive loop's own
     *   `catch (e: SocketException) { ... }` arm (the inner catch nested
     *   inside the per-iteration `try`, distinct from the outer post-send
     *   `catch (e: Exception)` the test above pins) and asserts a `Log.w`
     *   call appears inside that arm's own braces, bounded up to its `break`.
     *
     * TA2 (user-observable): A Jellyfin search whose socket is closed out
     *   from under it mid-receive (cancellation teardown racing a still-live
     *   `receive()`, or a foreign close) is no longer a completely silent
     *   event — mirrors [com.voxmachinaaudio.player.network.plex.GdmClient.collectReplies]'s
     *   own logged wording for the sibling post-send receive-region failure,
     *   so the class KDoc's F3 claim ("an unexpected exception in the
     *   receive region below is now logged") is true of THIS arm too, not
     *   only the outer catch the test above pins.
     *
     * TA3 (semantics): Rite of the Cleared Dockets, G1 CODA, C4 (curing the
     *   post-seal Errant's Attack 2 wound) — the pre-existing silent
     *   `catch (e: SocketException) { break }` no longer contradicts the F3
     *   comment above it.
     */
    @Test
    fun `C4 -- the receive loop's SocketException catch is logged, not silent`() {
        val src = probeSourceFile()
        val catchIndex = src.indexOf("} catch (e: SocketException) {")
        assertTrue("receive-loop SocketException catch not found -- pin's anchor moved", catchIndex >= 0)
        val breakIndex = src.indexOf("break", catchIndex)
        assertTrue("break not found after the SocketException catch", breakIndex >= 0)
        val catchBlock = src.substring(catchIndex, breakIndex)
        assertTrue(
            "the receive loop's SocketException catch must log, mirroring GdmClient.collectReplies",
            catchBlock.contains("Log.w"),
        )
        assertTrue(
            "the log message must name the class, mirroring the sibling's own wording",
            catchBlock.contains("JellyfinDiscoveryProbe"),
        )
    }
}
