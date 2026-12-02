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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [NetworkTrack.toPlaybackRequest] and [extractMime].
 *
 * Gate 3 mandatory paths per Amendment AL:
 * - [toPlaybackRequest] mapping correctness — all fields from NetworkTrack
 * - [extractMime] happy path — standard 4-segment protocolInfo
 * - [extractMime] edge cases — fewer than 3 segments, empty MIME segment, malformed input
 *
 * Gate 3 invariant 1: [toPlaybackRequest] is the only mapping site from NetworkTrack
 * to OneFilePlaybackRequest. [OneFilePlaybackRequest] is unmodified.
 *
 * **Native Tongues G0 foundation cure, Architect P0 — mechanical rewrite:** every
 * construction site here replaced the `didlItem =`/`selectedResource =` params with
 * the lane-neutral flat fields plus `advertised = Advertised.Didl(protocolInfo = ...)`.
 * The values under test (title/artist/album/uri/protocolInfo/duration and the
 * mapping assertions against them) are byte-identical to the pre-cure DIDL-typed
 * version — only the construction shape changed (NT-I5).
 */
class NetworkTrackMappingTest {

    private fun makeTrack(
        uri: String = "http://server/track.flac",
        title: String = "Test Track",
        artist: String? = "Test Artist",
        album: String? = "Test Album",
        albumArtUri: String? = null,
        protocolInfo: String = "http-get:*:audio/flac:DLNA.ORG_CI=0",
        durationMs: Long? = 240_000L,
        serverId: String = "uuid-server-1",
    ): NetworkTrack = NetworkTrack(
        serverId = serverId,
        id = "item1",
        uri = uri,
        title = title,
        artist = artist,
        album = album,
        albumArtUri = albumArtUri,
        durationMs = durationMs,
        advertised = Advertised.Didl(
            protocolInfo = protocolInfo,
            allResourcesTranscoded = false,
        ),
    )

    // -------------------------------------------------------------------------
    // toPlaybackRequest mapping
    // -------------------------------------------------------------------------

    @Test
    fun `toPlaybackRequest maps uri from selectedResource`() {
        val track = makeTrack(uri = "http://nas/music/track.flac")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals("http://nas/music/track.flac", request.uriString)
    }

    @Test
    fun `toPlaybackRequest maps displayName from didlItem title`() {
        val track = makeTrack(title = "Aria in D Minor")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals("Aria in D Minor", request.displayName)
    }

    @Test
    fun `toPlaybackRequest maps artist from didlItem`() {
        val track = makeTrack(artist = "Johann Sebastian Bach")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals("Johann Sebastian Bach", request.artist)
    }

    @Test
    fun `toPlaybackRequest maps null artist when absent`() {
        val track = makeTrack(artist = null)

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertNull(request.artist)
    }

    @Test
    fun `toPlaybackRequest maps album from didlItem`() {
        val track = makeTrack(album = "Goldberg Variations")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals("Goldberg Variations", request.album)
    }

