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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device REAL native-resampler test — Rite of the Faithful Frame, Gate B-R.
 *
 * [HotSwappableResamplerSourceTest] (JVM, `app/src/test`) exercises the hot-swap
 * invariants against an injected [FakeResampler] — no JNI. This is its
 * on-device twin: it deliberately does **not** use the internal
 * `resamplerFactory` test seam, and instead lets [HotSwappableResamplerSource]'s
 * public constructor default to the REAL [com.voxmachinaaudio.player.audio.transform.NativeResamplingPcmSource]
 * — real JNI, real resampler cascade, real native overflow-producing process
 * calls — so [resetResamplerForSeek] is asserted against the actual mechanism
 * it exists to reset (Premise P11), not a fake standing in for it.
 *
 * The native resampler shares the same `.so` as [FlacNativeBridge]
 * (`voxmachina_secundus_transport`) per [com.voxmachinaaudio.player.audio.NativeResamplerBridge]'s
 * own KDoc ("Mirrors UsbIsoJniBridge loading pattern... same shared library"),
 * so [FlacNativeBridge.isAvailable] is the correct availability guard.
 *
 * ## Method
 * A [SwitchableFillSource] upstream at 44,100 Hz feeds a resampler targeting
 * 48,000 Hz (active mode — ratio != 1, guaranteed non-empty
 * `overflowBuf`/FIR history to stale). The source emits a constant fill value:
 * `PRE` before a simulated seek, `POST` after. Reading in small chunks against
 * upsampling reliably fills the native overflow buffer with `PRE`-derived
 * samples that a correct seek must never serve once the content switches to
 * `POST`.
 */
@RunWith(AndroidJUnit4::class)
class HotSwappableResamplerSourceSeekResetTest {

    private companion object {
        const val INPUT_RATE_HZ = 44_100
        const val OUTPUT_RATE_HZ = 48_000
        const val CHANNELS = 2
        const val PRE_VALUE = -1.0f
        const val POST_VALUE = 1.0f
        const val PRIME_READS = 6
        const val READ_FRAMES = 32
    }

    /** [PcmFloatSource] whose fill value can be switched mid-stream (simulates a seek landing). */
    private class SwitchableFillSource(
        override val sampleRateHz: Int,
        override val channelCount: Int,
    ) : PcmFloatSource {
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean = false
        @Volatile var fillValue: Float = PRE_VALUE
        var closed = false
            private set

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            target.fill(fillValue, 0, requestedFrames * channelCount)
            return requestedFrames
        }

