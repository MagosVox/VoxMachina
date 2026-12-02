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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Quickened Measure, the proof against the frozen base oracle ([BaseLoudnessAccumulator],
 * [BaseTruePeakInterpolator]; lock §3 I1 and I4, §6). Every figure `finish()` returns, the low-band scalars included,
 * is compared by raw bits.
 *
 * - The matrix: the five rates of [QuickenedMeasureSignals.RATES] (11025 and 44056 hold five blocks open, the rest
 *   four), the low band off and on, noise, music, the 80 Hz-corner high-passed music (its synthesis-band and
 *   source-envelope scalars live), digital silence, half-silent, silence then signal and full-scale clipping, stereo,
 *   with mono and 6 channels on the music. The oracle runs once per signal (base keeps all state in members, so it is
 *   slice-invariant); production runs under the 80 ms slicing and under odd slices (1 frame, odd, longer than a hop)
 *   read out of a NaN-tailed buffer, each against that one oracle result. Every length is off the hop boundary.
 * - Tails: a stream under 200 ms, a last block of exactly half a block and one frame short of it, one frame past a
 *   hop and one short of the next.
 * - [TruePeakInterpolator] alone against the base copy, every `push` by raw bits, 300k samples per input regime
 *   over three interleaved instances (random full scale, float-rounded, clipping, silence then signal and back,
 *   tiny and subnormal, alternating signs). This is also the proof for the interpolators inside [LowBandScanSeries]
 *   (`P_low` and `P_shape`), which are production on both sides of the matrix.
 * - The allocation probe's control: the same probe that reads 0 bytes on the ring sees base's per-hop allocation.
 * - The oracle reproduces [QuickenedMeasureGoldenTest]'s frozen figures, so that golden is the oracle's own.
 *
 * Leaves with the oracle at the rite's seal; [QuickenedMeasureGoldenTest] (with the ring-capacity check) and
 * [QuickenedMeasureAllocationTest] stay.
 */
class QuickenedMeasureParityTest {

    private fun oracle(x: FloatArray, ch: Int, fs: Int, lowBand: Boolean): List<Pair<String, Long?>> {
        val acc = BaseLoudnessAccumulator(ch, fs, measureLowBand = lowBand)
        QuickenedMeasureSignals.feed(x, ch, fs, Slicing.PRODUCTION_80_MS) { b, n -> acc.accumulate(b, n) }
        val r = acc.finish()
        return QuickenedMeasureSignals.figures(r.integratedLoudnessLufs, r.loudnessRangeLu, r.truePeakDbtp, r.lowBand)
    }

    private fun production(x: FloatArray, ch: Int, fs: Int, lowBand: Boolean, slicing: Slicing): List<Pair<String, Long?>> {
        val acc = LoudnessAccumulator(ch, fs, measureLowBand = lowBand)
        QuickenedMeasureSignals.feed(x, ch, fs, slicing) { b, n -> acc.accumulate(b, n) }
        return QuickenedMeasureSignals.figures(acc.finish())
    }

    private fun value(figures: List<Pair<String, Long?>>, name: String): Long? = figures.single { it.first == name }.second

    /** Oracle once, production under both slicings, every figure by raw bits. Returns the oracle's figures. */
    private fun assertParity(context: String, x: FloatArray, ch: Int, fs: Int, lowBand: Boolean): List<Pair<String, Long?>> {
        val expected = oracle(x, ch, fs, lowBand)
        for (slicing in Slicing.values()) {
            val actual = production(x, ch, fs, lowBand, slicing)
            assertEquals("$context $slicing: figure names", expected.map { it.first }, actual.map { it.first })
            for (i in expected.indices) {
                val (name, e) = expected[i]
                val a = actual[i].second
                if (e != a) {
                    throw AssertionError(
                        "$context $slicing: $name differs from base: base=${e?.let { Double.fromBits(it) }} (${e?.let { "%016x".format(it) }}) " +
                            "ring=${a?.let { Double.fromBits(it) }} (${a?.let { "%016x".format(it) }})",
                    )
                }
            }
        }
        return expected
    }

    private fun framesFor(fs: Int, seconds: Double) = (seconds * fs).toInt() + 37 // off the hop boundary

    private fun matrix(fs: Int, lowBand: Boolean, seconds: Double, multiSeconds: Double) {
        stereoSignals(fs, lowBand, seconds)
        multichannel(fs, lowBand, multiSeconds)
    }

