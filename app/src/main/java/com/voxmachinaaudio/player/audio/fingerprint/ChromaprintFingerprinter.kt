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

package com.voxmachinaaudio.player.audio.fingerprint

import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import kotlin.math.roundToInt

/**
 * [FingerprintDecodeTap] implementation backed by the vendored Chromaprint
 * native library.
 *
 * **One instance per fingerprint attempt — not reused across files** (mirrors
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder]'s
 * own per-attempt lifecycle contract). Construct fresh, pass to
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.measure]'s
 * `fingerprintTap` parameter, then read [fingerprint] once the decode call
 * returns.
 *
 * **Does not resample or downmix — interpretive fork, see
 * `chromaprint_native_bridge.cpp`'s class KDoc for the full rationale.**
 * [onStart] passes the decode-native sample rate / channel count straight
 * through to `chromaprint_start`; [onSlice] converts each slice's
 * interleaved float32 PCM to int16 (clamped to `[-32768, 32767]`, matching
 * Chromaprint's own documented "16-bit signed integers" input contract) and
 * feeds it as-is. Chromaprint's own `AudioProcessor`
 * (`audio_processor.cpp`, vendored) owns the downmix-to-mono and
 * resample-to-11025Hz internally — building a second one here would
 * duplicate logic the vendored library already owns, tests, and correctly
 * performs (a worse fidelity bet than reusing the one upstream ships).
 * **One exception:** Chromaprint's public API only accepts 1 or 2 channels
 * (`chromaprint_start`'s own documented contract) — a source with more than
 * 2 channels (5.1/multichannel) is downmixed to stereo by simple pairwise
 * averaging BEFORE feeding, since passing a channel count Chromaprint
 * doesn't support would silently corrupt (not merely degrade) the
 * fingerprint. Mono and stereo sources pass through unchanged.
 *
 * **~120s cap.** [onSlice] stops feeding once
 * [capFrames] native-rate frames have been fed — chosen because AcoustID's
 * own fingerprinting convention is a bounded prefix of a track (not the
 * whole file), and this is a real per-track thermal/battery cost this class
 * exists to bound (the same reasoning, extended from "gate the whole
 * feature" to "bound the per-track cost of the feature once admitted").
 * Frames past the cap are silently dropped from the tap (not fed to
 * Chromaprint) — [FingerprintDecodeTap]'s read-only contract means this can
 * never affect the loudness measurement, which keeps consuming every frame
 * of the full file exactly as before.
 */
internal class ChromaprintFingerprinter : FingerprintDecodeTap {

    companion object {
        private const val TAG = "ChromaprintFingerprinter"

        /** AcoustID/Chromaprint's own conventional fingerprint window —
         *  the "~120s cap" figure, in seconds. */
        private const val CAP_SECONDS = 120

        /** Chromaprint's own `chromaprint_start` contract: 1 or 2 channels
         *  only (`chromaprint.h`'s documented "num_channels ... (1 or 2)"). */
        private const val MAX_NATIVE_CHANNELS = 2

        /**
         * Pure cap-arithmetic core, extracted so the ~120s trimming logic is
         * directly unit-testable without a loadable native library (mirrors
         * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]'s
         * own "pure decision core, thin shell" split). Returns how many of
         * [requestedFrames] may still be fed given [framesFedSoFar] already
         * consumed against a [capFrames] ceiling — `0` once the cap is
         * reached, never negative, never more than [requestedFrames] itself.
         */
        internal fun computeFramesToFeed(requestedFrames: Int, framesFedSoFar: Long, capFrames: Long): Int {
            if (requestedFrames <= 0) return 0
            val remaining = capFrames - framesFedSoFar
            if (remaining <= 0) return 0
            return minOf(requestedFrames.toLong(), remaining).toInt()
        }
    }

    private var handle: Long = 0L
    private var capFrames: Long = Long.MAX_VALUE
    private var framesFed: Long = 0L
    private var sourceChannelCount: Int = 1
    private var nativeChannelCount: Int = 1
    private var started: Boolean = false

    /** The finished fingerprint (AcoustID's compact base64 form), or `null`
     *  if [onEnd] has not yet run, `onStart`/`chromaprint_finish` failed, or
     *  the stream carried too little signal for Chromaprint to produce one.
     *  Valid to read only AFTER the decode call this tap was passed to has
     *  returned (i.e. after [onEnd] fired). */
    var fingerprint: String? = null
        private set

