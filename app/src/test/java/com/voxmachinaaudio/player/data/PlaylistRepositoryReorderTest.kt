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

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The REAL [PlaylistRepository.reorderPlaylists]: the one DataStore `edit` that writes the order of the Playlists
 * tab's manual cards (Rite of the Arrayed Shelf, G2, §5.2). A real `PlaylistRepository(context)` over a Robolectric
 * `Context`, the idiom of [PlaylistRepositoryImportPlaylistTest] (whose KDoc gives the reason for the plain
 * `android.app.Application` and for emptying the process-wide "playlists" store before and after every test). The
 * stored text is read back raw, so "writes nothing" is judged on the bytes: each such test seeds text the
 * serializer would NOT reproduce (loose spacing, an entry type the parse drops), so any write shows.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PlaylistRepositoryReorderTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val key = stringPreferencesKey("manual_playlists")

    @Before
    fun setUp() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    @After
    fun tearDown() = runBlocking { context.playlistDataStore.edit { it.clear() }; Unit }

    private fun seed(json: String) = runBlocking { context.playlistDataStore.edit { it[key] = json }; Unit }

    /** The playlists store's raw JSON text, exactly as persisted; null when the key was never written. */
    private fun raw(): String? = runBlocking { context.playlistDataStore.data.first()[key] }

    private fun playlist(id: String, name: String, vararg songIds: Long) =
        Playlist(id, name, songIds.map { PlaylistEntry.Resolved(it) })

    /**
     * TA1: Seeds three playlists written by the serializer (two of them holding tracks and a ghost); calls
     *   `reorderPlaylists` with their ids reversed; compares the answer, the playlists read back and the raw text with
     *   the same three reversed.
     * TA2: Dragging a playlist card to a new place changes only where the cards stand: every playlist keeps its name
     *   and every track in it, and the tab shows the cards in the order the listener left them, now and after a restart.
     * TA3: Preserves Arrayed Shelf lock §5.2 (one `edit`: parse, permute, serialize) and I-AS-5 (manual: the write is no
     *   more lossy than every existing manual write, which shares this parse and serializer, and it changes the array
     *   order), with `Applied.order` the order the next read shows. Here every entry is of a kind the shared parse keeps,
     *   so the playlists must come back equal to what was seeded. Catches the mutation that answers an order other than
     *   the stored one, or that rebuilds a playlist (an entry lost, a name changed) while moving it.
     */
    @Test
    fun a_reorder_writes_only_the_array_order_and_answers_the_order_it_reads_back() = runBlocking {
        val repository = PlaylistRepository(context)
        val a = Playlist("a", "A", listOf(PlaylistEntry.Resolved(1), PlaylistEntry.Ghost("/old/x.flac", "X", "Y")))
        val b = playlist("b", "B", 2, 3)
        val c = playlist("c", "C")
        seed(PlaylistRepository.serializePlaylistsJson(listOf(a, b, c)))

        val result = repository.reorderPlaylists(listOf("c", "b", "a"))

        assertEquals(ShelfOrderResult.Applied(listOf("c", "b", "a")), result)
        assertEquals(listOf(c, b, a), repository.playlists.first())
        assertEquals(PlaylistRepository.serializePlaylistsJson(listOf(c, b, a)), raw())
        assertEquals((result as ShelfOrderResult.Applied).order, repository.playlists.first().map { it.id })
    }

    /**
     * TA1: Seeds a store whose text the serializer would not reproduce (loose spacing, and a playlist holding an entry of
     *   a type the parse drops); calls `reorderPlaylists` with the order it already holds, with one id, with ids the
     *   store lacks, and with an empty list; asserts Unchanged and the raw text identical after each.
     * TA2: A card dropped back where it started changes nothing on disk: the playlists are not rewritten, the tab does
     *   not flicker, and an entry a newer build kept in a playlist is not dropped by a drag that moved nothing.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("serialize only if the order changed"; "a permutation equal to the
     *   current order answers unchanged"), I-AS-2 and I-AS-5 (the write happens only when the order changed). Catches
     *   the mutation that serializes whatever it parsed: the loose spacing and the unknown entry would be rewritten.
     */
    @Test
    fun an_unchanged_order_writes_nothing() = runBlocking {
        val repository = PlaylistRepository(context)
        val loose = """[ {"id":"a","name":"A","entries":[{"type":"resolved","id":1},{"type":"pending","x":1}]} , {"id":"b","name":"B","entries":[]} ]"""
        seed(loose)

        assertEquals(ShelfOrderResult.Unchanged, repository.reorderPlaylists(listOf("a", "b")))
        assertEquals(ShelfOrderResult.Unchanged, repository.reorderPlaylists(listOf("b")))
        assertEquals(ShelfOrderResult.Unchanged, repository.reorderPlaylists(listOf("gone", "ghost")))
        assertEquals(ShelfOrderResult.Unchanged, repository.reorderPlaylists(emptyList()))
        assertEquals(loose, raw())
    }

    /**
     * TA1: Seeds three playlists with different tracks, [a, b, c]; calls `reorderPlaylists` with [b, c, a] (the first card
     *   dragged to the last place, the commonest drag; not its own inverse); compares the answer, the playlists read back
     *   and the raw stored order.
     * TA2: Dragging the top playlist card to the bottom leaves the other two in their order, moved up one place each, and
     *   the tab shows them so now and after a restart.
     * TA3: Preserves Arrayed Shelf lock §5.2 (the named ids are written, in that order, into the slots they occupy). Catches
     *   the mutation that applies the permutation's inverse (`current[it]` read through the wrong direction): every other
     *   manual case here is its own inverse, so only a three-cycle shows it, writing [c, a, b] for [b, c, a].
     */
    @Test
    fun the_first_card_dragged_to_the_last_place_is_a_three_cycle_written_in_the_right_direction() = runBlocking {
        val repository = PlaylistRepository(context)
        val a = playlist("a", "A", 1)
        val b = playlist("b", "B", 2)
        val c = playlist("c", "C", 3)
        seed(PlaylistRepository.serializePlaylistsJson(listOf(a, b, c)))

        val result = repository.reorderPlaylists(listOf("b", "c", "a"))

        assertEquals(ShelfOrderResult.Applied(listOf("b", "c", "a")), result)
        assertEquals(listOf(b, c, a), repository.playlists.first())
        assertEquals(listOf("b", "c", "a"), JSONArray(raw()!!).let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("id") } })
    }

    /**
     * TA1: Seeds text the parse cannot read (not JSON; an array whose one object lacks a name) and calls
     *   `reorderPlaylists` on each; asserts Unchanged and the raw text identical.
     * TA2: A playlists file the Engine cannot read is never wiped by a drag: what the file holds stays for the build
     *   that wrote it, and the listener is not told of a failure they did not cause.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("An unparseable store parses to an empty list, so the result is
     *   `Unchanged` with no write. That is the only thing standing between a corrupt store and a wipe") and I-AS-5
     *   ("An unparseable store is never written"). Catches the mutation that writes the permuted (empty) list back, which
     *   would replace the stored text with `[]`.
     */
    @Test
    fun an_unparseable_store_is_unchanged_and_is_not_written() = runBlocking {
        val repository = PlaylistRepository(context)
        for (bad in listOf("this is not json", """[{"id":"a"},{"id":"b","name":"B","entries":[]}]""")) {
            seed(bad)
            assertEquals(ShelfOrderResult.Unchanged, repository.reorderPlaylists(listOf("b", "a")))
            assertEquals(bad, raw())
        }
    }

    /**
     * TA1: Clears the playlists store as the granted-tree reconcile does (`edit { it.clear() }`), then calls
     *   `reorderPlaylists` with two ids; asserts Unchanged and that the store still holds no key at all.
     * TA2: After the library's folders are re-granted and the playlists are cleared, a stale drag from the old tab
     *   does not conjure a playlists file: the store stays empty and nothing is told.
     * TA3: Preserves Arrayed Shelf lock §5.2 / G2 test list ("an empty store after the granted-tree reconcile is
     *   `Unchanged` with no write") and I-AS-5. Catches the mutation that writes an empty array over a store that
     *   holds no key.
     */
    @Test
    fun a_store_emptied_by_the_reconcile_is_unchanged_and_stays_empty() = runBlocking {
        val repository = PlaylistRepository(context)
        context.playlistDataStore.edit { it.clear() }

        assertEquals(ShelfOrderResult.Unchanged, repository.reorderPlaylists(listOf("b", "a")))
        assertTrue(context.playlistDataStore.data.first().asMap().isEmpty())
    }

    /**
     * TA1: Creates "A", "C", "B" and "D" through the repository, in that order, so the two playlists the settled order
     *   will not name, C and D, stand one in the MIDDLE and one at the end; reorders with the two-card order the screen
     *   held, [B, A], and one id deleted underneath; compares the answer, the playlists read back and the stored order.
     * TA2: A playlist the card order did not name (one made or imported while the listener was mid-drag, or one the tab
     *   had not shown) is not lost, moved or shuffled by the drag settling: it keeps its place wherever it stands, and
     *   the cards the listener moved land where they put them around it.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("Every other slot keeps its element: ... a playlist created by a concurrent
     *   edit") and I-AS-1 / I-AS-5. Catches the mutation that rebuilds the list from the screen's ids alone (C and D would
     *   vanish) and the one that compacts the named ids to the front (C, standing in the middle, would be displaced to
     *   [B, A, C, D]; D, last and unnamed, could not show it alone).
     */
    @Test
    fun a_playlist_the_drag_did_not_name_keeps_its_slot() = runBlocking {
        val repository = PlaylistRepository(context)
        repository.createPlaylist("A")
        repository.createPlaylist("C")
        repository.createPlaylist("B")
        repository.createPlaylist("D")
        val (a, c, b, d) = repository.playlists.first()
        assertEquals(listOf("A", "C", "B", "D"), listOf(a, c, b, d).map { it.name })

        val result = repository.reorderPlaylists(listOf(b.id, "deleted-underneath", a.id))

        assertEquals(ShelfOrderResult.Applied(listOf(b.id, c.id, a.id, d.id)), result)
        assertEquals(listOf(b, c, a, d), repository.playlists.first())
        assertEquals(PlaylistRepository.serializePlaylistsJson(listOf(b, c, a, d)), raw())
    }

    /**
     * TA1: Holds the playlists DataStore's single writer with an edit that waits on a gate, starts `reorderPlaylists` behind
     *   it (so it is queued inside the store's write, waiting its turn; its transform has not started), cancels the caller's
     *   coroutine there, then opens the gate; asserts the call never returned a result (it raised the cancellation) and that
     *   the caller ended cancelled.
     * TA2: A listener who leaves the tab while the save is queued behind another write cancels the save and the Engine stops
     *   it, as it stops any work for a screen that is gone; the cancelled drag is not reported as a failure to save that nobody is left to read.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("An exception from the store is `Failed`", read with structured
     *   concurrency: cancellation is not an exception from the store). Catches the mutation that removes the
     *   `CancellationException` rethrow, so that the cancellation is swallowed into `Failed` and returned.
     */
    @Test
    fun a_cancellation_inside_the_write_propagates_and_is_not_answered_Failed() = runBlocking {
        val repository = PlaylistRepository(context)
        seed(PlaylistRepository.serializePlaylistsJson(listOf(playlist("a", "A"), playlist("b", "B"))))
        val gate = CompletableDeferred<Unit>()
        val holding = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) {
            context.playlistDataStore.updateData { prefs -> holding.complete(Unit); gate.await(); prefs }
        }
        try {
            withTimeout(5_000) { holding.await() }
            var returned: ShelfOrderResult? = null
            val caller = launch(start = CoroutineStart.UNDISPATCHED) { returned = repository.reorderPlaylists(listOf("b", "a")) }
            caller.cancel()
            caller.join()

            assertNull("a cancelled reorder must not return a result", returned)
            assertTrue(caller.isCancelled)
        } finally {
            gate.complete(Unit)
            holder.join()
        }
    }

    /**
     * TA1: Seeds a playlist in the old `ids` format with no id of its own between two new-format playlists; reorders the
     *   two named ones; reads the raw element and the playlists back and compares the legacy element's place, its
     *   tracks, and its id with the id the answer reports.
     * TA2: A playlist made by a very old build stays between the cards the listener swapped, with all its tracks; its
     *   card may be re-keyed once, since it receives its permanent identity the first time any playlist is saved.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("The legacy no-id manual element ... is not named in the edit, so it holds
     *   its slot, and the write persists the minted id") and I-AS-5 ("An id changes only as a legacy element's minted id
     *   is persisted, as any manual write already does"). Catches the mutation that moves or drops the legacy element,
     *   or that answers an id the write did not persist (the group's window could then never close).
     */
    @Test
    fun a_legacy_ids_element_holds_its_slot_and_gains_a_persisted_id() = runBlocking {
        val repository = PlaylistRepository(context)
        seed("""[{"id":"a","name":"A","entries":[]},{"name":"Old","ids":[5,6]},{"id":"b","name":"B","entries":[]}]""")

        val result = repository.reorderPlaylists(listOf("b", "a"))

        val stored = JSONArray(raw()!!)
        val legacy = stored.getJSONObject(1)
        val minted = legacy.getString("id")
        assertTrue(minted.isNotEmpty())
        assertNotEquals("a", minted)
        assertNotEquals("b", minted)
        assertEquals("Old", legacy.getString("name"))
        assertEquals(listOf(5L, 6L), (0 until legacy.getJSONArray("entries").length()).map { legacy.getJSONArray("entries").getJSONObject(it).getLong("id") })
        assertEquals(ShelfOrderResult.Applied(listOf("b", minted, "a")), result)
        assertEquals(listOf("b", minted, "a"), repository.playlists.first().map { it.id })
        assertEquals(listOf("B", "Old", "A"), repository.playlists.first().map { it.name })
    }

    /**
     * TA1: Seeds a value of the wrong type under the playlists key (an integer, which the store's string read cannot
     *   take) and calls `reorderPlaylists`; asserts Failed.
     * TA2: When the device cannot read or save the playlists the listener is told, in the one typed way every surface
     *   can show, and the cards are not left waiting on an order that was never kept.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("An exception from the store is `Failed`") and I-AS-3 (a failure closes the
     *   window and is said, never swallowed into `Unchanged`). Catches the mutation that lets the exception out, or that
     *   answers Unchanged or Applied for a store that threw.
     */
    @Test
    fun an_exception_from_the_store_is_Failed() = runBlocking {
        val repository = PlaylistRepository(context)
        context.playlistDataStore.edit { it[intPreferencesKey("manual_playlists")] = 7 }

        assertEquals(ShelfOrderResult.Failed, repository.reorderPlaylists(listOf("b", "a")))
    }
}
