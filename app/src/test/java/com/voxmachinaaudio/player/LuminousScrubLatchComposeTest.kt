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

package com.voxmachinaaudio.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.down
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.up
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.swallowPresses
import com.voxmachinaaudio.player.ui.screens.SeekDisplayState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Luminous Immersion, Scrutator-Primus pass 2 -- P1-1 (the scrub latch) and P2-3 (the exit window), RUN.
 *
 * TA1 (Q1): the real `detectHorizontalDragGestures` and the real `SeekDisplayState`, in the seek Box's own pattern (RESTATED here: `ElegantSlider`
 *   is private; `LuminousWiringStructureTest` pins the source to the same text): a drag whose `pointerInput(durationMs)` restarts mid-drag
 *   (a track change) ends the scrub exactly once (`onScrubStateChanged(false)`), ends the drag, and never seeks; a drag that ends
 *   normally seeks once and ends the scrub once (the cancel path does not run twice); a tap leaves no scrub flag.
 * TA1 (Q2): the real `swallowPresses()` under the screen's gating: a press is swallowed (the child's click never fires) while the gate
 *   is on, and reaches it when the gate is off; the same node tree at rest carries no swallow (Q3).
 * TA3 (semantics): P1-1, P2-3; Q1-Q3. NOT covered: the screen's own composition.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousScrubLatchComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private val seekDisplay = SeekDisplayState()
    private val duration = mutableLongStateOf(200_000L)
    private val scrubCalls = ArrayList<Boolean>()
    private val seeks = ArrayList<Long>()

    private fun host() {
        rule.setContent {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier.width(300.dp).height(60.dp)
                        .pointerInput(duration.longValue) {
                            // The seek Box's pattern (pass 6): a live drag is cancelled when the coroutine ends, no seek, cancellation rethrown.
                            val durationMs = duration.longValue
                            var dragLive = false
                            try {
                                detectHorizontalDragGestures(
                                    onDragStart = { offset ->
                                        dragLive = true
                                        seekDisplay.beginDrag((offset.x / size.width).coerceIn(0f, 1f))
                                        scrubCalls += true
                                    },
                                    onDragEnd = {
                                        dragLive = false
                                        val f = seekDisplay.dragProgress
                                        seekDisplay.pinAnchor(f)
                                        seeks += (f * durationMs).toLong()
                                        seekDisplay.endDrag()
                                        scrubCalls += false
                                    },
                                    onDragCancel = {
                                        dragLive = false
                                        seekDisplay.endDrag()
                                        scrubCalls += false
                                    },
                                    onHorizontalDrag = { change, _ ->
                                        change.consume()
                                        seekDisplay.dragTo((change.position.x / size.width).coerceIn(0f, 1f))
                                        scrubCalls += true
                                    },
                                )
                            } finally {
                                if (dragLive) {
                                    dragLive = false
                                    seekDisplay.endDrag()
                                    scrubCalls += false
                                }
                            }
                        },
                )
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun q1_aDragWhoseBlockRestartsMidDrag_endsTheScrubOnce_andNeverSeeks() {
        host()
        rule.onRoot().performTouchInput { down(Offset(40f, 20f)); moveBy(Offset(80f, 0f)) }
        rule.waitForIdle()
        assertTrue("the drag is live", seekDisplay.isDragging)
        assertEquals("scrubbing true so far, no end yet", false, scrubCalls.contains(false))
        duration.longValue = 180_000L   // a track change: the pointerInput block restarts, cancelling the detector mid-drag
        rule.waitForIdle()
        assertFalse("the drag is ended", seekDisplay.isDragging)
        assertEquals("the scrub ended exactly once", 1, scrubCalls.count { !it })
        assertEquals("and it is the last call: no flag stays true with no drag live", false, scrubCalls.last())
        assertTrue("no seek", seeks.isEmpty())
        rule.onRoot().performTouchInput { up() }   // the finger lifts after the restart: nothing more happens
        rule.waitForIdle()
        assertEquals("still once", 1, scrubCalls.count { !it })
        assertTrue("still no seek", seeks.isEmpty())
    }

    @Test
    fun q1_aNormalDrag_seeksOnce_endsTheScrubOnce_andTheCancelPathDoesNotRunTwice() {
        host()
        rule.onRoot().performTouchInput { down(Offset(40f, 20f)); moveBy(Offset(100f, 0f)); up() }
        rule.waitForIdle()
        assertEquals("one seek", 1, seeks.size)
        assertEquals("the scrub ends once", 1, scrubCalls.count { !it })
        assertFalse(seekDisplay.isDragging)
        // A later restart with no drag live runs nothing.
        duration.longValue = 150_000L
        rule.waitForIdle()
        assertEquals(1, scrubCalls.count { !it })
        assertEquals(1, seeks.size)
    }

    @Test
    fun q1_aTapStartsNoDrag_soARestartRunsNoCancelPath() {
        host()
        rule.onRoot().performTouchInput { click(Offset(100f, 20f)) }
        rule.waitForIdle()
        duration.longValue = 100_000L
        rule.waitForIdle()
        assertTrue("no scrub call at all", scrubCalls.isEmpty())
        assertTrue(seeks.isEmpty())
    }

    // ---- Q2/Q3: the swallow, real, under the screen's gating ----

    private val swallow = mutableStateOf(false)
    private var clicks = 0

    private fun swallowHost() {
        rule.setContent {
            Box(Modifier.fillMaxSize().then(if (swallow.value) Modifier.swallowPresses() else Modifier)) {
                Box(Modifier.width(200.dp).height(100.dp).clickable { clicks++ })
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun q2_whileTheGateIsOn_aPressIsSwallowed_andWhenItOpensTheChildActs() {
        swallow.value = true   // leaving, under half drawn
        swallowHost()
        rule.onRoot().performTouchInput { click(Offset(50f, 50f)) }
        rule.waitForIdle()
        assertEquals("swallowed: the child never acts unseen", 0, clicks)
        swallow.value = false   // half drawn or more: derived per frame, nothing latched
        rule.waitForIdle()
        rule.onRoot().performTouchInput { click(Offset(50f, 50f)) }
        rule.waitForIdle()
        assertEquals("live at half or more", 1, clicks)
    }

    @Test
    fun q3_atRest_thereIsNoSwallow_theChildActsAsBefore() {
        swallowHost()   // gate off from the start: the old Modifier
        rule.onRoot().performTouchInput { click(Offset(50f, 50f)) }
        rule.waitForIdle()
        assertEquals(1, clicks)
    }
}
