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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import com.voxmachinaaudio.player.audio.tempered.PunchFollower
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/**
 * The stage's fourth term (Basshead's Coda G2): `y = H_t·(x + σ·synth + (a + k·d)·LP1(x) + g·HP1(x))`, `HP1` the first-order high-pass at
 * [TemperedConstants.UPPER_CORNER_HZ] at the session rate.
 *
 * TA1:
 * - I3 through the real chain: signals built to stress the bound (strong content above 3 kHz; a near-Nyquist tone at 0.9 of full scale; a loud bass with 8 kHz clicks) are scanned with the production
 *   units for `P_full`, `P_low`, `P_A`, `P_shape` and `P_high`, resolved by [TemperedResolution.resolve] (all three tiers, `g > 0` asserted) at the session's own rate and at a session whose rate differs from
 *   the row's scan rate (the stage is built at the session's rate; the law has no rate branch), then run through [TemperedProcessor.reset] and [TemperedProcessor.process] from rest and after mid-track resets landing at the signal's bass peak, its treble peak and
 *   its middle; the output's 4× true peak against `B·H_t` is held to the existing lock, [STAGE_NET_MARGIN_DB];
 * - every identity reason, and every withheld case of the term, leaves the output as it was before the rite: the identities bit-identical to the input, the withheld rows equal (up to the sign of a zero)
 *   to the independent reference chain of the tier-1 and tier-2 stage ([ReferenceChannel]);
 * - the reset: after a mid-track reset the term rides tier 1's fading wet leg (output = x + r(n)·(a·LP1 + g·HP1), the complementary linear ramp `r`), no step at the reset frame beyond the ramp's first
 *   increment; from rest it applies at once;
 * - the tail: a track that ends on 10 kHz content with no low band owes its `HP1` ring-out, and `tailFrames` covers the walked ring-out (down to one 24-bit LSB) without being grossly over it;
 * - `process` and `tailFrames` allocate nothing with the term in force; a session at 8 kHz, and at 6, 5 and 4 kHz where the Nyquist is at or below the corner, constructs and runs, the term withheld at the latter.
 *
 * TA2: a listener who lifts a track with BassPrint never hears a click or clip from the upper-band raise: not on a track full of treble, not on a near-half-rate tone, not at a seek landing on a bass peak or a
 * treble peak, and not on the very first sample after a seek (the raise fades in with the lift); a track that ends on treble does not lose its last milliseconds; a track the term cannot lawfully help plays as it did.
 *
 * TA3: `memory/proposed/campaign_rite_of_the_bassheads_coda.md` §2 L5 (inside the stage's own bound, no limiter), §7 I1 (identity bit-identical), I3 (the output true peak never exceeds the file's own), §12
 * "Conditions that hold on either route" (folded at the cut) (the term rides tier 1's faded wet leg; its own path in the live tail and the flush; a rate at or below the corner withholds, construction never throws), §13 (stage bullet:
 * no allocation), arch.DSP.1(d)(i), (v).
 */
class TemperedStageUpperTermTest : TemperedStageTestBase() {

    private val corner = 80.0
    private val corner3k = TemperedConstants.UPPER_CORNER_HZ

    private fun hpCascade(fs: Int) = AssayCascade(ButterworthDesign.highPass(1, corner3k, fs))

    private fun withTerm(r: TemperedResolution.Tempered, g: Double) = r.copy(upperGain = g)

    // ---- the stress signals ---------------------------------------------------------------------------------------------------

