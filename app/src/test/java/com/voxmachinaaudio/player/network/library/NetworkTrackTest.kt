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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [NetworkTrack].
 *
 * Gate 2 mandatory paths per Amendment AD:
 * - data class equals/hashCode contract
 * - allResourcesTranscoded preservation from DIDLItem (now: from [Advertised.Didl],
 *   the lane-neutral model's DLNA-provenance-typed variant — Native Tongues G0
 *   foundation cure, Architect P0. Mechanical rewrite: `didlItem`/`selectedResource`
 *   construction params replaced by the flat lane-neutral fields, and the
 *   `allResourcesTranscoded` top-level constructor arg replaced by
 *   `advertised = Advertised.Didl(...)` — the value under test is unchanged.
 */
class NetworkTrackTest {

    private fun makeTrack(
        id: String = "item1",
        allResourcesTranscoded: Boolean = false,
        protocolInfo: String = "http-get:*:audio/flac:DLNA.ORG_CI=0",
        serverId: String = "uuid-server-1",
    ): NetworkTrack = NetworkTrack(
        serverId = serverId,
        id = id,
        uri = "http://server/track.flac",
        title = "Test Track",
        artist = "Test Artist",
        album = "Test Album",
        albumArtUri = null,
        durationMs = 240_000L,
        advertised = Advertised.Didl(
            protocolInfo = protocolInfo,
            allResourcesTranscoded = allResourcesTranscoded,
        ),
    )

    @Test
    fun `data class equals and hashCode works correctly`() {
        val track1 = makeTrack()
        val track2 = makeTrack()
        val trackDifferentServer = makeTrack(serverId = "uuid-server-2")

        assertEquals(track1, track2)
        assertEquals(track1.hashCode(), track2.hashCode())
        assertNotEquals(track1, trackDifferentServer)
        assertNotEquals(track1.hashCode(), trackDifferentServer.hashCode())
    }

    @Test
    fun `preserves allResourcesTranscoded from DIDLItem via Advertised Didl`() {
        val track = makeTrack(
            allResourcesTranscoded = true,
            protocolInfo = "http-get:*:audio/mpeg:DLNA.ORG_CI=1",
        )

        val advertised = track.advertised
        assertTrue(advertised is Advertised.Didl)
        assertTrue(
            "allResourcesTranscoded must be preserved from DIDLItem",
            (advertised as Advertised.Didl).allResourcesTranscoded,
        )
    }
}
