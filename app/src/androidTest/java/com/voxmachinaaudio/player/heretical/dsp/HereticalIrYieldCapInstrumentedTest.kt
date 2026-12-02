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

// MIRROR: copied from engine/dsp/IrYieldCapInstrumentedTest.kt per Wayward Rite complete-segregation. Diff on change.
package com.voxmachinaaudio.player.heretical.dsp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Even Interval G1-C, invariant I-C6 (Regent ruling P-6, 2026-11-01), on a device against the REAL native cascade ([LANE] lane): the IR
 * yield is capped at what the convolver accepts (the room's `ceiling(rate)` = min(131,072, 65,536 x 768,000 / rate) taps, plus the kernel's tail; the cases below target 768 kHz, where it is 65,536, and 384 kHz, where it is 131,072) instead of being refused past 2^24.
 *
 * Path (Law XIV): entrypoint `ConvolverIrLoader.create().load(wavBytes, ..., targetRateHz)` (the production factory, the production WAV parser) and
 * `NativeIrResampleDispatcher.resample` -> the changed branch (the dispatcher's input cap) -> the boundary effect (the ConvolverIr's taps and samples,
 * which are what the convolver is handed).
 *
 * THE ORACLES (never the code under test):
 * - UNCAPPED ONE-CALL: the pre-G1-C dispatcher's shape driven directly through [NativeResamplerBridge] in this file -- create(MINIMUM_PHASE), ONE
 *   process over the whole IR into room = exact yield + 16,384, flush until 0, destroy -- with nativeDroppedFrames == 0 and the exact total asserted.
 *   Used wherever the whole yield is computable (<= ~4.6 M frames here).
 * - STREAMED PREFIX: the same kernel fed in 1,024-frame chunks, each call given room for everything it can release (the exact yield of all input fed so far
 *   minus what has been emitted, + 16,384), stopping once CEILING_768K frames have been EMITTED (an emitted frame is final: later input cannot change it).
 *   Used for 8 -> 768 kHz, whose whole yield (25,165,824 frames) is the allocation the cap exists to avoid. Its premise (chunked feeding is bit-identical
 *   to one call) is itself witnessed on this device by [streamedPrefixEqualsTheOneCallReference_atTheLargestRatio].
 *
 * Compared BITWISE (raw float bits), never within a tolerance: I-C6 says "bit-identical".
 *
 * Rite of the Weighed Kernel G1: the dispatcher multiplies a resampled kernel by `sourceRate.toFloat() / targetRate` (Float, per element). Wherever a raw-bridge reference is compared with
 * dispatcher or loader output, the reference applies the SAME Float scale with the SAME expression, so the comparison stays bit-for-bit; a raw-against-raw comparison stays unscaled.
 */
@RunWith(AndroidJUnit4::class)
class HereticalIrYieldCapInstrumentedTest {

    private companion object {
        const val LANE = "heretical"
        /** The room's ceiling at a 768 kHz session: ceiling(768_000) = 65,536 (hand: 65,536 * 768,000 / 768,000), asserted against the live function in the prefix-identity test. */
        const val CEILING_768K = 65_536
        /** The loader's pre-resample cap per channel, WavParser maxSamplesPerChannel: ConvolverIrLoader.MAX_FILE_FRAMES = 262,144 (a literal, independent of the ceiling). */
        const val LOADER_MAX_FRAMES = 262_144
        const val RING_SLACK = 16_384L
        const val CHUNK = 1_024
    }

    private fun dispatcher(): IrResampleDispatcher = NativeIrResampleDispatcher()
    private fun nativeAvailable(): Boolean = runCatching { NativeResamplerBridge.describe(44_100, 48_000, ResamplerFilterMode.MINIMUM_PHASE.nativeValue, 2) }.getOrNull() != null

    @Before
    fun requireNative() {
        assumeTrue("native resampler unavailable on this ABI", nativeAvailable())
    }

    private fun gcd(a: Int, b: Int): Int { var x = a; var y = b; while (y != 0) { val t = x % y; x = y; y = t }; return x }
    private fun yieldFrames(frames: Int, r: Int, rr: Int): Long { val g = gcd(r, rr); val p = (rr / g).toLong(); val q = (r / g).toLong(); return (frames.toLong() * p + q - 1) / q }

