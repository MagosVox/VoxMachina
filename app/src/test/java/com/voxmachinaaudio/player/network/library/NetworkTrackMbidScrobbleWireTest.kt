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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `ScrobbleMetadata.mbid` population coverage — Rite of the Abiding Name,
 * Gate B ("The Three Witnesses"), rite §4 Gate B "MBID-from-directory ->
 * ScrobbleMetadata.mbid unlock". Mirrors
 * [NetworkTrackSourceFileMappingTest]'s own construction idiom and
 * [NetworkTrackMappingTest]'s existing `nativeSongId`/`sourceServerId` gating
 * coverage (same producer wire, `scrobbleMetadataForTrack`), scoped to the
 * new `mbid` field specifically.
 */
class NetworkTrackMbidScrobbleWireTest {

    private fun sourceFileTrack(mbid: String?): NetworkTrack = NetworkTrack(
        serverId = "uuid-server-1",
        id = "item1",
        uri = "https://server/rest/download.view?id=item1",
        title = "Binary Psalm",
        artist = "Mechanicum",
        album = "Litanies",
        albumArtUri = null,
        durationMs = 240_000L,
        advertised = Advertised.SourceFile(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = null,
            transcodedSuffix = null,
            bitDepth = null,
            samplingRate = null,
        ),
        mbid = mbid,
    )

    private fun didlTrack(mbid: String?): NetworkTrack = NetworkTrack(
        serverId = "uuid-server-1",
        id = "item1",
        uri = "https://server/item1",
        title = "Binary Psalm",
        artist = "Mechanicum",
        album = "Litanies",
        albumArtUri = null,
        durationMs = 240_000L,
        advertised = Advertised.Didl(protocolInfo = "http-get:*:audio/flac:*", allResourcesTranscoded = false),
        mbid = mbid,
    )

    @Test
    fun `SourceFile-advertised track with a served MBID carries it onto ScrobbleMetadata mbid`() {
        val track = sourceFileTrack(mbid = "11111111-2222-3333-4444-555555555555")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals("11111111-2222-3333-4444-555555555555", request.scrobbleMetadata?.mbid)
    }

    @Test
    fun `SourceFile-advertised track with a served MBID carries it -- LibrarySource overload too`() {
        val source = object : LibrarySource {
            override val serverId: String = "uuid-server-1"
            override val friendlyName: String = "Test Server"
            override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort) =
                throw NotImplementedError()

            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }
        val track = sourceFileTrack(mbid = "11111111-2222-3333-4444-555555555555")

        val request = track.toPlaybackRequest(source)

        assertEquals("11111111-2222-3333-4444-555555555555", request.scrobbleMetadata?.mbid)
    }

    @Test
    fun `SourceFile-advertised track with NO served MBID leaves ScrobbleMetadata mbid null`() {
        val track = sourceFileTrack(mbid = null)

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertNull(request.scrobbleMetadata?.mbid)
    }

    @Test
    fun `Advertised Didl origin never carries an mbid onto ScrobbleMetadata, even if the field were populated`() {
        // DIDL-Lite parsing never produces a non-null NetworkTrack.mbid in
        // production, but the gate is on `advertised`'s TYPE, not on whether
        // the field happens to be null -- this proves the gate itself, not
        // merely the common case.
        val track = didlTrack(mbid = "11111111-2222-3333-4444-555555555555")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertNull(request.scrobbleMetadata?.mbid)
    }
}
