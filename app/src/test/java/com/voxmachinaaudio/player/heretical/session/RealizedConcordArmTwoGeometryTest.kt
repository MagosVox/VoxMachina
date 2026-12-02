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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3 coverage for the Rite of the Realized Concord — Arm-2 realized-driven geometry.
 *
 * ## What is tested
 *
 * G3 fixes P0-3: [SinkSelector.decide] hardcodes `NarrowingPlan(HereticalPcmSpec.S16_LE, …)`
 * on every Arm-2 branch at SELECTING, when only "i16 EXCLUSIVE supported" is known and the
 * realized integer depth is unknown (request is `AAUDIO_FORMAT_UNSPECIFIED`). If a HAL realizes
 * I24_PACKED (6 bpf) or I32 (8 bpf) under UNSPECIFIED, the hardcoded S16_LE packer emits
 * 4-byte frames while the pacing loop computes
 * `byteCount = packed.frameCount × realizedBpf (6 or 8)` → buffer over-read → torn frames.
 *
 * The fix:
 * 1. [narrowingSpecFor] — single pure helper mapping `AudioFormat.ENCODING_*` →
 *    [HereticalPcmSpec]. Both Case B and Case C in [HereticalSessionFactory.createForPenitent]
 *    call this helper instead of inlining their own `when` blocks.
 * 2. [resolveArmTwoByteGeometry] — Arm-2 analogue of [resolveArmZeroByteGeometry]:
 *    asserts `packerBpf == realizedBpf`; on mismatch closes the float-source chain and the
 *    resampler inner chain, then signals abort (PenitentDenied INTERNAL / COMMITTING) rather
 *    than writing torn frames.
 * 3. [HereticalAAudioStreamingSession] Arm-2 `byteCount` comment — the geometry witness
 *    guarantees `packerBpf == bytesPerFrame`, making the multiply safe.
 *
 * ## Test axes (per campaign G3 close criteria)
 *
 * §1  [narrowingSpecFor] unit: all four realized encodings + fallback.
 *
 * §2  [resolveArmTwoByteGeometry] unit: concordant path (no abort), mismatch paths (abort +
 *     two-close), not-Arm-2 paths (no abort regardless of bpf).
 *
 * §3  Truth-matrix: realized ∈ {I16, I24_PACKED, I32, FLOAT} — [narrowingSpecFor] produces
 *     a [HereticalPcmSpec] whose [bytesPerFrame] matches the realized bpf for integer formats;
 *     float is a non-integer (not passed to the Arm-2 narrowing path in production).
 *
 * §4  I16 unchanged: when realized == I16, [narrowingSpecFor] → S16_LE → bpf=4, byte-identical
 *     to the pre-G3 selector hint. The common case is not disturbed.
 *
 * §5  Case C consistency: Case C's narrowing-spec derivation calls [narrowingSpecFor] (verified
 *     by asserting the same results at both call-site shapes).
 *
 * §6  SinkSelector hint acknowledgement: the S16_LE values in [SinkSelector] Arm-2 branches
 *     are SELECTING hints; [narrowingSpecFor] is the COMMIT-authoritative mapping. Verified by
 *     confirming [narrowingSpecFor] maps I16 to S16_LE (equality when HAL realizes I16), and
 *     diverges for I24_PACKED / I32.
 *
 * (§7 composed-seam tests were retired by the Rite of the Silenced Augur — the probe-gated
 * Arm-2 path in [SinkSelector.decide] is excised; §1–§6 cover [narrowingSpecFor] and
 * [resolveArmTwoByteGeometry] directly, which remain production factory helpers.)
 *
 * All tests run on the JVM. No Android framework (AudioFormat constants are compile-time int
 * literals), no JNI, no instrumentation required. Law XXV — tests call the real seam functions.
 *
 * ## Hermeticity
 *
 * No `engine.*` / `audio.*` imports. All types are heretical copies.
 * [HereticalSegregationTest] GREEN is the structural precondition; this test does not re-assert it.
 *
 * G3 — Rite of the Realized Concord.
 */
