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

package com.voxmachinaaudio.player.heretical.transform

import android.media.AudioFormat
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.session.GainState
import com.voxmachinaaudio.player.heretical.session.HereticalAudioFormat
import com.voxmachinaaudio.player.heretical.session.HereticalAudioSource
import com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink
import com.voxmachinaaudio.player.heretical.session.HereticalDspChainSource
import com.voxmachinaaudio.player.heretical.session.HereticalGainStage
import com.voxmachinaaudio.player.heretical.session.HereticalJoin
import com.voxmachinaaudio.player.heretical.session.HereticalJoinSeat
import com.voxmachinaaudio.player.heretical.session.HereticalNextTrack
import com.voxmachinaaudio.player.heretical.session.HereticalRgStamp
import com.voxmachinaaudio.player.heretical.session.HereticalSongRecord
import com.voxmachinaaudio.player.heretical.session.HereticalStagedSong
import com.voxmachinaaudio.player.heretical.session.HereticalStreamingSession
import com.voxmachinaaudio.player.heretical.session.PrimedPcmFloatSource
import com.voxmachinaaudio.player.heretical.session.RgComputed
import com.voxmachinaaudio.player.heretical.session.SessionOutcome
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.SwappablePcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin

/**
 * The swap witness, HERETICAL lane (Rite of the Even Interval, G1-A act 3 fixup; the lane is a complete mirror with zero
 * imports from the engine lane): the drain-swap seam proven against the REAL native resampler, on a device.
 *
 * ## What is built
 * The engine's production wiring, reduced to its scripted ends: a heretical [SwappablePcmSource] holding track A, a
 * [HotSwappableResamplerSource] over it at a fixed output rate, and track B staged with `prepareSwap` whose commit
 * callback calls `reconfigure(rateB)` -- exactly what the engine's `QueueEventBridge` registers and the lane's pipeline mirrors. The swap therefore happens where it
 * happens in the field: INSIDE the old resampler's own upstream read (tryCommitPending -> onSwapCommitted ->
 * reconfigure, on the pacing thread). The resampler is the real [NativeResamplingPcmSource] (the default factory), over
 * real JNI.
 *
 * ## What is asserted (per scenario, stereo, modes MATHEMATICAL and BRICKWALL, two read sizes)
 * (i)   total frames delivered == ceil(nA*R/rA) + ceil(nB*R/rB), exactly (I2 across the swap);
 * (ii)  the first ceil(nA*R/rA) frames are bit-identical to a standalone [NativeResamplingPcmSource] run of track A
 *       alone, flushed to the end (the outgoing tail is served whole, in order);
 * (iii) the remaining frames are bit-identical to a standalone run of track B alone, so the upstream read that was in
 *       flight at the swap (track B's first frames, read by the outgoing resampler) was not lost; nA is never a
 *       multiple of 1024.
 * Scenarios: active->active across rates (up, then down); active->bypass (rateB == R); bypass->active (rateA == R); a
 * mid-track MATHEMATICAL->BRICKWALL (and reverse) change at a known frame; and a refused offer.
 *
 * ## TA1 control
 * [aResamplerClosedWithoutDraining_failsTheWitness] runs the identical scenario through a test double that closes the
 * outgoing resampler without draining it (the pre-fix behaviour: look-ahead destroyed unplayed, in-flight read
 * discarded) and asserts the witness's own measures REPORT the deficit. If the witness cannot see the cut, it witnesses
 * nothing.
 */
@RunWith(AndroidJUnit4::class)
class HereticalHotSwappableResamplerSourceSwapWitnessTest {

    private companion object {
        const val TAG = "HereticalSwapWitness"
        const val OUT = 48_000
        const val CH = 2
        val MODES = listOf(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL)
        val READ_SIZES = listOf(777, 4096)

        // The out-of-S pair of the refusal scenario, BIG_RATE -> BIG_OUT: at STEREO its BRICKWALL working set (37.7 MB,
        // probed with the native describe at two channels) passes the 32 MB ceiling while MATHEMATICAL's (24.8 MB) does
        // not. No pair of S is ever refused, even at 8 channels (ResamplerCeiling.NoPairOfSIsEverRefused), so the pair
        // is outside S; S has none that BRICKWALL refuses and MATHEMATICAL admits at stereo.
        const val BIG_RATE = 2_000_003
        const val BIG_OUT = 96_000
    }

    // ---- The scripted upstream ----

