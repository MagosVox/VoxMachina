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

import com.voxmachinaaudio.player.ui.verse.VerseEffect.CancelGlide
import com.voxmachinaaudio.player.ui.verse.VerseEffect.CancelTimers
import com.voxmachinaaudio.player.ui.verse.VerseEffect.Follow
import com.voxmachinaaudio.player.ui.verse.VerseEffect.Glide
import com.voxmachinaaudio.player.ui.verse.VerseEffect.StartCeiling
import com.voxmachinaaudio.player.ui.verse.VerseEffect.StartDwell
import com.voxmachinaaudio.player.ui.verse.VersePhase.AWAIT_LINE
import com.voxmachinaaudio.player.ui.verse.VersePhase.DWELL
import com.voxmachinaaudio.player.ui.verse.VersePhase.GLIDE_BACK
import com.voxmachinaaudio.player.ui.verse.VersePhase.SETTLING
import com.voxmachinaaudio.player.ui.verse.VersePhase.TOUCHED
import com.voxmachinaaudio.player.ui.verse.VersePhase.TRACKING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure section 4.7 reducer, row by row (Rite of the Inscribed Verse, G1-S (f)). No clock:
 * each test hands `VerseReducer.reduce` one state, one event and one context, and asserts the
 * next state and the effects. The timers' behaviour in virtual time is `VerseMachineTest`.
 *
 * Attestations are per test, in the `TA1 / TA2 / TA3` order of `Doctrine/test_attestation_charter.md`
 * (Logis F10). Common to all: the FIGURES (dwell 4 s, ceiling 15 s) are parameters here, ratified
 * at G3 on device; nothing in this file ratifies them, and no list or pointer plumbing is attested.
 */
class VerseReducerTest {

    private fun st(
        phase: VersePhase,
        touchedFrom: VersePhase? = null,
        reference: Int = VerseState.NO_REFERENCE,
    ) = VerseState(phase, touchedFrom, reference)

    private fun ctx(
        synced: Boolean = true,
        active: Int = 5,
        inView: Boolean = true,
        reduceMotion: Boolean = false,
        dwell: Long = 4_000L,
        ceiling: Long = 15_000L,
    ) = VerseContext(synced, active, inView, reduceMotion, dwell, ceiling)

    private fun step(state: VerseState, event: VerseEvent, c: VerseContext = ctx()) =
        VerseReducer.reduce(state, event, c)

    // ── TRACKING ────────────────────────────────────────────────────────────────────────────

    /**
     * Row: TRACKING + pointer down -> TOUCHED (entered from TRACKING).
     *
     * TA1: a TRACKING state + PointerDown yields TOUCHED with touchedFrom = TRACKING and exactly one effect, CancelTimers.
     * TA2: putting a finger on a tracking verse pauses it at once; nothing else moves.
     * TA3: section 4.7 row "TRACKING / pointer down / TOUCHED".
     */
    @Test
    fun tracking_pointerDown_touched() {
        val t = step(st(TRACKING), VerseEvent.PointerDown)
        assertEquals(st(TOUCHED, touchedFrom = TRACKING), t.state)
        assertEquals(listOf(CancelTimers), t.effects)
    }

    /**
     * Row (implicit): TRACKING + active index changed -> stays, follows (animated).
     *
     * TA1: TRACKING + ActiveIndexChanged stays TRACKING and asks for exactly one animated Follow.
     * TA2: while the listener is not touching, the verse glides to each new line as it is sung.
     * TA3: section 4.7 tracking row (the follow); #16f is the GLIDE_BACK variant, not this one.
     */
    @Test
    fun tracking_activeIndexChanged_follows() {
        val t = step(st(TRACKING), VerseEvent.ActiveIndexChanged)
        assertEquals(st(TRACKING), t.state)
        assertEquals(listOf(Follow(animated = true)), t.effects)
    }

    // ── TOUCHED ─────────────────────────────────────────────────────────────────────────────

