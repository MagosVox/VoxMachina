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

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Anchored Ceiling, campaign close, B1, the WARM arm (the Errant's P2-6): on the heretical lane a filter-mode toggle during the room's decay, through the
 * REAL native resampler, so the toggle takes the warm replay (a same-class toggle, whose successor's first outputs are discarded: the arm that can answer a benign 0)
 * or the class-crossing crossfade, not the JVM's cold splice (HereticalRoomTailFilterToggleTest).
 *
 * DECLARED SEAMS. The REAL heretical HereticalDspChainSource, its owed tail armed by reflection when its upstream first ends (132,095 frames, a 131,072-tap room at
 * block 1,024: the HereticalRoomTailAdmissionTest idiom), under the REAL HotSwappableResamplerSource (44,100 -> 48,000 Hz, the native kernel, its default replay window
 * and ceiling; a direct stage executor so the staged successor is ready at the next read). The LOOP is a model of HereticalStreamingSession's: the same while condition
 * (`!source.isExhausted && (written < target || chainContentEnded)`, pinned as text by HereticalRoomTailAdmissionTest), the same read sizing (CHUNK_FRAMES 4,096 past
 * the bound, min(4,096, remaining) below it) and the same exit on a read of 0 or less. A real AudioTrack would sound on the phone's speaker, so none is opened.
 * Which install path a toggle took (replay or fade) is not observable from outside the wrapper; the pair and modes are chosen so the same-class toggle can replay.
 *
 * Hand figures: content 10,000 + tail 132,095 = 142,095 input frames; the native resampler is length-exact (HereticalWarmReplayWitnessTest (i): ceil(n x R / r)), so
 * the whole output is ceil(142,095 x 160 / 147) = ceil(154,661.2) = 154,662 frames. The content ends near output 10,885; the target is 10,885 + 48,000 (duration + 1 s);
 * the toggle is offered at 80,000 written, inside the decay.
 *
 * TA1 (what tested): with no toggle, MATHEMATICAL writes 154,662 frames and so does BRICKWALL; a toggle MATHEMATICAL -> BRICKWALL (same linear class: the replay) and a
 *   toggle MATHEMATICAL -> MINIMUM_PHASE (across classes: the crossfade) offered at 80,000 written are each applied inside the decay and write the SAME 154,662 frames;
 *   in every run the loop leaves because the source is exhausted, never on a 0 read while the source still owes frames.
 * TA2 (user-observable): changing the resampler's filter while the room rings out at the end of a track does not cut the ring-out.
 * TA3 (semantics): B1 / the Errant's P2-6 ("a filter-mode toggle during the decay can cut it"): held, and here pinned on the native resampler.
 */
@RunWith(AndroidJUnit4::class)
class HereticalRoomTailFilterToggleInstrumentedTest {

    private class Upstream(private var frames: Int, private val armTo: Int) : PcmFloatSource {
        lateinit var chain: HereticalDspChainSource
        private var armed = false
        override val sampleRateHz = 44_100
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var idx = 0
        override val isExhausted: Boolean
            get() {
                val ended = frames == 0
                if (ended && !armed) {
                    armed = true
                    chain.javaClass.getDeclaredField("tailRemaining").also { it.isAccessible = true }.setInt(chain, armTo)
                }
                return ended
            }
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(frames, requestedFrames)
            for (i in 0 until n) { val v = 0.25f * kotlin.math.sin((idx + i) * 0.031).toFloat(); target[i * 2] = v; target[i * 2 + 1] = -v }
            idx += n; frames -= n
            return n
        }
        override fun close() {}
    }

    private class Result(val written: Long, val appliedAt: Long, val exitedExhausted: Boolean)

    private fun run(start: ResamplerFilterMode, toggleTo: ResamplerFilterMode?): Result {
        val up = Upstream(10_000, 132_095)
        val chain = HereticalDspChainSource(up, null, null, null, null)
        up.chain = chain
        val src = HotSwappableResamplerSource(
            inner = chain, inputRateHz = 44_100, outputRateHz = 48_000, filterMode = start,
            stageExecutor = java.util.concurrent.Executor { it.run() },
        )
        var written = 0L
        var appliedAt = -1L
        src.onFilterModeApplied = { _, _ -> appliedAt = written }
        val target = 10_885L + 48_000L
        val buf = FloatArray(4096 * 2)
        var offered = false
        var exitedExhausted = true
        try {
            while (!src.isExhausted && (written < target || chain.contentEnded)) {
                if (toggleTo != null && !offered && written >= 80_000L) { offered = true; src.offerFilterMode(toggleTo) }
                val remaining = target - written
                val want = if (remaining > 0) minOf(4096L, remaining).toInt() else 4096
                val n = src.readInterleaved(buf, want)
                if (n <= 0) { exitedExhausted = src.isExhausted; break }
                written += n
                assertTrue("runaway", written < 400_000L)
            }
        } finally {
            src.close()
        }
        Log.i("RoomTailToggleWitness", "$start -> $toggleTo: written $written, applied at $appliedAt, exited exhausted $exitedExhausted")
        return Result(written, appliedAt, exitedExhausted)
    }

    @Test
    fun a_filter_toggle_during_the_decay_writes_the_whole_ring_out_through_the_native_resampler() {
        val m = run(ResamplerFilterMode.MATHEMATICAL, null)
        val b = run(ResamplerFilterMode.BRICKWALL, null)
        assertEquals("no toggle, MATHEMATICAL: the whole ring-out", 154_662L, m.written)
        assertEquals("no toggle, BRICKWALL", 154_662L, b.written)
        for (to in listOf(ResamplerFilterMode.BRICKWALL, ResamplerFilterMode.MINIMUM_PHASE)) {
            val t = run(ResamplerFilterMode.MATHEMATICAL, to)
            assertTrue("$to applied inside the decay (${t.appliedAt})", t.appliedAt in 10_886L until 154_662L)
            assertEquals("$to: the same frames as no toggle", 154_662L, t.written)
            assertTrue("$to: the loop left on exhaustion, never on a 0 read mid-decay", t.exitedExhausted)
        }
        assertTrue(m.exitedExhausted && b.exitedExhausted)
        assertFalse(m.appliedAt >= 0)
    }
}
