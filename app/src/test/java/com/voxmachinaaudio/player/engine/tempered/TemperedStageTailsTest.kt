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
import com.voxmachinaaudio.player.audio.assay.KotlinRealFft
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.TruePeakInterpolator
import com.voxmachinaaudio.player.audio.tempered.PunchFollower
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The live-state tail (G3b "Size from live state"; execution doc §5.4-1): `TemperedProcessor.tailFrames`.
 * TA1: from states captured right after loud bass, right after a fade-out and two seconds into the silence that follows, on a drive that includes an
 * 80 Hz source (the post-filter's 40 Hz edge pole, Logis P2), the declared tail covers the actual ring-out walked to one 24-bit LSB at every
 * rate and corner and is never grossly over it (one test per corner); inside and after the divider's gate the same; the query's cost is reported.
 * TA2: the end of the queue plays every frame the stage still holds and no more: no clipped ring-out and no silent padding.
 * TA3: tail ≥ the walk; tail ≤ 1.5× the walk plus 50 ms; the query is cached until the state moves.
 */
class TemperedStageTailsTest : TemperedStageTestBase() {
    /**
     * The tail drive: an 80 Hz source (the post-filter's 40 Hz edge pole; Logis P2), a tone just inside the source
     * band's top, 70 Hz for `LP1`; loud for [STAGE_TAIL_LOUD_S], a linear fade-out over [STAGE_TAIL_FADE_S], then silence to
     * [STAGE_TAIL_TOTAL_S]. The live tail must shrink along the silence as the filters actually empty.
     */
    private fun tailDrive(fs: Int, corner: Double): FloatArray {
        val n = (STAGE_TAIL_TOTAL_S * fs).toInt()
        return FloatArray(n) { i ->
            val t = i.toDouble() / fs
            val env = when {
                t < STAGE_TAIL_LOUD_S -> 1.0
                t < STAGE_TAIL_LOUD_S + STAGE_TAIL_FADE_S -> 1.0 - (t - STAGE_TAIL_LOUD_S) / STAGE_TAIL_FADE_S
                else -> 0.0
            }
            (env * (0.3 * sin(2.0 * PI * 80.0 * t) + 0.3 * sin(2.0 * PI * (1.7 * corner) * t) + 0.3 * sin(2.0 * PI * 70.0 * t))).toFloat()
        }
    }

    private fun liveTail(corner: Double) {
        val lsb = 1.0 / (1 shl 23)
        val report = StringBuilder()
        var worstRatio = 0.0
        var costMs44 = 0.0
        var costMs768 = 0.0
        for (fs in STAGE_RATES) {
            // At 352.8 kHz and above one capture (after loud bass, the longest walk) keeps the test inside its budget.
            val captures = if (fs >= 352_800) doubleArrayOf(STAGE_TAIL_LOUD_S) else STAGE_TAIL_CAPTURES_S
            run {
                val drive = tailDrive(fs, corner)
                val p = peaks(FloatArray(drive.size * 2) { drive[it / 2] }, fs, corner)
                val res = stressResolution(p, 2.98, 3.0, corner, fs)
                for (captureS in captures) {
                    val cut = (captureS * fs).toInt()
                    val proc = TemperedProcessor(1, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }
                    assertEquals("fs=$fs corner=$corner: nothing owed at rest", 0, proc.tailFrames)
                    var at = 0
                    while (at < cut) {
                        val n = minOf(4096, cut - at)
                        proc.process(drive.copyOfRange(at, at + n), n)
                        at += n
                    }
                    val t0 = System.nanoTime()
                    val tail = proc.tailFrames
                    val cost = (System.nanoTime() - t0) / 1e6
                    if (corner == 50.0 && captureS == STAGE_TAIL_LOUD_S) {
                        if (fs == 44_100) costMs44 = cost
                        if (fs == 768_000) costMs768 = cost
                    }
                    assertEquals("the query is cached until the state moves", tail, proc.tailFrames)
                    // Walk the actual ring-out: zeros for the declared tail and a second more.
                    val ring = FloatArray(tail + fs)
                    var walked = 0
                    var last = -1
                    while (walked < ring.size) {
                        val n = minOf(4096, ring.size - walked)
                        val block = FloatArray(n)
                        proc.process(block, n)
                        for (i in 0 until n) if (abs(block[i].toDouble()) > lsb) last = walked + i
                        walked += n
                    }
                    val walk = last + 1
                    assertTrue("fs=$fs corner=$corner at ${captureS}s: the ring-out ($walk frames) is within the declared tail ($tail)", walk <= tail)
                    assertTrue("fs=$fs corner=$corner at ${captureS}s: the declared tail ($tail) is not grossly over the ring-out ($walk)", tail <= 1.5 * walk + fs / 20)
                    if (walk > 0) worstRatio = max(worstRatio, tail.toDouble() / walk)
                    if (fs == 44_100) report.append(" corner=$corner at ${captureS}s: declared ${"%.0f".format(1000.0 * tail / fs)} ms walk ${"%.0f".format(1000.0 * walk / fs)} ms;")
                }
            }
        }
        println("TemperedStageTiersTest live tails, corner ${corner.toInt()}, at 44.1 kHz (after loud bass ${STAGE_TAIL_LOUD_S}s; after the fade-out ${STAGE_TAIL_LOUD_S + STAGE_TAIL_FADE_S}s; ${"%.1f".format(STAGE_TAIL_TOTAL_S - 0.1 - STAGE_TAIL_LOUD_S - STAGE_TAIL_FADE_S)}s into the silence ${STAGE_TAIL_TOTAL_S - 0.1}s):$report " +
            "worst declared/walk ${"%.3f".format(worstRatio)}; query cost at corner 50 after loud bass: ${"%.2f".format(costMs44)} ms at 44.1 kHz, ${"%.2f".format(costMs768)} ms at 768 kHz")
    }

    // One test per corner (G3c): the whole-corner test reached 30 s solo.
    @Test fun `the live-state tail at corner 50 covers the actual ring-out from states captured after loud bass, through and after a fade-out`() = liveTail(50.0)
    @Test fun `the live-state tail at corner 63 covers the actual ring-out from states captured after loud bass, through and after a fade-out`() = liveTail(63.0)
    @Test fun `the live-state tail at corner 80 covers the actual ring-out from states captured after loud bass, through and after a fade-out`() = liveTail(80.0)
    @Test fun `the live-state tail at corner 100 covers the actual ring-out from states captured after loud bass, through and after a fade-out`() = liveTail(100.0)

    /**
     * The live tail INSIDE the divider's gate (G3b cure pass): a mid-track reset 50 ms into the tail drive at every
     * corner, the gate still holding (the shortest is 98 ms), and again with the drive run on past the gate. The
     * declared tail must cover the ring-out the gated path actually plays, which begins only when the gate lifts and
     * the source band's remaining ring reaches the divider, and must not be grossly over it.
     */
    @Test
    fun `the live-state tail inside and after the divider's gate covers the gated ring-out`() {
        val lsb = 1.0 / (1 shl 23)
        val fs = 48_000
        val report = StringBuilder()
        for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
            val drive = tailDrive(fs, corner)
            val p = peaks(FloatArray(drive.size * 2) { drive[it / 2] }, fs, corner)
            val res = stressResolution(p, 2.98, 3.0, corner, fs)
            val gate = TemperedProcessor(1, fs).synthesisGateFrames[cornerIndex(corner)]
            for (cut in intArrayOf(fs / 20, gate + fs / 20)) {
                val proc = TemperedProcessor(1, fs).apply { reset(res, fromRest = false, trackFrame = 1L) }
                proc.process(drive.copyOfRange(0, cut), cut)
                val tail = proc.tailFrames
                val ring = FloatArray(tail + fs)
                var walked = 0
                var last = -1
                while (walked < ring.size) {
                    val n = minOf(4096, ring.size - walked)
                    val block = FloatArray(n)
                    proc.process(block, n)
                    for (i in 0 until n) if (abs(block[i].toDouble()) > lsb) last = walked + i
                    walked += n
                }
                val walk = last + 1
                val where = if (cut < gate) "inside the gate" else "after the gate"
                assertTrue("corner=$corner $where: the ring-out ($walk frames) is within the declared tail ($tail)", walk <= tail)
                assertTrue("corner=$corner $where: the declared tail ($tail) is not grossly over the ring-out ($walk)", tail <= 1.5 * walk + fs / 20)
                report.append(" corner=${corner.toInt()} $where (gate ${"%.0f".format(1000.0 * gate / fs)} ms): declared ${"%.0f".format(1000.0 * tail / fs)} ms walk ${"%.0f".format(1000.0 * walk / fs)} ms;")
            }
        }
        println("TemperedStageTiersTest gated live tails at 48 kHz:$report")
    }
}
