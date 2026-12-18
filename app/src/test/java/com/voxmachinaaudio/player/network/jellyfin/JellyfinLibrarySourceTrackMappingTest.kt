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

package com.voxmachinaaudio.player.network.jellyfin

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.NetworkTrack
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * The tracks the Jellyfin source emits, against tracks written out by hand from what the server
 * sent: a library's repeated artist, album, album-artist and advertised-source values are shared
 * between its tracks, and sharing changes no track, so every emitted track equals the one built
 * without sharing, field by field.
 */
class JellyfinLibrarySourceTrackMappingTest {

    private lateinit var h: JellyfinSourceHarness
    private val fake get() = h.fake
    private lateinit var host: String

    @Before
    fun setUp() {
        h = JellyfinSourceHarness()
        host = fake.server.url("/").toString().removeSuffix("/")
    }

    @After
    fun tearDown() = h.stop()

    private val created = "2024-05-06T07:08:09Z"
    private val createdMs = Instant.parse(created).toEpochMilli()

    private val songs = listOf(
        Song(
            "t1", "Kyrie", album = "Litanies", artist = "Mechanicum", path = "/music/Mechanicum/Litanies/01 Kyrie.flac",
            disc = 1, track = 1, mbid = "mb-1", dateCreated = created, mediaSourceId = "ms1",
        ),
        Song(
            "t2", "Same Name", album = "Same Name", artist = "Same Name", albumArtist = null, container = "dsf",
            bitDepth = null, sampleRate = null, path = "D:\\\\Music\\\\d.dsf", disc = 2, track = 7,
        ),
        Song(
            "t3", "Gloria", album = "Litanies", artist = "Mechanicum", container = "wav", bitDepth = 24, sampleRate = 96000,
            path = "/music/Mechanicum/Litanies/02 Gloria.wav", disc = 1, track = 2, imageTag = "img", mediaSourceId = "ms3",
        ),
        Song(
            "t4", "Sanctus", album = "Compilation", artist = "Mechanicum", albumArtist = "Various", path = null,
            disc = null, track = null,
        ),
        Song("t5", "Agnus", album = "Litanies", artist = "Mechanicum", mbid = null, dateCreated = null),
    )

    private fun expected(song: Song, uri: String, fileName: String?, art: String? = null, mbid: String? = null, added: Long? = null) = NetworkTrack(
        serverId = h.serverId,
        id = song.id,
        uri = uri,
        title = song.title,
        artist = song.artist,
        album = song.album,
        albumArtUri = art,
        durationMs = 240_000L,
        advertised = Advertised.SourceFile(
            suffix = song.container, contentType = null, transcodedContentType = null, transcodedSuffix = null,
            bitDepth = song.bitDepth, samplingRate = song.sampleRate,
        ),
        mbid = mbid,
        albumArtist = song.albumArtist,
        dateAddedEpochMs = added,
        trackNumber = song.track,
        discNumber = song.disc,
        fileName = fileName,
    )

    @Test
    fun `every emitted track equals the track built by hand, play-time fields included`() = runBlocking<Unit> {
        fake.setSongs(songs)

        val results = h.collect(h.root(LibraryViewMode.TRACKS), pageSize = 2)

        val byId = results.tracks().associateBy { it.id }
        assertEquals(songs.map { it.id }.toSet(), byId.keys)
        val want = listOf(
            expected(songs[0], "$host/Audio/t1/stream?static=true&MediaSourceId=ms1", "01 Kyrie.flac", mbid = "mb-1", added = createdMs),
            expected(songs[1], "$host/Audio/t2/stream?static=true", "d.dsf"),
            expected(songs[2], "$host/Audio/t3/stream?static=true&MediaSourceId=ms3", "02 Gloria.wav", art = "$host/Items/t3/Images/Primary"),
            expected(songs[3], "$host/Audio/t4/stream?static=true", null),
            expected(songs[4], "$host/Audio/t5/stream?static=true", null),
        )
        for (track in want) assertEquals("${track.id} equals its unshared form", track, byId.getValue(track.id))
        // The fields a player reads, named one by one.
        val t2 = byId.getValue("t2")
        assertEquals(Advertised.SourceFile("dsf", null, null, null, null, null, null), t2.advertised)
        assertEquals(240_000L, t2.durationMs)
        assertEquals("Same Name", t2.artist)
        assertEquals("Same Name", t2.album)
        assertEquals(null, t2.albumArtist)
        val t3 = byId.getValue("t3")
        assertEquals(Advertised.SourceFile("wav", null, null, null, 24, 96000, null), t3.advertised)
        assertEquals("$host/Audio/t3/stream?static=true&MediaSourceId=ms3", t3.uri)
        assertEquals("Various", byId.getValue("t4").albumArtist)
        assertEquals("the artist is not folded into the album artist", "Mechanicum", byId.getValue("t4").artist)
    }

    @Test
    fun `equal artist, album, album-artist and advertised values are one shared instance across a sweep`() = runBlocking<Unit> {
        fake.setSongs(songs)

        val byId = h.collect(h.root(LibraryViewMode.TRACKS), pageSize = 2).tracks().associateBy { it.id }

        assertSame(byId.getValue("t1").album, byId.getValue("t3").album)
        assertSame(byId.getValue("t1").album, byId.getValue("t5").album)
        assertSame(byId.getValue("t1").artist, byId.getValue("t4").artist)
        assertSame(byId.getValue("t1").albumArtist, byId.getValue("t3").albumArtist)
        assertEquals("a different album is another value", "Compilation", byId.getValue("t4").album)
        assertNotSame(byId.getValue("t1").album, byId.getValue("t4").album)
        assertNotSame("a different advertised source is not merged", byId.getValue("t1").advertised, byId.getValue("t3").advertised)
        assertTrue(byId.getValue("t3").advertised != byId.getValue("t1").advertised)
    }

    @Test
    fun `the same tracks come out equal whether swept whole, by artist page, or by album`() = runBlocking<Unit> {
        fake.artists = listOf(JellyfinLibraryServer.Artist("a1", "Mechanicum"))
        fake.albums = listOf(JellyfinLibraryServer.Album("al1", "Litanies", listOf("a1")))
        val list = songs.map { it.copy(albumId = "al1", artistIds = listOf("a1"), albumArtistIds = listOf("a1")) }
        fake.setSongs(list)

        val whole = h.collect(h.root(LibraryViewMode.TRACKS), 2).tracks().associateBy { it.id }
        val artistId = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Mechanicum")
        val byArtist = h.collect(artistId, 2).tracks().associateBy { it.id }
        val albumId = h.rowId(h.root(LibraryViewMode.ALBUMS), "Litanies")
        val byAlbum = h.collect(albumId, 2).tracks().associateBy { it.id }

        assertEquals(whole, byArtist)
        assertEquals(whole, byAlbum)
    }
}
