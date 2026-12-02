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

/**
 * Rite of the Native Measure, lock §6: the device harness's signals, slicings and figure extraction
 * ([NativeMeasureDeviceHarness]). The recipes are the JVM proof's (`QuickenedMeasureSignals` in the unit-test source
 * set, which this source set cannot see), so both proofs read the same inputs: an integer LCG for noise and
 * [StrictMath] for every sine and exponential. Not a test class: nothing here carries a JUnit annotation.
 */
internal object NativeMeasureDeviceSignals {

    enum class Signal {
        NOISE, MUSIC, MUSIC_HP80, SILENCE, HALF_SILENT, SILENCE_THEN_SIGNAL, CLIPPING,
        OVER_FULL_SCALE, NAN, NEG_NAN, POS_INF, NEG_INF, SUBNORMAL_DECAY,
    }

    enum class Slicing { PRODUCTION_80_MS, ODD }

    fun blockFrames(fs: Int) = (fs * 0.4).toInt().coerceAtLeast(1)
    fun hopFrames(fs: Int) = (fs * 0.1).toInt().coerceAtLeast(1)

    private class Lcg(seed: Long) {
        private var s = seed * 0x9E3779B97F4A7C15uL.toLong() + 1L
        fun next(): Double {
            s = s * 6364136223846793005L + 1442695040888963407L
            return ((s ushr 40).toInt() / 8388608.0) - 1.0
        }
    }

    private fun sin(x: Double) = StrictMath.sin(x)
    private const val TWO_PI = 2.0 * StrictMath.PI

    private fun music(t: Double, c: Int, rng: Lcg): Double {
        val sinceKick = t % 0.5
        val kick = 0.45 * StrictMath.exp(-sinceKick / 0.06) * sin(TWO_PI * 50.0 * sinceKick)
        return 0.22 * sin(TWO_PI * 55.0 * t + 0.3 * c) + kick + 0.12 * sin(TWO_PI * 440.0 * t + 0.7 * c) +
            0.08 * (0.5 + 0.5 * sin(TWO_PI * 0.7 * t)) * sin(TWO_PI * 1000.0 * t + 1.1 * c) + 0.04 * rng.next()
    }

    /** [frames] interleaved frames of [signal] at [fs] over [ch] channels. */
    fun make(signal: Signal, fs: Int, ch: Int, frames: Int): FloatArray {
        when (signal) {
            Signal.OVER_FULL_SCALE -> return make(Signal.MUSIC, fs, ch, frames).also { for (i in it.indices) it[i] *= 3.5f }
            Signal.NAN -> return make(Signal.MUSIC, fs, ch, frames).also { for (i in (frames / 2) * ch until minOf(it.size, (frames / 2 + 5) * ch)) it[i] = Float.NaN }
            Signal.NEG_NAN -> return make(Signal.MUSIC, fs, ch, frames).also {
                // A NaN with its sign bit set, on every channel for five frames: a meter that clears or keeps the sign of a
                // NaN through abs, max or a filter shows it in the figures' raw bits.
                val negativeNaN = Float.fromBits(0xFFC00000.toInt())
                for (i in (frames / 2) * ch until minOf(it.size, (frames / 2 + 5) * ch)) it[i] = negativeNaN
            }
            Signal.POS_INF -> return make(Signal.MUSIC, fs, ch, frames).also { it[(frames / 3) * ch] = Float.POSITIVE_INFINITY }
            Signal.NEG_INF -> return make(Signal.MUSIC, fs, ch, frames).also { it[(frames / 3) * ch + ch - 1] = Float.NEGATIVE_INFINITY }
            Signal.SUBNORMAL_DECAY -> return FloatArray(frames * ch).also { d ->
                var v = 0.5
                for (f in 0 until frames) {
                    for (c in 0 until ch) d[f * ch + c] = (if ((f + c) % 2 == 0) v else -v).toFloat()
                    v *= 0.97
                }
            }
            else -> Unit
        }
        val out = FloatArray(frames * ch)
        val rngs = Array(ch) { Lcg(1_000L + 31L * it + fs) }
        val highPass = if (signal == Signal.MUSIC_HP80) Array(ch) { AssayCascade(ButterworthDesign.highPass(8, 76.0, fs)) } else null
        for (f in 0 until frames) {
            val t = f.toDouble() / fs
            for (c in 0 until ch) {
                val rng = rngs[c]
                val v: Double = when (signal) {
                    Signal.NOISE -> 0.3 * rng.next()
                    Signal.MUSIC -> music(t, c, rng)
                    Signal.MUSIC_HP80 -> highPass!![c].process(0.1 * rng.next() + 0.5 * music(t, c, rng)) +
                        0.15 * (sin(TWO_PI * 80.0 * t) + sin(TWO_PI * 100.0 * t + 0.4 * c) + sin(TWO_PI * 125.0 * t + 0.9 * c))
                    Signal.SILENCE -> 0.0
                    Signal.HALF_SILENT -> if (f < frames / 2) music(t, c, rng) else 0.0
                    Signal.SILENCE_THEN_SIGNAL -> if (f < frames * 2 / 5) 0.0 else music(t, c, rng)
                    Signal.CLIPPING -> (1.4 * sin(TWO_PI * 997.0 * t + 0.5 * c) + 0.3 * sin(TWO_PI * 63.0 * t)).coerceIn(-1.0, 1.0)
                    else -> error("unreachable: $signal")
                }
                out[f * ch + c] = v.toFloat()
            }
        }
        return out
    }

