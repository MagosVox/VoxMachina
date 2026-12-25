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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.engine.session.ScriptedUsbDeviceConnectionShadow
import com.voxmachinaaudio.player.engine.session.SessionPayload
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * A skip whose cut lands before the end of an earlier crossfade that is already written: what is cut away still hears
 * the earlier mix, so no beat match may be made.
 *
 * RIG: [RunningLoopRig], with the writer held after the earlier mix has been written whole (the host is idle) and the
 * ring still holding part of it. Declared fakes: the session's track offset is held in the test, as the engine holds
 * it, and after an earlier skip the queue is advanced by hand.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [ScriptedUsbDeviceConnectionShadow::class, RingTransportSinkShadow::class],
    instrumentedPackages = ["com.voxmachinaaudio.player.audio"],
)
class QueueEventBridgeSkipInMixTest {

    private val rate = 44_100
    private val preRoll = rate / 10
    private val periodA = 0.5
    private val pA = periodA * rate
    private val pB = 1.05 * pA
    private val pC = 0.95 * pB
    private val span = 2L * rate // the skip slider's 2 s
    private val ringMs = 3_500
    // The cut lands this far behind what has been written: the ring less the guard.
    private val behind = ringMs / 1000.0 - 0.1
    private val scopeJob = Job()
    private val loop = RunningLoopRig(scopeJob)

    @After
    fun tearDown() = runBlocking { scopeJob.cancelAndJoin() }

    private class Heard(val left: FloatArray, val right: FloatArray, val shown: Any?, val log: List<String>)

    private fun grid(beat: BeatGrid) =
        TempoGrid(head = beat, tail = beat, firstBlockEndSec = 1_000.0, blockStepSec = 1.0, blocks = emptyList())

    private fun clicks(seconds: Int, channel: Int, first: Double, period: Double) =
        QueueEventBridgeSkipLoopTest.Clicks(seconds * rate, channel, first, period)

    private fun held(at: Double) {
        val ring = RingTransportSinkShadow.Ring
        ring.hold((at * rate).toLong() * RingTransportSinkShadow.BYTES_PER_FRAME)
        ring.release()
        ring.awaitHeld()
    }

    /** The premise every case rests on: the mix is written whole, and the cut a tap would make now is at [cut]. */
    private fun premise(rig: RunningLoopRig.Rig, origin: Long) {
        val written = RingTransportSinkShadow.Ring.written / RingTransportSinkShadow.BYTES_PER_FRAME - preRoll - origin
        val cut = loop.cutIfTappedNow() - origin
        val end = rig.session.passageMixEndFrames
        assertTrue("fixture: the mix is written: $written of $end", written > end)
        assertTrue("fixture: the cut $cut is before the mix's end $end", cut < end)
        assertTrue("fixture: the host is idle again", rig.session.skipFadeReady)
        val pending = loop.field(rig.bridge, "pendingTransitionCount") as java.util.concurrent.atomic.AtomicInteger
        assertEquals("fixture: no boundary is still to come", 0, pending.get())
    }

    private fun result(rig: RunningLoopRig.Rig): Heard {
        val (left, right) = loop.channels()
        return Heard(
            left, right, rig.publisher.diagnostics.value.passageStretch,
            ShadowLog.getLogs().map { it.msg }.filter { it.startsWith("skip beat") },
        )
    }

    /** A fades into B on its own and unmatched; Next to C with the cut [into] seconds past the start of A. */
    private fun afterNaturalFade(into: Double, beats: Boolean): Heard {
        val seconds = 9
        var offset = 0L
        val rig = loop.rig(
            clicks(seconds, 0, 0.0, pA), (seconds * rate).toLong(), seconds * 1000L, transitionSeconds = 2, skipSeconds = 2,
        ) { id -> if (id == 1L) null else grid(if (id == 2L) BeatGrid(pB / rate, 0.1) else BeatGrid(pC / rate, 0.1)) }
        loop.set(rig.bridge, "setTrackOffsetFrames", { frames: Long -> offset = frames })
        rig.session.trackOffsetFramesProvider = { offset }
        rig.session.trackOffsetFramesSetter = { offset = it }
        val generation = rig.coordinator.currentGeneration.get()
        val payload = SessionPayload.FloatPayload(loop.pipeline(clicks(seconds, 1, 0.1 * rate, pB)))
        @Suppress("UNCHECKED_CAST")
        val commit = loop.method("buildDrainSwapCommit").invoke(
            rig.bridge, rig.session, 0, false, rig.a, null, rig.b.displayName, rig.b, generation, payload, rig.meta,
            seconds * 1000L, null, null,
        ) as (Long) -> Unit
        val stageLocked: (() -> Unit) -> Boolean = { stage -> stage(); true }
        loop.method("stageFloatSwap").invoke(
            rig.bridge,
            QueueCommand.SwapSource(fromTrack = rig.a, request = rig.b, payload = payload, generation = generation),
            rig.session, payload, (seconds * rate).toLong(), generation, rig.b.displayName,
            { rig.coordinator.currentGeneration.get() }, false, commit, stageLocked,
        )
        rig.session.onBoundaryReached = { epoch -> rig.bridge.handleBoundaryEvent(epoch) }
        ShadowLog.clear()
        val running = loop.startHeld(rig, into + behind - 0.05, ringMs)
        try {
            // The loop polls boundaries on a 100 ms clock: let it elapse, then write a few more chunks.
            Thread.sleep(150)
            held(into + behind)
            val queue = loop.field(rig.bridge, "queueManager") as QueueManager
            assertEquals("fixture: the boundary has passed", rig.b.uriString, queue.currentTrack()!!.uriString)
            premise(rig, origin = 0L)
            if (!beats) loop.set(rig.bridge, "resolveTempoGridLive", null)
            loop.tapNext(
                rig, loop.track(3L, seconds * 1000L), clicks(seconds, 0, 0.1 * rate, pC), (seconds * rate).toLong(),
                awaitBeats = beats,
            )
            running.finish()
        } finally {
            running.abort()
        }
        return result(rig)
    }

