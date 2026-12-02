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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.PcmPacker
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import com.voxmachinaaudio.player.engine.tempered.TemperedProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.sin

/**
 * Basshead's Benediction G2c (the Regent's "Pins stand; rigs at G2c"): the tempered stage's join reset, proven on the
 * REAL [FloatPayloadAssembler] and the REAL [TemperedProcessor], across the two joins whose first chunk is not
 * trivially B's:
 * - a gapless drain-swap across a RESAMPLED join: the real [SwappablePcmSource] under the real
 *   [HotSwappableResamplerSource], the reset placed by `atOutgoingEnd` exactly as `QueueEventBridge` places
 *   `placeBoundary` on a float payload (`QueueEventBridge.kt`, the outgoing gate);
 * - a Passage RELEASE join: the real [PassageHost] in HOLD, released at the placement, so A's held frames are served
 *   after B's commit.
 *
 * In both, every frame the listener hears before the join is A's stage under A's resolution, and every frame from the
 * join on is B's stage from rest under B's: the output is byte-identical to two independent stages, A over A's frames
 * and a fresh one over B's.
 *
 * TA3: execution doc §5.3b (the join, at the entry of `placeBoundary`; B's first chunk pure B; Passage RELEASE) and
 * §2 ("Clean reset per track"). DECLARED fakes: the resampler is the exact-totals double of
 * `HotSwappableResamplerSourceBoundaryActionTest` (no native library), here writing a deterministic tone so the frames
 * carry content; the reset closure stands for `placeBoundary`'s first act (`session.resetTemperedStage(B, fromRest =
 * true)`, pinned in `TemperedWiringTest`). The drain loop is the session's Produced / Held / Exhausted arms.
 */
class TemperedJoinRigTest {

