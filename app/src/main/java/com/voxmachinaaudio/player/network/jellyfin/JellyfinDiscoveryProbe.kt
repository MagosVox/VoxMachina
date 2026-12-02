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

import android.util.Log
import com.voxmachinaaudio.player.network.discovery.DefaultWifiInterfaceResolver
import com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome
import com.voxmachinaaudio.player.network.discovery.WifiInterfaceResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext

/**
 * One-shot bounded-window UDP discovery probe for Jellyfin's own protocol.
 *
 * **Prefill-only.** [probe]'s sole production caller is the enroll dialog
 * ([com.voxmachinaaudio.player.ui.screens.ServersSectionSettings]),
 * which uses the hints purely as an address-field *prefill*. A discovery hint is NEVER trusted
 * as authority and NEVER enters [com.voxmachinaaudio.player.network.NetworkSourceCoordinator]
 * reconciliation — the enroll UI's own `/System/Info/Public` confirm
 * round-trip is what turns a [JellyfinDiscoveryHint] into an
 * enrollable server, never this class's output alone.
 *
 * **Broadcast, not multicast.** Jellyfin's
 * server binds `IPAddress.Any:7359` and answers with a *unicast* reply — it
 * never joins a multicast group. This probe therefore never calls
 * `joinGroup`/`MulticastSocket`-anything and never touches
 * [com.voxmachinaaudio.player.network.discovery.MulticastLockProvider]:
 * Android's `WifiManager.MulticastLock` is documented for multicast-addressed
 * *reception* only, and a broadcast socket is not multicast-addressed. A held lock is
 * expected to make no difference; OEM idle/doze broadcast throttling and AP client
 * isolation are the suspected confounders. Do not add a lock acquisition here without
 * a device finding that contradicts this.
 *
 * **Probe string.** The literal
 * sent on the wire is [PROBE_PAYLOAD]. Jellyfin's server-side match
 * (`AutoDiscoveryHost.cs`) is
 * `text.Contains("who is JellyfinServer?", StringComparison.OrdinalIgnoreCase)`
 * — a case-INSENSITIVE substring match tolerant of surrounding payload. The
 * exact spacing and punctuation of [PROBE_PAYLOAD] must be preserved
 * (`Contains` still requires the literal substring); casing does not matter
 * to the server, but this class sends the exact casing shown in the citation
 * regardless, since there is no reason to diverge from it.
 *
 * **Staggered sends.** [SEND_COUNT] copies of [PROBE_PAYLOAD] are
 * sent across the bounded window, spaced [SEND_SPACING_MS] apart — mirrors
 * [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s own
 * `MSEARCH_REPEAT_COUNT`/`MSEARCH_REPEAT_SPACING_MS` rationale: WiFi
 * power-save states eat single shots, and a UDP datagram loss on a lossy
 * medium costs the whole scan if never repeated. Replies are deduplicated by
 * address regardless of which send elicited them.
 *
 * **Interface pin for the broadcast send (mirrors [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s
 * own [com.voxmachinaaudio.player.network.discovery.WifiInterfaceResolver]
 * discipline).** On a multi-homed device (WiFi + cellular, WiFi + VPN)
 * the kernel default route may not be WiFi, and an unpinned limited-broadcast
 * datagram can egress on the wrong interface and never reach the LAN. When
 * the send target IS the limited broadcast address (the production case),
 * the socket's local address is bound to the resolved WiFi-class
 * interface's site-local IPv4, steering egress onto the LAN — reusing the
 * forged [com.voxmachinaaudio.player.network.discovery.DefaultWifiInterfaceResolver]
 * mechanism rather than a second interface heuristic. Degrades gracefully
 * exactly as [com.voxmachinaaudio.player.network.discovery.SsdpClient]
 * does: no resolvable interface (or a bind failure) falls back to the
 * wildcard bind this probe always used, and a non-broadcast target
 * (loopback test harness, a future unicast probe) never pins at all —
 * unicast routing is destination-driven and needs no steer.
 *
 * **Send targets.** [DEFAULT_TARGET] (`255.255.255.255:7359`, the *limited*
 * broadcast address — routes to the local link only, never forwarded by a
 * router) is the sole send target. Unlike
 * [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s multicast
 * idiom, the SSDP mechanism this probe is narrowed from computes no
 * subnet-directed broadcast address of its own (multicast has no such
 * concept) — there is nothing to mirror on that axis. A subnet-directed
 * broadcast (e.g. `192.168.1.255`) would in principle reach devices that
 * ignore the limited-broadcast address on some OEM stacks, but computing one
 * requires interface/netmask introspection this probe does not do; the
 * limited-broadcast address is the documented Jellyfin client behavior
 * (`ServerDiscovery.cs` sends to `255.255.255.255`) and is sufficient to
 * match server-side expectations. Test callers may inject an alternate
 * target (loopback) via [probe]'s `target` parameter; production always
 * defaults to [DEFAULT_TARGET].
 *
 * **LAN-topology assumptions — copied forward verbatim from
 * [com.voxmachinaaudio.player.network.discovery.NetworkDiscoveryManager]**
 * (`NetworkDiscoveryManager.kt:199`), because this probe shares every one
 * of them:
 * - Vox client and Jellyfin server on the same Layer-2 broadcast domain (no
 *   router traversal — broadcast datagrams do not cross routers by default;
 *   segmented LANs / VLANs are out of scope).
 * - WiFi without client isolation (some hotel/guest WiFi blocks intra-client
 *   communication).
 * - IPv4 (the UDP 7359 protocol as documented is IPv4-only).
 * - Jellyfin server NOT colocated with the Android client — no self-discovery
 *   guarantee is made or tested; unlike SSDP's documented Samsung Exynos
 *   loopback-filtering finding, no equivalent finding is on record for this
 *   protocol, but the same-device case is simply untested.
 *
 * **Declared widening (bridge-mode Docker).** A server running in a
 * Docker bridge network has no Layer-2 presence on the host's broadcast
 * domain (its container network is NATed) and therefore CANNOT be discovered
 * by this probe, regardless of window/stagger tuning. This is not a bug to
 * chase — manual entry is the stated path for that
 * topology; do not add host-network-mode detection or any other workaround
 * here.
 *
 * **Never gates enrollment.**
 * [probe] never throws to the caller — every outcome, including a local
 * fault that kept the search from ever reaching the network (socket error,
 * permission denial) or a window that simply elapsed unanswered, is reported
 * as a typed [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome]
 * ([DiscoveryPrefillOutcome.CouldNotSearch]
 * vs [DiscoveryPrefillOutcome.NoneAnswered] respectively). Discovery is a
 * convenience prefill; its absence must never block manual entry.
 *
 * **Cancellation-safe teardown.** Backgrounding the enroll dialog during a
 * foreground-only probe cancels the coroutine; socket close runs inside
 * `withContext(NonCancellable)` — the same pattern
 * [com.voxmachinaaudio.player.network.discovery.NetworkDiscoveryManager]
 * uses around [com.voxmachinaaudio.player.network.discovery.SsdpClient.close] —
 * so the OS socket handle is always released even mid-cancellation.
 *
 * **Raw socket I/O under foreground user action only.** No
 * `BroadcastReceiver`, no Doze-exempt scheduling, no background
 * continuation. [probe] is a plain suspend function meant to be called from
 * a UI-scoped coroutine (e.g. the enroll dialog's composition scope); it owns
 * no lifecycle beyond its own suspend call.
 */
