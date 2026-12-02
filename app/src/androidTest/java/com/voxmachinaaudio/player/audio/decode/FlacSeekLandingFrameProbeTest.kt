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
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * MEASUREMENT PROBE (Magos Inquisitor dispatch, 2026-07-29) — quantifies
 * whether [FlacDecoderWrapper::SeekToUs] (flac_decoder_wrapper.cpp ~line 1207)
 * drops the landing frame the same way OpenFromFd drops frame 0 at open.
 *
 * Method: decode the whole file once, unseeked, as ground truth (channel-0
 * samples indexed by absolute frame position). Then for a set of non-zero
 * seek targets, open a fresh handle, seek, read one chunk, and compare the
 * FIRST returned sample against ground truth at three candidate absolute
 * positions:
 *   - exact target (no loss — correct behaviour)
 *   - start of the landing frame (partial loss — only pre-target samples of
 *     the landing frame lost)
 *   - start of the frame AFTER the landing frame (full landing-frame loss —
 *     matches the open-time defect shape)
 * Also reports the reported presentation_time_us / delivered_frames against
 * where the audio actually starts, to show any timestamp/content divergence.
 *
 * This is a measurement instrument. Read the printed table.
 */
@RunWith(AndroidJUnit4::class)
class FlacSeekLandingFrameProbeTest {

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

    @Test
    fun seekLandingFrame_matrix4608() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val name = "matrix_b4608_c2.flac"
        val file = copyAsset(name)

        // Ground truth: full unseeked decode.
        val probeHandle = openHandle(file)
        val info = FlacNativeBridge.getSourceInfo(probeHandle)
        checkNotNull(info)
        FlacNativeBridge.close(probeHandle)
        val channels = info.channels
        val sampleRate = info.sampleRate
        val declaredTotal = info.totalSamples
        val blockSize = 4608 // fixture name encodes this

        val ground = decodeGroundTruth(file, channels)
        // The unseeked ground-truth decode is ITSELF subject to the confirmed
        // open-time first-frame loss (OpenFromFd's process_single guard). So
        // ground[0] is NOT absolute sample 0 -- it is absolute sample
        // (declaredTotal - groundDecoded), i.e. the open defect's own
        // shortfall. Compute and apply that offset explicitly rather than
        // assuming ground array index == absolute sample position.
        val groundAbsoluteOffset = (declaredTotal - ground.size).toInt()
        println(
            "GROUND $name declaredTotal=$declaredTotal groundDecoded=${ground.size} " +
                "groundAbsoluteOffset=$groundAbsoluteOffset (ground[0] == absolute sample $groundAbsoluteOffset) " +
                "rate=$sampleRate channels=$channels block=$blockSize",
        )

        // Seek targets: 0 (matches Diagnosticus's finding), mid-way into frame 1,
        // mid-way into a later frame, and near end.
        val numFrames = (declaredTotal + blockSize - 1) / blockSize
        val targets = linkedSetOf(
            0L,
            (blockSize / 2).toLong(),                          // mid-way into frame 0 (the landing frame at target=0 would be frame 0 itself; this forces landing frame 0 via non-zero target)
            (blockSize + blockSize / 2).toLong(),               // mid-way into frame 1
            if (numFrames >= 4) (3 * blockSize + 100).toLong() else (declaredTotal - 50).coerceAtLeast(0),
            (declaredTotal - 10).coerceAtLeast(0),              // near end
        ).filter { it in 0 until declaredTotal }

        println("=== SEEK LANDING-FRAME MATRIX ($name) ===")
        for (target in targets) {
            val handle = openHandle(file)
            val positionUs = target * 1_000_000L / sampleRate
            val seekOk = FlacNativeBridge.seekToUs(handle, positionUs)
            if (!seekOk) {
                println("target=$target seekToUs FAILED: ${FlacNativeBridge.lastError()}")
                FlacNativeBridge.close(handle)
                continue
            }
            val r = FlacNativeBridge.readFrames(handle, 8192)
            FlacNativeBridge.close(handle)
            if (r == null || r.frameCount <= 0) {
                println(
                    "target=$target seekOk=true readFrames returned NOTHING " +
                        "(frameCount=${r?.frameCount} eos=${r?.endOfStream}) -- AUDIO DID NOT COME BACK",
                )
                continue
            }

            val landingFrameIndex = (target / blockSize)
            val landingFrameStart = (landingFrameIndex * blockSize).toInt()
            val nextFrameStart = ((landingFrameIndex + 1) * blockSize).toInt()

            val needleLen = minOf(8, r.frameCount)
            val needle = FloatArray(needleLen) { r.pcmFloatInterleaved[it * channels] }

            // Convert absolute candidate positions into ground-array indices
            // by subtracting groundAbsoluteOffset (see note above).
            fun toGroundIndex(absolutePos: Int) = absolutePos - groundAbsoluteOffset

            val exactIdx = toGroundIndex(target.toInt())
            val landingIdx = toGroundIndex(landingFrameStart)
            val nextIdx = toGroundIndex(nextFrameStart)

            val exactMatch = if (exactIdx >= 0) findMatchNear(ground, needle, exactIdx, 4) else -1
            val landingMatch = if (landingIdx >= 0) findMatchNear(ground, needle, landingIdx, 4) else -1
            val nextMatch = if (nextIdx >= 0) findMatchNear(ground, needle, nextIdx, 4) else -1

            val verdict = when {
                exactMatch == exactIdx -> "NO LOSS (audio starts exactly at target)"
                landingMatch == landingIdx -> "PARTIAL LOSS (audio starts at landing-frame start, not target)"
                nextMatch == nextIdx -> "FULL LANDING-FRAME LOSS (audio starts at frame AFTER landing frame)"
                else -> "UNRECOGNIZED (exactMatch=$exactMatch/$exactIdx landingMatch=$landingMatch/$landingIdx nextMatch=$nextMatch/$nextIdx)"
            }

            val actualAbsoluteStart = when {
                exactMatch >= 0 -> exactMatch + groundAbsoluteOffset
                landingMatch >= 0 -> landingMatch + groundAbsoluteOffset
                nextMatch >= 0 -> nextMatch + groundAbsoluteOffset
                else -> -1
            }
            val droppedSamples = if (actualAbsoluteStart >= 0) actualAbsoluteStart - target.toInt() else -1

            println(
                "target=$target landingFrame=$landingFrameIndex[$landingFrameStart..$nextFrameStart) " +
                    "reportedDeliveredFrames(=target)=$target reportedPresUs=${r.presentationTimeUs} " +
                    "frameCount=${r.frameCount} actualAudioStartsAtAbsolute=$actualAbsoluteStart droppedSamples=$droppedSamples " +
                    "verdict=$verdict",
            )
        }
    }
}
