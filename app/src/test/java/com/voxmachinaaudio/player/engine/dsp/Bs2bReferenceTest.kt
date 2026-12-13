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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset as HereticalPreset
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedProcessor as HereticalProcessor
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedVoicing as HereticalVoicing
import kotlin.math.roundToInt

/**
 * Holds both lanes' crossfeed processors (engine and heretical) to the independent libbs2b derivation
 * in [Bs2bReference], over two plain numbers (cut Hz, feed dB), at the three presets, at Custom
 * voicings (the range's four corners and an interior point) and at 44.1, 96 and 192 kHz. The expected values come only from [Bs2bReference] and from the numbers
 * written in [settings] and [customSettings]; no production constant or production arithmetic computes an expectation.
 * Named presets are built beside an unrelated carried custom voicing (1700 Hz, 12.5 dB) that they must ignore.
 *
 * Every test below carries its own TA1/TA2/TA3 block.
 */
class Bs2bReferenceTest {

    private class Setting(
        val name: String,
        val cutHz: Double,
        val feedDb: Double,
        val engine: CrossfeedPreset,
        val heretical: HereticalPreset,
        /** True when the processor is built as Custom and runs this setting's numbers as its carried voicing. */
        val custom: Boolean = false,
    )

    /** The three presets, by their two numbers as the reference defines them. Order: Subtle, Natural, Strong. */
    private val settings = listOf(
        Setting("LOW (Subtle)", 650.0, 9.5, CrossfeedPreset.LOW, HereticalPreset.LOW),
        Setting("MEDIUM (Natural)", 700.0, 6.0, CrossfeedPreset.MEDIUM, HereticalPreset.MEDIUM),
        Setting("HIGH (Strong)", 700.0, 4.5, CrossfeedPreset.HIGH, HereticalPreset.HIGH),
    )

    /**
     * Custom voicings by their two plain numbers: the range's four corners (300 or 2000 Hz, 1.0 or 15.0 dB)
     * and one interior point. The numbers are written here, not read from production.
     */
    private val customSettings = listOf(
        Setting("CUSTOM 300 Hz 1.0 dB", 300.0, 1.0, CrossfeedPreset.CUSTOM, HereticalPreset.CUSTOM, custom = true),
        Setting("CUSTOM 300 Hz 15.0 dB", 300.0, 15.0, CrossfeedPreset.CUSTOM, HereticalPreset.CUSTOM, custom = true),
        Setting("CUSTOM 2000 Hz 1.0 dB", 2000.0, 1.0, CrossfeedPreset.CUSTOM, HereticalPreset.CUSTOM, custom = true),
        Setting("CUSTOM 2000 Hz 15.0 dB", 2000.0, 15.0, CrossfeedPreset.CUSTOM, HereticalPreset.CUSTOM, custom = true),
        Setting("CUSTOM 1250 Hz 7.5 dB", 1250.0, 7.5, CrossfeedPreset.CUSTOM, HereticalPreset.CUSTOM, custom = true),
    )

    private val rates = intArrayOf(44_100, 96_000, 192_000)

    /** A named preset is handed an unrelated carried voicing, which it must ignore; Custom is handed its own numbers. */
    private fun Setting.carriedCut(): Int = if (custom) cutHz.roundToInt() else 1700
    private fun Setting.carriedTenths(): Int = if (custom) (feedDb * 10).roundToInt() else 125

    /** One lane: runs an interleaved stereo buffer in place through that lane's processor. */
    private class Lane(val name: String, val process: (Setting, Int, FloatArray) -> Unit)

    private val lanes = listOf(
        Lane("engine") { s, rate, buf ->
            CrossfeedProcessor(rate, s.engine, CrossfeedVoicing.of(s.carriedCut(), s.carriedTenths())).process(buf, buf.size)
        },
        Lane("heretical") { s, rate, buf ->
            HereticalProcessor(rate, s.heretical, HereticalVoicing.of(s.carriedCut(), s.carriedTenths())).process(buf, buf.size)
        },
    )

    // ---- sine measurement helpers ----