    /**
     * Row: TOUCHED + pointer up while scrolling -> SETTLING (a Cancel is delivered as the same up).
     *
     * TA1: TOUCHED + PointerUp(scrolling = true) yields SETTLING with touchedFrom cleared and no effect.
     * TA2: letting go of a flick is not the end of the move: the verse does not yet decide where to rest.
     * TA3: section 4.7 "a fling is not a settle" (Logis #16d); the settle is a separate event.
     */
    @Test
    fun touched_pointerUpScrolling_settling() {
        val t = step(st(TOUCHED, touchedFrom = TRACKING), VerseEvent.PointerUp(scrolling = true))
        assertEquals(st(SETTLING), t.state)
        assertTrue(t.effects.isEmpty())
    }

    /**
     * Row: TOUCHED(from TRACKING) + up not scrolling + active in view -> the guard returns TRACKING (the stray tap; Q10 (b)).
     *
     * TA1: TOUCHED(from TRACKING) + PointerUp(not scrolling) with the active group in view yields TRACKING and one Follow.
     * TA2: a stray tap on a verse that still shows the line being sung changes nothing the listener can see.
     * TA3: section 4.7 DWELL-entry guard, "in view returns to TRACKING" (absorbs the stray tap and Q10 b).
     */
    @Test
    fun touchedFromTracking_tapActiveInView_guardTracking() {
        val t = step(st(TOUCHED, touchedFrom = TRACKING), VerseEvent.PointerUp(false), ctx(inView = true))
        assertEquals(st(TRACKING), t.state)
        assertEquals(listOf(Follow(true)), t.effects)
    }

    /**
     * Row: TOUCHED(from TRACKING) + up not scrolling + active out of view -> the guard starts the DWELL, ceiling from the same settle.
     *
     * TA1: the same release with the active group out of view yields DWELL with StartDwell(111) and StartCeiling(222), the context's own figures.
     * TA2: a verse the listener held away from "now" starts its wait to return when they let go.
     * TA3: section 4.7 guard (dwell entry) and #16b (ceiling measured from the same settle); the figures are parameters.
     */
    @Test
    fun touchedFromTracking_holdActiveOutOfView_guardDwell() {
        val t = step(st(TOUCHED, touchedFrom = TRACKING), VerseEvent.PointerUp(false), ctx(inView = false, dwell = 111, ceiling = 222))
        assertEquals(st(DWELL), t.state)
        assertEquals(listOf(StartDwell(111), StartCeiling(222)), t.effects)
    }

    /**
     * Row: TOUCHED(from SETTLING) + up not scrolling -> the same one guard (both outcomes).
     *
     * TA1: TOUCHED(from SETTLING) + a tap gives TRACKING with the active in view and DWELL out of view: the same guard.
     * TA2: touching a coasting verse to stop it and lifting returns or waits exactly as a hold does.
     * TA3: section 4.7 Reductor #2 (one guard, not three return paths).
     */
    @Test
    fun touchedFromSettling_tap_sameGuard() {
        val view = step(st(TOUCHED, touchedFrom = SETTLING), VerseEvent.PointerUp(false), ctx(inView = true))
        assertEquals(TRACKING, view.state.phase)
        val away = step(st(TOUCHED, touchedFrom = SETTLING), VerseEvent.PointerUp(false), ctx(inView = false))
        assertEquals(DWELL, away.state.phase)
    }

    /**
     * Row (Q9): TOUCHED entered from DWELL / AWAIT_LINE / GLIDE_BACK + a tap -> GLIDE_BACK (the tap returns to now); never a seek.
     *
     * TA1: TOUCHED entered from DWELL, AWAIT_LINE and GLIDE_BACK + a tap each yield GLIDE_BACK with CancelTimers then an animated Glide.
     * TA2: a tap on a verse that has been scrolled away takes it straight back to the line being sung.
     * TA3: Q9, ruled YES (the tap-return); a tap is never a seek.
     */
    @Test
    fun touchedFromDwellAwaitGlide_tap_glidesBack() {
        for (from in listOf(DWELL, AWAIT_LINE, GLIDE_BACK)) {
            val t = step(st(TOUCHED, touchedFrom = from), VerseEvent.PointerUp(false), ctx(inView = false))
            assertEquals("from $from", st(GLIDE_BACK), t.state)
            assertEquals("from $from", listOf(CancelTimers, Glide(true)), t.effects)
        }
    }