    private fun stereoSignals(fs: Int, lowBand: Boolean, seconds: Double) {
        for (signal in Signal.values()) {
            val x = QuickenedMeasureSignals.make(signal, fs, 2, framesFor(fs, seconds))
            val context = "$signal stereo @ $fs lowBand=$lowBand"
            val f = assertParity(context, x, 2, fs, lowBand)
            // No null equals null by default: every figure a signal must have is present in the oracle's result.
            assertNotNull("$context: true peak", value(f, "truePeakDbtp"))
            if (signal == Signal.SILENCE) {
                assertNull("$context: silence scores no block", value(f, "integratedLoudnessLufs"))
            } else {
                assertNotNull("$context: integrated loudness", value(f, "integratedLoudnessLufs"))
                assertNotNull("$context: loudness range", value(f, "loudnessRangeLu"))
            }
            if (lowBand) {
                assertNotNull("$context: low band measured", value(f, "lowBand"))
                if (signal != Signal.SILENCE) assertNotNull("$context: corner", value(f, "lowBand.cornerHz"))
            } else {
                assertNull("$context: no low band", value(f, "lowBand"))
            }
            if (lowBand && signal == Signal.MUSIC_HP80) {
                assertEquals("$context: the corner lands at 80 Hz", 80.0, Double.fromBits(value(f, "lowBand.cornerHz")!!), 0.0)
                assertNotNull("$context: source envelope peak live", value(f, "lowBand.sourceEnvelopePeakDbtp"))
                assertTrue(
                    "$context: synthesis bands below the corner live",
                    listOf("40", "50", "63").all { value(f, "lowBand.synthBand${it}Db") != null },
                )
            }
        }
    }

    private fun multichannel(fs: Int, lowBand: Boolean, multiSeconds: Double, channels: IntArray = intArrayOf(1, 6)) {
        for (ch in channels) {
            val x = QuickenedMeasureSignals.make(Signal.MUSIC, fs, ch, framesFor(fs, multiSeconds))
            val f = assertParity("MUSIC ${ch}ch @ $fs lowBand=$lowBand", x, ch, fs, lowBand)
            assertNotNull("MUSIC ${ch}ch @ $fs: integrated loudness", value(f, "integratedLoudnessLufs"))
        }
    }

    @Test fun `11025 Hz, five blocks open, low band off`() = matrix(11_025, false, 2.0, 1.5)
    @Test fun `11025 Hz, five blocks open, low band on`() = matrix(11_025, true, 2.0, 1.5)
    @Test fun `44056 Hz, five blocks open, low band off`() = matrix(44_056, false, 1.5, 1.2)
    @Test fun `44056 Hz, five blocks open, low band on`() = matrix(44_056, true, 1.5, 1.2)
    @Test fun `44100 Hz low band off`() = matrix(44_100, false, 1.5, 1.2)
    @Test fun `44100 Hz low band on`() = matrix(44_100, true, 1.5, 1.2)
    @Test fun `96000 Hz low band off`() = matrix(96_000, false, 1.2, 1.2)
    @Test fun `96000 Hz low band on`() = matrix(96_000, true, 1.2, 1.2)
    @Test fun `352800 Hz low band off`() = matrix(352_800, false, 0.7, 1.2)
    @Test fun `352800 Hz low band on, stereo signals`() = stereoSignals(352_800, true, 0.5)
    @Test fun `352800 Hz low band on, mono`() = multichannel(352_800, true, 1.2, intArrayOf(1))
    @Test fun `352800 Hz low band on, 6 channels`() = multichannel(352_800, true, 1.2, intArrayOf(6))

    /** Every tail length at [fs] that [include] admits (by its frame count against the block), noise, stereo. */
    private fun tails(fs: Int, lowBand: Boolean, include: (frames: Int, blockFrames: Int) -> Boolean) {
        val b = QuickenedMeasureSignals.blockFrames(fs)
        val h = QuickenedMeasureSignals.hopFrames(fs)
        val lengths = listOf(
            "under 200 ms" to (0.15 * fs).toInt(),
            "exactly half a block" to b / 2,
            "one short of half a block" to b / 2 - 1,
            "last block at half a block" to 5 * h + b / 2,
            "last block one short of half" to 5 * h + b / 2 - 1,
            "one past a hop" to 5 * h + 1,
            "one short of a hop" to 6 * h - 1,
        )
        for ((name, frames) in lengths) {
            if (!include(frames, b)) continue
            val x = QuickenedMeasureSignals.make(Signal.NOISE, fs, 2, frames)
            val f = assertParity("tail '$name' ($frames frames) @ $fs lowBand=$lowBand", x, 2, fs, lowBand)
            if (name == "exactly half a block") assertNotNull("$name @ $fs: the half block is scored", value(f, "integratedLoudnessLufs"))
            if (name == "one short of half a block" || name == "under 200 ms") {
                assertNull("$name @ $fs: no block is scored", value(f, "integratedLoudnessLufs"))
            }
        }
    }