    /**
     * Steady-state result of a sine run: output amplitude of each channel and the in-phase component
     * (projection on the left-input sine) of each channel's output.
     */
    private class SineResult(val ampL: Double, val ampR: Double, val inPhaseL: Double, val inPhaseR: Double)

    /**
     * Runs [ampL] and [ampR] sines at [freqHz] (a multiple of 10 Hz) for 0.3 s of settling and a 0.1 s
     * measuring window holding a whole number of cycles. [rSign] flips the right channel.
     */
    private fun runSine(
        lane: Lane, s: Setting, rate: Int, freqHz: Double, ampL: Double, ampR: Double, rSign: Double = 1.0,
    ): SineResult {
        val settle = rate * 3 / 10
        val window = rate / 10
        val frames = settle + window
        val buf = FloatArray(frames * 2)
        for (n in 0 until frames) {
            val v = sin(2.0 * PI * freqHz * n / rate)
            buf[2 * n] = (ampL * v).toFloat()
            buf[2 * n + 1] = (rSign * ampR * v).toFloat()
        }
        lane.process(s, rate, buf)
        var sL = 0.0; var cL = 0.0; var sR = 0.0; var cR = 0.0
        for (n in settle until frames) {
            val sn = sin(2.0 * PI * freqHz * n / rate)
            val cs = cos(2.0 * PI * freqHz * n / rate)
            sL += buf[2 * n] * sn; cL += buf[2 * n] * cs
            sR += buf[2 * n + 1] * sn; cR += buf[2 * n + 1] * cs
        }
        val k = 2.0 / window
        return SineResult(
            ampL = k * sqrt(sL * sL + cL * cL),
            ampR = k * sqrt(sR * sR + cR * cR),
            inPhaseL = k * sL,
            inPhaseR = k * sR,
        )
    }

    private fun dc(lane: Lane, s: Setting, rate: Int, l: Float, r: Float): Pair<Double, Double> {
        val frames = rate // one second; the slowest pole (192 kHz, 650 Hz) has settled by far
        val buf = FloatArray(frames * 2)
        for (n in 0 until frames) { buf[2 * n] = l; buf[2 * n + 1] = r }
        lane.process(s, rate, buf)
        return Pair(buf[2 * (frames - 1)].toDouble(), buf[2 * (frames - 1) + 1].toDouble())
    }

    // ---- tests ----

    /**
     * TA1 (what tested): For both lanes, three presets and 44.1/96/192 kHz, feeds a left impulse, a right
     *   impulse and 2000 frames of seeded stereo noise through the production processor and compares
     *   every output sample with the Bs2bReference recursion (tolerance 2e-6, float rounding).
     *
     * TA2 (user-observable): Every crossfeed setting produces the sound the reference crossfeed defines,
     *   at any session rate and on either playback path: bass blended to the far ear, highs kept at the
     *   near ear, centre content in place.
     *
     * TA3 (semantics): Preserves the processor's coefficients equalling the libbs2b init() derivation,
     *   and the two lanes' processors producing equal samples for equal presets.
     */
    @Test
    fun `output samples equal the reference recursion in both lanes at every preset and rate`() {
        val rng = java.util.Random(0x6252B2L)
        val noise = FloatArray(4000) { (rng.nextDouble() * 1.6 - 0.8).toFloat() }
        val impulseL = FloatArray(1024).also { it[0] = 1.0f }
        val impulseR = FloatArray(1024).also { it[1] = 1.0f }
        val inputs = listOf("left impulse" to impulseL, "right impulse" to impulseR, "noise" to noise)
        for (lane in lanes) for (s in settings) for (rate in rates) for ((label, input) in inputs) {
            val actual = input.copyOf()
            lane.process(s, rate, actual)
            val expected = Bs2bReference.Filter(s.cutHz, s.feedDb, rate).run(input)
            var worst = 0.0
            for (i in actual.indices) worst = max(worst, abs(actual[i] - expected[i]))
            assertTrue(
                "${lane.name} ${s.name} @$rate $label: worst sample error $worst exceeds 2e-6",
                worst < 2e-6,
            )
        }
    }

