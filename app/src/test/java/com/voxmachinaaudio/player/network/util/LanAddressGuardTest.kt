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

package com.voxmachinaaudio.player.network.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.URL

/**
 * Unit tests for [isLanRoutableAddress] — Charitable Wire H1 (Risen Wire Gate 3).
 *
 * Charitable Wire Gate 1 invariant 1: refuses every IP literal in
 * 224.0.0.0/4 (multicast), 169.254.0.0/16 (IPv4 link-local), fe80::/10
 * (IPv6 link-local), 100.64.0.0/10 (CGNAT), and the any-local wildcard.
 * Invariant 2: admits 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, and
 * 127.0.0.0/8. No expansion beyond that admitted set.
 *
 * **Native Tongues G0 Veritas cure (Juris P2):** the standalone
 * `isLanRoutable(String)` URL-resolving convenience this suite previously
 * exercised directly is dead code — every production call site now goes
 * through [EgressPolicy.isAdmitted] instead — and was deleted from
 * [LanAddressGuard.kt]. Every test below now resolves the URL's host itself
 * (mirroring what [EgressPolicy.isAdmitted]'s single-arg overload does) and
 * exercises the address-level core, [isLanRoutableAddress], directly.
 *
 * All inputs are IP literals — [InetAddress.getByName] performs no DNS
 * lookup for literals, so no real network I/O occurs (whole-suite no-socket law).
 */
class LanAddressGuardTest {

    /** Mirrors what [EgressPolicy.isAdmitted]'s single-arg overload does internally. */
    private fun routable(urlString: String): Boolean {
        val address = try {
            InetAddress.getByName(URL(urlString).host)
        } catch (_: Exception) {
            return false
        }
        return isLanRoutableAddress(address)
    }

    // ---------------------------------------------------------------------------
    // Admitted set (invariant 2)
    // ---------------------------------------------------------------------------

    @Test
    fun `site-local IPv4 10-8 is admitted`() {
        assertTrue(routable("http://10.0.0.1:8200/desc.xml"))
        assertTrue(routable("http://10.255.255.254/stream.flac"))
    }

    @Test
    fun `site-local IPv4 172-16-12 is admitted`() {
        assertTrue(routable("http://172.16.0.1/desc.xml"))
        assertTrue(routable("http://172.31.255.254/desc.xml"))
    }

    @Test
    fun `site-local IPv4 192-168-16 is admitted`() {
        assertTrue(routable("http://192.168.1.10:8200/desc.xml"))
    }

    @Test
    fun `loopback is admitted`() {
        assertTrue(routable("http://127.0.0.1:52814/desc.xml"))
        assertTrue(routable("http://[::1]:8200/desc.xml"))
    }

    @Test
    fun `deprecated IPv6 site-local fec0-10 is admitted`() {
        assertTrue(routable("http://[fec0::1]:8200/desc.xml"))
    }

    // ---------------------------------------------------------------------------
    // Explicit refusals (invariant 1 — Charitable Wire H1)
    // ---------------------------------------------------------------------------

    @Test
    fun `multicast IPv4 literals are refused — including the SSDP group address`() {
        assertFalse("224.0.0.1 (multicast base) must be refused", routable("http://224.0.0.1/x"))
        assertFalse("239.255.255.250 (SSDP group) must be refused", routable("http://239.255.255.250:1900/x"))
        assertFalse("239.255.255.255 must be refused", routable("http://239.255.255.255/x"))
    }

    @Test
    fun `multicast IPv6 literals are refused`() {
        assertFalse("ff02::c (IPv6 SSDP) must be refused", routable("http://[ff02::c]/x"))
        assertFalse("ff05::1 must be refused", routable("http://[ff05::1]/x"))
    }

    @Test
    fun `IPv4 link-local is refused — cloud metadata endpoint included`() {
        assertFalse("169.254.169.254 (cloud metadata) must be refused", routable("http://169.254.169.254/latest/meta-data"))
        assertFalse("169.254.0.1 must be refused", routable("http://169.254.0.1/x"))
    }

    @Test
    fun `IPv6 link-local fe80-10 is refused`() {
        assertFalse("fe80::1 must be refused", routable("http://[fe80::1]/desc.xml"))
        assertFalse("fe80::dead:beef must be refused", routable("http://[fe80::dead:beef]:8200/x"))
    }

    @Test
    fun `any-local wildcard is refused`() {
        assertFalse("0.0.0.0 must be refused (H1: previously — wrongly — admitted)", routable("http://0.0.0.0:8080/x"))
        assertFalse(":: must be refused", routable("http://[::]:8080/x"))
    }

    // ---------------------------------------------------------------------------
    // Refused by omission (outside the admitted set)
    // ---------------------------------------------------------------------------

    @Test
    fun `CGNAT 100-64-10 is refused`() {
        assertFalse("100.64.0.1 (CGNAT) must be refused", routable("http://100.64.0.1/x"))
        assertFalse("100.127.255.254 (CGNAT top) must be refused", routable("http://100.127.255.254/x"))
    }

    @Test
    fun `public unicast is refused`() {
        assertFalse("8.8.8.8 must be refused", routable("http://8.8.8.8/x"))
        assertFalse("public IPv6 (2001:4860::) must be refused", routable("http://[2001:4860:4860::8888]/x"))
    }

    @Test
    fun `IPv6 unique-local fd00-8 is refused — declared limitation, not admitted space`() {
        assertFalse("fd12:3456::1 (ULA) is refused per the declared limitation", routable("http://[fd12:3456::1]/desc.xml"))
    }

    // ---------------------------------------------------------------------------
    // Fail-closed
    // ---------------------------------------------------------------------------

    @Test
    fun `malformed URL is refused fail-closed`() {
        assertFalse(routable("not a url"))
        assertFalse(routable(""))
    }

    // ---------------------------------------------------------------------------
    // R-8 — address-level core shared with SsrfGuardInterceptor
    // ---------------------------------------------------------------------------

    @Test
    fun `isLanRoutableAddress admits and refuses identically to the URL form`() {
        assertTrue(isLanRoutableAddress(java.net.InetAddress.getByName("192.168.1.1")))
        assertTrue(isLanRoutableAddress(java.net.InetAddress.getByName("127.0.0.1")))
        assertFalse(isLanRoutableAddress(java.net.InetAddress.getByName("203.0.113.1")))
        assertFalse(isLanRoutableAddress(java.net.InetAddress.getByName("169.254.169.254")))
        assertFalse(isLanRoutableAddress(java.net.InetAddress.getByName("0.0.0.0")))
        assertFalse(isLanRoutableAddress(java.net.InetAddress.getByName("239.255.255.250")))
    }
}
