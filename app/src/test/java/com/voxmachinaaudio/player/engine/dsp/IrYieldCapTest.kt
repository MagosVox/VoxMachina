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
import com.voxmachinaaudio.player.heretical.dsp.ceiling as hereticalCeiling
import com.voxmachinaaudio.player.heretical.dsp.irInputCapFrames as hereticalIrInputCapFrames
import com.voxmachinaaudio.player.heretical.dsp.irOutputRoomFrames as hereticalIrOutputRoomFrames

/**
 * Rite of the Even Interval G1-C, invariant I-C6 (Regent ruling P-6, 2026-11-01): the IR yield is CAPPED at what the convolver accepts
 * (the room's `ceiling(targetRate)` = min(131,072, 65,536 * 768,000 / targetRate) taps, plus the kernel's tail; Rite of the Anchored Ceiling G1 re-derived every figure below from it) on both lanes, and the 2^24 refusal is retired. Pure JVM pins of
 * `irInputCapFrames(sourceRate, targetRate, spanSourceFrames, blockLatencySourceFrames, ceilingTaps)` = ceil(ceilingTaps * Q / P) + ceil(span) + ceil(blockLatency)
 * (negative figures count 0; NaN and +Infinity are unbounded and saturate, and the dispatcher refuses a non-finite figure before it calls this) and `irOutputRoomFrames`, both lanes. The dispatcher feeds min(IR frames, irInputCapFrames(...)) with the two figures read
 * live from describe v3 (slots 14 and 5); describe needs the native library, so here the figures are LITERALS: the Primus's hand figures for the two
 * 768 kHz pairs (8000 -> 768000: span 867, block latency 3,586; 44100 -> 768000: span 875, block latency 3,709, each already whole frames) and 0 / 0
 * elsewhere (the output side alone: the SMALLEST cap any non-negative figures can give, so "fed whole at 0 / 0" implies "fed whole" for every real
 * description). [fed] restates the dispatcher's min(...) composition; that the dispatcher really performs it, with the live figures, is the device
 * half's to prove (IrYieldCapInstrumentedTest / HereticalIrYieldCapInstrumentedTest: prefix identity, the formerly refused IR at exactly the ceiling's taps).
 *
 * HAND FIGURES (exact integers; the yield of n input frames is ceil(n * P / Q) with P/Q the reduced pair):
 * - 8000 -> 768000, P/Q = 96/1: 262,144 frames -> 25,165,824 (> 2^24 = 16,777,216: the case refused before G1-C). 96 * 682 = 65,472 < 65,536 <= 96 * 683 = 65,568:
 *   the output side is 683. With the figures: 683 + 867 + 3,586 = 5,136 fed; room 5,136 * 96 + 16,384 = 509,440 frames (4,075,520 B stereo float32).
 * - 44100 -> 768000, P/Q = 2560/147: 262,144 frames -> ceil(671,088,640 / 147) = 4,565,229. Output side ceil(9,633,792 / 2,560) = 3,764 (3,763 frames yield 65,533,
 *   3,764 yield 65,550). With the figures: 3,764 + 875 + 3,709 = 8,348 fed; room ceil(21,370,880 / 147) = 145,381 + 16,384 = 161,765 frames (1,294,120 B stereo); the span moved 873 -> 875 with the Surpassing Measure design constants (kPolyImageIntoTransition 0.7 -> 0.5, kHalfbandMarginDb -30 -> -10).
 * - The ceiling (hand, the ceiling formula over the reduced target): 768 kHz 65,536; 384 kHz and every lower rate 131,072.
 * - 96000 -> 48000, P/Q = 1/2, ceiling 131,072: 262,144 frames -> 131,072, exactly the ceiling (fits whole); output side 131,072 * 2 = 262,144; room at 0 / 0: 131,072 + 16,384 = 147,456.
 * - 44100 -> 384000, P/Q = 1280/147, ceiling 131,072: 262,144 frames -> ceil(335,544,320 / 147) = 2,282,615; output side ceil(131,072 * 147 / 1,280) = ceil(19,267,584 / 1,280) = 15,053 (15,052.8);
 *   15,053 frames yield ceil(19,267,840 / 147) = 131,074 (>= 131,072); room at 0 / 0: 131,074 + 16,384 = 147,458.
 * - 48000 -> 96000, P/Q = 2/1, ceiling 131,072: output side 65,536; 65,536 frames yield exactly 131,072 (the boundary: fits whole); 65,537 frames -> 131,074.
 * - 192000 -> 44100, P/Q = 147/640, ceiling 131,072: output side ceil(83,886,080 / 147) = 570,654 > 262,144 (the loader's cap): every loader-lawful IR is fed whole; 262,144 frames yield 60,212.
 * - 44100 -> 48000, P/Q = 160/147, ceiling 131,072: output side ceil(19,267,584 / 160) = 120,423 (120,422.4); 4,096 frames yield ceil(655,360 / 147) = 4,459.
 * - The allocation bound (Senioris ruling 2, §11.50: per allocation, each of the dispatcher's three arrays <= (ceiling + tail + slack) x channels): with S, B the
 *   rounded-up figures, ceil(fed * P / Q) <= ceiling + ceil(P / Q) + ceil((S + B) * P / Q), so the room is at most ceiling + ceil(P/Q) + ceil((S + B) P / Q) + 16,384:
 *   8 -> 768 kHz 65,536 + 96 + 96 * 4,453 = 427,488 + 16,384 = 509,504 (room 509,440); 44.1 -> 768 kHz 65,536 + 18 + ceil(11,735,040 / 147) = 79,831 + 16,384 = 161,769 (room 161,765).
 */
