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

// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.session

import android.util.Log
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.heretical.source.SeekablePcmByteSource

/**
 * Adapter from [SeekablePcmByteSource] to [HereticalAudioSource] — the slot point for
 * the integer passthrough path in [HereticalAAudioStreamingSession] Arm 0.
 *
 * This adapter is the bridge between the integer decoder
 * ([com.voxmachinaaudio.player.heretical.decode.FlacIntegerPcmSource]) and the pacing
 * loop's `byteSource: HereticalAudioSource?` slot. The pacing loop calls
 * [read] + checks [isExhausted] — this adapter translates those calls to the
 * [SeekablePcmByteSource] frame-based API.
 *
 * ## Stereo-only guard
 *
 * The integer passthrough covers stereo FLAC only. Mono is structurally ineligible:
 * AAudio EXCLUSIVE delivers to an interleaved stereo HAL endpoint; the heretical pipeline
 * has no integer-domain mono-duplication primitive. The factory enforces stereo eligibility
 * upstream in [SinkSelector] and in the COMMIT-confirm; this adapter adds a redundant
 * defensive check at construction time so a misrouted mono source fails loudly rather than
 * silently delivering half the expected bytes.
 *
 * ## Read contract
 *
 * [read] is called from the pacing thread in Arm 0 of [HereticalAAudioStreamingSession].
 * It translates a `(buf, offsetInBytes, maxBytes)` byte-domain request to a
 * [SeekablePcmByteSource.readBytes] frame-domain call, then copies the result into
 * `buf` at `offsetInBytes`. The frame count is derived from `maxBytes / bytesPerFrame`
 * (integer truncation — no partial-frame reads).
 *
 * ## Close contract
 *
 * [close] calls [SeekablePcmByteSource.close] exactly once. It is called from the pacing
 * thread's `finally` block in [HereticalAAudioStreamingSession.start] when `readFloat=false`.
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal class HereticalIntegerByteSource(
    private val source: SeekablePcmByteSource,
) : HereticalAudioSource, DecodeEndWitness {

    init {
        // Stereo-only guard. Mono is ineligible; the factory must not wire a mono
        // source here. Fail loudly at construction time rather than silently misdelivering.
        require(source.channelCount == 2) {
            "HereticalIntegerByteSource: stereo-only in Phase 1 — " +
                "got channelCount=${source.channelCount}. " +
                "Mono sources must be routed to the float path."
        }
    }

    companion object {
        private const val TAG = "H.IntegerByteSource"
    }

    override val isExhausted: Boolean
        get() = source.isExhausted

    /** The wrapped decoder's own [DecodeEndWitness] answer; false for a decoder that is not one. */
    override val endedAtShapeChange: Boolean
        get() = (source as? DecodeEndWitness)?.endedAtShapeChange == true

    /**
     * Read integer PCM bytes from the underlying [SeekablePcmByteSource] into [buf].
     *
     * Translates the byte-domain request `(buf, offsetInBytes, maxBytes)` into a frame-domain
     * [SeekablePcmByteSource.readBytes] call. The frame count is `maxBytes / bytesPerFrame`
     * (integer truncation — fractional frames are not requested). The returned bytes are
     * copied directly into `buf` at `offsetInBytes`.
     *
     * @return Number of bytes written into [buf] at [offsetInBytes], or 0 / negative when
     *   no bytes are available (signals the Arm 0 pacing loop to stop).
     */
    override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
        val bpf = source.bytesPerFrame
        if (bpf <= 0 || maxBytes <= 0) return 0

        val requestedFrames = maxBytes / bpf
        if (requestedFrames <= 0) return 0

        // readBytes writes directly into a fresh internal buffer; we then copy into buf at offset.
        // This avoids requiring the caller to pass an offset-zero array, while keeping
        // SeekablePcmByteSource.readBytes contract simple (target array, frame count).
        val tempBuf = ByteArray(requestedFrames * bpf)
        val framesRead = source.readBytes(tempBuf, requestedFrames)
        if (framesRead <= 0) return framesRead

        val bytesRead = framesRead * bpf
        System.arraycopy(tempBuf, 0, buf, offsetInBytes, bytesRead)

        Log.v(TAG, "read: framesRead=$framesRead bytesRead=$bytesRead offsetInBytes=$offsetInBytes")
        return bytesRead
    }

    override fun close() {
        source.close()
    }
}
