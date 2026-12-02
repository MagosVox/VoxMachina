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

package com.voxmachinaaudio.player.engine.gain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Rite of the True Boundary G2 - the split normalization channel of [GainController]
 * (`memory/proposed/campaign_rite_of_the_true_boundary.md` section 6 G2; I-TB-3 / I-TB-4 / I-TB-5,
 * F6 (a) and its selector sub-case). Pure controller tests: no engine, no session, no Android.
 *
 * Re-authored by the Testificator (G2 test surface):
 *  - every commit goes through the PRODUCTION bracket [GainController.stageBoundaryAround]
 *    (the public `armBoundaryStaging` / `closeBoundaryStaging` pair has no production caller
 *    and is no longer driven here);
 *  - expected scalars are hand-computed dB constants ([db]), never read back from the code under
 *    test, and a write's VALUE is observable (a test whose two competing writers carry the same
 *    effective factor could not tell their order);
 *  - every latch-forced interleaving carries a liveness sentinel (the contender observed BLOCKED
 *    on the controller's monitor, or observed to finish), so none can pass vacuously.
 *
 * The pending window is derived from an injected ledger ([pendingCount], standing in for
 * `QueueEventBridge.pendingTransitionCount`): [commit] runs the bracket, then raises the count
 * and calls `boundaryPushed()` in a `finally`, in `commitCallback`'s order (a structural pin on
 * `commitCallback` lives in `PlaybackEngineTrueBoundaryStagingTest`); [boundary] lowers the count
 * before `onBoundaryReached`, as `handleBoundaryEvent` does.
 *
 * Each test carries its own TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
class GainControllerNormalizationSplitTest {

    private data class NormWrite(val linear: Float, val write: NormalizationWrite, val ceiling: Float = NO_CEILING_DB)

    private var dvcEnabled = true
    private val pairs = Collections.synchronizedList(mutableListOf<Pair<Float, Float>>())
    private val norms = Collections.synchronizedList(mutableListOf<NormWrite>())

    /** The bridge's ledger, injected. */
    private val pendingCount = AtomicInteger(0)

    private fun splitController(): GainController = GainController(
        dvcEnabled = { dvcEnabled },
        onGainChanged = { l, r -> pairs.add(l to r) },
        onNormalizationChanged = { linear, write -> norms.add(NormWrite(linear.factor, write, linear.ceiling)) },
        pendingBoundaries = { pendingCount.get() },
    )

    private fun composedController(): GainController = GainController(
        dvcEnabled = { dvcEnabled },
        onGainChanged = { l, r -> pairs.add(l to r) },
    )