    private fun stressSignal(kind: Int, fs: Int, seconds: Double): FloatArray {
        val n = (seconds * fs).toInt()
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            for (c in 0 until 2) {
                val v = when (kind) {
                    // strong content above 3 kHz over a bass
                    0 -> 0.35 * sin(2.0 * PI * 60.0 * t) + 0.4 * sin(2.0 * PI * 5_000.0 * t + 0.3 * c) + 0.2 * sin(2.0 * PI * 12_000.0 * t)
                    // a near-Nyquist tone at 0.9 of full scale with a little bass
                    1 -> 0.9 * sin(2.0 * PI * 0.495 * fs * t + 0.4 * c) + 0.08 * sin(2.0 * PI * 55.0 * t)
                    // a loud bass with 20 ms 8 kHz clicks every half second from 0.25 s
                    else -> {
                        val tb = (t - 0.25) % 0.5
                        0.55 * sin(2.0 * PI * 55.0 * t + 0.2 * c) + (if (t >= 0.25 && tb < 0.02) 0.35 * sin(2.0 * PI * 8_000.0 * t) else 0.0)
                    }
                }
                out[i * 2 + c] = v.coerceIn(-0.999, 0.999).toFloat()
            }
        }
        return out
    }

    /** The row the scan would have stored for [x]: the peaks through the production units, hand K figures that give a large lift (so the term is big). */
    private fun rowFrom(x: FloatArray, fs: Int, scanRate: Int): TemperedRow {
        val p = peaks(x, fs, corner)
        val hp = Array(2) { hpCascade(fs) }
        val high = truePeakOf(x, 2) { c, v -> hp[c].process(v) }
        return TemperedRow(
            fullPeakDbtp = db(p.full), lowBandLevelDb = TemperedConstants.notchTargetDb(10) - 9.0, lowCornerHz = corner, lowPeakDbtp = db(p.low), sourceEnvelopePeakDbtp = db(p.a),
            shelfLowCross = 0.3, shelfLowPower = 0.5, shelfLoudnessCross = 0.4, shelfLoudnessPower = 0.9,
            emptyBand40Db = -10.0, emptyBand50Db = 0.0, emptyBand63Db = 2.0, emptyBand80Db = -3.0,
            synthBand40Db = 0.0, synthBand50Db = 0.0, synthBand63Db = 0.0, synthBand80Db = 0.0,
            shapingPeakDbtp = db(p.shape), bandReferenceDb = -20.0,
            shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005,
            scanSampleRateHz = scanRate,
            upperPeakDbtp = db(high), upperLoudnessCross = 0.15, upperShelfLoudnessCross = 0.1, upperShapingLoudnessCross = 0.01, upperLoudnessPower = 0.6,
        )
    }

    private fun resolveAll(row: TemperedRow, session: Int?, tiers: Set<TemperedTier> = all) =
        TemperedResolution.resolve(row, 10, FidelityPolicy.SOURCE_MATCHING, tiers, session)

    // ---- I3 through the real chain ----------------------------------------------------------------------------------------------

    private fun i3(fs: Int, scanRate: Int) {
        val fade = CrossfadeWindow.clampFrames(0L, fs)
        val after = afterFrames(PunchFollower(fs).settleFrames, fade, fs)
        val seconds = 1.3 + after.toDouble() / fs
        var worst = Double.NEGATIVE_INFINITY
        var worstAt = ""
        for (kind in 0..2) {
            val x = stressSignal(kind, fs, seconds)
            val frames = x.size / 2
            val res = resolveAll(rowFrom(x, fs, scanRate), fs) as TemperedResolution.Tempered
            assertTrue("kind $kind @ $fs (scan $scanRate): the term is in force (g = ${res.upperGain})", res.upperGain > 0.0)
            assertTrue("the term's bound T4 = 2g·P_full is inside B (B above the withheld bound)", res.boundLinear > resolveAll(rowFrom(x, fs, scanRate), 6_000).let { (it as TemperedResolution.Tempered).boundLinear })
            val boundH = res.boundLinear * res.headroomLinear
            // From rest, the whole file.
            run {
                val y = x.copyOf()
                TemperedProcessor(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }.process(y, frames)
                val r = db(truePeak(y, 2) / boundH)
                if (r > worst) { worst = r; worstAt = "from rest kind $kind fs=$fs scan=$scanRate" }
            }
            // Mid-track resets at the bass peak, the treble peak and the middle of a window.
            val lp = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
            val hp = Array(2) { hpCascade(fs) }
            val lo = (0.3 * fs).toInt()
            val hi = (1.2 * fs).toInt()
            var bassPeak = lo
            var treblePeak = lo
            var bassMax = 0.0
            var trebleMax = 0.0
            for (f in 0 until hi) {
                val l = lp[0].process(x[2 * f].toDouble())
                val h = hp[0].process(x[2 * f].toDouble())
                if (f >= lo && abs(l) > bassMax) { bassMax = abs(l); bassPeak = f }
                if (f >= lo && abs(h) > trebleMax) { trebleMax = abs(h); treblePeak = f }
            }
            for ((label, start) in listOf("bass peak" to bassPeak, "treble peak" to treblePeak, "middle" to (0.77 * fs).toInt())) {
                val length = minOf(frames - start, after)
                val seg = x.copyOfRange(start * 2, (start + length) * 2)
                TemperedProcessor(2, fs).apply { reset(res, fromRest = false, trackFrame = start.toLong()) }.process(seg, length)
                val r = db(truePeak(seg, 2) / boundH)
                if (r > worst) { worst = r; worstAt = "reset at the $label (frame $start) kind $kind fs=$fs scan=$scanRate" }
            }
        }
        println("TemperedStageUpperTermTest I3 (fs=$fs, scan=$scanRate): worst output true peak re B·H_t = $worst dB at $worstAt")
        assertTrue("the output's true peak sits within B·H_t (+$STAGE_NET_MARGIN_DB dB): $worst dB at $worstAt", worst <= STAGE_NET_MARGIN_DB)
    }

    @Test
    fun `I3 through the real stage at the scan's rate and in a resampled session`() {
        i3(48_000, 48_000)
        i3(44_100, 48_000)
    }

    // ---- identity and withheld rows are as before the rite -------------------------------------------------------------------------

    @Test
    fun `every identity reason leaves the samples bit-identical though the row carries upper figures`() {
        val fs = 48_000
        val x = stressSignal(0, fs, 0.5)
        val row = rowFrom(x, fs, fs)
        val sm = FidelityPolicy.SOURCE_MATCHING
        val identities = listOf(
            "slider 0" to TemperedResolution.resolve(row, 0, sm, all, fs),
            "BIT_PERFECT" to TemperedResolution.resolve(row, 10, FidelityPolicy.BIT_PERFECT, all, fs),
            "unmeasured" to TemperedResolution.resolve(null, 10, sm, all, fs),
            "at or above target" to TemperedResolution.resolve(row.copy(lowBandLevelDb = TemperedConstants.notchTargetDb(10) + 1.0), 10, sm, all, fs),
            "no tier" to TemperedResolution.resolve(row, 10, sm, emptySet(), fs),
        )
        for ((name, res) in identities) {
            assertTrue("$name resolves to an identity", res is TemperedResolution.Identity)
            for (fromRest in listOf(true, false)) {
                val y = x.copyOf()
                val p = TemperedProcessor(2, fs).apply { reset(res, fromRest, 0L) }
                p.process(y, y.size / 2)
                assertArrayEquals("$name (fromRest $fromRest)", x, y, 0f)
                assertFalse(p.isActive)
                assertEquals(0, p.tailFrames)
            }
        }
        assertEquals(IdentityReason.POLICY_REFUSES, (identities[1].second as TemperedResolution.Identity).reason)
    }

    @Test
    fun `a row whose term is withheld plays as the stage did before the rite, sample for sample`() {
        val fs = 48_000
        val x = stressSignal(2, fs, 1.0)
        val base = rowFrom(x, fs, fs)
        val liftAndSynthesis = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS)
        val withheld = listOf(
            "a null K product" to base.copy(upperLoudnessCross = null),
            "a non-finite K product" to base.copy(upperLoudnessPower = Double.NaN),
            "no upper figures at a scan rate of 6 kHz" to base.copy(
                scanSampleRateHz = 6_000, upperPeakDbtp = null, upperLoudnessCross = null, upperShelfLoudnessCross = null, upperShapingLoudnessCross = null, upperLoudnessPower = null,
            ),
        )
        for ((name, row) in withheld) {
            val res = resolveAll(row, fs, liftAndSynthesis) as TemperedResolution.Tempered
            assertEquals("$name: g = 0", 0.0, res.upperGain, 0.0)
            assertTrue("$name: the stage still runs the lift", res.shelfGain > 0.0)
            val stage = TemperedProcessor(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }
            val y = x.copyOf()
            stage.process(y, y.size / 2)
            val ref = Array(2) { ReferenceChannel(fs, corner, res.sigma, res.headroomLinear, res.shelfGain) }
            val expected = FloatArray(x.size) { i -> ref[i % 2].output(x[i].toDouble()) }
            // A zero's sign aside (the fourth term adds a signed zero), the reference chain's own arithmetic.
            assertArrayEquals("$name: the stage is the pre-rite stage", expected, y, 0f)
        }
    }

    // ---- reset, fade, tail ------------------------------------------------------------------------------------------------------

    private fun toneStereo(fs: Int, frames: Int): FloatArray {
        val x = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toDouble() / fs
            val v = (0.5 * sin(2.0 * PI * 200.0 * t + 1.2) + 0.3 * sin(2.0 * PI * 6_000.0 * t + 0.5)).toFloat()
            x[2 * i] = v
            x[2 * i + 1] = v
        }
        return x
    }

    @Test
    fun `after a mid-track reset the term rides tier 1's fading wet leg and from rest it applies at once`() {
        val fs = 48_000
        val g = 0.5
        for (a in doubleArrayOf(0.0, 1.0)) {
            val res = withTerm(tempered(a, 0.0, 0.0, 1.0, null, 0.0), g)
            val fade = CrossfadeWindow.clampFrames(0L, fs)
            val frames = 3 * fade
            val x = toneStereo(fs, frames)
            val lp = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
            val hp = Array(2) { hpCascade(fs) }
            val wet = DoubleArray(frames * 2)
            for (i in 0 until frames) for (c in 0 until 2) {
                val s = x[2 * i + c].toDouble()
                wet[2 * i + c] = a * lp[c].process(s) + g * hp[c].process(s)
            }
            // Mid-track: x + r(n)·wet, r the complementary linear ramp (n + 0.5)/L, then x + wet in full.
            val y = x.copyOf()
            TemperedProcessor(2, fs).apply { reset(res, fromRest = false, trackFrame = 1234L) }.process(y, frames)
            var worst = 0.0
            for (i in 0 until frames) for (c in 0 until 2) {
                val r = minOf(1.0, (i + 0.5) / fade)
                worst = max(worst, abs(y[2 * i + c] - (x[2 * i + c] + r * wet[2 * i + c])))
            }
            assertTrue("a=$a: the fade follows the ramp (worst $worst)", worst <= 5e-6)
            val firstStep = abs(y[0] - x[0])
            assertTrue("a=$a: no step at the reset frame beyond the ramp's first increment ($firstStep)", firstStep <= abs(wet[0]) * (1.0 / fade) + 1e-6)
            assertTrue("a=$a: the cold-started term is large enough here for the test to bite (|wet[0]| = ${abs(wet[0])})", abs(wet[0]) > 0.1)
            // From rest: the full form at once, with the term's filter seeded by the first sample (prehistory held at x[0]; LP1 starts cold).
            val z = x.copyOf()
            TemperedProcessor(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }.process(z, frames)
            val lpR = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
            val hpR = Array(2) { hpCascade(fs) }
            for (c in 0 until 2) repeat(20_000) { hpR[c].process(x[c].toDouble()) }
            var worstRest = 0.0
            for (i in 0 until frames) for (c in 0 until 2) {
                val s = x[2 * i + c].toDouble()
                worstRest = max(worstRest, abs(z[2 * i + c] - (s + a * lpR[c].process(s) + g * hpR[c].process(s))))
            }
            assertTrue("a=$a: from rest the term applies at once, seeded at x[0] (worst $worstRest)", worstRest <= 5e-6)
        }
    }

    @Test
    fun `a track ending on high-frequency content with no low band still receives its HP1 ring-out`() {
        val lsb = 1.0 / (1 shl 23)
        for (fs in intArrayOf(48_000, 768_000)) {
            val res = withTerm(tempered(0.0, 0.0, 0.0, 1.0, null, 0.0), 0.8)
            val proc = TemperedProcessor(1, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }
            assertEquals("fs=$fs: nothing owed at rest", 0, proc.tailFrames)
            val n = fs / 2
            proc.process(FloatArray(n) { i -> (0.5 * sin(2.0 * PI * 10_000.0 * i / fs)).toFloat() }, n)
            val tail = proc.tailFrames
            assertTrue("fs=$fs: the HP1 path owes a tail ($tail frames), though a = k = σ = 0", tail > 0)
            assertEquals("the query is cached until the state moves", tail, proc.tailFrames)
            var walked = 0
            var last = -1
            val total = tail + fs
            while (walked < total) {
                val m = minOf(4096, total - walked)
                val block = FloatArray(m)
                proc.process(block, m)
                for (i in 0 until m) if (abs(block[i].toDouble()) > lsb) last = walked + i
                walked += m
            }
            val walk = last + 1
            assertTrue("fs=$fs: the ring-out ($walk frames) is within the declared tail ($tail)", walk <= tail)
            assertTrue("fs=$fs: the declared tail ($tail) is not grossly over the ring-out ($walk)", tail <= 1.5 * walk + fs / 20)
            assertTrue("fs=$fs: there was a ring-out to cover", walk > 0)
        }
    }

    @Test
    fun `process and the tail query allocate nothing with the term in force`() {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        for (fs in intArrayOf(48_000, 384_000)) {
            val x = stress(StageStress.KICKS, fs, 0.5, 63.0)
            val p = peaks(x, fs, 63.0)
            val proc = TemperedProcessor(2, fs)
            val chunk = 1024
            for (fromRest in listOf(true, false)) {
                proc.reset(withTerm(tempered(1.5, 1.0, 0.1, 0.5, 63.0, p.shape), 0.6), fromRest, 0L)
                val buf = x.copyOf()
                for (round in 0 until 5) {
                    var at = 0
                    while (at < buf.size / 2) {
                        val n = minOf(chunk, buf.size / 2 - at)
                        val before = bean.getThreadAllocatedBytes(id)
                        proc.process(buf, n)
                        val allocated = bean.getThreadAllocatedBytes(id) - before
                        if (round == 4) assertEquals("fs=$fs fromRest=$fromRest: process allocated $allocated bytes", 0L, allocated)
                        at += n
                    }
                    val before = bean.getThreadAllocatedBytes(id)
                    val tail = proc.tailFrames
                    val allocated = bean.getThreadAllocatedBytes(id) - before
                    if (round == 4) assertEquals("fs=$fs fromRest=$fromRest: the tail query ($tail frames) allocated $allocated bytes", 0L, allocated)
                }
            }
        }
    }

    @Test
    fun `a session at 8 kHz takes the term and one whose Nyquist is at or below the corner constructs, runs and withholds it`() {
        for (fs in intArrayOf(8_000, 6_000, 5_000, 4_000)) {
            val frames = fs / 5
            val x = FloatArray(frames * 2) { i -> (0.6 * sin(2.0 * PI * 0.31 * (i / 2) + 0.3 * (i % 2)) + 0.2 * sin(2.0 * PI * 0.03 * (i / 2))).toFloat() }
            val withTermRes = withTerm(tempered(1.0, 0.0, 0.0, 0.5, null, 0.0), 0.5)
            val without = tempered(1.0, 0.0, 0.0, 0.5, null, 0.0)
            for (fromRest in listOf(true, false)) {
                val a = x.copyOf()
                val b = x.copyOf()
                val proc = TemperedProcessor(2, fs).apply { reset(withTermRes, fromRest, 0L) }
                proc.process(a, frames)
                TemperedProcessor(2, fs).apply { reset(without, fromRest, 0L) }.process(b, frames)
                for (v in a) assertTrue("fs=$fs fromRest=$fromRest: finite output", v.isFinite())
                assertTrue("fs=$fs: a finite tail", proc.tailFrames >= 0)
                if (fs.toDouble() / 2 <= corner3k) assertArrayEquals("fs=$fs: Nyquist at or below the corner, the term is withheld", b, a, 0f)
                else assertFalse("fs=$fs: Nyquist above the corner, the term acts", a.contentEquals(b))
            }
        }
    }

    // ---- I3 on the hostile signals, by the fine reference (the Regent's "Proven bound everywhere") ---------------------------------------

    private fun hostile(kind: Int, fs: Int, frames: Int): FloatArray {
        val x = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toDouble() / fs
            for (c in 0 until 2) {
                val burst = (2.0 * sin(2.0 * PI * 63.0 * i / 128.0 + 0.3 + 0.2 * c)).coerceIn(-1.0, 1.0)
                val v = when (kind) {
                    0 -> 0.99 * burst
                    1 -> 0.45 * sin(2.0 * PI * 60.0 * t + 0.1 * c) + 0.55 * burst
                    2 -> 0.95 * (if (((i / 2) % 2) == 0) 1.0 else -1.0) + 0.04 * sin(2.0 * PI * 100.0 * t)
                    // a track that begins far from 0 (a DC offset with a loud treble part): the from-rest seed's case
                    else -> 0.55 + 0.4 * sin(2.0 * PI * 9_000.0 * t + 0.3 * c)
                }
                x[2 * i + c] = v.coerceIn(-0.999, 0.999).toFloat()
            }
        }
        return x
    }

    private fun fineOf(x: FloatArray): Double = (0 until 2).maxOf { c -> fineTruePeak(DoubleArray(x.size / 2) { x[2 * it + c].toDouble() }) }

    /**
     * TA1: on clipped near-Nyquist bursts, a low tone mixed with such a burst, and a full-scale fs/4 square (the signals on which the 4x meter under-reads `HP1`), scanned with the production units, resolved
     *   (all tiers, `g > 0` asserted) and run through the real stage from rest and after a mid-track reset, at the scan's rate and in a resampled session, asserts the output's true peak by the FINE reference
     *   (never the 4x meter) never exceeds the dry input's by the same reference (1e-3 for the reference's own accuracy); the largest ratio is printed.
     * TA2: a lifted track with treble bursts and near-half-rate content does not clip because of the upper-band raise, whatever the meter read.
     * TA3: I3, L5, the Regent's "Proven bound everywhere" (`T4 = 2g*P_full` at every rate).
     */
    private fun hostileI3(fs: Int, scanRate: Int) {
        val frames = (0.25 * fs).toInt()
        var worst = 0.0
        var worstAt = ""
        for (kind in 0..3) {
            val x = hostile(kind, fs, frames)
            val res = resolveAll(rowFrom(x, fs, scanRate), fs) as TemperedResolution.Tempered
            assertTrue("kind $kind @ $fs: the term is in force", res.upperGain > 0.0)
            for ((label, start) in listOf("from rest" to 0, "reset at 40%" to (0.4 * frames).toInt(), "reset at 70%" to (0.7 * frames).toInt())) {
                val seg = x.copyOfRange(start * 2, x.size)
                val dry = fineOf(seg)
                val y = seg.copyOf()
                TemperedProcessor(2, fs).apply { reset(res, fromRest = start == 0, trackFrame = start.toLong()) }.process(y, seg.size / 2)
                val ratio = fineOf(y) / dry
                if (ratio > worst) { worst = ratio; worstAt = "$label kind $kind" }
            }
        }
        println("TemperedStageUpperTermTest hostile I3 (fs=$fs, scan=$scanRate): largest output/dry true peak by the fine reference = $worst at $worstAt")
        assertTrue("the output's true peak never exceeds the dry input's (fine reference): ratio $worst at $worstAt", worst <= 1.0 + 1e-3)
    }

    @Test
    fun `I3 on hostile signals by the fine reference at the scan's rate and in a resampled session`() {
        hostileI3(48_000, 48_000)
        hostileI3(44_100, 48_000)
    }

    // ---- the term through tier 1's fade, the settle window and tier 3's fade pair, against an independent reference ----------------------------------

    /**
     * TA1: after a MID-TRACK reset with tier 1 (`a = 1`), tier 3 (`k = 0.3`) and the upper term (`g = 0.5`) all in force (`H = 0.5`, no synthesis), the stage's output is compared sample for sample, to the stage
     *   goldens' 2e-6, with a reference worked in the test from first principles. With `n` the frame since the reset, `L` the fade length, `W` the settle window, the ramps `r(n) = min(1, (n + 0.5)/L)`:
     *   - `n < L` (tier 1's pair, `d` masked): `y = H·(x + r(n)·(a·LP1 + g·HP1))`: the term is in the WET leg only;
     *   - `L <= n < W` (the settle window): `y = H·(x + a·LP1 + g·HP1)`;
     *   - `W <= n < W + L` (tier 3's pair): `y = H·(x + a·LP1 + g·HP1 + r(n − W)·k·d·LP1)`: the term is in BOTH legs;
     *   - `n >= W + L`: `y = H·(x + (a + k·d)·LP1 + g·HP1)`.
     *   `LP1` and `HP1` are the production designs run from rest at the reset in the test; `d(t)` is the production `PunchFollower` (a unit with its own goldens) run on the channel mean from the same reset frame.
     *   The signal is fed whole and in uneven chunks. Mutations it fails (the worst-frame difference from the reference, `|g·HP1|` times the weight lost): the term removed from tier 3's DRY leg loses
     *   `(1 − r)·g·HP1` across tier 3's fade (up to `g·|HP1|` at its first frame); removed from the settle-window path loses all of `g·HP1` for the whole window; placed in tier 1's DRY leg adds `(1 − r)·g·HP1`
     *   during tier 1's fade (up to `g·|HP1|` at its first frame). On this signal `g·|HP1|` reaches about 0.2 (the test asserts it exceeds 0.05), 25 times the tolerance.
     * TA2: after a seek into a lifted track the treble raise enters with the lift's fade and stays in force through the punch's settle and fade, with no step or dropout at any of those boundaries.
     * TA3: arch.DSP.1(d)(v) (the fade pair), campaign doc §12 ("HP1 rides the faded wet leg of tier 1's pair after a mid-track reset, and tier 3's dry carries it").
     */
    @Test
    fun `after a mid-track reset the four-term output follows the independent reference through every fade and the settle window`() {
        val fs = 48_000
        val a = 1.0
        val k = 0.3
        val g = 0.5
        val h = 0.5
        val fade = CrossfadeWindow.clampFrames(0L, fs)
        val settle = PunchFollower(fs).settleFrames
        val frames = settle + 2 * fade + fs / 4
        val x = kickAndTones(fs, frames.toDouble() / fs, listOf(90.0 to 0.2, 1000.0 to 0.1, 5000.0 to 0.3, 9000.0 to 0.1), listOf(0.2, 0.9, 1.6, 2.4), 55.0, 0.08, 0.5)
        val start = 7_001L
        val res = withTerm(tempered(a, 0.0, k, h, null, 0.5), g)
        val lp = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
        val hp = Array(2) { hpCascade(fs) }
        val follower = PunchFollower(fs).also { it.reset(start) }
        val ref = FloatArray(x.size)
        var worstTerm = 0.0
        for (n in 0 until frames) {
            val x0 = x[2 * n].toDouble()
            val x1 = x[2 * n + 1].toDouble()
            val d = follower.process((x0 + x1) / 2.0)
            val r1 = minOf(1.0, (n + 0.5) / fade)
            val r3 = minOf(1.0, (n - settle + 0.5) / fade)
            for (c in 0 until 2) {
                val xs = if (c == 0) x0 else x1
                val l = lp[c].process(xs)
                val u = hp[c].process(xs)
                worstTerm = max(worstTerm, abs(g * u))
                val y = when {
                    n < fade -> xs + r1 * (a * l + g * u)
                    n < settle -> xs + a * l + g * u
                    n < settle + fade -> xs + a * l + g * u + r3 * k * d * l
                    else -> xs + (a + k * d) * l + g * u
                }
                ref[2 * n + c] = (h * y).toFloat()
            }
        }
        assertTrue("the term is large enough on this signal for the test to bite (max |g·HP1| = $worstTerm)", worstTerm > 0.05)
        for (chunked in listOf(false, true)) {
            val y = x.copyOf()
            val stage = TemperedProcessor(2, fs).apply { reset(res, fromRest = false, trackFrame = start) }
            if (!chunked) stage.process(y, frames) else {
                val sizes = intArrayOf(1000, 333, 4096, 77, 2048)
                var at = 0
                var i = 0
                while (at < frames) {
                    val m = minOf(sizes[i++ % sizes.size], frames - at)
                    val chunk = y.copyOfRange(at * 2, (at + m) * 2)
                    stage.process(chunk, m)
                    System.arraycopy(chunk, 0, y, at * 2, m * 2)
                    at += m
                }
            }
            var worst = 0.0
            var worstAt = -1
            for (i in y.indices) { val e = abs((y[i] - ref[i]).toDouble()); if (e > worst) { worst = e; worstAt = i / 2 } }
            println("TemperedStageUpperTermTest four-term reference (chunked=$chunked): worst difference $worst at frame $worstAt (fade $fade, settle $settle)")
            assertTrue("chunked=$chunked: the stage follows the reference (worst $worst at frame $worstAt)", worst <= 2e-6)
        }
    }

    /**
     * TA1: ONE stage runs a mid-track segment with the term in force, is then reset from rest and run over a signal; its output is bit-identical (up to the sign of a zero) to a fresh stage's reset from rest over
     *   the same signal, so HP1's state (and the fade bookkeeping) is cleared by a reset.
     * TA2: a seek, a skip or a join after a stretch of treble-rich music does not carry a click from the old track's high-pass state into the new one.
     * TA3: arch.DSP.1(d)(iii) (every track starts from rest at its join), campaign doc §12 (HP1's own path in flushSubnormals and filterStatesForTest).
     */
    @Test
    fun `one stage reset twice clears the HP1 state, the second run from rest equals a fresh stage's`() {
        val fs = 48_000
        val res = withTerm(tempered(1.0, 0.0, 0.3, 0.5, null, 0.5), 0.5)
        val first = stressSignal(0, fs, 0.4)
        val second = stressSignal(2, fs, 0.4)
        val reused = TemperedProcessor(2, fs).apply { reset(res, fromRest = false, trackFrame = 123L) }
        reused.process(first.copyOf(), first.size / 2)
        reused.reset(res, fromRest = true, trackFrame = 0L)
        val a = second.copyOf()
        reused.process(a, a.size / 2)
        val b = second.copyOf()
        TemperedProcessor(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }.process(b, b.size / 2)
        assertArrayEquals("the second run from rest is a fresh stage's", b, a, 0f)
        assertTrue("the term acted (the run is not the identity)", !a.contentEquals(second))
    }
}
