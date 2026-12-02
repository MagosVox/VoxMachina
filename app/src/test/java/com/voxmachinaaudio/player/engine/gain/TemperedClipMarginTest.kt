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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisher
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisherTest
import com.voxmachinaaudio.player.engine.tempered.temperedCeilingMarginDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.math.pow

/**
 * Rite of the Basshead's Benediction G4, item 11b (the clip margin, "Margin (Recommended)"), the USB lane's cross-family tier-3 margin.
 *
 * TA1:
 * - [TemperedResolution.crossFamilyCeilingMarginDb] is hand-figured: +0.248 dB at notch 10 (`t = 10^(3/20) - 1 = 0.4125`, `e = 10^(0.9/20) - 1.01 = 0.0992`,
 *   `20 log10(1 + e t / (1 + t))`), +0.03 dB at notch 1, exactly 0 at notch 0;
 * - the resolver carries it only for a tier-3 stage (k above 0) resampled ACROSS the 44.1 and 48 kHz ladders: 0 within one family, with no known session rate, at
 *   k = 0 (no shaping tier), and no Tempered result at notch 0;
 * - [temperedCeilingMarginDb] reads 0 for identity and null; the pad (`LoudnessLevel.marginDb`, [appliedNormalization]'s `padDb`) lowers the DIGITAL applied level on every outcome, never the ceiling (G4 cure, ruling 4);
 *   HARDWARE ignores it;
 * - the pair on the wire, [appliedNormalization]'s display and the readers (`loudnessLinear`, `effectiveNormalization`, the displayed level) read ONE padded value.
 *
 * TA2: a boost to the file's ceiling on the digital stream lands the stage's possible overshoot (up to +0.248 dB over the file's peak) below 0 dBFS; within one family
 * and for HARDWARE nothing changes.
 * TA3: execution doc §5.5a 11b; `known_issue_tier3_cross_family_follower_grid` (the cross-family drift, 0.9 dB); Returned Level L2/L3/L5.
 */
class TemperedClipMarginTest {

    private val tiers = TemperedPublisher.TIERS
    private val row get() = TemperedPublisherTest.SCANNED

    private fun lin(db: Double) = 10.0.pow(db / 20.0)

    /** The hand figure: `20 log10(1 + e t / (1 + t))`, t = 10^(C/20) - 1, e = 10^(0.9/20) - 1.01. */
    private fun handMargin(notch: Int): Double {
        val c = 3.0 * notch / 10.0
        val t = lin(c) - 1.0
        val e = lin(0.9) - 1.01
        return 20.0 * log10(1.0 + e * t / (1.0 + t))
    }

    @Test
    fun `the margin is the hand figure, plus 0_248 dB at notch 10, 0_03 dB at notch 1 and 0 at notch 0`() {
        assertEquals("the stated full-slider cost is 3 dB", 3.0, TemperedConstants.SHAPING_COST_FULL_DB, 0.0)
        assertEquals(0.248, TemperedResolution.crossFamilyCeilingMarginDb(10), 0.001)
        assertEquals(0.029, TemperedResolution.crossFamilyCeilingMarginDb(1), 0.001)
        assertEquals(0.0, TemperedResolution.crossFamilyCeilingMarginDb(0), 0.0)
        for (n in 0..10) assertEquals("notch $n", handMargin(n), TemperedResolution.crossFamilyCeilingMarginDb(n), 1e-9)
        for (n in 1..10) assertTrue("monotone at notch $n", TemperedResolution.crossFamilyCeilingMarginDb(n) > TemperedResolution.crossFamilyCeilingMarginDb(n - 1))
    }

    private fun tempered(notch: Int, session: Int?, tierSet: Set<TemperedTier> = tiers) =
        TemperedResolution.resolve(row, notch, FidelityPolicy.SOURCE_MATCHING, tierSet, session) as TemperedResolution.Tempered

