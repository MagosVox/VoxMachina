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

// MIRROR: copied from audio/decode/DecoderSelectionPolicy.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: package is heretical.decode. References heretical.decode.FlacNativeBridge.
//   DRIFTED from the engine version: the log tag differs and
//   isFlacMime is inlined. See the DRIFT row in Doctrine/heretical_mirror_register.md.
// No audio.* or engine.* imports anywhere.
package com.voxmachinaaudio.player.heretical.decode

import android.util.Log

/**
 * Policy for selecting a decoder given a probed MIME type — heretical decode path.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy] for the heretical decode path
 * (package `heretical.decode`, referencing the heretical [FlacNativeBridge]).
 *
 * Rule: prefer software FLAC for FLAC sources when the native library
 * is available; route all other formats to FFmpeg. If neither native
 * decoder is available for a given format, the source is rejected.
 *
 * No lifecycle. No state. Pure function of MIME type and native availability.
 */
object DecoderSelectionPolicy {

    private const val TAG = "H.DecoderSelectionPolicy"

    enum class DecoderChoice {
        SOFTWARE_FLAC,
        SOFTWARE_FFMPEG,
    }

    /**
     * Select a decoder for the given MIME type.
     *
     * @param mimeType The resolved MIME type from the decode resolver's 4-rung MIME ladder
     *   (forge-witnessed Song.mimeType → ContentResolver → extension table → MediaExtractor;
     *   MediaExtractor is only the last rung). E.g. "audio/flac".
     * @return The preferred decoder choice.
     */
    fun select(mimeType: String): DecoderChoice {
        val isFlacMime = mimeType == "audio/flac" || mimeType == "audio/x-flac"
        return when {
            isFlacMime && FlacNativeBridge.isAvailable() -> DecoderChoice.SOFTWARE_FLAC
            isFlacMime -> {
                Log.w(TAG, "Software FLAC decoder unavailable — falling back to FFmpeg " +
                    "(mimeType=$mimeType)")
                DecoderChoice.SOFTWARE_FFMPEG
            }
            else -> DecoderChoice.SOFTWARE_FFMPEG
        }
    }
}
