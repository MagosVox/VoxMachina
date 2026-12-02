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

import android.util.Log
import com.voxmachinaaudio.player.network.util.isLanRoutableAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext

/**
 * One GDM (Plex's LAN multicast discovery protocol) reply, parsed and
 * LanAddressGuard-checked (see [GdmClient.parseGdmReply]).
 * `port`/`version` are nullable — a malformed or truncated reply may carry
 * `Resource-Identifier` without them; [resourceIdentifier] alone is the
 * dedup/identity key this class exposes (the enroll flow
 * decides what, if anything, to do with a reply missing the others).
 */
internal data class GdmServer(
    val resourceIdentifier: String,
    val name: String?,
    val port: Int?,
    val version: String?,
    val address: InetAddress,
)

/**
 * Multicast UDP GDM client for Plex Media Server discovery, cloned from
 * [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s multicast socket skeleton (MulticastSocket/
 * joinGroup — GDM is multicast 32414), not JellyfinDiscoveryProbe
 * (broadcast).
 *
 * **Shape delta from [com.voxmachinaaudio.player.network.discovery.SsdpClient]
 * (deliberate, not an oversight):**
 * - GDM's probe/reply grammar is HTTP/1.0-header-style but distinct from
 *   SSDP's — the M-SEARCH payload is the fixed literal [MSEARCH_PAYLOAD]
 *   (no `HOST`/`MAN`/`MX`/`ST` headers; GDM does not use them), and replies
 *   carry `Resource-Identifier`/`Name`/`Port`/`Version` fields rather than
 *   SSDP's `USN`/`LOCATION`/`ST`/`NTS`.
 * - **One-shot, window-bounded** ([discover]), not a long-lived cold [kotlinx.coroutines.flow.Flow]
 *   — GDM has no `ssdp:alive`/`ssdp:byebye` NOTIFY concept to sustain a
 *   session-scoped receive loop against; a single probe-and-collect window
 *   is the whole protocol. Results are cached in [cachedServers] between
 *   calls to [discover] so a caller does not need to re-probe just to read
 *   the last-known list.
 *
 * **LanAddressGuard-checked ([isLanRoutableAddress]).** [parseGdmReply]
 * drops any reply whose UDP source address is not LAN-routable — the same
 * defensive posture [com.voxmachinaaudio.player.network.util.isLanRoutableAddress]'s
 * own KDoc documents against a spoofed responder ("a malicious SSDP
 * responder advertising [a public/link-local address] could trigger
 * credential exfiltration"); a GDM responder is exactly as untrusted as an
 * SSDP one before its claimed address is admitted anywhere.
 *
 * **Live via `onPlexDiscoverGdm`.**
 * `MainActivity.kt`'s `onPlexDiscoverGdm` callback constructs the sole
 * production [GdmClient] and calls [discover]; that callback is threaded
 * into [com.voxmachinaaudio.player.ui.screens.ServersSectionSettings]'
 * Plex add flow, where it is invoked from the enroll dialog's own
 * discovery-co-presentation `LaunchedEffect(lane, showBaseUrlField)` guarded
 * by `plexGdmRan`. Manual entry remains always co-presented alongside
 * it (discovery never gates enrollment). **Ephemeral source port,
 * no single-flighting.**
 * [discover] binds an OS-assigned
 * ephemeral port ([InetSocketAddress] port `0`), not the fixed [GDM_PORT] —
 * [GDM_PORT] stays only the DESTINATION port [sendMSearch] targets. Two
 * overlapping [discover] calls (a rapid lane-switch successor stacking
 * behind a predecessor) therefore never contend for the same bind and no
 * gate is needed to serialise them; each socket receives its own unicast
 * reply on its own ephemeral port, the same posture
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe]
 * already uses for its broadcast probe, and the one python-plexapi /
 * plex-for-kodi / PlexConnect reference clients all bind ephemeral too.
 *
 * **Interface binding.**
 * give).** Mirrors [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s
 * own [wifiInterface] contract on BOTH sides, branching on nullness exactly
 * as [com.voxmachinaaudio.player.network.discovery.SsdpClient.responses]'s
 * own socket-setup block does: when [wifiInterface] is non-null, the
 * multicast JOIN uses the TWO-ARG [MulticastSocket.joinGroup] overload
 * (`InetSocketAddress`, `NetworkInterface`) and the outbound SEND path is
 * separately bound via [MulticastSocket.setNetworkInterface](
 * `joinGroup` alone binds receive-side group membership only and
 * leaves `send()` free to egress on whatever interface the OS routing table
 * picks, exactly the multi-homed/cellular-egress leak [wifiInterface] exists
 * to close). When [wifiInterface] is `null`, this class calls the
 * single-arg [MulticastSocket.joinGroup] (`InetAddress`) overload instead of
 * the two-arg one, since the two-arg overload
 * with a null `NetworkInterface`, which the JDK's
 * own [MulticastSocket.joinGroup] Javadoc documents as producing
 * IMPLEMENTATION-SPECIFIC (not guaranteed kernel-default) behaviour when the
 * interface argument is `null`; the single-arg overload's join-to-default
 * behaviour is the one the JDK actually documents and guarantees. [leaveGroup]
 * mirrors the same branch symmetrically.
 *
 * **`joinGroup`/`leaveGroup` are not load-bearing for the unicast reply.**
 * GDM's server reply is unicast, addressed back
 * to this socket's own ephemeral source port ([sendMSearch]'s `M-SEARCH`),
 * not delivered via the multicast group — [discover] would still receive
 * replies with the group join removed entirely. `joinGroup`/`leaveGroup` are
 * retained purely for RECEIVE-SIDE group-membership parity with the
 * [com.voxmachinaaudio.player.network.discovery.SsdpClient] template
 * this class is cloned from (class KDoc, above); removing them is a
 * behavioural change.
 */