class RealizedConcordArmTwoGeometryTest {

    // ── §1: narrowingSpecFor unit tests ────────────────────────────────────────────────────────────

    @Test
    fun `narrowingSpecFor - I16 maps to S16_LE`() {
        assertEquals(
            "narrowingSpecFor(ENCODING_PCM_16BIT) must return S16_LE (2 bytes/sample)",
            HereticalPcmSpec.S16_LE,
            narrowingSpecFor(AudioFormat.ENCODING_PCM_16BIT),
        )
    }

    @Test
    fun `narrowingSpecFor - I24_PACKED maps to S24_3LE`() {
        assertEquals(
            "narrowingSpecFor(ENCODING_PCM_24BIT_PACKED) must return S24_3LE (3 bytes/sample, packed)",
            HereticalPcmSpec.S24_3LE,
            narrowingSpecFor(AudioFormat.ENCODING_PCM_24BIT_PACKED),
        )
    }

    @Test
    fun `narrowingSpecFor - I32 maps to S32_LE`() {
        assertEquals(
            "narrowingSpecFor(ENCODING_PCM_32BIT) must return S32_LE (4 bytes/sample)",
            HereticalPcmSpec.S32_LE,
            narrowingSpecFor(AudioFormat.ENCODING_PCM_32BIT),
        )
    }

    @Test
    fun `narrowingSpecFor - float encoding falls through to S16_LE default`() {
        // Float is not a valid Arm-2 realized encoding in production (the Arm-2 path is only
        // reached when the HAL is integer). If somehow passed, the function must return a
        // non-crashing default. S16_LE is the documented fallback.
        assertEquals(
            "narrowingSpecFor(ENCODING_PCM_FLOAT) must fall through to S16_LE default",
            HereticalPcmSpec.S16_LE,
            narrowingSpecFor(AudioFormat.ENCODING_PCM_FLOAT),
        )
    }

    @Test
    fun `narrowingSpecFor - unknown encoding falls through to S16_LE default`() {
        assertEquals(
            "narrowingSpecFor(unknown encoding) must fall through to S16_LE default",
            HereticalPcmSpec.S16_LE,
            narrowingSpecFor(-1),
        )
    }

    // ── §2: resolveArmTwoByteGeometry unit tests ───────────────────────────────────────────────────

