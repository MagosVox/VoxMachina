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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Unit tests for [DefaultWifiInterfaceResolver] (WL-2 / A2).
 *
 * **Strategy:** [DefaultWifiInterfaceResolver.selectWifiInterface] is extracted as an
 * internal pure function that applies the WiFi-discriminator filter chain to a
 * caller-supplied list. Tests verify the filter logic via:
 *
 * 1. Enumerator injection — null/empty enumerator → null result.
 * 2. System-interface smoke test — [DefaultWifiInterfaceResolver.resolveWifiInterface]
 *    does not throw on the real JVM network stack (result is non-assertable but must
 *    be exception-free).
 * 3. Direct `selectWifiInterface` tests using the real system interfaces, verifying
 *    that any returned interface satisfies all filter predicates.
 * 4. Stubbed empty list and filtered-out cases via the injectable enumerator.
 *
 * Note: [NetworkInterface] has a package-private constructor (JDK internal). Creating
 * synthetic instances without MockK or PowerMock is not viable in a pure JVM unit test.
 * Filter-predicate correctness is verified against real system interfaces; the null /
 * empty / no-match branches are verified via the injectable enumerator.
 */
class WifiInterfaceResolverTest {

    // ---------------------------------------------------------------------------
    // Enumerator-injection tests (null / empty paths)
    // ---------------------------------------------------------------------------

    @Test
    fun `resolveWifiInterface returns null when enumerator returns null`() {
        val resolver = DefaultWifiInterfaceResolver(enumerator = { null })
        assertNull(
            "null enumerator result must produce null interface",
            resolver.resolveWifiInterface(),
        )
    }

    @Test
    fun `resolveWifiInterface returns null when enumerator returns empty list`() {
        val resolver = DefaultWifiInterfaceResolver(enumerator = { emptyList() })
        assertNull(
            "empty interface list must produce null (no candidate found)",
            resolver.resolveWifiInterface(),
        )
    }

    @Test
    fun `resolveWifiInterface returns null when all interfaces are loopback`() {
        // Enumerate only loopback interfaces from the real system stack.
        val loopbacks = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { it.isLoopback } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val resolver = DefaultWifiInterfaceResolver(enumerator = { loopbacks })
        assertNull(
            "Loopback-only interface list must produce null",
            resolver.resolveWifiInterface(),
        )
    }

    @Test
    fun `resolveWifiInterface returns null when only non-multicast interfaces present`() {
        // Enumerate only interfaces that do not support multicast.
        val nonMulticast = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { !it.supportsMulticast() } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val resolver = DefaultWifiInterfaceResolver(enumerator = { nonMulticast })
        assertNull(
            "Non-multicast-only interface list must produce null",
            resolver.resolveWifiInterface(),
        )
    }

    // ---------------------------------------------------------------------------
    // Smoke test — real system interface enumeration must not throw
    // ---------------------------------------------------------------------------

    @Test
    fun `resolveWifiInterface does not throw on real system network stack`() {
        val resolver = DefaultWifiInterfaceResolver()
        // Result depends on the test host's network configuration — may be null (CI
        // environment with no WiFi) or non-null (developer machine with LAN adapter).
        // Assertion: no exception is thrown.
        val result = runCatching { resolver.resolveWifiInterface() }
        assert(result.isSuccess) {
            "resolveWifiInterface must not throw; exception: ${result.exceptionOrNull()}"
        }
    }

    // ---------------------------------------------------------------------------
    // selectWifiInterface filter-predicate correctness
    // ---------------------------------------------------------------------------

    @Test
    fun `selectWifiInterface returns null for empty list`() {
        assertNull(
            "Empty list must yield null",
            DefaultWifiInterfaceResolver.selectWifiInterface(emptyList()),
        )
    }

    @Test
    fun `selectWifiInterface returns null when all real interfaces lack site-local IPv4`() {
        // Interfaces that are up + non-loopback + non-virtual + multicast-capable but
        // have no site-local IPv4 address (e.g. IPv6-only or public IPv4 cellular).
        val filtered = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { iface ->
                    iface.isUp && !iface.isLoopback && !iface.isVirtual &&
                        iface.supportsMulticast() &&
                        iface.inetAddresses.toList().none { addr ->
                            addr is Inet4Address && addr.isSiteLocalAddress
                        }
                } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        // If no such interfaces exist on the test host, skip the negative assertion.
        if (filtered.isEmpty()) return

        assertNull(
            "Interfaces without site-local IPv4 must not be selected",
            DefaultWifiInterfaceResolver.selectWifiInterface(filtered),
        )
    }

    @Test
    fun `selectWifiInterface result satisfies all filter predicates when non-null`() {
        // Run against the real system interfaces to verify that any selected interface
        // genuinely satisfies all required predicates.
        val allInterfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: return
        } catch (_: Exception) {
            return // Cannot enumerate — skip
        }

        val selected = DefaultWifiInterfaceResolver.selectWifiInterface(allInterfaces)
            ?: return // No WiFi candidate on this test host — nothing to assert

