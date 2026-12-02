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
import kotlin.system.exitProcess

/**
 * Rite of the Native Measure, lock §6: the G8 equality and timing harness. A plain `main`, run by `app_process` in one
 * process (never an instrumentation test: nothing here carries a JUnit annotation, so `connectedDebugAndroidTest` can
 * never pick it up, and nothing is installed). The runner is `tools/native_measure/run_g8.sh`.
 *
 * Modes (first argument):
 * - `smoke`: one native cell (44.1 kHz stereo music) against the Kotlin meter.
 * - `equality figures=<device path>`: the lock §6 matrix through both meters, every figure by raw bits; every compared
 *   cell's figures (both meters) are written to the path and its SHA-256 printed, for the runner's I4 witness. The Kotlin reference is taken cold
 *   (the first meter run in the process, before any warm-up) and warm (the same cell again after the whole matrix).
 * - `timing cpu=<n> [core=<label>] [nice=<n>]`: ns per frame, Kotlin and native, each warmed to a steady time, at
 *   44.1 kHz and 352.8 kHz, 1, 2 and 6 channels, at the scan's lowered priority (default nice 10,
 *   THREAD_PRIORITY_BACKGROUND, the backfill scan's `producerPriority`). The runner pins the process to core `n`
 *   with taskset; around every timed cell the thread's `Cpus_allowed_list` and running CPU are read from
 *   `/proc/self/task/<tid>/` and any mismatch fails. Signals are generated before any timed region.
 * - `wholetrack cpu=<n> track=<device path> mime=<audio/...> [core=<label>] [nice=<n>]`: one whole-track scan's wall
 *   time through the real scan entry, `LoudnessMeasurementDecoder.measure` (the production decode, its producer
 *   thread and `runAccumulationLoop`), the Kotlin arm with the library reported not loaded and the native arm with
 *   [LoudnessScanMeterJni]; each arm runs twice and the second is the figure. If the production decode cannot open
 *   under app_process the harness says so and ends the mode without failing it.
 *
 * Compile state: the app's debug dex, run by app_process with JIT only (nothing installed, so no AOT of the APK); a
 * timed cell's figure is taken once its run time converged (two consecutive runs within 3 %), and a cell that never
 * converges fails.
 *
 * Every native cell asserts the native meter actually ran: one create, every slice and every frame through the
 * library's process, one finish, one destroy. The library failing to load is a failure, never a fallback. The last
 * line is `HARNESS PASS <mode>` and the exit status 0, or `HARNESS FAIL` and 1.
 */
internal object NativeMeasureDeviceHarness {

    /** The real library behind a counter, so each cell can prove the native meter ran. */
    private class Counting(private val real: LoudnessScanMeterNative) : LoudnessScanMeterNative by real {
        var creates = 0
        var processCalls = 0
        var frames = 0L
        var finishes = 0
        var destroys = 0

        fun reset() { creates = 0; processCalls = 0; frames = 0; finishes = 0; destroys = 0 }

        override fun create(
            channelCount: Int, maxSliceFrames: Int, blockFrames: Int, hopFrames: Int, ringCapacity: Int, maxRetiredPerSlice: Int,
            decimation: Int, sectionCounts: IntArray, sections: DoubleArray, truePeakPhases: DoubleArray,
            synthesisBandsBelow: IntArray, punch: DoubleArray, seriesCount: Int, peakCount: Int,
        ): Long {
            val h = real.create(
                channelCount, maxSliceFrames, blockFrames, hopFrames, ringCapacity, maxRetiredPerSlice, decimation,
                sectionCounts, sections, truePeakPhases, synthesisBandsBelow, punch, seriesCount, peakCount,
            )
            creates++
            return h
        }

        override fun process(
            handle: Long, interleaved: FloatArray, frameCount: Int, retiredFramesSeen: IntArray, retiredKSums: DoubleArray,
            retiredSeriesSums: DoubleArray,
        ): Int {
            val n = real.process(handle, interleaved, frameCount, retiredFramesSeen, retiredKSums, retiredSeriesSums)
            processCalls++
            frames += frameCount
            return n
        }

        override fun finish(handle: Long, openFramesSeen: IntArray, openKSums: DoubleArray, openSeriesSums: DoubleArray, peaks: DoubleArray): Int {
            val n = real.finish(handle, openFramesSeen, openKSums, openSeriesSums, peaks)
            finishes++
            return n
        }