    /**
     * TA1 (what tested): For both lanes, three presets and 44.1/96/192 kHz, feeds DC hard-panned left and
     *   asserts near-ear output divided by far-ear output equals the feed figure in dB (within 0.01 dB);
     *   repeats with a 40 Hz sine (within 0.1 dB), and checks the far ear's 40 Hz amplitude and the
     *   near ear's against the reference's closed-form response.
     *
     * TA2 (user-observable): A bass note panned hard to one side is heard in the other ear exactly
     *   as many dB quieter as the setting says (9.5, 6.0 and 4.5 dB), so the figure the settings name is
     *   the separation the listener gets.
     *
     * TA3 (semantics): Preserves the libbs2b definition of the feed level as the near-minus-far bass
     *   level (the fault was a far channel kept at full level and a near channel inverted).
     */
    @Test
    fun `near minus far bass level equals the feed figure`() {
        for (lane in lanes) for (s in settings) for (rate in rates) {
            val (near, far) = dc(lane, s, rate, 1.0f, 0.0f)
            assertEquals(
                "${lane.name} ${s.name} @$rate DC near-minus-far dB",
                s.feedDb, Bs2bReference.db(near / far), 0.01,
            )
            val sine = runSine(lane, s, rate, 40.0, 0.5, 0.0)
            assertEquals(
                "${lane.name} ${s.name} @$rate 40 Hz near-minus-far dB",
                s.feedDb, Bs2bReference.db(sine.ampL / sine.ampR), 0.1,
            )
            val ref = Bs2bReference.magnitudes(s.cutHz, s.feedDb, rate, 40.0)
            assertEquals("${lane.name} ${s.name} @$rate 40 Hz near", 0.5 * ref.near, sine.ampL, 2e-3)
            assertEquals("${lane.name} ${s.name} @$rate 40 Hz far", 0.5 * ref.far, sine.ampR, 2e-3)
        }
    }

    /**
     * TA1 (what tested): For both lanes, three presets and 44.1/96/192 kHz, drives bass hard left (DC and a
     *   100 Hz sine) and asserts the right (far) output has the same sign as the left input: positive at DC,
     *   and for the sine an in-phase component at least 95 percent of its amplitude and positive.
     *
     * TA2 (user-observable): Hard-panned bass reaches the other ear in phase, blended in. It does not
     *   arrive inverted (which would make the bass hollow and unplaceable on headphones).
     *
     * TA3 (semantics): Preserves the libbs2b signal flow: the opposite channel's lowpass is ADDED to the
     *   direct channel's highboost, as the libbs2b derivation defines; the shipped fault inverted the near ear's bass.
     */
    @Test
    fun `hard panned bass reaches the far ear in phase`() {
        for (lane in lanes) for (s in settings) for (rate in rates) {
            val (near, far) = dc(lane, s, rate, 1.0f, 0.0f)
            assertTrue("${lane.name} ${s.name} @$rate far-ear DC must be positive, got $far", far > 0.0)
            assertTrue("${lane.name} ${s.name} @$rate near-ear DC must be positive, got $near", near > 0.0)
            val sine = runSine(lane, s, rate, 100.0, 0.5, 0.0)
            assertTrue(
                "${lane.name} ${s.name} @$rate 100 Hz far ear not in phase: in-phase ${sine.inPhaseR} of ${sine.ampR}",
                sine.inPhaseR > 0.0 && sine.inPhaseR >= 0.95 * sine.ampR,
            )
            assertTrue(
                "${lane.name} ${s.name} @$rate 100 Hz near ear not in phase: in-phase ${sine.inPhaseL} of ${sine.ampL}",
                sine.inPhaseL > 0.0 && sine.inPhaseL >= 0.95 * sine.ampL,
            )
        }
    }

