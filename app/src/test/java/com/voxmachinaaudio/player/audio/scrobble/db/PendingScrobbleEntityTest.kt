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

package com.voxmachinaaudio.player.audio.scrobble.db

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for [PendingScrobbleEntity.fromMetadata].
 *
 * Room DAO operations require Android instrumented tests; the JVM-testable surface
 * is the factory function and entity field structure.
 *
 * Rite of Attestation — Gate A.3.
 */
class PendingScrobbleEntityTest {

    private fun testMeta(
        artist: String = "Blind Guardian",
        trackTitle: String = "Mirror Mirror",
        album: String? = "Somewhere Far Beyond",
        albumArtist: String? = "Blind Guardian",
        durationMs: Long = 312_000L,
        trackNumber: Int? = 4,
        mbid: String? = "test-mbid-001",
        nativeSongId: String? = null,
    ): ScrobbleMetadata = ScrobbleMetadata(
        artist = artist,
        trackTitle = trackTitle,
        album = album,
        albumArtist = albumArtist,
        durationMs = durationMs,
        trackNumber = trackNumber,
        mbid = mbid,
        nativeSongId = nativeSongId,
    )

    @Test
    fun `fromMetadata maps all ScrobbleMetadata fields correctly`() {
        val meta = testMeta()
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = meta,
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )

        assertEquals("lastfm", entity.serviceId)
        assertEquals("Blind Guardian", entity.artist)
        assertEquals("Mirror Mirror", entity.trackTitle)
        assertEquals("Somewhere Far Beyond", entity.album)
        assertEquals("Blind Guardian", entity.albumArtist)
        assertEquals(312_000L, entity.durationMs)
        assertEquals(4, entity.trackNumber)
        assertEquals("test-mbid-001", entity.mbid)
        assertEquals(1_700_000_000_000L, entity.timestampMs)
    }

    @Test
    fun `fromMetadata id defaults to 0`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(),
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )
        assertEquals(0L, entity.id)
    }

    @Test
    fun `fromMetadata retryCount defaults to 0`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(),
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )
        assertEquals(0, entity.retryCount)
    }

    @Test
    fun `fromMetadata serviceId is set correctly`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(),
            serviceId = "listenbrainz",
            timestampMs = 1_700_000_000_000L,
        )
        assertEquals("listenbrainz", entity.serviceId)
    }

    @Test
    fun `fromMetadata timestampMs is set correctly`() {
        val ts = 1_712_345_678_901L
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(),
            serviceId = "lastfm",
            timestampMs = ts,
        )
        assertEquals(ts, entity.timestampMs)
    }

    @Test
    fun `fromMetadata with null album produces null album`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(album = null),
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )
        assertNull(entity.album)
    }

    @Test
    fun `fromMetadata with null albumArtist produces null albumArtist`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(albumArtist = null),
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )
        assertNull(entity.albumArtist)
    }

    @Test
    fun `fromMetadata with null mbid produces null mbid`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(mbid = null),
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )
        assertNull(entity.mbid)
    }

    // -------------------------------------------------------------------
    // nativeSongId (Rite of the First Tongue Gate A, R-G1-6)
    // -------------------------------------------------------------------

    @Test
    fun `fromMetadata with null nativeSongId produces null nativeSongId`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(nativeSongId = null),
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )
        assertNull(entity.nativeSongId)
    }

    @Test
    fun `fromMetadata carries a native-lane nativeSongId through unchanged`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(nativeSongId = "catalog-song-42"),
            serviceId = "subsonic:server-1",
            timestampMs = 1_700_000_000_000L,
        )
        assertEquals("catalog-song-42", entity.nativeSongId)
    }

    @Test
    fun `fromMetadata deadLetteredAtMs defaults to null`() {
        val entity = PendingScrobbleEntity.fromMetadata(
            meta = testMeta(),
            serviceId = "lastfm",
            timestampMs = 1_700_000_000_000L,
        )
        assertNull(entity.deadLetteredAtMs)
    }
}