    /**
     * A deterministic stereo track at [rateHz]: [frames] long, whose content is a function of the ABSOLUTE index
     * (`startIndex + n`) so a slice of one signal can be re-run alone. Two tones per channel plus a hash dither, so no
     * two samples coincide and a one-frame slip is a bit mismatch.
     */
    private class Track(
        override val sampleRateHz: Int,
        private val frames: Int,
        private val startIndex: Int = 0,
        /** A single steady 12 kHz tone (no dither): the stimulus for measuring an envelope. */
        private val pure: Boolean = false,
    ) : PcmFloatSource {
        override val channelCount: Int = CH
        override val sourceBitDepth: Int = 24
        var pos = 0
            private set
        var closed = false
            private set
        override val isExhausted: Boolean get() = pos >= frames

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) {
                for (c in 0 until CH) target[i * CH + c] = if (pure) pureSample(startIndex + pos + i) else sample(startIndex + pos + i, c)
            }
            pos += n
            return n
        }

        override fun close() { closed = true }

        companion object {
            fun pureSample(index: Int): Float = (0.5 * sin(2.0 * PI * 12_000.0 * (index / 44_100.0))).toFloat()

            fun sample(index: Int, channel: Int): Float {
                val f1 = if (channel == 0) 440.0 else 523.25
                val f2 = if (channel == 0) 3_000.0 else 4_100.0
                val t = index / 44_100.0  // the same instants whatever the track's rate label: content is index-defined
                val tone = 0.40 * sin(2.0 * PI * f1 * t) + 0.25 * sin(2.0 * PI * f2 * t)
                var h = index * -1640531535 + channel * 40503
                h = h xor (h ushr 15)
                h *= 0x2c1b3c6d
                h = h xor (h ushr 12)
                val dither = ((h and 0xFFFF) / 65535.0 - 0.5) * 0.02
                return (tone + dither).toFloat()
            }
        }
    }

    // ---- The driver ----

    private class Collected(var data: FloatArray = FloatArray(0), var frames: Int = 0) {
        fun append(src: FloatArray, n: Int) {
            if ((frames + n) * CH > data.size) data = data.copyOf(maxOf(data.size * 2, (frames + n) * CH + 8192))
            System.arraycopy(src, 0, data, frames * CH, n * CH)
            frames += n
        }
        fun samples(): FloatArray = data.copyOf(frames * CH)
    }

    /** Read [src] to exhaustion in [req]-frame requests; [afterRead] runs between reads with the frames delivered so far. */
    private fun drain(src: PcmFloatSource, req: Int, afterRead: ((Int) -> Unit)? = null): Collected {
        val out = Collected()
        val buf = FloatArray(req * CH)
        var starved = 0
        var guard = 0
        while (true) {
            val n = src.readInterleaved(buf, req)
            if (n > 0) {
                out.append(buf, n)
                starved = 0
                afterRead?.invoke(out.frames)
            } else if (src.isExhausted) {
                break
            } else {
                assertTrue("source starved for 50 consecutive reads without being exhausted", ++starved < 50)
            }
            assertTrue("drain did not terminate", ++guard < 2_000_000)
        }
        return out
    }

    /** What the track slice alone becomes at [OUT]: a standalone resample (flushed) or, at the output rate, the raw samples. */
    private fun standalone(rate: Int, startIndex: Int, frames: Int, mode: ResamplerFilterMode, req: Int, out: Int = OUT, pure: Boolean = false): FloatArray {
        val track = Track(rate, frames, startIndex, pure)
        if (rate == out) return drain(track, req).samples()
        val r = NativeResamplingPcmSource(track, ResamplePlan(rate, out, filterMode = mode))
        try {
            return drain(r, req).samples()
        } finally {
            r.close()
        }
    }

    private fun ceilDiv(frames: Int, rate: Int): Int = ((frames.toLong() * OUT + rate - 1) / rate).toInt()
    private fun expectedFrames(rate: Int, frames: Int): Int = if (rate == OUT) frames else ceilDiv(frames, rate)

    /** Index of the first sample where [a] and [b] differ bitwise over [length] samples from the given offsets, or -1. */
    private fun firstBitMismatch(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, length: Int): Int {
        for (i in 0 until length) {
            if (java.lang.Float.floatToRawIntBits(a[aOff + i]) != java.lang.Float.floatToRawIntBits(b[bOff + i])) return i
        }
        return -1
    }

    // ---- The scenario runner (a drain-swap) ----

    private class SwapReport(
        val totalFrames: Int,
        val expectedTotal: Int,
        val segmentAFrames: Int,
        val aMismatchAt: Int,
        val bMismatchAt: Int,
        val closedBTrack: Boolean,
    ) {
        val deficit: Int get() = expectedTotal - totalFrames
        override fun toString() = "total=$totalFrames expected=$expectedTotal deficit=$deficit segA=$segmentAFrames " +
            "aMismatch=$aMismatchAt bMismatch=$bMismatchAt"
    }

    private fun runSwap(
        rateA: Int, framesA: Int, rateB: Int, framesB: Int, mode: ResamplerFilterMode, req: Int,
        factory: ((PcmFloatSource, ResamplePlan) -> PcmFloatSource)? = null,
    ): SwapReport {
        val a = Track(rateA, framesA)
        val b = Track(rateB, framesB, startIndex = 1_000_000)  // a different stretch of the signal than A's
        val inner = SwappablePcmSource(a)
        val hws = if (factory == null) {
            HotSwappableResamplerSource(inner, rateA, OUT, mode)
        } else {
            HotSwappableResamplerSource(inner, rateA, OUT, mode, resamplerFactory = factory)
        }
        // QueueEventBridge's wiring: the commit callback reconfigures the wrapper for the next track's rate.
        inner.prepareSwap(b, framesB.toLong(), 0L, { 0L }, { hws.reconfigure(rateB) })
        val out = try { drain(hws, req) } finally { hws.close() }
        val got = out.samples()
        val segA = expectedFrames(rateA, framesA)
        val wantA = standalone(rateA, 0, framesA, mode, req)
        val wantB = standalone(rateB, 1_000_000, framesB, mode, req)
        // The standalone runs ARE the reference; the closed-form count is asserted separately by the caller.
        val aLen = minOf(wantA.size, got.size)
        val aMis = if (wantA.size != segA * CH) -2 else firstBitMismatch(got, 0, wantA, 0, aLen)
        val bAvail = got.size - segA * CH
        val bMis = if (bAvail < 0) -3
        else if (wantB.size != expectedFrames(rateB, framesB) * CH) -2
        else firstBitMismatch(got, segA * CH, wantB, 0, minOf(bAvail, wantB.size))
        return SwapReport(out.frames, segA + expectedFrames(rateB, framesB), segA, aMis, bMis, b.closed)
    }

    private fun assertWitness(label: String, r: SwapReport) {
        Log.i(TAG, "$label: $r")
        // (i) I2 across the swap: not one frame short or over.
        assertEquals("$label: total frames delivered ($r)", r.expectedTotal, r.totalFrames)
        // (ii) the outgoing track's whole tail, in order, bit-identical to track A alone flushed (-1 = identical).
        assertEquals("$label: segment A (the outgoing track) is bit-identical to track A alone, flushed ($r)", -1, r.aMismatchAt)
        // (iii) the in-flight read became the next track's first input: segment B is bit-identical to track B alone.
        assertEquals("$label: segment B (the incoming track) is bit-identical to track B alone ($r)", -1, r.bMismatchAt)
    }

    // ---- (i)-(iii): the drain-swap ----

    // TA1: for 44.1k->48k then 96k->48k, both modes, read sizes 777 and 4096: total frames == ceil(nA*R/rA) + ceil(nB*R/rB) exactly; the first segment is bit-identical to track A alone flushed; the rest bit-identical to track B alone (no in-flight read lost).
    // TA2: a listener at a cross-rate gapless boundary hears the last ~60-150 ms of the outgoing track and the first frames of the next; a cold close of the outgoing resampler would cut the end of one and clip the start of the other.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun crossRateDrainSwap_upThenDown_deliversEveryFrameOfBothTracksBitIdentical() {
        // 44.1k -> 48k (up) then 96k -> 48k (down); nA = 50_000 = 48*1024 + 848, nB = 30_001 = 29*1024 + 305.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(44_100, 50_000, 96_000, 30_001, mode, req)
            assertWitness("up->down $mode req=$req", r)
        }
    }

    // TA1: as the up-then-down case for 88.2k->48k then 44.1k->48k with nA = 44_001 (not a multiple of 1024): exact count, segment A and segment B bit-identical to the standalone runs.
    // TA2: the same listener-audible tail and head, for a down-conversion into an up-conversion.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun crossRateDrainSwap_downThenUp_deliversEveryFrameOfBothTracksBitIdentical() {
        // 88.2k -> 48k (down) then 44.1k -> 48k (up); nA = 44_001 = 42*1024 + 993, nB = 20_483.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(88_200, 44_001, 44_100, 20_483, mode, req)
            assertWitness("down->up $mode req=$req", r)
        }
    }

    // TA1: active (44.1k) then a track AT the output rate: total == ceil(nA*R/rA) + nB exactly; A's tail whole; B's frames (the 1024 the outgoing resampler read in flight included) bit-identical to B raw.
    // TA2: the first 21 ms of a bit-perfect-rate track after a resampled one must not be dropped by the swap.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun activeToBypass_theNextTrackAtTheOutputRate_followsTheTailWithItsRawFramesWhole() {
        // rateB == R: no resampler for B; the 1024 frames the outgoing resampler read in flight are B's first output.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(44_100, 50_000, OUT, 30_001, mode, req)
            assertWitness("active->bypass $mode req=$req", r)
            assertEquals("track B's frames are raw output: total = ceil(nA*R/rA) + nB", ceilDiv(50_000, 44_100) + 30_001, r.totalFrames)
        }
    }

    // TA1: a track at the output rate (raw, no resampler) then a resampled one: total == nA + ceil(nB*R/rB); the raw read that committed the swap is handed to the new resampler as its first input, so segment B equals B alone.
    // TA2: the first frames of the incoming resampled track must be heard, not consumed by the bypassed read that triggered the commit.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun bypassToActive_theRawFirstReadOfTheNextTrackIsItsFirstInput() {
        // rateA == R: A is bypassed raw; the swap read hands B's first frames (at ITS rate) to the new resampler.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(OUT, 50_000, 44_100, 30_001, mode, req)
            assertWitness("bypass->active $mode req=$req", r)
            assertEquals("track A is raw output: total = nA + ceil(nB*R/rB)", 50_000 + ceilDiv(30_001, 44_100), r.totalFrames)
        }
    }

    // ---- Three songs through one wrapper, two joins ----

    /**
     * Songs as (rate, frames), played through ONE swap and ONE resampler wrapper, each next song staged once the previous one has
     * committed. Neighbours of one rate continue one signal, so their expected output is one standalone run of the two together;
     * every change of rate starts a new standalone segment.
     */
    private fun assertThreeSongs(label: String, songs: List<Pair<Int, Int>>, mode: ResamplerFilterMode, req: Int) {
        val runs = ArrayList<Triple<Int, Int, Int>>()  // rate, start index, frames
        val starts = ArrayList<Int>()
        var next = 0
        for ((rate, frames) in songs) {
            starts.add(next)
            val last = runs.lastOrNull()
            if (last != null && last.first == rate) runs[runs.lastIndex] = Triple(rate, last.second, last.third + frames)
            else runs.add(Triple(rate, next, frames))
            next += frames
        }
        val tracks = songs.mapIndexed { i, (rate, frames) -> Track(rate, frames, starts[i]) }
        val inner = SwappablePcmSource(tracks[0])
        val hws = HotSwappableResamplerSource(inner, songs[0].first, OUT, mode)
        fun stage(i: Int) {
            if (i < songs.size) {
                inner.prepareSwap(tracks[i], songs[i].second.toLong(), 0L, { 0L }, { hws.reconfigure(songs[i].first); stage(i + 1) })
            }
        }
        stage(1)
        val got = try { drain(hws, req).samples() } finally { hws.close() }
        val want = runs.map { (rate, start, frames) -> standalone(rate, start, frames, mode, req) }
        assertEquals("$label: frames delivered", want.sumOf { it.size } / CH, got.size / CH)
        var at = 0
        for ((i, segment) in want.withIndex()) {
            assertEquals("$label: segment $i is bit-identical to its songs alone", -1, firstBitMismatch(got, at, segment, 0, segment.size))
            at += segment.size
        }
        var zeros = 0
        var longest = 0
        for (f in 0 until got.size / CH) {
            zeros = if (got[f * CH] == 0f && got[f * CH + 1] == 0f) zeros + 1 else 0
            longest = maxOf(longest, zeros)
        }
        assertTrue("$label: $longest consecutive silent frames", longest < 8)
    }

    // TA1: three songs of 44.1k on a 48k output (both modes, reads of 777 and 4096): the whole output is bit-identical to the three run as one signal; then three rates (44.1k, 96k, 48k direct) and (48k direct, 44.1k, 48k direct): each song bit-identical to itself alone; every case exact in frame count, with no silent run.
    // TA2: an album plays through without a gap or a lost instant at any join, including songs of different sample rates.
    // TA3: local contract: a join adds, drops and repeats no frame; audio continuity (charter I.1); the device half of HereticalJoinAddsNoSilenceTest.
    @Test
    fun threeSongsThroughOneWrapper_sameRateAndChangingRate_everyFrameOnceInOrder() {
        for (mode in MODES) for (req in READ_SIZES) {
            assertThreeSongs("same rate $mode req=$req", listOf(44_100 to 20_011, 44_100 to 3_001, 44_100 to 17_003), mode, req)
            assertThreeSongs("changing $mode req=$req", listOf(44_100 to 20_011, 96_000 to 30_001, OUT to 17_003), mode, req)
            assertThreeSongs("from direct $mode req=$req", listOf(OUT to 20_011, 44_100 to 30_001, OUT to 17_003), mode, req)
        }
    }

    // ---- The same three songs through a whole session ----

    /** The queue of the device session: entries 0, 1, 2 in order. */
    private class ThreeEntries : HereticalQueueSource {
        var at = 0L
        val handOvers = ArrayList<Long>()
        override val currentTrackUri: String get() = "content://song/$at"
        override val currentTrackTitle: String? = null
        override val currentTrackArtist: String? = null
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = -1L
        override val currentEntryId: Long get() = at
        override val publishedNextEntryId: Long? get() = if (at < 2) at + 1 else null
        override fun advance() {}
        override fun previous() {}
        override fun advanceIfNext(from: Long, to: Long): Boolean {
            if (from != at || to != publishedNextEntryId) return false
            at = to
            handOvers.add(to)
            return true
        }
    }

    // TA1: the real session, join, swap, resampler, effects wrapper, gain stage and AudioTrack over three songs of about a second (one rate; then 44.1k, 96k, 48k): the frames pulled for the output are exactly the standalone runs back to back, the queue is handed on twice and two songs are heard.
    // TA2: on a phone, three songs play through as one stream, with no gap and no lost instant.
    // TA3: local contract: a join adds, drops and repeats no frame. The decoders are scripted and the next song is built by the test (the factory needs real files).
    @Test
    fun threeSongsThroughAWholeSession_everyFrameOnceInOrder() {
        val cases = listOf(
            listOf(44_100 to 44_101, 44_100 to 43_001, 44_100 to 45_003),
            listOf(44_100 to 44_101, 96_000 to 96_001, OUT to 48_003),
        )
        for (songs in cases) {
            val runs = ArrayList<Triple<Int, Int, Int>>()  // rate, start index, frames
            val starts = ArrayList<Int>()
            var next = 0
            for ((rate, frames) in songs) {
                starts.add(next)
                val last = runs.lastOrNull()
                if (last != null && last.first == rate) runs[runs.lastIndex] = Triple(rate, last.second, last.third + frames)
                else runs.add(Triple(rate, next, frames))
                next += frames
            }
            val got = playSession(songs, starts)
            val want = runs.map { (rate, start, frames) -> standalone(rate, start, frames, ResamplerFilterMode.MATHEMATICAL, 4096) }
            assertEquals("$songs: frames delivered", want.sumOf { it.size } / CH, got.frames)
            val samples = got.samples()
            var at = 0
            for ((i, segment) in want.withIndex()) {
                assertEquals("$songs: segment $i", -1, firstBitMismatch(samples, at, segment, 0, segment.size))
                at += segment.size
            }
        }
    }

    private fun playSession(songs: List<Pair<Int, Int>>, starts: List<Int>): Collected {
        val scope = CoroutineScope(SupervisorJob())
        val queue = ThreeEntries()
        fun chain(i: Int) = HereticalDspChainSource(Track(songs[i].first, songs[i].second, starts[i]), null, null, null, null)
        fun record(i: Int, entry: Long?, chain: HereticalDspChainSource) = HereticalSongRecord(
            entryId = entry, songId = i.toLong(), chain = chain, seekBaseFrames = 0L,
            probedDurationMs = songs[i].second * 1000L / songs[i].first, diagnostics = sessionSnapshot(),
            decodeEndWitness = null, rgStamp = HereticalRgStamp(0f, 1f, 0f, 1f, false, 0f, null), originDepthBits = 24,
        )
        val first = chain(0)
        val swappable = SwappablePcmSource(first)
        val resampler = HotSwappableResamplerSource(swappable, songs[0].first, OUT, ResamplerFilterMode.MATHEMATICAL)
        val gain = HereticalGainStage(HereticalDspChainSource(resampler, null, null, null, null), GainState(1f))
        val collected = Collected()
        val pulled = object : HereticalAudioSource {
            private val tmp = FloatArray(4096 * CH)
            override val isExhausted: Boolean get() = gain.isExhausted
            override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
                val n = gain.readInterleaved(tmp, minOf(maxBytes / 4, 4096))
                if (n <= 0) return 0
                collected.append(tmp, n)
                buf.fill(0)  // the phone plays silence; the float frames are what is judged
                return n * 4
            }
            override fun close() = gain.close()
        }
        val session = HereticalStreamingSession(
            sink = HereticalAudioTrackSink(
                format = HereticalAudioFormat(
                    OUT, AudioFormat.ENCODING_PCM_16BIT,
                    HereticalAudioTrackSink.computeBufferSizeBytes(OUT, AudioFormat.ENCODING_PCM_16BIT),
                ),
                preferredDevice = null, onRoutingChanged = { _, _ -> },
            ),
            source = pulled, targetFrames = Long.MAX_VALUE / 2, sampleRateHz = OUT, wakeLock = null,
            diagnosticSnapshot = sessionSnapshot(), dispatchEvent = {}, gainStage = gain, sessionSource = swappable,
            songId = 0L, firstChain = first,
        )
        val join = HereticalJoin(
            seat = HereticalJoinSeat(
                swappable = swappable, resampler = resampler, gainStage = gain,
                stage = { track, _ ->
                    val i = track.entryId.toInt()
                    val built = chain(i)
                    PrimedPcmFloatSource.prime(built, HereticalStreamingSession.CHUNK_FRAMES)?.let {
                        HereticalStagedSong(it, record(i, track.entryId, built), songs[i].first, songs[i].second.toLong())
                    }
                },
                computeGain = { RgComputed(1f, false, null) },
                stamp = {},
            ),
            first = session.heard.record, entryId = 0L, queue = queue,
            readNextTrack = {
                queue.publishedNextEntryId?.let { id -> HereticalNextTrack(id, "content://song/$id", null) { error("unused") } }
            },
            mayJoin = { true }, scope = scope, sampleRateHz = OUT,
        )
        session.join = join
        var heard = 0
        session.onSongHeard = { heard++ }
        try {
            session.start()
        } finally {
            scope.cancel()
        }
        assertEquals(SessionOutcome.COMPLETED, session.terminalOutcome())
        assertEquals("the queue was handed on twice", listOf(1L, 2L), queue.handOvers)
        assertEquals("two further songs were heard", 2, heard)
        return collected
    }

    private fun sessionSnapshot() = HereticalDiagnosticsSnapshot(
        codec = null, sampleRateHz = OUT, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Speaker", profile = null,
    )

    // ---- (i)-(ii) at a mid-track filter change: the splice dip, CURED by the warm replay (Rite of the Even Interval, G2) ----

    /**
     * The splice dip of a mid-track filter change, in dB. BEFORE G2 the outgoing filter was drained against an END of data (its look-ahead decays to silence)
     * and the incoming filter started COLD on the continuing input (its output ramps up from silence), so the output envelope fell below the steady level
     * around the splice: measured 0.77 / 0.53 dB (MATHEMATICAL->BRICKWALL, req 777 / 4096) and 0.16 / 0.81 dB (BRICKWALL->MATHEMATICAL), a DECLARED carry with
     * a ceiling of 1.3 dB and a floor of 0.05 dB that failed LOUD when the cure landed. The cure has landed (the successor replays the input history and
     * continues the outgoing kernel's output index; see WarmReplayWitnessTest for the exactness and the time axis): the bound is now the cured one, 0.05 dB, and
     * the floor is deleted. MEASURE: steady level over the minimum 0.25 ms (3-cycle) RMS envelope of a steady 12 kHz tone across the splice window.
     */
    private val DIP_CEILING_DB = 0.05

    /** Depth in dB of the output envelope's minimum over [fromFrame, toFrame) against the steady level of channel 0 over [steadyFrom, steadyTo). */
    private fun envelopeDipDb(samples: FloatArray, steadyFrom: Int, steadyTo: Int, fromFrame: Int, toFrame: Int): Double {
        fun rms(startFrame: Int, frames: Int): Double {
            var acc = 0.0
            for (i in startFrame until startFrame + frames) { val v = samples[i * CH].toDouble(); acc += v * v }
            return Math.sqrt(acc / frames)
        }
        val steady = rms(steadyFrom, steadyTo - steadyFrom)
        var minRms = Double.MAX_VALUE
        val window = 12  // 0.25 ms at 48 kHz: exactly 3 periods of the 12 kHz stimulus (period 4 frames), so a steady tone has a constant windowed RMS and a narrow dip is not averaged away
        var f = fromFrame
        while (f + window <= toFrame) { minRms = minOf(minRms, rms(f, window)); f += 1 }
        return 20.0 * Math.log10(steady / minRms)
    }

    // TA1: a MATHEMATICAL<->BRICKWALL offer mid-track, 44.1k->48k, read sizes 777 and 4096: onFilterModeApplied fired once with the new mode and the source rate; the total is ceil(n*R/r) EXACTLY (the warm replay's successor
    //      continues the outgoing kernel's output index, so the old count c1 + c2 of the flushed-and-cold splice no longer applies); every frame delivered before the offer is bit-identical to the OLD mode alone; and the splice dip of a
    //      steady 12 kHz tone is <= 0.05 dB (was a declared carry of 0.16-0.81 dB with a 1.3 dB ceiling).
    // TA2: a listener who changes the filter while playing loses no audio and hears no seam.
    // TA3: I-M-3/I-M-6 (hot-swap atomicity, last write wins); WarmReplay (G2); L3 (the splice must become seamless before any merge). The exactness and time axis: WarmReplayWitnessTest.
    @Test
    fun midTrackFilterChange_losesNoFrame_andTheSpliceDipIsCured() {
        for ((from, to) in listOf(
            ResamplerFilterMode.MATHEMATICAL to ResamplerFilterMode.BRICKWALL,
            ResamplerFilterMode.BRICKWALL to ResamplerFilterMode.MATHEMATICAL,
        )) for (req in READ_SIZES) {
            val rate = 44_100
            val n = 90_001
            val track = Track(rate, n, pure = true)
            val inner = SwappablePcmSource(track)
            // a DIRECT stage executor: the staged build runs at the offer, so the toggle drains at the next read
            val hws = HotSwappableResamplerSource(inner, rate, OUT, from, stageExecutor = java.util.concurrent.Executor { it.run() })
            val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
            hws.onFilterModeApplied = { m, src -> applied.add(m to src) }
            var deliveredAtOffer = -1
            var offered = false
            val out = try {
                drain(hws, req) { delivered ->
                    if (!offered && delivered >= 30_000) {
                        offered = true
                        deliveredAtOffer = delivered
                        assertNull("a within-ceiling offer is queued", hws.offerFilterMode(to))
                    }
                }
            } finally { hws.close() }
            val label = "filter $from->$to req=$req (offer at $deliveredAtOffer)"
            assertEquals("$label: onFilterModeApplied fired once with the new mode and the source rate", listOf(to to rate), applied)
            val got = out.samples()
            // (i) nothing cut, nothing added: the whole stream is exactly ceil(n*R/r) frames.
            assertEquals("$label: total frames", ceilDiv(n, rate), out.frames)
            // (ii) every frame already delivered at the offer is the old mode's, bit for bit (the old kernel is not flushed or disturbed).
            val wantOld = standalone(rate, 0, n, from, req, pure = true)
            assertEquals("$label: the old mode's frames are bit-identical up to the offer", -1, firstBitMismatch(got, 0, wantOld, 0, deliveredAtOffer * CH))
            // (iii) the splice is seamless.
            val dip = envelopeDipDb(got, 10_000, 14_000, deliveredAtOffer - 16_000, deliveredAtOffer + 16_000)
            Log.i(TAG, "$label: splice dip = $dip dB")
            assertTrue("$label: splice dip $dip dB exceeds the cured bound $DIP_CEILING_DB dB", dip <= DIP_CEILING_DB)
        }
    }

    // TA1: the SAME measure on a stream with NO filter change (the control): the minimum 3-cycle envelope of the steady tone across the same window (frames 20_000..52_000) sits within 0.05 dB of the steady level, i.e. the metric reads a seamless
    //      stream as seamless; the cured bound above therefore means a seamless splice (and WarmReplayWitnessTest.theCureIsWhatRemovesTheDip shows the same measure reading the pre-cure seam).
    // TA2: a splice measure that reads a dip on a seamless stream would call a cure a regression.
    // TA3: L3 (the splice must become seamless before any merge).
    @Test
    fun aStreamWithNoFilterChange_measuresSeamless_soTheCuredBoundMeansASeamlessSplice() {
        val n = 90_001
        val hws = HotSwappableResamplerSource(SwappablePcmSource(Track(44_100, n, pure = true)), 44_100, OUT, ResamplerFilterMode.MATHEMATICAL)
        val got = try { drain(hws, 4096).samples() } finally { hws.close() }
        val dip = envelopeDipDb(got, 10_000, 14_000, 20_000, 52_000)
        Log.i(TAG, "control (no filter change) dip = $dip dB")
        assertTrue("a seamless stream must measure at or below the cured bound: $dip dB", dip <= DIP_CEILING_DB)
    }

    // ---- (iv) the refused offer ----

    // TA1: a BRICKWALL offer for 2,000,003->96,000 stereo (MATHEMATICAL builds at 24.8 MB, BRICKWALL needs 37.7 MB over the 32 MB ceiling) returns RESAMPLER_MEMORY_CEILING at the offer; no applied or drain-time refused callback; the whole run is bit-identical to MATHEMATICAL alone.
    // TA2: a listener who picks a filter the device cannot hold keeps hearing the running one, uninterrupted, and is told why.
    // TA3: F-RS-G (the 32 MB ceiling is the sole refusal ground, asked by one predicate at the offer); P1-A (typed, never swallowed).
    @Test
    fun anOfferWhoseRebuildPassesTheCeiling_isRefusedTyped_andTheRunningModeIsUnchanged() {
        val n = 1_000_003  // 0.5 s at 2 MHz = 48_000 output frames at 96 kHz
        val req = 4096
        val track = Track(BIG_RATE, n)
        val inner = SwappablePcmSource(track)
        // Built under MATHEMATICAL: within the ceiling at stereo.
        val hws = HotSwappableResamplerSource(inner, BIG_RATE, BIG_OUT, ResamplerFilterMode.MATHEMATICAL)
        var applied = 0
        var refusedAtDrain = 0
        hws.onFilterModeApplied = { _, _ -> applied++ }
        hws.onFilterModeRefused = { _, _ -> refusedAtDrain++ }
        var refusal: ResamplerRefusalReason? = null
        var offered = false
        val out = try {
            assertTrue(hws.isResamplerActive)
            drain(hws, req) { delivered ->
                if (!offered && delivered >= 12_000) {
                    offered = true
                    refusal = hws.offerFilterMode(ResamplerFilterMode.BRICKWALL)
                }
            }
        } finally { hws.close() }
        assertTrue(offered)
        assertEquals("the typed refusal returns to the caller", ResamplerRefusalReason.MEMORY_CEILING, refusal)
        assertEquals("a refused offer never reaches the drain (no applied callback)", 0, applied)
        assertEquals("a refused offer is refused at the offer, not at the drain", 0, refusedAtDrain)
        // The running mode is unchanged: the whole run is bit-identical to MATHEMATICAL alone, with no swap and no cut.
        val want = standalone(BIG_RATE, 0, n, ResamplerFilterMode.MATHEMATICAL, req, BIG_OUT)
        assertEquals("frames", want.size / CH, out.frames)
        assertEquals("the stream is the unchanged MATHEMATICAL run", -1, firstBitMismatch(out.samples(), 0, want, 0, want.size))
    }

    // TA1: POSITIVE CONTROL: a BRICKWALL offer for 44.1k->48k returns null (queued), so the refusal above comes from the pair and not from the offer path.
    // TA2: a pair that fits must never be turned away.
    // TA3: F-RS-G 'in-S never refused'.
    @Test
    fun anOfferWithinTheCeiling_onTheSamePathIsQueuedNotRefused() {
        // POSITIVE CONTROL for the refusal above: the refusal comes from the pair, not from the offer path.
        val track = Track(44_100, 30_000)
        val hws = HotSwappableResamplerSource(SwappablePcmSource(track), 44_100, OUT, ResamplerFilterMode.MATHEMATICAL)
        try {
            assertNull(hws.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        } finally { hws.close() }
    }

    // TA1: with the real describe, constructing the 2,000,003->96,000 pair under BRICKWALL throws ResamplerBuildRefusedException(RESAMPLER_MEMORY_CEILING); the same pair under MATHEMATICAL builds (positive control); a 33-channel source (no handle) throws RESAMPLER_BUILD_FAILED.
    // TA2: a source that cannot be built is a typed skip, never a resampler that reads zeros while reporting itself merely starved.
    // TA3: F-RS-G; P1-A (one construction funnel, typed); E23.
    @Test
    fun theConstructionFunnel_refusesTypedOnDevice_ceilingAndNoHandle() {
        // The out-of-S pair under BRICKWALL at stereo: the policy's describe-based predicate, real JNI.
        val ceiling = runCatching {
            NativeResamplingPcmSource(Track(BIG_RATE, 10), ResamplePlan(BIG_RATE, BIG_OUT, filterMode = ResamplerFilterMode.BRICKWALL))
        }.exceptionOrNull()
        assertTrue("expected a typed refusal, got $ceiling", ceiling is ResamplerBuildRefusedException)
        assertEquals(ResamplerRefusalReason.MEMORY_CEILING, (ceiling as ResamplerBuildRefusedException).reason)
        // POSITIVE CONTROL: the same pair under MATHEMATICAL builds (so the refusal is the mode's, not the pair's).
        NativeResamplingPcmSource(Track(BIG_RATE, 10), ResamplePlan(BIG_RATE, BIG_OUT, filterMode = ResamplerFilterMode.MATHEMATICAL)).close()

        // A build that yields no handle (33 channels: one past the core's kMaxChannels = 32, resampler_cascade.h; describe says
        // invalid-argument, which is not a ceiling refusal, and the working set at 33 channels is far under the ceiling) is a typed RESAMPLER_BUILD_FAILED, never a source that reads zeros.
        val tooWide = object : PcmFloatSource {
            override val sampleRateHz = 44_100
            override val channelCount = 33
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() = Unit
        }
        val failed = runCatching { NativeResamplingPcmSource(tooWide, ResamplePlan(44_100, OUT)) }.exceptionOrNull()
        assertTrue("expected a typed build failure, got $failed", failed is ResamplerBuildRefusedException)
        assertEquals(ResamplerRefusalReason.BUILD_FAILED, (failed as ResamplerBuildRefusedException).reason)
    }

    // ---- TA1: the witness must see the cut ----

    /** Closes the outgoing resampler WITHOUT draining it, and is opaque to the wrapper's hand-back of the in-flight read. */
    private class NoDrain(private val real: NativeResamplingPcmSource) : PcmFloatSource by real

    // TA1: a double that closes the outgoing resampler without draining (the pre-fix behaviour) produces a deficit of at least the in-flight read plus 1000 frames and a bit mismatch in segment A or B.
    // TA2: none directly (test infrastructure): it proves the drain-swap witnesses can see a cut tail.
    // TA3: the TA1-control precedent (Doctrine/test_attestation_charter.md); I2.
    @Test
    fun aResamplerClosedWithoutDraining_failsTheWitness() {
        val doubleFactory: (PcmFloatSource, ResamplePlan) -> PcmFloatSource = { up, plan ->
            NoDrain(NativeResamplingPcmSource(up, plan))
        }
        for (mode in MODES) {
            val r = runSwap(44_100, 50_000, 96_000, 30_001, mode, 4096, doubleFactory)
            Log.i(TAG, "no-drain double $mode: $r")
            // The deficit is the cut: A's look-ahead (never flushed: measured 2971 frames MATHEMATICAL, 6971 BRICKWALL on the
            // G8) plus B's first 1024 input frames (read in flight, then discarded: 1024 * 48000 / 96000 = 512 output frames).
            val inFlightBOutputFrames = 1024 * OUT / 96_000
            assertTrue("deficit ${r.deficit} must exceed the in-flight read ($inFlightBOutputFrames) plus a look-ahead of at least 1000 frames",
                r.deficit >= inFlightBOutputFrames + 1_000)
            assertTrue("and the witness's bit comparison also fails (segment A and/or B)", r.aMismatchAt != -1 || r.bMismatchAt != -1)
        }
    }

    // ---- The mirror's bridge, against the real nativeDescribe ----

    // TA1: on a device, the heretical bridge's describe parses the real native array: for 44100->48000 MATHEMATICAL status 0 and a working
    //      set below the ceiling; for the out-of-S pair (BIG_RATE -> BIG_OUT) at stereo ceilingExceeded is FALSE under MATHEMATICAL and
    //      TRUE under BRICKWALL (the same answers the engine lane's predicate gives),; a synthetic array of the wrong version parses to null.
    // TA2: the Wayward lane refuses exactly what the engine lane refuses, no more (a playable pair must not be skipped) and no less.
    // TA3: mirror of the engine bridge's parseDescription / the policy's nativeResamplerCeilingExceeded; F-RS-G.
    @Test
    fun theMirrorBridgeParsesTheRealDescribeAndAnswersTheCeilingLikeTheEngineLane() {
        val ok = NativeResamplerBridge.describe(44_100, OUT, ResamplerFilterMode.MATHEMATICAL.nativeValue)
        assertTrue("describe parsed", ok != null)
        assertEquals(0, ok!!.status)
        assertTrue(ok.workingSetBytes in 1..ok.ceilingBytes)
        assertEquals(33_554_432L, ok.ceilingBytes)
        assertFalse(NativeResamplerBridge.ceilingExceeded(44_100, OUT, CH, ResamplerFilterMode.MATHEMATICAL.nativeValue))
        assertFalse(NativeResamplerBridge.ceilingExceeded(44_100, OUT, CH, ResamplerFilterMode.BRICKWALL.nativeValue))
        assertFalse(NativeResamplerBridge.ceilingExceeded(BIG_RATE, BIG_OUT, CH, ResamplerFilterMode.MATHEMATICAL.nativeValue))
        assertTrue(NativeResamplerBridge.ceilingExceeded(BIG_RATE, BIG_OUT, CH, ResamplerFilterMode.BRICKWALL.nativeValue))
        // An unknown layout version parses to null; a short array too.
        val bad = DoubleArray(12).also { it[0] = 2.0 }
        assertNull(NativeResamplerBridge.parseDescription(bad))
        assertNull(NativeResamplerBridge.parseDescription(DoubleArray(11).also { it[0] = 1.0 }))
    }
}
