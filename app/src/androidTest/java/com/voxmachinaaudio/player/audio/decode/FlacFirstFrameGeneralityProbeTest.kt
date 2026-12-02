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
 * MEASUREMENT PROBE (Magos Diagnosticus dispatch, 2026-07-29) — validates and
 * characterises the generality of the first-frame-loss anomaly [FlacCorruptFrameRecoveryProbeTest]
 * found: does it depend on blocksize, channel count, or the presence of
 * particular metadata blocks (SEEKTABLE / CUESHEET / VORBIS_COMMENT / APPLICATION
 * / PADDING)? Or is it universal?
 *
 * Two fixture families:
 *  - `matrix_b*_c*.flac` — hand-built (VERBATIM subframes), varying blocksize
 *    (1152/2048/4096/4608) x channel count (mono/stereo). Generator:
 *    `scratchpad/make_flac_matrix.py`.
 *  - `meta_*.flac` — byte-identical audio (2 real, libFLAC-encoded — i.e.
 *    COMPRESSED, non-VERBATIM — frames: 4608 + 1272 samples, stereo) copied
 *    verbatim from the upstream libFLAC test corpus
 *    (`flac-to-flac-metadata-test-files/input-*.flac`), varying only which
 *    metadata blocks precede the audio. Confirmed identical audio payload by
 *    structural container walk (`scratchpad/parse_flac.py`): every variant's
 *    first frame sync lands at a different byte offset (metadata length
 *    differs) but the two-frame layout and STREAMINFO bit-pattern are
 *    byte-identical across all six.
 *
 * This does not assert pass/fail per case — it is a measurement instrument.
 * Read the printed table; do not infer from exit code alone.
 */
@RunWith(AndroidJUnit4::class)
class FlacFirstFrameGeneralityProbeTest {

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

    private data class Result(
        val name: String,
        val declaredTotal: Long,
        val declaredBlock: Int,
        val declaredChannels: Int,
        val decodedTotal: Int,
        val firstChunkFrames: Int,
    )

    private fun probe(name: String): Result {
        val file = copyAsset(name)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val handle = FlacNativeBridge.openFromFd(pfd.detachFd())
        check(handle != 0L) { "openFromFd failed for $name: ${FlacNativeBridge.lastError()}" }

        val info = FlacNativeBridge.getSourceInfo(handle)
        var total = 0
        var firstChunk = -1
        val trace = StringBuilder()
        for (call in 0 until 64) {
            val r = FlacNativeBridge.readFrames(handle, 8192) ?: break
            if (firstChunk < 0) firstChunk = r.frameCount
            total += r.frameCount
            trace.append("[${r.frameCount}${if (r.endOfStream) ",EOS" else ""}]")
            if (r.endOfStream) break
        }
        FlacNativeBridge.close(handle)

        println(
            "MATRIX $name -> declaredTotal=${info?.totalSamples} declaredBlockMax=? " +
                "channels=${info?.channels} decodedTotal=$total trace=$trace",
        )
        return Result(
            name = name,
            declaredTotal = info?.totalSamples ?: -1L,
            declaredBlock = -1,
            declaredChannels = info?.channels ?: -1,
            decodedTotal = total,
            firstChunkFrames = firstChunk,
        )
    }

    @Test
    fun generalityMatrix_blocksizeAndChannelCount() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val fixtures = listOf(
            "matrix_b1152_c1.flac", "matrix_b1152_c2.flac",
            "matrix_b2048_c1.flac", "matrix_b2048_c2.flac",
            "matrix_b4096_c1.flac", "matrix_b4096_c2.flac",
            "matrix_b4608_c1.flac", "matrix_b4608_c2.flac",
        )
        val results = fixtures.map { probe(it) }

        println("=== BLOCKSIZE x CHANNEL MATRIX ===")
        for (r in results) {
            val shortfall = r.declaredTotal - r.decodedTotal
            println(
                "${r.name}: declared=${r.declaredTotal} decoded=${r.decodedTotal} " +
                    "shortfall=$shortfall channels=${r.declaredChannels}",
            )
        }
    }

    @Test
    fun generalityMatrix_realCompressedAudioAcrossMetadataConfigs() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        // All six share byte-identical audio (2 frames: 4608 + 1272 samples,
        // stereo, real libFLAC-COMPRESSED subframes) per parse_flac.py container walk.
        // Only the metadata block composition preceding the audio differs.
        val fixtures = listOf(
            "meta_SCPAP.flac",   // SEEKTABLE + CUESHEET + PADDING + APPLICATION + PADDING
            "meta_SCVA.flac",    // SEEKTABLE + CUESHEET + VORBIS_COMMENT + APPLICATION
            "meta_SCVAUP.flac",  // SEEKTABLE + CUESHEET + VORBIS_COMMENT + APPLICATION + unknown(126) + PADDING
            "meta_SCVPAP.flac",  // SEEKTABLE + CUESHEET + VORBIS_COMMENT + PADDING + APPLICATION + PADDING
            "meta_SVAUP.flac",   // SEEKTABLE + VORBIS_COMMENT + APPLICATION + unknown(126) + PADDING, NO CUESHEET
            "meta_VA.flac",      // VORBIS_COMMENT + APPLICATION only — NO SEEKTABLE, NO CUESHEET, NO PADDING
        )
        val results = fixtures.map { probe(it) }

        println("=== METADATA-CONFIG MATRIX (same audio: 4608 + 1272 = 5880 samples) ===")
        for (r in results) {
            val shortfall = r.declaredTotal - r.decodedTotal
            println(
                "${r.name}: declared=${r.declaredTotal} decoded=${r.decodedTotal} " +
                    "shortfall=$shortfall firstChunk=${r.firstChunkFrames}",
            )
        }
    }
}
