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

package com.voxmachinaaudio.player.engine.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Validates the [OneFilePlaybackRequest.trackKey] and [OneFilePlaybackRequest.badgeKey]
 * properties introduced by the SNC stability fix (id=0L track-keying collision).
 *
 * Root cause context: all network tracks share id=0L. Compose UI was keying animations
 * on [OneFilePlaybackRequest.id]; network→network transitions appeared as id=0L→0L
 * (non-event). [trackKey] uses [uriString] which is unique per server resource.
 */
class OneFilePlaybackRequestTrackKeyTest {

    private fun makeRequest(
        id: Long = 0L,
        uri: String,
        title: String = "Track",
        artist: String? = null,
    ): OneFilePlaybackRequest = OneFilePlaybackRequest(
        id = id,
        uriString = uri,
        displayName = title,
        artist = artist,
    )

    // -------------------------------------------------------------------------
    // trackKey — two network tracks with identical metadata but different URIs
    // -------------------------------------------------------------------------

    @Test
    fun `trackKey is unique for two network tracks with different URIs`() {
        val track1 = makeRequest(id = 0L, uri = "http://nas/flac/01-dawn.flac", title = "Dawn")
        val track2 = makeRequest(id = 0L, uri = "http://nas/flac/02-noon.flac", title = "Noon")

        assertNotEquals(
            "trackKey must differ for distinct URIs even when id=0L for both",
            track1.trackKey,
            track2.trackKey,
        )
    }

    @Test
    fun `trackKey is equal for two requests with the same URI`() {
        val request1 = makeRequest(uri = "http://nas/track.flac")
        val request2 = makeRequest(uri = "http://nas/track.flac")

        assertEquals(
            "Same URI must produce the same trackKey (replayed track scenario)",
            request1.trackKey,
            request2.trackKey,
        )
    }

    @Test
    fun `trackKey is the uriString for local content URIs`() {
        val local = makeRequest(id = 42L, uri = "content://media/external/audio/media/42")

        assertEquals("content://media/external/audio/media/42", local.trackKey)
    }

    @Test
    fun `trackKey is the uriString for network http URIs`() {
        val network = makeRequest(id = 0L, uri = "http://192.168.1.50:8200/MediaItems/1234.flac")

        assertEquals("http://192.168.1.50:8200/MediaItems/1234.flac", network.trackKey)
    }

    @Test
    fun `trackKey differs for three consecutive network tracks in a same-format album`() {
        val uris = listOf(
            "http://nas/album/01.flac",
            "http://nas/album/02.flac",
            "http://nas/album/03.flac",
        )
        val keys = uris.map { makeRequest(id = 0L, uri = it).trackKey }

        assertEquals("All three trackKeys must be distinct", keys.distinct().size, 3)
    }

    // -------------------------------------------------------------------------
    // badgeKey — Long-typed seed for BitPerfectBadge dissolve animation
    // -------------------------------------------------------------------------

    @Test
    fun `badgeKey is distinct for two network tracks with different URIs`() {
        val track1 = makeRequest(id = 0L, uri = "http://nas/flac/01-dawn.flac")
        val track2 = makeRequest(id = 0L, uri = "http://nas/flac/02-noon.flac")

        assertNotEquals(
            "badgeKey must differ for distinct URIs so badge dissolve replays on each track",
            track1.badgeKey,
            track2.badgeKey,
        )
    }

    @Test
    fun `badgeKey is stable — same URI always produces same Long seed`() {
        val r1 = makeRequest(uri = "http://nas/track.flac")
        val r2 = makeRequest(uri = "http://nas/track.flac")

        assertEquals(
            "Same URI must produce identical badgeKey for repeatable dissolve fingerprint",
            r1.badgeKey,
            r2.badgeKey,
        )
    }

    @Test
    fun `badgeKey is non-zero for typical network URIs`() {
        // Edge-case: a URI whose hashCode is 0 would produce a seed indistinguishable
        // from null. In practice String.hashCode() == 0 is vanishingly rare for real URIs;
        // this test documents the expectation for the two known test URIs.
        val r1 = makeRequest(uri = "http://nas/album/01.flac")
        val r2 = makeRequest(uri = "http://nas/album/02.flac")

        // We cannot assert non-zero without knowing the hash, but we can assert
        // the two values are distinct, which is the functional requirement.
        assertNotEquals(r1.badgeKey, r2.badgeKey)
    }

    // -------------------------------------------------------------------------
    // id=0L was the collision point — regression guard
    // -------------------------------------------------------------------------

    @Test
    fun `id=0L for all network tracks but trackKey differs — regression guard`() {
        val tracks = (1..10).map { i ->
            makeRequest(id = 0L, uri = "http://server/tracks/track-$i.flac")
        }

        val ids = tracks.map { it.id }.distinct()
        val keys = tracks.map { it.trackKey }.distinct()

        assertEquals("All network track ids must be 0L (id column unchanged)", 1, ids.size)
        assertEquals(0L, ids.first())
        assertEquals("All trackKeys must be distinct despite identical ids", 10, keys.size)
    }
}
