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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G4a CURE PASS (K3, R1, R9, R10) -- `SurgeMarkers.onTick` under virtual time. Every call
 * is handed its dt; no clock is read. The harness keeps the screen's dispatch counter so a test says `dispatch(-1)`.
 *
 * TA2: a track change (natural, skipped, or media-key) winds the picture up once; a skip back from a stopped session
 * spins it backward; a queue edit or a shuffle with the same track does nothing; a restart whips and never surges.
 * TA3: R1, R9 (a prewarm followed by its crossfade kicks ONCE), the identity rule, the dispatch window, the announcement
 * lapse, R10's restart. NOT covered: the engine's real snapshots (the device leg).
 */
class SurgeMarkersTest {

    private val dt = 1f / 60f

    private class H(entry: Long = 103L, var index: Int = 3, var size: Int = 10) {
        val m = SurgeMarkers()
        var entry = entry
        var dispatchCount = 0
        var dispatchDir = 1
        var restarts = 0
        var sessionActive = true
        var seeking = false
        var restartCount = 0
        var kicks = ArrayList<Int>()

        fun dispatch(dir: Int) { dispatchCount++; dispatchDir = dir }

        fun tick(dt: Float = 1f / 60f, pre: Boolean = false, cross: Boolean = false, start: Boolean = false): Int {
            val k = m.onTick(dt, pre, cross, start, sessionActive, seeking, entry, index, size, dispatchCount, dispatchDir, restartCount)
            if (m.restart) restarts++
            if (k != 0) kicks.add(k)
            return k
        }

        fun ticks(n: Int, dt: Float = 1f / 60f, pre: Boolean = false, cross: Boolean = false, start: Boolean = false): Int = (0 until n).sumOf { tick(dt, pre, cross, start) }

        /** The current entry becomes [id] at index [i] (a track change). */
        fun change(id: Long, i: Int) { entry = id; index = i }
    }

    private fun primed(entry: Long = 103L, index: Int = 3, size: Int = 10) = H(entry, index, size).also { it.tick() }

    /** TA1: the FIRST tick only records, even with every input raised and a restart-shaped dispatch; `reset()` restores that. */
    @Test
    fun theFirstTickOnlyRecords_andResetRestoresIt() {
        val h = H()
        assertEquals(0, h.tick(pre = true, cross = true, start = true))
        assertFalse(h.m.restart)
        assertEquals("steady is no edge", 0, h.tick(pre = true, cross = true, start = true))
        h.m.reset()
        assertEquals(0, h.tick())
        assertEquals(1, h.tick(pre = true))
    }

    /** TA1: prewarm ENTERING kicks +1 once; holding it and leaving it are 0; a re-opening inside the announcement is the same change (kicks again only after the 3 s lapse: see the seek test). */
    @Test
    fun prewarmEntryKicksOnceOnTheEdge() {
        val h = primed()
        assertEquals(1, h.tick(pre = true))
        assertEquals(0, h.ticks(30, pre = true))
        assertEquals(0, h.tick())
        assertEquals("re-opened at once (a seek, a withdrawn prewarm) is the same change", 0, h.tick(pre = true))
    }

    /** TA1 (R9): a crossfade with NO prewarm kicks alone, once, on its edge. */
    @Test
    fun aCrossfadeWithNoPrewarmKicksAlone() {
        val h = primed()
        assertEquals(1, h.tick(cross = true))
        assertEquals(0, h.ticks(30, cross = true))
        assertEquals(0, h.tick())
    }

    /** TA1 (R9, inverts the old defect pin): a prewarm FOLLOWED by its crossfade kicks ONCE: the crossfade edge of an announced change adds nothing. */
    @Test
    fun aPrewarmThenItsCrossfadeKicksOnce() {
        val h = primed()
        assertEquals(1, h.tick(pre = true))
        assertEquals(0, h.ticks(120, pre = true))
        assertEquals("the crossfade edge is the same change", 0, h.tick(pre = true, cross = true))
        assertEquals(0, h.ticks(60, pre = true, cross = true))
        h.change(104L, 4)
        assertEquals("and the change itself, announced, is consumed silently", 0, h.tick(cross = true))
        assertEquals(listOf(1), h.kicks)
    }

    /** TA1: a cold start kicks +1 on its edge; the entry it resolves to arrives announced (0). */
    @Test
    fun coldStartKicksOnce_andItsOwnIdentityChangeIsAnnounced() {
        val h = primed(entry = 103L, index = 3)
        assertEquals(1, h.tick(start = true))
        assertEquals(0, h.ticks(60, start = true))
        h.change(105L, 5)
        assertEquals(0, h.tick())
        assertEquals(0, h.ticks(10))
    }

