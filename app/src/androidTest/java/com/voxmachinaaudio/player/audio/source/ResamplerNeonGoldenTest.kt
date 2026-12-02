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
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil

/**
 * On-device witness of the shipped resampler path against the harness's HOST-SCALAR goldens
 * (Rite of the Even Interval, Gate G0 "The witness"; campaign section 2.6, "the NEON path"; re-based at G1-B: ONE kernel, the cascade, in all four modes,
 * and ONE golden vector per pair of S per mode -- 272 x 4 = 1088 -- of seeded full-band noise).
 *
 * The production cascade (`resampler_cascade.cpp`) has a scalar polyphase / halfband inner loop and a two-lane (v2d, float64x2) one,
 * each tap a fused multiply-add SPELLED explicitly (std::fma in the scalar spelling, the same single rounding lane by lane in the vector one) in the scalar
 * order, bit-identical by contract (F-RS-I(a) as narrowed 2026-11-01: never contracted; host == device == scalar == vector (the kernels' fma is spelled
 * std::fma as the means); -ffp-contract=off stays on the four cascade
 * TUs so the compiler fuses nothing the source did not spell). The HOST test target runs the v2d path too (the host build and its
 * `-DRESAMPLER_CASCADE_SCALAR` twin both reproduce the committed goldens bit for bit: ResamplerGoldens in resampler_tests.cpp), so what remains for the device is the
 * silicon itself: the shipped arm64 library, its compiler, its fused multiply-add and its contraction settings. The campaign rules out a standalone on-device ELF and a selector hook
 * (section 2.6). This test therefore drives the SHIPPED library through the existing JNI ([NativeResamplerBridge], the same vehicle as [HotSwappableResamplerSourceSeekResetTest])
 * with the exact streams the harness fed its host-scalar build (`tools/resampler_bench`, `--emit`), and compares the
 * device's float32 output with the goldens.
 *
 * ## Tolerance basis: BITWISE in all four modes (Regent ruling P-5, 2026-11-01, "Adopt all counsel"; Rite of the Even Interval G1-C, invariant I-C8)
 * RULED_MAX_ULP is 0 / 0 / 0 / 0 for MATHEMATICAL / MINIMUM_PHASE / APODIZING / BRICKWALL. History: G0 ruled 0 / 16 / 1 / 0 under delegation for the
 * pre-rite kernel, whose MINIMUM_PHASE tables came from a libm-dependent cepstral synthesis. G1-B replaced that kernel with ONE cascade whose table
 * synthesis uses the deterministic resampler_trig (sin / cos / log / exp, no platform libm), which removed the premise of the 16 / 1 allowances (Android's
 * libm against the host's). OBSERVED at G1-B on the LG G8 (arm64 silicon, 2026-11-01): 1088 vectors (272 pairs x 4 modes, 745,600 samples per mode), ALL
 * FOUR MODES 0 differing samples, 0 ulp, max abs 0.0. The Regent then tightened modes 1 and 2 to 0 (P-5). G1-C spells every fused multiply-add of
 * the declared kernels explicitly (I-C1), so host scalar, host vector and the G8's NEON still perform the same roundings, and the goldens are re-emitted
 * from the post-lever bench. A one-ulp difference on any sample of any mode is now a failure.
 *
 * Each mode's observed maximum is asserted <= its bound [RULED_MAX_ULP] (0) AND <= the maximum recorded from the run ([RECORDED_MAX_ULP], also 0).
 * With both at 0 the two checks agree; the recorded figure is kept so that a future re-ruling cannot loosen the bound without also editing the record.
 *
 * ## What this proves and what it does not
 * The host already proves the arithmetic: its v2d path and its scalar twin both equal the committed goldens bit for bit. This test is the SILICON witness: the
 * LG G8 (arm64) runs the SHIPPED library through the existing JNI ([NativeResamplerBridge]) with the exact streams the harness fed
 * its host-scalar build, and the float32 output is compared with the goldens; the observed result is 0 ulp in every mode. It does not prove other
 * silicon or other compilers: a different device is a new row to record.
 *
 * ## The emulator is RETIRED as the NEON witness (Regent ruling 2026-10-31, RED 3 (a))
 * The four device-comparison tests `assume`-skip unless `Build.SUPPORTED_ABIS[0] == "arm64-v8a"`. The x86_64 emulator runs the
 * arm64 library under binary translation, and that translator has a defect in FCVTL2 (the widening float-to-double convert the
 * kernel's lanes use): its output differs from silicon for a reason that is the translator's, not the kernel's, so a
 * comparison there witnesses nothing and a red there convicts nothing. The LG G8 (arm64 silicon) is the witness. The test
 * still logs the ABIs, process arch and native library directory so a result is never read as more than it is.
 */
