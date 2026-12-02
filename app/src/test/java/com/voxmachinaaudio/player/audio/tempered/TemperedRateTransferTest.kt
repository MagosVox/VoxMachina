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
import com.voxmachinaaudio.player.audio.assay.responseAt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow

/**
 * `TemperedConstants.rateTransferL1(fileRateHz, sessionRateHz, cornerHz)` (G3d round two, the Regent's "Key by the pair"): the pinned ℓ1 term `D` for
 * one file-rate/session-rate pair, `√(L1_I² + L1_Q²)`, `L1_X` the ℓ1 norm (continuous time, band-limited to the lower
 * Nyquist) of the difference between the file-rate front `X` and the stage-rate front `X`, `X` ∈ {I, Q} the composite fronts (the source
 * band-pass then one all-pass branch). It is the bound's term for the divider's envelope moving between the file's rate (where the
 * scan measured `P_A`) and the session's: `|A_r1 − A_r2| ≤ D·P_full`.
 *
 * TA1: it refuses a rate outside the family and a corner that is not one of the four admissible; every table value agrees with the
 * bench's fixture (`eps_abs_l1.json`, the bench's own exact figures: the pin is at least the figure and within 1e-4 over it, the
 * rounding up); and every pinned value is at least a LOWER BOUND computed here in Kotlin from the production fronts' frequency
 * responses, for EVERY pair of family rates at EVERY admissible corner (a monotone-in-rate shape is NOT asserted: it is not guaranteed).
 * TA2: a stage running at another rate than the file's never exceeds the headroom the bound reserved for that move: a too-small `D` would
 * let the stage clip, so the pin may not sit under what the physics demands.
 * TA3: the lower bound `sup_f √(|H_I1(f) − H_I2(f)|² + |H_Q1(f) − H_Q2(f)|²)` over `f` below the lower Nyquist: an ℓ1 norm bounds the
 * supremum of the transform's magnitude (`|ĝ(f)| ≤ ‖g‖₁`), and `√(a² + b²) ≥ sup √(|ĝ_I|² + |ĝ_Q|²)` since a sum of suprema is at least the
 * supremum of the sum. The bound is looser than the ℓ1 itself (it is exact only for a single sinusoid), so this is a necessary check:
 * the fixture is the sufficiency evidence. ORACLE: the production designs' coefficients enter only through `responseAt`, the closed
 * form of `H(e^jω)`; no impulse response, no resampler and nothing of `rateTransferL1`'s own computation is used.
 */
class TemperedRateTransferTest {
    /** The family: the rates the bench's `RATES` and the stage's rate ladder run (8 k … 768 k). */
    private val family = intArrayOf(
        8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000,
        352_800, 384_000, 705_600, 768_000,
    )

    private val corners = TemperedConstants.ADMISSIBLE_CORNERS_HZ

    @Test
    fun `rateTransferL1 refuses a file or session rate outside the family and a corner outside the admissible four`() {
        for (bad in intArrayOf(0, -48_000, 7_999, 44_000, 50_000, 100_000, 768_001, 1_000_000)) {
            assertThrows("file rate $bad is not in the family", IllegalArgumentException::class.java) { TemperedConstants.rateTransferL1(bad, 48_000, 100.0) }
            assertThrows("session rate $bad is not in the family", IllegalArgumentException::class.java) { TemperedConstants.rateTransferL1(48_000, bad, 100.0) }
            assertThrows("worst-case file rate $bad is not in the family", IllegalArgumentException::class.java) { TemperedConstants.rateTransferL1WorstCase(bad, 100.0) }
        }
        for (bad in doubleArrayOf(0.0, 40.0, 49.9, 100.5, 120.0, 125.0, Double.NaN)) {
            assertThrows("corner $bad is not admissible", IllegalArgumentException::class.java) { TemperedConstants.rateTransferL1(48_000, 44_100, bad) }
            assertThrows("worst-case corner $bad is not admissible", IllegalArgumentException::class.java) { TemperedConstants.rateTransferL1WorstCase(48_000, bad) }
        }
        assertEquals(listOf(50.0, 63.0, 80.0, 100.0), corners.toList())
        assertEquals("the family is the bench's 17 rates", family.toList(), TemperedConstants.FAMILY_RATES_HZ.toList())
    }