    /**
     * TA1 (what tested): For both lanes and 44.1/96/192 kHz, measures the far-ear level of hard-left
     *   bass (DC and a 300 Hz sine) at all three presets and asserts it rises from Subtle (LOW) to Natural
     *   (MEDIUM) to Strong (HIGH), and that the near-minus-far gap shrinks in the same order.
     *
     * TA2 (user-observable): Strong is the strongest crossfeed and Subtle the mildest: stepping the
     *   preset up always moves more of the bass to the other ear.
     *
     * TA3 (semantics): Preserves the preset labels' meaning (Subtle mildest, Strong strongest) with the
     *   libbs2b rule that a larger feed figure is a weaker crossfeed.
     */
    @Test
    fun `Strong is the strongest crossfeed and Subtle the mildest`() {
        for (lane in lanes) for (rate in rates) {
            val farDc = settings.map { dc(lane, it, rate, 1.0f, 0.0f).second }
            val far300 = settings.map { runSine(lane, it, rate, 300.0, 0.5, 0.0).ampR }
            val gap300 = settings.map {
                val r = runSine(lane, it, rate, 300.0, 0.5, 0.0)
                Bs2bReference.db(r.ampL / r.ampR)
            }
            assertTrue("${lane.name} @$rate far-ear DC must rise Subtle < Natural < Strong: $farDc",
                farDc[0] < farDc[1] && farDc[1] < farDc[2])
            assertTrue("${lane.name} @$rate far-ear 300 Hz must rise Subtle < Natural < Strong: $far300",
                far300[0] < far300[1] && far300[1] < far300[2])
            assertTrue("${lane.name} @$rate near-minus-far gap must shrink Subtle > Natural > Strong: $gap300",
                gap300[0] > gap300[1] && gap300[1] > gap300[2])
        }
    }

    /**
     * TA1 (what tested): For both lanes, three presets and 44.1/96/192 kHz, feeds identical left and right
     *   sines (100 Hz, 1 kHz, 5 kHz) and asserts each output channel's amplitude is within 2 dB of the
     *   input's and equals the reference's closed-form centre response within 0.05 dB.
     *
     * TA2 (user-observable): Centre content (vocals, kick, bass guitar mixed to the middle) keeps its
     *   level within 2 dB when crossfeed is on, at every preset; turning crossfeed on does not make
     *   the middle of the mix drop out.
     *
     * TA3 (semantics): Preserves the libbs2b output normalisation (1 / (1 - G_hi + G_lo)) that keeps
     *   centre level near unity, and the declared guarantee that centre holds within 2 dB at the presets.
     */
    @Test
    fun `centre content stays within two dB at every preset`() {
        for (lane in lanes) for (s in settings) for (rate in rates) {
            for (freq in doubleArrayOf(100.0, 1000.0, 5000.0)) {
                val r = runSine(lane, s, rate, freq, 0.5, 0.5)
                val ref = Bs2bReference.magnitudes(s.cutHz, s.feedDb, rate, freq)
                for ((ch, amp) in listOf("L" to r.ampL, "R" to r.ampR)) {
                    val gainDb = Bs2bReference.db(amp / 0.5)
                    assertTrue(
                        "${lane.name} ${s.name} @$rate ${freq.toInt()} Hz $ch centre level $gainDb dB outside 2 dB",
                        abs(gainDb) <= 2.0,
                    )
                    assertEquals(
                        "${lane.name} ${s.name} @$rate ${freq.toInt()} Hz $ch against the reference centre response",
                        Bs2bReference.db(ref.centre), gainDb, 0.05,
                    )
                }
            }
        }
    }

    /**
     * TA1 (what tested): For both lanes, the four corners of the Custom range plus an interior voicing, at
     *   44.1/96/192 kHz, feeds a left impulse, a right impulse and seeded noise through the processor built
     *   as Custom and compares every output sample with the Bs2bReference recursion over the same two
     *   plain numbers (tolerance 2e-6).
     *
     * TA2 (user-observable): Whatever cut and separation the listener dials into Custom, including the
     *   extremes of both sliders, the sound is the crossfeed those two numbers define, at any session rate.
     *
     * TA3 (semantics): Preserves the processor's coefficients equalling the libbs2b init() derivation over the
     *   whole Custom range, and the two lanes agreeing with the one reference.
     */
    @Test
    fun `custom voicings equal the reference recursion at the range corners in both lanes`() {
        val rng = java.util.Random(0x6252B3L)
        val noise = FloatArray(4000) { (rng.nextDouble() * 1.6 - 0.8).toFloat() }
        val impulseL = FloatArray(1024).also { it[0] = 1.0f }
        val impulseR = FloatArray(1024).also { it[1] = 1.0f }
        val inputs = listOf("left impulse" to impulseL, "right impulse" to impulseR, "noise" to noise)
        for (lane in lanes) for (s in customSettings) for (rate in rates) for ((label, input) in inputs) {
            val actual = input.copyOf()
            lane.process(s, rate, actual)
            val expected = Bs2bReference.Filter(s.cutHz, s.feedDb, rate).run(input)
            var worst = 0.0
            for (i in actual.indices) worst = max(worst, abs(actual[i] - expected[i]))
            assertTrue(
                "${lane.name} ${s.name} @$rate $label: worst sample error $worst exceeds 2e-6",
                worst < 2e-6,
            )
        }
    }