@RunWith(AndroidJUnit4::class)
class ResamplerNeonGoldenTest {

    private companion object {
        const val TAG = "ResamplerNeonGolden"
        const val GOLDEN_ASSET = "resampler_goldens/host_scalar_goldens.json"

        /**
         * The ruled per-mode bound in float32 ulp: BITWISE in every mode (Regent ruling P-5, 2026-11-01; I-C8). It replaces G0's 0 / 16 / 1 / 0
         * (see the class KDoc for why the 16 / 1 allowances were there and why they are gone).
         * Mode keys are the engine's: 0 MATHEMATICAL, 1 MINIMUM_PHASE, 2 APODIZING, 3 BRICKWALL.
         */
        val RULED_MAX_ULP = mapOf(0 to 0L, 1 to 0L, 2 to 0L, 3 to 0L)

        /**
         * The maximum observed per mode (G1-B, LG G8 arm64 silicon, 2026-11-01, 745,600 samples per mode): 0 / 0 / 0 / 0 ulp, 0 differing, max abs 0.0 in every mode
         * (the pre-G1-B record was 0 / 13 / 1 / 0 on the emulator basis). G1-C must reproduce 0 / 0 / 0 / 0 against the re-emitted goldens. Asserted.
         */
        val RECORDED_MAX_ULP = mapOf(0 to 0L, 1 to 0L, 2 to 0L, 3 to 0L)

        const val CHUNK_FRAMES = 1024
        const val FLUSH_FRAMES = 4096
        const val IMPULSE_FRAME = 512
        const val IMPULSE_AMPLITUDE = 0.5f

        /** The set S: the 17 rates whose 272 ordered pairs the golden file carries, one noise vector per pair per mode (G1-B). */
        val S_RATES = listOf(
            8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000,
            705_600, 768_000,
        )
        val EXPECTED_PAIRS = S_RATES.flatMap { a -> S_RATES.filter { it != a }.map { b -> a to b } }

        /** The golden input: 448 frames of seeded noise, amplitude 0.25 (the harness's `bench.py --emit`). */
        const val GOLDEN_INPUT_FRAMES = 448
        const val GOLDEN_AMPLITUDE = 0.25
    }

    private class Golden(
        val src: Int,
        val tgt: Int,
        val mode: Int,
        val stimulus: String,
        val inputFrames: Int,
        val input: FloatArray,
        val expected: FloatArray,
    ) {
        val label: String get() = "$src->$tgt mode=$mode $stimulus"
    }

    private fun decodeFloats(b64: String): FloatArray {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(fb.remaining()).also { fb.get(it) }
    }

