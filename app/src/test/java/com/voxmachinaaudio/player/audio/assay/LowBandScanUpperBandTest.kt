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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * The Basshead's Coda G1's five upper-band scan figures (`upperPeakDbtp`, `upperLoudnessCross`, `upperShelfLoudnessCross`,
 * `upperShapingLoudnessCross`, `upperLoudnessPower`; campaign doc §13, §14) through [LoudnessAccumulator] /
 * [LowBandScanSeries]. `upperPeakDbtp` is, since the Concillium cure wave ("Drop the meter, keep a cheap marker"), the plain SAMPLE peak of `HP1(x)`: a marker that the upper band was measured, not a true peak and not a bound. The fixture `tempered/coda_g1_golden_vectors.json` is made by an independent whole-array scipy
 * reference (`tools/tempered_bench/coda_g1_golden.py`, run as
 * `python -I -X utf8 tools/tempered_bench/coda_g1_golden.py app/src/test/resources/tempered/coda_g1_golden_vectors.json`).
 *
 * TA1 (what is tested): (a) the five figures against the fixture on six signals at 44.1, 48 and 96 kHz (energy between 120 Hz
 * and 3 kHz, energy above 3 kHz, a tone at the corner, a mono signal between the two corners, a gated one, the empty gate);
 * (b) the pre-existing scalars of the same signals against the same reference, so the new series perturbs none of them
 * (the existing `LowBandScanSeriesTest` holds the original nine signals to the original fixtures, unchanged);
 * (c) closed-form pins that need no fixture: the design `|HP1| <= 1` with unity at Nyquist, `HP1 + LP1 = identity`, Cauchy-Schwarz
 * on the products, the pure-tone analytic values, and the sign of `upperShelfLoudnessCross` between the corners;
 * (d) a scan rate whose Nyquist is at or below 3 kHz writes all five NULL and does not throw, the other figures unchanged;
 * (e) `SERIES == 31` and the frame-energy width.
 * TA2 (why it matters): G2 sizes the upper-band compensation from the four K products (the peak marks only that the band was measured); a wrong product, a perturbed old scalar
 * or a throw on a low-rate file would change what every lifted track plays, or stop a library scan.
 * TA3 (tolerance and law): peak 1e-4 dB and ratios 1e-5, the origin and values of `LowBandScanSeriesTest` (both sides compute
 * the same bilinear transfer functions in double precision and differ only by the section form and float32 rounding of the
 * signal); the analytic pins 1e-5 on ratios (observed 1e-6, block-edge transients) and 0.05 dB on the tone's peak (observed
 * 0.01 dB: start-up transient and the samples missing the tone's crest: a sample peak, no interpolation); Cauchy-Schwarz to 1e-9 relative (exact for an inner product);
 * arch.DSP.1(d) (the stage's modelled loudness is exact in the stored figures).
 */
class LowBandScanUpperBandTest {

    private companion object {
        const val TOL = 1e-4
        const val RATIO_TOL = 1e-5
        const val CORNER = 3000.0

        private fun load(): JsonObject {
            val text = requireNotNull(LowBandScanUpperBandTest::class.java.classLoader?.getResource("tempered/coda_g1_golden_vectors.json")) {
                "fixture tempered/coda_g1_golden_vectors.json missing"
            }.readText()
            return Json.parseToJsonElement(text).jsonObject
        }

        val doc: JsonObject by lazy { load() }
        val vectors: List<JsonObject> by lazy { doc["vectors"]!!.jsonArray.map { it.jsonObject } }
        val nyquistVectors: List<JsonObject> by lazy { doc["nyquist"]!!.jsonArray.map { it.jsonObject } }

        /** One pass per signal for the whole class (each is about a second with the synthesis pass). */
        val measured = HashMap<String, LoudnessAccumulator.Result>()

        fun synthesize(v: JsonObject): Pair<FloatArray, Int> {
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
                    for ((k, tone) in tones.withIndex()) acc += tone.second * sin(2.0 * PI * tone.first * i.toDouble() / fs + 0.37 * k * (c + 1))
                    out[i * ch + c] = (env * acc).toFloat()
                }
            }
            return out to ch
        }

        fun scan(x: FloatArray, ch: Int, fs: Int): LoudnessAccumulator.Result {
            val acc = LoudnessAccumulator(channelCount = ch, sampleRateHz = fs, measureLowBand = true)
            val frames = x.size / ch
            var f = 0
            while (f < frames) {
                val k = minOf(4096, frames - f)
                acc.accumulate(x.copyOfRange(f * ch, (f + k) * ch), k)
                f += k
            }
            return acc.finish()
        }

        fun measure(v: JsonObject): LoudnessAccumulator.Result = synchronized(measured) {
            measured.getOrPut(v["name"]!!.jsonPrimitive.content) {
                val (x, ch) = synthesize(v)
                scan(x, ch, v["fs"]!!.jsonPrimitive.int)
            }
        }

        fun JsonObject.dbl(key: String): Double? = this[key].let { if (it == null || it is JsonNull) null else it.jsonPrimitive.double }

        fun nullableEquals(message: String, expected: Double?, actual: Double?, tol: Double) {
            if (expected == null) assertNull(message, actual) else assertEquals(message, expected, actual ?: Double.NaN, tol)
        }

        fun db20(v: Double) = 20.0 * log10(v)

        /** The analytic digital first-order high-pass response at [f] for a corner [fc]: bilinear, so the analog form at tan-warped frequency. */
        fun hpResponse(f: Double, fc: Double, fs: Int): Pair<Double, Double> {
            val o = tan(PI * f / fs) / tan(PI * fc / fs)
            // jo / (1 + jo) = (o^2 + j o) / (1 + o^2)
            return (o * o) / (1 + o * o) to o / (1 + o * o)
        }
    }

    @Test
    fun `the scan reproduces the golden upper-band figures on every vector`() {
        for (v in vectors) {
            val name = v["name"]!!.jsonPrimitive.content
            val low = measure(v).lowBand ?: error("$name: the low band must be measured")
            nullableEquals("$name P_high", v.dbl("upper_peak_dbtp"), low.upperPeakDbtp, TOL)
            nullableEquals("$name xh", v.dbl("upper_loudness_cross"), low.upperLoudnessCross, RATIO_TOL)
            nullableEquals("$name lh", v.dbl("upper_shelf_loudness_cross"), low.upperShelfLoudnessCross, RATIO_TOL)
            nullableEquals("$name sh", v.dbl("upper_shaping_loudness_cross"), low.upperShapingLoudnessCross, RATIO_TOL)
            nullableEquals("$name hh", v.dbl("upper_loudness_power"), low.upperLoudnessPower, RATIO_TOL)
        }
    }

    @Test
    fun `the pre-existing scalars of the same signals still match the independent reference`() {
        for (v in vectors) {
            val name = v["name"]!!.jsonPrimitive.content
            val r = measure(v)
            val low = r.lowBand!!
            val b = v["base"]!!.jsonObject
            nullableEquals("$name LUFS", b.dbl("integrated_lufs"), r.integratedLoudnessLufs, TOL)
            nullableEquals("$name true peak", b.dbl("true_peak_dbtp"), r.truePeakDbtp, TOL)
            assertEquals("$name P_low", b.dbl("low_peak_dbtp")!!, low.lowPeakDbtp, TOL)
            nullableEquals("$name B_t", b.dbl("low_band_level_db"), low.lowBandLevelDb, TOL)
            nullableEquals("$name f_corner", b.dbl("corner_hz"), low.cornerHz, 0.0)
            nullableEquals("$name P_A", b.dbl("source_envelope_peak_dbtp"), low.sourceEnvelopePeakDbtp, TOL)
            nullableEquals("$name c", b.dbl("shelf_low_cross"), low.shelfLowCross, RATIO_TOL)
            nullableEquals("$name d", b.dbl("shelf_low_power"), low.shelfLowPower, RATIO_TOL)
            nullableEquals("$name c_K", b.dbl("shelf_loudness_cross"), low.shelfLoudnessCross, RATIO_TOL)
            nullableEquals("$name d_K", b.dbl("shelf_loudness_power"), low.shelfLoudnessPower, RATIO_TOL)
        }
    }

    @Test
    fun `a scan rate with Nyquist at or below 3 kHz writes the five figures NULL, throws nothing and leaves the rest unchanged`() {
        for (v in nyquistVectors) {
            val name = v["name"]!!.jsonPrimitive.content
            val fs = v["fs"]!!.jsonPrimitive.int
            assertTrue("$name: Nyquist is at or below the corner", fs / 2.0 <= CORNER)
            assertTrue(!LowBandScanSeries.upperBandMeasurable(fs))
            val r = measure(v)
            val low = r.lowBand ?: error("$name: the low band must still be measured")
            assertNull("$name P_high", low.upperPeakDbtp)
            assertNull("$name xh", low.upperLoudnessCross)
            assertNull("$name lh", low.upperShelfLoudnessCross)
            assertNull("$name sh", low.upperShapingLoudnessCross)
            assertNull("$name hh", low.upperLoudnessPower)
            val b = v["base"]!!.jsonObject
            nullableEquals("$name LUFS", b.dbl("integrated_lufs"), r.integratedLoudnessLufs, TOL)
            assertEquals("$name P_low", b.dbl("low_peak_dbtp")!!, low.lowPeakDbtp, TOL)
            nullableEquals("$name B_t", b.dbl("low_band_level_db"), low.lowBandLevelDb, TOL)
            nullableEquals("$name c_K", b.dbl("shelf_loudness_cross"), low.shelfLoudnessCross, RATIO_TOL)
            nullableEquals("$name d_K", b.dbl("shelf_loudness_power"), low.shelfLoudnessPower, RATIO_TOL)
            assertEquals(fs, low.scanSampleRateHz)
        }
        assertTrue(LowBandScanSeries.upperBandMeasurable(6_001))
        assertTrue(!LowBandScanSeries.upperBandMeasurable(6_000))
    }

    /**
     * The first-order high-pass of the design the scan uses never exceeds unity gain (`|HP1| <= 1` at every frequency, exactly 1
     * at Nyquist: the bilinear one-pole numerator is normalised to unity there and its modulus `Omega/sqrt(1 + Omega^2)` is
     * monotone), so `upperLoudnessPower <= 1` follows for any stationary content; and `HP1 + LP1 = identity` at the same corner
     * (numerators `(1 + a1)/2 (1 + z^-1) + (1 - a1)/2 (1 - z^-1) = 1 + a1 z^-1`, the shared denominator).
     */
    @Test
    fun `the design never exceeds unity gain and HP1 plus LP1 is the identity`() {
        for (fs in intArrayOf(8_000, 44_100, 48_000, 96_000, 192_000, 705_600)) {
            val hp = ButterworthDesign.highPass(1, CORNER, fs)
            var peak = 0.0
            var f = 10.0
            while (f < fs / 2.0) {
                val h = responseMagnitude(hp, f, fs)
                assertTrue("fs=$fs f=$f |HP1|=$h", h <= 1.0 + 1e-12)
                if (h > peak) peak = h
                f *= 1.07
            }
            assertEquals("unity at Nyquist (fs=$fs)", 1.0, responseMagnitude(hp, fs / 2.0 * 0.999999, fs), 1e-6)
            assertTrue(peak <= 1.0 + 1e-12)
            for (corner in doubleArrayOf(CORNER, 120.0)) {
                val a = AssayCascade(ButterworthDesign.highPass(1, corner, fs))
                val b = AssayCascade(ButterworthDesign.lowPass(1, corner, fs))
                var seed = 12345L
                for (n in 0 until 4_000) {
                    seed = seed * 6364136223846793005L + 1442695040888963407L
                    val x = if (n == 0) 1.0 else ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) * 2.0 - 1.0
                    assertEquals("identity at n=$n fs=$fs corner=$corner", x, a.process(x) + b.process(x), 1e-12)
                }
            }
        }
    }

    private fun responseMagnitude(sections: List<AssayBiquadCoefficients>, f: Double, fs: Int): Double {
        val w = 2.0 * PI * f / fs
        val zr = kotlin.math.cos(w)
        val zi = -sin(w)
        val z2r = kotlin.math.cos(2 * w)
        val z2i = -sin(2 * w)
        var mag = 1.0
        for (s in sections) {
            val nr = s.b0 + s.b1 * zr + s.b2 * z2r
            val ni = s.b1 * zi + s.b2 * z2i
            val dr = 1.0 + s.a1 * zr + s.a2 * z2r
            val di = s.a1 * zi + s.a2 * z2i
            mag *= kotlin.math.sqrt((nr * nr + ni * ni) / (dr * dr + di * di))
        }
        return mag
    }

    /**
     * Cauchy-Schwarz on the stored products: each is an inner product over the same gated samples, normalised by `K0`
     * (`<Kx, Kx>/K0 = 1`), so `xh^2 <= hh`, `lh^2 <= hh * d_K` and `sh^2 <= hh * ss`; and `hh <= 1` up to block-edge transients
     * (the gain bound above; 1e-3 allowance, observed margin on the vectors above 0.29).
     */
    @Test
    fun `the products obey Cauchy-Schwarz and the power stays under one`() {
        for (v in vectors) {
            val name = v["name"]!!.jsonPrimitive.content
            val low = measure(v).lowBand!!
            val hh = low.upperLoudnessPower ?: continue
            val xh = low.upperLoudnessCross!!
            val lh = low.upperShelfLoudnessCross!!
            val sh = low.upperShapingLoudnessCross!!
            assertTrue("$name xh^2 <= hh", xh * xh <= hh * (1 + 1e-9) + 1e-15)
            assertTrue("$name lh^2 <= hh*d_K", lh * lh <= hh * low.shelfLoudnessPower!! * (1 + 1e-9) + 1e-15)
            assertTrue("$name sh^2 <= hh*ss", sh * sh <= hh * low.shapingLoudnessPower!! * (1 + 1e-9) + 1e-15)
            assertTrue("$name hh=$hh <= 1", hh <= 1.0 + 1e-3)
            assertTrue("$name hh >= 0", hh >= 0.0)
        }
    }

    /**
     * A steady mono sine through the scan has closed-form figures: with `Omega = tan(pi f/fs)/tan(pi fc/fs)`,
     * `HP1 = j Omega/(1 + j Omega)`, so `xh = Re(HP1) = Omega^2/(1 + Omega^2)` and `hh = |HP1|^2` = the same number (a first-order
     * high-pass has `Re H = |H|^2`), `lh = Re(conj(LP1) HP1)` with `LP1 = 1/(1 + j Omega_l)` (negative between the corners), and
     * `P_high` = `0.3 |HP1|`. The tone at 20 kHz / 48 kHz pins the near-unity end: `hh < 1`.
     */
    @Test
    fun `a steady sine has the analytic figures`() {
        data class Case(val f: Double, val fs: Int)
        for (c in listOf(Case(600.0, 48_000), Case(1000.0, 44_100), Case(2500.0, 96_000), Case(20_000.0, 48_000))) {
            val n = 4 * c.fs
            val x = FloatArray(n) { (0.3 * sin(2.0 * PI * c.f * it / c.fs)).toFloat() }
            val low = scan(x, 1, c.fs).lowBand!!
            val (re, im) = hpResponse(c.f, CORNER, c.fs)
            val hh = re * re + im * im
            val tag = "f=${c.f} fs=${c.fs}"
            assertEquals("$tag xh = Re(HP1)", re, low.upperLoudnessCross!!, RATIO_TOL)
            assertEquals("$tag hh = |HP1|^2", hh, low.upperLoudnessPower!!, RATIO_TOL)
            assertTrue("$tag hh < 1", low.upperLoudnessPower!! < 1.0)
            val ol = tan(PI * c.f / c.fs) / tan(PI * 120.0 / c.fs)
            val lpRe = 1.0 / (1 + ol * ol)
            val lpIm = -ol / (1 + ol * ol)
            val lhExpected = lpRe * re + lpIm * im // Re(conj(LP) * HP) = lpRe*re + lpIm*im
            assertEquals("$tag lh", lhExpected, low.upperShelfLoudnessCross!!, RATIO_TOL)
            if (c.f > 120.0 && c.f < CORNER) assertTrue("$tag lh < 0 between the corners", low.upperShelfLoudnessCross!! < 0.0)
            assertEquals("$tag sh = 0 (a pure tone above the punch band has no onset)", 0.0, low.upperShapingLoudnessCross!!, 1e-4)
            if (c.f == 600.0) assertEquals("$tag P_high", db20(0.3 * kotlin.math.sqrt(hh)), low.upperPeakDbtp!!, 0.05)
        }
    }

    /** `Re(LP1* HP1) < 0` for any frequency between the two corners (the preflight's finding), so a signal concentrated there has a negative `lh`. */
    @Test
    fun `the shelf cross is negative on a signal concentrated between the corners`() {
        val v = vectors.first { it["name"]!!.jsonPrimitive.content == "between_corners_48k" }
        val low = measure(v).lowBand!!
        assertTrue("lh = ${low.upperShelfLoudnessCross}", low.upperShelfLoudnessCross!! < 0.0)
    }

    @Test
    fun `the series count and the frame width are 31`() {
        assertEquals(31, LowBandScanSeries.SERIES)
        assertEquals(31, LowBandScanSeries(2, 48_000).frameEnergy.size)
        assertEquals("the width does not depend on the rate", 31, LowBandScanSeries(2, 4_000).frameEnergy.size)
        assertNotNull(LowBandScanSeries(1, 6_000))
    }
}
