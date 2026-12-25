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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import com.voxmachinaaudio.player.heretical.HereticalController
import com.voxmachinaaudio.player.heretical.HereticalLifecycleManager
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.HereticalSanctumEmitter
import com.voxmachinaaudio.player.heretical.PenitentGrantState
import com.voxmachinaaudio.player.heretical.WaywardCredit
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplePlan
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a Heretical listener gets from one song with every sound effect off: the samples, the end, the position,
 * the level and the listening record. Every figure is worked by hand from the signal fed in, so the expectations do
 * not depend on how the session is put together inside.
 *
 * DECLARED SEAMS: the real [HereticalStreamingSession] (and, where stated, the real [HereticalLifecycleManager]) over the real
 * [HereticalAudioTrackSink] under Robolectric, stacked as the factory's AudioTrack arm stacks it: decoded signal, BassPrint
 * wrapper (empty), the real [HotSwappableResamplerSource], effects wrapper (empty), the real [HereticalGainStage]; the session
 * closes and watches the wrapper under the resampler. Three fakes: the decoded signal, the resampler kernel (the native one does not load
 * on the JVM) and the last step, which records the float samples where the quantizer would take them.
 *
 * LIMITS: the stack is assembled here, not by the session factory (the factory cannot get past the native decoder on the
 * JVM). The samples after a seek inside a real file are not reachable. Real effect tails are native.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalPlaybackWithEffectsOffTest {

    // ------------------------------------------------------------------------------------------------ fakes

    /** [total] stereo frames of [valueAt] on the left and its negation on the right. */
    private class Signal(private val total: Int, override val sampleRateHz: Int = IN_RATE, private val valueAt: (Int) -> Float) : PcmFloatSource {
        private var at = 0
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean get() = at >= total
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, total - at)
            for (i in 0 until n) {
                target[i * 2] = valueAt(at + i)
                target[i * 2 + 1] = -valueAt(at + i)
            }
            at += n
            return n
        }
        override fun close() {}
    }

    /** An exact 2x kernel: each input frame twice; an odd request carries one frame. */
    private class Doubler(private val up: PcmFloatSource, private val plan: ResamplePlan) : PcmFloatSource {
        private var carry: FloatArray? = null
        private val tmp = FloatArray(4096 * 2)
        override val sampleRateHz: Int get() = plan.targetRateHz
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean get() = carry == null && up.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            var out = 0
            carry?.let { if (requestedFrames > 0) { target[0] = it[0]; target[1] = it[1]; out = 1; carry = null } }
            val want = minOf((requestedFrames - out + 1) / 2, 4096)
            val n = if (want > 0) up.readInterleaved(tmp, want) else 0
            for (i in 0 until n) for (k in 0 until 2) {
                if (out < requestedFrames) {
                    target[out * 2] = tmp[i * 2]; target[out * 2 + 1] = tmp[i * 2 + 1]; out++
                } else carry = floatArrayOf(tmp[i * 2], tmp[i * 2 + 1])
            }
            return out
        }
        override fun close() {}
    }

    /** A kernel with look-ahead: it keeps [held] frames back until its input ends, then flushes them. */
    private class Holdback(private val up: PcmFloatSource, private val held: Int) : PcmFloatSource {
        private val fifo = ArrayDeque<Float>()
        private val tmp = FloatArray(4096 * 2)
        override val sampleRateHz = OUT_RATE
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean get() = fifo.isEmpty() && up.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            while (!up.isExhausted && fifo.size / 2 < held + requestedFrames) {
                val n = up.readInterleaved(tmp, 4096)
                if (n <= 0) break
                for (i in 0 until n * 2) fifo.addLast(tmp[i])
            }
            val ready = fifo.size / 2 - if (up.isExhausted) 0 else held
            val n = minOf(requestedFrames, maxOf(ready, 0))
            for (i in 0 until n * 2) target[i] = fifo.removeFirst()
            return n
        }
        override fun close() {}
    }

    /** Arms the effects wrapper's owed tail when its upstream first ends (the real tails are native). */
    private class ArmsTail(private val up: PcmFloatSource, private val tail: Int) : PcmFloatSource by up {
        lateinit var effects: HereticalDspChainSource
        private var armed = false
        override val isExhausted: Boolean
            get() = up.isExhausted.also { ended ->
                if (ended && !armed) {
                    armed = true
                    effects.javaClass.getDeclaredField("tailRemaining").apply { isAccessible = true }.setInt(effects, tail)
                }
            }
    }

    /** The last step: records every float frame the session pulls; hands the session 16-bit sized silence. */
    private class Recorder(private val top: PcmFloatSource) : HereticalAudioSource {
        private val tmp = FloatArray(4096 * 2)
        val samples = ArrayList<Float>()
        val frames: Int get() = samples.size / 2
        var beforeRead: (read: Int) -> Unit = {}
        private var reads = 0
        override val isExhausted: Boolean get() = top.isExhausted
        override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
            beforeRead(reads++)
            val n = top.readInterleaved(tmp, minOf(maxBytes / 4, 4096))
            if (n <= 0) return 0
            for (i in 0 until n * 2) samples.add(tmp[i])
            return n * 4
        }
        override fun close() {}
        fun left() = FloatArray(frames) { samples[it * 2] }
        fun right() = FloatArray(frames) { samples[it * 2 + 1] }
    }

    // ------------------------------------------------------------------------------------------------ the one place the session is built

    private class Rig(val session: HereticalStreamingSession, val out: Recorder, val dispatched: AtomicInteger)

    private fun rig(
        top: PcmFloatSource,
        underResampler: HereticalDspChainSource,
        outRate: Int,
        targetFrames: Long,
        gain: HereticalGainStage? = null,
        seekBase: Long = 0L,
        probedMs: Long = -1L,
        deviceKey: String? = null,
    ): Rig {
        val out = Recorder(top)
        val dispatched = AtomicInteger()
        val session = HereticalStreamingSession(
            sink = HereticalAudioTrackSink(
                format = HereticalAudioFormat(outRate, AudioFormat.ENCODING_PCM_16BIT, 4096), preferredDevice = null,
                onRoutingChanged = { _, _ -> },
            ),
            source = out, targetFrames = targetFrames, sampleRateHz = outRate, wakeLock = null,
            diagnosticSnapshot = HereticalDiagnosticsSnapshot(
                codec = null, sampleRateHz = outRate, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake",
                profile = null, isDsdSource = false, dsdRateLabel = null, dsdFrequencyHz = 0L, sourceFormatLabel = "FLAC",
                sourceBitsPerSample = 16,
            ),
            probedDurationMs = probedMs,
            dispatchEvent = { dispatched.incrementAndGet() },
            seekBaseFrames = seekBase,
            gainStage = gain,
            sessionSource = underResampler,
            resolvedDeviceKey = deviceKey,
        )
        return Rig(session, out, dispatched)
    }

    private fun noEffects(up: PcmFloatSource) = HereticalDspChainSource(up, null, null, null, null)

    private fun resampler(inner: PcmFloatSource, inRate: Int, outRate: Int, kernel: (PcmFloatSource, ResamplePlan) -> PcmFloatSource) =
        HotSwappableResamplerSource(
            inner = inner, inputRateHz = inRate, outputRateHz = outRate, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = kernel,
            resamplerCeilingExceeded = { _, _, _, _ -> false },
            replayWindow = { _, _, _, _ -> null },
            stageExecutor = java.util.concurrent.Executor { it.run() },
        )

    /** The factory's AudioTrack order with no effect on. */
    private fun stack(
        signal: PcmFloatSource, outRate: Int, targetFrames: Long, level: Float = 1.0f, seekBase: Long = 0L,
    ): Rig {
        val inner = noEffects(signal)
        val effects = noEffects(resampler(inner, IN_RATE, outRate) { up, plan -> Doubler(up, plan) })
        val gain = HereticalGainStage(effects, GainState(level))
        return rig(gain, inner, outRate, targetFrames, gain, seekBase = seekBase)
    }

    private fun ramp(i: Int): Float = ((i % 1024) + 1) / 4096f

    // ------------------------------------------------------------------------------------------------ samples

    /**
     * TA1 (what tested): 10,000 frames of a known ramp at 48 kHz, output 48 kHz, unity gain: the recorded samples equal the input
     *   frame for frame, both channels, 10,000 frames, COMPLETED.
     * TA2 (user-observable): with every effect off a song at the output's own rate reaches the output untouched and whole.
     * TA3 (semantics): charter.PE4 (the level on this path is Android's): no default attenuation; local contract: no frame dropped or repeated.
     */
    @Test
    fun `at equal rates the output is the input, frame for frame`() {
        val r = stack(Signal(10_000, valueAt = ::ramp), IN_RATE, 10_000L + IN_RATE)
        r.session.start()
        assertEquals(SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertArrayEquals(FloatArray(10_000) { ramp(it) }, r.out.left(), 0f)
        assertArrayEquals(FloatArray(10_000) { -ramp(it) }, r.out.right(), 0f)
    }

    /**
     * TA1 (what tested): the same ramp, 48 kHz to 96 kHz through the exact 2x kernel: output frame n equals input frame n / 2,
     *   20,000 frames.
     * TA2 (user-observable): with effects off a resampled song is the resampler's output and nothing else.
     * TA3 (semantics): local contract: nothing is added or removed between the resampler and the output.
     */
    @Test
    fun `at a rate change the output is the resampler's output, sample for sample`() {
        val r = stack(Signal(10_000, valueAt = ::ramp), OUT_RATE, 20_000L + OUT_RATE)
        r.session.start()
        assertEquals(SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertArrayEquals(FloatArray(20_000) { ramp(it / 2) }, r.out.left(), 0f)
        assertArrayEquals(FloatArray(20_000) { -ramp(it / 2) }, r.out.right(), 0f)
    }

    /**
     * TA1 (what tested): a session born after a seek (96,000 frames) with the worker's unknown ceiling as its target, over a
     *   decoder that stands at ramp index 500: it plays ramp indices 500 to 9,999, 9,500 frames from the first one, COMPLETED.
     * TA2 (user-observable): after a seek the song resumes at once from the decoder's point, with nothing before it and nothing lost.
     * TA3 (semantics): local contract of seek-via-restart: the seek offset moves the reported position only, never the audio or the
     *   content bound. LIMIT: the decoder's own seek is native and is not run.
     */
    @Test
    fun `after a seek the output begins at the decoder's point and runs to the end`() {
        val r = stack(Signal(9_500) { ramp(500 + it) }, IN_RATE, Long.MAX_VALUE / 2, seekBase = 96_000L)
        r.session.start()
        assertEquals(SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertArrayEquals(FloatArray(9_500) { ramp(500 + it) }, r.out.left(), 0f)
    }

    /**
     * TA1 (what tested): constant 0.25 input, a song born at level 0.5, 12,000 frames: frame t of the first 4,096 is
     *   0.25 * (1 - t / 8192) (the stage's ramp from unity), every later frame 0.125.
     * TA2 (user-observable): a levelled song starts and holds its level as it did: the same short slide at the start, then steady.
     * TA3 (semantics): local contract of the gain stage, applied once (applied twice it would settle at 0.0625).
     */
    @Test
    fun `a levelled song starts with the same ramp and holds the same level`() {
        val r = stack(Signal(12_000) { 0.25f }, IN_RATE, 12_000L + IN_RATE, level = 0.5f)
        r.session.start()
        val expected = FloatArray(12_000) { if (it < 4096) 0.25f * (1f - it / 8192f) else 0.125f }
        assertArrayEquals(expected, r.out.left(), 0f)
    }

    /**
     * TA1 (what tested): the session's own level update, sent before the second read: the first chunk is 0.25, the second
     *   slides from 1 to 0.5, the third is 0.125.
     * TA2 (user-observable): changing ReplayGain during a song changes the level of that song, without a restart.
     * TA3 (semantics): local contract: a level update reaches the stage this session plays through.
     */
    @Test
    fun `a level change during the song reaches the song that is playing`() {
        val r = stack(Signal(12_000) { 0.25f }, IN_RATE, 12_000L + IN_RATE)
        r.out.beforeRead = { read -> if (read == 1) r.session.updateGain(GainState(0.5f)) }
        r.session.start()
        val out = r.out.left()
        assertEquals(0.25f, out[4095], 0f)
        assertEquals(0.25f, out[4096], 0f)
        assertEquals(0.25f * (1f - 2048 / 8192f), out[6144], 0f)
        assertEquals(0.125f, out[8192], 0f)
        assertEquals(0.125f, out[11_999], 0f)
    }

    // ------------------------------------------------------------------------------------------------ the end of a song

    /**
     * TA1 (what tested): 10,000 content frames with one click on the last, through a resampler that holds 700 frames back until
     *   its input ends, under an effects wrapper owing 132,095 tail frames (a 131,072-tap room); the session's content target is
     *   10,000 + 96,000. It pulls 10,000 + 132,095 = 142,095 frames, the click comes out once, at frame 9,999, and only silence
     *   follows.
     * TA2 (user-observable): the last instant of a song and the whole ring-out after it are heard once each: nothing cut at the
     *   duration mark, nothing doubled.
     * TA3 (semantics): Doctrine/BUFFER_INGRESS_CHARTER.md (end of stream is an empty read from an exhausted upstream) and
     *   Doctrine/architecture.md (the resampler is not exhausted while any tail remains).
     */
    @Test
    fun `the resampler's flush and the effects' tail after it come out once each`() {
        val inner = noEffects(Signal(10_000, sampleRateHz = 44_100) { if (it == 9_999) 0.5f else 0f })
        val arming = ArmsTail(resampler(inner, 44_100, OUT_RATE) { up, _ -> Holdback(up, 700) }, tail = 132_095)
        val effects = noEffects(arming)
        arming.effects = effects
        val r = rig(effects, inner, OUT_RATE, targetFrames = 10_000L + OUT_RATE)
        r.session.start()
        assertEquals(SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertEquals(142_095, r.out.frames)
        val out = r.out.left()
        assertEquals(listOf(9_999), out.indices.filter { out[it] != 0f })
    }

    // ------------------------------------------------------------------------------------------------ position, duration, listening record

    private class OneSong : HereticalQueueSource {
        override val currentTrackUri: String? = "content://song/42"
        override val currentTrackTitle: String? = "t"
        override val currentTrackArtist: String? = "a"
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = -1L
        override val currentTrackSongId: Long? = 42L
        override fun advance() {}
        override fun previous() {}
    }

    private class Ledger : HereticalSanctumEmitter {
        val rows = CopyOnWriteArrayList<List<Any?>>()
        override fun recordHereticalSessionStart(ts: Long, deviceKey: String?) { rows += listOf("start", ts, deviceKey) }
        override fun recordHereticalListening(startTs: Long, endTs: Long, deviceKey: String?, sourceFormatLabel: String?) {
            rows += listOf("listened", startTs, endTs, deviceKey, sourceFormatLabel)
        }
        override fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) {
            rows += listOf("completed", songId, deviceKey)
        }
        override fun recordPenitentSessionStart(ts: Long, deviceKey: String?) { rows += listOf("penitent") }
        override fun recordPenitentListening(
            startTs: Long, endTs: Long, deviceKey: String?, grantState: PenitentGrantState, sourceFormatLabel: String?,
        ) { rows += listOf("penitent") }
        override fun recordPenitentCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?, grantState: PenitentGrantState) {
            rows += listOf("penitent")
        }
    }

    /**
     * TA1 (what tested): a session built as after a seek to 2 s (96,000 frames at 48 kHz, probed length 180 s), launched by the
     *   real lifecycle manager and held before its first read. The published position reads 2,000 ms and the length 180,000 ms.
     *   Released, it ends: one completion event, no event from the session itself, and exactly three rows in order: start,
     *   listened (same start time, device key, "FLAC"), completed (song 42, device key). The session's position still reads 96,000.
     * TA2 (user-observable): after a seek the bar shows the seek point and the song's length; a finished song is counted once,
     *   under its own name, device and format, and playback moves on once.
     * TA3 (semantics): local contract: one end report per session; the listening record describes the song that was played.
     *   LIMIT: the JVM's output head does not advance, so only the seek offset of the position is proven.
     */
    @Test
    fun `a song reports its position and length, ends once, and is recorded once`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val release = CountDownLatch(1)
        try {
            val effects = noEffects(Signal(2_000) { 0.25f })
            val r = rig(effects, effects, IN_RATE, Long.MAX_VALUE / 2, seekBase = 96_000L, probedMs = 180_000L, deviceKey = "1234:abcd")
            r.out.beforeRead = { read -> if (read == 0) release.await(20, TimeUnit.SECONDS) }
            val queue = OneSong()
            val projection = HereticalMediaSyncProjection(queue)
            val ledger = Ledger()
            val manager = HereticalLifecycleManager(
                scope = scope, controller = HereticalController(), mediaSyncProjection = projection,
                sanctumWriter = ledger, queueSource = queue,
            )
            val events = CopyOnWriteArrayList<HereticalPipelineEvent>()
            val done = CompletableDeferred<Unit>()
            manager.launchSession(r.session, WaywardCredit.HERETICAL) { events += it; done.complete(Unit) }

            val shown = withTimeout(10_000) { projection.state.first { it.positionMs > 0L } }
            assertEquals(2_000L, shown.positionMs)
            assertEquals(180_000L, shown.durationMs)

            release.countDown()
            withTimeout(10_000) { done.await() }

            assertEquals(1, events.size)
            assertTrue(events.single() is HereticalPipelineEvent.SessionCompleted)
            assertEquals(0, r.dispatched.get())
            assertEquals(96_000L, r.session.playbackHeadPositionFrames())
            assertEquals(listOf("start", "listened", "completed"), ledger.rows.map { it[0] })
            val (start, listened, completed) = ledger.rows.toList()
            assertEquals("the listening row starts where the session did", start[1], listened[1])
            assertTrue((listened[2] as Long) >= (listened[1] as Long))
            assertEquals(listOf("1234:abcd", "FLAC"), listened.subList(3, 5))
            assertEquals(listOf(42L, "1234:abcd"), completed.subList(1, 3))
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    private companion object {
        const val IN_RATE = 48_000
        const val OUT_RATE = 96_000
    }
}