    private val spec = StreamSpec(
        sampleRateHz = OUT, channelCount = 2, subslotSize = 3, bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    private fun tempered(a: Double, h: Double) = TemperedResolution.Tempered(
        liftDb = 20.0 * log10(1.0 + a), shelfGain = a, boundLinear = 1.0 / h, headroomLinear = h,
        netLevelDb = 0.0, reachesTarget = true, tiers = setOf(TemperedTier.LIFT),
    )
    private val resA = tempered(a = 1.0, h = 0.5)
    private val resB = tempered(a = 3.0, h = 0.25)

    private fun stage(res: TemperedResolution) = TemperedProcessor(2, OUT).also { it.reset(res, fromRest = true, trackFrame = 0L) }

    /** What two independent stages make of [input] split at [index]: A's over [0, index), a fresh B's over the rest. */
    private fun twoStages(input: FloatArray, index: Int): ByteArray {
        val out = input.copyOf()
        val a = out.copyOfRange(0, index * 2).also { stage(resA).process(it, index) }
        val frames = input.size / 2
        val b = out.copyOfRange(index * 2, out.size).also { stage(resB).process(it, frames - index) }
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return PcmPacker.pack(out, spec).bytes
    }

    private fun assembler(source: PcmFloatSource, proc: TemperedProcessor) = FloatPayloadAssembler(
        source = source, spec = spec, framesPerChunk = CHUNK, bitPerfect = true,
        eqProcessorProvider = { null }, temperedProcessorProvider = { proc }, ledger = IntegrityLedger(16),
    )

    private class Drained(val bytes: ByteArray, val frames: Int, val held: Int)

    private fun drain(asm: FloatPayloadAssembler): Drained {
        val buf = ByteArray(CHUNK * BPF)
        val all = java.io.ByteArrayOutputStream()
        var frames = 0
        var held = 0
        var guard = 0
        loop@ while (guard++ < 10_000) {
            when (val r = asm.assembleChunk(CHUNK, buf)) {
                is AssembleResult.Produced -> { all.write(r.packed.bytes, 0, r.framesProduced * BPF); frames += r.framesProduced }
                AssembleResult.Held -> held++
                AssembleResult.Exhausted -> break@loop
                AssembleResult.Starved -> throw AssertionError("a scripted source never starves")
            }
        }
        return Drained(all.toByteArray(), frames, held)
    }

    // ---- The resampled drain-swap ----

    private class Track(override val sampleRateHz: Int, private val frames: Int) : PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var pos = 0
        override val isExhausted: Boolean get() = pos >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            pos += n
            return n
        }
        override fun close() = Unit
    }

    /**
     * The exact-totals double (delivered = ceil(consumed · out / in) − hold), writing a tone of [toneHz] at the output
     * rate over the frames it delivers, so each instance's frames are its own. A copy of the private double in
     * `HotSwappableResamplerSourceBoundaryActionTest` with the tone writer added: that one carries no content.
     */
    private class Rate(
        private val up: PcmFloatSource, private val inRate: Int, private val outRate: Int, private val hold: Int,
        private val toneHz: Double,
    ) : PcmFloatSource {
        private var consumed = 0L
        private var delivered = 0L
        private var closed = false
        override val sampleRateHz: Int = outRate
        override val channelCount: Int get() = up.channelCount
        override val sourceBitDepth: Int get() = up.sourceBitDepth
        private fun target(): Long = maxOf(0L, (consumed * outRate + inRate - 1) / inRate - hold)
        override val isExhausted: Boolean get() = up.isExhausted && delivered >= target()
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (closed) return 0
            if (target() - delivered <= 0) {
                val pull = maxOf(1, requestedFrames.toLong() * inRate / outRate).toInt()
                val n = up.readInterleaved(FloatArray(pull * channelCount), pull)
                if (closed) return 0
                consumed += n
            }
            val give = (target() - delivered).coerceAtMost(requestedFrames.toLong()).coerceAtLeast(0L).toInt()
            for (i in 0 until give) {
                val v = (0.3 * sin(2 * PI * toneHz * (delivered + i) / outRate) + 0.1 * sin(2 * PI * 2500.0 * (delivered + i) / outRate)).toFloat()
                target[2 * i] = v
                target[2 * i + 1] = -v
            }
            delivered += give
            return give
        }
        override fun close() { closed = true }
    }

    /** Records every frame the assembler is handed: the stage's input, exactly. */
    private class Tap(private val inner: PcmFloatSource) : PcmFloatSource by inner {
        val frames = ArrayList<Float>()
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = inner.readInterleaved(target, requestedFrames)
            for (i in 0 until n * 2) frames.add(target[i])
            return n
        }
        val count: Int get() = frames.size / 2
    }

    private fun drainSwap(rateA: Int, nA: Int, holdA: Int, rateB: Int, nB: Int) {
        val holds = ArrayDeque(listOf(holdA))
        val tones = ArrayDeque(listOf(60.0, 85.0))
        val inner = SwappablePcmSource(Track(rateA, nA))
        val hws = HotSwappableResamplerSource(
            inner = inner, inputRateHz = rateA, outputRateHz = OUT, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan: ResamplePlan ->
                Rate(up, plan.sourceRateHz, plan.targetRateHz, holds.removeFirstOrNull() ?: 0, tones.removeFirstOrNull() ?: 110.0)
            },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
        )
        val tap = Tap(hws)
        val proc = stage(resA)  // the cold start, from rest at A's resolution
        var resetAt = -1
        var resets = 0
        inner.prepareSwap(Track(rateB, nB), nB.toLong(), 0L, { 0L }, {
            hws.reconfigure(rateB)
            // placeBoundary's first act, at the exact output index of the audible join.
            hws.atOutgoingEnd { resets++; resetAt = tap.count; proc.reset(resB, fromRest = true, trackFrame = 0L) }
        })
        val d = drain(assembler(tap, proc))

        val indexA = ceil(nA.toLong() * OUT / rateA.toDouble()).toInt()
        assertEquals("the join reset ran once", 1, resets)
        assertEquals("at A's exact total, before B's first frame reached the stage", indexA, resetAt)
        val input = tap.frames.toFloatArray()
        assertEquals("every frame handed to the stage was packed", tap.count, d.frames)
        assertTrue(
            "A's frames under A's stage, B's under a fresh stage from rest (byte-identical)",
            twoStages(input, indexA).contentEquals(d.bytes),
        )
        // The control: a reset one chunk early or late would be heard, so the comparison discriminates.
        assertTrue(!twoStages(input, indexA - CHUNK).contentEquals(d.bytes) && !twoStages(input, indexA + CHUNK).contentEquals(d.bytes))
    }

    /**
     * TA1: A at 44.1 kHz (4410 frames, 4800 output frames, nothing owed at the commit) drain-swaps to B at 96 kHz,
     *   both resampled to 48 kHz. The reset runs once with exactly 4800 frames handed to the stage, and the packed
     *   stream equals A's stage over frames 0..4799 and a fresh B stage over the rest, byte for byte.
     * TA2: on a gapless album with a sample-rate change, the outgoing track's last chunk keeps its own bass lift to its
     *   last sample, and the incoming track's lift starts clean at its first sample.
     */
    @Test
    fun `a resampled drain-swap resets the stage at the exact join, nothing owed`() =
        drainSwap(rateA = 44_100, nA = 4410, holdA = 0, rateB = 96_000, nB = 9600)

    /**
     * TA1: the same join with the outgoing resampler holding 37 frames back at the commit: the reads are capped at the
     *   index, the reset still lands at exactly 4800 frames, and the output is the two stages split there. DECLARED:
     *   the double is not native, so no retired tail is drained; the 37 frames up to the index are the next double's
     *   output. What is proven is the PLACEMENT by the exact totals, not the owed tail's content (that is witnessed on a
     *   device by `HotSwappableResamplerSourceSwapWitnessTest`).
     * TA2: through a resampler that holds frames back at the join, the bass lift still changes tracks at the frame where
     *   the next track is heard to begin, never a chunk early or late.
     */
    @Test
    fun `a resampled drain-swap resets the stage at the exact join, with frames owed`() =
        drainSwap(rateA = 44_100, nA = 4410, holdA = 37, rateB = 96_000, nB = 9600)

    // ---- The Passage RELEASE join ----

    /** A scripted 48 kHz source: [segments] in order; [beforeSegment] fires as a segment's first read begins (the commit). */
    private class Scripted(private val segments: List<FloatArray>, private val beforeSegment: (Int) -> Unit) : PcmFloatSource {
        override val sampleRateHz = OUT
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var seg = 0
        private var pos = 0
        private var announced = -1
        override val isExhausted: Boolean get() = seg >= segments.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (seg >= segments.size) return 0
            if (announced != seg) { announced = seg; beforeSegment(seg) }
            val s = segments[seg]
            val n = minOf(requestedFrames, s.size / 2 - pos)
            System.arraycopy(s, pos * 2, target, 0, n * 2)
            pos += n
            if (pos * 2 >= s.size) { seg++; pos = 0 }
            return n
        }
        override fun close() {}
    }

    private fun tone(frames: Int, hz: Double) = FloatArray(frames * 2) { i ->
        val n = i / 2
        (0.3 * sin(2 * PI * hz * n / OUT) + 0.1 * sin(2 * PI * 3100.0 * n / OUT + i % 2)).toFloat()
    }

    /**
     * TA1: a host engaged at Lf = 1000 over A (3000 frames); at B's commit the placement resets the stage to B from
     *   rest, then the HOLD is released (B late, or a failed validation), so A's 1000 held frames are served after
     *   the commit, unmixed. The stream is 5000 frames: A's stage over A's 3000, then a fresh B stage over B's 2000,
     *   byte for byte. The hold filled (Held results) and the host ends IDLE.
     * TA2: when a crossfade cannot be completed, the end of the outgoing track still plays whole with its own bass
     *   lift (its held frames were lifted before the join), and the incoming track starts clean under its own.
     */
    @Test
    fun `a Passage RELEASE join keeps A's held frames under A and starts B at rest under B`() {
        val a = tone(3000, 55.0)
        val b = tone(2000, 90.0)
        val rig = PassageSeam.newHost(2, OUT)
        val proc = stage(resA)
        var resetsAtCommit = 0
        val src = Scripted(listOf(a, b)) { seg ->
            if (seg == 1) {
                proc.reset(resB, fromRest = true, trackFrame = 0L)  // placeBoundary's first act
                resetsAtCommit++
                // The HOLD is released. DECLARED: the placement body is empty here; in production it is `placeBody`, which
                // runs behind A's lead and touches normalisation and the ledger, never the tempered stage.
                rig.release {}
            }
        }
        val asm = assembler(src, proc)
        PassageSeam.attach(asm, rig)
        assertTrue(rig.engage(1000))
        val d = drain(asm)
        assertEquals(1, resetsAtCommit)
        assertTrue("the hold filled", d.held > 0)
        assertEquals("every frame once: 3000 + 2000", 5000, d.frames)
        assertEquals(PassageSeam.St.IDLE, rig.state)
        assertTrue(
            "A's frames (held ones included) under A's stage, B's under a fresh stage from rest",
            twoStages(a + b, 3000).contentEquals(d.bytes),
        )
        // The control: a reset at the HOLD's start (A's held frames lifted as B) or a chunk late would be heard.
        assertTrue(!twoStages(a + b, 2000).contentEquals(d.bytes) && !twoStages(a + b, 3000 + CHUNK).contentEquals(d.bytes))
    }

    private companion object {
        const val OUT = 48_000
        const val CHUNK = 256
        const val BPF = 6
    }
}