    /**
     * Row (Q9): a drag released while scrolling is NOT a tap, wherever TOUCHED was entered from.
     *
     * TA1: TOUCHED(from DWELL) + PointerUp(scrolling = true) yields SETTLING with no effect.
     * TA2: dragging a scrolled-away verse and letting go does not snap it back mid-flick.
     * TA3: Q9 (only a tap returns) read with section 4.7 settle ownership.
     */
    @Test
    fun touchedFromDwell_dragRelease_isSettlingNotTapReturn() {
        val t = step(st(TOUCHED, touchedFrom = DWELL), VerseEvent.PointerUp(scrolling = true))
        assertEquals(SETTLING, t.state.phase)
        assertTrue(t.effects.isEmpty())
    }

    // ── SETTLING ────────────────────────────────────────────────────────────────────────────

    /**
     * Row: SETTLING + settle -> the DWELL-entry guard, evaluated at SETTLE not at release (both outcomes).
     *
     * TA1: SETTLING + ScrollSettled yields DWELL (StartDwell 4000, StartCeiling 15000) out of view and TRACKING (one Follow) in view.
     * TA2: the verse decides where to rest only once it has stopped, not when the finger lifted.
     * TA3: section 4.7 "guard evaluated at settle, never at pointer up" and #16b.
     */
    @Test
    fun settling_settled_guardAtSettle() {
        val away = step(st(SETTLING), VerseEvent.ScrollSettled, ctx(inView = false))
        assertEquals(st(DWELL), away.state)
        assertEquals(listOf(StartDwell(4_000), StartCeiling(15_000)), away.effects)
        val near = step(st(SETTLING), VerseEvent.ScrollSettled, ctx(inView = true))
        assertEquals(st(TRACKING), near.state)
        assertEquals(listOf(Follow(true)), near.effects)
    }

    /**
     * Row (added at the Reductor fold): SETTLING + pointer down -> TOUCHED (the touch stops the fling).
     *
     * TA1: SETTLING + PointerDown yields TOUCHED with touchedFrom = SETTLING.
     * TA2: touching a coasting verse stops it and holds it.
     * TA3: section 4.7 row added at the Reductor fold.
     */
    @Test
    fun settling_pointerDown_touched() {
        val t = step(st(SETTLING), VerseEvent.PointerDown)
        assertEquals(st(TOUCHED, touchedFrom = SETTLING), t.state)
    }

    /**
     * A settle event outside SETTLING is inert (the list also settles after the machine's own glides).
     *
     * TA1: ScrollSettled in every phase but SETTLING leaves the state unchanged.
     * TA2: the list also settles after the machine's own glides; those settles must not restart a wait.
     * TA3: section 4.7 settle ownership (only SETTLING consumes it).
     */
    @Test
    fun settled_outsideSettling_inert() {
        for (p in listOf(TRACKING, TOUCHED, DWELL, AWAIT_LINE, GLIDE_BACK)) {
            assertEquals(p.name, st(p), step(st(p), VerseEvent.ScrollSettled).state)
        }
    }

    // ── DWELL ───────────────────────────────────────────────────────────────────────────────

    /**
     * Row: DWELL + pointer down -> TOUCHED; dwell and ceiling cancelled (a resting thumb suspends both).
     *
     * TA1: DWELL + PointerDown yields TOUCHED(from DWELL) with CancelTimers.
     * TA2: a resting thumb suspends the wait to return.
     * TA3: section 4.7 "a resting thumb suspends dwell and ceiling"; the ceiling restarts at the next settle (#16g).
     */
    @Test
    fun dwell_pointerDown_touchedCancelsTimers() {
        val t = step(st(DWELL), VerseEvent.PointerDown)
        assertEquals(st(TOUCHED, touchedFrom = DWELL), t.state)
        assertEquals(listOf(CancelTimers), t.effects)
    }

    /**
     * Row: DWELL + dwell elapsed -> AWAIT_LINE with the reference index captured AT EXPIRY (not at release).
     *
     * TA1: DWELL + DwellElapsed with the active index 9 yields AWAIT_LINE with referenceIndex = 9.
     * TA2: the verse returns on the NEXT line change after the wait, not on one that was already coming.
     * TA3: section 4.7 #16a (reference captured at dwell expiry, not at release).
     */
    @Test
    fun dwell_dwellElapsed_awaitLineCapturesReferenceNow() {
        val t = step(st(DWELL), VerseEvent.DwellElapsed, ctx(active = 9))
        assertEquals(st(AWAIT_LINE, reference = 9), t.state)
    }