    @Test
    fun `toPlaybackRequest sets mimeType from extractMime on protocolInfo`() {
        val track = makeTrack(protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals("audio/flac", request.mimeType)
    }

    @Test
    fun `toPlaybackRequest maps null mimeType for Advertised None`() {
        val track = makeTrack().copy(advertised = Advertised.None)

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertNull(
            "Advertised.None carries no MIME evidence to unwrap — no lane produces it yet, " +
                "but toPlaybackRequest must stay exhaustively lawful",
            request.mimeType,
        )
    }

    // -------------------------------------------------------------------------
    // scrobbleMetadata — SNC Resurrection II Gate 5 build item 3 (unwall):
    // network tracks now carry DIDL-derived ScrobbleMetadata; tracks whose DIDL
    // lacks artist/title stay honestly non-scrobbleable (null).
    // -------------------------------------------------------------------------

    @Test
    fun `toPlaybackRequest builds scrobbleMetadata from complete DIDL fields`() {
        val track = makeTrack(
            title = "Aria in D Minor",
            artist = "Johann Sebastian Bach",
            album = "Goldberg Variations",
            durationMs = 240_000L,
        )

        val request = track.toPlaybackRequest(serverId = track.serverId)

        val meta = request.scrobbleMetadata
        assertNotNull(meta)
        assertEquals("Johann Sebastian Bach", meta!!.artist)
        assertEquals("Aria in D Minor", meta.trackTitle)
        assertEquals("Goldberg Variations", meta.album)
        assertEquals(240_000L, meta.durationMs)
        assertNull(meta.albumArtist)
        assertNull(meta.trackNumber)
        assertNull(meta.mbid)
    }

    @Test
    fun `toPlaybackRequest with DIDL-sparse item lacking artist maps null scrobbleMetadata`() {
        val track = makeTrack(artist = null)

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertNull(request.scrobbleMetadata)
    }

    @Test
    fun `toPlaybackRequest with duration-absent resource maps scrobbleMetadata durationMs 0`() {
        val track = makeTrack(durationMs = null)

        val request = track.toPlaybackRequest(serverId = track.serverId)

        val meta = request.scrobbleMetadata
        assertNotNull(meta)
        assertEquals(
            "Absent DIDL duration must map to 0L — the tracker's fixed 4-minute arm handles it",
            0L,
            meta!!.durationMs,
        )
    }

    @Test
    fun `toPlaybackRequest with blank DIDL artist maps null scrobbleMetadata`() {
        val track = makeTrack(artist = "   ")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertNull(
            "Blank DIDL artist must stay honestly non-scrobbleable — no placeholder substitution",
            request.scrobbleMetadata,
        )
    }

    @Test
    fun `toPlaybackRequest sets id to 0`() {
        val track = makeTrack()

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals(0L, request.id)
    }

    // -------------------------------------------------------------------------
    // Rite of the Walked Seam, Gate 3, P1-3 (NT-I3/NT-I2) — the fallback
    // overload must carry sourceServerId onto the REQUEST itself, not merely
    // into scrobbleMetadataForTrack's sourceServerId param of the same name.
    // RED before the cure: the fallback overload omitted `sourceServerId =`
    // on the OneFilePlaybackRequest construction entirely, so this asserted
    // null (the field's default) instead of the supplied serverId — a
    // fallback-path network open then resolved no CredentialProvider and
    // opened unauthenticated regardless of enrollment.
    // -------------------------------------------------------------------------

    @Test
    fun `fallback overload toPlaybackRequest carries sourceServerId onto the request`() {
        val track = makeTrack(serverId = "uuid-server-fallback")

        val request = track.toPlaybackRequest(serverId = "uuid-server-fallback")

        assertEquals(
            "The fallback overload's sourceServerId parameter must reach " +
                "OneFilePlaybackRequest.sourceServerId — the auth-identity key " +
                "NetworkInputStream.open resolves a CredentialProvider from.",
            "uuid-server-fallback",
            request.sourceServerId,
        )
    }

    // -------------------------------------------------------------------------
    // extractMime
    // -------------------------------------------------------------------------

    @Test
    fun `extractMime returns MIME type from standard 4-segment protocolInfo`() {
        assertEquals("audio/flac", extractMime("http-get:*:audio/flac:DLNA.ORG_CI=0"))
    }

    @Test
    fun `extractMime returns MIME type from 3-segment protocolInfo`() {
        assertEquals("audio/mpeg", extractMime("http-get:*:audio/mpeg"))
    }

    @Test
    fun `extractMime returns null for 2-segment input`() {
        assertNull(extractMime("http-get:*"))
    }

    @Test
    fun `extractMime returns null for single-segment input`() {
        assertNull(extractMime("http-get"))
    }

    @Test
    fun `extractMime returns null for empty string`() {
        assertNull(extractMime(""))
    }

    @Test
    fun `extractMime returns null when MIME segment is empty`() {
        // protocolInfo with empty third segment (malformed server)
        assertNull(extractMime("http-get:*::DLNA.ORG_CI=0"))
    }

    @Test
    fun `extractMime handles audio slash mpeg with extra params`() {
        assertEquals("audio/mpeg", extractMime("http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;DLNA.ORG_CI=0"))
    }

    @Test
    fun `extractMime handles transcoded MIME type`() {
        assertEquals("audio/mpeg", extractMime("http-get:*:audio/mpeg:DLNA.ORG_CI=1"))
    }
}
