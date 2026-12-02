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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.StreamChartaTags
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Derivation pins for [deriveNetworkChartaSong] — SNC Resurrection II, Gate 5
 * (Regent ruling 2026-08-24: the Charta populates from the stream's own
 * metadata for network tracks; the sole stated absence is the assay).
 *
 * Kept pure (no Compose, no Robolectric) per the house extraction idiom — see
 * [ChartaDismissGuardTest]'s KDoc for the harness state-of-truth. Compose-level
 * verification of the rendered rows carries to device-proof per the Compose
 * test law.
 *
 * Three-way precedence under pin:
 *  1. stream tags present + diag coherent → decoder truth wins
 *  2. stream tags absent / diag incoherent → DIDL advertisement fallback
 *  3. nothing present → blank-field carrier (rows omit; no fabrication)
 */
class NetworkChartaDerivationTest {

    private val streamUri = "http://192.168.1.10:8200/MediaItems/42.flac"

    private fun networkRequest(
        displayName: String = "Didl Title",
        artist: String? = "Didl Artist",
        album: String? = "Didl Album",
        albumArtUri: String? = "http://192.168.1.10:8200/art/42.jpg",
        durationMs: Long? = 251_000L,
    ) = OneFilePlaybackRequest(
        id = 0L,
        uriString = streamUri,
        displayName = displayName,
        artist = artist,
        album = album,
        albumArtUri = albumArtUri,
        durationMs = durationMs,
    )

