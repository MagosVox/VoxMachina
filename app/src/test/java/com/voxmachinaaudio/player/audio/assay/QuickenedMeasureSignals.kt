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

import java.lang.management.ManagementFactory

/**
 * Rite of the Quickened Measure: the signals, slicings and figure extraction the parity, golden and allocation proofs
 * share. Every signal is deterministic on any JVM: an integer LCG for noise and [StrictMath] for every sine and
 * exponential, so the frozen golden reads the same input wherever it runs.
 */
internal object QuickenedMeasureSignals {

    /** The rates of the lock's matrix: 11025 and 44056 open five blocks at once, the rest four. */
    val RATES = intArrayOf(11_025, 44_056, 44_100, 96_000, 352_800)

    enum class Signal { NOISE, MUSIC, MUSIC_HP80, SILENCE, HALF_SILENT, SILENCE_THEN_SIGNAL, CLIPPING }

    enum class Slicing { PRODUCTION_80_MS, ODD }

    fun blockFrames(fs: Int) = (fs * 0.4).toInt().coerceAtLeast(1)
    fun hopFrames(fs: Int) = (fs * 0.1).toInt().coerceAtLeast(1)

    private class Lcg(seed: Long) {
        private var s = seed * 0x9E3779B97F4A7C15uL.toLong() + 1L
        /** Uniform in [-1, 1). */
        fun next(): Double {
            s = s * 6364136223846793005L + 1442695040888963407L
            return ((s ushr 40).toInt() / 8388608.0) - 1.0
        }
    }

    private fun sin(x: Double) = StrictMath.sin(x)
    private const val TWO_PI = 2.0 * StrictMath.PI

    /** Bass at 55 Hz, a decaying 50 Hz kick every 0.5 s, a 440 Hz line, a slowly beating 1 kHz tone and a little noise. */
    private fun music(t: Double, c: Int, rng: Lcg): Double {
        val sinceKick = t % 0.5
        val kick = 0.45 * StrictMath.exp(-sinceKick / 0.06) * sin(TWO_PI * 50.0 * sinceKick)
        return 0.22 * sin(TWO_PI * 55.0 * t + 0.3 * c) + kick + 0.12 * sin(TWO_PI * 440.0 * t + 0.7 * c) +
            0.08 * (0.5 + 0.5 * sin(TWO_PI * 0.7 * t)) * sin(TWO_PI * 1000.0 * t + 1.1 * c) + 0.04 * rng.next()
    }

