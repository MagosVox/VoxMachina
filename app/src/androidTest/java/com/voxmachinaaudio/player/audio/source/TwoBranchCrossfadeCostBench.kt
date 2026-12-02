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

import android.os.Build
import android.os.Debug
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.math.ceil

/**
 * THE TWO-BRANCH CROSSFADE COST BENCH (Crusade of the Chosen Measure, Campaign II, Gate 0). A BENCH, NOT A WITNESS: it MEASURES and PRINTS ([bench]-prefixed lines, logcat tag
 * [TAG], mirrored to a file under the app's external files dir); it bakes in no pass threshold on the figures. Its only assertions are its own controls (below).
 *
 * THE QUESTION: before any crossfade is built, does this device (LG G8, SD855, arm64) sustain TWO complete playback branches at once for a whole fade (12 s), where it plays one today?
 * A BRANCH = source -> DSD-to-PCM decimator (DSD256, the worst case) -> the production [HotSwappableResamplerSource] -> gain, at the Wide output rate; a PCM branch is a 384 kHz source
 * -> ring -> [HotSwappableResamplerSource] -> gain.
 *
 * WHAT IS MIRRORED (nothing is a guessed staging):
 *  - DSD staging = the engine session's cold-start DSD fallback, SessionCreationDispatcher.kt ~3852-3892: intermediate rate =
 *    RegimeClassifier.selectDsdIntermediateRateHz(DSD256) (705,600 Hz: the first candidate whose ratio is a multiple of 8, ratio 16), [DsdToPcmSource] at that rate
 *    (the DSF bit order LSB_FIRST: the worst case, it adds the Kotlin bit-reversal loop), [BufferedDsdPcmPipeline.wrap] (the producer thread at priority -18 and its ring, BufferedDsdPcmPipeline.kt
 *    ~213-216, a 100 ms producer chunk), then SwappablePcmSource (queue mode, ~3967), then [HotSwappableResamplerSource] (~3976, default filter mode MATHEMATICAL unless
 *    overridden by the [MODE_ARG] argument), then [GainSource] (audio/source/GainSource.kt, the production gain wrapper; gain 0.7071 so the multiply loop runs).
 *  - The pacing chunk = PacedStreamingSession.framesPerChunkForSampleRate -> UsbIsoMath.alignedChunkFrames(outputRate, packetRate) (~10 ms; 3,528 frames at 352.8 kHz, 3,840 at 384 kHz),
 *    packet rate 8,000 (USB high speed, bInterval 1: the tightest cadence), PacedStreamingSession.kt ~757 / ~1484. The drain thread runs at THREAD_PRIORITY_URGENT_AUDIO (-19),
 *    PacedStreamingSession.kt ~1449, and releases one chunk per tick on a wall-clock grid (the 100 ms lead is HugeRatioCatchUpWitnessTest.LEAD_NANOS).
 *  - Per-read timing: HugeRatioCatchUpWitnessTest.timedDrain (System.nanoTime around every read). The positive control's busy-wait is ModulatorCostPositiveControlTest.SpinningModulator.
 *
 * THE VERDICT (the only threshold, and it is the bench's own): a case is OVERRUN when the pacing loop's LATENESS (a chunk's completion time minus its release time on the tick grid; a read that
 * overruns its 10 ms chunk makes every later chunk later, until the loop catches up) reaches the 100 ms lead at any tick, or when any read after the first [PRIME_TICKS] ticks returns fewer
 * frames than asked (the producer ring ran dry); else SUSTAINED. Per case and lane it also prints p50/p99/max per-read compute against the lead and against the chunk's audio duration
 * (the load factor = compute / audio time; max and mean over 1 s windows), total wall against the audio length, the producer threads' own per-100-ms-chunk times and duty, the threads' CPU time,
 * and per second the scaling_cur_freq of every CPU and the readable thermal zones, so throttling across 12 s (and across the three back-to-back runs of case b) is visible.
 *
 * INPUT CONTENT: the DSD256 bitstream is deterministic xorshift noise (planar, 1 MiB per channel, wrapped). The decimator is a byte-indexed LUT convolution (dsd_decimator.cpp: no data-dependent
 * branch, so its operation count is content-independent); uniformly random bytes touch every LUT entry, the PESSIMAL cache footprint, so noise is the conservative choice (this was read from the
 * source, not measured). The PCM source is a precomputed one-second noise table, looped: no denormals in the resampler, no per-sample trig in the Kotlin source.
 *
 * DECLARED UNMEASURED: the decoder/file/network I/O of a real track (the DSD bytes come from memory); the DST decode (a separate native cost on a DSD256-DST file; no DST ENCODER reaches androidTest
 * without production change, so no valid compressed stream can be made here); the crossfade mix itself (the two branches are not summed or ramped); the Wide stereo conform stages (identity for
 * a stereo source); the USB writer / URB queue; the rest of the app's load (UI, Room, the queue, the GC of a live session); a COLD incoming branch's prime burst in a real fade (the prime time of each branch
 * is printed, but the sustained windows start after [SETTLE_MS] of ring fill); PCM branch decode (FLAC) cost (the PCM source is a table) and the PCM branch's BufferedSourcePipeline (the same
 * ring endpoint, PcmSourceFactory.createBufferedEndpoint, is used through [BufferedDsdPcmPipeline.wrap], which accepts any PcmFloatSource).
 *
 * TWO DRAIN LAYOUTS for two-branch cases: PARALLEL (one drain thread per branch, as the Regent's brief) and SERIAL (ONE pacing thread reads both branches each tick, which is how the production
 * pacing thread would run a crossfade: its tick cost is the SUM of both reads).
 *
 * HOW TO RUN (a bench: it is SKIPPED, via assumeTrue, unless the instrumentation argument [GATE_ARG]=[GATE_VALUE] is given, so the routine connectedAndroidTest run never executes it; there is no
 * other bench-exclusion mechanism in androidTest):
 *   gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.voxmachinaaudio.player.audio.source.TwoBranchCrossfadeCostBench -Pandroid.testInstrumentationRunnerArguments.crossfadeBench=run
 *   or, with the test APK installed: adb shell am instrument -w -e class com.voxmachinaaudio.player.audio.source.TwoBranchCrossfadeCostBench -e crossfadeBench run com.voxmachinaaudio.player.test/androidx.test.runner.AndroidJUnitRunner
 *   Optional arguments: crossfadeOutRates=352800,384000 (the Wide output rates; add 768000 for the DAC that offers it), crossfadeFilterMode=MATHEMATICAL (any [ResamplerFilterMode] name),
 *   crossfadeBenchMutation=nospin (the mutation self-proof: removes the positive control's spin, so its assertion MUST fail).
 *
 * TA1 (what tested): builds real branches from the production classes (DsdToPcmSource + BufferedDsdPcmPipeline + SwappablePcmSource + HotSwappableResamplerSource + GainSource over the real
 *   native decimator and resampler) and drains them for 12 s of audio on wall-clock-paced URGENT_AUDIO threads, timing every read; cases a (1 x DSD256), b (DSD256 + DSD256, three times back to back),
 *   c (DSD256 + 384k PCM), d (384k PCM + 384k PCM), then b, c, d on a single serial pacing thread. Assertions: (1) the POSITIVE CONTROL, a busy-wait of 1.25 x the audio time wrapped around one branch, must
 *   be reported OVERRUN by the bench's own verdict; (2) the NEGATIVE CONTROL, case a (one branch, today's shipped load), must be reported SUSTAINED.
 *
 * TA2 (user-observable): "can a 12-second crossfade play without an audible dropout on this device". An OVERRUN in a two-branch case is the bench-level image of an audible gap (a chunk delivered
 *   later than the 100 ms lead, or a ring that ran dry); SUSTAINED with its printed headroom is the evidence that two branches fit. The bench cannot hear: the declared-unmeasured costs above are
 *   the distance between this figure and the listener.
 *
 * TA3 (semantics): preserves the Crusade of the Chosen Measure's measure-before-build gate for Campaign II (memory/completed/crusade_of_the_chosen_measure.md) and the test-attestation charter
 *   (attestation.TA1/TA2/TA3, TA3 = control sensitivity: a bench whose positive control cannot see an overrun is void); peer parity / fidelity charter: no figure here is quoted until the controls
 *   pass on the same run.
 */