    private fun sourceWith(
        tags: StreamChartaTags?,
        durationMs: Long? = 250_432L,
    ) = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 44_100,
        bitDepth = 16,
        channelCount = 2,
        durationMs = durationMs,
        decoderPath = DecoderPath.SOFTWARE_FFMPEG,
        bitrateKbps = null,
        streamTags = tags,
        sourceIdentifier = "Server / Didl Title",
    )

    // ── 1. Stream tags present — decoder truth wins over DIDL advertisement ──

    @Test
    fun `stream tags win over DIDL fields when diag is coherent`() {
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(),
            source = sourceWith(
                StreamChartaTags(
                    title = "Stream Title",
                    artist = "Stream Artist",
                    album = "Stream Album",
                    year = 1985,
                )
            ),
            diagTrackUri = streamUri,
        )!!
        assertEquals("Stream Title", song.title)
        assertEquals("Stream Artist", song.artist)
        assertEquals("Stream Album", song.album)
        assertEquals(1985, song.releaseYear)
        // Engine-probed duration preferred over the DIDL hint.
        assertEquals(250_432L, song.durationMs)
        assertEquals(0L, song.id)
        assertEquals(streamUri, song.uri)
    }

    @Test
    fun `per-field DIDL fallback when a stream tag is individually absent`() {
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(),
            source = sourceWith(StreamChartaTags(title = "Stream Title")),
            diagTrackUri = streamUri,
        )!!
        assertEquals("Stream Title", song.title)
        assertEquals("Didl Artist", song.artist)
        assertEquals("Didl Album", song.album)
        assertNull(song.releaseYear)
    }

    // ── 2. DIDL fallback ──

    @Test
    fun `DIDL fields populate when the stream carries no tags`() {
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(),
            source = sourceWith(tags = null),
            diagTrackUri = streamUri,
        )!!
        assertEquals("Didl Title", song.title)
        assertEquals("Didl Artist", song.artist)
        assertEquals("Didl Album", song.album)
        assertEquals("http://192.168.1.10:8200/art/42.jpg", song.albumArtUri)
    }

    @Test
    fun `DIDL fields populate before the session diag snapshot lands`() {
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(),
            source = null,
            diagTrackUri = null,
        )!!
        assertEquals("Didl Title", song.title)
        assertEquals("Didl Artist", song.artist)
        // DIDL duration hint used when no probed duration is coherent.
        assertEquals(251_000L, song.durationMs)
    }

    @Test
    fun `stale diag snapshot degrades to DIDL-only, never a prior stream's tags`() {
        // The WP-I1b analog: diag still anchored to the PREVIOUS track's uri —
        // its stream tags (and probed duration) must not render beside the new
        // track's identity.
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(),
            source = sourceWith(
                StreamChartaTags(title = "Previous Track Title", year = 1999)
            ),
            diagTrackUri = "http://192.168.1.10:8200/MediaItems/41.flac",
        )!!
        assertEquals("Didl Title", song.title)
        assertEquals("Didl Artist", song.artist)
        assertNull(song.releaseYear)
        assertEquals(251_000L, song.durationMs)
    }

    // ── 3. Nothing present — honest blanks, no fabrication ──

    @Test
    fun `nothing present yields blank fields so rows omit`() {
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(
                displayName = "42.flac",
                artist = null,
                album = null,
                albumArtUri = null,
                durationMs = null,
            ),
            source = null,
            diagTrackUri = null,
        )!!
        assertEquals("42.flac", song.title) // displayName always present on a request
        assertEquals("", song.artist)
        assertEquals("", song.album)
        assertNull(song.albumArtUri)
        assertNull(song.releaseYear)
        assertEquals(0L, song.durationMs)
        // Library-apparatus fields stay absent — their rows omit entirely.
        assertEquals("", song.fileName)
        assertEquals("", song.folderPath)
        assertNull(song.fileSize)
        assertNull(song.trackNumber)
        assertNull(song.discNumber)
    }

    // ── Discriminator pins ──

    @Test
    fun `library track (non-zero id) is not the network derivation's business`() {
        assertNull(
            deriveNetworkChartaSong(
                currentTrack = networkRequest().copy(id = 7L),
                source = sourceWith(StreamChartaTags(title = "Stream Title")),
                diagTrackUri = streamUri,
            )
        )
    }

    @Test
    fun `id 0L with a non-http uri is not a network track`() {
        // Ad-hoc local one-file playback also carries the default id 0L — the
        // http/https scheme is the second half of the discriminator.
        assertNull(
            deriveNetworkChartaSong(
                currentTrack = networkRequest().copy(uriString = "content://media/audio/7"),
                source = null,
                diagTrackUri = null,
            )
        )
    }

    @Test
    fun `null current track derives nothing`() {
        assertNull(deriveNetworkChartaSong(currentTrack = null, source = null, diagTrackUri = null))
    }

    // ── L28 — native-lane precedence flip (Rite of the Abiding Name, G3 Gate C Leg 5) ──

    private fun nativeScrobbleMetadata() = ScrobbleMetadata(
        artist = "Didl Artist",
        trackTitle = "Didl Title",
        album = "Didl Album",
        albumArtist = null,
        durationMs = 251_000L,
        trackNumber = null,
        nativeSongId = "catalog-1",
    )

    @Test
    fun `L28 native lane — directory truth wins over stream tags on divergence`() {
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest().copy(scrobbleMetadata = nativeScrobbleMetadata()),
            source = sourceWith(
                StreamChartaTags(title = "Stream Title", artist = "Stream Artist", album = "Stream Album", year = 1985),
            ),
            diagTrackUri = streamUri,
        )!!
        assertEquals("Didl Title", song.title)
        assertEquals("Didl Artist", song.artist)
        assertEquals("Didl Album", song.album)
    }

    @Test
    fun `L28 native lane — per-field stream-tag fallback when directory omits a field`() {
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(album = null).copy(scrobbleMetadata = nativeScrobbleMetadata().copy(album = null)),
            source = sourceWith(StreamChartaTags(album = "Stream Album")),
            diagTrackUri = streamUri,
        )!!
        assertEquals("Didl Title", song.title)
        assertEquals("Didl Artist", song.artist)
        assertEquals("Stream Album", song.album)
    }

    @Test
    fun `L28 DLNA lane unchanged — no scrobbleMetadata means stream tags still win (NT-I5)`() {
        // Byte-identical regression pin: the existing DLNA-shaped precedence
        // tests above already cover this; this test names the discriminator
        // explicitly so a future reader sees the two lanes side by side.
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest(),
            source = sourceWith(StreamChartaTags(title = "Stream Title")),
            diagTrackUri = streamUri,
        )!!
        assertEquals("Stream Title", song.title)
    }

    @Test
    fun `https scheme is admitted`() {
        val uri = "https://192.168.1.10:8443/MediaItems/42.flac"
        val song = deriveNetworkChartaSong(
            currentTrack = networkRequest().copy(uriString = uri),
            source = null,
            diagTrackUri = null,
        )!!
        assertEquals(uri, song.uri)
    }
}
