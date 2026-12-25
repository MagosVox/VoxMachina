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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageStretchPlan
import com.voxmachinaaudio.player.engine.session.ScriptedUsbDeviceConnectionShadow
import com.voxmachinaaudio.player.engine.session.SessionPayload
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The beat-matched crossfade through the running pacing loop.
 *
 * RIG, real: [PacedStreamingSession.start] on a float payload, its pacing loop, host and assembler; the
 * [SwappablePcmSource] drain swap inside a [HotSwappableResamplerSource] (equal rates, so no kernel); the bridge's
 * publish of the config with its beat fetch, its float-swap staging, its commit and placement, and its audible-boundary
 * application into a real [EngineDiagnosticsPublisher].
 *
 * Declared fakes: the bridge is an allocated shell with stubbed lambdas; the beat resolver is a lambda returning fixed
 * grids (the service's database-backed one is not run); the USB connection is scripted; the sink is
 * [RingTransportSinkShadow]; both tracks are generated clicks, the outgoing on the left channel only and the incoming
 * on the right only, so each can be found in the mixed output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [ScriptedUsbDeviceConnectionShadow::class, RingTransportSinkShadow::class],
    instrumentedPackages = ["com.voxmachinaaudio.player.audio"],
)
class QueueEventBridgeBeatLoopTest {

    private val rate = 44_100
    private val frames = 9 * rate
    private val periodA = 0.5
    private val periodB = 0.525
    private val beatBackA = 0.25
    private val firstBeatB = 0.1
    private val scopeJob = Job()
    private val loop = RunningLoopRig(scopeJob)

    @After
    fun tearDown() = runBlocking { scopeJob.cancelAndJoin() }