class IrYieldCapTest {

    private companion object {
        const val CEILING_768K = 65_536L        // ceiling(768_000), hand: 65,536 * 768,000 / 768,000
        const val CEILING_TOP = 131_072L        // ceiling at 384 kHz and below
        const val LOADER_MAX_FRAMES = 262_144   // ConvolverIrLoader.MAX_FILE_FRAMES, the WavParser cap in both loaders (its own literal)

        /** The described figures (span, block latency) used here, as literals: the Primus's hand figures where given, else 0 / 0 (the output side alone). */
        val FIGURES = mapOf((8_000 to 768_000) to (867.0 to 3_586.0), (44_100 to 768_000) to (875.0 to 3_709.0))
    }

    private val capOfFigures get() = listOf<Pair<String, (Int, Int, Double, Double) -> Long>>(
        "engine" to { r, rr, s, b -> irInputCapFrames(r, rr, s, b, ceiling(rr)) },
        "heretical" to { r, rr, s, b -> hereticalIrInputCapFrames(r, rr, s, b, hereticalCeiling(rr)) },
    )
    private val roomOf get() = listOf<Pair<String, (Int, Int, Int) -> Int>>(
        "engine" to ::irOutputRoomFrames, "heretical" to ::hereticalIrOutputRoomFrames,
    )

    /** The dispatcher's composition over the literal figures: min(IR frames, irInputCapFrames(pair, span, blockLatency)). */
    private fun fed(cap: (Int, Int, Double, Double) -> Long, n: Int, r: Int, rr: Int): Int {
        val (span, bl) = FIGURES[r to rr] ?: (0.0 to 0.0)
        return minOf(n.toLong(), cap(r, rr, span, bl)).toInt()
    }

    /** The test's own exact yield (NOT the production irYieldFrames): ceil(n * P / Q) over the reduced pair, cross-checked by the hand figures above. */
    private fun yieldOf(n: Int, r: Int, rr: Int): Long {
        var a = r; var b = rr
        while (b != 0) { val t = a % b; a = b; b = t }
        val p = (rr / a).toLong(); val q = (r / a).toLong()
        return (n.toLong() * p + q - 1) / q
    }