    private fun loadGoldens(): List<Golden> {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val text = ctx.assets.open(GOLDEN_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val vectors = JSONObject(text).getJSONArray("vectors")
        return (0 until vectors.length()).map { i ->
            val v = vectors.getJSONObject(i)
            val expected = decodeFloats(v.getString("output_float32_le_b64"))
            assertEquals("golden ${i}: output_frames vs payload", v.getInt("output_frames"), expected.size)
            Golden(
                src = v.getInt("src"),
                tgt = v.getInt("tgt"),
                mode = v.getInt("mode"),
                stimulus = v.getString("stimulus"),
                inputFrames = v.getInt("input_frames"),
                input = decodeFloats(v.getString("input_float32_le_b64")),
                expected = expected,
            )
        }
    }

    /** The harness's call pattern, through the JNI: one process over the whole input, then flush(4096) until 0. */
    private fun renderThroughJni(g: Golden): FloatArray {
        val handle = NativeResamplerBridge.nativeCreate(g.src, g.tgt, 1, g.mode)
        assertTrue("nativeCreate must return a handle for ${g.label}", handle != 0L)
        try {
            val maxOut = ceil(g.inputFrames.toDouble() * g.tgt / g.src).toInt() + 64
            val out = FloatArray(maxOut)
            val produced = NativeResamplerBridge.nativeProcess(handle, g.input, g.inputFrames, out, maxOut)
            val parts = ArrayList<Float>(maxOut + FLUSH_FRAMES)
            for (i in 0 until produced) parts.add(out[i])
            val flushBuf = FloatArray(FLUSH_FRAMES)
            while (true) {
                val k = NativeResamplerBridge.nativeFlush(handle, flushBuf, FLUSH_FRAMES)
                if (k <= 0) break
                for (i in 0 until k) parts.add(flushBuf[i])
            }
            return parts.toFloatArray()
        } finally {
            NativeResamplerBridge.nativeDestroy(handle)
        }
    }

    /**
     * Distance in float32 units in the last place between [a] and [b]: bit patterns mapped onto one monotonic integer line
     * (negative values mirrored), so +0.0 and -0.0 are 0 apart and the distance across zero is exact. NaN is infinitely far.
     */
    private fun ulpDistance(a: Float, b: Float): Long {
        if (a.isNaN() || b.isNaN()) return Long.MAX_VALUE
        fun ordered(x: Float): Long {
            val bits = java.lang.Float.floatToRawIntBits(x)
            return if (bits < 0) -(bits.toLong() and 0x7FFF_FFFFL) else bits.toLong()
        }
        return kotlin.math.abs(ordered(a) - ordered(b))
    }

    private class ModeStats(val mode: Int) {
        var maxUlp = 0L
        var maxAbs = 0.0
        var differing = 0
        var overBound = 0
        var total = 0
        var worst = ""
        override fun toString() =
            "mode=$mode samples=$total differing=$differing overRuledBound=$overBound observedMaxUlp=$maxUlp observedMaxAbs=$maxAbs worst=[$worst]"
    }

    /** Renders every golden of [mode] through the JNI and tallies the ulp distance to the host-scalar golden. */
    private fun compareMode(mode: Int): ModeStats {
        try {
            NativeResamplerBridge.ensureLoaded()
        } catch (t: Throwable) {
            throw AssertionError("the native transport library (shared by the resampler) must load on the device under test", t)
        }
        val st = ModeStats(mode)
        for (g in loadGoldens().filter { it.mode == mode }) {
            val got = renderThroughJni(g)
            assertEquals("frame count for ${g.label}", g.expected.size, got.size)
            for (i in got.indices) {
                val d = ulpDistance(got[i], g.expected[i])
                val a = kotlin.math.abs(got[i].toDouble() - g.expected[i].toDouble())
                st.total++
                if (d != 0L) st.differing++
                if (d > RULED_MAX_ULP.getValue(mode)) st.overBound++
                if (a > st.maxAbs) st.maxAbs = a
                if (d > st.maxUlp) {
                    st.maxUlp = d
                    st.worst = "${g.label} sample $i device=${got[i]} golden=${g.expected[i]}"
                }
            }
        }
        // The app ships arm64-v8a only (app/build.gradle.kts abiFilters). On an x86_64 emulator with ARM translation the
        // library therefore runs as arm64 code under translation; the process arch and native library directory say which.
        val nativeDir = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.nativeLibraryDir
        val abi = "${Build.SUPPORTED_ABIS.joinToString(",")} os.arch=${System.getProperty("os.arch")} nativeLibDir=$nativeDir"
        Log.i(TAG, "abi=$abi $st ruledMaxUlp=${RULED_MAX_ULP[mode]} recordedMaxUlp=${RECORDED_MAX_ULP[mode]}")
        println("$TAG abi=$abi $st")
        return st
    }

    private fun assertWithinRuledTolerance(mode: Int) {
        // Regent ruling 2026-10-31 (RED 3 (a)): the emulator is retired as the NEON witness (translator defect in FCVTL2);
        // the comparison binds only where the arm64 library runs natively. The guard is the primary ABI, not os.arch, because
        // an x86_64 image translating arm64 reports os.arch=x86_64 yet may list arm64-v8a second.
        assumeTrue(
            "Regent ruling 2026-10-31 RED 3 (a): the x86_64 emulator (arm64 under translation, FCVTL2 translator defect) is " +
                "retired as the NEON witness; the LG G8 is the witness. primary ABI = ${Build.SUPPORTED_ABIS.firstOrNull()}",
            Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a",
        )
        val st = compareMode(mode)
        assertTrue("device vs host-scalar golden, ruled bound ${RULED_MAX_ULP[mode]} ulp (mode $mode): $st", st.overBound == 0)
        assertTrue(
            "observed max ulp ${st.maxUlp} exceeds the recorded ${RECORDED_MAX_ULP[mode]}: $st; " +
                "if this is a legitimate new device, record it and review the ruled bound",
            st.maxUlp <= RECORDED_MAX_ULP.getValue(mode),
        )
    }

    // TA1: through the JNI (NativeResamplerBridge.nativeCreate / nativeProcess / nativeFlush / nativeDestroy), for each of the
    //      272 golden vectors of the mode (one per pair of S, mono, 448 frames of seeded noise), the device's output has
    //      the golden's frame count and EVERY sample is bit-identical to the host-scalar golden (RULED_MAX_ULP 0 in all four modes,
    //      P-5): a single sample one ulp away counts as over the bound and fails the mode. The observed maximum is also <= RECORDED_MAX_ULP (0).
    //      One test per mode so MINIMUM_PHASE, whose tables pass through the deterministic resampler_trig cepstral synthesis, is told apart from the linear-phase modes.
    // TA2: the samples a listener's DAC receives from the SHIPPED library on a phone are, bit for bit, the samples the verified host kernel
    //      produced and the bench measured: the filter the listener hears is the filter whose figures the app declares. A dropped tap, a mis-ordered
    //      lane, a mis-paired accumulator, or a multiply-add the device compiler fused where the host did not (or the reverse) would be a filter
    //      nobody measured, and nothing else in the suite would see it -- but ONLY on arm64 silicon (the LG G8); on any other primary ABI the test is
    //      SKIPPED by Assume, naming the 2026-10-31 ruling (the emulator is retired as the witness).
    // TA3: invariant I-C8 (RULED_MAX_ULP = 0 in all four modes, green on the G8 against the re-emitted goldens) and I-C1 (the byte-pin: host scalar ==
    //      host vector == G8 NEON at 0 ulp on every golden vector of every mode, F-RS-I(a) as narrowed 2026-11-01: never contracted; host == device == scalar == vector
    //      (the kernels' fma is spelled std::fma as the means)); section 2.6 (the
    //      NEON path witnessed through the existing JNI against harness goldens); I12's four-accumulator correspondence. Mutations: one tap dropped, a
    //      lane's coefficient offset by one, a coefficient set synthesised from a different kernel, one kernel's std::fma replaced by multiply-then-add
    //      on one build only -> some sample differs by >= 1 ulp -> overBound > 0.
    @Test
    fun deviceOutputMatchesHostScalarGoldens_mathematical() = assertWithinRuledTolerance(0)

    @Test
    fun deviceOutputMatchesHostScalarGoldens_minimumPhase() = assertWithinRuledTolerance(1)

    @Test
    fun deviceOutputMatchesHostScalarGoldens_apodizing() = assertWithinRuledTolerance(2)

    @Test
    fun deviceOutputMatchesHostScalarGoldens_brickwall() = assertWithinRuledTolerance(3)

    // TA1: the golden file carries exactly the vectors the harness documents -- the 272 ordered pairs of S (17 rates) in all four modes, ONE vector each (1088), every
    //      one of seeded full-band noise ("noise") of 448 input frames, mono, whose decoded input is what the harness says it is: finite, peak at most 2.0 (eight sigma of the documented Gaussian: 448 draws x 1088 vectors do exceed 1.0), root-mean-square
    //      within [0.2, 0.3] of the documented amplitude 0.25 (a Gaussian of sigma 0.25 over 448 samples), not constant, and DIFFERENT for different pairs; the input is the
    //      same for the four modes of a pair (bit for bit); every vector has a non-empty expected output of ceil(448 * tgt / src) frames (the exact interval, I2).
    // TA2: guards the silicon witness: a truncated, garbled or mode-shuffled golden would let the device comparison pass vacuously ("0 ulp" over the wrong vectors), and a listener's phone
    //      could then play a filter nobody measured while the witness read green.
    // TA3: section 2.6 and F-RS-K (the harness emits the goldens: one acceptance home); the dsd_modulator DesignedInputDigestIsPinned analogue (an output compared over an
    //      unproven input proves nothing); I2 (the output length is the exact interval).
    @Test
    fun goldenFileCarriesTheDocumentedVectorsAndInputs() {
        val goldens = loadGoldens()
        assertEquals("1088 vectors: 272 pairs x 4 modes", 272 * 4, goldens.size)
        assertEquals(272, EXPECTED_PAIRS.size)
        for ((s, t) in EXPECTED_PAIRS) {
            for (mode in 0..3) {
                val hits = goldens.count { it.src == s && it.tgt == t && it.mode == mode }
                assertEquals("golden $s->$t mode=$mode", 1, hits)
            }
            val four = goldens.filter { it.src == s && it.tgt == t }
            for (g in four) assertTrue("$s->$t: the input differs between modes", g.input.contentEquals(four[0].input))
        }
        val seen = HashSet<Int>()
        for (g in goldens) {
            assertEquals("${g.label}: input frames", GOLDEN_INPUT_FRAMES, g.input.size)
            assertEquals("${g.label}: declared input frames", GOLDEN_INPUT_FRAMES, g.inputFrames)
            assertEquals("${g.label}: stimulus", "noise", g.stimulus)
            val exact = kotlin.math.ceil(GOLDEN_INPUT_FRAMES.toDouble() * g.tgt / g.src).toInt()
            assertEquals("${g.label}: output length is the exact interval", exact, g.expected.size)
            assertTrue("${g.label}: input is finite", g.input.all { it.isFinite() })
            assertTrue("${g.label}: input peak", g.input.maxOf { kotlin.math.abs(it) } <= 2.0f)
            val rms = kotlin.math.sqrt(g.input.sumOf { it.toDouble() * it } / g.input.size)
            assertTrue("${g.label}: input rms $rms outside the documented 0.25 band", rms in 0.2..0.3)
            assertTrue("${g.label}: input is constant", g.input.any { it != g.input[0] })
            assertTrue("${g.label}: expected output carries a non-zero sample", g.expected.any { it != 0.0f })
            if (g.mode == 0) seen.add(g.input.contentHashCode())
        }
        assertEquals("every pair has its own seeded input", 272, seen.size)
    }

    // TA1: POSITIVE CONTROL of the comparator and the ruled bound. ulpDistance reports 0 for equal values and for +0.0 / -0.0, 1 for adjacent floats
    //      on either side of 1.0, 2 across zero between the smallest positive and smallest negative subnormals, and Long.MAX_VALUE against NaN. For EACH of
    //      the four modes the ruled bound is 0 (literal, P-5) and a golden sample moved by ONE ulp, up or down (0.123456f and a negative sample, -0.5f),
    //      is over that mode's bound by the same `d > RULED_MAX_ULP` test compareMode applies, so the device test CAN fail on a one-ulp difference in any mode.
    // TA2: guards the silicon witness from passing blind: without it a comparator that saw nothing, or a bound loosened back to G0's 16 / 1, would read green while the phone's samples
    //      differed from the measured host's -- a filter the app's declared figures do not describe.
    // TA3: invariant I-C8 (RULED_MAX_ULP = 0 in all four modes, P-5); the withoutReset_staleContentServed_demonstratesHazard precedent for
    //      controls that show the measurement can see its target. Mutations: ulpDistance returning 0, or any mode's bound loosened to >= 1 (G0's 16 / 1
    //      restored) -> the control fails for that mode.
    @Test
    fun positiveControl_ulpComparatorSeesAOneUlpPerturbationInEveryMode() {
        assertEquals(0L, ulpDistance(1.0f, 1.0f))
        assertEquals(0L, ulpDistance(0.0f, -0.0f))
        assertEquals(1L, ulpDistance(1.0f, Math.nextUp(1.0f)))
        assertEquals(1L, ulpDistance(1.0f, Math.nextDown(1.0f)))
        assertEquals(2L, ulpDistance(java.lang.Float.intBitsToFloat(1), java.lang.Float.intBitsToFloat(0x8000_0001.toInt())))
        assertEquals(Long.MAX_VALUE, ulpDistance(Float.NaN, 1.0f))
        assertEquals("the four modes, 0..3", setOf(0, 1, 2, 3), RULED_MAX_ULP.keys)
        for (golden in listOf(0.123456f, -0.5f)) {
            for (moved in listOf(Math.nextUp(golden), Math.nextDown(golden))) {
                assertEquals("$moved is one ulp from $golden", 1L, ulpDistance(moved, golden))
                for (mode in 0..3) {
                    assertEquals("mode $mode: the ruled bound is bitwise (P-5)", 0L, RULED_MAX_ULP.getValue(mode))
                    assertTrue("mode $mode: one ulp must be over the ruled bound", ulpDistance(moved, golden) > RULED_MAX_ULP.getValue(mode))
                    assertTrue("mode $mode: one ulp must be over the recorded maximum", ulpDistance(moved, golden) > RECORDED_MAX_ULP.getValue(mode))
                }
            }
        }
    }
}
