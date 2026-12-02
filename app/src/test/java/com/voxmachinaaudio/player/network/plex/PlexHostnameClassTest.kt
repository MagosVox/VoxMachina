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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PlexHostnameClassifier] — Native Tongues G4 Gate A, deliverable 6
 * (plex.direct TLS ladder groundwork).
 */
class PlexHostnameClassTest {

    @Test
    fun `plex-tv classifies as PLEX_DIRECT_RENDEZVOUS`() {
        assertEquals(PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS, PlexHostnameClassifier.classify("plex.tv"))
    }

    @Test
    fun `a plex-direct subdomain classifies as PLEX_DIRECT_RENDEZVOUS`() {
        assertEquals(PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS, PlexHostnameClassifier.classify("nas1234.plex.direct"))
    }

    @Test
    fun `a lookalike plex-direct host does NOT classify as PLEX_DIRECT_RENDEZVOUS`() {
        assertEquals(PlexHostnameClass.ORDINARY_HOSTNAME, PlexHostnameClassifier.classify("evilplex.direct"))
        assertEquals(PlexHostnameClass.ORDINARY_HOSTNAME, PlexHostnameClassifier.classify("plex.direct.evil.com"))
    }

    @Test
    fun `an IPv4 literal classifies as RAW_IP_LITERAL`() {
        assertEquals(PlexHostnameClass.RAW_IP_LITERAL, PlexHostnameClassifier.classify("192.168.1.50"))
    }

    @Test
    fun `an IPv6 literal classifies as RAW_IP_LITERAL`() {
        assertEquals(PlexHostnameClass.RAW_IP_LITERAL, PlexHostnameClassifier.classify("fe80::1"))
    }

    @Test
    fun `an ordinary DNS hostname classifies as ORDINARY_HOSTNAME`() {
        assertEquals(PlexHostnameClass.ORDINARY_HOSTNAME, PlexHostnameClassifier.classify("myserver.example.com"))
        assertEquals(PlexHostnameClass.ORDINARY_HOSTNAME, PlexHostnameClassifier.classify("nas.local"))
    }

    @Test
    fun `classification is case-insensitive for the plex-direct family`() {
        assertEquals(PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS, PlexHostnameClassifier.classify("NAS1234.PLEX.DIRECT"))
    }
}
