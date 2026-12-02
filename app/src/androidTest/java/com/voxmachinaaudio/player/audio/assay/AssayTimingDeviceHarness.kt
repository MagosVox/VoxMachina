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

import com.voxmachinaaudio.player.audio.assay.NativeMeasureDeviceSignals.Signal
import com.voxmachinaaudio.player.audio.assay.NativeMeasureDeviceSignals.Slicing
import com.voxmachinaaudio.player.audio.decode.FlacPcmSource
import com.voxmachinaaudio.player.data.Song
import kotlin.system.exitProcess

/**
 * Where an Assay's time goes, on the G8: a measurement only. A plain `main`, run by `app_process` in one process (never
 * an instrumentation test: nothing here carries a JUnit annotation, and nothing is installed). The runner is
 * `tools/assay_timing/run_assay_timing.sh`.
 *
 * Modes (first argument):
 * - `parts cpu=<n> core=<label> track=<device path>`: ns per frame, each warmed to a steady time, at the Assay's nice
 *   (+5), 44.1 kHz stereo MUSIC in the production 80 ms slices: a feed-only baseline, the whole
 *   [AssayMetricsAccumulator] (accumulate and finish), [SpectralAccumulator] alone, [LoudnessAccumulator] alone (low band
 *   off, as the Assay builds it); the whole accumulator again on the first 60 s of the real track's decoded PCM at its
 *   own depth; the production FLAC decode ([FlacPcmSource], the source the Assay's pipeline wraps) of the whole track on
 *   this thread in 80 ms reads; and the measured cost of the driver's per-slice `Thread.yield()` + `Thread.sleep(5)`.
 * - `e2e track=<device path> [cpu=<n>] [core=<label>]`: one real [AssayDecodeDriver] run of the track end to end
 *   (its pipeline, producer thread, sleeps), twice, the second the figure; pinned when `cpu` is given, else unpinned.
 *
 * Compile state: the app's debug dex, JIT only. The last line is `HARNESS PASS <mode>` and exit 0, or `HARNESS FAIL`.
 */
internal object AssayTimingDeviceHarness {

