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

import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Authored Hand — G1 unit tests on the pure companion helpers of
 * [PlaylistRepository] ([filterResolvedNotInSet] and [moveResolvedEntry]).
 *
 * JVM-only by design — the DataStore-bound suspend methods themselves require
 * Android Context and live under androidTest. This suite covers the algorithmic
 * core that the suspend methods delegate to, per the precedent established by
 * [PlaylistRepositoryRemoveSongSemanticsTest].
 *
 * Covers:
 * - `removeSongs` filter shape (songId-scoped, plural, set-based)
 * - `moveResolvedEntry` Ghost-preserving index translation, including the
 *   ghost-interleaved worked example from the Authored Hand campaign doc
 * - All defensive early-return paths (empty list, out-of-bounds, same-index
 *   no-op, songId-scope dedup across position duplicates)
 * - JSON deserialization via [PlaylistRepository.parseForTest] →
 *   [parsePlaylistsJsonStatic], including the WL-33 forward-compat harden
 *   (unknown entry types skipped, not file-destroying) — Sovereign Archive
 *   Crusade Campaign V Gate 1.
 */
class PlaylistRepositoryTest {

    private fun r(id: Long) = PlaylistEntry.Resolved(id)
    private fun g(path: String) = PlaylistEntry.Ghost(path, null, null)

    // ---- filterResolvedNotInSet ----

    @Test
    fun `filterResolvedNotInSet removes all matching resolved entries, songId-scoped`() {
        val entries = listOf(r(1), r(2), r(3), r(2), g("a"))
        val out = PlaylistRepository.filterResolvedNotInSet(entries, setOf(2L))
        assertEquals(listOf<PlaylistEntry>(r(1), r(3), g("a")), out)
    }

    @Test
    fun `filterResolvedNotInSet preserves all ghosts even when their path matches a numeric coincidence`() {
        val entries = listOf(g("1"), r(1), g("2"), r(2))
        val out = PlaylistRepository.filterResolvedNotInSet(entries, setOf(1L, 2L))
        // Both ghosts preserved; both Resolved gone.
        assertEquals(listOf<PlaylistEntry>(g("1"), g("2")), out)
    }

    @Test
    fun `filterResolvedNotInSet with empty songIds set is a pass-through identity`() {
        val entries = listOf(r(1), r(2), g("a"))
        val out = PlaylistRepository.filterResolvedNotInSet(entries, emptySet())
        assertEquals(entries, out)
    }

    @Test
    fun `filterResolvedNotInSet removes ALL position-duplicates of the same songId together`() {
        // Listener added songId 42 three times intentionally. removeSongs against
        // {42} removes ALL three — songId-scoped, not index-scoped doctrine.
        val entries = listOf(r(42), r(7), r(42), r(42), g("a"))
        val out = PlaylistRepository.filterResolvedNotInSet(entries, setOf(42L))
        assertEquals(listOf<PlaylistEntry>(r(7), g("a")), out)
    }

    @Test
    fun `filterResolvedNotInSet with empty entries list returns empty`() {
        val out = PlaylistRepository.filterResolvedNotInSet(emptyList(), setOf(1L, 2L))
        assertTrue(out.isEmpty())
    }

    @Test
    fun `filterResolvedNotInSet supports multi-songId batch removal`() {
        val entries = listOf(r(1), r(2), r(3), r(4), r(5))
        val out = PlaylistRepository.filterResolvedNotInSet(entries, setOf(1L, 3L, 5L))
        assertEquals(listOf<PlaylistEntry>(r(2), r(4)), out)
    }

    // ---- moveResolvedEntry ----

