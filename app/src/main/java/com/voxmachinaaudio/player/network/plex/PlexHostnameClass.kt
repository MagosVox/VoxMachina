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

import com.voxmachinaaudio.player.network.util.EgressPolicy

/**
 * Hostname-CLASS discrimination for the plex.direct TLS +
 * rebind fallback ladder.
 * Classification is a PURE, host-
 * string-only judgment — no DNS resolution, no socket I/O, no TLS
 * inspection. The ladder consumes [PlexHostnameClassifier.classify]
 * to choose which rung to attempt next:
 * "plex.direct HTTPS → raw-IP HTTP LAN → truthful surface".
 *
 * **No schema participation.** This enum/classifier is a pure
 * utility with no persisted representation of its own — the
 * ladder is expected to persist its OUTCOME (which rung succeeded) using
 * existing dossier machinery
 * ([com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity]'s
 * `negotiatedScheme`/`rangeSupported`-shaped open-vocabulary columns, per
 * that entity's own precedent for recording a lane's negotiated-outcome
 * shape without a dedicated column) — no new table/column is introduced
 * here.
 */
enum class PlexHostnameClass {
    /**
     * Host is exactly `plex.tv` or ends in the dot-anchored `.plex.direct`
     * suffix — [EgressPolicy.isPlexRendezvousHost]'s own shape, reused
     * verbatim (see [PlexHostnameClassifier.classify]'s KDoc for why this is
     * a reuse, never a parallel re-implementation).
     */
    PLEX_DIRECT_RENDEZVOUS,

    /**
     * Host is a raw IPv4 or IPv6 literal — the ladder's second-rung
     * candidate (`raw-IP HTTP LAN`). This classification makes NO judgment
     * about whether the literal is actually private-space; that remains
     * [com.voxmachinaaudio.player.network.util.isLanRoutableAddress]'s
     * job against a RESOLVED [java.net.InetAddress] — a job this pure
     * string classifier never performs (no I/O).
     */
    RAW_IP_LITERAL,

    /**
     * Neither of the above — an ordinary DNS hostname (a reverse-proxy
     * domain, a LAN mDNS name, etc.). The ladder's terminal-rung case: this
     * class carries no plex.direct/raw-IP special handling of its own.
     */
    ORDINARY_HOSTNAME,
}

/**
 * Sole classification site for [PlexHostnameClass] — every future caller
 * (the ladder) classifies through [classify], never by
 * re-implementing the suffix/literal checks inline a second time.
 */
object PlexHostnameClassifier {

    /**
     * Classifies [host] (the bare host component of a URL — no scheme, port,
     * or path; [java.net.URL.getHost] already yields this shape, including
     * IPv6 literals WITHOUT surrounding brackets) into a [PlexHostnameClass].
     * Pure and host-string-only — no I/O, no DNS resolution.
     *
     * **Deliberately reuses [EgressPolicy.isPlexRendezvousHost]'s exact
     * suffix rule rather than re-implementing it.** One owner of "what
     * counts as a plex.tv/plex.direct host" across BOTH the (a3) egress-
     * admission surface and the TLS-ladder
     * surface. A future divergence between two independent copies of that
     * suffix rule (one file edited, the sibling forgotten) would silently
     * reopen the exact lookalike gap ([EgressPolicy]'s own KDoc example:
     * `evilplex.direct` / `plex.direct.evil.com`) a3's suffix matcher exists
     * to close — this function shares the single source of truth instead.
     */
    fun classify(host: String): PlexHostnameClass {
        val lower = host.lowercase()
        return when {
            EgressPolicy.isPlexRendezvousHost(lower) -> PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS
            isRawIpLiteral(lower) -> PlexHostnameClass.RAW_IP_LITERAL
            else -> PlexHostnameClass.ORDINARY_HOSTNAME
        }
    }

    /**
     * True when [host] has the SHAPE of a bare IPv4 or IPv6 literal — never
     * performs DNS resolution. A malformed-but-colon-shaped string that
     * slips past this coarse check falls through to
     * [com.voxmachinaaudio.player.network.util.isLanRoutableAddress]
     * later in the real ladder, which DOES fully validate via
     * [java.net.InetAddress.getByName] and fails closed there — this
     * function's job is classification, not validation.
     */
    private fun isRawIpLiteral(host: String): Boolean =
        IPV4_LITERAL_REGEX.matches(host) || IPV6_LITERAL_REGEX.matches(host)

    /** Coarse IPv4-literal shape (four dot-separated 1-3 digit groups, no
     *  range validation — [java.net.InetAddress.getByName] is the real
     *  validator downstream). */
    private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /** Coarse IPv6-literal shape (hex groups and colons only, no RFC 4291
     *  structural validation — same "classification, not validation"
     *  posture as the IPv4 regex above). */
    private val IPV6_LITERAL_REGEX = Regex("""^[0-9a-f:]+$""")
}