internal open class GdmClient(
    private val wifiInterface: NetworkInterface? = null,
) {

    @Volatile
    private var cachedResults: List<GdmServer> = emptyList()

    /**
     * The last [discover] result, or an empty list if [discover] has never
     * been called. Declared `open` for test doubles.
     */
    open fun cachedServers(): List<GdmServer> = cachedResults

    /**
     * One-shot GDM probe: opens a fresh [MulticastSocket], sends a single
     * [MSEARCH_PAYLOAD] datagram, collects replies for up to [windowMs] via
     * [collectReplies], then closes the socket and returns the deduplicated
     * (by [GdmServer.resourceIdentifier], last-reply-wins) result set. Also
     * overwrites [cachedServers]' backing store with this call's result —
     * INCLUDING an empty list on total silence (GDM silence ≠ absence at the
     * UI layer, but this class itself has no opinion beyond
     * reporting exactly what it heard — this is also the SILENT-LAN case
     * [collectReplies]'s own KDoc names as the reason its loop must be
     * self-bounding: GDM disabled server-side is a completely ordinary,
     * expected outcome, not an exceptional one).
     *
     * Runs on [Dispatchers.IO]. Declared `open` to allow test doubles to
     * substitute a controlled result without touching real sockets. The
     * `try`/`finally` around [sendMSearch]/[collectReplies] guarantees
     * `leaveGroup`/`close` run even if either throws — and, per
     * [collectReplies]'s own bounded-loop guarantee,
     * it is structurally impossible for this `finally` block to be
     * starved by a silent LAN.
     *
     * **Throws on a send failure.**
     * [sendMSearch] throws when its single probe copy never left the device;
     * this function has no `catch` around it, so the failure propagates to
     * the caller — `leaveGroup`/`close` still run via `finally` above, but
     * [cachedServers] is left unchanged (the `results.also { … }` line below
     * never runs on this path). The sole production caller,
     * `MainActivity.kt`'s `onPlexDiscoverGdm`, converts the throw into a
     * [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.CouldNotSearch].
     *
     * **A post-send receive-phase failure does NOT throw.**
     * [collectReplies] only ever propagates a
     * [kotlin.coroutines.cancellation.CancellationException] out of its own
     * receive loop; every other exception there is logged and answered from
     * whatever replies were already collected — see [collectReplies]'s own
     * KDoc. A rescan that reached the wire is therefore never reported as
     * [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.CouldNotSearch]
     * merely because something went wrong receiving replies.
     */
    open suspend fun discover(windowMs: Long = DEFAULT_WINDOW_MS): List<GdmServer> = withContext(Dispatchers.IO) {
        val group = InetAddress.getByName(MULTICAST_GROUP)
        // ONLY the socket's own
        // construction happens outside the try/finally (nothing to close yet
        // if THAT throws). Every setup step that follows (bind, TTL,
        // joinGroup, setNetworkInterface) lives inside the try, so a
        // throw at any of them still reaches the finally's leaveGroup/close
        // rather than leaking the socket.
        val sock = MulticastSocket(null)
        val results = try {
            // Binds an
            // OS-assigned EPHEMERAL source port (InetSocketAddress port `0`),
            // not the fixed GDM_PORT; GDM_PORT stays the DESTINATION port
            // sendMSearch below sends to. GDM replies come back unicast to
            // the source port the M-SEARCH was sent from — the same posture
            // JellyfinDiscoveryProbe already uses, and the one
            // python-plexapi / plex-for-kodi / PlexConnect reference clients
            // all use. reuseAddress stays `true` to match that sibling, but
            // is not load-bearing here: with an ephemeral bind there
            // is no fixed port for a second socket to contend for.
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(0))
            sock.soTimeout = RECEIVE_POLL_TIMEOUT_MS
            // Mirrors SsdpClient's own timeToLive = 4: covers common
            // segmented home-network topologies (router → access point hops),
            // not just a flat single-segment LAN.
            sock.timeToLive = MULTICAST_TTL
            // Class KDoc "Interface binding" — branches on [wifiInterface]
            // nullness exactly as SsdpClient.responses does: the two-arg
            // joinGroup overload only when an interface IS resolved (paired
            // with setNetworkInterface for the send-side half of the same
            // contract); the one-arg overload otherwise, never the
            // two-arg overload with a null interface (JDK-implementation-
            // specific, not a guaranteed kernel-default join).
            if (wifiInterface != null) {
                sock.joinGroup(InetSocketAddress(group, GDM_PORT), wifiInterface)
                sock.setNetworkInterface(wifiInterface)
            } else {
                sock.joinGroup(group)
            }
            sendMSearch(sock, group)
            collectReplies(sock, windowMs)
        } finally {
            // NonCancellable teardown, same shape as
            // JellyfinDiscoveryProbe.probe's own `finally` (that class's
            // "Cancellation-safe teardown" KDoc): socket hygiene alone — a
            // caller cancelled mid-probe (dialog dismissed/backgrounded)
            // must still see leaveGroup/close run to completion rather than
            // have the teardown itself abandoned mid-call by the same
            // cancellation that triggered it. No fixed-port successor
            // contention exists to guard against once the bind above is
            // ephemeral.
            withContext(NonCancellable) {
                runCatching {
                    if (wifiInterface != null) {
                        sock.leaveGroup(InetSocketAddress(group, GDM_PORT), wifiInterface)
                    } else {
                        sock.leaveGroup(group)
                    }
                }
                runCatching { sock.close() }
            }
        }
        results.also { cachedResults = it }
    }

    /**
     * Collects GDM replies on [sock] for up to [windowMs], returning the
     * deduplicated (by [GdmServer.resourceIdentifier], last-reply-wins)
     * result set. Extracted from [discover] so the
     * loop-bound behaviour can be exercised directly by
     * [GdmClientSilentWindowTest] against a socket double that never
     * receives — mirroring [com.voxmachinaaudio.player.network.discovery.SsdpClient.sendMSearch]'s
     * own "internal, takes a real socket, test-injectable" idiom.
     *
     * **The hazard this bounds.** [MulticastSocket.receive] is a
     * BLOCKING `java.net` call with NO suspension point — a coroutine
     * cancellation signal (including the one [withTimeoutOrNull] raises once
     * [windowMs] elapses) is only ever OBSERVED at a suspension point, and a
     * `while (true)` loop whose sole blocking call is `receive()` has none.
     * On a silent LAN (GDM disabled server-side — a normal, expected
     * condition, not a fault) an unbounded loop would spin forever: `receive()`
     * would keep throwing [SocketTimeoutException] every [RECEIVE_POLL_TIMEOUT_MS],
     * the loop would keep looping, and [withTimeoutOrNull]'s cancellation
     * was set but never had a suspension point to fire at — [discover]'s own
     * `finally` (socket close) was therefore unreachable too.
     *
     * **Two independent bounds, both checked every iteration:**
     * 1. [coroutineContext]'s [isActive] — observes ordinary structured-
     *    concurrency cancellation (a caller cancelling the surrounding
     *    scope) as soon as the current `receive()` call returns or times
     *    out, same discipline [com.voxmachinaaudio.player.network.discovery.SsdpClient.responses]'s
     *    own receive loop already uses.
     * 2. An explicit, coroutine-cancellation-INDEPENDENT wall-clock deadline
     *    (`System.nanoTime() + windowMs` nanoseconds, computed once before
     *    the loop starts) — this is the real bound: even in an
     *    environment where [withTimeoutOrNull]'s cancellation never
     *    propagates into this non-suspending loop body at all, the deadline
     *    check alone bounds the loop to at most [windowMs] plus one
     *    [RECEIVE_POLL_TIMEOUT_MS] overshoot before it exits on its own.
     *
     * [withTimeoutOrNull] is kept as a second, defense-in-depth layer (it
     * still cancels promptly for a caller using genuine suspending I/O
     * elsewhere in the same scope) — the deadline check is what actually
     * bounds THIS loop, not a redundant decoration.
     *
     * **Post-send receive-phase failure is logged, not thrown.**
     * [discover] has no `catch` around this call, so ANY
     * exception escaping here (a foreign `SocketException` closing the
     * socket out from under a still-live receive, say) propagated straight
     * to `onPlexDiscoverGdm`'s generic catch and rendered "The search could
     * not reach your network…" for a search that HAD already reached it
     * (send succeeded — this function only ever runs after [sendMSearch]
     * returned without throwing). A non-timeout exception here — from
     * `receive()` itself OR from [parseGdmReply]/the `results[...]` insert
     * that follows a successful `receive()`, both now inside the same
     * `try` — ends the loop and this function returns whatever replies were
     * already collected (possibly empty, in which case [discover]'s caller
     * yields [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.NoneAnswered]) —
     * mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe.probe]'s
     * own post-send receive-region catch, whose
     * `try` likewise wraps the receive AND the parse/insert together, not
     * `receive()` alone. [kotlin.coroutines.cancellation.CancellationException]
     * is rethrown ahead of the generic catch — ordinary structured-
     * concurrency teardown, never logged as a search failure. A timeout on
     * `receive()` (`SocketTimeoutException`) still `continue`s ahead of any
     * parse — no parse is attempted for a packet that was never received.
     */
    internal suspend fun collectReplies(sock: MulticastSocket, windowMs: Long): List<GdmServer> {
        val results = LinkedHashMap<String, GdmServer>()
        val deadlineNanos = System.nanoTime() + windowMs * 1_000_000L
        withTimeoutOrNull(windowMs) {
            val buf = ByteArray(MAX_DATAGRAM_BYTES)
            while (coroutineContext.isActive && System.nanoTime() < deadlineNanos) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(packet)
                    val server = parseGdmReply(
                        text = String(packet.data, 0, packet.length, Charsets.UTF_8),
                        sourceAddress = packet.address,
                    )
                    if (server != null) results[server.resourceIdentifier] = server
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A non-timeout failure after the send phase already
                    // succeeded. The search reached the wire; ending the loop
                    // here and returning what was collected so far keeps that
                    // truth intact, rather than letting the exception escape
                    // to discover()'s caller and get mislabeled CouldNotSearch.
                    Log.w(
                        TAG,
                        "GdmClient: receive failed after send, answering from replies collected so far -- " +
                            "${e::class.java.simpleName}: ${e.message}",
                    )
                    break
                }
            }
        }
        return results.values.toList()
    }

    /**
     * Sends [buildMSearchBytes]'s payload once on [sock]. `internal` (not
     * `private`) for the send-pin test, mirroring
     * [com.voxmachinaaudio.player.network.discovery.SsdpClient.sendMSearch]'s
     * own visibility.
     *
     * **Throws iff the send failed (
     * mirrors [com.voxmachinaaudio.player.network.discovery.SsdpClient.sendMSearch]'s
     * own count-and-throw shape, narrowed to GDM's single-copy probe: there
     * is no repeat burst here to survive one lost copy, so any send failure
     * IS the whole probe failing to reach the wire.)** [discover] has no
     * outer `catch` around this call inside its own `try`/`finally`, so the
     * failure propagates to [discover]'s caller (`onPlexDiscoverGdm`) rather
     * than being swallowed here — a rescan that never left the device is
     * never reported as a completed, empty-result scan.
     *
     * **`suspend`** — the
     * count-and-throw accumulator itself now lives in the shared
     * [com.voxmachinaaudio.player.network.discovery.sendCounted] helper
     * (that function is `suspend`); [discover] already calls this from its
     * own suspend body.
     */
    internal suspend fun sendMSearch(sock: MulticastSocket, group: InetAddress) {
        // The shared [sendCounted]
        // helper, called with `attempts = 1` (GDM has no repeat burst — this
        // class's own class KDoc "Throws iff the send failed"; spacing is
        // moot for a single copy). `suspend`, because
        // [sendCounted] is itself suspend.
        val result = com.voxmachinaaudio.player.network.discovery.sendCounted(
            attempts = 1,
            onAttemptFailure = { _, e -> Log.w(TAG, "GdmClient: M-SEARCH send failed -- ${e.message}") },
        ) {
            val bytes = buildMSearchBytes()
            val packet = DatagramPacket(bytes, bytes.size, group, GDM_PORT)
            sock.send(packet)
        }
        if (result.sent == 0) {
            throw result.lastFailure ?: IllegalStateException("GDM M-SEARCH probe sent no copies")
        }
    }

    /**
     * Constructs the GDM M-SEARCH datagram — the fixed literal
     * [MSEARCH_PAYLOAD], byte-for-byte. GDM's probe carries no headers of
     * its own (unlike SSDP's M-SEARCH, which carries `HOST`/`MAN`/`MX`/`ST`);
     * a bare `M-SEARCH * HTTP/1.0` request line plus the blank-line
     * terminator is the whole probe.
     */
    internal fun buildMSearchBytes(): ByteArray = MSEARCH_PAYLOAD.toByteArray(Charsets.UTF_8)

    /**
     * Parses a single raw GDM reply datagram. Returns `null` when any of:
     * - [sourceAddress] is not LAN-routable ([isLanRoutableAddress]) — class
     *   KDoc "LanAddressGuard-checked" — checked FIRST, before any header
     *   parsing, so a spoofed-address reply is dropped regardless of its
     *   body content;
     * - the datagram's FIRST line does not CONTAIN `200 OK`
     *   — this guard matches the reference clients' own reply-filter
     *   leniency: python-plexapi matches the `"200 OK"` substring (not an
     *   exact `HTTP/1.0 200 OK` equality), and plexgdm.py applies the same
     *   substring leniency, though plexgdm.py's own check scans the WHOLE
     *   response rather than just the first line — this guard is
     *   deliberately TIGHTER, first-line-scoped only. This is a
     *   defensive posture, not a claim that GDM's `HELLO`/`UPDATE`
     *   multicast traffic reaches this socket's `receive()` loop under
     *   standard UDP demux (it is filtered by destination port/group before
     *   userspace sees it on a conformant stack) — the guard exists because
     *   OEM multicast-stack divergence is a real risk class this class does
     *   not assume away, not because ordinary demux is expected to fail; or
     * - the datagram lacks a `Resource-Identifier` header — nothing to key
     *   [GdmServer.resourceIdentifier] on.
     *
     * `Name`/`Port`/`Version` are read best-effort — a present-but-
     * unparseable `Port` (non-numeric) is treated as absent (`null`), not a
     * parse failure for the whole reply.
     */
    internal fun parseGdmReply(text: String, sourceAddress: InetAddress): GdmServer? {
        if (!isLanRoutableAddress(sourceAddress)) return null
        val firstLine = text.lineSequence().firstOrNull().orEmpty()
        if (!firstLine.contains("200 OK")) return null
        val headers = parseHeaders(text)
        val resourceIdentifier = headers["resource-identifier"] ?: return null
        return GdmServer(
            resourceIdentifier = resourceIdentifier,
            name = headers["name"],
            port = headers["port"]?.toIntOrNull(),
            version = headers["version"],
            address = sourceAddress,
        )
    }

    /** Parse HTTP-style headers (case-insensitive keys) from raw reply text — same shape
     *  as [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s own private helper. */
    private fun parseHeaders(text: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (line in text.lines()) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                map[key] = value
            }
        }
        return map
    }

    internal companion object {
        private const val TAG = "GdmClient"

        /** GDM multicast group — distinct from SSDP's 239.255.255.250. */
        internal const val MULTICAST_GROUP = "239.0.0.250"

        /** GDM port — distinct from SSDP's 1900. */
        internal const val GDM_PORT = 32414

        /** The literal GDM M-SEARCH probe payload — no headers, per class KDoc. */
        internal const val MSEARCH_PAYLOAD = "M-SEARCH * HTTP/1.0\r\n\r\n"

        /** Default probe-and-collect window for [discover]. */
        internal const val DEFAULT_WINDOW_MS = 5_000L

        /** Mirrors [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s
         *  own `timeToLive = 4`: covers common segmented home-network
         *  topologies (router → access point hops), not just a flat
         *  single-segment LAN. */
        internal const val MULTICAST_TTL = 4

        /** Per-`receive()` socket timeout inside the collect loop — bounds how
         *  promptly the loop notices [DEFAULT_WINDOW_MS] elapsing. */
        private const val RECEIVE_POLL_TIMEOUT_MS = 500
        private const val MAX_DATAGRAM_BYTES = 4096
    }
}
