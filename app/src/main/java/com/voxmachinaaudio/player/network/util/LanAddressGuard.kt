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

import java.net.InetAddress

/**
 * Shared SSRF address-class core for all outbound HTTP requests originating
 * from the network layer.
 *
 * **Admission rule (WL-10, enforced by [EgressPolicy]):** every
 * HTTP request initiated by the network layer (description fetch, SOAP
 * control, stream URI open) must pass through the admission check before any
 * I/O is issued. Every production call site goes through [EgressPolicy.isAdmitted],
 * which composes [isLanRoutableAddress] as its a1 sub-mechanism; this file exposes only
 * the address-level core.
 *
 * **Admitted address space (exhaustive — everything else is refused):**
 * - Site-local IPv4: 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16
 *   ([InetAddress.isSiteLocalAddress])
 * - Loopback: 127.0.0.0/8 and `::1` ([InetAddress.isLoopbackAddress]) — admitted for
 *   development and test topologies (MockWebServer binds loopback).
 * - Deprecated site-local IPv6: fec0::/10 ([java.net.Inet6Address.isSiteLocalAddress]
 *   — the same virtual call as the IPv4 case above).
 *
 * **Explicitly refused (defence-in-depth checks; each class already
 * falls outside the admitted set, so these checks can only refuse, never admit):**
 * - Multicast: 224.0.0.0/4 and ff00::/8 ([InetAddress.isMulticastAddress]). SSDP's own
 *   group address (`239.255.255.250`) is a discovery rendezvous, never a content host —
 *   a `<res>` or LOCATION URL naming a multicast literal is malformed or hostile.
 * - Link-local: 169.254.0.0/16 (APIPA) and fe80::/10 ([InetAddress.isLinkLocalAddress]).
 *   `169.254.169.254` is the well-known cloud instance-metadata endpoint on AWS, GCP,
 *   and Azure; a malicious SSDP responder advertising it could trigger credential
 *   exfiltration via the description-fetch or stream-open path. Legitimate DLNA
 *   MediaServers are virtually never assigned APIPA addresses in practice.
 * - Any-local: `0.0.0.0` / `::` ([InetAddress.isAnyLocalAddress]). The wildcard address
 *   is a bind target, not a routable host; on several OS stacks connecting to it
 *   reaches loopback services implicitly.
 *
 * **Refused by omission (truth-in-documentation — named so the boundary is honest):**
 * - CGNAT 100.64.0.0/10 — not site-local per RFC 1918, hence refused.
 * - IPv6 unique-local fd00::/8 (ULA) — NOT admitted. [java.net.Inet6Address.isSiteLocalAddress]
 *   recognizes only the deprecated fec0::/10 range, so an IPv6-ULA-addressed MediaServer
 *   is refused today. This is a declared limitation, not an oversight: admitting ULA
 *   would be an SSRF-posture expansion requiring a deliberate policy change.
 * - All public unicast space.
 *
 * **Callers own DNS resolution.** This function takes an already-resolved
 * [InetAddress] and performs no I/O of its own — [EgressPolicy] (and, before
 * it, this file's own retired `isLanRoutable(String)`) is responsible for the
 * blocking [InetAddress.getByName] lookup on an IO-capable dispatcher.
 */
internal fun isLanRoutableAddress(addr: InetAddress): Boolean {
    // Explicit refusals (see KDoc: refusal-only, never admit).
    if (isRefusalOnlyClass(addr)) return false
    // Admitted set: site-local (IPv4 RFC 1918 + deprecated IPv6 fec0::/10 via the
    // same virtual call) and loopback. Nothing else.
    return addr.isSiteLocalAddress || addr.isLoopbackAddress
}

/**
 * The three REFUSAL-ONLY address classes — multicast,
 * link-local, and any-local. Each already falls outside [isLanRoutableAddress]'s
 * admitted set, so this predicate can only ever REFUSE, never admit; it is the
 * single owner of that three-check spelling,
 * so a second caller that needs a defense-in-depth
 * refusal on a raw, non-OkHttp connected address does not hand-roll a fourth
 * copy of the trio.
 *
 * Its lone defense-in-depth consumer today is the raw first-contact socket in
 * [com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector.resolveAdmittedAddressOrThrow],
 * which — unlike every OkHttp-backed caller — has no downstream
 * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
 * post-handshake re-check, so it refuses these classes structurally even for an
 * enrolled host whose resolved address falls in one of them (a DNS rebind to a
 * link-local/multicast/any-local peer).
 *
 * **Not a complete internal-address blocklist (a declared residual, left open).** This trio deliberately does NOT refuse
 * IPv6 Unique-Local Addresses (ULA, fc00::/7 — which includes cloud IPv6
 * metadata endpoints such as AWS's `fd00:ec2::254`) nor carrier-grade NAT
 * (100.64.0.0/10). Java exposes no [InetAddress] predicate for either class,
 * and [isLanRoutableAddress] (this same file) likewise does not admit them —
 * a pre-existing limitation carried forward here. The decision to leave the gap
 * open preserves enrollment of legitimate uncommon-IPv6 / CGNAT home servers:
 * refusing those classes wholesale would break them, and a legitimate ULA
 * server is indistinguishable from a DNS-rebind target by address class alone.
 *
 * The residual is bounded on this predicate's lone raw-socket consumer
 * ([com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector]):
 * that socket exchanges NO application data — it performs a TLS handshake for
 * certificate capture and then closes, and no HTTP request is ever issued over
 * it (pinned by the inspector test's `requestCount == 0`). So an enrolled host
 * DNS-rebound to a ULA / CGNAT address yields at most a blind TCP+TLS-handshake
 * connectivity probe against an internal host — never data exfiltration.
 */
internal fun isRefusalOnlyClass(addr: InetAddress): Boolean =
    addr.isMulticastAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress
