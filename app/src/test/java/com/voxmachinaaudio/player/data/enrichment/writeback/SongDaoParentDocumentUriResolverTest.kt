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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import com.voxmachinaaudio.player.data.NoopSongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [SongDaoParentDocumentUriResolver] — the production
 * `parentDocumentUriFor: suspend (Long) -> Uri?` seam
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept] /
 * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator] /
 * `FieldRevertOrchestrator` all take unsupplied.
 *
 * The pure derivation logic ([com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.parentDocumentUriStringOf])
 * is exhaustively covered by `SafTreeUriParsingTest`; this file covers only
 * this class's OWN composition — songId lookup, null-propagation, and the
 * final `Uri.parse` wrap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoParentDocumentUriResolverTest {

    private fun songEntityStub(
        id: Long,
        uri: String,
        treeAuthority: String? = null,
        parentDocId: String? = null,
    ): SongEntity = SongEntity(
        id = id,
        title = "Track",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 180_000L,
        uri = uri,
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "saf:com.android.externalstorage.documents:primary:Music",
        treeAuthority = treeAuthority,
        parentDocId = parentDocId,
        dateAdded = 1L,
        bitDepth = null,
        sampleRate = null,
        fileName = "Track.flac",
        sourceType = SongEntity.SOURCE_FILESYSTEM,
    )

    private class FakeSongDao(private val rows: Map<Long, SongEntity>) : NoopSongDao() {
        override suspend fun findSongById(id: Long): SongEntity? = rows[id]
    }

    @Test
    fun `resolve derives the parent document URI for a known songId`() = runTest {
        val childUri = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FArtist%2FAlbum%2FTrack.flac"
        val dao = FakeSongDao(mapOf(10L to songEntityStub(10L, childUri)))
        val resolver = SongDaoParentDocumentUriResolver(dao)

        val result = resolver.resolve(10L)

        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FArtist%2FAlbum",
            result.toString(),
        )
    }

    @Test
    fun `resolve returns null when no SongEntity exists for the songId`() = runTest {
        val dao = FakeSongDao(emptyMap())
        val resolver = SongDaoParentDocumentUriResolver(dao)

        assertNull(resolver.resolve(999L))
    }

    @Test
    fun `resolve returns null when the stored uri has no parent to derive`() = runTest {
        // Already at the bare tree root — no parent above it.
        val rootUri = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3A"
        val dao = FakeSongDao(mapOf(20L to songEntityStub(20L, rootUri)))
        val resolver = SongDaoParentDocumentUriResolver(dao)

        assertNull(resolver.resolve(20L))
    }

    @Test
    fun `resolve returns null for a malformed stored uri`() = runTest {
        val dao = FakeSongDao(mapOf(30L to songEntityStub(30L, "not-a-saf-uri")))
        val resolver = SongDaoParentDocumentUriResolver(dao)

        assertNull(resolver.resolve(30L))
    }

    // =========================================================================
    // Rite of the Reachable File — Gate 3: coordinate-fallback leg
    // (MediaStore-origin rows: non-document-shaped `uri`, but
    // `(treeAuthority, parentDocId)` coordinates populated at scan time by G2)
    // =========================================================================

    @Test
    fun `resolve derives the parent via coordinates when uri is not document-shaped`() = runTest {
        val msUri = "content://media/external/audio/media/42"
        val dao = FakeSongDao(
            mapOf(
                40L to songEntityStub(
                    40L,
                    msUri,
                    treeAuthority = "com.android.externalstorage.documents",
                    parentDocId = "primary:Music/Artist",
                ),
            ),
        )
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A")
        val resolver = SongDaoParentDocumentUriResolver(dao) { authority, parentDocId ->
            assertEquals("com.android.externalstorage.documents", authority)
            assertEquals("primary:Music/Artist", parentDocId)
            treeUri
        }

        val result = resolver.resolve(40L)

        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FArtist",
            result.toString(),
        )
    }

    @Test
    fun `resolve returns null when uri is not document-shaped and coordinates are absent`() = runTest {
        val msUri = "content://media/external/audio/media/43"
        val dao = FakeSongDao(mapOf(41L to songEntityStub(41L, msUri)))
        val resolver = SongDaoParentDocumentUriResolver(dao) { _, _ -> Uri.parse("content://should-not-be-called") }

        assertNull(resolver.resolve(41L))
    }

    @Test
    fun `resolve returns null when coordinates present but resolveTreeUri finds no covering grant`() = runTest {
        val msUri = "content://media/external/audio/media/44"
        val dao = FakeSongDao(
            mapOf(
                42L to songEntityStub(
                    42L,
                    msUri,
                    treeAuthority = "com.android.externalstorage.documents",
                    parentDocId = "primary:Music",
                ),
            ),
        )
        val resolver = SongDaoParentDocumentUriResolver(dao) { _, _ -> null }

        assertNull(resolver.resolve(42L))
    }

    @Test
    fun `resolve prefers the uri-based derivation over coordinates when both are available`() = runTest {
        // SAF-origin row: uri is already document-shaped AND (per
        // discoverSingleDocument) coordinates are also populated. Leg 1 must win —
        // INV-RF-6 byte-identical SAF-row behavior; resolveTreeUri must not even
        // be invoked.
        val childUri = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FArtist%2FAlbum%2FTrack.flac"
        val dao = FakeSongDao(
            mapOf(
                50L to songEntityStub(
                    50L,
                    childUri,
                    treeAuthority = "com.android.externalstorage.documents",
                    parentDocId = "primary:Music/Artist/Album",
                ),
            ),
        )
        var resolveTreeUriInvoked = false
        val resolver = SongDaoParentDocumentUriResolver(dao) { _, _ ->
            resolveTreeUriInvoked = true
            null
        }

        val result = resolver.resolve(50L)

        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FArtist%2FAlbum",
            result.toString(),
        )
        assertEquals(false, resolveTreeUriInvoked)
    }
}
