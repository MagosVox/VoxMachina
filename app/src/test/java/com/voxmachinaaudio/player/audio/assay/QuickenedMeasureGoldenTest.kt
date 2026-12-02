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
import org.junit.Test

/**
 * Rite of the Quickened Measure, the frozen golden (lock §3 I1 and I4, §6): raw-bit figures the base
 * `LoudnessAccumulator` and `TruePeakInterpolator` of ae5b73ddc produced on six deterministic cases (generated from a
 * verbatim copy of that code, never from the rite's), kept so the rite's figures stay pinned after that copy retired.
 * Integrated LUFS, LRA and true peak are stored as raw bits; every low-band scalar is folded into one 64-bit digest of
 * its raw bits. The cases keep the five-block rates (11025 and 44056 Hz), the 80 Hz corner with its synthesis scalars
 * live, 6 channels, mono clipping, a half-silent stream at 352.8 kHz and a tail at exactly half a block. Each case is
 * fed in production's 80 ms slices and in odd slices (1 frame, odd, longer than a hop) out of a NaN-tailed buffer, and
 * both must reproduce the same figures. The interpolator's every `push` over a 100k-sample deterministic run (random,
 * clipped, silence and subnormals, float-rounded) is folded into one digest. The ring holds ceil(B/H) blocks at every
 * rate of the matrix, read off the instance (I4).
 *
 * The figures run through `log10`, `pow` and `tan`, so a JDK whose intrinsics round differently would fail this test
 * with no code change; regenerate from the base code of ae5b73ddc, never from the working copy.
 */
class QuickenedMeasureGoldenTest {

    class Case(val name: String, val fs: Int, val ch: Int, val lowBand: Boolean, val signal: () -> FloatArray, val golden: String)

    companion object {
        private fun h(fs: Int) = QuickenedMeasureSignals.hopFrames(fs)
        private fun b(fs: Int) = QuickenedMeasureSignals.blockFrames(fs)

        val CASES = listOf(
            Case("11025 stereo music, low band on", 11_025, 2, true, { QuickenedMeasureSignals.make(Signal.MUSIC, 11_025, 2, 22_087) },
                "L=c02c2beeb470675f R=3fe1bbc39bd58df0 T=c0005c290377df1b B=d410209766def2f8"),
            Case("44056 6ch noise, low band off", 44_056, 6, false, { QuickenedMeasureSignals.make(Signal.NOISE, 44_056, 6, 52_904) },
                "L=c01184f2d5f747e0 R=3f93f5839161b700 T=c0172c6f11700f89 B=-"),
            Case("44100 stereo 80 Hz corner, low band on", 44_100, 2, true, { QuickenedMeasureSignals.make(Signal.MUSIC_HP80, 44_100, 2, 66_187) },
                "L=c0284fbacdce2e32 R=3fbe75a3c24ec480 T=c00cffe466f484c9 B=cea4a466d766e48c"),
            Case("96000 mono clipping, low band off", 96_000, 1, false, { QuickenedMeasureSignals.make(Signal.CLIPPING, 96_000, 1, 96_037) },
                "L=bffb6f29f4566d02 R=3f756b87b9b47000 T=3fafd495ea799d91 B=-"),
            Case("352800 stereo half-silent, low band on", 352_800, 2, true, { QuickenedMeasureSignals.make(Signal.HALF_SILENT, 352_800, 2, 247_000) },
                "L=c030cfced33b5fbe R=401c92ec57c627ea T=bffb882864df9b74 B=b131aa6a415eb065"),
            Case("44100 stereo tail at half a block, low band on", 44_100, 2, true, { QuickenedMeasureSignals.make(Signal.NOISE, 44_100, 2, 5 * h(44_100) + b(44_100) / 2) },
                "L=c02246d70d86cdd0 R=3faa9226f78c6700 T=c0175b2273e6d484 B=3854688dc00ef747"),
        )

        const val INTERPOLATOR_DIGEST = -877848180101185672L

        /** `L` integrated, `R` range, `T` true peak (raw bits, `-` for null), `B` the low-band digest (`-` when off). */
        fun render(figures: List<Pair<String, Long?>>): String {
            fun hex(v: Long?) = v?.let { "%016x".format(it) } ?: "-"
            val low = figures.filter { it.first.startsWith("lowBand.") }
            val lowBand = if (figures.single { it.first == "lowBand" }.second == null) "-" else hex(QuickenedMeasureSignals.digest(low))
            return "L=${hex(figures[0].second)} R=${hex(figures[1].second)} T=${hex(figures[2].second)} B=$lowBand"
        }

        /** A digest of [push]'s return over a 100k-sample deterministic run: random, a clipped stretch, silence and subnormals. */
        fun interpolatorDigest(push: (Double) -> Double): Long {
            var s = 0x2545F4914F6CDD1DL
            val out = ArrayList<Pair<String, Long?>>(1)
            var h = 0L
            for (i in 0 until 100_000) {
                s = s * 6364136223846793005L + 1442695040888963407L
                val r = ((s ushr 11).toDouble() / (1L shl 53).toDouble()) * 2.0 - 1.0
                val x = when ((i / 1000) % 4) {
                    0 -> r
                    1 -> (1.6 * r).coerceIn(-1.0, 1.0)
                    2 -> if (i % 7 == 0) 0.0 else 1e-310 * r
                    else -> r.toFloat().toDouble()
                }
                out.clear()
                out += "p" to push(x).toRawBits()
                h = h * 31 + QuickenedMeasureSignals.digest(out)
            }
            return h
        }
    }

    @Test
    fun `production reproduces the base's frozen figures under both slicings`() {
        for (case in CASES) {
            val x = case.signal()
            for (slicing in Slicing.values()) {
                val acc = LoudnessAccumulator(case.ch, case.fs, measureLowBand = case.lowBand)
                QuickenedMeasureSignals.feed(x, case.ch, case.fs, slicing) { b, n -> acc.accumulate(b, n) }
                assertEquals("${case.name}, $slicing", case.golden, render(QuickenedMeasureSignals.figures(acc.finish())))
            }
        }
    }

    @Test
    fun `the ring holds ceil(B over H) blocks at every rate`() {
        val expected = mapOf(11_025 to 5, 44_056 to 5, 44_100 to 4, 96_000 to 4, 352_800 to 4)
        for (fs in QuickenedMeasureSignals.RATES) {
            val b = QuickenedMeasureSignals.blockFrames(fs)
            val h = QuickenedMeasureSignals.hopFrames(fs)
            assertEquals("ceil(B/H) @ $fs", expected[fs], (b + h - 1) / h)
            for (lowBand in listOf(false, true)) {
                val acc = LoudnessAccumulator(2, fs, measureLowBand = lowBand)
                val field = LoudnessAccumulator::class.java.getDeclaredField("ringCapacity").apply { isAccessible = true }
                assertEquals("ring capacity @ $fs lowBand=$lowBand", expected[fs], field.getInt(acc))
            }
        }
    }

    @Test
    fun `TruePeakInterpolator reproduces the base's frozen pushes`() {
        val tp = TruePeakInterpolator()
        assertEquals(INTERPOLATOR_DIGEST, interpolatorDigest { tp.push(it) })
    }
}
