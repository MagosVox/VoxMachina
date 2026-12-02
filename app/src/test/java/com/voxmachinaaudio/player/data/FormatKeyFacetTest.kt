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

package com.voxmachinaaudio.player.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.util.formatLabel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Format facet over library rows mapped by `toSong()`: the count
 * (`FacetQueryHelper.computeCounts`), its cross-facet match (`applyFilterExcept`) and the
 * Tracks-list match ([MusicRepository.applyFilter]) all read [Song.formatKey], so a row with a
 * stored ALAC, FLAC or WMA Lossless codec is counted and matched under that codec's key, and an
 * AAC row in the same container stays under `audio/mp4`.
 *
 * Rite of the True Name.
 */
class FormatKeyFacetTest {

    private val repo: MusicRepository by lazy {
        val f = createTempFile("format_key_facet_test", ".preferences_pb").also { it.deleteOnExit() }
        MusicRepository(
            LibrarySyncManager(
                ctx = null,
                songDao = NoopSongDao(),
                upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
            ),
        )
    }

    private fun entity(id: Long, mime: String, codec: String?, sampleRate: Int) = SongEntity(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = "/music",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = sampleRate,
        mimeType = mime,
        codec = codec,
    )

    private fun listRow(id: Long, mime: String, codec: String?, sampleRate: Int) = SongListRow(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        canonicalLocation = "/music",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = sampleRate,
        dateModified = 0L,
        mimeType = mime,
        trackNumber = null,
        discNumber = null,
        albumArtist = null,
        lastEnrichedDateModified = null,
        mbid = null,
        fileName = "t$id",
        fileSize = null,
        releaseYear = null,
        compressionType = null,
        containerFormat = null,
        codec = codec,
    )

    private val alac = entity(1L, "audio/mp4", "alac", 44_100).toSong()
    private val aac = listRow(2L, "audio/mp4", "aac", 48_000).toSong()
    private val wmaLossless = entity(3L, "audio/x-ms-wma", "wmalossless", 88_200).toSong()
    private val oggFlac = listRow(4L, "audio/ogg", "flac", 96_000).toSong()
    private val nativeFlac = entity(5L, "audio/flac", null, 96_000).toSong()
    private val songs = listOf(alac, aac, wmaLossless, oggFlac, nativeFlac)

    @Test
    fun `rows are counted under their codec key and labelled by it`() = runTest {
        val counts = FacetQueryHelper(flowOf(songs), flowOf(FilterState())).counts.first()
        assertEquals(
            mapOf(
                "audio/alac" to 1,
                "audio/mp4" to 1,
                "audio/x-ms-wma-lossless" to 1,
                "audio/flac" to 2,
            ),
            counts.formats,
        )
        assertEquals(
            listOf("ALAC", "FLAC", "AAC", "WMA Lossless"),
            counts.formats.keys.sorted().map { formatLabel(it) },
        )
    }

    @Test
    fun `applyFilter matches a row by its codec key, not its container`() {
        assertEquals(listOf(alac), repo.applyFilter(songs, FilterState(formats = setOf("audio/alac"))))
        assertEquals(listOf(aac), repo.applyFilter(songs, FilterState(formats = setOf("audio/mp4"))))
        assertEquals(listOf(oggFlac, nativeFlac), repo.applyFilter(songs, FilterState(formats = setOf("audio/flac"))))
        assertEquals(listOf(wmaLossless), repo.applyFilter(songs, FilterState(formats = setOf("audio/x-ms-wma-lossless"))))
        assertEquals(emptyList<Song>(), repo.applyFilter(songs, FilterState(formats = setOf("audio/ogg", "audio/x-ms-wma"))))
    }

    @Test
    fun `cross-facet counts under a Format selection keep the rows that key under it`() = runTest {
        val alacOnly = FacetQueryHelper(flowOf(songs), flowOf(FilterState(formats = setOf("audio/alac")))).counts.first()
        assertEquals(mapOf(44_100 to 1), alacOnly.sampleRates)
        val mp4Only = FacetQueryHelper(flowOf(songs), flowOf(FilterState(formats = setOf("audio/mp4")))).counts.first()
        assertEquals(mapOf(48_000 to 1), mp4Only.sampleRates)
    }
}