    /** Clicks on one channel of a stereo track, the first at [first] frames and then every [period] frames. */
    private class Clicks(private val total: Int, private val channel: Int, private val first: Double, private val period: Double) :
        PcmFloatSource {
        override val sampleRateHz = 44_100
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var at = 0
        override val isExhausted: Boolean get() = at >= total
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, total - at).coerceAtLeast(0)
            for (i in 0 until n) {
                val since = (at + i - first) % period
                val on = at + i >= first && since < 64.0
                target[2 * i] = 0f
                target[2 * i + 1] = 0f
                if (on) target[2 * i + channel] = if (since.toInt() % 8 < 4) 0.8f else -0.8f
            }
            at += n
            return n
        }
        override fun close() = Unit
    }

    private class Run(
        val error: String?,
        val written: Long,
        val emitted: Long,
        val target: Long,
        val preRoll: Long,
        val stretch: CrossfadeStretch?,
        val stretchBeforeBoundary: CrossfadeStretch?,
        val boundaries: Int,
        val mixStart: Long,
        val mixEnd: Long,
        val left: FloatArray,
        val right: FloatArray,
    )

    private fun play(withBeats: Boolean): Run {
        val clicksA = Clicks(frames, 0, (frames - beatBackA * rate) % (periodA * rate), periodA * rate)
        val rig = loop.rig(clicksA, frames.toLong(), 9_000L, transitionSeconds = 2, skipSeconds = 0) { id ->
            if (!withBeats) null else grid(if (id == 1L) BeatGrid(periodA, beatBackA) else BeatGrid(periodB, firstBeatB))
        }
        val session = rig.session
        val bridge = rig.bridge
        val generation = rig.coordinator.currentGeneration.get()

        val clicksB = Clicks(frames, 1, firstBeatB * rate, periodB * rate)
        val payload = SessionPayload.FloatPayload(loop.pipeline(clicksB))

        @Suppress("UNCHECKED_CAST")
        val commit = loop.method("buildDrainSwapCommit").invoke(
            bridge, session, 0, false, rig.a, null, rig.b.displayName, rig.b, generation, payload, rig.meta, 9_000L, null, null,
        ) as (Long) -> Unit
        val stageLocked: (() -> Unit) -> Boolean = { stage -> stage(); true }
        loop.method("stageFloatSwap").invoke(
            bridge,
            QueueCommand.SwapSource(fromTrack = rig.a, request = rig.b, payload = payload, generation = generation),
            session, payload, frames.toLong(), generation, rig.b.displayName,
            { rig.coordinator.currentGeneration.get() }, false, commit, stageLocked,
        )

        var stretch: CrossfadeStretch? = null
        var before: CrossfadeStretch? = null
        var boundaries = 0
        var mixStart = -1L
        var mixEnd = -1L
        session.onBoundaryReached = { epoch ->
            before = rig.publisher.diagnostics.value.passageStretch
            mixStart = session.passageMixStartFrames
            mixEnd = session.passageMixEndFrames
            bridge.handleBoundaryEvent(epoch)
            stretch = rig.publisher.diagnostics.value.passageStretch
            boundaries++
        }

        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread({ session.start() }, "beat-loop-session")
        worker.setUncaughtExceptionHandler { _, t -> failure.set(t) }
        worker.start()
        try {
            worker.join(20_000)
            assertTrue("the session must run to its end", !worker.isAlive)
        } finally {
            session.stop()
            worker.join(5_000)
        }
        failure.get()?.let { throw it }

        val (left, right) = loop.channels()
        val total = left.size
        val emitted = session.framesEmitted
        return Run(
            error = session.lastError(),
            written = total.toLong(),
            emitted = emitted,
            target = (PacedStreamingSession::class.java.getDeclaredField("_targetFrames")
                .also { it.isAccessible = true }.get(session) as AtomicLong).get(),
            preRoll = total - emitted,
            stretch = stretch,
            stretchBeforeBoundary = before,
            boundaries = boundaries,
            mixStart = mixStart,
            mixEnd = mixEnd,
            left = left,
            right = right,
        )
    }

    private fun grid(beat: BeatGrid) =
        TempoGrid(head = beat, tail = beat, firstBlockEndSec = 0.0, blockStepSec = 0.0, blocks = emptyList())

    /** The frames at which a click starts in [signal] between [from] and [to]. */
    private fun onsets(signal: FloatArray, from: Int, to: Int): List<Int> {
        val found = ArrayList<Int>()
        var f = from
        while (f < to) {
            if (kotlin.math.abs(signal[f]) > 0.03f) {
                found += f
                f += rate / 5
            } else {
                f++
            }
        }
        return found
    }

    /** For each incoming click in the middle of the overlap, the distance to the nearest outgoing one, in ms. */
    private fun gapsMs(run: Run, start: Long, span: Long): List<Double> {
        val from = (run.preRoll + start + span / 10).toInt()
        val to = (run.preRoll + start + span * 8 / 10).toInt()
        val outgoing = onsets(run.left, from - rate / 4, to + rate / 4)
        return onsets(run.right, from, to).map { b -> outgoing.minOf { kotlin.math.abs(it - b) } * 1000.0 / rate }
    }

    /**
     * TA1: two 9 s click tracks at 120 and 114.3 BPM, a 2 s fade, played by the running loop with the bridge's beat
     *   fetch, staging, commit, placement and boundary; asserts the arm happens once at A - h, the target ends at
     *   A - h + B and every frame of it is written, the marker covers round(h * 1.05), each incoming click in the middle
     *   of the overlap has an outgoing click within 10 ms, and the stretch appears in the diagnostics at the audible
     *   boundary and not before.
     * TA2: two tracks of different tempo crossfade with their beats together, and the screens say the outgoing one was
     *   stretched when the listener hears the change.
     * TA3: regression guard on every link between the fetched beats and the heard mix; fakes as the class states.
     */
    @Test
    fun `the running loop matches the beats of two tracks`() {
        val run = play(withBeats = true)
        assertNull(run.error)
        assertEquals("one audible boundary", 1, run.boundaries)
        assertNull("not shown before the boundary", run.stretchBeforeBoundary)
        val stretch = run.stretch
        assertNotNull("a plan was latched and reached the diagnostics", stretch)
        assertEquals(periodB / periodA, stretch!!.stretch, 1e-9)
        val h = stretch.heldFrames.toLong()
        val span = PassageStretchPlan.spanFor(h, stretch.stretch)
        assertEquals(frames - h + frames, run.target)
        assertEquals(run.target, run.emitted)
        assertEquals(frames - h, run.mixStart)
        assertEquals(frames - h + span, run.mixEnd)
        val gaps = gapsMs(run, run.mixStart, span)
        assertTrue("at least two beats overlap: $gaps", gaps.size >= 2)
        assertTrue("every beat coincides: $gaps ms", gaps.all { it <= 10.0 })
    }

    /**
     * TA1: the same run with a resolver that knows no beats; asserts the fade still happens (the target loses its 2 s of
     *   frames and the marker covers the same), no stretch reaches the diagnostics, and the clicks of the two tracks do
     *   not all coincide.
     * TA2: a pair without beats crossfades as it always has.
     * TA3: the control for the test above: its coincidence check fails on an unmatched fade.
     */
    @Test
    fun `without beats the same run is the plain fade`() {
        val run = play(withBeats = false)
        assertNull(run.error)
        assertEquals(1, run.boundaries)
        assertNull(run.stretch)
        val fade = 2L * rate
        assertEquals(frames - fade + frames, run.target)
        assertEquals(run.target, run.emitted)
        assertEquals(frames - fade, run.mixStart)
        assertEquals(frames.toLong(), run.mixEnd)
        val gaps = gapsMs(run, run.mixStart, fade)
        assertTrue("an unmatched pair drifts apart: $gaps ms", gaps.any { it > 10.0 })
    }

    /**
     * TA1: a 12 s click track skipped 10 s into the write, 3 s skip fade, no beats; asserts one withdrawal, the cut one
     *   guard (200 ms) past what had been heard, the incoming track's first click at the cut plus its own first beat, the
     *   outgoing clicks still at their own places through the fade and silent after it, and B played whole from the cut.
     * TA2: a skip fades from where the listener is, and nothing of the next track is lost.
     * TA3: regression guard for the unmatched skip through the running loop; control for the matched one.
     */
    @Test
    fun `a skip without beats mixes from the cut`() {
        val total = 12 * rate
        val rig = loop.rig(Clicks(total, 0, 0.0, periodA * rate), total.toLong(), 12_000L, 0, 3) { null }
        val result = loop.skip(rig, Clicks(total, 1, firstBeatB * rate, periodB * rate), total.toLong(), 10.0)
        val preRoll = rate / 10
        val cut = preRoll + result.cutFrame
        val span = 3 * rate
        assertTrue("the ring held more than was copied", result.withdrawal.discarded >= result.withdrawal.copied)
        assertEquals("A untouched up to the cut and B whole after it", cut + total, result.left.size)
        val b = onsets(result.right, 0, result.right.size)
        assertTrue("B starts at the cut: ${b.first()} vs $cut", kotlin.math.abs(b.first() - cut - (firstBeatB * rate).toInt()) <= 8)
        val a = onsets(result.left, cut, result.left.size)
        assertTrue("A goes on through the fade: $a", a.size >= 3)
        for (onset in a) {
            val since = (onset - preRoll) % (periodA * rate).toInt()
            assertTrue("A at its own place: $since", since <= 8)
            assertTrue("A is gone after the fade", onset < cut + span)
        }
    }
}
