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

import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.BrowseResult
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.content.DIDLContainer
import com.voxmachinaaudio.player.network.content.DIDLItem
import com.voxmachinaaudio.player.network.content.DIDLResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Adapter round-trip pins — Native Tongues G0 foundation cure, Architect P0.
 *
 * [NetworkLibrarySource] is the sole site that maps DLNA's `DIDLItem`/
 * `DIDLResource`/`DIDLContainer` wire model into the lane-neutral
 * [NetworkTrack]/[NetworkContainer]/[Advertised.Didl] model. These pins drive
 * that mapping through the real [NetworkLibrarySource.browseTracks] pagination
 * (not a hand-rolled mapper call) and assert that every field
 * [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
 * and [com.voxmachinaaudio.player.engine.workflow] resolver derivation
 * consume — `protocolInfo` (via `extractMime`) and `allResourcesTranscoded` —
 * survives the DIDLItem/DIDLResource → NetworkTrack hop byte-identical to the
 * pre-cure DIDL-typed NetworkTrack (NT-I5: representation refactor, not a
 * behaviour change).
 *
 * The `allResourcesTranscoded` adapter pin itself lives in
 * `NetworkLibrarySourceTest` (Gate 2 invariant 9) — do not re-duplicate it here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DidlAdapterPinTest {

    private class FakeContentDirectoryBrowser(
        private val outcome: BrowseOutcome,
    ) : ContentDirectoryBrowser {
        override suspend fun browse(
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ): BrowseOutcome = outcome
    }

    private fun makeResource(
        uri: String = "http://server/track.flac",
        protocolInfo: String = "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_CI=0",
    ): DIDLResource = DIDLResource(
        uri = uri,
        protocolInfo = protocolInfo,
        durationMs = 222_000L,
        sizeBytes = 25_000_000L,
        sampleRateHz = 96000,
        bitDepth = 24,
        channelCount = 2,
        bitrateKbps = 4600,
    )

    private fun makeSource(outcome: BrowseOutcome): NetworkLibrarySource = NetworkLibrarySource(
        serverId = "uuid-adapter-pin",
        friendlyName = "Adapter Pin Server",
        controlUrl = "http://server/ContentDirectory/control",
        contentDirectoryClient = FakeContentDirectoryBrowser(outcome),
        scope = CoroutineScope(SupervisorJob()),
    )

    @Test
    fun `adapter preserves protocolInfo verbatim inside Advertised Didl`() = runTest {
        val resource = makeResource(protocolInfo = "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_CI=0")
        val item = DIDLItem(
            id = "pin-item",
            parentId = "0",
            title = "Pin Track",
            artist = "Pin Artist",
            album = "Pin Album",
            albumArtUri = "http://server/art.jpg",
            resources = listOf(resource),
            allResourcesTranscoded = false,
        )
        val outcome = BrowseOutcome.Success(
            BrowseResult(
                items = listOf(item),
                containers = emptyList(),
                totalMatches = 1,
                numberReturned = 1,
            ),
        )

        val results = makeSource(outcome).browseTracks(containerId = "0").toList()
        val page = results.first { it is BrowsePageResult.Page } as BrowsePageResult.Page
        val track = page.tracks.single()

        assertEquals("http://server/track.flac", track.uri)
        assertEquals("pin-item", track.id)
        assertEquals("Pin Track", track.title)
        assertEquals("Pin Artist", track.artist)
        assertEquals("Pin Album", track.album)
        assertEquals("http://server/art.jpg", track.albumArtUri)
        assertEquals(222_000L, track.durationMs)

        val advertised = track.advertised
        assertTrue(advertised is Advertised.Didl)
        assertEquals(
            "protocolInfo must survive the DIDLResource -> Advertised.Didl hop verbatim — " +
                "this is the exact string extractMime() and TranscodingDetector's advertised " +
                "side consume downstream",
            "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_CI=0",
            (advertised as Advertised.Didl).protocolInfo,
        )

        // Derived mimeType via the toPlaybackRequest site — the single unwrap point.
        val request = track.toPlaybackRequest(track.serverId)
        assertEquals("audio/flac", request.mimeType)
    }

    @Test
    fun `adapter preserves NetworkContainer id title childCount from DIDLContainer`() = runTest {
        val container = DIDLContainer(id = "c-pin", parentId = "0", title = "Pin Container", childCount = 7)
        val outcome = BrowseOutcome.Success(
            BrowseResult(
                items = emptyList(),
                containers = listOf(container),
                totalMatches = 1,
                numberReturned = 1,
            ),
        )

        val results = makeSource(outcome).browseTracks(containerId = "0").toList()
        val page = results.first { it is BrowsePageResult.Page } as BrowsePageResult.Page
        val neutral = page.containers.single()

        assertEquals("c-pin", neutral.id)
        assertEquals("Pin Container", neutral.title)
        assertEquals(7, neutral.childCount)
    }
}
