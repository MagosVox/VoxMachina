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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.audio.assay.QuickenedMeasureSignals.Signal
import com.voxmachinaaudio.player.audio.assay.QuickenedMeasureSignals.Slicing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Native Measure, lock §2.2 and §6 (JVM): the raw-state seam. The Kotlin meter's scoring and finish
 * consume raw linear state ([LoudnessAccumulator.scoreRetired], [LoudnessAccumulator.finishFromRaw]) whichever
 * producer accumulated it; this proves that state, produced in [LoudnessAccumulator.accumulate]'s order by
 * [NativeMeasureRawStateProducer], gives every figure of the all-Kotlin meter by raw bits. The Kotlin meter itself is
 * held to base by [QuickenedMeasureParityTest] and [QuickenedMeasureGoldenTest], which this does not repeat.
 *
 * Matrix: the five rates of [QuickenedMeasureSignals.RATES] (11025 and 44056 hold five blocks open), every signal in
 * stereo under the 80 ms and the odd slicings, the music in 1, 3 and 6 channels, the edge inputs (above full scale,
 * NaN, both infinities, a subnormal decay), the tails (under 200 ms, a last block of exactly half a block and one
 * frame short, one frame past a hop).
 */
class NativeMeasureRawStateTest {

    private fun kotlinFigures(x: FloatArray, ch: Int, fs: Int, lowBand: Boolean, slicing: Slicing): List<Pair<String, Long?>> {
        val acc = LoudnessAccumulator(ch, fs, measureLowBand = lowBand)
        QuickenedMeasureSignals.feed(x, ch, fs, slicing) { b, n -> acc.accumulate(b, n) }
        return QuickenedMeasureSignals.figures(acc.finish())
    }

    private fun rawStateFigures(x: FloatArray, ch: Int, fs: Int, lowBand: Boolean, slicing: Slicing): List<Pair<String, Long?>> {
        val meter = LoudnessAccumulator(ch, fs, measureLowBand = lowBand)
        val producer = NativeMeasureRawStateProducer(meter, fs)
        QuickenedMeasureSignals.feed(x, ch, fs, slicing) { b, n -> producer.accumulateInto(b, n) }
        return QuickenedMeasureSignals.figures(producer.finishInto())
    }

    private fun assertSame(context: String, x: FloatArray, ch: Int, fs: Int, lowBand: Boolean = true) {
        for (slicing in Slicing.values()) {
            val expected = kotlinFigures(x, ch, fs, lowBand, slicing)
            val actual = rawStateFigures(x, ch, fs, lowBand, slicing)
            assertEquals("$context $slicing: figure names", expected.map { it.first }, actual.map { it.first })
            for (i in expected.indices) {
                if (expected[i].second != actual[i].second) {
                    throw AssertionError(
                        "$context $slicing: ${expected[i].first} differs through the raw-state seam: " +
                            "kotlin=${expected[i].second?.let { "%016x".format(it) }} raw=${actual[i].second?.let { "%016x".format(it) }}",
                    )
                }
            }
        }
    }

    private fun framesFor(fs: Int, seconds: Double) = (seconds * fs).toInt() + 37

    @Test
    fun `every signal in stereo at every rate gives the Kotlin meter's figures through the raw state`() {
        for (fs in QuickenedMeasureSignals.RATES) {
            val seconds = if (fs > 100_000) 0.5 else 1.1
            for (signal in Signal.values()) {
                assertSame("$fs Hz $signal", QuickenedMeasureSignals.make(signal, fs, 2, framesFor(fs, seconds)), 2, fs)
            }
        }
    }

    @Test
    fun `mono, three and six channels give the Kotlin meter's figures through the raw state`() {
        for (fs in intArrayOf(11_025, 44_100, 96_000)) {
            for (ch in intArrayOf(1, 3, 6)) {
                assertSame("$fs Hz ${ch}ch MUSIC", QuickenedMeasureSignals.make(Signal.MUSIC, fs, ch, framesFor(fs, 1.1)), ch, fs)
            }
        }
        assertSame("352800 Hz 6ch MUSIC", QuickenedMeasureSignals.make(Signal.MUSIC, 352_800, 6, framesFor(352_800, 0.6)), 6, 352_800)
    }

    @Test
    fun `edge inputs give the Kotlin meter's figures through the raw state`() {
        for (fs in intArrayOf(11_025, 44_056)) {
            for ((name, x) in edgeSignals(fs, 3, framesFor(fs, 1.3))) {
                assertSame("$fs Hz 3ch $name", x, 3, fs)
            }
        }
    }

    @Test
    fun `the tails give the Kotlin meter's figures through the raw state`() {
        for (fs in intArrayOf(11_025, 44_100)) {
            val b = QuickenedMeasureSignals.blockFrames(fs)
            val h = QuickenedMeasureSignals.hopFrames(fs)
            for (frames in intArrayOf((0.15 * fs).toInt(), 10 * h + b / 2, 10 * h + b / 2 - 1, 10 * h + 1, 11 * h - 1)) {
                assertSame("$fs Hz tail $frames", QuickenedMeasureSignals.make(Signal.MUSIC, fs, 2, frames), 2, fs)
            }
        }
    }

    @Test
    fun `the comparison bites when one retired block's raw state moves`() {
        val fs = 44_100
        val x = QuickenedMeasureSignals.make(Signal.MUSIC, fs, 2, framesFor(fs, 1.6))
        val expected = kotlinFigures(x, 2, fs, true, Slicing.PRODUCTION_80_MS)
        val meter = LoudnessAccumulator(2, fs, measureLowBand = true)
        val producer = NativeMeasureRawStateProducer(meter, fs)
        var perturbed = false
        QuickenedMeasureSignals.feed(x, 2, fs, Slicing.PRODUCTION_80_MS) { b, n ->
            producer.accumulate(b, n)
            if (!perturbed && producer.retiredCount > 0) {
                producer.retiredK[0] *= 2.0
                perturbed = true
            }
            meter.scoreRetired(producer.retiredCount, producer.retiredFrames, producer.retiredK, producer.retiredSeries)
        }
        assertTrue("a block retired, so the perturbation landed", perturbed)
        assertNotEquals(expected, QuickenedMeasureSignals.figures(producer.finishInto()))
    }

    companion object {
        /** Above full scale, a NaN burst, a +Inf and a -Inf sample, and an exponential decay through the subnormals to zero. */
        fun edgeSignals(fs: Int, ch: Int, frames: Int): List<Pair<String, FloatArray>> {
            val music = QuickenedMeasureSignals.make(Signal.MUSIC, fs, ch, frames)
            val over = FloatArray(music.size) { music[it] * 3.5f }
            val nan = music.copyOf().also { for (i in (frames / 2) * ch until (frames / 2 + 5) * ch) it[i] = Float.NaN }
            val posInf = music.copyOf().also { it[(frames / 3) * ch] = Float.POSITIVE_INFINITY }
            val negInf = music.copyOf().also { it[(frames / 3) * ch + ch - 1] = Float.NEGATIVE_INFINITY }
            val decay = FloatArray(music.size).also { d ->
                var v = 0.5
                for (f in 0 until frames) {
                    for (c in 0 until ch) d[f * ch + c] = (if ((f + c) % 2 == 0) v else -v).toFloat()
                    v *= 0.97
                }
            }
            return listOf("OVER_FULL_SCALE" to over, "NAN" to nan, "POS_INF" to posInf, "NEG_INF" to negInf, "SUBNORMAL_DECAY" to decay)
        }
    }
}
