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

import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.Collections
import kotlin.math.log10
import kotlin.math.pow

/**
 * Rite of the Returned Level, G2 (the native digital limit): the Kotlin half of the factor-and-ceiling unit, by behaviour.
 *
 * TA1: [appliedNormalization]'s DIGITAL arm against the native law `min(total, ceilingDb - 20 log10(leverMax))` (lever 1 the
 *   bare ceiling, lever 0 no division, a non-boost unbounded, the -24 LUFS / -1 dBTP example at -10 dB and at 0 dB);
 *   [GainController.effectiveNormalizationPair] over its whole table; the pair travelling as ONE value from the controller
 *   through the channel lambda, through the session cache; a sink flip and a source flip re-pushing the pair; the readers
 *   (readout, Legible Gain, the card, the loudness linear) equalling the DIGITAL arm at a non-unity lever.
 * TA2: a boost held at the file's true peak at full volume is granted whole once the listener has lowered the volume enough
 *   to leave room, and a cut or quiet track is never touched; a sink or source flip never leaves an uncapped DIGITAL factor
 *   on the wire without its ceiling beside it (I6).
 * TA3: lock L2, L3, L4, L5; invariants I3, I5, I6. The native side of the same law is the device gtest (the parity table there
 *   hard-codes values from this same formula).
 */
class GainControllerReturnedLevelG2Test {

    private data class Push(val pair: NormalizationPair, val write: NormalizationWrite)

    private val pushes = Collections.synchronizedList(mutableListOf<Push>())
    private var dvcOn = true

    private fun controller() = GainController(
        dvcEnabled = { dvcOn },
        onGainChanged = { _, _ -> },
        onNormalizationChanged = { p, w -> pushes.add(Push(p, w)) },
    )

    private fun lin(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    private fun digital(total: Float, ceilingDb: Float, peakValid: Boolean, lever: Float) =
        appliedNormalization(RgSink.DIGITAL, total, 0f, ceilingDb, peakValid, 0f, null, lever)

    // ---- the DIGITAL arm ----

    @Test
    fun `DIGITAL arm - lever 1 is the bare ceiling, a lowered lever grants the room, lever 0 has no division`() {
        assertEquals("lever 1: held at the bare ceiling", 3f, digital(8f, 3f, true, 1f).appliedDb, 0f)
        val lever = lin(-10.0)
        assertEquals("lever -10 dB: ceiling + 10 dB = 13 dB room, the 8 dB want is whole", 8f, digital(8f, 3f, true, lever).appliedDb, 0f)
        val atLever = digital(20f, 3f, true, lever)
        assertEquals("the want beyond the room is held at ceiling - leverDb = 13 dB", 13f, atLever.appliedDb, 1e-3f)
        assertEquals(NormalizationLimit.PEAK_CEILING, atLever.limit)
        val muted = digital(8f, 3f, true, 0f)
        assertEquals("lever 0: no division, the bare ceiling (finite)", 3f, muted.appliedDb, 0f)
        assertTrue(muted.appliedDb.isFinite())
    }

    @Test
    fun `DIGITAL arm - a total that is not a boost is unbounded at any lever`() {
        for (lever in listOf(1f, 0.5f, 0.01f, 0f)) {
            assertEquals("cut at lever $lever", -6f, digital(-6f, -3f, true, lever).appliedDb, 0f)
            assertEquals("zero at lever $lever", 0f, digital(0f, -3f, true, lever).appliedDb, 0f)
        }
    }

    @Test
    fun `DIGITAL arm - the -24 LUFS and -1 dBTP track at volume -10 dB gets its full want, at 0 dB is held at the ceiling`() {
        // want = -18 - (-24) = +6 dB; BassPrint credit +2 dB; file true peak -1 dBTP so the ceiling is +1 dB.
        val atMinus10 = appliedNormalization(RgSink.DIGITAL, 6f, 2f, 1f, true, -10f, null, lin(-10.0))
        assertEquals("at -10 dB the room (1 + 10 = 11 dB) holds the whole 8 dB", 8f, atMinus10.appliedDb, 0f)
        assertEquals(NormalizationLimit.NONE, atMinus10.limit)
        assertEquals("and all of the credit reaches the listener", 2f, atMinus10.returnedDb, 1e-6f)
        val atZero = appliedNormalization(RgSink.DIGITAL, 6f, 2f, 1f, true, 0f, null, 1f)
        assertEquals("at 0 dB the 8 dB is held at the +1 dB ceiling", 1f, atZero.appliedDb, 0f)
        assertEquals(NormalizationLimit.PEAK_CEILING, atZero.limit)
        assertEquals("without credit the want alone (6 dB) is held at 1 dB too, so none of the credit was returned", 0f, atZero.returnedDb, 1e-6f)
    }

    // ---- the pair table ----

    private fun measured(want: Float, credit: Float, ceilingDb: Float, peakValid: Boolean) =
        LoudnessLevel(3L, want, credit, ceilingDb, peakValid, false)

    @Test
    fun `pair table - DIGITAL with DVC, LOUDNESS boost with a peak carries the unbounded factor and the ceiling 10^(-TP over 20)`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setLoudnessLevel(measured(8f, 0f, 1f, true))   // true peak -1 dBTP: ceiling +1 dB
        val pair = gc.effectiveNormalizationPair()
        assertEquals(lin(8.0), pair.factor, 0f)
        assertEquals(lin(1.0), pair.ceiling, 0f)
        assertEquals("the locked read is the same pair", pair, gc.effectiveNormalizationPairLocked())
    }