@RunWith(AndroidJUnit4::class)
class TwoBranchCrossfadeCostBench {

    private companion object {
        const val TAG = "TwoBranchBench"
        const val GATE_ARG = "crossfadeBench"
        const val GATE_VALUE = "run"
        const val MUTATION_ARG = "crossfadeBenchMutation"
        const val RATES_ARG = "crossfadeOutRates"
        const val MODE_ARG = "crossfadeFilterMode"

        const val CH = 2
        val DSD_RATE = DsdRate.DSD256
        const val PCM_RATE_HZ = 384_000
        const val PACKET_RATE_HZ = 8_000
        const val GAIN = 0.7071f
        const val FADE_SECONDS = 12
        const val CONTROL_SECONDS = 5
        const val CONTROL_LOAD = 1.25
        const val SETTLE_MS = 2_000L
        const val START_DELAY_NANOS = 300_000_000L
        const val PRIME_TICKS = 10
        const val LEAD_NANOS = 100_000_000L
        const val DEFAULT_RATES = "352800,384000"
    }

    private enum class Kind(val label: String) { DSD256("DSD256"), PCM384("PCM384") }

    private val out = StringBuilder()
    private var outFile: File? = null

    @Before
    fun requireGateAndNative() {
        assumeTrue("bench skipped: pass instrumentation argument $GATE_ARG=$GATE_VALUE to run it", args().getString(GATE_ARG) == GATE_VALUE)
        assertTrue("native transport library required; a skipped bench is not evidence", FlacNativeBridge.isAvailable())
    }

    private fun args() = InstrumentationRegistry.getArguments()

    // ---------------------------------------------------------------- the tests

    /** The positive control alone (a quick check that the bench can see an overrun on this device): TA1/TA2/TA3 as the class KDoc. */
    @Test
    fun positiveControl_aBusyBranchIsReportedOverrun() {
        beginReport()
        val outHz = rates().first()
        val verdict = positiveControl(outHz)
        flush()
        assertEquals("the positive control (a branch loaded to ${CONTROL_LOAD}x its audio time) must be reported OVERRUN by the bench's own verdict; " +
            "a bench that cannot see an overrun is void. Mutation arg: ${args().getString(MUTATION_ARG)}", "OVERRUN", verdict)
    }

