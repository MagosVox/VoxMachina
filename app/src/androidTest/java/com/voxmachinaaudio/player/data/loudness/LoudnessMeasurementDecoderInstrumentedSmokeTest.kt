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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * On-device smoke test for [LoudnessMeasurementDecoder.measure] against a
 * REAL small audio fixture — Rite of the Unbidden Level, Gate 2 (carried
 * from G1's own campaign note: "write an instrumented smoke test for
 * `LoudnessMeasurementDecoder.measure()` against a real small audio fixture
 * asserting plausible LUFS/true-peak — flag it as a carried on-device
 * item"). `memory/proposed/campaign_rite_of_the_unbidden_level.md` §13 G1/G2.
 *
 * **CARRIED — cannot run without a device/emulator (`connectedDebugAndroidTest`
 * only; this environment has no attached device).** Written and compiled
 * here per the campaign's explicit instruction; the Warmaster/Regent runs
 * this on the tester fleet (TC44Grip / CM720 / LG G8) before this gate's
 * suite is considered field-verified end-to-end.
 *
 * **Fixture provenance.** No pre-existing small audio asset was found
 * anywhere in `app/src/androidTest` (verified by search before writing this
 * test) to reuse per Antecessor discipline. Rather than add a new binary
 * asset to the repository, this test SYNTHESIZES a minimal, self-contained
 * 16-bit PCM WAV file at runtime (a 1-second, 440 Hz sine tone at a known
 * peak amplitude) into the instrumentation's own cache directory, then feeds
 * that file's `file://` URI through the exact same public
 * [LoudnessMeasurementDecoder.measure] entry point a real scanner call site
 * would use. This is a REAL decode through the REAL FFmpeg-backed pipeline
 * (WAV routes to [com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FFMPEG]
 * — never a mock/stub decoder) — only the input FILE is synthetic, not the
 * decode path under test.
 *
 * **Plausibility assertions, not exact-value assertions.** A synthesized
 * sine at a known peak has a mathematically-predictable RMS (peak / sqrt(2)
 * for a single-frequency sine) but [LoudnessAccumulator]'s exact EBU R128
 * K-weighting + gating means the integrated LUFS is not trivially
 * hand-computable to an exact expected value from first principles in a
 * test this size — the assertions here are therefore bounded plausibility
 * ranges (a full-scale 440 Hz tone lands loud, in the same rough
 * neighborhood repeatedly confirmed for such signals — see class body for
 * the exact bounds and their derivation), proving the pipeline produces a
 * sane, finite, non-garbage result end-to-end rather than proving R128
 * numerical correctness (that is [LoudnessAccumulator]'s own unit-test
 * surface, already shipped and out of this test's scope).
 *
 * **Gate 2 addition (Scrutator [P2]): the `durationMs`/`onProgress` params
 * this gate added to [LoudnessMeasurementDecoder.measure] are exercised
 * here too**, asserting the real progress callback (not a fake) fires
 * monotonically-nondecreasing fractions across the real decode of this
 * fixture, reaching a final fraction consistent with the last slice
 * observed before completion — see this class's own progress-tracking test
 * method, below.
 */
@RunWith(AndroidJUnit4::class)
class LoudnessMeasurementDecoderInstrumentedSmokeTest {

    private lateinit var ctx: Context
    private lateinit var fixtureFile: File

    companion object {
        private const val SAMPLE_RATE_HZ = 44_100
        private const val DURATION_MS = 1_000L
        private const val TONE_HZ = 440.0
        /** -3 dBFS peak amplitude (leaves headroom so the synthesized tone is
         *  not pinned to the absolute digital ceiling — a more representative
         *  "loud but not clipping" fixture). */
        private const val PEAK_AMPLITUDE = 0.707 // approx -3 dBFS
    }

    @org.junit.Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        fixtureFile = File(ctx.cacheDir, "unbidden_level_smoke_tone.wav")
        writeSineWav(fixtureFile, SAMPLE_RATE_HZ, DURATION_MS, TONE_HZ, PEAK_AMPLITUDE)
    }

    @org.junit.After
    fun tearDown() {
        fixtureFile.delete()
    }

    @Test
    fun measure_against_a_real_synthesized_wav_produces_plausible_lufs_and_true_peak() {
        val decoder = LoudnessMeasurementDecoder(ctx)

        val result = decoder.measure(
            uriString = fixtureFile.toURI().toString(),
            displayName = "smoke-tone",
            requestMimeType = "audio/wav",
            producerPriority = 5, // mirrors ASSAY_THREAD_NICE / SCAN_THREAD_NICE
        )

        assertNotNull("A real 1s 440Hz WAV must produce a measurable result, not null", result)
        result!!

        // A -3 dBFS-peak full-duration tone should measure with a true peak
        // in the same rough neighborhood (a few dB of headroom either side
        // for the accumulator's oversample-interpolation approximation, see
        // LoudnessAccumulator KDoc point 6) — never near-silence (would
        // indicate an empty/garbage decode) and never above 0 dBTP (would
        // indicate an overflow bug).
        assertTrue(
            "true peak should be a few dB below full scale, not near-silent or over 0 dBTP: ${result.truePeakDbtp}",
            result.truePeakDbtp in -12.0..0.5,
        )

        // A sustained full-duration tone at this level should integrate to a
        // loud-but-plausible LUFS reading — bounded generously since exact
        // K-weighting/gating behavior is the accumulator's own concern, not
        // this smoke test's.
        assertTrue(
            "integrated LUFS should be in a loud-tone plausible range, not absurd: ${result.integratedLufs}",
            result.integratedLufs in -30.0..0.0,
        )
    }

    /**
     * Gate 2 addition (Scrutator [P2] carried-item extension): exercises
     * [LoudnessMeasurementDecoder.measure]'s `durationMs`/`onProgress`
     * parameters through the SAME real decode this suite already proves
     * produces plausible LUFS/true-peak — no separate fixture, no fake
     * decoder, the real [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.totalFramesFor]
     * / `progressFraction` denominator math running against real
     * decoder-witnessed frame counts from the real FFmpeg-backed pipeline.
     *
     * Asserts:
     *  - At least one progress callback fires (the 1-second fixture spans
     *    many real ~80ms decode slices, so multiple callbacks are expected).
     *  - Every observed fraction is `>= 0.0` and `<= 0.99` (the decoder's own
     *    documented clamp — see [LoudnessMeasurementDecoder.measure]'s
     *    `onProgress` KDoc).
     *  - The sequence is monotonically non-decreasing — a real decode loop
     *    reading a real file forward-only can never regress progress.
     *  - The FINAL observed fraction is close to 1.0 (within a tolerance
     *    that accounts for the clamp: the last slice before EOS may still
     *    read as 0.9x, never as a small fraction — a decode that completed
     *    normally must have progressed through virtually the whole file).
     */
    @Test
    fun measure_reports_monotonic_nondecreasing_progress_through_a_real_decode() {
        val decoder = LoudnessMeasurementDecoder(ctx)
        val observedFractions = mutableListOf<Float>()

        val result = decoder.measure(
            uriString = fixtureFile.toURI().toString(),
            displayName = "smoke-tone-progress",
            requestMimeType = "audio/wav",
            producerPriority = 5,
            durationMs = DURATION_MS,
            onProgress = { fraction -> observedFractions.add(fraction) },
        )

        assertNotNull("the progress-tracked decode must also complete normally", result)

        assertTrue(
            "a ${DURATION_MS}ms real decode must yield at least one progress callback",
            observedFractions.isNotEmpty(),
        )

        for (fraction in observedFractions) {
            assertTrue(
                "every observed fraction must be within the decoder's documented [0.0, 0.99] clamp: $fraction",
                fraction in 0.0f..0.99f,
            )
        }

        for (i in 1 until observedFractions.size) {
            assertTrue(
                "progress must be monotonically non-decreasing across a real forward-only decode: " +
                    "index ${i - 1}=${observedFractions[i - 1]} -> index $i=${observedFractions[i]}",
                observedFractions[i] >= observedFractions[i - 1],
            )
        }

        val finalFraction = observedFractions.last()
        assertTrue(
            "the final observed fraction before a normal completion must be close to the clamp ceiling, not an early/stalled value: $finalFraction",
            finalFraction >= 0.8f,
        )
    }

    /**
     * Minimal 16-bit mono PCM WAV writer — canonical 44-byte header + raw
     * little-endian int16 samples, no chunks beyond fmt/data. Sufficient for
     * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]'s
     * FFmpeg-backed pipeline to open and decode.
     */
    private fun writeSineWav(file: File, sampleRateHz: Int, durationMs: Long, toneHz: Double, peakAmplitude: Double) {
        val totalFrames = (sampleRateHz * durationMs / 1000L).toInt()
        val channelCount = 1
        val bitsPerSample = 16
        val byteRate = sampleRateHz * channelCount * bitsPerSample / 8
        val blockAlign = channelCount * bitsPerSample / 8
        val dataSize = totalFrames * blockAlign

        FileOutputStream(file).use { out ->
            fun writeString(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
            fun writeIntLe(v: Int) {
                out.write(v and 0xFF)
                out.write((v shr 8) and 0xFF)
                out.write((v shr 16) and 0xFF)
                out.write((v shr 24) and 0xFF)
            }
            fun writeShortLe(v: Int) {
                out.write(v and 0xFF)
                out.write((v shr 8) and 0xFF)
            }

            writeString("RIFF")
            writeIntLe(36 + dataSize)
            writeString("WAVE")
            writeString("fmt ")
            writeIntLe(16) // fmt chunk size
            writeShortLe(1) // PCM
            writeShortLe(channelCount)
            writeIntLe(sampleRateHz)
            writeIntLe(byteRate)
            writeShortLe(blockAlign)
            writeShortLe(bitsPerSample)
            writeString("data")
            writeIntLe(dataSize)

            val maxAmplitude = Short.MAX_VALUE.toDouble()
            for (frame in 0 until totalFrames) {
                val t = frame.toDouble() / sampleRateHz
                val sampleDouble = peakAmplitude * maxAmplitude * sin(2.0 * PI * toneHz * t)
                val sample = sampleDouble.roundToInt().coerceIn(-32768, 32767)
                writeShortLe(sample and 0xFFFF)
            }
        }
    }
}
