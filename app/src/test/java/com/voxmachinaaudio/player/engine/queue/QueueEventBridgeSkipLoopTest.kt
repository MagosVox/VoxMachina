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
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.engine.gain.DisplayedNormalization
import com.voxmachinaaudio.player.engine.gain.LoudnessLevel
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.session.EqRoomTailPathTest
import com.voxmachinaaudio.player.engine.session.PassageLaw
import com.voxmachinaaudio.player.engine.session.ScriptedUsbDeviceConnectionShadow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.robolectric.shadows.ShadowLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A skip with its beats matched, through the running pacing loop.
 *
 * RIG, real: the session, its loop, host and assembler, the bridge's tap decision, beat read and cut enqueue, the
 * session's cut with its withdrawal, and the diagnostics publisher. Declared fakes: [RunningLoopRig]'s shell and
 * scripted connection; the ring is [RingTransportSinkShadow]; the beat resolver returns fixed grids; the resampler is a
 * linear interpolator; the EQ and room are a plain delay with a short FIR; both tracks are generated clicks, A on the
 * left channel only and B on the right.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [ScriptedUsbDeviceConnectionShadow::class, RingTransportSinkShadow::class],
    instrumentedPackages = ["com.voxmachinaaudio.player.audio"],
)
class QueueEventBridgeSkipLoopTest {

    private val rate = 44_100
    private val chunk = 441
    private val periodA = 0.5
    private val pA = periodA * rate
    private val span = 2 * rate
    private val seconds = 8
    private val total = seconds * rate
    private val preRoll = rate / 10
    private val scopeJob = Job()
    private val loop = RunningLoopRig(scopeJob)

    @After
    fun tearDown() = runBlocking { scopeJob.cancelAndJoin() }

