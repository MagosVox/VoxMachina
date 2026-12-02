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

import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.ui.screens.PlaylistSortMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Kept Order: the playlist chip's store key and the view-model holder, run for real (a DataStore round
 * trip under Robolectric, the harness of `PlaybackStateStoreLuminousVariantTest`, and a bare `PlaybackViewModel` on
 * an unconfined Main, the shape of `PlaybackViewModelLuminousVariantTest`). The pure resolver and parser are attested
 * by `PlaylistOpeningSortTest`; the wiring by `RootedScrollKeptOrderGrepTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaylistSortMemoryTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    /** Waits (bounded) until the store holds [expected] for the chip key; a write that never lands fails here. */
    private fun awaitStored(store: PlaybackStateStore, expected: String?) = runBlocking {
        withTimeout(5_000) { store.playlistDetailSortMode.first { it == expected } }
    }

    /** Lets every write already queued on the store's file finish, by writing an unrelated key behind them. */
    private fun flush(store: PlaybackStateStore) = runBlocking { store.setLibrarySortMode("TITLE") }

    /**
     * TA1: Reads the chip key from a fresh store; writes a name and reads it back; opens a second store over the
     *   same file and reads it again.
     * TA2: Until the listener taps a chip nothing is stored, and a chip once chosen is still there after the app
     *   restarts.
     * TA3: Preserves L1 and L2 of the Rite of the Kept Order (one remembered value, absent until the first tap, kept
     *   across a kill). Catches the mutation that defaults the key to a chip, or writes a different key than it reads.
     */
    @Test
    fun the_key_is_absent_until_written_and_round_trips() = runBlocking {
        val store = newStore()
        assertNull(store.playlistDetailSortMode.first())
        store.setPlaylistDetailSortMode(PlaylistSortMode.ALBUM.name)
        assertEquals("ALBUM", store.playlistDetailSortMode.first())
        assertEquals("ALBUM", newStore().playlistDetailSortMode.first())
    }

    /**
     * TA1: Seeds a bare view-model from an empty store, from a store holding a chip name, and from one holding a name
     *   no chip has; reads the holder each time; and after each seed lets every queued write on the store's file finish
     *   (an unrelated write queued behind it) and reads the stored value again.
     * TA2: A listener who never chose finds the page as it always was (the holder is empty); one who chose finds the
     *   chip they chose; a stored value the app cannot read is treated as never chosen. Opening the app never writes
     *   the choice: an empty key stays empty and an unreadable name stays as it was.
     * TA3: Preserves I-KO-1, I-KO-3 (a fallback is never written) and I-KO-5. Catches the mutation that seeds a default
     *   chip, drops the seed, parses with `valueOf` (the unknown name throws), or writes the parsed result back to the
     *   store (the empty key gains a value, or the unknown name is replaced).
     */
    @Test
    fun a_seeded_holder_holds_the_stored_chip_and_an_unknown_name_seeds_nothing() = runBlocking {
        val empty = PlaybackViewModel().also { it.seedPlaylistSortMode(newStore()) }
        assertNull(empty.playlistSortMode.value)
        flush(newStore())
        assertNull("seeding an empty store writes nothing", newStore().playlistDetailSortMode.first())

        newStore().setPlaylistDetailSortMode("FOLDER")
        val chosen = PlaybackViewModel().also { it.seedPlaylistSortMode(newStore()) }
        assertEquals(PlaylistSortMode.FOLDER, chosen.playlistSortMode.value)
        flush(newStore())
        assertEquals("FOLDER", newStore().playlistDetailSortMode.first())

        newStore().setPlaylistDetailSortMode("NOT_A_CHIP")
        val junk = PlaybackViewModel().also { it.seedPlaylistSortMode(newStore()) }
        assertNull(junk.playlistSortMode.value)
        flush(newStore())
        assertEquals("an unknown name is left as stored", "NOT_A_CHIP", newStore().playlistDetailSortMode.first())
    }

    /**
     * TA1: Seeds a view-model, taps a chip, seeds it again from a store holding a different value, and reads the
     *   holder and the store.
     * TA2: The activity being recreated seeds again while the view-model lives on; that second seed never takes back a
     *   chip the listener has tapped since.
     * TA3: Preserves the idempotent seed of the Rite of the Kept Order (a second call is a no-op). Catches the mutation
     *   that drops the already-seeded guard.
     */
    @Test
    fun a_second_seed_does_not_overwrite_a_tap() = runBlocking {
        val store = newStore()
        val vm = PlaybackViewModel()
        vm.seedPlaylistSortMode(store)
        vm.setPlaylistSortMode(PlaylistSortMode.ARTIST)
        awaitStored(store, "ARTIST")

        store.setPlaylistDetailSortMode("ALBUM")
        vm.seedPlaylistSortMode(newStore())
        assertEquals(PlaylistSortMode.ARTIST, vm.playlistSortMode.value)
    }

    /**
     * TA1: Taps a chip on a seeded view-model; reads the holder at once, then waits for the store.
     * TA2: A tapped chip is the value every page reads from that moment, and it is on disk shortly after, so a kill
     *   after the tap keeps it.
     * TA3: Preserves I-KO-3 (the stored value changes on a chip tap). Catches the mutation that updates the holder
     *   only after the write, or never launches the write.
     */
    @Test
    fun the_setter_updates_the_holder_at_once_and_the_value_reaches_the_store() {
        val store = newStore()
        val vm = PlaybackViewModel().also { it.seedPlaylistSortMode(store) }
        vm.setPlaylistSortMode(PlaylistSortMode.TITLE)
        assertEquals(PlaylistSortMode.TITLE, vm.playlistSortMode.value)
        awaitStored(store, "TITLE")
    }

    /**
     * TA1: Taps TITLE on a seeded view-model; changes the stored value behind its back; taps TITLE again (equal to the
     *   held value); lets queued writes finish; reads the store. Then taps a different chip and waits for the store.
     * TA2: A tap on the chip already held changes nothing and writes nothing; a tap on another chip is remembered.
     * TA3: Preserves L1 as cured (every tap reports; the view-model skips only an equal value). Catches the mutation
     *   that writes on an equal tap (the stored ALBUM becomes TITLE) or that skips a different one.
     */
    @Test
    fun a_tap_equal_to_the_held_chip_writes_nothing_and_a_different_one_does() {
        val store = newStore()
        val vm = PlaybackViewModel().also { it.seedPlaylistSortMode(store) }
        vm.setPlaylistSortMode(PlaylistSortMode.TITLE)
        awaitStored(store, "TITLE")

        runBlocking { store.setPlaylistDetailSortMode("ALBUM") }
        vm.setPlaylistSortMode(PlaylistSortMode.TITLE)
        flush(store)
        assertEquals("an equal tap writes nothing", "ALBUM", runBlocking { store.playlistDetailSortMode.first() })
        assertEquals(PlaylistSortMode.TITLE, vm.playlistSortMode.value)

        vm.setPlaylistSortMode(PlaylistSortMode.FOLDER)
        assertEquals(PlaylistSortMode.FOLDER, vm.playlistSortMode.value)
        awaitStored(store, "FOLDER")
    }

    /**
     * TA1: Taps chips on a view-model that was never seeded (no store); reads the holder.
     * TA2: Where no store was handed over (a test, or a path that never seeds) a tap still moves what the pages read
     *   and nothing crashes; it persists nothing.
     * TA3: Preserves the unseeded behaviour ruled for the Rite of the Kept Order. Catches the mutation that
     *   dereferences the store without a guard.
     */
    @Test
    fun an_unseeded_setter_updates_memory_and_does_not_throw() {
        val vm = PlaybackViewModel()
        assertNull(vm.playlistSortMode.value)
        vm.setPlaylistSortMode(PlaylistSortMode.ALBUM)
        assertEquals(PlaylistSortMode.ALBUM, vm.playlistSortMode.value)
        vm.setPlaylistSortMode(PlaylistSortMode.ALBUM)
        assertEquals(PlaylistSortMode.ALBUM, vm.playlistSortMode.value)
    }
}
