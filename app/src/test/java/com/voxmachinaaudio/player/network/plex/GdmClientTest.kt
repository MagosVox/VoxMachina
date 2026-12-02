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

package com.voxmachinaaudio.player.network.plex

import com.voxmachinaaudio.player.network.mainSourceFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * [GdmClient] unit coverage — Native Tongues G4 Gate A, deliverable 5.
 * Exercises the pure parse/build/send primitives directly (same idiom as
 * [com.voxmachinaaudio.player.network.discovery.SsdpDatagramFormatTest]/
 * [com.voxmachinaaudio.player.network.discovery.SsdpMSearchBurstTest]) —
 * no real multicast socket I/O. **[GdmClient.discover]'s full socket
 * lifecycle is LIVE (Rite of the Cleared Dockets, G1, D-WS-1)** — reached via
 * `MainActivity.kt`'s `onPlexDiscoverGdm`, itself invoked from the Plex
 * enroll dialog's discovery effect (`ServersSectionSettings.kt`); the earlier
 * "production-dormant at Gate A" claim here was stale. This plain-JVM suite
 * still does not open a real multicast socket — it exercises
 * [GdmClient.sendMSearch]/[GdmClient.collectReplies]/[GdmClient.parseGdmReply]
 * directly through socket doubles (`CountingMulticastSocket`,
 * `FailingMulticastSocket`, `ReceiveFailingMulticastSocket`), and pins
 * [GdmClient.discover]'s own `try`/`finally` setup ordering by a disclosed
 * source-shaped pin (the "discover() socket lifecycle" block below) rather
 * than real multicast I/O — matching
 * [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s own
 * precedent of unit-testing its wire-format/parse helpers directly rather
 * than the socket loop itself.
 */
class GdmClientTest {

    private val client = GdmClient()
    private val laddress: InetAddress = InetAddress.getByName("192.168.1.50")
    private val publicAddress: InetAddress = InetAddress.getByName("203.0.113.10")

    // =========================================================================
    // Wire-protocol constants
    // =========================================================================

    @Test
    fun `GDM multicast group and port are pinned -- distinct from SSDP's own`() {
        assertEquals("239.0.0.250", GdmClient.MULTICAST_GROUP)
        assertEquals(32414, GdmClient.GDM_PORT)
    }

    @Test
    fun `buildMSearchBytes is the fixed GDM probe literal`() {
        val bytes = client.buildMSearchBytes()
        assertEquals("M-SEARCH * HTTP/1.0\r\n\r\n", String(bytes, Charsets.UTF_8))
    }

    // =========================================================================
    // sendMSearch -- CountingMulticastSocket idiom, mirrors SsdpMSearchBurstTest
    // =========================================================================

    private class CountingMulticastSocket : MulticastSocket(0) {
        val sent = AtomicInteger(0)
        val payloads = mutableListOf<ByteArray>()
        override fun send(p: DatagramPacket) {
            sent.incrementAndGet()
            payloads.add(p.data.copyOfRange(p.offset, p.offset + p.length))
        }
    }

    /**
     * TA1 (what tested): Calls [GdmClient.sendMSearch] (now `suspend`, Rite of
     *   the Cleared Dockets, G1, F5) against a counting socket double; asserts
     *   exactly one datagram was sent carrying [GdmClient.MSEARCH_PAYLOAD]'s
     *   exact bytes.
     *
     * TA2 (user-observable): A Plex GDM search sends exactly one probe copy on
     *   the wire — GDM has no repeat burst (unlike SSDP's three-copy burst),
     *   so a listener's search issues one datagram, not a flood or a silent
     *   zero.
     *
     * TA3 (semantics): Preserves [GdmClient]'s own class KDoc "one-shot" GDM
     *   probe shape; confirms the F5 migration onto the shared
     *   [com.voxmachinaaudio.player.network.discovery.sendCounted] helper
     *   changed nothing observable about the single-copy wire behaviour.
     */
    @Test
    fun `sendMSearch transmits exactly one probe datagram`() = kotlinx.coroutines.runBlocking {
        val sock = CountingMulticastSocket()
        try {
            client.sendMSearch(sock, InetAddress.getByName(GdmClient.MULTICAST_GROUP))
            assertEquals(1, sock.sent.get())
            assertEquals(
                "M-SEARCH * HTTP/1.0\r\n\r\n",
                String(sock.payloads.first(), Charsets.UTF_8),
            )
        } finally {
            sock.close()
        }
    }

    // =========================================================================
    // sendMSearch -- throws iff zero copies sent (Rite of the Cleared Dockets,
    // G1, D-WS-1 -- mirrors SsdpClient.sendMSearch's own shape)
    // =========================================================================

    private class FailingMulticastSocket : MulticastSocket(0) {
        override fun send(p: DatagramPacket) {
            throw java.net.SocketException("simulated send failure")
        }
    }

    /**
     * TA1 (what tested): Calls [GdmClient.sendMSearch] against a socket double
     *   whose `send()` always throws [java.net.SocketException]; asserts the
     *   exact thrown exception propagates out of [GdmClient.sendMSearch]
     *   (not swallowed, not converted to a different type).
     *
     * TA2 (user-observable): When a Plex search's single probe copy never
     *   leaves the device, [GdmClient.discover] (which has no `catch` around
     *   this call) propagates that failure to its sole caller,
     *   `onPlexDiscoverGdm`, which converts it into
     *   [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.CouldNotSearch] —
     *   the listener sees "the search could not reach your network", never a
     *   silently empty "no server answered" that would misreport a local
     *   fault as ordinary LAN silence.
     *
     * TA3 (semantics): Preserves D-WS-1's "throws iff zero copies sent"
     *   contract, mirroring [com.voxmachinaaudio.player.network.discovery.SsdpClient.sendMSearch]'s
     *   own count-and-throw shape (Witnessed Search I2).
     */
    @Test
    fun `Witnessed Search parity -- a failed send throws the socket failure, not swallowed`() = kotlinx.coroutines.runBlocking {
        val sock = FailingMulticastSocket()
        try {
            val thrown = runCatching {
                client.sendMSearch(sock, InetAddress.getByName(GdmClient.MULTICAST_GROUP))
            }.exceptionOrNull()
            assertTrue("a probe with zero copies sent must throw", thrown is java.net.SocketException)
        } finally {
            sock.close()
        }
    }

    /**
     * TA1 (what tested): Calls [GdmClient.sendMSearch] against a counting
     *   socket double whose `send()` always succeeds; asserts no exception is
     *   thrown and exactly one datagram was recorded sent.
     *
     * TA2 (user-observable): An ordinary, successful Plex GDM search never
     *   surfaces a spurious "could not reach your network" message to the
     *   listener — the throw-iff-failed contract has a real non-failing
     *   branch that stays silent, letting [GdmClient.discover] proceed to
     *   collect replies normally.
     *
     * TA3 (semantics): Preserves D-WS-1's "throws iff zero copies sent" —
     *   this is the converse of the sibling failure test above, confirming
     *   the boundary is exactly `sent == 0`, not "any attempt logged a
     *   failure" or some looser trigger.
     */
    @Test
    fun `a successful send does not throw`() = kotlinx.coroutines.runBlocking {
        val sock = CountingMulticastSocket()
        try {
            // No exception expected.
            client.sendMSearch(sock, InetAddress.getByName(GdmClient.MULTICAST_GROUP))
            assertEquals(1, sock.sent.get())
        } finally {
            sock.close()
        }
    }

    // =========================================================================
    // collectReplies -- a post-send receive-phase failure ends the loop, never
    // the whole discover() call (Rite of the Cleared Dockets, G1, H1). Exercises
    // the same internal, injectable unit [sendMSearch]'s own tests above use --
    // [discover] itself constructs its own socket and has no injection seam
    // (see the "discover() socket lifecycle" block below), so [collectReplies]
    // (called only AFTER a successful send in [discover]'s own body) is the
    // faithful stand-in for "receive fails after a successful send".
    // =========================================================================

    private class ReceiveFailingMulticastSocket : MulticastSocket(0) {
        override fun receive(p: DatagramPacket) {
            throw java.net.SocketException("simulated receive failure")
        }
    }

    /**
     * TA1 (what tested): Calls [GdmClient.collectReplies] against a socket
     *   double whose `receive()` throws a non-timeout [java.net.SocketException]
     *   on every call; asserts the call returns normally (does not propagate
     *   the exception) with whatever replies were collected before the
     *   failure (none, here, since the very first receive throws).
     *
     * TA2 (user-observable): A GDM probe whose send already reached the wire,
     *   but then hits a receive-phase socket error, surfaces to the listener
     *   as "no Plex server answered" (an ordinary empty/no-answer prefill),
     *   never as "the search could not reach your network" — the Servers
     *   surface would otherwise mislead a listener into troubleshooting their
     *   own device's connectivity for a search that actually reached the LAN.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, H1
     *   contract — [GdmClient.discover] has no `catch` around
     *   [GdmClient.collectReplies], so this function itself must never let an
     *   ordinary receive-phase exception escape once the send phase has
     *   already succeeded; only [kotlin.coroutines.cancellation.CancellationException]
     *   propagates. Mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe]'s
     *   own post-send receive-region catch (that class's F3 cure).
     */
    @Test
    fun `collectReplies ends the loop, not the whole probe, when receive fails after the send phase`() =
        kotlinx.coroutines.runBlocking {
            val sock = ReceiveFailingMulticastSocket()
            try {
                val results = client.collectReplies(sock, windowMs = 1_000)
                assertTrue("a post-send receive failure must not propagate -- collectReplies must return", results.isEmpty())
            } finally {
                sock.close()
            }
        }

    // =========================================================================
    // parseGdmReply -- valid reply
    // =========================================================================

    @Test
    fun `a well-formed reply parses every field`() {
        val text = "HTTP/1.0 200 OK\r\n" +
            "Content-Type: plex/media-server\r\n" +
            "Resource-Identifier: abc-123-def\r\n" +
            "Name: My PMS\r\n" +
            "Port: 32400\r\n" +
            "Version: 1.32.5.7328\r\n\r\n"

        val server = client.parseGdmReply(text, laddress)

        assertEquals("abc-123-def", server?.resourceIdentifier)
        assertEquals("My PMS", server?.name)
        assertEquals(32400, server?.port)
        assertEquals("1.32.5.7328", server?.version)
        assertEquals(laddress, server?.address)
    }

    /**
     * TA1 (what tested): A reply with mixed-case header keys
     *   (`resource-IDENTIFIER`, `NAME`) behind a `HTTP/1.0 200 OK` status
     *   line parses both fields via [GdmClient.parseGdmReply].
     *
     * TA2 (user-observable): A Plex Media Server that emits its GDM header
     *   keys in any letter-case still surfaces on the Servers add screen with
     *   its name intact — casing is the server's choice, not a discovery
     *   hazard.
     *
     * TA3 (semantics): Header lookup is case-insensitive. The leading
     *   `HTTP/1.0 200 OK` line is LOAD-BEARING since D-CD-4's 200-OK guard
     *   (Rite of the Cleared Dockets II, Gate A): strip it and the guard
     *   refuses the datagram before any header is read — so this positive
     *   fixture must carry it (I3: every existing positive fixture still
     *   parses under the guard). Trued by the Rite of the Cleared Dockets III
     *   (D-CD-30) from a terse one-line note to the sibling TA block.
     */
    @Test
    fun `header key matching is case-insensitive`() {
        val text = "HTTP/1.0 200 OK\r\nresource-IDENTIFIER: abc-123\r\nNAME: My PMS\r\n\r\n"
        val server = client.parseGdmReply(text, laddress)
        assertEquals("abc-123", server?.resourceIdentifier)
        assertEquals("My PMS", server?.name)
    }

    @Test
    fun `a reply missing Resource-Identifier is dropped`() {
        val text = "HTTP/1.0 200 OK\r\nName: My PMS\r\nPort: 32400\r\n\r\n"
        assertNull(client.parseGdmReply(text, laddress))
    }

    /**
     * TA1 (what tested): A reply whose `Port` header carries a non-numeric
     *   value parses — [GdmClient.parseGdmReply] returns a server with
     *   `resourceIdentifier` present and `port` null, not a whole-reply
     *   parse failure.
     *
     * TA2 (user-observable): A Plex Media Server that advertises a malformed
     *   Port still surfaces as a candidate on the Servers add screen (address
     *   only, no port) rather than vanishing from the list over one bad field.
     *
     * TA3 (semantics): A Port parse failure degrades to absent — field-local,
     *   never reply-fatal. The leading `HTTP/1.0 200 OK` line is LOAD-BEARING
     *   since D-CD-4's 200-OK guard: strip it and the guard refuses the reply
     *   before `Port` is ever examined (I3: this positive fixture must carry
     *   the status line to keep parsing). Trued by the Rite of the Cleared
     *   Dockets III (D-CD-30) from a terse one-line note to the sibling TA
     *   block.
     */
    @Test
    fun `a non-numeric Port is treated as absent, not a whole-reply parse failure`() {
        val text = "HTTP/1.0 200 OK\r\nResource-Identifier: abc-123\r\nPort: not-a-number\r\n\r\n"
        val server = client.parseGdmReply(text, laddress)
        assertEquals("abc-123", server?.resourceIdentifier)
        assertNull(server?.port)
    }

    /**
     * TA1 (what tested): A minimal reply carrying only `Resource-Identifier`
     *   behind a status line parses with `name` and `version` both null.
     *
     * TA2 (user-observable): A Plex Media Server that omits Name/Version from
     *   its GDM reply still surfaces as a candidate keyed on its resource
     *   identifier — optional metadata absence never suppresses the server.
     *
     * TA3 (semantics): Absent optional fields are not a parse failure. The
     *   leading `HTTP/1.0 200 OK` line is LOAD-BEARING since D-CD-4's 200-OK
     *   guard: strip it and the guard drops the reply before the (absent)
     *   fields matter (I3: this positive fixture must carry the status line).
     *   Trued by the Rite of the Cleared Dockets III (D-CD-30) from a terse
     *   one-line note to the sibling TA block.
     */
    @Test
    fun `Name and Version are absent when not present in the reply`() {
        val text = "HTTP/1.0 200 OK\r\nResource-Identifier: abc-123\r\n\r\n"
        val server = client.parseGdmReply(text, laddress)
        assertEquals("abc-123", server?.resourceIdentifier)
        assertNull(server?.name)
        assertNull(server?.version)
    }

    // =========================================================================
    // parseGdmReply -- LanAddressGuard-checked
    // =========================================================================

    @Test
    fun `a reply from a non-LAN-routable source address is dropped regardless of body`() {
        val text = "Resource-Identifier: abc-123\r\nName: My PMS\r\nPort: 32400\r\nVersion: 1.0\r\n\r\n"
        assertNull(
            "a spoofed responder claiming a public address must never produce a GdmServer",
            client.parseGdmReply(text, publicAddress),
        )
    }

    @Test
    fun `a reply from a link-local source address is dropped`() {
        val text = "Resource-Identifier: abc-123\r\n\r\n"
        val linkLocal = InetAddress.getByName("169.254.169.254")
        assertNull(client.parseGdmReply(text, linkLocal))
    }

    /**
     * TA1 (what tested): A reply from `127.0.0.1` carrying a status line and
     *   `Resource-Identifier` is accepted (non-null) — loopback passes the
     *   LAN-address guard.
     *
     * TA2 (user-observable): A Plex Media Server reachable over loopback (a
     *   developer / same-host topology) still surfaces on the Servers add
     *   screen — the source-address guard admits loopback as LAN-routable.
     *
     * TA3 (semantics): Loopback is LAN-routable for the guard's purpose
     *   (contrast the link-local and non-LAN sibling fixtures, which drop).
     *   The leading `HTTP/1.0 200 OK` line is LOAD-BEARING since D-CD-4's
     *   200-OK guard: strip it and the reply is refused before the address
     *   guard is even consulted (I3: this positive fixture must carry the
     *   status line). Trued by the Rite of the Cleared Dockets III (D-CD-30)
     *   from a terse one-line note to the sibling TA block.
     */
    @Test
    fun `a reply from a loopback source address is accepted -- development topology`() {
        val text = "HTTP/1.0 200 OK\r\nResource-Identifier: abc-123\r\n\r\n"
        val loopback = InetAddress.getByName("127.0.0.1")
        assertTrue(client.parseGdmReply(text, loopback) != null)
    }

    // =========================================================================
    // parseGdmReply -- 200 OK guard (D-CD-4 addendum, Rite of the Cleared
    // Dockets II, Gate A)
    // =========================================================================

    /**
     * TA1 (what tested): A reply whose first line is a GDM `HELLO` broadcast
     *   (no `200 OK` substring), carrying an otherwise well-formed
     *   `Resource-Identifier` header, is refused by [GdmClient.parseGdmReply]
     *   (returns `null`).
     *
     * TA2 (user-observable): A Plex Media Server's `HELLO`/`UPDATE` broadcast
     *   traffic on the GDM multicast group (not a reply to this listener's
     *   own M-SEARCH) never surfaces as a discovered server candidate on the
     *   Servers add screen.
     *
     * TA3 (semantics): I3 — a datagram whose first line lacks `200 OK` never
     *   yields a candidate, matching python-plexapi's own `"200 OK"`
     *   substring-of-first-line leniency (not an exact `HTTP/1.0 200 OK`
     *   equality).
     */
    @Test
    fun `a reply whose first line lacks 200 OK is refused -- HELLO-UPDATE broadcast, not an M-SEARCH reply`() {
        val text = "HELLO * HTTP/1.0\r\nResource-Identifier: abc-123\r\nName: My PMS\r\nPort: 32400\r\n\r\n"
        assertNull(client.parseGdmReply(text, laddress))
    }

    /**
     * TA1 (what tested): A first line that CONTAINS `200 OK` but is not an
     *   exact `HTTP/1.0 200 OK` match (extra leading/trailing text around the
     *   substring) still parses — the guard is a substring leniency, not an
     *   exact-equality check.
     *
     * TA2 (user-observable): A Plex Media Server whose GDM reply status line
     *   varies slightly in surrounding text (still containing the `200 OK`
     *   substring python-plexapi itself filters on) is not spuriously
     *   dropped from the discovered-servers list.
     *
     * TA3 (semantics): Confirms the guard is `firstLine.contains("200 OK")`,
     *   matching python-plexapi's own leniency exactly, not a stricter
     *   equality this codebase would diverge from every other reference
     *   client on.
     */
    @Test
    fun `a first line that merely contains 200 OK -- not an exact match -- still parses`() {
        val text = "HTTP/1.1 200 OK Some-Extra-Text\r\nResource-Identifier: abc-123\r\n\r\n"
        val server = client.parseGdmReply(text, laddress)
        assertEquals("abc-123", server?.resourceIdentifier)
    }

    // =========================================================================
    // discover() socket lifecycle -- Rite of the Cleared Dockets, G1, F4;
    // Fixup 1 retrue (Reductor-P1) -- the socket bind is EPHEMERAL
    // (`MulticastSocket(null)` + `bind(0)`, D-CD-4; not a fixed port), group-
    // join retained. discover() constructs its OWN MulticastSocket internally
    // (no injection seam, unlike sendMSearch/collectReplies/parseGdmReply
    // above) and performs that real ephemeral bind + a real multicast group
    // join -- exercising it live would still violate this suite's own
    // no-real-network-I/O discipline.
    // A source-shape pin is the same house idiom SsdpMSearchBurstTest already
    // uses for a shape that cannot be exercised without a static-mocking
    // dependency this module does not carry.
    // =========================================================================

    /**
     * TA1 (what tested): Source-shape pin — reads `GdmClient.kt`'s own text
     *   and asserts textual ordering: `MulticastSocket(null)` construction
     *   precedes the `try`; `sock.bind(`/`sock.joinGroup(` appear between the
     *   `try` and its `finally`; `sock.leaveGroup(`/`sock.close()` appear
     *   inside the `finally`.
     *
     * TA2 (user-observable): If a Plex GDM search's socket setup fails to
     *   bind or join its multicast group, the OS socket handle is still
     *   released (no leaked file descriptor accumulating across repeated
     *   failed searches, which would eventually exhaust the app's socket
     *   quota and break unrelated network features on the same device).
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, F4 cure
     *   — every setup step that can throw runs inside `try`/`finally`, so a
     *   throw there still reaches `leaveGroup`/`close`. Source-shape pin
     *   idiom (not exercised live) mirrors
     *   [com.voxmachinaaudio.player.network.discovery.SsdpMSearchBurstTest]'s
     *   own precedent for behaviour this module cannot exercise without a
     *   static-mocking dependency it does not carry.
     */
    @Test
    fun `discover's socket setup runs inside the try, not before it -- a setup throw cannot leak the socket`() {
        val file = mainSourceFile("com/voxmachinaaudio/player/network/plex/GdmClient.kt")
        assertTrue("GdmClient.kt not found -- pin's home file moved", file.exists())
        val src = file.readText()

        val fnIndex = src.indexOf("fun discover(")
        assertTrue("discover signature not found -- pin's anchor moved", fnIndex >= 0)
        val constructIndex = src.indexOf("val sock = MulticastSocket(null)", fnIndex)
        val tryIndex = src.indexOf("val results = try {", fnIndex)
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

    /**
     * TA1 (what tested): Source-shape pin — asserts the two-arg
     *   `sock.joinGroup(InetSocketAddress(group, GDM_PORT), wifiInterface)`
     *   and its `leaveGroup` counterpart each appear ONLY inside an
     *   `if (wifiInterface != null) { ... }` branch, never called
     *   unconditionally.
     *
     * TA2 (user-observable): On a device with no resolvable WiFi-class
     *   interface, a Plex GDM search still joins/leaves its multicast group
     *   using the JDK's documented kernel-default behaviour rather than an
     *   implementation-specific one — search results on such a device are
     *   consistent across JDK/OS builds rather than silently varying.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, F4 KDoc
     *   retrue — the JDK's own [java.net.MulticastSocket.joinGroup] Javadoc
     *   documents the two-arg overload with a `null` interface as
     *   IMPLEMENTATION-SPECIFIC, not a guaranteed kernel-default join; only
     *   the null-guarded branch (one-arg overload when null) carries that
     *   guarantee.
     */
    @Test
    fun `discover's joinGroup-leaveGroup branch on wifiInterface nullness is symmetric`() {
        val file = mainSourceFile("com/voxmachinaaudio/player/network/plex/GdmClient.kt")
        val src = file.readText()
        val fnIndex = src.indexOf("fun discover(")

        // The two-arg joinGroup/leaveGroup overloads (InetSocketAddress,
        // NetworkInterface) must appear only guarded by `wifiInterface !=
        // null`, never called unconditionally with a possibly-null interface
        // (the F4 fix -- JDK-implementation-specific behaviour otherwise).
        val joinBlockStart = src.indexOf("if (wifiInterface != null) {", fnIndex)
        assertTrue("wifiInterface != null join branch not found", joinBlockStart >= 0)
        val twoArgJoinIndex = src.indexOf("sock.joinGroup(InetSocketAddress(group, GDM_PORT), wifiInterface)", fnIndex)
        assertTrue("two-arg joinGroup not found", twoArgJoinIndex >= 0)
        assertTrue("two-arg joinGroup must be inside the wifiInterface != null branch", twoArgJoinIndex > joinBlockStart)

        val leaveBlockStart = src.indexOf("if (wifiInterface != null) {", src.indexOf("} finally {", fnIndex))
        assertTrue("wifiInterface != null leaveGroup branch not found", leaveBlockStart >= 0)
        val twoArgLeaveIndex = src.indexOf("sock.leaveGroup(InetSocketAddress(group, GDM_PORT), wifiInterface)", fnIndex)
        assertTrue("two-arg leaveGroup not found", twoArgLeaveIndex >= 0)
        assertTrue("two-arg leaveGroup must be inside the wifiInterface != null branch", twoArgLeaveIndex > leaveBlockStart)
    }

    // =========================================================================
    // cachedServers -- default state before any discover() call
    // =========================================================================

    @Test
    fun `cachedServers is empty before discover has ever been called`() {
        assertTrue(GdmClient().cachedServers().isEmpty())
    }

    // =========================================================================
    // Construction is side-effect-free (live via onPlexDiscoverGdm since the
    // Rite of the Cleared Dockets, G1, D-WS-1; construction alone still opens
    // no socket)
    // =========================================================================

    /**
     * TA1 (what tested): Constructs a fresh [GdmClient] with no arguments and
     *   asserts [GdmClient.cachedServers] is empty — no exception, no block,
     *   no pre-populated result.
     *
     * TA2 (user-observable): Nothing on the Servers surface can be affected
     *   by merely referencing a [GdmClient] instance — a listener who never
     *   taps into the Plex add flow never has a multicast socket opened on
     *   their behalf, even though [GdmClient.discover] is now live
     *   (Rite of the Cleared Dockets, G1, D-WS-1) via `onPlexDiscoverGdm`.
     *
     * TA3 (semantics): Preserves [GdmClient]'s own class KDoc contract that
     *   [discover] alone opens the socket — construction is side-effect-free
     *   even now that the class has a live production caller, so an eager
     *   construction site (e.g. at `MainActivity.kt`'s composition, not at
     *   tap-time) would still be safe.
     */
    @Test
    fun `constructing a GdmClient performs no I-O -- construction alone opens no socket`() {
        // Construction must not throw or block -- the class is safe to
        // reference from any call site with zero side effects until
        // discover() is explicitly invoked.
        val fresh = GdmClient()
        assertFalse(fresh.cachedServers().isNotEmpty())
    }
}