    internal class Clicks(
        private val total: Int, private val channel: Int, private val first: Double, private val period: Double,
        override val sampleRateHz: Int = 44_100, private val silentForMs: Long = 0L,
    ) : PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var at = 0
        private var since = 0L
        override val isExhausted: Boolean get() = at >= total
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (silentForMs > 0L) {
                if (since == 0L) since = System.nanoTime()
                if (System.nanoTime() - since < silentForMs * 1_000_000L) return 0
            }
            val n = minOf(requestedFrames, total - at).coerceAtLeast(0)
            val length = 64.0 * sampleRateHz / 44_100
            for (i in 0 until n) {
                val t = at + i - first
                val phase = t % period
                target[2 * i] = 0f
                target[2 * i + 1] = 0f
                if (t >= 0 && phase < length) target[2 * i + channel] = if (phase.toInt() % 8 < 4) 0.8f else -0.8f
            }
            at += n
            return n
        }
        override fun close() = Unit
    }

    /** Linear interpolation from the upstream's rate to 44100 Hz. */
    private class Linear(private val up: PcmFloatSource, private val inputRate: Int) : PcmFloatSource {
        override val sampleRateHz = 44_100
        override val channelCount = 2
        override val sourceBitDepth = 24
        private val buf = FloatArray(2 * 4_096)
        private var have = 0
        private var pos = 0.0
        private var done = false
        override val isExhausted: Boolean get() = done
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val step = inputRate / 44_100.0
            var n = 0
            while (n < requestedFrames) {
                if (pos + 1 >= have) {
                    val keep = (have - pos.toInt()).coerceAtLeast(0)
                    System.arraycopy(buf, (have - keep) * 2, buf, 0, keep * 2)
                    pos -= have - keep
                    have = keep
                    val more = FloatArray(2 * 1_024)
                    val got = up.readInterleaved(more, 1_024)
                    if (got == 0) {
                        done = up.isExhausted
                        break
                    }
                    System.arraycopy(more, 0, buf, have * 2, got * 2)
                    have += got
                    continue
                }
                val i = pos.toInt()
                val f = (pos - i).toFloat()
                for (c in 0..1) target[2 * n + c] = buf[2 * i + c] * (1 - f) + buf[2 * i + 2 + c] * f
                pos += step
                n++
            }
            return n
        }
        override fun close() = up.close()
    }

    private var gridB = BeatGrid.NONE

    private fun grid(beat: BeatGrid) =
        TempoGrid(head = beat, tail = beat, firstBlockEndSec = 1_000.0, blockStepSec = 1.0, blocks = emptyList())

    private fun rig(
        decoderPath: DecoderPath = DecoderPath.SOFTWARE_FLAC, inputRate: Int = 44_100,
        eq: EqProcessor? = null, room: ConvolverProcessor? = null, mimeType: String? = null, codec: String? = null,
        outgoing: ((Long) -> TempoGrid?)? = null,
    ): RunningLoopRig.Rig {
        val a = Clicks(seconds * inputRate, 0, 0.0, periodA * inputRate, inputRate)
        return loop.rig(
            a, total.toLong(), seconds * 1000L, transitionSeconds = 0, skipSeconds = 2,
            mimeType = mimeType, codec = codec,
            resolver = { id -> if (outgoing != null) outgoing(id) else grid(if (id == 1L) BeatGrid(periodA, 0.0) else gridB) },
            inputRate = inputRate, decoderPath = decoderPath,
            resampler = if (inputRate == rate) null else { up, _ -> Linear(up, inputRate) },
            setup = { it.activeEqProcessor = eq; it.activeConvolverProcessor = room },
        )
    }

    private fun onsets(signal: FloatArray, from: Int, to: Int): List<Int> {
        val found = ArrayList<Int>()
        var f = from
        while (f < minOf(to, signal.size)) {
            if (abs(signal[f]) > 0.02f) {
                found += f
                f += rate / 5
            } else {
                f++
            }
        }
        return found
    }

    /** The incoming beat, in frames into B, that leaves a wait of [wait] frames for a cut at [cut] with a chain delay [delay]. */
    private fun incomingBeat(stretch: Double, cut: Long, delay: Int, wait: Double): Double =
        (stretch * (delay - cut - wait).mod(pA) - delay).mod(stretch * pA)

    /** One matched skip held, tapped and run out; asserts the publication, the cut, the wait and the beats. */
    private fun matched(
        rig: RunningLoopRig.Rig, stretch: Double, delay: Int, wait: Double, drain: Int = 0, levelAtMix: Any? = null,
        inputRate: Int = 44_100, nativeHold: Boolean = false, duringWait: ((RunningLoopRig.Running) -> Unit)? = null,
    ) {
        val ring = RingTransportSinkShadow.Ring
        val running = loop.startHeld(rig, 6.0, 3_500)
        if (nativeHold) loop.set(rig.bridge, "getPassageNormalizationOnWire", { true }) // after the rig's own default
        var b = 0.0
        var cut = 0L
        try {
            cut = loop.cutIfTappedNow(drain)
            b = incomingBeat(stretch, cut, delay, wait)
            gridB = BeatGrid(stretch * periodA, b / rate)
            ring.drainBeforeWithdraw = drain * RingTransportSinkShadow.BYTES_PER_FRAME
            if (duringWait != null) ring.holdAfter(3)
            val incoming = Clicks(seconds * inputRate, 1, b * inputRate / rate, stretch * periodA * inputRate, inputRate)
            loop.tapNext(rig, rig.b, incoming, total.toLong(), awaitBeats = true, levelAtMix = levelAtMix, incomingRate = inputRate)
            if (duringWait != null) {
                ring.release()
                ring.awaitHeld()
                duringWait(running)
            }
            running.finish()
        } finally {
            running.abort()
        }
        val heard = loop.heard()
        val shown = rig.publisher.diagnostics.value.passageStretch
        assertNotNull("the plan reaches the diagnostics", shown)
        assertEquals(stretch, shown!!.stretch, 1e-6)
        assertEquals((span / shown.stretch).roundToInt(), shown.heldFrames)
        assertTrue("the cut: ${heard.cutFrame} vs $cut", abs(heard.cutFrame - cut) <= chunk)
        val expected = (wait / chunk).roundToInt() * chunk
        val mixStart = preRoll + heard.cutFrame + expected
        val first = onsets(heard.right, preRoll + heard.cutFrame, heard.right.size).first()
        assertTrue("B's first beat after the wait: ${first - mixStart} vs ${b.toInt() + delay}",
            abs(first - mixStart - b - delay) <= 0.020 * rate)
        val from = mixStart + span / 20
        val to = mixStart + span * 8 / 10
        val outgoing = onsets(heard.left, from - rate / 4, to + rate / 4)
        val gaps = onsets(heard.right, from, to).map { x -> outgoing.minOf { abs(it - x) } * 1000.0 / rate }
        assertTrue("beats overlap: $gaps", gaps.size >= 2)
        assertTrue("every beat within 10 ms: $gaps", gaps.all { it <= 10.0 })
        // The next song runs from the mix's start to its own last beat: nothing of its end is cut off by the wait.
        val pB = stretch * pA
        val last = mixStart + delay + b + floor((total - 0.01 * rate - b) / pB) * pB
        val played = onsets(heard.right, preRoll + heard.cutFrame, heard.right.size).last()
        assertTrue("B's last beat: $played vs $last", abs(played - last) <= 0.020 * rate)
        assertTrue("B's last frame is written", heard.right.size >= mixStart + total - chunk)
    }

    private fun room(): ConvolverProcessor {
        val ir = ConvolverIr(FloatArray(16).also { it[0] = 1f }, 16, 1, 44100, 44100, 0f, "short", null, FloatArray(16))
        return ConvolverProcessor(44100, 2, 1024, ir, EqRoomTailPathTest.RoomFirOps())
    }

    /**
     * TA1: stretch 0.91 with a room on and the normalization held natively; Next with 6 s written and a 3.5 s ring;
     *   asserts the figures published, the cut at the ring's guard, B's first beat after a wait of 0.3 s, and every
     *   overlapping beat within 10 ms.
     * TA2: a skip to a faster song lands its beats on the leaving song's.
     * TA3: regression guard over the request, the withdrawal's counter, the wait and the stretched mix.
     */
    @Test
    fun `a skip at 0,91 matches the beats with a room on and a native hold`() {
        val room = room()
        val rig = rig(room = room)
        matched(rig, 0.91, delay = 1024, wait = 0.3 * rate, levelAtMix = level, nativeHold = true)
        room.destroy()
    }

    private val level: (FloatArray, Int, DisplayedNormalization?) -> PassageLaw = { _, _, _ -> PassageLaw.UNITY }

    /**
     * TA1: stretch 1.00 with both tracks resampled from 48000 Hz, the beats placed for no wait, and 100 ms of the ring
     *   draining between the session's fill reading and its withdrawal; asserts as above, the cut 100 ms later.
     * TA2: the match stays on the beat when the DAC has played on while the cut was being made.
     * TA3: regression guard: the cut is what the withdrawal discarded, not what the fill reading said; a wait of zero
     *   still publishes its figures.
     */
    @Test
    fun `a skip with no wait matches through a resampler and a ring that drains under the cut`() {
        matched(rig(inputRate = 48_000), 1.00, delay = 0, wait = 0.0, drain = rate / 10, inputRate = 48_000)
    }

    /**
     * TA1: stretch 1.09 with a graphic EQ of one 256-frame block on and the normalization held at the DAC; asserts as
     *   the first case.
     * TA2: a skip to a slower song stays on the beat with the equalizer on.
     * TA3: regression guard: the chain's delay is in the wait and in the leaving song's beat.
     */
    @Test
    fun `a skip at 1,09 matches the beats with the EQ on and a hardware hold`() {
        val eq = EqProcessor(44100, EqRoomTailPathTest.EqFirOps(256, 16))
        eq.configure(listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK)), 0f, 0f, EqMode.GRAPHIC)
        val rig = rig(eq = eq)
        val running = DisplayedNormalization(NormalizationSource.NONE, RgSink.HARDWARE, 1f, LoudnessLevel.UNITY)
        loop.set(rig.bridge, "getPassageHeardHardwareSnapshot", { running })
        matched(rig, 1.09, delay = 256, wait = 0.3 * rate, levelAtMix = level)
        eq.destroy()
    }

    /**
     * TA1: the session paused at the third chunk of the wait for 400 ms, then resumed; asserts nothing is written while
     *   paused and the run ends matched.
     * TA2: pausing right after Next neither loses the match nor plays on.
     * TA3: regression guard: the wait goes out one chunk a pass.
     */
    @Test
    fun `a pause during the wait holds it and the match survives`() {
        matched(rig(), 1.05, delay = 0, wait = 0.3 * rate, duringWait = { running ->
            val ring = RingTransportSinkShadow.Ring
            running.rig.session.pause()
            ring.release()
            Thread.sleep(150)
            val at = ring.written
            Thread.sleep(300)
            assertEquals("nothing goes out while paused", at, ring.written)
            running.rig.session.resume()
        })
    }

    /** A matched skip held at the third chunk of its wait, where [act] does something; returns what was heard. */
    private fun interrupted(incoming: () -> PcmFloatSource, act: (RunningLoopRig.Running) -> Unit): Pair<RunningLoopRig.Rig, RunningLoopRig.Skip> {
        val rig = rig()
        val ring = RingTransportSinkShadow.Ring
        val running = loop.startHeld(rig, 6.0, 3_500)
        try {
            val cut = loop.cutIfTappedNow()
            gridB = BeatGrid(1.05 * periodA, incomingBeat(1.05, cut, 0, 0.3 * rate) / rate)
            ring.holdAfter(3)
            loop.tapNext(rig, rig.b, incoming(), total.toLong(), awaitBeats = true)
            ring.release()
            ring.awaitHeld()
            act(running)
            running.finish()
        } finally {
            running.abort()
        }
        return rig to loop.heard()
    }

    private fun clicksB() = Clicks(total, 1, 0.1 * rate, 1.05 * pA)

    /**
     * TA1: a seek to the start of B while the wait is going out; asserts the session plays on to its end without an
     *   error, no stretch is shown and no A click follows the wait's three chunks.
     * TA2: seeking right after Next goes where the listener points, with nothing left of the old song.
     * TA3: regression guard: the seek gate stays live during the wait and disposes of the plan.
     */
    @Test
    fun `a seek during the wait drops the skip`() {
        val (rig, heard) = interrupted(::clicksB) { it.rig.session.seekTo(0L) }
        assertNull(rig.publisher.diagnostics.value.passageStretch)
        assertEquals(emptyList<Int>(), onsets(heard.left, preRoll + heard.cutFrame + rate, heard.left.size))
    }

    /**
     * TA1: a second Next during the wait, to a third track; asserts no second fade is decided, the second cut flushes
     *   the ring, the third track's clicks are heard and no stretch is shown.
     * TA2: tapping twice goes to the third song at once.
     * TA3: regression guard: T14 stays live during the wait.
     */
    @Test
    fun `a second tap during the wait cuts to the third track`() {
        val (rig, heard) = interrupted(::clicksB) { running ->
            loop.tapNext(running.rig, running.rig.a, Clicks(rate, 1, 0.0, rate / 4.0), rate.toLong(), awaitBeats = false)
        }
        assertEquals("only the first cut withdrew", 1, RingTransportSinkShadow.Ring.withdrawals.size)
        assertNull(rig.publisher.diagnostics.value.passageStretch)
        assertTrue("the third track plays", onsets(heard.right, 0, heard.right.size).size >= 3)
    }

    /**
     * TA1: stop while the wait is going out; asserts the session's thread ends within 3 s with no error and no stretch.
     * TA2: Stop stops.
     * TA3: regression guard: the wait's `continue` does not outrun the stop request.
     */
    @Test
    fun `stop during the wait ends the session`() {
        val started = System.nanoTime()
        val (rig, _) = interrupted(::clicksB) { it.rig.session.stop() }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 6_000)
        assertNull(rig.publisher.diagnostics.value.passageStretch)
    }

    /**
     * TA1: B gives nothing for its first 600 ms; asserts no stretch is shown, B's first click comes later than the
     *   matched place, and B's clicks keep their own spacing.
     * TA2: a slow next song still follows without a hole, unmatched.
     * TA3: regression guard: a chunk beyond the wait drops the plan.
     */
    @Test
    fun `a late next track drops the match`() {
        val (rig, heard) = interrupted({ Clicks(total, 1, 0.1 * rate, 1.05 * pA, silentForMs = 600L) }) { }
        assertNull(rig.publisher.diagnostics.value.passageStretch)
        val b = onsets(heard.right, 0, heard.right.size)
        assertTrue("B is heard", b.size >= 5)
        assertTrue("after A's extra audio", b.first() > preRoll + heard.cutFrame + 0.3 * rate + 0.1 * rate + chunk)
    }

    /**
     * TA1: A seeked to 4 s before the tap, decoded by the native FLAC path, as PCM in a WAV container and as MP3, then
     *   the MP3 case again with a track boundary committed after the seek; asserts a stretch is published for all but
     *   the seeked MP3.
     * TA2: after a seek a skip is matched only where the position is exact, and the doubt ends with the next track.
     * TA3: local contract: the exact-seek rule. Declared fakes: the click source does not seek, so which frames are
     *   heard is not asserted, and the boundary is stood in by the commit count it advances.
     */
    @Test
    fun `after a seek only an exact source is matched`() {
        class Case(val name: String, val path: DecoderPath, val mime: String, val codec: String, val matches: Boolean, val boundary: Boolean = false)
        for (case in listOf(
            Case("flac", DecoderPath.SOFTWARE_FLAC, "audio/flac", SourceMetadataFactory.ffmpegCodecToEngineName("flac"), true),
            Case("wav", DecoderPath.SOFTWARE_FFMPEG, "audio/wav", SourceMetadataFactory.ffmpegCodecToEngineName("pcm_s24le"), true),
            Case("mp3", DecoderPath.SOFTWARE_FFMPEG, "audio/mpeg", SourceMetadataFactory.ffmpegCodecToEngineName("mp3"), false),
            Case("mp3 after a boundary", DecoderPath.SOFTWARE_FFMPEG, "audio/mpeg", SourceMetadataFactory.ffmpegCodecToEngineName("mp3"), true, boundary = true),
        )) {
            val rig = rig(decoderPath = case.path, mimeType = case.mime, codec = case.codec)
            val ring = RingTransportSinkShadow.Ring
            val running = loop.startHeld(rig, 3.0, 3_500)
            try {
                ring.hold(4L * rate * RingTransportSinkShadow.BYTES_PER_FRAME) // the seek flushes the ring first
                rig.session.seekTo(2L * rate)
                ring.release()
                ring.awaitHeld()
                if (case.boundary) rig.session.drainCommits.incrementAndGet()
                gridB = BeatGrid(1.05 * periodA, 0.1)
                loop.tapNext(rig, rig.b, clicksB(), total.toLong(), awaitBeats = true)
                running.finish()
            } finally {
                running.abort()
            }
            val shown = rig.publisher.diagnostics.value.passageStretch
            assertEquals("${case.name}: $shown", case.matches, shown != null)
        }
    }

    /**
     * TA1: the leaving song's grid has a head beat half a period off and true beats in its later blocks; Next past the
     *   first block; asserts the wait and every overlapping beat as for a true head.
     * TA2: a skip late in a song matches the beat the song has there, not the one it opened with.
     * TA3: regression guard: the outgoing beat is the one of the block at the cut.
     */
    @Test
    fun `the leaving song's beat is taken from the block at the cut`() {
        val rig = rig(outgoing = { id ->
            if (id != 1L) grid(gridB) else TempoGrid(
                head = BeatGrid(periodA, periodA / 2), tail = BeatGrid(periodA, periodA / 2), firstBlockEndSec = 1.0,
                blockStepSec = 1.0, blocks = List(seconds) { BeatGrid(periodA, 0.0) },
            )
        })
        matched(rig, 1.05, delay = 0, wait = 0.3 * rate)
    }

    /**
     * TA1: a matched Next whose 0.3 s wait leaves the next song's frame 0 off the session's, a second hold, and Next
     *   again to a third song; asserts a stretch is published and the third song's beats land on the second's within
     *   10 ms.
     * TA2: a second skip stays on the beat.
     * TA3: regression guard: the position in the leaving song is the cut less that song's offset. Declared fake: the
     *   session's offset is held in the test, as the engine holds it, and the queue is advanced by hand.
     */
    @Test
    fun `a second skip counts from the leaving song's own start`() {
        var offset = 0L
        val s1 = 1.05
        val s2 = 0.95
        val pB = s1 * pA
        var gridC = BeatGrid.NONE
        val rig = rig(outgoing = { id -> grid(if (id == 1L) BeatGrid(periodA, 0.0) else if (id == 2L) gridB else gridC) })
        rig.session.trackOffsetFramesProvider = { offset }
        rig.session.trackOffsetFramesSetter = { offset = it }
        val ring = RingTransportSinkShadow.Ring
        val running = loop.startHeld(rig, 6.0, 3_500)
        try {
            val cut1 = loop.cutIfTappedNow()
            val b = incomingBeat(s1, cut1, 0, 0.3 * rate)
            gridB = BeatGrid(pB / rate, b / rate)
            ring.hold(10L * rate * RingTransportSinkShadow.BYTES_PER_FRAME)
            loop.tapNext(rig, rig.b, Clicks(total, 1, b, pB), total.toLong(), awaitBeats = true)
            ring.release()
            ring.awaitHeld()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!rig.session.skipFadeReady && System.nanoTime() < deadline) Thread.sleep(2)
            assertTrue("fixture: the first skip left an offset: $offset", offset > 0L)
            val queue = loop.field(rig.bridge, "queueManager") as QueueManager
            assertTrue(queue.advanceTo(rig.b))
            rig.publisher.updatePassageStretch(null)
            val first = (ring.withdrawals[0].cutByte / RingTransportSinkShadow.BYTES_PER_FRAME) - preRoll
            val position = loop.cutIfTappedNow() - first - offset
            // (c + D) / s = the leaving beat + D - position - wait, modulo the leaving period.
            val c = (s2 * (b - position - 0.3 * rate).mod(pB)).mod(s2 * pB)
            gridC = BeatGrid(s2 * pB / rate, c / rate)
            loop.tapNext(rig, loop.track(3L, seconds * 1000L), Clicks(total, 0, c, s2 * pB), total.toLong(), awaitBeats = true)
            running.finish()
        } finally {
            running.abort()
        }
        assertNotNull("the second skip is matched", rig.publisher.diagnostics.value.passageStretch)
        val (left, right) = loop.channels()
        val at = (ring.withdrawals[1].cutByte / RingTransportSinkShadow.BYTES_PER_FRAME).toInt() - preRoll
        val mixStart = preRoll + at + (0.3 * rate / chunk).roundToInt() * chunk
        val from = mixStart + span / 20
        val to = mixStart + span * 8 / 10
        val outgoing = onsets(right, from - rate / 4, to + rate / 4)
        val gaps = onsets(left, from, to).map { x -> outgoing.minOf { abs(it - x) } * 1000.0 / rate }
        assertTrue("beats overlap: $gaps", gaps.size >= 2)
        assertTrue("every beat within 10 ms: $gaps", gaps.all { it <= 10.0 })
    }

    /**
     * TA1: a resolver that answers only after the cut is enqueued, against a run with no resolver at all; asserts no
     *   stretch is ever shown and both runs put the same audio in the ring.
     * TA2: a skip that could not read the beats in time sounds as an ordinary skip.
     * TA3: regression guard: the cut takes the grids as they stand and nothing latches them later.
     */
    @Test
    fun `beats read after the cut change nothing`() {
        fun run(late: Boolean): Pair<FloatArray, FloatArray> {
            val answer = CompletableDeferred<Unit>()
            gridB = BeatGrid(1.05 * periodA, 0.1)
            val rig = rig(outgoing = null)
            loop.set(rig.bridge, "resolveTempoGridLive", if (!late) null else {
                val resolve: suspend (Long) -> TempoGrid? = { id ->
                    answer.await()
                    grid(if (id == 1L) BeatGrid(periodA, 0.0) else gridB)
                }
                resolve
            })
            val running = loop.startHeld(rig, 3.0, 3_500)
            try {
                loop.tapNext(rig, rig.b, clicksB(), total.toLong(), awaitBeats = false)
                answer.complete(Unit)
                Thread.sleep(100)
                running.finish()
            } finally {
                running.abort()
            }
            assertNull(rig.publisher.diagnostics.value.passageStretch)
            return loop.channels()
        }
        val today = run(late = false)
        val late = run(late = true)
        for ((x, y) in listOf(today.first to late.first, today.second to late.second)) {
            assertEquals(x.size, y.size)
            val apart = x.indices.count { abs(x[it] - y[it]) > 1e-5f }
            assertEquals("samples apart", 0, apart)
        }
    }

    /**
     * TA1: an equalizer switched on mid-play, then Next 0.2 s later while the ring still holds audio from before it,
     *   against the same run with no grids; then Next 3.8 s after the switch; asserts the first run is refused for the
     *   changed delay and puts the same audio in the ring, and the second is matched.
     * TA2: just after changing a sound setting a skip is ordinary, and matched again once the old audio is gone.
     * TA3: regression guard over the assembler's report of the chain's delay and the host's count since it changed.
     */
    @Test
    fun `a delay change blocks the match until the ring holds only audio from after it`() {
        fun run(after: Double, grids: Boolean): Triple<RunningLoopRig.Rig, Pair<FloatArray, FloatArray>, List<String>> {
            ShadowLog.clear()
            gridB = BeatGrid(1.05 * periodA, 0.1)
            val rig = rig()
            if (!grids) loop.set(rig.bridge, "resolveTempoGridLive", null)
            val eq = EqProcessor(44100, EqRoomTailPathTest.EqFirOps(256, 16))
            eq.configure(listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK)), 0f, 0f, EqMode.GRAPHIC)
            val ring = RingTransportSinkShadow.Ring
            val running = loop.startHeld(rig, 4.0, 3_500)
            try {
                rig.session.activeEqProcessor = eq
                ring.hold(ring.written + (after * rate).toLong() * RingTransportSinkShadow.BYTES_PER_FRAME)
                ring.release()
                ring.awaitHeld()
                loop.tapNext(rig, rig.b, clicksB(), total.toLong(), awaitBeats = grids)
                running.finish()
            } finally {
                running.abort()
                eq.destroy()
            }
            return Triple(rig, loop.channels(), ShadowLog.getLogs().map { it.msg }.filter { it.startsWith("skip beat") })
        }

        val (soon, heard, log) = run(0.2, grids = true)
        assertNull(soon.publisher.diagnostics.value.passageStretch)
        assertTrue("refused for the delay: $log", log.any { "delay changed" in it })
        val today = run(0.2, grids = false).second
        for ((x, y) in listOf(today.first to heard.first, today.second to heard.second)) {
            assertEquals(x.size, y.size)
            assertEquals("samples apart", 0, x.indices.count { abs(x[it] - y[it]) > 1e-5f })
        }
        val (later, _, laterLog) = run(3.8, grids = true)
        assertNotNull("matched once the older audio is gone: $laterLog", later.publisher.diagnostics.value.passageStretch)
    }
}
