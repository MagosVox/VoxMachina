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

package com.voxmachinaaudio.player.data.m3u.edge

import android.net.Uri
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.m3u.BoundedRead
import com.voxmachinaaudio.player.data.m3u.M3uLimits
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome
import com.voxmachinaaudio.player.data.m3u.anchorRow
import com.voxmachinaaudio.player.data.m3u.ghostEntry
import com.voxmachinaaudio.player.data.m3u.resolvedEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * The round-trip chain THROUGH [PlaylistTransfer] (G1): export over a fake port capturing the bytes,
 * those bytes through the bounded reader into import, the result compared entry by entry over one
 * fixture library. Exercises the filename seam, the UTF-8 byte encoding, the bounded read and the
 * `appendImported`-backed writer in one chain. Robolectric only for the port's framework `Uri`.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §7 G1 Tests "Round-trip chain", I1, I2, I6.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaylistTransferRoundTripTest {

    private val nfcDir = "/storage/emulated/0/Music/Caf\u00E9"
    private val nfdDir = "/storage/emulated/0/Music/Cafe\u0301"

    private val library: List<LoudnessAnchorScanRow> = listOf(
        // MediaStore-path row
        anchorRow(1, dir = "/storage/emulated/0/Music/Rock", name = "a.flac", title = "Alpha", artist = "Artist A"),
        // granted-folder row (negative synthetic id, SD volume)
        anchorRow(-5, dir = "/storage/1234-5678/Albums/Jazz", name = "b.flac", title = "Bravo", artist = "Artist B"),
        // opaque-SAF row
        anchorRow(3, dir = "saf:com.vendor.docs:root/Music", name = "c.flac", title = "Charlie", artist = "Artist C"),
        // blank-fileName row
        anchorRow(4, dir = "/storage/emulated/0/Music", name = "", title = "Blank", artist = "Bx"),
        // trailing-space and backslash fileNames (both THIS_DEVICE_ONLY)
        anchorRow(5, dir = "/storage/emulated/0/Music", name = "d.flac ", title = "Delta", artist = "Artist D"),
        anchorRow(6, dir = "/storage/emulated/0/Music", name = "e\\f.flac", title = "Echo", artist = "Artist E"),
        // a framing character in a title, on a nameable row, and on a /storage/home row
        anchorRow(7, dir = "/storage/emulated/0/Music", name = "g.flac", title = "Tab\tHere", artist = "Ar"),
        anchorRow(8, dir = "/storage/home/Docs", name = "h.flac", title = "Line\nBreak", artist = "Ar"),
        // NFC twin pair
        anchorRow(9, dir = nfcDir, name = "t.flac", title = "Twin1", artist = "T"),
        anchorRow(10, dir = nfdDir, name = "t.flac", title = "Twin2", artist = "T"),
        // NOT_CARRIED with a trailing-space title (I2/I5: returned exactly, nothing trimmed)
        anchorRow(11, dir = "/storage/emulated/0/Music", name = "", title = "Foo ", artist = "Bar"),
    )

    private val mixed = Playlist(
        id = "orig-mixed",
        name = "Mixed: A/B",
        entries = listOf(
            resolvedEntry(1), resolvedEntry(-5), resolvedEntry(3), resolvedEntry(4), resolvedEntry(5),
            resolvedEntry(6), resolvedEntry(7), resolvedEntry(8), resolvedEntry(9), resolvedEntry(10),
            resolvedEntry(999), // removed from the library
            ghostEntry("/old/q.flac", "Quux", "Quuz"),
            ghostEntry("/sdcard/Music/Rock/a.flac", "OldAlpha", null), // now names row 1: a heal
            ghostEntry("/old/n.flac"),
            ghostEntry("", "NoPath", null),
            ghostEntry("/gone/z.flac", "Zed\nTwo", "Zeta"),
            resolvedEntry(11), // NOT_CARRIED, title "Foo "
            ghostEntry("/old/lead.flac", " Lead", "   "), // edge-spaced title, whitespace-only artist
            ghostEntry("/old/frame.flac", "\u0001", null), // a title that is entirely framing characters
            resolvedEntry(1), resolvedEntry(1), // duplicates
        ),
    )
    private val empty = Playlist(id = "orig-empty", name = "Empty", entries = emptyList())
    // A stored name with edge spaces (the Engine's own creation UI trims, so only a legacy or hand-made
    // store holds one): the file carries it raw, the import reads it back TRIMMED.
    private val edgeName = "  Edge Name "
    private val trimmedEdgeName = "Edge Name"
    private val edged = Playlist(id = "orig-edge", name = edgeName, entries = listOf(resolvedEntry(1)))

    private val expectedMixed: List<PlaylistEntry> = listOf(
        resolvedEntry(1), resolvedEntry(-5), resolvedEntry(3),
        ghostEntry("", "Blank", "Bx"), // NOT_CARRIED
        resolvedEntry(5), resolvedEntry(6), resolvedEntry(7), resolvedEntry(8),
        ghostEntry("$nfcDir/t.flac", "Twin1", "T"), // NFC twins: both Ghosts with their paths
        ghostEntry("$nfdDir/t.flac", "Twin2", "T"),
        ghostEntry("", null, null), // a song that left the library
        ghostEntry("/old/q.flac", "Quux", "Quuz"),
        resolvedEntry(1), // the heal
        ghostEntry("/old/n.flac", null, null),
        ghostEntry("", "NoPath", null),
        ghostEntry("/gone/z.flac", "Zed Two", "Zeta"), // framing replacement applied
        ghostEntry("", "Foo ", "Bar"), // NOT_CARRIED: the trailing space survives
        ghostEntry("/old/lead.flac", " Lead", "   "), // nothing trimmed, the whitespace-only artist stays as it was
        ghostEntry("/old/frame.flac", " ", null), // framing replaced by a space, nothing trimmed
        resolvedEntry(1), resolvedEntry(1),
    )

    private class BytesSource(private val name: String, private val bytes: ByteArray) : PlaylistTransfer.ImportSource {
        override fun displayName(): String = name
        override fun mappedDirectory(): String? = null
        override fun readBounded(limit: Int): BoundedRead = M3uLimits.readBounded(ByteArrayInputStream(bytes), limit)
    }

    /**
     * TA1: Exports three playlists (one mixing every entry kind of the fixture library — including a
     *   NOT_CARRIED song titled "Foo ", a Ghost titled " Lead" with a whitespace-only artist and a Ghost
     *   whose title is one control character — one empty, one named with edge spaces) through
     *   [PlaylistTransfer.export] into a fake port, feeds the captured bytes through the bounded
     *   reader into [PlaylistTransfer.import] with an `appendImported`-backed writer that already
     *   holds the originals, and compares the imported entries and names one by one.
     * TA2: Exporting a playlist and importing it back on the same device gives a playlist of the same
     *   length and order: every track that can be named comes back as itself (including a file whose
     *   name ends in a space or holds a backslash), a track with no file name or one deleted from the
     *   library comes back as an honest missing entry, a file that reappeared heals, and the original
     *   playlists are untouched; a title or artist with edge spaces (or only spaces) comes back with the
     *   same spaces (only a control character, replaced by a space, differs); a playlist name with edge
     *   spaces comes back without them, as the Engine's own naming rule has it.
     * TA3: Preserves I1 (one record per stored entry, in order), I2 (same-device round trip, with the
     *   NFC-twin carve-out and framing replacement), I5 (the title and artist fields raw — nothing
     *   trimmed; an empty display field is not a state the store holds, so the fixture uses a
     *   whitespace-only artist), §5.1 v5 "`#PLAYLIST:` names follow the Engine's naming rule" (trimmed), I6 (import never modifies an
     *   existing playlist) and I8/I3 at the port seam.
     */
    @Test
    fun `export then import through the transfer returns the playlist entry by entry`() = runBlocking {
        val port = FakeScrollDocumentPort()
        val transfer = PlaylistTransfer { library }
        val parent = Uri.parse("content://fake/document/folder")

        val exported = transfer.export(port, port::listChildren, parent, "Playlists", listOf(mixed, empty, edged), "audio/x-mpegurl")
            as ExportOutcome.Completed
        val written = exported.results.map { it as ExportResult.Written }
        assertEquals(listOf("Mixed_ A_B.m3u8", "Empty.m3u8", "Edge Name.m3u8"), written.map { it.fileName })
        assertEquals(mixed.entries.size, with(written[0].counts) { tracks + unavailable })

        var store: List<Playlist> = listOf(mixed, empty, edged)
        val writer: suspend (String, List<PlaylistEntry>) -> Playlist = { name, entries ->
            val (updated, created) = PlaylistRepository.appendImported(store, name, entries)
            store = updated
            created
        }
        val sources = port.written.map { BytesSource(it.name, it.bytes) }
        val imported = transfer.import(sources, writer).map { it as ImportOutcome.Created }

        // The names come from `#PLAYLIST:` (not the sanitized file name), de-duplicated against the originals.
        // (The edge-spaced name is read back trimmed — the Engine's naming rule — so it is no longer the
        // stored original's exact name and takes no " (2)".)
        assertEquals(listOf("Mixed: A/B (2)", "Empty (2)", trimmedEdgeName), imported.map { it.playlistName })
        assertEquals(store.takeLast(3).map { it.id }, imported.map { it.playlistId })
        assertNotEquals(mixed.id, imported[0].playlistId)

        val importedMixed = store.single { it.id == imported[0].playlistId }
        assertEquals(expectedMixed.size, importedMixed.entries.size)
        expectedMixed.forEachIndexed { i, expected ->
            assertEquals("entry $i", expected, importedMixed.entries[i])
        }
        assertEquals(1, imported[0].counts.healed)
        assertEquals(10, imported[0].counts.resolved)
        assertEquals(11, imported[0].counts.ghosts)

        // The empty playlist comes back as an empty playlist.
        assertEquals(emptyList<PlaylistEntry>(), store.single { it.id == imported[1].playlistId }.entries)
        // I6: the originals are exactly as they were.
        assertEquals(mixed, store[0])
        assertEquals(empty, store[1])
        assertEquals(edged, store[2])
        // The edge-spaced playlist's one track came back as itself.
        assertEquals(listOf(resolvedEntry(1)), store.single { it.id == imported[2].playlistId }.entries)
    }

    /**
     * TA1: Reads the exported bytes of the fixture playlist and checks they hold a path line only for
     *   nameable songs, decode as strict UTF-8, begin without a BOM and use `\n` only.
     * TA2: The file another player opens lists real paths only for tracks that can truly be found by
     *   path, in plain UTF-8 text with ordinary line endings.
     * TA3: Preserves I4 (a path line is written only for a nameable song), §5.1 (UTF-8, `\n`, no BOM)
     *   and I5 at the byte seam.
     */
    @Test
    fun `the exported bytes are BOM-free UTF-8 with path lines only for nameable songs`() = runBlocking {
        val port = FakeScrollDocumentPort()
        PlaylistTransfer { library }.export(port, port::listChildren, Uri.parse("content://fake/document/folder"), null, listOf(mixed), "m")
        val bytes = port.written.single().bytes
        assertTrue(bytes.size >= 3 && !(bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte()))
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        assertTrue(!text.contains('\r'))
        val pathLines = text.lines().filter { it.startsWith("/") }
        assertEquals(
            listOf(
                "/storage/emulated/0/Music/Rock/a.flac",
                "/storage/1234-5678/Albums/Jazz/b.flac",
                "/storage/emulated/0/Music/g.flac",
                "$nfcDir/t.flac",
                "$nfdDir/t.flac",
                "/storage/emulated/0/Music/Rock/a.flac",
                "/storage/emulated/0/Music/Rock/a.flac",
            ),
            pathLines,
        )
    }
}
