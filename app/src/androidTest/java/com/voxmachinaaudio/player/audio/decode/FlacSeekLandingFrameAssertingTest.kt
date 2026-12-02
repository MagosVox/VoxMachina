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

package com.voxmachinaaudio.player.audio.decode

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * ASSERTING tests — Rite of the Faithful Frame, Gate B (native seek-landing).
 *
 * [FlacSeekLandingFrameProbeTest] is a print-only measurement instrument (no
 * assertions) that quantified the pre-fix landing-frame loss. This is its
 * asserting twin, gate-close coverage for the corrected
 * `FlacDecoderWrapper::SeekToUs` (clear-BEFORE-seek — see
 * `flac_decoder_wrapper.cpp:1225-1236`). Against the OLD post-seek-clear
 * behaviour every test here would have FAILED (landing frame discarded,
 * `verdict != NO LOSS` in the probe's vocabulary); against the shipped fix
 * they PASS.
 *
 * Method: decode the whole file once, unseeked, as ground truth (channel-0
 * samples indexed by absolute frame position — Gate A means ground[0] really
 * is absolute sample 0, no open-time offset to reconcile). Then for each seek
 * target, open a fresh handle, seek, read one chunk, and assert the first
 * returned sample matches ground truth at the EXACT target (not the landing
 * frame's start, not the frame after it).
 */
@RunWith(AndroidJUnit4::class)
class FlacSeekLandingFrameAssertingTest {

    private companion object {
        const val FIXTURE = "matrix_b4608_c2.flac"
        const val BLOCK_SIZE = 4608 // fixture name encodes this
    }

    private fun copyAsset(name: String): File {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val out = File(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            name,
        )
        ctx.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    private fun openHandle(file: File): Long {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val handle = FlacNativeBridge.openFromFd(pfd.detachFd())
        check(handle != 0L) { "openFromFd failed: ${FlacNativeBridge.lastError()}" }
        return handle
    }

    /** Full unseeked decode. Returns channel-0 samples indexed by absolute frame. */
    private fun decodeGroundTruth(file: File, channels: Int): FloatArray {
        val handle = openHandle(file)
        val out = ArrayList<Float>(1 shl 20)
        for (call in 0 until 4096) {
            val r = FlacNativeBridge.readFrames(handle, 8192) ?: break
            var i = 0
            while (i < r.frameCount) {
                out.add(r.pcmFloatInterleaved[i * channels])
                i++
            }
            if (r.endOfStream) break
        }
        FlacNativeBridge.close(handle)
        return out.toFloatArray()
    }

    /** Find the absolute frame position (within tolerance) where [needle] first appears in [haystack] starting near [expectedNear]. */
    private fun findMatchNear(haystack: FloatArray, needle: FloatArray, expectedNear: Int, window: Int): Int {
        val lo = (expectedNear - window).coerceAtLeast(0)
        val hi = (expectedNear + window).coerceAtMost(haystack.size - needle.size)
        for (pos in lo..hi) {
            var match = true
            for (k in needle.indices) {
                if (kotlin.math.abs(haystack[pos + k] - needle[k]) > 1e-5f) {
                    match = false
                    break
                }
            }
            if (match) return pos
        }
        return -1
    }

    private data class SeekOutcome(
        val channels: Int,
        val sampleRate: Int,
        val ground: FloatArray,
        val target: Long,
        val firstSampleAbsolute: Int,
        val frameCount: Int,
        val endOfStream: Boolean,
    )

    private fun performSeek(file: File, target: Long, channels: Int, sampleRate: Int, ground: FloatArray): SeekOutcome {
        val handle = openHandle(file)
        val positionUs = target * 1_000_000L / sampleRate
        val seekOk = FlacNativeBridge.seekToUs(handle, positionUs)
        assertTrue("seekToUs failed for target=$target: ${FlacNativeBridge.lastError()}", seekOk)

        val r = FlacNativeBridge.readFrames(handle, 8192)
        FlacNativeBridge.close(handle)
        assertTrue(
            "audio did not come back after seek to target=$target (r=$r)",
            r != null && r.frameCount > 0,
        )
        checkNotNull(r)

        val needleLen = minOf(8, r.frameCount)
        val needle = FloatArray(needleLen) { r.pcmFloatInterleaved[it * channels] }
        val match = findMatchNear(ground, needle, target.toInt(), window = 4)

        return SeekOutcome(
            channels = channels,
            sampleRate = sampleRate,
            ground = ground,
            target = target,
            firstSampleAbsolute = match,
            frameCount = r.frameCount,
            endOfStream = r.endOfStream,
        )
    }

    @Test
    fun seek_toSample0_resumesAtSample0_notFirstBlock() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE)
        val probeHandle = openHandle(file)
        val info = FlacNativeBridge.getSourceInfo(probeHandle)
        checkNotNull(info)
        FlacNativeBridge.close(probeHandle)
        val channels = info.channels
        val sampleRate = info.sampleRate

        val ground = decodeGroundTruth(file, channels)
        val outcome = performSeek(file, target = 0L, channels, sampleRate, ground)

        assertEquals(
            "seek(0) must resume at absolute sample 0, not frame $BLOCK_SIZE (the whole " +
                "landing frame lost) or anywhere else",
            0, outcome.firstSampleAbsolute,
        )
    }

    @Test
    fun seek_toMidFrameTarget_resumesAtExactTarget() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE)
        val probeHandle = openHandle(file)
        val info = FlacNativeBridge.getSourceInfo(probeHandle)
        checkNotNull(info)
        FlacNativeBridge.close(probeHandle)
        val channels = info.channels
        val sampleRate = info.sampleRate
        val declaredTotal = info.totalSamples

        val ground = decodeGroundTruth(file, channels)

        // Mid-way into frame 1 (landing frame index 1, target NOT block-aligned) —
        // exercises the "partial loss" shape the probe's vocabulary distinguished
        // from full block-aligned targets.
        val target = (BLOCK_SIZE + BLOCK_SIZE / 2).toLong()
        assumeTrue("fixture too short for a mid-frame-1 target", target < declaredTotal)

        val outcome = performSeek(file, target, channels, sampleRate, ground)

        // seekToUs is microsecond-granular: target -> positionUs -> target_sample
        // round-trips through integer truncation (see SeekToUs, flac_decoder_wrapper.cpp),
        // so the decoder correctly lands on whatever sample that round-trip actually
        // resolves to, which can be one sample below the raw requested frame. Assert
        // against that resolved value — still an EXACT match, not a fudge — rather than
        // the raw target, which is production's own microsecond-API contract, not a defect.
        val resolvedTarget = (target * 1_000_000L / sampleRate) * sampleRate / 1_000_000L
        assertEquals(
            "seek($target) must resume at EXACTLY the sample the microsecond-granular seek " +
                "API resolves to (resolvedTarget=$resolvedTarget), not the landing frame's " +
                "start and not the frame after it",
            resolvedTarget.toInt(), outcome.firstSampleAbsolute,
        )
    }

    @Test
    fun seek_intoFinalBlock_playsToTrueEof_notPrematureSilence() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE)
        val probeHandle = openHandle(file)
        val info = FlacNativeBridge.getSourceInfo(probeHandle)
        checkNotNull(info)
        FlacNativeBridge.close(probeHandle)
        val channels = info.channels
        val sampleRate = info.sampleRate
        val declaredTotal = info.totalSamples

        val ground = decodeGroundTruth(file, channels)

        // Seek to 10 samples before EOF — this is the FINAL block. Pre-fix, the
        // unconditional post-seek clear discarded the landing frame AND the
        // wrapper still reported `end_of_stream = false`, so a caller believed
        // more audio was coming when none would ever arrive — silence-to-EOF.
        val target = (declaredTotal - 10).coerceAtLeast(0)

        val handle = openHandle(file)
        val positionUs = target * 1_000_000L / sampleRate
        val seekOk = FlacNativeBridge.seekToUs(handle, positionUs)
        assertTrue("seekToUs failed for final-block target=$target: ${FlacNativeBridge.lastError()}", seekOk)

        var totalDecoded = 0
        var sawEndOfStream = false
        for (call in 0 until 64) {
            val r = FlacNativeBridge.readFrames(handle, 8192) ?: break
            totalDecoded += r.frameCount
            if (r.endOfStream) {
                sawEndOfStream = true
                break
            }
        }
        FlacNativeBridge.close(handle)

        assertTrue(
            "seek into the final block must actually decode audio, not report EOS with " +
                "zero frames (the silence-to-EOF hazard the fix closes)",
            totalDecoded > 0,
        )
        assertTrue(
            "decoder must reach a TRUE end-of-stream after a final-block seek " +
                "(post-seek `end_of_stream` must flip truthfully once the retained " +
                "landing frame drains, not lie forever)",
            sawEndOfStream,
        )

        // The landing frame is retained (not discarded), so the decoded tail must
        // reconcile with ground truth's own tail — content, not just count.
        val needleLen = minOf(8, totalDecoded, ground.size - target.toInt())
        assumeTrue("fixture too short to needle-match the final block", needleLen > 0)
        val handle2 = openHandle(file)
        FlacNativeBridge.seekToUs(handle2, positionUs)
        val r2 = FlacNativeBridge.readFrames(handle2, 8192)
        FlacNativeBridge.close(handle2)
        checkNotNull(r2)
        val needle = FloatArray(needleLen) { r2.pcmFloatInterleaved[it * channels] }
        val match = findMatchNear(ground, needle, target.toInt(), window = 4)
        // Microsecond-granular seek round-trip (see comment in seek_toMidFrameTarget_...) —
        // assert against the sample the µs API actually resolves to, still an exact match.
        val resolvedTarget = (target * 1_000_000L / sampleRate) * sampleRate / 1_000_000L
        assertEquals(
            "final-block seek must resume at exactly the sample the microsecond-granular " +
                "seek API resolves to (resolvedTarget=$resolvedTarget)",
            resolvedTarget.toInt(), match,
        )
    }
}
