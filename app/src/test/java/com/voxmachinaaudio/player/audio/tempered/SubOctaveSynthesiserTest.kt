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

package com.voxmachinaaudio.player.audio.tempered

import com.voxmachinaaudio.player.audio.assay.AssayBiquadCoefficients
import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.responseAt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tier 2's synthesiser and its phase-halving divider (Basshead's Benediction G3d, cure A; execution doc §5.4-3), against
 * the bench's `phase_halver` (fixture `tempered/g3a_golden_vectors.json`, "synthesiser" and "quadrature", from
 * `tools/tempered_bench/g3a_golden.py`).
 *
 * TA1: the source band, both quadrature branches, `A`, the halved band and the post-filtered output match the bench at
 * 44.1, 48 and 192 kHz across three corners, and so do the output's RMS and peak and `A`'s peak; a single tone becomes a
 * pure octave-down at its own level; `|out| ≤ A` at every sample for every state of the divider's sign and every input; the
 * toggle rule keeps the output continuous through the phase wrap in either direction and toggles once per revolution and
 * only where `I < 0` and `Q` changes sign, and exactly once through an exact tie (`Q = ±0`, `I < 0`) either way, by hand-derived signs; a reset returns the unit to its from-rest sequence and a copy continues as its
 * source does; the pair holds a quarter-cycle over 80 … 178.2 Hz to the pinned figure at every family rate; the post-filter's
 * `‖h‖₁` (an independent 8 s impulse walk of [AssayCascade]) is bounded by the pinned supremum at every family rate and corner; the divider's gate is the first frame at which
 * both composite fronts' ℓ1 tails fall to the pinned residue.
 * TA2: the sub-octave the stage will add is the one the bench listened to and the bound was proven against (§5.4-3: amplitude
 * bounded by `A` by construction, not a limiter).
 * TA3: band and `I`/`Q` within 1e-9 / 1e-8; the post-filtered output within 1e-7; RMS and peak within 1e-7; the quadrature
 * errors within 1e-6° of the bench's; `‖h‖₁` within 1e-5 of the bench's 8 s walk.
 */
class SubOctaveSynthesiserTest {

    private val doc: JsonObject = run {
        val text = requireNotNull(javaClass.classLoader?.getResource("tempered/g3a_golden_vectors.json")) {
            "fixture tempered/g3a_golden_vectors.json missing"
        }.readText()
        Json.parseToJsonElement(text).jsonObject
    }
    private val vectors: List<JsonObject> = doc["synthesiser"]!!.jsonArray.map { it.jsonObject }

    /** `g3a_golden.tone_signal`: tones with per-channel phase offsets, optional amplitude modulation, float32 rounding. */
    private fun signal(v: JsonObject): Array<DoubleArray> {
        val fs = v["fs"]!!.jsonPrimitive.int
        val n = (v["seconds"]!!.jsonPrimitive.double * fs).toInt()
        val ch = v["channels"]!!.jsonPrimitive.int
        val tones = v["tones"]!!.jsonArray.map { t -> t.jsonArray.let { it[0].jsonPrimitive.double to it[1].jsonPrimitive.double } }
        val am = v["am_hz"]!!.jsonPrimitive.double
        return Array(ch) { c ->
            DoubleArray(n) { i ->
                val t = i.toDouble() / fs
                var acc = 0.0
                for ((k, tone) in tones.withIndex()) acc += tone.second * sin(2.0 * PI * tone.first * t + 0.37 * k * (c + 1))
                if (am > 0.0) acc *= 0.6 + 0.4 * sin(2.0 * PI * am * t)
                acc.toFloat().toDouble()
            }
        }
    }

    private fun JsonObject.grid(key: String) = this[key]!!.jsonArray.map { r -> r.jsonArray.map { it.jsonPrimitive.double } }

    @Test
    fun `the synthesiser reproduces the bench on every vector`() {
        for (v in vectors) {
            val fs = v["fs"]!!.jsonPrimitive.int
            val corner = v["corner_hz"]!!.jsonPrimitive.double
            val stride = v["stride"]!!.jsonPrimitive.int
            val x = signal(v)
            val bandGolden = v.grid("band_sampled")
            val iGolden = v.grid("i_sampled")
            val qGolden = v.grid("q_sampled")
            val aGolden = v.grid("a_sampled")
            val halvedGolden = v.grid("halved_sampled")
            val outGolden = v.grid("out_sampled")
            var sumSq = 0.0
            var peak = 0.0
            var peakA = 0.0
            var count = 0L
            for (c in x.indices) {
                val synth = SubOctaveSynthesiser(corner, fs)
                // The synthesiser's own sections, driven apart, to read the intermediate signals the bench samples.
                val source = AssayCascade(synth.sourceSections)
                val branchI = AssayCascade(synth.branchISections)
                val branchQ = AssayCascade(synth.branchQSections)
                val divider = PhaseHalvingDivider()
                for (i in x[c].indices) {
                    val band = source.process(x[c][i])
                    val bi = branchI.process(band)
                    val bq = branchQ.process(band)
                    val halved = divider.process(bi, bq)
                    val a = divider.envelope
                    val out = synth.process(x[c][i])
                    assertEquals("the synthesiser's envelope is the divider's", a, synth.envelope, 1e-12)
                    sumSq += out * out
                    peak = max(peak, abs(out))
                    peakA = max(peakA, a)
                    count++
                    if (i % stride == 0) {
                        val k = i / stride
                        assertEquals("band $fs/$corner ch$c @$i", bandGolden[k][c], band, 1e-9)
                        assertEquals("I $fs/$corner ch$c @$i", iGolden[k][c], bi, 1e-8)
                        assertEquals("Q $fs/$corner ch$c @$i", qGolden[k][c], bq, 1e-8)
                        assertEquals("A $fs/$corner ch$c @$i", aGolden[k][c], a, 1e-8)
                        assertEquals("halved $fs/$corner ch$c @$i", halvedGolden[k][c], halved, 1e-8)
                        assertEquals("out $fs/$corner ch$c @$i", outGolden[k][c], out, OUT_TOL)
                    }
                }
            }
            assertEquals("rms $fs/$corner", v["out_rms"]!!.jsonPrimitive.double, sqrt(sumSq / count), OUT_TOL)
            assertEquals("peak $fs/$corner", v["out_peak"]!!.jsonPrimitive.double, peak, OUT_TOL)
            assertEquals("peak of A $fs/$corner", v["a_peak"]!!.jsonPrimitive.double, peakA, 1e-8)
        }
    }