        override fun close() { closed = true }
    }

    @Test
    fun resetResamplerForSeek_clearsNativeFirAndOverflow_noStaleContent() {
        assumeTrue(
            "native transport library (shared by the resampler) unavailable on this ABI",
            FlacNativeBridge.isAvailable(),
        )

        val upstream = SwitchableFillSource(sampleRateHz = INPUT_RATE_HZ, channelCount = CHANNELS)
        val subject = HotSwappableResamplerSource(
            inner = upstream,
            inputRateHz = INPUT_RATE_HZ,
            outputRateHz = OUTPUT_RATE_HZ,
            // resamplerFactory omitted -> defaults to the REAL NativeResamplingPcmSource (real JNI).
        )
        assertTrue("resampler must be ACTIVE (rates differ) for this test to mean anything",
            subject.isResamplerActive)

        try {
            val buf = FloatArray(READ_FRAMES * CHANNELS)

            // Prime: several small reads against an upsampling ratio (44.1k -> 48k) —
            // native process() calls at HotSwappableResamplerSource's INPUT_CHUNK_FRAMES
            // granularity routinely overproduce vs. a 32-frame request, so this reliably
            // fills the Kotlin overflow buffer AND the native FIR history with PRE_VALUE
            // -derived samples.
            repeat(PRIME_READS) {
                val n = subject.readInterleaved(buf, READ_FRAMES)
                assertTrue("priming read must produce output", n > 0)
            }

            // Simulate a seek landing on new content: the upstream source instantaneously
            // starts serving different content (mirrors a production seek re-pointing the
            // FLAC decoder), and the explicit Gate B-R reset is invoked.
            upstream.fillValue = POST_VALUE
            subject.resetResamplerForSeek()

            // Drain thoroughly — several reads, checking every sample. If reset failed to
            // clear the overflow buffer, the FIRST samples of the first post-reset read
            // would still be PRE_VALUE (stale, pre-seek, resampled output already queued
            // before the reset).
            var sawAnyPreValue = false
            var sawPostValue = false
            repeat(PRIME_READS * 2) {
                val n = subject.readInterleaved(buf, READ_FRAMES)
                if (n <= 0) return@repeat
                for (i in 0 until n * CHANNELS) {
                    val v = buf[i]
                    // PRE_VALUE is -1.0; treat anything within 0.05 of it as "still stale".
                    if (kotlin.math.abs(v - PRE_VALUE) < 0.05f) sawAnyPreValue = true
                    if (kotlin.math.abs(v - POST_VALUE) < 0.05f) sawPostValue = true
                }
            }

            assertTrue(
                "no sample after resetResamplerForSeek() may carry PRE_VALUE ($PRE_VALUE) — " +
                    "that would mean stale pre-seek resampled audio (native FIR history or " +
                    "the Kotlin overflow buffer) survived the reset [Gate B-R / P11]",
                !sawAnyPreValue,
            )
            assertTrue(
                "post-reset reads must eventually converge on POST_VALUE ($POST_VALUE) — " +
                    "confirms the resampler is actually processing the new content, not " +
                    "stalled or still bypassing",
                sawPostValue,
            )
        } finally {
            subject.close()
        }
    }

    /**
     * Control/regression-characterization test: the SAME priming sequence, WITHOUT
     * calling [HotSwappableResamplerSource.resetResamplerForSeek]. This demonstrates the
     * hazard the fix closes is real against the actual native mechanism — not a fake
     * standing in for it — by showing stale PRE_VALUE content IS served when the reset
     * is skipped. If this test ever fails to observe staleness, the priming shape (not
     * the fix) has drifted and needs revisiting.
     */
    @Test
    fun withoutReset_staleContentServed_demonstratesHazard() {
        assumeTrue(
            "native transport library (shared by the resampler) unavailable on this ABI",
            FlacNativeBridge.isAvailable(),
        )

        val upstream = SwitchableFillSource(sampleRateHz = INPUT_RATE_HZ, channelCount = CHANNELS)
        val subject = HotSwappableResamplerSource(
            inner = upstream,
            inputRateHz = INPUT_RATE_HZ,
            outputRateHz = OUTPUT_RATE_HZ,
        )

        try {
            val buf = FloatArray(READ_FRAMES * CHANNELS)

            repeat(PRIME_READS) {
                val n = subject.readInterleaved(buf, READ_FRAMES)
                assertTrue("priming read must produce output", n > 0)
            }

            // Switch content WITHOUT resetting — the hazard Gate B-R closes.
            upstream.fillValue = POST_VALUE

            val n = subject.readInterleaved(buf, READ_FRAMES)
            assertTrue("read after content switch must produce output", n > 0)

            var sawPreValue = false
            for (i in 0 until n * CHANNELS) {
                if (kotlin.math.abs(buf[i] - PRE_VALUE) < 0.05f) sawPreValue = true
            }

            assertTrue(
                "without resetResamplerForSeek(), the very next read must still be serving " +
                    "stale PRE_VALUE content from the native overflow buffer — this proves " +
                    "the hazard resetResamplerForSeek() fixes is real, not hypothetical. If " +
                    "this assertion fails, the priming shape no longer reliably fills " +
                    "overflow and this control test needs re-tuning (READ_FRAMES/PRIME_READS)",
                sawPreValue,
            )
        } finally {
            subject.close()
        }
    }
}
