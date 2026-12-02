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

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Timing companion to PlaylistMarqueeRealTimeTest's real root-screen rendered-path proof (640/800 ms brackets). */
@RunWith(AndroidJUnit4::class)
class PlaylistMarqueeGateComposeTest {
    @get:Rule val rule = createComposeRule()

    /**
     * TA1: Holds a scroll mutation on the actual shared helper's list state; releases it, advances 640 ms, starts another
     *   scroll, and verifies the cancelled rearm cannot activate the gate. After the second release checks false at 640 ms
     *   and true beyond 750 ms. Uses the Compose clock; root rendered propagation is covered by PlaylistMarqueeRealTimeTest.
     * TA2: A listener who resumes browsing during the settle window does not get a burst of title motion between gestures.
     * TA3: registry.T2b and Settled Shelf I1: one cancellable 750 ms settle window, unchanged shared mechanism.
     */
    @Test
    fun scrolling_restart_cancels_the_pending_750ms_rearm() {
        lateinit var list: LazyListState
        lateinit var scope: CoroutineScope
        var active = true
        rule.mainClock.autoAdvance = false
        rule.setContent {
            list = rememberLazyListState()
            scope = rememberCoroutineScope()
            val gate = rememberDebouncedMarqueeActive(list)
            SideEffect { active = gate }
            LazyColumn(state = list) { items(100) { Text("Track $it") } }
        }
        rule.mainClock.advanceTimeByFrame()
        fun begin(): CompletableDeferred<Unit> {
            val release = CompletableDeferred<Unit>()
            rule.runOnUiThread { scope.launch { list.scroll(MutatePriority.UserInput) { release.await() } } }
            rule.mainClock.advanceTimeBy(32)
            rule.runOnUiThread {
                assertTrue("scroll mutation is active", list.isScrollInProgress)
                assertFalse("marquee suppressed while scrolling", active)
            }
            return release
        }
        val first = begin()
        rule.runOnUiThread { first.complete(Unit) }
        rule.mainClock.advanceTimeBy(640)
        rule.runOnUiThread { assertFalse("first settle window has not elapsed", active) }
        val second = begin()
        rule.mainClock.advanceTimeBy(256)
        rule.runOnUiThread { assertFalse("old timer cannot rearm through restarted scrolling", active) }
        rule.runOnUiThread { second.complete(Unit) }
        rule.mainClock.advanceTimeBy(640)
        rule.runOnUiThread { assertFalse("restarted settle window has not elapsed", active) }
        rule.mainClock.advanceTimeBy(160)
        rule.runOnUiThread { assertTrue("marquee eligible after the full fresh settle window", active) }
    }
}
