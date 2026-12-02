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

// Rate-domain seek conversion for the heretical pipeline.
// Segregated per charter.H1 — zero engine.* or audio.* imports.
// MIRROR: audio SeekFrameConversionTest.seekOutputToSource
package com.voxmachinaaudio.player.heretical.session

/**
 * Seek-frame domain conversion for the heretical pipeline.
 *
 * The heretical pipeline tracks seek positions in OUTPUT-domain frames (the AudioTrack
 * head is output-domain). When the Iron Furnace resampler is active (source rate ≠ output
 * rate), a seek offset expressed in output frames must be converted to source-domain frames
 * before being passed to [MediaExtractorPcmSource.seekTo] or [DsdToPcmSource.seekTo],
 * which both expect source-domain frames.
 *
 * ## Why segregated
 *
 * The canonical formula lives in `audio/SeekFrameConversionTest.kt` and
 * `engine/dsp/ApplyNowSeekMath.kt`. charter.H1 forbids `heretical/` from importing
 * `engine.*` or `audio.*`, so this object mirrors the formula exactly rather than
 * importing it. The `MIRROR` comment on [outputToSource] is the traceability anchor.
 *
 * ## seekBaseFrames invariant
 *
 * `seekBaseFrames` (the reported-position offset stored in [HereticalStreamingSession])
 * MUST remain in output-domain frames. Only the call passed to the source's `seekTo` is
 * converted. Do NOT pass the result of [outputToSource] to [HereticalStreamingSession]
 * as `seekBaseFrames`.
 */
internal object HereticalSeekMath {

    /**
     * Convert an output-domain frame offset to source-domain frames.
     *
     * MIRROR: audio SeekFrameConversionTest.seekOutputToSource
     *
     * When the source rate and output rate differ (resampler active), the output-domain
     * frame count is scaled by `sourceRateHz / outputRateHz` using Long arithmetic to
     * avoid precision loss. Integer division is intentional and matches the canonical
     * formula — frame positions are always whole frames.
     *
     * When rates are equal (no resampling), [outputFrames] is returned unchanged.
     *
     * @param outputFrames Seek position in output-domain frames (AudioTrack head domain).
     * @param sourceRateHz Decoded source sample rate in Hz (e.g. 44100 for a 44.1 kHz FLAC).
     * @param outputRateHz AudioTrack / Iron Furnace output sample rate in Hz (e.g. 48000).
     * @return Seek position in source-domain frames, safe to pass to `source.seekTo(...)`.
     */
    fun outputToSource(outputFrames: Long, sourceRateHz: Int, outputRateHz: Int): Long {
        // Guard: only convert when rates genuinely differ and outputRate is non-zero.
        // Zero outputRateHz would produce a divide-by-zero; equal rates need no conversion.
        return if (sourceRateHz != outputRateHz && outputRateHz > 0) {
            outputFrames * sourceRateHz.toLong() / outputRateHz.toLong()
        } else {
            outputFrames
        }
    }
}
