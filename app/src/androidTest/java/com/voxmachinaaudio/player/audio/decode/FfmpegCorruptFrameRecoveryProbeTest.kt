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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The FFmpeg half of the recovery premise — the half that actually decides the ruling.
 *
 * The Regent's ruling (2026-07-29): all three decode paths should RECOVER from corruption
 * rather than terminate. FLAC and WavPack-DSD already do; the FFmpeg wrapper does not —
 * [ffmpeg_decoder_wrapper.cpp] returns `false` on `send_packet` / `receive_frame` failure,
 * which becomes a null read and ends the track.
 *
 * Changing that to skip-and-continue is only safe if libavcodec genuinely RESUMES on the
 * next packet. If it fails identically forever, "skip and continue" is a hot loop that
 * never advances — strictly worse than the early stop it replaces. That is the premise
 * this measures, and it must be settled before a line of the change is written.
 *
 * [FlacCorruptFrameRecoveryProbeTest] already proved the model path recovers cleanly.
 * This asks the same question of libavcodec.
 *
 * ## Method
 *
 * Reuses the hand-built FLAC fixtures — clean and CRC-corrupted — but drives them through
 * [FfmpegNativeBridge] rather than [FlacNativeBridge]. Production routes FLAC to libFLAC
 * ([DecoderSelectionPolicy]), so this is not the shipping route for these bytes; it is a
 * deliberate probe of libavcodec's error behaviour using a fixture whose corruption is
 * exactly characterised.
 *
 * The current wrapper reports failure as a null read WITHOUT destroying decoder state, so
 * recovery is observable with **no production change**: read until null, then keep reading.
 * If frames come back, libavcodec recovered and the ruling is safe to implement.
 */
@RunWith(AndroidJUnit4::class)
class FfmpegCorruptFrameRecoveryProbeTest {

    private companion object {
        const val READ_FRAMES = 1024
        const val MAX_CALLS = 64
    }

    private fun copyAsset(name: String): File {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val out = File(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "ffprobe_$name",
        )
        ctx.assets.open(name).use { input -> out.outputStream().use { input.copyTo(it) } }
        return out
    }

    /**
     * Reads to the first null, then keeps reading past it. Returns the trace so the
     * distinction between "recovered" and "dead forever" is visible, not inferred.
     */
    private fun probe(name: String): String {
        val file = copyAsset(name)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val handle = FfmpegNativeBridge.openFromFd(pfd.detachFd())
        if (handle == 0L) return "OPEN FAILED: ${FfmpegNativeBridge.lastError()}"

        val trace = StringBuilder()
        var framesAfterFirstNull = 0
        var sawNull = false
        try {
            for (call in 0 until MAX_CALLS) {
                val result = FfmpegNativeBridge.readFrames(handle, READ_FRAMES)
                if (result == null) {
                    if (!sawNull) trace.append("[$call:NULL '${FfmpegNativeBridge.lastError()}'] ")
                    sawNull = true
                    continue  // keep going — THIS is the recovery question
                }
                if (sawNull) framesAfterFirstNull += result.frameCount
                trace.append("[$call:${result.frameCount}${if (result.endOfStream) ",EOS" else ""}] ")
                if (result.endOfStream) break
            }
        } finally {
            FfmpegNativeBridge.close(handle)
        }
        trace.append(" | framesAfterFirstNull=$framesAfterFirstNull sawNull=$sawNull")
        return trace.toString()
    }

    @Test
    fun libavcodec_behaviourOnCorruptFrame_isCharacterised() {
        val available = FfmpegNativeBridge.isAvailable()
        println("FFMPEG PROBE: isAvailable=$available lastError='${FfmpegNativeBridge.lastError()}'")
        assertTrue(
            "FFmpeg native decoder did not load — ABI packaging, not a decode result. " +
                "lastError='${FfmpegNativeBridge.lastError()}'",
            available,
        )

        println("FFMPEG PROBE clean   -> ${probe("flac_clean.flac")}")
        println("FFMPEG PROBE corrupt -> ${probe("flac_corrupt.flac")}")

        // Cross-decoder control on an UNMODIFIED libFLAC upstream reference file.
        // Its STREAMINFO declares 5880 samples (4608 + 1272, two frames). libFLAC's
        // wrapper returns 1272 — the second frame only. If libavcodec returns 5880 from
        // the identical bytes, the shortfall is ours, not the file's.
        println("FFMPEG PROBE real    -> ${probe("real_reference.flac")}")
    }
}
