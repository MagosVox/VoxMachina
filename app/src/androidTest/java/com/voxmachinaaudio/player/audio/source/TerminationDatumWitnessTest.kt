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

package com.voxmachinaaudio.player.audio.source

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin

/**
 * THE TERMINATION DATUM (Rite of the Even Interval, G2, item g). For every source rate / output rate pair of the supported grid and every ordered mode pair (old -> new, 12 combinations) the REAL native description gives W (the warm window in source
 * frames: the span for minimum phase, group delay + block latency otherwise -- [WarmReplay.warmFrames]); the datum is max over the pairs of (W_new - W_old). The ring slack a toggle has beyond the kernel's own window is one pump chunk (1,024)
 * plus the kernel's pushback (1,024) = 2,048 source frames: a pair whose difference exceeds it is flagged (the Scrutator's stall question). The per-class maxima and every flagged pair are logged; the WORST pair is then driven through a real toggle on the
 * engine lane (strict reads) to show it CONVERGES: the toggle installs, the total is exact, no read returns zero. Classes by ratio out/in: down (< 1), 1-2, 2-4, 4-16, over 16.
 * TA1: a flagged pair that did not converge (no install within the drain, or a total off by one frame, or a bare zero) fails; the datum table itself is evidence (logged), the convergence of the worst pair is the assertion. TA1 control: [theGridIsNotEmpty].
 * TA2: a listener at any supported rate pair who changes between any two filters is never stalled.
 * TA3: WarmReplay.warmFrames, NativeResamplerBridge.describe, the catch-up pump bound.
 */
@RunWith(AndroidJUnit4::class)
class TerminationDatumWitnessTest {

    private companion object {
        const val TAG = "TerminationDatum"
        const val SLACK = 2_048
        val SOURCES = listOf(8_000, 11_025, 16_000, 22_050, 32_000, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000)
        val OUTPUTS = listOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000, 768_000)
        val MODES = listOf(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.MINIMUM_PHASE, ResamplerFilterMode.APODIZING, ResamplerFilterMode.BRICKWALL)
    }

    private fun window(src: Int, out: Int, mode: ResamplerFilterMode): Int? {
        val d = NativeResamplerBridge.describe(src, out, mode.nativeValue, 2)?.takeIf { it.status == 0 } ?: return null
        return WarmReplay.warmFrames(d.groupDelaySourceFrames, d.blockLatencySourceFrames, d.spanSourceFrames, mode.nativeValue == 1 || mode.nativeValue == 2)
    }

    private class Row(val src: Int, val out: Int, val from: ResamplerFilterMode, val to: ResamplerFilterMode, val diff: Int)

    private fun grid(): List<Row> {
        val rows = ArrayList<Row>()
        for (s in SOURCES) for (o in OUTPUTS) {
            if (s == o) continue
            val w = MODES.associateWith { window(s, o, it) }
            for (a in MODES) for (b in MODES) if (a != b) { val wa = w[a]; val wb = w[b]; if (wa != null && wb != null) rows.add(Row(s, o, a, b, wb - wa)) }
        }
        return rows
    }

    private fun cls(r: Row): String { val q = r.out.toDouble() / r.src; return when { q < 1.0 -> "down"; q <= 2.0 -> "1-2"; q <= 4.0 -> "2-4"; q <= 16.0 -> "4-16"; else -> ">16" } }

    // TA1 CONTROL: the grid is populated (the describe answers) so the table is not vacuous.
    @Test
    fun theGridIsNotEmpty() {
        assumeTrue("native unavailable", FlacNativeBridge.isAvailable())
        val rows = grid()
        Log.i(TAG, "grid rows: ${rows.size}")
        assertTrue("the grid has rows (${rows.size})", rows.size > 1_000)
    }

    @Test
    fun theWindowDifferenceTable_andTheWorstPairConverges() {
        assumeTrue("native unavailable", FlacNativeBridge.isAvailable())
        val rows = grid()
        assertTrue(rows.isNotEmpty())
        val byClass = rows.groupBy { cls(it) }
        for ((c, rs) in byClass.toSortedMap()) {
            val worst = rs.maxByOrNull { it.diff }!!
            val flagged = rs.count { it.diff > SLACK }
            Log.i(TAG, "class $c: ${rs.size} ordered cells; max (W_new - W_old) = ${worst.diff} source frames at ${worst.src}->${worst.out} ${worst.from}->${worst.to}; slack $SLACK; cells over slack: $flagged")
        }
        val over = rows.filter { it.diff > SLACK }.sortedByDescending { it.diff }
        for (r in over.take(40)) Log.i(TAG, "FLAGGED ${r.src}->${r.out} ${r.from}->${r.to}: W_new - W_old = ${r.diff} > $SLACK")
        Log.i(TAG, "flagged cells total: ${over.size} of ${rows.size}; global max positive difference ${rows.maxOf { it.diff }}")
        // the worst pair (largest difference) is driven through a real toggle: it converges
        val worst = rows.maxByOrNull { it.diff }!!
        converge(worst)
    }

    private class Tone(override val sampleRateHz: Int, private val frames: Int) : PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var pos = 0
        override val isExhausted: Boolean get() = pos >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) { val v = (0.3 * sin(2.0 * PI * 440.0 * (pos + i) / sampleRateHz)).toFloat(); target[i * 2] = v; target[i * 2 + 1] = v }
            pos += n
            return n
        }
        override fun close() = Unit
    }

    private fun converge(r: Row) {
        val seconds = 3
        val n = r.src * seconds
        val req = 4096
        val hws = HotSwappableResamplerSource(SwappablePcmSource(Tone(r.src, n)), r.src, r.out, r.from, stageExecutor = java.util.concurrent.Executor { it.run() })
        var applied = 0; var appliedAt = -1; var delivered = 0L; var offered = false; var reads = 0
        hws.onFilterModeApplied = { _, _ -> applied++; if (appliedAt < 0) appliedAt = (delivered / 1).toInt() }
        val buf = FloatArray(req * 2)
        val total = (n.toLong() * r.out + r.src - 1) / r.src
        try {
            while (true) {
                val k = hws.readInterleaved(buf, req)
                if (k > 0) { delivered += k; reads++ } else if (hws.isExhausted) break else assertTrue("a bare zero at frame $delivered on the worst pair", false)
                if (!offered && delivered >= total / 3) { offered = true; assertNull(hws.offerFilterMode(r.to)) }
                assertTrue("drain did not terminate", reads < 5_000_000)
            }
        } finally { hws.close() }
        Log.i(TAG, "WORST ${r.src}->${r.out} ${r.from}->${r.to} (diff ${r.diff}): delivered $delivered of $total in $reads reads, callbacks $applied (first after $appliedAt frames), running mode ${hws.filterMode}")
        assertEquals("exact total on the worst pair", total, delivered)
        assertTrue("the toggle converged (installed) on the worst pair: callbacks $applied", applied == 1)
        assertEquals(r.to, hws.filterMode)
    }
}
