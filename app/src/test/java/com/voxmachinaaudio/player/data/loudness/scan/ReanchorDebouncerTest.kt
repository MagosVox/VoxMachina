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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Skip-burst debounce tests for [ReanchorDebouncer] — Rite of the Unbidden
 * Level, Gate 2. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §6.3, §16 ("skip-burst debounce: a burst of M skips causes <= 1 re-anchor
 * and bounded decode-starts").
 *
 * Driven with an explicit fake clock (plain `Long` timestamps) — no real
 * `delay()`/wall-clock sleep anywhere in this suite.
 */
class ReanchorDebouncerTest {

    private fun snap(currentDisplayIndex: Int, songIds: List<Long> = listOf(1L, 2L, 3L)) =
        QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = currentDisplayIndex)

    @Test
    fun `first observation never commits immediately — even at t=0 the window has not elapsed`() {
        val debouncer = ReanchorDebouncer(debounceMs = 1000L)
        assertNull(debouncer.observe(snap(0), nowMs = 0L))
    }

    @Test
    fun `a stable snapshot commits once the debounce window elapses`() {
        val debouncer = ReanchorDebouncer(debounceMs = 1000L)
        assertNull(debouncer.observe(snap(0), nowMs = 0L))
        val committed = debouncer.observe(snap(0), nowMs = 1000L)
        assertEquals(snap(0), committed)
    }

    @Test
    fun `a burst of M rapid distinct snapshots produces AT MOST ONE commit`() {
        val debouncer = ReanchorDebouncer(debounceMs = 1000L)
        var commits = 0
        // Ten rapid skips, each 100ms apart — well inside the 1000ms window,
        // each one resetting the stability clock.
        for (i in 0 until 10) {
            if (debouncer.observe(snap(i), nowMs = i * 100L) != null) commits++
        }
        assertEquals("no commit should fire mid-burst", 0, commits)

        // Playhead settles on the LAST position in the burst (index 9).
        // Only once THAT position has itself been stable for the full
        // window does a commit fire — exactly one.
        val settleTime = 9L * 100L + 1000L
        val committed = debouncer.observe(snap(9), nowMs = settleTime)
        assertEquals(snap(9), committed)
        commits += if (committed != null) 1 else 0
        assertEquals("exactly one commit for the whole burst", 1, commits)
    }

    @Test
    fun `re-observing the already-committed snapshot does not re-commit`() {
        val debouncer = ReanchorDebouncer(debounceMs = 1000L)
        debouncer.observe(snap(0), nowMs = 0L)
        val firstCommit = debouncer.observe(snap(0), nowMs = 1000L)
        assertEquals(snap(0), firstCommit)

        // Same snapshot observed again well past the window — must not
        // re-commit (it is already the live anchor).
        val secondObservation = debouncer.observe(snap(0), nowMs = 5000L)
        assertNull(secondObservation)
    }

    @Test
    fun `a new distinct snapshot after a prior commit resets the stability clock`() {
        val debouncer = ReanchorDebouncer(debounceMs = 1000L)
        debouncer.observe(snap(0), nowMs = 0L)
        debouncer.observe(snap(0), nowMs = 1000L) // commits index 0

        // Playhead advances to index 1 at t=1500 — must wait a FRESH window.
        assertNull(debouncer.observe(snap(1), nowMs = 1500L))
        assertNull(debouncer.observe(snap(1), nowMs = 2499L)) // just under the window
        val committed = debouncer.observe(snap(1), nowMs = 2500L) // exactly the window
        assertEquals(snap(1), committed)
    }

    @Test
    fun `just under the debounce boundary never commits`() {
        val debouncer = ReanchorDebouncer(debounceMs = 2500L)
        debouncer.observe(snap(0), nowMs = 0L)
        assertNull(debouncer.observe(snap(0), nowMs = 2499L))
    }

    @Test
    fun `exactly at the debounce boundary commits`() {
        val debouncer = ReanchorDebouncer(debounceMs = 2500L)
        debouncer.observe(snap(0), nowMs = 0L)
        assertEquals(snap(0), debouncer.observe(snap(0), nowMs = 2500L))
    }
}