    /** [frames] interleaved frames of [signal] at [fs] over [ch] channels; each channel differs (phase, noise stream). */
    fun make(signal: Signal, fs: Int, ch: Int, frames: Int): FloatArray {
        val out = FloatArray(frames * ch)
        val rngs = Array(ch) { Lcg(1_000L + 31L * it + fs) }
        // The 80 Hz-corner signal: the music and some noise through an 8th-order 76 Hz high-pass, over equal tones at 80,
        // 100 and 125 Hz (the corner_80 fixture's recipe), so the 63 Hz band falls more than the corner walk's drop
        // below the 100/125 Hz reference and the 80 Hz band does not.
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
                }
                out[f * ch + c] = v.toFloat()
            }
        }
        return out
    }

    /**
     * Feed [x] ([ch] channels) through [accumulate] in [slicing]'s chunks. The production slicing hands an exact 80 ms
     * buffer per call; the odd slicing cycles through 1-frame, odd and larger-than-hop chunks out of one oversized
     * buffer whose tail past `frameCount` is NaN, so a reader that strays past the frames it was given moves a figure.
     */
    fun feed(x: FloatArray, ch: Int, fs: Int, slicing: Slicing, accumulate: (FloatArray, Int) -> Unit) {
        val frames = x.size / ch
        when (slicing) {
            Slicing.PRODUCTION_80_MS -> {
                val chunk = (fs * 0.08).toInt()
                var at = 0
                while (at < frames) {
                    val n = minOf(chunk, frames - at)
                    accumulate(x.copyOfRange(at * ch, (at + n) * ch), n)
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

    /** The low-band scalars' fields, sorted by name, each as raw bits (a count as its value; null stays null). */
    fun lowBandFigures(low: LowBandScanSeries.LowBandScalars): List<Pair<String, Long?>> {
        val fields = LowBandScanSeries.LowBandScalars::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .sortedBy { it.name }
        check(fields.size >= 20) { "LowBandScalars has ${fields.size} fields; the reflection no longer sees them" }
        return fields.map { field ->
            field.isAccessible = true
            val bits = when (val v = field.get(low)) {
                null -> null
                is Double -> v.toRawBits()
                is Int -> v.toLong()
                is Long -> v
                is Boolean -> if (v) 1L else 0L
                else -> error("LowBandScalars.${field.name} has an unhandled type ${v.javaClass}")
            }
            field.name to bits
        }
    }

    /** Every figure `finish()` returns, as raw bits, in a fixed order. */
    fun figures(lufs: Double?, lra: Double?, tp: Double?, low: LowBandScanSeries.LowBandScalars?): List<Pair<String, Long?>> {
        val head = listOf("integratedLoudnessLufs" to lufs?.toRawBits(), "loudnessRangeLu" to lra?.toRawBits(), "truePeakDbtp" to tp?.toRawBits())
        return if (low == null) head + ("lowBand" to null) else head + ("lowBand" to 1L) + lowBandFigures(low).map { "lowBand." + it.first to it.second }
    }

    fun figures(r: LoudnessAccumulator.Result) = figures(r.integratedLoudnessLufs, r.loudnessRangeLu, r.truePeakDbtp, r.lowBand)

    /** A compact 64-bit FNV-1a digest of [figures] (names and raw bits; null distinct from every value). */
    fun digest(figures: List<Pair<String, Long?>>): Long {
        var h = -0x340d631b7bdddcdbL
        fun mix(b: Long) {
            for (k in 0 until 8) {
                h = h xor ((b ushr (8 * k)) and 0xFF)
                h *= 0x100000001b3L
            }
        }
        for ((name, bits) in figures) {
            for (c in name) mix(c.code.toLong())
            if (bits == null) mix(0x7FF8DEADBEEF0001L) else { mix(1L); mix(bits) }
        }
        return h
    }

    /** True when the accumulator retires its oldest block right after frame [f] (0-based): f = kH + B - 1, k >= 0. */
    fun isRetireFrame(f: Int, fs: Int): Boolean {
        val b = blockFrames(fs)
        val h = hopFrames(fs)
        return f >= b - 1 && (f - (b - 1)) % h == 0
    }

    /** Bytes this thread allocates per frame of [x] when it is fed to [accumulate] one frame per call (one buffer, reused). */
    class FrameAllocations(val outsideRetires: Long, val atRetires: Long, val retireFrames: Int)

    private val threadBean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun allocatedBytes() = threadBean.getThreadAllocatedBytes(Thread.currentThread().id)

    /**
     * The thread's allocated bytes read around each one-frame [accumulate] call, summed apart over the frames that
     * retire a block ([isRetireFrame]) and every other frame (every block opening, every per-frame and per-sample step).
     */
    fun frameAllocations(x: FloatArray, ch: Int, fs: Int, accumulate: (FloatArray, Int) -> Unit): FrameAllocations {
        val frame = FloatArray(ch)
        var outside = 0L
        var atRetires = 0L
        var retires = 0
        for (f in 0 until x.size / ch) {
            System.arraycopy(x, f * ch, frame, 0, ch)
            val before = allocatedBytes()
            accumulate(frame, 1)
            val allocated = allocatedBytes() - before
            if (isRetireFrame(f, fs)) {
                atRetires += allocated
                retires++
            } else {
                outside += allocated
            }
        }
        return FrameAllocations(outside, atRetires, retires)
    }

    /**
     * The calibration for [frameAllocations]'s retire frames, read by the same probe in the same JVM: the bytes [adds]
     * `add`s of distinct non-constant figures to a fresh `mutableListOf<Double>()` allocate, that is one boxed Double
     * each plus the list's own amortised growth, exactly what the accumulator's block list does per scored block.
     */
    fun boxedListAddBytes(adds: Int, seed: Double): Long {
        val list = mutableListOf<Double>()
        var sum = 0L
        for (i in 0 until adds) {
            val v = seed + i * 0.25
            val before = allocatedBytes()
            list.add(v)
            sum += allocatedBytes() - before
        }
        check(list.size == adds)
        return sum
    }
}