    override fun onStart(sampleRateHz: Int, channelCount: Int) {
        sourceChannelCount = maxOf(1, channelCount)
        nativeChannelCount = minOf(sourceChannelCount, MAX_NATIVE_CHANNELS)
        capFrames = CAP_SECONDS.toLong() * sampleRateHz

        handle = ChromaprintNativeBridge.create()
        if (handle == 0L) {
            android.util.Log.e(TAG, "ChromaprintNativeBridge.create() failed — fingerprint tap inert for this attempt")
            return
        }
        started = ChromaprintNativeBridge.start(handle, sampleRateHz, nativeChannelCount)
        if (!started) {
            android.util.Log.e(TAG, "ChromaprintNativeBridge.start($sampleRateHz, $nativeChannelCount) failed")
        }
    }

    override fun onSlice(interleaved: FloatArray, frameCount: Int) {
        if (!started || handle == 0L) return

        val framesToFeed = computeFramesToFeed(frameCount, framesFed, capFrames)
        if (framesToFeed <= 0) return

        val pcm16 = toInt16(interleaved, framesToFeed, sourceChannelCount, nativeChannelCount)
        if (!ChromaprintNativeBridge.feed(handle, pcm16, pcm16.size)) {
            android.util.Log.e(TAG, "ChromaprintNativeBridge.feed failed at frame $framesFed")
        }
        framesFed += framesToFeed
    }

    override fun onEnd() {
        if (handle == 0L) return
        try {
            if (started) {
                if (ChromaprintNativeBridge.finish(handle)) {
                    fingerprint = ChromaprintNativeBridge.getFingerprint(handle)
                } else {
                    android.util.Log.e(TAG, "ChromaprintNativeBridge.finish failed")
                }
            }
        } finally {
            ChromaprintNativeBridge.destroy(handle)
            handle = 0L
        }
    }

    /**
     * Converts [framesToFeed] interleaved float32 frames (each in `[-1.0,
     * 1.0]`, [sourceChannels] channels per frame) starting at index 0 of
     * [interleaved] into an interleaved int16 buffer of [targetChannels]
     * channels per frame — downmixing by simple pairwise-average to stereo
     * when [sourceChannels] exceeds Chromaprint's 2-channel ceiling (class
     * KDoc), or passing through unchanged for mono/stereo sources
     * ([sourceChannels] == [targetChannels]).
     */
    private fun toInt16(
        interleaved: FloatArray,
        framesToFeed: Int,
        sourceChannels: Int,
        targetChannels: Int,
    ): ShortArray {
        val out = ShortArray(framesToFeed * targetChannels)
        if (sourceChannels == targetChannels) {
            var outIdx = 0
            val total = framesToFeed * sourceChannels
            var i = 0
            while (i < total) {
                out[outIdx++] = clampToInt16(interleaved[i])
                i++
            }
            return out
        }

        // Multichannel -> stereo downmix: even source channels map L, odd
        // map R (pairwise average within each half — a simple, deterministic
        // reduction; this feeds a fingerprinting algorithm, not the audio
        // path itself, so no fidelity claim is made or implied about this
        // downmix beyond "stable enough to identify the recording").
        for (frame in 0 until framesToFeed) {
            val base = frame * sourceChannels
            var leftSum = 0f
            var leftCount = 0
            var rightSum = 0f
            var rightCount = 0
            for (ch in 0 until sourceChannels) {
                val sample = interleaved[base + ch]
                if (ch % 2 == 0) {
                    leftSum += sample
                    leftCount++
                } else {
                    rightSum += sample
                    rightCount++
                }
            }
            val left = if (leftCount > 0) leftSum / leftCount else 0f
            val right = if (rightCount > 0) rightSum / rightCount else left
            val outBase = frame * targetChannels
            out[outBase] = clampToInt16(left)
            if (targetChannels > 1) out[outBase + 1] = clampToInt16(right)
        }
        return out
    }

    private fun clampToInt16(sample: Float): Short {
        val scaled = (sample * 32767f).roundToInt()
        return scaled.coerceIn(-32768, 32767).toShort()
    }
}
