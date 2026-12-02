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

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Resolves the best candidate [NetworkInterface] for SSDP multicast operations.
 *
 * **Purpose:** On multi-homed Android devices (WiFi + cellular concurrent,
 * WiFi + VPN, WiFi + WiFi-Direct) the kernel default route may not be WiFi.
 * Without explicit interface binding, M-SEARCH datagrams may egress on cellular
 * and never reach the LAN. This resolver identifies the WiFi-class interface so
 * [SsdpClient] can bind multicast joins and sends to it explicitly.
 *
 * **Degraded-environment contract:** Returns `null` when no suitable interface is
 * found (loopback-only device, no active WiFi, enumeration failure). [SsdpClient]
 * falls back to the kernel-default join path when the resolved interface is null.
 *
 * Injectable for unit testing — production code uses [DefaultWifiInterfaceResolver].
 */
internal interface WifiInterfaceResolver {
    /** Returns the best WiFi-class [NetworkInterface], or `null` if none is detectable. */
    fun resolveWifiInterface(): NetworkInterface?
}

/**
 * The facts about one [NetworkInterface] that the WiFi discriminator reads.
 * [NetworkInterface] is `final` with a
 * package-private constructor, so the selection rule is written against this
 * descriptor and tested against it directly — the same reason
 * [WifiInterfaceIdentity] exists for the interface-change comparison.
 *
 * @property isPointToPoint the kernel `IFF_POINTOPOINT` flag. An Android
 *   `VpnService` tunnel is a Linux `tun` device and always carries it; a WiFi or
 *   Ethernet interface never does. This is the VPN discriminator — a kernel fact,
 *   not a name heuristic.
 */
internal data class InterfaceFacts(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val isVirtual: Boolean,
    val isPointToPoint: Boolean,
    val supportsMulticast: Boolean,
    val hasSiteLocalIpv4: Boolean,
)

/**
 * Reads [InterfaceFacts] off a live [NetworkInterface]. A flag that cannot be read
 * (the interface torn down mid-enumeration) takes the value that EXCLUDES the
 * interface: `isUp`/`supportsMulticast` false, `isLoopback`/`isPointToPoint` true.
 */
internal fun NetworkInterface.toFacts(): InterfaceFacts = InterfaceFacts(
    name = name ?: "",
    isUp = runCatching { isUp }.getOrDefault(false),
    isLoopback = runCatching { isLoopback }.getOrDefault(true),
    isVirtual = isVirtual,
    isPointToPoint = runCatching { isPointToPoint }.getOrDefault(true),
    supportsMulticast = runCatching { supportsMulticast() }.getOrDefault(false),
    hasSiteLocalIpv4 = inetAddresses.toList().any { addr ->
        addr is Inet4Address && addr.isSiteLocalAddress
    },
)

/**
 * Production [WifiInterfaceResolver] that enumerates the system's network interfaces
 * and selects an interface that:
 * 1. Is up (`isUp`).
 * 2. Is not a loopback (`!isLoopback`).
 * 3. Is not a virtual sub-interface (`!isVirtual` — JVM `eth0:1`-style aliases;
 *    this flag says nothing about VPNs).
 * 4. Is not point-to-point (`!isPointToPoint`). An Android `VpnService` tunnel
 *    (`tun0`) is up, multicast-capable and carries a site-local IPv4 address from
 *    the VPN's own pool, so conditions 1–3 and 5 all admit it; the kernel
 *    `IFF_POINTOPOINT` flag is what a tunnel carries and a LAN interface does not
 *    (SSDP bound to a tunnel sends into the
 *    VPN and hears nothing — a silent empty scan that looked like "no servers").
 * 5. Supports multicast (`supportsMulticast()`).
 * 6. Has at least one site-local IPv4 address (RFC 1918: `10.x`, `172.16–31.x`,
 *    `192.168.x`).
 *
 * Condition 6 is the effective WiFi discriminator on Android — cellular interfaces
 * carry public (non-site-local) IPv4 or IPv6 only; WiFi in a home/office LAN
 * always carries a private-range IPv4.
 *
 * **Ordering among admitted interfaces:** one whose name begins with `wlan` is
 * preferred; otherwise enumeration order decides. This is a preference among
 * candidates that already passed every condition — it never admits or excludes
 * an interface, so a device whose WiFi carries another name still resolves, and
 * no identity is inferred from a name.
 *
 * Returns `null` on [java.net.SocketException] from [NetworkInterface.getNetworkInterfaces]
 * or when no qualifying interface is found, allowing [SsdpClient] to degrade gracefully.
 *
 * @param enumerator Injectable network-interface enumeration provider. Defaults to the
 *   real [NetworkInterface.getNetworkInterfaces] call. Injectable for unit tests that
 *   cannot control the actual system network interfaces.
 */
internal class DefaultWifiInterfaceResolver(
    private val enumerator: () -> List<NetworkInterface>? = {
        try { NetworkInterface.getNetworkInterfaces()?.toList() } catch (_: Exception) { null }
    },
) : WifiInterfaceResolver {

    override fun resolveWifiInterface(): NetworkInterface? {
        val interfaces = enumerator() ?: return null
        return selectWifiInterface(interfaces)
    }

    companion object {
        /**
         * Selects the WiFi-class interface from [candidates] by reading each one's
         * [InterfaceFacts] and applying [selectByFacts]; returns the live
         * [NetworkInterface] at the chosen position.
         *
         * Internal visibility: called by [DefaultWifiInterfaceResolver] and by unit tests.
         */
        internal fun selectWifiInterface(candidates: List<NetworkInterface>): NetworkInterface? {
            val facts = candidates.map { it.toFacts() }
            val chosen = selectByFacts(facts) ?: return null
            return candidates[chosen]
        }

        /**
         * The selection rule as a pure function over [InterfaceFacts]: returns the
         * INDEX of the chosen entry in [facts], or `null` when none qualifies.
         * Conditions 1–6 of the class KDoc admit; the `wlan` name preference
         * orders. Tested directly, since [NetworkInterface] cannot be constructed.
         */
        internal fun selectByFacts(facts: List<InterfaceFacts>): Int? {
            val admitted = facts.withIndex().filter { (_, f) ->
                f.isUp && !f.isLoopback && !f.isVirtual && !f.isPointToPoint &&
                    f.supportsMulticast && f.hasSiteLocalIpv4
            }
            if (admitted.isEmpty()) return null
            return (admitted.firstOrNull { it.value.name.startsWith(WLAN_NAME_PREFIX) } ?: admitted.first()).index
        }

        /** Android's WiFi interface name prefix; a preference among admitted candidates only. */
        internal const val WLAN_NAME_PREFIX = "wlan"
    }
}
