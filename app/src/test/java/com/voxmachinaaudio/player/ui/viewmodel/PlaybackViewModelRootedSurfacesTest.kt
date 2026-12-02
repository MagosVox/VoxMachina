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

package com.voxmachinaaudio.player.ui.viewmodel

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.RootedScrollOrder
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import com.voxmachinaaudio.player.data.rooted.RootedScrollViews
import com.voxmachinaaudio.player.data.rooted.RootedScrollStore
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.UUID

/**
 * The two things the folder-playlist SURFACES read from [PlaybackViewModel] beyond G1's member lists (Rite of the
 * Rooted Scroll, G2): [PlaybackViewModel.rootedScrollsUnreadable] (a rule store that cannot be read is told apart
 * from a slow one) and each view's `unavailable` (the per-member marker of a track on a drive that is not
 * present, carried by [PlaybackViewModel.rootedScrolls] since the close wave), driving the REAL view model over the
 * REAL [RootedScrollStore] and the REAL
 * [PlaybackViewModel.startLibraryCollector]. Each wait is on a flow value with a safety timeout, never on a clock.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelRootedSurfacesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dataScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val key = stringPreferencesKey("rooted_scrolls")
    private val viewModels = mutableListOf<PlaybackViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        viewModels.forEach { it.cancelScopeChildrenForTest() }
        dataScope.cancel()
        Dispatchers.resetMain()
    }

    private fun newVm(): PlaybackViewModel = PlaybackViewModel().also { viewModels += it }

    private fun newDataStore(): DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath(
        corruptionHandler = null,
        migrations = emptyList(),
        scope = dataScope,
        produceFile = { tmp.newFile("vm_surfaces_${UUID.randomUUID()}.preferences_pb").absolutePath.toPath() },
    )

    private fun song(id: Long) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/m", dateAdded = 0L, fileName = "$id.flac",
    )

    private fun <T> awaitValue(flow: Flow<T>, accept: (T) -> Boolean): T =
        runBlocking { withTimeout(10_000) { flow.first(accept) } }

    /**
     * Runs one awaited edit on the test thread under a 10 s WALL-CLOCK bound. The view model's own 2 s
     * visibility wait runs on the Main dispatcher's virtual clock, which the tests that call this helper never advance, so
     * without this bound an edit the rule list never shows would hang the test with no message. When the
     * bound fires the failure carries the rule list and the unreadable flag as they stand at that moment.
     */
    private fun <T> PlaybackViewModel.awaitEdit(edit: suspend PlaybackViewModel.() -> T): T = runBlocking {
        try {
            withTimeout(10_000) { edit() }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError(
                "an edit did not return within 10 s of wall clock: rootedScrollRules=${rootedScrollRules.value}, " +
                    "rootedScrollsUnreadable=${rootedScrollsUnreadable.value}",
                e,
            )
        }
    }

    /**
     * TA1: Binds a store whose DataStore flow throws an IOException; waits for `rootedScrollsUnreadable` to read
     *   true; asserts the rules stay null, `rootedScrollsLoaded` stays false and the scrolls stay Loading.
     * TA2: A folder-playlist file the Engine cannot read is told apart from one that is merely slow: the Playlists
     *   tab can say the playlists could not be read, instead of waiting for ever or claiming there are none.
     * TA3: Preserves `charter.md` section VI.1 (no silent fallback), Rooted Scroll I4 (an unreadable store is unread,
     *   never empty) and the G2 design-stage ruling that the posture is DERIVED from the collector's own outcome.
     */
    @Test
    fun a_store_whose_flow_throws_is_declared_unreadable_and_never_empty() {
        val throwing = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw IOException("unreadable") }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("unreadable")
        }
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1)))
        assertFalse(vm.rootedScrollsUnreadable.value)
        vm.bindRootedScrollStoreForTest(RootedScrollStore(throwing))

        awaitValue(vm.rootedScrollsUnreadable) { it }
        assertEquals(null, vm.rootedScrollRules.value)
        assertFalse(vm.rootedScrollsLoaded.value)
        assertTrue(vm.rootedScrolls.value === RootedScrolls.Loading)
    }

    /**
     * TA1: Stores a value that is not a JSON array (an object) and binds the store; waits for the unreadable flag and
     *   asserts the stored text is still exactly the unreadable text at that moment (a point-in-time check: no
     *   rewrite had landed by then; nothing later is watched);
     *   then replaces the stored text with a valid empty array and waits for the flag to clear and the rules to
     *   read as an empty list; asserts the flag is false, the rules are loaded and the scrolls are Ready.
     * TA2: A file that was unreadable and is then put right shows the Playlists tab as normal again, with no
     *   leftover notice; nothing the listener did is lost along the way.
     * TA3: Preserves the G2 ruling ("cleared by the next good emission") and I10 (the Engine never rewrites a file it
     *   could not read), the latter only as of the moment the flag is read: the check is point-in-time. The store's
     *   own refusal to overwrite such a file is attested in `RootedScrollStoreTest`.
     */
    @Test
    fun an_unreadable_posture_clears_on_the_next_good_read() {
        val dataStore = newDataStore()
        val unreadableText = """{"version":2,"scrolls":[]}"""
        runBlocking { dataStore.edit { it[key] = unreadableText } }
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1)))
        vm.bindRootedScrollStoreForTest(RootedScrollStore(dataStore))
        awaitValue(vm.rootedScrollsUnreadable) { it }
        assertFalse(vm.rootedScrollsLoaded.value)
        assertEquals(
            "the unreadable file is left exactly as it was",
            unreadableText,
            runBlocking { dataStore.data.first()[key] },
        )

        runBlocking { dataStore.edit { it[key] = "[]" } }
        awaitValue(vm.rootedScrollsUnreadable) { !it }
        awaitValue(vm.rootedScrollsLoaded) { it }
        assertEquals(emptyList<Any>(), vm.rootedScrollRules.value)
        awaitValue(vm.rootedScrolls) { it is RootedScrolls.Ready }
    }

    /**
     * TA1: Binds a real rule store holding one folder playlist over `/m`, starts the real library collector over a
     *   fake table that delivers (all, filtered) pairs: first a list with the hide filter dropping two ids, then a
     *   list with nothing dropped, then every id dropped; waits for the playlist's view after each and reads its
     *   members and its `unavailable`.
     * TA2: A folder playlist's member on a drive that is not present is marked unavailable on its card and its page
     *   (one list, read by both), and the mark goes away on its own when the drive returns or the hide filter lets go.
     * TA3: Preserves LR6 (the unfiltered list keeps the hidden rows) and Rooted Scroll I11 (such a member is listed,
     *   and marked unavailable, never removed), and the close wave's ruling that the marker is derived in the same
     *   transform as the views (no second flow for the surfaces to intersect). Catches the mutation that drops the
     *   marker from the derive call, or leaves the transform deaf to the marker's own changes (the second step,
     *   where the member list is equal but the marker moved).
     */
    @Test
    fun the_views_carry_the_unavailable_members_from_the_collectors_two_lists() {
        val dataStore = newDataStore()
        val store = RootedScrollStore(dataStore)
        runBlocking { store.create("Music", "/m", false) }
        val vm = newVm()
        vm.bindRootedScrollStoreForTest(store)
        val lists = MutableStateFlow(listOf(song(1), song(2), song(3), song(4)) to listOf(song(1), song(3)))
        vm.startLibraryCollector(source = { lists }, rebuilding = MutableStateFlow(false), epoch = { 0L })

        fun unavailableIds(scrolls: RootedScrolls): List<Long>? =
            (scrolls as? RootedScrolls.Ready)?.views?.singleOrNull()?.unavailable?.map { it.id }?.sorted()

        assertEquals(listOf(2L, 4L), awaitValue(vm.rootedScrolls) { unavailableIds(it)?.isNotEmpty() == true }.let(::unavailableIds))
        val first = vm.rootedScrolls.value as RootedScrolls.Ready
        assertEquals("members are unchanged by the marker", listOf(1L, 2L, 3L, 4L), first.views.single().members.map { it.id }.sorted())
        lists.value = listOf(song(1), song(2)) to listOf(song(1), song(2))
        assertEquals(emptyList<Long>(), awaitValue(vm.rootedScrolls) { unavailableIds(it)?.isEmpty() == true && (it as RootedScrolls.Ready).views.single().members.size == 2 }.let(::unavailableIds))
        lists.value = listOf(song(5), song(6)) to emptyList()
        assertEquals(listOf(5L, 6L), awaitValue(vm.rootedScrolls) { unavailableIds(it)?.isNotEmpty() == true }.let(::unavailableIds))
        lists.value = listOf(song(5), song(6)) to listOf(song(5))
        assertEquals("the member list is equal, only the marker moved", listOf(6L), awaitValue(vm.rootedScrolls) { unavailableIds(it) == listOf(6L) }.let(::unavailableIds))
    }

    /**
     * TA1: Binds a real rule store holding one folder playlist over `/m` (tracks 1, 2, 3), starts the real library
     *   collector, calls `reorderRootedScroll` with the keys of 3, 1, 2; waits for the view; reads the view's members,
     *   its folder order, the export input `RootedExport.exportable` and `RootedScrollViews.playOrder`. Then calls it on
     *   an id that does not exist, and on a view model with no bound store.
     * TA2: A folder playlist the listener has arranged plays, lists and exports in that arrangement everywhere at once:
     *   the page's MANUAL chip, Shuffle's source, the exported M3U8 and a kept copy are one order, and the Folder chip still
     *   knows the folder's own. A save that cannot happen is told, never silent.
     * TA3: Preserves section 5.9 B.8 (every consumer reads `view.members`, the merged order), I6 and the awaited-and-typed
     *   rule of `reorderRootedScroll` (NotFound and StoreFailed are returned). Catches the mutation that writes the
     *   order without it reaching the views (the wait times out), or lets the export read the folder order.
     */
    @Test
    fun reorderRootedScroll_reaches_the_views_the_play_order_and_the_export_and_is_typed_when_it_cannot_write() {
        val dataStore = newDataStore()
        val store = RootedScrollStore(dataStore)
        val id = (runBlocking { store.create("Music", "/m", false) } as RootedScrollResult.Created).rule.id
        val vm = newVm()
        vm.bindRootedScrollStoreForTest(store)
        val all = listOf(song(1), song(2), song(3))
        vm.startLibraryCollector(source = { MutableStateFlow(all to all) }, rebuilding = MutableStateFlow(false), epoch = { 0L })
        fun membersOf(scrolls: RootedScrolls): List<Long>? =
            (scrolls as? RootedScrolls.Ready)?.views?.singleOrNull()?.members?.map { it.id }
        assertEquals(listOf(1L, 2L, 3L), awaitValue(vm.rootedScrolls) { membersOf(it)?.isNotEmpty() == true }.let(::membersOf))

        val keys = listOf(3L, 1L, 2L).map { RootedScrollOrder.keyOf(all.first { s -> s.id == it })!! }
        val result = vm.awaitEdit { reorderRootedScroll(id, keys) }
        assertTrue(result is RootedScrollResult.Updated)

        val view = (awaitValue(vm.rootedScrolls) { membersOf(it) == listOf(3L, 1L, 2L) } as RootedScrolls.Ready).views.single()
        assertEquals(listOf(1L, 2L, 3L), view.folderOrder.map { it.id })
        assertEquals(listOf(3L, 1L, 2L), RootedScrollViews.playOrder(view).map { it.id })
        val exported = RootedExport.exportable(emptyList(), vm.rootedScrolls.value, unreadable = false).single()
        assertEquals(listOf(3L, 1L, 2L), exported.entries.map { (it as PlaylistRepository.PlaylistEntry.Resolved).songId })

        assertEquals(RootedScrollResult.NotFound, vm.awaitEdit { reorderRootedScroll("no-such-id", keys) })
        assertEquals(RootedScrollResult.StoreFailed, newVm().awaitEdit { reorderRootedScroll(id, keys) })
    }

    /**
     * TA1: Reads `rootedFolderTree` on a view model that has read no library (the seed); seeds a one-song library and
     *   waits for the tree; then seeds an empty library (a wipe that has been read) and waits for the tree again.
     * TA2: The Playlists tab can tell "the Engine has not yet looked at your folders" from "your library holds no
     *   folders": the first is silent (From Folder dim with no line, the picker waiting), the second is stated.
     * TA3: Preserves I4 (no verdict over an unread library) and the Veritas G2 Fixup A ruling C2 (a signal for the rooted
     *   consumers only; `folderTree` itself is untouched). Catches the mutation that publishes the empty seed as a tree.
     */
    @Test
    fun rootedFolderTree_is_null_until_the_library_has_spoken_then_the_tree_or_the_empty_tree() {
        val vm = newVm()
        assertEquals(null, vm.rootedFolderTree.value)

        vm.seedSongsForTest(listOf(song(1)))
        val built = awaitValue(vm.rootedFolderTree) { it != null }!!
        assertTrue("the built tree holds the song's folder", built.isNotEmpty())

        vm.seedSongsForTest(emptyList())
        assertEquals(emptyList<com.voxmachinaaudio.player.data.FolderNode>(), awaitValue(vm.rootedFolderTree) { it != null && it.isEmpty() })
    }
}