    /**
     * Next from A to B, matched with a 0.3 s wait when [firstMatched], else with no grid for A; then Next to C with the
     * cut [into] seconds past the first cut.
     */
    private fun afterSkip(firstMatched: Boolean, into: Double): Heard {
        val seconds = 8
        val total = (seconds * rate).toLong()
        var offset = 0L
        var first = 0.13 * rate
        var gridB = BeatGrid.NONE
        val rig = loop.rig(clicks(seconds, 0, 0.0, pA), total, seconds * 1000L, transitionSeconds = 0, skipSeconds = 2) { id ->
            when (id) {
                1L -> if (firstMatched) grid(BeatGrid(periodA, 0.0)) else null
                2L -> grid(gridB)
                else -> grid(BeatGrid(pC / rate, 0.1))
            }
        }
        rig.session.trackOffsetFramesProvider = { offset }
        rig.session.trackOffsetFramesSetter = { offset = it }
        ShadowLog.clear()
        val running = loop.startHeld(rig, 6.0, ringMs)
        try {
            if (firstMatched) {
                // The beat of B that leaves a 0.3 s wait at this cut.
                first = (1.05 * (-loop.cutIfTappedNow() - 0.3 * rate).mod(pA)).mod(pB)
            }
            gridB = BeatGrid(pB / rate, first / rate)
            loop.tapNext(rig, rig.b, clicks(seconds, 1, first, pB), total, awaitBeats = firstMatched)
            // The first cut, in frames after the pre-roll: B's session count starts here.
            val ring = RingTransportSinkShadow.Ring
            ring.holdAfter(1)
            ring.release()
            ring.awaitHeld()
            val origin = ring.withdrawals.first().cutByte / RingTransportSinkShadow.BYTES_PER_FRAME - preRoll
            held(origin / rate.toDouble() + into + behind)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!rig.session.skipFadeReady && System.nanoTime() < deadline) Thread.sleep(2)
            premise(rig, origin)
            if (firstMatched) {
                assertNotNull("fixture: the first skip was matched", rig.publisher.diagnostics.value.passageStretch)
                // Past the span and short of wait plus span: inside the mix only if its end moved with the wait.
                val cut = loop.cutIfTappedNow() - origin
                assertTrue("fixture: the cut $cut against $span and ${offset + span}", cut > span && cut < offset + span)
            }
            val queue = loop.field(rig.bridge, "queueManager") as QueueManager
            assertTrue(queue.advanceTo(rig.b))
            ShadowLog.clear()
            loop.tapNext(rig, loop.track(3L, seconds * 1000L), clicks(seconds, 0, 0.1 * rate, pC), total, awaitBeats = true)
            running.finish()
        } finally {
            running.abort()
        }
        return result(rig)
    }

    private fun assertRefusedForTheEarlierMix(heard: Heard) {
        assertTrue(
            "refused for the earlier mix: ${heard.log}",
            heard.log.any { it.startsWith("skip beat plan refused") && "an earlier mix is still sounding at the cut" in it },
        )
        assertTrue("no plan: ${heard.log}", heard.log.none { it.startsWith("skip beat plan latched") })
        assertNull("no stretch is shown", heard.shown)
    }

    /**
     * TA1: A fades into B through the running loop, the mix written whole and the boundary passed; Next to C, whose
     *   beats B's could match, with the cut inside that mix; asserts the match is refused for the earlier mix, no stretch
     *   is shown and both channels equal, sample for sample, the same skip with no grids.
     * TA2: Next pressed while two songs are still crossfading is an ordinary skip.
     * TA3: regression guard: the cut is compared with the end of the last marked mix.
     */
    @Test
    fun `a skip inside a natural mix that still sounds is an ordinary skip`() {
        val today = afterNaturalFade(into = 7.6, beats = false)
        val heard = afterNaturalFade(into = 7.6, beats = true)
        assertRefusedForTheEarlierMix(heard)
        assertArrayEquals("left", today.left, heard.left, 0f)
        assertArrayEquals("right", today.right, heard.right, 0f)
    }

    /**
     * TA1: an unmatched Next from A to B, its mix written whole, then Next to C with the cut 1 s into that mix; asserts
     *   the match is refused for the earlier mix and no stretch is shown.
     * TA2: a second Next during the first one's fade is not matched.
     * TA3: regression guard: the mix a skip marked counts like a natural one.
     */
    @Test
    fun `a skip inside an earlier skip's mix is not matched`() =
        assertRefusedForTheEarlierMix(afterSkip(firstMatched = false, into = 1.0))

    /**
     * TA1: a matched Next from A to B with a 0.3 s wait, then Next to C with the cut 2.15 s after the first: past the
     *   2 s span, short of wait plus span; asserts as above.
     * TA2: a second Next while the fade still sounds, later by the wait, is not matched.
     * TA3: regression guard: the marked end moves with the wait.
     */
    @Test
    fun `a skip past the span but inside a mix the wait moved is not matched`() =
        assertRefusedForTheEarlierMix(afterSkip(firstMatched = true, into = 2.15))
}
