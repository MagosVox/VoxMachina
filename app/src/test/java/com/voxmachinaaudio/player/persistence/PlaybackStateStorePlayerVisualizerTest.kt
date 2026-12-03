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

package com.voxmachinaaudio.player.persistence

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PlaybackStateStore.setPlayerVisualizer] / [PlaybackStateStore.playerVisualizer] -- Rite of the Sounding Line, G2 (L1:
 * one DataStore Boolean, no schema bump, the mirror of "Keep screen on during playback"), with the default as the owner
 * later ordered it: the Player Visualizer is enabled by default, and a stored choice is kept.
 *
 * Real DataStore round-trip under Robolectric, the harness shape of [PlaybackStateStoreTextContrastLevelTest] (the
 * store's file is a Context-scoped singleton that Robolectric does not wipe between tests, so `@Before` clears it).
 * The expected values here are literals from the order (nothing stored reads true; what was written reads back), never
 * read from the code under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStorePlayerVisualizerTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    /**
     * TA1 (what tested): a fresh [PlaybackStateStore] over a cleared DataStore; `playerVisualizer.first()` with no prior
     *   write is `true`. Fails if the `?: true` fallthrough goes back to `?: false`.
     * TA2 (user-observable): a listener who has never opened Settings finds the Player Visualizer on: the seekbar is
     *   live until they switch it off.
     * TA3 (semantics): the owner's order "the Player Visualizer is enabled by default" (it amends L1's "default
     *   false"). Does NOT attest the screen's reaction to the value.
     */
    @Test
    fun `defaults to true for a fresh install with no prior write`() = runBlocking {
        assertTrue(newStore().playerVisualizer.first())
    }

    /**
     * TA1 (what tested): `setPlayerVisualizer(false)` then reads from a SECOND and a THIRD store instance over the same
     *   DataStore both yield `false` (so the value was persisted, not held in the writer's memory, and the default did
     *   not replace it); `setPlayerVisualizer(true)` then reads `true` again. Fails if the setter writes nothing (the
     *   first read would be the default `true`), writes a constant, or writes the inverse, or if the read ignores a
     *   stored `false`.
     * TA2 (user-observable): a listener who switched the Player Visualizer off in Settings > Display still finds it off
     *   after the app is closed and reopened; the new default never turns it back on. Switching it on again is
     *   remembered too.
     * TA3 (semantics): L1 (one persisted Boolean) and the owner's order "a stored choice is kept". Does NOT attest the
     *   view-model mirror or the Settings wiring.
     */
    @Test
    fun `false then true round-trips through a fresh store instance`() = runBlocking {
        newStore().setPlayerVisualizer(false)
        assertFalse("a stored off is read as off", newStore().playerVisualizer.first())
        assertFalse("a stored off survives a further store instance", newStore().playerVisualizer.first())
        newStore().setPlayerVisualizer(true)
        assertTrue("a stored on is read as on", newStore().playerVisualizer.first())
        assertTrue("a stored on survives a further store instance", newStore().playerVisualizer.first())
    }

    /**
     * TA1 (what tested): writing `setPlayerVisualizer(true)` leaves `keepScreenOn` at its default `false`; and, on a
     *   cleared store, `setPlayerVisualizer(false)` followed by `setKeepScreenOn(true)` leaves `playerVisualizer` at
     *   the stored `false` and reads `keepScreenOn` as `true`. Fails if the two settings share a preference key (the
     *   likeliest copy-paste fault of a mirrored setting): the first half would read keep-screen-on `true`, the second
     *   would read the visualizer `true`.
     * TA2 (user-observable): turning on the live seekbar does not also keep the screen awake, and keeping the screen
     *   awake does not turn a switched-off visualizer back on.
     * TA3 (semantics): L1 (a distinct key; "mirrors keep-screen-on whole" but is its own Boolean).
     */
    @Test
    fun `is independent of keepScreenOn`() = runBlocking {
        newStore().setPlayerVisualizer(true)
        assertFalse("keep-screen-on untouched", newStore().keepScreenOn.first())
        PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication())
        newStore().setPlayerVisualizer(false)
        newStore().setKeepScreenOn(true)
        assertEquals("player visualizer untouched", false, newStore().playerVisualizer.first())
        assertEquals("keep-screen-on took", true, newStore().keepScreenOn.first())
    }
}
