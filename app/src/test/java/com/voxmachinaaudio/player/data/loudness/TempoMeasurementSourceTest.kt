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
 */

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.TempoGrid
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.decode.FlacPcmSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.sin

/** The condition under which tempo is measured and the decode ride-along that measures it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TempoMeasurementSourceTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())

    @After
    fun tearDown() {
        runBlocking {
            PlaybackStateStore(context).saveFidelityPolicy(FidelityPolicy.WIDE)
            TransitionPreferenceStore.clearAllForTest(context)
        }
        scope.cancel()
    }

    private class Source(private val total: Int = 8_000 * 2) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        private var at = 0
        override val isExhausted: Boolean get() = at >= total
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, total - at)
            for (i in 0 until n * 2) target[i] = 0.2f * sin((at + i / 2) * 0.1f)
            at += n
            return n
        }
        override fun close() {}
    }

    private fun measure(tempoTap: TempoDecodeTap?) = LoudnessMeasurementDecoder(context).runAccumulationLoop(
        source = Source(), displayName = "tempo", durationMs = 0L, onProgress = {}, tempoTap = tempoTap,
        onCancelledQuiesce = {},
    )

    /**
     * TA1: stores each fidelity policy with transition and skip lengths of (0,0), (4,0), (0,2) and (4,2) and reads
     *   `isTempoMeasurementWanted`; asserts true only for Wide or Heretical with a length above 0, and false with nothing stored.
     * TA2: nobody pays for a second look at their library for a crossfade they have off.
     * TA3: local contract: the one condition both the tap and the backfill lane read.
     */
    @Test
    fun `tempo is wanted only under Wide or Heretical with a crossfade length above zero`() = runBlocking {
        val state = PlaybackStateStore(context)
        val transitions = TransitionPreferenceStore(context, scope)
        TransitionPreferenceStore.clearAllForTest(context)
        state.saveFidelityPolicy(FidelityPolicy.WIDE)
        assertFalse("default lengths are 0", isTempoMeasurementWanted(context))
        for (policy in FidelityPolicy.entries) {
            state.saveFidelityPolicy(policy)
            for ((transition, skip) in listOf(0 to 0, 4 to 0, 0 to 2, 4 to 2)) {
                transitions.setTransitionSeconds(transition)
                transitions.setSkipSeconds(skip)
                assertEquals(
                    "$policy transition=$transition skip=$skip",
                    (policy == FidelityPolicy.WIDE || policy == FidelityPolicy.HERETICAL) && (transition > 0 || skip > 0),
                    isTempoMeasurementWanted(context),
                )
            }
        }
    }

    /**
     * TA1: a tap that is never started, one faulted by a zero channel count, and one faulted by a slice shorter than
     *   its frame count; asserts each estimate is "no beat" and not an exception.
     * TA2: a failure in tempo analysis costs the song its beat match and nothing else, and it is not retried forever.
     * TA3: local contract: a fault reads as TempoGrid.NONE, which the row stores as tried.
     */
    @Test
    fun `an unstarted or faulted tap estimates no beat`() {
        assertEquals(TempoGrid.NONE, TempoDecodeTap().estimate(1_000L))
        val badStart = TempoDecodeTap().apply { onStart(8_000, 0); onSlice(FloatArray(16), 8); onEnd() }
        assertEquals(TempoGrid.NONE, badStart.estimate(1_000L))
        val badSlice = TempoDecodeTap().apply { onStart(8_000, 2); onSlice(FloatArray(2), 1_000); onEnd() }
        assertEquals(TempoGrid.NONE, badSlice.estimate(1_000L))
    }

    /** A tap fed [seconds] of 120 BPM clicks (beats from 0.25 s), mono at 8 kHz. */
    private fun fed(seconds: Double): TempoDecodeTap {
        val rate = 8_000
        val total = (seconds * rate).toInt()
        val random = kotlin.random.Random(3)
        val tap = TempoDecodeTap()
        tap.onStart(rate, 1)
        val slice = FloatArray(640)
        var at = 0
        while (at < total) {
            val n = minOf(slice.size, total - at)
            for (i in 0 until n) slice[i] = if ((at + i + 2_000) % 4_000 < 40) random.nextFloat() - 0.5f else 0f
            tap.onSlice(slice, n)
            at += n
        }
        tap.onEnd()
        return tap
    }

    /** [cut] is [full] with its tail dropped: the head and the blocks, counted from the decoded start, stand. */
    private fun assertTailDropped(full: TempoGrid, cut: TempoGrid, label: String) {
        assertTrue("$label: the reference grid has both ends", full.head.periodSec > 0.0 && full.tail.periodSec > 0.0)
        assertEquals(label, full.copy(tail = BeatGrid.NONE), cut)
    }

    /**
     * TA1: 20 s decoded, read against declared lengths of exactly 20 s, 250 ms and 251 ms shorter and longer, 0 and a
     *   negative value; asserts both ends within the quarter second, and outside it the same grid without its tail.
     * TA2: a song whose end is not where playback expects it can still be faded into, and is never matched against a
     *   wrong end.
     * TA3: local contract: only the tail depends on the decoded length agreeing with the declared one to 0.25 s; an
     *   unknown declared length agrees with nothing.
     */
    @Test
    fun `the tail stands only within a quarter second of the declared length`() {
        val tap = fed(20.0)
        val full = tap.estimate(20_000L)
        for (ms in longArrayOf(20_000L, 19_750L, 20_250L)) {
            assertEquals("$ms", full, tap.estimate(ms))
            assertTrue("$ms: $full", admitted(tap, ms))
        }
        for (ms in longArrayOf(19_749L, 20_251L, 0L, -1L)) {
            assertTailDropped(full, tap.estimate(ms), "$ms")
        }
    }

    /**
     * TA1: a decode 70 ms longer than declared, as encoder padding leaves an MP3; asserts it is admitted and the tail
     *   beat is measured back from the decoded end, not the declared one.
     * TA2: an ordinary MP3 gets its beat match, and its last beat is where it is heard.
     * TA3: local contract: the tail beat is relative to the decoded end.
     */
    @Test
    fun `a padded decode is admitted and measured on its own length`() {
        val e = fed(20.07).estimate(20_000L)
        assertEquals("$e", 0.5, e.tail.periodSec, 0.001)
        // Beats at 0.25 + 0.5 k; the last is at 19.75 s.
        assertEquals("$e", 20.07 - 19.75, e.tail.beatSec, 0.005)
    }

    /**
     * TA1: 60 s decoded of a track declared 70 s long; asserts the head and every block are those of the 60 s reading
     *   and there is no tail.
     * TA2: a truncated file can still be faded into and cut at a block, and its missing end is never matched.
     * TA3: local contract: a length mismatch drops the tail alone.
     */
    @Test
    fun `a decode that ends early keeps its head and blocks and has no tail`() {
        val tap = fed(60.0)
        val full = tap.estimate(60_000L)
        assertTrue("the reference grid has blocks: $full", full.blocks.isNotEmpty())
        assertTailDropped(full, tap.estimate(70_000L), "70 s declared")
    }

    private fun set(target: Any, name: String, value: Any) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)

    /** The two local decoders, unopened, stating [frames] at [rate] in the fields an open would fill. */
    private fun stating(frames: Long, rate: Int = 44_100): List<PcmFloatSource> {
        val uri = android.net.Uri.parse("content://stub/1")
        val flac = FlacPcmSource(context, uri, "stub")
        set(flac, "_totalSamples", frames)
        set(flac, "_sampleRateHz", rate)
        val ffmpeg = FfmpegPcmSource(context, uri, "stub")
        set(ffmpeg, "_totalFrames", frames)
        set(ffmpeg, "_sampleRateHz", rate)
        return listOf(flac, ffmpeg)
    }

    private fun admitted(tap: TempoDecodeTap, declaredMs: Long) =
        tap.estimate(declaredMs).let { it.head.periodSec > 0.0 && it.tail.periodSec > 0.0 }

    /**
     * TA1: 20 s decoded, the stored length 20 s, each local decoder stating totals of 20 s, 250 ms and 251 ms either
     *   side, and 30 s; then a stored length of 30 s against a stated total of 20 s.
     * TA2: a song's end is beat matched only when both lengths playback works from are where the audio really ends.
     * TA3: local contract: the tail needs the decoded length to agree with the stored and the stated length, each to
     *   0.25 s; the head stands either way.
     */
    @Test
    fun `the decode must agree with the decoder's stated total and the stored length`() {
        val tap = fed(20.0)
        val full = tap.estimate(20_000L)
        for ((frames, expected) in listOf(
            882_000L to true,
            871_000L to true,
            893_000L to true,
            870_930L to false,
            893_070L to false,
            1_323_000L to false,
        )) {
            for (source in stating(frames)) {
                tap.takeStatedLength(source)
                val label = "${source.javaClass.simpleName} $frames"
                if (expected) assertEquals(label, full, tap.estimate(20_000L))
                else assertTailDropped(full, tap.estimate(20_000L), label)
            }
        }
        for (source in stating(882_000L)) {
            tap.takeStatedLength(source)
            assertTailDropped(full, tap.estimate(30_000L), source.javaClass.simpleName)
        }
    }

    /**
     * TA1: a total stated as samples at the DSD bit rate (the form a DSD header gives), agreeing, 251 ms short, and
     *   then none (0 samples or 0 rate).
     * TA2: a DSD file whose header and audio disagree is not matched at its end.
     * TA3: local contract: the DSD header's total is held to the same 0.25 s.
     */
    @Test
    fun `a DSD header's stated total is held to the same quarter second`() {
        val tap = fed(20.0)
        val rate = 2_822_400L
        val full = tap.estimate(20_000L)
        tap.takeStatedLength(20L * rate, rate)
        assertTrue(admitted(tap, 20_000L))
        tap.takeStatedLength(20L * rate - rate * 251 / 1000, rate)
        assertTailDropped(full, tap.estimate(20_000L), "251 ms short")
        for ((samples, stated) in listOf(0L to rate, 30L * rate to 0L)) {
            tap.takeStatedLength(samples, stated)
            assertTrue("$samples at $stated", admitted(tap, 20_000L))
        }
    }

    /**
     * TA1: a decoder stating no total, one with no sample rate, and a source of another kind, each after a tap had
     *   taken a disagreeing total.
     * TA2: a file whose header states no length can still be beat matched.
     * TA3: local contract: without a stated total the stored length decides alone.
     */
    @Test
    fun `with no stated total the stored length decides alone`() {
        val tap = fed(20.0)
        val full = tap.estimate(20_000L)
        for (source in stating(0L) + stating(1_323_000L, rate = 0) + Source()) {
            tap.takeStatedLength(stating(1_323_000L).first())
            assertFalse(admitted(tap, 20_000L))
            tap.takeStatedLength(source)
            assertTrue(source.javaClass.simpleName, admitted(tap, 20_000L))
            assertTailDropped(full, tap.estimate(30_000L), source.javaClass.simpleName)
        }
    }

    /**
     * TA1: the live accumulation loop with no tempo tap and with a real one; asserts equal loudness results and that
     *   the tap was fed every frame.
     * TA2: measuring tempo never changes a song's loudness.
     * TA3: local contract: the tap only reads the slices. Its own fault isolation is in the unstarted or faulted test.
     */
    @Test
    fun `the tempo tap rides the loudness decode without touching its result`() {
        val tap = TempoDecodeTap()
        val plain = measure(null)
        assertTrue(plain != null)
        assertEquals(plain, measure(tap))
        val fed = TempoDecodeTap::class.java.getDeclaredField("decodedFrames").apply { isAccessible = true }
        assertEquals(16_000L, fed.getLong(tap))
    }
}