    @Test
    fun `tails under 200 ms, at half a block, one short of it, and off the hop`() {
        for (fs in QuickenedMeasureSignals.RATES) {
            for (lowBand in listOf(false, true)) {
                // The 352.8 kHz streams past a block with the low band on have their own test, below.
                tails(fs, lowBand) { frames, b -> !(lowBand && fs == 352_800 && frames > b) }
            }
        }
    }

    @Test
    fun `352800 Hz tails past a block with the low band on`() = tails(352_800, true) { frames, b -> frames > b }

    @Test
    fun `TruePeakInterpolator matches the base copy on every push, bit for bit`() {
        val runs = 300_000 // 100k per instance
        var s = 0x5DEECE66DL
        fun rnd(): Double {
            s = s * 6364136223846793005L + 1442695040888963407L
            return ((s ushr 11).toDouble() / (1L shl 53).toDouble()) * 2.0 - 1.0
        }
        val regimes: List<Pair<String, (Int) -> Double>> = listOf(
            "random full scale" to { _ -> rnd() },
            "random as float samples" to { _ -> rnd().toFloat().toDouble() },
            "clipping" to { i -> if ((i / 37) % 2 == 0) (1.5 * StrictMath.sin(i * 0.31)).coerceIn(-1.0, 1.0) else if (i % 3 == 0) 1.0 else -1.0 },
            "silence then signal" to { i -> if (i < runs / 2) 0.0 else 0.9 * rnd() },
            "signal then silence" to { i -> if (i < runs / 2) 0.9 * rnd() else 0.0 },
            "tiny and subnormal" to { i -> when (i % 5) { 0 -> Double.MIN_VALUE * (i % 97); 1 -> -1e-310; 2 -> -0.0; 3 -> 1e-300 * rnd(); else -> java.lang.Float.MIN_VALUE.toDouble() * rnd() } },
            "alternating signs" to { i -> if (i % 2 == 0) 0.999 else -0.999 },
            "alternating full scale" to { i -> if (i % 2 == 0) 1.0 else -1.0 },
        )
        for ((name, gen) in regimes) {
            // Three instances fed interleaved: no state may be shared between them.
            val base = Array(3) { BaseTruePeakInterpolator() }
            val ring = Array(3) { TruePeakInterpolator() }
            for (i in 0 until runs) {
                val x = gen(i)
                val k = i % 3
                val e = base[k].push(x)
                val a = ring[k].push(x)
                if (e.toRawBits() != a.toRawBits()) throw AssertionError("$name: push[$i] (instance $k, x=$x) base=$e ring=$a")
            }
        }
    }

    @Test
    fun `the allocation probe sees the base's per-hop block`() {
        val fs = 44_100
        val x = QuickenedMeasureSignals.make(Signal.MUSIC, fs, 2, fs)
        var allocated = 0L
        for (round in 0 until 3) {
            val acc = BaseLoudnessAccumulator(2, fs)
            allocated = QuickenedMeasureSignals.frameAllocations(x, 2, fs) { b, n -> acc.accumulate(b, n) }.outsideRetires
        }
        assertTrue("base allocates an OpenBlock per hop outside the retire frames; the probe read $allocated bytes", allocated > 0L)
    }

    @Test
    fun `the oracle reproduces the frozen golden`() {
        for (case in QuickenedMeasureGoldenTest.CASES) {
            val x = case.signal()
            val acc = BaseLoudnessAccumulator(case.ch, case.fs, measureLowBand = case.lowBand)
            QuickenedMeasureSignals.feed(x, case.ch, case.fs, Slicing.PRODUCTION_80_MS) { b, n -> acc.accumulate(b, n) }
            val r = acc.finish()
            val f = QuickenedMeasureSignals.figures(r.integratedLoudnessLufs, r.loudnessRangeLu, r.truePeakDbtp, r.lowBand)
            assertEquals(case.name, case.golden, QuickenedMeasureGoldenTest.render(f))
        }
        val base = BaseTruePeakInterpolator()
        assertEquals("interpolator digest", QuickenedMeasureGoldenTest.INTERPOLATOR_DIGEST, QuickenedMeasureGoldenTest.interpolatorDigest { base.push(it) })
    }
}
