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

package com.voxmachinaaudio.player.engine.session

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import com.voxmachinaaudio.player.engine.dsp.FilterType
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * A BENCH, NOT A WITNESS: the cost of one crossfade's mix chunks on this device, on an URGENT_AUDIO thread, unpaced.
 * Each timed chunk is what the pacing thread does while mixing: the graphic EQ over the incoming frames, then
 * [PassageHost.process] (the stretch of the held tail, when planned, and the mix). Each rate is run with a plan and
 * without one, after one planned pass at that rate whose figures are thrown away. The arm is timed as part of the first
 * mix chunk. At the highest rates the host's hold capacity shortens the fade: h and span say what was held. A row whose
 * plan the host declines is labelled "plan refused". Not measured: decode, resampler, packing, the USB writer, the rest of the app.
 *
 * Prints `[cost]` lines to logcat tag BeatMatchCost and writes them to cache/beatmatch/cost.txt. Skipped unless
 * `-e beatCost run` is given.
 *
 * TA1: times every mix chunk of a crossfade of up to 8 s; reports the first (with the arm), mean, 99th percentile and maximum against
 *   the chunk's duration, and the time of the engagement call that allocates the stretcher.
 * TA2: whether a matched crossfade can be computed in the time it plays.
 * TA3: figures only; the one assertion is that a mix happened.
 */
@RunWith(AndroidJUnit4::class)
class BeatMatchCostBench {

    private val out = StringBuilder()

    @Test
    fun mixCostPerChunk() {
        assumeTrue("pass -e beatCost run", InstrumentationRegistry.getArguments().getString("beatCost") == "run")
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        for (rate in listOf(44_100, 96_000, 192_000, 352_800, 705_600, 768_000)) {
            run("$rate Hz PCM", rate, planned = true, record = false)
            for (planned in listOf(true, false)) run("$rate Hz PCM", rate, planned, record = true)
        }
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "beatmatch").apply { mkdirs() }
        File(dir, "cost.txt").writeText(out.toString())
    }

    private fun run(label: String, rate: Int, planned: Boolean, record: Boolean) {
        val chunk = PacedStreamingSession.framesPerChunkForSampleRate(rate, 8_000)
        val eq = EqProcessor(rate)
        val gains = floatArrayOf(4f, 3f, 1f, 0f, -1f, -2f, 0f, 1f, 2f, 3f)
        eq.configure(gains.mapIndexed { i, g -> BiquadBand(31.25f * (1 shl i), g, 1.41f, FilterType.PEAK) }, mode = EqMode.GRAPHIC)
        try {
            val host = PassageHost(2, chunk, rate).also { it.chainBusy = false }
            val fade = 8L * rate
            val config = PassageConfig(
                transitionSeconds = 8, skipSeconds = 0, nextEntryId = 2L, nextDurationFrames = 4 * fade,
                outgoingDurationFrames = 4 * fade, outputRateHz = rate, naturalEligible = true, skipEligible = false,
                prewarmThresholdMs = 2_000L,
                beats = if (planned) PassageBeats(BeatGrid(0.5, 0.0), BeatGrid(0.525, 0.0)) else null,
            )
            val noise = FloatArray(rate * 2).also { n ->
                var x = 99
                for (i in n.indices) { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); n[i] = x / 2.147e9f * 0.25f }
            }
            var at = 0
            val buf = FloatArray(chunk * 2)
            fun fill() {
                if (at + buf.size > noise.size) at = 0
                System.arraycopy(noise, at, buf, 0, buf.size)
                at += buf.size
            }
            val t0 = System.nanoTime()
            assertTrue(host.engage(config, Int.MAX_VALUE / 2, 8, 2 * fade))
            val engageMs = (System.nanoTime() - t0) / 1e6
            var fed = 0
            while (fed < host.lfArmed + chunk) {
                fill()
                eq.process(buf, chunk * 2)
                host.process(buf, chunk)
                fed += chunk
            }
            val stretch = host.plannedStretch
            val span = host.spanForArm
            var armed = 0
            val times = LongArray((span + chunk - 1) / chunk)
            for (k in times.indices) {
                fill()
                val start = System.nanoTime()
                if (k == 0) armed = host.armMix(1f, 1f)
                eq.process(buf, chunk * 2)
                host.process(buf, chunk)
                times[k] = System.nanoTime() - start
            }
            assertTrue("armed", armed > 0 && armed == span)
            host.dispose()
            if (!record) return
            val chunkMs = chunk * 1000.0 / rate
            val sorted = times.sortedArray()
            val line = String.format(
                Locale.ROOT,
                "[cost] %s %s: chunk=%d (%.2f ms) chunks=%d first=%.3f mean=%.3f p99=%.3f max=%.3f ms; max/chunk=%.2f; engage=%.1f ms h=%d span=%d",
                label, if (stretch != null) "stretched" else if (planned) "plan refused" else "plain", chunk, chunkMs, times.size, times[0] / 1e6,
                times.average() / 1e6, sorted[(sorted.size - 1) * 99 / 100] / 1e6, sorted.last() / 1e6,
                sorted.last() / 1e6 / chunkMs, engageMs, stretch?.heldFrames ?: span, span,
            )
            Log.i("BeatMatchCost", line)
            out.appendLine(line)
        } finally {
            eq.destroy()
        }
    }
}