object JellyfinDiscoveryProbe {

    private const val TAG = "JellyfinDiscoveryProbe"

    /** Literal probe payload — see class KDoc "Probe string" section. Exact
     *  spacing/punctuation preserved; server match is case-insensitive but
     *  this literal is sent with the citation's own casing. */
    const val PROBE_PAYLOAD: String = "who is JellyfinServer?"

    /** UDP port Jellyfin's `AutoDiscoveryHost` binds and answers on. */
    const val DISCOVERY_PORT: Int = 7359

    /** Limited-broadcast send target — see class KDoc "Send targets". */
    val DEFAULT_TARGET: InetSocketAddress =
        InetSocketAddress(InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT)

    /** Default bounded window, sized to comfortably contain
     *  [SEND_COUNT] staggered sends plus receive latency, mirroring
     *  [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s own
     *  window-vs-burst-duration relationship (burst ~600ms sits well inside
     *  an 8s scan window there; here 3 sends × 400ms spacing = ~800ms sits
     *  well inside this 3s window). */
    const val DEFAULT_WINDOW_MS: Long = 3_000L

    /** Probe copies per window: WiFi power-save eats single
     *  shots; mirrors SsdpClient's `MSEARCH_REPEAT_COUNT` rationale. */
    const val SEND_COUNT: Int = 3