    /** The bench: controls first, then cases a, b x3, c, d, and the serial layouts of b, c, d, at every requested Wide output rate. */
    @Test
    fun twoBranchCostAtTheWideRates() {
        beginReport()
        val mode = args().getString(MODE_ARG)?.let { ResamplerFilterMode.valueOf(it) } ?: ResamplerFilterMode.MATHEMATICAL
        val negativeControlFailures = ArrayList<String>()
        for (outHz in rates()) {
            emit("[bench] ===== Wide output rate $outHz Hz, filter mode $mode =====")
            val control = positiveControl(outHz)
            flush()
            assertEquals("the positive control must be reported OVERRUN before any figure is trusted (mutation arg: ${args().getString(MUTATION_ARG)})", "OVERRUN", control)

            val dsd = listOf(Kind.DSD256)
            val two = listOf(Kind.DSD256, Kind.DSD256)
            val mixed = listOf(Kind.DSD256, Kind.PCM384)
            val pcm = listOf(Kind.PCM384, Kind.PCM384)
            val a = runCase("a:1xDSD256", dsd, outHz, mode, serial = false)
            val rows = ArrayList<CaseReport>()
            rows += a
            rows += runCase("b1:DSD256+DSD256", two, outHz, mode, serial = false)
            rows += runCase("b2:DSD256+DSD256", two, outHz, mode, serial = false)
            rows += runCase("b3:DSD256+DSD256", two, outHz, mode, serial = false)
            rows += runCase("c:DSD256+PCM384", mixed, outHz, mode, serial = false)
            rows += runCase("d:PCM384+PCM384", pcm, outHz, mode, serial = false)
            rows += runCase("bS:DSD256+DSD256 serial", two, outHz, mode, serial = true)
            rows += runCase("cS:DSD256+PCM384 serial", mixed, outHz, mode, serial = true)
            rows += runCase("dS:PCM384+PCM384 serial", pcm, outHz, mode, serial = true)
            emit("[bench] ----- summary @ $outHz Hz ($mode): case | verdict | worst lane p99 ms / max ms | worst window load | max lateness ms (lead 100) | wall s | start temp -----")
            rows.forEach { emit("[bench] summary $outHz ${it.summaryLine()}") }
            flush()
            if (a.verdict != "SUSTAINED") negativeControlFailures += "$outHz Hz: case a (one branch) is ${a.verdict}"
        }
        assertTrue("NEGATIVE CONTROL: one branch (today's shipped load) must be SUSTAINED, or the bench/device is not in a state to judge two: $negativeControlFailures", negativeControlFailures.isEmpty())
    }

    // ---------------------------------------------------------------- the controls

    /** A DSD256 branch with a busy-wait of [CONTROL_LOAD] x the audio time of every read wrapped around it: the bench's own verdict must say OVERRUN. */
    private fun positiveControl(outHz: Int): String {
        val noSpin = args().getString(MUTATION_ARG) == "nospin"
        val load = if (noSpin) 0.0 else CONTROL_LOAD
        emit("[bench] POSITIVE CONTROL @ $outHz Hz: one DSD256 branch wrapped in a busy-wait of ${load}x its audio time${if (noSpin) " (MUTATION nospin: the spin is REMOVED, the assertion is expected to FAIL)" else ""}")
        val report = runCase("CONTROL(spin x$load)", listOf(Kind.DSD256), outHz, ResamplerFilterMode.MATHEMATICAL, serial = false, seconds = CONTROL_SECONDS, spinLoad = load)
        emit("[bench] POSITIVE CONTROL verdict = ${report.verdict} (expected OVERRUN)")
        return report.verdict
    }

    // ---------------------------------------------------------------- the machinery

    private fun rates(): List<Int> = (args().getString(RATES_ARG) ?: DEFAULT_RATES).split(',').map { it.trim().toInt() }

    private class Branch(
        val label: String,
        val head: PcmFloatSource,
        val pipeline: BufferedDsdPcmPipeline.Pipeline,
        val producer: ProducerTimer,
        val intermediateRateHz: Int,
        val primeMs: Double,
        val resamplerActive: Boolean,
    ) {
        fun close() {
            try { pipeline.stopAndJoin(2_000) } catch (_: Throwable) {}
            try { head.close() } catch (_: Throwable) {}
        }
    }