    // TA1: the test's own yield function reproduces every hand figure in the class KDoc (25,165,824; 4,565,229; 65,533 / 65,550; 131,072; 65,536 / 65,538; 60,212; 4,459; 96 * 683 = 65,568;
    //   5,136 * 96 = 493,056; ceil(8,348 * 2,560 / 147) = 145,381), so the checks below that use it are anchored to hand arithmetic, not to production code.
    // TA2: guards every cap pin below from being self-oracled: if the test's own yield arithmetic were wrong, a wrong cap could be "confirmed" by it and a listener's long IR could load
    //   shortened (or a load could over-allocate) with the pins green.
    // TA3: attestation charter, no self-oracled expectation (the yield is re-derived here and pinned to literals).
    @Test
    fun `the test's yield arithmetic reproduces the hand figures`() {
        assertEquals(25_165_824L, yieldOf(LOADER_MAX_FRAMES, 8_000, 768_000))
        assertTrue("the formerly refused case exceeds 2^24", yieldOf(LOADER_MAX_FRAMES, 8_000, 768_000) > 16_777_216L)
        assertEquals(65_472L, yieldOf(682, 8_000, 768_000))
        assertEquals(65_568L, yieldOf(683, 8_000, 768_000))
        assertEquals(4_565_229L, yieldOf(LOADER_MAX_FRAMES, 44_100, 768_000))
        assertEquals(65_533L, yieldOf(3_763, 44_100, 768_000))
        assertEquals(65_550L, yieldOf(3_764, 44_100, 768_000))
        assertEquals(131_072L, yieldOf(LOADER_MAX_FRAMES, 96_000, 48_000))
        assertEquals(65_536L, yieldOf(131_071, 96_000, 48_000))
        assertEquals(65_536L, yieldOf(32_768, 48_000, 96_000))
        assertEquals(65_538L, yieldOf(32_769, 48_000, 96_000))
        assertEquals(60_212L, yieldOf(LOADER_MAX_FRAMES, 192_000, 44_100))
        assertEquals(4_459L, yieldOf(4_096, 44_100, 48_000))
        assertEquals(493_056L, yieldOf(5_136, 8_000, 768_000))
        assertEquals(145_346L, yieldOf(8_346, 44_100, 768_000))
        assertEquals(145_381L, yieldOf(8_348, 44_100, 768_000))
    }

    // TA1: irInputCapFrames at the dispatcher's own ceiling(targetRate), both lanes, EXACT hand figures: with span 0 and block latency 0 it is the output side alone, ceil(ceiling * Q / P): 8 -> 768 kHz 683; 44.1 -> 768 kHz 3,764;
    //   96 -> 48 kHz 262,144; 48 -> 96 kHz 65,536; 192 -> 44.1 kHz 570,654; 44.1 -> 48 kHz 120,423; 44.1 -> 384 kHz 15,053. With the Primus's figures: 8 -> 768 kHz 683 + 867 + 3,586 = 5,136; 44.1 -> 768 kHz
    //   3,764 + 875 + 3,709 = 8,348. Fractional figures round UP: span 100.2, block latency 2,048.0 at 44.1 -> 768 kHz -> 3,764 + 101 + 2,048 = 5,913. Negative figures (and -Infinity) count 0
    //   (8 -> 768 kHz with -5.0, -Infinity -> 683); NaN and saturation are pinned in the next test.
    // TA2: the leading part of a long IR the load resamples is exactly enough to fill the convolver's ceiling (65,536 at 768 kHz, 131,072 at 384 kHz and below) plus the cascade's own block look-behind, no less (a shorter reverb or a
    //   re-rounded tail) and no more (wasted memory and load time).
    // TA3: invariant I-C6 (prefix identity rests on feeding every input frame the first ceiling outputs' overlap-save blocks read; bounded allocation). Mutations: Q / P rounded down
    //   (682 at 96x), the figures truncated instead of rounded up (5,912), P and Q swapped, a negative figure subtracted from the output side -> a pin fails.
    @Test
    fun `irInputCapFrames is the output side plus the rounded-up figures, both lanes`() {
        for ((lane, cap) in capOfFigures) {
            assertEquals("$lane 8->768", 683L, cap(8_000, 768_000, 0.0, 0.0))
            assertEquals("$lane 44.1->768", 3_764L, cap(44_100, 768_000, 0.0, 0.0))
            assertEquals("$lane 96->48", 262_144L, cap(96_000, 48_000, 0.0, 0.0))
            assertEquals("$lane 48->96", 65_536L, cap(48_000, 96_000, 0.0, 0.0))
            assertEquals("$lane 192->44.1", 570_654L, cap(192_000, 44_100, 0.0, 0.0))
            assertEquals("$lane 44.1->48", 120_423L, cap(44_100, 48_000, 0.0, 0.0))
            assertEquals("$lane 44.1->384", 15_053L, cap(44_100, 384_000, 0.0, 0.0))
            assertEquals("$lane 8->768 with the Primus's figures", 5_136L, cap(8_000, 768_000, 867.0, 3_586.0))
            assertEquals("$lane 44.1->768 with the Primus's figures", 8_348L, cap(44_100, 768_000, 875.0, 3_709.0))
            assertEquals("$lane 44.1->768 fractional figures round up", 5_913L, cap(44_100, 768_000, 100.2, 2_048.0))
            assertEquals("$lane negative figures count 0", 683L, cap(8_000, 768_000, -5.0, Double.NEGATIVE_INFINITY))
        }
    }