    @Test
    fun `moveResolvedEntry — Ghost-interleaved worked example from campaign doc`() {
        // entries = [G, R(a), G, R(b), R(c)]; move resolved 0 → 2 (R(a) to last)
        // expected: [G, R(b), G, R(c), R(a)]
        val entries = listOf(g("g1"), r(10), g("g2"), r(20), r(30))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 2)
        assertEquals(listOf<PlaylistEntry>(g("g1"), r(20), g("g2"), r(30), r(10)), out)
    }

    @Test
    fun `moveResolvedEntry — flat list (no ghosts), forward move`() {
        val entries = listOf(r(1), r(2), r(3), r(4))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 3)
        assertEquals(listOf<PlaylistEntry>(r(2), r(3), r(4), r(1)), out)
    }

    @Test
    fun `moveResolvedEntry — flat list, backward move`() {
        val entries = listOf(r(1), r(2), r(3), r(4))
        val out = PlaylistRepository.moveResolvedEntry(entries, 3, 0)
        assertEquals(listOf<PlaylistEntry>(r(4), r(1), r(2), r(3)), out)
    }

    @Test
    fun `moveResolvedEntry — same index is a no-op returning original reference`() {
        val entries = listOf(r(1), r(2), r(3))
        val out = PlaylistRepository.moveResolvedEntry(entries, 1, 1)
        // Reference equality matters for the write-skip optimization inside
        // PlaylistRepository.moveResolvedAtomic (post-arc hotfix 2026-05-27)
        // — the `if (newEntries !== existing.entries)` guard at the repo
        // edit-block site avoids unnecessary DataStore writes (and Flow
        // re-emissions) on no-op moves. The no-op MUST return the same
        // instance for that guard to skip the write.
        assertSame(entries, out)
    }

    @Test
    fun `moveResolvedEntry — fromResolvedIdx out of bounds returns original reference`() {
        val entries = listOf(r(1), r(2))
        val out = PlaylistRepository.moveResolvedEntry(entries, 5, 0)
        assertSame(entries, out)
    }

    @Test
    fun `moveResolvedEntry — toResolvedIdx out of bounds returns original reference`() {
        val entries = listOf(r(1), r(2))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 5)
        assertSame(entries, out)
    }

    @Test
    fun `moveResolvedEntry — entries containing only ghosts returns original reference`() {
        val entries = listOf<PlaylistEntry>(g("g1"), g("g2"))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 0)
        // No resolved entries → from=0 out of resolved-list bounds (empty list).
        assertSame(entries, out)
    }

    @Test
    fun `moveResolvedEntry — same-songId position duplicates move atomically by resolved-index`() {
        // Listener has Resolved(42) at resolved-index 0 and resolved-index 2.
        // Moving resolved-index 0 → 2 takes the first Resolved(42) (only) to position 2.
        val entries = listOf(r(42), r(7), r(42), g("a"))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 2)
        // Resolved view was [R(42), R(7), R(42)] → after move 0→2 becomes [R(7), R(42), R(42)].
        // Stamped back: [R(7), R(7-original-pos-was-1), R(42-was-2), G] — wait, let me re-walk.
        // resolvedOriginalIndices = [0, 1, 2] (entries 0, 1, 2 are Resolved; entry 3 is Ghost).
        // resolvedList = [R(42), R(7), R(42)].
        // remove at 0: moved=R(42); list=[R(7), R(42)]. Insert at 2: list=[R(7), R(42), R(42)].
        // Stamp back: result[0]=R(7), result[1]=R(42), result[2]=R(42), result[3]=G unchanged.
        assertEquals(listOf<PlaylistEntry>(r(7), r(42), r(42), g("a")), out)
    }

    @Test
    fun `moveResolvedEntry — ghost positions are preserved by original-index, not by resolved-index`() {
        // Layout: [R, G, R, G, R, R] — resolved-indices map to original indices 0, 2, 4, 5.
        // Move resolved 0 → 3 (last). Expected:
        //   resolved view [a, b, c, d] → [b, c, d, a]
        //   stamped back at original positions 0, 2, 4, 5 with ghosts at 1, 3 unchanged
        //   → [b, G, c, G, d, a]
        val entries = listOf(r(10), g("g1"), r(20), g("g2"), r(30), r(40))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 3)
        assertEquals(listOf<PlaylistEntry>(r(20), g("g1"), r(30), g("g2"), r(40), r(10)), out)
    }

    @Test
    fun `moveResolvedEntry — empty entries returns original reference`() {
        val entries = emptyList<PlaylistEntry>()
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 0)
        assertSame(entries, out)
    }

    @Test
    fun `moveResolvedEntry — single resolved entry, same-index no-op returns original reference`() {
        val entries = listOf<PlaylistEntry>(r(1))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 0)
        assertSame(entries, out)
    }

    @Test
    fun `moveResolvedEntry — adjacent swap`() {
        val entries = listOf(r(1), r(2), r(3))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 1)
        assertEquals(listOf<PlaylistEntry>(r(2), r(1), r(3)), out)
    }

    @Test
    fun `moveResolvedEntry — ghost-only intermediate positions, swap across ghost`() {
        val entries = listOf(r(1), g("g1"), r(2))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 1)
        assertEquals(listOf<PlaylistEntry>(r(2), g("g1"), r(1)), out)
    }

    @Test
    fun `moveResolvedEntry — preserves total list length and ghost count`() {
        val entries = listOf(r(1), g("g1"), r(2), g("g2"), r(3))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, 2)
        assertEquals(entries.size, out.size)
        assertEquals(entries.count { it is PlaylistEntry.Ghost }, out.count { it is PlaylistEntry.Ghost })
        assertEquals(entries.count { it is PlaylistEntry.Resolved }, out.count { it is PlaylistEntry.Resolved })
    }

    // ---- Negative bounds defensiveness ----

    @Test
    fun `moveResolvedEntry — negative fromResolvedIdx returns original reference`() {
        val entries = listOf(r(1), r(2))
        val out = PlaylistRepository.moveResolvedEntry(entries, -1, 0)
        assertSame(entries, out)
    }

    @Test
    fun `moveResolvedEntry — negative toResolvedIdx returns original reference`() {
        val entries = listOf(r(1), r(2))
        val out = PlaylistRepository.moveResolvedEntry(entries, 0, -1)
        assertSame(entries, out)
    }

    // ---- removeResolvedEntry (Rite of the Distinct Refrain G2) ----

    @Test
    fun `removeResolvedEntry — Ghost-interleaved worked example`() {
        val entries = listOf(g("g1"), r(10), g("g2"), r(20), r(30))
        // Remove resolved 1 (r(20)); Ghosts stay at their original positions.
        val out = PlaylistRepository.removeResolvedEntry(entries, 1, expectedSongId = 20)
        assertEquals(listOf<PlaylistEntry>(g("g1"), r(10), g("g2"), r(30)), out)
    }

    @Test
    fun `removeResolvedEntry — removes the specific occurrence of a duplicate, not all`() {
        val entries = listOf(r(42), r(7), r(42))
        // Remove resolved 2 (the SECOND 42) → first 42 and 7 remain.
        assertEquals(listOf<PlaylistEntry>(r(42), r(7)), PlaylistRepository.removeResolvedEntry(entries, 2, 42))
        // Remove resolved 0 (the FIRST 42) → 7 and second 42 remain — a different result,
        // proving the removal is position-scoped, not songId-scoped (contrast removeSong).
        assertEquals(listOf<PlaylistEntry>(r(7), r(42)), PlaylistRepository.removeResolvedEntry(entries, 0, 42))
    }

    @Test
    fun `removeResolvedEntry — identity guard, songId mismatch at the index is a no-op`() {
        val entries = listOf(r(42), r(7), r(42))
        // resolved index 1 is r(7); a stale index expecting songId 42 (from a concurrent
        // external write) must NOT delete r(7) — returns the original reference unchanged.
        assertSame(entries, PlaylistRepository.removeResolvedEntry(entries, 1, expectedSongId = 42))
    }

    @Test
    fun `removeResolvedEntry — out-of-bounds returns original reference`() {
        val entries = listOf(r(1), g("g1"), r(2))
        assertSame(entries, PlaylistRepository.removeResolvedEntry(entries, 5, 1))
        assertSame(entries, PlaylistRepository.removeResolvedEntry(entries, -1, 1))
    }

    @Test
    fun `removeResolvedEntry — ghost-only entries has no resolved index, returns original reference`() {
        val entries = listOf<PlaylistEntry>(g("g1"), g("g2"))
        assertSame(entries, PlaylistRepository.removeResolvedEntry(entries, 0, 1))
    }

    // ---- JSON deserialization (WL-33 / Sovereign Archive Crusade Campaign V Gate 1) ----
    //
    // Exercises the parsing layer via PlaylistRepository.parseForTest → the
    // package-internal parsePlaylistsJsonStatic — pure JVM, no Context/DataStore.
    // Primary fixture proves the defensive forward-compat harden: an unknown
    // entry type (e.g. the future "pending" variant from Campaign VIII) is
    // skipped with a log warning rather than causing a JSONException that would
    // silently destroy the entire playlist file via the outer catch block.

    /**
     * WL-33: A playlist JSON containing one valid `"resolved"` entry and one unknown
     * `"pending"` entry (future Campaign VIII variant) must:
     * 1. Return a non-empty playlist (not `emptyList()`).
     * 2. Contain only the resolved entry — the unknown entry is silently dropped.
     * 3. Not throw any exception.
     */
    @Test
    fun `unknown entry type is skipped and valid entries are preserved`() {
        val json = """
            [
              {
                "id": "playlist-uuid-1",
                "name": "My Network Playlist",
                "entries": [
                  { "type": "resolved", "id": 42 },
                  { "type": "pending", "networkOriginUri": "http://192.168.1.10/track.flac", "displayTitle": "Some Track" }
                ]
              }
            ]
        """.trimIndent()

        val playlists = PlaylistRepository.parseForTest(json)

        assertFalse("Result must not be empty — valid resolved entry should survive", playlists.isEmpty())
        assertEquals("Expected exactly one playlist", 1, playlists.size)

        val playlist = playlists[0]
        assertEquals("Playlist name should be preserved", "My Network Playlist", playlist.name)
        assertEquals(
            "Only the resolved entry should survive; unknown 'pending' entry dropped",
            1,
            playlist.entries.size,
        )

        val entry = playlist.entries[0]
        assertTrue(
            "Surviving entry should be Resolved but was ${entry::class.simpleName}",
            entry is PlaylistEntry.Resolved,
        )
        assertEquals(
            "Resolved entry songId must be 42",
            42L,
            (entry as PlaylistEntry.Resolved).songId,
        )
    }

    @Test
    fun `playlist with only resolved entries parses correctly`() {
        val json = """
            [
              {
                "id": "playlist-uuid-2",
                "name": "Local Tracks",
                "entries": [
                  { "type": "resolved", "id": 10 },
                  { "type": "resolved", "id": 20 },
                  { "type": "resolved", "id": 30 }
                ]
              }
            ]
        """.trimIndent()

        val playlists = PlaylistRepository.parseForTest(json)

        assertEquals(1, playlists.size)
        val playlist = playlists[0]
        assertEquals(3, playlist.entries.size)
        assertEquals(listOf(10L, 20L, 30L), playlist.songIds)
    }

    @Test
    fun `ghost entry parses with correct fields`() {
        val json = """
            [
              {
                "id": "playlist-uuid-3",
                "name": "With Ghost",
                "entries": [
                  { "type": "ghost", "path": "/storage/Music/old.flac", "title": "Old Track", "artist": "Some Artist" }
                ]
              }
            ]
        """.trimIndent()

        val playlists = PlaylistRepository.parseForTest(json)

        assertEquals(1, playlists.size)
        val entry = playlists[0].entries[0]
        assertTrue(entry is PlaylistEntry.Ghost)
        val ghost = entry as PlaylistEntry.Ghost
        assertEquals("/storage/Music/old.flac", ghost.originalPath)
        assertEquals("Old Track", ghost.displayTitle)
        assertEquals("Some Artist", ghost.displayArtist)
    }

    @Test
    fun `multiple unknown entry types are all skipped without destroying other entries`() {
        val json = """
            [
              {
                "id": "playlist-uuid-4",
                "name": "Mixed",
                "entries": [
                  { "type": "resolved", "id": 100 },
                  { "type": "pending", "networkOriginUri": "http://192.168.1.10/a.flac" },
                  { "type": "resolved", "id": 200 },
                  { "type": "future-type-unknown", "someField": "someValue" },
                  { "type": "ghost", "path": "/storage/deleted.flac" }
                ]
              }
            ]
        """.trimIndent()

        val playlists = PlaylistRepository.parseForTest(json)

        assertEquals(1, playlists.size)
        val entries = playlists[0].entries
        // 2 resolved + 1 ghost = 3; 2 unknown dropped
        assertEquals("Expected 3 entries (2 resolved + 1 ghost), got ${entries.size}", 3, entries.size)

        val resolvedIds = entries
            .filterIsInstance<PlaylistEntry.Resolved>()
            .map { it.songId }
        assertEquals(listOf(100L, 200L), resolvedIds)

        val ghostCount = entries.count { it is PlaylistEntry.Ghost }
        assertEquals(1, ghostCount)
    }

    @Test
    fun `old format with ids array parses correctly`() {
        val json = """
            [
              {
                "id": "playlist-uuid-5",
                "name": "Old Format",
                "ids": [1, 2, 3]
              }
            ]
        """.trimIndent()

        val playlists = PlaylistRepository.parseForTest(json)

        assertEquals(1, playlists.size)
        assertEquals(listOf(1L, 2L, 3L), playlists[0].songIds)
    }

    @Test
    fun `malformed JSON returns empty list without throwing`() {
        val json = "this is not valid JSON {{{"

        val playlists = PlaylistRepository.parseForTest(json)

        assertTrue("Malformed JSON must return emptyList()", playlists.isEmpty())
    }

    @Test
    fun `empty JSON array returns empty list`() {
        val playlists = PlaylistRepository.parseForTest("[]")
        assertTrue(playlists.isEmpty())
    }
}