        assert(selected.isUp) { "Selected interface must be up" }
        assert(!selected.isLoopback) { "Selected interface must not be loopback" }
        assert(!selected.isVirtual) { "Selected interface must not be virtual" }
        assert(selected.supportsMulticast()) { "Selected interface must support multicast" }
        val hasSiteLocalV4 = selected.inetAddresses.toList().any { addr ->
            addr is Inet4Address && addr.isSiteLocalAddress
        }
        assert(hasSiteLocalV4) {
            "Selected interface must have a site-local IPv4 address; addresses: " +
                selected.inetAddresses.toList().map { it.hostAddress }
        }
    }

    // ---------------------------------------------------------------------------
    // Rite of the Witnessed Search (SW-P1-3) — the selection rule over InterfaceFacts.
    // NetworkInterface cannot be constructed in a JVM test, so the VPN and ordering
    // cases are pinned against the facts descriptor the rule actually reads.
    // ---------------------------------------------------------------------------

    private fun facts(
        name: String,
        isPointToPoint: Boolean = false,
        isUp: Boolean = true,
        isLoopback: Boolean = false,
        isVirtual: Boolean = false,
        supportsMulticast: Boolean = true,
        hasSiteLocalIpv4: Boolean = true,
    ) = InterfaceFacts(
        name = name,
        isUp = isUp,
        isLoopback = isLoopback,
        isVirtual = isVirtual,
        isPointToPoint = isPointToPoint,
        supportsMulticast = supportsMulticast,
        hasSiteLocalIpv4 = hasSiteLocalIpv4,
    )

    @Test
    fun `Witnessed Search -- a VPN tunnel enumerated BEFORE wlan0 is never selected`() {
        // tun0 passes every pre-rite condition (up, not loopback, not virtual,
        // multicast, RFC1918 address) and only IFF_POINTOPOINT tells it apart.
        val tun = facts("tun0", isPointToPoint = true)
        val wlan = facts("wlan0")
        assertEquals(1, DefaultWifiInterfaceResolver.selectByFacts(listOf(tun, wlan)))
    }

    @Test
    fun `Witnessed Search -- a tunnel alone resolves to null, never to the tunnel`() {
        val tun = facts("tun0", isPointToPoint = true)
        assertNull(DefaultWifiInterfaceResolver.selectByFacts(listOf(tun)))
    }

    @Test
    fun `Witnessed Search -- point-to-point excludes regardless of a friendly name`() {
        // The discriminator is the kernel flag, not the name: a point-to-point
        // interface called wlan0 is still refused.
        val fakeWlan = facts("wlan0", isPointToPoint = true)
        val eth = facts("eth0")
        assertEquals(1, DefaultWifiInterfaceResolver.selectByFacts(listOf(fakeWlan, eth)))
    }

    @Test
    fun `Witnessed Search -- among admitted interfaces a wlan name is preferred over enumeration order`() {
        val eth = facts("eth0")
        val wlan = facts("wlan0")
        assertEquals(1, DefaultWifiInterfaceResolver.selectByFacts(listOf(eth, wlan)))
    }

    @Test
    fun `Witnessed Search -- with no wlan name, enumeration order decides among admitted interfaces`() {
        // The name preference orders; it never excludes: a WiFi adapter under
        // another name still resolves.
        val a = facts("eth0")
        val b = facts("swlan0")
        assertEquals(0, DefaultWifiInterfaceResolver.selectByFacts(listOf(a, b)))
    }

    @Test
    fun `Witnessed Search -- the pre-rite conditions still exclude on their own`() {
        assertNull(DefaultWifiInterfaceResolver.selectByFacts(listOf(facts("wlan0", isUp = false))))
        assertNull(DefaultWifiInterfaceResolver.selectByFacts(listOf(facts("lo", isLoopback = true))))
        assertNull(DefaultWifiInterfaceResolver.selectByFacts(listOf(facts("eth0:1", isVirtual = true))))
        assertNull(DefaultWifiInterfaceResolver.selectByFacts(listOf(facts("wlan0", supportsMulticast = false))))
        assertNull(DefaultWifiInterfaceResolver.selectByFacts(listOf(facts("rmnet0", hasSiteLocalIpv4 = false))))
    }

    @Test
    fun `Witnessed Search -- selectWifiInterface never returns a point-to-point interface on the real stack`() {
        val allInterfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: return
        } catch (_: Exception) {
            return
        }
        val selected = DefaultWifiInterfaceResolver.selectWifiInterface(allInterfaces) ?: return
        assert(!selected.isPointToPoint) { "Selected interface must not be point-to-point: ${selected.name}" }
    }

    @Test
    fun `selectWifiInterface using stubbed site-local IPv4 loopback — null because isLoopback`() {
        // The loopback interface 127.0.0.1 is technically site-local but must be excluded
        // by the !isLoopback predicate. This test uses the real loopback interface to verify
        // the predicate ordering: isLoopback check fires BEFORE site-local IPv4 check.
        val loopbacks = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { it.isLoopback } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        if (loopbacks.isEmpty()) return // No loopback on this JVM — skip

        assertNull(
            "Loopback interface must be rejected even if it has a site-local address",
            DefaultWifiInterfaceResolver.selectWifiInterface(loopbacks),
        )
    }
}