    /** TA1 (identity): a queue edit or a shuffle toggle (the SAME entryId at a moved index, any size) kicks 0, forward or back. */
    @Test
    fun aQueueEditOrShuffleWithTheSameTrackKicksNothing() {
        val h = primed(103L, 3, 10)
        h.index = 2; h.size = 9           // a track above removed
        assertEquals(0, h.tick())
        h.index = 7                       // a shuffle toggle reorders
        assertEquals(0, h.tick())
        h.index = 0; h.size = 3
        assertEquals(0, h.tick())
        assertEquals(0, h.ticks(120))
    }

    /** TA1 (identity): an identity change with no marker and no dispatch kicks by the index delta: forward, back, a jump, the wrap; two tracks read plainly. */
    @Test
    fun anIdentityChangeWithNoMarkerKicksByTheIndexDelta() {
        fun go(from: Int, to: Int, size: Int): Int {
            val h = primed(100L + from, from, size)
            h.change(100L + to + 50, to)
            return h.tick()
        }
        assertEquals(1, go(3, 4, 10))
        assertEquals(-1, go(4, 3, 10))
        assertEquals(1, go(3, 7, 10))
        assertEquals(-1, go(7, 3, 10))
        assertEquals("last to first, forward", 1, go(9, 0, 10))
        assertEquals("first to last, backward", -1, go(0, 9, 10))
        assertEquals(-1, go(0, 2, 3))
        assertEquals(1, go(2, 0, 3))
        assertEquals(1, go(0, 1, 2))
        assertEquals(-1, go(1, 0, 2))
        val none = primed(-1L, -1, 0)
        none.change(105L, 5)
        assertEquals("a queue appears: no previous identity", 0, none.tick())
    }

    /** TA1 (identity): the direction comes from the DISPATCH when present (a jump whose delta reads the other way; a 2-track wrap forward), else from the delta. */
    @Test
    fun theDirectionComesFromTheDispatchWhenPresent() {
        val back = primed(103L, 3, 10)
        back.dispatch(-1)
        back.change(110L, 8)              // the delta alone would read forward
        assertEquals(-1, back.tick())

        val earlier = primed(103L, 3, 10)
        earlier.dispatch(1)
        earlier.ticks(30)                 // the dispatch precedes the change by half a second
        earlier.change(104L, 2)           // the delta alone would read backward
        assertEquals(1, earlier.tick())

        val two = primed(200L, 1, 2)
        two.dispatch(1)
        two.change(199L, 0)               // a 2-track wrap forward: the delta reads backward
        assertEquals(1, two.tick())

        val noDispatch = primed(200L, 1, 2)
        noDispatch.change(199L, 0)
        assertEquals("without the dispatch the 2-track wrap reads by the delta (stated residue)", -1, noDispatch.tick())
    }

    /** TA1: a skip back from a STOPPED session: the `starting` marker plus a backward dispatch kicks -1 (and the dispatch is consumed: no restart follows). */
    @Test
    fun aSkipBackFromAStoppedSessionSpinsBackward() {
        val h = primed()
        h.dispatch(-1)
        assertEquals(-1, h.tick(start = true))
        h.ticks(300, start = true)
        h.change(102L, 2)
        h.ticks(300)
        assertEquals(listOf(-1), h.kicks)
        assertEquals(0, h.restarts)
    }

    /** TA1 (suppression): a skip dispatched inside an announced window (a prewarm that surged long ago) is a NEW change and surges. */
    @Test
    fun aDispatchedSkipInsideAnAnnouncedWindowStillSurges() {
        val h = primed()
        assertEquals(1, h.tick(pre = true))
        h.ticks(90, pre = true)
        h.dispatch(1)
        h.change(104L, 4)
        assertEquals("a pager skip is always a new change", 1, h.tick(pre = true))
        val back = primed()
        back.tick(pre = true)
        back.ticks(90, pre = true)
        back.dispatch(-1)
        back.change(102L, 2)
        assertEquals(-1, back.tick(pre = true))
        assertEquals(0, back.restarts)
    }

    /** TA1 (suppression): an announced change with NO dispatch (the natural advance its prewarm announced) is consumed silently, once; the next unannounced change then kicks. */
    @Test
    fun anAnnouncedChangeIsConsumedSilentlyOnce() {
        val h = primed()
        assertEquals(1, h.tick(pre = true))
        h.ticks(30, pre = true)
        h.change(104L, 4)
        assertEquals(0, h.tick(pre = true))
        assertEquals(0, h.ticks(30))
        h.change(105L, 5)
        assertEquals("the announcement was spent", 1, h.tick())
    }