    /** A deterministic noise IR (hash), non-zero over its whole length, peak well under 1 (the room test's generator). */
    private fun noiseIr(frames: Int, channels: Int): FloatArray = FloatArray(frames * channels) { i ->
        var h = i * -1640531535
        h = h xor (h ushr 15); h *= 0x2c1b3c6d; h = h xor (h ushr 12)
        (((h and 0xFFFF) / 65535.0 - 0.5) * 0.5).toFloat()
    }

    /** A canonical 44-byte IEEE-float (format 3) 32-bit WAV of interleaved [samples]: the loader decodes these bits exactly. */
    private fun floatWav(samples: FloatArray, channels: Int, rate: Int): ByteArray {
        val data = samples.size * 4
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII)); b.putInt(36 + data); b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII)); b.putInt(16)
        b.putShort(3); b.putShort(channels.toShort()); b.putInt(rate); b.putInt(rate * channels * 4); b.putShort((channels * 4).toShort()); b.putShort(32)
        b.put("data".toByteArray(Charsets.US_ASCII)); b.putInt(data)
        for (s in samples) b.putFloat(s)
        return b.array()
    }

    /** Index of the first sample (of the first [n] interleaved samples) whose raw bits differ, or -1. Sizes shorter than [n] report the shorter length. */
    private fun firstBitMismatch(a: FloatArray, b: FloatArray, n: Int): Int {
        val m = minOf(n, a.size, b.size)
        for (i in 0 until m) if (java.lang.Float.floatToRawIntBits(a[i]) != java.lang.Float.floatToRawIntBits(b[i])) return i
        return if (m < n) m else -1
    }

    /** The dispatcher's kernel scale, the SAME expression as production: a Float, source over target. */
    private fun kernelScale(r: Int, rr: Int): Float = r.toFloat() / rr

    /** Multiplies every element by the dispatcher's Float scale (in place); a no-op for [scaled] == false (raw-against-raw comparisons). */
    private fun applyKernelScale(x: FloatArray, r: Int, rr: Int, scaled: Boolean): FloatArray {
        if (!scaled) return x
        val scale = kernelScale(r, rr)
        for (i in x.indices) x[i] *= scale
        return x
    }

    /**
     * The UNCAPPED one-call reference (the pre-G1-C dispatcher's shape, then the dispatcher's kernel scale when [scaled]); returns the first [keepFrames] frames (interleaved).
     * Asserts nothing dropped and the exact total.
     */
    private fun uncappedOneCall(ir: FloatArray, ch: Int, r: Int, rr: Int, keepFrames: Int, scaled: Boolean = true): FloatArray {
        val frames = ir.size / ch
        val want = yieldFrames(frames, r, rr)
        val room = (want + RING_SLACK).toInt()
        val handle = NativeResamplerBridge.nativeCreate(r, rr, ch, ResamplerFilterMode.MINIMUM_PHASE.nativeValue)
        assertTrue("$LANE reference $r->$rr ch=$ch: handle built", handle != 0L)
        try {
            val out = FloatArray(room * ch)
            var total = NativeResamplerBridge.nativeProcess(handle, ir, frames, out, room)
            val scratch = FloatArray(4_096 * ch)
            while (true) {
                val k = NativeResamplerBridge.nativeFlush(handle, scratch, minOf(4_096, room - total))
                if (k <= 0) break
                System.arraycopy(scratch, 0, out, total * ch, k * ch)
                total += k
            }
            assertEquals("$LANE reference $r->$rr ch=$ch: nothing dropped", 0L, NativeResamplerBridge.nativeDroppedFrames(handle))
            assertEquals("$LANE reference $r->$rr ch=$ch: exact total", want, total.toLong())
            return applyKernelScale(out.copyOf(minOf(keepFrames, total) * ch), r, rr, scaled)
        } finally {
            NativeResamplerBridge.nativeDestroy(handle)
        }
    }

    /** The STREAMED reference: chunked feeding, room for everything releasable, stop once [keepFrames] frames are emitted (flush only if the IR runs out first); then the dispatcher's kernel scale when [scaled]. */
    private fun streamedPrefix(ir: FloatArray, ch: Int, r: Int, rr: Int, keepFrames: Int, scaled: Boolean = true): FloatArray {
        val frames = ir.size / ch
        val handle = NativeResamplerBridge.nativeCreate(r, rr, ch, ResamplerFilterMode.MINIMUM_PHASE.nativeValue)
        assertTrue("$LANE streamed $r->$rr ch=$ch: handle built", handle != 0L)
        try {
            val kept = FloatArray(keepFrames * ch)
            var emitted = 0L
            var fed = 0
            fun take(buf: FloatArray, k: Int) {
                val n = minOf(k.toLong(), keepFrames - emitted).toInt()
                if (n > 0) System.arraycopy(buf, 0, kept, (emitted * ch).toInt(), n * ch)
                emitted += k
            }
            while (emitted < keepFrames && fed < frames) {
                val n = minOf(CHUNK, frames - fed)
                val room = (yieldFrames(fed + n, r, rr) - emitted + RING_SLACK).toInt()
                val out = FloatArray(room * ch)
                val k = NativeResamplerBridge.nativeProcess(handle, ir.copyOfRange(fed * ch, (fed + n) * ch), n, out, room)
                fed += n
                take(out, k)
            }
            val scratch = FloatArray(4_096 * ch)
            while (emitted < keepFrames) {
                val k = NativeResamplerBridge.nativeFlush(handle, scratch, 4_096)
                if (k <= 0) break
                take(scratch, k)
            }
            assertEquals("$LANE streamed $r->$rr ch=$ch: nothing dropped", 0L, NativeResamplerBridge.nativeDroppedFrames(handle))
            assertTrue("$LANE streamed $r->$rr ch=$ch: emitted $emitted >= $keepFrames", emitted >= keepFrames)
            return applyKernelScale(kept, r, rr, scaled)
        } finally {
            NativeResamplerBridge.nativeDestroy(handle)
        }
    }

    /**
     * The frames the capped dispatcher must return, from the LIVE description (describe v3 slots 14 and 5, read here exactly as the dispatcher reads them):
     * the yield (this file's own exact integers) of min(IR frames, irInputCapFrames(pair, span, block latency)). Logged with its figures.
     */
    private fun expectedCappedFrames(frames: Int, ch: Int, r: Int, rr: Int): Long {
        val d = NativeResamplerBridge.describe(r, rr, ResamplerFilterMode.MINIMUM_PHASE.nativeValue, ch)
        assertNotNull("$LANE describe $r->$rr ch=$ch", d)
        val fed = minOf(frames.toLong(), irInputCapFrames(r, rr, d!!.spanSourceFrames, d.blockLatencySourceFrames, ceiling(rr))).toInt()
        val want = yieldFrames(fed, r, rr)
        println("IrYieldCap $LANE $r->$rr ch=$ch span=${d.spanSourceFrames} blockLatency=${d.blockLatencySourceFrames} fed=$fed outFrames=$want")
        return want
    }

    private fun loadThroughTheLoader(ir: FloatArray, ch: Int, r: Int, rr: Int): ConvolverIr {
        val res = ConvolverIrLoader.create().load(floatWav(ir, ch, r), "g1c-$r-$rr-$ch.wav", null, rr, ch)
        assertTrue("$LANE loader $r->$rr ch=$ch: loads (got $res)", res is ConvolverIrLoader.LoadResult.Success)
        return (res as ConvolverIrLoader.LoadResult.Success).ir
    }

    // TA1: (a) PREFIX IDENTITY at pairs whose whole yield exceeds the ceiling but is still computable uncapped: the loader-lawful 262,144-frame noise IR at 44.1 -> 768 kHz (stereo and mono; whole
    //   yield 4,565,229 frames) and 44.1 -> 384 kHz (stereo; whole yield 2,282,615 = ceil(262,144 * 1280 / 147), ceiling 131,072). The REAL dispatcher returns non-null with at least ceiling(rr) frames per channel whose first ceiling(rr) are BIT-identical to the uncapped
    //   one-call reference scaled by the dispatcher's Float source/target (Rite of the Weighed Kernel G1); at 44.1 -> 768 kHz it returns FEWER frames than the whole yield (the cap engaged: it did not resample the whole IR); and it returns EXACTLY ceil(fed * P / Q) frames with
    //   fed = min(262,144, irInputCapFrames(pair, span, block latency)) read from the LIVE describe (the allocation the cap promises, Senioris ruling 2). Through the production loader the same WAV loads
    //   to a ConvolverIr of exactly ceiling(rr) taps, ch channels, whose samples are bit-identical to the (scaled) reference's first ceiling(rr) frames.
    // TA2: a listener's long IR at a high DAC rate loads to exactly the reverb it loaded before G1-C (the convolver always took only the first 65,536 taps), bit for bit up to the Weighed Kernel's
    //   source/target level scale that keeps the file's own level, while the load stops resampling the part the convolver throws away.
    // TA3: invariant I-C6 ("the first min(CEILING_768K, full yield) output frames are bit-identical to the uncapped whole-IR resample's"; "the loader's final IR is unchanged for every IR whose full
    //   yield fit the old cap"); P-6; Law XIV (loader entrypoint -> dispatcher cap -> ConvolverIr taps/samples). Mutations: a cap that feeds too few input frames, or that ends on a partial DFT
    //   block whose zero-padded flush re-rounds frames inside the prefix, or a flush that is not drained -> a bit mismatch or a short IR.
    @Test
    fun prefixIdentity_aCappedLongIr_isTheUncappedResamplesFirstMaxTapsFrames() {
        for ((r, rr, ch) in listOf(Triple(44_100, 768_000, 2), Triple(44_100, 768_000, 1), Triple(44_100, 384_000, 2))) {
            val cap = ceiling(rr)
            assertEquals("hand: ceiling($rr)", if (rr == 768_000) 65_536 else 131_072, cap)
            val ir = noiseIr(LOADER_MAX_FRAMES, ch)
            val whole = yieldFrames(LOADER_MAX_FRAMES, r, rr)
            assertTrue("$r->$rr: the whole yield $whole exceeds cap (the case under test)", whole > cap)
            val ref = uncappedOneCall(ir, ch, r, rr, cap)
            assertEquals("$LANE $r->$rr ch=$ch: the reference holds cap frames", cap * ch, ref.size)

            val out = dispatcher().resample(ir, ch, r, rr)
            assertNotNull("$LANE $r->$rr ch=$ch: the dispatcher returns a result", out)
            out!!
            val outFrames = out.size / ch
            assertTrue("$LANE $r->$rr ch=$ch: at least cap frames ($outFrames)", outFrames >= cap)
            assertTrue("$LANE $r->$rr ch=$ch: the cap engaged ($outFrames of the whole $whole)", outFrames < whole)
            assertEquals("$LANE $r->$rr ch=$ch: exactly the yield of the frames the live description says to feed", expectedCappedFrames(LOADER_MAX_FRAMES, ch, r, rr), outFrames.toLong())
            assertEquals("$LANE $r->$rr ch=$ch: first bit mismatch of the dispatcher's prefix", -1, firstBitMismatch(out, ref, cap * ch))

            val loaded = loadThroughTheLoader(ir, ch, r, rr)
            assertEquals("$LANE $r->$rr ch=$ch: loaded taps", cap, loaded.taps)
            assertEquals("$LANE $r->$rr ch=$ch: loaded channels", ch, loaded.channels)
            assertEquals("$LANE $r->$rr ch=$ch: loaded samples", cap * ch, loaded.samples.size)
            assertEquals("$LANE $r->$rr ch=$ch: first bit mismatch of the loaded IR", -1, firstBitMismatch(loaded.samples, ref, cap * ch))
        }
    }

    // TA1: (b) THE FORMERLY REFUSED CASE: the loader-lawful 262,144-frame IR (the WavParser cap, CEILING_768K * 4) at 8 -> 768 kHz, whose whole yield is 262,144 * 96 = 25,165,824 frames (> 2^24 =
    //   16,777,216: refused, null, before G1-C), mono and stereo. The REAL dispatcher now returns non-null with at least 65,536 and fewer than 16,777,216 frames per channel -- EXACTLY the yield of
    //   min(262,144, irInputCapFrames(...)) over the live describe figures (the Primus's hand figure: 5,136 fed, 493,056 frames) -- whose first 65,536 are
    //   BIT-identical to the streamed reference (scaled by the dispatcher's Float source/target); through the production loader the WAV loads (LoadResult.Success, not RESAMPLE_FAILED) to EXACTLY 65,536 taps, bit-identical to the same prefix.
    // TA2: a listener who picks a long IR (21.8 s at 8 kHz) while the DAC runs at 768 kHz gets the reverb loaded -- its leading 65,536 taps, as the convolver takes them -- instead of "resample
    //   failed"; and the phone does not try to allocate ~200 MB to do it.
    // TA3: invariant I-C6 ("for every loader-lawful IR at any rate pair the dispatcher returns a result, never a size refusal"; bit-identical prefix; bounded allocation); P-6 ("a loader-lawful long
    //   IR at an extreme ratio resamples its leading portion and the convolver truncates as it does today"). Mutation: the 2^24 refusal left in place -> null -> the test fails.
    @Test
    fun theFormerlyRefusedIr_8000To768000_nowLoads_atExactlyMaxTaps() {
        assertEquals("hand figure: the whole yield of the formerly refused case", 25_165_824L, yieldFrames(LOADER_MAX_FRAMES, 8_000, 768_000))
        for (ch in 1..2) {
            val ir = noiseIr(LOADER_MAX_FRAMES, ch)
            val ref = streamedPrefix(ir, ch, 8_000, 768_000, CEILING_768K)

            val out = dispatcher().resample(ir, ch, 8_000, 768_000)
            assertNotNull("$LANE 8000->768000 ch=$ch: no longer refused", out)
            out!!
            val outFrames = out.size / ch
            assertTrue("$LANE 8000->768000 ch=$ch: at least CEILING_768K frames ($outFrames)", outFrames >= CEILING_768K)
            assertTrue("$LANE 8000->768000 ch=$ch: bounded far below the retired 2^24 ($outFrames)", outFrames < 16_777_216)
            assertEquals("$LANE 8000->768000 ch=$ch: exactly the yield of the frames the live description says to feed", expectedCappedFrames(LOADER_MAX_FRAMES, ch, 8_000, 768_000), outFrames.toLong())
            assertEquals("$LANE 8000->768000 ch=$ch: first bit mismatch of the dispatcher's prefix", -1, firstBitMismatch(out, ref, CEILING_768K * ch))

            val loaded = loadThroughTheLoader(ir, ch, 8_000, 768_000)
            assertEquals("$LANE 8000->768000 ch=$ch: loaded taps", CEILING_768K, loaded.taps)
            assertEquals("$LANE 8000->768000 ch=$ch: first bit mismatch of the loaded IR", -1, firstBitMismatch(loaded.samples, ref, CEILING_768K * ch))
        }
    }

    // TA1: (c) UNCHANGED where the whole yield fits the convolver: a 4,096-frame IR at 44.1 -> 48 kHz (yield ceil(655,360 / 147) = 4,459, hand figure), mono and stereo, and the 262,144-frame IR at
    //   192 -> 44.1 kHz (yield ceil(38,535,168 / 640) = 60,212, the largest loader-lawful IR at that pair), stereo. The REAL dispatcher's WHOLE output is bit-identical to the uncapped one-call
    //   reference (scaled by the dispatcher's Float source/target) and has exactly the hand-figured length; the loader yields exactly that many taps, bit-identical. (The reference is the pre-G1-C dispatcher's shape run in this build: a literal
    //   captured at HEAD would be stale, because G1-C's explicit fma moves the kernel's bits.)
    // TA2: an IR that already fit loads exactly as before G1-C: same length, same samples (the Weighed Kernel's level scale aside) -- no listener's reverb changes because of the cap.
    // TA3: invariant I-C6 ("the loader's final IR is unchanged for every IR whose full yield fit the old cap"). Mutation: the cap applied when it is not needed (e.g. feeding CEILING_768K / ratio
    //   unconditionally, or trimming to CEILING_768K input frames) -> a shorter or different IR.
    @Test
    fun anIrWhoseWholeYieldFits_loadsExactlyAsBefore() {
        for ((case, want) in listOf(Triple(4_096, 44_100, 48_000) to 4_459, Triple(LOADER_MAX_FRAMES, 192_000, 44_100) to 60_212)) {
            val (frames, r, rr) = case
            assertEquals("hand figure $frames @ $r->$rr", want.toLong(), yieldFrames(frames, r, rr))
            for (ch in (if (frames == 4_096) listOf(1, 2) else listOf(2))) {
                val ir = noiseIr(frames, ch)
                val ref = uncappedOneCall(ir, ch, r, rr, Int.MAX_VALUE)
                val out = dispatcher().resample(ir, ch, r, rr)
                assertNotNull("$LANE $r->$rr ch=$ch: result", out)
                out!!
                assertEquals("$LANE $r->$rr ch=$ch: exact length", want * ch, out.size)
                assertEquals("$LANE $r->$rr ch=$ch: first bit mismatch (whole output)", -1, firstBitMismatch(out, ref, want * ch))
                val loaded = loadThroughTheLoader(ir, ch, r, rr)
                assertEquals("$LANE $r->$rr ch=$ch: loaded taps", want, loaded.taps)
                assertEquals("$LANE $r->$rr ch=$ch: first bit mismatch of the loaded IR", -1, firstBitMismatch(loaded.samples, ref, want * ch))
            }
        }
    }

    // TA1: the streamed reference's premise, on this device: at 44.1 -> 768 kHz (stereo, the 262,144-frame noise IR) the first 65,536 frames emitted under 1,024-frame chunked feeding are
    //   BIT-identical to the one-call reference's first 65,536 frames. So the 8 -> 768 kHz oracle of (b) is the kernel's own output, not an artefact of how it was fed.
    // TA2: guards the formerly-refused-IR test: its 8 -> 768 kHz oracle must be the kernel's own output, or a listener's long IR could load with taps nobody computed while the
    //   identity read green.
    //   Both sides are RAW (unscaled): the comparison is raw against raw, so the dispatcher's kernel scale is not involved.
    // TA3: attestation charter (no self-oracled expectation: the oracle is validated independently of the code under test).
    @Test
    fun streamedPrefixEqualsTheOneCallReference_atTheLargestRatio() {
        val ir = noiseIr(LOADER_MAX_FRAMES, 2)
        val one = uncappedOneCall(ir, 2, 44_100, 768_000, CEILING_768K, scaled = false)
        val streamed = streamedPrefix(ir, 2, 44_100, 768_000, CEILING_768K, scaled = false)
        assertEquals("first bit mismatch, streamed vs one call", -1, firstBitMismatch(streamed, one, CEILING_768K * 2))
    }

    // TA1: POSITIVE CONTROL. (i) firstBitMismatch finds a single one-ulp change at sample 70,000 of a 131,072-sample array, reports a shorter array at its length, and reports -1 for equal arrays;
    //   (ii) the prefix is SENSITIVE to the input the cap must feed: the IR with ONE frame (frame 3,700 of 262,144, inside the 3,764 frames 44.1 -> 768 kHz needs to fill CEILING_768K) changed by +0.25
    //   gives a streamed 65,536-frame prefix that differs from the unchanged IR's -- so a cap that stopped short of that frame would be caught by the identity above.
    // TA2: guards the prefix-identity tests from passing blind: a comparison that could not see one ulp, or a cap that stopped short of a needed input frame, would let a listener's loaded
    //   reverb differ from the uncapped one while the identity read green.
    // TA3: the PositiveControl_ precedent (withoutReset_staleContentServed_demonstratesHazard).
    @Test
    fun positiveControl_theBitwisePrefixSeesOneUlpAndAMissingInputFrame() {
        val a = noiseIr(65_536, 2)
        val b = a.copyOf(); b[70_000] = Math.nextUp(b[70_000])
        assertEquals(70_000, firstBitMismatch(a, b, a.size))
        assertEquals(-1, firstBitMismatch(a, a.copyOf(), a.size))
        assertEquals(1_000, firstBitMismatch(a, a.copyOf(1_000), a.size))

        val ir = noiseIr(LOADER_MAX_FRAMES, 1)
        val moved = ir.copyOf(); moved[3_700] += 0.25f
        val p0 = streamedPrefix(ir, 1, 44_100, 768_000, CEILING_768K)
        val p1 = streamedPrefix(moved, 1, 44_100, 768_000, CEILING_768K)
        assertNotEquals("a changed input frame inside the needed prefix must change the output prefix", -1, firstBitMismatch(p0, p1, CEILING_768K))
    }
}
