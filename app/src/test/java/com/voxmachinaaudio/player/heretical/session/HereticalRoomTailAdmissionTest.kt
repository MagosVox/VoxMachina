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
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Anchored Ceiling G2 (P0, AC-I4), the HERETICAL AudioTrack lane: the pacing loop keeps reading past targetFrames (= duration + 1 s) while the DSP chain still owes its tail, and
 * reads exactly that tail, never a frame more; a misreported duration is still bounded.
 *
 * DECLARED SEAMS. (1) The real [HereticalStreamingSession.start] runs under Robolectric over the real [HereticalAudioTrackSink] (the HereticalStoppedBeforeStartTest idiom); its byte source is a thin
 * adapter over the REAL [HereticalDspChainSource] (which is also handed as sessionSource, as the factory does), so the loop's admission (`chainContentEnded()`), the chain's arming, countdown and per-read cap are
 * the real code. (2) The heretical convolver has no native seam on the JVM, so the chain's owed tail is ARMED by reflection on its private countdown (the EndOfStreamTailDrainTest idiom) at the moment the
 * upstream first reports its end; the figure armed is the room's, hand-derived: 1,024 + 131,072 - 1 = 132,095 (> the 48,000-frame margin), and a short room 1,024 + 64 - 1 = 1,087. That the processor reports
 * those figures is pinned below on the real getter. (3) The AAudio loop needs the final native HereticalAAudioSink and is NOT reachable on the JVM: it is pinned as text (same condition, same read sizing).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalRoomTailAdmissionTest {

    private val rate = 48_000
    private val content = 10_000

    /** [content] frames then end; arms the chain's countdown by reflection when it first reports its end. [endless]: never ends (a misreported duration). */
    private inner class Upstream(private var frames: Int, private val armTo: Int, private val endless: Boolean = false) : PcmFloatSource {
        lateinit var chain: HereticalDspChainSource
        private var armed = false
        override val sampleRateHz = rate
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean
            get() {
                val ended = !endless && frames == 0
                if (ended && !armed) {
                    armed = true
                    val f = chain.javaClass.getDeclaredField("tailRemaining").also { it.isAccessible = true }
                    f.setInt(chain, armTo)
                }
                return ended
            }
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = if (endless) requestedFrames else minOf(frames, requestedFrames)
            java.util.Arrays.fill(target, 0, n * 2, 0.25f)
            if (!endless) frames -= n
            return n
        }
        override fun close() {}
    }

    /** The byte source the loop reads: the chain's float output as 16-bit stereo; counts frames pulled. */
    private class ChainBytes(val outer: PcmFloatSource) : HereticalAudioSource {
        var frames = 0L
        private val tmp = FloatArray(4096 * 2)
        override val isExhausted: Boolean get() = outer.isExhausted
        override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
            val want = minOf(maxBytes / 4, 4096)
            val n = outer.readInterleaved(tmp, want)
            if (n <= 0) return 0
            frames += n
            return n * 4
        }
        override fun close() {}
    }

    /**
     * A resampler-shaped wrapper ABOVE the chain, behaving per Law C2 (NativeResamplingPcmSource :176-294): it passes the chain's frames through 1:1, and holds [flush] extra frames (overflow plus its own flush) that it
     * emits ONLY on the reads after the chain has ended (read returns 0 and chain.isExhausted), at most 4,096 a read; it reports exhausted only after the whole flush has been emitted.
     */
    private class FlushingWrapper(private val chain: HereticalDspChainSource, private var flushOwed: Int) : PcmFloatSource {
        override val sampleRateHz = chain.sampleRateHz
        override val channelCount = chain.channelCount
        override val sourceBitDepth = chain.sourceBitDepth
        override val isExhausted: Boolean get() = chain.isExhausted && flushOwed == 0
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = chain.readInterleaved(target, requestedFrames)
            if (n > 0) return n
            if (!chain.isExhausted || flushOwed == 0) return 0
            val f = minOf(flushOwed, requestedFrames)
            java.util.Arrays.fill(target, 0, f * 2, 0.0f)
            flushOwed -= f
            return f
        }
        override fun close() {}
    }

    private fun run(target: Long, upstream: Upstream, wrapperFlush: Int = -1): Pair<Long, SessionOutcome?> {
        val chain = HereticalDspChainSource(upstream, null, null, null, null)
        upstream.chain = chain
        val bytes = ChainBytes(if (wrapperFlush >= 0) FlushingWrapper(chain, wrapperFlush) else chain)
        val sink = HereticalAudioTrackSink(
            format = HereticalAudioFormat(rate, AudioFormat.ENCODING_PCM_16BIT, 4096), preferredDevice = null, onRoutingChanged = { _, _ -> },
        )
        val session = HereticalStreamingSession(
            sink = sink, source = bytes, targetFrames = target, sampleRateHz = rate, wakeLock = null,
            diagnosticSnapshot = HereticalDiagnosticsSnapshot(
                codec = null, sampleRateHz = rate, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake", profile = null,
                isDsdSource = false, dsdRateLabel = null, dsdFrequencyHz = 0L, sourceFormatLabel = "FLAC", sourceBitsPerSample = 16,
            ),
            dispatchEvent = { }, sessionSource = chain,
        )
        session.start()
        return bytes.frames to session.terminalOutcome()
    }

    /**
     * TA1 (what tested): 10,000 content frames at 48 kHz, targetFrames = 10,000 + 48,000 (duration + 1 s, as HereticalQueueWorker sets it). (a) A chain owing 132,095 tail frames (a 131,072-tap room at block 1,024):
     *   the loop pulls exactly 10,000 + 132,095 = 142,095 frames (the whole tail, which is far past the 1 s margin, and not one frame more) and the session COMPLETES. (b) A short room owing 1,087: 11,087 frames
     *   (the tail inside the margin adds exactly its own figure, not the margin). (c) No tail owed (armed 0): 10,000 frames, as before the cure.
     * TA2 (user-observable): the room's whole ring-out reaches the output on the heretical lane; a plain chain ends where it always did.
     * TA3 (semantics): AC-I4, Scrutator P0-1 (the loops stop at targetFrames = duration + 1 s, cutting the ring-out at about 1 s); "the extra is exactly the chain's owed tail, never more".
     */
    @Test
    fun `the loop plays the chain's whole owed tail past the content bound and not a frame more`() {
        val (long, o1) = run(content + 48_000L, Upstream(content, 132_095))
        assertEquals(142_095L, long)
        assertEquals(SessionOutcome.COMPLETED, o1)
        assertEquals(11_087L, run(content + 48_000L, Upstream(content, 1_087)).first)
        assertEquals(10_000L, run(content + 48_000L, Upstream(content, 0)).first)
    }

    /**
     * TA1 (what tested): a misreported duration is still bounded. (a) An upstream that never ends (the decoder runs past a duration that was too short) with target 58,000: the loop stops at exactly
     *   58,000 frames; the owed-tail admission does not open (the chain only owes a tail once its upstream has ended). (b) Content that ends BEFORE a duration that was too long (10,000 frames, target 5,000,000):
     *   the loop ends at the content plus the owed tail, 10,000 + 1,087, never run on to the target.
     * TA2 (user-observable): a wrong tag duration can neither run a track on forever nor starve its end.
     * TA3 (semantics): "targetFrames bounds the CONTENT (a misreported duration cannot run on)".
     */
    @Test
    fun `a misreported duration is still bounded`() {
        assertEquals(58_000L, run(58_000L, Upstream(0, 132_095, endless = true)).first)
        assertEquals(11_087L, run(5_000_000L, Upstream(content, 1_087)).first)
    }

    /**
     * TA1 (what tested): the REAL loop over a Law C2 wrapper (overflow and flush, exhausted only after the flush) ABOVE the REAL chain, content 10,000 frames at 48 kHz, wrapper flush 5,000 frames.
     *   (a) Room owing 132,095 (131,072 taps at block 1,024: 1,024 + 131,072 - 1), target 10,000 + 48,000 = 58,000: the loop writes content + tail + flush = 10,000 + 132,095 + 5,000 = 147,095 frames and COMPLETES.
     *       The tail is far longer than the 1 s margin. The pre-cure condition (admit past the bound only while the chain owes its tail) stops the moment the chain's last tail frame is pulled, so the wrapper's
     *       5,000 flush frames would have been left unwritten: it would have written 142,095 (5,000 dropped). Not asserted against old code.
     *   (b) Short room owing 1,087, target 5,000,000 (a duration reported too long): 10,000 + 1,087 + 5,000 = 16,087.
     *   (c) No tail owed (armed 0), target 58,000: 10,000 + 0 + 5,000 = 15,000.
     *   (d) The bound still holds above a wrapper: an endless upstream (target 58,000) writes exactly 58,000; content 10,000 with target 5,000 (duration too short; the upstream has not ended at the bound)
     *       writes exactly 5,000, and no flush is owed because the content never ended.
     * TA2 (user-observable): a resampled heretical track plays its room's whole ring-out and the resampler's flush; a wrong tag duration still cannot run a track on.
     * TA3 (semantics): Scrutator P1-A / Juris P1-1 (section 17); Law C2: a wrapper's isExhausted is true only after its flush; "once the chain's content has ended the loop runs to the OUTER source's end".
     */
    @Test
    fun `the loop plays a resampler's overflow and flush after the chain's tail and the bound still holds`() {
        val (a, outcome) = run(content + 48_000L, Upstream(content, 132_095), wrapperFlush = 5_000)
        assertEquals(147_095L, a)
        assertEquals(SessionOutcome.COMPLETED, outcome)
        assertEquals(16_087L, run(5_000_000L, Upstream(content, 1_087), wrapperFlush = 5_000).first)
        assertEquals(15_000L, run(content + 48_000L, Upstream(content, 0), wrapperFlush = 5_000).first)
        assertEquals(58_000L, run(58_000L, Upstream(0, 132_095, endless = true), wrapperFlush = 5_000).first)
        assertEquals(5_000L, run(5_000L, Upstream(content, 132_095), wrapperFlush = 5_000).first)
    }

    private fun src(path: String): String =
        listOf(File(path), File("app/$path"), File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")

    /**
     * TA1 (what tested): the AAudio loop (unreachable on the JVM, see the class comment) as text, mirroring the AudioTrack loop's cure: the while condition is
     *   `!stopRequested && (_framesWritten < targetFrames || chainContentEnded())`, reads past the bound are sized `chunkFrames` and below it `min(chunkFrames, remaining)`, and chainContentEnded reads the real chain's contentEnded (= upstream.isExhausted).
     * TA2 / TA3: AC-I4 on the AAudio lane; the device witness covers behaviour.
     */
    @Test
    fun `the AAudio loop carries the same admission`() {
        val t = src("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioStreamingSession.kt")
        assertTrue(t.contains("while (!stopRequested && (_framesWritten < targetFrames || chainContentEnded()))"))
        assertTrue(t.contains("if (remainingFrames > 0) minOf(chunkFrames.toLong(), remainingFrames).toInt() else chunkFrames"))
        assertTrue(t.contains("(sessionSource as? HereticalDspChainSource)?.contentEnded == true"))
        val c = src("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDspChainBuilder.kt")
        assertTrue(c.contains("val contentEnded: Boolean get() = cut || upstream.isExhausted"))
        val a = src("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalStreamingSession.kt")
        assertTrue(a.contains("while (!stopRequested && !source.isExhausted && (framesWritten < targetFrames || chainContentEnded()))"))
        assertTrue(a.contains("(join?.writing ?: heard.record).chain?.contentEnded == true"))
        assertTrue(a.contains("firstChain: HereticalDspChainSource? = sessionSource as? HereticalDspChainSource"))
    }

    /**
     * TA1 (what tested): the real heretical [ConvolverProcessor.tailFrames] getter (an Unsafe-allocated instance with the native handle, block and IR taps set by reflection: the constructor is a JNI call):
     *   block 1,024: taps 1 -> 1,024; 4,096 -> 5,119; 131,072 -> 132,095 (block + taps - 1); handle 0 (destroyed) -> 0.
     * TA2 / TA3: D1 on the heretical lane; hand arithmetic.
     */
    @Test
    fun `the heretical convolver reports block plus taps minus one`() {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
        fun room(taps: Int, handle: Long): ConvolverProcessor {
            val p = unsafe.allocateInstance(ConvolverProcessor::class.java) as ConvolverProcessor
            fun set(name: String, v: Any?) = unsafe.putObject(p, unsafe.objectFieldOffset(ConvolverProcessor::class.java.getDeclaredField(name)), v)
            set("nativeHandle", AtomicLong(handle))
            unsafe.putInt(p, unsafe.objectFieldOffset(ConvolverProcessor::class.java.getDeclaredField("blockSize")), 1024)
            unsafe.putInt(p, unsafe.objectFieldOffset(ConvolverProcessor::class.java.getDeclaredField("irTaps")), taps)
            return p
        }
        assertEquals(1_024, room(1, 7L).tailFrames)
        assertEquals(5_119, room(4_096, 7L).tailFrames)
        assertEquals(132_095, room(131_072, 7L).tailFrames)
        assertEquals(0, room(131_072, 0L).tailFrames)
        assertFalse(room(1, 7L).tailFrames == 0)
    }
}