    /** TA1 (suppression): an announcement LAPSES after 3 s of every marker quiet: at 2.5 s the change is still the announced one (0), at 3.5 s it is a fresh change (kick). */
    @Test
    fun anAnnouncementLapsesAfterThreeSecondsOfQuiet() {
        assertEquals(3f, SurgeMarkers.ANNOUNCE_LAPSE_S, 0f)
        for ((quiet, want) in listOf(25 to 0, 35 to 1)) {
            val h = primed()
            assertEquals(1, h.tick(pre = true))
            h.ticks(quiet, dt = 0.1f)
            h.change(104L, 4)
            assertEquals("after ${quiet / 10.0} s of quiet", want, h.tick(dt = 0.1f))
        }
    }

    /** TA1: a dispatch names its direction for 2.5 s only: after that an unannounced identity change reads the delta. */
    @Test
    fun theDispatchWindowExpires() {
        assertEquals(2.5f, SurgeMarkers.DISPATCH_WINDOW_S, 0f)
        val h = primed()
        h.dispatch(1)
        h.ticks(31, dt = 0.1f)            // 3.1 s later, not answered (a forward dispatch never restarts)
        h.change(102L, 2)
        assertEquals(-1, h.tick())
    }

    /**
     * TA1 (R10 restart): a backward dispatch with no identity change and no marker within 0.8 s sets `restart` for ONE
     *   tick (about 0.8 s after the dispatch), and kicks nothing, ever.
     */
    @Test
    fun aBackwardDispatchThatNothingAnswersIsARestart() {
        assertEquals(0.8f, SurgeMarkers.RESTART_WAIT_S, 0f)
        val h = primed()
        h.dispatch(-1)
        var at = -1
        for (i in 1..120) {
            h.tick()
            if (h.m.restart && at < 0) at = i
            if (i < 45) assertFalse("not before 0.75 s: tick $i", h.m.restart)
        }
        assertTrue("restart near 0.8 s: tick $at", at in 46..52)
        assertEquals("one tick only", 1, h.restarts)
        assertTrue("a restart never surges: ${h.kicks}", h.kicks.isEmpty())
    }

    /** TA1 (R10): a REAL skip back that changes identity within 0.8 s is a surge, not a whip; a forward dispatch never restarts. */
    @Test
    fun aRealSkipBackDoesNotWhip_andAForwardDispatchNeverRestarts() {
        val h = primed()
        h.dispatch(-1)
        h.ticks(20)
        h.change(102L, 2)
        assertEquals(-1, h.tick())
        h.ticks(200)
        assertEquals(0, h.restarts)

        val f = primed()
        f.dispatch(1)
        f.ticks(200)
        assertEquals(0, f.restarts)
        assertTrue(f.kicks.isEmpty())
    }

    /** TA1: nothing changing is silent: a long run, a queue growing, a REFUSED skip (no identity changes), and a queue vanishing and returning. */
    @Test
    fun nothingChanging_orARefusedSkip_isSilent() {
        val h = primed()
        assertEquals(0, h.ticks(400))
        h.size = 12
        assertEquals(0, h.ticks(10))
        val r = primed(109L, 9, 10)
        r.dispatch(1)                      // a pager skip refused at the last track: the dispatch is counted by the screen only when it dispatches
        assertEquals(0, r.ticks(300))
        val q = primed()
        q.change(-1L, -1)
        assertEquals(0, q.ticks(5))
        q.change(104L, 4)
        assertEquals("a queue returning is no identity change", 0, q.tick())
    }

    // ---- ONE CHANGE, ONE SURGE (the Errant's P1) ----

    /** TA1 (one change, one surge): prewarm, then starting (the regime-break), then the identity change: exactly ONE kick. */
    @Test
    fun prewarmThenStartingThenTheIdentityChangeKicksOnce() {
        val h = primed()
        assertEquals(1, h.tick(pre = true))
        assertEquals("starting is the same change", 0, h.tick(pre = true, start = true))
        assertEquals(0, h.ticks(60, start = true))
        h.change(104L, 4)
        assertEquals(0, h.tick())
        h.ticks(300)
        assertEquals(listOf(1), h.kicks)
    }

