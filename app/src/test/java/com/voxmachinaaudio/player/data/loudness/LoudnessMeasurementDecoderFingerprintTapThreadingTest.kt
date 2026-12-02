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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.sin

/**
 * Decode-tap threading proof against the REAL, live [LoudnessMeasurementDecoder.runAccumulationLoop]
 * body — Rite of the Attested Identity, Gate 2 close-out fold (Scrutator
 * P0: "This covers the LIVE decode path you modified"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G2.
 *
 * **Why this reaches the real loop, unlike [LoudnessMeasurementDecoderDsdDecimationTest]
 * et al.** Every OTHER test of this class hits a native `.so`-loading
 * boundary before reaching [LoudnessMeasurementDecoder.runAccumulationLoop]
 * (that test's own KDoc). [LoudnessMeasurementDecoder.runAccumulationLoop]
 * was widened `internal` specifically as a test seam (its own KDoc) — this
 * suite drives it DIRECTLY with a synthetic [PcmFloatSource] (pure Kotlin,
 * no native dependency) and a synthetic [LoudnessAccumulator]-consuming
 * [FingerprintDecodeTap], so the loop body under test is the SAME one
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring]
 * now reaches in production.
 *
 * **Three exit paths, one contract each time:** [FingerprintDecodeTap.onStart]
 * exactly once, [FingerprintDecodeTap.onEnd] exactly once, and the loudness
 * [LoudnessMeasurementDecoder.Result] is IDENTICAL with vs. without a tap
 * wired (the tap's presence never perturbs the loudness measurement itself
 * — [FingerprintDecodeTap]'s own contract KDoc).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDecoderFingerprintTapThreadingTest {

    /** Deterministic, pure-Kotlin [PcmFloatSource] — no native dependency,
     *  so it reaches [LoudnessMeasurementDecoder.runAccumulationLoop]
     *  directly. [onRead] fires at the START of every [readInterleaved]
     *  call (0-indexed by call count), letting a test trigger cancellation
     *  or an exception mid-loop without special-casing the loop itself. */
    private class ScriptedPcmFloatSource(
        override val sampleRateHz: Int = 8_000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 16,
        private val totalFrames: Int,
        private val onRead: (callIndex: Int) -> Unit = {},
    ) : PcmFloatSource {
        var readCallCount = 0
            private set
        private var framesProduced = 0

        override val isExhausted: Boolean get() = framesProduced >= totalFrames

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            onRead(readCallCount)
            readCallCount++
            if (framesProduced >= totalFrames) return 0
            val frames = minOf(requestedFrames, totalFrames - framesProduced)
            for (f in 0 until frames) {
                for (c in 0 until channelCount) {
                    // Non-zero, non-silent deterministic content — LoudnessAccumulator
                    // must fold in real signal for finish() to yield a non-null result.
                    target[f * channelCount + c] = 0.2f * sin((framesProduced + f).toFloat() * 0.1f)
                }
            }
            framesProduced += frames
            return frames
        }

        override fun close() {}
    }

    private class CountingFingerprintTap : FingerprintDecodeTap {
        var onStartCount = 0
            private set
        var onSliceCount = 0
            private set
        var onEndCount = 0
            private set
        var lastSampleRateHz = -1
            private set
        var lastChannelCount = -1
            private set

        override fun onStart(sampleRateHz: Int, channelCount: Int) {
            onStartCount++
            lastSampleRateHz = sampleRateHz
            lastChannelCount = channelCount
        }

        override fun onSlice(interleaved: FloatArray, frameCount: Int) {
            onSliceCount++
        }

        override fun onEnd() {
            onEndCount++
        }
    }

    /** ~5 slices' worth at 8kHz/80ms-per-slice (640 frames/slice) — enough
     *  iterations for a mid-loop trigger to land before EOF. */
    private fun freshSource(onRead: (Int) -> Unit = {}) =
        ScriptedPcmFloatSource(totalFrames = 640 * 5, onRead = onRead)

    // =========================================================================
    // (a) Normal EOF
    // =========================================================================

    @Test
    fun `normal EOF — onStart and onEnd fire exactly once`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)
        val tap = CountingFingerprintTap()

        val result = decoder.runAccumulationLoop(
            source = freshSource(),
            displayName = "eof-test",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = tap,
            onCancelledQuiesce = {},
        )

        assertEquals(1, tap.onStartCount)
        assertEquals(1, tap.onEndCount)
        assertTrue("normal EOF must fold real signal into a non-null Result", result != null)
        assertTrue("at least one slice must have reached the tap before EOF", tap.onSliceCount > 0)
        assertEquals(8_000, tap.lastSampleRateHz)
        assertEquals(2, tap.lastChannelCount)
    }

    // TA1: the live loop over a scripted source that reaches its end, with a decoder witness reporting that the
    //      stream ended at a change of shape; asserts a null Result, endReason FAILED, the tap's one onEnd (as on
    //      every FAILED path), and (control) the same source with the witness false measures as before.
    // TA2: a file the decoder could only partly decode never gets a stored loudness (whole-file only).
    // TA3: campaign_rite_of_the_witnessed_family.md (G2; Concillium item 7); INV-13.
    @Test
    fun `a decode that ended at a change of shape is FAILED`() {
        val decoder = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication())
        val tap = CountingFingerprintTap()
        val result = decoder.runAccumulationLoop(
            source = freshSource(),
            displayName = "shape-change",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = tap,
            decodeEnd = object : com.voxmachinaaudio.player.common.DecodeEndWitness {
                override val endedAtShapeChange = true
            },
            onCancelledQuiesce = {},
        )
        assertTrue("no partial result", result == null)
        assertEquals(MeasureEndReason.FAILED, decoder.endReason)
        assertEquals(1, tap.onEndCount)

        val control = decoder.runAccumulationLoop(
            source = freshSource(),
            displayName = "natural-end",
            durationMs = 0L,
            onProgress = {},
            decodeEnd = object : com.voxmachinaaudio.player.common.DecodeEndWitness {
                override val endedAtShapeChange = false
            },
            onCancelledQuiesce = {},
        )
        assertTrue("a natural end still measures", control != null)
        assertEquals(MeasureEndReason.MEASURED, decoder.endReason)
    }

    // =========================================================================
    // (b) Mid-loop cancellation
    // =========================================================================

    @Test
    fun `mid-loop cancellation — onStart and onEnd still fire exactly once, Result is null`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)
        val tap = CountingFingerprintTap()

        // Cancel from inside the 3rd readInterleaved call (index 2) — the
        // NEXT top-of-loop cancelledFlag check (before a 4th read) observes
        // it and returns null via onCancelledQuiesce, never reaching EOF.
        val source = freshSource(onRead = { callIndex -> if (callIndex == 2) decoder.cancel() })

        val result = decoder.runAccumulationLoop(
            source = source,
            displayName = "cancel-test",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = tap,
            onCancelledQuiesce = {},
        )

        assertNull("a cancelled decode is whole-file-only null, per measure's own INV-13 contract", result)
        assertEquals(1, tap.onStartCount)
        assertEquals(1, tap.onEndCount)
        // Cancellation is observed BEFORE EOF — the source must not have been
        // driven all the way to exhaustion.
        assertTrue(
            "cancellation must land before the source naturally exhausts",
            source.readCallCount < 6,
        )
    }

    // =========================================================================
    // (c) Mid-loop exception from the source
    // =========================================================================

    @Test
    fun `mid-loop exception from the source — onStart and onEnd still fire exactly once, Result is null`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)
        val tap = CountingFingerprintTap()

        val source = freshSource(onRead = { callIndex ->
            if (callIndex == 2) throw RuntimeException("synthetic mid-decode failure")
        })

        val result = decoder.runAccumulationLoop(
            source = source,
            displayName = "exception-test",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = tap,
            onCancelledQuiesce = {},
        )

        assertNull("a decode-loop exception yields null, per the existing catch(Exception) contract", result)
        assertEquals(1, tap.onStartCount)
        assertEquals(1, tap.onEndCount)
    }

    // =========================================================================
    // Loudness Result identical with vs. without a tap wired
    // =========================================================================

    @Test
    fun `loudness Result is identical whether or not a fingerprintTap is supplied`() {
        val ctx = RuntimeEnvironment.getApplication()

        val decoderNoTap = LoudnessMeasurementDecoder(ctx)
        val resultNoTap = decoderNoTap.runAccumulationLoop(
            source = freshSource(),
            displayName = "no-tap",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = null,
            onCancelledQuiesce = {},
        )

        val decoderWithTap = LoudnessMeasurementDecoder(ctx)
        val resultWithTap = decoderWithTap.runAccumulationLoop(
            source = freshSource(),
            displayName = "with-tap",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = CountingFingerprintTap(),
            onCancelledQuiesce = {},
        )

        assertTrue(resultNoTap != null)
        assertEquals(resultNoTap, resultWithTap)
    }

    /**
     * The scan measures the low band (Rite of the Tempered Foundation G1, execution doc §5.2; Veritas P1, Logis +
     * Scrutator). TA1: the live [LoudnessMeasurementDecoder.runAccumulationLoop] builds its accumulator with
     * `measureLowBand` and carries [LoudnessMeasurementDecoder.Result.lowBand] out, with a finite `P_low`.
     * TA2: every writer maps `result.lowBand`; were the loop to drop it, each scan would write NULL scalars and the
     * Backfill lane would re-decode the whole library on every pass, with every composition test (fake decoders)
     * still green. TA3: exact presence and finiteness; the values themselves are pinned by `LowBandScanSeriesTest`.
     */
    @Test
    fun `the live loop measures the low band and carries it out`() {
        val result = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()).runAccumulationLoop(
            source = ScriptedPcmFloatSource(totalFrames = 8_000 * 3),
            displayName = "low-band",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = null,
            onCancelledQuiesce = {},
        )
        val low = requireNotNull(requireNotNull(result).lowBand) { "the scan must carry the low-band scalars" }
        assertTrue("P_low must be finite", low.lowPeakDbtp.isFinite())
        // Coda G1: the scripted source runs at 8 kHz (Nyquist 4 kHz, above the 3 kHz corner), so the upper band is measured too.
        assertTrue("P_high must be measured and finite at 8 kHz", low.upperPeakDbtp?.isFinite() == true)
    }

    /**
     * A THROWING tap must never alter the loudness Result — [FingerprintDecodeTap]'s
     * own exception-isolation contract, proven directly (not merely
     * documented) against the live loop.
     */
    @Test
    fun `a throwing fingerprintTap never alters the loudness Result`() {
        val ctx = RuntimeEnvironment.getApplication()

        val decoderNoTap = LoudnessMeasurementDecoder(ctx)
        val resultNoTap = decoderNoTap.runAccumulationLoop(
            source = freshSource(),
            displayName = "no-tap-baseline",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = null,
            onCancelledQuiesce = {},
        )

        val throwingTap = object : FingerprintDecodeTap {
            override fun onStart(sampleRateHz: Int, channelCount: Int) {
                throw RuntimeException("tap onStart exploded")
            }

            override fun onSlice(interleaved: FloatArray, frameCount: Int) {
                throw RuntimeException("tap onSlice exploded")
            }

            override fun onEnd() {
                throw RuntimeException("tap onEnd exploded")
            }
        }

        val decoderWithThrowingTap = LoudnessMeasurementDecoder(ctx)
        val resultWithThrowingTap = decoderWithThrowingTap.runAccumulationLoop(
            source = freshSource(),
            displayName = "throwing-tap",
            durationMs = 0L,
            onProgress = {},
            fingerprintTap = throwingTap,
            onCancelledQuiesce = {},
        )

        assertTrue(resultNoTap != null)
        assertEquals(resultNoTap, resultWithThrowingTap)
    }
}
