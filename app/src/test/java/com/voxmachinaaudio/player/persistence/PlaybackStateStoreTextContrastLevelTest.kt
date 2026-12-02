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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PlaybackStateStore.setTextContrastLevel] / [PlaybackStateStore.textContrastLevel] —
 * Rite of the Raised Word, Gate 2 coverage fixup.
 *
 * Real DataStore round-trip under Robolectric (composition-test discipline —
 * mirrors [QuietSurfacePreferenceStoreTest] / [LoudnessAcquisitionPreferenceStoreTest]'s
 * own harness shape). Until now the `coerceIn(0, 4)` clamp in
 * [PlaybackStateStore.setTextContrastLevel] was pinned only by
 * [com.voxmachinaaudio.player.ui.theme.TextContrastColorsSourceGrepTest], a
 * source-grep that asserts the clamp literal exists but never executes it. This
 * suite actually calls the writer and reads the persisted value back off the
 * real DataStore-backed [PlaybackStateStore.textContrastLevel] `Flow`, so a
 * broken/removed clamp or a mismatched preference key fails these tests.
 *
 * No [kotlinx.coroutines.CoroutineScope]/`stateIn` construction is needed here
 * (unlike the `StateFlow`-backed siblings above) — [PlaybackStateStore] exposes
 * `textContrastLevel` as a plain cold `Flow` mapped straight off
 * `context.dataStore.data`, so a single `.first()` read is a genuine fresh
 * disk read with no `Eagerly`-collector race to guard against.
 *
 * **Per-test isolation via [PlaybackStateStore.clearAllForTest]** (added
 * alongside this suite) — `preferencesDataStore`'s underlying file is a
 * `Context`-scoped singleton that Robolectric does NOT wipe between `@Test`
 * methods within the same class run, so resetting in `@Before` is required to
 * keep the "boundary passthrough" and "clamp" assertions from leaking into
 * each other.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStoreTextContrastLevelTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    /**
     * TA1 (what tested): constructs a fresh [PlaybackStateStore] against the
     *   Robolectric [RuntimeEnvironment.getApplication] context whose DataStore
     *   was cleared in `@Before`; reads `textContrastLevel.first()` with no
     *   prior [PlaybackStateStore.setTextContrastLevel] call; asserts the
     *   value equals `0`.
     *
     * TA2 (user-observable): on first install, before the Text Contrast
     *   slider has ever been touched, the Display screen must show the
     *   slider at its lowest rung ("Standard") rather than an undefined,
     *   crashing, or stale state.
     *
     * TA3 (semantics): preserves the `?: 0` fallthrough in
     *   [PlaybackStateStore.textContrastLevel] — a missing preference key
     *   must resolve to the lowest of the five authored ladder stops
     *   (campaign `rite_of_the_raised_word.md` §1 D7), not throw or return a
     *   stale ordinal.
     */
    @Test
    fun `defaults to 0 for a fresh install with no prior write`() = runBlocking {
        val store = newStore()
        assertEquals(0, store.textContrastLevel.first())
    }

    /**
     * TA1 (what tested): calls `store.setTextContrastLevel(-1)`, then reads
     *   `store.textContrastLevel.first()`; asserts the persisted, read-back
     *   value equals `0`. Non-vacuous: removing `coerceIn(0, 4)` from
     *   [PlaybackStateStore.setTextContrastLevel] persists `-1` raw, failing
     *   this assertion.
     *
     * TA2 (user-observable): an out-of-range-low ordinal (which the slider
     *   itself cannot produce, but a corrupted or pre-migration preference
     *   value could) must never leave the Text Contrast setting rendering
     *   below its lowest labeled "Standard" stop.
     *
     * TA3 (semantics): preserves campaign INV-6 (`level.coerceIn(0, 4)`
     *   clamp in [PlaybackStateStore.setTextContrastLevel]) — the five
     *   authored ladder stops (0..4, §1 D7) are a closed range; a write
     *   below it must clamp to the floor, not persist raw.
     */
    @Test
    fun `a below-range write clamps to 0 on read-back`() = runBlocking {
        val store = newStore()
        store.setTextContrastLevel(-1)
        assertEquals(0, store.textContrastLevel.first())
    }

    /**
     * TA1 (what tested): calls `store.setTextContrastLevel(99)`, then reads
     *   `store.textContrastLevel.first()`; asserts the persisted, read-back
     *   value equals `4`. Non-vacuous: removing `coerceIn(0, 4)` persists
     *   `99` raw, failing this assertion.
     *
     * TA2 (user-observable): an out-of-range-high ordinal must never leave
     *   the Text Contrast setting rendering beyond its highest labeled
     *   "Maximum" stop.
     *
     * TA3 (semantics): preserves campaign INV-6 (`level.coerceIn(0, 4)`
     *   clamp) — a write above the closed 0..4 range must clamp to the
     *   ceiling, not persist raw.
     */
    @Test
    fun `an above-range write clamps to 4 on read-back`() = runBlocking {
        val store = newStore()
        store.setTextContrastLevel(99)
        assertEquals(4, store.textContrastLevel.first())
    }

    /**
     * TA1 (what tested): calls `store.setTextContrastLevel(3)`, then reads
     *   `store.textContrastLevel.first()`; asserts the value round-trips
     *   unchanged as `3`. Non-vacuous against the preference-key axis: if
     *   [PlaybackStateStore.setTextContrastLevel] wrote under a different
     *   `Preferences.Key` than [PlaybackStateStore.textContrastLevel] reads,
     *   the read would fall through its `?: 0` default and this assertion
     *   (expecting `3`, not `0`) would fail.
     *
     * TA2 (user-observable): a user who selects a mid-ladder rung (the 4th
     *   of 5 stops) must see that exact stop persist and survive app
     *   restart — not silently shift to an adjacent rung or reset to
     *   Standard.
     *
     * TA3 (semantics): preserves the passthrough leg of
     *   [PlaybackStateStore.setTextContrastLevel]/[PlaybackStateStore.textContrastLevel]
     *   — an in-range write must pass through unclamped, and must be read
     *   back through the correct `Preferences.Key`, distinguishing genuine
     *   round-trip correctness from the clamp behavior covered by the two
     *   tests above.
     */
    @Test
    fun `a valid mid-range write round-trips unchanged`() = runBlocking {
        val store = newStore()
        store.setTextContrastLevel(3)
        assertEquals(3, store.textContrastLevel.first())
    }

    /**
     * TA1 (what tested): calls `store.setTextContrastLevel(0)`, then reads
     *   back; asserts the value round-trips unchanged as `0`. This is
     *   distinct from the fresh-install default test above — here `0` is
     *   proven to arrive via an explicit write-then-read round trip, not
     *   merely via the untouched `?: 0` fallthrough.
     *
     * TA2 (user-observable): the Standard (lowest) endpoint itself must
     *   persist and round-trip exactly when explicitly (re-)selected, not
     *   only when left untouched.
     *
     * TA3 (semantics): preserves the boundary inclusivity of
     *   `level.coerceIn(0, 4)` (campaign INV-6, §1 D7) — `0` is a valid,
     *   non-clamped ladder stop reachable by an explicit write, not merely a
     *   sentinel default.
     */
    @Test
    fun `the lower boundary 0 round-trips unchanged`() = runBlocking {
        val store = newStore()
        store.setTextContrastLevel(0)
        assertEquals(0, store.textContrastLevel.first())
    }

    /**
     * TA1 (what tested): calls `store.setTextContrastLevel(4)`, then reads
     *   back; asserts the value round-trips unchanged as `4`.
     *
     * TA2 (user-observable): the Maximum (highest) endpoint itself must
     *   persist and round-trip exactly when explicitly selected, so a user
     *   who dials to the top of the ladder sees that exact stop survive app
     *   restart.
     *
     * TA3 (semantics): preserves the boundary inclusivity of
     *   `level.coerceIn(0, 4)` (campaign INV-6, §1 D7) at the ceiling — `4`
     *   is a valid, non-clamped ladder stop, not a value the clamp would
     *   otherwise reduce.
     */
    @Test
    fun `the upper boundary 4 round-trips unchanged`() = runBlocking {
        val store = newStore()
        store.setTextContrastLevel(4)
        assertEquals(4, store.textContrastLevel.first())
    }
}