    /** Hand dB to linear, 10^(dB/20): the oracle for every expected scalar below. */
    private fun db(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    /** One section-TR6(a) commit as `commitCallback` performs it: the PRODUCTION bracket, [beforePush]
     *  in the span the arm alone covers, the bridge's count, then `boundaryPushed()` in a `finally`
     *  over the whole span. */
    private fun commit(gc: GainController, beforePush: () -> Unit = {}, seed: () -> Unit): DisplayedNormalization {
        try {
            val captured = gc.stageBoundaryAround(seed)
            beforePush()
            pendingCount.incrementAndGet()
            return captured
        } finally {
            gc.boundaryPushed()
        }
    }

    private fun commitRg(gc: GainController, incomingRg: Float): DisplayedNormalization =
        commit(gc) { gc.setReplayGain(incomingRg) }

    /** One TR6(b) boundary as `handleBoundaryEvent` performs it: count lowered, then the controller told. */
    private fun boundary(gc: GainController, captured: DisplayedNormalization?) {
        pendingCount.decrementAndGet()
        gc.onBoundaryReached(captured)
    }

    /** The bridge's reset sites (cancelSpeculation): zero the ledger, then the cleared hook. */
    private fun cleared(gc: GainController) {
        pendingCount.set(0)
        gc.boundaryCleared()
    }

    /** Liveness sentinel: poll until [t] is in [state]; false on timeout. */
    private fun awaitState(t: Thread, state: Thread.State): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (t.state == state) return true
            Thread.sleep(1)
        }
        return false
    }

    // ------------------------------------------------------------------------------------
    // Split inactive / active
    // ------------------------------------------------------------------------------------

    /**
     * TA1: with no normalization channel, `computeLinearGain()` and the `onGainChanged` pair carry
     * lever x normalization - equal to the hand value (DVC -6 dB, left balance -3 dB, RG -6 dB:
     * L = -15 dB, R = -12 dB) and bit-identical to the pre-split per-channel product; no separate
     * normalization write exists.
     * TA2: a build that has not opted into the split (every non-engine site, the heretical lane)
     * plays at exactly the level the listener set, unchanged by this rite.
     * TA3: I-TB-5 (no lane or readout changes meaning); I-NO-DOUBLE-RG.
     * Fails if: the `if (normalizationSplitActive) return` guard in `computeLinearGain` is inverted
     * or the composed `leftLinear * rgLinear` is dropped.
     */
    @Test
    fun `split inactive - the pair carries the composed product as before`() {
        val gc = composedController()
        gc.setDigitalVolumeDb(-6f)
        gc.setChannelBalanceDb(-3f, 0f)
        pairs.clear()
        gc.setReplayGain(db(-6.0))
        val (l, r) = gc.computeLinearGain()
        assertEquals("hand: -6 -3 -6 dB", db(-15.0), l, 1e-6f)
        assertEquals("hand: -6 -6 dB", db(-12.0), r, 1e-6f)
        assertEquals("bit-identical to the pre-split per-channel product", db(-9.0) * db(-6.0), l, 0f)
        assertEquals(db(-6.0) * db(-6.0), r, 0f)
        assertEquals(listOf(l to r), pairs)
        assertTrue(norms.isEmpty())
    }

    /**
     * TA1: with the channel wired, `computeLinearGain()` is the lever pair alone (hand -9 / -6 dB),
     * a normalization write pushes no lever pair, the channel receives the gated factor, and
     * lever x factor equals the composed controller's pair on the same inputs, bit for bit.
     * TA2: the volume rocker, ducking and balance keep their meaning while the normalization rides
     * its own deferred channel; the loudness a listener hears is unchanged by the split.
     * TA3: I-TB-4 (live levers stay live; only the factor is deferred), I-TB-5.
     * Fails if: the `normalizationSplitActive` early return is removed (the factor would be
     * applied twice natively) or `pushNormalizationLocked` stops calling the channel.
     */
    @Test
    fun `split active - lever pair excludes normalization and the channel carries it`() {
        val gc = splitController()
        gc.setDigitalVolumeDb(-6f)
        gc.setChannelBalanceDb(-3f, 0f)
        pairs.clear()
        gc.setReplayGain(db(-6.0))
        assertEquals(db(-9.0) to db(-6.0), gc.computeLinearGain())
        assertTrue("a normalization write must not push the lever pair", pairs.isEmpty())
        assertEquals(listOf(NormWrite(db(-6.0), NormalizationWrite.LIVE)), norms)

        val composed = composedController().also {
            it.setDigitalVolumeDb(-6f); it.setChannelBalanceDb(-3f, 0f); it.setReplayGain(db(-6.0))
        }
        val (l, r) = gc.computeLinearGain()
        val n = gc.effectiveNormalization()
        assertEquals(composed.computeLinearGain(), (l * n) to (r * n))
    }

    /**
     * TA1: through the CHANNEL (not only the getter): with RG -6 dB and loudness -12 dB seeded, a
     * write on the REPLAYGAIN source delivers RG's factor even when the loudness scalar is the one
     * written; on LOUDNESS it delivers exactly the loudness factor (not RG's, not the -18 dB
     * product); NONE delivers 1.0; the HARDWARE sink and a DVC-less session deliver 1.0.
     * TA2: a listener on the hardware sink, or without the digital volume path, is never
     * attenuated twice (once by the DAC feature unit, once in software); one measurement source at
     * a time sets the level.
     * TA3: I-NO-DOUBLE-RG (one source read, one gate), `computeLinearGain`'s DIGITAL gate.
     * Fails if: `effectiveNormalization`'s source `when` reads the wrong scalar or its
     * DIGITAL / DVC gate is dropped.
     */
    @Test
    fun `channel value is the DIGITAL-gated single-source factor`() {
        val gc = splitController()
        norms.clear()
        gc.setReplayGain(db(-6.0))
        gc.setLoudnessLevelDb(-12.0f)                                  // REPLAYGAIN selected
        assertEquals("RG source: the channel carries RG's factor", db(-6.0), norms.last().linear,1e-6f)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevelDb(-12.0f)
        assertEquals("LOUDNESS source: only the loudness factor", db(-12.0), norms.last().linear,1e-6f)
        gc.setNormalizationSource(NormalizationSource.NONE)
        gc.setLoudnessLevelDb(-12.0f)
        assertEquals("NONE: unity", 1.0f, norms.last().linear, 0f)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setReplayGain(db(-6.0))
        assertEquals("HARDWARE never rides the PCM factor", 1.0f, norms.last().linear, 0f)
        gc.setRgSink(RgSink.DIGITAL)
        dvcEnabled = false
        gc.setReplayGain(db(-6.0))
        assertEquals("no DVC, no PCM scalar", 1.0f, norms.last().linear, 0f)
        assertEquals("write-count anchor: eleven channel writes in all - six value setters, and the five sink/source selections, which since the Rite of the Returned Level each push the factor DERIVED for the new selection (I6) - so each last() above read a fresh one", 11, norms.size)
    }

    // ------------------------------------------------------------------------------------
    // Write modes through the production bracket
    // ------------------------------------------------------------------------------------

    /**
     * TA1: an unbracketed write is LIVE; through `stageBoundaryAround` the seed's write is the
     * single STAGE_AT_BOUNDARY (-6 dB); a writer in the span between the bracket and the push
     * (arm still up, count still 0) is UPDATE_PENDING (-4 dB); after the push the bridge's count
     * carries the window and every write - a mode toggle, the async backstop - is UPDATE_PENDING;
     * after the boundary the next write is LIVE again.
     * TA2: the incoming track's level change lands once, at the record's boundary; a mode toggle
     * or a late measurement in between re-levels the incoming track only, never the outgoing one.
     * TA3: I-TB-3 (staged at the commit, promoted at the boundary), I-TB-4 (one owner routes
     * every writer), queue_charter section TR6(a) item 5 / TR6(b) item 6 as ratified by F5.
     * Fails if: `pushNormalizationLocked`'s `boundaryStagePending` branch or its `inPendingWindow`
     * branch is removed or reordered, or `stageBoundaryAround` stops arming.
     */
    @Test
    fun `commit stages once then updates pending until the boundary - then writes are live`() {
        val gc = splitController()
        gc.setReplayGain(1.0f)
        assertEquals(NormWrite(1.0f, NormalizationWrite.LIVE), norms.last())

        val captured = commit(gc, beforePush = {
            assertTrue("the arm covers the span before the push", gc.boundaryStagingArmed)
            gc.setReplayGain(db(-4.0))                                  // a writer between the stage and the push
        }) { gc.setReplayGain(db(-6.0)) }
        assertEquals(
            listOf(
                NormWrite(1.0f, NormalizationWrite.LIVE),
                NormWrite(db(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY),
                NormWrite(db(-4.0), NormalizationWrite.UPDATE_PENDING),
            ),
            norms,
        )
        assertFalse("the push drops the arm; the count carries the window", gc.boundaryStagingArmed)

        gc.setReplayGain(db(-3.0))                                      // a mode toggle inside the window
        assertEquals(NormWrite(db(-3.0), NormalizationWrite.UPDATE_PENDING), norms.last())
        gc.setReplayGain(db(-5.0))                                      // the async backstop landing late
        assertEquals(NormWrite(db(-5.0), NormalizationWrite.UPDATE_PENDING), norms.last())
        assertEquals("exactly one STAGE in the window", 1, norms.count { it.write == NormalizationWrite.STAGE_AT_BOUNDARY })

        boundary(gc, captured)
        gc.setReplayGain(db(-2.0))
        assertEquals("after the boundary a write is live again", NormWrite(db(-2.0), NormalizationWrite.LIVE), norms.last())
    }

    /**
     * TA1: a bracket whose seed writes nothing still stages EXACTLY ONE entry carrying the current
     * effective factor (-6 dB, RG selected) and returns the incoming display state (source, sink,
     * both linears) for the PendingTransition.
     * TA2: a gapless commit whose track carries no new tag still gets its native boundary entry, so
     * the level of the next track is defined at the record's boundary rather than left to a stale
     * pending value.
     * TA3: I-TB-3 (the native FIFO and the marker FIFO stay in lockstep, one entry per commit).
     * Fails if: the `finally { if (boundaryStagePending) pushNormalizationLocked() }` in
     * `stageBoundaryAround` is removed.
     */
    @Test
    fun `bracket stages exactly once when the seed wrote nothing`() {
        val gc = splitController()
        gc.setReplayGain(db(-6.0))
        gc.setLoudnessLevelDb(-2.0f)
        norms.clear()
        val captured = commit(gc) { }
        assertEquals(listOf(NormWrite(db(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY)), norms)
        assertEquals(DisplayedNormalization(NormalizationSource.REPLAYGAIN, RgSink.DIGITAL, db(-6.0), LoudnessLevel(0L, -2.0f, 0f, NO_CEILING_DB, true, false)), captured)
        assertEquals(1, pendingCount.get())
        assertFalse(gc.boundaryStagingArmed)
    }

    /**
     * TA1: a seed that THROWS still leaves exactly one staged entry (-6 dB, the factor in force)
     * and the exception reaches the commit site, whose `finally` (`boundaryPushed()`) drops the arm
     * with nothing counted.
     * TA2: a failing tag read at a gapless commit cannot leave the player armed for a boundary that
     * will never come, which would freeze the card and misroute every later write.
     * TA3: I-TB-3 (one entry per commit); count follows the push - queue_charter.md section TR6(a) item 5 / TR6(b) item 6 (F5); the §SC23 commit-site comment, QueueEventBridge.kt:4572.
     * Fails if: the bracket's `finally` is turned into a plain statement after `seed()`.
     */
    @Test
    fun `bracket closes even when the seed throws`() {
        val gc = splitController()
        gc.setReplayGain(db(-6.0))
        norms.clear()
        var thrown: Throwable? = null
        try {
            commit(gc) { throw IllegalStateException("seed failed") }
        } catch (t: IllegalStateException) {
            thrown = t
        }
        assertTrue("the throw propagates to the commit site", thrown != null)
        assertFalse(gc.boundaryStagingArmed)
        assertEquals(0, pendingCount.get())
        assertEquals(listOf(NormWrite(db(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY)), norms)
    }

    /**
     * TA1: a writer on another thread, released by a latch INSIDE the span between the bracket's
     * close and the bridge's push (count still 0), is routed UPDATE_PENDING with ITS OWN value
     * (loudness -9 dB, LOUDNESS selected) because the arm alone covers that span; the writer is
     * observed to finish (done latch) before the push.
     * TA2: a late measurement landing in the microseconds between a gapless commit's stage and its
     * push never steps the outgoing track's level early.
     * TA3: I-TB-3 / I-TB-4 (one owner routes every write by the boundary state); G2 final fixup
     * (the count is raised beside the push, never inside the seed).
     * Fails if: `boundaryStagingArmed` is dropped from `inPendingWindow` or `stageBoundaryAround`
     * clears the arm itself instead of leaving it for `boundaryPushed()`.
     */
    @Test
    fun `writer between the seed and the push is UPDATE_PENDING with its own value`() {
        val gc = splitController()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevelDb(-2.0f)
        norms.clear()
        val betweenSeedAndPush = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        val writer = Thread {
            betweenSeedAndPush.await(5, TimeUnit.SECONDS)
            gc.setLoudnessLevelDb(-9.0f)
            writerDone.countDown()
        }
        writer.start()

        commit(gc, beforePush = {
            assertTrue("the arm covers the span before the push", gc.boundaryStagingArmed)
            assertEquals("the bridge has not counted yet", 0, pendingCount.get())
            betweenSeedAndPush.countDown()
            assertTrue("liveness: the writer ran inside the gap", writerDone.await(5, TimeUnit.SECONDS))
        }) { gc.setLoudnessLevelDb(-6.0f) }
        writer.join(5000)

        assertEquals(
            listOf(
                NormWrite(db(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY),
                NormWrite(db(-9.0), NormalizationWrite.UPDATE_PENDING),
            ),
            norms,
        )
        assertFalse(gc.boundaryStagingArmed)
        assertEquals(1, pendingCount.get())
    }

    /**
     * TA1: a throw BEFORE the bridge's push (the commit site's `finally`, mirrored by [commit])
     * leaves the arm down and the count at 0; the next write is LIVE, not UPDATE_PENDING.
     * TA2: a commit that fails before its push leaves no phantom pending boundary, so a later
     * mode toggle re-levels what is actually playing instead of being parked forever.
     * TA3: push, then count, then marker - queue_charter.md section TR6(a) item 5 / TR6(b) item 6 (F5); the §SC23 commit-site comment, QueueEventBridge.kt:4572; I-TB-3.
     * Fails if: `commitCallback`'s `finally { boundaryPushed() }` contract (here `commit`'s) or the
     * controller's `boundaryPushed()` is removed - the arm would outlive the commit.
     */
    @Test
    fun `a throw before the push leaves nothing armed or counted`() {
        val gc = splitController()
        gc.setReplayGain(db(-2.0))
        norms.clear()
        try {
            commit(gc, beforePush = { throw IllegalStateException("push pre-empted") }) { gc.setReplayGain(db(-1.0)) }
        } catch (expected: IllegalStateException) { /* the commit site rethrows after its finally */ }
        assertFalse(gc.boundaryStagingArmed)
        assertEquals(0, pendingCount.get())
        gc.setReplayGain(db(-3.0))
        assertEquals(NormWrite(db(-3.0), NormalizationWrite.LIVE), norms.last())
    }

    // ------------------------------------------------------------------------------------
    // I-TB-4: live levers stay live across a pending window
    // ------------------------------------------------------------------------------------

    /**
     * TA1: between a commit and its boundary, DVC (-12 dB), ducking (-12 dB) and left balance
     * (-3 dB) push the lever pair through `onGainChanged` at once (hand: L = -27 dB, R = -24 dB,
     * no normalization in it) and never touch the normalization channel.
     * TA2: the volume rocker, a ducking event (a notification) and the balance control act the
     * instant they are moved, even in the 30 s before a gapless track change.
     * TA3: I-TB-4 (live levers remain live across a pending boundary; only the factor is deferred).
     * Fails if: a lever setter is routed through the pending machinery or the lever pair starts to
     * include the factor.
     */
    @Test
    fun `DVC duck and balance inside a window stay live - I-TB-4`() {
        val gc = splitController()
        commitRg(gc, db(-6.0))
        pairs.clear(); norms.clear()
        gc.setDigitalVolumeDb(-12f)
        gc.duck()
        gc.setChannelBalanceDb(-3f, 0f)
        assertTrue("each lever write pushed at once", pairs.size >= 3)
        assertEquals(db(-27.0), pairs.last().first, 1e-6f)
        assertEquals(db(-24.0), pairs.last().second, 1e-6f)
        assertTrue("levers never ride the deferred channel", norms.isEmpty())
    }

    // ------------------------------------------------------------------------------------
    // F6 (a): displayed vs live across a pending window
    // ------------------------------------------------------------------------------------

    /**
     * TA1: inside the window the displayed scalar keeps the outgoing track's value (-2 dB) while
     * the live scalar holds the incoming one (-6 dB); `activeDigitalNormalization` reads the
     * displayed value; `onBoundaryReached` publishes the captured state.
     * TA2: the card's normalization figure shows the gain of the track being HEARD, changing at the
     * audible boundary, not up to 30 s earlier.
     * TA3: F6 (a); queue_charter section TR6(b) ("earlier application would reveal the commit boundary").
     * Fails if: `activeDigitalNormalization` reads the live scalar, or `onBoundaryReached` does
     * not publish.
     */
    @Test
    fun `displayed keeps the outgoing track until the boundary - F6 a`() {
        val gc = splitController()
        gc.setReplayGain(db(-2.0))
        assertEquals(db(-2.0), gc.displayedReplayGainLinear,1e-6f)
        val captured = commitRg(gc, db(-6.0))
        assertEquals("live holds the incoming track", db(-6.0), gc.replayGainLinear,1e-6f)
        assertEquals("displayed holds the outgoing track", db(-2.0), gc.displayedReplayGainLinear,1e-6f)
        assertEquals(NormalizationSource.REPLAYGAIN to db(-2.0), gc.activeDigitalNormalization)
        assertEquals(-2.0f, gc.displayedReplayGainDb, 0.001f)
        boundary(gc, captured)
        assertEquals(db(-6.0), gc.displayedReplayGainLinear,1e-6f)
        assertEquals(NormalizationSource.REPLAYGAIN to db(-6.0), gc.activeDigitalNormalization)
    }

    /**
     * TA1: a RG-to-LOUDNESS flip inside the window (selector + loudness -9 dB seed) leaves the
     * card's label (REPLAYGAIN) and value (-2 dB) the outgoing track's, the rows' displayed source
     * REPLAYGAIN, the live selector LOUDNESS and the native write UPDATE_PENDING(-9 dB); a
     * DIGITAL-to-HARDWARE sink flip inside the window cannot null the card; at the last boundary
     * the card becomes LOUDNESS at -9 dB on the DIGITAL sink.
     * TA2: toggling the normalization source mid-way through a long gapless track does not relabel
     * or blank the card while the outgoing track's gain is still what the listener hears.
     * TA3: F6 (a) selector sub-case (Juris P1); I-TB-5.
     * Fails if: `setNormalizationSource` / `setRgSink` refresh `displayed` unconditionally, or
     * `activeDigitalNormalization` reads the live selectors.
     */
    @Test
    fun `source and sink flips inside the window - card label and value stay the outgoing track's until the boundary`() {
        val gc = splitController()
        gc.setReplayGain(db(-2.0))
        val captured = commitRg(gc, db(-6.0))
        norms.clear()

        gc.setNormalizationSource(NormalizationSource.LOUDNESS)         // the flip, 5 s into the window
        gc.setLoudnessLevelDb(-9.0f)
        assertEquals(NormalizationSource.LOUDNESS, gc.normalizationSource.value)
        // Rite of the Returned Level (I6): the source flip itself now pushes the factor derived for the new selection (the loudness
        // level is not yet seeded, so unity) and the seed then writes -9 dB; both are UPDATE_PENDING inside the window.
        assertEquals(
            listOf(NormWrite(1.0f, NormalizationWrite.UPDATE_PENDING), NormWrite(db(-9.0), NormalizationWrite.UPDATE_PENDING)),
            norms,
        )
        assertEquals("card label stays REPLAYGAIN", NormalizationSource.REPLAYGAIN to db(-2.0), gc.activeDigitalNormalization)
        assertEquals(NormalizationSource.REPLAYGAIN, gc.displayedNormalizationSource)
        assertEquals(-2.0f, gc.displayedReplayGainDb, 0.001f)

        gc.setRgSink(RgSink.HARDWARE)                                   // a sink flip inside the window
        assertEquals("card is not nulled inside the window", NormalizationSource.REPLAYGAIN to db(-2.0), gc.activeDigitalNormalization)
        assertEquals(RgSink.DIGITAL, gc.displayedRgSink)
        gc.setRgSink(RgSink.DIGITAL)

        boundary(gc, captured)                                          // the last boundary: displayed := live
        assertEquals(NormalizationSource.LOUDNESS to db(-9.0), gc.activeDigitalNormalization)
        assertEquals(NormalizationSource.LOUDNESS, gc.displayedNormalizationSource)
        assertEquals(RgSink.DIGITAL, gc.displayedRgSink)
    }

    /**
     * TA1: with no window, a source flip and a sink flip show on the card and the rows at once.
     * TA2: the Settings toggles behave exactly as before this rite when no gapless boundary is pending.
     * TA3: I-TB-5 (no readout changes meaning); F6 (a) is a window-only deferral.
     * Fails if: `setNormalizationSource` / `setRgSink` stop refreshing `displayed` outside a window.
     */
    @Test
    fun `source and sink flips outside a window show at once`() {
        val gc = splitController()
        gc.setReplayGain(db(-2.0))
        gc.setLoudnessLevelDb(-9.0f)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        assertEquals(NormalizationSource.LOUDNESS to db(-9.0), gc.activeDigitalNormalization)
        gc.setRgSink(RgSink.HARDWARE)
        assertNull(gc.activeDigitalNormalization)
        assertEquals(RgSink.HARDWARE, gc.displayedRgSink)
    }

    /**
     * TA1: a mode toggle inside the window (UPDATE_PENDING, -3 dB) is what the LAST boundary
     * publishes - displayed := live, not the stale capture (-6 dB).
     * TA2: after a toggle made mid-track, the card at the boundary shows the level the player
     * actually applies to the new track.
     * TA3: F6 (a); I-TB-4.
     * Fails if: `onBoundaryReached` publishes `captured` unconditionally.
     */
    @Test
    fun `toggle inside the window - the last boundary shows the live value`() {
        val gc = splitController()
        val captured = commitRg(gc, db(-6.0))
        gc.setReplayGain(db(-3.0))
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.last().write)
        boundary(gc, captured)
        assertEquals(db(-3.0), gc.displayedReplayGainLinear,1e-6f)
    }

    /**
     * TA1: stacked swaps A (0 dB) to B (-6 dB) to C (-12 dB) both pending: the live scalar already
     * holds C, the card holds A; B's boundary shows B's captured state while C is pending; C's
     * boundary (the last) shows C.
     * TA2: through two consecutive gapless changes the card follows each track as it becomes audible.
     * TA3: I-TB-3 (stacked swaps, one entry each); F6 (a).
     * Fails if: the captured state is not carried per commit, or the last-boundary test
     * (`pendingBoundaries() <= 0`) is wrong.
     */
    @Test
    fun `stacked swaps - each boundary shows its own track`() {
        val gc = splitController()
        gc.setReplayGain(1.0f)
        val capturedB = commitRg(gc, db(-6.0))
        val capturedC = commitRg(gc, db(-12.0))
        assertEquals(2, pendingCount.get())
        assertEquals("live already holds C", db(-12.0), gc.replayGainLinear,1e-6f)
        assertEquals(1.0f, gc.displayedReplayGainLinear, 0f)
        boundary(gc, capturedB)
        assertEquals("B shown while C is pending", db(-6.0), gc.displayedReplayGainLinear,1e-6f)
        boundary(gc, capturedC)
        assertEquals(db(-12.0), gc.displayedReplayGainLinear,1e-6f)
    }

    // ------------------------------------------------------------------------------------
    // I-TB-3 marker-loss rule: boundaryCleared collapses the window
    // ------------------------------------------------------------------------------------

    /**
     * TA1: Juris's counterexample at the controller - gains 0 dB then -6 dB, commit, a skip 5 s
     * later (the bridge zeroes its count and fires `boundaryCleared`): displayed == live == -6 dB,
     * the arm is down, and the next seed with NO bracket (the T14 path) is a LIVE write.
     * TA2: skipping shortly after a gapless commit leaves the next track at its own gain, with the
     * card showing it.
     * TA3: I-TB-3 (marker loss: nothing stranded); the native half is proved in the native bench.
     * Fails if: `boundaryCleared` does not collapse `displayed` or leaves the arm set.
     */
    @Test
    fun `skip after the commit - boundaryCleared leaves nothing stranded and a bracketless seed is live`() {
        val gc = splitController()
        gc.setReplayGain(1.0f)
        commitRg(gc, db(-6.0))
        cleared(gc)
        assertFalse(gc.boundaryStagingArmed)
        assertEquals(db(-6.0), gc.displayedReplayGainLinear,1e-6f)
        gc.setReplayGain(db(-1.0))
        assertEquals(NormWrite(db(-1.0), NormalizationWrite.LIVE), norms.last())
        assertEquals(db(-1.0), gc.displayedReplayGainLinear,1e-6f)
        assertFalse("the T14 path never arms", gc.boundaryStagingArmed)
    }

    /**
     * TA1: a commit is pending when the session closes and a NEW transport is built - the
     * dispatcher's capture calls `boundaryCleared()` and reads the live gated factor (`effectiveNormalization()`):
     * displayed collapses to live (-6 dB), the factor pushed at open is -6 dB, and the first write
     * on the new session is LIVE.
     * TA2: stopping or re-opening the DAC session right after a gapless commit starts the new
     * session at the right level, with the right figure on the card.
     * TA3: I-TB-3 (session close/open with a pending factor).
     * Fails if: `effectiveNormalization()` returns anything but the live gated factor, or
     * `boundaryCleared` leaves the old capture displayed.
     */
    @Test
    fun `session close and open with a pending factor - displayed collapses to live and the new session pushes live`() {
        val gc = splitController()
        gc.setReplayGain(db(-2.0))
        commitRg(gc, db(-6.0))
        assertEquals("pending: card still shows the outgoing track", db(-2.0), gc.displayedReplayGainLinear,1e-6f)

        pendingCount.set(0)                                             // clearPendingTransitions (no cleared hook there)
        gc.boundaryCleared()                                            // the dispatcher's new-transport capture
        val pushedAtOpen = gc.effectiveNormalization()

        assertEquals(db(-6.0), pushedAtOpen,1e-6f)
        assertEquals(db(-6.0), gc.displayedReplayGainLinear,1e-6f)
        norms.clear()
        gc.setReplayGain(db(-4.0))                                      // the new session's cold-start seed
        assertEquals(NormWrite(db(-4.0), NormalizationWrite.LIVE), norms.last())
    }

    /**
     * TA1: the bridge's ledger alone closes the window - when a reset site zeroes the count
     * WITHOUT the cleared hook (clearPendingTransitions), the card is
     * still frozen at -2 dB until a write, then the next write is LIVE and unfreezes it (-4 dB).
     * TA2: after a session teardown the card cannot stay frozen on a figure from the old queue.
     * TA3: architect P1-A (one ledger, derived); F6 (a).
     * Fails if: the controller keeps a second count instead of reading `pendingBoundaries()`.
     */
    @Test
    fun `ledger zeroed without the cleared hook - the next write is live and unfreezes the card`() {
        val gc = splitController()
        gc.setReplayGain(db(-2.0))
        commitRg(gc, db(-6.0))
        pendingCount.set(0)                                             // clearPendingTransitions
        assertEquals("still frozen until a write", db(-2.0), gc.displayedReplayGainLinear,1e-6f)
        gc.setReplayGain(db(-4.0))
        assertEquals(NormalizationWrite.LIVE, norms.last().write)
        assertEquals(db(-4.0), gc.displayedReplayGainLinear,1e-6f)
    }

    /**
     * TA1: a discarded boundary (`onBoundaryReached(null)`, the SC24 stale-generation path)
     * collapses displayed to live.
     * TA2: a boundary whose display phase is discarded (the queue changed under it) still leaves
     * the card showing the audible track's gain, not the previous one.
     * TA3: the §SC24 generation-guard comment, QueueEventBridge.kt:1120; queue_charter.md section TR6(a) item 5 / TR6(b) item 6 (F5); F6 (a).
     * Fails if: `onBoundaryReached(null)` leaves `displayed` unchanged.
     */
    @Test
    fun `discarded boundary collapses displayed to live`() {
        val gc = splitController()
        commitRg(gc, db(-6.0))
        boundary(gc, null)
        assertEquals(db(-6.0), gc.displayedReplayGainLinear,1e-6f)
    }

    // ------------------------------------------------------------------------------------
    // The lock: two latch-forced interleavings, each with a liveness sentinel
    // ------------------------------------------------------------------------------------

    /**
     * TA1 (interleaving 1): an IO backstop (loudness -9 dB, LOUDNESS selected) is started from
     * INSIDE the seed. The test waits until the backstop thread is BLOCKED on the controller's
     * monitor (the sentinel: without `normLock` it would have run and finished), then lets the seed
     * write -6 dB. Result: [STAGE(-6 dB), UPDATE_PENDING(-9 dB)], and no LIVE write at all.
     * TA2: a measurement finishing on a background thread at the instant of a gapless commit never
     * steps the outgoing track to the incoming level early (the early step) and never swallows the
     * commit's own stage.
     * TA3: I-TB-3 / I-TB-4; G2 fixup 1 (normLock around decision and act).
     * Fails if: the `synchronized(normLock)` in `setLoudnessGain` / `stageBoundaryAround` is removed
     * (the sentinel times out, or the order inverts).
     */
    @Test
    fun `backstop racing the bracket - blocked until the stage, then pending - never live`() {
        val gc = splitController()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevelDb(-2.0f)
        norms.clear()
        val backstop = Thread { gc.setLoudnessLevelDb(-9.0f) }

        commit(gc) {
            backstop.start()
            assertTrue("sentinel: the backstop is parked on the controller's lock", awaitState(backstop, Thread.State.BLOCKED))
            gc.setLoudnessLevelDb(-6.0f)                                // the seed's write
        }
        backstop.join(5000)
        assertFalse("the backstop completed", backstop.isAlive)

        assertEquals(
            listOf(
                NormWrite(db(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY),
                NormWrite(db(-9.0), NormalizationWrite.UPDATE_PENDING),
            ),
            norms,
        )
        assertTrue("no LIVE write inside or after the bracket", norms.none { it.write == NormalizationWrite.LIVE })
    }

    /**
     * TA1 (interleaving 2): a mode-toggle writer (-3 dB, RG selected) parks on the lock while the
     * seed writes twice (-6 dB, then a correction -5 dB). Result: exactly one STAGE; the seed's
     * second write UPDATE_PENDING (-5 dB); the toggle UPDATE_PENDING (-3 dB) last. Sentinel: the
     * writer observed BLOCKED.
     * TA2: a toggle at the instant of a gapless commit cannot create a second boundary level step.
     * TA3: I-TB-3 (one entry per commit); G2 fixup 1 (no double stage).
     * Fails if: the lock is removed (two writers both see `boundaryStagePending`) or the stage flag
     * is not cleared by the first write.
     */
    @Test
    fun `two writers around one commit - exactly one stage`() {
        val gc = splitController()
        norms.clear()
        val other = Thread { gc.setReplayGain(db(-3.0)) }
        commit(gc) {
            other.start()
            assertTrue("sentinel: the second writer is parked on the lock", awaitState(other, Thread.State.BLOCKED))
            gc.setReplayGain(db(-6.0))
            gc.setReplayGain(db(-5.0))                                  // the seed's own correction
        }
        other.join(5000)
        assertFalse(other.isAlive)
        assertEquals(
            listOf(
                NormWrite(db(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY),
                NormWrite(db(-5.0), NormalizationWrite.UPDATE_PENDING),
                NormWrite(db(-3.0), NormalizationWrite.UPDATE_PENDING),
            ),
            norms,
        )
    }
}