    /** Spacing between probe copies. */
    const val SEND_SPACING_MS: Long = 400L

    /** Per-receive `SO_TIMEOUT` — small relative to the window so the loop
     *  can re-check the deadline promptly; mirrors SsdpClient's
     *  `RECEIVE_TIMEOUT_MS` "loop back to check cancellation" discipline. */
    private const val RECEIVE_TIMEOUT_MS = 300

    private const val MAX_DATAGRAM_BYTES = 4096

    /**
     * Runs one bounded-window broadcast probe and returns the typed
     * [DiscoveryPrefillOutcome] — [DiscoveryPrefillOutcome.Found] carrying
     * whatever [JellyfinDiscoveryHint]s were collected (deduplicated by
     * address), [DiscoveryPrefillOutcome.NoneAnswered] when at least one send
     * reached the wire but the window elapsed with no reply, or
     * [DiscoveryPrefillOutcome.CouldNotSearch] when NO copy of the probe
     * left the device (every send failed, or the socket could not be
     * created/bound at all). **NEVER throws** — a [CouldNotSearch] outcome
     * IS the never-throws contract's typed shape for a local fault; the
     * caller still never receives an exception, per class KDoc. The sole
     * exception to "never throws" is [kotlin.coroutines.cancellation.CancellationException]
     * (class KDoc "Cancellation-safe teardown") — ordinary structured-
     * concurrency teardown, rethrown from both the setup/send region and the
     * receive region below rather than converted into any outcome value; a
     * caller observes that as its own coroutine being cancelled, never as a
     * thrown failure this function reports.
     *
     * **Extend an existing catch region, do not add a third.**
     * Exactly two catch regions exist below — setup/send and receive — each
     * already answering "what does a failure here mean for the outcome". A
     * future failure mode belongs inside whichever of the two it falls in,
     * not behind a new third region.
     *
     * @param windowMs total wall-clock budget for the whole probe (sends +
     *   receive loop). Callers should keep this short — this runs on a
     *   foreground user action, not a background task.
     * @param target UDP destination. Production callers omit this and get
     *   [DEFAULT_TARGET]; tests inject a loopback [InetSocketAddress] bound
     *   to an ephemeral receiver port.
     * @param wifiInterfaceResolver resolves the WiFi-class interface the
     *   broadcast send is pinned to (class KDoc "Interface pin") — consulted
     *   ONLY for a limited-broadcast [target]; production callers omit this
     *   and get the real [DefaultWifiInterfaceResolver].
     */
    // `internal`: the wifiInterfaceResolver parameter's type is itself
    // internal, and every production caller lives
    // in this module (the enroll dialog) — matches the "network.* is
    // internal, module-visible" posture the facade's own KDoc documents.
    internal suspend fun probe(
        windowMs: Long = DEFAULT_WINDOW_MS,
        target: InetSocketAddress = DEFAULT_TARGET,
        wifiInterfaceResolver: WifiInterfaceResolver = DefaultWifiInterfaceResolver(),
    ): DiscoveryPrefillOutcome<JellyfinDiscoveryHint> = withContext(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            // Setup/send region only. [CouldNotSearch] is produced ONLY for a failure here (socket bind,
            // or every send copy failing): a search that truly never left the device. An exception in
            // the receive loop below, after `sent > 0`, must not be mislabeled CouldNotSearch.
            // Computed ONCE, shared by both the send phase and the receive
            // phase below, so the whole probe stays bounded to
            // [windowMs] end-to-end; recomputing
            // a fresh deadline for the receive phase would silently double
            // the wall-clock budget the class KDoc documents.
            val deadlineNanos = System.nanoTime() + windowMs * 1_000_000L
            val sock: DatagramSocket
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                }
                // Interface pin (class KDoc) — bind failure on the pinned
                // address degrades to the wildcard bind, never a dead probe.
                try {
                    sock.bind(localBindAddressFor(target, wifiInterfaceResolver))
                } catch (e: Exception) {
                    if (!sock.isBound) sock.bind(InetSocketAddress(0))
                }
                sock.soTimeout = RECEIVE_TIMEOUT_MS
                socket = sock

