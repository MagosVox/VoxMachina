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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G3 fix pass -- the summoned controls' state holder and its timer
 * ([LuminousControlsState], [rememberLuminousControlsState]), RUN under virtual time.
 *
 * How it runs without a UI. The holder is plain Compose state and its timer is a handful of `LaunchedEffect`s with no
 * layout in them, so they need only the Compose RUNTIME: a real `Recomposer` and `Composition` over a no-op applier,
 * on the coroutine test scheduler (every `delay` is virtual, no sleeps), driven by a broadcast frame clock the test
 * ticks. That is the same machinery a Compose UI test uses beneath the UI. It proves the logic of the state machine;
 * it does NOT prove the screen's wiring of it (`LuminousWiringStructureTest`), the fade, or any gesture.
 *
 * Inputs the screen supplies, as the screen supplies them: `luminous` and `playing` are composition parameters (here
 * Compose state read in the content), the picker, the scrub and the taps are EVENTS (`onPickerOpenChanged`,
 * `onScrubChanged`, `toggleFromStage`, `summon`).
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LuminousControlsStateTest {

    private object NoApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }

    private class Harness(private val scope: TestScope) {
        var luminous by mutableStateOf(false)
        var playing by mutableStateOf(true)
        lateinit var s: LuminousControlsState
        private val clock = BroadcastFrameClock()
        private val recomposer = Recomposer(scope.coroutineContext)
        private val composition = Composition(NoApplier, recomposer)
        private var frame = 0L

        fun start() {
            scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
            composition.setContent { s = rememberLuminousControlsState(luminous = luminous, playing = playing) }
            pump()
        }

        /** Let the snapshot writes reach the recomposer, tick one frame, and run what that launched. */
        fun pump() {
            repeat(2) {
                Snapshot.sendApplyNotifications()
                scope.testScheduler.runCurrent()
                clock.sendFrame(++frame)
                scope.testScheduler.runCurrent()
            }
        }

        /** Pending events reach a frame first, then virtual time passes; the state writes the timers make are recomposed. */
        fun advance(ms: Long) {
            pump()   // an event written just before is recomposed (its effects re-keyed) at the next frame, before time passes
            scope.testScheduler.advanceTimeBy(ms)
            scope.testScheduler.runCurrent()
            pump()
        }

        fun stop() {
            composition.dispose()
            recomposer.cancel()
        }
    }

    private fun harness(body: Harness.() -> Unit) = runTest {
        val h = Harness(this)
        try {
            h.start()
            h.body()
        } finally {
            h.stop()
        }
    }

    /**
     * R68 C7: the entry hold-off reads the REAL clock (`System.nanoTime`, not the virtual one the timers run on), so a test that
     * taps the stage after an entry waits out [ENTRY_HOLD_OFF_MS] for real (about 0.4 s a test that needs it).
     */
    private fun pastEntryHoldOff() = Thread.sleep(ENTRY_HOLD_OFF_MS + 30)

    /**
     * TA1 (what tested): a stage tap within [ENTRY_HOLD_OFF_MS] of `summonOnEntry` does NOT hide the controls (a quick
     *   double tap on the entry chevron must not undo the entry summon); after the hold-off a tap hides them. A summon that
     *   is not the entry's (a swipe, a control touch) carries no hold-off: a tap hides at once. A tap while hidden always summons.
     * TA2 (user-observable): opening the immersive view with a fast double tap leaves the controls up.
     * TA3 (semantics): R68 C7, derived from the time of the entry summon (never a latched flag). NOT covered: the
     *   gesture that calls it.
     */
    @Test
    fun aStageTapWithinTheEntryHoldOffDoesNotHide_afterItDoes() {
        val s = LuminousControlsState()
        s.summonOnEntry()
        assertTrue(s.up)
        s.toggleFromStage()
        assertTrue("a tap within the hold-off does not hide", s.up)
        pastEntryHoldOff()
        s.toggleFromStage()
        assertFalse("after the hold-off a tap hides", s.up)
        s.toggleFromStage()
        assertTrue("a tap while hidden summons", s.up)

        val other = LuminousControlsState()
        other.summon()
        other.toggleFromStage()
        assertFalse("a summon that is not the entry's carries no hold-off", other.up)
    }

    /**
     * TA1 (what tested): outside LUMINOUS the controls are not up; entering LUMINOUS while playing summons them; they
     *   are still up at 3999 ms and hidden at 4000 ms (virtual time); leaving LUMINOUS hides them at once and a re-entry
     *   shows them again.
     * TA2 (user-observable): the controls appear when the immersive view opens and fade after four quiet seconds.
     * TA3 (semantics): L6, R5 (shown on entry), the 4 s hold. NOT covered: the 300 ms fade (the screen).
     */
    @Test
    fun entryShowsTheControls_andTheyHideAfterFourSeconds() = harness {
        assertFalse(s.up)
        luminous = true; pump()
        assertTrue("shown on entry", s.up)
        advance(3_999)
        assertTrue("still up one millisecond early", s.up)
        advance(1)
        assertFalse("hidden at 4 s", s.up)
        luminous = false; pump()
        assertFalse(s.up)
        luminous = true; pump()
        assertTrue("re-entry shows them again", s.up)
        luminous = false; pump()
        assertFalse("leaving clears the summon", s.up)
    }

    /**
     * TA1 (what tested): with the controls hidden, opening the picker or starting a scrub does NOT summon them, however
     *   long it lasts; with the controls up, an open picker (or a scrub) suspends the timer for any length of time
     *   (10 s here, nothing hides), and when it ends the 4 s window starts afresh (up at 3999 ms, hidden at 4000 ms).
     * TA2 (user-observable): a menu or a seek drag never pops the controls over the stage, and never lets them vanish
     *   under the finger; four quiet seconds after the menu closes they fade.
     * TA3 (semantics): R-b / the fix pass ("holds only suspend the timer, never summon, never force visible"). NOT
     *   covered: that the screen reports these events (the structural pin).
     */
    @Test
    fun pickerAndScrub_neverSummon_andSuspendTheTimerWhenUp() = harness {
        luminous = true; pump()
        advance(4_000)
        assertFalse(s.up)

        s.onPickerOpenChanged(true); advance(10_000)
        assertFalse("an open picker does not summon", s.up)
        s.onPickerOpenChanged(false); advance(10_000)
        assertFalse(s.up)
        s.onScrubChanged(true); advance(10_000)
        assertFalse("a scrub does not summon", s.up)
        s.onScrubChanged(false); advance(1_000)
        assertFalse(s.up)

        s.summon(); pump()
        assertTrue(s.up)
        s.onPickerOpenChanged(true); advance(10_000)
        assertTrue("the picker suspends the timer", s.up)
        s.onPickerOpenChanged(false); pump()
        advance(3_999)
        assertTrue("the window restarts when the picker closes", s.up)
        advance(1)
        assertFalse(s.up)

        s.summon(); pump()
        s.onScrubChanged(true); advance(10_000)
        assertTrue("a scrub suspends the timer", s.up)
        s.onScrubChanged(false); pump()
        advance(3_999)
        assertTrue(s.up)
        advance(1)
        assertFalse(s.up)
    }

    /**
     * TA1 (what tested): a stage tap while the controls are up hides them, WHATEVER holds apply: tested with playback
     *   paused (a hold), with the picker open and with a scrub in progress, each time the tap hides them and nothing
     *   re-summons them afterwards; a stage tap while hidden summons them.
     * TA2 (user-observable): "tap hides them" always: a listener can clear the controls off the stage at any moment.
     * TA3 (semantics): R-b (the Regent, 2026-11-12). Fabricator seam 6, resolved by ruling. NOT covered: the tap's
     *   hit-testing (the screen).
     */
    @Test
    fun aStageTapAlwaysHides_evenWhileHeld() = harness {
        luminous = true; pump()
        pastEntryHoldOff()
        s.toggleFromStage(); pump()
        assertFalse("up -> a tap hides (playing, no hold)", s.up)
        s.toggleFromStage(); pump()
        assertTrue("hidden -> a tap summons", s.up)

        playing = false; pump(); advance(10_000)
        assertTrue("paused holds them up", s.up)
        s.toggleFromStage(); advance(10_000)
        assertFalse("a tap hides them while paused", s.up)

        s.toggleFromStage(); advance(1_000)
        assertTrue(s.up)
        s.onPickerOpenChanged(true); advance(1_000)
        s.toggleFromStage(); advance(10_000)
        assertFalse("a tap hides them with the picker open", s.up)
        s.onPickerOpenChanged(false); advance(10_000)
        assertFalse("closing the picker does not re-summon", s.up)

        playing = true; pump()
        s.summon(); pump()
        s.onScrubChanged(true); advance(1_000)
        s.toggleFromStage(); advance(10_000)
        assertFalse("a tap hides them mid-scrub", s.up)
    }

    /**
     * TA1 (what tested): after a hidden, running LUMINOUS stay, pausing summons the controls ONCE, only after the pause
     *   has lasted 400 ms (not at 399 ms, up at 400 ms); a tap then hides them and no later tick, and no continuing
     *   pause, brings them back; while paused and up they stay up (the timer is suspended); a second running-to-paused
     *   edge (resume, then pause again) summons them again, once.
     * TA2 (user-observable): pausing brings the controls up so the listener can resume; they do not keep popping back
     *   after being dismissed.
     * TA3 (semantics): R4, the debounced pause edge. NOT covered: how `playing` is derived (the screen's session and
     *   pause flags).
     */
    @Test
    fun theDebouncedPauseEdgeSummonsOnce() = harness {
        luminous = true; pump()
        pastEntryHoldOff()
        advance(4_000)
        assertFalse(s.up)

        playing = false; pump()
        advance(399)
        assertFalse("not before the debounce", s.up)
        advance(1)
        assertTrue("the pause summons at 400 ms", s.up)
        advance(20_000)
        assertTrue("paused: held up", s.up)
        s.toggleFromStage(); advance(20_000)
        assertFalse("dismissed, and the continuing pause does not summon again", s.up)

        playing = true; pump()
        advance(1_000)
        assertFalse("resuming does not summon", s.up)
        playing = false; pump()
        advance(400)
        assertTrue("a second running-to-paused edge summons again", s.up)
    }

    /**
     * TA1 (what tested): a blink of the playing flag (running, paused for 300 ms, running again, as at a track
     *   boundary) does NOT summon the controls, and does not disarm the next real pause (which still summons after
     *   400 ms); entering LUMINOUS while already paused summons on entry (R5) but is not a pause EDGE (nothing
     *   re-summons after a tap hides them).
     * TA2 (user-observable): skipping tracks never flashes the controls; opening the immersive view on a paused song
     *   shows them once.
     * TA3 (semantics): R4 (the debounce requires a prior running state and a pause that persists). NOT covered: the
     *   real length of a boundary blink on a device.
     */
    @Test
    fun aBoundaryBlinkDoesNotSummon_andEntryWhilePausedIsNotAnEdge() = harness {
        luminous = true; pump()
        advance(4_000)
        assertFalse(s.up)
        playing = false; pump(); advance(300)
        playing = true; pump(); advance(1_000)
        assertFalse("a 300 ms blink does not summon", s.up)
        playing = false; pump(); advance(400)
        assertTrue("a real pause afterwards still summons", s.up)

        // A new stay, entered paused.
        luminous = false; pump()
        assertFalse(s.up)
        luminous = true; pump()
        assertTrue("entry while paused shows them (R5)", s.up)
        pastEntryHoldOff()
        s.toggleFromStage(); advance(20_000)
        assertFalse("entry while paused set no pause edge: a tap hides them for good", s.up)
    }

    /**
     * TA1 (what tested): playback resuming ends the hold and starts the 4 s window: with the controls up and paused
     *   (held at 10 s), setting playing makes them hide 4000 ms later (up at 3999 ms), not at once and not never; a
     *   tap on a control (`summon`, what `onTouch` calls) at 3 s resets the window: up at 3 s + 3999 ms, hidden at
     *   3 s + 4000 ms.
     * TA2 (user-observable): after resume the controls fade four quiet seconds later; every touch on a control gives
     *   a further four seconds.
     * TA3 (semantics): R4 (resume restarts the 4 s), L6 (a tap on a control resets the timer). NOT covered: that
     *   a control's tap calls `onTouch` first (`LuminousWiringStructureTest`).
     */
    @Test
    fun resumeRestartsTheWindow_andATouchResetsIt() = harness {
        luminous = true; pump()
        playing = false; pump(); advance(10_000)
        assertTrue("held while paused", s.up)
        playing = true; pump()
        advance(3_999)
        assertTrue("the window starts at the resume", s.up)
        advance(1)
        assertFalse(s.up)

        s.summon(); pump()
        advance(3_000)
        assertTrue(s.up)
        s.summon(); pump()            // a touch on a control
        advance(3_999)
        assertTrue("the touch re-keyed the 4 s", s.up)
        advance(1)
        assertFalse(s.up)
    }
}
