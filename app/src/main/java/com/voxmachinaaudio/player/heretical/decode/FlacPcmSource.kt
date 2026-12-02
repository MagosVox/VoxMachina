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

// MIRROR: copied from audio/decode/FlacPcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA:
//   - package is heretical.decode
//   - implements heretical.source.SeekablePcmSource (not audio.source.SeekablePcmSource)
//   - uses heretical.decode.FlacNativeBridge (not audio.decode.FlacNativeBridge)
//   - ReplayGainTagParser is NOT imported (audio.diagnostics is forbidden); the heretical
//     path surfaces RG as plain Float primitives (NaN sentinel = absent) via the four
//     rgTrackGainDb / rgTrackPeakLinear / rgAlbumGainDb / rgAlbumPeakLinear properties
//     captured at open() time. The service boundary converts these to a scalar.
//   - No audio.* or engine.* imports anywhere.
// RG floats are surfaced as primitives at open() time.
package com.voxmachinaaudio.player.heretical.decode

import android.content.Context
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource
import java.util.concurrent.atomic.AtomicLong

/**
 * [SeekablePcmSource] backed by the native libFLAC software decoder — heretical decode path.
 *
 * Opens a FLAC file via file descriptor, decodes through [FlacNativeBridge],
 * and serves interleaved float32 PCM via [readInterleaved].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.FlacPcmSource] with:
 * - Package is `heretical.decode`
 * - Implements [com.voxmachinaaudio.player.heretical.source.SeekablePcmSource]
 * - Uses [FlacNativeBridge] from `heretical.decode`
 * - ReplayGain is surfaced as plain [Float] primitives ([Float.NaN] = tag absent) at [open] time.
 *   The service boundary (outside the seal) converts them to a scalar via
 *   `ReplayGainTagParser.fromNativeFloats` + `ReplayGainScalar.compute`. No `audio.*` types
 *   cross the heretical seal — only the four raw float values.
 *
 * Synchronous decode on the caller's thread. libFLAC is pure C,
 * single-threaded, and fast.
 *
 * No transport policy. No lifecycle management. No state machine.
 */
class FlacPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmSource {

    companion object {
        private const val TAG = "H.FlacPcmSource"
    }

    private val nativeHandle = AtomicLong(0L)
    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _sourceBitDepth: Int = 16
    private var _isExhausted: Boolean = false
    private var _totalSamples: Long = 0L
    private var framesDelivered: Long = 0L

    // Leftover buffer from native reads that exceeded the requested frame count
    private var pendingBuffer: FloatArray? = null
    private var pendingOffset: Int = 0
    private var pendingFrames: Int = 0

    override val sampleRateHz: Int get() = _sampleRateHz
    override val channelCount: Int get() = _channelCount
    override val sourceBitDepth: Int get() = _sourceBitDepth
    override val isExhausted: Boolean get() = _isExhausted

    val totalSamples: Long get() = _totalSamples

    /**
     * Codec name as reported by libFLAC (e.g. "flac"). Settled at [open] time.
     * Surfaced via [HereticalDecodeResolver] for the decoder label.
     */
    var codecName: String = "flac"
        private set

    // ── ReplayGain primitives ────────────────────────────────────────
    // Sourced from FlacNativeSourceInfo at open() time. [Float.NaN] = tag absent or malformed.
    // The service boundary (PlaybackService) calls ReplayGainTagParser.fromNativeFloats +
    // ReplayGainScalar.compute on these; no audio.* types cross the heretical seal here.
    /** Track gain in dB. [Float.NaN] if tag absent or malformed. Settled at [open]. */
    var rgTrackGainDb: Float = Float.NaN
        private set
    /** Track peak (linear). [Float.NaN] if tag absent or malformed. Settled at [open]. */
    var rgTrackPeakLinear: Float = Float.NaN
        private set
    /** Album gain in dB. [Float.NaN] if tag absent or malformed. Settled at [open]. */
    var rgAlbumGainDb: Float = Float.NaN
        private set
    /** Album peak (linear). [Float.NaN] if tag absent or malformed. Settled at [open]. */
    var rgAlbumPeakLinear: Float = Float.NaN
        private set