        override fun destroy(handle: Long) {
            real.destroy(handle)
            destroys++
        }
    }

    private val native = Counting(LoudnessScanMeterJni)
    private var cells = 0
    private val failures = mutableListOf<String>()

    /** Every compared cell's figures, both meters, as raw bits: the equality run's record, hashed into the I4 witness. */
    private val figureLog = StringBuilder()

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.firstOrNull() ?: "smoke"
        val options = args.drop(1).associate { it.substringBefore('=') to it.substringAfter('=', "") }
        try {
            header(mode, options)
            check(LoudnessScanMeterJni.isLoaded()) { "the native library did not load: the proof cannot run (never a fallback)" }
            when (mode) {
                "smoke" -> smoke()
                "equality" -> {
                    equality()
                    writeFigures(options["figures"] ?: error("equality needs figures=<device path> for its raw-bit record"))
                }
                "timing" -> timing(options)
                "wholetrack" -> wholeTrack(options)
                else -> error("unknown mode $mode")
            }
            if (failures.isNotEmpty()) {
                println("FAILURES (${failures.size}):")
                failures.forEach { println("  $it") }
                println("HARNESS FAIL $mode: ${failures.size} of $cells cells differ")
                System.out.flush()
                exitProcess(1)
            }
            println("HARNESS PASS $mode ($cells cells)")
            System.out.flush()
            exitProcess(0)
        } catch (t: Throwable) {
            println("HARNESS FAIL $mode: ${t.javaClass.name}: ${t.message}")
            t.printStackTrace(System.out)
            System.out.flush()
            exitProcess(1)
        }
    }

    private fun header(mode: String, options: Map<String, String>) {
        println("Rite of the Native Measure, device harness: mode=$mode options=$options")
        println(
            "vm=${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")} " +
                "abi=${android.os.Build.SUPPORTED_ABIS.joinToString()} model=${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT} " +
                "library.path=${System.getProperty("java.library.path")}",
        )
    }

    // ── The two meters ─────────────────────────────────────────────────────────────────

    private fun kotlinMeter(x: FloatArray, ch: Int, fs: Int, slicing: Slicing): LoudnessAccumulator.Result {
        val acc = LoudnessAccumulator(ch, fs, measureLowBand = true)
        NativeMeasureDeviceSignals.feed(x, ch, fs, slicing) { b, n -> acc.accumulate(b, n) }
        return acc.finish()
    }

    /** The native meter through the switch's own predicate; null when the switch keeps the Kotlin meter. */
    private fun nativeMeter(x: FloatArray, ch: Int, fs: Int, slicing: Slicing): LoudnessAccumulator.Result? {
        native.reset()
        val design = LoudnessAccumulator(ch, fs, measureLowBand = true)
        val meter = NativeLoudnessScanMeter.createOrNull(native, design, fs, NativeMeasureDeviceSignals.maxSliceFrames(fs, slicing))
            ?: return null
        val result = try {
            NativeMeasureDeviceSignals.feed(x, ch, fs, slicing) { b, n -> meter.accumulate(b, n) }
            meter.finish()
        } finally {
            meter.close()
        }
        val frames = (x.size / ch).toLong()
        check(native.creates == 1 && native.finishes == 1 && native.destroys == 1 && native.frames == frames && native.processCalls > 0) {
            "the native meter did not run whole: creates=${native.creates} process=${native.processCalls} frames=${native.frames}/$frames " +
                "finishes=${native.finishes} destroys=${native.destroys}"
        }
        return result
    }

    /** One cell: both meters, every figure by raw bits. Returns whether they agree. */
    private fun cell(label: String, x: FloatArray, ch: Int, fs: Int, slicing: Slicing, kotlin: LoudnessAccumulator.Result? = null): Boolean {
        cells++
        val k = kotlin ?: kotlinMeter(x, ch, fs, slicing)
        val n = checkNotNull(nativeMeter(x, ch, fs, slicing)) { "$label: the switch kept the Kotlin meter above 6000 Hz" }
        val kf = NativeMeasureDeviceSignals.figures(k)
        val nf = NativeMeasureDeviceSignals.figures(n)
        if (kf.map { it.first } != nf.map { it.first }) {
            failures += "$label: figure names differ"
            return false
        }
        figureLog.append("CELL ").append(label).append('\n')
        for (i in kf.indices) {
            figureLog.append(kf[i].first).append(" kotlin=").append(kf[i].second?.let { "%016x".format(it) })
                .append(" native=").append(nf[i].second?.let { "%016x".format(it) }).append('\n')
        }
        val differing = kf.indices.filter { kf[it].second != nf[it].second }
        if (differing.isEmpty()) return true
        failures += "$label: " + differing.joinToString("; ") { i ->
            "${kf[i].first} kotlin=${kf[i].second?.let { "%016x".format(it) }} native=${nf[i].second?.let { "%016x".format(it) }}"
        }
        return false
    }

    /** The raw-bit record of every compared cell, written to [path], and its SHA-256 printed for the witness. */
    private fun writeFigures(path: String) {
        val bytes = figureLog.toString().toByteArray(Charsets.UTF_8)
        java.io.File(path).writeBytes(bytes)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        println("FIGURES SHA256 $sha (${bytes.size} bytes, $path)")
    }

    // ── Modes ──────────────────────────────────────────────────────────────────────────

    private fun smoke() {
        val fs = 44_100
        val x = NativeMeasureDeviceSignals.make(Signal.MUSIC, fs, 2, 2 * fs + 37)
        cell("smoke 44100 2ch MUSIC", x, 2, fs, Slicing.PRODUCTION_80_MS)
        println("smoke: native ran (${native.processCalls} slices, ${native.frames} frames)")
    }

    private val MATRIX_RATES = intArrayOf(8_000, 11_025, 44_056, 44_100, 96_000, 352_800)

    private fun seconds(fs: Int) = if (fs > 100_000) 1.0 else 2.0

    private fun equality() {
        // The cold Kotlin reference: the first meter run in this process, before any warm-up.
        val coldFs = 44_100
        val coldX = NativeMeasureDeviceSignals.make(Signal.MUSIC, coldFs, 2, (seconds(coldFs) * coldFs).toInt() + 37)
        val coldKotlin = kotlinMeter(coldX, 2, coldFs, Slicing.PRODUCTION_80_MS)
        cell("cold-kotlin 44100 2ch MUSIC", coldX, 2, coldFs, Slicing.PRODUCTION_80_MS, kotlin = coldKotlin)

        // The switch: at or below 6000 Hz the Kotlin meter runs (no native meter is built); 8000 Hz, in the matrix below, is the lowest native rate.
        for (fs in intArrayOf(5_512, 6_000)) {
            cells++
            native.reset()
            val design = LoudnessAccumulator(2, fs, measureLowBand = true)
            if (NativeLoudnessScanMeter.createOrNull(native, design, fs, fs * 80 / 1000) != null || native.creates != 0) {
                failures += "$fs Hz: the switch built a native meter at or below 6000 Hz"
            }
        }

        // Five open blocks at 11025 and 44056.
        for (fs in intArrayOf(11_025, 44_056)) {
            cells++
            val ring = LoudnessAccumulator(2, fs, measureLowBand = true).ringCapacity
            if (ring != 5) failures += "$fs Hz: ring capacity $ring, expected five open blocks"
        }

        for (fs in MATRIX_RATES) {
            val frames = (seconds(fs) * fs).toInt() + 37
            for (signal in Signal.values()) {
                val x = NativeMeasureDeviceSignals.make(signal, fs, 2, frames)
                for (slicing in Slicing.values()) cell("$fs 2ch $signal $slicing", x, 2, fs, slicing)
            }
            for (ch in intArrayOf(1, 3, 6)) {
                for (signal in arrayOf(Signal.MUSIC, Signal.NOISE, Signal.MUSIC_HP80, Signal.NAN, Signal.NEG_NAN, Signal.SUBNORMAL_DECAY)) {
                    val x = NativeMeasureDeviceSignals.make(signal, fs, ch, frames)
                    for (slicing in Slicing.values()) cell("$fs ${ch}ch $signal $slicing", x, ch, fs, slicing)
                }
            }
            // Tails: under 200 ms, a last block of exactly half a block and one frame short of it, one frame past a hop
            // and one short of the next.
            val b = NativeMeasureDeviceSignals.blockFrames(fs)
            val h = NativeMeasureDeviceSignals.hopFrames(fs)
            for (n in intArrayOf((0.15 * fs).toInt(), 10 * h + b / 2, 10 * h + b / 2 - 1, 10 * h + 1, 11 * h - 1)) {
                val x = NativeMeasureDeviceSignals.make(Signal.MUSIC, fs, 2, n)
                for (slicing in Slicing.values()) cell("$fs 2ch tail $n frames $slicing", x, 2, fs, slicing)
            }
            println("$fs Hz done ($cells cells so far, ${failures.size} differing)")
        }

        // The warm Kotlin reference: the cold cell again, after the whole matrix has warmed the Kotlin meter.
        cell("warm-kotlin 44100 2ch MUSIC", coldX, 2, coldFs, Slicing.PRODUCTION_80_MS)
        val warmKotlin = NativeMeasureDeviceSignals.figures(kotlinMeter(coldX, 2, coldFs, Slicing.PRODUCTION_80_MS))
        cells++
        if (warmKotlin != NativeMeasureDeviceSignals.figures(coldKotlin)) failures += "the Kotlin meter's cold and warm figures differ"

        // Bite control: a perturbed native input must differ, so a comparison that cannot fail is caught.
        val x = NativeMeasureDeviceSignals.make(Signal.MUSIC, 44_100, 2, 2 * 44_100 + 37)
        val perturbed = x.copyOf().also { it[44_100] += 0.25f }
        val k = NativeMeasureDeviceSignals.figures(kotlinMeter(x, 2, 44_100, Slicing.PRODUCTION_80_MS))
        val n = NativeMeasureDeviceSignals.figures(checkNotNull(nativeMeter(perturbed, 2, 44_100, Slicing.PRODUCTION_80_MS)))
        cells++
        if (k == n) failures += "bite control: a perturbed native input gave the same figures; the comparison cannot fail"
    }

    // ── Timing ─────────────────────────────────────────────────────────────────────────

    private fun lowerPriority(options: Map<String, String>) {
        val nice = options["nice"]?.toInt() ?: android.os.Process.THREAD_PRIORITY_BACKGROUND
        android.os.Process.setThreadPriority(nice)
        println("priority: nice ${android.os.Process.getThreadPriority(android.os.Process.myTid())} core=${options["core"] ?: "unpinned"}")
        checkPinned(options, "after lowering priority")
    }

    /**
     * The thread's allowed CPUs and the CPU it last ran on, from `/proc/self/task/<tid>/`; fails when either is not the
     * core [options] names (`cpu=<n>`).
     */
    private fun checkPinned(options: Map<String, String>, where: String) {
        val cpu = options["cpu"] ?: error("timing needs cpu=<n> (the core the runner pinned)")
        val task = "/proc/self/task/${android.os.Process.myTid()}"
        val allowed = java.io.File("$task/status").readLines().first { it.startsWith("Cpus_allowed_list:") }
            .substringAfter(':').trim()
        // stat: the command is parenthesised and may hold spaces; "processor" is field 39, the 37th after the ')'.
        val stat = java.io.File("$task/stat").readText()
        val running = stat.substring(stat.lastIndexOf(')') + 2).split(' ')[36]
        check(allowed == cpu && running == cpu) {
            "core pin broken $where: requested cpu $cpu, Cpus_allowed_list=$allowed, running on cpu $running"
        }
    }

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

    private fun timing(options: Map<String, String>) {
        lowerPriority(options)
        println("timing: ns per frame (all channels of one frame), 80 ms slices, MUSIC; JIT-only, debug dex")
        for (fs in intArrayOf(44_100, 352_800)) {
            val frames = if (fs > 100_000) fs * 3 / 2 else 6 * fs
            for (ch in intArrayOf(1, 2, 6)) {
                val x = NativeMeasureDeviceSignals.make(Signal.MUSIC, fs, ch, frames)
                cell("timing $fs ${ch}ch", x, ch, fs, Slicing.PRODUCTION_80_MS)
                checkPinned(options, "before $fs ${ch}ch")
                val k = steady { kotlinMeter(x, ch, fs, Slicing.PRODUCTION_80_MS) }
                val n = steady { nativeMeter(x, ch, fs, Slicing.PRODUCTION_80_MS) }
                checkPinned(options, "after $fs ${ch}ch")
                cells++
                if (!k.converged || !n.converged) failures += "timing $fs ${ch}ch: never converged (kotlin ${k.converged}, native ${n.converged})"
                println(
                    "TIMING core=${options["core"] ?: "unpinned"} fs=$fs ch=$ch kotlin=%.0f ns/frame native=%.0f ns/frame speedup=%.2fx "
                        .format(k.ns.toDouble() / frames, n.ns.toDouble() / frames, k.ns.toDouble() / n.ns) +
                        "| JIT-only, debug dex, converged kotlin=${if (k.converged) "yes" else "no"} native=${if (n.converged) "yes" else "no"} " +
                        "| runs ms kotlin [${k.runsMs}] native [${n.runsMs}]",
                )
            }
        }
    }

    // ── Whole track, through the real scan entry ───────────────────────────────────────

    /** The real library reported as not loaded: the scan's switch then builds the Kotlin meter. */
    private object NotLoaded : LoudnessScanMeterNative by LoudnessScanMeterJni {
        override fun isLoaded(): Boolean = false
    }

    /**
     * The least Context the production decode reaches on a `file://` track: a content resolver (which opens a file URI
     * itself, no provider) and the package identity its constructor reads. Nothing else is provided.
     */
    @android.annotation.SuppressLint("NewApi")
    private class HarnessContext : android.content.ContextWrapper(null) {
        private val resolver: android.content.ContentResolver = object : android.content.ContentResolver(this) {}
        override fun getContentResolver(): android.content.ContentResolver = resolver
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"
        override fun getAttributionTag(): String? = null
        override fun getAttributionSource(): android.content.AttributionSource =
            android.content.AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build()
    }

    private fun wholeTrack(options: Map<String, String>) {
        val track = options["track"] ?: error("wholetrack needs track=<device path>")
        val mime = options["mime"] ?: error("wholetrack needs mime=<audio/...>")
        val nice = options["nice"]?.toInt() ?: android.os.Process.THREAD_PRIORITY_BACKGROUND
        lowerPriority(options)
        val context = try {
            HarnessContext()
        } catch (t: Throwable) {
            println("WHOLETRACK NOT RUN: no Context for the production decode under app_process (${t.javaClass.name}: ${t.message})")
            return
        }
        val uri = android.net.Uri.fromFile(java.io.File(track)).toString()

        fun measureOnce(scanNative: LoudnessScanMeterNative): Pair<Long, com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.Result?> {
            val decoder = com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder(context, scanMeterNative = scanNative)
            var result: com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.Result? = null
            val ns = timeNs { result = decoder.measure(uri, "wholetrack", mime, producerPriority = nice) }
            if (result == null) println("measure ended ${decoder.endReason} for $track")
            return ns to result
        }

        checkPinned(options, "before the whole track")
        val (k1, kFirst) = try {
            measureOnce(NotLoaded)
        } catch (t: Throwable) {
            println("WHOLETRACK NOT RUN: the production decode did not open under app_process (${t.javaClass.name}: ${t.message})")
            return
        }
        if (kFirst == null) {
            println("WHOLETRACK NOT RUN: the production decode returned no measurement under app_process")
            return
        }
        val (k2, kResult) = measureOnce(NotLoaded)
        native.reset()
        val (n1, _) = measureOnce(native)
        val firstNativeRan = native.creates == 1 && native.destroys == 1 && native.frames > 0
        native.reset()
        val (n2, nResult) = measureOnce(native)
        checkPinned(options, "after the whole track")
        cells++
        if (!firstNativeRan || native.creates != 1 || native.destroys != 1 || native.frames <= 0) {
            failures += "whole track: the native meter did not run (creates=${native.creates} frames=${native.frames})"
        }
        val kf = NativeMeasureDeviceSignals.figuresOf(checkNotNull(kResult))
        val nf = NativeMeasureDeviceSignals.figuresOf(checkNotNull(nResult))
        if (kf != nf) failures += "whole track: the stored figures differ between the Kotlin and native arms"
        println(
            "WHOLETRACK core=${options["core"] ?: "unpinned"} track=$track frames=${native.frames} " +
                "kotlin=%.2f s (first %.2f) native=%.2f s (first %.2f) speedup=%.2fx | real measure(): decode, producer thread and loop; JIT-only, debug dex"
                    .format(k2 / 1e9, k1 / 1e9, n2 / 1e9, n1 / 1e9, k2.toDouble() / n2),
        )
    }
}