    /**
     * TA1 (what tested): For both lanes, the Custom corners and interior voicing at 44.1/96/192 kHz, feeds DC
     *   hard-panned left and asserts the far output is positive and near divided by far equals the feed
     *   figure in dB (within 0.01 dB); then a 40 Hz hard-left sine's near and far amplitudes are held to the
     *   reference's closed-form magnitudes (within 2e-3).
     *
     * TA2 (user-observable): The separation slider means what it says: a bass note panned to one side is
     *   heard in the other ear exactly that many dB quieter, from 1.0 dB to 15.0 dB, and in phase.
     *
     * TA3 (semantics): Preserves the libbs2b definition of the feed level as the near-minus-far bass level
     *   over the whole range the Custom sliders can reach.
     */
    @Test
    fun `custom near minus far bass level equals the chosen figure at the corners`() {
        for (lane in lanes) for (s in customSettings) for (rate in rates) {
            val (near, far) = dc(lane, s, rate, 1.0f, 0.0f)
            assertTrue("${lane.name} ${s.name} @$rate far-ear DC must be positive, got $far", far > 0.0)
            assertEquals(
                "${lane.name} ${s.name} @$rate DC near-minus-far dB",
                s.feedDb, Bs2bReference.db(near / far), 0.01,
            )
            val sine = runSine(lane, s, rate, 40.0, 0.5, 0.0)
            val ref = Bs2bReference.magnitudes(s.cutHz, s.feedDb, rate, 40.0)
            assertEquals("${lane.name} ${s.name} @$rate 40 Hz near", 0.5 * ref.near, sine.ampL, 2e-3)
            assertEquals("${lane.name} ${s.name} @$rate 40 Hz far", 0.5 * ref.far, sine.ampR, 2e-3)
        }
    }

    /**
     * TA1 (what tested): For both lanes, the Custom corners and interior voicing at 44.1/96/192 kHz, feeds
     *   identical left and right sines (100 Hz, 1 kHz, 5 kHz) and asserts each output channel's level equals
     *   the reference's closed-form centre response (within 0.05 dB).
     *
     * TA2 (user-observable): Centre content keeps exactly the level the reference gives it under the
     *   listener's own numbers; the declared exception (a high-frequency drop beyond 2 dB at the weakest
     *   separations) is the reference's own and no larger.
     *
     * TA3 (semantics): Preserves the libbs2b output normalisation over the whole Custom range; the 2 dB
     *   centre bound is claimed for the three presets only (see the preset test above), not asserted here.
     */
    @Test
    fun `custom centre response equals the reference at the corners`() {
        for (lane in lanes) for (s in customSettings) for (rate in rates) {
            for (freq in doubleArrayOf(100.0, 1000.0, 5000.0)) {
                val r = runSine(lane, s, rate, freq, 0.5, 0.5)
                val ref = Bs2bReference.magnitudes(s.cutHz, s.feedDb, rate, freq)
                for ((ch, amp) in listOf("L" to r.ampL, "R" to r.ampR)) {
                    assertEquals(
                        "${lane.name} ${s.name} @$rate ${freq.toInt()} Hz $ch against the reference centre response",
                        Bs2bReference.db(ref.centre), Bs2bReference.db(amp / 0.5), 0.05,
                    )
                }
            }
        }
    }
}
