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
 * "one DataStore Boolean (default false, no schema bump)", the mirror of "Keep screen on during playback").
 *
 * Real DataStore round-trip under Robolectric, the harness shape of [PlaybackStateStoreTextContrastLevelTest] (the
 * store's file is a Context-scoped singleton that Robolectric does not wipe between tests, so `@Before` clears it).
 * The expected values here are literals from the lock (default false; what was written reads back), never read from the
 * code under test.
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
     *   write is `false`. Fails if the `?: false` fallthrough becomes `?: true` or the key reads another preference.
     * TA2 (user-observable): a listener who has never opened Settings finds the seekbar plain: the Player Visualizer is off
     *   until they switch it on.
     * TA3 (semantics): L1 (default off; off is today's bar). Does NOT attest the screen's reaction to the value.
     */
    @Test
    fun `defaults to false for a fresh install with no prior write`() = runBlocking {
        assertFalse(newStore().playerVisualizer.first())
    }

    /**
     * TA1 (what tested): `setPlayerVisualizer(true)` then a read from a SECOND store instance over the same DataStore
     *   yields `true` (so the value was persisted, not held in the writer's memory); `setPlayerVisualizer(false)` then
     *   reads `false` again. Fails if the setter writes nothing, writes a constant, or writes the inverse.
     * TA2 (user-observable): the switch a listener flips in Settings > Display is still flipped after the app is closed and
     *   reopened, and flipping it back is remembered too.
     * TA3 (semantics): L1 (one persisted Boolean). Does NOT attest the view-model mirror or the Settings wiring.
     */
    @Test
    fun `true then false round-trips through a fresh store instance`() = runBlocking {
        newStore().setPlayerVisualizer(true)
        assertTrue(newStore().playerVisualizer.first())
        newStore().setPlayerVisualizer(false)
        assertFalse(newStore().playerVisualizer.first())
    }

    /**
     * TA1 (what tested): writing `setPlayerVisualizer(true)` leaves `keepScreenOn` at its default `false`, and writing
     *   `setKeepScreenOn(true)` on a cleared store leaves `playerVisualizer` at `false`. Fails if the two settings share
     *   a preference key (the likeliest copy-paste fault of a mirrored setting).
     * TA2 (user-observable): turning on the live seekbar does not also keep the screen awake, and the reverse.
     * TA3 (semantics): L1 (a distinct key; "mirrors keep-screen-on whole" but is its own Boolean).
     */
    @Test
    fun `is independent of keepScreenOn`() = runBlocking {
        newStore().setPlayerVisualizer(true)
        assertFalse("keep-screen-on untouched", newStore().keepScreenOn.first())
        PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication())
        newStore().setKeepScreenOn(true)
        assertEquals("player visualizer untouched", false, newStore().playerVisualizer.first())
    }
}