    /** TA1: an identity change by a backward dispatch, THEN starting: exactly -1, never followed by +1. */
    @Test
    fun aBackwardIdentityChangeThenStartingKicksMinusOneOnly() {
        val h = primed()
        h.dispatch(-1)
        h.change(102L, 2)
        assertEquals(-1, h.tick())
        assertEquals("the start that follows is the same change", 0, h.tick(start = true))
        h.ticks(120, start = true)
        h.ticks(300)
        assertEquals(listOf(-1), h.kicks)
        assertEquals(0, h.restarts)
    }

    /** TA1: starting, THEN the identity: one kick. */
    @Test
    fun startingThenTheIdentityKicksOnce() {
        val h = primed()
        assertEquals(1, h.tick(start = true))
        h.ticks(30, start = true)
        h.change(104L, 4)
        h.ticks(10)
        assertEquals(listOf(1), h.kicks)
    }

    /** TA1: the HERETICAL cold start (`sessionActive` rises with NO `starting`) kicks once; a resume from pause (`sessionActive` stays true) kicks 0; USB's starting with the rise kicks once, not twice. */
    @Test
    fun aSessionRisingIsAColdStart_aResumeIsNot() {
        val her = H().also { it.sessionActive = false; it.tick() }
        her.ticks(30)
        her.sessionActive = true
        assertEquals(1, her.tick())
        assertEquals(0, her.ticks(300))
        assertEquals(listOf(1), her.kicks)

        val resume = primed()
        assertEquals("a pause and a resume never move sessionActive", 0, resume.ticks(600))
        assertTrue(resume.kicks.isEmpty())

        val usb = H().also { it.sessionActive = false; it.tick() }
        usb.sessionActive = true
        assertEquals(1, usb.tick(start = true))
        usb.ticks(60, start = true)
        assertEquals(listOf(1), usb.kicks)
    }

    /**
     * TA1 (seek re-entry): a prewarm opening and closing again and again WHILE seeking kicks 0; once the seek is over,
     *   a re-opened prewarm after a withdrawn one kicks only after the 3 s lapse (inside it, it is the same change: 0), and
     *   after the lapse it kicks (R1's accepted false surge, pinned as such).
     */
    @Test
    fun aSeekReopeningThePrewarmKicksNothing_untilTheLapse() {
        val s = primed()
        s.seeking = true
        repeat(5) {
            assertEquals(0, s.tick(pre = true))
            s.ticks(10, pre = true)
            assertEquals(0, s.tick())
            s.ticks(10)
        }
        assertTrue(s.kicks.isEmpty())

        val h = primed()
        assertEquals(1, h.tick(pre = true))
        h.ticks(10, pre = true)
        h.ticks(20, dt = 0.1f)                         // 2 s quiet: inside the lapse
        assertEquals("a re-opened prewarm inside the lapse is the same change", 0, h.tick(pre = true))
        h.ticks(5, pre = true)
        h.ticks(40, dt = 0.1f)                         // 4 s quiet: the announcement lapsed
        assertEquals("after the lapse a re-opened prewarm kicks (R1, accepted)", 1, h.tick(pre = true))
        assertEquals(listOf(1, 1), h.kicks)
    }

    /** TA1: after a kicked change, the NEXT change's prewarm (a later, separate opening after the lapse) kicks; and an unannounced identity change marks its own change announced (a prewarm right after it adds nothing). */
    @Test
    fun theNextChangesPrewarmKicks_andAKickedIdentityChangeAnnouncesItself() {
        val h = primed()
        assertEquals(1, h.tick(pre = true))
        h.ticks(30, pre = true)
        h.change(104L, 4)
        assertEquals(0, h.tick())
        h.ticks(50, dt = 0.1f)
        assertEquals(1, h.tick(pre = true))
        assertEquals(listOf(1, 1), h.kicks)

        val id = primed()
        id.change(104L, 4)
        assertEquals(1, id.tick())
        assertEquals("the change was kicked: its prewarm is the same change", 0, id.tick(pre = true))
        assertEquals(0, id.tick(pre = true, cross = true))
    }

    /** TA1 (repeat-one): a `restartCount` bump sets `restart` for exactly one tick, kicks nothing, needs no dispatch. */
    @Test
    fun aRestartCountBumpIsARestartForOneTick() {
        val h = primed()
        h.ticks(10)
        h.restartCount++
        assertEquals(0, h.tick())
        assertTrue(h.m.restart)
        assertEquals(1, h.restarts)
        h.ticks(300)
        assertEquals("one tick only", 1, h.restarts)
        h.restartCount++
        h.tick()
        assertEquals(2, h.restarts)
        assertTrue(h.kicks.isEmpty())
    }
}
