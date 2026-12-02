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

import android.util.Log
import com.voxmachinaaudio.player.network.VoxNetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import kotlin.coroutines.coroutineContext

/**
 * Multicast UDP SSDP client for UPnP MediaServer discovery.
 *
 * **Lifecycle contract:**
 * - [responses] is a cold [Flow]. Collecting it opens a [MulticastSocket],
 *   joins the SSDP multicast group, sends an M-SEARCH datagram, and enters a
 *   receive loop. The flow completes when the collecting coroutine is cancelled.
 *   Re-collection after a completed lifecycle is supported (session
 *   restarts): each collection re-arms the close flag and opens a fresh
 *   socket. Collections must be strictly serialised by the caller — the manager's
 *   teardown (`close()`) must have completed before the next collection begins.
 * - The multicast lock lifecycle is owned by [NetworkDiscoveryManager] via
 *   [MulticastLockProvider]. [SsdpClient] assumes the lock is already acquired
 *   before [responses] is collected, and released by the manager's non-cancellable
 *   `finally` block. [SsdpClient] has no constructor parameters for the lock.
 * - [close] releases the multicast socket immediately and is safe to call from
 *   any thread. It is called by [NetworkDiscoveryManager] inside a
 *   `withContext(NonCancellable)` block to guarantee teardown on cancellation.
 *
 * **Threading model:**
 * - The receive loop runs on [Dispatchers.IO] via [flowOn].
 * - [close] is thread-safe: it sets a volatile flag and closes the socket,
 *   which unblocks any in-progress `receive()` call with a SocketException.
 *
 * **Emission contract:**
 * - Emits [SsdpEvent] records — [SsdpEvent.Discovered] for M-SEARCH responses
 *   and ssdp:alive NOTIFY datagrams, [SsdpEvent.Departed] for ssdp:byebye NOTIFY.
 * - Performs NO `ST`/`NT` content filter: any datagram carrying a USN, a
 *   LOCATION and an `ST` or `NT` header is emitted (servers answering
 *   `ssdp:all`, or NOTIFYing other types, are admitted here and settled by the
 *   description). ContentDirectory presence — any version ≥ 1 — is enforced by
 *   [DeviceDescriptionFetcher], not here.
 * - The M-SEARCH `ST` is `MediaServer:1` and stays so for newer servers: UDA 1.1
 *   §1.3.2 obliges a device to answer a search naming a LOWER version of its
 *   device type (responding with the searched version in `ST`), so a
 *   `MediaServer:4` device answers a `:1` search. The description document is
 *   different — it names the highest implemented `serviceType` literally — which
 *   is why version tolerance lives in the fetcher, not here.
 *
 * **Wire-protocol compliance:**
 * - M-SEARCH datagram uses explicit CRLF (`\r\n`) per UPnP Device Architecture
 *   1.1 §1.3.2 / HTTPU draft-goland-http-udp-01 §3. No bare `\n` is emitted.
 *   See [buildMSearchBytes] for the enforced byte layout.
 *
 * **Same-device self-multicast NOT supported.**
 * Java's `MulticastSocket.setLoopbackMode(true)` DISABLES loopback (inverted JDK
 * API). Default Android behavior is loopback enabled, but Samsung Exynos WiFi
 * drivers are known to filter self-originated multicast packets at L2 regardless
 * of the socket-level flag. This client therefore does NOT discover UPnP servers
 * colocated with the Android process. Test setups must use a separate device for
 * the UPnP server.
 *
 * **Interface binding:**
 * When a [wifiInterface] is supplied, multicast join and outbound send are both
 * bound to that interface — preventing accidental egress on cellular on multi-homed
 * devices. When null, falls back to the kernel-default path (preserves existing
 * behavior for tests and degraded environments).
 *
 * @param wifiInterface WiFi-class [NetworkInterface] resolved by [WifiInterfaceResolver],
 *   or `null` to use the kernel default. Injected by [NetworkDiscoveryManager.create].
 */