    // ── AWAIT_LINE ──────────────────────────────────────────────────────────────────────────

    /**
     * Row: AWAIT_LINE + active index == reference -> waits; active index != reference -> GLIDE_BACK.
     *
     * TA1: AWAIT_LINE(reference 9) + ActiveIndexChanged with index 9 stays with no effect; with index 10 yields GLIDE_BACK with CancelTimers, Glide.
     * TA2: the verse waits for a genuinely new line and then returns to it.
     * TA3: section 4.7 #16a.
     */
    @Test
    fun awaitLine_activeIndexChange_glidesBackOnlyWhenDifferent() {
        val same = step(st(AWAIT_LINE, reference = 9), VerseEvent.ActiveIndexChanged, ctx(active = 9))
        assertEquals(st(AWAIT_LINE, reference = 9), same.state)
        assertTrue(same.effects.isEmpty())
        val moved = step(st(AWAIT_LINE, reference = 9), VerseEvent.ActiveIndexChanged, ctx(active = 10))
        assertEquals(GLIDE_BACK, moved.state.phase)
        assertEquals(listOf(CancelTimers, Glide(true)), moved.effects)
    }

    /**
     * Row: AWAIT_LINE + ceiling elapsed -> GLIDE_BACK (release-to-return bounded by the ceiling, measured from settle).
     *
     * TA1: AWAIT_LINE + CeilingElapsed yields GLIDE_BACK with CancelTimers, Glide.
     * TA2: across a long instrumental the verse still comes back when the ceiling is reached.
     * TA3: section 4.7 #16b (release-to-return bounded by the ceiling, from settle).
     */
    @Test
    fun awaitLine_ceilingElapsed_glidesBack() {
        val t = step(st(AWAIT_LINE, reference = 9), VerseEvent.CeilingElapsed)
        assertEquals(GLIDE_BACK, t.state.phase)
        assertEquals(listOf(CancelTimers, Glide(true)), t.effects)
    }

    /**
     * A ceiling shorter than the dwell still bounds the return: DWELL + ceiling elapsed -> GLIDE_BACK.
     *
     * TA1: DWELL + CeilingElapsed (a ceiling shorter than the dwell) yields GLIDE_BACK.
     * TA2: a short ceiling still wins over a long dwell.
     * TA3: section 4.7 #16b.
     */
    @Test
    fun dwell_ceilingElapsed_glidesBack() {
        val t = step(st(DWELL), VerseEvent.CeilingElapsed)
        assertEquals(GLIDE_BACK, t.state.phase)
    }

    /**
     * Row: AWAIT_LINE + pointer down -> TOUCHED (the ceiling restarts at the next settle, declared).
     *
     * TA1: AWAIT_LINE + PointerDown yields TOUCHED(from AWAIT_LINE) with CancelTimers.
     * TA2: a touch during the wait cancels it, and the next lift starts a fresh one.
     * TA3: section 4.7 declared ceiling restart (#16g).
     */
    @Test
    fun awaitLine_pointerDown_touched() {
        val t = step(st(AWAIT_LINE, reference = 9), VerseEvent.PointerDown)
        assertEquals(st(TOUCHED, touchedFrom = AWAIT_LINE), t.state)
        assertEquals(listOf(CancelTimers), t.effects)
    }

    // ── GLIDE_BACK ──────────────────────────────────────────────────────────────────────────

    /**
     * Row: GLIDE_BACK + glide completes -> TRACKING.
     *
     * TA1: GLIDE_BACK + GlideCompleted yields TRACKING.
     * TA2: once the return glide has arrived, the verse follows the song again.
     * TA3: section 4.7 glide completion row.
     */
    @Test
    fun glideBack_completed_tracking() {
        assertEquals(st(TRACKING), step(st(GLIDE_BACK), VerseEvent.GlideCompleted).state)
    }