    // TA1: (G1-C fixup wave, Logis P2-3: the function no longer reads a NaN figure as 0.) irInputCapFrames never WRAPS and never reads an unbounded figure as small, both lanes, EXACT figures:
    //   huge finite figures add exactly while the sum fits (8 -> 768 kHz with span = block latency = 1e18: 683 + 10^18 + 10^18 = 2,000,000,000,000,000,683); a sum past Long.MAX_VALUE is held
    //   at Long.MAX_VALUE (5e18 + 5e18; Double.MAX_VALUE); +Infinity and NaN are unbounded (Long.MAX_VALUE), never 0 and never negative; -Infinity and negatives count 0. So the dispatcher's
    //   min(IR frames, cap) is the whole IR for an absurd figure -- a positive allocation, bounded only by that IR's whole yield (no tighter bound is enforced; a hardening docketed,
    //   fixup Logis P2-1) -- never a negative or zero size.
    // TA2: a corrupt or absurd description can never make an IR load allocate a negative or wrapped-around buffer (a crash at load), nor feed fewer frames than the convolver needs (a silently
    //   shortened reverb).
    // TA3: invariant I-C6 (bounded allocation, per allocation: Senioris ruling 2); Logis P2-3 (§11.51). Mutations: a plain `+` (wraps to negative at 5e18 + 5e18), NaN -> 0 (reads an unbounded
    //   figure as "no tail"), Double.toInt() anywhere (wraps at 2^31) -> a pin fails.
    @Test
    fun `irInputCapFrames saturates instead of wrapping and reads no unbounded figure as small, both lanes`() {
        for ((lane, cap) in capOfFigures) {
            assertEquals("$lane 1e18 + 1e18 adds exactly", 2_000_000_000_000_000_683L, cap(8_000, 768_000, 1e18, 1e18))
            assertEquals("$lane 5e18 + 5e18 saturates", Long.MAX_VALUE, cap(8_000, 768_000, 5e18, 5e18))
            assertEquals("$lane Double.MAX_VALUE saturates", Long.MAX_VALUE, cap(44_100, 768_000, Double.MAX_VALUE, 0.0))
            assertEquals("$lane +Infinity is unbounded", Long.MAX_VALUE, cap(44_100, 768_000, 0.0, Double.POSITIVE_INFINITY))
            assertEquals("$lane NaN is unbounded, never 0", Long.MAX_VALUE, cap(8_000, 768_000, Double.NaN, 0.0))
            assertEquals("$lane the dispatcher's min feeds the whole IR for an absurd figure", LOADER_MAX_FRAMES.toLong(), minOf(LOADER_MAX_FRAMES.toLong(), cap(8_000, 768_000, 5e18, 5e18)))
        }
    }