                val payloadBytes = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)

                // The count-and-accumulate loop lives in the shared
                // [sendCounted] helper; this site keeps its own boundary
                // choice (CouldNotSearch iff zero copies sent) and its own
                // log message shape via [onAttemptFailure].
                val sendResult = com.voxmachinaaudio.player.network.discovery.sendCounted(
                    attempts = SEND_COUNT,
                    spacingMs = SEND_SPACING_MS,
                    deadlineNanos = deadlineNanos,
                    onAttemptFailure = { _, e -> Log.w(TAG, "JellyfinDiscoveryProbe: send failed — ${e.message}") },
                ) {
                    sock.send(DatagramPacket(payloadBytes, payloadBytes.size, target))
                }

                if (sendResult.sent == 0) {
                    // Never gates enrollment (class KDoc) — a search that never
                    // left the device is reported, typed, never thrown.
                    return@withContext DiscoveryPrefillOutcome.CouldNotSearch(sendResult.lastFailure?.message)
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Setup/send failure (socket bind, broadcast-permission-denial
                // before a single send was attempted, etc.) — the search never
                // reached the network: a local fault, typed, never thrown.
                Log.w(TAG, "JellyfinDiscoveryProbe: probe setup/send failed — ${e.message}")
                return@withContext DiscoveryPrefillOutcome.CouldNotSearch(e.message)
            }

            // `sent > 0` past this point — the search reached the wire. An
            // unexpected exception in the receive region below is logged
            // and answered from whatever hints were collected before it, NOT
            // mislabeled CouldNotSearch. `deadlineNanos` is the SAME
            // deadline the send phase above used, not a fresh one.
            val hints = LinkedHashMap<String, JellyfinDiscoveryHint>()
            try {
                val buf = ByteArray(MAX_DATAGRAM_BYTES)
                // Liveness guard mirroring GdmClient.collectReplies' own
                // `coroutineContext.isActive &&` idiom: `receive()` is a
                // blocking java.net call with no suspension point of its own,
                // so without this check a cancellation raised while the loop
                // is between receives is observed only once the deadline
                // elapses, not promptly.
                while (coroutineContext.isActive && System.nanoTime() < deadlineNanos) {
                    val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0) break
                    // Never block longer than the remaining window, even though
                    // SO_TIMEOUT is already short — keeps the loop deadline-honest
                    // on the final iteration.
                    sock.soTimeout = remainingMs.coerceIn(1, RECEIVE_TIMEOUT_MS.toLong()).toInt()
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        continue
                    } catch (e: SocketException) {
                        // The OS faulting or closing the socket beneath a blocking
                        // receive() (the interface torn down mid-window, a
                        // network change) — end the loop, not the whole
                        // probe, answering from whatever hints were already
                        // Logged so this arm is observable too, not only the outer catch below.
                        // Mirrors GdmClient.collectReplies' own wording for the
                        // sibling post-send receive-region failure.
                        Log.w(
                            TAG,
                            "JellyfinDiscoveryProbe: receive failed after send, answering from hints collected so far -- " +
                                "${e::class.java.simpleName}: ${e.message}",
                        )
                        break
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    parseReply(text, packet.address)?.let { hint ->
                        // Dedup by address (class KDoc) — first reply for a given
                        // address wins; later replies from the same address are
                        // redundant confirmation, not new information.
                        hints.putIfAbsent(hint.address, hint)
                    }
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                // An unexpected failure AFTER the search reached the wire
                // (`sent > 0`). Logged, never converted into CouldNotSearch:
                // the result is derived from whatever hints were collected
                // before this failure, same as a window that simply elapsed.
                Log.w(TAG, "JellyfinDiscoveryProbe: post-send failure, answering from hints collected so far -- ${e.message}")
            }

            if (hints.isEmpty()) {
                DiscoveryPrefillOutcome.NoneAnswered
            } else {
                DiscoveryPrefillOutcome.Found(hints.values.toList())
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { socket?.close() }
            }
        }
    }

    /** `true` iff [target] is the IPv4 limited broadcast address
     *  (`255.255.255.255`) — the only case the interface pin applies to
     *  (class KDoc "Interface pin"). Pure and internal for direct testing. */
    internal fun isLimitedBroadcast(target: InetSocketAddress): Boolean =
        target.address?.address?.let { bytes -> bytes.size == 4 && bytes.all { it == (-1).toByte() } } == true

    /**
     * Local bind address for the probe socket — the resolved WiFi-class
     * interface's site-local IPv4 when [target] is the limited broadcast
     * address and a pin is resolvable; the wildcard bind otherwise (class
     * KDoc "Interface pin": degrade gracefully, mirror [com.voxmachinaaudio.player.network.discovery.SsdpClient]'s
     * null-resolver fallback).
     */
    internal fun localBindAddressFor(
        target: InetSocketAddress,
        resolver: WifiInterfaceResolver,
    ): InetSocketAddress {
        if (!isLimitedBroadcast(target)) return InetSocketAddress(0)
        val iface = runCatching { resolver.resolveWifiInterface() }.getOrNull() ?: return InetSocketAddress(0)
        val siteLocalIpv4 = runCatching {
            iface.inetAddresses.toList().firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        }.getOrNull() ?: return InetSocketAddress(0)
        return InetSocketAddress(siteLocalIpv4, 0)
    }

    /**
     * Parses one reply datagram leniently. Returns null if the payload is
     * not valid JSON or lacks the one field this class treats as mandatory
     * ([JellyfinDiscoveryHint.address] — a hint with no address is useless).
     * A malformed reply is skipped; it never aborts the receive loop.
     */
    private fun parseReply(text: String, from: InetAddress): JellyfinDiscoveryHint? {
        return try {
            val json = JSONObject(text)
            // Address is the server's own GetSmartApiUrl GUESS for the
            // caller's subnet: prefer it, but fall back to the
            // packet's actual source address if the field is missing, since
            // that is still a usable (if less precise) hint.
            val address = json.optString("Address").takeIf { it.isNotEmpty() }
                ?: from.hostAddress
                ?: return null
            JellyfinDiscoveryHint(
                address = address,
                name = json.optString("Name").takeIf { it.isNotEmpty() },
                id = json.optString("Id").takeIf { it.isNotEmpty() },
            )
        } catch (e: JSONException) {
            Log.w(TAG, "JellyfinDiscoveryProbe: malformed reply skipped — ${e.message}")
            null
        }
    }
}

/**
 * One discovered-but-unconfirmed Jellyfin server. See
 * [JellyfinDiscoveryProbe] class KDoc — a hint is prefill data ONLY.
 *
 * @param address the server's `GetSmartApiUrl` guess for the caller's
 *   subnet: a HINT, never an authority. The enroll UI's
 *   `/System/Info/Public` confirm round-trip against this address is what
 *   establishes the actual `hostAuthority`, never this field alone.
 * @param name server display name, if the reply included one — advisory,
 *   shown to the user to help pick among several hints; never persisted as
 *   identity.
 * @param id Jellyfin's `Id`/machine-identifier for the server, if present:
 *   corroboration only, never keyed on.
 */
data class JellyfinDiscoveryHint(
    val address: String,
    val name: String?,
    val id: String?,
)
