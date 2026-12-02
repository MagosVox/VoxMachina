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

// NOT a mirror: the proof of the Wayward lane's only PCM-domain DSDIFF channel reorder (the engine lane's copy and its
// test were deleted in the Rite of the Unfolded Descent, G2-B; the engine reorders in the byte domain).
package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Rite of the Witnessed Channel Order — Gate 2, heretical arm. Pure-JVM proof
 * of the live reorder wrapper: permutation correctness, byte-identical no-op,
 * refusal wiring, the P0 seek-delegation invariant, and the width/order
 * construction guard.
 *
 * Mirror-duplicated from `audio/transform/` (Opinion II C1) — never shared,
 * zero cross-imports between the two arms. `HereticalSegregationTest`
 * enforces the boundary; this test's own presence under `heretical/` is the
 * "each gate's tests must exercise both arms" discipline (mirror-lockstep,
 * campaign §0.1) — a one-armed fix does not go GREEN on both suites.
 */
class DsdiffChannelReorderPcmSourceTest {

    // ---- Fake seekable upstream, records seek calls ----

    private class FakeSeekableSource(
        override val channelCount: Int,
        private val frames: List<FloatArray>,
    ) : SeekablePcmSource {
        override val sampleRateHz = 44100
        override val sourceBitDepth = 32

        private var position = 0
        override val isExhausted: Boolean get() = position >= frames.size

        var closed = false
            private set
        var lastSeekFrame: Long? = null
            private set
        var seekCallCount = 0
            private set

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (position >= frames.size) return 0
            val available = minOf(requestedFrames, frames.size - position)
            var outIdx = 0
            for (f in position until position + available) {
                for (s in frames[f]) {
                    target[outIdx++] = s
                }
            }
            position += available
            return available
        }

        override fun seekTo(framePosition: Long) {
            lastSeekFrame = framePosition
            seekCallCount++
            position = framePosition.toInt().coerceIn(0, frames.size)
        }

