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

import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.m3u.M3uParser
import com.voxmachinaaudio.player.data.m3u.M3uScrollResolver
import com.voxmachinaaudio.player.data.m3u.M3uScrollWriter
import com.voxmachinaaudio.player.data.m3u.anchorRow
import com.voxmachinaaudio.player.data.m3u.playlistOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure pieces of the playlist detail screen's Ghost rows ([PlaylistGhostRows.kt]) — Rite of the Borne
 * Scroll, §5.5.6 (display fallback, S11), §5.5.7 (removal by position, S5) and §5.1 (an identity is never
 * displayed, S15). JVM-only: there is no Compose harness, so the row-building, the removal choice and the
 * path-line rule are pure functions and pinned here.
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`).
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §7 G2.
 */
class PlaylistGhostRowsTest {

    private fun ghost(path: String, title: String? = null, artist: String? = null) = PlaylistEntry.Ghost(path, title, artist)

    // ---- S5: the full-list index and the stored Ghost ----

    /**
     * TA1: Builds the Ghost rows of `[Resolved(1), G("/a"), Resolved(2, missing), G("/b"), G("/c")]` where song 1
     *   exists and song 2 does not; asserts each explicit row's `entryIndex` is its position in the FULL entry list
     *   (1, 3, 4 — not 0, 1, 2 in the ghost list), and the auto-detected row carries the song id and no index.
     * TA2: Swiping the second imported unavailable track removes THAT track — the row remembers where it sits in
     *   the whole playlist, between the playable songs, rather than where it sits among the unavailable ones — so
     *   no other row disappears.
     * TA3: Preserves §5.5.7 / S5 amended ("the index is the position in the full `playlist.entries`, not in the
     *   ghost list") and the Resolved-missing route (S5: auto-detected ghosts keep their song-removal path).
     */
    @Test
    fun `explicit ghost rows carry their position in the FULL entry list, auto rows carry the song id`() {
        val entries = listOf(
            PlaylistEntry.Resolved(1),
            ghost("/a"),
            PlaylistEntry.Resolved(2),
            ghost("/b"),
            ghost("/c"),
        )
        val rows = ghostDisplayInfos(entries) { it == 1L }

        assertEquals(4, rows.size)
        assertEquals(listOf(1, -1, 3, 4), rows.map { it.entryIndex })
        assertEquals(listOf(null, 2L, null, null), rows.map { it.resolvedSongId })
        assertEquals(listOf("/a", REMOVED_TRACK_PATH, "/b", "/c"), rows.map { it.originalPath })
        assertEquals(REMOVED_TRACK_TITLE, rows[1].displayTitle)
    }

    /**
     * TA1: Builds the row of a Ghost whose stored title and artist are both null, and checks `storedGhost` is the
     *   very stored instance with its null fields intact while the DISPLAYED title is the fallback; then feeds the
     *   row to `ghostRemovalOf`.
     * TA2: A null-titled unavailable track — the common product of an import — can be swiped away: the removal
     *   compares against the entry as stored, not as displayed, so it matches and the row goes instead of silently
     *   refusing and staying forever.
     * TA3: Preserves S5 amended ("`expected` is the STORED `PlaylistEntry.Ghost`, never rebuilt from
     *   `GhostDisplayInfo`, which substitutes the displayed title, so a null-title Ghost would never match").
     */
    @Test
    fun `the stored Ghost passes through raw, never rebuilt from the displayed title`() {
        val stored = ghost("", null, null)
        val row = ghostDisplayInfos(listOf(stored)) { true }.single()

        assertSame(stored, row.storedGhost)
        assertNull(row.storedGhost!!.displayTitle)
        assertEquals(UNKNOWN_TRACK_TITLE, row.displayTitle)
        val removal = ghostRemovalOf(row) as GhostRemoval.AtIndex
        assertSame(stored, removal.stored)
        assertEquals(0, removal.index)
        assertFalse("the expected Ghost must not equal one rebuilt from the display", removal.stored == ghost("", UNKNOWN_TRACK_TITLE, null))
    }

    /**
     * TA1: Chooses the removal for an auto-detected row, an explicit row, and a row with neither a song id nor a
     *   stored Ghost.
     * TA2: Swiping a track whose song left the library removes that song's entry; swiping an imported unavailable
     *   track removes that entry at its place; a row that cannot say what it is removes nothing.
     * TA3: Preserves §5.5.7 (the two removal routes; compare-and-remove never deletes a row it cannot address) —
     *   an unaddressable row is a no-op.
     */
    @Test
    fun `ghostRemovalOf picks by song id, by position, or nothing`() {
        val auto = GhostDisplayInfo("Removed from library", "Deleted track", null, resolvedSongId = 7L)
        val stored = ghost("/x", "T", "A")
        val explicit = GhostDisplayInfo("/x", "T", "A", entryIndex = 5, storedGhost = stored)
        val bare = GhostDisplayInfo("/x", "T", "A")

        assertEquals(GhostRemoval.BySongId(7L), ghostRemovalOf(auto))
        assertEquals(GhostRemoval.AtIndex(5, stored), ghostRemovalOf(explicit))
        assertEquals(GhostRemoval.None, ghostRemovalOf(bare))
        assertEquals(GhostRemoval.None, ghostRemovalOf(GhostDisplayInfo("/x", "T", null, entryIndex = 3)))
    }

    // ---- S11: the display fallback ----

    /**
     * TA1: Computes the displayed title of explicit Ghosts across a stored title, a null title with a path, a null
     *   title with an empty path, a null title with a trailing-slash path, a whitespace title, an exactly-empty
     *   title and a whitespace-only path name.
     * TA2: An imported unavailable track never shows as a blank row: it reads its title, else its file's name,
     *   else a neutral "Unknown track" — and never "Deleted track", which would wrongly say a song that may still
     *   play on this device is gone.
     * TA3: Preserves S11 amended (the fallback keys on a blank COMPUTED display via `isBlank`, covering null, ""
     *   and " ") and `charter.md` §VI.4 (a NOT_CARRIED Ghost is a song that may exist; do not mislabel it).
     */
    @Test
    fun `a blank computed display never renders blank and never says Deleted track`() {
        assertEquals("Stored", explicitGhostDisplayTitle(ghost("/m/x.flac", "Stored")))
        assertEquals("Song", explicitGhostDisplayTitle(ghost("/m/Song.flac")))
        assertEquals(UNKNOWN_TRACK_TITLE, explicitGhostDisplayTitle(ghost("")))
        assertEquals(UNKNOWN_TRACK_TITLE, explicitGhostDisplayTitle(ghost("/m/dir/")))
        assertEquals(UNKNOWN_TRACK_TITLE, explicitGhostDisplayTitle(ghost("/m/x.flac", " ")))
        assertEquals(UNKNOWN_TRACK_TITLE, explicitGhostDisplayTitle(ghost("/m/x.flac", "")))
        assertEquals(UNKNOWN_TRACK_TITLE, explicitGhostDisplayTitle(ghost(" ")))
        assertEquals("the wording ruled by the Regent (2026-10-28)", "Unknown track", UNKNOWN_TRACK_TITLE)
        assertFalse(UNKNOWN_TRACK_TITLE.contains("Deleted", ignoreCase = true))
        assertTrue("the auto-detected wording is a different, distinct constant", REMOVED_TRACK_TITLE != UNKNOWN_TRACK_TITLE)
    }

    /**
     * TA1: Builds rows for an empty-path Ghost with a null title and one with a whitespace-only title (the title
     *   is blank, not absent), beside an auto-detected removed song, and reads every displayed title.
     * TA2: Beside a genuinely deleted song, a nameless imported entry reads "Unknown track" — the two states are
     *   told apart on the list, not merged under one word.
     * TA3: Preserves S11 (the explicit-Ghost branch gets the fallback; the auto-detected branch keeps "Deleted
     *   track") and §5.5.6.
     */
    @Test
    fun `explicit nameless ghosts and auto-detected removals read differently in one list`() {
        val rows = ghostDisplayInfos(listOf(ghost(""), PlaylistEntry.Resolved(9), ghost("", " ", null))) { false }
        assertEquals(listOf(UNKNOWN_TRACK_TITLE, REMOVED_TRACK_TITLE, UNKNOWN_TRACK_TITLE), rows.map { it.displayTitle })
    }

    /**
     * TA1: Computes the displayed title of explicit Ghosts whose identity is NOT path-shaped (`saf:...`,
     *   `<volume>:<relPath>`, a MediaStore volume name, the `/storage/home` mapping), with a null title, a
     *   whitespace title and a real title; and of a path-shaped identity with a null title; and builds the
     *   row of an opaque Ghost through `ghostDisplayInfos`.
     * TA2: An imported track whose title was lost and whose only name is another device's opaque identity reads
     *   "Unknown track" - never the tail of a `saf:com.android...` string - while a real title still shows and a
     *   real file path still shows its file name.
     * TA3: Preserves §5.1 / S15 ("an opaque identity is never displayed" - the title as much as the path line;
     *   Scrutator P2-2) and S11 (the fallback in the explicit-Ghost branch).
     */
    @Test
    fun `an opaque identity is never displayed as a title`() {
        listOf(
            "saf:com.android.providers.media.documents:audio:1/Hidden Name.flac",
            "saf:authority:primary:Music/Album/Hidden Name.flac",
            "primary:Music/Album/Hidden Name.flac",
            "1234-5678:Music/Hidden Name.flac",
            "external_primary:Music/Hidden Name.flac",
            "/storage/home/Music/Hidden Name.flac",
        ).forEach { identity ->
            assertEquals("$identity null title", UNKNOWN_TRACK_TITLE, explicitGhostDisplayTitle(ghost(identity)))
            assertEquals("$identity blank title", UNKNOWN_TRACK_TITLE, explicitGhostDisplayTitle(ghost(identity, " ")))
            assertEquals("$identity real title", "Kept Title", explicitGhostDisplayTitle(ghost(identity, "Kept Title")))
        }
        assertEquals("Hidden Name", explicitGhostDisplayTitle(ghost("/storage/emulated/0/Music/Hidden Name.flac")))

        val row = ghostDisplayInfos(listOf(ghost("saf:authority:primary:Music/Hidden Name.flac"))) { true }.single()
        assertEquals(UNKNOWN_TRACK_TITLE, row.displayTitle)
        assertFalse(row.displayTitle.contains("Hidden"))
    }

    // ---- the row identity: lazy key and state key ----

    private fun rows(vararg entries: PlaylistEntry): List<GhostDisplayInfo> = ghostDisplayInfos(entries.toList()) { true }

    /**
     * TA1: Builds the identities of three DISTINCT Ghosts, then of the same list after the first is removed (the
     *   others' positions shift), and compares the lazy keys; builds three Ghosts with identical content and an
     *   auto-detected removed song listed twice, and checks every key in each list is unique; then builds the
     *   non-adjacent content-twin block `[T, X, T']` (two equal Ghosts around a distinct one), removes the first
     *   `T`, and compares the lazy keys before and after - the distinct `X` keeps its key, while `T'` takes the
     *   key the removed `T` held.
     * TA2: Removing one unavailable track leaves every other DISTINCT row's list item (and its slide-up
     *   animation) in place - only the removed row's item goes - and a list holding identical tracks (a typical
     *   import) never crashes on a duplicate key. (Identical tracks are told apart by occurrence, so removing the
     *   first of two identical ones renumbers the second - the `[T, X, T']` block, asserted as the declared limit.)
     * TA3: Preserves S5 (rows addressed by position, yet keyed by content) and the Distinct Refrain precedent that
     *   a duplicate occurrence needs its own carrier (`PlaylistItem.Track.rowKey` in `PlaylistDetailScreen.kt`).
     */
    @Test
    fun `lazy keys follow the row content, stay unique, and survive a neighbour removal`() {
        val a = ghost("/a.flac", "A")
        val b = ghost("/b.flac", "B")
        val c = ghost("/c.flac", "C")
        val before = ghostRowIdentities(rows(a, b, c)).map { it.lazyKey }
        val after = ghostRowIdentities(rows(b, c)).map { it.lazyKey }

        assertEquals(3, before.toSet().size)
        assertEquals("the survivors keep their keys", before.drop(1), after)

        val twins = ghostRowIdentities(rows(ghost(""), ghost(""), ghost(""))).map { it.lazyKey }
        assertEquals("identical Ghosts are told apart by occurrence", 3, twins.toSet().size)

        val autoTwice = ghostDisplayInfos(listOf(PlaylistEntry.Resolved(9), PlaylistEntry.Resolved(9), ghost(""))) { false }
        assertEquals(3, ghostRowIdentities(autoTwice).map { it.lazyKey }.toSet().size)

        // The declared limit: non-adjacent content-twins [T, X, T'] - removing T renumbers T' (T#1 -> T#0).
        val t = ghost("/t.flac", "T")
        val x = ghost("/x.flac", "X")
        val twinsBefore = ghostRowIdentities(rows(t, x, t)).map { it.lazyKey }
        val twinsAfter = ghostRowIdentities(rows(x, t)).map { it.lazyKey }
        assertEquals("the distinct row keeps its key", twinsBefore[1], twinsAfter[0])
        assertTrue("the twin's key shifts", twinsAfter[1] != twinsBefore[2])
        assertEquals("the survivor takes the removed twin's key", twinsBefore[0], twinsAfter[1])
    }

    /**
     * TA1: Builds two ghost lists of the SAME size that differ in their last entry only (one ghost replaced by
     *   another), takes every row's state key from each, and compares row by row - including row 0, whose own
     *   Ghost, position and list size are identical in both lists.
     * TA2: When the unavailable-track list changes without changing length (a rescan swaps one detected row for
     *   another), no row keeps the state it held - an open confirm dialog or a pending removal does not carry over
     *   onto a list it was not made against.
     * TA3: Pins the `listHash` component of `GhostRowStateKey` (G2 Veritas P1 cure: "any other edit changes
     *   listHash"); the removal case is pinned by the test above through `listSize`.
     */
    @Test
    fun `a same-size edit of the ghost list changes every row's state key`() {
        val first = ghostRowIdentities(rows(ghost("/a.flac", "A"), ghost("/b.flac", "B"))).map { it.stateKey }
        val second = ghostRowIdentities(rows(ghost("/a.flac", "A"), ghost("/c.flac", "C"))).map { it.stateKey }

        assertEquals(first.size, second.size)
        first.indices.forEach { i ->
            assertEquals("row $i keeps its Ghost and size", first[i].listSize, second[i].listSize)
            assertTrue("row $i state key must change", first[i] != second[i])
        }
        assertEquals("row 0 is the same Ghost in both", first[0].ghost, second[0].ghost)
    }

    /**
     * TA1: The counterexample, as data. Builds three Ghosts whose content is IDENTICAL (the empty-path, untitled
     *   Ghost every `REMOVED` entry becomes), takes the state key of each row, removes the first entry the way the
     *   repository does and rebuilds the rows, and compares every surviving row's state key with every key the
     *   list held before; repeats for three distinct Ghosts.
     * TA2: Three unavailable tracks, the first swiped and removed: the two that remain are both still visible and
     *   both can still be swiped. Neither inherits the removed row's collapsed (zero-height) state, because
     *   no surviving row carries a key the removed row held - even when the tracks are identical and one has
     *   moved into the removed row's place.
     * TA3: Preserves the G2 Veritas P1 (Logis P1-1, Juris P1-C: the ghost-row key was an ordinal and its state
     *   unkeyed) and S5.
     */
    @Test
    fun `after a removal no surviving row carries a state key the removed row held`() {
        listOf(
            listOf(ghost(""), ghost(""), ghost("")),
            listOf(ghost("/a.flac", "A"), ghost("/b.flac", "B"), ghost("/c.flac", "C")),
        ).forEach { entries ->
            val before = ghostRowIdentities(rows(*entries.toTypedArray())).map { it.stateKey }
            val afterEntries = PlaylistRepository.removeGhostAt(entries, 0, entries[0] as PlaylistEntry.Ghost)
            val after = ghostRowIdentities(rows(*afterEntries.toTypedArray())).map { it.stateKey }

            assertEquals(2, after.size)
            after.forEach { survivor ->
                assertFalse("$survivor must not equal the removed row's key", survivor == before[0])
                assertFalse("$survivor must not equal any pre-removal key", survivor in before)
            }
        }
    }

    // ---- S15: the path line ----

    /**
     * TA1: Asks `ghostPathLine` of real paths (rooted, drive-letter with backslashes, relative, the auto-detected
     *   stand-in) and of non-path identities (`saf:`, `<volume>:<relPath>`, MediaStore volume names, the
     *   `/storage/home` mapping, empty, blank).
     * TA2: The Unavailable Tracks dialog shows a track's real file path where there is one, and shows no path
     *   line — only the title — where the "path" is an opaque device-local identity, so the listener is never
     *   shown a `saf:com.android…` string.
     * TA3: Preserves §5.1 ("the identity is opaque and never displayed") and S15, with the path-shape rules the
     *   G1 layer already holds (`isRealRootedPath`, the resolver's drive-letter test).
     */
    @Test
    fun `an opaque identity shows no path line, a real path does`() {
        listOf(
            "/storage/emulated/0/Music/a.flac",
            "/storage/1234-5678/Albums/b.flac",
            "C:\\Music\\a.flac",
            "D:/Music/a.flac",
            "Music/Rock/a.flac",
            "../a.flac",
            "a.flac",
            REMOVED_TRACK_PATH,
        ).forEach { assertEquals(it, ghostPathLine(it)) }

        listOf(
            "saf:com.android.providers.media.documents:audio:1/a.flac",
            "saf:authority:primary:Music/Album/a.flac",
            "primary:Music/Album/a.flac",
            "external_primary:Music/a.flac",
            "1234-5678:Music/a.flac",
            "/storage/home/Music/a.flac",
            "/storage/home",
            "",
            "   ",
        ).forEach { assertNull("'$it' must show no path line", ghostPathLine(it)) }
    }

    /**
     * TA1: Writes a playlist holding a present song that is NOT nameable (an opaque SAF location), exports it
     *   through the real writer, parses the text, resolves it against an EMPTY library (as on another device), and
     *   asks `ghostPathLine` of the resulting Ghost's path.
     * TA2: Opening an exported playlist on a phone that does not hold the song, the unavailable track is listed by
     *   its title and carries no `saf:…` string — the identity the exporting device wrote stays out of sight.
     * TA3: Preserves §5.1 (opaque identity never displayed) across the real G1 chain — writer, parser, resolver —
     *   so the predicate agrees with what `M3uScrollWriter` actually writes for `THIS_DEVICE_ONLY`.
     */
    @Test
    fun `a THIS_DEVICE_ONLY identity written by the real writer imports as a Ghost whose path is not shown`() {
        val safRow = anchorRow(1, dir = "saf:com.example.documents:tree/Music", name = "x.flac", title = "Kept Title")
        val written = M3uScrollWriter.write(playlistOf("P", PlaylistEntry.Resolved(1)), mapOf(1L to safRow))
        assertEquals(1, written.counts.thisDeviceOnly)

        val parsed = M3uParser.parse(written.text)!!
        val resolution = M3uScrollResolver.resolve(emptyList(), null, parsed.entries)
        val imported = resolution.entries.single() as PlaylistEntry.Ghost

        assertTrue("the identity is a non-path string", imported.originalPath.startsWith("saf:"))
        assertNull(ghostPathLine(imported.originalPath))
        assertEquals("Kept Title", explicitGhostDisplayTitle(imported))
    }

    /**
     * TA1: Builds title-less Ghosts whose path is a foreign player's URL (`http://nas/a.mp3`,
     *   `file:///storage/emulated/0/Music/a.mp3`), asks `explicitGhostDisplayTitle` and `ghostPathLine` of each,
     *   and builds the display row.
     * TA2: A line a listener's own VLC or Kodi playlist carried as a URL, left unresolved here, is listed by its
     *   file name with the URL beneath it - not as "Unknown track" with nothing - because the URL is the
     *   listener's own, not an identity of the Engine's.
     * TA3: Preserves S15 / §5.1 scope (only the Engine's own opaque identities are withheld; none contains
     *   `://`) and S11 (the fallback is for a blank computed display only).
     */
    @Test
    fun `a foreign URL ghost with no title shows its file name and its path line`() {
        listOf("http://nas/a.mp3", "file:///storage/emulated/0/Music/a.mp3").forEach { url ->
            val g = ghost(url)
            assertEquals("$url title", "a", explicitGhostDisplayTitle(g))
            assertEquals("$url path line", url, ghostPathLine(url))
            val row = ghostDisplayInfos(listOf(g)) { true }.single()
            assertEquals("$url row title", "a", row.displayTitle)
            assertEquals("$url row path", url, row.originalPath)
        }
    }

    /**
     * TA1: The same chain for a present song whose location IS a real rooted path but is not nameable only
     *   because of a backslash in its name — asserts its identity, a real-looking path, still shows.
     * TA2: A path the exporting device could read plainly is still shown plainly; only the genuinely opaque
     *   identities are withheld.
     * TA3: Preserves §5.1 / S15 scope — the withholding is for opaque identities, not for every Ghost.
     */
    @Test
    fun `a real rooted path survives the round trip and is shown`() {
        val row = anchorRow(1, dir = "/storage/emulated/0/Music", name = "back\\slash.flac")
        val written = M3uScrollWriter.write(playlistOf("P", PlaylistEntry.Resolved(1)), mapOf(1L to row))
        val parsed = M3uParser.parse(written.text)!!
        val imported = M3uScrollResolver.resolve(emptyList(), null, parsed.entries).entries.single() as PlaylistEntry.Ghost

        assertEquals("/storage/emulated/0/Music/back\\slash.flac", imported.originalPath)
        assertEquals(imported.originalPath, ghostPathLine(imported.originalPath))
    }
}