    /**
     * Row: GLIDE_BACK + the index advances mid-glide -> the glide RETARGETS (one effect, same phase).
     *
     * TA1: GLIDE_BACK + ActiveIndexChanged stays GLIDE_BACK with exactly one Glide effect.
     * TA2: if the song moves on mid-return, the glide lands on the new line, not the old one.
     * TA3: section 4.7 #16f (retarget).
     */
    @Test
    fun glideBack_activeIndexAdvances_retargets() {
        val t = step(st(GLIDE_BACK), VerseEvent.ActiveIndexChanged)
        assertEquals(st(GLIDE_BACK), t.state)
        assertEquals(listOf(Glide(true)), t.effects)
    }

    /**
     * Row: GLIDE_BACK + pointer down -> TOUCHED; the glide is cancelled (no counter-glide); the cancellation is the glide scope's own.
     *
     * TA1: GLIDE_BACK + PointerDown yields TOUCHED(from GLIDE_BACK) with CancelTimers, CancelGlide.
     * TA2: touching a returning verse stops it dead; it never fights the finger.
     * TA3: section 4.7 "no counter-glide"; #16e (the cancellation never reaches the machine).
     */
    @Test
    fun glideBack_pointerDown_touchedCancelsGlide() {
        val t = step(st(GLIDE_BACK), VerseEvent.PointerDown)
        assertEquals(st(TOUCHED, touchedFrom = GLIDE_BACK), t.state)
        assertEquals(listOf(CancelTimers, CancelGlide), t.effects)
    }

    /**
     * A glide-completed report outside GLIDE_BACK (an interrupted glide never reports; a stale one must not move the machine) is inert.
     *
     * TA1: GlideCompleted in every phase but GLIDE_BACK leaves the state unchanged.
     * TA2: a stale "arrived" report from an interrupted glide cannot move a verse the listener now holds.
     * TA3: section 4.7 #16e.
     */
    @Test
    fun glideCompleted_outsideGlideBack_inert() {
        for (p in listOf(TRACKING, TOUCHED, SETTLING, DWELL, AWAIT_LINE)) {
            assertEquals(p.name, st(p), step(st(p), VerseEvent.GlideCompleted).state)
        }
    }

    // ── any ─────────────────────────────────────────────────────────────────────────────────

    /**
     * Row: any phase but TOUCHED + seek released / tap-seek -> TRACKING; pause, dwell, ceiling cancelled; the glide follows (animated).
     *
     * TA1: in every phase but TOUCHED, SeekReleased yields TRACKING with CancelTimers, CancelGlide, an animated Follow, and clears touchedFrom and the reference.
     * TA2: after a seek the verse goes to the line the listener chose, whatever it was doing.
     * TA3: section 4.7 row "any / seek released / TRACKING" (Ergonomicus zone read); the TOUCHED exception is Q20, tested next.
     */
    @Test
    fun any_seekReleased_tracking() {
        for (p in VersePhase.entries.filter { it != TOUCHED }) {
            val t = step(st(p, touchedFrom = DWELL, reference = 3), VerseEvent.SeekReleased)
            assertEquals(p.name, st(TRACKING), t.state)
            assertEquals(p.name, listOf(CancelTimers, CancelGlide, Follow(true)), t.effects)
        }
    }

    /**
     * Row (amended, Q20): TOUCHED + seek released -> stays TOUCHED with touchedFrom = TRACKING, no effect; the pointer up then runs the normal settle path.
     *
     * TA1: TOUCHED(from DWELL) + SeekReleased stays TOUCHED with touchedFrom = TRACKING and no effect; the later drag release reaches SETTLING then the guard (DWELL out of view); a tap release reaches the guard directly (TRACKING in view).
     * TA2: releasing the seek bar while a thumb is on the verse does not make the verse jump under the thumb or lower its brightness; the verse settles when the thumb lifts.
     * TA3: section 4.7 last-paragraph discipline and the Q20 amendment of the "any / seek released" row (Ergonomicus F1; Logis F6).
     */
    @Test
    fun touched_seekReleased_staysTouched_thenSettlesThroughTheGuard() {
        val released = step(st(TOUCHED, touchedFrom = DWELL, reference = 3), VerseEvent.SeekReleased)
        assertEquals(st(TOUCHED, touchedFrom = TRACKING, reference = 3), released.state)
        assertTrue(released.effects.isEmpty())
        val dragged = step(released.state, VerseEvent.PointerUp(scrolling = true))
        assertEquals(SETTLING, dragged.state.phase)
        val guarded = step(dragged.state, VerseEvent.ScrollSettled, ctx(inView = false))
        assertEquals(st(DWELL), guarded.state)
        assertEquals(listOf(StartDwell(4_000), StartCeiling(15_000)), guarded.effects)
        val tapped = step(released.state, VerseEvent.PointerUp(scrolling = false), ctx(inView = true))
        assertEquals(st(TRACKING), tapped.state)
        assertEquals(listOf(Follow(true)), tapped.effects)
    }