    // TA1: SOURCE PIN, both lanes (describe is native and the dispatcher has no seam to inject a description, so the refusal is pinned in the source and its arithmetic above): in
    //   NativeIrResampleDispatcher.resample (engine/dsp and heretical/dsp IrResampleDispatcher.kt, comments stripped), a check that BOTH described figures are finite
    //   (`spanSourceFrames.isFinite()` and `blockLatencySourceFrames.isFinite()`) is followed by `return null` and comes BEFORE the first call of irInputCapFrames, irOutputRoomFrames,
    //   `FloatArray(` (the dispatcher's allocation token, Logis P2-3; other spellings such as `FloatArray (n)` or `copyOf(n)` are not scanned -- declared) and nativeCreate -- so a non-finite figure refuses before any sizing or allocation. POSITIVE CONTROLS: the order check fails on a planted
    //   body whose check comes after the sizing, and on one that allocates a FloatArray before the check.
    // TA2: a corrupt description refuses the IR load (the listener is told the resample failed) instead of sizing a buffer from NaN or Infinity.
    // TA3: Logis P2-3 (§11.51: "a non-finite describe figure -> refusal"); I-C6. Declared limit: a structural pin, not a run; the run-time proof would need a description seam.
    @Test
    fun `a non-finite described figure refuses before any sizing, both lanes`() {
        fun strip(t: String) = t.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
        fun refusesFirst(body: String): Boolean {
            val check = Regex("""!\s*description\.spanSourceFrames\.isFinite\(\)\s*\|\|\s*!\s*description\.blockLatencySourceFrames\.isFinite\(\)""").find(body) ?: return false
            val ret = body.indexOf("return null", check.range.last)
            val firstUse = listOf("irInputCapFrames(", "irOutputRoomFrames(", "FloatArray(", "nativeCreate(").map { body.indexOf(it, 0) }.filter { it >= 0 }.minOrNull() ?: return false
            return ret in 0 until firstUse
        }
        assertTrue("control: a planted refusal-first body passes",
            refusesFirst("if (!description.spanSourceFrames.isFinite() || !description.blockLatencySourceFrames.isFinite()) { return null }\nval f = irInputCapFrames(r, rr, s, b)\nval h = nativeCreate()"))
        assertTrue("control: a check after the sizing fails",
            !refusesFirst("val f = irInputCapFrames(r, rr, s, b)\nif (!description.spanSourceFrames.isFinite() || !description.blockLatencySourceFrames.isFinite()) { return null }"))
        assertTrue("control: an allocation before the check fails",
            !refusesFirst("val scratch = FloatArray(n)\nif (!description.spanSourceFrames.isFinite() || !description.blockLatencySourceFrames.isFinite()) { return null }\nval f = irInputCapFrames(r, rr, s, b)"))
        val root = listOf(java.io.File("app/src/main"), java.io.File("src/main")).firstOrNull { it.isDirectory }
        if (root == null) { println("SKIPPED LOUDLY: app/src/main not on disk from ${System.getProperty("user.dir")}"); return }
        for (rel in listOf("engine/dsp/IrResampleDispatcher.kt", "heretical/dsp/IrResampleDispatcher.kt")) {
            val text = strip(java.io.File(root, "java/com/voxmachinaaudio/player/$rel").readText().replace("\r\n", "\n"))
            val body = text.substring(text.indexOf("override fun resample("))
            assertTrue("$rel: a non-finite figure must refuse (return null) before irInputCapFrames / irOutputRoomFrames / FloatArray( / nativeCreate", refusesFirst(body))
        }
    }