    /**
     * Feed [x] through [accumulate] in [slicing]'s chunks: the production slicing hands the scan's own slice (80 ms,
     * `LoudnessMeasurementDecoder.SLICE_MS`) per call; the odd slicing cycles 1-frame, odd and larger-than-hop chunks out of
     * one oversized buffer whose tail is NaN, so a reader that strays past the frames it was given moves a figure.
     */
    fun feed(x: FloatArray, ch: Int, fs: Int, slicing: Slicing, accumulate: (FloatArray, Int) -> Unit) {
        val frames = x.size / ch
        when (slicing) {
            Slicing.PRODUCTION_80_MS -> {
                val chunk = maxOf(1, fs * 80 / 1000)
                val buf = FloatArray(chunk * ch)
                var at = 0
                while (at < frames) {
                    val n = minOf(chunk, frames - at)
                    System.arraycopy(x, at * ch, buf, 0, n * ch)
                    accumulate(buf, n)
                    at += n
                }
            }
            Slicing.ODD -> {
                val sizes = intArrayOf(1, 333, 4097, 77, 1, 1102, 2, 9973, 4405)
                val scratch = FloatArray((sizes.max() + 7) * ch)
                var at = 0
                var i = 0
                while (at < frames) {
                    val n = minOf(sizes[i++ % sizes.size], frames - at)
                    scratch.fill(Float.NaN)
                    System.arraycopy(x, at * ch, scratch, 0, n * ch)
                    accumulate(scratch, n)
                    at += n
                }
            }
        }
    }

    /** The largest slice [feed] hands over under [slicing] at [fs]. */
    fun maxSliceFrames(fs: Int, slicing: Slicing): Int =
        if (slicing == Slicing.PRODUCTION_80_MS) maxOf(1, fs * 80 / 1000) else 9973

    /** Every figure the scan stores ([com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.Result]) as raw bits. */
    fun figuresOf(r: com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.Result): List<Pair<String, Long?>> =
        figures(LoudnessAccumulator.Result(r.integratedLufs, null, r.truePeakDbtp, r.lowBand))

    /** Every figure `finish()` returns as raw bits, the low-band scalars' fields by name (reflection, sorted). */
    fun figures(r: LoudnessAccumulator.Result): List<Pair<String, Long?>> {
        val head = listOf(
            "integratedLoudnessLufs" to r.integratedLoudnessLufs?.toRawBits(),
            "loudnessRangeLu" to r.loudnessRangeLu?.toRawBits(),
            "truePeakDbtp" to r.truePeakDbtp?.toRawBits(),
        )
        val low = r.lowBand ?: return head + ("lowBand" to null)
        val fields = LowBandScanSeries.LowBandScalars::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .sortedBy { it.name }
        check(fields.size >= 20) { "LowBandScalars has ${fields.size} fields; the reflection no longer sees them" }
        return head + ("lowBand" to 1L) + fields.map { field ->
            field.isAccessible = true
            val bits = when (val v = field.get(low)) {
                null -> null
                is Double -> v.toRawBits()
                is Int -> v.toLong()
                is Long -> v
                is Boolean -> if (v) 1L else 0L
                else -> error("LowBandScalars.${field.name} has an unhandled type ${v.javaClass}")
            }
            "lowBand." + field.name to bits
        }
    }
}