    /**
     * Row: reduce-motion -> every glide is `scrollToItem` (animated=false) on every effect that moves the list.
     *
     * TA1: with reduceMotion in the context, six effect-producing events each carry animated = false.
     * TA2: with the system's reduce-motion on, the verse never glides; it jumps.
     * TA3: section 4.7 reduce-motion row (every glide is scrollToItem).
     */
    @Test
    fun reduceMotion_everyGlideIsInstant() {
        val rm = ctx(reduceMotion = true)
        assertEquals(listOf(Follow(false)), step(st(TRACKING), VerseEvent.ActiveIndexChanged, rm).effects)
        assertEquals(listOf(CancelTimers, Glide(false)), step(st(AWAIT_LINE, reference = 1), VerseEvent.CeilingElapsed, rm).effects)
        assertEquals(listOf(CancelTimers, Glide(false)), step(st(TOUCHED, touchedFrom = DWELL), VerseEvent.PointerUp(false), rm).effects)
        assertEquals(listOf(Glide(false)), step(st(GLIDE_BACK), VerseEvent.ActiveIndexChanged, rm).effects)
        assertEquals(listOf(Follow(false)), step(st(SETTLING), VerseEvent.ScrollSettled, rm.copy(activeGroupInView = true)).effects)
        assertEquals(listOf(CancelTimers, CancelGlide, Follow(false)), step(st(DWELL), VerseEvent.SeekReleased, rm).effects)
    }

    /**
     * INV-IV-6 (reducer half): an UNSYNCED text is never paced, paused or recentred; every event is inert.
     *
     * TA1: with synced = false, nine events in all six phases leave state and effects unchanged.
     * TA2: a text with no timing never pauses, waits or returns: it moves only by the listener's hand.
     * TA3: INV-IV-6, reducer half.
     */
    @Test
    fun unsynced_everyEvent_inert() {
        val u = ctx(synced = false)
        val events = listOf(
            VerseEvent.PointerDown, VerseEvent.PointerUp(true), VerseEvent.PointerUp(false), VerseEvent.ScrollSettled,
            VerseEvent.DwellElapsed, VerseEvent.CeilingElapsed, VerseEvent.ActiveIndexChanged, VerseEvent.GlideCompleted,
            VerseEvent.SeekReleased,
        )
        for (p in VersePhase.entries) for (e in events) {
            val t = step(st(p), e, u)
            assertEquals("$p x $e", st(p), t.state)
            assertTrue("$p x $e", t.effects.isEmpty())
        }
    }

    /**
     * Events that do not belong to the phase (a pointer up in TRACKING, a dwell in TRACKING) are inert.
     *
     * TA1: PointerUp, DwellElapsed and CeilingElapsed in TRACKING, and PointerDown in TOUCHED, change nothing.
     * TA2: a late timer or a duplicate touch cannot disturb a verse in the wrong phase.
     * TA3: section 4.7 table completeness (events belong to phases).
     */
    @Test
    fun strayEvents_inert() {
        assertEquals(st(TRACKING), step(st(TRACKING), VerseEvent.PointerUp(false)).state)
        assertEquals(st(TRACKING), step(st(TRACKING), VerseEvent.DwellElapsed).state)
        assertEquals(st(TRACKING), step(st(TRACKING), VerseEvent.CeilingElapsed).state)
        assertEquals(st(TOUCHED, touchedFrom = DWELL), step(st(TOUCHED, touchedFrom = DWELL), VerseEvent.PointerDown).state)
    }
}