internal open class SsdpClient(
    private val wifiInterface: NetworkInterface? = null,
) {

    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var closed: Boolean = false

    /**
     * True while [responses] holds an open multicast socket and [close] has not
     * been called — from immediately after the group join at collection start until
     * the loop's teardown. [NetworkDiscoveryManager.rescan] reads it to refuse a
     * tap that arrives before the socket opens or after it is closed. Declared
     * `open` for test doubles.
     */
    open val hasLiveSocket: Boolean get() = socket != null && !closed

    /**
     * Cold flow of [SsdpEvent] records. Sends a targeted M-SEARCH on collection
     * and enters a receive loop until the collecting coroutine is cancelled or
     * [close] is called.
     *
     * - [SsdpEvent.Discovered] — M-SEARCH response or ssdp:alive NOTIFY with
     *   a usable USN and LOCATION.
     * - [SsdpEvent.Departed] — ssdp:byebye NOTIFY; triggers device removal in
     *   [NetworkDiscoveryManager].
     *
     * Declared `open` to allow test doubles to substitute a controlled flow.
     */
    open val responses: Flow<SsdpEvent> = flow {
        // Re-arm the close flag on
        // every fresh collection. [responses] is cold — each collection is a
        // complete socket lifecycle — but [close] leaves `closed = true` behind,
        // which would make any re-collection exit its receive loop immediately.
        // NetworkBrowseSession serialises stopAndJoin() (which runs close())
        // strictly before any restart, so no concurrent close can race this reset.
        closed = false
        val group = InetAddress.getByName(MULTICAST_GROUP)

        // Setup-inside-try shape, as GdmClient.discover():
        // ONLY the socket's own construction happens outside the try/finally
        // (nothing to close yet if THAT throws). Every setup step that
        // follows (reuseAddress, bind, timeToLive, soTimeout, joinGroup,
        // setNetworkInterface) lives inside the try, so a throw at any
        // of them (a realistic joinGroup ENODEV when WiFi drops mid-setup)
        // still reaches the finally's leaveGroup/close rather than leaking
        // the socket.
        //
        // NOT identical to the sibling on one axis: GdmClient's own finally
        // runs under `withContext(NonCancellable)` on socket-hygiene
        // grounds — a caller cancelled mid-probe must still see its own
        // leaveGroup/close run to completion. This finally's own teardown
        // (leaveGroup/close, a field write) is NOT wrapped, because nothing
        // in it suspends — non-suspending code in a `finally` runs to
        // completion under cancellation regardless, so the wrap would buy
        // nothing today. If a suspending call is ever added to this
        // `finally`, wrap it as the sibling does.
        val sock = MulticastSocket(null)
        try {
            // Explicit reuseAddress + bind + timeToLive per UPnP §1.2.2.
            // SO_REUSEADDR explicit for AOSP-OEM portability — some OEM kernels do not
            // inherit it from MulticastSocket(port) constructor path.
            // TTL=4: UPnP 1.1 recommendation; 1 is sufficient for a flat LAN but 4
            // covers common segmented home-network topologies (router → access point hops).
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(SSDP_PORT))
            sock.timeToLive = 4
            sock.soTimeout = RECEIVE_TIMEOUT_MS
            if (wifiInterface != null) {
                sock.joinGroup(InetSocketAddress(group, SSDP_PORT), wifiInterface)
                sock.setNetworkInterface(wifiInterface)
            } else {
                sock.joinGroup(group)
            }
            socket = sock

            sendMSearch(sock, group)
            val buf = ByteArray(MAX_DATAGRAM_BYTES)
            while (coroutineContext.isActive && !closed) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(packet)
                } catch (e: java.net.SocketTimeoutException) {
                    // Timeout is expected — loop back to check cancellation.
                    continue
                } catch (e: java.net.SocketException) {
                    // `closed` is true only once [close] has run. Two production
                    // sequences reach [close], both landing here only AFTER it:
                    // - Graceful stop: [NetworkDiscoveryManager] cancels the
                    //   collecting coroutine and JOINS it first, THEN calls
                    //   [close] — by the time [close] runs, this loop has
                    //   already exited via cancellation, so this catch arm is
                    //   never live for that sequence at all.
                    // - Loop failure: this `while` body itself throws (a
                    //   foreign SocketException under a still-live receive,
                    //   `closed` false) — the flow completes NATURALLY via
                    //   that exception, unwinding through the `finally` block
                    //   below, which then runs [close] itself as part of its
                    //   own teardown.
                    // The `break` arm is therefore a defensive remnant for a
                    // sequence neither production caller produces — a THIRD
                    // party closing the socket out from under a still-live
                    // receive() would reach it.
                    if (closed) break else throw e
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                parseSsdpDatagram(text)?.let { emit(it) }
            }
        } finally {
            runCatching {
                if (wifiInterface != null) {
                    sock.leaveGroup(InetSocketAddress(group, SSDP_PORT), wifiInterface)
                } else {
                    sock.leaveGroup(group)
                }
            }
            runCatching { sock.close() }
            socket = null
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Sends an additional M-SEARCH burst on the currently-open socket.
     * Called by [NetworkDiscoveryManager.rescan] for manual refresh.
     *
     * **Throws when no search left the device :**
     * [IllegalStateException] when no socket is live — reached only
     * through the narrow race between [NetworkDiscoveryManager.rescan]'s
     * [hasLiveSocket] check and this call; the ordinary tap outside a running
     * loop is dropped there and never arrives here — or the socket's own
     * exception when every copy of the burst failed to send (see [sendMSearch]).
     * The caller's catch turns either into [ScanStatus.Failed]; a rescan whose
     * datagram never left the device is never reported as a completed scan.
     *
     * **The race's actual scale (the socket-side half of the same admission window that
     * [NetworkDiscoveryManager]'s liveness re-read cures at the *status-write* layer).**
     * The window is not merely "narrow" — it requires an IO-thread-pool
     * DISPATCH DELAY of at least [RECEIVE_TIMEOUT_MS] (the 2 s receive-loop
     * timeout) between [hasLiveSocket]'s synchronous read on Main (inside
     * [NetworkDiscoveryManager.rescan]) and this call's own dispatch on the
     * manager's scope — `Dispatchers.IO`, the same pool the collecting
     * coroutine's teardown runs on, never a Main-thread stall — long enough
     * for the collecting coroutine's teardown to null [socket] out from under
     * an already-admitted tap. A graceful stop is caught by the teardown's join
     * or by the job arm of the predicate — most of the graceful
     * path is refused synchronously, since `discoveryJob?.isActive` flips on
     * `cancel()` before this window ever opens, but a tap admitted during
     * [NetworkDiscoveryManager.stopAndJoin]'s own `scanWindowJob?.cancelAndJoin()`
     * call (`cancelAndJoin` suspends only when a
     * live, dispatched sibling exists to wait for — a null field or an
     * already-completed sibling makes this call return without suspending at
     * all) lands before that flip and is instead caught by the
     * loop finally's own join of the same field — so the DISPATCH DELAY this
     * KDoc describes belongs solely to a LOOP-FAILURE teardown, where the
     * thrown exception is swallowed inside the receive loop's own body
     * (`closed` stays false, [hasLiveSocket] stays true) until the blocking
     * receive itself unblocks, bounded by [RECEIVE_TIMEOUT_MS].
     *
     * Suspending: the burst spaces its repeats with [delay] rather than
     * blocking the caller's dispatcher thread.
     *
     * Declared `open` for test doubles.
     */
    open suspend fun sendMSearchNow() {
        val sock = socket ?: throw IllegalStateException("no live SSDP socket — discovery loop not running")
        try {
            val group = InetAddress.getByName(MULTICAST_GROUP)
            sendMSearch(sock, group)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            // A mid-burst
            // cancellation (caller scope torn down while sendMSearch's own
            // delay() between copies was suspended) is ordinary structured-
            // concurrency teardown, not a search failure; rethrown ahead of
            // the catch below so it is never logged as "failed" and never
            // reaches ScanStatus.Failed.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "SsdpClient: sendMSearchNow failed — ${e.message}")
            throw e
        }
    }

    /**
     * Closes the active multicast socket immediately, unblocking any in-progress
     * receive. Safe to call from any thread. Idempotent.
     *
     * Must be called from a non-cancellable context by [NetworkDiscoveryManager]
     * to guarantee OS resource release on coroutine cancellation.
     *
     * Declared `open` to allow test doubles to provide a no-op implementation.
     */
    open fun close() {
        closed = true
        runCatching { socket?.close() }
    }

    /**
     * Sends [MSEARCH_REPEAT_COUNT] copies of the M-SEARCH datagram spaced
     * [MSEARCH_REPEAT_SPACING_MS] apart. UDA 1.1 §1.3.2 recommends
     * sending the request more than once — WiFi multicast is lossy and a single
     * dropped datagram silently costs the whole scan. Duplicate responses are
     * collapsed downstream: per-LOCATION fetch dedup + UUID-keyed device merge
     * in [NetworkDiscoveryManager]. The burst (~600ms) sits well inside the
     * manager's 8s scan window.
     *
     * **A burst that sent nothing throws .**
     * Each copy's send failure is logged and the burst continues —
     * one lost copy is what the repeat exists to survive, and a burst with at
     * least one copy on the wire IS a sent search. When EVERY copy failed (the
     * socket was closed under us mid-teardown; the interface vanished) the last
     * failure is rethrown so the caller ends in [ScanStatus.Failed] rather than
     * running a scan window for a search that never left the device. Swallowing
     * every failure would make [sendMSearchNow]'s rethrow and
     * [NetworkDiscoveryManager.rescan]'s `Failed` arm unreachable and stamp a
     * completed scan on a failure to witness.
     *
     * Internal for the send-count pin test; production callers are [responses]
     * and [sendMSearchNow].
     */
    internal suspend fun sendMSearch(sock: MulticastSocket, group: InetAddress) {
        // The count-and-accumulate loop
        // itself lives in the shared [sendCounted] helper; this site
        // keeps its own boundary choice (throw iff zero copies sent) and its
        // own log tag/message shape via [onAttemptFailure].
        val result = sendCounted(
            attempts = MSEARCH_REPEAT_COUNT,
            spacingMs = MSEARCH_REPEAT_SPACING_MS,
            onAttemptFailure = { i, e ->
                Log.w(TAG, "SsdpClient: M-SEARCH send failed (copy ${i + 1}/$MSEARCH_REPEAT_COUNT) — ${e.message}")
            },
        ) {
            val bytes = buildMSearchBytes()
            val packet = DatagramPacket(bytes, bytes.size, group, SSDP_PORT)
            sock.send(packet)
        }
        if (result.sent == 0) {
            throw result.lastFailure ?: IllegalStateException("M-SEARCH burst sent no copies")
        }
    }

    /**
     * Constructs the M-SEARCH datagram as a byte array.
     *
     * **Wire-protocol compliance:**
     * UPnP Device Architecture 1.1 §1.3.2 (referencing HTTPU draft-goland-http-udp-01 §3
     * and RFC 7230 §3) mandates CRLF (`\r\n`) line endings for HTTP-style messages.
     * Kotlin's `buildString { appendLine(x) }` emits platform-line-separator `\n` on the
     * JVM / Android, which strict UPnP stacks silently discard.
     *
     * Each header line is terminated with explicit `\r\n`. The blank-line terminator
     * (separating headers from the empty body) is also `\r\n`, producing the two-CRLF
     * tail mandated by the spec. No bare `\n` is present in the output.
     */
    internal fun buildMSearchBytes(): ByteArray {
        val sb = StringBuilder()
        sb.append("M-SEARCH * HTTP/1.1").append("\r\n")
        sb.append("HOST: $MULTICAST_GROUP:$SSDP_PORT").append("\r\n")
        sb.append("MAN: \"ssdp:discover\"").append("\r\n")
        sb.append("MX: $MX_SECONDS").append("\r\n")
        // User-Agent per UDA conventions (between MX and ST).
        sb.append("USER-AGENT: ${VoxNetworkModule.USER_AGENT}").append("\r\n")
        sb.append("ST: $MEDIA_SERVER_ST").append("\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * Parses a raw SSDP datagram text into an [SsdpEvent]. Returns null if
     * the datagram lacks a usable USN, or if it cannot be classified.
     *
     * - ssdp:byebye NOTIFY → [SsdpEvent.Departed] carrying the raw USN.
     * - ssdp:alive NOTIFY or M-SEARCH response with LOCATION → [SsdpEvent.Discovered].
     * - Datagrams without a USN are dropped (null).
     */
    private fun parseSsdpDatagram(text: String): SsdpEvent? {
        val headers = parseHeaders(text)
        val usn = headers["usn"] ?: return null

        val nts = headers["nts"]
        if (nts == "ssdp:byebye") {
            return SsdpEvent.Departed(usn = usn)
        }

        val location = headers["location"] ?: return null
        val st = headers["st"] ?: headers["nt"] ?: return null

        return SsdpEvent.Discovered(
            response = SsdpResponse(
                usn = usn,
                location = location,
                st = st,
                maxAgeSeconds = parseMaxAge(headers["cache-control"]),
            ),
        )
    }

    /** Parse HTTP-style headers (case-insensitive keys) from a raw SSDP text. */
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

    /**
     * Parses the `max-age=N` token from a `CACHE-CONTROL` header value.
     *
     * - Case-insensitive matching per UPnP 1.1 §1.2.
     * - Returns null when the header is absent or does not contain `max-age`.
     * - Clamps to `[5, 86400]` — 5s minimum prevents inadvertent DoS-style churn;
     *   86400s (24h) maximum guards against absurd values from buggy servers.
     */
    private fun parseMaxAge(cacheControl: String?): Int? {
        if (cacheControl == null) return null
        val match = MAX_AGE_REGEX.find(cacheControl) ?: return null
        val raw = match.groupValues[1].toIntOrNull() ?: return null
        return raw.coerceIn(5, 86400)
    }

    internal companion object {
        private const val TAG = "SsdpClient"
        internal const val MULTICAST_GROUP = "239.255.255.250"
        internal const val SSDP_PORT = 1900
        internal const val MX_SECONDS = 3
        internal const val MEDIA_SERVER_ST = "urn:schemas-upnp-org:device:MediaServer:1"

        /** M-SEARCH copies per burst (UDA 1.1 §1.3.2 recommends > 1). */
        internal const val MSEARCH_REPEAT_COUNT = 3

        /** Spacing between M-SEARCH copies within a burst. */
        internal const val MSEARCH_REPEAT_SPACING_MS = 300L
        private const val MAX_DATAGRAM_BYTES = 4096
        private const val RECEIVE_TIMEOUT_MS = 2000 // 2s loop; caller controls overall lifetime

        /** Case-insensitive regex for `max-age=N` inside a CACHE-CONTROL header value. */
        private val MAX_AGE_REGEX = Regex("""max-age\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
    }
}
