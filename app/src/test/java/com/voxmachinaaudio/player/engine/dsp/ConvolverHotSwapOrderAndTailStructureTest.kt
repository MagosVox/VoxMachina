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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Equal Depth, G2 audit: the room convolver's HOT-SWAP ORDER, and the plumbing of the end-of-stream tail frames.
 *
 * DECLARED SEAMS. DspChainManager.applyConvolverHotSwap builds a ConvolverProcessor, which has no JVM fallback (its constructor is a JNI
 * call), and the EQ's tail comes from a native state; neither can run on the JVM. So, as the Serialized Handle tests do, this is a text
 * pin of the ordering and the wiring (the surface under test is not JVM-constructable). The behavioural proofs live in the host gtests
 * (EqualDepthGoldens: EqGetTailFramesReportsTheLiveBlock, GraphicTailFlushEmitsTheLastProgramFrames) and on the device bench.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class ConvolverHotSwapOrderAndTailStructureTest {

    private fun text(path: String): String {
        val c = listOf(File(path), File("app/$path"), File("../app/$path")).firstOrNull { it.exists() } ?: error("not found: $path")
        return c.readText().replace("\r\n", "\n")
    }

    private fun body(src: String, decl: String): String {
        val at = src.indexOf(decl)
        assertTrue("$decl not found", at >= 0)
        val open = src.indexOf('{', at)
        var depth = 0
        var k = open
        while (k < src.length) {
            if (src[k] == '{') depth++ else if (src[k] == '}' && --depth == 0) break
            k++
        }
        return src.substring(open, k + 1)
    }

    /**
     * TA1 (what tested): the RETARGETED hot-swap order (the G2 hand-off replaced destroy / construct for an IR swap). In DspChainManager: (a) a successful IR swap on a live room processor does NOT destroy or unlink
     *   it: flipConvolverKernel's success path is `existing.commitFlip(kernel)`, the watcher, then `return`, and the only `unlinkConvolver` / `.destroy()` calls in that function sit AFTER the refusal text (`discardFlip`), never
     *   before the commit; (b) the first install still BUILDS before it publishes: installNewConvolver constructs `ConvolverProcessor(` before `synchronized(convolverHotSwapLock)` and publishes (`activeConvolverProcessor
     *   = processor`) only inside the key check, with the stale-install destroy after the lock; (c) the old applyConvolverHotSwap body no longer constructs a processor itself (`ConvolverProcessor(` appears in
     *   installNewConvolver only). The full order and keys are pinned in StageEdgeWiringStructureTest.
     * TA2 (user-observable): replacing the room-correction file mid-song keeps the old correction sounding while the new one is warmed, then crossfades into it; nothing is torn down and rebuilt under the music.
     * TA3 (semantics): campaign 13.35 H1 and 13.43 P1-2 ("the IR swap is a warm flip, a crossfade, never a hard commit; nulled then constructed retires", arch.DSP.2 as amended) and the G2 audit's build-first order, retargeted from the pre-hand-off shape.
     */
    @Test
    fun `an IR swap commits a warm flip and never destroys the live processor and a first install builds before it publishes`() {
        val src = text("src/main/java/com/voxmachinaaudio/player/engine/dsp/DspChainManager.kt").replace("\r\n", "\n")
        val swap = body(src, "private fun flipConvolverKernel(")
        val commit = swap.indexOf("existing.commitFlip(kernel)")
        val refusal = swap.indexOf("discardFlip(it)", commit)
        assertTrue("commit site not found", commit > 0 && refusal > commit)
        assertTrue("no unlink or destroy may precede the commit", !swap.substring(0, commit).contains("unlinkConvolver(") && !swap.substring(0, commit).contains(".destroy()"))
        val install = body(src, "private fun installNewConvolver(")
        val build = install.indexOf("ConvolverProcessor(")
        val lock = install.indexOf("synchronized(convolverHotSwapLock)")
        val publish = install.indexOf("activeConvolverProcessor = processor")
        val stale = install.indexOf("if (!installed) processor.destroy()")
        assertTrue("construct before the lock before the publish before the stale destroy", build in 0 until lock && lock < publish && publish < stale)
        val hot = body(src, "fun applyConvolverHotSwap()")
        assertTrue("applyConvolverHotSwap no longer constructs a processor", !hot.contains("ConvolverProcessor("))
        // Two construction sites: the live install, and (cure round, P1-2 seam) the session build's buildSessionConvolver, which SessionCreationDispatcher calls.
        val sites = Regex("""[^A-Za-z]ConvolverProcessor\(""").findAll(src).map { it.range.first }.toList()
        assertEquals("ConvolverProcessor( is constructed in installNewConvolver and buildSessionConvolver only", 2, sites.size)
        val sessionBuild = src.indexOf("internal fun buildSessionConvolver(")
        assertEquals("one site in buildSessionConvolver", 1, sites.count { it in sessionBuild until src.indexOf("private fun installNewConvolver(") })
        assertEquals("one site in installNewConvolver", 1, sites.count { it in src.indexOf(install) until src.indexOf(install) + install.length })
    }

    /**
     * TA1 (what tested): the tail plumbing as text: eq_processor_jni.cpp exports `nativeTailFrames` for BOTH Kotlin bridges (audio.NativeEqBridge and heretical.native.NativeEqBridge) and
     *   calls eq_get_tail_frames; both bridges declare `external fun nativeTailFrames(handle: Long): Int`; each EqProcessor's `tailFrames` is block + the live FIR's taps - 1, both read from the native state (JVM fallback 0, 0 after destroy; Anchored Ceiling cure round: the engine's is the larger of both forms in a window, NativeForm's tail and prime stay one block);
     *   each ConvolverProcessor's `tailFrames` is block + live taps - 1 (Anchored Ceiling G2: the engine's follows the playing form and the larger of both in a flip window, 0 after destroy and once retire-due; the heretical one has no fade and bakes its IR at construction), WetForm.tailFrames stays one block, and the live EqProcessor reports 0 on the JVM.
     * TA2 (user-observable): the number of frames the end-of-stream drain feeds is read from the stages that hold the audio, so it is right at every sample rate (for the EQ, 256 or 1,024 plus its 4,096 to 65,536 taps - 1) and is
     *   never a number someone remembered.
     * TA3 (semantics): the G2 audit's tail contract (nativeTailFrames returns what eq_process still holds back) and the interface symmetry of the two JNI bridges.
     */
    @Test
    fun `tail frames are read from the live stages through both bridges`() {
        val jni = text("src/main/cpp/eq_processor_jni.cpp")
        assertTrue(jni.contains("eq_get_tail_frames"))
        assertTrue("audio bridge export", jni.contains("Java_com_voxmachinaaudio_player_audio_NativeEqBridge_nativeTailFrames"))
        assertTrue("heretical bridge export", jni.contains("Java_com_voxmachinaaudio_player_heretical_native_NativeEqBridge_nativeTailFrames"))
        for (bridge in listOf("src/main/java/com/voxmachinaaudio/player/audio/NativeEqBridge.kt", "src/main/java/com/voxmachinaaudio/player/heretical/native/NativeEqBridge.kt"))
            assertTrue("$bridge declares nativeTailFrames", text(bridge).contains("external fun nativeTailFrames(handle: Long): Int"))
        for (eq in listOf("engine/dsp/EqProcessor.kt", "heretical/dsp/EqProcessor.kt")) {
            val s = text("src/main/java/com/voxmachinaaudio/player/$eq")
            val b = body(s.substring(Regex("""\n    val tailFrames: Int\n""").find(s)!!.range.first), "val tailFrames: Int")
            assertTrue("$eq returns 0 without a native library", b.contains("!nativeAvailable") && b.contains("return 0"))
        }
        // Anchored Ceiling cure round (Errant P2-1): the EQ's processor-level figure is block + the live FIR's taps - 1 in BOTH lanes, both numbers read from the native
        // state (the figure's behaviour is pinned in EqTailFigureTest and EqRoomTailPathTest; the native truth in the host gtest TheGraphicEqsLastNonzeroOutputLands...).
        val eqEngine = text("src/main/java/com/voxmachinaaudio/player/engine/dsp/EqProcessor.kt")
        val eqEngineGetter = body(eqEngine.substring(Regex("""\n    val tailFrames: Int\n""").find(eqEngine)!!.range.first), "val tailFrames: Int")
        assertTrue("engine EQ: the getter reads the per-state figure", eqEngineGetter.contains("endOfStreamTail(handle)"))
        assertTrue("engine EQ: the larger of primary and incoming during the window", eqEngineGetter.contains("incomingForm?.let { endOfStreamTail(it.handle) }"))
        val tailHelper = body(eqEngine, "private fun endOfStreamTail(handle: Long): Int")
        assertTrue("engine EQ: block from the native state", tailHelper.contains("ops.tailFrames(handle)"))
        assertTrue("engine EQ: block + taps - 1, 0 when not graphic-live", tailHelper.contains("if (block == 0) 0 else block + ops.firTaps(handle) - 1"))
        assertTrue("engine EQ: NativeForm.tailFrames stays the one-block latency the stage crossfader reads",
            eqEngine.contains("override val tailFrames: Int get() = ops.tailFrames(handle)"))
        assertTrue("engine EQ: NativeForm.primeFrames stays the block less what drained",
            eqEngine.contains("override val primeFrames: Int get() = maxOf(0, ops.tailFrames(handle) - drained)"))
        val eqHeretical = text("src/main/java/com/voxmachinaaudio/player/heretical/dsp/EqProcessor.kt")
        val eqHereticalGetter = body(eqHeretical.substring(Regex("""\n    val tailFrames: Int\n""").find(eqHeretical)!!.range.first), "val tailFrames: Int")
        assertTrue("heretical EQ: block from the native state", eqHereticalGetter.contains("NativeEqBridge.nativeTailFrames(handle)"))
        assertTrue("heretical EQ: block + taps - 1, 0 when not graphic-live",
            eqHereticalGetter.contains("if (block == 0) 0 else block + NativeEqBridge.nativeFirTaps(handle) - 1"))
        // Rite of the Anchored Ceiling G2 (D1): the processor-level figure is block + taps - 1 in BOTH lanes (the figure's behaviour is pinned in ConvolverTailFigureTest).
        val engine = text("src/main/java/com/voxmachinaaudio/player/engine/dsp/ConvolverProcessor.kt")
        val engineGetter = body(engine.substring(Regex("""
    val tailFrames: Int
""").find(engine)!!.range.first), "val tailFrames: Int")
        assertTrue("engine: 0 after destroy and once retire-due", engineGetter.contains("nativeHandle.get() == 0L || isRetireDue") && engineGetter.contains("return 0"))
        assertTrue("engine: the figure follows the playing form, the larger of both during the window",
            Regex("""if \(phase == Phase\.WINDOW\) maxOf\(primaryTaps, incomingTaps\) else primaryTaps""").containsMatchIn(engineGetter))
        assertTrue("engine: block + taps - 1", Regex("""blockSize \+ \w+ - 1""").containsMatchIn(engineGetter))
        assertTrue("engine: the old one-block-only getter text is gone", !Regex("""val tailFrames: Int\s*get\(\) = if \(nativeHandle\.get\(\) == 0L \|\| isRetireDue\) 0 else blockSize\s*
""").containsMatchIn(engine))
        assertTrue("engine: primaryTaps is seeded from the construction IR", engine.contains("var primaryTaps: Int = ir.taps"))
        assertTrue("engine: the window promotion moves primaryTaps with the form", Regex("""primary = inc\s*
\s*primaryTaps = incomingTaps""").containsMatchIn(engine))
        assertTrue("engine: WetForm.tailFrames stays the one-block latency the stage crossfader reads",
            Regex("""override val tailFrames: Int get\(\) = blockSize\s*
""").containsMatchIn(engine))
        val heretical = text("src/main/java/com/voxmachinaaudio/player/heretical/dsp/ConvolverProcessor.kt")
        assertTrue("heretical: block + irTaps - 1, 0 after destroy",
            Regex("""val tailFrames: Int\s*get\(\) = if \(nativeHandle\.get\(\) == 0L\) 0 else blockSize \+ irTaps - 1""").containsMatchIn(heretical))
        assertTrue("heretical: irTaps is the construction IR's taps", heretical.contains("val irTaps: Int = ir.taps"))
        // The JVM fallback EqProcessor owes no tail.
        val eq = EqProcessor(44100)
        assertEquals(0, eq.tailFrames)
        eq.destroy()
        assertEquals(0, eq.tailFrames)
    }
}