    @Test
    fun `a same-rate pair is exactly zero and every other entry is a finite positive figure`() {
        for (corner in corners) for (f in family) for (s in family) {
            val d = TemperedConstants.rateTransferL1(f, s, corner)
            if (f == s) assertEquals("D($f, $s, $corner) is exactly 0", 0.0, d, 0.0)
            else assertTrue("D($f, $s, $corner) = $d is finite and positive (rounded up, never 0.0000)", d.isFinite() && d > 0.0)
        }
    }

    @Test
    fun `the table is symmetric in file and session rate`() {
        for (corner in corners) for (f in family) for (s in family) {
            assertEquals("D($f, $s) = D($s, $f) at $corner", TemperedConstants.rateTransferL1(f, s, corner), TemperedConstants.rateTransferL1(s, f, corner), 0.0)
        }
    }

    @Test
    fun `the worst case is exactly the maximum of its row`() {
        for (corner in corners) for (f in family) {
            val row = family.maxOf { s -> TemperedConstants.rateTransferL1(f, s, corner) }
            assertEquals("worst case of file $f at corner $corner", row, TemperedConstants.rateTransferL1WorstCase(f, corner), 0.0)
        }
    }

    /**
     * The fixture the bench emits, `app/src/test/resources/tempered/eps_abs_l1.json`: `{"table": {"<corner>": {"<fileRateHz>":
     * {"<sessionRateHz>": D}}}}`, `D` the bench's exact figure. The pin is the figure rounded UP at the 4th decimal.
     */
    private fun fixtureTable(): Map<Double, Map<Int, Map<Int, Double>>> {
        val text = requireNotNull(javaClass.classLoader?.getResource("tempered/eps_abs_l1.json")) { "fixture tempered/eps_abs_l1.json missing" }.readText()
        val table: JsonObject = Json.parseToJsonElement(text).jsonObject["table"]!!.jsonObject
        return table.entries.associate { (corner, files) ->
            corner.toDouble() to files.jsonObject.entries.associate { (file, sessions) ->
                file.toInt() to sessions.jsonObject.entries.associate { (session, v) -> session.toInt() to v.jsonPrimitive.content.toDouble() }
            }
        }
    }

    @Test
    fun `every pinned pair value agrees with the bench fixture, at least the figure and within the rounding up`() {
        val table = fixtureTable()
        var checked = 0
        for ((corner, files) in table) for ((file, sessions) in files) for ((session, bench) in sessions) {
            val pinned = TemperedConstants.rateTransferL1(file, session, corner)
            assertTrue("D($file, $session, $corner): pinned $pinned is at least the bench's $bench", pinned >= bench - 1e-12)
            assertTrue("D($file, $session, $corner): pinned $pinned is within 1e-4 over the bench's $bench (rounded up at the 4th decimal)", pinned <= bench + 1e-4)
            if (bench > 0.0) assertTrue("D($file, $session, $corner): a non-zero figure never pins 0.0 (bench $bench)", pinned >= 1e-4 - 1e-15)
            checked++
        }
        assertEquals("the fixture covers every pair at every admissible corner", family.size * family.size * corners.size, checked)
    }

    // ---- the independent lower-bound oracle ----

    /** The composite fronts' (source band, then one all-pass branch) sections at [rate] for [corner]: I and Q. */
    private fun fronts(corner: Double, rate: Int): Pair<List<AssayBiquadCoefficients>, List<AssayBiquadCoefficients>> {
        val unit = SubOctaveSynthesiser(corner, rate)
        return (unit.sourceSections + unit.branchISections) to (unit.sourceSections + unit.branchQSections)
    }