    private const val FS = 44_100
    private const val CH = 2
    private const val MUSIC_SECONDS = 60
    private const val FOUR_MINUTES_FRAMES = 240.0 * FS
    private const val ASSAY_NICE = 5
    private const val SLICE_FRAMES = FS * 80 / 1000

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.firstOrNull() ?: "parts"
        val options = args.drop(1).associate { it.substringBefore('=') to it.substringAfter('=', "") }
        try {
            println("Assay timing harness: mode=$mode options=$options vm=${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")} model=${android.os.Build.MODEL}")
            when (mode) {
                "parts" -> parts(options)
                "e2e" -> e2e(options)
                else -> error("unknown mode $mode")
            }
            println("HARNESS PASS $mode")
            System.out.flush()
            exitProcess(0)
        } catch (t: Throwable) {
            println("HARNESS FAIL $mode: ${t.javaClass.name}: ${t.message}")
            t.printStackTrace(System.out)
            System.out.flush()
            exitProcess(1)
        }
    }

    // ── Shared (copied from NativeMeasureDeviceHarness, which is fenced) ─────────────────

    private fun checkPinned(options: Map<String, String>, where: String) {
        val cpu = options["cpu"] ?: return
        val task = "/proc/self/task/${android.os.Process.myTid()}"
        val allowed = java.io.File("$task/status").readLines().first { it.startsWith("Cpus_allowed_list:") }
            .substringAfter(':').trim()
        val stat = java.io.File("$task/stat").readText()
        val running = stat.substring(stat.lastIndexOf(')') + 2).split(' ')[36]
        check(allowed == cpu && running == cpu) {
            "core pin broken $where: requested cpu $cpu, Cpus_allowed_list=$allowed, running on cpu $running"
        }
    }

    private fun allowedCpus(): String = java.io.File("/proc/self/task/${android.os.Process.myTid()}/status").readLines()
        .first { it.startsWith("Cpus_allowed_list:") }.substringAfter(':').trim()

    private inline fun timeNs(block: () -> Unit): Long {
        val t0 = System.nanoTime()
        block()
        return System.nanoTime() - t0
    }

    private class Steady(val ns: Long, val converged: Boolean, val runsMs: String)

    /** Runs [block] until two consecutive runs are within 3 % (at most 8); then the median of 3. */
    private fun steady(block: () -> Unit): Steady {
        var previous = Long.MAX_VALUE
        var converged = false
        val runs = mutableListOf<Long>()
        for (i in 0 until 8) {
            val t = timeNs(block)
            runs += t
            if (i >= 1 && kotlin.math.abs(t - previous) * 100 < 3 * previous) {
                converged = true
                break
            }
            previous = t
        }
        val timed = List(3) { timeNs(block) }.sorted()
        return Steady(timed[1], converged, runs.joinToString { "%.1f".format(it / 1e6) })
    }

    /**
     * The least Context a `file://` open reaches, as NativeMeasureDeviceHarness's, plus the application info the
     * ContentResolver's constructor reads on Android 12 (its target SDK); without it the constructor throws.
     */
    @android.annotation.SuppressLint("NewApi")
    private class HarnessContext : android.content.ContextWrapper(null) {
        private val info = android.content.pm.ApplicationInfo().apply { targetSdkVersion = android.os.Build.VERSION.SDK_INT }
        override fun getApplicationInfo(): android.content.pm.ApplicationInfo = info
        private val resolver: android.content.ContentResolver = object : android.content.ContentResolver(this) {}
        override fun getContentResolver(): android.content.ContentResolver = resolver
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"
        override fun getAttributionTag(): String? = null
        override fun getAttributionSource(): android.content.AttributionSource =
            android.content.AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build()
    }

    private fun uriOf(options: Map<String, String>): String =
        android.net.Uri.fromFile(java.io.File(options["track"] ?: error("needs track=<device path>"))).toString()

    // Sinks so the JIT cannot discard an arm's result.
    @Volatile private var sink = 0.0

    // ── parts ──────────────────────────────────────────────────────────────────────────

    private fun report(core: String, arm: String, s: Steady, frames: Int, extra: String = "") {
        val nsPerFrame = s.ns.toDouble() / frames
        println(
            "PART core=$core arm=$arm ns/frame=%.1f four-minute-track=%.2f s converged=%s %s| runs ms [%s]"
                .format(nsPerFrame, nsPerFrame * FOUR_MINUTES_FRAMES / 1e9, if (s.converged) "yes" else "no", extra, s.runsMs),
        )
    }

    private fun parts(options: Map<String, String>) {
        val core = options["core"] ?: "unpinned"
        android.os.Process.setThreadPriority(ASSAY_NICE)
        println("priority: nice ${android.os.Process.getThreadPriority(android.os.Process.myTid())} core=$core allowed=${allowedCpus()}")
        checkPinned(options, "at start")
        val context = HarnessContext()
        val uri = android.net.Uri.parse(uriOf(options))

        // Signals before any timed region.
        val musicFrames = MUSIC_SECONDS * FS
        val music = NativeMeasureDeviceSignals.make(Signal.MUSIC, FS, CH, musicFrames)
        val musicDepth = 16

        // The real track's first 60 s, decoded once, untimed: the cross-check at its true depth.
        val probe = FlacPcmSource(context, uri, "assay-timing")
        probe.open()
        val trackFs = probe.sampleRateHz
        val trackCh = probe.channelCount
        val trackDepth = probe.sourceBitDepth
        val trackTotal = probe.totalSamples
        val realFrames = minOf(trackTotal, 60L * trackFs).toInt()
        val real = FloatArray(realFrames * trackCh)
        run {
            val buf = FloatArray(trackFs * 80 / 1000 * trackCh)
            var at = 0
            while (at < realFrames) {
                val n = probe.readInterleaved(buf, minOf(trackFs * 80 / 1000, realFrames - at))
                if (n <= 0) break
                System.arraycopy(buf, 0, real, at * trackCh, n * trackCh)
                at += n
            }
            check(at == realFrames) { "decoded $at of $realFrames frames for the cross-check" }
        }
        probe.close()
        println("track: rate=$trackFs ch=$trackCh depth=$trackDepth totalFrames=$trackTotal (${"%.1f".format(trackTotal.toDouble() / trackFs)} s)")
        println("MUSIC: $FS Hz ${CH}ch, $musicFrames frames ($MUSIC_SECONDS s), containerBitDepth=$musicDepth, slices of $SLICE_FRAMES frames")

        checkPinned(options, "before the arms")
        val feed = steady { NativeMeasureDeviceSignals.feed(music, CH, FS, Slicing.PRODUCTION_80_MS) { b, n -> sink += b[n - 1] } }
        val whole = steady {
            val acc = AssayMetricsAccumulator(CH, musicDepth, FS)
            NativeMeasureDeviceSignals.feed(music, CH, FS, Slicing.PRODUCTION_80_MS) { b, n -> acc.accumulate(b, n) }
            sink += acc.finish().rmsLinear
        }
        val spectral = steady {
            val acc = SpectralAccumulator(CH, FS)
            NativeMeasureDeviceSignals.feed(music, CH, FS, Slicing.PRODUCTION_80_MS) { b, n -> acc.accumulate(b, n) }
            sink += acc.finish().noiseFloorDbfs ?: 0.0
        }
        val loudness = steady {
            val acc = LoudnessAccumulator(CH, FS)
            check(acc.lowBand == null) { "the Assay's loudness meter must run with the low band off" }
            NativeMeasureDeviceSignals.feed(music, CH, FS, Slicing.PRODUCTION_80_MS) { b, n -> acc.accumulate(b, n) }
            sink += acc.finish().truePeakDbtp ?: 0.0
        }
        checkPinned(options, "after the MUSIC arms")
        report(core, "feed-baseline", feed, musicFrames)
        report(core, "whole-accumulator", whole, musicFrames)
        report(core, "spectral", spectral, musicFrames)
        report(core, "loudness-lowband-off", loudness, musicFrames)
        val restNs = (whole.ns - feed.ns) - (spectral.ns - feed.ns) - (loudness.ns - feed.ns)
        val restPerFrame = restNs.toDouble() / musicFrames
        println(
            "PART core=$core arm=rest(derived: (whole-feed)-(spectral-feed)-(loudness-feed)) ns/frame=%.1f four-minute-track=%.2f s"
                .format(restPerFrame, restPerFrame * FOUR_MINUTES_FRAMES / 1e9),
        )

        // The cross-check on real PCM at the track's own depth (its own rate and channel count).
        val realWhole = steady {
            val acc = AssayMetricsAccumulator(trackCh, trackDepth.coerceIn(1, 32), trackFs)
            NativeMeasureDeviceSignals.feed(real, trackCh, trackFs, Slicing.PRODUCTION_80_MS) { b, n -> acc.accumulate(b, n) }
            sink += acc.finish().rmsLinear
        }
        report(core, "whole-accumulator-real-track(${trackFs}Hz ${trackCh}ch depth $trackDepth, first ${realFrames / trackFs} s)", realWhole, realFrames)

        // The production FLAC decode of the whole track, on this thread, in 80 ms reads.
        checkPinned(options, "before the decode")
        var decoded = 0L
        val decode = steady {
            val src = FlacPcmSource(context, uri, "assay-timing")
            src.open()
            val sliceFrames = maxOf(1, src.sampleRateHz * 80 / 1000)
            val buf = FloatArray(sliceFrames * src.channelCount)
            var total = 0L
            try {
                while (true) {
                    val n = src.readInterleaved(buf, sliceFrames)
                    if (n > 0) total += n else if (src.isExhausted) break
                }
            } finally {
                src.close()
            }
            decoded = total
            sink += buf[0]
        }
        checkPinned(options, "after the decode")
        check(decoded == trackTotal) { "decode read $decoded of $trackTotal frames" }
        val decodePerFrame = decode.ns.toDouble() / decoded
        println(
            "PART core=$core arm=flac-decode(whole track, ${decoded} frames, release native lib) ns/frame=%.1f this-track=%.2f s four-minute-track(at this track's rate)=%.2f s converged=%s | runs ms [%s]"
                .format(decodePerFrame, decode.ns / 1e9, decodePerFrame * 240.0 * trackFs / 1e9, if (decode.converged) "yes" else "no", decode.runsMs),
        )

        // The driver's per-slice throttle, measured: Thread.yield() + Thread.sleep(5) at nice +5.
        val sleeps = 200
        val sleepNs = timeNs { repeat(sleeps) { Thread.yield(); Thread.sleep(5L) } }
        val perSleepMs = sleepNs / 1e6 / sleeps
        val slices = 240.0 * 1000 / 80
        println(
            "PART core=$core arm=throttle measured per-slice=%.3f ms; four-minute-track slices=%.0f arithmetic=%.2f s measured=%.2f s"
                .format(perSleepMs, slices, slices * 5 / 1000, slices * perSleepMs / 1000),
        )
        checkPinned(options, "at the end")
    }

    // ── e2e ────────────────────────────────────────────────────────────────────────────

    private fun e2e(options: Map<String, String>) {
        val core = options["core"] ?: "unpinned"
        println("e2e: core=$core allowed=${allowedCpus()} (the driver sets its own nice +5 and its producer's)")
        checkPinned(options, "at start")
        val context = HarnessContext()
        val uriString = uriOf(options)
        val probe = FlacPcmSource(context, android.net.Uri.parse(uriString), "assay-timing")
        probe.open()
        val totalFrames = probe.totalSamples
        val rate = probe.sampleRateHz
        probe.close()
        val song = Song(
            id = 1L, title = "assay-timing", artist = "", album = "", albumId = 0L,
            durationMs = totalFrames * 1000L / rate, uri = uriString, albumArtUri = null, folderPath = "", dateAdded = 0L,
            mimeType = "audio/flac",
        )
        val gate = AssayDecodeGate()
        fun once(): Triple<Long, AssayResult?, Int> {
            var progressCalls = 0
            val driver = AssayDecodeDriver(context, song, gate, onProgress = { progressCalls++ })
            var result: AssayResult? = null
            val ns = timeNs { result = driver.run() }
            return Triple(ns, result, progressCalls)
        }
        val (t1, r1, p1) = try {
            once()
        } catch (t: Throwable) {
            println("E2E NOT RUN: the driver did not run under app_process (${t.javaClass.name}: ${t.message})")
            return
        }
        if (r1 == null) {
            println("E2E NOT RUN: the driver returned no result under app_process")
            return
        }
        val (t2, r2, p2) = once()
        checkPinned(options, "at the end")
        val result = checkNotNull(r2) { "the second driver run returned no result" }
        check(result.sealed && result.framesDecoded == totalFrames) {
            "the driver did not decode the whole track: sealed=${result.sealed} framesDecoded=${result.framesDecoded} of $totalFrames"
        }
        val trackSeconds = totalFrames.toDouble() / rate
        println(
            (
                "E2E core=$core track=%.1f s frames=$totalFrames wall=%.2f s (first %.2f s) loop-iterations=$p2 (first $p1) " +
                    "four-minute-track(scaled)=%.2f s | real AssayDecodeDriver.run(): pipeline, producer thread, sleeps; JIT-only, debug dex"
                ).format(trackSeconds, t2 / 1e9, t1 / 1e9, t2 / 1e9 * 240.0 / trackSeconds),
        )
    }
}