    @Test
    fun `pair table - a boost with no valid peak carries ceiling 1_0 and the factor stays unbounded`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setLoudnessLevel(measured(8f, 0f, 0f, false))
        assertEquals(NormalizationPair(lin(8.0), 1.0f), gc.effectiveNormalizationPair())
    }

    @Test
    fun `pair table - a cut carries FLT_MAX, not a ceiling`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setLoudnessLevel(measured(-6f, 0f, 1f, true))
        assertEquals(NormalizationPair(lin(-6.0), Float.MAX_VALUE), gc.effectiveNormalizationPair())
        gc.setLoudnessLevel(LoudnessLevel(3L, -6f, 0f, 1f, true, true)) { 4f }   // want + credit = -2: still not a boost
        assertEquals(NormalizationPair(lin(-2.0), Float.MAX_VALUE), gc.effectiveNormalizationPair())
    }

    @Test
    fun `pair table - REPLAYGAIN is (rg, FLT_MAX)`() {
        val gc = controller()
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(lin(-4.0))
        assertEquals(NormalizationPair(lin(-4.0), Float.MAX_VALUE), gc.effectiveNormalizationPair())
    }

    @Test
    fun `pair table - NONE, DVC off and HARDWARE are UNITY`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setLoudnessLevel(measured(8f, 0f, 1f, true))
        gc.setNormalizationSource(NormalizationSource.NONE)
        assertEquals("NONE", NormalizationPair.UNITY, gc.effectiveNormalizationPair())
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        dvcOn = false
        assertEquals("DVC off", NormalizationPair.UNITY, gc.effectiveNormalizationPair())
        dvcOn = true
        gc.setRgSink(RgSink.HARDWARE)
        assertEquals("HARDWARE", NormalizationPair.UNITY, gc.effectiveNormalizationPair())
        assertEquals("UNITY is factor 1 and the sentinel", NormalizationPair(1.0f, Float.MAX_VALUE), NormalizationPair.UNITY)
    }

    // ---- the carriers: the pair moves as one ----

    @Test
    fun `the controller pushes the pair as one value through the channel lambda, never a factor alone`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.DIGITAL)
        pushes.clear()
        gc.setLoudnessLevel(measured(8f, 0f, 1f, true))
        val push = pushes.last()
        assertEquals(gc.effectiveNormalizationPair(), push.pair)
        assertEquals(NormalizationPair(lin(8.0), lin(1.0)), push.pair)
        assertTrue("the pair is unbounded: the native side forms the min against the lever", push.pair.factor > push.pair.ceiling)
        gc.setDigitalVolumeDb(-10f)
        assertEquals("a volume move never rewrites the pair's content", NormalizationPair(lin(8.0), lin(1.0)), gc.effectiveNormalizationPair())
    }

    @Test
    fun `the session caches the pair whole for every write kind, for the open-time re-push`() {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }
        val unsafe = field.get(null) as Unsafe
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        for (write in NormalizationWrite.values()) {
            val pair = NormalizationPair(lin(5.0), lin(1.5))
            session.setNativeNormalization(pair, write)     // no native sink on this instance: the cache is the whole effect
            assertSame("$write caches the pair itself, factor and ceiling together", pair, session.pendingNormalization)
        }
        session.setNativeNormalization(NormalizationPair.UNITY, NormalizationWrite.LIVE)
        assertEquals(NormalizationPair.UNITY, session.pendingNormalization)
    }

    @Test
    fun `I6 a sink flip and a source flip each re-push the pair, an uncapped DIGITAL factor never without its ceiling`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setLoudnessLevel(measured(8f, 0f, 1f, true))
        assertEquals(NormalizationPair.UNITY, pushes.last().pair)

        pushes.clear()
        gc.setRgSink(RgSink.DIGITAL)
        assertEquals("the sink flip re-pushes", 1, pushes.size)
        assertEquals(NormalizationPair(lin(8.0), lin(1.0)), pushes.single().pair)

        pushes.clear()
        gc.setNormalizationSource(NormalizationSource.NONE)
        assertEquals(NormalizationPair.UNITY, pushes.last().pair)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        assertEquals("the source flip back re-pushes both halves", NormalizationPair(lin(8.0), lin(1.0)), pushes.last().pair)

        pushes.clear()
        gc.setRgSink(RgSink.HARDWARE)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.NONE)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        assertTrue(pushes.isNotEmpty())
        assertTrue(
            "every push either is not a boost, or has the finite ceiling beside the factor",
            pushes.all { it.pair.factor <= 1.0f || it.pair.ceiling < Float.MAX_VALUE },
        )
    }

    // ---- I3 / I5 ----

    @Test
    fun `I3 with a unity lever the applied scalar is the old capped level bit for bit, and min(factor, ceiling) is the same value`() {
        for (want in listOf(-9f, -1f, 0.5f, 3f, 8f, 17f)) {
            for (ceilingDb in listOf(0f, 0.7f, 3f, 6f)) {
                val gc = controller()
                gc.setNormalizationSource(NormalizationSource.LOUDNESS)
                gc.setRgSink(RgSink.DIGITAL)
                gc.setLoudnessLevel(measured(want, 0f, ceilingDb, true))
                val oldDb = if (want <= 0f) want else minOf(want, ceilingDb)
                val old = lin(oldDb.toDouble())
                assertEquals("applied want=$want ceil=$ceilingDb", old.toRawBits(), gc.effectiveNormalization().toRawBits())
                assertEquals("loudnessLinear want=$want ceil=$ceilingDb", old.toRawBits(), gc.loudnessLinear.toRawBits())
                if (want > 0f) {
                    val pair = gc.effectiveNormalizationPair()
                    assertEquals("min(factor, ceiling) want=$want ceil=$ceilingDb", old.toRawBits(), minOf(pair.factor, pair.ceiling).toRawBits())
                }
            }
        }
    }

    @Test
    fun `I5 at a non-unity lever the applied scalar, loudnessLinear, the readout and the card all equal the DIGITAL arm`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setLoudnessLevel(measured(8f, 0f, 3f, true))
        for (volumeDb in listOf(0f, -2f, -5f, -10f, -30f)) {
            gc.setDigitalVolumeDb(volumeDb)
            val lever = lin(volumeDb.toDouble())
            val oracleDb = minOf(8f, 3f - (if (lever < 1f) (20.0 * log10(lever.toDouble())).toFloat() else 0f))
            val oracle = Math.pow(10.0, oracleDb.toDouble() / 20.0).toFloat()
            assertEquals("applied scalar @ $volumeDb dB", oracle, gc.effectiveNormalization(), 1e-6f)
            assertEquals("loudnessLinear @ $volumeDb dB", oracle, gc.loudnessLinear, 1e-6f)
            assertEquals("the readout / Legible Gain dB @ $volumeDb dB", oracleDb, gc.displayedLoudnessApplied(null).appliedDb, 1e-4f)
            assertEquals("the Pipeline Card scalar @ $volumeDb dB", oracle, gc.activeDigitalNormalization!!.second, 1e-6f)
        }
        // the boost is whole once the room is there: -5 dB leaves 3 + 5 = 8 dB
        gc.setDigitalVolumeDb(-5f)
        assertEquals(8f, gc.displayedLoudnessApplied(null).appliedDb, 1e-3f)
        gc.setDigitalVolumeDb(0f)
        assertEquals(3f, gc.displayedLoudnessApplied(null).appliedDb, 0f)
    }

    // ---- parity with the native formation ----

    /**
     * The same 105 rows the native gtest `EffectiveNormEqualsTheKotlinLawAcrossTheParityTable` asserts against the native `EffectiveNormLive`
     * (factor, ceiling, gL, gR, expected effective norm): the expected column is `min(factor, ceiling / max(gL, gR))` computed in double over
     * the float inputs, the factor itself for the `FLT_MAX` sentinel. Kotlin's mirror is dB / double, native is a float division: the stated
     * tolerance is 1e-5 relative here (2e-6 there).
     */
    private val parityRows: List<DoubleArray> = listOf(
        doubleArrayOf(1.25, 0.5, 1.0, 1.0, 0.5),
        doubleArrayOf(1.25, 0.5, 0.5, 0.5, 1.0),
        doubleArrayOf(1.25, 0.5, 0.316227764, 0.316227764, 1.25),
        doubleArrayOf(1.25, 0.5, 0.800000012, 0.400000006, 0.624999991),
        doubleArrayOf(1.25, 0.5, 0.400000006, 0.800000012, 0.624999991),
        doubleArrayOf(1.25, 1.0, 1.0, 1.0, 1.0),
        doubleArrayOf(1.25, 1.0, 0.5, 0.5, 1.25),
        doubleArrayOf(1.25, 1.0, 0.316227764, 0.316227764, 1.25),
        doubleArrayOf(1.25, 1.0, 0.800000012, 0.400000006, 1.24999998),
        doubleArrayOf(1.25, 1.0, 0.400000006, 0.800000012, 1.24999998),
        doubleArrayOf(1.25, 1.41253757, 1.0, 1.0, 1.25),
        doubleArrayOf(1.25, 1.41253757, 0.5, 0.5, 1.25),
        doubleArrayOf(1.25, 1.41253757, 0.316227764, 0.316227764, 1.25),
        doubleArrayOf(1.25, 1.41253757, 0.800000012, 0.400000006, 1.25),
        doubleArrayOf(1.25, 1.41253757, 0.400000006, 0.800000012, 1.25),
        doubleArrayOf(1.25, 2.0, 1.0, 1.0, 1.25),
        doubleArrayOf(1.25, 2.0, 0.5, 0.5, 1.25),
        doubleArrayOf(1.25, 2.0, 0.316227764, 0.316227764, 1.25),
        doubleArrayOf(1.25, 2.0, 0.800000012, 0.400000006, 1.25),
        doubleArrayOf(1.25, 2.0, 0.400000006, 0.800000012, 1.25),
        doubleArrayOf(2.0, 0.5, 1.0, 1.0, 0.5),
        doubleArrayOf(2.0, 0.5, 0.5, 0.5, 1.0),
        doubleArrayOf(2.0, 0.5, 0.316227764, 0.316227764, 1.58113884),
        doubleArrayOf(2.0, 0.5, 0.800000012, 0.400000006, 0.624999991),
        doubleArrayOf(2.0, 0.5, 0.400000006, 0.800000012, 0.624999991),
        doubleArrayOf(2.0, 1.0, 1.0, 1.0, 1.0),
        doubleArrayOf(2.0, 1.0, 0.5, 0.5, 2.0),
        doubleArrayOf(2.0, 1.0, 0.316227764, 0.316227764, 2.0),
        doubleArrayOf(2.0, 1.0, 0.800000012, 0.400000006, 1.24999998),
        doubleArrayOf(2.0, 1.0, 0.400000006, 0.800000012, 1.24999998),
        doubleArrayOf(2.0, 1.41253757, 1.0, 1.0, 1.41253757),
        doubleArrayOf(2.0, 1.41253757, 0.5, 0.5, 2.0),
        doubleArrayOf(2.0, 1.41253757, 0.316227764, 0.316227764, 2.0),
        doubleArrayOf(2.0, 1.41253757, 0.800000012, 0.400000006, 1.76567194),
        doubleArrayOf(2.0, 1.41253757, 0.400000006, 0.800000012, 1.76567194),
        doubleArrayOf(2.0, 2.0, 1.0, 1.0, 2.0),
        doubleArrayOf(2.0, 2.0, 0.5, 0.5, 2.0),
        doubleArrayOf(2.0, 2.0, 0.316227764, 0.316227764, 2.0),
        doubleArrayOf(2.0, 2.0, 0.800000012, 0.400000006, 2.0),
        doubleArrayOf(2.0, 2.0, 0.400000006, 0.800000012, 2.0),
        doubleArrayOf(4.0, 0.5, 1.0, 1.0, 0.5),
        doubleArrayOf(4.0, 0.5, 0.5, 0.5, 1.0),
        doubleArrayOf(4.0, 0.5, 0.316227764, 0.316227764, 1.58113884),
        doubleArrayOf(4.0, 0.5, 0.800000012, 0.400000006, 0.624999991),
        doubleArrayOf(4.0, 0.5, 0.400000006, 0.800000012, 0.624999991),
        doubleArrayOf(4.0, 1.0, 1.0, 1.0, 1.0),
        doubleArrayOf(4.0, 1.0, 0.5, 0.5, 2.0),
        doubleArrayOf(4.0, 1.0, 0.316227764, 0.316227764, 3.16227768),
        doubleArrayOf(4.0, 1.0, 0.800000012, 0.400000006, 1.24999998),
        doubleArrayOf(4.0, 1.0, 0.400000006, 0.800000012, 1.24999998),
        doubleArrayOf(4.0, 1.41253757, 1.0, 1.0, 1.41253757),
        doubleArrayOf(4.0, 1.41253757, 0.5, 0.5, 2.82507515),
        doubleArrayOf(4.0, 1.41253757, 0.316227764, 0.316227764, 4.0),
        doubleArrayOf(4.0, 1.41253757, 0.800000012, 0.400000006, 1.76567194),
        doubleArrayOf(4.0, 1.41253757, 0.400000006, 0.800000012, 1.76567194),
        doubleArrayOf(4.0, 2.0, 1.0, 1.0, 2.0),
        doubleArrayOf(4.0, 2.0, 0.5, 0.5, 4.0),
        doubleArrayOf(4.0, 2.0, 0.316227764, 0.316227764, 4.0),
        doubleArrayOf(4.0, 2.0, 0.800000012, 0.400000006, 2.49999996),
        doubleArrayOf(4.0, 2.0, 0.400000006, 0.800000012, 2.49999996),
        doubleArrayOf(8.0, 0.5, 1.0, 1.0, 0.5),
        doubleArrayOf(8.0, 0.5, 0.5, 0.5, 1.0),
        doubleArrayOf(8.0, 0.5, 0.316227764, 0.316227764, 1.58113884),
        doubleArrayOf(8.0, 0.5, 0.800000012, 0.400000006, 0.624999991),
        doubleArrayOf(8.0, 0.5, 0.400000006, 0.800000012, 0.624999991),
        doubleArrayOf(8.0, 1.0, 1.0, 1.0, 1.0),
        doubleArrayOf(8.0, 1.0, 0.5, 0.5, 2.0),
        doubleArrayOf(8.0, 1.0, 0.316227764, 0.316227764, 3.16227768),
        doubleArrayOf(8.0, 1.0, 0.800000012, 0.400000006, 1.24999998),
        doubleArrayOf(8.0, 1.0, 0.400000006, 0.800000012, 1.24999998),
        doubleArrayOf(8.0, 1.41253757, 1.0, 1.0, 1.41253757),
        doubleArrayOf(8.0, 1.41253757, 0.5, 0.5, 2.82507515),
        doubleArrayOf(8.0, 1.41253757, 0.316227764, 0.316227764, 4.46683605),
        doubleArrayOf(8.0, 1.41253757, 0.800000012, 0.400000006, 1.76567194),
        doubleArrayOf(8.0, 1.41253757, 0.400000006, 0.800000012, 1.76567194),
        doubleArrayOf(8.0, 2.0, 1.0, 1.0, 2.0),
        doubleArrayOf(8.0, 2.0, 0.5, 0.5, 4.0),
        doubleArrayOf(8.0, 2.0, 0.316227764, 0.316227764, 6.32455536),
        doubleArrayOf(8.0, 2.0, 0.800000012, 0.400000006, 2.49999996),
        doubleArrayOf(8.0, 2.0, 0.400000006, 0.800000012, 2.49999996),
        doubleArrayOf(0.25, Float.MAX_VALUE.toDouble(), 1.0, 1.0, 0.25),
        doubleArrayOf(0.25, Float.MAX_VALUE.toDouble(), 0.5, 0.5, 0.25),
        doubleArrayOf(0.25, Float.MAX_VALUE.toDouble(), 0.316227764, 0.316227764, 0.25),
        doubleArrayOf(0.25, Float.MAX_VALUE.toDouble(), 0.800000012, 0.400000006, 0.25),
        doubleArrayOf(0.25, Float.MAX_VALUE.toDouble(), 0.400000006, 0.800000012, 0.25),
        doubleArrayOf(0.5, Float.MAX_VALUE.toDouble(), 1.0, 1.0, 0.5),
        doubleArrayOf(0.5, Float.MAX_VALUE.toDouble(), 0.5, 0.5, 0.5),
        doubleArrayOf(0.5, Float.MAX_VALUE.toDouble(), 0.316227764, 0.316227764, 0.5),
        doubleArrayOf(0.5, Float.MAX_VALUE.toDouble(), 0.800000012, 0.400000006, 0.5),
        doubleArrayOf(0.5, Float.MAX_VALUE.toDouble(), 0.400000006, 0.800000012, 0.5),
        doubleArrayOf(1.0, Float.MAX_VALUE.toDouble(), 1.0, 1.0, 1.0),
        doubleArrayOf(1.0, Float.MAX_VALUE.toDouble(), 0.5, 0.5, 1.0),
        doubleArrayOf(1.0, Float.MAX_VALUE.toDouble(), 0.316227764, 0.316227764, 1.0),
        doubleArrayOf(1.0, Float.MAX_VALUE.toDouble(), 0.800000012, 0.400000006, 1.0),
        doubleArrayOf(1.0, Float.MAX_VALUE.toDouble(), 0.400000006, 0.800000012, 1.0),
        doubleArrayOf(2.0, Float.MAX_VALUE.toDouble(), 1.0, 1.0, 2.0),
        doubleArrayOf(2.0, Float.MAX_VALUE.toDouble(), 0.5, 0.5, 2.0),
        doubleArrayOf(2.0, Float.MAX_VALUE.toDouble(), 0.316227764, 0.316227764, 2.0),
        doubleArrayOf(2.0, Float.MAX_VALUE.toDouble(), 0.800000012, 0.400000006, 2.0),
        doubleArrayOf(2.0, Float.MAX_VALUE.toDouble(), 0.400000006, 0.800000012, 2.0),
        doubleArrayOf(4.0, Float.MAX_VALUE.toDouble(), 1.0, 1.0, 4.0),
        doubleArrayOf(4.0, Float.MAX_VALUE.toDouble(), 0.5, 0.5, 4.0),
        doubleArrayOf(4.0, Float.MAX_VALUE.toDouble(), 0.316227764, 0.316227764, 4.0),
        doubleArrayOf(4.0, Float.MAX_VALUE.toDouble(), 0.800000012, 0.400000006, 4.0),
        doubleArrayOf(4.0, Float.MAX_VALUE.toDouble(), 0.400000006, 0.800000012, 4.0),
    )

    @Test
    fun `parity - appliedNormalization DIGITAL arm equals the native effective norm across the 105-row table within 1e-5 relative`() {
        assertEquals(105, parityRows.size)
        for (row in parityRows) {
            val factor = row[0].toFloat()
            val ceiling = row[1].toFloat()
            val leverMax = maxOf(row[2].toFloat(), row[3].toFloat())
            val expected = row[4]
            val sentinel = ceiling >= Float.MAX_VALUE
            val totalDb = (20.0 * log10(factor.toDouble())).toFloat()
            val ceilingDb = if (sentinel) NO_CEILING_DB else (20.0 * log10(ceiling.toDouble())).toFloat()
            val appliedDb = appliedNormalization(RgSink.DIGITAL, totalDb, 0f, ceilingDb, true, 0f, null, leverMax, unbounded = sentinel).appliedDb
            val got = 10.0.pow(appliedDb.toDouble() / 20.0)
            assertEquals(
                "factor=$factor ceiling=$ceiling leverMax=$leverMax",
                expected, got, 1e-5 * expected,
            )
        }
    }
}