    /** A log grid, 1 Hz up to 384 kHz, 1500 points per decade: dense across the band (the source band is 80 … 178 Hz at the widest). */
    private val grid: DoubleArray = run {
        val points = ArrayList<Double>()
        var k = 0
        while (true) {
            val f = 10.0.pow(k / 1500.0)
            if (f > 384_000.0) break
            points += f
            k++
        }
        points.toDoubleArray()
    }

    /** `H_I`, `H_Q` (re, im, re, im per grid point) of [corner]'s fronts at [rate], on the grid points below the rate's Nyquist; NaN above. */
    private fun responses(corner: Double, rate: Int): DoubleArray {
        val (i, q) = fronts(corner, rate)
        val out = DoubleArray(grid.size * 4) { Double.NaN }
        for ((n, f) in grid.withIndex()) {
            if (f >= rate / 2.0 * 0.999) break
            val w = 2.0 * PI * f / rate
            val hi = i.responseAt(w)
            val hq = q.responseAt(w)
            out[4 * n] = hi.re; out[4 * n + 1] = hi.im; out[4 * n + 2] = hq.re; out[4 * n + 3] = hq.im
        }
        return out
    }

    /** `sup_f √(|dH_I|² + |dH_Q|²)` over the grid below the lower Nyquist, between two rates' responses. */
    private fun transferSupremum(a: DoubleArray, b: DoubleArray): Double {
        var best = 0.0
        for (n in grid.indices) {
            if (a[4 * n].isNaN() || b[4 * n].isNaN()) continue
            val di = hypot(a[4 * n] - b[4 * n], a[4 * n + 1] - b[4 * n + 1])
            val dq = hypot(a[4 * n + 2] - b[4 * n + 2], a[4 * n + 3] - b[4 * n + 3])
            best = max(best, hypot(di, dq))
        }
        return best
    }

    @Test
    fun `at the two named pairs the pinned value is at least the independent frequency-domain lower bound`() {
        val corner = 100.0
        for ((r1, r2) in listOf(44_100 to 48_000, 8_000 to 768_000)) {
            val bound = transferSupremum(responses(corner, r1), responses(corner, r2))
            println("TemperedRateTransferTest corner 100: frequency-domain lower bound $r1 <-> $r2 = $bound; pinned D = ${TemperedConstants.rateTransferL1(r1, r2, corner)} / ${TemperedConstants.rateTransferL1(r2, r1, corner)}")
            assertTrue("the bound between $r1 and $r2 is a real figure, not zero: $bound", bound > 1e-6)
            assertTrue("D($r1 -> $r2, 100) ≥ the lower bound $bound", TemperedConstants.rateTransferL1(r1, r2, corner) >= bound)
            assertTrue("D($r2 -> $r1, 100) ≥ the lower bound $bound", TemperedConstants.rateTransferL1(r2, r1, corner) >= bound)
        }
    }

    @Test
    fun `every ordered pair's pinned value is at least its lower bound at every admissible corner`() {
        var worstRatio = Double.POSITIVE_INFINITY
        var at = ""
        for (corner in corners) {
            val h = family.associateWith { responses(corner, it) }
            for (r1 in family) for (r2 in family) {
                if (r1 == r2) continue
                val bound = transferSupremum(h.getValue(r1), h.getValue(r2))
                val pinned = TemperedConstants.rateTransferL1(r1, r2, corner)
                assertTrue("corner $corner: D($r1 -> $r2) = $pinned is at least the lower bound $bound", pinned >= bound)
                if (bound > 0.0 && pinned / bound < worstRatio) { worstRatio = pinned / bound; at = "corner $corner $r1->$r2" }
            }
        }
        println("TemperedRateTransferTest: the tightest pinned/lower-bound ratio over every ordered pair and corner is $worstRatio ($at)")
    }
}
