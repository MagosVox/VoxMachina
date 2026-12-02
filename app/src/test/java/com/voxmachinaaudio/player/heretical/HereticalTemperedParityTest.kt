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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.tempered.StageStress
import com.voxmachinaaudio.player.engine.tempered.TemperedStageTestBase
import com.voxmachinaaudio.player.engine.tempered.TemperedProcessor as EngineStage
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.dsp.TemperedProcessor as HereticalStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4 (execution doc §5.5a item 1 and item 12): the heretical copy of the stage against the engine's, bit for bit.
 *
 * TA1: the same stress signal (decaying kicks over a tone bed, 1.5 s stereo) goes through the engine's [EngineStage] and the lane's [HereticalStage] built
 * at the same rate, chunked identically (uneven chunk sizes, so the divider, the follower's decimation and the fades see every alignment), each reset to the
 * same resolution:
 * - from rest at frame 0 (a join, a cold start), and after a MID-TRACK reset (a seek: tier 1's fade, the divider's gate, the follower's settle window, at the
 *   landed frame), at tiers 1, 1+2 and 1+2+3;
 * - at 44.1, 48 and 96 kHz;
 * - a null reset (identity) leaves the input untouched on both, and `isActive`, `tailFrames` and the zero-input ring-out agree.
 * Every output sample is compared by its raw float bits.
 *
 * TA2: a listener on the heretical path hears exactly the stage the USB path would have given the same track.
 * TA3: execution doc §5.5a item 1 (the MIRROR copy), item 12 (parity goldens, bit-identical from rest and after a mid-track reset, tiers 1-3).
 */
class HereticalTemperedParityTest : TemperedStageTestBase() {

    private val corner = 80.0
    private val chunkSizes = intArrayOf(1024, 333, 4096, 77, 2048, 1000)

    private fun resolutionsFor(x: FloatArray, fs: Int): List<Pair<String, TemperedResolution.Tempered>> {
        val p = peaks(x, fs, corner)
        val full = stressResolution(p, 2.0, 2.0, corner, fs)
        assertTrue("the stress resolution has tier 3 in force", full.shapingGain > 0.0)
        assertTrue("and tier 2", full.sigma > 0.0 && full.synthesisCornerHz != null)
        val h = full.headroomLinear
        return listOf(
            "tier 1" to tempered(full.shelfGain, 0.0, 0.0, h, null, 0.0),
            "tiers 1+2" to tempered(full.shelfGain, full.sigma, 0.0, h, corner, p.shape),
            "tiers 1+2+3" to full,
            "tier 1 + upper term" to tempered(full.shelfGain, 0.0, 0.0, h, null, 0.0).copy(upperGain = 0.5),
            "tiers 1+2+3 + upper term" to full.copy(upperGain = 0.5),
        )
    }

    private fun toLane(r: TemperedResolution.Tempered) = HereticalTemperedResolution(
        shelfGain = r.shelfGain, headroomLinear = r.headroomLinear, sigma = r.sigma, shapingGain = r.shapingGain, synthesisCornerHz = r.synthesisCornerHz, upperGain = r.upperGain,
    )

    /** Process [x] from frame [fromFrame] to the end in the uneven chunks, on a copy; returns the output. */
    private fun run(engine: EngineStage?, lane: HereticalStage?, x: FloatArray, fromFrame: Int): FloatArray {
        val out = x.copyOfRange(fromFrame * 2, x.size)
        val frames = out.size / 2
        var at = 0
        var i = 0
        while (at < frames) {
            val n = minOf(chunkSizes[i++ % chunkSizes.size], frames - at)
            val chunk = out.copyOfRange(at * 2, (at + n) * 2)
            if (engine != null) engine.process(chunk, n) else lane!!.process(chunk, n)
            System.arraycopy(chunk, 0, out, at * 2, n * 2)
            at += n
        }
        return out
    }

    private fun assertBitIdentical(context: String, engineOut: FloatArray, laneOut: FloatArray) {
        assertEquals("$context: length", engineOut.size, laneOut.size)
        for (i in engineOut.indices) {
            if (engineOut[i].toRawBits() != laneOut[i].toRawBits()) {
                throw AssertionError("$context: sample[$i] engine=${engineOut[i]} lane=${laneOut[i]} differ; the lane's copy has drifted from the engine's stage")
            }
        }
    }

    private fun parity(fs: Int) {
        val x = stress(StageStress.KICKS, fs, 1.5, corner)
        val frames = x.size / 2
        for ((name, res) in resolutionsFor(x, fs)) {
            // From rest at frame 0.
            val e0 = EngineStage(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }
            val l0 = HereticalStage(2, fs).apply { reset(toLane(res), fromRest = true, trackFrame = 0L) }
            assertEquals("$name @ $fs: tail frames agree at rest", e0.tailFrames, l0.tailFrames)
            val engineRest = run(e0, null, x, 0)
            val laneRest = run(null, l0, x, 0)
            assertBitIdentical("$name @ $fs from rest", engineRest, laneRest)
            assertTrue("$name @ $fs: the stage is not a no-op on this signal", !engineRest.contentEquals(x))
            assertEquals("$name @ $fs: tail frames agree after the run", e0.tailFrames, l0.tailFrames)

            // A mid-track reset (a seek) at an odd frame, then the rest of the track from there: fade-in, gate and settle all in play.
            for (landed in intArrayOf(frames / 3 + 7, frames / 2 + 1)) {
                val e = EngineStage(2, fs).apply { reset(res, fromRest = false, trackFrame = landed.toLong()) }
                val l = HereticalStage(2, fs).apply { reset(toLane(res), fromRest = false, trackFrame = landed.toLong()) }
                val eo = run(e, null, x, landed)
                val lo = run(null, l, x, landed)
                assertBitIdentical("$name @ $fs after a mid-track reset at frame $landed", eo, lo)
                assertEquals("$name @ $fs: tail frames agree after the mid-track run", e.tailFrames, l.tailFrames)
                // A reset on a stage already running (the next seek) is the same as a new stage.
                e.reset(res, fromRest = false, trackFrame = 100L)
                l.reset(toLane(res), fromRest = false, trackFrame = 100L)
                assertBitIdentical("$name @ $fs after a second reset", run(e, null, x, 100), run(null, l, x, 100))
            }

            // The zero-input ring-out: silence after the run, chunked identically, still bit-identical (the subnormal flush included).
            val e = EngineStage(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }
            val l = HereticalStage(2, fs).apply { reset(toLane(res), fromRest = true, trackFrame = 0L) }
            run(e, null, x, 0)
            run(null, l, x, 0)
            val silence = FloatArray(2 * 20_000)
            assertBitIdentical("$name @ $fs ring-out", run(e, null, silence, 0), run(null, l, silence, 0))
        }
    }

    @Test fun `parity from rest and after a mid-track reset at 44_1 kHz tiers 1 to 3`() = parity(44_100)

    @Test fun `parity from rest and after a mid-track reset at 48 kHz tiers 1 to 3`() = parity(48_000)

    @Test fun `parity from rest and after a mid-track reset at 96 kHz tiers 1 to 3`() = parity(96_000)

    /**
     * TA1: the fourth term (Coda G2) at 8 kHz (applies) and at 6, 5 and 4 kHz (Nyquist at or below the corner: withheld on both): engine and lane bit-identical.
     * TA2: the heretical listener hears the upper-band raise exactly as the USB path gives it, and at low rates neither lane applies it.
     * TA3: Doctrine/heretical_mirror_register.md (the stage's frozen copy); campaign doc §13 Mirror, I6.
     */
    @Test
    fun `parity of the upper term at low session rates`() {
        for (fs in intArrayOf(8_000, 6_000, 5_000, 4_000)) {
            val res = tempered(1.0, 0.0, 0.0, 0.5, null, 0.0).copy(upperGain = 0.5)
            val x = FloatArray(fs / 2 * 2) { i -> (0.6 * kotlin.math.sin(2.0 * Math.PI * 0.31 * (i / 2))).toFloat() }
            for (fromRest in listOf(true, false)) {
                val e = EngineStage(2, fs).apply { reset(res, fromRest, 10L) }
                val l = HereticalStage(2, fs).apply { reset(toLane(res), fromRest, 10L) }
                assertBitIdentical("fs=$fs fromRest=$fromRest", run(e, null, x, 0), run(null, l, x, 0))
            }
        }
    }

    @Test
    fun `identity is untouched on both and a null reset withdraws a running stage`() {
        val fs = 48_000
        val x = stress(StageStress.KICKS, fs, 0.5, corner)
        val full = resolutionsFor(x, fs).last().second
        val engine = EngineStage(2, fs)
        val lane = HereticalStage(2, fs)
        assertFalse(engine.isActive)
        assertFalse(lane.isActive)
        assertTrue("a stage never reset is untouched", run(engine, null, x, 0).contentEquals(x))
        assertTrue(run(null, lane, x, 0).contentEquals(x))
        engine.reset(TemperedResolution.Identity(IdentityReason.NOT_MEASURED), fromRest = true, trackFrame = 0L)
        lane.reset(null, fromRest = true, trackFrame = 0L)
        assertFalse(engine.isActive)
        assertFalse(lane.isActive)
        assertEquals(0, engine.tailFrames)
        assertEquals(0, lane.tailFrames)
        assertTrue(run(engine, null, x, 0).contentEquals(x))
        assertTrue(run(null, lane, x, 0).contentEquals(x))
        // running, then withdrawn
        engine.reset(full, fromRest = true, trackFrame = 0L)
        lane.reset(toLane(full), fromRest = true, trackFrame = 0L)
        assertTrue(engine.isActive && lane.isActive)
        run(engine, null, x, 0)
        run(null, lane, x, 0)
        engine.reset(TemperedResolution.Identity(IdentityReason.SLIDER_AT_ZERO), fromRest = false, trackFrame = 1000L)
        lane.reset(null, fromRest = false, trackFrame = 1000L)
        assertEquals(engine.isActive, lane.isActive)
        assertTrue(run(engine, null, x, 0).contentEquals(x))
        assertTrue(run(null, lane, x, 0).contentEquals(x))
    }
}