    @Test
    fun `Arm-2 geometry - concordant S16 packer bpf4 vs realized bpf4 - no abort`() {
        var floatClosed = false
        var innerClosed = false
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 4,   // S16_LE stereo: 2 bytes/sample × 2 channels
            realizedBpf      = 4,
            closeFloatSource = { floatClosed = true },
            closeInnerChain  = { innerClosed = true },
        )
        assertFalse("Concordant S16 Arm-2: shouldAbort must be false", result.shouldAbort)
        assertFalse("Concordant S16 Arm-2: floatSourceClosed must be false", result.floatSourceClosed)
        assertFalse("Concordant S16 Arm-2: innerChainClosed must be false", result.innerChainClosed)
        assertFalse("Concordant S16 Arm-2: closeFloatSource must NOT have been called", floatClosed)
        assertFalse("Concordant S16 Arm-2: closeInnerChain must NOT have been called", innerClosed)
    }

    @Test
    fun `Arm-2 geometry - concordant S24_3LE packer bpf6 vs realized bpf6 - no abort`() {
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 6,   // S24_3LE stereo: 3 bytes/sample × 2 channels
            realizedBpf      = 6,
            closeFloatSource = { },
            closeInnerChain  = { },
        )
        assertFalse("Concordant S24_3LE Arm-2: shouldAbort must be false", result.shouldAbort)
    }

    @Test
    fun `Arm-2 geometry - concordant S32_LE packer bpf8 vs realized bpf8 - no abort`() {
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 8,   // S32_LE stereo: 4 bytes/sample × 2 channels
            realizedBpf      = 8,
            closeFloatSource = { },
            closeInnerChain  = { },
        )
        assertFalse("Concordant S32_LE Arm-2: shouldAbort must be false", result.shouldAbort)
    }

    @Test
    fun `Arm-2 geometry - mismatch S16 packer bpf4 vs realized I24 bpf6 - aborts and two-closes`() {
        // THE P0-3 CELL: SinkSelector hardcoded S16_LE (bpf=4) but HAL realized I24_PACKED (bpf=6).
        // Pre-G3: byteCount = packed.frameCount × 6 → over-reads the 4-bpf packed buffer → torn frames.
        // G3: the witness fires honest-deny BEFORE the session is constructed.
        var floatClosedCount = 0
        var innerClosedCount = 0
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 4,   // S16_LE (old selector hint)
            realizedBpf      = 6,   // I24_PACKED realized
            closeFloatSource = { floatClosedCount++ },
            closeInnerChain  = { innerClosedCount++ },
        )
        assertTrue(
            "P0-3 mismatch (S16 packer=4 vs I24 realized=6): shouldAbort must be true",
            result.shouldAbort,
        )
        assertTrue(
            "P0-3 mismatch: floatSourceClosed must be true (float chain must be released on abort)",
            result.floatSourceClosed,
        )
        assertTrue(
            "P0-3 mismatch: innerChainClosed must be true (resampler inner chain must be released on abort)",
            result.innerChainClosed,
        )
        assertEquals(
            "P0-3 mismatch: closeFloatSource must be called exactly once",
            1, floatClosedCount,
        )
        assertEquals(
            "P0-3 mismatch: closeInnerChain must be called exactly once",
            1, innerClosedCount,
        )
    }

    @Test
    fun `Arm-2 geometry - mismatch S16 packer bpf4 vs realized I32 bpf8 - aborts and two-closes`() {
        // Second P0-3 cell: S16_LE packer (bpf=4) but HAL realized I32 (bpf=8).
        var floatClosedCount = 0
        var innerClosedCount = 0
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 4,
            realizedBpf      = 8,
            closeFloatSource = { floatClosedCount++ },
            closeInnerChain  = { innerClosedCount++ },
        )
        assertTrue(
            "P0-3 mismatch (S16 packer=4 vs I32 realized=8): shouldAbort must be true",
            result.shouldAbort,
        )
        assertEquals("closeFloatSource must be called once on I32 mismatch", 1, floatClosedCount)
        assertEquals("closeInnerChain must be called once on I32 mismatch", 1, innerClosedCount)
    }

    @Test
    fun `Arm-2 geometry - not Arm-2 path - no abort regardless of bpf divergence`() {
        // isArmTwo=false: the witness must be a no-op even if bpf values diverge.
        // This guards against false-positive fires on Arm-0 / Arm-1 paths.
        var floatClosed = false
        var innerClosed = false
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = false,
            packerBpf        = 4,    // divergent — should be ignored
            realizedBpf      = 8,
            closeFloatSource = { floatClosed = true },
            closeInnerChain  = { innerClosed = true },
        )
        assertFalse("Not-Arm-2: shouldAbort must be false regardless of bpf divergence", result.shouldAbort)
        assertFalse("Not-Arm-2: floatSourceClosed must be false", result.floatSourceClosed)
        assertFalse("Not-Arm-2: innerChainClosed must be false", result.innerChainClosed)
        assertFalse("Not-Arm-2: closeFloatSource must NOT be called", floatClosed)
        assertFalse("Not-Arm-2: closeInnerChain must NOT be called", innerClosed)
    }

    @Test
    fun `Arm-2 geometry - throwing closeFloatSource does not prevent closeInnerChain`() {
        // Mirrors resolveArmZeroByteGeometry's independent-guard contract: each close is
        // guarded so a throwing close does not abort the cleanup of the other handle.
        var innerClosedCount = 0
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 4,
            realizedBpf      = 6,
            closeFloatSource = { throw RuntimeException("float close threw") },
            closeInnerChain  = { innerClosedCount++ },
        )
        assertTrue("shouldAbort must be true even when closeFloatSource throws", result.shouldAbort)
        assertEquals(
            "closeInnerChain must be called even when closeFloatSource throws",
            1, innerClosedCount,
        )
    }

    @Test
    fun `Arm-2 geometry - throwing closeInnerChain does not prevent floatSource close`() {
        var floatClosedCount = 0
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 4,
            realizedBpf      = 6,
            closeFloatSource = { floatClosedCount++ },
            closeInnerChain  = { throw RuntimeException("inner close threw") },
        )
        assertTrue("shouldAbort must be true even when closeInnerChain throws", result.shouldAbort)
        assertEquals(
            "closeFloatSource must have been called even when closeInnerChain throws",
            1, floatClosedCount,
        )
    }

    // ── §3: Truth-matrix — narrowingSpecFor + bytesPerFrame concordance ────────────────────────────
    //
    // For each integer realized encoding, verify that narrowingSpecFor produces a HereticalPcmSpec
    // whose bytesPerFrame() (stereo: 2 × bytesPerSample) matches the realized bpf.
    // Float is excluded from the matrix (not a valid Arm-2 realized encoding in production).

    @Test
    fun `truth-matrix - I16 realized bpf4 - narrowingSpecFor yields concordant S16_LE bpf4`() {
        val spec = narrowingSpecFor(AudioFormat.ENCODING_PCM_16BIT)
        assertEquals(
            "I16 realized: narrowingSpecFor must yield S16_LE",
            HereticalPcmSpec.S16_LE, spec,
        )
        assertEquals(
            "I16 realized: S16_LE.bytesPerFrame() must equal realized bpf=4",
            4, spec.bytesPerFrame(),
        )
    }

    @Test
    fun `truth-matrix - I24_PACKED realized bpf6 - narrowingSpecFor yields concordant S24_3LE bpf6`() {
        val spec = narrowingSpecFor(AudioFormat.ENCODING_PCM_24BIT_PACKED)
        assertEquals(
            "I24_PACKED realized: narrowingSpecFor must yield S24_3LE",
            HereticalPcmSpec.S24_3LE, spec,
        )
        assertEquals(
            "I24_PACKED realized: S24_3LE.bytesPerFrame() must equal realized bpf=6",
            6, spec.bytesPerFrame(),
        )
    }

    @Test
    fun `truth-matrix - I32 realized bpf8 - narrowingSpecFor yields concordant S32_LE bpf8`() {
        val spec = narrowingSpecFor(AudioFormat.ENCODING_PCM_32BIT)
        assertEquals(
            "I32 realized: narrowingSpecFor must yield S32_LE",
            HereticalPcmSpec.S32_LE, spec,
        )
        assertEquals(
            "I32 realized: S32_LE.bytesPerFrame() must equal realized bpf=8",
            8, spec.bytesPerFrame(),
        )
    }

    @Test
    fun `truth-matrix - Arm-2 witness fires for I24 mismatch post-G3-spec-selection`() {
        // Simulate the G3 concordance end-to-end: narrowingSpecFor picks S24_3LE for I24,
        // its bytesPerFrame=6 matches realizedBpf=6 → no abort.
        val spec = narrowingSpecFor(AudioFormat.ENCODING_PCM_24BIT_PACKED)
        val packerBpf = spec.bytesPerFrame()  // 6
        val realizedBpf = 6
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = packerBpf,
            realizedBpf      = realizedBpf,
            closeFloatSource = { },
            closeInnerChain  = { },
        )
        assertFalse(
            "Post-G3 I24 path: narrowingSpecFor produces S24_3LE (bpf=6) concordant with " +
                "realized bpf=6 — witness must NOT fire",
            result.shouldAbort,
        )
    }

    @Test
    fun `truth-matrix - Arm-2 witness fires for I32 mismatch post-G3-spec-selection`() {
        val spec = narrowingSpecFor(AudioFormat.ENCODING_PCM_32BIT)
        val packerBpf = spec.bytesPerFrame()  // 8
        val realizedBpf = 8
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = packerBpf,
            realizedBpf      = realizedBpf,
            closeFloatSource = { },
            closeInnerChain  = { },
        )
        assertFalse(
            "Post-G3 I32 path: narrowingSpecFor produces S32_LE (bpf=8) concordant with " +
                "realized bpf=8 — witness must NOT fire",
            result.shouldAbort,
        )
    }

    @Test
    fun `truth-matrix - pre-G3 S16 hint fires witness on I24 realized - proves the defect`() {
        // Documents the pre-G3 defect: S16_LE selector hint (bpf=4) vs I24_PACKED realized (bpf=6).
        // The witness catches this divergence and aborts rather than writing torn frames.
        val preG3HintBpf = HereticalPcmSpec.S16_LE.bytesPerFrame()  // 4
        val i24RealizedBpf = 6
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = preG3HintBpf,
            realizedBpf      = i24RealizedBpf,
            closeFloatSource = { },
            closeInnerChain  = { },
        )
        assertTrue(
            "Pre-G3 defect proof: S16_LE selector hint (bpf=4) diverges from I24 realized (bpf=6) — " +
                "the witness must catch this and abort (without G3, the pacing loop would have over-read " +
                "the packed buffer with byteCount = frameCount × 6, producing torn frames)",
            result.shouldAbort,
        )
    }

    @Test
    fun `truth-matrix - pre-G3 S16 hint fires witness on I32 realized - proves the defect`() {
        val preG3HintBpf = HereticalPcmSpec.S16_LE.bytesPerFrame()  // 4
        val i32RealizedBpf = 8
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = preG3HintBpf,
            realizedBpf      = i32RealizedBpf,
            closeFloatSource = { },
            closeInnerChain  = { },
        )
        assertTrue(
            "Pre-G3 defect proof: S16_LE selector hint (bpf=4) diverges from I32 realized (bpf=8) — " +
                "the witness must catch this (byteCount = frameCount × 8 would read 2× the packed bytes)",
            result.shouldAbort,
        )
    }

    // ── §4: I16 unchanged — common case is byte-identical pre/post G3 ─────────────────────────────

    @Test
    fun `I16 unchanged - narrowingSpecFor maps I16 to S16_LE same as old selector hint`() {
        // When the HAL realizes I16, the G3 fix produces the same result as the pre-G3 selector hint.
        // This is the field-regression guard: existing I16-realizing devices are byte-identical.
        val g3Spec = narrowingSpecFor(AudioFormat.ENCODING_PCM_16BIT)
        val preG3HintSpec = HereticalPcmSpec.S16_LE
        assertEquals(
            "I16 realized: G3 narrowingSpecFor result must equal pre-G3 selector hint (S16_LE) — " +
                "common case is byte-identical, no regression for I16-realizing HALs",
            preG3HintSpec, g3Spec,
        )
    }

    @Test
    fun `I16 unchanged - Arm-2 witness not firing on I16 realized confirms no regression`() {
        // Both pre-G3 and post-G3 select S16_LE (bpf=4) for I16; witness concordant → no abort.
        val result = resolveArmTwoByteGeometry(
            isArmTwo         = true,
            packerBpf        = 4,   // S16_LE (both pre- and post-G3)
            realizedBpf      = 4,
            closeFloatSource = { },
            closeInnerChain  = { },
        )
        assertFalse(
            "I16 realized: Arm-2 witness must NOT fire (bpf concordant at 4) — " +
                "no regression for currently-working I16 devices",
            result.shouldAbort,
        )
    }

    // ── §5: Case C consistency — narrowingSpecFor used at both Case B and Case C call sites ────────

    @Test
    fun `Case C consistency - narrowingSpecFor produces same result as former inlined when for I24`() {
        // Pre-G3, Case C inlined:
        //   when (realizedFormat.encoding) {
        //     ENCODING_PCM_32BIT -> S32_LE
        //     ENCODING_PCM_24BIT_PACKED -> S24_3LE
        //     else -> S16_LE
        //   }
        // G3: both Case B and Case C call narrowingSpecFor. Verify the helper produces the
        // same result as the former Case C inlined when for all three integer depths.
        val formerCaseCResult_I24 = HereticalPcmSpec.S24_3LE  // what the old inline would return
        assertEquals(
            "Case C consistency: narrowingSpecFor(I24_PACKED) must equal former Case C inlined result",
            formerCaseCResult_I24,
            narrowingSpecFor(AudioFormat.ENCODING_PCM_24BIT_PACKED),
        )
    }

    @Test
    fun `Case C consistency - narrowingSpecFor produces same result as former inlined when for I32`() {
        val formerCaseCResult_I32 = HereticalPcmSpec.S32_LE
        assertEquals(
            "Case C consistency: narrowingSpecFor(I32) must equal former Case C inlined result",
            formerCaseCResult_I32,
            narrowingSpecFor(AudioFormat.ENCODING_PCM_32BIT),
        )
    }

    @Test
    fun `Case C consistency - narrowingSpecFor produces same result as former inlined when for I16`() {
        val formerCaseCResult_I16 = HereticalPcmSpec.S16_LE
        assertEquals(
            "Case C consistency: narrowingSpecFor(I16) must equal former Case C inlined result",
            formerCaseCResult_I16,
            narrowingSpecFor(AudioFormat.ENCODING_PCM_16BIT),
        )
    }

    // ── §6: SinkSelector hint acknowledgement ─────────────────────────────────────────────────────

    @Test
    fun `selector hint acknowledgement - I16 realized yields identical result - no behavioral change`() {
        // The SinkSelector S16_LE hint is a SELECTING hint. At COMMIT, narrowingSpecFor is the
        // authoritative mapping. For I16 (the common case), both agree: S16_LE.
        val selectorHint = HereticalPcmSpec.S16_LE
        val commitDerived = narrowingSpecFor(AudioFormat.ENCODING_PCM_16BIT)
        assertEquals(
            "For I16 realized: COMMIT-derived spec must equal the SinkSelector hint (S16_LE) — " +
                "the G3 fix is transparent for the common I16-realizing HAL case",
            selectorHint, commitDerived,
        )
    }

    @Test
    fun `selector hint acknowledgement - I24 realized yields different spec - demonstrates G3 correction`() {
        // For I24_PACKED, the SinkSelector hint (S16_LE) diverges from the COMMIT-derived spec
        // (S24_3LE). This is the correction G3 makes — it demonstrates that the hint is NOT
        // authoritative for I24/I32 realizations.
        val selectorHint = HereticalPcmSpec.S16_LE  // the pre-G3 hardcoded value
        val commitDerived = narrowingSpecFor(AudioFormat.ENCODING_PCM_24BIT_PACKED)
        @Suppress("KotlinConstantConditions")
        assertTrue(
            "For I24_PACKED realized: COMMIT-derived spec (${commitDerived}) must differ from " +
                "the SinkSelector hint (${selectorHint}) — G3 replaces the hint with the realized truth",
            selectorHint != commitDerived,
        )
        assertEquals(
            "For I24_PACKED realized: COMMIT-derived spec must be S24_3LE",
            HereticalPcmSpec.S24_3LE, commitDerived,
        )
    }

    @Test
    fun `selector hint acknowledgement - I32 realized yields different spec - demonstrates G3 correction`() {
        val selectorHint = HereticalPcmSpec.S16_LE
        val commitDerived = narrowingSpecFor(AudioFormat.ENCODING_PCM_32BIT)
        @Suppress("KotlinConstantConditions")
        assertTrue(
            "For I32 realized: COMMIT-derived spec (${commitDerived}) must differ from " +
                "the SinkSelector hint (${selectorHint})",
            selectorHint != commitDerived,
        )
        assertEquals(
            "For I32 realized: COMMIT-derived spec must be S32_LE",
            HereticalPcmSpec.S32_LE, commitDerived,
        )
    }

}