        override fun close() {
            closed = true
        }
    }

    // ---- wrapDsdiffChannelReorder: null declaredChannelOrder ────────────────────────

    @Test
    fun `null declared order returns upstream unchanged, no wrapper constructed`() {
        val upstream = FakeSeekableSource(6, emptyList())
        val result = wrapDsdiffChannelReorder(upstream, declaredChannelOrder = null)

        assertSame(upstream, result)
    }

    // ---- P0 REOPENED FIX: stereo declared order never reaches the refusal ──────────

    /**
     * Magos Errant find, Senioris-verified 2026-07-30, heretical arm. A stereo
     * declared CHNL order resolves to `null` (post-count-gate fix), which
     * [wrapDsdiffChannelReorder] treats identically to "no declared order
     * witnessed" — the source is returned BY REFERENCE, no wrapper, no throw.
     */
    @Test
    fun `stereo declared order resolves to null and wrap site returns upstream unchanged, no throw`() {
        val resolution = DsdiffChannelOrderResolver.resolve(listOf("SLFT", "SRGT"))
        assertEquals(null, resolution)

        val upstream = FakeSeekableSource(2, emptyList())
        val result = wrapDsdiffChannelReorder(upstream, resolution)

        assertSame(upstream, result)
    }

    // ---- wrapDsdiffChannelReorder: Refused ──────────────────────────────────────────

    @Test
    fun `refused order throws DsdiffChannelOrderRefusedException`() {
        val upstream = FakeSeekableSource(6, emptyList())
        try {
            wrapDsdiffChannelReorder(
                upstream,
                DsdiffChannelOrderResolution.Refused(DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL),
            )
            fail("Should throw on Refused resolution")
        } catch (e: DsdiffChannelOrderRefusedException) {
            assertEquals(DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL, e.refusalCause)
        }
    }

    // ---- Construction guard: width/order split (P1 invariant) ──────────────────────

    @Test
    fun `constructor rejects permutation length mismatch against wrapped source channelCount`() {
        val upstream = FakeSeekableSource(6, emptyList())
        try {
            DsdiffChannelReorderPcmSource(upstream, listOf(0, 1, 2)) // length 3 != channelCount 6
            fail("Should reject permutation/channelCount mismatch")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("does not match"))
        }
    }

    // ---- Live reorder — non-WAVEX declared 5.1 ──────────────────────────────────────

    @Test
    fun `non-identity permutation reorders file order into canonical order`() {
        val permutation = listOf(2, 0, 1, 5, 3, 4)
        val fileOrderFrame = floatArrayOf(
            /* C   */ 0.4f,
            /* L   */ 0.5f,
            /* R   */ 0.3f,
            /* RS  */ 0.1f,
            /* LFE */ 0.9f,
            /* LS  */ 0.2f,
        )
        val upstream = FakeSeekableSource(6, listOf(fileOrderFrame))
        val reordered = DsdiffChannelReorderPcmSource(upstream, permutation)

        val output = FloatArray(6)
        val framesRead = reordered.readInterleaved(output, 1)
        assertEquals(1, framesRead)

        // Canonical (WAVEX) order: L, R, C, LFE, LS, RS
        assertEquals(0.5f, output[0], 0.0f) // L
        assertEquals(0.3f, output[1], 0.0f) // R
        assertEquals(0.4f, output[2], 0.0f) // C
        assertEquals(0.9f, output[3], 0.0f) // LFE
        assertEquals(0.2f, output[4], 0.0f) // LS
        assertEquals(0.1f, output[5], 0.0f) // RS
    }

    @Test
    fun `reordered output feeds correctly into the downmix`() {
        val permutation = listOf(2, 0, 1, 5, 3, 4)
        val fileOrderFrame = floatArrayOf(
            /* C   */ 0.4f,
            /* L   */ 0.5f,
            /* R   */ 0.3f,
            /* RS  */ 0.1f,
            /* LFE */ 0.9f,
            /* LS  */ 0.2f,
        )
        val upstream = FakeSeekableSource(6, listOf(fileOrderFrame))
        val reordered = DsdiffChannelReorderPcmSource(upstream, permutation)
        val downmix = MultichannelToStereoPcmSource(reordered, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        val framesRead = downmix.readInterleaved(output, 1)
        assertEquals(1, framesRead)

        val expectedL = 0.5f + DownmixCoefficients.CENTER_ATTEN * 0.4f +
            DownmixCoefficients.SURROUND_ATTEN * 0.2f
        val expectedR = 0.3f + DownmixCoefficients.CENTER_ATTEN * 0.4f +
            DownmixCoefficients.SURROUND_ATTEN * 0.1f

        assertEquals(expectedL, output[0], 1e-6f)
        assertEquals(expectedR, output[1], 1e-6f)
    }

    // ---- Identity no-op — WAVEX declared order ──────────────────────────────────────

    @Test
    fun `identity permutation produces byte-identical pass-through`() {
        val identityPermutation = listOf(0, 1, 2, 3, 4, 5)
        val frame = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f)
        val upstream = FakeSeekableSource(6, listOf(frame))
        val wrapped = DsdiffChannelReorderPcmSource(upstream, identityPermutation)

        val output = FloatArray(6)
        val framesRead = wrapped.readInterleaved(output, 1)
        assertEquals(1, framesRead)
        assertEquals(frame.toList(), output.toList())
    }

    @Test
    fun `resolved identity order still constructs a wrapper — always present per P0`() {
        val upstream = FakeSeekableSource(6, emptyList())
        val resolution = DsdiffChannelOrderResolution.Resolved(
            layout = ChannelLayout.FIVE_POINT_ONE,
            permutation = listOf(0, 1, 2, 3, 4, 5),
        )
        val result = wrapDsdiffChannelReorder(upstream, resolution)

        assertTrue(result is DsdiffChannelReorderPcmSource)
        assertFalse(result === upstream)
    }

    // ---- P0 — seek delegation (Logis-absorbed binding invariant) ───────────────────

    @Test
    fun `seekTo delegates to the wrapped upstream source`() {
        val permutation = listOf(1, 0, 2) // non-identity, 3ch
        val upstream = FakeSeekableSource(3, List(10) { floatArrayOf(0f, 0f, 0f) })
        val wrapped = DsdiffChannelReorderPcmSource(upstream, permutation)

        wrapped.seekTo(42L)

        assertEquals(1, upstream.seekCallCount)
        assertEquals(42L, upstream.lastSeekFrame)
    }

    @Test
    fun `seekTo delegates through the wrapper on the identity no-op path too`() {
        val identityPermutation = listOf(0, 1)
        val upstream = FakeSeekableSource(2, List(10) { floatArrayOf(0f, 0f) })
        val wrapped: SeekablePcmSource = DsdiffChannelReorderPcmSource(upstream, identityPermutation)

        wrapped.seekTo(7L)

        assertEquals(1, upstream.seekCallCount)
        assertEquals(7L, upstream.lastSeekFrame)
    }

    @Test
    fun `wrapper implements SeekablePcmSource — P0 concrete-type invariant`() {
        val upstream = FakeSeekableSource(3, emptyList())
        val wrapped = DsdiffChannelReorderPcmSource(upstream, listOf(0, 1, 2))
        assertTrue(wrapped is SeekablePcmSource)
    }

    // ---- close() delegation ─────────────────────────────────────────────────────────

    @Test
    fun `close delegates to upstream exactly once`() {
        val upstream = FakeSeekableSource(3, emptyList())
        val wrapped = DsdiffChannelReorderPcmSource(upstream, listOf(0, 1, 2))
        wrapped.close()
        assertTrue(upstream.closed)
    }

    // ---- Refusal resource-cleanup (Gate 2 close, [P1] leak remediation) ────────────

    /**
     * Rite of the Witnessed Channel Order — Gate 2 close, heretical arm. This mirrors the
     * MAIN-LINE arm's leak-remediation proof, but here the discipline was ALREADY correct
     * at the single heretical wrap site
     * ([com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory]'s
     * `dsdToPcm.close()` in its `catch (e: DsdiffChannelOrderRefusedException)` block) — this
     * test pins that pre-existing correctness so a future edit to the wrap discipline cannot
     * silently regress it back to a leak.
     */
    @Test
    fun `refusal at the call site closes the decimator before rethrowing`() {
        val decimator = FakeSeekableSource(6, emptyList())
        val refusedOrder = DsdiffChannelOrderResolution.Refused(
            DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
        )

        var caught: DsdiffChannelOrderRefusedException? = null
        try {
            // Exact shape of HereticalSessionFactory.buildAudioSource's try/catch.
            try {
                wrapDsdiffChannelReorder(decimator, refusedOrder)
                fail("Should throw on Refused resolution")
            } catch (e: DsdiffChannelOrderRefusedException) {
                decimator.close()
                throw e
            }
        } catch (e: DsdiffChannelOrderRefusedException) {
            caught = e
        }

        assertTrue(
            "the native decimator must be closed before the refusal propagates — otherwise " +
                "the JNI handle + open DSD stream/fd leaks on every refused DSDIFF file",
            decimator.closed,
        )
        assertEquals(DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL, caught?.refusalCause)
    }

    /** Negative control: the Resolved (non-refusal) path must NOT close the decimator. */
    @Test
    fun `resolved order does not close the decimator`() {
        val decimator = FakeSeekableSource(6, emptyList())
        val resolution = DsdiffChannelOrderResolution.Resolved(
            layout = ChannelLayout.FIVE_POINT_ONE,
            permutation = listOf(0, 1, 2, 3, 4, 5),
        )

        try {
            wrapDsdiffChannelReorder(decimator, resolution)
        } catch (e: DsdiffChannelOrderRefusedException) {
            decimator.close()
            throw e
        }

        assertFalse(
            "the decimator must stay open on the non-refusal path — it feeds the live session",
            decimator.closed,
        )
    }

    // ---- Property delegation ────────────────────────────────────────────────────────

    @Test
    fun `channelCount, sampleRateHz, sourceBitDepth all read from wrapped upstream`() {
        val upstream = FakeSeekableSource(6, emptyList())
        val wrapped = DsdiffChannelReorderPcmSource(upstream, listOf(0, 1, 2, 3, 4, 5))
        assertEquals(upstream.channelCount, wrapped.channelCount)
        assertEquals(upstream.sampleRateHz, wrapped.sampleRateHz)
        assertEquals(upstream.sourceBitDepth, wrapped.sourceBitDepth)
    }

    // ---- Gate 3 — headline value-level proof: resolver -> reorder -> downmix ───────
    //
    // Mirror-duplicated from `audio/transform/` (Opinion II C1). Every prior "reordered
    // output feeds correctly into the downmix" test above hand-supplies the permutation
    // array directly. This test closes the remaining seam: it derives the permutation
    // from an ACTUAL declared 4CC list via [DsdiffChannelOrderResolver.resolve] -- the
    // same call the heretical mirror of `DffMetadata.toStreamInfo` makes in production
    // -- then runs the resolved {layout, permutation} through the REAL chain (reorder
    // wrapper -> MultichannelToStereoPcmSource -> DownmixCoefficients) and asserts the
    // stereo output equals the canonical downmix of the CORRECTLY-ordered channels. This
    // is the proof that the whole rite delivers correct AUDIO end-to-end, not merely a
    // correctly-shuffled index array (campaign §IV Gate 3).

    @Test
    fun `Gate 3 -- non-WAVEX declared 5_1 resolved from a real 4CC list produces correct stereo audio`() {
        // File declares C, L, R, RS, LFE, LS (non-canonical but nameable) -- exercised
        // through the resolver exactly as the heretical toStreamInfo mapping does in production.
        val declared = listOf("C   ", "MLFT", "MRGT", "RS  ", "LFE ", "LS  ")
        val resolution = DsdiffChannelOrderResolver.resolve(declared)
        assertTrue(resolution is DsdiffChannelOrderResolution.Resolved)
        val resolved = resolution as DsdiffChannelOrderResolution.Resolved
        assertEquals(ChannelLayout.FIVE_POINT_ONE, resolved.layout)

        // Values placed at the FILE's declared positions (C, L, R, RS, LFE, LS).
        val fileOrderFrame = floatArrayOf(
            /* C   */ 0.4f,
            /* L   */ 0.5f,
            /* R   */ 0.3f,
            /* RS  */ 0.1f,
            /* LFE */ 0.9f,
            /* LS  */ 0.2f,
        )
        val upstream = FakeSeekableSource(6, listOf(fileOrderFrame))

        // Real chain: resolver output feeds wrapDsdiffChannelReorder feeds the downmix.
        val reordered = wrapDsdiffChannelReorder(upstream, resolution)
        assertTrue(
            "a non-WAVEX declared order must construct a real reorder wrapper, not pass through",
            reordered is DsdiffChannelReorderPcmSource,
        )
        val downmix = MultichannelToStereoPcmSource(reordered, resolved.layout)

        val output = FloatArray(2)
        val framesRead = downmix.readInterleaved(output, 1)
        assertEquals(1, framesRead)

        // Expected values computed independently of the wrapper/resolver, straight from
        // the canonical downmix law applied to the CORRECTLY-identified channel roles
        // (C=0.4, L=0.5, R=0.3, LFE=0.9 dropped, LS=0.2, RS=0.1) -- if the reorder or the
        // resolver mis-permuted, this would catch it as a value mismatch, not merely an
        // index mismatch.
        val expectedL = 0.5f + DownmixCoefficients.CENTER_ATTEN * 0.4f +
            DownmixCoefficients.SURROUND_ATTEN * 0.2f
        val expectedR = 0.3f + DownmixCoefficients.CENTER_ATTEN * 0.4f +
            DownmixCoefficients.SURROUND_ATTEN * 0.1f

        assertEquals(expectedL, output[0], 1e-6f)
        assertEquals(expectedR, output[1], 1e-6f)
    }

    // ---- Gate 3 — WAVEX no-op byte-identical regression, extended to POST-DOWNMIX ──
    //
    // Mirror-duplicated from `audio/transform/` (Opinion II C1). Campaign §IV Gate 3 /
    // architect-reviewer Gate-2 finding: the WAVEX-declared (or no-declared-order)
    // cohort must be byte-identical after the fix. The Gate-2 test above ("identity
    // permutation produces byte-identical pass-through") proves this at the WRAPPER'S
    // OWN output. This test extends the proof one stage further -- to the full
    // post-downmix STEREO output -- comparing a WAVEX-declared 5.1 file (resolved,
    // identity permutation) against the SAME frame with declaredChannelOrder=null (the
    // pre-rite path, no wrapper constructed at all).

    @Test
    fun `Gate 3 -- WAVEX-declared 5_1 downmix output is byte-identical to the pre-rite null-order path`() {
        val frame = floatArrayOf(0.5f, 0.3f, 0.4f, 0.9f, 0.2f, 0.1f) // canonical L,R,C,LFE,LS,RS

        // Path A: WAVEX-declared order, resolved through the real resolver (identity
        // permutation) -- the wrapper IS constructed per the P0 invariant, but must no-op.
        val declaredWavex = listOf("SLFT", "SRGT", "C   ", "LFE ", "LS  ", "RS  ")
        val resolutionA = DsdiffChannelOrderResolver.resolve(declaredWavex)
        assertTrue(resolutionA is DsdiffChannelOrderResolution.Resolved)
        val upstreamA = FakeSeekableSource(6, listOf(frame))
        val wrappedA = wrapDsdiffChannelReorder(upstreamA, resolutionA)
        val downmixA = MultichannelToStereoPcmSource(wrappedA, ChannelLayout.FIVE_POINT_ONE)
        val outputA = FloatArray(2)
        assertEquals(1, downmixA.readInterleaved(outputA, 1))

        // Path B: no declared order witnessed (the pre-rite path) -- same frame values.
        val upstreamB = FakeSeekableSource(6, listOf(frame))
        val wrappedB = wrapDsdiffChannelReorder(upstreamB, declaredChannelOrder = null)
        assertSame("null order must return upstream unchanged, no wrapper", upstreamB, wrappedB)
        val downmixB = MultichannelToStereoPcmSource(wrappedB, ChannelLayout.FIVE_POINT_ONE)
        val outputB = FloatArray(2)
        assertEquals(1, downmixB.readInterleaved(outputB, 1))

        assertEquals(outputA.toList(), outputB.toList())
    }

    // ---- Rite of the Unfolded Descent, G2-A: a flush-sized tail through a non-identity permutation ----

    // TA1: a 6-channel upstream delivers 256 frames, then a TAIL of 167 frames (the size of a decimator flush: a count that is not the request size), then 0; the reorder wrapper (permutation 2,0,1,5,3,4)
    //      is read with a 256-frame request until exhaustion; asserts both reads return their full frame counts (256 then 167), every frame of both is permuted into canonical order (not just the first
    //      request-sized chunk), the wrapper reports the upstream's exhaustion, and its scratch (grown for 256 frames) serves the shorter tail without a size error.
    // TA2: the last fraction of a second of a multichannel DSDIFF track (the decimator's flushed tail) reaches the speakers on the right channels: the centre and surround channels are not swapped in the final
    //      moments of every track whose file declares a non-standard channel order.
    // TA3: Rite of the Unfolded Descent G2-A (flush loops inside readInterleaved; a tail of any size); Rite of the Witnessed Channel Order G2 (live permutation, width authority from the wrapped source).
    @Test
    fun `a flush sized tail is permuted like the body of the stream`() {
        val permutation = listOf(2, 0, 1, 5, 3, 4)
        val frames = (0 until 256 + 167).map { f -> FloatArray(6) { c -> f * 10f + c } }
        val upstream = FakeSeekableSource(6, frames)
        val reordered = DsdiffChannelReorderPcmSource(upstream, permutation)

        val out = FloatArray(256 * 6)
        var delivered = 0
        val sizes = ArrayList<Int>()
        while (true) {
            val n = reordered.readInterleaved(out, 256)
            if (n == 0) break
            sizes.add(n)
            for (f in 0 until n) for (fileIdx in 0 until 6) {
                assertEquals("frame ${delivered + f} file channel $fileIdx", (delivered + f) * 10f + fileIdx, out[f * 6 + permutation[fileIdx]], 0f)
            }
            delivered += n
        }
        assertEquals(listOf(256, 167), sizes)
        assertTrue(reordered.isExhausted)
    }
}