    /** Times every read on the producer thread (the decimator's, or the table's, 100 ms chunks) and the thread's cumulative CPU time; read only after the producer is joined. */
    private class ProducerTimer(private val up: PcmFloatSource) : PcmFloatSource by up {
        var count = 0
        var endNs = LongArray(512)
        var durNs = LongArray(512)
        var cpuNs = LongArray(512)
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val t0 = System.nanoTime()
            val n = up.readInterleaved(target, requestedFrames)
            val t1 = System.nanoTime()
            if (count == endNs.size) { endNs = endNs.copyOf(count * 2); durNs = durNs.copyOf(count * 2); cpuNs = cpuNs.copyOf(count * 2) }
            endNs[count] = t1; durNs[count] = t1 - t0; cpuNs[count] = Debug.threadCpuTimeNanos(); count++
            return n
        }
    }

    /** Endless planar noise DSD, deterministic per seed; the layout is the production reader's: [ch0 bytes][ch1 bytes] per call. */
    private class NoiseDsdReader(override val dsdRate: DsdRate, seed: Int) : DsdByteReader {
        override val channelCount = CH
        override val dsdRateHz = dsdRate.bitRateHz
        override val isExhausted = false
        override val isSeekable = false
        private val table = Array(CH) { c -> ByteArray(1 shl 20).also { fill(it, seed + 7919 * (c + 1)) } }
        private var pos = 0
        private fun fill(b: ByteArray, seed: Int) { var x = seed or 1; for (i in b.indices) { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); b[i] = x.toByte() } }
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            for (c in 0 until CH) {
                var done = 0
                var p = pos
                while (done < bytesPerChannel) {
                    val n = minOf(bytesPerChannel - done, table[c].size - p)
                    System.arraycopy(table[c], p, output, c * bytesPerChannel + done, n)
                    done += n; p = (p + n) % table[c].size
                }
            }
            pos = (pos + bytesPerChannel) % table[0].size
            return bytesPerChannel
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() = Unit
    }

    /** An endless PCM source: a precomputed one-second stereo noise table, looped. */
    private class TableSource(override val sampleRateHz: Int, seed: Int) : PcmFloatSource {
        override val channelCount = CH
        override val sourceBitDepth = 24
        override val isExhausted = false
        private val table = FloatArray(sampleRateHz * CH).also {
            var x = seed or 1
            for (i in it.indices) { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); it[i] = (x.toDouble() / Int.MAX_VALUE.toDouble()).toFloat() * 0.5f }
        }
        private var pos = 0 // frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            var done = 0
            while (done < requestedFrames) {
                val n = minOf(requestedFrames - done, sampleRateHz - pos)
                System.arraycopy(table, pos * CH, target, done * CH, n * CH)
                done += n; pos = (pos + n) % sampleRateHz
            }
            return requestedFrames
        }
        override fun close() = Unit
    }

    /** The positive control's load (ModulatorCostPositiveControlTest.SpinningModulator shape): delegate, then busy-spin until the call has taken [load] x the audio it produced. */
    private class SpinningSource(private val inner: PcmFloatSource, private val load: Double) : PcmFloatSource by inner {
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val start = System.nanoTime()
            val n = inner.readInterleaved(target, requestedFrames)
            val deadline = start + (load * n.toDouble() * 1e9 / inner.sampleRateHz.toDouble()).toLong()
            while (System.nanoTime() < deadline) { /* busy by design: the wall time of the call, on the device clock, is the load. */ }
            return n
        }
    }

    private fun buildBranch(kind: Kind, index: Int, outHz: Int, mode: ResamplerFilterMode, spinLoad: Double): Branch {
        val t0 = System.nanoTime()
        val raw: PcmFloatSource
        val interRate: Int
        when (kind) {
            Kind.DSD256 -> {
                interRate = RegimeClassifier.selectDsdIntermediateRateHz(DSD_RATE) // SessionCreationDispatcher.kt ~3852
                raw = DsdToPcmSource(NoiseDsdReader(DSD_RATE, 12_345 + 977 * index), DsdBitOrder.LSB_FIRST, targetOutputRateHz = interRate)
            }
            Kind.PCM384 -> { interRate = PCM_RATE_HZ; raw = TableSource(PCM_RATE_HZ, 54_321 + 977 * index) }
        }
        val timer = ProducerTimer(raw)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = timer,
            format = SourceFormat(sampleRateHz = interRate, channelCount = CH, sourceBitDepth = 32), // ~3885: decimatorFormat
        )
        pipeline.producerThread.start()
        check(pipeline.readyLatch.await(5, TimeUnit.SECONDS)) { "producer not ready within 5 s (${kind.label})" }
        val primeMs = (System.nanoTime() - t0) / 1e6
        val swappable = SwappablePcmSource(pipeline.source) // ~3967 (queue mode)
        val hws = HotSwappableResamplerSource(swappable, interRate, outHz, mode) // ~3976
        check(hws.filterMode == hws.preferredFilterMode) { "the preferred mode ${hws.preferredFilterMode} was refused for $interRate -> $outHz (running ${hws.filterMode}); the bench would not measure the asked mode" }
        var head: PcmFloatSource = GainSource(hws, GAIN)
        if (spinLoad > 0.0) head = SpinningSource(head, spinLoad)
        return Branch("${kind.label}#$index ($interRate->$outHz)", head, pipeline, timer, interRate, primeMs, hws.isResamplerActive)
    }

    private class LaneResult(
        val name: String,
        val labels: List<String>,
        val laneNanos: LongArray,
        val branchNanos: Array<LongArray>,
        val latenessNanos: LongArray,
        val starved: IntArray,
        val initialShort: Int,
        val cpuNanos: Long,
        val priority: Int,
        val error: Throwable?,
    )

    private fun parkUntil(deadlineNanos: Long) {
        while (true) {
            val rem = deadlineNanos - System.nanoTime()
            if (rem <= 0) return
            LockSupport.parkNanos(rem)
        }
    }

    private fun runLane(name: String, branches: List<Branch>, chunk: Int, tickNs: Long, ticks: Int, startNs: Long): LaneResult {
        var error: Throwable? = null
        val lane = LongArray(ticks)
        val per = Array(branches.size) { LongArray(ticks) }
        val late = LongArray(ticks)
        val starved = IntArray(branches.size)
        var initialShort = 0
        var cpu = 0L
        var prio = 0
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) // PacedStreamingSession.kt ~1449
            prio = Process.getThreadPriority(Process.myTid())
            val buf = FloatArray(chunk * CH)
            val cpu0 = Debug.threadCpuTimeNanos()
            for (k in 0 until ticks) {
                val release = startNs + k * tickNs
                parkUntil(release)
                val t = System.nanoTime()
                for (i in branches.indices) {
                    val bt = System.nanoTime()
                    val n = branches[i].head.readInterleaved(buf, chunk)
                    per[i][k] = System.nanoTime() - bt
                    if (n < chunk) { if (k >= PRIME_TICKS) starved[i]++ else initialShort++ }
                }
                val end = System.nanoTime()
                lane[k] = end - t
                late[k] = end - release
            }
            cpu = Debug.threadCpuTimeNanos() - cpu0
        } catch (t: Throwable) { error = t }
        return LaneResult(name, branches.map { it.label }, lane, per, late, starved, initialShort, cpu, prio, error)
    }

    /** Samples every CPU's scaling_cur_freq and the readable thermal zones once a second on the case's clock; tolerates unreadable files. */
    private class Sampler(private val startNs: Long, private val seconds: Int) : Thread("bench-sampler") {
        val lines = ArrayList<String>()
        val minKhz = HashMap<String, Long>()
        val maxKhz = HashMap<String, Long>()
        var startTemps = ""
        private val cpuDirs = (File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu[0-9]+")) } ?: emptyArray()).sortedBy { it.name.substring(3).toInt() }
        private val zones = (File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") } ?: emptyArray())
            .mapNotNull { z -> val type = read(File(z, "type")) ?: return@mapNotNull null; if (Regex("(?i)cpu|skin|batt|therm|soc|gpu").containsMatchIn(type)) type to File(z, "temp") else null }
            .take(20)

        private fun read(f: File): String? = try { f.readText().trim() } catch (_: Throwable) { null }

        override fun run() {
            for (s in 0..seconds) {
                val target = startNs + s * 1_000_000_000L
                while (true) { val rem = target - System.nanoTime(); if (rem <= 0) break; LockSupport.parkNanos(rem) }
                val freqs = cpuDirs.joinToString(",") { d ->
                    val v = read(File(d, "cpufreq/scaling_cur_freq"))?.toLongOrNull()
                    if (v != null) { minKhz.merge(d.name, v) { a, b -> minOf(a, b) }; maxKhz.merge(d.name, v) { a, b -> maxOf(a, b) } }
                    "${d.name.substring(3)}=${v?.let { it / 1000 } ?: "?"}"
                }
                val temps = zones.joinToString(",") { (type, f) -> "$type=${read(f)?.toLongOrNull()?.let { String.format(Locale.ROOT, "%.1f", if (it > 1000) it / 1000.0 else it.toDouble()) } ?: "?"}" }
                if (s == 0) startTemps = temps
                lines += "t=$s freqMHz[$freqs]"
                lines += "t=$s tempC[$temps]"
            }
        }

        fun rangeLine(): String = cpuDirs.joinToString(",") { d -> "${d.name.substring(3)}=${minKhz[d.name]?.div(1000) ?: "?"}..${maxKhz[d.name]?.div(1000) ?: "?"}" }
    }

    private class CaseReport(val id: String, val verdict: String, val lines: List<String>, val worstP99Ms: Double, val worstMaxMs: Double, val worstWindowLoad: Double, val maxLatenessMs: Double, val wallS: Double, val startTemp: String) {
        fun summaryLine() = String.format(Locale.ROOT, "%-26s | %-9s | p99 %.2f / max %.2f ms | window load %.3f | lateness %.2f ms | wall %.3f s | %s", id, verdict, worstP99Ms, worstMaxMs, worstWindowLoad, maxLatenessMs, wallS, startTemp.take(60))
    }

    private fun f3(v: Double) = String.format(Locale.ROOT, "%.3f", v)
    private fun msOf(n: Long) = n / 1e6
    private fun pct(sorted: LongArray, p: Double): Long = if (sorted.isEmpty()) 0L else sorted[(ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)]

    /** Window loads: sum of the compute in each 1 s window (ticksPerWindow ticks) over the window's audio time; returns (max, mean). */
    private fun windowLoad(nanos: LongArray, tickNs: Long, seconds: Int): Pair<Double, Double> {
        val tw = (1_000_000_000L / tickNs).toInt().coerceAtLeast(1)
        var max = 0.0
        var total = 0.0
        var windows = 0
        for (w in 0 until seconds) {
            val from = w * tw
            val to = minOf(nanos.size, from + tw)
            if (from >= to) break
            var sum = 0L
            for (i in from until to) sum += nanos[i]
            val load = sum.toDouble() / ((to - from) * tickNs).toDouble()
            max = maxOf(max, load); total += load; windows++
        }
        return max to (if (windows == 0) 0.0 else total / windows)
    }

    private fun runCase(id: String, kinds: List<Kind>, outHz: Int, mode: ResamplerFilterMode, serial: Boolean, seconds: Int = FADE_SECONDS, spinLoad: Double = 0.0): CaseReport {
        val chunk = com.voxmachinaaudio.player.audio.UsbIsoMath.alignedChunkFrames(outHz, PACKET_RATE_HZ)
        val tickNs = chunk.toLong() * 1_000_000_000L / outHz
        val ticks = ceil(seconds.toDouble() * outHz / chunk).toInt()
        val branches = ArrayList<Branch>()
        val lines = ArrayList<String>()
        try {
            kinds.forEachIndexed { i, k -> branches += buildBranch(k, i, outHz, mode, spinLoad) }
            Thread.sleep(SETTLE_MS) // the producers fill their rings and settle into backpressure; the timed window starts on a primed, steady chain
            val startNs = System.nanoTime() + START_DELAY_NANOS
            val groups: List<List<Branch>> = if (serial) listOf(branches) else branches.map { listOf(it) }
            val sampler = Sampler(startNs, seconds).also { it.start() }
            val results = arrayOfNulls<LaneResult>(groups.size)
            val threads = groups.mapIndexed { gi, g ->
                Thread({ results[gi] = runLane(if (serial) "serial" else "lane$gi", g, chunk, tickNs, ticks, startNs) }, "bench-drain-$gi").also { it.start() }
            }
            threads.forEach { it.join() }
            val endNs = System.nanoTime()
            sampler.join()
            branches.forEach { it.pipeline.stopAndJoin(2_000) } // producers joined before their timers are read

            val wallS = (endNs - startNs) / 1e9
            lines += String.format(Locale.ROOT, "[bench] CASE %s | out %d Hz | %s | chunk %d frames = %.3f ms | %d ticks = %d s of audio | layout %s | model %s", id, outHz, mode, chunk, tickNs / 1e6, ticks, seconds, if (serial) "SERIAL (one pacing thread)" else "PARALLEL (one thread per branch)", Build.MODEL)
            branches.forEach { lines += String.format(Locale.ROOT, "[bench]   branch %s | prime (build to ring ready) %.1f ms | resampler active %s | producer chunk 100 ms", it.label, it.primeMs, it.resamplerActive) }

            var worstP99 = 0.0; var worstMax = 0.0; var worstWindow = 0.0; var maxLate = 0L; var anyStarved = 0
            for (r in results) {
                val res = r!!
                res.error?.let { throw AssertionError("lane ${res.name} failed: $it", it) }
                val sorted = res.laneNanos.sortedArray()
                val p50 = pct(sorted, 0.50); val p99 = pct(sorted, 0.99); val mx = sorted.last()
                val (wMax, wMean) = windowLoad(res.laneNanos, tickNs, seconds)
                val overChunk = res.laneNanos.count { it > tickNs }
                val overLead = res.laneNanos.count { it > LEAD_NANOS }
                val lateMax = res.latenessNanos.max()
                val starvedTotal = res.starved.sum()
                lines += String.format(Locale.ROOT,
                    "[bench]   %s (%s, prio %d): per-read ms p50 %.3f p99 %.3f max %.3f | vs lead %.0f ms: max/lead %.3f, reads over lead %d | vs chunk %.3f ms: load p50 %.3f p99 %.3f max %.3f, reads over chunk %d | 1 s-window load max %.3f mean %.3f | max lateness %.3f ms | starved reads %d (first %d ticks short %d) | thread CPU %.3f s / wall %.3f s",
                    res.name, res.labels.joinToString("+"), res.priority, msOf(p50), msOf(p99), msOf(mx), LEAD_NANOS / 1e6, mx.toDouble() / LEAD_NANOS, overLead,
                    tickNs / 1e6, p50.toDouble() / tickNs, p99.toDouble() / tickNs, mx.toDouble() / tickNs, overChunk, wMax, wMean, msOf(lateMax), starvedTotal, PRIME_TICKS, res.initialShort, res.cpuNanos / 1e9, wallS)
                if (res.branchNanos.size > 1) {
                    res.branchNanos.forEachIndexed { i, a ->
                        val s = a.sortedArray()
                        lines += String.format(Locale.ROOT, "[bench]     branch %s per-read ms p50 %.3f p99 %.3f max %.3f", res.labels[i], msOf(pct(s, 0.5)), msOf(pct(s, 0.99)), msOf(s.last()))
                    }
                }
                worstP99 = maxOf(worstP99, msOf(p99)); worstMax = maxOf(worstMax, msOf(mx)); worstWindow = maxOf(worstWindow, wMax); maxLate = maxOf(maxLate, lateMax); anyStarved += starvedTotal
            }
            // the producers' own figures: one read = 100 ms of audio at the intermediate rate
            branches.forEach { b ->
                val pt = b.producer
                val n = pt.count
                // reads that END inside the timed window
                val idx = (0 until n).filter { pt.endNs[it] >= startNs && pt.endNs[it] <= endNs }
                if (idx.isNotEmpty()) {
                    val d = LongArray(idx.size) { pt.durNs[idx[it]] }
                    val s = d.sortedArray()
                    val perWindow = DoubleArray(seconds)
                    idx.forEach { i -> val w = ((pt.endNs[i] - startNs) / 1_000_000_000L).toInt().coerceIn(0, seconds - 1); perWindow[w] += pt.durNs[i] / 1e9 }
                    val cpuS = (pt.cpuNs[idx.last()] - pt.cpuNs[idx.first()]) / 1e9
                    lines += String.format(Locale.ROOT,
                        "[bench]   producer %s: reads %d | per-100ms-chunk ms p50 %.3f p99 %.3f max %.3f (load factor p50 %.3f max %.3f) | 1 s duty max %.3f mean %.3f | thread CPU %.3f s over the window (duty %.3f)",
                        b.label, idx.size, msOf(pct(s, 0.5)), msOf(pct(s, 0.99)), msOf(s.last()), pct(s, 0.5) / 1e8, s.last() / 1e8, perWindow.max(), perWindow.average(), cpuS, cpuS / wallS)
                } else lines += "[bench]   producer ${b.label}: no read ended inside the window (ring was full the whole time)"
            }
            val verdict = if (maxLate >= LEAD_NANOS || anyStarved > 0) "OVERRUN" else "SUSTAINED"
            lines += String.format(Locale.ROOT, "[bench]   TOTAL wall %.3f s for %d s of audio (end lag %.1f ms; max lateness %.3f ms vs lead %.0f ms; starved reads %d) => VERDICT %s", wallS, seconds, (endNs - startNs) / 1e6 - seconds * 1000.0, msOf(maxLate), LEAD_NANOS / 1e6, anyStarved, verdict)
            sampler.lines.forEach { lines += "[bench]   $id $it" }
            lines += "[bench]   $id cpu scaling_cur_freq MHz min..max over the case: ${sampler.rangeLine()}"
            lines.forEach { emit(it) }
            return CaseReport(id, verdict, lines, worstP99, worstMax, worstWindow, msOf(maxLate), wallS, sampler.startTemps)
        } finally {
            branches.forEach { it.close() }
            flush()
        }
    }

    // ---------------------------------------------------------------- the Passage (G1b-ii, CII-6): PassageMix and PassageHost

    /** The output rates a Wide Passage admits, up to 705.6 kHz, stereo (override with the [RATES_ARG] argument). */
    private fun passageRates(): List<Int> =
        (args().getString(RATES_ARG) ?: "44100,48000,88200,96000,176400,192000,352800,384000,705600").split(',').map { it.trim().toInt() }

    private fun medianMs(samples: LongArray): Double = samples.sorted()[samples.size / 2] / 1e6

    /**
     * TA1 (what tested): For each admitted output rate, times PassageMix.mix over one second of stereo audio (chunks of rate/100
     *   frames, 10 ms) with a fixed cA, 7 repetitions after 2 warm-ups, and prints the median compute per second of audio and its
     *   load factor. Controls: the output of the last repetition is finite and not all zeros (the loop did the work).
     *
     * TA2 (user-observable): "does the crossfade's own arithmetic fit on the pacing thread at the fastest outputs": the printed
     *   ms per second of audio is the cost a listener's device pays for the blend itself, at 44.1 kHz through 705.6 kHz.
     *
     * TA3 (semantics): preserves CII-6 (the cost figures) and arch.DSP.1(b) (no per-chunk allocation: the arrays are made once).
     *   A BENCH: it prints, it bakes in no threshold.
     */
    @Test
    fun passageMix_costPerSecondOfAudioAtEachAdmittedRate() {
        beginReport()
        for (rate in passageRates()) {
            val chunk = rate / 100
            val a = FloatArray(chunk * CH) { (it % 977) / 977f - 0.5f }
            val b = FloatArray(chunk * CH) { (it % 811) / 811f - 0.5f }
            val o = FloatArray(chunk * CH)
            val span = rate
            val chunks = rate / chunk
            fun oneSecond() {
                var idx = 0
                repeat(chunks) {
                    com.voxmachinaaudio.player.engine.session.PassageMix.mix(a, 0, b, 0, o, 0, chunk, CH, idx, span, com.voxmachinaaudio.player.engine.session.PassageLaw.of(0.9f, 1.0f))
                    idx += chunk
                }
            }
            repeat(2) { oneSecond() }
            val t = LongArray(7)
            for (i in t.indices) { val s0 = System.nanoTime(); oneSecond(); t[i] = System.nanoTime() - s0 }
            assertTrue("PassageMix produced no output", o.any { it != 0f } && o.all { it.isFinite() })
            val ms = medianMs(t)
            emit(String.format(Locale.ROOT, "[bench] PassageMix | %7d Hz stereo | median %.3f ms per second of audio | load %.4f | chunk %d frames", rate, ms, ms / 1000.0, chunk))
        }
        flush()
    }

    /**
     * TA1 (what tested): For each admitted output rate, drives a real PassageHost (stereo, chunk rate/100) through engage (one-second
     *   fade, ample depth), the HOLD fill and FIFO for one second of A, armMix, and MIX for one second of B; prints the median compute
     *   per second of audio of HOLD's FIFO and of MIX (7 repetitions on fresh hosts, host construction untimed) and, separately, the
     *   wall time of the engage call at a 12 s request (the 32 MiB cap binds at the top rates) which is the engagement allocation.
     *   Controls: the host reaches HOLD, holds Lf frames, arms with h == Lf and ends IDLE, so the timed work is the real transition.
     *
     * TA2 (user-observable): "what does holding the last seconds and blending them cost the device, and how long does the 32 MiB
     *   hold take to set up" - the figures a listener's device pays at each output rate; a long engagement stall would be a dropout.
     *
     * TA3 (semantics): preserves CII-6 and G1b-4 (the bound on what is held); A BENCH: it prints, it bakes in no threshold.
     */
    @Test
    fun passageHost_holdToMix_costAndEngagementAllocation() {
        beginReport()
        for (rate in passageRates()) {
            val chunk = rate / 100
            val big = 100_000_000L
            val cfg1 = com.voxmachinaaudio.player.engine.session.PassageConfig(
                transitionSeconds = 1, skipSeconds = 0, nextEntryId = 7L, nextDurationFrames = big, outgoingDurationFrames = big,
                outputRateHz = rate, naturalEligible = true, skipEligible = false, prewarmThresholdMs = 2_000L,
            )
            val cfg12 = cfg1.copy(transitionSeconds = 12)
            val a = FloatArray(chunk * CH) { (it % 977) / 977f - 0.5f }
            val b = FloatArray(chunk * CH) { (it % 811) / 811f - 0.5f }
            val buf = FloatArray(chunk * CH)
            val chunks = rate / chunk
            val hold = LongArray(7)
            val mix = LongArray(7)
            val engage = LongArray(7)
            var lfSeen = 0
            for (i in 0 until 7) {
                val host = com.voxmachinaaudio.player.engine.session.PassageHost(CH, chunk, rate)
                val e0 = System.nanoTime()
                check(host.engage(cfg12, 2_000_000_000, 8, 100_000_000L)) { "engage refused at $rate" }
                engage[i] = System.nanoTime() - e0
                host.dispose()
                val h2 = com.voxmachinaaudio.player.engine.session.PassageHost(CH, chunk, rate)
                check(h2.engage(cfg1, 2_000_000_000, 8, 100_000_000L)) { "engage (1 s) refused at $rate" }
                lfSeen = h2.lfArmed
                // fill the hold (not timed), then one second of FIFO (timed)
                var fed = 0
                while (fed < lfSeen) { System.arraycopy(a, 0, buf, 0, a.size); h2.process(buf, chunk); fed += chunk }
                val h0 = System.nanoTime()
                repeat(chunks) { System.arraycopy(a, 0, buf, 0, a.size); h2.process(buf, chunk) }
                hold[i] = System.nanoTime() - h0
                val held = h2.heldFrames
                val span = h2.armMix(0.9f, 1.0f)
                check(span == held && span > 0) { "armMix span $span held $held" }
                val m0 = System.nanoTime()
                var mixed = 0
                while (mixed < span) { System.arraycopy(b, 0, buf, 0, b.size); h2.process(buf, chunk); mixed += chunk }
                mix[i] = System.nanoTime() - m0
                assertEquals(com.voxmachinaaudio.player.engine.session.PassageState.IDLE, h2.state)
            }
            val secondsMix = lfSeen.toDouble() / rate
            emit(String.format(Locale.ROOT, "[bench] PassageHost | %7d Hz stereo | Lf %d frames | HOLD FIFO median %.3f ms per second of audio | MIX median %.3f ms per second of audio | engage(12 s request) median %.3f ms, max %.3f ms",
                rate, lfSeen, medianMs(hold), medianMs(mix) / secondsMix, medianMs(engage), engage.max() / 1e6))
        }
        flush()
    }

    // ---------------------------------------------------------------- the report

    private fun beginReport() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        outFile = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "crossfade_bench.txt")
        val debuggable = (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        emit("[bench] === TwoBranchCrossfadeCostBench | ${Build.MANUFACTURER} ${Build.MODEL} | SoC ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "n/a"} | abi ${Build.SUPPORTED_ABIS.joinToString()} | app debuggable $debuggable | cores ${Runtime.getRuntime().availableProcessors()} | report file ${outFile} ===")
        val govs = (File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu[0-9]+")) } ?: emptyArray()).sortedBy { it.name.substring(3).toInt() }.joinToString(",") { d ->
            fun r(n: String) = try { File(d, "cpufreq/$n").readText().trim() } catch (_: Throwable) { "?" }
            "${d.name.substring(3)}:${r("scaling_governor")}/max${r("scaling_max_freq").toLongOrNull()?.div(1000) ?: "?"}/hw${r("cpuinfo_max_freq").toLongOrNull()?.div(1000) ?: "?"}MHz"
        }
        emit("[bench] cpufreq governor/scaling_max/cpuinfo_max: $govs")
    }

    private fun emit(line: String) { Log.i(TAG, line); out.append(line).append('\n') }

    private fun flush() {
        val f = outFile ?: return
        try { f.appendText(out.toString()) } catch (t: Throwable) { Log.w(TAG, "[bench] could not write ${f}: $t") }
        out.setLength(0)
    }
}