    /**
     * Open the FLAC source. Must be called before [readInterleaved].
     * Throws on failure.
     */
    fun open() {
        if (!FlacNativeBridge.isAvailable()) {
            throw IllegalStateException(
                "FlacNativeBridge native library not available: ${FlacNativeBridge.lastError()}"
            )
        }

        val fd = openDetachedReadFd(uri)
        val handle = FlacNativeBridge.openFromFd(fd)
        if (handle == 0L) {
            throw IllegalStateException("FLAC open failed: ${FlacNativeBridge.lastError()}")
        }
        nativeHandle.set(handle)

        val info = FlacNativeBridge.getSourceInfo(handle)
        if (info == null) {
            // the handle is already live (registered in the native
            // registry) but stream-info read failed. The resolver's catch abandons this
            // object without calling close(), so open() must release the decoder itself
            // before throwing — otherwise the native FlacDecoderWrapper leaks until process
            // death. Capture the error first; close() may reset thread-local error state.
            val err = FlacNativeBridge.lastError()
            FlacNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException("FLAC stream info missing: $err")
        }

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _sourceBitDepth = info.bitDepth.takeIf { it > 0 } ?: 0 // Absent header → 0; forFlac maps <=0 to null
        _totalSamples = info.totalSamples
        codecName = info.codecName.ifBlank { "flac" }

        // Capture RG floats from the native info struct.
        // NaN sentinel contract: FlacNativeSourceInfo already uses NaN for absent tags.
        rgTrackGainDb = info.rgTrackGainDb
        rgTrackPeakLinear = info.rgTrackPeakLinear
        rgAlbumGainDb = info.rgAlbumGainDb
        rgAlbumPeakLinear = info.rgAlbumPeakLinear

        Log.i(
            TAG, "Opened: $sourceDescription rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_sourceBitDepth totalSamples=$_totalSamples"
        )
    }

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (_isExhausted || nativeHandle.get() == 0L) return 0

        var framesWritten = 0

        // First, drain any pending leftover from previous native read
        if (pendingFrames > 0) {
            val framesToCopy = minOf(pendingFrames, requestedFrames)
            val samplesToCopy = framesToCopy * _channelCount
            val buf = pendingBuffer!!
            System.arraycopy(buf, pendingOffset, target, 0, samplesToCopy)
            framesWritten = framesToCopy
            pendingOffset += samplesToCopy
            pendingFrames -= framesToCopy
            if (pendingFrames == 0) {
                pendingBuffer = null
                pendingOffset = 0
            }
        }

        // Read from native until we have enough frames or hit EOS
        while (framesWritten < requestedFrames && !_isExhausted) {
            val remaining = requestedFrames - framesWritten
            val result = FlacNativeBridge.readFrames(nativeHandle.get(), remaining)
            if (result == null) {
                // a null native read is a decoder-side failure, not
                // silent starvation. Latch EOS so SwappablePcmSource/HereticalStreamingSession
                // see clean exhaustion instead of an early termination with the latch unset.
                _isExhausted = true
                break
            }

            if (result.endOfStream && result.frameCount <= 0) {
                _isExhausted = true
                break
            }

            val available = result.frameCount
            if (available <= 0) break

            val framesToCopy = minOf(available, remaining)
            val samplesToCopy = framesToCopy * _channelCount
            System.arraycopy(
                result.pcmFloatInterleaved, 0,
                target, framesWritten * _channelCount,
                samplesToCopy
            )
            framesWritten += framesToCopy

            // Store leftover if native returned more than we needed
            if (framesToCopy < available) {
                pendingBuffer = result.pcmFloatInterleaved
                pendingOffset = samplesToCopy
                pendingFrames = available - framesToCopy
            }

            if (result.endOfStream) {
                if (pendingFrames == 0) {
                    _isExhausted = true
                }
                break
            }
        }

        framesDelivered += framesWritten
        return framesWritten
    }

    /**
     * Seek to [framePosition]. Converts frames to microseconds for the
     * native FLAC decoder, flushes any pending leftover buffer, and
     * clears the exhausted flag so reads resume from the new position.
     */
    override fun seekTo(framePosition: Long) {
        val handle = nativeHandle.get()
        if (handle == 0L) return
        val positionUs = if (_sampleRateHz > 0) {
            framePosition * 1_000_000L / _sampleRateHz
        } else 0L
        val success = FlacNativeBridge.seekToUs(handle, positionUs)
        if (success) {
            // Clear pending leftover — stale pre-seek data
            pendingBuffer = null
            pendingOffset = 0
            pendingFrames = 0
            // Reset exhausted flag — new position may have data
            _isExhausted = false
            framesDelivered = framePosition
            Log.i(TAG, "Seek to frame $framePosition (${positionUs}us) — success")
        } else {
            Log.w(TAG, "Seek to frame $framePosition failed: ${FlacNativeBridge.lastError()}")
        }
    }

    override fun close() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            FlacNativeBridge.close(handle)
        }
        pendingBuffer = null
        pendingOffset = 0
        pendingFrames = 0
    }

    private fun openDetachedReadFd(uri: Uri): Int {
        // content:// is the only supported scheme.
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("FLAC content descriptor unavailable: $uri")
        return descriptor.detachFd()
    }
}
