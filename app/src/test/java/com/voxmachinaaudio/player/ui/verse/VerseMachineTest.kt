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

package com.voxmachinaaudio.player.ui.verse

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure reducer's TIMERS, in virtual time (Rite of the Inscribed Verse, G1-S (f)): the
 * `VerseMachine` shell runs the dwell and the ceiling with `delay` on a `TestScope`, so each test
 * below drives a whole listener story by `advanceTimeBy` and reads the effects the list would have
 * been asked to perform. The table rows themselves are `VerseReducerTest`.
 *
 * Attestations are per test, in the `TA1 / TA2 / TA3` order of `Doctrine/test_attestation_charter.md`
 * (Logis F10). Common to all: a `VerseMachine` is fed pointer, settle, index and track events while
 * a `TestScope` clock advances; the dwell (4 s) and ceiling (15 s) are START values, parameters of
 * the context and ratified at G3 on device; nothing here ratifies them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VerseMachineTest {

    /** Advance virtual time AND run the tasks due exactly at the new instant (`advanceTimeBy` alone stops short of them). */
    private fun TestScope.adv(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private class Recorder : VerseEffects {
        val log = mutableListOf<String>()
        var glideCompleted: (() -> Unit)? = null
        override fun follow(animated: Boolean) { log += "follow($animated)" }
        override fun glide(animated: Boolean) { log += "glide($animated)" }
        override fun cancelGlide() { log += "cancelGlide" }
    }

    private class Env(scope: TestScope) {
        var active = 5
        var inView = true
        val effects = Recorder()
        val machine = VerseMachine(
            scope = scope.backgroundScope,
            contextProvider = { VerseContext(true, active, inView, reduceMotion = false, dwellMs = 4_000, ceilingMs = 15_000) },
            effects = effects,
        )
        val phase get() = machine.state.phase
    }

    /** Scroll the verse away and lift the finger at once (no fling): the settle is the lift. */
    private fun Env.scrollAwayAndSettle() {
        inView = false
        machine.dispatch(VerseEvent.PointerDown)
        machine.dispatch(VerseEvent.PointerUp(scrolling = true))
        machine.dispatch(VerseEvent.ScrollSettled)
    }

    /**
     * dwell -> await-line -> the next line change returns, at the dwell boundary at the earliest.
     *
     * TA1: a scroll-away and settle, then 3,999 ms (still DWELL), 1 ms more (AWAIT_LINE), a line change (GLIDE_BACK with exactly one animated glide), then the glide-completed report (TRACKING).
     * TA2: a listener who scrolled away is brought back to the song on the first new line after a four-second wait, not sooner.
     * TA3: section 4.7 dwell / await-line / glide-back; #16a. The 4 s is a start value.
     */
    @Test
    fun returnsOnNextLineChange_afterDwell() = runTest {
        val e = Env(this)
        e.scrollAwayAndSettle()
        assertEquals(VersePhase.DWELL, e.phase)
        adv(3_999)
        assertEquals(VersePhase.DWELL, e.phase)
        adv(1)
        assertEquals(VersePhase.AWAIT_LINE, e.phase)
        e.active = 6
        e.machine.dispatch(VerseEvent.ActiveIndexChanged)
        assertEquals(VersePhase.GLIDE_BACK, e.phase)
        assertEquals(listOf("glide(true)"), e.effects.log)
        e.machine.onGlideCompleted()
        assertEquals(VersePhase.TRACKING, e.phase)
    }

    /**
     * A line change DURING the dwell does not return; the reference is the index at dwell expiry.
     *
     * TA1: the active index advances at 2 s of the dwell (still DWELL); at expiry referenceIndex = 6 and no glide has run; the next index change glides back.
     * TA2: a line that arrived during the wait does not count as the "next line": the return waits for a line after the wait.
     * TA3: section 4.7 #16a (reference at dwell expiry).
     */
    @Test
    fun referenceIsCapturedAtDwellExpiry_notAtRelease() = runTest {
        val e = Env(this)
        e.scrollAwayAndSettle()
        adv(2_000)
        e.active = 6 // the lyric advanced during the dwell
        e.machine.dispatch(VerseEvent.ActiveIndexChanged)
        assertEquals(VersePhase.DWELL, e.phase)
        adv(2_000) // expiry: reference = 6
        assertEquals(VersePhase.AWAIT_LINE, e.phase)
        assertEquals(6, e.machine.state.referenceIndex)
        assertTrue("no glide yet", e.effects.log.isEmpty())
        e.active = 7
        e.machine.dispatch(VerseEvent.ActiveIndexChanged)
        assertEquals(VersePhase.GLIDE_BACK, e.phase)
    }

    /**
     * Across a long instrumental the CEILING returns, measured from SETTLE: 15 s after the settle, not the dwell expiry.
     *
     * TA1: no line change ever arrives; AWAIT_LINE holds at 14,999 ms and the glide fires at 15,000 ms from the settle.
     * TA2: across a long instrumental the verse still returns, fifteen seconds after the listener stopped.
     * TA3: section 4.7 #16b (ceiling measured from settle).
     */
    @Test
    fun ceilingReturnsAcrossLongInstrumental_fromSettle() = runTest {
        val e = Env(this)
        e.scrollAwayAndSettle()
        adv(14_999)
        assertEquals(VersePhase.AWAIT_LINE, e.phase)
        adv(1)
        assertEquals(VersePhase.GLIDE_BACK, e.phase)
        assertEquals(listOf("glide(true)"), e.effects.log)
    }

    /**
     * The ceiling runs from settle, not from the finger-up: a 6 s fling pushes the return out by 6 s.
     *
     * TA1: after a pointer up with a fling, 6 s pass in SETTLING with no timer; the ceiling then fires 15 s after the settle, not the release.
     * TA2: a long fling does not shorten the time the listener is given to read where it landed.
     * TA3: section 4.7 #16b and "a fling is not a settle".
     */
    @Test
    fun ceilingStartsAtSettle_notAtPointerUp() = runTest {
        val e = Env(this)
        e.inView = false
        e.machine.dispatch(VerseEvent.PointerDown)
        e.machine.dispatch(VerseEvent.PointerUp(scrolling = true))
        adv(6_000) // the fling is still running: no timer yet
        assertEquals(VersePhase.SETTLING, e.phase)
        e.machine.dispatch(VerseEvent.ScrollSettled)
        adv(14_999)
        assertEquals(VersePhase.AWAIT_LINE, e.phase)
        adv(1)
        assertEquals(VersePhase.GLIDE_BACK, e.phase)
    }

    /**
     * A finger down during the dwell cancels both timers; nothing fires afterwards, and the NEXT settle restarts both from zero.
     *
     * TA1: a pointer down at 3 s of the dwell cancels both timers (nothing fires in 60 s); the next release and settle restart a full 4 s dwell.
     * TA2: resting a thumb on the verse pauses the return; lifting it starts a fresh wait.
     * TA3: section 4.7 "a resting thumb suspends dwell and ceiling" and #16g (ceiling restarts at the next settle).
     */
    @Test
    fun pointerDownCancelsTimers_nextSettleRestartsThem() = runTest {
        val e = Env(this)
        e.scrollAwayAndSettle()
        adv(3_000)
        e.machine.dispatch(VerseEvent.PointerDown)
        assertEquals(VersePhase.TOUCHED, e.phase)
        adv(60_000)
        assertEquals("a resting thumb suspends dwell and ceiling", VersePhase.TOUCHED, e.phase)
        e.machine.dispatch(VerseEvent.PointerUp(scrolling = true))
        e.machine.dispatch(VerseEvent.ScrollSettled)
        assertEquals(VersePhase.DWELL, e.phase)
        adv(3_999)
        assertEquals(VersePhase.DWELL, e.phase)
        adv(1)
        assertEquals(VersePhase.AWAIT_LINE, e.phase)
    }

    /**
     * Q9: a tap on a scrolled-away verse returns at once, and the pending timers never fire afterwards.
     *
     * TA1: a tap (down, up without scroll) one second into the dwell yields GLIDE_BACK with one animated glide, then, after the glide completes, 60 s pass with no further effect.
     * TA2: tapping a scrolled-away verse brings it back at once, and nothing fires again afterwards.
     * TA3: Q9 (the tap-return) and #16c (timers cancelled).
     */
    @Test
    fun tapReturn_isImmediate_andTimersStayDead() = runTest {
        val e = Env(this)
        e.scrollAwayAndSettle()
        adv(1_000)
        e.machine.dispatch(VerseEvent.PointerDown)
        e.machine.dispatch(VerseEvent.PointerUp(scrolling = false))
        assertEquals(VersePhase.GLIDE_BACK, e.phase)
        assertEquals(listOf("glide(true)"), e.effects.log)
        e.machine.onGlideCompleted()
        adv(60_000)
        assertEquals(VersePhase.TRACKING, e.phase)
        assertEquals("no timer fired after the tap-return", listOf("glide(true)"), e.effects.log)
    }

    /**
     * A seek release cancels the wait and returns to TRACKING with a (retargeting) follow.
     *
     * TA1: a seek release one second into the dwell yields TRACKING with exactly cancelGlide and an animated follow, and nothing in the following 60 s.
     * TA2: after the listener moves the seek bar the verse goes to the new line and waits for nothing.
     * TA3: section 4.7 "any / seek released" and the Ergonomicus zone read.
     */
    @Test
    fun seekRelease_cancelsTimers() = runTest {
        val e = Env(this)
        e.scrollAwayAndSettle()
        adv(1_000)
        e.machine.dispatch(VerseEvent.SeekReleased)
        assertEquals(VersePhase.TRACKING, e.phase)
        adv(60_000)
        assertEquals(VersePhase.TRACKING, e.phase)
        assertEquals(listOf("cancelGlide", "follow(true)"), e.effects.log)
    }

    /**
     * The guard on a verse that is still in view returns to TRACKING at settle with NO timer at all.
     *
     * TA1: a release and settle with the active group in view yields TRACKING with exactly one follow, and no timer in the following 60 s.
     * TA2: a verse still showing the line being sung needs no wait to come back.
     * TA3: section 4.7 DWELL-entry guard.
     */
    @Test
    fun settleWithActiveInView_startsNoTimer() = runTest {
        val e = Env(this)
        e.inView = true
        e.machine.dispatch(VerseEvent.PointerDown)
        e.machine.dispatch(VerseEvent.PointerUp(scrolling = true))
        e.machine.dispatch(VerseEvent.ScrollSettled)
        assertEquals(VersePhase.TRACKING, e.phase)
        adv(60_000)
        assertEquals(listOf("follow(true)"), e.effects.log)
    }

    /**
     * The machine publishes when each running timer fires (the harness countdown) and clears it on expiry or cancel.
     *
     * TA1: with an injected clock, a settle away from "now" publishes dwell = clock + 4,000 and ceiling = clock + 15,000; after 4 s the dwell's deadline is cleared and the ceiling's kept; a pointer down clears the ceiling's.
     * TA2: the Regent watching the harness sees a truthful countdown that disappears when the wait ends or is cancelled.
     * TA3: the harness readout of section 13.3 (machine phase and timers); the deadlines are read by no production code.
     */
    @Test
    fun deadlines_arePublished_andCleared() = runTest {
        var clock = 1_000L
        val effects = Recorder()
        val machine = VerseMachine(
            scope = backgroundScope,
            contextProvider = { VerseContext(true, 5, false, reduceMotion = false, dwellMs = 4_000, ceilingMs = 15_000) },
            effects = effects,
            clockMs = { clock },
        )
        assertEquals(VerseMachine.NO_DEADLINE, machine.dwellDeadlineMs)
        machine.dispatch(VerseEvent.PointerDown)
        machine.dispatch(VerseEvent.PointerUp(scrolling = true))
        machine.dispatch(VerseEvent.ScrollSettled)
        assertEquals(5_000L, machine.dwellDeadlineMs)
        assertEquals(16_000L, machine.ceilingDeadlineMs)
        adv(4_000)
        assertEquals("the dwell's deadline clears when it fires", VerseMachine.NO_DEADLINE, machine.dwellDeadlineMs)
        assertEquals(16_000L, machine.ceilingDeadlineMs)
        machine.dispatch(VerseEvent.PointerDown)
        assertEquals("a touch cancels the ceiling's deadline", VerseMachine.NO_DEADLINE, machine.ceilingDeadlineMs)
    }
}

