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

import com.voxmachinaaudio.player.data.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [PlaybackViewModel.librarySongsReady], the composed flag the playlist surfaces read (D-RESCAN-GHOST-FLASH).
 * It drives the real collector, [PlaybackViewModel.startLibraryCollector], with a fake table (a value that is
 * "queried" afresh on every subscription, and a feed of later changes) and a hand-moved rebuild-window flag and
 * epoch, on a StandardTestDispatcher main so that every interleaving of "the list arrives" and "the window
 * falls" is constructed explicitly rather than hoped for.
 *
 * Two unconfined observers sit beside the view model: one records the library list at the instant the ready flag
 * turns true, the other records the ready flag at the instant the library list changes. Unconfined collectors are
 * resumed inline at the write, so these are the values at that instant, not a later reading.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). TA3 for every
 * test below is the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`;
 * Borne Scroll rite doc section 10.11): a playlist page pronounces "unavailable" only against a library the Engine
 * can vouch for; and the same axiom forbids withholding that verdict for ever once the library can be vouched for.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelLibrarySongsReadyTest {

    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = Song(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://s/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = id,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = id,
        fileSize = id * 1000L,
    )

    private fun lib(vararg ids: Long): List<Song> = ids.map { song(it) }

    /**
     * A table that can be queried: every subscription starts with the table's value as it stands at that
     * moment (a fresh query), then follows later commits through its own feed. [silently] changes the table
     * without telling any live subscription, which is the stale-subscription case (a query already in
     * flight that has not yet been told of the table's last change).
     */
    private class FakeTable(var value: List<Song>) {
        val feeds = mutableListOf<MutableSharedFlow<List<Song>>>()
        var subscriptions = 0

        fun source(): Flow<Pair<List<Song>, List<Song>>> = flow {
            val feed = MutableSharedFlow<List<Song>>(extraBufferCapacity = 16)
            feeds += feed
            subscriptions++
            try {
                emit(value to value)
                feed.collect { emit(it to it) }
            } finally {
                feeds -= feed
            }
        }

        /** The table changed and every live subscription is told. */
        fun commit(v: List<Song>) {
            value = v
            feeds.toList().forEach { it.tryEmit(v) }
        }

        /** Tell the live subscriptions [stale] while the table itself already holds [now]. */
        fun deliverStale(stale: List<Song>, now: List<Song>) {
            value = now
            feeds.toList().forEach { it.tryEmit(stale) }
        }
    }

    private inner class Rig(initial: List<Song>) {
        val vm = PlaybackViewModel()
        val table = FakeTable(initial)
        val rebuilding = MutableStateFlow(false)
        var epoch = 0L

        /** The library list at each instant the ready flag read true. */
        val listWhenReady = mutableListOf<List<Song>>()

        /** The ready flag at each instant the library list changed, paired with the list. */
        val readyWhenListChanged = mutableListOf<Pair<List<Song>, Boolean>>()
        private val scope = CoroutineScope(Dispatchers.Unconfined)
        private val jobs: List<Job>

        init {
            jobs = listOf(
                scope.launch {
                    vm.librarySongsReady.collect { if (it) listWhenReady += vm.allSongsUnfiltered.value }
                },
                scope.launch {
                    vm.allSongsUnfiltered.collect { readyWhenListChanged += it to vm.librarySongsReady.value }
                },
            )
        }

        fun start() {
            vm.startLibraryCollector(source = table::source, rebuilding = rebuilding, epoch = { epoch })
            scheduler.advanceUntilIdle()
        }

        fun openWindow() {
            epoch += 1
            rebuilding.value = true
        }

        fun closeWindow() {
            rebuilding.value = false
        }

        fun idle() = scheduler.advanceUntilIdle()

        fun finish() = jobs.forEach { it.cancel() }
    }

    /**
     * TA1: Starts the collector over a table that holds three songs and no window; reads the ready flag before the
     *   first read, and the library list at the instant the flag first reads true.
     * TA2: Outside a rescan the playlist pages decide as soon as the library has been read, with the real songs in
     *   place; a quiet app is never held pending.
     * TA3: Preserves "list first, flag second"; and the flag is not held back where no window exists.
     */
    @Test
    fun `with no window the flag is raised by the first read, with the list already in place`() {
        val rig = Rig(lib(1, 2, 3))
        assertFalse("false before the first read", rig.vm.librarySongsReady.value)
        rig.start()
        assertTrue(rig.vm.librarySongsReady.value)
        assertEquals(listOf(lib(1, 2, 3)), rig.listWhenReady)
        rig.finish()
    }

    /**
     * TA1: Opens a window (flag up, epoch advanced), commits a part-refilled list and then the table's final list
     *   while the window is still up (the final emission arrives BEFORE the fall); reads the flag and the list
     *   throughout; then lets the window fall and reads again.
     * TA2: A playlist page open during a full rescan keeps its pending state through every partial refill, and
     *   leaves it only when the finished library is in place, even though the table's last change arrived before
     *   the rescan reported itself done and no further change will ever come.
     * TA3: Hard requirement of D-RESCAN-GHOST-FLASH, order one: ready is never true over a list from inside the
     *   window, and does not wait for an emission that will not come (the re-subscription supplies the read).
     */
    @Test
    fun `final emission before the fall - pending through the window, ready with the fresh read after it`() {
        val rig = Rig(lib(1, 2, 3))
        rig.start()
        assertTrue(rig.vm.librarySongsReady.value)
        rig.listWhenReady.clear()
        rig.readyWhenListChanged.clear()

        rig.openWindow()
        rig.table.commit(emptyList()) // the wipe
        rig.table.commit(lib(1)) // the MediaStore burst
        rig.table.commit(lib(1, 2, 3)) // the SAF burst: the table's last change, still inside the window
        rig.idle()
        assertFalse("pending while the window is up", rig.vm.librarySongsReady.value)
        assertEquals("the list is still published for the browse surfaces", lib(1, 2, 3), rig.vm.allSongsUnfiltered.value)
        assertEquals("every in-window list was published", listOf(emptyList(), lib(1), lib(1, 2, 3)), rig.readyWhenListChanged.map { it.first })
        assertTrue("the flag was already false when each in-window list was written", rig.readyWhenListChanged.none { it.second })
        assertEquals("no re-subscription yet", 1, rig.table.subscriptions)

        rig.closeWindow()
        rig.idle()
        assertEquals("one fresh subscription after the fall, not one per suspect list", 2, rig.table.subscriptions)
        assertTrue("ready is raised by the fresh read, with no further table change", rig.vm.librarySongsReady.value)
        assertEquals("ready was true only over the post-window read", listOf(lib(1, 2, 3)), rig.listWhenReady)
        rig.finish()
    }

    /**
     * TA1: Opens a window and commits a part-refilled list, then lets the window fall BEFORE the collector has run
     *   (the list is still queued), while the table already holds its final list and a later delivery has not yet
     *   reached the old subscription: the stale part-refilled list is processed after the fall.
     * TA2: A playlist page does not take a part-refilled list, delivered a moment after the rescan finished, for
     *   the finished library; it waits for the fresh read.
     * TA3: Hard requirement of D-RESCAN-GHOST-FLASH, order two: a stale in-window list arriving AFTER the fall is
     *   not trusted (the epoch shows a window opened since the last trusted read), and ready is raised only by
     *   the read begun after the fall.
     */
    @Test
    fun `stale in-window list delivered after the fall is not trusted, ready comes with the fresh read`() {
        val rig = Rig(lib(1, 2, 3))
        rig.start()
        rig.listWhenReady.clear()
        val partial = lib(1)

        rig.openWindow()
        rig.table.deliverStale(stale = partial, now = lib(1, 2, 3)) // queued on the collector, not yet run
        rig.closeWindow() // the fall lands before the collector runs
        rig.idle()

        assertTrue("ready is up at the end", rig.vm.librarySongsReady.value)
        assertEquals("ready never read true over the stale partial", listOf(lib(1, 2, 3)), rig.listWhenReady)
        assertEquals(lib(1, 2, 3), rig.vm.allSongsUnfiltered.value)
        val whenPartialWritten = rig.readyWhenListChanged.single { it.first == partial }
        assertFalse("the flag was already down when the partial was written", whenPartialWritten.second)
        assertEquals("one fresh subscription", 2, rig.table.subscriptions)
        rig.finish()
    }

    /**
     * TA1: A window opens and closes with the flag never observed up (epoch advanced, flag false throughout), then
     *   a list that began before it is delivered; reads the flag at the instant the list is written, and after.
     * TA2: A rescan quick enough to be conflated away still holds the page pending until the table is read again.
     * TA3: A StateFlow conflates, so the flag alone cannot witness a window; the monotone epoch does. Hard
     *   requirement, the unobserved-window case.
     */
    @Test
    fun `a window the flag never showed is still caught by the epoch`() {
        val rig = Rig(lib(1, 2, 3))
        rig.start()
        rig.listWhenReady.clear()

        rig.epoch += 1 // a window opened and closed; the flag was never seen up
        assertFalse(rig.rebuilding.value)
        rig.table.deliverStale(stale = lib(1), now = lib(1, 2, 3))
        rig.idle()

        val whenPartialWritten = rig.readyWhenListChanged.single { it.first == lib(1) }
        assertFalse("the flag was down when the partial was written", whenPartialWritten.second)
        assertEquals("ready was true only over the fresh read", listOf(lib(1, 2, 3)), rig.listWhenReady)
        assertEquals(2, rig.table.subscriptions)
        rig.finish()
    }

    /**
     * TA1: After the re-subscription, the old subscription is told something and the table is told another thing;
     *   reads the library list and the subscription count.
     * TA2: Nothing from a pre-rescan query can overwrite the finished library once it is shown.
     * TA3: The restart cancels the old subscription before the new one is read, so there is exactly one writer of
     *   the library list at any time.
     */
    @Test
    fun `the old subscription is cancelled and cannot write after the restart`() {
        val rig = Rig(lib(1, 2, 3))
        rig.start()
        val oldFeed = rig.table.feeds.single()
        rig.openWindow()
        rig.table.commit(lib(1))
        rig.closeWindow()
        rig.idle()
        assertEquals(2, rig.table.subscriptions)
        assertEquals("only the new subscription is live", 1, rig.table.feeds.size)
        assertTrue(oldFeed !in rig.table.feeds)

        oldFeed.tryEmit(lib(9)) // a late delivery on the dead subscription
        rig.idle()
        assertEquals("the dead subscription wrote nothing", lib(1), rig.vm.allSongsUnfiltered.value)
        assertTrue(rig.vm.librarySongsReady.value)
        rig.finish()
    }

    /**
     * TA1: A second full rescan after the first has completed and the flag has been re-raised; reads the flag
     *   through the second window.
     * TA2: Every rescan in a session holds the pages pending, not only the first.
     * TA3: The watcher re-arms: a restart is not a one-shot.
     */
    @Test
    fun `a second window after the first is caught again`() {
        val rig = Rig(lib(1, 2, 3))
        rig.start()

        rig.openWindow()
        rig.table.commit(lib(1))
        rig.closeWindow()
        rig.table.commit(lib(1, 2, 3))
        rig.idle()
        assertTrue(rig.vm.librarySongsReady.value)
        val subsAfterFirst = rig.table.subscriptions
        rig.listWhenReady.clear()

        rig.openWindow()
        rig.table.commit(emptyList())
        rig.idle()
        assertFalse("pending through the second window", rig.vm.librarySongsReady.value)
        rig.table.commit(lib(4, 5))
        rig.closeWindow()
        rig.idle()
        assertTrue(rig.vm.librarySongsReady.value)
        assertEquals(subsAfterFirst + 1, rig.table.subscriptions)
        assertEquals("ready over the finished library only", listOf(lib(4, 5)), rig.listWhenReady)
        rig.finish()
    }


    /**
     * TA1: Reads `libraryRebuildPending` on a fresh view model (nothing read yet); starts the collector over a quiet table
     *   and reads it; opens a window and commits an emptied table; closes the window; reads it after each step.
     * TA2: The playlist page shows the Library's cogitating cog only while a rebuild holds the verdict back over a library
     *   that was already known: not at a cold start (nothing read, nothing to say), not in a quiet app, yes during a
     *   rescan, and no more once the fresh read has arrived.
     * TA3: D-PENDING-CUE (the Regent's ruling 2026-10-28, rite doc section 10.12: the cue for a rebuild, the cold restore
     *   unchanged) and the never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; rite doc
     *   section 10.11): the cue states a true reason.
     */
    @Test
    fun `the rebuild cue is false cold, false when quiet, true over a suspect list, false when ready returns`() {
        val rig = Rig(lib(1, 2, 3))
        rig.idle()
        assertFalse("cold: nothing read yet", rig.vm.libraryRebuildPending.value)

        rig.start()
        rig.idle()
        assertTrue(rig.vm.librarySongsReady.value)
        assertFalse("a quiet app has no cue", rig.vm.libraryRebuildPending.value)

        rig.openWindow()
        rig.table.commit(emptyList())
        rig.idle()
        assertFalse(rig.vm.librarySongsReady.value)
        assertTrue("a rebuild holds the verdict back over a library that was read", rig.vm.libraryRebuildPending.value)

        rig.closeWindow()
        rig.idle()
        assertTrue(rig.vm.librarySongsReady.value)
        assertFalse("the cue ends with the fresh read", rig.vm.libraryRebuildPending.value)
        rig.finish()
    }

    /**
     * TA1: Opens a window BEFORE the collector starts, starts it, reads the cue, then closes the window.
     * TA2: A list read while a rebuild window is open shows the page's cog (a rebuild IS what is holding it) whatever the
     *   collector's start time, and the page is released with the read after the window. Defensive: in production a
     *   fresh `LibrarySyncManager` is made per view model and the first collector starts before any rescan can open a
     *   window (a restart is made only once a window has closed), so "the app opened mid-rescan" is not a reachable
     *   path; this guards the property, not that path.
     * TA3: D-PENDING-CUE and D-RESCAN-GHOST-FLASH (subscribing while a window is open is suspect, then trusted after the close).
     */
    @Test
    fun `the cue shows when the collector starts inside a window`() {
        val rig = Rig(lib(1, 2, 3))
        rig.openWindow()
        rig.start()
        assertFalse(rig.vm.librarySongsReady.value)
        assertTrue(rig.vm.libraryRebuildPending.value)
        rig.closeWindow()
        rig.idle()
        assertTrue(rig.vm.librarySongsReady.value)
        assertFalse(rig.vm.libraryRebuildPending.value)
        rig.finish()
    }

    /**
     * TA1: Seeds songs through the test seed after construction; reads the composed flag.
     * TA2: Test-seeded screens render their verdict (the seed models a finished read).
     * TA3: The seed mirrors the collector's step, including the composed flag, so screen tests need no window.
     */
    @Test
    fun `the test seed raises the composed flag`() {
        val vm = PlaybackViewModel()
        assertFalse(vm.librarySongsReady.value)
        vm.seedSongsForTest(lib(1))
        assertTrue(vm.librarySongsReady.value)
    }
}
