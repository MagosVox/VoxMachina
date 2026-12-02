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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The Rite of the Tempered Foundation's G1 golden vectors (execution doc §5.1, §5.2): the production scan
 * ([LoudnessAccumulator] with `measureLowBand`, through [LowBandScanSeries]) reproduces, on closed-form synthetic
 * signals, the scalars an independent whole-array scipy reference of Gate 0's definitions computes
 * (`tools/tempered_bench/g1_golden.py`, fixture `tempered/g1_golden_vectors.json`).
 *
 * TA1 (what is tested): `B_t`, `f_corner`, `P_low`, `P_A` (G3d; it replaced `P_band`), the shelf's four ratios (`c`, `d`, `c_K`, `d_K`, G2a) and
 * G3a's tier inputs (the empty-band levels `E_b`, the synthesis band energies `S_b` through the track's own corner's
 * chain at σ = 1, and `P_shape`; fixture `tempered/g3a_golden_vectors.json` "scan", from `g3a_golden.py`) and G3b's
 * net-level inputs (the 100/125 Hz reference re `K0`, and the shaping's three K products `xs`, `ls`, `ss` at k = 1;
 * fixture `tempered/g3b_golden_vectors.json` "scan", from `g3b_golden.py`) over nine signals spanning 44.1 to 705.6 kHz (the
 * production DSD decimator's output rate for DSD128 and above; the decimator itself is native and is witnessed on
 * device), mono and stereo, every admissible `f_corner` (50, 63, 80, 100), an inadmissible one (31.5), the relative
 * gate dropping blocks (`deep_gated`), and the absolute gate emptying (`faint`, the sentinel). The loudness figure and the true
 * peak are checked too, so the low band rides the pass without disturbing it.
 * TA2 (why it matters): the stage's bound and its tiers are computed from these figures; a scalar that drifts
 * from Gate 0's definition moves every downstream number.
 * TA3 (tolerance): 1e-4 dB; the ratios to 1e-5; `S_b` to 1e-3 dB (the Butterworth band-pass, all-pass pair and post-filter are the same
 * transfer functions as the bench's in a different section form, and the divider's sign toggle falls where its output passes through zero
 * (`cos(φ/2)` at the wrap), so a toggle landing a sample apart on a rounding tie moves the band energy by far less than that). Both sides compute the same transfer functions in double precision; they differ only by
 * the section form (Direct Form I against scipy's transposed form II) and by float32 rounding of the signal.
 *
 * The JVM cost of the pass with the low band (now with the synthesis pass and the follower) is printed by
 * `the scan's cost on the JVM` as frames per second at 44.1 and 192 kHz on a 10 s stereo signal; nothing is asserted
 * on time (§5.4-0: "its cost is benched on the JVM at G3a and reported").
 */
class LowBandScanSeriesTest {

    private val vectors = run {
        val text = requireNotNull(javaClass.classLoader?.getResource("tempered/g1_golden_vectors.json")) {
            "fixture tempered/g1_golden_vectors.json missing"
        }.readText()
        Json.parseToJsonElement(text).jsonObject["vectors"]!!.jsonArray.map { it.jsonObject }
    }

    /** G3a's tier inputs per signal name (`g3a_golden.py`, "scan"). */
    private val tierInputs: Map<String, JsonObject> = run {
        val text = requireNotNull(javaClass.classLoader?.getResource("tempered/g3a_golden_vectors.json")) {
            "fixture tempered/g3a_golden_vectors.json missing"
        }.readText()
        Json.parseToJsonElement(text).jsonObject["scan"]!!.jsonArray.map { it.jsonObject }.associateBy { it["name"]!!.jsonPrimitive.content }
    }

    /** G3b's net-level inputs per signal name (`g3b_golden.py`, "scan"). */
    private val netLevelInputs: Map<String, JsonObject> = run {
        val text = requireNotNull(javaClass.classLoader?.getResource("tempered/g3b_golden_vectors.json")) {
            "fixture tempered/g3b_golden_vectors.json missing"
        }.readText()
        Json.parseToJsonElement(text).jsonObject["scan"]!!.jsonArray.map { it.jsonObject }.associateBy { it["name"]!!.jsonPrimitive.content }
    }

    private fun synthesize(v: JsonObject): Pair<FloatArray, Int> {
        val fs = v["fs"]!!.jsonPrimitive.int
        val ch = v["channels"]!!.jsonPrimitive.int
        val n = (v["seconds"]!!.jsonPrimitive.double * fs).roundToInt()
        val tones = v["tones"]!!.jsonArray.map { t -> t.jsonArray.let { it[0].jsonPrimitive.double to it[1].jsonPrimitive.double } }
        val envelope = v["envelope"]!!.jsonPrimitive.content
        val quietFrom = (0.6 * n).toInt()
        val out = FloatArray(n * ch)
        for (i in 0 until n) {
            val env = when (envelope) {
                "steady" -> 1.0
                "loud_then_quiet" -> if (i < quietFrom) 1.0 else 0.01
                "faint" -> 1e-5
                else -> error(envelope)
            }
            for (c in 0 until ch) {
                var acc = 0.0
                for ((k, tone) in tones.withIndex()) {
                    acc += tone.second * sin(2.0 * PI * tone.first * i.toDouble() / fs + 0.37 * k * (c + 1))
                }
                out[i * ch + c] = (env * acc).toFloat()
            }
        }
        return out to ch
    }

    /** One pass per vector, shared by the tests of this instance (the synthesis pass makes each about a second). */
    private val measured = HashMap<String, LoudnessAccumulator.Result>()

    private fun measure(v: JsonObject): LoudnessAccumulator.Result =
        measured.getOrPut(v["name"]!!.jsonPrimitive.content) { measureOnce(v) }

    private fun measureOnce(v: JsonObject): LoudnessAccumulator.Result {
        val fs = v["fs"]!!.jsonPrimitive.int
        val (x, ch) = synthesize(v)
        val acc = LoudnessAccumulator(channelCount = ch, sampleRateHz = fs, measureLowBand = true)
        val frames = x.size / ch
        val chunk = 4096
        var f = 0
        while (f < frames) {
            val k = minOf(chunk, frames - f)
            acc.accumulate(x.copyOfRange(f * ch, (f + k) * ch), k)
            f += k
        }
        return acc.finish()
    }

    private fun JsonObject.doubleOrNull(key: String): Double? =
        this[key].let { if (it == null || it is JsonNull) null else it.jsonPrimitive.double }

    @Test
    fun `the scan reproduces the golden scalars on every vector`() {
        for (v in vectors) {
            val name = v["name"]!!.jsonPrimitive.content
            val r = measure(v)
            val low = r.lowBand ?: error("$name: the low band must be measured")
            assertEquals("$name LUFS", v["integrated_lufs"]!!.jsonPrimitive.double, r.integratedLoudnessLufs!!, TOL)
            assertEquals("$name true peak", v["true_peak_dbtp"]!!.jsonPrimitive.double, r.truePeakDbtp!!, TOL)
            assertEquals("$name P_low", v["low_peak_dbtp"]!!.jsonPrimitive.double, low.lowPeakDbtp, TOL)
            assertNullableEquals("$name B_t", v.doubleOrNull("low_band_level_db"), low.lowBandLevelDb)
            assertEquals("$name f_corner", v.doubleOrNull("corner_hz"), low.cornerHz)
            assertNullableEquals("$name P_A", v.doubleOrNull("source_envelope_peak_dbtp"), low.sourceEnvelopePeakDbtp)
            assertNullableEquals("$name c", v.doubleOrNull("shelf_low_cross"), low.shelfLowCross, RATIO_TOL)
            assertNullableEquals("$name d", v.doubleOrNull("shelf_low_power"), low.shelfLowPower, RATIO_TOL)
            assertNullableEquals("$name c_K", v.doubleOrNull("shelf_loudness_cross"), low.shelfLoudnessCross, RATIO_TOL)
            assertNullableEquals("$name d_K", v.doubleOrNull("shelf_loudness_power"), low.shelfLoudnessPower, RATIO_TOL)
        }
    }

    @Test
    fun `the scan reproduces the G3a tier inputs on every vector`() {
        val bands = listOf("40", "50", "63", "80")
        for (v in vectors) {
            val name = v["name"]!!.jsonPrimitive.content
            val g = tierInputs[name] ?: error("$name: no G3a tier inputs in the fixture")
            val low = measure(v).lowBand ?: error("$name: the low band must be measured")
            val empty = g["empty_band_db"]!!.jsonObject
            val synth = g["synth_band_db"]!!.jsonObject
            val mineEmpty = low.emptyBandsDb()
            val mineSynth = low.synthBandsDb()
            for ((i, b) in bands.withIndex()) {
                assertNullableEquals("$name E_$b", empty.doubleOrNull(b), mineEmpty[i])
                assertNullableEquals("$name S_$b", synth.doubleOrNull(b), mineSynth[i], SYNTH_TOL)
            }
            assertEquals("$name P_shape", g["shaping_peak_dbtp"]!!.jsonPrimitive.double, low.shapingPeakDbtp, TOL)
        }
    }

    @Test
    fun `the scan reproduces the G3b net-level inputs on every vector`() {
        for (v in vectors) {
            val name = v["name"]!!.jsonPrimitive.content
            val g = netLevelInputs[name] ?: error("$name: no G3b net-level inputs in the fixture")
            val low = measure(v).lowBand ?: error("$name: the low band must be measured")
            assertNullableEquals("$name reference re K0", g.doubleOrNull("band_reference_db"), low.bandReferenceDb)
            assertNullableEquals("$name xs", g.doubleOrNull("shaping_loudness_cross"), low.shapingLoudnessCross, RATIO_TOL)
            assertNullableEquals("$name ls", g.doubleOrNull("shaping_shelf_loudness_cross"), low.shapingShelfLoudnessCross, RATIO_TOL)
            assertNullableEquals("$name ss", g.doubleOrNull("shaping_loudness_power"), low.shapingLoudnessPower, RATIO_TOL)
        }
    }

    @Test
    fun `every admissible corner keeps exactly the synthesis bands below it and none above`() {
        for (v in vectors) {
            val low = measure(v).lowBand!!
            val corner = low.cornerHz
            val synth = low.synthBandsDb()
            for ((i, band) in listOf(40.0, 50.0, 63.0, 80.0).withIndex()) {
                val expected = corner != null && corner > 40.0 && band < corner
                if (!expected) assertNull("${v["name"]!!.jsonPrimitive.content}: S_$band must be absent", synth[i])
                else assertTrue("${v["name"]!!.jsonPrimitive.content}: S_$band must be measured", synth[i] != null)
            }
        }
    }

    /**
     * The scan's cost on the JVM (§5.4-0): a 10 s stereo signal at 44.1 and 192 kHz through the accumulator with the
     * low band (the synthesis pass through all four admissible chains, the follower, the shelf views) and without.
     * Printed as frames per second and as a ratio; nothing asserted on time.
     */
    @Test
    fun `the scan's cost on the JVM`() {
        for (fs in intArrayOf(44_100, 192_000)) {
            val frames = 10 * fs
            val x = FloatArray(frames * 2) { i ->
                val n = i / 2
                val t = n.toDouble() / fs
                (0.3 * sin(2.0 * PI * 55.0 * t) + 0.2 * sin(2.0 * PI * 110.0 * t + 0.3 * (i % 2)) + 0.2 * sin(2.0 * PI * 1000.0 * t) + 0.05 * sin(2.0 * PI * 9000.0 * t)).toFloat()
            }
            // Warm the JIT once on each path before timing.
            for (warm in 0..1) {
                for (lowBand in booleanArrayOf(false, true)) {
                    val acc = LoudnessAccumulator(channelCount = 2, sampleRateHz = fs, measureLowBand = lowBand)
                    val t0 = System.nanoTime()
                    var f = 0
                    while (f < frames) {
                        val k = minOf(8192, frames - f)
                        acc.accumulate(x.copyOfRange(f * 2, (f + k) * 2), k)
                        f += k
                    }
                    acc.finish()
                    val seconds = (System.nanoTime() - t0) / 1e9
                    if (warm == 1) {
                        println("LowBandScanSeriesTest cost: fs=$fs lowBand=$lowBand ${"%.0f".format(frames / seconds)} frames/s (${"%.1f".format(seconds * 1000)} ms for 10 s stereo, ${"%.0f".format(1000 * seconds / 10 * 60)} ms per minute of audio)")
                    }
                }
            }
        }
    }

    @Test
    fun `the vectors cover every admissible corner, an inadmissible one and the empty gate`() {
        val corners = vectors.map { it.doubleOrNull("corner_hz") }.toSet()
        for (c in listOf(50.0, 63.0, 80.0, 100.0, 31.5, null)) {
            assert(c in corners) { "fixture lacks f_corner = $c" }
        }
    }

    @Test
    fun `without measureLowBand the accumulator reports no low band and the same loudness`() {
        val v = vectors.first { it["name"]!!.jsonPrimitive.content == "deep_gated" }
        val (x, ch) = synthesize(v)
        val fs = v["fs"]!!.jsonPrimitive.int
        val plain = LoudnessAccumulator(channelCount = ch, sampleRateHz = fs)
        plain.accumulate(x, x.size / ch)
        val r = plain.finish()
        assertNull(r.lowBand)
        assertEquals(v["integrated_lufs"]!!.jsonPrimitive.double, r.integratedLoudnessLufs!!, TOL)
    }

    @Test
    fun `cornerOf walks down from 80 Hz and stops at the first band short of the reference`() {
        // reference = power mean of 100 and 125 Hz = 0 dB here; X = 8 dB.
        val flat = DoubleArray(9) { 0.0 }
        assertEquals(20.0, LowBandScanSeries.cornerOf(flat), 0.0)
        val shortAt63 = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, -8.01, -7.99, 0.0, 0.0)
        assertEquals(80.0, LowBandScanSeries.cornerOf(shortAt63), 0.0)
        val shortAt80 = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, -9.0, 0.0, 0.0)
        assertEquals(100.0, LowBandScanSeries.cornerOf(shortAt80), 0.0)
        val noLevelAt40 = doubleArrayOf(0.0, 0.0, 0.0, Double.NaN, 0.0, 0.0, 0.0, 0.0, 0.0)
        assertEquals(50.0, LowBandScanSeries.cornerOf(noLevelAt40), 0.0)
        val noReference = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, Double.NaN, 0.0)
        assertEquals(100.0, LowBandScanSeries.cornerOf(noReference), 0.0)
    }

    private fun assertNullableEquals(message: String, expected: Double?, actual: Double?, tol: Double = TOL) {
        if (expected == null) assertNull(message, actual) else assertEquals(message, expected, actual!!, tol)
    }

    private companion object {
        const val TOL = 1e-4
        /** The shelf's ratios are linear and at most about 1: 1e-5 is finer than [TOL]'s 1e-4 dB (2.3e-5 relative). */
        const val RATIO_TOL = 1e-5
        /** `S_b`: the section form differs from the bench's (DF-I against transposed DF-II), and a divider toggle can land a sample apart at a rounding tie, where the output is near zero. */
        const val SYNTH_TOL = 1e-3
    }
}