    // TA1: for an IR whose WHOLE yield fits the convolver (yield <= the ceiling at the target), min(IR, cap) feeds the WHOLE IR even at the smallest possible cap (figures 0 / 0), both lanes:
    //   (4,096, 44.1 -> 48 kHz) -> 4,096; (262,144, 192 -> 44.1 kHz, yield 60,212) -> 262,144; (262,144, 96 -> 48 kHz, yield exactly 131,072 = the ceiling) -> 262,144; the boundary (65,536, 48 -> 96 kHz, yield exactly 131,072) -> 65,536; a 1-frame IR -> 1.
    // TA2: a listener's IR that already fit the convolver loads exactly as it did before G1-C: same length, same taps -- no reverb tail is shortened by the new cap.
    // TA3: invariant I-C6 ("the loader's final IR is unchanged for every IR whose full yield fit the old cap" -- the sub-case where it fits the ceiling, so nothing at all may be cut).
    //   Mutations: a cap of ceiling input frames (not output), the output side rounded down at the boundary (65,535), or a cap applied unconditionally -> a pin fails.
    @Test
    fun `an IR whose whole yield fits the ceiling is fed whole, both lanes`() {
        for ((lane, cap) in capOfFigures) {
            assertEquals("$lane 4096 @ 44.1->48", 4_096, fed(cap, 4_096, 44_100, 48_000))
            assertEquals("$lane 262144 @ 192->44.1 (yield 60,212)", LOADER_MAX_FRAMES, fed(cap, LOADER_MAX_FRAMES, 192_000, 44_100))
            assertEquals("$lane 262144 @ 96->48 (yield exactly the ceiling 131,072)", LOADER_MAX_FRAMES, fed(cap, LOADER_MAX_FRAMES, 96_000, 48_000))
            assertEquals("$lane boundary 65536 @ 48->96 (yield exactly 131,072)", 65_536, fed(cap, 65_536, 48_000, 96_000))
            assertEquals("$lane 1 frame", 1, fed(cap, 1, 44_100, 48_000))
        }
    }

    // TA1: when the whole yield EXCEEDS the ceiling the fed frames are EXACTLY the hand figures and their yield fills it, both lanes: 8 -> 768 kHz of 262,144 frames -> 5,136 (yield 493,056,
    //   below the retired 2^24); 44.1 -> 768 kHz -> 8,348 (yield 145,381); 44.1 -> 384 kHz at 0 / 0 -> 15,053 (yield 131,074 >= 131,072); 48 -> 96 kHz of 65,537 at 0 / 0 -> 65,536 (yield 131,072).
    // TA2: the convolver still receives a full ceiling-length IR from a long file at a high DAC rate (never a shorter reverb than the convolver accepts), and the load no longer needs
    //   ~200 MB (25 M frames stereo) to get it.
    // TA3: invariant I-C6 ("the first min(ceiling, full yield) output frames" are produced); P-6. Mutations: an output side rounded DOWN (682 at 96x: 65,472 frames, 64 short), no cap at
    //   8 -> 768 kHz (262,144 fed), the figures dropped -> a pin fails.
    @Test
    fun `an IR whose whole yield exceeds the ceiling is fed enough to fill it, both lanes`() {
        for ((lane, cap) in capOfFigures) {
            val c8 = fed(cap, LOADER_MAX_FRAMES, 8_000, 768_000)
            assertEquals("$lane 8->768", 5_136, c8)
            assertTrue("$lane 8->768: yield ${yieldOf(c8, 8_000, 768_000)} fills the ceiling and stays below the retired 2^24",
                yieldOf(c8, 8_000, 768_000) in CEILING_768K until 16_777_216L)
            val c44 = fed(cap, LOADER_MAX_FRAMES, 44_100, 768_000)
            assertEquals("$lane 44.1->768", 8_348, c44)
            assertTrue("$lane 44.1->768 fills the ceiling", yieldOf(c44, 44_100, 768_000) >= CEILING_768K)
            val c384 = fed(cap, LOADER_MAX_FRAMES, 44_100, 384_000)
            assertEquals("$lane 44.1->384 at 0 / 0", 15_053, c384)
            assertEquals("$lane 44.1->384 yield", 131_074L, yieldOf(c384, 44_100, 384_000))
            assertTrue("$lane 44.1->384 fills the ceiling", yieldOf(c384, 44_100, 384_000) >= CEILING_TOP)
            assertEquals("$lane 65537 @ 48->96 at 0 / 0", 65_536, fed(cap, 65_537, 48_000, 96_000))
        }
    }