    /**
     * A single tone becomes a pure octave-down at its own level (§5.4-3): from the post-filter's output the component at
     * `f/2` has the amplitude `½·|H_src(f)|·|H_post(f/2)|` within 0.5 %, and everything else holds under −30 dB of its
     * power (the pair's quadrature error is 0.04° at 48 kHz; the measured figures are in the report). The expected level
     * is derived from the two filters' ANALYTIC responses ([responseAt]) and the tone's own amplitude (the all-pass pair has
     * unit gain), never from the divider's own envelope, so a divider that mis-scaled its output could not pass by agreeing
     * with itself. One tone at the source band's centre per corner, and at both edges.
     */
    @Test
    fun `a single tone becomes a pure octave-down at its own level, at every corner`() {
        val fs = 48_000
        val report = StringBuilder()
        for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
            val lo = 2.0 * SPEC_FLOOR_HZ
            val hi = 2.0 * corner * SPEC_TOP_RATIO
            for ((label, f) in listOf("low edge" to lo * 1.05, "centre" to sqrt(lo * hi), "high edge" to hi * 0.95)) {
                val synth = SubOctaveSynthesiser(corner, fs)
                // Whole cycles of f/2 in the analysis window; the first 3 s are the settling.
                val settle = 3 * fs
                val cycles = 200
                val window = Math.round(cycles * fs / (f / 2.0)).toInt()
                var sumSq = 0.0
                var re = 0.0
                var im = 0.0
                for (i in 0 until settle + window) {
                    val out = synth.process(0.5 * sin(2.0 * PI * f * i / fs))
                    if (i >= settle) {
                        val t = (i - settle).toDouble() / fs
                        re += out * cos(2.0 * PI * f / 2.0 * t)
                        im += out * sin(2.0 * PI * f / 2.0 * t)
                        sumSq += out * out
                    }
                }
                val amplitude = 2.0 * hypot(re, im) / window
                val a = 0.5 * synth.sourceSections.responseAt(2.0 * PI * f / fs).magnitude()
                val h = SubOctaveSynthesiser.postFilter(corner, fs).responseAt(2.0 * PI * (f / 2.0) / fs).magnitude()
                val expected = a * h
                val power = sumSq / window
                val other = max(power - amplitude * amplitude / 2.0, 1e-30)
                val otherDb = 10.0 * log10(other / (amplitude * amplitude / 2.0))
                assertEquals("corner $corner $label ($f Hz): the octave-down's amplitude is ½·|H_src(f)|·|H_post(f/2)|", expected, amplitude, 0.005 * expected)
                assertTrue("corner $corner $label: everything but the octave-down is $otherDb dB (need ≤ −30)", otherDb <= -30.0)
                report.append(" ${corner.toInt()}/$label: A %.4f, octave-down %.4f (expected %.4f), the rest %.1f dB;".format(a, amplitude, expected, otherDb))
            }
        }
        println("SubOctaveSynthesiserTest single tones at 48 kHz:$report")
    }

    /** `|out| ≤ A` at every sample, from every reachable state of the divider's sign and previous-Q memory, on every kind of input. */
    @Test
    fun `the divider's output never exceeds A, whatever its state and input`() {
        val rng = Random(20261113)
        var worst = 0.0
        var samples = 0L
        for (trial in 0 until 400) {
            val d = PhaseHalvingDivider()
            // A random prefix drives the sign and the previous-Q memory to an arbitrary reachable state.
            for (i in 0 until rng.nextInt(50)) d.process(rng.nextGaussian(), rng.nextGaussian())
            var phase = rng.nextDouble() * 2.0 * PI
            val step = (rng.nextDouble() - 0.5) * 2.5
            for (i in 0 until 600) {
                val kind = trial % 5
                val (iv, qv) = when (kind) {
                    0 -> rng.nextGaussian() to rng.nextGaussian() // noise
                    1 -> { phase += step; cos(phase) to sin(phase) } // a rotating note, either way, any rate up to a wrap per two samples
                    2 -> { phase += step; 3.0 * cos(phase) to 0.1 * sin(phase) } // a squashed ellipse
                    3 -> (if (rng.nextInt(4) == 0) 0.0 else rng.nextGaussian() * 1e-9) to (if (rng.nextInt(4) == 0) -0.0 else rng.nextGaussian() * 1e-9) // near silence, signed zeros
                    else -> (rng.nextInt(3) - 1).toDouble() to (rng.nextInt(3) - 1).toDouble() // the lattice, exact ties
                }
                val out = d.process(iv, qv)
                val a = d.envelope
                assertEquals("A is the hypot", hypot(iv, qv), a, 1e-12 * max(1.0, a))
                assertTrue("|out| ${abs(out)} ≤ A $a (trial $trial, i $i)", abs(out) <= a * (1.0 + 1e-15))
                worst = max(worst, if (a > 0.0) abs(out) / a else 0.0)
                samples++
            }
        }
        println("SubOctaveSynthesiserTest |out| ≤ A over $samples samples: worst |out|/A = $worst")
        assertTrue("|out|/A reaches 1 when the note is in phase: $worst", worst > 0.999)
    }

    /** The toggle rule: once per revolution, only where I < 0 and Q changes sign, continuous through the wrap in either direction. */
    @Test
    fun `the sign toggles once per revolution at the phase wrap, in either direction, and the output stays continuous`() {
        for (direction in doubleArrayOf(1.0, -1.0)) {
            val d = PhaseHalvingDivider()
            val stepsPerRevolution = 64
            val a = 0.8
            var previous = Double.NaN
            var toggles = 0
            var lastSignOfOut = 0.0
            for (n in 0 until 4 * stepsPerRevolution) { // four revolutions: cos(φ/2) completes two periods
                // From rest the divider starts at φ = 0 (I = A, Q = 0), the output A·cos(φ/2) with φ unwrapped.
                val phi = direction * 2.0 * PI * n / stepsPerRevolution
                val out = d.process(a * cos(phi), a * sin(phi))
                val expected = a * cos(phi / 2.0)
                assertEquals("direction $direction, step $n: A·cos(φ/2)", expected, out, 1e-12)
                if (!previous.isNaN()) assertTrue("continuous: |Δ| ${abs(out - previous)}", abs(out - previous) < 0.2 * a)
                previous = out
                val s = if (out > 0.0) 1.0 else if (out < 0.0) -1.0 else lastSignOfOut
                if (lastSignOfOut != 0.0 && s != lastSignOfOut) toggles++
                if (s != 0.0) lastSignOfOut = s
            }
            // cos(φ/2) changes sign once per revolution (at φ = π, 3π, 5π, 7π): four revolutions, four sign changes.
            assertEquals("direction $direction: the output changes sign once per revolution", 4, toggles)
        }
        // Q changing sign with I > 0 is the phase passing 0, not π: no toggle. I < 0 with Q holding its sign: none either.
        val d = PhaseHalvingDivider()
        d.process(1.0, -0.2)
        assertEquals("I > 0, Q crosses 0: no toggle", 1.0 * sqrt(1.0 + 0.04).let { sqrt(it * (it + 1.0) / 2.0) }, d.process(1.0, 0.2), 0.0)
        val e = PhaseHalvingDivider()
        e.process(-1.0, 0.2)
        val staying = e.process(-1.0, 0.3) // I < 0, Q stays positive: no toggle (the first call toggled nothing: previous Q was non-negative)
        assertTrue("I < 0, Q keeps its sign: the output keeps the + sign", staying > 0.0)
        val f = PhaseHalvingDivider()
        f.process(-1.0, 0.2)
        val crossed = f.process(-1.0, -0.2) // I < 0 and Q changes sign: toggled
        assertTrue("I < 0 and Q changes sign: the sign flips", crossed < 0.0)
    }

    /**
     * The toggle rule at the exact tie, hand-derived from the KDoc (§5.4-3: "the sign `s` toggles where the phase wraps through
     * `±π`: `I < 0` and `Q` changes sign"; the sign of `Q` is "negative" for `Q < 0` and "not negative" for `+0.0` and `-0.0` alike,
     * the one convention that gives every crossing of the negative real axis exactly one toggle, never none and never two).
     * With `I = −1` throughout (so `A = hypot(−1, Q)` and the output magnitude `√(A·(A − 1)/2)` is 0 exactly at `Q = ±0`, and
     * 0.100489 at `Q = ±0.2`, `A = √1.04 = 1.019804`, `A·(A − 1)/2 = 0.010098`), from rest (`s = +1`, `Q` not negative):
     *
     * - down through the tie, `Q`: +0.2, 0, −0.2 → not negative, not negative, negative: ONE toggle, at the third sample;
     *   `s`: +, +, −; outputs +0.100489, +0, −0.100489.
     * - then up through it, −0.2, −0.0, +0.2 → negative, not negative, not negative: ONE toggle, at the second sample;
     *   `s`: −, +, + (net toggles over the two crossings: two, and `s` is back to +).
     * - lingering at the tie: +0.2, 0, −0.0, 0, −0.2 → one toggle, at the last; −0.2, −0.0, 0, +0.2 → one, at the second.
     *
     * The zero outputs' sign is `s` itself (`s·0.0`), read from the sign bit.
     */
    @Test
    fun `the sign toggles exactly once through an exact tie, Q at 0 or -0 with I negative, in either direction`() {
        fun signs(start: PhaseHalvingDivider, vararg q: Double): List<Int> = q.map { qv ->
            val out = start.process(-1.0, qv)
            if (java.lang.Double.doubleToRawLongBits(out) < 0L) -1 else 1
        }
        val magnitude = 0.100489
        val d = PhaseHalvingDivider()
        assertEquals("sample 1: s = +, magnitude by hand", magnitude, d.process(-1.0, 0.2), 1e-6)
        val down = PhaseHalvingDivider()
        assertEquals("down through the tie: + + − (one toggle, at the third sample)", listOf(1, 1, -1), signs(down, 0.2, 0.0, -0.2))
        assertEquals("the sample after the tie has the magnitude by hand and the sign −", -magnitude, down.process(-1.0, -0.2), 1e-6)
        assertEquals("up through the tie, from s = −: − + + (one toggle, at the second sample)", listOf(-1, 1, 1), signs(down, -0.2, -0.0, 0.2))
        val linger = PhaseHalvingDivider()
        assertEquals("lingering at the tie from above: + + + + − (one toggle)", listOf(1, 1, 1, 1, -1), signs(linger, 0.2, 0.0, -0.0, 0.0, -0.2))
        val lingerUp = PhaseHalvingDivider()
        signs(lingerUp, -0.2) // s = −
        assertEquals("lingering at the tie from below: − then + + + (one toggle, at the first zero)", listOf(1, 1, 1), signs(lingerUp, -0.0, 0.0, 0.2))
        // I positive: the tie is the phase passing 0, not π, and never toggles.
        val positive = PhaseHalvingDivider()
        for (q in doubleArrayOf(0.2, 0.0, -0.0, -0.2, -0.0, 0.0, 0.2)) assertTrue("I > 0, Q = $q: no toggle", positive.process(1.0, q) > 0.0)
    }

    @Test
    fun `a reset restores the from-rest sequence and a copy continues as its source does`() {
        val fs = 48_000
        val x = DoubleArray(fs) { i -> 0.4 * sin(2.0 * PI * 90.0 * i / fs) + 0.2 * sin(2.0 * PI * 141.0 * i / fs) }
        val synth = SubOctaveSynthesiser(100.0, fs)
        val first = DoubleArray(4000) { synth.process(x[it]) }
        for (i in 0 until 777) synth.process(x[i + 4000])
        synth.reset()
        assertEquals("reset clears A", 0.0, synth.envelope, 0.0)
        val again = DoubleArray(4000) { synth.process(x[it]) }
        for (i in first.indices) assertEquals(first[i], again[i], 0.0)

        // A copy taken mid-stream (the stage's shadow) continues exactly as its source: same outputs, same A, gated or not.
        val live = SubOctaveSynthesiser(100.0, fs)
        val shadow = SubOctaveSynthesiser(100.0, fs)
        for (i in 0 until 9000) live.process(x[i])
        shadow.copyStateFrom(live)
        for (i in 9000 until 12000) {
            assertEquals("copy @$i", live.process(x[i]), shadow.process(x[i]), 0.0)
            assertEquals("copy A @$i", live.envelope, shadow.envelope, 0.0)
        }
        // The gate: the source and both branches keep running, the divider and the post-filter are fed zeros.
        val gated = SubOctaveSynthesiser(100.0, fs)
        for (i in 0 until 3000) assertEquals("gated output is 0 at $i", 0.0, gated.processGated(x[i]), 0.0)
        assertEquals("gated A is 0", 0.0, gated.envelope, 0.0)
        // After the gate lifts the fronts hold the history they ran on: the next process matches an ungated twin's A from there.
        val twin = SubOctaveSynthesiser(100.0, fs)
        for (i in 0 until 3000) twin.process(x[i])
        gated.process(x[3000])
        twin.process(x[3000])
        assertEquals("the gated unit's fronts ran on: A matches the ungated twin's", twin.envelope, gated.envelope, 1e-12)
    }

    /**
     * The pair's quarter-cycle, at every family rate (execution doc §5.4-3): the worst `|D(f) − 90°|` over 80 … 178.2 Hz
     * through the DIGITAL responses of the two branch biquads, against the pinned figures and the bench's.
     */
    @Test
    fun `the quadrature pair holds a quarter-cycle over the widest source band at every family rate`() {
        val golden = doc["quadrature"]!!.jsonObject["errors"]!!.jsonArray.map { it.jsonObject }
        assertEquals("17 family rates", 17, golden.size)
        val lo = 2.0 * SPEC_FLOOR_HZ
        val hi = 2.0 * 100.0 * SPEC_TOP_RATIO
        val report = StringBuilder()
        var worstFamily = 0.0
        for (g in golden) {
            val fs = g["fs"]!!.jsonPrimitive.int
            val i = listOf(SubOctaveSynthesiser.allPassBiquad(TemperedConstants.ALL_PASS_I_HZ, fs))
            val q = listOf(SubOctaveSynthesiser.allPassBiquad(TemperedConstants.ALL_PASS_Q_HZ, fs))
            var worst = 0.0
            val n = 4000
            for (k in 0 until n) {
                val f = lo * Math.pow(hi / lo, k.toDouble() / (n - 1))
                val w = 2.0 * PI * f / fs
                val a = i.responseAt(w)
                val b = q.responseAt(w)
                assertEquals("the all-pass has unit gain ($fs, $f Hz)", 1.0, a.magnitude(), 1e-9)
                val d = Math.toDegrees(abs(atan2(a.im * b.re - a.re * b.im, a.re * b.re + a.im * b.im)))
                worst = max(worst, abs(d - 90.0))
            }
            assertEquals("the bench's figure at $fs", g["worst_error_deg"]!!.jsonPrimitive.double, worst, 1e-6)
            assertTrue("fs=$fs: $worst° within the family figure ${TemperedConstants.QUADRATURE_ERROR_FAMILY_DEG}", worst <= TemperedConstants.QUADRATURE_ERROR_FAMILY_DEG)
            if (fs >= 44_100) assertTrue("fs=$fs: $worst° within ${TemperedConstants.QUADRATURE_ERROR_FROM_44K_DEG}", worst <= TemperedConstants.QUADRATURE_ERROR_FROM_44K_DEG)
            if (fs == 768_000) assertEquals("at 768 kHz the digital pair is the analog design", TemperedConstants.QUADRATURE_ERROR_ANALOG_DEG, worst, 1e-3)
            worstFamily = max(worstFamily, worst)
            report.append(" $fs: %.4f°;".format(worst))
        }
        assertEquals("the family figure is the 8 kHz worst, rounded up at the third decimal", worstFamily, TemperedConstants.QUADRATURE_ERROR_FAMILY_DEG, 1e-3)
        println("SubOctaveSynthesiserTest quadrature error over $lo … $hi Hz by rate:$report")
    }

    /**
     * The rate term `ε_A` (execution doc §5.4-3, `tools/tempered_bench/eps_a_bench.py`): the scan measures `P_A` at the file's rate
     * and the stage runs at the session's, so `peak(A at one rate) / peak(A at another) − 1` must stay within the pinned
     * [TemperedConstants.EPSILON_A]. Here, on the production synthesiser, tones at the source band's edges, its high skirt and its
     * centre, a two-tone and a Hann burst, at every corner (noise and the eight listening inputs stay with the bench, which
     * owns them: they are not reproducible across rates here), sampled at 8, 44.1, 48, 192 and 768 kHz (the bench's extremes and the common rates); the bench's
     * worst case (a tone on the high skirt at the 100 Hz corner, largest at 768 kHz and smallest at 8 kHz) is reproduced, so the
     * pinned measure is the live one, and the pin is the measure rounded up.
     */
    @Test
    fun `the rate term bounds the envelope's peak across family rates and reproduces the bench's worst case`() {
        val rates = intArrayOf(8_000, 44_100, 48_000, 192_000, 768_000)
        var worst = 0.0
        var worstAt = ""
        var skirtAt100 = 0.0
        for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
            val lo = 2.0 * SPEC_FLOOR_HZ
            val hi = 2.0 * corner * SPEC_TOP_RATIO
            val centre = sqrt(lo * hi)
            val kinds: List<Pair<String, (Double) -> Double>> = listOf(
                "low edge" to { t: Double -> 0.5 * sin(2.0 * PI * lo * t) },
                "high edge" to { t: Double -> 0.5 * sin(2.0 * PI * hi * t) },
                "high skirt" to { t: Double -> 0.5 * sin(2.0 * PI * hi * 1.15 * t) },
                "centre" to { t: Double -> 0.5 * sin(2.0 * PI * centre * t) },
                // Two notes at once (finding 2 of §5.4-3: not cured, but the rate term must still hold on them).
                "two tones" to { t: Double -> 0.3 * sin(2.0 * PI * lo * 1.3 * t) + 0.3 * sin(2.0 * PI * hi * 0.8 * t + 0.5) },
                // A burst: the centre tone under a 0.25 s Hann gate from 0.5 s, the same instants at every rate.
                "burst" to { t: Double -> if (t < 0.5 || t >= 0.75) 0.0 else 0.5 * sin(2.0 * PI * centre * t) * 0.5 * (1.0 - cos(2.0 * PI * (t - 0.5) / 0.25)) },
            )
            for ((name, signal) in kinds) {
                val peaks = rates.map { fs ->
                    val unit = SubOctaveSynthesiser(corner, fs)
                    var peak = 0.0
                    for (i in 0 until 2 * fs) {
                        unit.process(signal(i.toDouble() / fs))
                        peak = max(peak, unit.envelope)
                    }
                    peak
                }
                val eps = peaks.max() / peaks.min() - 1.0
                if (eps > worst) { worst = eps; worstAt = "corner ${corner.toInt()} $name: max at ${rates[peaks.indexOf(peaks.max())]} Hz, min at ${rates[peaks.indexOf(peaks.min())]} Hz" }
                if (corner == 100.0 && name == "high skirt") skirtAt100 = eps
            }
        }
        println("SubOctaveSynthesiserTest rate term: worst $worst ($worstAt); pinned ${TemperedConstants.EPSILON_A}, measured at the bench ${TemperedConstants.EPSILON_A_MEASURED}")
        assertTrue("ε_A = ${TemperedConstants.EPSILON_A} bounds the production envelope's rate spread $worst", worst <= TemperedConstants.EPSILON_A)
        assertEquals("the bench's worst case reproduces", TemperedConstants.EPSILON_A_MEASURED, skirtAt100, 1e-4)
        assertTrue("the pin is the measure rounded up", TemperedConstants.EPSILON_A >= TemperedConstants.EPSILON_A_MEASURED && TemperedConstants.EPSILON_A - TemperedConstants.EPSILON_A_MEASURED < 1e-3)
    }

    /** The all-pass biquad's poles are real and distinct (so `ZeroInputDecay` reads it unchanged) and its numerator is its denominator reversed. */
    @Test
    fun `an all-pass branch is one biquad with distinct real poles and a reversed numerator`() {
        for (fs in intArrayOf(8_000, 44_100, 48_000, 192_000, 768_000)) {
            for (breaks in listOf(TemperedConstants.ALL_PASS_I_HZ, TemperedConstants.ALL_PASS_Q_HZ)) {
                val c = SubOctaveSynthesiser.allPassBiquad(breaks, fs)
                assertEquals(1.0, c.b2, 0.0)
                assertEquals(c.a2, c.b0, 0.0)
                assertEquals(c.a1, c.b1, 0.0)
                val disc = c.a1 * c.a1 - 4.0 * c.a2
                assertTrue("fs=$fs: real, distinct poles (discriminant $disc)", disc > 0.0)
                val r1 = (-c.a1 + sqrt(disc)) / 2.0
                val r2 = (-c.a1 - sqrt(disc)) / 2.0
                assertTrue("fs=$fs: both poles inside the circle ($r1, $r2)", abs(r1) < 1.0 && abs(r2) < 1.0)
            }
        }
    }

    /**
     * `‖h‖₁` of the post-filter at every family rate and corner against the pinned supremum (execution doc §5.1, §5.4-3): the
     * pinned figure bounds every rate's norm, is the measured supremum rounded up at the fourth decimal, and the norm is all but
     * rate-independent; the bench's 8 s walk agrees within 1e-5.
     */
    @Test
    fun `the post-filter's l1 norm is bounded by the pinned supremum at every family rate and corner`() {
        val golden = doc["quadrature"]!!.jsonObject["l1"]!!.jsonArray.map { it.jsonObject }
        val worstPerCorner = DoubleArray(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size)
        val at768k = DoubleArray(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size)
        val benchWorst = DoubleArray(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size)
        assertEquals("the bench walked every family rate at every corner", 17 * TemperedConstants.ADMISSIBLE_CORNERS_HZ.size, golden.size)
        for (g in golden) {
            val fs = g["fs"]!!.jsonPrimitive.int
            val corner = g["corner_hz"]!!.jsonPrimitive.double
            val i = TemperedConstants.ADMISSIBLE_CORNERS_HZ.indexOfFirst { it == corner }
            benchWorst[i] = max(benchWorst[i], g["l1_norm"]!!.jsonPrimitive.double)
            val l1 = impulseL1(SubOctaveSynthesiser.postFilter(corner, fs), fs)
            assertEquals("l1 at $fs/$corner against the bench's walk", g["l1_norm"]!!.jsonPrimitive.double, l1, 1e-5)
            worstPerCorner[i] = max(worstPerCorner[i], l1)
            if (fs == 768_000) at768k[i] = l1
        }
        for (i in TemperedConstants.ADMISSIBLE_CORNERS_HZ.indices) {
            val pinned = TemperedConstants.POST_FILTER_L1_SUPREMUM[i]
            println("SubOctaveSynthesiserTest: corner ${TemperedConstants.ADMISSIBLE_CORNERS_HZ[i]} Hz: l1 supremum over the family rates ${worstPerCorner[i]} (768 kHz ${at768k[i]}), pinned $pinned")
            assertTrue("supremum for ${TemperedConstants.ADMISSIBLE_CORNERS_HZ[i]} Hz: pinned $pinned ≥ measured ${worstPerCorner[i]}", pinned >= worstPerCorner[i])
            // The Python bench's own supremum (an independent walk of the independent design), rounded up at the fourth decimal.
            assertEquals("the pin is the BENCH's supremum ${benchWorst[i]} rounded up at the fourth decimal", Math.ceil(benchWorst[i] * 1e4) / 1e4, pinned, 1e-9)
            assertEquals("the pinned supremum is the measured one rounded up at the fourth decimal", worstPerCorner[i], pinned, 1e-4)
            assertEquals("the norm is all but rate-independent: 768 kHz within 4e-4 of the supremum (the 8 kHz warp; observed spread 6.5e-5 at 50 Hz to 3.8e-4 at 100 Hz, an OBSERVATION not a §5.4-3 invariant: the invariant is the pin above)", worstPerCorner[i], at768k[i], 4e-4)
        }
    }

    /**
     * The ruled post-filter (§5.4-3, the Regent 2026-11-14, "8th order, lower edge"): a 2nd-order Butterworth high-pass at
     * `f_T·2^(−1/2)` and an 8th-order Butterworth low-pass at `f_corner·2^(−1/6)`. The constants are checked against the spec's
     * own figures (written in this file, not read from them), and the production design against the closed form
     * `|H|² = 1/(1 + (tan(π·f_h/fs)/tan(ω/2))^{2·2}) · 1/(1 + (tan(ω/2)/tan(π·f_c'/fs))^{2·8})` at every family rate and corner:
     * flat to the lower edge, −3.01 dB at it, and the order's slope above it.
     */
    @Test
    fun `the post-filter is a 2nd-order high-pass and an 8th-order low-pass a sixth of an octave under the corner, at every family rate`() {
        assertEquals(SPEC_LOW_PASS_ORDER, TemperedConstants.POST_FILTER_LOW_PASS_ORDER)
        assertEquals(SPEC_HIGH_PASS_ORDER, TemperedConstants.POST_FILTER_HIGH_PASS_ORDER)
        assertEquals(SPEC_HIGH_PASS_HZ, TemperedConstants.POST_FILTER_HIGH_PASS_HZ, 1e-12)
        assertEquals(SPEC_TOP_RATIO, TemperedConstants.POST_FILTER_PASS_TOP_RATIO, 1e-15)
        val rates = doc["quadrature"]!!.jsonObject["errors"]!!.jsonArray.map { it.jsonObject["fs"]!!.jsonPrimitive.int }
        assertEquals(17, rates.size)
        for (fs in rates) {
            for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
                val sections = SubOctaveSynthesiser.postFilter(corner, fs)
                val edge = corner * SPEC_TOP_RATIO
                fun closedForm(f: Double): Double {
                    val half = Math.tan(PI * f / fs)
                    val high = 1.0 / sqrt(1.0 + Math.pow(Math.tan(PI * SPEC_HIGH_PASS_HZ / fs) / half, 2.0 * SPEC_HIGH_PASS_ORDER))
                    val low = 1.0 / sqrt(1.0 + Math.pow(half / Math.tan(PI * edge / fs), 2.0 * SPEC_LOW_PASS_ORDER))
                    return high * low
                }
                for (f in doubleArrayOf(10.0, 20.0, SPEC_HIGH_PASS_HZ, 40.0, 0.5 * edge, 0.9 * edge, edge, 1.1 * edge, Math.pow(2.0, 1.0 / 3.0) * corner, 2.0 * edge, 3.0 * corner)) {
                    assertEquals("fs=$fs corner=$corner at $f Hz", closedForm(f), sections.responseAt(2.0 * PI * f / fs).magnitude(), 1e-7)
                }
                // Half power at the lower edge: the low-pass alone is 1/√2 there (the high-pass's gain at the edge divided out).
                val high = 1.0 / sqrt(1.0 + Math.pow(Math.tan(PI * SPEC_HIGH_PASS_HZ / fs) / Math.tan(PI * edge / fs), 2.0 * SPEC_HIGH_PASS_ORDER))
                assertEquals("fs=$fs corner=$corner: −3.01 dB at corner·2^(−1/6)", sqrt(0.5), sections.responseAt(2.0 * PI * edge / fs).magnitude() / high, 1e-6)
            }
        }
    }

    /**
     * `‖h‖₁` of a cascade by an independent impulse walk: [AssayCascade] driven by a unit impulse for 8 s (the bench's own walk
     * length; the slowest pole of any post-filter here, the 28 Hz high-pass, has decayed past 1e-100 by then, which the callers
     * assert from the last sample), the magnitudes summed. No part of the production gate or the modal bound is used.
     */
    private fun impulseL1(sections: List<AssayBiquadCoefficients>, fs: Int): Double {
        val cascade = AssayCascade(sections)
        val n = 8 * fs
        var sum = 0.0
        var last = 0.0
        for (i in 0 until n) {
            last = abs(cascade.process(if (i == 0) 1.0 else 0.0))
            sum += last
        }
        assertTrue("fs=$fs: the walk's last sample $last is spent", last < 1e-12)
        return sum
    }

    /** A hand-written copy of §5.4-3's rule (`out = s·√(A·(A + I)/2)`, `s` toggled where `I < 0` and `Q` changes sign), the model the divider's states are checked against. */
    private class DividerModel(var sign: Double = 1.0, var qNegative: Boolean = false) {
        fun process(i: Double, q: Double): Double {
            val a = hypot(i, q)
            val negative = q < 0.0
            if (i < 0.0 && negative != qNegative) sign = -sign
            qNegative = negative
            return sign * sqrt(a * (a + i) / 2.0)
        }
    }

    /**
     * Reset and copy carry BOTH halves of the divider's phase memory, the sign `s` and the previous `Q`'s sign: the four states
     * (±, Q negative or not) are built by hand, copied into a divider left in a different state, and probed through every
     * quadrant against the hand-written rule; a reset returns each to the from-rest state. A copy that forgot either half, or a
     * reset that left one, changes the first wrap's sign: an inverted sub-octave burst at a seek (the stage's shadow and `reset`
     * rely on this).
     */
    @Test
    fun `the divider's reset and copy carry its sign and its previous-Q memory in all four states`() {
        val probe = listOf(-1.0 to 0.5, -1.0 to -0.5, 1.0 to 0.2, -1.0 to -0.3, -1.0 to 0.4, 0.5 to -0.5, -1.0 to 0.1, -0.2 to -0.9, 0.3 to 0.0, -0.7 to 0.0)
        // (sign, previous Q negative), each reached through the rule from rest.
        val builders: List<Triple<String, (PhaseHalvingDivider) -> Unit, Pair<Double, Boolean>>> = listOf(
            Triple("+, Q non-negative", { _ -> }, 1.0 to false),
            Triple("+, Q negative", { d -> d.process(1.0, -0.5) }, 1.0 to true),
            Triple("-, Q negative", { d -> d.process(-1.0, -0.5) }, -1.0 to true),
            Triple("-, Q non-negative", { d -> d.process(-1.0, -0.5); d.process(1.0, 0.5) }, -1.0 to false),
        )
        for ((name, build, state) in builders) {
            val source = PhaseHalvingDivider().also(build)
            val twin = PhaseHalvingDivider().also(build)
            val reference = DividerModel(state.first, state.second)
            // A destination left in a different state (the opposite sign when the source is positive), so a copy that did nothing would show.
            val destination = PhaseHalvingDivider().also { if (state.first > 0.0) it.process(-1.0, -0.5) }
            destination.copyStateFrom(source)
            for ((n, p) in probe.withIndex()) {
                val expected = reference.process(p.first, p.second)
                assertEquals("$name, probe $n: the hand-built state behaves as the rule says", expected, twin.process(p.first, p.second), 0.0)
                assertEquals("$name, probe $n: the copy continues as its source", expected, destination.process(p.first, p.second), 0.0)
                assertEquals("$name, probe $n: A of the copy", hypot(p.first, p.second), destination.envelope, 1e-15)
            }
            source.reset()
            assertEquals("$name: reset clears A", 0.0, source.envelope, 0.0)
            val fresh = PhaseHalvingDivider()
            for ((n, p) in probe.withIndex()) assertEquals("$name, probe $n after a reset is the from-rest sequence", fresh.process(p.first, p.second), source.process(p.first, p.second), 0.0)
        }
    }

    /**
     * An all-pass branch is what §5.4-3 says it is, checked without the code's own coefficients: the biquad's output on white noise
     * equals two first-order sections `y[n] = a·x[n] + x[n−1] − a·y[n−1]`, `a = (tan(π·f_b/fs) − 1)/(tan(π·f_b/fs) + 1)`, run in
     * series from the break frequencies, and each section's phase at its break is −90° (the quarter-turn the pair is minimax-designed on).
     */
    @Test
    fun `an all-pass branch equals its two first-order bilinear sections in series and each turns a quarter at its break`() {
        val rng = Random(5)
        for (fs in intArrayOf(8_000, 44_100, 48_000, 192_000, 768_000)) {
            for (breaks in listOf(TemperedConstants.ALL_PASS_I_HZ, TemperedConstants.ALL_PASS_Q_HZ)) {
                val a = DoubleArray(2) { k -> val t = Math.tan(PI * breaks[k] / fs); (t - 1.0) / (t + 1.0) }
                val x1 = DoubleArray(2)
                val y1 = DoubleArray(2)
                val biquad = AssayCascade(listOf(SubOctaveSynthesiser.allPassBiquad(breaks, fs)))
                var worst = 0.0
                for (n in 0 until 20_000) {
                    val x = rng.nextGaussian()
                    var v = x
                    for (k in 0..1) {
                        val y = a[k] * v + x1[k] - a[k] * y1[k]
                        x1[k] = v
                        y1[k] = y
                        v = y
                    }
                    worst = max(worst, abs(biquad.process(x) - v))
                }
                assertTrue("fs=$fs: the folded biquad matches the two sections in series: worst $worst", worst < 1e-9)
                for (k in 0..1) {
                    val section = listOf(AssayBiquadCoefficients(b0 = a[k], b1 = 1.0, b2 = 0.0, a1 = a[k], a2 = 0.0))
                    val h = section.responseAt(2.0 * PI * breaks[k] / fs)
                    assertEquals("unit gain", 1.0, h.magnitude(), 1e-9)
                    assertEquals("fs=$fs break ${breaks[k]}: −90° at the break", -90.0, Math.toDegrees(atan2(h.im, h.re)), 1e-6)
                }
            }
        }
    }

    /** Butterworth's high-pass against its closed form: `|H|² = 1/(1 + (tan(π·fc/fs)/tan(ω/2))^{2N})`, unity at Nyquist. */
    @Test
    fun `the Butterworth high-pass has the closed-form response at every family rate`() {
        for (fs in intArrayOf(8_000, 44_100, 192_000, 768_000)) {
            for (order in intArrayOf(1, 2, 3)) {
                val sections = ButterworthDesign.highPass(order, TemperedConstants.POST_FILTER_HIGH_PASS_HZ, fs)
                for (f in doubleArrayOf(5.0, 20.0, TemperedConstants.POST_FILTER_HIGH_PASS_HZ, 90.0, 400.0, 0.3 * fs)) {
                    val w = 2.0 * PI * f / fs
                    val ratio = Math.tan(PI * TemperedConstants.POST_FILTER_HIGH_PASS_HZ / fs) / Math.tan(w / 2.0)
                    val expected = 1.0 / sqrt(1.0 + Math.pow(ratio, 2.0 * order))
                    assertEquals("order $order at $fs, $f Hz", expected, sections.responseAt(w).magnitude(), 1e-7)
                }
                assertEquals("unity at Nyquist", 1.0, sections.responseAt(PI).magnitude(), 1e-9)
            }
        }
    }

    /**
     * The divider's gate (G3b "Gate the divider briefly", G3d for two fronts): [SubOctaveSynthesiser.gateFrames] is the first
     * `g` at which BOTH composite fronts' impulse-response ℓ1 tails `R_X(g) = Σ_{k>g}|h_X(k)|` fall to
     * [TemperedConstants.DIVIDER_GATE_TAIL_L1], pinned here against an independent 8 s impulse walk at every family rate
     * and corner: `R_X(g) ≤ 1e-3` for X = I and Q, and the production `g` sits within 0.1 % of the walk's own first crossing
     * (its norm carries the modal remainder of the walk it stopped, never under-read). The gate is rate-free in seconds.
     */
    @Test
    fun `the divider's gate is the first frame at which both fronts' l1 tails fall to the pinned residue, at every family rate`() {
        val report = StringBuilder()
        for (fs in intArrayOf(8_000, 44_100, 48_000, 96_000, 192_000, 384_000, 768_000)) {
            for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
                val unit = SubOctaveSynthesiser(corner, fs)
                val g = SubOctaveSynthesiser.gateFrames(unit, TemperedConstants.DIVIDER_GATE_TAIL_L1)
                var firstCrossing = 0
                var l1Worst = 0.0
                for (branch in listOf(unit.branchISections, unit.branchQSections)) {
                    val cascade = AssayCascade(unit.sourceSections + branch)
                    val n = 8 * fs
                    val mags = DoubleArray(n) { i -> abs(cascade.process(if (i == 0) 1.0 else 0.0)) }
                    l1Worst = max(l1Worst, mags.sum())
                    // R(k) = Σ_{j>k} |h(j)|, walked from the end.
                    var suffix = 0.0
                    var first = n
                    for (k in n - 1 downTo 0) {
                        if (suffix <= TemperedConstants.DIVIDER_GATE_TAIL_L1) first = k
                        suffix += mags[k]
                    }
                    firstCrossing = max(firstCrossing, first)
                    var rAtGate = 0.0
                    for (k in g + 1 until n) rAtGate += mags[k]
                    assertTrue("fs=$fs corner=$corner: R(gate) = $rAtGate ≤ 1e-3", rAtGate <= TemperedConstants.DIVIDER_GATE_TAIL_L1)
                    assertTrue("fs=$fs corner=$corner: the tail is spent within the 8 s walk", mags[n - 1] < 1e-12)
                }
                assertTrue("fs=$fs corner=$corner: the gate $g is not before the walk's first crossing $firstCrossing", g >= firstCrossing)
                assertTrue("fs=$fs corner=$corner: the gate $g sits within 0.1 % of the walk's first crossing $firstCrossing", g - firstCrossing <= max(2, firstCrossing / 1000))
                if (fs == 44_100 || fs == 48_000 || fs == 96_000 || fs == 768_000) {
                    report.append(" fs=$fs corner=${corner.toInt()}: $g frames (${"%.1f".format(1000.0 * g / fs)} ms, worst ‖h_front‖₁ ${"%.4f".format(l1Worst)});")
                }
            }
        }
        println("SubOctaveSynthesiserTest divider gate:$report")
    }

    private companion object {
        const val OUT_TOL = 1e-7

        /** §5.4-3's figures, written out here so the production constants are checked against the spec, not against themselves. */
        const val SPEC_FLOOR_HZ = 40.0
        val SPEC_TOP_RATIO: Double = Math.pow(2.0, -1.0 / 6.0)
        const val SPEC_LOW_PASS_ORDER = 8
        const val SPEC_HIGH_PASS_ORDER = 2
        val SPEC_HIGH_PASS_HZ: Double = 40.0 * Math.pow(2.0, -0.5)
    }
}
