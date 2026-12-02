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

import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.ui.components.toTrackRowModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-logic pins for the network track row's art-model derivation.
 *
 * **Rite of the Mirrored Hand, Gate 2 update:** the bespoke private
 * `NetworkTrackRow` this test originally pinned against a hand-mirrored copy
 * of its art-model logic is RETIRED — the network track row now renders
 * through the shared [com.voxmachinaaudio.player.ui.components.TrackRow]
 * driven by [NetworkTrack.toTrackRowModel]. This test now calls the REAL
 * mapper directly (a path-level pin, not a hand-mirror that can silently
 * drift from the code it claims to describe) and asserts the same
 * long-standing invariant: [com.voxmachinaaudio.player.ui.components.TrackRowModel.albumArtUri]
 * is `track.albumArtUri` VERBATIM — the server-served URI, never transformed,
 * never fabricated (charter.A1: absent art is honest absence, rendered as the
 * VinylGroovePlaceholder, exactly as the local SongItem/TrackRow arm does).
 *
 * Pins:
 * - The mapped model's `albumArtUri` is `track.albumArtUri` VERBATIM.
 * - Null URI selects the placeholder branch (in [TrackRow][com.voxmachinaaudio.player.ui.components.TrackRow]);
 *   non-null selects the AsyncImage branch — mirrored here as a model-level predicate
 *   since Compose UI has no JVM test harness in this project (same strategy as
 *   [ContentDirectoryBrowseStateTest]).
 *
 * **Native Tongues G0 foundation cure, Architect P0 — mechanical rewrite:**
 * `track.didlItem.albumArtUri` → `track.albumArtUri` (lane-neutral field); the
 * DIDL-typed construction (`DIDLItem`/`DIDLResource`) replaced by the flat
 * [NetworkTrack] fields plus `advertised = Advertised.Didl(...)`. The values
 * under test are unchanged.
 */
class NetworkTrackRowArtLogicTest {

    private fun makeTrack(albumArtUri: String?): NetworkTrack = NetworkTrack(
        serverId = "server-1",
        id = "item-1",
        uri = "http://server/track.flac",
        title = "Track",
        artist = "Artist",
        album = "Album",
        albumArtUri = albumArtUri,
        durationMs = 240_000L,
        advertised = Advertised.Didl(
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
            allResourcesTranscoded = false,
        ),
    )

    /** The REAL mapper's art-model derivation: the server-served URI, verbatim. */
    private fun artModel(track: NetworkTrack): String? = track.toTrackRowModel(isPlaying = false).albumArtUri

    /** Mirrors the art-block branch predicate: null model → placeholder. */
    private fun rendersPlaceholder(track: NetworkTrack): Boolean = artModel(track) == null

    @Test
    fun `art model is the DIDL albumArtUri verbatim`() {
        val uri = "http://192.168.1.10:8200/AlbumArt/42-1.jpg"
        assertEquals(uri, artModel(makeTrack(albumArtUri = uri)))
    }

    @Test
    fun `null albumArtUri yields null model and the placeholder branch`() {
        val track = makeTrack(albumArtUri = null)
        assertNull(artModel(track))
        assertEquals(true, rendersPlaceholder(track))
    }

    @Test
    fun `non-null albumArtUri selects the image branch`() {
        val track = makeTrack(albumArtUri = "http://server/art.jpg")
        assertEquals(false, rendersPlaceholder(track))
    }
}
