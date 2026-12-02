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
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.RootedDisplayState
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import com.voxmachinaaudio.player.data.rooted.RootedScrollStore
import com.voxmachinaaudio.player.data.rooted.RootedScrollViews
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.UUID

/**
 * [PlaybackViewModel.rootedScrolls], [PlaybackViewModel.rootedScrollRules], [PlaybackViewModel.rootedScrollsLoaded]
 * and the four edit methods (Rite of the Rooted Scroll, G1 and fixup A), driving the REAL view model over
 * the REAL [RootedScrollStore] on a temp DataStore file. The library is seeded through the existing test
 * seam ([PlaybackViewModel.seedSongsForTest], which sets `librarySongsLoaded` and raises `librarySongsReady`
 * as the library collector does for a trusted list), the scan flags through
 * [PlaybackViewModel.seedScanStateForTest], and the rebuild-window case drives the REAL
 * [PlaybackViewModel.startLibraryCollector] with a fake table and a hand-moved window flag and epoch (the
 * pattern of `PlaybackViewModelLibrarySongsReadyTest`). The derivation runs on `Dispatchers.Default`, so
 * the tests wait on the flow (with a timeout) rather than assume a tick.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each
 * test carries its own block.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelRootedScrollsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dataScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val observerScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    private val key = stringPreferencesKey("rooted_scrolls")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    /** Every view model a test makes: its eager flows are cancelled at teardown, so none outlives the test's Main. */
    private val viewModels = mutableListOf<PlaybackViewModel>()

    private fun newVm(): PlaybackViewModel = PlaybackViewModel().also { viewModels += it }

    @After
    fun tearDown() {
        viewModels.forEach { it.cancelScopeChildrenForTest() }
        observerScope.cancel()
        dataScope.cancel()
        Dispatchers.resetMain()
    }

    private fun newDataStore(): DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath(
        corruptionHandler = null,
        migrations = emptyList(),
        scope = dataScope,
        produceFile = { tmp.newFile("vm_rooted_${UUID.randomUUID()}.preferences_pb").absolutePath.toPath() },
    )

    private fun newStore(): RootedScrollStore = RootedScrollStore(newDataStore())

    private fun song(id: Long, folderPath: String) = Song(
        id = id,
        title = "T$id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = folderPath,
        dateAdded = 0L,
        fileName = "$id.flac",
    )

    private fun PlaybackViewModel.awaitReady(accept: (RootedScrolls.Ready) -> Boolean = { true }): RootedScrolls.Ready =
        runBlocking {
            withTimeout(10_000) { rootedScrolls.first { it is RootedScrolls.Ready && accept(it) } as RootedScrolls.Ready }
        }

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

    private fun RootedScrolls.Ready.states(): List<RootedDisplayState> = views.map(RootedScrollViews::displayState)

    /** Every value [PlaybackViewModel.rootedScrolls] takes over [settleMs] of wall time, subscribed throughout. */
    private fun PlaybackViewModel.observeFor(settleMs: Long): List<RootedScrolls> = runBlocking {
        val seen = mutableListOf<RootedScrolls>()
        val job = launch(Dispatchers.Unconfined) { rootedScrolls.collect { seen += it } }
        delay(settleMs)
        job.cancel()
        seen
    }

    /**
     * TA1: With the library seeded and trusted but no rule store bound, observes the flow for 300 ms; then
     *   binds a store holding no rules and waits for Ready; asserts rootedScrollRules null then an empty
     *   list, and rootedScrollsLoaded false then true.
     * TA2: The Playlists tab never presents "you have no scrolls" from an empty seed before the store has
     *   been read; it says nothing until it knows.
     * TA3: Preserves Rooted Scroll §5.3/§5.8 (`Loading` until BOTH the rule store and the library have been
     *   read once; the loaded flag derives from the one rule value, so it cannot disagree with it) and I4.
     */
    @Test
    fun the_scrolls_stay_Loading_until_the_rule_store_has_spoken() {
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1, "/Music/Rock")))
        assertFalse(vm.rootedScrollsLoaded.value)
        assertNull(vm.rootedScrollRules.value)
        assertTrue(vm.observeFor(300).all { it === RootedScrolls.Loading })

        vm.bindRootedScrollStoreForTest(newStore())
        val ready = vm.awaitReady()
        assertEquals(emptyList<Any>(), ready.views)
        assertEquals(emptyList<Any>(), vm.rootedScrollRules.value)
        runBlocking { withTimeout(10_000) { vm.rootedScrollsLoaded.first { it } } }
    }

    /**
     * TA1: Binds a store that already holds a rule while the library has not yet been read (no seed);
     *   observes 300 ms and asserts Loading throughout; then seeds an EMPTY trusted library and waits for
     *   Ready, asserting the rule's view is Pending.
     * TA2: On a restored phone the scrolls come back from storage before the library is rebuilt; they do not
     *   announce emptiness in that gap, and once the library is read but the first scan has not completed
     *   they still say nothing.
     * TA3: Preserves I4 and Rooted Scroll §5.3 ("a restored device whose Room is empty reads Pending, never
     *   NoTracks"; Loading ends at the library collector's first emission, `librarySongsLoaded`).
     */
    @Test
    fun a_restored_device_is_Loading_until_the_library_is_read_and_then_Pending_not_NoTracks() {
        val store = newStore()
        runBlocking { store.create("Rock", "/Music/Rock", includeSubfolders = true) }
        val vm = newVm()
        vm.bindRootedScrollStoreForTest(store)
        assertTrue(vm.observeFor(300).all { it === RootedScrolls.Loading })

        vm.seedSongsForTest(emptyList())
        val ready = vm.awaitReady()
        assertEquals("Rock", ready.views.single().rule.name)
        assertEquals(listOf(RootedDisplayState.PENDING), ready.states())
    }

    /**
     * TA1: Seeds a library of three rows across two folders, creates a scroll through the view model with
     *   subfolders on, waits for the derived view, toggles subfolders off through the view model, waits
     *   again; asserts the member ids at each step and the typed results.
     * TA2: Making a scroll fills it from the folder at once, and the subfolder switch changes what it holds
     *   without any rescan.
     * TA3: Preserves Rooted Scroll §5.3 (membership recomputed on every rule change, I2) and §5.7 I1 (only
     *   the rule is stored).
     */
    @Test
    fun create_and_toggle_recompute_the_members_and_return_typed_results() {
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1, "/Music/Rock"), song(2, "/Music/Rock/Live"), song(3, "/Music/Jazz")))
        vm.bindRootedScrollStoreForTest(newStore())
        vm.awaitReady()

        val created = vm.awaitEdit { createRootedScroll("Rock", "/Music/Rock", includeSubfolders = true) }
        val rule = (created as RootedScrollResult.Created).rule
        val withSubs = vm.awaitReady { it.views.singleOrNull()?.members?.size == 2 }
        assertEquals(listOf(1L, 2L), withSubs.views.single().members.map { it.id })

        assertTrue(vm.awaitEdit { setRootedScrollIncludeSubfolders(rule.id, false) } is RootedScrollResult.Updated)
        assertTrue(vm.rootedScrollRules.value!!.single { it.id == rule.id }.includeSubfolders.not())
        val thisOnly = vm.awaitReady { it.views.singleOrNull()?.members?.size == 1 }
        assertEquals(listOf(1L), thisOnly.views.single().members.map { it.id })
    }

    /**
     * TA1: Creates a scroll through the view model and, the instant the call returns, reads
     *   rootedScrollRules (no waiting) for the returned id; then waits for rootedScrolls to carry a view
     *   under that id; then renames and deletes and checks the same instant-visibility of each edit.
     * TA2: Tapping Create opens the new scroll's detail by the id it was handed and finds it there, not an
     *   absent or stale one; a rename shows at once and a deleted scroll is gone at once.
     * TA3: Preserves Rooted Scroll §5.4.3 (the new scroll's detail opens by the returned id) and the §9
     *   G1-close reading that an edit is reported once visible in the one rule list (within the 2 s bound,
     *   which a store that re-emits at once never reaches).
     */
    @Test
    fun an_edit_is_visible_in_the_rule_list_by_the_time_it_returns() {
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1, "/Music/Rock")))
        vm.bindRootedScrollStoreForTest(newStore())
        vm.awaitReady()

        val rule = (vm.awaitEdit { createRootedScroll("Rock", "/Music/Rock", true) } as RootedScrollResult.Created).rule
        assertTrue(vm.rootedScrollRules.value!!.any { it.id == rule.id && it.name == "Rock" })
        assertTrue(vm.awaitReady { r -> r.views.any { it.rule.id == rule.id } }.views.isNotEmpty())

        assertTrue(vm.awaitEdit { renameRootedScroll(rule.id, "  Rocks ") } is RootedScrollResult.Updated)
        assertTrue(vm.rootedScrollRules.value!!.any { it.id == rule.id && it.name == "Rocks" })

        assertEquals(RootedScrollResult.Deleted(rule.id), vm.awaitEdit { deleteRootedScroll(rule.id) })
        assertTrue(vm.rootedScrollRules.value!!.none { it.id == rule.id })
    }

    /**
     * TA1: Creates "Rock", creates "Rock" again, a blank name, renames a second scroll onto "Rock", renames
     *   the first to "Rocks", deletes it, deletes it again, and calls the edits on a view model with no store
     *   bound; asserts each result.
     * TA2: Every edit the listener makes is answered in a way the screen can show: a refused name, a blank
     *   name, a scroll that was already gone, an unbound store. Nothing appears to succeed that did not.
     * TA3: Preserves Rooted Scroll §5.2 (the seven typed results `Created`, `Updated`, `Deleted`, `NotFound`,
     *   `NameTaken`, `InvalidName` and `StoreFailed`, never silent) and §5.1 (name uniqueness and blank-name
     *   refusal reach the caller as typed results).
     */
    @Test
    fun every_edit_returns_the_stores_typed_result_and_an_unbound_store_is_StoreFailed() {
        val vm = newVm()
        vm.awaitEdit {
            assertEquals(RootedScrollResult.StoreFailed, createRootedScroll("X", "/m", true))
            assertEquals(RootedScrollResult.StoreFailed, renameRootedScroll("a", "Y"))
            assertEquals(RootedScrollResult.StoreFailed, setRootedScrollIncludeSubfolders("a", false))
            assertEquals(RootedScrollResult.StoreFailed, deleteRootedScroll("a"))
        }

        vm.bindRootedScrollStoreForTest(newStore())
        vm.awaitEdit {
            val first = (createRootedScroll("Rock", "/Music/Rock", true) as RootedScrollResult.Created).rule
            assertEquals(RootedScrollResult.NameTaken, createRootedScroll("Rock", "/Music/Other", true))
            assertEquals(RootedScrollResult.InvalidName, createRootedScroll("   ", "/Music/Other", true))
            val second = (createRootedScroll("Jazz", "/Music/Jazz", true) as RootedScrollResult.Created).rule
            assertEquals(RootedScrollResult.NameTaken, renameRootedScroll(second.id, "Rock"))
            assertTrue(renameRootedScroll(first.id, "Rocks") is RootedScrollResult.Updated)
            assertEquals(RootedScrollResult.Deleted(first.id), deleteRootedScroll(first.id))
            assertEquals(RootedScrollResult.NotFound, deleteRootedScroll(first.id))
        }
    }

    /**
     * TA1: Seeds a trusted library holding nothing under a scroll's folder, binds a store with that scroll,
     *   and moves the scan flags: completed and idle; completed and scanning; completed and idle again;
     *   asserts NO_TRACKS, then PENDING, then NO_TRACKS.
     * TA2: The scroll says "no tracks from this folder are in the library" only when the Engine has finished
     *   its scan and the folder truly holds none; while a rescan is under way it says nothing, and it says it
     *   again when the scan ends.
     * TA3: Preserves I4 (NoTracks only when the library is loaded AND settled, `libraryScanCompleted &&
     *   !isScanning`) and Rooted Scroll §5.3/§5.5 through the real view model.
     */
    @Test
    fun a_settled_empty_scroll_reads_NoTracks_and_a_scan_in_flight_reads_Pending() {
        val store = newStore()
        runBlocking { store.create("Rock", "/Music/Rock", includeSubfolders = true) }
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1, "/Podcasts")))
        vm.bindRootedScrollStoreForTest(store)

        assertEquals(listOf(RootedDisplayState.PENDING), vm.awaitReady().states())
        vm.seedScanStateForTest(scanCompleted = true, isScanning = false)
        assertEquals(listOf(RootedDisplayState.NO_TRACKS), vm.awaitReady { it.states() == listOf(RootedDisplayState.NO_TRACKS) }.states())

        vm.seedScanStateForTest(scanCompleted = true, isScanning = true)
        assertEquals(listOf(RootedDisplayState.PENDING), vm.awaitReady { it.states() == listOf(RootedDisplayState.PENDING) }.states())

        vm.seedScanStateForTest(scanCompleted = true, isScanning = false)
        assertEquals(listOf(RootedDisplayState.NO_TRACKS), vm.awaitReady { it.states() == listOf(RootedDisplayState.NO_TRACKS) }.states())
    }

    /** A table that can be queried afresh on every subscription, with a feed of later commits. */
    private class FakeTable(var value: List<Song>) {
        private val feeds = mutableListOf<MutableSharedFlow<List<Song>>>()

        fun source(): Flow<Pair<List<Song>, List<Song>>> = flow {
            val feed = MutableSharedFlow<List<Song>>(extraBufferCapacity = 16)
            feeds += feed
            try {
                emit(value to value)
                feed.collect { emit(it to it) }
            } finally {
                feeds -= feed
            }
        }

        fun commit(v: List<Song>) {
            value = v
            feeds.toList().forEach { it.tryEmit(v) }
        }
    }

    /**
     * A view model whose REAL `startLibraryCollector` runs over a fake table, with the rebuild window and the
     * epoch moved by hand, observed from the first frame: the rescan harness of the two tests below.
     */
    private inner class RescanHarness(store: RootedScrollStore, full: List<Song>) {
        val table = FakeTable(full)
        val seen: MutableList<RootedScrolls> = java.util.Collections.synchronizedList(mutableListOf())
        val vm = newVm()
        private val rebuilding = MutableStateFlow(false)
        private val epoch = AtomicLong(0L)

        init {
            observerScope.launch { vm.rootedScrolls.collect { seen += it } }
            vm.bindRootedScrollStoreForTest(store)
            vm.seedScanStateForTest(scanCompleted = true, isScanning = false)
            vm.startLibraryCollector(source = table::source, rebuilding = rebuilding, epoch = { epoch.get() })
        }

        /** A Force Rescan's wipe: the epoch rises, the window opens, a scan is in flight, and [inWindow] is committed. */
        fun openWindow(inWindow: List<Song>) {
            epoch.incrementAndGet()
            rebuilding.value = true
            vm.seedScanStateForTest(scanCompleted = true, isScanning = true)
            table.commit(inWindow)
        }

        /** The rescan's end: the table holds [refilled], the scan falls, and the window closes. */
        fun closeWindow(refilled: List<Song>) {
            table.value = refilled
            vm.seedScanStateForTest(scanCompleted = true, isScanning = false)
            rebuilding.value = false
        }
    }

    /**
     * TA1: Drives the REAL `startLibraryCollector` over a fake table: a full library with one scroll (Members);
     *   opens a rebuild window (epoch up, flag up, scan in flight) and commits an EMPTY in-window list;
     *   asserts the scroll is Ready, PENDING, memberless and still named; closes the window with the table
     *   refilled and asserts Members again; records every published value and asserts none after the first
     *   Ready is Loading.
     * TA2: During a Force Rescan the scroll's card stays on the Playlists tab, keeps its name, withholds its
     *   count and says nothing about its folder, then fills again when the rescan ends; it never disappears
     *   and never claims its folder is gone.
     * TA3: Preserves Rooted Scroll §5.3 (Loading only until both stores have emitted once; the list "empties
     *   and refills", no latch; Members, Pending, Members), I4, and §2 (trust gated on `librarySongsReady`,
     *   never on the one-way `librarySongsLoaded`).
     */
    @Test
    fun a_full_rescan_reads_Members_then_Pending_then_Members_and_never_Loading_or_NoTracks() {
        val store = newStore()
        runBlocking { store.create("Rock", "/Music/Rock", includeSubfolders = true) }
        val full = listOf(song(1, "/Music/Rock"), song(2, "/Music/Jazz"))
        val rescan = RescanHarness(store, full)
        val vm = rescan.vm

        assertEquals(listOf(1L), vm.awaitReady { it.views.singleOrNull()?.members?.isNotEmpty() == true }.views.single().members.map { it.id })

        rescan.openWindow(emptyList())
        val inWindow = vm.awaitReady { it.states() == listOf(RootedDisplayState.PENDING) }
        assertEquals("Rock", inWindow.views.single().rule.name)
        assertEquals(emptyList<Long>(), inWindow.views.single().members.map { it.id })
        assertFalse(vm.librarySongsReady.value)

        rescan.closeWindow(full)
        val after = vm.awaitReady { it.states() == listOf(RootedDisplayState.MEMBERS) }
        assertEquals(listOf(1L), after.views.single().members.map { it.id })

        val seen = rescan.seen
        val firstReady = seen.indexOfFirst { it is RootedScrolls.Ready }
        assertTrue(firstReady >= 0)
        assertTrue("Loading after the first Ready: $seen", seen.drop(firstReady).none { it === RootedScrolls.Loading })
        assertTrue(
            "NoTracks never shown during the rescan",
            seen.filterIsInstance<RootedScrolls.Ready>().none { r -> RootedDisplayState.NO_TRACKS in r.states() },
        )
    }

    /**
     * TA1: Drives the REAL `startLibraryCollector` over a fake table holding two songs under a scroll's
     *   folder; opens a rebuild window and commits an in-window list holding only ONE of them; asserts the
     *   scroll reads PENDING with no members; closes the window with both songs back and asserts MEMBERS with
     *   two; asserts that no value published after the window opened carries a single member.
     * TA2: While a Force Rescan is refilling the library a scroll never shows a short list of its tracks and
     *   then grows: it says nothing about its count until the library is whole, then shows all of them.
     * TA3: Preserves Rooted Scroll §5.3/§2 (trust gated on `librarySongsReady`; a half-rebuilt list is not
     *   read) and the §9 G1-close reading of an untrusted list: a partial in-window list is PENDING, never
     *   MEMBERS with one.
     */
    @Test
    fun a_partial_list_inside_the_rebuild_window_reads_Pending_and_never_Members_with_one() {
        val store = newStore()
        runBlocking { store.create("Rock", "/Music/Rock", includeSubfolders = true) }
        val full = listOf(song(1, "/Music/Rock"), song(2, "/Music/Rock"), song(3, "/Music/Jazz"))
        val rescan = RescanHarness(store, full)
        val vm = rescan.vm

        assertEquals(listOf(1L, 2L), vm.awaitReady { it.views.singleOrNull()?.members?.size == 2 }.views.single().members.map { it.id })
        val mark = rescan.seen.size

        rescan.openWindow(listOf(song(1, "/Music/Rock")))
        val inWindow = vm.awaitReady { it.states() == listOf(RootedDisplayState.PENDING) }
        assertEquals(emptyList<Long>(), inWindow.views.single().members.map { it.id })
        assertFalse(vm.librarySongsReady.value)

        rescan.closeWindow(full)
        val after = vm.awaitReady { it.states() == listOf(RootedDisplayState.MEMBERS) }
        assertEquals(listOf(1L, 2L), after.views.single().members.map { it.id })

        val sinceWindow = rescan.seen.drop(mark).filterIsInstance<RootedScrolls.Ready>()
        assertTrue(
            "a single-member frame after the window opened: ${sinceWindow.map { r -> r.views.map { it.members.size } }}",
            sinceWindow.none { r -> r.views.any { it.members.size == 1 } },
        )
    }

    /**
     * TA1: Over a trusted library seeded with the scan not yet complete, awaits Ready and reads
     *   `overSettledLibrary`; sets the scan complete and idle and awaits it true; sets the scan running and
     *   awaits it false again. Then drives the REAL collector: opens a rebuild window and reads the Ready
     *   published for it, closes the window with the scan complete and idle, and reads the Ready after it.
     * TA2: The Playlists tab's selection for an export is not pruned against folder-playlist cards that are a
     *   pass behind, mid-rescan, or still being filled by a scan: the views say whether they are current.
     * TA3: Preserves the Senioris ruling on the prune race (Veritas G2): the fact is set inside the one
     *   `rootedScrolls` transform from the same reads (`trusted`, `settled`), so it is true exactly when the
     *   list was trusted AND the scan settled. Catches the mutation that sets it unconditionally true, or
     *   from `trusted` alone.
     */
    @Test
    fun the_views_say_whether_they_were_derived_over_a_trusted_settled_library() {
        val store = newStore()
        runBlocking { store.create("Rock", "/Music/Rock", includeSubfolders = true) }
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1, "/Music/Rock")))
        vm.bindRootedScrollStoreForTest(store)

        assertFalse("trusted list, scan not complete", vm.awaitReady().overSettledLibrary)
        vm.seedScanStateForTest(scanCompleted = true, isScanning = false)
        assertTrue(vm.awaitReady { it.overSettledLibrary }.overSettledLibrary)
        vm.seedScanStateForTest(scanCompleted = true, isScanning = true)
        assertFalse("a scan in flight", vm.awaitReady { !it.overSettledLibrary }.overSettledLibrary)

        val full = listOf(song(1, "/Music/Rock"), song(2, "/Music/Jazz"))
        val rescan = RescanHarness(store, full)
        assertTrue(rescan.vm.awaitReady { it.overSettledLibrary && it.views.singleOrNull()?.members?.isNotEmpty() == true }.overSettledLibrary)
        rescan.openWindow(emptyList())
        assertFalse("inside the rebuild window", rescan.vm.awaitReady { it.states() == listOf(RootedDisplayState.PENDING) }.overSettledLibrary)
        rescan.closeWindow(full)
        assertTrue(rescan.vm.awaitReady { it.states() == listOf(RootedDisplayState.MEMBERS) && it.overSettledLibrary }.overSettledLibrary)
    }

    /**
     * TA1: Binds a store whose DataStore flow throws an IOException, and a second view model over a store
     *   holding text that is not a JSON array (an object); with the library seeded and trusted in both,
     *   observes 300 ms and asserts Loading throughout, rootedScrollRules null and rootedScrollsLoaded false.
     * TA2: A scrolls file the Engine cannot read never shows the listener an empty Playlists tab as if they
     *   had no scrolls: the scrolls stay unread rather than empty (the unreadable posture the tab then shows is
     *   G2's; its flag is attested in PlaybackViewModelRootedSurfacesTest), and the file is untouched.
     * TA3: Preserves Rooted Scroll §5.3/§5.7 I4 and I10, and the standing ruling "never hide truth": an
     *   unreadable store is unread, not empty.
     */
    @Test
    fun an_unreadable_store_leaves_the_scrolls_Loading_never_empty() {
        val throwing = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw IOException("unreadable") }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("unreadable")
        }
        val vmThrowing = newVm()
        vmThrowing.seedSongsForTest(listOf(song(1, "/Music/Rock")))
        vmThrowing.bindRootedScrollStoreForTest(RootedScrollStore(throwing))
        assertTrue(vmThrowing.observeFor(300).all { it === RootedScrolls.Loading })
        assertNull(vmThrowing.rootedScrollRules.value)
        assertFalse(vmThrowing.rootedScrollsLoaded.value)

        val dataStore = newDataStore()
        val foreign = """{"version":2,"scrolls":[]}"""
        runBlocking { dataStore.edit { it[key] = foreign } }
        val vmForeign = newVm()
        vmForeign.seedSongsForTest(listOf(song(1, "/Music/Rock")))
        vmForeign.bindRootedScrollStoreForTest(RootedScrollStore(dataStore))
        assertTrue(vmForeign.observeFor(300).all { it === RootedScrolls.Loading })
        assertNull(vmForeign.rootedScrollRules.value)
        assertFalse(vmForeign.rootedScrollsLoaded.value)
        assertEquals(foreign, runBlocking { dataStore.data.first()[key] })
    }

    /**
     * A store whose reads can be held and whose write can be seen to land. [data] hands on every value the
     * real store emits only while the gate is open (and, with [firstValueOnly], only the first), so a write
     * lands in the file at once but is not SEEN by the view model's collector until [release]. [landed]
     * completes when a write has returned, on the coroutine that made it: the one signal the tests below
     * wait on, so none of them subscribes a second reader to the DataStore while a write is in flight (the
     * cancelled-caller test reads the file once, after its write has settled and is visible) or waits out a
     * clock.
     */
    private class ProbedDataStore(
        private val inner: DataStore<Preferences>,
        firstValueOnly: Boolean = false,
    ) : DataStore<Preferences> {
        private val open = MutableStateFlow(true)
        val landed = CompletableDeferred<Unit>()

        fun hold() {
            open.value = false
        }

        fun release() {
            open.value = true
        }

        override val data: Flow<Preferences> = (if (firstValueOnly) inner.data.take(1) else inner.data).transform { value ->
            open.first { it }
            emit(value)
        }

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            inner.updateData(transform).also { landed.complete(Unit) }
    }

    /**
     * Drives the Main dispatcher these tests install ([StandardTestDispatcher] over this scheduler) until
     * [condition] holds. Every continuation of the view model is queued on this scheduler and runs only
     * here, on the test thread, so what the view model has done by the time a pump returns is a fact of
     * the queue and not of a race. The loop's only wait is for the DataStore's own I/O thread to hand its
     * result back; it is keyed on [condition], and [SAFETY_BOUND_NANOS] exists only so a broken signal
     * fails the test instead of hanging it.
     */
    private fun TestCoroutineScheduler.pumpUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + SAFETY_BOUND_NANOS
        while (true) {
            runCurrent()
            if (condition()) return
            check(System.nanoTime() < deadline) { "never observed: $what" }
            LockSupport.parkNanos(200_000)
        }
    }

    /** A view model over [store] on a Main dispatcher the test pumps, pumped until its scrolls are Ready. */
    private fun pumpedVm(scheduler: TestCoroutineScheduler, store: RootedScrollStore): PlaybackViewModel {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        val vm = newVm()
        vm.seedSongsForTest(listOf(song(1, "/Music/Rock")))
        vm.bindRootedScrollStoreForTest(store)
        scheduler.pumpUntil("the scrolls to be Ready") { vm.rootedScrolls.value is RootedScrolls.Ready }
        return vm
    }

    /**
     * TA1: On a Main dispatcher the test pumps, binds a store whose re-emission is held, and starts a
     *   create from a caller scope; pumps until the write has returned, then drains the queue; asserts the
     *   call has NOT returned and the rule list is still empty; releases the gate, pumps until the call
     *   returns, and asserts it is Created and that the rule is already in rootedScrollRules.
     * TA2: Tapping Create does not open the new scroll's page before the Engine can show it; the page is
     *   opened by an id the list already holds, not an absent one.
     * TA3: Preserves the §9 G1-close reading "an edit returns once visible, with a 2 s bound": a write is
     *   reported only once the one rule list shows it, while the bound has not passed. Deterministic: the only thing waited on is the write's own return, after which the
     *   queue is drained, so a call that had skipped the wait would already be complete; discriminates the
     *   mutation that replaces the visibility wait with nothing.
     */
    @Test
    fun a_create_returns_only_after_the_delayed_re_emission_shows_it() {
        val scheduler = TestCoroutineScheduler()
        val store = ProbedDataStore(newDataStore())
        val vm = pumpedVm(scheduler, RootedScrollStore(store))

        store.hold()
        val call = observerScope.async { vm.createRootedScroll("Rock", "/Music/Rock", includeSubfolders = true) }
        scheduler.pumpUntil("the write to land") { store.landed.isCompleted }
        scheduler.runCurrent()
        assertFalse("the call returned while the list could not yet show the rule", call.isCompleted)
        assertTrue(vm.rootedScrollRules.value!!.isEmpty())

        store.release()
        scheduler.pumpUntil("the call to return") { call.isCompleted }
        val rule = (call.getCompleted() as RootedScrollResult.Created).rule
        assertTrue("the rule must be in the list when the call returns", vm.rootedScrollRules.value!!.any { it == rule })
    }

    /**
     * TA1: On a Main dispatcher the test pumps, binds a store whose data flow stops after its first value;
     *   starts a create; pumps until the write has returned and drains the queue; asserts the call has not
     *   returned and the list is still empty; advances the virtual clock to one millisecond short of
     *   ROOTED_VISIBILITY_WAIT_MS and asserts the call is still waiting; advances past the bound and
     *   asserts the call returned Created.
     * TA2: If the Engine can never show a stored scroll (its list has stopped updating), the Create button
     *   still answers, after a bounded wait, with the scroll that was written; it neither hangs nor claims a
     *   failure of a write that landed.
     * TA3: Preserves the §9 G1-close reading "an edit returns once visible, with a 2 s bound": the visibility
     *   wait is BOUNDED by ROOTED_VISIBILITY_WAIT_MS on the clock the view model uses, and the write's result is returned all the same. All timing is on the
     *   test scheduler. Discriminates the mutation that removes the wait (complete before any time moves),
     *   a shorter bound (complete before the last millisecond) and an unbounded wait (never complete).
     */
    @Test
    fun a_create_whose_list_never_shows_it_returns_after_the_bound() {
        val scheduler = TestCoroutineScheduler()
        val store = ProbedDataStore(newDataStore(), firstValueOnly = true)
        val vm = pumpedVm(scheduler, RootedScrollStore(store))

        val call = observerScope.async { vm.createRootedScroll("Rock", "/Music/Rock", includeSubfolders = true) }
        scheduler.pumpUntil("the write to land") { store.landed.isCompleted }
        scheduler.runCurrent()
        assertFalse("the call returned before any time had passed", call.isCompleted)
        assertTrue("the list must never have shown the rule", vm.rootedScrollRules.value!!.isEmpty())

        scheduler.advanceTimeBy(ROOTED_VISIBILITY_WAIT_MS - 1)
        scheduler.runCurrent()
        assertFalse("the call returned before the bound (virtual clock ${scheduler.currentTime} ms)", call.isCompleted)

        scheduler.advanceTimeBy(2)
        scheduler.runCurrent()
        assertTrue("the call must return once the bound has passed", call.isCompleted)
        assertTrue("the landed write is reported all the same", call.getCompleted() is RootedScrollResult.Created)
        assertTrue(vm.rootedScrollRules.value!!.isEmpty())
    }

    /**
     * TA1: On a Main dispatcher the test pumps, binds a store whose re-emission is held, starts a create
     *   from a caller scope, pumps until the write has returned and drains the queue; asserts the caller is
     *   still waiting; cancels the caller, releases the gate, pumps until the rule appears in
     *   rootedScrollRules; asserts it appears once there and once in the file.
     * TA2: Leaving the New Scroll dialog (a rotation, a back press) while the Engine is still confirming the
     *   scroll does not lose it and does not make it twice: the scroll the listener asked for exists exactly
     *   once.
     * TA3: Preserves the §9 G1-close reading "an edit returns once visible": a caller cancelled mid-wait stops
     *   waiting, and the write that had landed is neither lost nor made twice. Deterministic as in (a): a call
     *   that had skipped the visibility wait would already have finished, so the caller could not be seen
     *   waiting; discriminates the mutation that removes the wait. It does NOT shield the edit's running in
     *   the view model's scope: the write lands before the cancel (the pump on `landed` runs first), so the
     *   test passes as well when the edit runs in the caller's scope.
     */
    @Test
    fun a_caller_cancelled_mid_wait_stops_waiting_but_the_write_still_lands() {
        val scheduler = TestCoroutineScheduler()
        val inner = newDataStore()
        val store = ProbedDataStore(inner)
        val vm = pumpedVm(scheduler, RootedScrollStore(store))

        store.hold()
        val caller = observerScope.async { vm.createRootedScroll("Rock", "/Music/Rock", includeSubfolders = true) }
        scheduler.pumpUntil("the write to land") { store.landed.isCompleted }
        scheduler.runCurrent()
        assertTrue("the caller must still be waiting on the visibility check", caller.isActive)

        caller.cancel()
        store.release()
        scheduler.pumpUntil("the rule to be visible") { vm.rootedScrollRules.value?.any { it.name == "Rock" } == true }
        scheduler.runCurrent()
        assertEquals(1, vm.rootedScrollRules.value!!.count { it.name == "Rock" })
        assertEquals(1, Regex("\"name\":\"Rock\"").findAll(runBlocking { inner.data.first()[key]!! }).count())
    }

    private companion object {
        /** A broken signal fails a test after this long instead of hanging it; no assertion depends on it. */
        const val SAFETY_BOUND_NANOS = 30_000_000_000L
    }
}
