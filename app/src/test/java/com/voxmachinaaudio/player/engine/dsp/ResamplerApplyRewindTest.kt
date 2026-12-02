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

import com.voxmachinaaudio.player.audio.ResamplerDescription
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.voxmachinaaudio.player.heretical.dsp.irOutputRoomFrames as hereticalIrRoom
import java.io.File
import kotlin.math.ceil

/**
 * Rite of the Even Interval G2: the resampler's Apply Now rewind covers the NEW kernel's tail, and the IR dispatcher's output room covers
 * its whole yield. Pure JVM.
 *
 * HAND FIGURES. Rewind, 44.1 -> 48 kHz, a description at a 22,050 Hz source with group delay 441 source frames (441 * 1000 / 22050 = 20.0 ms exactly) and block
 * latency 882 source frames (40.0 ms exactly): tail = ceil(20.0 + 40.0) = 60 ms; the stage's reservoir term is 500 ms, so
 * rewindMsFor = 560 ms; at 48 kHz that is 48,000 * 560 / 1000 = 26,880 frames, against the former 24,000 (500 ms). From a play position of
 * 100,000 output frames the seek target is 73,120 (was 76,000). IR room: 1 s at 44.1 kHz = 44,100 frames; P/Q = 160/147; yield =
 * ceil(44,100 * 160 / 147) = 48,000; no description -> 4,096 look-ahead fallback; + the cascade's 16,384 ring slack = 68,480.
 */
class ResamplerApplyRewindTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val seeks = ArrayList<Long>()
    private fun orchestrator() = DspApplyOrchestrator(scope, { seeks.add(it) })

    @After fun tearDown() { scope.cancel() }

    private fun session() = DspApplySessionConditions(sessionActive = true, isReservoirStrategy = true, isBitPerfect = false, isDsdTransport = false)

    private fun tailMs(groupFrames: Double, blockFrames: Double, src: Int, tgt: Int): Long {
        // The engine's own derivation, over the real ResamplerConfiguration.of with an injected description.
        val cfg = ResamplerConfiguration.of(ResamplePlan(src, tgt, filterMode = ResamplerFilterMode.MATHEMATICAL), channels = 2) { _, _, _, _ ->
            ResamplerDescription(0, groupFrames, blockFrames, 0L, 0L, 0L, 0L, 160, 147, emptyList())
        }
        assertTrue(cfg.described)
        // the ENGINE's derivation (PlaybackEngine.resamplerApplyTailMs): ceil(ceil(D + B frames) * 1000 / src), over the shared warm window; NOT ceil(D ms + B ms)
        return ceil(com.voxmachinaaudio.player.audio.source.WarmReplay.warmFrames(cfg.groupDelaySourceFrames, cfg.blockLatencySourceFrames, cfg.spanSourceFrames, false) * 1000.0 / src).toLong()
    }

    // TA1: the tail from the described figures is 60 ms (441 and 882 source frames at 22.05 kHz = 20.0 + 40.0 ms; the pair is 22,050 -> 48,000 so its cached description is its own); rewindMsFor(RESAMPLER, 60) = 500 + 60 = 560, never less than the former 500 for any
    //   non-negative tail (a negative tail is floored at 0: 500); from position 100,000 at 48 kHz the apply seeks to 73,120 (26,880 frames back) where the former constant gave 76,000; with NO override the
    //   stage's constant 500 still applies (24,000 back). The other stages (EQ 100 ms) are untouched by the resampler's tail. The orchestrator marks the seek ONCE and clears the dirty flag.
    //   A BRICKWALL-sized tail (145 ms) gives 645 ms = 30,960 frames at 48 kHz.
    // TA2: Apply Now rewinds far enough that the cold kernel's look-ahead has settled before the first owed frame, so the seam at the apply is not the kernel's warm-up.
    // TA3: DspApplyOrchestrator.applyNow(rewindMsOverride) / rewindMsFor; ApplyNowSeekMath.computeRewindTargetFrames; campaign section 2.4 (rewindMs per-call override from describe).
    @Test
    fun `the resampler apply rewinds the reservoir term plus the new kernel's tail, never less than before`() {
        val tail = tailMs(441.0, 882.0, 22_050, 48_000)
        assertEquals(60L, tail)
        val o = orchestrator()
        assertEquals(560L, o.rewindMsFor(DspApplyStage.RESAMPLER, tail))
        assertEquals(500L, o.rewindMsFor(DspApplyStage.RESAMPLER, -10L))
        assertEquals(645L, o.rewindMsFor(DspApplyStage.RESAMPLER, 145L))
        assertEquals(100L, o.rewindMsFor(DspApplyStage.EQ, 0L))

        o.markDirty(DspApplyStage.RESAMPLER)
        val r = o.applyNow(DspApplyStage.RESAMPLER, session(), inChain = true, currentTrackOutputFrames = 100_000L, outputSampleRateHz = 48_000,
            rewindMsOverride = o.rewindMsFor(DspApplyStage.RESAMPLER, tail))
        assertEquals(ApplyResult.Success, r)
        assertEquals(listOf(73_120L), seeks)

        o.markDirty(DspApplyStage.RESAMPLER)
        o.applyNow(DspApplyStage.RESAMPLER, session(), inChain = true, currentTrackOutputFrames = 100_000L, outputSampleRateHz = 48_000, rewindMsOverride = null)
        assertEquals("no override: the constant", 76_000L, seeks.last())

        assertEquals(100_000L - 30_960L, ApplyNowSeekMath.computeRewindTargetFrames(100_000L, 48_000, 645L))
        assertTrue(!o.isDirty(DspApplyStage.RESAMPLER))
    }

    // TA1: the engine's tail function derives ceil(groupDelayMs + blockLatencyMs) from ResamplerConfiguration.of's described fields (hand-checked above) and returns null when the description is unavailable, and the ViewModel
    //   hands the orchestrator `rewindMsFor(RESAMPLER, tail)` only for a non-null tail -- both pinned at their source lines (the engine and the ViewModel are not constructible on the JVM).
    //   An undescribed configuration (a host without the native layer) has described = false, which is the engine's null-tail arm.
    // TA2/TA3: PlaybackEngine.resamplerApplyTailMs; PlaybackViewModel.applyResamplerNow.
    @Test
    fun `the engine derives the tail from the description and the ViewModel applies it only when known`() {
        val root = listOf(File("app/src/main"), File("src/main")).first { it.isDirectory }
        fun src(rel: String) = File(root, "java/com/voxmachinaaudio/player/$rel").readText().replace("\r\n", "\n")
        val engine = src("engine/PlaybackEngine.kt")
        assertTrue(engine.contains("if (!cfg.described) return null"))
        // Even Interval G2: the tail is the WARM WINDOW the replay uses (D + B in linear phase; the description's SPAN in minimum phase, where D reads 0)
        assertTrue(engine.contains("cfg.groupDelaySourceFrames, cfg.blockLatencySourceFrames, cfg.spanSourceFrames,"))
        assertTrue(engine.contains("minimumPhase = mode.nativeValue == 1 || mode.nativeValue == 2,"))
        assertTrue(engine.contains("kotlin.math.ceil(warmSourceFrames * 1000.0 / src).toLong()"))
        val vm = src("ui/viewmodel/PlaybackViewModel.kt")
        assertTrue(vm.contains("rewindMsOverride = eng.resamplerApplyTailMs(parseResamplerFilterMode(_resampleFilterMode.value))"))
        assertTrue(vm.contains("?.let { tail -> dspApplyOrchestrator.rewindMsFor(DspApplyStage.RESAMPLER, tail) }"))
        val none = ResamplerConfiguration.of(ResamplePlan(30_001, 48_001), channels = 2) { _, _, _, _ -> null }
        assertTrue(!none.described)
    }

    // TA1: HAND FIGURES (Logis): the tail the Apply Now rewind covers is the successor's WARM WINDOW. Minimum phase reports group delay 0, so the description's SPAN is the window: a 44.1 kHz source, D 0, B 1,000, span 3,700 source
    //   frames gives ceil(3700 * 1000 / 44100) = 84 ms, and rewindMsFor = 500 + 84 = 584 ms (the 44.1 -> 48 minimum-phase figure); the same description read as LINEAR phase ignores the span (D + B = 1,000 frames = 23 ms -> 523 ms).
    //   Linear BRICKWALL at 44.1 -> 48 with D + B = 7,357 frames (the figure the device logs) = ceil(166.8) = 167 ms -> 667 ms. WarmReplay.warmFrames is the one formula, shared with the replay's own window (both trees).
    // TA2: Apply Now rewinds far enough that the cold kernel is warm before the first owed frame, for minimum phase as for linear.
    // TA3: PlaybackEngine.resamplerApplyTailMs via WarmReplay.warmFrames(minimumPhase); DspApplyOrchestrator.rewindMsFor.
    @Test
    fun `the apply tail is the warm window - the span in minimum phase, D plus B in linear`() {
        fun tail(d: Double, bl: Double, span: Double, minPhase: Boolean, src: Int): Long =
            ceil(com.voxmachinaaudio.player.audio.source.WarmReplay.warmFrames(d, bl, span, minPhase) * 1000.0 / src).toLong()
        fun tailH(d: Double, bl: Double, span: Double, minPhase: Boolean, src: Int): Long =
            ceil(com.voxmachinaaudio.player.heretical.transform.WarmReplay.warmFrames(d, bl, span, minPhase) * 1000.0 / src).toLong()
        val o = orchestrator()
        for (t in listOf(::tail, ::tailH)) {
            assertEquals(84L, t(0.0, 1_000.0, 3_700.0, true, 44_100))
            assertEquals(584L, o.rewindMsFor(DspApplyStage.RESAMPLER, t(0.0, 1_000.0, 3_700.0, true, 44_100)))
            assertEquals("linear phase ignores the span", 23L, t(0.0, 1_000.0, 3_700.0, false, 44_100))
            assertEquals(523L, o.rewindMsFor(DspApplyStage.RESAMPLER, t(0.0, 1_000.0, 3_700.0, false, 44_100)))
            assertEquals(167L, t(0.0, 7_357.0, 0.0, false, 44_100))
            // THE CASE THE TWO DERIVATIONS PART ON: B = 44.05 frames at 44.1 kHz. The engine rounds the FRAMES up first (45) and so reads ceil(45000/44100) = 2 ms; a millisecond-sum (44.05 * 1000 / 44100 = 0.9988 ms) would read 1.
            assertEquals("the engine rounds the frames up before it converts", 2L, t(0.0, 44.05, 0.0, false, 44_100))
            assertEquals("a naive millisecond sum would say 1", 1L, ceil(44.05 * 1000.0 / 44_100).toLong())
            assertEquals(667L, o.rewindMsFor(DspApplyStage.RESAMPLER, t(0.0, 7_357.0, 0.0, false, 44_100)))
        }
    }

    // TA1: irOutputRoomFrames(frames, r, R), both trees: the EXACT yield ceil(frames * P / Q) plus the cascade's 16,384-frame ring slack (minimum phase has no leading trim, so the whole-IR output is exactly the yield):
    //   1 s at 44.1 -> 48 kHz = 48,000 + 16,384 = 64,384 (hand figure); a non-lowest-terms pair is reduced (10,001 frames 48 -> 96 kHz: 20,002 + 16,384); the yield rounds UP (1 frame at 44.1 -> 48: 2 + 16,384);
    //   44.1 -> 768 kHz (P/Q = 2560/147): 1,000,000 frames -> 17,414,966 + 16,384 (17,414,965.99 rounded up); irYieldFrames is that one reduction. (G1-C: the former `IR_MAX_OUTPUT_FRAMES == 2^24` pin is
    //   RETIRED with the refusal it named -- see `the 2^24 IR refusal is retired from both dispatchers` below and IrYieldCapTest for the cap that replaces it.)
    // TA2: the one-call IR resample is given room for everything the cascade will emit, so no frame of the IR is dropped.
    // TA3: irOutputRoomFrames / irYieldFrames (engine and heretical copies); resampler_cascade.cpp kRingSlackFrames (the 16,384-frame floor of ringSlackFrames(), resampler_cascade.h) = 16384.
    @Test
    fun `the IR output room covers the whole yield, in both trees`() {
        val engine: (Int, Int, Int) -> Int = ::irOutputRoomFrames
        val heretical: (Int, Int, Int) -> Int = ::hereticalIrRoom
        for (room in listOf(engine, heretical)) {
            assertEquals(64_384, room(44_100, 44_100, 48_000))
            assertEquals(20_002 + 16_384, room(10_001, 48_000, 96_000))
            assertEquals(2 + 16_384, room(1, 44_100, 48_000))
            assertEquals(17_414_966 + 16_384, room(1_000_000, 44_100, 768_000))
        }
        assertEquals(17_414_966L, irYieldFrames(1_000_000, 44_100, 768_000))
    }

    // TA1: SOURCE PIN, both trees (host-only; skipped loudly off-tree): with comments stripped, neither engine/dsp/IrResampleDispatcher.kt nor heretical/dsp/IrResampleDispatcher.kt names
    //   IR_MAX_OUTPUT_FRAMES, the literal 16_777_216 / 16777216 (2^24), or the refusal message "refused: output would exceed". POSITIVE CONTROL: the same scan finds all three in a planted copy of the
    //   pre-G1-C guard, and finds nothing in that copy once its comments are the only place the names appear.
    // TA2: a listener who loads a long impulse response (e.g. 21.8 s at 8 kHz, which the loader accepts) while the DAC runs at 768 kHz gets the reverb loaded (its leading 65,536 taps, as the convolver
    //   takes) instead of "resample failed": the size refusal is gone from both lanes. The device tests (IrYieldCapInstrumentedTest, both lanes) prove the loaded result; this pin proves the old door is shut.
    // TA3: invariant I-C6 ("the dispatcher returns a result, never a size refusal"); Regent ruling P-6, 2026-11-01 ("the 2^24 refusal retired"); the Wayward Rite twin rule (both lanes move together).
    @Test
    fun `the 2^24 IR refusal is retired from both dispatchers`() {
        val names = listOf("IR_MAX_OUTPUT_FRAMES", "16_777_216", "16777216", "refused: output would exceed")
        fun stripKotlinComments(t: String) = t.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
        fun hits(t: String) = names.filter { stripKotlinComments(t).contains(it) }
        val planted = "if (irYieldFrames(n, r, rr) > IR_MAX_OUTPUT_FRAMES) {\n  Log.w(\"x\", \"refused: output would exceed\")\n  return null\n}\ninternal const val IR_MAX_OUTPUT_FRAMES = 16_777_216L\n"
        assertEquals("the scan must see the pre-G1-C guard", listOf("IR_MAX_OUTPUT_FRAMES", "16_777_216", "refused: output would exceed"), hits(planted))
        assertEquals("names in comments only are not the guard", emptyList<String>(), hits("// was IR_MAX_OUTPUT_FRAMES = 16_777_216L\n/* refused: output would exceed */\n"))
        val root = listOf(File("app/src/main"), File("src/main")).firstOrNull { it.isDirectory }
        if (root == null) {
            println("SKIPPED LOUDLY: app/src/main not on disk from ${System.getProperty("user.dir")}")
            return
        }
        for (rel in listOf("engine/dsp/IrResampleDispatcher.kt", "heretical/dsp/IrResampleDispatcher.kt")) {
            val f = File(root, "java/com/voxmachinaaudio/player/$rel")
            assertTrue("$rel must exist", f.isFile)
            assertEquals("$rel still carries the 2^24 refusal", emptyList<String>(), hits(f.readText().replace("\r\n", "\n")))
        }
    }
}
