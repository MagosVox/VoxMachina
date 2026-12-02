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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.voxmachinaaudio.player.audio.luminous.LuminousContentClock
import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import com.voxmachinaaudio.player.audio.luminous.LuminousRingReader
import com.voxmachinaaudio.player.audio.luminous.ModelLuminousRing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Sounding Line, G2 (Logis P0-1): the path-level proof of the Player Visualizer's frame loop. The real
 * [SoundingLineBand] is composed over a real [LuminousRingReader] on the MODELLED ring ([ModelLuminousRing], shared with
 * the G1 reader tests), under a MANUAL main clock (`autoAdvance = false`: a frame-clocked loop never idles, so time moves
 * only by `advanceTimeByFrame`). A poll is counted as one `copySince` call on the model (`seqsSeen`); the cursor each
 * call requested is the discard witness.
 *
 * The lifecycle is a [LifecycleRegistry] this test owns and provides as `LocalLifecycleOwner` (the composable reads its own
 * STARTED state from that owner), so STARTED and STOPPED are driven directly.
 *
 * DECLARED LIMITS (TA3 for every test): the frame count per advance is Compose's test clock's, not Choreographer's; the
 * band's pixels are read only coarsely (which pixels are lit, not their shade) and the feed's history is not read (the cursor is the observable); the ring is the model (no lease
 * expiry, no epoch-stop, no overwrite-retry). Expected counts are the number of frames the test itself advances.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class SoundingLineBandComposeTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private companion object {
        const val MAX_PER_POLL = 32
        const val PUBLISHED = 40   // not lapped (head - 0 <= CAPACITY - 16 = 48), more than one poll's buffer (32)
    }

    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private var shown by mutableStateOf(true)

    /** A ring already armed by an earlier surface (the bar's own polling), holding a backlog the new reader must not draw. */
    private fun hotRing(): ModelLuminousRing = ModelLuminousRing().apply {
        publish(PUBLISHED)
        pres = LuminousContentClock.Presentation(1, LuminousRingFormat.PRESENTATION_TIMESTAMP, true, 48_000L, 5_000L, 1_000_000_000L)
        LuminousRingReader(this, MAX_PER_POLL).poll(1L)   // the arming call
        seqsSeen.clear()
    }

    private val centreY = mutableIntStateOf(100)
    private var playing = true

    private fun compose(ring: ModelLuminousRing, enginePlaying: Boolean, startedAtOnce: Boolean = true) {
        playing = enginePlaying
        owner.registry.currentState = if (startedAtOnce) Lifecycle.State.STARTED else Lifecycle.State.CREATED
        rule.mainClock.autoAdvance = false
        val reader = LuminousRingReader(ring, MAX_PER_POLL)
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                Box(Modifier.size(300.dp, 200.dp).background(Color.Black)) {
                    if (shown) SoundingLineBand(reader, { playing }, null, "", { centreY.intValue })
                }
            }
        }
    }

    private fun frames(n: Int) = repeat(n) { rule.mainClock.advanceTimeByFrame() }

    /**
     * TA1 (what tested): a hot ring holding 40 unread entries (the reader's buffer holds 32), the thread composed and STARTED.
     *   After frames are advanced, the FIRST call the ring sees requests seq 0 (a reset reader) and the SECOND requests
     *   seq 40, the ring's head (a discard moves the cursor to the head it saw). A non-discard first poll would have copied
     *   32 entries and left the cursor at 32. Fails if the loop does not reset the reader before polling, or the reset
     *   does not discard.
     * TA2 (user-observable): switching the Player Visualizer on while the ring holds the last moments of the past, or entering
     *   from the immersive view, never draws those moments: the thread starts fresh.
     * TA3 (semantics): L3/L6 (a reset on entry; the reset's first poll is a discard, as the cold ring's arming call is).
     *   Does NOT attest the history's content (the cursor is the observable).
     */
    @Test
    fun theFirstPollFollowsAResetAndIsADiscard() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        frames(4)
        assertTrue("polled at least twice: ${ring.seqsSeen}", ring.seqsSeen.size >= 2)
        assertEquals("the first call requests seq 0 (a reset reader)", 0L, ring.seqsSeen[0])
        assertEquals("the second requests the head the discard saw", PUBLISHED.toLong(), ring.seqsSeen[1])
    }

    /**
     * TA1 (what tested): once polling has begun, advancing exactly 5 more frames while composed and STARTED adds exactly 5
     *   calls to the ring (the source is polled once per advanced frame). Fails if the loop polls twice a frame, skips
     *   frames, or is not running.
     * TA2 (user-observable): the thread moves with the sound frame by frame.
     * TA3 (semantics): L6 (the stage's own loop: one `poll` per `withFrameNanos`). Counts the test clock's frames, not
     *   the device's.
     */
    @Test
    fun theSourceIsPolledOncePerAdvancedFrame_whileComposedAndStarted() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        frames(3)
        val before = ring.seqsSeen.size
        assertTrue("the loop is running", before >= 1)
        frames(5)
        assertEquals("one poll per advanced frame", 5, ring.seqsSeen.size - before)
    }

    /**
     * TA1 (what tested): with `enginePlaying = false` (paused) the thread, composed and STARTED, still polls once per advanced
     *   frame (5 frames, 5 calls). Fails if the loop stops when the engine is not playing.
     * TA2 (user-observable): a paused player's thread keeps settling and a resume is instant: the loop does not stop and
     *   restart around a pause.
     * TA3 (semantics): L6 ("polling through pause as the stage does"; pause is the feed's flat derivation, not a stopped loop).
     */
    @Test
    fun aPausedEngineStillPolls() {
        val ring = hotRing()
        compose(ring, enginePlaying = false)
        frames(3)
        val before = ring.seqsSeen.size
        assertTrue(before >= 1)
        frames(5)
        assertEquals(5, ring.seqsSeen.size - before)
    }

    /**
     * TA1 (what tested): after polling has begun, a state flag drops the composable; once the removal has composed, 8 more
     *   advanced frames add NO call to the ring. Fails if the loop outlives its composable (a leaked poller keeps the ring
     *   armed and races the stage for the reader).
     * TA2 (user-observable): switching the Player Visualizer off, or entering immersive view, stops the bar's cost at once.
     * TA3 (semantics): L1/L6 (the loop exists only while the gate is open; one poller at a time).
     */
    @Test
    fun removingTheComposable_stopsAllPolls() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        frames(3)
        assertTrue(ring.seqsSeen.isNotEmpty())
        shown = false
        frames(2)   // the removal composes and the effect cancels
        val after = ring.seqsSeen.size
        frames(8)
        assertEquals("no poll after the composable is gone", after, ring.seqsSeen.size)
    }

    /**
     * TA1 (what tested): the host lifecycle is CREATED (not STARTED) when the thread composes: 5 frames add no call; moved to
     *   STARTED, polling begins (calls appear within 3 frames; the first is a reset's, seq 0); moved back to CREATED (an
     *   ON_STOP), 5 more frames add no call. Fails if the loop runs unseen (the app in the background).
     * TA2 (user-observable): a player in the background costs nothing and arms nothing.
     * TA3 (semantics): L6 (`LaunchedEffect(feed, started)`; ON_START / ON_STOP). The registry is the test's own owner.
     */
    @Test
    fun theLoopRunsOnlyWhileStarted() {
        val ring = hotRing()
        compose(ring, enginePlaying = true, startedAtOnce = false)
        frames(5)
        assertEquals("not started: no poll", 0, ring.seqsSeen.size)
        owner.registry.currentState = Lifecycle.State.STARTED
        frames(3)
        assertTrue("started: polling began", ring.seqsSeen.isNotEmpty())
        assertEquals("a reset first", 0L, ring.seqsSeen[0])
        owner.registry.currentState = Lifecycle.State.CREATED
        frames(2)
        val stopped = ring.seqsSeen.size
        frames(5)
        assertEquals("stopped: no poll", stopped, ring.seqsSeen.size)
    }

    /** True when any pixel of the host differs from the black it is painted. */
    /** The rows of the host's lit (non-black) pixels, drawn from the decorView. */
    private fun litRows(): List<Int> {
        val view = rule.activity.window.decorView
        val bmp = android.graphics.Bitmap.createBitmap(300, 200, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        val rows = mutableListOf<Int>()
        for (y in 0 until bmp.height) for (x in 0 until bmp.width) if (bmp.getPixel(x, y) != android.graphics.Color.BLACK) rows += y
        return rows
    }

    private fun anyLit(): Boolean = litRows().isNotEmpty()

    /** Advance live frames (the ring publishing) until the host shows a lit pixel, or [max] frames pass. */
    private fun liftWithin(ring: ModelLuminousRing, max: Int = 120): Boolean {
        for (i in 0 until max) {
            ring.publish(2)
            rule.mainClock.advanceTimeByFrame()
            if (i % 10 == 9) { Thread.sleep(20); if (anyLit()) return true }
        }
        return false
    }

    /**
     * TA1 (what tested): the gate is off (the band is not in the composition): 8 frames add no call to the ring, and the
     *   host draws nothing. Fails if the band arms the ring or draws while the gate is closed.
     * TA2 (user-observable): with the Player Visualizer off the player is as it was: no cost, no light.
     * TA3 (semantics): L1 (gate off composes nothing; the gate itself is the call site's, pinned by the wiring structure test).
     */
    @Test
    fun gateOff_composesNothing_andNeverPolls() {
        shown = false
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        frames(8)
        assertEquals("no poll", 0, ring.seqsSeen.size)
        assertFalse("nothing drawn", anyLit())
    }

    /**
     * TA1 (what tested): the band composed and STARTED over a ring that is not live (engine not playing): after 30 frames it
     *   polls and draws nothing (fade 0). Fails if the band draws at rest.
     * TA2 (user-observable): the player at rest is the player without the setting.
     * TA3 (semantics): the fade-to-nothing (draws nothing at 0). Coarse: any lit pixel.
     */
    @Test
    fun notLive_theBandDrawsNothing() {
        val ring = hotRing()
        compose(ring, enginePlaying = false)
        frames(30)
        assertTrue("it polls", ring.seqsSeen.isNotEmpty())
        assertFalse("and draws nothing", anyLit())
    }

    /**
     * TA1 (what tested): the band composed and STARTED over a live ring (engine playing, clock placed): within 120 frames the
     *   host has a lit pixel. Fails if the fade never lifts or the thread is not drawn when live.
     * TA2 (user-observable): playing sound lifts the line out of nothing.
     * TA3 (semantics): the fade's other half (live lifts). Coarse: any lit pixel; the trail worker is threaded, so real
     *   time is given between the frames.
     */
    @Test
    fun live_theBandLifts() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        val lit = liftWithin(ring)
        assertTrue("a live band draws", lit)
    }

    /**
     * TA1 (what tested): the band is removed and composed again over the same hot ring: the re-entry's first call requests
     *   seq 0 (a reset reader). Fails if a second entry resumes from the old cursor.
     * TA2 (user-observable): switching the setting off and on never draws the moments in between.
     * TA3 (semantics): one reset per entry (L3/L6).
     */
    @Test
    fun everyEntryResetsTheStream() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        frames(4)
        assertEquals(0L, ring.seqsSeen[0])
        shown = false
        frames(2)
        ring.publish(10)
        ring.seqsSeen.clear()
        shown = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        frames(12)
        assertTrue("polled again: ${ring.seqsSeen}", ring.seqsSeen.isNotEmpty())
        assertEquals("the re-entry's first call is a reset's", 0L, ring.seqsSeen[0])
    }

    /**
     * TA1 (what tested): live and lifted, the host's lifecycle goes to CREATED (ON_STOP) and back to STARTED (ON_START). At
     *   ON_STOP the band is blank at once and polls stop; after ON_START it polls again and lifts again (a ring left released,
     *   its arm latch not lifted, would draw nothing). The release and the arm themselves are inside the composable (the
     *   observer's work); their order and place are pinned by `PlayerVisualizerWiringStructureTest`. Fails if the band stays
     *   lit across a stop, or does not draw again after a restart.
     * TA2 (user-observable): a player taken to the background and brought back shows its line again, with no stale light.
     * TA3 (semantics): the stage holder's ring lifecycle (ON_STOP releases, ON_START arms). Coarse pixels; the ring's
     *   internal epoch is not read.
     */
    @Test
    fun stopBlanksAndStartDrawsAgain() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        assertTrue("lifts", liftWithin(ring))
        owner.registry.currentState = Lifecycle.State.CREATED
        frames(3)
        assertFalse("blank after ON_STOP", anyLit())
        val stopped = ring.seqsSeen.size
        frames(4)
        assertEquals("no poll while stopped", stopped, ring.seqsSeen.size)
        owner.registry.currentState = Lifecycle.State.STARTED
        assertTrue("lifts again after ON_START", liftWithin(ring))
    }

    /**
     * TA1 (what tested): the band is live and lifted, then the engine pauses (not live): after 150 frames (the fade's 0.2 s
     *   settle is under 1.2 s, 70 frames) the host shows no lit pixel. Fails if the fade never reaches nothing or the thread
     *   keeps drawing at a vanishing alpha.
     * TA2 (user-observable): a paused or stopped player is the player without the setting.
     * TA3 (semantics): the fade reaches 0 and the band draws nothing at 0. Coarse pixels: `anyLit` is false.
     */
    @Test
    fun afterGoingNotLive_theFadeReachesNothing() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        assertTrue("lifts first", liftWithin(ring))
        playing = false
        frames(150)
        assertFalse("nothing drawn once faded", anyLit())
    }

    /**
     * TA1 (what tested): the anchor. The live band is lifted with `centreYPx` at 60, then at 140 (a state read in the
     *   layout phase, as the screen's is): the mean row of the lit pixels moves down by at least 60 px (the centres differ
     *   by 80). Fails if the band ignores `centreYPx`, or does not follow it without recomposition.
     * TA2 (user-observable): the light sits on the seekbar and rides it through the collapse glide.
     * TA3 (semantics): the band's centre is `centreYPx()` (offset = centre - half the band). The arithmetic of the screen's
     *   centre is a text pin in `PlayerVisualizerWiringStructureTest`. Coarse: the mean lit row.
     */
    @Test
    fun theBandFollowsItsCentre() {
        val ring = hotRing()
        centreY.intValue = 60
        compose(ring, enginePlaying = true)
        assertTrue("lifts", liftWithin(ring))
        frames(6)
        val high = litRows().average()
        centreY.intValue = 140
        frames(6)
        val low = litRows().average()
        assertTrue("moved down with the centre: $high -> $low", low - high >= 60.0)
    }

    private fun trailThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("LuminousTrails-") }

    /**
     * TA1 (what tested): lift live, go not-live and advance 200 frames: nothing is drawn and the feed kept polling every
     *   frame (10 more frames add exactly 10 calls); then play again: the band lifts within the `liftWithin` bound. Fails if
     *   the rest stops the poll, or the return after a rest does not draw.
     * TA2 (user-observable): a player that has rested shows its line again at the next play.
     * TA3 (semantics): L9 (the idle rest keeps the feed polling; the lift regrows). Coarse pixels.
     */
    @Test
    fun theRestKeepsPolling_andThePlayAfterItLifts() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        assertTrue("lifts", liftWithin(ring))
        playing = false
        frames(200)
        assertFalse("nothing drawn at rest", anyLit())
        val before = ring.seqsSeen.size
        frames(10)
        assertEquals("polls continue every frame at rest", 10, ring.seqsSeen.size - before)
        playing = true
        assertTrue("lifts again after the rest", liftWithin(ring))
    }

    /**
     * TA1 (what tested): the trail lanes' worker threads (named `LuminousTrails-*`, public to the JVM). Live and lifted, more
     *   of them are alive than at the start (non-vacuity); after the rest edge, within 1 s of real time, no more than at the
     *   start are alive and they stay so across 30 further rest frames (nothing posts work, so no worker restarts). Fails if
     *   the rest keeps stepping the ring.
     * TA2 (user-observable): a resting player costs no trail work.
     * TA3 (semantics): L9 (no trail work at rest). Observed through thread names, with no production hook; other tests' leaked
     *   daemon threads are the baseline.
     */
    @Test
    fun atRest_noTrailWorkerIsAlive() {
        val ring = hotRing()
        val baseline = trailThreads()
        compose(ring, enginePlaying = true)
        assertTrue("lifts", liftWithin(ring))
        assertTrue("live: workers run (${trailThreads()} > $baseline)", trailThreads() > baseline)
        playing = false
        frames(150)
        var waited = 0
        while (trailThreads() > baseline && waited < 1000) { Thread.sleep(20); waited += 20 }
        assertTrue("workers stopped at the rest edge: ${trailThreads()} vs $baseline", trailThreads() <= baseline)
        frames(30)
        Thread.sleep(50)
        assertTrue("and none restarts at rest: ${trailThreads()} vs $baseline", trailThreads() <= baseline)
    }

    /**
     * TA1 (what tested): lift live, go not-live and rest (200 frames), take the host to CREATED (ON_STOP) and back to STARTED
     *   (ON_START), then play: the band lifts again within the `liftWithin` bound. Fails if the arm-on-lift path after a stop
     *   at rest leaves the ring latched.
     * TA2 (user-observable): a player stopped while resting still shows its line at the next play.
     * TA3 (semantics): L9 (the lift arms under STARTED). Coarse pixels.
     */
    @Test
    fun aStopAtRest_thenAPlay_lifts() {
        val ring = hotRing()
        compose(ring, enginePlaying = true)
        assertTrue("lifts", liftWithin(ring))
        playing = false
        frames(200)
        assertFalse("rests", anyLit())
        owner.registry.currentState = Lifecycle.State.CREATED
        frames(3)
        owner.registry.currentState = Lifecycle.State.STARTED
        frames(3)
        playing = true
        assertTrue("lifts after a stop at rest", liftWithin(ring))
    }
}