    @Test
    fun `the resolution carries the margin across families at tier 3 and is 0 everywhere else`() {
        assertEquals("the fixture is scanned at 48 kHz", 48_000, row.scanSampleRateHz)
        val crossDown = tempered(10, 44_100)
        assertTrue("tier 3 is in force (k above 0)", crossDown.shapingGain > 0.0)
        assertEquals("48 kHz scan, 44.1 kHz session: across the ladders", TemperedResolution.crossFamilyCeilingMarginDb(10), crossDown.crossFamilyMarginDb, 0.0)
        assertEquals("88.2 kHz session is the 44.1 family", TemperedResolution.crossFamilyCeilingMarginDb(10), tempered(10, 88_200).crossFamilyMarginDb, 0.0)
        // The fixture row's low band sits above the lowest notches' targets (lift only, untouched): the lowest notch that tempers it carries its own, smaller margin.
        val lowest = (1..10).first { TemperedResolution.resolve(row, it, FidelityPolicy.SOURCE_MATCHING, tiers, 44_100) is TemperedResolution.Tempered }
        val atLowest = tempered(lowest, 44_100)
        assertTrue("notch $lowest tempers with tier 3", atLowest.shapingGain > 0.0)
        assertEquals("notch $lowest across families", TemperedResolution.crossFamilyCeilingMarginDb(lowest), atLowest.crossFamilyMarginDb, 0.0)
        assertTrue("a lower notch carries a smaller margin", lowest == 10 || atLowest.crossFamilyMarginDb < crossDown.crossFamilyMarginDb)
        println("TemperedClipMarginTest: fixture row first tempers at notch $lowest (margin ${atLowest.crossFamilyMarginDb} dB)")
        // within one family
        for (rate in intArrayOf(48_000, 96_000, 192_000, 384_000, 32_000, 16_000)) assertEquals("48 kHz family $rate", 0.0, tempered(10, rate).crossFamilyMarginDb, 0.0)
        // no session rate known (the DSD launch's resolvability read)
        assertEquals(0.0, tempered(10, null).crossFamilyMarginDb, 0.0)
        // k = 0: no shaping tier
        val noShaping = tempered(10, 44_100, setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS))
        assertEquals(0.0, noShaping.shapingGain, 0.0)
        assertEquals(0.0, noShaping.crossFamilyMarginDb, 0.0)
        assertEquals(0.0, tempered(10, 44_100, setOf(TemperedTier.LIFT)).crossFamilyMarginDb, 0.0)
        // notch 0: nothing runs
        val zero = TemperedResolution.resolve(row, 0, FidelityPolicy.SOURCE_MATCHING, tiers, 44_100)
        assertTrue(zero is TemperedResolution.Identity)
        assertEquals(0f, temperedCeilingMarginDb(zero), 0f)
    }

    @Test
    fun `the margin travels through temperedCeilingMarginDb, 0 for identity and a failed join`() {
        assertEquals(0.248f, temperedCeilingMarginDb(tempered(10, 44_100)), 0.001f)
        assertEquals(0f, temperedCeilingMarginDb(tempered(10, 48_000)), 0f)
        assertEquals(0f, temperedCeilingMarginDb(null), 0f)
        assertEquals(0f, temperedCeilingMarginDb(TemperedResolution.Identity(com.voxmachinaaudio.player.data.loudness.IdentityReason.NOT_MEASURED)), 0f)
    }

    /**
     * G4 cure (ruling 4, "Pad every arm"): the pad lowers the DIGITAL applied level on EVERY outcome after the law's own bound is formed, never the ceiling, and
     * HARDWARE ignores it. Hand-figures at pad 0.248 dB, lever 0 dB: a boost held at its ceiling (want 6, credit 3, ceiling 1): min(9, 1) - 0.248 = 0.752; a boost the
     * ceiling does not hold (want 2, ceiling 3): min(2, 3) - 0.248 = 1.752; a cut (-6): -6.248; a SafeDuck-like want (-3): -3.248. The returned level is unchanged.
     */
    @Test
    fun `the pad lowers the DIGITAL applied level on every outcome, never the ceiling, and HARDWARE ignores it`() {
        val pad = 0.248f
        fun digital(want: Float, credit: Float, ceiling: Float, peakValid: Boolean = true, p: Float = pad) =
            appliedNormalization(RgSink.DIGITAL, want, credit, ceiling, peakValid, 0f, null, padDb = p)
        assertEquals(0.752f, digital(6f, 3f, 1f).appliedDb, 1e-5f)
        assertEquals(1.752f, digital(2f, 0f, 3f).appliedDb, 1e-5f)
        assertEquals(-6.248f, digital(-6f, 0f, NO_CEILING_DB).appliedDb, 1e-5f)
        assertEquals(-3.248f, digital(-3f, 0f, 0f, peakValid = false).appliedDb, 1e-5f)
        assertEquals("the limit named is the law's, not the pad's", NormalizationLimit.PEAK_CEILING, digital(6f, 3f, 1f).limit)
        assertEquals("a boost the ceiling does not hold names no limit", NormalizationLimit.NONE, digital(2f, 0f, 3f).limit)
        assertEquals("returned level: both sides carry the pad", digital(6f, 3f, 10f, p = 0f).returnedDb, digital(6f, 3f, 10f).returnedDb, 1e-5f)
        // HARDWARE: the file's ceiling does not apply, and the pad is DIGITAL only.
        val hwPadded = appliedNormalization(RgSink.HARDWARE, 6f, 3f, 1f, true, 0f, null, padDb = pad)
        val hwBare = appliedNormalization(RgSink.HARDWARE, 6f, 3f, 1f, true, 0f, null)
        assertEquals(hwBare.appliedDb, hwPadded.appliedDb, 0f)
    }

    private fun controller(): GainController = GainController(
        dvcEnabled = { true },
        onGainChanged = { _, _ -> },
        onNormalizationChanged = { _, _ -> },
    ).also {
        it.setNormalizationSource(NormalizationSource.LOUDNESS)
        it.setRgSink(RgSink.DIGITAL)
    }

    /**
     * TA1: the one value. want +6, credit +3, file ceiling +1 dB (TP -1), pad 0.248: the applied level is 0.752 dB on every read: the wire pair (factor and finite ceiling both
     * scaled by 10^(-pad/20), so the native min is the unpadded min lowered by the pad), the DIGITAL display, `loudnessLinear`, `effectiveNormalization`; at pad 0 it is 1.0 dB.
     */
    @Test
    fun `the pair, the display and the readers read one padded value`() {
        for (margin in listOf(0f, 0.248f)) {
            val gc = controller()
            gc.setLoudnessLevel(LoudnessLevel(7L, 6f, 0f, 1f, peakValid = true, creditable = true), margin = { margin }, credit = { 3f })
            val appliedDb = 1f - margin
            val pair = gc.effectiveNormalizationPair()
            assertEquals("the pair's factor is want + credit, padded", lin(9.0 - margin).toFloat(), pair.factor, 1e-6f)
            assertEquals("margin $margin: the wire ceiling is the file's, padded", lin(1.0 - margin).toFloat(), pair.ceiling, 1e-6f)
            val native = minOf(pair.factor, pair.ceiling)
            val shown = gc.liveAppliedNormalization(RgSink.DIGITAL, null)
            assertEquals("the display's applied level is the native min", 20.0 * log10(native.toDouble()), shown.appliedDb.toDouble(), 1e-4)
            assertEquals(appliedDb, shown.appliedDb, 1e-5f)
            assertEquals(NormalizationLimit.PEAK_CEILING, shown.limit)
            assertEquals("the loudness linear", native, gc.loudnessLinear, 1e-6f)
            assertEquals("the applied scalar", native, gc.effectiveNormalization(), 1e-6f)
            assertEquals("the displayed level", appliedDb, gc.displayedLoudnessApplied(null).appliedDb, 1e-5f)
        }
    }

    @Test
    fun `a cut carries the pad on the wire too, with no ceiling`() {
        val gc = controller()
        gc.setLoudnessLevel(LoudnessLevel(7L, -6f, 0f, 1f, peakValid = true, creditable = true), margin = { 0.248f })
        val pair = gc.effectiveNormalizationPair()
        assertEquals(lin(-6.248).toFloat(), pair.factor, 1e-6f)
        assertEquals("a cut has no ceiling", NO_CEILING_DB, pair.ceiling, 0f)
        assertEquals(-6.248f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-5f)
    }

    @Test
    fun `a no-valid-peak level keeps its 0 dB ceiling, padded, on the wire`() {
        val gc = controller()
        gc.setLoudnessLevel(LoudnessLevel(7L, 6f, 0f, 0f, peakValid = false, creditable = true), margin = { 0.248f }, credit = { 3f })
        assertEquals(lin(-0.248).toFloat(), gc.effectiveNormalizationPair().ceiling, 1e-6f)
        assertEquals("no boost is granted; the pad still applies", -0.248f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-5f)
    }

    /** TA1: the pad re-credits with the credit at a reset site (`setLoudnessCredit`), and only for the track whose level is held. */
    @Test
    fun `a reset site re-credits the pad beside the credit`() {
        val gc = controller()
        gc.setLoudnessLevel(LoudnessLevel(7L, 6f, 0f, 1f, true, true), margin = { 0.248f }, credit = { 3f })
        assertTrue("a pad-only change is a change", gc.setLoudnessCredit(7L, 3f, 0f))
        assertEquals(1f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-5f)
        assertTrue(gc.setLoudnessCredit(7L, 3f, 0.248f))
        assertEquals(1f - 0.248f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-5f)
        assertEquals("the same pair again is no change", false, gc.setLoudnessCredit(7L, 3f, 0.248f))
        assertEquals("another track's reset leaves it alone", false, gc.setLoudnessCredit(8L, 0f, 0f))
    }

    @Test
    fun `a level that is not creditable carries the pad but no credit`() {
        val gc = controller()
        gc.setLoudnessLevel(LoudnessLevel(7L, 6f, 0f, 1f, true, creditable = false), margin = { 0.248f }, credit = { 3f })
        assertEquals("no credit: the want alone", 6f, gc.loudnessDb, 0f)
        assertEquals("the pad applies on every outcome: min(6, 1) - 0.248", 1f - 0.248f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-5f)
    }
}
