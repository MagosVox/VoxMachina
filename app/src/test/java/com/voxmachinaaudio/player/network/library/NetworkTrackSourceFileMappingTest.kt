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
 * Unit tests for [NetworkTrack.toPlaybackRequest]'s [Advertised.SourceFile]
 * MIME derivation (private `advertisedMimeType()`, exercised indirectly via
 * `request.mimeType` — same idiom as [NetworkTrackMappingTest]'s
 * [Advertised.Didl] coverage).
 *
 * Native Tongues G1 Gate B (Fabricator "The Spoken Tongue") — L21/R-G1-7/L23.
 *
 * **The chosen transcode-declaration shape, pinned here:** `advertisedMimeType()`
 * ALWAYS derives from [Advertised.SourceFile.contentType]/[Advertised.SourceFile.suffix]
 * (source-file truth) and NEVER from [Advertised.SourceFile.transcodedContentType]/
 * [Advertised.SourceFile.transcodedSuffix] — even when a transcode is declared.
 * See [Advertised.SourceFile.transcodeDeclared] KDoc for the full reasoning: that
 * accessor, not this derivation, is the exposed seam for a pre-open admission
 * check. `TranscodingDetectorTest`'s "Native Tongues G1 Gate B" section pins
 * the consequence at the
 * [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
 * layer — a server that dishonors its own transcode declaration (serves the
 * declared-transcoded bytes instead of the raw/download-endpoint source bytes)
 * is still caught, because the SOURCE mime this function returns will mismatch
 * the observed transcoded Content-Type at Step 3.
 */
class NetworkTrackSourceFileMappingTest {

    private fun makeTrack(
        suffix: String? = "flac",
        contentType: String? = "audio/flac",
        transcodedContentType: String? = null,
        transcodedSuffix: String? = null,
        serverId: String = "uuid-server-1",
        bitDepth: Int? = null,
        samplingRate: Int? = null,
    ): NetworkTrack = NetworkTrack(
        serverId = serverId,
        id = "item1",
        uri = "https://server/rest/download.view?id=item1",
        title = "Test Track",
        artist = "Test Artist",
        album = "Test Album",
        albumArtUri = null,
        durationMs = 240_000L,
        advertised = Advertised.SourceFile(
            suffix = suffix,
            contentType = contentType,
            transcodedContentType = transcodedContentType,
            transcodedSuffix = transcodedSuffix,
            bitDepth = bitDepth,
            samplingRate = samplingRate,
        ),
    )

    // -------------------------------------------------------------------------
    // contentType priority over suffix
    // -------------------------------------------------------------------------

    @Test
    fun `contentType is preferred over suffix when both present`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/x-flac")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals(
            "contentType must win over suffix-derived MIME when both are present",
            "audio/x-flac",
            request.mimeType,
        )
    }

    // -------------------------------------------------------------------------
    // suffix fallback — full L23 coverage (flac, wav, dsf, dff, aiff/aif, ape,
    // wv, mp3, m4a/mp4, ogg/oga, opus)
    // -------------------------------------------------------------------------

    @Test
    fun `suffix fallback derives flac`() {
        val track = makeTrack(suffix = "flac", contentType = null)
        assertEquals("audio/flac", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives wav`() {
        val track = makeTrack(suffix = "wav", contentType = null)
        assertEquals("audio/wav", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives dsf`() {
        val track = makeTrack(suffix = "dsf", contentType = null)
        assertEquals("audio/dsf", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives dff`() {
        val track = makeTrack(suffix = "dff", contentType = null)
        assertEquals("audio/dff", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives aiff from aiff extension`() {
        val track = makeTrack(suffix = "aiff", contentType = null)
        assertEquals("audio/aiff", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives aiff from aif extension`() {
        val track = makeTrack(suffix = "aif", contentType = null)
        assertEquals("audio/aiff", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives ape`() {
        val track = makeTrack(suffix = "ape", contentType = null)
        assertEquals("audio/ape", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives wavpack from wv extension`() {
        val track = makeTrack(suffix = "wv", contentType = null)
        assertEquals("audio/wavpack", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives mp3 as audio mpeg`() {
        val track = makeTrack(suffix = "mp3", contentType = null)
        assertEquals("audio/mpeg", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives mp4 from m4a extension`() {
        val track = makeTrack(suffix = "m4a", contentType = null)
        assertEquals("audio/mp4", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives mp4 from mp4 extension`() {
        val track = makeTrack(suffix = "mp4", contentType = null)
        assertEquals("audio/mp4", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives ogg`() {
        val track = makeTrack(suffix = "ogg", contentType = null)
        assertEquals("audio/ogg", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives ogg from oga extension`() {
        val track = makeTrack(suffix = "oga", contentType = null)
        assertEquals("audio/ogg", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback derives opus`() {
        val track = makeTrack(suffix = "opus", contentType = null)
        assertEquals("audio/opus", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `suffix fallback is case-insensitive`() {
        val track = makeTrack(suffix = "FLAC", contentType = null)
        assertEquals("audio/flac", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    // -------------------------------------------------------------------------
    // absence handling
    // -------------------------------------------------------------------------

    @Test
    fun `unknown suffix with no contentType maps to null mimeType`() {
        val track = makeTrack(suffix = "xyz-exotic", contentType = null)
        assertNull(
            "An unrecognized suffix with no contentType evidence is honest " +
                "absence, not a fabricated guess.",
            track.toPlaybackRequest(serverId = track.serverId).mimeType,
        )
    }

    @Test
    fun `both suffix and contentType null maps to null mimeType`() {
        val track = makeTrack(suffix = null, contentType = null)
        assertNull(track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    // -------------------------------------------------------------------------
    // transcode-declared shape: NEVER consulted by the MIME derivation
    // -------------------------------------------------------------------------

    @Test
    fun `declared transcode does not override source contentType`() {
        val track = makeTrack(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = "audio/mpeg",
            transcodedSuffix = "mp3",
        )

        assertEquals(
            "A declared server-side transcode must never silently substitute " +
                "into the single generic advertised-mime slot the detector compares " +
                "against observed Content-Type — see Advertised.SourceFile.transcodeDeclared KDoc.",
            "audio/flac",
            track.toPlaybackRequest(serverId = track.serverId).mimeType,
        )
    }

    @Test
    fun `declared transcode with suffix-only source evidence still derives from source suffix`() {
        val track = makeTrack(
            suffix = "flac",
            contentType = null,
            transcodedContentType = "audio/mpeg",
            transcodedSuffix = "mp3",
        )

        assertEquals("audio/flac", track.toPlaybackRequest(serverId = track.serverId).mimeType)
    }

    @Test
    fun `declared transcode is exposed via Advertised transcodeDeclared for a future pre-open caller`() {
        val track = makeTrack(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = "audio/mpeg",
            transcodedSuffix = "mp3",
        )

        val advertised = track.advertised as Advertised.SourceFile
        assertEquals(
            "transcodeDeclared is the exposed seam — mimeType stays source-truth " +
                "while this accessor carries the server's own admission separately.",
            true,
            advertised.transcodeDeclared,
        )
    }

    // -------------------------------------------------------------------------
    // serverDeclaredTranscode carrier — the pre-open seam wired onto the request
    // (Native Tongues G1 Gate B Wave 2, R-G1-7/NT-I7).
    // -------------------------------------------------------------------------

    @Test
    fun `serverDeclaredTranscode is true on the request when transcodedContentType is declared`() {
        val track = makeTrack(
            suffix = "dsf",
            contentType = "audio/dsf",
            transcodedContentType = "audio/mpeg",
            transcodedSuffix = null,
        )

        assertEquals(true, track.toPlaybackRequest(serverId = track.serverId).serverDeclaredTranscode)
    }

    @Test
    fun `serverDeclaredTranscode is true on the request when only transcodedSuffix is declared`() {
        val track = makeTrack(
            suffix = "dsf",
            contentType = "audio/dsf",
            transcodedContentType = null,
            transcodedSuffix = "mp3",
        )

        assertEquals(true, track.toPlaybackRequest(serverId = track.serverId).serverDeclaredTranscode)
    }

    @Test
    fun `serverDeclaredTranscode is false when SourceFile declares no transcode`() {
        val track = makeTrack(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = null,
            transcodedSuffix = null,
        )

        assertEquals(false, track.toPlaybackRequest(serverId = track.serverId).serverDeclaredTranscode)
    }

    @Test
    fun `serverDeclaredTranscode is false via the LibrarySource-supplying overload too`() {
        val track = makeTrack(
            suffix = "dsf",
            contentType = "audio/dsf",
            transcodedContentType = "audio/mpeg",
            transcodedSuffix = "mp3",
        )
        val source = object : LibrarySource {
            override val serverId: String = track.serverId
            override val friendlyName: String = "Test Server"
            override fun browseTracks(
                containerId: String,
                requestedPageSize: Int,
                sort: BrowseSort,
            ): kotlinx.coroutines.flow.Flow<BrowsePageResult> = kotlinx.coroutines.flow.emptyFlow()

            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }

        // The LibrarySource overload must carry the same declared-transcode truth
        // as the serverId-only overload — both derive from the same Advertised
        // value via the shared advertisedTranscodeDeclared() helper.
        assertEquals(true, track.toPlaybackRequest(source = source).serverDeclaredTranscode)
    }

    @Test
    fun `Advertised Didl origin never declares a transcode`() {
        val didlTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.Didl(
                protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
                allResourcesTranscoded = false,
            ),
        )

        assertEquals(
            "DLNA-lane tracks carry no catalog transcode-declaration evidence (NT-I5) — " +
                "must never spuriously refuse pre-open.",
            false,
            didlTrack.toPlaybackRequest(serverId = didlTrack.serverId).serverDeclaredTranscode,
        )
    }

    @Test
    fun `Advertised None origin never declares a transcode`() {
        val noneTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.None,
        )

        assertEquals(false, noneTrack.toPlaybackRequest(serverId = noneTrack.serverId).serverDeclaredTranscode)
    }

    // -------------------------------------------------------------------------
    // nativeSongId producer wire — Gate B cure (P0). Advertised.SourceFile
    // (native-lane provenance) must carry NetworkTrack.id through onto
    // ScrobbleMetadata.nativeSongId; Didl/None must stay null (NT-I5).
    // -------------------------------------------------------------------------

    @Test
    fun `SourceFile-advertised track carries its id as nativeSongId — serverId overload`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/flac")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals("item1", request.scrobbleMetadata?.nativeSongId)
    }

    @Test
    fun `SourceFile-advertised track carries its id as nativeSongId — LibrarySource overload`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/flac")
        val source = object : LibrarySource {
            override val serverId: String = track.serverId
            override val friendlyName: String = "Test Server"
            override fun browseTracks(
                containerId: String,
                requestedPageSize: Int,
                sort: BrowseSort,
            ): kotlinx.coroutines.flow.Flow<BrowsePageResult> = kotlinx.coroutines.flow.emptyFlow()

            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }

        val request = track.toPlaybackRequest(source = source)

        assertEquals("item1", request.scrobbleMetadata?.nativeSongId)
    }

    @Test
    fun `Advertised Didl origin never carries a nativeSongId`() {
        val didlTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.Didl(
                protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
                allResourcesTranscoded = false,
            ),
        )

        assertNull(didlTrack.toPlaybackRequest(serverId = didlTrack.serverId).scrobbleMetadata?.nativeSongId)
    }

    @Test
    fun `Advertised None origin never carries a nativeSongId`() {
        val noneTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.None,
        )

        assertNull(noneTrack.toPlaybackRequest(serverId = noneTrack.serverId).scrobbleMetadata?.nativeSongId)
    }

    // -------------------------------------------------------------------------
    // sourceServerId producer wire — Native Tongues G1 Gate C cure wave, Cure 4c
    // (Logis cross-server-isolation finding). Gated IDENTICALLY to nativeSongId
    // — both-null or both-populated together (ScrobbleMetadata's own KDoc).
    // -------------------------------------------------------------------------

    @Test
    fun `SourceFile-advertised track carries its owning serverId as sourceServerId — serverId overload`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/flac")

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals(track.serverId, request.scrobbleMetadata?.sourceServerId)
    }

    @Test
    fun `SourceFile-advertised track carries its owning serverId as sourceServerId — LibrarySource overload`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/flac")
        val source = object : LibrarySource {
            override val serverId: String = track.serverId
            override val friendlyName: String = "Test Server"
            override fun browseTracks(
                containerId: String,
                requestedPageSize: Int,
                sort: BrowseSort,
            ): kotlinx.coroutines.flow.Flow<BrowsePageResult> = kotlinx.coroutines.flow.emptyFlow()

            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }

        val request = track.toPlaybackRequest(source = source)

        assertEquals(track.serverId, request.scrobbleMetadata?.sourceServerId)
    }

    @Test
    fun `Advertised Didl origin never carries a sourceServerId`() {
        val didlTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.Didl(
                protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
                allResourcesTranscoded = false,
            ),
        )

        assertNull(didlTrack.toPlaybackRequest(serverId = didlTrack.serverId).scrobbleMetadata?.sourceServerId)
    }

    @Test
    fun `Advertised None origin never carries a sourceServerId`() {
        val noneTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.None,
        )

        assertNull(noneTrack.toPlaybackRequest(serverId = noneTrack.serverId).scrobbleMetadata?.sourceServerId)
    }

    // -------------------------------------------------------------------------
    // advertisedBitDepth/advertisedSamplingRate carrier — Native Tongues G1
    // Gate C witness-comparison seam (NT-I6 — an additional contradiction
    // trigger onto AndroidPlaybackSourceResolver.openNetworkPipeline's Step
    // 6-ter, never a substitute for the byte/header witness).
    // -------------------------------------------------------------------------

    @Test
    fun `advertisedBitDepth and advertisedSamplingRate are carried from SourceFile when attested`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/flac", bitDepth = 24, samplingRate = 96000)

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertEquals(24, request.advertisedBitDepth)
        assertEquals(96000, request.advertisedSamplingRate)
    }

    @Test
    fun `advertisedBitDepth and advertisedSamplingRate are null when SourceFile leaves them unattested`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/flac", bitDepth = null, samplingRate = null)

        val request = track.toPlaybackRequest(serverId = track.serverId)

        assertNull(
            "A legacy (non-OpenSubsonic) server's SourceFile carries null here — the " +
                "resolver's Step 6-ter confidence gate must never fire for it (falls to " +
                "header witness alone, unchanged).",
            request.advertisedBitDepth,
        )
        assertNull(request.advertisedSamplingRate)
    }

    @Test
    fun `advertisedBitDepth and advertisedSamplingRate are carried via the LibrarySource overload too`() {
        val track = makeTrack(suffix = "flac", contentType = "audio/flac", bitDepth = 16, samplingRate = 44100)
        val source = object : LibrarySource {
            override val serverId: String = track.serverId
            override val friendlyName: String = "Test Server"
            override fun browseTracks(
                containerId: String,
                requestedPageSize: Int,
                sort: BrowseSort,
            ): kotlinx.coroutines.flow.Flow<BrowsePageResult> = kotlinx.coroutines.flow.emptyFlow()

            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }

        val request = track.toPlaybackRequest(source = source)

        assertEquals(16, request.advertisedBitDepth)
        assertEquals(44100, request.advertisedSamplingRate)
    }

    @Test
    fun `Advertised Didl origin never carries advertisedBitDepth or advertisedSamplingRate`() {
        val didlTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.Didl(
                protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
                allResourcesTranscoded = false,
            ),
        )

        val request = didlTrack.toPlaybackRequest(serverId = didlTrack.serverId)
        assertNull(
            "DLNA-lane tracks carry no catalog bitDepth/samplingRate evidence (NT-I5) — " +
                "Step 6-ter's confidence gate must never fire for them.",
            request.advertisedBitDepth,
        )
        assertNull(request.advertisedSamplingRate)
    }

    @Test
    fun `Advertised None origin never carries advertisedBitDepth or advertisedSamplingRate`() {
        val noneTrack = NetworkTrack(
            serverId = "uuid-server-1",
            id = "item1",
            uri = "http://192.168.1.10:8200/music/track.flac",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            albumArtUri = null,
            durationMs = 240_000L,
            advertised = Advertised.None,
        )

        val request = noneTrack.toPlaybackRequest(serverId = noneTrack.serverId)
        assertNull(request.advertisedBitDepth)
        assertNull(request.advertisedSamplingRate)
    }
}