    // TA1: the allocation, both lanes: irOutputRoomFrames(fed) is EXACTLY the hand figure (8 -> 768 kHz 509,440; 44.1 -> 768 kHz 161,765; 96 -> 48 kHz at 0 / 0 147,456; 44.1 -> 384 kHz at 0 / 0 147,458) and at most
    //   ceiling + ceil(P/Q) + ceil((S + B) P / Q) + 16,384 (509,504; 161,769); stereo float32 that is 4,075,520 B and 1,294,120 B. The fed frames do not grow with the IR beyond what is
    //   needed (44.1 -> 768 kHz: 200,000 frames and 262,144 frames both feed 8,348) and over n = 1, 38, 75, ... < 10,000 they never decrease as n grows.
    // TA2: loading a long IR at an extreme ratio costs a bounded, small amount of memory however long the file is (no out-of-memory and no multi-second stall on the load).
    // TA3: invariant I-C6 as clarified by Senioris ruling 2 (§11.50): per allocation, each of the dispatcher's three arrays <= (ceiling + tail + ring slack) x channels; the room is the
    //   largest. Mutations: room sized from the IR's frames instead of the fed frames, a cap of n (no cap), a tail term scaled by the IR length -> fails.
    @Test
    fun `the room is bounded by the ceiling plus the tail plus the slack and does not grow with the IR, both lanes`() {
        for ((lane, cap) in capOfFigures) {
            val room = roomOf.single { it.first == lane }.second
            val r8 = room(fed(cap, LOADER_MAX_FRAMES, 8_000, 768_000), 8_000, 768_000)
            assertEquals("$lane 8->768 room", 509_440, r8)
            assertTrue("$lane 8->768 room $r8 <= 509,504", r8 <= 509_504)
            assertEquals("$lane 8->768 stereo bytes", 4_075_520L, r8.toLong() * 2 * 4)
            val r44 = room(fed(cap, LOADER_MAX_FRAMES, 44_100, 768_000), 44_100, 768_000)
            assertEquals("$lane 44.1->768 room", 161_765, r44)
            assertTrue("$lane 44.1->768 room $r44 <= 161,769", r44 <= 161_769)
            assertEquals("$lane 44.1->768 stereo bytes", 1_294_120L, r44.toLong() * 2 * 4)
            assertEquals("$lane 96->48 room at 0 / 0", 147_456, room(fed(cap, LOADER_MAX_FRAMES, 96_000, 48_000), 96_000, 48_000))
            assertEquals("$lane 44.1->384 room at 0 / 0", 147_458, room(fed(cap, LOADER_MAX_FRAMES, 44_100, 384_000), 44_100, 384_000))
            assertEquals("$lane 44.1->768: the cap does not grow past the needed prefix", 8_348, fed(cap, 200_000, 44_100, 768_000))
            var prev = 0
            for (n in 1 until 10_000 step 37) {
                val c = fed(cap, n, 44_100, 768_000)
                assertTrue("$lane 44.1->768: fed($n) = $c < fed of a shorter IR $prev", c >= prev)
                prev = c
            }
        }
    }

    // TA1: the two lanes' irInputCapFrames and irOutputRoomFrames agree on every case of a grid: 17 x 16 ordered pairs of S, figure sets (0, 0), (867, 3,586), (100.2, 2,048), (NaN, -5),
    //   and room inputs 1, 4,096, 32,769 frames.
    // TA2: an IR loads to the same taps whichever lane (engine or heretical) the listener is playing on.
    // TA3: Wayward Rite complete-segregation (two lanes, one behaviour); I-C6 "both lanes".
    @Test
    fun `both lanes cap alike`() {
        val rates = listOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000, 705_600, 768_000)
        val figures = listOf(0.0 to 0.0, 867.0 to 3_586.0, 100.2 to 2_048.0, Double.NaN to -5.0)
        for (r in rates) for (rr in rates) {
            if (r == rr) continue
            assertEquals("ceiling($rr)", ceiling(rr), hereticalCeiling(rr))
            for ((s, b) in figures) assertEquals("cap $r->$rr ($s, $b)", irInputCapFrames(r, rr, s, b, ceiling(rr)), hereticalIrInputCapFrames(r, rr, s, b, hereticalCeiling(rr)))
            for (n in listOf(1, 4_096, 32_769)) assertEquals("room $n @ $r->$rr", irOutputRoomFrames(n, r, rr), hereticalIrOutputRoomFrames(n, r, rr))
        }
    }
}
